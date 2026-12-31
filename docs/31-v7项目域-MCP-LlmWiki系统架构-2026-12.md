# v7 项目域重构与 MCP / LlmWiki 系统架构

> 日期：2026-12-31　　状态：架构规划（待拍板后分期实施）　　基线：feature-v7 `eb8da335` / `24ba8482`
>
> 本文回答四件事：① 当前数据结构是不是「项目 → 团队」；② 目标系统架构（4+1 视图 + 数据架构）；③ 平台 MCP 自动接入（免登录网页、自动获取部署链接、生成提示词）；④ 项目级 LlmWiki（MCP 渐进式披露 + 作用于部署机运行时）。第 7 节附分期路线，第 8 节是待拍板清单。

## 0. 结论摘要（先看这里）

1. **当前不是「项目 → 团队」的单根模型，而是三张皮并存**：
   - `sys_project`（团队项目）：成员、小队、文档、Issue、标签、Webhook 已带 `project_id`，仓库多对多 `sys_project_repository`；
   - 「分析项目」根本不是表，而是 `projectPath` 字符串：KG 任务、调度、术语库、APM、日志配置、架构诊断快照、工作台技术债、RAM/合入分析都按路径字符串存，和 `sys_project` 只靠 `canonical_root` 字符串暗合，**没有外键**；
   - 智能体 `team_agent`、运行时 `team_runtime`、技能、插件、席位、通知是**平台级**（没有项目归属），所以「部署机运行时」「项目智能体」无法按项目隔离；前端还需要顶栏「分析项目」选择器 + 左上「团队项目」切换两套项目概念（帮助弹窗里专门解释区别）。
2. **目标：单一顶层聚合 `Project`（项目）**，其下统一挂载：团队/成员、Git 仓库（多仓）、协作域（Issue/小队/文档/收件箱/智能体/任务/Webhook）、技术债、项目洞察（代码图谱/架构诊断/现状/需求/合入/日志/APM）、**LlmWiki**、**部署机与运行时（项目级绑定）**、**MCP 令牌与审计**。`分析项目` 页签整体迁入**管理后台 → 项目与仓库**（仅管理员可见）；顶栏不再选「分析项目」，改为**当前项目上下文**，全站页面隐式使用它。
3. **MCP 用户面**：保留现有 `/mcp`（Streamable HTTP，57 工具，回环=全量面、内网=只读面），**新增个人访问令牌（PAT）用户面**：`Authorization: Bearer hisi_pat_…` → 服务端按令牌属主身份与项目范围执行，**不依赖网页登录态**即可使用平台全部能力（受角色权限约束，逐次写审计）。新增公开发现端点 `/.well-known/hisi-mcp.json` 与 `GET /api/mcp/connect-info`（自动解析当前环境对外地址，生成可粘贴提示词 + 各客户端配置片段），前端「MCP 接入」页一键复制提示词，交给 Claude Code / Cursor / Codex / pi 即可自动连接。
4. **项目级 LlmWiki**：每项目一本 wiki，带版本号（rev）快照与来源锚点（file:line / KG 节点 / issue / 诊断快照）；对外以 MCP `wiki_index → wiki_search → wiki_outline → wiki_read`（+ `wiki_related` / `wiki_status`）做**渐进式披露**（典型问答 ≈ 3–4k tokens，而非整本 ~80k）；发布后**部署机运行时**按心跳回包里的 `wikiRevision` 增量同步本地快照，离线也能用本地 wiki 工具；任务提示词自动注入项目 brief + wiki 提示。
5. **原型**：`原型/V5 HiSi项目平台-可交互原型.html`（源码 `原型/_源码V5/`，走查截图 `原型/V5走查/`），已覆盖新导航、项目总览、LlmWiki 浏览/管理、MCP 接入、运行时与部署、管理后台「项目与仓库」及项目切换（26 个菜单项全走查 0 报错）。

---

## 1. 现状核查：当前是不是「项目 → 团队」？

### 1.1 现有数据结构盘点（以 `SQLiteSchemaInitializer` / `WorkbenchSchemaInitializer` 为准）

| 域 | 现有表 / 键 | 作用域键 | 问题 |
|---|---|---|---|
| 团队项目 | `sys_project(id TEXT PK, name, codehub_url, canonical_root, git_branch_default, visibility, workspace_id, created_by, created_at, updated_at)` | 项目 id | 没有稳定对外标识（slug/key）；`name` 既可读又当标识用 |
| 团队成员 | `sys_project_member(project_id, user_id, role, status)` | `project_id` | 已项目化；但管理员是全局角色（可接受） |
| Git 仓库 | `sys_project_repository(project_id, repository_key, canonical_root, is_primary, …)`（多仓权威来源）；`remote_project(name, git_url, local_path, clone_status, …)` | 仓库表挂项目；`remote_project` 无 project_id | 远端克隆源游离在项目外，只能靠路径认领 |
| 协作域 | `team_issue / team_label / team_column_def / team_squad / team_doc / team_webhook` 带 `project_id`；`team_notification / team_task / team_task_message / team_saved_view / team_project_request` 部分无项目键 | 多数 `project_id` | 基本已项目化；通知/任务查询靠 issue 反查 |
| 智能体 | `team_agent(owner, name, instructions, model, skills, access=OWNER\|PROJECT\|TEAM, runtime_id, max_concurrent, plugins)` | **无 project_id** | `PROJECT` 语义是「owner 所在项目的已批准成员可见」，不是绑定到某个项目；无法表达「项目专属智能体」 |
| 运行时 | `team_runtime(owner, name, version, token_hash, status, last_seen_at, location=local\|remote\|platform, token_expires_at)` | **无 project_id** | 成员机/部署机不挂项目；无法做「项目部署机」与「项目 wiki 同步」 |
| 技术债 | 三份表示并存：`workbench_item(item_key, source, project_path, …)`（路径键）↔ `team_debt_issue_map(debt_id, issue_id, project_path)` ↔ `team_issue(type=debt, project_id)` | 路径 + 项目双轨 | 迁移映射表按路径；同一债在两套键之间靠映射表对齐 |
| 项目洞察 / 分析 | **无项目表**：`generation_task.project_path`、`kg_schedule.project_path`、`glossary_term.project_path`、`apm_session.project_path`、`apm_test_case.project_path`、`app_log_config.project_path`、`architecture_diagnosis_snapshot.scope`、RAM 会话/报告 `projectPaths`、合入分析按路径；`project_group(project_paths)` / `project_name_group(project_names)` 按路径分组；前端顶栏「分析项目」= localStorage `hisi-selected-projects` + `SELECTED_PROJECT` 配置 | **路径字符串（全局）** | 与 `sys_project` 无外键；项目成员进分析页要再选一次「分析项目」；管理员在 `/project`（3134 行的大页）里统一管扫描/克隆/分组/建图/向量/术语/排除项 |
| LlmWiki | 不存在 | — | 新增 |
| MCP | 进程内 Spring AI MCP Server：`/mcp`（全量面）、内部只读端点（`McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT`）；`McpEndpointFilter` 按来源三态裁决：回环=全量、内网 CIDR=只读白名单（不验令牌）、其余 403；57 个 `@McpTool`（`kg_*` 25、`log_*` 4、`apm_*` 6、`ma_*` 3、`plan_*` 3、`subagent_*` 4、`ssh_*` 3、`browser_*` 7） | 平台级 | 无用户身份/无令牌/无项目作用域/无接入指引；用户侧（非回环、非内网）根本连不上 |
| 分组 | `team_workspace(id, name)` + `sys_project.workspace_id` | 平台分组 | 可继续作为「项目集合/授权分组」 |

### 1.2 结论

- **协作域**已经是 `项目 → 团队/Issue/文档/小队`；
- **分析域**是 `路径字符串 → 全局`，和项目只靠路径字符串对上；
- **智能体 / 运行时 / 技能 / 插件 / 调度 / 通知** 是平台级，没有项目归属；
- 前端因此维护两套项目概念（团队项目切换 vs 分析项目选择），帮助文档被迫解释「团队项目 vs 分析项目」；
- 「部署机运行时」在当前模型里没有落脚点（`team_runtime` 不挂项目）。

→ 需要一次**项目域收敛**：`Project` 作为唯一顶层聚合，所有域带 `project_id`（分析域加 `repository_key` 定位到具体仓库），路径字段保留作兼容/物理定位。

---

## 2. 目标领域模型与数据架构

### 2.1 领域模型（概念 ER）

```mermaid
erDiagram
    WORKSPACE ||--o{ PROJECT : "归组（可选）"
    PROJECT ||--o{ PROJECT_MEMBER : "团队"
    SYS_USER ||--o{ PROJECT_MEMBER : "加入"
    PROJECT ||--o{ PROJECT_REPOSITORY : "Git 仓库（多仓）"
    PROJECT_REPOSITORY ||--o{ ANALYSIS_SCOPE : "分析范围"
    PROJECT ||--o{ TEAM_ISSUE : "协作域"
    PROJECT ||--o{ TEAM_SQUAD : "小队"
    PROJECT ||--o{ TEAM_DOC : "文档"
    PROJECT ||--o{ TEAM_AGENT : "项目智能体（可空=平台级）"
    PROJECT ||--o{ PROJECT_RUNTIME : "运行时绑定（dev/deploy）"
    TEAM_RUNTIME ||--o{ PROJECT_RUNTIME : "被项目绑定"
    PROJECT ||--|| LLM_WIKI : "项目级知识库"
    LLM_WIKI ||--o{ WIKI_PAGE : "页面"
    LLM_WIKI ||--o{ WIKI_REVISION : "版本快照"
    WIKI_PAGE ||--o{ WIKI_SOURCE : "来源锚点"
    PROJECT ||--o{ PROJECT_RUNTIME_SYNC : "部署机 wiki 同步态"
    PROJECT ||--o{ DEBT_ITEM : "技术债"
    PROJECT ||--o{ INSIGHT_REPORT : "洞察/诊断/分析报告"
    SYS_USER ||--o{ MCP_TOKEN : "个人访问令牌"
    MCP_TOKEN ||--o{ MCP_AUDIT : "调用审计"
    PROJECT ||--o{ MCP_TOKEN : "项目范围令牌（可选）"
```

### 2.2 作用域矩阵（目标）

| 实体 | 归属 | 作用域键 | 说明 |
|---|---|---|---|
| 项目 `sys_project` | 顶层聚合 | `id`（+新增 `project_key` slug，对外/MCP 用） | 所有域挂在它下面 |
| 成员 `sys_project_member` | 项目 | `project_id` | 保留 LEAD/MEMBER；全局 ADMIN 仍是平台角色 |
| 仓库 `sys_project_repository` | 项目 | `project_id` + `repository_key` | 多仓；`remote_project` 的凭据/克隆配置合并或引用（`credential_ref`） |
| 协作（Issue/小队/文档/标签/Webhook/通知） | 项目 | `project_id`（已有；通知补 `project_id`） | 已有结构保留 |
| 智能体 `team_agent` | 平台库 + 项目绑定 | 新增 `project_id`（NULL=平台级） | `access`：`OWNER` 个人 / `PROJECT` 绑定项目成员 / `TEAM` 平台共享；`PROJECT` 必须有 `project_id` |
| 运行时 `team_runtime` | 宿主注册表 | 无（宿主级） | 通过 `project_runtime` 与项目多对多绑定（role=dev/deploy，wiki_sync） |
| 项目运行时 `project_runtime`（新） | 项目 | `project_id, runtime_id, role, wiki_sync_enabled, health_url, deploy_dir` | 「部署机运行时」= `role=deploy` 的绑定行 |
| 技术债 | 项目 | `project_id`（+ `repository_key`、`source_ref`） | `team_issue(type=debt)` 为权威；`workbench_item` / `team_debt_issue_map` 变为迁移/兼容视图 |
| 项目洞察 / 分析 | 项目 × 仓库 | 给既有路径表补 `project_id` + `repository_key` | 路径列保留（兼容旧接口与物理定位） |
| LlmWiki | 项目（1:1） | `project_id` | `llm_wiki` → `wiki_page` → `wiki_revision` / `wiki_source` / FTS / 同步态 |
| MCP 令牌 | 用户（可限项目） | `user_id`（+ `project_id` 可选） | PAT 携带属主身份与范围，调用时校验项目成员/角色 |
| 分组 `team_workspace` | 平台 | `workspace_id` | 作为项目的可选归组 |

