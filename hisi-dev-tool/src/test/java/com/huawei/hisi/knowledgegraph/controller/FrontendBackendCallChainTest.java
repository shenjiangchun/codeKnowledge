package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.model.CallChainGraphResponse;
import com.huawei.hisi.knowledgegraph.model.GraphEdge;
import com.huawei.hisi.knowledgegraph.model.GraphNode;
import com.huawei.hisi.neo4j.model.ApiClientNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.EntryPointNode;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jComponentNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 调用链查询带出前后端跨层关系：遍历沿 CALLS_BACKEND / ENTRY_TO_METHOD / INVOKES 跨进前端图。
 *
 * <pre>
 * UserList(Component) ─INVOKES→ ApiClient(/v2/users) ─CALLS_BACKEND(EXACT)→ EntryPoint ─ENTRY_TO_METHOD→ UserController.get ─CALLS→ UserService.get
 * </pre>
 */
@DisplayName("调用链：前后端跨层边 CALLS_BACKEND 自然带出")
@ExtendWith(MockitoExtension.class)
class FrontendBackendCallChainTest {

    static final String BACKEND = "D:/backend", WEB = "D:/web";
    static final String METHOD_ID = BACKEND + ":com.demo.UserController.get.1";
    static final String CALLEE_ID = BACKEND + ":com.demo.UserService.get.2";
    // 多路径 HTTP 入口的 entryId 带 #路径 后缀（与方法 nodeId 不同，能独立成节点）
    static final String ENTRY_ID = METHOD_ID + "#GET /v2/users";
    static final String CLIENT_ID = WEB + ":src/api/user.ts:GET /v2/users";
    static final String COMPONENT_ID = WEB + ":UserList";

    @Mock
    private Neo4jMethodNodeRepository methodRepo;
    @Mock
    private Neo4jEntryPointNodeRepository entryPointRepo;
    @Mock
    private Neo4jApiClientNodeRepository apiClientRepo;
    @Mock
    private Neo4jComponentNodeRepository componentRepo;

    @InjectMocks
    private KnowledgeGraphController controller;

    @Test
    @DisplayName("上游：后端方法经 CALLS_BACKEND 带出前端调用点，再经 INVOKES 带出页面组件")
    void upstreamBringsFrontendCallers() {
        lenient().when(methodRepo.findCallersWithRelation(anyString())).thenReturn(List.of());
        lenient().when(apiClientRepo.findApiClientsCallingEntryMethod(anyString())).thenReturn(List.of());
        lenient().when(componentRepo.findComponentsInvokingClient(anyString())).thenReturn(List.of());
        lenient().when(apiClientRepo.findById(anyString())).thenReturn(Optional.empty());
        when(methodRepo.findByNodeId(METHOD_ID)).thenReturn(Optional.of(method(METHOD_ID, "com.demo.UserController", "get")));
        when(apiClientRepo.findApiClientsCallingEntryMethod(METHOD_ID)).thenReturn(List.of(clientRow()));
        when(apiClientRepo.findFrontendCallersByEntryIds(anyList())).thenReturn(List.of());
        when(apiClientRepo.findById(CLIENT_ID)).thenReturn(Optional.of(client()));
        when(componentRepo.findComponentsInvokingClient(CLIENT_ID)).thenReturn(List.of(component()));
        when(componentRepo.findById(COMPONENT_ID)).thenReturn(Optional.of(component()));

        CallChainGraphResponse g = controller.getUpstreamCallChain(METHOD_ID, null, List.of(BACKEND), 5, false).getData();

        assertEquals("METHOD", g.getEntryType());
        assertEquals("UPSTREAM", g.getDirection());
        assertEquals(3, g.getNodes().size(), "方法 + ApiClient + Component: " + g.getNodes());
        Map<String, GraphNode> byId = new java.util.HashMap<>();
        g.getNodes().forEach(n -> byId.put(n.getId(), n));

        GraphNode client = byId.get(CLIENT_ID);
        assertEquals("ApiClient", client.getNodeType());
        assertEquals("/v2/users", client.getName());
        assertEquals(WEB, client.getProjectPath());
        assertEquals(-1, client.getDepth());

        GraphNode component = byId.get(COMPONENT_ID);
        assertEquals("Component", component.getNodeType());
        assertEquals("UserList", component.getName());
        assertEquals(-2, component.getDepth());

        assertEquals(2, g.getEdges().size());
        GraphEdge fb = edge(g, CLIENT_ID, METHOD_ID);
        assertEquals("CALLS_BACKEND", fb.getCallType());
        assertEquals("EXACT", fb.getConfidence());
        GraphEdge invokes = edge(g, COMPONENT_ID, CLIENT_ID);
        assertEquals("INVOKES", invokes.getCallType());
    }

