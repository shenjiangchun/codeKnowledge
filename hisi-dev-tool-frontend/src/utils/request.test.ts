/**
 * request.ts 单元测试
 * 测试 HTTP 请求响应拦截器的行为
 *
 * TDD 流程:
 * 1. RED - 编写失败的测试，验证期望的行为
 * 2. GREEN - 确保现有实现通过测试
 * 3. REFACTOR - 优化测试代码
 */

import { describe, test, expect, vi, beforeEach, afterEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import axios from 'axios'
import type { AxiosResponse, AxiosError } from 'axios'

// 用 vi.hoisted 建 mock：下面 401 去重那组用例会 vi.resetModules() 重新导入 request.ts，
// mock 的工厂会再跑一遍——工厂每次必须返回同一个对象，拦截器回调才有固定的地方取
const { mockAxios, mockElMessage, authStoreMock, useAuthStoreMock } = vi.hoisted(() => {
  const mockElMessageFn = vi.fn()
  const mockElMessage = Object.assign(mockElMessageFn, {
    error: vi.fn(),
    warning: vi.fn(),
    success: vi.fn(),
    info: vi.fn()
  })
  const mockAxios = {
    create: vi.fn(() => mockAxios),
    interceptors: {
      request: {
        use: vi.fn()
      },
      response: {
        use: vi.fn((successHandler, errorHandler) => {
          mockAxios._successHandler = successHandler
          mockAxios._errorHandler = errorHandler
        })
      }
    },
    _successHandler: null as ((response: AxiosResponse) => any) | null,
    _errorHandler: null as ((error: AxiosError) => any) | null,
    get: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    delete: vi.fn()
  }
  // 401 时 request.ts 会动态导入 auth store 并把登录框打开：这里给一个不依赖 pinia 的替身
  const authStoreMock = { showLoginDialog: false }
  const useAuthStoreMock = vi.fn(() => authStoreMock)
  return { mockAxios, mockElMessageFn, mockElMessage, authStoreMock, useAuthStoreMock }
})

// Mock axios
vi.mock('axios', () => {
  return {
    default: mockAxios
  }
})

// Mock ElMessage - 需要支持 ElMessage.error(), ElMessage.warning() 等调用方式
vi.mock('element-plus', () => ({
  ElMessage: mockElMessage
}))

vi.mock('@/stores/auth', () => ({
  useAuthStore: useAuthStoreMock
}))

describe('request.ts 响应拦截器', () => {
  let successHandler: (response: AxiosResponse) => any
  let errorHandler: (error: AxiosError) => any

  beforeEach(async () => {
    vi.clearAllMocks()
    // 重新导入以触发拦截器注册；resetModules 让每条用例拿到一份干净的模块（401 去重的时间窗状态不串）
    vi.resetModules()
    await import('@/utils/request')
    const mockAxios = vi.mocked(axios) as unknown as {
      _successHandler: (response: AxiosResponse) => any
      _errorHandler: (error: AxiosError) => any
    }
    successHandler = mockAxios._successHandler
    errorHandler = mockAxios._errorHandler
  })

  afterEach(() => {
    vi.clearAllMocks()
  })

  describe('ApiResponse 格式响应处理', () => {
    test('code=200 时返回 data 部分', async () => {
      // RED: 验证期望的行为
      const response = {
        data: {
          code: 200,
          message: 'success',
          data: { id: 1, name: 'test' }
        }
      } as AxiosResponse

      const result = successHandler(response)

      expect(result).toEqual({ id: 1, name: 'test' })
    })

    test('code!=200 时视为业务错误并 reject', async () => {
      const response = {
        data: {
          code: 400,
          message: '参数错误',
          data: null
        }
      } as AxiosResponse

      await expect(successHandler(response)).rejects.toThrow('参数错误')
    })

    test('code=500 时返回错误消息', async () => {
      const response = {
        data: {
          code: 500,
          message: '服务器内部错误',
          data: null
        }
      } as AxiosResponse

      await expect(successHandler(response)).rejects.toThrow('服务器内部错误')
    })

    test('code 不是数字时不视为 ApiResponse', async () => {
      // 边界情况: code 为字符串
      const response = {
        data: {
          code: '200',  // 字符串不是 number
          message: 'success',
          data: { id: 1 }
        }
      } as AxiosResponse

      // 应该直接返回整个 data 对象
      const result = successHandler(response)
      expect(result).toEqual({
        code: '200',
        message: 'success',
        data: { id: 1 }
      })
    })
  })

  describe('非 ApiResponse 格式响应处理', () => {
    test('ResponseEntity 格式直接返回 data', async () => {
      // Spring ResponseEntity<T> 格式: 直接返回数据，无 code 字段
      const response = {
        data: { id: 1, name: 'test', status: 'active' }
      } as AxiosResponse

      const result = successHandler(response)

      expect(result).toEqual({ id: 1, name: 'test', status: 'active' })
    })

    test('空对象响应直接返回', async () => {
      const response = {
        data: {}
      } as AxiosResponse

      const result = successHandler(response)

      expect(result).toEqual({})
    })

    test('null 响应直接返回', async () => {
      const response = {
        data: null
      } as AxiosResponse

      const result = successHandler(response)

      expect(result).toBeNull()
    })

    test('数组响应直接返回', async () => {
      const response = {
        data: [1, 2, 3]
      } as AxiosResponse

      const result = successHandler(response)

      expect(result).toEqual([1, 2, 3])
    })
  })

  describe('HTTP 错误处理', () => {
    test('400 验证错误解析字段错误', async () => {
      const error = {
        response: {
          status: 400,
          data: {
            code: 400,
            message: '参数校验失败: name: 不能为空, age: 必须大于0'
          }
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      // 400 验证错误使用 ElMessage({...}) 形式，type 为 'warning'
      expect(ElMessage).toHaveBeenCalledWith(expect.objectContaining({
        type: 'warning'
      }))
    })

    test('401 未授权错误 - 使用 API 消息', async () => {
      const error = {
        response: {
          status: 401,
          data: {
            code: 401,
            message: '未授权'
          }
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      // 401 使用 ElMessage({...}) 对象形式，type 为 'warning'，优先使用 API 返回的 message
      expect(ElMessage).toHaveBeenCalledWith(expect.objectContaining({
        type: 'warning',
        message: '未授权'
      }))
    })

    test('401 未授权错误 - 无 message 时使用默认消息', async () => {
      const error = {
        response: {
          status: 401,
          data: {}
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      // 无 message 时使用默认消息「登录已过期，请重新登录」
      expect(ElMessage).toHaveBeenCalledWith(expect.objectContaining({
        type: 'warning',
        message: '登录已过期，请重新登录'
      }))
    })

    test('404 资源不存在错误 - 使用 API 消息', async () => {
      const error = {
        response: {
          status: 404,
          data: {
            code: 404,
            message: '资源不存在'
          }
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage.error).toHaveBeenCalledWith('资源不存在')
    })

    test('404 资源不存在错误 - 无 message 时使用默认消息', async () => {
      const error = {
        response: {
          status: 404,
          data: {}
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage.error).toHaveBeenCalledWith('请求的资源不存在')
    })

    test('500 服务器错误 - 使用 API 消息', async () => {
      const error = {
        response: {
          status: 500,
          data: {
            code: 500,
            message: '服务器错误'
          }
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage.error).toHaveBeenCalledWith('服务器错误')
    })

    test('500 服务器错误 - 无 message 时使用默认消息', async () => {
      const error = {
        response: {
          status: 500,
          data: {}
        }
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage.error).toHaveBeenCalledWith('服务器内部错误')
    })
  })

  describe('网络错误处理', () => {
    test('连不上服务端：说「连不上」而不是笼统的「网络连接失败」', async () => {
      const error = {
        request: {},
        code: 'ERR_NETWORK',
        message: 'Network Error'
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage).toHaveBeenCalledWith(expect.objectContaining({
        type: 'error',
        message: '连不上服务端，请确认后端在运行后重试',
        showClose: true,
      }))
    })

    test('最终轮 #14：请求超时给出明确提示并停留更久、可手动关（A4 起文案不再写死 2 分钟）', async () => {
      const error = {
        request: {},
        code: 'ECONNABORTED',
        message: 'timeout of 120000ms exceeded'
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage).toHaveBeenCalledWith(expect.objectContaining({
        type: 'error',
        // 2026-12-30 对齐 cb9595dc（A4）：超时文案不再写死「2 分钟」，改为说明后端未在限定时间内返回及处置建议
        message: '请求超时：后端没有在限定时间内返回结果。可能正在重启、任务过重，或服务已失去响应（稍后可重试；仍不行请联系管理员重启后端）',
        duration: 8000,
        showClose: true,
      }))
    })

    test('请求配置错误', async () => {
      const error = {
        message: 'Invalid URL'
      } as AxiosError

      await expect(errorHandler(error)).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage.error).toHaveBeenCalledWith('请求配置错误')
    })
  })

  describe('401 去重：未登录打开首页时多个请求一起 401', () => {
    const WINDOW_MS = 3000
    const unauthorized = (message?: string) => ({
      response: { status: 401, data: message ? { code: 401, message } : {} },
    }) as AxiosError

    beforeEach(() => {
      // 只接管 Date：时间窗按它算，定时器和 Promise 照常走
      vi.useFakeTimers({ toFake: ['Date'] })
      vi.setSystemTime(new Date('2026-12-15T10:00:00'))
      authStoreMock.showLoginDialog = false
    })

    afterEach(() => {
      vi.useRealTimers()
    })

    test('同一时刻 5 个请求一起 401：只提示一次、只弹一次登录框', async () => {
      // 回归：以前每个请求各弹一条「请先登录后再执行此操作」，未登录打开首页一次弹 5 条
      for (let i = 0; i < 5; i++) {
        await expect(errorHandler(unauthorized('请先登录后再执行此操作'))).rejects.toThrow()
      }

      const { ElMessage } = await import('element-plus')
      expect(ElMessage).toHaveBeenCalledTimes(1)
      expect(ElMessage).toHaveBeenCalledWith(expect.objectContaining({
        type: 'warning',
        message: '请先登录后再执行此操作'
      }))
      await flushPromises()
      expect(useAuthStoreMock).toHaveBeenCalledTimes(1)
      expect(authStoreMock.showLoginDialog).toBe(true)
    })

    test('每个 401 照样向上抛（调用方还是要拿到失败），只是不重复提示', async () => {
      const first = unauthorized()
      const second = unauthorized()
      await expect(errorHandler(first)).rejects.toBe(first)
      await expect(errorHandler(second)).rejects.toBe(second)
      const { ElMessage } = await import('element-plus')
      expect(ElMessage).toHaveBeenCalledTimes(1)
    })

    test('时间窗过去之后再来的 401 会重新提示、重新弹登录框', async () => {
      await expect(errorHandler(unauthorized())).rejects.toThrow()
      vi.setSystemTime(Date.now() + WINDOW_MS)
      await expect(errorHandler(unauthorized('登录已过期，请重新登录'))).rejects.toThrow()

      const { ElMessage } = await import('element-plus')
      expect(ElMessage).toHaveBeenCalledTimes(2)
      await flushPromises()
      expect(useAuthStoreMock).toHaveBeenCalledTimes(2)
    })

    test('时间窗内的后到的 401：登录框不重复打开', async () => {
      await expect(errorHandler(unauthorized())).rejects.toThrow()
      await flushPromises()
      authStoreMock.showLoginDialog = false // 用户把登录框关了
      vi.setSystemTime(Date.now() + WINDOW_MS - 1)
      await expect(errorHandler(unauthorized())).rejects.toThrow()
      await flushPromises()
      expect(authStoreMock.showLoginDialog).toBe(false)
    })
  })

  describe('保存服务器配置成功的通知（「在看项目」的扫描缓存据此作废）', () => {
    const saved = (method: string, url: string) => successHandler({
      data: { code: 200, message: 'success', data: null },
      config: { method, url },
    } as AxiosResponse)

    test('POST /settings/config 成功后通知监听者；取消监听后不再通知', async () => {
      const { onServerConfigSaved } = await import('@/utils/request')
      const listener = vi.fn()
      const off = onServerConfigSaved(listener)

      await saved('post', '/settings/config')
      expect(listener).toHaveBeenCalledTimes(1)

      off()
      await saved('post', '/settings/config')
      expect(listener).toHaveBeenCalledTimes(1)
    })

    test('读取配置、保存代理、别的 POST、保存失败：都不通知', async () => {
      const { onServerConfigSaved } = await import('@/utils/request')
      const listener = vi.fn()
      onServerConfigSaved(listener)

      await saved('get', '/settings/config')
      await saved('post', '/settings/proxy')
      await saved('post', '/team/projects')
      await expect(successHandler({
        data: { code: 500, message: '保存失败', data: null },
        config: { method: 'post', url: '/settings/config' },
      } as AxiosResponse)).rejects.toThrow('保存失败')
      expect(listener).not.toHaveBeenCalled()
    })

    test('监听者出错不影响这次请求的返回，也不挡住其它监听者', async () => {
      const { onServerConfigSaved } = await import('@/utils/request')
      const errSpy = vi.spyOn(console, 'error').mockImplementation(() => {})
      const boom = vi.fn(() => { throw new Error('监听出错') })
      const ok = vi.fn()
      onServerConfigSaved(boom)
      onServerConfigSaved(ok)

      // 拦截器成功时直接返回解包后的数据（不是 Promise）
      expect(saved('post', '/settings/config')).toBeNull()
      expect(ok).toHaveBeenCalledTimes(1)
      errSpy.mockRestore()
    })

    test('认得出「保存配置」这个请求：带 /api 前缀、带查询串、大小写都算；别的都不算', async () => {
      const { isServerConfigSave } = await import('@/utils/request')
      expect(isServerConfigSave({ method: 'post', url: '/settings/config' })).toBe(true)
      expect(isServerConfigSave({ method: 'POST', url: '/api/settings/config?x=1' })).toBe(true)
      expect(isServerConfigSave({ method: 'post', url: '/settings/config/' })).toBe(true)
      expect(isServerConfigSave({ method: 'put', url: '/settings/config' })).toBe(false)
      expect(isServerConfigSave({ method: 'post', url: '/settings/configuration' })).toBe(false)
      expect(isServerConfigSave({ method: 'get', url: '/settings/config' })).toBe(false)
      expect(isServerConfigSave(undefined)).toBe(false)
    })
  })
})

describe('parseValidationErrors', () => {
  test('解析单个字段错误', async () => {
    const { parseValidationErrors } = await import('@/types/api')

    const result = parseValidationErrors('参数校验失败: name: 不能为空')

    expect(result).toEqual([
      { field: 'name', message: '不能为空' }
    ])
  })

  test('解析多个字段错误', async () => {
    const { parseValidationErrors } = await import('@/types/api')

    const result = parseValidationErrors('参数校验失败: name: 不能为空, age: 必须大于0')

    expect(result).toEqual([
      { field: 'name', message: '不能为空' },
      { field: 'age', message: '必须大于0' }
    ])
  })

  test('解析带冒号的错误消息', async () => {
    const { parseValidationErrors } = await import('@/types/api')

    const result = parseValidationErrors('参数校验失败: url: 格式错误: 必须以http开头')

    expect(result).toEqual([
      { field: 'url', message: '格式错误: 必须以http开头' }
    ])
  })

  test('空消息返回空数组', async () => {
    const { parseValidationErrors } = await import('@/types/api')

    const result = parseValidationErrors('')

    expect(result).toEqual([])
  })

  test('无前缀消息仍然解析', async () => {
    const { parseValidationErrors } = await import('@/types/api')

    const result = parseValidationErrors('name: 不能为空')

    expect(result).toEqual([
      { field: 'name', message: '不能为空' }
    ])
  })
})