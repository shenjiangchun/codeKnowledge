import { setActivePinia, createPinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick } from 'vue'
import { useTeamStore } from '../team'
import { useAuthStore } from '../auth'
import { teamApi, type TeamMember, type TeamProject } from '@/api/team'

vi.mock('@/api/team', () => ({
  teamApi: {
    listProjects: vi.fn(),
    myMembership: vi.fn(),
    listMyMemberships: vi.fn(),
  },
}))

const KEY = 'hisi-team-project'
const project = (id: string): TeamProject => ({ id, name: id, createdBy: 'root', visibility: 'PRIVATE' })
const member = (projectId: string, role: 'LEAD' | 'MEMBER', status: 'APPROVED' | 'PENDING'): TeamMember =>
  ({ id: 1, projectId, userId: 7, username: 'alice', role, status, createdAt: 0 })

function deferred<T>() {
  let resolve!: (v: T) => void
  const promise = new Promise<T>(r => { resolve = r })
  return { promise, resolve }
}

function login(as: 'MEMBER' | 'ADMIN' = 'MEMBER') {
  const auth = useAuthStore()
  auth.token = 't'
  auth.username = 'alice'
  auth.role = as
}

describe('useTeamStore（全站共享的当前团队项目）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    vi.mocked(teamApi.listProjects).mockReset()
    vi.mocked(teamApi.myMembership).mockReset()
    vi.mocked(teamApi.myMembership).mockResolvedValue(null)
    vi.mocked(teamApi.listMyMemberships).mockReset()
    vi.mocked(teamApi.listMyMemberships).mockResolvedValue([])
  })

  it('没有记住的项目时：优先落到自己是已批准成员的项目，而不是第一个可见的', async () => {
    login()
    // 全员可见的项目排在最前：只按「第一个可见」会把新成员放进一个自己不属于的项目
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('team-open'), project('p1'), project('p2')])
    vi.mocked(teamApi.listMyMemberships).mockResolvedValue([
      member('p2', 'MEMBER', 'PENDING'), member('p1', 'MEMBER', 'APPROVED'),
    ])
    vi.mocked(teamApi.myMembership).mockResolvedValue(member('p1', 'MEMBER', 'APPROVED'))
    const s = useTeamStore()
    await s.load()
    await nextTick()
    await s.fetchMembership()
    expect(s.currentId).toBe('p1')
    expect(localStorage.getItem(KEY)).toBe('p1')
    expect(s.isMember).toBe(true)
  })

  it('记住的项目已经不可见时，回落到第一个可见项目并记住', async () => {
    login()
    localStorage.setItem(KEY, 'gone')
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('p1'), project('p2')])
    const s = useTeamStore()
    await s.load()
    expect(s.currentId).toBe('p1')
    expect(localStorage.getItem(KEY)).toBe('p1')
    expect(s.current?.id).toBe('p1')
  })

  it('管理权看成员身份：已批准的负责人才行；待审批的负责人不算成员', async () => {
    login()
    localStorage.setItem(KEY, 'p1')
    // 建 store 的那一下就会自动取一次身份：期望值要先放好，否则等到的是上一次的结果
    vi.mocked(teamApi.myMembership).mockResolvedValue(member('p1', 'LEAD', 'APPROVED'))
    const s = useTeamStore()
    await s.fetchMembership()
    expect(s.canManage).toBe(true)
    expect(s.isMember).toBe(true)

    vi.mocked(teamApi.myMembership).mockResolvedValue(member('p1', 'MEMBER', 'APPROVED'))
    await s.fetchMembership()
    expect(s.canManage).toBe(false)
    expect(s.isMember).toBe(true)

    vi.mocked(teamApi.myMembership).mockResolvedValue(member('p1', 'LEAD', 'PENDING'))
    await s.fetchMembership()
    expect(s.canManage).toBe(false)
    expect(s.isMember).toBe(false)
  })

  it('登录态就绪会自动取身份；随后清单加载不重复取（一次进页面只发一次）', async () => {
    localStorage.setItem(KEY, 'p1')
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('p1')])
    vi.mocked(teamApi.myMembership).mockResolvedValue(member('p1', 'MEMBER', 'APPROVED'))
    const s = useTeamStore() // 此时还没登录
    expect(teamApi.myMembership).not.toHaveBeenCalled()
    login()
    await nextTick()
    await s.load()
    expect(teamApi.myMembership).toHaveBeenCalledTimes(1)
    expect(s.isMember).toBe(true)
  })

  it('同一项目的身份请求在途时不重复发', async () => {
    login()
    localStorage.setItem(KEY, 'p1')
    const first = deferred<TeamMember | null>()
    vi.mocked(teamApi.myMembership).mockReturnValue(first.promise)
    const s = useTeamStore()
    const a = s.fetchMembership()
    const b = s.fetchMembership()
    expect(teamApi.myMembership).toHaveBeenCalledTimes(1)
    first.resolve(member('p1', 'MEMBER', 'APPROVED'))
    await Promise.all([a, b])
    expect(s.isMember).toBe(true)

    // 在途结束后再取：照常发请求（成员变动后要刷新身份）
    vi.mocked(teamApi.myMembership).mockResolvedValue(null)
    await s.fetchMembership()
    expect(teamApi.myMembership).toHaveBeenCalledTimes(2)
    expect(s.isMember).toBe(false)
  })

  it('取身份途中切了项目：旧项目的响应不再覆盖当前身份', async () => {
    login()
    localStorage.setItem(KEY, 'p1')
    const slow = deferred<TeamMember | null>()
    vi.mocked(teamApi.myMembership).mockImplementation(id => (id === 'p1' ? slow.promise : Promise.resolve(member('p2', 'MEMBER', 'APPROVED'))))
    const s = useTeamStore()
    const stale = s.fetchMembership()
    s.setCurrent('p2')
    await nextTick()
    await new Promise(r => setTimeout(r, 0))
    expect(s.isMember).toBe(true)
    expect(s.membership?.role).toBe('MEMBER')
    slow.resolve(member('p1', 'LEAD', 'APPROVED'))
    await stale
    expect(s.membership?.projectId).toBe('p2')
    expect(s.canManage).toBe(false)
  })

  it('切到别的项目又切回同一个：不等已经过时的那次身份请求，重新取一次', async () => {
    login()
    localStorage.setItem(KEY, 'p1')
    const slow = deferred<TeamMember | null>()
    let p1Calls = 0
    vi.mocked(teamApi.myMembership).mockImplementation((id) => {
      // p1 的第一次请求很慢；之后每次（含切回来那次）立刻返回普通成员
      if (id === 'p1' && ++p1Calls === 1) return slow.promise
      return Promise.resolve(member(id, 'MEMBER', 'APPROVED'))
    })
    const s = useTeamStore() // p1 的第一次身份请求在途
    s.setCurrent('p2')
    await new Promise(r => setTimeout(r, 0))
    s.setCurrent('p1') // 切回 p1：第一次的响应回来会被丢弃，所以不能再等它，要重新发
    await new Promise(r => setTimeout(r, 0))
    expect(teamApi.myMembership).toHaveBeenCalledTimes(3)
    expect(s.isMember).toBe(true)
    expect(s.canManage).toBe(false)

    // 过时的那次（内容是「负责人」）这时才回来：不能把身份覆盖成负责人
    slow.resolve(member('p1', 'LEAD', 'APPROVED'))
    await new Promise(r => setTimeout(r, 0))
    expect(s.isMember).toBe(true)
    expect(s.canManage).toBe(false)
  })

  it('清单只拉一次；refresh 强制重拉、保持当前选择并重取身份', async () => {
    login()
    localStorage.setItem(KEY, 'p2')
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('p1'), project('p2')])
    const s = useTeamStore()
    await s.load()
    await s.load()
    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)
    await s.refresh()
    expect(teamApi.listProjects).toHaveBeenCalledTimes(2)
    expect(s.currentId).toBe('p2')
    expect(teamApi.myMembership).toHaveBeenCalledTimes(2)
  })
})

