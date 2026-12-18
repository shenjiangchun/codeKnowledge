import { afterEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, type Pinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import CommandPalette from '../CommandPalette.vue'
import { useAuthStore } from '@/stores/auth'
import { pendingCreate } from '@/composables/useShell'

// 与真实路由表同构的最小子集：三条仅管理员的「新建 …」页面带 requiresAdmin
const Blank = { template: '<div />' }

async function mountPalette(role: 'ADMIN' | 'MEMBER'): Promise<{ wrapper: VueWrapper; pinia: Pinia; router: Router }> {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/workbench', component: Blank, meta: { title: '清零工作台' } },
      { path: '/log-analysis', component: Blank, meta: { title: '日志分析' } },
      { path: '/ram/new', component: Blank, meta: { title: '新建需求分析', requiresAdmin: true } },
      { path: '/ram/status/new', component: Blank, meta: { title: '新建项目现状分析', requiresAdmin: true } },
      { path: '/merge-analysis/new', component: Blank, meta: { title: '新建合入分析', requiresAdmin: true } },
      { path: '/admin/users', component: Blank, meta: { title: '成员账号', requiresAdmin: true } },
      { path: '/ram/draft/:sid', component: Blank, meta: { title: '需求分析草稿' } },
      { path: '/:pathMatch(.*)*', component: Blank },
    ],
  })
  router.push('/workbench')
  await router.isReady()
  const pinia = createPinia()
  useAuthStore(pinia).role = role
  const wrapper = mount(CommandPalette, {
    props: { modelValue: true },
    global: { plugins: [router, pinia], stubs: { teleport: true } },
  })
  await router.isReady()
  return { wrapper, pinia, router }
}

const titles = (wrapper: VueWrapper) => wrapper.findAll('.palette-title').map((n) => n.text())
const heads = (wrapper: VueWrapper) => wrapper.findAll('.palette-head').map((n) => n.text())
const items = (wrapper: VueWrapper) => wrapper.findAll('.palette-item')
const titleOf = (wrapper: VueWrapper, index: number) => wrapper.findAll('.palette-title')[index]!.text()
/** 当前高亮的项在列表里的序号 */
const activeIndexOf = (wrapper: VueWrapper) => items(wrapper).findIndex((n) => n.classes('active'))

