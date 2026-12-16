import CoreBluetooth
import Foundation

/// GATT only publishes the current CoC endpoint. The code-derived service UUID
/// is public. WGB2 must verify the peer before opening a gnirehtet session.
@MainActor
final class BLEProvider: NSObject, RadioProvider, @preconcurrency CBPeripheralManagerDelegate {
    private let serviceID: CBUUID
    private let psmID = CBUUID(string: "2C12C9F1-78A1-46A4-BC15-45B9226A131B")
    private var manager: CBPeripheralManager?
    private var publishing = false
    private var psm: CBL2CAPPSM?
    private var active: BLEChannel?
    private var log: (@MainActor (String) -> Void)?
    private var accept: (@MainActor (PeerChannel) -> Void)?
    private var failed: (@MainActor (String) -> Void)?

    init(serviceID: UUID) {
        self.serviceID = CBUUID(string: serviceID.uuidString)
        super.init()
    }

    func start(log: @escaping @MainActor (String) -> Void,
               accept: @escaping @MainActor (PeerChannel) -> Void,
               failed: @escaping @MainActor (String) -> Void) {
        stop()
        self.log = log
        self.accept = accept
        self.failed = failed
        manager = CBPeripheralManager(delegate: self, queue: .main)
    }

    func stop() {
        let peripheral = manager
        manager = nil
        peripheral?.delegate = nil
        let peer = active
        active = nil
        peer?.finish(CancellationError())
        if let peripheral, peripheral.state == .poweredOn {
            peripheral.stopAdvertising()
            peripheral.removeAllServices()
            if let psm { peripheral.unpublishL2CAPChannel(psm) }
        }
        publishing = false
        psm = nil
        log = nil
        accept = nil
        failed = nil
    }

    private func fail(_ message: String) {
        let callback = failed
        stop()
        callback?(message)
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard manager === peripheral else { return }
        switch peripheral.state {
        case .poweredOn:
            guard !publishing else { return }
            publishing = true
            peripheral.publishL2CAPChannel(withEncryption: false)
        case .unauthorized:
            fail("설정에서 WGNI의 Bluetooth 사용을 허용해 주세요.")
        case .unsupported:
            fail("이 기기는 Bluetooth LE 공유를 지원하지 않습니다.")
        case .poweredOff:
            fail("Bluetooth를 켠 후 공유를 다시 시작해 주세요.")
        case .resetting, .unknown:
            if publishing { fail("Bluetooth 연결이 초기화되었습니다. 공유를 다시 시작해 주세요.") }
        @unknown default:
            fail("Bluetooth 상태를 확인할 수 없습니다.")
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager,
                           didPublishL2CAPChannel psm: CBL2CAPPSM, error: Error?) {
        guard manager === peripheral else { return }
        guard error == nil, psm != 0 else {
            fail("Bluetooth LE 데이터 채널을 열 수 없습니다.")
            return
        }
        self.psm = psm
        guard (0x80...0xff).contains(psm) else {
            fail("Android에서 연결할 수 있는 Bluetooth LE 채널을 할당받지 못했습니다.")
            return
        }
        // A constant value lets Core Bluetooth answer reads. This is WGNI's
        // custom big-endian characteristic, recreated on each publication.
        let value = Data([UInt8(psm >> 8), UInt8(truncatingIfNeeded: psm)])
        let service = CBMutableService(type: serviceID, primary: true)
        service.characteristics = [
            CBMutableCharacteristic(type: psmID, properties: .read, value: value, permissions: .readable)
        ]
        peripheral.add(service)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard manager === peripheral, service.uuid == serviceID else { return }
        guard error == nil else {
            fail("Bluetooth LE 연결 정보를 등록하지 못했습니다.")
            return
        }
        advertise()
    }

    private func advertise() {
        // Leave the local name out so the whole UUID fits in the advertisement.
        manager?.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [serviceID]])
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        guard manager === peripheral, active == nil else { return }
        if error == nil {
            log?("Bluetooth LE 연결 대기 중입니다. 이 화면을 열어 두세요.")
        } else {
            fail("Bluetooth LE 검색을 위한 광고를 시작하지 못했습니다.")
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard manager === peripheral, error == nil, let channel, channel.psm == psm,
              let accept, active == nil else {
            channel?.inputStream.close()
            channel?.outputStream.close()
            if manager === peripheral, error != nil { log?("Bluetooth LE 연결 요청이 실패했습니다.") }
            return
        }

        peripheral.stopAdvertising()
        let peer = BLEChannel(channel) { [weak self] closed in
            guard let self, self.active === closed else { return }
            self.active = nil
            if self.manager?.state == .poweredOn { self.advertise() }
        }
        active = peer
        peer.open()
        accept(peer)
    }
}

