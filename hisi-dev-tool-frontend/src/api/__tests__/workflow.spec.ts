import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/utils/request', () => ({
  default: {
    defaults: { baseURL: '/api' },
    post: vi.fn(),
    get: vi.fn(),
  },
}))

import { workflowStreamUrl } from '../workflow'
import { ticketPathOf, withTicket } from '../sse-ticket'

describe('workflowStreamUrl', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  it('只追加 afterSeq（长期 JWT 不再经查询参数传递，票据由 withTicket 追加）', () => {
    expect(workflowStreamUrl('s1', 0)).toBe(
      '/api/v2/workflow/sessions/s1/stream?afterSeq=0',
    )
  })

  it('withTicket 以 & 追加一次性票据（v6.0 T1.4）', () => {
    expect(withTicket(workflowStreamUrl('s1', 3), 'tk-123')).toBe(
      '/api/v2/workflow/sessions/s1/stream?afterSeq=3&ticket=tk-123',
    )
  })

  it('换票绑定的路径从流地址推导：工作流流在 /api/v2/workflow 下，不是已退役的 /api/workflow', () => {
    // 2026-12-08 全量 E2E 实测：另写一份字符串时写成了 /api/workflow/…，票换得到、流打不开（401）
    expect(ticketPathOf(workflowStreamUrl('s1', 0))).toBe('/api/v2/workflow/sessions/s1/stream')
    expect(ticketPathOf('http://localhost:8080/api/ram/sessions/s1/stream?afterSeq=2#frag')).toBe('/api/ram/sessions/s1/stream')
    expect(ticketPathOf('/api/merge-analysis/sessions/s1/stream')).toBe('/api/merge-analysis/sessions/s1/stream')
  })
})
