import request from '@/utils/request'
import type { AuthResponse } from '@/types/api'

/** GET /auth/me 的返回：没填姓名时 displayName 是空串 */
export interface MeResponse {
  username: string
  role: string
  displayName?: string
}

export const authApi = {
  login(username: string, password: string): Promise<AuthResponse> {
    // A4（2026-12-23 远端 Poller 僵尸事故）：登录用短超时——僵尸态下后端 TCP 能通但永不回包，
    // 全局 120s 超时会让登录框转圈两分钟；30s 内收不到就把错误摆到用户面前。
    return request.post('/auth/login', { username, password }, { timeout: 30_000 })
  },
  /** 邀请信息（匿名）：邀请页展示被邀用户名与绑定项目。 */
  inviteInfo(token: string): Promise<{ username: string; role: string; projectId: string }> {
    return request.get('/auth/invite-info', { params: { token } })
  },
  /** 邀请激活（匿名）：被邀者凭一次性令牌设置密码，激活后自动登录。可以在这一步顺手填姓名（≤32 字）。 */
  activate(token: string, password: string, displayName?: string): Promise<AuthResponse> {
    const name = displayName?.trim()
    return request.post('/auth/activate', name ? { token, password, displayName: name } : { token, password })
  },
  me(): Promise<MeResponse | null> {
    return request.get('/auth/me')
  },
}
