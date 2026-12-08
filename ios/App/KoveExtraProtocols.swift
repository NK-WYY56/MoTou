import Darwin
import Foundation

enum KoveProtocolError: LocalizedError {
    case closed
    case timeout(String)
    case protocolFailure(String)
    case system(String, Int32)

    var errorDescription: String? {
        switch self {
        case .closed: return "连接已关闭"
        case .timeout(let msg): return "连接超时：\(msg)"
        case .protocolFailure(let msg): return msg
        case .system(let op, let code): return "\(op) 失败 (errno=\(code): \(String(cString: strerror(code))))"
        }
    }
}

final class KoveTCPSocket: @unchecked Sendable {
    private let fdLock = NSLock()
    private var fd: Int32
    private var isClosed = false

    private init(fd: Int32) {
        self.fd = fd
        var one: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        _ = Darwin.setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
    }

    deinit { close() }

    static func connect(host: String, port: UInt16, timeoutSeconds: TimeInterval = 5) throws -> KoveTCPSocket {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            throw KoveProtocolError.system("socket", errno)
        }
        let sock = KoveTCPSocket(fd: fd)
        do {
            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = port.bigEndian
            guard inet_pton(AF_INET, host, &addr.sin_addr) == 1 else {
                throw KoveProtocolError.protocolFailure("无效 IPv4 地址：\(host)")
            }

            let flags = Darwin.fcntl(fd, F_GETFL, 0)
            if flags >= 0 {
                _ = Darwin.fcntl(fd, F_SETFL, flags | O_NONBLOCK)
            }

            let rc = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            if rc != 0 && errno != EINPROGRESS {
                throw KoveProtocolError.system("connect(\(host):\(port))", errno)
            }
            if rc != 0 {
                var pfd = pollfd(fd: fd, events: Int16(POLLOUT), revents: 0)
                let ready = Darwin.poll(&pfd, 1, Int32(max(100, Int(timeoutSeconds * 1000))))
                if ready == 0 {
                    throw KoveProtocolError.timeout("\(host):\(port)")
                }
                if ready < 0 {
                    throw KoveProtocolError.system("poll connect(\(host):\(port))", errno)
                }
                var soErr: Int32 = 0
                var len = socklen_t(MemoryLayout<Int32>.size)
                if Darwin.getsockopt(fd, SOL_SOCKET, SO_ERROR, &soErr, &len) != 0 {
                    throw KoveProtocolError.system("getsockopt", errno)
                }
                if soErr != 0 {
                    throw KoveProtocolError.system("connect(\(host):\(port))", soErr)
                }
            }

            if flags >= 0 {
                _ = Darwin.fcntl(fd, F_SETFL, flags)
            }
            return sock
        } catch {
            sock.close()
            throw error
        }
    }

    private func currentFD() throws -> Int32 {
        fdLock.lock()
        defer { fdLock.unlock() }
        guard !isClosed, fd >= 0 else { throw KoveProtocolError.closed }
        return fd
    }

    func writeAll(_ data: Data, timeoutSeconds: TimeInterval = 3) throws {
        let sockFD = try currentFD()
        if data.isEmpty { return }
        let deadline = ProcessInfo.processInfo.systemUptime + timeoutSeconds
        try data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            var offset = 0
            while offset < data.count {
                let remaining = deadline - ProcessInfo.processInfo.systemUptime
                guard remaining > 0 else { throw KoveProtocolError.timeout("写入数据") }
                var pfd = pollfd(fd: sockFD, events: Int16(POLLOUT), revents: 0)
                let ready = Darwin.poll(&pfd, 1, Int32(max(50, min(500, remaining * 1000))))
                if ready == 0 { continue }
                if ready < 0 {
                    if errno == EINTR { continue }
                    throw KoveProtocolError.system("poll write", errno)
                }
                let sent = Darwin.send(sockFD, base.advanced(by: offset), data.count - offset, 0)
                if sent > 0 {
                    offset += sent
                } else if sent == 0 {
                    throw KoveProtocolError.closed
                } else if errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR {
                    continue
                } else {
                    throw KoveProtocolError.system("send", errno)
                }
            }
        }
    }

    func readExact(_ count: Int, timeoutSeconds: TimeInterval = 15) throws -> Data {
        if count <= 0 { return Data() }
        var out = Data(count: count)
        var received = 0
        let deadline = ProcessInfo.processInfo.systemUptime + timeoutSeconds
        try out.withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress else { return }
            while received < count {
                let sockFD = try currentFD()
                let remaining = deadline - ProcessInfo.processInfo.systemUptime
                guard remaining > 0 else { throw KoveProtocolError.timeout("读取 \(count)B") }
                var pfd = pollfd(fd: sockFD, events: Int16(POLLIN), revents: 0)
                let ready = Darwin.poll(&pfd, 1, Int32(max(50, min(500, remaining * 1000))))
                if ready == 0 { continue }
                if ready < 0 {
                    if errno == EINTR { continue }
                    throw KoveProtocolError.system("poll read", errno)
                }
                let n = Darwin.recv(sockFD, base.advanced(by: received), count - received, 0)
                if n > 0 {
                    received += n
                } else if n == 0 {
                    throw KoveProtocolError.closed
                } else if errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR {
                    continue
                } else {
                    throw KoveProtocolError.system("recv", errno)
                }
            }
        }
        return out
    }

    /// Reads 1 byte if available within `timeoutMs`; returns `nil` on timeout without closing.
    func readOptionalByte(timeoutMs: Int) throws -> UInt8? {
        let sockFD = try currentFD()
        var pfd = pollfd(fd: sockFD, events: Int16(POLLIN), revents: 0)
        let ready = Darwin.poll(&pfd, 1, Int32(max(1, timeoutMs)))
        if ready == 0 { return nil }
        if ready < 0 {
            if errno == EINTR { return nil }
            throw KoveProtocolError.system("poll optional read", errno)
        }
        var byte: UInt8 = 0
        let n = Darwin.recv(sockFD, &byte, 1, 0)
        if n == 1 { return byte }
        if n == 0 { throw KoveProtocolError.closed }
        if errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR { return nil }
        throw KoveProtocolError.system("recv optional", errno)
    }

    func close() {
        fdLock.lock()
        let sockFD = fd
        let wasClosed = isClosed
        isClosed = true
        fd = -1
        fdLock.unlock()
        if !wasClosed && sockFD >= 0 {
            _ = Darwin.shutdown(sockFD, SHUT_RDWR)
            _ = Darwin.close(sockFD)
        }
    }
}

/// 凯越 625X（Yunmo TCP 8200 JPEG）线协议。
enum KoveYunmoProtocol {
    static let port: UInt16 = 8200
    struct Frame: Equatable {
        let command: UInt8
        let payload: Data
    }

    static func simple(_ command: UInt8, _ payload: Data = Data()) -> Data {
        precondition(payload.count <= 10240)
        let hi = UInt8((payload.count >> 8) & 0xFF)
        let lo = UInt8(payload.count & 0xFF)
        var out = Data([0xFE, 0xFE, 0xFE, 0xFE, command, hi, lo, hi &+ lo])
        out.append(payload)
        let sum = out.dropFirst(4).reduce(UInt8(0), &+)
        out.append(sum)
        return out
    }

    static func jpeg(_ image: Data, id: UInt32) throws -> Data {
        guard !image.isEmpty, image.count <= (65535 - 1) * 32 else {
            throw KoveProtocolError.protocolFailure("Yunmo JPEG 长度异常")
        }
        let padded = ((image.count + 31) / 32) * 32
        let blocks = (padded + 32) / 32
        var header = [UInt8](repeating: 0, count: 40)
        header[0] = 0xFE; header[1] = 0xFE; header[2] = 0xFE; header[3] = 0xFE
        header[4] = 0x1D
        header[5] = UInt8((blocks >> 8) & 0xFF)
        header[6] = UInt8(blocks & 0xFF)
        header[7] = header[5] &+ header[6]
        func writeLE(_ v: UInt32, at offset: Int, bytes: Int) {
            for i in 0..<bytes {
                header[offset + i] = UInt8(truncatingIfNeeded: v >> (8 * i))
            }
        }
        writeLE(UInt32(image.count), at: 8, bytes: 4)
        var sum32: UInt32 = 0
        image.withUnsafeBytes { raw in
            for b in raw { sum32 &+= UInt32(b) }
        }
        writeLE(sum32 & 0xFFFF, at: 12, bytes: 2)
        writeLE(id, at: 16, bytes: 4)

        var out = Data(header)
        out.append(image)
        if padded > image.count {
            out.append(Data(repeating: 0, count: padded - image.count))
        }
        return out
    }

    static func read(diagnostic: (String) -> Void = { _ in }, _ read: (Int) throws -> Data) throws -> Frame {
        var pushback: UInt8? = nil
        return try self.read(diagnostic: diagnostic, tolerateChecksumMismatch: false, pushback: &pushback, read)
    }

    static func hex(_ data: Data, limit: Int = 32) -> String {
        hex([UInt8](data), limit: limit)
    }

    private static func hex(_ bytes: [UInt8], limit: Int = 32) -> String {
        let shown = bytes.prefix(limit).map { String(format: "%02x", $0) }.joined(separator: " ")
        return bytes.count > limit ? "\(shown) ...(\(bytes.count)B)" : shown
    }

