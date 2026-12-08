package com.carplay.siqirelay.diag;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import com.carplay.siqirelay.BridgeService;
import com.carplay.siqirelay.carlife.CarLifeLocalReceiver;
import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.carplay.PhoneScreenMirrorStreamer;
import com.carplay.siqirelay.kove.KoveClusterServer;
import com.carplay.siqirelay.kove.KoveEasyConnServer;
import com.carplay.siqirelay.kove.KoveEryaClient;
import com.carplay.siqirelay.kove.KoveEryaProvisioner;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe Android diagnostic logger, environment self-checker, root-cause analyzer,
 * and .txt report exporter (matching iOS SiqiDiagnosticLogger).
 */
public final class MoTouDiagnosticLogger {
    private static final String TAG = "MoTouDiag";
    private static final int MAX_LINES = 2000;

    public static final class DiagnosisReport {
        public static final int SEVERITY_OK = 0;
        public static final int SEVERITY_WARN = 1;
        public static final int SEVERITY_ERROR = 2;

        public final int severity;
        public final String headline;
        public final String stageSummary;
        public final List<String> likelyCauses;
        public final List<String> suggestions;

        DiagnosisReport(int severity, String headline, String stageSummary,
                        List<String> likelyCauses, List<String> suggestions) {
            this.severity = severity;
            this.headline = headline;
            this.stageSummary = stageSummary;
            this.likelyCauses = likelyCauses;
            this.suggestions = suggestions;
        }
    }

    private static volatile MoTouDiagnosticLogger instance;

    public static MoTouDiagnosticLogger getInstance(Context context) {
        if (instance == null) {
            synchronized (MoTouDiagnosticLogger.class) {
                if (instance == null) {
                    instance = new MoTouDiagnosticLogger(context);
                }
            }
        }
        return instance;
    }

    public static void log(String category, String message) {
        MoTouDiagnosticLogger inst = instance;
        if (inst != null) {
            inst.record(category, message);
        } else {
            Log.i(TAG, "[" + category + "] " + message);
        }
    }

