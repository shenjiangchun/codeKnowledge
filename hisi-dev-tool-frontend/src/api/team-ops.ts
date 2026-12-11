import request from '@/utils/request'

// ── 运行时（M2.1/2.3）──
export interface RuntimeRow {
  id: string
  owner: string
  name: string
  version: string
  status: 'ONLINE' | 'OFFLINE'
  lastSeenAt: string | null
  location: string
  tokenExpiresAt: string | null
  createdAt: string
}

// ── 任务转录（会话页补齐）──
export interface TaskRow {
  taskId: string
  status: string
  agentId: string | null
  runtimeId: string | null
  issueId: string | null
  failureReason?: string
  createdAt: string
  updatedAt?: string
}

export interface TaskMessage {
  id: string
  taskId: string
  seq: number
  type: string
  content: string
  outputTruncated: boolean
  createdAt: string
}

// ── 定时自动化（M2.5）──
export interface ScheduleRow {
  id: string
  name: string
  workKind: 'analysis' | 'kg_build' | 'fix'
  triggerKind: 'once' | 'periodic'
  condition: string
  agentId: string | null
  issueId: string | null
  active: boolean
  lastRunAt: string | null
  createdAt: string
}

export interface ScheduleRun {
  id: string
  scheduleId: string
  taskId: string | null
  status: string
  note: string | null
  createdAt: string
}

// ── 插件（M5.5）──
export interface PluginRow {
  id: string
  name: string
  version: number
  content: string
  enabled: boolean
  createdBy: string | null
  createdAt: string
}

// ── 团队技能库（M4.1）──
export interface SkillRow {
  id: string
  name: string
  description: string | null
  content: string | null
  version: number
  createdBy: string | null
  createdAt: string
}

// ── 小队（M5.3）──
export interface SquadRow {
  id: string
  name: string
  leadId: string | null
  memberIds: string[]
  /** 成员 [{id, username}]（v7.0 体验补全：页面显示姓名而不是一串 id） */
  members?: { id: string; username: string }[]
  leadName?: string | null
}

// ── 协作文档（M5.4）──
export interface DocRow {
  id: string
  projectId: string
  title: string
  content: string
  author: string
  revision: number
  createdAt: string
}

// ── 席位（M5.6）──
export interface SeatStatus {
  limit: number
  used: number
  atLimit: boolean
}

// ── 工作区（M5.8）──
export interface WorkspaceRow {
  id: string
  name: string
  createdAt: string
}

// ── 用量（M2.4/M4.3）──
export interface UsageSummary {
  total: { in_tokens: number; out_tokens: number; duration_ms: number; tasks: number }
  byUser: { key: string; keyLabel: string; in_tokens: number; out_tokens: number; tasks: number }[]
  byProject: { key: string; keyLabel: string; in_tokens: number; out_tokens: number; tasks: number }[]
  byModel: { key: string; keyLabel: string; in_tokens: number; out_tokens: number; tasks: number }[]
}

export interface UsageTrendRow {
  day: string
  in_tokens: number
  out_tokens: number
  duration_ms: number
  tasks: number
}

// ── webhook（M2.6）──
export interface WebhookConfig {
  id: string
  projectId: string
  events: string
  active: boolean
}

