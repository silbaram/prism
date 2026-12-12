# Prism SDK

JDK 21 이상에서 사용하는 Java/Kotlin SDK입니다. 기본 `LOCAL` 모드는 활성 실험 설정을 받아 `prism-core`로 할당과 데이터 규칙 타기팅을 평가합니다. 첫 설정 수신 이후 `assign()`은 HTTP 요청 없이 동작하며, 노출·전환 이벤트는 메모리 큐에 넣어 배치 전송합니다.

기본 SDK는 Spring 실행 라이브러리·Spring Boot BOM을 전이 의존하지 않습니다. Spring 스타터에는 이 모듈이 포함됩니다. Gradle 모듈 메타데이터와 Maven POM 모두 해석된 버전을 제공합니다. [규칙 형식·평가기 확장](../docs/framework-independent-sdk.md)를 확인하세요.

## 시작하기

Spring Boot 4 사용자는 Admin의 실험 상세 → **SDK 적용 가이드**에서 스타터 설정과 실험·이벤트 이름이 반영된 Java/Kotlin 코드를 복사할 수 있습니다. 로컬 개발에서는 Prism 저장소에서 `./gradlew publishSdkToMavenLocal`을 실행하고 소비 프로젝트의 저장소에 `mavenLocal()`을 추가하세요. 이벤트 카탈로그 등록은 선택 사항이며, 이벤트 이름의 대소문자와 앞뒤 공백은 SDK·관리자 설정에서 일치해야 합니다.

Admin 실험 상세의 **행동 분석 → 사용자 여정 보기**에서 같은 사용자 ID의 노출·중간 행동·실패·재시도·목표 이벤트를 확인할 수 있습니다. 구매만 추적하면 구매 전 경로는 알 수 없으므로 필요한 각 행동을 기존 이벤트 API로 기록하세요. 실제 반복 행동은 각각 추적하고, 동일 전송의 재시도는 원래 이벤트 ID를 유지합니다. 여정 조회를 위해 SDK를 새 형식으로 변경할 필요는 없습니다.

```kotlin
implementation("io.github.silbaram.prism:prism-sdk:0.0.1-SNAPSHOT")
```

```kotlin
import io.github.silbaram.prism.sdk.*

val client = PrismClient("http://localhost:8080", apiKey = requireNotNull(System.getenv("PRISM_CLIENT_API_KEY")))
val experiments = PrismExperimentClient(client)

// 실험 경험을 제공하는 시점: 로컬 할당 + 노출 이벤트 큐 등록
val outcome = experiments.assign("user-123", "checkout", mapOf("age" to 25, "country" to "KR"))
val variant = if (outcome.assigned) outcome.variant else "control"

// 구매 성공 시: true는 로컬 큐에 등록됐다는 뜻입니다.
val queued = experiments.trackIfAssigned("user-123", "checkout", "purchase")

// 애플리케이션 종료 시 호출. 애플리케이션 실행 중에는 같은 client를 공유합니다.
client.close()
```

타기팅 규칙은 설정 서버에서 내려받아 실행하므로 신뢰하는 Prism 서버 URL을 사용하세요. 사용자 속성은 로컬 평가에만 사용되며 설정 요청이나 이벤트 payload에 포함하지 않습니다.

## 평가와 실제 노출을 나누기

화면을 준비할 때 평가하고, 실제로 보여줄 때 노출을 기록할 수 있습니다.

```kotlin
val assignment = client.evaluate("user-123", "checkout", mapOf("age" to 25, "country" to "KR"))
// assignment.variant에 맞는 경험을 실제 제공한 시점에만 호출
val exposed = client.recordExposure(assignment)
if (exposed) {
    val queued = client.trackConversion("user-123", "checkout", "purchase")
}
```

`evaluate()`는 노출을 만들지 않습니다. `assign()`은 실제 경험을 제공하는 시점에 평가와 노출 등록을 함께 수행하는 편의 API입니다. 준비·미리 불러오기에는 `evaluate()`를 사용하고, 실제로 보여줄 때 `recordExposure()`를 호출하세요.

