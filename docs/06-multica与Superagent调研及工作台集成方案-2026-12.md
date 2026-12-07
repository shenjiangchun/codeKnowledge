# multica 与 Superagent 调研及工作台集成方案（2026-12）

> **用途**：决定工作台如何引入 multica / DeepSeek Superagent 的能力——优先"直接引入、对接"，不照源码仿写
> **调研截止**：2026-12-07（源码快照与官方文档均为当日取得）
> **调研对象**：`multica-ai/multica`（main）、`deepseek-ai/dsh-superagent-prototype`（main）、`deepseek-ai/deepseek-harness`（master）
> **面向读者**：HiSi DevTool 工作台的技术负责人

---

## 0. 阅读说明

**核实级别图例。**

| 标记 | 含义 |
|---|---|
| ✅ 一手已核实 | 本次直接读了源码或官方原文。源码类给 `文件:行号`（相对本地快照根目录，见附录 B），网页与仓库元数据类给 `[Sxx]`（见附录 A） |
| 🟡 二手 | 来自搜索摘要、翻译稿或第三方整理页，没有打开原始出处 |
| ⚪ 判断 | 基于事实做的推断或建议，不是来源事实 |

**三个限定。**

1. **只读分析，没有运行。** 三份源码都是 tarball 快照（没有 git 历史），下载到项目内 `remote-repos/`（该目录已被 gitignore）。没有安装、构建或运行其中任何一个项目；所有"能做什么"的结论来自读代码与读官方文档，不是实测。
2. **行号对应 2026-12-07 的快照。** multica 迭代很快（最新 release v0.14.1 发布于 2026-12-04，最近一次推送是 2026-12-07）[S1]，升级后行号会漂移。
3. **"superagent"是按默认判断选定的对象。** 同名项目很多，见 §2.2；如果你指的是另一个，补查成本很低。

---

## 1. 结论速览

**一句话结论**：HiSi DevTool 下一版（建议 v6.0）= 团队级 AI-native 研发&运维平台。以自托管的 multica 为**控制面**（issue / 任务 / 会话 / 运行时 / 用量 / 通知），HiSi 保留公共图谱、日志分析、技术债看板与平台侧分析流，并新增一个**HiSi 运行时**（成员本机的"虚拟 daemon"，以 multica 任务协议接入，跑现有 SDD 修复流水线）；界面按用户拍板采用 **(a′) HiSi 大前端为壳、multica 管理页同站内嵌**，不好再退到 (a″) 混合。

**关键数字（源码实证）**：multica 已内置 31 种 CLI 适配（`server/pkg/agent/` ≈128k 行 Go）；虚拟 daemon 的最小实现面 = 9 个 HTTP 调用，纯轮询可用；HiSi 侧可复用的执行面 ≈8,400 行（另 ≈2,900 行小改，证据/回归/交付三阶段重设计）；multica 协议无版本承诺但核心生命周期端点稳定，唯一带版本承诺的契约是 Public Plugin Action API v1（但改不了 issue 状态）。

**三个必须先验证的门槛**（PoC）：① 同站内嵌（cookie SameSite=Strict，前端无禁嵌头，但官方不承诺）；② CodeHub 与 GitLab API 的兼容性（兼容则版本库对接零代码）；③ 官方镜像不能直接用（`ee/` 无许可），需 `-tags oss` 自构建。

**许可结论**：内部使用免费（保留品牌、不对外托管、声明"基于 Multica"）；对外开源必须守住"只发我方集成代码、不捆绑 multica"的边界，商业分发需另行取得许可。细节见交付物《multica 许可风险清单》。

**决策状态**：四轮 grilling 全部拍板（见 §7），对账台账（决策 × 调研证据全量核对）无遗留冲突；唯一遗留是 §8 的 PoC 验证项。

---

## 2. 调研对象与辨析

### 2.1 三个仓库的基本面

| 维度 | multica | dsh-superagent-prototype | DeepSeek Harness（DSH） |
|---|---|---|---|
| 定位（官方原话） | "Shared task board where people and AI coding agents work as teammates. Source-available, self-hostable." [S1] | "dsh-superagent is a proactive coding agent for one GitHub repository, packaged as a bundle for DeepSeek Harness" [S9] | "DeepSeek Harness: Everything is a Plugin." [S2] |
| 仓库 | `multica-ai/multica` | `deepseek-ai/dsh-superagent-prototype` | `deepseek-ai/deepseek-harness` |
| Star / Fork | 59,326 / 7,812 [S1] | 25,235 [S3] | 291,618 / 36,611 [S2] |
| 创建时间 | 2026-01-13 [S1] | 2026-10-31（最近推送 2026-11-03，此后无更新）[S3] | 2026-08-13 [S2] |
| 主语言 | Go（后端）+ TypeScript（前端） | TypeScript | TypeScript |
| 许可证 | Apache-2.0 附加条件（"source-available"）[S4] | MIT [S3] | MIT [S2] |
| 最新发布 | v0.14.1（2026-12-04）[S1] | 无 release，0.1.0，`private: true` | 预览版 [S10] |
| 依赖的运行时 | 无（自己是运行时调度方） | DSH `^0.2.1-alpha.2`；23 个对等依赖，其中 21 个是 `@deepseek-ai/dsh-*`（`package.json:55-86`） | Node.js |
| 与我方的关系 | 外层编排平台，可调度 pi | DSH 的插件包（Router–Worker 层） | 编码 agent 运行时（与 pi 同类） |

### 2.2 "superagent"同名项目辨析

GitHub 上名字含 superagent、按 star 排序的结果（2026-12-07）[S3]：

| 仓库 | Star | 是什么 | 与本调研的相关性 |
|---|---|---|---|
| `deepseek-ai/dsh-superagent-prototype` | 25,235 | DeepSeek Harness 团队的"Super-agent"研究原型：Router–Worker、事件驱动 | **本次调研对象**（star 最高、与 multica 同属"多 agent 编排"话题） |
| `forwardemail/superagent` | 16,643 | Node.js 的 HTTP 客户端库 | 无关 |
| `superagent-ai/superagent` | 6,900 | 提示注入防护、数据泄漏防护 | 无关（已从 agent 基建转型为安全产品） |
| `sisyphuslabs/dori-superagent` | 284 | 基于 DSH 的多会话编码 agent harness（一个 lead + 多条 lane + 门禁合并） | 同类衍生品，未深入 |
| `HiSeax/dsh-windows-superagent` | 142 | DSH 的 Windows 多 agent 编排（微信渠道、工单板） | 同类衍生品，未深入 |
| `pungme/superagent-desktop`（网页搜索结果） | 未知 | "Claude Code for the rest of us"：本地桌面应用 + iOS 伴侣，v1.6.0 起每个会话独立 git worktree [S11] | 个人效率工具，与服务端工作台不是一类 |

### 2.3 三者的关系

**multica 与 DSH 是已经互通的。** multica 把 DeepSeek Harness 列为 31 个内置受支持工具之一（命令 `dsh`，skills 目录 `.dsh/skills/`，用 `dsh --profile multica --list-models` 取模型目录）[S16]；multica 官方还维护了一个树外桥 `multica-ai/dsh-multica-runtime`，自述为 "Private, out-of-tree runtime bridge between Multica and the public DeepSeek Harness. It exposes a versioned JSONL protocol over stdio… It does not require changes to DeepSeek Harness."，daemon 在 `dsh --profile multica --probe` 返回协议版本 1 之后才认这个 profile [S24]。这个桥的形态（不改被调度方、不改调度方、协议版本探测）正是"把 HiSi 接进 multica"可以照做的先例。

**superagent 离不开 DSH。** 它是 DSH 的一个 bundle：`package.json:30-46` 声明了 `dsh.bundle.patch`（`cordis.patch.yml`）与 `dsh.client`（前端注入的 7 个 `@deepseek-ai/dsh-client-*` 包），运行时依赖 DSH `^0.2.1-alpha.2`（`package.json:53-56`）。

**superagent 与 multica 没有直接关系。** 两者解决同一类问题的不同层：multica 是"人与 agent 团队的项目管理"（看板、队列、runtime 监控）[S5]；superagent 是"一个常驻的主动性 agent"（事件源 → 策略鉴权 → Ticket → Worker 执行）。multica 的 Squad（一个 leader agent 读上下文后决定谁接下一步）在角色上与 Router–Worker 相近 [S23]。

**与我方运行时的关系。** multica 内置支持 Pi（我们现在的 agent 运行时），也支持华为的 CodeArts CLI 与 DevEco Code [S16][S5]。

---

## 3. multica 剖析

### 3.1 定位与概念模型

multica 自述是 "Project Management for Human + Agent Teams"，"Multica adds the management layer: task queues, team coordination, skill reuse, runtime monitoring"，"Think of it as the project manager for your agents." [S5]。它的分工是："Multica records and coordinates the work; connected computers execute it." [S7]

