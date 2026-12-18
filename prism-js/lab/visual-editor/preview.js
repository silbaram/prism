import { original, suggestion, target, previewHeading } from './heading.js'
import '../../example/checkout.jsx'

const root = document.querySelector('#root')
const input = document.querySelector('#copy')
const status = document.querySelector('#status')
const undo = document.querySelector('#undo')
const form = document.querySelector('form')
const badge = document.querySelector('#variant')
let restore

function reset() {
  const ok = !restore || restore()
  restore = null
  undo.disabled = true
  badge.textContent = ok ? 'A · 원본' : '확인 필요'
  status.textContent = ok ? '원래 제목으로 복구했습니다.' : '페이지가 바뀌어 복구를 중단했습니다. 새로고침해 주세요.'
  return ok
}

function apply() {
  if (!reset()) return
  restore = previewHeading({ heading: input.value })
  if (!restore) {
    status.textContent = '제목 구조와 원문을 확인하세요. 빈 문구와 꺾쇠는 사용할 수 없습니다.'
    return
  }
  undo.disabled = false
  badge.textContent = input.value === original ? 'A · 원본' : 'B · 미리보기'
  status.textContent = '이 창에만 적용했습니다. 실험 배정과 이벤트 전송은 꺼져 있습니다.'
}

form.onsubmit = event => { event.preventDefault(); apply() }
undo.onclick = reset
root.addEventListener('click', event => {
  if (event.target.matches(target)) input.select()
}, true)
const observer = new MutationObserver(() => {
  if (!root.querySelector('main')) return
  observer.disconnect()
  root.querySelector('button').disabled = true
  input.value = suggestion
  apply()
})
observer.observe(root, { childList: true })
