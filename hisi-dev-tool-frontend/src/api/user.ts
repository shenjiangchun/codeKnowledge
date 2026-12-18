import request from '@/utils/request'
import type { UserInfo } from '@/types/api'

export interface CreateUserResult {
  id: number
  username: string
  displayName?: string
  role: string
  status: string
  mode: 'password' | 'invite'
  inviteToken?: string
  expiresAt?: number
}

/**
 * 重置密码的结果。
 * activated：这个账号原本是待激活的，这次重置顺带把它激活了；
 * message：后端给用户看的说明（没有特别说明时界面按 activated 自己组一句）。
 */
export interface ResetPasswordResult {
  activated: boolean
  message?: string
}

/** 姓名的长度上限（后端超过 32 个字返回 400） */
export const DISPLAY_NAME_MAX = 32

export const userApi = {
  list(): Promise<UserInfo[]> {
    return request.get('/users')
  },

  create(payload: {
    username: string
    role: string
    password?: string
    projectId?: string
    displayName?: string
  }): Promise<CreateUserResult> {
    return request.post('/users', payload)
  },

  changeRole(id: number, role: string): Promise<void> {
    return request.put(`/users/${id}/role`, { role })
  },

  changeStatus(id: number, status: 'ACTIVE' | 'DISABLED'): Promise<void> {
    return request.put(`/users/${id}/status`, { status })
  },

  /**
   * 重置密码：管理员给账号设新密码。用在待激活（INVITED）账号上时，账号会被直接激活（v7 试用 P20）。
   * 返回 data = { activated, message }；失败时（400 / 409 / 403 …）由界面按后端 message 提示。
   */
  resetPassword(id: number, password: string): Promise<ResetPasswordResult> {
    return request.post(`/users/${id}/reset-password`, { password })
  },

  /**
   * 重发邀请链接（v7 试用 P20）：给还没激活的账号重新生成一次性链接，旧链接作废。
   * 返回的字段和「创建用户」（邀请模式）一致：{id, username, status, mode:"invite", inviteToken, expiresAt}。
   * 不是待激活账号时后端返回业务错误 409。
   */
  resendInvite(id: number): Promise<CreateUserResult> {
    return request.post(`/users/${id}/resend-invite`)
  },

  /** 删除账号：只能删从没激活过的（邀请发错人）；已经在用的账号后端返回业务错误 409，提示改为禁用。 */
  remove(id: number): Promise<void> {
    return request.delete(`/users/${id}`)
  },

  /** 改自己的姓名（任何登录用户）。传空串 = 清空。 */
  renameSelf(displayName: string): Promise<void> {
    return request.put('/users/me/display-name', { displayName })
  },

  /** 管理员改任何人的姓名。传空串 = 清空。 */
  rename(id: number, displayName: string): Promise<void> {
    return request.put(`/users/${id}/display-name`, { displayName })
  },
}
