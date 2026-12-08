# design.md — 团队运行平台 v6.0

> 自包含设计文档。证据引用格式 `路径:行号`（相对 multica 快照根 / 相对 `hisi-dev-tool`）；【推断】= 由代码推出未运行验证。

## 1. Context

### 1.1 产品目标

HiSi DevTool 从"单一 agent 工具"改造为**团队级 AI-native 研发&运维平台**：平台统一管理项目图谱、任务、技能、用量、统计与平台对接；团队成员本地 agent 工具作为**运行时**接入，优先使用客户端本地资源执行。经四轮决策（报告 §7），v6.0 = **自托管 multica 为控制面**（issue/任务/会话/运行时/用量/通知）+ **HiSi 运行时**（成员本机虚拟 daemon，跑 SDD 修复流水线）+ **HiSi 大前端为壳、multica 管理页同站内嵌（a′）**。

### 1.2 multica 外部事实包（执行者必读，全部源码实证）

| 事实 | 要点 | 证据 |
|---|---|---|
| 许可证 | Apache-2.0 + 附加条件：内部使用免费；嵌入商业分发需商业许可；UI 必须保留品牌；后端/CLI 使用需文档声明"基于 Multica"；条款可变 | 快照 `LICENSE:24-91` |
| 构建 | 官方镜像含无许可的 `ee/`；必须 `-tags oss` 自构建；**前端同样有商业特性 `packages/ee`（project-folders 等，独立 LICENSE），`web-providers.tsx:59` 无条件调用 `registerEE()`，无现成开关——oss web 构建必须自行门控（2026-12-07 PoC 实证）** | 快照 `Dockerfile:19`、`server/cmd/server/ee.go`；`apps/web/components/web-providers.tsx:7,59`；`packages/ee/README.md:1-8` |
| daemon 协议 | 无版本无文档；核心生命周期端点稳定；唯一版本化契约 = Public Plugin Action API v1（改不了 issue 状态/负责人/标签） | daemon-protocol-notes §8 |
| 虚拟 daemon | 最小 9 个 HTTP 调用；纯轮询可用（任务延迟 ≤30s）；provider 用自定义名 `hisi-devtool` 避开服务端按名分流；树内有 Qoder Cloud 桥先例（自标 PoC） | daemon-protocol-notes §7.2；`server/cmd/qoder-runtime/README.md:1` |
| 鉴权 | 控制面用成员 PAT（`mul_`）；claim 后得任务令牌 `mat_`（24h，绑用户/workspace/agent/run）；`mdt_` 是 Remote MCP broker 专用 | `server/internal/middleware/daemon_auth.go:99-112`；`apps/docs/content/docs/auth-tokens.mdx:80` |
| 离线 | 心跳 >150s 判 offline；运行中任务在重连宽限（默认 3h）内不失败；queued run 不漂机器 | `apps/docs/content/docs/daemon-runtimes.mdx:113-114` |
| 人工门 | issue 负责人是 agent 时，成员评论自动触发该 agent 新 run；agent 自己的评论不唤醒自己；唤醒指令最长 30 天 | `apps/docs/content/docs/issue-wakeups.mdx:55,71,77` |
| MCP 下发 | 插件 mcp 传输只支持 codex/claude/hermes/qoder/mcode（pi 不在内）；agent 级 `mcp_config` 支持任意请求头、对所有 runtime 生效 | plugin-notes §6(b) |
| 嵌入 | 前端页面无禁嵌头；cookie `SameSite=Strict` → 同站可行、跨站不行；后端 API 响应带 `frame-ancestors 'none'`；官方不承诺 | plugin-notes §7；`server/internal/middleware/csp.go:14-19` |
| 插件 | `plugins_v1` 默认关（dogfood 中）；v1 不用插件 | plugin-notes §0 |
| 同步 | 无出站 webhook；Action API 可读 issue/评论/转录、发评论、改标题描述；评论里 Markdown 链接可点击 | plugin-notes §4 |
| 版本 | 锁定 0.14.1；升级前对协议文件 diff 比对 + 契约重录 | daemon-protocol-notes §8 |

