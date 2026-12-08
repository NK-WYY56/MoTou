import CoreBluetooth
import Foundation

/// 思骑仪表 BLE 握手客户端（凯越 450 Rally / 800X）：
/// 扫描并连接 UUID `0000e0ff-3c17-d293-8e48-14fe2e4da212`，通过 `FFE1`/`FFE2`
/// 完成 `PAIR / get_pairinfo`、`TUC`、`language`、时间同步与导航心跳。
final class KoveThinkerBLE: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    static let serviceUUID = CBUUID(string: "0000E0FF-3C17-D293-8E48-14FE2E4DA212")
    static let writeUUID = CBUUID(string: "FFE1")
    static let notifyUUID = CBUUID(string: "FFE2")

    private let queue = DispatchQueue(label: "MoTou.thinker.ble")
    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var writeCharacteristic: CBCharacteristic?
    private var byteCat = false
    private var stopped = true
    private var sequence: UInt16 = 0
    private var pending: [Data] = []
    private var pumping = false
    private var confirmed = false
    private var mirrorStartSent = false
    private var assembler = KoveJsonStreamAssembler()
    private var heartbeat: DispatchSourceTimer?
    private var proactiveWakeWorkItem: DispatchWorkItem?
    private var onLog: ((String) -> Void)?
    private var onState: ((String) -> Void)?

    func start(
        byteCat: Bool,
        onLog: @escaping (String) -> Void,
        onState: @escaping (String) -> Void
    ) {
        queue.async { [weak self] in
            guard let self else { return }
            self.stopOnQueue()
            self.stopped = false
            self.byteCat = byteCat
            self.confirmed = false
            self.mirrorStartSent = false
            self.sequence = 0
            self.pending.removeAll()
            self.assembler = KoveJsonStreamAssembler()
            self.onLog = onLog
            self.onState = onState
            if self.central == nil {
                self.central = CBCentralManager(delegate: self, queue: self.queue)
            } else {
                self.beginScan()
            }
        }
    }

    func stop() {
        queue.async { [weak self] in
            self?.stopOnQueue()
        }
    }

    private func stopOnQueue() {
        stopped = true
        confirmed = false
        mirrorStartSent = false
        proactiveWakeWorkItem?.cancel()
        proactiveWakeWorkItem = nil
        heartbeat?.cancel()
        heartbeat = nil
        pending.removeAll()
        pumping = false
        if let central {
            central.stopScan()
            if let peripheral {
                central.cancelPeripheralConnection(peripheral)
            }
        }
        peripheral = nil
        writeCharacteristic = nil
    }

    private func beginScan() {
        guard !stopped, let central else { return }
        switch central.state {
        case .poweredOn:
            // 非阻塞辅助唤醒：不覆盖主界面状态，避免无蓝牙权限或已直连 Wi-Fi 时干扰体验
            log("已启动思骑蓝牙(E0FF)辅助唤醒扫描（可自动恢复退出凯越 App 后断开的仪表投屏通道）")
            central.scanForPeripherals(withServices: [Self.serviceUUID], options: nil)
        case .unauthorized:
            log("提示：未授予蓝牙权限，450 Rally / 800X 握手及凯越 App 退出后的蓝牙唤醒将不可用")
        case .poweredOff:
            log("提示：手机蓝牙未开启，思骑蓝牙唤醒处于待机状态")
        default:
            break
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        beginScan()
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard !stopped, self.peripheral == nil else { return }
        let name = peripheral.name ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? "ThinkerRide"
        log("发现思骑仪表蓝牙「\(name)」，正在连接…")
        central.stopScan()
        self.peripheral = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard !stopped else { return }
        log("思骑仪表蓝牙已连接，正在发现 E0FF 服务…")
        peripheral.discoverServices([Self.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        log("思骑仪表蓝牙连接失败：\(error?.localizedDescription ?? "未知原因")，即将重试")
        guard !stopped else { return }
        self.peripheral = nil
        self.writeCharacteristic = nil
        queue.asyncAfter(deadline: .now() + 2.0) { [weak self] in
            self?.beginScan()
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        heartbeat?.cancel()
        heartbeat = nil
        self.peripheral = nil
        self.writeCharacteristic = nil
        self.confirmed = false
        guard !stopped else { return }
        log("思骑仪表蓝牙已断开，2 秒后自动重扫")
        queue.asyncAfter(deadline: .now() + 2.0) { [weak self] in
            self?.beginScan()
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard !stopped, error == nil,
              let svc = peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            return
        }
        peripheral.discoverCharacteristics([Self.writeUUID, Self.notifyUUID], for: svc)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard !stopped, error == nil,
              let write = service.characteristics?.first(where: { $0.uuid == Self.writeUUID }),
              let notify = service.characteristics?.first(where: { $0.uuid == Self.notifyUUID }) else {
            log("仪表 BLE 特征值不完整（缺少 FFE1/FFE2）")
            return
        }
        writeCharacteristic = write
        peripheral.setNotifyValue(true, for: notify)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard !stopped, error == nil, characteristic.isNotifying else { return }
        log("已订阅 FFE2，发送思骑 BLE 配对唤醒握手（byteCat=\(byteCat)）")
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.dateFormat = "yyyy-MM-dd HH:mm:ss"
        let cmds = [
            "{\"msg_id\":27,\"func\":\"PAIR\",\"act\":\"get_pairinfo\"}",
            "{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}",
            "{\"msg_id\":13}",
            "{\"msg_id\":25,\"msg_type\":18,\"msg_source\":2,\"language\":2}",
            "{\"msg_id\":11,\"time\":\"\(df.string(from: Date()))\",\"tag\":-1}"
        ]
        cmds.forEach(enqueue)

        // 若仪表此前已配对（例如刚退出官方凯越 App），部分固件不会重发 send_pairresult，
        // 2.2 秒后自动补发投屏使能指令 (msg_type 23/21 status=1) 重新唤醒仪表回连 TCP 17818/15456！
        proactiveWakeWorkItem?.cancel()
        let wake = DispatchWorkItem { [weak self] in
            guard let self, !self.stopped, !self.mirrorStartSent else { return }
            self.mirrorStartSent = true
            self.log("思骑 BLE 已就绪，主动下发投屏唤醒指令 (msg_type=23/21 status=1) 恢复仪表 TCP 回连")
            self.enqueue("{\"msg_id\":25,\"msg_type\":23,\"msg_source\":2,\"status\":1}")
            self.enqueue("{\"msg_id\":25,\"msg_type\":21,\"msg_source\":2,\"status\":1}")
        }
        proactiveWakeWorkItem = wake
        queue.asyncAfter(deadline: .now() + 2.2, execute: wake)

        heartbeat?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 2.5, repeating: 5.0)
        timer.setEventHandler { [weak self] in
            self?.enqueue("{\"msg_id\":25,\"msg_type\":24,\"msg_source\":2,\"status\":1}")
        }
        heartbeat = timer
        timer.resume()
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard !stopped, error == nil, let value = characteristic.value else { return }
        for obj in assembler.append(value) {
            if let act = obj["act"] as? String, act == "send_pairresult" {
                let res = (obj["result"] as? NSNumber)?.intValue ?? 0
                if res == 1 && !confirmed {
                    confirmed = true
                    mirrorStartSent = true
                    proactiveWakeWorkItem?.cancel()
                    proactiveWakeWorkItem = nil
                    log("思骑仪表 BLE 配对确认成功，发送投屏/导航使能指令")
                    enqueue("{\"msg_id\":25,\"msg_type\":23,\"msg_source\":2,\"status\":1}")
                    enqueue("{\"msg_id\":25,\"msg_type\":21,\"msg_source\":2,\"status\":1}")
                    DispatchQueue.main.async { [weak self] in
                        self?.onState?("仪表蓝牙握手已确认，正在拉起热点投屏")
                    }
                }
            }
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        pump()
    }

    private func enqueue(_ json: String) {
        guard !stopped else { return }
        if byteCat {
            pending.append(contentsOf: KoveByteCat.encode(json, sequence: &sequence))
        } else {
            pending.append(Data(json.utf8))
        }
        pump()
    }

    private func pump() {
        guard !stopped, !pumping, !pending.isEmpty,
              let peripheral, let writeCharacteristic else { return }
        if writeCharacteristic.properties.contains(.writeWithoutResponse) {
            guard peripheral.canSendWriteWithoutResponse else { return }
            let packet = pending.removeFirst()
            pumping = true
            peripheral.writeValue(packet, for: writeCharacteristic, type: .withoutResponse)
            queue.asyncAfter(deadline: .now() + 0.12) { [weak self] in
                self?.pumping = false
                self?.pump()
            }
        } else {
            let packet = pending.removeFirst()
            pumping = true
            peripheral.writeValue(packet, for: writeCharacteristic, type: .withResponse)
            queue.asyncAfter(deadline: .now() + 0.12) { [weak self] in
                self?.pumping = false
                self?.pump()
            }
        }
    }

    private func log(_ msg: String) {
        DispatchQueue.main.async { [weak self] in
            self?.onLog?(msg)
        }
    }
}
