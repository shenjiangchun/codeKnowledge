package com.huawei.hisi.llmgateway;

import com.huawei.hisi.utils.TokenBucketRateLimiter;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单通道三段式准入：冷却 → RPM 令牌 → 在途许可。令牌取到即消耗（RPM 节拍），
 * 在途许可用完归还（智谱 1302 的真实口径）。批量流量走独立的批量车道，
 * 给交互查询留 {@code interactiveReserve} 个名额。
 */
public class ChannelLimiter {

    private final String name;
    private final LlmGatewayProperties.Channel cfg;
    private final CooldownState cooldown;
    private final TokenBucketRateLimiter rpm;
    private final Semaphore inflight;
    private final Semaphore batchLane;
    private final AtomicLong r429 = new AtomicLong();
    private final AtomicLong admitted = new AtomicLong();

    public ChannelLimiter(String name, LlmGatewayProperties.Channel cfg) {
        this(name, cfg, null);
    }

    /** 2026-12-29 统一线程池管理：令牌补充用共享 Spring 托管调度池（非空时），不再每桶一线程。 */
    public ChannelLimiter(String name, LlmGatewayProperties.Channel cfg, ScheduledExecutorService sharedScheduler) {
        this.name = name;
        this.cfg = cfg;
        this.cooldown = new CooldownState(cfg.getCooldownBaseSeconds(), cfg.getCooldownMaxSeconds());
        this.rpm = new TokenBucketRateLimiter("llm-" + name, cfg.getRpm(), cfg.getBurst(), sharedScheduler);
        this.inflight = new Semaphore(Math.max(1, cfg.getMaxInflight()), true);
        this.batchLane = new Semaphore(Math.max(1, cfg.getMaxInflight() - cfg.getInteractiveReserve()), true);
    }

    /**
     * 阻塞准入：先等冷却、再取 RPM 令牌、最后取在途许可；三段合计不超过
     * {@code deadlineEpochMillis}。拿到后返回一个 {@link Permit}（须 finally 关闭归还）。
     */
    public Permit acquire(long deadlineEpochMillis, boolean batch) {
        long budgetMs = deadlineEpochMillis - System.currentTimeMillis();
        if (budgetMs <= 0) {
            throw admissionTimeout("准入预算已耗尽");
        }

        // 1) 冷却：排住请求（不快速失败，避免 429 切半重试等路径放大流量）
        long cooling = cooldown.remainingMillis(System.currentTimeMillis());
        if (cooling > 0) {
            if (!awaitCondition(remaining -> cooldown.remainingMillis(System.currentTimeMillis()) == 0,
                    Math.min(cooling, budgetMs))) {
                throw admissionTimeout("通道 " + name + " 冷却中，等待超时（剩余 " + cooling + "ms）");
            }
        }

        // 2) RPM 令牌
        budgetMs = deadlineEpochMillis - System.currentTimeMillis();
        try {
            if (!rpm.tryAcquire(budgetMs, TimeUnit.MILLISECONDS)) {
                throw admissionTimeout("RPM 令牌等待超时");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 RPM 令牌被中断", ie);
        }

        // 3) 在途许可：批量请求先占批量车道再占总量名额——否则它可能抢走最后一个交互名额
        //    后卡在批量车道上，饿死交互流量；交互流量只占总量名额
        Semaphore batchLaneUsed = null;
        try {
            if (batch) {
                budgetMs = deadlineEpochMillis - System.currentTimeMillis();
                if (!batchLane.tryAcquire(budgetMs, TimeUnit.MILLISECONDS)) {
                    throw admissionTimeout("批量车道等待超时");
                }
                batchLaneUsed = batchLane;
            }
            budgetMs = deadlineEpochMillis - System.currentTimeMillis();
            if (!inflight.tryAcquire(budgetMs, TimeUnit.MILLISECONDS)) {
                if (batchLaneUsed != null) batchLaneUsed.release();
                throw admissionTimeout("在途许可等待超时");
            }
            // 拿到许可后复查截止时间：调用方可能已经放弃（僵尸请求防护）
            if (System.currentTimeMillis() > deadlineEpochMillis) {
                inflight.release();
                if (batchLaneUsed != null) batchLaneUsed.release();
                throw admissionTimeout("取得许可时准入预算已过期");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待在途许可被中断", ie);
        }

        admitted.incrementAndGet();
        return new Permit(inflight, batchLaneUsed);
    }

    /** 记录上游 429：进入冷却并计数。 */
    public void on429() {
        r429.incrementAndGet();
        cooldown.enterFailure();
    }

    public void onSuccess() {
        cooldown.clear();
    }

    /** 停机时停掉 RPM 令牌的补充线程（令牌桶不是 Spring Bean，由 LlmGateway 的 @PreDestroy 统一调用）。 */
    public void shutdown() {
        rpm.shutdown();
    }

    public String name() {
        return name;
    }

    public long cooldownRemainingMillis() {
        return cooldown.remainingMillis(System.currentTimeMillis());
    }

    public boolean isCooling() {
        return cooldown.isCooling(System.currentTimeMillis());
    }

    public int inflightUsed() {
        return cfg.getMaxInflight() - inflight.availablePermits();
    }

    public int queueLength() {
        return inflight.getQueueLength() + batchLane.getQueueLength();
    }

    public long r429Count() {
        return r429.get();
    }

    public long admittedCount() {
        return admitted.get();
    }

    public int maxInflight() {
        return cfg.getMaxInflight();
    }

    private RuntimeException admissionTimeout(String reason) {
        return new RuntimeException("[LlmGateway] 通道 " + name + " 准入超时：" + reason);
    }

    private boolean awaitCondition(java.util.function.LongPredicate done, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (done.test(0)) return true;
            try {
                Thread.sleep(Math.min(100, Math.max(1, deadline - System.currentTimeMillis())));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return done.test(0);
    }

    /** 占用的在途许可；关闭即归还（批量请求同时占总量与批量车道两份）。 */
    public static final class Permit implements AutoCloseable {
        private final Semaphore inflight;
        private final Semaphore batchLane;
        private boolean released;

        Permit(Semaphore inflight, Semaphore batchLane) {
            this.inflight = inflight;
            this.batchLane = batchLane;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                inflight.release();
                if (batchLane != null) {
                    batchLane.release();
                }
            }
        }
    }
}
