import Foundation
import XCTest
@testable import WGNI

final class RelayTests: XCTestCase {
    private let udp = Data([0x45,0,0,28, 0,1,0,0, 64,17,0,0, 10,0,0,2, 8,8,8,8, 4,210,0,53, 0,8,0,0])

    func testUdpAndTcp() {
        XCTAssertTrue(PacketPolicy.allows(udp))
        var tcp = udp + Data(count: 12)
        tcp[3] = 40
        tcp[9] = 6
        tcp[32] = 0x50
        XCTAssertTrue(PacketPolicy.allows(tcp))
        tcp[32] = 0x60
        XCTAssertFalse(PacketPolicy.allows(tcp))
        for count in 0..<udp.count {
            XCTAssertFalse(PacketPolicy.allows(udp.prefix(count)))
        }
    }

    func testFilterBeforeGnirehtet() {
        for address: [UInt8] in [[127,0,0,1], [10,0,2,2], [10,0,0,2], [169,254,1,2], [224,0,0,1]] {
            var packet = udp
            packet.replaceSubrange(16..<20, with: address)
            XCTAssertFalse(PacketPolicy.allows(packet))
        }
        for (index, value): (Int, UInt8) in [(0,0x46),(6,0x20),(7,1),(9,1),(12,11),(25,9)] {
            var packet = udp
            packet[index] = value
            XCTAssertFalse(PacketPolicy.allows(packet))
        }
    }

    func testNoRelayForUnauthenticatedPeer() async {
        let channel = ClosedChannel()
        let session = RelaySession(channel: channel, code: "ABCDEFGHJKLMNPQR", transport: "IOS_AWARE") {
            XCTFail("Relay opened before authentication")
            return -1
        }
        do {
            try await session.run(connected: { XCTFail("Unexpected connection") }, update: { _ in })
            XCTFail("Missing handshake")
        } catch {}
    }
}

private final class ClosedChannel: PeerChannel {
    func read() async throws -> Data { Data() }
    func write(_ data: Data) async throws {}
    func close() {}
}
