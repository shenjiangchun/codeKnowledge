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

/** 成员机注册指引里的平台地址（GET /team/runtimes/registration-info） */
export interface RuntimeRegistrationInfo {
  serverUrl: string
  /** configured = 后端 hisi-runtime.public-url 配置；request = 按本次请求的对外地址推断 */
  source: 'configured' | 'request' | string
  /** 是否回环地址（localhost / 127.x / ::1）——是的话成员电脑用这个地址连不上 */
  localhost: boolean
}

/** 平台内置执行位置的能力说明（GET /team/runtimes/platform-capabilities） */
export interface PlatformCapabilities {
  name: string
  executor: string | null
  canDeliverCode: boolean
  needsProjectCodeDir: boolean
  simulated: boolean
  /** 给用户看的一句话说明，界面上直接显示 */
  capability: string | null
}

// ── 智能体任务（issue 抽屉 / 首页 / 任务会话页共用）──
export interface TaskRow {
  taskId: string
  /**
   * queued → dispatched → running → succeeded | failed | cancelled（见 api/taskStatus.ts）；
   * waiting_local_directory 是可选的中间态，waiting_decision 是人工门上等人拍板（最终轮 #9）。
   */
  status: string
  agentId: string | null
  runtimeId: string | null
  issueId: string | null
  /** 智能体名、执行位置名（后端直接给；排队中的任务执行位置名取智能体绑定的那个） */
  agentName?: string | null
  runtimeName?: string | null
  /** 排队原因：后端按「智能体并发 / 执行位置在不在线 / 平台满了没」算出来的一句话；只在排队中有 */
  queueReason?: string | null
  /** 当前走到哪一步（阶段代码） */
  stage?: string | null
  /** 阶段的中文名，后端给了就直接显示 */
  stageLabel?: string | null
  /** 0–100；后端给了才显示进度条 */
  progress?: number | string | null
  /** 已请求取消、运行时还没停下来的过渡态 */
  cancelRequested?: boolean
  /** 人工门上已经拍过板的任务（最终轮 #9）：stageLabel 是「方案已确认 / 方案已驳回 / 决策人追问 · 后续见任务 #N」 */
  decision?: boolean
  /** 最近一次活动（阶段消息、过程说明或心跳）的时间，秒级时间戳（最终轮 #12） */
  lastActivityAt?: number | string | null
  /** 距最近一次活动多少秒；按后端的时钟算，页面不再拿本地时间比 */
  idleSeconds?: number | string | null
  /** 最近一条过程说明的摘要（最多 120 字） */
  lastMessage?: string | null
  /** 当前阶段里执行器报告了几条过程说明 */
  stepsInStage?: number | string | null
  /** 运行中、且超过阈值（默认 20 分钟）没有新进展 */
  stuck?: boolean
  failureReason?: string | null
  createdAt: string
  startedAt?: string | null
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
  /** 成员 [{id, username, displayName}]（displayName 是给人看的姓名，没有是空串；身份判断用 username） */
  members?: { id: string; username: string; displayName?: string }[]
  leadName?: string | null
  /** 负责人的姓名（2026-12-15 新加；没有是空串） */
  leadDisplayName?: string | null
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
  /** 成员机注册指引里显示的平台地址（后端配置的对外地址或按当前请求推断；localhost 时界面要提示） */
  runtimeRegistrationInfo(): Promise<RuntimeRegistrationInfo> {
    return request.get('/team/runtimes/registration-info')
  },
  rotateRuntimeToken(id: string): Promise<{ token: string }> {
    return request.post(`/team/runtimes/${id}/rotate`)
  },
  revokeRuntimeToken(id: string): Promise<void> {
    return request.post(`/team/runtimes/${id}/revoke`)
  },
  /** 平台内置执行位置能做什么、不能做什么（智能体表单「执行位置」的说明文字用）。 */
  platformCapabilities(): Promise<PlatformCapabilities> {
    return request.get('/team/runtimes/platform-capabilities')
  },

  // 任务与转录
  /**
   * 任务列表：本人相关的任务（绑定的 issue 属于我加入的项目），管理员看全部。
   * 传字符串 = 只按状态过滤；传对象可以再按 issueId 过滤（issue 抽屉里的「智能体任务」用）。
   */
  listTasks(filter?: string | { status?: string; issueId?: string | number }): Promise<TaskRow[]> {
    const params = typeof filter === 'string' ? { status: filter } : (filter ?? {})
    return request.get('/team/tasks', { params })
  },
  /** 取消排队中 / 运行中的任务。 */
  cancelTask(taskId: string): Promise<TaskRow> {
    return request.post(`/team/tasks/${taskId}/cancel`)
  },
  /** 失败或已取消的任务重新排队。 */
  retryTask(taskId: string): Promise<TaskRow> {
    return request.post(`/team/tasks/${taskId}/retry`)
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
  /** P2（2026-12-18）：编辑唤醒规则（之前只能删了重建）。 */
  updateWakeup(projectId: string, issueId: string | number, id: string, payload: {
    kind: string; condition?: string; instruction?: string; agentId?: string | number
  }): Promise<unknown> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/wakeups/${id}`, payload)
  },
  deleteWakeup(projectId: string, issueId: string | number, id: string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/${issueId}/wakeups/${id}`)
  },
  /** 项目级唤醒规则聚合（F9，定时自动化页只读展示） */
  listProjectWakeups(projectId: string): Promise<ProjectWakeupRow[]> {
    return request.get(`/team/projects/${projectId}/wakeups`)
  },
}

/** 项目级唤醒规则聚合行 */
export interface ProjectWakeupRow {
  id: string
  issueId: string
  issueIdentifier: string
  issueTitle: string
  kind: string
  active: boolean
  lastFiredAt: string | null
  agentId: string | null
  agentName: string | null
}
