# WGNI 0.7.0 · 통신 방식 선택 및 전환 실기기 테스트

[설치와 릴레이 실행](../README.md#install-or-update) · [English checklist](#english-checklist) · [전송 원리](how-it-works.md#bluetooth-setup)

## 준비

1. Android 11 이상인 두 기기에 같은 WGNI Aware 0.7.0 APK(버전 코드 32)를 설치합니다. 일반 연결을 비교할 때는 B의 [앱별 VPN](per-app-vpn.ko.md)을 끕니다. 아래의 앱별 VPN 시험에서 켭니다. [0.6.1 기준 빌드](https://github.com/gys0821/wireless_gnirehtet/tree/87e113e122270b458ee792d9b67fa60cccf1f7d8)와 비교하려면 업데이트 전에 같은 두 기기에서 기준 빌드를 시험하거나, 앱 ID가 다른 빌드를 별도로 설치합니다. 시험마다 버전과 커밋을 기록합니다. 기본 화면에서 **로그**, **진단**, **설정**이 순서대로 표시되는지 확인합니다. **로그**에서는 지난 연결 기록을, **진단**에서는 실시간 상태와 인터넷 검사 기능을 확인합니다.
2. **A · 제공 기기**에서 WGNI의 기본 네트워크로 인터넷 연결이 확인된 모바일 데이터나 인터넷을 지원하는 VPN을 사용합니다. Wi-Fi만으로는 공유할 수 없습니다. 기존 전체 VPN 공유를 시험할 때는 외부 VPN에 WGNI Aware와 Termux를 모두 포함합니다. 처음 설치할 때는 `wgni-aware-0.7.0.zip`을 Termux 홈 폴더에 풀고 `bash "$HOME/wgni-0.7.0/relay.sh"`를 실행합니다. 기존 0.5.0, 0.6.0, 0.6.1 또는 0.6.2 릴레이를 사용하면 경로에 해당 버전의 폴더명을 쓰세요. **B · 수신 기기**의 모바일 데이터와 다른 VPN을 끕니다. 세 방식을 모두 시험할 때에는 양쪽 기기에서 Wi-Fi와 블루투스를 켜고 B의 Wi-Fi 공유기 연결은 해제합니다.
3. 두 기기를 가까이 두고 블루투스를 켭니다. Android 12 이상에서는 요청 시 근처 기기 권한을 허용합니다. Android 11의 B에서는 정확한 위치 권한과 위치 기능을 켭니다. A가 역방향 탐색을 하려면 A에도 같은 설정이 필요합니다. Wi-Fi Aware를 쓰는 Android 11·12 기기는 위치 권한과 위치 기능이 필요합니다. A에서 **자동 · B가 선택**을 유지하고 B에서 사용할 통신 방식을 고릅니다. 첫 시험에는 서로 페어링한 적이 없는 기기 두 대를 권장합니다.
4. 이전 버전에 코드 방식 선택이 있으면 **고정 코드**를 고릅니다. 처음 설정할 때 A에서 **코드 설정 → 자동 생성 → 저장**을 누르고 **보기**로 16자리 코드를 확인합니다. B에서 **코드 설정**을 눌러 같은 코드를 입력하고 **저장**합니다. 이후에는 A에서 **연결 허용**, B에서 **연결**을 누릅니다.

일반 릴레이로 시험할 때는 새 실행 스크립트의 `Use app-controlled relay? [Y/n]` 질문에 **n**을 입력합니다. 타이머 시험에서는 일반 릴레이를 **Ctrl+C**로 종료하고 [앱에서 릴레이 제어하기](per-app-vpn.ko.md#앱에서-릴레이-제어하기)를 따릅니다. [자동 실행 시험](aware-test.md#optional-automatic-startup-on-a)에서는 릴레이를 미리 실행하지 마세요. A의 **연결 허용**으로 시작한 뒤 B가 다시 연결하거나 방식을 전환해도 릴레이가 중복 실행되지 않고 기한이 유지되는지 확인합니다.

기존 앱을 업데이트하려면 앱 ID와 서명 키가 같아야 합니다. GitHub Actions에서 받은 **WGNI LR Test**는 빌드마다 앱 ID가 달라 별도로 설치됩니다. 두 기기에서 기존 앱의 공유와 연결을 종료하고 테스트 앱에 권한과 고정 코드를 다시 설정하세요.

**A의 VPN을 공유할 때**는 WGNI와 Termux를 모두 VPN 적용 대상에 포함하세요. 분할 터널링 설정에 따라 릴레이가 VPN을 거치지 않을 수 있습니다. B에서 예상한 공인 IP가 보이는지 또는 접근 권한이 있는 내부 사이트가 열리는지 확인하세요. B는 Termux가 접근할 수 있는 내부망에도 접속할 수 있으므로 신뢰하는 기기에만 코드를 알려 주세요. Wi-Fi를 끄는 전환 시험에서는 A의 VPN이 모바일 데이터를 사용하도록 하세요.

## 장거리 LE와 자동 전환에서 앱별 VPN 확인

1. 두 기기에 빌드 32를 설치하고 [앱별 VPN](per-app-vpn.ko.md)을 설정합니다. A에서 WGNI Aware만 외부 VPN에 포함하고 Termux를 제외합니다. B에서는 두 브라우저 중 하나만 선택합니다. 다른 인터넷 경로를 끊고 캐시를 쓰지 않는 새 요청으로 두 출구를 비교합니다.
2. 양쪽에 장거리 LE를 고정합니다. 두 앱을 동시에 사용하며 A의 외부 VPN을 끊었다가 다시 연결합니다. 선택한 앱만 차단되고 승인 후 새 연결에서 복구되는지 확인합니다. B에서 목록 변경과 끄기·켜기를 반복합니다.
3. A를 **자동 · B가 선택**으로 바꿉니다. 각 방식에서 나머지 두 방식으로 한 번씩 전환합니다. 각 전환 뒤 앱 목록, 일반망과 VPN 출구, 양쪽 세션 및 공유 타이머를 확인합니다. 새 소켓으로 시험합니다.
4. B에서 **연결이 끊기면 자동 전환**을 켜고 반복합니다. 사용 중인 방식만 불가능하게 하되 다른 방식은 사용할 수 있도록 합니다. 블루투스 자체를 끄면 클래식과 LE가 함께 끊어집니다. VPN 차단 중에도 전환하고, 외부 VPN을 복구하기 전까지 선택 앱이 일반망에 나타나지 않는지 확인합니다.
5. 기존 방식과 같은 거리·방향·화면 상태·전송량으로 측정합니다. 목록 적용 전후의 지연, 손실, 재연결 시간, LE PHY 및 전송 크기를 기록합니다. 무선 재연결 실패와 VPN 승인 실패를 구분합니다.

## 고정 클래식 앱별 VPN 확인

1. 두 기기에 빌드 32를 설치하고 모두 **블루투스 클래식**을 직접 선택합니다. 먼저 Wi-Fi Aware 제어 연결을 끄고 B의 모바일 데이터와 다른 인터넷 경로를 해제합니다.
2. A의 외부 VPN에 WGNI Aware를 포함하고 Termux를 제외합니다. [앱별 VPN 설정](per-app-vpn.ko.md)에 따라 공유를 허용하고 B에서 브라우저 X만 선택합니다.
3. 같은 IPv4 확인 사이트에 X와 일반 브라우저 Y로 새로 접속합니다. 두 출구가 다른지, A에서 확인한 VPN 및 일반 출구와 각각 일치하는지 확인합니다.
4. Y에서 전송을 계속하면서 A의 외부 VPN만 끕니다. X의 새 요청은 실패하고 Y는 유지되어야 합니다. VPN이 돌아오면 A의 자동 재승인과 X의 새 연결을 확인합니다. X가 일반 출구로 나가면 실패입니다.
5. B에서 앱 목록을 바꾸고, 앱별 VPN을 끈 뒤 다시 켭니다. 목록만 바꾸면 기존 연결을 유지합니다. 켜고 끌 때는 B의 WGNI VPN을 유지한 채 클래식 소켓을 다시 인증합니다. A의 승인이 없으면 B가 임의로 일반망을 선택해서는 안 됩니다.
6. 제어 연결 사용, 저장한 기기, 역방향 연결도 각각 반복합니다. 복구 중 상대 공유가 바뀌면 이전 TUN으로 새 공유에 자동 진입하지 않는지 확인합니다. 같은 거리에서 앱별 VPN을 끈 경우와 전송률, 첫 응답 시간, 만료·재전송 횟수를 비교합니다.

## B 앱의 오프라인 표시 확인

1. 두 기기에 같은 버전의 APK를 설치하고 **설정 → 블루투스 · 앱 연결 상태**를 엽니다. 새로 설치했다면 A의 **Wi-Fi Aware 제어 연결 허용**이 꺼져 있고 B에서 **사용 안 함**이 선택되어 있는지 확인합니다. 업데이트했다면 이전에 저장한 설정이 유지되는지 확인합니다. B에서 더 이상 지원하지 않는 설정은 **사용 안 함**으로 표시됩니다. 시험을 위해 두 기기 모두 Wi-Fi를 켜고 A에서 **Wi-Fi Aware 제어 연결 허용**을 켠 뒤 B에서 **Wi-Fi Aware 제어 연결**을 선택합니다. Android 13 이상은 근처 기기 권한, Android 11·12는 정확한 위치 권한과 위치 기능이 필요합니다. B의 모바일 데이터와 Wi-Fi 공유기 연결은 계속 꺼 둡니다.
2. A의 VPN을 유지하고 B에서 **블루투스 클래식**으로 연결합니다. B의 **진단**에서 WGNI VPN, Android 검증 여부와 **기존 Android API에서 연결로 표시**를 확인합니다. 기존 API에 연결이 없으면 보조 경로를 시도합니다. 두 기기가 가까이 있을 때 최대 25초 정도 기다렸다가 **앱 호환용 Wi-Fi Aware 제어 연결 사용 중**과 기존 API의 **예** 표시를 확인합니다.
3. B에서 **인터넷 검사**를 승인하거나 새 HTTPS 페이지를 엽니다. YouTube와 Netflix를 각각 완전히 종료한 뒤 다시 열어 온라인 표시와 실제 재생을 따로 확인합니다. 선택한 전송 방식과 송수신량이 블루투스로 표시되는지 확인합니다. **장거리 블루투스 LE**로 전환해 같은 시험을 반복합니다.
4. B의 Wi-Fi를 끕니다. 제어 연결이 사라져도 블루투스 전송과 VPN은 유지되어야 합니다. 인터넷 검사는 성공하지만 기존 API 결과가 **아니요**라면 일부 앱에서 오프라인으로 표시될 수 있습니다. 두 기기에서 Wi-Fi를 다시 켜고 연결을 새로 시작해 비교합니다. Wi-Fi Aware로 전환하다 취소할 때도 블루투스 연결을 확인합니다.
5. 공유와 연결을 종료한 뒤 B에서 **사용 안 함**을 선택하고 같은 시험을 반복합니다. 제어 연결 없이도 블루투스를 통해 새 HTTPS 페이지를 열 수 있어야 합니다. A의 인터넷 경로, VPN, 거리와 블루투스 방식을 고정하고 각 설정에서 같은 사이트의 속도를 3회 이상 측정해 중앙값을 비교합니다.

제어 연결은 두 기기 사이의 인증과 응답 확인에만 사용합니다. 앱 트래픽은 선택한 블루투스 방식으로 전달됩니다. Wi-Fi Aware 미지원, 권한 부족, 거리 또는 VPN의 로컬 통신 제한으로 제어 연결이 실패할 수 있습니다. 앱별 네트워크 정책이나 전송 속도에 따른 재생 문제는 별도로 확인해야 합니다.

## B에서 통신 방식 선택과 전환

1. A에서 **자동 · B가 선택**으로 공유를 시작합니다. 블루투스 클래식을 포함하려면 Android의 임시 기기 공개 요청을 허용합니다. **A에서 연결 또는 대기 중** 목록에 실제 지원하는 방식이 나타나는지 확인합니다.
2. B에서 **Wi-Fi Aware**를 선택하고 연결합니다. B에서 **통신 방식 전환 → 블루투스 클래식**을 누른 뒤 **장거리 블루투스 LE**, **Wi-Fi Aware** 순으로 바꿔 봅니다. A에서 통신 방식을 직접 바꾸거나 코드를 다시 입력할 필요가 없습니다. 클래식으로 전환할 때 B에 Android 기기 공개 요청이 뜨면 역방향 연결 시험을 위해 허용합니다.
3. 각 전환 뒤 두 화면과 **진단**의 방식이 일치하는지, B에서 새 HTTPS 페이지가 열리는지 확인합니다. VPN과 DNS 설정은 유지됩니다. 전환 중 인터넷이 잠시 끊기고 기존 TCP 연결은 다시 열어야 할 수 있습니다. 타이머를 사용하면 남은 시간이 초기화되지 않는지도 확인합니다.
4. A에서 사용하지 않는 통신 기능을 끄고 B에서 해당 방식으로 변경해 보세요. 45초 안에 새 경로를 찾지 못해도 기존 경로가 정상이라면 웹 페이지를 열 수 있어야 합니다.
5. **로그**에서 직접 전환 요청, 전환 성공과 실패, 대기 모드 변화를 확인합니다. A가 특정 방식 한 가지만 허용한 경우에는 전환 버튼이 표시되지 않습니다. B가 선택하는 방식은 A에서 허용한 통신 방식이며 실제 연결에는 두 기기에서 해당 무선 기능이 작동해야 합니다.

## B의 자동 전환 확인

1. A에서 **자동 · B가 선택**으로 공유를 시작하고 기기 공개를 허용합니다. B에서 **Wi-Fi Aware**를 선택하고 **연결이 끊기면 자동 전환**을 켠 뒤 연결합니다. 이 옵션은 기본적으로 꺼져 있습니다.
2. B의 Wi-Fi만 끕니다. B가 별도 조작 없이 **블루투스 클래식**으로 자동 전환하는지 확인합니다. B의 VPN, DNS 설정과 A의 타이머가 유지되는지 확인하고 새 HTTPS 페이지를 엽니다. Wi-Fi를 다시 켜도 정상적인 클래식 연결이 유지되어야 합니다.
3. B의 블루투스를 끄고 Wi-Fi Aware로 전환하는지 확인합니다. 두 기기에서 장거리 LE를 지원하면 A에서 기기 공개를 거절해 클래식을 제외하고 1~2단계를 반복합니다. 이번에는 장거리 LE로 전환해야 합니다.
4. 자동 전환 도중 **전환 취소**를 누른 뒤 원래 무선 기능을 다시 켭니다. 최초 연결 끊김부터 90초 이내에 기존 방식으로 복구되는지 확인합니다. B에서 자동 전환을 끄고 다시 연결한 뒤 수동으로 선택할 때만 다른 방식으로 전환되는지도 확인합니다.

B는 기존 방식을 사용할 수 있으면 먼저 약 8초 동안 재연결을 시도합니다. 인증을 진행 중이면 해당 제한 시간 안에서 결과를 기다립니다. 장거리 LE로 재연결하는 중 A를 찾았다면 연결 설정을 시작한 시점부터 최대 12초까지 PHY 확인과 소켓 연결을 기다릴 수 있습니다. A를 찾지 못한 검색에는 추가 시간이 주어지지 않습니다.

이후 A가 제공하고 B에 권한이 있는 다른 방식 중 Wi-Fi Aware, 블루투스 클래식, 장거리 블루투스 LE 순으로 시도합니다. 90초의 복구 시간 안에서 후보가 두 개면 첫 번째는 최대 35초, 마지막 후보는 최대 45초까지 시도합니다. 전환할 때마다 양쪽 **로그**에서 실제로 연결된 방식을 확인합니다.

## 저장된 클래식 기기 확인

1. 두 기기에 같은 고정 코드를 저장하고 클래식으로 연결한 뒤 공유를 종료합니다. B에서 **블루투스 클래식**을 선택하고 표시된 기기 주소를 눌러 **저장된 A 기기** 목록을 확인합니다. **별칭**으로 이름을 바꾸고 **저장**으로 다른 테스트 기기의 주소를 입력해 봅니다. 원래 A를 다시 선택하고 앱을 재시작해 선택과 별칭이 유지되는지 확인합니다.
2. A에서 **자동 · B가 선택**을 고르고 **이전 기기용으로 바로 시작 (공개 생략)**을 켭니다. B에서 **저장된 기기로 연결**을 켜고 연결합니다. A를 공개하지 않고 연결되는지, Wi-Fi Aware에서 클래식으로 전환할 때도 저장된 기기로 직접 연결하는지 확인합니다.
3. B에서 연결을 끊고 A에서 **A 다시 공개**를 누릅니다. B에서 **저장된 기기로 연결**을 끈 뒤 다시 연결해 코드로 검색하는지 확인합니다. 연결을 끊고 전원이 꺼진 다른 테스트 기기를 선택합니다. **저장된 기기로 연결**을 다시 켠 뒤 연결하면 직접 연결에 실패한 후 같은 코드의 A를 검색해야 합니다.
4. 연결을 끊고 기기 하나를 **삭제**합니다. B의 고정 코드를 변경하거나 삭제하면 나머지 목록도 사라져야 합니다.

B는 기기 주소와 별칭을 최대 32개까지 암호화해 보관합니다. 기기별로 추가하거나 마지막으로 연결에 성공한 뒤 7일이 지나면 만료됩니다. 주소로 직접 연결해도 코드 인증을 거치며 소켓 연결에 실패하면 검색을 시도합니다.

## 블루투스 클래식 역방향 연결 확인

1. 두 기기에 동일한 새 고정 코드를 설정합니다. A에서 공유를 시작하고, A의 공개 시간이 끝날 때까지 기다립니다. A는 공유를 계속합니다. B에서 클래식을 선택하고 기기 공개를 허용합니다. 이미 연결한 적이 있는 고정 코드를 사용하면 기기 탐색을 생략할 수 있습니다.
2. B는 먼저 A를 탐색합니다. 약 14초 후에도 연결되지 않으면 지원 기기에서 B의 RFCOMM 수신 소켓을 열고 일반 BLE 1M으로 요청을 알립니다. 진행 중인 탐색에 따라 몇 초 더 걸릴 수 있습니다. A가 해당 요청을 감지하면 자동으로 B를 탐색하고 연결합니다. 이 과정에서 A의 화면을 조작하지 않습니다.
3. 양쪽 **로그**에서 **A에서 B로 연결한 RFCOMM 소켓 선택** 표시와 연결 성공을 모두 확인합니다. B에서 모바일 데이터를 끈 채 새 웹 페이지를 엽니다. BLE 보조 광고와 장거리 블루투스 LE 전송은 별개입니다.
4. **자동 · B가 선택**에서도 새 코드로 Wi-Fi Aware에 먼저 연결한 뒤 위 시험을 반복합니다. 역방향 대기 중 **전환 취소**를 누르는 경우도 확인합니다.
5. 연결이 안 되면 **진단** 또는 **로그**에서 양쪽의 검색 요청·시작·종료, Android 감지 알림 수, 후보 수, SDP 조회, BLE 광고 감지, 역방향 검색 수를 비교합니다. B의 후보와 SDP가 0회여도 역방향 연결이나 저장한 기기 직접 연결이 성공할 수 있습니다.

**양방향 연결 시도를 확인하려면** 두 기기의 공개를 모두 허용합니다. A는 B를 탐색하면서도 정방향 수신 소켓을 열어 둡니다. B는 역방향 대기 중 새 탐색과 서비스 조회를 멈춥니다. 이번에 조회한 기기에서 현재 서비스 UUID와 정확히 일치하는 SDP 응답이 늦게 오면 B는 역방향 광고와 수신 소켓을 유지한 채 정방향 연결을 시도합니다. 이때 정방향 시도가 지연되거나 실패해도 A에서 B로 연결할 수 있습니다. B의 정방향 시도는 한 번에 하나씩 최대 3회이며 역방향 대기 시간은 최대 24초로 유지됩니다. 양쪽 로그에서 실제로 선택한 방향과 인증 성공 여부를 확인하세요.

## 보조 검색과 전환 취소

1. 양쪽에서 지원하는 무선 기능과 앱 권한을 모두 켭니다. Wi-Fi Aware로 연결한 뒤 B에서 블루투스 클래식으로 전환합니다. **진단**에서 선택한 방식과 보조 검색 방식을 확인합니다. 기존 연결로 A에 대기 강화를 요청하고, 다른 사용 가능한 방식으로도 같은 세션의 A를 찾습니다. 보조 검색이 성공해도 데이터는 선택한 방식으로만 전환됩니다.
2. A의 클래식 공개 시간이 끝날 때까지 기다립니다. 기기 공개 상태가 연결 대기 목록과 별도로 표시되는지 확인합니다. A를 다시 공개하지 않고 B에서 클래식으로 전환합니다. [역방향 연결 절차](#블루투스-클래식-역방향-연결-확인)를 따릅니다. 주변 기기가 많을 때는 B의 진단에서 기기 감지, 서비스 조회, 시간 초과와 늦은 일치 응답을 살펴봅니다.
3. B에서 새 방식을 탐색하거나 인증하는 중에 **전환 취소**를 누릅니다. 기존 경로로 새 웹 페이지를 열고 VPN과 타이머가 유지되는지 확인합니다. **로그**에 취소가 남고 45초 뒤 전환 실패가 추가되지 않아야 합니다. 새 경로로 VPN이 바뀌면 취소 버튼이 사라집니다.
4. 전환을 시도하는 동안 기존 경로를 끄고 취소합니다. 원래 무선 기능을 다시 켜면 남은 복구 시간 내에 원래 방식으로 연결을 시도해야 합니다. 취소 후 같은 방식을 다시 골라도 앞선 시도의 결과가 개입하지 않아야 합니다.
5. 장거리 블루투스 LE와 클래식을 함께 검색하면 선택한 방식에 먼저 3초를 줍니다. 연결 설정이 시작되면 다른 블루투스 검색을 중단합니다. Android의 검색 제한에 따라 보조 검색이 늦어질 수 있습니다.

## 기존 경로가 불안정할 때

수동 전환을 확인하려면 B의 **연결이 끊기면 자동 전환**을 꺼 두세요.

1. A에서 **자동 · B가 선택**을 켜고 양쪽에서 Wi-Fi와 블루투스를 허용합니다. Wi-Fi Aware로 연결한 뒤 A에서 **절전 대기 모드**가 표시되는지 확인합니다. 별도의 속도 측정은 하지 않습니다.
2. 양쪽의 Wi-Fi만 꺼서 기존 연결을 끊습니다. B의 **연결 끊김** 화면에서 90초 안에 **통신 방식 전환**을 눌러 장거리 블루투스 LE를 선택합니다. A가 **집중 대기 모드**로 전환해 새 연결을 수락하는지 확인합니다. A에서 별도로 공유를 다시 시작할 필요가 없습니다.
3. 같은 시험을 블루투스 클래식에서 Wi-Fi Aware로 진행합니다. B가 새 경로를 찾는 도중에 기존 연결을 끊어도 선택이 유지되는지 확인합니다. 다시 클래식으로 전환할 때는 이전에 인증한 기기로 직접 연결을 시도하는지 확인합니다.
4. 기존 경로가 동작할 때는 B가 선택한 방식으로만 전환되는지 확인합니다. 대기 중 LE 광고 간격은 평상시 1초, 집중 대기 시 0.1초를 요청합니다. A에서 대기 경로가 실패하면 30초 또는 2초 후에 재시도합니다. 기기 상태에 따라 실제 시간은 달라질 수 있습니다.
5. 두 경로 모두 끊어 둔 상태에서 각 기기가 연결 끊김을 감지한 후 90초의 복구 시간이 끝나면 일반 재연결 정책을 따릅니다. 이 과정에서 공유 종료나 타이머 만료 후에 새 연결이 시작되지 않는지 확인합니다.

## 연결 방식별 확인

| 무선 통신 방식 | 연결 절차와 기대 결과 |
| --- | --- |
| 블루투스 클래식 | A에서 공유를 시작하고 Android가 요청하면 일시적으로 기기 공개를 허용합니다. B에서 **연결**을 누르고 VPN 요청을 승인합니다. B가 같은 코드의 서비스를 자동으로 찾는지 확인합니다. 연결 후 **진단**에서 RFCOMM을 확인합니다. |
| 장거리 블루투스 LE | 두 기기 모두 LE Coded PHY와 확장 광고를 지원해야 합니다. A에서 공유를 시작하고 B에서 같은 코드로 연결합니다. B가 A의 광고를 자동으로 찾는지 확인합니다. B의 진단에서 LE L2CAP CoC와 송수신 양방향 LE Coded PHY 확인 문구를 확인합니다. |
| Wi-Fi Aware | 공유를 종료하고 양쪽의 Wi-Fi를 켠 뒤 액세스 포인트 연결을 해제합니다. [기존 테스트 절차](aware-test.md)로 연결과 복구를 확인합니다. |

블루투스 두 방식 모두 사전 페어링 없이 시험할 수 있습니다. Android에서 공개를 허용한 기기는 최대 5분간 주변 기기에 표시됩니다. 공개 시간이 끝나도 기존 연결은 유지됩니다. 공유를 시작할 때 A에서 공개를 거절하면 자동 모드는 클래식을 제외하고 대기합니다. 클래식 단독 모드는 공유를 시작하지 않습니다. B에서 공개를 거절하면 정방향 탐색을 계속합니다.

## 블루투스 두 방식의 전송 효율과 응답성 비교

클래식에서는 양쪽 기기가 RFCOMM으로 패킷을 보내는 동안 다음 패킷을 최대 65,535바이트까지 대기시킬 수 있습니다. 전송을 새로 시작할 때 최대 1.5ms 동안 패킷을 모아 순서대로 최대 3,942바이트씩 묶습니다. 더 큰 패킷은 단독으로 보냅니다. A에 순수 TCP ACK가 도착하면 대기를 즉시 끝내고, 이미 대기 중인 일반 패킷과 ACK를 순서대로 한 레코드에 담을 수 있습니다. 한 레코드에서 연속된 순수 ACK는 최대 8개까지 묶습니다.

1. 같은 위치에서 같은 서버와 파일을 사용해 클래식과 장거리 LE를 각각 시험합니다. 이전 빌드와 비교할 때는 양쪽 APK를 함께 바꾸고, 방식마다 다운로드와 업로드를 각각 3회 이상 측정합니다. 전송 시간의 중앙값, 파일 해시, 연결이 끊긴 횟수를 기록합니다.
2. B에서 TCP로 파일을 올리는 동안 A의 **진단**에서 **TCP ACK 묶음 전송**으로 절약한 바이트 수를 확인합니다. 연결이 끝나면 **로그**의 해당 연결 상세 정보에서도 확인할 수 있습니다. A가 이미 받은 확인 패킷 여러 개를 묶었을 때만 값이 증가합니다. 클래식에서는 같은 레코드 안에서 순수 ACK가 연속으로 나올 때 두 번째부터 각각 18바이트를 집계합니다. ACK와 일반 패킷을 섞어 보내면서 절약한 바이트는 이 값에 포함되지 않습니다. 장거리 LE에서는 새로 읽은 데이터의 첫 패킷이 ACK인 경우 이를 먼저 따로 보냅니다. 0바이트도 정상이며 이전 빌드의 기록에는 이 항목이 없습니다.
3. B에서 큰 파일을 업로드하면서 작은 HTTPS 페이지를 여러 번 열어 첫 응답 시간과 DNS 지연을 비교합니다. 양방향 전송 중에도 업로드한 파일의 해시가 원본과 같은지 확인합니다. 이어서 **통신 방식 전환**을 누르고 변경이 끝나기 전에 취소해 기존 연결을 확인합니다. 다시 전환한 뒤에도 VPN과 타이머가 유지되고 새 요청이 성공하는지 봅니다.
4. 클래식과 장거리 LE 사이의 전환을 짧은 간격으로 반복합니다. Android의 스캔 제한이 걸리면 B는 제한이 풀릴 때 BLE 보조 검색을 다시 시도합니다. 대기 중 연결이나 취소가 완료되면 예약된 검색이 시작되지 않아야 합니다.

절약량은 블루투스 암호화에 쓰는 길이 정보와 인증 태그의 감소분입니다. 같은 TCP 연결 안에서는 중복 ACK와 수신 창 갱신을 포함해 모든 패킷의 순서를 유지합니다. 앱의 송수신량은 기존과 같이 IP 패킷 전체를 집계합니다.

## 장거리 LE에서 DNS 캐시 확인

직접 관리하는 DNS 서버 두 대를 B의 **사용자 지정** DNS로 설정합니다. 장거리 LE로 연결한 뒤 B에서 로컬 캐시를 거치지 않는 도구로 같은 이름을 UDP 53번 포트에 질의합니다. 각 서버의 질의 기록과 응답을 대조합니다.

1. 첫 서버가 응답하기 전에 1초 간격으로 같은 질의를 다른 포트에서 보냅니다. 서버에는 질의가 한 번 도착하고 두 요청 모두 응답을 받아야 합니다. 전송이 막혀 있으면 중복 질의는 계속 합칩니다. 실제 송신 완료 후에는 최근 응답 속도에 따라 3~6초 뒤부터 앱의 재질의를 전달할 수 있습니다.
2. TTL이 10초인 응답을 받은 뒤 같은 서버에 다시 질의합니다. TTL이 줄어드는지, 만료 뒤에는 서버에 새 질의가 도착하는지 확인합니다.
3. 같은 이름을 두 번째 서버에 질의해 해당 서버의 응답이 오는지 확인합니다. 클래식으로 전환했다가 장거리 LE로 돌아온 뒤 첫 서버에도 새 질의가 도착해야 합니다.

## 장거리 LE 다운로드와 업로드 비교

[장거리 LE 개선 설계와 비교 실험](le-coded-range.ko.md)에서 최초 연결, 연결 유지, 전송 지연을 따로 평가하는 방법과 0.6.2의 기준값을 확인할 수 있습니다.

0.6.1 기준 빌드는 신호와 전송 상태에 따라 S=2 또는 S=8을 요청합니다. **0.6.2부터는 두 기기 모두 거리에 관계없이 S=8만 요청합니다.** A는 첫 연결을 위해 LE Coded 확장 광고를 보낼 때 높은 송신 출력을 요청합니다. 초기 광고 간격은 기존 250ms에서 100ms로 줄였고 대기 중 광고 간격은 그대로입니다. Android에서 양방향 LE Coded PHY를 확인할 수 있지만 실제 적용된 코딩 방식은 알 수 없습니다. 전송 속도가 낮아질 수 있으며 실제 통신 거리가 늘어난다는 보장은 없습니다.

1. **측정 준비** · A는 같은 장소에 두고 설치한 Termux 릴레이를 그대로 사용합니다. B의 모바일 데이터와 Wi-Fi 공유기 연결을 끄고 **연결이 끊기면 자동 전환**을 해제합니다. B의 **설정 → 블루투스 · 앱 연결 상태 → B · 수신 기기**에서 **사용 안 함**을 고릅니다. 신뢰할 수 있는 같은 서버에서 TCP 기반 HTTPS로 내려받고 올릴 공개용 시험 파일을 준비합니다. 캐시를 끄고 A의 모바일 데이터 사용량에 유의하세요.
2. **단독 연결** · 양쪽에서 **장거리 블루투스 LE**를 선택하고 가까운 거리에서 연결합니다. B의 **진단**에서 양방향 LE Coded 확인 문구와 LE L2CAP CoC를 확인합니다. 양방향 PHY를 확인하지 못하면 연결을 중단합니다.
3. **방향별 측정** · B에서 30초 이상 다운로드한 뒤 잠시 쉬고, 30초 이상 업로드합니다. B의 수신량은 다운로드 때, 송신량은 업로드 때 증가해야 합니다. 파일 크기와 전송 시간으로 각 방향의 평균 속도를 계산하고 가능하면 파일 해시도 대조합니다. A의 TCP 분할 횟수는 장거리 LE로 보내는 큰 TCP 데이터 패킷이 있을 때만 늘어납니다. 0회여도 작은 패킷만 받았다면 정상입니다.
4. **연결 유지 거리** · 기기 방향을 유지하며 B만 일정한 거리씩 멀리 옮겼다가 같은 경로로 돌아옵니다. 각 지점에서 거리, 장애물, B의 신호 세기(RSSI), 양방향 속도와 끊김 횟수를 기록합니다. 가까운 곳에서도 양쪽 **진단**에 표시되는 송신 요청이 S=8인지 확인합니다. 설정 조정 제한 메시지가 있으면 함께 기록하세요.
5. **새로 연결할 수 있는 거리** · 같은 지점에서 공유를 종료하고 다시 시작합니다. B에서 **연결**을 누른 시점부터 양쪽이 연결될 때까지 걸린 시간과 실패 횟수를 기록합니다. 새 HTTPS 페이지를 열어 실제 통신 여부를 확인합니다. 가까이에서 먼저 연결하면 새 연결이 어려운 거리에서도 기존 연결이 유지될 수 있습니다.
6. **첫 연결이 불안정할 때** · A를 겨우 찾을 수 있는 위치에서 연결을 시작합니다. 연결 설정 중 B를 잠시 멀리 옮겼다가 돌아옵니다. 일시적인 오류로 다시 검색해도 처음 **연결**을 누른 시점부터 2분 안에 연결하거나 종료하는지 확인합니다. 양쪽 **로그**에서 첫 오류를 찾고 LE 검색, GATT 연결, PHY 오류 번호가 있으면 기록합니다. 재시도 중 취소했을 때 뒤늦게 연결되지 않는지도 확인합니다.
7. **느린 다운로드** · 신호가 약한 위치에서 큰 파일을 내려받는 동안 작은 HTTPS 페이지를 열고 B를 A 쪽으로 옮깁니다. 전송 중에는 A의 **진단**에서 TCP 분할 상한과 분할 횟수를 확인합니다. 다운로드가 끝나면 파일 해시와 양쪽의 전송 지연 기록을 대조합니다. A의 송신이 반복해서 느려지면 분할 대상 TCP 패킷의 크기 상한을 1,500바이트에서 1,024바이트, 768바이트 순으로 낮추고 전송이 안정되면 다시 높입니다. VPN MTU와 UDP 처리 방식은 그대로입니다.
8. **끊김 후 복구** · 고정 코드로 먼저 연결한 뒤 A의 공유를 유지한 채 B를 통신 범위 밖으로 옮겨 연결이 끊길 때까지 기다립니다. B를 다시 가져온 시점부터 새 HTTPS 페이지가 열릴 때까지 걸린 시간, VPN 유지 여부와 양쪽의 첫 오류를 기록합니다. 재시도 간격은 1초, 2초, 4초, 8초, 이후 10초입니다. Android의 스캔 제한으로 더 늦어질 수 있습니다. B에서 직접 연결을 끊으면 재시도도 멈춰야 합니다.
9. **자동 모드** · A에서 **자동 · B가 선택**으로 다시 시작합니다. B가 처음부터 장거리 LE를 고른 경우와 Wi-Fi Aware 또는 클래식에서 장거리 LE로 전환한 경우에 3~4단계를 반복합니다. 전환이 끝난 뒤부터 시간을 재고 VPN 유지 여부와 양쪽 **로그**를 확인합니다.

B는 약 5초마다 진단용 RSSI를 읽습니다. 전송이 막히면 측정을 건너뛰고 읽기에 여러 번 실패하면 간격을 늘립니다. 마지막 측정 후 15초가 지나면 진단과 로그에서 이전 측정값으로 구분합니다. 오류가 난 시점의 신호를 해석할 때는 측정 후 경과 시간도 함께 확인하세요. 높은 연결 우선순위나 ATT MTU 확대를 요청하지 않습니다. Android가 알려 준 ATT MTU가 표시되어도 실제 데이터를 보내는 CoC의 최대 송수신 크기와는 별개입니다.

빌드마다 거리와 서버를 맞춰 각 조건을 3회씩 측정하세요. 연결 성공 횟수와 연결 시간, 다운로드와 업로드 속도의 중앙값을 거리별로 비교합니다. 신호가 약한 지점에서는 같은 시간 동안 끊긴 횟수와 통신 재개 시간도 비교하세요. [장거리 LE 동작 원리](how-it-works.md#bluetooth-le-long-range)

### 장거리 LE 변경 전후 비교

- A의 **자동**과 LE 단독을 번갈아 시험합니다. 첫 8초 동안 Classic 보조 탐색을 줄인 영향은 B의 첫 광고 감지 시간, 발견 시 신호 세기, Classic 첫 연결 시간으로 확인합니다. A의 광고 출력은 데이터 송신 출력과 구분합니다. B의 일시적인 PHY 오류 후에는 양방향 Coded 유지와 실제 데이터 진행을 확인합니다.
- 16 KiB 이상의 TCP 응답을 계속 받으며 다른 연결에서 캐시되지 않은 UDP DNS 질의와 짧은 HTTPS 요청을 보냅니다. A의 CoC 최대 송신 크기와 분할 상한, 첫 응답 시간과 아래의 ACK 지연을 기록합니다. B의 VPN 대기열에 정체가 생기면 진단에서 TCP 복구, TCP 드롭, UDP 드롭을 구분해 확인합니다.
- 자동 모드에서 B만 먼저 단절을 감지하는 경우를 시험합니다. A에서 50초 이상 무수신이고 이 기간에 PING 두 건 이상을 전송했다면 같은 세션으로 LE 재연결을 시도합니다. 기존 경로가 먼저 살아나는 경우, 실제 단절, 사용자 중지를 나눠 확인합니다. 구버전과 새 버전의 A·B 역할도 바꿔 반복합니다.

### 장거리 LE에서 DNS 지연 확인

1. B의 업로드와 다운로드를 각각 진행하며 캐시에 없는 이름을 조회합니다. 양쪽의 전송 속도와 ACK 지연을 기록하고 B에서 DNS 대기·쓰기와 송신 후 시간을 비교합니다. 전자는 로컬 송신 적체를 보여 주고 후자는 A의 인터넷과 돌아오는 무선 전송까지 포함합니다.
2. 시험용 DNS 서버에서 첫 네 질의의 응답을 각각 약 8.3초 늦춥니다. 한 번씩만 조회하는 서로 다른 이름을 1초 간격으로 보냅니다. 네 건 모두 8초 이상 걸리고 응답 간격이 5초 미만이면 지연 건수는 네 건 늘고, 경고와 정상화는 한 번씩 표시되어야 합니다. 마지막 지연 해소 뒤 약 5초간 새 지연이 없어야 정상화됩니다.
3. B의 VPN 전달 복구와 최종 드롭도 확인합니다. DNS 드롭은 전체 UDP 드롭에 포함됩니다. 두 값을 합산하지 마세요. 같은 거리에서 이전 빌드와 교대로 시험하며 최근 최대 128건의 P50·P95·최대 지연과 실제 페이지 열기 성공률을 비교합니다.

### 장거리 LE 양방향 TCP ACK 우선 송신 확인

1. **단방향 기준값** · 앞의 3단계에서 B가 업로드할 때는 A의 **진단**, B가 다운로드할 때는 B의 **진단**에서 **TCP ACK 송신** 수를 확인합니다. 옵션과 데이터가 없고 ACK 플래그만 설정된 40바이트 IPv4 TCP 패킷을 집계합니다. 첫 송신이 완료되면 항목이 나타납니다.
2. **동시 전송** · B에서 서로 다른 TCP 연결로 업로드와 다운로드를 30초 이상 동시에 진행합니다. 양쪽에서 **우선 송신** 수와 **이 기기의 ACK 송신 지연**을 기록합니다. 장거리 LE에서는 패킷 사이 또는 A의 분할 전송 도중에 다른 연결의 ACK를 한 레코드씩 먼저 보낼 수 있습니다. A는 같은 연결의 연속된 ACK를 최대 4개까지 묶고 B는 하나씩 보냅니다. 실제로 앞선 패킷을 추월한 ACK만 우선 송신으로 집계하므로 0개도 정상입니다.
3. **지연과 안정성** · 송신 지연은 ACK를 대기열에 넣으려는 시점부터 이 기기에서 쓰기가 끝날 때까지의 시간입니다. 대기열에 자리가 날 때까지 기다린 시간도 포함하며 상대 기기와의 왕복 시간은 측정하지 않습니다. P95와 P99는 최근 최대 256개, 최대 지연과 송신 수는 이번 연결 시도 전체를 기준으로 합니다. 양쪽 **로그**에서도 확인하고, 재연결 후에는 새로 집계하는지 봅니다.
4. **비교** · 같은 거리와 서버에서 우선 송신 적용 전후의 양방향 속도, 작은 HTTPS 페이지의 첫 응답 시간, 전송 정체와 끊김 횟수를 비교합니다. 두 파일의 해시도 대조합니다. 클래식과 Wi-Fi Aware로 전환하면 장거리 LE의 ACK 지연 항목이 사라져야 합니다. 무선 도달 거리는 앞의 4~5단계에서 별도로 확인합니다.

## 진단과 기록

- **인터넷과 트래픽** · B에서 새 HTTPS 페이지를 열고 양쪽 **진단**의 송수신량과 최근 응답을 확인합니다. **인터넷 검사**를 승인하면 Google의 `connectivitycheck.gstatic.com`에 HTTPS 요청을 한 번 보냅니다. Google에 공인 IP가 보이며 데이터 요금이 발생할 수 있습니다. A의 검사는 WGNI의 기본 네트워크(모바일 데이터 또는 VPN)를 사용하므로 Termux의 실제 경로는 확인할 수 없습니다. B의 검사는 WGNI VPN을 사용합니다.
- **전송 지연** · 송신이 막히면 장거리 LE는 10초, Wi-Fi Aware와 클래식은 5초부터 경고가 발생할 수 있습니다. 상대 기기 응답이 없는 경우는 30초, B에서 수신 없이 송신만 계속되는 경우는 약 15초로 세 방식이 같습니다.
- **DNS** · 일반 UDP 53 질의에서 응답이 8초 이상 지연되면 B의 진단과 기록에 경고가 나타나는지 확인합니다. 정상 응답 뒤 회복 기록도 확인합니다. 암호화된 DNS를 쓰는 앱의 질의는 이 통계에 포함되지 않습니다.
- **복구와 종료** · [고정 코드](../README.md#fixed-code)로 연결하고 B의 블루투스를 잠시 껐다 켭니다. 같은 세션이 유지되면 B가 재연결하고 트래픽이 재개되는지 확인합니다. A에서 공유를 끝내면 B의 VPN도 종료되어야 합니다. [타이머 릴레이](../README.md#sharing-timer)에서도 만료 시 종료되는지 확인합니다.
- **오류와 개인정보** · 서로 다른 코드로는 연결이 완료되지 않아야 합니다. 검색 시간 초과나 연결 실패가 발생할 수 있습니다. **로그**에서 최초 오류와 통신 방식을 양쪽에서 비교합니다. **내보내기** 파일에 코드, PIN, 기기 주소와 별칭, 패킷 내용이 없는지 확인합니다. 통신 방식이 저장되지 않은 이전 기록에는 Wi-Fi Aware가 표시됩니다.

## English checklist

1. Install the same WGNI Aware 0.7.0 APK (version code 32) on both devices and [start the relay on A](../README.md#install-or-update). Turn off per-app VPN on B for the standard tests. Enable it for the fixed Classic checks below. Use validated mobile data or an internet-capable default VPN on A. For VPN sharing, include WGNI and Termux and verify the route from B. Disable B’s mobile data and disconnect B from Wi-Fi access points. Enable both radios for switching tests. Save the [same fixed code](../README.md#fixed-code) on both devices.
2. Start with two unpaired devices on the same build. Set A to **Auto · B chooses** and tap **Allow connections**. On B, connect and use **Switch connection method** to move between the offered methods. Verify that the VPN remains open and a sharing timer continues to count down. Follow [Connect the devices](../README.md#connect-the-devices) for each method. Allow temporary Classic visibility on A. Verify that B discovers A without a device picker. After A’s visibility expires, allow B to be visible and check that a reverse connection works without touching A. See the [reverse test checklist](aware-test.md#10-test-classic-discovery-and-switching). Check RFCOMM for Classic and LE L2CAP CoC for Long Range in **Diagnostics**. B should show the initial bidirectional LE Coded check.
3. Open a new HTTPS page on B. Compare traffic, DNS and peer activity. Optionally approve [Check internet](../README.md#connection-log) on each device. Verify that a mismatched code prevents access.
4. Toggle Bluetooth on B and check reconnection to the same session. On A, [set up app control](../README.md#sharing-timer). Test **Stop allowing** and timer expiry separately. Verify that the launcher exits in both cases. Repeat with [automatic startup](aware-test.md#optional-automatic-startup-on-a) and check that only **Allow connections** is needed for each new session after setup and permissions. Compare **Log** on both devices and verify that the exported text includes the method and omits secrets, device addresses and aliases.
5. Repeat the [Wi-Fi Aware tests](aware-test.md) with Wi-Fi enabled. Record the commit, device models, Android versions, method, distance and any error codes for each run.
6. With Auto on A, disable only the active radio. Keep A’s internet connection available, using mobile data if you turn off Wi-Fi. During the 90-second recovery period, use B to select a working alternate. Repeat while disabling the original path during discovery. Check the standby state, new traffic and unchanged VPN on B. A failed 45-second search should leave a healthy primary link available.
7. Cancel a switch during discovery and authentication. Verify that the original VPN, DNS and timer survive. Repeat after losing the original link and check that recovery resumes on the original method. Review Classic visibility, SDP counts and helper outcomes on both devices.
8. [Compare Long Range downloads and uploads](aware-test.md#11-compare-le-long-range-downloads-and-uploads) with A offering only Long Range and again with Auto. Test both a running connection and a new connection at each distance. Check for S=8 requests on 0.6.2 and 0.7.0. Android cannot report the actual coding scheme or guarantee a working distance.
9. During a TCP upload, check the ACK savings on A. A value of zero is normal when ACKs arrive individually. On Classic, queued data and ACKs can share a record. Only consecutive pure ACKs count toward ACK savings. Open small HTTPS pages during a large upload, cancel a method change and then complete a second change. Compare first-response times and verify file contents in separate uninterrupted runs.
10. On a fresh install, verify that **Allow Wi-Fi Aware control links** is unchecked on A and B’s setting is **Off**. With A’s VPN on, try both Bluetooth methods with **Allow Wi-Fi Aware control links** enabled on A and **Wi-Fi Aware control link** selected on B. Check the control link, legacy Android connection status and HTTPS access separately on B. Reopen affected apps and compare playback. Disable Wi-Fi on B and verify that the Bluetooth tunnel and HTTPS access survive. Repeat with the option off and compare throughput under the same conditions.
11. Follow the [saved device and automatic switching tests](aware-test.md#10-test-classic-discovery-and-switching). Verify that B can move between Wi-Fi Aware and Classic after a disconnect and that a manual cancellation takes priority.
12. On Long Range, check A’s **TCP ACKs sent** during uploads and B’s during downloads. Then run both for at least 30 seconds on separate TCP connections. Record **Prioritized**, local P95/P99 and maximum delay on both phones in **Diagnostics** and **Log**. A zero priority count is normal if no ACKs passed older traffic. Compare file hashes, throughput, first-response times and stalls at the same distance before and after the change. Reconnect to check that counters reset. Classic and Wi-Fi Aware should omit Long Range ACK delay.
13. On Long Range, send matching UDP DNS queries from different ports on B to the same configured resolver one second apart before the first reply. Check that both receive answers from one upstream request. Verify that the remaining TTL decreases, then check that a new request goes upstream after expiry, when using a different resolver and after switching away and back.


### Classic per-app VPN

Use build 32 and select **Bluetooth Classic** manually on both devices. Repeat the [exit, loss and recovery checks](aware-test.md#12-test-per-app-vpn) over Classic. Keep the Aware control link off first, then repeat with it enabled. Verify normal and reverse connections, saved devices, changes to the active list and switching per-app VPN on and off from B. Compare throughput and latency at the same distance. A lost VPN must block selected apps while ordinary apps can still use Termux.


### Long Range and Auto per-app VPN

Repeat the exit and loss tests with Long Range fixed on both phones. Set A to Auto and switch between all three methods from B in both directions. Repeat with automatic switching on disconnect and while the VPN is blocked. Only new requests after VPN approval may use the VPN exit. Check the ordinary exit independently. Compare idle and loaded latency, drops and recovery time with per-app VPN off at the same distance.
