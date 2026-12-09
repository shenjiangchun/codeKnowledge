# 内置 Agent 会话

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

| 属性 | 值 |
|------|-----|
| **所属层** | 表现层 + 应用层 |
| **目录** | `src/views/ram/RamChatView.vue`、`src/api/agentChat.ts`、`src/api/ramChat.ts`、`src/stores/ramChatStore.ts`、`src/composables/useRamChatWebSocket.ts` |
| **路由** | `/ram/chat`、`/ram/chat/:sid`（名称 `RamChat` / `RamChatSession`，标题「Agent 会话」） |
| **依赖模块** | [状态管理](./状态管理.md)、[RAM需求分析](./RAM需求分析.md)、[API服务层](./API服务层.md)、[实时通信](./实时通信.md) |

---

## 1. 模块概述

### 1.1 职责定义

**核心职责**：内置 Agent 会话页与统一嵌入式对话通道——在页面内提供会话列表、多轮流式对话与工具调用轨迹展示，并经 `agentChatApi.universalChat`（`POST /api/chat/{agentType}`）服务于调用链 AI 分析、APM 诊断对话等嵌入式面板。原浏览器 PTY 终端与外部 Claude Code CLI 及旧 `/api/sessions` 已全部移除。

**职责边界**：

| 本模块负责 | 本模块不负责 | 由谁负责 |
|-----------|-------------|---------|
| 会话列表展示、流式增量渲染、工具步骤折叠、中断/插入消息 | 会话持久化与 `pi` Agent 编排 | 后端 `/api/ram/chat/**`、`/api/chat/**` |
| 嵌入式面板到 `agentType` 的统一流式调用 | 图谱检索与日志取证实现 | 后端 `piagent` + 进程内 MCP |

### 1.2 核心文件

| 文件 | 类型 | 职责 |
|------|------|------|
| `src/views/ram/RamChatView.vue` | 页面 | 会话侧栏 + 流式聊天工作区，复用 `ramChatStore` 与 `useRamChatWebSocket` |
| `src/api/ramChat.ts` | API | `ramChatApi`：`/ram/chat` 会话 CRUD、发送消息、插入（inject）与中断（interrupt） |
| `src/api/agentChat.ts` | API | `agentChatApi`：统一 `fetch` 流式聊天 `POST /api/chat/{agentType}`（仅 ADMIN 触发）与 `POST /api/chat/_list` |
| `src/stores/ramChatStore.ts` | Store | `useRamChatStore`（会话与轮次消息状态） |
| `src/composables/useRamChatWebSocket.ts` | Composable | 连接 `/ws/ram-chat/{sid}`（经 `wsUrl.ts` 携带 JWT） |

### 1.3 架构流向

```mermaid
flowchart LR
    VIEW["RamChatView.vue"]:::entry --> STORE["useRamChatStore"]:::proc
    STORE --> API["api/ramChat.ts<br/>REST /api/ram/chat/**"]:::api
    VIEW --> WS["useRamChatWebSocket<br/>wsUrl.ts + JWT"]:::api
    PANEL["APM / 调用链 AI 面板"]:::entry --> CHAT["api/agentChat.ts<br/>fetch POST /api/chat/{agentType}"]:::api
    API --> BE[("后端 pi-agent 底座")]:::data
    WS --> BE
    CHAT --> BE

    classDef entry fill:#1565c0,stroke:#0d47a1,color:#fff
    classDef proc fill:#e3f2fd,stroke:#1976d2,color:#0d47a1
    classDef api fill:#fff8e1,stroke:#f57c00,color:#e65100
    classDef data fill:#e8f5e9,stroke:#388e3c,color:#1b5e20
```

---

## 2. 依赖关系

| 方向 | 依赖 | 用途 |
|------|------|------|
| 上游 | `api/ramChat.ts`、`api/agentChat.ts` | 对话会话管理与统一 SSE 对话 |
| 上游 | `stores/ramChatStore.ts`、`composables/useRamChatWebSocket.ts` | 会话状态与实时推送 |
| 下游 | [RAM对话与异常修复](./RAM对话与异常修复.md) | 共享 `ChatMessageList` / `ChatInputBox` 组件 |
| 下游 | [实时通信](./实时通信.md) | WebSocket JWT 握手与 `fetch` 流式解析 |

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - API 清单 → [API服务层](./API服务层.md)
