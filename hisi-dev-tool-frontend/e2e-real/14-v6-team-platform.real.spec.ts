import { expect, test } from '@playwright/test'
import os from 'node:os'

import { E2E_MEMBER_USERNAME } from '../e2e/helpers/credentials'
import { api, BACKEND, loginToken, memberToken, openWithToken, TARGET_PATH } from './helpers/real'

/**
 * v6 团队平台能力的接口级验收（真实后端 8080 + 真实库；不调模型、不建图）。
 * 协议级的细粒度用例（各种写法、重启恢复、PAT 不落库…）在 C:\tmp\hisi_kb\multica-poc\ 的隔离实例脚本里，
 * 这里只确认「真实部署形态下」这几件事成立：
 * - 按读写语义分级（2026-12-08 拍板）：纯读业务 GET 与严格纯读 POST 匿名可达（200）；
 *   团队/配置/用户读、带写副作用 GET、外部探活与写操作未登录 401、普通成员写 403（T1.4）
 * - MCP 面：回环是全量面但不含 act_*；非回环来源拿不到全量面；带了管理员令牌也调不到动作工具（T2.2 / T2.3）
 * - 项目注册表 + 路径翻译层在真实库上往返一次（建临时项目，用完删除）（T1.2 / T2.1）
 * - WebSocket 五个端点的握手鉴权在浏览器原生连接下成立（页面里的实时通道靠它，见 03/04 的连接断言）
 */

const MCP_PROTOCOL = '2025-06-18'
/** 只在全量面上的工具：非回环来源看得到其中任何一个，就说明面分错了 */
const FULL_FACE_ONLY = ['apm_execute_request', 'apm_start_session', 'log_analyze']
const FORMER_ACTION_TOOLS = ['act_start_analysis', 'act_start_status', 'act_resume_session', 'act_submit_clarification', 'act_confirm_node']

type JsonRpc = { id?: number; result?: any; error?: any }

/** MCP 流式 HTTP 的响应可能是 JSON 也可能是 SSE，两种都解析成消息列表 */
function parseMessages(contentType: string | undefined, text: string): JsonRpc[] {
  if ((contentType || '').includes('text/event-stream')) {
    return text.split(/\r?\n/).filter((line) => line.startsWith('data:'))
      .map((line) => { try { return JSON.parse(line.slice(5).trim()) } catch { return null } })
      .filter((m): m is JsonRpc => m !== null)
  }
  try {
    const parsed = JSON.parse(text)
    return Array.isArray(parsed) ? parsed : [parsed]
  } catch {
    return []
  }
}

async function openMcp(request: import('@playwright/test').APIRequestContext, baseUrl: string, extraHeaders: Record<string, string> = {}) {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
    ...extraHeaders,
  }
  const init = await request.post(`${baseUrl}/mcp`, {
    headers,
    data: {
      jsonrpc: '2.0', id: 1, method: 'initialize',
      params: { protocolVersion: MCP_PROTOCOL, capabilities: {}, clientInfo: { name: 'e2e-real-v6', version: '0.0.1' } },
    },
  })
  if (init.status() !== 200) return { status: init.status(), headers, tools: [] as string[] }
  const initReply = parseMessages(init.headers()['content-type'], await init.text()).find((m) => m.id === 1)
  const sessionHeaders: Record<string, string> = { ...headers }
  const sid = init.headers()['mcp-session-id']
  if (sid) sessionHeaders['Mcp-Session-Id'] = sid
  if (initReply?.result?.protocolVersion) sessionHeaders['MCP-Protocol-Version'] = initReply.result.protocolVersion
  await request.post(`${baseUrl}/mcp`, { headers: sessionHeaders, data: { jsonrpc: '2.0', method: 'notifications/initialized' } })
  const list = await request.post(`${baseUrl}/mcp`, { headers: sessionHeaders, data: { jsonrpc: '2.0', id: 2, method: 'tools/list' } })
  const listReply = parseMessages(list.headers()['content-type'], await list.text()).find((m) => m.id === 2)
  const tools = ((listReply?.result?.tools ?? []) as Array<{ name: string }>).map((t) => t.name)
  return { status: list.status(), headers: sessionHeaders, tools }
}

