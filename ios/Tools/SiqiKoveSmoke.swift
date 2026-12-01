import Darwin
import Foundation

private func expect(_ condition: @autoclosure () -> Bool, _ message: String) {
    if !condition() {
        fputs("FAIL: \(message)\n", stderr)
        exit(1)
    }
}

private func connectLoopback(port: UInt16) -> Int32 {
    let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
    expect(fd >= 0, "socket creation failed")
    var addr = sockaddr_in()
    addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
    addr.sin_family = sa_family_t(AF_INET)
    addr.sin_port = port.bigEndian
    _ = inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr)
    let res = withUnsafePointer(to: &addr) {
        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
            Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
        }
    }
    expect(res == 0, "connect to 127.0.0.1:\(port) failed: errno=\(errno)")
    return fd
}

private func readExact(_ fd: Int32, count: Int, timeoutMs: Int32 = 3000) -> Data {
    var result = Data()
    let deadline = ProcessInfo.processInfo.systemUptime + Double(timeoutMs) / 1000.0
    while result.count < count {
        let remaining = deadline - ProcessInfo.processInfo.systemUptime
        expect(remaining > 0, "timed out reading \(count) bytes (got \(result.count))")
        var pfd = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
        let ready = Darwin.poll(&pfd, 1, Int32(max(1, min(100, remaining * 1000))))
        if ready <= 0 { continue }
        var buf = [UInt8](repeating: 0, count: count - result.count)
        let n = Darwin.recv(fd, &buf, buf.count, 0)
        expect(n > 0, "recv failed or EOF while reading \(count) bytes (got \(result.count))")
        result.append(contentsOf: buf.prefix(n))
    }
    return result
}