/// Core Bluetooth's streams and all pending operations live on the main run
/// loop. A slow consumer leaves bytes in the stream, applying CoC backpressure.
@MainActor
private final class BLEChannel: NSObject, PeerChannel, @preconcurrency StreamDelegate {
    private let channel: CBL2CAPChannel
    private let onClose: @MainActor (BLEChannel) -> Void
    private var closed = false
    private var failure: Error?
    private var reader: CheckedContinuation<Data, Error>?
    private var writer: CheckedContinuation<Void, Error>?
    private var buffer = [UInt8](repeating: 0, count: 16_384)
    private var outgoing = Data()
    private var offset = 0

    init(_ channel: CBL2CAPChannel, onClose: @escaping @MainActor (BLEChannel) -> Void) {
        self.channel = channel
        self.onClose = onClose
        super.init()
    }

    func open() {
        for stream: Stream in [channel.inputStream, channel.outputStream] {
            stream.delegate = self
            stream.schedule(in: .main, forMode: .common)
            stream.open()
        }
    }

    func read() async throws -> Data {
        try await withTaskCancellationHandler {
            try Task.checkCancellation()
            if let failure { throw failure }
            if closed { return Data() }
            guard reader == nil else { throw CocoaError(.fileReadUnknown) }
            return try await withCheckedThrowingContinuation { continuation in
                reader = continuation
                receive()
            }
        } onCancel: { self.close() }
    }

    func write(_ data: Data) async throws {
        try await withTaskCancellationHandler {
            try Task.checkCancellation()
            if let failure { throw failure }
            guard !closed, writer == nil else { throw CocoaError(.fileWriteUnknown) }
            if data.isEmpty { return }
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                outgoing = data
                offset = 0
                writer = continuation
                send()
            }
        } onCancel: { self.close() }
    }

    func stream(_ stream: Stream, handle event: Stream.Event) {
        guard !closed else { return }
        if event.contains(.errorOccurred) {
            finish(stream.streamError ?? CocoaError(.fileReadUnknown))
        } else if event.contains(.endEncountered) {
            finish(nil)
        } else {
            if stream === channel.inputStream { receive() }
            if stream === channel.outputStream { send() }
        }
    }

    private func receive() {
        let input: InputStream = channel.inputStream
        guard let reader, input.hasBytesAvailable else { return }
        let count = input.read(&buffer, maxLength: buffer.count)
        if count > 0 {
            self.reader = nil
            reader.resume(returning: Data(buffer.prefix(count)))
        } else {
            finish(count == 0 ? nil : (input.streamError ?? CocoaError(.fileReadUnknown)))
        }
    }

    private func send() {
        guard let writer else { return }
        let output: OutputStream = channel.outputStream
        while offset < outgoing.count && output.hasSpaceAvailable {
            let count = outgoing.withUnsafeBytes { bytes -> Int in
                let start = bytes.bindMemory(to: UInt8.self).baseAddress!
                return output.write(start.advanced(by: offset), maxLength: bytes.count - offset)
            }
            if count < 0 {
                finish(output.streamError ?? CocoaError(.fileWriteUnknown))
                return
            }
            if count == 0 { return }
            offset += count
        }
        if offset == outgoing.count {
            outgoing = Data()
            self.writer = nil
            writer.resume()
        }
    }

    nonisolated func close() {
        Task { @MainActor in self.finish(CancellationError()) }
    }

    func finish(_ error: Error?) {
        guard !closed else { return }
        closed = true
        failure = error
        for stream: Stream in [channel.inputStream, channel.outputStream] {
            stream.delegate = nil
            stream.remove(from: .main, forMode: .common)
            stream.close()
        }
        if let error {
            reader?.resume(throwing: error)
        } else {
            reader?.resume(returning: Data())
        }
        writer?.resume(throwing: error ?? CocoaError(.fileWriteUnknown))
        reader = nil
        writer = nil
        outgoing = Data()
        onClose(self)
    }
}
