package com.huawei.hisi.llmgateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * LLM 调用落库：有界队列 + 单刷写线程，批量插入 {@code llm_call_log}。
 *
 * <p>Fail-open：任何落库异常只打日志，绝不影响调用结果。队列满时丢弃最旧。
 * 观测字段：channel（上游账号通道）、model、purpose、status、http_status、
 * latency_ms、queue_wait_ms（准入排队耗时，调限流参数的核心指标）、error_code。
 */
@Component
public class LlmCallRecorder {

    private static final Logger log = LoggerFactory.getLogger(LlmCallRecorder.class);

    private static final int QUEUE_CAPACITY = 2000;
    private static final int BATCH_SIZE = 100;

    private final JdbcTemplate jdbcTemplate;
    private final BlockingQueue<LlmCallRecord> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Thread writer;

    public LlmCallRecorder(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.writer = new Thread(this::drainLoop, "llm-call-log-writer");
        this.writer.setDaemon(true);
    }

    @PostConstruct
    void start() {
        writer.start();
    }

    public void record(LlmCallRecord r) {
        if (!queue.offer(r)) {
            queue.poll(); // 丢最旧
            queue.offer(r);
        }
    }

    @PreDestroy
    void stop() {
        writer.interrupt();
        drainOnce();
    }

    private void drainLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                LlmCallRecord first = queue.poll(2, TimeUnit.SECONDS);
                if (first != null) {
                    drainOnce(first);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void drainOnce() {
        LlmCallRecord first = queue.poll();
        if (first != null) {
            drainOnce(first);
        }
    }

    private void drainOnce(LlmCallRecord first) {
        List<LlmCallRecord> batch = new ArrayList<>(BATCH_SIZE);
        batch.add(first);
        queue.drainTo(batch, BATCH_SIZE - 1);
        try {
            jdbcTemplate.batchUpdate(
                    "INSERT INTO llm_call_log (created_at, channel, model, purpose, status,"
                            + " http_status, latency_ms, queue_wait_ms, error_code)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    batch, batch.size(),
                    (ps, r) -> {
                        ps.setLong(1, System.currentTimeMillis() / 1000L);
                        ps.setString(2, r.channel());
                        ps.setString(3, r.model());
                        ps.setString(4, r.purpose());
                        ps.setString(5, r.status());
                        ps.setInt(6, r.httpStatus());
                        ps.setLong(7, r.latencyMs());
                        ps.setLong(8, r.queueWaitMs());
                        ps.setString(9, r.errorCode());
                    });
        } catch (Exception e) {
            log.warn("[LlmGateway] 调用日志落库失败（不影响业务）: {}", e.getMessage());
        }
    }
}
