import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('@/api/auth', () => ({
  authApi: { login: vi.fn(), me: vi.fn(), activate: vi.fn(), inviteInfo: vi.fn() },
}))
vi.mock('@/api/user', () => ({
  userApi: { renameSelf: vi.fn() },
}))

import { authApi } from '@/api/auth'
import { userApi } from '@/api/user'
import { useAuthStore } from '../auth'

const login = vi.mocked(authApi.login)
const me = vi.mocked(authApi.me)
const activate = vi.mocked(authApi.activate)
const renameSelf = vi.mocked(userApi.renameSelf)

/** 新开一个 pinia；token 是进页面时 localStorage 里已有的登录态 */
function store(token?: string) {
  setActivePinia(createPinia())
  localStorage.clear()
  if (token) localStorage.setItem('hisi-token', token)
  return useAuthStore()
}

describe('auth store：姓名只用来显示', () => {
  beforeEach(() => vi.clearAllMocks())

  it('登录后带上姓名；称呼用姓名，身份看用户名和角色', async () => {
    login.mockResolvedValueOnce({ token: 't', username: 'zhaolei', role: 'MEMBER', displayName: '赵雷' })
    const s = store()
    await s.login('zhaolei', 'x')
    expect(s.displayName).toBe('赵雷')
    expect(s.displayNameOrUsername).toBe('赵雷')
    expect(s.username).toBe('zhaolei')
    expect(s.isAdmin).toBe(false)
    expect(localStorage.getItem('hisi-token')).toBe('t')
  })

  it('没填姓名（空串 / 没有这个字段）时称呼退回用户名', async () => {
    login.mockResolvedValueOnce({ token: 't', username: 'chenchen', role: 'ADMIN', displayName: '' })
    const s = store()
    await s.login('chenchen', 'x')
    expect(s.displayName).toBe('')
    expect(s.displayNameOrUsername).toBe('chenchen')
    expect(s.isAdmin).toBe(true)
  })

  it('刷新页面：init 从 /auth/me 取回姓名', async () => {
    me.mockResolvedValueOnce({ username: 'sunqi', role: 'MEMBER', displayName: '孙琦' })
    const s = store('t')
    await s.init()
    expect(s.displayNameOrUsername).toBe('孙琦')
    expect(s.isLoggedIn).toBe(true)
  })

  it('邀请激活时把姓名一起提交', async () => {
    activate.mockResolvedValueOnce({ token: 't2', username: 'lisi', role: 'MEMBER', displayName: '李四' })
    const s = store()
    await s.activate('invite-token', 'abcd', ' 李四 ')
    expect(activate).toHaveBeenCalledWith('invite-token', 'abcd', '李四')
    expect(s.displayNameOrUsername).toBe('李四')
  })

  it('改自己的姓名：成功后更新 store；传空白等于清空', async () => {
    renameSelf.mockResolvedValue(undefined)
    const s = store()
    s.username = 'zhaolei'
    await expect(s.renameSelf('  赵雷  ')).resolves.toBe('赵雷')
    expect(renameSelf).toHaveBeenCalledWith('赵雷')
    expect(s.displayNameOrUsername).toBe('赵雷')
    await s.renameSelf('   ')
    expect(s.displayNameOrUsername).toBe('zhaolei')
  })

  it('接口失败时姓名保持原样', async () => {
    renameSelf.mockRejectedValueOnce(new Error('姓名不能超过 32 个字'))
    const s = store()
    s.username = 'zhaolei'
    s.displayName = '旧名'
    await expect(s.renameSelf('新名')).rejects.toThrow('姓名不能超过 32 个字')
    expect(s.displayName).toBe('旧名')
  })
})
