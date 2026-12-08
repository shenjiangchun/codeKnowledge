# team-platform Specification

## ADDED Requirements

### Requirement: 项目注册表与稳定项目标识

系统 MUST 提供项目注册表：每个项目有稳定 `projectId`（与服务器本地路径解耦）、`name`、`codehub_url`、`canonical_root`（平台侧 checkout 规范路径）、默认分支；项目成员关系记录成员与项目负责人（LEAD）。

#### Scenario: 创建项目并登记规范路径
- **WHEN** 管理员调用项目创建接口并给出 CodeHub 地址与平台侧规范路径
- **THEN** 系统生成稳定 `projectId`，此后任何成员重新登记/重命名路径均不影响该 ID
- **并且** 图谱查询与运行时取证一律以 `projectId` 关联项目，而非本地路径

#### Scenario: 项目负责人任命与审批入项目
- **WHEN** 全局超管或现任项目负责人任命一名成员为 LEAD，或审批一名成员的入项目申请
- **THEN** 该成员对本项目获得读/写/触发建图与修复/审批成员的权限
- **并且** 非本项目成员查询该项目图谱时被拒绝（不落到图查询）

### Requirement: 账号绑定与按读写语义分级访问

系统 MUST 支持成员将其 multica 账号与 HiSi 账号一次性绑定（提交 multica PAT 核验身份），并 MUST 按**读写语义（而非 GET/POST HTTP 方法）**划分接口鉴权边界（2026-12-08 用户拍板修订）：纯读类业务接口（普通业务 GET 及严格纯读 POST 查询/检索/Diff 预览/模板渲染）匿名免登录可达；依赖登录身份或系统配置的只读接口（`/api/team/**`、`/api/settings/**`）要求登录（未登录 401）；敏感管理读（`/api/users/**`）、带写副作用的 GET（保存快照 `persist!=false`、会执行 `git fetch` 的 `/api/git/commits`）与所有写操作要求登录且 ADMIN 角色（未登录 401，非管理员 403）。

#### Scenario: 绑定 multica 账号
- **WHEN** 成员用 multica PAT 调用绑定接口
- **THEN** 系统向 multica 核验该 PAT 属主并记录绑定关系（PAT 不落库明文）
- **并且** 该成员此后以 HiSi 登录态操作时，其运行时登记/同步行为与该 multica 身份关联

#### Scenario: 纯读业务接口匿名可达、受保护接口未登录被拒
- **WHEN** 未携带 JWT 的请求访问纯读类业务 GET 或严格纯读 POST（如 `/api/v2/knowledge-graph/projects`、`POST /api/vector-search/v2`、`POST /api/log/query`、`POST /api/merge-analysis/diff`、`GET /api/architecture-diagnosis/report?persist=false`）
- **THEN** 请求被放行（不返回 401/403）
- **WHEN** 未携带有效 JWT 的请求访问 `/api/team/**`、`/api/settings/**`、`/api/users/**`、带写副作用 GET（如 `GET /api/architecture-diagnosis/report?persist=true`、`GET /api/git/commits`）或任何写接口
- **THEN** 返回 401（其中敏感管理读、带写副作用 GET 与写接口对普通成员返回 403）

### Requirement: 写操作一律经平台页面与 ADMIN 闸

系统 MUST 保证所有写操作（建图、触发修复、配置、RAM 分析发起/继续/确认）只存在于平台页面路径，且经 JWT + 角色闸校验；MCP 不含任何写工具。

#### Scenario: 成员无法写
- **WHEN** MEMBER 角色的成员直接调用任何写接口（含此前排除的 `/api/ram/**`、`/api/search/**`、`/api/vector-search/**`）
- **THEN** 返回 403
- **并且** 平台页面按角色隐藏相应操作入口

#### Scenario: WebSocket 与 SSE 鉴权
- **WHEN** 客户端建立 WebSocket 连接但不携带有效令牌，或使用已用过的 SSE 一次性票据
- **THEN** 连接被拒绝（WS 401/拒连，SSE 票据无效）

### Requirement: 对外只读 MCP 面

系统 MUST 将 `/mcp` 端点改造为按来源分流的两个面：回环来源保持全量工具（平台内部分析流不变）；内网来源只暴露只读工具白名单（Kg 查询/日志查询/诊断查询等），不含 act_* 及任何写效果工具；内网面不验用户令牌但记录审计日志。

