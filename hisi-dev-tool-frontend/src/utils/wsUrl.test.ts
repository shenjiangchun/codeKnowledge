import { afterEach, describe, expect, it, vi } from 'vitest'

import { wsUrl } from './wsUrl'

describe('wsUrl', () => {
  afterEach(() => {
    localStorage.clear()
  })

  it('带登录令牌：令牌放在 token 查询参数里（后端 JwtHandshakeInterceptor 只认这个参数）', () => {
    localStorage.setItem('hisi-token', 'jwt.abc/+==')
    expect(wsUrl('/ws/apm')).toMatch(/^ws:\/\/[^/]+\/ws\/apm\?token=jwt\.abc%2F%2B%3D%3D$/)
  })

  it('已有查询参数时用 & 追加，不破坏原参数', () => {
    localStorage.setItem('hisi-token', 't1')
    expect(wsUrl('/ws/ram-chat?sessionId=548')).toMatch(/^ws:\/\/[^/]+\/ws\/ram-chat\?sessionId=548&token=t1$/)
  })

  it('https 页面用 wss', () => {
    localStorage.setItem('hisi-token', 't1')
    const protocol = vi.spyOn(window.location, 'protocol', 'get').mockReturnValue('https:')
    try {
      expect(wsUrl('/ws/log-analysis?reportId=1')).toMatch(/^wss:\/\/[^/]+\/ws\/log-analysis\?reportId=1&token=t1$/)
    } finally {
      protocol.mockRestore()
    }
  })

  it('没有登录令牌时不凭空拼 token 参数（后端会拒连，由页面按未登录处理）', () => {
    expect(wsUrl('/ws/log-followup?sessionId=9')).toMatch(/^ws:\/\/[^/]+\/ws\/log-followup\?sessionId=9$/)
  })
})
