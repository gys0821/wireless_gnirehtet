import Foundation

/// One reader and one writer may be active at the same time. A read of
/// zero bytes signals EOF. Closing must wake pending reads and writes.
protocol PeerChannel: AnyObject, Sendable {
    func read() async throws -> Data
    func write(_ data: Data) async throws
    func close()
}

@MainActor
protocol RadioProvider: AnyObject {
    func start(log: @escaping @MainActor (String) -> Void,
               accept: @escaping @MainActor (PeerChannel) -> Void,
               failed: @escaping @MainActor (String) -> Void)
    func stop()
}