### 1.3 现有 HiSi 代码事实（执行者必读）

| 事实 | 证据（`hisi-dev-tool/src/main/java`） |
|---|---|
| 写闸：`AdminOnlyInterceptor` 对 POST/PUT/DELETE 要求 ADMIN；GET 除 `/api/users` 外匿名放行；`/api/workbench/**`、`/api/workflow/**` 需登录 | `config/AdminOnlyInterceptor.java:30-70` |
| 排除路径：`/api/auth/**`、`/api/search/**`、`/api/vector-search/**`、`/api/ram/**` 不进拦截器（RAM 写接口今日匿名可写） | `config/CorsConfig.java:31-37` |
| MCP：进程内 Spring AI，streamable HTTP `/mcp`；`McpEndpointFilter` 回环-only + `X-Scope-Token` 按会话记令牌；45 工具（Log4/Apm6/Act5/KgBridge6/KgQuery12/KgArchitecture8/KgScope1/MergeAnalysis3）；act_* 转发令牌为 Bearer 调内部 REST | `config/McpEndpointFilter.java:39-52`；`mcp/ActMcpTools.java:55-102` |
| 执行面：pi 经 `PiFlowClient`（`node cli.js --mode rpc`，环境变量 `PI_CODING_AGENT_DIR`/`HISI_LLM_KEY`/`HISI_SCOPE_TOKEN`）；`FlowToolManifest` 按流给工具清单；`PiAgentInstaller` 自检自愈安装 | `piagent/PiFlowClient.java`；`piagent/PiAgentInstaller.java:275-294` |
| SDD 流水线：`AgentRegistry` 的 `wb-autofix`（evidence→proposal→spec→tasks→develop→tests→e2e→ship；confirmGate=proposal、retryTarget=develop、maxIterations=3）；worktree 分支 `fix/wb-r<runId>-<hash8>`；交付只 commit，推送需开关 | `agentbase/AgentRegistry.java`；`workbench/service/stage/{DevelopStage,ShipStage}.java` |
| 密钥：`application-local.yml` 被打进 fat jar（必须迁移环境变量） | `hisi-dev-tool/target/devTools-1.0.0.jar` 内含 `BOOT-INF/classes/application-local.yml` |
| WS：5 个端点无鉴权；`JwtHandshakeInterceptor` 已写未接线 | `config/WebSocketConfig.java:55-77` |
| 模型出口：全部经 `LlmProxyController`（回环-only 代理，真密钥在 Java 进程内） | `llmgateway/LlmProxyController.java` |
| 图谱键：按服务器本地路径拼节点 ID（"按正斜杠路径建键"）；无项目表 | `mcp/McpToolSupport.java` |
| 前端：Vue3.5 + Element Plus + Pinia；项目选择存 localStorage；SSE 带 `?token=`；登录是弹窗 | `hisi-dev-tool-frontend/src/stores/app.ts`、`src/utils/request.ts` |

## 2. Goals / Non-Goals

**Goals**
- 团队 100 人：账号绑定、项目注册表、角色（全局超管/项目负责人/成员）、运行时登记。
- 成员本机运行时跑 SDD 修复流水线（复用执行面 ≈8,400 行），multica 当队列/看板/转录/通知；root 触发可选平台内置运行时（同一套代码两种部署）。
- 对外 MCP = 只读工具面、内网可达、暂不验令牌；act_* 挪到页面由管理员触发。
- 路径翻译层（projectId+相对路径 ↔ 规范路径），图谱内部键不动。
- a′ 界面：HiSi 壳 + 同站内嵌 multica 区；运行详情可深链；移动端两页。
- 同步收窄：HiSi→multica 只发评论/写描述（幂等键）；反向轮询对账。
- CodeHub/WeLink 经 HiSi 内网适配层；CodeHub 若兼容 GitLab API 则零代码。

