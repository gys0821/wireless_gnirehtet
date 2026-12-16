# iPhone → Android 인터넷 공유 가능성 검토

> 아래 내용은 구현 전의 설계 검토 기록이다. 이 브랜치에 일반 BLE와 Wi-Fi Aware 및 내장 gnirehtet 구현을 추가했다. 현재의 지원 조건, 설치와 검증 방법은 [실기기 시험 안내](../ios/README.ko.md)를 참고한다.

**일반 Bluetooth LE의 L2CAP CoC로 먼저 인터넷 전달을 검증하고, Wi-Fi Aware는 지원 기기에서 별도로 연결을 검증한다.** 두 앱 모두 연결 절차를 바꿔야 한다. iPhone에서 화면을 잠근 채 장시간 공유할 수 있는지는 두 방식 모두 실기기 시험이 필요하다.

검토 기준은 원격 `main`의 `20d59ba`와 `test/bluetooth-0.5.0`의 `16eeb39`다. Bluetooth 브랜치가 `main`을 포함하고 9개 커밋 앞서므로 여기서 `feature/ios-provider`를 분기했다. 기존 Android 단위 테스트(`:aware:testDebugUnitTest`) 407개가 통과했다. 이 검토 시점에는 iOS 앱 구현과 두 플랫폼 간 실기기 시험을 진행하기 전이었다.

| 방식 | 판단 | 먼저 확인할 조건 |
| --- | --- | --- |
| Wi-Fi Aware | 조건부 가능. 처리량이 중요한 경우 우선 검토할 후보 | 양쪽의 NAN 페어링, 암호화된 데이터 경로, TCP 송수신이 모두 성공해야 한다. |
| Bluetooth Classic | 현재 방식의 이식은 어렵다. | 일반 iOS 앱에는 Android의 임의 서비스 UUID 기반 SDP 검색 및 RFCOMM 소켓과 대응하는 공개 API가 없다. |
| Bluetooth LE Coded | 현재 장거리 모드의 호환을 보장할 수 없다. | iOS 앱에서 확장 광고의 내용과 송수신 물리 계층을 현재 코드가 요구하는 대로 지정하고 확인하기 어렵다. |
| 일반 Bluetooth LE + L2CAP CoC | 양쪽에 공개 스트림 API가 있어 첫 시제품에 적합하다. | 동적 채널 번호 교환, 장시간 양방향 전송, 지연과 처리량, Android 앱의 온라인 인식을 확인한다. |

## 두 방식에 공통인 인터넷 전달 경로

Android 앱의 트래픽 → Android WGNI의 VPN/TUN → 인증된 기기 간 스트림 → iPhone WGNI의 릴레이 → iPhone의 인터넷 연결

