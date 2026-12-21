import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises, mount, RouterLinkStub, type VueWrapper } from '@vue/test-utils'
// 静态导入：vi.mock 会被提升到它前面，替身 store 在组件第一次被导入时造好
import WorkbenchView from '../WorkbenchView.vue'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    load: vi.fn(), applyRun: vi.fn(), sync: vi.fn(), restore: vi.fn(),
    autofix: vi.fn(), autofixBatch: vi.fn(), replace: vi.fn(),
    /** 替身 store 的状态（ref），用例里直接改 */
    state: null as any,
    /** 替身路由：深链用例在挂载前往 query 里放 itemId，replace 时清掉（和真的路由一样） */
    route: { query: {} as Record<string, string>, path: '/workbench' },
  },
}))
vi.mock('vue-router', () => ({
  useRoute: () => mocks.route,
  useRouter: () => ({ replace: mocks.replace }),
}))
vi.mock('@/api/workbench', () => ({
  workbenchApi: { sync: mocks.sync, restore: mocks.restore, autofix: mocks.autofix, autofixBatch: mocks.autofixBatch },
}))
vi.mock('@/stores/auth', () => ({ useAuthStore: () => ({ isAdmin: true }) }))
vi.mock('@/stores/workbench', async () => {
  const { reactive, ref } = await import('vue')
  // 组件里写的是 store.items / store.summary（pinia 的 store 会把 ref 解开）：用 reactive 包一层，取值和赋值都像真的 store
  const state = reactive({
    summary: ref({ total: '1', open: '0', done: '1', failed: '0', ignored: '0', vanished: '0' }),
    items: ref<any[]>([]),
    runs: ref<any[]>([]),
    pendingHandoff: null as { itemId: number; autofix: boolean } | null,
    load: mocks.load,
    applyRun: mocks.applyRun,
    // 和真的 store 一样：转存每次换一个新对象（组件里有 watch 盯着它），消费时取走并清空
    setPendingHandoff: vi.fn((itemId: number, autofix = false) => { state.pendingHandoff = { itemId, autofix } }),
    consumePendingHandoff: () => {
      const handoff = state.pendingHandoff
      state.pendingHandoff = null
      return handoff
    },
  })
  mocks.state = state
  return { useWorkbenchStore: () => state }
})

/** 抽屉的替身：打开时把内容渲染在原地（真的 el-drawer 会传送到 body） */
const DrawerStub = defineComponent({
  props: { modelValue: Boolean },
  setup: (props, { slots }) => () => (props.modelValue
    ? h('aside', { class: 'drawer-stub' }, slots.default?.())
    : null),
})
const ButtonStub = defineComponent({
  props: { disabled: Boolean },
  emits: ['click'],
  setup: (props, { slots, emit }) => () => h('button', { disabled: props.disabled, onClick: () => emit('click') }, slots.default?.()),
})
const InputStub = defineComponent({ setup: () => () => h('input') })

const DONE_ITEM = {
  id: 46896, itemKey: 'arch:rule:/p:abc', projectPath: 'C:/tmp/hisi_kb/ux_study/p6-project',
  title: '方法级热点（复杂度 7）', location: 'com.hisi.booking.RoomService#create', severity: 'P2',
  source: 'arch_rule', status: 'DONE', currentRunId: 25, occurrenceCount: 1, lastSeenAt: 0, trend: [],
}

async function mountView() {
  mocks.load.mockReset().mockResolvedValue(undefined)
  mocks.state.summary = { total: '1', open: '0', done: '1', failed: '0', ignored: '0', vanished: '0' }
  mocks.state.items = [DONE_ITEM]
  mocks.state.runs = []
  const wrapper = mount(WorkbenchView, {
    // 模板里的 el-* 是全局组件，测试里没装 Element Plus：用 components 注册替身；子组件只留壳
    global: {
      components: { 'el-drawer': DrawerStub, 'el-button': ButtonStub, 'el-input': InputStub, RouterLink: RouterLinkStub },
      directives: { write: {} },
      stubs: { ItemDetail: true, RunMonitor: true, SparkLine: true },
    },
  })
  await flushPromises()
  return wrapper
}