    static func read(
        diagnostic: (String) -> Void = { _ in },
        tolerateChecksumMismatch: Bool,
        pushback: inout UInt8?,
        readOptionalTrailer: (() throws -> UInt8?)? = nil,
        _ read: (Int) throws -> Data
    ) throws -> Frame {
        func readNext(_ count: Int) throws -> Data {
            if count <= 0 { return Data() }
            if let b = pushback {
                pushback = nil
                if count == 1 { return Data([b]) }
                return Data([b]) + (try read(count - 1))
            }
            return try read(count)
        }

        var header = [UInt8](try readNext(8))
        var slips = 0
        while true {
            while !(header[0] == 0xFE && header[1] == 0xFE && header[2] == 0xFE && header[3] == 0xFE && header[4] != 0xFE) {
                guard slips < 4096 else {
                    throw KoveProtocolError.protocolFailure("Yunmo 同步失败")
                }
                header.removeFirst()
                header.append([UInt8](try readNext(1))[0])
                slips += 1
            }

            let cmd = header[4]
            let hi = header[5]
            let lo = header[6]
            let length = (Int(hi) << 8) | Int(lo)
            guard length <= 10240, header[7] == hi &+ lo else {
                if !tolerateChecksumMismatch {
                    throw KoveProtocolError.protocolFailure("Yunmo 帧长度校验失败")
                }
                diagnostic(String(format: "Yunmo 帧头长度异常 hdr=[%@] (slips=%d)", hex(header), slips))
                guard slips < 4096 else {
                    throw KoveProtocolError.protocolFailure("Yunmo 同步失败")
                }
                header.removeFirst()
                header.append([UInt8](try readNext(1))[0])
                slips += 1
                continue
            }

            let body = try readNext(length)
            let knownCmd = cmd == 0x32 || cmd == 0x33 || cmd == 0x34 || cmd == 0xA0 || cmd == 0xB0
            let trailerOpt: UInt8?
            if tolerateChecksumMismatch, knownCmd, let readOptionalTrailer {
                if let b = pushback {
                    pushback = nil
                    trailerOpt = b
                } else {
                    trailerOpt = try readOptionalTrailer()
                }
            } else {
                trailerOpt = [UInt8](try readNext(1))[0]
            }
            guard let trailer = trailerOpt else {
                diagnostic(String(format: "Yunmo 无尾校验字节 cmd=0x%02X len=%d，立即交付帧", cmd, length))
                if slips > 0 {
                    diagnostic("Yunmo resynchronized after \(slips) bytes")
                }
                return Frame(command: cmd, payload: body)
            }
            let bodyBytes = [UInt8](body)
            let stdSum = (Data([cmd, hi, lo, header[7]]) + body).reduce(UInt8(0), &+)
            if trailer != stdSum {
                let noLenChkSum = (Data([cmd, hi, lo]) + body).reduce(UInt8(0), &+)
                let bodyOnlySum = body.reduce(UInt8(0), &+)
                let withSyncSum = stdSum &+ 0xF8 // 4 * 0xFE mod 256
                let xorSum = ([cmd, hi, lo, header[7]] + bodyBytes).reduce(UInt8(0), ^)
                let detail = String(
                    format: "Yunmo 校验和差异 cmd=0x%02X len=%d got=0x%02X calc=0x%02X (noLen=0x%02X body=0x%02X sync=0x%02X xor=0x%02X) hdr=[%@] body=[%@]",
                    cmd, length, trailer, stdSum, noLenChkSum, bodyOnlySum, withSyncSum, xorSum,
                    hex(header), hex(bodyBytes)
                )
                diagnostic(detail)
                if !tolerateChecksumMismatch {
                    throw KoveProtocolError.protocolFailure("Yunmo 帧校验和失败")
                }
                let altMatch = trailer == noLenChkSum
                    || trailer == bodyOnlySum
                    || trailer == withSyncSum
                    || trailer == xorSum
                    || trailer == 0x00
                if !altMatch && trailer == 0xFE {
                    pushback = 0xFE
                }
                if knownCmd || altMatch {
                    if slips > 0 {
                        diagnostic("Yunmo resynchronized after \(slips) bytes")
                    }
                    return Frame(command: cmd, payload: body)
                }
                guard slips < 4096 else {
                    throw KoveProtocolError.protocolFailure("Yunmo 同步失败")
                }
                header = [UInt8](try readNext(8))
                slips += 1
                continue
            }

            if slips > 0 {
                diagnostic("Yunmo resynchronized after \(slips) bytes")
            }
            return Frame(command: cmd, payload: body)
        }
    }

    static func dimensions(_ data: Data) -> (width: Int, height: Int)? {
        let b = [UInt8](data)
        guard b.count >= 8 else { return nil }
        let w = (Int(b[4]) << 8) | Int(b[5])
        let h = (Int(b[6]) << 8) | Int(b[7])
        guard (16...1920).contains(w), (16...1080).contains(h) else { return nil }
        return (w & ~1, h & ~1)
    }

    static func ack(_ data: Data) -> UInt32? {
        let b = [UInt8](data)
        guard b.count >= 5, b[0] == 0 else { return nil }
        return (0..<4).reduce(UInt32(0)) { $0 | (UInt32(b[$1 + 1]) << ($1 * 8)) }
    }
}

/// 凯越全系尔雅（Erya）完整投屏协议：
/// - 支持 2026 凯越 450RR 曼岛二代（BLE 0xAAA0 引导 + 个人热点 + TCP H.264 11113/11111）
/// - 支持全系尔雅仪表（Dash-AP / Wi-Fi Direct / BLE+热点 / H.264 / JPEG 420 & 422 / 老款 UDP 11111）
enum KoveEryaProtocol {
    static let defaultVideoPort: UInt16 = 11111
    static let defaultControlPort: UInt16 = 11113
    static let maxPayload = 2 * 1024 * 1024
    static let maxLongSide = 2560

    // Video channel function codes (header byte [3])
    static let funcVideoData: UInt8 = 0x00
    static let funcMirrorStart: UInt8 = 0x04
    static let funcMirrorStop: UInt8 = 0x05
    static let funcWidthHeight: UInt8 = 0x06
    static let funcJpeg: UInt8 = 0x07
    static let funcAck: UInt8 = 0x0F

    // BLE 0xAAA0 GATT UUIDs (2026 450RR 曼岛2 & Erya BLE bootstrap)
    static let bleServiceAAA0 = "0000AAA0-0000-1000-8000-00805F9B34FB"
    static let bleCharIpAAA1 = "0000AAA1-0000-1000-8000-00805F9B34FB"
    static let bleCharSsidAAA2 = "0000AAA2-0000-1000-8000-00805F9B34FB"
    static let bleCharPwdAAA3 = "0000AAA3-0000-1000-8000-00805F9B34FB"
    static let bleCharOkAAA4 = "0000AAA4-0000-1000-8000-00805F9B34FB"
    static let bleCharMacAAA5 = "0000AAA5-0000-1000-8000-00805F9B34FB"
    static let bleCharTcpCtrlAAA9 = "0000AAA9-0000-1000-8000-00805F9B34FB"
    static let bleCharTcpMirrorAAAA = "0000AAAA-0000-1000-8000-00805F9B34FB"

    enum NetworkMode: Equatable, Sendable {
        case dashAP
        case wifiDirectP2P
        case bleBootstrap
        case directIP
    }

    struct QrConfig: Equatable, Sendable {
        let rawUrl: String
        let name: String
        let device: String
        let ssid: String
        let pwd: String
        let ip: String
        let mac: String
        let videoPort: UInt16
        let controlPort: UInt16
        let width: Int
        let height: Int
        let mode: NetworkMode

        var summary: String {
            switch mode {
            case .bleBootstrap:
                return "BLE 引导模式 · 设备 \(device) (\(videoPort)/\(controlPort))"
            case .dashAP:
                return "仪表热点模式 · \(ssid) -> \(ip):\(videoPort)"
            case .wifiDirectP2P:
                return "Wi-Fi Direct · \(name) (\(videoPort)/\(controlPort))"
            case .directIP:
                return "直连模式 · \(ip):\(videoPort)/\(controlPort)"
            }
        }
    }

    struct Parameters: Equatable, Sendable {
        let portraitWidth: Int
        let portraitHeight: Int
        let width: Int      // landscapeWidth
        let height: Int     // landscapeHeight
        let frameRate: Int
        let bitRate: Int    // 420 / 422 -> JPEG; else H.264 kbps (e.g. 2000 -> 2 Mbps)

        var encoding: Int { bitRate }
        var isJpegMode: Bool { bitRate == 420 || bitRate == 422 }
        var isH264Mode: Bool { !isJpegMode }

        var effectiveFPS: Int {
            if isJpegMode {
                return max(5, min(15, frameRate > 0 ? frameRate : 15))
            }
            return max(15, min(60, frameRate > 0 ? frameRate : 30))
        }

        var h264BitrateBps: Int {
            let kbps = bitRate >= 300 ? bitRate : 2000
            return max(500_000, min(8_000_000, kbps * 1000))
        }

        var preferVbr: Bool { width == 1280 && height == 640 }

        init(portraitWidth: Int = 0, portraitHeight: Int = 0, width: Int, height: Int, frameRate: Int = 30, bitRate: Int) {
            self.portraitWidth = portraitWidth
            self.portraitHeight = portraitHeight
            self.width = width
            self.height = height
            self.frameRate = frameRate > 0 ? frameRate : 30
            self.bitRate = bitRate
        }
    }

    enum Reply {
        case parameters(Parameters)
        case event([String: Any])
    }

    static func parseQrUrl(_ raw: String) -> QrConfig? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        let query: String
        if let qRange = trimmed.range(of: "?") {
            query = String(trimmed[qRange.upperBound...])
        } else {
            query = trimmed
        }
        guard query.contains("=") else { return nil }

        var name = ""
        var device = ""
        var ssid = ""
        var pwd = ""
        var ip = ""
        var mac = ""
        var port1 = defaultVideoPort
        var port2 = defaultControlPort
        var w = 0
        var h = 0

        for pair in query.split(separator: "&") {
            guard let eq = pair.firstIndex(of: "=") else { continue }
            let k = pair[..<eq].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let rawVal = String(pair[pair.index(after: eq)...]).trimmingCharacters(in: .whitespacesAndNewlines)
            let v = rawVal.removingPercentEncoding ?? rawVal
            switch k {
            case "name": name = v
            case "device": device = v
            case "ssid": ssid = v
            case "pwd", "password": pwd = v
            case "ip": ip = v
            case "mac": mac = v
            case "port1":
                if let p = Int(v), (1...65535).contains(p) { port1 = UInt16(p) }
            case "port2":
                if let p = Int(v), (1...65535).contains(p) { port2 = UInt16(p) }
            case "w", "width":
                if let n = Int(v), n > 0 { w = n }
            case "h", "height":
                if let n = Int(v), n > 0 { h = n }
            default:
                break
            }
        }
        guard !name.isEmpty || !device.isEmpty || !ssid.isEmpty || !ip.isEmpty else { return nil }

