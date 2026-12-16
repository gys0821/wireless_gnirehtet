import Combine
import Foundation
import SwiftUI
import UIKit
import Network

@main
struct WGNIApp: App {
    var body: some Scene {
        WindowGroup { ProviderScreen() }
    }
}

private enum Radio: String, CaseIterable, Identifiable {
    case ble = "IOS_BLE"
    #if !WGNI_BLE_ONLY
    case aware = "IOS_AWARE"
    #endif

    var id: String { rawValue }
    var title: String { self == .ble ? "Bluetooth LE" : "Wi-Fi Aware" }
}

@MainActor
private final class Sharing: ObservableObject {
    enum Phase { case idle, waiting, authenticating, active, stopping }

    @Published var radio = Radio.ble
    @Published var minutes = 0
    @Published private(set) var code = Sharing.generate()
    @Published private(set) var phase = Phase.idle
    @Published private(set) var status = "공유 준비 완료"
    @Published private(set) var network = "경로 확인 중"
    @Published private(set) var stats = TransferStats()
    @Published private(set) var deadline: Date?
    @Published private(set) var history: [String] = []
    private let monitor = NWPathMonitor()
    private var provider: RadioProvider?
    private var session: RelaySession?
    private var pump: Task<Void, Never>?
    private var timer: Task<Void, Never>?
    private var version = 0

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let route: String
            if path.status != .satisfied { route = "인터넷 경로 없음" }
            else if path.usesInterfaceType(.cellular) { route = "셀룰러" }
            else if path.usesInterfaceType(.wifi) { route = "Wi-Fi" }
            else { route = "기타 네트워크" }
            Task { @MainActor in self?.network = route }
        }
        monitor.start(queue: DispatchQueue(label: "wgni.path"))
    }

    deinit { monitor.cancel() }

    private static func generate() -> String {
        let alphabet = Array("ABCDEFGHJKLMNPQRSTUVWXYZ23456789")
        var rng = SystemRandomNumberGenerator()
        return String((0..<16).map { _ in alphabet.randomElement(using: &rng)! })
    }

    var formattedCode: String {
        let chars = Array(code)
        return stride(from: 0, to: 16, by: 4).map { String(chars[$0..<($0 + 4)]) }.joined(separator: " ")
    }

    func renew() {
        guard phase == .idle else { return }
        code = Self.generate()
    }

    private func report(_ event: String) {
        status = event
        history.insert(Date().formatted(date: .omitted, time: .standard) + "  " + event, at: 0)
        if history.count > 8 { history.removeLast() }
    }

    func start() {
        guard phase == .idle else { return }
        let radioProvider: RadioProvider
        switch radio {
        case .ble: radioProvider = BLEProvider(serviceID: ProviderWire.serviceID(code: code))
        #if !WGNI_BLE_ONLY
        case .aware: radioProvider = AwareProvider()
        #endif
        }
        version += 1
        let attempt = version
        provider = radioProvider
        phase = .waiting
        stats = TransferStats()
        UIApplication.shared.isIdleTimerDisabled = true
        report("\(radio.title) 준비 중")
        if minutes > 0 {
            let seconds = minutes * 60
            deadline = Date().addingTimeInterval(Double(seconds))
            timer = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(seconds)) }
                catch { return }
                if self?.version == attempt { self?.stop("공유 시간이 끝났습니다.") }
            }
        }
        radioProvider.start(log: { [weak self] message in
            if self?.version == attempt && self?.phase == .waiting { self?.report(message) }
        }, accept: { [weak self] channel in
            guard let self, self.version == attempt, self.phase == .waiting else {
                channel.close()
                return
            }
            self.accept(channel)
        }, failed: { [weak self] message in
            if self?.version == attempt { self?.finish(message) }
        })
    }

    private func accept(_ channel: PeerChannel) {
        phase = .authenticating
        report("Android 인증 중")
        let link = RelaySession(channel: channel, code: code, transport: radio.rawValue,
                                openRelay: { wgni_relay_open() })
        session = link
        pump = Task { [weak self] in
            do {
                try await link.run(connected: { [weak self] in
                    await self?.connected(link)
                }, update: { [weak self] stats in
                    await self?.update(link, stats)
                })
                guard let self, self.session === link, self.phase != .stopping else { return }
                self.finish("Android에서 연결을 종료했습니다.")
            } catch {
                guard let self, self.session === link, self.phase != .stopping else { return }
                self.finish(error.localizedDescription)
            }
        }
    }

    private func connected(_ link: RelaySession) {
        guard session === link, phase == .authenticating else { return }
        phase = .active
        report("Android 연결됨 · gnirehtet 실행 중")
    }

    private func update(_ link: RelaySession, _ totals: TransferStats) {
        if session === link { stats = totals }
    }

    func stop(_ message: String = "공유를 종료했습니다.") {
        guard phase != .idle, phase != .stopping else { return }
        phase = .stopping
        guard let link = session else { finish(message); return }
        Task { [weak self] in
            await link.stop()
            if self?.session === link { self?.finish(message) }
        }
    }

    private func finish(_ message: String) {
        version += 1
        timer?.cancel()
        timer = nil
        deadline = nil
        pump?.cancel()
        pump = nil
        session = nil
        provider?.stop()
        provider = nil
        UIApplication.shared.isIdleTimerDisabled = false
        phase = .idle
        renew()
        report(message)
    }
}

