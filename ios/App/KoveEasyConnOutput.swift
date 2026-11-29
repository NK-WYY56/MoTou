import Accelerate
import CoreImage
import Darwin
import Foundation
import ImageIO
import Security
import UIKit
import VideoToolbox

private final class KoveEasyConnDiscovery: NSObject, NetServiceBrowserDelegate, NetServiceDelegate {
    struct Endpoint {
        let address: String
        let port: UInt16
        let package: String
    }

    private let browser = NetServiceBrowser()
    private var services: [NetService] = []
    private var result: Endpoint?
    private let sem = DispatchSemaphore(value: 0)
    private let expectedIP: String?

    init(expectedIP: String?) {
        self.expectedIP = expectedIP
    }

    static func find(expectedIP: String?, timeout: TimeInterval = 2.5) -> Endpoint? {
        let finder = KoveEasyConnDiscovery(expectedIP: expectedIP)
        DispatchQueue.main.async {
            finder.browser.delegate = finder
            finder.browser.searchForServices(ofType: "_EasyConn._tcp.", inDomain: "local.")
        }
        _ = finder.sem.wait(timeout: .now() + timeout)
        var resolved: Endpoint?
        DispatchQueue.main.sync {
            resolved = finder.result
            finder.browser.stop()
            finder.browser.delegate = nil
            finder.services.forEach { $0.stop(); $0.delegate = nil }
            finder.services.removeAll()
        }
        return resolved
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        services.append(service)
        service.delegate = self
        service.resolve(withTimeout: 2.0)
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        guard result == nil, (1...65535).contains(sender.port) else { return }
        let txt = sender.txtRecordData().map(NetService.dictionary(fromTXTRecord:)) ?? [:]
        guard let pkgData = txt["packagename"],
              let pkg = String(data: pkgData, encoding: .utf8), !pkg.isEmpty else {
            return
        }
        for rawAddr in sender.addresses ?? [] {
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let ip: String? = rawAddr.withUnsafeBytes { raw in
                guard raw.count >= MemoryLayout<sockaddr_in>.size, let base = raw.baseAddress else { return nil }
                let sa = base.assumingMemoryBound(to: sockaddr.self)
                guard sa.pointee.sa_family == sa_family_t(AF_INET),
                      getnameinfo(sa, socklen_t(rawAddr.count), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else {
                    return nil
                }
                return String(cString: host)
            }
            guard let ip, !ip.hasPrefix("127."), expectedIP == nil || expectedIP == ip else { continue }
            result = Endpoint(address: ip, port: UInt16(sender.port), package: pkg)
            sem.signal()
            return
        }
    }
}

private struct KoveEasyConnIdentity {
    let key: SecKey
    let phoneID: String

    static func loadOrCreate() throws -> KoveEasyConnIdentity {
        let service = (Bundle.main.bundleIdentifier ?? "com.nkwyy56.motou") + ".easyconn.identity.v1"
        let baseQuery: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "identity"
        ]
        var lookup = baseQuery
        lookup[kSecReturnData as String] = true
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne
        var stored: CFTypeRef?
        let status = SecItemCopyMatching(lookup as CFDictionary, &stored)
        if status == errSecSuccess,
           let data = stored as? Data,
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: String],
           let phoneID = obj["phoneID"], UUID(uuidString: phoneID) != nil,
           let b64 = obj["key"], let keyData = Data(base64Encoded: b64) {
            var cfErr: Unmanaged<CFError>?
            if let key = SecKeyCreateWithData(
                keyData as CFData,
                [kSecAttrKeyType: kSecAttrKeyTypeRSA, kSecAttrKeyClass: kSecAttrKeyClassPrivate] as CFDictionary,
                &cfErr
            ) {
                return KoveEasyConnIdentity(key: key, phoneID: phoneID)
            }
        }

