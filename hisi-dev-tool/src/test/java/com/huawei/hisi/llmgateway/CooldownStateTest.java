package com.huawei.hisi.llmgateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CooldownState")
class CooldownStateTest {

    private static final class MutableClock extends Clock {
        private long millis = 0;
        @Override public ZoneId getZone() { return ZoneId.systemDefault(); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        void advance(long ms) { millis += ms; }
    }

    @Test
    @DisplayName("首次 429 进 base 冷却，连续 429 指数退避并封顶")
    void exponentialBackoff() {
        MutableClock clock = new MutableClock();
        CooldownState c = new CooldownState(clock, 20, 120);

        c.enterFailure(); // strikes 0 → 20s
        assertThat(c.remainingMillis(0)).isEqualTo(20_000);
        clock.advance(20_000);
        assertThat(c.isCooling(clock.instant().toEpochMilli())).isFalse();

        c.enterFailure(); // strikes 1 → 40s
        assertThat(c.remainingMillis(20_000)).isEqualTo(40_000);
        c.enterFailure(); // strikes 2 → 80s
        assertThat(c.remainingMillis(20_000)).isEqualTo(80_000);
        c.enterFailure(); // strikes 3 → 120s（封顶）
        assertThat(c.remainingMillis(20_000)).isEqualTo(120_000);
        c.enterFailure(); // strikes 4 → 仍 120s
        assertThat(c.remainingMillis(20_000)).isEqualTo(120_000);
    }

    @Test
    @DisplayName("恢复后 clear 重置连击")
    void clearResetsStrikes() {
        MutableClock clock = new MutableClock();
        CooldownState c = new CooldownState(clock, 20, 120);
        c.enterFailure();
        c.enterFailure();
        assertThat(c.strikes()).isEqualTo(2);
        c.clear();
        assertThat(c.strikes()).isZero();
        c.enterFailure();
        assertThat(c.remainingMillis(0)).isEqualTo(20_000);
    }
}
