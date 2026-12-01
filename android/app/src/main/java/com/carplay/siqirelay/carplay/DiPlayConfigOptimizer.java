package com.carplay.siqirelay.carplay;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.shilapi.xcertplay.SiQiRelayBridge;

/**
 * Configures embedded DiPlay AirPlay parameters directly in-process via SharedPreferences
 * (bike cluster model preset, resolution scale, physical width mm for icon sizing,
 * square-corner full-bleed mode, audio headset routing, and OEM identity).
 */
public class DiPlayConfigOptimizer {
    private static final String TAG = "DiPlayConfigOptimizer";
    private static final String DIPLAY_PREFS = "xcertplay_airplay";
    private static final String LOCAL_PREF = "carplay_optimizer_prefs";
    private static final String KEY_BIKE_MODEL = "bike_model_preset";
    private static final String KEY_LAST_PROTOCOL_MODEL = "last_protocol_bike_model_v1";
    private static final String KEY_CUSTOM_RESOLUTION_ENABLED = "custom_resolution_enabled_v1";
    private static final String KEY_ICON_MODE = "icon_size_mode";
    private static final String KEY_DEFAULTS_SEEDED = "defaults_seeded_v7";
    private static final String KEY_AUDIO_HEADSET_SEEDED = "audio_headset_default_seeded_v1";
    private static final String KEY_CAR_BLUETOOTH_AUDIO = "car_bluetooth_audio";
    private static final String KEY_SOURCE_MODE = "projection_source_mode_v1";
    private static final String KEY_CUSTOM_BIKE_NAME = "custom_bike_name";
    private static final String KEY_CUSTOM_STREAM_W = "custom_stream_w";
    private static final String KEY_CUSTOM_STREAM_H = "custom_stream_h";
    private static final String KEY_CUSTOM_CANVAS_W = "custom_canvas_w";
    private static final String KEY_CUSTOM_CANVAS_H = "custom_canvas_h";
    private static final String KEY_CUSTOM_VP_TOP = "custom_vp_top";
    private static final String KEY_CUSTOM_VP_H = "custom_vp_h";
    private static final String KEY_CUSTOM_PHYSICAL_MM = "custom_physical_mm";
    private static final String KEY_CUSTOM_SQUARE_CORNERS = "custom_square_corners";
    private static final String KEY_KOVE_TARGET_IP = "kove_target_ip";
    private static final String KEY_ERYA_VIDEO_PORT = "kove_erya_video_port";
    private static final String KEY_ERYA_CONTROL_PORT = "kove_erya_control_port";

    // Projection source modes (keeps wireless CarPlay relay default, adds local CarLife & phone screen mirror)
    public static final int SOURCE_MODE_CARPLAY = 0;
    public static final int SOURCE_MODE_CARLIFE = 1;
    public static final int SOURCE_MODE_MIRROR = 2;

    // Bike cluster transport protocols
    public static final int TRANSPORT_THINKERRIDE = 0;
    public static final int TRANSPORT_YUNMO = 1;
    public static final int TRANSPORT_ERYA = 2;
    public static final int TRANSPORT_EASYCONN = 3;

    // Bike cluster model presets (synced with CarWithin Kove vehicle support)
    public static final int MODEL_KOVE_450RR = 0;
    public static final int MODEL_CUSTOM = 1;
    public static final int MODEL_KOVE_450_RALLY = 2;
    public static final int MODEL_KOVE_800X = 3;
    public static final int MODEL_KOVE_625X = 4;
    public static final int MODEL_KOVE_ERYA = 5;
    public static final int MODEL_KOVE_450RR_EASYCONN = 6;
    public static final int MODEL_GENERIC_EASYCONN = 7;

    // Icon size presets (on 450RR 2560x1120 base: 1024x448 / 1280x560 / 1536x672, all 16px-aligned)
    public static final int ICON_MODE_XL = 0;       // 40%, 100mm -> Largest icons & lowest latency
    public static final int ICON_MODE_LARGE = 1;    // 50%, 100mm -> Default recommended (crisp large icons)
    public static final int ICON_MODE_STANDARD = 2; // 60%, 200mm -> Smaller 5-col grid

    public static final class BikePresetSpec {
        public final int id;
        public final String title;
        public final String description;
        public final int transport;
        public final boolean usesThinkerBleHandshake;
        public final boolean byteCatBLE;
        public final String defaultTargetIp;
        public final int targetFps;
        public final int streamWidth;
        public final int streamHeight;
        public final int baseWidth;
        public final int baseHeight;
        public final int viewportTop;
        public final int viewportHeight;
        public final float overscanX;
        public final boolean disableSafeAreaSquareCorners;
        public final String oemLabel;
        public final String manufacturer;
        public final String modelName;
        public final String projectionEntryGuide;

