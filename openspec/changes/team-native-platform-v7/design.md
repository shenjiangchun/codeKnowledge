# design.md — 团队原生平台 v7.0

> 自包含设计文档。证据引用 `路径:行号`（相对 multica 快照根 / 相对 `hisi-dev-tool`）；【推断】= 由代码推出未运行验证。

## 1. Context 与决策台账

### 1.1 定位

HiSi DevTool 的团队版控制面，**自研**（Java/Spring + Vue，沿用 V3 设计语言），设计蓝本 = multica（其源码快照在 `remote-repos/multica/`，只读）。不再接入 multica 服务；`feature-v6` 的 multica 接入线保持并行，M1/M2 里程碑各做一次 v6/v7 效果对比，由用户裁决最终走向。

### 1.2 决策台账（两轮 grilling，2026-12-10，全部拍板）

| 域 | 决策 |
|---|---|
| 范围 | 核心诉求 + 范围扩充清单（原预留，附成本/收益评估，已全量并入 v7.0），不追求 multica 对等 |
| 范围扩充 | **2026-12-10 追加拍板**：原预留清单（§8）11 项全部并入 v7.0——移动端响应式、SSO、邮件通知、插件系统、小队、协作文档、定时自动化、保存视图、计费席位、远程开发环境、多工作区；落点：保存视图→M1、邮件→M1 渠道、定时自动化→M2，其余 8 项→新增 M5 |
| 借鉴方式 | 架构级借鉴 + 护栏（不复制代码/注释/路由命名/CSS/提示词原文；自有领域模型；注明"设计参考 Multica"；衍生作品认定以法务为准） |
| 基线 | v5 最后一版 `d22c5a6`；`feature-v7`；版本 7.0.0；与 v6 并行不合并 |
| 合入 | 12 个 v6 加固提交精确合入（见 1.3）；e0dfb43/5174365 文件级挑选 |
| 账号 | 邀请制建号（无邮箱依赖）；三角色（全局管理员含 root / 项目负责人 / 成员），无访客 |
| 可见性 | 团队数据（issue/评论/转录/会话/用量）= 登录 + 项目可见；图谱/日志保持纯读匿名（MCP 通道）；团队按项目隔离，私有项目仅成员可见 |
| 关系库 | SQLite + WAL + busy_timeout=5000 + 单写者队列；预留 provider 抽象，100 人并发实测不达标再切 PostgreSQL |
| 实时 | 统一 WS 频道 + 主题订阅 + 一次性票据握手；模型流仍走 SSE |
| 技术债 | 技术债条目 = 一种 issue（证据字段：来源/位置/严重度/根因摘要）；看板 = KPI 头 + 预设筛选视图；旧五态映射进新状态集 |
| issue | 状态 backlog/todo/in_progress/in_review/done + 项目自定义列；子任务/依赖/自定义属性/标签/优先级/附件/评论/@提及 **全部进 v7.0**；视图=列表/看板/表格+筛选；无协同编辑（版本号防覆盖） |
| 运行时协议 | 自有、带版本；任务状态机照搬 multica 任务队列设计；常量照搬其调校值（心跳 15s / 判定离线 150s / 重连宽限 3h / 认领后 90s 内启动 / 任务令牌 24h） |
| CLI | v7.0 六种：pi、claude、codex、dsh、codearts、deveco；OpenCode 家族（codearts/deveco/opencode）共用事件协议适配器；dsh 对接上游 deepseek-ai/dsh stdio JSONL |
| 人工门 | 照搬 multica 多 run 模型（run 结束发方案评论，成员评论触发新 run 续接）；超时不自动放行/不自动取消，7 天再提醒；决策人默认=触发者 |
| agent 操作 | 本机 MCP 工具（读 issue/发评论/改状态/查运行），带本次运行身份 |
| 触发 | v7.0：唤醒规则（评论/状态变化/时间）+ CodeHub webhook（MR 创建/合并）+ 平台级定时自动化（一次性/周期，可暂停/删除） |
| 通知 | 站内收件箱 + WeLink + 邮件四类推送（待我决策/指派给我/运行失败/MR 待评审） |
| 移动端 | 响应式入 v7.0：查看/审批/用量/会话，配置页除外（沿用 v6 已定移动范围） |
| 会话 | 平台会话 + 运行时 CLI 会话统一"会话"页，仅本人可见 |
| 导航 | 五组：总览（首页+技术债看板）/ 协作（issue 列表、我的 issue、项目）/ 研发（图谱、诊断、合入分析、日志）/ 智能体（Agent、运行时、运行记录、会话、技能）/ 管理（成员角色、项目接入、平台设置、用量） |
| 权限细节 | @agent：成员→自己名下 agent，负责人→项目内任何 agent，root→全部（含平台内置运行时）；状态流转：成员可流转自己负责 issue 的常规状态，跨列/指派/标签=负责人/超管；取消运行=触发者/负责人/超管 |
| 交付 | M1–M5 里程碑；M1/M2 末各做 v6/v7 快照对比（功能覆盖/操作步骤/加载性能）；拿本地 multica 做行为对照；实现前先出 V4 原型与文字旅程；E2E 为验收准绳；现有 devtool.db 全量导入可用 |