describe('工作台：从待办详情打开运行监视器', () => {
  let wrapper: VueWrapper | undefined
  afterEach(() => { wrapper?.unmount() })

  it('先收起详情抽屉，再打开这次运行的监视器', async () => {
    wrapper = await mountView()
    await wrapper.get('.c-title').trigger('click')
    expect(wrapper.find('.drawer-stub').exists()).toBe(true)
    const detail = wrapper.findComponent({ name: 'ItemDetail' })
    expect(detail.exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'RunMonitor' }).exists()).toBe(false)

    // 「查看修复记录」：详情里发出 monitor
    detail.vm.$emit('monitor')
    await nextTick()

    // 抽屉浮在监视器上方，不收起会盖住右半边（2026-12-20 走查）
    expect(wrapper.find('.drawer-stub').exists()).toBe(false)
    const monitor = wrapper.findComponent({ name: 'RunMonitor' })
    expect(monitor.exists()).toBe(true)
    expect(monitor.props('runId')).toBe(25)
  })

  it('从行内「记录」打开监视器：不经过抽屉', async () => {
    wrapper = await mountView()
    const record = wrapper.findAll('tbody tr button').find(b => b.text() === '记录')
    expect(record).toBeTruthy()
    await record!.trigger('click')
    expect(wrapper.find('.drawer-stub').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'RunMonitor' }).props('runId')).toBe(25)
  })

  it('关掉监视器后页面还在，抽屉保持收起', async () => {
    wrapper = await mountView()
    await wrapper.get('.c-title').trigger('click')
    wrapper.findComponent({ name: 'ItemDetail' }).vm.$emit('monitor')
    await nextTick()
    wrapper.findComponent({ name: 'RunMonitor' }).vm.$emit('close')
    await nextTick()
    expect(wrapper.findComponent({ name: 'RunMonitor' }).exists()).toBe(false)
    expect(wrapper.find('.drawer-stub').exists()).toBe(false)
  })
})

describe('工作台：带 ?itemId 的深链进入', () => {
  let wrapper: VueWrapper | undefined
  beforeEach(() => {
    mocks.route.query = { itemId: String(DONE_ITEM.id) }
    mocks.state.pendingHandoff = null
    // 真的路由替换是异步的：调用之后要过几拍 query 才清掉。替身也延后清，否则复现不了「watch 先于路由看到旧 query」
    mocks.replace.mockReset().mockImplementation(() => new Promise<void>(resolve => {
      setTimeout(() => { mocks.route.query = {}; resolve() }, 0)
    }))
  })
  afterEach(() => {
    wrapper?.unmount()
    mocks.route.query = {}
    mocks.state.pendingHandoff = null
  })

  it('转存衔接动作、替换路由，然后消费一次：不递归，直接打开这条待办的监视器', async () => {
    // 2026-12-21 真机：深链打开时转存会立刻触发盯着 pendingHandoff 的 watch，那一刻路由还没替换完，
    // watch 再进来走的还是转存分支——一层套一层，页面报 Maximum recursive updates exceeded
    wrapper = await mountView()
    // 等路由替换落地（替身延后清 query），组件再接着消费
    await new Promise(resolve => setTimeout(resolve, 20))
    await flushPromises()

    expect(mocks.state.setPendingHandoff).toHaveBeenCalledTimes(1)
    expect(mocks.state.setPendingHandoff).toHaveBeenCalledWith(DONE_ITEM.id, false)
    expect(mocks.replace).toHaveBeenCalledTimes(1)
    expect(mocks.replace).toHaveBeenCalledWith({ path: '/workbench' })
    expect(mocks.state.pendingHandoff).toBeNull()
    expect(wrapper.find('.drawer-stub').exists()).toBe(false)
    expect(wrapper.findComponent({ name: 'RunMonitor' }).props('runId')).toBe(25)
  })
})
