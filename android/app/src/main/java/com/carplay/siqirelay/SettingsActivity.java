package com.carplay.siqirelay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.carplay.siqirelay.carplay.AutoConnectManager;
import com.carplay.siqirelay.carplay.CarPlayDongleManager;
import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.input.HandlebarKeyBridge;
import com.carplay.siqirelay.ui.DiPlayStyle;
import com.shilapi.xcertplay.SiQiRelayBridge;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unified settings screen adopting DiPlay's calm card aesthetic. Houses audio/Siri routing,
 * automation toggles, bike cluster model secondary picker & icon size presets, diagnostic tools,
 * and open-source credits.
 */
public class SettingsActivity extends Activity {

    private Switch swHeadsetAudio;
    private Switch swAutoConnect;
    private Switch swAutoBackground;

    private View rowBikeModelPicker;
    private View layoutProtocolModeBox;
    private View layoutCustomModeBox;
    private View layoutIconSizeBox;
    private TextView tvAutoConnectSummary;
    private TextView tvDisplayModeHint;
    private TextView tvBikeModelValue;
    private TextView tvBikeModelChevron;
    private TextView tvBikeModelDesc;
    private TextView tvCustomProfileSummary;
    private TextView tvDongleStatus;
    private TextView tvSettingsKeyLog;

    private Button btnBack;
    private Button btnDisplayModeProtocol;
    private Button btnDisplayModeCustom;
    private Button btnIconXl;
    private Button btnIconLarge;
    private Button btnIconStd;
    private Button btnKoveNetworkConfig;
    private Button btnResolutionTuner;
    private Button btnOptimizeConfig;
    private Button btnForceIdr;
    private Button btnScanUsb;
    private Button btnDiagnosticLog;
    private Button btnFirstLaunchGuide;
    private Button btnDiPlayAdvanced;
    private PopupWindow protocolPopupWindow;
    private Button btnKeyUp;
    private Button btnKeyDown;
    private Button btnKeyConfirm;
    private Button btnKeyBack;
    private Button btnOpenSourceCredits;
    private Button btnAuthorGithub;
    private Button btnAuthorDouyin;

    private static final String AUTHOR_GITHUB_URL = "https://github.com/NK-WYY56/MoTou";
    private static final String AUTHOR_DOUYIN_URL = "https://v.douyin.com/1BVqQqBYtuc/";

    private BridgeService bridgeService;
    private boolean isBound = false;
    private HandlebarKeyBridge.OnKeyEventListener handlebarKeyListener;
    private DiPlayStyle.Palette palette;

    private final ExecutorService configExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SettingsConfigWorker");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger applySeq = new AtomicInteger(0);

