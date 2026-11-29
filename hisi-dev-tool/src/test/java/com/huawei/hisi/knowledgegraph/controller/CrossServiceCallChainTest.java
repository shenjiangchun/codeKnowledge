package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.link.CrossServiceFactReader;
import com.huawei.hisi.knowledgegraph.model.CallChainGraphResponse;
import com.huawei.hisi.knowledgegraph.model.GraphEdge;
import com.huawei.hisi.knowledgegraph.model.GraphNode;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.neo4j.model.EntryPointNode;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jComponentNodeRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 调用链带出跨服务关系：遍历同时跟 CALLS 与 CALLS_REMOTE。
 *
 * <pre>
 * order-service                                   user-service
 *   OrderService.placeOrder ──CALLS──▶ UserClient.getUser      （项目内的 Feign 代理方法）
 *   OrderService.placeOrder ──CALLS_REMOTE(FEIGN, EXACT)──▶ UserController.getUser ──CALLS──▶ UserService.get
 *   OrderService.placeOrder ──CALLS_REMOTE(FEIGN, UNRESOLVED)──▶ [external 占位] StockClient.deduct
 * </pre>
 */
@DisplayName("调用链：带出跨服务弱依赖关系")
@ExtendWith(MockitoExtension.class)
class CrossServiceCallChainTest {

    static final String ORDER = "C:/p/order-service", USER = "C:/p/user-service";
    static final String PLACE_ORDER = ORDER + ":com.demo.OrderService.placeOrder.abc";
    static final String PROXY_GET_USER = ORDER + ":com.demo.UserClient.getUser.d1";
    static final String CONTROLLER_GET_USER = USER + ":com.demo.UserController.getUser.def";
    static final String USER_SERVICE_GET = USER + ":com.demo.UserService.get.ghi";
    static final String ORDER_ENTRY = ORDER + ":com.demo.OrderController.create.911";
    static final String PLACEHOLDER = "external:FEIGN:user-service:com.demo.StockClient.deduct(java.lang.String)";

    @Mock
    private Neo4jMethodNodeRepository methodRepo;
    @Mock
    private Neo4jEntryPointNodeRepository entryRepo;
    @Mock
    private Neo4jApiClientNodeRepository apiClientRepo;
    @Mock
    private Neo4jComponentNodeRepository componentRepo;
    @Mock
    private CrossServiceFactReader xsReader;
    @InjectMocks
    private KnowledgeGraphController controller;

    @Test
    @DisplayName("下游：Feign 调用经 CALLS_REMOTE 进入被调服务并继续往下；两条到同一方法的边（CALLS / CALLS_REMOTE）都在；未解析目标是占位节点")
    void downstreamCrossesIntoCalleeService() {
        stubWorld();

        CallChainGraphResponse g = controller.getDownstreamCallChain(PLACE_ORDER, null, List.of(ORDER), 10, true).getData();

        Map<String, GraphNode> byId = new HashMap<>();
        g.getNodes().forEach(n -> byId.put(n.getId(), n));
        assertEquals(5, g.getNodes().size(), "placeOrder、Feign 代理方法、UserController.getUser、UserService.get、占位节点: " + byId.keySet());

        GraphNode remoteTarget = byId.get(CONTROLLER_GET_USER);
        assertEquals(USER, remoteTarget.getProjectPath());
        assertEquals("user-service", remoteTarget.getServiceName(), "被调服务的节点要标出所属微服务");
        assertEquals(1, remoteTarget.getDepth());
        assertEquals(2, byId.get(USER_SERVICE_GET).getDepth(), "进到被调服务后沿它的 CALLS 继续往下");

        GraphNode placeholder = byId.get(PLACEHOLDER);
        assertEquals("ExternalService", placeholder.getNodeType());
        assertEquals("external", placeholder.getLanguage());
        assertEquals("user-service", placeholder.getServiceName(), "占位节点用调用方写的目标服务名");
        assertNull(placeholder.getProjectPath(), "占位节点不属于任何项目");

        assertEquals(2, g.getRemoteEdgeCount(), "一条 EXACT + 一条 UNRESOLVED");
        GraphEdge exact = edge(g, PLACE_ORDER, CONTROLLER_GET_USER, true);
        assertTrue(exact.getRemote());
        assertEquals("REMOTE", exact.getBridgeType());
        assertEquals("FEIGN", exact.getCallType());
        assertEquals("EXACT", exact.getConfidence());
        assertEquals("user-service", exact.getTargetService());
        assertEquals("contract:com.demo.api.UserApi#getUser", exact.getEvidence());
        GraphEdge unresolved = edge(g, PLACE_ORDER, PLACEHOLDER, true);
        assertEquals("UNRESOLVED", unresolved.getConfidence());

        // 同一对节点上的项目内边不受影响（Feign 代理方法那条）
        GraphEdge proxyEdge = edge(g, PLACE_ORDER, PROXY_GET_USER, false);
        assertFalse(proxyEdge.getRemote());
        assertEquals("INTERFACE", proxyEdge.getCallType());

        assertTrue(g.getCrossService());
        assertEquals("DOWNSTREAM", g.getDirection());
        assertEquals(List.of("order-service", "user-service"), g.getServices());
    }

