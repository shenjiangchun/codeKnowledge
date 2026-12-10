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
 * 席位与配额（v7.0 M5.6）：限额读写 + 占用统计与活跃账号一致 + 达限判定。
 */
class SeatRepositoryTest {

    private JdbcTemplate jdbc;
    private SeatRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT, status TEXT NOT NULL DEFAULT 'ACTIVE')",
                """
                CREATE TABLE team_seat_quota (
                    id INTEGER PRIMARY KEY, seat_limit INTEGER NOT NULL DEFAULT 100,
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        repository = new SeatRepository(jdbc);
    }

    @Test
    @DisplayName("限额读写 + 占用与活跃账号一致 + 达限判定")
    void quotaAccounting() {
        assertEquals(100, repository.getLimit(), "默认限额 100");
        assertEquals(0, repository.usedCount());

        jdbc.update("INSERT INTO sys_user (username, role) VALUES ('a','MEMBER')");
        jdbc.update("INSERT INTO sys_user (username, role) VALUES ('b','MEMBER')");
        jdbc.update("INSERT INTO sys_user (username, role, status) VALUES ('c','MEMBER','DISABLED')");
        assertEquals(2, repository.usedCount(), "只统计活跃账号");

        repository.setLimit(2);
        assertEquals(2, repository.getLimit());
        assertTrue(repository.atOrOverLimit(), "2/2 达上限");
        repository.setLimit(5);
        assertFalse(repository.atOrOverLimit());
        repository.setLimit(2);
        assertEquals(2, repository.getLimit(), "setLimit 幂等更新单行");
    }
}
