import request from '@/utils/request'

export interface SseTicketResponse {
  ticket: string
  expiresIn: number
}

/**
 * 换取 SSE 一次性票据（v6.0 T1.4）：EventSource 无法携带 Authorization 头，
 * 前端先经本接口（正常 Bearer 鉴权）换取 60 秒、一次性、绑定目标流路径的票据，
 * 再以 ?ticket= 打开流。票据用完即焚，同一路径再次打开流需重新换取。
 */
export async function mintSseTicket(path: string): Promise<string> {
  const data = await request.post<SseTicketResponse>('/auth/sse-ticket', { path })
  return data.ticket
}

/** 把一次性票据追加到流 URL 的查询参数。 */
export function withTicket(url: string, ticket: string): string {
  return `${url}${url.includes('?') ? '&' : '?'}ticket=${encodeURIComponent(ticket)}`
}