| 概念 | 官方定义要点 [S6] | 与我工作台的对应 |
|---|---|---|
| Workspace | "The self-contained scope where a team works together" | 无（我方按"项目"组织，单租户） |
| Project | "Organizes related issues under one goal… can bind resources such as repositories and directories" | 被分析的项目 |
| Issue | "A piece of work to be done, plus the description, discussion, status, and history"；assignee 可以是成员、agent 或 squad | `WorkbenchItem`（待办） |
| Agent | "a reusable configuration: name, instructions, model, skills, Access, and runtime"；"An agent is not a long-running process; it executes only when triggered" | `AgentRegistry` 里的 ReAct agent 声明 |
| Skill | "A reusable capability package… can be attached to multiple agents" | `resources/pi-skills/*`（14 个） |
| Runtime | "Where execution actually happens: a computer connected to Multica and the AI coding tools on it"；"The agent is the identity; the runtime is the computer that executes it" | 运行 HiSi 后端的那台机器（上面装着 pi） |
| Run | "One concrete execution record for an agent"；"Every trigger produces a run"；"One issue can produce multiple runs over time; a finished run does not mean the issue is done" | `WorkbenchFixRun` |
| Squad | "A group of agents and members led by an agent leader" | 无 |
| Autopilot | "Triggers agent runs automatically on a schedule or from external events" | `DebtItemSyncService` 的定时聚合（方向相反：我方是拉，它是推） |
| Inbox | 成员的通知中心 | 工作台待办列表 |
| Wakeup | "when this happens, wake this agent and have it do that"；"Nothing runs while it waits" [S22] | 方案确认等待（我方是落库后释放线程，语义相近） |

触发方式共七种：指派 issue、评论里 @agent、Quick actions、Workflow 步骤交接、Chat、Autopilot、Wakeup [S13]。两条约束对我方很重要："Agents never start work on their own" [S7]；"An issue in `backlog` waits until you are ready to start it" [S13]。

### 3.2 架构与运行形态

> 本节的源码引用由精读摘录（完整笔记在 `%TEMP%\hisi_kb\research\multica-notes.md`，884 行）。标 ✔ 的 13 处是我回原文抽查过的，全部与摘录一致。下文路径省略前缀 `remote-repos/multica/`。

| 组件 | 实现 | 说明 |
|---|---|---|
| backend | Go 单二进制（`server/cmd/server`），Chi + sqlc + pgx | REST `/api/*`、浏览器 WebSocket `/ws`、daemon 接口 `/api/daemon/*` |
| frontend | Next.js 16 + React 19 + Tailwind 4 | 容器内 3000 端口，经 `REMOTE_API_URL` 访问 backend |
| postgres | PostgreSQL 17 | 硬依赖扩展 `pgcrypto`、`pg_trgm` |
| collab（可选） | Node，Hocuspocus + Yjs | 文档实时协同 |
| daemon 与 CLI | 同一个 `multica` 二进制 | 装在执行机上：探测 CLI、注册 runtime、认领任务、拉起 agent 子进程 |

**技术栈与部署形态。**

- Go 1.26.9；前端 React 19.2、Next 16、TanStack Query、Zustand；Node 22、pnpm 10。
- 最低部署是 backend 加 PostgreSQL 两个容器。Redis 可选，多副本部署时必须配，否则 WebSocket 事件只在本副本内；对象存储可选。自托管 compose 起四个服务：postgres、backend、frontend、collab（最后一个仅在启用 profile 时）。
- server 只以 Linux 容器镜像、Helm chart 和 Linux 二进制发布，没有 Windows CI。daemon 与 CLI 有 Windows 官方二进制，并对 pi 做了专门适配。Windows 上不支持 Environments。
- 规模：Go 非测试代码约 49.2 万行，测试约 61 万行；数据库迁移编号到 780；TS/TSX 3757 个文件。
- 发布节奏：README 自述 "We release most weekdays"。最新 release 是 v0.14.1（2026-12-04）[S1]。

**自托管的出网依赖要逐项关。** 匿名遥测默认开启，发往 `telemetry.multica.ai`，用 `DO_NOT_TRACK=1` 关闭（`SELF_HOSTING.md:18-22` ✔）；主题商店默认指向 GitHub 上的注册表；CLI 会自更新。

### 3.3 Run 的生命周期

状态：`deferred`（定时触发前）→ `queued`（等 runtime 认领）→ `dispatched`（已认领，正在起工具）→ `waiting_local_directory`（等本地目录或 daemon 执行槽位）→ `running` → `completed` / `failed` / `cancelled` [S21]。

| 方面 | 行为 [S21][S15] |
|---|---|
| 认领 | 排队的 run "do not move to another computer"；只有 runtime 静默超过重连宽限期且 run 本身也排队了同样久才失败 |
| 超时 | 派发 10 分钟后停止重投；5 分钟以上没启动则失败；`running` 状态 "No fixed duration cap" |
| 心跳 | daemon 每 15 秒心跳，约 3 分钟判离线；重连宽限期默认 3 小时（`MULTICA_RUNTIME_RECONNECT_GRACE`）；daemon 重启会收回没正常结束的 run |
| 自动重试 | 只针对瞬时故障（runtime 离线、daemon 重启回收、平台判定的超时、Codex 卡死、skill 包下载失败）：默认最多 2 次尝试；工具网络中断最多 3 次。鉴权、配额、配置、模型错误、内容过滤一律不重试 |
| 手动重试 | 每次执行是一条新的 run 记录，旧记录不覆盖；`multica issue rerun-task <run-id>`，`--fresh` 开新会话与新目录 |
| 用量 | Runs 面板按 run / 累计统计 "Spent"、"Tokens"、"Agent time"，可按 agent、模型拆分（成本是估算） |

### 3.4 Agent 适配层与 runtime

**抽象接口。** 是一个单方法的进程内 Go 接口（`server/pkg/agent/agent.go:18-24`）：

```go
type Backend interface {
    Execute(ctx context.Context, prompt string, opts ExecOptions) (*Session, error)
}
```

31 个内置 CLI 按协议形态分族，每族一个手写 adapter：

| 协议形态 | 代表 |
|---|---|
| stream-json（stdout 上的 NDJSON） | Claude Code、CodeBuddy、Cursor、Qwen、Droid、Amp |
| JSON 事件流 | **pi**、OpenCode、Copilot、CodeArts、DevEco、OpenClaw |
| 长连接 JSON-RPC app-server | Codex、ZCode、DSH（`dsh --profile multica`） |
| ACP | Hermes、Kimi、Kiro、Qoder、Trae、Grok、Devin 等 13 个 |

**adapter 的共性工作。**

1. 拼命令行，协议关键参数硬编码。agent 以绕过权限确认的方式运行，例如 Claude `--permission-mode bypassPermissions`（`server/pkg/agent/claude.go:1538-1545`）。
2. prompt 走 stdin 或 RPC，不放在 argv。
3. 把各家事件流解析成统一的 `Message`，结束时给出唯一的 `Result`，并以协议事件为准覆盖裸退出码。
4. 会话续跑：把上次的会话标识传回。
5. 运行中追加指令（steer），只有 8 个工具支持。
6. 下发 MCP 配置与 skills，清理进程树。

**pi 适配**（`server/pkg/agent/pi.go`）。

- 命令行是 `pi -p --mode json --session <path> [--model] [--thinking] [--skill]… [--extension <mcp-extension.mjs>]`，开启 steer 时改为 `--mode rpc`（`pi.go:1248-1300` ✔）。
- 它故意不传 `--tools`，让 pi 使用完整工具注册表（`pi.go:1280-1284` ✔）。这与我们"按流下发工具白名单"的做法相反。
- MCP 靠写一个临时扩展调用 `pi.registerMcpServer`，要求 Pi ≥ 0.99.0。我方的 Spring AI MCP server 能否作为 HTTP 型条目挂进去，需要实测。
- skills 只显式加载本次下发的 `--skill`，不扫描项目目录。

**新增 agent 的两条路。**

- 不改代码：自定义 Runtime Profile。`protocol_family` 只能取数据库约束里的 30 个值（`server/migrations/656_runtime_profile_add_amp.up.sql:5-37` ✔，含 `pi`、`claude`、`codex`、`dsh`、`codearts`、`deveco`）。一个自研 CLI 只要讲其中一族协议就能接入。
- 改代码：新增协议家族要跨 adapter、注册表、daemon 探测、数据库迁移、前端枚举、测试锁步。

**没有通用的"任意 HTTP agent"接口。** 唯一的非 CLI 通道是 `museapp`：daemon 把任务 POST 给同机的一个 HTTP 服务（`MULTICA_MUSEAPP_ENDPOINT`，`server/internal/daemon/agents_probe.go:359` ✔）。它是私有协议 v1，只支持 text、thinking、tool 三种粗事件，不支持 steer，不上报用量，并要求与 daemon 同机共享文件系统。插件系统不能注册 agent 或 runtime。

