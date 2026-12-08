import { test, expect } from '@playwright/test'

import { BACKEND, authHeaders, loginToken } from './helpers/session'

/**
 * API 集成测试
 * 测试前后端 API 连接
 *
 * v6 起业务读接口要登录（未登录一律 401，只有健康检查匿名可达），所以带登录态访问；
 * 「未登录 401」本身也钉一条，防止这道闸被无意间放开。
 */
test.describe('API 集成测试', () => {
  test('后端健康检查', async ({ request }) => {
    // 直接访问后端 health 端点（匿名可达）
    const response = await request.get(`${BACKEND}/actuator/health`)
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.status).toBe('UP')
  })

  test('项目列表 API', async ({ request }) => {
    const token = await loginToken(request)
    const response = await request.get(`${BACKEND}/api/projects/list`, { headers: authHeaders(token) })
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.code).toBe(200)
    expect(data.message).toBe('success')
    expect(Array.isArray(data.data)).toBeTruthy()
  })

  test('知识图谱项目列表 API', async ({ request }) => {
    const token = await loginToken(request)
    const response = await request.get(`${BACKEND}/api/knowledge-graph/projects`, { headers: authHeaders(token) })
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.code).toBe(200)
  })

  test('前端代理转发', async ({ request }) => {
    // 通过前端代理访问后端 API（相对地址走 baseURL = 开发服务器）
    const token = await loginToken(request)
    const response = await request.get('/api/projects/list', { headers: authHeaders(token) })
    expect(response.ok()).toBeTruthy()

    const data = await response.json()
    expect(data.code).toBe(200)
  })

  test('未登录读业务接口：直连与经代理都是 401', async ({ request }) => {
    for (const url of [`${BACKEND}/api/projects/list`, '/api/projects/list', `${BACKEND}/api/knowledge-graph/projects`]) {
      const response = await request.get(url)
      expect(response.status(), url).toBe(401)
    }
  })
})
