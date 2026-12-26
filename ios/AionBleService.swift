import Foundation
import CoreBluetooth

/// Native iOS CoreBluetooth BLE service for AION (`aion/ble@1.0.0`).
final class AionBleService: NSObject, AionExtService, CBCentralManagerDelegate, CBPeripheralDelegate {
    private static let shared = AionBleService()
    private var central: CBCentralManager?
    private var discovered: [String: (CBPeripheral, Int)] = [:]
    private var connected: [String: CBPeripheral] = [:]
    private var pendingScan: ((Result<Any, Error>) -> Void)?
    private var pendingConnect: ((Result<Any, Error>) -> Void)?
    private var pendingRead: ((Result<Any, Error>) -> Void)?
    private var pendingWrite: ((Result<Any, Error>) -> Void)?

    static func invoke(
        method: String,
        args: [Any],
        clientEnv: [String: String],
        completion: @escaping (Result<Any, Error>) -> Void
    ) {
        shared.ensureCentral()
        switch method {
        case "scan":
            let ms = (args.count > 0 ? args[0] as? Int : nil) ?? 3000
            shared.startScan(timeoutMs: max(500, min(ms, 15000)), completion: completion)
        case "connect":
            let id = (args.count > 0 ? args[0] as? String : nil) ?? ""
            shared.connect(deviceId: id, completion: completion)
        case "read":
            let id = (args.count > 0 ? args[0] as? String : nil) ?? ""
            let svc = (args.count > 1 ? args[1] as? String : nil) ?? ""
            let chr = (args.count > 2 ? args[2] as? String : nil) ?? ""
            shared.read(deviceId: id, serviceUuid: svc, charUuid: chr, completion: completion)
        case "write":
            let id = (args.count > 0 ? args[0] as? String : nil) ?? ""
            let svc = (args.count > 1 ? args[1] as? String : nil) ?? ""
            let chr = (args.count > 2 ? args[2] as? String : nil) ?? ""
            let b64 = (args.count > 3 ? args[3] as? String : nil) ?? ""
            let data = Data(base64Encoded: b64) ?? Data()
            shared.write(deviceId: id, serviceUuid: svc, charUuid: chr, data: data, completion: completion)
        case "disconnect":
            let id = (args.count > 0 ? args[0] as? String : nil) ?? ""
            if let p = shared.connected.removeValue(forKey: id) {
                shared.central?.cancelPeripheralConnection(p)
            }
            completion(.success(true))
        default:
            completion(.failure(Self.makeError("io_error", "Unknown aion/ble method `\(method)`")))
        }
    }

    private func ensureCentral() {
        if central == nil {
            central = CBCentralManager(delegate: self, queue: DispatchQueue.main)
        }
    }

    private func startScan(timeoutMs: Int, completion: @escaping (Result<Any, Error>) -> Void) {
        guard let c = central, c.state == .poweredOn else {
            completion(.failure(Self.makeError("ble_unavailable", "Bluetooth is not powered on")))
            return
        }
        discovered.removeAll()
        pendingScan = completion
        c.scanForPeripherals(withServices: nil, options: nil)
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(timeoutMs)) { [weak self] in
            guard let self = self, let cb = self.pendingScan else { return }
            self.pendingScan = nil
            self.central?.stopScan()
            let list: [[String: Any]] = self.discovered.map { (id, entry) in
                ["id": id, "name": entry.0.name ?? "", "rssi": entry.1]
            }
            cb(.success(list))
        }
    }

    private func connect(deviceId: String, completion: @escaping (Result<Any, Error>) -> Void) {
        guard let c = central, let entry = discovered[deviceId] else {
            completion(.failure(Self.makeError("connect_failed", "Device `\(deviceId)` not found (scan first)")))
            return
        }
        pendingConnect = completion
        entry.0.delegate = self
        c.connect(entry.0, options: nil)
    }

    private func findCharacteristic(deviceId: String, serviceUuid: String, charUuid: String) -> (CBPeripheral, CBCharacteristic)? {
        guard let p = connected[deviceId] else { return nil }
        let sId = CBUUID(string: serviceUuid)
        let cId = CBUUID(string: charUuid)
        guard let svc = p.services?.first(where: { $0.uuid == sId }),
              let chr = svc.characteristics?.first(where: { $0.uuid == cId }) else { return nil }
        return (p, chr)
    }

    private func read(deviceId: String, serviceUuid: String, charUuid: String, completion: @escaping (Result<Any, Error>) -> Void) {
        guard let (p, chr) = findCharacteristic(deviceId: deviceId, serviceUuid: serviceUuid, charUuid: charUuid) else {
            completion(.failure(Self.makeError("io_error", "Characteristic not found")))
            return
        }
        pendingRead = completion
        p.readValue(for: chr)
    }

    private func write(deviceId: String, serviceUuid: String, charUuid: String, data: Data, completion: @escaping (Result<Any, Error>) -> Void) {
        guard let (p, chr) = findCharacteristic(deviceId: deviceId, serviceUuid: serviceUuid, charUuid: charUuid) else {
            completion(.failure(Self.makeError("io_error", "Characteristic not found")))
            return
        }
        pendingWrite = completion
        p.writeValue(data, for: chr, type: .withResponse)
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {}

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        discovered[peripheral.identifier.uuidString] = (peripheral, RSSI.intValue)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        connected[peripheral.identifier.uuidString] = peripheral
        peripheral.discoverServices(nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let err = error {
            pendingConnect?(.failure(err))
            pendingConnect = nil
            return
        }
        for svc in peripheral.services ?? [] {
            peripheral.discoverCharacteristics(nil, for: svc)
        }
        pendingConnect?(.success(true))
        pendingConnect = nil
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if let err = error {
            pendingRead?(.failure(err))
        } else {
            let b64 = (characteristic.value ?? Data()).base64EncodedString()
            pendingRead?(.success(b64))
        }
        pendingRead = nil
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        if let err = error {
            pendingWrite?(.failure(err))
        } else {
            pendingWrite?(.success(true))
        }
        pendingWrite = nil
    }

    private static func makeError(_ code: String, _ msg: String) -> NSError {
        NSError(domain: "dev.aion.ext.ble", code: 1, userInfo: [NSLocalizedDescriptionKey: "\(code): \(msg)"])
    }
}
