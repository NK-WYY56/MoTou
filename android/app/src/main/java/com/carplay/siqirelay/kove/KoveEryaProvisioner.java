package com.carplay.siqirelay.kove;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Kove Erya multi-mode networking & BLE 0xAAA0 bootstrapper for Android:
 *  1. BLE Bootstrap (2026 450RR 曼岛2 & Erya BLE clusters):
 *     - Connect GATT 0xAAA0 -> Read 0xAAA5 (MAC) -> Write [0x00] to 0xAAA5 -> Read 0xAAA4:
 *         "-3": Bluetooth-only cluster (no Wi-Fi projection)
 *         "-4" or empty: Create 5GHz Wi-Fi Direct GO ("DIRECT-<OEM>-<4digits>", "12345678", band=2);
 *                        fallback to 2.4GHz LocalOnlyHotspot after >5 failures
 *         "-1": Start 2.4GHz LocalOnlyHotspot
 *     - Write SSID -> 0xAAA2 (500ms retry), Password -> 0xAAA3 (100ms retry), "1" -> 0xAAA4
 *     - Poll read 0xAAA1 every 1000ms until valid dash IPv4 appears
 *     - Detect 0xAAA9 (TCP control 11113) & 0xAAAA (TCP vs legacy UDP video 11111)
 *  2. Dash-AP (name == "AP"): WifiNetworkSpecifier join + KoveWifiNetworkBinder bind
 *  3. Wi-Fi Direct P2P (name != "" && name != "AP"): discover & connect peer, obtain GO IP
 */
public class KoveEryaProvisioner {
    private static final String PREF_NAME = "motou_erya_qr_prefs";
    private static final String KEY_SAVED_QR = "erya_saved_qr_url";
    private static final String KEY_SAVED_BLE_MAC = "erya_saved_ble_mac";
    private static final String KEY_SAVED_BLE_NAME = "erya_saved_ble_name";

    public interface Listener {
        void onStatusChanged(String status);
        void onEndpointReady(String dashIp, int videoPort, int controlPort, boolean useTcpControl, boolean useTcpVideo);
    }

    private enum BleStep {
        IDLE,
        READ_MAC,
        WRITE_PLATFORM,
        READ_CAPABILITY,
        WAIT_HOTSPOT,
        WRITE_SSID,
        WRITE_PWD,
        WRITE_TRIGGER,
        POLL_IP,
        DONE
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic charIp;
    private BluetoothGattCharacteristic charSsid;
    private BluetoothGattCharacteristic charPwd;
    private BluetoothGattCharacteristic charOk;
    private BluetoothGattCharacteristic charMac;
    private boolean hasTcpControl = true;
    private boolean useTcpVideo = true;

    private volatile boolean active = false;
    private volatile boolean scanning = false;
    private volatile String statusText = "待启动凯越尔雅建链";
    private volatile BleStep bleStep = BleStep.IDLE;
    private volatile KoveEryaProtocol.QrConfig activeConfig;

    private String hostedSsid = "";
    private String hostedPwd = "";
    private int goCreateFailures = 0;
    private int bleWriteRetries = 0;
    private int ipPollCount = 0;

    // Managed Wi-Fi resources
    private ConnectivityManager.NetworkCallback apSpecifierCallback;
    private Network requestedApNetwork;
    private WifiP2pManager p2pManager;
    private WifiP2pManager.Channel p2pChannel;
    private WifiManager.LocalOnlyHotspotReservation hotspotReservation;

    public KoveEryaProvisioner(Context context) {
        this.context = context.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) bluetoothAdapter = bm.getAdapter();
    }

    public void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public String getStatusText() {
        return statusText;
    }