        let mode: NetworkMode
        if name.caseInsensitiveCompare("AP") == .orderedSame {
            mode = .dashAP
        } else if !name.isEmpty {
            mode = .wifiDirectP2P
        } else if !device.isEmpty {
            mode = .bleBootstrap
        } else if !ssid.isEmpty {
            mode = .dashAP
        } else {
            mode = .directIP
        }
        return QrConfig(
            rawUrl: trimmed, name: name, device: device, ssid: ssid, pwd: pwd,
            ip: ip, mac: mac, videoPort: port1, controlPort: port2, width: w, height: h, mode: mode
        )
    }

    static func packet(_ function: UInt8, field45: UInt16 = 0, field67: UInt16 = 0, payload: Data = Data()) -> Data {
        precondition(payload.count <= maxPayload)
        var data = Data(capacity: 12 + payload.count)
        data.append(contentsOf: [
            0xAA, 0xBB, 0xCC, function,
            UInt8(truncatingIfNeeded: field45),
            UInt8(truncatingIfNeeded: field45 >> 8),
            UInt8(truncatingIfNeeded: field67),
            UInt8(truncatingIfNeeded: field67 >> 8)
        ])
        appendLE(UInt32(payload.count), to: &data)
        data.append(payload)
        return data
    }

    private static func appendLE(_ value: UInt32, to data: inout Data) {
        for i in 0..<4 {
            data.append(UInt8(truncatingIfNeeded: value >> (8 * i)))
        }
    }

    /// func=0x04 MIRROR_START (16 bytes): shortSide (even), longSide (<=2560, even).
    static func start(width: Int = 640, height: Int = 352) -> Data {
        let shortSide = max(16, min(width, height) & ~1)
        let longSide = max(shortSide, min(maxLongSide, max(width, height) & ~1))
        return packet(funcMirrorStart, payload: Data([
            UInt8(truncatingIfNeeded: shortSide),
            UInt8(truncatingIfNeeded: shortSide >> 8),
            UInt8(truncatingIfNeeded: longSide),
            UInt8(truncatingIfNeeded: longSide >> 8)
        ]))
    }

    /// func=0x05 MIRROR_STOP (12 bytes, empty payload).
    static func stop() -> Data {
        packet(funcMirrorStop)
    }

    /// func=0x06 WIDTH_HEIGHT / 2-second heartbeat (16 bytes).
    static func heartbeat(width: Int, height: Int) -> Data {
        let w = max(16, width & ~1)
        let h = max(16, height & ~1)
        return packet(funcWidthHeight, payload: Data([
            UInt8(truncatingIfNeeded: w),
            UInt8(truncatingIfNeeded: w >> 8),
            UInt8(truncatingIfNeeded: h),
            UInt8(truncatingIfNeeded: h >> 8)
        ]))
    }

    /// Exact 16-bit checksum verified 211/211 frames on 2026 Kove 450RR 曼岛2:
    /// computed strictly over raw Annex-B NALU bytes (excluding the 4-byte timestamp!).
    static func calculateChecksum16Fast(_ nalu: Data) -> UInt16 {
        var sum: UInt64 = 0
        nalu.withUnsafeBytes { raw in
            let bytes = raw.bindMemory(to: UInt8.self)
            let n = bytes.count
            var i = 0
            while i + 3 < n {
                let word = UInt64(bytes[i])
                    | (UInt64(bytes[i + 1]) << 8)
                    | (UInt64(bytes[i + 2]) << 16)
                    | (UInt64(bytes[i + 3]) << 24)
                sum &+= word
                i += 4
            }
            while i < n {
                sum &+= UInt64(bytes[i])
                i += 1
            }
        }
        return UInt16(truncatingIfNeeded: ((sum & 0xFFFF) + (sum >> 16)) & 0xFFFF)
    }

    /// func=0x00 H.264 NALU packet (12B header + 4B LE timestampMs + raw Annex-B NALU).
    static func h264Nalu(_ annexBNalu: Data, videoIndex: UInt16, timestampMs: UInt32) throws -> Data {
        guard annexBNalu.count > 4, annexBNalu.count <= maxPayload - 4 else {
            throw KoveProtocolError.protocolFailure("Erya H.264 NALU 长度异常")
        }
        let cksum = calculateChecksum16Fast(annexBNalu)
        var body = Data(capacity: 4 + annexBNalu.count)
        appendLE(timestampMs, to: &body)
        body.append(annexBNalu)
        return packet(funcVideoData, field45: videoIndex, field67: cksum, payload: body)
    }

    /// Splits an Annex-B buffer into individual NALUs, each normalized to 4-byte `00 00 00 01` start code.
    static func splitAnnexBNalus(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        let n = bytes.count
        guard n >= 4 else { return [] }
        var result: [Data] = []
        var i = 0
        var bodyStart: Int? = nil

        func appendUnit(_ start: Int, _ end: Int) {
            guard end > start else { return }
            var unit = Data(capacity: 4 + (end - start))
            unit.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
            unit.append(contentsOf: bytes[start..<end])
            result.append(unit)
        }

        while i < n {
            var scLen = 0
            if i + 3 < n && bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 0 && bytes[i + 3] == 1 {
                scLen = 4
            } else if i + 2 < n && bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1 {
                scLen = 3
            }
            if scLen > 0 {
                if let start = bodyStart {
                    appendUnit(start, i)
                }
                i += scLen
                bodyStart = i
            } else {
                i += 1
            }
        }
        if let start = bodyStart {
            appendUnit(start, n)
        }
        return result
    }

    static func naluType(_ annexBNalu: Data) -> UInt8? {
        guard annexBNalu.count >= 5 else { return nil }
        let b0 = annexBNalu[annexBNalu.startIndex]
        let b1 = annexBNalu[annexBNalu.startIndex + 1]
        let b2 = annexBNalu[annexBNalu.startIndex + 2]
        let b3 = annexBNalu[annexBNalu.startIndex + 3]
        if b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1 {
            return annexBNalu[annexBNalu.startIndex + 4] & 0x1F
        }
        if b0 == 0 && b1 == 0 && b2 == 1 {
            return b3 & 0x1F
        }
        return nil
    }

    /// func=0x07 JPEG single frame packet.
    static func jpeg(_ jpeg: Data, milliseconds: UInt32) throws -> Data {
        guard !jpeg.isEmpty, jpeg.count <= maxPayload - 4 else {
            throw KoveProtocolError.protocolFailure("Erya JPEG 长度异常")
        }
        var body = Data(capacity: 4 + jpeg.count)
        appendLE(milliseconds, to: &body)
        body.append(jpeg)
        return packet(funcJpeg, payload: body)
    }

    static func parseOkReplyBody(_ b: [UInt8]) throws -> Parameters {
        guard b.count >= 11 else {
            throw KoveProtocolError.protocolFailure("Erya OK 响应长度不足")
        }
        func u16(_ i: Int) -> Int { Int(b[i]) | (Int(b[i + 1]) << 8) }
        let pW = (u16(0) + 1) & ~1
        let pH = (u16(2) + 1) & ~1
        let lW = (u16(4) + 1) & ~1
        let lH = (u16(6) + 1) & ~1
        let fps = Int(b[8])
        let bitRate = u16(9)
        guard (16...2560).contains(lW), (16...2560).contains(lH), lW * lH <= 4_194_304 else {
            throw KoveProtocolError.protocolFailure("Erya 仪表尺寸异常 \(lW)x\(lH)")
        }
        return Parameters(
            portraitWidth: pW,
            portraitHeight: pH,
            width: lW,
            height: lH,
            frameRate: fps > 0 ? fps : 30,
            bitRate: bitRate
        )
    }

    static func read(_ read: (Int) throws -> Data) throws -> Reply {
        let prefix = [UInt8](try read(2))
        if prefix == [0x4F, 0x4B] { // "OK"
            let b = [UInt8](try read(11))
            return .parameters(try parseOkReplyBody(b))
        }
        guard prefix == [0xAA, 0xBB] else {
            throw KoveProtocolError.protocolFailure("Erya 响应帧头不匹配")
        }
        let header = [UInt8](try read(10))
        guard header[0] == 0xCC, header[1] == funcAck else {
            throw KoveProtocolError.protocolFailure("Erya 响应功能码不匹配")
        }
        let length = (0..<4).reduce(UInt32(0)) { $0 | (UInt32(header[6 + $1]) << (8 * $1)) }
        guard length > 0, length <= 4096 else {
            throw KoveProtocolError.protocolFailure("Erya 响应长度异常")
        }
        let data = try read(Int(length))
        guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw KoveProtocolError.protocolFailure("Erya 响应 JSON 异常")
        }
        return .event(json)
    }

    static func parseDatagramReply(_ data: Data) throws -> Reply {
        let b = [UInt8](data)
        guard b.count >= 12 else {
            throw KoveProtocolError.protocolFailure("Erya UDP 响应过短")
        }
        if b[0] == 0x4F && b[1] == 0x4B && b.count >= 13 {
            return .parameters(try parseOkReplyBody(Array(b[2..<13])))
        }
        if b[0] == 0xAA && b[1] == 0xBB && b[2] == 0xCC && b[3] == funcAck {
            let len = (0..<4).reduce(UInt32(0)) { $0 | (UInt32(b[8 + $1]) << (8 * $1)) }
            if len > 0 && len <= 4096 && 12 + Int(len) <= b.count {
                let slice = Data(b[12..<(12 + Int(len))])
                if let json = try JSONSerialization.jsonObject(with: slice) as? [String: Any] {
                    return .event(json)
                }
            }
        }
        throw KoveProtocolError.protocolFailure("Erya UDP 未知响应")
    }

    static func readControl(_ read: (Int) throws -> Data) throws -> [String: Any] {
        guard try read(2) == Data([0x45, 0x59]) else { // "EY"
            throw KoveProtocolError.protocolFailure("Erya 控制帧头不匹配")
        }
        let h = [UInt8](try read(8))
        func u32BE(_ offset: Int) -> Int {
            (0..<4).reduce(0) { ($0 << 8) | Int(h[offset + $1]) }
        }
        let jsonLen = u32BE(0)
        let extraLen = u32BE(4)
        guard jsonLen > 0, jsonLen <= 65536, extraLen <= maxPayload else {
            throw KoveProtocolError.protocolFailure("Erya 控制帧长度异常")
        }
        let body = try read(jsonLen)
        if extraLen > 0 {
            _ = try read(extraLen)
        }
        guard let json = try JSONSerialization.jsonObject(with: body) as? [String: Any] else {
            throw KoveProtocolError.protocolFailure("Erya 控制 JSON 异常")
        }
        return json
    }

    static func encodeControlFrame(json: String, extra: Data = Data()) -> Data {
        let jb = Data(json.utf8)
        var out = Data(capacity: 10 + jb.count + extra.count)
        out.append(contentsOf: [0x45, 0x59])
        var jLen = UInt32(jb.count).bigEndian
        var eLen = UInt32(extra.count).bigEndian
        withUnsafeBytes(of: &jLen) { out.append(contentsOf: $0) }
        withUnsafeBytes(of: &eLen) { out.append(contentsOf: $0) }
        out.append(jb)
        out.append(extra)
        return out
    }
}

/// 思骑 BLE（450 Rally）`byteCat` 100B 分片封装与分段 JSON 流解析。
enum KoveByteCat {
    static func encode(_ json: String, sequence: inout UInt16) -> [Data] {
        let jsonData = Data(json.utf8)
        let sum = jsonData.reduce(UInt8(0), &+)
        var payload = jsonData
        payload.append(contentsOf: [(sum >> 4) | 0x80, (sum & 0x0F) | 0x80, 0])
        return stride(from: 0, to: payload.count, by: 100).map { start in
            let end = min(payload.count, start + 100)
            let part = payload.subdata(in: start..<end)
            var out = Data([0xFE, UInt8((sequence >> 8) & 0xFF), UInt8(sequence & 0xFF)])
            sequence &+= 1
            out.append(part)
            out.append(0xFF)
            if part.count < 100 {
                out.append(Data(repeating: 0, count: 100 - part.count))
            }
            return out
        }
    }
}

struct KoveJsonStreamAssembler {
    private var pending = Data()

    mutating func append(_ fragment: Data) -> [[String: Any]] {
        pending.append(fragment)
        let bytes = [UInt8](pending)
        var depth = 0
        var begin = 0
        var consumed = 0
        var quoted = false
        var escaped = false
        var result: [[String: Any]] = []

        for (i, b) in bytes.enumerated() {
            if escaped { escaped = false; continue }
            if b == 92 && quoted { escaped = true; continue }
            if b == 34 { quoted.toggle(); continue }
            if quoted { continue }
            if b == 123 {
                if depth == 0 { begin = i }
                depth += 1
            } else if b == 125 && depth > 0 {
                depth -= 1
                if depth == 0 {
                    if let obj = try? JSONSerialization.jsonObject(with: Data(bytes[begin...i])) as? [String: Any] {
                        result.append(obj)
                    }
                    consumed = i + 1
                }
            }
        }
        if consumed > 0 {
            pending.removeFirst(consumed)
        }
        if pending.count > 8192 {
            pending.removeAll()
        }
        return result
    }
}

protocol KoveJpegTransportConnection: AnyObject {
    var isConnected: Bool { get }
    var canSendNextFrame: Bool { get }
    var negotiatedSize: (width: Int, height: Int) { get }
    var onReadyForNextFrame: (() -> Void)? { get set }
    func sendJPEG(_ jpeg: Data)
    func stop()
}

/// 凯越 625X（Yunmo TCP 8200）连接与发送调度。
final class KoveYunmoConnection: KoveJpegTransportConnection, @unchecked Sendable {
    private let lock = NSLock()
    private let sendQueue = DispatchQueue(label: "MoTou.yunmo.send", qos: .userInitiated)
    private var running = false
    private var connected = false
    private var socket: KoveTCPSocket?
    private var width = 640
    private var height = 480
    private var confirmed = false
    private var simpleNaviActive = false
    private var sent: Int64 = -1
    private var pendingSends: Int64 = 0
    private var acked: Int64 = -1
    private var lastAckUptime = ProcessInfo.processInfo.systemUptime
    private var sentTimestamps: [Int64: TimeInterval] = [:]
    private var sentFrames: Int64 = 0
    private var sentBytes: Int64 = 0
    private var readyHandler: (() -> Void)?

