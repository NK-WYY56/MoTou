import Darwin
import Foundation

/// 用户手动调节并可保存/导出的思骑仪表自定义分辨率配置（用于解决其他车型仪表黑屏或拉伸问题）。
struct SiqiCustomDisplayProfile: Codable, Equatable, Sendable {
    static let storageKey = "motouCustomDisplayProfileV1"

    var bikeName: String
    /// 输出给思骑仪表的 H.264 编码与 69B 协议头宽高（解决黑屏的关键参数）。
    var streamWidth: Int
    var streamHeight: Int
    /// 请求 iPhone CarPlay 渲染的画布宽高（解决图标拉伸与比例失真的关键参数）。
    var carPlayWidth: Int
    var carPlayHeight: Int
    /// CarPlay 画面在推流帧内的顶部偏移与有效高度（避让上下仪表栏）。
    var viewportTop: Int
    var viewportHeight: Int
    /// 声明给 CarPlay 的物理宽度（mm），越小图标越大。
    var widthPhysicalMM: Int
    /// 是否启用直角无圆角黑边（cornerMasks = true 且不下发 safeArea）。
    var disableSafeAreaSquareCorners: Bool

    static let kove450RRDefault = SiqiCustomDisplayProfile(
        bikeName: "凯越 450RR",
        streamWidth: 1280,
        streamHeight: 640,
        carPlayWidth: 1280,
        carPlayHeight: 560,
        viewportTop: 78,
        viewportHeight: 484,
        widthPhysicalMM: 100,
        disableSafeAreaSquareCorners: true
    )

    static let commonTemplates: [(label: String, profile: SiqiCustomDisplayProfile)] = [
        ("800×480（5寸常见）", SiqiCustomDisplayProfile(
            bikeName: "思骑 5寸 800×480",
            streamWidth: 800, streamHeight: 480,
            carPlayWidth: 800, carPlayHeight: 480,
            viewportTop: 0, viewportHeight: 480,
            widthPhysicalMM: 120, disableSafeAreaSquareCorners: true
        )),
        ("1024×600（6.2寸）", SiqiCustomDisplayProfile(
            bikeName: "思骑 6.2寸 1024×600",
            streamWidth: 1024, streamHeight: 600,
            carPlayWidth: 1024, carPlayHeight: 600,
            viewportTop: 0, viewportHeight: 600,
            widthPhysicalMM: 140, disableSafeAreaSquareCorners: true
        )),
        ("1280×640（450RR）", .kove450RRDefault),
        ("1280×480（宽屏）", SiqiCustomDisplayProfile(
            bikeName: "思骑 宽屏 1280×480",
            streamWidth: 1280, streamHeight: 480,
            carPlayWidth: 1280, carPlayHeight: 480,
            viewportTop: 0, viewportHeight: 480,
            widthPhysicalMM: 140, disableSafeAreaSquareCorners: true
        )),
        ("1280×720（720P）", SiqiCustomDisplayProfile(
            bikeName: "思骑 720P 1280×720",
            streamWidth: 1280, streamHeight: 720,
            carPlayWidth: 1280, carPlayHeight: 720,
            viewportTop: 0, viewportHeight: 720,
            widthPhysicalMM: 160, disableSafeAreaSquareCorners: true
        ))
    ]

    func sanitized() -> SiqiCustomDisplayProfile {
        func evenClamped(_ v: Int, min lo: Int, max hi: Int) -> Int {
            let c = max(lo, min(hi, v))
            let even = (c / 2) * 2
            return max(lo, even)
        }
        let sW = evenClamped(streamWidth, min: 320, max: 1920)
        let sH = evenClamped(streamHeight, min: 240, max: 1200)
        let cW = evenClamped(carPlayWidth, min: 320, max: 2560)
        let cH = evenClamped(carPlayHeight, min: 240, max: 1440)
        let vTop = max(0, min(viewportTop, sH - 64))
        let vH = max(64, min(viewportHeight, sH - vTop))
        let mm = max(80, min(300, widthPhysicalMM))
        let cleanName = bikeName.trimmingCharacters(in: .whitespacesAndNewlines)
        return SiqiCustomDisplayProfile(
            bikeName: cleanName.isEmpty ? "自定义思骑仪表" : cleanName,
            streamWidth: sW,
            streamHeight: sH,
            carPlayWidth: cW,
            carPlayHeight: cH,
            viewportTop: vTop,
            viewportHeight: vH,
            widthPhysicalMM: mm,
            disableSafeAreaSquareCorners: disableSafeAreaSquareCorners
        )
    }

    static func loadSaved() -> SiqiCustomDisplayProfile {
        guard let data = UserDefaults.standard.data(forKey: storageKey),
              let decoded = try? JSONDecoder().decode(SiqiCustomDisplayProfile.self, from: data) else {
            return .kove450RRDefault
        }
        return decoded.sanitized()
    }

    func save() {
        let clean = sanitized()
        if let data = try? JSONEncoder().encode(clean) {
            UserDefaults.standard.set(data, forKey: Self.storageKey)
        }
    }

    func exportReport(videoMode: SiqiVideoMode, protocolTitle: String? = nil) -> String {
        let p = sanitized()
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let jsonString = (try? encoder.encode(p)).flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
        let protoLine = protocolTitle.map { "连接协议：\($0)\n" } ?? ""
        return """
        【摩投 · 仪表实测自定义分辨率配置】
        \(protoLine)车型备注：\(p.bikeName)
        仪表推流分辨率（H.264 / JPEG）：\(p.streamWidth) × \(p.streamHeight) @ 30 FPS
        CarPlay 虚拟画布：\(p.carPlayWidth) × \(p.carPlayHeight)
        有效视口范围：顶部偏移 \(p.viewportTop) px，高度 \(p.viewportHeight) px（底部留黑 \(max(0, p.streamHeight - p.viewportTop - p.viewportHeight)) px）
        图标物理宽度：\(p.widthPhysicalMM) mm
        直角无圆角黑边：\(p.disableSafeAreaSquareCorners ? "开启" : "关闭")
        推流模式：\(videoMode.title)

        JSON 配置（可直接发给作者收录预设）：
        \(jsonString)
        """
    }
}

/// 最终生效的思骑仪表显示参数快照（统一内置车型与手动自定义调节）。
struct SiqiResolvedDisplayPlan: Equatable, Sendable {
    let streamWidth: Int
    let streamHeight: Int
    let carPlayWidth: Int
    let carPlayHeight: Int
    let viewportTop: Int
    let viewportHeight: Int
    let widthPhysicalMM: Int
    let disableSafeAreaSquareCorners: Bool
    let safeAreaTop: Int
    let safeAreaBottom: Int
    let drawOutside: Bool
}

