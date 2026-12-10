# 团队原生平台（v7.0）：以 multica 为蓝本、Java/Spring 自研控制面

## Why

v6（接入自托管 multica 作控制面）在 `feature-v6` 上完成了团队底座（项目注册表、权限闸、排队、密钥出 jar、路径翻译、MCP 双面、act_* 页面化），但真正与 multica 绑定的部分（协议桥、同站内嵌、账号绑定）尚未开工。用户于 2026-12-10 拍板转向：**不再接入 multica，直接仿照 multica 源码，把核心诉求用 Java/Spring 在本地重写**——去掉 multica 带来的四个迁就（两套账号体系、无版本承诺的 daemon 协议、多 run 才能续接的人工门、外部部署与许可边界），并保留全部团队能力。v7 基于 v5 最后一版 `d22c5a6` 推进，与 v6 并行，M1/M2 里程碑各做一次效果对比，最终由用户裁决走向。

## What Changes

1. **基线**：从 `d22c5a6` 切 `feature-v7`，版本 7.0.0；精确合入 12 个 v6 加固提交（内网骨架、项目注册表、权限闸、排队、密钥出 jar、翻译层、MCP 双面、两处路由口径加固、治理 P0 三提交），`e0dfb43`/`5174365` 做文件级挑选；排除 multica 账号绑定与文档提交。
2. **自研协作域（team-core，新）**：邀请制账号、三角色、项目与成员、issue（状态/子任务/依赖/自定义属性/标签/优先级/证据字段）、评论与附件、@提及、列表/看板/表格视图（含保存视图）、技术债看板（issue 的筛选视图）、收件箱、WeLink/邮件推送、小队、协作文档、席位与配额、SSO、多工作区、移动端响应式、SQLite 开启 WAL 并全量导入现有 devtool.db。
3. **自研 Agent 运行时域（agent-runtime，新）**：agent 配置与技能、运行时注册与令牌、自有带版本任务协议（状态机照搬 multica 任务队列设计与其调校常量）、运行记录与转录、唤醒规则与定时自动化、插件、远程开发环境、CodeHub webhook 触发、用量看板、agent 操作 issue 的本地 MCP 工具（带本次运行身份）。
4. **HiSi 运行时（runtime-sdd）**：v6 规格的成员本机厚运行时设计在本协议上落地——SDD 流水线、人工门（照搬 multica 多 run 模型：评论触发新 run）、取证与只读 MCP、安装与版本提醒、平台内置运行时。
5. **集成（integrations，新）**：内网适配骨架里原生实现 CodeHub（GitLab 兼容客户端，先模拟件 E2E）、WeLink/邮件四类事件推送、MR webhook 联动。
6. **六种 CLI 适配**：pi、claude、codex、dsh、codearts、deveco；codearts/deveco/opencode 共用 OpenCode 家族事件协议适配器；dsh 对接上游 deepseek-ai/dsh 的 stdio JSONL（不依赖 multica bundle）。
7. **范围扩充（2026-12-10 追加拍板）**：原预留清单 11 项全部并入 v7.0——保存视图、邮件通知入 M1，定时自动化入 M2，移动端响应式/SSO/小队/协作文档/插件系统/计费席位/远程开发环境/多工作区 8 项入新增 M5；明细见 design.md §8。

## Capabilities

### New Capabilities

- `team-core`: 邀请制账号与角色、项目与成员、issue 全功能、评论附件、视图（含保存视图）与技术债看板、收件箱与通知（WeLink/邮件）、小队、协作文档、席位与配额、SSO、多工作区、移动端响应式、SQLite WAL 与旧库导入。
- `agent-runtime`: agent/技能/运行时管理、任务队列状态机与协议、运行转录、唤醒与定时自动化、插件、远程开发环境、webhook、用量、agent 的 issue MCP 工具。
- `runtime-sdd`: 成员本机厚运行时、SDD 流水线、人工门（多 run 模型）、取证、安装与版本提醒。
- `integrations`: CodeHub（GitLab 兼容）、WeLink 推送、MR webhook 联动。

### Modified Capabilities

- 现有工作台：技术债条目升级为 issue（带证据字段），看板 = 预设筛选视图；旧自动修复流水线随 runtime-sdd 收敛。
- 现有 MCP 端点：沿用 v6 双面（回环全量、内网只读白名单）；新增 agent 侧 issue 工具走运行时本机代理。

## Impact

- **分支与版本**：`feature-v7`（基线 `d22c5a6`）+ 12 个精确合入提交；版本 7.0.0；与 `feature-v6` 并行，互不合并。
- **数据**：现有 `devtool.db`（38 表，243 技术债、69 运行、656 会话、3.7 万事件）全量导入并映射；开启 WAL；附件走文件系统；预留关系库 provider 抽象。
- **架构**：v7 新代码放独立顶层包（如 `team.*`），只允许依赖旧代码稳定接口，反向禁止，用架构测试锁住；不引入 multica 依赖。
- **部署**：仅 Spring Boot + SQLite(+Neo4j 存量)；无 PostgreSQL、无 multica、无外域前端。
- **许可**：无 multica 组件、无衍生代码；文档注明"设计参考 Multica"；护栏见 design.md。
- **明确不做（v7.0）**：multica 组件与依赖、两套账号体系（原「移动端/邮件/SSO/插件/小队/协作文档/计费/远程环境」已随 2026-12-10 范围扩充并入 v7.0）。
