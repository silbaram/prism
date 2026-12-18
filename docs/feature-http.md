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

## 로그인 전후 배정 유지

실험 도중 로그인할 수 있는 서비스에서 선택해 사용합니다. 항상 같은 실험용 `userId`를 제공하는 서비스는 기존 호출을 유지하면 됩니다. 배정 방식은 실험 시작 전에 선택하세요. 진행 중인 실험의 기존 회원 번호를 새 키로 교체하면 변형과 분모가 바뀔 수 있습니다.

1. **비로그인 방문**에서 서비스 서버가 `anon:` 뒤에 소문자 UUID v4를 붙여 한 번 발급합니다. 이 값 전체를 서버 세션에 보관하고 첫 평가부터 `userId`로 씁니다. 매 요청마다 새로 발급하지 마세요.
2. **인증 성공 시** 서비스 백엔드가 SDK 키로 `POST /v1/identities/resolve`를 호출합니다. 서버가 검증한 계정과 이 방문에서 실제 사용한 익명 ID만 사용합니다. 로그인 시 세션을 교체한다면 기존 세션에서 익명 ID를 안전하게 인계하세요.
3. **응답 성공 시** 반환된 `userId`를 세션에 저장합니다. 이후 배정, 홀드아웃, 페이지뷰와 전환에 같은 ID를 씁니다. 이전 주문과 환불은 저장된 원래 `decision`을 그대로 전송합니다. 연결 호출 자체로는 노출이 발생하지 않습니다.
4. **다른 기기에서 바로 로그인**하거나 이전에 익명으로 실험에 참여하지 않았다면 `accountId`만 보냅니다. 처음이면 회원 전용 ID를 발급하고 이후에는 기존 ID를 반환합니다. 응답이 `anon:`으로 시작해도 로그인 이후에는 계정에 연결된 ID입니다.
5. **로그아웃·계정 전환** 시 세션의 실험 ID도 폐기합니다. 다음 방문자는 새 익명 ID로 시작합니다. 계정 연결을 끊거나 한 기기의 여러 계정을 합치지 않습니다.

예를 들어 로그인 직전까지 사용한 ID를 아래처럼 보냅니다.

```http
POST /v1/identities/resolve HTTP/1.1
Content-Type: application/json
X-Prism-Api-Key: <server-side-sdk-key>

{"accountId":"store_4df71bd1","anonymousId":"anon:ef30585b-4151-4924-9136-40d02409ef86"}
```

첫 연결과 같은 요청의 재시도는 모두 HTTP 200으로 같은 결과를 반환합니다.

```json
{"userId":"anon:ef30585b-4151-4924-9136-40d02409ef86"}
```

| 상황 | 처리 방법 |
| --- | --- |
| 다른 계정이 이미 같은 익명 ID를 사용하거나 해당 계정에 다른 ID가 연결됨 | HTTP 409. 기존 연결을 유지하고 이 방문의 신규 실험 배정을 보류합니다. 익명 ID를 빼고 재시도하여 변형을 강제로 변경하지 마세요. 기존 노출과 주문 귀속은 유지합니다. |
| 시간 초과 또는 서버 장애 | 로그인은 계속 처리하고 신규 실험은 기본값으로 표시합니다. 원래 인자를 보관해 동일한 요청으로 재시도합니다. 임의의 대체 ID로 평가하지 마세요. |
| 잘못된 입력 또는 인증 | HTTP 400 또는 401. 필드 이름·ID 형식과 서버 키를 확인합니다. 빈 문자열이나 null로 익명 ID를 보내지 마세요. |

**보안과 한계.** 이 API는 서비스의 로그인 인증을 대행하지 않습니다. 브라우저가 제출한 계정이나 임의의 배정 키를 신뢰하지 마세요. `accountId`는 대소문자를 구분하는 영문·숫자·밑줄·하이픈 1~128자입니다. 서비스별 비밀키로 만든 HMAC의 16진수 값 등 추측하기 어려운 가명 키를 권장합니다. 계정 원문 대신 SHA-256 해시와 실험용 ID를 `experiment_identities`에 저장합니다. 해시만으로 익명성이 보장되지는 않습니다. 이 표와 백업에 접근 제한과 보존 정책을 적용하세요.