    private final AutoConnectManager.AutoConnectUiListener autoConnectListener =
            new AutoConnectManager.AutoConnectUiListener() {
                @Override
                public void onAutoConnectTriggered(boolean fromAppLaunch) {
                    updateAutoConnectSummary();
                }

                @Override
                public void onAutoConnectStateChanged() {
                    updateAutoConnectSummary();
                }
            };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bridgeService = ((BridgeService.LocalBinder) binder).getService();
            isBound = true;
            updateDongleStatus();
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
        setContentView(R.layout.activity_settings);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.settings_root_scroll));

        initViews();
        applyDiPlayTheme();
        bindControls();

        Intent sIntent = new Intent(this, BridgeService.class);
        bindService(sIntent, serviceConnection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        AutoConnectManager.getInstance(this).setUiListener(autoConnectListener);
        refreshAllStates();
    }

    @Override
    protected void onPause() {
        super.onPause();
        AutoConnectManager.getInstance(this).setUiListener(null);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.settings_root_scroll));
        applyDiPlayTheme();
        refreshAllStates();
    }

    private void initViews() {
        btnBack = findViewById(R.id.btn_settings_back);
        swHeadsetAudio = findViewById(R.id.sw_headset_audio);
        swAutoConnect = findViewById(R.id.sw_auto_connect);
        swAutoBackground = findViewById(R.id.sw_auto_background);

        rowBikeModelPicker = findViewById(R.id.row_bike_model_picker);
        layoutProtocolModeBox = findViewById(R.id.layout_protocol_mode_box);
        layoutCustomModeBox = findViewById(R.id.layout_custom_mode_box);
        layoutIconSizeBox = findViewById(R.id.layout_icon_size_box);
        tvAutoConnectSummary = findViewById(R.id.tv_auto_connect_summary);
        tvDisplayModeHint = findViewById(R.id.tv_display_mode_hint);
        tvBikeModelValue = findViewById(R.id.tv_bike_model_value);
        tvBikeModelChevron = findViewById(R.id.tv_bike_model_chevron);
        tvBikeModelDesc = findViewById(R.id.tv_bike_model_desc);
        tvCustomProfileSummary = findViewById(R.id.tv_custom_profile_summary);
        tvDongleStatus = findViewById(R.id.tv_dongle_status);
        tvSettingsKeyLog = findViewById(R.id.tv_settings_key_log);

        btnDisplayModeProtocol = findViewById(R.id.btn_display_mode_protocol);
        btnDisplayModeCustom = findViewById(R.id.btn_display_mode_custom);
        btnIconXl = findViewById(R.id.btn_icon_xl);
        btnIconLarge = findViewById(R.id.btn_icon_large);
        btnIconStd = findViewById(R.id.btn_icon_std);
        btnKoveNetworkConfig = findViewById(R.id.btn_kove_network_config);
        btnResolutionTuner = findViewById(R.id.btn_resolution_tuner);
        btnOptimizeConfig = findViewById(R.id.btn_optimize_config);

        btnForceIdr = findViewById(R.id.btn_force_idr);
        btnScanUsb = findViewById(R.id.btn_scan_usb);
        btnDiagnosticLog = findViewById(R.id.btn_diagnostic_log);
        btnFirstLaunchGuide = findViewById(R.id.btn_first_launch_guide);
        btnDiPlayAdvanced = findViewById(R.id.btn_diplay_advanced);
        btnKeyUp = findViewById(R.id.btn_key_up);
        btnKeyDown = findViewById(R.id.btn_key_down);
        btnKeyConfirm = findViewById(R.id.btn_key_confirm);
        btnKeyBack = findViewById(R.id.btn_key_back);
        btnOpenSourceCredits = findViewById(R.id.btn_open_source_credits);
        btnAuthorGithub = findViewById(R.id.btn_author_github);
        btnAuthorDouyin = findViewById(R.id.btn_author_douyin);
    }

    private void applyDiPlayTheme() {
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_audio), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_auto), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_display), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_tools), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_credits), palette);
        styleProtocolSelectorPill(rowBikeModelPicker);
        DiPlayStyle.styleInnerBox(tvCustomProfileSummary, palette);

        setAccentText(R.id.tv_kicker_audio);
        setAccentText(R.id.tv_kicker_auto);
        setAccentText(R.id.tv_kicker_display);
        setAccentText(R.id.tv_kicker_tools);
        setAccentText(R.id.tv_kicker_credits);
        setPrimaryText(R.id.tv_bike_model_value);
        setSecondaryText(R.id.tv_bike_model_chevron);

        setPrimaryText(R.id.tv_settings_title);
        setPrimaryText(R.id.tv_headset_audio_title);
        setPrimaryText(R.id.tv_auto_connect_title);
        setPrimaryText(R.id.tv_auto_bg_title);
        setPrimaryText(R.id.tv_bike_model_label);
        setPrimaryText(R.id.tv_icon_size_label);
        setPrimaryText(R.id.tv_key_test_label);

        setSecondaryText(R.id.tv_headset_audio_desc);
        setSecondaryText(R.id.tv_auto_connect_summary);
        setSecondaryText(R.id.tv_auto_bg_desc);
        setSecondaryText(R.id.tv_display_mode_hint);
        setSecondaryText(R.id.tv_bike_model_desc);
        setSecondaryText(R.id.tv_custom_profile_summary);
        setSecondaryText(R.id.tv_dongle_status);
        setSecondaryText(R.id.tv_settings_key_log);
        setSecondaryText(R.id.tv_credits_summary);

        DiPlayStyle.styleSecondaryButton(btnBack, palette);
        DiPlayStyle.styleSecondaryButton(btnKoveNetworkConfig, palette);
        DiPlayStyle.styleSecondaryButton(btnResolutionTuner, palette);
        DiPlayStyle.styleSecondaryButton(btnOptimizeConfig, palette);
        DiPlayStyle.styleSecondaryButton(btnForceIdr, palette);
        DiPlayStyle.styleSecondaryButton(btnScanUsb, palette);
        DiPlayStyle.stylePrimaryButton(btnDiagnosticLog, palette);
        DiPlayStyle.styleSecondaryButton(btnFirstLaunchGuide, palette);
        DiPlayStyle.stylePrimaryButton(btnDiPlayAdvanced, palette);
        DiPlayStyle.styleSecondaryButton(btnOpenSourceCredits, palette);
        DiPlayStyle.styleSecondaryButton(btnAuthorGithub, palette);
        DiPlayStyle.styleSecondaryButton(btnAuthorDouyin, palette);
        DiPlayStyle.styleSecondaryButton(btnKeyUp, palette);
        DiPlayStyle.styleSecondaryButton(btnKeyDown, palette);
        DiPlayStyle.styleSecondaryButton(btnKeyConfirm, palette);
        DiPlayStyle.styleSecondaryButton(btnKeyBack, palette);

        DiPlayStyle.styleSwitch(swHeadsetAudio, palette);
        DiPlayStyle.styleSwitch(swAutoConnect, palette);
        DiPlayStyle.styleSwitch(swAutoBackground, palette);
    }

    private void styleProtocolSelectorPill(View view) {
        if (view == null) return;
        float radius = DiPlayStyle.dp(this, 14);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(palette.button);
        shape.setCornerRadius(radius);
        shape.setStroke(DiPlayStyle.dp(this, 1), palette.outline);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(radius);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple), shape, mask));
    }

    private void setAccentText(int id) {
        TextView tv = findViewById(id);
        if (tv != null) tv.setTextColor(palette.accent);
    }

    private void setPrimaryText(int id) {
        TextView tv = findViewById(id);
        if (tv != null) tv.setTextColor(palette.textPrimary);
    }

    private void setSecondaryText(int id) {
        TextView tv = findViewById(id);
        if (tv != null) tv.setTextColor(palette.textSecondary);
    }

    private void bindControls() {
        btnBack.setOnClickListener(v -> finish());

        swHeadsetAudio.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!buttonView.isPressed()) return;
            boolean running = SiQiRelayBridge.hasSession();
            Toast.makeText(
                    this,
                    isChecked
                            ? (running ? "已切为 iPhone 蓝牙耳机出声，正在重连 CarPlay..." : "已设为声音与 Siri 走 iPhone 蓝牙耳机")
                            : (running ? "已切回手机端播放音频，正在重连 CarPlay..." : "已切回手机端播放 CarPlay 音频"),
                    Toast.LENGTH_SHORT
            ).show();
            configExecutor.execute(() -> DiPlayConfigOptimizer.setHeadsetAudioDefault(SettingsActivity.this, isChecked, true));
        });

        swAutoConnect.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!buttonView.isPressed()) return;
            AutoConnectManager.getInstance(this).setAutoConnectEnabled(isChecked);
            updateAutoConnectSummary();
            if (isChecked) {
                AutoConnectManager.getInstance(this).evaluateOnAppLaunch();
            }
        });

        swAutoBackground.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!buttonView.isPressed()) return;
            AutoConnectManager.getInstance(this).setAutoBackgroundEnabled(isChecked);
        });

        btnDisplayModeProtocol.setOnClickListener(v -> {
            if (!DiPlayConfigOptimizer.isCustomResolutionMode(this)) return;
            int restoreId = DiPlayConfigOptimizer.getLastBuiltInBikeModelPreset(this);
            DiPlayConfigOptimizer.setBikeModelPreset(this, restoreId);
            updatePresetButtonsUi();
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
            applyPresetConfigAndReconnect("已切换为「" + spec.title + "」协议");
        });

        btnDisplayModeCustom.setOnClickListener(v -> {
            if (DiPlayConfigOptimizer.isCustomResolutionMode(this)) return;
            DiPlayConfigOptimizer.setBikeModelPreset(this, DiPlayConfigOptimizer.MODEL_CUSTOM);
            updatePresetButtonsUi();
            applyPresetConfigAndReconnect("已切换为自定义分辨率模式");
        });

        rowBikeModelPicker.setOnClickListener(this::showProtocolFloatingMenu);
        btnKoveNetworkConfig.setOnClickListener(v -> showKoveNetworkConfigDialog());
        btnResolutionTuner.setOnClickListener(v -> startActivity(new Intent(this, ResolutionTunerActivity.class)));

        btnIconXl.setOnClickListener(v -> applyIconPreset(DiPlayConfigOptimizer.ICON_MODE_XL, "已选超大图标"));
        btnIconLarge.setOnClickListener(v -> applyIconPreset(DiPlayConfigOptimizer.ICON_MODE_LARGE, "已选大图标推荐"));
        btnIconStd.setOnClickListener(v -> applyIconPreset(DiPlayConfigOptimizer.ICON_MODE_STANDARD, "已选标准图标"));

        btnOptimizeConfig.setOnClickListener(v -> applyPresetConfigAndReconnect("已保存画面参数"));

        btnForceIdr.setOnClickListener(v -> {
            if (bridgeService != null) {
                if (bridgeService.getClusterServer() != null) {
                    bridgeService.getClusterServer().forceKeyframe();
                }
                if (bridgeService.getEasyConnServer() != null && bridgeService.getEasyConnServer().isConnected()) {
                    bridgeService.getEasyConnServer().forceKeyframe();
                }
            }
            Toast.makeText(this, "已刷新仪表画面", Toast.LENGTH_SHORT).show();
        });

        btnScanUsb.setOnClickListener(v -> {
            if (bridgeService != null && bridgeService.getDongleManager() != null) {
                bridgeService.getDongleManager().scanUsbDevices();
                Toast.makeText(this, "正在扫描 USB CarPlay 盒子...", Toast.LENGTH_SHORT).show();
            }
        });

        btnDiagnosticLog.setOnClickListener(v -> startActivity(new Intent(this, DiagnosticLogActivity.class)));

        btnFirstLaunchGuide.setOnClickListener(v -> MainActivity.showFirstLaunchGuideDialog(this, false));

        btnDiPlayAdvanced.setOnClickListener(v -> {
            try {
                SiQiRelayBridge.launchDiPlayHome(this, "settings");
            } catch (Exception e) {
                Toast.makeText(this, "打开失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });

        btnKeyUp.setOnClickListener(v -> HandlebarKeyBridge.getInstance().dispatchAction(
                HandlebarKeyBridge.KeyAction.UP, KeyEvent.KEYCODE_DPAD_UP, false));
        btnKeyDown.setOnClickListener(v -> HandlebarKeyBridge.getInstance().dispatchAction(
                HandlebarKeyBridge.KeyAction.DOWN, KeyEvent.KEYCODE_DPAD_DOWN, false));
        btnKeyConfirm.setOnClickListener(v -> HandlebarKeyBridge.getInstance().dispatchAction(
                HandlebarKeyBridge.KeyAction.CONFIRM, KeyEvent.KEYCODE_DPAD_CENTER, false));
        btnKeyBack.setOnClickListener(v -> HandlebarKeyBridge.getInstance().dispatchAction(
                HandlebarKeyBridge.KeyAction.BACK, KeyEvent.KEYCODE_BACK, false));

        handlebarKeyListener = (action, keyCode, isLongPress) -> runOnUiThread(() -> {
            if (tvSettingsKeyLog != null) {
                tvSettingsKeyLog.setText("最近触发: " + action.title + (isLongPress ? " [长按呼出Siri]" : ""));
                tvSettingsKeyLog.setTextColor(palette.accent);
            }
        });
        HandlebarKeyBridge.getInstance().addListener(handlebarKeyListener);

        btnOpenSourceCredits.setOnClickListener(v -> showOpenSourceCreditsDialog());
        btnAuthorGithub.setOnClickListener(v -> openExternalUrl(AUTHOR_GITHUB_URL));
        btnAuthorDouyin.setOnClickListener(v -> openExternalUrl(AUTHOR_DOUYIN_URL));
    }

    private void showKoveNetworkConfigDialog() {
        final android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad / 2, pad, 0);

        final TextView hint = new TextView(this);
        hint.setText("适用于凯越 625X（Yunmo TCP 8200）及官方仪表 Erya（11111/11113）直连 IP；思骑仪表的凯越 450RR / 450 Rally / 800X 无需修改。");
        hint.setTextSize(12f);
        hint.setTextColor(palette.textSecondary);
        root.addView(hint);

        final android.widget.EditText etIp = new android.widget.EditText(this);
        etIp.setHint("仪表热点 IP（默认 192.168.4.1 / 192.168.0.1）");
        etIp.setText(DiPlayConfigOptimizer.getKoveTargetIp(this));
        etIp.setSingleLine(true);
        root.addView(etIp);

        final android.widget.EditText etVideoPort = new android.widget.EditText(this);
        etVideoPort.setHint("Erya 视频端口（默认 11111）");
        etVideoPort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etVideoPort.setText(String.valueOf(DiPlayConfigOptimizer.getEryaVideoPort(this)));
        etVideoPort.setSingleLine(true);
        root.addView(etVideoPort);

        final android.widget.EditText etCtrlPort = new android.widget.EditText(this);
        etCtrlPort.setHint("Erya 控制端口（默认 11113）");
        etCtrlPort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etCtrlPort.setText(String.valueOf(DiPlayConfigOptimizer.getEryaControlPort(this)));
        etCtrlPort.setSingleLine(true);
        root.addView(etCtrlPort);

        new AlertDialog.Builder(this)
                .setTitle("625X / Erya 直连 IP 与端口")
                .setView(root)
                .setPositiveButton("保存并重连", (dialog, which) -> {
                    String ip = etIp.getText() != null ? etIp.getText().toString().trim() : "";
                    if (ip.isEmpty()) ip = "192.168.4.1";
                    int vPort = 11111;
                    int cPort = 11113;
                    try {
                        vPort = Integer.parseInt(etVideoPort.getText().toString().trim());
                    } catch (Exception ignored) {}
                    try {
                        cPort = Integer.parseInt(etCtrlPort.getText().toString().trim());
                    } catch (Exception ignored) {}
                    DiPlayConfigOptimizer.setKoveTargetIp(this, ip);
                    DiPlayConfigOptimizer.setEryaPorts(this, vPort, cPort);
                    if (bridgeService != null) {
                        bridgeService.notifyBorderPresetUpdated();
                    }
                    updatePresetButtonsUi();
                    Toast.makeText(this, "已保存直连参数：" + ip + " (" + vPort + "/" + cPort + ")", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("恢复默认", (dialog, which) -> {
                    DiPlayConfigOptimizer.setKoveTargetIp(this, "192.168.4.1");
                    DiPlayConfigOptimizer.setEryaPorts(this, 11111, 11113);
                    if (bridgeService != null) {
                        bridgeService.notifyBorderPresetUpdated();
                    }
                    updatePresetButtonsUi();
                    Toast.makeText(this, "已恢复默认 IP 192.168.4.1 / 11111 / 11113", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openExternalUrl(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开链接: " + url, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Floating rounded translucent popup menu matching iOS UIMenu style (✓ checkmark on left, crisp rows).
     * Lists ONLY built-in vehicle protocols; custom resolution is strictly separated via the mode toggle.
     */
    private void showProtocolFloatingMenu(View anchor) {
        if (protocolPopupWindow != null && protocolPopupWindow.isShowing()) {
            protocolPopupWindow.dismiss();
        }
        DiPlayConfigOptimizer.BikePresetSpec[] presets = DiPlayConfigOptimizer.getBuiltInProtocolPresets();
        int currentId = DiPlayConfigOptimizer.getBikeModelPreset(this);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setCornerRadius(DiPlayStyle.dp(this, 18));
        if (palette.night) {
            cardBg.setColor(Color.argb(242, 32, 37, 46));
            cardBg.setStroke(DiPlayStyle.dp(this, 1), Color.argb(72, 255, 255, 255));
        } else {
            cardBg.setColor(Color.argb(246, 250, 251, 254));
            cardBg.setStroke(DiPlayStyle.dp(this, 1), Color.argb(46, 28, 36, 52));
        }
        container.setBackground(cardBg);
        int vertPad = DiPlayStyle.dp(this, 6);
        container.setPadding(0, vertPad, 0, vertPad);
        container.setClipToOutline(true);

        int popupWidth = Math.max(anchor.getWidth(), DiPlayStyle.dp(this, 260));
        int screenMaxW = getResources().getDisplayMetrics().widthPixels - DiPlayStyle.dp(this, 36);
        popupWidth = Math.min(popupWidth, screenMaxW);

        final PopupWindow popup = new PopupWindow(
                container,
                popupWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true
        );
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setElevation(DiPlayStyle.dp(this, 18));
        popup.setOutsideTouchable(true);

        int dividerColor = palette.night ? Color.argb(38, 255, 255, 255) : Color.argb(26, 28, 36, 52);
        int rowHeight = DiPlayStyle.dp(this, 46);
        int hPad = DiPlayStyle.dp(this, 16);
        int checkColW = DiPlayStyle.dp(this, 26);

        for (int i = 0; i < presets.length; i++) {
            final DiPlayConfigOptimizer.BikePresetSpec item = presets[i];
            boolean selected = (item.id == currentId);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(hPad, 0, hPad, 0);
            row.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight));
            GradientDrawable rowMask = new GradientDrawable();
            rowMask.setColor(Color.WHITE);
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(palette.ripple), null, rowMask));

            TextView tvCheck = new TextView(this);
            tvCheck.setText(selected ? "✓" : "");
            tvCheck.setTextSize(16f);
            tvCheck.setTextColor(palette.night ? Color.WHITE : palette.accent);
            tvCheck.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            tvCheck.setLayoutParams(new LinearLayout.LayoutParams(checkColW, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.addView(tvCheck);

            TextView tvTitle = new TextView(this);
            tvTitle.setText(item.title);
            tvTitle.setTextSize(15f);
            tvTitle.setMaxLines(1);
            tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvTitle.setTextColor(palette.textPrimary);
            if (selected) {
                tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
            }
            tvTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(tvTitle);

            row.setOnClickListener(v -> {
                popup.dismiss();
                if (item.id != DiPlayConfigOptimizer.getBikeModelPreset(SettingsActivity.this)) {
                    DiPlayConfigOptimizer.setBikeModelPreset(SettingsActivity.this, item.id);
                    updatePresetButtonsUi();
                    applyPresetConfigAndReconnect("已切换为「" + item.title + "」协议");
                }
            });
            container.addView(row);

            if (i < presets.length - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
                divLp.setMarginStart(hPad + checkColW);
                divider.setLayoutParams(divLp);
                container.addView(divider);
            }
        }

        protocolPopupWindow = popup;
        popup.showAsDropDown(anchor, 0, DiPlayStyle.dp(this, 6));
    }

    private void refreshAllStates() {
        swHeadsetAudio.setChecked(DiPlayConfigOptimizer.isHeadsetAudioDefault(this));
        AutoConnectManager acm = AutoConnectManager.getInstance(this);
        swAutoConnect.setChecked(acm.isAutoConnectEnabled());
        swAutoBackground.setChecked(acm.isAutoBackgroundEnabled());
        updateAutoConnectSummary();
        updatePresetButtonsUi();
        updateDongleStatus();
    }

    private void updateAutoConnectSummary() {
        AutoConnectManager acm = AutoConnectManager.getInstance(this);
        tvAutoConnectSummary.setText(acm.getStatusSummary());
        tvAutoConnectSummary.setTextColor(acm.isReadyForAutoConnect() ? palette.success : palette.textSecondary);
    }

    private void applyIconPreset(int mode, String msg) {
        DiPlayConfigOptimizer.setIconSizeMode(this, mode);
        updatePresetButtonsUi();
        applyPresetConfigAndReconnect(msg);
    }

    private void applyPresetConfigAndReconnect(String msg) {
        boolean running = SiQiRelayBridge.hasSession();
        int seq = applySeq.incrementAndGet();
        btnOptimizeConfig.setEnabled(false);
        btnOptimizeConfig.setText(running ? "正在应用并重连 CarPlay..." : "正在保存画面参数...");
        configExecutor.execute(() -> {
            boolean isLatest = (applySeq.get() == seq);
            boolean ok = DiPlayConfigOptimizer.applyOptimizedConfig(SettingsActivity.this, true, isLatest);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (applySeq.get() == seq) {
                    btnOptimizeConfig.setEnabled(true);
                    btnOptimizeConfig.setText("应用当前画面参数");
                    Toast.makeText(
                            SettingsActivity.this,
                            ok ? (running ? msg + "，正在重连生效" : msg + "，下次连接生效") : "写入失败",
                            Toast.LENGTH_SHORT
                    ).show();
                }
            });
        });
    }

    private void updatePresetButtonsUi() {
        boolean isCustom = DiPlayConfigOptimizer.isCustomResolutionMode(this);
        DiPlayStyle.styleSegmentedButton(btnDisplayModeProtocol, palette, !isCustom);
        DiPlayStyle.styleSegmentedButton(btnDisplayModeCustom, palette, isCustom);

        if (layoutProtocolModeBox != null) {
            layoutProtocolModeBox.setVisibility(isCustom ? View.GONE : View.VISIBLE);
        }
        if (layoutCustomModeBox != null) {
            layoutCustomModeBox.setVisibility(isCustom ? View.VISIBLE : View.GONE);
        }

        if (isCustom) {
            DiPlayConfigOptimizer.CustomDisplayProfile p = DiPlayConfigOptimizer.loadCustomProfile(this);
            if (tvDisplayModeHint != null) {
                tvDisplayModeHint.setText("已启用「自定义分辨率」（与车型连接协议互斥，走思骑通用协议）；如需亿联 / 625X / Erya 请切回左侧「车型连接协议」。");
            }
            if (tvCustomProfileSummary != null) {
                tvCustomProfileSummary.setText("当前自定义配置：" + p.bikeName
                        + "\n仪表推流 " + p.streamWidth + "×" + p.streamHeight
                        + " · 虚拟画布 " + p.canvasWidth + "×" + p.canvasHeight
                        + " · 视口 y=" + p.viewportTop + ", h=" + p.viewportHeight
                        + " · " + p.widthPhysicalMM + "mm");
            }
        } else {
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
            if (tvDisplayModeHint != null) {
                tvDisplayModeHint.setText("与「自定义分辨率」互斥：当前严格按所选车型协议与实车标定/协商分辨率运行。");
            }
            if (tvBikeModelValue != null) {
                tvBikeModelValue.setText("当前协议：" + spec.title);
            }
            if (tvBikeModelDesc != null) {
                tvBikeModelDesc.setText(spec.description);
            }
            if (btnKoveNetworkConfig != null) {
                btnKoveNetworkConfig.setVisibility(spec.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE
                        ? View.VISIBLE : View.GONE);
                if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
                    String ip = DiPlayConfigOptimizer.getKoveTargetIp(this);
                    btnKoveNetworkConfig.setText("亿联仪表直连 IP（留空则自动发现）："
                            + (ip.isEmpty() || "192.168.4.1".equals(ip) ? "自动发现/网关" : ip) + "  ›");
                } else {
                    btnKoveNetworkConfig.setText("625X / Erya 直连 IP 与端口："
                            + DiPlayConfigOptimizer.getKoveTargetIp(this) + " ("
                            + DiPlayConfigOptimizer.getEryaVideoPort(this) + "/"
                            + DiPlayConfigOptimizer.getEryaControlPort(this) + ")  ›");
                }
            }
            if (layoutIconSizeBox != null) {
                layoutIconSizeBox.setVisibility(View.VISIBLE);
            }
            int iconMode = DiPlayConfigOptimizer.getIconSizeMode(this);
            DiPlayStyle.styleSegmentedButton(btnIconXl, palette, iconMode == DiPlayConfigOptimizer.ICON_MODE_XL);
            DiPlayStyle.styleSegmentedButton(btnIconLarge, palette, iconMode == DiPlayConfigOptimizer.ICON_MODE_LARGE);
            DiPlayStyle.styleSegmentedButton(btnIconStd, palette, iconMode == DiPlayConfigOptimizer.ICON_MODE_STANDARD);
        }
    }

    private void updateDongleStatus() {
        if (bridgeService == null || bridgeService.getDongleManager() == null) return;
        CarPlayDongleManager dm = bridgeService.getDongleManager();
        tvDongleStatus.setText(dm.isConnected() ? "有线 USB 盒子: 已连接" : "有线 USB 盒子: 未接入（默认使用无线连接）");
        tvDongleStatus.setTextColor(dm.isConnected() ? palette.success : palette.textSecondary);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (HandlebarKeyBridge.getInstance().onKeyEvent(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void showOpenSourceCreditsDialog() {
        String msg =
                "摩投 遵循以下开源项目原始协议并致谢：\n\n" +
                "1. DiPlay (GNU GPL-3.0)\n" +
                "   • 仓库: https://github.com/shihabal3amri/DiPlay\n" +
                "   • 作用: 提供无外置盒子 Android 原生无线/有线 CarPlay 接收引擎 (:common 与 :shared)\n\n" +
                "2. xcertplay (GNU GPL-3.0)\n" +
                "   • 仓库: https://github.com/shilapi/xcertplay\n" +
                "   • 作用: DiPlay 上游核心 iAP2 / AirPlay / HID 协议栈实现\n\n" +
                "3. DiAuto (GNU AGPL-3.0)\n" +
                "   • 仓库: https://github.com/shihabal3amri/DiAuto\n" +
                "   • 作用: 内置设置页与简洁卡片界面风格参考\n\n" +
                "4. MOTO-HUB (GNU AGPL-3.0)\n" +
                "   • 作用: ThinkerRide BLE / Yunmo / Erya 协议与凯越车型适配参考\n\n" +
                "5. 上游协议与第三方依赖致谢：\n" +
                "   • LIVI (github.com/f-io/LIVI) & Showcase (github.com/amineross/showcase)\n" +
                "   • SpeexDSP 1.2.1 (BSD-3-Clause) · Concentus (Opus BSD)\n" +
                "   • AndroidX / Jetpack Compose / JmDNS (Apache-2.0) · Bouncy Castle (MIT)\n\n" +
                "完整许可文本详见源码根目录 LICENSE 与 docs/THIRD_PARTY_NOTICES.md。\n" +
                "CarPlay 为 Apple Inc. 注册商标。";
        new AlertDialog.Builder(this)
                .setTitle("开源项目声明与致谢")
                .setMessage(msg)
                .setPositiveButton("确定", null)
                .show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (protocolPopupWindow != null && protocolPopupWindow.isShowing()) {
            protocolPopupWindow.dismiss();
            protocolPopupWindow = null;
        }
        configExecutor.shutdown();
        if (handlebarKeyListener != null) {
            HandlebarKeyBridge.getInstance().removeListener(handlebarKeyListener);
            handlebarKeyListener = null;
        }
        if (isBound) {
            unbindService(serviceConnection);
            isBound = false;
        }
    }
}