function lanIp(): string | null {
  for (const list of Object.values(os.networkInterfaces())) {
    for (const ni of list ?? []) {
      if (ni.family === 'IPv4' && !ni.internal) return ni.address
    }
  }
  return null
}

test('未登录：纯读业务 GET 与严格纯读 POST 匿名可达，团队/配置/用户/带写副作用 GET/写操作 401', async ({ request }) => {
  // 纯读业务 GET 匿名可达
  for (const path of [
    '/api/v2/knowledge-graph/projects',
    '/api/projects/list',
    '/api/workbench/items',
    '/api/ram/health',
    `/api/architecture-diagnosis/report?projectPaths=${encodeURIComponent(TARGET_PATH)}&persist=false`,
  ]) {
    const res = await request.get(`${BACKEND}${path}`)
    expect(res.status(), `匿名纯读 GET ${path}`).toBe(200)
  }

  // 严格纯读 POST 匿名可达（不返回 401 / 403）
  const anonVars = await request.post(`${BACKEND}/api/prompts/extract-variables`, { data: { template: 'hello #{name}' } })
  expect(anonVars.status(), '匿名纯读 POST /api/prompts/extract-variables').toBe(200)
  const anonChatList = await request.post(`${BACKEND}/api/chat/_list`)
  expect(anonChatList.status(), '匿名纯读 POST /api/chat/_list').toBe(200)
  const anonVec = await request.post(`${BACKEND}/api/vector-search/v2`, {
    data: { query: 'UserController', projectPaths: [TARGET_PATH], topK: 3 },
  })
  expect(anonVec.status(), '匿名纯读 POST /api/vector-search/v2').not.toBe(401)
  expect(anonVec.status(), '匿名纯读 POST /api/vector-search/v2').not.toBe(403)

  // 依赖身份的团队读、系统配置读、敏感管理读、带写副作用 GET 未登录 401
  for (const path of [
    '/api/team/projects',
    '/api/settings/config',
    '/api/users',
    `/api/architecture-diagnosis/report?projectPaths=${encodeURIComponent(TARGET_PATH)}&persist=true`,
    `/api/git/commits?path=${encodeURIComponent(TARGET_PATH)}`,
  ]) {
    const res = await request.get(`${BACKEND}${path}`)
    expect(res.status(), `未登录受保护 GET ${path}`).toBe(401)
  }

  // 写操作与外部探活 POST 未登录 401
  const anonWrite = await request.post(`${BACKEND}/api/ram/sessions`, { data: { rawInput: 'anon', projectPath: TARGET_PATH } })
  expect(anonWrite.status(), '未登录写 POST /api/ram/sessions').toBe(401)
  const anonProbe = await request.post(`${BACKEND}/api/workbench/intranet/test-connection/codehub`, { data: {} })
  expect(anonProbe.status(), '未登录外部探活 POST').toBe(401)
})

