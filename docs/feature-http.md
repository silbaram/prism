# 서버에서 기능 키로 A/B 테스트하기

Node.js, Python, Go, PHP 등 HTTP와 JSON을 지원하는 서버에서 같은 기능 키를 사용할 수 있습니다. Admin에서 기능 키와 변형별 값을 등록하고, 서비스에서는 그 키와 서비스가 처리할 기본값을 한 번 연결합니다. 예시는 `checkout.summary`에 `layout`이라는 문자열 항목을 등록한 경우입니다. [OpenAPI 명세](feature-http.openapi.yaml)

| 호출 시점 | POST 경로 | 서비스가 할 일 |
| --- | --- | --- |
| 화면 준비 | `/v1/features/evaluate` | `userId`, `featureKey`, `defaults`와 필요한 타기팅 `attributes`를 보내고 응답의 `values`로 화면을 구성합니다. |
| 실제 표시 | `/v1/features/exposures` | 평가에서 받은 `decision`이 있으면 그 객체와 실제 발생 시각 `timestamp`를 보냅니다. |
| 구매 등 업무 완료 | `/v1/features/conversions` | 주문에 보관한 원래 `decision`, 전환별 UUID `eventId`, `eventName`, 실제 발생 시각 `timestamp`를 보냅니다. |

세 요청 모두 서비스 백엔드에서 `X-Prism-Api-Key` 헤더를 사용합니다. 브라우저·앱에는 화면에 필요한 값만 전달하세요. 실제 표시를 클라이언트에서 감지한다면 백엔드는 자체 세션이나 주문에서 보관한 결정을 조회해 Prism에 전송합니다.

평가 응답의 `source`는 실험 변형(`EXPERIMENT`), Admin에서 채택한 운영값(`LIVE`), 요청의 기본값(`DEFAULT`) 중 하나입니다. 활성 실험의 타기팅·트래픽 조건을 충족하고 설정 항목과 자료형이 기본값과 일치해야 실험에 배정됩니다. 운영값도 기본값과 자료형·항목이 맞을 때 적용됩니다. 운영값과 기본값에는 `decision: null`이 반환됩니다. 네트워크 오류 등으로 평가 응답을 받지 못하면 서비스 기본값을 표시할 수 있습니다.

응답의 `reason`으로 적용 경로를 확인합니다. `ASSIGNED`는 실험 배정, `NO_ACTIVE_EXPERIMENT`는 해당 기능 키로 평가할 활성 실험 없음, `NOT_ELIGIBLE`은 참여 조건 미충족, `SETTINGS_MISMATCH`는 설정 항목이나 자료형 불일치입니다. 설정 불일치가 있으면 응답의 `source`로 실제 적용한 값을 확인하세요.

Node.js 서버는 [JavaScript·TypeScript SDK](../prism-js/README.md)로 세 요청을 보낼 수 있습니다. React 연동은 `@silbaram/prism/react`의 `usePrismExposure`로 표시 시점을 감지하고 서비스 서버에 알립니다.

## AI 개발 도구로 화면 구현하기

### 요청서를 직접 전달하기

1. Admin의 **실험 상세 → 프론트엔드 AI 요청서**에서 대상 화면을 입력합니다. React, Next.js, Vue, Nuxt, Angular, Svelte, HTML / JavaScript 중 하나를 고르면 해당 기술에 맞는 구현과 검증 지침이 붙습니다. 모르면 **프로젝트에서 확인**을 선택합니다.
2. **실험 가설 가져오기**를 누르면 비어 있는 변경 의도에 실험 설명을 불러옵니다. 외부에 공유할 범위로 편집하세요. 기능 키가 있으면 기본값과 변형별 설정이 자동으로 들어갑니다. 기능 키가 없으면 모든 변형의 화면 설명을 입력합니다. 진행률 옆의 버튼을 누르면 첫 번째 미입력 또는 확인이 필요한 문구로 이동합니다.
3. 예를 들어 주문 요약의 `layout`이 `standard`이면 상품 금액과 배송비를 펼쳐 두고, `compact`이면 총액만 먼저 보여 주도록 적습니다. 두 화면 모두 같은 모의 결제 버튼을 사용합니다.
4. **전달할 프롬프트 보기**를 열고 실험 키, 목표 이벤트, 설정값과 입력 내용에 개인정보나 기밀이 없는지 확인합니다. **구현 요청 복사**를 누르거나 Markdown 파일을 저장합니다. 대상 저장소를 연 Codex 등 개발 도구의 대화 입력창에 직접 전달하세요. Prism은 요청서를 브라우저에서 조합하며 개발 도구의 OAuth 토큰을 받거나 에이전트를 실행하지 않습니다.
5. 기존 서비스가 전달하는 값으로 화면을 선택하는지, 값이 없거나 잘못됐을 때 기존 화면을 유지하는지 확인합니다. 전달 경로가 없다면 로컬 테스트나 컴포넌트 미리보기까지만 진행합니다. 운영 실험에는 사용자 배정과 노출·전환 수집 연동이 필요합니다.

