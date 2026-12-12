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

사용자·변형별 첫 노출부터 168시간 미만의 금액 전환을 통화별로 합산합니다. 늦게 들어온 환불도 원 주문에서 뺍니다. 객단가는 순매출을 잔액이 있는 주문 수로, 사용자당 순매출은 미구매자까지 포함한 노출 사용자 수로 나눕니다. 비교 기준은 분석 계획의 대조군 또는 참여 비중이 양수인 첫 변형입니다. 종료와 7일 관측 완료, 배정 검사 통과 후 사용자당 순매출 차이에 Welch 신뢰구간을 계산하며 통화·변형 비교 수를 보정합니다. 이 화면은 탐색용입니다. 운영 판단에 쓰려면 최초 시작 전에 고급 분석에서 7일 사용자당 순매출과 단일 통화, 또는 D1·D7·D30 리텐션을 주 지표로 고정하세요. 주 지표 순매출은 목표 주문만 포함하며 수집 마감 이후 발생한 환불은 제외합니다.

리텐션의 재방문 기준은 선택한 전환 이벤트입니다. 기본값은 목표 이벤트이며 실제 재방문을 보려면 같은 원 노출에 연결한 방문 이벤트를 전송하고 선택합니다. D7은 최초 노출 후 168시간 이상 192시간 미만입니다. 각 구간이 끝난 사용자 중 해당 구간에 한 번 이상 행동한 사람의 비율입니다.