LOCAL은 client 인스턴스 수명 동안 사용자×실험의 동일 변형 노출을 한 번만 등록합니다. 반복 호출은 성공하며 원래 노출 ID·설정 버전을 재사용합니다. ACK·조회 캐시 TTL·퇴출·전체 설정 버전 갱신은 이 기록을 지우지 않습니다. 평가 자체는 최신 설정을 사용하며, 예외적으로 변형이 바뀌면 새 노출을 기록해 잘못된 귀속을 방지합니다. 별도 client나 재시작 사이에는 공유하지 않으므로 client를 애플리케이션에서 공유하세요.

메모리 모드에서 중복 제거 목록은 기본 100,000 사용자×실험이며 `exposureDedupCapacity`로 조정합니다. 자동 퇴출 없이 한도에 도달하면 `assign()`은 `SdkResponseCode.EXPOSURE_DEDUP_CAPACITY_REACHED` (`9998`)와 `Exposure deduplication capacity reached` 메시지, null 변형을 반환합니다. 일반 client 오류 (`9999`)와 구분해 모니터링하세요. `recordExposure()`는 기존대로 `false`를 반환합니다. 이미 기록한 조합과 전환은 계속 처리합니다. 전송 실패는 원래 이벤트로 재시도하고, 영구 거부되거나 큐에 등록하지 못한 노출은 다음 호출에서 다시 등록할 수 있습니다.

`PrismClient`에서 중복 제거 사용량과 용량 거절 횟수를 조회할 수 있습니다. Java에서는 각각 `getExposureDedupCount()` 등의 getter를 사용합니다.

| 속성 | 의미 |
| --- | --- |
| `exposureDedupCount` | 현재 보관 중인 사용자×실험 조합 수. ACK 후에도 유지 |
| `populationExposureDedupCount` | 현재 보관 중인 모집단 노출 사용자 수 |
| `exposureDedupRejectedCount` | 실험 노출 등록이 용량 때문에 거절된 누적 호출 수 |
| `populationExposureDedupRejectedCount` | 모집단 노출 등록이 용량 때문에 거절된 누적 호출 수 |

실험 노출과 모집단 노출은 **별도 목록**이며 각각 같은 `exposureDedupCapacity` 한도를 적용합니다. `recordPopulationExposure()`는 모집단 목록이 가득 차면 `false`를 반환합니다. 거절 카운터는 재시도를 포함한 호출 수로, 고유 사용자 수가 아닙니다. 용량 초과 외의 실패는 집계하지 않습니다. REMOTE 모드에서는 모든 값이 0입니다. `close()` 후 사용량은 0이 되고 거절 카운터는 마지막 값을 유지합니다. `pendingEventCount`는 전송 큐 크기이며 중복 제거 사용량과 다릅니다.

용량 경고는 목록별 첫 거절 때 출력하고, 이후 거절 호출이 발생할 때 최대 1분에 한 번 출력합니다. 경고에는 현재 사용량·한도·이전 경고 이후 거절 수·총 거절 수가 포함됩니다. 다음 호출이 없으면 추가 경고도 없으므로 로그 외에 위 카운터를 수집하세요. 카운터 증가와 사용량/한도 비율을 모니터링하고 한도 도달 전에 경보를 설정하세요.

한도는 client 인스턴스 수명 동안 해당 인스턴스가 실제 노출하는 **누적 고유 사용자×실험 조합**과 여유분을 기준으로 정하세요. 동일 조합의 재방문은 사용량을 늘리지 않지만 새 사용자나 새 실험은 늘립니다. 예를 들어 매일 신규 사용자 5만 명에게 실험 2개를 노출하면 하루에 최대 10만 조합이 추가됩니다. 모집단 목록은 별도로 누적 고유 사용자 수를 고려하세요. 여러 인스턴스 사이에서 기록을 공유하지 않으므로 실제 트래픽 분배와 재방문도 고려해야 합니다. ACK·설정 갱신으로 사용량이 감소하지 않으며, 한도를 높이기 전 사용자 ID 길이와 분석 메타데이터를 포함한 실제 힙 사용량을 측정하세요. 중복 제거 항목은 원본 `ClientEvent`를 보관하고, 전송 큐·미확인 노출도 메모리를 사용합니다. 메모리 축소나 TTL/LRU 퇴출은 이 변경에 포함하지 않습니다.

