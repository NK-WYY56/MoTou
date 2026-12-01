package com.carplay.siqirelay;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.SurfaceTexture;
import android.hardware.input.InputManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.carplay.siqirelay.carlife.CarLifeLocalReceiver;
import com.carplay.siqirelay.carplay.AutoConnectManager;
import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.carplay.PhoneScreenMirrorStreamer;
import com.carplay.siqirelay.input.BluetoothControllerHelper;
import com.carplay.siqirelay.input.HandlebarKeyBridge;
import com.carplay.siqirelay.kove.KoveClusterServer;
import com.carplay.siqirelay.kove.KoveEasyConnServer;
import com.carplay.siqirelay.kove.KoveJpegClusterClient;
import com.carplay.siqirelay.ui.DiPlayStyle;
import com.shilapi.xcertplay.SiQiRelayBridge;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * Minimalist main entry for 摩投 aligned with DiPlay's visual language.
 * Keeps only the 3 rider workflows on home: Cluster connection, iPhone CarPlay,
 * and Bluetooth handlebar key controller. All tuning & utilities live in [SettingsActivity].
 */
public class MainActivity extends Activity {
    private static final int REQ_RUNTIME_PERMS = 1001;
    private static final int REQ_MEDIA_PROJECTION = 1002;
    private static final String PREF_ONBOARDING = "motou_onboarding_prefs";
    private static final String KEY_FIRST_LAUNCH_GUIDE_SHOWN = "first_launch_guide_shown_v1";
    private static final String KEY_SUPPRESS_PROJECTION_PROMPT = "suppress_projection_entry_prompt_v1";

    private TextView tvHeaderStatus;
    private TextView tvClusterConn;
    private TextView tvClusterDesc;
    private TextView tvVideoStreamStatus;
    private TextView tvStreamStats;
    private TextView tvClusterEntryGuide;

    private TextView tvIphoneSession;
    private TextView tvAutoConnectStatus;
    private TextView tvAudioRouteChip;

    private TextView tvControllerName;
    private TextView tvControllerBadge;
    private TextView tvKeyLog;

    private Button btnOpenSettings;
    private Button btnModeCarplay;
    private Button btnModeCarlife;
    private Button btnModeMirror;
    private Button btnStartVirtualCarplay;
    private Button btnOpenDiplaySetup;
    private Button btnEnterCarplay;
    private Button btnPairController;
    private Button btnEnableGlobalKeys;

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
    private CarLifeLocalReceiver.Listener carLifeListener;
    private PhoneScreenMirrorStreamer.Listener mirrorListener;
    private HandlebarKeyBridge.OnKeyEventListener handlebarKeyListener;
    private InputManager inputManager;
    private DiPlayStyle.Palette palette;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean userInteracted = false;
    private volatile boolean isActivityResumed = false;
    private boolean shownProjectionPromptThisSession = false;
    private AlertDialog projectionGuideDialog;
    private volatile long activityOpenedElapsedMs = 0L;
    private Runnable pendingAutoMinimize;

    private final InputManager.InputDeviceListener inputDeviceListener = new InputManager.InputDeviceListener() {
        @Override
        public void onInputDeviceAdded(int deviceId) {
            runOnUiThread(() -> updateControllerUi());
        }

        @Override
        public void onInputDeviceRemoved(int deviceId) {
            runOnUiThread(() -> updateControllerUi());
        }

        @Override
        public void onInputDeviceChanged(int deviceId) {
            runOnUiThread(() -> updateControllerUi());
        }
    };

    private final AutoConnectManager.AutoConnectUiListener autoConnectUiListener =
            new AutoConnectManager.AutoConnectUiListener() {
                @Override
                public void onAutoConnectTriggered(boolean fromAppLaunch) {
                    updateIphoneUi();
                    boolean openedRecently = (SystemClock.elapsedRealtime() - activityOpenedElapsedMs) < 15_000L;
                    if ((fromAppLaunch || openedRecently)
                            && !userInteracted
                            && !isFinishing()
                            && AutoConnectManager.getInstance(MainActivity.this).isAutoBackgroundEnabled()
                            && SiQiRelayBridge.isVirtualScreenEnabled(MainActivity.this)) {
                        Toast.makeText(
                                MainActivity.this,
                                "已触发自动连接，CarPlay 后台推流中",
                                Toast.LENGTH_SHORT
                        ).show();
                        scheduleAutoMinimize();
                    }
                }

                @Override
                public void onAutoConnectStateChanged() {
                    updateIphoneUi();
                }
            };

    private final SiQiRelayBridge.VirtualRelayListener virtualRelayListener = new SiQiRelayBridge.VirtualRelayListener() {
        @Override
        public void onSessionStageChanged(String stage, boolean active) {
            runOnUiThread(() -> updateIphoneUi());
        }

        @Override
        public void onMainVideoStreamChanged(boolean active) {
            runOnUiThread(() -> {
                updateIphoneUi();
                updateClusterUi();
            });
        }
    };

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