    var onReadyForNextFrame: (() -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return readyHandler }
        set { lock.lock(); readyHandler = newValue; lock.unlock() }
    }

    var isConnected: Bool {
        lock.lock(); defer { lock.unlock() }
        return running && connected
    }

    var canSendNextFrame: Bool {
        lock.lock(); defer { lock.unlock() }
        return running && connected && !simpleNaviActive && socket != nil && (sent + pendingSends - acked) < 2
    }

    var negotiatedSize: (width: Int, height: Int) {
        lock.lock(); defer { lock.unlock() }
        return (width, height)
    }

    func start(
        targetIP: String,
        onConnected: @escaping (Int, Int, Int, String) -> Void,
        onDisconnected: @escaping (String) -> Void,
        onStatus: @escaping (String) -> Void,
        onLog: @escaping (String) -> Void,
        onStats: @escaping (Int64, Int64) -> Void
    ) {
        stop()
        lock.lock()
        running = true
        connected = false
        width = 640
        height = 480
        pendingSends = 0
        sentTimestamps.removeAll()
        lock.unlock()

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.workerLoop(
                targetIP: targetIP,
                onConnected: onConnected,
                onDisconnected: onDisconnected,
                onStatus: onStatus,
                onLog: onLog,
                onStats: onStats
            )
        }
    }

    func sendJPEG(_ jpeg: Data) {
        let sock: KoveTCPSocket
        let frameId: UInt32
        let frameSeq: Int64
        lock.lock()
        guard running, connected, !simpleNaviActive, let s = socket, (sent + pendingSends - acked) < 2 else {
            lock.unlock()
            return
        }
        if sent < 0 && pendingSends == 0 { lastAckUptime = ProcessInfo.processInfo.systemUptime }
        pendingSends += 1
        frameSeq = sent + pendingSends
        frameId = UInt32(truncatingIfNeeded: frameSeq)
        sock = s
        lock.unlock()

        sendQueue.async { [weak self] in
            guard let self else { return }
            let sendNow = ProcessInfo.processInfo.systemUptime
            self.lock.lock()
            let stillValid = self.running && self.connected && !self.simpleNaviActive && self.socket === sock
            self.pendingSends = max(0, self.pendingSends - 1)
            if stillValid {
                if frameSeq > self.sent { self.sent = frameSeq }
                self.sentTimestamps[frameSeq] = sendNow
                if self.sentTimestamps.count > 16 {
                    let cutoff = frameSeq - 8
                    self.sentTimestamps = self.sentTimestamps.filter { $0.key >= cutoff }
                }
            }
            self.lock.unlock()
            guard stillValid else { return }

            do {
                let packet = try KoveYunmoProtocol.jpeg(jpeg, id: frameId)
                try sock.writeAll(packet)
                self.lock.lock()
                self.sentFrames += 1
                self.sentBytes += Int64(jpeg.count)
                self.lock.unlock()
            } catch {
                sock.close()
            }
        }
    }

    func stop() {
        lock.lock()
        running = false
        connected = false
        let sock = socket
        socket = nil
        lock.unlock()
        if let sock {
            try? sock.writeAll(KoveYunmoProtocol.simple(0xA0, Data([2])), timeoutSeconds: 0.15)
            try? sock.writeAll(KoveYunmoProtocol.simple(0xA0, Data([5])), timeoutSeconds: 0.15)
            sock.close()
        }
    }

    private func isRunning() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return running
    }

    private func workerLoop(
        targetIP: String,
        onConnected: @escaping (Int, Int, Int, String) -> Void,
        onDisconnected: @escaping (String) -> Void,
        onStatus: @escaping (String) -> Void,
        onLog: @escaping (String) -> Void,
        onStats: @escaping (Int64, Int64) -> Void
    ) {
        while isRunning() {
            var currentSock: KoveTCPSocket?
            do {
                onStatus("正在连接 625X (Yunmo \(targetIP):\(KoveYunmoProtocol.port))")
                let sock = try KoveTCPSocket.connect(host: targetIP, port: KoveYunmoProtocol.port, timeoutSeconds: 4)
                currentSock = sock
                lock.lock()
                guard running else {
                    lock.unlock()
                    sock.close()
                    return
                }
                socket = sock
                connected = false
                confirmed = false
                simpleNaviActive = false
                width = 640
                height = 480
                sent = -1
                pendingSends = 0
                acked = -1
                sentTimestamps.removeAll()
                sentFrames = 0
                sentBytes = 0
                lock.unlock()

                onLog("Yunmo TCP 已连接 \(targetIP):8200，开始协商显示模式")
                let readCond = NSCondition()
                var readerErr: Error?
                var readerDone = false
                var reportedDim: (Int, Int)?
                var loggedShapes = Set<String>()
                var ackCount: Int64 = 0
                var ackWindowStart = ProcessInfo.processInfo.systemUptime
                var ackWindowCount: Int64 = 0
                var ackRttSumMs: Double = 0
                var ackRttSamples: Int = 0
                let logShapeOnce: (String, () -> String) -> Void = { key, builder in
                    let shouldLog: Bool = {
                        self.lock.lock(); defer { self.lock.unlock() }
                        return loggedShapes.insert(key).inserted
                    }()
                    if shouldLog {
                        onLog(builder())
                    }
                }

                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    guard let self else { return }
                    var pushback: UInt8? = nil
                    do {
                        while self.isRunning() {
                            let f = try KoveYunmoProtocol.read(
                                diagnostic: { msg in logShapeOnce("diag:\(msg.prefix(48))") { msg } },
                                tolerateChecksumMismatch: true,
                                pushback: &pushback,
                                readOptionalTrailer: { try sock.readOptionalByte(timeoutMs: 8) }
                            ) {
                                try sock.readExact($0, timeoutSeconds: self.isConnected ? 3600 : 15)
                            }
                            var notifyReady = false
                            readCond.lock()
                            switch f.command {
                            case 0x32:
                                logShapeOnce("32:\(f.payload.count)") {
                                    "Yunmo 收到 0x32 (\(f.payload.count)B): [\(KoveYunmoProtocol.hex(f.payload))]"
                                }
                                if let dims = KoveYunmoProtocol.dimensions(f.payload) {
                                    reportedDim = dims
                                    self.lock.lock()
                                    self.width = dims.width
                                    self.height = dims.height
                                    self.lock.unlock()
                                    onLog("Yunmo 仪表上报画幅(0x32)：\(dims.width)×\(dims.height)")
                                }
                            case 0x33:
                                logShapeOnce("33:\(f.payload.count)") {
                                    "Yunmo 收到 0x33 (\(f.payload.count)B): [\(KoveYunmoProtocol.hex(f.payload))]"
                                }
                                if let dims = KoveYunmoProtocol.dimensions(f.payload) {
                                    reportedDim = dims
                                    self.lock.lock()
                                    self.width = dims.width
                                    self.height = dims.height
                                    self.lock.unlock()
                                    onLog("Yunmo 仪表上报画幅(0x33)：\(dims.width)×\(dims.height)")
                                }
                                var becameConfirmed = false
                                self.lock.lock()
                                if !self.confirmed {
                                    self.confirmed = true
                                    self.sent = -1
                                    self.pendingSends = 0
                                    self.acked = -1
                                    self.sentTimestamps.removeAll()
                                    self.lastAckUptime = ProcessInfo.processInfo.systemUptime
                                    becameConfirmed = true
                                }
                                self.lock.unlock()
                                if becameConfirmed {
                                    onLog("Yunmo 仪表已确认地图投屏模式 (0x33)")
                                }
                            case 0xA0:
                                let op = f.payload.first ?? 0xFF
                                if op == 6 {
                                    self.lock.lock()
                                    self.confirmed = true
                                    self.simpleNaviActive = false
                                    self.sent = -1
                                    self.pendingSends = 0
                                    self.acked = -1
                                    self.sentTimestamps.removeAll()
                                    self.lastAckUptime = ProcessInfo.processInfo.systemUptime
                                    self.lock.unlock()
                                    notifyReady = true
                                    onLog("Yunmo 仪表进入全屏投屏模式 (0xA0{6})")
                                } else if op == 5 {
                                    self.lock.lock()
                                    self.simpleNaviActive = true
                                    self.lock.unlock()
                                    onLog("Yunmo 仪表切换至简图箭头模式 (0xA0{5})，暂停推图")
                                } else if op == 2 {
                                    readerErr = KoveProtocolError.protocolFailure("Yunmo 仪表已退出投屏 (0xA0{2})")
                                } else if let id = KoveYunmoProtocol.ack(f.payload) {
                                    let now = ProcessInfo.processInfo.systemUptime
                                    var rttMs: Double?
                                    self.lock.lock()
                                    let ackSeq = Int64(id)
                                    if ackSeq <= self.sent && ackSeq > self.acked {
                                        self.acked = ackSeq
                                        self.lastAckUptime = now
                                        notifyReady = true
                                        if let sentAt = self.sentTimestamps.removeValue(forKey: ackSeq) {
                                            rttMs = max(0, (now - sentAt) * 1000.0)
                                        }
                                    }
                                    let sf = self.sentFrames
                                    let sb = self.sentBytes
                                    self.lock.unlock()
                                    ackCount += 1
                                    ackWindowCount += 1
                                    if let rttMs {
                                        ackRttSumMs += rttMs
                                        ackRttSamples += 1
                                    }
                                    if ackCount == 1 {
                                        ackWindowStart = now
                                        ackWindowCount = 0
                                        let rttText = rttMs.map { String(format: ", RTT %.0f ms", $0) } ?? ""
                                        onLog("Yunmo 收到首帧图片确认 ACK frameId=\(id)\(rttText)")
                                    } else if ackCount % 60 == 0 {
                                        let elapsed = max(0.05, now - ackWindowStart)
                                        let realFPS = Double(ackWindowCount) / elapsed
                                        let avgRtt = ackRttSamples > 0 ? ackRttSumMs / Double(ackRttSamples) : 0
                                        onLog(String(format: "Yunmo 已收到 %lld 次 ACK (frameId=%u, 仪表实测 %.1f FPS, 平均 ACK %.0f ms)", ackCount, id, realFPS, avgRtt))
                                        ackWindowStart = now
                                        ackWindowCount = 0
                                        ackRttSumMs = 0
                                        ackRttSamples = 0
                                    }
                                    onStats(sf, sb)
                                } else {
                                    logShapeOnce("A0:\(op):\(f.payload.count)") {
                                        String(format: "Yunmo 未识别 0xA0 帧 (len=%d): [%@]", f.payload.count, KoveYunmoProtocol.hex(f.payload))
                                    }
                                }
                            case 0x34:
                                onLog("Yunmo 收到拒绝帧 0x34 (\(f.payload.count)B): [\(KoveYunmoProtocol.hex(f.payload))]")
                                readerErr = KoveProtocolError.protocolFailure("Yunmo 仪表拒绝显示请求 (0x34)")
                            default:
                                logShapeOnce("cmd:\(f.command):\(f.payload.count)") {
                                    String(format: "Yunmo 未识别指令 cmd=0x%02X len=%d [%@]", f.command, f.payload.count, KoveYunmoProtocol.hex(f.payload))
                                }
                            }
                            readCond.broadcast()
                            let shouldStop = readerErr != nil
                            readCond.unlock()
                            if notifyReady {
                                self.onReadyForNextFrame?()
                            }
                            if shouldStop { break }
                        }
                    } catch {
                        readCond.lock()
                        readerErr = error
                        readCond.broadcast()
                        readCond.unlock()
                    }
                    readCond.lock()
                    readerDone = true
                    readCond.broadcast()
                    readCond.unlock()
                }

                try sock.writeAll(KoveYunmoProtocol.simple(0xB0, Data([1, 0, 1])))
                for _ in 0..<3 {
                    lock.lock(); let alreadyOk = confirmed; lock.unlock()
                    if alreadyOk { break }
                    try sock.writeAll(KoveYunmoProtocol.simple(0xA0, Data([6])))
                    readCond.lock()
                    let waitUntil = Date().addingTimeInterval(2.0)
                    while isRunning() && !readerDone && readerErr == nil {
                        lock.lock(); let ok = confirmed; lock.unlock()
                        if ok { break }
                        if !readCond.wait(until: waitUntil) { break }
                    }
                    readCond.unlock()
                    lock.lock(); let ok = confirmed; lock.unlock()
                    if ok || readerDone || readerErr != nil { break }
                }

                lock.lock(); var ok = confirmed; lock.unlock()
                if !ok && !readerDone && readerErr == nil {
                    onLog("Yunmo 未收到 A0{6}/0x33 确认，尝试镜像模式 B0{7}+A0{7}")
                    try sock.writeAll(KoveYunmoProtocol.simple(0xB0, Data([7])))
                    try sock.writeAll(KoveYunmoProtocol.simple(0xA0, Data([7])))
                    readCond.lock()
                    let mirrorUntil = Date().addingTimeInterval(2.0)
                    while isRunning() && !readerDone && readerErr == nil {
                        lock.lock(); let mirrorOk = confirmed; lock.unlock()
                        if mirrorOk { break }
                        if !readCond.wait(until: mirrorUntil) { break }
                    }
                    readCond.unlock()
                    lock.lock(); ok = confirmed; lock.unlock()
                }

                readCond.lock()
                if reportedDim == nil && !readerDone && readerErr == nil {
                    let dimDeadline = Date().addingTimeInterval(1.5)
                    while isRunning() && !readerDone && readerErr == nil && reportedDim == nil {
                        if !readCond.wait(until: dimDeadline) { break }
                    }
                }
                let err = readerErr
                let finalDim = reportedDim
                readCond.unlock()

                if let err { throw err }
                let dims = finalDim ?? (640, 480)
                lock.lock()
                width = dims.0
                height = dims.1
                connected = true
                lastAckUptime = ProcessInfo.processInfo.systemUptime
                ok = confirmed
                lock.unlock()
                onLog("Yunmo 协商完成 \(dims.0)×\(dims.1) @ 最高 20 FPS (confirmed=\(ok), fallbackDim=\(finalDim == nil))")
                onStatus("已连接 625X (\(dims.0)×\(dims.1))")
                onConnected(dims.0, dims.1, 20, "凯越 625X (Yunmo)")

                readCond.lock()
                while isRunning() && !readerDone && readerErr == nil {
                    lock.lock()
                    let stalled = !simpleNaviActive && sent >= 0 && sent > acked && (ProcessInfo.processInfo.systemUptime - lastAckUptime) > 8
                    lock.unlock()
                    if stalled {
                        readerErr = KoveProtocolError.timeout("Yunmo 图片确认超时")
                        break
                    }
                    _ = readCond.wait(until: Date().addingTimeInterval(1))
                }
                let loopErr = readerErr
                readCond.unlock()
                if let loopErr { throw loopErr }
            } catch {
                currentSock?.close()
                lock.lock()
                let wasConn = connected
                connected = false
                socket = nil
                lock.unlock()
                if isRunning() {
                    onLog("Yunmo 会话中断/重试：\(error.localizedDescription)")
                    if wasConn {
                        onDisconnected(error.localizedDescription)
                    }
                    onStatus("等待 625X 连接：\(error.localizedDescription)")
                    Thread.sleep(forTimeInterval: 2.0)
                }
            }
        }
    }
}