**runtime 与隔离。**

- 每个 run 一个工作目录，同一 issue 的后续 run 复用。
- 仓库走"裸仓缓存 + git worktree"。
- 对用户自己的仓库目录有专门的 worktree 模式：在用户仓库上另开 worktree，把未提交改动快照重放进去，从不写用户目录，交付物是用户仓库里的一个分支（`server/internal/daemon/execenv/local_worktree.go:19-38`）。
- 并发：一个 daemon 默认 20 个 run，每个 agent 默认 6 个。

**凭据与安全边界。**

- agent 级环境变量和 MCP 配置存在 PostgreSQL，执行时下发。静态加密依赖 AWS KMS；没有 KMS 的内网环境下大概率是明文入库。
- run 继承 daemon 用户的真实 `HOME` 与凭据。官方自述 "a run executes with the full permissions of the operating-system user running the daemon"、"Multica makes no filesystem-sandbox guarantee"，审批提示会被自动应答（`apps/docs/content/docs/security-model.mdx:12,14,42` ✔）。安全边界要靠容器、虚拟机或专用账号兜底。

### 3.5 协作与自动化

**Workflows**（项目级看板流程）[S19]。每个步骤 = 一个状态列 + 一个处理者 + 给处理者的说明；处理者可以是"不交接"、"交给 agent"（指派并启动）或"交给成员"（只指派不启动）。每个 agent 步骤配两条路由："When done, move to" 与 "If rejected, send back to"，另有 Blocked。两条语义与我方的修复回路不同："A run finishing does not move the issue by itself"——run 结束不自动推进 issue，要由该步骤的处理者改状态。

**Squads**（多 agent 协作）[S23]。一个 squad = "one leader agent and any number of members"。指派 issue 后 "Multica wakes the leader first"，leader 读上下文、发一条带 @提及的委派评论后停下；"The leader does not do the implementation itself."。两种模式："Leader assigns"（成员回复回到 leader，由 leader 定下一步）与 "Members hand off directly"（成员 @ 下一个成员，不唤醒 leader）。硬上限：同两个成员之间 3 轮、24 小时内 20 次交接。Squad "don't raise concurrency"。

**Autopilots**（自动触发）[S20]。= Runbook + 被指派者 + 若干触发器。触发器两类：定时（cron + IANA 时区）与 **Webhook**（每个触发器一个独立 URL，收 JSON 对象或数组，上限 256 KiB）。事件类型推断支持 GitHub（`X-GitHub-Event`）、GitLab（`X-Gitlab-Event`）与通用 `X-Event-Type`；每条规则最多 20 个载荷条件；用 `Idempotency-Key` / `X-GitHub-Delivery` 去重。执行模式："Create issue"（每次触发建一个 issue）或 "Run only"。7 天内 ≥50 次运行且失败率 90% 会自动暂停。

**Wakeups**（唤醒）[S22]。两类：定时（"At a time" 一次、"Check regularly" 周期）与事件（有人回复、字段变成某值、某 agent 的 run 结束、子 issue 全部完成、关联 PR 的 CI/合并/冲突（仅 GitHub）、25 种自定义事件）。agent 可以在一次 run 内用 CLI（`multica issue wakeup create`）给自己登记下一次检查；被唤醒的 agent 正常跑一次，可以只留一条时间线备注而不发评论（silent check）。同一 agent 已有排队中的 run 时，唤醒会并入那个 run。上限：每个 issue 32 条、每个 workspace 1,000 条。

### 3.6 对外接口

**鉴权。** 浏览器登录后是 HttpOnly cookie 里的 JWT，`SameSite=Strict`（`server/internal/auth/cookie.go:266,279,321` ✔）。PAT 前缀 `mul_`，没有 scope。run 内用任务令牌 `mat_`，daemon 用 `mdt_`，插件用 `mpi_` 与 `mpc_`。

**REST `/api/*`。** 是 web 和 CLI 自己用的 App API，无版本号，没有 OpenAPI，未承诺稳定。对接会用到的端点（`server/cmd/server/router.go`）：issues 增删改查与批量、comments、wakeups、`/task-runs`、`/rerun`、取消、supplements、`/pull-requests` 关联、agents、runtimes、runtime-profiles、mcp-servers、vcs connections、autopilots。

**daemon 接口 `/api/daemon/*`**（`router.go:1810-1860` ✔）：`register`、`heartbeat`、`tasks/claim`，以及 `tasks/{id}` 下的 `start`、`progress`、`messages`、`complete`、`fail`、`usage`、`cancel-ack`。

**唯一带版本号的契约是 Public Plugin Action API v1**（`server/pkg/publicapi/v1/openapi.yaml`），只覆盖 5 个资源：context、issue 读取与改标题描述、评论读写、run 消息读取、storage。其余资源在该包的 README 里被列为"后续切片"。

**WebSocket** 是 `/ws?workspace_id=`，事件名格式为 `资源:动作`，例如 `task:queued|running|completed|failed|message`、`comment:created`、`issue_status:changed`、`pull_request:linked|updated`、`inbox:new`、`chat:message`。

**CLI** `multica` 覆盖 issue、agent、runtime、autopilot、skill、squad、chat、daemon 等，多数命令支持 `--output json`。没有 Java、Go、Python 的 SDK。

**Webhook** 只有入站：Autopilot 触发器、GitHub App、VCS 连接。没有通用的出站 webhook。

**MCP。** multica 不对外提供"驱动 multica 的 MCP server"。它是 MCP 的消费方，把 `mcp_config` 下发给各 agent。

**插件系统**（`server/pkg/plugincontract/manifest.go:195-199`）。三类贡献：

- surface：issue 面板、弹窗，是运行在沙箱 iframe 里的前端脚本。
- hook：触发器有 ui、manual、event、schedule、agent，传输用 http 或 mcp。
- skill 资源。

hook 的执行体在插件作者自己的服务器上，不在 multica 进程内。

### 3.7 Git 平台与消息渠道

**代码平台。** 内置 GitHub（App 模型）、自托管 GitLab（令牌）、Gitea、Forgejo（`server/internal/integrations/vcs/vcs.go:22-28` ✔）。没有 Bitbucket、Gitee、Azure DevOps。

自托管 GitLab 不需要改代码，配置即可：开关、密钥、`read_api` 令牌、Merge request 与 Pipeline 两类 webhook。私有 CA 必须加入 backend 信任库，官方文档写明 "Multica has no option to skip certificate verification"。

**平台不代建 PR。** PR 的创建、评论、合并全部由 agent 在 run 内用宿主机的 git 凭据和 `gh`、`glab` 完成。平台只做入站镜像：收到 webhook 的 MR 事件后，按分支名或标题里的 issue 标识自动关联，合并后按设置移动 issue 状态。

**issue 来源。** 手动创建、agent 创建、Autopilot、IM 机器人。不会把 GitHub 或 GitLab 的 issue 导入。

**消息渠道。** 内置 Slack、飞书、钉钉、企业微信、Telegram、微信，其中几个标为社区维护。没有 WeLink。

### 3.8 许可证、品牌与鉴权约束

**许可证（`LICENSE` 原文逐条核对）。** multica 采用 Apache-2.0 加附加条件的"Multica License"，生产者是 Index Labs (Hong Kong) Limited（`LICENSE:19-20`）。与我方直接相关的条款：

| 场景 | 条款 | 对我方的含义 |
|---|---|---|
| 组织内部使用 | "Internal use within a single organization (including multiple workspaces) does not require a commercial license."（`LICENSE:42-43`） | HiSi 只在华为内部用：免费 |
| 对外提供托管或嵌入 | 无商业许可不得 "provide a hosted service to third parties, or embed Multica as a component of a product or service that is sold, licensed, or otherwise commercially distributed to third parties"（`LICENSE:28-32`）；免费公开实例同样受限（`LICENSE:37-41`） | HiSi 若对外分发/销售并内嵌 multica：需商业许可 |
| 用它的 UI | 不得移除或修改 Multica 的 LOGO、产品名、版权与署名信息；"Multica user interface" 包括从 `apps/web/`、`apps/desktop/`、`apps/mobile/`、`packages/views/`、`packages/ui/` 派生的界面，"remains covered when it is modified, moved, renamed, or extracted into another package or repository"（`LICENSE:53-70`） | 把 multica 界面嵌进工作台：必须保留它的品牌；把它的前端组件抽进我们的 Vue 应用也受此约束 |
| 只用后端 / daemon / CLI | 品牌条款不适用（`LICENSE:71-75`），但必须保留全部声明，并在用户可见文档里写明 "the product is built on Multica" 并附仓库链接（`LICENSE:77-83`） | 无 UI 对接：需在用户手册里加一句声明 |
| 企业版目录 | `server/ee/` 与 `packages/ee/` 另有商业许可（`LICENSE:11-13`） | 这两个目录的代码不能用 |
| 条款可变 | 生产者可把许可调得更严或更松（`LICENSE:93-99`） | 今天免费不等于以后免费，升级时要重读 |

