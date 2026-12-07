# 团队运行平台（v6.0）：multica 控制面 + HiSi 运行时

## Why

HiSi DevTool 目前是"单一 agent 工具"：账号只有全局两级、图谱与工作台以服务器本地路径为键、修复流水线跑在平台本机、MCP 靠"回环即信任"。要把它改造成团队级 AI-native 研发&运维平台——平台统一管理项目图谱、任务、技能、用量、统计与平台对接，团队成员的本地 agent 工具作为运行时接入、优先用客户端本地资源执行——照抄多 CLI 适配/运行时管理/会话/用量这层是重复造轮子。经 2026-12-07 四轮 grilling 拍板（见调研报告 §7）：**直接接入自托管 multica 作为控制面**，HiSi 保留公共图谱、日志分析、技术债看板与平台侧分析流，并新增 **HiSi 运行时**（成员本机虚拟 daemon，跑 SDD 修复流水线）；界面 **(a′) HiSi 大前端为壳、multica 管理页同站内嵌**。

## What Changes

1. **账号与项目注册表**：稳定 projectId + 项目成员/项目负责人角色 + 成员↔multica 账号绑定 + 运行时登记（成员↔runtime↔本地路径）；页面读收成登录可见；`/api/ram/**` 等排除路径收进 ADMIN 闸。
2. **对外只读 MCP 面**：内网可达、只读工具白名单、暂不验令牌、请求审计；act_* 5 工具挪到页面由管理员触发；平台内部回环 MCP 全量面不变（一个端点两个面）。
3. **路径翻译层**：MCP/API 边界 projectId+仓库相对路径 ↔ 平台规范路径；图谱内部路径键不动；边界点（规范化/编码/大小写/越权 projectId/缺路径）逐一有测试。
4. **HiSi 运行时**（新组件，成员本机 + 可选平台部署）：实现 multica daemon 协议最小面（9 个 HTTP 调用，provider=`hisi-devtool`），复用现有 SDD 流水线（证据→方案→人工门(issue 内回复)→Spec→任务→开发→测试→E2E→交付），进度/用量上报 multica；托盘常驻安装包；pi 复用 PiAgentInstaller 自检自愈。
5. **同步对账器**：技术债↔issue 映射表；HiSi→multica 只发评论/写描述（幂等键）；multica→HiSi 轮询对账（专用服务账号 PAT）；状态只在 multica 内部流转。
6. **界面**：HiSi 壳四块导航 + 内嵌 multica 区（保留品牌与导航）；运行详情页可深链；移动端 = multica App + HiSi 窄屏两页。
7. **内网适配**：合入 `feat/workbench-intranet-adapter` 骨架，接 CodeHub（GitLab-API 兼容则零代码）与 WeLink 通知。
8. **部署**：单机 compose（multica 自构建 `-tags oss`）+ HiSi jar + Neo4j + 同站反代；密钥全环境变量；建图/合入分析排队化。

## Capabilities

### New Capabilities

- `team-platform`: 账号绑定、项目注册表、项目负责人角色、运行时登记、登录可见的页面读、ADMIN 闸补全、对外只读 MCP 面与路径翻译层。
- `multica-bridge`: 虚拟 daemon 协议实现（注册/心跳/认领/开始/进度/结束/取消/租约）、每成员专属修复 agent 自动创建、同步对账器（映射表+幂等键+轮询）。
- `runtime-sdd`: 成员本机厚运行时（复用现执行面 ≈8,400 行）、SDD 流水线在运行时的执行与人工门、用量上报、安装与版本提醒。

### Modified Capabilities

- 现有 workbench 自动修复流程：入口由"平台侧自动修复"改为"派发到 multica issue"；运行详情页保留只读并支持深链；技术债看板保留（证据视角）。
- 现有 MCP 端点：对外面收窄为只读工具子集（act_* 移除），内部回环面不变。

## Impact

- **后端**：新增模块（运行时 core、multica 桥、同步对账、翻译层、项目注册表）；改造点 = 拦截器排除路径收闸、MCP 面拆分、SSE 短期票据、WS 接 JwtHandshakeInterceptor（已存在未接线）、建图/合入排队。
- **前端**：壳导航调整（四块 + 内嵌区）、登录页替换弹窗、运行详情深链页（V3 未落地项）、窄屏两页、技术债看板改"派发"入口；项目选择从 localStorage 改服务端会话。
- **部署与运维**：新增 multica（Postgres）与反代配置；密钥迁移到环境变量（jar 内 `application-local.yml` 必须移除）；multica 备份/恢复预案；升级前契约重录比对。
- **分支**：从开发分支族最新点切出 v6.0（先做 git 拓扑核对），合入 workbench-intranet-adapter 骨架。
- **数据**：新增 `debt_issue_map` 等表；图谱数据不动（路径键保留，翻译在边界）。
- **许可**：内部使用免费（保留 multica 品牌、不对外托管、文档声明"基于 Multica"）；对外开源只发集成代码、不捆绑 multica；交付《multica 许可风险清单》。
- **明确不做（v1）**：SSO、插件系统（FF_PLUGINS_V1 不开）、UI 级项目隔离完整化、运行时自更新通道、按人动态 MCP 令牌。
