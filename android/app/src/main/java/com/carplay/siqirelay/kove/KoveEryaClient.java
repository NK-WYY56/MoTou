package com.carplay.siqirelay.kove;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified dual-mode Kove Erya client (H.264 + JPEG 420/422, TCP 11113/11111 + legacy UDP 11111):
 *  - Supports 2026 Kove 450RR 曼岛2 (H.264, e.g. 640x352 @ 30fps 2000kbps) and all official
 *    Kove Erya clusters (JPEG 420 / 422 @ max 15fps, H.264 TCP/UDP).
 *  - Control TCP 11113 connects FIRST when enabled; idle timeout never drops video; handles
 *    `mirrorControl` (resume+IDR / pause) and `closeHeart` (toggle 2s 0x06 heartbeat).
 *  - Video 11111 sends `0x04` (500ms x16) -> 13B `OK` -> dynamic JPEG/H.264 branch.
 *  - H.264 mode wraps each Annex-B NALU individually with monotonic `videoIndex` (& 0xFFFF)
 *    and exact `calculateChecksum16Fast(nalu)` (excluding 4B timestamp), plus 2s `0x06` heartbeat
 *    (bypassing video queue) and `0x0F` timestamp lag >2000ms queue-flush & IDR gate!
 */
public class KoveEryaClient {
    private static final String TAG = "KoveEryaClient";
    private static final int MAX_H264_QUEUE_PACKETS = 48;

    public interface Listener {
        void onEryaConnected(int width, int height, int fps, int bitrateBps, boolean isH264, boolean preferVbr, String label);
        void onEryaDisconnected(String reason);
        void onEryaStatusChanged(String status);
        void onEryaNeedKeyframe();
    }

    private static final class QueuedNalu {
        final byte[] nalu;
        final int naluType;

        QueuedNalu(byte[] nalu, int naluType) {
            this.nalu = nalu;
            this.naluType = naluType;
        }
    }

    private final Context context;
    private final Handler mainHandler;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object stateLock = new Object();
    private final Object videoWriteLock = new Object();
    private final Object h264QueueLock = new Object();
    private final Object wakeLock = new Object();

