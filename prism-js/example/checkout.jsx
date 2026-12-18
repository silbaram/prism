import { StrictMode, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { usePrismExposure } from '@silbaram/prism/react'

function Checkout({ layout, viewId, visual }) {
  const [action, setAction] = useState(viewId ? null : 'purchase')
  const [message, setMessage] = useState(viewId ? '' : '실험 배정 없이 표시 중')
  async function record(name) {
    setAction(null)
    try {
      const response = await fetch(name, { method: 'POST', mode: 'same-origin' })
      setMessage(await response.text())
      if (!response.ok) setAction(name)
      else if (name === 'shown') setAction('purchase')
    } catch {
      setMessage('연결에 실패했습니다. 같은 주문으로 다시 시도하세요.')
      setAction(name)
    }
  }
  const ref = usePrismExposure(viewId, () => record('shown'))
  return <main ref={ref} className={layout} data-tone={visual?.tone} data-size={visual?.size}>
    <header>Prism · React <code>{layout}</code></header>
    {visual?.showBanner && <aside>{visual.banner}</aside>}
    {visual ? <h1>{visual.heading}</h1> : <h1>주문 요약</h1>}
    {visual && <p>{visual.description}</p>}
    <p>실제 결제는 발생하지 않습니다.</p>
    <details open={layout !== 'compact'}>
      <summary>총 결제 금액 <strong>USD 32.50</strong></summary>
      <p>상품 금액 USD 30.00 · 배송비 USD 2.50</p>
    </details>
    <button disabled={!action} onClick={() => record(action)}>
      {action === 'shown' ? '노출 다시 전송' : visual ? 'USD 32.50 · ' + visual.button : 'USD 32.50 모의 결제'}
    </button>
    <output aria-live="polite">{message}</output>
  </main>
}

const root = document.getElementById('root')
createRoot(root).render(<StrictMode>
  <Checkout visual={root.dataset.visual ? JSON.parse(decodeURIComponent(root.dataset.visual)) : null}
    layout={root.dataset.layout} viewId={root.dataset.track === 'true' ? location.pathname : null} />
</StrictMode>)
