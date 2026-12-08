import { test, expect } from '@playwright/test'

import { BACKEND, authHeaders, loginToken } from './helpers/session'

/**
 * API 集成测试
 * 测试前后端 API 连接
 *
 * 2026-12-08 起按读写语义分级：纯读业务接口（GET + 13 个严格纯读 POST）匿名免登录可达；
 * 团队/配置/用户管理读（/api/team/**、/api/settings/**、/api/users/**）、带写副作用 GET 与写操作仍要求登录（未登录 401）。
 */
test.describe('API 集成测试', () => {
  test('后端健康检查', async ({ request }) => {
    // 直接访问后端 health 端点（匿名可达）
    const response = await request.get(`${BACKEND}/actuator/health`)
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.status).toBe('UP')
  })

  test('项目列表 API（纯读接口匿名免登录可达）', async ({ request }) => {
    const response = await request.get(`${BACKEND}/api/projects/list`)
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.code).toBe(200)
    expect(data.message).toBe('success')
    expect(Array.isArray(data.data)).toBeTruthy()
  })

  test('知识图谱项目列表 API（纯读接口匿名免登录可达）', async ({ request }) => {
    const response = await request.get(`${BACKEND}/api/knowledge-graph/projects`)
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.code).toBe(200)
  })

  test('前端代理转发（纯读接口与带登录态受保护接口）', async ({ request }) => {
    // 纯读业务接口经前端代理匿名直达
    const anonResp = await request.get('/api/projects/list')
    expect(anonResp.ok()).toBeTruthy()
    expect((await anonResp.json()).code).toBe(200)

    // 登录态下可访问受保护团队与配置接口
    const token = await loginToken(request)
    const teamResp = await request.get('/api/team/projects', { headers: authHeaders(token) })
    expect(teamResp.ok()).toBeTruthy()
  })

  test('受保护接口（团队/配置/用户/带写副作用 GET/写操作）未登录直连与经代理均为 401', async ({ request }) => {
    for (const url of [
      `${BACKEND}/api/team/projects`,
      '/api/team/projects',
      `${BACKEND}/api/settings/config`,
      `${BACKEND}/api/users`,
      `${BACKEND}/api/git/commits?path=.`,
    ]) {
      const response = await request.get(url)
      expect(response.status(), url).toBe(401)
    }
    const writeResp = await request.post(`${BACKEND}/api/ram/sessions`, { data: { rawInput: 'anon' } })
    expect(writeResp.status(), 'POST /api/ram/sessions').toBe(401)
  })
})
