package com.huawei.hisi.service;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 唤醒规则清扫器（v7.0 M2.5）：30s 周期扫描时间类规则（一次性到期 / 周期到点）。
 * 事件类规则（评论/字段/运行/子任务/webhook）由业务钩子同步触发，不走周期扫描。
 */
@Slf4j
@Component
public class WakeupSweeper {

    private final WakeupService wakeupService;
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "wakeup-sweeper");
                t.setDaemon(true);
                return t;
            });

    public WakeupSweeper(WakeupService wakeupService) {
        this.wakeupService = wakeupService;
        executor.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
    }

    public void sweep() {
        try {
            wakeupService.sweep();
        } catch (Exception e) {
            log.warn("[WakeupSweeper] 周期执行异常: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
