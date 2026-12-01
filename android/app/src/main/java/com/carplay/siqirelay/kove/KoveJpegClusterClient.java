package com.carplay.siqirelay.kove;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Outbound TCP JPEG cluster transport for newly synced Kove / Thinker-ecosystem protocols:
 * - Yunmo (Kove 625X): TCP 8200, window-2 ACK-paced JPEG frames
 * - Erya (Kove official firmware): TCP 11113 control + TCP 11111 video, JPEG 420 ACK-paced
 */
public class KoveJpegClusterClient {
    private static final String TAG = "KoveJpegClusterClient";

    public interface Listener {
        void onJpegClusterConnected(int width, int height, int fps, String label);
        void onJpegClusterDisconnected(String reason);
        void onJpegStatusChanged(String status);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "KoveJpegSender");
        t.setDaemon(true);
        return t;
    });

    private volatile DiPlayConfigOptimizer.BikePresetSpec activeSpec;
    private volatile boolean connected = false;
    private volatile String statusText = "等待连接 JPEG 仪表";
    private volatile int negotiatedWidth = 640;
    private volatile int negotiatedHeight = 480;
    private volatile int targetFps = 10;
    private volatile long sentFrames = 0L;
    private volatile long sentBytes = 0L;

    private Thread workerThread;
    private Socket primarySocket;
    private Socket controlSocket;
    private OutputStream primaryOut;
    private final Object stateLock = new Object();

    // Yunmo window pacing
    private long yunmoSent = -1;
    private long yunmoPendingSends = 0;
    private long yunmoAcked = -1;
    private boolean yunmoModeConfirmed = false;
    private boolean yunmoSimpleNavi = false;

    // Erya ACK pacing
    private boolean eryaPermit = false;
    private long eryaBeganMs = 0L;
    private KoveEryaProtocol.Parameters eryaParams = null;

    public KoveJpegClusterClient(Context context) {
        this.context = context.getApplicationContext();
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isConnected() {
        return running.get() && connected;
    }

    public String getStatusText() {
        return statusText;
    }

    public int getNegotiatedWidth() {
        return negotiatedWidth;
    }

    public int getNegotiatedHeight() {
        return negotiatedHeight;
    }

    public int getTargetFps() {
        return targetFps;
    }

    public long getSentFrames() {
        return sentFrames;
    }

    public long getSentBytes() {
        return sentBytes;
    }

    public synchronized void start(DiPlayConfigOptimizer.BikePresetSpec spec) {
        if (spec == null || spec.transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) return;
        stop();
        this.activeSpec = spec;
        this.negotiatedWidth = spec.streamWidth;
        this.negotiatedHeight = spec.streamHeight;
        this.targetFps = Math.max(5, spec.targetFps);
        this.sentFrames = 0L;
        this.sentBytes = 0L;
        running.set(true);

        workerThread = new Thread(this::runLoop, "KoveJpegClusterLoop");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    public synchronized void stop() {
        boolean wasConnected = connected;
        running.set(false);
        connected = false;
        closeSockets();
        if (workerThread != null && workerThread != Thread.currentThread()) {
            workerThread.interrupt();
        }
        workerThread = null;
        if (wasConnected) {
            notifyDisconnected("已停止 JPEG 仪表输出");
        }
        updateStatus("JPEG 仪表输出已停止");
    }

    public boolean isYunmoTransport() {
        DiPlayConfigOptimizer.BikePresetSpec spec = activeSpec;
        return spec != null && spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO;
    }

    public boolean canSendNextFrame() {
        if (!isConnected()) return false;
        DiPlayConfigOptimizer.BikePresetSpec spec = activeSpec;
        if (spec == null) return false;
        synchronized (stateLock) {
            if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO) {
                return !yunmoSimpleNavi && (yunmoSent + yunmoPendingSends - yunmoAcked) < 2;
            }
            if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA) {
                return eryaPermit;
            }
            return false;
        }
    }

    public void sendJpegFrame(byte[] jpegBytes) {
        if (jpegBytes == null || jpegBytes.length == 0 || !isConnected()) return;
        DiPlayConfigOptimizer.BikePresetSpec spec = activeSpec;
        OutputStream out = primaryOut;
        if (spec == null || out == null) return;

        final long reservedFrameId;
        final long reservedElapsedMs;
        if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO) {
            synchronized (stateLock) {
                if (yunmoSimpleNavi || (yunmoSent + yunmoPendingSends - yunmoAcked) >= 2) return;
                yunmoPendingSends++;
                reservedFrameId = yunmoSent + yunmoPendingSends;
            }
            reservedElapsedMs = 0L;
        } else {
            synchronized (stateLock) {
                if (!eryaPermit) return;
                eryaPermit = false;
                reservedElapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - eryaBeganMs);
            }
            reservedFrameId = -1L;
        }

        sendExecutor.execute(() -> {
            if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO) {
                synchronized (stateLock) {
                    yunmoPendingSends = Math.max(0L, yunmoPendingSends - 1L);
                    if (!isConnected() || primaryOut != out || yunmoSimpleNavi) return;
                    if (reservedFrameId > yunmoSent) yunmoSent = reservedFrameId;
                }
            } else if (!isConnected() || primaryOut != out) {
                return;
            }
            try {
                byte[] packet = (spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO)
                        ? KoveYunmoProtocol.jpeg(jpegBytes, reservedFrameId)
                        : KoveEryaProtocol.jpeg(jpegBytes, reservedElapsedMs);
                out.write(packet);
                out.flush();
                sentFrames++;
                sentBytes += packet.length;
            } catch (Exception e) {
                Log.w(TAG, "JPEG frame write error: " + e.getMessage());
                closeSockets();
            }
        });
    }

    private void runLoop() {
        while (running.get()) {
            DiPlayConfigOptimizer.BikePresetSpec spec = activeSpec;
            if (spec == null) break;
            String targetIp = resolveTargetIp(spec);
            try {
                if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO) {
                    runYunmoSession(targetIp, spec);
                } else if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA) {
                    runEryaSession(targetIp, spec);
                }
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                if (running.get()) {
                    Log.w(TAG, "JPEG cluster session notice (" + targetIp + "): " + e.getMessage());
                    updateStatus(spec.title + " 重连中: " + e.getMessage());
                }
            } finally {
                boolean wasConn = connected;
                connected = false;
                closeSockets();
                if (wasConn) {
                    notifyDisconnected("仪表连接已断开");
                }
            }
            if (running.get()) {
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    private void runYunmoSession(String targetIp, DiPlayConfigOptimizer.BikePresetSpec spec) throws Exception {
        updateStatus("正在连接 " + spec.title + " (" + targetIp + ":" + KoveYunmoProtocol.YUNMO_PORT + ")...");
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(targetIp, KoveYunmoProtocol.YUNMO_PORT), 3000);
        sock.setTcpNoDelay(true);
        primarySocket = sock;
        primaryOut = sock.getOutputStream();

        synchronized (stateLock) {
            yunmoSent = -1;
            yunmoPendingSends = 0;
            yunmoAcked = -1;
            yunmoModeConfirmed = false;
            yunmoSimpleNavi = false;
        }

        Thread reader = new Thread(() -> {
            int[] pushback = new int[]{-1};
            try {
                InputStream in = sock.getInputStream();
                while (running.get() && primarySocket == sock && !sock.isClosed()) {
                    KoveYunmoProtocol.Frame f = KoveYunmoProtocol.readFrame(
                            in, true, pushback, msg -> Log.w(TAG, msg));
                    synchronized (stateLock) {
                        if (f.command == 0x32 || f.command == 0x33) {
                            int[] dims = KoveYunmoProtocol.parseDimensions(f.payload);
                            if (dims != null && !DiPlayConfigOptimizer.isCustomResolutionEnabled(context)) {
                                negotiatedWidth = dims[0];
                                negotiatedHeight = dims[1];
                            }
                            if (f.command == 0x33) {
                                yunmoModeConfirmed = true;
                                yunmoSent = -1;
                                yunmoPendingSends = 0;
                                yunmoAcked = -1;
                            }
                        } else if (f.command == 0xA0 && f.payload.length > 0) {
                            int op = f.payload[0] & 0xFF;
                            if (op == 6) {
                                yunmoModeConfirmed = true;
                                yunmoSimpleNavi = false;
                                yunmoSent = -1;
                                yunmoPendingSends = 0;
                                yunmoAcked = -1;
                            } else if (op == 5) {
                                yunmoSimpleNavi = true;
                            } else if (op == 2) {
                                closeSockets();
                                break;
                            } else {
                                Long ack = KoveYunmoProtocol.parseAck(f.payload);
                                if (ack != null && ack <= yunmoSent && ack > yunmoAcked) {
                                    yunmoAcked = ack;
                                }
                            }
                        } else if (f.command == 0x34) {
                            closeSockets();
                            break;
                        }
                        stateLock.notifyAll();
                    }
                }
            } catch (Exception e) {
                if (running.get()) Log.d(TAG, "Yunmo reader ended: " + e.getMessage());
                closeSockets();
            }
        }, "KoveYunmoReader");
        reader.setDaemon(true);
        reader.start();

        primaryOut.write(KoveYunmoProtocol.simple(0xB0, new byte[]{1, 0, 1}));
        primaryOut.flush();
        for (int i = 0; i < 3 && running.get() && !sock.isClosed(); i++) {
            synchronized (stateLock) {
                if (yunmoModeConfirmed) break;
            }
            primaryOut.write(KoveYunmoProtocol.simple(0xA0, new byte[]{6}));
            primaryOut.flush();
            synchronized (stateLock) {
                if (!yunmoModeConfirmed) stateLock.wait(2000);
                if (yunmoModeConfirmed) break;
            }
        }

        boolean confirmed;
        synchronized (stateLock) {
            confirmed = yunmoModeConfirmed;
        }
        if (!confirmed && running.get() && !sock.isClosed()) {
            Log.i(TAG, "Yunmo A0{6}/0x33 not confirmed, trying B0{7}+A0{7} mirror mode");
            primaryOut.write(KoveYunmoProtocol.simple(0xB0, new byte[]{7}));
            primaryOut.write(KoveYunmoProtocol.simple(0xA0, new byte[]{7}));
            primaryOut.flush();
            synchronized (stateLock) {
                stateLock.wait(2000);
            }
        }

        if (!running.get() || sock.isClosed()) {
            throw new IOException("Yunmo 仪表连接已关闭");
        }

        connected = true;
        updateStatus("已连接 " + spec.title + " (" + negotiatedWidth + "×" + negotiatedHeight + " JPEG)");
        notifyConnected(negotiatedWidth, negotiatedHeight, targetFps, spec.title);
        reader.join();
    }

    private void runEryaSession(String targetIp, DiPlayConfigOptimizer.BikePresetSpec spec) throws Exception {
        int ctrlPort = DiPlayConfigOptimizer.getEryaControlPort(context);
        int videoPort = DiPlayConfigOptimizer.getEryaVideoPort(context);
        updateStatus("正在连接 " + spec.title + " (" + targetIp + ":" + videoPort + "/" + ctrlPort + ")...");

        Socket cSock = new Socket();
        cSock.connect(new InetSocketAddress(targetIp, ctrlPort), 3000);
        cSock.setTcpNoDelay(true);
        controlSocket = cSock;

        Socket vSock = new Socket();
        vSock.connect(new InetSocketAddress(targetIp, videoPort), 3000);
        vSock.setTcpNoDelay(true);
        primarySocket = vSock;
        primaryOut = vSock.getOutputStream();

        synchronized (stateLock) {
            eryaPermit = false;
            eryaBeganMs = SystemClock.elapsedRealtime();
            eryaParams = null;
        }

        Thread cReader = new Thread(() -> {
            try {
                InputStream cin = cSock.getInputStream();
                while (running.get() && controlSocket == cSock && !cSock.isClosed()) {
                    JSONObject obj = KoveEryaProtocol.readControl(cin);
                    if ("mirrorControl".equals(obj.optString("fun")) && "0".equals(obj.optString("type"))) {
                        closeSockets();
                        break;
                    }
                }
            } catch (Exception e) {
                if (running.get()) Log.d(TAG, "Erya control ended: " + e.getMessage());
                closeSockets();
            }
        }, "KoveEryaControl");
        cReader.setDaemon(true);
        cReader.start();

        Thread vReader = new Thread(() -> {
            try {
                InputStream vin = vSock.getInputStream();
                while (running.get() && primarySocket == vSock && !vSock.isClosed()) {
                    KoveEryaProtocol.Reply r = KoveEryaProtocol.readReply(vin);
                    synchronized (stateLock) {
                        if (r.parameters != null) {
                            eryaParams = r.parameters;
                        } else if (r.event != null && r.event.has("ack")) {
                            eryaPermit = true;
                        }
                        stateLock.notifyAll();
                    }
                }
            } catch (Exception e) {
                if (running.get()) Log.d(TAG, "Erya video reader ended: " + e.getMessage());
                closeSockets();
            }
        }, "KoveEryaVideoReader");
        vReader.setDaemon(true);
        vReader.start();

        for (int attempt = 0; attempt < 16 && running.get(); attempt++) {
            primaryOut.write(KoveEryaProtocol.start(spec.streamWidth, spec.streamHeight));
            primaryOut.flush();
            synchronized (stateLock) {
                if (eryaParams == null) stateLock.wait(500);
                if (eryaParams != null) break;
            }
        }

        KoveEryaProtocol.Parameters ready;
        synchronized (stateLock) {
            ready = eryaParams;
        }
        if (ready == null) {
            throw new IOException("Erya 未返回 OK 尺寸，请核对仪表二维码 IP 与端口");
        }
        if (ready.encoding != 420) {
            throw new IOException("Erya 编码暂不支持: " + ready.encoding + " (需 JPEG 420)");
        }

        if (DiPlayConfigOptimizer.isCustomResolutionEnabled(context)) {
            negotiatedWidth = spec.streamWidth;
            negotiatedHeight = spec.streamHeight;
        } else {
            negotiatedWidth = ready.width;
            negotiatedHeight = ready.height;
        }
        connected = true;
        updateStatus("已连接 " + spec.title + " (" + negotiatedWidth + "×" + negotiatedHeight + " JPEG 420)");
        notifyConnected(negotiatedWidth, negotiatedHeight, targetFps, spec.title);
        vReader.join();
    }

    private String resolveTargetIp(DiPlayConfigOptimizer.BikePresetSpec spec) {
        String saved = DiPlayConfigOptimizer.getKoveTargetIp(context);
        if (saved != null && !saved.trim().isEmpty()) {
            return saved.trim();
        }
        if (spec.defaultTargetIp != null && !spec.defaultTargetIp.isEmpty()) {
            return spec.defaultTargetIp;
        }
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                DhcpInfo dhcp = wm.getDhcpInfo();
                if (dhcp != null && dhcp.gateway != 0) {
                    int g = dhcp.gateway;
                    return (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "." + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
                }
            }
        } catch (Exception ignored) {}
        return "192.168.4.1";
    }

    private void closeSockets() {
        Socket ps = primarySocket;
        primarySocket = null;
        primaryOut = null;
        if (ps != null) {
            try { ps.close(); } catch (Exception ignored) {}
        }
        Socket cs = controlSocket;
        controlSocket = null;
        if (cs != null) {
            try { cs.close(); } catch (Exception ignored) {}
        }
    }

    private void updateStatus(String text) {
        this.statusText = text;
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try { l.onJpegStatusChanged(text); } catch (Exception ignored) {}
            }
        });
    }

    private void notifyConnected(int w, int h, int fps, String label) {
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try { l.onJpegClusterConnected(w, h, fps, label); } catch (Exception ignored) {}
            }
        });
    }

    private void notifyDisconnected(String reason) {
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try { l.onJpegClusterDisconnected(reason); } catch (Exception ignored) {}
            }
        });
    }
}
