# REST 接口层

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

| 属性 | 值 |
|------|-----|
| **所属层** | 接入层 |
| **目录** | `controller/` + 各业务包内的控制器（共 **53** 个 REST 控制器） |
| **规模** | **53** 个控制器，**314** 条活跃 HTTP 映射（308 条直接注解 + `WorkflowV2Controller` 继承 `WorkflowController` 的 6 条 GET） |
| **鉴权原则（v6 读写语义）** | 纯读类接口（含匿名只读 GET 与白名单纯读 POST）支持**匿名免登录**；只读 GET 中仅 `/api/team/**` 与 `/api/settings/**` 要求已登录；`/api/users/**`、`GET /api/git/commits` 与所有写操作/算力触发统一要求 **ADMIN**；`/v1/traces` 受 `OtlpLoopbackFilter` 回环保护 |

---

## 1. 层职责

**核心职责**：把 HTTP 请求路由到下游服务，统一响应包装、异常处理、鉴权与跨域。

| 约定 | 说明 |
|------|------|
| 注解风格 | 类上 `@RequestMapping`，方法上 `@GetMapping` / `@PostMapping` / `@PutMapping` / `@DeleteMapping` / `@PatchMapping` |
| 依赖注入 | 多为构造注入（`@RequiredArgsConstructor` + `final` 字段） |
| 统一响应 | `model.ApiResponse<T>`：`code`（200 成功）、`message`、`data`；另有 `isSuccess()` |
| 错误语义 | 拦截器产生的 401 / 403 用真实 HTTP 状态码；多数业务接口 HTTP 200、错误看 `code`；参数类异常（`IllegalArgumentException`、缺参、校验失败）是 HTTP 400；未预期异常 HTTP 500 |
| 数值序列化 | `Long` 一律输出为字符串 |
| 鉴权 | 由 `config/AdminOnlyInterceptor` 统一施加，控制器本身不写鉴权代码 |

---

## 2. 响应形态

并非所有接口都包 `ApiResponse`。按代码中的返回类型分四类：

| 形态 | 例子 |
|------|------|
| `ApiResponse<T>` | 绝大多数业务接口 |
| 裸领域对象 | `ImpactPredictionController`（`ResponseEntity<ImpactReport>` 等）、`SemanticSearchController.semanticSearchV2`（`Map`）、`OtlpReceiverController` |
| SSE | `AgentChatController.chat`、`RamController.stream`、`MergeAnalysisController.stream`、`WorkflowController.stream`（均为 `SseEmitter`，`produces = text/event-stream`） |
| 文件下载 | `LogAnalysisController`（导出 md / zip）、`MergeAnalysisController.exportReportMd`、`RamController.exportSessionAsMd`、`ArchitectureDiagnosisController.exportReport`、`OpsController.downloadLogs` |

SSE 与文件下载接口的协议细节见 [05-接口文档](../05-接口文档/index.md) 与 [WebSocket与实时通道](./WebSocket与实时通道.md)。

---

## 3. 鉴权矩阵（v6 读写语义）

规则由 `config/AdminOnlyInterceptor` + `RoutePaths.of(request)` 统一施加（防 `;params` / 百分号编码绕过），实现细节见 [应用启动与全局配置](./应用启动与全局配置.md) 与 [团队平台与路径翻译](./团队平台与路径翻译.md)：

| 分类 | 代表路径 / 规则 | 访问要求 |
|------|----------------|---------|
| 不经拦截器 | `/api/auth/**`（登录 / 注册 / `me`；`sse-ticket` 由控制器自校验登录）、`/mcp`、`/mcp-readonly`（见 `McpEndpointFilter`）、`/api/llm-proxy/**`、`/v1/traces` | 各自的闸门 |
| 公开认证与只读 GET | `/api/auth/login`、`/api/auth/register`、`/api/auth/me`、全部业务只读 GET（含 `/api/workbench/**`、`/api/ram/**`、`/api/v2/workflow/**`、`/api/center/**`、`/api/knowledge-graph/**`、`/api/config/**`、`/api/architecture-diagnosis/report?persist=false`） | **匿名可达**（免登录） |
| 纯读 POST 白名单 | 12 个固定路径：`/api/log/query`、`/api/vector-search/v2`、`/api/search/semantic/v2`、`/api/merge-analysis/diff`、`/api/prompts/extract-variables`、`/api/chat/_list`、`/api/impact/{analyze,testcases,risk,batch}`、`/api/ops/analysis/impact`、`/api/ops/logs/download`；外加单段 key 的 `/api/prompts/{key}/render` | **匿名可达**（免登录） |
| 登录可见 | `GET /api/team/**`、`GET /api/settings/**`、3 类 SSE 事件流 `/api/{ram,v2/workflow,merge-analysis}/sessions/{sid}/stream`（须经一次性票据）、`POST /api/auth/sse-ticket`；另有两类「拦截器放行、控制器裁决」的写操作：项目成员增删改（ADMIN 或该项目 LEAD）与 `POST /api/team/bind` | 有效 JWT（`MEMBER` / `ADMIN`） |
| 管理员专属 | 其余全部写操作（POST/PUT/PATCH/DELETE）、`/api/users/**`（含 GET）、`GET /api/git/commits`（内部执行 `git fetch`）、`GET /api/architecture-diagnosis/report`（省略 `persist` 或 `persist≠false`） | 有效 JWT 且 `role=ADMIN` |

