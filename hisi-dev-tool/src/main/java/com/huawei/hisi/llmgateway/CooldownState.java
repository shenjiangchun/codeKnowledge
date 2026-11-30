package com.huawei.hisi.llmgateway;

import java.time.Clock;

/**
 * 通道级 429 冷却状态机：首次 429 即进入冷却，连续 429 指数退避
 * （base → 2x → 4x …，封顶 max）。线程安全。
 */
public class CooldownState {

    private final Clock clock;
    private final long baseSeconds;
    private final long maxSeconds;

    private volatile long untilEpochMillis;
    private volatile int strikes;

    public CooldownState(long baseSeconds, long maxSeconds) {
        this(Clock.systemDefaultZone(), baseSeconds, maxSeconds);
    }

    CooldownState(Clock clock, long baseSeconds, long maxSeconds) {
        this.clock = clock;
        this.baseSeconds = baseSeconds;
        this.maxSeconds = maxSeconds;
    }

    /** 记录一次上游 429：按当前连击次数指数退避进入冷却。 */
    public synchronized void enterFailure() {
        long seconds = Math.min(baseSeconds * (1L << Math.min(strikes, 6)), maxSeconds);
        strikes++;
        untilEpochMillis = clock.millis() + seconds * 1000L;
    }

    /** 距离冷却结束还剩多少毫秒；0 = 不在冷却。 */
    public synchronized long remainingMillis(long nowMillis) {
        return Math.max(0L, untilEpochMillis - nowMillis);
    }

    public synchronized boolean isCooling(long nowMillis) {
        return remainingMillis(nowMillis) > 0;
    }

    /** 冷却结束且通道恢复后清空连击。 */
    public synchronized void clear() {
        untilEpochMillis = 0;
        strikes = 0;
    }

    public int strikes() {
        return strikes;
    }
}