/// 凯越全系尔雅（Erya）双模统一连接器：
/// - 同时支持 **H.264（2026 450RR 曼岛二代等，bitRate != 420 && != 422）** 与 **JPEG 420 / 422**；
/// - 同时支持 **TCP 控制 11113 + TCP 视频 11111** 与 **老款 UDP 11111**；
/// - H.264 每 NALU 独立封包（单调递增 `videoIndex` + `calculateChecksum16Fast`），首帧后启用每 2s `0x06` 心跳（绕过队列直发），
///   收到 `0x0F timestamp` 延迟 >2000ms 时立即清队列、丢弃非关键帧并请求 IDR。
final class KoveEryaConnection: KoveJpegTransportConnection, @unchecked Sendable {
    private struct QueuedNalu {
        let nalu: Data
        let naluType: UInt8
    }

    private let lock = NSLock()
    private let videoWriteLock = NSLock()
    private let h264Cond = NSCondition()
    private let wakeCond = NSCondition()
    private let jpegSendQueue = DispatchQueue(label: "MoTou.erya.jpegSend", qos: .userInitiated)
    private let maxH264QueuePackets = 48

    private var running = false
    private var connected = false
    private var h264Mode = true
    private var preferVbr = false
    private var streamPaused = false
    private var sendHeartEnabled = true
    private var waitingForKeyFrameAfterLag = false
    private var firstVideoFrameSent = false

    private var configuredIP = ""
    private var configuredVideoPort: UInt16 = KoveEryaProtocol.defaultVideoPort
    private var configuredControlPort: UInt16 = KoveEryaProtocol.defaultControlPort
    private var configuredUseTcpControl = true
    private var configuredUseTcpVideo = true

    private var controlSocket: KoveTCPSocket?
    private var videoSocket: KoveTCPSocket?
    private var videoUdpFD: Int32 = -1
    private var videoUdpAddr = sockaddr_in()

    private var width = 640
    private var height = 352
    private var targetFPS = 30
    private var h264BitrateBps = 2_000_000
    private var permit = false
    private var videoIndex: UInt16 = 0
    private var beganUptime = ProcessInfo.processInfo.systemUptime
    private var lastReplyUptime = ProcessInfo.processInfo.systemUptime
    private var sentFrames: Int64 = 0
    private var sentBytes: Int64 = 0

    private var h264Queue: [QueuedNalu] = []
    private var cachedSps: Data?
    private var cachedPps: Data?
    private var heartbeatTimer: DispatchSourceTimer?

    private var readyHandler: (() -> Void)?
    private var needKeyframeHandler: (() -> Void)?

