import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/utils/request', () => ({
  default: {
    defaults: { baseURL: '/api' },
    post: vi.fn(),
    get: vi.fn(),
  },
}))

import { workflowStreamUrl } from '../workflow'
import { withTicket } from '../sse-ticket'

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
})