**Non-Goals（v1 明确不做）**
SSO；插件系统（FF_PLUGINS_V1 不开）；UI 级项目隔离完整化（v1 只做后端过滤）；运行时自更新通道（v1 手动安装包 + 版本提醒）；按人动态 MCP 令牌；DSH/Superagent 引入；平台内置 pi 能力下架（保留，不动）。

## 3. 总体架构

```
                 ┌────────────────────────────────────────────────┐
                 │          内网 · 同一反代（同站，a′ 硬门槛）          │
 浏览器/手机 ───▶ │  HiSi 大前端(V3 壳)   multica 前端(同站内嵌, 保留品牌) │
                 │      │  HiSi 后端(Spring Boot)      │  multica server(Go,PG) │
                 │      │  · 项目注册表/账号绑定/角色     │  · issue/agent/runtime  │
                 │      │  · 路径翻译层 · 只读 MCP 面     │  · 用量/通知/工作流      │
                 │      │  · 同步对账器 · 排队 · 内网适配  │                        │
                 └──────┼──────────────────────────────┼────────────────────────┘
   成员机 HiSi 运行时（虚拟 daemon，provider=hisi-devtool）
   · 9 调用接入 · pi + SDD 流水线 · 本地 worktree/克隆/模型
```

## 4. 组件设计

### 4.1 team-platform 核心

**项目注册表**（新表 `sys_project`）：`id`(稳定 projectId)、`name`、`codehub_url`、`canonical_root`(平台侧 checkout 规范路径)、`git_branch_default`。项目成员关系表 `sys_project_member(project_id, user_id, role∈{LEAD,MEMBER})`。

**账号绑定**：`sys_user` 增 `multica_user_id`、`multica_pat_hash`(可选)。成员首次使用时调 `POST /api/team/bind`：提交 multica PAT → 后端调 multica 校验身份 → 记录绑定 → 签发 HiSi 会话。注销/换绑需管理员。

**运行时登记**：`sys_runtime(id, owner_user_id, multica_runtime_id, machine_name, registered_at, last_seen_at, runtime_version)`；登记本地路径 `sys_runtime_checkout(runtime_id, project_id, local_path)`。运行时令牌表 `sys_runtime_token(token_hash, runtime_id, member_user_id, project_ids, expires_at)`——签发时绑定成员×项目清单，30 天轮换，成员可自助吊销。

**权限闸补全（2026-12-08 按用户拍板修订为按读写语义分级）**：
- 接口按**读写语义**而非 GET/POST 区分：纯读类业务 GET 与 13 个严格纯读 POST（`/api/log/query`、`/api/vector-search/v2`、`/api/search/semantic/v2`、`/api/merge-analysis/diff`、`/api/prompts/extract-variables`、`/api/prompts/{key}/render`、`/api/chat/_list`、`/api/impact/{analyze,testcases,risk,batch}`、`/api/ops/analysis/impact`、`/api/ops/logs/download`）匿名免登录可达（200）。
- 依赖身份或配置的只读 GET（`/api/team/**`、`/api/settings/**`）要求登录（未登录 401，已登录成员 200）；敏感管理读（`/api/users/**`）与带写副作用 GET（`GET /api/architecture-diagnosis/report` 未传 `persist=false`、`GET /api/git/commits`）收进 ADMIN 闸（未登录 401、非管理员 403）。
- `CorsConfig` 排除路径收进闸：`/api/ram/**`、`/api/search/**`、`/api/vector-search/**` 写操作要求 ADMIN（纯读按上面口径放行）。
- WS 5 端点接 `JwtHandshakeInterceptor`；SSE 的 `?token=` 改短期一次性票据（60s、一次性、单端点）。
- 排队化：建图/合入分析触发入口改排队（单飞队列 + 排队位置反馈）。

