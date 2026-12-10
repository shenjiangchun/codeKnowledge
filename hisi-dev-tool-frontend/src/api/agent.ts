import request from '@/utils/request'

export interface AgentItem {
  id: number | string
  owner: string
  name: string
  instructions: string | null
  model: string | null
  skills: string
  access: 'OWNER' | 'PROJECT' | 'TEAM'
  runtimeId: number | string | null
  maxConcurrent: number | string
  createdAt: number | string
  updatedAt: number | string
}

export const agentApi = {
  list(): Promise<AgentItem[]> {
    return request.get('/team/agents')
  },

  create(payload: {
    name: string
    instructions?: string
    model?: string
    access: string
    runtimeId?: number | string
    maxConcurrent?: number
    skills?: unknown
  }): Promise<AgentItem> {
    return request.post('/team/agents', payload)
  },

  update(id: number | string, payload: Record<string, unknown>): Promise<AgentItem> {
    return request.put(`/team/agents/${id}`, payload)
  },

  remove(id: number | string): Promise<void> {
    return request.delete(`/team/agents/${id}`)
  }
}
