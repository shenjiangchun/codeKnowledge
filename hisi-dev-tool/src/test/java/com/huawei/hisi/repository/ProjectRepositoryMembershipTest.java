package com.huawei.hisi.repository;

import com.huawei.hisi.model.ProjectMember;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一个用户在各项目里的成员关系（v7.0 体验补全）：项目列表页的「我的身份」一次查回。
 */
class ProjectRepositoryMembershipTest {

    private ProjectRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT, codehub_url TEXT, canonical_root TEXT,
                    git_branch_default TEXT, created_by TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')),
                    visibility TEXT)
                """);
        jdbc.execute("""
                CREATE TABLE sys_project_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, user_id INTEGER NOT NULL,
                    role TEXT NOT NULL, status TEXT NOT NULL,
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, user_id))
                """);
        jdbc.execute("CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT)");
        jdbc.execute("INSERT INTO sys_user (id, username, role) VALUES (7, 'alice', 'MEMBER'), (8, 'bob', 'MEMBER')");
        repository = new ProjectRepository(jdbc);

        for (String pid : new String[]{"p1", "p2", "p3"}) {
            jdbc.update("INSERT INTO sys_project (id, name, visibility) VALUES (?, ?, 'PRIVATE')", pid, pid);
        }
        repository.upsertMember("p1", 7L, ProjectRepository.ROLE_LEAD);
        repository.applyMember("p2", 7L);
        repository.upsertMember("p3", 8L, ProjectRepository.ROLE_MEMBER);
    }

    @Test
    @DisplayName("只返回这个人的成员关系（含待审批），带用户名，不含别人的")
    void returnsOnlyThisUsersMemberships() {
        List<ProjectMember> mine = repository.listMembershipsOf(7L);
        assertEquals(List.of("p1", "p2"), mine.stream().map(ProjectMember::projectId).toList());
        assertEquals("LEAD", mine.get(0).role());
        assertEquals("APPROVED", mine.get(0).status());
        assertEquals("PENDING", mine.get(1).status(), "申请中的关系也要带回：列表页据此显示「审批中」而不是「申请加入」");
        assertEquals("alice", mine.get(0).username());
    }

    @Test
    @DisplayName("没有任何成员关系时返回空列表")
    void emptyWhenNotMemberAnywhere() {
        assertTrue(repository.listMembershipsOf(999L).isEmpty());
    }
}
