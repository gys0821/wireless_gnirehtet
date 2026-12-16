import Foundation
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

enum RelayError: LocalizedError {
    case unavailable, closed, invalidFrame, timeout

    var errorDescription: String? {
        switch self {
        case .unavailable: return "gnirehtet 릴레이를 열 수 없습니다."
        case .closed: return "gnirehtet 릴레이 연결이 끊겼습니다."
        case .invalidFrame: return "릴레이에서 올바르지 않은 IPv4 패킷을 받았습니다."
        case .timeout: return "상대 기기의 응답 시간이 초과되었습니다."
        }
    }
}

// AF_UNIX socketpair owned by the Swift app and gnirehtet. Use separate
// dispatch queues so a blocking read never holds up writes or Swift tasks.
// shutdown wakes both queues. Only release the fd once all operations exit.
final class SocketChannel: PeerChannel, @unchecked Sendable {
    private let fd: Int32
    private let reader = DispatchQueue(label: "wgni.socket.read")
    private let writer = DispatchQueue(label: "wgni.socket.write")
    private let lock = NSLock()
    private var closed = false

    init(fd: Int32) throws {
        guard fd >= 0 else { throw RelayError.unavailable }
        self.fd = fd
    }

    deinit {
        #if canImport(Darwin)
        Darwin.close(fd)
        #else
        Glibc.close(fd)
        #endif
    }

    func close() {
        lock.withLock {
            guard !closed else { return }
            closed = true
            _ = shutdown(fd, Int32(SHUT_RDWR))
        }
    }

    func read() async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            reader.async { [self] in
                var data = Data(count: 16_384)
                while true {
                    let n = data.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
                    if n < 0 && errno == EINTR { continue }
                    if n < 0 { continuation.resume(throwing: RelayError.closed) }
                    else {
                        data.count = n
                        continuation.resume(returning: data)
                    }
                    return
                }
            }
        }
    }

    func write(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            writer.async { [self] in
                do {
                    try data.withUnsafeBytes { buffer in
                        var position = 0
                        while position < buffer.count {
                            #if os(Linux)
                            let flags = Int32(MSG_NOSIGNAL)
                            #else
                            let flags: Int32 = 0 // Rust sets SO_NOSIGPIPE on both socketpair fds.
                            #endif
                            let n = send(fd, buffer.baseAddress!.advanced(by: position),
                                         buffer.count - position, flags)
                            if n < 0 && errno == EINTR { continue }
                            guard n > 0 else { throw RelayError.closed }
                            position += n
                        }
                    }
                    continuation.resume()
                } catch { continuation.resume(throwing: error) }
            }
        }
    }
}

// Apply Android Frames.allowed independently of anything the peer claims.
// The only permitted source is the WGNI TUN. The legacy 10.0.2.2 destination
// would be rewritten by gnirehtet to the provider's loopback.
enum PacketPolicy {
    static func allows(_ packet: Data) -> Bool {
        packet.withUnsafeBytes { buffer in
            let b = buffer.bindMemory(to: UInt8.self)
            func word(_ i: Int) -> Int { Int(b[i]) * 256 + Int(b[i + 1]) }
            guard b.count >= 20, b[0] == 0x45, word(2) == b.count, word(6) & 0x3fff == 0,
                  word(12) == 0x0a00, word(14) == 2,
                  (1...223).contains(b[16]), b[16] != 127, word(16) != 0xa9fe,
                  !(word(16) == 0x0a00 && (word(18) == 2 || word(18) == 0x0202))
            else { return false }
            switch b[9] {
            case 6:
                guard b.count >= 40 else { return false }
                let length = Int(b[32] >> 4) * 4
                return length >= 20 && 20 + length <= b.count
            case 17:
                return b.count >= 28 && word(24) == b.count - 20
            default: return false
            }
        }
    }
}

struct TransferStats: Sendable {
    var toInternet: Int64 = 0
    var toAndroid: Int64 = 0
    var filtered = 0
}

