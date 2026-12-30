package com.huawei.hisi.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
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
 * 探测目标是自身端口的 {@code /actuator/health}；端口从<b>实际 web 服务器</b>取
 * （默认 8080、显式 server.port、RANDOM_PORT 都覆盖）——2026-12-23 远端复核发现初版只读
 * server.port 属性，默认 8080 部署会静默不启动、裸奔不受保护。非 web 环境（MOCK 测试切片）
 * 没有服务器可探测，不启动。</p>
 */
@Component
public class SelfWatchdogAutoConfig {

    private static final Logger log = LoggerFactory.getLogger(SelfWatchdogAutoConfig.class);

    private final Environment environment;
    private final boolean enabled;
    private final String probeUrlOverride;
    private final int intervalSeconds;
    private final int failThreshold;
    private final int gracePeriodSeconds;
    private final int probeTimeoutMs;

    private volatile SelfWatchdog watchdog;

    public SelfWatchdogAutoConfig(Environment environment,
                                  @Value("${hisi.self-watchdog.enabled:true}") boolean enabled,
                                  @Value("${hisi.self-watchdog.probe-url:}") String probeUrlOverride,
                                  @Value("${hisi.self-watchdog.interval-seconds:30}") int intervalSeconds,
                                  @Value("${hisi.self-watchdog.fail-threshold:3}") int failThreshold,
                                  @Value("${hisi.self-watchdog.grace-period-seconds:60}") int gracePeriodSeconds,
                                  @Value("${hisi.self-watchdog.probe-timeout-ms:10000}") int probeTimeoutMs) {
        this.environment = environment;
        this.enabled = enabled;
        this.probeUrlOverride = probeUrlOverride;
        this.intervalSeconds = intervalSeconds;
        this.failThreshold = failThreshold;
        this.gracePeriodSeconds = gracePeriodSeconds;
        this.probeTimeoutMs = probeTimeoutMs;
    }

    /**
     * 解析探测目标端口：
     * <ol>
     *   <li>实际 web 服务器端口（默认 8080 / 显式 server.port / RANDOM_PORT 全覆盖）；</li>
     *   <li>环境属性 {@code local.server.port} / {@code server.port} 兜底；</li>
     *   <li>web 上下文存在但端口拿不到：回落 Spring Boot 默认 8080，不让默认部署裸奔；</li>
     *   <li>非 web 上下文（MOCK 测试切片）：返回 0 = 不启动。</li>
     * </ol>
     */
    static int resolvePort(Environment environment, ApplicationContext context) {
        if (context instanceof WebServerApplicationContext web && web.getWebServer() != null) {
            int port = web.getWebServer().getPort();
            if (port > 0) {
                return port;
            }
        }
        for (String key : new String[]{"local.server.port", "server.port"}) {
            String raw = environment.getProperty(key);
            if (raw != null && !raw.isBlank()) {
                try {
                    int port = Integer.parseInt(raw.trim());
                    if (port > 0) {
                        return port;
                    }
                } catch (NumberFormatException ignored) {
                    // 继续试下一个
                }
            }
        }
        if (context instanceof WebServerApplicationContext) {
            return 8080; // Spring Boot 默认端口
        }
        return 0;
    }

    /**
     * 真实 HTTP 探测：GET 健康端点。
     *
     * <p>2026-12-30 修正（真机误杀事故）：「活着」的判据是<b>收到 HTTP 响应</b>（连接 + 读响应都在时限内完成），
     * 而不是 200——看门狗防的是 Poller 僵尸（连接通但永不回包 → 读超时/异常失败）。
     * {@code /actuator/health} 在依赖（Neo4j 等）DOWN 时会回 503，那是依赖健康度而不是 HTTP 服务死亡；
     * 此前按 200 判定，Neo4j 认证失败时健康检查连回 503，3 次后看门狗把健康的演示后端自己 System.exit 了。</p>
     */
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
                return isAliveStatus(response.statusCode());
            } catch (Exception e) {
                return false;
            }
        };
    }

    /** 收到任何 HTTP 响应（含 503 依赖 DOWN 的健康报告）都算 HTTP 层活着；超时/连接异常才是失败。 */
    static boolean isAliveStatus(int statusCode) {
        return statusCode > 0;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady(ApplicationReadyEvent event) {
        if (!enabled) {
            log.info("[SelfWatchdog] 已关闭（hisi.self-watchdog.enabled=false）");
            return;
        }
        String probeUrl;
        if (probeUrlOverride != null && !probeUrlOverride.isBlank()) {
            // 显式指定时优先（排障演练：指向死端口验证「探测失败 → 退出」闭环）
            probeUrl = probeUrlOverride;
        } else {
            int port = resolvePort(environment, event.getApplicationContext());
            if (port <= 0) {
                log.info("[SelfWatchdog] 非 web 环境（端口解析不到），不启动自检——测试/MOCK 切片属正常");
                return;
            }
            probeUrl = "http://127.0.0.1:" + port + "/actuator/health";
        }
        Path marker = Path.of(System.getProperty("user.home"), ".hisi-devtool", "watchdog-exit.log");
        SelfWatchdog w = new SelfWatchdog(true, intervalSeconds, failThreshold, gracePeriodSeconds,
                probeUrl, probeTimeoutMs, httpProbe(probeUrl, probeTimeoutMs),
                reason -> System.exit(1), marker, System::currentTimeMillis);
        this.watchdog = w;
        w.start();
    }

    @EventListener(ContextClosedEvent.class)
    public void onClose() {
        if (watchdog != null) {
            watchdog.stop();
        }
    }
}
