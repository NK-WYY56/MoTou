import CoreMedia
import CoreVideo
import Darwin
import Foundation
import ReplayKit
import VideoToolbox

private final class BroadcastFrameContext {
    weak var handler: SampleHandler?
    let orientation: UInt8

    init(handler: SampleHandler, orientation: UInt8) {
        self.handler = handler
        self.orientation = orientation
    }
}

private let broadcastCompressionCallback: VTCompressionOutputCallback = { _, sourceFrameRefCon, status, _, sampleBuffer in
    guard let refCon = sourceFrameRefCon else { return }
    let ctx = Unmanaged<BroadcastFrameContext>.fromOpaque(refCon).takeRetainedValue()
    guard status == noErr, let sampleBuffer, let handler = ctx.handler else { return }
    handler.handleEncodedSampleBuffer(sampleBuffer, orientation: ctx.orientation)
}

final class SampleHandler: RPBroadcastSampleHandler {
    private let socketQueue = DispatchQueue(label: "MoTou.broadcast.socket")
    private let encodeLock = NSLock()
    private var tcpFD: Int32 = -1
    private var compressionSession: VTCompressionSession?
    private var encodedWidth = 0
    private var encodedHeight = 0
    private var lastFrameTimestamp: CFAbsoluteTime = 0
    private var forceNextKeyframe = true
    private var isStopping = false

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        isStopping = false
        forceNextKeyframe = true
        lastFrameTimestamp = 0

