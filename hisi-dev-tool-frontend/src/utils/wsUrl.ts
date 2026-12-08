const TOKEN_KEY = 'hisi-token'

/**
 * 页面里 WebSocket 的地址。浏览器的 WebSocket 不能自定义请求头，
 * 按后端 JwtHandshakeInterceptor 的约定把登录令牌放在 token 查询参数里（v6.0 T1.4：WS 端点都要过握手鉴权）。
 *
 * 2026-12-08 全量 E2E 实测：T1.4 接上握手鉴权后前端一直没带令牌，四条实时通道
 * （Agent 会话、APM 调试、日志节点进度、报告追问）握手全部被拒——Agent 会话发完消息要等页面刷新才看得到回答。
 */
export function wsUrl(pathWithQuery: string): string {
  const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  const token = localStorage.getItem(TOKEN_KEY)
  const joiner = pathWithQuery.includes('?') ? '&' : '?'
  return `${protocol}//${window.location.host}${pathWithQuery}${token ? `${joiner}token=${encodeURIComponent(token)}` : ''}`
}