특정 노출에 전환을 연결하려면 `experiments.track(outcome, "purchase")`를 사용하세요. `assign()` 결과의 `exposureEventId`와 `configVersion`을 유지하므로, 이후 같은 사용자가 다른 변형에 배정되어도 원래 노출에 귀속됩니다. `PrismClient`를 직접 사용하면 `trackConversion(assignment, eventName)`에 `assign()` 결과를 전달합니다. 순수 `evaluate()` 결과에는 노출 ID가 없어 이 방식으로 추적할 수 없습니다. `trackIfAssigned(userId, key, eventName)`은 최근 노출을 조회하는 별도 계약입니다.

## 설정과 실패 처리

```kotlin
val client = PrismClient(
    "http://localhost:8080",
    options = PrismClientOptions(
        apiKey = requireNotNull(System.getenv("PRISM_CLIENT_API_KEY")),
        configSyncInterval = java.time.Duration.ofSeconds(60),
        initializationTimeout = java.time.Duration.ofSeconds(5),
        eventFlushInterval = java.time.Duration.ofSeconds(5),
        eventBatchSize = 100,
        eventQueueCapacity = 10_000,
        exposureCacheMaximumSize = 10_000,
        exposureDedupCapacity = 100_000,
        flushTimeout = java.time.Duration.ofSeconds(5),
        shutdownTimeout = java.time.Duration.ofSeconds(5)
    )
)
```

첫 설정 수신 전 평가는 `initializationTimeout`까지 기다린 뒤 실패 결과를 반환합니다. `Duration.ZERO`면 기다리지 않습니다. 동기화 실패·잘못된 설정은 마지막 정상 설정을 보존하며, 정상적인 빈 설정은 기존 활성 실험을 모두 제거합니다. 설정 변경은 서버 캐시 TTL(기본 5초)과 SDK 폴링 주기 내에 반영되므로 즉시 중단 스위치로 사용할 수 없습니다. 기본값은 마지막 정상 설정을 만료 없이 유지합니다. `maxConfigAge`와 `staleConfigPolicy = StaleConfigPolicy.BLOCK_NEW_ASSIGNMENTS`를 설정하면 기한 초과 시 새 배정·노출을 차단할 수 있습니다.

고정 기능 키를 연동한 서비스는 `evaluateFeature(userId, featureKey, defaults)`로 설정을 읽습니다. 활성 실험에 배정되면 변형 설정을, 그 밖에는 Admin에서 마지막으로 채택한 운영값을 받습니다. 운영값이 없거나 호출자가 넘긴 항목·자료형과 호환되지 않으면 `defaults`를 받습니다. 엄격한 만료 정책으로 설정이 차단된 경우에도 `defaults`를 사용합니다. 채택과 복구는 설정 갱신 뒤 적용됩니다. `recordFeatureExposure`는 운영값이나 서비스 기본값만 제공한 경우 `null`을 반환합니다.

`client.diagnostics` (Java: `getDiagnostics()`)로 설정 상태·동기화 결과·전송 큐·서버 ACK별 카운터를 조회합니다. 유지 기한이 없으면 `UNBOUNDED`, 기한을 넘기면 `STALE`로 표시합니다. 차단 정책의 만료 응답은 `9996`이며, 이미 정상 노출된 사용자의 지연 전환은 기존 귀속 규칙을 따릅니다. [진단 필드·설정 예제·장애와 복구 계약](../docs/sdk-diagnostics.md)을 확인하세요.

메모리 큐가 가득 차면 새 이벤트를 거절합니다. `assign()`도 노출을 큐에 넣지 못하면 실패를 반환하므로 기본 경험으로 처리할 수 있습니다. 재시도는 주기적인 배치 전송에서 동일한 ID와 payload로 이루어집니다. 일부 이벤트의 영구 거부는 로그를 남기고 해당 이벤트를 제거하며, 거부된 노출을 참조하는 대기 전환도 제거합니다.

`flush()`는 진입 시 큐의 이벤트를 제한 시간 내에 전송합니다. 응답 유실·HTTP 오류·불완전한 ACK에는 큐를 보존하고 `false`를 반환합니다. `true`는 해당 flush가 거부 없이 완료되고 큐가 비었다는 뜻이며, 이전의 비동기 전송에서 거부된 이벤트까지 성공했다는 의미는 아닙니다. `pendingEventCount`로 현재 미확인 이벤트 수를 확인할 수 있습니다.

