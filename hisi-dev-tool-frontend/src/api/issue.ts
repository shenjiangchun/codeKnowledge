import request from '@/utils/request'

export interface TeamIssue {
  id: number | string
  identifier: number | string
  projectId: string
  type: string
  title: string
  description: string
  status: string
  priority: string
  assigneeId: number | string | null
  assigneeName: string | null
  reporter: string
  parentId: number | string | null
  revision: number | string
  createdAt: number | string
  updatedAt: number | string
  labels: string[]
}

export interface ColumnDef {
  id: number | string
  projectId: string
  name: string
  type: 'select' | 'text' | 'number'
  options: string
  sortOrder: number | string
}

export interface IssueProperty {
  defId: number | string
  name: string
  value: string
}

export interface IssueEvent {
  id: number | string
  actor: string
  kind: string
  fromValue: string
  toValue: string
  createdAt: number | string
}

export interface TeamLabel {
  id: number | string
  projectId: string
  name: string
  color: string
}

export interface IssueRelation {
  id: number | string
  fromId: number | string
  toId: number | string
  kind: 'blocked_by' | 'duplicates' | 'related'
  toTitle: string
  toStatus: string
  /** 目标 issue 在项目内的序号（按 #序号 展示） */
  toIdentifier?: number | string
  createdAt: number | string
}

export interface IssueComment {
  id: number | string
  issueId: number | string
  author: string
  body: string
  revision: number | string
  editedAt: number | string | null
  createdAt: number | string
  /**
   * 刚发表的这条评论里 @ 了智能体、但这条 Issue 没有会因此唤醒它的规则（最终轮 #8）：
   * 后端把被 @ 的智能体和「能不能直接派发」带回来，界面据此提示并给出「现在就交给智能体 / 添加唤醒规则」。
   * 没有这种情况时后端不返回这个字段。
   */
  wakeupHint?: {
    agentId: string | number
    agentName: string
    dispatchable: boolean
  } | null
}

/**
 * 当前登录的人在这条 Issue 上能改什么（后端 detail 给的，最终轮 #10）。
 * 不能改的带一句原因；review = 此人能评审、且 Issue 正停在「评审中」。
 */
export interface IssueServerPermissions {
  status?: boolean
  priority?: boolean
  assignee?: boolean
  review?: boolean
  statusLockedReason?: string | null
  priorityLockedReason?: string | null
}

export interface IssueAttachment {
  id: number | string
  issueId: number | string
  commentId: number | string | null
  name: string
  size: number | string
  mime: string | null
  uploader: string
  createdAt: number | string
}

export interface SavedView {
  id: number | string
  owner: string
  name: string
  filters: string
  createdAt: number | string
  updatedAt: number | string
}

export const viewApi = {
  list(): Promise<SavedView[]> {
    return request.get('/team/views')
  },

  create(name: string, filters: unknown): Promise<SavedView> {
    return request.post('/team/views', { name, filters })
  },

  update(id: number | string, name: string, filters: unknown): Promise<SavedView> {
    return request.put(`/team/views/${id}`, { name, filters })
  },

  remove(id: number | string): Promise<void> {
    return request.delete(`/team/views/${id}`)
  }
}