### 4.2 路径翻译层

入向（MCP/API）：`(projectId, repo-relative-path)` → 校验 projectId ∈ 调用者可及项目 → 入口拒绝 `..` 与绝对路径（防路径穿越），归一化反斜杠与重复斜杠 → 大小写折叠映射 → 拼 `canonical_root` 成规范路径 → 查图谱。出向：规范路径 → 相对路径回传。图谱/前端存量按规范路径的用法不动。

**边界用例清单（每条一个测试）**：`..`/绝对路径注入；中文与空格编码；大小写（Windows 不敏感 vs 服务器）；斜杠混用；不存在的 projectId；成员不可及 projectId；图谱缺失路径返回"未收录"；同一文件两种写法去重。

### 4.3 MCP 双面

同一 `/mcp` 端点两个面，按来源分流：回环（127.0.0.1）→ 全量工具（现状，平台分析流不变）；内网 → **只读白名单**（Kg 查询/日志查询/诊断查询等只读工具；act_* 5 个与一切写效果工具不在名单）。内网面不验令牌、写审计日志（来源地址、时间、工具名）。`McpEndpointFilter` 的回环闸改造为"回环=全量、内网=只读、其余拒绝"。act_* 行为改为平台页面管理动作（复用其内部 REST 链路，页面已过 ADMIN 闸）。

### 4.4 multica 桥（multica-bridge）

**协议客户端**（虚拟 daemon 状态机）：9 调用 = register/heartbeat(≤15s)/claim/start(claim 后 90s 内，`dispatched_at` 逐字一致)/complete|fail/status 轮询(≤5s，取消唯一通道)/cancel-ack/prepare-lease(claim→start 超 ~75s 时)/deregister；重启时 recover-orphans。不变量：同一 daemon_id+workspace 只属一个成员 PAT；`max_tasks`=真实空闲槽位；messages seq 任务内递增不重；fail 的 `failure_reason` 用已知名单避开 6 个可重试值（除非想重试）；终态回调 5xx 重试；未知字段忽略、必需字段缺失显式报警。注册参数：provider=`hisi-devtool`、`runtime_mode=cloud`、`cli_version` 用 git-describe 形状。

**每成员专属 agent**：运行时登记成功时用成员 PAT 自动创建/更新成员名下 agent（Access=Only me，绑该 runtime，instructions=HiSi 修复流水线说明）；root 另有平台 agent 绑平台运行时。issue 由谁触发就指派给谁的 agent。

**同步对账器**：`debt_issue_map(debt_id, issue_uuid, issue_identifier, updated_at)`。HiSi→multica：发评论/写描述（请求带幂等键，multica 侧按 `idempotency_key` 去重——Qoder 桥已验证该字段存在）；multica→HiSi：专用服务账号（member 角色）PAT 轮询 issue 状态/评论（1–2 分钟周期），更新看板；不主动改 multica 状态；状态变更只认可验证事实（MR 状态、回归结果）。

### 4.5 HiSi 运行时（runtime-sdd）

**模块边界**：从 `hisi-dev-tool` 抽取独立 Maven 模块 `hisi-runtime`（依赖仅 Jackson/校验/SLF4J + 可选 JGit/HTTP），复用执行面 ≈8,400 行 + 改造证据/回归/交付三阶段；8 个抽取接口：RunEventSink、CancellationToken、ModelEndpoint、platformBaseUrl、LocalProcessManager、远程影响面、证据获取、运行时配置对象。平台侧 = `hisi-platform`，共用 core。

**阶段**（自管，multica 只见 run）：认领 → 取证（运行时令牌调平台取证包：图谱影响面/日志根因/规则来源）→ 方案（只读工具+MCP）→ **人工门（图 a）** → Spec → 任务 → 开发（pi+写工具，≤3 轮）→ 测试/E2E → 交付（分支名带 issue 标识；推送按设置）→ 用量上报。