/// 手机屏幕镜像自定义旋转方向（在自动适配 ReplayKit 方向基础上叠加顺时针旋转，可实时切换）。
enum SiqiMirrorRotation: Int, CaseIterable, Sendable {
    case auto = 0     // 自动（已修复 ReplayKit 横屏左右反转问题）
    case cw90 = 1     // 顺时针 90°
    case flip180 = 2  // 上下翻转 180°
    case ccw90 = 3    // 逆时针 90°（顺时针 270°）

    var title: String {
        switch self {
        case .auto: return "自动"
        case .cw90: return "顺90°"
        case .flip180: return "翻转180°"
        case .ccw90: return "逆90°"
        }
    }

    var degreesClockwise: Int {
        rawValue * 90
    }

    /// 将 ReplayKit `RPVideoSampleOrientationKey` 原始值（1..8）与用户自定义额外旋转组合，
    /// 输出供 `CIImage.oriented(forExifOrientation:)` 使用的标准 EXIF 方向值（1/6/3/8）。
    ///
    /// 注意：ReplayKit 横屏时 `.left`(8) 对应画面顶部在竖屏缓冲左侧，需顺时针 90°（EXIF `.right`=6）；
    /// `.right`(6) 对应画面顶部在竖屏缓冲右侧，需逆时针 90°（EXIF `.left`=8）。
    func resolvedExifOrientation(fromReplayKitRaw raw: UInt8) -> UInt8 {
        let baseQuarterTurnsCW: Int
        switch raw {
        case 8, 5: // RPVideoSampleOrientation .left / .leftMirrored -> 顺时针 90°
            baseQuarterTurnsCW = 1
        case 3, 4: // .down / .downMirrored -> 180°
            baseQuarterTurnsCW = 2
        case 6, 7: // RPVideoSampleOrientation .right / .rightMirrored -> 逆时针 90° (顺时针 270°)
            baseQuarterTurnsCW = 3
        default:   // 1 (.up) / 2 (.upMirrored) -> 0°
            baseQuarterTurnsCW = 0
        }
        let total = ((baseQuarterTurnsCW + rawValue) % 4 + 4) % 4
        switch total {
        case 1: return 6 // CGImagePropertyOrientation.right (90° CW)
        case 2: return 3 // CGImagePropertyOrientation.down  (180°)
        case 3: return 8 // CGImagePropertyOrientation.left  (270° CW / 90° CCW)
        default: return 1 // CGImagePropertyOrientation.up    (0°)
        }
    }
}

/// 仪表视频与控制传输协议分类。
enum SiqiClusterTransport: Int, Sendable {
    case thinkerRide = 0 // 思骑无线协议 (17818 / 15457 / 15456 H.264)
    case yunmo = 1       // Yunmo TCP 8200 JPEG (凯越 625X)
    case erya = 2        // Erya TCP 11111 / 11113 JPEG 420 (凯越官方仪表)
    case easyConn = 3    // EasyConn / PXC TCP 10920/10921/10922 H.264 (凯越 450RR 亿联仪表)
}

/// 思骑 / 凯越全系车型仪表预设（同步 CarWithin 最新支持列表，并区分 450RR 思骑/亿联双仪表）。
enum SiqiBikePreset: Int, CaseIterable, Sendable {
    case kove450RR = 0
    case kove450RREasyConn = 6
    case kove450RRMandao2 = 8
    case easyConnUniversal = 7
    case kove450Rally = 2
    case kove800X = 3
    case kove625X = 4
    case koveErya = 5
    case custom = 1

    /// 所有内置车型连接协议（可独立与「自定义分辨率」叠加使用，不互相覆盖）。
    static var builtInProtocolPresets: [SiqiBikePreset] {
        allCases.filter { $0 != .custom }
    }

    var isCustomResolutionMode: Bool {
        self == .custom
    }

    /// 连接成功后引导用户手动进入仪表投屏模式的提示语（如 450RR 长按左侧手把上键）。
    var clusterProjectionGuideText: String {
        switch self {
        case .kove450RR:
            return "450RR 仪表已连接！若仪表仍在常规骑行界面，请长按左侧手把「上键」手动进入投屏模式。"
        case .kove450RREasyConn:
            return "450RR 亿联仪表已连接！若仪表未自动切屏，请长按左侧手把「上键」或进入仪表「手机互联」页面。"
        case .kove450RRMandao2:
            return "450RR 曼岛二代已连接！若仪表未自动切屏，请在仪表端进入「导航投屏」或长按左侧手把上键。"
        case .easyConnUniversal:
            return "亿连仪表已连接！若未自动进入全屏投屏，请在仪表端手动进入「手机互联 / 投屏」页面。"
        case .kove450Rally:
            return "450 Rally 已连接！请长按左侧手把「上键」确认并进入全屏投屏模式。"
        case .kove800X:
            return "800X 仪表已连接！若仍在常规骑行界面，请长按左侧手把「上键」或切至仪表投屏页。"
        case .kove625X:
            return "625X 仪表已连接！若未显示画面，请在仪表菜单手动进入「导航投屏」界面。"
        case .koveErya:
            return "凯越 App 投屏通道已连接！请在仪表端手动进入「导航投屏」界面查看画面。"
        case .custom:
            return "自定义思骑仪表已连接！若仪表仍在常规骑行界面，请通过手把按键（如长按左侧上键）手动切入投屏模式。"
        }
    }

    var title: String {
        switch self {
        case .kove450RR: return "凯越 450RR（思骑仪表）"
        case .kove450RREasyConn: return "凯越 450RR（亿联仪表）"
        case .kove450RRMandao2: return "凯越 450RR 曼岛二代（尔雅 H.264）"
        case .easyConnUniversal: return "通用亿连 / CarbitLink 仪表（PXC 自适应）"
        case .kove450Rally: return "凯越 450 Rally（思骑）"
        case .kove800X: return "凯越 800X（思骑竖屏）"
        case .kove625X: return "凯越 625X（Yunmo Wi-Fi）"
        case .koveErya: return "凯越 App 投屏（实验）"
        case .custom: return "自定义分辨率（其他车型/黑屏调试）"
        }
    }

    var shortTitle: String {
        switch self {
        case .kove450RR: return "450RR 思骑"
        case .kove450RREasyConn: return "450RR 亿联"
        case .kove450RRMandao2: return "450RR 曼岛二代"
        case .easyConnUniversal: return "通用亿连"
        case .kove450Rally: return "450 Rally"
        case .kove800X: return "凯越 800X"
        case .kove625X: return "凯越 625X"
        case .koveErya: return "凯越 App 投屏"
        case .custom: return "自定义分辨率"
        }
    }

