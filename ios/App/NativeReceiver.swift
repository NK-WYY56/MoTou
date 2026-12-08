import Foundation
import Network
import CoreGraphics

/// 原生 CarPlay 接收与思骑仪表投屏调度核心（所有会话状态串行于内部 queue，UI 回调始终派发回主线程）。
final class NativeReceiver {
    private let queue = DispatchQueue(label: "MoTou.receiver")
    private var listener: NWListener?
    private var connections: [UUID: NWConnection] = [:]
    private var sessions: [UUID: SessionState] = [:]
    private var localInFlight = 0
    private var localSkipping = false
    private let maximumLocalInFlight = 12
    private var localVideoEnabled = true

    func setLocalVideoEnabled(_ enabled: Bool) {
        queue.async { [weak self] in
            self?.localVideoEnabled = enabled
            if !enabled { self?.localSkipping = false }
        }
    }

    private var keyframeWantedSince: DispatchTime?
    private var keyframeLastSent: DispatchTime?
    private var keyframeAttempts = 0
    private var keyframeReason = ""
    private var touchSlots = TouchSlots(count: CarPlayInfo.touchContacts)
    private var displaySize: (width: Int, height: Int)?
    private var nightMode: Bool?
    private var generation = UUID()
    private var airPlayIdentity: AirPlayCredentials?
    private let siqiKove = SiqiKoveOutput()
    private let koveJpeg = KoveJpegOutput()
    private let koveEasyConn = KoveEasyConnOutput()
    private let koveErya = KoveEryaOutput()
    private var activeOutputTransport: SiqiClusterTransport = .thinkerRide
    private var discoveryService: NetService?
    private var loggedFeedbackCount = 0
    private var reportedFirstFrame = false

    var onSiqiKoveState: ((String) -> Void)?
    var onSiqiSnapshot: ((SiqiClusterSnapshot) -> Void)?
    var onCarUIRequested: (() -> Void)?
    var onLog: ((String) -> Void)?
    var onListening: ((UInt16) -> Void)?
    var onControlConnected: (() -> Void)?
    var onControlEndedBeforeRecord: ((Bool) -> Void)?
    var onVideo: ((Data, VideoCodec) -> Void)?
    var onFailure: (() -> Void)?