**人工门语义**：方案评论 + 固定回复格式（"确认 X"/"驳回：原因"/"追问：…"）+ 深链 → 结束 run 存现场（运行 id↔阶段↔pi 会话 id 落盘）→ 成员评论触发新 run → 认领包带触发评论 → 恢复：确认→后续阶段；驳回→恢复方案 pi 会话带反馈重出；追问→同会话内回答再等。等决策期间不占进程；成员机离线时 run 排队等 3h 宽限。

**安装/升级**：绿色安装包 + 托盘常驻；pi 复用 `PiAgentInstaller` 自检自愈；启动时版本检查 + 提醒（自更新 v2）。

**抽取时顺带处理的已知问题（提到不删，repo 手术刀规则）**：`FixRunRunner.registerProcess` 无调用者（取消杀不死 mvn）；`PiEventSink` 无调用者；`java-fix-tdd` 技能声明了但未传给开发会话；`openspec-sdd` 技能未同步（13 个同步 vs 14 个资源）；`AgentRegistry` 工作流节点名与实际节点 bean 不一致；`rpm` 配置实际当每秒速率用；取消在 DevelopStage 里可能记 FAILED 而非 ABORTED（推断）；两个 JGit 坐标版本悬殊；Java Playwright 依赖未使用。

### 4.6 前端壳（a′）

HiSi 壳四块导航（首页 / 技术债看板 / 图谱诊断 / 平台管理）+ 内嵌 multica 区（runtime/agent/用量/issue/聊天，保留 multica 品牌与自带导航）。页面清单：技术债看板（证据视角 + "派发到 multica"按钮）；运行详情 `/workbench/run/{id}` 可深链（落地 V3 10 页签设计，只读）；账号/角色权限管理页（高保真：成员列表、角色、项目负责人任命、运行时登记状态、令牌吊销）；登录页（替换弹窗）+ 注册引导（跳 multica 域白名单注册）；窄屏 390 两页（技术债列表 + 运行详情/决策确认）。项目选择从 localStorage 改服务端会话（退出清缓存）。

### 4.7 内网适配（CodeHub/WeLink/SMTP）——抽象层政策（2026-12-07 拍板）

合入 `feat/workbench-intranet-adapter` 骨架（接口/基类/独立文件夹/注册表），并按下述政策实现：

- **抽象方法预留**：真实内网平台交互（CodeHub 的 GitLab-API 探测、仓库浏览、MR 状态回写；WeLink 消息推送通道；内网 SMTP 发送）一律作为**抽象类的抽象方法**预留，等待内网资源到位后由对应实现类补全。
- **确定性逻辑落在基类方法实现**：与具体内网平台无关、已经可确定的逻辑必须在抽象类的方法实现中完成——对账触发与事件映射、幂等键与防环、重试与超时、审计日志、失败兜底（如验证码落日志、推送失败降级为看板内提醒）、配置校验（`ALLOWED_EMAIL_DOMAINS`/SMTP 参数解析）。平台特有部分才交给子类。
- **验收口径**：本地以模拟件（fake SMTP 服务/假 CodeHub API）跑通全链；真实内网联调在资源到位后（不晚于终审）以同一套代码切换实现类完成，不改动基类契约。
- CodeHub 路径先探测 GitLab API 兼容性：兼容 → multica 内置 GitLab 集成（零代码）；不兼容 → 适配器实现类（仓库浏览、MR 状态回写对账）。WeLink：对账器事件 → 渠道抽象实现类推送（待决策/完成，带深链）。

### 4.8 部署拓扑与密钥

