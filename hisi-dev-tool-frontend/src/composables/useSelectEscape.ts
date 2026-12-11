import { onBeforeUnmount, onMounted } from 'vue'

/**
 * 用过下拉之后，Esc 仍然关得掉对话框/抽屉。
 *
 * Element Plus 的 el-select 只要持有焦点就会处理 Esc 并 stopPropagation——下拉已经收起时
 * 这次按键其实什么也没做，却把事件拦在半路，外层对话框/抽屉收不到：用户在 issue 抽屉里
 * 选完负责人按 Esc，抽屉纹丝不动，得先点一下别处才行。
 *
 * 做法：在捕获阶段看一眼，Esc 发生在「下拉已收起」的 el-select 里时，往最上层浮层补发一次
 * Esc，由 Element Plus 自己的监听去关（close-on-press-escape=false 的对话框照旧不关）。
 * 下拉还开着时不插手：第一次 Esc 清关键字、第二次收起，是 el-select 自己的节奏。
 */

/** 最上层的对话框/抽屉浮层：Element Plus 打开时按递增 z-index 写内联样式，关闭后 display:none */
export function topmostOverlay(): HTMLElement | null {
  let best: HTMLElement | null = null
  let bestZ = -Infinity
  for (const el of document.querySelectorAll<HTMLElement>('.el-overlay')) {
    const style = getComputedStyle(el)
    if (style.display === 'none' || style.visibility === 'hidden') continue
    const z = Number(style.zIndex)
    const score = style.zIndex !== 'auto' && Number.isFinite(z) ? z : -Infinity
    if (score >= bestZ) {
      best = el
      bestZ = score
    }
  }
  return best
}

function onSelectEscape(e: KeyboardEvent): void {
  if (e.key !== 'Escape' || e.defaultPrevented) return
  const select = (e.target as HTMLElement | null)?.closest?.('.el-select')
  if (!select || select.querySelector('[aria-expanded="true"]')) return
  const overlay = topmostOverlay()
  if (!overlay) return
  const dialog = overlay.querySelector<HTMLElement>('[role="dialog"]')
  // 从 [role="dialog"] 的第一个子元素上发：MessageBox 的 Esc 监听挂在这个子元素上（焦点陷阱），
  // 对话框 / 抽屉的监听挂在 document 上，冒泡上去也能收到
  const target = (dialog?.firstElementChild as HTMLElement | null) ?? dialog ?? overlay
  target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true }))
}

let users = 0
function install(): void {
  document.addEventListener('keydown', onSelectEscape, true)
}
function uninstall(): void {
  document.removeEventListener('keydown', onSelectEscape, true)
}

/** 在外壳（AppLayout）里调一次；文档级监听，按使用方计数装卸 */
export function useSelectEscape(): void {
  onMounted(() => {
    if (users++ === 0) install()
  })
  onBeforeUnmount(() => {
    if (--users === 0) uninstall()
  })
}