export const issueApi = {
  list(projectId: string, filters?: {
    status?: string
    priority?: string
    /** 用户 id；传 0 = 只看未指派 */
    assigneeId?: number | string
    labelId?: number | string
    source?: string
    /** 关键字：#序号 / 裸序号 / 标题 / 描述 */
    q?: string
  }): Promise<TeamIssue[]> {
    const params: Record<string, string> = {}
    if (filters?.status) params.status = filters.status
    if (filters?.priority) params.priority = filters.priority
    if (filters?.assigneeId !== undefined && filters.assigneeId !== null && filters.assigneeId !== '') {
      params.assigneeId = String(filters.assigneeId)
    }
    if (filters?.labelId) params.labelId = String(filters.labelId)
    if (filters?.source) params.source = filters.source
    if (filters?.q?.trim()) params.q = filters.q.trim()
    return request.get(`/team/projects/${projectId}/issues`, { params })
  },

  /** issue 选择器数据源：关键字模糊搜索，结果按相关度排序（序号精确 → 序号前缀 → 标题前缀 → 包含）。 */
  search(projectId: string, q: string, opts?: { excludeId?: number | string; limit?: number }): Promise<TeamIssue[]> {
    const params: Record<string, string> = { q }
    if (opts?.excludeId !== undefined && opts?.excludeId !== null) params.excludeId = String(opts.excludeId)
    if (opts?.limit) params.limit = String(opts.limit)
    return request.get(`/team/projects/${projectId}/issues`, { params })
  },

  create(projectId: string, payload: {
    title: string
    description?: string
    priority?: string
    assigneeId?: number
    parentId?: number | string
  }): Promise<TeamIssue> {
    return request.post(`/team/projects/${projectId}/issues`, payload)
  },

  children(projectId: string, issueId: number | string): Promise<TeamIssue[]> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}/children`)
  },

  relations(projectId: string, issueId: number | string): Promise<IssueRelation[]> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}/relations`)
  },

  addRelation(projectId: string, issueId: number | string, toId: number | string, kind: string): Promise<IssueRelation> {
    return request.post(`/team/projects/${projectId}/issues/${issueId}/relations`, { toId, kind })
  },

  removeRelation(projectId: string, issueId: number | string, relationId: number | string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/${issueId}/relations/${relationId}`)
  },

  comments(projectId: string, issueId: number | string): Promise<IssueComment[]> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}/comments`)
  },

  addComment(projectId: string, issueId: number | string, body: string): Promise<IssueComment> {
    return request.post(`/team/projects/${projectId}/issues/${issueId}/comments`, { body })
  },

  updateComment(projectId: string, issueId: number | string, commentId: number | string,
    body: string, revision: number | string): Promise<IssueComment> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/comments/${commentId}`, { body, revision })
  },

  deleteComment(projectId: string, issueId: number | string, commentId: number | string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/${issueId}/comments/${commentId}`)
  },

  attachments(projectId: string, issueId: number | string): Promise<IssueAttachment[]> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}/attachments`)
  },

  uploadAttachment(projectId: string, issueId: number | string, file: File): Promise<IssueAttachment> {
    const form = new FormData()
    form.append('file', file)
    return request.post(`/team/projects/${projectId}/issues/${issueId}/attachments`, form, {
      headers: { 'Content-Type': 'multipart/form-data' }
    })
  },

  deleteAttachment(projectId: string, issueId: number | string, attachmentId: number | string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/${issueId}/attachments/${attachmentId}`)
  },

  /** 下载链接（JWT 过滤器支持 ?token= 回退，EventSource 同款机制）。 */
  attachmentDownloadUrl(projectId: string, issueId: number | string, attachmentId: number | string): string {
    const token = localStorage.getItem('hisi-token') ?? ''
    return `/api/team/projects/${projectId}/issues/${issueId}/attachments/${attachmentId}/download?token=${token}`
  },

  detail(projectId: string, issueId: number | string): Promise<{ issue: TeamIssue; properties: IssueProperty[]; events: IssueEvent[]; permissions?: IssueServerPermissions }> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}`)
  },

  /**
   * 评审（最终轮 #10）：通过 → 已完成；驳回必须写原因 → 回到进行中，原因留在评论里。
   * 只有停在「评审中」的 Issue 能评审。
   */
  review(projectId: string, issueId: number | string, payload: { action: 'approve' | 'reject'; comment?: string }): Promise<TeamIssue> {
    return request.post(`/team/projects/${projectId}/issues/${issueId}/review`, payload)
  },

  update(projectId: string, issueId: number | string, payload: { title?: string; description?: string; priority?: string; revision: number | string }): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}`, payload)
  },

  changeStatus(projectId: string, issueId: number | string, status: string, revision: number | string): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/status`, { status, revision })
  },

  assign(projectId: string, issueId: number | string, assigneeId: number | null): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/assignee`, { assigneeId })
  },

  setPriority(projectId: string, issueId: number | string, priority: string): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/priority`, { priority })
  },

  setLabels(projectId: string, issueId: number | string, labelIds: number[]): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/labels`, { labelIds })
  },

  setProperty(projectId: string, issueId: number | string, defId: number | string, value: string): Promise<void> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/properties/${defId}`, { value })
  },

  columns(projectId: string): Promise<ColumnDef[]> {
    return request.get(`/team/projects/${projectId}/issues/columns`)
  },

  createColumn(projectId: string, payload: { name: string; type: string; options?: string; sortOrder?: number }): Promise<ColumnDef> {
    return request.post(`/team/projects/${projectId}/issues/columns`, payload)
  },

  deleteColumn(projectId: string, defId: number | string): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/columns/${defId}`)
  },

  labels(projectId: string): Promise<TeamLabel[]> {
    return request.get(`/team/projects/${projectId}/issues/labels`)
  },

  createLabel(projectId: string, name: string, color: string): Promise<TeamLabel> {
    return request.post(`/team/projects/${projectId}/issues/labels`, { name, color })
  },

  /**
   * 认领（v7 试用 P12）：issue 还没有负责人时，项目成员把自己设为负责人。
   * 已被别人认领时后端返回 409，界面按 message 提示。
   */
  claim(projectId: string, issueId: number | string): Promise<TeamIssue> {
    return request.post(`/team/projects/${projectId}/issues/${issueId}/claim`)
  },

  /**
   * 现在就交给智能体（v7 试用 P25）：不等唤醒规则，立即为这条 issue 创建一个智能体任务。
   * agentId 用智能体列表接口返回的 id；instruction 是可选的一句话说明。
   */
  dispatch(projectId: string, issueId: number | string, payload: { agentId: string; instruction?: string }): Promise<{ taskId: string; status?: string }> {
    return request.post(`/team/projects/${projectId}/issues/${issueId}/dispatch`, payload)
  }
}