单机：docker compose（multica postgres/backend/collab/frontend，`-tags oss` 自构建镜像；**web 镜像构建期给 `registerEE()` 加 `NEXT_PUBLIC_EE_ENABLED` 门控，默认不注册 ee**）+ HiSi jar + Neo4j + 同站反代。**同站拓扑（2026-12-07 PoC 实证拍板）：必须同一源（同 scheme+host+port）按路径前缀区分**（如 `/mca/*` → multica 前端、`/api-mca/*` → multica API、其余 → HiSi）；登录也发生在同一源。"同主机不同端口"变体已证伪：跨端口 iframe 属第三方上下文，登录 Set-Cookie 不落盘（verify 200 后 /api/me 401）。CORS_ALLOWED_ORIGINS/FRONTEND_ORIGIN 按该拓扑配置。密钥：HiSi 全环境变量（`application-local.yml` 不再进 jar）；multica 侧 `JWT_SECRET`/SMTP/`ALLOWED_EMAIL_DOMAINS`/`ALLOW_SIGNUP=false` + 邀请；对账器服务账号 PAT 存 HiSi 密钥库。备份：Postgres + SQLite + Neo4j 三份；multica 升级前预发验证 + 契约重录。

## 5. 权限模型（拍板版全文）

**身份主体**：HiSi 账号（ADMIN/MEMBER，root=全局 ADMIN）；multica 账号（owner/admin/member/guest）；成员 = 两账号一次性绑定；运行时 = multica runtime（owner=成员）+ HiSi 运行时令牌。

**凭据绑定**：HiSi JWT↔登录账号；HiSi 运行时令牌↔成员×项目清单（签发时绑定、存哈希、30 天轮换、可吊销）；multica cookie/PAT（`mul_`，成员自管、无 scope、手动撤销）；`mat_` 任务令牌（24h，绑任务四元组）；对账器服务账号 PAT（最小权限，服务端密钥库）。

**角色矩阵**：全局超管 = HiSi ADMIN + multica owner（全部；唯一可选平台运行时）；项目负责人 = 本项目读/写/审批成员/任命（新角色，root 任命）；成员 = 读 + 只读 MCP + 自己的运行时；运行时 = 代成员执行（平台只读/取证/上报，无管理写）。

**门**：HiSi 写接口与带写副作用 GET = JWT + ADMIN 闸（无令牌 401、非 ADMIN 403，排除路径收闸）；HiSi 纯读类业务接口（纯读 GET + 13 个严格纯读 POST）= 匿名免登录可达；`/api/team/**` 与 `/api/settings/**` 读 = 登录可见；`/api/users/**` = ADMIN；对外 MCP = 网络面 + 只读白名单 + 审计（v1 无令牌）；运行时令牌 = 哈希 + 绑定校验；multica 面由 multica 角色系统全权；机器本地写 = OS 用户 + CodeHub 评审权限。

## 6. 同步模型（收窄版）

| 字段 | 权威方 | 方向 |
|---|---|---|
| 问题身份/证据/根因 | HiSi | HiSi → issue 描述与评论 |
| 负责人/状态/标签/排期 | multica | multica → HiSi 对账 |
| 讨论 | 各自产生 | 镜像（幂等键防重，来源标记防环） |
| 技术债清零 | 可验证事实（MR 状态+回归） | 双向确认 |
| 运行进度 | HiSi 运行时 | 单向上报 multica |

## 7. 实现决策清单（拍板 + 理由）