### 1.3 Phase 0 合入清单（已试合验证）

在 `d22c5a6` 上按序 cherry-pick（试合结果：代码零冲突，唯一冲突 = openspec 文档文件，取新即可；合入后 multica/账号绑定痕迹为 0）：

```
19111de 内网适配骨架        1c947d6 项目注册表      8960064 权限闸/WS/SSE票据
16f5871 建图/合入排队        e143f45 密钥出 jar     584c1ba 路径翻译层
da4892e MCP 双面            59dc2e1 OTLP 口径加固   56ccb7e 拦截器口径加固
5d5a414 四缺陷修复          83473f3 线程池收口      500857c 死代码清理
+ e0dfb43 / 5174365 文件级挑选（取 act_* 页面化与整改批次，剔除 v6 语境 E2E 用例与基线对照）
```

排除：`f74bf88`（multica 账号绑定）、`7a186aa`（与 19111de 重复的 merge）、`c6ece29/5b639a6/4729a7c/c72d3bd`（文档）。

## 2. 外部事实包（设计蓝本，全部源码实证）

### 2.1 multica 任务队列状态机（照搬其设计）

- 状态与触发：`queued → dispatched → running → succeeded | failed | cancelled`；claim 是取任务唯一途径；claim 后 90s 内 start（否则重投）；`dispatched_at` 逐字回传校验（409 则放弃）；`waiting_local_directory` 可选态；取消靠状态轮询（≤5s）+ cancel-ack。证据：daemon-protocol-notes §2、§7。
- sweeper 常量：心跳 >150s 判离线（`runtime_sweeper.go:34-37`）；运行中任务在重连宽限（默认 3h）内不失败（`:38-43`）；dispatched 超 5 分钟判失败（`:71-74`）；持续心跳的 running 任务不被墙钟杀死（`:75-89`）。
- 失败可重试原因名单与幂等规则（`complete` 仅 running 有效、5xx 重试、messages seq 递增不重）同 daemon-protocol-notes §7.4。

### 2.2 唤醒（照搬其语义）

issue 上的唤醒规则：条件 ∈ 时间（一次性/周期）、评论（限某人）、字段变化（状态/负责人/标签/属性）、运行结束、子任务收齐、关联 MR 的 CI/合并、其它 issue 状态、原始事件；成员评论触发新 run 时**不与既有唤醒叠加**（issue-wakeups.mdx:71）；agent 自己的评论不唤醒自己（`:77`）；issue 完成/取消后规则全部关闭（`:114`）；每 issue 最多 32 条规则（`:117`）。

### 2.3 agent 操作 issue 的工具面（蓝本）

