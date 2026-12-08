import { expect, type APIRequestContext, type Page } from '@playwright/test'
import { E2E_MEMBER_USERNAME, E2E_USERNAME, e2eMemberPassword, e2ePassword } from '../../e2e/helpers/credentials'

/**
 * 真实环境 E2E 的公共部分：用真实接口登录（凭据来自环境变量或未入库的本地凭据文件，不写进仓库、不打印），
 * 把分析对象设为「选中的项目」，然后才打开页面。
 */
export const BACKEND = 'http://localhost:8080'

/**
 * 被分析的项目：test-projects/java-spring-test。
 *
 * 选它的唯一硬条件是「有向量」：需求分析的影响面节点依赖混合检索，没向量的项目上对任何查询都返回 0，
 * 那条流程必然失败，不能作为回归对象（2026-11-27 普查：20 个方法全部带 desc+code 向量）。
 * 它是独立的 git 仓库（4 个 Java 文件：UserController / UserService / UserServiceImpl / User），
 * 项目里有意留了一个缺陷给自动修复当靶子（见 UserServiceImpl.createUser 的注释）。
 * 之前用的 v4.0 后端有 4455 个节点但 0 向量，已全部迁走（V4_* 常量仅留给还没迁移的调用方）。
 */
export const TARGET_ROOT = 'C:/Users/47583/projects/hisi_dev_tool v5.0/test-projects'
export const TARGET_PROJECTS = [
  { name: 'java-spring-test', path: `${TARGET_ROOT}/java-spring-test` },
]
export const TARGET_NAME = TARGET_PROJECTS[0].name
export const TARGET_PATH = TARGET_PROJECTS[0].path

/** @deprecated v4.0 后端没有向量（4455 节点 / 0 向量），不能作为依赖检索的用例的被分析项目。 */
export const V4_ROOT = 'C:/Users/47583/projects/hisi_dev_tool v4.0'
/** @deprecated 同上。 */
export const V4_PROJECTS = [
  { name: 'hisi-dev-tool', path: `${V4_ROOT}/hisi-dev-tool` },
  { name: 'hisi-dev-tool-frontend', path: `${V4_ROOT}/hisi-dev-tool-frontend` },
  { name: 'hisi-mcp-server', path: `${V4_ROOT}/hisi-mcp-server` },
]
/** @deprecated 同上。 */
export const V4_BACKEND = V4_PROJECTS[0].path

/** 用真实接口登录，返回 token。 */
export async function loginToken(request: APIRequestContext): Promise<string> {
  const token = await tryLogin(request, E2E_USERNAME, e2ePassword())
  expect(token, '登录响应里没有 token').toBeTruthy()
  return token!
}

/** 登录失败时后端回 HTTP 200 + {code:401, data:null}，所以要看 data.token 而不是 HTTP 状态。 */
async function tryLogin(request: APIRequestContext, username: string, password: string): Promise<string | null> {
  const response = await request.post(`${BACKEND}/api/auth/login`, { data: { username, password } })
  const token = (await response.json().catch(() => undefined))?.data?.token
  return token ? String(token) : null
}

export async function loginTokenAs(request: APIRequestContext, username: string, password: string): Promise<string> {
  const token = await tryLogin(request, username, password)
  expect(token, `登录响应里没有 token（${username}）`).toBeTruthy()
  return token!
}

/**
 * v6 角色可见性验收用的普通成员（MEMBER）：固定账号名，口令取自本地凭据文件。
 * 后端没有「管理员建用户」的接口，账号不存在时走一次自助注册，之后每次都是登录。
 */
export async function memberToken(request: APIRequestContext): Promise<string> {
  const password = e2eMemberPassword()
  const existing = await tryLogin(request, E2E_MEMBER_USERNAME, password)
  if (existing) return existing
  const registered = await request.post(`${BACKEND}/api/auth/register`, { data: { username: E2E_MEMBER_USERNAME, password } })
  const fresh = await tryLogin(request, E2E_MEMBER_USERNAME, password)
  expect(fresh, `成员账号登录失败且注册不成功（注册 HTTP ${registered.status()} ${JSON.stringify(await registered.json().catch(() => undefined))?.slice(0, 120)}）`).toBeTruthy()
  return fresh!
}

/** 带登录态与分析项目打开页面（token 与选中项目在页面脚本执行前写入 localStorage）。 */
export async function openAsAdmin(page: Page, request: APIRequestContext, path: string) {
  const token = await loginToken(request)
  await openWithToken(page, token, path)
}