    @Test
    @DisplayName("内部调用方用的旧签名：只看项目内 CALLS，不读跨服务事实")
    void legacySignatureStaysInProject() {
        stubWorld();

        CallChainGraphResponse g = controller.getDownstreamCallChain(PLACE_ORDER, null, List.of(ORDER), 10).getData();

        assertEquals(2, g.getNodes().size());
        assertEquals(0, g.getRemoteEdgeCount());
        assertFalse(g.getCrossService());
        verify(xsReader, never()).remoteCallees(anyString());
        verify(xsReader, never()).serviceNames();
    }

    @Test
    @DisplayName("上游：从提供方方法往上，经 CALLS_REMOTE 追到调用方服务的方法，再沿调用方的 CALLS 到它的上层；深度为负、边方向仍是调用方→被调方")
    void upstreamCrossesIntoCallerService() {
        stubWorld();

        CallChainGraphResponse g = controller.getUpstreamCallChain(CONTROLLER_GET_USER, null, List.of(USER), 10, true).getData();

        Map<String, GraphNode> byId = new HashMap<>();
        g.getNodes().forEach(n -> byId.put(n.getId(), n));
        assertEquals(3, g.getNodes().size(), "UserController.getUser、OrderService.placeOrder、OrderController.create: " + byId.keySet());
        assertEquals(0, byId.get(CONTROLLER_GET_USER).getDepth());
        assertEquals(-1, byId.get(PLACE_ORDER).getDepth());
        assertEquals("order-service", byId.get(PLACE_ORDER).getServiceName());
        assertEquals(-2, byId.get(ORDER_ENTRY).getDepth(), "进到调用方服务后沿它的 CALLS 继续往上到它的入口");
        assertFalse(edge(g, ORDER_ENTRY, PLACE_ORDER, false).getRemote());

        GraphEdge remote = edge(g, PLACE_ORDER, CONTROLLER_GET_USER, true);
        assertEquals("HTTP", remote.getCallType());
        assertEquals("INFERRED", remote.getConfidence());
        assertEquals("UPSTREAM", g.getDirection());
        assertEquals(List.of("user-service", "order-service"), g.getServices());
    }

    @Test
    @DisplayName("上游的真环（x 远调 y、y 又在项目内调回 x）要把环节点和回边标出来")
    void upstreamMarksRealCycle() {
        stubWorld();
        String x = ORDER + ":a.x.1", y = USER + ":b.y.2";
        when(methodRepo.findByNodeId(x)).thenReturn(Optional.of(methodOf(x, "a", "x", ORDER, "java")));
        when(methodRepo.findByNodeId(y)).thenReturn(Optional.of(methodOf(y, "b", "y", USER, "java")));
        when(methodRepo.findCallersWithRelation(x)).thenReturn(List.of(new Neo4jMethodNodeRepository.CallerWithRelation(
                y, "b", "y", "sig", "DIRECT", 3, null, null, null, null)));
        when(xsReader.remoteCallers(x)).thenReturn(List.of());
        when(xsReader.remoteCallers(y)).thenReturn(List.of(remoteRow(x, "FEIGN", "EXACT")));

        CallChainGraphResponse g = controller.getUpstreamCallChain(x, null, List.of(ORDER), 10, true).getData();

        assertEquals(2, g.getNodes().size());
        assertTrue(g.getNodesInCycle().contains(x), "x 在环上");
        assertTrue(edge(g, x, y, true).getIsCycleEdge(), "y 往上追到 x 时 x 在当前路径上：这条远调边是闭合环的回边");
        // 与下游遍历的约定一致：只有闭合环的那条边标回边，从起点出发的第一条边不标
        assertFalse(edge(g, y, x, false).getIsCycleEdge());
        assertEquals(1, g.getRemoteEdgeCount());
    }

