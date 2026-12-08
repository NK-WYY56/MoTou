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
        viewportTop: Int = 0,
        viewportHeight: Int = 0,
        lockCustomResolution: Bool = false,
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
            viewportTop: viewportTop,
            viewportHeight: viewportHeight,
            lockCustomResolution: lockCustomResolution,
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

    func hintDashIP(_ ip: String) {
        session?.hintDashIP(ip)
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
        let viewportTop: Int
        let viewportHeight: Int
        let lockCustomResolution: Bool
        let aspectFit: Bool
        let onState: (String) -> Void
        let onSnapshot: (SiqiClusterSnapshot) -> Void
        let onLog: (String) -> Void
        let requestKeyframe: () -> Void

        private struct QueuedH264Frame {
            let data: Data
            let isKeyframe: Bool
        }

        private let lock = NSLock()
        private let frameCond = NSCondition()
        private let encodeCond = NSCondition()
        private let maxOutputQueueFrames = 12
        private var cancelled = false
        private var connected = false
        private var negotiatedWidth: Int
        private var negotiatedHeight: Int
        private var negotiatedFPS = 30
        private var listeningFDs: [Int32] = []
        private var clientFDs: [Int32] = []
        private var fdWriteLocks: [Int32: NSLock] = [:]
        private var primaryControlFD: Int32 = -1
        private var reverseControlFD: Int32 = -1
        private var hasNegotiatedCapture = false
        private var videoSocketFD: Int32 = -1
        private var videoLostSinceUptime: TimeInterval?
        private var mediaStarted = false
        private var videoConnected = false
        private var outputQueue: [QueuedH264Frame] = []
        private var waitingForOutputIDR = true
        private var framesSent: Int64 = 0
        private var bytesSent: Int64 = 0
        private var droppedByEncoder: Int64 = 0
        private var congestionResets: Int64 = 0
        private var currentSummary = "正在准备 450RR（亿联仪表）服务"
        private var activePeerIP: String?
        private var activePackageName = "net.easyconn.carman"
        private var hintedDashIP: String = ""

        // Codec pipeline (all decoder/encoder instances touched exclusively on `queue`)
        private var queuedInput = 0
        private var skippingInput = false
        private var parameters = VideoParameterSets(codec: .h264)
        private var waitingForInputIDR = true
        private var decoder: TailingH264Decoder?
        private var decoded: CVPixelBuffer?
        private var decodeError: Error?
        private var latestDecoded: CVPixelBuffer?
        private var latestOrientation: CGImagePropertyOrientation = .up
        private var hasFreshDecoded = false
        private var encoder: H264Encoder?
        private var encoderDims: (w: Int, h: Int, fps: Int) = (0, 0, 0)
        private var encoderNeedsReset = false
        private var encoded: Result<H264EncodedFrame, Error>?
        private var pixelBufferPool: CVPixelBufferPool?
        private var pixelBufferPoolDims: (w: Int, h: Int) = (0, 0)
        private lazy var ciContext = CIContext(options: [.useSoftwareRenderer: true, .cacheIntermediates: false])
        private var pendingOrientation: CGImagePropertyOrientation = .up
        private var forceNextEncodeKeyframe = true
        private var lastEncodeFailureUptime = -Double.infinity
        private var lastCongestionLogUptime = -Double.infinity

        init(
            queue: DispatchQueue,
            targetIP: String,
            defaultWidth: Int,
            defaultHeight: Int,
            viewportTop: Int,
            viewportHeight: Int,
            lockCustomResolution: Bool,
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
            self.viewportTop = viewportTop
            self.viewportHeight = viewportHeight
            self.lockCustomResolution = lockCustomResolution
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
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.encodeLoop()
            }
        }

        func forceKeyframe() {
            frameCond.lock()
            waitingForOutputIDR = true
            outputQueue.removeAll(keepingCapacity: true)
            frameCond.unlock()
            lock.lock()
            forceNextEncodeKeyframe = true
            let hasCached = latestDecoded != nil
            lock.unlock()
            encodeCond.lock()
            encodeCond.broadcast()
            encodeCond.unlock()
            if !hasCached {
                requestKeyframe()
            }
        }

        func cancel() {
            lock.lock()
            cancelled = true
            connected = false
            lock.unlock()
            frameCond.lock()
            outputQueue.removeAll()
            frameCond.broadcast()
            frameCond.unlock()
            encodeCond.lock()
            encodeCond.broadcast()
            encodeCond.unlock()
            closeAllSockets()
        }

        func close() {
            cancel()
            decoder?.invalidate()
            decoder = nil
            encoder?.invalidate()
            encoder = nil
            pixelBufferPool = nil
            latestDecoded = nil
            hasFreshDecoded = false
        }

        func append(_ data: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
            lock.lock()
            let canAccept = !cancelled && connected && mediaStarted && videoConnected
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
                self.decodeInputFrame(data, keyframe: keyframe, orientation: orient)
            }
        }

        private func decodeInputFrame(_ accessUnit: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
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
                lock.unlock()
                if let err { throw err }
                if let pb {
                    lock.lock()
                    latestDecoded = pb
                    latestOrientation = orientation
                    hasFreshDecoded = true
                    lock.unlock()
                    encodeCond.lock()
                    encodeCond.signal()
                    encodeCond.unlock()
                }
            } catch {
                decoder?.invalidate()
                decoder = nil
                waitingForInputIDR = true
                lock.lock()
                decoded = nil
                decodeError = nil
                lock.unlock()
                requestKeyframe()
            }
        }

        private func encodeLoop() {
            var nextTick = ProcessInfo.processInfo.systemUptime
            while active {
                lock.lock()
                let canSend = connected && mediaStarted && videoConnected
                let targetFps = max(15, min(30, negotiatedFPS))
                let hasWork = latestDecoded != nil && (hasFreshDecoded || forceNextEncodeKeyframe)
                lock.unlock()

                if !canSend {
                    encodeCond.lock()
                    if active { _ = encodeCond.wait(until: Date().addingTimeInterval(0.05)) }
                    encodeCond.unlock()
                    nextTick = ProcessInfo.processInfo.systemUptime
                    continue
                }

                let now = ProcessInfo.processInfo.systemUptime
                if !hasWork {
                    encodeCond.lock()
                    if active { _ = encodeCond.wait(until: Date().addingTimeInterval(0.02)) }
                    encodeCond.unlock()
                    continue
                }
                let remaining = nextTick - now
                if remaining > 0.002 {
                    Thread.sleep(forTimeInterval: min(remaining, 0.02))
                    continue
                }

                let frame = queue.sync { () -> H264EncodedFrame? in
                    self.encodeLatestOnQueue()
                }
                if let frame {
                    enqueueEncoded(frame.data, isKeyframe: frame.isKeyframe)
                    let step = 1.0 / Double(targetFps)
                    let after = ProcessInfo.processInfo.systemUptime
                    nextTick = max(after, nextTick + step)
                    if nextTick - after > step * 2.0 {
                        nextTick = after + step
                    }
                } else {
                    Thread.sleep(forTimeInterval: 0.008)
                }
            }
        }

        private static func recommendedBitrate(width: Int, height: Int, fps: Int) -> Int {
            let pixels = max(1, width * height)
            let base: Int
            if pixels <= 420_000 {
                // 800x480 / 800x386 (450RR Gen-1 EasyConn): keep stream crisp yet light for 2.4GHz Wi-Fi
                base = 1_400_000
            } else if pixels <= 650_000 {
                base = 1_800_000
            } else {
                base = 2_200_000
            }
            let clampedFps = max(15, min(30, fps))
            return max(1_000_000, min(2_500_000, base * clampedFps / 25))
        }

        private func encodeLatestOnQueue() -> H264EncodedFrame? {
            lock.lock()
            guard !cancelled, connected, mediaStarted, videoConnected,
                  let pb = latestDecoded else {
                lock.unlock()
                return nil
            }
            let orient = latestOrientation
            let wantKF = forceNextEncodeKeyframe
            let fresh = hasFreshDecoded
            let targetW = max(240, (negotiatedWidth / 2) * 2)
            let targetH = max(240, (negotiatedHeight / 2) * 2)
            let targetFps = max(15, min(30, negotiatedFPS))
            let needReset = encoderNeedsReset
            if fresh { hasFreshDecoded = false }
            lock.unlock()

            guard fresh || wantKF else { return nil }

            do {
                let now = ProcessInfo.processInfo.systemUptime
                if needReset || encoderDims != (targetW, targetH, targetFps) {
                    encoder?.invalidate()
                    encoder = nil
                    pixelBufferPool = nil
                    pixelBufferPoolDims = (0, 0)
                    lock.lock(); encoderNeedsReset = false; lock.unlock()
                }
                if encoder == nil {
                    guard now - lastEncodeFailureUptime >= 0.5 else { return nil }
                    let bitrate = Self.recommendedBitrate(width: targetW, height: targetH, fps: targetFps)
                    encoder = try H264Encoder(width: targetW, height: targetH, fps: targetFps, bitrate: bitrate) { [weak self] res in
                        guard let self else { return }
                        self.lock.lock(); self.encoded = res; self.lock.unlock()
                    }
                    encoderDims = (targetW, targetH, targetFps)
                    onLog("450RR 亿联编码器就绪：\(targetW)×\(targetH) @ \(targetFps) FPS · 码率 \(bitrate / 1000) kbps")
                }
                guard let encoder else { return nil }
                let composited = try compositeBuffer(pb, targetWidth: targetW, targetHeight: targetH, orientation: orient)
                lock.lock(); encoded = nil; lock.unlock()
                try encoder.encode(
                    composited,
                    presentationTime: CMTime(seconds: now, preferredTimescale: 1_000_000),
                    forceKeyframe: wantKF
                )
                encoder.complete()
                lock.lock()
                let res = encoded
                encoded = nil
                lock.unlock()
                guard let res else { return nil }
                let encodedFrame = try res.get()
                if encodedFrame.isKeyframe {
                    lock.lock(); forceNextEncodeKeyframe = false; lock.unlock()
                }
                return encodedFrame
            } catch H264EncoderError.frameDropped {
                // VideoToolbox 实时码率控制下偶尔丢弃单帧属正常行为，绝不能销毁重建编解码器！
                lock.lock()
                droppedByEncoder += 1
                lock.unlock()
                return nil
            } catch {
                lastEncodeFailureUptime = ProcessInfo.processInfo.systemUptime
                encoder?.invalidate()
                encoder = nil
                pixelBufferPool = nil
                pixelBufferPoolDims = (0, 0)
                lock.lock()
                encoded = nil
                forceNextEncodeKeyframe = true
                lock.unlock()
                onLog("450RR 亿联编码恢复：\(error.localizedDescription)")
                return nil
            }
        }

        private func enqueueEncoded(_ annexB: Data, isKeyframe: Bool) {
            var shouldLogCongestion = false
            var totalResets: Int64 = 0
            frameCond.lock()
            if waitingForOutputIDR {
                guard isKeyframe else {
                    frameCond.unlock()
                    return
                }
                outputQueue.removeAll(keepingCapacity: true)
                outputQueue.append(QueuedH264Frame(data: annexB, isKeyframe: true))
                waitingForOutputIDR = false
                frameCond.broadcast()
                frameCond.unlock()
                return
            }

            if isKeyframe {
                // 新关键帧到达时如已有积压，整组替换回 ~0ms 延迟，绝不破坏 P 帧参考链
                if outputQueue.count >= 2 {
                    outputQueue.removeAll(keepingCapacity: true)
                }
                outputQueue.append(QueuedH264Frame(data: annexB, isKeyframe: true))
                frameCond.broadcast()
                frameCond.unlock()
                return
            }

            if outputQueue.count >= maxOutputQueueFrames {
                // 仪表端读取严重拥塞：清空积压并等待下个干净 IDR，避免中间丢弃单个 P 帧导致花屏/卡死
                outputQueue.removeAll(keepingCapacity: true)
                waitingForOutputIDR = true
                frameCond.unlock()

                lock.lock()
                forceNextEncodeKeyframe = true
                congestionResets += 1
                totalResets = congestionResets
                let now = ProcessInfo.processInfo.systemUptime
                if now - lastCongestionLogUptime >= 3.0 {
                    lastCongestionLogUptime = now
                    shouldLogCongestion = true
                }
                lock.unlock()
                encodeCond.lock(); encodeCond.signal(); encodeCond.unlock()
                if shouldLogCongestion {
                    onLog("450RR 亿联视频发送队列拥塞(第 \(totalResets) 次)，已清空积压并即时同步新 IDR")
                }
                return
            }

            outputQueue.append(QueuedH264Frame(data: annexB, isKeyframe: false))
            frameCond.broadcast()
            frameCond.unlock()
        }

        private func compositeBuffer(
            _ image: CVPixelBuffer,
            targetWidth: Int,
            targetHeight: Int,
            orientation: CGImagePropertyOrientation
        ) throws -> CVPixelBuffer {
            let srcW = CVPixelBufferGetWidth(image)
            let srcH = CVPixelBufferGetHeight(image)
            let clampedTop = lockCustomResolution ? max(0, min(viewportTop, targetHeight - 64)) : 0
            let effVpH = (lockCustomResolution && viewportHeight > 0)
                ? max(64, min(viewportHeight, targetHeight - clampedTop))
                : (targetHeight - clampedTop)
            let hasCustomViewport = clampedTop > 0 || effVpH < targetHeight

            if !hasCustomViewport && orientation == .up && !aspectFit && srcW == targetWidth && srcH == targetHeight {
                return image
            }

            if pixelBufferPool == nil || pixelBufferPoolDims != (targetWidth, targetHeight) {
                let attrs: [CFString: Any] = [
                    kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                    kCVPixelBufferWidthKey: targetWidth,
                    kCVPixelBufferHeightKey: targetHeight,
                    kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
                ]
                var pool: CVPixelBufferPool?
                CVPixelBufferPoolCreate(kCFAllocatorDefault, [kCVPixelBufferPoolMinimumBufferCountKey: 3] as CFDictionary, attrs as CFDictionary, &pool)
                pixelBufferPool = pool
                pixelBufferPoolDims = (targetWidth, targetHeight)
            }
            guard let pool = pixelBufferPool else {
                throw KoveProtocolError.protocolFailure("EasyConn 缓冲池创建失败")
            }
            var dstOpt: CVPixelBuffer?
            guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &dstOpt) == kCVReturnSuccess,
                  let dst = dstOpt else {
                throw KoveProtocolError.protocolFailure("EasyConn 图像帧分配失败")
            }

            // 优先使用 Accelerate vImage SIMD 高速缩放（~1-2ms），避免 CoreImage 软件渲染占用 30ms+ CPU
            if orientation == .up && !aspectFit && CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_32BGRA {
                CVPixelBufferLockBaseAddress(image, .readOnly)
                CVPixelBufferLockBaseAddress(dst, [])
                defer {
                    CVPixelBufferUnlockBaseAddress(dst, [])
                    CVPixelBufferUnlockBaseAddress(image, .readOnly)
                }
                if let srcBase = CVPixelBufferGetBaseAddress(image),
                   let dstBase = CVPixelBufferGetBaseAddress(dst) {
                    let dstStride = CVPixelBufferGetBytesPerRow(dst)
                    if hasCustomViewport {
                        var fullDst = vImage_Buffer(
                            data: dstBase,
                            height: vImagePixelCount(targetHeight),
                            width: vImagePixelCount(targetWidth),
                            rowBytes: dstStride
                        )
                        let blackBGRA: [UInt8] = [0, 0, 0, 255]
                        _ = vImageBufferFill_ARGB8888(&fullDst, blackBGRA, vImage_Flags(kvImageNoFlags))
                    }
                    var srcBuf = vImage_Buffer(
                        data: srcBase,
                        height: vImagePixelCount(srcH),
                        width: vImagePixelCount(srcW),
                        rowBytes: CVPixelBufferGetBytesPerRow(image)
                    )
                    var dstBuf = vImage_Buffer(
                        data: dstBase.advanced(by: clampedTop * dstStride),
                        height: vImagePixelCount(effVpH),
                        width: vImagePixelCount(targetWidth),
                        rowBytes: dstStride
                    )
                    if vImageScale_ARGB8888(&srcBuf, &dstBuf, nil, vImage_Flags(kvImageNoFlags)) == kvImageNoError {
                        return dst
                    }
                }
            }

            let bounds = CGRect(x: 0, y: 0, width: CGFloat(targetWidth), height: CGFloat(targetHeight))
            let ciVpOriginY = CGFloat(targetHeight - clampedTop - effVpH)
            let ciVpHeight = CGFloat(effVpH)
            let raw = CIImage(cvPixelBuffer: image)
            let src = orientation == .up ? raw : raw.oriented(forExifOrientation: Int32(orientation.rawValue))
            let ext = src.extent
            let transformed: CIImage
            if aspectFit {
                let scale = min(CGFloat(targetWidth) / max(1, ext.width), ciVpHeight / max(1, ext.height))
                let drawW = ext.width * scale
                let drawH = ext.height * scale
                let offX = (CGFloat(targetWidth) - drawW) * 0.5
                let offY = ciVpOriginY + (ciVpHeight - drawH) * 0.5
                transformed = src
                    .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                    .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                    .transformed(by: CGAffineTransform(translationX: offX, y: offY))
                    .cropped(to: bounds)
            } else {
                let sx = CGFloat(targetWidth) / max(1, ext.width)
                let sy = ciVpHeight / max(1, ext.height)
                transformed = src
                    .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                    .transformed(by: CGAffineTransform(scaleX: sx, y: sy))
                    .transformed(by: CGAffineTransform(translationX: 0, y: ciVpOriginY))
                    .cropped(to: bounds)
            }
            let composited = transformed.composited(over: CIImage(color: .black).cropped(to: bounds))
            ciContext.render(composited, to: dst, bounds: bounds, colorSpace: CGColorSpaceCreateDeviceRGB())
            return dst
        }

        private func publishState(_ text: String, peerIP: String?) {
            lock.lock()
            currentSummary = text
            if let peerIP { activePeerIP = peerIP }
            let conn = connected
            let sf = framesSent
            let sb = bytesSent
            let ip = peerIP ?? activePeerIP
            lock.unlock()
            let snap = SiqiClusterSnapshot(
                isRunning: true,
                controlConnected: conn,
                videoActive: conn,
                peerIP: ip,
                framesStreamed: sf,
                bytesStreamed: sb,
                summary: text
            )
            DispatchQueue.main.async { [weak self] in
                self?.onState(text)
                self?.onSnapshot(snap)
            }
        }

        func hintDashIP(_ ip: String) {
            let clean = ip.trimmingCharacters(in: .whitespacesAndNewlines)
            guard KoveEcBtpProtocol.isValidIPv4(clean) else { return }
            lock.lock()
            hintedDashIP = clean
            lock.unlock()
            onLog("EasyConn 收到蓝牙 0x53 上报仪表 IP：\(clean)")
        }

        private func sessionLoop() {
            while active {
                var targetAddr = targetIP.trimmingCharacters(in: .whitespacesAndNewlines)
                if targetAddr == "192.168.4.1" { targetAddr = "" }
                if targetAddr.isEmpty {
                    lock.lock()
                    let bleIP = hintedDashIP
                    lock.unlock()
                    if !bleIP.isEmpty { targetAddr = bleIP }
                }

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
                    lock.lock()
                    activePackageName = probePkg
                    lock.unlock()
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
                        lock.lock()
                        let stillUp = connected
                        let vidLost = (!videoConnected) ? videoLostSinceUptime : nil
                        lock.unlock()
                        if !stillUp { break }
                        if let vidLost, ProcessInfo.processInfo.systemUptime - vidLost > 8.0 {
                            onLog("450RR 亿联视频通道断开超过 8 秒，准备重新握手")
                            break
                        }
                        Thread.sleep(forTimeInterval: 0.5)
                    }
                } catch {
                    closeAllSockets()
                    frameCond.lock()
                    outputQueue.removeAll(keepingCapacity: true)
                    waitingForOutputIDR = true
                    frameCond.broadcast()
                    frameCond.unlock()
                    lock.lock()
                    connected = false
                    mediaStarted = false
                    videoConnected = false
                    videoLostSinceUptime = nil
                    lock.unlock()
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
                if port == KoveEasyConnProtocol.portVideo {
                    var sndBuf: Int32 = 65536
                    _ = Darwin.setsockopt(clientFD, SOL_SOCKET, SO_SNDBUF, &sndBuf, socklen_t(MemoryLayout<Int32>.size))
                }
                lock.lock()
                clientFDs.append(clientFD)
                fdWriteLocks[clientFD] = NSLock()
                var needKF = false
                if port == KoveEasyConnProtocol.portVideo {
                    videoSocketFD = clientFD
                    videoConnected = true
                    videoLostSinceUptime = nil
                    needKF = connected
                }
                lock.unlock()
                if needKF {
                    onLog("450RR 亿联视频通道重连，请求立即发送关键帧")
                    forceKeyframe()
                }
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    self?.serveClient(fd: clientFD, port: port, identity: identity)
                }
            }
        }

        private func sendControlFrame(fd: Int32, command: UInt32, identifier: UInt32 = 0, payload: Data = Data()) throws {
            let wire = try KoveEasyConnProtocol.control(command, identifier: identifier, payload: payload)
            try fdWriteLocked(fd, wire)
        }

        private func sendControlJSON(fd: Int32, command: UInt32, identifier: UInt32, object: [String: Any]) throws {
            let data = try JSONSerialization.data(withJSONObject: object)
            try sendControlFrame(fd: fd, command: command, identifier: identifier, payload: data)
        }

        private func fdWriteLocked(_ fd: Int32, _ wire: Data) throws {
            lock.lock()
            let writeLock = fdWriteLocks[fd]
            lock.unlock()
            writeLock?.lock()
            defer { writeLock?.unlock() }
            try fdWriteAll(fd, wire)
        }

        private func payloadPreview(_ data: Data) -> String {
            var trimmed = data
            while trimmed.last == 0 { trimmed.removeLast() }
            if trimmed.isEmpty { return "" }
            if let s = String(data: trimmed, encoding: .utf8),
               s.unicodeScalars.allSatisfy({ $0.value >= 0x20 || $0 == "\n" || $0 == "\r" || $0 == "\t" }) {
                return String(s.prefix(160))
            }
            return trimmed.prefix(48).map { String(format: "%02X", $0) }.joined()
        }

        private func p2cExchange(
            fd: Int32,
            command: UInt32,
            payload: Data = Data(),
            timeoutSeconds: TimeInterval = 3.0
        ) throws -> KoveEasyConnProtocol.ControlFrame {
            try sendControlFrame(fd: fd, command: command, identifier: 0, payload: payload)
            return try KoveEasyConnProtocol.readControl {
                try self.fdReadExact(fd, count: $0, timeoutSeconds: timeoutSeconds)
            }
        }

        private func p2cExchangeJSON(
            fd: Int32,
            command: UInt32,
            object: [String: Any],
            timeoutSeconds: TimeInterval = 3.0
        ) throws -> KoveEasyConnProtocol.ControlFrame {
            let data = try JSONSerialization.data(withJSONObject: object)
            return try p2cExchange(fd: fd, command: command, payload: data, timeoutSeconds: timeoutSeconds)
        }

        private func runReverseControlLoop(fd: Int32) throws {
            for _ in 0..<10 {
                guard active else { return }
                lock.lock()
                let ready = hasNegotiatedCapture
                let stillOwner = reverseControlFD == fd
                lock.unlock()
                if ready || !stillOwner { break }
                Thread.sleep(forTimeInterval: 0.025)
            }

            lock.lock()
            let curW = max(240, negotiatedWidth)
            let curH = max(240, negotiatedHeight)
            lock.unlock()
            let longSide = max(240, max(curW, curH))
            let shortSide = max(240, min(curW, curH))

            let startupSteps: [(UInt32, [String: Any]?)] = [
                (KoveEasyConnProtocol.cmdAppState, ["state": 0, "msg": ""]),
                (KoveEasyConnProtocol.cmdDisplayPortrait, [
                    "displayRotation": 0, "width": shortSide, "height": longSide,
                    "enableAccessibility": false, "enableAOAHid": false, "mode": 2
                ]),
                (KoveEasyConnProtocol.cmdDisplayLandscape, [
                    "displayRotation": 1, "width": longSide, "height": shortSide,
                    "enableAccessibility": false, "enableAOAHid": false, "mode": 1
                ]),
                (KoveEasyConnProtocol.cmdDisplaySync, nil),
                (KoveEasyConnProtocol.cmdMaskVisible, ["isMaskVisible": false]),
                (KoveEasyConnProtocol.cmdMirrorControl, ["control": 1])
            ]

            for (cmd, obj) in startupSteps {
                guard active else { return }
                do {
                    let reply: KoveEasyConnProtocol.ControlFrame
                    if let obj {
                        reply = try p2cExchangeJSON(fd: fd, command: cmd, object: obj, timeoutSeconds: 3.0)
                    } else {
                        reply = try p2cExchange(fd: fd, command: cmd, timeoutSeconds: 3.0)
                    }
                    if reply.command != (cmd &+ 1) {
                        onLog(String(format: "EasyConn P2C 0x%05X 仪表回复 0x%08X", cmd, reply.command))
                    }
                } catch KoveProtocolError.timeout {
                    onLog(String(format: "EasyConn P2C 0x%05X 等待仪表回复超时，转入保活阶段", cmd))
                    break
                }
            }

            onLog("EasyConn 反向控制通道(0x20000)串行初始化完成(\(longSide)×\(shortSide))，启动 2s 保活心跳")

            var lastSentDims = (curW, curH)
            var loggedFirstHB = false
            var heartbeatEnabled = true

            while active {
                lock.lock()
                let isOwner = (reverseControlFD == fd)
                lock.unlock()
                guard isOwner else { return }

                for _ in 0..<20 {
                    guard active else { return }
                    lock.lock()
                    let stillOwner = (reverseControlFD == fd)
                    lock.unlock()
                    guard stillOwner else { return }
                    Thread.sleep(forTimeInterval: 0.1)
                }

                lock.lock()
                let curDims = (max(240, negotiatedWidth), max(240, negotiatedHeight))
                let negotiated = hasNegotiatedCapture
                lock.unlock()
                if negotiated && (curDims.0 != lastSentDims.0 || curDims.1 != lastSentDims.1) {
                    lastSentDims = curDims
                    let nextLong = max(240, max(curDims.0, curDims.1))
                    let nextShort = max(240, min(curDims.0, curDims.1))
                    _ = try p2cExchangeJSON(fd: fd, command: KoveEasyConnProtocol.cmdDisplayPortrait, object: [
                        "displayRotation": 0, "width": nextShort, "height": nextLong,
                        "enableAccessibility": false, "enableAOAHid": false, "mode": 2
                    ])
                    _ = try p2cExchangeJSON(fd: fd, command: KoveEasyConnProtocol.cmdDisplayLandscape, object: [
                        "displayRotation": 1, "width": nextLong, "height": nextShort,
                        "enableAccessibility": false, "enableAOAHid": false, "mode": 1
                    ])
                    _ = try p2cExchange(fd: fd, command: KoveEasyConnProtocol.cmdDisplaySync)
                }

                if heartbeatEnabled {
                    let hbReply = try p2cExchange(fd: fd, command: KoveEasyConnProtocol.cmdHeartbeat, timeoutSeconds: 4.0)
                    if hbReply.command == KoveEasyConnProtocol.cmdUnsupported {
                        heartbeatEnabled = false
                        onLog("EasyConn 反向通道(0x20000)仪表不支持心跳(0x80000010)，改为静默保持连接")
                    } else if !loggedFirstHB {
                        loggedFirstHB = true
                        onLog(String(format: "EasyConn 反向通道(0x20000)心跳首包应答正常 (0x%08X)", hbReply.command))
                    }
                } else {
                    _ = try KoveEasyConnProtocol.readControl { try self.fdReadExact(fd, count: $0) }
                }
            }
        }

        private func serveClient(fd: Int32, port: UInt16, identity: KoveEasyConnIdentity) {
            var channelLabel = port == KoveEasyConnProtocol.portVideo
                ? "10920(视频流)"
                : (port == KoveEasyConnProtocol.portMedia ? "10921(媒体控制)" : "10922(控制)")
            var loggedAuxDataStart = false
            var loggedFirstAuxPull = false
            var loggedFirstVideoFrame = false
            defer {
                lock.lock()
                fdWriteLocks.removeValue(forKey: fd)
                clientFDs.removeAll { $0 == fd }
                if fd == reverseControlFD { reverseControlFD = -1 }
                if fd == primaryControlFD {
                    primaryControlFD = -1
                    connected = false
                }
                if port == KoveEasyConnProtocol.portVideo && fd == videoSocketFD {
                    videoSocketFD = -1
                    videoConnected = false
                    if connected && videoLostSinceUptime == nil {
                        videoLostSinceUptime = ProcessInfo.processInfo.systemUptime
                    }
                }
                lock.unlock()
                _ = Darwin.shutdown(fd, SHUT_RDWR)
                _ = Darwin.close(fd)
            }
            do {
                if port == KoveEasyConnProtocol.portControl {
                    while active {
                        let req = try KoveEasyConnProtocol.readControl { try self.fdReadExact(fd, count: $0) }
                        if req.command == KoveEasyConnProtocol.cmdUnsupported || (req.command & 0x0F) == 1 {
                            continue
                        }
                        switch req.command {
                        case KoveEasyConnProtocol.cmdChannelControl:
                            channelLabel = "10922(C2P/0x10000)"
                            lock.lock()
                            primaryControlFD = fd
                            lock.unlock()
                            try sendControlFrame(fd: fd, command: req.command &+ 1, identifier: req.identifier)
                        case KoveEasyConnProtocol.cmdChannelData:
                            channelLabel = "10922(P2C/0x20000)"
                            lock.lock()
                            reverseControlFD = fd
                            lock.unlock()
                            try sendControlFrame(fd: fd, command: req.command &+ 1, identifier: req.identifier)
                            try runReverseControlLoop(fd: fd)
                            return
                        case KoveEasyConnProtocol.cmdQuerySpeed, KoveEasyConnProtocol.cmdRunningLog,
                             KoveEasyConnProtocol.cmdHeartbeat:
                            try sendControlFrame(fd: fd, command: req.command &+ 1, identifier: req.identifier)
                        case KoveEasyConnProtocol.cmdTimeQuery:
                            let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
                            let offsetMs = Int64(TimeZone.current.secondsFromGMT()) * 1_000
                            try sendControlJSON(fd: fd, command: req.command &+ 1, identifier: req.identifier, object: [
                                "time": nowMs,
                                "currentTime": nowMs + offsetMs,
                                "currentTimeZone": TimeZone.current.identifier
                            ])
                        case KoveEasyConnProtocol.cmdClientInfo:
                            let obj = KoveEasyConnProtocol.trimNullJSONObject(req.payload) ?? [:]
                            let huid = (obj["HUID"] ?? obj["huid"]).map { "\($0)" } ?? ""
                            guard !huid.isEmpty else { throw KoveProtocolError.protocolFailure("EasyConn 缺少 HUID") }
                            let sig = try identity.signRawHuid(huid)
                            lock.lock()
                            let pkg = activePackageName.isEmpty ? "net.easyconn.carman" : activePackageName
                            lock.unlock()
                            let replyObj: [String: Any] = [
                                "pxcVersion": "1.0.2",
                                "phoneUUID": identity.phoneID,
                                "phoneBrand": "Android",
                                "phoneModel": UIDevice.current.model,
                                "phoneOsVersion": UIDevice.current.systemVersion,
                                "phoneOs": "Android",
                                "package": pkg,
                                "versionCode": 10100,
                                "token": 0,
                                "pubkey": try identity.publicKeySPKI().base64EncodedString(),
                                "encryptedHUID": sig.base64EncodedString(),
                                "bluetoothName": "MoTou",
                                "supportH264IFrame": true,
                                "supportFunction": 128,
                                "mirrorRequestReconnect": true,
                                "appVersionFingerPrint": "motou"
                            ]
                            try sendControlJSON(fd: fd, command: req.command &+ 1, identifier: req.identifier, object: replyObj)
                            onLog("EasyConn 身份认证通过 HUID=\(huid)")
                        case KoveEasyConnProtocol.cmdCheckSN:
                            let obj = KoveEasyConnProtocol.trimNullJSONObject(req.payload) ?? [:]
                            let sn = obj["sn"].map { "\($0)" } ?? ""
                            try sendControlFrame(fd: fd, command: req.command &+ 1, identifier: req.identifier)
                            try sendControlJSON(fd: fd, command: KoveEasyConnProtocol.cmdCheckSNResult, identifier: req.identifier, object: [
                                "isOk": true, "errCode": 0, "errMsg": "", "id": sn, "client_set": "easy_conn"
                            ])
                        default:
                            let preview = payloadPreview(req.payload)
                            onLog(String(format: "EasyConn C2P cmd=0x%08X id=%u body=%@", req.command, req.identifier, preview))
                            try sendControlFrame(fd: fd, command: req.command &+ 1, identifier: req.identifier)
                        }
                    }
                } else {
                    while active {
                        let req = try KoveEasyConnProtocol.readAuxiliary { try self.fdReadExact(fd, count: $0) }
                        switch req.command {
                        case KoveEasyConnProtocol.auxConfigCapture:
                            let cfg = try KoveEasyConnProtocol.CaptureConfiguration.parse(req.payload)
                            let targetW = lockCustomResolution ? defaultWidth : cfg.width
                            let targetH = lockCustomResolution ? defaultHeight : cfg.height
                            lock.lock()
                            let dimsChanged = (negotiatedWidth != targetW || negotiatedHeight != targetH || negotiatedFPS != cfg.fps)
                            negotiatedWidth = targetW
                            negotiatedHeight = targetH
                            negotiatedFPS = cfg.fps
                            hasNegotiatedCapture = true
                            if dimsChanged {
                                encoderNeedsReset = true
                            }
                            lock.unlock()
                            var p = Data()
                            KoveEasyConnProtocol.appendLE(cfg.encoder, to: &p)
                            KoveEasyConnProtocol.appendLE(UInt16(targetW), to: &p)
                            KoveEasyConnProtocol.appendLE(UInt16(targetH), to: &p)
                            p.append(cfg.extensionFlag)
                            try fdWriteLocked(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token, payload: p))
                            forceKeyframe()
                            if lockCustomResolution {
                                onLog("450RR 亿联协商画幅：仪表建议 \(cfg.width)×\(cfg.height) → 已按自定义分辨率锁定 \(targetW)×\(targetH) @ \(cfg.fps) FPS (ext=\(cfg.extensionFlag))")
                            } else {
                                onLog("450RR 亿联协商画幅：\(cfg.width)×\(cfg.height) @ \(cfg.fps) FPS (ext=\(cfg.extensionFlag))")
                            }
                        case KoveEasyConnProtocol.auxScreenEvent:
                            break
                        case KoveEasyConnProtocol.auxGetVersion:
                            var p = Data()
                            KoveEasyConnProtocol.appendLE(UInt32(3), to: &p)
                            KoveEasyConnProtocol.appendLE(UInt32(1), to: &p)
                            try fdWriteLocked(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token, payload: p))
                        case KoveEasyConnProtocol.auxMediaHeartbeat:
                            try fdWriteLocked(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token))
                        case KoveEasyConnProtocol.auxConfigExtend:
                            let json = Data("{\"state\":0,\"supportFunction\":128}".utf8)
                            try fdWriteLocked(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token, payload: json))
                        case KoveEasyConnProtocol.auxDataStart:
                            lock.lock(); mediaStarted = true; lock.unlock()
                            try fdWriteLocked(fd, try KoveEasyConnProtocol.auxiliary(req.command &+ 1, token: req.token))
                            forceKeyframe()
                            if !loggedAuxDataStart {
                                loggedAuxDataStart = true
                                onLog("450RR 亿联收到媒体推流启动 (AUX_DATA_START)")
                            }
                        case KoveEasyConnProtocol.auxDataNext:
                            if !loggedFirstAuxPull {
                                loggedFirstAuxPull = true
                                onLog("450RR 亿联开始拉取视频帧 (AUX_DATA_NEXT)")
                            }
                            frameCond.lock()
                            if outputQueue.isEmpty && active {
                                _ = frameCond.wait(until: Date().addingTimeInterval(0.045))
                            }
                            let nextFrame: QueuedH264Frame? = outputQueue.isEmpty ? nil : outputQueue.removeFirst()
                            frameCond.unlock()
                            if let nextFrame {
                                let wire = try KoveEasyConnProtocol.h264Packet(nextFrame.data)
                                try fdWriteLocked(fd, wire)
                                lock.lock()
                                framesSent += 1
                                bytesSent += Int64(nextFrame.data.count)
                                let curFrames = framesSent
                                let curSummary = currentSummary
                                lock.unlock()
                                if !loggedFirstVideoFrame {
                                    loggedFirstVideoFrame = true
                                    onLog("450RR 亿联已送出首帧 H.264 (\(nextFrame.data.count)B)")
                                }
                                if curFrames == 1 || curFrames % 30 == 0 {
                                    publishState(curSummary, peerIP: nil)
                                }
                            } else {
                                // 队列暂空时标准返回 4 字节 0，绝不重复回放过期 IDR 破坏 P 帧参考链
                                try fdWriteLocked(fd, Data([0, 0, 0, 0]))
                            }
                        default:
                            onLog(String(format: "EasyConn AUX unknown cmd=0x%04X (%dB) on port %u", req.command, req.payload.count, port))
                            try fdWriteLocked(fd, try KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.auxUnsupported, token: req.token))
                        }
                    }
                }
            } catch {
                if active {
                    onLog("EasyConn \(channelLabel) 通道结束: \(error.localizedDescription)")
                }
            }
        }

        private func fdReadExact(_ fd: Int32, count: Int, timeoutSeconds: TimeInterval? = nil) throws -> Data {
            if count <= 0 { return Data() }
            let deadline = timeoutSeconds.map { ProcessInfo.processInfo.systemUptime + $0 }
            var buf = Data(count: count)
            var off = 0
            try buf.withUnsafeMutableBytes { raw in
                guard let base = raw.baseAddress else { return }
                while off < count {
                    guard active else { throw KoveProtocolError.closed }
                    var waitMs: Int32 = 500
                    if let deadline {
                        let remaining = deadline - ProcessInfo.processInfo.systemUptime
                        guard remaining > 0 else { throw KoveProtocolError.timeout("EasyConn 读取超时") }
                        waitMs = Int32(max(10, min(500, Int(remaining * 1000))))
                    }
                    var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
                    let r = Darwin.poll(&pfd, 1, waitMs)
                    if r == 0 {
                        if let deadline, ProcessInfo.processInfo.systemUptime >= deadline {
                            throw KoveProtocolError.timeout("EasyConn 读取超时")
                        }
                        continue
                    }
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
            fdWriteLocks.removeAll()
            primaryControlFD = -1
            reverseControlFD = -1
            hasNegotiatedCapture = false
            videoSocketFD = -1
            videoLostSinceUptime = nil
            let l = listeningFDs; listeningFDs.removeAll()
            let c = clientFDs; clientFDs.removeAll()
            lock.unlock()
            for fd in c where fd >= 0 { _ = Darwin.shutdown(fd, SHUT_RDWR); _ = Darwin.close(fd) }
            for fd in l where fd >= 0 { _ = Darwin.shutdown(fd, SHUT_RDWR); _ = Darwin.close(fd) }
        }
    }
}
