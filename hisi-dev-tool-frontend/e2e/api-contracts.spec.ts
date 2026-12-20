import { test, expect } from '@playwright/test'
import { BACKEND, loginToken, authHeaders } from './helpers/session'

/**
 * 全量 API 契约（无算力）：各域的错误路径与列表/状态接口。
 * 真实工作流/会话的成功路径（消耗模型算力）由 e2e-real 覆盖，这里只测不发起算力的契约。
 *
 * 契约口径（与后端实际一致）：
 * - KG 控制器统一 HTTP 200 + body.code（400/404 看 body.code）；
 * - workflow / merge / ram 的会话错误同样走 ApiResponse（HTTP 200 + body.code）；
 * - export 的 md 导出是原生 HTTP 404。
 */
let token: string
let projectPath: string

test.beforeAll(async ({ request }) => {
  token = await loginToken(request)
  const projectsRes = await request.get(`${BACKEND}/api/knowledge-graph/projects`, {
    headers: authHeaders(token),
  })
  expect(projectsRes.ok()).toBeTruthy()
  const projects = (await projectsRes.json()).data as string[]
  expect(projects.length).toBeGreaterThan(0)
  projectPath = projects[0]
})

test.describe('知识图谱 API', () => {
  test('KG projects / entry-points / entry-types / tasks-status 契约', async ({ request }) => {
    const projectsRes = await request.get(`${BACKEND}/api/knowledge-graph/projects`, {
      headers: authHeaders(token),
    })
    expect(projectsRes.ok()).toBeTruthy()
    expect(Array.isArray((await projectsRes.json()).data)).toBeTruthy()

    const entriesRes = await request.get(`${BACKEND}/api/knowledge-graph/entry-points`, {
      headers: authHeaders(token),
      params: { projectPaths: projectPath, page: 1, pageSize: 20 },
    })
    expect(entriesRes.ok()).toBeTruthy()
    const entries = await entriesRes.json()
    expect(Array.isArray(entries.data?.items)).toBeTruthy()
    // total 后端序列化成字符串
    expect(['string', 'number']).toContain(typeof entries.data?.total)

    const typesRes = await request.get(`${BACKEND}/api/knowledge-graph/entry-types`, {
      headers: authHeaders(token),
      params: { projectPaths: projectPath },
    })
    expect(typesRes.ok()).toBeTruthy()
    expect(Array.isArray((await typesRes.json()).data)).toBeTruthy()

    const statusRes = await request.get(`${BACKEND}/api/knowledge-graph/tasks/status`, {
      headers: authHeaders(token),
      params: { projectPaths: projectPath },
    })
    expect(statusRes.ok()).toBeTruthy()
  })

  test('调用链 / 爆炸半径：不存在的节点 → body.code 404', async ({ request }) => {
    const upstream = await request.get(`${BACKEND}/api/knowledge-graph/call-chain/upstream`, {
      headers: authHeaders(token),
      params: { nodeId: 'no-such-node-xyz', projectPaths: projectPath },
    })
    expect((await upstream.json()).code).toBe(404)

    const blast = await request.get(`${BACKEND}/api/v2/knowledge-graph/blast-radius`, {
      headers: authHeaders(token),
      params: { nodeId: 'no-such-node-xyz', projectPaths: projectPath },
    })
    expect((await blast.json()).code).toBe(404)
  })

  test('前后端跨层边：stats / edges / 手动重算', async ({ request }) => {
    test.setTimeout(120000)
    const statsRes = await request.get(`${BACKEND}/api/knowledge-graph/frontend-backend/stats`, {
      headers: authHeaders(token),
    })
    expect(statsRes.ok()).toBeTruthy()
    const stats = await statsRes.json()
    expect(Array.isArray(stats.data)).toBeTruthy()
    for (const row of stats.data) {
      expect(['EXACT', 'INFERRED', 'AMBIGUOUS', 'UNRESOLVED']).toContain(row.confidence)
      expect(typeof Number(row.count)).toBe('number')
    }

    const edgesRes = await request.get(`${BACKEND}/api/knowledge-graph/frontend-backend/edges`, {
      headers: authHeaders(token),
    })
    expect(edgesRes.ok()).toBeTruthy()
    expect(Array.isArray((await edgesRes.json()).data)).toBeTruthy()

    // 手动全局重算：同步返回；并发跑其它 worker 时可能已有一轮在跑 → DONE 或 RUNNING 都算正常
    const relinkRes = await request.post(`${BACKEND}/api/knowledge-graph/frontend-backend/relink`, {
      headers: authHeaders(token),
      timeout: 120000,
    })
    expect(relinkRes.ok()).toBeTruthy()
    const relink = await relinkRes.json()
    if (relink.code === 409 && /已关闭/.test(String(relink.message ?? ''))) {
      // 开关关着的环境（连真实图库的演示后端带 XSERVICE_LINK_ENABLED=false）：2026-12-17 起手动重算也被拒，
      // HTTP 仍是 200、body.code 409 并说明原因，data 为空，不往图库写边
      expect(relink.data == null).toBe(true)
    } else {
      expect(['DONE', 'RUNNING']).toContain(relink.data?.status)
    }
  })
})