    @Test
    @DisplayName("爆炸半径：跨服务时弱依赖边对面方法的项目内上游也算进来；受影响入口按各自项目统计、同一方法的多个入口去重")
    void blastRadiusCountsAcrossServices() {
        stubWorld();
        when(methodRepo.findCallersUpToDepth(CONTROLLER_GET_USER, 5)).thenReturn(List.of());
        when(methodRepo.findCalleesUpToDepth(CONTROLLER_GET_USER, 5)).thenReturn(List.of());
        when(xsReader.remoteAncestors(CONTROLLER_GET_USER, 5)).thenReturn(List.of(
                row("nodeId", PLACE_ORDER, "className", "com.demo.OrderService", "methodName", "placeOrder",
                        "signature", "placeOrder(Long)", "projectPath", ORDER)));
        when(xsReader.remoteDescendants(CONTROLLER_GET_USER, 5)).thenReturn(List.of());
        // placeOrder 在 order-service 里的上游是它的入口方法 OrderController.create
        when(methodRepo.findCallersUpToDepth(PLACE_ORDER, 5))
                .thenReturn(List.of(methodOf(ORDER_ENTRY, "com.demo.OrderController", "create", ORDER, "java")));
        // order-service：create 的入口 + placeOrder 自己的契约入口（没有 HTTP 入口）
        when(entryRepo.findByMethodNodeIds(eq(ORDER), anyList())).thenReturn(List.of(
                entry("o-http", "HTTP", "POST /orders", ORDER_ENTRY),
                entry("o-contract", "FEIGN_CLIENT", "FEIGN:x", PLACE_ORDER)));
        // user-service：中心方法同时有 HTTP 入口和契约入口，是同一个端点，只能算 1 个
        when(entryRepo.findByMethodNodeIds(eq(USER), anyList())).thenReturn(List.of(
                entry("u-http", "HTTP", "GET /users/{id}", CONTROLLER_GET_USER),
                entry("u-contract", "FEIGN_CLIENT", "FEIGN:com.demo.api.UserApi.getUser", CONTROLLER_GET_USER)));

        Map<String, Object> r = controller.getBlastRadius(CONTROLLER_GET_USER, 5, null, List.of(USER), true).getData();

        @SuppressWarnings("unchecked")
        Map<String, Object> upstream = (Map<String, Object>) r.get("upstream");
        assertEquals(2, upstream.get("totalCallers"), "placeOrder + 它在调用方服务里的上游 create");
        assertEquals(1, upstream.get("crossServiceCallers"));
        assertEquals(3, r.get("affectedEntryPoints"), "user-service 1 个端点 + order-service 2 个端点");
        assertEquals(List.of("user-service", "order-service"), r.get("affectedServices"));
        assertEquals(true, r.get("crossService"));
        @SuppressWarnings("unchecked")
        Map<String, Integer> byService = (Map<String, Integer>) r.get("affectedEntryPointsByService");
        assertEquals(1, byService.get("user-service"), "HTTP 入口与契约入口指向同一个方法，按方法去重");
        assertEquals(2, byService.get("order-service"));
        @SuppressWarnings("unchecked")
        Map<String, Object> risk = (Map<String, Object>) r.get("riskSummary");
        @SuppressWarnings("unchecked")
        List<String> reasons = (List<String>) risk.get("reasons");
        assertTrue(reasons.stream().anyMatch(s -> s.contains("跨服务波及")), String.valueOf(reasons));
    }

    private static EntryPointNode entry(String id, String type, String key, String methodNodeId) {
        return EntryPointNode.builder().entryId(id).entryType(type).entryKey(key).methodNodeId(methodNodeId).build();
    }

    @Test
    @DisplayName("爆炸半径：旧签名不读跨服务事实")
    void blastRadiusLegacySignature() {
        stubWorld();
        when(methodRepo.findCallersUpToDepth(CONTROLLER_GET_USER, 5)).thenReturn(List.of());
        when(methodRepo.findCalleesUpToDepth(CONTROLLER_GET_USER, 5)).thenReturn(List.of());

        Map<String, Object> r = controller.getBlastRadius(CONTROLLER_GET_USER, 5, null, List.of(USER)).getData();

        assertEquals(0, ((Map<?, ?>) r.get("upstream")).get("crossServiceCallers"));
        assertEquals(false, r.get("crossService"));
        verify(xsReader, never()).remoteAncestors(anyString(), anyInt());
    }

    // ── 世界状态 ──