    func start(configuration: ReceiverConfiguration, identity: AccessoryIdentity, advertise: Bool = true) {
        let listening = onListening
        queue.async { [weak self] in
            guard let self else { return }
            self.stopOnQueue()
            self.loggedFeedbackCount = 0
            self.reportedFirstFrame = false
            self.displaySize = (configuration.width, configuration.height)

            self.activeOutputTransport = configuration.siqiTransport
            if configuration.siqiKoveEnabled {
                switch configuration.siqiTransport {
                case .thinkerRide:
                    self.siqiKove.start(
                        videoMode: configuration.siqiKoveVideoMode,
                        streamWidth: configuration.siqiStreamWidth,
                        streamHeight: configuration.siqiStreamHeight,
                        viewportTop: configuration.viewportTopPixels,
                        viewportHeight: configuration.viewportHeightPixels,
                        overscanX: configuration.overscanX,
                        thinkerBLEEnabled: configuration.thinkerBLEEnabled,
                        thinkerBLEByteCat: configuration.thinkerBLEByteCat,
                        onState: { [weak self] in self?.onSiqiKoveState?($0) },
                        onSnapshot: { [weak self] in self?.onSiqiSnapshot?($0) },
                        onLog: { [weak self] in self?.log($0) },
                        requestKeyframe: { [weak self] in self?.requestKeyFrame(reason: "思骑仪表关键帧同步") }
                    )
                case .easyConn:
                    self.koveEasyConn.start(
                        targetIP: configuration.koveTargetIP,
                        streamWidth: configuration.siqiStreamWidth,
                        streamHeight: configuration.siqiStreamHeight,
                        viewportTop: configuration.viewportTopPixels,
                        viewportHeight: configuration.viewportHeightPixels,
                        lockCustomResolution: configuration.customResolutionOverride,
                        aspectFit: false,
                        onState: { [weak self] in self?.onSiqiKoveState?($0) },
                        onSnapshot: { [weak self] in self?.onSiqiSnapshot?($0) },
                        onLog: { [weak self] in self?.log($0) },
                        requestKeyframe: { [weak self] in self?.requestKeyFrame(reason: "亿联仪表关键帧同步") }
                    )
                case .yunmo:
                    self.koveJpeg.start(
                        transport: configuration.siqiTransport,
                        targetIP: configuration.koveTargetIP,
                        eryaVideoPort: configuration.eryaVideoPort,
                        eryaControlPort: configuration.eryaControlPort,
                        streamWidth: configuration.siqiStreamWidth,
                        streamHeight: configuration.siqiStreamHeight,
                        viewportTop: configuration.viewportTopPixels,
                        viewportHeight: configuration.viewportHeightPixels,
                        lockCustomResolution: configuration.customResolutionOverride,
                        onState: { [weak self] in self?.onSiqiKoveState?($0) },
                        onSnapshot: { [weak self] in self?.onSiqiSnapshot?($0) },
                        onLog: { [weak self] in self?.log($0) },
                        requestKeyframe: { [weak self] in self?.requestKeyFrame(reason: "625X 仪表关键帧同步") }
                    )
                case .erya:
                    self.koveErya.start(
                        targetIP: configuration.koveTargetIP,
                        videoPort: configuration.eryaVideoPort,
                        controlPort: configuration.eryaControlPort,
                        useTcpControl: configuration.eryaUseTcpControl,
                        useTcpVideo: configuration.eryaUseTcpVideo,
                        streamWidth: configuration.siqiStreamWidth,
                        streamHeight: configuration.siqiStreamHeight,
                        viewportTop: configuration.viewportTopPixels,
                        viewportHeight: configuration.viewportHeightPixels,
                        lockCustomResolution: configuration.customResolutionOverride,
                        aspectFit: false,
                        onState: { [weak self] in self?.onSiqiKoveState?($0) },
                        onSnapshot: { [weak self] in self?.onSiqiSnapshot?($0) },
                        onLog: { [weak self] in self?.log($0) },
                        requestKeyframe: { [weak self] in self?.requestKeyFrame(reason: "尔雅仪表关键帧同步") }
                    )
                }
            }

            do { self.airPlayIdentity = advertise ? try AirPlayCredentials() : nil }
            catch { self.fail("AirPlay 身份创建失败：\(error.localizedDescription)"); return }

            if configuration.audioEnabled {
                do {
                    for bits: UInt64 in [0x10000000, 0x20000000, 0x40000000] {
                        let format = try ReceiverAudioFormat(bits: bits)
                        _ = try NativeAudioDecoder(format: format)
                        _ = try NativeOpusEncoder(rate: format.sampleRate)
                    }
                } catch {
                    self.fail("无线音频编解码器不可用：\(error.localizedDescription)")
                    return
                }
            }

            if configuration.disableSafeAreaSquareCorners {
                self.log("请求 CarPlay \(configuration.width)×\(configuration.height) @ \(configuration.maxFPS) FPS（直角无圆角黑边，视口 y=\(configuration.viewportTopPixels)/h=\(configuration.viewportHeightPixels)，物理宽 \(configuration.widthPhysicalMM)mm）")
            } else {
                self.log("请求 CarPlay \(configuration.width)×\(configuration.height) @ \(configuration.maxFPS) FPS（安全区 上\(configuration.safeAreaTopPixels)/下\(configuration.safeAreaBottomPixels)，物理宽 \(configuration.widthPhysicalMM)mm）")
            }
            self.listen(configuration: configuration, identity: identity, port: configuration.port, onReady: listening)
        }
    }

    func forceSiqiKeyframe() {
        queue.async { [weak self] in
            guard let self else { return }
            switch self.activeOutputTransport {
            case .thinkerRide:
                self.siqiKove.forceKeyframe()
            case .easyConn:
                self.koveEasyConn.forceKeyframe()
            case .yunmo:
                self.koveJpeg.forceKeyframe()
            case .erya:
                self.koveErya.forceKeyframe()
            }
            self.requestKeyFrameOnQueue(reason: "手动刷新仪表画面")
        }
    }

    func hintEasyConnDashIP(_ ip: String) {
        queue.async { [weak self] in
            self?.koveEasyConn.hintDashIP(ip)
        }
    }

