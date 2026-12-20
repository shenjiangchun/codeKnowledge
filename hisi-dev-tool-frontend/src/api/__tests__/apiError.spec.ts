import { describe, expect, it, vi, beforeEach } from 'vitest'

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() },
}))

import { ElMessage } from 'element-plus'
import {
  apiErrorText, isHttpLevelError, isNetworkError, isTimeoutError, notifyApiError, transportErrorText,
} from '../apiError'

/** axios 超时时 reject 出来的错误：code=ECONNABORTED，只有 request 没有 response */
function axiosTimeout(ms = 120000) {
  const err = new Error(`timeout of ${ms}ms exceeded`) as Error & { code?: string; request?: unknown; response?: unknown }
  err.code = 'ECONNABORTED'
  err.request = {}
  return err
}

/** 连不上服务端：只有 request，没有 response，也不是超时 */
function axiosNetwork() {
  const err = new Error('Network Error') as Error & { code?: string; request?: unknown; response?: unknown }
  err.code = 'ERR_NETWORK'
  err.request = {}
  return err
}

/** request 拦截器对「HTTP 200 + code≠200」造出来的错误对象 */
function businessError(code: number, message: string) {
  const err = new Error(message) as Error & { response?: { status: number; data: unknown } }
  err.response = { status: 200, data: { code, message, data: null } }
  return err
}

/** axios 对非 2xx 造出来的错误对象（拦截器原样 reject） */
function httpError(status: number, message?: string) {
  const err = new Error(`Request failed with status code ${status}`) as Error & {
    response?: { status: number; data: unknown }
    isAxiosError?: boolean
  }
  err.isAxiosError = true
  err.response = { status, data: message ? { code: status, message, data: null } : undefined }
  return err
}

describe('apiErrorText：接口失败时取后端给的人话', () => {
  it('业务错误（HTTP 200 + code 403）：用后端 message', () => {
    expect(apiErrorText(businessError(403, '仅自己负责的 issue 可流转状态'), '失败')).toBe('仅自己负责的 issue 可流转状态')
  })

  it('HTTP 403：响应体里有 message 就用它，不暴露 axios 的话术', () => {
    expect(apiErrorText(httpError(403, '仅管理员可执行此操作'), '失败')).toBe('仅管理员可执行此操作')
  })

  it('HTTP 错误没有响应体：用 fallback，而不是「Request failed with status code 404」', () => {
    expect(apiErrorText(httpError(404), '没找到')).toBe('没找到')
  })

  it('普通 Error 用它自己的 message', () => {
    expect(apiErrorText(new Error('网络断了'), '失败')).toBe('网络断了')
  })

  it('不是对象 / 空 message：用 fallback', () => {
    expect(apiErrorText(undefined, '失败')).toBe('失败')
    expect(apiErrorText('boom', '失败')).toBe('失败')
    expect(apiErrorText({ response: { status: 200, data: { message: '   ' } } }, '失败')).toBe('失败')
  })
})

describe('isHttpLevelError：区分「拦截器已经弹过」的 HTTP 层错误', () => {
  it('非 2xx 算 HTTP 层错误；业务错误（200）和普通错误不算', () => {
    expect(isHttpLevelError(httpError(403, 'x'))).toBe(true)
    expect(isHttpLevelError(httpError(500))).toBe(true)
    expect(isHttpLevelError(businessError(403, 'x'))).toBe(false)
    expect(isHttpLevelError(new Error('x'))).toBe(false)
    expect(isHttpLevelError(undefined)).toBe(false)
  })
})

describe('notifyApiError：同一个错误只弹一次', () => {
  beforeEach(() => vi.clearAllMocks())

  it('业务错误：弹后端 message', () => {
    const text = notifyApiError(businessError(409, '这条 issue 已被别人认领'), '认领失败')
    expect(text).toBe('这条 issue 已被别人认领')
    expect(ElMessage.error).toHaveBeenCalledTimes(1)
    expect(ElMessage.error).toHaveBeenCalledWith('这条 issue 已被别人认领')
  })

  it('HTTP 层错误：拦截器已经弹过，这里不再弹，但仍返回文字', () => {
    const text = notifyApiError(httpError(403, '仅管理员可执行此操作'), '失败')
    expect(text).toBe('仅管理员可执行此操作')
    expect(ElMessage.error).not.toHaveBeenCalled()
  })

  it('没有后端 message 的普通错误：弹 fallback', () => {
    notifyApiError(new Error('boom'), '保存失败')
    expect(ElMessage.error).toHaveBeenCalledWith('boom')
  })
})

describe('超时 / 断连（最终轮 #14）：分析类请求挂了要说明白，不能只闪一句「网络连接失败」', () => {
  it('axios 超时错误认得出来，给的是「2 分钟没返回」的说法而不是 axios 的英文', () => {
    expect(isTimeoutError(axiosTimeout())).toBe(true)
    expect(isNetworkError(axiosTimeout())).toBe(false)
    expect(apiErrorText(axiosTimeout(), '分析失败')).toContain('2 分钟内没有返回结果')
    expect(apiErrorText(axiosTimeout(), '分析失败')).not.toContain('timeout of')
  })

  it('连不上服务端：和超时分开说', () => {
    expect(isNetworkError(axiosNetwork())).toBe(true)
    expect(isTimeoutError(axiosNetwork())).toBe(false)
    expect(transportErrorText(axiosNetwork())).toContain('连不上服务端')
  })

  it('只有超时文案没有 code 的也按超时算；业务错误、HTTP 错误、普通错误不受影响', () => {
    expect(isTimeoutError(new Error('timeout of 5000ms exceeded'))).toBe(true)
    expect(transportErrorText(new Error('boom'))).toBe('')
    expect(transportErrorText(businessError(500, '图谱未生成'))).toBe('')
    expect(apiErrorText(businessError(500, '图谱未生成'), 'x')).toBe('图谱未生成')
    expect(apiErrorText(new Error('boom'), '分析失败')).toBe('boom')
    expect(isTimeoutError(null)).toBe(false)
  })
})
