import request from '@/utils/request'
import type { UserInfo } from '@/types/api'

export interface CreateUserResult {
  id: number
  username: string
  role: string
  status: string
  mode: 'password' | 'invite'
  inviteToken?: string
  expiresAt?: number
}

export const userApi = {
  list(): Promise<UserInfo[]> {
    return request.get('/users')
  },

  create(payload: {
    username: string
    role: string
    password?: string
    projectId?: string
  }): Promise<CreateUserResult> {
    return request.post('/users', payload)
  },

  changeRole(id: number, role: string): Promise<void> {
    return request.put(`/users/${id}/role`, { role })
  },

  changeStatus(id: number, status: 'ACTIVE' | 'DISABLED'): Promise<void> {
    return request.put(`/users/${id}/status`, { status })
  },

  resetPassword(id: number, password: string): Promise<void> {
    return request.post(`/users/${id}/reset-password`, { password })
  }
}
