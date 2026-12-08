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
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * BLE Scanner & ThinkerRide E0FF Wake/Keepalive Manager for Kove / 思骑仪表 (CQKY_xxxx / 450RR / 450 Rally / 800X).
 *
 * Critical fixes in v1.1.2-beta2:
 *  1. Strictly serializes GATT writes on `onCharacteristicWrite` + 120ms spacing + watchdog,
 *     preventing Android `ERROR_GATT_WRITE_REQUEST_BUSY` silent packet drops.
 *  2. Requests MTU 185 so bare JSON frames fit cleanly in a single BLE write.
 *  3. `pauseScan()` ONLY stops scanning — it NEVER cancels the 5-second `msg_type=24` keepalive
 *     heartbeat or active GATT write queue!
 *  4. Sends proactive mirror-start (`msg_type=23/21 status=1`) 2.2s after subscribe (as well as
 *     immediately upon `send_pairresult == 1`), automatically reviving clusters whose TCP projection
 *     state was turned off when exiting the official Kove / ThinkerRide app!
 */
public class KoveBleScanner {
    private static final String TAG = "KoveBleScanner";
    public static final UUID THINKERRIDE_SERVICE_UUID = UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da212");
    private static final UUID CHAR_WRITE_UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_NOTIFY_UUID = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface BleListener {
        void onClusterBleConnected(String name, String mac);
        void onClusterBleDisconnected();
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BleListener listener;

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic writeChar;
    private volatile boolean isScanning = false;
    private volatile boolean isConnected = false;
    private volatile boolean paused = false;
    private volatile boolean stopped = false;

    private final ArrayDeque<byte[]> pendingWrites = new ArrayDeque<>();
    private final int[] byteCatSeq = new int[]{0};
    private final KoveYunmoProtocol.JsonStreamAssembler jsonAssembler = new KoveYunmoProtocol.JsonStreamAssembler();
    private boolean writeInFlight = false;
    private boolean thinkerPairConfirmed = false;
    private boolean mirrorStartSent = false;

    private final Runnable rescanRunnable = this::startScan;

    private final Runnable writeWatchdogRunnable = () -> {
        synchronized (pendingWrites) {
            if (writeInFlight) {
                writeInFlight = false;
                pumpThinkerWritesLocked();
            }
        }
    };

    private final Runnable proactiveWakeRunnable = new Runnable() {
        @Override
        public void run() {
            if (stopped || !isConnected || bluetoothGatt == null || mirrorStartSent) return;
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE && spec.usesThinkerBleHandshake) {
                mirrorStartSent = true;
                MoTouDiagnosticLogger.log("THINKER-BLE", "主动发送思骑投屏唤醒 (msg_type=23/21 status=1) 恢复仪表 TCP 回连");
                enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":23,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
                enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":21,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
            }
        }
    };

