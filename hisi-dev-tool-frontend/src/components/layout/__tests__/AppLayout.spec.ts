import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import ElementPlus from 'element-plus'
import AppLayout from '../AppLayout.vue'
import { authApi } from '@/api/auth'
import { teamApi, type TeamProject } from '@/api/team'
import { useAuthStore } from '@/stores/auth'
import { useTeamStore } from '@/stores/team'

vi.mock('@/api/auth', () => ({
  authApi: { me: vi.fn(), login: vi.fn(), inviteInfo: vi.fn(), activate: vi.fn() },
}))
vi.mock('@/api/inbox', () => ({
  inboxApi: { unreadCount: vi.fn().mockResolvedValue({ unread: 0 }), list: vi.fn(), markRead: vi.fn() },
}))
vi.mock('@/api/center', () => ({
  pendingItems: vi.fn().mockResolvedValue([]),
  runningItems: vi.fn().mockResolvedValue([]),
}))
vi.mock('@/api/team', () => ({
  teamApi: {
    listProjects: vi.fn(),
    myMembership: vi.fn().mockResolvedValue(null),
    listMyMemberships: vi.fn().mockResolvedValue([]),
  },
}))

/** 团队项目清单的夹具：按 TeamProject 的字段写（可见性是字面量类型，不是任意字符串） */
const PROJECTS: TeamProject[] = [
  { id: 'p1', name: '周报助手', visibility: 'PRIVATE', createdBy: 'root' },
]

/** 模拟窗口宽度：query 含 1024 的一律当作「窄窗口」（侧栏据此折叠成图标轨） */
function stubMatchMedia(narrow: boolean) {
  vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => ({
    matches: narrow && query.includes('1024'),
    media: query,
    onchange: null,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
    addListener: vi.fn(),
    removeListener: vi.fn(),
    dispatchEvent: vi.fn(),
  }) as unknown as MediaQueryList)
}

async function mountLayout(narrow: boolean) {
  stubMatchMedia(narrow)
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/:pathMatch(.*)*', component: { template: '<div class="page" />' } }],
  })
  await router.push('/home')
  await router.isReady()
  const pinia = createPinia()
  setActivePinia(pinia)
  const wrapper = mount(AppLayout, { global: { plugins: [router, pinia, ElementPlus] } })
  await flushPromises()
  return wrapper
}

/**
 * P18 回归：登录后拉团队项目清单的监听原来写在侧栏的切换器里，而窗口 ≤1024px 时侧栏折叠成
 * 图标轨、切换器不渲染，登录后没人拉清单，首页显示「还没有加入团队项目」。
 * 这里直接挂布局根（外壳），不挂任何页面：清单的去拉只跟登录态有关，跟侧栏是否折叠无关。
 */
describe('AppLayout：登录后拉团队项目清单不依赖侧栏是否折叠', () => {
  let wrapper: VueWrapper | null = null

  beforeEach(() => {
    localStorage.clear()
    vi.mocked(teamApi.listProjects).mockReset()
    vi.mocked(teamApi.listProjects).mockResolvedValue(PROJECTS)
    vi.mocked(teamApi.myMembership).mockReset()
    vi.mocked(teamApi.myMembership).mockResolvedValue(null)
    vi.mocked(authApi.me).mockReset()
    vi.mocked(authApi.login).mockReset()
    vi.mocked(authApi.login).mockResolvedValue({ token: 'test-token', username: 'alice', role: 'MEMBER' })
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    vi.restoreAllMocks()
  })

  it('窄窗口：侧栏是折叠的图标轨（切换器不渲染），未登录不拉清单，登录后照样去拉', async () => {
    wrapper = await mountLayout(true)
    const sidebar = wrapper.find('aside.app-sidebar')
    // 前提成立：这个窗口宽度下侧栏确实是收起的，切换器确实不在
    expect(sidebar.classes()).toContain('collapsed')
    expect(wrapper.find('[data-testid="team-project-switch"]').exists()).toBe(false)
    expect(useAuthStore().isLoggedIn).toBe(false)
    expect(teamApi.listProjects).not.toHaveBeenCalled()

    await useAuthStore().login('alice', 'not-a-real-password')
    await flushPromises()

    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)
    const team = useTeamStore()
    expect(team.hasProjects).toBe(true)
    expect(team.currentId).toBe('p1')
    // 侧栏此时仍然是折叠的（没有为了拉清单把它展开）
    expect(sidebar.classes()).toContain('collapsed')
  })

  it('宽窗口（对照）：侧栏展开、切换器在；登录后清单也只拉一次，不因为切换器和布局根都在而重复', async () => {
    wrapper = await mountLayout(false)
    expect(wrapper.find('aside.app-sidebar').classes()).not.toContain('collapsed')
    expect(wrapper.find('[data-testid="team-project-switch"]').exists()).toBe(true)
    expect(teamApi.listProjects).not.toHaveBeenCalled()

    await useAuthStore().login('alice', 'not-a-real-password')
    await flushPromises()

    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)
    expect(useTeamStore().hasProjects).toBe(true)
  })

  it('带着上次登录的凭据刷新：登录态校验通过（authStore.init）后清单自动去拉', async () => {
    localStorage.setItem('hisi-token', 'test-token')
    vi.mocked(authApi.me).mockResolvedValue({ username: 'alice', role: 'MEMBER' })
    wrapper = await mountLayout(true)
    expect(useAuthStore().isLoggedIn).toBe(true)
    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)
    expect(useTeamStore().currentId).toBe('p1')
  })
})