multica 的 agent 用 CLI 命令操作 issue（agent/issue/comment/status/wakeup 等 138 个命令文件）。v7 用**本地 MCP 工具**替代 CLI：读 issue 与评论、发评论、改状态、创建唤醒、读运行转录——工具经运行时本机代理转发到平台，带本次运行身份（平台侧校验该运行是否有权操作该 issue）。

### 2.4 OpenCode 家族事件协议（codearts/deveco/opencode 共用）

三者都讲 `run --format json` 的 NDJSON 事件流；deveco 无 `--prompt`（系统上下文走 AGENTS.md 文件）、暂无 MCP 注入（multica 自己 deferred）；codearts 无 `--dir`、无 thinking-level 覆盖（`pkg/agent/{deveco,codearts}.go` 头注释）。v7 适配器：一个 OpenCode 家族后端 + 三个参数差异表 + 各自的进程组取消处理。

### 2.5 SQLite 现状（改造依据）

`sqlite-jdbc 3.45.1.0`；访问风格 JdbcTemplate（33 文件）+ 1 DriverManager + JPA 6 + SDN 40；无 flyway/liquibase（4 个启动初始化器）；真库 `devtool.db` 39MB / 38 表 / **journal_mode=delete（无 WAL）** / 无 busy_timeout；存量：243 技术债（228 未清零）、69 修复运行、656 会话、37,467 事件、2,000 LLM 调用日志、25 日志报告。

### 2.6 现有代码事实（复用与改造点）

v6 已合入的团队底座（1.3 清单）提供：`sys_project`/`sys_project_member`（稳定 projectId、LEAD 角色）、`AdminOnlyInterceptor` 登录可见 + 收闸、SSE 一次性票据 + `JwtHandshakeInterceptor`、单飞队列、`RepoPathNormalizer`/`PathTranslationService`/`ProjectAccessService`、`/mcp` 双面与 `McpSourceClassifier`、act_* 页面化。v7 在其上：新增协作域与运行时域（新表新包），并把 `sys_user` 的注册入口改为邀请制。

## 3. 组件设计

### 3.1 team-core

- **邀请制账号**：管理员/负责人创建用户或生成一次性邀请链接（含项目绑定）；被邀者设密码激活；禁用/重置密码/改角色走管理页。
- **项目**：`sys_project`（projectId/name/codehub_url/canonical_root/默认分支/可见性 private）；成员表含 LEAD；负责人审批入项目（邀请链接直接绑定项目时即审批通过）。
- **issue**：状态五态 + 项目自定义列（列定义表：名称/类型/可选值/顺序）；子任务（parent_id）与依赖（阻塞关系，收齐后按唤醒规则自动解阻）；自定义属性（项目级 schema）；标签/优先级/附件/评论（Markdown + @提及成员与 agent）。
- **技术债映射**：现有 `workbench_item` 每行 → 一条 issue，`source` → 证据来源字段，`status` 五态映射（待处理→todo、处理中→in_progress、待决策→自定义列「待决策」（状态 in_review）、待评审→in_review、已清零→done）；看板页 = 筛选 `source ∈ {log, arch_rule, arch_ai}` 的 issue 列表 + KPI 头（沿用现有概览口径）。
- **视图**：列表/看板/表格 + 筛选（状态/负责人/标签/来源/项目/优先级）；保存视图（v7.0：命名/恢复/重命名/删除，本人可见）。
- **收件箱**：通知表（类型/issue/运行/已读）；"待确认中心"抽屉并入；四类事件同时推 WeLink（经 integrations）。

### 3.2 agent-runtime

