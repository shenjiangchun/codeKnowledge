# WebSocket 与实时通道

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

---

## 1. 模块概述

后端通过 **WebSocket** 与 **SSE（Server-Sent Events）** 两条实时通道向前端推送节点进度、对话流与运行日志。v6 起全面取消不鉴权的实时通道，形成统一安全收敛：

- **WebSocket（5 个端点）**：全部在 `WebSocketConfig` 注册，统一挂接 `JwtHandshakeInterceptor` 校验 `?token=<JWT>`，无令牌或无效令牌在握手阶段直接拒绝；旧的浏览器伪终端通道 `/ws/terminal`（PTY4J）及旧诊断频道 `/ws/diagnosis` 已下线移除。
- **SSE（一次性票据流）**：所有 `/sessions/{sid}/stream` 事件流由 `SseTicketFilter` 拦截，前端须先持 JWT 调 `POST /api/auth/sse-ticket` 换取绑定到规范流路径的一次性短效票据（`SseTicketService`），再以 `?ticket=` 建立 `EventSource`；同一票据复用或跨路径使用一律拒绝。

---

## 2. 通道与鉴权流

```mermaid
sequenceDiagram
    participant FE as 前端浏览器
    participant AUTH as AuthController / SseTicketService
    participant FLT as SseTicketFilter / JwtHandshakeInterceptor
    participant H as SSE 控制器 / WS 处理器

    Note over FE,H: 通道 A：SSE 一次性票据流（工作流 v2 / RAM / 合入分析）
    FE->>AUTH: POST /api/auth/sse-ticket { path } (Bearer JWT)
    AUTH-->>FE: { ticket }（绑定 RoutePaths 规范路径，一次性）
    FE->>FLT: GET /api/v2/workflow/sessions/{sid}/stream?ticket=...
    FLT->>FLT: RoutePaths.of 归一 + 核销一次性票据
    FLT->>H: 放行建立 SSE 流

    Note over FE,H: 通道 B：WebSocket 握手鉴权（5 个端点）
    FE->>FLT: WS /ws/ram-chat?sessionId=...&token=<JWT>
    FLT->>FLT: JwtHandshakeInterceptor 验签 JWT
    FLT->>H: 握手成功，推送实时事件帧
```

---

## 3. 五个 WebSocket 端点清单

| 端点 | 处理器类 | 鉴权 | 用途 |
|------|---------|------|------|
| `/ws/apm` | `ApmWebSocketHandler` | `JwtHandshakeInterceptor` | APM 调试目标进程输出、启动就绪状态、span 实时推送 |
| `/ws/ram-chat`、`/ws/ram-chat/*` | `RamChatWebSocketHandler` | `JwtHandshakeInterceptor` | 内置 Agent 会话（RAM 对话与异常修复对话）的文本增量、工具步骤、中断与检查点推送 |
| `/ws/log-analysis` | `LogAnalysisWebSocketHandler` | `JwtHandshakeInterceptor` | 日志分析报告重新分析时的节点执行进度与完成事件 |
| `/ws/log-followup` | `LogFollowupWebSocketHandler` | `JwtHandshakeInterceptor` | 日志报告多轮追问的实时回答推送 |
| `/ws/agent` | `UnifiedWebSocketHandler` | `JwtHandshakeInterceptor` | 统一 WebSocket 网关（预留多频道复用，当前无生产频道注册） |

---

## 4. SSE 一次性票据白名单

`SseTicketService` 与 `SseTicketFilter` 均使用 `RoutePaths.of` 解析规范路径，防矩阵参数（`;x=1`）、末尾斜杠、百分号编码绕过：

| 流路径前缀 | 说明 |
|-----------|------|
| `/api/v2/workflow/sessions/` | 架构 AI 深度分析、工作台 SDD 自动修复运行监视器事件流 |
| `/api/ram/sessions/` | RAM 需求分析 / 项目现状分析会话事件流 |
| `/api/merge-analysis/sessions/` | 合入分析节点事件流 |

白名单里原有第 4 项 `/api/workflow/sessions/`（v1 前缀，前端早已全切 `/api/v2/workflow`，后端 v1 基类也不再注册为控制器）：留着它只会让人误以为该路径还有流，已随 P0 治理批次删除。现在访问 `/api/workflow/sessions/{sid}/stream` 得到的是 404（无此接口），既换不到票也不会被本过滤器拦成 401。

---

## 5. 延伸阅读

- 前端对应实现（`wsUrl.ts`、`sse-ticket.ts`）→ 见前端 CodeWiki「实时通信」
- 权限拦截与过滤器链顺序 → [应用启动与全局配置](./应用启动与全局配置.md)
- 全部接口与事件格式 → [接口文档](../05-接口文档/index.md)
