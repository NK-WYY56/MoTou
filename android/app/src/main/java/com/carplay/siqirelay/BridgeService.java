package com.carplay.siqirelay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import com.carplay.siqirelay.carlife.CarLifeLocalReceiver;
import com.carplay.siqirelay.carplay.CarPlayVirtualPipeline;
import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.carplay.PhoneScreenMirrorStreamer;
import com.carplay.siqirelay.carplay.VirtualDisplayStreamer;
import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;
import com.carplay.siqirelay.kove.KoveBleScanner;
import com.carplay.siqirelay.kove.KoveClusterServer;
import com.carplay.siqirelay.kove.KoveEasyConnProvisioner;
import com.carplay.siqirelay.kove.KoveEasyConnServer;
import com.carplay.siqirelay.kove.KoveEryaClient;
import com.carplay.siqirelay.kove.KoveEryaProtocol;
import com.carplay.siqirelay.kove.KoveEryaProvisioner;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;

/**
 * Streamlined Core Motorcycle Projection Foreground Service.
 * Manages all cluster transports (ThinkerRide, EasyConn/PXC, Kove Erya H.264+JPEG, Yunmo 625X)
 * and pure-Android video sources (Local CarLife & Phone Screen Mirroring).
 */
public class BridgeService extends Service {
    private static final String TAG = "BridgeService";
    private static final String CHANNEL_ID = "carplay_siqi_bridge_channel";
    private static final int NOTIF_ID = 4501;

