package com.huawei.hisi.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * 进程内自检看门狗（2026-12-23 远端 Tomcat Poller 死亡事故 P1 修复）。
 *
 * <p>事故形态：Full GC 风暴期间 OOM 抛在 {@code NioEndpoint$Poller} 线程上，Tomcat 的
 * {@code catch(Throwable) → ExceptionUtils.handleThrowable} 对 {@code VirtualMachineError} 在
 * {@code log.error} 之前重抛——Poller 静默死亡、零日志、不自愈；Acceptor 照常收连接，
 * 进程变成「TCP 通、HTTP 永不回」的僵尸（登录无限转圈）。</p>
 *
 * <p>本类用一个独立调度线程每 {@code intervalSeconds} 秒向自身端口发一次<b>真实 HTTP 探测</b>
 * （出站连接不经过 Tomcat Poller——Poller 死后能建立 TCP 但读超时，探测照样失败），
 * 连续 {@code failThreshold} 次失败 → 写错误日志 + 落盘标记文件 → {@code System.exit(1)}：
 * 宁可死透，不要僵尸。外部拉起（计划任务 / WinSW / 手工）负责把进程带回来，与启动脚本的
 * {@code -XX:+ExitOnOutOfMemoryError} 配合成闭环。</p>
 *
 * <p>设计要点：探测与退出逻辑与 Spring 解耦（{@code tick()} 可被测试直接驱动），
 * HTTP 探测与 {@code System::exit} 由 {@link SelfWatchdogAutoConfig} 注入真实现；
 * 启动宽限期（grace）内失败不计数，避免慢启动被误杀；端口解析不到（测试/无 web 环境）不启动。</p>
 */
public class SelfWatchdog {

    private static final Logger log = LoggerFactory.getLogger(SelfWatchdog.class);

    /** 探测一次自身健康端点。返回 true = 服务正常响应。 */
    public interface Probe {
        boolean ok();
    }

    /** 触发退出。生产实现是 {@code System::exit}；测试注入假实现。 */
    public interface ExitHook {
        void exit(String reason);
    }

    private final boolean enabled;
    private final int intervalSeconds;
    private final int failThreshold;
    private final int gracePeriodSeconds;
    private final String probeUrl;
    private final int probeTimeoutMs;
    private final Probe probe;
    private final ExitHook exitHook;
    private final Path markerFile;
    private final LongSupplier nowMillis;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean exitFired = new AtomicBoolean(false);
    private volatile int consecutiveFailures = 0;
    private volatile long startedAtMillis = 0;
    private ScheduledExecutorService scheduler;

    public SelfWatchdog(boolean enabled, int intervalSeconds, int failThreshold, int gracePeriodSeconds,
                        String probeUrl, int probeTimeoutMs, Probe probe, ExitHook exitHook,
                        Path markerFile, LongSupplier nowMillis) {
        this.enabled = enabled;
        this.intervalSeconds = Math.max(1, intervalSeconds);
        this.failThreshold = Math.max(1, failThreshold);
        this.gracePeriodSeconds = Math.max(0, gracePeriodSeconds);
        this.probeUrl = probeUrl;
        this.probeTimeoutMs = Math.max(1, probeTimeoutMs);
        this.probe = probe;
        this.exitHook = exitHook;
        this.markerFile = markerFile;
        this.nowMillis = nowMillis;
    }

    /** 启动调度线程；幂等。disabled 时什么都不做。 */
    public synchronized void start() {
        if (!enabled || started.getAndSet(true)) {
            return;
        }
        startedAtMillis = nowMillis.getAsLong();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "self-watchdog");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::tickSafe, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        log.info("[SelfWatchdog] 自检看门狗已启动：interval={}s failThreshold={} grace={}s probe={}",
                intervalSeconds, failThreshold, gracePeriodSeconds, probeUrl);
    }

    /** 停止调度线程；幂等。 */
    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        started.set(false);
    }

    /** 一轮探测与判定：成功清零计数，失败累加，达到阈值触发退出。测试直接驱动这一层。 */
    void tick() {
        if (!enabled || exitFired.get()) {
            return;
        }
        boolean ok;
        try {
            ok = probe.ok();
        } catch (RuntimeException e) {
            ok = false;
        }
        if (ok) {
            consecutiveFailures = 0;
            return;
        }
        // 宽限期：刚启动的服务（依赖初始化、端口就绪）不计失败
        if (nowMillis.getAsLong() - startedAtMillis < TimeUnit.SECONDS.toMillis(gracePeriodSeconds)) {
            consecutiveFailures = 0;
            return;
        }
        consecutiveFailures++;
        log.warn("[SelfWatchdog] 自身健康探测失败 {}/{}（{}）", consecutiveFailures, failThreshold, probeUrl);
        if (consecutiveFailures >= failThreshold) {
            fireExit();
        }
    }

    private void tickSafe() {
        try {
            tick();
        } catch (Throwable t) {
            // 看门狗自己绝不能挂掉调度：吞掉一切，下轮再试
            log.warn("[SelfWatchdog] 本轮探测异常（忽略，下轮重试）", t);
        }
    }

    private void fireExit() {
        if (!exitFired.compareAndSet(false, true)) {
            return;
        }
        String reason = "[SelfWatchdog] 连续 " + consecutiveFailures + " 次自身健康探测失败（"
                + probeUrl + "，timeout=" + probeTimeoutMs + "ms）——疑似 Tomcat 服务线程已死（Poller 僵尸），"
                + "主动退出等待外部拉起，避免半死挂起";
        log.error(reason);
        appendMarker(reason);
        // 给 logback 一点时间把错误日志刷盘（FILE/CONSOLE 都是 immediateFlush，这里只作保险）
        try {
            Thread.sleep(300);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        exitHook.exit(reason);
    }

    /** 退出前落盘标记文件：即使 stdout 重定向失败/日志丢失，也留得下现场证据。 */
    private void appendMarker(String reason) {
        if (markerFile == null) {
            return;
        }
        try {
            if (markerFile.getParent() != null) {
                Files.createDirectories(markerFile.getParent());
            }
            String line = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(nowMillis.getAsLong()))
                    + " " + reason + System.lineSeparator();
            Files.writeString(markerFile, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("[SelfWatchdog] 退出标记文件写入失败：{}", e.getMessage());
        }
    }

    // ── 测试观测口 ──

    int consecutiveFailures() {
        return consecutiveFailures;
    }
}
