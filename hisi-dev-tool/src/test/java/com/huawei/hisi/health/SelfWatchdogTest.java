package com.huawei.hisi.health;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自检看门狗（2026-12-23 远端 Poller 僵尸事故 P1）：探测/计数/退出判定与 Spring 解耦，
 * 这里直接驱动 {@link SelfWatchdog#tick()} 验证三条规则：
 * 连续 N 次失败才退出、成功清零计数、宽限期内失败不计数。
 */
@DisplayName("自检看门狗")
class SelfWatchdogTest {

    @TempDir
    Path tmp;

    private static final long NOW = 1_735_000_000_000L;

    private static SelfWatchdog watchdog(boolean ok, int graceSeconds, AtomicReference<String> exitReason,
                                         AtomicLong now, Path marker) {
        return new SelfWatchdog(true, 30, 3, graceSeconds,
                "http://127.0.0.1:8080/actuator/health", 1000,
                () -> ok, exitReason::set, marker, now::get);
    }

    @Test
    @DisplayName("连续 3 次失败触发退出，并落盘标记文件；第 4 次不会重复触发")
    void threeConsecutiveFailuresTriggersExitOnce() throws Exception {
        AtomicReference<String> reason = new AtomicReference<>();
        AtomicLong now = new AtomicLong(NOW);
        Path marker = tmp.resolve("watchdog-exit.log");
        SelfWatchdog w = watchdog(false, 0, reason, now, marker);
        w.start();

        w.tick();
        w.tick();
        assertNull(reason.get(), "两次失败还不该退出");
        assertEquals(2, w.consecutiveFailures());

        w.tick();
        assertNotNull(reason.get(), "第三次失败应触发退出");
        assertTrue(reason.get().contains("3 次"), "退出原因应带连续失败次数: " + reason.get());

        // 退出只发生一次
        String first = reason.get();
        w.tick();
        assertEquals(first, reason.get(), "退出只能触发一次");

        List<String> lines = Files.readAllLines(marker);
        assertEquals(1, lines.size(), "标记文件应恰好落一行");
        assertTrue(lines.get(0).contains("3 次"), "标记内容应含失败次数");

        w.stop();
    }

    @Test
    @DisplayName("成功探测清零计数：失败-失败-成功-失败-失败 不触发退出")
    void successResetsCounter() {
        AtomicReference<String> reason = new AtomicReference<>();
        AtomicLong now = new AtomicLong(NOW);
        boolean[] sequence = {false, false, true, false, false};
        java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger(0);
        SelfWatchdog w = new SelfWatchdog(true, 30, 3, 0,
                "http://127.0.0.1:8080/actuator/health", 1000,
                () -> sequence[idx.getAndIncrement()], reason::set, null, now::get);

        for (int i = 0; i < sequence.length; i++) {
            w.tick();
        }
        assertNull(reason.get(), "成功应清零计数，不该退出");
        assertEquals(2, w.consecutiveFailures());
    }

    @Test
    @DisplayName("宽限期内的失败不计数：启动后 30s 内连续失败也不退出")
    void failuresInGracePeriodDoNotCount() {
        AtomicReference<String> reason = new AtomicReference<>();
        AtomicLong now = new AtomicLong(NOW);
        SelfWatchdog w = watchdog(false, 60, reason, now, null);
        w.start();

        w.tick();
        w.tick();
        w.tick();
        assertNull(reason.get(), "宽限期内失败不计数");
        assertEquals(0, w.consecutiveFailures());

        now.addAndGet(61_000); // 宽限期已过
        w.tick();
        w.tick();
        w.tick();
        assertNotNull(reason.get(), "宽限期过后连续失败应触发退出");
    }

    @Test
    @DisplayName("disabled 时不计数不退出")
    void disabledWatchdogDoesNothing() {
        AtomicReference<String> reason = new AtomicReference<>();
        SelfWatchdog w = new SelfWatchdog(false, 30, 3, 0,
                "http://127.0.0.1:8080/actuator/health", 1000,
                () -> false, reason::set, null, () -> NOW);
        w.start();
        for (int i = 0; i < 5; i++) {
            w.tick();
        }
        assertNull(reason.get());
        assertEquals(0, w.consecutiveFailures());
    }
}