| 决策 | 理由 | 被否决项 |
|---|---|---|
| 虚拟 daemon（路线 A） | 自管 worktree/门禁；multica 只当队列/看板 | 路线 B 官方 daemon+自定义 profile（耦合 pi 协议族、简报/取消/失败分类不受控） |
| 浅层路径翻译 | 图谱路径键全量改造风险高、必要性强但可边界化 | 全量改造 projectId 键 |
| 对外 MCP 只读免令牌 | 用户拍板；写操作全部页面 ADMIN 触发 | 每成员动态令牌（v2 选项） |
| 每成员专属 agent 自动创建 | C8（只能调自己运行时）+ Q2（成员触发走本机） | 共享 agent + 运行时重绑 |
| 同步收窄 | Action API 改不了状态；轮询对账 + 幂等键最稳 | 双向全字段同步、插件事件推送 |
| E2E 为验收准绳 | 用户拍板；契约测试降为开发期快通道 | 仅契约测试 |
| 锁定 multica 0.14.1 + 升级比对 | 协议无版本承诺 | 跟随最新版 |
| 同站内嵌 a′（a″ 退路） | 用户拍板；cookie SameSite=Strict 决定必须同站；**PoC 进一步实证：跨端口 iframe 内登录 Set-Cookie 不落盘（第三方上下文），故拓扑限定为同源反代（同 scheme+host+port 按路径区分），端口变体证伪（2026-12-07）** | multica 为壳 |
| 内网交互抽象层先行 | 用户拍板（2026-12-07）：真实内网对接（CodeHub 探测/仓库/MR、WeLink 推送、SMTP 发送）为抽象方法预留；内网交互相关的确定性逻辑（对账触发/幂等/重试/审计/兜底/配置校验）在抽象类方法实现中本地完成并用模拟件 E2E；真实联调待资源后以实现类切换，基类契约不变 | 等待内网资源才动工 |

## 8. 风险与验证门（G1–G7）

G1 同站内嵌（登录态保持/操作可用/CSP）：**2026-12-07 PoC 通过**——嵌入渲染零 CSP/XFO 阻断、会话带入 iframe 正常；断点记录：跨端口 iframe 内登录 cookie 不落盘 → 拓扑必须同源反代（§4.8）。G2 `-tags oss` 构建跑通（**PoC 通过**：server ee 排除实证 + 前端 ee 门控补丁；镜像层待 Docker 环境）。G3 内网 SMTP + 域白名单 + 邀请审批、G4 CodeHub GitLab-API 兼容探测：**按抽象层政策先行（§4.7）——确定性逻辑在基类实现、真实对接为抽象方法预留，本地以模拟件验收；真实内网验证待资源（不晚于终审）**。G5 虚拟 daemon 最小实现跑通一个 issue（含取消/离线重连）（**PoC 通过**，9 调用 + prepare-lease 全实证）。G6 `mcp_config`（Authorization 头）下发 codex/claude agent 调 HiSi 只读 MCP（**PoC 通过**：配置原样送达、45 工具可见、无凭据泄漏；内网只读面属 Phase 2.2）。G7 插件面能力探明（可选，记录为 v1 不适用）。**任何一门验证失败 → 停止并回报，回制定会话调 spec。**

## 9. 测试决策

- **E2E（验收准绳）**：本地容器真实 multica + 夹具项目，走通"派发→认领→取证→修复→门→开发→测试→E2E→MR→合并→清零"全链；权限边界（MEMBER 不能写/不能查他人项目/不能调他人运行时）；翻译层边界用例全跑；故障恢复（断网 3h 宽限、崩溃重启 recover-orphans）。
- **契约测试（开发快通道）**：录制锁定版本 0.14.1 的 register/heartbeat/claim/start/complete/fail 响应为夹具，离线跑；升级前重录 diff。
- **阶段级测试**：沿用现有流水线阶段单测。
- 后端测试在临时副本跑；运行日志错误与"测试通过"分列报告。

## 10. 验收口径

验证在用户真实项目上执行并写明路径；所有 Scenario 逐一标注结果；"没做的"单独列出；多租户可见性按 F1 分级（v1=登录可见 + MCP 面按 projectId + 取证按成员×项目；UI 项目隔离 v2）。

## 11. 分支与数据迁移

v6.0 从开发分支族最新点切出（先 git 拓扑核对：feat/workbench-pi-agent-infra、feat/merge-analysis-in-fix-flow、feat/v3-visual-redesign 等已推送分支的合并关系），合入 workbench-intranet-adapter 骨架。数据：新增表见 4.1/4.4；图谱与工作台存量数据不动；`application-local.yml` 从 jar 移除、值迁移到部署环境变量；历史密钥已在外（repo 公开），不得再引入。
