import Accelerate
import CoreImage
import CoreMedia
import Foundation
import ImageIO
import UniformTypeIdentifiers
import VideoToolbox

/// 凯越全系尔雅（Erya）双模推流输出（支持 2026 450RR 曼岛二代 H.264 及全系 JPEG 420/422 + 老款 UDP）：
/// - 根据仪表 13 字节 `OK` 动态分流：
///   - `bitRate == 420 || bitRate == 422` → 自适应 CPU `vImage` JPEG 编码 + ACK 逐帧流控 + 静帧保活；
///   - 其余值（如 450RR 曼岛2 `640×352 @ 30fps, 2000kbps`）→ VideoToolbox H.264 硬件编码（2s GOP，独立 SPS/PPS+IDR）→ `KoveEryaConnection.sendH264`；
/// - 同时支持 CarPlay 与 ReplayKit 手机屏幕镜像（带 `aspectFit` 和 4 方向实时旋转）。
final class KoveEryaOutput {
    private let decodeQueue = DispatchQueue(label: "MoTou.koveErya.decode", qos: .userInitiated)
    private let encodeQueue = DispatchQueue(label: "MoTou.koveErya.encode", qos: .userInitiated)
    private var session: Session?

    deinit { stop() }

    func start(
        targetIP: String,
        videoPort: UInt16 = KoveEryaProtocol.defaultVideoPort,
        controlPort: UInt16 = KoveEryaProtocol.defaultControlPort,
        useTcpControl: Bool = true,
        useTcpVideo: Bool = true,
        streamWidth: Int = 640,
        streamHeight: Int = 352,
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
            decodeQueue: decodeQueue,
            encodeQueue: encodeQueue,
            targetIP: targetIP,
            videoPort: videoPort,
            controlPort: controlPort,
            useTcpControl: useTcpControl,
            useTcpVideo: useTcpVideo,
            streamWidth: streamWidth,
            streamHeight: streamHeight,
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

    func hintEndpoint(
        ip: String,
        videoPort: UInt16? = nil,
        controlPort: UInt16? = nil,
        useTcpControl: Bool? = nil,
        useTcpVideo: Bool? = nil
    ) {
        session?.hintEndpoint(ip: ip, videoPort: videoPort, controlPort: controlPort,
                              useTcpControl: useTcpControl, useTcpVideo: useTcpVideo)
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
        decodeQueue.async { previous.closeDecoder() }
        encodeQueue.async { previous.closeEncoders() }
    }

    private final class Session: @unchecked Sendable {
        let decodeQueue: DispatchQueue
        let encodeQueue: DispatchQueue
        let targetIP: String
        let videoPort: UInt16
        let controlPort: UInt16
        let useTcpControl: Bool
        let useTcpVideo: Bool
        let streamWidth: Int
        let streamHeight: Int
        let viewportTop: Int
        let viewportHeight: Int
        let lockCustomResolution: Bool
        let aspectFit: Bool
        let onState: (String) -> Void
        let onSnapshot: (SiqiClusterSnapshot) -> Void
        let onLog: (String) -> Void
        let requestKeyframe: () -> Void

        private let lock = NSLock()
        private let conn = KoveEryaConnection()
        private var cancelled = false
        private var queued = 0
        private var skipping = false
        private var currentPeerIP = ""

        // Negotiated runtime parameters
        private var isH264Mode = true
        private var outputWidth = 640
        private var outputHeight = 352
        private var outputFPS = 30
        private var outputBitrateBps = 2_000_000
        private var needEncoderKeyframe = true

        // Decode-queue state
        private var parameters = VideoParameterSets(codec: .h264)
        private var waitingForIDR = true
        private var decoder: TailingH264Decoder?
        private var decoded: CVPixelBuffer?
        private var decodeError: Error?
        private var lastCodecFailureUptime = -Double.infinity

        // Latest-frame handoff slot
        private var latestPixelBuffer: CVPixelBuffer?
        private var latestOrientation: CGImagePropertyOrientation = .up
        private var latestFrameSeq: UInt64 = 0
        private var lastEncodedSeq: UInt64 = 0
        private var encodeScheduled = false
        private var delayedWakeScheduled = false

        // Encode-queue state (H.264 VideoToolbox + JPEG fallback)
        private lazy var ciContext = CIContext(options: [.useSoftwareRenderer: true, .cacheIntermediates: false])
        private var h264Encoder: H264Encoder?
        private var h264EncoderConfig: (w: Int, h: Int, fps: Int, bps: Int) = (0, 0, 0, 0)
        private var pixelBufferPool: CVPixelBufferPool?
        private var poolSize: (w: Int, h: Int) = (0, 0)
        private var jpegContext: CGContext?
        private var jpegContextSize: (w: Int, h: Int) = (0, 0)
        private var adaptiveJpegQuality: Double = 0.55
        private var latestJPEG: Data?
        private var lastEncodedUptime = -Double.infinity
        private var lastSentJPEGUptime = -Double.infinity
        private var frameCounter: Int64 = 0
        private var lastSentFrames: Int64 = 0
        private var lastSentBytes: Int64 = 0
        private var currentSummary = "等待连接凯越尔雅仪表"

        private static let jpegUTI: CFString = {
            if #available(iOS 14.0, macOS 11.0, *) {
                return UTType.jpeg.identifier as CFString
            }
            return "public.jpeg" as CFString
        }()

        init(
            decodeQueue: DispatchQueue,
            encodeQueue: DispatchQueue,
            targetIP: String,
            videoPort: UInt16,
            controlPort: UInt16,
            useTcpControl: Bool,
            useTcpVideo: Bool,
            streamWidth: Int,
            streamHeight: Int,
            viewportTop: Int,
            viewportHeight: Int,
            lockCustomResolution: Bool,
            aspectFit: Bool,
            onState: @escaping (String) -> Void,
            onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
            onLog: @escaping (String) -> Void,
            requestKeyframe: @escaping () -> Void
        ) {
            self.decodeQueue = decodeQueue
            self.encodeQueue = encodeQueue
            self.targetIP = targetIP
            self.videoPort = videoPort
            self.controlPort = controlPort
            self.useTcpControl = useTcpControl
            self.useTcpVideo = useTcpVideo
            self.streamWidth = streamWidth
            self.streamHeight = streamHeight
            self.viewportTop = viewportTop
            self.viewportHeight = viewportHeight
            self.lockCustomResolution = lockCustomResolution
            self.aspectFit = aspectFit
            self.onState = onState
            self.onSnapshot = onSnapshot
            self.onLog = onLog
            self.requestKeyframe = requestKeyframe
            self.currentPeerIP = targetIP
            self.outputWidth = streamWidth
            self.outputHeight = streamHeight
        }

        private var active: Bool {
            lock.lock(); defer { lock.unlock() }
            return !cancelled
        }

        func start() {
            let stateUpdate: (String) -> Void = { [weak self] msg in
                guard let self, self.active else { return }
                self.lock.lock()
                self.currentSummary = msg
                let isConn = self.conn.isConnected
                let f = self.lastSentFrames
                let b = self.lastSentBytes
                let peer = self.currentPeerIP
                self.lock.unlock()
                let snap = SiqiClusterSnapshot(
                    isRunning: true,
                    controlConnected: isConn,
                    videoActive: isConn,
                    peerIP: peer.isEmpty ? nil : peer,
                    framesStreamed: f,
                    bytesStreamed: b,
                    summary: msg
                )
                DispatchQueue.main.async { [weak self] in
                    self?.onState(msg)
                    self?.onSnapshot(snap)
                }
            }

            let statsUpdate: (Int64, Int64) -> Void = { [weak self] frames, bytes in
                guard let self, self.active else { return }
                self.lock.lock()
                self.lastSentFrames = frames
                self.lastSentBytes = bytes
                let isConn = self.conn.isConnected
                let sum = self.currentSummary
                let peer = self.currentPeerIP
                self.lock.unlock()
                let snap = SiqiClusterSnapshot(
                    isRunning: true,
                    controlConnected: isConn,
                    videoActive: isConn,
                    peerIP: peer.isEmpty ? nil : peer,
                    framesStreamed: frames,
                    bytesStreamed: bytes,
                    summary: sum
                )
                DispatchQueue.main.async { [weak self] in
                    self?.onSnapshot(snap)
                }
            }

            conn.onReadyForNextFrame = { [weak self] in
                self?.scheduleEncodeIfReady()
            }
            conn.onNeedKeyframe = { [weak self] in
                guard let self, self.active else { return }
                self.lock.lock()
                self.needEncoderKeyframe = true
                self.lock.unlock()
                self.requestKeyframe()
                self.scheduleEncodeIfReady()
            }

            conn.start(
                targetIP: targetIP,
                videoPort: videoPort,
                controlPort: controlPort,
                useTcpControl: useTcpControl,
                useTcpVideo: useTcpVideo,
                requestWidth: streamWidth,
                requestHeight: streamHeight,
                onConnected: { [weak self] params, label in
                    guard let self, self.active else { return }
                    let targetW = self.lockCustomResolution ? max(16, self.streamWidth) : params.width
                    let targetH = self.lockCustomResolution ? max(16, self.streamHeight) : params.height
                    self.lock.lock()
                    self.isH264Mode = params.isH264Mode
                    self.outputWidth = targetW
                    self.outputHeight = targetH
                    self.outputFPS = params.effectiveFPS
                    self.outputBitrateBps = params.h264BitrateBps
                    self.needEncoderKeyframe = true
                    self.lastSentJPEGUptime = -Double.infinity
                    self.lock.unlock()
                    let modeTag = params.isH264Mode ? "H.264 \(params.h264BitrateBps / 1000)kbps" : "JPEG \(params.bitRate)"
                    stateUpdate("已连接 \(label) (\(targetW)×\(targetH)@\(params.effectiveFPS)fps \(modeTag))")
                    self.requestKeyframe()
                    self.scheduleEncodeIfReady()
                },
                onDisconnected: { reason in
                    stateUpdate("尔雅仪表已断开：\(reason)")
                },
                onStatus: stateUpdate,
                onLog: onLog,
                onStats: statsUpdate
            )
            startJpegKeepAliveLoop()
        }

        func hintEndpoint(ip: String, videoPort: UInt16?, controlPort: UInt16?, useTcpControl: Bool?, useTcpVideo: Bool?) {
            let clean = ip.trimmingCharacters(in: .whitespacesAndNewlines)
            if !clean.isEmpty {
                lock.lock(); currentPeerIP = clean; lock.unlock()
            }
            conn.hintEndpoint(ip: clean, videoPort: videoPort, controlPort: controlPort,
                              useTcpControl: useTcpControl, useTcpVideo: useTcpVideo)
        }

        func forceKeyframe() {
            guard active else { return }
            lock.lock()
            needEncoderKeyframe = true
            lastSentJPEGUptime = -Double.infinity
            lock.unlock()
            requestKeyframe()
            scheduleEncodeIfReady()
        }

        func cancel() {
            lock.lock()
            cancelled = true
            latestPixelBuffer = nil
            latestJPEG = nil
            lock.unlock()
            conn.onReadyForNextFrame = nil
            conn.onNeedKeyframe = nil
            conn.stop()
        }

        func append(_ data: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
            lock.lock()
            guard !cancelled, conn.isConnected else {
                lock.unlock()
                return
            }
            if queued >= 10 {
                let needKF = !skipping
                skipping = true
                lock.unlock()
                if needKF { requestKeyframe() }
                return
            }
            if skipping && !keyframe {
                lock.unlock()
                return
            }
            skipping = false
            queued += 1
            lock.unlock()

            decodeQueue.async { [weak self] in
                guard let self else { return }
                defer {
                    self.lock.lock()
                    self.queued = max(0, self.queued - 1)
                    self.lock.unlock()
                }
                guard self.active else { return }
                self.decodeFrame(data, keyframe: keyframe, orientation: orientation)
            }
        }

        private func decodeFrame(_ accessUnit: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
            guard active, conn.isConnected else { return }
            do {
                var picture: [Data] = []
                var changed = false
                for unit in try AnnexB.units(in: accessUnit) {
                    if VideoCodec.h264.parameterSet(unit) != nil {
                        if parameters.absorb(unit) { changed = true }
                    } else {
                        picture.append(unit)
                    }
                }
                if decoder == nil || waitingForIDR || changed {
                    guard parameters.isComplete, keyframe, !picture.isEmpty else {
                        if keyframe { requestKeyframe() }
                        return
                    }
                    let now = ProcessInfo.processInfo.systemUptime
                    guard now - lastCodecFailureUptime >= 0.5 else {
                        requestKeyframe()
                        return
                    }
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
                    waitingForIDR = false
                }
                guard !picture.isEmpty, let decoder else { return }
                lock.lock(); decoded = nil; decodeError = nil; lock.unlock()
                try decoder.decode(
                    AnnexB.lengthPrefixed(picture),
                    presentationTimeMicroseconds: Int64(ProcessInfo.processInfo.systemUptime * 1_000_000),
                    isKeyframe: keyframe
                )
                decoder.waitForFrames()
                lock.lock()
                let pixelBuffer = decoded
                let err = decodeError
                decoded = nil
                decodeError = nil
                lock.unlock()
                if let err { throw err }
                guard let pixelBuffer else { return }

                lock.lock()
                latestPixelBuffer = pixelBuffer
                latestOrientation = orientation
                latestFrameSeq &+= 1
                lock.unlock()
                scheduleEncodeIfReady()
            } catch {
                decoder?.invalidate()
                decoder = nil
                waitingForIDR = true
                lastCodecFailureUptime = ProcessInfo.processInfo.systemUptime
                requestKeyframe()
            }
        }

        private func scheduleEncodeIfReady() {
            lock.lock()
            let canPush = isH264Mode ? conn.isConnected : conn.canSendNextFrame
            guard !cancelled, !encodeScheduled, canPush,
                  latestPixelBuffer != nil, latestFrameSeq != lastEncodedSeq else {
                lock.unlock()
                return
            }
            encodeScheduled = true
            lock.unlock()

            encodeQueue.async { [weak self] in
                self?.encodeLatestOnQueue()
            }
        }

        private func encodeLatestOnQueue() {
            while true {
                lock.lock()
                let h264 = isH264Mode
                let canPush = h264 ? conn.isConnected : conn.canSendNextFrame
                guard !cancelled, canPush, let pixelBuffer = latestPixelBuffer, latestFrameSeq != lastEncodedSeq else {
                    encodeScheduled = false
                    lock.unlock()
                    return
                }
                let fps = max(1, outputFPS)
                let minInterval = 1.0 / Double(fps)
                let now = ProcessInfo.processInfo.systemUptime
                let elapsed = now - lastEncodedUptime
                if elapsed < minInterval - 0.002 {
                    let wait = minInterval - elapsed
                    encodeScheduled = false
                    let arm = !delayedWakeScheduled
                    if arm { delayedWakeScheduled = true }
                    lock.unlock()
                    if arm {
                        encodeQueue.asyncAfter(deadline: .now() + wait) { [weak self] in
                            guard let self else { return }
                            self.lock.lock(); self.delayedWakeScheduled = false; self.lock.unlock()
                            self.scheduleEncodeIfReady()
                        }
                    }
                    return
                }
                let seq = latestFrameSeq
                let orient = latestOrientation
                let tw = max(16, outputWidth & ~1)
                let th = max(16, outputHeight & ~1)
                let bps = outputBitrateBps
                let forceKF = needEncoderKeyframe
                if forceKF { needEncoderKeyframe = false }
                lock.unlock()

                if h264 {
                    encodeAndSendH264(pixelBuffer: pixelBuffer, orientation: orient, width: tw, height: th,
                                      fps: fps, bitrate: bps, forceKeyframe: forceKF)
                    lastEncodedUptime = ProcessInfo.processInfo.systemUptime
                } else {
                    if let jpeg = encodeAdaptiveJPEG(pixelBuffer: pixelBuffer, orientation: orient, width: tw, height: th) {
                        let doneAt = ProcessInfo.processInfo.systemUptime
                        lastEncodedUptime = doneAt
                        conn.sendJPEG(jpeg)
                        lock.lock()
                        latestJPEG = jpeg
                        lastSentJPEGUptime = doneAt
                        lock.unlock()
                    }
                }

                lock.lock()
                lastEncodedSeq = seq
                let moreReady = !cancelled && latestFrameSeq != lastEncodedSeq && (isH264Mode ? conn.isConnected : conn.canSendNextFrame)
                if !moreReady { encodeScheduled = false }
                lock.unlock()
                if !moreReady { return }
            }
        }

        private func encodeAndSendH264(
            pixelBuffer: CVPixelBuffer,
            orientation: CGImagePropertyOrientation,
            width: Int,
            height: Int,
            fps: Int,
            bitrate: Int,
            forceKeyframe: Bool
        ) {
            do {
                if h264Encoder == nil || h264EncoderConfig != (width, height, fps, bitrate) {
                    h264Encoder?.invalidate()
                    // Spec: KEY_I_FRAME_INTERVAL = 2s, Baseline profile, SPS/PPS prepended to IDR
                    h264Encoder = try H264Encoder(
                        width: width,
                        height: height,
                        fps: fps,
                        bitrate: bitrate,
                        keyframeIntervalSeconds: 2
                    ) { [weak self] result in
                        guard let self, self.active else { return }
                        if case .success(let frame) = result {
                            self.conn.sendH264(frame.data, isKeyframe: frame.isKeyframe)
                        }
                    }
                    h264EncoderConfig = (width, height, fps, bitrate)
                    onLog("Erya H.264 编码器就绪：\(width)×\(height)@\(fps)fps \(bitrate / 1000)kbps (GOP 2s)")
                }
                guard let canvas = composePixelBuffer(pixelBuffer, orientation: orientation, width: width, height: height) else { return }
                frameCounter += 1
                let pts = CMTime(value: frameCounter, timescale: CMTimeScale(fps))
                try h264Encoder?.encode(canvas, presentationTime: pts, forceKeyframe: forceKeyframe)
            } catch {
                onLog("Erya H.264 编码异常：\(error.localizedDescription)")
                h264Encoder?.invalidate()
                h264Encoder = nil
            }
        }

        private func composePixelBuffer(
            _ source: CVPixelBuffer,
            orientation: CGImagePropertyOrientation,
            width: Int,
            height: Int
        ) -> CVPixelBuffer? {
            if pixelBufferPool == nil || poolSize != (width, height) {
                let attrs: [CFString: Any] = [
                    kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                    kCVPixelBufferWidthKey: width,
                    kCVPixelBufferHeightKey: height,
                    kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
                    kCVPixelBufferCGImageCompatibilityKey: true,
                    kCVPixelBufferCGBitmapContextCompatibilityKey: true
                ]
                var pool: CVPixelBufferPool?
                CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attrs as CFDictionary, &pool)
                pixelBufferPool = pool
                poolSize = (width, height)
            }
            guard let pool = pixelBufferPool else { return nil }
            var outBuf: CVPixelBuffer?
            guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &outBuf) == kCVReturnSuccess,
                  let dst = outBuf else { return nil }

