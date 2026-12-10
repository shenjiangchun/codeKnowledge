package com.huawei.hisi.repository;

import com.huawei.hisi.model.TeamIssue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue 核心仓储（v7.0 M1.3）：真实内存 SQLite。
 * 覆盖：项目内序号、状态流转 revision 防覆盖、标签挂接、列定义 CRUD、属性、时间线。
 */
class IssueRepositoryTest {

    private JdbcTemplate jdbc;
    private IssueRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT)",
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
                "CREATE TABLE team_column_def (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, name TEXT, type TEXT DEFAULT 'text', options TEXT DEFAULT '[]', sort_order INTEGER DEFAULT 0)",
                "CREATE TABLE team_issue_property (issue_id INTEGER, def_id INTEGER, value TEXT, PRIMARY KEY (issue_id, def_id))",
                """
                CREATE TABLE team_issue_event (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER, actor TEXT,
                    kind TEXT, from_value TEXT, to_value TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        repository = new IssueRepository(jdbc);
    }

    @Test
    @DisplayName("创建 issue：项目内序号递增、状态默认 todo、时间线记录 created 事件")
    void createSequencesIdentifierAndRecordsEvent() {
        TeamIssue a = repository.create("p1", "task", "第一单", null, "medium", "alice", null);
        TeamIssue b = repository.create("p1", "task", "第二单", null, "high", "bob", null);
        TeamIssue other = repository.create("p2", "task", "别项目", null, "medium", "alice", null);

        assertEquals(1, a.identifier());
        assertEquals(2, b.identifier());
        assertEquals(1, other.identifier(), "序号按项目独立");
        assertEquals("todo", a.status());
        assertEquals(1, repository.listEvents(a.id()).size());
        assertEquals("created", repository.listEvents(a.id()).get(0).kind());
    }

    @Test
    @DisplayName("状态流转：revision 防覆盖——旧 revision 提交 409 语义（返回 false）；事件由控制器层记录")
    void statusFlowRequiresFreshRevision() {
        TeamIssue a = repository.create("p1", "task", "流转", null, "medium", "alice", null);
        assertTrue(repository.setStatus(a.id(), a.revision(), "in_progress"));
        // 旧 revision 再提交失败
        assertFalse(repository.setStatus(a.id(), a.revision(), "done"));
        TeamIssue fresh = repository.findById(a.id()).orElseThrow();
        assertEquals("in_progress", fresh.status());
        assertEquals(a.revision() + 1, fresh.revision());
        assertTrue(repository.setStatus(a.id(), fresh.revision(), "done"));
        assertEquals(1, repository.listEvents(a.id()).size(), "仓储层只落 created 事件（status 事件由控制器带 actor 记录）");
    }

    @Test
    @DisplayName("标签：创建/挂接/随 issue 读取；列定义：创建/列表/删除")
    void labelsAndColumnDefs() {
        TeamIssue a = repository.create("p1", "task", "标签单", null, "medium", "alice", null);
        IssueRepository.Label red = repository.createLabel("p1", "紧急", "#ff0000");
        IssueRepository.Label blue = repository.createLabel("p1", "蓝图", "#0000ff");

        repository.setIssueLabels(a.id(), List.of(red.id(), blue.id()));
        TeamIssue reloaded = repository.findById(a.id()).orElseThrow();
        assertEquals(List.of("紧急", "蓝图"), reloaded.labels(), "标签按名称排序（SQLite BINARY 序）");

        IssueRepository.ColumnDef col = repository.createColumnDef("p1", "环境", "select", "[\"dev\",\"prod\"]", 1);
        assertEquals(1, repository.listColumnDefs("p1").size());
        repository.upsertProperty(a.id(), col.id(), "prod");
        assertEquals(1, repository.listProperties(a.id()).size());
        assertEquals("prod", repository.listProperties(a.id()).get(0).value());

        assertTrue(repository.deleteColumnDef(col.id(), "p1"));
        assertEquals(0, repository.listColumnDefs("p1").size());
        assertEquals(0, repository.listProperties(a.id()).size(), "删列级联清属性");
    }

    @Test
    @DisplayName("列表过滤：按状态过滤")
    void listFiltersByStatus() {
        TeamIssue a = repository.create("p1", "task", "待办", null, "medium", "alice", null);
        TeamIssue b = repository.create("p1", "task", "进行中", null, "medium", "alice", null);
        repository.setStatus(b.id(), b.revision(), "in_progress");

        assertEquals(2, repository.listByProject("p1", null).size());
        assertEquals(1, repository.listByProject("p1", "in_progress").size());
        assertEquals(0, repository.listByProject("p2", null).size());
    }
}
