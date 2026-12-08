package com.carplay.siqirelay.kove;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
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
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * EasyConn / CarbitLink BLE Wi-Fi Provisioner + Auto-Joiner for Android.
 *
 * Solves the #1 EasyConn pain point ("断电重启后必须先打开亿联 App 才能连上仪表 Wi-Fi"):
 *   1. Scans BLE for EasyConn EC-BTP service UUIDs (`0x6967`, `0xB360`, `b360-d6d8...`).
 *   2. Connects GATT (`b360`/`b363`), sends `0x30 CLIENT_INFO` + `0x50 REQUEST_BUILD_NET`
 *      which wakes the cluster's Wi-Fi module directly from MoTou!
 *   3. Handles all 3 EasyConn build-net topologies:
 *      - status=1 (dash AP or Wi-Fi Direct P2P): persists SSID/PWD/mode and auto-joins via
 *        `WifiNetworkSpecifier` (AP) or `WifiP2pManager` (P2P `mode=8` / `DIRECT-*`).
 *      - status=2 (phone hotspot): starts `WifiManager.startLocalOnlyHotspot` and replies `0x52`.
 *      - status=0 / 0x53: reads exact dash IPv4 and hands it straight to `KoveEasyConnServer`.
 *   4. Keeps BLE alive during the session and answers `0x01`/`0x55` clock queries so the dash
 *      never tears down its Wi-Fi link.
 */
public class KoveEasyConnProvisioner {
    private static final String TAG = "KoveEcProvisioner";
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String PREF_NAME = "motou_easyconn_wifi_prefs";
    private static final String KEY_SAVED_SSID = "ec_saved_ssid";
    private static final String KEY_SAVED_PWD = "ec_saved_pwd";
    private static final String KEY_SAVED_P2P = "ec_saved_p2p";
    private static final String KEY_SAVED_BLE_MAC = "ec_saved_ble_mac";
    private static final String KEY_SAVED_BLE_NAME = "ec_saved_ble_name";

    public interface Listener {
        void onStatusChanged(String status);
        void onDashIpDiscovered(String ip);
        void onDashWifiCredentials(String ssid, String password, boolean isP2p);
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final KoveEcBtpProtocol.FrameAssembler assembler = new KoveEcBtpProtocol.FrameAssembler();
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic notifyChar;
    private int writeChunkSize = 20;
    private boolean writeInFlight = false;
    private boolean buildNetRequested = false;
    private int authRetryCount = 0;

    private volatile boolean active = false;
    private volatile boolean scanning = false;
    private volatile boolean bleConnected = false;
    private volatile String statusText = "未启动亿联蓝牙唤醒";
    private volatile String connectedDeviceName = "";

    // Managed Wi-Fi AP specifier request
    private ConnectivityManager.NetworkCallback specifierCallback;
    private Network requestedNetwork;

    // Managed Wi-Fi Direct P2P session
    private WifiP2pManager p2pManager;
    private WifiP2pManager.Channel p2pChannel;

    // Managed LocalOnlyHotspot (for status == 2)
    private WifiManager.LocalOnlyHotspotReservation hotspotReservation;

    private final Runnable buildNetNudgeRunnable = () -> {
        if (active && bleConnected && !buildNetRequested) {
            MoTouDiagnosticLogger.log("EC-BLE", "仪表 4 秒未主动上报能力，主动下发 0x50 唤醒仪表 Wi-Fi");
            sendBuildNetRequest();
        }
    };

    private final Runnable writeWatchdogRunnable = () -> {
        synchronized (writeQueue) {
            if (writeInFlight) {
                writeInFlight = false;
                pumpWriteLocked();
            }
        }
    };

    public KoveEasyConnProvisioner(Context context) {
        this.context = context.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) {
            bluetoothAdapter = bm.getAdapter();
        }
    }

    public void addListener(Listener l) {
        if (l != null) listeners.addIfAbsent(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public boolean isActive() {
        return active;
    }

    public boolean isBleConnected() {
        return bleConnected;
    }

    public String getStatusText() {
        return statusText;
    }

    public String getSavedSsid() {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_SAVED_SSID, "");
    }

    public String getSavedPassword() {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_SAVED_PWD, "");
    }

