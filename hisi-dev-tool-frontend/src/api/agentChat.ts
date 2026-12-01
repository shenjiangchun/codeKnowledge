import type { UniversalChatRequest, StreamCallbacks as StreamCallbacksType } from '@/types/session'

export interface ChatRequest {
  sessionId: string
  message: string
}

// 流式分析回调 (兼容旧接口)
export type StreamCallbacks = StreamCallbacksType

/** 旧场景名 → 统一 Agent 端点 /api/chat/{agentType} 的路径段。 */
export function mapSceneToAgentType(scene?: string): string {
  switch (scene) {
    case 'APM_DIAGNOSIS': return 'apm-diagnose'
    case 'call-chain-analysis': return 'call-chain-analysis'
    case 'log-analysis': return 'log-analysis'
    case 'code-analysis': return 'code-analysis'
    default: return 'dialog'
  }
}

export const agentChatApi = {
  /**
   * 通用对话接口 — Spring AI 统一端点 POST /api/chat/{agentType}
   * @param data 通用对话请求
   * @param callbacks 回调函数
   * @returns 返回 sessionId 的 Promise
   */
  async universalChat(
    data: UniversalChatRequest,
    callbacks: StreamCallbacks
  ): Promise<string> {
    return new Promise((resolve, reject) => {
      let sessionId = data.sessionId || ''
      let buffer = ''
      let currentEventType = ''

      // Map scene → agentType path
      const agentType = mapSceneToAgentType(data.scene)
      const url = `/api/chat/${agentType}`
      // 走原生 fetch 而不是 axios 实例(要读流),鉴权头得自己带:此前漏带,/api/chat/** 不在
      // AdminOnlyInterceptor 排除名单里,所有非 GET 都被拦成 401(APM 诊断对话/调用链 AI 分析一直不可用)
      const token = localStorage.getItem('hisi-token')

      fetch(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
        },
        body: JSON.stringify({
          message: data.prompt,
          sessionId: data.sessionId,
          context: data.metadata || {},
        }),
      })
        .then(async response => {
          if (!response.ok) {
            const contentType = response.headers.get('content-type')
            if (contentType && contentType.includes('application/json')) {
              const errData = await response.json()
              throw new Error(errData?.message || `HTTP error! status: ${response.status}`)
            }
            const text = await response.text()
            throw new Error(text || `HTTP error! status: ${response.status}`)
          }

          const reader = response.body?.getReader()
          if (!reader) {
            throw new Error('No reader available')
          }

          const decoder = new TextDecoder()

          const readChunk = (): Promise<void> => {
            return reader.read().then(({ done, value }) => {
              if (done) {
                callbacks.onDone?.('completed')
                resolve(sessionId)
                return
              }

              buffer += decoder.decode(value, { stream: true })

              // Parse Spring AI SSE format:
              //   event:session / data:xxx → session event
              //   data: {"choices":[{"delta":{"content":"..."}}]}
              //   data: [DONE]
              //   event:error / data:xxx
              const lines = buffer.split('\n')
              buffer = lines.pop() || ''

              for (const line of lines) {
                if (line.startsWith('event:')) {
                  currentEventType = line.slice(6).trim()
                } else if (line.startsWith('data:')) {
                  const content = line.slice(5).trim()

                  if (currentEventType === 'session') {
                    sessionId = content || sessionId
                    callbacks.onSession?.(content)
                  } else if (currentEventType === 'error') {
                    callbacks.onError?.(content)
                  } else if (content === '[DONE]') {
                    callbacks.onDone?.('completed')
                  } else {
                    // Try to parse Spring AI token format
                    try {
                      const parsed = JSON.parse(content)
                      const token = parsed?.choices?.[0]?.delta?.content
                      if (token) {
                        callbacks.onOutput?.(token)
                      }
                    } catch {
                      // Plain text fallback
                      callbacks.onOutput?.(content)
                    }
                  }
                  currentEventType = ''
                }
              }

              return readChunk()
            })
          }

          return readChunk()
        })
        .catch(error => {
          callbacks.onError?.(error.message)
          reject(error)
        })
    })
  }
}
