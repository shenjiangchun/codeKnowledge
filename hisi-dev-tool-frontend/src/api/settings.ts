import request from '@/utils/request'

/** 服务器端 application 配置快照（yaml 解析后的键值树，敏感项由后端脱敏后返回）。 */
export type ServerConfig = Record<string, unknown>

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

/** 读服务器配置（需要登录：/api/settings/** 对匿名是 401）。 */
export function getServerConfig(): Promise<ServerConfig> {
  return request.get<ServerConfig & { data?: ServerConfig }>('/settings/config').then(resp => unwrap(resp))
}

/** 保存服务器配置（需要管理员；保存后要重启后端才生效）。 */
export function saveServerConfig(config: ServerConfig): Promise<void> {
  return request.post('/settings/config', config)
}

/** 读代理配置。 */
export function getProxySettings(): Promise<ProxySettings> {
  return request.get<ProxySettings & { data?: ProxySettings }>('/settings/proxy').then(resp => unwrap(resp))
}

/** 保存代理配置（需要管理员；运行时即时生效）。 */
export function saveProxySettings(proxy: ProxySettings): Promise<void> {
  return request.post('/settings/proxy', proxy)
}
