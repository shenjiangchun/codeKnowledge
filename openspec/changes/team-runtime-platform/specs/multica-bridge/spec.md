# multica-bridge Specification

## ADDED Requirements

### Requirement: 虚拟 daemon 协议客户端

系统 MUST 实现 multica daemon 协议的最小实现面（9 个 HTTP 调用：register / heartbeat / claim / start / complete|fail / status 轮询 / cancel-ack / prepare-lease / deregister），以自定义 provider 名 `hisi-devtool`、`runtime_mode=cloud` 注册，纯 HTTP 轮询运行；并 MUST 遵守协议不变量（见 design.md 4.4）。

#### Scenario: 注册、认领与开始
- **WHEN** 运行时启动并完成注册，随后有任务被排到其绑定的 agent
- **THEN** 运行时通过 claim 取得任务（含 issue 上下文与触发评论）
- **并且** 在 90 秒内以与 claim 完全一致的 `dispatched_at` 调用 start，任务进入 running

#### Scenario: 进度与结果上报
- **WHEN** 流水线执行期间与结束时
- **THEN** 运行时上报 messages（seq 任务内递增不重）与最终 complete/fail（`failure_reason` 用已知名单）
- **并且** 失败重试遵循 6 个可重试值规则；终态回调遇 5xx 重试直至确认

#### Scenario: 取消
- **WHEN** 用户在 multica 取消 run
- **THEN** 运行时经 ≤5 秒 status 轮询发现终态，终止流水线并回 cancel-ack

#### Scenario: 崩溃恢复与离线宽限
- **WHEN** 运行时崩溃后重启，或成员机断网
- **THEN** 重启后对遗留 dispatched/running 任务执行 recover-orphans 判失败以便重排
- **并且** 断网期间排队中的 run 不漂移到其它机器，在重连宽限（默认 3 小时）内恢复

### Requirement: 每成员专属修复 agent

系统 MUST 在成员完成运行时登记时，自动为该成员创建/更新其名下专属修复 agent（Access=Only me、绑定该成员 runtime、instructions 含流水线说明）；root 另有平台 agent 绑定平台内置运行时。

#### Scenario: 登记即就绪
- **WHEN** 成员的运行时登记成功
- **THEN** 系统以该成员身份创建/更新其专属 agent 并绑定该 runtime
- **并且** 其他成员不可见、不可指派该 agent

#### Scenario: 成员触发走本机运行时
- **WHEN** 成员在其看板对一条技术债点击"派发到 multica"
- **THEN** 系统创建 issue 并指派给该成员自己的 agent
- **并且** 任务只被该成员的运行时认领；root 触发的任务可选择平台运行时

### Requirement: 运行时登记与令牌

系统 MUST 记录运行时登记（成员 ↔ multica runtime ↔ 机器 ↔ 本地 checkout 路径），并签发运行时令牌：签发时绑定成员与项目清单、存哈希、30 天轮换、成员可自助吊销。

#### Scenario: 登记与本地路径
- **WHEN** 运行时在成员机上完成安装并绑定账号
- **THEN** 系统登记该运行时及其与成员、机器、本地 checkout 路径的对应关系
- **并且** 本地路径与项目注册表的关联用于取证与翻译

#### Scenario: 令牌生命周期
- **WHEN** 运行时令牌到期、或成员选择吊销
- **THEN** 旧令牌立即失效，平台拒绝其请求
- **并且** 平台校验每个请求的令牌哈希与绑定关系（成员×项目清单），不匹配即拒

### Requirement: 同步对账器（收窄双向）

系统 MUST 维护技术债条目 ↔ multica issue 映射表；HiSi→multica 只发评论/写描述（请求带幂等键，重复派发不产生重复评论）；multica→HiSi 由专用服务账号 PAT 轮询（1–2 分钟周期）对账；系统 MUST NOT 主动修改 multica 的 issue 状态/负责人/标签。

#### Scenario: 派发与状态回显
- **WHEN** 看板把一条技术债派发到 multica
- **THEN** 系统创建 issue、记录映射，并把证据摘要写入描述/评论
- **并且** 对账器轮询到 issue 状态变化后更新看板显示（状态权威在 multica）

#### Scenario: 幂等防重与防环
- **WHEN** 同一派发请求因网络重试重复发送
- **THEN** 不产生重复评论
- **并且** 系统代发的评论带来源标记，对账回读时忽略自身内容，不形成循环

### Requirement: 契约测试与升级比对

系统 MUST 录制锁定版本（multica 0.14.1）对 register/heartbeat/claim/start/complete/fail 的真实响应为契约夹具，供离线测试；升级 multica 前 MUST 重录并 diff 比对。

#### Scenario: 离线契约测试
- **WHEN** 开发环境无 multica 可用
- **THEN** 协议客户端测试可对录制夹具运行并通过
- **并且** 未知字段被忽略、必需字段缺失时显式报警

#### Scenario: 升级比对
- **WHEN** 计划升级 multica
- **THEN** 先在预发环境重录契约响应并与锁定版本 diff
- **并且** 比对结果（含风险项）记录后再决定是否升级