    public class LocalBinder extends Binder {
        public BridgeService getService() {
            return BridgeService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private static volatile BridgeService instance;

    public static BridgeService getInstance() {
        return instance;
    }

    private KoveClusterServer clusterServer;
    private KoveJpegClusterClient jpegClusterClient;
    private KoveEasyConnServer easyConnServer;
    private KoveEasyConnProvisioner easyConnProvisioner;
    private KoveEryaClient eryaClient;
    private KoveEryaProvisioner eryaProvisioner;
    private KoveBleScanner bleScanner;
    private CarLifeLocalReceiver carLifeReceiver;
    private VirtualDisplayStreamer virtualDisplayStreamer;
    private PhoneScreenMirrorStreamer phoneMirrorStreamer;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback wifiNetworkCallback;

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public KoveClusterServer getClusterServer() {
        return clusterServer;
    }

    public KoveJpegClusterClient getJpegClusterClient() {
        return jpegClusterClient;
    }

    public KoveEasyConnServer getEasyConnServer() {
        return easyConnServer;
    }

    public KoveEasyConnProvisioner getEasyConnProvisioner() {
        return easyConnProvisioner;
    }

    public KoveEryaClient getEryaClient() {
        return eryaClient;
    }

    public KoveEryaProvisioner getEryaProvisioner() {
        return eryaProvisioner;
    }

    public void triggerEasyConnBleWake() {
        if (easyConnProvisioner != null) {
            easyConnProvisioner.startOrTriggerWake();
        }
    }

    public void startEryaProvisioning(KoveEryaProtocol.QrConfig cfg, boolean allowAutoBleScan) {
        if (eryaProvisioner != null) {
            if (bleScanner != null) bleScanner.pauseScan();
            eryaProvisioner.startProvisioning(cfg, allowAutoBleScan);
        }
    }

    public CarLifeLocalReceiver getCarLifeReceiver() {
        return carLifeReceiver;
    }

    public PhoneScreenMirrorStreamer getPhoneMirrorStreamer() {
        return phoneMirrorStreamer;
    }

    public synchronized void setProjectionSourceMode(int mode) {
        DiPlayConfigOptimizer.setProjectionSourceMode(this, mode);
        if (mode != DiPlayConfigOptimizer.SOURCE_MODE_MIRROR) {
            stopPhoneMirror();
        }
        if (mode == DiPlayConfigOptimizer.SOURCE_MODE_MIRROR) {
            if (carLifeReceiver != null) carLifeReceiver.stop();
        } else {
            boolean clusterActive = isAnyClusterConnected();
            if (clusterActive && carLifeReceiver != null && !carLifeReceiver.isRunning()) {
                carLifeReceiver.start();
            }
        }
        if (virtualDisplayStreamer != null) {
            virtualDisplayStreamer.notifySourceModeChanged();
        }
    }

    public boolean isAnyClusterConnected() {
        return (clusterServer != null && clusterServer.isAnyClusterActive())
                || (jpegClusterClient != null && jpegClusterClient.isConnected())
                || (easyConnServer != null && easyConnServer.isConnected())
                || (eryaClient != null && eryaClient.isConnected());
    }

    public synchronized void startPhoneMirror(int resultCode, Intent data) {
        if (phoneMirrorStreamer == null) return;
        DiPlayConfigOptimizer.setProjectionSourceMode(this, DiPlayConfigOptimizer.SOURCE_MODE_MIRROR);
        if (carLifeReceiver != null) carLifeReceiver.stop();
        if (virtualDisplayStreamer != null) virtualDisplayStreamer.stop();
        startForegroundForMediaProjection();
        phoneMirrorStreamer.start(resultCode, data);
        if (clusterServer != null && phoneMirrorStreamer.isMirroring()) {
            clusterServer.setVideoControlCallback(phoneMirrorStreamer);
        }
        updateNotification("摩投 · 手机镜像推流中");
    }

    public synchronized void stopPhoneMirror() {
        boolean wasMirroring = phoneMirrorStreamer != null && phoneMirrorStreamer.isMirroring();
        if (phoneMirrorStreamer != null) phoneMirrorStreamer.stop();
        if (wasMirroring) {
            startForegroundSafely();
            if (virtualDisplayStreamer != null) virtualDisplayStreamer.start();
            updateNotification("摩投 服务运行中");
        }
    }

    public synchronized void startCarLifeReceiver() {
        if (carLifeReceiver != null) carLifeReceiver.start();
        if (virtualDisplayStreamer != null) virtualDisplayStreamer.notifySourceModeChanged();
    }

    public synchronized void stopCarLifeReceiver() {
        if (carLifeReceiver != null) carLifeReceiver.stop();
        if (virtualDisplayStreamer != null) virtualDisplayStreamer.notifySourceModeChanged();
    }

    public CarPlayVirtualPipeline getVirtualPipeline() {
        return virtualDisplayStreamer != null ? virtualDisplayStreamer.getPipeline() : null;
    }

    public VirtualDisplayStreamer getVirtualDisplayStreamer() {
        return virtualDisplayStreamer;
    }

    public void notifyBorderPresetUpdated() {
        refreshActiveTransport();
        if (phoneMirrorStreamer != null && phoneMirrorStreamer.isMirroring()) {
            phoneMirrorStreamer.updateResolutionIfRunning();
        } else if (virtualDisplayStreamer != null) {
            virtualDisplayStreamer.updateBorderLayout();
        }
    }

    public synchronized void refreshActiveTransport() {
        DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(this);
        MoTouDiagnosticLogger.log("CONFIG", "刷新传输协议: " + preset.title
                + " (transport=" + preset.transport
                + ", customRes=" + DiPlayConfigOptimizer.isCustomResolutionEnabled(this)
                + ", stream=" + preset.streamWidth + "x" + preset.streamHeight + ")");

        if (clusterServer != null) {
            clusterServer.setVideoOutputSize(preset.streamWidth, preset.streamHeight);
        }

        boolean wantYunmo = preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO;
        boolean wantErya = preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA;
        boolean wantEasyConn = preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN;
        boolean wantThinker = preset.transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE;

        if (jpegClusterClient != null) {
            if (wantYunmo) jpegClusterClient.start(preset);
            else jpegClusterClient.stop();
        }
        if (eryaClient != null) {
            if (wantErya) {
                int vPort = DiPlayConfigOptimizer.getEryaVideoPort(this);
                int cPort = DiPlayConfigOptimizer.getEryaControlPort(this);
                String savedIp = DiPlayConfigOptimizer.getKoveTargetIp(this);
                KoveEryaProtocol.QrConfig savedQr = eryaProvisioner != null ? eryaProvisioner.getSavedQrConfig() : null;
                if (savedQr != null) {
                    vPort = savedQr.videoPort;
                    cPort = savedQr.controlPort;
                    if (savedIp.isEmpty() && !savedQr.ip.isEmpty()) savedIp = savedQr.ip;
                }
                eryaClient.configureEndpoint(savedIp, vPort, cPort, true, true);
                eryaClient.start(preset);
            } else {
                eryaClient.stop();
            }
        }
        if (eryaProvisioner != null) {
            if (wantErya) {
                if (bleScanner != null) bleScanner.pauseScan();
                KoveEryaProtocol.QrConfig savedQr = eryaProvisioner.getSavedQrConfig();
                boolean autoBle = (preset.id == DiPlayConfigOptimizer.MODEL_KOVE_450RR_MANDAO2);
                if (savedQr != null || autoBle) {
                    eryaProvisioner.startProvisioning(savedQr, autoBle);
                }
            } else {
                eryaProvisioner.stop();
            }
        }
        if (easyConnServer != null) {
            if (wantEasyConn) easyConnServer.start();
            else easyConnServer.stop();
        }
        if (easyConnProvisioner != null) {
            if (wantEasyConn) {
                if (bleScanner != null) bleScanner.pauseScan();
                easyConnProvisioner.startOrTriggerWake();
            } else {
                easyConnProvisioner.stop();
            }
        }
        if (bleScanner != null) {
            if (wantThinker) bleScanner.resumeScan();
            else bleScanner.pauseScan();
        }
    }

    public void startBleIfPermitted() {
        DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(this);
        if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
            if (easyConnProvisioner != null) easyConnProvisioner.startOrTriggerWake();
        } else if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA) {
            if (eryaProvisioner != null) {
                KoveEryaProtocol.QrConfig savedQr = eryaProvisioner.getSavedQrConfig();
                boolean autoBle = (preset.id == DiPlayConfigOptimizer.MODEL_KOVE_450RR_MANDAO2);
                if (savedQr != null || autoBle) {
                    eryaProvisioner.startProvisioning(savedQr, autoBle);
                }
            }
        } else if (bleScanner != null) {
            bleScanner.start();
        }
    }

