package com.huawei.hisi.knowledgegraph.link;

import com.huawei.hisi.neo4j.repository.Neo4jRemoteCallRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 落库对账：匹配结果 ≠ 写进去的结果。真机上踩到过两条边落在同一对节点上被 MERGE 盖掉一条，
 * 以及 MATCH 滤掉了节点不在的行却没有报数。这里的仓储是 mock，只验证「交给仓储的行」与「返回的结果」是否一致。
 */
@DisplayName("跨服务重连：写边对账")
class CrossServiceLinkerTest {

    static final String ORDER = "C:/p/order-service", USER = "C:/p/user-service";
    static final String CALLER = ORDER + ":com.demo.OrderService.place.abc";
    static final String CALLEE = USER + ":com.demo.UserController.getUser.def";

    CrossServiceFactReader reader;
    Neo4jRemoteCallRepository repo;
    CrossServiceLinker linker;
    final List<Map<String, Object>> resolvedRows = new ArrayList<>();
    final List<Map<String, Object>> unresolvedRows = new ArrayList<>();
    /** 让 createRemoteCalls 少写几条，模拟节点在事务期间消失 */
    int shortfall = 0;

    @BeforeEach
    void setUp() {
        reader = mock(CrossServiceFactReader.class);
        repo = mock(Neo4jRemoteCallRepository.class);
        linker = new CrossServiceLinker(reader, repo);
        when(reader.serviceNames(anyList())).thenReturn(List.of(
                row("projectPath", USER, "serviceName", "user-service"),
                row("projectPath", ORDER, "serviceName", "order-service")));
        when(reader.remoteCallStats()).thenReturn(List.of(row("count", 3L)));
        when(repo.deleteOrphanPlaceholders()).thenReturn(0L);
        when(repo.deleteByCallerProjects(anyList())).thenReturn(3L);
        when(repo.createRemoteCalls(anyList())).thenAnswer(inv -> {
            List<Map<String, Object>> rows = inv.getArgument(0);
            resolvedRows.addAll(rows);
            return (long) rows.size() - Math.min(shortfall, rows.size());
        });
        when(repo.createUnresolvedRemoteCalls(anyList())).thenAnswer(inv -> {
            List<Map<String, Object>> rows = inv.getArgument(0);
            unresolvedRows.addAll(rows);
            return (long) rows.size();
        });
    }

    @Test
    @DisplayName("同一个方法既走 Feign 契约又走 RestTemplate 调到同一个远端方法：两条边都要交给仓储，不能被盖成一条")
    void parallelEdgesToSameCalleeAreBothWritten() {
        endpoints(List.of(
                // 提供方 Controller 实现 com.demo.api.UserApi：同一个方法既有 HTTP 入口又有契约签名
                endpoint(USER, "user-service", CALLEE, "HTTP", "GET", "/uc/users/{}",
                        "com.demo.api.UserApi.getUser(java.lang.Long)")));
        outbounds(List.of(
                outbound(CALLER, "FEIGN", "com.demo.api.UserApi", "getUser", "java.lang.Long", "user-service", "GET", "/users/{}", "30"),
                outbound(CALLER, "HTTP", null, "getForObject", null, "user-service", "GET", "/uc/users/{}", "39")));
        existing(List.of(CALLER, CALLEE));

        CrossServiceLinker.Result r = linker.relink(null, null);

        assertEquals(2, r.matched());
        assertEquals(2, resolvedRows.size(), "Feign EXACT 与 HTTP INFERRED 是两条边");
        assertEquals(List.of("FEIGN", "HTTP"), resolvedRows.stream().map(x -> x.get("protocol")).toList());
        assertEquals(List.of("EXACT", "INFERRED"), resolvedRows.stream().map(x -> x.get("confidence")).toList());
        assertEquals(List.of(30L, 39L), resolvedRows.stream().map(x -> x.get("callLine")).toList(), "callLine 是数值型身份键");
        assertTrue(unresolvedRows.isEmpty());
        assertEquals(2, r.byConfidence().get("EXACT") + r.byConfidence().get("INFERRED"));
        verify(repo).deleteAll();
    }

