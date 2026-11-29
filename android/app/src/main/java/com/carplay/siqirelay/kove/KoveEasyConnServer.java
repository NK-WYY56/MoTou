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
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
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
    private volatile int negotiatedWidth = 1280;
    private volatile int negotiatedHeight = 640;
    private volatile int targetFps = 30;
    private volatile long sentFrames = 0L;
    private volatile String statusText = "等待连接 450RR（亿联仪表）";
    private volatile Socket videoClient;

    private byte[] latestIdrFrame = null;
    private byte[] queuedFrame = null;
    private boolean waitingForIdr = true;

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

    public String getStatusText() {
        return statusText;
    }

    public void forceKeyframe() {
        synchronized (frameLock) {
            waitingForIdr = true;
            queuedFrame = null;
        }
        for (Listener l : listeners) {
            mainHandler.post(l::onEasyConnNeedKeyframe);
        }
    }

    public void enqueueH264Frame(byte[] annexB, boolean isKeyframe) {
        if (!running.get() || !connected || annexB == null || annexB.length <= 4) {
            return;
        }
        synchronized (frameLock) {
            if (waitingForIdr && !isKeyframe) {
                return;
            }
            if (isKeyframe) {
                waitingForIdr = false;
                latestIdrFrame = annexB;
            }
            queuedFrame = annexB;
            frameLock.notifyAll();
        }
    }

    public synchronized void start() {
        if (running.get()) return;
        running.set(true);
        connected = false;
        mediaStarted = false;
        sentFrames = 0L;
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
            queuedFrame = null;
            latestIdrFrame = null;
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

                DiscoveredEndpoint endpoint = discoverEndpoint(overrideIp);
                if (!running.get()) break;
                if (endpoint == null || endpoint.address.isEmpty()) {
                    updateStatus("等待连入 450RR（亿联仪表）Wi-Fi 热点...");
                    Thread.sleep(2000);
                    continue;
                }

                startTcpServers();
                updateStatus("正在探测 450RR 亿联仪表 " + endpoint.address + ":" + endpoint.probePort + "...");
                probeCluster(endpoint);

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
                    if (wasConn) {
                        for (Listener l : listeners) {
                            mainHandler.post(() -> l.onEasyConnDisconnected(err));
                        }
                    }
                    updateStatus("等待 450RR 亿联仪表：" + err);
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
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

    private DiscoveredEndpoint discoverEndpoint(String userIp) {
        if (userIp != null && !userIp.isEmpty()) {
            return new DiscoveredEndpoint(userIp, KoveEasyConnProtocol.PORT_PROBE, DEFAULT_PACKAGE);
        }
        DiscoveredEndpoint nsd = discoverNsd(2200);
        if (nsd != null) return nsd;

        String gw = resolveWifiGateway();
        if (gw != null && !gw.isEmpty()) {
            return new DiscoveredEndpoint(gw, KoveEasyConnProtocol.PORT_PROBE, DEFAULT_PACKAGE);
        }
        return null;
    }

    private DiscoveredEndpoint discoverNsd(long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final DiscoveredEndpoint[] found = new DiscoveredEndpoint[1];
        NsdManager nsd = null;
        NsdManager.DiscoveryListener listener = null;
        try {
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
                                if (host != null && !host.isLoopbackAddress() && port > 0 && port <= 65535) {
                                    String pkg = DEFAULT_PACKAGE;
                                    Map<String, byte[]> attrs = resolved.getAttributes();
                                    if (attrs != null && attrs.get("packagename") != null) {
                                        String p = new String(attrs.get("packagename"), StandardCharsets.UTF_8).trim();
                                        if (!p.isEmpty()) pkg = p;
                                    }
                                    found[0] = new DiscoveredEndpoint(host.getHostAddress(), port, pkg);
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
        }
        return found[0];
    }

    private void probeCluster(DiscoveredEndpoint ep) throws Exception {
        IOException lastErr = null;
        for (int attempt = 1; attempt <= 3 && running.get(); attempt++) {
            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress(ep.address, ep.probePort), 3000);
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
                    return;
                }
                throw new IOException("仪表拒绝投屏探测: " + txt);
            } catch (IOException ioe) {
                lastErr = ioe;
                Thread.sleep(800);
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
                    if (port == KoveEasyConnProtocol.PORT_VIDEO) {
                        videoClient = client;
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
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            if (port == KoveEasyConnProtocol.PORT_CONTROL) {
                KoveEasyConnProtocol.EasyConnIdentity id = KoveEasyConnProtocol.EasyConnIdentity.loadOrCreate(context);
                while (running.get() && !socket.isClosed()) {
                    KoveEasyConnProtocol.ControlFrame req = KoveEasyConnProtocol.readControl(in);
                    handleControl(out, req, id);
                }
            } else {
                while (running.get() && !socket.isClosed()) {
                    KoveEasyConnProtocol.AuxFrame req = KoveEasyConnProtocol.readAuxiliary(in);
                    handleAuxiliary(out, port, req);
                }
            }
        } catch (Exception e) {
            if (running.get() && connected) {
                Log.w(TAG, "EasyConn port " + port + " closed: " + e.getMessage());
                connected = false;
                for (Listener l : listeners) {
                    mainHandler.post(() -> l.onEasyConnDisconnected("仪表断开连接"));
                }
            }
        }
    }

    private void handleControl(OutputStream out, KoveEasyConnProtocol.ControlFrame req,
                               KoveEasyConnProtocol.EasyConnIdentity id) throws Exception {
        switch (req.command) {
            case KoveEasyConnProtocol.CMD_CHANNEL_CONTROL:
            case KoveEasyConnProtocol.CMD_CHANNEL_DATA:
            case KoveEasyConnProtocol.CMD_QUERY_SPEED:
            case KoveEasyConnProtocol.CMD_HEARTBEAT:
                out.write(KoveEasyConnProtocol.control(req.command + 1, 0, new byte[0]));
                out.flush();
                break;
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
                reply.put("package", DEFAULT_PACKAGE);
                reply.put("versionCode", 10100);
                reply.put("token", 0);
                reply.put("pubkey", Base64.encodeToString(id.publicKeyDer(), Base64.NO_WRAP));
                reply.put("encryptedHUID", Base64.encodeToString(sig, Base64.NO_WRAP));
                reply.put("bluetoothName", "MoTou");
                reply.put("supportH264IFrame", true);
                reply.put("supportFunction", 0);
                reply.put("appVersionFingerPrint", "motou");
                out.write(KoveEasyConnProtocol.control(req.command + 1, 0,
                        reply.toString().getBytes(StandardCharsets.UTF_8)));
                out.flush();
                Log.i(TAG, "EasyConn control handshake HUID=" + huid + " OK");
                break;
            }
            case KoveEasyConnProtocol.CMD_CHECK_SN: {
                String jsonStr = KoveEasyConnProtocol.trimNullJson(req.payload);
                String sn = "";
                try { sn = new JSONObject(jsonStr).optString("sn", ""); } catch (Exception ignored) {}
                out.write(KoveEasyConnProtocol.control(req.command + 1, 0, new byte[0]));
                JSONObject res = new JSONObject();
                res.put("isOk", true);
                res.put("errCode", 0);
                res.put("errMsg", "");
                res.put("id", sn);
                res.put("client_set", "easy_conn");
                out.write(KoveEasyConnProtocol.control(KoveEasyConnProtocol.CMD_CHECK_SN_RESULT, 0,
                        res.toString().getBytes(StandardCharsets.UTF_8)));
                out.flush();
                break;
            }
            default:
                break;
        }
    }

    private void handleAuxiliary(OutputStream out, int port, KoveEasyConnProtocol.AuxFrame req) throws Exception {
        switch (req.command) {
            case KoveEasyConnProtocol.AUX_CONFIG_CAPTURE: {
                KoveEasyConnProtocol.CaptureConfig cfg = KoveEasyConnProtocol.parseCaptureConfiguration(req.payload);
                negotiatedWidth = cfg.width;
                negotiatedHeight = cfg.height;
                targetFps = cfg.fps;
                out.write(KoveEasyConnProtocol.auxiliary(
                        KoveEasyConnProtocol.AUX_CONFIG_CAPTURE + 1,
                        req.token,
                        KoveEasyConnProtocol.configCaptureReply(cfg)));
                out.flush();
                Log.i(TAG, "EasyConn negotiated " + cfg.width + "x" + cfg.height + "@" + cfg.fps);
                break;
            }
            case KoveEasyConnProtocol.AUX_GET_VERSION: {
                byte[] p = new byte[8];
                KoveEasyConnProtocol.writeLE32(3, p, 0);
                KoveEasyConnProtocol.writeLE32(1, p, 4);
                out.write(KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_GET_VERSION + 1, req.token, p));
                out.flush();
                break;
            }
            case KoveEasyConnProtocol.AUX_MEDIA_HEARTBEAT:
                out.write(KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_MEDIA_HEARTBEAT + 1, req.token, new byte[0]));
                out.flush();
                break;
            case KoveEasyConnProtocol.AUX_CONFIG_EXTEND:
                out.write(KoveEasyConnProtocol.auxiliary(
                        KoveEasyConnProtocol.AUX_CONFIG_EXTEND + 1,
                        req.token,
                        "{\"state\":0}".getBytes(StandardCharsets.UTF_8)));
                out.flush();
                break;
            case KoveEasyConnProtocol.AUX_DATA_START:
                mediaStarted = true;
                out.write(KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.AUX_DATA_START + 1, req.token, new byte[0]));
                out.flush();
                break;
            case KoveEasyConnProtocol.AUX_DATA_NEXT: {
                byte[] next = awaitNextFrame(200);
                if (next != null) {
                    out.write(KoveEasyConnProtocol.h264Packet(next));
                    out.flush();
                    sentFrames++;
                }
                break;
            }
            default:
                break;
        }
    }

    private byte[] awaitNextFrame(long timeoutMs) {
        synchronized (frameLock) {
            if (queuedFrame == null && running.get()) {
                try { frameLock.wait(timeoutMs); } catch (InterruptedException ignored) {}
            }
            byte[] f = queuedFrame;
            queuedFrame = null;
            if (f == null && !waitingForIdr) {
                f = latestIdrFrame;
            }
            return f;
        }
    }

    private void trackSocket(Socket s) {
        synchronized (activeSockets) {
            activeSockets.add(s);
        }
    }

    private void closeAllSockets() {
        videoClient = null;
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
