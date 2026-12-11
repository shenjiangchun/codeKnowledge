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
