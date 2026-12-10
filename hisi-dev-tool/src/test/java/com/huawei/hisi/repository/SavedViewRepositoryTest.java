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
 * 保存视图（v7.0 M1.6）：本人可见、命名/重命名/删除、filters JSON 落库。
 * 真实内存 SQLite。
 */
class SavedViewRepositoryTest {

    private SavedViewRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE team_saved_view (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner TEXT NOT NULL, name TEXT NOT NULL, filters TEXT NOT NULL DEFAULT '{}',
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        repository = new SavedViewRepository(jdbc);
    }

    @Test
    @DisplayName("保存视图：本人列表隔离、重命名、删除")
    void ownerScopedCrud() {
        SavedViewRepository.SavedView mine = repository.create("alice", "我的看板", "{\"status\":\"todo\"}");
        repository.create("bob", "别人的", "{}");

        assertEquals(1, repository.listByOwner("alice").size());
        assertEquals(0, repository.listByOwner("nobody").size());

        assertEquals("我的看板", mine.name());
        assertEquals("{\"status\":\"todo\"}", mine.filters());

        // 重命名（本人）
        repository.update(mine.id(), "alice", "我的看板2", "{\"status\":\"in_progress\"}");
        assertEquals("我的看板2", repository.findById(mine.id()).orElseThrow().name());
        assertEquals("{\"status\":\"in_progress\"}", repository.findById(mine.id()).orElseThrow().filters());

        // 他人不可改/删
        assertEquals(false, repository.update(mine.id(), "bob", "劫持", "{}"));
        assertEquals(false, repository.delete(mine.id(), "bob"));
        assertEquals(1, repository.listByOwner("alice").size());

        // 本人删除
        assertEquals(true, repository.delete(mine.id(), "alice"));
        assertEquals(0, repository.listByOwner("alice").size());
    }
}
