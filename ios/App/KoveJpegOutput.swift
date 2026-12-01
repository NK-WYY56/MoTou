import Accelerate
import CoreImage
import Foundation
import ImageIO
import UniformTypeIdentifiers
import VideoToolbox

/// 凯越 JPEG 仪表推流输出（兼容凯越 625X Yunmo TCP 8200 及官方 Erya 11111/11113）：
/// - 解码队列与缩放/JPEG 编码队列完全解耦，避免 30 FPS CarPlay 输入被 JPEG 编码反压导致丢帧卡顿；
/// - 使用可复用纯 CPU `vImage` 缩放缓冲与自适应字节预算 JPEG 压缩，控制单帧体积在仪表 Wi-Fi / MCU 最佳吞吐区；
/// - 仪表每回一次 ACK 即刻唤醒编码队列推送最新已解码帧，零空等延迟；锁屏/静态画面由保活循环定时补发防“加载中”。
final class KoveJpegOutput {
    private let decodeQueue = DispatchQueue(label: "MoTou.koveJpeg.decode", qos: .userInitiated)
    private let encodeQueue = DispatchQueue(label: "MoTou.koveJpeg.encode", qos: .userInitiated)
    private var session: Session?

    deinit { stop() }

    func start(
        transport: SiqiClusterTransport,
        targetIP: String,
        eryaVideoPort: UInt16,
        eryaControlPort: UInt16,
        streamWidth: Int,
        streamHeight: Int,
        viewportTop: Int = 0,
        viewportHeight: Int = 0,
        lockCustomResolution: Bool = false,
        onState: @escaping (String) -> Void,
        onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
        onLog: @escaping (String) -> Void,
        requestKeyframe: @escaping () -> Void
    ) {
        stop()
        let next = Session(
            decodeQueue: decodeQueue,
            encodeQueue: encodeQueue,
            transport: transport,
            targetIP: targetIP,
            eryaVideoPort: eryaVideoPort,
            eryaControlPort: eryaControlPort,
            streamWidth: streamWidth,
            streamHeight: streamHeight,
            viewportTop: viewportTop,
            viewportHeight: viewportHeight,
            lockCustomResolution: lockCustomResolution,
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
        decodeQueue.async { previous.closeDecoder() }
        encodeQueue.async { previous.closeEncoder() }
    }

    private final class Session: @unchecked Sendable {
        let decodeQueue: DispatchQueue
        let encodeQueue: DispatchQueue
        let transport: SiqiClusterTransport
        let targetIP: String
        let eryaVideoPort: UInt16
        let eryaControlPort: UInt16
        let streamWidth: Int
        let streamHeight: Int
        let viewportTop: Int
        let viewportHeight: Int
        let lockCustomResolution: Bool
        let onState: (String) -> Void
        let onSnapshot: (SiqiClusterSnapshot) -> Void
        let onLog: (String) -> Void
        let requestKeyframe: () -> Void

        private let lock = NSLock()
        private var cancelled = false
        private var queued = 0
        private var skipping = false

        // Decode-queue-owned H.264 decoder state
        private var parameters = VideoParameterSets(codec: .h264)
        private var waitingForIDR = true
        private var decoder: TailingH264Decoder?
        private var decoded: CVPixelBuffer?
        private var decodeError: Error?
        private var lastCodecFailureUptime = -Double.infinity
        private var lastDecodeErrorLogUptime = -Double.infinity

        // Lock-protected 1-slot handoff between decodeQueue and encodeQueue (latest frame wins)
        private var latestPixelBuffer: CVPixelBuffer?
        private var latestOrientation: CGImagePropertyOrientation = .up
        private var latestFrameSeq: UInt64 = 0
        private var lastEncodedSeq: UInt64 = 0
        private var encodeScheduled = false
        private var delayedWakeScheduled = false

        // Encode-queue-owned scaling, adaptive JPEG & telemetry state
        private lazy var ciContext = CIContext(options: [.useSoftwareRenderer: true, .cacheIntermediates: false])
        private var reusableContext: CGContext?
        private var reusableSize: (width: Int, height: Int) = (0, 0)
        private var lastEncodedUptime = -Double.infinity
        private var adaptiveQuality: Double = 0.55
        private var encodedFramesTotal: Int64 = 0
        private var statsWindowStart = ProcessInfo.processInfo.systemUptime
        private var statsWindowFrames: Int64 = 0
        private var statsWindowBytes: Int64 = 0
        private var statsWindowEncodeMs: Double = 0

        // Keepalive & connection state
        private var lastSentJPEGUptime = -Double.infinity
        private var latestJPEG: Data?
        private var targetFPS = 20
        private var conn: KoveJpegTransportConnection?
        private var lastSentFrames: Int64 = 0
        private var lastSentBytes: Int64 = 0
        private var currentSummary = "正在准备直连 JPEG 仪表"

        private static let jpegUTI: CFString = {
            if #available(iOS 14.0, macOS 11.0, *) {
                return UTType.jpeg.identifier as CFString
            }
            return "public.jpeg" as CFString
        }()

        init(
            decodeQueue: DispatchQueue,
            encodeQueue: DispatchQueue,
            transport: SiqiClusterTransport,
            targetIP: String,
            eryaVideoPort: UInt16,
            eryaControlPort: UInt16,
            streamWidth: Int,
            streamHeight: Int,
            viewportTop: Int,
            viewportHeight: Int,
            lockCustomResolution: Bool,
            onState: @escaping (String) -> Void,
            onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
            onLog: @escaping (String) -> Void,
            requestKeyframe: @escaping () -> Void
        ) {
            self.decodeQueue = decodeQueue
            self.encodeQueue = encodeQueue
            self.transport = transport
            self.targetIP = targetIP
            self.eryaVideoPort = eryaVideoPort
            self.eryaControlPort = eryaControlPort
            self.streamWidth = streamWidth
            self.streamHeight = streamHeight
            self.viewportTop = viewportTop
            self.viewportHeight = viewportHeight
            self.lockCustomResolution = lockCustomResolution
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
            let ip = targetIP.trimmingCharacters(in: .whitespacesAndNewlines)
            let resolvedIP = ip.isEmpty ? "192.168.4.1" : ip
            onLog("启动直连模式：\(transport == .erya ? "Erya \(resolvedIP):\(eryaVideoPort)/\(eryaControlPort)" : "Yunmo \(resolvedIP):8200")")

            let stateUpdate: (String) -> Void = { [weak self] msg in
                guard let self, self.active else { return }
                self.lock.lock()
                self.currentSummary = msg
                let isConn = self.conn?.isConnected ?? false
                let f = self.lastSentFrames
                let b = self.lastSentBytes
                self.lock.unlock()
                let snap = SiqiClusterSnapshot(
                    isRunning: true,
                    controlConnected: isConn,
                    videoActive: isConn,
                    peerIP: resolvedIP,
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
                let isConn = self.conn?.isConnected ?? false
                let sum = self.currentSummary
                self.lock.unlock()
                let snap = SiqiClusterSnapshot(
                    isRunning: true,
                    controlConnected: isConn,
                    videoActive: isConn,
                    peerIP: resolvedIP,
                    framesStreamed: frames,
                    bytesStreamed: bytes,
                    summary: sum
                )
                DispatchQueue.main.async { [weak self] in
                    self?.onSnapshot(snap)
                }
            }

            if transport == .erya {
                let erya = KoveEryaConnection()
                erya.onReadyForNextFrame = { [weak self] in
                    self?.scheduleEncodeIfReady()
                }
                conn = erya
                erya.start(
                    targetIP: resolvedIP,
                    videoPort: eryaVideoPort,
                    controlPort: eryaControlPort,
                    requestWidth: streamWidth,
                    requestHeight: streamHeight,
                    onConnected: { [weak self] w, h, fps, label in
                        guard let self, self.active else { return }
                        self.lock.lock()
                        self.targetFPS = max(1, fps)
                        self.lastSentJPEGUptime = -Double.infinity
                        self.lock.unlock()
                        stateUpdate("已连接 \(label) (\(w)×\(h) @ 最高 \(fps) FPS)")
                        self.requestKeyframe()
                        self.scheduleEncodeIfReady()
                    },
                    onDisconnected: { reason in
                        stateUpdate("Erya 已断开：\(reason)")
                    },
                    onStatus: stateUpdate,
                    onLog: onLog,
                    onStats: statsUpdate
                )
            } else {
                let yunmo = KoveYunmoConnection()
                yunmo.onReadyForNextFrame = { [weak self] in
                    self?.scheduleEncodeIfReady()
                }
                conn = yunmo
                yunmo.start(
                    targetIP: resolvedIP,
                    onConnected: { [weak self] w, h, fps, label in
                        guard let self, self.active else { return }
                        self.lock.lock()
                        self.targetFPS = max(1, fps)
                        self.lastSentJPEGUptime = -Double.infinity
                        self.lock.unlock()
                        stateUpdate("已连接 \(label) (\(w)×\(h) @ 最高 \(fps) FPS)")
                        self.requestKeyframe()
                        self.scheduleEncodeIfReady()
                    },
                    onDisconnected: { reason in
                        stateUpdate("Yunmo 已断开：\(reason)")
                    },
                    onStatus: stateUpdate,
                    onLog: onLog,
                    onStats: statsUpdate
                )
            }
            startKeepAliveLoop()
        }

        /// 锁屏或 CarPlay 画面静止时定时补发最近一帧 JPEG，避免 Yunmo/Erya 仪表超时进入“加载中”。
        private func startKeepAliveLoop() {
            DispatchQueue.global(qos: .utility).async { [weak self] in
                while let self, self.active {
                    Thread.sleep(forTimeInterval: 0.25)
                    guard self.active else { break }
                    self.lock.lock()
                    let currentConn = self.conn
                    let cached = self.latestJPEG
                    let lastSent = self.lastSentJPEGUptime
                    self.lock.unlock()
                    guard let currentConn, currentConn.isConnected, currentConn.canSendNextFrame,
                          let cached else { continue }
                    let now = ProcessInfo.processInfo.systemUptime
                    if now - lastSent >= 1.2 {
                        self.lock.lock()
                        self.lastSentJPEGUptime = now
                        self.lock.unlock()
                        currentConn.sendJPEG(cached)
                    }
                }
            }
        }

        func forceKeyframe() {
            guard active else { return }
            lock.lock()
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
            let currentConn = conn
            conn = nil
            lock.unlock()
            currentConn?.onReadyForNextFrame = nil
            currentConn?.stop()
        }

        func append(_ data: Data, keyframe: Bool, orientation: CGImagePropertyOrientation = .up) {
            lock.lock()
            let canRun = !cancelled && (conn?.isConnected ?? false)
            if !canRun {
                lock.unlock()
                return
            }
            // Decode queue only runs lightweight H.264 decode (no JPEG work); allow generous headroom
            // so transient scheduling jitter never triggers unnecessary IDR-drop stalls.
            if queued >= 12 {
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
            lock.lock()
            let isConnected = !cancelled && (conn?.isConnected ?? false)
            lock.unlock()
            guard isConnected else { return }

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
                lock.lock()
                decoded = nil
                decodeError = nil
                lock.unlock()
                let now = ProcessInfo.processInfo.systemUptime
                lastCodecFailureUptime = now
                if now - lastDecodeErrorLogUptime >= 2.0 {
                    lastDecodeErrorLogUptime = now
                    onLog("JPEG 仪表解码恢复中：\(error.localizedDescription)")
                }
                requestKeyframe()
            }
        }

        private func scheduleEncodeIfReady() {
            lock.lock()
            guard !cancelled, !encodeScheduled,
                  let currentConn = conn, currentConn.isConnected, currentConn.canSendNextFrame,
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
                guard !cancelled, let currentConn = conn, currentConn.isConnected, currentConn.canSendNextFrame,
                      let pixelBuffer = latestPixelBuffer, latestFrameSeq != lastEncodedSeq else {
                    encodeScheduled = false
                    lock.unlock()
                    return
                }
                let fps = max(1, targetFPS)
                let minInterval = 1.0 / Double(fps)
                let now = ProcessInfo.processInfo.systemUptime
                let elapsed = now - lastEncodedUptime
                if elapsed < minInterval - 0.002 {
                    let wait = minInterval - elapsed
                    encodeScheduled = false
                    let shouldArmTimer = !delayedWakeScheduled
                    if shouldArmTimer { delayedWakeScheduled = true }
                    lock.unlock()
                    if shouldArmTimer {
                        encodeQueue.asyncAfter(deadline: .now() + wait) { [weak self] in
                            guard let self else { return }
                            self.lock.lock()
                            self.delayedWakeScheduled = false
                            self.lock.unlock()
                            self.scheduleEncodeIfReady()
                        }
                    }
                    return
                }
                let seq = latestFrameSeq
                let orientation = latestOrientation
                lock.unlock()

                let encodeStart = ProcessInfo.processInfo.systemUptime
                let size = lockCustomResolution
                    ? (width: max(16, streamWidth), height: max(16, streamHeight))
                    : currentConn.negotiatedSize
                guard let jpegData = encodeAdaptiveJPEG(
                    pixelBuffer: pixelBuffer,
                    orientation: orientation,
                    targetWidth: size.width,
                    targetHeight: size.height
                ) else {
                    lock.lock()
                    lastEncodedSeq = seq
                    encodeScheduled = false
                    lock.unlock()
                    return
                }
                let encodeEnd = ProcessInfo.processInfo.systemUptime
                lastEncodedUptime = encodeEnd
                currentConn.sendJPEG(jpegData)

                lock.lock()
                lastEncodedSeq = seq
                latestJPEG = jpegData
                lastSentJPEGUptime = encodeEnd
                let hasNewer = !cancelled && latestFrameSeq != lastEncodedSeq && currentConn.canSendNextFrame
                if !hasNewer { encodeScheduled = false }
                lock.unlock()

                recordEncodeTelemetry(
                    bytes: jpegData.count,
                    encodeMs: (encodeEnd - encodeStart) * 1000.0,
                    size: size,
                    now: encodeEnd
                )
                if !hasNewer { return }
            }
        }

        private func recordEncodeTelemetry(bytes: Int, encodeMs: Double, size: (width: Int, height: Int), now: TimeInterval) {
            encodedFramesTotal += 1
            statsWindowFrames += 1
            statsWindowBytes += Int64(bytes)
            statsWindowEncodeMs += encodeMs

            if encodedFramesTotal == 1 {
                statsWindowStart = now
                statsWindowFrames = 0
                statsWindowBytes = 0
                statsWindowEncodeMs = 0
                onLog(String(
                    format: "JPEG 首帧已编码：%d×%d | %.1f KB (q=%.2f) | 耗时 %.1f ms",
                    size.width, size.height, Double(bytes) / 1024.0, adaptiveQuality, encodeMs
                ))
            } else if encodedFramesTotal % 60 == 0 {
                let elapsed = max(0.05, now - statsWindowStart)
                let fps = Double(statsWindowFrames) / elapsed
                let avgKB = Double(statsWindowBytes) / Double(max(1, statsWindowFrames)) / 1024.0
                let avgMs = statsWindowEncodeMs / Double(max(1, statsWindowFrames))
                onLog(String(
                    format: "JPEG 推流统计：%.1f FPS | 均帧 %.1f KB (q=%.2f) | 缩放+编码 %.1f ms | %d×%d",
                    fps, avgKB, adaptiveQuality, avgMs, size.width, size.height
                ))
                statsWindowStart = now
                statsWindowFrames = 0
                statsWindowBytes = 0
                statsWindowEncodeMs = 0
            }
        }

        /// 自适应 JPEG 压缩：将单帧体积稳定在 Yunmo/Erya 仪表 Wi-Fi 与 MCU 解码最佳区间，防止大图拖慢帧率。
        private func encodeAdaptiveJPEG(
            pixelBuffer: CVPixelBuffer,
            orientation: CGImagePropertyOrientation,
            targetWidth: Int,
            targetHeight: Int
        ) -> Data? {
            let tw = max(16, targetWidth)
            let th = max(16, targetHeight)
            let cgImage: CGImage?
            if orientation == .up && CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA {
                cgImage = scaleBGRAOnCPU(pixelBuffer: pixelBuffer, targetWidth: tw, targetHeight: th)
            } else {
                cgImage = renderWithSoftwareCI(pixelBuffer: pixelBuffer, orientation: orientation, targetWidth: tw, targetHeight: th)
            }
            guard let cgImage else { return nil }

            let softBudget = (transport == .yunmo) ? 36 * 1024 : 48 * 1024
            let hardCeiling = (transport == .yunmo) ? 50 * 1024 : 68 * 1024
            let minQuality = (transport == .yunmo) ? 0.38 : 0.42
            let maxQuality = 0.65

            guard var jpeg = compressCGImageToJPEG(cgImage, quality: adaptiveQuality) else { return nil }
            if jpeg.count > hardCeiling && adaptiveQuality > minQuality + 0.01 {
                adaptiveQuality = minQuality
                if let smaller = compressCGImageToJPEG(cgImage, quality: adaptiveQuality) {
                    jpeg = smaller
                }
            } else if jpeg.count > softBudget {
                adaptiveQuality = max(minQuality, adaptiveQuality - 0.05)
            } else if jpeg.count < 20 * 1024 {
                adaptiveQuality = min(maxQuality, adaptiveQuality + 0.02)
            }
            return jpeg
        }

        private func compressCGImageToJPEG(_ cgImage: CGImage, quality: Double) -> Data? {
            let outData = NSMutableData(capacity: 40 * 1024) ?? NSMutableData()
            guard let dest = CGImageDestinationCreateWithData(outData, Self.jpegUTI, 1, nil) else { return nil }
            let opts = [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary
            CGImageDestinationAddImage(dest, cgImage, opts)
            guard CGImageDestinationFinalize(dest) else { return nil }
            return outData as Data
        }

        /// 纯 CPU vImage 快速双线性等比缩放（复用画布缓冲，零 GPU/Metal 依赖，锁屏和后台高速稳定运行）。
        private func scaleBGRAOnCPU(pixelBuffer: CVPixelBuffer, targetWidth: Int, targetHeight: Int) -> CGImage? {
            let srcW = CVPixelBufferGetWidth(pixelBuffer)
            let srcH = CVPixelBufferGetHeight(pixelBuffer)
            guard srcW > 1, srcH > 1 else { return nil }

            let clampedTop = lockCustomResolution ? max(0, min(viewportTop, targetHeight - 64)) : 0
            let effVpH = (lockCustomResolution && viewportHeight > 0)
                ? max(64, min(viewportHeight, targetHeight - clampedTop))
                : (targetHeight - clampedTop)
            let scale = min(Double(targetWidth) / Double(srcW), Double(effVpH) / Double(srcH))
            let drawW = max(1, min(targetWidth, Int((Double(srcW) * scale).rounded())))
            let drawH = max(1, min(effVpH, Int((Double(srcH) * scale).rounded())))
            let offX = (targetWidth - drawW) / 2
            let offY = clampedTop + (effVpH - drawH) / 2

            let bytesPerRow = targetWidth * 4
            if reusableContext == nil || reusableSize.width != targetWidth || reusableSize.height != targetHeight {
                reusableContext = CGContext(
                    data: nil,
                    width: targetWidth,
                    height: targetHeight,
                    bitsPerComponent: 8,
                    bytesPerRow: bytesPerRow,
                    space: CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.premultipliedFirst.rawValue
                )
                reusableSize = (targetWidth, targetHeight)
            }
            guard let ctx = reusableContext, let dstBase = ctx.data else {
                return nil
            }

            if drawW != targetWidth || drawH != targetHeight {
                var fullBuf = vImage_Buffer(
                    data: dstBase,
                    height: vImagePixelCount(targetHeight),
                    width: vImagePixelCount(targetWidth),
                    rowBytes: bytesPerRow
                )
                let blackBGRA: [UInt8] = [0, 0, 0, 255]
                _ = vImageBufferFill_ARGB8888(&fullBuf, blackBGRA, vImage_Flags(kvImageNoFlags))
            }

            CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
            defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
            guard let srcBase = CVPixelBufferGetBaseAddress(pixelBuffer) else { return nil }

            var srcBuf = vImage_Buffer(
                data: srcBase,
                height: vImagePixelCount(srcH),
                width: vImagePixelCount(srcW),
                rowBytes: CVPixelBufferGetBytesPerRow(pixelBuffer)
            )
            var dstSub = vImage_Buffer(
                data: dstBase.advanced(by: offY * bytesPerRow + offX * 4),
                height: vImagePixelCount(drawH),
                width: vImagePixelCount(drawW),
                rowBytes: bytesPerRow
            )
            let err = vImageScale_ARGB8888(&srcBuf, &dstSub, nil, vImage_Flags(kvImageNoFlags))
            guard err == kvImageNoError else { return nil }
            return ctx.makeImage()
        }

        private func renderWithSoftwareCI(
            pixelBuffer: CVPixelBuffer,
            orientation: CGImagePropertyOrientation,
            targetWidth: Int,
            targetHeight: Int
        ) -> CGImage? {
            let rawSrc = CIImage(cvPixelBuffer: pixelBuffer)
            let src = orientation == .up ? rawSrc : rawSrc.oriented(forExifOrientation: Int32(orientation.rawValue))
            let ext = src.extent
            guard ext.width > 1, ext.height > 1 else { return nil }
            let clampedTop = lockCustomResolution ? max(0, min(viewportTop, targetHeight - 64)) : 0
            let effVpH = (lockCustomResolution && viewportHeight > 0)
                ? max(64, min(viewportHeight, targetHeight - clampedTop))
                : (targetHeight - clampedTop)
            let ciVpOriginY = CGFloat(targetHeight - clampedTop - effVpH)
            let ciVpHeight = CGFloat(effVpH)
            let scale = min(CGFloat(targetWidth) / ext.width, ciVpHeight / ext.height)
            let drawW = ext.width * scale
            let drawH = ext.height * scale
            let offX = (CGFloat(targetWidth) - drawW) * 0.5
            let offY = ciVpOriginY + (ciVpHeight - drawH) * 0.5
            let bounds = CGRect(x: 0, y: 0, width: CGFloat(targetWidth), height: CGFloat(targetHeight))
            let scaled = src
                .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                .transformed(by: CGAffineTransform(translationX: offX, y: offY))
                .cropped(to: bounds)
            let composited = scaled.composited(over: CIImage(color: .black).cropped(to: bounds))
            return ciContext.createCGImage(composited, from: bounds)
        }

        func closeDecoder() {
            decoder?.invalidate()
            decoder = nil
        }

        func closeEncoder() {
            reusableContext = nil
            reusableSize = (0, 0)
        }
    }
}