**「项目 → 团队」的语义定为**：1 个项目 = 1 个团队（成员表 + 角色 LEAD/MEMBER），小队是项目内分组；如未来要一个项目多团队，用 `team_group` 扩展，不在本轮做。

### 2.3 目标数据模型（新表 / 改造表 DDL 草案）

> 约定：SQLite + `SQLiteSchemaInitializer` 幂等建表/`addColumnIfAbsent`；所有新表带 `created_at/updated_at`（epoch 秒）；删除项目统一 `ON DELETE CASCADE`（SQLite 需打开 `foreign_keys`，现配置已开）。

**A. 项目与仓库**

```sql
-- 现有表增补
ALTER TABLE sys_project ADD COLUMN project_key TEXT;         -- 稳定 slug：hiapm-order（MCP/API/URL 用；唯一索引，迁移时从 name/目录名回填）
ALTER TABLE sys_project ADD COLUMN description TEXT;
ALTER TABLE sys_project ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE';  -- ACTIVE | ARCHIVED
CREATE UNIQUE INDEX IF NOT EXISTS ux_sys_project_key ON sys_project(project_key);

ALTER TABLE sys_project_repository ADD COLUMN source TEXT DEFAULT 'scanned';   -- scanned | remote | codehub | manual
ALTER TABLE sys_project_repository ADD COLUMN git_url TEXT;
ALTER TABLE sys_project_repository ADD COLUMN credential_ref TEXT;            -- 指向凭证配置（remote_project 或新 repo_credential，不存明文）
ALTER TABLE sys_project_repository ADD COLUMN wiki_enabled INTEGER NOT NULL DEFAULT 1;
ALTER TABLE sys_project_repository ADD COLUMN analysis_enabled INTEGER NOT NULL DEFAULT 1;

-- 项目 ↔ 运行时绑定（部署机/成员机）
CREATE TABLE IF NOT EXISTS sys_project_runtime (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id        TEXT NOT NULL REFERENCES sys_project(id) ON DELETE CASCADE,
    runtime_id        INTEGER NOT NULL REFERENCES team_runtime(id) ON DELETE CASCADE,
    role              TEXT NOT NULL DEFAULT 'dev',   -- dev（成员开发机）| deploy（项目部署机）
    wiki_sync_enabled INTEGER NOT NULL DEFAULT 1,
    deploy_dir        TEXT,                          -- 部署机上的项目目录（runbook/排障用）
    health_url        TEXT,
    note              TEXT,
    created_by        TEXT,
    created_at        INTEGER DEFAULT (strftime('%s','now')),
    UNIQUE (project_id, runtime_id)
);

-- 智能体项目绑定
ALTER TABLE team_agent ADD COLUMN project_id TEXT;   -- NULL + access=TEAM 即平台共享；access=PROJECT 时必填
ALTER TABLE team_agent ADD COLUMN description TEXT;
```

**B. 分析域项目化（路径键 + 项目键双写，迁移期兼容）**

```sql
-- 以下表统一补两列（示例省略重复语句）：project_id（TEXT）、repository_key（TEXT，可空=整项目范围）
--   generation_task, kg_schedule, glossary_term, apm_session, apm_test_case,
--   app_log_config, architecture_diagnosis_snapshot（scope 保留）, workbench_item, team_debt_issue_map
-- 回填规则：canonical_root / project_path 前缀匹配 sys_project_repository.canonical_root（最长前缀优先，统一斜杠与大小写）；
--          未匹配的遗留路径写入 project_id = NULL（管理员在「项目与仓库」页认领）。
-- 读取规则（过渡期）：WHERE project_id = ? OR (project_id IS NULL AND repository_key/path IN (该项目的仓库路径集合))
```

**C. LlmWiki**

```sql
CREATE TABLE IF NOT EXISTS llm_wiki (
    id             TEXT PRIMARY KEY,                  -- 与 project_id 同值（1:1，简化）
    project_id     TEXT NOT NULL UNIQUE REFERENCES sys_project(id) ON DELETE CASCADE,
    current_revision INTEGER NOT NULL DEFAULT 0,      -- 已发布 rev；0=尚未发布
    draft_revision   INTEGER,                         -- 正在生成/审核的 rev
    status         TEXT NOT NULL DEFAULT 'EMPTY',     -- EMPTY | GENERATING | DRAFT | PUBLISHED | STALE | FAILED
    generator_version TEXT,
    source_state   TEXT,                              -- JSON：{kgRevision, codeCommit, archSnapshotId, generatedAt}
    updated_at     INTEGER DEFAULT (strftime('%s','now'))
);

CREATE TABLE IF NOT EXISTS llm_wiki_page (
    id             TEXT NOT NULL,                     -- 跨 rev 稳定 id：overview / arch-overview / module-order-core …
    wiki_id        TEXT NOT NULL REFERENCES llm_wiki(id) ON DELETE CASCADE,
    parent_id      TEXT,
    slug           TEXT NOT NULL,
    title          TEXT NOT NULL,
    kind           TEXT NOT NULL,                     -- overview|architecture|module|callchain|domain|api|runbook|debt|changelog|custom
    summary        TEXT,                              -- 1–2 句；wiki_index / search 用
    content_md     TEXT NOT NULL,
    headings_json  TEXT NOT NULL,                     -- [{anchor,title,level,tokens,summary}]
    token_count    INTEGER NOT NULL DEFAULT 0,
    sources_json   TEXT NOT NULL DEFAULT '[]',        -- [{type:file|kg|diagnosis|issue|log|manual, ref, line?}]
    revision       INTEGER NOT NULL,
    status         TEXT NOT NULL DEFAULT 'PUBLISHED', -- DRAFT|IN_REVIEW|PUBLISHED|STALE|ARCHIVED
    content_hash   TEXT NOT NULL,
    sort_order     INTEGER DEFAULT 0,
    updated_by     TEXT,
    updated_at     INTEGER DEFAULT (strftime('%s','now')),
    PRIMARY KEY (wiki_id, id),
    UNIQUE (wiki_id, slug)
);

CREATE TABLE IF NOT EXISTS llm_wiki_revision (
    wiki_id        TEXT NOT NULL,
    revision       INTEGER NOT NULL,
    note           TEXT,
    manifest_json  TEXT NOT NULL,                     -- {pageId: {hash, title, summary, tokenCount, status}}
    published_by   TEXT,
    published_at   INTEGER DEFAULT (strftime('%s','now')),
    PRIMARY KEY (wiki_id, revision)
);

-- 章节级全文检索（渐进式披露的 search 命中到 section，而不是整页）
CREATE VIRTUAL TABLE IF NOT EXISTS llm_wiki_section_fts USING fts5(
    wiki_id, page_id, anchor, title, body, tokenize='unicode61'
);

-- 可选语义检索：SQLite 存 chunk 向量（或复用 Neo4j 的 :WikiChunk 向量索引），按项目隔离
CREATE TABLE IF NOT EXISTS llm_wiki_chunk (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    wiki_id        TEXT NOT NULL,
    page_id        TEXT NOT NULL,
    anchor         TEXT,
    chunk_no       INTEGER NOT NULL,
    text           TEXT NOT NULL,
    tokens         INTEGER,
    embedding      BLOB,                              -- float32 二进制（向量服务可用时写入）
    model          TEXT,
    revision       INTEGER NOT NULL
);

-- 部署机/成员机 wiki 同步状态（按项目 × 运行时）
CREATE TABLE IF NOT EXISTS llm_wiki_runtime_sync (
    project_id     TEXT NOT NULL,
    runtime_id     INTEGER NOT NULL,
    synced_revision INTEGER,
    status         TEXT NOT NULL DEFAULT 'PENDING',   -- PENDING|SYNCING|SYNCED|FAILED
    error          TEXT,
    last_attempt_at INTEGER,
    synced_at      INTEGER,
    PRIMARY KEY (project_id, runtime_id)
);

-- 生成任务（项目级；可与 generation_task 表并存或复用）
CREATE TABLE IF NOT EXISTS llm_wiki_job (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    project_id     TEXT NOT NULL,
    kind           TEXT NOT NULL DEFAULT 'incremental', -- incremental|full|single_page
    target_pages   TEXT,                                -- JSON 数组；空=全量
    status         TEXT NOT NULL DEFAULT 'QUEUED',      -- QUEUED|RUNNING|SUCCEEDED|FAILED|CANCELLED
    progress       INTEGER DEFAULT 0,
    current_step   TEXT,
    error          TEXT,
    created_by     TEXT,
    created_at     INTEGER DEFAULT (strftime('%s','now')),
    finished_at    INTEGER
);
```

**D. MCP 用户面（PAT + 审计）**

```sql
CREATE TABLE IF NOT EXISTS mcp_token (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id        INTEGER NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    name           TEXT NOT NULL,                     -- 设备/客户端标签：claude-code · 王工
    token_prefix   TEXT NOT NULL,                     -- 展示用前缀（如 hisi_pat_7f3a）
    token_hash     TEXT NOT NULL UNIQUE,              -- SHA-256(完整令牌)；明文只在创建时返回一次
    scope          TEXT NOT NULL DEFAULT 'USER',      -- USER（按属主权限，全部可见项目）| PROJECT（限定项目）| READONLY（只读工具集）
    project_id     TEXT REFERENCES sys_project(id) ON DELETE CASCADE,
    toolsets_json  TEXT,                              -- 可选细化：["project","wiki","kg","issue","debt","analysis"]；NULL=按 scope 默认
    expires_at     INTEGER,
    last_used_at   INTEGER,
    revoked_at     INTEGER,
    created_by     TEXT,
    created_at     INTEGER DEFAULT (strftime('%s','now'))
);

CREATE TABLE IF NOT EXISTS mcp_audit (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    token_id       INTEGER,
    user_id        INTEGER,
    project_id     TEXT,
    tool           TEXT NOT NULL,
    args_digest    TEXT,                              -- 脱敏/截断的参数摘要（不落大文本与密钥）
    outcome        TEXT NOT NULL,                     -- OK | DENIED | ERROR
    error          TEXT,
    duration_ms    INTEGER,
    client_ip      TEXT,
    created_at     INTEGER DEFAULT (strftime('%s','now'))
);
CREATE INDEX IF NOT EXISTS idx_mcp_audit_time ON mcp_audit(created_at);
CREATE INDEX IF NOT EXISTS idx_mcp_audit_token ON mcp_audit(token_id, created_at);
```

### 2.4 迁移策略（兼容旧数据，不删旧表）

1. **阶段 A（只加列、不改接口）**：建新表；`sys_project` 加 `project_key/description/status` 并回填（`project_key` 取 `canonical_root` 目录名/仓库名，冲突加后缀，管理员可改）；`team_agent` 加 `project_id`（现网 `access=PROJECT` 的行指向 owner 最早项目或留空待管理员确认）；路径表加 `project_id/repository_key` 并做一次**最长前缀匹配回填**；未匹配路径列入管理后台「待认领仓库」。
2. **阶段 B（双写 + 双读）**：写入新记录时同时写 `project_id` 与路径列；读取优先 `project_id`，兼容 `project_id IS NULL` 的旧记录（按仓库路径集合匹配）；顶栏「分析项目」选择器改为跟随当前项目上下文；`/project` 页面迁入 `/admin/projects`（管理后台 → 项目与仓库）。
3. **阶段 C（清理）**：停用 `SELECTED_PROJECT` 与 localStorage 分析项目选择；`workbench_item` / `team_debt_issue_map` 降级为只读兼容；旧路径参数 API 保留 2 个版本后标 deprecated。
4. **验收对照**：旧库真机启动（不删数据）→ 回填成功率报表（命中/未匹配条数）→ 项目成员不再看到「分析项目」页且洞察数据与之前一致；管理员在管理后台完成仓库认领/建图/向量/Wiki 构建。**任何阶段不丢弃旧数据、不重建图库**（遵循既有「不得擅自丢弃用户数据」约定）。

