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

  /**
   * 修改（所有者/管理员）。字段缺省 = 不改；
   * runtimeId 传空串 = 改回平台内置运行时。
   */
  update(id: number | string, payload: {
    name?: string
    instructions?: string | null
    model?: string | null
    access?: string
    maxConcurrent?: number
    skills?: string[]
    runtimeId?: string
  }): Promise<AgentItem> {
    return request.put(`/team/agents/${id}`, payload)
  },

  /** 绑定插件名单（传空数组 = 解除全部绑定）。 */
  setPlugins(id: number | string, plugins: string[]): Promise<void> {
    return request.put(`/team/agents/${id}/plugins`, { plugins })
  },

  /** 已绑定的插件名单（编辑回显）。 */
  plugins(id: number | string): Promise<string[]> {
    return request.get(`/team/agents/${id}/plugins`)
  },

  /** 删除智能体。它名下排队中的任务由后端一并取消（没有人会来认领），响应里带取消的条数。 */
  remove(id: number | string): Promise<{ cancelledTasks?: number }> {
    return request.delete(`/team/agents/${id}`)
  }
}