동일 ID를 유지해도 타기팅 속성이나 실험 상태가 바뀌면 참여 여부는 달라질 수 있습니다. 이미 다른 ID로 노출된 사용자의 과거 통계는 병합하지 않습니다. 클라이언트가 넘기는 모든 `userId`를 서버가 자동 변환하지 않으므로 모든 평가 경로에서 같은 세션 키를 사용하세요.

## Visual Editor로 화면 설정하기

**기능 설정 → 화면 편집 예시 채우기 → 기능 등록 → 이 기능으로 실험 만들기**를 선택하세요. 서비스는 [React 주문 예제](../prism-js/README.md#화면-편집-예제)처럼 `checkout.visual`의 기본값과 렌더링을 한 번 연결합니다. 기존 키의 항목 정의는 등록 후 고정됩니다. 새 키로 전환할 때 같은 주문에 두 키를 평가하거나 노출을 중복 전송하지 마세요.

직접 정의하는 경우 항목마다 **화면 요소**를 선택하거나 JSON에 `visual`을 지정합니다. 아래 예시에서 서비스가 받는 항목 이름은 `title`과 `accent`입니다. 연결 정보는 Admin에서 사용합니다.

```json
{
  "title": {"default": "주문 요약", "visual": "heading"},
  "accent": {"default": "indigo", "visual": "tone", "options": ["indigo", "teal"]}
}
```

| 화면 요소 | 허용값 |
| --- | --- |
| `heading`, `description`, `button`, `banner` | 각각 48, 120, 32, 64자 이내의 한 줄 문구. UTF-16 기준이며 빈 문구, 꺾쇠, 제어 문자는 허용하지 않습니다. |
| `showBanner` | 참·거짓 |
| `tone` | `indigo`, `teal`, `orange` |
| `size` | `small`, `medium`, `large` |
| `layout` | `standard`, `compact`, `wide` |

한 화면 요소에 항목 하나만 연결합니다. 색상·크기·레이아웃은 서비스가 구현한 선택지만 `options`에 등록하고 기본값을 포함합니다. 문구에는 선택지를 설정할 수도 있습니다. 연결하지 않은 항목은 기존 변형별 입력으로 관리합니다.

1. **변형 그룹**에서 기능 키를 선택합니다. 미리보기의 문구나 **편집**을 누른 후 도구에서 요소를 선택합니다. 배너가 꺼져 있어도 도구에서 문구를 바꿀 수 있습니다.
2. **화면 요소별 차이 보기**에서 두 변형의 차이를 확인합니다. 세 개 이상이면 비교할 변형을 고릅니다. 두 변형에서 모두 숨긴 배너의 문구 차이는 목록에만 표시하고 화면 차이 개수에서 제외합니다. 비교 순서와 분석 계획의 대조군은 독립적입니다. **전달값 미리보기**로 일반 항목을 포함한 전체 값을 확인합니다.
3. **이 변형 되돌리기**는 선택한 변형의 화면 요소만 현재 폼에서 해당 키를 편집하기 시작한 값으로 복구합니다. 같은 작성 화면에서 다른 기능 키를 선택했다가 돌아오면 변형별 입력과 원복 기준을 유지합니다. AI 초안은 선택한 변형에서 제안한 항목만 바꿉니다. 저장 전 입력은 새로고침하면 사라집니다. 저장된 설정은 실험 상세에서 비교할 수 있습니다. 설정이 잠겼다면 복제하여 다음 실험을 준비하세요. 이미 채택한 운영값은 기존 운영값 복구 절차를 사용하세요.

미리보기는 고정된 주문 예시이며 실제 서비스의 DOM이나 스타일을 가져오지 않습니다. 배정·노출·구매를 보내지 않습니다. 서비스는 문구를 텍스트로 출력하고 허용된 스타일과 화면 구조만 적용하세요. 결제 금액·재시도·결제 동작은 서비스가 관리합니다. 최초 표시 전에 설정을 적용하고 실제로 표시된 경우에만 노출을 기록하세요. 고객 화면과 모바일 줄바꿈은 스테이징에서 변형별 QA로 확인하세요.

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

## 브라우저 수집 규약

[브라우저 SDK 연동 예제](../prism-js/README.md#브라우저-sdk로-노출과-경로-자동-수집)는 자사 서비스의 같은 출처 수집 경로를 사용합니다. Node.js는 `prism.browserView`를 사용하면 됩니다. 다른 언어의 서비스에서는 아래 규약으로 구현할 수 있습니다. Prism API에는 기존 서버 키로만 접근합니다.

1. 서버가 평가한 실험 배정을 인증 세션에 보관합니다. 배정마다 추측하기 어려운 별도 `viewId`를 발급합니다. 화면에는 필요한 설정값과 `{ "viewId": "...", "routes": ["/checkout", "/orders/:id"] }`만 전달합니다. 배정이 없으면 `view`는 `null`입니다.
2. 자사 수집 경로에서 세션, Origin, CSRF, JSON 형식, 요청 크기·빈도, 서버에 기록된 동의 여부와 `viewId`를 확인합니다. 허용된 필드만 받습니다. 시각은 UTC 밀리초 ISO 8601이며 서버와 5분 이내입니다. 미동의·다른 계정의 화면·알 수 없는 이벤트는 거부합니다.
3. 브라우저의 첫 노출 요청을 받으면 서버에 보관한 원본 `decision`과 첫 표시 시각으로 `POST /v1/features/exposures`를 호출합니다. 여러 탭과 재시도에서 같은 배정의 최초 요청을 원자적으로 재사용하세요.

```json
{ "viewId": "opaque-view", "type": "exposure", "timestamp": "2026-12-17T07:00:00.000Z" }
```

4. 노출 접수 후 아래 형식의 페이지뷰를 처리합니다. 두 ID는 소문자 UUID입니다. `path`, `entryPath` 모두 서버가 지정한 템플릿과 정확히 일치해야 합니다. 노출보다 이른 페이지뷰는 거부합니다.

```json
{
  "viewId": "opaque-view", "type": "page_view", "timestamp": "2026-12-17T07:00:02.000Z",
  "eventId": "b4b412c7-6bdb-4c7c-ab73-9f43b48df024",
  "sessionId": "dc95d37f-2d92-4de6-bae2-243a94bd39fe",
  "entryPath": "/checkout", "path": "/orders/:id"
}
```

5. 아래와 같이 서버에서 이벤트를 구성해 `POST /v1/events`에 보냅니다. 각 ID는 서버 배정에 묶인 별도의 UUID로 매핑하고 재전송 시 그대로 유지하세요. Node.js 구현은 `exposureEventId:종류:브라우저UUID`의 SHA-256 앞 16바이트를 UUID 형식으로 씁니다. 종류는 `event` 또는 `session`입니다. 원문 경로나 로그인 세션 토큰은 저장하지 않습니다.

```js
const { userId, experimentKey, variant, configVersion, exposureEventId } = decision
const event = {
  userId, experimentKey, variant, configVersion, exposureEventId,
  type: 'page_view', eventId: scopedEventId, timestamp: signal.timestamp,
  pageView: { sessionId: scopedSessionId, path: signal.path, entryPath: signal.entryPath }
}
const requestBody = { events: [event] }
```

6. 노출 응답 또는 페이지뷰의 `results[0]`에서 발송한 ID와 상태를 대조합니다. 브라우저에는 HTTP 200과 `{ "status": "ACCEPTED" }`처럼 상태만 반환합니다. `ACCEPTED`, `DUPLICATE`, `QUEUED`는 접수, `RETRY`는 일시 오류, `REJECTED`는 거부입니다. 브라우저 신호는 위조될 수 있으므로 결제, 환불, 권한 부여의 근거로 사용하지 마세요.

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

구매 한 건에 일반 전환 대신 금액을 포함한 전환 한 건을 전송합니다. 주문마다 고유한 UUID를 저장하고, 재시도에는 원래 본문과 UTC 시각을 사용합니다. 구매·환불은 동일한 시각의 소수점 끝에 붙은 0을 무시하므로 원장에 먼저 기록한 거래도 같은 내용으로 전송하면 `DUPLICATE`로 응답합니다. USD 32.50은 3250, KRW 32000원은 32000으로 전송합니다. 통화는 ISO 4217 대문자 코드, 금액은 최소 화폐 단위의 양의 정수입니다.

```js
const order = {
  decision, eventName: "purchase", eventId: orderUuid, timestamp: paidAt,
  revenue: {amountMinor: 3250, currency: "USD", itemCount: 3}
};
await prism("conversions", order);
const refund = {
  decision, eventName: "purchase", eventId: refundUuid, timestamp: refundedAt,
  revenue: {amountMinor: 500, currency: "USD", purchaseEventId: orderUuid}
};
await prism("conversions", refund);
```

구매의 `itemCount`는 최초 결제 상품 수량의 합계입니다. 1–2,147,483,647의 정수만 받습니다. [사용자 정의 지표](../README.md#사용자-정의-지표-편집기)에서 상품 수를 집계할 경우 모든 유효 주문에 필요합니다. 환불 이벤트에는 수량을 보내지 마세요. 부분 환불은 상품 수량을 그대로 유지합니다.

환불마다 새 UUID를 저장하고 원래 구매의 노출과 이벤트 이름을 사용합니다. 전액 취소는 남은 금액을 환불합니다. 구매보다 먼저 도착한 환불은 원 구매가 저장된 뒤 같은 ID로 재시도합니다. 환불은 원래 전환 횟수나 리텐션을 추가하지 않습니다. 일반 전환만 보내던 주문은 금액 집계에 포함되지 않습니다.

JVM LOCAL SDK에서는 실제 노출의 할당 참조와 업무 이벤트 시각을 전달합니다. 반환값은 로컬 등록 성공 여부입니다.

```kotlin
import io.github.silbaram.prism.common.rest.dto.event.Revenue

client.trackRevenue(assignment, "purchase", orderUuid, Revenue(3250, "USD", itemCount = 3), paidAt)
client.trackRevenue(assignment, "purchase", refundUuid, Revenue(500, "USD", orderUuid.toString()), refundedAt)
```

사용자·변형별 첫 노출부터 168시간 미만의 금액 전환을 통화별로 합산합니다. 조회 시각까지 발생한 환불은 늦게 도착해도 원 주문에서 뺍니다. 168시간 안에 구매가 발생한 통화만 비교합니다. 객단가는 순매출을 잔액이 있는 주문 수로, 사용자당 순매출은 미구매자까지 포함한 노출 사용자 수로 나눕니다. 비교 기준은 분석 계획의 대조군 또는 참여 비중이 양수인 첫 변형입니다. 종료와 7일 관측 완료, 배정 검사 통과 후 사용자당 순매출 차이에 Welch 신뢰구간을 계산하며 통화·변형 비교 수를 보정합니다. 이 화면은 탐색용입니다. 운영 판단에 쓰려면 최초 시작 전에 고급 분석에서 7일 사용자당 순매출과 단일 통화, 또는 D1·D7·D30 리텐션을 주 지표로 고정하세요. 주 지표 순매출은 목표 주문만 포함하며 수집 마감 이후 발생한 환불은 제외합니다.

리텐션의 재방문 기준은 선택한 전환 이벤트입니다. 기본값은 목표 이벤트이며 실제 재방문을 보려면 같은 원 노출에 연결한 방문 이벤트를 전송하고 선택합니다. D7은 최초 노출 후 168시간 이상 192시간 미만입니다. 각 구간이 끝난 사용자 중 해당 구간에 한 번 이상 행동한 사람의 비율입니다.