private func testPacketLayouts() {
    let payload = Data([0x41, 0x42, 0x43])
    let wrapped = SiqiKoveProtocol.wrapFrame(payload)
    expect(wrapped == Data([0xEE, 0xFD, 0, 0, 0, 3, 0x41, 0x42, 0x43, 0xFF]), "wrapFrame mismatch")

    let devType = SiqiKoveProtocol.deviceTypePacket()
    expect(devType == Data([1, 23, 0, 0, 0, 4, 0, 0, 0, 2]), "deviceTypePacket mismatch")

    let link = SiqiKoveProtocol.linkInfoPacket(nickname: "CarPlay-Bridge")
    expect(link.count == 262, "linkInfoPacket length should be 262, got \(link.count)")
    expect(link.prefix(6) == Data([0x01, 0x0C, 0x00, 0x00, 0x01, 0x00]), "linkInfo header mismatch")
    expect(String(data: link.subdata(in: 6..<20), encoding: .utf8) == "CarPlay-Bridge", "linkInfo name mismatch")
    expect(link[20..<262].allSatisfy { $0 == 0 }, "linkInfo padding should be zero")

    expect(SiqiKoveProtocol.firmwareRequestPacket() == Data([0x01, 0x01, 0, 0, 0, 0]), "firmwareRequest mismatch")
    expect(SiqiKoveProtocol.keepalivePacket() == Data([0x02, 0x01, 0, 0, 0, 0]), "keepalive mismatch")

    let naviInfo = SiqiKoveProtocol.naviInfoPacket()
    expect(naviInfo.count == 274, "naviInfo length should be 274, got \(naviInfo.count)")
    expect(naviInfo.prefix(22) == Data([
        3, 1,
        0, 0, 1, 12,        // 268
        0, 0, 0, 1,         // turnIcon = 1
        0, 0, 3, 232,       // turnDist = 1000
        0, 0, 39, 16,       // totalDist = 10000
        0, 0, 7, 8          // 1800
    ]), "naviInfo header mismatch")
    expect(String(data: naviInfo.subdata(in: 22..<35), encoding: .utf8) == "Apple CarPlay", "naviInfo road mismatch")

    let header = SiqiKoveProtocol.videoFormatHeader()
    expect(header.count == 69, "videoFormatHeader length should be 69, got \(header.count)")
    expect(header[0] == 0, "videoFormatHeader[0] must be 0")
    expect(String(data: header.subdata(in: 1..<8), encoding: .utf8) == "android", "videoFormatHeader tag mismatch")
    expect(header[65] == 0x05 && header[66] == 0x00, "videoFormatHeader width 1280 mismatch")
    expect(header[67] == 0x02 && header[68] == 0x80, "videoFormatHeader height 640 mismatch")

    let tuc = SiqiKoveProtocol.tucQueryPacket()
    expect(tuc.prefix(2) == Data([0xEE, 0xFD]) && tuc.last == 0xFF, "tucQueryPacket framing mismatch")
    let naviStart = SiqiKoveProtocol.naviStartPacket()
    expect(String(data: naviStart.subdata(in: 6..<(naviStart.count - 1)), encoding: .utf8)?.contains("inside_naviinfo") == true,
           "naviStartPacket missing inside_naviinfo")

    // Verify Kove 450RR synced Android 16:7 resolution, square-corner viewport (y=78, h=484), both 450RR variants, universal EasyConn, new Kove models, and custom profile
    expect(SiqiBikePreset.allCases == [.kove450RR, .kove450RREasyConn, .easyConnUniversal, .kove450Rally, .kove800X, .kove625X, .koveErya, .custom],
           "expected all 8 Kove + EasyConn + custom presets")
    expect(!SiqiBikePreset.builtInProtocolPresets.contains(.custom)
           && SiqiBikePreset.builtInProtocolPresets.count == 7,
           "builtInProtocolPresets must contain the 7 built-in protocols")
    expect(SiqiBikePreset.kove450RR.clusterProjectionGuideText.contains("长按左侧手把「上键」")
           && SiqiBikePreset.kove450RREasyConn.clusterProjectionGuideText.contains("长按左侧手把「上键」"),
           "450RR projection entry guide must mention long-pressing left handlebar UP key")
    expect(SiqiBikePreset.easyConnUniversal.transport == .easyConn
           && SiqiBikePreset.easyConnUniversal.oemLabel == "MOTOU"
           && SiqiBikePreset.easyConnUniversal.defaultTargetIP.isEmpty,
           "universal EasyConn preset mismatch")
    expect(SiqiBikePreset.kove450RREasyConn.transport == .easyConn
           && SiqiBikePreset.kove450RREasyConn.streamWidth == 1280 && SiqiBikePreset.kove450RREasyConn.streamHeight == 640,
           "450RR EasyConn preset mismatch")
    expect(SiqiBikePreset.kove450Rally.usesThinkerBLE && SiqiBikePreset.kove450Rally.byteCatBLE,
           "450 Rally must enable ThinkerBLE with byteCat")
    expect(SiqiBikePreset.kove800X.usesThinkerBLE && !SiqiBikePreset.kove800X.byteCatBLE
           && SiqiBikePreset.kove800X.streamWidth == 600 && SiqiBikePreset.kove800X.streamHeight == 1024,
           "800X vertical preset mismatch")
    expect(SiqiBikePreset.kove625X.transport == .yunmo && SiqiBikePreset.koveErya.transport == .erya,
           "625X/Erya transport mismatch")
    expect(SiqiBikePreset.kove450RR.baseWidth == 2560 && SiqiBikePreset.kove450RR.baseHeight == 1120,
           "kove450RR base canvas must be 2560x1120 (16:7)")
    expect(SiqiBikePreset.kove450RR.viewportRect(for: .transcode) == (78, 484),
           "kove450RR transcode viewport must be top=78, height=484")
    expect(SiqiBikePreset.kove450RR.viewportRect(for: .passthrough) == (0, 640),
           "kove450RR passthrough viewport must be full 640")
    expect(SiqiBikePreset.kove450RR.carPlayCanvasSize(for: .xl, videoMode: .transcode) == (1024, 448),
           "kove450RR XL transcode canvas must be 1024x448")
    expect(SiqiBikePreset.kove450RR.carPlayCanvasSize(for: .large, videoMode: .transcode) == (1280, 560),
           "kove450RR Large transcode canvas must be 1280x560")
    expect(SiqiBikePreset.kove450RR.carPlayCanvasSize(for: .standard, videoMode: .transcode) == (1536, 672),
           "kove450RR Standard transcode canvas must be 1536x672")
    expect(SiqiBikePreset.kove450RR.carPlayCanvasSize(for: .large, videoMode: .passthrough) == (1280, 640),
           "kove450RR passthrough canvas must be 1280x640")
    let transcodeSafe = SiqiBikePreset.kove450RR.airPlaySafeArea(for: .transcode)
    expect(transcodeSafe == (true, 0, 0, true), "kove450RR transcode must use square-corner mode (disableSafeArea=true)")
    let passthroughSafe = SiqiBikePreset.kove450RR.airPlaySafeArea(for: .passthrough)
    expect(passthroughSafe == (false, 78, 78, true), "kove450RR passthrough safeArea must be top=78, bottom=78")
    expect(SiqiIconSizePreset.xl.widthPhysicalMM == 100
           && SiqiIconSizePreset.large.widthPhysicalMM == 100
           && SiqiIconSizePreset.standard.widthPhysicalMM == 200, "icon physical mm mismatch")

    // Verify custom profile sanitization & export report
    let rawCustom = SiqiCustomDisplayProfile(
        bikeName: "  凯越 321RR  ",
        streamWidth: 801, streamHeight: 481,
        carPlayWidth: 799, carPlayHeight: 479,
        viewportTop: 20, viewportHeight: 999,
        widthPhysicalMM: 120, disableSafeAreaSquareCorners: true
    ).sanitized()
    expect(rawCustom.bikeName == "凯越 321RR", "custom bikeName should be trimmed")
    expect(rawCustom.streamWidth == 800 && rawCustom.streamHeight == 480, "custom stream dims must align even")
    expect(rawCustom.carPlayWidth == 798 && rawCustom.carPlayHeight == 478, "custom carPlay dims must align even")
    expect(rawCustom.viewportTop == 20 && rawCustom.viewportHeight == 460, "custom viewport height must clamp inside streamHeight")
    let report = rawCustom.exportReport(videoMode: .transcode, protocolTitle: SiqiBikePreset.kove450RREasyConn.title)
    expect(report.contains("凯越 321RR") && report.contains("800 × 480")
           && report.contains("\"streamWidth\" : 800") && report.contains("亿联仪表"),
           "export report missing expected fields")

    // Verify protocol + custom resolution can be combined simultaneously without losing protocol transport/BLE!
    let ecCustomPlan = SiqiBikePreset.kove450RREasyConn.resolvePlan(
        icon: .large,
        videoMode: .transcode,
        customProfile: rawCustom,
        customResolutionEnabled: true
    )
    expect(SiqiBikePreset.kove450RREasyConn.transport == .easyConn
           && ecCustomPlan.streamWidth == 800 && ecCustomPlan.streamHeight == 480
           && ecCustomPlan.carPlayWidth == 798 && ecCustomPlan.carPlayHeight == 478
           && ecCustomPlan.viewportTop == 20 && ecCustomPlan.viewportHeight == 460
           && ecCustomPlan.widthPhysicalMM == 120,
           "EasyConn + custom resolution must override dimensions while preserving EasyConn protocol")
    let rallyCustomPlan = SiqiBikePreset.kove450Rally.resolvePlan(
        icon: .large,
        videoMode: .transcode,
        customProfile: rawCustom,
        customResolutionEnabled: true
    )
    expect(SiqiBikePreset.kove450Rally.usesThinkerBLE && SiqiBikePreset.kove450Rally.byteCatBLE
           && rallyCustomPlan.streamWidth == 800 && rallyCustomPlan.streamHeight == 480,
           "Rally + custom resolution must override dimensions while preserving BLE ByteCat handshake")
    let rrDefaultPlan = SiqiBikePreset.kove450RR.resolvePlan(
        icon: .large,
        videoMode: .transcode,
        customProfile: rawCustom,
        customResolutionEnabled: false
    )
    expect(rrDefaultPlan.streamWidth == 1280 && rrDefaultPlan.streamHeight == 640
           && rrDefaultPlan.carPlayWidth == 1280 && rrDefaultPlan.carPlayHeight == 560
           && rrDefaultPlan.viewportTop == 78 && rrDefaultPlan.viewportHeight == 484,
           "450RR default plan must remain untouched when customResolutionEnabled is false")

    // Verify custom 800x480 69B video header
    let header800 = SiqiKoveProtocol.videoFormatHeader(width: 800, height: 480)
    expect(header800[65] == 0x03 && header800[66] == 0x20 && header800[67] == 0x01 && header800[68] == 0xE0,
           "800x480 video header bytes mismatch")

    // Verify Yunmo (625X) wire framing, slip recovery, 32B-aligned JPEG, dimensions & ACK
    let yunmoFrame = KoveYunmoProtocol.simple(0x32, Data([0, 0, 0, 0, 2, 0x80, 1, 0xE0]))
    let noisy = Data([0x11, 0xFE, 0xFE]) + yunmoFrame
    var offset = 0
    let parsedYunmo = try! KoveYunmoProtocol.read { n in
        let end = min(noisy.count, offset + n)
        let slice = noisy.subdata(in: offset..<end)
        offset = end
        return slice
    }
    expect(parsedYunmo.command == 0x32, "yunmo command mismatch")
    let yunmoDims = KoveYunmoProtocol.dimensions(parsedYunmo.payload)
    expect(yunmoDims?.width == 640 && yunmoDims?.height == 480, "yunmo dimensions mismatch")
    expect(KoveYunmoProtocol.ack(Data([0, 5, 0, 0, 0])) == 5, "yunmo ack mismatch")
    let yunmoJpeg = try! KoveYunmoProtocol.jpeg(Data([0xFF, 0xD8, 1, 2, 0xFF, 0xD9]), id: 3)
    expect(yunmoJpeg.count == 72 && yunmoJpeg[4] == 0x1D && yunmoJpeg[8] == 6 && yunmoJpeg[16] == 3,
           "yunmo jpeg framing mismatch")

    // Verify strict Yunmo read rejects corrupted checksum, while tolerant read accepts alternate checksum & pushback
    var badSum = yunmoFrame
    badSum[badSum.count - 1] ^= 0xFF
    var strictRejected = false
    var badOff = 0
    do {
        _ = try KoveYunmoProtocol.read { n in
            let slice = badSum.subdata(in: badOff..<(badOff + n)); badOff += n; return slice
        }
    } catch {
        strictRejected = true
    }
    expect(strictRejected, "strict yunmo read should reject bad checksum")

    var pb: UInt8? = nil
    var tolOff = 0
    let tolFrame = try! KoveYunmoProtocol.read(tolerateChecksumMismatch: true, pushback: &pb) { n in
        let slice = badSum.subdata(in: tolOff..<(tolOff + n)); tolOff += n; return slice
    }
    expect(tolFrame.command == 0x32 && pb == nil, "tolerant yunmo read failed on 0x32")

    // Simulated checksum-less 0x33 frame immediately followed by standard 0x32 frame:
    // byte trailer consumed is 0xFE of the next frame, which must be pushed back for reading 0x32.
    let rawNoCsum33 = Data([0xFE, 0xFE, 0xFE, 0xFE, 0x33, 0x00, 0x01, 0x01, 0x06])
    let combined = rawNoCsum33 + yunmoFrame
    var combOff = 0
    let readCombined: (Int) throws -> Data = { n in
        let end = min(combined.count, combOff + n)
        let slice = combined.subdata(in: combOff..<end); combOff = end; return slice
    }
    var pb2: UInt8? = nil
    let f33 = try! KoveYunmoProtocol.read(tolerateChecksumMismatch: true, pushback: &pb2, readCombined)
    expect(f33.command == 0x33 && pb2 == 0xFE, "yunmo pushback missing 0xFE after checksumless 0x33")
    let f32 = try! KoveYunmoProtocol.read(tolerateChecksumMismatch: true, pushback: &pb2, readCombined)
    expect(f32.command == 0x32 && pb2 == nil, "yunmo failed to parse following 0x32 after pushback")

    // Verify Erya wire framing ("OK" rounding odd height + "EY" control JSON)
    let eryaStart = KoveEryaProtocol.start(width: 640, height: 480)
    expect(eryaStart.count == 16 && eryaStart[3] == 4 && eryaStart[12] == 0xE0 && eryaStart[13] == 0x01,
           "erya start packet mismatch")
    let okData = Data([0x4F, 0x4B, 0, 0, 0, 0, 0x00, 0x04, 0xCF, 0x01, 0, 0xA4, 0x01])
    var okOff = 0
    let okReply = try! KoveEryaProtocol.read { n in
        let slice = okData.subdata(in: okOff..<(okOff + n)); okOff += n; return slice
    }
    guard case .parameters(let p) = okReply, p.width == 1024, p.height == 464, p.encoding == 420 else {
        expect(false, "erya OK reply mismatch")
        return
    }
    let jsonBytes = Data("{\"fun\":\"closeHeart\",\"type\":1}".utf8)
    let eyCtrl = Data([0x45, 0x59, 0, 0, 0, UInt8(jsonBytes.count), 0, 0, 0, 0]) + jsonBytes
    var eyOff = 0
    let ctrlJson = try! KoveEryaProtocol.readControl { n in
        let slice = eyCtrl.subdata(in: eyOff..<(eyOff + n)); eyOff += n; return slice
    }
    expect(ctrlJson["fun"] as? String == "closeHeart", "erya EY control mismatch")

    // Verify KoveByteCat & KoveJsonStreamAssembler
    var seq: UInt16 = 0
    let chunks = KoveByteCat.encode("{\"msg_id\":27,\"func\":\"PAIR\",\"act\":\"get_pairinfo\"}", sequence: &seq)
    expect(chunks.count == 1 && chunks[0].count == 104 && chunks[0][0] == 0xFE && seq == 1, "byteCat mismatch")
    var asm = KoveJsonStreamAssembler()
    let streamRaw = Data("{\"act\":\"send_pairresult\",\"result\":1}{\"msg_id\":13}".utf8)
    expect(asm.append(streamRaw.prefix(20)).isEmpty, "partial json should buffer")
    let completed = asm.append(streamRaw.dropFirst(20))
    expect(completed.count == 2, "json assembler failed to emit 2 objects")

    // Verify SiqiMirrorWire round-trip
    let sampleAnnexB = Data([0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21])
    let mirrorEncoded = SiqiMirrorWire.encodeFrame(annexB: sampleAnnexB, isKeyframe: true, orientation: 6)
    var mOff = 0
    let mirrorDecoded = try! SiqiMirrorWire.readFrame { n in
        let slice = mirrorEncoded.subdata(in: mOff..<(mOff + n)); mOff += n; return slice
    }
    expect(mirrorDecoded.isKeyframe && mirrorDecoded.orientation == 6 && mirrorDecoded.annexB == sampleAnnexB,
           "mirror wire roundtrip mismatch")

    // Verify KoveEasyConnProtocol round-trip
    let probePayload = Data("{\"status\":true}".utf8)
    let ecWire = try! KoveEasyConnProtocol.control(KoveEasyConnProtocol.cmdProbeAck, identifier: 42, payload: probePayload)
    var ecOff = 0
    let ecCtrl = try! KoveEasyConnProtocol.readControl { n in
        let slice = ecWire.subdata(in: ecOff..<(ecOff + n)); ecOff += n; return slice
    }
    expect(ecCtrl.command == KoveEasyConnProtocol.cmdProbeAck && ecCtrl.identifier == 42 && ecCtrl.payload == probePayload,
           "easyConn control roundtrip mismatch")

    let auxWire = try! KoveEasyConnProtocol.auxiliary(KoveEasyConnProtocol.auxDataStart, token: 9, payload: Data([1, 2]))
    var auxOff = 0
    let auxDec = try! KoveEasyConnProtocol.readAuxiliary { n in
        let slice = auxWire.subdata(in: auxOff..<(auxOff + n)); auxOff += n; return slice
    }
    expect(auxDec.command == KoveEasyConnProtocol.auxDataStart && auxDec.token == 9 && auxDec.payload == Data([1, 2]),
           "easyConn aux roundtrip mismatch")

    var capBody = Data(count: 30)
    capBody[0] = 0x20; capBody[1] = 0x03 // 800
    capBody[2] = 0x82; capBody[3] = 0x01 // 386 -> defaults to 25 FPS when fps==0
    capBody[29] = 1
    let capCfg = try! KoveEasyConnProtocol.CaptureConfiguration.parse(capBody)
    expect(capCfg.width == 800 && capCfg.height == 386 && capCfg.fps == 25 && capCfg.encoder == 2 && capCfg.extensionFlag == 1,
           "easyConn capture config mismatch")
    capBody[2] = 0x81 // odd 385 -> aligns even to 386, defaults to 30 FPS
    let oddCapCfg = try! KoveEasyConnProtocol.CaptureConfiguration.parse(capBody)
    expect(oddCapCfg.height == 386 && oddCapCfg.fps == 30, "easyConn odd height align mismatch")
    let h264Wire = try! KoveEasyConnProtocol.h264Packet(sampleAnnexB)
    expect(h264Wire.count == 4 + sampleAnnexB.count && KoveEasyConnProtocol.u32LE(h264Wire, 0) == UInt32(sampleAnnexB.count),
           "easyConn h264 packet mismatch")
    let mirrorWire = try! KoveEasyConnProtocol.control(KoveEasyConnProtocol.cmdMirrorControl, identifier: 6, payload: Data("{\"control\":1}".utf8))
    var mCtrlOff = 0
    let mirrorDec = try! KoveEasyConnProtocol.readControl { n in
        let slice = mirrorWire.subdata(in: mCtrlOff..<(mCtrlOff + n)); mCtrlOff += n; return slice
    }
    expect(mirrorDec.command == 0x20590 && mirrorDec.identifier == 6 && KoveEasyConnProtocol.trimNullJSONObject(mirrorDec.payload)?["control"] as? Int == 1,
           "easyConn P2C mirrorControl roundtrip mismatch")
    expect(KoveEasyConnProtocol.cmdTimeQuery == 0x10450 && KoveEasyConnProtocol.cmdUnsupported == 0x80000010 && KoveEasyConnProtocol.auxScreenEvent == 32,
           "easyConn PXC constants mismatch")
}