export const teamOpsApi = {
  // 运行时
  listRuntimes(): Promise<RuntimeRow[]> {
    return request.get('/team/runtimes')
  },
  rotateRuntimeToken(id: string): Promise<{ token: string }> {
    return request.post(`/team/runtimes/${id}/rotate`)
  },
  revokeRuntimeToken(id: string): Promise<void> {
    return request.post(`/team/runtimes/${id}/revoke`)
  },

  // 任务与转录
  listTasks(status?: string): Promise<TaskRow[]> {
    return request.get('/team/tasks', { params: { status } })
  },
  taskMessages(taskId: string): Promise<{ task: TaskRow; messages: TaskMessage[] }> {
    return request.get(`/team/tasks/${taskId}/messages`)
  },

  // 定时自动化
  listSchedules(): Promise<ScheduleRow[]> {
    return request.get('/team/schedules')
  },
  createSchedule(payload: {
    name: string; workKind: string; triggerKind: string; condition: string
    agentId?: string | number; issueId?: string | number
  }): Promise<ScheduleRow> {
    return request.post('/team/schedules', payload)
  },
  listScheduleRuns(id: string): Promise<ScheduleRun[]> {
    return request.get(`/team/schedules/${id}/runs`)
  },
  pauseSchedule(id: string): Promise<void> {
    return request.post(`/team/schedules/${id}/pause`)
  },
  resumeSchedule(id: string): Promise<void> {
    return request.post(`/team/schedules/${id}/resume`)
  },
  deleteSchedule(id: string): Promise<void> {
    return request.delete(`/team/schedules/${id}`)
  },

  // 插件
  listPlugins(): Promise<PluginRow[]> {
    return request.get('/team/plugins')
  },
  installPlugin(payload: { name: string; content: string }): Promise<PluginRow> {
    return request.post('/team/plugins', payload)
  },
  enablePlugin(id: string): Promise<void> {
    return request.post(`/team/plugins/${id}/enable`)
  },
  disablePlugin(id: string): Promise<void> {
    return request.post(`/team/plugins/${id}/disable`)
  },
  deletePlugin(id: string): Promise<void> {
    return request.delete(`/team/plugins/${id}`)
  },

  // 技能库
  listSkills(): Promise<SkillRow[]> {
    return request.get('/team/skills')
  },
  createSkill(payload: { name: string; description?: string; content?: string }): Promise<SkillRow> {
    return request.post('/team/skills', payload)
  },
  updateSkill(id: string, payload: { description?: string; content?: string }): Promise<SkillRow> {
    return request.put(`/team/skills/${id}`, payload)
  },
  deleteSkill(id: string): Promise<void> {
    return request.delete(`/team/skills/${id}`)
  },

  // 小队
  listSquads(projectId: string): Promise<SquadRow[]> {
    return request.get(`/team/projects/${projectId}/squads`)
  },
  createSquad(projectId: string, payload: { name: string; leadId?: string | number }): Promise<SquadRow> {
    return request.post(`/team/projects/${projectId}/squads`, payload)
  },
  updateSquad(projectId: string, id: string, payload: { name?: string; leadId?: string | number }): Promise<void> {
    return request.put(`/team/projects/${projectId}/squads/${id}`, payload)
  },
  dissolveSquad(projectId: string, id: string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/squads/${id}`)
  },
  addSquadMember(projectId: string, id: string, userId: string | number): Promise<void> {
    return request.post(`/team/projects/${projectId}/squads/${id}/members`, { userId })
  },
  removeSquadMember(projectId: string, id: string, userId: string | number): Promise<void> {
    return request.delete(`/team/projects/${projectId}/squads/${id}/members/${userId}`)
  },
  assignIssueToSquad(projectId: string, id: string, issueId: string | number): Promise<void> {
    return request.post(`/team/projects/${projectId}/squads/${id}/issues`, { issueId })
  },
  /** 某个小队名下的 issue */
  squadIssues(projectId: string, id: string): Promise<import('@/api/issue').TeamIssue[]> {
    return request.get(`/team/projects/${projectId}/squads/${id}/issues`)
  },

  // 协作文档
  listDocs(projectId: string): Promise<DocRow[]> {
    return request.get(`/team/projects/${projectId}/docs`)
  },
  createDoc(projectId: string, payload: { title: string; content?: string }): Promise<DocRow> {
    return request.post(`/team/projects/${projectId}/docs`, payload)
  },
  updateDoc(projectId: string, id: string, payload: { title?: string; content?: string; revision?: number }): Promise<DocRow> {
    return request.put(`/team/projects/${projectId}/docs/${id}`, payload)
  },
  deleteDoc(projectId: string, id: string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/docs/${id}`)
  },
  docDetail(projectId: string, id: string): Promise<{ doc: DocRow; references: { identifier: number; issueId: string; title: string }[] }> {
    return request.get(`/team/projects/${projectId}/docs/${id}`)
  },

  // 席位
  seatStatus(): Promise<SeatStatus> {
    return request.get('/team/seats')
  },
  setSeatLimit(limit: number): Promise<SeatStatus> {
    return request.put('/team/seats', { limit })
  },

  // 工作区
  listWorkspaces(): Promise<WorkspaceRow[]> {
    return request.get('/team/workspaces')
  },
  createWorkspace(name: string): Promise<WorkspaceRow> {
    return request.post('/team/workspaces', { name })
  },
  renameWorkspace(id: string, name: string): Promise<void> {
    return request.put(`/team/workspaces/${id}`, { name })
  },
  deleteWorkspace(id: string): Promise<void> {
    return request.delete(`/team/workspaces/${id}`)
  },
  bindProjectToWorkspace(id: string, projectId: string): Promise<void> {
    return request.put(`/team/workspaces/${id}/projects/${projectId}`, {})
  },
  workspaceProjects(id: string): Promise<string[]> {
    return request.get(`/team/workspaces/${id}/projects`)
  },

  // 用量
  usageSummary(): Promise<UsageSummary> {
    return request.get('/team/usage/summary')
  },
  usageTrend(days: number): Promise<UsageTrendRow[]> {
    return request.get('/team/usage/trend', { params: { days } })
  },

  // webhook 配置
  webhookConfig(projectId: string): Promise<WebhookConfig | null> {
    return request.get(`/team/projects/${projectId}/webhook`)
  },
  upsertWebhook(projectId: string, payload: { secret: string; events?: string }): Promise<WebhookConfig> {
    return request.post(`/team/projects/${projectId}/webhook`, payload)
  },
  disableWebhook(projectId: string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/webhook`)
  },

  // 唤醒规则
  listWakeups(projectId: string, issueId: string | number): Promise<{
    id: string; issueId: string; kind: string; condition: string; instruction: string | null
    agentId: string | null; active: boolean; lastFiredAt: string | null; createdAt: string
  }[]> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}/wakeups`)
  },
  createWakeup(projectId: string, issueId: string | number, payload: {
    kind: string; condition?: string; instruction?: string; agentId?: string | number
  }): Promise<{ id: string }> {
    return request.post(`/team/projects/${projectId}/issues/${issueId}/wakeups`, payload)
  },
  deleteWakeup(projectId: string, issueId: string | number, id: string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/${issueId}/wakeups/${id}`)
  },
}