"organization" 在许可证里没有法律定义，只有"外部的人驱动实例就算托管"的经验法则 [S4]。

**鉴权（官方文档）[S18]。** 没有密码登录，只有邮箱验证码或 Google 登录；会话是 HttpOnly cookie `multica_auth` 里的 JWT，默认 30 天。个人访问令牌前缀 `mul_`，**没有 scope（等同账号全权）**，调 API 用 `Authorization: Bearer` 加 `X-Workspace-ID`。agent 运行时用的是服务端按次签发的临时令牌 `mat_`（最长 24 小时）。文档里自托管实例**没有 SSO / OIDC / SAML / LDAP**。

**社区议题印证（均未关闭）[S8]。** "Add OIDC login support"（#1014）、"Add generic OIDC authentication"（PR #5792）、"Add generic OIDC authentication for self-hosted deployments"（#5791）、"Azure AAD support"（#5423）、"Provision a user and workspace membership from the CLI without an invitation email"（#9257）、"Decouple agents from runtimes and support per-agent custom/private runtime"（#8494）、RFC "decouple agent identity from runtime"（#6650）。

### 3.9 成熟度

- **测试**：Go 测试文件 1895 个，测试代码多于生产代码；TS 测试 1309 个；Playwright E2E 71 个。
- **CI**：9 个工作流。后端测试只在 ubuntu 上跑，Windows 只跑 daemon 相关的定向测试。
- **文档**：`apps/docs/content` 下 422 个 mdx，七种语言。
- **代码整洁度**：非测试 Go 代码里 `TODO`、`FIXME` 只有 2 处，未完成事项用 `MUL-xxxx` 工单号标注。
- **明确未完成的**：EE 许可正文仍是占位；主题 API 是 Beta；Public API v1 只落地了插件切片；iOS 应用需要自行构建、未上架；Windows 不支持 Environments。

**一处更正。** 精读笔记推断"版本在 0.18.x 一线"，这是误读，那只是发布说明里的示例 tag。`apps/web/package.json` 的版本是 0.14.1，与最新 release 一致。

**EE 目录的许可问题。** `server/ee/LICENSE` 写明 "no license is granted to use, copy, modify or distribute these files"，正式的商用许可还在制定中（✔）。默认构建会链接 EE，只有加 `-tags oss` 才得到开源版 server（`server/cmd/server/ee.go:1-7` ✔）。而 `Dockerfile:19` 的构建命令没有加这个 tag（✔），所以官方镜像默认包含 EE 代码。

---

## 4. Superagent 与 DeepSeek Harness 剖析

### 4.1 设计文章讲了什么

🟡 本小节来自 DeepSeek Harness 团队设计文章《Exploring Super-agent Design: Towards a More Autonomous Agent System》的英文翻译稿 [S25]，没有读到中文原文；数字与措辞以原文为准。

**要解决的问题。** 现有 agent 把工作绑在单个人工启动的会话上，人在并行任务之间"manually switch between Sessions and remember the context of each"，通常只能同时盯 3–5 个；结论是"the ceiling for multiple tasks is set by human attention"。

**Super-agent 的四个特征。** Continuity（跨 IM、GitHub 等渠道是同一个 agent）、Efficiency（并行、接受新输入不必等前序任务）、Proactivity（观察事件后行动；"When no intervention is needed, it stays quiet"）、Persistence（常驻在线、自恢复）。

**两层架构。**

| 层 | 职责 | 特征 |
|---|---|---|
| Router | 常驻的全局层，负责与人交互和分派任务 | 可以连 Bash 工具都没有；轻量模型够用；把排队的触发攒批处理 |
| Worker | 隔离会话里执行单个任务 | 全量工具、最强模型；不直接与人对话；经 Router 汇报 |

**事件驱动运行。** 环境事件即触发；两级过滤——Fast Path 走代码策略，Slow Path 交给模型判断；经 Thread 订阅路由并直送 Worker。上下文当缓存用：Inline & Spill（放不下的外溢），加 Chain of Recall（按对象 ID 引用图做多跳检索）。另有推测执行（还没确定要不要就先在后台做）。

**其余设计。** 以人为中心的交互：异步 ReAct 循环配 start()/stop() 做到"全双工"，并按渠道调整输出（即时通讯里不超过 100 字，GitHub/邮件用紧凑的结构化输出）。计算、状态、环境分离：Agent Loop 跑在无状态云容器、状态入库、执行环境留在本地经轻量 daemon 接入。Watchdog：一个独立的外部会话，同时发现基础设施故障和"模型在空转"，并能用自然语言调整运行中的系统。

**文章给的实验数字。** Super-agent 的中位耗时 12.4 分钟，对照的单会话基线约 29.5 分钟（翻译稿把后者标为 p95，口径我没能核对）；高负载下攒批把摊销后的决策时间从 6.4 秒降到 1.6 秒。

**文章自己列的开放问题。** Router 的扩展性、非聊天式的交互、上下文边界与 A2A、安全与隐私（凭据泄漏、提示注入）。

**必须知道的限定（一手）。** 原型 README 明说："it is not identical to our internal version or the implementation described in the article. Some designs discussed in the article are directions for future development and are not implemented in this prototype."（`README.md:5`）。所以"直接引入"能拿到的只是仓库里那 216 个文件实现了的部分，见 §4.7。

> 本节的文件行号由源码精读摘录（完整笔记在 `%TEMP%\hisi_kb\research\dsh-notes.md`，904 行）。标 ✔ 的 9 处是我回原文抽查过的，全部与摘录一致；其余按"源码引用"对待。下文路径省略前缀 `remote-repos/dsh-superagent-prototype/`，DSH 的路径写作 `DSH/…`。

### 4.2 原型的领域模型与授权策略

**它不是一个独立程序。** superagent 是加载进 DSH 进程的一个 cordis 插件（`src/app/runtime.ts:59,88`，服务名 `orchestrator`），直接在内存里创建和装饰 DSH 会话，没有子进程，也没有远程调用。部署形态是在 tmux 里跑 `dsh --profile superagent`（`docs/006-deployment.md:107`）。

**领域实体。** 文章里说的"任务"在代码里拆成了一组更细的概念（`docs/001-domain.md:25-37`）：

| 概念 | 含义 | 代码 |
|---|---|---|
| Source | 事件流；kind 是可复用实现，instance 是一份配置 | `src/sources/kind.ts` |
| Trigger | 一个不可变的事件，"The unit of audit and of idempotence" | `src/core/model.ts:23-39` |
| Thread | 按时间排列的 Trigger；同一时刻至多一个 Eval | `src/core/model.ts:157-182` |
| Policy | 版本化的评估规则，外加每个 Source 的部分（谁可发起、哪些是 bot） | `src/policy.ts` |
| Eval | 对一批 Trigger 的判断，分 gate 与 assessment 两层，输出 Decision | `src/core/evals.ts` |
| Mandate | accept 时授予的授权凭证（策略版本、范围、强度、发起人）；不可变，"wider scope means a new Ticket" | `src/core/model.ts:126-133` |
| Ticket | "A unit of authorized work"；只有 Eval 能创建 | `src/core/model.ts:277-308` |
| Assignment | Ticket 与一次执行的绑定；一个 Ticket 先后可以有多个 | `src/core/model.ts:218-233` |
| Attention | "等一个人回答的问题"，是结构化字段 | `src/core/model.ts:275` |

"Request"和"Task"都不是实体。Session 是 DSH 的概念，被刻意放在领域之外：一个 Ticket 可以被移交、恢复、换执行器，所以它自己定义状态（`docs/001-domain.md:56` ✔）。

**授权分两层。**

- 准入（gate）是确定性代码加结构化配置：允许名单、准入表、bot 名单（`src/policy.ts:167-242`）。名单默认为空，"until a list has someone, no request can become a Ticket"（`docs/006-deployment.md:148`）；名单外的人默认被忽略（`src/admission.ts:13`）。
- 研判（assessment）是自然语言规则加模型判断，但结论必须过代码复核：每条启用的规则恰好评估一次、必须给出意图证据、至少匹配一条规则（`src/policy.ts:40-61`）。
- 默认模式是 `observe`：正面研判只记一条"would accept"，不执行（`src/policy.ts:84` ✔）。

**防提示注入的做法。** 正文和元数据在类型上就标为不可信（`src/core/model.ts:22`），gate 只读平台给出的结构化字段；inferred 候选不能被模型直接 accept（`src/core/evals.ts:152`）；执行者不能声称"人让我停"（`docs/001-domain.md:57`）；管理接口只收本机回环连接，并要求同源与自定义头（`src/app/http.ts:75-78` ✔）。它自己也承认信任边界尚无定论（`docs/007-architecture.md:616`）。