개별 이벤트의 `RETRY`는 해당 ID만 보존하며 뒤의 정상 배치는 계속 전송합니다. 각 flush는 시작 시점의 이벤트를 한 번씩 시도합니다. 최근 거부된 노출 ID는 큐 용량 한도 내에서 기억하여 명시적 참조로 다시 추적하는 것도 거부합니다.

`flush()`와 주기 전송은 `flushTimeout`(기본 5초)을 전체 시간 예산으로 사용합니다. 큐 잠금 대기와 모든 배치 전송이 이 예산에 포함되며, 실패한 이벤트는 같은 ID로 재시도합니다. 개별 요청에는 HTTP 타임아웃도 적용됩니다. `shutdownTimeout`을 줄여도 평상시 flush 예산은 줄어들지 않습니다.

`close()`와 JVM 종료 훅은 `shutdownTimeout` 안에 남은 이벤트 전송을 시도합니다. 동시 종료 호출은 먼저 시작한 종료를 제한 시간 내에서 기다리며, HTTP 클라이언트는 마지막 전송 시도가 끝난 뒤 정리합니다. 비정상 종료나 네트워크 단절이 계속되면 메모리 이벤트가 유실될 수 있습니다. LOCAL·REMOTE HTTP 타임아웃은 응답 본문 수신까지 포함합니다.

## LOCAL 디스크 저장

재시작 후에도 전송을 계속하려면 서비스에 `runtimeOnly("com.h2database:h2:2.4.240")`을 추가하고, 인스턴스마다 전용 영구 디렉터리를 설정하세요. Spring Boot 스타터에서는 `prism.client.event-store-directory=/var/lib/checkout/prism`으로 지정합니다. Java에서는 `options.withEventStore(Path.of("/var/lib/checkout/prism"))`이 반환한 옵션을 사용합니다.

```kotlin
val options = PrismClientOptions(
    apiKey = requireNotNull(System.getenv("PRISM_CLIENT_API_KEY")),
    eventStoreDirectory = java.nio.file.Path.of("/var/lib/checkout/prism")
)
val client = PrismClient("https://prism.example.org", java.time.Duration.ofSeconds(5), options)
```

- Spring Boot 자동 설정에서 `prism.client.require-durable-events=true`를 지정하면 LOCAL 저장 경로를 빠뜨릴 때 기동을 중단합니다. REMOTE는 동기 요청이므로 이 경로가 필요 없습니다. 디렉터리가 실제 영구 볼륨인지 배포할 때 확인하세요.
- `client.diagnostics.persistentEvents`로 디스크 사용 여부를, `restoredEventCount`로 시작 시 복원한 미전송 건수를 확인합니다. 남은 건수보다 작은 큐로 다시 열면 파일을 유지하고 시작을 중단합니다. 기존 용량으로 배출 후 줄이세요.
- Kafka 접수 후 DB 반영 전에도 마지막 미확인 노출 ID를 디스크에 보관합니다. 재시작 후 사용자로 전환을 조회할 때 서버의 더 오래된 노출에 잘못 연결하지 않습니다. 같은 시각에는 이벤트 ID 순서를 따르고, 서버에서 해당 노출이나 더 최신 노출을 확인하면 이 표시를 지웁니다.
- LOCAL 전용 선택 기능입니다. 명시한 경우 이벤트와 노출 참조를 H2 MVStore 파일에 동기 저장한 뒤 등록 결과를 반환합니다. 디스크 지연은 서비스 호출 시간에 포함됩니다. 전송이 끝나지 않은 이벤트는 같은 경로와 API 주소로 다시 시작하면 원래 ID, 발생 시각, 노출 참조를 유지해 재시도합니다. 영구 거부된 노출과 그에 의존한 대기 이벤트는 제거합니다.
- `exposureDedupCapacity`는 이 모드에서 메모리에 유지할 참조 수입니다. 밀려난 참조는 파일에서 조회합니다. 전송 대기는 여전히 `eventQueueCapacity`로 제한됩니다. 큐가 가득 찬 경우 등록 실패를 확인하세요. 디스크 장애가 감지되면 신규 저장을 거절하고 `client.diagnostics.eventStoreFailed`가 참이 됩니다. 저장소를 점검하고 같은 디렉터리로 재시작하세요.
- 단일 클라이언트가 독점하는 경로를 사용하세요. 저장된 파일에는 사용자 ID, 분석 속성, 이벤트 등이 포함될 수 있습니다. 볼륨 암호화, 접근 권한과 남은 공간을 관리하세요. 전송이 끝나도 사용자별 최신 노출 참조는 자동 만료되지 않습니다. 보존 기간에 따라 대기 이벤트 전송과 귀속 기간이 끝난 후 클라이언트를 중지하고 디렉터리를 교체할 수 있습니다. 디렉터리 교체 시 이전 중복 제거 기록은 이어지지 않습니다.