    var description: String {
        switch self {
        case .kove450RR:
            return "思骑 H.264 + 蓝牙防断连唤醒 · 直角无圆角黑边 · 四边等距留白 · 1:1 图标比例矫正"
        case .kove450RREasyConn:
            return "亿联 / EasyConn (PXC) H.264 + 蓝牙免 App 唤醒仪表 Wi-Fi · 自动发现 _EasyConn._tcp 或网关 10930"
        case .kove450RRMandao2:
            return "2026 款 450RR 曼岛二代 · 蓝牙 0xAAA0 引导 + iPhone 个人热点 + TCP H.264 (640×352 @ 30fps)"
        case .easyConnUniversal:
            return "支持春风 / 极核 / 无极 / 钱江 / 赛科龙等所有亿连 PXC 仪表 · 蓝牙唤醒 + 协商分辨率自适应"
        case .kove450Rally:
            return "1280×640 思骑 H.264 + 蓝牙分包握手（连后请在仪表长按上键确认）"
        case .kove800X:
            return "全系 7 寸竖屏思骑 H.264 (600×1024) + 蓝牙握手 · 原生竖屏无裁剪；若为亿连竖屏请选「通用亿连」"
        case .kove625X:
            return "640×480 Yunmo TCP 8200 JPEG @ 最高 20 FPS · ACK 自适应流控 · 默认网关 192.168.4.1"
        case .koveErya:
            return "凯越全系尔雅仪表（525X / 500X / 450R / 321RR 等）· 扫码支持 Dash-AP / BLE+个人热点 · 自动识别 H.264 & JPEG 420/422 及老款 UDP"
        case .custom:
            return "手动调节仪表推流宽高、CarPlay 画布与视口偏移，适配其他思骑仪表并支持导出"
        }
    }

    var transport: SiqiClusterTransport {
        switch self {
        case .kove450RREasyConn, .easyConnUniversal: return .easyConn
        case .kove625X: return .yunmo
        case .kove450RRMandao2, .koveErya: return .erya
        case .kove450RR, .kove450Rally, .kove800X, .custom: return .thinkerRide
        }
    }

    var usesThinkerBLE: Bool {
        transport == .thinkerRide
    }

    var byteCatBLE: Bool {
        self == .kove450Rally
    }

    var defaultTargetIP: String {
        switch self {
        case .kove450RREasyConn, .easyConnUniversal, .kove450RRMandao2, .koveErya:
            return ""
        default:
            return "192.168.4.1"
        }
    }

    var targetFPS: Int {
        switch self {
        case .kove625X: return 20
        case .kove450RR, .kove450RREasyConn, .kove450RRMandao2, .easyConnUniversal, .kove450Rally, .kove800X, .koveErya, .custom: return 30
        }
    }

    /// CarPlay 基准虚拟画布（450RR 思骑 16:7 保持 2560×1120 实测标定）。
    var baseWidth: Int {
        switch self {
        case .kove800X: return 600
        case .kove625X: return 640
        case .koveErya: return 800
        case .kove450RRMandao2: return 1280
        case .kove450RR: return 2560
        case .kove450RREasyConn, .easyConnUniversal, .kove450Rally, .custom: return 1280
        }
    }

    var baseHeight: Int {
        switch self {
        case .kove800X: return 1024
        case .kove625X, .koveErya: return 480
        case .kove450RRMandao2: return 704
        case .kove450RR: return 1120
        case .kove450RREasyConn, .easyConnUniversal, .kove450Rally, .custom: return 640
        }
    }

    /// 推流到仪表画面中的有效显示视口（450RR 思骑 y = 78..562；其余凯越车型全屏铺满）。
    var viewportTop: Int { self == .kove450RR ? 78 : 0 }

    var viewportHeight: Int {
        self == .kove450RR ? 484 : streamHeight
    }

    var overscanX: Double { 1.0 }
    /// 为 true 时向 CarPlay 声明 cornerMasks = true 且不下发 safeArea，消除圆角黑边。
    var disableSafeAreaSquareCorners: Bool { true }

    var streamWidth: Int {
        switch self {
        case .kove800X: return 600
        case .kove625X, .koveErya, .kove450RRMandao2: return 640
        case .kove450RR, .kove450RREasyConn, .easyConnUniversal, .kove450Rally, .custom: return SiqiKoveProtocol.width
        }
    }

    var streamHeight: Int {
        switch self {
        case .kove800X: return 1024
        case .kove450RRMandao2: return 352
        case .kove625X, .koveErya: return 480
        case .kove450RR, .kove450RREasyConn, .easyConnUniversal, .kove450Rally, .custom: return SiqiKoveProtocol.height
        }
    }

    var oemLabel: String { self == .easyConnUniversal ? "MOTOU" : "KOVE" }
    var manufacturer: String { self == .easyConnUniversal ? "MoTou" : "Kove" }
    var modelName: String {
        switch self {
        case .kove450RR: return "Kove-450RR-CarPlay"
        case .kove450RREasyConn: return "Kove-450RR-EasyConn"
        case .kove450RRMandao2: return "Kove-450RR-Mandao2"
        case .easyConnUniversal: return "MoTou-EasyConn-PXC"
        case .kove450Rally: return "Kove-450Rally-CarPlay"
        case .kove800X: return "Kove-800X-CarPlay"
        case .kove625X: return "Kove-625X-CarPlay"
        case .koveErya: return "Kove-Erya-CarPlay"
        case .custom: return "Kove-Custom-CarPlay"
        }
    }

