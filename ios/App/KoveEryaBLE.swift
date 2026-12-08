import CoreBluetooth
import Foundation
import NetworkExtension
import UIKit

/// iOS 凯越尔雅（Erya）BLE 0xAAA0 引导器 + Dash-AP 自动接入器：
/// - 针对 2026 凯越 450RR 曼岛二代（BLE 引导 + iPhone 个人热点 `172.20.10.x` + TCP H.264）与全系尔雅仪表；
/// - 严格遵循实车逆向顺序：连 `0xAAA0` -> 读 `0xAAA5` -> 写平台字节 -> 读 `0xAAA4` -> 写 SSID(`0xAAA2`, 500ms重试) -> 写密码(`0xAAA3`, 100ms重试) -> 写 `"1"`(`0xAAA4`) -> 每 1s 轮询 `0xAAA1` 拿仪表 IP -> 检测 `0xAAA9`/`0xAAAA`；
/// - 兼容 Dash-AP (`name == "AP"`) 模式自动通过 `NEHotspotConfigurationManager` 加入仪表热点。
final class KoveEryaBLE: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    private static let keySavedQrUrl = "motouEryaSavedQrUrlV1"
    private static let keySavedBleId = "motouEryaSavedBleIdV1"
    private static let keyHotspotSsid = "motouEryaIosHotspotSsidV1"
    private static let keyHotspotPwd = "motouEryaIosHotspotPwdV1"
    private static let keyPlatformByte = "motouEryaIosPlatformByteV1"

    private static let svcAAA0 = CBUUID(string: KoveEryaProtocol.bleServiceAAA0)
    private static let charIpUUID = CBUUID(string: KoveEryaProtocol.bleCharIpAAA1)
    private static let charSsidUUID = CBUUID(string: KoveEryaProtocol.bleCharSsidAAA2)
    private static let charPwdUUID = CBUUID(string: KoveEryaProtocol.bleCharPwdAAA3)
    private static let charOkUUID = CBUUID(string: KoveEryaProtocol.bleCharOkAAA4)
    private static let charMacUUID = CBUUID(string: KoveEryaProtocol.bleCharMacAAA5)
    private static let charTcpCtrlUUID = CBUUID(string: KoveEryaProtocol.bleCharTcpCtrlAAA9)
    private static let charTcpMirrorUUID = CBUUID(string: KoveEryaProtocol.bleCharTcpMirrorAAAA)

    private enum Step {
        case idle
        case readMac
        case writePlatform
        case readCapability
        case waitingHotspotCreds
        case writeSsid
        case writePwd
        case writeTrigger
        case pollIp
        case done
    }

    var onStatus: ((String) -> Void)?
    var onLog: ((String) -> Void)?
    var onNeedHotspotCredentials: (() -> Void)?
    var onEndpointReady: ((String, UInt16, UInt16, Bool, Bool) -> Void)?

    private(set) var statusText = "待启动凯越尔雅建链"

    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var charIp: CBCharacteristic?
    private var charSsid: CBCharacteristic?
    private var charPwd: CBCharacteristic?
    private var charOk: CBCharacteristic?
    private var charMac: CBCharacteristic?
    private var hasTcpControl = true
    private var useTcpVideo = true

    private var active = false
    private var step: Step = .idle
    private var activeConfig: KoveEryaProtocol.QrConfig?
    private var writeRetries = 0
    private var ipPollCount = 0
    private var pollWorkItem: DispatchWorkItem?
    private var retryWorkItem: DispatchWorkItem?

    var savedQrUrl: String {
        get { UserDefaults.standard.string(forKey: Self.keySavedQrUrl) ?? "" }
        set { UserDefaults.standard.set(newValue.trimmingCharacters(in: .whitespacesAndNewlines), forKey: Self.keySavedQrUrl) }
    }

    var savedQrConfig: KoveEryaProtocol.QrConfig? {
        KoveEryaProtocol.parseQrUrl(savedQrUrl)
    }

    var hotspotSSID: String {
        get {
            let stored = UserDefaults.standard.string(forKey: Self.keyHotspotSsid)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return stored.isEmpty ? UIDevice.current.name : stored
        }
        set { UserDefaults.standard.set(newValue.trimmingCharacters(in: .whitespacesAndNewlines), forKey: Self.keyHotspotSsid) }
    }

    var hotspotPassword: String {
        get { UserDefaults.standard.string(forKey: Self.keyHotspotPwd) ?? "" }
        set { UserDefaults.standard.set(newValue.trimmingCharacters(in: .whitespacesAndNewlines), forKey: Self.keyHotspotPwd) }
    }

    /// iOS 默认写 `[0x01]`；若部分仪表固件仅认 Android `[0x00]`，可在配置弹窗中一键切换。
    var iosPlatformByte: UInt8 {
        get {
            if UserDefaults.standard.object(forKey: Self.keyPlatformByte) == nil { return 0x01 }
            return UInt8(UserDefaults.standard.integer(forKey: Self.keyPlatformByte) & 0xFF)
        }
        set { UserDefaults.standard.set(Int(newValue), forKey: Self.keyPlatformByte) }
    }

    func startProvisioning(config: KoveEryaProtocol.QrConfig?, allowAutoBleScan: Bool) {
        stop()
        active = true
        activeConfig = config
        writeRetries = 0
        ipPollCount = 0

        if let cfg = config {
            log("启动尔雅建链：\(cfg.summary)")
            switch cfg.mode {
            case .dashAP:
                joinDashAP(cfg)
                return
            case .wifiDirectP2P:
                updateStatus("iOS 不支持 Wi-Fi Direct P2P 直连「\(cfg.name)」，请在系统 Wi-Fi 手动连仪表热点或使用蓝牙引导")
                return
            case .bleBootstrap:
                startBleScan()
                return
            case .directIP:
                if !cfg.ip.isEmpty {
                    updateStatus("使用直连地址 \(cfg.ip):\(cfg.videoPort)")
                    emitEndpoint(ip: cfg.ip, vPort: cfg.videoPort, cPort: cfg.controlPort, tcpCtrl: true, tcpVid: true)
                    return
                }
            }
        }
        if allowAutoBleScan {
            startBleScan()
        } else {
            updateStatus("请扫码/粘贴凯越二维码，或填写个人热点信息后点「蓝牙引导建链」")
        }
    }

    /// 当用户在 UI 填完个人热点名称与密码并开启个人热点后，若当前正停在等待凭据阶段则立刻继续写入 0xAAA2/0xAAA3/0xAAA4。
    func continueWithUpdatedHotspotCredentials() {
        guard active else { return }
        if step == .waitingHotspotCreds, let p = peripheral, let cs = charSsid {
            beginWriteHotspotCredentials(peripheral: p, charSsid: cs)
        } else if peripheral == nil {
            startBleScan()
        }
    }

    func stop() {
        active = false
        step = .idle
        pollWorkItem?.cancel(); pollWorkItem = nil
        retryWorkItem?.cancel(); retryWorkItem = nil
        if let c = central {
            if c.isScanning { c.stopScan() }
            if let p = peripheral { c.cancelPeripheralConnection(p) }
        }
        peripheral?.delegate = nil
        peripheral = nil
        charIp = nil; charSsid = nil; charPwd = nil; charOk = nil; charMac = nil
    }

    // MARK: - Mode 1: Dash-AP

    private func joinDashAP(_ cfg: KoveEryaProtocol.QrConfig) {
        let targetIP = cfg.ip.isEmpty ? "192.168.1.1" : cfg.ip
        guard !cfg.ssid.isEmpty else {
            emitEndpoint(ip: targetIP, vPort: cfg.videoPort, cPort: cfg.controlPort, tcpCtrl: true, tcpVid: true)
            return
        }
        updateStatus("正在自动加入仪表热点「\(cfg.ssid)」...")
        let hotCfg = cfg.pwd.isEmpty
            ? NEHotspotConfiguration(ssid: cfg.ssid)
            : NEHotspotConfiguration(ssid: cfg.ssid, passphrase: cfg.pwd, isWEP: false)
        hotCfg.joinOnce = false
        NEHotspotConfigurationManager.shared.apply(hotCfg) { [weak self] error in
            DispatchQueue.main.async {
                guard let self, self.active else { return }
                if let error {
                    let ns = error as NSError
                    let already = (ns.domain == NEHotspotConfigurationErrorDomain && ns.code == NEHotspotConfigurationError.alreadyAssociated.rawValue)
                    if !already {
                        self.log("Dash-AP 自动加入失败：\(error.localizedDescription)")
                        if !cfg.pwd.isEmpty { UIPasteboard.general.string = cfg.pwd }
                        self.updateStatus("请手动在系统 Wi-Fi 连入「\(cfg.ssid)」（密码已复制）")
                        return
                    }
                }
                self.log("Dash-AP 已连入「\(cfg.ssid)」，目标 IP=\(targetIP)")
                self.updateStatus("已连入仪表热点「\(cfg.ssid)」，正在握手...")
                self.emitEndpoint(ip: targetIP, vPort: cfg.videoPort, cPort: cfg.controlPort, tcpCtrl: true, tcpVid: true)
            }
        }
    }

    // MARK: - Mode 3: BLE 0xAAA0 Bootstrap

    private func startBleScan() {
        if central == nil {
            central = CBCentralManager(delegate: self, queue: .main)
        }
        guard let c = central else { return }
        if c.state == .poweredOn {
            beginScanningNow(c)
        } else {
            updateStatus("正在等待蓝牙就绪...")
        }
    }

    private func beginScanningNow(_ c: CBCentralManager) {
        guard active else { return }
        let wantName = activeConfig?.device ?? ""
        let hint = wantName.isEmpty ? "凯越尔雅仪表 (0xAAA0 / KY_*_BLE)" : "「\(wantName)」"
        updateStatus("正在蓝牙扫描 \(hint)...")
        log("开始扫描 Erya BLE 0xAAA0，目标=\(wantName)")

        if let savedIdStr = UserDefaults.standard.string(forKey: Self.keySavedBleId),
           let uuid = UUID(uuidString: savedIdStr), wantName.isEmpty {
            let known = c.retrievePeripherals(withIdentifiers: [uuid])
            if let first = known.first {
                log("尝试直连上次已配对尔雅蓝牙：\(first.name ?? uuid.uuidString)")
                connectPeripheral(first, central: c)
                return
            }
        }
        c.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
    }

    private func connectPeripheral(_ p: CBPeripheral, central c: CBCentralManager) {
        c.stopScan()
        peripheral = p
        p.delegate = self
        updateStatus("正在连接尔雅蓝牙「\(p.name ?? p.identifier.uuidString.prefix(8).description)」...")
        c.connect(p, options: nil)
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard active else { return }
        switch central.state {
        case .poweredOn:
            beginScanningNow(central)
        case .poweredOff:
            updateStatus("请开启 iPhone 蓝牙以完成 450RR 曼岛二代引导")
        case .unauthorized:
            updateStatus("未授予蓝牙权限，请在系统设置中允许摩投使用蓝牙")
        default:
            break
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover p: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard active, peripheral == nil else { return }
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? p.name ?? ""
        let uuids = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let wantDevice = activeConfig?.device ?? ""
        let uuidMatch = uuids.contains(Self.svcAAA0)
        let nameExact = !wantDevice.isEmpty && name.caseInsensitiveCompare(wantDevice) == .orderedSame
        let autoKyBle = wantDevice.isEmpty && name.uppercased().hasPrefix("KY_") && name.uppercased().contains("BLE")

        if nameExact || uuidMatch || autoKyBle {
            log("发现尔雅仪表蓝牙：\(name.isEmpty ? p.identifier.uuidString : name) (uuidAAA0=\(uuidMatch))")
            connectPeripheral(p, central: central)
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        guard active, p === peripheral else { return }
        UserDefaults.standard.set(p.identifier.uuidString, forKey: Self.keySavedBleId)
        log("尔雅蓝牙已连接，发现 0xAAA0 服务")
        updateStatus("蓝牙已连接，正在发现 0xAAA0 服务...")
        p.discoverServices([Self.svcAAA0])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        log("尔雅蓝牙连接失败：\(error?.localizedDescription ?? "未知")")
        peripheral = nil
        if active {
            scheduleRescan()
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        log("尔雅蓝牙已断开 (step=\(step))")
        peripheral = nil
        if active && step != .done {
            updateStatus("尔雅蓝牙断开，3 秒后重试扫描...")
            scheduleRescan()
        }
    }

    private func scheduleRescan() {
        retryWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.active, self.peripheral == nil, let c = self.central, c.state == .poweredOn else { return }
            self.beginScanningNow(c)
        }
        retryWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.0, execute: item)
    }

    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard active, p === peripheral else { return }
        guard let svc = p.services?.first(where: { $0.uuid == Self.svcAAA0 }) else {
            log("该蓝牙设备不含 0xAAA0 服务，断开继续扫描")
            central?.cancelPeripheralConnection(p)
            return
        }
        p.discoverCharacteristics(nil, for: svc)
    }

    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard active, p === peripheral else { return }
        let chars = service.characteristics ?? []
        charIp = chars.first(where: { $0.uuid == Self.charIpUUID })
        charSsid = chars.first(where: { $0.uuid == Self.charSsidUUID })
        charPwd = chars.first(where: { $0.uuid == Self.charPwdUUID })
        charOk = chars.first(where: { $0.uuid == Self.charOkUUID })
        charMac = chars.first(where: { $0.uuid == Self.charMacUUID })
        hasTcpControl = chars.contains(where: { $0.uuid == Self.charTcpCtrlUUID })
        useTcpVideo = chars.contains(where: { $0.uuid == Self.charTcpMirrorUUID })
        log("已发现 0xAAA0: hasTcpControl(AAA9)=\(hasTcpControl), useTcpVideo(AAAA)=\(useTcpVideo)")

        if let cMac = charMac {
            step = .readMac
            p.readValue(for: cMac)
        } else if let cOk = charOk {
            step = .readCapability
            p.readValue(for: cOk)
        }
    }

    func peripheral(_ p: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard active, p === peripheral else { return }
        let text = characteristic.value.flatMap { String(data: $0, encoding: .utf8) }?
            .replacingOccurrences(of: "\0", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""

        switch step {
        case .readMac:
            let flag = iosPlatformByte
            log("读取 0xAAA5 MAC=\(text) -> 写入平台标志 [0x\(String(format: "%02X", flag))]")
            step = .writePlatform
            if let cMac = charMac {
                writeBytes(Data([flag]), to: cMac, on: p)
            }
        case .readCapability:
            log("读取 0xAAA4 联网能力标志=\"\(text)\"")
            if text == "-3" {
                updateStatus("当前仪表仅支持蓝牙（0xAAA4=-3），不支持 Wi-Fi 投屏")
                step = .done
                central?.cancelPeripheralConnection(p)
                return
            }
            if hotspotSSID.isEmpty || hotspotPassword.isEmpty {
                step = .waitingHotspotCreds
                updateStatus("请先开启 iPhone「个人热点」并填入热点名称与密码")
                onNeedHotspotCredentials?()
                return
            }
            if let cs = charSsid {
                beginWriteHotspotCredentials(peripheral: p, charSsid: cs)
            }
        case .pollIp:
            ipPollCount += 1
            log("轮询 0xAAA1 (#\(ipPollCount)): \"\(text)\"")
            if text.contains(".") && text != "0.0.0.0" && text != "1" && text != "2" && isValidIPv4(text) {
                step = .done
                let vPort = activeConfig?.videoPort ?? KoveEryaProtocol.defaultVideoPort
                let cPort = activeConfig?.controlPort ?? KoveEryaProtocol.defaultControlPort
                log("拿到仪表 IP=\(text) (tcpCtrl=\(hasTcpControl), tcpVid=\(useTcpVideo))")
                updateStatus("仪表已连入个人热点（IP \(text)），正在建立\(useTcpVideo ? "TCP" : "UDP")投屏通道...")
                emitEndpoint(ip: text, vPort: vPort, cPort: cPort, tcpCtrl: hasTcpControl, tcpVid: useTcpVideo)
            } else if ipPollCount < 45 {
                scheduleNextIpPoll()
            } else {
                updateStatus("等待仪表连入 iPhone 个人热点超时（请确认已打开系统「个人热点」与「最大兼容性」）")
            }
        default:
            break
        }
    }

    func peripheral(_ p: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard active, p === peripheral else { return }
        let ok = (error == nil)
        switch step {
        case .writePlatform:
            log("0xAAA5 写入完成 (ok=\(ok)) -> 读取 0xAAA4")
            if let cOk = charOk {
                step = .readCapability
                p.readValue(for: cOk)
            }
        case .writeSsid:
            if ok {
                writeRetries = 0
                step = .writePwd
                log("0xAAA2 写入 SSID 成功 -> 写入密码到 0xAAA3")
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    guard let self, self.active, let p = self.peripheral, let cp = self.charPwd else { return }
                    self.writeBytes(Data(self.hotspotPassword.utf8), to: cp, on: p)
                }
            } else if writeRetries < 6 {
                writeRetries += 1
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                    guard let self, self.active, let p = self.peripheral, let cs = self.charSsid else { return }
                    self.writeBytes(Data(self.hotspotSSID.utf8), to: cs, on: p)
                }
            } else {
                updateStatus("向仪表写入热点名称 (0xAAA2) 失败")
            }
        case .writePwd:
            if ok {
                writeRetries = 0
                step = .writeTrigger
                log("0xAAA3 写入密码成功 -> 写入 \"1\" 到 0xAAA4 触发仪表连个人热点")
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    guard let self, self.active, let p = self.peripheral, let cOk = self.charOk else { return }
                    self.writeBytes(Data([0x31]), to: cOk, on: p)
                }
            } else if writeRetries < 6 {
                writeRetries += 1
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    guard let self, self.active, let p = self.peripheral, let cp = self.charPwd else { return }
                    self.writeBytes(Data(self.hotspotPassword.utf8), to: cp, on: p)
                }
            } else {
                updateStatus("向仪表写入热点密码 (0xAAA3) 失败")
            }
        case .writeTrigger:
            log("0xAAA4 写入 \"1\" 完成 (ok=\(ok)) -> 每 1s 轮询 0xAAA1 读取仪表 IP")
            updateStatus("已通知仪表连入「\(hotspotSSID)」，请保持系统「个人热点」开启...")
            step = .pollIp
            ipPollCount = 0
            scheduleNextIpPoll()
        default:
            break
        }
    }

    private func beginWriteHotspotCredentials(peripheral p: CBPeripheral, charSsid cs: CBCharacteristic) {
        writeRetries = 0
        step = .writeSsid
        updateStatus("正在将个人热点「\(hotspotSSID)」写入仪表...")
        log("写入个人热点 SSID \"\(hotspotSSID)\" 到 0xAAA2")
        writeBytes(Data(hotspotSSID.utf8), to: cs, on: p)
    }

    private func scheduleNextIpPoll() {
        pollWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.active, self.step == .pollIp, let p = self.peripheral, let ci = self.charIp else { return }
            p.readValue(for: ci)
        }
        pollWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0, execute: item)
    }

    private func writeBytes(_ data: Data, to c: CBCharacteristic, on p: CBPeripheral) {
        let type: CBCharacteristicWriteType = c.properties.contains(.write) ? .withResponse : .withoutResponse
        p.writeValue(data, for: c, type: type)
        if type == .withoutResponse {
            // Advance immediately when characteristic only supports writeWithoutResponse
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) { [weak self] in
                self?.peripheral(p, didWriteValueFor: c, error: nil)
            }
        }
    }

    private func isValidIPv4(_ s: String) -> Bool {
        var addr = in_addr()
        return inet_pton(AF_INET, s, &addr) == 1
    }

    private func emitEndpoint(ip: String, vPort: UInt16, cPort: UInt16, tcpCtrl: Bool, tcpVid: Bool) {
        DispatchQueue.main.async { [weak self] in
            self?.onEndpointReady?(ip, vPort, cPort, tcpCtrl, tcpVid)
        }
    }

    private func updateStatus(_ text: String) {
        statusText = text
        DispatchQueue.main.async { [weak self] in
            self?.onStatus?(text)
        }
    }

    private func log(_ msg: String) {
        SiqiDiagnosticLogger.shared.record(msg, category: "ERYA-BLE")
        DispatchQueue.main.async { [weak self] in
            self?.onLog?(msg)
        }
    }
}