        var genErr: Unmanaged<CFError>?
        guard let key = SecKeyCreateRandomKey(
            [kSecAttrKeyType: kSecAttrKeyTypeRSA, kSecAttrKeySizeInBits: 2048] as CFDictionary,
            &genErr
        ) else {
            throw genErr!.takeRetainedValue()
        }
        let fresh = KoveEasyConnIdentity(key: key, phoneID: UUID().uuidString)
        var repErr: Unmanaged<CFError>?
        if let rawPriv = SecKeyCopyExternalRepresentation(key, &repErr),
           let payload = try? JSONSerialization.data(withJSONObject: [
               "phoneID": fresh.phoneID,
               "key": (rawPriv as Data).base64EncodedString()
           ]) {
            _ = SecItemDelete(baseQuery as CFDictionary)
            var item = baseQuery
            item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            item[kSecValueData as String] = payload
            _ = SecItemAdd(item as CFDictionary, nil)
        }
        return fresh
    }

    func publicKeySPKI() throws -> Data {
        var cfErr: Unmanaged<CFError>?
        guard let pub = SecKeyCopyPublicKey(key),
              let raw = SecKeyCopyExternalRepresentation(pub, &cfErr) else {
            throw KoveProtocolError.protocolFailure("无法导出 EasyConn RSA 公钥")
        }
        let alg = Data([0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x01, 0x05, 0x00])
        let bits = Self.der(0x03, Data([0]) + (raw as Data))
        return Self.der(0x30, alg + bits)
    }

    func signRawHuid(_ huid: String) throws -> Data {
        let msg = Data(huid.utf8)
        guard !msg.isEmpty, msg.count <= SecKeyGetBlockSize(key) - 11 else {
            throw KoveProtocolError.protocolFailure("EasyConn HUID 长度异常")
        }
        var cfErr: Unmanaged<CFError>?
        guard let sig = SecKeyCreateSignature(key, .rsaSignatureDigestPKCS1v15Raw, msg as CFData, &cfErr) else {
            throw cfErr!.takeRetainedValue()
        }
        return sig as Data
    }

    private static func der(_ tag: UInt8, _ payload: Data) -> Data {
        var out = Data([tag])
        if payload.count < 128 {
            out.append(UInt8(payload.count))
        } else if payload.count < 256 {
            out.append(contentsOf: [0x81, UInt8(payload.count)])
        } else {
            out.append(contentsOf: [0x82, UInt8(payload.count >> 8), UInt8(payload.count & 0xFF)])
        }
        out.append(payload)
        return out
    }
}

/// 凯越 450RR（亿联仪表 / EasyConn PXC）推流输出：
/// 同时支持 CarPlay 满屏拉伸推流与手机屏幕镜像自适应旋转（aspectFit + CGImagePropertyOrientation）。
final class KoveEasyConnOutput {
    private let queue = DispatchQueue(label: "MoTou.koveEasyConn", qos: .userInitiated)
    private var session: Session?

    deinit { stop() }

    func start(
        targetIP: String,
        streamWidth: Int = 1280,
        streamHeight: Int = 640,
        aspectFit: Bool = false,
        onState: @escaping (String) -> Void,
        onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
        onLog: @escaping (String) -> Void,
        requestKeyframe: @escaping () -> Void
    ) {
        stop()
        let next = Session(
            queue: queue,
            targetIP: targetIP,
            defaultWidth: streamWidth,
            defaultHeight: streamHeight,
            aspectFit: aspectFit,
            onState: onState,
            onSnapshot: onSnapshot,
            onLog: onLog,
            requestKeyframe: requestKeyframe
        )
        session = next
        next.start()
    }

    func append(_ data: Data, codec: VideoCodec, keyframe: Bool, orientation: CGImagePropertyOrientation = .up) {
        guard codec == .h264 else { return }
        session?.append(data, keyframe: keyframe, orientation: orientation)
    }

    func forceKeyframe() {
        session?.forceKeyframe()
    }

    func stop() {
        guard let previous = session else { return }
        session = nil
        previous.cancel()
        queue.async { previous.close() }
    }

    private final class Session: @unchecked Sendable {
        let queue: DispatchQueue
        let targetIP: String
        let defaultWidth: Int
        let defaultHeight: Int
        let aspectFit: Bool
        let onState: (String) -> Void
        let onSnapshot: (SiqiClusterSnapshot) -> Void
        let onLog: (String) -> Void
        let requestKeyframe: () -> Void

