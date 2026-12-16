# Prism JavaScript·TypeScript SDK

Node.js 20 이상에서 사용하는 ESM 패키지입니다. 서버 진입점은 Node.js 내장 API만 사용합니다. React 18·19용 훅은 `@silbaram/prism/react`에서 별도로 가져옵니다.

## 예제 먼저 실행하기

Prism 배포 ZIP을 푼 폴더에서 JDK 21, Python 3.11 이상, Docker Compose v2, Node.js와 npm을 준비하세요.

```bash
npm ci --prefix prism-js --ignore-scripts
python3 quickstart.py --react
```

출력된 주소에서 주문 화면을 열고 모의 결제를 누릅니다. 같은 주소를 새로고침해 다시 결제하면 처음에 보낸 이벤트와 같은 ID와 시각을 사용합니다. 이 예제는 한 프로세스에서 임시 주문 한 건만 처리하고 종료하면 데이터가 삭제됩니다.

## 서비스에 설치하기

ZIP 또는 소스의 `prism-js` 폴더에서 설치 파일을 만듭니다. 공개 npm 레지스트리에 게시할 필요가 없습니다.

```bash
npm pack
```

서비스 프로젝트에서 다음 명령의 경로를 실제 생성된 파일로 바꿔 설치하세요. 백엔드와 프론트엔드를 따로 구성했다면 각각 설치합니다.

```bash
npm install /path/to/silbaram-prism-0.1.0.tgz
```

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
  revenue: { currency: 'USD', amountMinor: 3250 }
})
const paidResult = await prism.send(order.paid)
```

실서비스에서는 전송 전 이벤트 전체를 주문과 함께 영속화하세요. 여러 서버의 동시 요청은 DB 고유 키나 트랜잭션으로 조정합니다. 시각은 기본 UTC 현재 시각이며 직접 지정할 때는 ISO 8601 문자열을 사용하세요. 전환별 `eventId`는 노출 ID와 다른 소문자 UUID를 사용합니다. 금액은 최소 화폐 단위로 1~999,999,999,999,999 사이의 정수, 통화는 대문자 ISO 4217 코드로 지정하세요. 환불은 원 구매와 같은 `decision`, `eventName`, 통화를 사용하세요. 환불마다 새 UUID를 발급하고 `revenue.purchaseEventId`에 원 구매 이벤트 ID를 지정합니다.

| 결과 | 처리 |
|---|---|
| `SKIPPED` | 배정 없음. HTTP로 이벤트를 보내지 않았습니다. |
| `ACCEPTED`, `DUPLICATE` | 접수 완료 또는 이미 처리된 같은 이벤트입니다. |
| `QUEUED` | Kafka가 접수했습니다. 최종 집계는 별도로 확인합니다. |
| `RETRY` | 선행 노출이 도착했는지 확인하고 저장한 원본을 그대로 재전송합니다. |
| `REJECTED` | 데이터나 인증 설정을 확인합니다. 무한 재전송을 피하세요. |

SDK는 자동으로 재전송하지 않습니다. 재시도할 때 `prism.send(order.paid)`처럼 같은 객체를 전달하세요. 새로운 구매마다 별도의 이벤트가 필요합니다. 실제 서비스에서는 분석 전송 장애가 결제를 막지 않도록 전송과 업무 처리를 분리하세요.

## 검증

`npm ci --ignore-scripts` 후 `npm test`로 타입, HTTP 처리, React 노출을 확인합니다. 브라우저 테스트는 Chrome 또는 Chromium이 필요합니다. 필요한 경우 `CHROME_BIN`에 실행 파일 경로를 지정하세요.