    private final ArrayDeque<QueuedNalu> h264Queue = new ArrayDeque<>();
    private final ScheduledExecutorService heartbeatExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "EryaHeartbeat");
        t.setDaemon(true);
        return t;
    });

    private volatile DiPlayConfigOptimizer.BikePresetSpec activeSpec;
    private volatile String configuredIp = "";
    private volatile int configuredVideoPort = KoveEryaProtocol.DEFAULT_VIDEO_PORT;
    private volatile int configuredControlPort = KoveEryaProtocol.DEFAULT_CONTROL_PORT;
    private volatile boolean configuredUseTcpControl = true;
    private volatile boolean configuredUseTcpVideo = true;

    private volatile boolean connected = false;
    private volatile boolean h264Mode = true;
    private volatile boolean preferVbr = false;
    private volatile boolean streamPaused = false;
    private volatile boolean sendHeartEnabled = true;
    private volatile boolean waitingForKeyFrameAfterLag = false;
    private volatile boolean firstVideoFrameSent = false;

    private volatile int negotiatedWidth = 640;
    private volatile int negotiatedHeight = 352;
    private volatile int targetFps = 30;
    private volatile int h264BitrateBps = 2_000_000;
    private volatile String statusText = "等待连接凯越尔雅仪表";
    private volatile long sentFrames = 0L;
    private volatile long sentBytes = 0L;
    private volatile long heartbeatIntervalMs = 2000L;
    private volatile long watchdogTimeoutMs = 12_000L;

    private int videoIndex = 0;
    private long startTimeMs = 0L;
    private long lastReplyMs = 0L;
    private boolean jpegPermit = false;
    private KoveEryaProtocol.Parameters negotiatedParams;
    private byte[] cachedSps;
    private byte[] cachedPps;

    private Thread workerThread;
    private Thread h264SenderThread;
    private ScheduledFuture<?> heartbeatFuture;
    private Socket controlSocket;
    private Socket videoTcpSocket;
    private OutputStream videoTcpOut;
    private DatagramSocket videoUdpSocket;
    private InetAddress videoUdpAddr;
    private int videoUdpPort;

    public KoveEryaClient(Context context) {
        this.context = context != null ? context.getApplicationContext() : null;
        Handler h = null;
        try {
            Looper main = Looper.getMainLooper();
            if (main != null) {
                h = new Handler(main);
            }
        } catch (Throwable ignored) {}
        this.mainHandler = h;
    }

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private void logDiag(String category, String msg) {
        if (context == null) return;
        try {
            MoTouDiagnosticLogger.log(category, msg);
        } catch (Throwable ignored) {}
    }

    private void logWarn(String msg) {
        if (context == null) return;
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {}
    }

    void setHeartbeatIntervalMsForTest(long intervalMs) {
        this.heartbeatIntervalMs = Math.max(100L, intervalMs);
    }

    void setWatchdogTimeoutMsForTest(long timeoutMs) {
        this.watchdogTimeoutMs = Math.max(1000L, timeoutMs);
    }

    public void forceKeyframe() {
        if (isConnected() && h264Mode) {
            notifyNeedKeyframe();
        }
    }

    public void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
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

    public boolean isH264Mode() {
        return h264Mode;
    }

    public boolean isJpegMode() {
        return !h264Mode;
    }

    public boolean isPreferVbr() {
        return preferVbr;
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

    public int getH264BitrateBps() {
        return h264BitrateBps;
    }

    public long getSentFrames() {
        return sentFrames;
    }

    public long getSentBytes() {
        return sentBytes;
    }

    public String getStatusText() {
        return statusText;
    }

    public boolean canSendNextJpeg() {
        if (!isConnected() || h264Mode || streamPaused) return false;
        synchronized (stateLock) {
            return jpegPermit;
        }
    }

    public void configureEndpoint(String ip, int videoPort, int controlPort, boolean useTcpControl, boolean useTcpVideo) {
        this.configuredIp = ip != null ? ip.trim() : "";
        this.configuredVideoPort = videoPort > 0 ? videoPort : KoveEryaProtocol.DEFAULT_VIDEO_PORT;
        this.configuredControlPort = controlPort > 0 ? controlPort : KoveEryaProtocol.DEFAULT_CONTROL_PORT;
        this.configuredUseTcpControl = useTcpControl;
        this.configuredUseTcpVideo = useTcpVideo;
        synchronized (wakeLock) {
            wakeLock.notifyAll();
        }
    }

    public synchronized void start(DiPlayConfigOptimizer.BikePresetSpec spec) {
        stop();
        this.activeSpec = spec;
        if (spec != null) {
            this.negotiatedWidth = spec.streamWidth;
            this.negotiatedHeight = spec.streamHeight;
            this.targetFps = spec.targetFps;
        }
        this.sentFrames = 0L;
        this.sentBytes = 0L;
        running.set(true);

        workerThread = new Thread(this::runSessionLoop, "KoveEryaSessionLoop");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    public synchronized void stop() {
        boolean wasConn = connected;
        running.set(false);
        connected = false;
        cancelHeartbeat();
        sendMirrorStopQuietly();
        closeSockets();
        synchronized (h264QueueLock) {
            h264Queue.clear();
            h264QueueLock.notifyAll();
        }
        synchronized (wakeLock) {
            wakeLock.notifyAll();
        }
        if (workerThread != null && workerThread != Thread.currentThread()) {
            workerThread.interrupt();
        }
        workerThread = null;
        if (h264SenderThread != null && h264SenderThread != Thread.currentThread()) {
            h264SenderThread.interrupt();
        }
        h264SenderThread = null;
        if (wasConn) {
            notifyDisconnected("已停止尔雅推流");
        }
        updateStatus("尔雅推流已停止");
    }

    public void enqueueH264Frame(byte[] annexB, boolean isKeyframe) {
        if (!isConnected() || !h264Mode || streamPaused || annexB == null || annexB.length <= 4) {
            return;
        }
        List<byte[]> nalus = KoveEryaProtocol.splitAnnexBNalus(annexB);
        if (nalus.isEmpty()) return;

        synchronized (h264QueueLock) {
            boolean hasIdr = isKeyframe;
            boolean incomingHasSps = false;
            boolean incomingHasPps = false;
            for (byte[] nalu : nalus) {
                int nt = KoveEryaProtocol.naluType(nalu);
                if (nt == 7) {
                    cachedSps = nalu;
                    incomingHasSps = true;
                } else if (nt == 8) {
                    cachedPps = nalu;
                    incomingHasPps = true;
                } else if (nt == 5) {
                    hasIdr = true;
                }
            }

            if (waitingForKeyFrameAfterLag) {
                if (!hasIdr) {
                    return; // Drop non-IDR delta frames after >2s lag until fresh IDR arrives
                }
                waitingForKeyFrameAfterLag = false;
                h264Queue.clear();
                if (!incomingHasSps && cachedSps != null) h264Queue.addLast(new QueuedNalu(cachedSps, 7));
                if (!incomingHasPps && cachedPps != null) h264Queue.addLast(new QueuedNalu(cachedPps, 8));
            } else if (hasIdr && h264Queue.size() > 8) {
                h264Queue.clear();
            }

            for (byte[] nalu : nalus) {
                int nt = KoveEryaProtocol.naluType(nalu);
                // Avoid duplicate SPS/PPS if we just prepended cached ones
                if (h264Queue.size() >= MAX_H264_QUEUE_PACKETS) {
                    h264Queue.clear();
                    waitingForKeyFrameAfterLag = true;
                    notifyNeedKeyframe();
                    return;
                }
                h264Queue.addLast(new QueuedNalu(nalu, nt));
            }
            h264QueueLock.notifyAll();
        }
    }

    public void sendJpegFrame(byte[] jpegBytes) {
        if (!isConnected() || h264Mode || streamPaused || jpegBytes == null || jpegBytes.length == 0) {
            return;
        }
        final long elapsedMs;
        synchronized (stateLock) {
            if (!jpegPermit) return;
            jpegPermit = false;
            elapsedMs = Math.max(0L, monotonicMs() - startTimeMs);
        }
        new Thread(() -> {
            try {
                byte[] pkt = KoveEryaProtocol.jpeg(jpegBytes, elapsedMs);
                writeVideoRaw(pkt);
                sentFrames++;
                sentBytes += pkt.length;
                armHeartbeatOnFirstFrame();
            } catch (Exception e) {
                logWarn("Erya JPEG write error: " + e.getMessage());
                closeSockets();
            }
        }, "EryaJpegSend").start();
    }

    private void runSessionLoop() {
        while (running.get()) {
            String targetIp = resolveTargetIp();
            if (targetIp.isEmpty()) {
                updateStatus("等待凯越尔雅仪表 IP（蓝牙引导或连入仪表热点中）...");
                try {
                    synchronized (wakeLock) { wakeLock.wait(1500L); }
                } catch (InterruptedException ie) {
                    break;
                }
                continue;
            }
            try {
                runSingleSession(targetIp);
            } catch (InterruptedException ie) {
                if (!running.get()) break;
            } catch (Exception e) {
                if (running.get()) {
                    logDiag("ERYA", "尔雅会话异常 (" + targetIp + "): " + e.getMessage());
                    updateStatus("等待尔雅仪表 (" + targetIp + ")：" + e.getMessage());
                }
            } finally {
                boolean wasConn = connected;
                connected = false;
                cancelHeartbeat();
                closeSockets();
                synchronized (h264QueueLock) {
                    h264Queue.clear();
                    h264QueueLock.notifyAll();
                }
                if (wasConn && running.get()) {
                    notifyDisconnected("尔雅仪表连接已断开");
                }
            }
            if (running.get()) {
                try {
                    synchronized (wakeLock) { wakeLock.wait(2000L); }
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
    }

    private void runSingleSession(String targetIp) throws Exception {
        final int vPort = configuredVideoPort > 0 ? configuredVideoPort : KoveEryaProtocol.DEFAULT_VIDEO_PORT;
        final int cPort = configuredControlPort > 0 ? configuredControlPort : KoveEryaProtocol.DEFAULT_CONTROL_PORT;
        final boolean useCtrl = configuredUseTcpControl;
        final boolean useTcpVid = configuredUseTcpVideo;

        DiPlayConfigOptimizer.BikePresetSpec spec = activeSpec != null
                ? activeSpec : (context != null ? DiPlayConfigOptimizer.getActivePresetSpec(context) : null);
        int reqW = spec != null ? spec.streamWidth : 640;
        int reqH = spec != null ? spec.streamHeight : 352;

        updateStatus("正在连接凯越尔雅仪表 " + targetIp + ":" + vPort + (useCtrl ? ("/" + cPort) : "") + "...");
        logDiag("ERYA", "开始连接 " + targetIp + " vPort=" + vPort
                + " cPort=" + cPort + " tcpCtrl=" + useCtrl + " tcpVid=" + useTcpVid);

        // 1. Control TCP connects FIRST when enabled
        Socket cSock = null;
        if (useCtrl) {
            cSock = openSocket(targetIp, cPort, 4000);
            cSock.setTcpNoDelay(true);
            cSock.setSoTimeout(5000); // Idle control channel timeout MUST NOT disconnect video!
            controlSocket = cSock;
        }

        // 2. Video TCP or legacy UDP
        Socket vSock = null;
        DatagramSocket udpSock = null;
        if (useTcpVid) {
            vSock = openSocket(targetIp, vPort, 4000);
            vSock.setTcpNoDelay(true);
            videoTcpSocket = vSock;
            videoTcpOut = vSock.getOutputStream();
        } else {
            udpSock = openUdpSocket(targetIp);
            udpSock.setSoTimeout(1500);
            videoUdpSocket = udpSock;
            videoUdpAddr = InetAddress.getByName(targetIp);
            videoUdpPort = vPort;
        }

        synchronized (stateLock) {
            videoIndex = 0;
            startTimeMs = monotonicMs();
            lastReplyMs = startTimeMs;
            jpegPermit = false;
            streamPaused = false;
            sendHeartEnabled = true;
            waitingForKeyFrameAfterLag = false;
            firstVideoFrameSent = false;
            negotiatedParams = null;
            cachedSps = null;
            cachedPps = null;
        }

        // 3. Control reader thread (never aborts video on idle timeout or unknown fun)
        if (cSock != null) {
            final Socket ctrlRef = cSock;
            Thread ctrlThread = new Thread(() -> runControlReader(ctrlRef), "EryaControlReader");
            ctrlThread.setDaemon(true);
            ctrlThread.start();
        }

        // 4. Video reader thread (OK + 0x0F JSON events)
        final Socket tcpRef = vSock;
        final DatagramSocket udpRef = udpSock;
        Thread vidReader = new Thread(() -> {
            if (tcpRef != null) runTcpVideoReader(tcpRef);
            else if (udpRef != null) runUdpVideoReader(udpRef);
        }, "EryaVideoReader");
        vidReader.setDaemon(true);
        vidReader.start();

        // 5. MIRROR_START (0x04) handshake: retry every 500ms up to 16 times until 13-byte OK
        byte[] startPkt = KoveEryaProtocol.start(reqW, reqH);
        for (int attempt = 0; attempt < 16 && running.get(); attempt++) {
            writeVideoRaw(startPkt);
            synchronized (stateLock) {
                if (negotiatedParams == null) stateLock.wait(500L);
                if (negotiatedParams != null) break;
            }
        }

        KoveEryaProtocol.Parameters okParams;
        synchronized (stateLock) {
            okParams = negotiatedParams;
        }
        if (okParams == null) {
            throw new IOException("未收到尔雅仪表 13 字节 OK 握手响应");
        }

        boolean lockCustom = context != null && DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
        h264Mode = okParams.isH264Mode();
        preferVbr = okParams.preferVbr();
        negotiatedWidth = (lockCustom && spec != null) ? spec.streamWidth : okParams.width;
        negotiatedHeight = (lockCustom && spec != null) ? spec.streamHeight : okParams.height;
        targetFps = okParams.effectiveFps();
        h264BitrateBps = okParams.h264BitrateBps();
        connected = true;

        String modeTag = h264Mode
                ? ("H.264 " + (h264BitrateBps / 1000) + "kbps" + (useTcpVid ? " TCP" : " UDP"))
                : ("JPEG " + okParams.bitRate);
        String label = (spec != null ? spec.title : "凯越尔雅仪表");
        logDiag("ERYA", "握手 OK: " + negotiatedWidth + "x" + negotiatedHeight
                + "@" + targetFps + "fps [" + modeTag + "] (p=" + okParams.portraitWidth + "x" + okParams.portraitHeight + ")");
        updateStatus("已连接 " + label + " (" + negotiatedWidth + "×" + negotiatedHeight + " " + modeTag + ")");

        if (h264Mode) {
            h264SenderThread = new Thread(this::runH264SenderLoop, "EryaH264Sender");
            h264SenderThread.setPriority(Thread.MAX_PRIORITY);
            h264SenderThread.setDaemon(true);
            h264SenderThread.start();
        }

        notifyConnected(negotiatedWidth, negotiatedHeight, targetFps, h264BitrateBps, h264Mode, preferVbr, label);
        notifyNeedKeyframe();

        // 6. Keepalive watchdog (12s offline timeout when no ver/ack/timestamp received)
        while (running.get() && connected && vidReader.isAlive()) {
            long idleMs = monotonicMs() - lastReplyMs;
            if (idleMs > watchdogTimeoutMs) {
                throw new IOException("尔雅仪表心跳/ACK 超时 (12s)");
            }
            Thread.sleep(500L);
        }
    }

    private void runControlReader(Socket ctrl) {
        try {
            InputStream in = ctrl.getInputStream();
            while (running.get() && controlSocket == ctrl && !ctrl.isClosed()) {
                try {
                    String rawJson = KoveEryaProtocol.readControlJson(in);
                    String fun = KoveEryaProtocol.extractJsonValue(rawJson, "fun");
                    String type = KoveEryaProtocol.extractJsonValue(rawJson, "type");
                    logDiag("ERYA-CTRL", "收到控制事件 fun=" + fun + " type=" + type);
                    if ("mirrorControl".equals(fun)) {
                        if ("1".equals(type)) {
                            streamPaused = false;
                            waitingForKeyFrameAfterLag = false;
                            notifyNeedKeyframe();
                        } else {
                            streamPaused = true;
                            if ("0".equals(type)) {
                                closeSockets();
                                break;
                            }
                        }
                    } else if ("closeHeart".equals(fun)) {
                        sendHeartEnabled = !"1".equals(type);
                        logDiag("ERYA-CTRL", "心跳开关更新 isSendHeart=" + sendHeartEnabled);
                    }
                    // light / funSwitch / info / carType / resetWifi / unknown: log only, never disconnect!
                } catch (SocketTimeoutException idle) {
                    // Control idle timeout MUST NOT disconnect video!
                }
            }
        } catch (Exception e) {
            if (running.get()) {
                logDiag("ERYA-CTRL", "控制通道结束: " + e.getMessage());
            }
        }
    }

    private void runTcpVideoReader(Socket sock) {
        try {
            InputStream in = sock.getInputStream();
            while (running.get() && videoTcpSocket == sock && !sock.isClosed()) {
                KoveEryaProtocol.Reply reply = KoveEryaProtocol.readReply(in);
                handleVideoReply(reply);
            }
        } catch (Exception e) {
            if (running.get()) {
                logDiag("ERYA", "TCP 视频读线程结束: " + e.getMessage());
            }
        } finally {
            connected = false;
            synchronized (stateLock) { stateLock.notifyAll(); }
        }
    }

    private void runUdpVideoReader(DatagramSocket udp) {
        byte[] buf = new byte[4096];
        try {
            while (running.get() && videoUdpSocket == udp && !udp.isClosed()) {
                try {
                    DatagramPacket dp = new DatagramPacket(buf, buf.length);
                    udp.receive(dp);
                    KoveEryaProtocol.Reply reply = KoveEryaProtocol.parseDatagramReply(dp.getData(), dp.getLength());
                    handleVideoReply(reply);
                } catch (SocketTimeoutException ignored) {}
            }
        } catch (Exception e) {
            if (running.get()) {
                logDiag("ERYA", "UDP 视频读线程结束: " + e.getMessage());
            }
        } finally {
            connected = false;
            synchronized (stateLock) { stateLock.notifyAll(); }
        }
    }

    private void handleVideoReply(KoveEryaProtocol.Reply reply) {
        if (reply == null) return;
        long now = monotonicMs();
        synchronized (stateLock) {
            lastReplyMs = now;
            if (reply.parameters != null) {
                negotiatedParams = reply.parameters;
                stateLock.notifyAll();
                return;
            }
            String evJson = reply.eventJson;
            if (evJson != null && !evJson.isEmpty()) {
                if (KoveEryaProtocol.hasJsonKey(evJson, "ack")) {
                    jpegPermit = true;
                }
                if (KoveEryaProtocol.hasJsonKey(evJson, "timestamp") && h264Mode) {
                    long carTime = KoveEryaProtocol.extractJsonLong(evJson, "timestamp", -1L);
                    if (carTime >= 0L) {
                        long phoneElapsed = now - startTimeMs;
                        if (Math.abs(phoneElapsed - carTime) > 2000L) {
                            logDiag("ERYA", "检测到延迟堆积 |phone=" + phoneElapsed
                                    + " - car=" + carTime + "| > 2000ms，清空队列并请求 IDR");
                            synchronized (h264QueueLock) {
                                h264Queue.clear();
                                waitingForKeyFrameAfterLag = true;
                            }
                            notifyNeedKeyframe();
                        }
                    }
                }
                stateLock.notifyAll();
            }
        }
    }

    private void runH264SenderLoop() {
        try {
            while (running.get() && connected && h264Mode) {
                QueuedNalu item;
                synchronized (h264QueueLock) {
                    while (h264Queue.isEmpty() && running.get() && connected) {
                        h264QueueLock.wait(200L);
                    }
                    if (!running.get() || !connected) break;
                    item = h264Queue.pollFirst();
                }
                if (item == null || streamPaused) continue;

                long ts = Math.max(0L, monotonicMs() - startTimeMs);
                int idx;
                synchronized (videoWriteLock) {
                    idx = videoIndex;
                    videoIndex = (videoIndex + 1) & 0xFFFF;
                }
                byte[] pkt = KoveEryaProtocol.h264Nalu(item.nalu, idx, ts);
                writeVideoRaw(pkt);
                sentFrames++;
                sentBytes += pkt.length;
                armHeartbeatOnFirstFrame();
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            if (running.get()) {
                logDiag("ERYA", "H.264 发送线程退出: " + e.getMessage());
            }
            closeSockets();
        }
    }

    private void armHeartbeatOnFirstFrame() {
        if (firstVideoFrameSent) return;
        synchronized (stateLock) {
            if (firstVideoFrameSent) return;
            firstVideoFrameSent = true;
        }
        cancelHeartbeat();
        long interval = heartbeatIntervalMs;
        heartbeatFuture = heartbeatExec.scheduleAtFixedRate(() -> {
            if (!running.get() || !connected || !sendHeartEnabled) return;
            try {
                int w = negotiatedWidth;
                int h = negotiatedHeight;
                byte[] hb = KoveEryaProtocol.heartbeat(w, h);
                writeVideoRaw(hb);
            } catch (Exception e) {
                logWarn("Erya 0x06 heartbeat error: " + e.getMessage());
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void cancelHeartbeat() {
        ScheduledFuture<?> f = heartbeatFuture;
        heartbeatFuture = null;
        if (f != null) f.cancel(false);
    }

    private void writeVideoRaw(byte[] data) throws IOException {
        synchronized (videoWriteLock) {
            OutputStream tcpOut = videoTcpOut;
            if (tcpOut != null) {
                tcpOut.write(data);
                tcpOut.flush();
                return;
            }
            DatagramSocket udp = videoUdpSocket;
            InetAddress addr = videoUdpAddr;
            if (udp != null && addr != null && !udp.isClosed()) {
                udp.send(new DatagramPacket(data, data.length, addr, videoUdpPort));
                return;
            }
            throw new IOException("Erya 视频通道未连接");
        }
    }

    private void sendMirrorStopQuietly() {
        try {
            if (connected) {
                writeVideoRaw(KoveEryaProtocol.stop());
            }
        } catch (Exception ignored) {}
    }

    private DatagramSocket openUdpSocket(String host) throws IOException {
        if (context == null || "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
            return new DatagramSocket();
        }
        return KoveWifiNetworkBinder.openClusterUdpSocket(context, host);
    }

    private Socket openSocket(String host, int port, int timeoutMs) throws IOException {
        if (context == null || "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)) {
            Socket s = new Socket();
            s.connect(new java.net.InetSocketAddress(host, port), timeoutMs);
            return s;
        }
        return KoveWifiNetworkBinder.openClusterSocket(context, host, port, timeoutMs);
    }

    private String resolveTargetIp() {
        if (configuredIp != null && !configuredIp.isEmpty()) return configuredIp;
        if (context != null) {
            String saved = DiPlayConfigOptimizer.getKoveTargetIp(context);
            if (saved != null && !saved.trim().isEmpty()) return saved.trim();
            List<String> gws = KoveWifiNetworkBinder.discoverCandidateGateways(context);
            if (!gws.isEmpty()) return gws.get(0);
        }
        return "";
    }

    private void closeSockets() {
        Socket v = videoTcpSocket;
        videoTcpSocket = null;
        videoTcpOut = null;
        if (v != null) {
            try { v.close(); } catch (Exception ignored) {}
        }
        DatagramSocket u = videoUdpSocket;
        videoUdpSocket = null;
        if (u != null) {
            try { u.close(); } catch (Exception ignored) {}
        }
        Socket c = controlSocket;
        controlSocket = null;
        if (c != null) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    private void dispatchCallback(Runnable r) {
        if (mainHandler != null) {
            mainHandler.post(r);
        } else {
            r.run();
        }
    }

    private void updateStatus(String text) {
        statusText = text;
        for (Listener l : listeners) {
            dispatchCallback(() -> l.onEryaStatusChanged(text));
        }
    }

    private void notifyConnected(int w, int h, int fps, int bps, boolean h264, boolean vbr, String label) {
        for (Listener l : listeners) {
            dispatchCallback(() -> l.onEryaConnected(w, h, fps, bps, h264, vbr, label));
        }
    }

    private void notifyDisconnected(String reason) {
        for (Listener l : listeners) {
            dispatchCallback(() -> l.onEryaDisconnected(reason));
        }
    }

    private void notifyNeedKeyframe() {
        for (Listener l : listeners) {
            dispatchCallback(l::onEryaNeedKeyframe);
        }
    }
}
