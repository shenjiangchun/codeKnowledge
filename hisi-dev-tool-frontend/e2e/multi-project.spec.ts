import { test, expect, type APIRequestContext } from '@playwright/test'
import { e2ePassword, E2E_USERNAME } from './helpers/credentials'

/**
 * v8 多仓入参 E2E：针对「过去只支持单仓 / 本轮改造成多仓」的能力，用真实多仓输入验证接口输出是否正确。
 *
 * 做法：用管理员创建临时团队项目并绑定两个有图谱数据的真实仓库（复用已有仓库根，确定性 repoId 不变），
 * 之后所有请求都用 projectId / repoId / 物理路径 / projectPaths 多仓入参；结束后删除临时项目。
 * 默认套件 5 个浏览器项目各跑一次、数据互相隔离（唯一后缀），全部为无模型算力请求。
 */
const BACKEND = 'http://localhost:8080'

function qs(params: Record<string, string | string[]>): string {
  const p = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (Array.isArray(v)) v.forEach((x) => p.append(k, x))
    else p.set(k, v)
  }
  return p.toString()
}

async function api(
  request: APIRequestContext,
  token: string,
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  data?: unknown,
): Promise<{ status: number; body: any }> {
  const resp = await request.fetch(`${BACKEND}${path}`, {
    method,
    data,
    headers: { Authorization: `Bearer ${token}` },
    timeout: 180_000,
  })
  const body = await resp.json().catch(() => undefined)
  return { status: resp.status(), body }
}

