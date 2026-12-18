# agent-runtime Specification

## ADDED Requirements

### Requirement: 自有带版本运行时协议 v1

系统 MUST 提供 `/api/v1/runtime/*` 协议：register / heartbeat / claim / start / progress / messages / complete / fail / cancel-ack / status，请求带 `protocol-version`；任务状态机为 queued → dispatched → running → succeeded|failed|cancelled，`waiting_local_directory` 为可选中间态；常量：心跳 15s、判定离线 150s、重连宽限 3h、认领后 90s 内 start、任务令牌 24h、dispatched 超 5 分钟判失败；幂等规则：complete 仅 running 有效、失败可重试原因名单外不重试、5xx 重试、messages seq 递增不重。

#### Scenario: 认领与启动租约
- **WHEN** 运行时 claim 取得任务
- **THEN** 返回任务含 `dispatched_at` 与任务令牌
- **并且** 90s 内未以一致 `dispatched_at` start，任务被重投；start 收到 409 时运行时 MUST 放弃执行

#### Scenario: 离线与宽限
- **WHEN** 运行时心跳缺失超过 150s
- **THEN** 该运行时标记离线，不再分发新任务
- **并且** 其运行中的任务在 3h 宽限内不判失败，恢复后继续

#### Scenario: 取消
- **WHEN** 授权者取消运行
- **THEN** 任务进入 cancelled，运行时经 ≤5s status 轮询发现并终止本地进程、回 cancel-ack

### Requirement: agent 配置与 Access

系统 MUST 支持 agent 配置（指令/模型/技能绑定/并发上限/运行时绑定）与 Access（仅本人 / 项目 / 全团队）。

#### Scenario: Access 隔离
- **WHEN** 成员浏览 agent 列表
- **THEN** 仅见自己名下与授权范围内的 agent
- **并且** @提及或指派无权 agent 时被拒

### Requirement: 运行时注册与令牌

系统 MUST 支持运行时注册（成员登录凭据 = PAT 等价物、机器名、版本）并签发两级凭据：长期运行时令牌（哈希落库、30 天轮换、可吊销）与每任务令牌（24h）。

#### Scenario: 令牌生命周期
- **WHEN** 运行时令牌到期或被吊销
- **THEN** 平台拒绝其请求，运行时需重新注册换取
- **并且** 每任务令牌仅能操作其绑定的任务与 issue

### Requirement: 转录与用量

系统 MUST 记录运行转录（消息 seq 递增不重、tool_result 截断 8k 预览且全量可选）与用量（模型/输入输出 token/时长），提供按人/项目/模型聚合的用量看板。

#### Scenario: 用量看板
- **WHEN** 查看用量
- **THEN** 管理员见全员、负责人见本项目、成员仅见自己
- **并且** 数字与任务记录一致，趋势图按人/项目/模型正确聚合

### Requirement: 唤醒规则

系统 MUST 支持 issue 唤醒规则，条件 ∈ 时间（一次性/周期）、评论（限某人）、字段变化（状态/负责人/标签/属性）、运行结束、子任务收齐、关联 MR 的 CI/合并、其它 issue 状态、原始事件，上限 32 条/issue；成员评论触发新 run 时不与既有唤醒叠加；agent 自己的评论不唤醒自己。

#### Scenario: 评论唤醒
- **WHEN** 某 issue 配置了评论（限某人）唤醒规则且该人发表评论
- **THEN** 触发该 issue 关联 agent 的一次新运行
- **并且** agent 自己的评论不触发；issue 结束后规则全部关闭

### Requirement: webhook 触发

系统 MUST 接收 CodeHub webhook（MR 创建/合并，签名校验）并联动 issue 状态：创建 → in_review，合并 → done。（与 integrations 的 MR webhook 联动为同一链路：本条管状态推进语义，渠道级签名校验/幂等见 integrations。）

#### Scenario: MR 合并清零
- **WHEN** 收到合法签名的 MR 合并事件
- **THEN** 关联 issue 置 done，技术债清零
- **并且** 签名不符的事件被丢弃并记日志

### Requirement: agent 的 issue MCP 工具

系统 MUST 提供 agent 侧 issue 工具（issue_get / issue_comment / issue_set_status / issue_wakeup / run_log），经运行时本机代理调用，携带任务令牌；平台 MUST 校验该运行对目标 issue 的操作权限。

#### Scenario: 越权调用被拒
- **WHEN** agent 用任务令牌操作与其运行无关的 issue
- **THEN** 平台拒绝该调用
- **并且** 合法运行对自身 issue 的评论/状态操作生效

### Requirement: 六 CLI 适配

系统 MUST 支持六种 CLI 适配：pi（复用 PiFlowClient）、claude、codex、dsh（对接上游 deepseek-ai/dsh 的 stdio JSONL）、codearts、deveco；codearts/deveco/opencode 共用 OpenCode 家族事件协议适配器 + 参数差异表；缺真实 CLI 的适配器挂起并记录差异。

#### Scenario: 已装 CLI 真机跑通
- **WHEN** 本机已安装的 CLI 各自领取一个任务
- **THEN** 每个已装 CLI 真机跑通一个任务
- **并且** 未安装 CLI 的适配器保持挂起，差异与原因记录在案

### Requirement: 团队技能库

系统 MUST 提供团队级技能库（名称/描述/内容/创建者/版本），支持绑定到 agent 与版本管理。

#### Scenario: 技能绑定生效
- **WHEN** 管理员创建团队技能并绑定到某 agent
- **THEN** 该 agent 的新运行可加载该技能
- **并且** 技能版本更新不影响历史运行记录的引用

### Requirement: 会话统一

系统 MUST 提供统一"会话"页：平台会话与运行时 CLI 会话合并展示，仅本人可见。

#### Scenario: 仅本人可见
- **WHEN** 成员打开会话页
- **THEN** 仅见自己发起的平台会话与 CLI 会话
- **并且** 他人会话不可见、不可读

### Requirement: 定时自动化

系统 MUST 提供平台级定时自动化：一次性/周期定时触发任务（分析/建图/修复），可暂停/删除，执行记录可见。（issue 级时间调度由唤醒规则的时间条件覆盖；本需求为平台级调度。）

#### Scenario: 定时触发执行
- **WHEN** 配置一次性或周期定时任务
- **THEN** 到期触发对应任务，执行记录可见
- **并且** 暂停后不再触发，删除后记录保留可查

### Requirement: 插件系统

系统 MUST 提供插件机制：插件（自定义技能/工具包）上传、安装、启用/禁用、版本；运行时按 agent 绑定加载；安装前校验并记录。

#### Scenario: 插件安装与加载
- **WHEN** 管理员上传插件并绑定到 agent
- **THEN** 该 agent 的运行可加载插件能力
- **并且** 禁用后新运行不加载；未通过校验的插件被拒

### Requirement: 远程开发环境

系统 MUST 支持远程开发环境注册为执行位置：运行时协议复用于远程环境，任务可绑定远程环境执行；离线/租约语义与本地运行时一致。

#### Scenario: 远程环境执行
- **WHEN** 任务绑定远程开发环境
- **THEN** 环境经同一协议认领执行，进度与转录正常上报
- **并且** 环境离线时任务进入宽限，语义与本地一致