        // Never wake or light up the physical screen when launched in background/lockscreen;
        // BridgeService handles Step-1 cluster attach and Step-2 headless CarPlay completely offscreen.
        if (!SiQiRelayBridge.isVirtualScreenEnabled(this)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        setContentView(R.layout.activity_main);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.root_scroll));
        activityOpenedElapsedMs = SystemClock.elapsedRealtime();

        initViews();
        applyDiPlayTheme();
        bindActions();
        requestRequiredRuntimePermissions();

        inputManager = getSystemService(InputManager.class);
        AutoConnectManager.getInstance(this).setUiListener(autoConnectUiListener);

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
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        userInteracted = false;
        activityOpenedElapsedMs = SystemClock.elapsedRealtime();
        cancelAutoMinimize();
        if (bridgeService != null) {
            AutoConnectManager.getInstance(this).evaluateOnAppLaunch();
        }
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
    public void onUserInteraction() {
        super.onUserInteraction();
        userInteracted = true;
        cancelAutoMinimize();
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityResumed = true;
        SiQiRelayBridge.addVirtualRelayListener(virtualRelayListener);
        AutoConnectManager.getInstance(this).setUiListener(autoConnectUiListener);
        if (inputManager != null) {
            inputManager.registerInputDeviceListener(inputDeviceListener, uiHandler);
        }
        reattachInlineCarLifePreviewIfReady();
        refreshAllUi();
        if (bridgeService != null) {
            AutoConnectManager.getInstance(this).evaluateOnAppLaunch();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        isActivityResumed = false;
        SiQiRelayBridge.removeVirtualRelayListener(virtualRelayListener);
        if (inputManager != null) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener);
        }
        releaseInlinePreviewSurface();
    }

    private void initViews() {
        tvHeaderStatus = findViewById(R.id.tv_header_status);
        btnOpenSettings = findViewById(R.id.btn_open_settings);

        tvClusterConn = findViewById(R.id.tv_cluster_conn);
        tvClusterDesc = findViewById(R.id.tv_cluster_desc);
        tvVideoStreamStatus = findViewById(R.id.tv_video_stream_status);
        tvStreamStats = findViewById(R.id.tv_stream_stats);
        tvClusterEntryGuide = findViewById(R.id.tv_cluster_entry_guide);

        tvIphoneSession = findViewById(R.id.tv_iphone_session);
        tvAutoConnectStatus = findViewById(R.id.tv_auto_connect_status);
        tvAudioRouteChip = findViewById(R.id.tv_audio_route_chip);
        btnModeCarplay = findViewById(R.id.btn_mode_carplay);
        btnModeCarlife = findViewById(R.id.btn_mode_carlife);
        btnModeMirror = findViewById(R.id.btn_mode_mirror);
        btnStartVirtualCarplay = findViewById(R.id.btn_start_virtual_carplay);
        btnOpenDiplaySetup = findViewById(R.id.btn_open_diplay_setup);
        btnEnterCarplay = findViewById(R.id.btn_enter_carplay);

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

        tvControllerName = findViewById(R.id.tv_controller_name);
        tvControllerBadge = findViewById(R.id.tv_controller_badge);
        tvKeyLog = findViewById(R.id.tv_key_log);
        btnPairController = findViewById(R.id.btn_pair_controller);
        btnEnableGlobalKeys = findViewById(R.id.btn_enable_global_keys);
    }

    private void applyDiPlayTheme() {
        DiPlayStyle.styleCard(findViewById(R.id.card_cluster), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_iphone), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_controller), palette);

        setColor(R.id.tv_app_title, palette.textPrimary);
        setColor(R.id.tv_app_subtitle, palette.textSecondary);
        setColor(R.id.tv_kicker_cluster, palette.accent);
        setColor(R.id.tv_kicker_iphone, palette.accent);
        setColor(R.id.tv_kicker_controller, palette.accent);
        setColor(R.id.tv_cluster_desc, palette.textSecondary);
        setColor(R.id.tv_stream_stats, palette.textSecondary);
        setColor(R.id.tv_auto_connect_status, palette.textSecondary);
        setColor(R.id.tv_footer_note, palette.textSecondary);

        DiPlayStyle.styleSecondaryButton(btnOpenSettings, palette);
        DiPlayStyle.stylePrimaryButton(btnStartVirtualCarplay, palette);
        DiPlayStyle.styleSecondaryButton(btnOpenDiplaySetup, palette);
        DiPlayStyle.styleSecondaryButton(btnEnterCarplay, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeOpenFullscreen, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeHome, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeBack, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeVoice, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeRefresh, palette);
        DiPlayStyle.styleSecondaryButton(btnCarlifeGuide, palette);
        if (tvCarlifePreviewHint != null) {
            tvCarlifePreviewHint.setTextColor(palette.textSecondary);
        }
        DiPlayStyle.styleSecondaryButton(btnPairController, palette);
        DiPlayStyle.styleSecondaryButton(btnEnableGlobalKeys, palette);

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

        tvAudioRouteChip.setOnClickListener(v -> {
            startActivity(new Intent(this, SettingsActivity.class));
        });

        btnModeCarplay.setOnClickListener(v -> switchProjectionMode(DiPlayConfigOptimizer.SOURCE_MODE_CARPLAY));
        btnModeCarlife.setOnClickListener(v -> switchProjectionMode(DiPlayConfigOptimizer.SOURCE_MODE_CARLIFE));
        btnModeMirror.setOnClickListener(v -> switchProjectionMode(DiPlayConfigOptimizer.SOURCE_MODE_MIRROR));

        btnStartVirtualCarplay.setOnClickListener(v -> {
            if (isMirrorMode()) {
                if (bridgeService == null || bridgeService.getPhoneMirrorStreamer() == null) {
                    Toast.makeText(this, "后台服务尚未就绪", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (bridgeService.getPhoneMirrorStreamer().isMirroring()) {
                    bridgeService.stopPhoneMirror();
                    Toast.makeText(this, "已停止手机镜像", Toast.LENGTH_SHORT).show();
                    updateIphoneUi();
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
            if (isCarLifeMode()) {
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
                updateIphoneUi();
                return;
            }
            AutoConnectManager.getInstance(this).markSessionManual();
            if (SiQiRelayBridge.hasSession()) {
                SiQiRelayBridge.stopCarPlaySession(this, () -> runOnUiThread(this::updateIphoneUi));
                Toast.makeText(this, "正在断开 CarPlay...", Toast.LENGTH_SHORT).show();
            } else {
                btnStartVirtualCarplay.setEnabled(false);
                btnStartVirtualCarplay.setText("正在启动无线 CarPlay...");
                new Thread(() -> {
                    DiPlayConfigOptimizer.applyOptimizedConfig(MainActivity.this, false);
                    boolean started = SiQiRelayBridge.startHeadlessCarPlay(MainActivity.this);
                    runOnUiThread(() -> {
                        btnStartVirtualCarplay.setEnabled(true);
                        updateIphoneUi();
                        if (!started) {
                            Toast.makeText(
                                    MainActivity.this,
                                    "未启动：请检查权限或先配对 iPhone",
                                    Toast.LENGTH_LONG
                            ).show();
                        }
                    });
                }, "StartHeadlessCarPlay").start();
            }
        });

        btnOpenDiplaySetup.setOnClickListener(v -> {
            if (isMirrorMode()) {
                showPhoneMirrorGuideDialog();
                return;
            }
            if (isCarLifeMode()) {
                String pkg = CarLifeLocalReceiver.launchLocalCarLifeApp(this);
                if (pkg == null) {
                    new AlertDialog.Builder(this)
                            .setTitle("请从系统设置进入「自带车联」")
                            .setMessage(CarLifeLocalReceiver.getBrandCarLinkGuide())
                            .setPositiveButton("打开系统设置", (dialog, which) -> {
                                try {
                                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                                } catch (Exception e) {
                                    Toast.makeText(this, "请手动打开手机「设置」搜索 车联 / CarWith / Car+", Toast.LENGTH_LONG).show();
                                }
                            })
                            .setNeutralButton("查看连接说明", (dialog, which) -> showCarLifeGuideDialog())
                            .setNegativeButton("关闭", null)
                            .show();
                }
                return;
            }
            new Thread(() -> {
                DiPlayConfigOptimizer.applyOptimizedConfig(MainActivity.this, false);
                runOnUiThread(() -> {
                    try {
                        SiQiRelayBridge.launchDiPlayHome(MainActivity.this, "home");
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "无法打开 DiPlay 向导: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                });
            }, "DiPlaySetupLaunch").start();
        });

        btnEnterCarplay.setOnClickListener(v -> {
            if (isMirrorMode()) {
                if (bridgeService != null && bridgeService.getPhoneMirrorStreamer() != null) {
                    bridgeService.getPhoneMirrorStreamer().forceKeyframe();
                    Toast.makeText(this, "已刷新镜像关键帧", Toast.LENGTH_SHORT).show();
                }
                return;
            }
            if (isCarLifeMode()) {
                openCarLifeFullscreenPreview();
                return;
            }
            AutoConnectManager.getInstance(this).markSessionManual();
            new Thread(() -> {
                DiPlayConfigOptimizer.applyOptimizedConfig(MainActivity.this, false);
                runOnUiThread(() -> {
                    if (bridgeService != null && bridgeService.getDiPlayBridge() != null) {
                        bridgeService.getDiPlayBridge().launchCarPlayHost();
                    } else {
                        try {
                            SiQiRelayBridge.launchCarPlayHost(MainActivity.this);
                        } catch (Exception ignored) {}
                    }
                });
            }, "LaunchCarPlayHost").start();
        });

        setupInlineCarLifePreviewControls();

        btnPairController.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "无法打开系统蓝牙设置", Toast.LENGTH_SHORT).show();
            }
        });

        btnEnableGlobalKeys.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "请在无障碍服务中开启「方向盘/蓝牙按键」", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show();
            }
        });

        handlebarKeyListener = (action, keyCode, isLongPress) -> runOnUiThread(() -> {
            if (tvKeyLog != null) {
                tvKeyLog.setText("最近按键: " + action.title + (isLongPress ? " · 呼出 Siri" : ""));
                tvKeyLog.setTextColor(palette.accent);
            }
        });
        HandlebarKeyBridge.getInstance().addListener(handlebarKeyListener);
    }

    private void refreshAllUi() {
        updateClusterUi();
        updateIphoneUi();
        updateControllerUi();
    }

    private void updateClusterUi() {
        DiPlayConfigOptimizer.BikePresetSpec preset = DiPlayConfigOptimizer.getActivePresetSpec(this);
        if (preset.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
            KoveEasyConnServer ec = bridgeService != null ? bridgeService.getEasyConnServer() : null;
            boolean connected = ec != null && ec.isConnected();
            long frames = ec != null ? ec.getSentFrames() : 0L;
            String statusText = ec != null ? ec.getStatusText() : "待连接 450RR（亿联仪表）";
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
        if (preset.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE) {
            KoveJpegClusterClient jpegClient = bridgeService != null ? bridgeService.getJpegClusterClient() : null;
            boolean connected = jpegClient != null && jpegClient.isConnected();
            long frames = jpegClient != null ? jpegClient.getSentFrames() : 0L;
            String statusText = jpegClient != null ? jpegClient.getStatusText() : "待连接 " + DiPlayConfigOptimizer.getKoveTargetIp(this);
            if (connected) {
                tvClusterConn.setText(preset.title + " 已连接");
                tvClusterConn.setTextColor(palette.success);
                tvVideoStreamStatus.setText("推流中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.success);
                tvClusterDesc.setText(statusText + " · 已发送 " + frames + " 帧 (" + preset.streamWidth + "×" + preset.streamHeight + ")");
            } else {
                tvClusterConn.setText("等待 " + preset.title + " 连接");
                tvClusterConn.setTextColor(palette.textPrimary);
                tvVideoStreamStatus.setText("探测中");
                DiPlayStyle.styleChip(tvVideoStreamStatus, palette, palette.accent);
                tvClusterDesc.setText(statusText + " · 若仪表已连 Wi-Fi 请确认设置中直连 IP 为 " + DiPlayConfigOptimizer.getKoveTargetIp(this));
            }
            refreshClusterEntryGuideBanner(preset, connected);
            return;
        }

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
                    ? "手机 Wi-Fi 已就绪（" + preset.title + "），请在车机仪表打开投屏互联"
                    : "请先开启车辆电源并将手机连入车机 Wi-Fi");
        }
        refreshClusterEntryGuideBanner(preset, ctrlConnected || videoActive);
    }

    private boolean isAnyProjectionSourceConnected() {
        if (SiQiRelayBridge.isMainVideoActive() || SiQiRelayBridge.isSessionActive()) return true;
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
        if (shownProjectionPromptThisSession || isFinishing() || isDestroyed() || !isActivityResumed) {
            return;
        }
        shownProjectionPromptThisSession = true;
        SharedPreferences prefs = getSharedPreferences(PREF_ONBOARDING, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_SUPPRESS_PROJECTION_PROMPT, false)) {
            return;
        }
        if (!userInteracted && pendingAutoMinimize != null) {
            Toast.makeText(this, "💡 " + preset.projectionEntryGuide, Toast.LENGTH_LONG).show();
            return;
        }
        if (projectionGuideDialog != null && projectionGuideDialog.isShowing()) {
            return;
        }
        projectionGuideDialog = new AlertDialog.Builder(this)
                .setTitle("已连接 · 请手动进入仪表投屏模式")
                .setMessage(preset.projectionEntryGuide)
                .setPositiveButton("我知道了", null)
                .setNegativeButton("不再弹窗（仅首页提示）", (d, w) ->
                        prefs.edit().putBoolean(KEY_SUPPRESS_PROJECTION_PROMPT, true).apply())
                .show();
    }

    private boolean isCarLifeMode() {
        return DiPlayConfigOptimizer.getProjectionSourceMode(this) == DiPlayConfigOptimizer.SOURCE_MODE_CARLIFE;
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
        updateIphoneUi();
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
                if (cl != null) {
                    cl.attachPreviewSurface(inlinePreviewSurface);
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surfaceTexture, int width, int height) {}

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surfaceTexture) {
                releaseInlinePreviewSurface();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surfaceTexture) {}
        });

        textureCarlifeInline.setOnTouchListener((v, event) -> {
            int masked = event.getActionMasked();
            if (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_POINTER_DOWN) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
            } else if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                }
            }
            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            if (cl != null) {
                cl.sendTouchEvent(event, v.getWidth(), v.getHeight());
            }
            return true;
        });
    }

    private void openCarLifeFullscreenPreview() {
        CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
        if (cl == null || !cl.isRunning()) {
            if (bridgeService != null) {
                bridgeService.startCarLifeReceiver();
            }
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
        if (cl != null && closing != null) {
            cl.detachPreviewSurface(closing);
        }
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
        int targetH = Math.max(DiPlayStyle.dp(this, 120), Math.round(w * (float) videoH / (float) videoW));
        ViewGroup.LayoutParams lp = containerCarlifePreview.getLayoutParams();
        if (lp != null && lp.height != targetH) {
            lp.height = targetH;
            containerCarlifePreview.setLayoutParams(lp);
        }
    }

    private void showCarLifeGuideDialog() {
        int[] canvas = DiPlayConfigOptimizer.getEffectiveCarLifeCanvasSize(this);
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
        new AlertDialog.Builder(this)
                .setTitle("系统自带车联（CarLife 通道）与蓝牙说明")
                .setMessage(
                        "⚠️ 切勿安装应用商店新版独立「百度 CarLife+」：\n" +
                        "新版独立 CarLife+ 会检测车机商业白名单并提示「车机端未认证」自动退出。请改用各手机厂商系统内置的「智能车联」（内部走通用 CarLife 通道，无需白名单认证）！\n\n" +
                        "一、纯安卓本机 CarLife 通道使用步骤：\n" +
                        "1. 先在后台彻底划掉「思骑出行 / 凯越官方 App」，再打开仪表投屏并将手机连上仪表热点 Wi-Fi。\n" +
                        "2. 在摩投点「启动本机 CarLife 接收」（" + canvas[0] + "×" + canvas[1] + " 协商并推流至 " + spec.title + " " + spec.streamWidth + "×" + spec.streamHeight + "）。\n" +
                        "3. 点击「打开系统自带车联」（或在系统设置搜索 小米 CarWith / OPPO Car+ / vivo Jovi InCar / 荣耀车联）→ 选 CarLife 无线连接本地车机。\n" +
                        "4. 连通后可直接在首页小屏或「全屏预览 / 触控」里点按、拖动地图，并用下方 主页/返回/语音 快捷操控。\n\n" +
                        "二、手机设置里车联蓝牙该选谁？\n" +
                        "• 直接选你的「头盔耳机蓝牙」即可正常触发系统车联并保留耳机听歌/导航（无需也通常无法选中仪表纯 BLE 蓝牙）。\n" +
                        "• 若仪表带经典蓝牙导致音频误切，进系统「设置 › 蓝牙 › 仪表名称」关闭「媒体音频」与「通话音频」即可。\n\n" +
                        CarLifeLocalReceiver.getBrandCarLinkGuide())
                .setPositiveButton("去系统设置", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    } catch (Exception ignored) {}
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    private void updateIphoneUi() {
        boolean carLife = isCarLifeMode();
        boolean mirror = isMirrorMode();
        boolean carPlay = !carLife && !mirror;
        DiPlayStyle.styleSegmentedButton(btnModeCarplay, palette, carPlay);
        DiPlayStyle.styleSegmentedButton(btnModeCarlife, palette, carLife);
        if (btnModeMirror != null) {
            DiPlayStyle.styleSegmentedButton(btnModeMirror, palette, mirror);
        }

        TextView tvKicker = findViewById(R.id.tv_kicker_iphone);
        if (mirror) {
            if (layoutCarlifeInlinePreview != null) {
                layoutCarlifeInlinePreview.setVisibility(View.GONE);
            }
            if (btnCarlifeGuide != null) {
                btnCarlifeGuide.setVisibility(View.GONE);
            }
            if (tvKicker != null) tvKicker.setText("2 · 手机整屏镜像 (免 ROOT)");
            tvAudioRouteChip.setText("音频: 手机/头盔耳机");
            DiPlayStyle.styleChip(tvAudioRouteChip, palette, palette.accent);

            btnOpenDiplaySetup.setText("手机镜像说明");
            btnEnterCarplay.setText("刷新仪表画面");

            PhoneScreenMirrorStreamer pms = bridgeService != null ? bridgeService.getPhoneMirrorStreamer() : null;
            boolean active = pms != null && pms.isMirroring();
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
            if (active) {
                btnStartVirtualCarplay.setText("停止手机镜像");
                DiPlayStyle.styleDangerButton(btnStartVirtualCarplay, palette);
                tvIphoneSession.setText("手机整屏镜像正在推流到仪表");
                tvIphoneSession.setTextColor(palette.success);
                tvAutoConnectStatus.setText(pms.getStatusText() + " · 切到高德/百度/视频 App 即可横竖屏镜像显示");
                tvAutoConnectStatus.setTextColor(palette.success);
            } else {
                btnStartVirtualCarplay.setText("启动手机镜像");
                DiPlayStyle.stylePrimaryButton(btnStartVirtualCarplay, palette);
                tvIphoneSession.setText("手机整屏镜像就绪（支持任意 App）");
                tvIphoneSession.setTextColor(palette.textPrimary);
                tvAutoConnectStatus.setText("按「" + spec.title + "」" + spec.streamWidth + "×" + spec.streamHeight
                        + " 推流 · 授权系统录屏即可把手机画面原样投到仪表");
                tvAutoConnectStatus.setTextColor(palette.textSecondary);
            }
            return;
        }
        if (carLife) {
            if (tvKicker != null) tvKicker.setText("2 · 本机 CARLIFE (纯安卓)");
            tvAudioRouteChip.setText("音频: 本机蓝牙耳机");
            DiPlayStyle.styleChip(tvAudioRouteChip, palette, palette.accent);

            btnOpenDiplaySetup.setText("打开系统自带车联");
            btnEnterCarplay.setText("全屏预览 / 触控");
            if (btnCarlifeGuide != null) btnCarlifeGuide.setVisibility(View.VISIBLE);

            CarLifeLocalReceiver cl = bridgeService != null ? bridgeService.getCarLifeReceiver() : null;
            boolean clRunning = cl != null && cl.isRunning();
            CarLifeLocalReceiver.State st = cl != null ? cl.getState() : CarLifeLocalReceiver.State.STOPPED;

            if (clRunning) {
                btnStartVirtualCarplay.setText("停止本机 CarLife 接收");
                DiPlayStyle.styleDangerButton(btnStartVirtualCarplay, palette);
            } else {
                btnStartVirtualCarplay.setText("启动本机 CarLife 接收");
                DiPlayStyle.stylePrimaryButton(btnStartVirtualCarplay, palette);
            }

            if (layoutCarlifeInlinePreview != null) {
                layoutCarlifeInlinePreview.setVisibility(clRunning ? View.VISIBLE : View.GONE);
            }
            if (clRunning && cl != null) {
                boolean hasVideo = st == CarLifeLocalReceiver.State.STREAMING || cl.hasReceivedVideo();
                if (tvCarlifePreviewPlaceholder != null) {
                    tvCarlifePreviewPlaceholder.setVisibility(hasVideo ? View.GONE : View.VISIBLE);
                    if (!hasVideo) {
                        tvCarlifePreviewPlaceholder.setText("等待系统自带车联视频首帧…\n请从系统车联进入 CarLife 通道地图/媒体页");
                    }
                }
                updateInlinePreviewAspect(cl.getNegotiatedWidth(), cl.getNegotiatedHeight());
                reattachInlineCarLifePreviewIfReady();
            }

            if (st == CarLifeLocalReceiver.State.STREAMING) {
                tvIphoneSession.setText("本机 CarLife 正在向仪表投屏");
                tvIphoneSession.setTextColor(palette.success);
                tvAutoConnectStatus.setText("输入 " + cl.getNegotiatedWidth() + "×" + cl.getNegotiatedHeight()
                        + " · 已接收 " + cl.getDecodedFrames() + " 帧 · 下方小屏可直接触控");
                tvAutoConnectStatus.setTextColor(palette.success);
            } else if (st == CarLifeLocalReceiver.State.HANDSHAKING) {
                tvIphoneSession.setText("已握手中 · 等待 CarLife 视频流");
                tvIphoneSession.setTextColor(palette.accent);
                tvAutoConnectStatus.setText(cl.getStatusText());
                tvAutoConnectStatus.setTextColor(palette.textSecondary);
            } else if (clRunning) {
                tvIphoneSession.setText("等待系统自带车联（CarLife 通道）接入");
                tvIphoneSession.setTextColor(palette.warning);
                tvAutoConnectStatus.setText(cl.getStatusText());
                tvAutoConnectStatus.setTextColor(palette.textSecondary);
            } else {
                tvIphoneSession.setText("本机 CarLife 就绪（无需 iPhone）");
                tvIphoneSession.setTextColor(palette.textPrimary);
                int[] canvas = DiPlayConfigOptimizer.getEffectiveCarLifeCanvasSize(this);
                tvAutoConnectStatus.setText("协商画布 " + canvas[0] + "×" + canvas[1] + " · 点下方启动，支持小屏触控与全屏预览");
                tvAutoConnectStatus.setTextColor(palette.textSecondary);
            }
            return;
        }

        if (layoutCarlifeInlinePreview != null) {
            layoutCarlifeInlinePreview.setVisibility(View.GONE);
        }
        if (btnCarlifeGuide != null) {
            btnCarlifeGuide.setVisibility(View.GONE);
        }

        if (tvKicker != null) tvKicker.setText("2 · 无线 CARPLAY (中继)");
        btnOpenDiplaySetup.setText("配对 / 选择 iPhone");
        btnEnterCarplay.setText("全屏预览 / 触控");

        boolean headsetAudio = DiPlayConfigOptimizer.isHeadsetAudioDefault(this);
        tvAudioRouteChip.setText(headsetAudio ? "音频: 蓝牙耳机" : "音频: 手机播放");
        DiPlayStyle.styleChip(tvAudioRouteChip, palette, headsetAudio ? palette.accent : palette.warning);

        boolean hasSess = SiQiRelayBridge.hasSession();
        boolean active = SiQiRelayBridge.isSessionActive();
        boolean mainVideo = SiQiRelayBridge.isMainVideoActive();
        String stage = SiQiRelayBridge.getSessionStage();
        String hint = SiQiRelayBridge.getLastDiagnosticHint();

        if (hasSess) {
            btnStartVirtualCarplay.setText("断开无线 CarPlay");
            DiPlayStyle.styleDangerButton(btnStartVirtualCarplay, palette);
        } else {
            btnStartVirtualCarplay.setText("启动无线 CarPlay");
            DiPlayStyle.stylePrimaryButton(btnStartVirtualCarplay, palette);
        }

        if (mainVideo) {
            tvIphoneSession.setText("CarPlay 正在向仪表投屏");
            tvIphoneSession.setTextColor(palette.success);
        } else if (active) {
            tvIphoneSession.setText("已连接 iPhone CarPlay");
            tvIphoneSession.setTextColor(palette.success);
        } else if (hasSess) {
            tvIphoneSession.setText(stage != null ? stage : "正在等待 iPhone 握手...");
            tvIphoneSession.setTextColor(palette.warning);
        } else if (hint != null && !hint.isEmpty()) {
            tvIphoneSession.setText("等待 iPhone · " + hint);
            tvIphoneSession.setTextColor(palette.warning);
        } else {
            String label = SiQiRelayBridge.getPairedIphoneLabel(this);
            tvIphoneSession.setText(label != null ? "已配对: " + label : "未配对 iPhone");
            tvIphoneSession.setTextColor(palette.textPrimary);
        }

        tvAutoConnectStatus.setText(AutoConnectManager.getInstance(this).getStatusSummary());
        tvAutoConnectStatus.setTextColor(palette.textSecondary);
    }

    private void updateControllerUi() {
        BluetoothControllerHelper.Snapshot snap = BluetoothControllerHelper.inspect(this);
        if (snap.connected) {
            tvControllerName.setText(snap.controllerName != null ? snap.controllerName : "蓝牙按键控制器");
            tvControllerName.setTextColor(palette.success);
            tvControllerBadge.setText(snap.globalKeyServiceActive ? "全局监听中" : "前台可用");
            DiPlayStyle.styleChip(tvControllerBadge, palette, palette.success);
        } else if (snap.pairedCandidateCount > 0) {
            tvControllerName.setText("已配对蓝牙外设 (待按下唤醒)");
            tvControllerName.setTextColor(palette.textPrimary);
            tvControllerBadge.setText("待唤醒");
            DiPlayStyle.styleChip(tvControllerBadge, palette, palette.accent);
        } else {
            tvControllerName.setText("未检测到蓝牙按键控制器");
            tvControllerName.setTextColor(palette.textPrimary);
            tvControllerBadge.setText("未连接");
            DiPlayStyle.styleChip(tvControllerBadge, palette, palette.textSecondary);
        }

        if (snap.globalKeyServiceActive) {
            btnEnableGlobalKeys.setVisibility(View.GONE);
        } else {
            btnEnableGlobalKeys.setVisibility(View.VISIBLE);
        }
    }

    private void setupServiceListeners() {
        if (bridgeService == null) return;
        if (tvHeaderStatus != null) {
            tvHeaderStatus.setText("服务在线");
            DiPlayStyle.styleChip(tvHeaderStatus, palette, palette.success);
        }

        KoveClusterServer server = bridgeService.getClusterServer();
        if (server != null) {
            if (uiClusterListener != null) {
                server.removeListener(uiClusterListener);
            }
            uiClusterListener = new KoveClusterServer.ClusterStateListener() {
                @Override
                public void onClusterConnected(String clientIp) {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onClusterDisconnected() {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onVideoStreamActive() {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onVideoStreamClosed() {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onFrameStreamed(long frameCount, long bytesStreamed) {}
            };
            server.addListener(uiClusterListener);
        }

        KoveJpegClusterClient jpegClient = bridgeService.getJpegClusterClient();
        if (jpegClient != null) {
            if (jpegClusterListener != null) {
                jpegClient.removeListener(jpegClusterListener);
            }
            jpegClusterListener = new KoveJpegClusterClient.Listener() {
                @Override
                public void onJpegClusterConnected(int width, int height, int fps, String label) {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onJpegClusterDisconnected(String reason) {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onJpegStatusChanged(String status) {
                    runOnUiThread(() -> updateClusterUi());
                }
            };
            jpegClient.addListener(jpegClusterListener);
        }

        KoveEasyConnServer ecServer = bridgeService.getEasyConnServer();
        if (ecServer != null) {
            if (easyConnListener != null) {
                ecServer.removeListener(easyConnListener);
            }
            easyConnListener = new KoveEasyConnServer.Listener() {
                @Override
                public void onEasyConnConnected(int width, int height, int fps, String label) {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onEasyConnDisconnected(String reason) {
                    runOnUiThread(() -> updateClusterUi());
                }

                @Override
                public void onEasyConnNeedKeyframe() {}

                @Override
                public void onEasyConnStatus(String status) {
                    runOnUiThread(() -> updateClusterUi());
                }
            };
            ecServer.addListener(easyConnListener);
        }

        CarLifeLocalReceiver cl = bridgeService.getCarLifeReceiver();
        if (cl != null) {
            if (carLifeListener != null) {
                cl.removeListener(carLifeListener);
            }
            carLifeListener = new CarLifeLocalReceiver.Listener() {
                @Override
                public void onStateChanged(CarLifeLocalReceiver.State state, String detail) {
                    runOnUiThread(() -> updateIphoneUi());
                }

                @Override
                public void onVideoFrame(long frameCount, int width, int height) {
                    runOnUiThread(() -> {
                        updateIphoneUi();
                        if (frameCount == 1) updateClusterUi();
                    });
                }
            };
            cl.addListener(carLifeListener);
        }

        PhoneScreenMirrorStreamer pms = bridgeService.getPhoneMirrorStreamer();
        if (pms != null) {
            if (mirrorListener != null) {
                pms.removeListener(mirrorListener);
            }
            mirrorListener = (mirroring, statusText) -> runOnUiThread(() -> {
                updateIphoneUi();
                updateClusterUi();
            });
            pms.addListener(mirrorListener);
        }

        reattachInlineCarLifePreviewIfReady();
        updateClusterUi();
        updateIphoneUi();
        AutoConnectManager.getInstance(this).evaluateOnAppLaunch();
    }

    private void scheduleAutoMinimize() {
        cancelAutoMinimize();
        if (SiQiRelayBridge.getMissingWirelessPermissions(this).length > 0) {
            return;
        }
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km != null && km.isKeyguardLocked()) {
            return;
        }
        pendingAutoMinimize = () -> {
            if (isFinishing() || userInteracted || !SiQiRelayBridge.hasSession()) {
                return;
            }
            KeyguardManager curKm = getSystemService(KeyguardManager.class);
            if (curKm != null && curKm.isKeyguardLocked()) {
                return;
            }
            if (SiQiRelayBridge.getMissingWirelessPermissions(this).length == 0) {
                moveTaskToBack(true);
            }
        };
        uiHandler.postDelayed(pendingAutoMinimize, 6000L);
    }

    private void cancelAutoMinimize() {
        if (pendingAutoMinimize != null) {
            uiHandler.removeCallbacks(pendingAutoMinimize);
            pendingAutoMinimize = null;
        }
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
            candidates = new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION
            };
        }
        for (String perm : candidates) {
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                missing.add(perm);
            }
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_RUNTIME_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RUNTIME_PERMS) {
            if (bridgeService != null) {
                bridgeService.startBleIfPermitted();
                AutoConnectManager.getInstance(this).evaluateOnAppLaunch();
            }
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
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (HandlebarKeyBridge.getInstance().onKeyEvent(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (projectionGuideDialog != null && projectionGuideDialog.isShowing()) {
            projectionGuideDialog.dismiss();
            projectionGuideDialog = null;
        }
        cancelAutoMinimize();
        releaseInlinePreviewSurface();
        AutoConnectManager.getInstance(this).setUiListener(null);
        if (handlebarKeyListener != null) {
            HandlebarKeyBridge.getInstance().removeListener(handlebarKeyListener);
            handlebarKeyListener = null;
        }
        if (bridgeService != null && bridgeService.getClusterServer() != null && uiClusterListener != null) {
            bridgeService.getClusterServer().removeListener(uiClusterListener);
        }
        if (bridgeService != null && bridgeService.getJpegClusterClient() != null && jpegClusterListener != null) {
            bridgeService.getJpegClusterClient().removeListener(jpegClusterListener);
        }
        if (bridgeService != null && bridgeService.getEasyConnServer() != null && easyConnListener != null) {
            bridgeService.getEasyConnServer().removeListener(easyConnListener);
        }
        if (bridgeService != null && bridgeService.getCarLifeReceiver() != null && carLifeListener != null) {
            bridgeService.getCarLifeReceiver().removeListener(carLifeListener);
        }
        if (bridgeService != null && bridgeService.getPhoneMirrorStreamer() != null && mirrorListener != null) {
            bridgeService.getPhoneMirrorStreamer().removeListener(mirrorListener);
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
            updateIphoneUi();
        }
    }

    private void showPhoneMirrorGuideDialog() {
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
        new AlertDialog.Builder(this)
                .setTitle("手机整屏镜像使用说明（免 Root）")
                .setMessage(
                        "1. 先彻底划掉后台「思骑出行 / 凯越官方 App」，打开仪表投屏并连上仪表 Wi-Fi。\n" +
                        "2. 在首页卡片 2 切换至「手机镜像」，点「启动手机镜像」并允许系统「开始录制或投射屏幕」（建议选「整个屏幕」）。\n" +
                        "3. 打开高德地图、百度地图、音乐或视频 App，画面会按「" + spec.title + "」(" + spec.streamWidth + "×" + spec.streamHeight + ") 实时同步到摩托车仪表。\n" +
                        "4. 支持横竖屏自动适配；退出「摩投」主界面仍可在后台继续推流，声音继续走你的头盔蓝牙耳机。")
                .setPositiveButton("知道了", null)
                .show();
    }

    private void maybeShowFirstLaunchGuide() {
        SharedPreferences prefs = getSharedPreferences(PREF_ONBOARDING, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_FIRST_LAUNCH_GUIDE_SHOWN, false)) {
            return;
        }
        uiHandler.postDelayed(() -> {
            if (!isFinishing()) {
                showFirstLaunchGuideDialog(this, true);
            }
        }, 350L);
    }

    public static void showFirstLaunchGuideDialog(Context context, boolean firstLaunch) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_ONBOARDING, Context.MODE_PRIVATE);
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle("摩投 · 首次使用必看说明")
                .setMessage(
                        "【重要避坑 · 必看】\n" +
                        "⚠️ 每次使用「摩投」投屏前，务必在手机后台彻底划掉 / 强行停止「思骑出行」与「凯越官方 App」！\n" +
                        "原因：官方 App 在后台运行会抢占仪表 17818 / 15457 / 15456 / 8200 / 11111 端口和蓝牙通道，导致无法连接、黑屏或投屏闪断。\n\n" +
                        "一、车型选择与仪表连接：\n" +
                        "1. 右上角「设置 › 车型与分辨率预设」选择对应车型：\n" +
                        "   • 凯越 450RR（思骑仪表）（默认，已精细适配无黑边）\n" +
                        "   • 凯越 450RR（亿联仪表）（EasyConn / PXC 协议，自动发现或网关探测）\n" +
                        "   • 凯越 450 Rally（蓝牙握手，需在仪表长按上键）\n" +
                        "   • 凯越 800X（600×1024 竖屏思骑）\n" +
                        "   • 凯越 625X（Yunmo Wi-Fi，默认 192.168.4.1）\n" +
                        "   • 凯越官方仪表 Erya（11111/11113 直连）\n" +
                        "2. 打开车辆电源并在仪表进入投屏页，手机连接仪表热点 Wi-Fi。\n\n" +
                        "二、两种投屏通道怎么用：\n" +
                        "• 纯安卓（本机 CarLife 通道）：切到「本机 CarLife」→ 点「启动本机 CarLife 接收」→ 打开手机「系统自带车联」（小米 CarWith / OPPO Car+ / vivo Jovi InCar / 荣耀车联），蓝牙继续选你的「头盔耳机蓝牙」。\n" +
                        "  ❌ 切勿去应用商店下载最新版独立「百度 CarLife+」（会提示「车机端未认证」并自动退出）。\n" +
                        "• 无线 CarPlay（中继 iPhone）：切到「无线 CarPlay」→ 先点一次「配对 / 选择 iPhone」授权，后续上车连上仪表 Wi-Fi 即可自动后台拉起投屏。\n\n" +
                        "如需再次查看，可随时在「设置 › 首次使用与连接避坑说明」重新打开。")
                .setCancelable(!firstLaunch)
                .setPositiveButton(firstLaunch ? "我已了解（记住不再自动弹出）" : "知道了", (d, w) ->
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
