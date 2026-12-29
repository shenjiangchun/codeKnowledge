package com.huawei.hisi.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 线程池收口护栏：主代码里凡是自己 {@code Executors.new*} 出来的线程池，归属类必须能在停机时关掉它。
 *
 * <p>背景（v6.0 架构治理 P0-2）：13 个类各自持有私有线程池却没有关闭钩子。这些池绝大多数用守护线程，JVM 退出并不等它们，
 * 但线程与调度器从没有被显式释放过；MergeAnalysisService 里唯一的非守护池没有任何调用方；
 * AgentChatController 的对话流池是无界的 newCachedThreadPool。
 * 这里按源码扫一遍，防止以后再冒出不带 {@code @PreDestroy} 的私有池。</p>
 *
 * <p>放行三类：类里有 {@code @PreDestroy}；池是 Spring 托管的 {@code ThreadPoolTaskExecutor}（容器负责关闭）；
 * 池是方法内局部变量且在 finally 里关闭（{@code pool.shutdown()}）。其余一律失败。</p>
 */
class ExecutorShutdownGuardTest {

    /** 这些文件里的 Executors 调用已逐个人工确认有归属方负责关闭，写明原因。 */
    private static final java.util.Map<String, String> KNOWN_MANAGED = java.util.Map.of(
            // 方法内局部池：try/finally 里 pool.shutdown()
            "mergeanalysis/service/TestScopeService.java", "method-local pool closed in finally",
            // 令牌桶（2026-12-29 统一线程池管理）：生产走 LlmGateway 注入的共享 Spring 调度池
            // （容器统一关闭）；Executors.new 仅存在于非 Spring 单测兜底构造，shutdown() 只关自持池
            "utils/TokenBucketRateLimiter.java", "shared Spring scheduler injected by LlmGateway; fallback self-owned for tests, closed by shutdown()",
            // 自检看门狗（2026-12-23）：stop() 由 SelfWatchdogAutoConfig 在 ContextClosedEvent 时调用（stop 幂等）
            "health/SelfWatchdog.java", "stop() called by SelfWatchdogAutoConfig on ContextClosedEvent"
    );

    private static final Pattern EXECUTORS_NEW = Pattern.compile("Executors\\.new\\w+\\s*\\(");

    @Test
    @DisplayName("主代码里自建的线程池都有停机关闭路径（@PreDestroy / Spring 托管 / 方法内 finally）")
    void everyPrivatelyCreatedExecutorPoolHasAShutdownPath() throws IOException {
        Path root = Paths.get("src", "main", "java");
        assertTrue(Files.isDirectory(root), "应在 hisi-dev-tool 模块目录下运行，找不到 " + root.toAbsolutePath());

        List<String> offenders;
        try (Stream<Path> files = Files.walk(root)) {
            offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .flatMap(p -> check(p).stream())
                    .sorted()
                    .toList();
        }
        assertTrue(offenders.isEmpty(),
                "以下文件自建了线程池但没有停机关闭路径（加 @PreDestroy，或改用 Spring 托管的 ThreadPoolTaskExecutor）：\n"
                        + String.join("\n", offenders));
    }

    private static java.util.List<String> check(Path file) {
        String relative = file.toString().replace('\\', '/');
        int idx = relative.indexOf("com/huawei/hisi/");
        String rel = idx >= 0 ? relative.substring(idx + "com/huawei/hisi/".length()) : relative;
        String source;
        try {
            source = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        Matcher m = EXECUTORS_NEW.matcher(source);
        if (!m.find()) {
            return List.of();
        }
        if (source.contains("@PreDestroy") || source.contains("ThreadPoolTaskExecutor") || KNOWN_MANAGED.containsKey(rel)) {
            return List.of();
        }
        return List.of("src/main/java/com/huawei/hisi/" + rel + " -> " + m.group().trim());
    }
}
