# 接口文档

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

本页列出后端全部 HTTP 接口与 WebSocket 端点。路径与方法对照控制器源码的映射注解逐条核对（308 条直接注解全部收录）；「鉴权」列按 `config.AdminOnlyInterceptor` 的读写语义规则逐行推算，并用真实接口按匿名 / 成员 / 管理员三种身份抽查过；入参与出参只在读到了源码的地方写明，其余以「—」表示未展开。

---

## 1. 接口概览

### 1.1 总览

| 类型 | 数量 | 基础路径 | 协议 | 认证方式 |
|------|------|---------|------|---------|
| REST 接口 | **53** 个控制器、**314** 条活跃映射（308 条直接注解 + `WorkflowV2Controller` 继承 `WorkflowController` 6 条 GET） | 多以 `/api` 开头，另有 `/v1/traces` | HTTP / JSON | v6 读写语义：纯读业务查询**匿名免登录**；需登录的只读 GET 只有 `/api/team/**` 与 `/api/settings/**`；全部写操作、算力触发、`/api/users/**` 与 `GET /api/git/commits` 均需 **ADMIN** |
| SSE 接口 | 4 个（含在 REST 之内）：`POST /api/chat/{agentType}` 与 3 个 `GET …/sessions/{sid}/stream` | — | `text/event-stream` | 对话流走 Bearer 头（仅 ADMIN）；3 个事件流只接受一次性票据：`POST /api/auth/sse-ticket` 换取 60 秒票据后以 `?ticket=` 打开，流路径不再接受 `?token=` |
| WebSocket 端点 | **5** 个 | `/ws/*` | 文本帧 JSON | `JwtHandshakeInterceptor` 握手校验 `?token=<JWT>` |

两条映射同为 `POST /v1/traces`，按请求体类型（protobuf / JSON）分流，并受 `OtlpLoopbackFilter` 本机回环闸门保护。

### 1.2 鉴权标记

本页「鉴权」列由 `config.AdminOnlyInterceptor` + `RoutePaths.of(request)` 的 v6 读写语义规则决定（`/api/auth/**`、`/api/llm-proxy/**`、`/mcp*`、`/v1/traces` 不经过该拦截器，另行说明）：

| 标记 | 含义 |
|------|------|
| 公开 | **匿名可达**（免登录）：公开认证接口、纯读 GET、以及纯读 POST 白名单（12 个固定路径 + `POST /api/prompts/{key}/render`）。注意 `GET /api/config/**` 也属于这一档，会向匿名调用方返回服务器的项目目录配置 |
| 登录 | 需有效 JWT（`MEMBER` / `ADMIN` 均可），否则 HTTP 401：`GET /api/team/**`、`GET /api/settings/**`、3 类 SSE 事件流（须经一次性票据）、`POST /api/auth/sse-ticket`（匿名时为 HTTP 200 + `code=401`）、项目成员增删改与 `POST /api/team/bind`（拦截器放行已登录成员，由控制器按 ADMIN / 项目 LEAD 裁决） |
| 条件 | 仅 `GET /api/architecture-diagnosis/report`：带 `persist=false` 为纯读（匿名 200）；省略或为其它值会写快照，匿名 401、成员 403 |
| 管理 | 需有效 JWT 且 `role=ADMIN`，否则 HTTP 401 / 403（全部写操作、算力触发、`/api/users/**`、`GET /api/git/commits`） |

规则原文与令牌格式见 [应用启动与全局配置](../03-模块说明/应用启动与全局配置.md) 与 [团队平台与路径翻译](../03-模块说明/团队平台与路径翻译.md)。

### 1.3 通用约定

| 项目 | 说明 |
|------|------|
| 请求头 | `Content-Type: application/json`；需要身份时带 `Authorization: Bearer <token>` |
| SSE 的令牌 | 浏览器 `EventSource` 设不了请求头：已登录后调用 `POST /api/auth/sse-ticket`（请求体 `{path: "<流路径>"}`）换取 **60 秒**一次性票据（返回 `{ticket, expiresIn: 60}`），再以 `?ticket=<ticket>` 打开流；`SseTicketFilter` 核销，票据绑定签发时的流路径。流路径**只认票据**：带 `?token=<JWT>` 或不带参数一律 401 |
| 响应包装 | 多数为 `ApiResponse`：`{code, message, data}`，`code = 200` 表示成功 |
| 状态码语义 | 拦截器返回的 401 / 403 是真实 HTTP 状态码；参数类异常是 HTTP 400；未预期异常 HTTP 500；其余业务错误多为 HTTP 200 + `code`。已知缺陷（v6.0 实测，`5174365`）：拦截器写回的 401 / 403 响应未声明 UTF-8，中文消息会变成一串 `?` |
| 数值 | `Long` 一律序列化为字符串 |
| 不走 `ApiResponse` 的接口 | 见各表「说明」中的标注 |

```json
// 成功
{ "code": 200, "message": "success", "data": { } }
// 失败示例：未登录访问需要登录/管理员的接口（HTTP 401）
{ "code": 401, "message": "请先登录后再执行此操作", "data": null }
```

### 1.4 路由关系图

