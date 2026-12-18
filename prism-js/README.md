# Prism JavaScript·TypeScript SDK

Node.js 20 이상에서 사용하는 ESM 패키지입니다. 서버 진입점은 Node.js 내장 API만 사용합니다. [브라우저 SDK](#브라우저-sdk로-노출과-경로-자동-수집)는 `@silbaram/prism/browser`, React 18·19용 훅은 `@silbaram/prism/react`에서 별도로 가져옵니다.

## 예제 먼저 실행하기

Prism 배포 ZIP을 푼 폴더에서 JDK 21, Python 3.11 이상, Docker Compose v2, Node.js와 npm을 준비하세요.

```bash
npm ci --prefix prism-js --ignore-scripts
python3 quickstart.py --react
```

출력된 주소에서 주문 화면을 열고 모의 결제를 누릅니다. 같은 주소를 새로고침해 다시 결제하면 처음에 보낸 이벤트와 같은 ID와 시각을 사용합니다. 이 예제는 한 프로세스에서 임시 주문 한 건만 처리하고 종료하면 데이터가 삭제됩니다.

## 화면 편집 예제

개발·스테이징에서 Admin의 **기능 설정 → 화면 편집 예시 채우기**로 `checkout.visual`을 그대로 등록합니다. 이 키로 실험을 만들고 B안의 제목, 버튼 색상, 배너 표시 등을 바꾼 뒤 목표 이벤트를 `purchase`로 설정하고 실험을 시작합니다. Node.js 서버에 `PRISM_API_URL`과 `PRISM_CLIENT_API_KEY`를 설정하고 의존성을 설치한 폴더에서 실행하세요.

```bash
npm run example:visual --prefix prism-js
```

[서버](example/server.js)가 주문마다 키를 한 번 평가합니다. [React 화면](example/checkout.jsx)은 최초 렌더링에 설정을 적용하고 주문 영역이 보이면 노출을 보냅니다. 서비스가 지원하지 않는 레이아웃·버튼 스타일·문구를 받으면 주문 전체를 기본값으로 표시하고 해당 배정의 노출과 구매를 전송하지 않습니다. 정상 배정에서는 모의 결제가 실제 테스트 이벤트를 기록합니다. 다른 주문을 확인하려면 프로세스를 다시 실행하세요. 기본 예제는 계속 `checkout.summary`를 사용합니다.

## 서비스에 설치하기

ZIP 또는 소스의 `prism-js` 폴더에서 설치 파일을 만듭니다. 공개 npm 레지스트리에 게시할 필요가 없습니다.

```bash
npm pack
```

서비스 프로젝트에서 다음 명령의 경로를 실제 생성된 파일로 바꿔 설치하세요. 백엔드와 프론트엔드를 따로 구성했다면 각각 설치합니다.

```bash
npm install /path/to/silbaram-prism-0.1.0.tgz
```

## 브라우저 SDK로 노출과 경로 자동 수집

React 없이도 사용할 수 있습니다. 실험 요소가 보이면 노출을 한 번 기록하고, 이후 허용한 화면 이동을 같은 노출에 연결합니다. 이 SDK와 기존 React 노출 훅 중 하나를 같은 화면에 사용하세요. 구매와 환불은 기존처럼 서비스 백엔드에서 전송합니다.

### 로컬에서 확인

`checkout.summary` 실험과 문자열 설정 `layout`을 준비한 뒤 서버 환경 변수 `PRISM_API_URL`, `PRISM_CLIENT_API_KEY`를 설정하고 `prism-js`에서 `npm run example:browser`를 실행합니다. 출력된 일회용 주소에서 수집에 동의하고 **주문 요약 → 결제 → 완료 → 뒤로 가기**를 실행하세요. Admin의 **실험 상세 → 행동 분석 → 세션 경로 분석**에서 순서와 변형을 확인합니다. 동의를 철회한 뒤 이동한 경로는 추가되지 않아야 합니다.

[서버 예제](example/browser-server.js)와 [브라우저 예제](example/browser.html)는 한 프로세스에서 일회용 세션 하나를 사용합니다. 인증과 동의 상태는 서비스의 서버 세션으로 관리하세요.

### 1. 서비스 서버에서 수집 준비

이미 평가한 결과의 `decision`을 사용합니다. 세션별로 **한 배정에 하나의 핸들**을 만들고 재요청에도 같은 핸들을 사용합니다. 브라우저에는 화면 값과 `config`만 전달합니다. 기본값이나 운영값이라 배정이 없으면 `browserView`는 `null`을 반환합니다.

```js
// session은 현재 로그인 상태에 연결한 서버 측 메모리 객체입니다.
session.checkout = prism.browserView(evaluation.decision, {
  routes: ['/checkout', '/orders/:id', '/payment', '/complete']
})
return { values: evaluation.values, view: session.checkout?.config ?? null }
```

수집 경로는 같은 출처에 POST로 만듭니다. 서버에서 Origin과 CSRF, 세션 소유권, 요청 크기와 빈도를 검사하세요. 본문에서 배정 정보나 동의 여부를 읽지 마세요.

```js
// POST /analytics/prism · verifySessionAndOrigin은 서비스의 인증 미들웨어입니다.
app.post('/analytics/prism', verifySessionAndOrigin, async (req, res) => {
  const { checkout, analyticsConsent } = req.session
  if (!checkout || analyticsConsent !== true) return res.sendStatus(403)
  const status = await checkout.collect(req.body, analyticsConsent)
  res.set('Cache-Control', 'no-store').json({ status })
})
```

핸들은 전송 중인 요청과 첫 노출 시각을 메모리에 유지합니다. JSON 기반 세션 저장소에 함수를 그대로 저장할 수 없습니다. 여러 프로세스를 운영하면 동일 핸들을 가진 서버로 요청을 보내거나 [서비스 서버 수집 규약](../docs/feature-http.md#브라우저-수집-규약)에 따라 최초 노출 원본과 접수 상태를 공유 저장소에 보관하세요. 로그아웃·계정 변경·동의 철회 시 이전 핸들을 폐기합니다.

### 2. 브라우저에서 관찰 시작

```js
import { observePrism } from '@silbaram/prism/browser'

const tracker = observePrism({
  view: response.view, // 서버가 내려준 { viewId, routes } 또는 null
  element: document.querySelector('#order-summary'),
  endpoint: '/analytics/prism',
  consent: analyticsConsent === true
})
```

동의는 기본적으로 꺼져 있습니다. 서버에 동의가 저장되면 `tracker.setConsent(true)`를 호출합니다. 철회 시 즉시 `tracker.setConsent(false)`를 호출하고 서버의 동의도 해제하세요. 대기 중인 요청과 재시도를 취소하며, 이미 접수된 기록은 그대로 남습니다. 화면 교체나 로그아웃 시 `tracker.stop()`으로 정리하세요. 새 핸들을 받으면 새 관찰을 시작합니다. SPA에서는 첫 노출 후에도 추적기를 유지할 수 있는 공통 화면에 설치합니다.

- HTTPS 또는 localhost 환경에서 IntersectionObserver와 crypto.randomUUID가 필요합니다. 비활성 탭, 화면 밖, CSS로 숨겨진 요소는 표시를 기다립니다. 다른 요소가 가린 상태는 판별하지 않습니다.
- 첫 표시 후 현재 경로와 `pushState`, `replaceState`, 앞뒤 이동을 수집합니다. 경로가 같으면 탭 복귀·검색 조건·해시 변경으로 중복 기록하지 않습니다. 숨겨진 탭에서 여러 번 이동하면 복귀한 화면만 확인합니다.
- 경로는 먼저 일치한 템플릿으로 보냅니다. `/orders/123?token=abc`는 `/orders/:id`로 전송됩니다. 한글 경로도 구간별로 인코딩을 풀어 비교하며 `/상품/123`은 등록한 `/상품/:id`로 전송합니다. 구체적인 경로를 먼저 적으세요. 허용 목록 밖의 경로, 쿼리, 해시, 참조 URL, UTM, DOM 본문은 보내지 않습니다. `routes: []`는 노출만 기록합니다.
- 동의한 추적기마다 메모리에서 분석 세션 UUID를 발급합니다. 최초 허용 경로가 진입 경로입니다. 마지막 수집 후 30분 이상 지나 다른 페이지로 이동하거나, 새 탭·새로고침·재동의로 추적을 시작하면 새 세션입니다. 브라우저 저장소를 사용하지 않습니다.
- 노출 접수 후 페이지뷰를 순서대로 전송합니다. 요청당 5초 제한과 최대 3회 시도를 적용합니다. 응답 유실 시 최초 시각·ID를 유지합니다. 브라우저와 서버 시각이 5분 넘게 어긋나면 거부됩니다. 탭을 닫거나 네트워크가 오래 끊어지면 미전송 기록이 유실될 수 있습니다.
- `onResult(type, status)` 콜백으로 최종 상태를 확인할 수 있습니다. 메모리 큐 64건이 차면 새 페이지뷰는 `DROPPED`입니다. 서버가 노출 또는 페이지뷰를 거부하거나 노출 재시도 한도를 넘으면 해당 경로 수집도 중지됩니다. 다른 탭에서 동의가 바뀌면 서버에서 거부하고, 가능하면 동의 관리 도구에서도 모든 탭에 철회를 알려 주세요.

## 로그인 시 실험 ID 연결

비로그인 화면부터 실험을 시작한다면 서버에서 익명 세션별로 ID를 한 번만 발급하세요. 아래 예시의 `guestSession`과 `authenticatedSession`은 서비스가 관리하는 서버 세션입니다.

```js
import { newAnonymousId } from '@silbaram/prism'

// 첫 익명 평가 직전
guestSession.userId ??= newAnonymousId()

// 인증 성공 시 기존 세션에서 안전하게 인계한 ID만 사용합니다.
async function onLogin(prism, authenticatedSession, accountKey, previousGuestId) {
  const result = await prism.resolveIdentity({ accountId: accountKey, anonymousId: previousGuestId })
  authenticatedSession.userId = result.status === 'RESOLVED' ? result.userId : null
  return result.status
}
```

이전 익명 배정이 없는 기기에서는 `anonymousId`를 생략하세요. 성공하면 이후 평가에 세션의 `userId`를 사용하고 로그아웃 시 폐기합니다. `CONFLICT` 또는 `UNAVAILABLE`이면 새 배정을 생략하고 서비스 기본값을 표시하세요. 장애 시 같은 인자로 재시도할 수 있습니다. 기존 주문의 전환에는 저장된 결정을 그대로 씁니다. [계정 키 형식과 충돌 정책](../docs/feature-http.md#로그인-전후-배정-유지)

## 1. 서버에서 주문에 연결하기

`checkout.summary`에 문자열 설정 `layout`을 등록한 예입니다. 서버 환경 변수에 Prism API 주소와 SDK 키를 설정하세요. 브라우저에 공개되는 환경 변수에는 키를 넣지 마세요.

```js
import { createPrism, exposure, conversion } from '@silbaram/prism'

const prism = createPrism({
  baseUrl: process.env.PRISM_API_URL,
  apiKey: process.env.PRISM_CLIENT_API_KEY,
  timeoutMs: 1000
})

const view = await prism.evaluate({
  userId: session.userId,
  featureKey: 'checkout.summary',
  defaults: { layout: 'standard' }
})
order.decision = view.decision
order.layout = view.values.layout
```

주문 생성 시 평가하고 주문과 함께 저장하세요. 기존 주문을 다시 열 때는 저장된 값을 사용합니다. 배열이나 중첩 객체는 설정으로 사용할 수 없습니다. 문자열·불리언·32비트 정수를 합쳐 최대 20개까지 등록합니다. 타기팅이 필요하면 `attributes`에 서비스가 확인한 속성을 전달하세요.

- `EXPERIMENT`인 경우에만 배정 정보가 있습니다. 브라우저에는 화면에 필요한 값과 서비스의 불투명한 주문 참조만 반환합니다. 아래 예시에서는 배정된 주문만 `viewId`를 보내고 그 외에는 `null`을 보냅니다.
- `LIVE`는 운영에 채택한 설정이고 `DEFAULT`는 서비스 기본값입니다. 두 경우 모두 `decision`은 `null`입니다. API 장애·시간 초과는 `UNAVAILABLE`, 잘못된 응답 구조는 `INVALID_RESPONSE`로 기본값을 반환합니다. 잘못된 입력과 서버 구성은 개발 시 수정할 수 있도록 예외를 발생시킵니다.

## 2. React에서 실제 표시 감지하기

```jsx
import { usePrismExposure } from '@silbaram/prism/react'

function OrderSummary({ viewId, layout, reportShown }) {
  const ref = usePrismExposure(viewId, reportShown)
  return <section ref={ref}><Summary compact={layout === 'compact'} /></section>
}
```

`reportShown(viewId)`에서 **자사 서버의 노출 처리 경로**를 호출하세요. 화면이 보이는 탭에서 요소가 뷰포트와 겹쳐야 호출합니다. CSS로 숨겨졌거나 완전히 투명한 요소는 표시될 때까지 기다립니다. 다른 요소가 위를 덮었는지는 판별하지 않습니다. 같은 화면의 재렌더링은 무시합니다. 사용하는 브라우저에 IntersectionObserver가 없으면 자동으로 기록하지 않습니다. 식별자를 바꾸거나 컴포넌트를 다시 마운트하면 콜백이 다시 실행될 수 있습니다. 전송 실패와 재시도는 콜백에서 처리합니다.

## 3. 서버에서 노출과 전환 기록하기

서버는 세션·주문 소유권과 요청 출처를 확인하고 저장된 배정을 조회합니다. 아래는 각 처리 시점의 예시입니다. 주문 저장소에서 이벤트별로 한 번만 생성하도록 보장하세요.

```js
// 표시 알림 수신 시
order.shown ??= exposure(order.decision)
const shownResult = await prism.send(order.shown)

// 실제 결제가 성공한 뒤
order.paid ??= conversion(order.decision, {
  eventName: 'purchase',
  revenue: { currency: 'USD', amountMinor: 3250, itemCount: 3 }
})
const paidResult = await prism.send(order.paid)
```

주문당 상품 수를 분석하려면 구매 시 `revenue.itemCount`에 상품 수량 합계(1–2,147,483,647의 정수)를 넣으세요. 환불에는 이 필드를 생략합니다. 부분 환불은 금액에서만 차감합니다.

실서비스에서는 전송 전 이벤트 전체를 주문과 함께 영속화하세요. 여러 서버의 동시 요청은 DB 고유 키나 트랜잭션으로 조정합니다. 시각은 기본 UTC 현재 시각이며 직접 지정할 때는 ISO 8601 문자열을 사용하세요. 전환별 `eventId`는 노출 ID와 다른 소문자 UUID를 사용합니다. 금액은 최소 화폐 단위로 1~999,999,999,999,999 사이의 정수, 통화는 대문자 ISO 4217 코드로 지정하세요. 환불은 원 구매와 같은 `decision`, `eventName`, 통화를 사용하세요. 환불마다 새 UUID를 발급하고 `revenue.purchaseEventId`에 원 구매 이벤트 ID를 지정합니다.

| 결과 | 처리 |
|---|---|
| `SKIPPED` | 배정 없음. HTTP로 이벤트를 보내지 않았습니다. |
| `ACCEPTED`, `DUPLICATE` | 접수 완료 또는 이미 처리된 같은 이벤트입니다. |
| `QUEUED` | Kafka가 접수했습니다. 최종 집계는 별도로 확인합니다. |
| `RETRY` | 선행 노출이 도착했는지 확인하고 저장한 원본을 그대로 재전송합니다. |
| `REJECTED` | 데이터나 인증 설정을 확인합니다. 무한 재전송을 피하세요. |

서버의 `prism.send()`는 자동으로 재전송하지 않습니다. 재시도할 때 `prism.send(order.paid)`처럼 같은 객체를 전달하세요. 새로운 구매마다 별도의 이벤트가 필요합니다. 실제 서비스에서는 분석 전송 장애가 결제를 막지 않도록 전송과 업무 처리를 분리하세요.

## 검증

`npm ci --ignore-scripts` 후 `npm test`로 타입, HTTP 처리, 브라우저 동의·경로·재시도, React 노출을 확인합니다. 브라우저 테스트는 Chrome 또는 Chromium이 필요합니다. 필요한 경우 `CHROME_BIN`에 실행 파일 경로를 지정하세요.
