package com.huawei.hisi.repository;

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
 * 多工作区（v7.0 M5.8）：建/改/删回落/项目绑定。
 */
class WorkspaceRepositoryTest {

    private JdbcTemplate jdbc;
    private WorkspaceRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_workspace (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT, description TEXT, repo_path TEXT,
                    default_branch TEXT, created_by TEXT, created_at INTEGER,
                    updated_at INTEGER, visibility TEXT DEFAULT 'PRIVATE', workspace_id INTEGER)
                """)) {
            jdbc.execute(ddl);
        }
        repository = new WorkspaceRepository(jdbc);
    }

    @Test
    @DisplayName("工作区生命周期：建/重名/改名/项目绑定/删除回落")
    void lifecycle() {
        WorkspaceRepository.Workspace a = repository.create("工作区A");
        WorkspaceRepository.Workspace b = repository.create("工作区B");
        assertEquals(2, repository.findAll().size());

        assertTrue(repository.rename(a.id(), "工作区A-改"));
        assertEquals("工作区A-改", repository.findById(a.id()).orElseThrow().name());

        jdbc.update("INSERT INTO sys_project (id, name) VALUES ('p1', '项目1')");
        jdbc.update("INSERT INTO sys_project (id, name) VALUES ('p2', '项目2')");
        repository.bindProject(a.id(), "p1");
        repository.bindProject(a.id(), "p2");
        assertEquals(2, repository.projectIds(a.id()).size());

        assertTrue(repository.delete(a.id()));
        assertEquals(1, repository.findAll().size());
        assertEquals(0, repository.projectIds(a.id()).size(), "删除后工作区下无项目");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM sys_project", Integer.class),
                "项目本体保留（归属回落）");
        assertFalse(repository.delete(a.id()), "重复删除 false");
    }
}