        BikePresetSpec(
                int id,
                String title,
                String description,
                int transport,
                boolean usesThinkerBleHandshake,
                boolean byteCatBLE,
                String defaultTargetIp,
                int targetFps,
                int streamWidth,
                int streamHeight,
                int baseWidth,
                int baseHeight,
                int viewportTop,
                int viewportHeight,
                float overscanX,
                boolean disableSafeAreaSquareCorners,
                String oemLabel,
                String manufacturer,
                String modelName,
                String projectionEntryGuide
        ) {
            this.id = id;
            this.title = title;
            this.description = description;
            this.transport = transport;
            this.usesThinkerBleHandshake = usesThinkerBleHandshake;
            this.byteCatBLE = byteCatBLE;
            this.defaultTargetIp = defaultTargetIp;
            this.targetFps = targetFps;
            this.streamWidth = streamWidth;
            this.streamHeight = streamHeight;
            this.baseWidth = baseWidth;
            this.baseHeight = baseHeight;
            this.viewportTop = viewportTop;
            this.viewportHeight = viewportHeight;
            this.overscanX = overscanX;
            this.disableSafeAreaSquareCorners = disableSafeAreaSquareCorners;
            this.oemLabel = oemLabel;
            this.manufacturer = manufacturer;
            this.modelName = modelName;
            this.projectionEntryGuide = projectionEntryGuide;
        }
    }

    public static final class CustomTemplate {
        public final String label;
        public final CustomDisplayProfile profile;

        public CustomTemplate(String label, CustomDisplayProfile profile) {
            this.label = label;
            this.profile = profile;
        }
    }

    /**
     * User-tunable display profile for non-450RR Thinkerride (SiQi) clusters to fix black screens
     * or aspect-ratio stretching, matching iOS SiqiCustomDisplayProfile.
     */
    public static final class CustomDisplayProfile {
        public String bikeName;
        public int streamWidth;
        public int streamHeight;
        public int canvasWidth;
        public int canvasHeight;
        public int viewportTop;
        public int viewportHeight;
        public int widthPhysicalMM;
        public boolean disableSafeAreaSquareCorners;

        public CustomDisplayProfile(
                String bikeName,
                int streamWidth,
                int streamHeight,
                int canvasWidth,
                int canvasHeight,
                int viewportTop,
                int viewportHeight,
                int widthPhysicalMM,
                boolean disableSafeAreaSquareCorners
        ) {
            this.bikeName = bikeName;
            this.streamWidth = streamWidth;
            this.streamHeight = streamHeight;
            this.canvasWidth = canvasWidth;
            this.canvasHeight = canvasHeight;
            this.viewportTop = viewportTop;
            this.viewportHeight = viewportHeight;
            this.widthPhysicalMM = widthPhysicalMM;
            this.disableSafeAreaSquareCorners = disableSafeAreaSquareCorners;
        }

        public static CustomDisplayProfile kove450RRDefault() {
            return new CustomDisplayProfile("凯越 450RR", 1280, 640, 1280, 560, 78, 484, 100, true);
        }

        public static final CustomTemplate[] COMMON_TEMPLATES = new CustomTemplate[]{
                new CustomTemplate("800×480（5寸常见）",
                        new CustomDisplayProfile("思骑 5寸 800×480", 800, 480, 800, 480, 0, 480, 120, true)),
                new CustomTemplate("1024×600（6.2寸）",
                        new CustomDisplayProfile("思骑 6.2寸 1024×600", 1024, 600, 1024, 600, 0, 600, 140, true)),
                new CustomTemplate("1280×640（450RR）", kove450RRDefault()),
                new CustomTemplate("1280×480（宽屏）",
                        new CustomDisplayProfile("思骑 宽屏 1280×480", 1280, 480, 1280, 480, 0, 480, 140, true)),
                new CustomTemplate("1280×720（720P）",
                        new CustomDisplayProfile("思骑 720P 1280×720", 1280, 720, 1280, 720, 0, 720, 160, true))
        };

        private static int evenClamped(int v, int min, int max) {
            int c = Math.max(min, Math.min(max, v));
            int even = (c / 2) * 2;
            return Math.max(min, even);
        }