- **Android 수신기 B**는 [LinkService의 VPN 설정](../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt#L483-L493)과 [TunnelSession](../android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt)을 재사용한다. 사용자가 VPN을 승인하면 IPv4 기본 경로와 선택한 DNS를 적용한다. 기존대로 IPv4 TCP·UDP를 대상으로 하며 IPv6 앱 트래픽, ICMP, IP 단편은 범위에서 제외한다. Aware 기기 사이에서 쓰는 링크 로컬 IPv6는 이와 별개다.
- **iPhone 제공기 A**는 B의 패킷에서 TCP·UDP 흐름을 구분하고, 목적지마다 앱의 일반 소켓을 열어 응답을 IPv4 패킷으로 재구성한다. 이 구조에는 A 자체의 트래픽을 가로채는 VPN, OS 수준 IP 포워딩, 개인용 핫스팟이 필요하지 않다. 처음에는 iPhone의 셀룰러 회선으로 시험한다. VPN 경유 여부는 해당 VPN의 앱별 라우팅에 따라 별도로 확인한다.
- 현재 [빌드 스크립트](../scripts/build_relay.sh)는 Android용 gnirehtet을 만들고, 제공 앱은 Termux의 `127.0.0.1:31416`에 연결한다. iOS에서는 [gnirehtet v2.5.1의 Rust 라이브러리](https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/lib.rs)를 정적으로 링크하는 방안을 먼저 평가한다. 기존 진입점은 [로컬 서버를 열고 반복 실행](https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/relay.rs)하므로 iOS 빌드, 앱 내부 스트림 연결, 중지와 자원 해제를 검증해야 한다. 이식이 어렵다면 B에서 패킷을 TCP·UDP 흐름으로 변환하고 A에서 `NWConnection`으로 중계하는 대안이 있다. 이 경우 두 앱 사이의 전송 규약도 바뀐다.
- A는 인증 후에도 [Frames.allowed](../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt#L16-L47)에 해당하는 길이·목적지 검사를 수행한다. 특히 루프백과 gnirehtet이 루프백에 대응시키는 `10.0.2.2`를 차단한다. 기존 정책은 사설망과 CGNAT 접근을 허용하므로 A의 내부망까지 공유될 수 있다. 실서비스에서는 접근 범위를 사용자에게 명시해야 한다.

## Wi-Fi Aware

[PairCode](../android/aware/src/main/java/io/github/gys0821/wgni/PairCode.kt#L21-L26)와 [AwareLink](../android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt#L81-L156)는 공유 코드로 매번 서비스명을 만들고, 발견 메시지를 주고받은 뒤 `setPskPassphrase(code)`로 데이터 경로를 연다. iOS에서는 서비스명을 앱에 미리 선언하고, 시스템이 페어링한 기기와 연결한다. 기존 16자리 코드는 앱 인증용으로 유지할 수 있다. 시스템 페어링은 별도로 수행한다.

1. **iPhone**은 iOS 26 이상을 실행하는 지원 모델(iPhone 12부터)에서 `WACapabilities.supportedFeatures.contains(.wifiAware)`를 검사한다. `com.apple.developer.wifi-aware` 권한에 게시·구독 역할을 지정하고 `WiFiAwareServices`에 `_wgni._tcp` 같은 고정 서비스명을 선언한다. 앱 간 페어링에는 DeviceDiscoveryUI를 사용한다.
2. **Android**는 Android 14(API 34) 이상에서 Wi-Fi Aware 기능과 현재 가용성, `Characteristics.isAwarePairingSupported()`, 지원 암호군을 검사한다. 페어링을 지원하는 조합에서만 `AwarePairingConfig`를 설정하고 양쪽이 지원하는 PIN 표시·입력 등의 절차를 시도한다. 기존 Android 간 연결에는 이 조건을 적용하지 않는다.
3. **연결 검증**은 A가 서비스를 게시하고 B가 찾는 순서로 시작한다. 양쪽에서 상대를 다시 식별할 수 있는지, 암호화된 NAN 데이터 경로가 열리는지, Network.framework와 Android 소켓 사이에 양방향 TCP 데이터가 흐르는지 차례로 확인한다. [현재 고정 포트 31417과 소켓 바인딩](../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt#L285-L330)을 점검하고 실제 전달된 포트와 프로토콜을 확인한다. B에서 연결을 시작할 때는 `Network.bindSocket()`과 `VpnService.protect()`를 유지한다.
4. 한 방향에서 연결이 막히면 Android가 게시하고 iPhone이 접속하는 구성도 시험한다. 소켓을 여는 쪽과 인터넷을 제공하는 쪽은 독립적이다. [Google Nearby의 iOS 구현](https://github.com/google/nearby/blob/c5abe001f96dec692e4614699a92e183b4ca46c6/internal/platform/implementation/apple/Mediums/Aware/WiFiAwareMedium.swift#L1396-L1428)에도 Android 상대와 페어링한 뒤 구독하는 처리가 있다. 이 사례만으로 임의의 Android 기기에서 WGNI가 동작한다고 판단할 수는 없다.

TCP 연결 후에는 공유 코드로 상대 앱을 인증하고 양쪽에서 `WG01`을 쓰기로 합의한다. 기존 발견 메시지를 생략하면 [LinkService의 형식 판단](../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt#L80-L81)이 달라진다. iOS 연결에서는 `enhanced = true`를 지정하고 구형 형식으로 자동 전환하지 않아야 B가 `WG01`을 4바이트 릴레이 ID로 잘못 읽는 일을 막을 수 있다.

## Bluetooth

[ClassicLink](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicLink.kt#L70-L78)는 RFCOMM을 쓴다. [CodedLink의 검색](../android/aware/src/main/java/io/github/gys0821/wgni/CodedLink.kt#L16-L40)은 확장 광고에 채널 번호를 싣고, [연결 검사](../android/aware/src/main/java/io/github/gys0821/wgni/CodedLink.kt#L429-L458)는 송수신 모두 LE Coded일 때만 통과시킨다. 기존 모드는 Android 간 통신용으로 유지한다.

**새 일반 BLE 수신 모드**에서는 다음 순서로 연결한다.

1. iPhone 앱이 전면에서 Bluetooth 사용 승인을 받고 Core Bluetooth의 `publishL2CAPChannel(withEncryption:)`으로 채널을 연다. 이 API는 iOS 11부터 제공된다. 시스템이 할당한 서비스 식별 번호(PSM)를 읽기 전용 GATT 특성에 넣고, 공유 코드에서 유도한 서비스 UUID를 광고한다. 채널을 다시 열면 PSM도 갱신한다.
2. Android가 UUID를 검색하고 GATT로 현재 PSM을 읽은 뒤 LE L2CAP CoC 소켓을 연다. Android의 채널 API는 API 29부터 제공되므로 기존 최소 버전인 Android 11(API 30)을 유지할 수 있다. 링크 암호화 여부에 따라 `createL2capChannel(psm)` 또는 `createInsecureL2capChannel(psm)`을 사용한다. 시스템 페어링 없이 시험할 때도 앱의 상호 인증과 암호화는 필수다.
3. GATT는 연결 정보 교환에만 쓰고 이후 데이터를 CoC 스트림으로 보낸다. [BluetoothProtocol](../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothProtocol.kt)의 WGB2 상호 인증, HKDF, 방향별 AES-GCM을 Swift로 옮긴다. 일반 BLE용 키 유도 문자열을 분리하고 Android와 동일한 시험 벡터로 검증한다. LE Coded 조절 및 Aware 보조 연결 기능을 광고하지 않는다.
4. [LinkService](../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt#L1306-L1348)에서 새 연결을 기존 전송 처리에 넘긴다. 일반 BLE를 [Android 제공기의 자동 선택](../android/aware/src/main/java/io/github/gys0821/wgni/Transport.kt#L67-L71)과 [기존 WG02·WG03 비트 마스크](../android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt#L31-L45)에서 제외해 이전 버전과의 호환을 유지한다.

**사용 중 확인할 제약**

- BLE는 Wi-Fi Aware보다 가용 대역폭이 작다. 웹 탐색, 대용량 다운로드, 영상 재생을 나눠 지연과 실제 전송률을 측정한다.
- iPhone 앱이 백그라운드로 전환되면 일반적인 BLE 광고에서 서비스 UUID가 iOS 전용 영역으로 옮겨져 Android가 다시 찾기 어렵다. 필요하면 Android가 광고하고 iPhone이 검색하는 방향도 시험한다.
- Bluetooth 소켓 자체에는 Android `Network`가 없어 VPN으로 통신 중에도 일부 앱이 오프라인으로 표시될 수 있다. 현재 [호환용 Aware 제어 연결](bluetooth-test.md#b-앱의-오프라인-표시-확인)도 별도 Aware 상호운용이 성립해야 쓸 수 있다.

## 첫 시제품의 범위와 통과 기준

우선 iPhone 앱을 전면에 두고 한 대의 Android만 연결한다. 일회용 코드, 수동 연결, DNS 설정, 연결 상태 기록, 종료와 끊김 감지를 유지한다. 고정 코드 저장과 재접속, 타이머, 자동 전환은 기본 전송을 검증한 다음 평가한다. iOS 앱 안에서 릴레이를 직접 제어하면 Termux 실행용 PIN은 필요 없다.

| 시험 | 통과 기준 |
| --- | --- |
| 기기 간 전송 | 릴레이를 연결하기 전에 양방향으로 여러 크기의 데이터를 보내 내용이 같은지 확인한다. Aware는 페어링·데이터 경로·TCP, BLE는 광고·GATT·CoC의 성공 여부를 각각 기록한다. |
| 인증과 세션 | 잘못된 코드와 변조된 레코드를 거부한다. 인증된 스트림에서 [WG01 절차](../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt#L474-L513)대로 A의 `WG01`과 8바이트 세션 ID, B의 ACK(1), A의 4바이트 릴레이 ID를 교환한 후 B가 TUN을 연다. PING·PONG·STOP은 패킷 경계에서만 처리한다. |
| 실제 인터넷 | B의 모바일 데이터와 공유기 연결을 끄고 필요한 무선 기능만 켠다. A의 셀룰러 회선으로 B에서 UDP DNS, 새 HTTPS 요청, 양방향 파일 전송을 확인한다. A의 인터넷을 끊으면 B의 새 외부 요청도 실패해야 한다. IPv6 전용 셀룰러망에서 IPv4 목적지와 DNS의 NAT64 처리도 시험한다. |
| 앱 호환성과 지속성 | B에서 브라우저와 연결 상태에 민감한 앱을 각각 확인한다. 전송률·지연·끊김을 기록하고 A를 잠그거나 다른 앱으로 전환한 뒤 유휴 상태와 전송 중 상태를 따로 시험한다. 재실행, 연결 중단, VPN 해제 시 남은 소켓과 TUN의 정리도 확인한다. |

Wi-Fi Aware 연결이나 Bluetooth 백그라운드 모드는 iOS 앱에 무기한 네트워크 중계 시간을 보장하지 않는다. 잠금 상태가 필수라면 장시간 시험 결과를 먼저 확보해야 한다. 배포 전에는 [Apple 심사 지침](https://developer.apple.com/app-store/review/guidelines/)과 가입한 통신사의 데이터 공유 조건도 확인한다.

## 참고 자료

개발자 문서 사이트는 검토 환경에서 직접 열리지 않았다. API와 제약은 Android SDK 35, 공개된 iOS 26 SDK 인터페이스와 헤더, 공개 프로젝트의 구현을 대조했다. 아래 공식 문서는 추가 확인용이다.

- Apple의 [Wi-Fi Aware 도입](https://developer.apple.com/documentation/wifiaware/adopting-wi-fi-aware), [페어링한 기기 연결](https://developer.apple.com/documentation/wifiaware/connecting-paired-devices), [Core Bluetooth](https://developer.apple.com/documentation/corebluetooth)
- Android의 [Wi-Fi Aware](https://developer.android.com/develop/connectivity/wifi/wifi-aware), [Characteristics](https://developer.android.com/reference/android/net/wifi/aware/Characteristics), [BluetoothDevice](https://developer.android.com/reference/android/bluetooth/BluetoothDevice)
- 검토한 [iOS 26 WiFiAware 인터페이스](https://github.com/xybp888/iOS-SDKs/blob/e006ed40fc54e646622695c057bf430cc4babd57/iPhoneOS26.0.sdk/System/Library/Frameworks/WiFiAware.framework/Modules/WiFiAware.swiftmodule/arm64e-apple-ios.swiftinterface)와 [Core Bluetooth 광고·채널 API 헤더](https://github.com/xybp888/iOS-SDKs/blob/e006ed40fc54e646622695c057bf430cc4babd57/iPhoneOS26.0.sdk/System/Library/Frameworks/CoreBluetooth.framework/Headers/CBPeripheralManager.h)
- Multipaz의 [iOS 채널 게시와 GATT 특성](https://github.com/openwallet-foundation/multipaz/blob/ddf74be1773decf3ef2789f6d6e8c4283bea3e99/multipaz/src/iosMain/kotlin/org/multipaz/mdoc/transport/BlePeripheralManagerIos.kt#L224-L299), [Android 소켓 연결](https://github.com/openwallet-foundation/multipaz/blob/ddf74be1773decf3ef2789f6d6e8c4283bea3e99/multipaz/src/androidMain/kotlin/org/multipaz/mdoc/transport/BleCentralManagerAndroid.kt#L544-L570)
