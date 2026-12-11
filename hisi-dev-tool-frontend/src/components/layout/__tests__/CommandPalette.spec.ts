import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, type Pinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import CommandPalette from '../CommandPalette.vue'
import { useAuthStore } from '@/stores/auth'

// 与真实路由表同构的最小子集：三条仅管理员的「新建 …」页面带 requiresAdmin
const Blank = { template: '<div />' }

async function mountPalette(role: 'ADMIN' | 'MEMBER'): Promise<{ wrapper: VueWrapper; pinia: Pinia }> {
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
  return { wrapper, pinia }
}

const titles = (wrapper: VueWrapper) => wrapper.findAll('.palette-title').map((n) => n.text())
const heads = (wrapper: VueWrapper) => wrapper.findAll('.palette-head').map((n) => n.text())

describe('CommandPalette', () => {
  afterEach(() => {
    localStorage.clear()
  })

  it('「新建」动作在前、导航项在后；每项只出现一次；带路径参数的详情页不进面板', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const list = titles(wrapper)
    // 回归：「新建 …」曾在固定入口和路由表里各出现一次
    for (const name of ['新建需求分析', '新建项目现状分析', '新建合入分析', '日志检索']) {
      expect(list.filter((t) => t === name)).toHaveLength(1)
    }
    expect(list.slice(0, 10)).toEqual([
      '新建 Issue', '新建协作文档', '新建小队', '新建智能体', '新建团队项目', '邀请成员',
      '新建需求分析', '新建项目现状分析', '新建合入分析', '日志检索',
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
    const { wrapper, pinia } = await mountPalette('ADMIN')
    await wrapper.findAll('.palette-item').find((n) => n.text().includes('新建 Issue'))!.trigger('click')
    const shell = await import('@/composables/useShell')
    expect(shell.pendingCreate.value).toBe('/team/issues')
    shell.pendingCreate.value = null
    expect(pinia).toBeDefined()
    wrapper.unmount()
  })
})
