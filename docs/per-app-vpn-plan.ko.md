# WGNI Aware 앱별 경로 선택 코드 작성 계획

**설계 개정 2.0** · `feature/per-app-vpn` · 기반 [WGNI Aware 0.6.2(16) · 51a4349](https://github.com/gys0821/wireless_gnirehtet/tree/51a43490f5b5b6caf91d07a252a4c0cac6330c4f) · P0 계측 코드 `e10370f`

**첫 배포판은 일반 인터넷과 Android VPN 두 경로를 제공한다.** B는 앱별로 안정적인 경로 키를 선택하고, A는 사용을 승인한 경로마다 처리기를 배정한다. 두 방향 모두 같은 패킷 형식을 사용한다. 이후 같은 형식의 경로를 추가할 때는 A의 처리기와 등록 정보, B의 선택 항목만 확장할 수 있어야 한다.

**0.7.0 통합 상태** · [P0 로컬 시험](per-app-vpn-p0.ko.md)과 [WGNI Routes 시험판](per-app-vpn-preview.ko.md)을 거쳐 fix4 실기기 동작을 확인했다. 고정 Wi-Fi Aware의 앱별 VPN을 일반 WGNI Aware 빌드에 포함한다. A와 B 모두 처음에는 꺼져 있다. 현재 설정과 보호 범위는 [0.7.0 사용 안내](per-app-vpn.ko.md)를 참고한다. 아래는 설계 당시의 단계별 계획이다. 설계 개정 번호 2.0과 무선 규격 버전 1은 독립적이다.

| 개정한 부분 | 구현에 적용할 기준 |
|---|---|
| 앱 선택 | 패키지·서명·경로 키를 저장한다. 세션을 시작할 때 UID를 확인하고 연결 시도마다 키를 승인된 ID에 대응시킨다 |
| 경로 처리 | A가 `RouteRegistry`에서 허용 여부와 지원 프로토콜을 검사하고 경로별 `RouteConnector`를 생성한다 |
| 무선 형식 | 이전 SPLIT 초안을 폐기한다. 모든 경로의 상·하향 IP에 같은 7바이트 헤더를 붙이고 준비 상태는 ID별로 통지한다 |
| 확장 검증 | T01~T09에 T10~T13을 추가한다. 세 번째 경로는 테스트에서만 주입해 ID 변경, 지원 범위, 장애 격리를 검증한다 |

## 목표와 동작 기준

수신 기기 B에서 앱을 고른다. B는 자체 인터넷이 없어도 되므로 [LinkService.vpnBuilder][service]가 모든 앱의 IPv4를 받는 구조를 유지한다. 앱 허용 목록으로 미선택 앱을 TUN 밖으로 내보내면 그 앱들은 A의 일반망도 사용할 수 없다. 분리는 B의 TUN을 읽은 뒤에 수행한다.

| B의 판정 | 정책 결과 | 처리 방식 |
|---|---|---|
| 선택 앱의 UID | `android-vpn` | `AndroidVpnConnector`가 VPN에 바인딩한 Java 릴레이를 사용한다. 준비되지 않으면 해당 흐름을 차단한다 |
| 규칙이 없는 확인된 UID | `direct` | `DirectConnector`가 기존 Termux Rust 릴레이 `127.0.0.1:31416`을 사용한다. 일반망과 공유 연결이 살아 있으면 VPN 장애 중에도 유지한다 |
| 소유자 미확인 | 키 없음 | B가 해당 패킷을 즉시 폐기한다. A에 전달하지 않는다 |
| 규칙은 있으나 미승인·차단·미지원 | 원래 키 유지 | 미승인 키는 협상을 거부한다. 승인된 경로가 차단됐거나 프로토콜을 지원하지 않으면 해당 트래픽을 버린다 |

앱 선택 화면은 첫 버전에서 체크박스를 유지한다. 임의 서버 입력, 실제 제3의 중계 서버, 다중 VPN 엔진, 외부 플러그인 실행, 경로 자동 검색은 이번 배포 범위에서 제외한다.

일반 출구는 **Termux UID의 실제 네트워크**다. A는 시험할 WGNI만 외부 VPN 허용 목록에 넣고 Termux는 제외한다. 기존 [README의 전체 VPN 공유 안내](../README.md#connect-the-devices)와 설정이 다르다. A의 WGNI가 보는 기본망이나 HTTP 204 응답만으로 Termux의 출구를 입증할 수 없다.

지원 범위는 B의 현재 사용자 프로필과 비단편 IPv4 TCP·UDP다. 공용 시스템 DNS는 소유자가 확인되면 일반 경로를 쓸 수 있다. 다른 앱이 대신 연 소켓은 실제 소유 UID를 따른다. 앱의 모든 이름 조회, 다른 프로필, 캐스트 기기, URL별 선택, IPv6 및 기존 TCP 연결의 출구 변경은 보장하지 않는다. B의 VPN 권한이 해제되거나 공유가 종료되면 WGNI의 차단도 끝난다.

## 작업 단위와 병합 순서

| 순서 | 변경 단위 | 다음 단계로 넘어가는 조건 |
|---|---|---|
| P0 | 전용 시험 APK와 A·B 실기기 측정표 | TCP·UDP 두 출구 구별과 필수 왕복 성공, 잘못된 출구 송신·UID 오분류·미확인 송신 각각 0건 |
| P1 | `AppRouteStore`, `AppRouteResolver`, `RoutePolicy`, 앱 선택 화면과 A의 허용 설정 | T01·T02 통과, 두 앱 이상 선택·저장·잠금 확인, 일반 사용자 진입점 비공개 |
| P2 | `RouteRegistry`, 두 처리기, `:relay-java`, VPN 감시·바인딩 | T05 및 실기기 TCP·UDP 왕복, VPN 교체 시 해당 처리기만 닫힘 |
| P3 | `RouteHandshake`, `RouteTable`, `RouteFrameCodec`, 상태 통지 | T04 및 T12의 협상 검증 통과, 거절 시 IP 무송신, 끈 경우 기존 바이트 일치 |
| P4 | 고정 Wi-Fi Aware에서 `FlowClassifier`, 정책, `RelayMux`, 진단 통합 | T03·T06·T07·T10·T12·T13 통과, 두 브라우저의 출구 교환과 음악·일반 앱 동시 사용 확인 |
| P5 | 고정 Bluetooth Classic → LE Long Range 순서로 확대 | T08 통과, 혼합 배치·분할·포화·세대 변경 중 오분류 0건 |
| P6 | 자동 선택, WG03 전환, 재시도와 종료 처리 | T09·T11 통과, 전환 취소·재접속·타이머·권한 회수 확인 |
| P7 | 성능 비교, 실기기 인수, CI·패키지·서명·운영 안내 | T01~T13, 지원 조합별 실기기 시험 및 기존 모드 회귀 통과 |

표의 실기기 기준은 정식 지원 여부를 결정할 때 유지한다. P1·P2·P3을 병행하고 `Transfer`와 `LinkService`에 P4를 통합했다. 시험판은 `-PwgniPreview=approutes -PwgniAppRoutes=true` 두 속성을 함께 지정한 디버그 빌드로 제한한다. Bluetooth, 자동 선택, WG03 전환은 P5·P6에서 다룬다. 이번 시험판은 해당 조합의 앱별 경로 요청을 거부한다. 일반판과 P0의 사용자 진입점은 그대로 유지한다.

## 공통 인터페이스와 수명

### 저장할 키와 연결 중 사용할 번호

| 값 | 정의 | 유효 범위 |
|---|---|---|
| `RouteKey` | 설정에 저장하는 문자열. 기본 키는 `direct`, 선택 앱은 `android-vpn` | 재접속해도 유지한다. 향후 사용자 경로는 A가 고유 키를 만들고 B는 해당 A와 묶어 저장한다. 삭제한 키는 다른 서버에 재사용하지 않는다 |
| `RouteId` | A가 연결 시도마다 할당하는 부호 없는 16비트 정수. `direct`는 0, `android-vpn`은 1, 추가 경로는 2~65534, 65535는 무효 | 해당 시도의 승인표에서만 유효하다. 추가 경로 ID는 재접속 시 바뀔 수 있다 |
| `RouteEpoch` | ID별 부호 없는 32비트 세대. 1부터 시작한다 | 대상 또는 준비 상태가 바뀌면 그 ID에서만 증가한다. 같은 시도에서 재사용하지 않고 범위를 넘기기 전에 재협상한다 |
| `RouteRef` | `id`와 `epoch`의 쌍 | 패킷과 처리기가 보존한다. 세션·시도 식별자는 별도로 대조한다. 다른 시도의 같은 번호는 무효다 |

예를 들어 선택한 앱의 키가 `android-vpn`이면 현재 승인표의 ID 1과 준비 세대 3을 흐름에 고정한다. VPN이 끊기면 ID 1만 세대 4로 차단한다. ID 0의 세대와 일반 연결은 그대로 둔다. A가 새 VPN을 확인하고 세대 5를 준비한 뒤 새 흐름만 연다.

### 코드 경계

```kotlin
data class RouteRef(val id: Int, val epoch: Long)

interface RouteConnector : Closeable {
    val ref: RouteRef
    fun trySend(packet: OwnedPacket): Boolean
}
```

- **B의 정책과 승인표** — `FlowClassifier`는 소켓 소유 UID를 판별한다. 세션의 불변 `RoutePolicy`는 UID에서 키를 선택한다. 시도별 `RouteTable`은 승인된 키·ID·지원 프로토콜·상태·세대를 보관하고 현재 사용 가능한 `RouteRef`를 반환한다. 통신 방식에 따른 분기나 VPN 전용 플래그를 분류기에 넣지 않는다.
- **A의 경로 등록** — `RouteRegistry`는 키, 설명, 지원 프로토콜, 사용자 허용 범위와 팩토리를 관리한다. 승인한 ID별로 한 세대만 담당하는 처리기를 만든다. 응답 콜백은 생성 시점의 세션·시도·`RouteRef`를 캡처한다. 서버 주소와 인증 정보는 A에만 둔다.
- **패킷과 작업자** — `OwnedPacket`은 유효한 IPv4 바이트만 소유한다. `trySend`가 성공하면 처리기가, 실패하면 호출자가 버퍼를 반환한다. 반복 `close()`는 안전해야 한다. 취소·큐 거절·지연 콜백에서도 정확히 한 번 반환한다.
- **세션과 시도** — `LinkService`가 역할별 정책과 허용 범위를 관리한다. 각 `Transfer`는 승인표, 흐름표, 대기열과 취소 토큰을 별도로 소유한다. 재연결·전환 시 키 정책만 재사용하고 새 표를 만든다. 기본망 진단에 쓰이는 기존 `Route`는 그대로 둔다.

## P0 · 계측 코드와 실기기 확인

1. **시험 빌드 격리.** [android/aware/build.gradle][build]과 [scripts/package.sh][package]를 보면 배포 ZIP도 `assembleDebug`를 쓴다. `-PwgniPreview=routeprobe -PwgniRouteProbe=true`를 명시하면 `src/routeProbe/`와 시험 앱 모듈이 포함된다. [전용 빌드 스크립트](../scripts/build_route_probe.sh)와 [APK 검사기][apkcheck]로 배포용 빌드와 구분한다.
2. **A의 소켓 시험.** `VpnBindProbe`에서 실제 릴레이가 쓸 `SocketChannel`과 `DatagramChannel`을 열어 연결 전에 각각 `Network.bindSocket`을 적용한다. 같은 서버에 보낸 Termux 요청과 출구를 대조한다. VPN 해제·교체, 연결 중 바인딩 실패, 기존 무선 공유와의 공존을 확인한다. WGNI 전체 프로세스의 네트워크를 변경하지 않는다.
3. **B의 소유자 시험.** [Transfer.receive][transfer]의 `attempt.attach` 안에서 `Frames.allowed` 직후 [ConnectionOwnerProbe][owner]가 `ConnectivityManager.getConnectionOwnerUid`를 호출한다. 현재 X·Y 표식과 TCP 출발 포트는 소유자 판정의 정답 대조에만 쓴다. 지정한 시험 트래픽만 허용하고 미확인 패킷은 보내지 않는다. 두 앱 모두 기존 Termux 릴레이를 사용한다.
4. **결과 판정.** [검증표](per-app-vpn-p0.ko.md)에 OS와 전송 방식별로 결과를 기록한다. A의 NIO 바인딩이 불안정하면 전용 프로세스의 바인딩을 별도 시험하고, 무선 공유와 충돌할 경우에만 별도 UID의 릴레이 앱을 검토한다. B의 오분류는 TCP·UDP·시스템 요청으로 나눠 원인을 좁힌다. 잘못된 출구나 필수 왕복 실패가 남은 조합은 보류한다. PC 시험으로 Android의 출구를 판정하지 않는다.

## P1 · 설정과 세션 정책

- [AndroidManifest.xml][manifest]에 `MAIN`·`LAUNCHER` 대상 `<queries>`와 외부에 공개하지 않는 `AppRouteActivity`를 추가한다. 전체 앱 조회 권한 없이 실행 가능한 앱을 패키지별로 묶는다. 검색, 선택 우선 정렬, 아이콘·이름·패키지, 복수 선택과 취소를 지원하고 목록과 아이콘은 작업 스레드에서 읽는다.
- `AppRouteStore.kt`는 기존 `choices`의 `receiver_app_routes_v2`에 버전, 활성 여부, 기본 키 `direct`, 앱별 규칙 `{패키지명, 서명 정보, 경로 키}`를 한 번에 저장한다. 선택하면 `android-vpn`을 기록하고 해제하면 해당 항목을 삭제한다. A의 허용은 별도 키로 두며 양쪽 모두 기본값은 꺼짐이다. UID·세션 ID·경로 ID·세대는 저장하지 않는다. 기존 설치에 설정이 없으면 꺼짐으로 시작한다. P0에는 앱별 설정을 저장하는 코드가 없어 이관할 데이터가 없다.
- `AppRouteResolver.kt`는 [LinkService.onStartCommand][service]에서 현재 사용자의 UID와 서명 이력을 검증하고 불변 `RoutePolicy`를 만든다. 공유 UID는 식별 가능한 앱을 묶어 표시하고 같은 정책이 적용됨을 알린다. 한 UID에 상충하는 경로 키가 있거나 선택 앱 누락·서명 불일치·설정 손상이 있으면 재확인 전 시작을 막는다. 활성 상태의 빈 규칙은 거절하고 기능 끄기는 별도 동작으로 둔다. 선택 앱의 구성요소가 변경되면 전송을 차단하고 전체 선택 목록의 실행 가능 여부, UID, 현재 서명과 이력 및 경로를 대조한다. 같은 정책이 확인되면 세션을 유지한다. 검증 실패와 선택 앱 교체·삭제·UID 변경 시 정책을 무효화하고 자동 복구보다 먼저 세션을 끝낸다.
- [SettingsActivity][settings]와 `res/layout/settings.xml`의 수신 DNS 다음에 편집 영역을 둔다. [MainActivity][main]와 `main.xml`에는 B의 선택 수·상태와 바로가기를 표시한다. 시작 요청 시 편집을 잠그고 저장 직전에 유휴 상태를 재검사한다. 준비·복구·전환 중에도 잠금을 유지한다. 변경한 목록은 다음 연결부터 적용한다. `values`, `values-ko`, `values-zh`에 `app_routes.xml`을 추가한다.
- A의 ‘B의 앱별 VPN 요청 허용’에는 신뢰하는 기기에만 허용하라는 안내를 둔다. A는 B의 UID를 직접 확인할 수 없고 내부망까지 공유될 수 있다. 새 VPN이 나타나면 A가 현재 출구를 다시 확인할 수 있는 동작을 제공한다.

## P2 · A의 등록부와 두 경로 처리기

1. **등록과 일반 경로.** 배포용 `RouteRegistry`에 `direct`와 `android-vpn`만 등록한다. `DirectConnector`는 기존 Termux 소켓을 감싸고 연결 시 클라이언트 ID 4바이트를 한 번만 읽어 [Transfer.serve][transfer]에 넘긴다. 두 처리기의 입력은 공통 헤더를 벗긴 원본 IP다. 추가 처리기를 등록해도 전송 코드에는 경로 종류별 분기를 넣지 않는다.
2. **VPN 경로.** [settings.gradle][gradle]에 순수 JVM 모듈 `:relay-java`를 등록하고 `:aware`에서 의존한다. [기존 Rust 빌드][rust]와 같은 gnirehtet v2.5.1 `67e1faf`의 Java 릴레이 부분만 검토·이식한다. CLI·ADB·새 로컬 리스너는 제외하고 Apache 2.0 고지와 변경 내역은 [upstream](../upstream/README.md)에 남긴다.
3. **릴레이 수명.** `AndroidVpnConnector`가 해당 세대의 `VpnRelay`를 소유한다. JVM 쪽 `Router`·`Client`의 패킷 입출력과 NIO 채널 생성을 분리한다. 내부 큐에 별도 클라이언트 ID를 넣지 않는다. 입력·중단 시 selector를 깨우고 종료 시 채널·버퍼를 회수한다. 동시 흐름 수, 총 메모리와 유휴 시간을 제한하고 MTU 1500에서 큰 하향 응답을 시험한다. 프로필 처리와 사업자 인증은 외부 VPN 앱에 맡긴다.
4. **소켓 바인딩.** 채널 생성기에 Android의 `VpnSocketBinder`를 주입한다. 연결 전 TCP·UDP 소켓을 확인한 VPN의 `Network`에 묶고 생성 전·연결 완료 후·실제 송신 전에 세대를 검사한다. 실패하면 채널을 닫고 해당 경로만 차단한다. Aware 무선 소켓의 기존 바인딩과 B의 `protect`는 유지한다.
5. **감시.** [ProviderRoute][provider]는 기존 공유 가능 여부에 사용한다. 시험판의 `VpnEgressMonitor`는 A가 확인한 WGNI의 기본 VPN 핸들 하나에 최초 동의를 고정한다. `registerDefaultNetworkCallback`으로 WGNI가 VPN 대상에서 빠진 경우도 감지한다. 동일 `Network`의 사용 가능 여부·VPN과 인터넷 기능·IPv4 경로·차단 해제 정보를 모으고 TCP와 UDP 바인딩을 확인한 후에만 승인한다. `VpnIpv4Routes`는 IPv4 유니캐스트 경로의 합집합을 고정한다. 단일 `/0` 없이 여러 경로를 쓰는 VPN도 지원한다. A는 릴레이에 패킷을 넣기 전에 목적지가 이 범위에 드는지 확인하고, 범위 밖이면 해당 패킷을 폐기한다. API 33부터 노출되는 IPv4 제외 경로는 거부한다. 승인 후 경로의 순서나 분할 방식만 바뀌면 유지하고, 실제 범위가 달라지면 해당 VPN 경로를 닫는다. 같은 `Network` 내부의 서버나 국가 변경은 자동 판별할 수 없다. 소실·교체·차단 시 VPN 경로의 승인을 즉시 철회한다. 기본망 감시는 공유 종료까지 유지한다. VPN이 복구되면 A의 진단 화면에서 현재 VPN을 확인하고 다시 허용할 수 있다. B는 이전 승인을 재사용할 수 없다.
6. **수동 재허용.** A의 공유 세션, Android 네트워크 및 IPv4 범위에 연결된 일회성 확인을 사용한다. 승인 중 네트워크·경로·사용 가능 여부가 바뀌면 기존 확인을 무효화한다. 허용 시 기본망과 VPN 기능 및 경로를 다시 확인한다. 이전 작업을 폐기하고 새 세대에서 두 종류의 소켓을 바인딩한 뒤에만 B에 사용 가능 상태를 알린다. 일반 경로와 Wi-Fi Aware 연결은 그대로 둔다. 기록에는 차단 시각, 정해진 사유와 직전 단계만 추가한다. 네트워크 식별자와 주소는 저장하지 않는다.
7. **자동 재승인.** 외부 VPN이 연결된 A에서 공유 시작 시 선택한 경우에만 허용한다. 확인했던 기본 VPN이 사용 가능해지면 최초 IPv4 유니캐스트 주소 범위와 Android가 공개한 소유자 UID를 메모리에 고정한다. 둘 다 동일하면 새 핸들도 후보로 인정한다. 양쪽 모두 UID가 가려졌다면 다른 VPN과 구별할 수 없음을 동의 화면에서 알린다. 승인 당시 유효한 VPN이 없었으면 나중에 추가된 VPN에 자동으로 권한을 주지 않는다.
   - 소실 시 기존 세대를 폐기하고 차단을 내보낸다. 콜백의 정보가 모두 갖춰지고 차단 처리가 끝나면 서비스가 1초 뒤 기본망·기능·소유자·경로를 다시 조회한다. 네트워크 콜백에서 동기 조회하지 않는다. 확인 중 상태가 바뀌면 일회성 승인을 폐기한다.
   - 같은 후보에서 재조회나 릴레이가 실패하면 2초, 4초, 8초 간격으로 재시도한다. 반복된 동일 콜백은 재시도 횟수를 초기화하지 않는다. 경로의 실제 조건이 바뀌거나 바인딩 성공 후 30초가 지난 뒤에는 다음 장애에 새로 시도한다. 재검사 실패 시 일반 경로로 우회하지 않는다. 수동 재승인 성공 또는 공유 종료 시 자동 동의와 예약을 폐기한다.
8. **장애 격리.** [LinkService.monitor][service]의 기본망 소실 처리는 `pauseUntil → closeAttempt`로 공유까지 닫을 수 있다. 일반망과 무선이 살아 있는 분리 연결에서는 VPN 소실·교체·차단·릴레이 장애 시 해당 ID의 전송 권한을 먼저 폐기한다. 세대를 갱신하고 기존 처리기·큐·응답을 정리한 뒤 차단 상태를 알린다. 복구 때 새 세대에 새 인스턴스를 연결한다. 바인딩 결과에는 승인과 시도별 유효성을 함께 확인한다. 이전 기본망 최대 16개의 지연된 속성 통지를 무시한다. 새로 도착한 `onAvailable`은 이전 핸들도 다시 검증한다. 미확인 핸들의 속성 통지는 보수적으로 차단한다. 실제 일반 릴레이·무선 장애와 수동 종료에는 기존 절차를 적용한다.

## P3 · ROUTES v1 협상과 양방향 전송

### 연결 협상

[Transfer.serve·receive][transfer]에서 인증과 WG01~WG03 인사, 공유 창·세션 토큰 검사, 대기용 PROBE 분기를 유지한다. B가 기능을 끄면 기존 `WINDOW_ACK`와 IP 바이트를 그대로 쓴다. 활성 정책에는 첫 접속부터 `enhanced` 연결이 필요하다. 데이터 연결의 ACK 위치에서 `RouteHandshake`가 다음 교환을 담당한다.

| 구간 | 바이트 순서 | 검사와 처리 |
|---|---|---|
| B → A 요청 | `0A 01 N` + 키 N개 | 필수 `direct`와 정책에 필요한 키를 중복 없이 요청한다. 첫 배포판은 `direct`와 `android-vpn`이다 |
| A → B 승인 | `0B 01 N` + `(key, id:u16, caps:u8)` N개 | A는 등록·허용된 키에 ID를 배정한다. B는 요청 키 집합과 정확히 일치하는지, 키와 ID가 각각 유일하고 고정 ID 규칙을 지키는지 확인한다. 부분 승인은 없다 |
| A → B 거부 | `0C reason:u8` | 1 사용자 거절, 2 버전 불일치, 3 미지원 전송 방식, 4 미등록·미허용 키. 이유를 알리고 종료한다 |

고정 바이트는 16진수이며 다중 바이트 정수는 부호 없는 빅엔디언이다. N은 1바이트로 1~32개다. 키는 1바이트 길이와 ASCII `[a-z0-9._-]{1,64}`로 구성한다. `caps`는 TCP 1, UDP 2, 둘 다 3이며 0과 예약 비트는 거절한다. 각 필드의 길이를 읽기·할당 전에 제한한다. 잘못된 형식, 중복, 무효 ID나 명시적 거절 시 IP를 보내지 않고 종료한다. 기존 복구 세션의 협상 중 EOF, 일시적인 소켓 장애와 시간 초과는 TUN을 유지하면서 같은 정책으로 재시도한다. 경로 승인 직후부터 릴레이 ID를 읽는 단계는 `RECEIVE_ID`로 구분한다. 사용자 동의 없이 단일 경로로 재시도하지 않는다.

승인 후 **A의 `admit()` → Termux 클라이언트 ID 4바이트 전달 → B의 TUN 연결 → WG03이면 READY → A가 승인한 ID별 초기 STATE 전송** 순서를 지킨다. 승인 직후에는 모든 ID가 차단 상태다. 등록된 VPN이 일시적으로 중단돼도 준비된 일반 경로는 계속 사용한다. 앱 이름·패키지·UID·서버 주소·자격 증명은 교환하지 않는다.

### 공통 프레임

| 종류 | 바이트 순서 | 경계와 방향 |
|---|---|---|
| DATA | `10 + id:u16 + epoch:u32 + IPv4` | 양방향. 7바이트 헤더 다음 IPv4 Total Length만큼 읽는다. IP 길이·체크섬을 경로 정보 때문에 바꾸지 않는다 |
| STATE | `12 + id:u16 + epoch:u32 + state:u8` | A → B 전용 8바이트. 0 차단, 1 준비 |
| 기존 제어 | `01`~`09` | 기존 의미와 허용 단계를 유지한다. 프레임 경계에서만 인식한다. `11`은 예약값이다 |

```text
12 00 01 00 00 00 03 01       ID 1, 세대 3 준비
10 00 01 00 00 00 03 45 ...   ID 1, 세대 3의 IPv4
10 00 00 00 00 00 01 45 ...   ID 0, 세대 1의 IPv4
```

- **파싱.** [PeerWire][wire]의 `read`는 활성 규격에 맞춰 `RouteFrameCodec`으로 헤더와 원본 IP를 분리하고 호출자에게 `RouteRef`와 길이를 함께 돌려준다. 최대 IP 65,535바이트와 헤더는 별도 처리한다. 합산은 32비트 이상으로 하고 묶음·암호화 레코드 경계를 가로지른 헤더를 재조립한다. 잘못된 방향·유형·길이, 미등록 ID, 세대 0, 잘못된 상태 값, 경로 헤더 없는 IP는 연결 오류다.
- **상태.** ID마다 더 큰 세대의 STATE만 적용한다. 과거 통지와 동일 세대·동일 상태 중복은 무시하고 같은 세대의 모순은 연결 오류로 처리한다. 기존 `enqueue(signal)`은 신호 종류만으로 중복을 제거한다. STATE는 ID별 순서를 따로 보존해 초기 통지나 세대 변경을 누락하지 않는다.
- **송수신.** A는 준비 STATE를 기록한 후에만 그 세대의 응답을 전송한다. `PeerWire.write`와 `writeBatch`는 최종 쓰기 직전에 시도와 세대를 확인하고 같은 `writeLock` 안에서 헤더와 IP를 연속 기록한다. 양쪽은 현재 준비된 세대와 일치하고 프로토콜이 허용된 DATA만 전달한다. 차단 중이거나 오래된 DATA는 해당 패킷만 버린다. A가 준비 신호를 쓰는 동안 B가 이미 신호를 받아 첫 DATA를 보낼 수 있다. 이때 쓰고 있는 ID·세대와 정확히 일치하는 경우에만 최대 100ms 동안 쓰기 완료를 기다리고 권한을 다시 확인한다. 쓰기 실패·시간 초과·미승인 세대의 DATA는 폐기한다.
- **비용.** DATA의 추가 비용은 양방향에서 IP 한 개당 7바이트다. 1,500바이트 IP에는 약 0.47%, 40바이트 IP에는 17.5%가 추가된다. 경로 정보는 TUN과 두 릴레이에 전달하지 않는다.

## P4 · 고정 Wi-Fi Aware 통합

### B의 상향 분류

1. [LinkService.newTransfer][service]에서 확정한 키 정책을 전달한다. [Transfer.receive][transfer]의 `Frames.allowed` 직후, `dnsCache.onQuery` 전에 소유자를 조회한다. P0의 `PacketGate`는 TUN을 인계받을 때 생성되고 IP 바이트와 길이만 반환한다. P4에서는 그보다 앞서 협상한 승인표를 연결하고, 송신 큐에 `OwnedPacket`과 `RouteRef`를 함께 넘긴다. X·Y 표식, 시험 포트와 앱 서명 목록에 의존하지 않는다. 기능을 끈 경우 UID 조회와 신규 큐를 건너뛴다.
2. TUN의 `10.0.0.2/32`, `0.0.0.0/0`, MTU 1500과 DNS 설정을 유지한다. `FlowKey`는 프로토콜과 B의 원래 출발·목적 IP 및 포트로 만든다. 이 주소로 `getConnectionOwnerUid`를 호출한다. 확인된 UID에 대해 `RoutePolicy → RouteKey → RouteTable → RouteRef` 순으로 결정하고 흐름에 고정한다. 조회 권한을 잃으면 분리 세션을 중단한다.
3. TCP는 TUN 판독 시점에 새 SYN의 UID를 확인한다. 미확인 SYN은 즉시 버리고 커널이 새로 보낸 SYN에서 다시 확인한다. 이미 확인된 연결의 재전송에는 같은 판정을 쓰고 양방향 FIN·RST·유휴 만료를 관리한다. UDP·QUIC은 TUN에서 읽을 때마다 큐에 넣기 전에 UID를 동기 조회한다. 미확인 패킷은 즉시 폐기한다. 재조회 사이에 포트가 다른 앱으로 넘어갈 수 있기 때문이다. 응답도 전달 직전에 소유자를 대조한다.
4. [TunnelSession.readPackets][tun]의 재사용 배열에서 유효 바이트만 복사한다. 경로의 준비 상태와 세대는 UID 조회 전에 확보한다. 조회와 송신 대기를 합쳐 100ms에 만료되고 흐름당 8개, 전체 256개 또는 512KiB로 제한한다. 이미 확인된 TCP 연결은 일시적인 한도 초과·기한 만료 뒤에도 같은 경로로 재전송할 수 있다. 다른 초기 시퀀스의 SYN과 RST는 이전 연결을 무효화한다.
5. 차단 중 받은 패킷은 다음 세대로 이월하지 않는다. 공용 시스템 DNS로 확인된 요청은 일반 경로를 사용하며 선택 앱의 이름 조회도 포함될 수 있음을 화면에 알린다. 포트 53만으로 예외를 만들지 않는다. 대리 요청도 실제 소켓 소유 UID를 따른다.

### 흐름 수와 UDP 포트 재사용

TCP와 UDP의 활성 기록은 각 8,192개로 제한한다. TCP는 지원하는 경로 수에 따라 균등하게 나눈다. 일반·VPN 두 경로에서는 각각 4,096개다. 세대 변경 시 이전 TCP 기록을 활성 표에서 즉시 빼고, 별도 표에 최대 8,192개까지 초기 시퀀스와 만료 정보를 보존해 이전 SYN의 재사용을 막는다. A의 Java VPN 릴레이에는 별도로 TCP와 UDP에 각각 64개의 소켓 한도를 적용한다. 한도를 초과해 버린 패킷은 공유 중 `LIMIT`에 누적한다.

B는 60초간 사용하지 않은 UDP 기록을 정리할 때 소유자와 경로를 별도 표에 최대 8,192개 보존한다. 같은 주소·포트 조합에서 소유자 또는 경로가 바뀌면 해당 조합을 연결 시도 종료까지 격리한다. A도 서로 다른 경로에서 충돌한 UDP 조합을 격리한다. 별도 표에서 밀려난 조합은 시도별 1MiB 블룸 필터에 넣어 재사용을 차단한다. 필터에서 일치하면 지연 응답을 다른 앱에 넘기지 않도록 차단하므로 새 조합도 드물게 차단될 수 있다. 새 연결 시도는 빈 표로 시작한다.

### A의 분배와 양쪽의 응답 검증

- [Transfer.serve][transfer]의 기존 작업 스레드 두 개는 무선과 Rust 입력이 점유한다. `RelayMux`는 승인된 ID별 제한 큐와 응답 콜백, 하나의 하향 송신 작업자를 관리한다. 추가 읽기 루프를 기존 두 스레드에 넣지 않는다. 일반망 응답 큐 64개가 가득 차고 다음 패킷이 TCP이면 Rust 입력 작업자만 대기한다. 연결 종료나 흐름 교체 시 대기를 해제한다. VPN 처리기의 응답 콜백과 제어 메시지 처리에는 이 대기를 적용하지 않는다.
- A는 상향 `Frames.allowed`, 승인된 ID, 사용 권한, 세대와 TCP·UDP 지원 여부를 다시 검사한다. 처리기에 넘기기 전에 세션·시도·5튜플·`RouteRef`를 등록하고 최초 인계 실패 시 새 등록을 되돌린다. 기존 연결이 일시적인 포화로 거절되면 그 연결의 등록을 유지한다. 응답은 처리기 인스턴스와 역방향 키를 대조한다. 하향은 헤더·길이·목적지 `10.0.0.2`를 별도로 검사한다. 상향용 `allowedDestination`은 이 주소를 거부한다.
- 등록된 응답 큐를 순환하며 흐름 내 순서를 보존한다. 각 응답에 생성 당시의 경로 헤더를 붙이고 쓰기 직전에 시도와 세대를 대조한다. B도 역방향 키·ID·세대를 `deliver`와 TUN 재시도 직전에 확인한다. Wi-Fi Aware의 일반 경로 TCP 응답은 TUN 쓰기가 일시적으로 거부되면 처음부터 1·4·12ms 시점에 순서대로 재시도한다. 시도당 1초에 총 24ms까지 대기하며, 매번 기존 TUN과 분리 모드의 원래 연결이 유효한지 확인한다. 개별 처리기 장애를 곧바로 전체 `Transfer.fail`로 전파하지 않는다.

**UDP 재사용의 한계.** 양방향 헤더로 다른 ID·세대의 응답을 거를 수 있다. 같은 시도·ID·세대에서 동일 5튜플을 재사용하면 늦은 응답을 헤더만으로 구분할 수 없다. 소유자가 바뀐 키는 즉시 격리하고 T03·T06·T07에서 이전 응답과 새 요청을 교차시킨다. 안전한 재사용을 증명하지 못하면 그 키의 재사용을 차단한다. 별도 흐름 식별자가 필요해지면 후속 규격으로 협상한다.

## P5 · Bluetooth 두 방식

| 대상 | 변경점과 회귀 위험 |
|---|---|
| [ClassicBatcher][classic]·`BluetoothRelay` | 원본 IP 경계와 패킷별 `RouteRef`를 함께 보관한다. 기존 65,535바이트 버퍼에 헤더까지 합친 65,542바이트를 넣고 대기하지 않도록 원본과 헤더를 분리한다. 혼합 배치의 각 IP를 최종 쓰기에서 인코딩한다. 분리 모드에서는 추가 ACK 미리 읽기를 끄고 각 응답을 검증한다 |
| [CodedSender][coded]·[CodedTcp][tcp]·`CodedQueueBudget` | 재정렬과 TCP 분할 후까지 메타데이터를 유지한다. 분할된 각 IP마다 7바이트를 양방향 큐·레코드·송신 예산에 더한다. 헤더 검사는 원본 IP에서 한다. 기존 `send() == 0`은 송신기를 닫으므로 만료된 항목의 폐기 결과를 구별한다 |
| [DnsCache][dns]·`CodedDnsQueries`·`CodedTunRetry` | 분리 모드에서 캐시 응답과 중복 병합을 끈다. `isQuery`와 `isReply`를 캐시와 독립시켜 DNS 우선 전송과 TUN 재시도 판정을 유지한다. 일반 연결과 전환 후보 양쪽에 적용한다 |

기존 Bluetooth 인증·암호화 형식은 유지한다. 혼합 배치 중 일부만 만료된 경우, 포화된 큐의 종료, 대형 패킷 분할 사이의 상태 변경을 시험한다. `TrafficSample`과 경로별 바이트 집계는 원본 IP 길이를 쓰고 무선 오버헤드는 별도로 측정한다.

## P6 · 복구와 종료

- [LinkService][service]의 `newTransfer`, `ReceiverMove.open`, `startProvider`, `standbyListeners`와 [AutoProvider.Candidate.newTransfer][auto] 모두 같은 세션의 키 정책·허용 범위를 전달한다. 보조 PROBE에서는 데이터를 열지 않는다. 실제 후보에서 같은 키들을 다시 요청하고 승인표와 초기 상태를 새로 받는다.
- **분리 모드의 전송 방식 전환은 WG03에서 먼저 지원한다.** 기존 WG02의 `beginSwitch`는 후보 승인 전에 `closeAttempt()`를 호출한다. 분리 모드에서는 이 전환을 노출하지 않고 기능을 끈 경우 기존 전환을 보존한다. WG03에서 B는 승인과 릴레이 ID 확인 후 `ReceiverMove.takeTunnel`에서 경로를 넘긴다. A는 READY를 받은 후보의 연결이 확정된 뒤 이전 시도를 닫는다.
- 승인 전 후보 거절·취소는 기존 연결을 유지한다. 기존 링크가 이미 끊겼으면 TUN과 정책을 유지한 채 데이터를 버리고 같은 정책으로만 재연결한다. 새 시도에는 이전 ID 표·처리기·흐름·대기 결과·응답을 넘기지 않는다. 같은 키에 다른 ID가 배정돼도 새 표만 사용한다.
- 수동 종료·타이머·권한 회수·대상 앱 교체 중복을 시험한다. `requestStop`에서 송신을 막고 `Transfer.close`에서 시도 자원을, `LinkService.release`에서 감시·정책·TUN을 한 번씩 해제한다. 정책 오류는 `disconnected`의 자동 복구보다 먼저 처리한다.

## 자동 시험과 확장 기준

기존 [JUnit·Robolectric 시험][tests]에 가짜 시계, 소유자 조회기, 네트워크 이벤트, 처리기와 무선 출력을 주입한다. 각 패킷의 실제 도착 큐와 폐기 이유를 확인하며, 잘못된 경로에 도착한 패킷은 0건이어야 한다. 종료 기한을 두고 대기 신호 누락, 소켓·스레드 누수와 제한 없이 커지는 큐도 실패로 처리한다.

| ID | 시험 위치 | 필수 검증 |
|---|---|---|
| T01 | `SettingsUiTest`, 신규 `AppRouteStoreTest` | 기본 꺼짐, 저장·취소·재시작, 잠금 경쟁, 빈 목록·손상, 선택 해제 시 규칙 삭제, 경로 키 보존과 UID·ID·세대 미저장 |
| T02 | 신규 `AppRouteResolverTest` | 동명 앱, 공유 UID와 상충 키, 서명 변경·삭제 후 UID 재사용, 다른 앱으로 정책 승계 방지 |
| T03 | 신규 `FlowClassifierTest`, `RoutePolicyTest` | 동일 서버의 두 앱, TCP 재전송·종료, 미연결 UDP·포트 재사용, 미확인·시간 초과·버퍼 재사용, 규칙 없는 확인된 UID만 기본 키 사용 |
| T04 | `PeerWireTest`, 신규 `RouteHandshakeTest`, `RouteFrameCodecTest` | 구버전 양방향 조합, 승인·거절, 잘린 헤더·잘못된 방향·길이·버전, 65,535바이트 IP, 레코드 분할, ID별 초기 STATE와 모순·역전, 기존 바이트 보존 |
| T05 | `VpnEgressMonitorTest`, `VpnIpv4RoutesTest`, `SplitRouteIntegrationTest`, `AwareTest` | IPv4 분할 범위와 미포함 목적지 차단, 새 Network 뒤 늦은 이전 소실, 바인딩 실패, 차단, 이전 세대 재활성화 방지, 기본망 일시 소실 중 일반 공유 유지 |
| T06 | 신규 `RelayMuxTest` | 큐 포화, 틀린 처리기·역방향 키·세대·지연 UDP 응답 폐기, 버퍼 반환, 중복 종료 |
| T07 | `TransferSessionTest` | 양방향 DATA 왕복, VPN 장애 중 일반 기존·신규 통신 유지, 협상 실패 시 무송신, 상태 전송 전 응답 차단 |
| T08 | `ClassicBatcherTest`, `CodedSenderTest`, `CodedAckTransferTest` | 혼합 배치·우선순위·분할 후 ID와 세대 보존, IP별 7바이트 반영, DNS·ACK 지연, 오래된 항목 폐기 후 송신 지속 |
| T09 | `TunnelSessionTest`, `DirectServiceTest`, `AutoProviderTest`, `StandbyProbeTest`, `StandbyProviderTest` | 후보 경쟁·취소, 전환 중 TUN 재사용, 늦은 쓰기, 타이머·권한 회수, 종료 후 소켓·스레드 회수 |

### 세 번째 경로로 확인할 확장성

테스트 전용 팩토리로 TCP만 지원하는 `test.tcp` 경로를 등록한다. 아래 시험은 같은 분류기·정책·프레임 코드를 거쳐야 한다. P0의 X·Y 시험 앱과 별개로 자동 시험에서만 실행한다.

| ID | 시험 위치 | 합격 조건 |
|---|---|---|
| T10 | `RouteRegistryTest`, `TransferSessionTest` | 배포용 등록부의 키와 ID는 정확히 `direct=0`, `android-vpn=1`이다. 시험용 키·처리기를 주입하면 새 프레임 유형이나 분류기 수정 없이 세 경로가 양방향 왕복한다 |
| T11 | `RouteTableTest`, `TransferSessionTest` | 같은 키의 ID를 재접속 때 2에서 257로 변경한다. 선택은 유지되고 새 ID의 트래픽만 통과한다. 세대가 같아도 이전 시도의 패킷·응답은 거부한다 |
| T12 | `RouteHandshakeTest`, `RoutePolicyTest`, `RelayMuxTest` | 중복 키·ID, 누락·추가·미허용 키, 길이·개수 초과, 예약 ID·비트, 사용 중 삭제를 검증한다. `caps=1`인 경로의 UDP는 B에서 차단하고 A도 잘못 보낸 UDP를 거부한다. 다른 출구로 보내지 않는다 |
| T13 | `RelayMuxTest`, `TransferSessionTest` | 시험용 처리기만 포화·종료시킨다. 해당 경로의 지연 응답은 버리고 두 기본 경로의 세대와 기존 통신을 유지한다 |

**향후 실제 경로 추가 절차.** A에서 서버별 설정과 인증 정보를 관리하고 해당 B에게 허용한 고유 키·설명·지원 프로토콜·팩토리를 등록한다. TCP 스트림 전용 중계에는 IPv4 흐름을 TCP로 변환하고 응답 IP를 복원하는 어댑터가 필요하다. B는 사전 설정이나 별도 목록으로 받은 키·표시 이름을 선택 화면에 제공한다. v1은 지정한 키의 승인만 지원한다. 기존 IP·상태 형식을 쓰면 규격을 유지한다. 자동 검색, IPv6, 새 제어 메시지나 다른 데이터 형식이 필요하면 기능 또는 버전을 별도로 협상한다.

**시험 데이터 주의점.** [기존 Rust 시험](../tests/host/relay_smoke.py)은 WGNI 상향 필터가 차단하는 `10.0.2.2`를 쓴다. 이 시험은 유지하고 Rust와 Java를 함께 쓰는 시험에서는 필터가 허용하는 통제된 목적지를 사용한다. [기존 세션 시험][sessiontest]의 상향 패킷 단순 반송과 별도로, 출발·목적 주소와 포트를 뒤집은 정상 응답 및 잘못된 응답을 만든다.

## P7 · 구현 후 검사와 출시 판단

JDK 17, Android SDK 35와 Build Tools 35.0.0을 기준으로 저장소 루트에서 실행한다. `:relay-java:test`는 P2에서 모듈을 등록한 뒤에만 실행한다. 신규 혼합 시험은 [호스트 시험](../tests/host/run.sh)에 연결한다. 기존 PC 시험의 1바이트 표식은 실험용이었다. 공통 헤더의 호환성은 T04·T07·T10~T13에서 검증한다.

```sh
./gradlew :relay-java:test
./gradlew :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug
bash tests/host/run.sh
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
```

- **실기기 인수.** 두 브라우저 중 하나만 선택해 동일 서버를 열고, 재연결하면서 선택을 바꿔 출구도 바뀌는지 확인한다. UDP 에코를 따로 시험한다. YouTube Music을 선택해 새 곡 재생·탐색·백그라운드 재생 중 일반 YouTube와 브라우저를 함께 쓴다. 재생 여부와 별도로 실제 경로를 확인한다.
- **장애와 성능.** VPN을 끊고 새 요청으로 차단과 일반 연결 유지를 확인한다. 새 출구 재확인, 지원하는 무선 방식 간 각 방향의 전환·취소, 화면 꺼짐 30분 이상, Bluetooth 연결 상태 보조 기능 켬·끔을 비교한다. 기능을 끈 경우와 켠 경우를 같은 기기와 전송 방식에서 비교한다. 처리량, UID 지연·실패, 바인딩 실패, 경로별 바이트, 큐 폐기, ACK p95, CPU·메모리와 재생 중단을 기록한다.
- **진단과 개인정보.** `Fault`, `Diagnostics`, `ConnectionLog`의 사유 목록과 `LogText`를 함께 갱신한다. 정책 오류·협상 거절·VPN 차단을 구분하고 집계값만 남긴다. 릴레이 원본 로그를 포함해 IP·포트·도메인·앱 목록·UID·패킷과 자격 증명을 기록하지 않는다.
- **배포 전 확인.** [워크플로](../.github/workflows/)의 `test.yml`, `apk.yml`, `release.yml`에 신규 모듈 검사를 포함하고 `release-no-test.yml`의 검증 생략 경로를 검토한다. 미리보기 APK의 애플리케이션 ID가 바뀌면 A의 VPN 목록을 갱신한다. `README.md`와 신규 `docs/app-routing.md`에 설정 차이와 복구법을 적는다. [패키지 스크립트][package]에 안내 문서와 라이선스·변경 고지를 반영하고 APK에도 필요한 고지를 포함한다. 태그 전에 단독 APK와 ZIP 내 APK의 동일성, 기존 서명 인증서와 업데이트 가능 여부를 확인한다.
- **보류와 복구.** 오분류·무단 일반망 전환·필수 앱 차단이 한 건이라도 재현되면 해당 조합의 지원을 보류한다. 잘못된 출구를 발견하면 선택 앱을 먼저 중지하고 B의 공유를 끊는다. 사용자가 일반 경로를 허용할 때만 기능을 끄고 재연결한다. 기존 고정 코드와 DNS 설정은 보존한다. 이전 바이너리로 복구할 때 서명·버전·데이터 보존을 별도 확인한다.

[service]: ../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt
[transfer]: ../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt
[build]: ../android/aware/build.gradle
[package]: ../scripts/package.sh
[apkcheck]: ../scripts/check_apk.py
[manifest]: ../android/aware/src/main/AndroidManifest.xml
[settings]: ../android/aware/src/main/java/io/github/gys0821/wgni/SettingsActivity.kt
[main]: ../android/aware/src/main/java/io/github/gys0821/wgni/MainActivity.kt
[gradle]: ../settings.gradle
[rust]: ../scripts/build_relay.sh
[provider]: ../android/aware/src/main/java/io/github/gys0821/wgni/ProviderRoute.kt
[wire]: ../android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt
[tun]: ../android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt
[classic]: ../android/aware/src/main/java/io/github/gys0821/wgni/ClassicBatcher.kt
[coded]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedSender.kt
[dns]: ../android/aware/src/main/java/io/github/gys0821/wgni/DnsCache.kt
[auto]: ../android/aware/src/main/java/io/github/gys0821/wgni/AutoProvider.kt
[tests]: ../android/aware/src/test/java/io/github/gys0821/wgni/
[sessiontest]: ../android/aware/src/test/java/io/github/gys0821/wgni/TransferSessionTest.kt
[owner]: ../android/aware/src/routeProbe/java/io/github/gys0821/wgni/ConnectionOwnerProbe.kt
[tcp]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedTcp.kt