    func hintEryaEndpoint(ip: String, videoPort: UInt16?, controlPort: UInt16?, useTcpControl: Bool?, useTcpVideo: Bool?) {
        queue.async { [weak self] in
            self?.koveErya.hintEndpoint(ip: ip, videoPort: videoPort, controlPort: controlPort,
                                         useTcpControl: useTcpControl, useTcpVideo: useTcpVideo)
        }
    }

    private func listen(configuration: ReceiverConfiguration, identity: AccessoryIdentity, port: UInt16?, onReady: ((UInt16) -> Void)?) {
        let generation = self.generation
        do {
            let candidate = try NWListener(using: .tcp, on: port.flatMap(NWEndpoint.Port.init(rawValue:)) ?? .any)
            var readyNotified = false
            var boundPort: UInt16?
            var bonjourAdded = false
            let notifyReadyOnce: () -> Void = { [weak self, weak candidate] in
                guard let self, let candidate, self.generation == generation, self.listener === candidate,
                      !readyNotified, let actualPort = boundPort else { return }
                readyNotified = true
                let advertiseDiscovery = self.airPlayIdentity != nil
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    if advertiseDiscovery {
                        let service = NetService(domain: "local.", type: ReceiverConfiguration.discoveryType,
                            name: configuration.name, port: Int32(actualPort))
                        service.setTXTRecord(NetService.data(fromTXTRecord: [
                            "app": Data("MoTou".utf8), "deviceid": Data(configuration.deviceID.utf8)]))
                        self.discoveryService?.stop(); self.discoveryService = service; service.publish()
                    }
                    onReady?(actualPort)
                }
            }
            if let airPlayIdentity {
                let features = CarPlayInfo.features(audio: configuration.audioEnabled)
                let txt: [String: String] = ["deviceid": configuration.deviceID,
                    "features": String(format: "0x%x,0x%x", UInt32(truncatingIfNeeded: features), UInt32(truncatingIfNeeded: features >> 32)),
                    "flags": "0x4", "model": "TDSCarKit1,1", "srcvers": "509.11", "protovers": "1.1",
                    "pi": airPlayIdentity.identifier, "pk": airPlayIdentity.signingKey.publicKey.rawRepresentation.map { String(format: "%02x", $0) }.joined()]
                candidate.service = NWListener.Service(name: configuration.name, type: "_airplay._tcp", txtRecord: NWTXTRecord(txt))
                log("注册 Bonjour _airplay._tcp: name=\(configuration.name) deviceid=\(configuration.deviceID) features=\(txt["features"] ?? "") flags=0x4")
                candidate.serviceRegistrationUpdateHandler = { [weak self, weak candidate] change in
                    let desc = "\(change)"
                    let isAdded = desc.contains("add(")
                    let isRemoved = desc.contains("remove(")
                    SiqiDiagnosticLogger.shared.setBonjourState(desc, ready: isAdded ? true : nil, failed: isRemoved)
                    self?.log("Bonjour 注册状态：\(desc)")
                    if isAdded, let self, let candidate, self.generation == generation, self.listener === candidate {
                        bonjourAdded = true
                        notifyReadyOnce()
                    }
                }
            }
            listener = candidate
            candidate.stateUpdateHandler = { [weak self, weak candidate] state in
                guard let self, let candidate, self.generation == generation, self.listener === candidate else { return }
                switch state {
                case .setup:
                    self.log("RTSP 监听器初始化中")
                case .waiting(let error):
                    let errDesc = "\(error)"
                    SiqiDiagnosticLogger.shared.setBonjourState("监听器waiting: \(errDesc)", ready: false)
                    self.log("RTSP 监听器等待网络（请检查本地网络权限或 Wi-Fi）：\(errDesc)")
                case .ready:
                    guard let actualPort = candidate.port?.rawValue else { self.fail("监听器未获得端口"); return }
                    SiqiDiagnosticLogger.shared.setListenerPort(actualPort)
                    self.log("原生 RTSP 监听器已在端口 \(actualPort) 就绪")
                    boundPort = actualPort
                    if self.airPlayIdentity == nil || bonjourAdded {
                        notifyReadyOnce()
                    } else {
                        self.queue.asyncAfter(deadline: .now() + 0.7) {
                            notifyReadyOnce()
                        }
                    }
                case .failed(let error):
                    if port != nil, case .posix(.EADDRINUSE) = error {
                        self.log("端口 \(port!) 已被占用，正在申请可用端口")
                        candidate.cancel(); self.listener = nil
                        self.listen(configuration: configuration, identity: identity, port: nil, onReady: onReady)
                    } else {
                        SiqiDiagnosticLogger.shared.setBonjourState("监听器失败: \(error)", ready: false, failed: true)
                        self.fail("监听器失败：\(error.localizedDescription)")
                    }
                default: break
                }
            }
            candidate.newConnectionHandler = { [weak self, weak candidate] connection in
                guard let self, self.generation == generation, self.listener === candidate,
                      self.connections.count < 8 else { connection.cancel(); return }
                let id = UUID(); self.connections[id] = connection
                let state = SessionState(credentials: self.airPlayIdentity)
                self.sessions[id] = state
                var peerDesc = "unknown"
                if case .hostPort(let host, let remotePort) = connection.endpoint {
                    state.peerAddress = "\(host)"
                    peerDesc = "\(host):\(remotePort)"
                }
                self.log("收到新 TCP 连接来自 \(peerDesc)（当前并发连接 \(self.connections.count)）")
                connection.stateUpdateHandler = { [weak self, weak connection] update in
                    guard let self, let connection else { return }
                    switch update {
                    case .waiting(let error):
                        self.log("TCP 控制连接等待 (\(peerDesc))：\(error)")
                    case .ready:
                        self.log("收到本机 CarPlay 控制连接 (\(peerDesc))")
                        SiqiDiagnosticLogger.shared.mark(.rtspConnected, status: .ok, note: peerDesc)
                        DispatchQueue.main.async { [weak self] in self?.onControlConnected?() }
                        self.receive(connection, id: id, state: state, configuration: configuration, identity: identity)
                    case .failed(let error):
                        self.log("TCP 控制连接失败 (\(peerDesc))：\(error.localizedDescription)")
                        state.media?.stop(); self.sessions.removeValue(forKey: id); self.connections.removeValue(forKey: id)
                    case .cancelled:
                        state.media?.stop(); self.sessions.removeValue(forKey: id); self.connections.removeValue(forKey: id)
                    default: break
                    }
                }
                connection.start(queue: self.queue)
            }
            candidate.start(queue: queue)
        } catch let error as NWError {
            if port != nil, case .posix(.EADDRINUSE) = error {
                log("端口 \(port!) 已被占用，正在申请可用端口")
                listen(configuration: configuration, identity: identity, port: nil, onReady: onReady)
            } else { fail("无法创建监听器：\(error.localizedDescription)") }
        } catch { fail("无法创建监听器：\(error)") }
    }

    private func fail(_ message: String) {
        log(message); stopOnQueue()
        DispatchQueue.main.async { [weak self] in self?.onFailure?() }
    }

    func stop() { queue.async { [weak self] in self?.stopOnQueue() } }

    private var activeMedia: CarPlayMediaSession? { sessions.values.first(where: { $0.media != nil })?.media }

    func touches(source: String, _ points: [TouchPoint]) {
        queue.async { [weak self] in
            guard let self, let size = self.displaySize else { return }
            let report = self.touchSlots.update(source: source, points: points)
            guard !report.isEmpty else { return }
            let contacts = report.map { entry in
                CarPlayInfo.TouchContact(slot: entry.slot,
                    x: UInt16(clamping: Int((min(max(entry.x, 0), 1) * Double(max(size.width - 1, 0))).rounded())),
                    y: UInt16(clamping: Int((min(max(entry.y, 0), 1) * Double(max(size.height - 1, 0))).rounded())),
                    down: entry.down)
            }
            self.activeMedia?.touch(contacts)
        }
    }

    func press(_ control: CarPlayControl) {
        queue.async { [weak self] in
            guard let self, let media = self.activeMedia else {
                self?.log("CarPlay 尚未连接，无法发送「\(control.title)」")
                return
            }
            let knobUp = CarPlayInfo.knobReport()
            switch control {
            case .home: media.pressHID(CarPlayInfo.HID.knob, CarPlayInfo.knobReport(home: true), release: knobUp)
            case .back: media.pressHID(CarPlayInfo.HID.knob, CarPlayInfo.knobReport(back: true), release: knobUp)
            case .select: media.pressHID(CarPlayInfo.HID.knob, CarPlayInfo.knobReport(select: true), release: knobUp)
            case .knobPrevious: media.pressHID(CarPlayInfo.HID.knob, CarPlayInfo.knobReport(wheel: -1), release: knobUp)
            case .knobNext: media.pressHID(CarPlayInfo.HID.knob, CarPlayInfo.knobReport(wheel: 1), release: knobUp)
            case .previous: media.pressHID(CarPlayInfo.HID.media, Data([CarPlayInfo.MediaKey.previous.rawValue]), release: Data([0]))
            case .playPause: media.pressHID(CarPlayInfo.HID.media, Data([CarPlayInfo.MediaKey.playPause.rawValue]), release: Data([0]))
            case .next: media.pressHID(CarPlayInfo.HID.media, Data([CarPlayInfo.MediaKey.next.rawValue]), release: Data([0]))
            case .siri: media.requestSiri()
            case .hookSwitch: media.pressHID(CarPlayInfo.HID.telephony, Data([CarPlayInfo.TelephonyKey.hookSwitch.rawValue]), release: Data([0]))
            }
        }
    }

    func setNightMode(_ night: Bool) {
        queue.async { [weak self] in
            guard let self, self.nightMode != night else { return }
            self.nightMode = night
            self.sessions.values.forEach { $0.media?.setNightMode(night) }
        }
    }

    func requestKeyFrame(reason: String) {
        queue.async { [weak self] in self?.requestKeyFrameOnQueue(reason: reason) }
    }

    private func requestKeyFrameOnQueue(reason: String) {
        let now = DispatchTime.now()
        if keyframeWantedSince == nil { keyframeWantedSince = now; keyframeAttempts = 0; keyframeReason = reason }
        if let last = keyframeLastSent, now.uptimeNanoseconds - last.uptimeNanoseconds < 250_000_000 { return }
        sendKeyFrameRequest()
    }

    private func sendKeyFrameRequest() {
        guard keyframeWantedSince != nil else { return }
        guard let media = sessions.values.first(where: { $0.media?.hasEventChannel == true })?.media else { return }
        keyframeAttempts += 1
        keyframeLastSent = .now()
        guard media.requestKeyFrame() else { return }
        if keyframeAttempts == 1 { log("已请求关键帧（\(keyframeReason)）") }
        guard keyframeAttempts < 8 else {
            keyframeWantedSince = nil; return
        }
        let run = generation
        queue.asyncAfter(deadline: .now() + 1) { [weak self] in
            guard let self, self.generation == run, self.keyframeWantedSince != nil else { return }
            self.sendKeyFrameRequest()
        }
    }

    private func keyframeArrived() {
        guard let since = keyframeWantedSince else { return }
        keyframeWantedSince = nil
        let ms = (DispatchTime.now().uptimeNanoseconds - since.uptimeNanoseconds) / 1_000_000
        log("关键帧已到达（\(ms) ms，\(keyframeAttempts) 次请求）")
    }

    private static func containsRandomAccess(_ accessUnit: Data, codec: VideoCodec) -> Bool {
        (try? AnnexB.units(in: accessUnit))?.contains { codec.isRandomAccess($0) } ?? false
    }

    private func stopOnQueue() {
        DispatchQueue.main.async { [weak self] in self?.discoveryService?.stop(); self?.discoveryService = nil }
        generation = UUID(); listener?.cancel(); listener = nil
        siqiKove.stop()
        koveEasyConn.stop()
        koveErya.stop()
        koveJpeg.stop()
        localSkipping = false; keyframeWantedSince = nil; keyframeLastSent = nil; keyframeAttempts = 0
        touchSlots.reset()
        for connection in connections.values { connection.cancel() }
        connections.removeAll()
        sessions.values.forEach { $0.media?.stop() }; sessions.removeAll()
    }

    private final class SessionState {
        var parser = RTSPParser()
        var authenticated = false
        var setup: PairSetup?
        var verify: PairVerify?
        var cipher: ControlCipher?
        var media: CarPlayMediaSession?
        var peerAddress = ""
        init(credentials: AirPlayCredentials?) {
            if let credentials {
                setup = PairSetup(identifier: credentials.identifier, signingKey: credentials.signingKey) {
                    try credentials.saveController($0, key: $1)
                }
                verify = PairVerify(identifier: credentials.identifier, signingKey: credentials.signingKey) {
                    try? credentials.controller($0)
                }
            }
        }
    }

    private func receive(_ connection: NWConnection, id: UUID, state: SessionState,
                         configuration: ReceiverConfiguration, identity: AccessoryIdentity) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 32768) { [weak self] data, _, complete, error in
            guard let self, self.connections[id] != nil else { return }
            do {
                if let data, !data.isEmpty {
                    var input = data
                    while true {
                        let plaintext = try state.cipher?.receive(input) ?? input
                        guard let request = try state.parser.append(plaintext, maximumRequests: 1).first else { break }
                        let response = try self.respond(request, state: state, configuration: configuration, identity: identity)
                        let encoded = response.encoded(for: request)
                        let wire = try state.cipher?.encrypt(encoded) ?? encoded
                        connection.send(content: wire, completion: .contentProcessed { [weak self] error in
                            if let error { self?.log("控制通道写入失败：\(error.localizedDescription)"); connection.cancel() }
                        })
                        input = Data()
                        if state.cipher == nil, let keys = state.verify?.keys {
                            state.cipher = ControlCipher(readKey: keys.read, writeKey: keys.write)
                            input = state.parser.takeBufferedData()
                            self.log("Pair-Verify 已通过，已启用加密控制")
                        }
                    }
                }
                if complete || error != nil {
                    if let error { self.log("RTSP 接收结束 error=\(error.localizedDescription)") }
                    else if complete { self.log("RTSP 对端已关闭连接 (EOF)") }
                    if state.media == nil {
                        let verified = (state.cipher != nil)
                        SiqiDiagnosticLogger.shared.setRTSPStep(verified ? "Pair-Verify 后对端关闭 (EOF)" : "验证前对端关闭 (EOF)", failed: true)
                        DispatchQueue.main.async { [weak self] in self?.onControlEndedBeforeRecord?(verified) }
                    }
                    connection.cancel(); self.connections.removeValue(forKey: id)
                }
                else { self.receive(connection, id: id, state: state, configuration: configuration, identity: identity) }
            } catch {
                SiqiDiagnosticLogger.shared.setRTSPStep("控制连接异常: \(error)", failed: true)
                self.log("控制连接被拒绝：\(error)"); connection.cancel(); self.connections.removeValue(forKey: id)
            }
        }
    }

    private func respond(_ request: RTSPRequest, state: SessionState, configuration: ReceiverConfiguration,
                         identity: AccessoryIdentity) throws -> RTSPResponse {
        let targetPath = request.target.components(separatedBy: "?")[0]
        let isFeedback = (request.method == "POST" && targetPath == "/feedback")
        if isFeedback {
            loggedFeedbackCount += 1
            if loggedFeedbackCount <= 2 {
                log("RTSP 请求: \(request.method) \(targetPath) body=\(request.body.count)B (后续同类心跳省略)")
            }
        } else {
            SiqiDiagnosticLogger.shared.setRTSPStep("\(request.method) \(targetPath)")
            log("RTSP 请求: \(request.method) \(targetPath) body=\(request.body.count)B")
        }
        switch (request.method, targetPath) {
        case ("OPTIONS", _): return RTSPResponse()
        case ("SET_PARAMETER", _): return RTSPResponse()
        case ("SETUP", _):
            guard state.cipher != nil, state.authenticated, let secret = state.verify?.mediaSecret else {
                throw ProtocolError.malformed("在配件会话通过验证前收到 SETUP")
            }
            if state.media == nil {
                let media = CarPlayMediaSession(queue: queue, secret: secret, peerAddress: state.peerAddress,
                                                audioEnabled: configuration.audioEnabled, hevc: configuration.videoCodec == .h265)
                media.onLog = { [weak self] in self?.log($0) }
                if let nightMode { media.setNightMode(nightMode) }
                media.onVideo = { [weak self] data, codec in
                    guard let self else { return }
                    if !self.reportedFirstFrame {
                        self.reportedFirstFrame = true
                        SiqiDiagnosticLogger.shared.mark(.videoFirstFrame, status: .ok, note: "\(data.count)B \(codec)")
                        self.log("已收到 CarPlay 首帧视频数据（\(data.count) 字节）")
                    }
                    let keyframe = Self.containsRandomAccess(data, codec: codec)
                    if keyframe { self.keyframeArrived() }
                    if configuration.siqiKoveEnabled {
                        switch configuration.siqiTransport {
                        case .thinkerRide:
                            self.siqiKove.append(data, codec: codec, keyframe: keyframe)
                        case .easyConn:
                            self.koveEasyConn.append(data, codec: codec, keyframe: keyframe)
                        case .yunmo:
                            self.koveJpeg.append(data, codec: codec, keyframe: keyframe)
                        case .erya:
                            self.koveErya.append(data, codec: codec, keyframe: keyframe)
                        }
                    }
                    guard self.localVideoEnabled else { return }
                    if self.localSkipping {
                        guard keyframe, self.localInFlight < self.maximumLocalInFlight / 2 else { return }
                        self.localSkipping = false
                    } else if self.localInFlight >= self.maximumLocalInFlight, !keyframe {
                        self.localSkipping = true
                        self.requestKeyFrameOnQueue(reason: "本机显示积压")
                        return
                    }
                    self.localInFlight += 1
                    DispatchQueue.main.async { [weak self] in
                        self?.onVideo?(data, codec)
                        self?.queue.async { [weak self] in
                            if let self { self.localInFlight = max(0, self.localInFlight - 1) }
                        }
                    }
                }
                state.media = media
            }
            let reply = try state.media!.setup(request.body)
            log("RTSP SETUP 响应成功 body=\(reply.count)B")
            return RTSPResponse(body: reply, contentType: "application/x-apple-binary-plist")
        case ("RECORD", _):
            guard state.media != nil else { throw ProtocolError.malformed("在 SETUP 前收到 RECORD") }
            SiqiDiagnosticLogger.shared.mark(.rtspRecord, status: .ok, note: "RECORD已接受")
            log("已接受 CarPlay RECORD，正在等待视频")
            return RTSPResponse()
        case ("POST", "/pair-setup"):
            guard state.cipher == nil, let setup = state.setup else { throw ProtocolError.malformed("pair-setup 不可用") }
            let body = try setup.handle(request.body)
            if setup.complete { log("Pair-Setup 已完成") }
            return RTSPResponse(body: body, contentType: "application/pairing+tlv8")
        case ("POST", "/pair-verify"):
            guard state.cipher == nil, let verify = state.verify else { throw ProtocolError.malformed("pair-verify 不可用") }
            let body = try verify.handle(request.body)
            if state.verify?.keys != nil {
                SiqiDiagnosticLogger.shared.mark(.rtspVerified, status: .ok, note: "Pair-Verify")
            }
            return RTSPResponse(body: body, contentType: "application/pairing+tlv8")
        case ("GET", "/info"), ("POST", "/info"):
            let info = CarPlayInfo.build(configuration)
            return RTSPResponse(body: try PropertyListSerialization.data(fromPropertyList: info, format: .binary, options: 0),
                                contentType: "application/x-apple-binary-plist")
        case ("POST", "/auth-setup"):
            let body = try MFiSAP.respond(to: request.body, identity: identity)
            state.authenticated = true
            SiqiDiagnosticLogger.shared.mark(.rtspVerified, status: .warn, note: "MFiSAP响应已发送")
            log("已生成 MFiSAP 响应，等待 iPhone 确认")
            return RTSPResponse(body: body)
        case ("POST", "/feedback"):
            if let feedback = try state.media?.feedback() {
                return RTSPResponse(body: feedback, contentType: "application/x-apple-binary-plist")
            }
            return RTSPResponse()
        case ("POST", "/command"):
            guard state.cipher != nil else { throw ProtocolError.malformed("验证完成前收到 command") }
            if let command = try PropertyListSerialization.propertyList(from: request.body, format: nil) as? [String: Any] {
                let type = command["type"] as? String ?? "未知"
                if type == "requestUI" {
                    let url = (command["params"] as? [String: Any])?["url"] as? String
                    if url == nil || url?.hasPrefix("videoplayback") == false {
                        DispatchQueue.main.async { [weak self] in self?.onCarUIRequested?() }
                    }
                }
            }
            return RTSPResponse()
        case ("TEARDOWN", _):
            if try state.media?.teardown(request.body) == true {
                state.media = nil
                log("CarPlay 媒体会话已结束")
            }
            return RTSPResponse()
        default:
            return RTSPResponse(status: 501, reason: "Not Implemented")
        }
    }

    private func log(_ message: String) { DispatchQueue.main.async { [weak self] in self?.onLog?(message) } }
}