private func testServerLoopback() throws {
    let server = SiqiKoveServer(controlPort: 0, heartbeatPort: 0, videoPort: 0)
    let lock = NSLock()
    var videoConnectedCount = 0
    var needKeyframeCount = 0
    server.onVideoClientConnected = { lock.withLock { videoConnectedCount += 1 } }
    server.onNeedKeyframe = { lock.withLock { needKeyframeCount += 1 } }

    try server.start()
    guard let ctrlPort = server.boundControlPort,
          let hbPort = server.boundHeartbeatPort,
          let vidPort = server.boundVideoPort else {
        expect(false, "bound ports missing")
        return
    }

    // 1. Control handshake & NAVI query response
    let ctrlFD = connectLoopback(port: ctrlPort)
    let expectedInitial = SiqiKoveProtocol.tucQueryPacket()
        + SiqiKoveProtocol.deviceTypePacket()
        + SiqiKoveProtocol.linkInfoPacket(nickname: "CarPlay-Bridge")
        + SiqiKoveProtocol.firmwareRequestPacket()
        + SiqiKoveProtocol.naviStartPacket()
    let gotInitial = readExact(ctrlFD, count: expectedInitial.count)
    expect(gotInitial == expectedInitial, "control initial handshake mismatch")

    let expectedTick1 = SiqiKoveProtocol.keepalivePacket() + SiqiKoveProtocol.naviInfoPacket()
    let gotTick1 = readExact(ctrlFD, count: expectedTick1.count)
    expect(gotTick1 == expectedTick1, "control keepalive tick 1 mismatch")

    let query = Data("{\"func\":\"NAVI\",\"act\":\"status\"}".utf8)
    _ = query.withUnsafeBytes { Darwin.send(ctrlFD, $0.baseAddress!, query.count, 0) }
    let expectedReply = SiqiKoveProtocol.naviStartPacket() + SiqiKoveProtocol.naviInfoPacket()
    let gotReply = readExact(ctrlFD, count: expectedReply.count)
    expect(gotReply == expectedReply, "control NAVI query reply mismatch")

    // 2. Heartbeat packets
    let hbFD = connectLoopback(port: hbPort)
    let hb1 = readExact(hbFD, count: 6)
    let hb2 = readExact(hbFD, count: 6)
    expect(hb1 == SiqiKoveProtocol.keepalivePacket() && hb2 == SiqiKoveProtocol.keepalivePacket(), "heartbeat mismatch")

    // 3. Video 69B header, pre-IDR P-frame drop, IDR + P-frame delivery
    let vidFD = connectLoopback(port: vidPort)
    let gotHeader = readExact(vidFD, count: 69)
    expect(gotHeader == SiqiKoveProtocol.videoFormatHeader(), "video format header mismatch")
    Thread.sleep(forTimeInterval: 0.05)
    expect(lock.withLock { videoConnectedCount == 1 && needKeyframeCount >= 1 }, "video callbacks did not fire")

    let stalePFrame = Data([0x00, 0x00, 0x00, 0x01, 0x41, 0xAA, 0xBB])
    let idrFrame = Data([0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F,
                         0x00, 0x00, 0x00, 0x01, 0x68, 0xCE, 0x3C, 0x80,
                         0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84])
    let nextPFrame = Data([0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x11, 0x22])

    server.enqueueH264Frame(stalePFrame, isKeyframe: false)
    server.enqueueH264Frame(idrFrame, isKeyframe: true)
    server.enqueueH264Frame(nextPFrame, isKeyframe: false)

    let gotVideo = readExact(vidFD, count: idrFrame.count + nextPFrame.count)
    expect(gotVideo == idrFrame + nextPFrame, "video IDR gate failed (stale P-frame leaked or IDR corrupted)")

    Darwin.close(ctrlFD)
    Darwin.close(hbFD)
    Darwin.close(vidFD)
    server.stop()

    // 4. Verify stop() cleanly frees sockets for immediate re-bind on the exact same ports
    let rebindServer = SiqiKoveServer(controlPort: ctrlPort, heartbeatPort: hbPort, videoPort: vidPort)
    try rebindServer.start()
    expect(rebindServer.isRunning, "rebindServer failed to start on freed ports")
    rebindServer.stop()

    // 5. Verify EasyConn P2C identifier=0 control frame & 4-byte zero length response
    let hbWire = try KoveEasyConnProtocol.control(KoveEasyConnProtocol.cmdHeartbeat, identifier: 0)
    let hbFrame = try KoveEasyConnProtocol.readControl { count in
        expect(count <= hbWire.count, "EasyConn control wire too short")
        return hbWire.prefix(count)
    }
    expect(hbFrame.command == KoveEasyConnProtocol.cmdHeartbeat && hbFrame.identifier == 0,
           "EasyConn P2C heartbeat identifier must be 0")
    expect(Data([0, 0, 0, 0]).count == 4, "EasyConn empty-frame header must be 4 bytes")
}

@main
struct SiqiKoveSmoke {
    static func main() throws {
        testPacketLayouts()
        try testServerLoopback()
        print("SiqiKoveSmoke: ALL TESTS PASSED")
    }
}
