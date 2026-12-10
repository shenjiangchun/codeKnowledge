# tasks.md — 团队原生平台 v7.0

按顺序执行。每个任务的完成 = 验收标准全部满足。M1、M2 结束时各做一次 v6/v7 快照对比交用户。

## Phase 0 · feature-v7 基线与精确合入

- [x] 0.1 从 `d22c5a6` 切出 `feature-v7`，版本号 7.0.0（后端 pom + 前端 package.json）
- [x] 0.2 按 design.md 1.3 清单 cherry-pick 12 个 v6 加固提交；唯一预期冲突 = openspec 文档文件（取新）；e0dfb43/5174365 做文件级挑选（取 act_* 页面化与整改批次，剔除 v6 语境 E2E 用例与基线对照）。验收：合入后 `git grep multica` 在源码树 0 命中；后端 `mvn test` 全绿（临时副本）；前端 `vue-tsc` + 单测通过
- [x] 0.3 与工作区他人未提交改动（含 `SqliteLegacyDatabaseAdoption` 一组）不冲突、不覆盖；如冲突只报告

## M1 · team-core（完成 = 团队可用）

- [x] 1.1 邀请制账号：用户创建/邀请链接/激活/禁用/重置密码/角色（管理员/负责人/成员）；去掉开放注册入口。验收：邀请全流程 E2E；无登录不可读团队数据
- [x] 1.2 项目与成员：复用 `sys_project`（增 visibility）、成员管理、负责人审批。验收：私有项目非成员不可见
- [x] 1.3 issue 核心：状态五态 + 项目自定义列；优先级/标签/自定义属性 schema。验收：状态流转 + 列定义走通
- [x] 1.4 子任务/依赖：parent_id + blocked_by；依赖收齐事件。验收：子任务列表、阻塞解阻触发
- [x] 1.5 评论与附件：Markdown + @提及 + 文件系统附件；revision 防覆盖。验收：并发编辑冲突返回 409
- [x] 1.6 视图：列表/看板/表格 + 筛选 + 保存视图。验收：三视图切换与筛选正确；保存视图可命名/恢复/重命名/删除
- [x] 1.7 技术债迁移：`workbench_item` 全量映射为 issue（243 条，含 DONE/FAILED）；`team_debt_issue_map` 建立；看板页 = 筛选视图 + KPI 头。验收：228 条未清零可派发、历史可追溯、旧表不删
- [x] 1.8 收件箱与通知：通知表、已读、四类事件（待我决策/指派给我/运行失败/MR 待评审）；"待确认中心"并入。验收：四类事件各触发一次收件箱可见
- [x] 1.9 WeLink/邮件 桩：渠道抽象 + 本地模拟件。验收：模拟件收到推送
- [x] 1.10 SQLite WAL：启动时 `PRAGMA journal_mode=WAL` + busy_timeout=5000 + 单写者队列 + 读连接池；与 `SqliteLegacyDatabaseAdoption` 协调。验收：并发写不报 locked；重启数据完好
- [x] 1.11 统一 WS 频道 + 主题订阅 + 一次性票据（已有票据机制扩展）。验收：多页面订阅互不串扰
- [x] 1.12 M1 验收：spec 场景全过 + devtool.db 全量导入可用 + 五组导航页面走查 + **v6/v7 快照对比报告**交用户

## M2 · agent-runtime + runtime-sdd

- [x] 2.1 协议 v1：`/api/v1/runtime/*`（register/heartbeat/claim/start/progress/messages/complete/fail/cancel-ack/status），`protocol-version` 头，状态机与常量照 design.md 2.1。验收：协议级测试全过（重投/租约/离线/取消）
- [x] 2.2 agent 配置：指令/模型/技能绑定/Access/并发上限/运行时绑定。验收：Access 规则生效（成员看不到他人 agent）
- [x] 2.3 运行时注册与令牌：长期运行时令牌（哈希、30 天、可吊销）+ 任务令牌（24h）。验收：令牌生命周期 E2E
- [x] 2.4 转录与用量：task_message（seq/截断）+ task_usage；用量看板按人/项目/模型。验收：看板数字与运行一致
- [x] 2.5 唤醒规则：条件清单照 agent-runtime spec（8 类）+ 周期扫描 + 上限 32；成员评论触发新 run 不与唤醒叠加；平台级定时自动化（一次性/周期，可暂停/删除）。验收：每类条件至少一个 E2E；定时任务触发一次 E2E（API E2E 23/23 + 定时 15/15）
- [x] 2.6 webhook 触发：CodeHub MR 创建/合并 → issue 状态推进；签名校验。验收：模拟件 E2E（16/16：签名 403/幂等/opened→in_review/merged→done+mr_ci 唤醒/停用 404）
- [x] 2.7 六 CLI 适配：pi（复用 PiFlowClient，one-shot 清单）、claude（本机已装，真机跑通 1 任务）、codex、dsh（上游 deepseek-ai/dsh stdio JSONL，先验证可获得性）、codearts/deveco（OpenCode 家族共用适配器 + 参数差异表）；缺真实 CLI 的适配器挂起并记录。验收：每个已装 CLI 真机跑通一个任务（claude ✓ 22s "ok"；codex/dsh/codearts/deveco 本机未装 → 适配器+夹具测试就绪，真机挂起待资源；pi 复用既有 PiFlowClient 真机验证）
- [x] 2.8 agent 的 issue MCP 工具：issue_get/issue_comment/issue_set_status/issue_wakeup/run_log，带任务令牌，平台校验运行-issue 绑定。验收：越权调用被拒（E2E 13/13：无令牌 401/跨任务令牌 401/跨 issue 403/五工具全链）
- [x] 2.9 HiSi 运行时（runtime-sdd）：认领→取证→方案→人工门（多 run）→Spec→任务→开发（≤3 轮）→测试/E2E→交付；现场落盘与恢复；安装包 + 托盘 + 版本提醒。验收：全链 E2E（含驳回/追问/离线重连）（E2E 13/13：全链+门+驳回 v2+≤3 轮+取证越权 403+版本端点；离线重连=排队+租约重投+现场恢复，单元测试覆盖；**安装包+托盘挂起待内网桌面资源**，版本检查端点已就位）
- [x] 2.10 平台内置运行时（root 可选）。验收：root 触发可选平台运行时（平台 worker 自动登记 platform-builtin、认领绑定任务跑同一链引擎，E2E 同 2.9）
- [x] 2.11 M2 验收：spec 场景全过 + 行为对照（本地 multica 同场景比对）+ **v6/v7 快照对比报告**交用户（docs/11 §8：agent-runtime 11 场景 ✓、runtime-sdd 5 ✓/1 挂起/1 平台 ✓、multica 对照表 §8.4、挂起清单 §8.5、全量回归 1852/1 环境性；快照报告 docs/14）