- **agent**：指令、模型、技能绑定、Access（仅本人/项目/全团队）、并发上限、运行时绑定。
- **运行时**：注册（成员 PAT 等价物 = 登录凭据）、机器名、版本、心跳；长期运行时令牌（哈希落库、30 天轮换、可吊销）+ 每任务令牌（24h）。
- **任务协议 v1**（自有、带版本号 `/api/v1/runtime/*`）：register/heartbeat/claim/start/progress/messages/complete/fail/cancel-ack/status；请求与响应带 `protocol-version`；状态机与常量照搬 2.1。
- **转录**：`task_message`（seq 递增不重、tool_result 截断 8k 预览 + 全量可选）。
- **用量**：`task_usage`（模型/输入输出 token/时长/成本系数）；看板按人/项目/模型聚合。
- **唤醒**：issue 唤醒规则表 + 评估器（事件驱动 + 周期扫描）；规则上限 32/issue。
- **webhook**：CodeHub MR 创建/合并 → 创建 issue 或推进状态；签名校验。
- **agent 的 issue MCP 工具**：运行时本机代理暴露 `issue_get/issue_comment/issue_set_status/issue_wakeup/run_log`，请求头带任务令牌，平台校验运行-issue 绑定。

### 3.3 runtime-sdd（沿用 v6 规格并适配本协议）

- 成员本机厚运行时：认领→取证（运行时令牌调平台取证包）→方案→**人工门（多 run）**→Spec→任务→开发（≤3 轮）→测试/E2E→交付（分支名带 issue 标识、推送按设置）。
- 人工门：方案评论（固定回复格式"确认 X/驳回：原因/追问：…"+深链）→ 结束 run 存现场 → 成员评论触发新 run（协议级"same issue 新 run 携 prior 运行引用"）→ 恢复现场按语义执行；超时 7 天再提醒。
- 安装：绿色包 + 托盘 + pi 自检自愈（复用 PiAgentInstaller）+ 版本提醒；平台内置运行时 = 同代码部署平台，root 可选。

### 3.4 integrations

- **CodeHub**：`workbench.intranet` 骨架内实现 GitLab 兼容客户端（仓库/分支/MR/webhook 四组接口）；本地模拟件 E2E，真机待内网资源；不兼容面记录并抽象。
- **WeLink**：收件箱事件 → 群机器人推送（深链）；渠道接口抽象预留。
- **MR 联动**：webhook 创建→issue 状态 in_review；合并→done（技术债清零可验证事实）。

## 4. 数据模型（新增表，全部在 SQLite，随 4 个启动初始化器风格管理）

| 表 | 关键字段 |
|---|---|
| `team_user` | 复用 `sys_user`（增 invite_token/状态） |
| `team_project` | 复用 `sys_project`（增 visibility、自定义列 schema） |
| `team_project_member` | 复用 `sys_project_member` |
| `team_issue` | id/identifier(项目内序号)/project_id/type(source)/title/description/status/priority/assignee_type/assignee_id/reporter/evidence_source/evidence_location/evidence_severity/evidence_root_cause/parent_id/revision/created/updated |
| `team_issue_comment` | issue_id/author/body/revision/edited_at |
| `team_issue_attachment` | issue_id 或 comment_id/name/size/path(文件系统)/mime/uploader |
| `team_issue_label` | name/color |
| `team_issue_relation` | from_id/to_id/kind(blocked_by|duplicates|related) |
| `team_issue_property` | issue_id/def_id/value |
| `team_column_def` | project_id/name/type(select|text|number)/options/order |
| `team_agent` | owner/name/instructions/model/skills(JSON)/access/runtime_id/max_concurrent |
| `team_skill` | name/description/content/created_by |
| `team_runtime` | owner/name/version/last_seen/runtime_token_hash |
| `team_task` | agent_id/runtime_id/issue_id/status/dispatched_at/lease_expires/prior_task_id |
| `team_task_message` | task_id/seq/type(tool_use|tool_result|text|thinking)/content/output_truncated |
| `team_task_usage` | task_id/model/in_tokens/out_tokens/duration_ms |
| `team_wakeup` | issue_id/kind/condition(JSON)/instruction/agent_id/active |
| `team_notification` | user_id/type/issue_id/task_id/read_at |
| `team_webhook` | project_id/secret/events |
| `team_debt_issue_map` | debt_id/issue_id/issue_identifier |

