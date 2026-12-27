# WGNI Aware 앱별 VPN 코드 작성 계획

기준은 WGNI Aware 0.6.2(16), `work`의 [51a4349](https://github.com/gys0821/wireless_gnirehtet/tree/51a43490f5b5b6caf91d07a252a4c0cac6330c4f)다. 작업 브랜치는 `feature/per-app-vpn`이다. 첨부안 `WGNI_Per_App_VPN_Implementation_Plan_ko.md`의 P0~P7과 T01~T09를 유지했다. 아래의 새 클래스명과 바이트 값은 구현 제안이다.

**첫 변경은 실기기 검증용 계측이다.** [P0 검증표](per-app-vpn-p0.ko.md)에서 A의 두 출구와 B의 앱 식별을 모두 확인할 때까지 무선 규격을 바꾸지 않는다. 현재는 계획 단계이며 실기기 결과는 없다.

## 목표와 동작 기준

수신 기기 B에서 앱을 고른다. B는 자체 인터넷이 없어도 되므로 [LinkService.vpnBuilder][service]가 모든 앱의 IPv4를 받는 구조를 유지한다. 앱 허용 목록으로 미선택 앱을 TUN 밖으로 내보내면 그 앱들은 A의 일반망도 사용할 수 없다. 분리는 B의 TUN을 읽은 뒤에 수행한다.

| B에서 확인한 소켓 소유자 | A의 처리 | 외부 VPN이 준비되지 않았을 때 |
|---|---|---|
| 선택 앱의 UID | WGNI 내장 Java 릴레이가 외부 VPN에 바인딩한 소켓으로 송신 | 해당 흐름을 차단하고 일반 릴레이로 보내지 않는다 |
| 확인된 나머지 UID | 기존 Termux Rust 릴레이 `127.0.0.1:31416` 사용 | 일반망과 공유 연결이 살아 있으면 계속 통신한다 |
| 알 수 없음 | B에서 한 번 재조회한 뒤 미확인이면 폐기 | 동일하게 차단한다 |

일반 출구는 **Termux UID의 실제 네트워크**다. A는 시험할 WGNI만 외부 VPN 허용 목록에 넣고 Termux는 제외한다. 기존 [README의 전체 VPN 공유 안내](../README.md#connect-the-devices)와 설정이 다르다. A의 WGNI가 보는 기본망이나 HTTP 204 응답만으로 Termux의 출구를 입증할 수 없다.

지원 범위는 B의 현재 사용자 프로필과 비단편 IPv4 TCP·UDP다. 공용 시스템 DNS는 소유자가 확인되면 일반 경로를 쓸 수 있다. 다른 앱이 대신 연 소켓은 실제 소유 UID를 따른다. 앱의 모든 이름 조회, 다른 프로필, 캐스트 기기, URL별 선택, IPv6 및 기존 TCP 연결의 출구 변경은 보장하지 않는다. B의 VPN 권한이 해제되거나 공유가 종료되면 WGNI의 차단도 끝난다.

## 작업 단위와 병합 순서

| 순서 | 변경 단위 | 다음 단계로 넘어가는 조건 |
|---|---|---|
| P0 | 전용 시험 APK, A의 소켓 바인딩과 B의 UID 조회 계측 | 두 출구 구별, 잘못된 출구 송신과 오분류 각각 0건, 정상 통신 성공 |
| P1 | B의 정책 저장·해석·선택 화면과 A의 허용 설정 | T01·T02 통과, 사용자 진입점은 비공개 |
| P2 | 순수 JVM 릴레이, Android VPN 감시·바인딩 | T05 및 실제 TCP·UDP 왕복과 VPN 단절 시험 통과 |
| P3 | 분리 협상과 송수신 규격, 구버전 호환 | T04 통과, 거절 시 IP 전송 0건, 기능을 끈 경우 기존 바이트 일치 |
| P4 | P1~P3 통합, 고정 Wi-Fi Aware에서 첫 종단 간 시험 | T03·T06·T07 통과, 선택을 바꾸면 두 앱의 출구가 서로 교환됨 |
| P5 | 고정 Bluetooth Classic → LE Long Range 순서로 확대 | T08 통과, 혼합 전송·포화·세대 변경 중 오분류 0건 |
| P6 | 자동 선택, WG03 전환, 재시도와 종료 처리 | T09 및 양방향 전환·취소·타이머·권한 회수 통과 |
| P7 | 성능 비교, 실기기 인수, CI·패키지·서명·안내 | 필수 기능과 기존 모드 회귀 시험 통과, 배포 근거 확보 |

P0 후 아래 인터페이스를 정하고 P1·P2·P3을 병행한다. P3은 코덱과 협상 함수를 독립 시험하고, 세 작업이 공유하는 `Transfer`와 `LinkService`의 실제 데이터 경로 연결은 P4에서 합친다. P4부터 검증된 조합만 시험판에 노출한다. 지원하지 않는 조합에서는 분리 요청을 명시적으로 거절한다.

### 먼저 고정할 인터페이스

| 수명 | 데이터와 담당 코드 | 폐기 시점 |
|---|---|---|
| 사용자 세션 | `LinkService`가 B의 불변 `AppRoutePolicy`와 A의 허용 여부를 역할별로 보관한다. 재검색·전환 중에도 같은 정책을 쓴다. | 수동 종료, 타이머, 권한 회수, 대상 앱 변경 |
| 무선 연결 시도 | `Transfer`마다 협상 결과, `FlowKey` 기반 흐름표, 대기열과 취소 토큰을 새로 만든다. 후보와 현재 연결은 별도 소유자를 갖는다. | 시도 종료 시 조회 결과·큐·이전 응답을 무효화한다 |
| A의 VPN 세대 | `VpnEgressMonitor`가 확인한 `Network`와 준비 상태를 현재 시도의 `epoch`에 연결한다. | 소실·교체·차단·바인딩 실패 시 송신 권한부터 폐기한다 |
| 패킷 | `OwnedPacket`은 유효 IP 바이트만 소유한다. `Route`는 이미 기본망 진단에 쓰이므로 패킷 경로는 `PacketRoute`로 분리한다. | 큐 진입 성공 후 소비자가, 거절 시 호출자가 반환한다 |

세션, 시도, VPN 세대는 별도로 비교한다. 예를 들어 두 후보가 같은 세대 번호를 갖더라도 한 후보의 종료가 다른 후보의 소켓을 닫아서는 안 된다.

## P0 · 첫 네 커밋의 범위

1. **시험 빌드 격리.** [android/aware/build.gradle][build]과 [scripts/package.sh][package]를 보면 배포 ZIP도 `assembleDebug`를 쓴다. `src/routeProbe/`를 신설하고 `-PwgniPreview=routeprobe -PwgniRouteProbe=true`를 명시한 경우에만 계측 소스를 포함하는 방안을 쓴다. 일반·미리보기 기본 APK에는 시험 화면과 계측 구현이 없음을 [check_apk.py][apkcheck]와 빌드 조합 시험으로 확인한다. 이 옵션은 아직 구현 전이다.
2. **A의 소켓 시험.** `VpnBindProbe`에서 실제 릴레이가 쓸 `SocketChannel`과 `DatagramChannel`을 열어 연결 전에 각각 `Network.bindSocket`을 적용한다. 같은 서버에 보낸 Termux 요청과 출구를 대조한다. VPN 해제·교체, 연결 중 바인딩 실패, 기존 무선 공유와의 공존을 확인한다. WGNI 전체 프로세스의 네트워크를 변경하지 않는다.
3. **B의 소유자 시험.** [Transfer.receive][transfer]의 `attempt.attach` 내부에서 `Frames.allowed` 직후 계측한다. 시험용 `ConnectionOwnerProbe`에 시계와 UID 조회기를 주입해 지연·실패·권한 회수 시험을 작성한다. 두 시험 앱의 실제 소켓 기록과 `ConnectivityManager.getConnectionOwnerUid` 결과를 대조한다. 지정된 시험 트래픽만 허용하고 미확인 패킷은 보내지 않는다.
4. **결과 판정.** [검증표](per-app-vpn-p0.ko.md)를 복사해 OS와 전송 방식별 집계 결과를 기록한다. 잘못된 출구, UID 오분류 또는 필수 통신 실패가 있으면 해당 조합의 구현을 보류하고 P0에서 원인을 분리한다. PC의 모의 릴레이 결과로 Android의 출구 분리를 판정하지 않는다.

## P1 · 설정과 세션 정책

- [AndroidManifest.xml][manifest]에 `MAIN`·`LAUNCHER` 대상 `<queries>`와 외부에 공개하지 않는 `AppRouteActivity`를 추가한다. 전체 앱 조회 권한 없이 실행 가능한 앱을 패키지별로 묶는다. 검색, 선택 우선 정렬, 아이콘·이름·패키지, 복수 선택과 취소를 지원하고 목록과 아이콘은 작업 스레드에서 읽는다.
- `AppRouteStore.kt`는 기존 `choices`의 `receiver_app_routes_v1` 키에 버전·활성 여부·패키지·서명 정보를 한 번에 저장한다. A의 허용은 별도 키로 둔다. 두 설정 모두 기본값은 꺼짐이다. UID는 저장하지 않는다. 설정 없음과 손상을 구분하고 활성 상태의 빈 목록은 거절한다. 기능 끄기는 별도 동작으로 둔다.
- `AppRouteResolver.kt`는 [LinkService.onStartCommand][service]에서 DNS 설정을 확정하는 시점에 현재 사용자의 UID와 서명 이력을 확인한다. 같은 UID의 앱은 함께 처리됨을 표시한다. 서명 불일치·누락·손상 시 연결을 막는다. 앱 교체·삭제·UID 변경은 정책을 무효화하고 복구 시도보다 먼저 세션을 끝낸다.
- [SettingsActivity][settings]와 `res/layout/settings.xml`의 수신 DNS 다음에 편집 영역을 둔다. [MainActivity][main]와 `main.xml`에는 B의 선택 수·상태와 바로가기를 표시한다. 시작 요청 시 편집을 잠그고 저장 직전에 유휴 상태를 재검사한다. 준비·복구·전환 중에도 잠금을 유지한다. 변경한 목록은 다음 연결부터 적용한다. `values`, `values-ko`, `values-zh`에 `app_routes.xml`을 추가한다.
- A의 ‘B의 앱별 VPN 요청 허용’에는 신뢰하는 기기에만 허용하라는 안내를 둔다. A는 B의 UID를 직접 확인할 수 없고 내부망까지 공유될 수 있다. 새 VPN이 나타나면 A가 현재 출구를 다시 확인할 수 있는 동작을 제공한다.

## P2 · A의 외부 VPN과 릴레이

1. [settings.gradle][gradle]에 `:relay-java`를 등록하고 `:aware`가 의존한다. [기존 Rust 빌드][rust]와 같은 gnirehtet v2.5.1 `67e1faf`에서 Java 릴레이 부분만 검토·이식한다. CLI·ADB·새 로컬 리스너는 제외한다. 원본 라이선스와 변경 내역은 [upstream](../upstream/README.md)에 남긴다.
2. JVM 쪽 `Router`·`Client`의 패킷 입출력과 채널 생성기를 분리한다. `VpnRelay.trySend(packet, epoch)`, `stopEpoch(epoch)`, `close()`와 세대가 붙은 응답 콜백을 둔다. 인스턴스는 시도 전용이다. 큐 입력·중단 시 selector를 깨우고 소켓·버퍼를 회수한다. 흐름 수·할당량·유휴 시간을 제한하고 MTU 1500에서 큰 응답을 시험한다.
3. Android 쪽 `VpnSocketBinder`를 채널 생성기에 주입한다. 연결 전 TCP와 UDP 소켓을 해당 VPN에 묶고, 생성 전·연결 완료 후·실제 송신 전에 세대를 검사한다. 실패하면 채널을 닫고 그 VPN 세대만 중단한다. Aware 무선 소켓의 기존 바인딩과 B의 `protect`는 그대로 둔다.
4. [ProviderRoute][provider]는 기존 공유 가능 여부에 사용한다. `VpnEgressMonitor`는 `NetworkRequest`에서 기본 `NET_CAPABILITY_NOT_VPN` 조건을 제거하고 `TRANSPORT_VPN`을 지정한 뒤 별도 콜백을 등록한다. 같은 `Network`의 기능·경로·차단 상태를 직렬로 모은다. 인터넷 기능, IPv4 기본 경로와 예외, 차단 해제, 사용자 확인과 바인딩을 검증할 때까지 차단한다. 이전 네트워크의 지연 콜백을 무시한다. 같은 `Network` 안의 서버나 국가 변경까지 자동 검증한다고 표시하지 않는다.
5. 현재 [LinkService.monitor][service]는 기본망이 잠시 사라지면 `pauseUntil → closeAttempt`로 공유까지 닫을 수 있다. 분리 연결에서 VPN 변화만으로 일반 릴레이와 무선을 닫지 않도록 분기한다. VPN 장애는 전송 권한 무효화 → 이전 큐·소켓·응답 폐기 → 상태 통지 순으로 처리한다. 실제 일반 릴레이·무선 장애와 수동 종료에는 기존 복구·종료 절차를 적용한다.

## P3 · 연결 협상과 SPLIT v1

[Transfer.serve·receive][transfer]에 `SplitHandshake`를 연결하고 [PeerWire][wire]에 `RouteFrameCodec`을 둔다. 인증, WG01~WG03 인사, 공유 창·토큰 검사, 대기용 PROBE와 기존 제어값 1~9를 유지한다. 기능을 끄면 기존 `WINDOW_ACK`와 IP 전송 바이트가 그대로여야 한다.

| 구간 | 제안 형식 | 처리 규칙 |
|---|---|---|
| B → A 요청 | `0A 01` | 활성 정책이면 ACK 대신 전송한다. 최초 연결부터 `enhanced`가 필수다 |
| A → B 승인·거절 | `0B 01` 또는 `0C reason` | 허용 꺼짐 1, 버전 불일치 2, 미지원 전송 3으로 구별한다 |
| A → B 상태 | `12 state epoch` | 0은 차단, 1은 준비다. 첫 상태 전에는 선택 앱을 차단한다 |
| B → A 패킷 | `10 IPv4` 또는 `11 epoch IPv4` | 일반은 Rust, VPN은 준비 상태와 세대가 일치할 때만 Java에 전달한다 |
| A → B 응답 | 기존 IPv4 | A가 릴레이 출처와 역방향 흐름을 확인하고 B가 활성 흐름과 대조한다 |

표의 제어값은 16진수다. `epoch`는 시도 안에서 재사용하지 않는 4바이트 부호 없는 빅엔디언 값이다. VPN 소실과 재개 시 갱신한다. 승인 후 A의 `admit()` → Termux ID 4바이트 → B의 TUN 연결 → WG03이면 READY → 데이터·상태 순서를 지킨다. 승인과 VPN 준비는 구분한다. 거절·시간 초과·구버전 EOF에는 IP를 보내지 않고 일반 모드로 재시도하지 않는다.

`PeerWire.read`는 길이와 경로 정보를 함께 반환하도록 확장한다. 표식과 IP를 같은 쓰기 잠금 안에서 전송하고, 잘린 프레임·표식 누락·잘못된 방향·길이·버전은 연결 오류로 처리한다. 형식이 정상인 이전 세대 패킷은 개별 폐기한다. 상태 역전으로 이전 세대를 다시 열 수 없게 한다. 앱 이름·패키지·UID는 전송하지 않는다.

**UDP 포트 재사용은 규격 확정 전에 검증한다.** 하향 IPv4에 세대나 흐름 번호가 없으면 같은 5튜플을 다른 앱이 재사용할 때 늦은 UDP 응답을 구별하기 어렵다. B는 소유자가 바뀐 키를 즉시 격리하고 A는 최종 송신 직전까지 원래 릴레이·시도·세대를 확인한다. T03·T06·T07에서 이전 응답과 새 요청을 교차시켜 검증한다. 안전한 재사용을 입증하지 못하면 해당 키의 재사용을 차단하고, 흐름 식별자를 양방향으로 전달하는 규격까지 검토한 뒤 지원 여부를 결정한다.

## P4 · 고정 Wi-Fi Aware 통합

### B의 상향 분류

1. [LinkService.newTransfer][service]에서 확정 정책을 주입한다. [Transfer.receive][transfer]에서 `Frames.allowed` 직후, `dnsCache.onQuery` 전에 `FlowClassifier`를 호출한다. 기능을 끈 경우 UID 조회와 신규 큐를 모두 건너뛴다. TUN의 `10.0.0.2/32`, `0.0.0.0/0`, MTU 1500, DNS 설정을 유지한다.
2. `FlowKey`는 프로토콜과 B의 원래 출발·목적 IP 및 포트로 만든다. TCP는 새 SYN에서 UID를 확인하고 재전송은 같은 판정을 쓴다. 양방향 FIN·RST·유휴 만료를 관리하고 이전 시도의 중간 패킷으로 흐름을 만들지 않는다. UDP·QUIC은 처음에는 매 패킷을 조회한다. 미확인은 차단하고 권한 상실은 세션을 중단한다.
3. [TunnelSession.readPackets][tun]는 배열을 재사용하므로 보류 전에 유효 바이트를 복사한다. TUN 읽기 스레드에서 잠들지 않고 흐름별 순서를 보존한다. 초기값은 20ms 후 재조회 1회, 100ms 만료, 흐름당 8개, 전체 256개 또는 512KiB 중 먼저 도달하는 한도다. 초과·만료 시 해당 흐름을 차단하고 P0 측정치로 조정한다.
4. VPN이 차단된 동안의 패킷을 다음 세대로 이월하지 않는다. 복구 시 새 흐름만 연다. 공용 DNS 판정은 확인된 소유자를 근거로 하며 UDP 53번 포트만으로 일반 경로를 허용하지 않는다.

### A의 상향 분배와 하향 검증

- [Transfer.serve][transfer]의 작업 스레드 두 개는 이미 무선·Rust 입력을 읽는다. 새 `RelayMux`는 Java 릴레이 콜백, 경로별 제한 큐와 단일 하향 송신 작업자를 소유한다. 큐가 가득 차면 해당 경로에서만 폐기하고, 제어 메시지는 데이터 큐 밖에서 처리한다. VPN 릴레이 오류를 전체 `Transfer.fail`로 전파하지 않는다.
- A에서 상향 `Frames.allowed`를 다시 적용한다. 송신 전에 시도·5튜플·릴레이·세대를 등록해 즉시 돌아온 응답도 검사한다. 하향은 헤더·길이·역방향 키·목적지 `10.0.0.2`를 별도로 검사한다. 상향용 `allowedDestination`은 이 목적지를 거부한다.
- 두 응답 큐를 공정하게 비우고 흐름 내 순서를 보존한다. 무선에 쓰기 직전에도 세대를 다시 검사한다. B는 `deliver`와 TUN 재시도 전에 현재 시도와 활성 흐름을 확인한다. 경로별 통계는 IP 바이트로 집계한다.

## P5 · Bluetooth 두 방식

| 대상 | 변경점과 회귀 위험 |
|---|---|
| [ClassicBatcher][classic]·`BluetoothRelay` | 원본 IP 경계와 패킷별 경로·세대를 함께 보관한다. 혼합 배치의 인코딩 길이와 버퍼 한도를 검사한다. 분리 모드에서는 추가 ACK 미리 읽기를 끄고 응답을 하나씩 검증한다 |
| [CodedSender][coded]·`CodedTcp`·`CodedQueueBudget` | 재정렬과 TCP 분할 후까지 메타데이터를 유지한다. IP 검사 후 최종 쓰기에서 인코딩한다. 상향의 추가 1·5바이트를 큐와 송신 예산에 반영한다. 기존 `send() == 0`은 송신기를 닫으므로 세대 만료 폐기에 별도 결과를 쓴다 |
| [DnsCache][dns]·`CodedDnsQueries`·`CodedTunRetry` | 분리 모드에서 캐시 응답과 중복 병합을 끈다. `isQuery`와 `isReply`를 캐시와 독립시켜 DNS 우선 전송과 TUN 재시도 판정을 유지한다. 일반 연결과 전환 후보 양쪽에 적용한다 |

기존 Bluetooth 인증·암호화 형식은 유지한다. 혼합 배치 중 일부만 만료된 경우, 포화된 큐의 종료, 대형 패킷 분할 사이의 상태 변경을 시험한다. 경로 표식이 기존 `TrafficSample`의 IP 바이트 수를 늘리지 않아야 한다.

## P6 · 복구와 종료

- [LinkService][service]의 `newTransfer`, `ReceiverMove.open`, `startProvider`, `standbyListeners`와 [AutoProvider.Candidate.newTransfer][auto] 모두 같은 세션 정책을 전달한다. 보조 PROBE에서는 데이터를 열지 않는다. 실제 후보 연결에서 분리를 다시 협상한다.
- **분리 모드의 전송 방식 전환은 WG03에서 먼저 지원한다.** 기존 WG02의 `beginSwitch`는 후보 승인 전에 `closeAttempt()`를 호출한다. 분리 모드에서는 이 전환을 노출하지 않고 기능을 끈 경우 기존 전환을 보존한다. WG03에서 B는 승인과 릴레이 ID 확인 후 `ReceiverMove.takeTunnel`에서 경로를 넘긴다. A는 READY를 받은 후보의 연결이 확정된 뒤 이전 시도를 닫는다.
- 승인 전 후보 거절·취소는 기존 연결을 유지한다. 기존 링크가 이미 끊겼으면 TUN과 정책을 유지한 채 데이터를 버리고 같은 정책으로만 재연결한다. 새 시도에는 이전 흐름·대기 결과·응답을 넘기지 않는다.
- 수동 종료·타이머·권한 회수·대상 앱 교체 중복을 시험한다. `requestStop`에서 송신을 막고 `Transfer.close`에서 시도 자원을, `LinkService.release`에서 감시·정책·TUN을 한 번씩 해제한다. 정책 오류는 `disconnected`의 자동 복구보다 먼저 처리한다.

## 검증 항목과 P7 출시 판단

기존 [JUnit·Robolectric 시험][tests]에 가짜 시계, 소유자 조회기, 네트워크 이벤트, 두 릴레이와 무선 출력을 주입한다. 전송량 합계 외에 패킷별 실제 도착 큐와 폐기 이유를 확인한다.

| ID | 시험 위치 | 필수 검증 |
|---|---|---|
| T01·T02 | `SettingsUiTest`, 신규 `AppRouteResolverTest` | 기본 꺼짐, 저장·취소·재시작, 잠금 경쟁, 빈 목록·손상, 공유 UID·서명 변경·삭제 후 UID 재사용 |
| T03 | 신규 `FlowClassifierTest` | 동일 서버의 두 앱, TCP 재전송·종료, 비연결 UDP·포트 재사용, 미확인·시간 초과·버퍼 재사용 |
| T04 | `PeerWireTest`, 신규 `SplitHandshakeTest` | 구버전 양방향 조합, 잘린 프레임과 잘못된 방향, 상태 역전, 기존 전송 바이트 보존 |
| T05 | 신규 `VpnEgressMonitorTest`, `AwareTest` | 새 Network 뒤 늦은 이전 소실, 바인딩 실패, 기본망 일시 소실 중 일반 공유 유지 |
| T06·T07 | 신규 `RelayMuxTest`, `TransferSessionTest` | 큐 포화, 이전 세대·틀린 릴레이 응답 폐기, VPN 장애 중 일반 기존·신규 통신, 협상 실패 시 무송신 |
| T08 | `ClassicBatcherTest`, `CodedSenderTest`, `CodedAckTransferTest` | 혼합 배치·우선순위·분할 후 경로와 순서, DNS·ACK 지연, 오래된 항목 폐기 후 송신 지속 |
| T09 | `TunnelSessionTest`, `DirectServiceTest`, `AutoProviderTest`, `StandbyProbeTest`, `StandbyProviderTest` | 후보 경쟁과 취소, 전환 중 TUN 재사용, 늦은 쓰기, 타이머·권한 회수, 종료 후 소켓·스레드 회수 |

**시험 데이터 주의점.** [기존 Rust 시험](../tests/host/relay_smoke.py)은 WGNI 상향 필터가 차단하는 `10.0.2.2`를 쓴다. 이 시험은 유지하고 Rust와 Java를 함께 쓰는 시험에서는 필터가 허용하는 통제된 목적지를 사용한다. [기존 세션 시험][sessiontest]의 상향 패킷 단순 반송과 별도로, 출발·목적 주소와 포트를 뒤집은 정상 응답 및 잘못된 응답을 만든다.

### 구현 후 실행할 검사

JDK 17, Android SDK 35와 Build Tools 35.0.0을 기준으로 저장소 루트에서 실행한다. `:relay-java:test`는 P2에서 모듈을 등록한 뒤에만 실행한다. 신규 혼합 시험은 [호스트 시험](../tests/host/run.sh)에 연결한다.

```sh
./gradlew :relay-java:test
./gradlew :aware:assembleDebug :aware:testDebugUnitTest :aware:lintDebug
bash tests/host/run.sh
python3 scripts/check_apk.py android/aware/build/outputs/apk/debug/aware-debug.apk
```

- **실기기 인수.** 두 브라우저 중 하나만 선택해 동일 서버를 열고, 재연결하면서 선택을 바꿔 출구도 바뀌는지 확인한다. UDP 에코를 따로 시험한다. YouTube Music을 선택해 새 곡 재생·탐색·백그라운드 재생 중 일반 YouTube와 브라우저를 함께 쓴다. 재생 여부와 별도로 실제 경로를 확인한다.
- **장애와 성능.** VPN을 끊고 새 요청으로 차단과 일반 연결 유지를 확인한다. 새 출구 재확인, 지원하는 무선 방식 간 각 방향의 전환·취소, 화면 꺼짐 30분 이상, Bluetooth 연결 상태 보조 기능 켬·끔을 비교한다. 처리량, UID 지연·실패, 바인딩 실패, 경로별 바이트, 큐 폐기, ACK p95, CPU·메모리와 재생 중단을 기록한다.
- **진단과 개인정보.** `Fault`, `Diagnostics`, `ConnectionLog`의 사유 목록과 `LogText`를 함께 갱신한다. 정책 오류·협상 거절·VPN 차단을 구분하고 집계값만 남긴다. 릴레이 원본 로그를 포함해 IP·포트·도메인·앱 목록·UID·패킷과 자격 증명을 기록하지 않는다.
- **배포 전 확인.** [워크플로](../.github/workflows/)의 `test.yml`, `apk.yml`, `release.yml`에 신규 모듈 검사를 포함하고 `release-no-test.yml`의 검증 생략 경로를 검토한다. 미리보기 APK의 애플리케이션 ID가 바뀌면 A의 VPN 목록을 갱신한다. `README.md`와 신규 `docs/app-routing.md`에 설정 차이와 복구법을 적는다. [패키지 스크립트][package]에 안내 문서와 라이선스·변경 고지를 반영하고 APK에도 필요한 고지를 포함한다. 태그 전에 단독 APK와 ZIP 내 APK의 동일성, 기존 서명 인증서와 업데이트 가능 여부를 확인한다.
- **보류와 복구.** 오분류·무단 일반망 전환·필수 앱 차단이 한 건이라도 재현되면 해당 조합의 지원을 보류한다. 잘못된 출구를 발견하면 선택 앱을 먼저 중지하고 B의 공유를 끊는다. 사용자가 일반 경로를 허용할 때만 기능을 끄고 재연결한다. 기존 고정 코드와 DNS 설정은 보존한다.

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