    @Test
    @DisplayName("匹配上了但提供方方法节点不在图里：降级成占位边并计入 degraded，不能静默丢失")
    void missingCalleeNodeDegradesToPlaceholder() {
        endpoints(List.of(endpoint(USER, null, "user.getUser", "FEIGN_CLIENT", null, null,
                "com.demo.api.UserApi.getUser(java.lang.Long)")));
        outbounds(List.of(outbound(CALLER, "FEIGN", "com.demo.api.UserApi", "getUser", "java.lang.Long", "user-service", null, null, "30")));
        existing(List.of(CALLER)); // 目标方法节点不存在

        CrossServiceLinker.Result r = linker.relink(List.of(ORDER), null);

        assertEquals(0, r.matched());
        assertEquals(1, r.unresolved());
        assertEquals(1, r.degraded());
        assertTrue(resolvedRows.isEmpty(), "节点不在就不能当成写成功");
        assertEquals(1, unresolvedRows.size());
        assertEquals(CALLER, unresolvedRows.get(0).get("callerId"));
        assertEquals(String.valueOf(unresolvedRows.get(0).get("calleeId")).startsWith("external:FEIGN:"), true);
        verify(repo).deleteByCallerProjects(List.of(ORDER));
        verify(repo, never()).deleteAll();
    }

    @Test
    @DisplayName("调用方方法节点已不在图里的陈旧出站调用：跳过不写，计入 stale")
    void staleOutboundIsSkipped() {
        endpoints(List.of());
        outbounds(List.of(outbound(CALLER, "HTTP", null, "getForObject", null, "user-service", "GET", "/x/{}", "39")));
        existing(List.of()); // 调用方不存在

        CrossServiceLinker.Result r = linker.relink(null, null);

        assertEquals(0, r.matched());
        assertEquals(0, r.unresolved());
        assertEquals(1, r.stale());
        verify(repo, never()).createRemoteCalls(anyList());
        verify(repo, never()).createUnresolvedRemoteCalls(anyList());
    }

    @Test
    @DisplayName("同一行上两次调用落到同一个目标：按身份键去重，保留 EXACT 那条")
    void sameLineDuplicatesAreDedupedKeepingBestConfidence() {
        endpoints(List.of(
                endpoint(USER, "user-service", CALLEE, "HTTP", "GET", "/uc/users/{}", null),
                endpoint(USER, "user-service", CALLEE, "FEIGN_CLIENT", null, null,
                        "com.demo.api.UserApi.getUser(java.lang.Long)")));
        // 同一行：一条按契约 EXACT，一条按路径 INFERRED，落到同一个目标方法
        outbounds(List.of(
                outbound(CALLER, "FEIGN", "com.demo.api.UserApi", "getUser", "java.lang.Long", "user-service", null, null, "30"),
                outbound(CALLER, "FEIGN", "com.demo.order.feign.StockClient", "getUser", "java.lang.Long", "user-service", "GET", "/uc/users/{}", "30")));
        existing(List.of(CALLER, CALLEE));

        linker.relink(null, null);

        assertEquals(1, resolvedRows.size());
        assertEquals("EXACT", resolvedRows.get(0).get("confidence"));
    }