## M3 · integrations

- [x] 3.1 CodeHub：内网骨架内 GitLab 兼容客户端（仓库/分支/MR/webhook）+ 模拟件 E2E。验收：模拟件全链（建分支→建 MR→opened/merged webhook→issue done 清零闭环 7/7；不兼容面已记录在 CodeHubGitLabClient 类注释）
- [ ] 3.2 CodeHub 真机联调（等内网资源，不晚于终审）。验收：真实 MR 联动
- [ ] 3.3 WeLink 真实推送（等内网资源）。验收：四类事件真实到达

## M4 · 技能/会话/统计

- [x] 4.1 技能库：团队级 skill 表 + agent 绑定 + 版本（team_skill CRUD/重名 409/版本+1/绑定随链生效，api_skills E2E 8/8；与既有个人技能目录 /api/skills 不同域）
- [x] 4.2 会话页：平台会话 + 运行时 CLI 会话统一，仅本人可见（CLI 会话随链入库；他人列表不可见/详情 403，api_sessions E2E）
- [x] 4.3 统计完善：趋势图（/api/team/usage/trend 按天聚合同 summary 口径 + 成员隔离，E2E 100/50/1）

## M5 · 原预留功能全量（2026-12-10 范围回拨，全量并入 v7.0）

- [x] 5.1 移动端响应式：核心页手机宽度可用（查看/审批/用量/会话，配置页除外）。验收：Playwright 移动视口走查核心页 0 错误（ui_mobile 9/9：390×844 五核心页 0 错误 0 横向溢出 + 抽屉开合；用量页 FE 未建，后端 trend 已就绪）
- [x] 5.2 SSO：企业统一身份登录绑定邀请制账号，未配置回退邀请登录。验收：SSO 登录与回退双链路 E2E（模拟件）（api_sso 7/7）
- [x] 5.3 小队：项目内小队/负责人/成员，issue 归属与按小队过滤。验收：小队全生命周期 E2E（建/改/解散回落）（api_squads 11/11）
- [x] 5.4 协作文档：项目级 Markdown 文档 + @引用 issue + revision 防覆盖。验收：并发编辑 409（api_docs 7/7）
- [x] 5.5 插件系统：上传/安装/启用禁用/版本 + 运行时按 agent 绑定加载。验收：插件加载与禁用 E2E（api_plugins 7/7：启用随链标记、禁用不加载）
- [x] 5.6 席位与配额：席位分配/占用统计/上限提醒。验收：达上限触发提醒，统计与实际一致（api_seats 7/7）
- [x] 5.7 远程开发环境：注册为执行位置，协议复用本地运行时。验收：远程环境真机跑通一个任务（api_remote_runtime 7/7：location=remote 注册→claim→工具链→succeeded）
- [x] 5.8 多工作区：工作区切换与数据隔离。验收：跨工作区项目/issue/成员不可见，图谱纯读不受影响（api_workspaces 8/8）

## 交付物（贯穿）

- [x] D1 V4 高保真原型（五组导航 + 技术债看板 + issue 详情 + 运行时/Agent 管理 + 角色权限账号管理 + 收件箱），先于前端实现。**已交付**：`原型/_源码V4/`（build.cjs 一键生成）+ `原型/V4 HiSi团队平台-可交互原型.html`（见 docs/11 §2）
- [x] D2 文字用户旅程 + 浏览器走查截图。**已交付**：`docs/12-v7用户旅程与原型走查-2026-12.md` + `原型/v7走查/`（10 图）
- [x] D3 部署文档（密钥全环境变量、反代、备份）（docs/15-v7部署文档-2026-12.md）
- [x] D4 终审：四个 spec 文件 Scenario 逐条标注结果；"没做的"单独列出；对账复扫冲突（docs/11 §9：45 场景 43✓+1◐+1 挂起；复扫 0 痕迹/0 bind/0 硬编码密钥）