        private let lock = NSLock()
        private let frameCond = NSCondition()
        private var cancelled = false
        private var connected = false
        private var negotiatedWidth: Int
        private var negotiatedHeight: Int
        private var negotiatedFPS = 30
        private var listeningFDs: [Int32] = []
        private var clientFDs: [Int32] = []
        private var mediaStarted = false
        private var videoConnected = false
        private var queuedH264: Data?
        private var latestIDR: Data?
        private var waitingForOutputIDR = true
        private var framesSent: Int64 = 0
        private var bytesSent: Int64 = 0
        private var currentSummary = "正在准备 450RR（亿联仪表）服务"

        // Codec pipeline
        private var queuedInput = 0
        private var skippingInput = false
        private var parameters = VideoParameterSets(codec: .h264)
        private var waitingForInputIDR = true
        private var decoder: TailingH264Decoder?
        private var decoded: CVPixelBuffer?
        private var decodeError: Error?
        private var encoder: H264Encoder?
        private var encoded: Result<H264EncodedFrame, Error>?
        private var pixelBufferPool: CVPixelBufferPool?
        private lazy var ciContext = CIContext(options: [.useSoftwareRenderer: true, .cacheIntermediates: false])
        private var pendingOrientation: CGImagePropertyOrientation = .up
        private var forceNextEncodeKeyframe = true
        private var lastEncodeFailureUptime = -Double.infinity

        init(
            queue: DispatchQueue,
            targetIP: String,
            defaultWidth: Int,
            defaultHeight: Int,
            aspectFit: Bool,
            onState: @escaping (String) -> Void,
            onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
            onLog: @escaping (String) -> Void,
            requestKeyframe: @escaping () -> Void
        ) {
            self.queue = queue
            self.targetIP = targetIP
            self.defaultWidth = defaultWidth
            self.defaultHeight = defaultHeight
            self.aspectFit = aspectFit
            self.negotiatedWidth = defaultWidth
            self.negotiatedHeight = defaultHeight
            self.onState = onState
            self.onSnapshot = onSnapshot
            self.onLog = onLog
            self.requestKeyframe = requestKeyframe
        }

        private var active: Bool {
            lock.lock(); defer { lock.unlock() }
            return !cancelled
        }

        func start() {
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.sessionLoop()
            }
        }

        func forceKeyframe() {
            frameCond.lock()
            waitingForOutputIDR = true
            queuedH264 = nil
            frameCond.unlock()
            lock.lock()
            forceNextEncodeKeyframe = true
            lock.unlock()
            requestKeyframe()
        }

        func cancel() {
            lock.lock()
            cancelled = true
            connected = false
            lock.unlock()
            frameCond.lock()
            frameCond.broadcast()
            frameCond.unlock()
            closeAllSockets()
        }

        func close() {
            cancel()
            decoder?.invalidate()
            decoder = nil
            encoder?.invalidate()
            encoder = nil
            pixelBufferPool = nil
        }

        func append(_ data: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
            lock.lock()
            let canAccept = !cancelled && connected
            if !canAccept {
                lock.unlock()
                return
            }
            if queuedInput >= 4 {
                let needKF = !skippingInput
                skippingInput = true
                lock.unlock()
                if needKF { requestKeyframe() }
                return
            }
            if skippingInput && !keyframe {
                lock.unlock()
                return
            }
            skippingInput = false
            queuedInput += 1
            pendingOrientation = orientation
            lock.unlock()

            queue.async { [weak self] in
                guard let self else { return }
                defer {
                    self.lock.lock()
                    self.queuedInput = max(0, self.queuedInput - 1)
                    self.lock.unlock()
                }
                guard self.active else { return }
                self.lock.lock(); let orient = self.pendingOrientation; self.lock.unlock()
                self.transcodeFrame(data, keyframe: keyframe, orientation: orient)
            }
        }

