import request from '@/utils/request'
import type { AuthResponse } from '@/types/api'

export const authApi = {
  login(username: string, password: string): Promise<AuthResponse> {
    return request.post('/auth/login', { username, password })
  },

  /** 邀请信息（匿名）：邀请页展示被邀用户名与绑定项目。 */
  inviteInfo(token: string): Promise<{ username: string; role: string; projectId: string }> {
    return request.get('/auth/invite-info', { params: { token } })
  },

  /** 邀请激活（匿名）：被邀者凭一次性令牌设置密码，激活后自动登录。 */
  activate(token: string, password: string): Promise<AuthResponse> {
    return request.post('/auth/activate', { token, password })
  },

  me(): Promise<{ username: string; role: string } | null> {
    return request.get('/auth/me')
  },
}
