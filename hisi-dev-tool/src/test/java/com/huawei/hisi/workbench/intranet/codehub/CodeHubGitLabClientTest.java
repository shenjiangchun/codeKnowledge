package com.huawei.hisi.workbench.intranet.codehub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CodeHub GitLab 兼容客户端（v7.0 M3.1）：请求形状（方法/路径/鉴权头/表单体）+ 响应解析。
 * 夹具 = JDK 内置 HttpServer 的 GitLab 兼容子集（模拟件同款语义）。
 */
class CodeHubGitLabClientTest {

    private HttpServer server;
    private CodeHubGitLabClient client;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastToken = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastMethod.set(exchange.getRequestMethod());
            lastPath.set(exchange.getRequestURI().getPath());
            lastToken.set(exchange.getRequestHeaders().getFirst("PRIVATE-TOKEN"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String response;
            if (lastPath.get().endsWith("/projects")) {
                response = "[{\"id\":1,\"path\":\"demo\"}]";
            } else if (lastPath.get().contains("/merge_requests") && !lastPath.get().endsWith("/merge_requests/")) {
                response = "{\"iid\":42,\"title\":\"修复\",\"state\":\"opened\"}";
            } else if (lastPath.get().contains("/repository/branches")) {
                response = "{\"name\":\"fix/issue-7\",\"commit\":{\"id\":\"abc\"}}";
            } else if (lastPath.get().contains("/hooks")) {
                response = "{\"id\":9}";
            } else {
                response = "[]";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        CodeHubProperties properties = new CodeHubProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setToken("mock-token");
        client = new CodeHubGitLabClient(properties);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("四组接口的请求形状与鉴权头")
    void requestShapes() {
        List<Map<String, Object>> projects = client.listProjects();
        assertEquals("GET", lastMethod.get());
        assertEquals("/api/v4/projects", lastPath.get());
        assertEquals("mock-token", lastToken.get());
        assertEquals(1, projects.size());

        client.createBranch("p1", "fix/issue-7", "master");
        assertEquals("POST", lastMethod.get());
        assertEquals("/api/v4/projects/p1/repository/branches", lastPath.get());
        assertTrue(lastBody.get().contains("branch=fix%2Fissue-7"));
        assertTrue(lastBody.get().contains("ref=master"));

        Map<String, Object> mr = client.createMergeRequest("p1", "fix/issue-7", "master", "修复 #7");
        assertEquals("/api/v4/projects/p1/merge_requests", lastPath.get());
        assertTrue(lastBody.get().contains("source_branch=fix%2Fissue-7"));
        assertTrue(lastBody.get().contains("title=%E4%BF%AE%E5%A4%8D+%237"), "标题 URL 编码: " + lastBody.get());
        assertEquals(42, mr.get("iid"));

        Map<String, Object> hook = client.createWebhook("p1", "http://x/hook", "secret", "merge_request");
        assertEquals("/api/v4/projects/p1/hooks", lastPath.get());
        assertTrue(lastBody.get().contains("token=secret"));
        assertEquals(9, hook.get("id"));
    }

    @Test
    @DisplayName("未配置判定：开关/地址/令牌任一缺失即不可用")
    void configuredCheck() {
        CodeHubProperties off = new CodeHubProperties();
        off.setBaseUrl("http://x");
        off.setToken("t");
        assertFalse(new CodeHubGitLabClient(off).isConfigured(), "开关关 → 不可用");
        off.setEnabled(true);
        off.setToken(null);
        assertFalse(new CodeHubGitLabClient(off).isConfigured(), "无令牌 → 不可用");
        off.setToken("t");
        off.setBaseUrl(null);
        assertFalse(new CodeHubGitLabClient(off).isConfigured(), "无地址 → 不可用");
    }

    @Test
    @DisplayName("服务端 5xx → 异常上抛（交付阶段据此判失败）")
    void serverErrorThrows() throws IOException {
        server.stop(0);
        CodeHubProperties bad = new CodeHubProperties();
        bad.setEnabled(true);
        bad.setBaseUrl("http://127.0.0.1:1");
        bad.setToken("t");
        bad.setConnectTimeoutMs(1000);
        CodeHubGitLabClient broken = new CodeHubGitLabClient(bad);
        boolean thrown = false;
        try {
            broken.createBranch("p1", "b", "master");
        } catch (IllegalStateException e) {
            thrown = true;
        }
        assertTrue(thrown);
    }
}
