package com.huawei.hisi.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;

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
}
