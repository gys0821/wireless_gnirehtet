import DeviceDiscoveryUI
import Foundation
import Network
import SwiftUI
import UIKit
import WiFiAware

private let awareServiceName = "_wgni._tcp"
private let awarePort: NWEndpoint.Port = 31417

// The system publishes the pairing service while this sheet is open. Start the
// data listener only after the user has dismissed the sheet.
struct AwarePairingView: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        Group {
            if !WACapabilities.supportedFeatures.contains(.wifiAware) {
                Text("이 기기에서는 Wi-Fi Aware를 사용할 수 없습니다.")
            } else if let service = WAPublishableService.allServices[awareServiceName] {
                let provider: WAPublisherListener = .wifiAware(
                    .connecting(to: service, from: .userSpecifiedDevices)
                )
                if DDDevicePairingViewController.isSupported(provider) {
                    PairingController(provider: provider)
                } else {
                    Text("Wi-Fi Aware 페어링을 사용할 수 없습니다. Wi-Fi 설정과 앱 서명을 확인하세요.")
                }
            } else {
                Text("앱에 Wi-Fi Aware 서비스가 등록되지 않았습니다.")
            }
        }
        .safeAreaInset(edge: .bottom) {
            Button("닫기") { dismiss() }.padding()
        }
    }
}

private struct PairingController: UIViewControllerRepresentable {
    let provider: WAPublisherListener

    func makeUIViewController(context: Context) -> DDDevicePairingViewController {
        DDDevicePairingViewController(listenerProvider: provider, access: .permanent)
    }

    func updateUIViewController(_ controller: DDDevicePairingViewController, context: Context) {}
}

@MainActor
final class AwareProvider: RadioProvider {
    private var task: Task<Void, Never>?
    private var listener: NetworkListener<TCP>?
    private weak var active: AwarePeer?
    private var generation = 0

    func start(
        log: @escaping @MainActor (String) -> Void,
        accept: @escaping @MainActor (PeerChannel) -> Void,
        failed: @escaping @MainActor (String) -> Void
    ) {
        stop()
        guard WACapabilities.supportedFeatures.contains(.wifiAware) else {
            failed("이 기기에서는 Wi-Fi Aware를 사용할 수 없습니다.")
            return
        }
        guard let service = WAPublishableService.allServices[awareServiceName] else {
            failed("WiFiAwareServices 설정과 Wi-Fi Aware 게시 권한을 확인하세요.")
            return
        }
        let attempt = generation
        task = Task { @MainActor [weak self] in
            do {
                // There can be a short delay between dismissing the system UI
                // and the new device becoming available to Network.framework.
                for retry in 0...6 {
                    let devices = try await WAPairedDevice.allDevices.current()
                    guard self?.generation == attempt, !Task.isCancelled else { return }
                    if let devices, !devices.isEmpty { break }
                    guard retry < 6 else {
                        failed("먼저 Android와 Wi-Fi Aware 페어링을 완료하세요.")
                        return
                    }
                    try await Task.sleep(for: .milliseconds(500))
                }
                let server = try NetworkListener<TCP>(
                    for: .wifiAware(.connecting(to: service, from: .allPairedDevices)),
                    using: .parameters { TCP().noDelay(true) }
                        .wifiAware { $0.performanceMode = .bulk }
                        .localPort(awarePort)
                )
                self?.listener = server
                server.onStateUpdate { @MainActor [weak self] current, state in
                    guard self?.listener === current else { return }
                    switch state {
                    case .ready:
                        log("Wi-Fi Aware 연결 대기 중 · TCP \((current.port ?? awarePort).rawValue)")
                    case .waiting(let error):
                        log("Wi-Fi Aware 준비 대기 중 · \(error.localizedDescription)")
                    case .failed(let error):
                        self?.stop()
                        failed("Wi-Fi Aware 연결 대기 실패 · \(error.localizedDescription)")
                    default: break
                    }
                }
                try await server.run { @MainActor [weak self] connection in
                    guard let self, self.generation == attempt,
                          self.active?.isClosed != false else { return }
                    let peer = AwarePeer(connection)
                    self.active = peer
                    accept(peer)
                }
                guard self?.generation == attempt else { return }
                self?.stop()
                failed("Wi-Fi Aware 연결 대기가 종료되었습니다.")
            } catch {
                guard self?.generation == attempt, !Task.isCancelled else { return }
                self?.stop()
                failed("Wi-Fi Aware 시작 실패 · \(error.localizedDescription)")
            }
        }
    }

    func stop() {
        generation += 1
        listener = nil
        task?.cancel()
        task = nil
        active?.close()
        active = nil
    }

    deinit {
        task?.cancel()
        active?.close()
    }
}

// NetworkConnection<TCP> ties cancellation to the task performing I/O. Keep a
// handle per direction so a timeout can interrupt a blocked send and receive.
private final class AwarePeer: PeerChannel, @unchecked Sendable {
    private let lock = NSLock()
    private var connection: NetworkConnection<TCP>?
    private var reading: Task<(Data, Bool), Error>?
    private var writing: Task<Void, Error>?
    private var eof = false

    init(_ connection: NetworkConnection<TCP>) {
        self.connection = connection
    }

    var isClosed: Bool { lock.withLock { connection == nil } }

    func read() async throws -> Data {
        let operation = try lock.withLock { () -> Task<(Data, Bool), Error>? in
            guard let connection, !eof else { return nil }
            guard reading == nil else { throw POSIXError(.EALREADY) }
            let job = Task<(Data, Bool), Error> {
                let message = try await connection.receive(atLeast: 1, atMost: 64 * 1024)
                return (message.content, message.metadata.endOfStream)
            }
            reading = job
            return job
        }
        guard let operation else { return Data() }
        defer { lock.withLock { reading = nil } }
        let (bytes, end) = try await withTaskCancellationHandler {
            try await operation.value
        } onCancel: {
            operation.cancel()
        }
        // TCP may return payload and FIN together. Deliver the payload first.
        if end { lock.withLock { eof = true } }
        return bytes
    }

    func write(_ data: Data) async throws {
        let operation = try lock.withLock { () -> Task<Void, Error> in
            guard let connection else { throw POSIXError(.ENOTCONN) }
            guard writing == nil else { throw POSIXError(.EALREADY) }
            let job = Task { try await connection.send(data) }
            writing = job
            return job
        }
        defer { lock.withLock { writing = nil } }
        try await withTaskCancellationHandler {
            try await operation.value
        } onCancel: {
            operation.cancel()
        }
    }

    func close() {
        let jobs = lock.withLock {
            connection = nil
            return (reading, writing)
        }
        jobs.0?.cancel()
        jobs.1?.cancel()
    }
}
