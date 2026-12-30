package com.huawei.hisi.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQLite WAL + 单写者队列（v7.0 M1.10）：并发写不报 locked、写序稳定。
 * 真实文件库（WAL 需要真实文件）+ 真实队列。
 */
class SqliteWalAndWriteQueueTest {

    private SqliteWriteQueue queue;
    private java.nio.file.Path dbPath;

    @BeforeEach
    void setUp() throws Exception {
        queue = new SqliteWriteQueue();
        dbPath = java.nio.file.Files.createTempDirectory("v7wal").resolve("test.db");
    }

    @AfterEach
    void tearDown() {
        queue.shutdown();
    }

    @Test
    @DisplayName("WAL 生效 + 并发写经单写者队列不报 locked 且计数精确")
    void concurrentWritesThroughQueueAreLockFreeAndExact() throws Exception {
        // 建库 + WAL
        JdbcTemplate init = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                "jdbc:sqlite:" + dbPath.toAbsolutePath(), "", "", false));
        init.execute("PRAGMA journal_mode=WAL");
        init.execute("PRAGMA busy_timeout=5000");
        init.execute("CREATE TABLE counter (id INTEGER PRIMARY KEY, n INTEGER)");
        init.execute("INSERT INTO counter (id, n) VALUES (1, 0)");

        com.zaxxer.hikari.HikariDataSource ds = new com.zaxxer.hikari.HikariDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setJdbcUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
        ds.setMaximumPoolSize(6);
        ds.setConnectionInitSql("PRAGMA journal_mode=WAL; PRAGMA busy_timeout=5000");
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // journal_mode 确认 WAL
        String mode = jdbc.queryForObject("PRAGMA journal_mode", String.class);
        assertTrue("wal".equalsIgnoreCase(mode), "journal_mode=" + mode);

        // 24 线程 × 25 次并发写（全部经单写者队列）
        int threads = 24;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> failures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    for (int i = 0; i < perThread; i++) {
                        queue.write(() -> {
                            jdbc.update("UPDATE counter SET n = n + 1 WHERE id = 1");
                            return null;
                        });
                    }
                } catch (Throwable e) {
                    synchronized (failures) {
                        failures.add(e);
                    }
                }
            });
        }
        ready.await(5, TimeUnit.SECONDS);
        go.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "并发写超时");

        assertTrue(failures.isEmpty(), "并发写报错: " + failures.stream().findFirst().map(Throwable::getMessage).orElse(""));
        Integer total = jdbc.queryForObject("SELECT n FROM counter WHERE id = 1", Integer.class);
        assertEquals(threads * perThread, total, "计数必须精确（无丢写）");
        ds.close();
    }

    @Test
    @DisplayName("REL-7：单写者卡住时 write 有超时（不再无限 get()），抛出明确异常")
    void writeTimesOutWhenWriterStuck() {
        queue.writeTimeoutMs = 80;
        long start = System.currentTimeMillis();
        IllegalStateException ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> queue.write(() -> {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ignored) {
                        // cancel(true) 会打断这里
                    }
                    return 1;
                }));
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(ex.getMessage().contains("写队列等待超时"), "应提示写队列超时: " + ex.getMessage());
        assertTrue(elapsed < 2000, "超时应尽快返回 elapsed=" + elapsed);
    }
}