describe('CommandPalette', () => {
  afterEach(() => {
    localStorage.clear()
    pendingCreate.value = null
  })

  it('「新建」动作在前、导航项在后；每项只出现一次；带路径参数的详情页不进面板', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const list = titles(wrapper)
    // 回归：「新建 …」曾在固定入口和路由表里各出现一次
    for (const name of ['新建需求分析', '新建项目现状分析', '新建合入分析', '日志分析']) {
      expect(list.filter((t) => t === name)).toHaveLength(1)
    }
    expect(list.slice(0, 9)).toEqual([
      '新建 Issue', '新建协作文档', '新建小队', '新建智能体', '新建团队项目', '邀请成员',
      '新建需求分析', '新建项目现状分析', '新建合入分析',
    ])
    expect(new Set(list).size).toBe(list.length)
    expect(list).not.toContain('需求分析草稿')
    wrapper.unmount()
  })

  it('无关键字时按分组分段（新建 / 首页 / 协作 …），与侧栏同一套分组', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    expect(heads(wrapper)).toEqual([
      '新建', '首页', '协作', '智能体与自动化', '技术债', '项目洞察', '问题诊断', '变更评估', '知识与技能', '管理后台',
    ])
    wrapper.unmount()
  })

  it('成员：仅管理员的动作与页面都不出现；成员级的「新建 Issue」保留', async () => {
    const { wrapper } = await mountPalette('MEMBER')
    const list = titles(wrapper)
    for (const adminOnly of [
      '新建需求分析', '新建项目现状分析', '新建合入分析', '新建团队项目', '邀请成员',
      '成员账号', '席位配额', '工作区', '插件', 'Webhook', '用量看板', '系统设置', '定时自动化',
    ]) {
      expect(list).not.toContain(adminOnly)
    }
    expect(list).toContain('新建 Issue')
    expect(list).toContain('清零工作台')
    expect(heads(wrapper)).not.toContain('管理后台')
    wrapper.unmount()
  })

  it('「?new=1」的入口把请求交给目标页（pendingCreate），URL 不带查询参数', async () => {
    const { wrapper, pinia, router } = await mountPalette('ADMIN')
    const push = vi.spyOn(router, 'push').mockResolvedValue(undefined)
    await items(wrapper).find((n) => n.text().includes('新建 Issue'))!.trigger('click')
    expect(pendingCreate.value).toBe('/team/issues')
    expect(push).toHaveBeenCalledWith('/team/issues')
    expect(push).toHaveBeenCalledTimes(1)
    expect(pinia).toBeDefined()
    push.mockRestore()
    wrapper.unmount()
  })

  it('叫法统一：面板里只用约定的名字，悬停提示里不露英文别名', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const list = titles(wrapper)
    // 同一个功能过去的几个名字：Agent 会话 / 诊断报告 / 任务会话 / 日志检索 / 运行托盘
    for (const legacy of ['Agent 会话', '诊断报告', '任务会话', '日志检索', '运行托盘', '项目现状']) {
      expect(list).not.toContain(legacy)
    }
    for (const agreed of ['会话', '任务', '日志分析', '代码图谱', '项目现状分析', '智能体']) {
      expect(list).toContain(agreed)
    }
    for (const node of items(wrapper)) {
      expect(node.attributes('title') ?? '').not.toMatch(/agent|task/i)
    }
    wrapper.unmount()
  })

  it('改过名的页面照旧名字也搜得到（别名只用来匹配，不展示）；空格分开的几个词都要命中', async () => {
    const { wrapper } = await mountPalette('MEMBER')
    const input = wrapper.find('input')
    await input.setValue('日志检索')
    expect(titles(wrapper)).toContain('日志分析')
    await input.setValue('agent')
    expect(titles(wrapper)).toContain('新建智能体')
    await input.setValue('Agent 会话')
    expect(titles(wrapper)).toEqual(['会话'])
    await input.setValue('任务会话')
    expect(titles(wrapper)).toEqual(['任务'])
    await input.setValue('知识图谱')
    expect(titles(wrapper)).toContain('代码图谱')
    await input.setValue('项目现状')
    expect(titles(wrapper)).toContain('项目现状分析')
    wrapper.unmount()
  })
})

/**
 * 高亮归谁管（回归：选中项跟着鼠标走）。
 * mouseenter 的问题：列表重排（输入关键字）或滚动（↑↓ 把选中项滚进可视区）时指针没动，
 * 底下却换了一项，照样触发 mouseenter，键盘选中的那一项就被「停在那儿的鼠标」抢走。
 */
