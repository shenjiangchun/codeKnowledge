# LLM 网关（进程内）

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

| 属性 | 值 |
|------|-----|
| **所属层** | 基础设施层 |
| **目录** | `llmgateway/`（7 个核心文件） |
| **核心类** | `LlmGateway`、`ChannelLimiter`、`CooldownState`、`LlmProxyController`、`LlmCallRecorder`、`LlmGatewayProperties`、`LlmSchemaInitializer` |
| **REST** | `POST /api/llm-proxy/**`（pi 专用，回环 + 代理令牌）、`GET /api/llm-gateway/status` |
| **存储** | SQLite `llm_call_log`（启动时自动清理 14 天前记录） |

---

## 1. 模块概述

**核心职责**：把进程内直连出口与 `pi` 子进程收敛为统一准入层——按上游账号分通道执行「冷却 → RPM 令牌 → 在途并发许可」三段式限流、429 指数冷却、`pi` 回环代理（真实密钥绝不离开 Java 进程）与调用落库。

```mermaid
flowchart LR
    PI["pi 子进程<br/>(代理令牌 HISI_LLM_KEY)"]:::ext
    DIR["直连业务出口<br/>UnifiedText / UnifiedEmbedding<br/>DeepseekJson / ApmClaude"]:::entry
    PROXY["LlmProxyController<br/>回环 + 令牌校验 + 透传错误体"]:::proc
    GW["LlmGateway<br/>①冷却 → ②RPM 令牌 → ③在途许可"]:::core
    UP["上游模型网关 / 向量服务"]:::ext
    DB[("SQLite<br/>llm_call_log")]:::data

    PI --> PROXY --> GW --> UP
    DIR --> GW
    GW --> DB

    classDef entry fill:#1565c0,stroke:#0d47a1,color:#fff
    classDef core fill:#fff8e1,stroke:#f57c00,color:#e65100
    classDef proc fill:#e3f2fd,stroke:#1976d2,color:#0d47a1
    classDef data fill:#e8f5e9,stroke:#388e3c,color:#1b5e20
    classDef ext fill:#fce4ec,stroke:#c62828,color:#b71c1c
```

| 本模块负责 | 本模块不负责 | 由谁负责 |
|-----------|-------------|---------|
| 准入（限流 / 冷却）、429 观测、调用落库 | 重试与业务语义 | 各调用方自己的重试循环（避免两层重试相乘） |
| pi 的模型出口代理与真密钥保管 | pi 进程与上下文探测 | [pi-agent底座](./pi-agent底座.md) |

---

## 2. 通道划分与准入语义

| 通道 | 调用方 | 说明 |
|------|-------|------|
| `glm-text` | `UnifiedTextService` | 文本批量生成与 KG 描述 |
| `siliconflow-embedding` | `UnifiedEmbeddingService` | 向量生成 |
| `gw-claude` | `DeepseekJsonClient` + `LlmProxyController`（pi 代理） | Anthropic 兼容协议主通道 |
| `dmxapi` | `ApmClaudeLlmClient` | APM / 修复引擎直连通道 |

- 单一准入预算（默认 120s）覆盖冷却、RPM 与在途许可三段等待；批量流量先占批量车道，预留 `interactiveReserve` 个名额保障交互请求不被饿死。
- `LlmProxyController` 流式逐块转发并在客户端断开时立即中止上游；对非 429 上游错误原样透传状态码与错误体（`d22c5a6`），不抛异常以免被 `GlobalExceptionHandler` 包成 500 诱发盲目重试。

---

## 3. 可观测与依赖

- `GET /api/llm-gateway/status`（纯读匿名可达）：展示各通道在途数、排队数、冷却剩余、429 计数与累计准入。
- `llm_call_log`：有界队列 + 单刷写线程异步批量落库，绝不记录密钥。

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - pi 底座 → [pi-agent底座](./pi-agent底座.md)
> - 评测台 → [Agent评测台](./Agent评测台.md)
