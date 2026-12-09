import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/utils/request', () => ({
  default: {
    defaults: { baseURL: '/api' },
    post: vi.fn(),
    get: vi.fn(),
  },
}))

import request from '@/utils/request'
import { getProxySettings, getServerConfig, saveProxySettings, saveServerConfig } from '../settings'

const get = vi.mocked(request.get)
const post = vi.mocked(request.post)

describe('settings API', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('读接口拿到的是拦截器解包后的 data（拆 { code, data } 外壳只在这一处做）', async () => {
    const config = { 'hisi.agent': { model: 'x' } }
    const proxy = { enabled: true, host: 'proxy.example', port: 3128, type: 'HTTP' }
    get.mockResolvedValueOnce(config as never)
    get.mockResolvedValueOnce(proxy as never)

    expect(await getServerConfig()).toEqual(config)
    expect(await getProxySettings()).toEqual(proxy)
    expect(get).toHaveBeenNthCalledWith(1, '/settings/config')
    expect(get).toHaveBeenNthCalledWith(2, '/settings/proxy')
  })

  it('没解开的 { data: … } 响应同样拆开', async () => {
    get.mockResolvedValueOnce({ data: { k: 1 } } as never)
    expect(await getServerConfig()).toEqual({ k: 1 })
  })

  it('写接口原样提交请求体', async () => {
    const proxy = {
      enabled: true, host: 'h', port: 1, type: 'HTTP', username: 'u', password: 'p',
      nonProxyHosts: 'n', disableSslVerification: false,
    }
    post.mockResolvedValue(undefined)

    await saveServerConfig({ k: 1 })
    await saveProxySettings(proxy)

    expect(post).toHaveBeenNthCalledWith(1, '/settings/config', { k: 1 })
    expect(post).toHaveBeenNthCalledWith(2, '/settings/proxy', proxy)
  })
})
