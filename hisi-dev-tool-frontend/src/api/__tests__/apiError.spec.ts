import { describe, expect, it, vi, beforeEach } from 'vitest'

vi.mock('element-plus', () => ({
  ElMessage: { error: vi.fn(), warning: vi.fn(), success: vi.fn(), info: vi.fn() },
}))

import { ElMessage } from 'element-plus'
import { apiErrorText, isHttpLevelError, notifyApiError } from '../apiError'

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