test('MCP 面：回环全量但不含 act_*，非回环拿不到全量面，带管理员令牌也调不到动作工具', async ({ request }) => {
  const token = await loginToken(request)
  const sessionsBefore = ((await api(request, token, 'GET', '/api/ram/sessions?limit=50')).body?.data ?? []) as Array<{ sessionId: string }>

  // 回环：全量面
  const loop = await openMcp(request, BACKEND)
  expect(loop.status, '回环 initialize + tools/list').toBe(200)
  for (const name of FULL_FACE_ONLY) {
    expect(loop.tools, '回环是全量面').toContain(name)
  }
  expect(loop.tools.filter((n) => n.startsWith('act_')), '回环面不含任何 act_*（T2.3）').toEqual([])
  expect(loop.tools.length).toBeGreaterThanOrEqual(38)

  // 回环 + 管理员令牌：5 个动作工具都是「工具不存在」，且不会建出 RAM 会话
  for (const name of FORMER_ACTION_TOOLS) {
    const call = await request.post(`${BACKEND}/mcp`, {
      headers: { ...loop.headers, 'X-Scope-Token': token },
      data: { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name, arguments: { raw_input: 'e2e', project_path: TARGET_PATH } } },
    })
    const text = await call.text()
    const reply = parseMessages(call.headers()['content-type'], text).find((m) => m.id === 3)
    expect(call.status() !== 200 || !!reply?.error || !!reply?.result?.isError, `${name} 应调不到（HTTP ${call.status()}）${text.slice(0, 160)}`).toBeTruthy()
  }
  const sessionsAfter = ((await api(request, token, 'GET', '/api/ram/sessions?limit=50')).body?.data ?? []) as Array<{ sessionId: string }>
  expect(sessionsAfter.map((s) => s.sessionId).sort(), '调动作工具没有建出 RAM 会话').toEqual(sessionsBefore.map((s) => s.sessionId).sort())

  // 非回环来源（本机的局域网地址）：拿不到全量面——要么被拒，要么最多是只读面
  const lan = lanIp()
  test.info().annotations.push({ type: 'lan-ip', description: lan ?? 'none' })
  if (lan) {
    const outside = await openMcp(request, `http://${lan}:8080`)
    for (const name of FULL_FACE_ONLY) {
      expect(outside.tools, `非回环来源看不到 ${name}（HTTP ${outside.status}）`).not.toContain(name)
    }
    expect(outside.tools.filter((n) => n.startsWith('act_')), '非回环来源看不到 act_*').toEqual([])
  }
})

test('SSE 票据：工作流 v2 事件流能换票、带票能打开（2026-12-08 回归：此前白名单漏了 v2 前缀）', async ({ request }) => {
  const token = await loginToken(request)
  for (const path of ['/api/v2/workflow/sessions/no-such-session/stream', '/api/ram/sessions/no-such-session/stream']) {
    const minted = await api(request, token, 'POST', '/api/auth/sse-ticket', { path })
    expect(minted.body?.code ?? minted.status, `${path} 允许换票`).toBe(200)
    const ticket = String(minted.body?.data?.ticket ?? '')
    expect(ticket, '换到票据').toBeTruthy()

    // 用全局 fetch：响应头一到就能读状态码（流会一直开着，不能用等完整正文的请求上下文）
    const opened = await fetch(`${BACKEND}${path}?afterSeq=0&ticket=${encodeURIComponent(ticket)}`, {
      headers: { Accept: 'text/event-stream' }, signal: AbortSignal.timeout(8_000),
    }).catch((e: Error) => e)
    expect(opened instanceof Response, `${path} 带票打开流应收到响应头（${opened instanceof Error ? opened.message : ''}）`).toBeTruthy()
    const status = (opened as Response).status
    test.info().annotations.push({ type: 'sse-open', description: `${path} → HTTP ${status}` })
    expect(status, `${path} 带票打开流不应是 401`).not.toBe(401)
    ;(opened as Response).body?.cancel().catch(() => undefined)
  }
})

/** 在页面里用浏览器原生 WebSocket 探测一次握手：返回 open / error / timeout（不回传地址，地址里带令牌）。 */
function probeSocket(page: import('@playwright/test').Page, path: string, token = '') {
  return page.evaluate(([p, t]) => new Promise<string>((resolve) => {
    const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
    const joiner = p.includes('?') ? '&' : '?'
    const ws = new WebSocket(t ? `${protocol}//${location.host}${p}${joiner}token=${encodeURIComponent(t)}` : `${protocol}//${location.host}${p}`)
    const timer = setTimeout(() => { ws.close(); resolve('timeout') }, 8_000)
    ws.onopen = () => { clearTimeout(timer); ws.close(); resolve('open') }
    ws.onerror = () => { clearTimeout(timer); resolve('error') }
  }), [path, token] as const)
}