    private final Object lock = new Object();
    private final List<String> lines = new ArrayList<>();
    private final ExecutorService fileExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MoTouDiagFile");
        t.setDaemon(true);
        return t;
    });
    private final long bootElapsedMs = SystemClock.elapsedRealtime();
    private final File currentLogFile;
    private final File prevLogFile;
    private final String previousSessionTail;
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private MoTouDiagnosticLogger(Context context) {
        Context app = context != null ? context.getApplicationContext() : null;
        File cacheDir = app != null ? app.getCacheDir() : null;
        if (cacheDir != null) {
            currentLogFile = new File(cacheDir, "motou-android-diagnostic.log");
            prevLogFile = new File(cacheDir, "motou-android-diagnostic-prev.log");
            previousSessionTail = rotateOldLog();
        } else {
            currentLogFile = null;
            prevLogFile = null;
            previousSessionTail = "";
        }
        record("SESSION", "摩投 Android 诊断日志初始化完成 (" + Build.MANUFACTURER + " " + Build.MODEL + " / Android " + Build.VERSION.RELEASE + ")");
    }

    private String rotateOldLog() {
        if (currentLogFile == null || !currentLogFile.isFile() || currentLogFile.length() <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(currentLogFile), StandardCharsets.UTF_8))) {
            List<String> all = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) {
                all.add(line);
            }
            int from = Math.max(0, all.size() - 120);
            for (int i = from; i < all.size(); i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(all.get(i));
            }
        } catch (Exception ignored) {}
        try {
            if (prevLogFile.exists()) prevLogFile.delete();
            currentLogFile.renameTo(prevLogFile);
        } catch (Exception ignored) {}
        return sb.toString();
    }

    public void record(String category, String message) {
        if (message == null || message.isEmpty()) return;
        String cat = (category == null || category.isEmpty()) ? "APP" : category;
        double rel = Math.max(0.0, (SystemClock.elapsedRealtime() - bootElapsedMs) / 1000.0);
        String line;
        synchronized (lock) {
            String ts = timeFmt.format(new Date());
            line = String.format(Locale.US, "%s [+%.2fs] [%s] %s", ts, rel, cat, message);
            lines.add(line);
            if (lines.size() > MAX_LINES) {
                lines.subList(0, lines.size() - MAX_LINES).clear();
            }
        }
        Log.i(TAG, "[" + cat + "] " + message);
        if (currentLogFile != null) {
            final String writeLine = line + "\n";
            fileExecutor.execute(() -> {
                try (FileOutputStream fos = new FileOutputStream(currentLogFile, true)) {
                    fos.write(writeLine.getBytes(StandardCharsets.UTF_8));
                } catch (Exception ignored) {}
            });
        }
    }

    public List<String> getLinesSnapshot() {
        synchronized (lock) {
            return new ArrayList<>(lines);
        }
    }

    public void clearLogs() {
        synchronized (lock) {
            lines.clear();
        }
        if (currentLogFile != null) {
            fileExecutor.execute(() -> {
                try { currentLogFile.delete(); } catch (Exception ignored) {}
            });
        }
        record("APP", "用户已清空运行日志");
    }

    public String quickHeaderSummary(Context ctx) {
        String wifiIp = findPrimaryWifiIpv4();
        String ver = getAppVersion(ctx);
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(ctx);
        return Build.MANUFACTURER + " " + Build.MODEL
                + " · Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + " · MoTou " + ver
                + " · Wi-Fi=" + (wifiIp != null ? wifiIp : "未连接")
                + " · " + spec.title;
    }

    public void runEnvironmentSelfCheck(Context ctx, BridgeService svc) {
        record("CHECK", "=== 开始本机环境自检 ===");
        record("CHECK", "设备: " + quickHeaderSummary(ctx));
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(ctx);
        int srcMode = DiPlayConfigOptimizer.getProjectionSourceMode(ctx);
        String srcName = srcMode == DiPlayConfigOptimizer.SOURCE_MODE_MIRROR ? "手机镜像" : "本机 CarLife";
        record("CHECK", "当前模式: " + srcName + " | 预设=" + spec.title
                + " (id=" + spec.id + ", transport=" + transportName(spec.transport)
                + ", stream=" + spec.streamWidth + "x" + spec.streamHeight + ")");
        record("NET", "网卡列表: " + networkInterfacesSnapshot());
        record("NET", "Wi-Fi DHCP: " + wifiDhcpSummary(ctx));
        record("CHECK", "权限检查: " + permissionsSummary(ctx));
        if (svc != null) {
            KoveClusterServer cs = svc.getClusterServer();
            KoveEasyConnServer ec = svc.getEasyConnServer();
            KoveEryaClient erya = svc.getEryaClient();
            KoveEryaProvisioner eryaProv = svc.getEryaProvisioner();
            KoveJpegClusterClient jc = svc.getJpegClusterClient();
            CarLifeLocalReceiver cl = svc.getCarLifeReceiver();
            PhoneScreenMirrorStreamer pms = svc.getPhoneMirrorStreamer();
            if (cs != null) {
                record("CLUSTER", "思骑服务: ctrl=" + cs.isClusterControlConnected()
                        + " vid=" + cs.isVideoStreamingActive()
                        + " out=" + cs.getVideoWidth() + "x" + cs.getVideoHeight());
            }
            if (ec != null) {
                record("EASYCONN", "亿联服务: running=" + ec.isRunning()
                        + " conn=" + ec.isConnected()
                        + " negotiated=" + ec.getNegotiatedWidth() + "x" + ec.getNegotiatedHeight() + "@" + ec.getTargetFps() + "fps"
                        + " frames=" + ec.getSentFrames()
                        + " bytes=" + (ec.getSentBytes() / 1024) + "KB"
                        + " congestionResets=" + ec.getCongestionResets()
                        + " status=" + ec.getStatusText());
            }
            if (erya != null) {
                record("ERYA", "尔雅服务: running=" + erya.isRunning()
                        + " conn=" + erya.isConnected()
                        + " mode=" + (erya.isH264Mode() ? "H.264" : "JPEG")
                        + " negotiated=" + erya.getNegotiatedWidth() + "x" + erya.getNegotiatedHeight() + "@" + erya.getTargetFps() + "fps"
                        + " frames=" + erya.getSentFrames()
                        + " status=" + erya.getStatusText()
                        + (eryaProv != null ? (" | prov=" + eryaProv.getStatusText()) : ""));
            }
            if (jc != null) {
                record("JPEG", "Yunmo 625X: conn=" + jc.isConnected()
                        + " frames=" + jc.getSentFrames()
                        + " status=" + jc.getStatusText());
            }
            if (cl != null) {
                record("CARLIFE", "本机 CarLife: running=" + cl.isRunning()
                        + " state=" + cl.getState()
                        + " size=" + cl.getNegotiatedWidth() + "x" + cl.getNegotiatedHeight()
                        + " decoded=" + cl.getDecodedFrames());
            }
            if (pms != null) {
                record("MIRROR", "手机镜像: active=" + pms.isMirroring() + " status=" + pms.getStatusText());
            }
        } else {
            record("CHECK", "BridgeService 暂未绑定");
        }
        record("CHECK", "=== 本机环境自检结束 ===");
    }

    public DiagnosisReport analyze(Context ctx, BridgeService svc) {
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(ctx);
        int srcMode = DiPlayConfigOptimizer.getProjectionSourceMode(ctx);
        String wifiIp = findPrimaryWifiIpv4();
        List<String> missingPerms = getMissingPermissions(ctx);

        KoveClusterServer cs = svc != null ? svc.getClusterServer() : null;
        KoveEasyConnServer ec = svc != null ? svc.getEasyConnServer() : null;
        KoveEryaClient erya = svc != null ? svc.getEryaClient() : null;
        KoveJpegClusterClient jc = svc != null ? svc.getJpegClusterClient() : null;
        CarLifeLocalReceiver cl = svc != null ? svc.getCarLifeReceiver() : null;
        PhoneScreenMirrorStreamer pms = svc != null ? svc.getPhoneMirrorStreamer() : null;

        boolean clusterOk;
        String clusterStage;
        if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
            clusterOk = ec != null && ec.isConnected();
            clusterStage = clusterOk
                    ? ("亿联✓(" + ec.getNegotiatedWidth() + "×" + ec.getNegotiatedHeight() + "@" + ec.getTargetFps() + "fps)")
                    : "亿联·";
        } else if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA) {
            clusterOk = erya != null && erya.isConnected();
            clusterStage = clusterOk
                    ? ("尔雅✓(" + erya.getNegotiatedWidth() + "×" + erya.getNegotiatedHeight()
                    + (erya.isH264Mode() ? " H.264)" : " JPEG)"))
                    : "尔雅·";
        } else if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO) {
            clusterOk = jc != null && jc.isConnected();
            clusterStage = clusterOk ? "云摩✓" : "云摩·";
        } else {
            boolean ctrl = cs != null && cs.isClusterControlConnected();
            boolean vid = cs != null && cs.isVideoStreamingActive();
            clusterOk = ctrl || vid;
            clusterStage = (ctrl ? "17818✓ " : "17818· ") + (vid ? "15456✓" : "15456·");
        }

        boolean sourceOk;
        String sourceStage;
        if (srcMode == DiPlayConfigOptimizer.SOURCE_MODE_MIRROR) {
            sourceOk = pms != null && pms.isMirroring();
            sourceStage = sourceOk ? "镜像✓" : "镜像·";
        } else {
            sourceOk = cl != null && (cl.getState() == CarLifeLocalReceiver.State.STREAMING || cl.hasReceivedVideo());
            sourceStage = sourceOk ? "CarLife✓" : (cl != null && cl.isRunning() ? "CarLife等连" : "CarLife·");
        }

        String strip = (wifiIp != null ? "Wi-Fi✓ " : "Wi-Fi✗ ")
                + (missingPerms.isEmpty() ? "权限✓ " : "权限! ")
                + clusterStage + " " + sourceStage;

        List<String> causes = new ArrayList<>();
        List<String> tips = new ArrayList<>();

        if (wifiIp == null) {
            causes.add("当前未检测到有效无线局域网 IP（未连入仪表热点或系统未分配 IP）");
            tips.add("请先打开车辆电源并进入仪表投屏页，在系统 Wi-Fi 设置连接仪表热点（思骑默认密码 12345678）");
            return new DiagnosisReport(DiagnosisReport.SEVERITY_ERROR, "未连入仪表 Wi-Fi 热点", strip, causes, tips);
        }

        if (!missingPerms.isEmpty()) {
            causes.add("缺少关键运行时权限：" + String.join("、", missingPerms));
            tips.add("请在系统应用权限设置中授予「附近设备 / 蓝牙 / 位置」权限后重试");
        }

        if (!clusterOk) {
            causes.add("仪表端尚未建立连接（当前协议：" + spec.title + " / " + transportName(spec.transport) + "）");
            causes.add("后台若仍开启「思骑出行 / 凯越官方 App」，会抢占仪表控制与视频端口");
            tips.add("先在多任务后台彻底划掉「思骑出行 / 凯越官方 App」");
            tips.add(spec.projectionEntryGuide);
            return new DiagnosisReport(DiagnosisReport.SEVERITY_WARN, "Wi-Fi 已连，等待仪表接入（" + spec.title + "）", strip, causes, tips);
        }

        if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN && ec != null && ec.getCongestionResets() >= 3) {
            causes.add("亿联视频发送队列发生 " + ec.getCongestionResets() + " 次拥塞重置（当前协商 "
                    + ec.getNegotiatedWidth() + "×" + ec.getNegotiatedHeight() + "@" + ec.getTargetFps() + "fps）");
            tips.add("建议关闭手机省电模式，远离强 2.4GHz 干扰，并将诊断日志导出发给作者进一步调优码率");
        }

        if (!sourceOk) {
            causes.add("仪表通道已连接，但投屏源（" + sourceStage + "）尚未出图");
            if (srcMode == DiPlayConfigOptimizer.SOURCE_MODE_MIRROR) {
                tips.add("回到首页点「启动手机镜像」并同意系统录屏权限");
            } else {
                tips.add("打开手机系统自带车联（CarWith / Car+ / Jovi InCar / 荣耀车联）并选 CarLife 无线连接");
            }
            tips.add(spec.projectionEntryGuide);
            return new DiagnosisReport(DiagnosisReport.SEVERITY_WARN, "仪表已连接，等待画面输入", strip, causes, tips);
        }

        causes.add("仪表通道与视频源均已正常连通");
        tips.add(spec.projectionEntryGuide);
        return new DiagnosisReport(DiagnosisReport.SEVERITY_OK, "全链路连接与推流正常", strip, causes, tips);
    }

    public String buildExportReport(Context ctx, BridgeService svc) {
        DiagnosisReport report = analyze(ctx, svc);
        List<String> appLines = getLinesSnapshot();
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(ctx);

        StringBuilder sb = new StringBuilder(16384);
        sb.append("================ 摩投 (MoTou) Android 诊断报告 ================\n");
        sb.append("导出时间: ").append(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(new Date())).append('\n');
        sb.append("设备环境: ").append(quickHeaderSummary(ctx)).append('\n');
        sb.append("当前协议: ").append(spec.title)
                .append(" (id=").append(spec.id)
                .append(", transport=").append(transportName(spec.transport))
                .append(", customRes=").append(DiPlayConfigOptimizer.isCustomResolutionEnabled(ctx))
                .append(", stream=").append(spec.streamWidth).append("x").append(spec.streamHeight).append(")\n");
        sb.append("权限状态: ").append(permissionsSummary(ctx)).append('\n');
        sb.append("当前网卡: ").append(networkInterfacesSnapshot()).append('\n');
        sb.append("Wi-Fi DHCP: ").append(wifiDhcpSummary(ctx)).append('\n');
        if (svc != null && svc.getEasyConnServer() != null && spec.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
            KoveEasyConnServer ec = svc.getEasyConnServer();
            sb.append("亿联统计: connected=").append(ec.isConnected())
                    .append(" negotiated=").append(ec.getNegotiatedWidth()).append("x").append(ec.getNegotiatedHeight())
                    .append("@").append(ec.getTargetFps()).append("fps")
                    .append(" frames=").append(ec.getSentFrames())
                    .append(" bytes=").append(ec.getSentBytes())
                    .append(" congestionResets=").append(ec.getCongestionResets()).append('\n');
        }
        sb.append("\n---------------- 阶段状态 ----------------\n");
        sb.append(report.stageSummary).append('\n');
        sb.append("\n---------------- 自动诊断结论 ----------------\n");
        sb.append("结论: ").append(report.headline).append('\n');
        sb.append("原因分析:\n");
        for (String c : report.likelyCauses) {
            sb.append("  • ").append(c).append('\n');
        }
        sb.append("排查建议:\n");
        for (String s : report.suggestions) {
            sb.append("  • ").append(s).append('\n');
        }
        sb.append("\n---------------- 应用内运行日志 (").append(appLines.size()).append(" 条) ----------------\n");
        if (appLines.isEmpty()) {
            sb.append("(暂无记录，请先点「本机环境自检」或连接一次仪表后再导出)\n");
        } else {
            for (String l : appLines) {
                sb.append(l).append('\n');
            }
        }
        String logcatTail = collectRelevantLogcat(260);
        if (!logcatTail.isEmpty()) {
            sb.append("\n---------------- 系统 Logcat 关键日志 ----------------\n");
            sb.append(logcatTail).append('\n');
        }
        if (previousSessionTail != null && !previousSessionTail.isEmpty()) {
            sb.append("\n---------------- 上次运行残留尾部日志 ----------------\n");
            sb.append(previousSessionTail).append('\n');
        }
        sb.append("==============================================================\n");
        return sb.toString();
    }

    public File writeExportFile(Context ctx, BridgeService svc) throws Exception {
        File dir = new File(ctx.getCacheDir(), "diag_exports");
        if (!dir.exists()) dir.mkdirs();
        // Clean up older export files (> 10)
        File[] existing = dir.listFiles();
        if (existing != null && existing.length > 10) {
            for (File f : existing) {
                try { f.delete(); } catch (Exception ignored) {}
            }
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File outFile = new File(dir, "MoTou-Android-Diag-" + stamp + ".txt");
        String content = buildExportReport(ctx, svc);
        try (FileOutputStream fos = new FileOutputStream(outFile, false)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        return outFile;
    }

    private static String collectRelevantLogcat(int maxLines) {
        Process proc = null;
        try {
            proc = new ProcessBuilder(
                    "logcat", "-d", "-v", "time", "-t", String.valueOf(maxLines),
                    "MoTouDiag:V", "BridgeService:V", "KoveClusterServer:V",
                    "KoveEasyConnServer:V", "KoveEryaClient:V", "KoveJpegCluster:V",
                    "VirtualDisplayStreamer:V", "CarPlayPipeline:V", "PhoneMirrorStreamer:V",
                    "CarLifeLocalReceiver:V", "DiPlayConfigOptimizer:V", "*:W"
            ).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int count = 0;
                while ((line = br.readLine()) != null && count < maxLines) {
                    if (out.length() > 0) out.append('\n');
                    out.append(line);
                    count++;
                }
            }
            proc.waitFor(2, TimeUnit.SECONDS);
            return out.toString();
        } catch (Exception e) {
            return "(logcat 采集不可用: " + e.getMessage() + ")";
        } finally {
            if (proc != null) {
                try { proc.destroy(); } catch (Exception ignored) {}
            }
        }
    }

    private static String getAppVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode;
            return pi.versionName + "(" + code + ")";
        } catch (Exception e) {
            return "?";
        }
    }

    private static String transportName(int t) {
        switch (t) {
            case DiPlayConfigOptimizer.TRANSPORT_EASYCONN: return "EasyConn/PXC";
            case DiPlayConfigOptimizer.TRANSPORT_YUNMO: return "Yunmo-JPEG";
            case DiPlayConfigOptimizer.TRANSPORT_ERYA: return "Erya(H.264/JPEG)";
            default: return "ThinkerRide(思骑)";
        }
    }

    private static List<String> getMissingPermissions(Context ctx) {
        List<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                missing.add("蓝牙连接");
            }
            if (ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                missing.add("蓝牙扫描");
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (ctx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                missing.add("附近Wi-Fi设备");
            }
        }
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing.add("精确位置");
        }
        return missing;
    }

    private static String permissionsSummary(Context ctx) {
        List<String> missing = getMissingPermissions(ctx);
        return missing.isEmpty() ? "关键权限已全部授予" : "缺失: " + String.join(", ", missing);
    }

    private static String wifiDhcpSummary(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return "WifiManager不可用";
            DhcpInfo dhcp = wm.getDhcpInfo();
            if (dhcp == null) return "DHCP为空";
            return "ip=" + intToIp(dhcp.ipAddress) + " gw=" + intToIp(dhcp.gateway) + " mask=" + intToIp(dhcp.netmask);
        } catch (Exception e) {
            return "读取失败: " + e.getMessage();
        }
    }

    private static String intToIp(int i) {
        return (i & 0xFF) + "." + ((i >> 8) & 0xFF) + "." + ((i >> 16) & 0xFF) + "." + ((i >> 24) & 0xFF);
    }

    public static String findPrimaryWifiIpv4() {
        String secondary = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (name == null) continue;
                boolean primary = name.startsWith("wlan") || name.startsWith("ap");
                boolean sec = name.startsWith("swlan") || name.startsWith("p2p");
                if (!primary && !sec) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (primary) return host;
                        if (secondary == null) secondary = host;
                    }
                }
            }
        } catch (Exception ignored) {}
        return secondary;
    }

    public static String networkInterfacesSnapshot() {
        StringBuilder sb = new StringBuilder();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        if (sb.length() > 0) sb.append(' ');
                        sb.append(nif.getName()).append('=').append(addr.getHostAddress());
                        if (nif.isLoopback()) sb.append("[LO]");
                        else if (nif.isPointToPoint()) sb.append("[P2P]");
                    }
                }
            }
        } catch (Exception e) {
            return "枚举失败: " + e.getMessage();
        }
        return sb.length() > 0 ? sb.toString() : "无活跃IPv4接口";
    }
}