describe('CommandPalette 高亮：鼠标真的动了才跟鼠标，按过键盘以键盘为准', () => {
  afterEach(() => {
    localStorage.clear()
    pendingCreate.value = null
  })

  const move = (node: { trigger: (e: string, o?: object) => Promise<void> }, x: number, y: number) =>
    node.trigger('mousemove', { clientX: x, clientY: y })
  /** 指针没动、底下的项换了：浏览器会补发 mouseenter / mousemove，坐标和上次一样 */
  const parkOn = async (node: { element: Element; trigger: (e: string, o?: object) => Promise<void> }, x: number, y: number) => {
    node.element.dispatchEvent(new MouseEvent('mouseenter', { bubbles: false, clientX: x, clientY: y }))
    await move(node, x, y)
  }

  it('面板刚弹出来时指针底下就压着一项（指针没动）：不高亮它', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    expect(activeIndexOf(wrapper)).toBe(0)
    await parkOn(items(wrapper)[2]!, 300, 300)
    await parkOn(items(wrapper)[4]!, 300, 300)
    expect(activeIndexOf(wrapper)).toBe(0)
    wrapper.unmount()
  })

  it('鼠标真的挪到某一项上：按指针所在的项高亮', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    await move(items(wrapper)[3]!, 100, 200) // 第一帧只记位置
    expect(activeIndexOf(wrapper)).toBe(0)
    await move(items(wrapper)[3]!, 118, 204) // 真的挪了
    expect(activeIndexOf(wrapper)).toBe(3)
    wrapper.unmount()
  })

  it('鼠标只抖了一两像素：不算移动，不改高亮', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    await move(items(wrapper)[3]!, 100, 200)
    await move(items(wrapper)[5]!, 102, 201)
    expect(activeIndexOf(wrapper)).toBe(0)
    wrapper.unmount()
  })

  it('按过 ↑↓ 之后以键盘为准：列表在静止的指针下滚动，高亮不跑；回车打开的是键盘选中的那一项', async () => {
    const { wrapper, router } = await mountPalette('ADMIN')
    const push = vi.spyOn(router, 'push').mockResolvedValue(undefined)
    const input = wrapper.find('input')

    // 鼠标先真的停到第 2 项上
    await move(items(wrapper)[2]!, 300, 300)
    await move(items(wrapper)[2]!, 320, 300)
    expect(activeIndexOf(wrapper)).toBe(2)

    // 用键盘往下走两项
    await input.trigger('keydown', { key: 'ArrowDown' })
    await input.trigger('keydown', { key: 'ArrowDown' })
    expect(activeIndexOf(wrapper)).toBe(4)
    expect(titleOf(wrapper, 4)).toBe('新建团队项目')

    // 列表滚动了：别的项滚到指针底下，浏览器补发鼠标事件（坐标没变）
    await parkOn(items(wrapper)[1]!, 320, 300)
    expect(activeIndexOf(wrapper)).toBe(4)
    await parkOn(items(wrapper)[7]!, 320, 300)
    expect(activeIndexOf(wrapper)).toBe(4)

    await input.trigger('keydown', { key: 'Enter' })
    expect(push).toHaveBeenCalledWith('/admin/projects')
    expect(push).toHaveBeenCalledTimes(1)
    expect(pendingCreate.value).toBe('/admin/projects')

    push.mockRestore()
    wrapper.unmount()
  })

  it('输入关键字让列表重排（指针没动）：高亮也不跑', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const input = wrapper.find('input')
    await move(items(wrapper)[1]!, 300, 300)
    await move(items(wrapper)[1]!, 330, 300)
    expect(activeIndexOf(wrapper)).toBe(1)
    // 键盘收回了高亮（按一下 ↑ 回到第 0 项）
    await input.trigger('keydown', { key: 'ArrowUp' })
    expect(activeIndexOf(wrapper)).toBe(0)
    // 输入后列表变短，第 0 项「新建 Issue」正好在指针底下
    await input.setValue('新建 I')
    await parkOn(items(wrapper)[0]!, 330, 300)
    expect(titles(wrapper)).toEqual(['新建 Issue'])
    expect(activeIndexOf(wrapper)).toBe(0)
    wrapper.unmount()
  })

  it('键盘用完之后鼠标再真的挪开：重新由鼠标接管', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const input = wrapper.find('input')
    await move(items(wrapper)[2]!, 300, 300)
    await input.trigger('keydown', { key: 'ArrowDown' })
    expect(activeIndexOf(wrapper)).toBe(1)
    await move(items(wrapper)[6]!, 480, 300) // 挪了 180px：算
    expect(activeIndexOf(wrapper)).toBe(6)
    wrapper.unmount()
  })

  it('↑↓ 把选中项滚进可视区（滚动的过程中高亮不会被指针抢走，见上一条）', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const scrollIntoView = vi.fn()
    const proto = HTMLElement.prototype as { scrollIntoView?: unknown }
    const original = proto.scrollIntoView
    proto.scrollIntoView = scrollIntoView // happy-dom 没有这个方法：补一个只记录调用的
    try {
      const input = wrapper.find('input')
      await input.trigger('keydown', { key: 'ArrowDown' })
      await nextTick()
      expect(scrollIntoView).toHaveBeenCalledTimes(1)
      expect(scrollIntoView).toHaveBeenLastCalledWith({ block: 'nearest' })
      const scrolled = scrollIntoView.mock.instances[0] as HTMLElement
      expect(scrolled.classList.contains('palette-item')).toBe(true)
      expect(scrolled.classList.contains('active')).toBe(true)
      await input.trigger('keydown', { key: 'ArrowUp' })
      await nextTick()
      await input.trigger('keydown', { key: 'ArrowUp' }) // 已经是第一项：不再滚
      await nextTick()
      expect(scrollIntoView).toHaveBeenCalledTimes(2)
      expect(activeIndexOf(wrapper)).toBe(0)
    } finally {
      if (original === undefined) delete proto.scrollIntoView
      else proto.scrollIntoView = original
    }
    wrapper.unmount()
  })
})
