import Darwin
import Foundation
import NetworkExtension
import UIKit

/// 连接诊断阶段里程碑（覆盖本机 iAP2 → Bonjour → RTSP → 视频 → 仪表全链路）。
enum DiagnosticMilestone: String, CaseIterable {
    case mfiReady = "MFi"
    case wifiReady = "Wi-Fi"
    case coreAccReady = "CoreAcc"
    case iap2Presence = "在线"
    case iap2Syn = "SYN"
    case mfiAuth = "认证"
    case iap2Identify = "识别"
    case carPlayAvailable = "4300"
    case sessionRequested = "4301"
    case bonjourReady = "Bonjour"
    case rtspConnected = "RTSP"
    case rtspVerified = "加密"
    case rtspRecord = "RECORD"
    case videoFirstFrame = "首帧"
    case clusterConnected = "仪表"
}

enum DiagnosticStatus: String {
    case pending = "·"
    case ok = "✓"
    case warn = "!"
    case fail = "✗"
}

struct DiagnosticMilestoneState {
    var status: DiagnosticStatus = .pending
    var elapsedSeconds: Double?
    var note: String = ""
}

struct DiagnosisReport {
    enum Severity {
        case ok
        case warning
        case error
    }

    let severity: Severity
    let headline: String
    let stageSummary: String
    let likelyCauses: [String]
    let suggestions: [String]
}

/// 线程安全（iOS 15 兼容 NSLock）的诊断日志收集器、环境自检器与 iOS 16 排障分析器。
final class SiqiDiagnosticLogger {
    static let shared = SiqiDiagnosticLogger()

    private let lock = NSLock()
    private let fileQueue = DispatchQueue(label: "MoTou.diag.file", qos: .utility)
    private let maxLines = 2000

    private var logLines: [String] = []
    private var milestones: [DiagnosticMilestone: DiagnosticMilestoneState] = [:]
    private var sessionStartUptime: DispatchTime?
    private var sessionID: Int = 0

    // Structured runtime facts captured during session & self-checks
    private var activePresetTitle: String = ""
    private var activeSSID: String = ""
    private var activePasswordSummary: String = ""
    private var activeChannel: UInt8 = 36
    private var activeAddress: String = ""
    private var activePort: UInt16 = 0
    private var lastCoreAccSummary: String = ""
    private var lastCoreAccError: String = ""
    private var lastNWPathSummary: String = ""
    private var lastNetworkSnapshot: String = ""
    private var lastLocalProbeResult: String = ""
    private var lastHotspotCheckResult: String = ""
    private var lastBonjourState: String = ""
    private var lastRTSPStep: String = ""
    private var lastErrorMessage: String = ""
    private var transport0Value: UInt8?
    private var transport1Value: UInt8?
    private var rejectedIdentifyHex: String = ""
    private var unhandledIAP2IDs: [String] = []
    private var localNetworkBlockedSuspected = false
    private var cellularUpAlongsideWiFi = false

    private let currentLogURL: URL?
    private let previousLogURL: URL?
    private let previousSessionTail: String

