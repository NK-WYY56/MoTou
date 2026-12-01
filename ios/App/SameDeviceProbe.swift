import Foundation

/// Main-queue session for the direct accessory transport.
final class SameDeviceProbe {
    private let transport = DirectAccessoryTransport()
    private var parser = IAP2Parser()
    private var generation = UUID()
    private var active = false
    private var linked = false
    private var authenticated = false
    private var identified = false
    private var sequence: UInt8 = 0x10
    private var acknowledgement: UInt8 = 0
    private var lastPayloadSequence: UInt8?
    private var session: UInt8 = 1
    private var identity: AccessoryIdentity?
    private var configuration: ReceiverConfiguration?
    private var messageBytes = Data()
    private var requested = false
    private var controlConnected = false
    private var expectsLocalControl = true
    var onLog: ((String) -> Void)?
    var onFinished: ((String) -> Void)?
    var onStage: ((String) -> Void)?

    func start(configuration: ReceiverConfiguration, identity: AccessoryIdentity, expectsLocalControl: Bool = true) {
        stop(); active = true; self.identity = identity; self.configuration = configuration
        self.expectsLocalControl = expectsLocalControl
        let run = generation
        transport.onData = { [weak self] data in self?.receive(data) }
        transport.onDiagnostic = { [weak self] message in
            SiqiDiagnosticLogger.shared.record(message, category: "COREACC")
            self?.onLog?("[CoreAcc] \(message)")
        }
        do {
            // Use transport type 2 for a Wi-Fi accessory connection.
            try transport.start(withIdentifier: configuration.deviceID, transportType: 2)
            SiqiDiagnosticLogger.shared.mark(.coreAccReady, status: .ok, note: "type=2 ep已发布")
            stage(CWL("已创建本机配件端点（传输类型 2），正在建立 iAP2"))
            try transport.send(IAP2Packet.presence)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                guard let self, self.active, self.generation == run else { return }
                do {
                    let syn = IAP2Packet(control: 0x80, sequence: self.sequence, acknowledgement: 0, session: 0,
                        payload: Data([1, 5, 8, 0, 7, 0xd0, 0, 0xfa, 3, 3, 1, 0, 1]))
                    try self.transport.send(syn.encoded())
                } catch {
                    SiqiDiagnosticLogger.shared.mark(.iap2Syn, status: .fail, note: error.localizedDescription)
                    self.finish(CWL("本机传输写入失败：{1}", [String(describing: error.localizedDescription)]))
                }
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 20) { [weak self] in
                guard let self, self.active, self.generation == run, !self.requested else { return }
                self.onLog?("诊断快照(20s超时): 网卡=\(SiqiDiagnosticLogger.networkInterfacesSnapshot())")
                self.onLog?("诊断结论: \(SiqiDiagnosticLogger.shared.analyze().headline)")
                self.finish(CWL("会话启动超时（链路={1}，认证={2}，识别={3}）", [String(describing: self.linked), String(describing: self.authenticated), String(describing: self.identified)]))
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 45) { [weak self] in
                guard let self, self.active, self.generation == run, self.expectsLocalControl, !self.controlConnected else { return }
                self.onLog?("诊断快照(45s超时): 网卡=\(SiqiDiagnosticLogger.networkInterfacesSnapshot())")
                self.onLog?("诊断结论: \(SiqiDiagnosticLogger.shared.analyze().headline)")
                self.finish(CWL("未收到 CarPlay 控制连接，请检查 Wi-Fi 名称和密码后重试。兼容信道通常可保持默认值。"))
            }
        } catch {
            SiqiDiagnosticLogger.shared.mark(.coreAccReady, status: .fail, note: error.localizedDescription)
            finish(CWL("本机传输失败：{1}", [String(describing: error.localizedDescription)]))
        }
    }
    func stop() {
        active = false; generation = UUID(); transport.stop(); transport.onData = nil; transport.onDiagnostic = nil; parser = IAP2Parser()
        identity = nil; configuration = nil; messageBytes = Data(); sequence = 0x10; acknowledgement = 0
        session = 1; lastPayloadSequence = nil; linked = false; authenticated = false; identified = false; requested = false; controlConnected = false
    }
    func didConnectControl() {
        guard active else { return }
        controlConnected = true
        SiqiDiagnosticLogger.shared.mark(.rtspConnected, status: .ok, note: "控制连接到达")
        stage(CWL("CarPlay 控制连接已建立，正在协商会话"))
    }
    static func retryChannels(primary: UInt8) -> [UInt8] {
        if primary >= 36 {
            return [primary, 6, 1, 11]
        }
        var out: [UInt8] = [primary, 36]
        for ch: UInt8 in [6, 1, 11] where ch != primary {
            out.append(ch)
        }
        return Array(out.prefix(4))
    }

    private func requestSession(_ configuration: ReceiverConfiguration, retryIndex: Int = 0, channelOverride: UInt8? = nil) throws {
        let channel = channelOverride ?? configuration.wifiChannel
        let wifi = try AccessoryMessages.WiFi(
            ssid: configuration.ssid,
            password: configuration.password,
            channel: channel
        )
        let pwdMode = configuration.password.isEmpty ? "open" : "len=\(configuration.password.utf8.count)"
        let hasSpace = configuration.ssid.contains(" ") || configuration.ssid.contains("\u{3000}")
        onLog?("0x4301 参数(#\(retryIndex + 1)): addr=\(configuration.address):\(configuration.port) ssid=「\(configuration.ssid)」(bytes=\(configuration.ssid.utf8.count), space=\(hasSpace)) pwd=\(pwdMode) ch=\(channel)")
        try send(AccessoryMessages.startSession(address: configuration.address, port: configuration.port,
            deviceID: configuration.deviceID, wifi: wifi))
        SiqiDiagnosticLogger.shared.mark(.sessionRequested, status: .ok, note: "\(configuration.address):\(configuration.port) #\(retryIndex + 1) ch=\(channel)")
    }
    private func stage(_ message: String) { onLog?(message); onStage?(message) }
    private func finish(_ message: String) { onLog?(message); stop(); onFinished?(message) }
    private func ack() throws {
        try transport.send(IAP2Packet(control: 0x40, sequence: sequence, acknowledgement: acknowledgement, session: 0).encoded())
    }
    private func send(_ message: IAP2Message) throws {
        sequence &+= 1
        try transport.send(IAP2Packet(control: 0x40, sequence: sequence, acknowledgement: acknowledgement,
            session: session, payload: message.encoded()).encoded())
        onLog?(String(format: CWL("发送 iAP2 消息 0x%04X"), message.id))
    }
    private func hexString(_ data: Data, limit: Int = 64) -> String {
        let prefix = data.prefix(limit).map { String(format: "%02X", $0) }.joined()
        return data.count > limit ? "\(prefix)...(\(data.count)B)" : prefix
    }
    private func receive(_ data: Data) {
        guard active else { return }
        do {
            for event in try parser.append(data) {
                switch event {
                case .presence:
                    SiqiDiagnosticLogger.shared.mark(.iap2Presence, status: .ok, note: "presence响应")
                    onLog?(CWL("本机 iOS 服务已响应 iAP2 在线探测"))
                case .packet(let packet):
                    acknowledgement = packet.sequence
                    if packet.control & 0x20 != 0 {
                        SiqiDiagnosticLogger.shared.mark(.iap2Syn, status: .fail, note: "RST(0x20)复位链路")
                        throw ProtocolError.malformed(CWL("iOS 重置了 iAP2 链路"))
                    }
                    if packet.control & 0x80 != 0 {
                        guard packet.payload.count >= 13 else { throw ProtocolError.malformed(CWL("iAP2 SYN 长度不足")) }
                        session = packet.payload[packet.payload.startIndex + 10]
                        linked = true; try ack()
                        SiqiDiagnosticLogger.shared.mark(.iap2Syn, status: .ok, note: "session=\(session)")
                        onLog?("iAP2 SYN 详情: session=\(session) len=\(packet.payload.count) hex=\(hexString(packet.payload))")
                        stage(CWL("本机 iAP2 链路已连接，正在等待配件认证"))
                        continue
                    }
                    guard linked, packet.session == session, !packet.payload.isEmpty else { continue }
                    try ack()
                    if lastPayloadSequence == packet.sequence { continue }
                    lastPayloadSequence = packet.sequence
                    guard messageBytes.count + packet.payload.count <= 65535 else { throw ProtocolError.limitExceeded(CWL("iAP2 控制消息重组")) }
                    messageBytes.append(packet.payload)
                    while messageBytes.count >= 6 {
                        let count = Int(messageBytes[messageBytes.startIndex + 2]) * 256 + Int(messageBytes[messageBytes.startIndex + 3])
                        guard count >= 6 else { throw ProtocolError.malformed(CWL("控制消息长度")) }
                        guard messageBytes.count >= count else { break }
                        let message = try IAP2Message.parse(Data(messageBytes.prefix(count)))
                        messageBytes = Data(messageBytes.dropFirst(count))
                        try handle(message)
                        if !active { return }
                    }
                }
            }
        } catch {
            SiqiDiagnosticLogger.shared.record("iAP2 接收解析失败: \(error.localizedDescription)", category: "IAP2")
            finish(CWL("本机配件会话失败：{1}", [String(describing: error.localizedDescription)]))
        }
    }
    private func handle(_ message: IAP2Message) throws {
        guard let identity, let configuration else { return }
        onLog?(String(format: CWL("收到 iAP2 消息 0x%04X"), message.id))
        switch message.id {
        case 0xaa00:
            try send(IAP2Message(id: 0xaa01, parameters: [IAP2Parameter(id: 0, value: identity.certificateChain)]))
        case 0xaa02:
            guard let challenge = message.parameters.first(where: { $0.id == 0 })?.value else { throw ProtocolError.malformed(CWL("缺少认证挑战")) }
            try send(IAP2Message(id: 0xaa03, parameters: [IAP2Parameter(id: 0, value: identity.sign(challenge: challenge))]))
        case 0xaa04:
            let detail = message.parameters.map { String(format: "%04X:%@", $0.id, hexString($0.value, limit: 32)) }.joined(separator: ",")
            SiqiDiagnosticLogger.shared.mark(.mfiAuth, status: .fail, note: detail.isEmpty ? "0xAA04" : detail)
            onLog?("0xAA04 拒绝细节: \(detail)")
            finish(CWL("iOS 拒绝了配件认证（0xAA04）"))
        case 0xaa05:
            authenticated = true
            SiqiDiagnosticLogger.shared.mark(.mfiAuth, status: .ok, note: "0xAA05")
            stage(CWL("iOS 已接受配件认证"))
        case 0x1d00:
            let idMsg = try AccessoryMessages.identification(name: configuration.name, deviceID: configuration.deviceID)
            onLog?("发送 0x1D01 识别参数: params=\(idMsg.parameters.count) deviceID=\(configuration.deviceID) name=\(configuration.name)")
            try send(idMsg)
        case 0x1d02:
            identified = true
            SiqiDiagnosticLogger.shared.mark(.iap2Identify, status: .ok, note: "0x1D02")
            stage(CWL("iOS 已接受配件识别，正在等待 CarPlay 可用通知"))
        case 0x1d03:
            let rejected = message.parameters.map { String(format: "%04X:%@", $0.id, hexString($0.value, limit: 64)) }.joined(separator: ",")
            SiqiDiagnosticLogger.shared.mark(.iap2Identify, status: .fail, note: rejected)
            finish(CWL("iOS 拒绝了配件识别（0x1D03）：{1}", [String(describing: rejected)]))
        case 0x4300:
            guard authenticated, identified else { throw ProtocolError.malformed(CWL("认证或识别完成前收到 CarPlay 可用通知")) }
            var t0: UInt8?
            var t1: UInt8?
            var groupDetails: [String] = []
            for group in message.parameters {
                let nested = try IAP2Parameter.parse(group.value)
                let nestedDesc = nested.map { p in
                    "p\(p.id)=\(hexString(p.value, limit: 16))"
                }.joined(separator: ",")
                groupDetails.append("g\(group.id){\(nestedDesc)}")
                if let value = nested.first(where: { $0.id == 0 })?.value.first {
                    if group.id == 0 { t0 = value }
                    if group.id == 1 { t1 = value }
                    onLog?(CWL("CarPlay 可用传输 {1}：{2}", [String(describing: group.id), String(describing: value)]))
                }
            }
            onLog?("0x4300 原始分组: \(groupDetails.joined(separator: " "))")
            SiqiDiagnosticLogger.shared.setCarPlayAvailability(t0: t0, t1: t1)
            if controlConnected || (!expectsLocalControl && requested) { return }
            let channels = Self.retryChannels(primary: configuration.wifiChannel)
            try requestSession(configuration, retryIndex: 0, channelOverride: channels.first)
            if !requested && expectsLocalControl {
                let run = generation
                for (idx, delay) in [3.0, 6.0, 9.0].enumerated() {
                    let retryCh = channels[min(idx + 1, channels.count - 1)]
                    DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                        guard let self, self.active, self.generation == run, !self.controlConnected else { return }
                        do { try self.requestSession(configuration, retryIndex: idx + 1, channelOverride: retryCh) }
                        catch { self.finish(CWL("会话重试失败：{1}", [String(describing: error)])) }
                    }
                }
            }
            requested = true
            stage(expectsLocalControl
                ? CWL("已请求在 {1}:{2} 启动 CarPlay，会话正在等待 TCP 连接", [String(describing: configuration.address), String(describing: configuration.port)])
                : CWL("已向 {1}（{2}:{3}）请求 CarPlay。请保持此 App 运行并查看 iPad 画面。", [String(describing: configuration.name), String(describing: configuration.address), String(describing: configuration.port)]))
        default:
            let detail = message.parameters.map { String(format: "%04X(%dB)=%@", $0.id, $0.value.count, hexString($0.value, limit: 24)) }.joined(separator: " ")
            SiqiDiagnosticLogger.shared.recordUnhandledIAP2(id: message.id, detail: detail)
            onLog?(String(format: CWL("未处理的配件消息 0x%04X"), message.id) + (detail.isEmpty ? "" : " [\(detail)]"))
        }
    }
}