test.describe('工作流 API（错误路径，无算力）', () => {
  test('definitions 可用；不存在的会话各端点 body.code 404', async ({ request }) => {
    const defs = await request.get(`${BACKEND}/api/v2/workflow/definitions`, {
      headers: authHeaders(token),
    })
    expect(defs.ok()).toBeTruthy()

    for (const suffix of ['status', 'report', 'events']) {
      const res = await request.get(`${BACKEND}/api/v2/workflow/sessions/non-existent-session-id/${suffix}`, {
        headers: authHeaders(token),
      })
      expect((await res.json()).code, `GET sessions/x/${suffix} 应 body.code=404`).toBe(404)
    }
    const abort = await request.post(`${BACKEND}/api/v2/workflow/sessions/non-existent-session-id/abort`, {
      headers: authHeaders(token),
    })
    expect((await abort.json()).code).toBe(404)
  })
})

test.describe('合入分析 API（错误路径，无算力）', () => {
  test('空请求体也建会话（异步流）；无效会话 body.code 404；会话列表 200', async ({ request }) => {
    const create = await request.post(`${BACKEND}/api/merge-analysis/sessions`, {
      headers: authHeaders(token),
      data: {},
    })
    expect(create.ok()).toBeTruthy()
    const created = await create.json()
    expect(created.code).toBe(200)
    expect(typeof created.data?.sessionHandle ?? created.data?.sessionId).toBe('string')

    const invalid = await request.get(`${BACKEND}/api/merge-analysis/sessions/invalid-session-id-xyz`, {
      headers: authHeaders(token),
    })
    expect((await invalid.json()).code).toBe(404)

    const list = await request.get(`${BACKEND}/api/merge-analysis/sessions`, {
      headers: authHeaders(token),
    })
    expect(list.ok()).toBeTruthy()
  })
})

test.describe('RAM API（错误路径，无算力）', () => {
  test('缺 rawInput body.code 400；不存在的会话 clarify body.code 404；health 200', async ({ request }) => {
    const create = await request.post(`${BACKEND}/api/ram/sessions`, {
      headers: authHeaders(token),
      data: {},
    })
    expect((await create.json()).code).toBe(400)

    const clarify = await request.post(`${BACKEND}/api/ram/sessions/non-existent-session-id/clarify`, {
      headers: authHeaders(token),
      data: {},
    })
    expect((await clarify.json()).code).toBe(404)

    const health = await request.get(`${BACKEND}/api/ram/health`, { headers: authHeaders(token) })
    expect(health.ok()).toBeTruthy()
  })
})

test.describe('项目管理与导出 API', () => {
  test('项目列表/分组可用；克隆远端项目是异步受理', async ({ request }) => {
    const list = await request.get(`${BACKEND}/api/projects/list`)
    expect(list.ok()).toBeTruthy()

    const groups = await request.get(`${BACKEND}/api/project-group`, {
      headers: authHeaders(token),
    })
    expect(groups.ok()).toBeTruthy()

    const clone = await request.post(`${BACKEND}/api/remote-projects/999999/clone`, {
      headers: authHeaders(token),
    })
    expect(clone.ok()).toBeTruthy()
    expect((await clone.json()).code).toBe(200)
  })

  test('导出：不存在的会话/报告 HTTP 404；空时间范围导出空 ZIP', async ({ request }) => {
    const ramExport = await request.get(`${BACKEND}/api/ram/sessions/invalid-uuid/export/md`, {
      headers: authHeaders(token),
    })
    expect(ramExport.status()).toBe(404)

    const logExport = await request.get(`${BACKEND}/api/log/report/999999/export/md`, {
      headers: authHeaders(token),
    })
    expect(logExport.status()).toBe(404)

    const zip = await request.get(`${BACKEND}/api/log/reports/export/zip`, {
      headers: authHeaders(token),
      params: { startTime: '2020-01-01T00:00:00', endTime: '2020-01-02T00:00:00' },
    })
    expect(zip.ok()).toBeTruthy()
  })
})
