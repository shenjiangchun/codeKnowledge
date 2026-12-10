import request from '@/utils/request'

export interface InboxItem {
  id: number | string
  userId: number | string
  type: 'DECISION_PENDING' | 'ASSIGNED' | 'RUN_FAILED' | 'MR_PENDING' | 'MENTION'
  issueId: number | string | null
  taskId: number | string | null
  body: string
  readAt: number | string | null
  createdAt: number | string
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