    private lazy var timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "HH:mm:ss.SSS"
        return f
    }()

    private init() {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
        let cur = caches?.appendingPathComponent("motou-diagnostic.log")
        let prev = caches?.appendingPathComponent("motou-diagnostic-prev.log")
        self.currentLogURL = cur
        self.previousLogURL = prev

        var tail = ""
        if let cur, let prev, FileManager.default.fileExists(atPath: cur.path) {
            if let oldData = try? Data(contentsOf: cur),
               let oldText = String(data: oldData, encoding: .utf8),
               !oldText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                let split = oldText.components(separatedBy: .newlines).suffix(120)
                tail = split.joined(separator: "\n")
                try? FileManager.default.removeItem(at: prev)
                try? FileManager.default.moveItem(at: cur, to: prev)
            } else {
                try? FileManager.default.removeItem(at: cur)
            }
        }
        self.previousSessionTail = tail

        for m in DiagnosticMilestone.allCases {
            milestones[m] = DiagnosticMilestoneState()
        }
    }

    // MARK: - Session & Milestone Updates

    func beginSession(
        presetTitle: String,
        ssid: String,
        address: String,
        passwordSummary: String,
        channel: UInt8
    ) {
        let deviceText = deviceSummary()
        let ifSnapshot = Self.networkInterfacesSnapshot()
        let hasCellAndWiFi = Self.hasCellularUpAlongsideWiFi(snapshot: ifSnapshot)
        let accProbe = DirectAccessoryTransport.probeEnvironmentSummary()

        lock.lock()
        sessionID += 1
        sessionStartUptime = .now()
        let savedMFi = milestones[.mfiReady] ?? DiagnosticMilestoneState()
        for m in DiagnosticMilestone.allCases {
            milestones[m] = DiagnosticMilestoneState()
        }
        milestones[.mfiReady] = savedMFi
        milestones[.wifiReady] = DiagnosticMilestoneState(status: .ok, elapsedSeconds: 0, note: address)

        activePresetTitle = presetTitle
        activeSSID = ssid
        activePasswordSummary = passwordSummary
        activeChannel = channel
        activeAddress = address
        activePort = 0
        lastCoreAccSummary = accProbe
        lastCoreAccError = ""
        lastNetworkSnapshot = ifSnapshot
        lastLocalProbeResult = ""
        lastHotspotCheckResult = ""
        lastBonjourState = ""
        lastRTSPStep = ""
        lastErrorMessage = ""
        transport0Value = nil
        transport1Value = nil
        rejectedIdentifyHex = ""
        unhandledIAP2IDs = []
        localNetworkBlockedSuspected = false
        cellularUpAlongsideWiFi = hasCellAndWiFi
        lock.unlock()

        record("=== 开始第 \(sessionID) 次诊断会话 ===", category: "SESSION")
        record("环境: \(deviceText)", category: "ENV")
        record("预设: \(presetTitle) · 热点:「\(ssid)」(len=\(ssid.utf8.count), 含空格=\(ssid.contains(" ") || ssid.contains("\u{3000}"))) · 密码: \(passwordSummary) · 信道: \(channel)", category: "ENV")
        record("CoreAccessories: \(accProbe)", category: "COREACC")
        record("网卡状态: \(ifSnapshot)", category: "NET")
        if hasCellAndWiFi {
            record("⚠️ 检测到蜂窝(pdp_ip*)与 Wi-Fi(en0)同时在线，部分 iOS 16 无外网热点可能将默认路由留在蜂窝", category: "NET")
        }
    }

    func mark(_ milestone: DiagnosticMilestone, status: DiagnosticStatus, note: String = "") {
        lock.lock()
        let elapsed = currentElapsedLocked()
        milestones[milestone] = DiagnosticMilestoneState(status: status, elapsedSeconds: elapsed, note: note)

        if status == .fail && !note.isEmpty {
            lastErrorMessage = note
        }
        if milestone == .coreAccReady && status == .fail && !note.isEmpty {
            lastCoreAccError = note
        }
        if milestone == .iap2Identify && status == .fail && !note.isEmpty {
            rejectedIdentifyHex = note
        }
        lock.unlock()
    }

    func setCarPlayAvailability(t0: UInt8?, t1: UInt8?) {
        lock.lock()
        if let t0 { transport0Value = t0 }
        if let t1 { transport1Value = t1 }
        let elapsed = currentElapsedLocked()
        let ok = (t1 ?? 1) != 0
        let desc = "t0=\(t0.map(String.init) ?? "-") t1=\(t1.map(String.init) ?? "-")"
        milestones[.carPlayAvailable] = DiagnosticMilestoneState(
            status: ok ? .ok : .warn,
            elapsedSeconds: elapsed,
            note: desc
        )
        lock.unlock()
    }

    func setListenerPort(_ port: UInt16) {
        lock.lock()
        activePort = port
        lock.unlock()
    }

    func setBonjourState(_ text: String, ready: Bool?, failed: Bool = false) {
        lock.lock()
        lastBonjourState = text
        let elapsed = currentElapsedLocked()
        if failed {
            milestones[.bonjourReady] = DiagnosticMilestoneState(status: .fail, elapsedSeconds: elapsed, note: text)
        } else if let ready {
            milestones[.bonjourReady] = DiagnosticMilestoneState(status: ready ? .ok : .warn, elapsedSeconds: elapsed, note: text)
        }
        if text.contains("Permission") || text.contains("Policy") || text.contains("拒绝") || text.contains("EPERM") || text.contains("-65555") {
            localNetworkBlockedSuspected = true
        }
        lock.unlock()
    }

    func setRTSPStep(_ text: String, failed: Bool = false) {
        lock.lock()
        lastRTSPStep = text
        if failed { lastErrorMessage = text }
        lock.unlock()
    }

    func setNWPathSummary(_ summary: String, cellUp: Bool) {
        lock.lock()
        lastNWPathSummary = summary
        if cellUp { cellularUpAlongsideWiFi = true }
        lock.unlock()
    }

    func recordUnhandledIAP2(id: UInt16, detail: String) {
        lock.lock()
        let tag = String(format: "0x%04X", id)
        if !unhandledIAP2IDs.contains(tag) && unhandledIAP2IDs.count < 16 {
            unhandledIAP2IDs.append(tag)
        }
        lock.unlock()
        record("未处理 iAP2 消息 \(tag) \(detail)", category: "IAP2")
    }

    func record(_ message: String, category: String = "APP") {
        let now = Date()
        lock.lock()
        let ts = timeFormatter.string(from: now)
        let rel: String
        if let start = sessionStartUptime {
            let secs = Double(DispatchTime.now().uptimeNanoseconds - start.uptimeNanoseconds) / 1_000_000_000.0
            rel = String(format: "+%.2fs", max(0, secs))
        } else {
            rel = "+0.00s"
        }
        let line = "\(ts) [\(rel)] [\(category)] \(message)"
        logLines.append(line)
        if logLines.count > maxLines {
            logLines.removeFirst(logLines.count - maxLines)
        }
        let url = currentLogURL
        lock.unlock()

        if let url {
            fileQueue.async {
                let row = line + "\n"
                guard let data = row.data(using: .utf8) else { return }
                if FileManager.default.fileExists(atPath: url.path) {
                    if let handle = try? FileHandle(forWritingTo: url) {
                        defer { try? handle.close() }
                        _ = try? handle.seekToEnd()
                        try? handle.write(contentsOf: data)
                    }
                } else {
                    try? data.write(to: url, options: .atomic)
                }
            }
        }
    }

    func clearLogs() {
        lock.lock()
        logLines.removeAll()
        let url = currentLogURL
        lock.unlock()
        if let url {
            fileQueue.async {
                try? FileManager.default.removeItem(at: url)
            }
        }
        record("用户已清空运行日志", category: "APP")
    }

    func allLines() -> [String] {
        lock.lock()
        defer { lock.unlock() }
        return logLines
    }

    func quickHeaderSummary() -> String {
        lock.lock()
        let en0 = Self.ipv4ForInterface("en0") ?? "未连接Wi-Fi"
        let liveC = Self.isLiveContainerEnvironment()
        let signBadge = liveC ? "⚠️ LiveContainer容器" : "标准签名安装"
        lock.unlock()
        return "\(Self.deviceMachine()) · iOS \(UIDevice.current.systemVersion) (\(Self.osBuildVersion())) · \(signBadge) · en0=\(en0)"
    }

    func milestoneStripText() -> String {
        lock.lock()
        defer { lock.unlock() }
        return DiagnosticMilestone.allCases.map { m in
            let s = milestones[m]?.status.rawValue ?? "·"
            return "\(m.rawValue)\(s)"
        }.joined(separator: " ")
    }

    // MARK: - Self Checks & Probes

    func runEnvironmentSelfCheck(currentSSID: String, mfiLoaded: Bool, completion: @escaping () -> Void) {
        record("=== 开始本机环境自检 ===", category: "CHECK")
        record("设备与安装: \(deviceSummary())", category: "CHECK")
        let acc = DirectAccessoryTransport.probeEnvironmentSummary()
        let ifaces = Self.networkInterfacesSnapshot()
        let cellUp = Self.hasCellularUpAlongsideWiFi(snapshot: ifaces)
        let en0 = Self.ipv4ForInterface("en0")

        lock.lock()
        milestones[.mfiReady] = DiagnosticMilestoneState(
            status: mfiLoaded ? .ok : .fail,
            elapsedSeconds: currentElapsedLocked(),
            note: mfiLoaded ? "已加载" : "缺失"
        )
        milestones[.wifiReady] = DiagnosticMilestoneState(
            status: en0 != nil ? .ok : .warn,
            elapsedSeconds: currentElapsedLocked(),
            note: en0 ?? "无 en0 IP"
        )
        lastCoreAccSummary = acc
        lastNetworkSnapshot = ifaces
        cellularUpAlongsideWiFi = cellUp
        lock.unlock()

        record("MFi 身份: \(mfiLoaded ? "正常" : "缺失/未加载")", category: "CHECK")
        record("CoreAccessories: \(acc)", category: "COREACC")
        record("网卡列表: \(ifaces)", category: "NET")

        let checkQueue = DispatchQueue(label: "MoTou.diag.probe")
        checkQueue.async { [weak self] in
            guard let self else { return }
            let probeRes = self.probeLocalNetworkSelfTest(localAddress: en0)
            self.record("本地网络环回自检: \(probeRes)", category: "CHECK")

            let sem = DispatchSemaphore(value: 0)
            var hotspotMsg = "NEHotspotNetwork 未返回（容器/无定位权限/iOS限制时属正常，不影响手动填写SSID）"
            NEHotspotNetwork.fetchCurrent { network in
                if let network {
                    let sysSSID = network.ssid
                    let cleanTyped = currentSSID.trimmingCharacters(in: .whitespacesAndNewlines)
                    let matchText: String
                    if cleanTyped.isEmpty {
                        matchText = "本地输入框为空"
                    } else if sysSSID == cleanTyped {
                        matchText = "与当前填写SSID完全一致"
                    } else {
                        matchText = "⚠️ 与填写SSID不一致（填写=「\(cleanTyped)」 len=\(cleanTyped.utf8.count) vs 系统=「\(sysSSID)」 len=\(sysSSID.utf8.count)）"
                    }
                    hotspotMsg = "系统读取 SSID=「\(sysSSID)」 BSSID=\(network.bssid)（\(matchText)）"
                }
                sem.signal()
            }
            _ = sem.wait(timeout: .now() + 1.0)
            self.lock.lock()
            self.lastHotspotCheckResult = hotspotMsg
            self.lock.unlock()
            self.record("Wi-Fi SSID 核验: \(hotspotMsg)", category: "CHECK")
            self.record("=== 本机环境自检结束 ===", category: "CHECK")
            DispatchQueue.main.async {
                completion()
            }
        }
    }

    /// 打开一个独立的临时 TCP 套接字（绝不触碰 NativeReceiver 的监听端口）测试本地网络权限与绑定能力。
    @discardableResult
    func probeLocalNetworkSelfTest(localAddress: String?) -> String {
        let targetIP = localAddress ?? "127.0.0.1"
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        guard inet_pton(AF_INET, targetIP, &addr.sin_addr) == 1 else {
            let msg = "无效 IP \(targetIP)"
            lock.lock(); lastLocalProbeResult = msg; lock.unlock()
            return msg
        }

        let listenFD = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        if listenFD < 0 {
            let err = errno
            let msg = "listen socket 失败 errno=\(err) (\(String(cString: strerror(err))))"
            lock.lock(); lastLocalProbeResult = msg; lock.unlock()
            return msg
        }
        defer { Darwin.close(listenFD) }

        var yes: Int32 = 1
        _ = setsockopt(listenFD, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))

        let bindRes = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.bind(listenFD, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if bindRes != 0 {
            let err = errno
            let msg = "bind(\(targetIP):0) 失败 errno=\(err) (\(String(cString: strerror(err))))"
            lock.lock()
            lastLocalProbeResult = msg
            if err == EPERM || err == EACCES { localNetworkBlockedSuspected = true }
            lock.unlock()
            return msg
        }
        guard Darwin.listen(listenFD, 1) == 0 else {
            let err = errno
            let msg = "listen 失败 errno=\(err)"
            lock.lock(); lastLocalProbeResult = msg; lock.unlock()
            return msg
        }

        var boundAddr = sockaddr_in()
        var boundLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &boundAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.getsockname(listenFD, sa, &boundLen)
            }
        }
        let port = UInt16(bigEndian: boundAddr.sin_port)

        let clientFD = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        if clientFD < 0 {
            let err = errno
            let msg = "client socket 失败 errno=\(err)"
            lock.lock(); lastLocalProbeResult = msg; lock.unlock()
            return msg
        }
        defer { Darwin.close(clientFD) }

        let flags = fcntl(clientFD, F_GETFL, 0)
        _ = fcntl(clientFD, F_SETFL, flags | O_NONBLOCK)

        var connectAddr = boundAddr
        let connRes = withUnsafePointer(to: &connectAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                Darwin.connect(clientFD, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        var finalErrno: Int32 = 0
        if connRes != 0 {
            let err = errno
            if err == EINPROGRESS {
                var pfd = pollfd(fd: clientFD, events: Int16(POLLOUT), revents: 0)
                let ready = Darwin.poll(&pfd, 1, 350)
                if ready > 0 {
                    var soErr: Int32 = 0
                    var soLen = socklen_t(MemoryLayout<Int32>.size)
                    _ = getsockopt(clientFD, SOL_SOCKET, SO_ERROR, &soErr, &soLen)
                    finalErrno = soErr
                } else if ready == 0 {
                    finalErrno = ETIMEDOUT
                } else {
                    finalErrno = errno
                }
            } else {
                finalErrno = err
            }
        }

        let result: String
        if finalErrno == 0 {
            result = "通过 (\(targetIP):\(port) 自连接成功)"
        } else if finalErrno == EPERM || finalErrno == EACCES {
            result = "❌ 本地网络权限被拒 (\(targetIP):\(port) errno=\(finalErrno) EPERM/EACCES)"
            lock.lock(); localNetworkBlockedSuspected = true; lock.unlock()
        } else {
            result = "异常 (\(targetIP):\(port) errno=\(finalErrno) \(String(cString: strerror(finalErrno))))"
        }
        lock.lock()
        lastLocalProbeResult = result
        lock.unlock()
        return result
    }

    // MARK: - Root-Cause Analyzer (iOS 16 Focus)

    func analyze() -> DiagnosisReport {
        lock.lock()
        let m = milestones
        let iosVer = UIDevice.current.systemVersion
        let isLive = Self.isLiveContainerEnvironment()
        let errText = lastErrorMessage
        let accErr = lastCoreAccError
        let accSummary = lastCoreAccSummary
        let bonjourText = lastBonjourState
        let rtspText = lastRTSPStep
        let t0 = transport0Value
        let t1 = transport1Value
        let rejectedHex = rejectedIdentifyHex
        let unhandled = unhandledIAP2IDs
        let cellUp = cellularUpAlongsideWiFi
        let localBlocked = localNetworkBlockedSuspected
        let probeText = lastLocalProbeResult
        let hotspotText = lastHotspotCheckResult
        let ssid = activeSSID
        lock.unlock()

        let strip = milestoneStripText()
        let st: (DiagnosticMilestone) -> DiagnosticStatus = { m[$0]?.status ?? .pending }

        if st(.mfiReady) == .fail {
            return DiagnosisReport(
                severity: .error,
                headline: "MFi 证书或私钥未加载",
                stageSummary: strip,
                likelyCauses: ["应用内 MFi 身份资源缺失或 Keychain 读取失败"],
                suggestions: ["请重新安装完整版 IPA，确认未损坏资源包。"]
            )
        }

        if st(.videoFirstFrame) == .ok && st(.clusterConnected) == .ok {
            return DiagnosisReport(
                severity: .ok,
                headline: "CarPlay 与仪表推流全链路正常",
                stageSummary: strip,
                likelyCauses: ["本机 iAP2 → Bonjour → RTSP → 视频 → 仪表通道均已就绪"],
                suggestions: ["如仪表偶发卡顿或花屏，可点「刷新仪表画面」或在「设置」调整分辨率/推流模式。"]
            )
        }

        if st(.videoFirstFrame) == .ok && st(.clusterConnected) != .ok {
            return DiagnosisReport(
                severity: .warning,
                headline: "本机 CarPlay 已出图，但仪表通道尚未连接",
                stageSummary: strip,
                likelyCauses: [
                    "手机后台可能仍开启了「思骑出行 / 凯越官方 / 亿连」占用仪表端口（17818/15457/15456/8200/10922/11111）",
                    "仪表投屏/手机互联页面未进入，或车型仪表预设选错（如 450RR 思骑/亿联、625X Yunmo 等）"
                ],
                suggestions: [
                    "从后台彻底划掉「思骑出行 / 凯越官方 / 亿连 App」，在仪表上重新进入投屏/手机互联页面并等待 3 秒",
                    "确认设置里的「车型仪表预设」与实车仪表一致（450RR 区分思骑/亿联，625X 选 Yunmo）"
                ]
            )
        }

        if st(.coreAccReady) == .fail {
            var causes = ["CoreAccessories 私有传输创建失败：\(accErr.isEmpty ? errText : accErr)"]
            if isLive {
                causes.append("当前运行在 LiveContainer 容器环境，部分 iOS 16 设备在容器内会拦截 ACCTransportClient 私有接口")
            }
            if iosVer.hasPrefix("16.") {
                causes.append("iOS \(iosVer) 上 ACCTransportClient 方法或 iap2d 授权可能与自签/描述文件权限有关")
            }
            return DiagnosisReport(
                severity: .error,
                headline: "第 1 步即阻断：CoreAccessories 私有传输被系统拒绝",
                stageSummary: strip,
                likelyCauses: causes,
                suggestions: [
                    "点击下方「本机环境自检」并导出日志文件，查看 CoreAccessories 行缺少的方法名或异常原因",
                    "如使用 LiveContainer，请尝试 SideStore / AltStore / TrollStore 直接签名安装验证是否容器沙盒拦截"
                ]
            )
        }

        if st(.coreAccReady) == .ok && st(.iap2Presence) != .ok && st(.iap2Syn) != .ok {
            return DiagnosisReport(
                severity: .error,
                headline: "已创建端点，但 iOS \(iosVer) 未响应 iAP2 链路握手",
                stageSummary: strip,
                likelyCauses: [
                    "系统 iap2d / accessoryd 未接纳本机模拟的传输类型（type 2/1）",
                    isLive ? "LiveContainer 多开容器沙盒可能屏蔽了与 iap2d 的 XPC 通信" : "iOS 16 部分签名证书缺少相应私有权限或 CarPlay 被「屏幕使用时间」禁用"
                ],
                suggestions: [
                    "检查 iPhone 设置 → 屏幕使用时间 → 内容和隐私访问限制 → 允许的 App → 确认「CarPlay 车载」已打开",
                    "点下方「本机环境自检」并导出日志发给开发者对比 CoreAccessories 参数"
                ]
            )
        }

        if st(.iap2Syn) == .ok && st(.mfiAuth) != .ok {
            return DiagnosisReport(
                severity: .error,
                headline: "卡在 MFi 配件认证阶段（0xAA00~0xAA05）",
                stageSummary: strip,
                likelyCauses: [
                    "系统拒绝了 0xAA01 证书或 0xAA03 签名应答：\(errText)",
                    unhandled.isEmpty ? "认证报文未返回成功 0xAA05" : "收到未处理 iAP2 消息：\(unhandled.joined(separator: ", "))"
                ],
                suggestions: ["请导出完整诊断日志发给开发者排查 iOS \(iosVer) 下 iAP2 认证报文细节。"]
            )
        }

        if st(.iap2Identify) == .fail {
            return DiagnosisReport(
                severity: .error,
                headline: "iOS 拒绝了配件识别报文（0x1D03）",
                stageSummary: strip,
                likelyCauses: [
                    "配件识别字段被 iOS \(iosVer) 拒收，拒绝 TLV（HEX）：\(rejectedHex.isEmpty ? errText : rejectedHex)"
                ],
                suggestions: ["该失败信息极具价值！请直接点右上角「导出」发送日志给开发者修复对应 TLV 字段。"]
            )
        }

        if st(.mfiAuth) == .ok && st(.carPlayAvailable) != .ok {
            return DiagnosisReport(
                severity: .error,
                headline: "认证通过，但系统未下发 CarPlay 可用通知（0x4300）",
                stageSummary: strip,
                likelyCauses: [
                    "iOS 「屏幕使用时间」禁用了 CarPlay，或设备正通过其他有线/无线车机占用 CarPlay",
                    unhandled.isEmpty ? "iOS \(iosVer) 配件识别后未触发 CarPlay 组件" : "收到未处理 iAP2 消息：\(unhandled.joined(separator: ", "))"
                ],
                suggestions: [
                    "打开 设置 → 通用 → CarPlay 车载，删除旧记录后重启 App 重试",
                    "请导出日志查看 0x1D02 之后系统是否下发了新的 iAP2 消息 ID"
                ]
            )
        }

        if let t1Val = t1, t1Val == 0 {
            return DiagnosisReport(
                severity: .warning,
                headline: "收到 0x4300，但无线传输标志 t1=0（iOS \(iosVer) 判定当前无线 CarPlay 不可用）",
                stageSummary: strip,
                likelyCauses: [
                    "iOS \(iosVer) 判定 Wi-Fi 未就绪或无互联网热点导致未激活无线传输（t0=\(t0.map(String.init) ?? "-"), t1=0）",
                    "或 Wi-Fi 开关刚切换、「屏幕使用时间」禁止了车载"
                ],
                suggestions: [
                    "先打开「飞行模式」再单独打开 Wi-Fi 连上仪表热点测试一次，看 t1 是否变为 1",
                    "若开启飞行模式+Wi-Fi 后立刻成功，说明是 iOS 16 蜂窝/5G 默认路由抢占导致的"
                ]
            )
        }

        if st(.sessionRequested) == .ok && st(.rtspConnected) != .ok {
            var causes: [String] = []
            if localBlocked || probeText.contains("EPERM") {
                causes.append("【高概率】iOS「本地网络」权限被拒绝，导致 CarPlay 无法访问 \(activeAddress):\(activePort)")
            }
            if iosVer.hasPrefix("16.") && cellUp {
                causes.append("【iOS 16 常见】连接无网仪表热点时仅显示 5G 不显示 Wi-Fi 图标（pdp_ip 与 en0 并存），部分 iOS 16 会把 CarPlay 握手流量误路由到蜂窝接口")
            }
            if ssid.contains(" ") || ssid.contains("\u{3000}") {
                causes.append("【SSID 含空格】当前填写热点名「\(ssid)」含空格，0x4301 会下发错误名称")
            } else {
                causes.append("0x4301 已发（SSID=「\(ssid)」），但系统未连入 RTSP。常见原因：热点名/密码(KY_xxxx 常非默认 12345678，请核对仪表屏幕密码)/信道(2.4G 仪表可试 ch=1/6/11)不匹配，或 iOS 设置 → CarPlay 存在旧配对缓存")
            }
            if hotspotText.contains("不一致") {
                causes.append(hotspotText)
            }
            if !bonjourText.isEmpty && !bonjourText.contains("add(") {
                causes.append("Bonjour 注册状态异常：\(bonjourText)")
            }

            return DiagnosisReport(
                severity: .error,
                headline: "卡在最后一步：0x4301 已发送，但未收到本机 RTSP 控制连接（45s 超时）",
                stageSummary: strip,
                likelyCauses: causes,
                suggestions: [
                    "1）核对热点密码与频段：KY_xxxx 等亿联仪表密码通常不是 12345678（请以仪表屏幕显示为准），2.4GHz 热点可在 Wi-Fi 预设中切换信道 1/6/11（新版 0x4301 重试也会自动跨频段探测）",
                    "2）前往 iPhone 设置 → 隐私与安全性 → 本地网络 → 确认「摩投」开关已开启（若列表里没有，尝试重启手机）",
                    "3）对比测试：暂时打开「飞行模式」→ 只开 Wi-Fi 连仪表 → 点启动！若此法能连上，即可确认是 5G/Wi-Fi 双卡路由冲突所致",
                    "4）前往 设置 → 通用 → CarPlay 车载，删除旧车机记录；在仪表 Wi-Fi 设置中对热点点「忽略此网络」重输密码后再试"
                ]
            )
        }

        if st(.rtspConnected) == .ok && st(.rtspVerified) != .ok {
            return DiagnosisReport(
                severity: .error,
                headline: "已收到 RTSP 控制连接，但在 Pair / Auth 校验失败",
                stageSummary: strip,
                likelyCauses: ["最后执行步骤：\(rtspText.isEmpty ? errText : rtspText)"],
                suggestions: ["请前往 设置 → 通用 → CarPlay 车载 删除「摩投」配对记录后重试，并导出日志。"]
            )
        }

        if st(.rtspVerified) == .ok && st(.rtspRecord) != .ok {
            return DiagnosisReport(
                severity: .error,
                headline: "Pair-Verify 已通过，但 iOS 随即关闭了控制连接（未进入 RECORD）",
                stageSummary: strip,
                likelyCauses: [
                    "iOS CarPlay 配对缓存状态异常或先前并发会话残留，导致系统在 Pair-Verify 认出设备后主动挂断 (\(rtspText.isEmpty ? "EOF" : rtspText))",
                    "部分情况下是旧车机配对记录（CRPairedVehicleManager）失效"
                ],
                suggestions: [
                    "前往 iPhone 设置 → 通用 → CarPlay 车载 → 摩投 → 点击「忽略此车」",
                    "重新打开摩投再试；若仍异常，点击下方「本机环境自检」并导出日志"
                ]
            )
        }

        if st(.rtspRecord) == .ok && st(.videoFirstFrame) != .ok {
            return DiagnosisReport(
                severity: .warning,
                headline: "RTSP RECORD 已就绪，但未收到 CarPlay 首帧视频",
                stageSummary: strip,
                likelyCauses: ["CarPlay 视频流（UDP/TCP 媒体通道）被阻断或分辨率参数被车机端拒绝"],
                suggestions: ["请导出日志确认媒体端口分配，或暂时切换 1280×560 标准图标测试。"]
            )
        }

        return DiagnosisReport(
            severity: .warning,
            headline: st(.wifiReady) == .ok ? "尚未启动会话或正在握手中" : "尚未连入仪表 Wi-Fi，可先点击「本机环境自检」",
            stageSummary: strip,
            likelyCauses: [
                accSummary.isEmpty ? "点击「本机环境自检」可立即检查 CoreAccessories、本地网络与网卡状态" : "CoreAcc: \(accSummary)",
                lastNWPathSummary.isEmpty ? "建议先在手机控制中心或 Wi-Fi 设置连入仪表热点后再启动 CarPlay" : lastNWPathSummary
            ],
            suggestions: ["若 iOS 16 无法连接，启动一次失败（等待提示后）再点「导出」将报告发给作者定位！"]
        )
    }

    // MARK: - Export Report

    func buildExportReport() -> String {
        let diag = analyze()
        lock.lock()
        let linesSnapshot = logLines
        let tailSnapshot = previousSessionTail
        let acc = lastCoreAccSummary.isEmpty ? DirectAccessoryTransport.probeEnvironmentSummary() : lastCoreAccSummary
        let ifaces = lastNetworkSnapshot.isEmpty ? Self.networkInterfacesSnapshot() : lastNetworkSnapshot
        let nwPath = lastNWPathSummary
        let probe = lastLocalProbeResult
        let hotspot = lastHotspotCheckResult
        let preset = activePresetTitle
        let ssid = activeSSID
        let pwd = activePasswordSummary
        let ch = activeChannel
        let addr = activeAddress
        let port = activePort
        let t0 = transport0Value
        let t1 = transport1Value
        let milestoneRows = DiagnosticMilestone.allCases.map { key -> String in
            let s = milestones[key] ?? DiagnosticMilestoneState()
            let t = s.elapsedSeconds.map { String(format: "+%.2fs", $0) } ?? "--"
            let n = s.note.isEmpty ? "" : " | \(s.note)"
            return "  \(s.status.rawValue) \(key.rawValue.padding(toLength: 8, withPad: " ", startingAt: 0)) (\(t))\(n)"
        }.joined(separator: "\n")
        lock.unlock()

        var out: [String] = []
        out.append("================ 摩投 (MoTou) iOS 诊断报告 ================")
        out.append("导出时间: \(ISO8601DateFormatter().string(from: Date()))")
        out.append("设备环境: \(deviceSummary())")
        out.append("CoreAcc : \(acc)")
        out.append("当前网卡: \(ifaces)")
        if !nwPath.isEmpty { out.append("NWPath  : \(nwPath)") }
        if !probe.isEmpty { out.append("本地网络: \(probe)") }
        if !hotspot.isEmpty { out.append("SSID核验: \(hotspot)") }
        if !preset.isEmpty {
            out.append("会话参数: 预设=\(preset) | 热点=「\(ssid)」(\(pwd), ch=\(ch)) | 监听=\(addr):\(port) | 4300=(t0=\(t0.map(String.init) ?? "-"), t1=\(t1.map(String.init) ?? "-"))")
        }
        out.append("")
        out.append("---------------- 阶段里程碑 ----------------")
        out.append(milestoneRows)
        out.append("")
        out.append("---------------- 自动诊断结论 ----------------")
        out.append("结论: \(diag.headline)")
        out.append("可能原因:")
        diag.likelyCauses.forEach { out.append("  • \($0)") }
        out.append("排查建议:")
        diag.suggestions.forEach { out.append("  • \($0)") }
        out.append("")
        out.append("---------------- 详细运行日志 (\(linesSnapshot.count) 条) ----------------")
        if linesSnapshot.isEmpty {
            out.append("(暂无本轮运行日志，请先点击一次「启动无线 CarPlay」或「本机环境自检」)")
        } else {
            out.append(contentsOf: linesSnapshot)
        }
        if !tailSnapshot.isEmpty {
            out.append("")
            out.append("---------------- 上次运行残留尾部日志 ----------------")
            out.append(tailSnapshot)
        }
        out.append("==========================================================")
        return out.joined(separator: "\n")
    }

    func writeExportFile() throws -> URL {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyyMMdd-HHmmss"
        let filename = "MoTou-iOS-Diag-\(formatter.string(from: Date())).txt"
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(filename)
        try buildExportReport().write(to: url, atomically: true, encoding: .utf8)
        return url
    }

    // MARK: - Helpers

    private func currentElapsedLocked() -> Double? {
        guard let start = sessionStartUptime else { return nil }
        return max(0, Double(DispatchTime.now().uptimeNanoseconds - start.uptimeNanoseconds) / 1_000_000_000.0)
    }

    private func deviceSummary() -> String {
        let bundle = Bundle.main
        let ver = (bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) ?? "?"
        let build = (bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String) ?? "?"
        let bid = bundle.bundleIdentifier ?? "?"
        let containerTag = Self.isLiveContainerEnvironment() ? "LiveContainer=YES" : "LiveContainer=NO"
        return "\(Self.deviceMachine()) | iOS \(UIDevice.current.systemVersion) (\(Self.osBuildVersion())) | MoTou \(ver)(\(build)) | bundle=\(bid) | \(containerTag)"
    }

    static func deviceMachine() -> String {
        var sys = utsname()
        uname(&sys)
        return withUnsafeBytes(of: &sys.machine) {
            String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self)
        }
    }

    static func osBuildVersion() -> String {
        var size = 0
        sysctlbyname("kern.osversion", nil, &size, nil, 0)
        guard size > 0 else { return "?" }
        var buf = [CChar](repeating: 0, count: size)
        guard sysctlbyname("kern.osversion", &buf, &size, nil, 0) == 0 else { return "?" }
        return String(cString: buf)
    }

    static func isLiveContainerEnvironment() -> Bool {
        let path = Bundle.main.bundlePath.lowercased()
        let bid = (Bundle.main.bundleIdentifier ?? "").lowercased()
        return path.contains("livecontainer") || bid.contains("livecontainer")
    }

    static func ipv4ForInterface(_ name: String) -> String? {
        var pointer: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&pointer) == 0, let first = pointer else { return nil }
        defer { freeifaddrs(first) }
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let current = cursor {
            defer { cursor = current.pointee.ifa_next }
            guard let addr = current.pointee.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET),
                  let ifName = current.pointee.ifa_name else { continue }
            if String(cString: ifName) == name {
                var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                    return String(cString: host)
                }
            }
        }
        return nil
    }

    static func hasCellularUpAlongsideWiFi(snapshot: String? = nil) -> Bool {
        let text = snapshot ?? networkInterfacesSnapshot()
        return text.contains("en0=") && text.contains("pdp_ip")
    }

    static func networkInterfacesSnapshot() -> String {
        var pointer: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&pointer) == 0, let first = pointer else { return "getifaddrs失败" }
        defer { freeifaddrs(first) }
        var items: [String] = []
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let current = cursor {
            defer { cursor = current.pointee.ifa_next }
            guard let addr = current.pointee.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET),
                  let namePtr = current.pointee.ifa_name else { continue }
            let name = String(cString: namePtr)
            let flags = Int32(current.pointee.ifa_flags)
            guard (flags & IFF_UP) != 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let ip: String
            if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                ip = String(cString: host)
            } else {
                ip = "?"
            }
            var flagTags: [String] = []
            if (flags & IFF_RUNNING) != 0 { flagTags.append("RUN") }
            if (flags & IFF_MULTICAST) != 0 { flagTags.append("MCAST") }
            if (flags & IFF_POINTOPOINT) != 0 { flagTags.append("P2P") }
            if (flags & IFF_LOOPBACK) != 0 { flagTags.append("LO") }
            items.append("\(name)=\(ip)[\(flagTags.joined(separator: ","))]")
        }
        return items.isEmpty ? "无活跃IPv4接口" : items.joined(separator: " ")
    }
}