## 전환 귀속과 프로세스 경계

로컬 모드의 전환은 기록하거나 읽기 전용 조회로 확인한 최근 노출의 `exposureEventId`를 참조합니다. 전환 시점에 실험을 새로 할당하지 않습니다. 서버는 노출의 사용자·실험·변형·설정 버전이 일치하는지 확인하고, 노출이 아직 도착하지 않았다면 재시도를 요청합니다. 설정 변경 전의 버퍼 이벤트도 재평가하지 않고 원래 변형으로 기록합니다.

다른 요청·스레드에서 같은 client를 공유하면 추적할 수 있습니다. 다른 프로세스·재시작·캐시 만료·퇴출로 참조가 없으면 `GET /v1/assignments?order=OCCURRED_AT`에서 이미 커밋된 노출의 이벤트 ID와 설정 버전을 조회합니다. 배치 도착 순서 대신 발생 시각을 비교하며, 같은 마이크로초의 노출은 이벤트 ID 역순으로 선택합니다. SDK 호스트의 시계 동기화가 필요합니다. 원래 노출이 다른 프로세스의 큐에만 있거나 조회된 노출에 이벤트 ID가 없으면 전환은 false를 반환합니다. 조회가 필요한 전환 호출에는 HTTP 대기가 발생할 수 있습니다.

노출 ID가 포함된 할당 결과를 다른 인스턴스에 명시적으로 전달하면, 원래 노출이 아직 전송되지 않았어도 전환을 큐에 넣을 수 있습니다. 수집 서버는 노출 도착 전에는 `RETRY`를 반환하고, 도착 후 같은 전환 ID를 한 번만 저장합니다.

성공한 노출 참조는 최대 10,000개 캐시하며, 기본 TTL은 30초입니다. `PrismExperimentClient`의 `assignmentCacheTtl`은 내부 노출 참조 조회에도 적용됩니다. `PrismClient`를 직접 사용하면 `getAssignment`와 `trackConversion`의 `exposureCacheTtl` 인자로 조정할 수 있습니다. TTL이 0이면 서버에서 매번 조회합니다. SDK 전송 큐에 있는 노출은 조회 없이 전환에 연결합니다. Kafka 접수(`QUEUED`) 후에는 TTL이 지나면 서버를 다시 조회합니다. 조회 결과가 없거나 로컬 노출보다 이전이면 해당 로컬 참조를 사용합니다. 서버에서 같은 노출이나 더 최근 노출을 확인하면 서버 결과를 사용합니다. 비교에는 UTC 발생 시각(마이크로초)과 이벤트 ID를 사용합니다. `assignmentCacheMaximumSize`는 래퍼 캐시 크기이며, 평가 결과를 캐시해 설정 변경을 무시하는 기능은 아닙니다. 동시 조회는 진행 중인 요청을 공유하고, HTTP 조회 중에도 로컬 할당은 진행할 수 있습니다.

## 세션 페이지뷰

실험 경험을 실제로 표시하고 얻은 LOCAL 노출 참조를 사용해 페이지 이동을 기록합니다. 아래 예제에서 분석용 UUID와 진입 정보는 서비스를 방문한 시점에 확보한 값입니다.

```kotlin
val page = PageViewContext(
    sessionId = analyticsSessionId,
    path = "/products/{productId}",
    entryPath = "/products",
    referrerHost = "search.example",
    utmSource = "search",
    utmMedium = "cpc",
    utmCampaign = "spring"
)
prism.trackPageView(exposure, page)
```

