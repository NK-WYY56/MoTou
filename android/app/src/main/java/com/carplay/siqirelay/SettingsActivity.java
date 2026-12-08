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
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.carplay.siqirelay.carplay.DiPlayConfigOptimizer;
import com.carplay.siqirelay.ui.DiPlayStyle;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Streamlined 3-card Settings screen for 摩投 Android:
 *  1. Vehicle Protocol & Independent Custom Resolution Override
 *  2. Diagnostics, Force Keyframe & Onboarding Guide
 *  3. Version & Open-Source Credits
 */
public class SettingsActivity extends Activity {

    private Switch swCustomResolution;
    private View rowBikeModelPicker;
    private View layoutIconSizeBox;
    private TextView tvBikeModelValue;
    private TextView tvBikeModelChevron;
    private TextView tvBikeModelDesc;
    private TextView tvCustomProfileSummary;
    private TextView tvSettingsVersionBadge;
    private TextView tvAppVersionInfo;

    private Button btnBack;
    private Button btnIconXl;
    private Button btnIconLarge;
    private Button btnIconStd;
    private Button btnKoveNetworkConfig;
    private Button btnResolutionTuner;
    private Button btnForceIdr;
    private Button btnDiagnosticLog;
    private Button btnFirstLaunchGuide;
    private Button btnAuthorGithub;
    private Button btnAuthorDouyin;
    private PopupWindow protocolPopupWindow;

    private static final String AUTHOR_GITHUB_URL = "https://github.com/NK-WYY56/MoTou";
    private static final String AUTHOR_DOUYIN_URL = "https://v.douyin.com/1BVqQqBYtuc/";

    private BridgeService bridgeService;
    private boolean isBound = false;
    private DiPlayStyle.Palette palette;

