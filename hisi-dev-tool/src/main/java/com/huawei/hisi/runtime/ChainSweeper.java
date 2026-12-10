package com.huawei.hisi.runtime;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 人工门超时清扫器（v7.0 M2.9）：10 分钟周期检查 7 天未决策的门，仅提醒不自动放行。
 */
@Slf4j
@Component
public class ChainSweeper {

    private final RuntimeGateService gateService;
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "chain-sweeper");
                t.setDaemon(true);
                return t;
            });

    public ChainSweeper(RuntimeGateService gateService) {
        this.gateService = gateService;
        executor.scheduleWithFixedDelay(this::sweep, 10, 10, TimeUnit.MINUTES);
    }

    public void sweep() {
        try {
            gateService.remindOverdue();
        } catch (Exception e) {
            log.warn("[ChainSweeper] 周期执行异常: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