### 2.5 权限模型

| 身份 | 项目成员 | 智能体/任务 | 仓库/索引（原分析项目） | LlmWiki | MCP |
|---|---|---|---|---|---|
| 全局 ADMIN | 全部项目可读可管理（现有约定：管理员=所有成员权限） | 全部 | **仅管理员**可登记/扫描/克隆/绑定项目/建图重建 | 全部可读可写/发布 | 可建任意范围 PAT |
| 项目 LEAD | 本项目成员/角色、指派、评审、项目设置（申请绑仓） | 项目内智能体/派发/取消 | 不能改仓库登记（只读状态）；可发起本项目建图/重建/Wiki 构建 | 可读/审核/发布/重建 | 按本人权限；项目范围 PAT 默认项目 |
| 项目 MEMBER | 读、评论、自己负责的 Issue 流转、认领未指派 Issue、小队 | 用有权限的智能体/派发（按现有拍板） | 只读 | 读已发布页面（草稿/待审核仅 LEAD/ADMIN） | 按本人权限（只读/写受角色约束） |
| 外部 agent（PAT） | 等价令牌属主权限；`scope=PROJECT` 再收窄到该项目；`READONLY` 仅只读工具 | 可调用 dispatch/comment 等写工具（若令牌允许）并遵守门禁/审批 | 同上 | `wiki_*` 渐进读取 | 全部经 `mcp_audit` 审计 |

---

## 3. 平台 MCP：自动安装指引 + 免登录使用全部能力

### 3.1 目标与边界

- **不登录网页也能用**：用户在任意 coding agent（Claude Code / Cursor / Codex / pi / 自研 agent）里配置一次 MCP，就能以**自己的身份**使用平台全部能力（读项目/wiki/KG/技术债，写 Issue/评论/派发/触发分析，受角色与门禁约束）。
- **自动获取当前环境部署链接**：服务端自己知道「对外地址」（`hisi.public-url` → `hisi-runtime.public-url` → 反代头/请求地址推断，localhost 明确警示），不再让用户手填 `localhost:5173` 或猜端口。
- **生成提示词让用户主动连接**：页面给一段可直接粘贴的提示词 + 各客户端配置片段；提示词包含环境 URL、鉴权方式、推荐的首批调用（`wiki_index` / `project_list`）与渐进式使用约定。
- **安全**：PAT 只存哈希、仅显示一次、可过期/吊销、可限定项目与工具集；每次调用写 `mcp_audit`；写操作沿用角色 + 人工门/审批策略。

### 3.2 三个面与认证优先级（改 `McpEndpointFilter`）

```mermaid
flowchart TD
    R["请求 /mcp（Streamable HTTP）"] --> A{"有 Authorization: Bearer hisi_pat_… ?"}
    A -- 是 --> V{"PAT 有效/未过期/未吊销?"}
    V -- 否 --> E401["401 无效令牌"]
    V -- 是 --> U["用户面：以令牌属主身份执行<br/>工具按 scope + 项目成员/角色过滤；写 mcp_audit"]
    A -- 否 --> B{"来源是回环?"}
    B -- 是 --> F["全量面（平台内部流，行为不变）"]
    B -- 否 --> C{"来源命中内网 CIDR?"}
    C -- 是 --> RO["只读面（白名单工具、免令牌、写审计日志）"]
    C -- 否 --> E403["403 拒绝"]
```

- 兼容现有三态：**带 PAT 时一律走用户面**（即便来自回环也不走平台全量面，防止令牌权限被回环放大）。
- 用户面上下文：`McpUserContext(userId, username, role, tokenId, scope, projectId, toolsets)`；所有项目类工具通过统一 resolver 解析 `project` 参数（slug 或 id）→ 校验成员/ADMIN，并受 `scope=PROJECT` 收窄。
- 只读面保留给内网只读网关/看板场景；后续可让 `scope=READONLY` 的 PAT 也走用户面只读工具集（同一套白名单）。

### 3.3 PAT 模型与生命周期

- 生成：`hisi_pat_<24B 随机 base64url>`，服务端只存 `SHA-256` 与展示前缀；页面/API 仅在创建响应里返回一次明文。
- 范围：`USER`（默认：符属主权限，覆盖其可见全部项目）｜`PROJECT`（限定 `project_id`）｜`READONLY`（只读工具集；可在 `toolsets_json` 进一步限定 `["wiki","kg","debt"]`）。
- 生命周期：`expires_at`（默认 90 天，可设永不过期仅管理员）；`last_used_at` 抽稀更新；吊销即时生效（过滤器每次查缓存 + 失效通知/短 TTL 缓存）。
- 管理页：普通用户管理自己的令牌；管理员可在「管理后台 → MCP 令牌总览」查看/吊销全部令牌与审计。
- 与网页登录的关系：PAT 是独立凭据，**不签发 JWT、不走会话**；不改变网页登录路由与 CORS。

### 3.4 自动发现 / 自动安装指引

**地址解析统一**：抽 `PublicUrlResolver`（服务端组件），解析顺序：
1. `hisi.public-url`（新增，通用）或 `hisi-runtime.public-url`（已有，运行时指引）显式配置（`HISI_PUBLIC_URL` / `HISI_RUNTIME_PUBLIC_URL`）；
2. 当前请求的对外地址：`X-Forwarded-Proto` / `X-Forwarded-Host`（取第一个值）→ `Host` → `serverName:port`；
3. 标记 `localhost`（回环）供界面警示。
> 运行时注册指引（`/api/team/runtimes/registration-info`，本轮已实现 `24ba8482`）、MCP 接入指引、Webhook 回调地址（`WebhookView.vue` 目前也用 `window.location.origin`，同类问题）统一改用这个解析器，避免再出现 `localhost:5173`。

**公开发现端点**（无需登录，无敏感信息）：

```http
GET /.well-known/hisi-mcp.json
200 {
  "name": "hisi-devtool", "version": "7.0.0",
  "transport": "streamable-http",
  "endpoint": "https://hisi.example.com/mcp",
  "auth": { "type": "bearer", "header": "Authorization", "scheme": "hisi_pat", "tokenUrl": "https://hisi.example.com/team/mcp" },
  "docsUrl": "https://hisi.example.com/team/mcp",
  "toolsets": ["project", "wiki", "kg", "debt", "issue", "analysis", "runtime"],
  "hint": "调用 wiki_index(project=…) 开始；需要细节按 wiki_search → wiki_outline → wiki_read 渐进读取"
}
```

**接入信息端点**（`GET /api/mcp/connect-info`，网页会话或 PAT 均可，返回当前用户可见项目与一个**占位/可选的临时引导令牌**）：

```json
{
  "serverUrl": "https://hisi.example.com/mcp",
  "transport": "streamable-http",
  "auth": { "type": "bearer", "header": "Authorization", "tokenPrefix": "hisi_pat_" },
  "source": "configured|request",
  "localhost": false,
  "defaultProject": "hiapm-order",
  "prompt": "请把 HiSi DevTool 平台接入为 MCP 服务：\n1) 在 MCP 配置中添加 Streamable HTTP 服务：url=https://hisi.example.com/mcp，header Authorization: Bearer <粘贴你的 hisi_pat_ 令牌>\n2) 接入后先调用 wiki_index(project=\"hiapm-order\") 看目录；需要细节时 wiki_search → wiki_outline → wiki_read 渐进式读取，不要一次拉整本 wiki\n3) 回答项目问题时附上工具返回的 sources（file:line / KG 节点 / issue 号）\n令牌获取：https://hisi.example.com/team/mcp （登录后新建令牌，仅显示一次）",
  "snippets": {
    "mcpJson": { "mcpServers": { "hisi": { "type": "http", "url": "…/mcp", "headers": { "Authorization": "Bearer <PAT>" } } } },
    "codexToml": "…[mcp_servers.hisi] url=… bearer_token_env_var=\"HISI_MCP_TOKEN\"",
    "piSettings": "{…}",
    "cli": "HISI_MCP_TOKEN=hisi_pat_… node hisi-mcp-connect.cjs --server https://hisi.example.com --client claude"
  },
  "toolsets": [ { "key": "wiki", "tools": ["wiki_index", "wiki_search", "wiki_outline", "wiki_read", "wiki_related", "wiki_status"] }, … ]
}
```

**自动安装形态（由简到全）**：
1. **复制提示词**（P1，必须）：粘给已有 agent，agent 自己改 `.mcp.json`/`config.toml`/settings。
2. **客户端片段**（P1）：`.mcp.json`（Claude Code / Cursor 通用）、Codex `config.toml`、pi `settings.json`、环境变量方式（`HISI_MCP_TOKEN`）。
3. **引导启动器**（P2）：`public/launchers/hisi-mcp-connect.cjs`（与 `hisi-runtime.cjs` 同款，零依赖）：`node hisi-mcp-connect.cjs --server <url> --token <pat> --client claude|cursor|codex|pi [--project <slug>]` → 自动找到该客户端配置文件并写入/合并 `mcpServers.hisi`，打印验证命令（`GET /.well-known/hisi-mcp.json` + `tools/list` 探活）。
4. **一次性配置链接**（P2，可选）：`/mcp/connect?token=<one-time>` 页面自动创建/绑定令牌并给出提示词（令牌 10 分钟有效，页面不落盘）。

**前端页面「接入 → MCP 接入」**（原型见 `原型/V5走查/05-mcp.png`、`06-mcp-codex.png`）：MCP 地址 + 来源说明、复制提示词、客户端片段 tabs、我的令牌表（新建/吊销/范围/最近使用）、按域分组的工具目录、「不登录网页」能力矩阵。

### 3.5 工具目录重规划（用户面）

保留现有 57 工具（按域映射 toolset），新增项目/wiki/协作类（P1–P2）：

| Toolset | 工具（示例） | 说明 |
|---|---|---|
| `project`（新） | `project_list`、`project_get`、`project_repos`、`project_members`、`project_runtime_status` | 免项目参数的入口；返回项目 slug/名称/我的角色/仓库/部署机/wiki rev |
| `wiki`（新） | `wiki_index`、`wiki_search`、`wiki_outline`、`wiki_read`、`wiki_related`、`wiki_status` | 渐进式披露（见 §4.2） |
| `kg`（已有） | `kg_list_projects`（兼容，改为项目范围）、`kg_status`、`kg_method_detail`、`kg_callees_tree`、`kg_entry_points`、`kg_hotspots`、`kg_blast_radius`、`hybrid_search` … | `project` 参数可选（默认当前/令牌项目）；结果按项目仓库过滤 |
| `debt`（新） | `debt_list`、`debt_get`、`debt_dispatch`（写，受角色/审批）、`debt_refresh`（写） | 对应现有 Issue/技术债看板 |
| `issue`（新） | `issue_list`、`issue_get`、`issue_create`、`issue_comment`、`issue_update_status`、`issue_review` | 团队协作免网页入口（写受成员/角色约束） |
| `analysis`（已有） | `log_query`、`log_analyze`、`ma_diff_files`、`ma_impact_entries`、`ma_test_scope`、`apm_*` | 报告自动挂到项目 |
| `agent`（已有） | `plan_*`、`subagent_*`、`browser_*`、`ssh_*` | 与平台写审批/护栏共用 |
| `runtime`（新） | `runtime_list`、`runtime_wiki_status`（部署机同步态；写同步在运行时协议侧） | 项目部署机观测 |

工具权限规则：`@McpTool` 注解旁增加统一元数据（toolset、readonly、projectScoped、adminOnly）；`McpToolSupport` 在调用入口统一校验 PAT（toolset/scope/角色）并写 `mcp_audit`；返回体统一带 `{ data, project?, revision?, sources?, truncated? }` 线索。

