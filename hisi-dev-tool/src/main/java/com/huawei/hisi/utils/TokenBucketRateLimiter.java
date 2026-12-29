package com.huawei.hisi.utils;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 零依赖令牌桶限流器（基于 {@link Semaphore} + {@link ScheduledExecutorService}）。
 *
 * <p>用于约束对外部 LLM API 的请求 QPS，避免被服务端 429 限流。
 * 与"线程池 + 重试"模式相比，令牌桶能在客户端主动平滑请求节奏，
 * 大幅减少 429 触发概率并显著提升整体吞吐稳定性。
 *
 * <p>语义：
 * <ul>
 *   <li>桶容量 = {@code burst}，启动时灌满（=burst）。</li>
 *   <li>每 {@code 1000/qps} 毫秒补充 1 个令牌，最多到 burst。</li>
 *   <li>{@link #acquire()} 阻塞直到拿到 1 个令牌；线程被中断会抛 {@link InterruptedException}。</li>
 *   <li>{@link #tryAcquire(long, TimeUnit)} 带超时获取。</li>
 * </ul>
 *
 * 非守护线程数 = 1（每个 limiter 独立调度），构造时启动，{@link #shutdown()} 关闭。
 */
@Slf4j
public class TokenBucketRateLimiter {

    private final String name;
    private final int burst;
    private final double qps;
    private final Semaphore permits;
    private final AtomicInteger available;
    private final ScheduledExecutorService scheduler;
    /** 共享调度器（Spring 托管）时 true：不持有、不关闭，由容器统一管理生命周期。 */
    private final boolean sharedScheduler;
    private final long periodMicros;

    /** 自持调度器（非 Spring 场景/单测用）。生产统一走共享调度器（见 4 参构造）。 */
    public TokenBucketRateLimiter(String name, double qps, int burst) {
        this(name, qps, burst, null);
    }

    /**
     * 4 参构造（2026-12-29 统一线程池管理）：{@code sharedScheduler} 非空时用它做令牌补充，
     * 桶不再自建线程——所有桶共享同一个 Spring 托管的调度池，容器统一关闭；线程若被 OOM 杀死，
     * ScheduledThreadPoolExecutor 会自动补充 worker（自建单线程池做不到，会永久卡死准入）。
     */
    public TokenBucketRateLimiter(String name, double qps, int burst, ScheduledExecutorService sharedScheduler) {
        if (qps <= 0) {
            throw new IllegalArgumentException("qps 必须 > 0, got " + qps);
        }
        if (burst <= 0) {
            throw new IllegalArgumentException("burst 必须 > 0, got " + burst);
        }
        this.name = name;
        this.qps = qps;
        this.burst = burst;
        this.permits = new Semaphore(burst, true);
        this.available = new AtomicInteger(burst);

        this.periodMicros = Math.max(1000L, (long) (1_000_000.0 / qps));  // 不允许 < 1ms 一次的补充
        if (sharedScheduler != null) {
            this.scheduler = sharedScheduler;
            this.sharedScheduler = true;
        } else {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "TokenBucket-" + name);
                t.setDaemon(true);
                return t;
            });
            this.sharedScheduler = false;
        }
        this.scheduler.scheduleAtFixedRate(this::refill, periodMicros, periodMicros, TimeUnit.MICROSECONDS);

        log.info("[TokenBucket] '{}' initialized: qps={}, burst={}, refillPeriod={}us, sharedScheduler={}",
                name, qps, burst, periodMicros, sharedScheduler);
    }

    private void refill() {
        // 2026-12-29 远端事故 F4：refill 抛 Throwable（OOM 等）时，ScheduledThreadPoolExecutor 会把
        // 这个周期任务整个取消，之后再也不会补充——准入永久卡死。任何 Throwable 都吞掉，任务始终活着。
        // 若 OOM 直接杀死 worker 线程（异常没进 refill）：线程池会在 worker 退出时自动补新 worker
        // （workerCount < corePoolSize），周期任务仍在队列里，照常恢复。
        try {
            int cur = available.get();
            if (cur < burst) {
                if (available.compareAndSet(cur, cur + 1)) {
                    permits.release();
                }
            }
        } catch (Throwable t) {
            log.error("[TokenBucket] '{}' 补充任务异常（忽略，下轮重试）", name, t);
        }
    }

    /**
     * 阻塞获取 1 个令牌。
     */
    public void acquire() throws InterruptedException {
        permits.acquire();
        available.decrementAndGet();
    }

    /**
     * 阻塞获取 1 个令牌（不可中断，遇 InterruptedException 仍重设中断标志后再次尝试）。
     * 调用方不愿处理 InterruptedException 时使用。
     */
    public void acquireUninterruptibly() {
        permits.acquireUninterruptibly();
        available.decrementAndGet();
    }

    /**
     * 带超时获取 1 个令牌。
     *
     * @return true 表示获取成功；false 表示超时未拿到
     */
    public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
        if (permits.tryAcquire(timeout, unit)) {
            available.decrementAndGet();
            return true;
        }
        return false;
    }

    /**
     * 当前可用令牌数（监控用）。
     */
    public int availablePermits() {
        return Math.max(0, available.get());
    }

    public double getQps() {
        return qps;
    }

    public int getBurst() {
        return burst;
    }

    public String getName() {
        return name;
    }

    public void shutdown() {
        // 共享调度池不归本桶所有：只停本桶的周期任务，由容器统一关池（2026-12-29 统一线程池管理）
        if (!sharedScheduler) {
            scheduler.shutdownNow();
        }
    }
}