    private void stubWorld() {
        Map<String, MethodNode> methods = new LinkedHashMap<>();
        methods.put(PLACE_ORDER, methodOf(PLACE_ORDER, "com.demo.OrderService", "placeOrder", ORDER, "java"));
        methods.put(PROXY_GET_USER, methodOf(PROXY_GET_USER, "com.demo.UserClient", "getUser", ORDER, "java"));
        methods.put(CONTROLLER_GET_USER, methodOf(CONTROLLER_GET_USER, "com.demo.UserController", "getUser", USER, "java"));
        methods.put(USER_SERVICE_GET, methodOf(USER_SERVICE_GET, "com.demo.UserService", "get", USER, "java"));
        methods.put(ORDER_ENTRY, methodOf(ORDER_ENTRY, "com.demo.OrderController", "create", ORDER, "java"));
        methods.put(PLACEHOLDER, methodOf(PLACEHOLDER, "external.feign",
                "com.demo.StockClient.deduct(java.lang.String)", "user-service", "external"));
        lenient().when(methodRepo.findByNodeId(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(methods.get((String) inv.getArgument(0))));

        // 通用桩在前、具体桩在后（Mockito 以后匹配到的桩为准）
        lenient().when(methodRepo.findCalleesWithRelation(anyString())).thenReturn(List.of());
        lenient().when(methodRepo.findCallersWithRelation(anyString())).thenReturn(List.of());
        lenient().when(methodRepo.findCalleesWithRelation(PLACE_ORDER)).thenReturn(List.of(
                new Neo4jMethodNodeRepository.CalleeWithRelation(PROXY_GET_USER, "com.demo.UserClient", "getUser",
                        "getUser(Long)", "INTERFACE", 33, "FEIGN_PROXY", null, null, null)));
        lenient().when(methodRepo.findCalleesWithRelation(CONTROLLER_GET_USER)).thenReturn(List.of(
                new Neo4jMethodNodeRepository.CalleeWithRelation(USER_SERVICE_GET, "com.demo.UserService", "get",
                        "get(Long)", "VIRTUAL", 20, null, null, null, null)));
        lenient().when(methodRepo.findCallersWithRelation(PLACE_ORDER)).thenReturn(List.of(
                new Neo4jMethodNodeRepository.CallerWithRelation(ORDER_ENTRY, "com.demo.OrderController", "create",
                        "create(Order)", "VIRTUAL", 40, null, null, null, null)));

        lenient().when(xsReader.serviceNames()).thenReturn(List.of(
                row("projectPath", ORDER, "serviceName", "order-service"),
                row("projectPath", USER, "serviceName", "user-service")));
        lenient().when(xsReader.remoteCallees(anyString())).thenReturn(List.of());
        lenient().when(xsReader.remoteCallers(anyString())).thenReturn(List.of());
        lenient().when(xsReader.remoteCallees(PLACE_ORDER)).thenReturn(List.of(
                remoteRow(CONTROLLER_GET_USER, "FEIGN", "EXACT"),
                remoteRow(PLACEHOLDER, "FEIGN", "UNRESOLVED")));
        lenient().when(xsReader.remoteCallers(CONTROLLER_GET_USER)).thenReturn(List.of(
                remoteRow(PLACE_ORDER, "HTTP", "INFERRED")));

        lenient().when(entryRepo.findByMethodNodeIds(anyString(), anyList())).thenReturn(List.of());
    }

    private static GraphEdge edge(CallChainGraphResponse g, String source, String target, boolean remote) {
        return g.getEdges().stream()
                .filter(e -> source.equals(e.getSource()) && target.equals(e.getTarget()) && remote == Boolean.TRUE.equals(e.getRemote()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少边 " + source + " -> " + target + " remote=" + remote + "，实际: "
                        + g.getEdges().stream().map(e -> e.getSource() + "->" + e.getTarget() + "/" + e.getRemote()).toList()));
    }

    private static MethodNode methodOf(String nodeId, String className, String methodName, String project, String language) {
        return MethodNode.builder()
                .nodeId(nodeId).className(className).methodName(methodName)
                .projectPath(project).language(language)
                .signature(methodName + "(Long)")
                .build();
    }

    /** remoteCallees / remoteCallers 的一行：另一端节点 + 边属性。 */
    private static Map<String, Object> remoteRow(String otherId, String protocol, String confidence) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("otherId", otherId);
        m.put("protocol", protocol);
        m.put("callLine", 33);
        m.put("confidence", confidence);
        m.put("targetService", "user-service");
        m.put("evidence", "contract:com.demo.api.UserApi#getUser");
        return m;
    }

    static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