    private final Runnable thinkerHeartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (stopped || !isConnected || bluetoothGatt == null) return;
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
            if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE && spec.usesThinkerBleHandshake) {
                enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":24,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
                handler.postDelayed(this, 5000L);
            }
        }
    };

    public KoveBleScanner(Context context) {
        this.context = context.getApplicationContext();
        android.bluetooth.BluetoothManager bm = (android.bluetooth.BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) {
            bluetoothAdapter = bm.getAdapter();
        }
    }

    public void setListener(BleListener listener) {
        this.listener = listener;
    }

    public boolean hasBlePermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    public synchronized void start() {
        stopped = false;
        paused = false;
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) return;
        if (!hasBlePermissions()) {
            Log.i(TAG, "Waiting for Bluetooth runtime permissions before starting cluster BLE scan.");
            return;
        }
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        startScan();
    }

    /** Stops BLE scan without disrupting an active GATT keepalive/heartbeat link. */
    public synchronized void pauseScan() {
        paused = true;
        handler.removeCallbacks(rescanRunnable);
        stopScan();
    }

    public synchronized void resumeScan() {
        paused = false;
        if (!stopped && !isConnected) {
            startScan();
        }
    }

    /** Re-sends mirror-start wake over an already connected ThinkerRide BLE link if needed. */
    public synchronized void triggerThinkerWakeIfConnected() {
        if (stopped || !isConnected || bluetoothGatt == null || writeChar == null) return;
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
        if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE && spec.usesThinkerBleHandshake) {
            MoTouDiagnosticLogger.log("THINKER-BLE", "手动/重连触发思骑蓝牙投屏唤醒 (23/21 status=1)");
            enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":23,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
            enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":21,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
        }
    }

    @SuppressLint("MissingPermission")
    private synchronized void startScan() {
        if (stopped || paused || isScanning || isConnected || bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) return;
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
        if (spec.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) {
            // Do not compete with EasyConn EC-BTP BLE scanner when EasyConn/Yunmo/Erya is active
            return;
        }
        if (bleScanner == null) {
            bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        }
        if (bleScanner == null || !hasBlePermissions()) return;
        isScanning = true;
        Log.i(TAG, "Starting low-power BLE scan for ThinkerRide cluster...");
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .build();
            bleScanner.startScan(null, settings, scanCallback);
        } catch (SecurityException se) {
            isScanning = false;
            Log.w(TAG, "BLE scan skipped (permission missing): " + se.getMessage());
        } catch (Exception e) {
            isScanning = false;
        }
    }

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (!isScanning || bleScanner == null) return;
        isScanning = false;
        try {
            bleScanner.stopScan(scanCallback);
        } catch (Exception ignored) {}
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            if (device == null) return;

            String name = (result.getScanRecord() != null) ? result.getScanRecord().getDeviceName() : null;
            if (name == null && hasBlePermissions()) {
                try {
                    name = device.getName();
                } catch (SecurityException ignored) {
                    return;
                }
            }
            String mac = device.getAddress();
            boolean hasThinkerUuid = result.getScanRecord() != null
                    && result.getScanRecord().getServiceUuids() != null
                    && result.getScanRecord().getServiceUuids().contains(new ParcelUuid(THINKERRIDE_SERVICE_UUID));

            if (hasThinkerUuid || (name != null && (name.startsWith("CQKY_") || name.contains("Thinker") || name.contains("Siki")))) {
                String label = (name != null && !name.isEmpty()) ? name : "ThinkerRide-" + mac;
                MoTouDiagnosticLogger.log("THINKER-BLE", "发现思骑仪表蓝牙: " + label + " [" + mac + "]");
                stopScan();
                connectDevice(device, label);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            isScanning = false;
            Log.w(TAG, "BLE scan failed (code=" + errorCode + "); backing off 10s");
            if (!stopped && !paused) {
                handler.postDelayed(rescanRunnable, 10_000);
            }
        }
    };

    @SuppressLint("MissingPermission")
    private synchronized void connectDevice(BluetoothDevice device, String deviceName) {
        if (stopped || !hasBlePermissions()) return;
        closeGattQuietly(bluetoothGatt);
        bluetoothGatt = null;
        try {
            synchronized (pendingWrites) {
                pendingWrites.clear();
                writeInFlight = false;
            }
            thinkerPairConfirmed = false;
            mirrorStartSent = false;
            byteCatSeq[0] = 0;
            writeChar = null;
            BluetoothGattCallback cb = new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        isConnected = true;
                        MoTouDiagnosticLogger.log("THINKER-BLE", "思骑仪表蓝牙已连接: " + deviceName);
                        if (listener != null) listener.onClusterBleConnected(deviceName, device.getAddress());
                        try {
                            if (!gatt.requestMtu(185)) {
                                gatt.discoverServices();
                            }
                        } catch (SecurityException ignored) {}
                    } else {
                        isConnected = false;
                        thinkerPairConfirmed = false;
                        mirrorStartSent = false;
                        writeChar = null;
                        synchronized (pendingWrites) {
                            pendingWrites.clear();
                            writeInFlight = false;
                        }
                        handler.removeCallbacks(thinkerHeartbeatRunnable);
                        handler.removeCallbacks(proactiveWakeRunnable);
                        handler.removeCallbacks(writeWatchdogRunnable);
                        MoTouDiagnosticLogger.log("THINKER-BLE", "思骑仪表蓝牙断开 (status=" + status + ")");
                        closeGattQuietly(gatt);
                        synchronized (KoveBleScanner.this) {
                            if (bluetoothGatt == gatt) {
                                bluetoothGatt = null;
                            }
                        }
                        if (listener != null) listener.onClusterBleDisconnected();
                        if (!stopped && !paused) {
                            handler.postDelayed(rescanRunnable, 3000);
                        }
                    }
                }

                @Override
                public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
                    try { gatt.discoverServices(); } catch (SecurityException ignored) {}
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                    DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
                    if (spec.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE
                            || !spec.usesThinkerBleHandshake
                            || status != BluetoothGatt.GATT_SUCCESS) {
                        return;
                    }
                    BluetoothGattService svc = gatt.getService(THINKERRIDE_SERVICE_UUID);
                    if (svc == null) return;
                    BluetoothGattCharacteristic w = svc.getCharacteristic(CHAR_WRITE_UUID);
                    BluetoothGattCharacteristic n = svc.getCharacteristic(CHAR_NOTIFY_UUID);
                    if (w == null || n == null) return;
                    writeChar = w;
                    gatt.setCharacteristicNotification(n, true);
                    BluetoothGattDescriptor cccd = n.getDescriptor(CCCD_UUID);
                    if (cccd != null) {
                        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        gatt.writeDescriptor(cccd);
                    } else {
                        startThinkerBleHandshake(spec);
                    }
                }

                @Override
                public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                    DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
                    if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE
                            && spec.usesThinkerBleHandshake
                            && status == BluetoothGatt.GATT_SUCCESS) {
                        startThinkerBleHandshake(spec);
                    }
                }

                @Override
                public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
                    handler.removeCallbacks(writeWatchdogRunnable);
                    handler.postDelayed(() -> {
                        synchronized (pendingWrites) {
                            writeInFlight = false;
                            pumpThinkerWritesLocked();
                        }
                    }, 120L);
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
                    handleNotifyBytes(characteristic.getValue());
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
                    handleNotifyBytes(value);
                }
            };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bluetoothGatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE);
            } else {
                bluetoothGatt = device.connectGatt(context, false, cb);
            }
        } catch (SecurityException se) {
            Log.w(TAG, "connectGatt permission missing: " + se.getMessage());
        }
    }

    private void handleNotifyBytes(byte[] data) {
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(context);
        if (spec.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE || !spec.usesThinkerBleHandshake) return;
        List<String> msgs = jsonAssembler.append(data);
        for (String raw : msgs) {
            try {
                JSONObject obj = new JSONObject(raw);
                if ("send_pairresult".equals(obj.optString("act")) && obj.optInt("result", 0) == 1 && !thinkerPairConfirmed) {
                    thinkerPairConfirmed = true;
                    mirrorStartSent = true;
                    handler.removeCallbacks(proactiveWakeRunnable);
                    MoTouDiagnosticLogger.log("THINKER-BLE", "收到仪表配对确认 send_pairresult=1 -> 触发投屏开始 (23/21 status=1)");
                    enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":23,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
                    enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":21,\"msg_source\":2,\"status\":1}", spec.byteCatBLE);
                }
            } catch (Exception ignored) {}
        }
    }

    private void startThinkerBleHandshake(DiPlayConfigOptimizer.BikePresetSpec spec) {
        MoTouDiagnosticLogger.log("THINKER-BLE", "已订阅 FFE2，下发思骑 BLE 握手序列 (byteCat=" + spec.byteCatBLE + ")");
        String date = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        enqueueThinkerJson("{\"msg_id\":27,\"func\":\"PAIR\",\"act\":\"get_pairinfo\"}", spec.byteCatBLE);
        enqueueThinkerJson("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}", spec.byteCatBLE);
        enqueueThinkerJson("{\"msg_id\":13}", spec.byteCatBLE);
        enqueueThinkerJson("{\"msg_id\":25,\"msg_type\":18,\"msg_source\":2,\"language\":2}", spec.byteCatBLE);
        enqueueThinkerJson("{\"msg_id\":11,\"time\":\"" + date + "\",\"tag\":-1}", spec.byteCatBLE);

        handler.removeCallbacks(proactiveWakeRunnable);
        handler.postDelayed(proactiveWakeRunnable, 2200L);

        handler.removeCallbacks(thinkerHeartbeatRunnable);
        handler.postDelayed(thinkerHeartbeatRunnable, 3000L);
    }

    private void enqueueThinkerJson(String json, boolean byteCat) {
        synchronized (pendingWrites) {
            if (byteCat) {
                pendingWrites.addAll(KoveYunmoProtocol.byteCat(json, byteCatSeq));
            } else {
                pendingWrites.add(json.getBytes(StandardCharsets.UTF_8));
            }
            if (!writeInFlight) {
                pumpThinkerWritesLocked();
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void pumpThinkerWritesLocked() {
        if (stopped || bluetoothGatt == null || writeChar == null) {
            pendingWrites.clear();
            writeInFlight = false;
            return;
        }
        byte[] next = pendingWrites.pollFirst();
        if (next == null) {
            writeInFlight = false;
            return;
        }
        writeInFlight = true;
        boolean ok;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int rc = bluetoothGatt.writeCharacteristic(
                        writeChar, next, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                ok = (rc == BluetoothStatusCodes.SUCCESS);
            } else {
                writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                writeChar.setValue(next);
                ok = bluetoothGatt.writeCharacteristic(writeChar);
            }
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            // Stack busy -> re-queue at head and retry shortly instead of silently dropping packet!
            pendingWrites.addFirst(next);
            handler.postDelayed(() -> {
                synchronized (pendingWrites) {
                    writeInFlight = false;
                    pumpThinkerWritesLocked();
                }
            }, 150L);
        } else {
            handler.removeCallbacks(writeWatchdogRunnable);
            handler.postDelayed(writeWatchdogRunnable, 600L);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeGattQuietly(BluetoothGatt gatt) {
        if (gatt == null) return;
        try { gatt.disconnect(); } catch (Exception ignored) {}
        try { gatt.close(); } catch (Exception ignored) {}
    }

    @SuppressLint("MissingPermission")
    public synchronized void stop() {
        stopped = true;
        handler.removeCallbacksAndMessages(null);
        stopScan();
        closeGattQuietly(bluetoothGatt);
        bluetoothGatt = null;
        writeChar = null;
        isConnected = false;
    }
}