test('WebSocket 握手鉴权（浏览器原生连接，五个端点）：带登录令牌能连，不带令牌被拒', async ({ page, request }) => {
  const token = await loginToken(request)
  const member = await memberToken(request)
  await openWithToken(page, token, '/workbench')
  // 与前端四个 composable 实际使用的地址同形（含查询参数的写法）
  const endpoints = [
    '/ws/apm', '/ws/ram-chat?sessionId=no-such-session', '/ws/log-analysis?reportId=1',
    '/ws/log-followup?sessionId=no-such-session', '/ws/agent',
  ]
  for (const path of endpoints) {
    const name = path.split('?')[0]
    expect(await probeSocket(page, path, token), `${name} 带管理员令牌应能连上`).toBe('open')
    expect(await probeSocket(page, path, member), `${name} 带成员令牌应能连上`).toBe('open')
    expect(await probeSocket(page, path), `${name} 不带令牌应被拒`).not.toBe('open')
    expect(await probeSocket(page, path, 'not-a-jwt'), `${name} 带无效令牌应被拒`).not.toBe('open')
  }
})

test('项目注册表 + 路径翻译层：真实库上建临时项目、翻译校验、成员任命，用完删除', async ({ request }) => {
  const token = await loginToken(request)
  const member = await memberToken(request)
  const suffix = Date.now().toString(36)

  // ── 建项目（登记 canonical_root 指向夹具仓库） ──
  const created = await api(request, token, 'POST', '/api/team/projects', {
    name: `e2e-v6-${suffix}`, codehubUrl: 'https://codehub.example.com/e2e-v6', canonicalRoot: TARGET_PATH, gitBranchDefault: 'master',
  })
  expect(created.status, `创建项目 ${JSON.stringify(created.body)?.slice(0, 160)}`).toBe(200)
  const projectId = String(created.body?.data?.id)
  expect(projectId.length, 'projectId 稳定生成').toBeGreaterThan(10)

  try {
    const detail = await api(request, token, 'GET', `/api/team/projects/${projectId}`)
    expect(detail.status, '项目详情').toBe(200)
    // 登记时原样保存（斜杠是否归一由仓库路径归一器决定，两种写法都算登记成功）
    expect([TARGET_PATH, TARGET_PATH.replace(/\//g, '\\')], 'canonical_root 登记成功')
      .toContain(String(detail.body?.data?.canonicalRoot).replace(/\\+$/, ''))

    // ── 路径翻译层：仓库相对路径可翻译；.. 与绝对路径入口拒绝 ──
    const ok = await api(request, token, 'GET', `/api/team/projects/${projectId}/paths/resolve?path=src/main/java`)
    expect(ok.body?.code ?? ok.status, '相对路径翻译').toBe(200)
    expect(ok.body?.data?.resolutions?.[0]?.relativePath, '回执是仓库相对路径').toBe('src/main/java')
    for (const bad of ['../etc/passwd', encodeURIComponent('C:/Windows')]) {
      const rejected = await api(request, token, 'GET', `/api/team/projects/${projectId}/paths/resolve?path=${bad}`)
      expect(rejected.body?.code ?? rejected.status, `${decodeURIComponent(bad)} 应被拒绝`).toBe(400)
    }
    const lookup = await api(request, token, 'GET', `/api/team/projects/${projectId}/graph/file?path=src/main/java/com/huawei/hisi/demo/User.java`)
    expect(lookup.body?.code ?? lookup.status, '图谱文件查询可通（未收录也返回 200 + found:false）').toBe(200)
    expect(lookup.body?.data?.found, '未收录的路径 found=false').toBe(false)

    // ── 成员：不在项目里的成员读不到翻译层（403）；被任命为成员后可读 ──
    const users = await api(request, token, 'GET', '/api/users')
    const me = ((users.body?.data ?? []) as Array<{ id: string; username: string }>).find((u) => u.username === E2E_MEMBER_USERNAME)
    expect(me, '成员账号存在').toBeTruthy()
    const denied = await api(request, member, 'GET', `/api/team/projects/${projectId}/graph/file?path=src/main/java`)
    expect(denied.body?.code ?? denied.status, '非本项目成员查询该项目被拒绝（不落到图查询）').toBe(403)
    const appointed = await api(request, token, 'POST', `/api/team/projects/${projectId}/members`, { userId: me!.id, role: 'MEMBER' })
    expect(appointed.status, `任命成员 ${JSON.stringify(appointed.body)?.slice(0, 160)}`).toBe(200)
    const granted = await api(request, member, 'GET', `/api/team/projects/${projectId}/paths/resolve?path=src/main/java`)
    expect(granted.body?.code ?? granted.status, '项目成员可读翻译层').toBe(200)
  } finally {
    const removed = await api(request, token, 'DELETE', `/api/team/projects/${projectId}`)
    expect(removed.status, '清理临时项目').toBe(200)
    // 注册表的「不存在」是 HTTP 200 + body.code 404
    expect((await api(request, token, 'GET', `/api/team/projects/${projectId}`)).body?.code, '删除后详情 404').toBe(404)
  }
})

test('成员直接调写接口 403、读接口 200', async ({ request }) => {
  const member = await memberToken(request)

  const writes: Array<[string, string, unknown?]> = [
    ['POST', '/api/ram/sessions', { rawInput: 'e2e 不应建出会话', projectPath: TARGET_PATH }],
    ['POST', `/api/knowledge-graph/tasks/generate?projectPath=${encodeURIComponent(TARGET_PATH)}`],
    ['POST', '/api/team/projects', { name: 'e2e-hack' }],
    ['PUT', `/api/glossary/no-such-id`, { term: 'x' }],
  ]
  for (const [method, path, data] of writes) {
    const res = await api(request, member, method as 'GET' | 'POST' | 'PUT', path, data)
    expect(res.status, `${method} ${path.split('?')[0]} 成员应 403`).toBe(403)
  }
  const users = await api(request, member, 'GET', '/api/users')
  expect(users.status, '成员读用户列表应 403').toBe(403)

  expect((await api(request, member, 'GET', '/api/v2/knowledge-graph/projects')).status, '成员可读图谱项目列表').toBe(200)
  expect((await api(request, member, 'GET', '/api/ram/sessions?limit=1')).status, '成员可读需求会话').toBe(200)

  // 按读写语义区分（而非按 GET/POST）：纯读 POST 成员放行，带写副作用 GET 成员 403
  const extractVars = await api(request, member, 'POST', '/api/prompts/extract-variables', { template: 'hello #{name}' })
  expect(extractVars.status, '成员可调纯读 POST /api/prompts/extract-variables').toBe(200)
  const vecSearch = await api(request, member, 'POST', '/api/vector-search/v2', { query: 'UserController', projectPaths: [TARGET_PATH], topK: 3 })
  expect(vecSearch.status, '成员可调纯读 POST /api/vector-search/v2').not.toBe(403)
  const chatList = await api(request, member, 'POST', '/api/chat/_list')
  expect(chatList.status, '成员可调纯读 POST /api/chat/_list').toBe(200)

  const saveSnap = await api(request, member, 'GET', `/api/architecture-diagnosis/report?projectPaths=${encodeURIComponent(TARGET_PATH)}&persist=true`)
  expect(saveSnap.status, '带写副作用的 GET 保存快照（persist=true）成员应 403').toBe(403)
  const readReport = await api(request, member, 'GET', `/api/architecture-diagnosis/report?projectPaths=${encodeURIComponent(TARGET_PATH)}&persist=false`)
  expect(readReport.status, '纯读 GET 架构诊断报告（persist=false）成员应放行').toBe(200)
  const gitCommits = await api(request, member, 'GET', `/api/git/commits?path=${encodeURIComponent(TARGET_PATH)}`)
  expect(gitCommits.status, '带 git fetch 副作用的 GET /api/git/commits 成员应 403').toBe(403)
})