### 4.3 执行模型：Router–Worker 的落地

**Router 是分层的。** 准入、去重、扇出是确定性代码。explicit 候选的 accept、attach、stop、ignore 由模型在主会话里调 `orchestrator_route` 决定，结论再经代码复核（`src/app/tools/main.ts:125-153`、`src/core/evals.ts:131-156`）。主会话是一个长期存在的 DSH 会话，事件驱动、不等待（`prompts/orchestrator.md:16`）。

**"并入"只认显式引用。** 并入已有 Ticket 的条件是消息明确指向它（引用它的 PR、Issue 或确认回执），"Topic similarity alone is not enough"（`prompts/dispatch.md:7-10`）。"推迟"不是 Router 的决定，等待条件归 Source（`docs/002-authorization.md:145`）。

**Worker。**

- 每个 Ticket 一个 DSH 会话加一个目录，会话 id 是 `worker-<ticketId>`（`src/executor/dsh.ts:24`）。
- 分支和 worktree 由运维配置的 prepare 命令创建，host 不内置 git 逻辑（`docs/003-execution.md:51-53`）。
- 并发默认 3，另外给人的消息预留 1 个槽，且唤醒优先于新启动（`src/policy.ts:93` ✔、`src/executor/dsh.ts:171-199`）。
- 隔离被明确声明 "not a security boundary"，worker 以 `danger-full-access` 免审批运行（`docs/003-execution.md:78-80`）。

**"需要人"是结构化字段。** worker 用 `orchestrator_report` 的 `human_action` 上报一个具体问题（`src/app/tools/executor.ts:80-81`）。面板上的阶段由状态"首行命中"派生：`person/delivery`、`person/answer`、`person/review`、`person/blocked|failed`、`working/queued`、`idle`、`working`（`src/core/stage.ts:9-21`）。等人期间 worker 的工具保持可用，人可以直接在它的会话里接着干（`docs/003-execution.md:128`）。

**对外副作用先存储后执行。** Engine 全同步、每条命令一个事务；端口只在事务内入队，适配器在提交后执行（`docs/007-architecture.md:48`）。通知走持久化发件箱，消息 id 是确定性的所以至多一次，同一会话内保序（`src/app/outbox.ts:27-51`）。进度不外发（`prompts/orchestrator.md:12`）。

**失败处理。** 瞬时故障（连接类错误、HTTP 408/429/5xx）有界重试 3 次；prepare 命令失败不自动重试，等人（`src/executor/dsh.ts:39-55,276-283`）。主机重启后，运行中的 Assignment 带一条恢复备注重启："Inspect the current worktree, git history and GitHub state before continuing. Do not repeat an already completed external operation."（`src/core/assignments.ts:21`）

### 4.4 Source 抽象与面板

**Source 接口**在 `src/sources/kind.ts:85-113`。

- 必填：`kind`、`title`、`description`、`schema`、`fields`、`health`。
- 可选：`scope`（是否监听、是否观察到未点名的消息）、`channel`（回复）、`threadContext`、`policy`（允许名单、准入行、bot、同步）、`environment`（注入给 worker 的变量）。
- Trigger 的 id 必须稳定且确定，Engine 对重复 id 返回 `duplicate`，所以 Source 可以安全重放。
- Source 是 push 模型，拉取循环写在各自的插件里。

**两个内置实现。**

- GitHub 是轮询，默认 60 秒；鉴权走 `gh` CLI 的 agent 专用账号，不直接持有 token（`src/sources/github.ts:127-146`）。
- 飞书是 `lark-cli` 事件子进程加补收（`src/sources/feishu-loops.ts:18-19`）。

**接口可扩展，但离不开 GitHub。** `resolveDeployment()` 无条件要求配置了 GitHub 仓库、agent CLI 能执行 `gh api user`、且对仓库有 push 权限，否则系统不评估、不派工、不回复（`src/deployment.ts:89-106` ✔、`src/app/passes.ts:58`）。路径校验只接受 `/` 开头（`src/deployment.ts:13` ✔、`src/policy.ts:94` ✔），shim 是 `#!/bin/sh` 脚本，部署依赖 tmux、Python、`gh`，在 Windows 开发机上原生跑不了。

**面板**是 React 页面，注册在 DSH 前端的三个 slot 上（`src/client/index.tsx:48-58`），与后端之间是同源 HTTP 加 5 秒轮询，没有 WebSocket 或 SSE（`src/client/api.ts:37,67`）。它只回答三个问题："Does anything need me now?"、"Is the system healthy and doing the right things?"、"What is the history of one piece of work"（`docs/005-panel.md:9-11`）。

### 4.5 对 DSH 的依赖面：哪些能原样复用

`src/` 共 111 个文件 ✔、15,587 行。按字节约 55% 不依赖 DSH，45% 强绑定（比例是精读代理的估算，未逐行通读全部文件）。

| 类别 | 包括 | 能否原样复用 |
|---|---|---|
| 宿主无关 | `src/core`（领域模型、Engine、状态机、内存仓储，只 import `node:crypto`）、policy、sources 通用层、副作用队列、发件箱、SQLite 存储、视图读模型 | 仅在 Node/TypeScript 进程里成立 |
| 与 DSH 强绑定 | 会话与投递层、工具注册、执行器、`cordis.patch.yml`、整个 React 前端 | 换宿主要重写 |
| 与语言无关 | `prompts/*.md`（15 个文件）、`skills/*/SKILL.md`、`docs/000–008` 设计文档、65 个测试文件 | 可以直接拿，全部 MIT |

**对我们的后端，上面第一行没有意义。** 这些是 TypeScript，搬进 Java 后端就是重写。能直接拿的只有第三行。

**API 漂移有实证。**

- 原型声明的兼容范围是 DSH `^0.2.1-alpha.2`，23 个对等依赖全部钉在 alpha 版（`package.json:55,63-85` ✔）。
- DSH 快照已是 `0.2.3-alpha.4`。DSH 自带的升级指南显示，原型用到的 `sessionController.modelCatalog()` 和 `ctx.subagents` 的三个方法已被移除，前端从 React 18 换成了 19（`DSH/docs/upgrade-guide/v0.2.1-rc.2/subagent-service-methods/guide.zh.md:12`、`DSH/docs/upgrade-guide/v0.2.3-alpha.3/models-remote/guide.zh.md:17`）。
- 版本闸门放行了不兼容的版本。"不能编译"是静态推断，没有实际编译验证。

### 4.6 DeepSeek Harness 运行时

**定位与状态。** 开源 agent harness，MIT，"一切皆插件"，由 Cordis 驱动。自述处于开发者预览，"未来将出现破坏兼容性的变更"（`DSH/README.zh.md:13` ✔），且"尚未接受安全审计，不得视为安全或可用于生产环境的软件"（`DSH/SAFETY.zh.md:7` ✔）。

**规模。** 约 440 个包统一版本 `0.2.3-alpha.4`；`docs/` 有 490 篇中文文档，其中 255 条升级指南；要求 Node `^24.22.3 || >=26.13.1`（`DSH/package.json:8-10` ✔）。

**模型接入不是只能 DeepSeek。** 多 provider 适配器 `dsh-llm-pi-ai` 可以把请求路由到 OpenAI 兼容网关或自托管服务器（`DSH/packages/llm/llm-pi-ai/README.zh.md:12`）。精读代理报告它底层用的是 pi 生态的 `@earendil-works/pi-ai`，与我们用的 pi 同一上游；这一条我没有回原文核对。

**外部驱动方式有三种。**

- headless：一次性任务，`--json` 输出 NDJSON。
- SDK：stdio 上的 JSON-RPC 2.0，有 TypeScript 与 Python 客户端。
- ACP。

SDK 协议里没有 steer、inject、工具注册、取消单轮，并且"无协议版本协商、无兼容承诺"（`DSH/packages/sdk/protocol/README.zh.md:40-56,144-146`）。深度定制只能写进程内 cordis 插件。

**它有而我们当前用法没有的能力。** 常驻进程内多并发持久会话；三种投递语义（followup、steer、inject）；后台 job 注册表，前台命令超时自动转后台；子代理与 Agent Teams；自动压缩；按会话 restrict 和 guard 工具；沙箱乘审批的权限预设，含 Windows ACL 沙箱。

### 4.7 文章与原型的差距、成熟度

| 文章里的设计 | 原型里的状态 |
|---|---|
| Router–Worker 两层 | 已实现，分层见 §4.3 |
| 两级过滤（代码策略、模型研判） | 已实现（gate、assessment） |
| 事件驱动 | 已实现，但 Source 只有 GitHub 轮询与飞书 |
| 常驻、自恢复 | 已实现（目录锁、重启恢复备注）；单进程，不能水平扩展 |
| Watchdog | 仓库里零命中 |
| 计算、状态、环境分离 | 仓库里零命中 |
| 推测执行、Chain of Recall、Inline & Spill | 未查到对应实现，也没有逐文件排除 |