    private final ExecutorService configExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SettingsConfigWorker");
        t.setDaemon(true);
        return t;
    });

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bridgeService = ((BridgeService.LocalBinder) binder).getService();
            isBound = true;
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

        bindService(new Intent(this, BridgeService.class), serviceConnection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePresetButtonsUi();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        palette = DiPlayStyle.palette(this);
        DiPlayStyle.applyWindowChrome(this, findViewById(R.id.settings_root_scroll));
        applyDiPlayTheme();
        updatePresetButtonsUi();
    }

    private void initViews() {
        btnBack = findViewById(R.id.btn_settings_back);
        swCustomResolution = findViewById(R.id.sw_custom_resolution);

        rowBikeModelPicker = findViewById(R.id.row_bike_model_picker);
        layoutIconSizeBox = findViewById(R.id.layout_icon_size_box);
        tvBikeModelValue = findViewById(R.id.tv_bike_model_value);
        tvBikeModelChevron = findViewById(R.id.tv_bike_model_chevron);
        tvBikeModelDesc = findViewById(R.id.tv_bike_model_desc);
        tvCustomProfileSummary = findViewById(R.id.tv_custom_profile_summary);
        tvSettingsVersionBadge = findViewById(R.id.tv_settings_version_badge);
        tvAppVersionInfo = findViewById(R.id.tv_app_version_info);
        populateVersionLabels();

        btnIconXl = findViewById(R.id.btn_icon_xl);
        btnIconLarge = findViewById(R.id.btn_icon_large);
        btnIconStd = findViewById(R.id.btn_icon_std);
        btnKoveNetworkConfig = findViewById(R.id.btn_kove_network_config);
        btnResolutionTuner = findViewById(R.id.btn_resolution_tuner);

        btnForceIdr = findViewById(R.id.btn_force_idr);
        btnDiagnosticLog = findViewById(R.id.btn_diagnostic_log);
        btnFirstLaunchGuide = findViewById(R.id.btn_first_launch_guide);
        btnAuthorGithub = findViewById(R.id.btn_author_github);
        btnAuthorDouyin = findViewById(R.id.btn_author_douyin);
    }

    private void applyDiPlayTheme() {
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_display), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_tools), palette);
        DiPlayStyle.styleCard(findViewById(R.id.card_settings_credits), palette);
        styleProtocolSelectorPill(rowBikeModelPicker);
        DiPlayStyle.styleInnerBox(tvCustomProfileSummary, palette);

        setAccentText(R.id.tv_kicker_display);
        setAccentText(R.id.tv_kicker_tools);
        setAccentText(R.id.tv_kicker_credits);
        setPrimaryText(R.id.tv_bike_model_value);
        setSecondaryText(R.id.tv_bike_model_chevron);
        setPrimaryText(R.id.tv_settings_title);
        setPrimaryText(R.id.tv_app_version_info);
        if (tvSettingsVersionBadge != null) {
            DiPlayStyle.styleChip(tvSettingsVersionBadge, palette, palette.accent);
        }
        setPrimaryText(R.id.tv_bike_model_label);
        setPrimaryText(R.id.tv_custom_resolution_title);
        setPrimaryText(R.id.tv_icon_size_label);

        setSecondaryText(R.id.tv_custom_resolution_desc);
        setSecondaryText(R.id.tv_bike_model_desc);
        setSecondaryText(R.id.tv_custom_profile_summary);
        setSecondaryText(R.id.tv_credits_summary);

        DiPlayStyle.styleSecondaryButton(btnBack, palette);
        DiPlayStyle.styleSecondaryButton(btnKoveNetworkConfig, palette);
        DiPlayStyle.styleSecondaryButton(btnResolutionTuner, palette);
        DiPlayStyle.styleSecondaryButton(btnForceIdr, palette);
        DiPlayStyle.stylePrimaryButton(btnDiagnosticLog, palette);
        DiPlayStyle.styleSecondaryButton(btnFirstLaunchGuide, palette);
        DiPlayStyle.styleSecondaryButton(btnAuthorGithub, palette);
        DiPlayStyle.styleSecondaryButton(btnAuthorDouyin, palette);
        DiPlayStyle.styleSwitch(swCustomResolution, palette);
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

    private void populateVersionLabels() {
        String verName = "1.1.2-beta3";
        long verCode = 26L;
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null) {
                if (pi.versionName != null && !pi.versionName.trim().isEmpty()) verName = pi.versionName.trim();
                verCode = android.os.Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            }
        } catch (Exception ignored) {}
        String shortTag = verName.startsWith("v") ? verName : ("v" + verName);
        if (tvSettingsVersionBadge != null) tvSettingsVersionBadge.setText(shortTag);
        if (tvAppVersionInfo != null) tvAppVersionInfo.setText("当前版本：" + shortTag + " (Build " + verCode + ")");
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

        swCustomResolution.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (!buttonView.isPressed()) return;
            DiPlayConfigOptimizer.setCustomResolutionEnabled(this, isChecked);
            updatePresetButtonsUi();
            DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);
            applyConfig(isChecked
                    ? ("已保留「" + spec.title + "」协议并开启自定义分辨率")
                    : ("已关闭自定义分辨率，恢复「" + spec.title + "」默认参数"));
        });

        rowBikeModelPicker.setOnClickListener(this::showProtocolFloatingMenu);
        btnKoveNetworkConfig.setOnClickListener(v -> showKoveNetworkConfigDialog());
        btnResolutionTuner.setOnClickListener(v -> startActivity(new Intent(this, ResolutionTunerActivity.class)));

        btnIconXl.setOnClickListener(v -> applyIconPreset(DiPlayConfigOptimizer.ICON_MODE_XL, "已选超大图标"));
        btnIconLarge.setOnClickListener(v -> applyIconPreset(DiPlayConfigOptimizer.ICON_MODE_LARGE, "已选大图标推荐"));
        btnIconStd.setOnClickListener(v -> applyIconPreset(DiPlayConfigOptimizer.ICON_MODE_STANDARD, "已选标准图标"));

        btnForceIdr.setOnClickListener(v -> {
            if (bridgeService != null) {
                if (bridgeService.getClusterServer() != null) bridgeService.getClusterServer().forceKeyframe();
                if (bridgeService.getEasyConnServer() != null && bridgeService.getEasyConnServer().isConnected()) bridgeService.getEasyConnServer().forceKeyframe();
                if (bridgeService.getEryaClient() != null && bridgeService.getEryaClient().isConnected()) bridgeService.getEryaClient().forceKeyframe();
                if (bridgeService.getPhoneMirrorStreamer() != null && bridgeService.getPhoneMirrorStreamer().isMirroring()) bridgeService.getPhoneMirrorStreamer().forceKeyframe();
                if (bridgeService.getCarLifeReceiver() != null && bridgeService.getCarLifeReceiver().isRunning()) bridgeService.getCarLifeReceiver().requestKeyframe();
            }
            Toast.makeText(this, "已刷新仪表关键帧", Toast.LENGTH_SHORT).show();
        });

        btnDiagnosticLog.setOnClickListener(v -> startActivity(new Intent(this, DiagnosticLogActivity.class)));
        btnFirstLaunchGuide.setOnClickListener(v -> MainActivity.showFirstLaunchGuideDialog(this, false));
        btnAuthorGithub.setOnClickListener(v -> openExternalUrl(AUTHOR_GITHUB_URL));
        btnAuthorDouyin.setOnClickListener(v -> openExternalUrl(AUTHOR_DOUYIN_URL));
    }

    private void applyIconPreset(int mode, String msg) {
        DiPlayConfigOptimizer.setIconSizeMode(this, mode);
        updatePresetButtonsUi();
        applyConfig(msg);
    }

    private void applyConfig(String msg) {
        configExecutor.execute(() -> {
            DiPlayConfigOptimizer.applyOptimizedConfig(SettingsActivity.this, true, true);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    Toast.makeText(SettingsActivity.this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void showKoveNetworkConfigDialog() {
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad / 2, pad, 0);

        final TextView hint = new TextView(this);
        hint.setText("留空 IP 时将自动使用蓝牙引导 / 网关发现；手动填写适用于固定 IP 的 625X、亿联或尔雅仪表。");
        hint.setTextSize(12f);
        hint.setTextColor(palette.textSecondary);
        root.addView(hint);

        final EditText etIp = new EditText(this);
        etIp.setHint("仪表 IP（留空则自动探测 / 蓝牙获取）");
        etIp.setText(DiPlayConfigOptimizer.getKoveTargetIp(this));
        etIp.setSingleLine(true);
        root.addView(etIp);

        final EditText etVideoPort = new EditText(this);
        etVideoPort.setHint("Erya 视频端口（默认 11111）");
        etVideoPort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etVideoPort.setText(String.valueOf(DiPlayConfigOptimizer.getEryaVideoPort(this)));
        etVideoPort.setSingleLine(true);
        root.addView(etVideoPort);

        final EditText etCtrlPort = new EditText(this);
        etCtrlPort.setHint("Erya 控制端口（默认 11113）");
        etCtrlPort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        etCtrlPort.setText(String.valueOf(DiPlayConfigOptimizer.getEryaControlPort(this)));
        etCtrlPort.setSingleLine(true);
        root.addView(etCtrlPort);

        new AlertDialog.Builder(this)
                .setTitle("直连 IP 与端口配置")
                .setView(root)
                .setPositiveButton("保存并应用", (dialog, which) -> {
                    String ip = etIp.getText() != null ? etIp.getText().toString().trim() : "";
                    int vPort = 11111;
                    int cPort = 11113;
                    try { vPort = Integer.parseInt(etVideoPort.getText().toString().trim()); } catch (Exception ignored) {}
                    try { cPort = Integer.parseInt(etCtrlPort.getText().toString().trim()); } catch (Exception ignored) {}
                    DiPlayConfigOptimizer.setKoveTargetIp(this, ip);
                    DiPlayConfigOptimizer.setEryaPorts(this, vPort, cPort);
                    if (bridgeService != null) bridgeService.notifyBorderPresetUpdated();
                    updatePresetButtonsUi();
                    Toast.makeText(this, "已保存直连参数", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("清空恢复自动", (dialog, which) -> {
                    DiPlayConfigOptimizer.setKoveTargetIp(this, "");
                    DiPlayConfigOptimizer.setEryaPorts(this, 11111, 11113);
                    if (bridgeService != null) bridgeService.notifyBorderPresetUpdated();
                    updatePresetButtonsUi();
                    Toast.makeText(this, "已恢复自动探测与默认端口 11111/11113", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openExternalUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, "无法打开链接: " + url, Toast.LENGTH_SHORT).show();
        }
    }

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

        int popupWidth = Math.max(anchor.getWidth(), DiPlayStyle.dp(this, 268));
        int screenMaxW = getResources().getDisplayMetrics().widthPixels - DiPlayStyle.dp(this, 36);
        popupWidth = Math.min(popupWidth, screenMaxW);

        final PopupWindow popup = new PopupWindow(container, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setElevation(DiPlayStyle.dp(this, 18));
        popup.setOutsideTouchable(true);

        int dividerColor = palette.night ? Color.argb(38, 255, 255, 255) : Color.argb(26, 28, 36, 52);
        int rowHeight = DiPlayStyle.dp(this, 44);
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
            tvTitle.setTextSize(14.5f);
            tvTitle.setMaxLines(1);
            tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvTitle.setTextColor(palette.textPrimary);
            if (selected) tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
            tvTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(tvTitle);

            row.setOnClickListener(v -> {
                popup.dismiss();
                if (item.id != DiPlayConfigOptimizer.getBikeModelPreset(SettingsActivity.this)) {
                    DiPlayConfigOptimizer.setBikeModelPreset(SettingsActivity.this, item.id);
                    updatePresetButtonsUi();
                    applyConfig("已切换为「" + item.title + "」");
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

    private void updatePresetButtonsUi() {
        boolean isCustom = DiPlayConfigOptimizer.isCustomResolutionEnabled(this);
        DiPlayConfigOptimizer.BikePresetSpec spec = DiPlayConfigOptimizer.getActivePresetSpec(this);

        tvBikeModelValue.setText("当前协议：" + spec.title);
        tvBikeModelDesc.setText(spec.description);

        btnKoveNetworkConfig.setVisibility(spec.transport != DiPlayConfigOptimizer.TRANSPORT_THINKERRIDE
                ? View.VISIBLE : View.GONE);
        String ip = DiPlayConfigOptimizer.getKoveTargetIp(this);
        String ipTag = ip.isEmpty() ? "自动探测/蓝牙获取" : ip;
        if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_ERYA) {
            btnKoveNetworkConfig.setText("尔雅直连 IP 与端口：" + ipTag + " ("
                    + DiPlayConfigOptimizer.getEryaVideoPort(this) + "/"
                    + DiPlayConfigOptimizer.getEryaControlPort(this) + ")  ›");
        } else if (spec.transport == DiPlayConfigOptimizer.TRANSPORT_EASYCONN) {
            btnKoveNetworkConfig.setText("亿联仪表直连 IP：" + ipTag + "  ›");
        } else {
            btnKoveNetworkConfig.setText("625X 直连 IP：" + (ip.isEmpty() ? "192.168.4.1" : ip) + "  ›");
        }

        swCustomResolution.setChecked(isCustom);
        tvCustomProfileSummary.setVisibility(isCustom ? View.VISIBLE : View.GONE);
        if (isCustom) {
            DiPlayConfigOptimizer.CustomDisplayProfile p = DiPlayConfigOptimizer.loadCustomProfile(this);
            tvCustomProfileSummary.setText("已叠加自定义分辨率（保留「" + spec.title + "」协议）：" + p.bikeName
                    + "\n推流 " + p.streamWidth + "×" + p.streamHeight
                    + " · 画布 " + p.canvasWidth + "×" + p.canvasHeight
                    + " · 视口 y=" + p.viewportTop + ", h=" + p.viewportHeight);
        }

        boolean showIconBox = !isCustom && spec.id == DiPlayConfigOptimizer.MODEL_KOVE_450RR;
        layoutIconSizeBox.setVisibility(showIconBox ? View.VISIBLE : View.GONE);
        if (showIconBox) {
            int iconMode = DiPlayConfigOptimizer.getIconSizeMode(this);
            DiPlayStyle.styleSegmentedButton(btnIconXl, palette, iconMode == DiPlayConfigOptimizer.ICON_MODE_XL);
            DiPlayStyle.styleSegmentedButton(btnIconLarge, palette, iconMode == DiPlayConfigOptimizer.ICON_MODE_LARGE);
            DiPlayStyle.styleSegmentedButton(btnIconStd, palette, iconMode == DiPlayConfigOptimizer.ICON_MODE_STANDARD);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (protocolPopupWindow != null && protocolPopupWindow.isShowing()) {
            protocolPopupWindow.dismiss();
            protocolPopupWindow = null;
        }
        configExecutor.shutdown();
        if (isBound) {
            unbindService(serviceConnection);
            isBound = false;
        }
    }
}