    /// 统一解析当前生效的推流分辨率、CarPlay 画布、视口偏移与安全区策略。
    /// 当 `customResolutionEnabled == true`（或历史兼容 `.custom`）时，仅覆盖分辨率/画布/视口参数，
    /// 调用方始终保留当前所选车型协议（`transport` / `usesThinkerBLE` / `byteCatBLE` / IP 端口等）。
    func resolvePlan(
        icon: SiqiIconSizePreset,
        videoMode: SiqiVideoMode,
        customProfile: SiqiCustomDisplayProfile,
        customResolutionEnabled: Bool = false
    ) -> SiqiResolvedDisplayPlan {
        if customResolutionEnabled || self == .custom {
            let p = customProfile.sanitized()
            switch videoMode {
            case .transcode:
                return SiqiResolvedDisplayPlan(
                    streamWidth: p.streamWidth,
                    streamHeight: p.streamHeight,
                    carPlayWidth: p.carPlayWidth,
                    carPlayHeight: p.carPlayHeight,
                    viewportTop: p.viewportTop,
                    viewportHeight: p.viewportHeight,
                    widthPhysicalMM: p.widthPhysicalMM,
                    disableSafeAreaSquareCorners: p.disableSafeAreaSquareCorners,
                    safeAreaTop: 0,
                    safeAreaBottom: 0,
                    drawOutside: true
                )
            case .passthrough:
                let bottom = max(0, p.streamHeight - p.viewportTop - p.viewportHeight)
                return SiqiResolvedDisplayPlan(
                    streamWidth: p.streamWidth,
                    streamHeight: p.streamHeight,
                    carPlayWidth: p.streamWidth,
                    carPlayHeight: p.streamHeight,
                    viewportTop: 0,
                    viewportHeight: p.streamHeight,
                    widthPhysicalMM: p.widthPhysicalMM,
                    disableSafeAreaSquareCorners: p.disableSafeAreaSquareCorners && p.viewportTop == 0 && bottom == 0,
                    safeAreaTop: p.viewportTop,
                    safeAreaBottom: bottom,
                    drawOutside: true
                )
            }
        }
        let canvas = carPlayCanvasSize(for: icon, videoMode: videoMode)
        let vp = viewportRect(for: videoMode)
        let sa = airPlaySafeArea(for: videoMode)
        return SiqiResolvedDisplayPlan(
            streamWidth: streamWidth,
            streamHeight: streamHeight,
            carPlayWidth: canvas.width,
            carPlayHeight: canvas.height,
            viewportTop: vp.top,
            viewportHeight: vp.height,
            widthPhysicalMM: icon.widthPhysicalMM,
            disableSafeAreaSquareCorners: sa.disableSafeAreaSquareCorners,
            safeAreaTop: sa.top,
            safeAreaBottom: sa.bottom,
            drawOutside: sa.drawOutside
        )
    }

    /// 按车型基准尺寸（450RR 思骑 2560×1120 与 Android 实测一致；亿联 1280×640；800X 竖屏 600×1024）计算 CarPlay 画布：
    func carPlayCanvasSize(for icon: SiqiIconSizePreset, videoMode: SiqiVideoMode) -> (width: Int, height: Int) {
        switch videoMode {
        case .transcode:
            switch self {
            case .kove450RR:
                return (Self.scaleEven(baseWidth, percent: icon.scalePercent),
                        Self.scaleEven(baseHeight, percent: icon.scalePercent))
            case .kove450RREasyConn, .easyConnUniversal, .kove450Rally:
                switch icon {
                case .xl: return (1024, 512)
                case .large: return (1280, 640)
                case .standard: return (1536, 768)
                }
            case .kove450RRMandao2:
                switch icon {
                case .xl: return (960, 528)
                case .large: return (1280, 704)
                case .standard: return (1600, 880)
                }
            case .kove800X:
                return (600, 1024)
            case .kove625X, .koveErya:
                switch icon {
                case .xl: return (640, 480)
                case .large: return (800, 600)
                case .standard: return (960, 720)
                }
            case .custom:
                return (1280, 640)
            }
        case .passthrough:
            return (streamWidth, streamHeight)
        }
    }

    /// 推流画面 1280×640 内的有效视频视口范围。
    func viewportRect(for videoMode: SiqiVideoMode) -> (top: Int, height: Int) {
        switch videoMode {
        case .transcode:
            return (viewportTop, viewportHeight)
        case .passthrough:
            return (0, streamHeight)
        }
    }

    /// 下发给 iOS CarPlay `/info` 的安全区 / 直角遮罩策略。
    func airPlaySafeArea(for videoMode: SiqiVideoMode) -> (disableSafeAreaSquareCorners: Bool, top: Int, bottom: Int, drawOutside: Bool) {
        switch videoMode {
        case .transcode:
            return (disableSafeAreaSquareCorners, 0, 0, true)
        case .passthrough:
            let bottom = max(0, streamHeight - viewportTop - viewportHeight)
            return (false, viewportTop, bottom, true)
        }
    }

    private static func scaleEven(_ pixels: Int, percent: Int) -> Int {
        let clamped = max(30, min(160, percent))
        let scaled = max(2, (pixels * clamped + 50) / 100)
        return scaled % 2 == 0 ? scaled : scaled + 1
    }
}

/// CarPlay 图标大小档位（与 Android 版实测方案完全同步：40%/100mm、50%/100mm、60%/200mm）。
enum SiqiIconSizePreset: Int, CaseIterable, Sendable {
    case xl = 0
    case large = 1
    case standard = 2

    var title: String {
        switch self {
        case .xl: return "超大图标"
        case .large: return "大图标(推荐)"
        case .standard: return "标准"
        }
    }

    var shortTitle: String {
        switch self {
        case .xl: return "超大图标"
        case .large: return "大图标"
        case .standard: return "标准"
        }
    }

    /// 相对车型基准画布（2560×1120）的缩放百分比。
    var scalePercent: Int {
        switch self {
        case .xl: return 40
        case .large: return 50
        case .standard: return 60
        }
    }

    var widthPhysicalMM: Int {
        switch self {
        case .xl: return 100
        case .large: return 100
        case .standard: return 200
        }
    }
}

/// 思骑 / 凯越 450RR 视频输出模式。
enum SiqiVideoMode: Int, CaseIterable, Sendable {
    case transcode = 0
    case passthrough = 1

    var title: String {
        switch self {
        case .transcode: return "兼容转码(1:1矫正)"
        case .passthrough: return "H.264直传(低发热)"
        }
    }

    var shortTitle: String {
        switch self {
        case .transcode: return "1:1 防拉伸转码"
        case .passthrough: return "H.264 直传"
        }
    }
}

/// 仪表连接与推流实时快照，供主界面卡片展示。
struct SiqiClusterSnapshot: Equatable, Sendable {
    let isRunning: Bool
    let controlConnected: Bool
    let videoActive: Bool
    let peerIP: String?
    let framesStreamed: Int64
    let bytesStreamed: Int64
    let summary: String

    static let idle = SiqiClusterSnapshot(
        isRunning: false,
        controlConnected: false,
        videoActive: false,
        peerIP: nil,
        framesStreamed: 0,
        bytesStreamed: 0,
        summary: "等待启动无线 CarPlay"
    )
}

/// 思骑（Thinkerride / Kove 450RR）投屏与控制报文构造器。
enum SiqiKoveProtocol {
    static let width = 1280
    static let height = 640
    static let controlPort: UInt16 = 17818
    static let heartbeatPort: UInt16 = 15457
    static let videoPort: UInt16 = 15456

    static func wrapFrame(_ payload: Data) -> Data {
        var frame = Data(capacity: payload.count + 7)
        frame.append(0xEE)
        frame.append(0xFD)
        appendUInt32BE(UInt32(payload.count), to: &frame)
        frame.append(payload)
        frame.append(0xFF)
        return frame
    }

    static func tucQueryPacket() -> Data {
        wrapFrame(Data("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}".utf8))
    }

