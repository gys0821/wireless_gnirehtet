# 장거리 Bluetooth LE에서 연결과 데이터 전송을 유지하는 방법

기준은 [`feature/long-range-ack-0.6.1`의 87482d4](https://github.com/gys0821/wireless_gnirehtet/tree/87482d4bf05f98ff90e1a96462dba54593fcd990)와 [수정 없이 빌드하는 gnirehtet v2.5.1](../scripts/build_relay.sh)이다. A는 인터넷 제공 기기, B는 수신 기기다. 0.6.2에는 아래 여섯 변경이 포함된다. 무선 경합 완화, 짧은 응답 우선 송신, B의 S=8 재요청, TUN 쓰기 재시도, CoC 송신 크기 반영, WG03 조기 재광고가 대상이다. 이 여섯 변경은 릴레이, WGB2 형식, WG01·02·03 제어 값, VPN MTU 및 권한을 그대로 유지한다. **실기기에서 거리가 늘어났는지는 아직 측정하지 않았다.**

## 현장에서 확인할 효과와 비용

| 현장에서 보이는 증상 | 적용한 동작 | 효과를 판단할 지표 | 감수할 비용 |
|---|---|---|---|
| 가까이서 연결하면 유지되지만 멀리서 시작하기 어렵다 | 자동 모드에서 A의 초기 Classic 보조 검색 부하를 줄인다 | 거리별 첫 HTTPS 성공률과 실패 단계 | Classic 첫 연결 지연 |
| 장거리 LE 단독보다 자동 모드에서 더 자주 끊긴다 | LE가 살아 있는 동안 단순 품질 저하로 Classic 보조 검색을 강화하지 않는다 | 시간당 단절, 양방향 실효 속도, 전환 시간 | Classic 전환 준비가 늦어질 수 있다 |
| 대용량 다운로드 중 새 페이지가 멈춘다 | B의 DNS 질의와 A의 DNS 응답·SYN-ACK에 제한적으로 우선권을 준다 | DNS 8초 초과율, 첫 응답 시간, ACK 지연 | 같은 흐름의 뒤쪽 ACK와 본문이 늦어질 수 있다 |
| VPN 드롭 직후 특정 TCP 연결만 멈춘다 | B의 TUN에 쓰지 못한 TCP 패킷을 짧게 보존하고 재시도한다 | 최종 드롭, 재시도 성공, 연결별 정체 | 다른 흐름과 제어 메시지 읽기가 잠시 지연된다 |
| 특정 기기 조합에서만 쓰기 지연이 크다 | A의 CoC 최대 송신 크기와 암호화 후 크기를 맞춘다 | 실제 쓰기 시간, 전력, 파일 전송 시간 | 분할 계산이 늘고 기기에 따라 효과가 없다 |
| 연결 후 B의 코딩 선호도 설정이 일시적으로 실패한다 | 상태가 양호한 같은 GATT에서 S=8을 한 번 더 요청한다 | PHY 오류 번호와 연결 유지율 | GATT 명령이 추가된다 |
| B만 먼저 끊김을 감지한다 | WG03에서 A가 무응답을 확인하고 같은 세션의 LE 광고를 미리 연다 | 복구 기한 내 첫 HTTPS 성공률 | 기존 CoC와 광고가 경합할 수 있다 |

**시험 순서**는 실패 단계 기록 → 무선 경합 비교 → 작은 응답 우선 전송을 권한다. TUN 재시도는 드롭이 관측된 기기에서, 크기 조정은 소켓 경계가 맞는 기기에서 별도로 시험한다. 모든 변경을 한 번에 켜면 어느 변경이 효과를 냈는지 구분하기 어렵다.

두 기기에 같은 고정 코드를 저장하고 **장거리 블루투스 LE**를 직접 선택하면 Classic 보조 검색을 제외하면서 자동 재연결을 시험할 수 있다. 다른 무선 방식으로 전환하는 WG03 기능은 이 조건에서 사용할 수 없다.

## 1. 무선 거리와 연결 성공률

### 이미 쓰는 기능과 한계

- [CodedLink.kt][link]의 `CodedDiscovery`는 주·보조 채널 모두에 LE Coded를 지정해 연결 가능한 확장 광고를 보낸다. A는 첫 연결에 100 ms 광고 간격과 `TX_POWER_HIGH`를, B는 서비스 UUID 필터와 저지연 스캔을 요청한다. [Android 광고 설정][adv]에서 160 단위는 최소 간격이고 HIGH는 최대 요청값이다. 이 값은 연결 후 데이터 송신 출력을 나타내지 않는다.
- B는 GATT로 송수신 PHY가 **둘 다** Coded인지 확인한 뒤 LE L2CAP CoC를 연다. B는 연결 설정 중, A는 인증과 세션 승인 후 [기존 연결의 GATT 서버][provider]에서 S=8을 요청한다. 따라서 최초 광고나 인증 단계에서 이미 실패했다면 A의 S=8 요청까지 도달하지 못한다.
- S=8은 더 많은 심벌로 정보를 보내 수신 오류에 견디는 대신 전파를 더 오래 점유한다. Coded 데이터의 명목 비트율은 S=8에서 125 kbit/s, S=2에서 500 kbit/s다. 실제 앱 처리량은 헤더, 양방향 교환, 재전송, 연결 이벤트에 따라 달라진다. [Android의 PHY 설정][phy]은 선호도 요청이다. 콜백에서 Coded를 확인해도 어느 쪽이 S=8을 실제 사용했는지는 알 수 없다.

**두 방향 중 약한 쪽이 통신 거리를 제한한다.** B에서 보이는 RSSI는 주로 A → B의 단서다. B → A의 연결 요청과 응답이 A에 도착해야 한다. 두 폰의 좌우 위치와 역할을 각각 바꿔 보고, 몸에 가린 경우와 장애물 없이 같은 높이에 놓은 경우를 나눠 측정한다. 가령 장애물을 피해서 양방향에 실제로 3 dB의 여유를 얻었다면 경로 손실 지수 3인 단순 모델에서 거리 비는 `10^(3 / (10 × 3)) ≈ 1.26`이다. 이는 배치 효과를 이해하기 위한 예시이며 이 코드가 얻은 이득은 아니다.

### B의 S=8 요청이 일시적으로 실패할 때

[CodedLink.kt][link]의 `onPhyUpdate`는 실패를 기록하고 이미 확인된 연결에서는 PHY를 다시 읽는다. B에는 이미 [CodedPolicy.retryConnection][policy]의 GATT 재연결과 [CodedLink.retryRead][link]의 초기 PHY 읽기 재시도가 있다. B에서도 A처럼 **송신 코딩 선호도를 한 번 더 요청한다**.

1. 최초 요청에 이어 `GATT_CONNECTION_CONGESTED` 또는 `GATT_FAILURE`가 관측되면 재시도 후보로 표시한다. 콜백은 상대의 변경에도 발생하므로 요청 성공이나 거절로 단정하지 않는다. 이후 정상 Coded 업데이트가 오면 예약을 취소한다.
2. 같은 GATT 객체가 살아 있고 양방향 Coded 확인과 인증을 마친 상태에서만, 실패 후 최소 5초가 지난 뒤 전송 상태가 양호할 때 한 번 재요청한다. RSSI 읽기 중이거나 쓰기 정체가 5초 이상이거나 마지막 수신이 20초 이상 지났으면 건너뛴다. 실패 후 30초 안에 기회가 없으면 폐기한다.
3. 권한 오류, 미지원, 종료, 교체된 연결에는 적용하지 않는다. 실제 PHY가 Coded를 벗어나면 기존 실패 처리를 유지한다. 첫 설정의 10초 PHY 확인 기한과 스캔 예산도 유지한다. 이 변경이 도울 수 있는 구간은 **일단 Coded 연결을 맺은 이후**다.

초기 PHY 확인에서 한 방향만 Coded로 보고되는 기기는 [기존 동작][linktest]대로 CoC를 열지 않는다. 광고 자체가 보이지 않는 지점에서는 이 재시도가 작동하지 않는다. A는 [광고 콜백][adcallback]에서 받은 마지막 유효 출력값을 dBm으로 표시한다. B는 스캔 요청부터 조건에 맞는 첫 광고를 찾기까지의 시간과 그때의 신호 세기를 따로 남긴다. 각 시도의 검색 시간에는 스캐너 등록이 포함된다. 검색 제한으로 시작 전에 기다린 시간은 제외한다. 연결 중 최신 RSSI와 15초가 지난 측정값은 구분한다.

### 자동 모드에서 같은 블루투스 컨트롤러의 부하 줄이기

기준 코드의 WG03에서 Classic 대기가 가능할 때의 동작을 살펴보자. [LinkService.checkQuality / updateStandby][service] → [AutoProvider.setStandby][auto] → [ClassicLink][classic] → [ClassicBeacon.setFast][beacon] 경로로, LE 쓰기가 10초 이상 막히거나 통신이 지연되면 Classic용 BLE 1M 광고와 허용된 스캔도 저지연 모드로 바뀔 수 있다. 실제 경합 정도는 칩셋에 달려 있다. Classic의 본격적인 역방향 탐색은 일치하는 광고가 있어야 시작한다.

- A에서는 활성 전송이 Coded일 때 품질 경고만으로 Classic 보조 무선 활동을 높이지 않는다. RFCOMM 수신과 저전력 광고·스캔, 실패한 리스너 복구는 유지한다. B에서도 같은 조건이고 전환 요청이 없으면 주기적인 강화 신호를 생략한다.
- 사용자가 전환을 선택했거나 인증된 보조 검색이 도착했거나 실제로 끊겼을 때는 기존 집중 대기를 유지한다. 기존 바이트 7에는 요청 사유가 없으므로 이전 버전의 B가 보낸 강화 요청도 그대로 처리한다. 새 제어 바이트는 필요 없다.
- 보조 검색 모드 변경은 16초 간격 제한을 받는다. 새 리스너를 만들거나 30초 강화 기간이 끝났을 때에도 실제 적용 모드를 갱신한다. 요청 시점과 실제 재시작 시점을 따로 측정하고, 광고만 가능한 A와 스캔도 가능한 A를 구분한다.

**초기 탐색**에서 자동 모드 A가 두 블루투스 방식을 함께 열면 첫 8초 동안 Classic 보조 기능을 저전력으로 시작한다. RFCOMM은 즉시 열고, Coded 리스너가 일찍 사라지면 바로 Classic 보조 기능을 강화한다. 후보 선택이나 종료 시 예약을 취소한다. B의 [스캔 등록 제한][scan]은 30.5초에 최대 5회로 유지한다. Classic으로 시작할 때의 지연도 비교한다.

## 2. gnirehtet에서 한 패킷의 지연이 커지는 이유

```text
B 앱 ↔ Android VPN/TUN ↔ B WGNI ↔ WGB2 / LE L2CAP CoC ↔ A WGNI ↔ localhost TCP ↔ gnirehtet ↔ 외부 서버
```

[Transfer.kt][transfer]에서 A가 `127.0.0.1:31416`에 연결하면 릴레이가 4바이트 클라이언트 ID를 먼저 보낸다. 이후 패킷 경계는 IPv4 전체 길이로 읽는다. A와 B 사이에서는 [PeerWire][wire]가 패킷 경계에서 제어 신호를 처리하고 [BluetoothProtocol][protocol]이 WGB2 레코드를 인증·암호화한다. GATT는 PHY 확인 등에 사용한다.

[gnirehtet의 TCP 구현][rust]은 서버 방향으로 별도의 소켓을 연다. 이 구조에서 BLE 링크 계층의 재전송, B와 릴레이가 교환하는 TCP ACK, 외부 서버와 A 커널 사이 TCP ACK의 역할이 다르다.

- **업로드** 중에는 릴레이가 A의 외부 소켓에 쓴 바이트만큼 ACK 번호를 전진시켜 B에 응답한다(`process_send`). 서버 앱이 그 바이트를 읽었다는 뜻까지 담지는 않는다.
- **다운로드** 중에는 B가 알린 수신 윈도우의 여유만큼 서버 소켓을 읽는다(`remaining_client_window`, `may_read`, `process_receive`). 한 번에 TCP 데이터 최대 16,344바이트에 일반 헤더 40바이트를 붙일 수 있다. B → A ACK가 늦어지면 릴레이가 더 읽지 못할 수 있다. `handle_packet` 경로는 예상한 순서의 패킷에서 윈도우와 ACK를 갱신한다. 동일 흐름의 순서를 바꾸거나 ACK를 임의로 생략할 수 없는 이유다.
- [CodedSender.kt][sender]는 양쪽에서 일반 패킷을 최대 32개까지 대기시키고, ACK 묶음과 우선 전송 가능한 DNS 패킷에 각각 한 자리씩 더 허용한다. [CodedQueueBudget.kt][budget]는 대용량 쓰기에 걸린 시간으로 약 2초 분량을 추산해 32 KiB로 시작한 한도를 4·8·16·32 KiB 중 하나로 조정한다. 속도가 회복되면 두 측정 구간을 확인한 뒤 한 단계씩 높인다. 빈 큐에는 한도보다 큰 패킷도 한 개 온전히 넣을 수 있다. A의 [BluetoothRelay][bt]는 같은 흐름의 연속된 순수 ACK를 최대 네 개까지 묶고 B는 하나씩 보낸다. 순수 ACK는 옵션·데이터가 없고 ACK 플래그만 켜진 40바이트 IPv4/TCP 패킷으로 제한된다. **빈자리를 기다리는 일반 패킷 뒤에 있는 ACK는 아직 읽지 못하므로 우선 전송 대상에 들어오지 않는다.** 현재 ACK 지연 통계에도 이 구간은 잡히지 않는다.

### 양방향 DNS와 짧은 응답 우선 전송

기준 코드의 [CodedTcp.forward][tcp]는 검증된 릴레이 TCP 데이터를 나누고, [CodedSender.prioritize][sender]는 조각 사이에 다른 흐름의 순수 ACK 한 묶음을 보낼 수 있다. 다운로드 도중 B가 새 웹 페이지를 열면 캐시에 없는 DNS 응답과 TCP 연결 수립 응답(SYN-ACK)은 원본 패킷의 마지막 조각까지 기다릴 수 있다.

0.6.2는 양쪽에서 기존 큐를 사용한다. 새 프로토콜, 릴레이 수정, 추가 대기 타이머가 필요 없다.

1. 지금처럼 먼저 보낼 수 있는 순수 ACK를 최우선으로 찾는다. 없을 때만 B에서는 설정된 서버로 가는 UDP/53 질의, A에서는 해당 질의와 일치하는 응답 또는 40바이트 SYN-ACK 중 가장 오래된 적격 후보를 고른다. 한 경계당 한 레코드만 허용하고 원래 데이터를 반드시 한 번 보낸다. 이미 시작한 쓰기는 중단하지 않는다.
2. 앞선 모든 패킷 및 현재 분할 중인 원본과 프로토콜·양쪽 주소·포트를 비교한다. 같은 흐름의 앞선 패킷, 조각화, 판별할 수 없는 헤더를 건너뛰지 않는다. UDP도 순서를 지킨다. 기존 ACK 자리와 ACK 통계는 ACK만 사용한다.
3. DNS 메시지 512바이트에 IPv4·UDP 헤더 28바이트와 WGB2 비용 18바이트를 더한 558바이트를 최대 예산으로 둔다. SYN-ACK에는 256바이트 한도를 추가로 적용한다. 앞당긴 레코드의 비용을 차감하고 일반 데이터 전송 시 레코드 길이의 1/8을 내림해 충전한다. 예산이 부족하면 일반 순서로 보낸다.
4. [CodedDnsQueries.kt][queries]는 A에서 릴레이로 전달할 UDP/53 질의를 최대 128건 추적한다. 30초 미만인 항목의 역방향 주소·포트, 트랜잭션 ID, 응답 비트와 UDP 길이를 확인하고 일치 항목을 한 번만 소비한다. 질의 이름과 패킷은 저장하지 않는다. 이는 송신 순서를 정하는 용도로만 사용한다. 큰 응답, DoH, QUIC은 우선권을 받지 않는다. B의 [기존 DNS 캐시와 중복 질의 처리][cache]를 유지한다.

### 송신 순서 재현 결과

기준 코드와 변경 후 송신기를 JVM에서 비교했다. 변경 후에는 일치하는 질의를 먼저 등록했다. 이 실험에서는 소켓의 최대 송신 크기를 지정하지 않았다. [CodedSenderTest][sendtest]의 첫 쓰기 차단 방식으로 [relayTcpPacket][tcptest] 16,384바이트 한 건을 넣고, 첫 조각의 쓰기가 시작될 때 아래 패킷을 큐에 넣은 뒤 쓰기를 재개했다. 각 쓰기에서 `IPv4 길이 + 18`을 누적하고 가상 시계는 `floor(누적 바이트 × 1,000 / 초당 바이트)` ms로 전진시켰다. 이 가상 시간에 따라 기존 분할 크기 제어 로직을 실행했다. 표의 시간은 누적 바이트를 가정 속도로 나눈 뒤 소수점 셋째 자리까지 반올림했다. 분할된 데이터의 내용과 순서를 원본과 대조했다.

| 2,048 B/s로 가정한 부하 | 기준에서 앞서 보낸 바이트 | 변경 후 앞서 보낸 바이트 | 응답 쓰기 시작까지의 계산 시간 |
|---|---:|---:|---:|
| 별도 흐름의 69 B DNS 응답 하나 | 17,040 | 1,518 | 8.320초 → 0.741초 |
| 별도 흐름의 40 B SYN-ACK 하나 | 17,040 | 1,518 | 8.320초 → 0.741초 |
| 혼합 부하의 다른 흐름 ACK | 1,518 | 1,518 | 0.741초 → 0.741초 |
| 혼합 부하의 DNS 응답 | 17,156 | 3,094 | 8.377초 → 1.511초 |
| 혼합 부하의 SYN-ACK | 17,243 | 4,699 | 8.419초 → 2.294초 |
| 혼합 부하의 다운로드와 같은 흐름 ACK | 17,098 | 17,243 | 8.349초 → 8.419초 |

혼합 부하는 DNS 응답, SYN-ACK, 다른 흐름 ACK, 원본과 같은 흐름 ACK 순서로 넣었다. 마지막 ACK의 TCP 시퀀스 번호는 원본 데이터 16,344바이트만큼 전진시켰다. 두 경우 모두 총 17,301바이트를 보냈다. **같은 흐름 ACK는 145바이트만큼, 약 71 ms 더 기다렸다.** 실제 양방향 부하에서 ACK P95·P99와 다운로드 완료 시간을 함께 봐야 한다.

이 값은 **쓰기 순서에서 계산한 직렬화 시간**이다. 첫 쓰기의 전송량 전부를 포함하며 OS 버퍼, 실제 무선 재전송, 외부 서버 지연, 반대 방향 큐와 패킷 자체의 전송 시간은 제외했다. 2 KiB/s는 가정값이다. 같은 단일 응답 시험에서 8 KiB/s는 2.080초 → 0.185초, 1 KiB/s는 적응형 분할로 총 17,504바이트가 먼저 나가던 조건에서 17.094초 → 1.482초였다. 이 대기만으로도 [DNS 지연 경고][dns]의 8초 기준을 넘길 수 있다. 이미 OS에 넘긴 데이터나 아직 읽지 않은 응답에는 효과가 없다.

### DNS 지연과 정상화가 반복될 때

이전 [44ed565](https://github.com/gys0821/wireless_gnirehtet/tree/44ed565)에서는 B의 질의가 일반 데이터 뒤에 대기했고 A의 응답은 DNS 본문 210바이트까지만 앞당길 수 있었다. 같은 JVM 송신 시험에서 첫 쓰기를 포함해 DNS보다 앞선 바이트를 각각 5회 확인했다. 아래 시간은 2 KiB/s를 가정한 계산이다.

| 시험 | 이전 | 변경 후 |
|---|---:|---:|
| B에서 1,500바이트 TCP 12건 뒤에 질의 | 18,216 B (8.89초) | 1,518 B (0.74초) |
| A에서 16 KiB TCP 분할 중 217바이트 DNS 응답 | 17,040 B (8.32초) | 1,518 B (0.74초) |

B는 앱이 다시 보낸 동일 질의를 합칠 때 실제 송신 완료부터 재전달 시간을 잰다. 최근 30초 안에 유효한 표본이 있으면 서버별 평활 왕복 시간의 두 배를 3~6초로 제한한다. 표본이 없거나 이미 재시도했다면 6초를 사용한다. WGNI가 자체 질의를 생성하지는 않는다.

8초 지연 기준을 유지하고, 정상 응답을 확인한 뒤 지연 중인 질의가 없는 상태가 5초 이어지면 정상화한다. 가상 시계에서 1초 간격으로 전달한 질의 네 건이 각각 8.3초 걸린 경우 네 건 모두 지연으로 기록됐고 경고와 정상화는 한 번씩만 표시됐다. B의 진단은 실제 응답 최근 최대 128건의 P50·P95·최대 지연을 표시한다. 최근 질의의 대기와 쓰기 시간이 길면 B의 송신 적체를 먼저 확인한다. 송신 후 구간에는 A의 인터넷과 돌아오는 LE 경로, VPN 전달이 모두 포함된다. 캐시 응답과 병합한 요청에 배포한 복사본은 응답 시간 통계에서 제외한다.

## 3. 데이터 유실과 긴 쓰기 줄이기

### B의 TUN이 잠시 가득 찼을 때

[TunnelSession.kt][tun]의 `AndroidTun.write`는 비차단 쓰기가 `EAGAIN`이면 `false`를 반환한다. 기준 코드의 [`Transfer.receive`의 `deliver`][transfer]는 드롭만 기록했다. 외부 서버가 전송한 바이트가 이미 A의 소켓에 들어왔고 릴레이는 B를 향한 시퀀스 번호를 전진시켰다. 이 시점에 B의 TUN에서 생긴 빈 구간을 외부 서버의 TCP 재전송으로 복구하기는 어렵다.

**Linux 릴레이 실험** · [기존 로컬 시험][smoke]의 SYN 교환 직후, 수신 윈도우 32,768바이트를 유지하고 로컬 서버에서 65,536바이트를 한 번에 보냈다. 첫 윈도우는 세 번 모두 전체 IP 길이 16,384, 16,384, 120바이트로 도착했다. 첫 데이터의 시작 시퀀스 번호를 가리키는 ACK를 세 번 반복했을 때 2초 동안 추가 패킷이 없었다. 시험 수신기가 앞의 32,768바이트를 모두 수령한 것으로 확인하자 다음 윈도우가 도착했다. 이는 ACK 진행과 릴레이 읽기의 관계를 확인한 실험이다. 실제 Android에서 TUN 드롭이 얼마나 발생하는지는 이 시험으로 알 수 없다.

장거리 LE 수신 측의 [CodedTunRetry.kt][retry]는 일반 TCP 패킷과 설정된 DNS 서버의 UDP 응답에 한해 현재 패킷을 보존한다. `EAGAIN`일 때 최초 실패 후 1, 4, 12 ms 시점에 같은 `Attempt`로 재시도한다. 잠금을 풀고 기다리며 종료와 경로 교체를 확인한다. 성공한 패킷이나 부분 쓰기는 다시 보내지 않는다. 1초 단위의 대기 예산은 24 ms다. 스케줄링 지연으로 실제 대기는 더 길 수 있다. 캐시 응답과 병합한 요청의 응답도 같은 예산을 쓰며 나머지 UDP는 즉시 드롭한다. 기존 드롭 합계에는 최종 실패만 센다. B의 진단에는 재시도 대상 TCP의 복구와 최종 드롭, 캐시 응답을 포함한 UDP 드롭과 DNS 전달 복구·드롭을 구분해 표시한다. 장시간 정체 시 제어 신호 지연도 확인한다.

### A의 소켓 송신 크기에 맞게 분할하기

현재 A는 IP·TCP 체크섬이 유효하고 옵션과 조각화가 없는 ACK 또는 PSH+ACK 형태의 큰 TCP 다운로드에 한해 IP 헤더 포함 상한을 1,500 → 1,024 → 768바이트로 바꾼다. 최근 네 번 중 두 번의 쓰기가 1초 이상이면 한 단계 줄이고, 400 ms 이하의 쓰기가 여덟 번 이상 이어지면서 2초가 지나면 한 단계 복원한다. 로컬 쓰기 완료는 상대의 수신 확인이 아니다.

총 길이 16,384바이트인 일반 TCP 패킷의 데이터는 16,344바이트다. 한도를 `C`로 고정하면 조각 수는 `ceil(16344 / (C - 40))`, WGB2 바이트는 `16344 + 조각 수 × (40 + 18)`이다. 태그 16바이트와 길이 2바이트가 조각마다 붙는다.

| 고정 상한 | 조각 수 | WGB2 바이트 | 2 KiB/s에서 첫 최대 크기 레코드 전송 시간 |
|---:|---:|---:|---:|
| 1,500 | 12 | 17,040 | 741 ms |
| 1,024 | 17 | 17,330 | 509 ms |
| 768 | 23 | 17,678 | 384 ms |

768로 고정하면 첫 조각이 빨리 도착할 수 있지만 총 바이트는 1,500 대비 약 3.74% 늘고 B의 ACK 부하도 달라진다. 짧은 응답에 보낼 기회를 주는 실험을 먼저 한다.

[CodedLink.kt][link]는 `maxTransmitPacketSize`를 이미 읽는다. [AOSP의 BluetoothSocket.write][socket]는 큰 L2CAP 쓰기를 이 크기 단위로 나눌 수 있다. A가 보고한 `M`이 23~65,535바이트일 때만 다음 계산을 수행한다.

1. 현재 상한 `C`에서 `S = floor((C + 18) / M) × M - 18`을 구한다. `768 ≤ S < C`이고 차이가 32바이트 이내인 경우만 검토한다.
2. 남은 TCP 데이터에 대해 두 상한의 레코드 수와 `sum(ceil((각 IP 길이 + 18) / M))`을 계산한다. 마지막 조각까지 포함해서 레코드 수가 같고 하위 쓰기 횟수가 줄어드는 경우에만 `S`를 쓴다. 적응형 상한이 바뀌면 남은 데이터로 재계산한다.
3. 예를 들어 `C = M = 1,024`이면 최대 레코드 1,042바이트가 1,024와 18로 갈린다. 상한을 1,006으로 맞추면 위 입력에서 **하위 쓰기 횟수가 계산상 33회에서 17회로 줄어든다.** 두 경우 모두 17개 레코드, 17,330바이트다. 같은 상한에 `M = 672`라면 조정하지 않는다.

이는 Android 내부 쓰기 분할 횟수의 계산이다. 실제 무선 패킷 수와 절감 전력은 컨트롤러의 링크 계층 데이터 길이, CoC 분할 및 크레딧에 따라 달라진다. VPN MTU, ATT MTU, UDP 데이터그램과 B의 업로드 패킷은 그대로 둔다. 큰 UDP를 WGB2 레코드로만 나눠도 IPv4 패킷 중간에 제어 바이트를 넣을 수 없다. CoC 위에 독자적인 패킷 재전송이나 FEC를 일괄 추가하면 중복 트래픽과 대기가 늘 수 있다.

## 4. 한쪽만 먼저 단절을 감지한 경우

[PeerWire][wire]는 LE에서 20초 무수신 후 15초씩 네 번 기다린다. 통상 80초, 마지막 구간에 늦게 쓴 PING을 고려하면 정상 스케줄링에서 최대 약 95초다. [LinkService.directLoss][service]의 WG03 복구 기한은 각 기기가 손실을 감지한 순간부터 각각 90초다. 기준 코드에서 A는 활성 방식을 대기 목록에서 제외한다.

따라서 마지막 수신 직후 B만 즉시 끊김을 감지하고 A가 무응답으로만 판정한다면, B의 복구 시간 중 A가 같은 방식으로 다시 광고할 수 있는 시간은 약 10초 또는 0초다. 이때 35초의 LE 인증 허용 시간을 모두 쓸 수 없다. 보통 양쪽에서 무선 오류 콜백이 먼저 도착하면 이 상황은 발생하지 않는다.

**조기 재광고**는 WG03에서 A가 활성 LE 경로로 50초 이상 수신하지 못하고 그동안 PING 두 건 이상을 실제로 썼을 때 시작한다. 약 5초마다 상태를 확인한다. 대기 중인 PING은 세지 않는다. A는 기존 경로를 둔 채 같은 세션의 Coded 대기 광고를 연다. 수신이 재개되면 다음 확인 시 미승인 후보를 닫는다. 광고나 리스너 개설 실패 또는 권한 오류가 발생하면 같은 무응답 구간에서 재개설을 반복하지 않는다. 실제 단절 시 원래 복구 절차를 따른다.

창 ID·토큰 검증, 단일 후보 승인, READY 이후 전환, 사용자 중지와 타이머 만료 우선 규칙을 유지한다. 추가 광고가 약한 링크와 경합할 수 있으므로 양쪽의 마지막 수신, 손실 감지, 새 READY 시간을 함께 비교한다. VPN 인터페이스를 유지해도 새 릴레이 클라이언트를 열면 기존 TCP 연결이 끊길 수 있다.

## 5. 실기기에서 채택 여부를 정하는 방법

[기존 두 기기 절차](aware-test.md#11-compare-le-long-range-downloads-and-uploads)를 따른다. 비교 기준은 위 커밋으로 고정한다. 임계값은 0.6.2의 초기 설정이다. 성능은 기기별로 확인한다.

| 시험 | 방법 | 기록할 값 |
|---|---|---|
| 처음 연결할 수 있는 거리 | 가까운 곳, 경계 직전, 경계, 경계 밖에서 매회 새 연결을 시작한다. 위치별로 기준과 후보를 번갈아 각 20회 시험한다. | 첫 광고 → GATT → 양방향 Coded → CoC → 인증 → 첫 HTTPS의 단계별 성공 수와 시간. 실패도 분모에 넣는다. |
| 이미 연결한 상태의 거리 | 근거리에서 연결 후 같은 경로로 왕복한다. 지점별로 10분씩 3회, 업로드·다운로드·동시 전송을 구분한다. | 방향별 유효 데이터 속도, 파일 해시, 시간당 단절, 쓰기 정체, ACK P95·P99, VPN 드롭, 배터리 소모 |
| 새 요청의 응답성 | 큰 파일 전송과 별도 TCP 연결에서 캐시를 피한 짧은 HTTPS 요청 및 관리하는 서버의 UDP DNS 질의를 반복한다. | DNS 8초 초과 비율, 첫 바이트 P50·P95, 큐 진입 전 대기, 쓰기 소요 시간, 전체 파일 완료 시간 |
| 복구 | LE 단독 모드와 WG03 자동 모드를 구분하고, 양방향 차단과 한쪽만 먼저 끊어지는 경우를 나눠 시험한다. 사용자가 전환을 취소하는 경우도 넣는다. | 마지막 수신부터 복구까지 걸린 시간, 복구 기한 내 새 HTTPS 성공, 기존 TCP 생존, Classic 전환 지연 |

- **비교 조건** · 같은 기기 쌍, 방향, 높이, 장애물, 화면·절전 상태, 서버와 A의 인터넷 경로를 유지한다. B의 다른 인터넷 경로와 자동 전환은 먼저 끈다. LE 단독, 기존 자동 모드, Classic 보조 활동을 줄인 자동 모드를 구별한다. 간섭이 적을 때와 2.4 GHz가 혼잡할 때를 나눠 재현한다. 실험 로그에는 주소, 코드, 도메인과 패킷 내용을 남기지 않는다.
- **판정 예시** · 첫 연결은 20회 중 18회 이상 첫 HTTPS에 성공한 최장 지점, 연결 유지는 10분씩 3회 모두 파일 검증을 통과하고 끊김 없이 양방향 데이터가 진행된 최장 지점으로 따로 보고한다. 경계 결과는 다른 날과 다른 기기 조합에서 반복하고 성공 수와 표본 수를 함께 제시한다.
- **채택 예시** · 응답 우선 전송은 경계 구간 첫 바이트 P95가 20% 이상 줄고, 근거리 전송 속도 하락이 5% 이내이며 ACK 지연·단절·전환 실패가 악화되지 않을 때 확대한다. 한 번이라도 데이터 손상, 흐름 순서 위반, 인증 우회, 취소 후 재연결이 발생하면 해당 변경을 제외한다.

### 확인 범위

- `bash tests/host/run.sh`의 Linux 릴레이 연동, 정리 및 타이머 시험이 통과했다. 윈도우 실험은 동일 배포본과 별도 로컬 수신기로 3회 수행했다.
- 기준과 변경 후 송신 순서를 각각 세 번 재현했다. 표의 시간과 소켓 쓰기 횟수는 가정에 따른 계산이다. 실제 BLE 거리와 전력은 측정하지 않았다.
- 당시 기준 버전과 변경 버전의 A와 B 역할을 바꾸어 WG01·02·03에서 고정 코드로 WGB2 연동을 확인했다. JVM에서 두 버전의 실제 전송 코드를 루프백 소켓으로 연결하고 릴레이·TUN·무선 인터페이스를 모의했다. TCP 분할·체크섬·순서, DNS, 전환 거절, 정상 종료를 확인했다.

[link]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedLink.kt
[provider]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedProviderPhy.kt
[policy]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedPolicy.kt
[service]: ../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt
[auto]: ../android/aware/src/main/java/io/github/gys0821/wgni/AutoProvider.kt
[classic]: ../android/aware/src/main/java/io/github/gys0821/wgni/ClassicLink.kt
[beacon]: ../android/aware/src/main/java/io/github/gys0821/wgni/ClassicBeacon.kt
[scan]: ../android/aware/src/main/java/io/github/gys0821/wgni/ScanWindow.kt
[transfer]: ../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt
[wire]: ../android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt
[protocol]: ../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothProtocol.kt
[budget]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedQueueBudget.kt
[queries]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedDnsQueries.kt
[retry]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedTunRetry.kt
[sender]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedSender.kt
[bt]: ../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothRelay.kt
[tcp]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedTcp.kt
[cache]: ../android/aware/src/main/java/io/github/gys0821/wgni/DnsCache.kt
[dns]: ../android/aware/src/main/java/io/github/gys0821/wgni/DnsMonitor.kt
[tun]: ../android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt
[sendtest]: ../android/aware/src/test/java/io/github/gys0821/wgni/CodedSenderTest.kt
[tcptest]: ../android/aware/src/test/java/io/github/gys0821/wgni/CodedTcpTest.kt
[linktest]: ../android/aware/src/test/java/io/github/gys0821/wgni/CodedLinkTest.kt
[smoke]: ../tests/host/relay_smoke.py
[rust]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs
[adv]: https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/bluetooth/le/AdvertisingSetParameters.java#L35-L92
[adcallback]: https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/bluetooth/le/AdvertisingSetCallback.java#L57-L67
[phy]: https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/bluetooth/BluetoothGatt.java#L924-L943
[socket]: https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/core/java/android/bluetooth/BluetoothSocket.java#L562-L588