    var onReadyForNextFrame: (() -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return readyHandler }
        set { lock.lock(); readyHandler = newValue; lock.unlock() }
    }

    var onNeedKeyframe: (() -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return needKeyframeHandler }
        set { lock.lock(); needKeyframeHandler = newValue; lock.unlock() }
    }

    var isConnected: Bool {
        lock.lock(); defer { lock.unlock() }
        return running && connected
    }

    var isH264Mode: Bool {
        lock.lock(); defer { lock.unlock() }
        return h264Mode
    }

    var canSendNextFrame: Bool {
        lock.lock(); defer { lock.unlock() }
        return running && connected && !h264Mode && !streamPaused && (videoSocket != nil || videoUdpFD >= 0) && permit
    }

    var negotiatedSize: (width: Int, height: Int) {
        lock.lock(); defer { lock.unlock() }
        return (width, height)
    }

    func hintEndpoint(
        ip: String,
        videoPort: UInt16? = nil,
        controlPort: UInt16? = nil,
        useTcpControl: Bool? = nil,
        useTcpVideo: Bool? = nil
    ) {
        let clean = ip.trimmingCharacters(in: .whitespacesAndNewlines)
        lock.lock()
        if !clean.isEmpty { configuredIP = clean }
        if let vp = videoPort, vp > 0 { configuredVideoPort = vp }
        if let cp = controlPort, cp > 0 { configuredControlPort = cp }
        if let tc = useTcpControl { configuredUseTcpControl = tc }
        if let tv = useTcpVideo { configuredUseTcpVideo = tv }
        lock.unlock()
        wakeCond.lock()
        wakeCond.broadcast()
        wakeCond.unlock()
    }

    func start(
        targetIP: String,
        videoPort: UInt16 = KoveEryaProtocol.defaultVideoPort,
        controlPort: UInt16 = KoveEryaProtocol.defaultControlPort,
        useTcpControl: Bool = true,
        useTcpVideo: Bool = true,
        requestWidth: Int = 640,
        requestHeight: Int = 352,
        onConnected: @escaping (KoveEryaProtocol.Parameters, String) -> Void,
        onDisconnected: @escaping (String) -> Void,
        onStatus: @escaping (String) -> Void,
        onLog: @escaping (String) -> Void,
        onStats: @escaping (Int64, Int64) -> Void
    ) {
        stop()
        lock.lock()
        running = true
        connected = false
        configuredIP = targetIP.trimmingCharacters(in: .whitespacesAndNewlines)
        configuredVideoPort = videoPort > 0 ? videoPort : KoveEryaProtocol.defaultVideoPort
        configuredControlPort = controlPort > 0 ? controlPort : KoveEryaProtocol.defaultControlPort
        configuredUseTcpControl = useTcpControl
        configuredUseTcpVideo = useTcpVideo
        width = requestWidth
        height = requestHeight
        lock.unlock()

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.workerLoop(
                requestWidth: requestWidth,
                requestHeight: requestHeight,
                onConnected: onConnected,
                onDisconnected: onDisconnected,
                onStatus: onStatus,
                onLog: onLog,
                onStats: onStats
            )
        }
    }

    func sendH264(_ annexB: Data, isKeyframe: Bool) {
        guard annexB.count > 4 else { return }
        lock.lock()
        let activeH264 = running && connected && h264Mode && !streamPaused
        lock.unlock()
        guard activeH264 else { return }

        let nalus = KoveEryaProtocol.splitAnnexBNalus(annexB)
        guard !nalus.isEmpty else { return }

        var triggerNeedKeyframe = false
        h264Cond.lock()
        var hasIdr = isKeyframe
        var incomingHasSps = false
        var incomingHasPps = false
        for nalu in nalus {
            if let nt = KoveEryaProtocol.naluType(nalu) {
                if nt == 7 { cachedSps = nalu; incomingHasSps = true }
                else if nt == 8 { cachedPps = nalu; incomingHasPps = true }
                else if nt == 5 { hasIdr = true }
            }
        }

        if waitingForKeyFrameAfterLag {
            if !hasIdr {
                h264Cond.unlock()
                return // Drop non-IDR delta frames after >2s lag until fresh IDR arrives
            }
            waitingForKeyFrameAfterLag = false
            h264Queue.removeAll(keepingCapacity: true)
            if !incomingHasSps, let sps = cachedSps { h264Queue.append(QueuedNalu(nalu: sps, naluType: 7)) }
            if !incomingHasPps, let pps = cachedPps { h264Queue.append(QueuedNalu(nalu: pps, naluType: 8)) }
        } else if hasIdr && h264Queue.count > 8 {
            h264Queue.removeAll(keepingCapacity: true)
        }

        for nalu in nalus {
            if h264Queue.count >= maxH264QueuePackets {
                h264Queue.removeAll(keepingCapacity: true)
                waitingForKeyFrameAfterLag = true
                triggerNeedKeyframe = true
                break
            }
            let nt = KoveEryaProtocol.naluType(nalu) ?? 0
            h264Queue.append(QueuedNalu(nalu: nalu, naluType: nt))
        }
        h264Cond.broadcast()
        h264Cond.unlock()

        if triggerNeedKeyframe {
            onNeedKeyframe?()
        }
    }

    func sendJPEG(_ jpeg: Data) {
        let elapsedMs: UInt32
        lock.lock()
        guard running, connected, !h264Mode, !streamPaused, permit,
              (videoSocket != nil || videoUdpFD >= 0) else {
            lock.unlock()
            return
        }
        permit = false
        elapsedMs = UInt32(truncatingIfNeeded: UInt64(max(0, ProcessInfo.processInfo.systemUptime - beganUptime) * 1000))
        lock.unlock()

        jpegSendQueue.async { [weak self] in
            guard let self else { return }
            do {
                let packet = try KoveEryaProtocol.jpeg(jpeg, milliseconds: elapsedMs)
                try self.writeVideoRaw(packet)
                self.lock.lock()
                self.sentFrames += 1
                self.sentBytes += Int64(jpeg.count)
                self.lock.unlock()
                self.armHeartbeatOnFirstFrame()
            } catch {
                self.closeTransportSockets()
            }
        }
    }

    func stop() {
        lock.lock()
        let wasConnected = connected
        running = false
        connected = false
        permit = false
        lock.unlock()

        cancelHeartbeatTimer()
        if wasConnected {
            try? writeVideoRaw(KoveEryaProtocol.stop(), timeoutSeconds: 0.15)
        }
        closeTransportSockets()

        h264Cond.lock()
        h264Queue.removeAll()
        h264Cond.broadcast()
        h264Cond.unlock()

        wakeCond.lock()
        wakeCond.broadcast()
        wakeCond.unlock()
    }

    private func isRunning() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return running
    }

    private func writeVideoRaw(_ data: Data, timeoutSeconds: TimeInterval = 3.0) throws {
        videoWriteLock.lock()
        defer { videoWriteLock.unlock() }
        lock.lock()
        let tcp = videoSocket
        let udp = videoUdpFD
        var addr = videoUdpAddr
        lock.unlock()

        if let tcp {
            try tcp.writeAll(data, timeoutSeconds: timeoutSeconds)
            return
        }
        if udp >= 0 {
            let rc: Int = data.withUnsafeBytes { raw in
                guard let base = raw.baseAddress else { return -1 }
                return withUnsafePointer(to: &addr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        Darwin.sendto(udp, base, data.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
            if rc < 0 {
                throw KoveProtocolError.system("UDP sendto", errno)
            }
            return
        }
        throw KoveProtocolError.closed
    }

    private func closeTransportSockets() {
        lock.lock()
        let c = controlSocket
        let v = videoSocket
        let u = videoUdpFD
        controlSocket = nil
        videoSocket = nil
        videoUdpFD = -1
        lock.unlock()
        v?.close()
        c?.close()
        if u >= 0 {
            _ = Darwin.close(u)
        }
    }

    private func armHeartbeatOnFirstFrame() {
        lock.lock()
        if firstVideoFrameSent || !running || !connected {
            lock.unlock()
            return
        }
        firstVideoFrameSent = true
        lock.unlock()

        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
        timer.schedule(deadline: .now() + 2.0, repeating: 2.0)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            self.lock.lock()
            let shouldSend = self.running && self.connected && self.sendHeartEnabled
            let w = self.width
            let h = self.height
            self.lock.unlock()
            guard shouldSend else { return }
            try? self.writeVideoRaw(KoveEryaProtocol.heartbeat(width: w, height: h), timeoutSeconds: 1.0)
        }
        lock.lock()
        heartbeatTimer?.cancel()
        heartbeatTimer = timer
        lock.unlock()
        timer.resume()
    }

    private func cancelHeartbeatTimer() {
        lock.lock()
        let t = heartbeatTimer
        heartbeatTimer = nil
        lock.unlock()
        t?.cancel()
    }

    private func workerLoop(
        requestWidth: Int,
        requestHeight: Int,
        onConnected: @escaping (KoveEryaProtocol.Parameters, String) -> Void,
        onDisconnected: @escaping (String) -> Void,
        onStatus: @escaping (String) -> Void,
        onLog: @escaping (String) -> Void,
        onStats: @escaping (Int64, Int64) -> Void
    ) {
        while isRunning() {
            lock.lock()
            let targetIP = configuredIP
            let vPort = configuredVideoPort
            let cPort = configuredControlPort
            let useCtrl = configuredUseTcpControl
            let useTcpVid = configuredUseTcpVideo
            lock.unlock()

            if targetIP.isEmpty {
                onStatus("等待凯越尔雅仪表 IP（请先蓝牙引导或扫码/设置 IP）")
                wakeCond.lock()
                _ = wakeCond.wait(until: Date().addingTimeInterval(1.5))
                wakeCond.unlock()
                continue
            }

            do {
                onStatus("正在连接凯越尔雅仪表 \(targetIP):\(vPort)\(useCtrl ? "/\(cPort)" : "")...")
                onLog("Erya 发起连接 \(targetIP) vPort=\(vPort) cPort=\(cPort) tcpCtrl=\(useCtrl) tcpVid=\(useTcpVid)")

                // 1. Control TCP connects FIRST when enabled
                var cSock: KoveTCPSocket? = nil
                if useCtrl {
                    cSock = try KoveTCPSocket.connect(host: targetIP, port: cPort, timeoutSeconds: 4)
                }

                // 2. Video TCP or legacy UDP
                var vSock: KoveTCPSocket? = nil
                var udpFD: Int32 = -1
                var udpAddr = sockaddr_in()
                if useTcpVid {
                    vSock = try KoveTCPSocket.connect(host: targetIP, port: vPort, timeoutSeconds: 4)
                } else {
                    udpFD = Darwin.socket(AF_INET, SOCK_DGRAM, 0)
                    guard udpFD >= 0 else {
                        cSock?.close()
                        throw KoveProtocolError.system("UDP socket", errno)
                    }
                    udpAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    udpAddr.sin_family = sa_family_t(AF_INET)
                    udpAddr.sin_port = vPort.bigEndian
                    guard inet_pton(AF_INET, targetIP, &udpAddr.sin_addr) == 1 else {
                        _ = Darwin.close(udpFD)
                        cSock?.close()
                        throw KoveProtocolError.protocolFailure("无效 IPv4: \(targetIP)")
                    }
                }

                lock.lock()
                guard running else {
                    lock.unlock()
                    vSock?.close()
                    cSock?.close()
                    if udpFD >= 0 { _ = Darwin.close(udpFD) }
                    return
                }
                controlSocket = cSock
                videoSocket = vSock
                videoUdpFD = udpFD
                videoUdpAddr = udpAddr
                connected = false
                permit = false
                streamPaused = false
                sendHeartEnabled = true
                firstVideoFrameSent = false
                videoIndex = 0
                beganUptime = ProcessInfo.processInfo.systemUptime
                lastReplyUptime = beganUptime
                sentFrames = 0
                sentBytes = 0
                lock.unlock()

                h264Cond.lock()
                h264Queue.removeAll()
                waitingForKeyFrameAfterLag = false
                cachedSps = nil
                cachedPps = nil
                h264Cond.unlock()

                let cond = NSCondition()
                var readerErr: Error?
                var readerDone = false
                var okParams: KoveEryaProtocol.Parameters?

                // 3. Control reader (idle read timeout & unknown fun MUST NOT disconnect video!)
                if let c = cSock {
                    DispatchQueue.global(qos: .utility).async { [weak self] in
                        guard let self else { return }
                        while self.isRunning() {
                            do {
                                let event = try KoveEryaProtocol.readControl { try c.readExact($0, timeoutSeconds: 5) }
                                let fun = event["fun"] as? String ?? ""
                                let typeStr = event["type"].map { "\($0)" } ?? ""
                                onLog("Erya 控制事件 fun=\(fun) type=\(typeStr)")
                                if fun == "mirrorControl" {
                                    if typeStr == "1" {
                                        self.lock.lock(); self.streamPaused = false; self.lock.unlock()
                                        self.h264Cond.lock(); self.waitingForKeyFrameAfterLag = false; self.h264Cond.unlock()
                                        self.onNeedKeyframe?()
                                    } else {
                                        self.lock.lock(); self.streamPaused = true; self.lock.unlock()
                                        if typeStr == "0" {
                                            cond.lock()
                                            if readerErr == nil { readerErr = KoveProtocolError.protocolFailure("Erya 仪表请求停止投屏") }
                                            cond.broadcast()
                                            cond.unlock()
                                            self.closeTransportSockets()
                                            break
                                        }
                                    }
                                } else if fun == "closeHeart" {
                                    self.lock.lock()
                                    self.sendHeartEnabled = (typeStr != "1")
                                    self.lock.unlock()
                                    onLog("Erya 心跳开关更新 isSendHeart=\(typeStr != "1")")
                                }
                                // light / funSwitch / info / carType / resetWifi / unknown -> log only
                            } catch KoveProtocolError.timeout {
                                // Idle control timeout MUST NOT drop video!
                                continue
                            } catch {
                                onLog("Erya 控制通道结束：\(error.localizedDescription)")
                                break
                            }
                        }
                    }
                }

                // 4. Video reader (TCP or UDP)
                let handleReply: (KoveEryaProtocol.Reply) -> Bool = { [weak self] reply in
                    guard let self else { return true }
                    let now = ProcessInfo.processInfo.systemUptime
                    var notifyReady = false
                    var triggerLagKeyframe = false
                    var statsPair: (Int64, Int64)? = nil

                    cond.lock()
                    self.lock.lock()
                    self.lastReplyUptime = now
                    switch reply {
                    case .parameters(let p):
                        okParams = p
                        self.width = p.width
                        self.height = p.height
                        self.targetFPS = p.effectiveFPS
                        self.h264BitrateBps = p.h264BitrateBps
                        self.h264Mode = p.isH264Mode
                        self.preferVbr = p.preferVbr
                    case .event(let json):
                        if json["ack"] != nil {
                            self.permit = true
                            notifyReady = true
                        }
                        if self.h264Mode, let rawTs = json["timestamp"] {
                            let carMs: Double?
                            if let num = rawTs as? NSNumber { carMs = num.doubleValue }
                            else if let str = rawTs as? String { carMs = Double(str) }
                            else { carMs = nil }
                            if let carMs, carMs >= 0 {
                                let phoneMs = max(0, (now - self.beganUptime) * 1000.0)
                                if abs(phoneMs - carMs) > 2000.0 {
                                    onLog(String(format: "Erya 延迟堆积 |phone=%.0f - car=%.0f| > 2000ms，清队列并请求 IDR", phoneMs, carMs))
                                    triggerLagKeyframe = true
                                }
                            }
                        }
                        statsPair = (self.sentFrames, self.sentBytes)
                    }
                    self.lock.unlock()
                    cond.broadcast()
                    let shouldStop = readerErr != nil
                    cond.unlock()

                    if triggerLagKeyframe {
                        self.h264Cond.lock()
                        self.h264Queue.removeAll(keepingCapacity: true)
                        self.waitingForKeyFrameAfterLag = true
                        self.h264Cond.unlock()
                        self.onNeedKeyframe?()
                    }
                    if let s = statsPair { onStats(s.0, s.1) }
                    if notifyReady { self.onReadyForNextFrame?() }
                    return shouldStop
                }

                let readerVideoSocket = vSock
                let readerUdpFD = udpFD
                DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                    guard let self else { return }
                    do {
                        if let v = readerVideoSocket {
                            while self.isRunning() {
                                let reply = try KoveEryaProtocol.read { try v.readExact($0, timeoutSeconds: 15) }
                                if handleReply(reply) { break }
                            }
                        } else if readerUdpFD >= 0 {
                            var buf = [UInt8](repeating: 0, count: 4096)
                            while self.isRunning() {
                                var pfd = pollfd(fd: readerUdpFD, events: Int16(POLLIN), revents: 0)
                                let ready = Darwin.poll(&pfd, 1, 1000)
                                if ready == 0 { continue }
                                if ready < 0 {
                                    if errno == EINTR { continue }
                                    throw KoveProtocolError.system("UDP poll", errno)
                                }
                                let n = Darwin.recv(readerUdpFD, &buf, buf.count, 0)
                                if n > 0 {
                                    if let reply = try? KoveEryaProtocol.parseDatagramReply(Data(buf[0..<n])) {
                                        if handleReply(reply) { break }
                                    }
                                } else if n < 0 && errno != EINTR && errno != EAGAIN {
                                    throw KoveProtocolError.system("UDP recv", errno)
                                }
                            }
                        }
                    } catch {
                        cond.lock()
                        if readerErr == nil { readerErr = error }
                        readerDone = true
                        cond.broadcast()
                        cond.unlock()
                    }
                }

                // 5. MIRROR_START (0x04) handshake: every 500ms up to 16 attempts
                let startPkt = KoveEryaProtocol.start(width: requestWidth, height: requestHeight)
                for _ in 1...16 {
                    try writeVideoRaw(startPkt)
                    cond.lock()
                    let deadline = Date().addingTimeInterval(0.5)
                    while isRunning() && !readerDone && readerErr == nil && okParams == nil {
                        if !cond.wait(until: deadline) { break }
                    }
                    let ready = okParams
                    let err = readerErr
                    cond.unlock()
                    if let err { throw err }
                    if ready != nil { break }
                }

                guard let ready = okParams else {
                    throw KoveProtocolError.timeout("Erya 未返回 13 字节 OK 握手响应")
                }

                lock.lock()
                connected = true
                lastReplyUptime = ProcessInfo.processInfo.systemUptime
                lock.unlock()

                let modeTag = ready.isH264Mode
                    ? "H.264 \(ready.h264BitrateBps / 1000)kbps\(useTcpVid ? " TCP" : " UDP")"
                    : "JPEG \(ready.bitRate)"
                onLog("Erya 握手 OK: \(ready.width)×\(ready.height)@\(ready.effectiveFPS)fps [\(modeTag)]")
                onStatus("已连接凯越尔雅仪表 (\(ready.width)×\(ready.height) \(modeTag))")

                // 6. H.264 sender thread (when H.264 mode)
                if ready.isH264Mode {
                    DispatchQueue.global(qos: .userInteractive).async { [weak self] in
                        self?.runH264SenderLoop(onLog: onLog, onStats: onStats)
                    }
                }

                onConnected(ready, ready.isH264Mode ? "凯越尔雅 H.264" : "凯越尔雅 JPEG \(ready.bitRate)")
                onNeedKeyframe?()

                // 7. 12s watchdog
                cond.lock()
                while isRunning() && !readerDone && readerErr == nil {
                    lock.lock()
                    let idle = ProcessInfo.processInfo.systemUptime - lastReplyUptime
                    lock.unlock()
                    if idle > 12.0 {
                        readerErr = KoveProtocolError.timeout("Erya 等待仪表心跳/ACK 超时 (12s)")
                        break
                    }
                    _ = cond.wait(until: Date().addingTimeInterval(0.5))
                }
                let loopErr = readerErr
                cond.unlock()
                if let loopErr { throw loopErr }
            } catch {
                cancelHeartbeatTimer()
                closeTransportSockets()
                lock.lock()
                let wasConn = connected
                connected = false
                permit = false
                lock.unlock()

                h264Cond.lock()
                h264Queue.removeAll()
                h264Cond.broadcast()
                h264Cond.unlock()

                if isRunning() {
                    if wasConn { onDisconnected(error.localizedDescription) }
                    onStatus("等待尔雅连接：\(error.localizedDescription)")
                    wakeCond.lock()
                    _ = wakeCond.wait(until: Date().addingTimeInterval(2.0))
                    wakeCond.unlock()
                }
            }
        }
    }

    private func runH264SenderLoop(onLog: @escaping (String) -> Void, onStats: @escaping (Int64, Int64) -> Void) {
        while isConnected && isH264Mode {
            h264Cond.lock()
            while h264Queue.isEmpty && isConnected {
                _ = h264Cond.wait(until: Date().addingTimeInterval(0.2))
            }
            guard isConnected else {
                h264Cond.unlock()
                break
            }
            guard !h264Queue.isEmpty else {
                h264Cond.unlock()
                continue
            }
            let item = h264Queue.removeFirst()
            h264Cond.unlock()

            lock.lock()
            let paused = streamPaused
            let elapsed = UInt32(truncatingIfNeeded: UInt64(max(0, ProcessInfo.processInfo.systemUptime - beganUptime) * 1000))
            let idx = videoIndex
            videoIndex &+= 1
            lock.unlock()
            if paused { continue }

            do {
                let pkt = try KoveEryaProtocol.h264Nalu(item.nalu, videoIndex: idx, timestampMs: elapsed)
                try writeVideoRaw(pkt)
                lock.lock()
                sentFrames += 1
                sentBytes += Int64(pkt.count)
                let sf = sentFrames
                let sb = sentBytes
                lock.unlock()
                armHeartbeatOnFirstFrame()
                if sf == 1 || sf % 30 == 0 {
                    onStats(sf, sb)
                }
            } catch {
                onLog("Erya H.264 发送异常：\(error.localizedDescription)")
                closeTransportSockets()
                break
            }
        }
    }
}