#### Scenario: 内网只读面
- **WHEN** 内网来源的 MCP 客户端列出工具
- **THEN** 只返回只读白名单内的工具
- **并且** act_* 等动作工具不可见、不可调用

#### Scenario: 回环全量面不受影响
- **WHEN** 平台内部分析流从回环地址调用 `/mcp`
- **THEN** 全量分析与观测工具（不含已整体下线的 `act_*`）可用，无用户令牌透传管道

### Requirement: 路径翻译层

系统 MUST 在 MCP/API 边界提供 projectId + 仓库相对路径 ↔ 平台规范路径的双向翻译，图谱内部路径键保持不动；翻译前 MUST 完成 projectId 可见性校验与路径规范化。

#### Scenario: 相对路径查询与回译
- **WHEN** 运行时以 `(projectId, "src/main/java/Foo.java")` 查询图谱
- **THEN** 系统校验该运行时所属成员对该项目可及后，翻译为规范路径执行查询
- **并且** 返回结果中的路径以仓库相对形式回译

#### Scenario: 越权与恶意路径拒绝
- **WHEN** 请求携带成员不可及的 projectId，或路径含 `..` 或绝对路径
- **THEN** 系统在入口拒绝该请求（不落到图查询）
- **并且** 大小写变体、反斜杠与重复斜杠变体在归一化与目录折叠后指向同一节点（同一文件不产生两个键）

#### Scenario: 图谱缺失路径
- **WHEN** 翻译后的规范路径在图谱中不存在
- **THEN** 返回"未收录"结果，不猜测、不报错

### Requirement: 建图与合入分析排队化

系统 MUST 将建图与合入分析触发改为单飞队列：同一时刻只执行一个，后续请求排队并返回位置。

#### Scenario: 并发触发排队
- **WHEN** 多个触发请求同时到达
- **THEN** 系统只执行一个，其余进入队列并获得排队位置
- **并且** 前一个完成后自动启动下一个

### Requirement: 同源内嵌拓扑（a′ 硬约束）

multica 前端与 HiSi 壳 MUST 部署为**同一源**（同 scheme + host + port，按路径前缀区分），登录 MUST 发生在同一源；系统 MUST NOT 采用"同主机不同端口"的跨端口 iframe 拓扑。

#### Scenario: 同源路径内嵌
- **WHEN** 浏览器打开 HiSi 壳并进入内嵌的 multica 区（runtime/agent/issue 页）
- **THEN** 内嵌页与壳同源（同 scheme+host+port），multica 会话 cookie（SameSite=Strict）正常落盘与回传
- **并且** 登录、浏览、操作全程无 CSP/frame 阻断

#### Scenario: 跨端口拓扑被拒绝
- **WHEN** 有人提议以"同主机不同端口"的方式 iframe 内嵌 multica
- **THEN** 该方案被拒绝（实证：跨端口 iframe 属第三方上下文，登录 Set-Cookie 不落盘，verify 成功后会话仍不可用）

### Requirement: 内网平台接入抽象层

系统 MUST 以内网适配抽象层承载 CodeHub/WeLink/内网 SMTP 等内网平台对接：与具体内网平台绑定的交互（CodeHub GitLab API 探测、仓库浏览、MR 状态回写；WeLink 消息发送；SMTP 发送）为**抽象类的抽象方法**，等待内网实现；内网交互相关的确定性逻辑（对账触发与事件映射、幂等键与防环、重试与超时、审计、失败兜底、配置校验）MUST 在**抽象类的方法实现**中完成，与平台实现解耦。

#### Scenario: 本地模拟件走通全链
- **WHEN** 内网资源不可用
- **THEN** 系统以模拟件（fake SMTP 服务、假 CodeHub API、模拟推送通道）在本地验证全链
- **并且** 确定性逻辑（幂等/重试/审计/兜底/配置校验）已由基类方法实现的单元测试覆盖

#### Scenario: 内网实现类切换
- **WHEN** 内网资源到位
- **THEN** 以同一套基类契约新增实现类完成真实对接，不改动基类
- **并且** 真实联调（SMTP 注册登录审批、CodeHub 探测与 MR 回写、WeLink 群推送）在终审前完成
