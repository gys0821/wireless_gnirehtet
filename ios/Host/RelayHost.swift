// The real Android receiver uses the same WGB2 proofs and records over a
// radio socket. Only this host test substitutes a loopback byte stream.
import Foundation
import CRelay
@testable import WGNI
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

@main
struct RelayHost {
    static func main() async throws {
        guard CommandLine.arguments.count == 2,
              ["IOS_BLE", "IOS_AWARE"].contains(CommandLine.arguments[1]) else {
            throw POSIXError(.EINVAL)
        }
        #if os(Linux)
        let type = Int32(SOCK_STREAM.rawValue)
        #else
        let type = SOCK_STREAM
        #endif
        let listener = socket(AF_INET, type, 0)
        guard listener >= 0 else { throw POSIXError(.EIO) }
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        var size = socklen_t(MemoryLayout<sockaddr_in>.size)
        let bound = withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { addr in
                bind(listener, addr, size) == 0 && listen(listener, 1) == 0 &&
                    getsockname(listener, addr, &size) == 0
            }
        }
        guard bound else { throw POSIXError(.EADDRNOTAVAIL) }
        print(UInt16(bigEndian: address.sin_port))
        fflush(stdout)
        let fd = accept(listener, nil, nil)
        close(listener)
        let peer = try SocketChannel(fd: fd)
        let session = RelaySession(channel: peer, code: "ABCDEFGHJKLMNPQR",
                                   transport: CommandLine.arguments[1], openRelay: { wgni_relay_open() })
        try await session.run(connected: {}, update: { _ in })
    }
}
