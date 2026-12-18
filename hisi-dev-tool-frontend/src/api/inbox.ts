import request from '@/utils/request'

export interface InboxItem {
  id: number | string
  userId: number | string
  /** PROJECT_REQUEST：申请建团队项目（发给管理员）和审批结果（发给申请人），没有 issueId */
  type: 'DECISION_PENDING' | 'ASSIGNED' | 'RUN_FAILED' | 'MR_PENDING' | 'MENTION' | 'SEAT_WARNING' | 'PROJECT_REQUEST' | string
  issueId: number | string | null
  taskId: number | string | null
  body: string
  readAt: number | string | null
  createdAt: number | string
  /** 关联 issue 所在的团队项目与项目内序号（点通知直达那条 issue 用）；建项目申请通过后是关联的项目 */
  projectId?: string | null
  identifier?: number | string | null
}

export const inboxApi = {
  list(): Promise<InboxItem[]> {
    return request.get('/team/inbox')
  },

  unreadCount(): Promise<{ unread: number | string }> {
    return request.get('/team/inbox/unread-count')
  },

  markRead(id: number | string): Promise<void> {
    return request.put(`/team/inbox/${id}/read`)
  },

  markAllRead(): Promise<{ updated: number }> {
    return request.put('/team/inbox/read-all')
  }
}