    static func deviceTypePacket() -> Data {
        var packet = Data(count: 10)
        packet[0] = 1
        packet[1] = 23
        writeInt32BE(4, to: &packet, offset: 2)
        writeInt32BE(2, to: &packet, offset: 6) // 2 = Android
        return packet
    }

    static func linkInfoPacket(nickname: String = "CarPlay-Bridge") -> Data {
        var out = Data([0x01, 0x0C, 0x00, 0x00, 0x01, 0x00])
        var padded = Data(count: 256)
        let nameBytes = Array(nickname.utf8.prefix(256))
        if !nameBytes.isEmpty {
            padded.replaceSubrange(0..<nameBytes.count, with: nameBytes)
        }
        out.append(padded)
        return out
    }

    static func firmwareRequestPacket() -> Data {
        Data([0x01, 0x01, 0x00, 0x00, 0x00, 0x00])
    }

    static func keepalivePacket() -> Data {
        Data([0x02, 0x01, 0x00, 0x00, 0x00, 0x00])
    }

    static func naviStartPacket() -> Data {
        let json = "{\"msg_id\":27,\"func\":\"NAVI\",\"CMD\":\"inside_naviinfo\"," +
            "\"start\":\"30.0,120.0\",\"waynum\":0,\"end\":\"30.1,120.1\"," +
            "\"routeId\":1,\"strategy\":0,\"dst\":\"Apple CarPlay\"," +
            "\"naviType\":1,\"carType\":1,\"isRestricted\":0,\"carNumber\":\"\",\"carCC\":450,\"themeMode\":0}"
        return wrapFrame(Data(json.utf8))
    }

    static func naviInfoPacket(
        turnIcon: Int32 = 1,
        nextRoad: String = "Apple CarPlay",
        turnDist: Int32 = 1000,
        totalDist: Int32 = 10000
    ) -> Data {
        var packet = Data(count: 274)
        packet[0] = 3
        packet[1] = 1
        writeInt32BE(268, to: &packet, offset: 2)
        writeInt32BE(turnIcon, to: &packet, offset: 6)
        writeInt32BE(turnDist, to: &packet, offset: 10)
        writeInt32BE(totalDist, to: &packet, offset: 14)
        writeInt32BE(1800, to: &packet, offset: 18)
        let roadBytes = Array(nextRoad.utf8.prefix(252))
        if !roadBytes.isEmpty {
            packet.replaceSubrange(22..<(22 + roadBytes.count), with: roadBytes)
        }
        return packet
    }

    static func videoFormatHeader(width: Int = width, height: Int = height) -> Data {
        var header = Data(count: 69)
        let tag = Array("android".utf8)
        header.replaceSubrange(1..<(1 + tag.count), with: tag)
        header[65] = UInt8((width >> 8) & 0xFF)
        header[66] = UInt8(width & 0xFF)
        header[67] = UInt8((height >> 8) & 0xFF)
        header[68] = UInt8(height & 0xFF)
        return header
    }

    private static func appendUInt32BE(_ value: UInt32, to data: inout Data) {
        data.append(UInt8((value >> 24) & 0xFF))
        data.append(UInt8((value >> 16) & 0xFF))
        data.append(UInt8((value >> 8) & 0xFF))
        data.append(UInt8(value & 0xFF))
    }

    private static func writeInt32BE(_ value: Int32, to data: inout Data, offset: Int) {
        let u = UInt32(bitPattern: value)
        data[offset] = UInt8((u >> 24) & 0xFF)
        data[offset + 1] = UInt8((u >> 16) & 0xFF)
        data[offset + 2] = UInt8((u >> 8) & 0xFF)
        data[offset + 3] = UInt8(u & 0xFF)
    }
}

/// 思骑 / 凯越 450RR 仪表服务端（TCP 17818 控制、15457 心跳、15456 H.264 视频推流）。
final class SiqiKoveServer: @unchecked Sendable {
    private static let maxQueuedFrames = 30

    private final class SocketBox: @unchecked Sendable {
        private let fdLock = NSLock()
        private let writeLock = NSLock()
        private var fd: Int32
        private(set) var peerIP: String = ""

        init(_ fd: Int32, peerIP: String = "") {
            self.fd = fd
            self.peerIP = peerIP
            Self.configureCommon(fd)
        }

        deinit { close() }

        var isOpen: Bool {
            fdLock.lock()
            defer { fdLock.unlock() }
            return fd >= 0
        }