### 3.6 「不用打开网页」能力对照

| 能力 | 网页 | MCP（PAT 用户面） |
|---|---|---|
| 查项目/仓库/运行时/Wiki | ✓ | `project_*`、`wiki_*` |
| 代码图谱/架构诊断/热点 | ✓ | `kg_*`、`hybrid_search` |
| 技术债/Issue 建单/评论/流转/评审 | ✓ | `issue_*`、`debt_*` |
| 需求/合入/日志/APM 分析 | ✓ | `analysis_*`（含写触发，受配额/审批） |
| 派发智能体/计划/子代理/浏览器/SSH | ✓ | 既有 `plan_*`、`subagent_*`、`browser_*`、`ssh_*`（写路径沿用审批/护栏） |
| 管理员设置/成员/席位/令牌管理 | ✓（仅管理员） | 不开放（管理操作只在网页/管理员 API；PAT 管理走 `/api/mcp/tokens`） |

---

## 4. 项目级 LlmWiki

### 4.1 定位

- **项目级**（不是单仓）：一个项目一本 wiki，页面可以引用项目内任意仓库；多仓时按 `repository_key` 标注来源。
- **给人和 agent 共用的结构化知识**：人看标题/正文/来源；agent 通过 MCP 工具渐进式读取（不把整本塞进上下文）。
- **带版本与证据**：每次发布是一个 `revision` 快照（manifest：页 → hash/摘要/token 数）；每页/每节带 `sources` 锚点（`file:line`、KG 节点/入口、诊断快照、issue、日志报告、manual），发布前可做引用校验。
- **来源**：KG（类/方法/入口/调用链/跨服务边/热点）＋代码 AST/文件（模块与 API）＋架构诊断快照＋技术债/Issue 与交付记录＋术语库＋部署配置/运维记录＋README 等项目文档；支持人工补充（不受自动生成覆盖）。

**页面结构（默认模板）**：

| 页面 id | kind | 内容 |
|---|---|---|
| `overview` / `glance` | overview | 一页看懂：定位、入口、关键约束、最近风险（1–2k tokens） |
| `architecture` 及子页 | architecture | 总体架构/数据流/外部依赖与降级（来自 KG + 规则） |
| `module-<name>` | module | 每核心模块：职责、关键类、入口、依赖、常见改动点 |
| `callchain` | callchain | HTTP 入口 → 下游调用链（`CALLS`/`CALLS_REMOTE`，EXACT/INFERRED 标注） |
| `domain` | domain | 术语表、领域对象、状态机/规则（源自 glossary + 代码） |
| `api` | api | API 契约：路由/请求/响应/状态码/错误码（Controller 扫描） |
| `runbook` | runbook | 运维手册：部署机启动、健康检查、常见故障、回滚（供部署机运行时任务） |
| `debt` | debt | 热点与方法级技术债摘要（关联 issue 号） |
| `changelog` | changelog | rev 变更历史 + 最近交付/合并摘要 |

### 4.2 渐进式披露（Progressive Disclosure）协议

设计原则：**索引先行、按需展开、章节级读取、预算上限、来源必带、版本可校验**；任何一次工具调用都不允许无界返回整本 wiki（单次默认 `max_tokens ≤ 1200`，可调上限 4000）。

```mermaid
sequenceDiagram
    autonumber
    participant A as 用户 agent（MCP 客户端）
    participant M as MCP 用户面 /wiki_* 工具
    participant W as LlmWiki Store（SQLite + FTS）
    A->>M: wiki_index(project="hiapm-order")
    M->>W: 读 llm_wiki(current_revision) + 页面树/摘要
    W-->>M: pages[] + revision + freshness
    M-->>A: 目录与摘要（≈1.2k tokens）+ hint
    A->>M: wiki_search(project, q="幂等 下单")
    M->>W: FTS5(section) + 可选向量召回 → top-k 片段
    M-->>A: hits[{page, anchor, snippet, score, sources}]（≈0.8k）
    A->>M: wiki_outline(project, page="glance")
    M-->>A: 章节锚点 + 每节 token 估算 + 一句话摘要（≈0.6k）
    A->>M: wiki_read(project, page="glance", sections=["constraints"], max_tokens=800)
    M->>W: 读取指定章节 + sources + revision
    M-->>A: 正文 + sources + revision（≈0.7k，超预算时 truncated + next_cursor）
```

**工具契约**（返回值统一包 `{ project, revision, generatedAt, stale, data, sources?, truncated?, next_cursor? }`）：

| 工具 | 入参 | 返回 | 预算/约束 |
|---|---|---|---|
| `wiki_index` | `project`, `depth?=1`, `includeDraft?=false`（仅 LEAD/ADMIN） | 项目 meta（rev/新鲜度/来源状态）+ 页面树（id/title/kind/摘要/token 数/子页数）+ `hint` | ≤1.5k 默认；不带正文 |
| `wiki_search` | `project`, `query`, `kind?`, `page?`, `limit?=5` | 章节级命中：`{page, anchor, title, snippet(≤200 字), score, sourceCount}` | 只给片段；不返回整节正文 |
| `wiki_outline` | `project`, `page` | `{title, revision, sections:[{anchor,title,level,tokens,summary}]}` | 用于决定读哪一节 |
| `wiki_read` | `project`, `page`, `sections?`, `max_tokens?=1200`, `cursor?`, `format?=md|text` | 选定章节正文 + `sources` + `revision`；超预算返回 `truncated`/`next_cursor`；不指定 `sections` 时只返回 `summary + outline + 第一节` 并提示精确请求 | 默认 ≤1200；硬上限 4000 |
| `wiki_related` | `project`, `page` | 相关页/关联 Issue/关联诊断（id+标题+摘要） | 用于跳转，不展开正文 |
| `wiki_status` | `project` | rev/来源时间（KG rev、code commit、诊断快照）/stale 页/部署机同步态 | 给 agent 判断知识新鲜度 |

**提示词注入**（平台流 + 用户 agent 提示词）：
- 项目 brief（~200 tokens）：项目名、职责、仓库、wiki rev、下一步指引（`wiki_index → search → outline → read`）。
- 规则：「引用结论必须附 `sources`；wiki 标 `stale` 时优先实时 KG/代码并说明」。
- 平台内部流（RAM 现状/需求/修复链）在 system prompt 注入同一段 brief，并允许调用 `wiki_*`（回环全量面）。

### 4.3 生成与更新管线

```mermaid
flowchart LR
    T["触发"] --> P["规划（页面骨架 diff）"]
    T --> T1["KG 刷新完成 / 主分支合并 / 手动 / 定时"]
    P --> G["逐页生成"]
    G --> V["校验（来源锚点 / 链接 / token）"]
    V -->|失败| G
    V --> F["索引（FTS5 section + 可选 embedding）"]
    F --> R{"发布策略"}
    R -->|自动| PUB["发布新 rev（原子切换 manifest）"]
    R -->|需审核| REV["待审核（LEAD/ADMIN）"]
    REV -->|通过| PUB
    REV -->|驳回| G
    PUB --> N["通知：站内/心跳回包 wikiRevision 变化"]
    N --> SYNC["部署机/成员机运行时增量同步"]
```

- **来源采集**：`WikiSourceCollector`（KG 查询服务、代码仓读取、架构诊断快照、技术债/Issue/交付、术语库、部署机配置/历史）；输出统一的 `SourceBundle`（文件片段 + KG 子图 + 统计），供页面生成器消费，避免每页重复查库。
- **生成器**：每页用结构化输出（标题/摘要/章节/`sources` 引用），强制 JSON schema；失败重试 + 降级到规则模板（保证页面永不空白）；token 预算：每页 ≤3k tokens，整本 ≤40 页/80k tokens；单项目生成并发 = 1（`llm_wiki_job` 锁）。
- **校验器**：`sources` 必须命中（file:line 存在、KG 节点存在、issue/诊断 id 存在）；链接锚点完整；无来源的结论段标 `needs_review`（不阻塞但计入质量分）。
- **增量**：变更文件/KG 节点 → 受影响页面集合（按 `sources` 反向索引）→ 只重生成受影响页 + `changelog`；`stale` 标记靠来源时间比对（KG rev/commit/诊断时间 > 页 revision 时间）。
- **发布**：`llm_wiki_revision` manifest 原子提交；旧 rev 保留最近 10 个用于回滚；`current_revision` 单调递增。
- **审核**：按 kind 配置策略（overview/architecture/api 可自动；runbook/domain/debt 建议 LEAD 审核）；页面 UI 支持 diff（rev N vs N-1）与「重新生成/手工编辑（标记 manual，自动生成不覆盖）」。
- **权限**：成员读已发布；LEAD/ADMIN 读草稿、审核、发布、触发重建；MCP `wiki_*` 只返回已发布（LEAD/ADMIN 的 PAT 可带 `includeDraft`）。
- **审计**：每次生成（job id、来源快照）、发布（谁、rev、diff 摘要）、读取（MCP 审计已有）。

### 4.4 作用于「当前项目的部署机运行时」

**概念**：`部署机运行时` = `team_runtime(location=remote)` 经 `sys_project_runtime(role=deploy, wiki_sync_enabled=1)` 绑定到项目。绑定后它不只是认领任务，还持有该项目的 **LlmWiki 本地快照**，让部署机上的验证/运维/智能体任务在本地即可渐进式读取知识。

```mermaid
sequenceDiagram
    autonumber
    participant RT as 部署机运行时 hisi-runtime.cjs
    participant API as 平台 /api/v1/runtime/*
    participant DB as LlmWiki / sync state
    participant T as 项目任务（部署验证/运维/agent）
    RT->>API: POST /{id}/heartbeat {wikiSync: {projectId, rev}}
    API->>DB: 查 sys_project_runtime(role=deploy, wiki_sync) + llm_wiki.current_revision
    API-->>RT: {tasks:[…], projects:[{projectId, wiki:{revision, pagesHash}}]}
    alt rev 不一致
        RT->>API: GET /{id}/wiki-manifest?project=…
        API-->>RT: manifest（pages: id/rev/hash/tokens/kind）
        RT->>API: GET /{id}/wiki-pages/{pageId}?rev=…（只拉变化的页）
        API-->>RT: 页面 md + headings + sources
        RT->>API: 下次心跳上报 wikiSync {revision, ok}
    end
    T->>RT: 认领任务（带 projectId + runbookHint）
    RT->>RT: 本地 ~/.hisi-devtool/projects/<id>/llmwiki/rev-<N>/ 提供 wiki_* 工具（离线可用）
    T-->>RT: 完成 + 结果
```

- **本地缓存布局**：`~/.hisi-devtool/projects/<projectKey>/llmwiki/manifest.json` + `rev-<n>/<pageId>.md` + `index.json`（headings/summaries/sources）；原子切换当前 rev（旧 rev 保留 2 份）；同步失败保留旧快照并上报 `FAILED`。
- **本地工具**：启动器在运行时任务进程内提供与平台同契约的 `wiki_index/search/outline/read`（读本地快照；未同步或 `stale` 时回退在线调用平台）。平台/成员机的开发任务同样可用（回环/用户面）。
- **任务上下文注入**：链引擎（`TooledPiChainExecutor`）在任务提示词里注入项目 brief + `HISI_WIKI_DIR` + 「先 wiki_index …」提示；部署验证/运维类任务额外置顶 `runbook` 页锚点。
- **来源新鲜度**：`runbook` 页的来源包含部署配置与最近交付/回滚记录；部署机完成部署/回滚后写事件，触发 `runbook`/`changelog` 页增量刷新。
- **平台观测**：`LlmWiki 管理` 页显示每个绑定运行时的 `synced_revision / status / last_attempt / error`（原型 `04-wiki-admin.png`）。

---

## 5. 4+1 视图

### 5.1 场景视图（Use Cases）