        public CustomDisplayProfile sanitized() {
            int sW = evenClamped(streamWidth, 320, 1920);
            int sH = evenClamped(streamHeight, 240, 1200);
            int cW = evenClamped(canvasWidth, 320, 2560);
            int cH = evenClamped(canvasHeight, 240, 1440);
            int vTop = Math.max(0, Math.min(viewportTop, sH - 64));
            int vH = Math.max(64, Math.min(viewportHeight, sH - vTop));
            int mm = Math.max(80, Math.min(300, widthPhysicalMM));
            String cleanName = bikeName == null ? "" : bikeName.trim();
            if (cleanName.isEmpty()) cleanName = "自定义思骑仪表";
            return new CustomDisplayProfile(
                    cleanName, sW, sH, cW, cH, vTop, vH, mm, disableSafeAreaSquareCorners
            );
        }

        public BikePresetSpec toBikePresetSpec() {
            CustomDisplayProfile p = sanitized();
            return new BikePresetSpec(
                    MODEL_CUSTOM,
                    "自定义分辨率（" + p.bikeName + "）",
                    "推流 " + p.streamWidth + "×" + p.streamHeight
                            + " · 画布 " + p.canvasWidth + "×" + p.canvasHeight
                            + " · 视口 y=" + p.viewportTop + ", h=" + p.viewportHeight,
                    TRANSPORT_THINKERRIDE, false, false, "", 30,
                    p.streamWidth, p.streamHeight,
                    p.canvasWidth, p.canvasHeight,
                    p.viewportTop, p.viewportHeight,
                    1.000f,
                    p.disableSafeAreaSquareCorners,
                    "MOTOU", "MoTou", "MoTou-Custom-Cluster",
                    "自定义思骑仪表已连接！若仪表仍在常规骑行界面，请通过手把按键（如长按左侧上键）手动切入仪表投屏模式。"
            );
        }

        public String exportReport() {
            return exportReport(null);
        }

        public String exportReport(String protocolTitle) {
            CustomDisplayProfile p = sanitized();
            int bottomPad = Math.max(0, p.streamHeight - p.viewportTop - p.viewportHeight);
            String escapedName = p.bikeName.replace("\\", "\\\\").replace("\"", "\\\"");
            String protoLine = (protocolTitle != null && !protocolTitle.trim().isEmpty())
                    ? ("连接协议：" + protocolTitle.trim() + "\n")
                    : "";
            String json = "{\n"
                    + "  \"bikeName\": \"" + escapedName + "\",\n"
                    + "  \"streamWidth\": " + p.streamWidth + ",\n"
                    + "  \"streamHeight\": " + p.streamHeight + ",\n"
                    + "  \"canvasWidth\": " + p.canvasWidth + ",\n"
                    + "  \"canvasHeight\": " + p.canvasHeight + ",\n"
                    + "  \"viewportTop\": " + p.viewportTop + ",\n"
                    + "  \"viewportHeight\": " + p.viewportHeight + ",\n"
                    + "  \"widthPhysicalMM\": " + p.widthPhysicalMM + ",\n"
                    + "  \"disableSafeAreaSquareCorners\": " + p.disableSafeAreaSquareCorners + "\n"
                    + "}";
            return "【摩投 Android · 仪表实测自定义分辨率配置】\n"
                    + protoLine
                    + "车型备注：" + p.bikeName + "\n"
                    + "仪表推流分辨率（H.264 / JPEG）：" + p.streamWidth + " × " + p.streamHeight + " @ 30 FPS\n"
                    + "虚拟画布（CarPlay/CarLife）：" + p.canvasWidth + " × " + p.canvasHeight + "\n"
                    + "有效视口范围：顶部偏移 " + p.viewportTop + " px，高度 " + p.viewportHeight
                    + " px（底部留黑 " + bottomPad + " px）\n"
                    + "图标物理宽度：" + p.widthPhysicalMM + " mm\n"
                    + "直角无圆角黑边：" + (p.disableSafeAreaSquareCorners ? "开启" : "关闭") + "\n\n"
                    + "JSON 配置（可直接发给作者收录预设）：\n"
                    + json;
        }
    }