    @Test
    @DisplayName("仓储实际写入数与行数对不上：整轮失败（事务回滚），不做半截结果")
    void writtenCountMismatchFailsTheRound() {
        endpoints(List.of(endpoint(USER, "user-service", CALLEE, "HTTP", "GET", "/uc/users/{}", null)));
        outbounds(List.of(outbound(CALLER, "HTTP", null, "getForObject", null, "user-service", "GET", "/uc/users/{}", "39")));
        existing(List.of(CALLER, CALLEE));
        shortfall = 1;

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> linker.relink(null, null));
        assertTrue(e.getMessage().contains("resolved 0/1"), e.getMessage());
    }

    @Test
    @DisplayName("本仓内自调用（契约对得上但提供方是自己）不落占位边，计入 self，不污染 UNRESOLVED 统计")
    void selfProvidedCallWritesNoPlaceholder() {
        endpoints(List.of(endpoint(ORDER, "order-service", "order.self", "FEIGN_CLIENT", null, null,
                "com.demo.order.feign.StockClient.deduct(java.lang.String)")));
        outbounds(List.of(outbound(CALLER, "FEIGN", "com.demo.order.feign.StockClient", "deduct", "java.lang.String",
                "order-service", null, null, "30")));
        existing(List.of(CALLER));

        CrossServiceLinker.Result r = linker.relink(null, null);

        assertEquals(0, r.matched());
        assertEquals(0, r.unresolved(), "自调用不是未解析的跨服务依赖，不该落 UNRESOLVED 占位边");
        assertEquals(1, r.selfCalls());
        assertTrue(unresolvedRows.isEmpty());
        verify(repo, never()).createUnresolvedRemoteCalls(anyList());
    }

    @Test
    @DisplayName("映射声明在接口上的 HTTP 入口（共享 API 模块）不当成提供方：同路径形状不会把它推定成目标")
    void interfaceDeclaredEntriesAreNotProviders() {
        // shared-api 模块里的 UserApi 接口：GET /users/{}（无服务身份），与调用方的路径形状相同
        Map<String, Object> apiOnly = endpoint("C:/p/shared-api", "shared-api", "api.getUser", "HTTP", "GET", "/users/{}", null);
        apiOnly.put("interfaceDeclared", Boolean.TRUE);
        endpoints(List.of(apiOnly));
        outbounds(List.of(outbound(CALLER, "HTTP", null, "getForObject", null, "user-svc", "GET", "/users/{}", "39")));
        existing(List.of(CALLER));

        CrossServiceLinker.Result r = linker.relink(null, null);

        assertEquals(0, r.matched(), "接口上的映射不是端点，不得被按路径推定成目标");
        assertEquals(1, r.unresolved());
        assertTrue(resolvedRows.isEmpty());
    }

    @Test
    @DisplayName("聚合项目范围：提供方入口只读范围内项目；范围外目标落 UNRESOLVED 占位边")
    void scopedRelink_restrictsProvidersAndFallsBackToUnresolved() {
        // 范围 = [ORDER]（调用方自身），提供方 USER 在范围外
        endpoints(List.of(endpoint(USER, "user-service", CALLEE, "HTTP", "GET", "/uc/users/{}", null)));
        outbounds(List.of(outbound(CALLER, "HTTP", null, "getForObject", null, "user-service", "GET", "/uc/users/{}", "39")));
        existing(List.of(CALLER));

        // providerScope=[ORDER] 时,USER 的入口不在范围内 → 匹配 0,落占位边
        when(reader.matchableEndpoints(List.of(ORDER))).thenReturn(List.of());
        when(reader.serviceNames(List.of(ORDER))).thenReturn(
                List.of(row("projectPath", ORDER, "serviceName", "order-service")));

        CrossServiceLinker.Result r = linker.relink(List.of(ORDER), List.of(ORDER));

        assertEquals(0, r.matched());
        assertEquals(1, r.unresolved(), "范围外目标不匹配,落 UNRESOLVED 占位边");
        verify(reader).matchableEndpoints(List.of(ORDER));
        verify(reader).serviceNames(List.of(ORDER));
        verify(repo).deleteByCallerProjects(List.of(ORDER));
    }

    // ── 夹具 ──

    void endpoints(List<Map<String, Object>> rows) {
        when(reader.matchableEndpoints(anyList())).thenReturn(rows);
    }

    void outbounds(List<Map<String, Object>> rows) {
        when(reader.outboundCalls(anyList())).thenReturn(rows);
    }

    void existing(List<String> ids) {
        when(repo.existingMethodNodeIds(anyList())).thenReturn(ids);
    }

    static Map<String, Object> endpoint(String project, String service, String methodNode, String type, String verb, String path,
                                        String signature) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("projectPath", project);
        m.put("serviceName", service);
        m.put("entryType", type);
        m.put("entryId", project + ":" + type + ":" + methodNode);
        m.put("entryKey", type + ":" + signature);
        m.put("methodNodeId", methodNode);
        m.put("httpMethod", verb);
        m.put("path", path);
        m.put("rpcSignature", signature);
        m.put("rpcVersion", "");
        m.put("rpcGroup", "");
        m.put("topic", null);
        return m;
    }

    static Map<String, Object> outbound(String caller, String protocol, String iface, String method, String params,
                                        String service, String verb, String path, String line) {
        Map<String, Object> m = new HashMap<>();
        m.put("projectPath", ORDER);
        m.put("callerMethodNodeId", caller);
        m.put("protocol", protocol);
        m.put("targetInterface", iface);
        m.put("targetMethod", method);
        m.put("paramTypes", params);
        m.put("version", "");
        m.put("group", "");
        m.put("targetServiceName", service);
        m.put("httpMethod", verb);
        m.put("path", path);
        m.put("topic", null);
        m.put("callLine", line);
        return m;
    }

    static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
