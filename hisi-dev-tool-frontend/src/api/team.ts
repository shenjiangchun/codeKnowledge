import request from '@/utils/request'

export interface TeamProject {
  id: string
  name: string
  codehubUrl?: string
  canonicalRoot?: string
  gitBranchDefault?: string
  createdBy?: string
  visibility: 'PRIVATE' | 'TEAM'
  /** 多仓团队摘要（hiapm 方案阶段二；老后端没有这些字段时为空） */
  repositoryCount?: number
  primaryRepository?: TeamProjectRepository
}

/** 团队-代码仓库关系（hiapm 多仓聚合项目组建团队方案）。 */
export interface TeamProjectRepository {
  repositoryKey: string
  repositoryName: string
  codehubUrl?: string
  canonicalRoot: string
  gitBranchDefault: string
  primary: boolean
  sourceGroupAppId?: string
}

/** 团队的代码仓库列表。 */
export function listProjectRepositories(projectId: string): Promise<{ items: TeamProjectRepository[] }> {
  return request.get(`/team/projects/${projectId}/repositories`)
}

/** 从聚合项目幂等同步仓库集合（MERGE 默认只增改不删）。 */
export function syncProjectRepositories(
  projectId: string, appId: string, removeMissing = false,
): Promise<{ projectId: string; appId: string; added: number; updated: number; removed: number; unchanged: number; warnings: string[] }> {
  return request.post(`/team/projects/${projectId}/repository-groups/${appId}/sync`, { removeMissing })
}

/** 把某个仓库设为主仓（旧单仓字段随主仓同步）。 */
export function setPrimaryRepository(projectId: string, repositoryKey: string): Promise<unknown> {
  return request.put(`/team/projects/${projectId}/repositories/${repositoryKey}`, { primary: true })
}

/** 解除团队与仓库的关联（不删除本地仓库）。 */
export function removeProjectRepository(projectId: string, repositoryKey: string, allowNoPrimary = false): Promise<unknown> {
  return request.delete(`/team/projects/${projectId}/repositories/${repositoryKey}?allowNoPrimary=${allowNoPrimary}`)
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

/** 新建 / 修改团队项目时提交的字段（名称和可见性必填，其余可选）。 */
export interface TeamProjectPayload {
  name: string
  visibility: 'PRIVATE' | 'TEAM'
  /** 代码仓库地址（v7 试用 P28：以前界面上没地方登记） */
  codehubUrl?: string
  /** 服务器上的代码目录：智能体在这里干活 */
  canonicalRoot?: string
  gitBranchDefault?: string
}

/** 项目目录行（/team/projects/discover）：私密项目只露名字，myStatus 告诉我有没有申请/加入。 */
export interface DiscoverProject {
  id: string
  name: string
  visibility: 'PRIVATE' | 'TEAM'
  myStatus: 'APPROVED' | 'PENDING' | null
  myRole: 'LEAD' | 'MEMBER' | null
}

/** 建团队项目的申请（v7 试用 P15：普通成员不能直接建项目，可以先申请）。 */
export interface ProjectRequest {
  id: string | number
  name: string
  reason: string | null
  /** PENDING 待处理；APPROVED 已通过；REJECTED 已拒绝 */
  status: 'PENDING' | 'APPROVED' | 'REJECTED' | string
  requesterName: string | null
  createdAt: number | string | null
  /** 审批时填的意见、通过后关联的项目 */
  comment?: string | null
  projectId?: string | null
  decidedAt?: number | string | null
}

export const teamApi = {
  /** 团队项目注册表（登录可见，按可见性过滤）。 */
  listProjects(): Promise<TeamProject[]> {
    return request.get('/team/projects')
  },

  /** 项目目录：全部项目的最小信息（私密项目只露名字），非成员靠它找到「申请加入」入口。 */
  discoverProjects(): Promise<DiscoverProject[]> {
    return request.get('/team/projects/discover')
  },

  createProject(payload: TeamProjectPayload): Promise<TeamProject> {
    return request.post('/team/projects', payload)
  },

  /** 修改项目（管理员或该项目的负责人）：名称、可见性、代码仓库、代码目录。 */
  updateProject(id: string, payload: TeamProjectPayload): Promise<TeamProject> {
    return request.put(`/team/projects/${id}`, payload)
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
  },

  // ── 建团队项目的申请（普通成员申请，管理员审批）──

  /** 成员申请建一个团队项目：填名称和理由，管理员会收到通知。 */
  submitProjectRequest(payload: { name: string; reason: string }): Promise<ProjectRequest> {
    return request.post('/team/projects/requests', payload)
  },

  /** 申请列表：不传 status 看全部；管理员看到所有人的，成员只看到自己的。 */
  listProjectRequests(status?: string): Promise<ProjectRequest[]> {
    return request.get('/team/projects/requests', { params: status ? { status } : {} })
  },

  /**
   * 审批：approve 通过（projectId = 新建的或已有的项目），reject 拒绝（comment 可填理由）。
   * 「通过并新建」的流程是：先建项目拿到 id，再带着 projectId 调这里。
   */
  decideProjectRequest(id: string | number, payload: { action: 'approve' | 'reject'; comment?: string; projectId?: string }): Promise<ProjectRequest> {
    return request.post(`/team/projects/requests/${id}/decide`, payload)
  }
}
