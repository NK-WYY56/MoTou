import CoreBluetooth
import Foundation
import NetworkExtension

/// 亿联 / CarbitLink 仪表 BLE（EC-BTP）唤醒与自动连 Wi-Fi 客户端：
/// 解决「亿联仪表断电重启后必须先打开官方亿联 App 才能连上 Wi-Fi」的痛点。
/// 1. 扫描 0x6967 / 0xB360 / b360-d6d8... 并连接 GATT（兼容 b360 与 b363，检测 b364 加密提示）。
/// 2. 发送 `0x30 CLIENT_INFO` + `0x50 REQUEST_BUILD_NET` 唤醒仪表 Wi-Fi 热点。
/// 3. 收到仪表下发的 SSID / 密码后，自动保存到 Wi-Fi 预设并调用 `NEHotspotConfigurationManager` 尝试一键接入；
///    若当前签名证书未含 HotspotConfiguration 权限，则平滑回退为自动复制密码并引导系统 Wi-Fi 接入（仪表热点已被摩投唤醒，无需再开亿联 App）。
/// 4. 投屏期间保持 BLE 在线并响应 `0x01`/`0x55` 时间同步，防止仪表自动关闭 Wi-Fi。
final class KoveEasyConnBLE: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    private static let advUUIDs = [
        CBUUID(string: KoveEcBtpProtocol.advUUID6967),
        CBUUID(string: KoveEcBtpProtocol.advUUIDB360Short),
        CBUUID(string: KoveEcBtpProtocol.serviceUUIDB360)
    ]
    private static let serviceUUIDB360 = CBUUID(string: KoveEcBtpProtocol.serviceUUIDB360)
    private static let serviceUUIDB363 = CBUUID(string: KoveEcBtpProtocol.serviceUUIDB363)
    private static let serviceUUIDB364 = CBUUID(string: KoveEcBtpProtocol.serviceUUIDB364Scrambled)

    private static let savedPeripheralKey = "motouEasyConnLastBleUUID"

    private let queue = DispatchQueue(label: "MoTou.easyconn.ble")
    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var writeChar: CBCharacteristic?
    private var stopped = true
    private var buildNetRequested = false
    private var authRetries = 0
    private var pendingChunks: [Data] = []
    private var pumping = false
    private var assembler = KoveEcBtpProtocol.FrameAssembler()
    private var buildNetNudge: DispatchWorkItem?

    var onLog: ((String) -> Void)?
    var onState: ((String) -> Void)?
    var onDashWiFiReady: ((_ ssid: String, _ password: String, _ isP2P: Bool, _ autoJoinResult: Result<Void, Error>) -> Void)?
    var onDashIPDiscovered: ((String) -> Void)?
    var onNeedPhoneHotspot: (() -> Void)?

    private(set) var isConnected = false
    private(set) var lastStatus = "未启动亿联蓝牙唤醒"

    func startOrTriggerWake() {
        queue.async { [weak self] in
            guard let self else { return }
            self.stopped = false
            if self.isConnected, self.peripheral != nil, self.writeChar != nil {
                self.log("亿联蓝牙已在线，重新发送 0x50 唤醒仪表 Wi-Fi")
                self.authRetries = 0
                self.sendBuildNetRequest()
                return
            }
            self.assembler.reset()
            self.pendingChunks.removeAll()
            self.pumping = false
            self.buildNetRequested = false
            self.authRetries = 0
            if self.central == nil {
                self.central = CBCentralManager(delegate: self, queue: self.queue)
            } else {
                self.beginScan()
            }
        }
    }

    func sendPhoneHotspotCredentials(ssid: String, password: String, ip: String = "") {
        queue.async { [weak self] in
            guard let self, !self.stopped, self.isConnected else { return }
            self.log("向亿联仪表发送手机个人热点凭据 (0x52): ssid=\(ssid)")
            self.enqueueFrame(KoveEcBtpProtocol.notifyApInfoFrame(ssid: ssid, password: password, ip: ip))
        }
    }

    func stop() {
        queue.async { [weak self] in
            self?.stopOnQueue()
        }
    }

    private func stopOnQueue() {
        stopped = true
        isConnected = false
        buildNetRequested = false
        buildNetNudge?.cancel()
        buildNetNudge = nil
        pendingChunks.removeAll()
        pumping = false
        assembler.reset()
        if let central {
            central.stopScan()
            if let peripheral {
                central.cancelPeripheralConnection(peripheral)
            }
        }
        peripheral = nil
        writeChar = nil
    }

    private func beginScan() {
        guard !stopped, let central else { return }
        switch central.state {
        case .poweredOn:
            // Try direct reconnect to remembered EasyConn peripheral first if known
            if let savedIdStr = UserDefaults.standard.string(forKey: Self.savedPeripheralKey),
               let uuid = UUID(uuidString: savedIdStr),
               let known = central.retrievePeripherals(withIdentifiers: [uuid]).first {
                log("尝试直连上次记住的亿联蓝牙设备：\(known.name ?? savedIdStr)")
            }
            publishState("正在蓝牙扫描亿联仪表（无需打开亿联 App）…")
            log("开始扫描亿联 EC-BTP 蓝牙广播 (6967 / B360)")
            central.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        case .unauthorized:
            publishState("请在系统设置允许「摩投」使用蓝牙权限，以便唤醒亿联仪表 Wi-Fi")
        case .poweredOff:
            publishState("请先开启 iPhone 蓝牙，才能唤醒断电重启后的亿联仪表 Wi-Fi")
        default:
            break
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        beginScan()
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard !stopped, self.peripheral == nil else { return }
        let name = peripheral.name ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? ""
        let advUUIDs = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let matchesUUID = advUUIDs.contains { Self.advUUIDs.contains($0) || $0 == Self.serviceUUIDB363 }
        let savedId = UserDefaults.standard.string(forKey: Self.savedPeripheralKey)
        let matchesSaved = (savedId != nil && savedId == peripheral.identifier.uuidString)
        let upper = name.uppercased()
        let matchesName = upper.contains("CARBIT") || upper.contains("EASYCONN")
            || upper.contains("EC-") || upper.contains("450RR") || upper.contains("KOVE")

        guard matchesUUID || matchesSaved || (matchesName && RSSI.intValue > -85) else { return }
        // Do not hijack pure ThinkerRide E0FF peripherals
        if !matchesUUID && advUUIDs.contains(KoveThinkerBLE.serviceUUID) { return }

        let label = name.isEmpty ? "EasyConn" : name
        log("发现亿联仪表蓝牙「\(label)」rssi=\(RSSI) uuidMatch=\(matchesUUID)，正在连接…")
        central.stopScan()
        self.peripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard !stopped else { return }
        isConnected = true
        UserDefaults.standard.set(peripheral.identifier.uuidString, forKey: Self.savedPeripheralKey)
        let label = peripheral.name ?? "亿联仪表"
        log("亿联蓝牙已连接「\(label)」，正在发现 EC-BTP 服务…")
        publishState("亿联蓝牙已连接「\(label)」，正在唤醒仪表 Wi-Fi…")
        peripheral.discoverServices([Self.serviceUUIDB360, Self.serviceUUIDB363, Self.serviceUUIDB364])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        log("亿联蓝牙连接失败：\(error?.localizedDescription ?? "未知原因")，3 秒后重扫")
        self.peripheral = nil
        self.writeChar = nil
        self.isConnected = false
        guard !stopped else { return }
        queue.asyncAfter(deadline: .now() + 3.0) { [weak self] in
            self?.beginScan()
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        self.peripheral = nil
        self.writeChar = nil
        self.isConnected = false
        self.buildNetRequested = false
        self.buildNetNudge?.cancel()
        self.buildNetNudge = nil
        guard !stopped else { return }
        log("亿联蓝牙已断开，3 秒后自动重扫")
        queue.asyncAfter(deadline: .now() + 3.0) { [weak self] in
            self?.beginScan()
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard !stopped, error == nil else { return }
        let services = peripheral.services ?? []
        if let svc = services.first(where: { $0.uuid == Self.serviceUUIDB360 || $0.uuid == Self.serviceUUIDB363 }) {
            peripheral.discoverCharacteristics(nil, for: svc)
        } else if services.contains(where: { $0.uuid == Self.serviceUUIDB364 }) {
            let msg = "该仪表使用加密蓝牙服务 b364，暂不支持免 App 自动唤醒，请手动连仪表 Wi-Fi"
            log(msg)
            publishState(msg)
        } else {
            log("该蓝牙设备未提供亿联 EC-BTP (b360/b363) 服务，继续扫描")
            central?.cancelPeripheralConnection(peripheral)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard !stopped, error == nil else { return }
        var w: CBCharacteristic?
        var n: CBCharacteristic?
        for c in service.characteristics ?? [] {
            if n == nil && (c.properties.contains(.notify) || c.properties.contains(.indicate)) {
                n = c
            }
            if w == nil && (c.properties.contains(.write) || c.properties.contains(.writeWithoutResponse)) {
                w = c
            }
        }
        guard let write = w, let notify = n else {
            log("亿联 EC-BTP 特征值不完整")
            return
        }
        writeChar = write
        peripheral.setNotifyValue(true, for: notify)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard !stopped, error == nil, characteristic.isNotifying else { return }
        log("EC-BTP 通知订阅成功，发送 0x30 CLIENT_INFO")
        buildNetRequested = false
        authRetries = 0
        enqueueFrame(KoveEcBtpProtocol.clientInfoFrame(phoneID: "MoTou"))
        buildNetNudge?.cancel()
        let nudge = DispatchWorkItem { [weak self] in
            guard let self, !self.stopped, self.isConnected, !self.buildNetRequested else { return }
            self.log("仪表 4 秒未上报能力，主动发送 0x50 唤醒仪表 Wi-Fi")
            self.sendBuildNetRequest()
        }
        buildNetNudge = nudge
        queue.asyncAfter(deadline: .now() + 4.0, execute: nudge)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard !stopped, error == nil, let value = characteristic.value else { return }
        for frame in assembler.append(value) {
            switch frame.command {
            case KoveEcBtpProtocol.cmdClientInfo, KoveEcBtpProtocol.cmdSupportFunction:
                log(String(format: "收到 EC-BTP 0x%02X: %@", frame.command, frame.payloadUTF8))
                if !buildNetRequested {
                    sendBuildNetRequest()
                }
            case KoveEcBtpProtocol.cmdRequestBuildNet:
                log("收到 0x50 组网应答: \(frame.payloadUTF8)")
                handleBuildNetReply(KoveEcBtpProtocol.parseBuildNetReply(frame.payload))
            case KoveEcBtpProtocol.cmdNotifyCarNetInfo:
                let ip = KoveEcBtpProtocol.parseDashIPFrom0x53(frame.payload)
                log("收到 0x53 仪表网络上报: \(frame.payloadUTF8) -> ip=\(ip ?? "nil")")
                if let ip, !ip.isEmpty {
                    publishState("亿联仪表已上线（IP \(ip)），正在建立投屏通道…")
                    DispatchQueue.main.async { [weak self] in
                        self?.onDashIPDiscovered?(ip)
                    }
                }
            case KoveEcBtpProtocol.cmdClockEpoch:
                let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                let offsetMs = Int64(TimeZone.current.secondsFromGMT()) * 1000
                enqueueFrame(KoveEcBtpProtocol.clockEpochReply(epochMs: nowMs, tzOffsetMs: offsetMs))
            case KoveEcBtpProtocol.cmdClockString:
                enqueueFrame(KoveEcBtpProtocol.clockStringReply())
            default:
                log(String(format: "收到 EC-BTP 0x%02X (%dB): %@", frame.command, frame.payload.count, frame.payloadUTF8))
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        queue.asyncAfter(deadline: .now() + 0.04) { [weak self] in
            self?.pumping = false
            self?.pump()
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        pump()
    }

    private func sendBuildNetRequest() {
        buildNetRequested = true
        buildNetNudge?.cancel()
        buildNetNudge = nil
        publishState("正在通过蓝牙唤醒亿联仪表 Wi-Fi…")
        log("发送 0x50 REQUEST_BUILD_NET 唤醒仪表 Wi-Fi")
        enqueueFrame(KoveEcBtpProtocol.requestBuildNetFrame())
    }

    private func handleBuildNetReply(_ reply: KoveEcBtpProtocol.BuildNetReply?) {
        guard let reply else { return }
        switch reply.status {
        case KoveEcBtpProtocol.statusAuthPending:
            if authRetries < 5 {
                authRetries += 1
                log("仪表鉴权中 (status=-1)，1 秒后第 \(authRetries) 次重试 0x50")
                queue.asyncAfter(deadline: .now() + 1.0) { [weak self] in
                    self?.sendBuildNetRequest()
                }
            } else {
                publishState("亿联仪表组网鉴权超时，请确认仪表停留在互联界面")
            }
        case KoveEcBtpProtocol.statusAlreadyBuilt:
            publishState("亿联仪表 Wi-Fi 已就绪，等待仪表上报 IP…")
        case KoveEcBtpProtocol.statusPhoneJoinsDash:
            guard !reply.dashSsid.isEmpty else {
                publishState("仪表 Wi-Fi 已唤醒，请在系统 Wi-Fi 中连接仪表热点")
                return
            }
            log("亿联仪表已开启热点：ssid=\(reply.dashSsid) mode=\(reply.dashMode) (p2p=\(reply.isWifiDirect))")
            publishState("已唤醒亿联热点「\(reply.dashSsid)」，正在尝试一键接入 Wi-Fi…")
            attemptAutoJoinWiFi(ssid: reply.dashSsid, password: reply.dashPassword, isP2P: reply.isWifiDirect)
        case KoveEcBtpProtocol.statusUsePhoneAp:
            publishState("仪表请求连接 iPhone 个人热点，请开启个人热点并在弹窗填入热点名与密码")
            DispatchQueue.main.async { [weak self] in
                self?.onNeedPhoneHotspot?()
            }
        default:
            publishState("仪表返回未知组网状态 status=\(reply.status)")
        }
    }

    private func attemptAutoJoinWiFi(ssid: String, password: String, isP2P: Bool) {
        let config: NEHotspotConfiguration
        if password.isEmpty {
            config = NEHotspotConfiguration(ssid: ssid)
        } else {
            config = NEHotspotConfiguration(ssid: ssid, passphrase: password, isWEP: false)
        }
        config.joinOnce = false
        NEHotspotConfigurationManager.shared.apply(config) { [weak self] error in
            guard let self else { return }
            let result: Result<Void, Error>
            if let nsErr = error as NSError?,
               !(nsErr.domain == NEHotspotConfigurationErrorDomain && nsErr.code == NEHotspotConfigurationError.alreadyAssociated.rawValue) {
                self.log("NEHotspotConfiguration 自动接入返回：\(nsErr.localizedDescription) (code=\(nsErr.code))，已回退为快捷复制密码")
                self.publishState("已唤醒亿联热点「\(ssid)」（密码已复制），请在系统 Wi-Fi 点击连接")
                result = .failure(nsErr)
            } else {
                self.log("NEHotspotConfiguration 已成功接入亿联热点「\(ssid)」")
                self.publishState("已自动连入亿联热点「\(ssid)」，可直接启动投屏")
                result = .success(())
            }
            DispatchQueue.main.async {
                self.onDashWiFiReady?(ssid, password, isP2P, result)
            }
        }
    }

    private func enqueueFrame(_ frame: Data) {
        guard !stopped, !frame.isEmpty else { return }
        let chunkLimit: Int
        if let p = peripheral, let w = writeChar {
            let type: CBCharacteristicWriteType = w.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
            chunkLimit = max(20, min(180, p.maximumWriteValueLength(for: type)))
        } else {
            chunkLimit = 20
        }
        var offset = 0
        while offset < frame.count {
            let end = min(frame.count, offset + chunkLimit)
            pendingChunks.append(frame.subdata(in: offset..<end))
            offset = end
        }
        pump()
    }

    private func pump() {
        guard !stopped, !pumping, !pendingChunks.isEmpty,
              let peripheral, let writeChar else { return }
        if writeChar.properties.contains(.writeWithoutResponse) {
            guard peripheral.canSendWriteWithoutResponse else { return }
            let chunk = pendingChunks.removeFirst()
            pumping = true
            peripheral.writeValue(chunk, for: writeChar, type: .withoutResponse)
            queue.asyncAfter(deadline: .now() + 0.05) { [weak self] in
                self?.pumping = false
                self?.pump()
            }
        } else {
            let chunk = pendingChunks.removeFirst()
            pumping = true
            peripheral.writeValue(chunk, for: writeChar, type: .withResponse)
        }
    }

    private func publishState(_ text: String) {
        lastStatus = text
        DispatchQueue.main.async { [weak self] in
            self?.onState?(text)
        }
    }

    private func log(_ msg: String) {
        DispatchQueue.main.async { [weak self] in
            self?.onLog?(msg)
        }
    }
}
