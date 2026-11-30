# 内置 Agent 会话

> 自动生成于 2026-11-26，基于 `99d0037` 版本；2026-11-29 按 `3be297e` 重写：Claude 终端（PTY + 外部 Claude Code CLI）已移除，统一为内置 Agent 会话。

| 属性 | 值 |
|------|-----|
| **所属层** | 表现层 + 应用层 |
| **目录** | `src/views/ram/RamChatView.vue`、`src/api/agentChat.ts`、`src/api/session.ts`、`src/stores/ramChatStore.ts`、`src/types/session.ts` |
| **路由** | `/ram/chat`、`/ram/chat/:sid`（名称 `RamChat`，标题「Agent 会话」） |
| **依赖模块** | [状态管理](./状态管理.md)、[RAM需求分析](./RAM需求分析.md)、[API服务层](./API服务层.md) |

---

## 1. 模块概述

### 1.1 职责定义

**核心职责**：内置 Agent 会话页——会话列表 + 统一对话端点（`/api/chat/{agentType}`）的流式聊天，替代原先的浏览器 PTY 终端与外部 Claude Code CLI（后者已随 `3be297e` 移除）。

**职责边界**：

| 本模块负责 | 本模块不负责 | 由谁负责 |
|-----------|-------------|---------|
| 会话列表、消息流式展示、场景到 Agent 类型的映射 | 会话持久化与 Agent 编排 | 后端 `/api/chat/**`、`/api/sessions/**` |
| 会话的增删改查、归档、导出、清空消息 | — | 后端 |

### 1.2 核心文件

| 文件 | 类型 | 职责 |
|------|------|------|
| `src/views/ram/RamChatView.vue` | 页面 | 会话列表 + 聊天界面（约 128 行，复用会话 Store） |
| `src/api/agentChat.ts` | API | `agentChatApi`：统一聊天与流式回调；`mapSceneToAgentType` 把旧场景名（`APM_DIAGNOSIS`、`call-chain-analysis`、`log-analysis`、`code-analysis`、默认 `dialog`）映射到 `/api/chat/{agentType}` 的路径段 |
| `src/api/session.ts` | API | `sessionApi`：`/sessions` 的 list / get / update(PATCH) / delete / archive / export(markdown·json) / clearMessages |
| `src/stores/ramChatStore.ts` | Store | `useRamChatStore`（会话与消息状态） |
| `src/types/session.ts` | 类型 | `UniversalChatRequest`、`StreamCallbacks`、会话列表/详情/更新请求 |

流式聊天的鉴权边界见 [API服务层](./API服务层.md)（`EventSource` 不能带自定义请求头时的 token 走查询参数约定）。

---

## 2. 依赖关系

| 方向 | 依赖 | 用途 |
|------|------|------|
| 上游 | `api/session.ts`、`api/agentChat.ts` | 会话 CRUD 与统一对话 |
| 上游 | `stores/ramChatStore.ts` | 会话状态 |
| 下游 | [RAM需求分析](./RAM需求分析.md) | `/ram/chat` 是需求分析主流程的对话入口 |
| 下游 | [实时通信](./实时通信.md) | 流式响应的前端读取方式 |

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - API 清单 → [API服务层](./API服务层.md)
