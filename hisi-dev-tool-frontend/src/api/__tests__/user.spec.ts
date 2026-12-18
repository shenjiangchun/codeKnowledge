import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/utils/request', () => ({
  default: {
    post: vi.fn(),
    get: vi.fn(),
    put: vi.fn(),
    delete: vi.fn(),
  },
}))

import request from '@/utils/request'
import { userApi } from '../user'

const post = vi.mocked(request.post)
const put = vi.mocked(request.put)
const del = vi.mocked(request.delete)

describe('userApi：成员账号的管理接口', () => {
  beforeEach(() => vi.clearAllMocks())

  it('重置密码：POST /users/{id}/reset-password，返回 data 里的 activated 和给用户看的说明', async () => {
    post.mockResolvedValueOnce({ activated: true, message: '该账号原本待激活，已用新密码直接激活' })
    const result = await userApi.resetPassword(7, 'abcd')
    expect(post).toHaveBeenCalledWith('/users/7/reset-password', { password: 'abcd' })
    expect(result).toEqual({ activated: true, message: '该账号原本待激活，已用新密码直接激活' })
  })

  it('重发邀请：POST /users/{id}/resend-invite，返回邀请链接字段', async () => {
    post.mockResolvedValueOnce({ id: 7, username: 'yuyue', status: 'INVITED', mode: 'invite', inviteToken: 't-ok', expiresAt: 123 })
    const r = await userApi.resendInvite(7)
    expect(post).toHaveBeenCalledWith('/users/7/resend-invite')
    expect(r.inviteToken).toBe('t-ok')
  })

  it('删除账号：DELETE /users/{id}', async () => {
    del.mockResolvedValueOnce(undefined)
    await userApi.remove(7)
    expect(del).toHaveBeenCalledWith('/users/7')
  })

  it('改姓名：自己走 /users/me/display-name，管理员走 /users/{id}/display-name；传空串 = 清空', async () => {
    put.mockResolvedValue(undefined)
    await userApi.renameSelf('赵雷')
    await userApi.rename(7, '')
    expect(put).toHaveBeenNthCalledWith(1, '/users/me/display-name', { displayName: '赵雷' })
    expect(put).toHaveBeenNthCalledWith(2, '/users/7/display-name', { displayName: '' })
  })

  it('建号可以带姓名', async () => {
    post.mockResolvedValueOnce({ id: 7, username: 'yuyue', displayName: '于悦', role: 'MEMBER', status: 'INVITED', mode: 'invite' })
    const r = await userApi.create({ username: 'yuyue', role: 'MEMBER', displayName: '于悦' })
    expect(post).toHaveBeenCalledWith('/users', { username: 'yuyue', role: 'MEMBER', displayName: '于悦' })
    expect(r.displayName).toBe('于悦')
  })
})
