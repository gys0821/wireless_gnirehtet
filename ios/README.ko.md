# iPhone 인터넷을 Android에 공유하기

iPhone이 인터넷을 제공하고 Android가 수신한다. **Android에는 이 브랜치의 APK를, iPhone에는 아래 Xcode 앱을 설치한다.** iPhone 앱에 gnirehtet이 들어 있으므로 양쪽 모두 Termux가 필요 없다. 개인용 핫스팟을 켜거나 두 기기를 같은 공유기에 연결할 필요도 없다.

처음에는 일반 BLE로 시험하면 Wi-Fi Aware 지원 여부와 무관하게 릴레이 동작을 확인할 수 있다. 두 방식 모두 실제 기기에서 무선 연결과 외부 인터넷 접속을 확인해야 한다.

| 전송 방식 | iPhone | Android 수신 앱의 선택 항목 |
| --- | --- | --- |
| 일반 BLE | iOS 16 이상, Core Bluetooth 주변 기기 및 L2CAP CoC 지원 | Android 11 이상, BLE CoC 지원, **iPhone · 블루투스 LE** |
| Wi-Fi Aware | iOS 26 이상, Aware 지원 기기 및 게시 권한 | Android 14 이상, Wi-Fi Aware와 NAN 페어링 및 PASN 지원, **iPhone · Wi-Fi Aware** |

## 설치

### iPhone

1. Mac에서 Xcode 26 이상을 사용한다. **iPhone용 ZIP에 포함된 `ios/Relay/build/libwgni_relay.a`를 쓰면 Rust 빌드를 생략할 수 있다.** Git이나 전체 소스에서 시작하는 경우 Rust와 Git을 설치하고 프로젝트 루트에서 다음을 실행한다.

   ```bash
   rustup target add aarch64-apple-ios
   bash ios/build-relay.sh
   ```

2. `ios/WGNI.xcodeproj`를 연다. 실행할 스킴과 실제 iPhone을 선택한다. 시뮬레이터용 라이브러리는 제공하지 않는다.

   | 스킴 | 실행 구성 | 기능 |
   | --- | --- | --- |
   | `WGNI` | Debug | iOS 26 이상, BLE와 Wi-Fi Aware. Apple 계정에서 Wi-Fi Aware를 사용할 수 있어야 한다. |
   | `WGNI-BLE` | BLE | iOS 16 이상, 일반 BLE 전용. Wi-Fi Aware 권한 없이 서명할 수 있다. |

3. **WGNI 대상 → Signing & Capabilities**에서 Team과 고유한 Bundle Identifier를 지정한다. 자동 서명을 사용한다. 전체 스킴은 프로비저닝 프로파일에 `com.apple.developer.wifi-aware`의 `Publish` 권한이 필요하다. 해당 권한으로 서명할 수 없다면 `WGNI-BLE`로 시작한다. 두 스킴은 기본 앱 식별자가 같아 한 기기에서 교체 설치된다.
4. iPhone에서 필요시 개발자 모드를 켜고 Xcode의 **Run**으로 설치한다. 요청받은 Bluetooth 또는 로컬 네트워크 권한을 허용한다. **공유 중에는 WGNI를 전면에 유지한다.** 앱이 자동 잠금을 억제하지만 수동 잠금이나 앱 전환 후에는 iOS가 실행을 중단할 수 있다.

### Android

제공된 디버그 APK를 설치한다. 소스에서 빌드하려면 JDK 17과 Android SDK 35를 준비하고 저장소 루트에서 실행한다.

```bash
bash gradlew :aware:assembleDebug
adb install -r android/aware/build/outputs/apk/debug/aware-debug.apk
```

앱 ID는 `io.github.gys0821.wgni`, 버전은 기존과 같은 `0.5.0 (11)`이다. 기존 설치본과 서명이 다르면 덮어쓸 수 없다. 기존 앱을 지우면 저장된 코드와 설정도 삭제되므로 필요한 값을 보관하거나 별도 시험 기기를 사용한다. **B · 수신 기기 → 무선 통신 방식**에 iPhone 항목 두 개가 표시되는지 확인한다. 기존 Android 간 연결 항목은 그대로 사용할 수 있다.