    public String getSavedQrUrl() {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_SAVED_QR, "");
    }

    public KoveEryaProtocol.QrConfig getSavedQrConfig() {
        return KoveEryaProtocol.parseQrUrl(getSavedQrUrl());
    }

    public void saveQrUrl(String url) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SAVED_QR, url == null ? "" : url.trim())
                .apply();
    }

    public boolean hasBlePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Starts connection provisioning according to saved QR config, or auto-scans for BLE 0xAAA0
     * (for 450RR 曼岛2 riders who haven't scanned a QR yet).
     */
    public synchronized void startProvisioning(KoveEryaProtocol.QrConfig config, boolean allowAutoBleScan) {
        stop();
        active = true;
        activeConfig = config;
        goCreateFailures = 0;
        bleWriteRetries = 0;
        ipPollCount = 0;

        if (config != null) {
            MoTouDiagnosticLogger.log("ERYA-NET", "启动尔雅建链: " + config.summary());
            switch (config.mode) {
                case DASH_AP:
                    startDashApMode(config);
                    return;
                case WIFI_DIRECT_P2P:
                    startWifiDirectP2pMode(config);
                    return;
                case BLE_BOOTSTRAP:
                    startBleBootstrap(config.device);
                    return;
                case DIRECT_IP:
                default:
                    if (!config.ip.isEmpty()) {
                        updateStatus("使用直连地址 " + config.ip + ":" + config.videoPort);
                        notifyEndpointReady(config.ip, config.videoPort, config.controlPort, true, true);
                        return;
                    }
                    break;
            }
        }
        if (allowAutoBleScan) {
            startBleBootstrap("");
        } else {
            updateStatus("请扫描/粘贴凯越仪表二维码，或确保已连入仪表 Wi-Fi");
        }
    }

    @SuppressLint("MissingPermission")
    public synchronized void stop() {
        active = false;
        bleStep = BleStep.IDLE;
        handler.removeCallbacksAndMessages(null);
        stopBleScan();
        closeGatt();
        releaseApSpecifier();
        releaseHotspot();
        releaseP2pGroup();
    }

    // ---- Mode 1: Dash-AP (name == "AP") ----

    @SuppressLint("MissingPermission")
    private void startDashApMode(KoveEryaProtocol.QrConfig cfg) {
        final String targetIp = !cfg.ip.isEmpty() ? cfg.ip : "192.168.1.1";
        if (cfg.ssid.isEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            updateStatus("Dash-AP 模式：请连接「" + cfg.ssid + "」(" + targetIp + ")");
            notifyEndpointReady(targetIp, cfg.videoPort, cfg.controlPort, true, true);
            return;
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        updateStatus("正在自动接入仪表热点「" + cfg.ssid + "」...");
        MoTouDiagnosticLogger.log("ERYA-AP", "WifiNetworkSpecifier 请求接入 " + cfg.ssid + " -> " + targetIp);
        try {
            WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder().setSsid(cfg.ssid);
            if (!cfg.pwd.isEmpty()) b.setWpa2Passphrase(cfg.pwd);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(b.build())
                    .build();
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    requestedApNetwork = network;
                    LinkProperties lp = cm.getLinkProperties(network);
                    String gw = KoveWifiNetworkBinder.extractGatewayFromLinkProperties(lp);
                    String resolvedIp = !cfg.ip.isEmpty() ? cfg.ip : (gw != null ? gw : "192.168.1.1");
                    KoveWifiNetworkBinder.setExplicitClusterNetwork(network, resolvedIp);
                    MoTouDiagnosticLogger.log("ERYA-AP", "已连入仪表热点「" + cfg.ssid + "」，目标 IP=" + resolvedIp);
                    updateStatus("已连入仪表热点「" + cfg.ssid + "」，正在握手投屏...");
                    notifyEndpointReady(resolvedIp, cfg.videoPort, cfg.controlPort, true, true);
                }

                @Override
                public void onUnavailable() {
                    MoTouDiagnosticLogger.log("ERYA-AP", "未能加入仪表热点「" + cfg.ssid + "」");
                    updateStatus("未能自动连入「" + cfg.ssid + "」，请手动连 Wi-Fi 后重试");
                }

                @Override
                public void onLost(Network network) {
                    KoveWifiNetworkBinder.clearExplicitClusterNetwork(network);
                }
            };
            apSpecifierCallback = cb;
            cm.requestNetwork(req, cb, 30_000);
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("ERYA-AP", "WifiNetworkSpecifier 异常: " + e.getMessage());
            updateStatus("Dash-AP 建链异常: " + e.getMessage());
        }
    }

    // ---- Mode 2: Wi-Fi Direct P2P (name non-empty && != "AP") ----

    @SuppressLint("MissingPermission")
    private void startWifiDirectP2pMode(KoveEryaProtocol.QrConfig cfg) {
        updateStatus("正在通过 Wi-Fi Direct 搜寻仪表「" + cfg.name + "」...");
        MoTouDiagnosticLogger.log("ERYA-P2P", "开始发现 Wi-Fi Direct 设备: " + cfg.name);
        try {
            ensureP2pChannel();
            if (p2pManager == null || p2pChannel == null) {
                updateStatus("当前设备不支持 Wi-Fi Direct");
                return;
            }
            p2pManager.discoverPeers(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    handler.postDelayed(() -> queryPeersAndConnect(cfg, 0), 1200L);
                }

                @Override
                public void onFailure(int reason) {
                    MoTouDiagnosticLogger.log("ERYA-P2P", "discoverPeers 失败 reason=" + reason);
                    updateStatus("Wi-Fi Direct 搜寻失败 (code=" + reason + ")，请确保已开 Wi-Fi 与定位");
                }
            });
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("ERYA-P2P", "Wi-Fi Direct 异常: " + e.getMessage());
            updateStatus("Wi-Fi Direct 异常: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void queryPeersAndConnect(KoveEryaProtocol.QrConfig cfg, int attempt) {
        if (!active || p2pManager == null || p2pChannel == null) return;
        p2pManager.requestPeers(p2pChannel, peerList -> {
            if (!active) return;
            WifiP2pDevice matched = null;
            if (peerList != null) {
                for (WifiP2pDevice d : peerList.getDeviceList()) {
                    if (d.deviceName != null && (d.deviceName.equalsIgnoreCase(cfg.name)
                            || d.deviceName.contains(cfg.name))) {
                        matched = d;
                        break;
                    }
                }
            }
            if (matched != null) {
                WifiP2pConfig p2pCfg = new WifiP2pConfig();
                p2pCfg.deviceAddress = matched.deviceAddress;
                MoTouDiagnosticLogger.log("ERYA-P2P", "匹配到 P2P 仪表 " + matched.deviceName + " [" + matched.deviceAddress + "]，发起连接");
                updateStatus("正在直连仪表「" + matched.deviceName + "」...");
                p2pManager.connect(p2pChannel, p2pCfg, new WifiP2pManager.ActionListener() {
                    @Override
                    public void onSuccess() {
                        pollP2pConnectionInfo(cfg, 0);
                    }

                    @Override
                    public void onFailure(int reason) {
                        MoTouDiagnosticLogger.log("ERYA-P2P", "P2P connect 失败 reason=" + reason);
                        updateStatus("P2P 连接失败 (code=" + reason + ")，请重试");
                    }
                });
            } else if (attempt < 10) {
                handler.postDelayed(() -> queryPeersAndConnect(cfg, attempt + 1), 1500L);
            } else {
                updateStatus("未在附近找到 Wi-Fi Direct 仪表「" + cfg.name + "」");
            }
        });
    }

    @SuppressLint("MissingPermission")
    private void pollP2pConnectionInfo(KoveEryaProtocol.QrConfig cfg, int attempt) {
        if (!active || p2pManager == null || p2pChannel == null) return;
        p2pManager.requestConnectionInfo(p2pChannel, info -> {
            if (!active) return;
            if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                String goIp = info.groupOwnerAddress.getHostAddress();
                MoTouDiagnosticLogger.log("ERYA-P2P", "Wi-Fi Direct 组网成功，仪表 GO IP=" + goIp);
                updateStatus("已直连仪表 P2P（" + goIp + "），正在握手...");
                notifyEndpointReady(goIp, cfg.videoPort, cfg.controlPort, true, true);
            } else if (attempt < 12) {
                handler.postDelayed(() -> pollP2pConnectionInfo(cfg, attempt + 1), 1000L);
            } else {
                updateStatus("Wi-Fi Direct 等待仪表群主 IP 超时");
            }
        });
    }

    // ---- Mode 3: BLE 0xAAA0 Bootstrap (2026 450RR 曼岛2) ----

    @SuppressLint("MissingPermission")
    private void startBleBootstrap(String expectedDeviceName) {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            updateStatus("请开启手机蓝牙以完成 450RR 曼岛二代 / 尔雅蓝牙引导");
            return;
        }
        if (!hasBlePermissions()) {
            updateStatus("未授予蓝牙权限，无法完成尔雅 BLE 0xAAA0 引导");
            return;
        }
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        if (bleScanner == null) return;
        scanning = true;
        String hint = (expectedDeviceName != null && !expectedDeviceName.isEmpty())
                ? "「" + expectedDeviceName + "」" : "凯越尔雅仪表 (0xAAA0 / KY_*_BLE)";
        updateStatus("正在蓝牙扫描 " + hint + "...");
        MoTouDiagnosticLogger.log("ERYA-BLE", "开始扫描尔雅 BLE 0xAAA0，目标=" + expectedDeviceName);
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            bleScanner.startScan(null, settings, bleScanCallback);
        } catch (Exception e) {
            scanning = false;
            MoTouDiagnosticLogger.log("ERYA-BLE", "扫描启动失败: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void stopBleScan() {
        if (!scanning || bleScanner == null) return;
        scanning = false;
        try { bleScanner.stopScan(bleScanCallback); } catch (Exception ignored) {}
    }

    private final ScanCallback bleScanCallback = new ScanCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onScanResult(int callbackType, ScanResult result) {
            if (!active || gatt != null) return;
            BluetoothDevice dev = result.getDevice();
            if (dev == null) return;
            String name = result.getScanRecord() != null ? result.getScanRecord().getDeviceName() : null;
            if ((name == null || name.isEmpty()) && hasBlePermissions()) {
                try { name = dev.getName(); } catch (Exception ignored) {}
            }
            String mac = dev.getAddress();
            KoveEryaProtocol.QrConfig cfg = activeConfig;
            String wantDevice = cfg != null ? cfg.device : "";
            String savedMac = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_SAVED_BLE_MAC, "");

            boolean uuidMatch = result.getScanRecord() != null
                    && result.getScanRecord().getServiceUuids() != null
                    && result.getScanRecord().getServiceUuids().contains(new ParcelUuid(KoveEryaProtocol.BLE_SERVICE_AAA0));
            boolean nameExact = !wantDevice.isEmpty() && name != null && name.equalsIgnoreCase(wantDevice);
            boolean macExact = cfg != null && !cfg.mac.isEmpty() && cfg.mac.equalsIgnoreCase(mac);
            boolean autoKyBle = wantDevice.isEmpty() && name != null
                    && (name.toUpperCase(Locale.US).startsWith("KY_") && name.toUpperCase(Locale.US).contains("BLE"));
            boolean savedMatch = wantDevice.isEmpty() && !savedMac.isEmpty() && savedMac.equalsIgnoreCase(mac);

            if (nameExact || macExact || uuidMatch || autoKyBle || savedMatch) {
                String label = (name != null && !name.isEmpty()) ? name : mac;
                MoTouDiagnosticLogger.log("ERYA-BLE", "发现尔雅仪表蓝牙: " + label + " [" + mac + "] uuid=" + uuidMatch);
                stopBleScan();
                connectBleGatt(dev, label);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            MoTouDiagnosticLogger.log("ERYA-BLE", "BLE 扫描失败 code=" + errorCode);
        }
    };

    @SuppressLint("MissingPermission")
    private synchronized void connectBleGatt(BluetoothDevice device, String label) {
        if (!active || !hasBlePermissions()) return;
        closeGatt();
        updateStatus("正在蓝牙连接「" + label + "」...");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = device.connectGatt(context, false, gattCallback);
            }
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("ERYA-BLE", "connectGatt 异常: " + e.getMessage());
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_SAVED_BLE_MAC, g.getDevice().getAddress())
                        .putString(KEY_SAVED_BLE_NAME, g.getDevice().getName() != null ? g.getDevice().getName() : "")
                        .apply();
                MoTouDiagnosticLogger.log("ERYA-BLE", "尔雅蓝牙已连接，请求 MTU 185 并发现 0xAAA0 服务");
                updateStatus("尔雅蓝牙已连接，正在发现 0xAAA0 引导服务...");
                if (!g.requestMtu(185)) {
                    g.discoverServices();
                }
            } else {
                MoTouDiagnosticLogger.log("ERYA-BLE", "尔雅蓝牙断开 status=" + status + " step=" + bleStep);
                closeGatt();
                if (active && bleStep != BleStep.DONE) {
                    updateStatus("尔雅蓝牙断开，3 秒后重试扫描...");
                    handler.postDelayed(() -> {
                        if (active && gatt == null) {
                            KoveEryaProtocol.QrConfig cfg = activeConfig;
                            startBleBootstrap(cfg != null ? cfg.device : "");
                        }
                    }, 3000L);
                }
            }
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            g.discoverServices();
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) return;
            BluetoothGattService svc = g.getService(KoveEryaProtocol.BLE_SERVICE_AAA0);
            if (svc == null) {
                MoTouDiagnosticLogger.log("ERYA-BLE", "设备不含 0xAAA0 服务，忽略并继续扫描");
                closeGatt();
                if (active) {
                    KoveEryaProtocol.QrConfig cfg = activeConfig;
                    handler.postDelayed(() -> startBleBootstrap(cfg != null ? cfg.device : ""), 2500L);
                }
                return;
            }
            charIp = svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_IP_AAA1);
            charSsid = svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_SSID_AAA2);
            charPwd = svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_PWD_AAA3);
            charOk = svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_OK_AAA4);
            charMac = svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_MAC_AAA5);
            hasTcpControl = (svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_TCP_CTRL_AAA9) != null);
            useTcpVideo = (svc.getCharacteristic(KoveEryaProtocol.BLE_CHAR_TCP_MIRROR_AAAA) != null);
            MoTouDiagnosticLogger.log("ERYA-BLE", "已发现 0xAAA0: hasTcpControl(AAA9)=" + hasTcpControl
                    + ", useTcpVideo(AAAA)=" + useTcpVideo);

            if (charMac != null) {
                bleStep = BleStep.READ_MAC;
                g.readCharacteristic(charMac);
            } else if (charOk != null) {
                bleStep = BleStep.READ_CAPABILITY;
                g.readCharacteristic(charOk);
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            handleCharRead(g, c, c.getValue(), status);
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
            handleCharRead(g, c, value, status);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            handleCharWrite(g, c, status);
        }
    };

    @SuppressLint("MissingPermission")
    private void handleCharRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value, int status) {
        if (!active || g != gatt) return;
        String text = value != null ? new String(value, StandardCharsets.UTF_8).trim() : "";
        if (bleStep == BleStep.READ_MAC) {
            MoTouDiagnosticLogger.log("ERYA-BLE", "读取 0xAAA5 MAC=" + text + " -> 写入 Android 平台标志 [0x00]");
            bleStep = BleStep.WRITE_PLATFORM;
            writeCharacteristicBytes(g, charMac, new byte[]{0x00});
        } else if (bleStep == BleStep.READ_CAPABILITY) {
            MoTouDiagnosticLogger.log("ERYA-BLE", "读取 0xAAA4 联网能力标志=\"" + text + "\"");
            if ("-3".equals(text)) {
                updateStatus("当前仪表仅支持蓝牙（0xAAA4=-3），不支持 Wi-Fi 投屏");
                bleStep = BleStep.DONE;
                closeGatt();
                return;
            }
            bleStep = BleStep.WAIT_HOTSPOT;
            if ("-1".equals(text)) {
                startLocalOnlyHotspot24G();
            } else {
                // "-4" or empty -> 5GHz Wi-Fi Direct GO (fallback to 2.4GHz LocalOnlyHotspot after >5 failures)
                goCreateFailures = 0;
                create5GhzWifiDirectGroup();
            }
        } else if (bleStep == BleStep.POLL_IP) {
            ipPollCount++;
            String clean = text.replace("\0", "").trim();
            MoTouDiagnosticLogger.log("ERYA-BLE", "轮询 0xAAA1 (#" + ipPollCount + "): \"" + clean + "\"");
            if (clean.contains(".")
                    && !"0.0.0.0".equals(clean)
                    && !"1".equals(clean)
                    && !"2".equals(clean)
                    && KoveEcBtpProtocol.isValidIpv4(clean)) {
                bleStep = BleStep.DONE;
                KoveEryaProtocol.QrConfig cfg = activeConfig;
                int vPort = cfg != null ? cfg.videoPort : KoveEryaProtocol.DEFAULT_VIDEO_PORT;
                int cPort = cfg != null ? cfg.controlPort : KoveEryaProtocol.DEFAULT_CONTROL_PORT;
                MoTouDiagnosticLogger.log("ERYA-BLE", "拿到仪表 IP=" + clean
                        + " (tcpCtrl=" + hasTcpControl + ", tcpVideo=" + useTcpVideo + ")");
                updateStatus("仪表已连入手机热点（IP " + clean + "），正在建立" + (useTcpVideo ? "TCP" : "UDP") + "投屏通道...");
                notifyEndpointReady(clean, vPort, cPort, hasTcpControl, useTcpVideo);
            } else if (ipPollCount < 45) {
                handler.postDelayed(this::pollDashIpOnce, 1000L);
            } else {
                updateStatus("等待仪表连入热点获取 IP 超时（请确认仪表已开启互联界面）");
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void handleCharWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
        if (!active || g != gatt) return;
        boolean ok = (status == BluetoothGatt.GATT_SUCCESS);
        if (bleStep == BleStep.WRITE_PLATFORM) {
            MoTouDiagnosticLogger.log("ERYA-BLE", "0xAAA5 写入完成 (ok=" + ok + ") -> 读取 0xAAA4 能力标志");
            if (charOk != null) {
                bleStep = BleStep.READ_CAPABILITY;
                g.readCharacteristic(charOk);
            }
        } else if (bleStep == BleStep.WRITE_SSID) {
            if (ok) {
                bleWriteRetries = 0;
                bleStep = BleStep.WRITE_PWD;
                MoTouDiagnosticLogger.log("ERYA-BLE", "0xAAA2 写入 SSID 成功 -> 写入密码到 0xAAA3");
                handler.postDelayed(() -> {
                    if (active && gatt != null && charPwd != null) {
                        writeCharacteristicBytes(gatt, charPwd, hostedPwd.getBytes(StandardCharsets.UTF_8));
                    }
                }, 100L);
            } else if (bleWriteRetries < 6) {
                bleWriteRetries++;
                handler.postDelayed(() -> {
                    if (active && gatt != null && charSsid != null) {
                        writeCharacteristicBytes(gatt, charSsid, hostedSsid.getBytes(StandardCharsets.UTF_8));
                    }
                }, 500L);
            } else {
                updateStatus("向仪表写入热点名称 (0xAAA2) 失败");
            }
        } else if (bleStep == BleStep.WRITE_PWD) {
            if (ok) {
                bleWriteRetries = 0;
                bleStep = BleStep.WRITE_TRIGGER;
                MoTouDiagnosticLogger.log("ERYA-BLE", "0xAAA3 写入密码成功 -> 写入 \"1\" 到 0xAAA4 触发仪表连 Wi-Fi");
                handler.postDelayed(() -> {
                    if (active && gatt != null && charOk != null) {
                        writeCharacteristicBytes(gatt, charOk, new byte[]{0x31});
                    }
                }, 100L);
            } else if (bleWriteRetries < 6) {
                bleWriteRetries++;
                handler.postDelayed(() -> {
                    if (active && gatt != null && charPwd != null) {
                        writeCharacteristicBytes(gatt, charPwd, hostedPwd.getBytes(StandardCharsets.UTF_8));
                    }
                }, 100L);
            } else {
                updateStatus("向仪表写入热点密码 (0xAAA3) 失败");
            }
        } else if (bleStep == BleStep.WRITE_TRIGGER) {
            MoTouDiagnosticLogger.log("ERYA-BLE", "0xAAA4 写入 \"1\" 完成 (ok=" + ok + ") -> 每 1s 轮询 0xAAA1 读取仪表 IP");
            updateStatus("已通知仪表接入「" + hostedSsid + "」，等待仪表获取 IP...");
            bleStep = BleStep.POLL_IP;
            ipPollCount = 0;
            handler.postDelayed(this::pollDashIpOnce, 1000L);
        }
    }

    @SuppressLint("MissingPermission")
    private void pollDashIpOnce() {
        if (!active || gatt == null || charIp == null || bleStep != BleStep.POLL_IP) return;
        try {
            if (!gatt.readCharacteristic(charIp)) {
                handler.postDelayed(this::pollDashIpOnce, 1000L);
            }
        } catch (Exception e) {
            handler.postDelayed(this::pollDashIpOnce, 1000L);
        }
    }

    @SuppressLint("MissingPermission")
    private void create5GhzWifiDirectGroup() {
        if (!active) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startLocalOnlyHotspot24G();
            return;
        }
        ensureP2pChannel();
        if (p2pManager == null || p2pChannel == null) {
            startLocalOnlyHotspot24G();
            return;
        }
        String rawMfg = Build.MANUFACTURER != null ? Build.MANUFACTURER.replaceAll("[^A-Za-z0-9]", "") : "Android";
        if (rawMfg.isEmpty()) rawMfg = "Phone";
        if (rawMfg.length() > 10) rawMfg = rawMfg.substring(0, 10);
        int digits = 1000 + new Random().nextInt(9000);
        String networkName = "DIRECT-" + rawMfg + "-" + digits;
        String passphrase = "12345678";

        updateStatus("正在创建 5GHz Wi-Fi Direct 热点「" + networkName + "」...");
        MoTouDiagnosticLogger.log("ERYA-GO", "createGroup 5GHz: ssid=" + networkName + " (attempt=" + (goCreateFailures + 1) + ")");

        try {
            // Remove any stale group first before creating fresh 5GHz GO
            p2pManager.removeGroup(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { submit5GhzCreateGroup(networkName, passphrase); }
                @Override public void onFailure(int reason) { submit5GhzCreateGroup(networkName, passphrase); }
            });
        } catch (Exception e) {
            on5GhzGroupFailed("removeGroup 异常: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void submit5GhzCreateGroup(String networkName, String passphrase) {
        if (!active || p2pManager == null || p2pChannel == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        try {
            WifiP2pConfig config = new WifiP2pConfig.Builder()
                    .setNetworkName(networkName)
                    .setPassphrase(passphrase)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .enablePersistentMode(false)
                    .build();
            p2pManager.createGroup(p2pChannel, config, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    MoTouDiagnosticLogger.log("ERYA-GO", "5GHz GO 建组请求成功，查询实际 SSID/密码");
                    handler.postDelayed(() -> readActualP2pGroupInfo(networkName, passphrase, 0), 600L);
                }

                @Override
                public void onFailure(int reason) {
                    on5GhzGroupFailed("createGroup reason=" + reason);
                }
            });
        } catch (Exception e) {
            on5GhzGroupFailed(e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void readActualP2pGroupInfo(String fallbackSsid, String fallbackPwd, int attempt) {
        if (!active || p2pManager == null || p2pChannel == null) return;
        p2pManager.requestGroupInfo(p2pChannel, group -> {
            if (!active) return;
            if (group != null && group.getNetworkName() != null && !group.getNetworkName().isEmpty()) {
                String actualSsid = group.getNetworkName();
                String actualPwd = group.getPassphrase() != null ? group.getPassphrase() : fallbackPwd;
                MoTouDiagnosticLogger.log("ERYA-GO", "5GHz GO 就绪: ssid=" + actualSsid);
                onHostedHotspotReady(actualSsid, actualPwd);
            } else if (attempt < 5) {
                handler.postDelayed(() -> readActualP2pGroupInfo(fallbackSsid, fallbackPwd, attempt + 1), 500L);
            } else {
                // Use configured SSID/passphrase if group info delayed
                onHostedHotspotReady(fallbackSsid, fallbackPwd);
            }
        });
    }

    private void on5GhzGroupFailed(String reason) {
        goCreateFailures++;
        MoTouDiagnosticLogger.log("ERYA-GO", "5GHz GO 建组失败 #" + goCreateFailures + ": " + reason);
        if (goCreateFailures > 5) {
            MoTouDiagnosticLogger.log("ERYA-GO", "5GHz GO 连续失败 >5 次，自动回退 2.4GHz LocalOnlyHotspot");
            startLocalOnlyHotspot24G();
        } else {
            handler.postDelayed(this::create5GhzWifiDirectGroup, 800L);
        }
    }

    @SuppressLint("MissingPermission")
    private void startLocalOnlyHotspot24G() {
        if (!active) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            updateStatus("当前安卓版本不支持自动开启临时热点");
            return;
        }
        releaseHotspot();
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return;
        updateStatus("正在开启 2.4GHz 本地临时热点供仪表连入...");
        MoTouDiagnosticLogger.log("ERYA-AP", "启动 startLocalOnlyHotspot (2.4GHz)");
        try {
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    hotspotReservation = reservation;
                    String ssid = "";
                    String pwd = "";
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reservation.getSoftApConfiguration() != null) {
                        ssid = reservation.getSoftApConfiguration().getSsid() != null
                                ? reservation.getSoftApConfiguration().getSsid() : "";
                        pwd = reservation.getSoftApConfiguration().getPassphrase() != null
                                ? reservation.getSoftApConfiguration().getPassphrase() : "";
                    } else if (reservation.getWifiConfiguration() != null) {
                        ssid = reservation.getWifiConfiguration().SSID != null
                                ? reservation.getWifiConfiguration().SSID : "";
                        pwd = reservation.getWifiConfiguration().preSharedKey != null
                                ? reservation.getWifiConfiguration().preSharedKey : "";
                    }
                    MoTouDiagnosticLogger.log("ERYA-AP", "2.4GHz 临时热点已就绪: ssid=" + ssid);
                    onHostedHotspotReady(ssid, pwd);
                }

                @Override
                public void onFailed(int reason) {
                    MoTouDiagnosticLogger.log("ERYA-AP", "startLocalOnlyHotspot 失败 reason=" + reason);
                    updateStatus("开启本地临时热点失败 (code=" + reason + ")，请关闭系统个人热点后重试");
                }
            }, handler);
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("ERYA-AP", "startLocalOnlyHotspot 异常: " + e.getMessage());
            updateStatus("开启本地临时热点异常: " + e.getMessage());
        }
    }

    private void onHostedHotspotReady(String ssid, String pwd) {
        if (!active || gatt == null || charSsid == null) return;
        hostedSsid = ssid != null ? ssid : "";
        hostedPwd = pwd != null ? pwd : "";
        bleWriteRetries = 0;
        bleStep = BleStep.WRITE_SSID;
        updateStatus("热点「" + hostedSsid + "」已就绪，正在通过蓝牙写入仪表...");
        MoTouDiagnosticLogger.log("ERYA-BLE", "写入 SSID \"" + hostedSsid + "\" 到 0xAAA2");
        writeCharacteristicBytes(gatt, charSsid, hostedSsid.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressLint("MissingPermission")
    private void writeCharacteristicBytes(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] data) {
        if (g == null || c == null) return;
        int writeType = (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        boolean ok;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ok = g.writeCharacteristic(c, data, writeType) == BluetoothStatusCodes.SUCCESS;
            } else {
                c.setWriteType(writeType);
                c.setValue(data);
                ok = g.writeCharacteristic(c);
            }
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            handler.postDelayed(() -> handleCharWrite(g, c, BluetoothGatt.GATT_FAILURE), 150L);
        }
    }

    private void ensureP2pChannel() {
        if (p2pManager == null) {
            p2pManager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        }
        if (p2pManager != null && p2pChannel == null) {
            p2pChannel = p2pManager.initialize(context, Looper.getMainLooper(), null);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGatt() {
        BluetoothGatt g = gatt;
        gatt = null;
        charIp = null;
        charSsid = null;
        charPwd = null;
        charOk = null;
        charMac = null;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }

    private void releaseApSpecifier() {
        ConnectivityManager.NetworkCallback cb = apSpecifierCallback;
        apSpecifierCallback = null;
        Network net = requestedApNetwork;
        requestedApNetwork = null;
        KoveWifiNetworkBinder.clearExplicitClusterNetwork(net);
        if (cb != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(cb);
            } catch (Exception ignored) {}
        }
    }

    private void releaseHotspot() {
        WifiManager.LocalOnlyHotspotReservation res = hotspotReservation;
        hotspotReservation = null;
        if (res != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { res.close(); } catch (Exception ignored) {}
        }
    }

    @SuppressLint("MissingPermission")
    private void releaseP2pGroup() {
        if (p2pManager != null && p2pChannel != null) {
            try { p2pManager.removeGroup(p2pChannel, null); } catch (Exception ignored) {}
        }
    }

    private void updateStatus(String msg) {
        statusText = msg;
        for (Listener l : listeners) {
            handler.post(() -> l.onStatusChanged(msg));
        }
    }

    private void notifyEndpointReady(String ip, int vPort, int cPort, boolean tcpCtrl, boolean tcpVid) {
        for (Listener l : listeners) {
            handler.post(() -> l.onEndpointReady(ip, vPort, cPort, tcpCtrl, tcpVid));
        }
    }
}