/// iPhone 本机 ReplayKit 屏幕镜像回环传输帧（127.0.0.1:15459）。
enum SiqiMirrorWire {
    static let port: UInt16 = 15459
    static let maxPayloadSize = 4 * 1024 * 1024

    struct Packet: Equatable {
        let annexB: Data
        let isKeyframe: Bool
        let orientation: UInt8
    }

    static func encodeFrame(annexB: Data, isKeyframe: Bool, orientation: UInt8) -> Data {
        let payloadLen = UInt32(2 + annexB.count)
        var out = Data(capacity: 6 + annexB.count)
        var beLen = payloadLen.bigEndian
        withUnsafeBytes(of: &beLen) { out.append(contentsOf: $0) }
        out.append(isKeyframe ? 1 : 0)
        out.append(orientation)
        out.append(annexB)
        return out
    }

    static func readFrame(_ read: (Int) throws -> Data) throws -> Packet {
        let lenBytes = try read(4)
        let len = (Int(lenBytes[0]) << 24)
            | (Int(lenBytes[1]) << 16)
            | (Int(lenBytes[2]) << 8)
            | Int(lenBytes[3])
        guard len >= 2, len <= maxPayloadSize else {
            throw KoveProtocolError.protocolFailure("镜像帧长度异常：\(len)")
        }
        let body = try read(len)
        let flags = body[0]
        let orient = body[1]
        let annexB = body.subdata(in: 2..<body.count)
        return Packet(annexB: annexB, isKeyframe: (flags & 1) != 0, orientation: orient)
    }
}

/// 凯越 450RR 亿联仪表（EasyConn / PXC）协议编解码。
enum KoveEasyConnProtocol {
    static let portVideo: UInt16 = 10920
    static let portMedia: UInt16 = 10921
    static let portControl: UInt16 = 10922
    static let portProbe: UInt16 = 10930

    static let cmdChannelControl: UInt32 = 0x10000
    static let cmdChannelData: UInt32 = 0x20000
    static let cmdClientInfo: UInt32 = 0x10010
    static let cmdTimeQuery: UInt32 = 0x10450
    static let cmdQuerySpeed: UInt32 = 0x10690
    static let cmdRunningLog: UInt32 = 0x10780
    static let cmdCheckSN: UInt32 = 0x103E0
    static let cmdCheckSNResult: UInt32 = 0x201C0
    static let cmdDisplayPortrait: UInt32 = 0x20020
    static let cmdDisplayLandscape: UInt32 = 0x20030
    static let cmdDisplaySync: UInt32 = 0x20050
    static let cmdAppState: UInt32 = 0x204C0
    static let cmdMirrorControl: UInt32 = 0x20590
    static let cmdMaskVisible: UInt32 = 0x205A0
    static let cmdHeartbeat: UInt32 = 0x70000000
    static let cmdProbe: UInt32 = 0x70000010
    static let cmdProbeAck: UInt32 = 0x70000011
    static let cmdUnsupported: UInt32 = 0x80000010

    static let auxConfigCapture: UInt16 = 16
    static let auxScreenEvent: UInt16 = 32
    static let auxGetVersion: UInt16 = 48
    static let auxMediaHeartbeat: UInt16 = 64
    static let auxConfigExtend: UInt16 = 96
    static let auxDataStart: UInt16 = 112
    static let auxDataNext: UInt16 = 114
    static let auxUnsupported: UInt16 = 0x7F02

    struct ControlFrame: Equatable {
        let command: UInt32
        let identifier: UInt32
        let payload: Data
    }

    struct AuxFrame: Equatable {
        let command: UInt16
        let token: UInt32
        let payload: Data
    }

    struct CaptureConfiguration: Equatable {
        let width: Int
        let height: Int
        let fps: Int
        let encoder: UInt32
        let extensionFlag: UInt8

        static func parse(_ body: Data) throws -> CaptureConfiguration {
            guard body.count >= 4 else {
                throw KoveProtocolError.protocolFailure("EasyConn 媒体配置缺少完整尺寸")
            }
            let rawW = Int(u16LE(body, 0))
            let rawH = Int(u16LE(body, 2))
            guard (240...1920).contains(rawW), (240...1080).contains(rawH) else {
                throw KoveProtocolError.protocolFailure("EasyConn 媒体尺寸超出安全范围：\(rawW)×\(rawH)")
            }
            let reportedFPS = body.count >= 8 ? u32LE(body, 4) : nil
            let fps = reportedFPS.flatMap { (1...60).contains($0) ? Int($0) : nil }
                ?? ((rawW == 800 && rawH == 386) ? 25 : 30)
            let rawEnc = body.count >= 12 ? u32LE(body, 8) : 2
            let enc = rawEnc == 0 ? 2 : rawEnc
            let ext = body.count >= 30 ? body[body.startIndex + 29] : 0
            let alignedW = rawW & ~1
            let alignedH = (rawH % 2 == 0) ? rawH : rawH + 1
            return CaptureConfiguration(width: alignedW, height: alignedH, fps: fps, encoder: enc, extensionFlag: ext)
        }
    }

    static func control(_ command: UInt32, identifier: UInt32 = 0, payload: Data = Data()) throws -> Data {
        guard payload.count <= 65_536 - 16 else {
            throw KoveProtocolError.protocolFailure("EasyConn 控制帧过长")
        }
        let size = UInt32(16 + payload.count)
        var data = Data(capacity: Int(size))
        for val in [command, size, command ^ size, identifier] {
            appendLE(val, to: &data)
        }
        data.append(payload)
        return data
    }

