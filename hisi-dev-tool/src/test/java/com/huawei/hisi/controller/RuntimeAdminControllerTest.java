package com.huawei.hisi.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.RuntimeProtocolService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行时管理接口（v7.0 M2.3）：列表按身份过滤；返回里不带令牌哈希。
 * 真实内存 SQLite。
 */
class RuntimeAdminControllerTest {

    private JdbcTemplate jdbc;
    private RuntimeRepository repository;
    private RuntimeProtocolService protocolService;
    private RuntimeAdminController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE team_runtime (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT NOT NULL,
                    version TEXT, token_hash TEXT, status TEXT NOT NULL DEFAULT 'ONLINE',
                    last_seen_at INTEGER, token_expires_at INTEGER, location TEXT DEFAULT 'local',
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        repository = new RuntimeRepository(jdbc);
        // 注册/轮换/吊销/认证只用仓库；唤醒服务在这条链路上不参与
        protocolService = new RuntimeProtocolService(repository, jdbc, null);
        controller = new RuntimeAdminController(repository, protocolService, new com.huawei.hisi.runtime.EchoChainExecutor());
    }

    private MockHttpServletRequest request(String username, boolean admin) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext(username, admin ? "ADMIN" : "MEMBER"));
        return req;
    }

    @Test
    @DisplayName("列表：管理员全部、成员只看自己名下的（外加平台内置）；未登录 401")
    void listIsFilteredByIdentity() {
        protocolService.register("alice", "worker-1", "1.0");
        protocolService.register("bob", "worker-2", "1.0", "remote");

        ApiResponse<List<RuntimeRepository.RuntimeRow>> rootList = controller.list(request("root", true));
        ApiResponse<List<RuntimeRepository.RuntimeRow>> aliceList = controller.list(request("alice", false));
        assertEquals(200, rootList.getCode());
        assertEquals(2, rootList.getData().size());
        assertEquals(1, aliceList.getData().size());
        assertEquals("worker-1", aliceList.getData().get(0).name());
        assertEquals(401, controller.list(new MockHttpServletRequest()).getCode());

        protocolService.register("root", com.huawei.hisi.runtime.HiSiPlatformWorker.PLATFORM_RUNTIME_NAME, "7.0.0", "platform");
        List<String> aliceSees = controller.list(request("alice", false)).getData().stream()
                .map(RuntimeRepository.RuntimeRow::name).toList();
        assertTrue(aliceSees.contains(com.huawei.hisi.runtime.HiSiPlatformWorker.PLATFORM_RUNTIME_NAME),
                "平台内置运行时对成员可见：执行位置留空就是它，界面上要能选");
        assertTrue(aliceSees.contains("worker-1") && !aliceSees.contains("worker-2"), "别人的运行时仍然看不到");
    }

    @Test
    @DisplayName("平台能力声明：演示执行器如实标成演示；带工具的执行器标成能交付、需要代码目录")
    void platformCapabilitiesAreDeclared() {
        ApiResponse<Map<String, Object>> demo = controller.platformCapabilities(request("alice", false));
        assertEquals(200, demo.getCode());
        assertEquals(true, demo.getData().get("simulated"));
        assertEquals(true, demo.getData().get("canDeliverCode"));
        assertEquals(false, demo.getData().get("needsProjectCodeDir"));
        assertEquals(401, controller.platformCapabilities(new MockHttpServletRequest()).getCode());

        RuntimeAdminController tooled = new RuntimeAdminController(repository, protocolService,
                new com.huawei.hisi.runtime.TooledPiChainExecutor(null, null, java.nio.file.Path.of("target/xcap"), true, false));
        Map<String, Object> declared = tooled.platformCapabilities(request("alice", false)).getData();
        assertEquals(false, declared.get("simulated"));
        assertEquals(true, declared.get("canDeliverCode"));
        assertEquals(true, declared.get("needsProjectCodeDir"));
    }

    @Test
    @DisplayName("列表返回不带令牌哈希：令牌照常认证，但库里的哈希与明文都不出现在接口里")
    void listResponseCarriesNoTokenHash() throws Exception {
        RuntimeProtocolService.RegisterResult registered = protocolService.register("alice", "worker-1", "1.0");
        // 认证是「令牌 → 哈希 → 查行」，不依赖把哈希从行里读出来
        assertTrue(protocolService.authRuntime(registered.runtimeToken()).isPresent());
        String storedHash = jdbc.queryForObject(
                "SELECT token_hash FROM team_runtime WHERE id = ?", String.class, registered.runtimeId());

        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(controller.list(request("root", true)));
        JsonNode first = mapper.readTree(json).get("data").get(0);
        Set<String> fields = new HashSet<>();
        first.fieldNames().forEachRemaining(fields::add);

        assertEquals(Set.of("id", "owner", "name", "version", "status",
                "lastSeenAt", "createdAt", "tokenExpiresAt", "location"), fields);
        assertFalse(json.contains(storedHash), "令牌哈希不得出现在列表返回里");
        assertFalse(json.contains(registered.runtimeToken()), "明文令牌只在注册/轮换时返回一次");
    }

    @Test
    @DisplayName("轮换/吊销之后列表同样不含哈希，认证随之切换")
    void hashStaysHiddenAfterRotateAndRevoke() throws Exception {
        RuntimeProtocolService.RegisterResult registered = protocolService.register("alice", "worker-1", "1.0");
        String rotated = protocolService.rotateRuntimeToken(registered.runtimeId());
        assertTrue(protocolService.authRuntime(rotated).isPresent());
        assertTrue(protocolService.authRuntime(registered.runtimeToken()).isEmpty());

        String json = new ObjectMapper().writeValueAsString(controller.list(request("root", true)));
        assertFalse(json.contains(rotated) || json.contains(registered.runtimeToken()));

        protocolService.revokeRuntimeToken(registered.runtimeId());
        assertTrue(protocolService.authRuntime(rotated).isEmpty());
        assertEquals(1, controller.list(request("root", true)).getData().size(), "吊销只清令牌，行还在");
    }

    @Test
    @DisplayName("注册指引平台地址：未登录 401；按请求对外地址推断（反代头优先），本机地址标 localhost")
    void registrationInfoDerivesFromRequest() {
        assertEquals(401, controller.registrationInfo(new MockHttpServletRequest()).getCode());

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));
        req.setScheme("http");
        req.setServerName("10.0.0.8");
        req.setServerPort(8080);
        ApiResponse<Map<String, Object>> plain = controller.registrationInfo(req);
        assertEquals(200, plain.getCode());
        assertEquals("http://10.0.0.8:8080", plain.getData().get("serverUrl"));
        assertEquals("request", plain.getData().get("source"));
        assertEquals(false, plain.getData().get("localhost"));

        MockHttpServletRequest forwarded = new MockHttpServletRequest();
        forwarded.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));
        forwarded.setScheme("http");
        forwarded.setServerName("127.0.0.1");
        forwarded.setServerPort(8080);
        forwarded.addHeader("X-Forwarded-Proto", "https");
        forwarded.addHeader("X-Forwarded-Host", "hisi.example.com, 10.0.0.8:8080");
        Map<String, Object> data = controller.registrationInfo(forwarded).getData();
        assertEquals("https://hisi.example.com", data.get("serverUrl"));
        assertEquals(false, data.get("localhost"));

        MockHttpServletRequest local = new MockHttpServletRequest();
        local.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));
        local.setScheme("http");
        local.addHeader("Host", "localhost:8080");
        Map<String, Object> localData = controller.registrationInfo(local).getData();
        assertEquals("http://localhost:8080", localData.get("serverUrl"));
        assertEquals(true, localData.get("localhost"));
    }

    @Test
    @DisplayName("注册指引平台地址：配置了 hisi-runtime.public-url 时优先用它（去掉末尾斜杠），不再用 localhost")
    void registrationInfoPrefersConfiguredPublicUrl() {
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "publicUrl", " https://hisi.example.com/ ");
        MockHttpServletRequest local = new MockHttpServletRequest();
        local.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));
        local.setScheme("http");
        local.addHeader("Host", "localhost:5173");
        Map<String, Object> data = controller.registrationInfo(local).getData();
        assertEquals("https://hisi.example.com", data.get("serverUrl"));
        assertEquals("configured", data.get("source"));
        assertEquals(false, data.get("localhost"));
    }

    @Test
    @DisplayName("注册指引平台地址：回环主机识别（localhost / 127.x / ::1 / 0.0.0.0）")
    void loopbackHostDetection() {
        assertTrue(RuntimeAdminController.isLoopbackHost(RuntimeAdminController.hostOf("http://localhost:8080")));
        assertTrue(RuntimeAdminController.isLoopbackHost(RuntimeAdminController.hostOf("http://127.0.0.1:8080")));
        assertTrue(RuntimeAdminController.isLoopbackHost(RuntimeAdminController.hostOf("http://[::1]:8080")));
        assertTrue(RuntimeAdminController.isLoopbackHost(RuntimeAdminController.hostOf("http://0.0.0.0")));
        assertFalse(RuntimeAdminController.isLoopbackHost(RuntimeAdminController.hostOf("https://hisi.example.com")));
        assertFalse(RuntimeAdminController.isLoopbackHost(RuntimeAdminController.hostOf("http://10.0.0.8:8080")));
    }
}