**成熟度。**

- 仓库只有 1 个提交，2026-11-03 之后没有更新 [S1]。
- README 自述是研究原型，"not production-ready software"，"much of the engineering done by coding agents"（`README.md:3`）。
- 只支持类 Unix；单仓库、单 agent 账号；文档自陈没有数据清理，记录无限增长（`docs/007-architecture.md:484`）。

### 4.8 对自研薄平台可借的设计

方向已定为自研薄平台，所以 Superagent 对我们的价值是设计而不是代码。下列各条均带 §4 中的出处；"怎么用"一列是我的判断。

| # | 设计 | 出处 | 怎么用 |
|---|---|---|---|
| 1 | 授权与上下文分离：后续补充的信息不扩大工作范围，扩大范围就是新授权 | `docs/001-domain.md:34,37` | 任务的"发起授权"与"后续补充"分开建模 |
| 2 | 确定性准入加模型研判，且模型结论必须过代码复核 | `src/policy.ts:40-61,191-211` | 自动修复入口加一层确定性准入 |
| 3 | observe 到 auto 渐进放权 | `src/policy.ts:84` | 自动修复先跑影子模式 |
| 4 | 工作项状态不跟随执行器会话 | `docs/001-domain.md:56` | 任务状态机独立于 pi 进程与运行时在线状态 |
| 5 | "需要人"是结构化字段，不从自由文本推断 | `src/core/model.ts:275`、`src/core/stage.ts:9-21` | 运行时用结构化上报表达等待，平台只认字段 |
| 6 | 对外副作用先存储后执行，消息 id 确定性所以至多一次 | `src/app/outbox.ts:27-51` | 通知走 outbox 表 |
| 7 | 并发上限之外给人的消息预留 1 个槽，唤醒优先于新启动 | `src/executor/dsh.ts:171-199` | 人工追加要求不被排队任务挡住 |
| 8 | 瞬时与永久失败区分，有界重试，prepare 失败不自动重试 | `src/executor/dsh.ts:39-55` | 运行时的重试策略 |
| 9 | 重启后先核对现场的恢复备注 | `src/core/assignments.ts:21` | 运行时重连后的第一条指令 |
| 10 | 并入只认显式引用，主题相似视为新请求 | `prompts/dispatch.md:7-10` | 任务去重与合并的规则 |
| 11 | "完成"由外部事实决定，不由执行者宣布 | `src/core/tickets.ts:77-101` | 任务关闭由回归结果、分支与 MR 状态驱动 |
| 12 | 面板只展示需要人的东西，标签写"等谁、等什么" | `docs/005-panel.md:9-11,52-57` | 工作台概览页的原则 |
| 13 | 注意力预算：每条通知、每个设置都要回答"消耗谁的注意力、换回什么" | `docs/000-philosophy.md:5-7` | 评审每个新页面与新设置项 |

---

## 5. 与本工作台的能力对照

口径：列 = 团队平台需要的能力；「multica 现状」= 本快照源码/文档实证；结论 ✅ 直接用 / 🟡 改造或附条件 / ⚪ HiSi 自建。

| 能力 | HiSi 团队平台需求 | multica 现状 | 结论 |
|---|---|---|---|
| 团队任务与 issue | 技术债、需求、缺陷统一派发与跟踪 | issue + 项目 + 看板/表格/甘特 + 工作流 + 子任务，成员/agent/小队都可指派 | ✅ |
| 运行时管理 | 成员本机执行器注册、心跳、掉线、升级 | daemon 协议（register/heartbeat/claim/…），私有/共享运行时，3h 重连宽限 | 🟡 我们实现虚拟 daemon 一端（最小 9 个调用） |
| 多 CLI 适配 | 团队用啥工具都行 | 内置 31 种 CLI（pi/claude/codex/dsh/codearts/deveco…），统一 `Backend.Execute` 接口 | ✅（pi 适配 ≈7k 行） |
| 会话管理 | personal agent 会话上平台 | Chat/Inbox，内容按 owner 私有，可归档 | ✅ |
| 用量与统计 | 按人/项目/模型看 token 与成本 | analytics（时间窗、per-agent 用量与错误报告） | ✅ |
| 移动端 | 看、批、聊天、用量 | 官方 App（iOS/Android） | ✅ |
| 站内通知 | issue 变更触达 | Inbox + 推送 + 唤醒 | ✅ |
| 站外通知（WeLink） | 公司要求 | 无 WeLink（有 Slack/Lark/DingTalk/WeCom/Telegram/微信） | ⚪ HiSi 经内网适配层桥接（+ 提上游） |
| 代码托管（CodeHub） | 公司要求 | GitLab/Gitea/Forgejo/GitHub App | 🟡 若 CodeHub 兼容 GitLab API 则 ✅；否则 HiSi 侧适配 |
| SSO | 公司后续诉求 | 仅邮箱验证码 / Google；无 OIDC | ⚪ v1 域白名单 + 邀请审批；预留 SSO |
| 共享代码图谱/日志分析 | HiSi 存量核心能力 | 无 | ⚪ HiSi 自有（平台侧不变） |
| SDD 修复流水线 | 证据→方案→门→开发→测试→E2E→交付 | 只有"agent 干活 + issue 记录" | ⚪ HiSi 运行时（复用 ≈8,400 行执行面） |
| 技术债看板（证据视角） | 从日志/规则/分析产出待办 | 无 | ⚪ HiSi 自有（与 issue 双向收窄同步） |
| 技能库 | 团队方法沉淀 | workspace skill 库 + 按 agent 绑定 | ✅（通用类迁入；流水线专用清单留在运行时） |
| 模型网关 | 平台侧分析流照旧 | 运行时算力由成员自理（D9） | 🟡 平台侧不动；运行时本地自理 |
| 角色与权限 | 超管/负责人/成员/guest | owner/admin/member + 项目级 guest | ✅ + HiSi 侧 ADMIN 闸与项目负责人 |
| 界面嵌入 | a′ 形态 | 前端无禁嵌头；cookie SameSite=Strict → 同站可行；无官方承诺 | 🟡 PoC 门 |
| 插件扩展 | 同步/面板扩展面 | 默认关（dogfood 中）、快速演进；唯一稳定契约 Action API v1（5 类资源，改不了状态） | 🟡 v1 不开插件，同步走轮询对账 |
| 工作流门禁 | 人工确认门 | workflow 步骤 + issue 唤醒（成员评论触发新 run） | ✅（门 = 图 a：issue 内回复） |
| 控制面单点风险 | — | multica 为控制面：需自托管备份/恢复预案 | 🟡 运维预案列入验证计划 |

---

## 6. 集成方案

### 6.1 总体架构

```
                        ┌─────────────────────────────────────────────┐
                        │           公司内网 · 同一反代（同站）           │
                        │  ┌──────────────────┐   ┌──────────────────┐  │
  成员浏览器/手机 ──────▶│  │ HiSi 大前端(壳, V3) │──▶│ multica 前端(内嵌) │  │
                        │  └────────┬─────────┘   └────────┬─────────┘  │
                        │           │  HiSi 后端(Spring)    │ multica server│
                        │           │  · 图谱/日志/看板      │ (Go, Postgres)│
                        │           │  · 账号/项目注册表     │ · issue/任务    │
                        │           │  · 路径翻译层          │ · agent/runtime│
                        │           │  · 只读 MCP 面(内网)   │ · 用量/通知     │
                        │           │  · 同步对账器(轮询)     │               │
                        │           │  · 内网适配(CodeHub/WeLink)│            │
                        │           └────────┬─────────┘   └────────┬─────┘
                        └────────────────────┼──────────────────────┼─────┘
                         成员机 · HiSi 运行时 │                      │ CodeHub/Git
                         (虚拟 daemon, 9 调用) ◀── claim/heartbeat ──┘
                         · pi 会话 + SDD 流水线
                         · 本地 worktree/克隆、本地模型
```

数据流三句话：**派发**（HiSi 技术债 → multica issue → 运行时认领）、**执行**（运行时本机跑流水线，只经只读 MCP 向平台取图谱/日志上下文，进度回报 multica）、**回写**（运行时把方案/结果写 issue 评论；状态在 multica 内流转；HiSi 轮询对账更新看板）。

### 6.2 HiSi 运行时（虚拟 daemon，路线 A）