            let rawSrc = CIImage(cvPixelBuffer: source)
            let oriented = (orientation == .up) ? rawSrc : rawSrc.oriented(forExifOrientation: Int32(orientation.rawValue))
            let ext = oriented.extent
            guard ext.width > 1, ext.height > 1 else { return nil }

            let clampedTop = lockCustomResolution ? max(0, min(viewportTop, height - 64)) : 0
            let effH = (lockCustomResolution && viewportHeight > 0)
                ? max(64, min(viewportHeight, height - clampedTop))
                : (height - clampedTop)
            let ciOriginY = CGFloat(height - clampedTop - effH)
            let targetW = CGFloat(width)
            let targetH = CGFloat(effH)

            let scaleX: CGFloat
            let scaleY: CGFloat
            if aspectFit {
                let s = min(targetW / ext.width, targetH / ext.height)
                scaleX = s; scaleY = s
            } else {
                scaleX = targetW / ext.width
                scaleY = targetH / ext.height
            }
            let drawW = ext.width * scaleX
            let drawH = ext.height * scaleY
            let offX = (targetW - drawW) * 0.5
            let offY = ciOriginY + (targetH - drawH) * 0.5
            let bounds = CGRect(x: 0, y: 0, width: targetW, height: CGFloat(height))

            let transformed = oriented
                .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                .transformed(by: CGAffineTransform(scaleX: scaleX, y: scaleY))
                .transformed(by: CGAffineTransform(translationX: offX, y: offY))
                .cropped(to: bounds)
            let composited = transformed.composited(over: CIImage(color: .black).cropped(to: bounds))
            ciContext.render(composited, to: dst, bounds: bounds, colorSpace: CGColorSpaceCreateDeviceRGB())
            return dst
        }

        private func encodeAdaptiveJPEG(
            pixelBuffer: CVPixelBuffer,
            orientation: CGImagePropertyOrientation,
            width: Int,
            height: Int
        ) -> Data? {
            guard let pb = composePixelBuffer(pixelBuffer, orientation: orientation, width: width, height: height) else { return nil }
            let ciImg = CIImage(cvPixelBuffer: pb)
            guard let cg = ciContext.createCGImage(ciImg, from: CGRect(x: 0, y: 0, width: width, height: height)) else { return nil }
            guard var jpeg = compressCGImageToJPEG(cg, quality: adaptiveJpegQuality) else { return nil }
            if jpeg.count > 68 * 1024 && adaptiveJpegQuality > 0.43 {
                adaptiveJpegQuality = 0.42
                if let smaller = compressCGImageToJPEG(cg, quality: adaptiveJpegQuality) { jpeg = smaller }
            } else if jpeg.count > 48 * 1024 {
                adaptiveJpegQuality = max(0.42, adaptiveJpegQuality - 0.05)
            } else if jpeg.count < 20 * 1024 {
                adaptiveJpegQuality = min(0.65, adaptiveJpegQuality + 0.02)
            }
            return jpeg
        }

        private func compressCGImageToJPEG(_ cgImage: CGImage, quality: Double) -> Data? {
            let outData = NSMutableData(capacity: 40 * 1024) ?? NSMutableData()
            guard let dest = CGImageDestinationCreateWithData(outData, Self.jpegUTI, 1, nil) else { return nil }
            CGImageDestinationAddImage(dest, cgImage, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
            guard CGImageDestinationFinalize(dest) else { return nil }
            return outData as Data
        }

        private func startJpegKeepAliveLoop() {
            DispatchQueue.global(qos: .utility).async { [weak self] in
                while let self, self.active {
                    Thread.sleep(forTimeInterval: 0.3)
                    guard self.active else { break }
                    self.lock.lock()
                    let h264 = self.isH264Mode
                    let cached = self.latestJPEG
                    let lastSent = self.lastSentJPEGUptime
                    self.lock.unlock()
                    guard !h264, self.conn.isConnected, self.conn.canSendNextFrame, let cached else { continue }
                    let now = ProcessInfo.processInfo.systemUptime
                    if now - lastSent >= 1.2 {
                        self.lock.lock(); self.lastSentJPEGUptime = now; self.lock.unlock()
                        self.conn.sendJPEG(cached)
                    }
                }
            }
        }

        func closeDecoder() {
            decoder?.invalidate()
            decoder = nil
        }

        func closeEncoders() {
            h264Encoder?.invalidate()
            h264Encoder = nil
            pixelBufferPool = nil
            jpegContext = nil
        }
    }
}
