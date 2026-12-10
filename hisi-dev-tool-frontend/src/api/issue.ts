import request from '@/utils/request'

export interface TeamIssue {
  id: number
  identifier: number
  projectId: string
  type: string
  title: string
  description: string
  status: string
  priority: string
  assigneeId: number | null
  assigneeName: string | null
  reporter: string
  parentId: number | null
  revision: number
  createdAt: number
  updatedAt: number
  labels: string[]
}

export interface ColumnDef {
  id: number
  projectId: string
  name: string
  type: 'select' | 'text' | 'number'
  options: string
  sortOrder: number
}

export interface IssueProperty {
  defId: number
  name: string
  value: string
}

export interface IssueEvent {
  id: number
  actor: string
  kind: string
  fromValue: string
  toValue: string
  createdAt: number
}

export interface TeamLabel {
  id: number
  projectId: string
  name: string
  color: string
}

export const issueApi = {
  list(projectId: string, status?: string): Promise<TeamIssue[]> {
    return request.get(`/team/projects/${projectId}/issues`, { params: { status: status || undefined } })
  },

  create(projectId: string, payload: {
    title: string
    description?: string
    priority?: string
    assigneeId?: number
  }): Promise<TeamIssue> {
    return request.post(`/team/projects/${projectId}/issues`, payload)
  },

  detail(projectId: string, issueId: number): Promise<{ issue: TeamIssue; properties: IssueProperty[]; events: IssueEvent[] }> {
    return request.get(`/team/projects/${projectId}/issues/${issueId}`)
  },

  update(projectId: string, issueId: number, payload: { title?: string; description?: string; priority?: string; revision: number }): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}`, payload)
  },

  changeStatus(projectId: string, issueId: number, status: string, revision: number): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/status`, { status, revision })
  },

  assign(projectId: string, issueId: number, assigneeId: number | null): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/assignee`, { assigneeId })
  },

  setPriority(projectId: string, issueId: number, priority: string): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/priority`, { priority })
  },

  setLabels(projectId: string, issueId: number, labelIds: number[]): Promise<TeamIssue> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/labels`, { labelIds })
  },

  setProperty(projectId: string, issueId: number, defId: number, value: string): Promise<void> {
    return request.put(`/team/projects/${projectId}/issues/${issueId}/properties/${defId}`, { value })
  },

  columns(projectId: string): Promise<ColumnDef[]> {
    return request.get(`/team/projects/${projectId}/issues/columns`)
  },

  createColumn(projectId: string, payload: { name: string; type: string; options?: string; sortOrder?: number }): Promise<ColumnDef> {
    return request.post(`/team/projects/${projectId}/issues/columns`, payload)
  },

  deleteColumn(projectId: string, defId: number): Promise<void> {
    return request.delete(`/team/projects/${projectId}/issues/columns/${defId}`)
  },

  labels(projectId: string): Promise<TeamLabel[]> {
    return request.get(`/team/projects/${projectId}/issues/labels`)
  },

  createLabel(projectId: string, name: string, color: string): Promise<TeamLabel> {
    return request.post(`/team/projects/${projectId}/issues/labels`, { name, color })
  }
}
