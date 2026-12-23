import axios from 'axios'
import type { AxiosError, AxiosInstance, AxiosRequestConfig, AxiosResponse } from 'axios'
import { ElMessage } from 'element-plus'
import type { ApiResponse, ValidationError } from '@/types/api'
import { parseValidationErrors } from '@/types/api'
import { isTimeoutError } from '@/api/apiError'

/**
 * 由于响应拦截器已将 ApiResponse<T> 解包为 T，
 * 对外暴露的 request 实例的方法应返回 Promise<T>，而不是 Promise<AxiosResponse<T>>。
 */
export interface UnwrappedAxios {
  defaults: AxiosInstance['defaults']
  interceptors: AxiosInstance['interceptors']
  getUri: AxiosInstance['getUri']
  get<T = unknown>(url: string, config?: AxiosRequestConfig): Promise<T>
  delete<T = unknown>(url: string, config?: AxiosRequestConfig): Promise<T>
  head<T = unknown>(url: string, config?: AxiosRequestConfig): Promise<T>
  options<T = unknown>(url: string, config?: AxiosRequestConfig): Promise<T>
  post<T = unknown>(url: string, data?: unknown, config?: AxiosRequestConfig): Promise<T>
  put<T = unknown>(url: string, data?: unknown, config?: AxiosRequestConfig): Promise<T>
  patch<T = unknown>(url: string, data?: unknown, config?: AxiosRequestConfig): Promise<T>
  request<T = unknown>(config: AxiosRequestConfig): Promise<T>
}

const TOKEN_KEY = 'hisi-token'

const request = axios.create({
  baseURL: '/api',
  timeout: 120000,  // 默认超时 2 分钟
  headers: {
    'Content-Type': 'application/json'
  },
  // Spring @RequestParam List<String> 期望 ?projectPaths=a&projectPaths=b
  // Axios 默认序列化为 projectPaths[]=a&projectPaths[]=b，Spring 无法识别
  paramsSerializer: {
    indexes: null  // null = 不带下标也不带方括号：projectPaths=a&projectPaths=b
  }
})

// 请求拦截器：注入 JWT token
request.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem(TOKEN_KEY)
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
    // 发出时有没有 token：401 处理用来区分「匿名请求的预期 401」和「token 过期的真 401」
    ;(config as AxiosRequestConfig & { _anon?: boolean })._anon = !token
    return config
  },
  (error: AxiosError) => {
    return Promise.reject(error)
  }
)

// 增强的错误类型，包含验证错误详情
interface EnhancedAxiosError extends AxiosError {
  validationErrors?: ValidationError[]
}

/**
 * 401 的提示与登录框按时间窗去重。
 * 未登录打开首页时，页面上各模块的请求会一起 401——以前每个请求各弹一条「请先登录」，一次就是 5 条。
 * 现在同一时间窗内只处理第一个 401：只提示一次、只弹一次登录框；窗口过去之后再来的 401 才重新提示。
 *
 * 匿名请求（发出时还没 token）的 401 是预期行为，不算错误：不弹错误 toast。
 * 登录那一刻首页各模块可能已用空 token 把请求发出去（2026-12-16 角色复测：登录成功后连弹 4 条「请先登录」），
 * 这些请求的 401 一律静默；还没登录的话只把登录框静默拉出来（首访自动弹框就靠这里）。
 */
const UNAUTHORIZED_WINDOW_MS = 3000
let lastUnauthorizedAt = 0

function handleUnauthorized(message: string | undefined, wasAnon: boolean) {
  if (wasAnon) {
    import('@/stores/auth').then(({ useAuthStore }) => {
      const authStore = useAuthStore()
      if (!authStore.isLoggedIn && !authStore.showLoginDialog) {
        authStore.showLoginDialog = true
      }
    })
    return
  }
  const now = Date.now()
  if (now - lastUnauthorizedAt < UNAUTHORIZED_WINDOW_MS) return
  lastUnauthorizedAt = now
  ElMessage({
    type: 'warning',
    message: message || '登录已过期，请重新登录',
    duration: 5000,
    showClose: true
  })
  // 延迟导入避免循环依赖
  import('@/stores/auth').then(({ useAuthStore }) => {
    const authStore = useAuthStore()
    authStore.showLoginDialog = true
  })
}

/**
 * 「服务器配置保存成功」的监听。
 * 设置页保存配置用的是 api/settings.ts 里的 saveServerConfig（POST /settings/config）。
 * 别的地方想知道「配置刚被改过」（例如「在看项目」抽屉：项目目录在配置里，改了之后扫描缓存要作废），
 * 不去改那个接口文件和设置页，而是由请求层认出「这次保存成功了」再通知。返回取消监听的函数。
 */
type ServerConfigSavedListener = () => void
const serverConfigSavedListeners = new Set<ServerConfigSavedListener>()

/** 这次请求是不是「保存服务器配置」：POST /settings/config（带不带 /api 前缀、带不带查询串都认） */
export function isServerConfigSave(config: Pick<AxiosRequestConfig, 'method' | 'url'> | undefined): boolean {
  if (!config) return false
  if ((config.method ?? '').toLowerCase() !== 'post') return false
  const path = (config.url ?? '').split('?')[0].replace(/\/+$/, '')
  return /(^|\/)settings\/config$/.test(path)
}