- `PageViewContext`는 `io.github.silbaram.prism.common.rest.dto.event`에 있습니다. 기존 포트가 `AssignmentOutcome`을 반환하면 `PrismExperimentClient.trackPageView(outcome, page)`를 사용합니다.
- 비동기로 전달할 때는 `trackPageView(exposure, page, occurredAt)`의 세 번째 인자에 실제 페이지 표시 시각(`java.time.Instant`)을 전달하세요. 생략하면 SDK 호출 시각을 사용합니다. 저장 정밀도는 마이크로초입니다.
- 같은 방문에서는 별도로 발급한 분석용 UUID를 사용하고, 30분 이상 활동이 없다가 다시 방문하면 새 UUID를 발급합니다. 최초 방문 전에 확보한 진입 경로와 UTM 정보는 해당 방문의 페이지뷰에 유지합니다.
- `path`와 `entryPath`는 `/products/{productId}` 같은 애플리케이션 경로를 사용합니다. 쿼리 문자열·프래그먼트·로그인 세션 키 대신 경로 템플릿과 참조 호스트를 전달하세요.
- `true`는 SDK 큐에 들어갔음을 뜻합니다. API와 Admin을 함께 업데이트한 뒤 **세션 경로 분석**에서 수집을 확인합니다. 브라우저에서 페이지 이동을 감지해야 하는 서비스는 서버 연동으로 전달합니다.

## 원격 모드

```kotlin
val client = PrismClient(
    "http://localhost:8080",
    options = PrismClientOptions(
        apiKey = requireNotNull(System.getenv("PRISM_CLIENT_API_KEY")),
        evaluationMode = EvaluationMode.REMOTE
    )
)
```

배정 조회 API를 직접 호출할 때는 `userId`, `experimentKey`, `order`가 모두 필수입니다. SDK는 모드에 맞는 순서를 자동으로 지정합니다.

`REMOTE`는 `POST /v1/assign`, `GET /v1/assignments?order=RECORDED`, `POST /v1/conversions`를 사용합니다. 할당은 노출 저장 후 반환하고, 전환 `true`는 서버가 수락했다는 뜻입니다. `track(outcome, eventName)`과 `trackConversion(assignment, eventName)`은 할당 응답의 `remoteImpressionId`를 `POST /v1/conversions/exposure`로 보내 같은 사용자에게 새 노출이 생겨도 원래 노출에 귀속합니다. REMOTE 할당·조회 응답에 양의 정수 노출 ID가 없거나 사용자·실험이 요청과 다르거나 변형이 등록한 전략 범위를 벗어나면 SDK는 할당 실패를 반환합니다. `trackIfAssigned`와 사용자 ID·실험 키로 호출하는 전환은 가장 최근에 저장된 노출을 사용합니다. 원격 전환은 자동 재시도하지 않습니다. 사용자 속성을 전달한 원격 할당은 지원하지 않아 실패를 반환합니다. `evaluate()`와 `recordExposure()`는 로컬 전용입니다.

전략 선택용 `assignSupported(userId, experimentKey, supportedVariants)`는 양수 비중의 모든 변형이 구현되었는지 노출 등록 전에 검사합니다. 지원되는 실험군만 재배정하지 않으며, 누락되면 전체 배정을 거부합니다. 이 메서드로 등록한 전략 제약은 같은 client의 전환에도 적용되어 과거 노출을 잘못 전환으로 집계하지 않습니다. 0% 변형의 기존 sticky 배정도 실제 전략이 없으면 거부합니다. 전략 목록은 client 수명 동안 고정이며 여러 목록을 등록하면 교집합을 사용합니다. LOCAL은 확인한 정의를 보관해 중지/종료 후에도 정상적인 지연 전환을 허용합니다. REMOTE는 배정·전환 요청 본문의 `supportedVariants`에 등록한 전략 이름을 담습니다.

등록한 제약은 일반 `assign()`·`evaluate()`·`recordExposure()`에도 적용됩니다. 전략 이름은 공백뿐일 수 없고 255자 이하, 목록은 1–1000개여야 합니다. 빈 목록이나 잘못된 이름을 등록하면 해당 client의 해당 실험 배정·노출·전환을 차단하며, 이후 목록을 다시 넣어도 제한을 완화하지 않습니다. 목록을 수정한 뒤 client를 재시작하세요.

