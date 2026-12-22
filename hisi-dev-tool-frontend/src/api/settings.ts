import request from '@/utils/request'

/** 服务器端 application 配置快照（yaml 解析后的键值树）。 */
export type ServerConfig = Record<string, unknown>

/**
 * 后端对已保存的密钥（密码、API Key、令牌）返回的占位：页面原样带回时后端沿用原值，用户填了新值才会覆盖。
 * 空值和 `${…}` 这类占位符后端原样返回，不会变成这个。
 */
export const SECRET_MASK = '******'

/** 代理配置（保存后运行时生效，无需重启后端）。 */
export interface ProxySettings {
  enabled?: boolean
  host?: string
  port?: number
  type?: string
  username?: string
  password?: string
  nonProxyHosts?: string
  disableSslVerification?: boolean
}

// 两个读接口都回 ApiResponse<T>，拦截器已解包出 data；这里仍兼容没解开的 { data: … } 外壳
function unwrap<T>(resp: T & { data?: T }): T {
  return resp.data ?? resp
}

/** 读服务器配置（仅管理员：匿名 401，普通成员 403）。密钥值是 SECRET_MASK。 */
export function getServerConfig(): Promise<ServerConfig> {
  return request.get<ServerConfig & { data?: ServerConfig }>('/settings/config').then(resp => unwrap(resp))
}

/** 保存服务器配置（仅管理员；保存后要重启后端才生效）。带回来的 SECRET_MASK 后端会换成原值。 */
export function saveServerConfig(config: ServerConfig): Promise<void> {
  return request.post('/settings/config', config)
}

/** 读代理配置（仅管理员）。密码是 SECRET_MASK。 */
export function getProxySettings(): Promise<ProxySettings> {
  return request.get<ProxySettings & { data?: ProxySettings }>('/settings/proxy').then(resp => unwrap(resp))
}

/** 保存代理配置（需要管理员；运行时即时生效）。 */
export function saveProxySettings(proxy: ProxySettings): Promise<void> {
  return request.post('/settings/proxy', proxy)
}

/** P8（2026-12-22）：工具门禁模式与 SSH 主机清单的只读快照（仅管理员；设置页展示用）。 */
export interface AgentSafety {
  toolPermissionMode: string
  toolPermissionAudit: boolean
  sshEnabled: boolean
  sshConfigFile: string
  sshConfigExists: boolean
}

export function getAgentSafety(): Promise<AgentSafety> {
  return request.get<AgentSafety & { data?: AgentSafety }>('/settings/agent-safety').then(resp => unwrap(resp))
}

/** P8（2026-12-22）：全量数据导出（zip，含 SHA-256 清单）；blob 下载。 */
export function downloadDataExport(): Promise<Blob> {
  return request.get<Blob>('/settings/export-data', { responseType: 'blob' })
}
