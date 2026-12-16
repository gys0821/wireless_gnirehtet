import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// The provider end of Android's BluetoothProtocol, Transfer and PeerWire.
/// Both iOS transports use WGB2 authentication and the single-link WG01 session.
actor ProviderWire {
    private typealias MAC = HMAC<SHA256>
    private static let maxRecord = 16_384
    private static let tagSize = 16

    private enum Failure: LocalizedError {
        case authentication, invalidRecord, invalidFrame, closed

        var errorDescription: String? {
            switch self {
            case .authentication: return "기기 인증에 실패했습니다. 연결 방식과 공유 코드를 확인하세요."
            case .invalidRecord: return "암호화된 데이터 검증에 실패했습니다."
            case .invalidFrame: return "상대 기기가 잘못된 패킷이나 제어 신호를 보냈습니다."
            case .closed: return "기기 간 연결이 종료되었습니다."
            }
        }
    }

    private struct Keys {
        let sending: SymmetricKey
        let receiving: SymmetricKey
    }

    private let channel: PeerChannel
    private let secret: SymmetricKey
    private let domain: String
    private let challenge: Data
    private let window: Data
    private var started = false
    private var keys: Keys?
    private var sent: UInt64 = 0
    private var received: UInt64 = 0
    private var raw = Data()
    private var clear = Data()
    private var writing = false
    private var writers: [CheckedContinuation<Void, Never>] = []

    // Inject deterministic bytes only in the protocol interoperability tests.
    init(channel: PeerChannel, code: String, transport: String,
         randomBytes: (Int) -> Data = { count in
             Data((0..<count).map { _ in UInt8.random(in: .min ... .max) })
         }) {
        self.channel = channel
        secret = SymmetricKey(data: Data(code.utf8))
        domain = "WGB2/\(transport)/once/"
        challenge = randomBytes(32)
        window = randomBytes(8)
    }

    static func serviceID(code: String) -> UUID {
        let key = SymmetricKey(data: Data(code.utf8))
        let label = Data("WGB2/IOS_BLE/once/service/".utf8)
        var b = Array(MAC.authenticationCode(for: label, using: key).prefix(16))
        b[6] = (b[6] & 0x0f) | 0x80
        b[8] = (b[8] & 0x3f) | 0x80
        return UUID(uuid: (b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
                           b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]))
    }

    func handshake() async throws {
        guard !started else { throw Failure.closed }
        started = true
        do {
            try Task.checkCancellation()
            let local = Data("WGB2A".utf8) + challenge
            try await channel.write(local)
            let remote = try await readRaw(37)
            guard remote.starts(with: "WGB2B".utf8) else { throw Failure.authentication }

            // Each endpoint puts its own hello first in its proof.
            let prefix = Data((domain + "proof/").utf8)
            let proof = MAC.authenticationCode(for: prefix + local + remote, using: secret)
            try await channel.write(Data(proof))
            let reply = try await readRaw(32)
            guard MAC.isValidAuthenticationCode(reply, authenticating: prefix + remote + local,
                                                using: secret) else { throw Failure.authentication }

            let salt = local + remote
            func key(_ direction: String) -> SymmetricKey {
                HKDF<SHA256>.deriveKey(inputKeyMaterial: secret, salt: salt,
                                      info: Data((domain + "AES-256-GCM/" + direction).utf8),
                                      outputByteCount: 32)
            }
            let session = Keys(sending: key("A-to-B"), receiving: key("B-to-A"))
            try await writeRecords(Data("WG01".utf8) + window, key: session.sending)
            let ack = try await readClear(1, key: session.receiving)
            guard ack.first == 1 else { throw Failure.invalidFrame }
            // Only now may the caller open gnirehtet and forward its 4-byte ID.
            keys = session
        } catch {
            abort()
            throw error
        }
    }

    /// Keep all records of an IP packet together. Actor isolation alone would
    /// let a heartbeat overtake a suspended channel write halfway through it.
    func send(_ data: Data) async throws {
        if writing {
            await withCheckedContinuation { writers.append($0) }
        }
        writing = true
        defer {
            if writers.isEmpty { writing = false }
            else { writers.removeFirst().resume() }
        }
        guard let keys else { throw Failure.closed }
        do {
            try await writeRecords(data, key: keys.sending)
        } catch {
            abort()
            throw error
        }
    }

    /// A single consumer calls next(). Controls are meaningful only at packet
    /// boundaries. Packet and record boundaries need not line up.
    func next() async throws -> Data {
        guard let keys else { throw Failure.closed }
        do {
            try Task.checkCancellation()
            let start = try await readClear(1, key: keys.receiving)
            let first = start[start.startIndex]
            if (1...3).contains(first) { return start }
            guard (0x45...0x4f).contains(first) else { throw Failure.invalidFrame }
            let header = try await readClear(3, key: keys.receiving)
            let count = header.suffix(2).wireLength
            guard count >= Int(first & 15) * 4 else { throw Failure.invalidFrame }
            let tail = try await readClear(count - 4, key: keys.receiving)
            return start + header + tail
        } catch {
            abort()
            throw error
        }
    }

    // Never resume a failed stream or retry a partially transmitted record.
    private func abort() {
        keys = nil
        channel.close()
    }

    private func readRaw(_ count: Int) async throws -> Data {
        while raw.count < count {
            try Task.checkCancellation()
            let chunk = try await channel.read()
            guard !chunk.isEmpty else { throw Failure.closed }
            raw.append(chunk)
        }
        return raw.takePrefix(count)
    }

    private func readClear(_ count: Int, key: SymmetricKey) async throws -> Data {
        while clear.count < count {
            let length = try await readRaw(2)
            let size = length.wireLength
            guard (1...Self.maxRecord).contains(size) else { throw Failure.invalidRecord }
            let payload = try await readRaw(size + Self.tagSize)
            let (nonce, aad) = try parameters(sequence: received, length: length)
            let box = try AES.GCM.SealedBox(nonce: nonce, ciphertext: payload.prefix(size),
                                            tag: payload.suffix(Self.tagSize))
            do {
                clear.append(try AES.GCM.open(box, using: key, authenticating: aad))
            } catch {
                throw Failure.invalidRecord
            }
            received += 1
        }
        return clear.takePrefix(count)
    }

    private func writeRecords(_ data: Data, key: SymmetricKey) async throws {
        var remaining = data
        while !remaining.isEmpty {
            try Task.checkCancellation()
            let chunk = remaining.prefix(Self.maxRecord)
            let length = withUnsafeBytes(of: UInt16(chunk.count).bigEndian) { Data($0) }
            let (nonce, aad) = try parameters(sequence: sent, length: length)
            let box = try AES.GCM.seal(chunk, using: key, nonce: nonce, authenticating: aad)
            sent += 1
            try await channel.write(length + box.ciphertext + box.tag)
            remaining.removeFirst(chunk.count)
        }
    }

    // Only the two-byte big-endian size, ciphertext and 16-byte tag travel on
    // the link. Each direction has its own key and implicit sequence counter.
    private func parameters(sequence: UInt64, length: Data) throws -> (AES.GCM.Nonce, Data) {
        guard sequence < 1 << 32 else { throw Failure.invalidRecord }
        var iv = Data(repeating: 0, count: 4)
        withUnsafeBytes(of: sequence.bigEndian) { iv.append(contentsOf: $0) }
        return (try AES.GCM.Nonce(data: iv), iv + length)
    }
}

private extension Data {
    var wireLength: Int { Int(self[startIndex]) << 8 | Int(self[startIndex + 1]) }

    mutating func takePrefix(_ count: Int) -> Data {
        // Slices can start at a nonzero index. The relay parses from byte 0.
        let result = Data(prefix(count))
        removeFirst(count)
        return result
    }
}
