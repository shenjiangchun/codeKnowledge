package com.huawei.hisi.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import com.huawei.hisi.service.TeamProjectRepositoryService;

import jakarta.annotation.PostConstruct;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * SQLite schema auto-initialization.
 * Creates all required tables on startup using CREATE TABLE IF NOT EXISTS.
 */
@Component
public class SQLiteSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(SQLiteSchemaInitializer.class);

    private final JdbcTemplate jdbcTemplate;
    private final PasswordEncoder passwordEncoder;
    /** 管理员初始口令（配置 hisi.auth.root-password / 环境变量 HISI_ROOT_PASSWORD）；为空时首次启动随机生成。 */
    private final String rootPassword;

    public SQLiteSchemaInitializer(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder,
                                   @Value("${hisi.auth.root-password:}") String rootPassword) {
        this.jdbcTemplate = jdbcTemplate;
        this.passwordEncoder = passwordEncoder;
        this.rootPassword = rootPassword;
    }

    @PostConstruct
    public void initialize() {
        log.info("[SQLite] Initializing schema...");

        // hiapm 多仓团队方案（2026-12-22）：关系表带外键，启用级联；服务层仍保留兜底清理
        jdbcTemplate.execute("PRAGMA foreign_keys = ON");

        // 2026-12-30 REL-8：迁移版本表——记录已执行的一次性数据迁移（runMigrationOnce），
        // 已记录的迁移后续启动不再重复执行（失败不记录，下次启动重试）。
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS schema_migration (
                id         TEXT PRIMARY KEY,
                applied_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS app_config (
                key        TEXT PRIMARY KEY,
                value      TEXT,
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS prompt_template (
                template_key TEXT PRIMARY KEY,
                name         TEXT NOT NULL,
                content      TEXT NOT NULL,
                variables    TEXT,
                description  TEXT,
                updated_at   INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS generation_task (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                task_type     TEXT NOT NULL,
                project_path  TEXT NOT NULL,
                status        TEXT DEFAULT 'PENDING',
                progress      INTEGER DEFAULT 0,
                total_count   INTEGER DEFAULT 0,
                success_count INTEGER DEFAULT 0,
                fail_count    INTEGER DEFAULT 0,
                error_message TEXT,
                started_at    INTEGER,
                finished_at   INTEGER,
                created_at    INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        // 2026-12-30 REL-7：generation_task 以前没有任何索引——按 (project_path, task_type) 查最新任务、
        // 按 (task_type, status) 收孤儿任务都是全表扫描/排序；补两枚复合索引。
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_generation_task_project_type ON generation_task(project_path, task_type, id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_generation_task_type_status ON generation_task(task_type, status)");

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS log_analysis_report (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                report_id           INTEGER UNIQUE,
                report_no           TEXT UNIQUE,
                user_id             TEXT,
                query_params        TEXT,
                log_message         TEXT,
                log_stack_trace     TEXT,
                filtered_stack_trace TEXT,
                error_type          TEXT,
                trace_id            TEXT,
                service_name        TEXT,
                log_summary         TEXT,
                error_summary       TEXT,
                root_cause          TEXT,
                fix_suggestions     TEXT,
                code_snippets       TEXT,
                status              TEXT DEFAULT 'pending',
                created_at          INTEGER DEFAULT (strftime('%s','now')),
                updated_at          INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS apm_session (
                id              TEXT PRIMARY KEY,
                project_path    TEXT NOT NULL,
                service_name    TEXT,
                target_port     INTEGER,
                status          TEXT DEFAULT 'CREATED',
                created_at      INTEGER DEFAULT (strftime('%s','now')),
                finished_at     INTEGER
            )
            """);

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS apm_span (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id      TEXT NOT NULL,
                trace_id        TEXT NOT NULL,
                span_id         TEXT NOT NULL,
                parent_span_id  TEXT,
                service_name    TEXT,
                operation_name  TEXT NOT NULL,
                span_kind       TEXT,
                start_time_ns   INTEGER NOT NULL,
                end_time_ns     INTEGER NOT NULL,
                status_code     TEXT,
                status_message  TEXT,
                attributes      TEXT,
                resource_attrs  TEXT,
                kg_node_id      TEXT,
                kg_match_level  INTEGER DEFAULT 3,
                created_at      INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_apm_span_trace ON apm_span(trace_id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_apm_span_session ON apm_span(session_id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_apm_span_created ON apm_span(created_at)");

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS apm_test_case (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                name         VARCHAR(200) NOT NULL,
                project_path VARCHAR(500) NOT NULL,
                entry_node_id VARCHAR(200),
                method       VARCHAR(10),
                url          VARCHAR(500),
                headers      TEXT,
                params       TEXT,
                body         TEXT,
                created_at   INTEGER DEFAULT (strftime('%s','now')),
                updated_at   INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_apm_test_case_project ON apm_test_case(project_path)");

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS glossary_term (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                project_path VARCHAR(500) NOT NULL,
                term         VARCHAR(100) NOT NULL,
                synonym      VARCHAR(100) NOT NULL,
                context      VARCHAR(200),
                created_at   INTEGER DEFAULT (strftime('%s','now')),
                updated_at   INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        // 迁移：旧表使用 wrong_term/correct_term，重命名为 term/synonym（REL-8：按迁移版本只跑一次）
        runMigrationOnce("sqlite-2026-12-glossary-column-rename", () -> {
            migrateGlossaryColumns(jdbcTemplate);
            return true;
        });

        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_glossary_project ON glossary_term(project_path)");

        // Task 1: Add fingerprint and analysis columns to log_analysis_report
        addLogAnalysisReportColumns(jdbcTemplate);

        // Task 2: Create log_error_embedding_map table for vector similarity tracking
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS log_error_embedding_map (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                report_id INTEGER NOT NULL,
                embedding_id TEXT NOT NULL,
                similarity_score REAL NOT NULL,
                matched_report_id INTEGER,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        log.info("[SQLite] Created log_error_embedding_map table");

        // Task 6: Create app_log_config table for scheduled log pulling
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS app_log_config (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                app_id TEXT NOT NULL UNIQUE,
                project_path TEXT NOT NULL,
                dsl_query TEXT NOT NULL,
                pull_interval_minutes INTEGER DEFAULT 10,
                enabled INTEGER DEFAULT 1,
                last_pull_at INTEGER,
                project_package_prefixes TEXT,
                created_at INTEGER DEFAULT (strftime('%s','now')),
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        log.info("[SQLite] Created app_log_config table");

        // Migration: Add project_package_prefixes column if upgrading from older schema
        try {
            jdbcTemplate.execute("ALTER TABLE app_log_config ADD COLUMN project_package_prefixes TEXT");
            log.info("[SQLite] Added project_package_prefixes column to app_log_config");
        } catch (Exception ignored) {
            // Column already exists
        }

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS remote_project (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                name                TEXT    NOT NULL,
                git_url             TEXT    NOT NULL,
                username            TEXT,
                encrypted_password  TEXT,
                branch              TEXT    DEFAULT 'main',
                local_path          TEXT,
                clone_status        TEXT    DEFAULT 'PENDING',
                last_sync_at        INTEGER,
                created_at          INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        // Add clone_error column if upgrading from older schema
        try {
            jdbcTemplate.execute("ALTER TABLE remote_project ADD COLUMN clone_error TEXT");
            log.info("[SQLite] Added clone_error column to remote_project");
        } catch (Exception ignored) {
            // Column already exists
        }

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS kg_schedule (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                project_path    TEXT    NOT NULL,
                cron_expression TEXT    NOT NULL,
                build_mode      TEXT    NOT NULL DEFAULT 'REUSE',
                enabled         INTEGER DEFAULT 1,
                last_run_at     INTEGER,
                next_run_at     INTEGER,
                created_at      INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        // 定时任务增强字段（幂等：列不存在才加）
        addColumnIfAbsent("kg_schedule", "git_pull_enabled", "INTEGER DEFAULT 0");
        addColumnIfAbsent("kg_schedule", "branch", "TEXT");
        addColumnIfAbsent("kg_schedule", "refresh_description", "INTEGER DEFAULT 0");
        addColumnIfAbsent("kg_schedule", "refresh_architecture", "INTEGER DEFAULT 0");

        // build_mode 迁移：老库 task_type(FULL/INCREMENTAL) → build_mode(REUSE/INCREMENTAL)
        addColumnIfAbsent("kg_schedule", "build_mode", "TEXT DEFAULT 'REUSE'");
        runMigrationOnce("sqlite-2026-12-kg-schedule-build-mode", () -> {
            migrateKgScheduleBuildMode();
            return true;
        });

        // 建图任务的阶段说明：图谱主体建完后任务保持 RUNNING，这里写明当前在跑向量还是架构现状聚合
        addColumnIfAbsent("generation_task", "current_step", "TEXT");

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS sys_user (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                username   TEXT    NOT NULL UNIQUE,
                password   TEXT    NOT NULL,
                role       TEXT    NOT NULL DEFAULT 'MEMBER',
                created_at INTEGER DEFAULT (strftime('%s','now')),
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        // v7.0 M1：邀请制账号——状态与一次性邀请令牌（激活时绑定项目，绑定关系随邀请落库）
        addColumnIfAbsent("sys_user", "status", "TEXT NOT NULL DEFAULT 'ACTIVE'");
        addColumnIfAbsent("sys_user", "invite_token", "TEXT");
        addColumnIfAbsent("sys_user", "invite_expires_at", "INTEGER");
        addColumnIfAbsent("sys_user", "invite_project_id", "TEXT");
        // 2026-12-15：姓名（以前只有用户名，成员之间只认得出一串账号名）；没填为 NULL，显示时退回用户名
        addColumnIfAbsent("sys_user", "display_name", "TEXT");

        // Seed root admin account (idempotent)
        seedRootAccount();

        // v6.0 team-platform：项目注册表（稳定 projectId 与服务器本地路径解耦）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS sys_project (
                id                 TEXT PRIMARY KEY,
                name               TEXT NOT NULL,
                codehub_url        TEXT,
                canonical_root     TEXT,
                git_branch_default TEXT DEFAULT 'master',
                created_by         TEXT,
                created_at         INTEGER DEFAULT (strftime('%s','now')),
                updated_at         INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // hiapm 多仓团队方案（2026-12-22）：团队 ↔ 仓库的多对多关系表。
        // sys_project 的三个旧字段保留为主仓兼容投影（旧版本/旧页面照常工作），本表是团队代码范围的权威来源。
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS sys_project_repository (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id          TEXT NOT NULL,
                repository_key      TEXT NOT NULL,
                repository_name     TEXT NOT NULL,
                codehub_url         TEXT,
                canonical_root      TEXT NOT NULL,
                git_branch_default  TEXT NOT NULL DEFAULT 'master',
                is_primary          INTEGER NOT NULL DEFAULT 0 CHECK (is_primary IN (0, 1)),
                source_group_app_id TEXT,
                created_at          INTEGER NOT NULL DEFAULT (strftime('%s','now')),
                updated_at          INTEGER NOT NULL DEFAULT (strftime('%s','now')),
                UNIQUE (project_id, repository_key),
                FOREIGN KEY (project_id) REFERENCES sys_project(id) ON DELETE CASCADE
            )
            """);
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_sys_project_repository_project ON sys_project_repository(project_id)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_sys_project_repository_root ON sys_project_repository(canonical_root)");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_sys_project_repository_group ON sys_project_repository(source_group_app_id)");
        jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_sys_project_repository_primary ON sys_project_repository(project_id) WHERE is_primary = 1");

        // v7.0 M1：项目可见性（PRIVATE 仅成员可见 / TEAM 全体登录成员可见）
        addColumnIfAbsent("sys_project", "visibility", "TEXT NOT NULL DEFAULT 'PRIVATE'");

        // hiapm 多仓团队方案（2026-12-22）：旧项目按 canonical_root 回填一条兼容主仓（幂等）。
        // 必须在 sys_project_repository 建表之后跑——旧库首启该表尚不存在，提前跑只会失败延后一次启动。
        // 兼容主仓回填保持每次启动执行：语句幂等且只扫 sys_project（轻量），
        // 可覆盖「旧版本又创建了旧格式项目」的场景（T12 启动迁移幂等测试锁住该行为）。
        migrateProjectRepositories(jdbcTemplate);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS sys_project_member (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id TEXT NOT NULL,
                user_id    INTEGER NOT NULL,
                role       TEXT NOT NULL DEFAULT 'MEMBER',
                created_at INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (project_id, user_id)
            )
            """);
        // v7.0 M1：成员审批状态（必须在 sys_project_member 建表之后加列，全新库才成立）
        addColumnIfAbsent("sys_project_member", "status", "TEXT NOT NULL DEFAULT 'APPROVED'");
        log.info("[SQLite] Created sys_project / sys_project_member tables");

        // v7.0 M1.3：issue 核心——五态 + 优先级/标签/自定义属性/列定义/时间线
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                identifier         INTEGER NOT NULL,
                project_id         TEXT NOT NULL,
                type               TEXT NOT NULL DEFAULT 'task',
                title              TEXT NOT NULL,
                description        TEXT DEFAULT '',
                status             TEXT NOT NULL DEFAULT 'todo',
                priority           TEXT DEFAULT 'medium',
                assignee_id        INTEGER,
                reporter           TEXT,
                evidence_source    TEXT,
                evidence_location  TEXT,
                evidence_severity  TEXT,
                evidence_root_cause TEXT,
                parent_id          INTEGER,
                revision           INTEGER NOT NULL DEFAULT 1,
                created_at         INTEGER DEFAULT (strftime('%s','now')),
                updated_at         INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (project_id, identifier)
            )
            """);
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_team_issue_project_status ON team_issue(project_id, status)");
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_label (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id TEXT NOT NULL,
                name       TEXT NOT NULL,
                color      TEXT DEFAULT '#909399',
                UNIQUE (project_id, name)
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue_label (
                issue_id INTEGER NOT NULL,
                label_id INTEGER NOT NULL,
                PRIMARY KEY (issue_id, label_id)
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_column_def (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id TEXT NOT NULL,
                name       TEXT NOT NULL,
                type       TEXT NOT NULL DEFAULT 'text',
                options    TEXT DEFAULT '[]',
                sort_order INTEGER NOT NULL DEFAULT 0
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue_property (
                issue_id INTEGER NOT NULL,
                def_id   INTEGER NOT NULL,
                value    TEXT,
                PRIMARY KEY (issue_id, def_id)
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue_event (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                issue_id   INTEGER NOT NULL,
                actor      TEXT,
                kind       TEXT NOT NULL,
                from_value TEXT,
                to_value   TEXT,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M1.4：issue 依赖关系（blocked_by/duplicates/related）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue_relation (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                from_id    INTEGER NOT NULL,
                to_id      INTEGER NOT NULL,
                kind       TEXT NOT NULL DEFAULT 'blocked_by',
                created_at INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (from_id, to_id, kind)
            )
            """);
        // v7.0 M1.5：评论（Markdown + revision 防覆盖）与附件（文件系统 + 元数据）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue_comment (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                issue_id   INTEGER NOT NULL,
                author     TEXT,
                body       TEXT NOT NULL,
                revision   INTEGER NOT NULL DEFAULT 1,
                edited_at  INTEGER,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_issue_attachment (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                issue_id   INTEGER NOT NULL,
                comment_id INTEGER,
                name       TEXT NOT NULL,
                size       INTEGER,
                path       TEXT NOT NULL,
                mime       TEXT,
                uploader   TEXT,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M1.6：保存视图（本人可见；筛选条件 JSON 落库）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_saved_view (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                owner      TEXT NOT NULL,
                name       TEXT NOT NULL,
                filters    TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER DEFAULT (strftime('%s','now')),
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M1.7：技术债迁移映射（workbench_item.id ↔ team_issue.id，幂等迁移用）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_debt_issue_map (
                debt_id          INTEGER PRIMARY KEY,
                issue_id         INTEGER NOT NULL,
                issue_identifier INTEGER NOT NULL,
                project_path     TEXT,
                created_at       INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M1.8：站内收件箱（四类事件 + @提及；WeLink/邮件推送经 integrations 渠道，见 1.9）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_notification (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id    INTEGER NOT NULL,
                type       TEXT NOT NULL,
                issue_id   INTEGER,
                task_id    INTEGER,
                body       TEXT,
                read_at    INTEGER,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_team_notification_user ON team_notification(user_id, read_at)");
        // v7.0 M1.9：渠道投递记录（WeLink/邮件桩的模拟件落这里；真机推送在 M3 换实现）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_notification_delivery (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                channel    TEXT NOT NULL,
                type       TEXT NOT NULL,
                body       TEXT,
                deep_link  TEXT,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M2.1：运行时协议 v1（状态机与常量照 design 2.1）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_runtime (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                owner              TEXT,
                name               TEXT NOT NULL,
                version            TEXT,
                token_hash         TEXT,
                status             TEXT NOT NULL DEFAULT 'ONLINE',
                last_seen_at       INTEGER,
                created_at         INTEGER DEFAULT (strftime('%s','now'))
            )
            """);

        // v7.0 M2.3：运行时令牌 30 天过期列（team_runtime 已建表，可立即加列）
        addColumnIfAbsent("team_runtime", "token_expires_at", "INTEGER");
        // v7.0 M5.7：运行时执行位置（local 本机 / remote 远程环境 / platform 平台内置）
        addColumnIfAbsent("team_runtime", "location", "TEXT DEFAULT 'local'");
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_task (
                id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                agent_id           INTEGER,
                runtime_id         INTEGER,
                issue_id           INTEGER,
                status             TEXT NOT NULL DEFAULT 'queued',
                task_token_hash    TEXT,
                dispatched_at      INTEGER,
                lease_expires_at   INTEGER,
                started_at         INTEGER,
                last_heartbeat_at  INTEGER,
                grace_deadline_at  INTEGER,
                cancel_requested   INTEGER DEFAULT 0,
                failure_reason     TEXT,
                prior_task_id      INTEGER,
                created_at         INTEGER DEFAULT (strftime('%s','now')),
                updated_at         INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M2.3：任务令牌 24h 过期列（必须在 team_task 建表之后加列，全新库才成立）
        addColumnIfAbsent("team_task", "task_token_expires_at", "INTEGER");
        // v7.0 M5.3：issue 小队归属列（必须在 team_issue 建表之后加列）
        addColumnIfAbsent("team_issue", "squad_id", "INTEGER");
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_task_message (
                id                INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id           INTEGER NOT NULL,
                seq               INTEGER NOT NULL,
                type              TEXT NOT NULL,
                content           TEXT,
                output_truncated  INTEGER DEFAULT 0,
                created_at        INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (task_id, seq)
            )
            """);

        // v7.0 M2.4：tool_result 截断的全量内容列（8k 预览进 content，全量进 content_full）
        addColumnIfAbsent("team_task_message", "content_full", "TEXT");
        // 2026-12-22（Piora 内核借鉴 P3）：调度/唤醒投递的幂等键——同任务同键只写一条系统消息，崩溃恢复按它对账
        addColumnIfAbsent("team_task_message", "dedup_key", "TEXT");
        jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_team_task_message_dedup ON team_task_message(task_id, dedup_key)");
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_task_usage (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id     INTEGER NOT NULL,
                model       TEXT,
                in_tokens   INTEGER,
                out_tokens  INTEGER,
                duration_ms INTEGER,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // 2026-12-22（Piora 内核借鉴 P1）：工具门禁——每次工具调用一条审计（pi 侧 tool_call 钩子执行前打审计行，
        // 后端转发落库）；ask/review 模式拦下的调用另建审批单（批准按「工具+参数指纹」生效）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS agent_tool_audit (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id  TEXT NOT NULL,
                flow        TEXT,
                tool        TEXT NOT NULL,
                fingerprint TEXT NOT NULL,
                phase       TEXT NOT NULL,
                error       INTEGER DEFAULT 0,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS agent_tool_approval (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id  TEXT NOT NULL,
                tool        TEXT NOT NULL,
                fingerprint TEXT NOT NULL,
                status      TEXT NOT NULL DEFAULT 'pending',
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // 2026-12-22（Piora 内核借鉴 P2）：文件改动账——护栏在 write/edit 前后捕获内容，跑完导入这里，交付审查用
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS agent_file_change (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                flow       TEXT,
                path       TEXT NOT NULL,
                before     TEXT,
                after      TEXT,
                added      INTEGER DEFAULT 0,
                removed    INTEGER DEFAULT 0,
                created_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // 2026-12-22（Piora 内核借鉴 E1/E2）：计划账——模型提交的计划落版本化文档 + 审批单，验收标准带证据字段
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS agent_plan (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id    TEXT NOT NULL,
                flow          TEXT,
                version       INTEGER NOT NULL,
                plan_md       TEXT,
                steps_json    TEXT,
                goal_json     TEXT,
                status        TEXT NOT NULL DEFAULT 'pending',
                reject_reason TEXT,
                created_at    INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // 2026-12-15：成员申请建团队项目（普通成员没有建项目的权限，申请后由管理员审批；
        // 通过时管理员照着申请去建项目，建完把 projectId 回填，申请人自动成为项目成员）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_project_request (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                project_name TEXT NOT NULL,
                reason       TEXT,
                requester_id INTEGER NOT NULL,
                status       TEXT NOT NULL DEFAULT 'PENDING',
                decided_by   TEXT,
                decided_at   INTEGER,
                comment      TEXT,
                project_id   TEXT,
                created_at   INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M2.2：agent 配置（指令/模型/技能绑定/Access/并发上限/运行时绑定）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_agent (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                owner          TEXT NOT NULL,
                name           TEXT NOT NULL,
                instructions   TEXT,
                model          TEXT,
                skills         TEXT DEFAULT '[]',
                access         TEXT NOT NULL DEFAULT 'OWNER',
                runtime_id     INTEGER,
                max_concurrent INTEGER NOT NULL DEFAULT 1,
                created_at     INTEGER DEFAULT (strftime('%s','now')),
                updated_at     INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M2.5：issue 唤醒规则（8 类条件，上限 32/issue；done 后全部关闭）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_wakeup (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                issue_id    INTEGER NOT NULL,
                kind        TEXT NOT NULL,
                condition   TEXT NOT NULL DEFAULT '{}',
                instruction TEXT,
                agent_id    INTEGER,
                active      INTEGER NOT NULL DEFAULT 1,
                last_fired_at INTEGER,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M2.5：平台级定时自动化（一次性/周期，可暂停/删除，执行记录保留）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_schedule (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                name        TEXT NOT NULL,
                work_kind   TEXT NOT NULL,
                trigger_kind TEXT NOT NULL,
                condition   TEXT NOT NULL DEFAULT '{}',
                agent_id    INTEGER,
                issue_id    INTEGER,
                active      INTEGER NOT NULL DEFAULT 1,
                last_run_at INTEGER,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_schedule_run (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                schedule_id INTEGER NOT NULL,
                task_id     INTEGER,
                status      TEXT NOT NULL DEFAULT 'fired',
                note        TEXT,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M2.6：CodeHub MR webhook 配置 + 投递幂等（签名校验在服务层）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_webhook (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id  TEXT NOT NULL,
                secret      TEXT NOT NULL,
                events      TEXT NOT NULL DEFAULT 'merge_request',
                active      INTEGER NOT NULL DEFAULT 1,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_webhook_delivery (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                webhook_id  INTEGER NOT NULL,
                event_uuid  TEXT NOT NULL,
                kind        TEXT,
                issue_id    INTEGER,
                created_at  INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (webhook_id, event_uuid)
            )
            """);
        // v7.0 M2.9：HiSi 运行时 SDD 链现场（人工门等待/恢复；每 issue 一条）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_runtime_chain (
                id               INTEGER PRIMARY KEY AUTOINCREMENT,
                issue_id         INTEGER NOT NULL UNIQUE,
                agent_id         INTEGER,
                stage            TEXT NOT NULL,
                state_json       TEXT NOT NULL DEFAULT '{}',
                gate_posted_at   INTEGER,
                last_reminded_at INTEGER,
                updated_at       INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M4.1：团队技能库（agent 经 team_agent.skills JSON 绑定技能名）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_skill (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                name        TEXT NOT NULL UNIQUE,
                description TEXT,
                content     TEXT,
                version     INTEGER NOT NULL DEFAULT 1,
                created_by  TEXT,
                created_at  INTEGER DEFAULT (strftime('%s','now')),
                updated_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M4.2：统一会话（平台会话 + 运行时 CLI 会话，仅本人可见）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_session (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                owner       TEXT NOT NULL,
                kind        TEXT NOT NULL,
                title       TEXT,
                task_id     INTEGER,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M5.3：小队（项目内组织单元；issue 归属 + 按小队过滤；解散回落）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_squad (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id  TEXT NOT NULL,
                name        TEXT NOT NULL,
                lead_id     INTEGER,
                created_at  INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (project_id, name)
            )
            """);
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_squad_member (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                squad_id    INTEGER NOT NULL,
                user_id     INTEGER NOT NULL,
                created_at  INTEGER DEFAULT (strftime('%s','now')),
                UNIQUE (squad_id, user_id)
            )
            """);
        // v7.0 M5.4：项目级协作文档（Markdown + @#N 引用 issue + revision 防覆盖）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_doc (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id  TEXT NOT NULL,
                title       TEXT NOT NULL,
                content     TEXT,
                author      TEXT,
                revision    INTEGER NOT NULL DEFAULT 1,
                created_at  INTEGER DEFAULT (strftime('%s','now')),
                updated_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M5.5：插件系统（上传/安装/版本/启用禁用；agent 经 team_agent.plugins JSON 绑定加载）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_plugin (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                name        TEXT NOT NULL UNIQUE,
                version     INTEGER NOT NULL DEFAULT 1,
                content     TEXT,
                enabled     INTEGER NOT NULL DEFAULT 1,
                created_by  TEXT,
                created_at  INTEGER DEFAULT (strftime('%s','now')),
                updated_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // team_agent 的插件绑定列（必须在 team_agent 建表之后加列）
        addColumnIfAbsent("team_agent", "plugins", "TEXT");
        // v7.0 M5.6：席位配额（单行限额；占用 = 活跃账号数）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_seat_quota (
                id          INTEGER PRIMARY KEY,
                seat_limit  INTEGER NOT NULL DEFAULT 100,
                updated_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // v7.0 M5.8：多工作区（项目归属工作区；跨工作区隔离沿用项目可见性/成员门）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS team_workspace (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                name        TEXT NOT NULL UNIQUE,
                created_at  INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        // sys_project 的工作区归属列（必须在 sys_project 建表之后加列）
        addColumnIfAbsent("sys_project", "workspace_id", "INTEGER");
        log.info("[SQLite] Created team_issue / label / column_def / property / event / relation / comment / attachment / saved_view / debt_map / notification / delivery / runtime / task / agent tables");

        // Task 75: Project grouping by appId
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS project_group (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                app_id TEXT NOT NULL,
                app_name TEXT NOT NULL,
                project_paths TEXT NOT NULL,
                description TEXT,
                created_at INTEGER DEFAULT (strftime('%s','now')),
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_project_group_app_id ON project_group(app_id)");
        log.info("[SQLite] Created project_group table");

        // Task 74: Project name grouping by pattern
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS project_name_group (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                group_name TEXT NOT NULL,
                group_pattern TEXT NOT NULL,
                project_names TEXT NOT NULL,
                description TEXT,
                created_at INTEGER DEFAULT (strftime('%s','now')),
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_project_name_group_name ON project_name_group(group_name)");
        log.info("[SQLite] Created project_name_group table");

        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS architecture_diagnosis_snapshot (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                scope         TEXT NOT NULL,
                health_score  INTEGER,
                grade         TEXT,
                high_count    INTEGER,
                medium_count  INTEGER,
                low_count     INTEGER,
                report_json   TEXT,
                created_at    TEXT DEFAULT (datetime('now','localtime'))
            )
            """);
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_arch_diag_snapshot_scope ON architecture_diagnosis_snapshot(scope)");
        log.info("[SQLite] Created architecture_diagnosis_snapshot table");

        // 垂直领域命名缓存：领域词 → LLM 命名结果（点「实时生成/刷新」时清空重算）
        jdbcTemplate.execute("""
            CREATE TABLE IF NOT EXISTS vertical_domain_name (
                domain_word  TEXT PRIMARY KEY,
                name         TEXT NOT NULL,
                created_at   INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        log.info("[SQLite] Created vertical_domain_name table");

        // v8：身份模型增量 schema（project_key / repo_id / path_id_mapping / v8_meta / 路径键表新列，幂等）
        com.huawei.hisi.v8.V8Schema.ensureSchema(jdbcTemplate);

        log.info("[SQLite] Schema initialization complete - 18 tables ensured");
    }

    // ==================== 迁移版本（REL-8，2026-12-30） ====================

    /** 该迁移是否已执行并记录。 */
    boolean isMigrationApplied(String id) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM schema_migration WHERE id = ?", Integer.class, id);
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 记录迁移已执行。 */
    void markMigrationApplied(String id) {
        try {
            jdbcTemplate.update("INSERT OR IGNORE INTO schema_migration(id) VALUES (?)", id);
        } catch (Exception e) {
            log.warn("[SQLite] 记录迁移版本失败: {}", id);
        }
    }

    /**
     * 一次性迁移按版本守卫：已记录过则跳过；执行返回 true 才记录版本（返回 false/抛异常则下次启动重试）。
     */
    void runMigrationOnce(String id, java.util.function.BooleanSupplier migration) {
        if (isMigrationApplied(id)) {
            log.debug("[SQLite] 迁移 {} 已执行过，跳过", id);
            return;
        }
        boolean ok;
        try {
            ok = migration.getAsBoolean();
        } catch (Exception e) {
            log.warn("[SQLite] 迁移 {} 异常（下次启动重试）: {}", id, e.getMessage());
            ok = false;
        }
        if (ok) {
            markMigrationApplied(id);
        } else {
            log.warn("[SQLite] 迁移 {} 未完成，下次启动重试", id);
        }
    }

    /** 幂等加列：列不存在才 ALTER TABLE ADD COLUMN */
    private void addColumnIfAbsent(String table, String column, String definition) {        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pragma_table_info(?) WHERE name = ?",
                Integer.class, table, column);
            if (count == null || count == 0) {
                jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
            }
        } catch (Exception e) {
            log.warn("[SQLite] addColumnIfAbsent failed: {}.{}", table, column);
        }
    }

    /** 老库 task_type → build_mode 回填；新库无 task_type 列时 UPDATE 抛错忽略 */
    /**
     * hiapm 多仓团队方案（2026-12-22）：把旧单仓项目回填为一条兼容主仓关系。
     * repository_key = 规范化 canonical_root 的 SHA-256（稳定、不依赖展示名），重复启动不产生重复记录；
     * 只回填「旧字段非空且关系表里还没有该项目记录」的项目，不自动把 project_group 绑到同名团队（避免误关联）。
     */
    private boolean migrateProjectRepositories(JdbcTemplate jdbcTemplate) {
        try {
            List<Map<String, Object>> legacy = jdbcTemplate.queryForList(
                    "SELECT id, name, codehub_url, canonical_root, git_branch_default FROM sys_project "
                            + "WHERE canonical_root IS NOT NULL AND TRIM(canonical_root) <> ''");
            int backfilled = 0;
            for (Map<String, Object> row : legacy) {
                String projectId = String.valueOf(row.get("id"));
                String root = TeamProjectRepositoryService.normalizeRoot(String.valueOf(row.get("canonical_root")));
                Integer existing = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM sys_project_repository WHERE project_id = ?", Integer.class, projectId);
                if (existing != null && existing > 0) {
                    continue;
                }
                String key = TeamProjectRepositoryService.repositoryKeyOf(root);
                String name = String.valueOf(row.get("name"));
                jdbcTemplate.update("""
                        INSERT OR IGNORE INTO sys_project_repository
                            (project_id, repository_key, repository_name, codehub_url, canonical_root, git_branch_default, is_primary)
                        VALUES (?, ?, ?, ?, ?, ?, 1)
                        """, projectId, key, name, row.get("codehub_url"), root,
                        row.get("git_branch_default") == null ? "master" : String.valueOf(row.get("git_branch_default")));
                backfilled++;
            }
            if (backfilled > 0) {
                log.info("[SQLite] 多仓团队迁移：旧单仓项目回填兼容主仓 {} 条", backfilled);
            }
            return true;
        } catch (Exception e) {
            log.warn("[SQLite] 多仓团队迁移失败（下次启动重试）: {}", e.getMessage());
            return false;
        }
    }

    private void migrateKgScheduleBuildMode() {        try {
            jdbcTemplate.execute("""
                UPDATE kg_schedule SET build_mode = CASE task_type
                    WHEN 'INCREMENTAL' THEN 'INCREMENTAL'
                    ELSE 'REUSE'
                END
                WHERE (build_mode IS NULL OR build_mode = '') AND task_type IS NOT NULL
                """);
            log.info("[SQLite] Migrated kg_schedule: task_type → build_mode");
        } catch (Exception ignored) {
            // task_type 列不存在（新库），忽略
        }
    }

    private void migrateGlossaryColumns(JdbcTemplate jdbcTemplate) {
        try {
            // 检查是否存在旧列名 wrong_term，如有则重命名
            jdbcTemplate.execute("ALTER TABLE glossary_term RENAME COLUMN wrong_term TO term");
            log.info("[SQLite] Migrated glossary_term: wrong_term → term");
        } catch (Exception ignored) {
            // 列不存在或已迁移，忽略
        }
        try {
            jdbcTemplate.execute("ALTER TABLE glossary_term RENAME COLUMN correct_term TO synonym");
            log.info("[SQLite] Migrated glossary_term: correct_term → synonym");
        } catch (Exception ignored) {
            // 列不存在或已迁移，忽略
        }
    }

    /**
     * Task 1: Add fingerprint and analysis columns to log_analysis_report
     * Task 71: Add configId and appId for grouping reports by scheduled task
     */
    private void addLogAnalysisReportColumns(JdbcTemplate jdbcTemplate) {
        String[] columns = {
            "ALTER TABLE log_analysis_report ADD COLUMN error_fingerprint TEXT DEFAULT ''",
            "ALTER TABLE log_analysis_report ADD COLUMN embedding_id TEXT",
            "ALTER TABLE log_analysis_report ADD COLUMN similarity_threshold REAL DEFAULT 0.85",
            "ALTER TABLE log_analysis_report ADD COLUMN analysis_status VARCHAR(20) DEFAULT 'pending'",
            "ALTER TABLE log_analysis_report ADD COLUMN occurrence_count INTEGER DEFAULT 1",
            "ALTER TABLE log_analysis_report ADD COLUMN root_cause_text TEXT",
            "ALTER TABLE log_analysis_report ADD COLUMN fix_suggestion_text TEXT",
            "ALTER TABLE log_analysis_report ADD COLUMN config_id INTEGER",
            "ALTER TABLE log_analysis_report ADD COLUMN app_id TEXT"
        };
        for (String columnSql : columns) {
            try {
                jdbcTemplate.execute(columnSql);
                log.info("[SQLite] Added column to log_analysis_report: {}", columnSql.split("ADD COLUMN ")[1].split(" ")[0]);
            } catch (Exception ignored) {
                // Column already exists
            }
        }
    }

    /**
     * 首次启动时创建管理员账号 root。初始口令取配置 {@code hisi.auth.root-password}（环境变量 HISI_ROOT_PASSWORD）；
     * 没配置时生成一次性随机口令并打印在启动日志里。仓库是公开的，代码里不放固定的初始口令。
     */
    void seedRootAccount() {
        Integer rootCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sys_user WHERE username = 'root'", Integer.class);
        if (rootCount != null && rootCount == 0) {
            boolean generated = rootPassword == null || rootPassword.isBlank();
            String initialPassword = generated ? randomPassword() : rootPassword;
            jdbcTemplate.update(
                    "INSERT INTO sys_user (username, password, role) VALUES ('root', ?, 'ADMIN')",
                    passwordEncoder.encode(initialPassword));
            if (generated) {
                log.warn("[SQLite] Seeded root admin account with a one-time random password: {} "
                        + "— log in and change it, or set hisi.auth.root-password (HISI_ROOT_PASSWORD)", initialPassword);
            } else {
                log.info("[SQLite] Seeded root admin account");
            }
        }
    }

    private static String randomPassword() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