## 시험 전 준비

- iPhone에서 셀룰러 데이터를 켜고 웹 접속을 확인한다. 셀룰러 공유를 확인할 때는 Wi-Fi 공유기와의 연결을 해제한다. Aware 시험 중에는 Wi-Fi 기능 자체를 켜 둔다.
- Android에서 모바일 데이터, 인터넷이 되는 Wi-Fi 연결, USB·이더넷, 다른 VPN을 끈다. 웹 페이지가 열리지 않는 상태를 먼저 확인한다. 시험할 무선 기능은 켜 두고 요청받은 근처 기기 권한과 VPN 연결을 허용한다. Android 11에서 BLE를 검색하려면 위치 권한과 위치 기능도 필요하다.
- 일회용 코드 16자는 신뢰하는 기기에만 입력한다. Android는 iPhone 앱이 접근할 수 있는 사설망과 CGNAT 대역에도 접속할 수 있다. 모바일 데이터 요금이 발생할 수 있다.

## 일반 BLE 연결

1. iPhone에서 **Bluetooth LE → 공유 시작**을 누르고 연결 대기 상태를 확인한다.
2. Android에서 **B · 수신 기기 → 무선 통신 방식 → iPhone · 블루투스 LE**를 선택한다. iPhone의 일회용 코드를 입력하고 **연결**을 누른다. 시스템 Bluetooth 설정에서 미리 페어링하는 단계는 없다.
3. iPhone에 **Android 연결됨 · gnirehtet 실행 중**이 표시되면 아래 인터넷 검사를 한다.

검색이 안 되면 새 코드가 양쪽에 일치하는지 확인한다. iPhone 화면을 열어 두고 기기를 가까이 둔다. 검색은 되지만 채널이 열리지 않으면 Android의 BLE L2CAP 지원과 Bluetooth 권한을 확인한다. 기존 **장거리 블루투스 LE** 항목은 Android 제공 기기용이다.

## Wi-Fi Aware 연결

두 기기에서 Wi-Fi를 켜고 핫스팟을 끈다. 처음 연결할 때는 **앱의 16자 코드**와 **시스템 페어링용 숫자 6자리 PIN**을 구분한다.

1. iPhone에서 **Wi-Fi Aware**를 선택하고 화면에 미리 표시된 16자 코드를 확인한다.
2. Android에서 **B · 수신 기기 → 무선 통신 방식 → iPhone · Wi-Fi Aware**를 선택하고 코드를 입력한다.
3. iPhone에서 **Wi-Fi Aware 페어링** 화면을 열어 둔 채 Android에서 **연결**을 누른다. iPhone의 시스템 화면에 표시되는 PIN을 Android의 PIN 입력창에 입력한다.
4. 페어링이 끝나고 Android에 페어링 확인 안내가 뜨면 iPhone에서 **닫기 → 공유 시작**을 누른다. Android가 등록된 기기를 다시 찾아 데이터 경로를 요청한다. Android 연결 시도 제한은 2분이다.
5. **다음 연결**에서는 먼저 iPhone에서 **공유 시작**을 누른 뒤 Android에 새 16자 코드를 입력하고 연결한다. 시스템에 저장된 페어링은 재사용할 수 있다.

기기가 기본 Aware를 지원해도 NAN 페어링이나 필요한 암호군이 없을 수 있다. PIN 입력창이 열리지 않으면 두 기기의 지원 여부, 게시 권한, 페어링 화면 상태를 확인한다. 페어링 후 연결이 멈추면 iPhone의 **Wi-Fi Aware 연결 대기 중** 상태를 확인하고 양쪽을 중단한 뒤 다시 연결한다. 페어링에 성공해도 Android 펌웨어와 iOS 간 데이터 경로 설정이 실패할 수 있다. 이 경우 기종, OS 버전, 양쪽에서 마지막으로 표시된 단계를 기록한다.

## 실제 인터넷 제공 확인

각 방식마다 다음 네 단계를 반복한다.

