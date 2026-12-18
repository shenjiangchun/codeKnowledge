import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    message: Object.assign(vi.fn(), { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() }),
    login: vi.fn(),
  },
}))
vi.mock('element-plus', () => ({ ElMessage: mocks.message, ElMessageBox: { prompt: vi.fn(), confirm: vi.fn() } }))
vi.mock('@/api/auth', () => ({
  authApi: { login: mocks.login, me: vi.fn(), activate: vi.fn(), inviteInfo: vi.fn() },
}))
vi.mock('@/api/user', () => ({ userApi: { renameSelf: vi.fn() }, DISPLAY_NAME_MAX: 32 }))

import LoginDialog from '../LoginDialog.vue'

const DialogStub = defineComponent({
  props: { modelValue: Boolean, width: String },
  setup: (props, { slots }) => () => (props.modelValue
    ? h('section', { class: 'dialog-stub', 'data-width': props.width }, slots.default?.())
    : null),
})
const FormStub = defineComponent({
  setup: (_, { slots }) => () => h('form', { class: 'form-stub' }, slots.default?.()),
})
const ItemStub = defineComponent({
  props: { label: String },
  setup: (_props, { slots }) => () => h('label', { class: 'form-item-stub' }, slots.default?.()),
})
const InputStub = defineComponent({
  props: { modelValue: String, type: String, placeholder: String },
  emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', {
    type: props.type === 'password' ? 'password' : 'text',
    placeholder: props.placeholder,
    value: props.modelValue,
    onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value),
  }),
})
const ButtonStub = defineComponent({
  props: { nativeType: String, loading: Boolean },
  setup: (props, { slots }) => () => h('button', { type: props.nativeType ?? 'button', disabled: props.loading }, slots.default?.()),
})
const Passthrough = defineComponent({
  setup: (_, { slots }) => () => h('div', { class: 'passthrough' }, slots.default?.()),
})
const AlertStub = defineComponent({
  props: { title: String, description: String },
  setup: (props) => () => h('div', {
    class: 'alert-stub',
    'data-testid': 'login-error',
    'data-title': props.title,
    'data-description': props.description,
  }),
})

async function mountDialog() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const wrapper = mount(LoginDialog, {
    props: { modelValue: true },
    global: {
      plugins: [pinia],
      // 用 components 注册替身：模板里的 el-* 是全局组件，测试里没装 Element Plus（stubs 对没注册的组件不生效）
      components: {
        'el-dialog': DialogStub,
        'el-form': FormStub,
        'el-form-item': ItemStub,
        'el-input': InputStub,
        'el-button': ButtonStub,
        'el-alert': AlertStub,
        'el-divider': Passthrough,
      },
    },
  })
  return { wrapper, auth: useAuthStore(pinia) }
}

/** 填用户名密码并提交 */
async function submit(wrapper: Awaited<ReturnType<typeof mountDialog>>['wrapper'], username: string, password: string) {
  const inputs = wrapper.findAll('input')
  await inputs[0]!.setValue(username)
  await inputs[1]!.setValue(password)
  await wrapper.get('form').trigger('submit')
  await flushPromises()
}

describe('登录框', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
  })

  it('宽度跟着屏幕走（390 宽的手机上不会比屏幕宽）', async () => {
    const { wrapper } = await mountDialog()
    expect(wrapper.get('section').attributes('data-width')).toBe('min(420px, 100vw - 24px)')
  })

  it('文案面向使用者：没有版本号，没有「SSO 断言」「回退」这类内部说法', async () => {
    const { wrapper } = await mountDialog()
    const text = wrapper.text()
    expect(text).toContain('没有账号？请向管理员索取邀请链接')
    expect(text).toContain('用企业统一身份登录')
    expect(text).not.toMatch(/v\d+\.\d/)
    expect(text).not.toMatch(/SSO|断言|回退|注册/)
    expect(wrapper.findAll('input')[2]!.attributes('placeholder')).not.toMatch(/SSO|断言/)
  })

  it('登录失败：原因和「忘记密码 / 没收到邀请链接该找谁」写在框里，不再另外弹一条', async () => {
    mocks.login.mockRejectedValueOnce(new Error('用户名或密码错误'))
    const { wrapper, auth } = await mountDialog()
    await submit(wrapper, 'sunqi', 'wrong')

    const alert = wrapper.get('[data-testid="login-error"]')
    expect(alert.attributes('data-title')).toBe('用户名或密码错误')
    expect(alert.attributes('data-description')).toBe('忘记密码或没收到邀请链接？请联系管理员重置密码或重发邀请链接')
    expect(auth.isLoggedIn).toBe(false)
    expect(mocks.message.error).not.toHaveBeenCalled()
  })

  it('登录成功：没有错误提示', async () => {
    mocks.login.mockResolvedValueOnce({ token: 't', username: 'sunqi', role: 'MEMBER' })
    const { wrapper, auth } = await mountDialog()
    await submit(wrapper, 'sunqi', 'secret')
    expect(auth.isLoggedIn).toBe(true)
    expect(wrapper.find('[data-testid="login-error"]').exists()).toBe(false)
  })

  it('关掉再打开：上次的错误提示清掉', async () => {
    mocks.login.mockRejectedValueOnce(new Error('用户名或密码错误'))
    const { wrapper } = await mountDialog()
    await submit(wrapper, 'sunqi', 'wrong')
    expect(wrapper.find('[data-testid="login-error"]').exists()).toBe(true)

    await wrapper.setProps({ modelValue: false })
    await wrapper.setProps({ modelValue: true })
    expect(wrapper.find('[data-testid="login-error"]').exists()).toBe(false)
  })

  it('没填用户名或密码：提示补全，不发请求', async () => {
    const { wrapper } = await mountDialog()
    await submit(wrapper, 'sunqi', '')
    expect(mocks.message.warning).toHaveBeenCalledWith('请输入用户名和密码')
    expect(mocks.login).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="login-error"]').exists()).toBe(false)
  })
})