令牌来源：`Authorization: Bearer <token>`；SSE 事件流无法带请求头，已登录后调 `POST /api/auth/sse-ticket` 换取 **60 秒**单次票据（绑定流路径），以 `?ticket=<ticket>` 打开，由 `SseTicketFilter` 核销；流路径不再接受 `?token=`（2026-12-09 真机实测带管理员令牌同样 401）。

---

## 4. 控制器清单（53 个）

| 控制器 | 前缀 | 端点数 | 模块文档 |
|--------|------|-------|---------|
| `KnowledgeGraphV2Controller` | `/api/v2/knowledge-graph` | 36 | [知识图谱构建](./知识图谱构建.md) |
| `KnowledgeGraphController` | `/api/knowledge-graph` | 34 | [知识图谱构建](./知识图谱构建.md) |
| `RamController` | `/api/ram` | 15 | [RAM需求评估](./RAM需求评估.md) |
| `WorkbenchController` | `/api/workbench` | 13 | [工作台与自动修复](./工作台与自动修复.md) |
| `LogAnalysisController` | `/api/log` | 12 | [日志云与运维](./日志云与运维.md) |
| `MergeAnalysisController` | `/api/merge-analysis` | 11 | [合并影响分析](./合并影响分析.md) |
| `ApmController` | `/api/apm` | 10 | [APM故障诊断](./APM故障诊断.md) |
| `EvalController` | `/api/eval` | 8 | [Agent评测台](./Agent评测台.md) |
| `ProjectRegistryController` | `/api/team/projects` | 8 | [团队平台与路径翻译](./团队平台与路径翻译.md) |
| `RamChatController` | `/api/ram/chat` | 8 | [RAM需求评估](./RAM需求评估.md) |
| `WorkflowV2Controller` | `/api/v2/workflow` | 8（含继承 6 条 GET） | [工作流引擎](./工作流引擎.md) |
| `GitController` | `/api/git` | 7 | [远程项目管理](./远程项目管理.md) |
| `SkillMarketController` | `/api/skill-market` | 7 | [技能市场与提示词](./技能市场与提示词.md) |
| `AppLogConfigController` | `/api/log/config` | 6 | [日志云与运维](./日志云与运维.md) |
| `ImpactPredictionController` | `/api/impact` | 6 | [影响分析与风险评估](./影响分析与风险评估.md) |
| `KgSkillsKitController` | `/api/kg-skills-kit` | 6 | [技能市场与提示词](./技能市场与提示词.md) |
| `RemoteProjectController` | `/api/remote-projects` | 6 | [远程项目管理](./远程项目管理.md) |
| `VectorGenerationController` | `/api/vector-generation` | 6 | [知识图谱构建](./知识图谱构建.md) |
| `ApmTestCaseController` | `/api/apm/test-cases` | 5 | [APM故障诊断](./APM故障诊断.md) |
| `FixSessionController` | `/api/fix/sessions` | 5 | [修复引擎fixengine](./修复引擎fixengine.md) |
| `PromptController` | `/api/prompts` | 5 | [技能市场与提示词](./技能市场与提示词.md) |
| `SemanticSearchController` | `/api/search` | 5 | [Neo4j图存储与检索](./Neo4j图存储与检索.md) |
| `SkillController` | `/api/skills` | 5 | [技能市场与提示词](./技能市场与提示词.md) |
| `ArchitectureDiagnosisController` | `/api/architecture-diagnosis` | 4 | [架构诊断](./架构诊断.md) |
| `AuthController` | `/api/auth` | 4 | [应用启动与全局配置](./应用启动与全局配置.md) |
| `ConfigController` | `/api/config` | 4 | 本页第 6 节 |
| `DiagnoseController` | `/api/apm/diagnose` | 4 | [APM故障诊断](./APM故障诊断.md) |
| `GlossaryController` | `/api/glossary` | 4 | [远程项目管理](./远程项目管理.md) |
| `KgScheduleController` | `/api/kg-schedules` | 4 | [远程项目管理](./远程项目管理.md) |
| `LogAnalysisV2Controller` | `/api/v2/log` | 4 | [日志云与运维](./日志云与运维.md) |
| `OpsController` | `/api/ops` | 4 | [日志云与运维](./日志云与运维.md) |
| `SettingsController` | `/api/settings` | 4 | 本页第 6 节 |
| `CrossServiceLinkController` | `/api/knowledge-graph/cross-service` | 3 | [知识图谱构建](./知识图谱构建.md) |
| `FrontendBackendLinkController` | `/api/knowledge-graph/frontend-backend` | 3 | [知识图谱构建](./知识图谱构建.md) |
| `IntranetPlatformController` | `/api/workbench/intranet` | 3 | [工作台与自动修复](./工作台与自动修复.md) |
| `ProjectController` | `/api/projects` | 3 | [远程项目管理](./远程项目管理.md) |
| `ProjectGroupController` | `/api/project-group` | 3 | [远程项目管理](./远程项目管理.md) |
| `ProjectNameGroupController` | `/api/project-name-group` | 3 | [远程项目管理](./远程项目管理.md) |
| `RamPhase2V2Controller` | `/api/ram/status/phase2/v2` | 3 | [RAM需求评估](./RAM需求评估.md) |
| `TeamBindingController` | `/api/team/bind` | 3 | [团队平台与路径翻译](./团队平台与路径翻译.md) |
| `AgentChatController` | `/api/chat` | 2 | [智能诊断与对话](./智能诊断与对话.md) |
| `CenterController` | `/api/center` | 2 | [工作台与自动修复](./工作台与自动修复.md) |
| `GenerationController` | `/api/knowledge-graph` | 2 | [知识图谱构建](./知识图谱构建.md) |
| `KgPathAdminController` | `/api/knowledge-graph/admin` | 2 | [知识图谱构建](./知识图谱构建.md) |
| `OtlpReceiverController` | `/v1/traces` | 2 | [APM故障诊断](./APM故障诊断.md) |
| `ProjectPathController` | `/api/team/projects/{projectId}/...` | 2 | [团队平台与路径翻译](./团队平台与路径翻译.md) |
| `RamStatusController` | `/api/ram/status` | 2 | [RAM需求评估](./RAM需求评估.md) |
| `UserController` | `/api/users` | 2 | [应用启动与全局配置](./应用启动与全局配置.md) |
| `VectorSearchController` | `/api/vector-search` | 2 | [Neo4j图存储与检索](./Neo4j图存储与检索.md) |
| `CodeHubFetchController` | `/api/git/fetch` | 1 | [远程项目管理](./远程项目管理.md) |
| `LlmGatewayStatusController` | `/api/llm-gateway/status` | 1 | [LLM网关](./LLM网关.md) |
| `LlmProxyController` | `/api/llm-proxy` | 1 | [LLM网关](./LLM网关.md) |
| `RefreshController` | `/api/knowledge-graph/refresh` | 1 | [知识图谱构建](./知识图谱构建.md) |