    static func readControl(_ read: (Int) throws -> Data) throws -> ControlFrame {
        let head = try read(16)
        guard head.count == 16 else {
            throw KoveProtocolError.protocolFailure("EasyConn 控制头截断")
        }
        let cmd = u32LE(head, 0)
        let len = Int(u32LE(head, 4))
        let xor = u32LE(head, 8)
        let ident = u32LE(head, 12)
        guard (16...65_536).contains(len), xor == (cmd ^ UInt32(len)) else {
            throw KoveProtocolError.protocolFailure("EasyConn 控制帧长度或异或校验失败")
        }
        let payload = try read(len - 16)
        return ControlFrame(command: cmd, identifier: ident, payload: payload)
    }

    static func auxiliary(_ command: UInt16, token: UInt32 = 0, payload: Data = Data()) throws -> Data {
        guard payload.count <= 8_192 else {
            throw KoveProtocolError.protocolFailure("EasyConn 媒体控制帧过长")
        }
        var data = Data(capacity: 8 + payload.count)
        appendLE(command, to: &data)
        appendLE(UInt16(payload.count), to: &data)
        appendLE(token, to: &data)
        data.append(payload)
        return data
    }

    static func readAuxiliary(_ read: (Int) throws -> Data) throws -> AuxFrame {
        let head = try read(8)
        guard head.count == 8 else {
            throw KoveProtocolError.protocolFailure("EasyConn 媒体控制头截断")
        }
        let cmd = u16LE(head, 0)
        let len = Int(u16LE(head, 2))
        let tok = u32LE(head, 4)
        guard len <= 8_192 else {
            throw KoveProtocolError.protocolFailure("EasyConn 媒体控制载荷过长")
        }
        let payload = try read(len)
        return AuxFrame(command: cmd, token: tok, payload: payload)
    }

    static func h264Packet(_ accessUnit: Data) throws -> Data {
        guard accessUnit.count > 4, accessUnit.count <= 8 * 1024 * 1024,
              accessUnit.starts(with: [0x00, 0x00, 0x00, 0x01]) else {
            throw KoveProtocolError.protocolFailure("EasyConn H.264 Annex B 帧无效")
        }
        var out = Data(capacity: 4 + accessUnit.count)
        appendLE(UInt32(accessUnit.count), to: &out)
        out.append(accessUnit)
        return out
    }

    static func trimNullJSONObject(_ data: Data) -> [String: Any]? {
        var trimmed = data
        while trimmed.last == 0 { trimmed.removeLast() }
        return try? JSONSerialization.jsonObject(with: trimmed) as? [String: Any]
    }

    static func appendLE<T: FixedWidthInteger>(_ value: T, to data: inout Data) {
        var little = value.littleEndian
        Swift.withUnsafeBytes(of: &little) { data.append(contentsOf: $0) }
    }

    static func u16LE(_ data: Data, _ offset: Int) -> UInt16 {
        let idx = data.startIndex + offset
        return UInt16(data[idx]) | (UInt16(data[idx + 1]) << 8)
    }

    static func u32LE(_ data: Data, _ offset: Int) -> UInt32 {
        UInt32(u16LE(data, offset)) | (UInt32(u16LE(data, offset + 2)) << 16)
    }
}

/// EasyConn / CarbitLink EC-BTP BLE 组网唤醒协议编解码（无 UIKit 依赖，可直接跑 macOS 单测）。
/// 帧格式：`0x24 | CMD | LEN(=payload.count+4) | payload... | XOR | 0x0A`
/// 用于断电重启后免开官方亿联 App 直接通过蓝牙 `0x30 -> 0x50` 唤醒仪表 Wi-Fi 并读取 SSID/密码或 IP。
enum KoveEcBtpProtocol {
    static let headerByte: UInt8 = 0x24
    static let footerByte: UInt8 = 0x0A

    static let advUUID6967 = "6967"
    static let advUUIDB360Short = "B360"
    static let serviceUUIDB360 = "0000B360-D6D8-C7EC-BDF0-EAB1BFC6BCBC"
    static let serviceUUIDB363 = "0000B363-D6D8-C7EC-BDF0-EAB1BFC6BCBC"
    static let serviceUUIDB364Scrambled = "0000B364-D6D8-C7EC-BDF0-EAB1BFC6BCBC"

    static let cmdClockEpoch: UInt8 = 0x01
    static let cmdClientInfo: UInt8 = 0x30
    static let cmdRequestBuildNet: UInt8 = 0x50
    static let cmdNotifyApInfo: UInt8 = 0x52
    static let cmdNotifyCarNetInfo: UInt8 = 0x53
    static let cmdClockString: UInt8 = 0x55
    static let cmdSupportFunction: UInt8 = 0x58

    static let statusAuthPending = -1
    static let statusAlreadyBuilt = 0
    static let statusPhoneJoinsDash = 1
    static let statusUsePhoneAp = 2
    static let modeWifiDirect = 8

    struct Frame: Equatable {
        let command: UInt8
        let payload: Data

        var payloadUTF8: String {
            var trimmed = payload
            while trimmed.last == 0 { trimmed.removeLast() }
            return String(data: trimmed, encoding: .utf8) ?? ""
        }
    }

    struct BuildNetReply: Equatable {
        let status: Int
        let dashSsid: String
        let dashPassword: String
        let dashMac: String
        let dashAuth: String
        let dashName: String
        let dashMode: Int
        let phoneApFrequency: Int

        var isWifiDirect: Bool {
            dashMode == KoveEcBtpProtocol.modeWifiDirect
                || dashSsid.hasPrefix("DIRECT-")
                || dashSsid.hasPrefix("direct-")
        }
    }

    static func encodeFrame(command: UInt8, payload: Data = Data()) -> Data {
        precondition(payload.count + 4 <= 255, "EC-BTP payload too large")
        let len = UInt8(payload.count + 4)
        var out = Data(capacity: payload.count + 5)
        out.append(headerByte)
        out.append(command)
        out.append(len)
        out.append(payload)
        var xor: UInt8 = headerByte ^ command ^ len
        for b in payload { xor ^= b }
        out.append(xor)
        out.append(footerByte)
        return out
    }

    static func clientInfoFrame(phoneID: String = "MoTou") -> Data {
        let clean = phoneID.trimmingCharacters(in: .whitespacesAndNewlines)
        let obj: [String: Any] = ["phoneType": 0, "phoneID": clean.isEmpty ? "MoTou" : clean]
        let json = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data("{\"phoneType\":0,\"phoneID\":\"MoTou\"}".utf8)
        return encodeFrame(command: cmdClientInfo, payload: json)
    }

    static func requestBuildNetFrame() -> Data {
        encodeFrame(command: cmdRequestBuildNet)
    }

    static func notifyApInfoFrame(ssid: String, password: String, ip: String = "", mac: String = "") -> Data {
        var obj: [String: Any] = [
            "ssid": ssid,
            "pwd": password,
            "auth": password.isEmpty ? "NONE" : "WPA2",
            "mac": mac
        ]
        if !ip.isEmpty { obj["ip"] = ip }
        let json = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data()
        return encodeFrame(command: cmdNotifyApInfo, payload: json)
    }

    static func clockEpochReply(epochMs: Int64, tzOffsetMs: Int64) -> Data {
        var local = (epochMs &+ tzOffsetMs).littleEndian
        let payload = Swift.withUnsafeBytes(of: &local) { Data($0) }
        return encodeFrame(command: cmdClockEpoch, payload: payload)
    }

    static func clockStringReply(date: Date = Date(), timeZone: TimeZone = .current) -> Data {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = timeZone
        df.dateFormat = "dd.MM.yyyy HH:mm:ss:SSS"
        return encodeFrame(command: cmdClockString, payload: Data(df.string(from: date).utf8))
    }

    static func parseBuildNetReply(_ payload: Data) -> BuildNetReply? {
        let text = Frame(command: cmdRequestBuildNet, payload: payload).payloadUTF8
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard let data = text.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }
        let status = (obj["status"] as? NSNumber)?.intValue ?? statusAuthPending
        let freq = (obj["phoneApFrequency"] as? NSNumber)?.intValue ?? 0
        let info = obj["carNetDeviceInfo"] as? [String: Any]
        let ssid = (info?["ssid"] as? String) ?? (obj["ssid"] as? String) ?? ""
        let pwd = (info?["pwd"] as? String) ?? (obj["pwd"] as? String) ?? ""
        let mac = (info?["mac"] as? String) ?? (obj["mac"] as? String) ?? ""
        let auth = (info?["auth"] as? String) ?? (obj["auth"] as? String) ?? ""
        let name = (info?["name"] as? String) ?? (obj["name"] as? String) ?? ""
        let mode = (info?["mode"] as? NSNumber)?.intValue ?? (obj["mode"] as? NSNumber)?.intValue ?? 0
        return BuildNetReply(
            status: status,
            dashSsid: ssid,
            dashPassword: pwd,
            dashMac: mac,
            dashAuth: auth,
            dashName: name,
            dashMode: mode,
            phoneApFrequency: freq
        )
    }

    static func parseDashIPFrom0x53(_ payload: Data) -> String? {
        let text = Frame(command: cmdNotifyCarNetInfo, payload: payload).payloadUTF8
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard let data = text.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }
        if let direct = (obj["ip"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
           isValidIPv4(direct), !direct.hasPrefix("127.") {
            return direct
        }
        if let list = obj["data"] as? [[String: Any]] {
            var fallback: String?
            for item in list {
                let ip = (item["ip"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                let name = (item["name"] as? String)?.lowercased() ?? ""
                guard isValidIPv4(ip), !ip.hasPrefix("127.") else { continue }
                if name.contains("wlan") || name.contains("p2p") || name.contains("ap") {
                    return ip
                }
                if fallback == nil { fallback = ip }
            }
            return fallback
        }
        return nil
    }

    static func isValidIPv4(_ ip: String) -> Bool {
        let parts = ip.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        for p in parts {
            guard !p.isEmpty, p.count <= 3, let v = Int(p), (0...255).contains(v) else { return false }
        }
        return true
    }

    struct FrameAssembler {
        private var buffer = Data()

        mutating func reset() { buffer.removeAll(keepingCapacity: false) }

        mutating func append(_ chunk: Data) -> [Frame] {
            guard !chunk.isEmpty else { return [] }
            buffer.append(chunk)
            let bytes = [UInt8](buffer)
            var frames: [Frame] = []
            var pos = 0

            while pos < bytes.count {
                if bytes[pos] != KoveEcBtpProtocol.headerByte {
                    pos += 1
                    continue
                }
                if bytes.count - pos < 5 { break }
                let cmd = bytes[pos + 1]
                let lenField = Int(bytes[pos + 2])
                if lenField < 4 {
                    pos += 1
                    continue
                }
                let totalLen = lenField + 1
                if bytes.count - pos < totalLen { break }
                if bytes[pos + totalLen - 1] != KoveEcBtpProtocol.footerByte {
                    pos += 1
                    continue
                }
                let payloadLen = lenField - 4
                var xor: UInt8 = 0
                for i in pos..<(pos + 3 + payloadLen) { xor ^= bytes[i] }
                if xor != bytes[pos + 3 + payloadLen] {
                    pos += 1
                    continue
                }
                let payload = payloadLen > 0 ? Data(bytes[(pos + 3)..<(pos + 3 + payloadLen)]) : Data()
                frames.append(Frame(command: cmd, payload: payload))
                pos += totalLen
            }

            if pos < bytes.count {
                let remaining = bytes.count - pos
                buffer = remaining <= 1024 ? Data(bytes[pos...]) : Data()
            } else {
                buffer.removeAll(keepingCapacity: true)
            }
            return frames
        }
    }
}