- **协议面**：9 个 HTTP 调用（register / heartbeat ≤15s / claim / start / complete|fail / status 轮询 ≤5s / cancel-ack / prepare-lease / deregister）+ 重启时 recover-orphans；纯轮询，无 WS 依赖；provider=`hisi-devtool`；注册用成员 PAT，任务用 `mat_`（24h）；守护不变量（90s 内 start、`dispatched_at` 逐字一致、seq 递增不重、失败原因用已知名单）。
- **流水线**：证据（平台取证包：图谱影响面/日志根因/规则来源）→ 方案（只读工具 + MCP）→ **人工门（图 a）** → Spec → 任务 → 开发（pi + 写工具，最多 3 轮）→ 测试/E2E → 交付（分支名带 issue 标识，推送按设置）→ 上报用量。
- **本地状态**：运行 id ↔ 阶段 ↔ pi 会话 id 落盘；门处结束 run 存现场，成员评论触发新 run 后恢复。
- **安装与升级**：绿色安装包 + 托盘常驻；pi 复用 PiAgentInstaller 自检自愈；版本提醒（自更新 v2）。

### 6.3 平台侧改造

1. **账号/项目注册表**（新）：项目 = 稳定 projectId + CodeHub 地址；成员关系、项目负责人角色、运行时登记（成员 ↔ runtime ↔ 本地路径）。
2. **路径翻译层**：MCP/API 边界收 projectId+相对路径、出相对路径；图谱内部路径键不动；边界点（规范化/编码/大小写/越权 projectId/缺路径）逐一有测试。
3. **对外 MCP 面**：只读工具子集、内网可达、暂不验令牌、请求审计；act_* 挪到页面（管理员触发）；`/api/ram` 等排除路径收进 ADMIN 闸；页面读收成登录可见。
4. **同步对账器**：技术债↔issue 映射表；HiSi→multica 只发评论/写描述（幂等键）；反向轮询对账；不主动改 multica 状态。
5. **内网适配**：合入 `feat/workbench-intranet-adapter` 骨架，接 CodeHub（GitLab-API 兼容则零代码）与 WeLink 通知。
6. **排队化**：建图/合入分析单机串行 → 任务队列；100 人规模下防抢资源。

### 6.4 界面

HiSi 壳四块导航（首页 / 技术债看板 / 图谱诊断 / 平台管理）+ 内嵌 multica 区（运行时/agent/用量/issue/聊天，保留 multica 品牌与导航）；运行详情页可深链（图 a 的评论里带链接）；移动端 = multica App + HiSi 窄屏两页。

### 6.5 部署与迁移

- 拓扑：单机 docker compose（multica postgres/backend/collab/frontend，`-tags oss` 自构建）+ HiSi jar + Neo4j + 同站反代；密钥全环境变量。
- 迁移：v5 现有数据（工作台条目、图谱、日志报告）保留；技术债条目挂接 issue 映射表后逐批派发；旧"工作台自动修复"入口切换为"派发到 multica"，平台侧修复能力保留至运行时接管（图 B 模式）。

### 6.6 边界与不变量

成员运行时不得触碰平台写接口；multica 身份由其自身管理；只读 MCP 无写路径；同步只认可验证事实（MR 状态/回归结果）改状态；多租户可见性由项目注册表 + multica 项目权限双重约束。

---

## 7. 需要拍板的事项

四轮 grilling（2026-12-07）全部拍板，前沿已清空。状态：✅ 已定；🟡 已定但附条件。对账详情见 §8 引用的对账台账。

### 7.1 总体方向

| 事项 | 拍板 | 状态 |
|---|---|---|
| 控制面 | **直接接入 multica**（自托管）为新版控制面，不重复造轮子 | ✅ |
| Superagent/DSH | **不引入 DSH**（superagent 只能跑在 DSH 进程内），只借鉴其设计（§4.8 十三项） | ✅ |
| 平台内置 pi | **保留**：分析/对话流在平台，修复流在运行时 | ✅ |
| 版本策略 | 同仓库新分支 + 版本升级（建议 v6.0）；**从开发分支族切出**（workbench 子系统不在 master） | ✅ |

### 7.2 产品形态

| 事项 | 拍板 | 状态 |
|---|---|---|
| 职责分工 | 平台=控制面（图/日志/看板/分析流/平台对接）；成员机运行时=修复执行（本地代码、本地算力） | ✅ |
| 运行时 | **厚运行时**；多 CLI（31 内置 + 自定义 provider 名 `hisi-devtool`）；本地已登记 checkout + 无则自动克隆 | ✅ |
| 执行位置 | **两种都支持**：成员触发的修复走成员本机运行时；root 触发的可选平台内置运行时（同一套代码两种部署） | ✅ |
| 平台建图 | 平台拉代码建共享图谱（不变）；本地代码读写与测试不依赖平台（仅经 MCP 取上下文） | ✅ |
| 规模 | 100 人起步设计，大型团队预留扩展；部署=本地单机对外服务（K8s 后续） | ✅ |
| 三端 | Web + 成员机托盘常驻 + 移动（multica App 管 issue/聊天/用量；HiSi 窄屏两页） | ✅ |
| 会话 | personal agent 会话 = multica Chat（owner 私有） | ✅ |

### 7.3 界面与大前端

| 事项 | 拍板 | 状态 |
|---|---|---|
| 壳形态 | **(a′) HiSi 大前端为壳、multica 管理页同站内嵌**；不好则退 (a″) 混合（重交互全屏、轻管理内嵌） | 🟡 同站部署为硬门槛 |
| 双导航 | 接受（HiSi 导航 + 内嵌 multica 区自带导航） | ✅ |
| 技术债看板 | HiSi 原生（证据视角：来源/严重度/状态 + "派发到 multica"） | ✅ |
| 运行详情 | 保留只读 + 支持深链（落地 V3 未实现的 `/workbench/run/{id}` 可深链页） | ✅ |
| 用量统计 | multica 原生 analytics；HiSi 放自身 LLM 调用明细入口 | ✅ |
| 视觉 | HiSi 区沿用 V3 tokens 浅色主题；内嵌 multica 区保持原样含品牌（符合许可品牌条款） | ✅ |
| 登录/注册 | HiSi 壳登录页；注册引导到 multica 域白名单注册；登录后同站免登 | ✅ |
| 原型 | V4 高保真：五块（统一导航首页/技术债看板/运行时注册状态/用量统计/个人会话）+ **角色/权限/账号管理页（高保真）** + 移动关键页 | ✅ |
| 交付 | 文字用户旅程 + 可点击 HTML 原型 + 浏览器走查 | ✅ |

### 7.4 修复流水线与人工门

| 事项 | 拍板 | 状态 |
|---|---|---|
| 接入方式 | **虚拟 daemon**（路线 A）：自管 worktree/阶段门禁，multica 当队列/看板/转录/通知；最小 9 个 HTTP 调用、纯轮询、provider=`hisi-devtool` | ✅ |
| 人工门 | **图 a**：issue 内回复（方案评论 + 固定回复格式 + "等某人回复"唤醒 + HiSi 运行详情深链）；成员评论触发新 run 续接 | ✅ |
| 门语义 | 确认→进入后续阶段；驳回→恢复方案会话带反馈重出；追问→同会话内回答 | ✅ |
| 同步 | **收窄**：HiSi→multica 只发评论/写描述；状态在 multica 内部流转；multica→HiSi 轮询对账（幂等键防重） | ✅ |
| 交付 | 分支名带 issue 标识自动关联；推送与否按设置，默认只本地提交；合并由 CodeHub 评审权限把关 | ✅ |
| 技能 | 通用类进 multica skill 库；流水线专用清单/提示词留在运行时 | ✅ |
| 测试 | **端到端为验收准绳**（本地容器真实 multica + 夹具项目全链跑通）；契约测试（录制响应）为开发期快通道 | ✅ |

### 7.5 账号、权限与安全

| 事项 | 拍板 | 状态 |
|---|---|---|
| 注册 | 公司邮箱域白名单自助注册 + 进项目由负责人审批；实例级白名单兜底；预留 SSO | ✅ |
| 全局超管 | root = multica workspace owner（1–2 人）+ HiSi 全局 ADMIN | ✅ |
| 角色 | 引入**项目负责人**（项目级管理权，root 任命）；成员=读+自己的运行时；只能调起自己账号的运行时 | ✅ |
| 页面读 | 收成登录可见（今天 GET 匿名可读，v6.0 改） | ✅ |
| 写操作 | 一律平台页面 + ADMIN 闸；`/api/ram/**` 等排除路径收进闸；MCP 无写操作 | ✅ |
| MCP | 对外 MCP = **只读工具面、暂不验令牌**（网络面 + 工具白名单 + 审计日志）；act_* 5 工具挪到页面管理员触发；平台内部回环分析流不变 | ✅ |
| 运行时令牌 | 签发时绑定成员×项目清单、存哈希、可吊销、30 天轮换；只用于平台只读/取证/上报接口 | ✅ |
| 身份源 | HiSi 账号 ↔ multica 账号一次性绑定；multica 侧身份由 multica 全权管 | ✅ |
| 密钥 | 全部环境变量注入，jar 内不再有密钥文件（现 `application-local.yml` 被打进 jar，v6.0 必须移除） | ✅ |

