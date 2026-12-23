# WGNI 전송 안정성 개선과 검증

[0.6.2의 51a4349](https://github.com/gys0821/wireless_gnirehtet/tree/51a43490f5b5b6caf91d07a252a4c0cac6330c4f)를 기준으로 이 브랜치에서 변경한 내용이다. A는 인터넷을 제공하고 B는 VPN으로 받는다. 기존 [gnirehtet v2.5.1][build] 릴레이와 호환되며 VPN MTU 1,500, 앱 권한, 무선 전송 방식과 패킷 형식은 유지한다. A에서만 바꿔 시험할 수 있는 [선택형 릴레이 패치](../upstream/README.md)도 제공한다.

**B만 업데이트해도 세 전송 방식에서 TUN 재시도가 적용된다.** Bluetooth 송신 큐 개선은 업데이트한 기기에서 동작한다. 수동 경로 전환 중 기존 TCP 연결을 유지하려면 두 기기 모두 새 기능을 지원해야 한다. 무선 품질에 따른 효과는 아래 [실기기 채택 기준](#실기기-채택-기준)으로 별도 확인한다.

| 증상 | 식별할 근거 | 적용 순서 |
|---|---|---|
| 다른 통신은 되는데 특정 다운로드만 멈춘다 | B의 TCP 쓰기 거절과 최종 드롭, 해당 연결의 누적 ACK 정체 | 1. TUN 쓰기 재시도 |
| 업로드와 다운로드를 같이 하면 새 요청이 느리다 | 송신 큐 진입 대기, ACK 지연, DNS와 HTTPS 첫 바이트 지연 | 2. Bluetooth 대기량과 송신 순서 조절 |
| 상대는 응답하는데 전송이 진행되지 않는다 | 무선 쓰기, A의 릴레이 쓰기, B의 TUN 전달 중 어디에서 멈췄는지 확인 | 3. 구간별 진행 감시 |
| 재연결이 늦거나 전환 직후 기존 다운로드가 끊긴다 | Aware 응답 유실, 새 릴레이 클라이언트 생성, 기존 TCP 생존 여부 | 4. 탐색 재시도와 경로 전환을 각각 개선 |

## 릴레이의 TCP 처리 방식이 중요한 이유

```text
B 앱 ↔ Android TCP/IP ↔ TUN ↔ B WGNI ↔ 무선 스트림 ↔ A WGNI ↔ 127.0.0.1:31416 ↔ gnirehtet ↔ 외부 서버
```

[Transfer][transfer]는 릴레이의 4바이트 클라이언트 ID를 읽은 뒤 IPv4 헤더의 전체 길이로 패킷 경계를 구분한다. 두 폰 사이에서는 Wi-Fi Aware의 IPv6 TCP 또는 Bluetooth의 RFCOMM·LE L2CAP CoC 스트림을 쓴다. Bluetooth에서는 WGB2가 레코드를 인증한다. [PeerWire][wire]가 처리하는 제어 신호는 릴레이와 TUN에 들어가지 않는다.

gnirehtet은 각 TCP 흐름에 대해 A에서 별도의 외부 소켓을 연다. **어느 지점까지 데이터가 도착했는지**에 따라 ACK의 의미가 달라진다.

- **업로드**에서 [`process_send`][send]는 A의 외부 소켓에 쓴 양만큼 B에 돌려줄 ACK 번호를 올린다. 서버 애플리케이션이 읽었는지는 알 수 없다.
- **다운로드**에서 [`process_receive`][receive]는 B가 알린 수신 윈도우의 남은 공간만큼, 한 번에 최대 16,344바이트의 데이터를 읽는다. [릴레이 클라이언트 버퍼][client]에 넣으면 그 길이만큼 TCP 순번을 올린다. B의 TUN 쓰기는 그보다 나중이다. 이때 B에서 버린 바이트를 외부 서버의 TCP가 다시 보내줄 수 없다.
- [`handle_packet`][handle]은 예상한 B의 송신 순번과 다른 패킷을 ACK·윈도우 갱신 전에 무시한다. 같은 연결에서 앞선 업로드 본문을 뒤의 순수 ACK가 추월하면 다운로드까지 정체될 수 있다. ACK를 앞당길 때는 **다른 흐름 사이에서만** 순서를 바꾼다.

### Linux 릴레이에서 확인한 동작

[기존 호스트 시험][smoke]과 같은 공식 Linux x86-64 바이너리와 루프백 서버를 사용했다. 시험 클라이언트가 TUN 전달 실패의 영향을 모사하기 위해 누적 ACK를 일부러 진행시키지 않았다. 서버가 65,536바이트를 보내고 수신 윈도우는 32,768바이트로 고정했다. 아래 결과는 세 번 모두 같았다.

| 시험 클라이언트 동작 | 관측 결과 |
|---|---|
| 첫 윈도우를 받은 뒤 시작 위치를 가리키는 ACK를 세 번 전송 | 2초 동안 TCP 추가 데이터와 재전송이 없었다. 같은 릴레이 연결의 별도 UDP 요청은 그 사이에도 왕복했다. |
| 누적 ACK를 1,024바이트 전진시키되 송신 순번을 예상값 101보다 하나 큰 102로 지정 | 릴레이가 무시했다. 250 ms 후 UDP 왕복까지 TCP 추가 데이터가 없었다. |
| 같은 누적 ACK를 송신 순번 101로 전송 | 데이터가 정확히 1,024바이트 더 왔다. 첫 윈도우 전체를 확인하자 나머지 31,744바이트도 일치했다. |
| 기존 연결을 열어 둔 채 같은 주소·포트의 ACK를 새 릴레이 클라이언트에서 전송 | 새 클라이언트에서는 TCP RST가 왔다. 기존 클라이언트에서는 TCP 에코가 성공했다. |

이 결과는 **한 흐름의 정체, 터널 전체의 단절, 릴레이 클라이언트 교체**를 구별해야 함을 보여준다. 실제 단말의 패킷 손실률은 이 시험에서 측정할 수 없다. 시험 주소 `10.0.2.2`는 릴레이의 루프백 매핑을 이용한다. 앱의 `Frames.allowed` 필터는 이 주소를 계속 차단한다.

## 1. B에서 일시적으로 거절된 TCP 패킷을 보존한다

[`LinkService.vpnBuilder`][service]는 세 전송 방식 모두 비차단 TUN을 쓴다. [`AndroidTun.write`][tun]는 전체 패킷이 기록되면 성공하고, 아무 바이트도 기록하지 못한 `EAGAIN`에서만 `false`를 반환한다. 기존 LE 전용 [`CodedTunRetry`][retry]를 [`Transfer.Io.receive`][transfer]의 `claimTunnel()` 직후 생성하도록 옮겨 Aware와 Classic까지 적용했다. 수신 시도마다 객체를 하나 만들고 `deliver`에서 공유한다. A의 송신이나 탐색 연결은 이 지점을 통과하지 않는다.

1. 첫 `attempt.write`가 `false`일 때만 완전하고 조각화되지 않은 일반 IPv4/TCP 패킷을 같은 버퍼에 유지한다. 재시도가 끝날 때까지 같은 스레드는 다음 패킷을 읽지 않는다. LE에서는 B에 설정한 DNS 서버의 UDP 응답을 기존대로 재시도한다. 다른 UDP에는 재시도를 추가하지 않는다.
2. 기존 정책대로 최초 실패 후 **1, 4, 12 ms 시점**에 재시도한다. 대기 예산은 해당 시도의 1초 구간당 24 ms다. 잠금을 풀고 기다리며, 늦게 깨어나 놓친 시점을 몰아서 실행하지 않는다. 스케줄러 때문에 실제 대기는 더 길 수 있다.
3. 종료 여부를 확인하고 매번 같은 `TunnelSession.Attempt.write`가 잠금 안에서 소유권을 확인한다. 기존 TUN을 재사용하더라도 경로가 바뀌면 이전 패킷을 넣지 않는다. 부분 쓰기와 다른 오류는 기존 오류 경로로 보낸다. 성공하면 전달을 한 번만 기록하고 끝내 실패했을 때만 드롭을 센다.

이 대기는 같은 스트림의 다음 데이터와 제어 신호 처리도 늦춘다. 지속적인 포화에서는 예산 소진 뒤에도 손실이 남는다. LE의 DNS 대기는 캐시와 네트워크를 합해 **총 24 ms 중 최대 12 ms**로 제한했다. TCP는 남은 예산을 모두 쓸 수 있다. 실기기에서는 TCP 복구율과 DNS 8초 초과율을 함께 비교한다.

### 같은 장애를 주입한 비교

[`TransferSessionTest.exchange`][sessiontest]의 LE 전용 검사에서 조건만 풀어 모든 경로에 적용했다. [`TestTun`][testtun]의 `dropNext = 1`로 쓰기 한 번을 거절하고, 릴레이 쪽에서 400바이트 TCP와 31바이트 UDP를 차례로 보냈다. 순서·내용·최종 드롭 수를 검사했다.

| 실행 대상 | 결과 |
|---|---|
| 0.6.2 전송 코드에 확장한 테스트만 적용 | 14개 중 6개 실패. 여섯 경우 모두 첫 수신이 31바이트 UDP였다. |
| 공통 재시도 패치에 같은 테스트 적용 | 14개 모두 통과. TCP 다음에 UDP가 도착했고 복구한 TCP는 드롭 수에 포함되지 않았다. |

여섯 건은 장애를 주입한 테스트 시나리오의 수다. 일반 사용 중의 실패 확률로 환산할 수 없다. 실제 `Transfer`와 루프백 소켓을 사용했고 무선 장치와 Android TUN은 모의했다.

패치를 적용한 별도 사본에서 `./gradlew :aware:testDebugUnitTest`의 51개 테스트 클래스, 578개 테스트가 모두 통과했다. [재시도 단위 테스트][retrytest]는 예산 소진, 스케줄링 지연, 부분 쓰기 오류, 대기 중 경로 교체도 다룬다. 이 수치는 공통 재시도만 적용한 초기 실험 결과다. 아래의 큐 조절과 진단, 경로 전환은 이후에 추가했다.

## 2. Bluetooth에서 ACK가 기다리는 구간을 줄인다

다운로드에서 B → A ACK가 늦어지면 릴레이가 [남은 수신 윈도우][window]를 다 쓰고 외부 소켓 읽기를 멈출 수 있다. 업로드에서 A → B ACK가 지연되면 B가 측정하는 왕복 시간이 길어지고 다음 송신이 늦어진다. 양쪽에서 다음 세 시간을 단조 시계로 따로 잰다. 각 기기에서 경과 시간을 계산하면 두 폰의 시각 동기화가 필요 없다.

| 구간 | 기록할 값 | 해석 |
|---|---|---|
| 패킷을 읽은 뒤 큐에 들어갈 때까지 | `enqueue`의 공간 대기 시간, 최대 대기 바이트 | 생산자가 멈추면 그 뒤의 ACK는 아직 읽을 수 없다. |
| 큐에 들어간 뒤 실제 쓰기를 시작할 때까지 | 대기 시간 P95·P99, 현재 송신 중인 잔여 바이트 | 큰 패킷이나 특정 흐름의 독점 여부를 본다. |
| 쓰기 시작부터 로컬 반환까지 | 레코드 길이, 쓰기 시간, 완료 바이트 | 소켓 버퍼와 제어 신호 경합도 반영된다. 상대 단말에 도착한 시점은 별도다. |

[`CodedSender`][sender]의 ACK 통계는 해당 ACK의 `enqueue` 진입부터 쓰기 완료까지 포함한다. 앞선 일반 패킷 때문에 그 ACK를 아직 읽지 못한 시간은 빠진다. 큐 진입을 위해 기다린 시간과 진입 후 첫 쓰기까지의 시간은 각각 최근 최대 256건으로 백분위수를 계산한다. 묶음은 패킷별로, 분할한 원본은 최초 조각에서 한 번 센다. 위의 첫 지표는 **생산자 정체의 단서**로 쓰고 개별 ACK 지연에 일괄 합산하지 않는다.

### Classic 대기량 조절

[`ClassicBatcher`][classic]는 65,535바이트 버퍼 두 개를 번갈아 쓴다. 보통 한 레코드에 평문 최대 3,942바이트를 담지만 더 큰 IP 패킷은 단독으로 전송한다. A에서 순수 ACK가 와도 이미 전송 중인 버퍼는 끝까지 순서대로 비운다. 예를 들어 유효 쓰기 속도가 16 KiB/s라면 앞선 65,535바이트를 보내는 데만 약 4초가 든다. 이는 가정한 속도로 계산한 값이다.

1. 먼저 FIFO를 유지하며 [LE의 대기량 계산][budget]처럼 대용량 쓰기의 완료 바이트를 해당 쓰기에 걸린 시간의 합으로 나눈다. [ClassicQueueBudget](../android/aware/src/main/java/io/github/gys0821/wgni/ClassicQueueBudget.kt)은 이 속도의 0.5초분을 8,192~65,535바이트로 제한한다. 한도 축소는 한 측정 구간, 회복은 연속 두 구간을 확인한 뒤 반영한다. 768바이트 이상의 쓰기 두 건 이상을 모아 누적 쓰기 시간 1초 또는 65,535바이트가 되면 갱신한다.
2. 한도는 새 패킷을 받는 시점에만 적용한다. 빈 버퍼에는 큰 패킷 하나가 온전히 들어가야 한다. 한도가 줄어도 이미 받은 데이터는 버리지 않는다. 전송 중인 버퍼의 잔량도 따로 잰다. 대기가 릴레이 소켓이나 TUN으로 옮겨 가서 전체 지연이 악화되면 되돌린다.
3. A에서 3,942바이트를 초과하는 단독 쓰기 두 건이 10초 이내 간격으로 연속 1초 이상 걸리고 한도가 16 KiB 이하일 때 다음 큰 패킷부터 [`CodedTcp`][tcp]의 검증·분할 로직을 재사용한다. 체크섬이 맞는 옵션 없는 일반 TCP 본문만 분할하고 순번·IP 길이·체크섬을 다시 계산해 PSH는 마지막 조각에 둔다. 한도가 16 KiB를 넘으면 현재 패킷의 분할을 마치고 원래 방식으로 복귀한다. UDP 데이터그램과 VPN MTU는 유지한다. 각 조각을 별도로 쓰면 첫 데이터와 제어 신호가 빨리 도착할 수 있다. FIFO에서는 뒤의 ACK가 여전히 모든 조각을 기다린다. [`BluetoothRelay`][bt]의 Classic ACK 묶음은 여러 흐름이 섞일 수 있으므로 통째로 추월시키지 않는다.

### LE 송신 순서와 대기 해제

새 대기 한도가 적용되는 순간에 잠든 생산자를 깨운다. 4 KiB 큐에 3,500바이트가 대기하고 다음 1,500바이트가 막힌 가상 시계 시험에서는 8 KiB로 회복하자 바로 진입했다. 세 번 모두 대기 시간이 3,000 ms에서 2,000 ms로 줄었다. 이 값은 해당 입력의 큐 진입 시간이다.

A와 B에서 우선 전송 가능한 ACK·DNS·SYN-ACK이 없을 때는 송신량이 적은 흐름에 기회를 준다. 가장 오래된 원본은 계속 진행한다. 매번 쓰기 직전에 다른 흐름의 첫 패킷을 최대 하나 앞당긴다. 전송한 일반 데이터가 원래 흐름보다 현재 분할 한도 이상 적고, 패킷 전체가 한도 안에 들어와야 한다. 송신량이 같으면 먼저 들어온 패킷을 고른다. 같은 흐름의 앞선 패킷, 식별할 수 없는 헤더, IP 조각이나 대기 중인 우선 패킷을 일반 데이터가 추월하지 않는다. 흐름별 집계는 큐나 송신 중인 패킷에만 붙인다.

### LE에서 가득 찬 큐 뒤의 ACK 확인

현재 일반 패킷 최대 32개, 4~32 KiB 가변 한도에 ACK와 DNS용 추가 자리가 하나씩 있다. 그러나 일반 패킷 하나가 `enqueue`에서 대기하면 뒤의 ACK는 빈 예약 자리를 쓸 수 없다. 4 KiB 한도에서도 빈 큐에 16 KiB 패킷이 들어갈 수 있고 송신 중인 원본은 큐에서 이미 빠진 상태다.

- **A에서 업로드 ACK를 먼저 찾는다.** 일반 패킷이 막힌 순간 [`BluetoothRelay`][bt]의 `count - pos`가 40바이트 이상이면 이미 읽어 둔 다음 패킷이 완전한 순수 ACK인지 한 번만 확인한다. `available()`이나 추가 소켓 읽기는 쓰지 않는다. 예약 자리가 있고 순서 검사를 통과할 때만 그 ACK를 복사·등록한 뒤 읽기 위치를 전진시킨다. 실패하면 원래 위치와 FIFO를 유지한다. 이는 TUN을 읽는 B에는 직접 적용할 수 없다.
- **추월 검사**에는 전송 중인 원본과 남은 조각, 큐의 선행 패킷, 아직 큐에 못 들어간 패킷을 모두 포함한다. 원본의 흐름 정보를 큐에서 꺼낼 때부터 마지막 조각까지 `CodedSender.lock`으로 공유한다. 프로토콜·양쪽 IP·포트가 같은 흐름이거나 헤더가 불명확하면 추월을 막는다. 같은 잠금 안에서 검사와 등록을 끝내고 I/O는 잠금 밖에서 한다.
- [기존 우선순위][range]대로 데이터 한 번당 최대 한 레코드만 앞당긴다. 중복 ACK와 윈도우 갱신을 모두 보존한다. [`CodedSenderTest`][sendtest]에 첫 쓰기 차단 → 큐 포화 → 대기 중인 본문 → 같은 흐름 또는 다른 흐름의 ACK를 넣는다. 불완전한 ACK, 이미 찬 예약 자리, 종료 도중 중복·유실도 검사한다.

## 3. 무선 단절과 로컬 정체를 구별한다

[`PeerWire.received`][wire]는 정상 제어 신호나 IP 패킷을 받으면 무응답 시간을 초기화한다. 상대가 PONG을 보내거나 다른 흐름이 살아 있으면 특정 다운로드만 멈춰도 연결은 유지된다. 반대로 [`Transfer.Io.serve`][transfer]에서 A가 릴레이에 쓰느라 막히면 같은 스레드가 B의 PING도 읽지 못한다.

- [`QualityWatch`][quality]의 기존 5초 주기와 쓰기 경고 기준(Aware·Classic 5초, LE 10초)을 유지한다. `TrafficSample.writeMs`는 피어 쪽 데이터 쓰기를 잰다. A의 `relay.getOutputStream().write`에는 별도 시작 시각과 완료 바이트를, B에는 TCP의 첫 `EAGAIN`·복구·최종 드롭 수와 마지막 TUN 쓰기 성공 시각을 추가한다. 종료·교체 때 초기화하고 패킷 내용과 주소는 기록하지 않는다.
- 최종 TCP 드롭은 SYN-ACK, 순수 ACK, 본문, FIN/RST, 기타 중 하나로 집계한다. 여러 조건이 겹치면 FIN/RST를 우선하고 그다음 SYN-ACK을 확인한다. 이전 로그는 기존 합계를 표시한다. 통계에는 IP 주소와 포트, 본문이 들어가지 않는다.
- [`TcpDropWatch`](../android/aware/src/main/java/io/github/gys0821/wgni/TcpDropWatch.kt)는 디버그 빌드에서만 B가 최종 폐기한 TCP 본문의 시작 순번과 이후 같은 흐름의 누적 ACK를 메모리에서 대조한다. ACK가 유실 시작점에 도달하고 5초간 진전이 없으면 해당 흐름을 한 건으로 센다. 최대 128개 흐름과 흐름당 4개 지점을 추적한다. 32비트 순번 순환을 고려하며 ACK 전진, SYN·FIN·RST, 세션 교체 또는 폐기 후 30초가 지나면 해당 관측을 지운다. 진단과 로그에는 집계만 남긴다. ACK 정체로 재전송하거나 연결을 끊지 않는다.

- 대기 중인 쓰기나 전달할 데이터가 있을 때만 정체를 판단한다. 수신은 계속되는데 한쪽 쓰기만 멈췄다면 해당 구간을 표시한다. 유휴 상태, 단방향 UDP, 느린 DNS, RSSI 한 번만으로 연결을 닫지 않는다. 기존 [대기 경로 준비][standby]와 실제 단절 후 복구를 유지한다.
- [WGB2][protocol]는 레코드 단위로 인증하며 방향별 순번에 의존한다. 부분 송신, 인증 실패, 중간 EOF에서는 기존처럼 해당 연결을 종료한다. 무선 스트림 위에 모든 패킷을 다시 보내는 계층을 더하면 이미 끝난 TUN 드롭을 식별할 수 없고 대기량만 늘 수 있다.

## 4. 재탐색과 기존 TCP 연결의 연속성을 분리한다

**Wi-Fi Aware 응답 유실.** [`AwareLink`][aware]에서 B는 응답이 없으면 같은 탐색 세션에서 1초와 3초에 기존 요청을 한 번씩 다시 보낸다. A는 응답 전 `requestNetwork`를 한 번 설치하고 같은 `PeerHandle`과 같은 버전의 요청에 한해 기존 응답을 최대 두 번 더 보낸다. 각 전송은 고유한 메시지 ID를 쓴다. 늦게 도착한 이전 전송 실패는 무시하고 성공·취소·만료 시 예약을 해제한다. 5초 응답 기한과 30초 경로 요청 기한은 연장하지 않는다.

**LE 재연결.** 자동 전환을 켠 B는 원래 방식에 먼저 8초를 쓴다. LE 광고가 일치하면 GATT 협상 시작부터 15초까지, 이후에는 진행 중인 PHY 확인과 CoC 연결에 각각 기존 10초 기한을 허용한다. S=8 요청 직후 첫 PHY 정보가 다르면 요청 오류가 없을 때 기한 안에서 한 번 더 읽는다. 양방향 Coded 확인은 필수다. 기존 LE 경로를 쓸 수 있으면 다른 자동 후보에 쓰는 시간을 줄여 90초 중 마지막 20초를 LE 재시도에 남긴다. 자동 전환을 꺼 두면 원래 방식만 재시도한다. [단계별 시험](bluetooth-test.md)에서는 Android 스캔 제한과 양쪽의 단절 감지 시차도 기록한다.

**WG03 수동 경로 전환.** 기존에는 [`takeTunnel`][service]이 B의 TUN을 재사용해도 A에서 새 릴레이 소켓을 열었다. [클라이언트마다 별도의 라우터][router]가 있어 [기존 흐름의 첫 ACK는 RST를 유발][rst]할 수 있다. 기존 링크가 정상이고 양쪽이 지원할 때 수동 선택 한 번당 최초의 실제 `MOVE` 요청에서 재사용을 시도한다. 인증이나 세션 확인 전에 실패한 후보는 이 기회를 소모하지 않는다.

1. A는 기존 32바이트 토큰에 `WGP1WGR1`과 난수 24바이트를 넣는다. 이전 WG03은 기존 ACK로 응답할 수 있다. WG01·WG02와 이전 WG03 상대에게는 새 절차를 요구하지 않는다.
2. 인증과 세션 확인을 마친 대기 경로에서 B가 ACK 대신 `MOVE`와 기존 릴레이 ID·전환 횟수를 보낸다. A는 같은 세션과 세대의 [릴레이 소켓과 단일 리더](../android/aware/src/main/java/io/github/gys0821/wgni/RelaySession.kt)를 예약한다. 현재 연결의 ID나 세대가 다르면 거절한다. 활성 연결이 이미 사라졌으면 새 릴레이 연결을 제안할 수 있다.
3. A의 릴레이 전달과 B의 TUN 읽기를 패킷 경계에서 멈춘다. 기존 큐를 비우고 양쪽이 보낸 IPv4 바이트 수와 상대의 처리량이 일치하는지 검사한다. 분할 시 추가된 헤더까지 세고 제어 신호와 암호화 오버헤드는 제외한다. 송신·처리량 증가, 대기 잔량 감소 또는 상대의 합계 수신을 진전으로 본다. 잔량에는 큐가 가득 차서 진입하지 못한 패킷도 포함한다. 로컬 확인은 진전 없이 4초 또는 총 7초에 중단한다. 상대 합계를 읽느라 막힌 시간까지 포함해 후보의 기존 8초 제한을 적용한다. 새 드롭이나 단절이 감지되면 전환을 중지한다.
4. B가 처리 완료를 알리고 A가 기존 릴레이 ID를 돌려주면 B가 VPN 경로를 변경한다. 이때만 기존 TUN의 대기 패킷을 보존한다. B의 READY 이후 A가 새 경로로 단일 리더의 소유권을 넘긴다. 리더가 이미 가져온 바이트와 읽던 패킷도 유지한다.
5. 경로 확정 전 취소하면 정상인 원래 경로를 재개한다. 이후 재시도와 단절 복구는 새 클라이언트를 사용할 수 있어 기존 TCP 연결이 끊길 수 있다. 전달 여부를 모르는 패킷을 새 클라이언트에 재생하지 않는다.

[전환 회귀 테스트](../android/aware/src/test/java/io/github/gys0821/wgni/LiveHandoverTest.kt)는 루프백 소켓과 실제 WG03·WGB2 처리를 사용해 연속 두 번 전환, 패킷 일부만 읽은 상태, TUN 대기열, 확정 직전 취소, 이전 토큰, 잘못된 세대 및 새 연결 복귀를 검사한다. [메시지 순서와 진단 항목](how-it-works.md#unreleased-transfer-changes)도 참고한다.

### 실제 릴레이와의 연동 결과

별도 연동 시험에서 공식 Linux 릴레이와 실험 릴레이를 각각 TCP 에코 서버에 루프백으로 연결했다. Android TUN과 무선 구간을 모의하고 앱의 `Transfer`, WG03, WGB2 처리는 그대로 사용했다. 시험 어댑터에서 앱이 전달한 목적지를 릴레이의 루프백 매핑 주소로 변환하고 응답은 반대로 변환했다. 이 변환은 앱에 포함되지 않는다.

한 TCP 연결에서 Aware → Classic → LE Coded 순으로 전환했다. 각 구간에서 서로 다른 데이터를 보냈고, 세 번 모두 처음부터 열어 둔 서버 소켓에서 같은 내용이 왕복했다. 릴레이 로그에는 클라이언트 한 개와 TCP 연결 한 개만 열렸다. 이 결과는 연결 상태를 유지할 수 있음을 확인한 것으로, 무선 전환 성공률이나 전환 지연의 측정값은 아니다.

별도 저속 전환 시험에서 LE Coded 송신을 흉내 낸 스트림에 큰 레코드마다 410 ms 대기를 넣었다. 16,384바이트 원본의 첫 쓰기 도중 Aware로 수동 전환을 요청했다. 약 4.94초 후 기존 릴레이 소켓에서 전환이 끝났다. 열두 조각의 순번·본문과 전환 뒤 내려온 다음 패킷도 확인했다.

## 5. A의 선택형 실험 릴레이

기본 빌드는 공식 원본 소스를 사용한다. [실험 릴레이](../upstream/wireless-relay.patch)는 같은 v2.5.1 소스에 아래 정책을 적용한다. 기존 클라이언트 ID, IPv4 경계, TCP·UDP 형식과 CLI를 유지한다.

- 기존 SYN-ACK을 보낸 뒤 같은 SYN이 다시 오면 같은 순번으로 응답한다. 이미 외부 소켓에 쓴 최근 65,535바이트 안에 온전히 들어가는 중복 업로드에는 현재 누적 ACK만 다시 보낸다. 같은 단계의 재응답 간격은 흐름별 최소 150 ms이다. 일부만 겹치는 본문, 순수 ACK, FIN·RST로 재응답을 유발하지 않는다.
- 다운로드에서 B가 확인하지 않은 본문을 흐름당 초기 4 KiB로 제한한다. 한도의 절반 이상이 미확인 상태일 때 기록한 순번까지 ACK가 300 ms 안에 오면 한도를 두 배로 올리고, 1초 이상 걸리면 절반으로 내린다. 범위는 4,096~65,535바이트이고 B의 실제 수신 윈도우가 더 작으면 그 값을 따른다. 수신 윈도우가 0이면 읽기를 멈춘다. 1 MiB 공용 출력 큐의 마지막 4 KiB에는 TCP 본문을 새로 넣지 않아 빈 TCP 응답과 UDP가 사용할 여지를 남긴다.
- 큐가 차서 지연된 패킷을 보낼 때 TCP 순번은 본문 길이만큼만 전진한다. 대기 중 다른 ACK가 헤더를 덮었으면 길이, 순번, 플래그, 체크섬을 다시 만든다. 이미 닫힌 연결의 대기 패킷은 생략한다.
- 로컬 연결이 동시에 대기하면 다음 연결이 남아 있는 동안 계속 수락할 수 있도록 리스너를 등록한다. 연결 요청 네 건을 미리 대기시킨 시험에서 수정 전에는 일부 ID가 도착하지 않았고 수정 후에는 네 건 모두 순서대로 도착했다. 클라이언트 소켓이 일시적으로 쓰기를 거절하면 기존 버퍼를 유지한다.

Linux 루프백에서 흐름 4개가 각각 수신 윈도우 32 KiB로 다운로드를 시작한 뒤 200 ms 동안 터널을 읽지 않고 추가 ACK도 보내지 않았다. 뒤따른 작은 UDP 응답 앞의 IPv4 데이터는 세 번 모두 기존 131,552바이트, 실험판 16,544바이트였다. ACK가 진행되면 한도가 달라진다. 실제 무선 처리량과 장거리 도달률은 별도 측정이 필요하다. 높은 대역폭과 긴 왕복 지연이 동시에 나타나면 초기 한도가 처리량을 제한할 수 있다.

[루프백 시험](../tests/host/wireless_relay.py)은 제어 응답 유실, 순번 순환, 윈도우 재개, 실제 전송 내용과 체크섬을 검사한다. 선택 부하 시험은 96개 연결에서 공용 버퍼 포화를 유도한다. 이번 패치는 TUN에서 끝내 폐기한 다운로드 본문을 따로 보관하거나 재전송하지 않는다.

## 실기기 채택 기준

같은 두 기기·위치·서버·화면 상태와 A의 인터넷 회선을 유지한다. B의 다른 인터넷 경로를 끄고 [기기 시험 절차](aware-test.md)에 따라 원본과 변경 한 가지를 번갈아 비교한다. 단절·시간 초과도 실패 수에 넣는다.

| 조건 | 비교할 값 | 채택 기준 제안 |
|---|---|---|
| 각 방식으로 10분씩 3회, 다운로드·업로드·동시 전송 | 파일 해시, TCP 수신 패킷당 최종 드롭률, 유효 처리량, 시간당 단절 | 데이터 손상·중복·순서 위반 0건. 드롭이 재현되는 조건에서 최종 드롭률이 줄고 처리량 하락 5% 이내 |
| 동시 전송 중 별도 연결로 짧은 HTTPS 요청 100회 | 첫 바이트 P95, ACK P95·P99, DNS 8초 초과율, 요청 실패 수 | 큐 변경은 첫 바이트 P95가 20% 이상 줄고 실패와 단절이 늘지 않을 때만 확대 |
| 첫 Aware 응답 유실, 경로 취소, 기존 링크 단절, WG03 전환을 각각 20회 | 경로 요청 횟수, 첫 HTTPS 복구 시간, 전환 전 TCP 생존 여부 | 중복 경로 설치·취소 후 재개·이전 패킷 재생 0건. WG03의 기존 90초 복구 구간 내 새 요청 성공과 기존 연결 생존은 별도 집계 |

실기기에서 TCP 쓰기 거절이 관측되지 않으면 1단계의 체감 효과는 미확인으로 둔다. 이 경우에는 대기 시간을 먼저 측정해 2~4단계 중 해당하는 변경만 시험한다.

[build]: ../scripts/build_relay.sh
[smoke]: ../tests/host/relay_smoke.py
[range]: le-coded-range.ko.md
[transfer]: ../android/aware/src/main/java/io/github/gys0821/wgni/Transfer.kt
[service]: ../android/aware/src/main/java/io/github/gys0821/wgni/LinkService.kt
[tun]: ../android/aware/src/main/java/io/github/gys0821/wgni/TunnelSession.kt
[retry]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedTunRetry.kt
[wire]: ../android/aware/src/main/java/io/github/gys0821/wgni/PeerWire.kt
[quality]: ../android/aware/src/main/java/io/github/gys0821/wgni/QualityWatch.kt
[standby]: ../android/aware/src/main/java/io/github/gys0821/wgni/StandbyPolicy.kt
[aware]: ../android/aware/src/main/java/io/github/gys0821/wgni/AwareLink.kt
[sender]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedSender.kt
[tcp]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedTcp.kt
[budget]: ../android/aware/src/main/java/io/github/gys0821/wgni/CodedQueueBudget.kt
[classic]: ../android/aware/src/main/java/io/github/gys0821/wgni/ClassicBatcher.kt
[bt]: ../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothRelay.kt
[protocol]: ../android/aware/src/main/java/io/github/gys0821/wgni/BluetoothProtocol.kt
[sessiontest]: ../android/aware/src/test/java/io/github/gys0821/wgni/TransferSessionTest.kt
[testtun]: ../android/aware/src/test/java/io/github/gys0821/wgni/TestTun.kt
[retrytest]: ../android/aware/src/test/java/io/github/gys0821/wgni/CodedTunRetryTest.kt
[sendtest]: ../android/aware/src/test/java/io/github/gys0821/wgni/CodedSenderTest.kt
[send]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs#L252-L275
[receive]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs#L300-L341
[client]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/client.rs#L256-L269
[window]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs#L113-L123
[handle]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs#L483-L502
[router]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/client.rs#L120-L132
[rst]: https://github.com/Genymobile/gnirehtet/blob/67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6/relay-rust/src/relay/tcp_connection.rs#L539-L576
