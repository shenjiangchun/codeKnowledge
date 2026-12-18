import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { validateDisplayNameInput } from '../displayName'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    prompt: vi.fn(),
    confirm: vi.fn(),
    message: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() }),
    renameSelf: vi.fn(),
  },
}))
vi.mock('element-plus', () => ({
  ElMessageBox: { prompt: mocks.prompt, confirm: mocks.confirm },
  ElMessage: mocks.message,
}))
vi.mock('@/api/user', () => ({ userApi: { renameSelf: mocks.renameSelf }, DISPLAY_NAME_MAX: 32 }))
vi.mock('@/api/auth', () => ({
  authApi: { login: vi.fn(), me: vi.fn(), activate: vi.fn(), inviteInfo: vi.fn() },
}))

import UserDropdown from '../UserDropdown.vue'

/** 下拉菜单的替身：把菜单内容直接渲染出来（真的菜单要点开才出现，还被传送走） */
const DropdownStub = defineComponent({
  setup: (_, { slots }) => () => h('div', { class: 'dropdown-stub' }, [
    slots.default?.(),
    h('div', { class: 'dropdown-menu-stub' }, slots.dropdown?.()),
  ]),
})
const ItemStub = defineComponent({
  props: { disabled: Boolean, divided: Boolean },
  emits: ['click'],
  setup: (props, { slots, emit }) => () => (props.disabled
    ? h('div', { class: 'dropdown-item-stub is-disabled' }, slots.default?.())
    : h('button', { class: 'dropdown-item-stub', onClick: () => emit('click') }, slots.default?.())),
})
const ButtonStub = defineComponent({
  setup: (_, { slots, emit }) => () => h('button', { onClick: () => emit('click') }, slots.default?.()),
})
const Passthrough = defineComponent({
  setup: (_, { slots }) => () => h('div', { class: 'passthrough' }, slots.default?.()),
})

async function mountDropdown(as: 'ADMIN' | 'MEMBER' | null, name = '') {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore(pinia)
  if (as) {
    auth.token = 't'
    auth.username = 'sunqi'
    auth.role = as
    auth.displayName = name
  }
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/:pathMatch(.*)*', component: { template: '<div />' } }],
  })
  await router.push('/')
  await router.isReady()
  const wrapper = mount(UserDropdown, {
    global: {
      plugins: [pinia, router],
      // 用 components 注册替身：模板里的 el-* 是全局组件，测试里没装 Element Plus（stubs 对没注册的组件不生效）
      components: {
        'el-dropdown': DropdownStub,
        'el-dropdown-menu': Passthrough,
        'el-dropdown-item': ItemStub,
        'el-tag': Passthrough,
        'el-button': ButtonStub,
        'el-icon': Passthrough,
        // 登录框有自己的用例，这里只要它不报错
        'el-dialog': Passthrough,
        'el-form': Passthrough,
        'el-form-item': Passthrough,
        'el-input': Passthrough,
        'el-alert': Passthrough,
        'el-divider': Passthrough,
      },
    },
  })
  return { wrapper, auth }
}

const menuIds = (wrapper: VueWrapper) => wrapper.findAll('.dropdown-item-stub').map(n => n.attributes('data-testid'))
const menuTexts = (wrapper: VueWrapper) => wrapper.findAll('.dropdown-item-stub').map(n => n.text().replace(/\s+/g, ''))

