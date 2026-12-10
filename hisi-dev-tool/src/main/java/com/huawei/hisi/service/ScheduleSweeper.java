package com.huawei.hisi.service;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 平台级定时自动化清扫器（v7.0 M2.5）：30s 周期评估 once/periodic 定时任务。
 */
@Slf4j
@Component
public class ScheduleSweeper {

    private final ScheduleService scheduleService;
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "schedule-sweeper");
                t.setDaemon(true);
                return t;
            });

    public ScheduleSweeper(ScheduleService scheduleService) {
        this.scheduleService = scheduleService;
        executor.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
    }

    public void sweep() {
        try {
            scheduleService.sweep();
        } catch (Exception e) {
            log.warn("[ScheduleSweeper] 周期执行异常: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