    private void onAnyClusterConnectedAutoStartCarLife() {
        if (bleScanner != null) bleScanner.pauseScan();
        int srcMode = DiPlayConfigOptimizer.getProjectionSourceMode(this);
        if (srcMode == DiPlayConfigOptimizer.SOURCE_MODE_CARLIFE
                && carLifeReceiver != null && !carLifeReceiver.isRunning()) {
            carLifeReceiver.start();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Exception ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        MoTouDiagnosticLogger.getInstance(this).record("SERVICE", "BridgeService 启动");
        createNotificationChannel();
        startForegroundSafely();

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MoTouBridge:StreamingLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(24 * 60 * 60 * 1000L);
            }
        } catch (Exception ignored) {}

        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "MoTouBridge:WifiLowLatencyLock");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "WifiLock notice: " + e.getMessage());
        }

        // 1. ThinkerRide cluster server (17818, 15457, 15456)
        clusterServer = new KoveClusterServer();
        clusterServer.start();
        clusterServer.addListener(new KoveClusterServer.ClusterStateListener() {
            @Override
            public void onClusterConnected(String clientIp) {
                MoTouDiagnosticLogger.log("CLUSTER", "思骑仪表 17818 控制通道已连接 (" + clientIp + ")");
                onAnyClusterConnectedAutoStartCarLife();
            }

            @Override
            public void onClusterDisconnected() {
                MoTouDiagnosticLogger.log("CLUSTER", "思骑仪表 17818 控制通道已断开");
                if (bleScanner != null && !clusterServer.isAnyClusterActive()
                        && DiPlayConfigOptimizer.getActivePresetSpec(BridgeService.this).transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) {
                    bleScanner.resumeScan();
                }
            }

            @Override
            public void onVideoStreamActive() {
                MoTouDiagnosticLogger.log("CLUSTER", "思骑仪表 15456 视频通道已激活");
                onAnyClusterConnectedAutoStartCarLife();
            }

            @Override
            public void onVideoStreamClosed() {
                if (bleScanner != null && !clusterServer.isAnyClusterActive()
                        && DiPlayConfigOptimizer.getActivePresetSpec(BridgeService.this).transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) {
                    bleScanner.resumeScan();
                }
            }

            @Override
            public void onFrameStreamed(long frameCount, long bytesStreamed) {}
        });

        registerWifiNetworkCallback();

        // 2. ThinkerRide BLE scanner
        bleScanner = new KoveBleScanner(this);
        bleScanner.start();

        // 3. Local Android CarLife receiver
        carLifeReceiver = new CarLifeLocalReceiver(this);

        // 4. Yunmo 625X JPEG client, EasyConn PXC server+BLE, Kove Erya dual-mode client+BLE/GO/AP
        try {
            jpegClusterClient = new KoveJpegClusterClient(this);
            jpegClusterClient.addListener(new KoveJpegClusterClient.Listener() {
                @Override
                public void onJpegClusterConnected(int width, int height, int fps, String label) {
                    onAnyClusterConnectedAutoStartCarLife();
                }

                @Override
                public void onJpegClusterDisconnected(String reason) {}

                @Override
                public void onJpegStatusChanged(String status) {}
            });

            easyConnServer = new KoveEasyConnServer(this);
            easyConnProvisioner = new KoveEasyConnProvisioner(this);
            easyConnProvisioner.addListener(new KoveEasyConnProvisioner.Listener() {
                @Override public void onStatusChanged(String status) {}
                @Override public void onDashIpDiscovered(String ip) {
                    if (easyConnServer != null) easyConnServer.hintDashIp(ip);
                }
                @Override public void onDashWifiCredentials(String ssid, String password, boolean isP2p) {
                    MoTouDiagnosticLogger.log("EC-BLE", "已保存亿联热点凭据: " + ssid + " (p2p=" + isP2p + ")");
                }
            });
            easyConnServer.addListener(new KoveEasyConnServer.Listener() {
                @Override
                public void onEasyConnConnected(int width, int height, int fps, String label) {
                    MoTouDiagnosticLogger.log("EASYCONN", "亿联仪表已连接: " + label + " " + width + "x" + height + "@" + fps + "fps");
                    onAnyClusterConnectedAutoStartCarLife();
                }
                @Override public void onEasyConnDisconnected(String reason) {
                    MoTouDiagnosticLogger.log("EASYCONN", "亿联仪表已断开: " + reason);
                }
                @Override public void onEasyConnNeedKeyframe() {}
                @Override public void onEasyConnStatus(String status) {
                    MoTouDiagnosticLogger.log("EASYCONN", status);
                }
            });

            eryaClient = new KoveEryaClient(this);
            eryaProvisioner = new KoveEryaProvisioner(this);
            eryaProvisioner.addListener(new KoveEryaProvisioner.Listener() {
                @Override public void onStatusChanged(String status) {}
                @Override
                public void onEndpointReady(String dashIp, int videoPort, int controlPort, boolean useTcpControl, boolean useTcpVideo) {
                    MoTouDiagnosticLogger.log("ERYA", "建链就绪 -> " + dashIp + ":" + videoPort + "/" + controlPort
                            + " (tcpCtrl=" + useTcpControl + ", tcpVid=" + useTcpVideo + ")");
                    if (eryaClient != null) {
                        eryaClient.configureEndpoint(dashIp, videoPort, controlPort, useTcpControl, useTcpVideo);
                        if (!eryaClient.isRunning()) {
                            eryaClient.start(DiPlayConfigOptimizer.getActivePresetSpec(BridgeService.this));
                        }
                    }
                }
            });
            eryaClient.addListener(new KoveEryaClient.Listener() {
                @Override
                public void onEryaConnected(int width, int height, int fps, int bitrateBps, boolean isH264, boolean preferVbr, String label) {
                    MoTouDiagnosticLogger.log("ERYA", "尔雅仪表已连接: " + label + " " + width + "x" + height + "@" + fps + "fps h264=" + isH264);
                    onAnyClusterConnectedAutoStartCarLife();
                }
                @Override public void onEryaDisconnected(String reason) {
                    MoTouDiagnosticLogger.log("ERYA", "尔雅仪表已断开: " + reason);
                }
                @Override public void onEryaStatusChanged(String status) {}
                @Override public void onEryaNeedKeyframe() {}
            });

            virtualDisplayStreamer = new VirtualDisplayStreamer(this, clusterServer);
            virtualDisplayStreamer.setCarLifeReceiver(carLifeReceiver);
            virtualDisplayStreamer.setJpegClusterClient(jpegClusterClient);
            virtualDisplayStreamer.setEasyConnServer(easyConnServer);
            virtualDisplayStreamer.setEryaClient(eryaClient);

            phoneMirrorStreamer = new PhoneScreenMirrorStreamer(
                    this, clusterServer, jpegClusterClient, easyConnServer, eryaClient);

            virtualDisplayStreamer.start();
            refreshActiveTransport();
            updateNotification("摩投 服务运行中");
        } catch (Exception e) {
            Log.w(TAG, "Video streamer init notice: " + e.getMessage());
        }

        Log.i(TAG, ">>> MoTou BridgeService operational.");
    }

    private void startForegroundForMediaProjection() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        | ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                startForeground(NOTIF_ID, buildNotification("摩投 · 手机镜像运行中"), type);
            } else {
                startForeground(NOTIF_ID, buildNotification("摩投 · 手机镜像运行中"));
            }
        } catch (Exception e) {
            Log.w(TAG, "startForegroundForMediaProjection notice: " + e.getMessage());
            startForegroundSafely();
        }
    }

    private void startForegroundSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        | ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
                startForeground(NOTIF_ID, buildNotification("摩投 服务运行中"), type);
            } else {
                startForeground(NOTIF_ID, buildNotification("摩投 服务运行中"));
            }
        } catch (Exception e) {
            try { startForeground(NOTIF_ID, buildNotification("摩投 服务运行中")); } catch (Exception ignored) {}
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel chan = new NotificationChannel(
                    CHANNEL_ID, "摩投 服务", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(chan);
        }
    }

    private Notification buildNotification(String text) {
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return b.setContentTitle("摩投")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void registerWifiNetworkCallback() {
        try {
            connectivityManager = getSystemService(ConnectivityManager.class);
            if (connectivityManager == null) return;
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
                    : 0;
            wifiNetworkCallback = new ConnectivityManager.NetworkCallback(flags) {
                @Override
                public void onAvailable(Network network) {
                    if (easyConnServer != null && easyConnServer.isRunning()) {
                        easyConnServer.notifyNetworkChanged();
                    }
                    if (bleScanner != null && clusterServer != null && !clusterServer.isAnyClusterActive()
                            && DiPlayConfigOptimizer.getActivePresetSpec(BridgeService.this).transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) {
                        bleScanner.triggerThinkerWakeIfConnected();
                    }
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    if (easyConnServer != null && easyConnServer.isRunning()) {
                        easyConnServer.notifyNetworkChanged();
                    }
                }
            };
            connectivityManager.registerNetworkCallback(request, wifiNetworkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Wi-Fi callback registration notice: " + e.getMessage());
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (connectivityManager != null && wifiNetworkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(wifiNetworkCallback); } catch (Exception ignored) {}
            wifiNetworkCallback = null;
        }
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (carLifeReceiver != null) carLifeReceiver.stop();
        if (virtualDisplayStreamer != null) virtualDisplayStreamer.stop();
        if (phoneMirrorStreamer != null) phoneMirrorStreamer.stop();
        if (bleScanner != null) bleScanner.stop();
        if (easyConnProvisioner != null) easyConnProvisioner.stop();
        if (eryaProvisioner != null) eryaProvisioner.stop();
        if (eryaClient != null) eryaClient.stop();
        if (jpegClusterClient != null) jpegClusterClient.stop();
        if (easyConnServer != null) easyConnServer.stop();
        if (clusterServer != null) clusterServer.stop();
    }
}
