// Lab only. This single target and its original copy are owned by the checkout.
export const original = '주문 요약'
export const suggestion = '결제 전 주문을 확인하세요'
export const target = '#root > main > h1'

export function previewHeading(change) {
  if (!change || typeof change !== 'object' || Array.isArray(change) ||
      Object.keys(change).length !== 1 || !Object.hasOwn(change, 'heading')) return null
  const text = change.heading
  if (typeof text !== 'string' || !text.trim() || text.length > 32 || /[<>\p{Cc}\p{Cf}]/u.test(text)) return null

  const matches = document.querySelectorAll(target)
  const title = matches[0]
  if (matches.length !== 1 || title.childNodes.length !== 1 ||
      title.firstChild.nodeType !== Node.TEXT_NODE || title.textContent !== original) return null

  // Preserve React's text node. Never restore over a later application change.
  const node = title.firstChild
  node.data = text
  let active = true
  return () => {
    if (!active) return false
    active = false
    if (!title.matches(target) || !title.isConnected || title.childNodes.length !== 1 ||
        title.firstChild !== node || node.data !== text) return false
    node.data = original
    return true
  }
}
