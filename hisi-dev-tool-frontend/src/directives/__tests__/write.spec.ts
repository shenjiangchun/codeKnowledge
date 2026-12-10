import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { defineComponent, h, nextTick, withDirectives, type Directive } from 'vue'
import { createWriteDirective } from '../write'
import { useAuthStore } from '@/stores/auth'

/** 一个根节点是注释的组件：对应 el-table-column 这类无根元素的用法 */
const Renderless = defineComponent(() => () => null)

function setup(role: string | null, render: (write: Directive) => ReturnType<typeof h>) {
  const pinia = createPinia()
  const auth = useAuthStore(pinia)
  auth.role = role
  const write = createWriteDirective(pinia)
  const Host = defineComponent({ render: () => render(write) })
  const wrapper = mount(Host, { global: { plugins: [pinia] } })
  return { wrapper, auth }
}

const button = (write: Directive, style?: string) => withDirectives(h('button', { style }, '删除'), [[write]])

describe('v-write：写操作入口按角色隐藏', () => {
  it('成员看不到带 v-write 的控件', () => {
    const { wrapper } = setup('MEMBER', (w) => button(w))
    expect(wrapper.find('button').attributes('data-write')).toBe('')
    expect((wrapper.find('button').element as HTMLElement).style.display).toBe('none')
  })

  it('管理员照常可见', () => {
    const { wrapper } = setup('ADMIN', (w) => button(w))
    expect(wrapper.find('button').attributes('data-write')).toBe('')
    expect((wrapper.find('button').element as HTMLElement).style.display).toBe('')
  })

  it('未登录（没有角色）同样不显示', () => {
    const { wrapper } = setup(null, (w) => button(w))
    expect((wrapper.find('button').element as HTMLElement).style.display).toBe('none')
  })

  it('角色变化即时生效，恢复时还原原有的行内 display', async () => {
    const { wrapper, auth } = setup('MEMBER', (w) => button(w, 'display: inline-flex'))
    const el = wrapper.find('button').element as HTMLElement
    expect(el.style.display).toBe('none')
    expect(el.style.getPropertyPriority('display')).toBe('important')

    auth.role = 'ADMIN'
    await nextTick()
    expect(el.style.display).toBe('inline-flex')
    expect(el.style.getPropertyPriority('display')).toBe('')

    auth.role = 'MEMBER'
    await nextTick()
    expect(el.style.display).toBe('none')
  })

  it('与同一个元素上的条件渲染互不影响', async () => {
    const pinia = createPinia()
    useAuthStore(pinia).role = 'MEMBER'
    const write = createWriteDirective(pinia)
    const Host = defineComponent({
      props: { done: { type: Boolean, default: false } },
      render() {
        return h('div', [this.done ? button(write) : h('span', '进行中')])
      },
    })
    const wrapper = mount(Host, { props: { done: true }, global: { plugins: [pinia] } })
    expect(wrapper.findAll('span')).toHaveLength(0)
    expect(wrapper.find('button').exists()).toBe(true)
    await wrapper.setProps({ done: false })
    expect(wrapper.find('button').exists()).toBe(false)
    expect(wrapper.text()).toBe('进行中')
  })

  it('用在无根元素的组件上不报错，只是不生效', () => {
    const pinia = createPinia()
    useAuthStore(pinia).role = 'MEMBER'
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const write = createWriteDirective(pinia)
    const Host = defineComponent({ render: () => withDirectives(h(Renderless), [[write]]) })
    const wrapper = mount(Host, { global: { plugins: [pinia] } })
    expect(wrapper.exists()).toBe(true)
    warn.mockRestore()
  })
})
