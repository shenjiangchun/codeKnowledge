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
 * 协作文档（v7.0 M5.4）：建/读/编辑 revision 防覆盖/删。
 */
class DocRepositoryTest {

    private JdbcTemplate jdbc;
    private DocRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE team_doc (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL,
                    title TEXT NOT NULL, content TEXT, author TEXT,
                    revision INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        repository = new DocRepository(jdbc);
    }

    @Test
    @DisplayName("生命周期 + revision 防覆盖")
    void lifecycle() {
        DocRepository.Doc doc = repository.create("p1", "设计文档", "正文 @#1", "alice");
        assertEquals(1, doc.revision());
        assertEquals(1, repository.listByProject("p1").size());

        assertTrue(repository.update(doc.id(), 1, "设计文档 v2", "正文 @#1 修订"));
        assertEquals(2, repository.findById(doc.id()).orElseThrow().revision());
        assertFalse(repository.update(doc.id(), 1, "旧版本改", "x"), "旧 revision 409 语义");
        assertEquals("正文 @#1 修订", repository.findById(doc.id()).orElseThrow().content());

        assertTrue(repository.delete(doc.id()));
        assertTrue(repository.listByProject("p1").isEmpty());
        assertFalse(repository.delete(doc.id()));
    }
}
