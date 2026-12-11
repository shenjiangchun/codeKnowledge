package com.huawei.hisi.repository;

import com.huawei.hisi.model.TeamIssue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * issue 关键字检索（v7.0 体验补全）：issue 选择器 / 列表搜索框的数据源——
 * 标题前缀优先、序号与 id 精确命中、描述也搜、项目隔离、排除自身、截断、未指派过滤。
 */
class IssueRepositorySearchTest {

    private IssueRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT)");
        jdbc.execute("""
                CREATE TABLE team_issue (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, identifier INTEGER NOT NULL,
                    project_id TEXT NOT NULL, type TEXT NOT NULL DEFAULT 'task',
                    title TEXT NOT NULL, description TEXT DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'todo', priority TEXT DEFAULT 'medium',
                    assignee_id INTEGER, reporter TEXT,
                    evidence_source TEXT, evidence_location TEXT,
                    evidence_severity TEXT, evidence_root_cause TEXT,
                    parent_id INTEGER, revision INTEGER NOT NULL DEFAULT 1,
                    squad_id INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, identifier))
                """);
        jdbc.execute("CREATE TABLE team_label (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, name TEXT, color TEXT, UNIQUE(project_id,name))");
        jdbc.execute("CREATE TABLE team_issue_label (issue_id INTEGER, label_id INTEGER, PRIMARY KEY (issue_id, label_id))");
        jdbc.execute("""
                CREATE TABLE team_issue_event (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER, actor TEXT,
                    kind TEXT, from_value TEXT, to_value TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        jdbc.execute("INSERT INTO sys_user (id, username, role) VALUES (7, 'alice', 'MEMBER')");
        repository = new IssueRepository(jdbc);

        // p1：#1 #2 #3 #4；p2：#1（标题故意与 p1 #1 相同，验证项目隔离）
        repository.create("p1", "task", "登录页空指针", null, "medium", "alice", null);
        repository.create("p1", "task", "导出报表超时", "同步导出时卡住", "medium", "alice", 7L);
        repository.create("p1", "task", "登录慢", null, "medium", "alice", null);
        repository.create("p1", "task", "NPE in export", "导出功能的 NPE", "medium", "alice", null);
        repository.create("p2", "task", "登录页空指针", null, "medium", "alice", null);
    }

    private List<TeamIssue> search(String q, Long excludeId, int limit) {
        return repository.listByProject("p1", null, null, null, null, null, null, null, q, excludeId, limit);
    }

    private static List<Integer> identifiers(List<TeamIssue> rows) {
        return rows.stream().map(TeamIssue::identifier).toList();
    }

    @Test
    @DisplayName("标题前缀命中排最前（同为前缀按序号倒序），其后是标题/描述包含")
    void titlePrefixRanksFirst() {
        assertEquals(List.of(3, 1), identifiers(search("登录", null, 0)));
        // 「导出」：#2 标题前缀 → #4 描述包含
        assertEquals(List.of(2, 4), identifiers(search("导出", null, 0)));
    }

    @Test
    @DisplayName("序号精确命中优先；#N 与裸数字等价；大小写不敏感")
    void identifierHitFirst() {
        assertEquals(List.of(2), identifiers(search("2", null, 0)));
        assertEquals(List.of(3), identifiers(search("#3", null, 0)));
        assertEquals(List.of(4), identifiers(search("npe", null, 0)));
    }

    @Test
    @DisplayName("序号精确命中最前，其后序号前缀（倒序），标题/描述包含排最后")
    void identifierPrefixRanksBeforeTitleContains() {
        // 12 条里「1」前缀命中 #1 #10 #11 #12（标题/描述不含「1」）：精确 #1 最前，前缀命中按序号倒序
        for (int i = 5; i <= 12; i++) {
            repository.create("p1", "task", "标题" + i, null, "medium", "alice", null);
        }
        assertEquals(List.of(1, 12, 11, 10), identifiers(search("1", null, 0)));
    }

    @Test
    @DisplayName("项目隔离：别的项目同名 issue 不出现")
    void scopedToProject() {
        List<TeamIssue> rows = search("空指针", null, 0);
        assertEquals(1, rows.size());
        assertEquals("p1", rows.get(0).projectId());
    }

    @Test
    @DisplayName("排除自身（建依赖选目标）与截断（下拉只取前若干条）")
    void excludeAndLimit() {
        assertEquals(List.of(3), identifiers(search("登录", 1L, 0)));
        assertEquals(List.of(1, 2), identifiers(search(null, null, 2)));
        assertEquals(4, search("", null, 0).size(), "空关键字 = 不检索，全量按序号升序");
    }

    @Test
    @DisplayName("assigneeId = 0 只看未指派；指定负责人照旧")
    void unassignedFilter() {
        List<TeamIssue> unassigned = repository.listByProject(
                "p1", null, null, 0L, null, null, null, null, null, null, 0);
        assertEquals(List.of(1, 3, 4), identifiers(unassigned));
        List<TeamIssue> mine = repository.listByProject(
                "p1", null, null, 7L, null, null, null, null, null, null, 0);
        assertEquals(List.of(2), identifiers(mine));
        assertEquals("alice", mine.get(0).assigneeName());
    }

    @Test
    @DisplayName("用户输入的 % _ 不当通配符用")
    void likeWildcardsAreEscaped() {
        assertEquals(List.of(), identifiers(search("%", null, 0)));
        assertEquals(List.of(), identifiers(search("_", null, 0)));
    }
}
