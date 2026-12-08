import Darwin
import Foundation
import ImageIO

/// iPhone 本机屏幕镜像接收器：监听 127.0.0.1:15459 接收 ReplayKit BroadcastUpload 扩展编码的 H.264 画面，
/// 并按当前车型预设无缝分发至 思骑 H.264、亿联 EasyConn H.264 或 Yunmo/Erya JPEG 推流输出。
final class SiqiMirrorReceiver: @unchecked Sendable {
    private let lock = NSLock()
    private let siqiKove = SiqiKoveOutput()
    private let koveJpeg = KoveJpegOutput()
    private let koveEasyConn = KoveEasyConnOutput()
    private let koveErya = KoveEryaOutput()

    private var running = false
    private var transport: SiqiClusterTransport = .thinkerRide
    private var mirrorRotation: SiqiMirrorRotation = .auto
    private var listenFD: Int32 = -1
    private var clientFD: Int32 = -1

    deinit { stop() }

    func setMirrorRotation(_ rotation: SiqiMirrorRotation) {
        lock.lock()
        let changed = (mirrorRotation != rotation)
        mirrorRotation = rotation
        let isRunningNow = running
        lock.unlock()
        if changed && isRunningNow {
            forceKeyframe()
        }
    }

    func start(
        configuration: ReceiverConfiguration,
        mirrorRotation: SiqiMirrorRotation = .auto,
        onState: @escaping (String) -> Void,
        onSnapshot: @escaping (SiqiClusterSnapshot) -> Void,
        onBroadcastStateChanged: @escaping (Bool) -> Void,
        onLog: @escaping (String) -> Void
    ) {
        stop()

        lock.lock()
        running = true
        transport = configuration.siqiTransport
        self.mirrorRotation = mirrorRotation
        lock.unlock()

        switch configuration.siqiTransport {
        case .thinkerRide:
            siqiKove.start(
                videoMode: .transcode,
                streamWidth: configuration.siqiStreamWidth,
                streamHeight: configuration.siqiStreamHeight,
                viewportTop: configuration.viewportTopPixels,
                viewportHeight: configuration.viewportHeightPixels,
                overscanX: configuration.overscanX,
                aspectFit: true,
                thinkerBLEEnabled: configuration.thinkerBLEEnabled,
                thinkerBLEByteCat: configuration.thinkerBLEByteCat,
                onState: onState,
                onSnapshot: onSnapshot,
                onLog: onLog,
                requestKeyframe: {}
            )
        case .easyConn:
            koveEasyConn.start(
                targetIP: configuration.koveTargetIP,
                streamWidth: configuration.siqiStreamWidth,
                streamHeight: configuration.siqiStreamHeight,
                viewportTop: configuration.viewportTopPixels,
                viewportHeight: configuration.viewportHeightPixels,
                lockCustomResolution: configuration.customResolutionOverride,
                aspectFit: true,
                onState: onState,
                onSnapshot: onSnapshot,
                onLog: onLog,
                requestKeyframe: {}
            )
        case .yunmo:
            koveJpeg.start(
                transport: configuration.siqiTransport,
                targetIP: configuration.koveTargetIP,
                eryaVideoPort: configuration.eryaVideoPort,
                eryaControlPort: configuration.eryaControlPort,
                streamWidth: configuration.siqiStreamWidth,
                streamHeight: configuration.siqiStreamHeight,
                viewportTop: configuration.viewportTopPixels,
                viewportHeight: configuration.viewportHeightPixels,
                lockCustomResolution: configuration.customResolutionOverride,
                onState: onState,
                onSnapshot: onSnapshot,
                onLog: onLog,
                requestKeyframe: {}
            )
        case .erya:
            koveErya.start(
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
                aspectFit: true,
                onState: onState,
                onSnapshot: onSnapshot,
                onLog: onLog,
                requestKeyframe: {}
            )
        }

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.acceptLoop(onBroadcastStateChanged: onBroadcastStateChanged, onLog: onLog)
        }
    }

    func forceKeyframe() {
        lock.lock(); let t = transport; lock.unlock()
        switch t {
        case .thinkerRide: siqiKove.forceKeyframe()
        case .easyConn: koveEasyConn.forceKeyframe()
        case .yunmo: koveJpeg.forceKeyframe()
        case .erya: koveErya.forceKeyframe()
        }
    }

    func hintEasyConnDashIP(_ ip: String) {
        koveEasyConn.hintDashIP(ip)
    }

    func hintEryaEndpoint(ip: String, videoPort: UInt16?, controlPort: UInt16?, useTcpControl: Bool?, useTcpVideo: Bool?) {
        koveErya.hintEndpoint(ip: ip, videoPort: videoPort, controlPort: controlPort,
                              useTcpControl: useTcpControl, useTcpVideo: useTcpVideo)
    }

    func stop() {
        lock.lock()
        let wasRunning = running
        running = false
        let cfd = clientFD; clientFD = -1
        let lfd = listenFD; listenFD = -1
        lock.unlock()

        if cfd >= 0 { _ = Darwin.shutdown(cfd, SHUT_RDWR); _ = Darwin.close(cfd) }
        if lfd >= 0 { _ = Darwin.shutdown(lfd, SHUT_RDWR); _ = Darwin.close(lfd) }
        if wasRunning {
            siqiKove.stop()
            koveEasyConn.stop()
            koveErya.stop()
            koveJpeg.stop()
        }
    }

    private func isRunning() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return running
    }

    private func acceptLoop(
        onBroadcastStateChanged: @escaping (Bool) -> Void,
        onLog: @escaping (String) -> Void
    ) {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            onLog("手机镜像监听套接字创建失败")
            return
        }
        var one: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = SiqiMirrorWire.port.bigEndian
        _ = inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr)

        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0, Darwin.listen(fd, 2) == 0 else {
            let err = errno
            Darwin.close(fd)
            onLog("手机镜像端口 \(SiqiMirrorWire.port) 监听失败 (errno=\(err))")
            return
        }

        lock.lock()
        guard running else {
            lock.unlock()
            Darwin.close(fd)
            return
        }
        listenFD = fd
        lock.unlock()
        onLog("手机镜像本地接收已在 127.0.0.1:\(SiqiMirrorWire.port) 就绪，等待系统屏幕直播接入")

        while isRunning() {
            var cAddr = sockaddr_in()
            var cLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let client = withUnsafeMutablePointer(to: &cAddr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.accept(fd, $0, &cLen)
                }
            }
            if client < 0 {
                if errno == EINTR && isRunning() { continue }
                break
            }
            var yes: Int32 = 1
            _ = Darwin.setsockopt(client, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))

            lock.lock()
            if clientFD >= 0 { _ = Darwin.close(clientFD) }
            clientFD = client
            let activeTransport = transport
            lock.unlock()

            onLog("系统屏幕直播已连入，开始转发手机画面至仪表")
            DispatchQueue.main.async { onBroadcastStateChanged(true) }

            var lastLoggedOrientKey: (UInt8, Int)? = nil
            while isRunning() {
                do {
                    let pkt = try SiqiMirrorWire.readFrame { try readExact(client, count: $0) }
                    lock.lock()
                    let activeRot = mirrorRotation
                    lock.unlock()
                    let resolvedRaw = activeRot.resolvedExifOrientation(fromReplayKitRaw: pkt.orientation)
                    if lastLoggedOrientKey == nil || lastLoggedOrientKey! != (pkt.orientation, activeRot.rawValue) {
                        lastLoggedOrientKey = (pkt.orientation, activeRot.rawValue)
                        onLog("手机镜像方向：ReplayKit=\(pkt.orientation) + 自定义「\(activeRot.title)」→ EXIF=\(resolvedRaw)")
                    }
                    let orient = CGImagePropertyOrientation(rawValue: UInt32(resolvedRaw)) ?? .up
                    switch activeTransport {
                    case .thinkerRide:
                        siqiKove.append(pkt.annexB, codec: .h264, keyframe: pkt.isKeyframe, orientation: orient)
                    case .easyConn:
                        koveEasyConn.append(pkt.annexB, codec: .h264, keyframe: pkt.isKeyframe, orientation: orient)
                    case .yunmo:
                        koveJpeg.append(pkt.annexB, codec: .h264, keyframe: pkt.isKeyframe, orientation: orient)
                    case .erya:
                        koveErya.append(pkt.annexB, codec: .h264, keyframe: pkt.isKeyframe, orientation: orient)
                    }
                } catch {
                    break
                }
            }

            lock.lock()
            if clientFD == client { clientFD = -1 }
            lock.unlock()
            _ = Darwin.close(client)
            DispatchQueue.main.async { onBroadcastStateChanged(false) }
            if isRunning() {
                onLog("系统屏幕直播已暂停/断开")
            }
        }
    }

    private func readExact(_ fd: Int32, count: Int) throws -> Data {
        if count <= 0 { return Data() }
        var buf = Data(count: count)
        var off = 0
        try buf.withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress else { return }
            while off < count {
                guard isRunning() else { throw KoveProtocolError.closed }
                var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
                let ready = Darwin.poll(&pfd, 1, 500)
                if ready == 0 { continue }
                if ready < 0 {
                    if errno == EINTR { continue }
                    throw KoveProtocolError.system("Mirror poll", errno)
                }
                let n = Darwin.recv(fd, base.advanced(by: off), count - off, 0)
                if n > 0 { off += n }
                else if n == 0 { throw KoveProtocolError.closed }
                else if errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK { continue }
                else { throw KoveProtocolError.system("Mirror recv", errno) }
            }
        }
        return buf
    }
}
