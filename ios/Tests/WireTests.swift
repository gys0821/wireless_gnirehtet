import Foundation
import XCTest
@testable import WGNI

/// Known answers computed independently with HMAC-SHA256 and AES-256-GCM.
/// The Android receiver uses the same domain names, reversed proofs and keys.
final class WireTests: XCTestCase {
    private let code = "ABCDEFGHJKLMNPQR"
    private let a = Data("WGB2A".utf8) + Data(0..<32)
    private let b = Data("WGB2B".utf8) + Data(32..<64)
    private let proof = hex("32da4b21fbfa44d2d1918a4d08b4f587af10e65d7cdb8c24ebf391d58dfab3fe")
    private let ack = hex("0001bb46f9b9d4790e9fb7ff47fe3ea782d697")

    private func wire(_ peer: Transcript, transport: String = "IOS_BLE") -> ProviderWire {
        ProviderWire(channel: peer, code: code, transport: transport) { count in
            count == 32 ? Data(0..<32) : Data(64..<72)
        }
    }

    func testBleFragmentsAndPacketBoundaries() async throws {
        XCTAssertEqual(ProviderWire.serviceID(code: code).uuidString.lowercased(),
                       "05ad9948-e914-89e9-97d4-f142d47a3ebe")
        // Record 1 contains PING and the start of a UDP packet. Record 2
        // contains the rest, followed by STOP. Every read yields just one byte.
        let first = hex("0004d0ac7abe1f313345295b76136a34951aa369fa57")
        let last = hex("001ae6e5d9babb15fe42fd8f56db4f7186cce6fd95d26b5219a82468291fc7d4327da4c969e9c31b0a0cf234")
        let peer = Transcript(b + proof + ack + first + last, chunk: 1)
        let wire = wire(peer)
        try await wire.handshake()
        try await wire.send(Data(count: 4))
        let ping = try await wire.next()
        XCTAssertEqual(ping, Data([1]))
        try await wire.send(Data([2]))
        let packet = try await wire.next()
        XCTAssertEqual(packet.startIndex, 0)
        XCTAssertEqual(packet, hex("4500001c00010000401100000a0000020808080804d2003500080000"))
        let stop = try await wire.next()
        XCTAssertEqual(stop, Data([3]))
        let sent = await peer.writes
        XCTAssertEqual(sent, [
            a, hex("ff41c023f2dd98e770d948b665c06f1196c651a51e31fefa66a7a0163236c141"),
            hex("000c4135af27c391dbb395ed5f6327dd229ac18562c37d7be46a29ad7c63"),
            hex("0004d757123b6fc7a272f46b431977630be19c3a79cd"),
            hex("0001bfc08f1fb8c3f92e7b07230a311da487c1")
        ])
    }

    func testAwareCoalescedHandshake() async throws {
        let reply = hex("11a3f3609bad4fb8e125859c4b9b4a87f2dbe0dda89a64c4b228158477ebe2f2")
        let accepted = hex("0001b3d0beaf92da191aea5791ae025760ad12")
        let peer = Transcript(b + reply + accepted)
        let wire = wire(peer, transport: "IOS_AWARE")
        try await wire.handshake()
        try await wire.send(Data(count: 4))
        let sent = await peer.writes
        XCTAssertEqual(sent, [
            a, hex("b7f6cf085e1a7b0d879a865bac93cfe30ef51fc183dc626ee57d97aa41d002c5"),
            hex("000c87dfd2cb6be4e04a1b43b4f12ea6b6b694c1076f843cd8b6adfabaee"),
            hex("000470a5c6a221d24e0745379bd709584aa5a03ff834")
        ])
    }

    func testRejectsWrongRoleTransportAndCorruption() async {
        var corrupt = ack
        corrupt[corrupt.count - 1] ^= 1
        let reply = b + proof
        let invalid: [(Data, String)] = [
            (a + proof + ack, "IOS_BLE"),
            (reply + ack, "IOS_AWARE"),
            (reply + corrupt, "IOS_BLE"),
            (reply + Data(ack.dropLast()), "IOS_BLE")
        ]
        for (input, transport) in invalid {
            let wire = wire(Transcript(input), transport: transport)
            do {
                try await wire.handshake()
                XCTFail("Accepted an invalid handshake")
            } catch {}
        }
    }

    func testInvalidRecordsAndPacketLengthsAbortBothDirections() async throws {
        let shortIP = hex("000494e97ab417057eb744699cca191a0b975890974e")
        for invalid in [ack, hex("0000"), hex("4001"), shortIP] {
            let peer = Transcript(b + proof + ack + invalid)
            let wire = wire(peer)
            try await wire.handshake()
            do {
                _ = try await wire.next()
                XCTFail("Accepted replay, invalid length or invalid packet")
            } catch {}
            do {
                try await wire.send(Data([1]))
                XCTFail("Writer survived a fatal protocol error")
            } catch {}
        }
    }

    func testHeartbeatCannotSplitPacketAcrossSuspendedWrites() async throws {
        let peer = Transcript(b + proof + ack)
        let wire = wire(peer)
        try await wire.handshake()
        async let packet: Void = wire.send(Data(count: 32_770))
        async let ping: Void = wire.send(Data([1]))
        _ = try await (packet, ping)
        let writes = await peer.writes
        let sizes = writes.dropFirst(3).map { $0.count - 18 }
        XCTAssertTrue(sizes == [1, 16_384, 16_384, 2] || sizes == [16_384, 16_384, 2, 1])
        let overlapped = await peer.overlapped
        XCTAssertFalse(overlapped)
    }
}

private actor Transcript: PeerChannel {
    private var input: Data
    private let chunk: Int
    private var writing = false
    private(set) var overlapped = false
    private(set) var writes: [Data] = []

    init(_ input: Data, chunk: Int = .max) {
        self.input = input
        self.chunk = chunk
    }

    func read() async throws -> Data {
        let result = input.prefix(chunk)
        input.removeFirst(result.count)
        return result
    }

    func write(_ data: Data) async throws {
        if writing { overlapped = true }
        writing = true
        await Task.yield()
        writes.append(data)
        writing = false
    }

    nonisolated func close() {}
}

private func hex(_ string: String) -> Data {
    var bytes = Data()
    var rest = string[...]
    while !rest.isEmpty {
        bytes.append(UInt8(rest.prefix(2), radix: 16)!)
        rest.removeFirst(2)
    }
    return bytes
}
