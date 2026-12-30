package com.huawei.hisi.utils;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 零依赖令牌桶限流器。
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
 * <p>2026-12-30 REL-3：改为<b>惰性补桶</b>（lazy refill）——不再注册周期补充任务，
 * 每次取令牌/查可用数时按 {@code System.nanoTime()} 与上次补充时间的差就地计算。
 * 此前周期 refill 跑在共享的 4 线程 {@code hisiTaskScheduler} 上，长定时任务占满池时
 * 令牌不再补充、LLM 准入全部饿死；惰性补桶后调度池忙闲与限流完全解耦。
 * 4 参构造器保留以兼容调用方（sharedScheduler 参数已不再使用）。
 */
@Slf4j
public class TokenBucketRateLimiter {

    private final String name;
    private final int burst;
    private final double qps;
    private final long periodNanos;
    /** 公平锁：等价于旧的公平 Semaphore，避免高并发下等待线程饿死。 */
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Condition changed = lock.newCondition();
    /** 当前可用令牌数（整数语义；用 double 保存是为了与时间差计算免去取整误差）。 */
    private double tokens;
    private long lastRefillNanos;
    private volatile boolean shutdown;

    /** 自持调度器（非 Spring 场景/单测用）——惰性补桶后不再创建任何线程。 */
    public TokenBucketRateLimiter(String name, double qps, int burst) {
        this(name, qps, burst, null);
    }

    /**
     * 4 参构造（2026-12-29 统一线程池管理时新增）：{@code sharedScheduler} 参数仅为兼容保留，
     * 桶已不再注册周期补充任务，因此不会占用调度池线程。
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
        this.periodNanos = Math.max(1_000_000L, (long) (1_000_000_000.0 / qps));  // 不允许 < 1ms 一次的补充
        this.tokens = burst;
        this.lastRefillNanos = System.nanoTime();
        log.info("[TokenBucket] '{}' initialized: qps={}, burst={}, refillPeriod={}ns, lazyRefill=true (sharedScheduler={})",
                name, qps, burst, periodNanos, sharedScheduler != null);
    }

    /** 按经过时间就地补桶（调用方必须持有 lock）。 */
    private void refillLocked() {
        long now = System.nanoTime();
        if (tokens >= burst) {
            lastRefillNanos = now;
            return;
        }
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) {
            return;
        }
        long added = elapsed / periodNanos;
        if (added <= 0) {
            return;
        }
        long remainder = elapsed - added * periodNanos;
        tokens = Math.min(burst, tokens + added);
        // 保留不足一个周期的零头，让补充节拍平滑
        lastRefillNanos = (tokens >= burst) ? now : now - remainder;
        changed.signalAll();
    }

    /** 距离下一个令牌的等待纳秒数（<=0 表示随时可补）。调用方必须持有 lock。 */
    private long nanosUntilNextTokenLocked() {
        return periodNanos - (System.nanoTime() - lastRefillNanos);
    }

    /**
     * 阻塞获取 1 个令牌。
     */
    public void acquire() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (true) {
                refillLocked();
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return;
                }
                long waitNanos = nanosUntilNextTokenLocked();
                if (waitNanos <= 0) {
                    continue;
                }
                changed.awaitNanos(waitNanos);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 阻塞获取 1 个令牌（不可中断，遇 InterruptedException 仍重设中断标志后再次尝试）。
     * 调用方不愿处理 InterruptedException 时使用。
     */
    public void acquireUninterruptibly() {
        boolean interrupted = false;
        lock.lock();
        try {
            while (true) {
                refillLocked();
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    break;
                }
                long waitNanos = nanosUntilNextTokenLocked();
                if (waitNanos <= 0) {
                    continue;
                }
                try {
                    changed.awaitNanos(waitNanos);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            lock.unlock();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 带超时获取 1 个令牌。
     *
     * @return true 表示获取成功；false 表示超时未拿到
     */
    public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
        long timeoutNanos = unit.toNanos(Math.max(0L, timeout));
        long deadline = System.nanoTime() + timeoutNanos;
        lock.lockInterruptibly();
        try {
            while (true) {
                refillLocked();
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return true;
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                long waitNanos = nanosUntilNextTokenLocked();
                if (waitNanos <= 0) {
                    continue;
                }
                changed.awaitNanos(Math.min(remaining, waitNanos));
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 当前可用令牌数（监控用）。
     */
    public int availablePermits() {
        lock.lock();
        try {
            refillLocked();
            return (int) Math.floor(tokens + 1e-9);
        } finally {
            lock.unlock();
        }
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
        shutdown = true;
        lock.lock();
        try {
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