## 지표 해석

Admin CVR은 **목표 이벤트 발생 고유 사용자 / 노출 고유 사용자 × 100**입니다. `page_viewed`, `payment_failed` 등의 보조 이벤트도 저장할 수 있으나 목표와 다른 이름을 사용하세요. 보조 이벤트는 별도 이벤트 화면에서 확인합니다. 노출 0명일 때는 CVR이 표시되지 않습니다.

## 빌드와 검증

[DB 초기화](../README.md#db-초기화)에 따라 스키마와 API를 먼저 배포한 뒤 SDK/스타터 소비자를 다시 빌드하세요. 동기식 원격 할당을 쓰는 애플리케이션은 `REMOTE`를 명시하세요.

```bash
./gradlew :prism-sdk:test
./gradlew :prism-sdk:verifySdkPublication
```

`verifySdkPublication`은 기본 SDK와 Spring Boot 스타터를 독립 Java 프로젝트에서 Gradle 모듈 메타데이터와 Maven POM으로 각각 검증합니다. 기본 SDK의 Spring 독립성, 스타터의 빈 생성, 데이터 규칙 평가와 측정 흐름을 확인합니다.

SDK는 생성 시 API 키를 검증합니다. 키는 쉼표와 공백을 제외한 ASCII 출력 문자 32–512자로 설정하세요. `PrismClientOptions.apiKey` 또는 Java의 `new PrismClient(url, apiKey)`를 사용하세요. 참여 비율과 UTC 기간은 동기화된 설정으로 로컬에서 검사하며, 알고 있는 종료 시각 이후에는 설정 서버 장애 중에도 할당하지 않습니다. 운영 기능 사용 전 모든 SDK를 갱신해야 합니다. [인증 정책](../README.md#인증)을 참고하세요.

## 레이어, 홀드아웃, 배정 유지와 실시간 설정

서버에서 지정한 레이어와 전역 홀드아웃을 로컬 평가에 적용합니다. `PrismClientOptions(apiKey = apiKey, configStreaming = true)`로 SSE 설정 전파를 켜면 기존 폴링과 함께 동작합니다. `stickyAssignmentStore = FileStickyAssignmentStore(Path.of("/var/lib/my-app/prism-prod"))`로 동일 호스트의 재시작 간 최초 배정을 유지할 수 있습니다. 기본 저장소는 client 수명의 메모리 저장소입니다. Windows 기본 파일시스템에서도 파일 동기화와 원자적 이동을 수행합니다. 디렉터리 동기화는 지원되지 않아 생략하므로 전원 장애 직전의 디렉터리 변경까지 내구성을 보장하지는 않습니다. 파일 쓰기·이동 실패는 계속 호출자에게 전달됩니다.

`recordPopulationExposure(userId)`를 공통 서비스 진입 시 모든 사용자에게 실행하고, 전환 시 `trackPopulationConversion(userId, eventName)`을 호출하면 홀드아웃/실험 참여 가능 집단의 누적 결과를 별도 계측합니다. LOCAL 모드 전용이며 같은 client에서 선행 모집단 노출이 필요합니다. `isInHoldout(userId)`는 정책을 모르면 null을 반환합니다.

Kafka 모드에서 `flush()` 성공은 Kafka 수신 확인(`QUEUED`)까지이며 집계 완료는 비동기입니다. [이벤트 수집과 설정 전파](../README.md#이벤트-수집과-설정-전파)를 참고하세요.

## Phase 5 고급 분석 계측

LOCAL의 `assign(userId, experimentKey, attributes, analysis)` 또는 `recordExposure(evaluation, analysis)`에 `ExposureAnalysisContext`를 전달하면 최초 노출의 사전 세그먼트와 CUPED 지표를 기록합니다. 기존 호출은 그대로 사용할 수 있습니다. 타기팅 속성은 자동 전송되지 않습니다. 먼저 [DB 초기화](../README.md#db-초기화)와 API/Admin 배포를 완료하고, 실험 시작 전에 분석 계획을 고정하세요. [계측 예시와 분석 계약](../README.md#고급-분석)을 참고하세요.