        if !connectLoopbackWithRetry(timeoutSeconds: 2.5) {
            let err = NSError(
                domain: "MoTouBroadcast",
                code: -1,
                userInfo: [NSLocalizedDescriptionKey: "请先打开「摩投」App 切换至「手机镜像」并点击「开启镜像接收」，然后再开始屏幕直播。"]
            )
            finishBroadcastWithError(err)
        }
    }

    override func broadcastPaused() {}

    override func broadcastResumed() {
        encodeLock.lock()
        forceNextKeyframe = true
        encodeLock.unlock()
    }

    override func broadcastFinished() {
        isStopping = true
        teardownSession()
        closeSocket()
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, !isStopping else { return }
        guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }

        let now = CFAbsoluteTimeGetCurrent()
        encodeLock.lock()
        if now - lastFrameTimestamp < (1.0 / 24.0) - 0.004 {
            encodeLock.unlock()
            return
        }
        lastFrameTimestamp = now
        let needIDR = forceNextKeyframe
        forceNextKeyframe = false
        encodeLock.unlock()

        var orientation: UInt8 = 1 // CGImagePropertyOrientation.up
        if let rawOrient = CMGetAttachment(sampleBuffer, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil) as? NSNumber {
            let v = rawOrient.uint32Value
            if (1...8).contains(v) {
                orientation = UInt8(v)
            }
        }

        let srcW = CVPixelBufferGetWidth(pixelBuffer)
        let srcH = CVPixelBufferGetHeight(pixelBuffer)
        let (targetW, targetH) = scaledDimensions(width: srcW, height: srcH, maxLongEdge: 1280)

        guard ensureEncoder(width: targetW, height: targetH), let session = compressionSession else { return }

        var frameProps: [CFString: Any]? = nil
        if needIDR {
            frameProps = [kVTEncodeFrameOptionKey_ForceKeyFrame: true]
        }
        let ctx = BroadcastFrameContext(handler: self, orientation: orientation)
        let retained = Unmanaged.passRetained(ctx).toOpaque()
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let duration = CMSampleBufferGetDuration(sampleBuffer)

        let status = VTCompressionSessionEncodeFrame(
            session,
            imageBuffer: pixelBuffer,
            presentationTimeStamp: pts,
            duration: duration,
            frameProperties: frameProps as CFDictionary?,
            sourceFrameRefcon: retained,
            infoFlagsOut: nil
        )
        if status != noErr {
            Unmanaged<BroadcastFrameContext>.fromOpaque(retained).release()
        }
    }

    fileprivate func handleEncodedSampleBuffer(_ sampleBuffer: CMSampleBuffer, orientation: UInt8) {
        guard !isStopping else { return }
        var isKeyframe = false
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]],
           let first = attachments.first {
            let notSync = (first[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false
            isKeyframe = !notSync
        }

        var annexB = Data()
        let startCode: [UInt8] = [0x00, 0x00, 0x00, 0x01]

        if isKeyframe, let formatDesc = CMSampleBufferGetFormatDescription(sampleBuffer) {
            var count = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                formatDesc,
                parameterSetIndex: 0,
                parameterSetPointerOut: nil,
                parameterSetSizeOut: nil,
                parameterSetCountOut: &count,
                nalUnitHeaderLengthOut: nil
            )
            for idx in 0..<count {
                var ptr: UnsafePointer<UInt8>?
                var size = 0
                if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                    formatDesc,
                    parameterSetIndex: idx,
                    parameterSetPointerOut: &ptr,
                    parameterSetSizeOut: &size,
                    parameterSetCountOut: nil,
                    nalUnitHeaderLengthOut: nil
                ) == noErr, let ptr, size > 0 {
                    annexB.append(contentsOf: startCode)
                    annexB.append(ptr, count: size)
                }
            }
        }

        guard let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }
        var totalLength = 0
        var dataPointer: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(
            dataBuffer,
            atOffset: 0,
            lengthAtOffsetOut: nil,
            totalLengthOut: &totalLength,
            dataPointerOut: &dataPointer
        ) == kCMBlockBufferNoErr, let dataPointer, totalLength > 4 else { return }

        var offset = 0
        while offset + 4 <= totalLength {
            var bigLen: UInt32 = 0
            memcpy(&bigLen, dataPointer.advanced(by: offset), 4)
            let naluLen = Int(UInt32(bigEndian: bigLen))
            offset += 4
            guard naluLen > 0, offset + naluLen <= totalLength else { break }
            annexB.append(contentsOf: startCode)
            dataPointer.advanced(by: offset).withMemoryRebound(to: UInt8.self, capacity: naluLen) { u8Ptr in
                annexB.append(u8Ptr, count: naluLen)
            }
            offset += naluLen
        }

        guard !annexB.isEmpty else { return }
        sendPacket(annexB: annexB, isKeyframe: isKeyframe, orientation: orientation)
    }

    private func scaledDimensions(width: Int, height: Int, maxLongEdge: Int) -> (Int, Int) {
        let safeW = max(2, width)
        let safeH = max(2, height)
        let longEdge = max(safeW, safeH)
        let scale = longEdge > maxLongEdge ? Double(maxLongEdge) / Double(longEdge) : 1.0
        var outW = max(160, (Int((Double(safeW) * scale).rounded()) / 2) * 2)
        var outH = max(160, (Int((Double(safeH) * scale).rounded()) / 2) * 2)
        if outW % 2 != 0 { outW += 1 }
        if outH % 2 != 0 { outH += 1 }
        return (outW, outH)
    }

    private func ensureEncoder(width: Int, height: Int) -> Bool {
        encodeLock.lock()
        defer { encodeLock.unlock() }
        if compressionSession != nil && encodedWidth == width && encodedHeight == height {
            return true
        }
        if let old = compressionSession {
            VTCompressionSessionCompleteFrames(old, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(old)
            compressionSession = nil
        }
        var session: VTCompressionSession?
        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: Int32(width),
            height: Int32(height),
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: nil,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: broadcastCompressionCallback,
            refcon: nil,
            compressionSessionOut: &session
        )
        guard status == noErr, let session else { return false }

        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_Baseline_AutoLevel)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: 48 as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: 1_800_000 as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: 24 as CFNumber)
        VTCompressionSessionPrepareToEncodeFrames(session)

        compressionSession = session
        encodedWidth = width
        encodedHeight = height
        forceNextKeyframe = true
        return true
    }

    private func teardownSession() {
        encodeLock.lock()
        if let old = compressionSession {
            VTCompressionSessionCompleteFrames(old, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(old)
            compressionSession = nil
        }
        encodedWidth = 0
        encodedHeight = 0
        encodeLock.unlock()
    }

    private func connectLoopbackWithRetry(timeoutSeconds: TimeInterval) -> Bool {
        let deadline = ProcessInfo.processInfo.systemUptime + timeoutSeconds
        while !isStopping && ProcessInfo.processInfo.systemUptime < deadline {
            if let fd = tryConnectOnce() {
                socketQueue.sync {
                    self.tcpFD = fd
                }
                return true
            }
            Thread.sleep(forTimeInterval: 0.15)
        }
        return false
    }

    private func tryConnectOnce() -> Int32? {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }
        var one: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        _ = Darwin.setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = UInt16(15459).bigEndian
        _ = inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr)

        let res = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if res == 0 {
            return fd
        }
        Darwin.close(fd)
        return nil
    }

    private func sendPacket(annexB: Data, isKeyframe: Bool, orientation: UInt8) {
        let payloadLen = UInt32(2 + annexB.count)
        var packet = Data(capacity: 6 + annexB.count)
        var beLen = payloadLen.bigEndian
        withUnsafeBytes(of: &beLen) { packet.append(contentsOf: $0) }
        packet.append(isKeyframe ? 1 : 0)
        packet.append(orientation)
        packet.append(annexB)

        socketQueue.async { [weak self] in
            guard let self, !self.isStopping, self.tcpFD >= 0 else { return }
            let fd = self.tcpFD
            var offset = 0
            let ok = packet.withUnsafeBytes { raw -> Bool in
                guard let base = raw.baseAddress else { return false }
                while offset < packet.count {
                    let n = Darwin.send(fd, base.advanced(by: offset), packet.count - offset, 0)
                    if n > 0 {
                        offset += n
                    } else if n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) {
                        continue
                    } else {
                        return false
                    }
                }
                return true
            }
            if !ok {
                self.closeSocketOnQueue()
                let err = NSError(
                    domain: "MoTouBroadcast",
                    code: -2,
                    userInfo: [NSLocalizedDescriptionKey: "摩投主程序已停止手机镜像接收。"]
                )
                self.finishBroadcastWithError(err)
            }
        }
    }

    private func closeSocket() {
        socketQueue.sync {
            closeSocketOnQueue()
        }
    }

    private func closeSocketOnQueue() {
        if tcpFD >= 0 {
            _ = Darwin.shutdown(tcpFD, SHUT_RDWR)
            _ = Darwin.close(tcpFD)
            tcpFD = -1
        }
    }
}