```mermaid
flowchart LR
    C["客户端"]:::entry
    subgraph FREE["匿名免登录（公开认证 + 纯读 GET + 纯读 POST 白名单）"]
        F1["/api/auth/{login,register,me}"]:::process
        F2["/api/search/**、/api/vector-search/**<br/>/api/chat/_list、/api/log/query<br/>/api/merge-analysis/diff、/api/impact/*"]:::process
        F3["业务只读 GET（图谱/架构persist=false/<br/>日志/工作台/RAM/合入/APM/评测/config）"]:::process
    end
    subgraph LOGIN["需登录（MEMBER / ADMIN）"]
        G1["POST /api/auth/sse-ticket<br/>3 类 SSE 事件流（一次性票据）"]:::proc2
        G2["GET /api/settings/**、/api/team/**<br/>项目成员增删改、POST /api/team/bind"]:::proc2
    end
    subgraph ADM["仅管理员（ADMIN）"]
        A1["全部写操作与算力触发 POST/PUT/PATCH/DELETE"]:::proc2
        A2["/api/users/**、/api/chat/{agentType}<br/>GET /api/git/commits<br/>GET /api/architecture-diagnosis/report（persist≠false）"]:::proc2
    end
    LB["仅本机回环<br/>/v1/traces（OtlpLoopbackFilter）<br/>/api/llm-proxy、/mcp"]:::ext

    C --> FREE
    C --> LOGIN
    C --> ADM
    C --> LB

    classDef entry fill:#1565c0,stroke:#0d47a1,color:#fff
    classDef process fill:#e3f2fd,stroke:#1976d2,color:#0d47a1
    classDef proc2 fill:#fff8e1,stroke:#f57c00,color:#e65100
    classDef ext fill:#fce4ec,stroke:#c62828,color:#b71c1c
```

---

## 2. REST 接口

### 2.1 认证与用户

