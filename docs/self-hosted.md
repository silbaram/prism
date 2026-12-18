# Prism 독립 설치 운영

Prism API와 Admin은 JDK 21, MySQL 8.4에서 실행합니다. 고객별로 독립된 설치를 운영하고 스테이징과 운영에는 서로 다른 DB, API 주소, SDK 키, 관리자 자격 증명을 사용하세요. 한 설치의 SDK 키들은 그 설치의 활성 실험 설정을 공유합니다.

## 실험을 저장하는 로컬 개발 환경

개발자가 자기 컴퓨터에서 서비스와 연동할 때 사용합니다. 예제 실험 없이 시작합니다. 먼저 모의 결제를 체험하려면 [일회용 결제 예제](#결제-예제로-바로-시작하기)를 선택하세요. 여러 사람이 사용하는 스테이징과 운영 배포는 [설치별 설정 생성](#설치별-설정-생성)을 따르세요.

Linux에서 Python 3.11 이상, JDK 21, Docker Compose v2를 준비하고 ZIP을 푼 폴더에서 실행하세요. 처음에는 존재하지 않는 새 경로가 필요합니다.

```bash
python3 quickstart.py --doctor
python3 quickstart.py --workspace "$HOME/prism-dev"
```

1. 첫 명령은 ZIP 파일 구성, Java와 Compose 버전, Docker 연결을 확인합니다. 두 번째 명령도 시작 전에 같은 점검을 실행합니다. 첫 실행 시 관리자의 암호를 두 번 입력하세요. 설정 폴더에는 해시를 저장합니다.
2. 터미널에 표시된 Admin 주소에서 `admin`으로 로그인합니다. **기능 키 등록**을 선택해 서비스에서 변경할 설정을 입력합니다. 결제 화면으로 연습할 때는 **주문 요약 예시 채우기**를 누른 뒤 **기능 등록**을 선택하세요.
3. **이 기능으로 실험 만들기**를 누르면 A/B를 50%씩 준비합니다. 현재 운영값이 있으면 A에 반영됩니다. 실험 키, 목표 이벤트, 가설을 입력하고 B 설정을 바꾼 뒤 **저장하고 시작 전 점검**으로 이동합니다.
4. **서비스 연동**에서 서버 코드와 React 적용 예시를 확인하세요. 서버 프로세스에만 `$HOME/prism-dev/client.env`의 `PRISM_API_URL`과 `PRISM_CLIENT_API_KEY`를 전달합니다. Node.js 20.6 이상에서는 `node --env-file="$HOME/prism-dev/client.env" server.js`로 읽을 수 있습니다. SDK 키와 설정 파일을 브라우저나 소스 저장소에 공개하지 마세요.
5. 표본 설계와 QA를 검토한 다음 실험을 시작하고 내 서비스에서 화면을 열고 목표 행동을 실행합니다. **이벤트별 집계**에서 해당 변형의 노출·전환 사용자를 확인합니다.
6. 다음 실험은 종료한 실험의 **복제**를 선택합니다. 새 키를 입력하고 바꾼 값과 원래 값을 확인하세요. 복제본은 기존 변형 값을 유지하므로 현재 운영값이 바뀌었다면 대조군에 적용할지 결정합니다. 일정, 레이어, 분석 계획, 가드레일 감시와 QA는 새로 점검합니다.

Ctrl+C로 종료해도 설정과 Docker의 MySQL 볼륨은 유지됩니다. 같은 Docker 호스트에서 같은 `--workspace` 경로로 다시 실행하면 같은 API·Admin 주소에 연결됩니다. 설정 폴더만 복사하면 실험 데이터가 따라오지 않습니다. 볼륨을 지우거나 Docker 정리 명령을 실행하기 전에 백업하세요. 초기화한 볼륨을 찾지 못하면 시작을 중지합니다. 로컬 개발 환경의 HTTP 주소와 쿠키는 루프백 전용이며 외부에 노출하지 마세요.

## 결제 예제로 바로 시작하기

Linux에서 Python 3.11 이상, JDK 21, Docker Compose v2를 준비하고 배포 ZIP을 푼 폴더에서 실행하세요. MySQL 8.4 이미지가 없으면 처음에 내려받습니다.

```bash
python3 quickstart.py
```

1. 명령이 임시 DB와 API, Admin을 로컬에 띄우고 `checkout.summary` 기능의 A/B 실험을 시작합니다. A는 기본 주문 화면, B는 간결한 주문 화면입니다.
2. 터미널에 나온 결제 화면 주소를 같은 컴퓨터의 브라우저에서 열고 **USD 32.50 모의 결제**를 누릅니다. 실제 결제는 발생하지 않습니다.
3. 실험 결과 주소에 `admin`과 출력된 경로의 임시 암호 파일 내용으로 로그인합니다. 노출과 구매가 같은 변형으로 기록됐는지 확인하세요. 결제 화면을 새로고침해 다시 눌러도 같은 주문은 한 번만 집계됩니다.
4. 터미널에서 Ctrl+C를 누르면 예제 서비스를 닫고 이번 실행에서 생성한 Compose 프로젝트의 DB와 임시 설정을 삭제합니다. 영구 설치 절차는 아래에 있습니다.

브라우저 없이 확인할 때는 `python3 quickstart.py --check`를 실행합니다. 모의 노출과 구매를 재전송해 중복 응답을 확인한 뒤 자동 종료합니다. 두 명령 모두 새 임시 개발 환경만 사용합니다. 생성한 주소와 자격 증명은 공유하지 마세요. 강제 종료나 Docker 장애로 정리가 중단되면 이번 실행에 표시된 프로젝트 이름을 확인하고 남은 컨테이너와 볼륨을 정리하세요.

### React 결제 예제

Node.js 20 이상과 npm을 준비한 뒤 ZIP을 푼 폴더에서 실행합니다. Node.js가 주문과 배정 정보를 보관하고 React가 실제 화면 표시를 감지합니다.

```bash
npm ci --prefix prism-js --ignore-scripts
python3 quickstart.py --react
```

`python3 quickstart.py --react --check`는 브라우저 없이 Node.js 서버의 노출·구매·재전송을 검사합니다. 설치와 연동 방법은 ZIP의 `prism-js/README.md`에 있습니다.

### 처음 사용하는 사람의 완료 시간 측정

관찰자는 버전과 역할별로 별도 기록 폴더를 사용합니다. 각 과제 시작 전 아래 명령 중 하나를 실행하고 화면 지시에 따릅니다. `h 2`는 두 번째 단계에서 도움을 준 경우, `n 3`은 세 번째 단계에서 중단한 경우입니다. 단계 번호는 과제별로 화면에 표시합니다. 완료를 직접 확인한 뒤 `y`를 입력하세요.

```bash
python3 first_use.py install "$HOME/prism-trials"
python3 first_use.py integrate "$HOME/prism-trials"
python3 first_use.py repeat "$HOME/prism-trials"
python3 first_use.py summary "$HOME/prism-trials"
```

설치 900초, 연동 600초, 반복 180초를 목표로 합니다. 도움 없이 완료한 경우만 중앙값과 목표 시간 내 성공 건수에 포함합니다. 첫 장애 단계별 건수와 중단·도움 후 완료 건수도 함께 확인하세요. 개인 이름이나 자유 입력 내용은 저장하지 않습니다.

## 패키지 만들기

소스 저장소에서 다음 명령을 실행합니다. 버전은 배포자가 정합니다. 생성된 ZIP은 `build/distributions/`에 있습니다.

```bash
./gradlew -PprismVersion=1.0.0-rc.9 build prismDistribution
```

ZIP을 풀면 API와 Admin 실행 JAR, 스키마와 DB 계정 권한을 설정하는 SQL 파일 2개, MySQL용 `compose.yaml`, SDK와 스타터가 들어 있는 `maven/` 저장소를 얻습니다. JAR과 SDK는 동일한 버전으로 빌드됩니다. `maven/`은 사내 Maven 호스팅에 같은 경로 구조로 제공하거나, 소비 빌드에서 읽을 수 있는 로컬 디렉터리에 설치할 수 있습니다. 외부 라이브러리는 Maven Central 또는 사내 미러에서 해결합니다.

JVM 서비스에서 LOCAL 모드의 미전송 이벤트와 노출 참조를 재시작 후에도 복구하려면 서비스에 `runtimeOnly("com.h2database:h2:2.4.240")`을 추가하고, 인스턴스별 전용 영구 디렉터리를 지정하세요. Spring Boot에서는 `prism.client.event-store-directory`, Java SDK에서는 `options.withEventStore(Path.of("/var/lib/checkout/prism"))`으로 설정합니다. 이 모드에서는 디스크에 동기 기록합니다. 파일에는 사용자 ID와 분석 속성이 포함될 수 있으며 최신 노출 참조는 자동 만료되지 않습니다. 디스크 용량과 접근 권한, 보존 기간, 큐 거절과 `diagnostics.eventStoreFailed`를 관리하세요. 기본 메모리 모드는 강제 종료 시 대기 이벤트를 잃을 수 있습니다.

JVM 이외의 서비스는 서버에서 HTTP로 기능 키를 평가하고 실제 노출과 전환을 전송할 수 있습니다. ZIP의 `docs/feature-http.md`에 Node.js·Python 예제가, `docs/feature-http.openapi.yaml`에 요청과 응답 명세가 있습니다.

## 설치별 설정 생성

Linux에서 Python 3.11 이상으로 ZIP의 도구를 실행하면 한 설치에 필요한 DB 연결 정보, 독립 Compose 프로젝트 이름, 설치 ID, 서버·클라이언트 키를 생성합니다. 저장소 밖의 새 경로를 지정하세요. 기존 디렉터리에는 쓰지 않습니다. 환경마다 한 번만 실행하고 생성한 파일을 비밀 저장소에 보관하세요.

```bash
python3 init-environment.py production "$HOME/prism-production" --mysql-port 3306 --admin operator --approver reviewer
chmod a+r schema.sql app-grants.sql
docker compose --env-file "$HOME/prism-production/compose.env" -f compose.yaml up -d --wait
```

- `compose.env`는 DB 초기화에만 씁니다. 기존 셸의 같은 이름 환경 변수가 파일 값보다 우선하므로 새 셸에서 실행하세요. 같은 호스트의 다른 환경에는 다른 포트를 지정하세요.
- `database.env`를 API와 Admin 양쪽에, `api.env`를 API에, `client.env`의 키는 연동할 서버에만 전달합니다. systemd의 EnvironmentFile 형식입니다. 셸에서 파일을 직접 실행하지 마세요.
- `--admin`을 지정하면 터미널에서 관리자 암호를 두 번 묻고 배포본 JAR로 BCrypt 해시를 생성해 `admin.env`에 기록합니다. 운영에서는 `--approver`도 지정하고 별도 승인자가 다른 암호를 직접 입력합니다. 개발과 스테이징에서는 `--admin`만 사용합니다. 생성된 설정은 HTTPS 쿠키를 사용하므로 TLS 프록시를 설정하세요.
- 비밀 관리 시스템에서 계정을 별도로 준비할 때는 두 옵션을 모두 생략하고 `admin.env`를 직접 준비하세요. 운영에서는 승인자 계정과 해시도 필요합니다.
- 첫 기동 시 DB에 프로젝트 키, 환경과 설치 ID가 기록됩니다. 이후 다른 프로젝트·환경·설치 ID를 가진 API 또는 Admin은 시작되지 않습니다. 복원할 때 원래 `database.env`와 함께 사용하세요. 생성 도구가 만든 설정으로 DB를 시작했다면 아래 수동 생성 단계를 건너뛰세요.

대화형 터미널에서 `java -jar lib/prism-admin.jar --hash-password`를 실행하면 암호를 화면에 표시하지 않고 BCrypt 해시를 생성합니다. 입력은 UTF-8 기준 1~72바이트입니다. 생성된 해시를 `PRISM_ADMIN_PASSWORD_HASH` 값으로 보관하세요. 이 명령은 서버를 시작하지 않습니다.

## DB 초기화와 서비스 시작

빈 DB로 시작합니다. 패키지의 Compose를 사용하면 `mysql-data` 볼륨에 데이터가 유지되고 MySQL 포트는 루프백에만 열립니다. 환경별로 다른 Compose 프로젝트 이름을 쓰세요. 이전 Compose로 실행하던 DB는 기존 볼륨을 확인하고 백업·복원을 검증한 뒤 전환하세요. 빈 이름 있는 볼륨에는 기존 데이터가 자동으로 복사되지 않습니다.

```bash
# 새 설치에 한 번 생성해서 비밀 저장소에 보관합니다.
export PRISM_DB_ROOT_PASSWORD="$(openssl rand -hex 32)"
export SPRING_DATASOURCE_PASSWORD="$(openssl rand -hex 32)"
chmod a+r schema.sql app-grants.sql
docker compose -p prism-prod -f compose.yaml up -d --wait
```

관리형 MySQL에서는 DB 소유자가 빈 데이터베이스에 `schema.sql`을 적용하고 API·Admin에는 해당 DB의 데이터 읽기·쓰기 권한이 있는 계정을 지정하세요. 기존 DB는 적용하려는 버전의 스키마와 대조해야 합니다. 초기화 SQL은 비어 있지 않은 테이블의 구조를 업그레이드하지 않습니다.

```bash
export PRISM_ENVIRONMENT=production
# API와 Admin에 같은 설치 ID를 설정하고 재시작 때 재사용합니다.
export PRISM_INSTALLATION_ID="$(openssl rand -hex 12)"
export SPRING_DATASOURCE_USERNAME=prism
export SPRING_DATASOURCE_URL='jdbc:mysql://127.0.0.1:3306/prism?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&preserveInstants=true&connectionCollation=utf8mb4_0900_bin'
```

서비스 관리자에서 다음 두 프로세스를 별도로 실행하고 실패 시 재시작을 설정합니다. 같은 호스트의 TLS 리버스 프록시를 사용하는 예입니다.

| 프로세스 | 로컬 바인딩 | 추가 설정 | 시작 명령 |
|---|---|---|---|
| API | `SERVER_ADDRESS=127.0.0.1`, `SERVER_PORT=8080` | `PRISM_API_KEYS`에 32자 이상의 무작위 키 | `java -jar lib/prism-api.jar` |
| Admin | `SERVER_ADDRESS=127.0.0.1`, `SERVER_PORT=8070` | `PRISM_ADMIN_USERNAME`, `PRISM_ADMIN_PASSWORD_HASH`, `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`. 운영에서는 `PRISM_ADMIN_APPROVER_USERNAME`, `PRISM_ADMIN_APPROVER_PASSWORD_HASH` 추가 | `java -jar lib/prism-admin.jar` |

두 프로세스에 DB 연결 설정을 전달하고 MySQL 관리자 비밀번호는 DB 초기화에만 제공하세요. SDK 키는 `openssl rand -hex 32`로 생성할 수 있습니다. Admin 해시는 `htpasswd -nBC 12 admin`을 실행해 비밀번호를 입력한 뒤 출력에서 `admin:` 뒤의 값을 그대로 보관하세요. Admin은 운영자 전용 경로로 노출하고 SDK 키는 서비스 백엔드의 비밀 저장소에 둡니다. 원격 MySQL은 TLS와 서버 신원 검증을 사용하세요. 모니터링과 가드레일 수신 주소를 사용할 때에는 배포 환경의 주소와 담당자를 지정합니다.

### Linux에서 자동 시작

systemd를 사용하는 호스트에서는 패키지 디렉터리에서 아래 명령으로 실행 파일을 설치합니다. 두 서비스는 동적 OS 계정으로 실행되고, 프로세스 오류 시 재시작됩니다. 호스트에서 `/usr/bin/java`가 JDK 21을 가리키는지 확인하세요.

```bash
sudo install -d -m 0755 /opt/prism/lib
sudo install -m 0644 lib/prism-api.jar lib/prism-admin.jar /opt/prism/lib/
sudo install -m 0644 systemd/prism@.service /etc/systemd/system/
sudo install -d -m 0700 /etc/prism
```

비밀 저장소에서 root 소유의 권한 `0600` 파일 세 개를 준비하세요. 각 줄은 `NAME=value` 형식이고, BCrypt 해시의 달러 기호는 그대로 입력합니다.

| 파일 | 내용 |
|---|---|
| `/etc/prism/database.env` | `PRISM_ENVIRONMENT`, `PRISM_INSTALLATION_ID`, `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` |
| `/etc/prism/api.env` | `PRISM_API_KEYS` |
| `/etc/prism/admin.env` | `PRISM_ADMIN_USERNAME`, `PRISM_ADMIN_PASSWORD_HASH`, `SERVER_SERVLET_SESSION_COOKIE_SECURE=true` |

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now prism@api.service prism@admin.service
curl -fsS http://127.0.0.1:8080/readyz
curl -fsS http://127.0.0.1:8070/readyz
```

## 고객 프로젝트에서 연결

아래는 패키지 디렉터리를 환경 변수로 전달하는 Gradle Kotlin DSL 예제입니다. 배포한 버전을 지정하세요.

```kotlin
repositories {
    maven {
        url = uri(providers.environmentVariable("PRISM_MAVEN_DIR").get())
        content { includeGroup("io.github.silbaram.prism") }
    }
    mavenCentral()
}

dependencies {
    implementation("io.github.silbaram.prism:prism-spring-boot-starter:1.0.0-rc.1")
}
```

`PRISM_MAVEN_DIR`에는 ZIP에서 푼 `maven/`의 절대 경로를 지정합니다. 소비 서비스의 `application.yml`에 아래 설정을 넣고 해당 환경의 API 주소와 키를 주입하세요.

```yaml
prism:
  client:
    url: ${PRISM_API_URL}
    api-key: ${PRISM_CLIENT_API_KEY}
```

Admin에서 실험과 변형을 만든 뒤 연동 화면의 실험별 예제로 실제 노출과 전환을 연결합니다. 기본 LOCAL 모드는 노출·전환을 메모리 큐에 등록하고 비동기로 전송합니다. 프로세스가 강제 종료되면 미전송 기록을 잃을 수 있습니다. 사용자와 실험 조합의 기본 한도는 클라이언트당 100,000개이며, 한도에 도달하면 새 조합의 노출을 거절합니다. 동기 DB 수락이 필요한 서버에서는 `prism.client.evaluation-mode=REMOTE`로 설정하고 API 응답 시간을 점검하세요.

## REMOTE 배정 과부하 보호

`POST /v1/assign`은 API 인스턴스마다 실험 조회 전 동시 요청 수를 제한합니다. 저장 작업이 모두 사용 중이면 잠시 대기하고, 빈 자리가 생겼을 때 이미 도착한 노출을 함께 저장합니다. 첫 요청을 묶음 크기가 찰 때까지 기다리게 하지 않습니다. `/v1/events`, 전환, 기능 키 평가와 QA는 이 배정 제한을 공유하지 않습니다.

| API 서버의 Spring 설정 | 기본값 | 적용 범위 |
| --- | ---: | --- |
| `prism.assignment.max-in-flight` | 36 | 조회부터 응답을 만들기 전까지 동시에 처리하는 배정 요청 수 |
| `prism.assignment.writers` | 4 | 동시에 저장할 수 있는 노출 묶음 수 |
| `prism.assignment.queue-capacity` | 32 | 저장 전 대기할 수 있는 요청 수와 최대 묶음 크기. 1~32 |
| `prism.assignment.queue-timeout` | `500ms` | 저장 담당자가 가져가기 전까지의 대기 한도. 1ms~1분 |
| `prism.assignment.write-timeout-seconds` | 3 | 노출과 최초 관측 저장 트랜잭션에 적용하는 초 단위 제한 |
| `spring.datasource.hikari.connection-timeout` | 2000 | API 전체의 DB 연결 획득 1회당 대기 한도(ms) |

예를 들어 API 프로세스에 `PRISM_ASSIGNMENT_WRITERS=2`, `PRISM_ASSIGNMENT_QUEUETIMEOUT=300ms`를 지정할 수 있습니다. 모든 인스턴스가 공유하는 DB의 연결 수, 전환과 SDK 이벤트에 필요한 여유를 고려하세요. 이 설정들은 단계별 한도입니다. 이미 시작한 저장은 대기열 만료로 취소하지 않습니다. JDBC 드라이버의 취소 처리와 실제 커밋까지 걸리는 시간이 있어 HTTP 전체 응답 시간은 달라질 수 있습니다.

### 거절된 요청 처리

- 동시 요청 한도, 대기열 포화·만료, DB 연결 획득 실패, 롤백된 쓰기 시간 초과와 잠금 충돌에는 HTTP 503, `Retry-After: 1`, `Cache-Control: no-store`와 본문 `code=ASSIGNMENT_BUSY`를 반환합니다. 이 응답에는 변형과 노출 ID가 없습니다. 배정 유지 기능을 쓰면 앞 단계에서 정한 변형이 보존될 수 있습니다.
- REMOTE SDK는 자동 재시도 없이 실패 결과를 돌려줍니다. 기본 화면을 제공했다면 나중에 같은 방문을 실험 노출로 다시 등록하지 마세요. 화면을 제공하기 전이며 요청 시간 여유가 있는 경우에만 안내한 시간 이후 재시도를 고려하세요.
- 네트워크 단절, 응답 시간 초과, 커밋 성공 여부가 불분명한 오류에서는 이미 기록됐을 가능성이 있습니다. 이때 `/v1/assign`을 무조건 재전송하면 노출이 중복될 수 있습니다.
- Micrometer의 `prism.assignment.inflight`, `prism.assignment.queued`, `prism.assignment.writers`는 각각 처리 중인 배정 수, 저장 대기 수, 저장 중인 묶음 수입니다. `prism.assignment.rejected`는 `reason` 태그로 `in_flight`, `queue_full`, `queue_timeout`, `interrupted`, `connection`, `write_contention`을 구분합니다. 기본 Actuator 노출 범위는 그대로 유지됩니다.

## 주문·환불 원장 대조

관리자는 **실험 상세 → 주문·환불 원장 대조**에서 고정된 거래 UUID와 실제 노출 UUID를 담은 CSV를 대조하고 누락 건의 반영을 요청할 수 있습니다. ZIP의 `docs/order-ledger.md`에 입력 예시와 재처리 절차가 있습니다. API와 Admin을 같은 버전으로 설치하고 초기 스키마의 `ledger_batches`, `ledger_entries` 두 테이블을 포함하세요.

API의 `PRISM_LEDGER_ENABLED`는 기본 `true`, 조회 간격 `PRISM_LEDGER_INTERVAL_MS`는 기본 `5000`입니다. 처리를 끈 상태에서도 반영 요청은 DB에 남으며 대기 기한은 요청 시점부터 계산합니다. 요청한 거래가 대기하는 동안 운영값 채택을 보류하고 품질 진단 지연 기준을 넘기면 자동 확대도 보류합니다. 여러 설치에서 경보를 한곳으로 보낸다면 각 설치에 고유한 `PRISM_INSTALLATION_ID`를 지정하고 수신 측에서 `Idempotency-Key` 전체로 중복을 제거하세요. 설치별 백업에는 원장의 거래 UUID와 금액, 관리자 작업 기록도 포함되므로 접근과 보존 기간을 관리하세요.

## 결과 해설과 AI 연결

관리자는 실험 상세에서 **해설 보기**를 눌러 수집 상태와 표본, 변형별 근거를 확인합니다. 주문·환불 처리 중에는 원장 대조를 확인하고 처리 완료 후 **해설 갱신**을 누르세요. 수집 API 모니터링이 설정되지 않은 경우 데이터베이스에 기록된 정보만 진단합니다.

기본 해설은 외부 API 없이 동작합니다. AI 제공자를 설정하면 해설 요청 시 그룹별 수치와 지표·진단 코드가 외부로 전송될 수 있습니다. 실험명, 사용자 ID, 변형명과 거래 원문은 제외합니다. 외부 전송을 막으려면 Admin의 `PRISM_RESULTS_AI_PROVIDER=disabled`를 설정하세요. AI는 확인 순서만 제안하며 판단 상태와 수치는 Prism이 계산합니다.

결과 해설의 외부 전송 최소 인원은 Admin의 `PRISM_RESULTS_AI_MIN_GROUP_USERS`로 설정합니다. 기본값은 변형당 10명이고 2명 미만은 허용하지 않습니다. 참여 변형 하나라도 기준 미달이거나 표본 부족 진단이 있으면 기본 해설만 제공합니다. 기준을 충족해도 순매출 기반 지표의 금액, 차이, 신뢰구간은 전송하지 않습니다. 다른 AI 기능의 전송 범위에는 영향을 주지 않습니다.

## 종료 실험의 분석 자료 보관

배포 ZIP의 `archive_history.py`는 실험 하나의 분석 자료를 SQLite 파일로 내보냅니다. Python 3.11 이상과 Docker 또는 MySQL 클라이언트가 필요합니다. Admin의 실험 상세 주소에서 숫자 ID를 확인하세요. 아래 예시는 90일 이상 지난 실험 123을 보관합니다. 기간은 조직의 개인정보 보관 정책에 맞추세요.

```bash
python3 archive_history.py --container "$PRISM_MYSQL_CONTAINER" \
  --experiment-id 123 --days 90 --output "$HOME/prism-123.sqlite"
```

- `PRISM_MYSQL_CONTAINER`에는 설치에 사용한 MySQL 컨테이너의 이름이나 ID를 지정합니다. 외부 MySQL에서는 `--container` 대신 `--mysql-config /secure/reader.cnf`를 사용합니다. 소유자만 읽을 수 있는 MySQL 클라이언트 설정에 읽기 전용 계정과 TLS 서버 검증을 설정하세요.
- UTC 현재 시각에서 지정한 일수를 뺀 시각이 경계입니다. 실험이 종료됐고 마지막 수정과 종료 예정 시각, 노출·전환·환불·페이지 조회·관측 확정 시각이 모두 경계보다 앞서야 합니다. 경계와 같은 기록이나 미확정 관측이 하나라도 있으면 파일을 만들지 않습니다.
- 한 번의 읽기 전용 스냅샷에서 변형, 분석 계획, 노출, 전환, 환불, 페이지 조회, 관측을 읽습니다. 변형별 사용자·이벤트 수와 통화별 금액 합계를 원본과 대조하고 실험 ID와 키, 변형 정의, 연결된 노출의 사용자·변형, 환불의 원 구매와 합계, SQLite 무결성을 검사합니다. 완성된 파일은 권한 0600으로 생성하고 기존 파일은 덮어쓰지 않습니다.
- 결과의 SHA-256을 별도로 보관하세요. 파일에 사용자 ID와 경로가 포함되므로 암호화된 저장소로 옮기고 접근·파기 기한을 관리하세요. 기준은 발생 시각입니다. 내보낸 뒤 도착한 지연 이벤트는 다음 내보내기에서 확인해야 합니다.
- 원본은 삭제하지 않습니다. 이 파일은 분석용이며 설치 설정·승인 이력·중복 방지 원장을 포함하는 전체 DB 복구에는 아래 백업을 사용합니다.

## 상태 확인과 복구

- `GET /livez`는 프로세스의 생존 상태를 반환합니다. `GET /readyz`는 요청 수락 상태와 DB 연결을 확인합니다. 로드밸런서는 준비 상태가 200인 인스턴스에 요청을 전달하고, 프로세스 재시작 판단에는 생존 상태를 사용하세요. 두 경로는 인증 없이 요약 상태만 반환합니다.
- MySQL은 정기 백업하고 새 DB에 복원해 검증하세요. InnoDB 논리 백업은 전용 백업 계정으로 `mysqldump --single-transaction --no-tablespaces --set-gtid-purged=OFF prism > prism.sql`을 실행합니다. 복구 연습에서는 별도 빈 DB에 덤프를 넣고 같은 버전의 API·Admin으로 준비 상태, 실험 목록, 노출·전환 건수를 확인합니다. 백업 파일과 SDK 키는 접근을 분리해 보관하세요.
- 배포 전 DB 백업과 이전 패키지를 보관하세요. 이전 JAR로 되돌릴 때에는 해당 DB 스키마가 이전 버전과 호환되는지 확인합니다. 복원이 필요하면 별도 DB에서 검증하고 전환 시점 이후 기록의 처리 방법을 결정하세요.

## 프로젝트와 팀 권한

프로젝트와 환경의 조합마다 설치 디렉터리, DB, API와 Admin 주소를 분리합니다. 한 프로세스가 한 프로젝트를 담당합니다. 다른 프로젝트를 열려면 그 프로젝트의 Admin 주소에서 로그인하세요. 서버 설정 캐시, 사용자 연결, 집계와 백그라운드 작업도 각 설치에서 독립적으로 동작합니다.

```bash
python3 init-environment.py production "$HOME/prism-shop" --project shop --mysql-port 3306 --admin shop-admin --approver shop-review
python3 init-environment.py production "$HOME/prism-news" --project news --mysql-port 3307 --admin news-admin --approver news-review
```

프로젝트 키는 소문자로 시작하며 영문 소문자, 숫자, 하이픈으로 최대 32자입니다. `default`는 프로젝트를 지정하지 않은 단일 설치용입니다. 개발·스테이징에서도 같은 프로젝트 키를 사용하되 설치별 설정을 새로 생성하세요. 각 디렉터리의 `compose.env`로 별도 DB를 시작하고 `database.env`를 해당 API와 Admin에 전달합니다. 같은 호스트라면 API와 Admin 포트도 각각 다르게 지정하세요. 운영에서는 프로젝트별로 별도 HTTPS 호스트를 사용하고 쿠키 도메인을 공유하지 마세요.

### 서버 자격 증명

`api.env`는 API 서버 전용입니다. 아래 파일 중 연동 서버에 필요한 권한만 전달하세요. 모든 키는 비밀이며 브라우저에 포함하면 안 됩니다.

| 파일 | API 설정 | 허용 범위 |
| --- | --- | --- |
| `client.env` | `PRISM_API_KEYS` | SDK 전체 기능과 QA. 내부 모니터링 제외 |
| `config.env` | `PRISM_API_CONFIG_KEYS` | GET `/v1/config`, `/v1/config/stream` |
| `events.env` | `PRISM_API_EVENT_KEYS` | POST `/v1/events`, `/v1/features/exposures`, `/v1/features/conversions` |
| `monitor.env` | `PRISM_MONITORING_KEYS` | 내부 수집 진단. Admin에 이 파일과 `PRISM_MONITORING_API_URL`을 함께 설정 |

이름을 지정한 설치에서는 네 키의 무작위 비밀값이 모두 다릅니다. 제한된 연동만 필요하면 `api.env`에서 사용하지 않는 권한을 제거할 수 있습니다. SDK·설정 조회·이벤트 수집 중 하나 이상을 유지하세요. 인증 실패는 401, 조회·수집 전용 키의 권한 밖 SDK 요청은 403입니다.

수동 설치에서는 API와 Admin에 `PRISM_PROJECT`, `PRISM_ENVIRONMENT`, `PRISM_INSTALLATION_ID`를 동일하게 지정하세요. 이름을 지정한 프로젝트의 `admin.env`에는 `PRISM_ADMIN_BINDING=<프로젝트>.<환경>.<설치 ID>`가 필요합니다. 설치별로 다른 `SERVER_SERVLET_SESSION_COOKIE_NAME`을 쓰세요. 생성 도구가 자동으로 두 설정을 기록합니다. 키 교체 시 `prism.<프로젝트>.<환경>.<설치 ID>.<용도>.` 뒤에 `openssl rand -hex 32`로 만든 새 비밀값을 붙입니다. 용도는 `sdk`, `config`, `events`, `monitor`입니다. 같은 용도의 기존 키와 새 키를 쉼표로 연결하고 API를 재시작합니다. 연동 서버가 새 키를 사용하면 이전 키를 제거하고 다시 시작하세요. Kafka 사용 시 토픽 세 개와 소비자 그룹에 `prism.<프로젝트>.<환경>.<설치 ID>.`가 자동으로 붙습니다. 브로커 접근 권한도 이 범위로 제한하세요.

### 팀원 관리와 운영 승인 분리

1. 설치 관리자가 **프로젝트와 팀**에서 팀 이름과 권한을 선택하고 팀원을 등록합니다. 조회자는 실험 결과를 읽을 수 있습니다. 실험 관리자는 설정 변경, QA와 운영 승인 요청을 수행합니다.
2. 운영 승인 책임자는 같은 화면에서 승인팀과 승인 계정만 관리합니다. 승인팀은 요청을 검토하고 승인·반려할 수 있습니다. 일반 팀원은 팀과 계정 관리 권한을 받지 않습니다.
3. 한 계정은 한 팀에 소속됩니다. 권한 변경, 팀 이동, 계정 중지와 비밀번호 재설정은 기존 세션을 다음 요청에서 종료합니다. 실험 관리자 권한을 잃은 계정의 대기 중인 운영 승인 요청은 자동 취소됩니다. 중지 계정은 이름을 유지하며 재활성화할 수 있습니다. 변경자와 시각은 최근 권한 변경 목록에 남습니다.

팀원 비밀번호는 12자 이상, UTF-8 기준 72바이트 이하이며 BCrypt 해시로 저장합니다. 팀원과 설치 계정의 이름은 중복될 수 없습니다. 설치 계정의 비밀번호 교체는 배포 설정에서 수행하세요. 계정과 DB, 승인 내역이 포함된 백업은 해당 프로젝트의 권한으로 보호하세요. 환경 간 이관은 동일 프로젝트 키의 설정 초안만 받습니다. 복사하는 JSON은 관리자가 편집할 수 있으므로 프로젝트 키 검사는 이관 실수를 막는 용도입니다.

## 환경 분리와 운영 승인

개발·스테이징·운영마다 API와 Admin을 별도 설치합니다. 각 설치에 서로 다른 DB, DB 계정과 API 키를 지정하고 해당 환경의 SDK만 연결하세요. 새 설치는 위 도구로 환경별 키와 볼륨을 분리할 수 있습니다. 관리형 DB는 직접 분리하세요. 수동 설치에서 설치 ID를 생략하면 기본값 `default`를 사용해 같은 환경 내 설치를 구별할 수 없습니다.

| 환경 변수 | 설정 |
| --- | --- |
| `PRISM_ENVIRONMENT` (API·Admin 공통) | `development`(기본값), `staging`, `production` 중 하나 |
| `PRISM_ADMIN_APPROVER_USERNAME` | 운영 필수. 작성자·조회자와 다른 검토 계정 |
| `PRISM_ADMIN_APPROVER_PASSWORD_HASH` | 운영 필수. 별도 비밀번호의 BCrypt 해시 |
| `PRISM_ADMIN_LINKS_STAGING`, `PRISM_ADMIN_LINKS_PRODUCTION`, `PRISM_ADMIN_LINKS_DEVELOPMENT` | 선택. 각 Admin의 HTTPS 주소. 예를 들어 `https://stage.example.org/admin/environments` |

운영 Admin에 승인 계정이 없으면 기동에 실패합니다. 작성자는 실험 상세에서 시작·재개, 예약, 진행 중 참여 비율 확대, 종료 후 운영값 채택을 요청합니다. 검토자는 **운영 승인**에서 실험 설정과 근거를 확인하고 승인하거나 사유를 남겨 반려합니다. 시작·예약 요청에는 대조군과 운영값의 차이, 감시 규칙 수와 웹훅 설정 여부가 표시됩니다. 분석 계획에서 주 지표의 증가·감소 목표를 지정합니다. 계획이 없으면 전환율 증가가 기본입니다. 대조군보다 목표 방향과 반대로 움직인 변형을 선택할 때에는 채택 사유가 필요하며, 승인자는 변형별 수치와 사유를 함께 확인합니다. 승인 전 운영값, 감시 규칙, 설정 버전이나 채택 근거가 달라졌다면 작성자가 취소 후 다시 요청합니다. 일시 중지, 종료, 직전 운영값 복구는 작성자가 즉시 실행할 수 있습니다. 같은 운영 DB를 쓰는 모든 Admin에 동일한 정책을 적용하고 DB 직접 접근을 제한하세요.

진행 중인 실험에서 **가드레일 감시 → 자동화 승인 요청**을 선택하면 검토자가 전체 단계의 참여 비율, 관찰 시간, 이벤트별 표본·악화 폭과 담당자를 확인합니다. 승인 후에는 각 단계마다 추가 승인 없이 조건을 다시 확인해 한 단계씩 확대합니다. 자동화 해제와 긴급 일시중지는 즉시 실행할 수 있습니다. 운영 재개에는 별도 승인이 필요하고, 다시 자동화하려면 새 계획을 요청하세요. 스케줄러가 동작하는 Admin과 정상적인 노출·전환 수집을 확인한 뒤 사용하세요.

**실험 상세 → 데이터 품질 진단**에서 최근 노출, 참조 미수신, 지연, 귀속 충돌과 배정 비율을 확인합니다. 가드레일 감시를 켜면 기본 60초마다 점검합니다. 감시 중인 실험에서 품질 경보 또는 SRM 표본 부족이 있으면 자동 확대를 보류합니다. 경보 해소 후 관찰 시간을 다시 채워야 합니다. 품질 경보는 담당자별로 기존 웹훅에 전달하며 일반 JSON의 `type`은 `quality.blocked`입니다.

Admin의 `PRISM_QUALITY_WINDOW_MINUTES`는 최근 관측 기간(기본 15분), `PRISM_QUALITY_DELAY_SECONDS`는 지연 기준(기본 300초)입니다. 저유입 실험은 최근 노출이 없을 수 있어 평소 유입 간격을 기준으로 설정하세요. 공통 수집 대기열의 지연은 모든 감시 실험에 영향을 줍니다. `PRISM_MONITORING_API_URL`과 `PRISM_MONITORING_API_KEY`를 모두 생략하면 DB만 검사합니다. 연결을 설정한 뒤 API 상태를 확인할 수 없으면 확대를 보류합니다.

환경 간 이동은 실험 상세의 **다른 환경으로 이관**에서 설정 JSON을 복사하고 대상 Admin에서 새 키로 가져옵니다. 대상에 동일한 기능 키와 설정 항목을 먼저 등록하세요. 설명·대상 규칙·설정값에 민감한 정보가 없는지 검토하세요. 대상에는 초안만 생성됩니다. 일정·레이어·표본 계획·경보 기준·QA 배정·결과는 복사되지 않습니다.
