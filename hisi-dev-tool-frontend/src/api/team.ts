import request from '@/utils/request'

export interface TeamProject {
  id: string
  name: string
  codehubUrl?: string
  canonicalRoot?: string
  gitBranchDefault?: string
  createdBy?: string
  visibility: 'PRIVATE' | 'TEAM'
}

export interface TeamMember {
  id: number
  projectId: string
  userId: number
  username: string
  role: 'LEAD' | 'MEMBER'
  status: 'APPROVED' | 'PENDING'
  createdAt: number
}

export const teamApi = {
  /** 团队项目注册表（登录可见，按可见性过滤）。 */
  listProjects(): Promise<TeamProject[]> {
    return request.get('/team/projects')
  },

  createProject(payload: { name: string; visibility: 'PRIVATE' | 'TEAM' }): Promise<TeamProject> {
    return request.post('/team/projects', payload)
  },

  listMembers(projectId: string): Promise<TeamMember[]> {
    return request.get(`/team/projects/${projectId}/members`)
  },

  /** 任命/调整成员（ADMIN 或项目负责人；PENDING 申请即批准）。 */
  addMember(projectId: string, userId: number, role: 'LEAD' | 'MEMBER'): Promise<TeamMember> {
    return request.post(`/team/projects/${projectId}/members`, { userId, role })
  },

  /** 移除成员/拒绝申请（ADMIN 或项目负责人）。 */
  removeMember(projectId: string, userId: number): Promise<void> {
    return request.delete(`/team/projects/${projectId}/members/${userId}`)
  },

  /** 成员自行申请入项目（待负责人审批）。 */
  apply(projectId: string): Promise<string> {
    return request.post(`/team/projects/${projectId}/apply`)
  },

  /** 调用者在该项目中的成员身份（非成员 → null）。 */
  myMembership(projectId: string): Promise<TeamMember | null> {
    return request.get(`/team/projects/${projectId}/me`)
  },

  /** 调用者在所有项目里的成员身份：列表页用一次请求带回，不必逐个项目查。 */
  listMyMemberships(): Promise<TeamMember[]> {
    return request.get('/team/projects/memberships')
  }
}
