import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/utils/request', () => ({
  default: {
    post: vi.fn(),
    get: vi.fn(),
    put: vi.fn(),
    delete: vi.fn(),
  },
}))

import request from '@/utils/request'
import { peopleApi } from '../people'

const get = vi.mocked(request.get)

describe('peopleApi：通讯录与姓名', () => {
  beforeEach(() => vi.clearAllMocks())

  it('搜索：q 为空时不带参数，默认 limit 20', async () => {
    get.mockResolvedValueOnce([])
    await peopleApi.search('', 20)
    expect(get).toHaveBeenCalledWith('/team/people', { params: { q: undefined, limit: 20 } })
  })

  it('批量取姓名：用户名和 id 作为重复参数一次带上', async () => {
    get.mockResolvedValueOnce({ usernames: { zhaolei: '赵雷' }, ids: { '7': '陈晨' } })
    const r = await peopleApi.names(['zhaolei', 'chenchen'], [7, '9'])
    expect(get).toHaveBeenCalledTimes(1)
    expect(get).toHaveBeenCalledWith('/team/people/names', {
      params: { username: ['zhaolei', 'chenchen'], id: ['7', '9'] },
    })
    expect(r.usernames.zhaolei).toBe('赵雷')
  })

  it('什么都不用查时不发请求；只有一类参数时只带那一类', async () => {
    const r = await peopleApi.names([], [])
    expect(get).not.toHaveBeenCalled()
    expect(r).toEqual({ usernames: {}, ids: {} })
    get.mockResolvedValueOnce({ usernames: {}, ids: {} })
    await peopleApi.names([], ['3'])
    expect(get).toHaveBeenCalledWith('/team/people/names', { params: { id: ['3'] } })
  })
})
