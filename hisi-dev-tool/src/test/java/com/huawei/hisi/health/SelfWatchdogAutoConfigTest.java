package com.huawei.hisi.health;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 看门狗端口解析（2026-12-23 远端复核发现的缺陷）：初版只读 server.port 属性——
 * 默认 8080 部署（不显式配端口）时解析不到、看门狗静默不启动、裸奔不受保护。
 * 现在优先从实际 web 服务器取端口；MOCK 测试环境（无 web 服务器）仍不启动。
 */
@DisplayName("自检看门狗端口解析")
class SelfWatchdogAutoConfigTest {

    @Test
    @DisplayName("web 服务器实际端口优先：默认 8080 部署能取到端口（远端缺陷场景）")
    void resolvesFromActualWebServerPort() {
        WebServer server = mock(WebServer.class);
        when(server.getPort()).thenReturn(8080);
        WebServerApplicationContext ctx = mock(WebServerApplicationContext.class);
        when(ctx.getWebServer()).thenReturn(server);

        assertEquals(8080, SelfWatchdogAutoConfig.resolvePort(new MockEnvironment(), ctx));
    }

    @Test
    @DisplayName("RANDOM_PORT / 显式端口也取实际端口")
    void resolvesRandomOrExplicitPort() {
        WebServer server = mock(WebServer.class);
        when(server.getPort()).thenReturn(0); // 端口 0 时回落环境属性
        WebServerApplicationContext ctx = mock(WebServerApplicationContext.class);
        when(ctx.getWebServer()).thenReturn(server);

        MockEnvironment env = new MockEnvironment().withProperty("local.server.port", "51234");
        assertEquals(51234, SelfWatchdogAutoConfig.resolvePort(env, ctx));
    }

    @Test
    @DisplayName("web 上下文取不到端口时回落 Spring Boot 默认 8080")
    void fallsBackToSpringBootDefault() {
        WebServerApplicationContext ctx = mock(WebServerApplicationContext.class);
        when(ctx.getWebServer()).thenReturn(null);

        assertEquals(8080, SelfWatchdogAutoConfig.resolvePort(new MockEnvironment(), ctx));
    }

    @Test
    @DisplayName("非 web 环境（MOCK 测试切片）返回 0 = 不启动，避免误杀测试 JVM")
    void mockTestEnvironmentGetsZero() {
        ApplicationContext ctx = mock(ApplicationContext.class);
        assertEquals(0, SelfWatchdogAutoConfig.resolvePort(new MockEnvironment(), ctx));
    }

    @Test
    @DisplayName("探针判活：收到响应（含 503 依赖 DOWN 的健康报告）算活着——防真机误杀；只有超时/连接异常才是死")
    void anyHttpResponseCountsAsAlive() {
        // 2026-12-30 真机误杀：Neo4j 认证失败时 /actuator/health 回 503，按 200 判活导致看门狗自退
        org.junit.jupiter.api.Assertions.assertTrue(SelfWatchdogAutoConfig.isAliveStatus(200));
        org.junit.jupiter.api.Assertions.assertTrue(SelfWatchdogAutoConfig.isAliveStatus(503),
                "依赖 DOWN 的 503 是 HTTP 层正常响应，不能当作服务死亡");
    }
}
