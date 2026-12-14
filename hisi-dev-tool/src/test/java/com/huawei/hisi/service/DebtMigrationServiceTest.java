package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.workbench.event.WorkbenchItemsSyncedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 技术债迁移（v7.0 M1.7）：workbench_item 全量映射、五态映射、幂等、旧表不删、汇总后补映射。
 * 真实内存 SQLite。
 */
class DebtMigrationServiceTest {

    private JdbcTemplate jdbc;
    private DebtMigrationService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT, status TEXT DEFAULT 'ACTIVE', created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))",
                """
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, codehub_url TEXT,
                    canonical_root TEXT, git_branch_default TEXT DEFAULT 'master',
                    created_by TEXT, created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')), visibility TEXT DEFAULT 'PRIVATE')
                """,
                "CREATE TABLE sys_project_member (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, user_id INTEGER, role TEXT DEFAULT 'MEMBER', status TEXT DEFAULT 'APPROVED', created_at INTEGER, UNIQUE(project_id, user_id))",
                """
                CREATE TABLE workbench_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, item_key TEXT UNIQUE NOT NULL,
                    source TEXT NOT NULL, project_path TEXT NOT NULL, title TEXT NOT NULL,
                    location TEXT, severity TEXT DEFAULT 'P2', status TEXT DEFAULT 'NEW',
                    confidence TEXT, chain_status TEXT, why TEXT, suggestion TEXT,
                    evidence_json TEXT, source_ref_json TEXT, occurrence_count INTEGER DEFAULT 1,
                    first_seen_at INTEGER, last_seen_at INTEGER, created_at INTEGER, updated_at INTEGER)
                """,
                """
                CREATE TABLE team_issue (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, identifier INTEGER NOT NULL,
                    project_id TEXT NOT NULL, type TEXT NOT NULL DEFAULT 'task',
                    title TEXT NOT NULL, description TEXT DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'todo', priority TEXT DEFAULT 'medium',
                    assignee_id INTEGER, reporter TEXT,
                    evidence_source TEXT, evidence_location TEXT,
                    evidence_severity TEXT, evidence_root_cause TEXT,
                    parent_id INTEGER, revision INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, identifier))
                """,
                "CREATE TABLE team_label (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, name TEXT, color TEXT, UNIQUE(project_id,name))",
                "CREATE TABLE team_issue_label (issue_id INTEGER, label_id INTEGER, PRIMARY KEY (issue_id, label_id))",
                "CREATE TABLE team_issue_relation (id INTEGER PRIMARY KEY AUTOINCREMENT, from_id INTEGER, to_id INTEGER, kind TEXT DEFAULT 'blocked_by', created_at INTEGER, UNIQUE(from_id,to_id,kind))",
                """
                CREATE TABLE team_issue_event (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER, actor TEXT,
                    kind TEXT, from_value TEXT, to_value TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_debt_issue_map (
                    debt_id INTEGER PRIMARY KEY, issue_id INTEGER NOT NULL,
                    issue_identifier INTEGER NOT NULL, project_path TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_notification (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL,
                    type TEXT NOT NULL, issue_id INTEGER, task_id INTEGER, body TEXT,
                    read_at INTEGER, created_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        service = new DebtMigrationService(jdbc, new IssueRepository(jdbc), new ProjectRepository(jdbc), new NotificationService(jdbc, new UserRepository(jdbc), new ProjectRepository(jdbc), List.of(), null));
    }

    private void seedItem(String key, String source, String path, String severity, String status) {
        jdbc.update("""
                INSERT INTO workbench_item (item_key, source, project_path, title, location, severity, status, why, suggestion)
                VALUES (?, ?, ?, ?, 'loc', ?, ?, '根因', '建议')
                """, key, source, path, key + "标题", severity, status);
    }

    @Test
    @DisplayName("全量映射：五态映射/证据落位/项目承接/map 记录/旧表不删；二次运行幂等")
    void fullMigrationIsIdempotentAndPreservesOldTable() {
        seedItem("k1", "log", "D:/proj/demo", "P0", "NEW");
        seedItem("k2", "arch_rule", "D:/proj/demo", "P1", "RUNNING");
        seedItem("k3", "arch_ai", "D:/other", "P2", "WAITING");
        seedItem("k4", "log", "D:/other", "P0", "DONE");
        seedItem("k5", "log", "D:/other", "P1", "FAILED");
        seedItem("k6", "arch_ai", "D:/other", "P2", "IGNORED");

        int migrated = service.migrate();
        assertEquals(6, migrated);

        IssueRepository issues = new IssueRepository(jdbc);
        List<com.huawei.hisi.model.TeamIssue> debts = issues.listDebt(null, null, null, null);
        assertEquals(6, debts.size());
        // 五态映射
        assertEquals("todo", debtByTitle(debts, "k1标题").status());
        assertEquals("in_progress", debtByTitle(debts, "k2标题").status());
        assertEquals("in_review", debtByTitle(debts, "k3标题").status());
        assertEquals("done", debtByTitle(debts, "k4标题").status());
        assertEquals("todo", debtByTitle(debts, "k5标题").status());
        assertEquals("done", debtByTitle(debts, "k6标题").status());
        // 证据落位 + 优先级
        com.huawei.hisi.model.TeamIssue k1 = debtByTitle(debts, "k1标题");
        assertEquals("log", k1.evidenceSource());
        assertEquals("loc", k1.evidenceLocation());
        assertEquals("P0", k1.evidenceSeverity());
        assertEquals("根因", k1.evidenceRootCause());
        assertEquals("urgent", k1.priority());
        assertEquals("debt", k1.type());

        // 项目承接：D:/proj/demo 与 D:/other 各一个注册表项目
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_project WHERE canonical_root IN ('D:/proj/demo','D:/other')", Integer.class));

        // map 记录
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM team_debt_issue_map", Integer.class));

        // 旧表不删
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM workbench_item", Integer.class));

        // 幂等
        assertEquals(0, service.migrate());
        assertEquals(6, issues.listDebt(null, null, null, null).size());

        // 已存在注册表项目（canonical_root 匹配）时复用
        ProjectRepository projects = new ProjectRepository(jdbc);
        Project existing = projects.findAll().stream()
                .filter(p -> "D:/other".equals(p.canonicalRoot())).findFirst().orElseThrow();
        seedItem("k7", "log", "D:/other", "P2", "NEW");
        assertEquals(1, service.migrate());
        assertEquals(2, projects.findAll().size(), "复用既有项目，不新建");
    }

    @Test
    @DisplayName("启动后新增的待办：汇总落库事件触发补映射（无需重启）；重复触发不重复建 issue")
    void syncEventMapsNewItemsWithoutRestart() {
        seedItem("k1", "log", "D:/proj/demo", "P0", "NEW");
        assertEquals(1, service.migrate(), "启动时的全量映射");
        IssueRepository issues = new IssueRepository(jdbc);

        // 运行期间新产生的待办（日志分析 / 架构分析 / 内网同步写入 workbench_item）
        seedItem("k2", "arch_ai", "D:/proj/demo", "P1", "NEW");
        service.onWorkbenchItemsSynced(new WorkbenchItemsSyncedEvent(1));

        List<com.huawei.hisi.model.TeamIssue> debts = issues.listDebt(null, null, null, null);
        assertEquals(2, debts.size());
        com.huawei.hisi.model.TeamIssue k2 = debtByTitle(debts, "k2标题");
        assertEquals("todo", k2.status());
        assertEquals("arch_ai", k2.evidenceSource());
        assertEquals("high", k2.priority());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM team_debt_issue_map", Integer.class));

        // 下一轮汇总没有新增：事件照样到达，但不能重复映射
        service.onWorkbenchItemsSynced(new WorkbenchItemsSyncedEvent(0));
        assertEquals(2, issues.listDebt(null, null, null, null).size());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM team_debt_issue_map", Integer.class));
    }

    @Test
    @DisplayName("无 workbench_item 表时静默跳过")
    void skipsWhenTableMissing() {
        jdbc.execute("DROP TABLE workbench_item");
        assertEquals(0, service.migrate());
        assertTrue(true);
    }

    private com.huawei.hisi.model.TeamIssue debtByTitle(List<com.huawei.hisi.model.TeamIssue> issues, String title) {
        return issues.stream().filter(i -> title.equals(i.title())).findFirst().orElseThrow();
    }
}