1. Android VPN이 연결되고 iPhone에 gnirehtet 실행 상태가 보이는지 확인한다. 이 단계는 기기 간 연결을 확인한다.
2. Android에서 **연결 로그 → 인터넷 검사 → 검사 시작**을 누른다. 동의 시 WGNI VPN으로 `connectivitycheck.gstatic.com`에 HTTPS 요청을 한 번 보낸다. 해당 사이트가 차단된 환경에서는 다른 HTTPS 사이트도 확인한다.
3. Android 브라우저에서 캐시에 없는 도메인을 열고, iPhone의 **Android → 인터넷**과 **인터넷 → Android** 수치가 모두 증가하는지 본다. DNS 지연이 뜨면 Android의 수신 DNS 설정과 iPhone 회선을 확인한다. BLE에서는 VPN을 통해 통신할 수 있어도 일부 앱이 오프라인으로 판단할 수 있다.
4. iPhone에서 **공유 종료**를 누르고, Android VPN이 종료되며 새 사이트에 접속할 수 없게 되는지 확인한다. 새 일회용 코드로 재연결하거나 다른 방식을 선택한다.

## 구현 범위

- Android의 `VpnService`가 IPv4 기본 경로와 수신 DNS를 TUN에 연결한다. iPhone에서 인증을 마치면 앱 안의 [gnirehtet v2.5.1](https://github.com/Genymobile/gnirehtet/tree/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust) Rust 릴레이가 목적지별 소켓을 연다. 기존 4바이트 클라이언트 ID와 IPv4 TCP·UDP 패킷 형식을 유지한다. iPhone의 기본 경로와 앱별 VPN 정책이 적용된다.
- `build-relay.sh`가 고정 커밋에서 릴레이를 가져와 `Relay/gnirehtet.patch`를 적용한다. 로컬 서버 대신 앱 전용 소켓 쌍을 사용하며 MTU 1500, Apple의 NAT64 주소 합성, 연결 종료 처리를 반영했다. 원본과 의존성의 라이선스는 [NOTICE.txt](Relay/NOTICE.txt)에 있다.
- BLE는 일회용 코드에서 유도한 서비스 UUID로 검색하고 GATT에서 채널 번호를 읽은 뒤 L2CAP CoC로 데이터를 보낸다. Aware는 `_wgni._tcp` 서비스, 시스템 페어링, 링크 로컬 IPv6 및 TCP를 사용한다. 게시된 포트가 없으면 31417을 시도한다.
- 양쪽 모두 WGB2 상호 인증과 HKDF·AES-256-GCM 암호화를 통과해야 WG01 세션이 열린다. 무선 링크 자체의 암호화 여부는 OS와 기기에 따라 다르다. iPhone은 패킷의 출발지, 길이, 프로토콜과 목적지를 다시 검사하며 루프백과 `10.0.2.2` 등을 차단한다.
- Android 한 대, 일회용 코드, 공유 타이머, 전송량 및 상태 확인을 지원한다. iPhone 경로에는 고정 코드, 자동 전환·복구, Android 전용 보조 연결이 없다. IPv6 앱 트래픽, ICMP 및 조각난 IPv4 패킷은 전달하지 않는다. `ping`으로 인터넷 연결을 판단할 수 없다.

## 개발자용 검증

전체 저장소에서 JDK 17, Android SDK 35, Rust, Git, Swift 6 이상을 준비한다. 호스트 시험에는 루프백 외에 IPv4 주소가 하나 이상 필요하다.

```bash
bash ios/test-host.sh
bash gradlew :aware:testDebugUnitTest :aware:lintDebug :aware:assembleDebug
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
```

`test-host.sh`는 Rust·Swift 테스트 후 Kotlin 수신기와 Swift 제공기를 로컬 소켓으로 연결한다. BLE와 Aware 각각의 실제 인증, 암호화, gnirehtet 릴레이를 거친 TCP·UDP 왕복, 제어 신호 및 종료를 확인한다. 테스트용 소켓 서버는 iPhone 앱에 포함되지 않는다. 이 시험은 물리 무선 구간, Android VPN 라우팅 및 외부 인터넷을 검증하지 않는다.

Mac에서는 `bash ios/check-xcode.sh`로 두 iPhone 스킴의 서명 없는 컴파일과 링크를 확인할 수 있다. 서명 및 무선 동작은 위의 설치 절차로 실제 기기에서 확인한다.
