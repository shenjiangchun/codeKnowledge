package com.huawei.hisi.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * SQLite 单写者队列（v7.0 M1.10）：业务写路径统一串行化，与 WAL 配合
 * 保证「并发写不报 locked」与写序稳定（如项目内 issue 序号分配）。
 * 读路径不受影响（走连接池并发）。
 */
@Slf4j
@Component
public class SqliteWriteQueue {

    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sqlite-writer");
        t.setDaemon(true);
        return t;
    });

    public <T> T write(Supplier<T> action) {
        try {
            return writer.submit(action::get).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("写队列被中断", e);
        } catch (Exception e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("写队列执行失败", e);
        }
    }

    /** 停机关闭（ExecutorShutdownGuard 护栏要求私有池有 @PreDestroy 关闭路径）。 */
    @PreDestroy
    public void shutdown() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) {
                writer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