        private func transcodeFrame(_ accessUnit: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
            do {
                var picture: [Data] = []
                for unit in try AnnexB.units(in: accessUnit) {
                    if VideoCodec.h264.parameterSet(unit) != nil {
                        if parameters.absorb(unit) { waitingForInputIDR = true }
                    } else {
                        picture.append(unit)
                    }
                }
                if waitingForInputIDR {
                    guard parameters.isComplete, keyframe, !picture.isEmpty else { return }
                    decoder?.invalidate()
                    decoder = try TailingH264Decoder(
                        configuration: parameters.decoderConfigurationRecord(),
                        output: { [weak self] pb in
                            guard let self else { return }
                            self.lock.lock(); self.decoded = pb; self.lock.unlock()
                        },
                        failure: { [weak self] err in
                            guard let self else { return }
                            self.lock.lock(); self.decodeError = err; self.lock.unlock()
                        }
                    )
                    waitingForInputIDR = false
                }
                guard let decoder, !picture.isEmpty else { return }
                lock.lock(); decoded = nil; decodeError = nil; lock.unlock()
                try decoder.decode(
                    AnnexB.lengthPrefixed(picture),
                    presentationTimeMicroseconds: Int64(ProcessInfo.processInfo.systemUptime * 1_000_000),
                    isKeyframe: keyframe
                )
                decoder.waitForFrames()
                lock.lock()
                let pb = decoded
                let err = decodeError
                decoded = nil
                decodeError = nil
                let targetW = negotiatedWidth
                let targetH = negotiatedHeight
                let targetFps = negotiatedFPS
                let wantKF = forceNextEncodeKeyframe
                lock.unlock()
                if let err { throw err }
                guard let pb else { return }

                let now = ProcessInfo.processInfo.systemUptime
                if encoder == nil {
                    guard now - lastEncodeFailureUptime >= 0.5 else { return }
                    let bitrate = max(2_000_000, 2_500_000 * max(1, targetFps) / 25)
                    encoder = try H264Encoder(width: targetW, height: targetH, fps: targetFps, bitrate: bitrate) { [weak self] res in
                        guard let self else { return }
                        self.lock.lock(); self.encoded = res; self.lock.unlock()
                    }
                }
                guard let encoder else { return }
                let composited = try compositeBuffer(pb, targetWidth: targetW, targetHeight: targetH, orientation: orientation)
                try encoder.encode(composited, presentationTime: CMTime(seconds: now, preferredTimescale: 1_000_000), forceKeyframe: wantKF || keyframe)
                encoder.complete()
                lock.lock()
                let res = encoded
                encoded = nil
                lock.unlock()
                guard let res else { return }
                let encodedFrame = try res.get()
                if encodedFrame.isKeyframe {
                    lock.lock(); forceNextEncodeKeyframe = false; lock.unlock()
                }
                enqueueEncoded(encodedFrame.data, isKeyframe: encodedFrame.isKeyframe)
            } catch {
                lastEncodeFailureUptime = ProcessInfo.processInfo.systemUptime
                encoder?.invalidate()
                encoder = nil
                pixelBufferPool = nil
                if keyframe { requestKeyframe() }
            }
        }

        private func enqueueEncoded(_ annexB: Data, isKeyframe: Bool) {
            frameCond.lock()
            if waitingForOutputIDR && !isKeyframe {
                frameCond.unlock()
                return
            }
            if isKeyframe {
                waitingForOutputIDR = false
                latestIDR = annexB
            }
            queuedH264 = annexB
            frameCond.broadcast()
            frameCond.unlock()
        }

