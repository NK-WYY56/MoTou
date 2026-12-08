package com.carplay.siqirelay;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.SurfaceTexture;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.carplay.siqirelay.carlife.CarLifeLocalReceiver;
import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.carplay.PhoneScreenMirrorStreamer;
import com.carplay.siqirelay.diag.MoTouDiagnosticLogger;
import com.carplay.siqirelay.kove.KoveClusterServer;
import com.carplay.siqirelay.kove.KoveEasyConnProvisioner;
import com.carplay.siqirelay.kove.KoveEasyConnServer;
import com.carplay.siqirelay.kove.KoveEcBtpProtocol;
import com.carplay.siqirelay.kove.KoveEryaClient;
import com.carplay.siqirelay.kove.KoveEryaProtocol;
import com.carplay.siqirelay.kove.KoveEryaProvisioner;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;
import com.carplay.siqirelay.ui.DiPlayStyle;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Streamlined 2-card Android main screen for 摩投:
 *  Card 1: Motorcycle cluster connection (ThinkerRide / EasyConn BLE / Kove Erya 450RR 曼岛二代 + QR / Yunmo 625X)
 *  Card 2: Pure-Android projection source (Local CarLife + Phone Screen Mirroring with 4-way rotation)
 */
public class MainActivity extends Activity {
    private static final int REQ_RUNTIME_PERMS = 1001;
    private static final int REQ_MEDIA_PROJECTION = 1002;
    private static final int REQ_SCAN_ERYA_QR = 1003;
    private static final String PREF_ONBOARDING = "motou_onboarding_prefs";
    private static final String KEY_FIRST_LAUNCH_GUIDE_SHOWN = "first_launch_guide_shown_v2";
    private static final String KEY_SUPPRESS_PROJECTION_PROMPT = "suppress_projection_entry_prompt_v1";

    private TextView tvHeaderStatus;
    private Button btnOpenSettings;

    private TextView tvClusterConn;
    private TextView tvClusterDesc;
    private TextView tvVideoStreamStatus;
    private TextView tvClusterEntryGuide;

    private LinearLayout layoutEasyConnBleBox;
    private TextView tvEasyConnBleStatus;
    private Button btnEasyConnBleWake;
    private Button btnEasyConnManualWifi;

    private LinearLayout layoutEryaConnectBox;
    private TextView tvEryaProvStatus;
    private Button btnEryaBleConnect;
    private Button btnEryaQr;

    private TextView tvProjectionStatus;
    private TextView tvProjectionSub;
    private TextView tvAudioRouteChip;
    private Button btnModeCarlife;
    private Button btnModeMirror;
    private Button btnPrimaryAction;
    private Button btnSecondaryLeft;
    private Button btnSecondaryRight;

    private LinearLayout layoutMirrorRotationBox;
    private TextView tvMirrorRotationHint;
    private Button btnMirrorRotAuto;
    private Button btnMirrorRot90;
    private Button btnMirrorRot180;
    private Button btnMirrorRot270;

    private LinearLayout layoutCarlifeInlinePreview;
    private FrameLayout containerCarlifePreview;
    private TextureView textureCarlifeInline;
    private TextView tvCarlifePreviewHint;
    private TextView tvCarlifePreviewPlaceholder;
    private Button btnCarlifeOpenFullscreen;
    private Button btnCarlifeHome;
    private Button btnCarlifeBack;
    private Button btnCarlifeVoice;
    private Button btnCarlifeRefresh;
    private Button btnCarlifeGuide;
    private Surface inlinePreviewSurface;

    private KoveClusterServer.ClusterStateListener uiClusterListener;
    private KoveJpegClusterClient.Listener jpegClusterListener;
    private KoveEasyConnServer.Listener easyConnListener;
    private KoveEasyConnProvisioner.Listener easyConnProvisionerListener;
    private KoveEryaClient.Listener eryaClientListener;
    private KoveEryaProvisioner.Listener eryaProvisionerListener;
    private CarLifeLocalReceiver.Listener carLifeListener;
    private PhoneScreenMirrorStreamer.Listener mirrorListener;
    private DiPlayStyle.Palette palette;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean isActivityResumed = false;
    private boolean shownProjectionPromptThisSession = false;
    private AlertDialog projectionGuideDialog;

