package com.huawei.hisi.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全新库初始化回归（v7.0 M1）：addColumnIfAbsent 必须在建表之后调用——
 * 曾把 sys_project_member.status 的加列放在 CREATE 之前，全新库上被吞掉导致
 * 「no such column: m.status」真机 500。此测试用空内存库跑完整初始化器兜底。
 */
class SQLiteSchemaInitializerFreshDbTest {

    @Test
    void freshDbHasAllV7ColumnsAfterInitialize() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        new SQLiteSchemaInitializer(jdbc, new BCryptPasswordEncoder(), "").initialize();

        List<String> memberCols = jdbc.queryForList(
                "SELECT name FROM pragma_table_info('sys_project_member')", String.class);
        assertTrue(memberCols.contains("status"), "sys_project_member 应有 status 列，实际: " + memberCols);

        List<String> projectCols = jdbc.queryForList(
                "SELECT name FROM pragma_table_info('sys_project')", String.class);
        assertTrue(projectCols.contains("visibility"), "sys_project 应有 visibility 列，实际: " + projectCols);
    }

    @Test
    void oldDbBackfillsCompatiblePrimaryRepositoryInSameRun() {
        // 旧库升级路径回归（hiapm 多仓方案）：库里有 sys_project（含 canonical_root）但没有
        // sys_project_repository。回填必须在建表之后同一次启动内完成——曾把回填放在建表之前，
        // 旧库首启永远「no such table」失败并延后一次启动（真机 2026-12-22 演示库实测复现）。
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // 只预建旧库的 sys_project 表（旧版本结构），其余交给初始化器
        jdbc.execute("""
            CREATE TABLE sys_project (
                id TEXT PRIMARY KEY, name TEXT NOT NULL, codehub_url TEXT,
                canonical_root TEXT, git_branch_default TEXT DEFAULT 'master',
                created_by TEXT, created_at INTEGER DEFAULT (strftime('%s','now')),
                updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbc.update("INSERT INTO sys_project (id, name, canonical_root) VALUES (?, ?, ?)",
                "old-proj", "old-demo", "D:\\proj\\alpha");

        new SQLiteSchemaInitializer(jdbc, new BCryptPasswordEncoder(), "").initialize();

        List<Map<String, Object>> repos = jdbc.queryForList(
                "SELECT repository_key, is_primary FROM sys_project_repository WHERE project_id = ?",
                "old-proj");
        assertEquals(1, repos.size(), "旧项目应回填一条兼容主仓，实际: " + repos);
        assertEquals(1L, ((Number) repos.get(0).get("is_primary")).longValue(), "回填的应是主仓");
        assertTrue(String.valueOf(repos.get(0).get("repository_key")).matches("[0-9a-f]{64}"),
                "repository_key 应为 64 位小写十六进制（规范化路径 SHA-256）");
    }
}