export function onServerConfigSaved(listener: ServerConfigSavedListener): () => void {
  serverConfigSavedListeners.add(listener)
  return () => {
    serverConfigSavedListeners.delete(listener)
  }
}

function notifyServerConfigSaved(config: AxiosRequestConfig | undefined) {
  if (!isServerConfigSave(config)) return
  for (const listener of [...serverConfigSavedListeners]) {
    try {
      listener()
    } catch (err) {
      // 一个监听者出错不影响其它的，也不影响这次请求的返回
      console.error('配置保存成功的监听出错:', err)
    }
  }
}

// 响应拦截器
request.interceptors.response.use(
  (response: AxiosResponse) => {
    const data = response.data

    // 检查是否是 ApiResponse 格式（有 code 字段）
    if (data && typeof data.code === 'number') {
      // ApiResponse 结构：{ code: 200, message: "success", data: ... }
      if (data.code === 200) {
        notifyServerConfigSaved(response.config)
        return data.data
      }
      // code 不是 200，视为业务错误
      const errorMessage = data.message || '请求失败'
      const businessError = new Error(errorMessage) as EnhancedAxiosError
      businessError.response = response as AxiosResponse<ApiResponse<unknown>>
      return Promise.reject(businessError)
    }

    // 非 ApiResponse 格式（直接返回数据，如 ResponseEntity<T>）
    notifyServerConfigSaved(response.config)
    return data
  },
  (error: EnhancedAxiosError) => {
    // 处理 HTTP 错误响应
    if (error.response) {
      const status = error.response.status
      const apiResponse = error.response.data as ApiResponse<unknown> | undefined

      // 处理 400 验证错误
      if (status === 400 && apiResponse?.message) {
        const validationErrors = parseValidationErrors(apiResponse.message)

        if (validationErrors.length > 0) {
          // 格式化验证错误消息
          const errorMessages = validationErrors.map(
            e => `${e.field}: ${e.message}`
          ).join('\n')

          // 显示验证错误提示
          ElMessage({
            type: 'warning',
            message: `参数验证失败: ${errorMessages}`,
            duration: 5000,
            showClose: true
          })

          // 附加验证错误详情到错误对象
          error.validationErrors = validationErrors

          console.warn('参数验证失败:', validationErrors)
          return Promise.reject(error)
        }

        // 如果无法解析验证错误，显示原始消息
        ElMessage.warning(apiResponse.message)
        return Promise.reject(error)
      }

      // 处理 401 — 未登录或 token 过期（同一时间窗内只提示一次、只弹一次登录框；匿名请求静默）
      if (status === 401) {
        handleUnauthorized(apiResponse?.message, Boolean((error.config as AxiosRequestConfig & { _anon?: boolean })?._anon))
        return Promise.reject(error)
      }

      // 处理 403 — 权限不足
      if (status === 403) {
        const forbiddenMsg = apiResponse?.message || '仅管理员可执行此操作'
        ElMessage({
          type: 'error',
          message: forbiddenMsg,
          duration: 5000,
          showClose: true
        })
        return Promise.reject(error)
      }

      // 处理其他 HTTP 错误
      const errorMessage = apiResponse?.message || getHttpErrorMessage(status)
      ElMessage.error(errorMessage)

      console.error('请求错误:', {
        status,
        message: errorMessage,
        url: error.config?.url
      })
    } else if (error.request) {
      // 请求已发出但没有收到响应。最终轮 #14：超时和断连分开说——以前一律是「网络连接失败」、3 秒就没了，
      // 页面上按钮转完圈就没有下文；超时提示停留久一点、可以手动关
      const timeout = isTimeoutError(error)
      ElMessage({
        type: 'error',
        message: timeout
          // A4（2026-12-23 Poller 僵尸事故）：超时文案不再写死「2 分钟」——登录等接口现在用短超时；
          // 后端「TCP 通但永不回包」的僵尸态就长这样，把可能的处置说给用户
          ? '请求超时：后端没有在限定时间内返回结果。可能正在重启、任务过重，或服务已失去响应（稍后可重试；仍不行请联系管理员重启后端）'
          : '连不上服务端，请确认后端在运行后重试',
        duration: timeout ? 8000 : 4000,
        showClose: true,
      })
      console.error(timeout ? '请求超时:' : '网络错误:', error.message)
    } else {
      // 请求配置错误
      ElMessage.error('请求配置错误')
      console.error('请求配置错误:', error.message)
    }

    return Promise.reject(error)
  }
)

/**
 * 根据 HTTP 状态码获取错误消息
 */
function getHttpErrorMessage(status: number): string {
  const messages: Record<number, string> = {
    400: '请求参数错误',
    401: '未授权，请先登录',
    403: '拒绝访问',
    404: '请求的资源不存在',
    405: '请求方法不允许',
    408: '请求超时',
    409: '请求冲突',
    422: '请求格式错误',
    429: '请求过于频繁',
    500: '服务器内部错误',
    501: '服务未实现',
    502: '网关错误',
    503: '服务不可用',
    504: '网关超时'
  }
  return messages[status] || `请求失败 (${status})`
}

export default request as unknown as UnwrappedAxios