    /**
     * Registered built-in bike cluster presets (Kove full lineup + custom slot).
     */
    private static final BikePresetSpec[] PRESETS = new BikePresetSpec[]{
            new BikePresetSpec(
                    MODEL_KOVE_450RR,
                    "凯越 450RR（思骑仪表）",
                    "思骑 H.264 · 直角无圆角黑边 · 四边等距留白 · 1:1 图标比例矫正",
                    TRANSPORT_THINKERRIDE, false, false, "", 30,
                    1280, 640,
                    2560, 1120,
                    78, 484,
                    1.000f,
                    true,
                    "KOVE", "Kove", "Kove-450RR-CarPlay",
                    "450RR 仪表已连接！若仪表仍在常规骑行界面，请长按左侧手把「上键」手动进入投屏模式。"
            ),
            new BikePresetSpec(
                    MODEL_KOVE_450RR_EASYCONN,
                    "凯越 450RR（亿联仪表）",
                    "亿联 / EasyConn (PXC) H.264 投屏 · 自动发现 _EasyConn._tcp 或网关 10930 探测",
                    TRANSPORT_EASYCONN, false, false, "", 30,
                    1280, 640,
                    1280, 640,
                    0, 640,
                    1.000f,
                    true,
                    "KOVE", "Kove", "Kove-450RR-EasyConn",
                    "450RR 亿联仪表已连接！若仪表未自动切屏，请长按左侧手把「上键」或进入仪表「手机互联」页面。"
            ),
            new BikePresetSpec(
                    MODEL_GENERIC_EASYCONN,
                    "通用亿连 / CarbitLink 仪表（PXC 自适应）",
                    "支持春风 / 极核 / 无极 / 钱江 / 赛科龙等所有亿连 PXC 仪表 · 按仪表协商分辨率自适应",
                    TRANSPORT_EASYCONN, false, false, "", 30,
                    1280, 640,
                    1280, 640,
                    0, 640,
                    1.000f,
                    true,
                    "MOTOU", "MoTou", "MoTou-EasyConn-PXC",
                    "亿连仪表已连接！若未自动进入全屏投屏，请在仪表端手动进入「手机互联 / 投屏」页面。"
            ),
            new BikePresetSpec(
                    MODEL_KOVE_450_RALLY,
                    "凯越 450 Rally（实验）",
                    "ThinkerRide H.264 1280×640 · 需 BLE ByteCat 配对并在仪表长按向上键",
                    TRANSPORT_THINKERRIDE, true, true, "", 30,
                    1280, 640,
                    1280, 640,
                    0, 640,
                    1.000f,
                    true,
                    "KOVE", "Kove", "Kove-450Rally",
                    "450 Rally 已连接！请长按左侧手把「上键」确认并进入全屏投屏模式。"
            ),
            new BikePresetSpec(
                    MODEL_KOVE_800X,
                    "凯越 800X（实验）",
                    "ThinkerRide 竖屏 H.264 600×1024 · 需 BLE 通知配对发起投屏",
                    TRANSPORT_THINKERRIDE, true, false, "", 30,
                    600, 1024,
                    600, 1024,
                    0, 1024,
                    1.000f,
                    true,
                    "KOVE", "Kove", "Kove-800X",
                    "800X 仪表已连接！若仍在常规骑行界面，请长按左侧手把「上键」或切至仪表投屏页。"
            ),
            new BikePresetSpec(
                    MODEL_KOVE_625X,
                    "凯越 625X（实验）",
                    "Yunmo JPEG TCP 8200 @ 最高 20 FPS · ACK 自适应流控 · 默认网关 192.168.4.1",
                    TRANSPORT_YUNMO, false, false, "192.168.4.1", 20,
                    640, 480,
                    640, 480,
                    0, 480,
                    1.000f,
                    true,
                    "KOVE", "Kove", "Kove-625X",
                    "625X 仪表已连接！若未显示画面，请在仪表菜单手动进入「导航投屏」界面。"
            ),
            new BikePresetSpec(
                    MODEL_KOVE_ERYA,
                    "凯越官方仪表（Erya Wi-Fi）",
                    "525X / 500X / 450R / 321RR 等凯越官方尔雅仪表 · Erya TCP 11111/11113 JPEG 420",
                    TRANSPORT_ERYA, false, false, "", 15,
                    640, 480,
                    640, 480,
                    0, 480,
                    1.000f,
                    true,
                    "KOVE", "Kove", "Kove-Erya",
                    "尔雅仪表已连接！请在仪表端手动进入「导航投屏」界面查看画面。"
            )
    };

