import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, type Pinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import CommandPalette from '../CommandPalette.vue'
import { useAuthStore } from '@/stores/auth'

// 与真实路由表同构的最小子集：三条「新建 …」页面既在固定入口里，也在路由表里
const Blank = { template: '<div />' }

async function mountPalette(role: 'ADMIN' | 'MEMBER'): Promise<{ wrapper: VueWrapper; pinia: Pinia }> {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/workbench', component: Blank, meta: { title: '工作台' } },
      { path: '/log-analysis', component: Blank, meta: { title: '日志分析' } },
      { path: '/ram/new', component: Blank, meta: { title: '新建需求分析', requiresAdmin: true } },
      { path: '/ram/status/new', component: Blank, meta: { title: '新建项目现状分析', requiresAdmin: true } },
      { path: '/merge-analysis/new', component: Blank, meta: { title: '新建合入分析', requiresAdmin: true } },
      { path: '/admin/users', component: Blank, meta: { title: '用户管理', requiresAdmin: true } },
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

describe('CommandPalette', () => {
  afterEach(() => {
    localStorage.clear()
  })

  it('固定入口与路由表里的同名页面只出现一次（回归：「新建 …」各出现两次）', async () => {
    const { wrapper } = await mountPalette('ADMIN')
    const list = titles(wrapper)
    expect(list.filter((t) => t === '新建需求分析')).toHaveLength(1)
    expect(list.filter((t) => t === '新建项目现状分析')).toHaveLength(1)
    expect(list.filter((t) => t === '新建合入分析')).toHaveLength(1)
    // 固定入口排在路由项前面；带路径参数的详情页不进面板
    expect(list.slice(0, 4)).toEqual(['新建需求分析', '新建项目现状分析', '新建合入分析', '日志检索'])
    expect(list).not.toContain('需求分析草稿')
    wrapper.unmount()
  })

  it('成员：仅管理员的页面与「新建 …」入口都不出现', async () => {
    const { wrapper } = await mountPalette('MEMBER')
    const list = titles(wrapper)
    expect(list.filter((t) => /^新建/.test(t))).toEqual([])
    expect(list).not.toContain('用户管理')
    expect(list).toContain('工作台')
    wrapper.unmount()
  })
})