    @Test
    @DisplayName("下游：前端调用点出发经 CALLS_BACKEND → 入口 → 入口方法 → 继续沿 CALLS 往下")
    void downstreamFromApiClientReachesBackendMethods() {
        lenient().when(methodRepo.findByNodeId(anyString())).thenReturn(Optional.empty());
        lenient().when(methodRepo.findCalleesWithRelation(anyString())).thenReturn(List.of());
        lenient().when(apiClientRepo.findById(anyString())).thenReturn(Optional.empty());
        lenient().when(entryPointRepo.findByEntryId(anyString())).thenReturn(Optional.empty());
        lenient().when(apiClientRepo.findBackendEntriesCalledByClient(anyString())).thenReturn(List.of());
        when(apiClientRepo.findById(CLIENT_ID)).thenReturn(Optional.of(client()));
        when(apiClientRepo.findBackendEntriesCalledByClient(CLIENT_ID)).thenReturn(List.of(entryRow()));
        when(entryPointRepo.findByEntryId(ENTRY_ID)).thenReturn(Optional.of(entry()));
        when(methodRepo.findByNodeId(METHOD_ID)).thenReturn(Optional.of(method(METHOD_ID, "com.demo.UserController", "get")));
        when(methodRepo.findCalleesWithRelation(METHOD_ID)).thenReturn(List.of(new Neo4jMethodNodeRepository.CalleeWithRelation(
                CALLEE_ID, "com.demo.UserService", "get", "get(Long)", "DIRECT", 42, null, null, null, null)));
        when(methodRepo.findByNodeId(CALLEE_ID)).thenReturn(Optional.of(method(CALLEE_ID, "com.demo.UserService", "get")));
        when(methodRepo.findCalleesWithRelation(CALLEE_ID)).thenReturn(List.of());

        CallChainGraphResponse g = controller.getDownstreamCallChain(CLIENT_ID, null, List.of(WEB), 5, false).getData();

        assertEquals("ApiClient", g.getEntryType());
        assertEquals("DOWNSTREAM", g.getDirection());
        assertEquals(4, g.getNodes().size(), "ApiClient + EntryPoint + 方法 + 下游方法: " + g.getNodes());
        Map<String, GraphNode> byId = new java.util.HashMap<>();
        g.getNodes().forEach(n -> byId.put(n.getId(), n));

        assertEquals("EntryPoint", byId.get(ENTRY_ID).getNodeType());
        assertEquals(1, byId.get(ENTRY_ID).getDepth());
        assertEquals(2, byId.get(METHOD_ID).getDepth());
        assertEquals(3, byId.get(CALLEE_ID).getDepth());

        GraphEdge fb = edge(g, CLIENT_ID, ENTRY_ID);
        assertEquals("CALLS_BACKEND", fb.getCallType());
        assertEquals("EXACT", fb.getConfidence());
        assertEquals("ENTRY_TO_METHOD", edge(g, ENTRY_ID, METHOD_ID).getCallType());
        assertEquals("DIRECT", edge(g, METHOD_ID, CALLEE_ID).getCallType());
    }

    private static GraphEdge edge(CallChainGraphResponse g, String source, String target) {
        return g.getEdges().stream()
                .filter(e -> source.equals(e.getSource()) && target.equals(e.getTarget()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少边 " + source + " -> " + target + "，实际: "
                        + g.getEdges().stream().map(e -> e.getSource() + "->" + e.getTarget() + "/" + e.getCallType()).toList()));
    }

    private static MethodNode method(String nodeId, String className, String methodName) {
        return MethodNode.builder()
                .nodeId(nodeId).className(className).methodName(methodName)
                .projectPath(BACKEND).language("java")
                .signature(methodName + "(Long)")
                .build();
    }

    private static ApiClientNode client() {
        return ApiClientNode.builder()
                .apiClientId(CLIENT_ID).method("GET").url("/v2/users")
                .sourceFile("src/api/user.ts").componentName("UserList")
                .projectPath(WEB).language("typescript")
                .build();
    }

    private static ComponentNode component() {
        return ComponentNode.builder()
                .componentId(COMPONENT_ID).componentName("UserList")
                .filePath("src/components/UserList.vue")
                .projectPath(WEB).language("typescript")
                .build();
    }

    private static EntryPointNode entry() {
        return EntryPointNode.builder()
                .entryId(ENTRY_ID).entryType("HTTP").entryKey("GET /v2/users")
                .projectPath(BACKEND).methodNodeId(METHOD_ID)
                .build();
    }

    private static Neo4jApiClientNodeRepository.ApiClientCallerRow clientRow() {
        return new Neo4jApiClientNodeRepository.ApiClientCallerRow(
                CLIENT_ID, "/v2/users", "src/api/user.ts", "UserList", WEB, "EXACT");
    }

    private static Neo4jApiClientNodeRepository.BackendEntryRow entryRow() {
        return new Neo4jApiClientNodeRepository.BackendEntryRow(
                ENTRY_ID, METHOD_ID, "GET /v2/users", "HTTP", "EXACT");
    }
}
