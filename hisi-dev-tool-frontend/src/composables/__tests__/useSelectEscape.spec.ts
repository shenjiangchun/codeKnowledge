import { afterEach, describe, expect, it, vi, type Mock } from 'vitest'
import { defineComponent } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { useSelectEscape } from '../useSelectEscape'

// 场景：对话框（.el-overlay）里有一个 el-select，焦点停在下拉框的输入框上。
// Element Plus 的 el-select 在自己的容器上处理 Esc 并 stopPropagation——这里照它的方式拦一道；
// 对话框的关闭监听挂在 document 上（同 useEscapeKeydown），MessageBox 的挂在 [role=dialog] 的第一个子元素上。
function buildOverlay(opts: { z?: string; hidden?: boolean } = {}) {
  const overlay = document.createElement('div')
  overlay.className = 'el-overlay'
  if (opts.z) overlay.style.zIndex = opts.z
  if (opts.hidden) overlay.style.display = 'none'
  const dialog = document.createElement('div')
  dialog.setAttribute('role', 'dialog')
  overlay.appendChild(dialog)
  const box = document.createElement('div') // 相当于 .el-message-box
  dialog.appendChild(box)
  const select = document.createElement('div')
  select.className = 'el-select'
  const input = document.createElement('input')
  select.appendChild(input)
  box.appendChild(select)
  select.addEventListener('keydown', e => {
    if ((e as KeyboardEvent).key === 'Escape') e.stopPropagation()
  })
  document.body.appendChild(overlay)
  return { overlay, dialog, box, select, input }
}

const Host = defineComponent({
  setup() {
    useSelectEscape()
  },
  template: '<div />',
})

function pressEscape(input: HTMLElement): void {
  input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true, cancelable: true }))
}

describe('useSelectEscape', () => {
  let wrapper: VueWrapper | null = null
  let onClose: Mock<(e: KeyboardEvent) => void>

  function boot() {
    wrapper = mount(Host, { attachTo: document.body })
    // 对话框挂在 document 上的 Esc 监听
    onClose = vi.fn<(e: KeyboardEvent) => void>()
    document.addEventListener('keydown', onClose)
  }

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    if (onClose) document.removeEventListener('keydown', onClose)
    document.body.innerHTML = ''
  })

  it('下拉已收起：Esc 补发到最上层浮层，对话框收得到', () => {
    boot()
    const { input } = buildOverlay({ z: '2002' })
    input.setAttribute('aria-expanded', 'false')
    pressEscape(input)
    expect(onClose).toHaveBeenCalledTimes(1)
    expect(onClose.mock.calls[0][0].key).toBe('Escape')
  })

  it('下拉开着：不插手，交给 el-select 自己处理', () => {
    boot()
    const { input } = buildOverlay()
    input.setAttribute('aria-expanded', 'true')
    pressEscape(input)
    expect(onClose).not.toHaveBeenCalled()
  })

  it('MessageBox 式的监听（挂在 [role=dialog] 的第一个子元素上）也收得到', () => {
    boot()
    const { box, input } = buildOverlay({ z: '2010' })
    const onBox = vi.fn()
    // 只挂在子元素上、不冒到 document 之外也能收到：说明补发是从这个子元素发起的
    box.addEventListener('keydown', onBox)
    input.setAttribute('aria-expanded', 'false')
    pressEscape(input)
    expect(onBox).toHaveBeenCalledTimes(1)
  })

  it('只关最上层：两个浮层叠着时补发到 z-index 高的那个', () => {
    boot()
    const lower = buildOverlay({ z: '2001' })
    const upper = buildOverlay({ z: '2005' })
    const hitUpper = vi.fn()
    const hitLower = vi.fn()
    upper.dialog.addEventListener('keydown', hitUpper)
    lower.dialog.addEventListener('keydown', hitLower)
    upper.input.setAttribute('aria-expanded', 'false')
    pressEscape(upper.input)
    expect(hitUpper).toHaveBeenCalledTimes(1)
    expect(hitLower).not.toHaveBeenCalled()
  })

  it('已经关掉的浮层（display:none）不算数', () => {
    boot()
    const { input } = buildOverlay({ hidden: true })
    input.setAttribute('aria-expanded', 'false')
    pressEscape(input)
    expect(onClose).not.toHaveBeenCalled()
  })

  it('焦点不在下拉框里时不介入（不额外补发）', () => {
    boot()
    buildOverlay()
    // 捕获阶段数一遍：任何补发都会多出一次
    const seen: Event[] = []
    const probe = (e: Event) => seen.push(e)
    document.addEventListener('keydown', probe, true)
    try {
      pressEscape(document.body)
      expect(seen).toHaveLength(1)
    } finally {
      document.removeEventListener('keydown', probe, true)
    }
  })

  it('卸载后不再监听', () => {
    boot()
    wrapper!.unmount()
    wrapper = null
    const { input } = buildOverlay()
    input.setAttribute('aria-expanded', 'false')
    pressEscape(input)
    expect(onClose).not.toHaveBeenCalled()
  })
})