describe('useTeamStore 登录后拉团队项目清单（P18：不依赖侧栏切换器是否渲染）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    vi.mocked(teamApi.listProjects).mockReset()
    vi.mocked(teamApi.myMembership).mockReset()
    vi.mocked(teamApi.myMembership).mockResolvedValue(null)
    vi.mocked(teamApi.listMyMemberships).mockReset()
    vi.mocked(teamApi.listMyMemberships).mockResolvedValue([])
  })

  const settle = () => new Promise(r => setTimeout(r, 0))

  it('没登录时不拉；登录态一出现就拉清单（监听在 store 里，不需要任何组件去触发）', async () => {
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('p1')])
    useTeamStore() // 此时还没登录
    await settle()
    expect(teamApi.listProjects).not.toHaveBeenCalled()

    login()
    await settle()
    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)
    expect(useTeamStore().hasProjects).toBe(true)
  })

  it('带着登录态建 store 时立刻拉；load() 返回时「我在当前项目里的身份」也已落定', async () => {
    login()
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('team-open'), project('p1')])
    vi.mocked(teamApi.listMyMemberships).mockResolvedValue([member('p1', 'MEMBER', 'APPROVED')])
    vi.mocked(teamApi.myMembership).mockResolvedValue(member('p1', 'MEMBER', 'APPROVED'))
    const s = useTeamStore()
    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)
    // 页面拿 load() 的返回当「就绪」，紧接着就读 isMember：身份必须是已知的，不能还悬着
    await s.load()
    expect(s.currentId).toBe('p1')
    expect(s.isMember).toBe(true)
    // 清单加载和登录态就绪各触发一次身份请求：同一项目在途时不重复发
    expect(teamApi.myMembership).toHaveBeenCalledTimes(1)
  })

  it('退出登录清空清单；在途的旧清单响应回来后不写回来（换账号登录时不串数据）', async () => {
    login()
    const slow = deferred<TeamProject[]>()
    vi.mocked(teamApi.listProjects).mockReturnValue(slow.promise)
    const s = useTeamStore()
    expect(teamApi.listProjects).toHaveBeenCalledTimes(1)

    useAuthStore().logout()
    await nextTick()
    expect(s.loaded).toBe(false)
    expect(s.hasProjects).toBe(false)

    // 上一个登录态的清单这时才回来：必须被丢弃
    slow.resolve([project('secret-project')])
    await settle()
    expect(s.loaded).toBe(false)
    expect(s.projects).toEqual([])

    // 再登录（同一个 tick 内换账号的极端情况也覆盖）：重新拉一份，不复用被作废的那次
    vi.mocked(teamApi.listProjects).mockResolvedValue([project('p2')])
    login()
    await settle()
    expect(teamApi.listProjects).toHaveBeenCalledTimes(2)
    expect(s.hasProjects).toBe(true)
    expect(s.projects.map(p => p.id)).toEqual(['p2'])
  })

  it('清单接口同步就抛（没等到响应就走到收尾）：加载状态照常收尾，下一次还能正常拉', async () => {
    login()
    vi.mocked(teamApi.listProjects)
      .mockImplementationOnce(() => { throw new Error('同步出错') })
      .mockResolvedValue([project('p1')])
    const s = useTeamStore()
    await settle()
    // 收尾判断用的是「开跑之前就登记好的」那一次，所以这条路径上也认得出自己，不会卡在加载中
    expect(s.loading).toBe(false)
    expect(s.loaded).toBe(false)

    await s.load()
    expect(s.loaded).toBe(true)
    expect(s.hasProjects).toBe(true)
  })

  it('挑默认项目期间被强制刷新取代：旧的那次晚回来的结果不盖掉新的，当前项目不被改回旧的', async () => {
    login()
    // 第一次的清单只有 p1，而且挑默认项目那一步卡住不回
    vi.mocked(teamApi.listProjects)
      .mockResolvedValueOnce([project('p1')])
      .mockResolvedValueOnce([project('p2')])
    const slowPick = deferred<TeamMember[]>()
    vi.mocked(teamApi.listMyMemberships)
      .mockReturnValueOnce(slowPick.promise)
      .mockResolvedValue([])
    const s = useTeamStore()
    await settle()
    expect(s.loading).toBe(true)

    const refreshed = s.refresh() // 新的一次取代了卡住的那次
    await settle()
    expect(s.currentId).toBe('p2')
    expect(s.loading).toBe(false)

    // 卡住的那次这时才回来：它挑的是 p1（新清单里已经没有），不能再写进去
    slowPick.resolve([member('p1', 'MEMBER', 'APPROVED')])
    await settle()
    await refreshed
    expect(s.currentId).toBe('p2')
    expect(s.projects.map(p => p.id)).toEqual(['p2'])
    expect(localStorage.getItem(KEY)).toBe('p2')
  })
})