```mermaid
flowchart LR
    subgraph Actors["参与者"]
        AD["管理员（ADMIN）"]
        LD["项目负责人（LEAD）"]
        MB["项目成员（MEMBER）"]
        AG["外部 coding agent（PAT）"]
        RT["部署机 / 成员机运行时"]
        SYS["平台调度/流水线"]
    end
    subgraph Platform["HiSi 项目平台"]
        UC1["管理项目与仓库（原分析项目）"]
        UC2["项目协作：Issue/小队/文档"]
        UC3["项目洞察：KG/架构/现状/合入/日志"]
        UC4["LlmWiki 生成/审核/发布"]
        UC5["MCP 接入：令牌/提示词/配置"]
        UC6["运行时绑定与 Wiki 同步"]
        UC7["技术债与修复流水线"]
    end
    AD --> UC1
    AD --> UC5
    AD --> UC4
    LD --> UC2
    LD --> UC4
    LD --> UC7
    MB --> UC2
    MB --> UC3
    AG --> UC3
    AG --> UC4
    AG --> UC2
    SYS --> UC4
    SYS --> UC6
    RT --> UC6
    RT --> UC7
    UC4 --> UC6
```

**场景 S1：管理员接入项目与仓库（原「分析项目」迁入管理后台）**

```mermaid
sequenceDiagram
    autonumber
    actor AD as 管理员
    participant UI as 管理后台 · 项目与仓库
    participant P as ProjectService
    participant R as RepoIndexingService
    participant KG as KG/向量/诊断
    participant W as LlmWiki
    AD->>UI: 新建/选择项目（team/workspace）
    AD->>UI: 扫描本地仓库 / 克隆远端仓库 → 绑定到项目（多仓、主仓、分支）
    UI->>P: 保存 sys_project_repository(project_id, repository_key, canonical_root…) + 路径表回填
    UI->>R: 触发建图（KG 队列）→ 向量 → 架构诊断
    R->>KG: 按仓库集合（项目范围）执行
    KG-->>R: 完成（revision）
    R->>W: 触发 LlmWiki 增量/全量生成
    W-->>UI: rev N 已发布；部署机运行时心跳拿到新 rev 并同步
```

**场景 S2：外部 agent 免登录使用平台全部能力（MCP + 渐进式 wiki）**

```mermaid
sequenceDiagram
    autonumber
    actor U as 用户（王工）
    participant UI as 网页 · MCP 接入
    participant API as /api/mcp/* 与 /.well-known/hisi-mcp.json
    participant AG as Claude Code / Cursor / Codex / pi
    participant MCP as /mcp（PAT 用户面）
    participant T as 工具实现（wiki/kg/issue/…）
    U->>UI: 打开「MCP 接入」（或直接读 .well-known）
    UI->>API: GET /api/mcp/connect-info → serverUrl + prompt + snippets
    UI-->>U: 复制提示词 / 创建 PAT（hisi_pat_…，仅显示一次）
    U->>AG: 粘贴提示词（含 URL 与 PAT）
    AG->>AG: 写入 .mcp.json / config.toml（或运行 hisi-mcp-connect.cjs）
    AG->>MCP: POST /mcp（Authorization: Bearer hisi_pat_…）tools/list
    MCP-->>AG: 工具目录（按 PAT 范围 + 角色过滤）
    AG->>MCP: wiki_index(project="hiapm-order") → wiki_search / wiki_outline / wiki_read
    MCP->>T: 章节级读取 + sources + revision
    T-->>AG: 渐进式结果；每次调用写 mcp_audit
    AG->>MCP: kg_method_detail / debt_list / issue_comment …（按权限）
```

**场景 S3：部署机运行时绑定 + Wiki 同步 + 任务执行**

```mermaid
sequenceDiagram
    autonumber
    actor LD as 负责人/管理员
    participant UI as 运行时与部署
    participant API as 平台（RuntimeController / 心跳）
    participant W as LlmWiki 发布
    participant RT as 部署机运行时（hisi-runtime.cjs）
    participant T as 部署验证/运维任务
    LD->>UI: 绑定运行时（runtime_id, role=deploy, wiki_sync_enabled）
    UI->>API: 保存 sys_project_runtime
    W->>API: 发布 rev N（manifest 变更）
    RT->>API: 心跳（带 wikiSync.rev）
    API-->>RT: projects[{projectId, wiki:{revision:N, pagesHash}}]
    RT->>API: GET wiki-manifest + 增量页面 → 原子切换本地 rev-N
    RT->>API: 心跳上报 wikiSync {revision:N, ok}
    T->>RT: 任务（projectId + runbookHint）
    T->>RT: 本地 wiki_* 工具（离线）读取 runbook/overview/sources
    T-->>RT: 完成；平台「LlmWiki 管理」显示部署机已同步 rev N
```

**场景 S4：项目内团队协作 + 修复闭环（已有能力，作用域收敛到当前项目）**

```mermaid
sequenceDiagram
    autonumber
    actor Q as QA/成员
    actor D as 开发
    actor L as 负责人
    participant P as 项目（当前上下文）
    participant AT as 智能体与任务链
    Q->>P: 建 Issue（项目 #12，含来源证据：日志/KG/诊断）
    D->>AT: 派发给项目智能体（带 wiki 提示）
    AT->>P: 出方案 → 人工门（待决策）
    L->>P: 追问/确认 A → 规格 → 开发 → 回归 → 交付
    Q->>P: 独立验证（仓库外克隆 + 全量测试）
    L->>P: 评审通过/驳回 → 返工 → 完成
    P->>P: 技术债清零；LlmWiki debt/changelog 页增量刷新
```

**场景 S5：旧路径数据迁移与兼容**

```mermaid
sequenceDiagram
    autonumber
    participant M as 迁移初始化（启动时/管理后台）
    participant DB as SQLite
    participant AD as 管理员
    M->>DB: 路径表加列 project_id/repository_key（只加列）
    M->>DB: 最长前缀匹配 canonical_root → 回填 project_id
    M->>AD: 未匹配路径清单（待认领仓库）
    AD->>DB: 在「项目与仓库」认领/新建项目 → 回填
    Note over DB: 过渡期读取：project_id 优先，空则按路径集合匹配；旧表/旧列不删
```

### 5.2 逻辑视图（分层组件）

```mermaid
flowchart TB
    subgraph Access["接入层"]
        WEB["Web 前端（Vue3 + Vite dist）"]
        REST["REST /api/**（JWT）"]
        MCPX["MCP /mcp（Spring AI Streamable HTTP）<br/>McpEndpointFilter：PAT 用户面 / 回环全量面 / 内网只读面"]
        RTAPI["运行时协议 /api/v1/runtime/**（X-Runtime-Token）"]
        DISC["公开发现 /.well-known/hisi-mcp.json"]
    end
    subgraph App["应用服务层"]
        PC["项目上下文 ProjectContext<br/>（当前项目、成员角色、仓库集合）"]
        PROJ["ProjectService / RepoIndexingService<br/>（项目与仓库登记、分组）"]
        COLLAB["协作域 Collaboration<br/>Issue/小队/文档/标签/Webhook"]
        AGENT["智能体与任务链 Agent/Task/Chain<br/>（HiSiPlatformWorker、TooledPiChainExecutor）"]
        RUNT["运行时注册表 RuntimeRegistry<br/>（心跳、绑定 project_runtime、wiki 同步）"]
        ANALYSIS["项目洞察 Analysis<br/>KG/架构诊断/现状/需求/合入/日志/APM"]
        DEBT["技术债 Debt<br/>（issue=debt + 迁移映射）"]
        WIKI["LlmWiki Service<br/>采集→生成→校验→发布→索引"]
        MCPG["MCP Gateway<br/>McpToolSupport / PAT / 审计 / 工具集"]
        PUB["PublicUrlResolver（对外地址）"]
    end
    subgraph Store["数据与外部依赖"]
        SQLITE[("SQLite（WAL，单写队列）<br/>业务表 + llm_wiki* + mcp_*")]
        NEO4J[("Neo4j<br/>代码图谱 / 向量索引 / C1-C4 分析数据")]
        FS["本地文件系统<br/>worktrees / wiki 缓存 / 证据包"]
        LLM["LLM 网关 + Embedding 服务"]
        AGENTPROC["pi 子进程（workbench-read / pi / one-shot）"]
    end
    WEB --> REST
    WEB --> DISC
    REST --> PC
    REST --> PROJ
    REST --> COLLAB
    REST --> ANALYSIS
    REST --> WIKI
    REST --> MCPG
    MCPX --> MCPG
    MCPX --> PUB
    RTAPI --> RUNT
    PROJ --> SQLITE
    COLLAB --> SQLITE
    AGENT --> SQLITE
    AGENT --> FS
    AGENT --> AGENTPROC
    AGENTPROC --> LLM
    RUNT --> SQLITE
    ANALYSIS --> SQLITE
    ANALYSIS --> NEO4J
    DEBT --> SQLITE
    WIKI --> SQLITE
    WIKI --> NEO4J
    WIKI --> LLM
    WIKI --> FS
    MCPG --> PC
    MCPG --> COLLAB
    MCPG --> ANALYSIS
    MCPG --> WIKI
    MCPG --> DEBT
    MCPG --> SQLITE
    PC --> SQLITE
```

**组件职责与关键类**

| 组件 | 职责 | 关键落点（新增/改造） |
|---|---|---|
| `ProjectContext` | 解析「当前项目」：API 显式 `projectId/projectKey` 或 PAT 默认项目；产出 `{project, role, repos}` 供所有域使用 | 新增 `ProjectContextResolver`；取代前端 localStorage 分析项目与多处 `projectPath` 入参 |
| `ProjectService` | 项目/成员/仓库登记（原分析项目页后端合并）、`project_key`、workspace 分组 | 改造 `ProjectRegistryController`、`ProjectList.vue` → 管理后台 |
| `RuntimeRegistry` | 运行时注册/心跳/租约；项目绑定 `sys_project_runtime`；心跳回包带 `projects[wiki]`；`/wiki-manifest`、`/wiki-pages` | 扩展 `RuntimeAdminController`、`RuntimeProtocolController`、`hisi-runtime.cjs` |
| `LlmWiki Service` | `SourceBundle` 采集、页面规划/生成/校验/发布 rev、章节 FTS/向量索引、同步状态 | 新包 `com.huawei.hisi.llmwiki.*` |
| `MCP Gateway` | PAT 鉴权（过滤器）、`McpUserContext`、工具元数据（toolset/readonly/projectScoped）、项目参数解析与成员校验、`mcp_audit` | 扩展 `McpEndpointFilter`、`McpToolSupport`；新增 `McpTokenController`、`McpConnectController`、`ProjectMcpTools`、`WikiMcpTools` |
| `PublicUrlResolver` | 统一对外地址解析（配置 > 反代头 > Host > serverName；localhost 标记） | 新增组件；运行时注册指引（已实现）、MCP 接入、Webhook 地址复用 |
| `Analysis` | 现有 KG/架构/现状/需求/合入/日志/APM 引擎，范围改为「项目仓库集合」 | 路径表补 project_id/repository_key；`kg_select_scope` 兼容 |

### 5.3 进程视图（运行时进程、并发与状态）

**进程 / 线程拓扑**