test.describe('v8 多仓入参（所有过去单仓 → 多仓适配的功能）', () => {
  test.describe.configure({ timeout: 180_000 })
  let token = ''
  let projectId = ''
  let repoA = ''
  let repoB = ''
  let rootA = ''
  let rootB = ''
  let entry: Record<string, any> = {}
  let suffix = ''

  test.beforeAll(async ({ request }) => {
    test.setTimeout(180_000)
    const login = await request.post(`${BACKEND}/api/auth/login`, {
      data: { username: E2E_USERNAME, password: e2ePassword() },
    })
    expect(login.ok(), '登录接口应成功').toBeTruthy()
    token = (await login.json()).data.token
    suffix = `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`

    // 创建临时多仓团队项目
    const created = await api(request, token, 'POST', '/api/team/projects', {
      name: `多仓E2E-${suffix}`,
      visibility: 'TEAM',
    })
    expect(created.body?.code, `创建临时项目失败: ${JSON.stringify(created.body)}`).toBe(200)
    projectId = created.body.data.id

    // 从身份目录找有图谱数据且可绑定的两个真实仓库
    const identity = await api(request, token, 'GET', '/api/v8/identity')
    expect(identity.status).toBe(200)
    expect(identity.body.data.mode).toBe('id')
    const seen = new Set<string>()
    const candidates: Array<{ repoId: string; root: string; name: string }> = []
    for (const r of identity.body.data.repos || []) {
      if (!r.canonicalRoot || seen.has(r.repoId) || !r.repoId?.startsWith('repo_')) continue
      seen.add(r.repoId)
      candidates.push({ repoId: r.repoId, root: r.canonicalRoot, name: r.repositoryName || r.repoId })
    }
    const withData: typeof candidates = []
    for (const c of candidates) {
      const st = await api(request, token, 'GET', `/api/knowledge-graph/status?${qs({ projectPath: c.repoId })}`)
      const d = st.body?.data || {}
      if ((Number(d.methodNodeCount) || 0) > 0) withData.push(c)
    }
    expect(withData.length, '至少需要两个有知识图谱数据的仓库').toBeGreaterThanOrEqual(2)
    const bound: typeof candidates = []
    for (const c of withData) {
      if (bound.length >= 2) break
      if (bound.some((b) => b.repoId === c.repoId)) continue
      const r = await api(request, token, 'POST', `/api/team/projects/${projectId}/repositories`, {
        repositoryName: c.name,
        canonicalRoot: c.root,
        primary: bound.length === 0,
      })
      if (r.body?.data?.success === true) bound.push(c)
    }
    expect(bound.length, '需要能绑定两个可用的真实仓库目录').toBe(2)
    repoA = bound[0].repoId
    repoB = bound[1].repoId
    rootA = bound[0].root
    rootB = bound[1].root

    // 绑定后身份目录里 projectId 展开两个仓库
    const after = await api(request, token, 'GET', '/api/v8/identity')
    const mine = (after.body.data.repos || []).filter((r: any) => r.projectId === projectId)
    expect(new Set(mine.map((r: any) => r.repoId))).toEqual(new Set([repoA, repoB]))
    expect(after.body.data.warnings).toBeDefined()
  })

  test.afterAll(async ({ request }) => {
    if (!projectId || !token) return
    const r = await api(request, token, 'DELETE', `/api/team/projects/${projectId}`)
    expect([200, 404]).toContain(r.status)
  })

  test('身份与项目展开：projectId 解析为两个 repoId（含物理路径兼容）', async ({ request }) => {
    const byProject = await api(request, token, 'GET', `/api/knowledge-graph/status?${qs({ projectPath: projectId })}`)
    const byRepos = await api(request, token, 'GET', `/api/knowledge-graph/status?${qs({ projectPaths: [repoA, repoB] })}`)
    const byRoots = await api(request, token, 'GET', `/api/knowledge-graph/status?${qs({ projectPaths: [rootA.toUpperCase(), rootB] })}`)
    expect(byProject.body.code).toBe(200)
    expect(byRepos.body.code).toBe(200)
    expect(byRoots.body.code).toBe(200)
    for (const k of ['methodNodeCount', 'callRelationCount', 'entryPointCount', 'interfaceImplCount']) {
      expect(Number(byProject.body.data[k])).toBe(Number(byRepos.body.data[k]))
      expect(Number(byRoots.body.data[k])).toBe(Number(byRepos.body.data[k]))
    }
    // 多仓合并输出 = 两个单仓输出之和
    const a = (await api(request, token, 'GET', `/api/knowledge-graph/status?${qs({ projectPath: repoA })}`)).body.data
    const b = (await api(request, token, 'GET', `/api/knowledge-graph/status?${qs({ projectPath: repoB })}`)).body.data
    const combined = byRepos.body.data
    expect(Number(combined.methodNodeCount)).toBe(Number(a.methodNodeCount) + Number(b.methodNodeCount))
    expect(Number(combined.entryPointCount)).toBe(Number(a.entryPointCount) + Number(b.entryPointCount))
    expect(Number(combined.callRelationCount)).toBe(Number(a.callRelationCount) + Number(b.callRelationCount))
  })

  test('知识图谱多仓查询：V1/V2 全部查询端点输出正确（含 projectId 展开）', async ({ request }) => {
    const multi = qs({ projectPaths: [repoA, repoB] })
    // 入口点合并：总数 = 两仓之和，且结果覆盖两个仓库；取一个入口供后续链路查询
    const ea = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-points?${qs({ projectPaths: [repoA], pageSize: 500 })}`)).body.data
    const eb = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-points?${qs({ projectPaths: [repoB], pageSize: 500 })}`)).body.data
    const eab = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-points?${multi}&pageSize=500`)).body.data
    expect(Number(eab.total)).toBe(Number(ea.total) + Number(eb.total))
    const entryProjects = new Set(eab.items.map((x: any) => x.projectPath))
    expect(entryProjects.has(repoA)).toBe(true)
    expect(entryProjects.has(repoB)).toBe(true)
    entry = eab.items.find((x: any) => x.projectPath === repoB) || eab.items[0]

    // 入口类型合并 = 两个单仓的并集
    const typesA = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-types?${qs({ projectPaths: [repoA] })}`)).body.data as string[]
    const typesB = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-types?${qs({ projectPaths: [repoB] })}`)).body.data as string[]
    const typesAB = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-types?${multi}`)).body.data as string[]
    expect(new Set(typesAB)).toEqual(new Set([...typesA, ...typesB]))

    // 类列表：多仓合并结果 = 两个单仓结果的并集（不同仓库可能有同名类，按集合比较）
    const classesA = (await api(request, token, 'GET', `/api/v2/knowledge-graph/classes?${qs({ projectPaths: [repoA], pageSize: 5000 })}`)).body.data
    const classesB = (await api(request, token, 'GET', `/api/v2/knowledge-graph/classes?${qs({ projectPaths: [repoB], pageSize: 5000 })}`)).body.data
    const classesAB = (await api(request, token, 'GET', `/api/v2/knowledge-graph/classes?${multi}&pageSize=5000`)).body.data
    expect(new Set(classesAB.items)).toEqual(new Set([...classesA.items, ...classesB.items]))
    expect(Number(classesAB.total)).toBe(new Set([...classesA.items, ...classesB.items]).size)
    const classesV1 = (await api(request, token, 'GET', `/api/knowledge-graph/classes?${qs({ projectPath: projectId, pageSize: 5000 })}`)).body.data
    expect(new Set(classesV1.items)).toEqual(new Set(classesAB.items))
    expect(Number(classesV1.total)).toBe(Number(classesAB.total))

    // 入口标识字段：className/methodName 在 entryInfo JSON 里
    let info: any = {}
    try { info = JSON.parse(entry.entryInfo || '{}') } catch { /* ignore */ }
    const className = String(info.className || '')
    const methodName = String(info.methodName || '')
    expect(className, '入口 className 应可解析').toBeTruthy()
    expect(methodName, '入口 methodName 应可解析').toBeTruthy()
    const nodeId = String(entry.methodNodeId || entry.nodeId || '')
    const entryKey = String(entry.entryKey || '')
    expect(nodeId).toBeTruthy()
    expect(entryKey).toBeTruthy()

    // 方法搜索：多仓合并结果 = 两个单仓结果并集（按 nodeId）
    const kw = className.split('.').pop() || className
    const sa = (await api(request, token, 'GET', `/api/v2/knowledge-graph/method/search?${qs({ keyword: kw, projectPaths: [repoA], limit: '200' })}`)).body.data as any[]
    const sb = (await api(request, token, 'GET', `/api/v2/knowledge-graph/method/search?${qs({ keyword: kw, projectPaths: [repoB], limit: '200' })}`)).body.data as any[]
    const sab = (await api(request, token, 'GET', `/api/v2/knowledge-graph/method/search?${qs({ keyword: kw, projectPaths: [repoA, repoB], limit: '200' })}`)).body.data as any[]
    expect(new Set(sab.map((x) => x.nodeId))).toEqual(new Set([...sa, ...sb].map((x) => x.nodeId)))

    // 方法详情 / 按类查询 / 调用链 / 爆炸半径 / 根入口（在包含目标类的仓库集合内查询）
    if (nodeId) {
      const detail = await api(request, token, 'GET', `/api/v2/knowledge-graph/method/detail?${qs({ nodeId, projectPaths: [repoA, repoB] })}`)
      expect(detail.body.code).toBe(200)
      const upstream = await api(request, token, 'GET', `/api/v2/knowledge-graph/call-chain/upstream?${qs({ nodeId, projectPaths: [repoA, repoB] })}`)
      expect(upstream.body.code).toBe(200)
      expect(Array.isArray(upstream.body.data.nodes)).toBeTruthy()
      const down = await api(request, token, 'GET', `/api/v2/knowledge-graph/call-chain/downstream?${qs({ nodeId, projectPaths: [repoA, repoB] })}`)
      expect(down.body.code).toBe(200)
      const blast = await api(request, token, 'GET', `/api/v2/knowledge-graph/blast-radius?${qs({ nodeId, projectPaths: [repoA, repoB] })}`)
      expect(blast.body.code).toBe(200)
    }
    if (className) {
      const byClass = await api(request, token, 'GET', `/api/v2/knowledge-graph/method/by-class?${qs({ className, projectPaths: [repoA, repoB] })}`)
      expect(byClass.body.code).toBe(200)
      expect(Array.isArray(byClass.body.data)).toBeTruthy()
    }
    if (entryKey) {
      const entryProject = String(entry.projectPath || repoB)
      const byKey = await api(request, token, 'GET', `/api/v2/knowledge-graph/call-chain/by-key?${qs({ entryKey, projectPath: entryProject, projectPaths: [repoA, repoB] })}`)
      expect(byKey.body.code).toBe(200)
      expect((byKey.body.data.nodes || []).length).toBeGreaterThan(0)
      const graph = await api(request, token, 'GET', `/api/v2/knowledge-graph/call-chain/graph?${qs({ entryKey, projectPath: entryProject, projectPaths: [repoA, repoB] })}`)
      expect(graph.body.code).toBe(200)
      expect((graph.body.data.nodes || []).length).toBeGreaterThan(0)
    }
    if (className && methodName) {
      const entryProject = String(entry.projectPath || repoB)
      const otherRepo = entryProject === repoA ? repoB : repoA
      // 多仓同名方法契约：未消歧命中跨仓同名方法 -> 400；projectPath 收窄 / nodeId 精确选择 -> 200
      const otherClass = (await api(request, token, 'GET', `/api/v2/knowledge-graph/method/by-class?${qs({ className, projectPaths: [otherRepo] })}`)).body.data as any[]
      const sameMethodInOtherRepo = Array.isArray(otherClass) && otherClass.some((m: any) => m.methodName === methodName)
      if (sameMethodInOtherRepo) {
        for (const [label, url] of [
          ['callees-tree', `/api/v2/knowledge-graph/callees-tree?${qs({ className, methodName, projectPaths: [repoA, repoB], crossService: 'false' })}`],
          ['root-entries', `/api/v2/knowledge-graph/root-entries?${qs({ className, methodName, projectPaths: [repoA, repoB], crossService: 'false' })}`],
          ['affecting', `/api/v2/knowledge-graph/call-chain/affecting?${qs({ className, methodName, projectPaths: [repoA, repoB] })}`],
        ]) {
          const amb = await api(request, token, 'GET', url)
          expect(amb.body.code, `${label} 未消歧应返回业务 400`).toBe(400)
          expect(String(amb.body.message)).toContain('多仓中存在同名方法')
          expect(String(amb.body.message)).toContain(entryProject)
          expect(String(amb.body.message)).toContain(otherRepo)
        }
      }
      const rootEntries = await api(request, token, 'GET', `/api/v2/knowledge-graph/root-entries?${qs({ className, methodName, projectPath: entryProject, projectPaths: [repoA, repoB], crossService: 'false' })}`)
      expect(rootEntries.body.code).toBe(200)
      const affecting = await api(request, token, 'GET', `/api/v2/knowledge-graph/call-chain/affecting?${qs({ className, methodName, projectPath: entryProject, projectPaths: [repoA, repoB] })}`)
      expect(affecting.body.code).toBe(200)
      expect(Array.isArray(affecting.body.data)).toBeTruthy()
      const callees = await api(request, token, 'GET', `/api/v2/knowledge-graph/callees-tree?${qs({ className, methodName, projectPath: entryProject, projectPaths: [repoA, repoB], maxDepth: '3' })}`)
      expect(callees.body.code).toBe(200)
      if (nodeId) {
        const byNodeCallees = await api(request, token, 'GET', `/api/v2/knowledge-graph/callees-tree?${qs({ nodeId, projectPaths: [repoA, repoB], maxDepth: '3' })}`)
        expect(byNodeCallees.body.code).toBe(200)
        expect(byNodeCallees.body.data.entryId).toBe(nodeId)
        const byNodeRoot = await api(request, token, 'GET', `/api/v2/knowledge-graph/root-entries?${qs({ nodeId, projectPaths: [repoA, repoB], crossService: 'false' })}`)
        expect(byNodeRoot.body.code).toBe(200)
        const byNodeAffecting = await api(request, token, 'GET', `/api/v2/knowledge-graph/call-chain/affecting?${qs({ nodeId, projectPaths: [repoA, repoB] })}`)
        expect(byNodeAffecting.body.code).toBe(200)
      }
    }

    // 其余多仓查询端点：全部应 200 且结构正确
    const okList: Array<[string, string]> = [
      ['bridge-stats', `/api/v2/knowledge-graph/bridge-stats?${multi}`],
      ['bridges/HTTP', `/api/v2/knowledge-graph/bridges/by-type?${qs({ bridgeType: 'HTTP', projectPaths: [repoA, repoB] })}`],
      ['dashboard', `/api/v2/knowledge-graph/dashboard?${multi}`],
      ['dsm', `/api/v2/knowledge-graph/dsm?${multi}`],
      ['package-cycles', `/api/v2/knowledge-graph/package-cycles?${multi}`],
      ['package-dependencies', `/api/v2/knowledge-graph/package-dependencies?${multi}`],
      ['class-layer-violations', `/api/v2/knowledge-graph/class-layer-violations?${multi}`],
      ['layer-domain-matrix', `/api/v2/knowledge-graph/layer-domain-matrix?${multi}`],
      ['service-topology', `/api/v2/knowledge-graph/service-topology?${multi}`],
      ['entry-points/grouped', `/api/v2/knowledge-graph/entry-points/grouped?${multi}&pageSize=5`],
      ['status/batch', `/api/v2/knowledge-graph/status/batch?${multi}`],
      ['architecture-analysis/status', `/api/v2/knowledge-graph/architecture-analysis/status?${multi}`],
      ['frontend-backend/edges', `/api/knowledge-graph/frontend-backend/edges?${multi}`],
      ['cross-service/edges', `/api/knowledge-graph/cross-service/edges?${multi}`],
      ['v1-classes(projectId)', `/api/knowledge-graph/classes?${qs({ projectPath: projectId })}`],
      ['v1-entry-points', `/api/knowledge-graph/entry-points?${qs({ projectPaths: [repoA, repoB] })}`],
      ['v1-status(projectId)', `/api/knowledge-graph/status?${qs({ projectPath: projectId })}`],
    ]
    for (const [label, url] of okList) {
      const r = await api(request, token, 'GET', url)
      expect(r.status, `${label} HTTP`).toBe(200)
      expect(r.body?.code, `${label} code (${JSON.stringify(r.body).slice(0, 160)})`).toBe(200)
    }
    // git-status 返回 ResponseEntity 原始 map（无 code 包装）
    const gitStatus = await api(request, token, 'GET', `/api/v2/knowledge-graph/git-status?${multi}`)
    expect(gitStatus.status).toBe(200)
    expect(gitStatus.body).toBeTruthy()
    const dsm = (await api(request, token, 'GET', `/api/v2/knowledge-graph/dsm?${multi}`)).body.data
    expect((dsm.modules || []).length).toBeGreaterThan(0)
    const pkg = (await api(request, token, 'GET', `/api/v2/knowledge-graph/package-dependencies?${multi}`)).body.data
    expect((pkg.nodes || []).length).toBeGreaterThan(0)
    const grouped = (await api(request, token, 'GET', `/api/v2/knowledge-graph/entry-points/grouped?${multi}&pageSize=5`)).body.data
    expect(Number(grouped.total)).toBeGreaterThan(0)
    const dashboard = (await api(request, token, 'GET', `/api/v2/knowledge-graph/dashboard?${multi}`)).body.data
    expect(String(dashboard.kpis?.totalMethods)).toBeTruthy()

    // 批量/状态类（逗号分隔多路径）
    const tasks = await request.get(`${BACKEND}/api/knowledge-graph/tasks/status?${qs({ projectPaths: `${repoA},${repoB}` })}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    expect(tasks.status()).toBe(200)
    expect(Array.isArray(await tasks.json())).toBeTruthy()
    const vec = await api(request, token, 'GET', `/api/vector-generation/status/batch?${qs({ projectPaths: `${repoA},${repoB}` })}`)
    expect(vec.status).toBe(200)
    expect(vec.body.code).toBe(200)
    expect(Array.isArray(vec.body.data)).toBeTruthy()

    // 类自我网络需要 packages 参数
    if (className) {
      const pkgName = className.includes('.') ? className.substring(0, className.lastIndexOf('.')) : className
      const ego = await api(request, token, 'GET', `/api/v2/knowledge-graph/class-ego-net?${qs({ projectPaths: [repoA, repoB], packages: [pkgName] })}`)
      expect(ego.body.code).toBe(200)
      const egoV1 = await api(request, token, 'GET', `/api/knowledge-graph/class-ego-net?${qs({ projectPaths: [repoA, repoB], packages: [pkgName] })}`)
      expect(egoV1.body.code).toBe(200)
    }
  })

  test('术语表：多仓合并查询与 projectId 展开', async ({ request }) => {
    const tA = `e2e-term-a-${suffix}`
    const tB = `e2e-term-b-${suffix}`
    const created: number[] = []
    try {
      const ca = await api(request, token, 'POST', '/api/glossary', {
        projectPath: repoA, term: tA, synonym: `syn-${suffix}`,
      })
      expect(ca.body.code).toBe(200)
      expect(ca.body.data.projectPath).toBe(repoA)
      created.push(Number(ca.body.data.id))
      const cb = await api(request, token, 'POST', '/api/glossary', {
        projectPath: rootB, term: tB, synonym: `syn-b-${suffix}`,
      })
      expect(cb.body.code).toBe(200)
      expect(cb.body.data.projectPath).toBe(repoB)
      created.push(Number(cb.body.data.id))

      const byMulti = await api(request, token, 'GET', `/api/glossary?${qs({ projectPaths: [repoA, repoB] })}`)
      expect(byMulti.body.code).toBe(200)
      const terms = (byMulti.body.data as any[]).map((x) => x.term)
      expect(terms).toContain(tA)
      expect(terms).toContain(tB)

      const byProject = await api(request, token, 'GET', `/api/glossary?${qs({ projectPath: projectId })}`)
      expect(byProject.body.code).toBe(200)
      const projectTerms = (byProject.body.data as any[]).map((x) => x.term)
      expect(projectTerms).toContain(tA)
      expect(projectTerms).toContain(tB)

      const onlyA = await api(request, token, 'GET', `/api/glossary?${qs({ projectPath: repoA })}`)
      const aTerms = (onlyA.body.data as any[]).map((x) => x.term)
      expect(aTerms).toContain(tA)
      expect(aTerms).not.toContain(tB)
    } finally {
      for (const id of created) {
        await api(request, token, 'DELETE', `/api/glossary/${id}`)
      }
    }
  })

  test('日志拉取配置：projectPath 支持逗号分隔多仓（物理路径解析为 repoId）', async ({ request }) => {
    const appId = `v8-e2e-multi-${suffix}`
    try {
      const save = await api(request, token, 'POST', '/api/log/config', {
        appId,
        projectPath: `${rootA}, ${rootB}`,
        dslQuery: 'error',
        pullIntervalMinutes: 5,
        enabled: true,
      })
      expect(save.body.code).toBe(200)
      expect(save.body.data.projectPath).toBe(`${repoA},${repoB}`)
      const one = await api(request, token, 'GET', `/api/log/config/${appId}`)
      expect(one.body.code).toBe(200)
      expect(one.body.data.projectPath).toBe(`${repoA},${repoB}`)
    } finally {
      await api(request, token, 'DELETE', `/api/log/config/${appId}`)
    }
  })

  test('RAM 对话会话：多仓 projectPaths 创建/列表/归档', async ({ request }) => {
    const created = await api(request, token, 'POST', '/api/ram/chat/sessions', {
      projectPaths: [repoA, repoB],
      projectName: `多仓对话-${suffix}`,
    })
    expect(created.body.code).toBe(200)
    const sid = String(created.body.data.sessionId)
    expect(sid).toBeTruthy()
    const list = await api(request, token, 'GET', '/api/ram/chat/sessions')
    expect(list.body.code).toBe(200)
    const row = (list.body.data as any[]).find((s) => s.sessionId === sid)
    expect(row, '新建会话应出现在列表').toBeTruthy()
    expect(String(row.projectPath || '')).toContain(repoA)
    const deleted = await api(request, token, 'DELETE', `/api/ram/chat/${sid}`)
    expect(deleted.body.code).toBe(200)
  })

  test('架构诊断：多仓 report 输出覆盖两个仓库；快照历史按单仓限制返回 400', async ({ request }) => {
    const multi = qs({ projectPaths: [repoA, repoB], persist: 'false', language: 'zh' })
    const report = await api(request, token, 'GET', `/api/architecture-diagnosis/report?${multi}`)
    expect(report.body.code, `报告生成失败: ${JSON.stringify(report.body).slice(0, 200)}`).toBe(200)
    const projectPaths = report.body.data.projectPaths || []
    expect(projectPaths).toEqual(expect.arrayContaining([repoA, repoB]))
    expect(projectPaths.length).toBe(2)
    expect(report.body.data.chapters).toBeTruthy()

    // 快照历史是确实应当单仓的例外：多仓项目 ID 展开为多个仓库 → 400
    const multiSnap = await api(request, token, 'GET', `/api/architecture-diagnosis/snapshots?${qs({ scope: projectId, limit: '5' })}`)
    expect(multiSnap.body.code).toBe(400)
    const singleSnap = await api(request, token, 'GET', `/api/architecture-diagnosis/snapshots?${qs({ scope: repoA, limit: '5' })}`)
    expect(singleSnap.body.code).toBe(200)
    expect(Array.isArray(singleSnap.body.data.snapshots)).toBeTruthy()
  })
})
