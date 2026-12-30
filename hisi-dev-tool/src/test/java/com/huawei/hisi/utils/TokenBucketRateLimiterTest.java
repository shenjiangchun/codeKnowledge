package com.huawei.hisi.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * REL-3（2026-12-30）：令牌桶改为惰性补桶后：
 * - 不依赖任何调度线程来补令牌（共享调度池被长任务占满时不再饿死准入）；
 * - 基本语义（初始 burst 满桶、按 qps 周期补 1 个、超时返回 false）保持。
 */
@DisplayName("TokenBucketRateLimiter（惰性补桶）")
class TokenBucketRateLimiterTest {

    @Test
    @DisplayName("共享调度池已停机也能补令牌：不再依赖周期调度任务")
    void refillsWithoutAnySchedulerThread() throws Exception {
        ScheduledExecutorService deadScheduler = Executors.newSingleThreadScheduledExecutor();
        deadScheduler.shutdownNow();
        TokenBucketRateLimiter bucket = new TokenBucketRateLimiter("t-dead-sched", 20.0, 1, deadScheduler);
        // 用掉初始的 1 个令牌
        assertThat(bucket.tryAcquire(10, TimeUnit.MILLISECONDS)).isTrue();
        // 调度器已死：若仍依赖周期 refill 这里将永远拿不到；惰性补桶在 ~50ms 后应补出下一个令牌
        long start = System.nanoTime();
        assertThat(bucket.tryAcquire(1000, TimeUnit.MILLISECONDS)).isTrue();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsedMs).isLessThan(900);
    }

    @Test
    @DisplayName("初始满桶 burst 个令牌；耗尽后按 qps 周期补充，超时返回 false")
    void burstThenRefillAndTimeout() throws Exception {
        TokenBucketRateLimiter bucket = new TokenBucketRateLimiter("t-semantics", 10.0, 3); // 每 100ms 补 1 个
        assertThat(bucket.availablePermits()).isEqualTo(3);
        assertThat(bucket.tryAcquire(0, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(bucket.tryAcquire(0, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(bucket.tryAcquire(0, TimeUnit.MILLISECONDS)).isTrue();
        // 已耗尽：立即取必须失败（不等下一周期）
        assertThat(bucket.tryAcquire(0, TimeUnit.MILLISECONDS)).isFalse();
        // 给足一个周期以上：能补到并取到
        assertThat(bucket.tryAcquire(350, TimeUnit.MILLISECONDS)).isTrue();
    }

    @Test
    @DisplayName("availablePermits 反映惰性补充后的可用数")
    void availablePermitsReflectsLazyRefill() throws Exception {
        TokenBucketRateLimiter bucket = new TokenBucketRateLimiter("t-avail", 50.0, 1); // 每 20ms 补 1 个
        assertThat(bucket.tryAcquire(0, TimeUnit.MILLISECONDS)).isTrue();
        assertThat(bucket.availablePermits()).isZero();
        Thread.sleep(60);
        assertThat(bucket.availablePermits()).isGreaterThanOrEqualTo(1);
    }
}