        var boundPort: UInt16? {
            fdLock.lock()
            let current = fd
            fdLock.unlock()
            guard current >= 0 else { return nil }
            var addr = sockaddr_in()
            var len = socklen_t(MemoryLayout<sockaddr_in>.size)
            let res = withUnsafeMutablePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    getsockname(current, $0, &len)
                }
            }
            guard res == 0 else { return nil }
            return UInt16(bigEndian: addr.sin_port)
        }

        static func listen(port: UInt16) throws -> SocketBox {
            let sock = Darwin.socket(AF_INET, SOCK_STREAM, 0)
            guard sock >= 0 else {
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno))
            }
            let box = SocketBox(sock)
            var reuse: Int32 = 1
            _ = setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = port.bigEndian
            addr.sin_addr = in_addr(s_addr: INADDR_ANY.bigEndian)
            let bindResult = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(sock, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            guard bindResult == 0, Darwin.listen(sock, 4) == 0 else {
                let err = errno
                box.close()
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(err))
            }
            return box
        }

        func accept(shouldContinue: () -> Bool) -> SocketBox? {
            while shouldContinue() {
                fdLock.lock()
                let current = fd
                fdLock.unlock()
                guard current >= 0 else { return nil }
                var pfd = pollfd(fd: current, events: Int16(POLLIN), revents: 0)
                let ready = Darwin.poll(&pfd, 1, 50)
                if ready < 0 {
                    if errno == EINTR { continue }
                    return nil
                }
                if ready == 0 { continue }
                if (pfd.revents & Int16(POLLNVAL | POLLERR | POLLHUP)) != 0 { return nil }
                var addr = sockaddr_in()
                var len = socklen_t(MemoryLayout<sockaddr_in>.size)
                let clientFD = withUnsafeMutablePointer(to: &addr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.accept(current, $0, &len)
                    }
                }
                if clientFD < 0 {
                    if errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR { continue }
                    return nil
                }
                var hostBuf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                var rawAddr = addr.sin_addr
                let ip = inet_ntop(AF_INET, &rawAddr, &hostBuf, socklen_t(hostBuf.count))
                    .map { String(cString: $0) } ?? ""
                return SocketBox(clientFD, peerIP: ip)
            }
            return nil
        }

        func enableVideoTuning(sendBufferSize: Int32 = 16384) {
            fdLock.lock()
            let current = fd
            fdLock.unlock()
            guard current >= 0 else { return }
            var nodelay: Int32 = 1
            var sndbuf = sendBufferSize
            _ = setsockopt(current, IPPROTO_TCP, TCP_NODELAY, &nodelay, socklen_t(MemoryLayout<Int32>.size))
            _ = setsockopt(current, SOL_SOCKET, SO_SNDBUF, &sndbuf, socklen_t(MemoryLayout<Int32>.size))
        }

        func enableNoDelay() {
            fdLock.lock()
            let current = fd
            fdLock.unlock()
            guard current >= 0 else { return }
            var nodelay: Int32 = 1
            _ = setsockopt(current, IPPROTO_TCP, TCP_NODELAY, &nodelay, socklen_t(MemoryLayout<Int32>.size))
        }

        func readSome(maxBytes: Int = 2048, shouldContinue: () -> Bool) -> Data? {
            while shouldContinue() {
                fdLock.lock()
                let current = fd
                fdLock.unlock()
                guard current >= 0 else { return nil }
                var pfd = pollfd(fd: current, events: Int16(POLLIN), revents: 0)
                let ready = Darwin.poll(&pfd, 1, 50)
                if ready < 0 {
                    if errno == EINTR { continue }
                    return nil
                }
                if ready == 0 { continue }
                if (pfd.revents & Int16(POLLNVAL)) != 0 { return nil }
                var buffer = [UInt8](repeating: 0, count: maxBytes)
                let count = Darwin.recv(current, &buffer, buffer.count, 0)
                if count > 0 {
                    return Data(buffer.prefix(count))
                }
                if count == 0 { return nil }
                if errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR { continue }
                return nil
            }
            return nil
        }

        @discardableResult
        func writeAll(_ data: Data, timeout: TimeInterval = 5, shouldContinue: () -> Bool) -> Bool {
            writeLock.lock()
            defer { writeLock.unlock() }
            guard !data.isEmpty else { return true }
            let deadline = ProcessInfo.processInfo.systemUptime + timeout
            var offset = 0
            while offset < data.count && shouldContinue() {
                fdLock.lock()
                let current = fd
                fdLock.unlock()
                guard current >= 0 else { return false }
                let sent = data.withUnsafeBytes { raw in
                    Darwin.send(current, raw.baseAddress!.advanced(by: offset), data.count - offset, 0)
                }
                if sent > 0 {
                    offset += sent
                    continue
                }
                if sent == 0 { return false }
                if errno == EINTR { continue }
                if errno != EAGAIN && errno != EWOULDBLOCK { return false }
                let remaining = deadline - ProcessInfo.processInfo.systemUptime
                guard remaining > 0 else { return false }
                var pfd = pollfd(fd: current, events: Int16(POLLOUT), revents: 0)
                let ready = Darwin.poll(&pfd, 1, Int32(max(1, min(50, remaining * 1000))))
                if ready < 0 && errno != EINTR { return false }
                if (pfd.revents & Int16(POLLERR | POLLHUP | POLLNVAL)) != 0 { return false }
            }
            return offset == data.count
        }

        func close() {
            fdLock.lock()
            let current = fd
            fd = -1
            fdLock.unlock()
            if current >= 0 {
                _ = Darwin.shutdown(current, SHUT_RDWR)
                Darwin.close(current)
            }
        }

        private static func configureCommon(_ fd: Int32) {
            var enabled: Int32 = 1
            _ = setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &enabled, socklen_t(MemoryLayout<Int32>.size))
            let flags = fcntl(fd, F_GETFL, 0)
            if flags >= 0 {
                _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)
            }
        }
    }

    private struct VideoFrame {
        let data: Data
        let isKeyframe: Bool
    }

    private let configuredControlPort: UInt16
    private let configuredHeartbeatPort: UInt16
    private let configuredVideoPort: UInt16

    private let stateLock = NSLock()
    private var running = false
    private var outputWidth: Int = SiqiKoveProtocol.width
    private var outputHeight: Int = SiqiKoveProtocol.height
    private var serverControl: SocketBox?
    private var serverHeartbeat: SocketBox?
    private var serverVideo: SocketBox?
    private var currentControlClient: SocketBox?
    private var currentHeartbeatClient: SocketBox?
    private var currentVideoClient: SocketBox?

    private let queueCondition = NSCondition()
    private var frameQueue: [VideoFrame] = []
    private var awaitingIDR = true
    private var lastCongestionResetTime: TimeInterval = -Double.infinity
    private var totalFramesStreamed: Int64 = 0
    private var totalBytesStreamed: Int64 = 0

    var onState: ((String) -> Void)?
    var onSnapshot: ((SiqiClusterSnapshot) -> Void)?
    var onLog: ((String) -> Void)?
    var onVideoClientConnected: (() -> Void)?
    var onVideoClientDisconnected: (() -> Void)?
    var onNeedKeyframe: (() -> Void)?

    private(set) var boundControlPort: UInt16?
    private(set) var boundHeartbeatPort: UInt16?
    private(set) var boundVideoPort: UInt16?

    init(
        controlPort: UInt16 = SiqiKoveProtocol.controlPort,
        heartbeatPort: UInt16 = SiqiKoveProtocol.heartbeatPort,
        videoPort: UInt16 = SiqiKoveProtocol.videoPort
    ) {
        self.configuredControlPort = controlPort
        self.configuredHeartbeatPort = heartbeatPort
        self.configuredVideoPort = videoPort
    }

    deinit { stop() }

    var isRunning: Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return running
    }

    var isControlConnected: Bool {
        stateLock.lock()
        let c = currentControlClient
        stateLock.unlock()
        return c?.isOpen == true
    }

    var isVideoActive: Bool {
        stateLock.lock()
        let v = currentVideoClient
        let active = running
        stateLock.unlock()
        return active && v?.isOpen == true
    }

    private func publishStatus(_ summary: String) {
        stateLock.lock()
        let isRun = running
        let ctrl = currentControlClient?.isOpen == true
        let vid = currentVideoClient?.isOpen == true
        let ip = (currentVideoClient?.peerIP.isEmpty == false ? currentVideoClient?.peerIP : nil)
            ?? (currentControlClient?.peerIP.isEmpty == false ? currentControlClient?.peerIP : nil)
        let frames = totalFramesStreamed
        let bytes = totalBytesStreamed
        stateLock.unlock()

        onState?(summary)
        onSnapshot?(SiqiClusterSnapshot(
            isRunning: isRun,
            controlConnected: ctrl,
            videoActive: vid,
            peerIP: ip,
            framesStreamed: frames,
            bytesStreamed: bytes,
            summary: summary
        ))
    }

    func start(videoWidth: Int = SiqiKoveProtocol.width, videoHeight: Int = SiqiKoveProtocol.height) throws {
        stateLock.lock()
        if running {
            stateLock.unlock()
            return
        }
        outputWidth = max(320, (videoWidth / 2) * 2)
        outputHeight = max(240, (videoHeight / 2) * 2)
        do {
            let sControl = try SocketBox.listen(port: configuredControlPort)
            let sHeartbeat: SocketBox
            do {
                sHeartbeat = try SocketBox.listen(port: configuredHeartbeatPort)
            } catch {
                sControl.close()
                throw error
            }
            let sVideo: SocketBox
            do {
                sVideo = try SocketBox.listen(port: configuredVideoPort)
            } catch {
                sControl.close()
                sHeartbeat.close()
                throw error
            }
            running = true
            serverControl = sControl
            serverHeartbeat = sHeartbeat
            serverVideo = sVideo
            boundControlPort = sControl.boundPort
            boundHeartbeatPort = sHeartbeat.boundPort
            boundVideoPort = sVideo.boundPort
            totalFramesStreamed = 0
            totalBytesStreamed = 0
            stateLock.unlock()

            onLog?("思骑服务已监听 TCP \(boundControlPort ?? configuredControlPort) / \(boundHeartbeatPort ?? configuredHeartbeatPort) / \(boundVideoPort ?? configuredVideoPort)")
            publishStatus("等待凯越 450RR 仪表接入…")

            startAcceptThread(name: "SiqiControlAccept", server: sControl) { [weak self] client in
                self?.handleControlClient(client)
            }
            startAcceptThread(name: "SiqiHeartbeatAccept", server: sHeartbeat) { [weak self] client in
                self?.handleHeartbeatClient(client)
            }
            startAcceptThread(name: "SiqiVideoAccept", server: sVideo) { [weak self] client in
                self?.handleVideoClient(client)
            }
        } catch {
            stateLock.unlock()
            throw error
        }
    }

    func stop() {
        stateLock.lock()
        let wasRunning = running
        running = false
        let sCtrl = serverControl; serverControl = nil
        let sHb = serverHeartbeat; serverHeartbeat = nil
        let sVid = serverVideo; serverVideo = nil
        let cCtrl = currentControlClient; currentControlClient = nil
        let cHb = currentHeartbeatClient; currentHeartbeatClient = nil
        let cVid = currentVideoClient; currentVideoClient = nil
        boundControlPort = nil
        boundHeartbeatPort = nil
        boundVideoPort = nil
        totalFramesStreamed = 0
        totalBytesStreamed = 0
        stateLock.unlock()

        sCtrl?.close()
        sHb?.close()
        sVid?.close()
        cCtrl?.close()
        cHb?.close()
        cVid?.close()

        queueCondition.lock()
        frameQueue.removeAll()
        awaitingIDR = true
        queueCondition.broadcast()
        queueCondition.unlock()

        if wasRunning {
            if cVid != nil {
                onVideoClientDisconnected?()
            }
            publishStatus("思骑服务已停止")
        }
    }

    func forceKeyframe() {
        queueCondition.lock()
        frameQueue.removeAll()
        awaitingIDR = true
        queueCondition.broadcast()
        queueCondition.unlock()
        onNeedKeyframe?()
    }

    func enqueueH264Frame(_ data: Data, isKeyframe: Bool) {
        guard isVideoActive, !data.isEmpty else { return }

        var needCongestionRestart = false
        queueCondition.lock()
        if awaitingIDR {
            guard isKeyframe else {
                queueCondition.unlock()
                return
            }
            frameQueue.removeAll()
            frameQueue.append(VideoFrame(data: data, isKeyframe: true))
            awaitingIDR = false
            queueCondition.signal()
            queueCondition.unlock()
            return
        }

        if isKeyframe {
            frameQueue.removeAll()
            frameQueue.append(VideoFrame(data: data, isKeyframe: true))
            queueCondition.signal()
            queueCondition.unlock()
            return
        }

        if frameQueue.count >= Self.maxQueuedFrames {
            frameQueue.removeAll()
            awaitingIDR = true
            let now = ProcessInfo.processInfo.systemUptime
            if now - lastCongestionResetTime > 1.2 {
                lastCongestionResetTime = now
                needCongestionRestart = true
            }
            queueCondition.unlock()
            if needCongestionRestart {
                onLog?("思骑推流队列拥塞（≥\(Self.maxQueuedFrames) 帧），已丢弃积压并请求关键帧")
                onNeedKeyframe?()
            }
            return
        }

        frameQueue.append(VideoFrame(data: data, isKeyframe: false))
        queueCondition.signal()
        queueCondition.unlock()
    }

    private func startAcceptThread(name: String, server: SocketBox, handler: @escaping (SocketBox) -> Void) {
        let thread = Thread { [weak self] in
            while let self, self.isRunning, server.isOpen {
                guard let client = server.accept(shouldContinue: { [weak self] in
                    (self?.isRunning ?? false) && server.isOpen
                }) else {
                    break
                }
                handler(client)
            }
        }
        thread.name = name
        thread.start()
    }

    private func handleControlClient(_ client: SocketBox) {
        stateLock.lock()
        let prev = currentControlClient
        currentControlClient = client
        stateLock.unlock()
        if prev !== client { prev?.close() }

        onLog?("仪表控制通道已连接（\(client.peerIP)）")
        if !isVideoActive {
            publishStatus("仪表已握手（17818），请在仪表端打开投屏…")
        }

        let thread = Thread { [weak self] in
            guard let self else { client.close(); return }
            let stillActive: () -> Bool = { [weak self] in
                guard let self, self.isRunning, client.isOpen else { return false }
                self.stateLock.lock()
                let match = self.currentControlClient === client
                self.stateLock.unlock()
                return match
            }

            let naviStart = SiqiKoveProtocol.naviStartPacket()
            let initial = SiqiKoveProtocol.tucQueryPacket()
                + SiqiKoveProtocol.deviceTypePacket()
                + SiqiKoveProtocol.linkInfoPacket(nickname: "CarPlay-Bridge")
                + SiqiKoveProtocol.firmwareRequestPacket()
                + naviStart
            guard client.writeAll(initial, shouldContinue: stillActive) else {
                self.cleanupControlClient(client)
                return
            }

            let keepaliveThread = Thread {
                let hb = SiqiKoveProtocol.keepalivePacket()
                let naviData = SiqiKoveProtocol.naviInfoPacket()
                var count = 0
                while stillActive() {
                    var chunk = hb + naviData
                    count += 1
                    if count % 2 == 0 {
                        chunk += naviStart
                    }
                    guard client.writeAll(chunk, shouldContinue: stillActive) else { break }
                    var slept: TimeInterval = 0
                    while slept < 2.0 && stillActive() {
                        Thread.sleep(forTimeInterval: 0.05)
                        slept += 0.05
                    }
                }
            }
            keepaliveThread.name = "SiqiControlKeepalive"
            keepaliveThread.start()

            while stillActive() {
                guard let incoming = client.readSome(maxBytes: 2048, shouldContinue: stillActive) else {
                    break
                }
                if let text = String(data: incoming, encoding: .utf8),
                   text.contains("NAVI") || text.contains("get_") || text.contains("status") {
                    let reply = naviStart + SiqiKoveProtocol.naviInfoPacket()
                    if !client.writeAll(reply, shouldContinue: stillActive) { break }
                }
            }
            self.cleanupControlClient(client)
        }
        thread.name = "SiqiControlClient"
        thread.start()
    }

    private func cleanupControlClient(_ client: SocketBox) {
        client.close()
        stateLock.lock()
        let wasCurrent = currentControlClient === client
        if wasCurrent { currentControlClient = nil }
        let videoActive = currentVideoClient?.isOpen == true
        stateLock.unlock()
        if wasCurrent {
            onLog?("仪表控制通道已断开")
            if !videoActive && isRunning {
                publishStatus("仪表已断开，等待重连…")
            }
        }
    }

    private func handleHeartbeatClient(_ client: SocketBox) {
        client.enableNoDelay()
        stateLock.lock()
        let prev = currentHeartbeatClient
        currentHeartbeatClient = client
        stateLock.unlock()
        if prev !== client { prev?.close() }

        let readerThread = Thread { [weak self] in
            while let self, self.isRunning, client.isOpen {
                if client.readSome(maxBytes: 128, shouldContinue: { [weak self] in
                    (self?.isRunning ?? false) && client.isOpen
                }) == nil {
                    break
                }
            }
            client.close()
        }
        readerThread.name = "SiqiHeartbeatReader"
        readerThread.start()

        let senderThread = Thread { [weak self] in
            let hb = SiqiKoveProtocol.keepalivePacket()
            while let self, self.isRunning, client.isOpen {
                self.stateLock.lock()
                let match = self.currentHeartbeatClient === client
                self.stateLock.unlock()
                guard match else { break }
                guard client.writeAll(hb, shouldContinue: { [weak self] in
                    (self?.isRunning ?? false) && client.isOpen
                }) else { break }
                var slept: TimeInterval = 0
                while slept < 0.45 && self.isRunning && client.isOpen {
                    Thread.sleep(forTimeInterval: 0.05)
                    slept += 0.05
                }
            }
            client.close()
            self?.stateLock.lock()
            if self?.currentHeartbeatClient === client { self?.currentHeartbeatClient = nil }
            self?.stateLock.unlock()
        }
        senderThread.name = "SiqiHeartbeatSender"
        senderThread.start()
    }

    private func handleVideoClient(_ client: SocketBox) {
        client.enableVideoTuning()
        stateLock.lock()
        let prev = currentVideoClient
        currentVideoClient = client
        totalFramesStreamed = 0
        totalBytesStreamed = 0
        stateLock.unlock()
        if prev !== client { prev?.close() }

        queueCondition.lock()
        frameQueue.removeAll()
        awaitingIDR = true
        queueCondition.broadcast()
        queueCondition.unlock()

        let stillActive: () -> Bool = { [weak self] in
            guard let self, self.isRunning, client.isOpen else { return false }
            self.stateLock.lock()
            let match = self.currentVideoClient === client
            self.stateLock.unlock()
            return match
        }

        stateLock.lock()
        let streamW = outputWidth
        let streamH = outputHeight
        stateLock.unlock()

        let header = SiqiKoveProtocol.videoFormatHeader(width: streamW, height: streamH)
        guard client.writeAll(header, shouldContinue: stillActive) else {
            cleanupVideoClient(client)
            return
        }

        onLog?("仪表视频通道已连接（\(client.peerIP)），已发送 69B 头（\(streamW)×\(streamH)）")
        publishStatus("仪表视频已连接，等待 CarPlay 关键帧…")
        onVideoClientConnected?()
        onNeedKeyframe?()

        let readerThread = Thread { [weak self] in
            while stillActive() {
                if client.readSome(maxBytes: 64, shouldContinue: stillActive) == nil {
                    break
                }
            }
            self?.cleanupVideoClient(client)
        }
        readerThread.name = "SiqiVideoReader"
        readerThread.start()

        let senderThread = Thread { [weak self] in
            guard let self else { return }
            var firstKeyframeSent = false
            while stillActive() {
                self.queueCondition.lock()
                while self.frameQueue.isEmpty && stillActive() {
                    _ = self.queueCondition.wait(until: Date(timeIntervalSinceNow: 0.2))
                }
                guard stillActive() else {
                    self.queueCondition.unlock()
                    break
                }
                let nextFrame = self.frameQueue.isEmpty ? nil : self.frameQueue.removeFirst()
                self.queueCondition.unlock()

                guard let frame = nextFrame else { continue }
                if !firstKeyframeSent {
                    guard frame.isKeyframe else { continue }
                    firstKeyframeSent = true
                    self.onLog?("已向思骑仪表发出首帧 SPS/PPS+IDR（\(frame.data.count) 字节）")
                }
                guard client.writeAll(frame.data, shouldContinue: stillActive) else {
                    break
                }
                self.stateLock.lock()
                self.totalFramesStreamed += 1
                self.totalBytesStreamed += Int64(frame.data.count)
                let frames = self.totalFramesStreamed
                let bytes = self.totalBytesStreamed
                self.stateLock.unlock()

                if frames == 1 || frames % 30 == 0 {
                    let kb = bytes / 1024
                    self.publishStatus("正在投屏 · \(streamW)×\(streamH) · 已推 \(frames) 帧（\(kb) KB）")
                }
            }
            self.cleanupVideoClient(client)
        }
        senderThread.name = "SiqiVideoSender"
        senderThread.qualityOfService = .userInteractive
        senderThread.start()
    }

    private func cleanupVideoClient(_ client: SocketBox) {
        client.close()
        stateLock.lock()
        let wasCurrent = currentVideoClient === client
        if wasCurrent { currentVideoClient = nil }
        let controlAlive = currentControlClient?.isOpen == true
        stateLock.unlock()
        if wasCurrent {
            queueCondition.lock()
            frameQueue.removeAll()
            awaitingIDR = true
            queueCondition.broadcast()
            queueCondition.unlock()

            onLog?("仪表视频通道已断开")
            onVideoClientDisconnected?()
            if isRunning {
                publishStatus(controlAlive ? "仪表视频已暂停，等待重新进入投屏…" : "等待凯越 450RR 仪表接入…")
            }
        }
    }
}