    private BridgeService bridgeService;
    private boolean isBound = false;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bridgeService = ((BridgeService.LocalBinder) binder).getService();
            isBound = true;
            setupServiceListeners();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bridgeService = null;
            isBound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.root_scroll));

        initViews();
        applyDiPlayTheme();
        bindActions();
        requestRequiredRuntimePermissions();

        Intent sIntent = new Intent(this, BridgeService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(sIntent);
        } else {
            startService(sIntent);
        }
        bindService(sIntent, serviceConnection, Context.BIND_AUTO_CREATE);
        maybeShowFirstLaunchGuide();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.root_scroll));
        applyDiPlayTheme();
        refreshAllUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityResumed = true;
        reattachInlineCarLifePreviewIfReady();
        refreshAllUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        isActivityResumed = false;
        releaseInlinePreviewSurface();
    }

    private void initViews() {
        tvHeaderStatus = findViewById(R.id.tv_header_status);
        btnOpenSettings = findViewById(R.id.btn_open_settings);

        tvClusterConn = findViewById(R.id.tv_cluster_conn);
        tvClusterDesc = findViewById(R.id.tv_cluster_desc);
        tvVideoStreamStatus = findViewById(R.id.tv_video_stream_status);
        tvClusterEntryGuide = findViewById(R.id.tv_cluster_entry_guide);

        layoutEasyConnBleBox = findViewById(R.id.layout_easyconn_ble_box);
        tvEasyConnBleStatus = findViewById(R.id.tv_easyconn_ble_status);
        btnEasyConnBleWake = findViewById(R.id.btn_easyconn_ble_wake);
        btnEasyConnManualWifi = findViewById(R.id.btn_easyconn_manual_wifi);

        layoutEryaConnectBox = findViewById(R.id.layout_erya_connect_box);
        tvEryaProvStatus = findViewById(R.id.tv_erya_prov_status);
        btnEryaBleConnect = findViewById(R.id.btn_erya_ble_connect);
        btnEryaQr = findViewById(R.id.btn_erya_qr);

        tvProjectionStatus = findViewById(R.id.tv_projection_status);
        tvProjectionSub = findViewById(R.id.tv_projection_sub);
        tvAudioRouteChip = findViewById(R.id.tv_audio_route_chip);
        btnModeCarlife = findViewById(R.id.btn_mode_carlife);
        btnModeMirror = findViewById(R.id.btn_mode_mirror);
        btnPrimaryAction = findViewById(R.id.btn_primary_action);
        btnSecondaryLeft = findViewById(R.id.btn_secondary_left);
        btnSecondaryRight = findViewById(R.id.btn_secondary_right);

        layoutMirrorRotationBox = findViewById(R.id.layout_mirror_rotation_box);
        tvMirrorRotationHint = findViewById(R.id.tv_mirror_rotation_hint);
        btnMirrorRotAuto = findViewById(R.id.btn_mirror_rot_auto);
        btnMirrorRot90 = findViewById(R.id.btn_mirror_rot_90);
        btnMirrorRot180 = findViewById(R.id.btn_mirror_rot_180);
        btnMirrorRot270 = findViewById(R.id.btn_mirror_rot_270);

        layoutCarlifeInlinePreview = findViewById(R.id.layout_carlife_inline_preview);
        containerCarlifePreview = findViewById(R.id.container_carlife_preview);
        textureCarlifeInline = findViewById(R.id.texture_carlife_inline);
        tvCarlifePreviewHint = findViewById(R.id.tv_carlife_preview_hint);
        tvCarlifePreviewPlaceholder = findViewById(R.id.tv_carlife_preview_placeholder);
        btnCarlifeOpenFullscreen = findViewById(R.id.btn_carlife_open_fullscreen);
        btnCarlifeHome = findViewById(R.id.btn_carlife_home);
        btnCarlifeBack = findViewById(R.id.btn_carlife_back);
        btnCarlifeVoice = findViewById(R.id.btn_carlife_voice);
        btnCarlifeRefresh = findViewById(R.id.btn_carlife_refresh);
        btnCarlifeGuide = findViewById(R.id.btn_carlife_guide);
    }

    private void applyDiPlayTheme() {
        DiPlayStyle.styleCard(findViewById(R.id.card_cluster), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_projection), palette);

        setColor(R.id.tv_app_title, palette.textPrimary);
        setColor(R.id.tv_app_subtitle, palette.textSecondary);
        setColor(R.id.tv_kicker_cluster, palette.accent);
        setColor(R.id.tv_kicker_projection, palette.accent);
        setColor(R.id.tv_cluster_desc, palette.textSecondary);
        setColor(R.id.tv_projection_sub, palette.textSecondary);
        setColor(R.id.tv_footer_note, palette.textSecondary);

        DiPlayStyle.styleSecondaryButton(btnOpenSettings, palette);
        DiPlayStyle.stylePrimaryButton(btnPrimaryAction, palette);
        DiPlayStyle.styleSecondaryButton(btnSecondaryLeft, palette);
        DiPlayStyle.styleSecondaryButton(btnSecondaryRight, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeOpenFullscreen, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeHome, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeBack, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeVoice, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeRefresh, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeGuide, palette);

        if (tvCarlifePreviewHint != null) tvCarlifePreviewHint.setTextColor(palette.textSecondary);
        if (tvMirrorRotationHint != null) tvMirrorRotationHint.setTextColor(palette.textSecondary);

        if (btnEasyConnBleWake != null) DiPlayStyle.stylePrimaryButton(btnEasyConnBleWake, palette);
        if (btnEasyConnManualWifi != null) DiPlayStyle.styleSecondaryButton(btnEasyConnManualWifi, palette);
        if (tvEasyConnBleStatus != null) tvEasyConnBleStatus.setTextColor(palette.textSecondary);

        if (btnEryaBleConnect != null) DiPlayStyle.stylePrimaryButton(btnEryaBleConnect, palette);
        if (btnEryaQr != null) DiPlayStyle.styleSecondaryButton(btnEryaQr, palette);
        if (tvEryaProvStatus != null) tvEryaProvStatus.setTextColor(palette.textSecondary);

        DiPlayStyle.styleChip(tvHeaderStatus, palette, palette.success);
        styleClusterEntryGuideBanner();
    }

    private void styleClusterEntryGuideBanner() {
        if (tvClusterEntryGuide == null) return;
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(android.graphics.Color.argb(
                palette.night ? 46 : 30,
                android.graphics.Color.red(palette.accent),
                android.graphics.Color.green(palette.accent),
                android.graphics.Color.blue(palette.accent)));
        bg.setCornerRadius(DiPlayStyle.dp(this, 12));
        bg.setStroke(DiPlayStyle.dp(this, 1), android.graphics.Color.argb(
                palette.night ? 120 : 100,
                android.graphics.Color.red(palette.accent),
                android.graphics.Color.green(palette.accent),
                android.graphics.Color.blue(palette.accent)));
        tvClusterEntryGuide.setBackground(bg);
        tvClusterEntryGuide.setTextColor(palette.accent);
    }

    private void setColor(int id, int color) {
        TextView tv = findViewById(id);
        if (tv != null) tv.setTextColor(color);
    }

    private void bindActions() {
        btnOpenSettings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));

        if (btnEasyConnBleWake != null) {
            btnEasyConnBleWake.setOnClickListener(v -> {
                if (bridgeService == null || bridgeService.getEasyConnProvisioner() == null) {
                    Toast.makeText(this, "后台服务尚未就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                bridgeService.triggerEasyConnBleWake();
                Toast.makeText(this, "正在蓝牙唤醒并直连亿联仪表 Wi-Fi", Toast.LENGTH_SHORT).show();
                updateClusterUi();
            });
        }
        if (btnEasyConnManualWifi != null) {
            btnEasyConnManualWifi.setOnClickListener(v -> showEasyConnWifiDialog());
        }

        if (btnEryaBleConnect != null) {
            btnEryaBleConnect.setOnClickListener(v -> {
                if (bridgeService == null || bridgeService.getEryaProvisioner() == null) {
                    Toast.makeText(this, "后台服务尚未就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                KoveEryaProtocol.QrConfig saved = bridgeService.getEryaProvisioner().getSavedQrConfig();
                bridgeService.startEryaProvisioning(saved, true);
                Toast.makeText(this, "正在启动凯越尔雅蓝牙 0xAAA0 / 热点建链...", Toast.LENGTH_SHORT).show();
                updateClusterUi();
            });
        }
        if (btnEryaQr != null) {
            btnEryaQr.setOnClickListener(v -> showEryaQrDialog());
        }

        btnModeCarlife.setOnClickListener(v -> switchProjectionMode(DiPlayConfigOptimizer.SOURCE_MODE_CARLIFE));
        btnModeMirror.setOnClickListener(v -> switchProjectionMode(DiPlayConfigOptimizer.SOURCE_MODE_MIRROR));

        btnMirrorRotAuto.setOnClickListener(v -> applyMirrorRotation(DiPlayConfigOptimizer.MIRROR_ROTATION_AUTO));
        btnMirrorRot90.setOnClickListener(v -> applyMirrorRotation(DiPlayConfigOptimizer.MIRROR_ROTATION_90));
        btnMirrorRot180.setOnClickListener(v -> applyMirrorRotation(DiPlayConfigOptimizer.MIRROR_ROTATION_180));
        btnMirrorRot270.setOnClickListener(v -> applyMirrorRotation(DiPlayConfigOptimizer.MIRROR_ROTATION_270));

        btnPrimaryAction.setOnClickListener(v -> {
            if (isMirrorMode()) {
                if (bridgeService == null || bridgeService.getPhoneMirrorStreamer() == null) {
                    Toast.makeText(this, "后台服务尚未就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (bridgeService.getPhoneMirrorStreamer().isMirroring()) {
                    bridgeService.stopPhoneMirror();
                    Toast.makeText(this, "已停止手机镜像", Toast.LENGTH_SHORT).show();
                    updateProjectionUi();
                } else {
                    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                    if (mpm == null) {
                        Toast.makeText(this, "当前系统不支持屏幕镜像", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
                }
                return;
            }
            if (bridgeService == null || bridgeService.getCarLifeReceiver() == null) {
                Toast.makeText(this, "后台服务尚未就绪", Toast.LENGTH_SHORT).show();
                return;
            }
            CarLifeLocalReceiver cl = bridgeService.getCarLifeReceiver();
            if (cl.isRunning()) {
                bridgeService.stopCarLifeReceiver();
                Toast.makeText(this, "已停止本机 CarLife 接收", Toast.LENGTH_SHORT).show();
            } else {
                bridgeService.startCarLifeReceiver();
                Toast.makeText(this, "已启动本机 CarLife 接收，请在系统自带车联选择 CarLife 接入", Toast.LENGTH_SHORT).show();
            }
            updateProjectionUi();
        });

        btnSecondaryLeft.setOnClickListener(v -> {
            if (isMirrorMode()) {
                showPhoneMirrorGuideDialog();
                return;
            }
            String pkg = CarLifeLocalReceiver.launchLocalCarLifeApp(this);
            if (pkg == null) {
                new AlertDialog.Builder(this)
                        .setTitle("请从系统设置进入「自带车联」")
                        .setMessage(CarLifeLocalReceiver.getBrandCarLinkGuide())
                        .setPositiveButton("打开系统设置", (dialog, which) -> {
                            try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) {}
                        })
                        .setNeutralButton("查看连接说明", (dialog, which) -> showCarLifeGuideDialog())
                        .setNegativeButton("关闭", null)
                        .show();
            }
        });

        btnSecondaryRight.setOnClickListener(v -> {
            if (isMirrorMode()) {
                if (bridgeService != null && bridgeService.getPhoneMirrorStreamer() != null) {
                    bridgeService.getPhoneMirrorStreamer().forceKeyframe();
                    Toast.makeText(this, "已刷新镜像关键帧", Toast.LENGTH_SHORT).show();
                }
                return;
            }
            openCarLifeFullscreenPreview();
        });

        setupInlineCarLifePreviewControls();
    }

    private void showEryaQrDialog() {
        KoveEryaProvisioner prov = bridgeService != null ? bridgeService.getEryaProvisioner() : null;
        String savedUrl = prov != null ? prov.getSavedQrUrl() : "";

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = DiPlayStyle.dp(this, 18);
        container.setPadding(pad, DiPlayStyle.dp(this, 10), pad, DiPlayStyle.dp(this, 4));

        TextView tvHint = new TextView(this);
        tvHint.setText("点击「相机扫码」直接扫仪表二维码，或粘贴凯越二维码链接（支持 Dash-AP、Wi-Fi Direct P2P 及 450RR 曼岛二代 BLE 0xAAA0 引导）：");
        tvHint.setTextSize(12.5f);
        container.addView(tvHint);

        EditText etUrl = new EditText(this);
        etUrl.setHint("https://kovelink.kovemoto.com/kove?device=KY_...");
        etUrl.setText(savedUrl);
        etUrl.setMaxLines(4);
        container.addView(etUrl);

        new AlertDialog.Builder(this)
                .setTitle("凯越尔雅二维码建链")
                .setView(container)
                .setPositiveButton("解析并建链", (d, w) -> {
                    String raw = etUrl.getText() != null ? etUrl.getText().toString().trim() : "";
                    applyScannedEryaQrText(raw);
                })
                .setNeutralButton("相机扫码", (d, w) -> {
                    startActivityForResult(new Intent(this, KoveQrScannerActivity.class), REQ_SCAN_ERYA_QR);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyScannedEryaQrText(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            Toast.makeText(this, "二维码内容为空", Toast.LENGTH_SHORT).show();
            return;
        }
        KoveEryaProtocol.QrConfig cfg = KoveEryaProtocol.parseQrUrl(raw);
        if (cfg == null) {
            Toast.makeText(this, "未识别为有效凯越尔雅二维码链接", Toast.LENGTH_LONG).show();
            return;
        }
        if (bridgeService != null && bridgeService.getEryaProvisioner() != null) {
            bridgeService.getEryaProvisioner().saveQrUrl(raw);
            if (!cfg.ip.isEmpty()) {
                DiPlayConfigOptimizer.setKoveTargetIp(this, cfg.ip);
            }
            DiPlayConfigOptimizer.setEryaPorts(this, cfg.videoPort, cfg.controlPort);
            bridgeService.startEryaProvisioning(cfg, true);
            Toast.makeText(this, "已识别：" + cfg.summary(), Toast.LENGTH_LONG).show();
            updateClusterUi();
        }
    }

    private void refreshAllUi() {
        updateClusterUi();
        updateProjectionUi();
    }

    private void updateClusterUi() {
        DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(this);
        boolean isEasyConn = (preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN);
        boolean isErya = (preset.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA);

        if (layoutEasyConnBleBox != null) {
            layoutEasyConnBleBox.setVisibility(isEasyConn ? View.VISIBLE : View.GONE);
        }
        if (layoutEryaConnectBox != null) {
            layoutEryaConnectBox.setVisibility(isErya ? View.VISIBLE : View.GONE);
        }

        if (isErya) {
            KoveEryaClient ec = bridgeService != null ? bridgeService.getEryaClient() : null;
            KoveEryaProvisioner prov = bridgeService != null ? bridgeService.getEryaProvisioner() : null;
            boolean connected = ec != null && ec.isConnected();
            long frames = ec != null ? ec.getSentFrames() : 0L;
            String clientStatus = ec != null ? ec.getStatusText() : "待连接凯越尔雅仪表";
            if (tvEryaProvStatus != null) {
                KoveEryaProtocol.QrConfig saved = prov != null ? prov.getSavedQrConfig() : null;
                String provText = prov != null ? prov.getStatusText() : "点击「蓝牙一键建链」或「扫码」自动配网";
                String savedTag = saved != null ? (" · 已存：" + saved.summary()) : "";
                tvEryaProvStatus.setText("尔雅建链：" + provText + savedTag);
            }
            if (connected) {
                String codecTag = ec.isH264Mode() ? "H.264" : "JPEG";
                tvClusterConn.setText(preset.title + " 已连接");
                tvClusterConn.setTextColor(palette.success);
                tvVideoStreamStatus.setText("推流中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.success);
                tvClusterDesc.setText(clientStatus + " · 已发 " + frames + " 包 (" + ec.getNegotiatedWidth()
                        + "×" + ec.getNegotiatedHeight() + " " + codecTag + ")");
            } else {
                tvClusterConn.setText("等待 " + preset.title + " 连接");
                tvClusterConn.setTextColor(palette.textPrimary);
                tvVideoStreamStatus.setText("待建链");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.accent);
                tvClusterDesc.setText(clientStatus);
            }
            refreshClusterEntryGuideBanner(preset, connected);
            return;
        }

        if (isEasyConn) {
            KoveEasyConnServer ec = bridgeService != null ? bridgeService.getEasyConnServer() : null;
            KoveEasyConnProvisioner prov = bridgeService != null ? bridgeService.getEasyConnProvisioner() : null;
            boolean connected = ec != null && ec.isConnected();
            long frames = ec != null ? ec.getSentFrames() : 0L;
            String statusText = ec != null ? ec.getStatusText() : "待连接亿联仪表";
            if (tvEasyConnBleStatus != null) {
                String savedSsid = prov != null ? prov.getSavedSsid() : "";
                String bleStatus = prov != null ? prov.getStatusText() : "点击下方蓝牙唤醒，无需先打开亿联 App";
                String savedHint = !savedSsid.isEmpty() ? (" · 已记住热点「" + savedSsid + "」") : "";
                tvEasyConnBleStatus.setText("亿联蓝牙组网：" + bleStatus + savedHint);
            }
            if (connected) {
                tvClusterConn.setText(preset.title + " 已连接");
                tvClusterConn.setTextColor(palette.success);
                tvVideoStreamStatus.setText("推流中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.success);
                tvClusterDesc.setText(statusText + " · 已发送 " + frames + " 帧 (" + ec.getNegotiatedWidth() + "×" + ec.getNegotiatedHeight() + ")");
            } else {
                tvClusterConn.setText("等待 " + preset.title + " 连接");
                tvClusterConn.setTextColor(palette.textPrimary);
                tvVideoStreamStatus.setText("探测中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.accent);
                tvClusterDesc.setText(statusText);
            }
            refreshClusterEntryGuideBanner(preset, connected);
            return;
        }

        if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_YUNMO) {
            KoveJpegClusterClient jpegClient = bridgeService != null ? bridgeService.getJpegClusterClient() : null;
            boolean connected = jpegClient != null && jpegClient.isConnected();
            long frames = jpegClient != null ? jpegClient.getSentFrames() : 0L;
            String statusText = jpegClient != null ? jpegClient.getStatusText() : "待连接 625X";
            if (connected) {
                tvClusterConn.setText(preset.title + " 已连接");
                tvClusterConn.setTextColor(palette.success);
                tvVideoStreamStatus.setText("推流中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.success);
                tvClusterDesc.setText(statusText + " · 已发送 " + frames + " 帧 (" + jpegClient.getNegotiatedWidth() + "×" + jpegClient.getNegotiatedHeight() + ")");
            } else {
                tvClusterConn.setText("等待 " + preset.title + " 连接");
                tvClusterConn.setTextColor(palette.textPrimary);
                tvVideoStreamStatus.setText("探测中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.accent);
                tvClusterDesc.setText(statusText);
            }
            refreshClusterEntryGuideBanner(preset, connected);
            return;
        }

        // ThinkerRide (450RR 思骑 / 450 Rally / 800X)
        KoveClusterServer srv = bridgeService != null ? bridgeService.getClusterServer() : null;
        boolean ctrlConnected = srv != null && srv.isClusterControlConnected();
        boolean videoActive = srv != null && srv.isVideoStreamingActive();

        if (ctrlConnected || videoActive) {
            tvClusterConn.setText("车机仪表已连接");
            tvClusterConn.setTextColor(palette.success);
        } else {
            tvClusterConn.setText("等待车机仪表连接");
            tvClusterConn.setTextColor(palette.textPrimary);
        }

        if (videoActive) {
            tvVideoStreamStatus.setText("投屏中");
            DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.success);
            tvClusterDesc.setText("已建立无线投屏通道（" + preset.title + "），仪表画面实时同步中");
        } else if (ctrlConnected) {
            tvVideoStreamStatus.setText("已连接");
            DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.accent);
            tvClusterDesc.setText("已与车机建立互联（" + preset.title + "），可在仪表端打开全屏投屏");
        } else {
            tvVideoStreamStatus.setText("待机");
            DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.textSecondary);
            boolean wifiReady = findWifiIpv4Address() != null;
            tvClusterDesc.setText(wifiReady
                    ? "手机 Wi-Fi 已就绪（" + preset.title + "），摩投正自动等待仪表接入；请勿同时打开思骑/凯越官方 App"
                    : "请先开启车辆电源并将手机连入车机 Wi-Fi（请勿同时打开思骑/凯越官方 App）");
        }
        refreshClusterEntryGuideBanner(preset, ctrlConnected || videoActive);
    }

    private boolean isAnyProjectionSourceConnected() {
        if (bridgeService != null) {
            CarLifeLocalReceiver cl = bridgeService.getCarLifeReceiver();
            if (cl != null && (cl.getState() == CarLifeLocalReceiver.State.STREAMING || cl.hasReceivedVideo())) {
                return true;
            }
            PhoneScreenMirrorStreamer pms = bridgeService.getPhoneMirrorStreamer();
            if (pms != null && pms.isMirroring()) {
                return true;
            }
        }
        return false;
    }

    private void refreshClusterEntryGuideBanner(DiPlayConfigOptimizer.BikePresetSpec preset, boolean clusterConnected) {
        boolean anyConnected = clusterConnected || isAnyProjectionSourceConnected();
        if (tvClusterEntryGuide != null) {
            if (anyConnected) {
                tvClusterEntryGuide.setText("💡 " + preset.projectionEntryGuide);
                tvClusterEntryGuide.setVisibility(View.VISIBLE);
            } else {
                tvClusterEntryGuide.setVisibility(View.GONE);
            }
        }
        if (!anyConnected) {
            shownProjectionPromptThisSession = false;
            return;
        }
        maybeShowProjectionEntryPrompt(preset);
    }

    private void maybeShowProjectionEntryPrompt(DiPlayConfigOptimizer.BikePresetSpec preset) {
        if (shownProjectionPromptThisSession || isFinishing() || isDestroyed() || !isActivityResumed) return;
        shownProjectionPromptThisSession = true;
        SharedPreferences prefs = getSharedPreferences(PREF_ONBOARDING, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_SUPPRESS_PROJECTION_PROMPT, false)) return;
        if (projectionGuideDialog != null && projectionGuideDialog.isShowing()) return;
        projectionGuideDialog = new AlertDialog.Builder(this)
                .setTitle("已连接 · 请手动进入仪表投屏模式")
                .setMessage(preset.projectionEntryGuide)
                .setPositiveButton("我知道了", null)
                .setNegativeButton("不再弹窗（仅首页提示）", (d, w) ->
                        prefs.edit().putBoolean(KEY_SUPPRESS_PROJECTION_PROMPT, true).apply())
                .show();
    }

    private boolean isMirrorMode() {
        return DiPlayConfigOptimizer.getProjectionSourceMode(this) == DiPlayConfigOptimizer.SOURCE_MODE_MIRROR;
    }

    private void switchProjectionMode(int mode) {
        if (DiPlayConfigOptimizer.getProjectionSourceMode(this) == mode) return;
        if (bridgeService != null) {
            bridgeService.setProjectionSourceMode(mode);
        } else {
            DiPlayConfigOptimizer.setProjectionSourceMode(this, mode);
        }
        updateProjectionUi();
    }

    @SuppressLint("ClickableViewAccessibility")
    private void setupInlineCarLifePreviewControls() {
        btnCarlifeOpenFullscreen.setOnClickListener(v -> openCarLifeFullscreenPreview());
        btnCarlifeGuide.setOnClickListener(v -> showCarLifeGuideDialog());

        btnCarlifeHome.setOnClickListener(v -> {
            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            if (cl != null) cl.sendHomeKey();
        });
        btnCarlifeBack.setOnClickListener(v -> {
            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            if (cl != null) cl.sendBackKey();
        });
        btnCarlifeVoice.setOnClickListener(v -> {
            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            if (cl != null) cl.sendVoiceKey();
        });
        btnCarlifeRefresh.setOnClickListener(v -> {
            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            if (cl != null) {
                cl.requestKeyframe();
                Toast.makeText(this, "已刷新 CarLife 关键帧", Toast.LENGTH_SHORT).show();
            }
        });

        textureCarlifeInline.setOpaque(true);
        textureCarlifeInline.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surfaceTexture, int width, int height) {
                releaseInlinePreviewSurface();
                inlinePreviewSurface = new Surface(surfaceTexture);
                CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
                if (cl != null) cl.attachPreviewSurface(inlinePreviewSurface);
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
                releaseInlinePreviewSurface();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {}
        });

        textureCarlifeInline.setOnTouchListener((v, event) -> {
            int masked = event.getActionMasked();
            if (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_POINTER_DOWN) {
                if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
            } else if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
            }
            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            if (cl != null) cl.sendTouchEvent(event, v.getWidth(), v.getHeight());
            return true;
        });
    }

    private void openCarLifeFullscreenPreview() {
        CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
        if (cl == null || !cl.isRunning()) {
            if (bridgeService != null) bridgeService.startCarLifeReceiver();
            Toast.makeText(this, "已启动本机 CarLife 接收，请在系统自带车联选择 CarLife 接入", Toast.LENGTH_SHORT).show();
        }
        startActivity(new Intent(this, CarLifePreviewActivity.class));
    }

    private void reattachInlineCarLifePreviewIfReady() {
        if (textureCarlifeInline == null || !textureCarlifeInline.isAvailable()) return;
        if (inlinePreviewSurface == null) {
            inlinePreviewSurface = new Surface(textureCarlifeInline.getSurfaceTexture());
        }
        CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
        if (cl != null && inlinePreviewSurface != null && inlinePreviewSurface.isValid()) {
            cl.attachPreviewSurface(inlinePreviewSurface);
        }
    }

    private void releaseInlinePreviewSurface() {
        Surface closing = inlinePreviewSurface;
        inlinePreviewSurface = null;
        CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
        if (cl != null && closing != null) cl.detachPreviewSurface(closing);
        if (closing != null) {
            try { closing.release(); } catch (Exception ignored) {}
        }
    }

    private void updateInlinePreviewAspect(int videoW, int videoH) {
        if (containerCarlifePreview == null || videoW <= 0 || videoH <= 0) return;
        int w = containerCarlifePreview.getWidth();
        if (w <= 0) {
            containerCarlifePreview.post(() -> updateInlinePreviewAspect(videoW, videoH));
            return;
        }
        int maxPortraitH = DiPlayStyle.dp(this, 360);
        int targetH = Math.max(DiPlayStyle.dp(this, 120), Math.round(w * (float) videoH / (float) videoW));
        if (videoH > videoW && targetH > maxPortraitH) targetH = maxPortraitH;
        ViewGroup.LayoutParams lp = containerCarlifePreview.getLayoutParams();
        if (lp != null && lp.height != targetH) {
            lp.height = targetH;
            containerCarlifePreview.setLayoutParams(lp);
        }
        if (textureCarlifeInline != null) {
            int texW = w;
            int texH = targetH;
            if (videoH > videoW) {
                texW = Math.min(w, Math.max(DiPlayStyle.dp(this, 140), Math.round(targetH * (float) videoW / (float) videoH)));
            }
            FrameLayout.LayoutParams tlp = (FrameLayout.LayoutParams) textureCarlifeInline.getLayoutParams();
            if (tlp != null && (tlp.width != texW || tlp.height != texH)) {
                tlp.width = texW;
                tlp.height = texH;
                tlp.gravity = android.view.Gravity.CENTER;
                textureCarlifeInline.setLayoutParams(tlp);
            }
        }
    }

    private void showEasyConnWifiDialog() {
        KoveEasyConnProvisioner prov = bridgeService != null ? bridgeService.getEasyConnProvisioner() : null;
        String savedSsid = prov != null ? prov.getSavedSsid() : "";
        String savedPwd = prov != null ? prov.getSavedPassword() : "";
        boolean savedP2p = prov != null && prov.isSavedP2p();

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = DiPlayStyle.dp(this, 18);
        container.setPadding(pad, DiPlayStyle.dp(this, 10), pad, DiPlayStyle.dp(this, 4));

        TextView tvHint = new TextView(this);
        tvHint.setText("可粘贴亿联二维码文本（如 ?ssid=...&pwd=...&action=8 或 WIFI:...），或直接填写热点名与密码一键直连：");
        tvHint.setTextSize(12.5f);
        container.addView(tvHint);

        EditText etQr = new EditText(this);
        etQr.setHint("可选：粘贴亿联二维码内容自动解析");
        container.addView(etQr);

        EditText etSsid = new EditText(this);
        etSsid.setHint("亿联仪表热点名 (SSID，如 DIRECT-xxx)");
        etSsid.setText(savedSsid);
        container.addView(etSsid);

        EditText etPwd = new EditText(this);
        etPwd.setHint("热点密码");
        etPwd.setText(savedPwd);
        container.addView(etPwd);

        android.widget.CheckBox cbP2p = new android.widget.CheckBox(this);
        cbP2p.setText("使用 Wi-Fi Direct (P2P) 直连（DIRECT- 开头建议勾选）");
        cbP2p.setChecked(savedP2p || savedSsid.startsWith("DIRECT-"));
        container.addView(cbP2p);

        new AlertDialog.Builder(this)
                .setTitle("亿联仪表 Wi-Fi 直连 / 导入凭据")
                .setView(container)
                .setPositiveButton("保存并直连", (d, w) -> {
                    if (bridgeService == null || bridgeService.getEasyConnProvisioner() == null) return;
                    String qrRaw = etQr.getText() != null ? etQr.getText().toString().trim() : "";
                    String ssid = etSsid.getText() != null ? etSsid.getText().toString().trim() : "";
                    String pwd = etPwd.getText() != null ? etPwd.getText().toString().trim() : "";
                    boolean p2p = cbP2p.isChecked();
                    if (!qrRaw.isEmpty()) {
                        KoveEcBtpProtocol.QrCredentials parsed = KoveEcBtpProtocol.parseEasyConnQr(qrRaw);
                        if (parsed != null && !parsed.ssid.isEmpty()) {
                            ssid = parsed.ssid;
                            pwd = parsed.password;
                            p2p = parsed.wifiDirect;
                        }
                    }
                    if (ssid.isEmpty()) {
                        Toast.makeText(this, "请填写热点名称或粘贴有效二维码文本", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    bridgeService.getEasyConnProvisioner().connectUsingSavedOrManual(ssid, pwd, p2p);
                    Toast.makeText(this, "正在直连亿联热点「" + ssid + "」...", Toast.LENGTH_SHORT).show();
                    updateClusterUi();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCarLifeGuideDialog() {
        int[] canvas = DiPlayConfigOptimizer.getEffectiveCarLifeCanvasSize(this);
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
        new AlertDialog.Builder(this)
                .setTitle("系统自带车联（CarLife 通道）与蓝牙说明")
                .setMessage(
                        "⚠️ 切勿安装应用商店新版独立「百度 CarLife+」：\n" +
                        "新版独立 CarLife+ 会检测商业白名单并提示「车机端未认证」自动退出。请改用各手机系统内置「智能车联」（走通用 CarLife 通道）！\n\n" +
                        "使用步骤：\n" +
                        "1. 先在后台彻底划掉「思骑出行 / 凯越官方 App」，连上仪表 Wi-Fi（或 450RR 曼岛二代点「蓝牙一键建链」）。\n" +
                        "2. 点「启动本机 CarLife 接收」（画布 " + canvas[0] + "×" + canvas[1] + " → 推流 " + spec.title + "）。\n" +
                        "3. 点「打开系统自带车联」（小米 CarWith / OPPO Car+ / vivo Jovi InCar / 荣耀车联）→ 选 CarLife 无线连接本地车机，蓝牙选「头盔耳机蓝牙」。\n\n" +
                        CarLifeLocalReceiver.getBrandCarLinkGuide())
                .setPositiveButton("去系统设置", (d, w) -> {
                    try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (Exception ignored) {}
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    private void updateProjectionUi() {
        boolean mirror = isMirrorMode();
        DiPlayStyle.styleSegmentedButton(btnModeCarlife, palette, !mirror);
        DiPlayStyle.styleSegmentedButton(btnModeMirror, palette, mirror);

        TextView tvKicker = findViewById(R.id.tv_kicker_projection);
        if (mirror) {
            layoutMirrorRotationBox.setVisibility(View.VISIBLE);
            updateMirrorRotationButtonsUi();
            layoutCarlifeInlinePreview.setVisibility(View.GONE);
            btnCarlifeGuide.setVisibility(View.GONE);
            if (tvKicker != null) tvKicker.setText("2 · 手机整屏镜像 (免 ROOT)");
            tvAudioRouteChip.setText("音频: 手机/头盔耳机");
            DiPlayStyle.styleChip(tvAudioRouteChip, palette, palette.accent);

            btnSecondaryLeft.setText("手机镜像说明");
            btnSecondaryRight.setText("刷新仪表画面");

            PhoneScreenMirrorStreamer pms = bridgeService != null ? bridgeService.getPhoneMirrorStreamer() : null;
            boolean active = pms != null && pms.isMirroring();
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
            String rotLabel = DiPlayConfigOptimizer.getMirrorRotationLabel(DiPlayConfigOptimizer.getMirrorRotationMode(this));
            if (active) {
                btnPrimaryAction.setText("停止手机镜像");
                DiPlayStyle.styleDangerButton(btnPrimaryAction, palette);
                tvProjectionStatus.setText("手机整屏镜像正在推流到仪表");
                tvProjectionStatus.setTextColor(palette.success);
                tvProjectionSub.setText(pms.getStatusText() + " · 切到高德/百度/视频 App 即可实时镜像");
                tvProjectionSub.setTextColor(palette.success);
            } else {
                btnPrimaryAction.setText("启动手机镜像");
                DiPlayStyle.stylePrimaryButton(btnPrimaryAction, palette);
                tvProjectionStatus.setText("手机整屏镜像就绪（支持任意 App）");
                tvProjectionStatus.setTextColor(palette.textPrimary);
                tvProjectionSub.setText("按「" + spec.title + "」· 旋转「" + rotLabel + "」推流，授权系统录屏即可投到仪表");
                tvProjectionSub.setTextColor(palette.textSecondary);
            }
            return;
        }

        layoutMirrorRotationBox.setVisibility(View.GONE);
        if (tvKicker != null) tvKicker.setText("2 · 本机 CARLIFE (纯安卓)");
        tvAudioRouteChip.setText("音频: 头盔蓝牙耳机");
        DiPlayStyle.styleChip(tvAudioRouteChip, palette, palette.accent);

        btnSecondaryLeft.setText("打开系统自带车联");
        btnSecondaryRight.setText("全屏预览 / 触控");
        btnCarlifeGuide.setVisibility(View.VISIBLE);

        CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
        boolean clRunning = cl != null && cl.isRunning();
        CarLifeLocalReceiver.State st = cl != null ? cl.getState() : CarLifeLocalReceiver.State.STOPPED;

        if (clRunning) {
            btnPrimaryAction.setText("停止本机 CarLife 接收");
            DiPlayStyle.styleDangerButton(btnPrimaryAction, palette);
        } else {
            btnPrimaryAction.setText("启动本机 CarLife 接收");
            DiPlayStyle.stylePrimaryButton(btnPrimaryAction, palette);
        }

        layoutCarlifeInlinePreview.setVisibility(clRunning ? View.VISIBLE : View.GONE);
        if (clRunning && cl != null) {
            boolean hasVideo = st == CarLifeLocalReceiver.State.STREAMING || cl.hasReceivedVideo();
            tvCarlifePreviewPlaceholder.setVisibility(hasVideo ? View.GONE : View.VISIBLE);
            if (!hasVideo) {
                tvCarlifePreviewPlaceholder.setText("等待系统自带车联视频首帧…\n请从系统车联进入 CarLife 通道地图/媒体页");
            }
            updateInlinePreviewAspect(cl.getNegotiatedWidth(), cl.getNegotiatedHeight());
            reattachInlineCarLifePreviewIfReady();
        }

        if (st == CarLifeLocalReceiver.State.STREAMING) {
            tvProjectionStatus.setText("本机 CarLife 正在向仪表投屏");
            tvProjectionStatus.setTextColor(palette.success);
            tvProjectionSub.setText("输入 " + cl.getNegotiatedWidth() + "×" + cl.getNegotiatedHeight()
                    + " · 已接收 " + cl.getDecodedFrames() + " 帧 · 下方小屏可直接触控");
            tvProjectionSub.setTextColor(palette.success);
        } else if (st == CarLifeLocalReceiver.State.HANDSHAKING) {
            tvProjectionStatus.setText("已握手中 · 等待 CarLife 视频流");
            tvProjectionStatus.setTextColor(palette.accent);
            tvProjectionSub.setText(cl.getStatusText());
            tvProjectionSub.setTextColor(palette.textSecondary);
        } else if (clRunning) {
            tvProjectionStatus.setText("等待系统自带车联（CarLife 通道）接入");
            tvProjectionStatus.setTextColor(palette.warning);
            tvProjectionSub.setText(cl.getStatusText());
            tvProjectionSub.setTextColor(palette.textSecondary);
        } else {
            tvProjectionStatus.setText("本机 CarLife 就绪");
            tvProjectionStatus.setTextColor(palette.textPrimary);
            int[] canvas = DiPlayConfigOptimizer.getEffectiveCarLifeCanvasSize(this);
            tvProjectionSub.setText("协商画布 " + canvas[0] + "×" + canvas[1] + " · 点下方启动，支持小屏触控与全屏预览");
            tvProjectionSub.setTextColor(palette.textSecondary);
        }
    }

    private void setupServiceListeners() {
        if (bridgeService == null) return;
        tvHeaderStatus.setText("服务在线");
        DiPlayStyle.styleChip(tvHeaderStatus, palette, palette.success);

        KoveClusterServer server = bridgeService.getClusterServer();
        if (server != null) {
            if (uiClusterListener != null) server.removeListener(uiClusterListener);
            uiClusterListener = new KoveClusterServer.ClusterStateListener() {
                @Override public void onClusterConnected(String clientIp) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onClusterDisconnected() { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onVideoStreamActive() { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onVideoStreamClosed() { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onFrameStreamed(long frameCount, long bytesStreamed) {}
            };
            server.addListener(uiClusterListener);
        }

        KoveJpegClusterClient jpegClient = bridgeService.getJpegClusterClient();
        if (jpegClient != null) {
            if (jpegClusterListener != null) jpegClient.removeListener(jpegClusterListener);
            jpegClusterListener = new KoveJpegClusterClient.Listener() {
                @Override public void onJpegClusterConnected(int width, int height, int fps, String label) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onJpegClusterDisconnected(String reason) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onJpegStatusChanged(String status) { runOnUiThread(() -> updateClusterUi()); }
            };
            jpegClient.addListener(jpegClusterListener);
        }

        KoveEasyConnServer ecServer = bridgeService.getEasyConnServer();
        if (ecServer != null) {
            if (easyConnListener != null) ecServer.removeListener(easyConnListener);
            easyConnListener = new KoveEasyConnServer.Listener() {
                @Override public void onEasyConnConnected(int width, int height, int fps, String label) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onEasyConnDisconnected(String reason) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onEasyConnNeedKeyframe() {}
                @Override public void onEasyConnStatus(String status) { runOnUiThread(() -> updateClusterUi()); }
            };
            ecServer.addListener(easyConnListener);
        }

        KoveEasyConnProvisioner ecProv = bridgeService.getEasyConnProvisioner();
        if (ecProv != null) {
            if (easyConnProvisionerListener != null) ecProv.removeListener(easyConnProvisionerListener);
            easyConnProvisionerListener = new KoveEasyConnProvisioner.Listener() {
                @Override public void onStatusChanged(String status) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onDashIpDiscovered(String ip) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onDashWifiCredentials(String ssid, String password, boolean isP2p) { runOnUiThread(() -> updateClusterUi()); }
            };
            ecProv.addListener(easyConnProvisionerListener);
        }

        KoveEryaClient erya = bridgeService.getEryaClient();
        if (erya != null) {
            if (eryaClientListener != null) erya.removeListener(eryaClientListener);
            eryaClientListener = new KoveEryaClient.Listener() {
                @Override public void onEryaConnected(int w, int h, int fps, int bps, boolean h264, boolean vbr, String label) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onEryaDisconnected(String reason) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onEryaStatusChanged(String status) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onEryaNeedKeyframe() {}
            };
            erya.addListener(eryaClientListener);
        }

        KoveEryaProvisioner eryaProv = bridgeService.getEryaProvisioner();
        if (eryaProv != null) {
            if (eryaProvisionerListener != null) eryaProv.removeListener(eryaProvisionerListener);
            eryaProvisionerListener = new KoveEryaProvisioner.Listener() {
                @Override public void onStatusChanged(String status) { runOnUiThread(() -> updateClusterUi()); }
                @Override public void onEndpointReady(String ip, int vp, int cp, boolean tc, boolean tv) { runOnUiThread(() -> updateClusterUi()); }
            };
            eryaProv.addListener(eryaProvisionerListener);
        }

        CarLifeLocalReceiver cl = bridgeService.getCarLifeReceiver();
        if (cl != null) {
            if (carLifeListener != null) cl.removeListener(carLifeListener);
            carLifeListener = new CarLifeLocalReceiver.Listener() {
                @Override public void onStateChanged(CarLifeLocalReceiver.State state, String detail) { runOnUiThread(() -> updateProjectionUi()); }
                @Override public void onVideoFrame(long frameCount, int width, int height) {
                    runOnUiThread(() -> {
                        updateProjectionUi();
                        if (frameCount == 1) updateClusterUi();
                    });
                }
            };
            cl.addListener(carLifeListener);
        }

        PhoneScreenMirrorStreamer pms = bridgeService.getPhoneMirrorStreamer();
        if (pms != null) {
            if (mirrorListener != null) pms.removeListener(mirrorListener);
            mirrorListener = (mirroring, statusText) -> runOnUiThread(() -> {
                updateProjectionUi();
                updateClusterUi();
            });
            pms.addListener(mirrorListener);
        }

        reattachInlineCarLifePreviewIfReady();
        refreshAllUi();
    }

    private void requestRequiredRuntimePermissions() {
        List<String> missing = new ArrayList<>();
        String[] candidates;
        if (Build.VERSION.SDK_INT >= 33) {
            candidates = new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.POST_NOTIFICATIONS
            };
        } else if (Build.VERSION.SDK_INT >= 31) {
            candidates = new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION
            };
        } else {
            candidates = new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        }
        for (String perm : candidates) {
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) missing.add(perm);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_RUNTIME_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RUNTIME_PERMS) {
            if (bridgeService != null) bridgeService.startBleIfPermitted();
            refreshAllUi();
        }
    }

    private String findWifiIpv4Address() {
        String secondaryCandidate = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName();
                if (name == null) continue;
                boolean primary = name.startsWith("wlan") || name.startsWith("ap");
                boolean secondary = name.startsWith("swlan") || name.startsWith("p2p");
                if (!primary && !secondary) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (primary) return host;
                        if (secondaryCandidate == null) secondaryCandidate = host;
                    }
                }
            }
        } catch (Exception ignored) {}
        return secondaryCandidate;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (projectionGuideDialog != null && projectionGuideDialog.isShowing()) {
            projectionGuideDialog.dismiss();
            projectionGuideDialog = null;
        }
        releaseInlinePreviewSurface();
        if (bridgeService != null) {
            if (bridgeService.getClusterServer() != null && uiClusterListener != null) bridgeService.getClusterServer().removeListener(uiClusterListener);
            if (bridgeService.getJpegClusterClient() != null && jpegClusterListener != null) bridgeService.getJpegClusterClient().removeListener(jpegClusterListener);
            if (bridgeService.getEasyConnServer() != null && easyConnListener != null) bridgeService.getEasyConnServer().removeListener(easyConnListener);
            if (bridgeService.getEasyConnProvisioner() != null && easyConnProvisionerListener != null) bridgeService.getEasyConnProvisioner().removeListener(easyConnProvisionerListener);
            if (bridgeService.getEryaClient() != null && eryaClientListener != null) bridgeService.getEryaClient().removeListener(eryaClientListener);
            if (bridgeService.getEryaProvisioner() != null && eryaProvisionerListener != null) bridgeService.getEryaProvisioner().removeListener(eryaProvisionerListener);
            if (bridgeService.getCarLifeReceiver() != null && carLifeListener != null) bridgeService.getCarLifeReceiver().removeListener(carLifeListener);
            if (bridgeService.getPhoneMirrorStreamer() != null && mirrorListener != null) bridgeService.getPhoneMirrorStreamer().removeListener(mirrorListener);
        }
        if (isBound) {
            unbindService(serviceConnection);
            isBound = false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null && bridgeService != null) {
                bridgeService.startPhoneMirror(resultCode, data);
                Toast.makeText(this, "手机整屏镜像已启动，可切换到高德/百度地图等 App", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "未授予屏幕镜像权限", Toast.LENGTH_SHORT).show();
            }
            updateProjectionUi();
        } else if (requestCode == REQ_SCAN_ERYA_QR) {
            if (resultCode == RESULT_OK && data != null) {
                String qr = data.getStringExtra(KoveQrScannerActivity.EXTRA_QR_TEXT);
                applyScannedEryaQrText(qr);
            }
        }
    }

    private void applyMirrorRotation(int mode) {
        DiPlayConfigOptimizer.setMirrorRotationMode(this, mode);
        updateMirrorRotationButtonsUi();
        String label = DiPlayConfigOptimizer.getMirrorRotationLabel(mode);
        MoTouDiagnosticLogger.log("MIRROR", "切换手机镜像旋转方向: " + label);
        PhoneScreenMirrorStreamer pms = bridgeService != null ? bridgeService.getPhoneMirrorStreamer() : null;
        if (pms != null && pms.isMirroring()) {
            pms.updateRotationIfRunning();
            Toast.makeText(this, "镜像方向已实时切换为「" + label + "」", Toast.LENGTH_SHORT).show();
        } else {
            updateProjectionUi();
        }
    }

    private void updateMirrorRotationButtonsUi() {
        int mode = DiPlayConfigOptimizer.getMirrorRotationMode(this);
        DiPlayStyle.styleSegmentedButton(btnMirrorRotAuto, palette, mode == DiPlayConfigOptimizer.MIRROR_ROTATION_AUTO);
        DiPlayStyle.styleSegmentedButton(btnMirrorRot90, palette, mode == DiPlayConfigOptimizer.MIRROR_ROTATION_90);
        DiPlayStyle.styleSegmentedButton(btnMirrorRot180, palette, mode == DiPlayConfigOptimizer.MIRROR_ROTATION_180);
        DiPlayStyle.styleSegmentedButton(btnMirrorRot270, palette, mode == DiPlayConfigOptimizer.MIRROR_ROTATION_270);
    }

    private void showPhoneMirrorGuideDialog() {
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
        new AlertDialog.Builder(this)
                .setTitle("手机整屏镜像使用说明（免 Root）")
                .setMessage(
                        "1. 先彻底划掉后台「思骑出行 / 凯越官方 App」，打开仪表投屏并连上仪表 Wi-Fi（450RR 曼岛二代点「蓝牙一键建链」）。\n" +
                        "2. 在首页卡片 2 切换至「手机镜像」，点「启动手机镜像」并允许系统录屏（建议选「整个屏幕」）。\n" +
                        "3. 打开高德地图、百度地图、音乐或视频 App，画面会按「" + spec.title + "」实时同步到仪表。\n" +
                        "4. 若横屏镜像出现上下颠倒或需要强制旋转 90°，可直接在卡片 2 点击「自动 / 顺90° / 翻转180° / 逆90°」实时切换。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void maybeShowFirstLaunchGuide() {
        SharedPreferences prefs = getSharedPreferences(PREF_ONBOARDING, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_FIRST_LAUNCH_GUIDE_SHOWN, false)) return;
        uiHandler.postDelayed(() -> {
            if (!isFinishing()) showFirstLaunchGuideDialog(this, true);
        }, 350L);
    }

    public static void showFirstLaunchGuideDialog(Context context, boolean firstLaunch) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_ONBOARDING, Context.MODE_PRIVATE);
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle("摩投 · 首次使用必看说明")
                .setMessage(
                        "【重要避坑 · 必看】\n" +
                        "⚠️ 每次使用「摩投」投屏前，务必在手机后台彻底划掉「思骑出行 / 凯越官方 App」！\n" +
                        "官方 App 在后台或退出时会抢占端口或下发 Wi-Fi 断开指令。\n\n" +
                        "一、选择车型协议（右上角「设置」）：\n" +
                        "• 凯越 450RR（思骑仪表）：直连仪表热点 Wi-Fi，无黑边 1:1 比例\n" +
                        "• 凯越 450RR（亿联仪表）：支持蓝牙唤醒仪表 Wi-Fi，免开亿联 App\n" +
                        "• 凯越 450RR 曼岛二代（尔雅 H.264）：蓝牙 0xAAA0 自动建 5GHz 热点 + H.264\n" +
                        "• 凯越 App 投屏（实验）：扫码/粘贴二维码支持全系尔雅（H.264 / JPEG 420&422 / 老款 UDP）\n" +
                        "• 凯越 450 Rally / 800X / 625X / 通用亿连\n\n" +
                        "二、两种本机投屏通道：\n" +
                        "• 本机 CarLife：点「启动本机 CarLife 接收」→ 打开手机「系统自带车联」（小米 CarWith / OPPO Car+ / vivo Jovi InCar / 荣耀车联）→ 蓝牙选「头盔耳机蓝牙」（切勿装商店新版独立 CarLife+）。\n" +
                        "• 手机镜像：授权系统录屏即可将任意导航/视频 App 投到仪表，支持 4 方向实时旋转。")
                .setCancelable(!firstLaunch)
                .setPositiveButton(firstLaunch ? "我已了解（不再自动弹出）" : "知道了", (d, w) ->
                        prefs.edit().putBoolean(KEY_FIRST_LAUNCH_GUIDE_SHOWN, true).apply());
        if (context instanceof MainActivity && firstLaunch) {
            builder.setNeutralButton("去选车型 / 设置", (d, w) -> {
                prefs.edit().putBoolean(KEY_FIRST_LAUNCH_GUIDE_SHOWN, true).apply();
                context.startActivity(new Intent(context, SettingsActivity.class));
            });
        }
        builder.show();
    }
}