迁移：`workbench_item`→`team_issue`（含 source/severity/根因摘要），`workbench_fix_run`→`team_task`（历史只读展示）；不删旧表。

## 5. 权限矩阵

| 能力 | root | 项目负责人 | 成员 |
|---|---|---|---|
| 用户/项目/角色管理 | ✓ | 本项目成员审批、列定义 | — |
| issue 读 | ✓ | 本项目 | 本项目（可见项目） |
| issue 写（建/编辑/评论/附件/状态常规流转） | ✓ | 本项目 | 自己负责的 issue |
| 跨列流转/指派/标签/优先级 | ✓ | 本项目 | — |
| @agent 触发运行 | 全部 | 项目内任何 agent | 自己名下 agent |
| 取消运行 | ✓ | ✓ | 自己触发的 |
| 运行时管理 | ✓ | 项目内 | 自己的 |
| 用量看板 | ✓ 全部 | 本项目 | 仅自己 |
| 收件箱/通知 | ✓ | ✓ | ✓ |

平台内置运行时归属 root；任何人不得调起他人运行时（v6 已定）。

## 6. 里程碑与任务顺序

- **M1 team-core**：Phase 0 合入 → 邀请制账号/角色 → 项目成员 → issue 全功能 + 视图（含保存视图）+ 技术债看板 → 评论附件 → 收件箱 + WeLink/邮件 桩 → WAL + 旧库导入。完成 = 团队可用。
- **M2 agent-runtime + runtime-sdd**：协议 v1 → agent/运行时/任务队列 → 六 CLI 适配（逐个真机验证，缺 CLI 的挂起）→ 转录/用量 → 唤醒/定时自动化/webhook → HiSi 运行时 + 人工门 + MCP issue 工具。
- **M3 integrations**：CodeHub 模拟件 E2E → 真机联调（等内网）→ WeLink 真实推送。
- **M4**：技能库、会话页、统计完善（趋势图）。（保存视图已并入 M1。）
- **M5 范围扩充（原预留 11 项，2026-12-10 全量并入）**：移动端响应式、SSO、小队、协作文档、插件系统、席位与配额、远程开发环境、多工作区（8 项；另 3 项已落 M1/M2）。
- M1/M2 末各出 v6/v7 快照对比报告。

## 7. 测试与验收

- E2E 为准绳：容器/本机全链（邀请→项目→建 issue→指派 agent→运行→门→MR→合并→清零）；权限边界；协议状态机（含离线/取消/重投）；旧库导入 243 条全可用；WeLink/CodeHub 用模拟件。
- 行为对照：本地 multica 环境跑同一场景（建 issue→运行→门→完成；取消；离线；权限抽查；用量口径），两边比对记录差异与取舍。
- 报告口径：日志错误与测试通过分开；"没做的"单独列出；验证目标写真实路径。

## 8. 范围扩充清单（原预留；2026-12-10 全量并入 v7.0）

| 功能 | 成本/收益 | 落点 |
|---|---|---|
| 移动端响应式 | 中/高 | M5（查看/审批/用量/会话，配置页除外） |
| SSO | 中/中 | M5（绑定邀请制账号，未配置回退邀请登录） |
| 邮件通知 | 低/低 | M1 通知渠道 |
| 插件系统 | 高/低 | M5 |
| 小队 | 中/中 | M5 |
| 协作文档 | 高/低 | M5 |
| 定时自动化 | 低/中 | M2（平台级；issue 级时间条件已在唤醒规则内） |
| 保存视图 | 低/中 | M1 |
| 计费席位 | 高/低 | M5（席位与配额） |
| 远程开发环境 | 高/低 | M5 |
| 多工作区 | 高/低 | M5 |

## 9. 明确不做（v7.0）

multica 组件与依赖；两套账号体系。
