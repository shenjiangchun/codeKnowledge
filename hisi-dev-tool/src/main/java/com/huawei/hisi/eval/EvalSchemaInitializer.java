package com.huawei.hisi.eval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * 评测台的 SQLite 建表（照 {@code WorkbenchSchemaInitializer} 的模块化写法）。
 *
 * <ul>
 *   <li>{@code eval_case}：回归用例（golden 用稳定键 FQCN#method，见 {@code StableKeys}）</li>
 *   <li>{@code eval_run}：一次套件运行（回放模式，零算力）</li>
 *   <li>{@code eval_case_result}：用例 × 运行的打分结果</li>
 *   <li>{@code eval_candidate}：从历史会话挑出的黄金集候选（人工确认后才转成用例）</li>
 * </ul>
 */
// 2026-12-30 REL-8：启动顺序显式化——基础库表/PRAGMA 先由 SQLiteSchemaInitializer 建好，再跑本模块建表
@org.springframework.context.annotation.DependsOn("SQLiteSchemaInitializer")
@Component
public class EvalSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(EvalSchemaInitializer.class);

    private final JdbcTemplate jdbcTemplate;

    public EvalSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initialize() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS eval_case (
                    id                INTEGER PRIMARY KEY AUTOINCREMENT,
                    case_key          VARCHAR(256) NOT NULL UNIQUE,
                    suite             VARCHAR(32)  NOT NULL,
                    kind              VARCHAR(32)  NOT NULL,
                    title             VARCHAR(256),
                    project_path      VARCHAR(500),
                    golden_json       TEXT NOT NULL,
                    source_session_id INTEGER,
                    golden_version    INTEGER NOT NULL DEFAULT 1,
                    status            VARCHAR(32)  NOT NULL DEFAULT 'ACTIVE',
                    enabled           INTEGER      NOT NULL DEFAULT 0,
                    created_at        INTEGER      NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS eval_run (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    suite       VARCHAR(32) NOT NULL,
                    mode        VARCHAR(16) NOT NULL DEFAULT 'REPLAY',
                    started_at  INTEGER     NOT NULL,
                    finished_at INTEGER,
                    status      VARCHAR(16) NOT NULL,
                    models_json TEXT,
                    config_json TEXT
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS eval_case_result (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    run_id     INTEGER NOT NULL,
                    case_id    INTEGER NOT NULL,
                    score_json TEXT    NOT NULL,
                    passed     INTEGER,
                    status     VARCHAR(32) NOT NULL,
                    created_at INTEGER NOT NULL,
                    UNIQUE(run_id, case_id)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS eval_candidate (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id INTEGER      NOT NULL,
                    node_name  VARCHAR(32)  NOT NULL,
                    kind       VARCHAR(32)  NOT NULL,
                    title      VARCHAR(256),
                    golden_json TEXT,
                    is_edited  INTEGER      NOT NULL DEFAULT 0,
                    is_e2e     INTEGER      NOT NULL DEFAULT 0,
                    status     VARCHAR(16)  NOT NULL DEFAULT 'NEW',
                    created_at INTEGER      NOT NULL
                )
                """);
        log.info("[Eval] 评测台表就绪");
    }
}
