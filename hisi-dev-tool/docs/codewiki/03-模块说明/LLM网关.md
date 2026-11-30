# LLM 网关（进程内）

> 自动生成于 2026-11-30，基于 `977cb9c`

| 属性 | 值 |
|------|-----|
| **所属层** | 基础设施层 |
| **目录** | `llmgateway/`（10 个文件） |
| **核心类** | `LlmGateway`、`ChannelLimiter`、`CooldownState`、`LlmProxyController`、`LlmCallRecorder`、`LlmGatewayProperties` |
| **REST** | `POST /api/llm-proxy/v1/messages`（pi 专用，回环+代理令牌）、`GET /api/llm-gateway/status` |
| **存储** | SQLite `llm_call_log`（启动时清理 14 天前） |

---

## 1. 模块概述

### 1.1 职责定义

**核心职责**：把四条进程内直连出口与 pi 子进程收敛为统一准入——按上游账号分通道的「冷却 → RPM 令牌 → 在途许可」三段式限流、429 冷却、pi 回环代理、调用落库。根治上游账户级 429（智谱 1302 = 账户在途并发限制）。

| 本模块负责 | 本模块不负责 | 由谁负责 |
|-----------|-------------|---------|
| 准入（限流/冷却）、429 观测、调用落库 | 重试与业务语义 | 各调用方自己的重试循环（网关只准入，不重试，避免两层重试相乘） |
| pi 的模型出口代理 | pi 进程本身 | `piagent/` |
| 上游真实密钥保管 | — | 只留在本进程；pi 拿到的是每次启动随机生成的代理令牌 |

### 1.2 通道划分（按上游账号，不按 Java 类）

| 通道 | 调用方 | 上游 |
|------|-------|------|
| `glm-text` | `UnifiedTextService` | open.bigmodel.cn（GLM-4.7-Flash） |
| `siliconflow-embedding` | `UnifiedEmbeddingService` | api.siliconflow.cn |
| `gw-claude` | `DeepseekJsonClient` + pi 代理 | `anthropic.*`（1.95.145.190:8888） |
| `dmxapi` | `ApmClaudeLlmClient` | dmxapi.cn |

### 1.3 准入语义

```
请求 → ①等冷却结束（429 指数退避 20→40→80→120s，排住不快速失败）
     → ②取 RPM 令牌（TokenBucketRateLimiter，取到即消耗）
     → ③取在途许可（Semaphore，用完归还 = 1302 的真实口径；批量走批量车道，
        给交互留 interactiveReserve 个名额）
     → 发 HTTP → 归还
```

- 单一准入预算（默认 120s）覆盖三段等待，不叠加；拿到许可后再查截止时间（僵尸请求防护）。
- 网关**原样重抛** `RestClientResponseException` 子类型，各调用方的异常分支重试契约不变。
- 批量请求先占批量车道再占总量名额——否则会抢走最后一个交互名额后卡在批量车道，饿死交互流量。

## 2. pi 回环代理

`PiAgentInstaller.provider()` 在 `llm.gateway.proxy-enabled=true` 时把 `models.json` 的
baseUrl 写成 `http://localhost:{port}/api/llm-proxy`（pi 拼 `/v1/messages?beta=true`）；
`PiFlowClient` 注入随机代理令牌为 `HISI_LLM_KEY` 并合并 `NO_PROXY=127.0.0.1,localhost,::1`。
代理流式逐块转发（客户端断开即中止上游）、回环+令牌校验、上游 429 等冷却后自己重发一次、
错误用显式状态码（403/401/429+Retry-After/502/504），不抛异常（`GlobalExceptionHandler`
会包成 500，pi 视 500 为可重试）。

## 3. 可观测

- `GET /api/llm-gateway/status`：每通道在途/排队/冷却剩余/429 计数/累计准入。
- `llm_call_log`：channel/model/purpose/status/http_status/latency_ms/queue_wait_ms/error_code，
  有界队列+单刷写线程批量落库，fail-open；绝不记录密钥。

## 4. 依赖关系

| 方向 | 依赖 | 用途 |
|------|------|------|
| 上游 | `utils/TokenBucketRateLimiter` | RPM 节拍（复用） |
| 上游 | `config/CorsConfig` 白名单 | `/api/llm-proxy/**` 免登录拦截器 |
| 下游 | `service/Unified{Text,Embedding}Service`、`DeepseekJsonClient`、`ApmClaudeLlmClient` | 四个出口经网关准入 |
| 下游 | `piagent/PiAgentInstaller`、`PiFlowClient` | 回环代理与代理令牌 |

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - pi 底座 → [pi-agent底座](./pi-agent底座.md)
> - 评测台 → [Agent评测台](./Agent评测台.md)
