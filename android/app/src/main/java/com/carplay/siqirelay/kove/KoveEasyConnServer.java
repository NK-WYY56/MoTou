package com.carplay.siqirelay.kove;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * EasyConn / CarbitLink (PXC) cluster server for Kove 450RR 亿联仪表.
 * Listens on 10922 (control), 10921 (media), 10920 (video), probes cluster on 10930
 * (via _EasyConn._tcp NSD or Wi-Fi gateway), completes RSA identity & SN check,
 * and delivers pull-paced Annex-B H.264 frames upon command 114 (dataNext).
 */
public class KoveEasyConnServer {
    private static final String TAG = "KoveEasyConnServer";
    private static final String DEFAULT_PACKAGE = "net.easyconn.carman";
    private static final int MAX_QUEUE_FRAMES = 12;

    private static final class QueuedFrame {
        final byte[] data;
        final boolean isKeyframe;

        QueuedFrame(byte[] data, boolean isKeyframe) {
            this.data = data;
            this.isKeyframe = isKeyframe;
        }
    }

    public static int recommendedBitrate(int width, int height, int fps) {
        int pixels = Math.max(1, width * height);
        int base;
        if (pixels <= 420_000) {
            base = 1_400_000;
        } else if (pixels <= 650_000) {
            base = 1_800_000;
        } else {
            base = 2_200_000;
        }
        int safeFps = Math.max(15, Math.min(30, fps));
        return Math.max(1_000_000, Math.min(2_500_000, base * safeFps / 25));
    }

    public interface Listener {
        void onEasyConnConnected(int width, int height, int fps, String label);
        void onEasyConnDisconnected(String reason);
        void onEasyConnNeedKeyframe();
        void onEasyConnStatus(String status);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object frameLock = new Object();

    private Thread sessionThread;
    private ServerSocket controlServer;
    private ServerSocket mediaServer;
    private ServerSocket videoServer;
    private final List<Socket> activeSockets = new ArrayList<>();

    private volatile boolean connected = false;
    private volatile boolean mediaStarted = false;
    private volatile boolean hasNegotiatedCapture = false;
    private volatile int negotiatedWidth = 1280;
    private volatile int negotiatedHeight = 640;
    private volatile int clusterReportedWidth = 1280;
    private volatile int clusterReportedHeight = 640;
    private volatile int targetFps = 30;
    private volatile long sentFrames = 0L;
    private volatile long sentBytes = 0L;
    private volatile long congestionResets = 0L;
    private volatile String statusText = "等待连接 450RR（亿联仪表）";
    private volatile String activePackageName = DEFAULT_PACKAGE;
    private volatile String hintedDashIp = "";
    private final Object retryWakeLock = new Object();
    private volatile Socket videoClient;
    private volatile Socket primaryControlClient;
    private volatile Socket reverseControlClient;
    private volatile long videoLostSinceMs = 0L;

    private final ArrayDeque<QueuedFrame> frameQueue = new ArrayDeque<>();
    private boolean waitingForIdr = true;
    private long lastCongestionRequestMs = 0L;