describe('右上角用户菜单：显示姓名、「个人」相关在最上面', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
  })

  it('显示姓名；没填姓名时显示用户名；悬停提示是 @用户名', async () => {
    const named = await mountDropdown('MEMBER', '孙琦')
    expect(named.wrapper.get('[data-testid="user-name"] .username').text()).toBe('孙琦')
    expect(named.wrapper.get('[data-testid="user-name"]').attributes('title')).toBe('@sunqi')

    const unnamed = await mountDropdown('MEMBER', '')
    expect(unnamed.wrapper.get('[data-testid="user-name"] .username').text()).toBe('sunqi')
    expect(unnamed.wrapper.get('[data-testid="user-name"]').attributes('title')).toBe('@sunqi')
  })

  it('菜单第一项是「我是谁」（不可点），紧接着是修改姓名和退出登录；成员看不到「成员账号」', async () => {
    const member = await mountDropdown('MEMBER', '孙琦')
    expect(menuIds(member.wrapper)).toEqual(['user-head', 'menu-rename', 'menu-logout'])
    expect(menuTexts(member.wrapper)).toEqual(['孙琦@sunqi', '修改我的姓名', '退出登录'])
    expect(member.wrapper.get('[data-testid="user-head"]').classes()).toContain('is-disabled')
  })

  it('管理员：个人相关在前，「成员账号」排在后面；没填姓名时抬头不重复显示用户名', async () => {
    const admin = await mountDropdown('ADMIN')
    expect(menuIds(admin.wrapper)).toEqual(['user-head', 'menu-rename', 'menu-logout', 'menu-users'])
    expect(admin.wrapper.get('[data-testid="user-head"]').text()).toBe('sunqi')
  })

  it('没登录：显示「登录」按钮，点它打开登录框', async () => {
    const { wrapper, auth } = await mountDropdown(null)
    expect(wrapper.find('[data-testid="user-name"]').exists()).toBe(false)
    await wrapper.get('[data-testid="login-button"]').trigger('click')
    expect(auth.showLoginDialog).toBe(true)
  })
})

describe('右上角用户菜单：退出登录前先确认', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
  })

  it('点了「取消」：不退出', async () => {
    const { wrapper, auth } = await mountDropdown('MEMBER')
    mocks.confirm.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-testid="menu-logout"]').trigger('click')
    await flushPromises()
    expect(auth.isLoggedIn).toBe(true)
    expect(auth.token).toBe('t')
  })

  it('点了「退出登录」：才真的退出', async () => {
    const { wrapper, auth } = await mountDropdown('MEMBER')
    mocks.confirm.mockResolvedValueOnce(undefined)
    await wrapper.get('[data-testid="menu-logout"]').trigger('click')
    await flushPromises()
    expect(auth.isLoggedIn).toBe(false)
    expect(localStorage.getItem('hisi-token')).toBeNull()
  })
})

describe('右上角用户菜单：修改我的姓名', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
  })

  it('输入框带着现在的姓名和长度校验；保存后右上角跟着变', async () => {
    mocks.renameSelf.mockResolvedValue(undefined)
    const { wrapper, auth } = await mountDropdown('MEMBER', '旧名')

    mocks.prompt.mockResolvedValueOnce({ value: '  孙琦  ' })
    await wrapper.get('[data-testid="menu-rename"]').trigger('click')
    await flushPromises()

    const [message, title, options] = mocks.prompt.mock.calls[0]!
    expect(message).not.toMatch(/v\d/) // 说明文字面向使用者
    expect(title).toBe('修改我的姓名')
    expect(options.inputValue).toBe('旧名')
    expect(options.inputValidator('字'.repeat(33))).toBe('姓名最多 32 个字')
    expect(options.inputValidator).toBe(validateDisplayNameInput)

    expect(mocks.renameSelf).toHaveBeenCalledWith('孙琦')
    expect(auth.displayNameOrUsername).toBe('孙琦')
    expect(wrapper.get('[data-testid="user-name"] .username').text()).toBe('孙琦')
    expect(mocks.message.success).toHaveBeenCalledWith('姓名已改为「孙琦」')
  })

  it('点了「取消」：不保存、不提示', async () => {
    const { wrapper, auth } = await mountDropdown('MEMBER', '旧名')
    mocks.prompt.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-testid="menu-rename"]').trigger('click')
    await flushPromises()
    expect(mocks.renameSelf).not.toHaveBeenCalled()
    expect(auth.displayName).toBe('旧名')
    expect(mocks.message.error).not.toHaveBeenCalled()
  })

  it('没保存成功：原样提示原因，姓名不变', async () => {
    mocks.renameSelf.mockRejectedValueOnce(new Error('保存失败，请稍后再试'))
    const { wrapper, auth } = await mountDropdown('MEMBER', '旧名')
    mocks.prompt.mockResolvedValueOnce({ value: '新名' })
    await wrapper.get('[data-testid="menu-rename"]').trigger('click')
    await flushPromises()
    expect(mocks.message.error).toHaveBeenCalledWith('保存失败，请稍后再试')
    expect(auth.displayName).toBe('旧名')
  })
})