    public boolean isSavedP2p() {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_SAVED_P2P, false);
    }

    public void saveCredentials(String ssid, String password, boolean isP2p) {
        if (ssid == null || ssid.trim().isEmpty()) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SAVED_SSID, ssid.trim())
                .putString(KEY_SAVED_PWD, password != null ? password : "")
                .putBoolean(KEY_SAVED_P2P, isP2p)
                .apply();
    }

    private void saveBleDevice(String mac, String name) {
        if (mac == null || mac.isEmpty()) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SAVED_BLE_MAC, mac)
                .putString(KEY_SAVED_BLE_NAME, name != null ? name : "")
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
     * Starts passive/active EC-BTP BLE scan to wake the EasyConn cluster Wi-Fi automatically.
     * Safe to call repeatedly; if already connected via BLE, re-triggers `0x50` build-net!
     */
    @SuppressLint("MissingPermission")
    public synchronized void startOrTriggerWake() {
        active = true;
        if (bleConnected && gatt != null && writeChar != null) {
            MoTouDiagnosticLogger.log("EC-BLE", "亿联蓝牙已在线，重新发送 0x50 唤醒仪表 Wi-Fi");
            authRetryCount = 0;
            sendBuildNetRequest();
            return;
        }
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            updateStatus("手机蓝牙未开启（打开蓝牙后可免开亿联 App 自动唤醒仪表 Wi-Fi）");
            return;
        }
        if (!hasBlePermissions()) {
            updateStatus("未授予蓝牙权限，无法自动唤醒亿联仪表 Wi-Fi");
            return;
        }
        startBleScan();
    }

    /**
     * Joins a previously saved (or QR-imported) EasyConn Wi-Fi AP or Wi-Fi Direct group directly.
     */
    public synchronized void connectUsingSavedOrManual(String ssid, String password, boolean isP2p) {
        if (ssid == null || ssid.trim().isEmpty()) {
            updateStatus("暂无已记住的亿联 Wi-Fi 信息，请先点蓝牙唤醒或输入热点");
            return;
        }
        active = true;
        saveCredentials(ssid, password, isP2p);
        joinDashNetwork(ssid.trim(), password != null ? password : "", isP2p);
    }

    @SuppressLint("MissingPermission")
    public synchronized void stop() {
        active = false;
        handler.removeCallbacksAndMessages(null);
        stopBleScan();
        closeGatt();
        releaseRequestedWifiNetwork();
        releaseHotspot();
        releaseP2p();
        updateStatus("亿联蓝牙唤醒已停止");
    }

    @SuppressLint("MissingPermission")
    private void startBleScan() {
        if (!active || scanning || bleConnected || bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) return;
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        if (bleScanner == null) return;
        scanning = true;
        updateStatus("正在蓝牙扫描亿联仪表（无需打开亿联 App）...");
        MoTouDiagnosticLogger.log("EC-BLE", "开始扫描亿联 EC-BTP 蓝牙广播 (0x6967 / 0xB360)");
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            bleScanner.startScan(null, settings, scanCallback);
        } catch (Exception e) {
            scanning = false;
            MoTouDiagnosticLogger.log("EC-BLE", "扫描启动失败: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void stopBleScan() {
        if (!scanning || bleScanner == null) return;
        scanning = false;
        try { bleScanner.stopScan(scanCallback); } catch (Exception ignored) {}
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onScanResult(int callbackType, ScanResult result) {
            if (!active || bleConnected) return;
            BluetoothDevice dev = result.getDevice();
            if (dev == null) return;
            String name = result.getScanRecord() != null ? result.getScanRecord().getDeviceName() : null;
            if ((name == null || name.isEmpty()) && hasBlePermissions()) {
                try { name = dev.getName(); } catch (Exception ignored) {}
            }
            String mac = dev.getAddress();
            String savedMac = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_SAVED_BLE_MAC, "");

            boolean matchesUuid = false;
            if (result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
                for (ParcelUuid pu : result.getScanRecord().getServiceUuids()) {
                    UUID u = pu.getUuid();
                    if (KoveEcBtpProtocol.ADV_UUID_6967.equals(u)
                            || KoveEcBtpProtocol.ADV_UUID_B360_SHORT.equals(u)
                            || KoveEcBtpProtocol.SERVICE_UUID_B360.equals(u)
                            || KoveEcBtpProtocol.SERVICE_UUID_B363.equals(u)) {
                        matchesUuid = true;
                        break;
                    }
                }
            }
            boolean matchesSavedMac = !savedMac.isEmpty() && savedMac.equalsIgnoreCase(mac);
            String upper = name != null ? name.toUpperCase(Locale.US) : "";
            boolean matchesName = upper.contains("CARBIT") || upper.contains("EASYCONN")
                    || upper.contains("EC-") || upper.contains("450RR") || upper.contains("KOVE");

            if (matchesUuid || matchesSavedMac || (matchesName && result.getRssi() > -85)) {
                // Avoid hijacking ThinkerRide E0FF devices unless they also advertise EasyConn UUID
                boolean isThinkerOnly = !matchesUuid
                        && result.getScanRecord() != null
                        && result.getScanRecord().getServiceUuids() != null
                        && result.getScanRecord().getServiceUuids().contains(new ParcelUuid(KoveBleScanner.THINKERRIDE_SERVICE_UUID));
                if (isThinkerOnly) return;

                String label = (name != null && !name.isEmpty()) ? name : ("EasyConn-" + mac);
                MoTouDiagnosticLogger.log("EC-BLE", "发现亿联仪表蓝牙: " + label + " [" + mac + "] rssi=" + result.getRssi()
                        + " uuidMatch=" + matchesUuid);
                stopBleScan();
                connectGatt(dev, label);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            MoTouDiagnosticLogger.log("EC-BLE", "蓝牙扫描失败 code=" + errorCode);
            if (active) {
                handler.postDelayed(() -> startBleScan(), 5000L);
            }
        }
    };

    @SuppressLint("MissingPermission")
    private synchronized void connectGatt(BluetoothDevice device, String label) {
        if (!active || !hasBlePermissions()) return;
        closeGatt();
        connectedDeviceName = label;
        assembler.reset();
        buildNetRequested = false;
        authRetryCount = 0;
        writeChunkSize = 20;
        updateStatus("正在蓝牙连接亿联仪表「" + label + "」...");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = device.connectGatt(context, false, gattCallback);
            }
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("EC-BLE", "connectGatt 异常: " + e.getMessage());
            if (active) handler.postDelayed(this::startBleScan, 3000L);
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                bleConnected = true;
                saveBleDevice(g.getDevice().getAddress(), connectedDeviceName);
                MoTouDiagnosticLogger.log("EC-BLE", "亿联蓝牙已连接: " + connectedDeviceName + "，请求 MTU 185");
                updateStatus("亿联蓝牙已连接「" + connectedDeviceName + "」，正在唤醒仪表 Wi-Fi...");
                if (!g.requestMtu(185)) {
                    g.discoverServices();
                }
            } else {
                bleConnected = false;
                writeChar = null;
                notifyChar = null;
                synchronized (writeQueue) {
                    writeQueue.clear();
                    writeInFlight = false;
                }
                handler.removeCallbacks(buildNetNudgeRunnable);
                handler.removeCallbacks(writeWatchdogRunnable);
                MoTouDiagnosticLogger.log("EC-BLE", "亿联蓝牙断开 (status=" + status + ", state=" + newState + ")");
                closeGatt();
                if (active) {
                    updateStatus("亿联蓝牙已断开，正在重扫...");
                    handler.postDelayed(() -> startBleScan(), 3000L);
                }
            }
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                writeChunkSize = Math.max(20, mtu - 3);
            }
            MoTouDiagnosticLogger.log("EC-BLE", "MTU=" + mtu + " (chunk=" + writeChunkSize + ")，开始发现服务");
            g.discoverServices();
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                MoTouDiagnosticLogger.log("EC-BLE", "发现 GATT 服务失败 status=" + status);
                return;
            }
            BluetoothGattService svc = g.getService(KoveEcBtpProtocol.SERVICE_UUID_B360);
            if (svc == null) svc = g.getService(KoveEcBtpProtocol.SERVICE_UUID_B363);
            if (svc == null) {
                if (g.getService(KoveEcBtpProtocol.SERVICE_UUID_B364_SCRAMBLED) != null) {
                    String msg = "该仪表使用加密蓝牙服务 b364，暂不支持免 App 自动唤醒，请手动连仪表 Wi-Fi";
                    MoTouDiagnosticLogger.log("EC-BLE", msg);
                    updateStatus(msg);
                } else {
                    MoTouDiagnosticLogger.log("EC-BLE", "未找到亿联 EC-BTP 服务 (b360/b363)，忽略该设备");
                    closeGatt();
                    if (active) handler.postDelayed(() -> startBleScan(), 4000L);
                }
                return;
            }
            BluetoothGattCharacteristic w = null;
            BluetoothGattCharacteristic n = null;
            for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                int props = c.getProperties();
                if (n == null && ((props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                        || (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)) {
                    n = c;
                }
                if (w == null && ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                        || (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)) {
                    w = c;
                }
            }
            if (w == null || n == null) {
                MoTouDiagnosticLogger.log("EC-BLE", "EC-BTP 服务缺少写/通知特征值");
                return;
            }
            writeChar = w;
            notifyChar = n;
            g.setCharacteristicNotification(n, true);
            BluetoothGattDescriptor cccd = n.getDescriptor(CCCD_UUID);
            if (cccd != null) {
                boolean isIndicate = (n.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                        && (n.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                cccd.setValue(isIndicate
                        ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(cccd);
            } else {
                beginEcBtpHandshake();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                beginEcBtpHandshake();
            } else {
                MoTouDiagnosticLogger.log("EC-BLE", "订阅 CCCD 失败 status=" + status);
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic characteristic, int status) {
            handler.removeCallbacks(writeWatchdogRunnable);
            handler.postDelayed(() -> {
                synchronized (writeQueue) {
                    writeInFlight = false;
                    pumpWriteLocked();
                }
            }, 40L);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic) {
            byte[] val = characteristic.getValue();
            handleIncomingBleBytes(val);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic characteristic, byte[] value) {
            handleIncomingBleBytes(value);
        }
    };

    private void beginEcBtpHandshake() {
        MoTouDiagnosticLogger.log("EC-BLE", "EC-BTP 通知订阅成功，发送 0x30 CLIENT_INFO");
        buildNetRequested = false;
        authRetryCount = 0;
        enqueueFrame(KoveEcBtpProtocol.clientInfoFrame("MoTou"));
        handler.removeCallbacks(buildNetNudgeRunnable);
        handler.postDelayed(buildNetNudgeRunnable, 4000L);
    }

    private void sendBuildNetRequest() {
        buildNetRequested = true;
        handler.removeCallbacks(buildNetNudgeRunnable);
        updateStatus("正在通过蓝牙唤醒亿联仪表 Wi-Fi...");
        MoTouDiagnosticLogger.log("EC-BLE", "发送 0x50 REQUEST_BUILD_NET 唤醒仪表 Wi-Fi");
        enqueueFrame(KoveEcBtpProtocol.requestBuildNetFrame());
    }

    private void handleIncomingBleBytes(byte[] data) {
        List<KoveEcBtpProtocol.Frame> frames = assembler.append(data);
        for (KoveEcBtpProtocol.Frame f : frames) {
            switch (f.command) {
                case KoveEcBtpProtocol.CMD_CLIENT_INFO:
                case KoveEcBtpProtocol.CMD_SUPPORT_FUNCTION: {
                    MoTouDiagnosticLogger.log("EC-BLE", String.format("收到 0x%02X: %s", f.command, f.payloadUtf8()));
                    if (!buildNetRequested) {
                        sendBuildNetRequest();
                    }
                    break;
                }
                case KoveEcBtpProtocol.CMD_REQUEST_BUILD_NET: {
                    MoTouDiagnosticLogger.log("EC-BLE", "收到 0x50 组网应答: " + f.payloadUtf8());
                    handleBuildNetReply(KoveEcBtpProtocol.parseBuildNetReply(f.payload));
                    break;
                }
                case KoveEcBtpProtocol.CMD_NOTIFY_CAR_NET_INFO: {
                    String ip = KoveEcBtpProtocol.parseDashIpFrom0x53(f.payload);
                    MoTouDiagnosticLogger.log("EC-BLE", "收到 0x53 仪表网络上报: " + f.payloadUtf8() + " -> ip=" + ip);
                    if (ip != null && !ip.isEmpty()) {
                        updateStatus("亿联仪表已上线（IP " + ip + "），正在建立投屏通道...");
                        for (Listener l : listeners) {
                            handler.post(() -> l.onDashIpDiscovered(ip));
                        }
                    }
                    break;
                }
                case KoveEcBtpProtocol.CMD_CLOCK_EPOCH: {
                    long now = System.currentTimeMillis();
                    int off = TimeZone.getDefault().getOffset(now);
                    enqueueFrame(KoveEcBtpProtocol.clockEpochReply(now, off));
                    break;
                }
                case KoveEcBtpProtocol.CMD_CLOCK_STRING: {
                    enqueueFrame(KoveEcBtpProtocol.clockStringReply(System.currentTimeMillis(), TimeZone.getDefault()));
                    break;
                }
                default:
                    MoTouDiagnosticLogger.log("EC-BLE", String.format("收到 EC-BTP 0x%02X (%dB): %s",
                            f.command, f.payload.length, f.payloadUtf8()));
                    break;
            }
        }
    }

    private void handleBuildNetReply(KoveEcBtpProtocol.BuildNetReply reply) {
        if (reply == null) return;
        switch (reply.status) {
            case KoveEcBtpProtocol.STATUS_AUTH_PENDING: {
                if (authRetryCount < 5) {
                    authRetryCount++;
                    MoTouDiagnosticLogger.log("EC-BLE", "仪表鉴权中 (status=-1)，1秒后第 " + authRetryCount + " 次重试 0x50");
                    handler.postDelayed(this::sendBuildNetRequest, 1000L);
                } else {
                    updateStatus("亿联仪表组网鉴权超时，请检查仪表是否处于互联界面");
                }
                break;
            }
            case KoveEcBtpProtocol.STATUS_ALREADY_BUILT: {
                updateStatus("亿联仪表 Wi-Fi 已就绪，等待仪表上报 IP...");
                break;
            }
            case KoveEcBtpProtocol.STATUS_PHONE_JOINS_DASH: {
                if (!reply.dashSsid.isEmpty()) {
                    boolean isP2p = reply.isWifiDirect();
                    saveCredentials(reply.dashSsid, reply.dashPassword, isP2p);
                    MoTouDiagnosticLogger.log("EC-BLE", "仪表已开启热点: ssid=" + reply.dashSsid
                            + ", mode=" + reply.dashMode + " (p2p=" + isP2p + ")");
                    for (Listener l : listeners) {
                        handler.post(() -> l.onDashWifiCredentials(reply.dashSsid, reply.dashPassword, isP2p));
                    }
                    joinDashNetwork(reply.dashSsid, reply.dashPassword, isP2p);
                } else {
                    updateStatus("仪表已开启 Wi-Fi，请在系统 Wi-Fi 连入仪表热点");
                }
                break;
            }
            case KoveEcBtpProtocol.STATUS_USE_PHONE_AP: {
                startLocalHotspotForDash();
                break;
            }
            default:
                updateStatus("仪表返回未知组网状态 status=" + reply.status);
                break;
        }
    }

    private void joinDashNetwork(String ssid, String password, boolean isP2p) {
        if (isP2p && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            joinViaWifiDirect(ssid, password);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            joinViaWifiNetworkSpecifier(ssid, password);
        } else {
            updateStatus("仪表 Wi-Fi「" + ssid + "」已唤醒（密码 " + password + "），请在系统 Wi-Fi 中连接");
        }
    }

    @SuppressLint("MissingPermission")
    private void joinViaWifiNetworkSpecifier(String ssid, String password) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        releaseRequestedWifiNetwork();
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;

        updateStatus("正在自动接入亿联仪表 Wi-Fi「" + ssid + "」（若系统弹窗请点“连接”）...");
        MoTouDiagnosticLogger.log("EC-WIFI", "提交 WifiNetworkSpecifier 请求: ssid=" + ssid);
        try {
            WifiNetworkSpecifier.Builder specBuilder = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (password != null && !password.isEmpty()) {
                specBuilder.setWpa2Passphrase(password);
            }
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specBuilder.build())
                    .build();
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    requestedNetwork = network;
                    LinkProperties lp = cm.getLinkProperties(network);
                    String gw = KoveWifiNetworkBinder.extractGatewayFromLinkProperties(lp);
                    KoveWifiNetworkBinder.setExplicitClusterNetwork(network, gw);
                    MoTouDiagnosticLogger.log("EC-WIFI", "已连入亿联仪表 Wi-Fi「" + ssid + "」 gw=" + gw);
                    updateStatus("已连入亿联 Wi-Fi「" + ssid + "」，正在自动握手 10930...");
                    if (gw != null && !gw.isEmpty()) {
                        for (Listener l : listeners) {
                            handler.post(() -> l.onDashIpDiscovered(gw));
                        }
                    }
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    String gw = KoveWifiNetworkBinder.extractGatewayFromLinkProperties(linkProperties);
                    KoveWifiNetworkBinder.setExplicitClusterNetwork(network, gw);
                    if (gw != null && !gw.isEmpty()) {
                        for (Listener l : listeners) {
                            handler.post(() -> l.onDashIpDiscovered(gw));
                        }
                    }
                }

                @Override
                public void onUnavailable() {
                    MoTouDiagnosticLogger.log("EC-WIFI", "系统取消或超时未能加入「" + ssid + "」");
                    updateStatus("未能自动连入「" + ssid + "」（密码 " + password + "），可在系统 Wi-Fi 手动连接或重试");
                }

                @Override
                public void onLost(Network network) {
                    KoveWifiNetworkBinder.clearExplicitClusterNetwork(network);
                    MoTouDiagnosticLogger.log("EC-WIFI", "仪表 Wi-Fi「" + ssid + "」连接断开");
                }
            };
            specifierCallback = cb;
            cm.requestNetwork(req, cb, 30_000);
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("EC-WIFI", "WifiNetworkSpecifier 异常: " + e.getMessage());
            updateStatus("自动连接 Wi-Fi 失败，请手动连「" + ssid + "」（密码 " + password + "）");
        }
    }

    @SuppressLint("MissingPermission")
    private void joinViaWifiDirect(String networkName, String passphrase) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        updateStatus("正在通过 Wi-Fi Direct 接入「" + networkName + "」...");
        MoTouDiagnosticLogger.log("EC-P2P", "发起 WifiP2pManager 直连: networkName=" + networkName);
        try {
            if (p2pManager == null) {
                p2pManager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
            }
            if (p2pManager == null) {
                joinViaWifiNetworkSpecifier(networkName, passphrase);
                return;
            }
            if (p2pChannel == null) {
                p2pChannel = p2pManager.initialize(context, Looper.getMainLooper(), null);
            }
            WifiP2pConfig config = new WifiP2pConfig.Builder()
                    .setNetworkName(networkName)
                    .setPassphrase(passphrase)
                    .enablePersistentMode(false)
                    .build();
            p2pManager.connect(p2pChannel, config, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    MoTouDiagnosticLogger.log("EC-P2P", "Wi-Fi Direct 连接请求已接受，等待群主 IP...");
                    handler.postDelayed(() -> queryP2pGroupInfo(networkName, passphrase), 1500L);
                }

                @Override
                public void onFailure(int reason) {
                    MoTouDiagnosticLogger.log("EC-P2P", "Wi-Fi Direct 失败 reason=" + reason + "，回退 WifiNetworkSpecifier");
                    joinViaWifiNetworkSpecifier(networkName, passphrase);
                }
            });
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("EC-P2P", "Wi-Fi Direct 异常: " + e.getMessage() + "，回退 WifiNetworkSpecifier");
            joinViaWifiNetworkSpecifier(networkName, passphrase);
        }
    }

    @SuppressLint("MissingPermission")
    private void queryP2pGroupInfo(String networkName, String passphrase) {
        if (!active || p2pManager == null || p2pChannel == null) return;
        p2pManager.requestConnectionInfo(p2pChannel, info -> {
            if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                String goIp = info.groupOwnerAddress.getHostAddress();
                MoTouDiagnosticLogger.log("EC-P2P", "Wi-Fi Direct 已成型，群主 IP=" + goIp);
                updateStatus("已直连亿联 P2P 热点（" + goIp + "），正在握手投屏...");
                if (goIp != null && !goIp.isEmpty()) {
                    for (Listener l : listeners) {
                        handler.post(() -> l.onDashIpDiscovered(goIp));
                    }
                }
            } else {
                MoTouDiagnosticLogger.log("EC-P2P", "P2P 未在 1.5s 成型，补充尝试 WifiNetworkSpecifier");
                joinViaWifiNetworkSpecifier(networkName, passphrase);
            }
        });
    }

    @SuppressLint("MissingPermission")
    private void startLocalHotspotForDash() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            updateStatus("仪表要求手机开启热点，请在系统设置开启个人热点");
            return;
        }
        releaseHotspot();
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return;
        updateStatus("仪表请求连接手机热点，正在开启本地临时热点...");
        MoTouDiagnosticLogger.log("EC-AP", "status=2，调用 startLocalOnlyHotspot");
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
                    String apIp = KoveWifiNetworkBinder.findLocalSoftApIpv4();
                    MoTouDiagnosticLogger.log("EC-AP", "临时热点已启动: ssid=" + ssid + " apIp=" + apIp + " -> 发送 0x52");
                    updateStatus("已开启本地热点「" + ssid + "」，等待仪表连入...");
                    enqueueFrame(KoveEcBtpProtocol.notifyApInfoFrame(ssid, pwd, apIp, ""));
                }

                @Override
                public void onFailed(int reason) {
                    MoTouDiagnosticLogger.log("EC-AP", "开启本地临时热点失败 reason=" + reason);
                    updateStatus("无法自动开启本地热点（请手动开启手机个人热点并重连）");
                }
            }, handler);
        } catch (Exception e) {
            MoTouDiagnosticLogger.log("EC-AP", "startLocalOnlyHotspot 异常: " + e.getMessage());
            updateStatus("无法自动开启本地热点：" + e.getMessage());
        }
    }

    private void enqueueFrame(byte[] frame) {
        if (frame == null || frame.length == 0) return;
        synchronized (writeQueue) {
            int offset = 0;
            while (offset < frame.length) {
                int end = Math.min(frame.length, offset + writeChunkSize);
                writeQueue.addLast(Arrays.copyOfRange(frame, offset, end));
                offset = end;
            }
            if (!writeInFlight) {
                pumpWriteLocked();
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void pumpWriteLocked() {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic w = writeChar;
        if (!active || g == null || w == null) {
            writeQueue.clear();
            writeInFlight = false;
            return;
        }
        byte[] next = writeQueue.pollFirst();
        if (next == null) {
            writeInFlight = false;
            return;
        }
        writeInFlight = true;
        boolean noResp = (w.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        int writeType = noResp
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        boolean ok;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ok = g.writeCharacteristic(w, next, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS;
            } else {
                w.setWriteType(writeType);
                w.setValue(next);
                ok = g.writeCharacteristic(w);
            }
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            handler.postDelayed(() -> {
                synchronized (writeQueue) {
                    writeInFlight = false;
                    pumpWriteLocked();
                }
            }, 120L);
        } else {
            handler.removeCallbacks(writeWatchdogRunnable);
            handler.postDelayed(writeWatchdogRunnable, 600L);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGatt() {
        BluetoothGatt g = gatt;
        gatt = null;
        writeChar = null;
        notifyChar = null;
        bleConnected = false;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }

    private void releaseRequestedWifiNetwork() {
        ConnectivityManager.NetworkCallback cb = specifierCallback;
        specifierCallback = null;
        Network net = requestedNetwork;
        requestedNetwork = null;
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
    private void releaseP2p() {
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
}