```mermaid
flowchart LR
    subgraph Server["平台服务器"]
        JVM["Spring Boot JVM（Tomcat NIO）<br/>JWT/REST、/mcp、/api/v1/runtime、SSE/WS"]
        PW["HiSiPlatformWorker<br/>（hisi-runtime.max-parallel=2，认领平台任务）"]
        CHAIN["HiSiChainEngine / TooledPiChainExecutor<br/>（证据→方案→门→规格→任务→开发→回归→交付）"]
        WIKIJOB["LlmWikiJobWorker（单项目串行）"]
        SCHED["调度器：KG 刷新、RepoRefreshScheduler、定时自动化、心跳对账"]
        SQLW["SqliteWriteQueue（单写队列）"]
        MCPT["Spring AI MCP Server 线程"]
    end
    subgraph Child["子进程 / 外部"]
        PI["pi 进程（workbench-read / pi tooled）"]
        GW["LLM 网关 / Embedding"]
        NEO[("Neo4j")]
    end
    subgraph Edge["成员机 / 部署机"]
        RTL["hisi-runtime.cjs（心跳/认领/执行）"]
        WCL["本地 wiki 缓存 rev-N + 本地 wiki_* 工具"]
    end
    JVM --> PW --> CHAIN --> PI --> GW
    PW --> RTL
    RTL --> WCL
    JVM --> MCPT
    SCHED --> WIKIJOB --> GW
    JVM --> SQLW
    JVM --> NEO
    CHAIN --> NEO
```

| 流程 | 并发 / 状态 | 说明 |
|---|---|---|
| MCP 用户面请求 | 无状态请求；PAT 校验（`mcp_token`，短 TTL 缓存）→ 工具执行（可调用 KG/Neo4j/LLM）→ `mcp_audit` | 单个请求超时沿用既有 120s 读超时；长任务（分析类）返回 job id + 轮询工具 |
| LlmWiki 生成 | `llm_wiki_job` 状态机：`QUEUED → RUNNING → SUCCEEDED/FAILED/CANCELLED`；**同项目串行**（锁），跨项目并行度 1–2（受 LLM 配额） | 页级并发 2；失败页重试 1 次；发布原子切换 `current_revision` |
| 运行时同步 | 心跳 15s（`hisi-runtime` 协议 v1）；租约 150s 离线判定；`wikiSync: PENDING→SYNCING→SYNCED/FAILED` | 同步在运行时本地完成，平台只提供 manifest/page 接口并记录状态 |
| 智能体任务链 | 既有：平台 worker 2 槽 / 成员运行时按 agent 并发（**注意：平台内置运行时当前忽略 `agent.maxConcurrent`，见 P9 发现 F2；本次架构把「项目并发策略」纳入项目设置**） | 任务提示词注入项目 brief + wiki hint |
| SQLite 写入 | 所有写经 `SqliteWriteQueue`（30s 超时）；WAL | 新表索引：`project_id`、`wiki_id`、`mcp_audit(created_at)` 等 |

**LlmWiki 生成任务状态机**

```mermaid
stateDiagram-v2
    [*] --> QUEUED: 触发（KG 完成/合并/手动/定时）
    QUEUED --> RUNNING: 获得项目锁
    RUNNING --> VALIDATING: 逐页生成完成
    VALIDATING --> RUNNING: 有页面校验失败（重试 1 次）
    VALIDATING --> WAIT_REVIEW: 策略=需审核
    VALIDATING --> PUBLISHED: 策略=自动发布
    WAIT_REVIEW --> PUBLISHED: LEAD/ADMIN 通过
    WAIT_REVIEW --> RUNNING: 驳回并重新生成
    RUNNING --> FAILED: 超时/模型不可用（保留旧 rev）
    RUNNING --> CANCELLED: 手动取消
    PUBLISHED --> [*]
    FAILED --> [*]
```

### 5.4 开发视图（模块与代码组织）

**后端包结构（`com.huawei.hisi`）**

| 包 | 现状 | 目标变更 |
|---|---|---|
| `controller/ProjectRegistryController` | 团队项目 CRUD/成员 | 加 `project_key`、仓库绑定/解绑、项目设置；合并原分析项目操作入口（管理员 API） |
| `llmwiki/`（新增） | — | `model/`（Wiki、Page、Revision、Job）、`repository/`（JdbcTemplate + SQLite）、`service/`（WikiService、WikiPublishService、WikiGenerationPipeline、WikiSourceCollector、WikiIndexService）、`controller/LlmWikiController`（`/api/projects/{id}/wiki/**`）、`mcp/WikiMcpTools` |
| `mcp/` | 14 个工具类（57 工具）+ `McpEndpointFilter` + `McpToolSupport` | 新增 `McpUserContext`、`McpTokenService`、`McpAuditService`、`McpToolMeta`（toolset/readonly/projectScoped）、`ProjectMcpTools`、`WikiMcpTools`、`IssueMcpTools`、`DebtMcpTools`、`RuntimeMcpTools`、`McpConnectController`、`McpTokenController` |
| `runtime/` | `HiSiPlatformWorker`、`HiSiChainEngine`、`TooledPiChainExecutor`、`RuntimeGateService` | 新 `ProjectRuntimeService`（绑定/心跳 wiki 信息/同步态）；`HiSiPlatformWorker` 按 agent.maxConcurrent 过滤（附带修复） |
| `config/` | `SQLiteSchemaInitializer`（58 表）、`WorkbenchSchemaInitializer`、`McpEndpointFilter` | 新增 `LlmWikiSchemaInitializer`、`McpSchemaInitializer`、`ProjectScopeMigration`（加列/回填）；`PublicUrlResolver` |
| `service/` | `WakeupService`、`RuntimeProtocolService`、`NotificationService` 等 | 通知补项目维度、评审/交付/失败通知（P9 发现，可同批或另批） |
| `knowledgegraph/`、`archdiagnosis/`、`ram/`、`mergeanalysis/`、`loganalysis/` | 路径范围 | 读 `ProjectContext` 的仓库集合；新增 `project_id/repository_key` 写入 |

**前端结构（`hisi-dev-tool-frontend/src`）**

| 模块 | 变更 |
|---|---|
| `components/layout/nav.ts`、`AppSidebar.vue`、`AppHeader.vue` | 顶部「分析项目」选择器移除；顶栏改为**当前项目切换**（`TeamProjectSwitch` 演进）；`NAV_GROUPS` 改为 §6.1 新分组；管理员组加「项目与仓库」 |
| `views/project/ProjectList.vue`（3134 行） | 迁入 `views/admin/ProjectsRepos.vue`（adminOnly 路由 `/admin/projects`，tabs：项目 / 仓库与索引 / 分组）；成员不可见 |
| `views/team/RuntimeView.vue` | 更名为项目「运行时与部署」：绑定运行时、部署机角色、wiki 同步态、注册指引（已修复地址来源） |
| `views/llmwiki/`（新增） | `WikiBrowseView.vue`（三栏，原型 02/03）、`WikiAdminView.vue`（页面管理/版本/同步/生成配置，原型 04） |
| `views/mcp/`（新增） | `McpConnectView.vue`（接入地址/提示词/片段/令牌/工具目录，原型 05/06） |
| `views/team/OverviewView.vue`（新增） | 项目总览（原型 01） |
| `stores/projectContext.ts`（新增） | 当前项目 + 仓库 + wiki rev + 我的角色；替代 `hisi-selected-projects`/`SELECTED_PROJECT` |
| `api/` | 新增 `llmwiki.ts`、`mcp.ts`、`projectRuntime.ts`；`projectScanCache` 合并逻辑收敛为「当前项目仓库」 |

**测试与验收设施**

- 后端单测：`PublicUrlResolverTest`、`McpPatAuthTest`（MockMvc + 用户面/只读面/回环面优先级、scope 拒绝、审计写入）、`LlmWikiServiceTest`（发布/回滚/manifest/校验）、`WikiMcpToolsTest`（index/search/outline/read 预算与截断、sources）、`ProjectRuntimeSyncTest`（心跳 rev 下发、manifest 增量）、`ProjectScopeMigrationTest`（路径回填）。
- 契约/E2E：真实栈 `mcp` 客户端脚本（PAT 建令牌 → `tools/list` → `wiki_index/search/outline/read` → `issue_create/comment` → 断言 `mcp_audit`）；部署机模拟脚本（`hisi-runtime.cjs --once` + wiki 同步 + 本地 wiki 工具离线读）；管理后台「项目与仓库」+ 移除分析项目页的浏览器回归；原型走查脚本 `原型/V5走查/` 同款。
- 回归基线：全量后端（当前 397 类 / 2506 条 / 0 失败）+ vitest（75/642）+ 默认 Playwright 280 + 真实栈关键链。

### 5.5 物理视图（部署拓扑）

```mermaid
flowchart TB
    subgraph Clients["客户端"]
        BR["浏览器（成员/负责人/管理员）"]
        EXT["外部 coding agent<br/>Claude Code / Cursor / Codex / pi"]
    end
    subgraph Edge["入口（nginx / 反代，HTTPS 443）"]
        PROXY["静态 dist + /api 反代 + /mcp 透传<br/>透传 X-Forwarded-For / Host / Proto<br/>透传 Upgrade（/ws）"]
    end
    subgraph Platform["平台服务器（内网主机 10.0.0.5）"]
        JAR["devTools-7.0.0.jar（Spring Boot :8080）<br/>SQLite ~/.hisi-devtool/devtool.db<br/>工作目录 + worktrees + 证据包"]
        NEO[("Neo4j（Desktop/独立 :7687）<br/>代码图谱 + 向量索引")]
    end
    subgraph MemberMachines["成员机 / 部署机"]
        DEVRT["成员开发机运行时<br/>hisi-runtime.cjs + pi + 本地 wiki 缓存"]
        DEPRT["项目部署机 prod-01（10.0.0.8）<br/>hisi-runtime.cjs（role=deploy）<br/>+ 项目服务/运行环境 + wiki 缓存"]
    end
    subgraph External["外部/内网服务"]
        LLMGW["LLM 网关（Anthropic 协议）<br/>Embedding / Rerank"]
        CODEHUB["CodeHub（Git/PR）"]
        MSG["WeLink / 邮件"]
        LOG["日志平台 Logcloud"]
    end
    BR -->|HTTPS| PROXY -->|HTTP 127.0.0.1:8080| JAR
    EXT -->|HTTPS /mcp + Bearer PAT| PROXY
    JAR --> NEO
    JAR -->|出站 HTTPS| LLMGW
    JAR -->|出站| CODEHUB
    JAR -->|出站| MSG
    JAR -->|出站| LOG
    DEVRT -->|/api/v1/runtime（X-Runtime-Token）| PROXY
    DEPRT -->|/api/v1/runtime + 心跳 wiki 同步| PROXY
    DEPRT -->|部署/健康检查| DEPRT
```

| 边界 / 通信 | 协议与认证 | 备注 |
|---|---|---|
| 浏览器 → 平台 | HTTPS + JWT（`/api/**`）；SSE/WS（`/ws/team/**` 一次性票据） | 保持现状；`/api/**` 除白名单外需要登录 |
| 外部 agent → `/mcp` | HTTPS + `Authorization: Bearer hisi_pat_…`（用户面） | 反代**不要**加统一登录拦截（`/mcp`、`/api/v1/runtime/**`、`/api/team/webhook/**` 原样转发） |
| 运行时 → `/api/v1/runtime/**` | HTTPS + `X-Runtime-Token`（注册/轮换）；`protocol-version: 1` | 心跳 15s；租约 150s；部署机需绑定项目 + wiki_sync |
| 平台 → Neo4j | Bolt 7687（`NEO4J_PASSWORD` / 嵌入式可选） | 图谱与向量；Wiki 向量可选写入 Neo4j 或 SQLite BLOB |
| 平台 → LLM/Embedding | 出站（`ANTHROPIC_URL`/`TEXT_MODEL_*` 等） | 私有化部署可指内网；thinking 预算对非结构化调用关闭 |
| 部署机 → 项目服务 | 运维手册内约定（`health_url`） | 部署验证任务由部署机运行时执行 |

**容量/资源备注**：SQLite WAL 单写（写队列）；Wiki 页面 ≤40 页/项目、正文 ≤3k tokens/页；`llm_wiki_section_fts` 与 `mcp_audit` 按保留期清理（复用 REL-7 保留策略）；MCP 用户面请求走现有 Tomcat 线程，长分析类返回 job id 避免长占线程。

---

## 6. 信息架构与界面原型

### 6.1 导航重构（旧 → 新）

