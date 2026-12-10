package com.huawei.hisi.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 小队（v7.0 M5.3）：建/改/成员/issue 归属/按小队过滤/解散回落。
 */
class SquadRepositoryTest {

    private JdbcTemplate jdbc;
    private SquadRepository repository;
    private IssueRepository issueRepository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT)",
                """
                CREATE TABLE team_squad (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, name TEXT NOT NULL,
                    lead_id INTEGER, created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, name))
                """,
                """
                CREATE TABLE team_squad_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, squad_id INTEGER NOT NULL,
                    user_id INTEGER NOT NULL, created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (squad_id, user_id))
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
                    squad_id INTEGER,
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
                """,
                """
                CREATE TABLE team_issue_relation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, from_id INTEGER NOT NULL,
                    to_id INTEGER NOT NULL, kind TEXT NOT NULL DEFAULT 'blocked_by',
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (from_id, to_id, kind))
                """)) {
            jdbc.execute(ddl);
        }
        repository = new SquadRepository(jdbc);
        issueRepository = new IssueRepository(jdbc);
    }

    @Test
    @DisplayName("小队全生命周期：建/改/成员/issue 归属/过滤/解散回落")
    void lifecycle() {
        SquadRepository.Squad squad = repository.create("p1", "前端小队", 7L);
        assertEquals(1, repository.listByProject("p1").size());
        repository.addMember(squad.id(), 8L);
        repository.addMember(squad.id(), 9L);
        repository.addMember(squad.id(), 8L); // 幂等
        assertEquals(2, repository.listMemberIds(squad.id()).size());

        repository.update(squad.id(), "前端一组", null);
        assertEquals("前端一组", repository.findById(squad.id()).orElseThrow().name());

        issueRepository.create("p1", "task", "归属小队", null, "medium", "alice", null, null);
        issueRepository.create("p1", "task", "不归小队", null, "medium", "alice", null, null);
        repository.assignIssue(1L, squad.id());
        assertEquals(squad.id(), repository.squadIdOfIssue(1L));
        assertEquals(1, issueRepository.listByProject("p1", null, null, null, null, null, null, squad.id()).size(),
                "按小队过滤");

        assertTrue(repository.dissolve(squad.id()));
        assertTrue(repository.listByProject("p1").isEmpty());
        assertEquals(0, repository.listMemberIds(squad.id()).size());
        assertNull(repository.squadIdOfIssue(1L), "解散后 issue 归属回落");
        assertEquals(2, issueRepository.listByProject("p1", null).size(), "issue 本体保留");
    }
}
