import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    scanGitRepos: vi.fn(),
    listRemoteProjects: vi.fn(),
    listTeamProjects: vi.fn(),
    getGroups: vi.fn(),
  },
}))
vi.mock('@/api/project', () => ({ projectApi: { scanGitRepos: mocks.scanGitRepos } }))
vi.mock('@/api/remote-project', () => ({ listRemoteProjects: mocks.listRemoteProjects }))
// 扫描时还会顺手拿团队项目登记的代码目录（动态 import）：不替掉的话这一路要多等几个 tick，首屏断言等不到
vi.mock('@/api/team', () => ({ teamApi: { listProjects: mocks.listTeamProjects } }))
vi.mock('@/api/projectNameGroup', () => ({ projectNameGroupApi: { getGroups: mocks.getGroups } }))
// 请求层只要「订阅保存配置」这一个导出；不替掉的话每条用例都要重新加载一遍 element-plus
vi.mock('@/utils/request', () => ({ onServerConfigSaved: () => () => {} }))

/** 抽屉的替身：打开时把内容渲染在原地（真的 el-drawer 会传送到 body） */
const DrawerStub = defineComponent({
  props: { modelValue: Boolean, size: [String, Number] },
  setup: (props, { slots }) => () => (props.modelValue
    ? h('aside', { class: 'drawer-stub', 'data-size': String(props.size) }, slots.default?.())
    : null),
})
const ButtonStub = defineComponent({
  props: { disabled: Boolean },
  emits: ['click'],
  setup: (props, { slots, emit }) => () => h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.()),
})
const IconStub = defineComponent({
  setup: (_props, { slots }) => () => h('i', { class: 'icon-stub' }, slots.default?.()),
})

const REPOS = [
  { name: 'order-service', path: '/repos/order-service' },
  { name: 'user-service', path: '/repos/user-service' },
]
const GROUPS = [{ groupName: '订单', groupPattern: 'order', projectNames: ['order-service'] }]

/**
 * P33 回归：以前每开一次抽屉都重扫全部仓库（约 15 秒），整块挡住。
 * 缓存在模块里（关了抽屉也还在），所以每条用例重新导入一次，拿到一份干净的缓存。
 */
async function mountDrawer() {
  mocks.scanGitRepos.mockReset().mockResolvedValue(REPOS)
    mocks.listRemoteProjects.mockReset().mockResolvedValue([])
    mocks.listTeamProjects.mockReset().mockResolvedValue([])
  mocks.getGroups.mockReset().mockResolvedValue(GROUPS)
  vi.resetModules()
  const { default: Drawer } = await import('../ProjectSwitchDrawer.vue')
  const { projectScanCache } = await import('../projectScanCache')
  setActivePinia(createPinia())
  const wrapper = mount(Drawer, {
    props: { modelValue: false },
    // 用 components 而不是 stubs 注册替身：模板里的 el-* 是全局组件，测试里没装 Element Plus，
    // 不注册的话它们会被当成普通元素渲染，stubs 不会生效
    global: { components: { 'el-drawer': DrawerStub, 'el-button': ButtonStub, 'el-icon': IconStub } },
  })
  await flushPromises()
  const { useAppStore } = await import('@/stores/app')
  return { wrapper, cache: projectScanCache, appStore: useAppStore() }
}

/** 打开抽屉，只等一拍：模拟「抽屉一打开，使用者立刻看到的东西」 */
async function open(wrapper: VueWrapper) {
  await wrapper.setProps({ modelValue: true })
  await nextTick()
}

const itemNames = (wrapper: VueWrapper) => wrapper.findAll('.proj-name').map(n => n.text())
const statusText = (wrapper: VueWrapper) => wrapper.get('[data-testid="project-scan-status"]').text()

describe('ProjectSwitchDrawer：扫描结果带缓存', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('第一次打开：扫一次后显示清单和分组；抽屉宽度跟着屏幕宽走', async () => {
    const { wrapper } = await mountDrawer()
    expect(mocks.scanGitRepos).not.toHaveBeenCalled() // 没打开不扫

    await open(wrapper)
    expect(statusText(wrapper)).toContain('正在扫描')
    await flushPromises()
    expect(mocks.scanGitRepos).toHaveBeenCalledTimes(1)
    expect(itemNames(wrapper)).toEqual(['order-service', 'user-service'])
    expect(wrapper.find('.proj-gname').text()).toBe('订单')
    expect(statusText(wrapper)).toContain('上次扫描')
    // 390 宽的手机上 440px 的抽屉会出屏
    expect(wrapper.get('aside').attributes('data-size')).toBe('min(440px, 100vw - 32px)')
  })

  it('关了马上再开：不重扫，一打开就能看到上次的清单', async () => {
    const { wrapper } = await mountDrawer()
    await open(wrapper)
    await flushPromises()
    await wrapper.setProps({ modelValue: false })

    await open(wrapper) // 还没等任何请求
    expect(itemNames(wrapper)).toEqual(['order-service', 'user-service'])
    expect(statusText(wrapper)).not.toContain('正在扫描')

    await flushPromises()
    expect(mocks.scanGitRepos).toHaveBeenCalledTimes(1)
  })

  it('点「重新扫描」：后台重扫，旧清单还在、还能勾选，只有一行「正在刷新」，没有整块遮罩', async () => {
    const { wrapper, appStore } = await mountDrawer()
    await open(wrapper)
    await flushPromises()

    let finishScan!: (v: unknown) => void
    mocks.scanGitRepos.mockImplementationOnce(() => new Promise(resolve => { finishScan = resolve }))
    await wrapper.get('[data-testid="project-rescan"]').trigger('click')
    await nextTick()

    expect(mocks.scanGitRepos).toHaveBeenCalledTimes(2)
    expect(statusText(wrapper)).toContain('正在刷新')
    expect(wrapper.find('.el-loading-mask').exists()).toBe(false)
    expect(itemNames(wrapper)).toEqual(['order-service', 'user-service'])
    // 正在刷新：清单照常可以勾
    await wrapper.findAll('.proj-item input')[1]!.setValue(true)
    expect(appStore.selectedProjects.map(p => p.name)).toEqual(['user-service'])

    finishScan([{ name: 'pay-service', path: '/repos/pay-service' }])
    await flushPromises()
    expect(statusText(wrapper)).not.toContain('正在刷新')
    expect(itemNames(wrapper)).toEqual(['pay-service'])
  })

  it('第一次扫描失败：说明情况；点「重新扫描」后成功显示', async () => {
    const { wrapper } = await mountDrawer()
    mocks.scanGitRepos.mockRejectedValueOnce(new Error('目录不存在'))
    await open(wrapper)
    await flushPromises()
    expect(wrapper.get('[data-testid="project-scan-failed"]').text()).toContain('没有成功')
    expect(wrapper.get('[data-testid="project-rescan"]').attributes('disabled')).toBeUndefined()

    await wrapper.get('[data-testid="project-rescan"]').trigger('click')
    await flushPromises()
    expect(mocks.scanGitRepos).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="project-scan-failed"]').exists()).toBe(false)
    expect(itemNames(wrapper)).toEqual(['order-service', 'user-service'])
  })
})