@MainActor
private struct ProviderScreen: View {
    @StateObject private var model = Sharing()
    @State private var pairing = false
    @Environment(\.scenePhase) private var scene

    private var idle: Bool { model.phase == .idle }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Label(model.status, systemImage: model.phase == .active
                          ? "checkmark.circle.fill" : "antenna.radiowaves.left.and.right")
                        .font(.headline)
                        .foregroundStyle(model.phase == .active ? Color.green : Color.primary)
                    LabeledContent("iPhone 기본 경로", value: model.network)
                    if model.phase == .active {
                        LabeledContent("Android → 인터넷", value: bytes(model.stats.toInternet))
                        LabeledContent("인터넷 → Android", value: bytes(model.stats.toAndroid))
                        if model.stats.filtered > 0 {
                            LabeledContent("차단한 패킷", value: String(model.stats.filtered))
                        }
                    }
                } header: {
                    Text("인터넷 제공 · iPhone → Android")
                } footer: {
                    Text("공유 중에는 화면을 열어 두세요. 잠금이나 앱 전환 시 iOS가 전송을 중단할 수 있습니다.")
                }

                Section("무선 통신 방식") {
                    #if WGNI_BLE_ONLY
                    Text("Bluetooth LE")
                    bleInstructions
                    #else
                    Picker("통신 방식", selection: $model.radio) {
                        ForEach(Radio.allCases) { radio in Text(radio.title).tag(radio) }
                    }.pickerStyle(.segmented).disabled(!idle)
                    if model.radio == .aware {
                        Text("처음에는 Android에 아래 코드를 입력한 뒤, 여기서 페어링 화면을 열고 Android에서 연결을 누르세요. PIN 인증을 마치면 이 화면으로 돌아와 공유를 시작하세요.")
                            .font(.subheadline)
                        Button("Wi-Fi Aware 페어링") { pairing = true }.disabled(!idle)
                    } else {
                        bleInstructions
                    }
                    #endif
                }

                if model.phase != .active {
                    Section("일회용 공유 코드") {
                        HStack {
                            Text(scene == .active ? model.formattedCode : "•••• •••• •••• ••••")
                                .font(.system(.title2, design: .monospaced).weight(.semibold))
                                .minimumScaleFactor(0.55).lineLimit(1).privacySensitive()
                            Spacer()
                            if idle {
                                Button { model.renew() } label: {
                                    Image(systemName: "arrow.clockwise")
                                }.accessibilityLabel("새 코드 만들기")
                            }
                        }
                    }
                }

                Section {
                    if idle {
                        Picker("공유 시간", selection: $model.minutes) {
                            Text("제한 없음").tag(0)
                            ForEach([15, 30, 60, 120], id: \.self) { value in
                                Text("\(value)분").tag(value)
                            }
                        }
                    } else if let end = model.deadline {
                        LabeledContent("남은 시간") { Text(end, style: .timer).monospacedDigit() }
                    }
                    Button {
                        if idle { model.start() } else { model.stop() }
                    } label: {
                        Label(idle ? "공유 시작" : "공유 종료", systemImage: idle ? "play.fill" : "stop.fill")
                            .frame(maxWidth: .infinity).font(.headline)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    .tint(idle ? Color.blue : Color.red)
                    .disabled(model.phase == .stopping)
                } footer: {
                    Text("연결된 기기가 이 iPhone의 데이터와 접근 가능한 사설망을 사용합니다. 신뢰하는 기기에만 코드를 알려 주세요. 모바일 데이터 요금이 발생할 수 있습니다.")
                }
                if !model.history.isEmpty {
                    Section("최근 상태") {
                        ForEach(model.history.indices, id: \.self) { index in
                            Text(model.history[index]).font(.footnote.monospacedDigit())
                        }
                    }
                }
            }
            .navigationTitle("WGNI")
            #if !WGNI_BLE_ONLY
            .sheet(isPresented: $pairing) { AwarePairingView() }
            #endif
        }
    }

    private var bleInstructions: some View {
        Text("먼저 공유를 시작하세요. Android의 수신 모드에서 ‘iPhone · 블루투스 LE’를 선택한 뒤 일회용 코드를 입력하세요.")
            .font(.subheadline)
    }

    private func bytes(_ count: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: count, countStyle: .file)
    }
}