> 注：早期版本的浏览器终端会话控制器与旧诊断控制器已移除；`OtlpReceiverController` 两条映射同为 `POST /v1/traces`（protobuf / JSON）。

---

## 5. 路由关系图

```mermaid
flowchart LR
    CLI["客户端"]:::entry
    subgraph AUTH["不经过登录拦截"]
        A1["/api/auth"]:::process
        A2["/api/search<br/>/api/vector-search"]:::process
        A3["/api/ram"]:::process
    end
    subgraph LOGIN["全部方法需登录"]
        L1["/api/v2/workflow"]:::proc2
        L2["/api/workbench"]:::proc2
    end
    subgraph READ["GET 放行，写操作需管理员"]
        R1["知识图谱 / 检索 / 向量"]:::process
        R2["日志 / APM / 影响分析 / 合并分析"]:::process
        R3["项目 / Git / 调度 / 分组 / 术语"]:::process
        R4["技能 / 提示词 / MCP / 会话 / 配置"]:::process
    end
    EXT["/v1/traces<br/>OTLP 接收（POST，需管理员）"]:::process

    CLI --> AUTH
    CLI --> LOGIN
    CLI --> READ
    CLI --> EXT

    classDef entry fill:#1565c0,stroke:#0d47a1,color:#fff
    classDef process fill:#e3f2fd,stroke:#1976d2,color:#0d47a1
    classDef proc2 fill:#fff8e1,stroke:#f57c00,color:#e65100
```