`AuthController`（`/api/auth`）与 `UserController`（`/api/users`）。模块：[应用启动与全局配置](../03-模块说明/应用启动与全局配置.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/auth/login` | 公开 | `{username, password}` → `{token, username, role}`；失败 `code=401` |
| POST | `/api/auth/register` | 公开 | 注册，角色固定 `MEMBER`；用户名 2–32 字符、口令至少 4 位；重名 `code=409` |
| GET | `/api/auth/me` | 公开 | 当前身份 `{username, role}`；未登录 `data=null` |
| POST | `/api/auth/sse-ticket` | 登录 | 换取 **60 秒**一次性 SSE 票据（v6.0）：请求体 `{path: "<流路径>"}`，返回 `{ticket, expiresIn: 60}`；票据绑定该流路径。未登录为 HTTP 200 + `code=401`，路径不在白名单为 `code=400` |
| GET | `/api/users` | 管理 | 用户列表 |
| PUT | `/api/users/{id}/role` | 管理 | 改角色，`{role}` 取 `ADMIN` 或 `MEMBER` |

### 2.2 知识图谱

模块：[知识图谱构建](../03-模块说明/知识图谱构建.md)。

#### `KnowledgeGraphController`（`/api/knowledge-graph`，34 条）

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/knowledge-graph/tasks/generate` | 管理 | 创建构建任务。查询参数 `projectPath`（必填）、`excludePaths`、`generateVector`（默认 true）、`generateArchitecture`（默认 true）、`buildMode`（默认 `reuse`） |
| POST | `/api/knowledge-graph/tasks/generate-batch` | 管理 | 批量创建任务 |
| POST | `/api/knowledge-graph/tasks/cancel` | 管理 | 取消队列中的构建任务 |
| GET | `/api/knowledge-graph/tasks/status` | 公开 | 任务状态，参数 `projectPaths` |
| GET | `/api/knowledge-graph/projects` | 公开 | 已建图项目 |
| GET | `/api/knowledge-graph/classes` | 公开 | 类列表 |
| GET | `/api/knowledge-graph/git-status` | 公开 | Git 状态 |
| POST | `/api/knowledge-graph/incremental` | 管理 | 增量更新（`@Deprecated`） |
| GET | `/api/knowledge-graph/status` | 公开 | 是否已建图 |
| GET | `/api/knowledge-graph/status/batch` | 公开 | 批量查询建图状态 |
| GET | `/api/knowledge-graph/root-entries` | 公开 | 上游根入口 |
| GET | `/api/knowledge-graph/callees-tree` | 公开 | 下游调用树 |
| GET | `/api/knowledge-graph/entry-types` | 公开 | 入口类型 |
| GET | `/api/knowledge-graph/entry-points` | 公开 | 入口点 |
| GET | `/api/knowledge-graph/type/schema` | 公开 | 类型 schema |
| GET | `/api/knowledge-graph/call-chain/by-key` | 公开 | 按入口键查调用链 |
| GET | `/api/knowledge-graph/call-chain/upstream` | 公开 | 上游调用链 |
| GET | `/api/knowledge-graph/call-chain/graph` | 公开 | 调用链图数据 |
| GET | `/api/knowledge-graph/method/search` | 公开 | 方法检索 |
| GET | `/api/knowledge-graph/method/detail` | 公开 | 方法详情 |
| GET | `/api/knowledge-graph/method/by-class` | 公开 | 类内方法 |
| GET | `/api/knowledge-graph/bridge-stats` | 公开 | 桥接统计 |
| GET | `/api/knowledge-graph/bridges/by-type` | 公开 | 按类型查桥接 |
| GET | `/api/knowledge-graph/dashboard` | 公开 | 架构看板 |
| GET | `/api/knowledge-graph/package-dependencies` | 公开 | 包依赖 |
| GET | `/api/knowledge-graph/package-cycles` | 公开 | 包间环 |
| GET | `/api/knowledge-graph/class-layer-violations` | 公开 | 类级分层违例 |
| GET | `/api/knowledge-graph/class-ego-net` | 公开 | 类的自我中心网 |
| GET | `/api/knowledge-graph/layer-domain-matrix` | 公开 | 分层 × 领域矩阵 |
| GET | `/api/knowledge-graph/dsm` | 公开 | 依赖结构矩阵 |
| GET | `/api/knowledge-graph/dsm/drill-down` | 公开 | DSM 下钻 |
| POST | `/api/knowledge-graph/architecture-analysis` | 管理 | 触发架构现状分析 |
| GET | `/api/knowledge-graph/architecture-analysis/status` | 公开 | 架构分析状态 |
| GET | `/api/knowledge-graph/service-topology` | 公开 | 服务拓扑 |

#### `KnowledgeGraphV2Controller`（`/api/v2/knowledge-graph`，36 条）

类注释：所有查询接口统一用 `projectPaths`（必填），不再接受单个 `projectPath`；委托 V1 或共享只读查询服务执行。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/v2/knowledge-graph/status` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/status/batch` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/classes` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/git-status` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/root-entries` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/callees-tree` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/entry-types` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/entry-points` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/entry-points/grouped` | 公开 | V2 独有：分组后的入口点 |
| GET | `/api/v2/knowledge-graph/call-chain/by-key` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/call-chain/affecting` | 公开 | 上游（影响）调用链 |
| GET | `/api/v2/knowledge-graph/call-chain/downstream` | 公开 | 下游调用链 |
| GET | `/api/v2/knowledge-graph/call-chain/upstream` | 公开 | 上游调用链 |
| GET | `/api/v2/knowledge-graph/call-chain/graph` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/method/search` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/method/detail` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/method/by-class` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/bridge-stats` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/bridges/by-type` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/projects` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/dashboard` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/dsm` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/dsm/drill-down` | 公开 | 同 V1 |
| POST | `/api/v2/knowledge-graph/architecture-analysis` | 管理 | 同 V1 |
| GET | `/api/v2/knowledge-graph/architecture-analysis/status` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/service-topology` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/blast-radius` | 公开 | 爆炸半径（查询参数 `nodeId`） |
| GET | `/api/v2/knowledge-graph/package-cycles` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/package-dependencies` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/class-layer-violations` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/layer-domain-matrix` | 公开 | 同 V1 |
| GET | `/api/v2/knowledge-graph/class-ego-net` | 公开 | 同 V1 |
| POST | `/api/v2/knowledge-graph/test-suggestions` | 管理 | 测试建议 |
| POST | `/api/v2/knowledge-graph/refactor-suggestions` | 管理 | 重构建议 |
| GET | `/api/v2/knowledge-graph/api-consumers` | 公开 | V2 独有：接口的消费方 |
| GET | `/api/v2/knowledge-graph/backend-deps` | 公开 | V2 独有：后端依赖 |

#### 其余知识图谱控制器

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/knowledge-graph/test-suggestions` | 管理 | `GenerationController`：`nodeId` + `projectPath` 或 `projectPaths` → 测试建议 |
| POST | `/api/knowledge-graph/refactor-suggestions` | 管理 | `GenerationController`：`moduleName` + 路径 → 重构建议 |
| POST | `/api/knowledge-graph/refresh` | 管理 | `RefreshController`：同步增量刷新 |
| POST | `/api/knowledge-graph/cross-service/relink` | 管理 | `CrossServiceLinkController`：跨服务弱依赖边全局重算 |
| GET | `/api/knowledge-graph/cross-service/stats` | 公开 | 跨服务边统计 |
| GET | `/api/knowledge-graph/cross-service/edges` | 公开 | 跨服务边明细 |
| GET | `/api/knowledge-graph/admin/paths/diagnosis` | 公开 | `KgPathAdminController`：路径诊断 |
| POST | `/api/knowledge-graph/admin/paths/migrate` | 管理 | `KgPathAdminController`：路径迁移 |
| POST | `/api/knowledge-graph/frontend-backend/relink` | 管理 | `FrontendBackendLinkController`：前后端跨层边全局重算 |
| GET | `/api/knowledge-graph/frontend-backend/stats` | 公开 | 前后端跨层边置信度分布 |
| GET | `/api/knowledge-graph/frontend-backend/edges` | 公开 | 前后端跨层边明细 |
| GET | `/api/vector-generation/status` | 公开 | `VectorGenerationController`：向量生成状态 |
| POST | `/api/vector-generation/start` | 管理 | 启动向量生成 |
| POST | `/api/vector-generation/regenerate` | 管理 | 全部重新生成 |
| GET | `/api/vector-generation/status/batch` | 公开 | 批量状态 |
| GET | `/api/vector-generation/missing` | 公开 | 缺失向量的节点 |
| POST | `/api/vector-generation/refresh-missing` | 管理 | 补生成缺失向量 |

### 2.3 检索

模块：[Neo4j图存储与检索](../03-模块说明/Neo4j图存储与检索.md)。两段路径都不经过登录拦截。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/vector-search/v2` | 公开 | 混合检索。`SearchRequest`：`query`（必填，至少 2 字符）、`projectPath`（必填）、`limit`、`graphDepth`、`projectPaths`、`language`、`searchType`（`METHOD` / `CLASS` / `SQL` / `ENTRY` / `ALL`）。返回 `ApiResponse<SearchResult>` |
| GET | `/api/vector-search/diagnose/{projectPath}` | 公开 | 检索诊断，可带 `testQuery` |
| POST | `/api/search/semantic/v2` | 公开 | 语义搜索（多路召回 + RRF）；请求体为 `Map`，返回 `Map` |
| GET | `/api/search/history` | 公开 | 搜索历史，`limit` 默认 20，可带 `projectPath` |
| GET | `/api/search/node/{nodeId}` | 公开 | 代码节点详情 |
| GET | `/api/search/node/{nodeId}/relations` | 公开 | 节点关系 |
| GET | `/api/search/suggestions` | 公开 | 搜索建议，`query` 必填，`limit` 默认 5 |

### 2.4 架构诊断

模块：[架构诊断](../03-模块说明/架构诊断.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/architecture-diagnosis/report` | 条件 | `projectPaths`（必填）、`language`、`persist`（默认 true） |
| GET | `/api/architecture-diagnosis/snapshots` | 公开 | `scope` 或 `projectPath` 二选一，`limit` 默认 20 |
| GET | `/api/architecture-diagnosis/report/snapshot` | 公开 | `snapshotId` |
| GET | `/api/architecture-diagnosis/report/export` | 公开 | 导出 Markdown；`projectPaths` 或 `snapshotId`，可带 `language` |

### 2.5 工作台

模块：[工作台与自动修复](../03-模块说明/工作台与自动修复.md)。全部要求登录，不要求管理员。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/workbench/summary` | 公开 | 总览数字 |
| GET | `/api/workbench/items` | 公开 | 待办列表（含近 7 日趋势） |
| POST | `/api/workbench/items/sync` | 管理 | 手动聚合 |
| POST | `/api/workbench/items/id/{id}/ignore` | 管理 | 忽略 |
| POST | `/api/workbench/items/id/{id}/restore` | 管理 | 恢复 |
| POST | `/api/workbench/items/id/{id}/autofix` | 管理 | 启动自动修复，`{pushRequested}` |
| POST | `/api/workbench/items/autofix` | 管理 | 批量启动，`{itemIds, itemKeys, pushRequested}` |
| GET | `/api/workbench/runs` | 公开 | 运行列表（最多 20 条） |
| GET | `/api/workbench/runs/{id}` | 公开 | 运行详情 |
| POST | `/api/workbench/runs/{id}/confirm` | 管理 | `{optionId, pushRequested}` |
| POST | `/api/workbench/runs/{id}/reject` | 管理 | `{feedback}` |
| POST | `/api/workbench/runs/{id}/abort` | 管理 | 中止 |
| POST | `/api/workbench/runs/{id}/resume` | 管理 | 继续 |

### 2.6 工作流

模块：[工作流引擎](../03-模块说明/工作流引擎.md)。全部要求登录。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/v2/workflow/start` | 管理 | `{workflowType, input}`，`input.projectPaths` 必须是非空数组 → `{sessionId}` |
| GET | `/api/v2/workflow/definitions` | 公开 | 已注册的工作流 |
| GET | `/api/v2/workflow/nodes` | 公开 | 可用节点 |
| GET | `/api/v2/workflow/sessions/{sid}/status` | 公开 | `{status, currentNode}` |
| GET | `/api/v2/workflow/sessions/{sid}/report` | 公开 | 最新检查点，可带 `nodeName` |
| GET | `/api/v2/workflow/sessions/{sid}/events` | 公开 | 全部事件 |
| GET | `/api/v2/workflow/sessions/{sid}/stream` | 登录 | SSE，可带 `afterSeq` |
| POST | `/api/v2/workflow/sessions/{sid}/abort` | 管理 | 中止 |

`sid` 是会话的 UUID 句柄。7 条已注册工作流中只有 4 条能经此入口解析出节点链，见 [工作流引擎](../03-模块说明/工作流引擎.md)。

### 2.7 RAM 需求评估

模块：[RAM需求评估](../03-模块说明/RAM需求评估.md)。`/api/ram/**` 不经过登录拦截，读写都公开。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/ram/sessions` | 管理 | 创建需求评估会话 |
| GET | `/api/ram/sessions` | 公开 | 会话列表 |
| GET | `/api/ram/sessions/{sid}` | 公开 | 会话信息 |
| GET | `/api/ram/sessions/{sid}/stream` | 登录 | SSE，可带 `afterSeq` |
| GET | `/api/ram/sessions/{sid}/events` | 公开 | 事件回放 |
| POST | `/api/ram/sessions/{sid}/clarify` | 管理 | 提交澄清 |
| POST | `/api/ram/sessions/{sid}/resume` | 管理 | 恢复 |
| POST | `/api/ram/sessions/{sid}/confirm` | 管理 | 节点确认 |
| POST | `/api/ram/sessions/{sid}/nodes/tech-plan` | 管理 | 手动触发技术方案节点 |
| POST | `/api/ram/sessions/{sid}/abort` | 管理 | 中止 |
| GET | `/api/ram/health` | 公开 | 健康检查 |
| GET | `/api/ram/sessions/{sid}/clarify-rounds` | 公开 | 澄清轮次 |
| POST | `/api/ram/sessions/{sid}/rerun-from/{nodeName}` | 管理 | 从节点重跑 |
| POST | `/api/ram/sessions/{sid}/rerun-from-round/{roundNo}` | 管理 | 从澄清轮重跑 |
| GET | `/api/ram/sessions/{sid}/export/md` | 公开 | 导出 Markdown |
| POST | `/api/ram/status/start` | 管理 | 项目现状分析 |
| GET | `/api/ram/status/{sid}/report` | 公开 | 现状报告 |
| POST | `/api/ram/status/phase2/v2/start` | 管理 | Phase2 精准定位 v2（多链路编排） |
| GET | `/api/ram/status/phase2/v2/{sid}/status` | 公开 | Phase2 v2 进度 |
| GET | `/api/ram/status/phase2/v2/{sid}/report` | 公开 | Phase2 v2 分层报告 |
| POST | `/api/ram/chat/sessions` | 管理 | 创建对话会话 |
| POST | `/api/ram/chat/{sid}/messages` | 管理 | 发消息 |
| GET | `/api/ram/chat/{sid}/events` | 公开 | 对话事件 |
| GET | `/api/ram/chat/sessions` | 公开 | 对话会话列表 |
| PATCH | `/api/ram/chat/{sid}/title` | 管理 | 重命名 |
| DELETE | `/api/ram/chat/{sid}` | 管理 | 删除会话 |
| POST | `/api/ram/chat/{sid}/inject` | 管理 | 轮次进行中插入消息（成功返回 202） |
| POST | `/api/ram/chat/{sid}/interrupt` | 管理 | 中断当前轮 |

### 2.8 日志与运维

模块：[日志云与运维](../03-模块说明/日志云与运维.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/log/query` | 公开 | 查询日志云（纯读 POST 白名单），请求体 `LogQueryDto` |
| POST | `/api/log/analyze` | 管理 | 提交分析（`LogAnalyzeRequest`），返回 `reportId` |
| GET | `/api/log/reports` | 公开 | 报告列表 |
| GET | `/api/log/reports/by-app/{appId}` | 公开 | 按应用 |
| GET | `/api/log/report/{id}` | 公开 | 报告详情 |
| POST | `/api/log/report/{id}/reanalyze` | 管理 | 重新分析 |
| GET | `/api/log/report/{id}/status` | 公开 | 状态 |
| DELETE | `/api/log/report/{id}` | 管理 | 删除 |
| GET | `/api/log/report/{id}/export/md` | 公开 | 导出 Markdown |
| GET | `/api/log/reports/export/zip` | 公开 | 批量导出 ZIP |
| POST | `/api/log/report/{id}/followup` | 管理 | 发起追问 |
| POST | `/api/log/followup/{sessionId}/message` | 管理 | 继续追问 |
| POST | `/api/v2/log/analyze` | 管理 | v2 分析，请求体与响应同 v1 |
| POST | `/api/v2/log/report/{id}/reanalyze` | 管理 | v2 重新分析 |
| GET | `/api/v2/log/report/{id}/status` | 公开 | 委托 v1 |
| GET | `/api/v2/log/report/{id}` | 公开 | 委托 v1 |
| GET | `/api/log/config/graphed-projects` | 公开 | 已建图项目 |
| GET | `/api/log/config` | 公开 | 拉取配置列表 |
| GET | `/api/log/config/{appId}` | 公开 | 单条配置 |
| POST | `/api/log/config` | 管理 | 保存配置 |
| DELETE | `/api/log/config/{appId}` | 管理 | 删除配置 |
| POST | `/api/log/config/{appId}/toggle` | 管理 | 启用 / 停用 |
| GET | `/api/ops/health` | 公开 | 健康检查 |
| POST | `/api/ops/analysis/impact` | 公开 | 影响分析 |
| GET | `/api/ops/docs/interface` | 公开 | 按 `uri` 生成接口文档 |
| POST | `/api/ops/logs/download` | 公开 | 下载错误日志 |

### 2.9 APM

模块：[APM故障诊断](../03-模块说明/APM故障诊断.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/apm/launch` | 管理 | 启动目标进程 |
| POST | `/api/apm/execute` | 管理 | 向目标发 HTTP 请求 |
| POST | `/api/apm/stop` | 管理 | 停止目标进程 |
| GET | `/api/apm/sessions` | 公开 | 会话列表，`limit` 默认 20 |
| GET | `/api/apm/session/{id}` | 公开 | 会话详情 |
| GET | `/api/apm/spans/{sessionId}` | 公开 | span 列表 |
| GET | `/api/apm/trace/{traceId}` | 公开 | span 树 |
| GET | `/api/apm/report/{sessionId}` | 公开 | 调试报告 |
| GET | `/api/apm/process-output/{sessionId}` | 公开 | 进程输出，`maxLines` 默认 100 |
| POST | `/api/apm/dev/register-session` | 管理 | 开发用：注册会话。调试钩子，仅 `dev` profile 开放，其它 profile 一律 404 |
| POST | `/api/apm/diagnose` | 管理 | 提交诊断；`traceId`、`projectPath` 必填 → `reportId` |
| GET | `/api/apm/diagnose/{reportId}` | 公开 | 诊断报告 |
| GET | `/api/apm/diagnose/{reportId}/status` | 公开 | 状态 |
| DELETE | `/api/apm/diagnose/{reportId}` | 管理 | 取消 |
| GET | `/api/apm/test-cases` | 公开 | 用例列表，参数 `projectPath` |
| GET | `/api/apm/test-cases/{id}` | 公开 | 单条 |
| POST | `/api/apm/test-cases` | 管理 | 新建 |
| PUT | `/api/apm/test-cases/{id}` | 管理 | 更新 |
| DELETE | `/api/apm/test-cases/{id}` | 管理 | 删除 |
| POST | `/v1/traces` | 管理 | OTLP/HTTP protobuf 上报 |
| POST | `/v1/traces` | 管理 | OTLP/JSON 上报（与上一行同路径，按请求体类型分流） |

### 2.10 影响分析与合并影响分析

模块：[影响分析与风险评估](../03-模块说明/影响分析与风险评估.md)、[合并影响分析](../03-模块说明/合并影响分析.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/impact/analyze` | 公开 | 影响分析，返回 `ImpactReport`（不包 `ApiResponse`） |
| POST | `/api/impact/testcases` | 公开 | 推荐用例 |
| POST | `/api/impact/risk` | 公开 | 风险评估，返回 `RiskAssessment` |
| GET | `/api/impact/preview` | 公开 | `className`、`methodName` |
| POST | `/api/impact/batch` | 公开 | 批量分析 |
| GET | `/api/impact/summary/{reportId}` | 公开 | 摘要 |
| GET | `/api/merge-analysis/branches` | 公开 | 分支列表，参数 `projectPath` |
| POST | `/api/merge-analysis/diff` | 公开 | `{projectPath, sourceBranch, targetBranch}`（纯读 POST 白名单） |
| GET | `/api/merge-analysis/queue` | 公开 | 队列与运行状态（v6） |
| POST | `/api/merge-analysis/sessions` | 管理 | 创建会话并异步分析 |
| GET | `/api/merge-analysis/sessions/{sid}` | 公开 | 会话信息 |
| POST | `/api/merge-analysis/sessions/{sid}/confirm` | 管理 | 确认检查点（v6） |
| POST | `/api/merge-analysis/sessions/{sid}/rerun-from/{nodeName}` | 管理 | 从节点重跑 |
| GET | `/api/merge-analysis/sessions/{sid}/stream` | 登录 | SSE |
| GET | `/api/merge-analysis/sessions` | 公开 | 会话列表，`limit` 默认 50 |
| GET | `/api/merge-analysis/sessions/{sid}/events` | 公开 | 事件 |
| GET | `/api/merge-analysis/sessions/{sid}/export/md` | 公开 | 导出 Markdown |

### 2.11 对话

模块：[智能诊断与对话](../03-模块说明/智能诊断与对话.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/chat/{agentType}` | 管理 | SSE 对话；`agentType` 取自 `hisi.agents.*`，未配置返回 HTTP 404 |
| POST | `/api/chat/_list` | 公开 | 可用的 `agentType`（纯读 POST 白名单） |

### 2.12 修复会话

模块：[修复引擎fixengine](../03-模块说明/修复引擎fixengine.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| POST | `/api/fix/sessions` | 管理 | 参数 `reportId` → 会话 ID |
| POST | `/api/fix/sessions/{sessionId}/follow-up` | 管理 | 请求体为纯文本消息 |
| GET | `/api/fix/sessions/{sessionId}/history` | 公开 | 对话事件 |
| GET | `/api/fix/sessions` | 公开 | 参数 `reportId` |
| GET | `/api/fix/sessions/{sessionId}` | 公开 | 会话信息 |

### 2.13 项目、Git 与分组

模块：[远程项目管理](../03-模块说明/远程项目管理.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/git/status` | 公开 | 参数 `path` |
| POST | `/api/git/checkout` | 管理 | `{path, branch}` |
| POST | `/api/git/pull` | 管理 | — |
| GET | `/api/git/logs` | 公开 | `path`、`limit`（默认 10） |
| GET | `/api/git/commits` | 管理 | `path`、`limit`（默认 50） |
| GET | `/api/git/commit-diff` | 公开 | `path`、`commitId` |
| POST | `/api/git/update-all` | 管理 | `{projectDir}` |
| POST | `/api/git/fetch` | 管理 | 批量克隆 / 拉取 |
| GET | `/api/projects/list` | 公开 | 项目列表 |
| POST | `/api/projects/clone` | 管理 | 克隆 |
| GET | `/api/projects/scan-git-repos` | 公开 | 扫描本地 Git 仓库 |
| GET | `/api/remote-projects` | 公开 | 列表 |
| POST | `/api/remote-projects` | 管理 | 登记 |
| PUT | `/api/remote-projects/{id}` | 管理 | 更新 |
| DELETE | `/api/remote-projects/{id}` | 管理 | 删除 |
| POST | `/api/remote-projects/{id}/clone` | 管理 | 异步克隆 |
| POST | `/api/remote-projects/{id}/pull` | 管理 | 异步拉取 |
| GET | `/api/project-group` | 公开 | 分组列表 |
| POST | `/api/project-group` | 管理 | 保存分组 |
| DELETE | `/api/project-group/{appId}` | 管理 | 删除分组 |
| GET | `/api/project-name-group` | 公开 | 名称分组列表 |
| POST | `/api/project-name-group` | 管理 | 保存 |
| DELETE | `/api/project-name-group/{groupName}` | 管理 | 删除 |
| GET | `/api/kg-schedules` | 公开 | 定时任务列表 |
| POST | `/api/kg-schedules` | 管理 | 新建 |
| PUT | `/api/kg-schedules/{id}` | 管理 | 更新 |
| DELETE | `/api/kg-schedules/{id}` | 管理 | 删除 |
| GET | `/api/glossary` | 公开 | 参数 `projectPath` |
| POST | `/api/glossary` | 管理 | 新增术语 |
| PUT | `/api/glossary/{id}` | 管理 | 更新 |
| DELETE | `/api/glossary/{id}` | 管理 | 删除 |

### 2.14 技能、提示词与 MCP

模块：[技能市场与提示词](../03-模块说明/技能市场与提示词.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/skills/list` | 公开 | — |
| GET | `/api/skills/status` | 公开 | 参数 `projectDir` |
| GET | `/api/skills/detail/{id}` | 公开 | — |
| GET | `/api/skills/categories` | 公开 | — |
| GET | `/api/skills/by-category` | 公开 | 参数 `category` |
| GET | `/api/skill-market/list` | 公开 | — |
| GET | `/api/skill-market/project-status` | 公开 | 参数 `projectDir` |
| GET | `/api/skill-market/detail/{id}` | 公开 | — |
| POST | `/api/skill-market/install` | 管理 | — |
| POST | `/api/skill-market/uninstall` | 管理 | — |
| GET | `/api/skill-market/check-updates` | 公开 | 参数 `projectDir` |
| POST | `/api/skill-market/update` | 管理 | — |
| GET | `/api/kg-skills-kit/list` | 公开 | — |
| POST | `/api/kg-skills-kit/install/{skillId}` | 管理 | — |
| POST | `/api/kg-skills-kit/uninstall/{skillId}` | 管理 | — |
| POST | `/api/kg-skills-kit/install-all` | 管理 | — |
| POST | `/api/kg-skills-kit/uninstall-all` | 管理 | — |
| GET | `/api/kg-skills-kit/guide` | 公开 | — |
| GET | `/api/prompts` | 公开 | 模板列表 |
| GET | `/api/prompts/{key}` | 公开 | 单个模板 |
| PUT | `/api/prompts/{key}` | 管理 | `{content, variables}` |
| POST | `/api/prompts/{key}/render` | 公开 | 请求体为变量 `Map` |
| POST | `/api/prompts/extract-variables` | 公开 | `{content}` |

### 2.15 团队平台、内网接入、评测与网关（v6.0 新增）

模块：[团队平台与路径翻译](../03-模块说明/团队平台与路径翻译.md)、[Agent评测台](../03-模块说明/Agent评测台.md)、[LLM网关](../03-模块说明/LLM网关.md)、[工作台与自动修复](../03-模块说明/工作台与自动修复.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/team/projects` | 登录 | 已登记团队项目列表 |
| POST | `/api/team/projects` | 管理 | 登记团队项目 |
| GET | `/api/team/projects/{id}` | 登录 | 团队项目详情 |
| PUT | `/api/team/projects/{id}` | 管理 | 更新团队项目 |
| DELETE | `/api/team/projects/{id}` | 管理 | 删除团队项目 |
| GET | `/api/team/projects/{id}/members` | 登录 | 项目成员列表 |
| POST | `/api/team/projects/{id}/members` | 登录 | 添加项目成员 |
| DELETE | `/api/team/projects/{id}/members/{userId}` | 登录 | 移除项目成员 |
| GET | `/api/team/projects/{projectId}/paths/resolve` | 登录 | 逻辑相对路径 → 服务端绝对路径翻译 |
| GET | `/api/team/projects/{projectId}/graph/file` | 登录 | 按 `projectId` + 相对路径查图谱节点 |
| GET | `/api/team/bind` | 登录 | 查询 multica 身份绑定列表 |
| POST | `/api/team/bind` | 登录 | 绑定 `multica_user_id` |
| DELETE | `/api/team/bind/{username}` | 管理 | 解绑 |
| GET | `/api/workbench/intranet/platforms` | 公开 | 已注册内网问题平台列表 |
| POST | `/api/workbench/intranet/pull` | 管理 | 手动拉取内网平台待办 |
| POST | `/api/workbench/intranet/test-connection/{platformKey}` | 管理 | 连通性检测 |
| GET | `/api/center/pending` | 公开 | 全局待人工确认事项汇总（工作台/RAM/合入） |
| GET | `/api/center/running` | 公开 | 全局运行中任务汇总 |
| GET | `/api/eval/suites` | 公开 | 评测集列表 |
| GET | `/api/eval/runs` | 公开 | 评测运行历史 |
| GET | `/api/eval/runs/{id}` | 公开 | 单次评测详情 |
| POST | `/api/eval/runs/{suite}` | 管理 | 触发评测集运行 |
| GET | `/api/eval/candidates` | 公开 | 评测候选池 |
| POST | `/api/eval/candidates/refresh` | 管理 | 刷新候选池 |
| POST | `/api/eval/candidates/{id}/approve` | 管理 | 审批入库 |
| POST | `/api/eval/candidates/{id}/reject` | 管理 | 驳回候选 |
| GET | `/api/llm-gateway/status` | 公开 | 模型网关探测状态 |
| ANY | `/api/llm-proxy` | 回环 | 本机 LLM 代理转发 |

### 2.16 配置与设置

模块：[REST接口层](../03-模块说明/REST接口层.md)。

| 方法 | 路径 | 鉴权 | 说明 |
|------|------|------|------|
| GET | `/api/config` | 公开 | 参数 `key` |
| PUT | `/api/config` | 管理 | `{key, value, updatedBy}` |
| GET | `/api/config/project-dir` | 公开 | — |
| GET | `/api/config/selected-project` | 公开 | — |
| GET | `/api/settings/config` | 登录 | 读取设置 |
| POST | `/api/settings/config` | 管理 | 保存设置并持久化 |
| GET | `/api/settings/proxy` | 登录 | 代理设置 |
| POST | `/api/settings/proxy` | 管理 | 修改代理（运行时生效并持久化） |

---

## 3. SSE 接口

| 接口 | 鉴权 | 事件形态 |
|------|------|---------|
| `POST /api/chat/{agentType}` | 管理 | 命名事件 `session`；未命名 `data` 为 `{"choices":[{"delta":{"content":"<增量>"}}]}`；结束 `data: [DONE]`；出错为命名事件 `error` |
| `GET /api/ram/sessions/{sid}/stream`、`GET /api/v2/workflow/sessions/{sid}/stream` | 登录（一次性票据） | 每个 tick 发注释行 `heartbeat`；按 `seq` 回放 `{seq, type, payload}`；补发合成事件 `CLARIFY_REQUIRED`、`HITL_REQUIRED`、`RUN_COMPLETED`、`RUN_FAILED`、`RUN_ABORTED` 后关流 |
| `GET /api/merge-analysis/sessions/{sid}/stream` | 登录（一次性票据） | 回放事件；结束时补发 `RUN_COMPLETED` 或 `RUN_FAILED` |

3 个事件流路径由 `config.SseTicketFilter` 前置校验：无票据、票据过期（60 秒）、已用过或与路径不符，均返回 401 `{"code":401,"message":"SSE 票据无效或已过期"}`；带 `?token=<JWT>` 同样 401（2026-12-09 真机实测，管理员令牌也不例外）。

```mermaid
sequenceDiagram
    participant C as 客户端
    participant S as 服务端

    C->>S: POST /api/auth/sse-ticket (Bearer JWT)
    S-->>C: {"ticket": "...", "expiresIn": 60}（60秒单次有效，绑定流路径）
    C->>S: GET /api/v2/workflow/sessions/{sid}/stream?ticket=...&afterSeq=0
    S-->>C: 注释行 heartbeat
    loop 轮询 agent_event
        S-->>C: data: {"seq":1,"type":"NODE_START","payload":{...}}
        S-->>C: data: {"seq":2,"type":"CHECKPOINT","payload":{...}}
    end
    S-->>C: data: {"seq":3,"type":"RUN_COMPLETED","payload":{}}
    Note over S: 关闭连接
```

---

## 4. WebSocket 端点（5 个）

| 端点 | 连接要求 | 用途 |
|------|---------|------|
| `/ws/apm` | `?token=<JWT>`；连接后发 `{"action":"connect","sessionId":"..."}` | APM 调试的 span 与进程输出 |
| `/ws/ram-chat`、`/ws/ram-chat/{sid}` | `?token=<JWT>`；需带会话 ID，否则被关闭 | RAM 对话的流式回复 |
| `/ws/log-analysis` | `?token=<JWT>&reportId=...` | 日志分析节点进度 |
| `/ws/log-followup` | `?token=<JWT>&sessionId=...` | 日志追问 |
| `/ws/agent` | `?token=<JWT>` | 统一网关（频道化路由） |

全部 5 个端点均在 `WebSocketConfig` 中挂接 `JwtHandshakeInterceptor` 校验握手令牌；允许来源取 `cors.allowed-origins`。完整协议见 [WebSocket与实时通道](../03-模块说明/WebSocket与实时通道.md)。

---

## 5. 错误码总表

### 5.1 HTTP 状态码

| HTTP 状态 | 来源 | 典型场景 |
|-----------|------|---------|
| 400 | `GlobalExceptionHandler` | `IllegalArgumentException`、缺参、校验失败 |
| 401 | `AdminOnlyInterceptor` | 未登录访问需登录的接口 |
| 403 | `AdminOnlyInterceptor` | 非管理员执行写操作 |
| 404 | 个别控制器（如 `AgentChatController`、导出接口） | `agentType` 未配置、参数缺失 |
| 500 | `GlobalExceptionHandler` | 未预期异常 |
| 503 / 504 / 500 | `SearchErrorCode` | 向量服务不可用、超时、图谱服务异常 |
| 202 | 个别接口的语义返回值 | 如 RAM 对话的 `inject`（类注释所述） |

### 5.2 响应体 `code`

| `code` | 含义 |
|-------|------|
| 200 | 成功 |
| 400 | 参数错误（多数控制器用 `ApiResponse.error(400, ...)`） |
| 401 | 未登录 / 用户名或口令错误（`/api/auth/login`） |
| 403 | 无权限 |
| 404 | 资源不存在（会话、快照、待办、运行等） |
| 409 | 状态冲突（用户名已存在、待办已有运行、运行不在可确认状态） |
| 500 | 业务失败 |

### 5.3 领域错误码

APM 诊断的数值错误码（1xxx / 2xxx / 3xxx / 4xxx / 5xxx / 9001）见 [APM故障诊断](../03-模块说明/APM故障诊断.md)。

---

## 6. 认证与安全

| 关注点 | 现状 |
|--------|------|
| 认证机制 | JWT（JJWT），`sub` 为用户名，`role` 声明；有效期 `jwt.expiration-ms` |
| 速率限制 | 接口层没有限流。限流只存在于出站方向：`UnifiedTextService`、`UnifiedEmbeddingService` 的令牌桶 |
| CORS | 来源取 `cors.allowed-origins`（默认 `*`），允许全部请求头与方法，允许携带凭证，预检缓存 3600 秒 |
| 敏感查询参数 | 全局异常处理写日志前会把 `token`、`password`、`secret` 等参数值替换为 `***` |
| WebSocket | 全部 5 个端点统一挂接 `JwtHandshakeInterceptor` 校验握手令牌；SSE 使用 `SseTicketFilter` 一次性票据 |

---

> **延伸阅读**：
> - 控制器清单与响应约定 → [REST接口层](../03-模块说明/REST接口层.md)
> - 鉴权规则实现 → [应用启动与全局配置](../03-模块说明/应用启动与全局配置.md)
> - 数据模型 → [06-数据模型](../06-数据模型/index.md)
> - 数据流 → [04-数据流程](../04-数据流程/index.md)