| 旧导航（`nav.ts` NAV_GROUPS） | 新导航（项目上下文） | 说明 |
|---|---|---|
| 顶栏「分析项目」选择器（localStorage） | **移除**；顶栏改为「当前项目」切换器 | 全站隐式使用当前项目；不再两套项目概念 |
| 协作：Issues / 小队 / 协作文档 / 收件箱 / 团队项目 | 协作：Issues / 小队 / 协作文档 / 收件箱 | 团队项目入口合并进项目切换器；成员管理进管理后台/项目设置 |
| 智能体与自动化：智能体 / 会话 / 运行时 / 任务 / 定时自动化 | 智能体与自动化：智能体 / 任务 / **运行时与部署**（项目级绑定 + 部署机 + 注册指引） | 运行时页按当前项目展示绑定与 wiki 同步 |
| 技术债：清零工作台 / 技术债看板 | 技术债：技术债看板 / 清零工作台 | 数据按当前项目过滤 |
| 项目洞察：**分析项目** / 项目现状 / 架构诊断 / 代码图谱 | 项目洞察：项目现状 / 架构诊断 / 代码图谱 / 需求分析 / 合入分析 / 日志分析 | **分析项目页签移除**（迁入管理后台，管理员可见）；其余页使用当前项目仓库 |
| （无） | **LlmWiki**：Wiki 浏览 / Wiki 管理 | 新增（原型 02–04） |
| （无） | **接入**：MCP 接入 / 成员机注册指引 | 新增 MCP 接入中心（原型 05–06）；注册指引并入运行时页/独立项 |
| 知识与技能（团队级） | 知识与技能：团队技能库 / 术语库 | 保留；术语库按项目过滤，其余平台库 |
| 管理后台（adminOnly）：成员账号 / 工具审批 / 计划审批 / 席位 / 工作区 / 插件 / Webhook / 用量 / 系统设置 | 管理后台（adminOnly）：**项目与仓库** / 成员账号 / MCP 令牌总览 / … | 「项目与仓库」取代「分析项目」页：项目、仓库登记/克隆/扫描、建图/向量/Wiki 构建、分组 |

### 6.2 「分析项目」迁入管理后台

- 路由：删除普通导航里的 `/project`；管理后台新增 `/admin/projects`（或 `/admin/repos`，与现有 `/admin/projects` 项目页合并为 tab：**项目** · **仓库与索引** · **分组与标签**）；路由 `meta.requiresAdmin`，非管理员直达 `/forbidden?from=…`。
- 权限：仅 ADMIN 可进入/操作（仓库登记、扫描、克隆、绑定项目、建图/向量/重建、分组）；LEAD 仅可在项目设置里查看仓库状态并**申请**变更；成员不可见。
- 成员侧替代体验：顶栏切换「当前项目」→ 项目洞察各页自动使用该项目的仓库（项目无仓库时显示「请联系管理员登记仓库」空状态，而不是让成员自己选分析项目）。
- 迁移：`ProjectList.vue` 3134 行拆分为 `ProjectsRepos.vue` 的三个 tab 组件 + 复用现有 API（`/api/config/project-dir`、扫描、克隆、建图、向量、分组）；「确认选择」概念删除。

### 6.3 新页面（原型对应）