### 7.6 适配与合规

| 事项 | 拍板 | 状态 |
|---|---|---|
| CodeHub/WeLink | 适配做在 **HiSi 侧 + 通用部分提上游**；CodeHub 若兼容 GitLab API 则零代码 | ✅ |
| 项目标识 | **浅层翻译**：图谱内部路径键不动；边界加 projectId+相对路径↔规范路径翻译层（全链路边界点已列） | ✅ |
| 许可 | 内部使用免费（保留品牌/不对外托管/声明基于 Multica）；对外开源只发集成代码、不捆绑 multica；`-tags oss` 自构建 | ✅ |
| 交付物 | 《multica 许可风险清单》给法务与开源合规 | ✅ |

### 7.7 对账补充项（对账台账 B1–B15，按建议纳入 spec）

每成员专属修复 agent 自动创建（绑成员 runtime，Only me）；运行时升级=手动安装包+版本提醒（自更新 v2）；部署拓扑=单机 compose（postgres/backend/collab/frontend + HiSi jar + Neo4j + 同站反代）；技术债↔issue 映射表与幂等键；SSE 改短期票据、WS 接已存在的 JwtHandshakeInterceptor；项目选择从 localStorage 改服务端会话；内网适配层骨架（feat/workbench-intranet-adapter）合入 v6.0；建图/合入分析排队化；pi 安装复用 PiAgentInstaller 自检自愈；现有代码已知问题随运行时抽取修或标注（提到不删）。

---

## 8. 未验证项与验证计划

### 8.1 PoC 门槛验证（先做，任何一项不过即回到用户重新决策）

| # | 门 | 验证方法 | 通过标准 |
|---|---|---|---|
| G1 | 同站内嵌 | 同一反代后部署 multica 前端 + HiSi 壳，内嵌 runtime/agent/issue 页 | 登录态保持、操作可用、无 CSP 阻断；记录断开风险 |
| G2 | `-tags oss` 构建 | 本地 `go build -tags oss` 出 server 镜像并跑通 compose | 服务可用且不含 `ee/` 组件 |
| G3 | 内网账号 | 内网 SMTP 发验证码 + `ALLOWED_EMAIL_DOMAINS` 白名单 + 邀请审批 | 注册/登录/审批全流程走通 |
| G4 | CodeHub 兼容性 | 用 CodeHub 实例跑 GitLab API 探测（仓库/分支/MR webhook 三组接口） | 兼容→用内置 GitLab 集成；不兼容→HiSi 适配器工作量评估 |
| G5 | 虚拟 daemon | 按 §7.4 最小 9 调用实现一个最小运行时代理，绑定 agent 跑一个 issue | 任务认领/上报/完成、取消、离线重连宽限全过 |
| G6 | MCP 配置下发 | 一个 codex/claude agent 配 `mcp_config`（Authorization 头）调 HiSi 只读 MCP | 工具可见、调用成功、无凭据泄漏 |
| G7 | 插件面（可选） | `FF_PLUGINS_V1=true` 装一个 issue_panel 插件 | v1 不使用插件同步，此项仅做能力探明 |

### 8.2 端到端验证（验收准绳，用户拍板）

1. 建仓到合并全链：HiSi 派发技术债 → multica issue → 成员运行时认领 → 取证 → 本地 worktree 修复 → 方案门（issue 内确认）→ 开发/测试/E2E → CodeHub 分支与 MR → issue 置评审 → 合并 → 技术债清零。
2. 权限边界：MEMBER 无法触发任何写操作；非项目成员查不到该项目图谱；C8 无法调起他人运行时。
3. 路径翻译边界用例：`..` 注入、中文/空格、大小写、斜杠混用、未知 projectId、图谱缺路径（每条一个用例）。
4. 故障恢复：成员机断网（3h 宽限）、运行时崩溃重启（recover-orphans）、multica 升级后契约重录比对。

### 8.3 升级协议维护

multica 无版本承诺：锁定 0.14.1；未知字段一律忽略、必需字段缺失显式报警；每次升级前用对账台账 §8.1 列出的协议文件 diff 比对 + 重录契约响应。核心生命周期端点自 MUL-4257 后稳定，中风险在鉴权/时序常量/能力门控，高风险在字段语义假设。

### 8.4 残留风险

| 风险 | 缓解 |
|---|---|
| 同站内嵌被 multica 上游加头 | 退 (a″) 混合形态已预设计 |
| 只读 MCP 无令牌（内网任何进程可查） | 网络面 + 审计 + 静态 Bearer 增量路径 |
| multica 控制面单点 | 自托管备份/恢复预案 + 发布前预发验证 |
| 插件/daemon 协议随版本漂移 | §8.3 维护流程 |
| 对外开源许可边界 | 独立许可清单交付物 + 合规审查 |

### 8.5 对账台账

本方案的全量对账（四轮决策 × 调研证据核对、冲突覆盖记录、遗漏回填 B1–B15、历史对话逐条核查）见 `%TEMP%\hisi_kb\research\team-platform-reconciliation-2026-12-07.md`，结论已全部并入 §7 与本报告。

---

## 附录 A 信源清单

| 编号 | 来源 | 类型 |
|---|---|---|
| S1 | GitHub API：`multica-ai/multica` 仓库元数据与 releases（https://api.github.com/repos/multica-ai/multica 、/releases） | 元数据 |
| S2 | GitHub API：`deepseek-ai/deepseek-harness` 仓库元数据 | 元数据 |
| S3 | GitHub Search API：`superagent in:name` 按 star 排序；`deepseek-ai/dsh-superagent-prototype` 仓库元数据 | 元数据 |
| S4 | multica `LICENSE`（本地 `remote-repos/multica/LICENSE`）+ https://multica.ai/licensing | 一手 |
| S5 | https://multica.ai （首页） | 官网 |
| S6 | https://www.multica.ai/docs/concepts | 官方文档 |
| S7 | https://www.multica.ai/docs/how-multica-works | 官方文档 |
| S8 | GitHub Search API：`repo:multica-ai/multica` 议题检索（oidc / sso / iframe / openapi / "custom runtime profile" / headless） | 元数据 |
| S9 | dsh-superagent `README.md`（本地 `remote-repos/dsh-superagent-prototype/README.md`） | 一手 |
| S10 | https://www.deepseek.com/harness/ | 官网 |
| S11 | 网页搜索结果：`pungme/superagent-desktop`（Trendshift / Product Hunt 条目） | 二手 |
| S12 | https://www.multica.ai/docs/agents-create | 官方文档 |
| S13 | https://www.multica.ai/docs/triggering-agents | 官方文档 |
| S14 | https://www.multica.ai/docs/install-agent-runtime | 官方文档 |
| S15 | https://www.multica.ai/docs/daemon-runtimes | 官方文档 |
| S16 | https://www.multica.ai/docs/providers | 官方文档 |
| S17 | https://www.multica.ai/docs/cli | 官方文档 |
| S18 | https://www.multica.ai/docs/auth-tokens | 官方文档 |
| S19 | https://www.multica.ai/docs/workflows | 官方文档 |
| S20 | https://www.multica.ai/docs/autopilots | 官方文档 |
| S21 | https://www.multica.ai/docs/tasks | 官方文档 |
| S22 | https://www.multica.ai/docs/issue-wakeups | 官方文档 |
| S23 | https://www.multica.ai/docs/squads | 官方文档 |
| S24 | GitHub API：`multica-ai/dsh-multica-runtime` README 原文（Accept: application/vnd.github.raw） | 一手 |
| S25 | https://offloop.org/learn/exploring-deepseek-super-agent-design （DeepSeek 设计文章的英文翻译稿） | 二手 |
| S26 | https://deepseek-harness.github.io/deepseek-harness/guide/quickstart （DSH 官方文档导航） | 官方文档 |

**关于"官方文档"一类的精度。** 网页内容是抓取工具读完后转述的，没有逐字核对原文；本文对这类来源只用短引文，且不当成逐字引文使用。要引用到对外材料里，请先打开原页核对。

## 附录 B 本地快照位置

| 仓库 | 本地路径（相对项目根） | 规模 |
|---|---|---|
| multica | `remote-repos/multica/` | 10,007 个文件，120 MB |
| dsh-superagent-prototype | `remote-repos/dsh-superagent-prototype/` | 216 个文件，3 MB |
| DeepSeek Harness | `remote-repos/deepseek-harness/` | 25,328 个文件，235 MB |

取回方式：本机 hosts 把 `github.com` 解析到回环且 443 直连超时，`git clone` 不可用；改走官方 API 的 tarball 端点（`api.github.com/repos/<owner>/<repo>/tarball/<ref>` → `codeload.github.com`），得到的是不含提交历史的源码快照。
