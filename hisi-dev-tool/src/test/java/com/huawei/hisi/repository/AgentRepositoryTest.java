package com.huawei.hisi.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * agent Access 规则（v7.0 M2.2）：成员看不到他人 agent（OWNER 隔离）；
 * PROJECT 同项目可见；TEAM 全员可见。真实内存 SQLite。
 */
class AgentRepositoryTest {

    private AgentRepository repository;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
                    instructions TEXT, model TEXT, skills TEXT DEFAULT '[]',
                    access TEXT NOT NULL DEFAULT 'OWNER', runtime_id INTEGER,
                    max_concurrent INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        jdbc.execute("""
                CREATE TABLE sys_user (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT,
                    status TEXT DEFAULT 'ACTIVE', created_at INTEGER, updated_at INTEGER)
                """);
        jdbc.execute("""
                CREATE TABLE sys_project_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL,
                    user_id INTEGER NOT NULL, role TEXT DEFAULT 'MEMBER', status TEXT DEFAULT 'APPROVED',
                    created_at INTEGER, UNIQUE(project_id, user_id))
                """);
        repository = new AgentRepository(jdbc);
    }

    private void member(String username, long userId) {
        jdbc.update("INSERT INTO sys_user (id, username, role) VALUES (?, ?, 'MEMBER')", userId, username);
    }

    private void projectMember(long userId, String projectId) {
        jdbc.update("INSERT INTO sys_project_member (project_id, user_id, status) VALUES (?, ?, 'APPROVED')",
                projectId, userId);
    }

    @Test
    @DisplayName("Access 隔离：成员只看自己的；PROJECT 同项目可见；TEAM 全员可见")
    void accessRules() {
        member("alice", 1);
        member("bob", 2);
        member("carol", 3);
        projectMember(1, "p1");
        projectMember(2, "p1");

        AgentRepository.Agent aliceOwn = repository.create("alice", "a-own", null, null, "[]", "OWNER", null, 1);
        AgentRepository.Agent aliceTeam = repository.create("alice", "a-team", null, null, "[]", "TEAM", null, 1);
        repository.create("bob", "b-own", null, null, "[]", "OWNER", null, 1);
        AgentRepository.Agent bobProject = repository.create("bob", "b-proj", null, null, "[]", "PROJECT", null, 1);

        // alice：自己的（a-own、a-team）+ 同项目 bob 的 PROJECT（b-proj）——TEAM 的 a-team 已含在自有限
        List<AgentRepository.Agent> aliceVisible = repository.listVisibleTo("alice", 1L);
        assertEquals(3, aliceVisible.size());

        // bob：自己的 + alice 的 TEAM + alice 的 PROJECT（同项目）
        List<AgentRepository.Agent> bobVisible = repository.listVisibleTo("bob", 2L);
        assertEquals(3, bobVisible.size(), "bob 看不到 alice 的 OWNER agent");

        // carol（无项目）：自己的（无）+ TEAM only
        List<AgentRepository.Agent> carolVisible = repository.listVisibleTo("carol", 3L);
        assertEquals(1, carolVisible.size());
        assertTrue(carolVisible.stream().anyMatch(a -> "a-team".equals(a.name())));

        // 成员看不到他人 OWNER agent（验收口径）
        assertTrue(bobVisible.stream().noneMatch(a -> "a-own".equals(a.name())));
        assertTrue(aliceVisible.stream().noneMatch(a -> "b-own".equals(a.name())));
    }
}