---

## 6. 应用配置与设置接口

这两个控制器体量小、不属于任何业务模块，放在本页说明。

### 6.1 `ConfigController` `/api/config`

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/config?key=` | 读取一条运行时配置（表 `app_config`：`key`、`value`、`updated_at`） |
| PUT | `/api/config` | 更新，请求体 `{key, value, updatedBy}` |
| GET | `/api/config/project-dir` | 项目目录 |
| GET | `/api/config/selected-project` | 当前选中的项目 |

### 6.2 `SettingsController` `/api/settings`

类注释：为前端的设置页提供读写 `application.yml` 的接口。

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/settings/config` | 读取配置 |
| POST | `/api/settings/config` | 保存配置，并持久化到 `application.yml` |
| GET | `/api/settings/proxy` | 读取代理设置（`ProxyConfig`） |
| POST | `/api/settings/proxy` | 修改代理设置：内存立即生效，并持久化 |

配置文件的查找顺序（代码中的候选位置）：工作目录下的 `config/application.yml`、用户目录 `.hisi-devtool/application.yml`，找不到时回退到 classpath 的 `application.yml`。

---

## 7. 错误处理

```mermaid
sequenceDiagram
    participant C as 客户端
    participant F as JwtAuthFilter
    participant I as AdminOnlyInterceptor
    participant CT as Controller
    participant EH as GlobalExceptionHandler

    C->>F: HTTP 请求
    F->>F: 解析令牌，写入 SecurityContext
    F->>I: 放行
    alt 不满足路径与方法规则
        I-->>C: HTTP 401 / 403（ApiResponse）
    else 通过
        I->>CT: 调用
        CT-->>C: 多数情况 HTTP 200 + ApiResponse
        Note over CT,EH: 抛异常时由 GlobalExceptionHandler 转换
    end
```

| 异常 | 结果 |
|------|------|
| `IllegalArgumentException` / 缺参 / 校验失败 | HTTP 400 + `ApiResponse(code=400)` |
| `SearchException` | 按 `SearchErrorCode` 的状态码 |
| 其他 | HTTP 500；SSE 或路径含 `/stream`、`/chat` 时返回纯文本 |

---

## 8. 已知问题与扩展点

| 问题 | 说明 |
|------|------|
| 响应包装不统一 | 多数包 `ApiResponse`，部分返回裸对象或 `Map` |
| 错误语义不统一 | 拦截器用真实状态码，业务接口多用 body 内 `code` |
| 路径前缀分散 | 知识图谱相关接口分布在 `/api/knowledge-graph`、`/api/v2/knowledge-graph`、`/api/vector-search`、`/api/search`、`/api/vector-generation` |
| 巨类控制器 | `KnowledgeGraphController` 58 个端点、约 3700 行 |
| 继承得到的映射易被忽略 | `WorkflowV2Controller` 的 6 个端点来自不带控制器注解的基类 |
| 写接口大量要求管理员 | 包括 OTLP 上报 `/v1/traces` |

| 扩展点 | 方式 |
|-------|------|
| 新增接口 | 新建或扩展控制器，注入服务；无须改编排配置 |
| 调整鉴权范围 | 改 `AdminOnlyInterceptor` 的路径规则 |

---

## 9. 依赖关系

| 方向 | 依赖 | 用途 |
|------|------|------|
| 上游 | [应用启动与全局配置](./应用启动与全局配置.md) | 鉴权、CORS、异常处理、Jackson 配置 |
| 上游 | 全部业务模块的服务层 | 业务逻辑 |

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - 全部端点 → [05-接口文档](../05-接口文档/index.md)
> - 数据流 → [04-数据流程](../04-数据流程/index.md)