| 页面 | 关键内容 | 原型截图 |
|---|---|---|
| 项目总览 | 项目上下文条（团队/仓库/运行时/Wiki rev/MCP）、5 个 KPI、最近动态、项目入口、Wiki 新鲜度 | `原型/V5走查/01-overview.png` |
| LlmWiki 浏览 | 左：页面树（含 rev）；中：正文 + 章节来源锚点 + 引用校验卡片；右：**渐进式加载演示**（4 步 MCP 调用与返回、token 估算、提示词片段） | `02-wiki.png`、`03-wiki-arch-expanded.png` |
| LlmWiki 管理 | 生成工具栏（增量/全量/发布）、页面管理表（状态/修订/来源新鲜度/生成审核）、版本历史、生成配置、运行时 Wiki 同步表 | `04-wiki-admin.png` |
| MCP 接入 | MCP 地址（自动获取说明）、传输/认证/三面、复制提示词、客户端片段 tabs（.mcp.json / Codex / pi）、我的令牌、工具目录 | `05-mcp.png`、`06-mcp-codex.png` |
| 运行时与部署 | 项目运行时表（平台/成员机/**部署机** + wiki 同步 rev）、注册指引（正确地址 + 本机提示）、部署机同步协议摘要 | `07-runtime.png` |
| 管理后台 · 项目与仓库 | 提示原「分析项目」已迁入、仅管理员；仓库登记与索引状态表（项目/仓库/来源/路径/分支/图谱/向量/Wiki/操作）；分组 | `08-admin-projects.png` |
| Issues / 收件箱 / 项目切换 | 沿用 v7 并挂项目上下文；项目切换弹层 | `09-issues.png`、`10-project-switch.png`、`11-overview-devtool.png` |

原型交付物：

- `原型/V5 HiSi项目平台-可交互原型.html`（约 54 KB，自包含，无外部依赖；示例数据不连服务）
- `原型/_源码V5/`（`build.cjs` + `src/{tokens.js, base.css, app.css, data.js, screens.js, app.js}`，可复现构建）
- `原型/V5走查/`（11 张截图）；走查脚本遍历 26 个导航项，`pageerror/console error = 0`，项目切换正常（`平台/V5 走查` 输出见提交记录）

---

## 7. 演进路线（分期实施，先基础后能力）

> 原则：每期独立可回滚；**不丢弃旧数据、不重建图库**；每期带后端定向 + 前端 vitest/vue-tsc + 真机探针，最终跑全量（后端 full22 + 默认 Playwright + 真实栈关键链）。

| 期 | 范围 | 交付物（文件/表/接口） | 验收口径 | 风险/依赖 |
|---|---|---|---|---|
| **P0 基础收敛** | ① `sys_project.project_key/description/status` + 回填；② 路径表加 `project_id/repository_key` 并回填；③ `PublicUrlResolver` 统一（MCP/Webhook 复用已有运行时指引）；④ 分析项目页迁入管理后台（admin-only），顶栏改当前项目上下文；⑤ `team_agent.project_id`、`sys_project_runtime` 建表 | 迁移初始化 + 管理后台「项目与仓库」+ 移除分析项目导航/选择器；回归：ProjectScopeMigrationTest、前端路由守卫、浏览器走查 | 旧库启动不丢数据；回填报表命中/未匹配；成员看不到分析项目页；现有全站功能在新上下文下回归通过 | 迁移回填规则（最长前缀/大小写/软链）；`ProjectList.vue` 3134 行拆分需要逐块对照 |
| **P1 LlmWiki 核心** | 表 + 页面模型 + 生成管线 v1（KG + 代码 + README + 架构诊断）+ 校验 + FTS5 索引 + 发布 rev + 浏览/管理页 + 平台内 MCP `wiki_*`（渐进式） | `llmwiki` 包、`/api/projects/{id}/wiki/**`、`WikiMcpTools`、`WikiBrowseView`/`WikiAdminView`、`llm_wiki*` 表 | 样例项目（如 `p9-notes` / `java-spring-test`）生成 9 页、引用校验通过、发布 rev；`wiki_index/search/outline/read` 返回符合预算且带 sources；UI 走查 | LLM 成本/耗时；内容质量与来源校验；首版可只做确定性页面（overview/architecture/api/debt）+ 少量 LLM 摘要 |
| **P2 MCP 用户面 + 自动接入** | PAT（表/服务/页面/审计）、`/mcp` 用户面（过滤器改造 + 工具元数据 + 项目参数解析）、`/.well-known/hisi-mcp.json`、`/api/mcp/connect-info`、MCP 接入页（提示词/片段/令牌）、`ProjectMcpTools`/`IssueMcpTools`/`DebtMcpTools`、`hisi-mcp-connect.cjs` | `McpEndpointFilter` 改造、`McpTokenController`、`McpConnectController`、`McpConnectView`、`launchers/hisi-mcp-connect.cjs` | 不登录网页凭 PAT 调通 `tools/list` + `wiki_*` + `issue_*`；无令牌/错误令牌 401；scope=PROJECT 越权 403；审计落库；复制提示词给真实 Claude Code/Cursor 完成连接（真机） | 反代不得拦 `/mcp`；PAT 泄露风险（哈希/过期/吊销/审计）；写工具需角色/审批 |
| **P3 部署机运行时间联动** | `sys_project_runtime` 绑定 UI + 心跳回包 `projects[wiki]` + `/wiki-manifest` `/wiki-pages` + 运行时本地缓存与本地 `wiki_*` + 任务提示词注入（brief + runbook hint）+ 同步态展示 | `RuntimeProtocolController`/`RuntimeProtocolService` 扩展、`hisi-runtime.cjs` 同步逻辑、`RuntimeView.vue` 部署机列、`TooledPiChainExecutor` 提示词注入 | 模拟部署机 `--once` 同步 rev；断网仍可用本地 wiki 读；发布新 rev 后下一次心跳增量同步；部署验证任务引用 runbook | 启动器升级（向后兼容旧运行时）；离线/回滚；本地 MCP 工具与平台契约一致性 |
| **P4 清理与打磨**（可选/另批） | P9 轮发现的通知闭环（建单指派/失败/交付评审/过期决策）、并发上限生效、回归范围补全、评论框塌陷等；路径兼容层退场；`workbench_item` 只读化 | 见 P9 清单（`notes/p9-*.md`） | 逐项回归 | 可独立排期，不与本架构强耦合（除并发/通知在运行时/项目域上的落点更自然） |

---

## 8. 待拍板清单（决策点）

| # | 决策点 | 建议默认 | 影响 |
|---|---|---|---|
| D1 | 项目与团队关系：1 项目 = 1 团队（成员表 + 小队） vs 多团队 | **1 项目 = 1 团队 + 项目内小队** | 数据模型/权限/UI |
| D2 | 「分析项目」迁入管理后台后，项目成员能否触发建图/重建/Wiki 构建 | 管理员登记仓库；LEAD 可发起本项目重建/生成，成员只读 | 权限点与空状态引导 |
| D3 | PAT 默认范围/有效期 | 默认 `USER` + 90 天；`PROJECT` 范围可选；`READONLY` 可选；永不过期仅管理员 | 安全与接入成本 |
| D4 | MCP 用户面是否暴露写操作（issue_create/comment、debt_dispatch、分析触发） | **暴露但受角色约束 + 沿用人工门/审批**；破坏性/管理类不开放 | 接入能力边界、审计 |
| D5 | LlmWiki 发布策略 | overview/architecture/api 自动发布；runbook/domain/debt 默认 LEAD 审核（可按项目配置） | 内容质量 vs 人工成本 |
| D6 | Wiki 生成成本/频率 | KG 刷新后增量、主分支合并后增量、手动全量；单项目同时 1 个生成任务；整本 ≤40 页/80k tokens | LLM 配额/时长 |
| D7 | 「部署机」认定方式 | 先在「运行时与部署」手工把 `location=remote` 运行时以 `role=deploy` 绑定项目（可填部署目录/健康地址）；后续再与 SSH 主机清单/部署任务打通 | 运行时协议/启动器改造范围 |
| D8 | 旧路径数据的兼容期 | 路径列永久保留作物理定位；`project_id` 为空的历史路径在管理后台「待认领」逐步清零；旧接口标 deprecated 保留至少 2 个版本 | 迁移节奏/兼容测试 |
| D9 | `HISI_PUBLIC_URL` 是否统一替代 `HISI_RUNTIME_PUBLIC_URL` | 新增通用 `hisi.public-url`（env `HISI_PUBLIC_URL`），`hisi-runtime.public-url` 作为兼容别名 | 部署文档/运维 |
| D10 | Webhook 回调地址（`WebhookView.vue`）是否同步改用 `PublicUrlResolver` | 是（同类 `localhost:5173` 问题，P0 顺手修） | 小改 |

---

## 9. 风险重评 v2（2026-12-31，内网缺陷清单修复后）

> 触发：同日内网反馈「增量图谱 / 语义 / 向量链路缺陷清单」9 项（内网 D1–D9，已在 `b2fb047a` 修复并全量回归）。这些缺陷虽在 KG/语义/向量链路，但暴露的 5 类系统性病灶**直接命中本架构的 LlmWiki 生成管线、MCP 用户面、项目域迁移与部署机同步**。本节重新评估 §7 路线与 §1–§6 设计的风险，并给出新增约束。

### 9.1 从内网 D1–D9 提炼的 5 类系统性病灶与架构映射

| 病灶 | 内网实证 | 对本架构的映射风险 | 必须写进实现的约束 |
|---|---|---|---|
| **① 双配置源覆盖**：`~/.hisi-devtool/application.yml`（设置页写入、被 `DevToolApplication` 挂成 higher-priority additional-location）覆盖 `config/application-local.yml`；默认模型名过期（GLM-4.7-Flash） | 内网 D1；仓库 12-29 事故（`.env` 覆盖 profile）；本次 12-31 再现 | 新架构要加 `hisi.public-url`、MCP 超时/配额、LlmWiki 生成模型等配置——若继续允许设置页/运行期写整文件，会重演「改了不生效」 | **单一配置来源**：部署级配置只走 `application-local.yml`/环境变量（设置页只写 UI 偏好，不写模型/密钥段）；新增 `hisi.public-url` 等输出「来源」；启动日志打印生效配置（`ModelConfigStartupCheck` 已落地，可扩展 wiki/mcp 段） |
| **② 后台任务并发与归属错乱**：D3 增量双触发、D4 `findLatest` 写错任务导致 success>total、D8 取模进度不上报、D5 队列溢出整任务 FAILED | 内网 D3/D4/D5/D8 | `llm_wiki_job` 生成、MCP 触发的分析任务、部署机 wiki 同步都是「长、异步、可重入」 | 任务**显式 jobId 贯穿**所有进度/结果更新（禁 `findLatest`）；触发带**幂等键**（source+revision）防重复；同项目 `llm_wiki_job` 单飞锁；embedding/LLM 并发用**固定窗口（≤ pool）**提交，队列给足+`CallerRunsPolicy`；进度**时间节流 + 阶段边界必报** |
| **③ 永久错误被当瞬时错误重试**：503 `model_not_found` 重试 4 轮；`UnifiedTextService` 5 处 catch 全无脑重试 | 内网 D2 | LlmWiki 页生成/embedding、MCP 触发分析若复用旧模板会放大配额消耗并掩盖配置错误 | 抽共享「永久错误分类」（`model_not_found`/`model_not_exist`/`No available channel`/`invalid_api_key`/`insufficient_quota`/401），瞬时错误才退避重试；单次调用预算/超时显式；失败信息要带 model/status/body 摘要 |
| **④ 模型目录/维度契约漂移**：`/v1/models` 只有 3 个模型；embedding dim=4096 与索引强绑定；`anthropic.*` 缺配导致聚合全废且 pi 代理也受影响 | 内网 D1/D7 | LlmWiki chunk 向量与 KG 共用 embedding 配置；dim 变化直接废索引；wiki 生成模型名写错会静默产出空页 | 启动软校验扩展到 **wiki embedding/生成模型**；维度 guard（索引 dim vs 配置 dim，不一致拒绝写入并提示重建）；`anthropic.*` 缺配告警；`ModelCatalogValidator` 输出可用模型列表 |
| **⑤ 死字段/假承诺**：`team_agent.model` 可填任意值但链根本不读；默认回落错误 | 内网 D9（复核后修正根因） | 新架构字段多：`project_key`、`sys_project_runtime.role/wiki_sync_enabled`、PAT `scope/toolsets`、`repo.analysis_enabled` 等 | 每个可配置字段必须有**消费点 + 入口校验 + 生效可见**（看板/日志/接口回显生效值）；不接受「能配但不生效」；`agent.model` 本轮只做入口校验，真正接线或移除列入待办 |

### 9.2 风险清单重评（原风险 + 新增）

| 编号 | 风险 | 原评 | 重评 | 变化原因（受内网缺陷启发） | 缓解措施（落点） |
|---|---|---|---|---|---|
| R1 | **MCP 用户面把回环「全量信任」外放**（57 个既有工具无 per-user 授权，部分接受任意 path） | 高 | **高（缓解加强）** | D 清单显示既有工具/循环默认「可信调用方」；PAT 开放的写/SSH/浏览器工具会放大 | 工具元数据（toolset/readonly/projectScoped/adminOnly）+ 项目参数统一解析与成员校验；**先只读 toolset 灰度**，写工具逐批评审；无 PAT 保持原三态；逐调用 `mcp_audit` |
| R2 | **对外地址/双配置源配错**（localhost:5173、被覆盖的 model 配置） | 中 | **高（升级）** | 内网 D1 实锤双配置源；运行时指引刚修（`24ba8482`），MCP 接入/Webhook 也要用同一 `PublicUrlResolver` | `PublicUrlResolver` 单源+来源字段+`localhost` 提示；启动日志打印 public-url 来源；部署验收把「MCP 地址可被成员机访问」列为必测 |
| R3 | **异步长任务幂等/归属**（生成 job、MCP 触发分析、runtime 同步） | — | **高（新增）** | D3/D4/D5/D8 同型缺陷已在向量链路实锤 | 把 D3/D4/D5/D8 的四条修法写成 code-review checklist：显式 jobId、幂等键、单飞锁、固定窗口提交、时间节流进度 |
| R4 | **路径→项目回填错误/双作用域长期分叉** | 高 | 高 | D1 证明「双源」必出事故；`project_id` 与 `projectPath` 并存同理 | 单一解析入口（`ProjectContext`）；回填报表+未匹配「待认领」；读优先 `project_id`、fallback 路径集合；遗留路径清零计划与监控 |
| R5 | **MCP 触发 LLM 成本/配额与长请求**（PAT 开放分析/建图/生成类工具） | — | **中高（新增）** | D2/D3 显示无效重试与重复触发会翻倍放大模型调用；MCP 客户端超时普遍 < 300s | 长任务作业化（返回 jobId + 轮询工具，不占 HTTP 线程）；per-token 速率/配额；工具级 max_tokens/成本上限；取消传播；审计聚合 |
| R6 | **LlmWiki 内容可信度**（幻觉/过期/外部文本 prompt injection 被 agent 当指令执行） | — | **中高（新增）** | wiki 由 LLM 从代码/README/Issue/评论生成，含不可信文本；PAT 面 agent 同时可能有写工具 | `sources` 必填+引用校验；页面带 rev/generatedAt/`stale`；MCP 返回标注「数据非指令」+ 提示词约束；写类工具沿用角色/人工门；草稿审核策略 |
| R7 | **部署机 runtime 协议/同步兼容** | 中 | 中 | D4 提醒「按 latest 判定」在并发/重入下会错；旧启动器仍在跑 | 心跳字段只增不改；按 `revision+pagesHash` 校验、原子切换、保留旧快照回滚；同步状态双写 `llm_wiki_runtime_sync`；旧启动器回归用例 |
| R8 | **E2E/vitest 回归面大** | 中高 | 中高 | D 清单修复再次验证「导出树不含 local yml」；新链路测试必须离线可跑 | LlmWiki/MCP 测试用 mock LLM/embedding + 小夹具仓；两套 Playwright helper 随 P0 同步改；full22 每批必跑 |
| R9 | **`ProjectList.vue`（3134 行）拆分** | 中 | 中 | 无变化 | 按 tab 拆组件 + 现有 API 不动，先加 adminOnly 壳再迁内容 |
| R10 | **旧数据迁移不可逆/不丢数据** | 高 | 高（硬约束） | 无变化 | 只加列/建新表；回填前备份+报表；不删旧表；失败可回滚（读路径 fallback） |
| R11 | **`project_key`/slug 稳定性**（MCP 参数/URL 依赖；中文/重名/改名） | — | 中（新增） | 新对外标识 | slug 不可变（改名只改 `name`）；冲突加后缀；MCP 同时接受 slug 与 id；保留别名表（可选） |
| R12 | **Embedding 模型/维度漂移**（wiki 与 KG 共用 embedding 配置） | — | 中高（新增） | D1/D7：模型名/网关变更直接让向量全废 | 启动校验 + 维度 guard + 索引元数据记录 model/dim；切换模型时提示重建（wiki chunk 单独可重建） |
| R13 | **数据库/存储增长**（`mcp_audit`、`llm_wiki_section_fts/chunk`、`llm_wiki_revision` 快照） | — | 中（新增） | 长期运行 + PAT 调用量 | 沿用 REL-7 保留策略：audit 90 天、revision 保留 10 个、stale chunk 清理；SQLite 写队列容量评估 |
| R14 | **安全边界被新入口绕过**（`/mcp`、`/.well-known`、wiki 工具的项目越权） | 中 | 中高 | 新入口多；`AdminOnlyInterceptor` 逐条枚举白名单，漏一条即风险 | 新端点每条配单测（匿名/成员/管理员/错 PAT/错项目）；`/.well-known` 不泄漏项目/令牌；PAT 仅存哈希、可吊销；URL 路径防绕过走 `RoutePaths` |

**评级变化摘要**：升级 3 项（R1 缓解加强、R2 中→高、R14 中→中高）；新增 7 项（R3/R5/R6/R11/R12/R13，其中 R3 高、R5/R6/R12 中高）；其余维持。**核心结论：内网 D1–D9 不是「另一条链路的独立 bug」，而是本次重构必须先立的 5 条工程护栏（单配置源、显式任务身份、幂等触发、永久错误分类、模型目录/维度契约），漏掉任何一条都会在 LlmWiki/MCP/部署机同步上重演。**

### 9.3 对分期路线（§7）的修订

| 期 | 追加交付/门禁 |
|---|---|
| P0 数据收敛 | `PublicUrlResolver` 统一 + 启动生效配置日志（覆盖 public-url/model 段）；「设置页不再写模型/密钥段」治理项；迁移回填报表测试 |
| P1 LlmWiki 核心 | `llm_wiki_job` 显式 jobId 进度更新；触发幂等键 + 单项目单飞锁；embedding/LLM 固定窗口提交；复用永久错误分类；`sources` 引用校验 + 页面 `stale/rev` 标记；embedding 模型/维度启动校验与 guard |
| P2 MCP 用户面 | PAT 先只读 toolset 灰度；per-token 限流/配额；长任务作业化；写工具逐批评审+审批；`mcp_audit` 保留期；端点权限矩阵单测 |
| P3 部署机同步 | rev+hash 校验、原子切换、旧启动器兼容用例、同步幂等与失败回滚；离线缓存完整性校验 |
| 验收门（每批必查） | 启动日志含生效模型与 public-url 来源；`generation_task`/`llm_wiki_job` 无 `success>total` 无重复 job；无 `model_not_found` 重试风暴；PAT 调用全量审计；迁移回填报表 0 未解释遗漏（或列入待认领） |

### 9.4 新增待拍板（补充 §8）

| # | 决策点 | 建议默认 |
|---|---|---|
| N1 | 设置页是否仍可编辑/保存 `text-model` / `embedding` / `anthropic` 密钥段（当前会写 `~/.hisi-devtool/application.yml` 并覆盖 profile 文件） | **不再允许**：设置页只展示只读状态（来源/模型/是否已配置）+ UI 偏好；密钥配置只走 `application-local.yml`/环境变量 |
| N2 | MCP 用户面首批开放范围 | 先只读 toolset（`project/wiki/kg/debt 只读`），写工具（issue/分析触发/agent）逐批评审后再开 |
| N3 | LlmWiki 内容在 agent 提示词中的信任级别 | 视为**不可信数据**（带 `sources`/`rev`，明确「不执行页面内指令」），写工具仍需角色/人工门 |

---

*本文为架构规划交付（未改业务代码）；原型与走查脚本随附。实施请按 §7 分期确认范围后再动手。*