        private func compositeBuffer(
            _ image: CVPixelBuffer,
            targetWidth: Int,
            targetHeight: Int,
            orientation: CGImagePropertyOrientation
        ) throws -> CVPixelBuffer {
            if pixelBufferPool == nil {
                let attrs: [CFString: Any] = [
                    kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                    kCVPixelBufferWidthKey: targetWidth,
                    kCVPixelBufferHeightKey: targetHeight,
                    kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
                ]
                var pool: CVPixelBufferPool?
                CVPixelBufferPoolCreate(kCFAllocatorDefault, [kCVPixelBufferPoolMinimumBufferCountKey: 3] as CFDictionary, attrs as CFDictionary, &pool)
                pixelBufferPool = pool
            }
            guard let pool = pixelBufferPool else {
                throw KoveProtocolError.protocolFailure("EasyConn 缓冲池创建失败")
            }
            var dstOpt: CVPixelBuffer?
            guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &dstOpt) == kCVReturnSuccess,
                  let dst = dstOpt else {
                throw KoveProtocolError.protocolFailure("EasyConn 图像帧分配失败")
            }
            let bounds = CGRect(x: 0, y: 0, width: CGFloat(targetWidth), height: CGFloat(targetHeight))
            let raw = CIImage(cvPixelBuffer: image)
            let src = orientation == .up ? raw : raw.oriented(forExifOrientation: Int32(orientation.rawValue))
            let ext = src.extent
            let transformed: CIImage
            if aspectFit {
                let scale = min(CGFloat(targetWidth) / max(1, ext.width), CGFloat(targetHeight) / max(1, ext.height))
                let drawW = ext.width * scale
                let drawH = ext.height * scale
                let offX = (CGFloat(targetWidth) - drawW) * 0.5
                let offY = (CGFloat(targetHeight) - drawH) * 0.5
                transformed = src
                    .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                    .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                    .transformed(by: CGAffineTransform(translationX: offX, y: offY))
                    .cropped(to: bounds)
            } else {
                let sx = CGFloat(targetWidth) / max(1, ext.width)
                let sy = CGFloat(targetHeight) / max(1, ext.height)
                transformed = src
                    .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                    .transformed(by: CGAffineTransform(scaleX: sx, y: sy))
                    .cropped(to: bounds)
            }
            let composited = transformed.composited(over: CIImage(color: .black).cropped(to: bounds))
            ciContext.render(composited, to: dst, bounds: bounds, colorSpace: CGColorSpaceCreateDeviceRGB())
            return dst
        }

        private func publishState(_ text: String, peerIP: String?) {
            lock.lock()
            currentSummary = text
            let conn = connected
            let sf = framesSent
            let sb = bytesSent
            lock.unlock()
            let snap = SiqiClusterSnapshot(
                isRunning: true,
                controlConnected: conn,
                videoActive: conn,
                peerIP: peerIP,
                framesStreamed: sf,
                bytesStreamed: sb,
                summary: text
            )
            DispatchQueue.main.async { [weak self] in
                self?.onState(text)
                self?.onSnapshot(snap)
            }
        }

        private func sessionLoop() {
            while active {
                var targetAddr = targetIP.trimmingCharacters(in: .whitespacesAndNewlines)
                if targetAddr == "192.168.4.1" { targetAddr = "" }

                do {
                    guard let localIP = ReceiverConfiguration.wifiIPv4Address() else {
                        publishState("等待连入 450RR（亿联仪表）Wi-Fi 热点...", peerIP: nil)
                        Thread.sleep(forTimeInterval: 1.5)
                        continue
                    }

                    let identity = try KoveEasyConnIdentity.loadOrCreate()
                    var probePort = KoveEasyConnProtocol.portProbe
                    var probePkg = "net.easyconn.carman"
                    if let ep = KoveEasyConnDiscovery.find(expectedIP: targetAddr.isEmpty ? nil : targetAddr, timeout: 2.0) {
                        targetAddr = ep.address
                        probePort = ep.port
                        probePkg = ep.package
                        onLog("EasyConn mDNS 发现：\(ep.address):\(ep.port) (\(ep.package))")
                    } else if targetAddr.isEmpty {
                        var parts = localIP.split(separator: ".").map(String.init)
                        if parts.count == 4 { parts[3] = "1"; targetAddr = parts.joined(separator: ".") }
                    }
                    guard !targetAddr.isEmpty, targetAddr != localIP else {
                        publishState("未检测到 450RR 亿联仪表网关地址", peerIP: nil)
                        Thread.sleep(forTimeInterval: 2.0)
                        continue
                    }

                    try startListeners(localIP: localIP, identity: identity)
                    publishState("正在探测 450RR 亿联仪表 \(targetAddr):\(probePort)...", peerIP: targetAddr)
                    try probeCluster(targetIP: targetAddr, port: probePort, package: probePkg)

                    let deadline = ProcessInfo.processInfo.systemUptime + 20.0
                    while active {
                        lock.lock()
                        let ready = mediaStarted && videoConnected
                        lock.unlock()
                        if ready || ProcessInfo.processInfo.systemUptime >= deadline { break }
                        Thread.sleep(forTimeInterval: 0.1)
                    }
                    lock.lock(); let ready = mediaStarted && videoConnected; lock.unlock()
                    guard ready else {
                        throw KoveProtocolError.timeout("450RR 亿联仪表未响应 10920/10921/10922 回连，请进入仪表手机互联页面")
                    }

                    lock.lock()
                    connected = true
                    let w = negotiatedWidth
                    let h = negotiatedHeight
                    let fps = negotiatedFPS
                    lock.unlock()
                    publishState("已连接 450RR 亿联仪表 (\(w)×\(h) @ \(fps) FPS)", peerIP: targetAddr)
                    forceKeyframe()

                    while active {
                        lock.lock(); let stillUp = connected; lock.unlock()
                        if !stillUp { break }
                        Thread.sleep(forTimeInterval: 0.5)
                    }
                } catch {
                    closeAllSockets()
                    lock.lock(); connected = false; mediaStarted = false; videoConnected = false; lock.unlock()
                    if active {
                        publishState("等待 450RR 亿联仪表：\(error.localizedDescription)", peerIP: targetAddr.isEmpty ? nil : targetAddr)
                        Thread.sleep(forTimeInterval: 2.0)
                    }
                }
            }
        }

        private func probeCluster(targetIP: String, port: UInt16, package: String) throws {
            var lastErr: Error?
            for attempt in 1...3 {
                guard active else { throw KoveProtocolError.closed }
                do {
                    let sock = try KoveTCPSocket.connect(host: targetIP, port: port, timeoutSeconds: 3)
                    defer { sock.close() }
                    let body = try JSONSerialization.data(withJSONObject: ["phoneType": "Android", "packageName": package])
                    try sock.writeAll(try KoveEasyConnProtocol.control(KoveEasyConnProtocol.cmdProbe, payload: body))
                    let reply = try KoveEasyConnProtocol.readControl { try sock.readExact($0, timeoutSeconds: 4) }
                    if reply.command == KoveEasyConnProtocol.cmdProbeAck,
                       let obj = KoveEasyConnProtocol.trimNullJSONObject(reply.payload),
                       (obj["status"] as? Bool) == true {
                        onLog("450RR 亿联探测 \(attempt) 成功，等待仪表回连 10922/10921/10920")
                        return
                    }
                    throw KoveProtocolError.protocolFailure("亿联仪表拒绝投屏探测")
                } catch {
                    lastErr = error
                    if attempt < 3 { Thread.sleep(forTimeInterval: 0.9) }
                }
            }
            throw lastErr ?? KoveProtocolError.timeout("EasyConn 探测失败")
        }

        private func startListeners(localIP: String, identity: KoveEasyConnIdentity) throws {
            closeAllSockets()
            for port in [KoveEasyConnProtocol.portControl, KoveEasyConnProtocol.portMedia, KoveEasyConnProtocol.portVideo] {
                let fd = try bindAndListen(port: port)
                lock.lock(); listeningFDs.append(fd); lock.unlock()
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    self?.acceptLoop(listenFD: fd, port: port, identity: identity)
                }
            }
        }

        private func bindAndListen(port: UInt16) throws -> Int32 {
            let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
            guard fd >= 0 else { throw KoveProtocolError.system("EasyConn socket", errno) }
            var one: Int32 = 1
            _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
            _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_addr.s_addr = INADDR_ANY.bigEndian
            addr.sin_port = port.bigEndian
            let bindRes = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            guard bindRes == 0, Darwin.listen(fd, 4) == 0 else {
                let code = errno
                Darwin.close(fd)
                throw KoveProtocolError.system("bind/listen(\(port))", code)
            }
            return fd
        }

        private func acceptLoop(listenFD: Int32, port: UInt16, identity: KoveEasyConnIdentity) {
            while active {
                var cAddr = sockaddr_in()
                var len = socklen_t(MemoryLayout<sockaddr_in>.size)
                let clientFD = withUnsafeMutablePointer(to: &cAddr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.accept(listenFD, $0, &len)
                    }
                }
                if clientFD < 0 {
                    if errno == EINTR && active { continue }
                    return
                }
                var one: Int32 = 1
                _ = Darwin.setsockopt(clientFD, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
                _ = Darwin.setsockopt(clientFD, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
                lock.lock()
                clientFDs.append(clientFD)
                if port == KoveEasyConnProtocol.portVideo { videoConnected = true }
                lock.unlock()
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    self?.serveClient(fd: clientFD, port: port, identity: identity)
                }
            }
        }

        private func serveClient(fd: Int32, port: UInt16, identity: KoveEasyConnIdentity) {
            do {
                if port == KoveEasyConnProtocol.portControl {
                    while active {
                        let req = try KoveEasyConnProtocol.readControl { try self.fdReadExact(fd, count: $0) }
                        switch req.command {
                        case KoveEasyConnProtocol.cmdChannelControl, KoveEasyConnProtocol.cmdChannelData,
                             KoveEasyConnProtocol.cmdQuerySpeed, KoveEasyConnProtocol.cmdHeartbeat:
                            try fdWriteAll(fd, try KoveEasyConnProtocol.control(req.command &+ 1))
                        case KoveEasyConnProtocol.cmdClientInfo:
                            let obj = KoveEasyConnProtocol.trimNullJSONObject(req.payload) ?? [:]
                            let huid = (obj["HUID"] ?? obj["huid"]).map { "\($0)" } ?? ""
                            guard !huid.isEmpty else { throw KoveProtocolError.protocolFailure("EasyConn 缺少 HUID") }
                            let sig = try identity.signRawHuid(huid)
                            let replyObj: [String: Any] = [
                                "pxcVersion": "1.0.2",
                                "phoneUUID": identity.phoneID,
                                "phoneBrand": "Apple",
                                "phoneModel": UIDevice.current.model,
                                "phoneOsVersion": UIDevice.current.systemVersion,
                                "phoneOs": "iOS",
                                "package": "net.easyconn.carman",
                                "versionCode": 10100,
                                "token": 0,
                                "pubkey": try identity.publicKeySPKI().base64EncodedString(),
                                "encryptedHUID": sig.base64EncodedString(),
                                "bluetoothName": "MoTou",
                                "supportH264IFrame": true,
                                "supportFunction": 0,
                                "appVersionFingerPrint": "motou"
                            ]
                            let json = try JSONSerialization.data(withJSONObject: replyObj)
                            try fdWriteAll(fd, try KoveEasyConnProtocol.control(req.command &+ 1, payload: json))
                        case KoveEasyConnProtocol.cmdCheckSN:
                            let obj = KoveEasyConnProtocol.trimNullJSONObject(req.payload) ?? [:]
                            let sn = obj["sn"].map { "\($0)" } ?? ""
                            try fdWriteAll(fd, try KoveEasyConnProtocol.control(req.command &+ 1))
                            let res = try JSONSerialization.data(withJSONObject: [
                                "isOk": true, "errCode": 0, "errMsg": "", "id": sn, "client_set": "easy_conn"
                            ])
                            try fdWriteAll(fd, try KoveEasyConnProtocol.control(KoveEasyConnProtocol.cmdCheckSNResult, payload: res))
                        default:
                            break
                        }
                    }
                } else {
                    while active {
                        let req = try KoveEasyConnProtocol.readAuxiliary { try self.fdReadExact(fd, count: $0) }
                        switch req.command {
                        case KoveEasyConnProtocol.auxConfigCapture:
                            let cfg = try KoveEasyConnProtocol.CaptureConfiguration.parse(req.payload)
                            lock.lock()
                            negotiatedWidth = cfg.width
                            negotiatedHeight = cfg.height
                            negotiatedFPS = cfg.fps
                            encoder?.invalidate()
                            encoder = nil
                            pixelBufferPool = nil
                            lock.unlock()
                            var p = Data()
                            KoveEasyConnProtocol.appendLE(cfg.encoder, to: &p)
                            KoveEasyConnProtocol.appendLE(UInt16(cfg.width), to: &p)
                            KoveEasyConnProtocol.appendLE(UInt16(cfg.height), to: &p)
                            p.append(cfg.extensionFlag)
                            try fdWriteAll(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token, payload: p))
                            onLog("450RR 亿联协商画幅：\(cfg.width)×\(cfg.height) @ \(cfg.fps) FPS")
                        case KoveEasyConnProtocol.auxGetVersion:
                            var p = Data()
                            KoveEasyConnProtocol.appendLE(UInt32(3), to: &p)
                            KoveEasyConnProtocol.appendLE(UInt32(1), to: &p)
                            try fdWriteAll(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token, payload: p))
                        case KoveEasyConnProtocol.auxMediaHeartbeat:
                            try fdWriteAll(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token))
                        case KoveEasyConnProtocol.auxConfigExtend:
                            let json = Data("{\"state\":0}".utf8)
                            try fdWriteAll(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token, payload: json))
                        case KoveEasyConnProtocol.auxDataStart:
                            lock.lock(); mediaStarted = true; lock.unlock()
                            try fdWriteAll(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token))
                        case KoveEasyConnProtocol.auxDataNext:
                            frameCond.lock()
                            if queuedH264 == nil && active {
                                _ = frameCond.wait(until: Date().addingTimeInterval(0.2))
                            }
                            let next = queuedH264 ?? (waitingForOutputIDR ? nil : latestIDR)
                            queuedH264 = nil
                            frameCond.unlock()
                            if let next {
                                let wire = try KoveEasyConnProtocol.h264Packet(next)
                                try fdWriteAll(fd, wire)
                                lock.lock()
                                framesSent += 1
                                bytesSent += Int64(next.count)
                                lock.unlock()
                            }
                        default:
                            break
                        }
                    }
                }
            } catch {
                lock.lock(); connected = false; lock.unlock()
            }
        }

        private func fdReadExact(_ fd: Int32, count: Int) throws -> Data {
            if count <= 0 { return Data() }
            var buf = Data(count: count)
            var off = 0
            try buf.withUnsafeMutableBytes { raw in
                guard let base = raw.baseAddress else { return }
                while off < count {
                    guard active else { throw KoveProtocolError.closed }
                    var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
                    let r = Darwin.poll(&pfd, 1, 500)
                    if r == 0 { continue }
                    if r < 0 {
                        if errno == EINTR { continue }
                        throw KoveProtocolError.system("EasyConn poll read", errno)
                    }
                    let n = Darwin.recv(fd, base.advanced(by: off), count - off, 0)
                    if n > 0 { off += n }
                    else if n == 0 { throw KoveProtocolError.closed }
                    else if errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK { continue }
                    else { throw KoveProtocolError.system("EasyConn recv", errno) }
                }
            }
            return buf
        }

        private func fdWriteAll(_ fd: Int32, _ data: Data) throws {
            if data.isEmpty { return }
            try data.withUnsafeBytes { raw in
                guard let base = raw.baseAddress else { return }
                var off = 0
                while off < data.count {
                    guard active else { throw KoveProtocolError.closed }
                    let n = Darwin.send(fd, base.advanced(by: off), data.count - off, 0)
                    if n > 0 { off += n }
                    else if n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) { continue }
                    else { throw KoveProtocolError.system("EasyConn send", errno) }
                }
            }
        }

        private func closeAllSockets() {
            lock.lock()
            let l = listeningFDs; listeningFDs.removeAll()
            let c = clientFDs; clientFDs.removeAll()
            lock.unlock()
            for fd in c where fd >= 0 { _ = Darwin.shutdown(fd, SHUT_RDWR); _ = Darwin.close(fd) }
            for fd in l where fd >= 0 { _ = Darwin.shutdown(fd, SHUT_RDWR); _ = Darwin.close(fd) }
        }
    }
}
