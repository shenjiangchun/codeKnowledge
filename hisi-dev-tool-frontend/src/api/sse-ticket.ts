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

/**
 * 换票时绑定的是「路径」，后端核销时要求与实际打开的流路径完全一致。
 * 所以绑定路径一律从流地址推导，不要另写一份字符串：
 * 2026-12-08 全量 E2E 实测，工作流两处换票写的是早已退役的 /api/workflow/…，
 * 流却开在 /api/v2/workflow/…，票换得到、流打不开（401），「AI 深度分析」面板永远停在「待执行」。
 */
export function ticketPathOf(streamUrl: string): string {
  return streamUrl.replace(/^https?:\/\/[^/]+/i, '').split(/[?#]/)[0]
}

/** 把一次性票据追加到流 URL 的查询参数。 */
export function withTicket(url: string, ticket: string): string {
  return `${url}${url.includes('?') ? '&' : '?'}ticket=${encodeURIComponent(ticket)}`
}
