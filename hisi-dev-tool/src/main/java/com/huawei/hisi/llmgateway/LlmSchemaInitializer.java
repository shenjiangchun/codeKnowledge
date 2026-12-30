package com.huawei.hisi.llmgateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * LLM 网关的 SQLite 建表（照 {@code WorkbenchSchemaInitializer} 的模块化写法）。
 * 每日清理由 {@code LlmCallLogCleaner} 负责。
 */
// 2026-12-30 REL-8：启动顺序显式化——基础库表/PRAGMA 先由 SQLiteSchemaInitializer 建好，再跑本模块建表
@org.springframework.context.annotation.DependsOn("SQLiteSchemaInitializer")
@Component
public class LlmSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(LlmSchemaInitializer.class);

    private final JdbcTemplate jdbcTemplate;

    public LlmSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void initialize() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS llm_call_log (
                    id               INTEGER PRIMARY KEY AUTOINCREMENT,
                    created_at       INTEGER NOT NULL,
                    channel          VARCHAR(64)  NOT NULL,
                    model            VARCHAR(128),
                    purpose          VARCHAR(64),
                    status           VARCHAR(32)  NOT NULL,
                    http_status      INTEGER,
                    latency_ms       INTEGER,
                    queue_wait_ms    INTEGER,
                    error_code       VARCHAR(64)
                )
                """);
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS idx_llm_call_log_channel_time ON llm_call_log(channel, created_at)");
        // 保留最近 14 天：全量建图一天数万行，无保留策略会无限膨胀
        jdbcTemplate.execute("DELETE FROM llm_call_log WHERE created_at < "
                + (System.currentTimeMillis() / 1000L - 14L * 86400L));
        log.info("[LlmGateway] llm_call_log 表就绪");
    }
}