    public KoveEasyConnServer(Context context) {
        this.context = context.getApplicationContext();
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

    public long getCongestionResets() {
        return congestionResets;
    }

    public String getStatusText() {
        return statusText;
    }

    /** Supplies an exact dash IPv4 learned from EC-BTP BLE (0x53), WifiNetworkSpecifier, or P2P GO. */
    public void hintDashIp(String ip) {
        if (ip == null) return;
        String clean = ip.trim();
        if (clean.isEmpty() || !KoveEcBtpProtocol.isValidIpv4(clean)) return;
        this.hintedDashIp = clean;
        MoTouDiagnosticLogger.log("EASYCONN", "收到仪表 IP 提示: " + clean + "，立即触发探测");
        notifyNetworkChanged();
    }

    public void notifyNetworkChanged() {
        synchronized (retryWakeLock) {
            retryWakeLock.notifyAll();
        }
    }

    private void sleepInterruptibly(long ms) throws InterruptedException {
        synchronized (retryWakeLock) {
            retryWakeLock.wait(ms);
        }
    }

    public void forceKeyframe() {
        synchronized (frameLock) {
            waitingForIdr = true;
            frameQueue.clear();
            frameLock.notifyAll();
        }
        for (Listener l : listeners) {
            mainHandler.post(l::onEasyConnNeedKeyframe);
        }
    }

    public void enqueueH264Frame(byte[] annexB, boolean isKeyframe) {
        if (!running.get() || !connected || annexB == null || annexB.length <= 4) {
            return;
        }
        boolean triggerCongestionKf = false;
        synchronized (frameLock) {
            if (waitingForIdr) {
                if (!isKeyframe) {
                    return;
                }
                frameQueue.clear();
                frameQueue.addLast(new QueuedFrame(annexB, true));
                waitingForIdr = false;
                frameLock.notifyAll();
                return;
            }
            if (isKeyframe) {
                if (frameQueue.size() >= 2) {
                    frameQueue.clear();
                }
                frameQueue.addLast(new QueuedFrame(annexB, true));
                frameLock.notifyAll();
                return;
            }
            if (frameQueue.size() >= MAX_QUEUE_FRAMES) {
                frameQueue.clear();
                waitingForIdr = true;
                congestionResets++;
                long now = System.currentTimeMillis();
                if (now - lastCongestionRequestMs >= 1200L) {
                    lastCongestionRequestMs = now;
                    triggerCongestionKf = true;
                }
            } else {
                frameQueue.addLast(new QueuedFrame(annexB, false));
                frameLock.notifyAll();
            }
        }
        if (triggerCongestionKf) {
            String msg = "EasyConn 视频发送队列拥塞 (第 " + congestionResets + " 次)，已清空积压并请求即时 IDR";
            Log.w(TAG, msg);
            MoTouDiagnosticLogger.log("EASYCONN", msg);
            for (Listener l : listeners) {
                mainHandler.post(l::onEasyConnNeedKeyframe);
            }
        }
    }

    public synchronized void syncCustomResolutionConfig() {
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
        boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
        int targetW = lockCustom ? spec.streamWidth : (hasNegotiatedCapture ? clusterReportedWidth : spec.streamWidth);
        int targetH = lockCustom ? spec.streamHeight : (hasNegotiatedCapture ? clusterReportedHeight : spec.streamHeight);
        if (targetW > 0 && targetH > 0 && (negotiatedWidth != targetW || negotiatedHeight != targetH)) {
            negotiatedWidth = targetW;
            negotiatedHeight = targetH;
            forceKeyframe();
            if (connected) {
                final int w = targetW;
                final int h = targetH;
                final int f = targetFps;
                final String label = spec.title;
                for (Listener l : listeners) {
                    mainHandler.post(() -> l.onEasyConnConnected(w, h, f, label));
                }
            }
        }
    }

    public synchronized void start() {
        syncCustomResolutionConfig();
        if (running.get()) return;
        running.set(true);
        connected = false;
        mediaStarted = false;
        sentFrames = 0L;
        sentBytes = 0L;
        congestionResets = 0L;
        updateStatus("正在启动 450RR（亿联仪表）PXC 服务...");
        sessionThread = new Thread(this::runSessionLoop, "KoveEasyConnLoop");
        sessionThread.setDaemon(true);
        sessionThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        connected = false;
        mediaStarted = false;
        synchronized (frameLock) {
            frameQueue.clear();
            waitingForIdr = true;
            frameLock.notifyAll();
        }
        closeAllSockets();
        if (sessionThread != null) {
            sessionThread.interrupt();
            sessionThread = null;
        }
        updateStatus("亿联仪表服务已停止");
    }

    private void runSessionLoop() {
        while (running.get()) {
            try {
                KoveEasyConnProtocol.EasyConnIdentity identity =
                        KoveEasyConnProtocol.EasyConnIdentity.loadOrCreate(context);

                String overrideIp = DiPlayConfigOptimizer.getKoveTargetIp(context);
                if ("192.168.4.1".equals(overrideIp)) {
                    // Default Yunmo/Erya gateway IP should not override EasyConn gateway/NSD unless customized
                    overrideIp = "";
                }

                List<DiscoveredEndpoint> candidates = discoverEndpoints(overrideIp);
                if (!running.get()) break;
                if (candidates.isEmpty()) {
                    String ifaceInfo = KoveWifiNetworkBinder.listLocalWifiInterfacesSummary(context);
                    MoTouDiagnosticLogger.log("EASYCONN", "未发现亿联仪表候选 IP (" + ifaceInfo + ")");
                    updateStatus("等待连入 450RR（亿联仪表）Wi-Fi 热点（可点蓝牙唤醒自动连接）...");
                    sleepInterruptibly(2000);
                    continue;
                }

                startTcpServers();
                DiscoveredEndpoint matched = null;
                IOException lastProbeErr = null;
                for (DiscoveredEndpoint ep : candidates) {
                    if (!running.get()) break;
                    activePackageName = (ep.packageName != null && !ep.packageName.isEmpty())
                            ? ep.packageName : DEFAULT_PACKAGE;
                    updateStatus("正在探测 450RR 亿联仪表 " + ep.address + ":" + ep.probePort + "...");
                    MoTouDiagnosticLogger.log("EASYCONN", "尝试探测 " + ep.address + ":" + ep.probePort
                            + " pkg=" + activePackageName + " (" + KoveWifiNetworkBinder.listLocalWifiInterfacesSummary(context) + ")");
                    try {
                        probeCluster(ep);
                        matched = ep;
                        break;
                    } catch (IOException ioe) {
                        lastProbeErr = ioe;
                        MoTouDiagnosticLogger.log("EASYCONN", "探测 " + ep.address + ":" + ep.probePort + " 失败: " + ioe.getMessage());
                    }
                }
                if (!running.get()) break;
                if (matched == null) {
                    throw lastProbeErr != null ? lastProbeErr : new IOException("探测 10930 失败");
                }

                long deadline = System.currentTimeMillis() + 20_000L;
                while (running.get() && (!mediaStarted || videoClient == null) && System.currentTimeMillis() < deadline) {
                    Thread.sleep(100);
                }
                if (!running.get()) break;
                if (!mediaStarted || videoClient == null) {
                    throw new IOException("亿联仪表未在 20 秒内完成 10920/10921/10922 协商，请在仪表打开手机互联页面");
                }

                connected = true;
                String msg = "已连接 450RR 亿联 (" + negotiatedWidth + "×" + negotiatedHeight + "@" + targetFps + "fps)";
                updateStatus(msg);
                for (Listener l : listeners) {
                    mainHandler.post(() -> l.onEasyConnConnected(negotiatedWidth, negotiatedHeight, targetFps, "凯越 450RR（亿联仪表）"));
                }
                forceKeyframe();

                while (running.get() && connected) {
                    long lostAt = videoLostSinceMs;
                    if (videoClient == null && lostAt > 0L && System.currentTimeMillis() - lostAt > 8_000L) {
                        throw new IOException("亿联视频通道断开超过 8 秒");
                    }
                    Thread.sleep(500);
                }
            } catch (InterruptedException ie) {
                if (!running.get()) break;
            } catch (Throwable t) {
                boolean wasConn = connected;
                connected = false;
                mediaStarted = false;
                closeAllSockets();
                if (running.get()) {
                    String err = t.getMessage() != null ? t.getMessage() : "连接中断";
                    Log.w(TAG, "EasyConn loop notice: " + err);
                    MoTouDiagnosticLogger.log("EASYCONN", "会话异常: " + err);
                    if (wasConn) {
                        for (Listener l : listeners) {
                            mainHandler.post(() -> l.onEasyConnDisconnected(err));
                        }
                    }
                    updateStatus("等待 450RR 亿联仪表：" + err);
                    try { sleepInterruptibly(2000); } catch (InterruptedException ignored) {}
                }
            } finally {
                closeAllSockets();
            }
        }
    }

    private static final class DiscoveredEndpoint {
        final String address;
        final int probePort;
        final String packageName;

        DiscoveredEndpoint(String address, int probePort, String packageName) {
            this.address = address;
            this.probePort = probePort;
            this.packageName = packageName;
        }
    }

    private List<DiscoveredEndpoint> discoverEndpoints(String userIp) {
        List<DiscoveredEndpoint> list = new ArrayList<>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();

        // 1. Explicit manual IP override
        if (userIp != null && !userIp.isEmpty()) {
            addCandidate(list, seen, userIp, KoveEasyConnProtocol.PORT_PROBE, DEFAULT_PACKAGE);
        }

        // 2. NSD _EasyConn._tcp. discovery (with MulticastLock + strict IPv4 filtering)
        DiscoveredEndpoint nsd = discoverNsd(2200);
        if (nsd != null) {
            MoTouDiagnosticLogger.log("EASYCONN", "mDNS 发现亿联仪表: " + nsd.address + ":" + nsd.probePort + " pkg=" + nsd.packageName);
            addCandidate(list, seen, nsd.address, nsd.probePort, nsd.packageName);
        }

        // 3. BLE 0x53 / WifiNetworkSpecifier / P2P GO hinted dash IP
        String hinted = hintedDashIp;
        if (hinted != null && !hinted.isEmpty()) {
            String pkg = nsd != null ? nsd.packageName : DEFAULT_PACKAGE;
            addCandidate(list, seen, hinted, KoveEasyConnProtocol.PORT_PROBE, pkg);
        }

        // 4. All active Wi-Fi / Wi-Fi Direct (p2p-*) / softAP gateways via KoveWifiNetworkBinder
        for (String gw : KoveWifiNetworkBinder.discoverCandidateGateways(context)) {
            addCandidate(list, seen, gw, KoveEasyConnProtocol.PORT_PROBE, DEFAULT_PACKAGE);
        }
        return list;
    }

    private static void addCandidate(List<DiscoveredEndpoint> list, java.util.Set<String> seen,
                                     String ip, int port, String pkg) {
        if (ip == null || ip.isEmpty()) return;
        String key = ip + ":" + port;
        if (seen.add(key)) {
            list.add(new DiscoveredEndpoint(ip, port, pkg != null && !pkg.isEmpty() ? pkg : DEFAULT_PACKAGE));
        }
    }

    private DiscoveredEndpoint discoverNsd(long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final DiscoveredEndpoint[] found = new DiscoveredEndpoint[1];
        NsdManager nsd = null;
        NsdManager.DiscoveryListener listener = null;
        WifiManager.MulticastLock multicastLock = null;
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                try {
                    multicastLock = wm.createMulticastLock("MoTouEasyConnMdns");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                } catch (Exception ignored) {}
            }
            nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return null;
            final NsdManager mgr = nsd;
            listener = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String regType) {}
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) { latch.countDown(); }
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    if (found[0] != null) return;
                    try {
                        mgr.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo s, int err) {}
                            @Override
                            public void onServiceResolved(NsdServiceInfo resolved) {
                                InetAddress host = resolved.getHost();
                                int port = resolved.getPort();
                                // Strictly require IPv4 (reject IPv6 link-local fe80:: that breaks EasyConn TCP probe)
                                if (host instanceof Inet4Address && !host.isLoopbackAddress() && port > 0 && port <= 65535) {
                                    String addr = host.getHostAddress();
                                    if (addr == null || addr.startsWith("127.")) return;
                                    String pkg = DEFAULT_PACKAGE;
                                    Map<String, byte[]> attrs = resolved.getAttributes();
                                    if (attrs != null && attrs.get("packagename") != null) {
                                        String p = new String(attrs.get("packagename"), StandardCharsets.UTF_8).trim();
                                        if (!p.isEmpty()) pkg = p;
                                    }
                                    found[0] = new DiscoveredEndpoint(addr, port, pkg);
                                    latch.countDown();
                                }
                            }
                        });
                    } catch (Exception ignored) {}
                }
            };
            mgr.discoverServices("_EasyConn._tcp.", NsdManager.PROTOCOL_DNS_SD, listener);
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.w(TAG, "EasyConn NSD notice: " + e.getMessage());
        } finally {
            if (nsd != null && listener != null) {
                try { nsd.stopServiceDiscovery(listener); } catch (Exception ignored) {}
            }
            if (multicastLock != null && multicastLock.isHeld()) {
                try { multicastLock.release(); } catch (Exception ignored) {}
            }
        }
        return found[0];
    }

    private void probeCluster(DiscoveredEndpoint ep) throws Exception {
        IOException lastErr = null;
        for (int attempt = 1; attempt <= 2 && running.get(); attempt++) {
            // Bind outgoing probe socket to Wi-Fi/P2P network so Android 4G/5G cellular NEVER hijacks 10930!
            try (Socket sock = KoveWifiNetworkBinder.openClusterSocket(context, ep.address, ep.probePort, 3000)) {
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(4000);
                JSONObject req = new JSONObject();
                req.put("phoneType", "Android");
                req.put("packageName", ep.packageName);
                OutputStream out = sock.getOutputStream();
                out.write(KoveEasyConnProtocol.control(KoveEasyConnProtocol.CMD_PROBE, 0,
                        req.toString().getBytes(StandardCharsets.UTF_8)));
                out.flush();

                KoveEasyConnProtocol.ControlFrame reply = KoveEasyConnProtocol.readControl(sock.getInputStream());
                String txt = KoveEasyConnProtocol.trimNullJson(reply.payload);
                JSONObject ack = new JSONObject(txt);
                if (reply.command == KoveEasyConnProtocol.CMD_PROBE_ACK && ack.optBoolean("status", false)) {
                    Log.i(TAG, "EasyConn probe accepted by " + ep.address + ": " + txt);
                    MoTouDiagnosticLogger.log("EASYCONN", "探测 " + ep.address + ":" + ep.probePort + " 成功: " + txt + "，等待仪表回连 10922/10921/10920");
                    return;
                }
                throw new IOException("仪表拒绝投屏探测: " + txt);
            } catch (IOException ioe) {
                lastErr = ioe;
                if (attempt < 2) Thread.sleep(600);
            }
        }
        throw lastErr != null ? lastErr : new IOException("探测 10930 失败");
    }

    private void startTcpServers() throws IOException {
        closeAllSockets();
        controlServer = createServer(KoveEasyConnProtocol.PORT_CONTROL);
        mediaServer = createServer(KoveEasyConnProtocol.PORT_MEDIA);
        videoServer = createServer(KoveEasyConnProtocol.PORT_VIDEO);

        startAcceptThread(controlServer, KoveEasyConnProtocol.PORT_CONTROL);
        startAcceptThread(mediaServer, KoveEasyConnProtocol.PORT_MEDIA);
        startAcceptThread(videoServer, KoveEasyConnProtocol.PORT_VIDEO);
    }

    private ServerSocket createServer(int port) throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        return ss;
    }

    private void startAcceptThread(ServerSocket ss, int port) {
        Thread t = new Thread(() -> {
            while (running.get() && !ss.isClosed()) {
                try {
                    Socket client = ss.accept();
                    trackSocket(client);
                    client.setTcpNoDelay(true);
                    MoTouDiagnosticLogger.log("EASYCONN", "仪表已回连端口 " + port + " (" + client.getRemoteSocketAddress() + ")");
                    if (port == KoveEasyConnProtocol.PORT_VIDEO) {
                        try { client.setSendBufferSize(65536); } catch (Exception ignored) {}
                        videoClient = client;
                        videoLostSinceMs = 0L;
                        if (connected) {
                            Log.i(TAG, "EasyConn video channel reconnected; requesting keyframe");
                            forceKeyframe();
                        }
                    }
                    new Thread(() -> serveClient(client, port), "EasyConn-" + port).start();
                } catch (IOException e) {
                    if (running.get() && !ss.isClosed()) {
                        Log.w(TAG, "Accept error port " + port + ": " + e.getMessage());
                    }
                    break;
                }
            }
        }, "EasyConnAccept-" + port);
        t.setDaemon(true);
        t.start();
    }

    private void serveClient(Socket socket, int port) {
        final Object writeLock = new Object();
        String channelLabel = port == KoveEasyConnProtocol.PORT_VIDEO
                ? "10920(视频流)"
                : (port == KoveEasyConnProtocol.PORT_MEDIA ? "10921(媒体控制)" : "10922(控制)");
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            if (port == KoveEasyConnProtocol.PORT_CONTROL) {
                KoveEasyConnProtocol.EasyConnIdentity id = KoveEasyConnProtocol.EasyConnIdentity.loadOrCreate(context);
                while (running.get() && !socket.isClosed()) {
                    KoveEasyConnProtocol.ControlFrame req = KoveEasyConnProtocol.readControl(in);
                    if (req.command == KoveEasyConnProtocol.CMD_CHANNEL_CONTROL) {
                        channelLabel = "10922(C2P/0x10000)";
                    } else if (req.command == KoveEasyConnProtocol.CMD_CHANNEL_DATA) {
                        channelLabel = "10922(P2C/0x20000)";
                    }
                    if (handleControl(socket, in, out, writeLock, req, id)) {
                        return;
                    }
                }
            } else {
                while (running.get() && !socket.isClosed()) {
                    KoveEasyConnProtocol.AuxFrame req = KoveEasyConnProtocol.readAuxiliary(in);
                    handleAuxiliary(out, writeLock, port, req);
                }
            }
        } catch (Exception e) {
            if (running.get() && connected) {
                Log.w(TAG, "EasyConn " + channelLabel + " closed: " + e.getMessage());
            }
            if (running.get() && connected && port == KoveEasyConnProtocol.PORT_CONTROL && socket == primaryControlClient) {
                connected = false;
                for (Listener l : listeners) {
                    mainHandler.post(() -> l.onEasyConnDisconnected("仪表断开连接"));
                }
            }
        } finally {
            if (socket == reverseControlClient) {
                reverseControlClient = null;
            }
            if (socket == primaryControlClient) {
                primaryControlClient = null;
            }
            if (port == KoveEasyConnProtocol.PORT_VIDEO && socket == videoClient) {
                videoClient = null;
                if (connected && videoLostSinceMs == 0L) {
                    videoLostSinceMs = System.currentTimeMillis();
                }
            }
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private KoveEasyConnProtocol.ControlFrame p2cExchange(
            Socket socket,
            InputStream in,
            OutputStream out,
            Object writeLock,
            int cmd,
            byte[] payload,
            int timeoutMs) throws IOException {
        socket.setSoTimeout(timeoutMs);
        sendControlLocked(out, writeLock, cmd, 0, payload != null ? payload : new byte[0]);
        return KoveEasyConnProtocol.readControl(in);
    }

    private KoveEasyConnProtocol.ControlFrame p2cExchangeJson(
            Socket socket,
            InputStream in,
            OutputStream out,
            Object writeLock,
            int cmd,
            JSONObject json,
            int timeoutMs) throws IOException {
        return p2cExchange(socket, in, out, writeLock, cmd,
                json.toString().getBytes(StandardCharsets.UTF_8), timeoutMs);
    }

    private void runReverseControlLoop(Socket socket, InputStream in, OutputStream out, Object writeLock)
            throws Exception {
        for (int i = 0; i < 10 && running.get() && !socket.isClosed() && socket == reverseControlClient; i++) {
            if (hasNegotiatedCapture) break;
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ignored) {
                return;
            }
        }

        int curW = Math.max(240, negotiatedWidth);
        int curH = Math.max(240, negotiatedHeight);
        int longSide = Math.max(240, Math.max(curW, curH));
        int shortSide = Math.max(240, Math.min(curW, curH));

        JSONObject appState = new JSONObject();
        appState.put("state", 0);
        appState.put("msg", "");

        JSONObject portrait = new JSONObject();
        portrait.put("displayRotation", 0);
        portrait.put("width", shortSide);
        portrait.put("height", longSide);
        portrait.put("enableAccessibility", false);
        portrait.put("enableAOAHid", false);
        portrait.put("mode", 2);

        JSONObject landscape = new JSONObject();
        landscape.put("displayRotation", 1);
        landscape.put("width", longSide);
        landscape.put("height", shortSide);
        landscape.put("enableAccessibility", false);
        landscape.put("enableAOAHid", false);
        landscape.put("mode", 1);

        JSONObject mask = new JSONObject();
        mask.put("isMaskVisible", false);

        JSONObject mirror = new JSONObject();
        mirror.put("control", 1);

        int[] cmds = new int[] {
                KoveEasyConnProtocol.CMD_APP_STATE,
                KoveEasyConnProtocol.CMD_DISPLAY_PORTRAIT,
                KoveEasyConnProtocol.CMD_DISPLAY_LANDSCAPE,
                KoveEasyConnProtocol.CMD_DISPLAY_SYNC,
                KoveEasyConnProtocol.CMD_MASK_VISIBLE,
                KoveEasyConnProtocol.CMD_MIRROR_CONTROL
        };
        JSONObject[] objs = new JSONObject[] {
                appState, portrait, landscape, null, mask, mirror
        };

        for (int i = 0; i < cmds.length; i++) {
            if (!running.get() || socket.isClosed() || socket != reverseControlClient) return;
            int cmd = cmds[i];
            try {
                KoveEasyConnProtocol.ControlFrame reply = objs[i] != null
                        ? p2cExchangeJson(socket, in, out, writeLock, cmd, objs[i], 3000)
                        : p2cExchange(socket, in, out, writeLock, cmd, new byte[0], 3000);
                if (reply.command != cmd + 1) {
                    Log.w(TAG, String.format("EasyConn P2C 0x%05X reply 0x%08X", cmd, reply.command));
                }
            } catch (java.net.SocketTimeoutException ste) {
                Log.w(TAG, String.format("EasyConn P2C 0x%05X reply timeout; entering keepalive", cmd));
                break;
            }
        }

        Log.i(TAG, "EasyConn 0x20000 P2C startup sequence completed (" + longSide + "x" + shortSide + ")");

        int lastW = curW;
        int lastH = curH;
        boolean heartbeatEnabled = true;
        boolean loggedFirstHB = false;

        while (running.get() && !socket.isClosed() && socket == reverseControlClient) {
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException ie) {
                break;
            }
            if (!running.get() || socket.isClosed() || socket != reverseControlClient) break;

            int nw = Math.max(240, negotiatedWidth);
            int nh = Math.max(240, negotiatedHeight);
            if (hasNegotiatedCapture && (nw != lastW || nh != lastH)) {
                lastW = nw;
                lastH = nh;
                int nextLong = Math.max(240, Math.max(nw, nh));
                int nextShort = Math.max(240, Math.min(nw, nh));

                JSONObject p = new JSONObject();
                p.put("displayRotation", 0);
                p.put("width", nextShort);
                p.put("height", nextLong);
                p.put("enableAccessibility", false);
                p.put("enableAOAHid", false);
                p.put("mode", 2);
                p2cExchangeJson(socket, in, out, writeLock, KoveEasyConnProtocol.CMD_DISPLAY_PORTRAIT, p, 3000);

                JSONObject l = new JSONObject();
                l.put("displayRotation", 1);
                l.put("width", nextLong);
                l.put("height", nextShort);
                l.put("enableAccessibility", false);
                l.put("enableAOAHid", false);
                l.put("mode", 1);
                p2cExchangeJson(socket, in, out, writeLock, KoveEasyConnProtocol.CMD_DISPLAY_LANDSCAPE, l, 3000);

                p2cExchange(socket, in, out, writeLock, KoveEasyConnProtocol.CMD_DISPLAY_SYNC, new byte[0], 3000);
            }

            if (heartbeatEnabled) {
                KoveEasyConnProtocol.ControlFrame hbReply = p2cExchange(
                        socket, in, out, writeLock, KoveEasyConnProtocol.CMD_HEARTBEAT, new byte[0], 4000);
                if (hbReply.command == KoveEasyConnProtocol.CMD_UNSUPPORTED) {
                    heartbeatEnabled = false;
                    socket.setSoTimeout(0);
                    Log.i(TAG, "EasyConn 0x20000 cluster returned 0x80000010 for heartbeat; switching to passive keepalive");
                } else if (!loggedFirstHB) {
                    loggedFirstHB = true;
                    Log.i(TAG, String.format("EasyConn 0x20000 heartbeat ACK ok (0x%08X)", hbReply.command));
                }
            } else {
                socket.setSoTimeout(0);
                KoveEasyConnProtocol.readControl(in);
            }
        }
    }

    private void sendControlLocked(OutputStream out, Object writeLock, int cmd, int identifier, byte[] payload) throws IOException {
        byte[] wire = KoveEasyConnProtocol.control(cmd, identifier, payload);
        synchronized (writeLock) {
            out.write(wire);
            out.flush();
        }
    }

    private void sendControlJsonLocked(OutputStream out, Object writeLock, int cmd, int identifier, JSONObject json) throws IOException {
        sendControlLocked(out, writeLock, cmd, identifier, json.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void sendAuxLocked(OutputStream out, Object writeLock, byte[] wire) throws IOException {
        synchronized (writeLock) {
            out.write(wire);
            out.flush();
        }
    }

    private boolean handleControl(Socket socket, InputStream in, OutputStream out, Object writeLock,
                                  KoveEasyConnProtocol.ControlFrame req,
                                  KoveEasyConnProtocol.EasyConnIdentity id) throws Exception {
        if (req.command == KoveEasyConnProtocol.CMD_UNSUPPORTED || (req.command & 0x0F) == 1) {
            return false;
        }
        switch (req.command) {
            case KoveEasyConnProtocol.CMD_CHANNEL_CONTROL:
                primaryControlClient = socket;
                sendControlLocked(out, writeLock, req.command + 1, req.identifier, new byte[0]);
                return false;
            case KoveEasyConnProtocol.CMD_CHANNEL_DATA:
                reverseControlClient = socket;
                sendControlLocked(out, writeLock, req.command + 1, req.identifier, new byte[0]);
                runReverseControlLoop(socket, in, out, writeLock);
                return true;
            case KoveEasyConnProtocol.CMD_QUERY_SPEED:
            case KoveEasyConnProtocol.CMD_RUNNING_LOG:
            case KoveEasyConnProtocol.CMD_HEARTBEAT:
                sendControlLocked(out, writeLock, req.command + 1, req.identifier, new byte[0]);
                return false;
            case KoveEasyConnProtocol.CMD_TIME_QUERY: {
                long nowMs = System.currentTimeMillis();
                TimeZone tz = TimeZone.getDefault();
                long localMs = nowMs + tz.getOffset(nowMs);
                JSONObject timeReply = new JSONObject();
                timeReply.put("time", nowMs);
                timeReply.put("currentTime", localMs);
                timeReply.put("currentTimeZone", tz.getID());
                sendControlJsonLocked(out, writeLock, req.command + 1, req.identifier, timeReply);
                return false;
            }
            case KoveEasyConnProtocol.CMD_CLIENT_INFO: {
                String jsonStr = KoveEasyConnProtocol.trimNullJson(req.payload);
                JSONObject obj = new JSONObject(jsonStr);
                String huid = obj.optString("HUID", obj.optString("huid", ""));
                if (huid.isEmpty()) throw new IOException("EasyConn 仪表缺少 HUID");
                byte[] sig = id.signRawHuid(huid);
                JSONObject reply = new JSONObject();
                reply.put("pxcVersion", "1.0.2");
                reply.put("phoneUUID", id.phoneId);
                reply.put("phoneBrand", Build.BRAND != null ? Build.BRAND : "Android");
                reply.put("phoneModel", Build.MODEL != null ? Build.MODEL : "Phone");
                reply.put("phoneOsVersion", Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "14");
                reply.put("phoneOs", "Android");
                reply.put("package", activePackageName != null && !activePackageName.isEmpty() ? activePackageName : DEFAULT_PACKAGE);
                reply.put("versionCode", 10100);
                reply.put("token", 0);
                reply.put("pubkey", Base64.encodeToString(id.publicKeyDer(), Base64.NO_WRAP));
                reply.put("encryptedHUID", Base64.encodeToString(sig, Base64.NO_WRAP));
                reply.put("bluetoothName", "MoTou");
                reply.put("supportH264IFrame", true);
                reply.put("supportFunction", 128);
                reply.put("mirrorRequestReconnect", true);
                reply.put("appVersionFingerPrint", "motou");
                sendControlJsonLocked(out, writeLock, req.command + 1, req.identifier, reply);
                Log.i(TAG, "EasyConn control handshake HUID=" + huid + " OK");
                MoTouDiagnosticLogger.log("EASYCONN", "10922 身份认证通过 HUID=" + huid + " pkg=" + activePackageName);
                return false;
            }
            case KoveEasyConnProtocol.CMD_CHECK_SN: {
                String jsonStr = KoveEasyConnProtocol.trimNullJson(req.payload);
                String sn = "";
                try { sn = new JSONObject(jsonStr).optString("sn", ""); } catch (Exception ignored) {}
                sendControlLocked(out, writeLock, req.command + 1, req.identifier, new byte[0]);
                JSONObject res = new JSONObject();
                res.put("isOk", true);
                res.put("errCode", 0);
                res.put("errMsg", "");
                res.put("id", sn);
                res.put("client_set", "easy_conn");
                sendControlJsonLocked(out, writeLock, KoveEasyConnProtocol.CMD_CHECK_SN_RESULT, req.identifier, res);
                return false;
            }
            default: {
                String body = KoveEasyConnProtocol.trimNullJson(req.payload);
                Log.i(TAG, String.format("EasyConn C2P cmd=0x%08X id=%d body=%s", req.command, req.identifier, body));
                sendControlLocked(out, writeLock, req.command + 1, req.identifier, new byte[0]);
                return false;
            }
        }
    }

    private void handleAuxiliary(OutputStream out, Object writeLock, int port, KoveEasyConnProtocol.AuxFrame req) throws Exception {
        switch (req.command) {
            case KoveEasyConnProtocol.AUX_CONFIG_CAPTURE: {
                KoveEasyConnProtocol.CaptureConfig cfg = KoveEasyConnProtocol.parseCaptureConfiguration(req.payload);
                clusterReportedWidth = cfg.width;
                clusterReportedHeight = cfg.height;
                boolean lockCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(context);
                DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
                int targetW = lockCustom ? spec.streamWidth : cfg.width;
                int targetH = lockCustom ? spec.streamHeight : cfg.height;
                boolean changed = (negotiatedWidth != targetW || negotiatedHeight != targetH || targetFps != cfg.fps);
                negotiatedWidth = targetW;
                negotiatedHeight = targetH;
                targetFps = cfg.fps;
                hasNegotiatedCapture = true;
                KoveEasyConnProtocol.CaptureConfig replyCfg = lockCustom
                        ? new KoveEasyConnProtocol.CaptureConfig(targetW, targetH, cfg.fps, cfg.encoder, cfg.extensionFlag)
                        : cfg;
                sendAuxLocked(out, writeLock, KoveEasyConnProtocol.auxiliary(
                        KoveEasyConnProtocol.AUX_CONFIG_CAPTURE + 1,
                        req.token,
                        KoveEasyConnProtocol.configCaptureReply(replyCfg)));
                forceKeyframe();
                if (lockCustom) {
                    String m = "EasyConn 仪表建议 " + cfg.width + "x" + cfg.height
                            + " -> 已按自定义锁定 " + targetW + "x" + targetH + "@" + cfg.fps + " ext=" + cfg.extensionFlag;
                    Log.i(TAG, m);
                    MoTouDiagnosticLogger.log("EASYCONN", m);
                } else {
                    String m = "EasyConn 协商画幅 " + cfg.width + "x" + cfg.height + "@" + cfg.fps + " ext=" + cfg.extensionFlag;
                    Log.i(TAG, m);
                    MoTouDiagnosticLogger.log("EASYCONN", m);
                }
                if (connected && changed) {
                    final int w = targetW;
                    final int h = targetH;
                    final int f = cfg.fps;
                    final String label = spec.title;
                    for (Listener l : listeners) {
                        mainHandler.post(() -> l.onEasyConnConnected(w, h, f, label));
                    }
                }
                break;
            }
            case KoveEasyConnProtocol.AUX_SCREEN_EVENT:
                break;
            case KoveEasyConnProtocol.AUX_GET_VERSION: {
                byte[] p = new byte[8];
                KoveEasyConnProtocol.writeLE32(3, p, 0);
                KoveEasyConnProtocol.writeLE32(1, p, 4);
                sendAuxLocked(out, writeLock, KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_GET_VERSION + 1, req.token, p));
                break;
            }
            case KoveEasyConnProtocol.AUX_MEDIA_HEARTBEAT:
                sendAuxLocked(out, writeLock, KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_MEDIA_HEARTBEAT + 1, req.token, new byte[0]));
                break;
            case KoveEasyConnProtocol.AUX_CONFIG_EXTEND:
                sendAuxLocked(out, writeLock, KoveEasyConnProtocol.auxiliary(
                        KoveEasyConnProtocol.AUX_CONFIG_EXTEND + 1,
                        req.token,
                        "{\"state\":0,\"supportFunction\":128}".getBytes(StandardCharsets.UTF_8)));
                break;
            case KoveEasyConnProtocol.AUX_DATA_START:
                mediaStarted = true;
                MoTouDiagnosticLogger.log("EASYCONN", "收到仪表 AUX_DATA_START，准备推送视频流");
                sendAuxLocked(out, writeLock, KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_DATA_START + 1, req.token, new byte[0]));
                forceKeyframe();
                break;
            case KoveEasyConnProtocol.AUX_DATA_NEXT: {
                byte[] next = awaitNextFrame(45);
                if (next != null) {
                    sendAuxLocked(out, writeLock, KoveEasyConnProtocol.h264Packet(next));
                    sentFrames++;
                    sentBytes += next.length;
                    if (sentFrames == 1) {
                        MoTouDiagnosticLogger.log("EASYCONN", "已向亿联仪表送出首帧 H.264 (" + next.length + "B)");
                    }
                } else {
                    // 队列暂无新帧时返回标准 4 字节 0，绝不重复发送过期 IDR 破坏 P 帧参考链
                    sendAuxLocked(out, writeLock, new byte[4]);
                }
                break;
            }
            default:
                Log.i(TAG, String.format("EasyConn AUX unknown cmd=0x%04X len=%d port=%d",
                        req.command, req.payload != null ? req.payload.length : 0, port));
                sendAuxLocked(out, writeLock, KoveEasyConnProtocol.auxiliary(
                        KoveEasyConnProtocol.AUX_UNSUPPORTED, req.token, new byte[0]));
                break;
        }
    }

    private byte[] awaitNextFrame(long timeoutMs) {
        synchronized (frameLock) {
            if (frameQueue.isEmpty() && running.get()) {
                try { frameLock.wait(timeoutMs); } catch (InterruptedException ignored) {}
            }
            QueuedFrame f = frameQueue.pollFirst();
            return f != null ? f.data : null;
        }
    }

    private void trackSocket(Socket s) {
        synchronized (activeSockets) {
            activeSockets.add(s);
        }
    }

    private void closeAllSockets() {
        videoClient = null;
        primaryControlClient = null;
        reverseControlClient = null;
        hasNegotiatedCapture = false;
        videoLostSinceMs = 0L;
        try { if (controlServer != null) controlServer.close(); } catch (Exception ignored) {}
        try { if (mediaServer != null) mediaServer.close(); } catch (Exception ignored) {}
        try { if (videoServer != null) videoServer.close(); } catch (Exception ignored) {}
        controlServer = null;
        mediaServer = null;
        videoServer = null;
        synchronized (activeSockets) {
            for (Socket s : activeSockets) {
                try { s.close(); } catch (Exception ignored) {}
            }
            activeSockets.clear();
        }
    }

    private String resolveWifiGateway() {
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                DhcpInfo dhcp = wm.getDhcpInfo();
                if (dhcp != null && dhcp.gateway != 0) {
                    int g = dhcp.gateway;
                    String ip = (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "." + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
                    if (!"0.0.0.0".equals(ip)) return ip;
                }
            }
        } catch (Exception ignored) {}
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (name == null || (!name.startsWith("wlan") && !name.startsWith("ap"))) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        String host = addr.getHostAddress();
                        if (host != null) {
                            int dot = host.lastIndexOf('.');
                            if (dot > 0) return host.substring(0, dot) + ".1";
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void updateStatus(String msg) {
        statusText = msg;
        for (Listener l : listeners) {
            mainHandler.post(() -> l.onEasyConnStatus(msg));
        }
    }
}
