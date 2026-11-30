package com.huawei.hisi.llmgateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ChannelLimiter")
class ChannelLimiterTest {

    private static LlmGatewayProperties.Channel channel(int maxInflight, double rpm, int burst) {
        LlmGatewayProperties.Channel c = new LlmGatewayProperties.Channel(maxInflight, rpm, burst);
        c.setInteractiveReserve(1);
        return c;
    }

    @Test
    @DisplayName("在途许可用完归还：maxInflight=1 时第二个请求要等第一个释放")
    void inflightPermitsReturned() throws Exception {
        ChannelLimiter limiter = new ChannelLimiter("t", channel(1, 10.0, 5));
        long deadline = System.currentTimeMillis() + 5_000;

        ChannelLimiter.Permit p1 = limiter.acquire(deadline, false);
        assertThat(limiter.inflightUsed()).isEqualTo(1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> second = pool.submit(() -> {
                ChannelLimiter.Permit p2 = limiter.acquire(System.currentTimeMillis() + 3_000, false);
                p2.close();
                return true;
            });
            // 第一份许可还占着：第二个线程应该拿不到（200ms 内未完成）
            Thread.sleep(200);
            assertThat(second.isDone()).isFalse();

            p1.close();
            assertThat(second.get(3, TimeUnit.SECONDS)).isTrue();
            assertThat(limiter.inflightUsed()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("准入预算耗尽抛超时异常（含冷却等待）")
    void admissionBudgetExhausted() {
        ChannelLimiter limiter = new ChannelLimiter("t", channel(1, 10.0, 5));
        // 触发冷却 20s，准入预算只给 300ms → 必须快速失败
        limiter.on429();
        assertThatThrownBy(() -> limiter.acquire(System.currentTimeMillis() + 300, false))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("准入超时");
    }

    @Test
    @DisplayName("批量流量同时占总量与批量车道两份名额")
    void batchOccupiesBothLanes() throws Exception {
        ChannelLimiter limiter = new ChannelLimiter("t", channel(3, 10.0, 5)); // 批量车道 = 3-1 = 2
        long deadline = System.currentTimeMillis() + 5_000;

        ChannelLimiter.Permit b1 = limiter.acquire(deadline, true);
        ChannelLimiter.Permit b2 = limiter.acquire(deadline, true);
        assertThat(limiter.inflightUsed()).isEqualTo(2);

        // 批量车道满（2）：第三个批量请求要等；交互流量还剩 1 个名额可直接进
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> third = pool.submit(() -> {
                ChannelLimiter.Permit p = limiter.acquire(System.currentTimeMillis() + 2_000, true);
                p.close();
                return true;
            });
            Thread.sleep(200);
            assertThat(third.isDone()).isFalse();

            ChannelLimiter.Permit interactive = limiter.acquire(deadline, false);
            interactive.close();

            b1.close();
            b2.close();
            assertThat(third.get(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Permit 幂等 close")
    void permitIdempotentClose() {
        ChannelLimiter limiter = new ChannelLimiter("t", channel(2, 10.0, 5));
        ChannelLimiter.Permit p = limiter.acquire(System.currentTimeMillis() + 2_000, false);
        p.close();
        p.close();
        assertThat(limiter.inflightUsed()).isZero();
    }
}
