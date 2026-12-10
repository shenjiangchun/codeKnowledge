package com.huawei.hisi.service;

import com.huawei.hisi.repository.RuntimeRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 运行时清扫器（v7.0 M2.1）：5s 周期维护任务状态机（照 design 2.1 sweeper 常量）。
 * - 租约到期（90s 未 start）重投 queued
 * - dispatched 超 5 分钟判失败
 * - 心跳缺失 150s 判离线；离线运行中任务挂 3h 宽限期，超期判失败
 */
@Slf4j
@Component
public class RuntimeSweeper {

    private final RuntimeRepository repository;
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "runtime-sweeper");
                t.setDaemon(true);
                return t;
            });

    public RuntimeSweeper(RuntimeRepository repository) {
        this.repository = repository;
        executor.scheduleWithFixedDelay(this::sweep, 5, 5, TimeUnit.SECONDS);
    }

    public void sweep() {
        long nowSeconds = System.currentTimeMillis() / 1000;
        try {
            int redelivered = repository.redeliverExpiredLeases(nowSeconds);
            if (redelivered > 0) {
                log.info("[Sweeper] 租约到期重投 {} 个任务", redelivered);
            }
            int stale = repository.failStaleDispatched(nowSeconds - RuntimeProtocolService.DISPATCHED_FAIL_MS / 1000);
            if (stale > 0) {
                log.info("[Sweeper] dispatched 超时判失败 {} 个任务", stale);
            }

            // 离线判定（150s 无心跳）
            long offlineThreshold = nowSeconds - RuntimeProtocolService.OFFLINE_THRESHOLD_MS / 1000;
            for (RuntimeRepository.RuntimeRow offline : repository.listOfflineSince(offlineThreshold)) {
                repository.markOffline(offline.id());
                long graceDeadline = nowSeconds + RuntimeProtocolService.GRACE_MS / 1000;
                for (RuntimeRepository.TaskRow task : repository.listTasksByRuntime(offline.id())) {
                    if (RuntimeRepository.STATUS_RUNNING.equals(task.status())) {
                        repository.setGraceDeadline(task.id(), graceDeadline);
                    }
                }
                log.info("[Sweeper] 运行时离线 id={}（宽限至 {}）", offline.id(), graceDeadline);
            }

            int pastGrace = repository.failTasksPastGrace(nowSeconds);
            if (pastGrace > 0) {
                log.info("[Sweeper] 离线超宽限判失败 {} 个任务", pastGrace);
            }
        } catch (Exception e) {
            log.warn("[Sweeper] 周期执行异常: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
