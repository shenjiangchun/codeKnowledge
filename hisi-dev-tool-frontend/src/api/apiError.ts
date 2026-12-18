import type { AxiosError } from 'axios'
import { ElMessage } from 'element-plus'

/**
 * 接口失败时的提示文字（v7 试用 P13：无权做的操作要给出明确原因，不能静默失败）。
 *
 * 两类错误都覆盖：
 * - 业务错误：HTTP 200 + `{code ≠ 200, message}`。request 拦截器把它变成 `Error(message)`，
 *   并把原始响应挂在 `error.response` 上。
 * - HTTP 层错误：非 2xx（401 / 403 / 404 …）。拦截器只 reject axios 的错误对象，
 *   `err.message` 是「Request failed with status code 403」这种给人看不懂的话。
 * 两类都优先取响应体里的 `message`（后端给的人话）。
 */

type ErrLike = Partial<AxiosError> & Error | null | undefined

function backendMessage(err: unknown): string | undefined {
  const data = (err as { response?: { data?: unknown } } | null)?.response?.data
  if (data && typeof data === 'object') {
    const message = (data as { message?: unknown }).message
    if (typeof message === 'string' && message.trim()) return message.trim()
  }
  return undefined
}

/** 给用户看的失败原因；拿不到后端 message 时用 fallback。 */
export function apiErrorText(err: unknown, fallback: string): string {
  const backend = backendMessage(err)
  if (backend) return backend
  const message = (err as ErrLike)?.message
  // axios 自己的话术不含任何信息，不如用调用方给的 fallback
  if (typeof message === 'string' && message && !/^Request failed with status code \d+$/.test(message)) {
    return message
  }
  return fallback
}

/**
 * HTTP 层错误（响应状态码非 2xx）：request 拦截器已经对它弹过提示（400 / 401 / 403 / 其它都有），
 * 调用方再弹一次就是同一个错误出现两个气泡。
 */
export function isHttpLevelError(err: unknown): boolean {
  const status = (err as { response?: { status?: unknown } } | null)?.response?.status
  return typeof status === 'number' && (status < 200 || status >= 300)
}

/**
 * 统一的失败提示：业务错误在这里弹后端 message；HTTP 层错误不重复弹（拦截器已弹）。
 * 返回实际给用户看的文字，方便调用方写进表单或日志。
 */
export function notifyApiError(err: unknown, fallback: string): string {
  const text = apiErrorText(err, fallback)
  if (!isHttpLevelError(err)) ElMessage.error(text)
  return text
}