/// Exactly one authenticated client per window. No relay endpoint exists
/// until mutual proof and the window ACK both succeed.
actor RelaySession {
    private let channel: PeerChannel
    private let wire: ProviderWire
    private let openRelay: @Sendable () -> Int32
    private var relay: SocketChannel?
    private var pending = Data()
    private var lastResponse = ContinuousClock.now
    private var active = false
    private var stats = TransferStats()

    init(channel: PeerChannel, code: String, transport: String, openRelay: @escaping @Sendable () -> Int32) {
        self.channel = channel
        self.wire = ProviderWire(channel: channel, code: code, transport: transport)
        self.openRelay = openRelay
    }

    func run(connected: @escaping @Sendable () async -> Void,
             update: @escaping @Sendable (TransferStats) async -> Void) async throws {
        try await withTaskCancellationHandler {
            try await withThrowingTaskGroup(of: Void.self) { group in
                defer {
                    group.cancelAll()
                    terminate()
                }
                group.addTask { try await self.watchdog() }
                group.addTask { try await self.startRelay() }
                // Only the handshake can return normally in this phase.
                _ = try await group.next()
                try Task.checkCancellation()
                await connected()
                group.addTask { try await self.upstream() }
                group.addTask { try await self.downstream() }
                group.addTask { try await self.heartbeat(update: update) }
                // Both STOP and the first failing pump terminate the session.
                _ = try await group.next()
            }
        } onCancel: { Task { await self.terminate() } }
    }

    func stop() async {
        if active {
            // Bound the courtesy STOP even when the radio has stopped draining.
            let cutoff = Task {
                try await Task.sleep(for: .milliseconds(300))
                terminate()
            }
            try? await wire.send(Data([3]))
            cutoff.cancel()
        }
        terminate()
    }

    private func terminate() {
        active = false
        channel.close()
        relay?.close()
    }

    private func startRelay() async throws {
        try await wire.handshake()
        try Task.checkCancellation()
        let local = try SocketChannel(fd: openRelay())
        relay = local
        let id = try await readExactly(4, from: local)
        try await wire.send(id)
        lastResponse = .now
        active = true
    }

    private func upstream() async throws {
        guard let relay else { throw RelayError.unavailable }
        while true {
            let packet = try await wire.next()
            lastResponse = .now
            switch packet.first {
            case 1: try await wire.send(Data([2]))
            case 2: continue
            case 3: return
            default:
                guard PacketPolicy.allows(packet) else {
                    stats.filtered += 1
                    continue
                }
                try await relay.write(packet)
                stats.toInternet += Int64(packet.count)
            }
        }
    }

    private func readExactly(_ count: Int, from local: SocketChannel) async throws -> Data {
        while pending.count < count {
            let bytes = try await local.read()
            guard !bytes.isEmpty else { throw RelayError.closed }
            pending.append(bytes)
        }
        let data = pending.prefix(count)
        pending.removeFirst(count)
        return data
    }

    private func downstream() async throws {
        guard let relay else { throw RelayError.unavailable }
        while true {
            let head = try await readExactly(4, from: relay)
            let i = head.startIndex
            let size = Int(head[i + 2]) * 256 + Int(head[i + 3])
            guard head.first == 0x45, size >= 20 else { throw RelayError.invalidFrame }
            let rest = try await readExactly(size - 4, from: relay)
            try await wire.send(head + rest)
            stats.toAndroid += Int64(size)
        }
    }

    private func watchdog() async throws {
        while true {
            try await Task.sleep(for: .seconds(1))
            if lastResponse.duration(to: .now) >= .seconds(active ? 50 : 20) {
                throw RelayError.timeout
            }
        }
    }

    private func heartbeat(update: @escaping @Sendable (TransferStats) async -> Void) async throws {
        var lastPing = ContinuousClock.now
        while true {
            try await Task.sleep(for: .seconds(1))
            guard active else { continue }
            await update(stats)
            if lastResponse.duration(to: .now) >= .seconds(20),
               lastPing.duration(to: .now) >= .seconds(10) {
                try await wire.send(Data([1]))
                lastPing = .now
            }
        }
    }
}