    public static CustomDisplayProfile loadCustomProfile(Context ctx) {
        if (ctx == null) return CustomDisplayProfile.kove450RRDefault();
        SharedPreferences p = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE);
        return new CustomDisplayProfile(
                p.getString(KEY_CUSTOM_BIKE_NAME, "凯越 450RR"),
                p.getInt(KEY_CUSTOM_STREAM_W, 1280),
                p.getInt(KEY_CUSTOM_STREAM_H, 640),
                p.getInt(KEY_CUSTOM_CANVAS_W, 1280),
                p.getInt(KEY_CUSTOM_CANVAS_H, 560),
                p.getInt(KEY_CUSTOM_VP_TOP, 78),
                p.getInt(KEY_CUSTOM_VP_H, 484),
                p.getInt(KEY_CUSTOM_PHYSICAL_MM, 100),
                p.getBoolean(KEY_CUSTOM_SQUARE_CORNERS, true)
        ).sanitized();
    }

    public static void saveCustomProfile(Context ctx, CustomDisplayProfile profile) {
        if (ctx == null || profile == null) return;
        CustomDisplayProfile p = profile.sanitized();
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CUSTOM_BIKE_NAME, p.bikeName)
                .putInt(KEY_CUSTOM_STREAM_W, p.streamWidth)
                .putInt(KEY_CUSTOM_STREAM_H, p.streamHeight)
                .putInt(KEY_CUSTOM_CANVAS_W, p.canvasWidth)
                .putInt(KEY_CUSTOM_CANVAS_H, p.canvasHeight)
                .putInt(KEY_CUSTOM_VP_TOP, p.viewportTop)
                .putInt(KEY_CUSTOM_VP_H, p.viewportHeight)
                .putInt(KEY_CUSTOM_PHYSICAL_MM, p.widthPhysicalMM)
                .putBoolean(KEY_CUSTOM_SQUARE_CORNERS, p.disableSafeAreaSquareCorners)
                .apply();
    }

    public static BikePresetSpec[] getAllPresets() {
        return PRESETS.clone();
    }

    public static BikePresetSpec[] getAllPresets(Context ctx) {
        return new BikePresetSpec[]{
                findBuiltInPreset(MODEL_KOVE_450RR),
                findBuiltInPreset(MODEL_KOVE_450RR_EASYCONN),
                findBuiltInPreset(MODEL_GENERIC_EASYCONN),
                findBuiltInPreset(MODEL_KOVE_450_RALLY),
                findBuiltInPreset(MODEL_KOVE_800X),
                findBuiltInPreset(MODEL_KOVE_625X),
                findBuiltInPreset(MODEL_KOVE_ERYA),
                loadCustomProfile(ctx).toBikePresetSpec()
        };
    }

    private static BikePresetSpec findBuiltInPreset(int id) {
        for (BikePresetSpec spec : PRESETS) {
            if (spec.id == id) return spec;
        }
        return PRESETS[0];
    }

    /**
     * Merges a built-in protocol preset with a user custom resolution profile:
     * keeps 100% of the chosen protocol's transport, BLE handshake, IP/ports, OEM identity and
     * projection guide while overriding stream/canvas/viewport/corner dimensions.
     */
    public static BikePresetSpec mergeCustomResolution(BikePresetSpec protocolSpec, CustomDisplayProfile custom) {
        BikePresetSpec base = (protocolSpec != null) ? protocolSpec : PRESETS[0];
        if (custom == null) return base;
        CustomDisplayProfile p = custom.sanitized();
        return new BikePresetSpec(
                base.id,
                base.title,
                base.description,
                base.transport,
                base.usesThinkerBleHandshake,
                base.byteCatBLE,
                base.defaultTargetIp,
                base.targetFps,
                p.streamWidth,
                p.streamHeight,
                p.canvasWidth,
                p.canvasHeight,
                p.viewportTop,
                p.viewportHeight,
                base.overscanX,
                p.disableSafeAreaSquareCorners,
                base.oemLabel,
                base.manufacturer,
                base.modelName,
                base.projectionEntryGuide
        );
    }

    public static BikePresetSpec getPresetSpec(int modelId) {
        return findBuiltInPreset(modelId);
    }

    public static BikePresetSpec getPresetSpec(Context ctx, int modelId) {
        if (modelId == MODEL_CUSTOM) {
            BikePresetSpec base = findBuiltInPreset(getLastBuiltInBikeModelPreset(ctx));
            return mergeCustomResolution(base, loadCustomProfile(ctx));
        }
        return findBuiltInPreset(modelId);
    }

    public static BikePresetSpec getActivePresetSpec(Context ctx) {
        BikePresetSpec base = findBuiltInPreset(getBikeModelPreset(ctx));
        if (ctx != null && isCustomResolutionEnabled(ctx)) {
            return mergeCustomResolution(base, loadCustomProfile(ctx));
        }
        return base;
    }

    public static int getBikeModelPreset(Context ctx) {
        if (ctx == null) return MODEL_KOVE_450RR;
        SharedPreferences sp = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE);
        int val = sp.getInt(KEY_BIKE_MODEL, MODEL_KOVE_450RR);
        if (val == MODEL_CUSTOM) {
            // Migrate legacy MODEL_CUSTOM seamlessly to the last chosen built-in protocol.
            return getLastBuiltInBikeModelPreset(ctx);
        }
        for (BikePresetSpec spec : PRESETS) {
            if (spec.id == val) return val;
        }
        return MODEL_KOVE_450RR;
    }

    public static BikePresetSpec[] getBuiltInProtocolPresets() {
        return PRESETS.clone();
    }

    public static boolean isCustomResolutionEnabled(Context ctx) {
        if (ctx == null) return false;
        SharedPreferences sp = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE);
        if (sp.contains(KEY_CUSTOM_RESOLUTION_ENABLED)) {
            return sp.getBoolean(KEY_CUSTOM_RESOLUTION_ENABLED, false);
        }
        // Seamless upgrade for users who previously saved MODEL_CUSTOM.
        return sp.getInt(KEY_BIKE_MODEL, MODEL_KOVE_450RR) == MODEL_CUSTOM;
    }

    public static void setCustomResolutionEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        SharedPreferences sp = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit().putBoolean(KEY_CUSTOM_RESOLUTION_ENABLED, enabled);
        if (sp.getInt(KEY_BIKE_MODEL, MODEL_KOVE_450RR) == MODEL_CUSTOM) {
            ed.putInt(KEY_BIKE_MODEL, getLastBuiltInBikeModelPreset(ctx));
        }
        ed.apply();
    }

    public static boolean isCustomResolutionMode(Context ctx) {
        return isCustomResolutionEnabled(ctx);
    }

    public static int getLastBuiltInBikeModelPreset(Context ctx) {
        if (ctx == null) return MODEL_KOVE_450RR;
        int val = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_PROTOCOL_MODEL, MODEL_KOVE_450RR);
        for (BikePresetSpec spec : PRESETS) {
            if (spec.id == val) return val;
        }
        return MODEL_KOVE_450RR;
    }

    public static void setBikeModelPreset(Context ctx, int modelId) {
        if (ctx == null) return;
        if (modelId == MODEL_CUSTOM) {
            // Preserve the user's selected protocol and simply enable custom resolution override.
            setCustomResolutionEnabled(ctx, true);
            return;
        }
        int safeId = MODEL_KOVE_450RR;
        for (BikePresetSpec spec : PRESETS) {
            if (spec.id == modelId) {
                safeId = modelId;
                break;
            }
        }
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BIKE_MODEL, safeId)
                .putInt(KEY_LAST_PROTOCOL_MODEL, safeId)
                .apply();
    }

    public static String getKoveTargetIp(Context ctx) {
        if (ctx == null) return "";
        return ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .getString(KEY_KOVE_TARGET_IP, "");
    }

    public static void setKoveTargetIp(Context ctx, String ip) {
        if (ctx == null) return;
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_KOVE_TARGET_IP, ip == null ? "" : ip.trim())
                .apply();
    }

    public static int getEryaVideoPort(Context ctx) {
        if (ctx == null) return 11111;
        return ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .getInt(KEY_ERYA_VIDEO_PORT, 11111);
    }

    public static int getEryaControlPort(Context ctx) {
        if (ctx == null) return 11113;
        return ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .getInt(KEY_ERYA_CONTROL_PORT, 11113);
    }

    public static void setEryaPorts(Context ctx, int videoPort, int controlPort) {
        if (ctx == null) return;
        int safeV = Math.max(1024, Math.min(65535, videoPort));
        int safeC = Math.max(1024, Math.min(65535, controlPort));
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_ERYA_VIDEO_PORT, safeV)
                .putInt(KEY_ERYA_CONTROL_PORT, safeC)
                .apply();
    }

    public static int getProjectionSourceMode(Context ctx) {
        if (ctx == null) return SOURCE_MODE_CARPLAY;
        int val = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .getInt(KEY_SOURCE_MODE, SOURCE_MODE_CARPLAY);
        if (val == SOURCE_MODE_CARLIFE || val == SOURCE_MODE_MIRROR) {
            return val;
        }
        return SOURCE_MODE_CARPLAY;
    }

    public static void setProjectionSourceMode(Context ctx, int mode) {
        if (ctx == null) return;
        int safe = (mode == SOURCE_MODE_CARLIFE || mode == SOURCE_MODE_MIRROR)
                ? mode
                : SOURCE_MODE_CARPLAY;
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_SOURCE_MODE, safe)
                .apply();
    }

    public static int[] getEffectiveCarLifeCanvasSize(Context ctx) {
        if (ctx == null) return new int[]{1280, 560};
        if (isCustomResolutionEnabled(ctx)) {
            CustomDisplayProfile p = loadCustomProfile(ctx);
            return new int[]{p.canvasWidth, p.canvasHeight};
        }
        int modelId = getBikeModelPreset(ctx);
        if (modelId != MODEL_KOVE_450RR) {
            BikePresetSpec spec = getPresetSpec(ctx, modelId);
            return new int[]{spec.baseWidth, spec.baseHeight};
        }
        int iconMode = getIconSizeMode(ctx);
        switch (iconMode) {
            case ICON_MODE_XL:
                return new int[]{1024, 448};
            case ICON_MODE_STANDARD:
                return new int[]{1536, 672};
            case ICON_MODE_LARGE:
            default:
                return new int[]{1280, 560};
        }
    }

    public static int getIconSizeMode(Context ctx) {
        return ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE).getInt(KEY_ICON_MODE, ICON_MODE_LARGE);
    }

    public static void setIconSizeMode(Context ctx, int mode) {
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE).edit().putInt(KEY_ICON_MODE, mode).apply();
    }

    /** True when CarPlay audio & Siri stay on iPhone's Bluetooth headset instead of playing on Android phone. */
    public static boolean isHeadsetAudioDefault(Context ctx) {
        SharedPreferences localPrefs = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE);
        SharedPreferences prefs = ctx.getSharedPreferences(DIPLAY_PREFS, Context.MODE_PRIVATE);
        if (!localPrefs.getBoolean(KEY_AUDIO_HEADSET_SEEDED, false)) {
            return true;
        }
        return prefs.getBoolean(KEY_CAR_BLUETOOTH_AUDIO, true);
    }

    public static void setHeadsetAudioDefault(Context ctx, boolean enabled, boolean restartIfRunning) {
        if (ctx == null) return;
        ctx.getSharedPreferences(DIPLAY_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_CAR_BLUETOOTH_AUDIO, enabled)
                .commit();
        ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUDIO_HEADSET_SEEDED, true)
                .apply();
        if (restartIfRunning) {
            try {
                SiQiRelayBridge.restartIfRunning(ctx);
            } catch (Exception e) {
                Log.w(TAG, "Audio routing restart notice: " + e.getMessage());
            }
        }
    }

    public static boolean applyOptimizedConfig() {
        return false;
    }

    public static synchronized boolean applyOptimizedConfig(Context ctx, boolean forceRestartCarPlay) {
        return applyOptimizedConfig(ctx, forceRestartCarPlay, forceRestartCarPlay);
    }

    public static synchronized boolean applyOptimizedConfig(
            Context ctx,
            boolean forceApplyPresets,
            boolean forceRestartCarPlay
    ) {
        if (ctx == null) return false;

        SharedPreferences localPrefs = ctx.getSharedPreferences(LOCAL_PREF, Context.MODE_PRIVATE);
        SharedPreferences prefs = ctx.getSharedPreferences(DIPLAY_PREFS, Context.MODE_PRIVATE);
        boolean firstV5Seed = !localPrefs.getBoolean(KEY_DEFAULTS_SEEDED, false);

        // Always keep virtual-screen offscreen streaming enabled
        if (!SiQiRelayBridge.isVirtualScreenEnabled(ctx)) {
            SiQiRelayBridge.setVirtualScreenEnabled(ctx, true);
        }

        BikePresetSpec preset = getActivePresetSpec(ctx);
        boolean customResEnabled = isCustomResolutionEnabled(ctx);
        int iconMode = getIconSizeMode(ctx);

        int scaleTenths;
        int scalePercent;
        int physicalMm;
        if (customResEnabled) {
            CustomDisplayProfile custom = loadCustomProfile(ctx);
            scaleTenths = 10;
            scalePercent = 100;
            physicalMm = custom.widthPhysicalMM;
        } else if (preset.id != MODEL_KOVE_450RR) {
            scaleTenths = 10;
            scalePercent = 100;
            physicalMm = (preset.baseWidth < 800) ? 120 : 140;
        } else {
            switch (iconMode) {
                case ICON_MODE_XL:
                    scaleTenths = 4;
                    scalePercent = 40;
                    physicalMm = 100;
                    break;
                case ICON_MODE_STANDARD:
                    scaleTenths = 6;
                    scalePercent = 60;
                    physicalMm = 200;
                    break;
                case ICON_MODE_LARGE:
                default:
                    scaleTenths = 5;
                    scalePercent = 50;
                    physicalMm = 100;
                    break;
            }
        }

        String presetSafeKey = "safe_area_" + preset.baseWidth + "x" + preset.baseHeight;
        String presetSafeVal = "0,0," + preset.baseWidth + "," + preset.baseHeight;

        SharedPreferences.Editor editor = prefs.edit();
        boolean shouldWriteDisplayPresets = forceApplyPresets || firstV5Seed;
        if (shouldWriteDisplayPresets) {
            SiQiRelayBridge.setVirtualDisplayProfile(ctx, preset.baseWidth, preset.baseHeight, 0, preset.baseHeight);

            editor.putInt("display_scale_tenths", scaleTenths);
            editor.putInt("display_scale_percent", scalePercent);
            editor.putInt("display_width_physical_mm", physicalMm);
            editor.putInt("display_fps", Math.max(15, preset.targetFps));
            editor.putBoolean("hevc_enabled", false);
            editor.putBoolean("hevc_software_decoder_enabled", false);
            editor.putBoolean("direct_video_output", true);
            editor.putBoolean("main_display_disable_safe_area", preset.disableSafeAreaSquareCorners);
            editor.putInt("black_corner_radius_dp", 0);
            editor.putBoolean("safe_area_draw_outside", true);
            editor.putString(presetSafeKey, presetSafeVal);

            editor.putBoolean("wireless_enabled", true);
            editor.putString("wireless_hotspot_mode", "WIFI_P2P");
            editor.putString("mfi_target", "LOCAL");
            editor.putBoolean("launcher_map_sharing", true);
            editor.putBoolean("cluster_map_enabled", true);

            editor.putString("oem_label", preset.oemLabel);
            editor.putString("manufacturer", preset.manufacturer);
            editor.putString("model", preset.modelName);
        }

        // Seed once on upgrade so iPhone audio + Siri route to iPhone Bluetooth headset rather than phone speakers
        boolean seedHeadsetAudio = !localPrefs.getBoolean(KEY_AUDIO_HEADSET_SEEDED, false);
        if (seedHeadsetAudio) {
            editor.putBoolean(KEY_CAR_BLUETOOTH_AUDIO, true);
        }

        String curCarBrandBadge = prefs.getString("car_brand_badge", "");
        if (curCarBrandBadge == null || curCarBrandBadge.trim().isEmpty() || "byd_orig".equals(curCarBrandBadge)) {
            editor.putString("car_brand_badge", "default");
        }
        if (prefs.contains("car_brand")) {
            editor.remove("car_brand");
        }

        boolean saved = editor.commit();
        if (saved && (shouldWriteDisplayPresets || seedHeadsetAudio)) {
            SharedPreferences.Editor localEd = localPrefs.edit();
            if (shouldWriteDisplayPresets) {
                localEd.putBoolean(KEY_DEFAULTS_SEEDED, true);
            }
            if (seedHeadsetAudio) {
                localEd.putBoolean(KEY_AUDIO_HEADSET_SEEDED, true);
            }
            localEd.apply();
        }
        Log.i(TAG, "Applied display preset (saved=" + saved
                + ", model=" + preset.title + " [" + preset.baseWidth + "x" + preset.baseHeight + "]"
                + ", viewport=top:" + preset.viewportTop + ",h:" + preset.viewportHeight
                + ", overscanX=" + preset.overscanX
                + ", squareCorners=" + preset.disableSafeAreaSquareCorners
                + ", scale=" + scalePercent + "%, mm=" + physicalMm + ")");

        com.carplay.siqirelay.BridgeService svc = com.carplay.siqirelay.BridgeService.getInstance();
        if (svc != null) {
            svc.notifyBorderPresetUpdated();
        }

        if (forceRestartCarPlay) {
            try {
                SiQiRelayBridge.restartIfRunning(ctx);
            } catch (Exception e) {
                Log.w(TAG, "Clean CarPlay restart notice: " + e.getMessage());
            }
        }
        return saved;
    }
}