export async function openWithToken(page: Page, token: string, path: string) {
  await page.addInitScript(
    ([token, projects]) => {
      localStorage.setItem('hisi-token', token as string)
      localStorage.setItem('hisi-selected-projects', JSON.stringify(projects))
    },
    [token, TARGET_PROJECTS] as const,
  )
  await page.goto(path)
}

/** 以普通成员身份打开页面。 */
export async function openAsMember(page: Page, request: APIRequestContext, path: string) {
  await openWithToken(page, await memberToken(request), path)
}

/** 带登录头的后端请求。timeoutMs 用于后端启动后的首次调用（一次性初始化，可能明显偏慢）。 */
export async function api(request: APIRequestContext, token: string, method: 'GET' | 'POST' | 'PUT' | 'DELETE' | 'PATCH', path: string, data?: unknown, timeoutMs?: number) {
  const response = await request.fetch(`${BACKEND}${path}`, { method, data, headers: { Authorization: `Bearer ${token}` }, timeout: timeoutMs })
  const body = await response.json().catch(() => undefined)
  return { status: response.status(), body }
}

export interface SocketTrace {
  path: string
  /** 地址里带了登录令牌（后端 JwtHandshakeInterceptor 只认 token 查询参数） */
  hasToken: boolean
  received: number
  sent: number
  errors: string[]
  closed: boolean
}

/**
 * 记录页面建立的 WebSocket 连接（按路径过滤），须在打开页面前调用。
 * 不保存完整地址：地址里带着长期登录令牌，断言失败时不能把它打进测试日志。
 *
 * 2026-12-08 全量 E2E 实测：T1.4 接上握手鉴权后前端一直没带令牌，四条实时通道握手全部被拒，
 * 而 Agent 会话的等待函数有「两分钟没进展就刷新页面」的兜底——用例照样通过，实时通道其实早就断了。
 */
export function watchSockets(page: Page, pathPattern: RegExp): SocketTrace[] {
  const sockets: SocketTrace[] = []
  page.on('websocket', (socket) => {
    const url = new URL(socket.url())
    if (!pathPattern.test(url.pathname)) return
    const trace: SocketTrace = { path: url.pathname, hasToken: url.searchParams.has('token'), received: 0, sent: 0, errors: [], closed: false }
    sockets.push(trace)
    socket.on('framereceived', () => { trace.received++ })
    socket.on('framesent', () => { trace.sent++ })
    socket.on('socketerror', (e) => trace.errors.push(String(e)))
    socket.on('close', () => { trace.closed = true })
  })
  return sockets
}

/** 等某个路径的 WebSocket 至少收到 n 帧（后端在连接建立时会先推一条 connected 控制消息）。 */
export async function waitForSocketFrames(sockets: SocketTrace[], path: string, frames: number, timeoutMs: number): Promise<SocketTrace> {
  const deadline = Date.now() + timeoutMs
  for (;;) {
    const trace = sockets.filter((s) => s.path === path).sort((a, b) => b.received - a.received)[0]
    if (trace && trace.received >= frames) return trace
    if (Date.now() > deadline) {
      throw new Error(`等待 WebSocket ${path} 收到 ${frames} 帧超时，实际：${JSON.stringify(sockets.filter((s) => s.path === path))}`)
    }
    await new Promise((resolve) => setTimeout(resolve, 500))
  }
}

/** 每隔几秒检查一次，直到条件成立或超时；返回满足条件的值。模型调用的耗时以分钟计。 */
export async function waitFor<T>(
  probe: () => Promise<T>,
  done: (value: T) => boolean,
  timeoutMs: number,
  label: string,
): Promise<T> {
  const deadline = Date.now() + timeoutMs
  let last: T | undefined
  let lastLog = 0
  for (;;) {
    last = await probe()
    if (done(last)) return last
    if (Date.now() > deadline) {
      throw new Error(`等待「${label}」超时（${Math.round(timeoutMs / 60000)} 分钟），最后状态：${JSON.stringify(last)?.slice(0, 300)}`)
    }
    if (Date.now() - lastLog > 60_000) {
      lastLog = Date.now()
      console.log(`[wait] ${label}: ${JSON.stringify(last)?.slice(0, 160)}`)
    }
    await new Promise((resolve) => setTimeout(resolve, 10_000))
  }
}
