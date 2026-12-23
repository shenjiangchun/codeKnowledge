package com.huawei.hisi.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 自检看门狗装配（2026-12-23，远端 Tomcat Poller 死亡事故 P1）：
 * 把真实 HTTP 探测与 {@code System::exit} 注入 {@link SelfWatchdog}，应用就绪后启动、上下文关闭时停止。
 *
 * <p>默认开启；{@code hisi.self-watchdog.enabled=false} 可整体关闭。
 * 探测目标是自身端口的 {@code /actuator/health}（版本无关的轻量端点）；
 * 端口解析不到（MOCK 测试环境等）时不启动，避免误杀测试 JVM。</p>
 */
@Component
public class SelfWatchdogAutoConfig {

    private static final Logger log = LoggerFactory.getLogger(SelfWatchdogAutoConfig.class);

    private final SelfWatchdog watchdog;
    private final boolean enabled;

    public SelfWatchdogAutoConfig(Environment environment,
                                  @Value("${hisi.self-watchdog.enabled:true}") boolean enabled,
                                  @Value("${hisi.self-watchdog.probe-url:}") String probeUrlOverride,
                                  @Value("${hisi.self-watchdog.interval-seconds:30}") int intervalSeconds,
                                  @Value("${hisi.self-watchdog.fail-threshold:3}") int failThreshold,
                                  @Value("${hisi.self-watchdog.grace-period-seconds:60}") int gracePeriodSeconds,
                                  @Value("${hisi.self-watchdog.probe-timeout-ms:10000}") int probeTimeoutMs) {
        this.enabled = enabled;
        int port = resolvePort(environment);
        if (!enabled) {
            this.watchdog = null;
            log.info("[SelfWatchdog] 已关闭（hisi.self-watchdog.enabled=false）");
            return;
        }
        if (port <= 0 && (probeUrlOverride == null || probeUrlOverride.isBlank())) {
            this.watchdog = null;
            log.info("[SelfWatchdog] 端口解析不到（server.port 未定），不启动自检——测试/MOCK 环境属正常");
            return;
        }
        // probe-url 显式指定时优先（排障演练：指向死端口验证「探测失败 → 退出」闭环）
        String probeUrl = (probeUrlOverride == null || probeUrlOverride.isBlank())
                ? "http://127.0.0.1:" + port + "/actuator/health"
                : probeUrlOverride;
        Path marker = Path.of(System.getProperty("user.home"), ".hisi-devtool", "watchdog-exit.log");
        this.watchdog = new SelfWatchdog(true, intervalSeconds, failThreshold, gracePeriodSeconds,
                probeUrl, probeTimeoutMs, httpProbe(probeUrl, probeTimeoutMs),
                reason -> System.exit(1), marker, System::currentTimeMillis);
    }

    /** 端口：先看 local.server.port（RANDOM_PORT 测试时的真实端口），再看 server.port。 */
    private static int resolvePort(Environment environment) {
        for (String key : new String[]{"local.server.port", "server.port"}) {
            String raw = environment.getProperty(key);
            if (raw != null && !raw.isBlank()) {
                try {
                    return Integer.parseInt(raw.trim());
                } catch (NumberFormatException ignored) {
                    // 继续试下一个
                }
            }
        }
        return 0;
    }

    /** 真实 HTTP 探测：GET 健康端点，200 才算活着；连接/读超时、连接拒绝、非 200 一律失败。 */
    private static SelfWatchdog.Probe httpProbe(String url, int timeoutMs) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        return () -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMillis(timeoutMs))
                        .GET()
                        .build();
                HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                return response.statusCode() == 200;
            } catch (Exception e) {
                return false;
            }
        };
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (watchdog != null) {
            watchdog.start();
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void onClose() {
        if (watchdog != null) {
            watchdog.stop();
        }
    }
}
