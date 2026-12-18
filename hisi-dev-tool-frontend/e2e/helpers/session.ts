import { expect, type Page, type APIRequestContext } from '@playwright/test'
import { E2E_USERNAME, e2ePassword } from './credentials'

/**
 * 默认 E2E 套件的公共部分：用真实接口登录（凭据来自环境变量或未入库的本地凭据文件，不写进仓库、不打印），
 * 把分析对象设为「选中的项目」，然后才打开页面。与 e2e-real/helpers/real.ts 同口径，只做无算力用例。
 */
export const BACKEND = 'http://localhost:8080'

/** 被选中的项目：默认 test-projects/java-spring-test（独立 git 仓，页面路由守卫要求有已选项目）。
 * 大项目数据源回归时用环境变量覆盖（如 HISI_E2E_PROJECT_NAME='hisi_dev_tool v5.0'
 * HISI_E2E_PROJECT_PATH='C:/Users/47583/projects/hisi_dev_tool v5.0'）。 */
export const TARGET_PROJECT = {
  name: process.env.HISI_E2E_PROJECT_NAME ?? 'java-spring-test',
  path: process.env.HISI_E2E_PROJECT_PATH
    ?? 'C:/Users/47583/projects/hisi_dev_tool v5.0/test-projects/java-spring-test',
}

/** 用真实接口登录，返回 token。 */
export async function loginToken(request: APIRequestContext): Promise<string> {
  const response = await request.post(`${BACKEND}/api/auth/login`, {
    data: { username: E2E_USERNAME, password: e2ePassword() },
  })
  expect(response.ok(), 'login should succeed').toBeTruthy()
  const body = await response.json()
  const token = body.data?.token ?? body.token
  if (!token) throw new Error('login returned no token')
  return token
}

/** 注入登录态与已选项目后打开页面（绕开 UI 登录，页面级用例专用）。 */
export async function openAsAdmin(page: Page, request: APIRequestContext, path: string) {
  const token = await loginToken(request)
  await page.addInitScript(
    ([t, projects]) => {
      localStorage.setItem('hisi-token', t as string)
      localStorage.setItem('hisi-selected-projects', JSON.stringify(projects))
    },
    [token, [TARGET_PROJECT]] as const,
  )
  await page.goto(path, { waitUntil: 'domcontentloaded' })
}

export function authHeaders(token: string) {
  return { Authorization: `Bearer ${token}` }
}

/** 收集页面未捕获异常（pageerror）；console.error 噪音大，只在明确断言的用例里用。 */
export function collectPageErrors(page: Page): string[] {
  const errors: string[] = []
  page.on('pageerror', (err) => errors.push(String(err)))
  return errors
}
