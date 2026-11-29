import CoreImage
import Foundation
import ImageIO
import UniformTypeIdentifiers
import VideoToolbox

/// 凯越 JPEG 仪表推流输出（兼容凯越 625X Yunmo TCP 8200 及官方 Erya 11111/11113）：
/// 将 CarPlay H.264 Annex-B 视频流软解为 CVPixelBuffer，按目标仪表协商尺寸等比缩放并压缩为 JPEG，
/// 按目标帧率与滑动窗口 / ACK 节流推送到仪表。
final class KoveJpegOutput {
    private let queue = DispatchQueue(label: "MoTou.koveJpeg", qos: .userInitiated)
    private var session: Session?

    deinit { stop() }

    func start(
        transport: SiqiClusterTransport,
        targetIP: String,
        eryaVideoPort: UInt16,
        eryaControlPort: UInt16,
        streamWidth: Int,
        streamHeight: Int,
        onState: @escaping (String) -> Void,
        onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
        onLog: @escaping (String) -> Void,
        requestKeyframe: @escaping () -> Void
    ) {
        stop()
        let next = Session(
            queue: queue,
            transport: transport,
            targetIP: targetIP,
            eryaVideoPort: eryaVideoPort,
            eryaControlPort: eryaControlPort,
            streamWidth: streamWidth,
            streamHeight: streamHeight,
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
        let transport: SiqiClusterTransport
        let targetIP: String
        let eryaVideoPort: UInt16
        let eryaControlPort: UInt16
        let streamWidth: Int
        let streamHeight: Int
        let onState: (String) -> Void
        let onSnapshot: (SiqiClusterSnapshot) -> Void
        let onLog: (String) -> Void
        let requestKeyframe: () -> Void

        private let lock = NSLock()
        private var cancelled = false
        private var queued = 0
        private var skipping = false
        private var parameters = VideoParameterSets(codec: .h264)
        private var decoder: TailingH264Decoder?
        private var decoded: CVPixelBuffer?
        private var decodeError: Error?
        private lazy var ciContext = CIContext(options: [.useSoftwareRenderer: true, .cacheIntermediates: false])
        private var lastEncodedUptime = -Double.infinity
        private var pendingOrientation: CGImagePropertyOrientation = .up
        private var targetFPS = 10
        private var conn: KoveJpegTransportConnection?
        private var lastSentFrames: Int64 = 0
        private var lastSentBytes: Int64 = 0
        private var currentSummary = "正在准备直连 JPEG 仪表"

        init(
            queue: DispatchQueue,
            transport: SiqiClusterTransport,
            targetIP: String,
            eryaVideoPort: UInt16,
            eryaControlPort: UInt16,
            streamWidth: Int,
            streamHeight: Int,
            onState: @escaping (String) -> Void,
            onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
            onLog: @escaping (String) -> Void,
            requestKeyframe: @escaping () -> Void
        ) {
            self.queue = queue
            self.transport = transport
            self.targetIP = targetIP
            self.eryaVideoPort = eryaVideoPort
            self.eryaControlPort = eryaControlPort
            self.streamWidth = streamWidth
            self.streamHeight = streamHeight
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
                conn = erya
                erya.start(
                    targetIP: resolvedIP,
                    videoPort: eryaVideoPort,
                    controlPort: eryaControlPort,
                    requestWidth: streamWidth,
                    requestHeight: streamHeight,
                    onConnected: { [weak self] w, h, fps, label in
                        guard let self, self.active else { return }
                        self.lock.lock(); self.targetFPS = max(1, fps); self.lock.unlock()
                        stateUpdate("已连接 \(label) (\(w)×\(h) @ \(fps) FPS)")
                        self.requestKeyframe()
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
                conn = yunmo
                yunmo.start(
                    targetIP: resolvedIP,
                    onConnected: { [weak self] w, h, fps, label in
                        guard let self, self.active else { return }
                        self.lock.lock(); self.targetFPS = max(1, fps); self.lock.unlock()
                        stateUpdate("已连接 \(label) (\(w)×\(h) @ \(fps) FPS)")
                        self.requestKeyframe()
                    },
                    onDisconnected: { reason in
                        stateUpdate("Yunmo 已断开：\(reason)")
                    },
                    onStatus: stateUpdate,
                    onLog: onLog,
                    onStats: statsUpdate
                )
            }
        }

        func forceKeyframe() {
            guard active else { return }
            requestKeyframe()
        }

        func cancel() {
            lock.lock()
            cancelled = true
            lock.unlock()
            conn?.stop()
        }

        func append(_ data: Data, keyframe: Bool, orientation: CGImagePropertyOrientation = .up) {
            lock.lock()
            let canRun = !cancelled && (conn?.isConnected ?? false)
            if !canRun {
                lock.unlock()
                return
            }
            if queued >= 4 {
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
            pendingOrientation = orientation
            lock.unlock()

            queue.async { [weak self] in
                guard let self else { return }
                defer {
                    self.lock.lock()
                    self.queued = max(0, self.queued - 1)
                    self.lock.unlock()
                }
                guard self.active else { return }
                self.lock.lock(); let orient = self.pendingOrientation; self.lock.unlock()
                self.decodeAndSend(data, keyframe: keyframe, orientation: orient)
            }
        }

        private func decodeAndSend(_ accessUnit: Data, keyframe: Bool, orientation: CGImagePropertyOrientation) {
            guard let conn, conn.isConnected else { return }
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
                if decoder == nil || changed {
                    guard parameters.isComplete, keyframe, !picture.isEmpty else {
                        if keyframe { requestKeyframe() }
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

                guard conn.canSendNextFrame else { return }
                let now = ProcessInfo.processInfo.systemUptime
                lock.lock(); let fps = max(1, targetFPS); lock.unlock()
                guard now - lastEncodedUptime >= (1.0 / Double(fps)) - 0.005 else { return }
                lastEncodedUptime = now

                let size = conn.negotiatedSize
                guard let jpegData = encodeJPEG(pixelBuffer: pixelBuffer, orientation: orientation, targetWidth: size.width, targetHeight: size.height) else {
                    return
                }
                conn.sendJPEG(jpegData)
            } catch {
                // Transient decode recovery
                if keyframe { requestKeyframe() }
            }
        }

        private func encodeJPEG(pixelBuffer: CVPixelBuffer, orientation: CGImagePropertyOrientation, targetWidth: Int, targetHeight: Int) -> Data? {
            let tw = max(16, targetWidth)
            let th = max(16, targetHeight)
            let rawSrc = CIImage(cvPixelBuffer: pixelBuffer)
            let src = orientation == .up ? rawSrc : rawSrc.oriented(forExifOrientation: Int32(orientation.rawValue))
            let ext = src.extent
            guard ext.width > 1, ext.height > 1 else { return nil }

            // Aspect-fit into (tw, th) on black background (matching upstream CarWithin JPEG fit)
            let scale = min(CGFloat(tw) / ext.width, CGFloat(th) / ext.height)
            let drawW = ext.width * scale
            let drawH = ext.height * scale
            let offX = (CGFloat(tw) - drawW) * 0.5
            let offY = (CGFloat(th) - drawH) * 0.5
            let bounds = CGRect(x: 0, y: 0, width: CGFloat(tw), height: CGFloat(th))
            let scaled = src
                .transformed(by: CGAffineTransform(translationX: -ext.origin.x, y: -ext.origin.y))
                .transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                .transformed(by: CGAffineTransform(translationX: offX, y: offY))
                .cropped(to: bounds)
            let composited = scaled.composited(over: CIImage(color: .black).cropped(to: bounds))
            guard let cgImage = ciContext.createCGImage(composited, from: bounds) else { return nil }

            let outData = NSMutableData()
            let jpegUTI: CFString = {
                if #available(iOS 14.0, macOS 11.0, *) {
                    return UTType.jpeg.identifier as CFString
                }
                return "public.jpeg" as CFString
            }()
            guard let dest = CGImageDestinationCreateWithData(outData, jpegUTI, 1, nil) else { return nil }
            let opts = [kCGImageDestinationLossyCompressionQuality: 0.78] as CFDictionary
            CGImageDestinationAddImage(dest, cgImage, opts)
            guard CGImageDestinationFinalize(dest) else { return nil }
            return outData as Data
        }

        func close() {
            conn?.stop()
            conn = nil
            decoder?.invalidate()
            decoder = nil
        }
    }
}