### 변형 비교와 프롬프트 품질 점검

**변형별 변경 사항**에서 기준과 대상을 골라 기능 설정값, 트래픽 비중, 작성 중인 화면 설명을 비교합니다. 분석 계획에 고정한 대조군이 기본 기준입니다. 계획이 없으면 비중이 양수인 첫 변형을 사용합니다. 비교 대상도 가능하면 비중이 양수인 다른 변형으로 선택합니다. 비중이 0%인 변형은 목록에서 직접 선택할 수 있습니다. **변경된 항목만**을 해제하면 공통값도 볼 수 있습니다. 기준 선택은 조회에만 적용됩니다.

- **검토 권장**은 ‘적당히’, ‘예쁘게’ 같은 표현이나 중복된 설정과 설명을 찾아 해당 입력란으로 안내합니다. 의도적인 A/A 실험은 그대로 내보낼 수 있습니다.
- **충돌 확인 필요**는 기능 키의 모든 설정값이 같은 변형에 서로 다른 설명을 입력한 경우입니다. 실제 화면이 달라야 한다면 설정을 변경하세요. 같은 화면을 의미하는 문구라면 확인란을 선택해 내보낼 수 있습니다. 입력을 바꾸면 다시 확인합니다.
- 기본 검사와 변형 비교는 현재 탭에서 실행하며 AI를 호출하지 않습니다. 문장의 의미를 추가로 확인하려면 [AI 심층 검토](#선택-사항인-ai-심층-검토)를 사용할 수 있습니다.

### 서비스 적용 현황

관리자는 **실험 상세 → 서비스 적용 현황**에서 진행률을 확인합니다. **요청서 준비**는 현재 탭의 참고 정보이며 복사와 다운로드는 구현 확인으로 집계하지 않습니다.

1. 실제 서비스에서 각 변형과 기본 화면을 검증한 후 **직접 확인** 두 항목을 저장합니다. 확인 결과와 마지막 저장자·시각은 같은 환경의 관리자에게 공유됩니다. 실험 키, 설명, 목표, 기능 키, 변형 정의 또는 타기팅 규칙이 바뀌면 확인 결과를 초기화합니다.
2. 시작 전에는 비중이 양수인 각 변형의 현재 QA 배정에서 최근 30일 내 노출과 연결된 목표 전환을 확인합니다. 실험 키, 기능 키, 목표 이벤트 또는 변형 정의를 바꾸면 기존 QA 기록은 진행률에서 제외됩니다. 배정은 유지되며 다시 노출과 전환을 기록해야 합니다. 만료된 배정은 현재 진단에서 제외됩니다.
3. 시작 후에는 각 변형의 실제 노출과 그 노출에 연결된 목표 전환을 각각 한 항목으로 집계합니다. 이 실험의 전체 기간에서 고유 사용자가 한 명 이상이면 확인으로 표시합니다. QA 기록과 다른 실험의 동명 이벤트는 포함하지 않습니다. **다시 조회**로 갱신합니다.

이 진행률은 연동 증거를 요약합니다. 실험 시작 승인과 통계적 판정은 기존 절차를 따릅니다.

### 초안 복구와 실험 변경

- 입력한 내용과 변형별 교체 기록은 관리자 계정, 환경, 실험에 따라 현재 탭의 세션 저장소에 임시 저장됩니다. 같은 탭에서 새로고침하거나 SDK 예제의 이벤트를 바꿔도 이어서 작성할 수 있습니다. **초안 지우기**를 누르면 교체 기록도 삭제됩니다. 브라우저가 저장을 차단하면 페이지를 떠나기 전에 입력 내용을 별도로 보관하세요.
- **구현 요청 복사**와 **저장 (.md)** 버튼을 누르면 Prism Admin에 실험 버전을 확인합니다. 이때 화면 문구나 요청서 본문은 전송하지 않습니다. 연결이 끊기거나 로그인이 만료되면 확인 후 다시 시도하세요.
- 실험이 변경되면 복사와 저장을 중단합니다. **입력 내용만 복사**로 내용을 보관하고 **최신 설정 불러오기**를 누르세요. 이전 설정과 현재 설정을 비교한 뒤 **같은 이름의 변형만 가져오기**를 선택하면 대상 화면, 변경 의도, 프레임워크와 이름이 일치하는 변형의 문구만 복구합니다. 문구마다 **확인 완료**를 누르거나 문구를 비우고 다시 작성하세요.

### 선택 사항인 변형별 UI 제안

Admin 서버에 AI 제공자와 API 키가 설정되어 있으면 **변형별 UI 제안받기**를 사용할 수 있습니다. 요청서 작성, 가설 가져오기, 복사와 저장은 모델을 호출하지 않습니다.

- 제안 버튼을 누르면 대상 화면과 변경 의도, 번호별 화면 설정값이 서버에 설정된 제공자에게 전달되며 사용료가 발생할 수 있습니다. 실험 키, 변형명, 개별 화면 설명, 사용자 ID는 자동으로 포함하지 않습니다. 직접 입력한 내용과 설정값은 전송 전에 확인하세요.
- 기능 키가 있으면 같은 설정값은 같은 제안을 받습니다. 기능 키가 없으면 변경 의도가 필요하며 제안 작성 시 분석 계획의 대조군을 기존 화면으로 봅니다. 대조군이 없으면 비중이 양수인 첫 변형을 사용합니다. 기능 키가 없는 실험의 대조군에는 Prism이 기존 화면과 동작을 유지하는 문구를 제안합니다. 실제 대조군이나 배정은 바뀌지 않습니다.
- 제안을 검토하고 각 변형에서 **제안 반영** 또는 **기존 문구 교체**를 누릅니다. 각 변형에서 **이전 문구**로 교체 전 내용을 확인하고 **제안 되돌리기**로 최근 다섯 번까지 되돌릴 수 있습니다.
- 대상 화면이나 변경 의도를 바꾸면 반영하지 않은 제안은 사라집니다. 이미 반영한 문구는 유지되며 **확인 완료**를 누르기 전까지 요청서를 복사하거나 저장할 수 없습니다. 같은 조건으로 다시 요청했다가 실패하면 이전 제안이 유지됩니다.
- 단일 요청의 크기를 제한하기 위해 변형 2–12개, 저장된 변형 설정 JSON 합계 16,384자 이하에서 제공합니다. 제공자 연결 실패나 불완전한 응답이 있어도 직접 작성하고 복사할 수 있습니다.

### 선택 사항인 AI 심층 검토

**구현 요청서 → AI 심층 검토**에서는 작성한 설명이 충분히 구체적인지, 변형 간 차이가 분명한지, 변경 의도나 기능 설정과 모순되지 않는지 검토합니다. UI 제안과 동일한 서버 설정과 변형 수·크기 제한을 적용합니다.

1. 대상 화면을 입력합니다. 기능 키가 없는 실험은 변형별 화면 설명을 하나 이상 작성합니다. 가설과 비교하려면 **변경 의도**에 가설을 직접 적거나 가져오세요.
2. **전송할 데이터 확인**에서 개인정보와 기밀을 확인합니다. **AI 검토 요청**을 누를 때마다 대상 화면, 변경 의도, 번호로 구분한 변형별 화면 설명과 설정값이 표시된 제공자에게 전송되며 비용이 발생할 수 있습니다. 실험 키, 변형명, 사용자 ID, 수정 이력, 저장된 가설은 자동으로 추가하지 않습니다.
3. 의견은 최대 5건입니다. **입력란으로 이동**을 눌러 필요한 내용을 직접 수정하세요. 대상 화면, 변경 의도, 변형별 설명을 변경하면 이전 의견은 사라집니다. 프레임워크를 바꾸거나 **확인 완료**만 누르면 기존 의견을 유지합니다. 검토 중 실험 설정이 바뀌면 최신 설정을 불러온 후 계속하세요.

Prism은 의견을 초안이나 내보낼 프롬프트에 저장하지 않습니다. 검토 결과와 관계없이 기본 점검 조건을 충족하면 복사·저장할 수 있습니다. AI는 실제 서비스 화면이나 코드를 확인할 수 없습니다. 서비스 적용 현황과 QA 결과는 별도로 확인하세요.

## 브라우저에서 결제 예제 실행

개발 또는 스테이징에서만 사용하세요. 실제 실험 데이터에 테스트 이벤트가 기록됩니다. Admin에서 기능 키 `checkout.summary`에 문자열 `layout`을 기본값 `standard`, 선택지 `standard,compact,wide`로 등록하고 목표 이벤트 `purchase`와 참여 비율 100%로 실험을 시작합니다. 연동 서버의 환경 변수에 `PRISM_API_URL`과 `PRISM_CLIENT_API_KEY`를 설정한 뒤 ZIP을 푼 위치에서 실행하세요.

```bash
python3 examples/checkout.py
```

출력된 로컬 주소를 열어 배정된 레이아웃을 확인하고 **USD 32.50 모의 결제**를 누릅니다. 실제 결제는 없으며 Admin에서 노출과 구매를 확인할 수 있습니다. 브라우저에는 레이아웃과 처리 상태만 보냅니다. 같은 페이지를 새로고침하고 다시 누르면 서버가 보관한 원래 ID와 시각으로 재전송합니다. 직접 저장 모드에서 `DUPLICATE`를 확인하세요.

이 예제는 Python 3.11 이상에서 한 프로세스당 한 명과 한 주문을 메모리에 보관합니다. 새 사용자로 시험하려면 Ctrl+C로 종료한 뒤 다시 실행하세요. 실제 서비스에서는 주문별로 결정과 이벤트 본문을 영속 저장하고, 본인 주문인지 확인하며 결제 완료 후 전환을 전송하세요.

## Node.js 18 이상

```js
async function prism(path, body) {
  const response = await fetch(process.env.PRISM_API_URL + "/v1/features/" + path, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Prism-Api-Key": process.env.PRISM_CLIENT_API_KEY,
    },
    body: JSON.stringify(body),
    signal: AbortSignal.timeout(2000),
  });
  if (!response.ok) throw new Error("Prism HTTP " + response.status);
  return response.json();
}

function evaluateCheckout(userId, country) {
  return prism("evaluate", {
    userId, featureKey: "checkout.summary", defaults: { layout: "standard" },
    attributes: { country },
  });
}

// 화면을 실제로 표시한 시점에 만든 본문을 보관하고 전송합니다.
function checkoutExposure(decision, shownAt) {
  return { decision, timestamp: shownAt };
}

// 주문 완료 시 생성한 UUID와 발생 시각을 보관합니다.
function purchaseConversion(decision, eventId, paidAt) {
  return { decision, eventId, eventName: "purchase", timestamp: paidAt };
}
```

`await evaluateCheckout(userId, "KR")`의 `values.layout`을 사용합니다. `decision`이 있으면 서버에 보관하고 각 업무 시점에 `await prism("exposures", exposureBody)`와 `await prism("conversions", conversionBody)`를 호출합니다. 전환 UUID는 Node의 `crypto.randomUUID()`, UTC 시각은 `new Date().toISOString()`로 생성할 수 있습니다.

## Python 3

```python
import json
import os
from urllib.request import Request, urlopen

def prism(path, body):
    request = Request(
        os.environ["PRISM_API_URL"] + "/v1/features/" + path,
        data=json.dumps(body).encode("utf-8"),
        headers={"Content-Type": "application/json",
                 "X-Prism-Api-Key": os.environ["PRISM_CLIENT_API_KEY"]},
        method="POST",
    )
    with urlopen(request, timeout=2) as response:
        return json.load(response)

def evaluate_checkout(user_id, country):
    return prism("evaluate", {
        "userId": user_id, "featureKey": "checkout.summary",
        "defaults": {"layout": "standard"}, "attributes": {"country": country},
    })

def checkout_exposure(decision, shown_at):
    return {"decision": decision, "timestamp": shown_at}

def purchase_conversion(decision, event_id, paid_at):
    return {"decision": decision, "eventId": event_id,
            "eventName": "purchase", "timestamp": paid_at}
```

`evaluate_checkout(user_id, "KR")["values"]["layout"]`으로 표시할 레이아웃을 얻습니다. 같은 응답에 들어 있는 `decision`을 보관하고 업무 시점마다 `prism("exposures", exposure_body)`, `prism("conversions", conversion_body)`를 호출합니다. UUID는 `str(uuid.uuid4())`, 발생 시각은 UTC를 나타내는 ISO 8601 문자열을 사용합니다.

## 중복과 재시도

같은 사용자도 새로 평가하면 새 노출 ID를 받습니다. 화면 한 번을 표시하고 전송만 재시도할 때는 처음 받은 decision과 노출 시각을 그대로 사용하세요. 전환은 같은 업무 이벤트를 여러 번 전달해도 한 건이 되도록 UUID, 원래 decision, 이름, 시각을 함께 보관합니다. 실험이 종료되거나 후속 실험이 시작된 뒤의 결제도 원래 노출로 전송합니다.

HTTP 200 응답에서는 `status`를 확인합니다.

| status | 처리 |
| --- | --- |
| `ACCEPTED`, `DUPLICATE` | 저장됐거나 동일한 이벤트가 이미 저장됐습니다. 전송을 완료합니다. |
| `QUEUED` | Kafka가 수신했습니다. 집계에는 비동기로 반영됩니다. |
| `RETRY` | 선행 노출이 도착했는지 확인한 뒤 같은 본문을 지수 백오프로 다시 전송합니다. 타임아웃·일시적인 서버 오류에도 같은 본문을 사용합니다. |
| `REJECTED` | `message`를 확인합니다. 이미 사용한 UUID로 시각이나 내용을 바꾸어 보내면 거절됩니다. |

## 구매와 환불

구매 한 건에 일반 전환 대신 금액을 포함한 전환 한 건을 전송합니다. 주문마다 고유한 UUID를 저장하고, 재시도에는 원래 본문과 UTC 시각을 사용합니다. USD 32.50은 3250, KRW 32000원은 32000으로 전송합니다. 통화는 ISO 4217 대문자 코드, 금액은 최소 화폐 단위의 양의 정수입니다.

```js
const order = {
  decision, eventName: "purchase", eventId: orderUuid, timestamp: paidAt,
  revenue: {amountMinor: 3250, currency: "USD"}
};
await prism("conversions", order);
const refund = {
  decision, eventName: "purchase", eventId: refundUuid, timestamp: refundedAt,
  revenue: {amountMinor: 500, currency: "USD", purchaseEventId: orderUuid}
};
await prism("conversions", refund);
```

환불마다 새 UUID를 저장하고 원래 구매의 노출과 이벤트 이름을 사용합니다. 전액 취소는 남은 금액을 환불합니다. 구매보다 먼저 도착한 환불은 원 구매가 저장된 뒤 같은 ID로 재시도합니다. 환불은 원래 전환 횟수나 리텐션을 추가하지 않습니다. 일반 전환만 보내던 주문은 금액 집계에 포함되지 않습니다.

JVM LOCAL SDK에서는 실제 노출의 할당 참조와 업무 이벤트 시각을 전달합니다. 반환값은 로컬 등록 성공 여부입니다.

```kotlin
import io.github.silbaram.prism.common.rest.dto.event.Revenue

client.trackRevenue(assignment, "purchase", orderUuid, Revenue(3250, "USD"), paidAt)
client.trackRevenue(assignment, "purchase", refundUuid, Revenue(500, "USD", orderUuid.toString()), refundedAt)
```

사용자·변형별 첫 노출부터 168시간 미만의 금액 전환을 통화별로 합산합니다. 조회 시각까지 발생한 환불은 늦게 도착해도 원 주문에서 뺍니다. 168시간 안에 구매가 발생한 통화만 비교합니다. 객단가는 순매출을 잔액이 있는 주문 수로, 사용자당 순매출은 미구매자까지 포함한 노출 사용자 수로 나눕니다. 비교 기준은 분석 계획의 대조군 또는 참여 비중이 양수인 첫 변형입니다. 종료와 7일 관측 완료, 배정 검사 통과 후 사용자당 순매출 차이에 Welch 신뢰구간을 계산하며 통화·변형 비교 수를 보정합니다. 이 화면은 탐색용입니다. 운영 판단에 쓰려면 최초 시작 전에 고급 분석에서 7일 사용자당 순매출과 단일 통화, 또는 D1·D7·D30 리텐션을 주 지표로 고정하세요. 주 지표 순매출은 목표 주문만 포함하며 수집 마감 이후 발생한 환불은 제외합니다.

리텐션의 재방문 기준은 선택한 전환 이벤트입니다. 기본값은 목표 이벤트이며 실제 재방문을 보려면 같은 원 노출에 연결한 방문 이벤트를 전송하고 선택합니다. D7은 최초 노출 후 168시간 이상 192시간 미만입니다. 각 구간이 끝난 사용자 중 해당 구간에 한 번 이상 행동한 사람의 비율입니다.
