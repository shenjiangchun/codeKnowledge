package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.link.CrossServiceFactReader;
import com.huawei.hisi.knowledgegraph.model.CallChainGraphResponse;
import com.huawei.hisi.model.ApiResponse;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * v8 多仓同名类 API 契约：callees-tree / root-entries / affecting 跨多仓命中同名方法时必须
 * 显式用 projectPath 或 nodeId 消歧；未消歧不再静默取第一个仓库的结果，而是返回 400。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("多仓同名方法查询契约（projectPath / nodeId 消歧）")
class MultiRepoMethodDisambiguationTest {

    private static final String REPO_A = "repo_aaaaaaaaaaaaaaaa";
    private static final String REPO_B = "repo_bbbbbbbbbbbbbbbb";

    @Mock
    private Neo4jMethodNodeRepository methodRepo;
    @Mock
    private Neo4jEntryPointNodeRepository entryPointRepo;
    @Mock
    private Neo4jApiClientNodeRepository apiClientRepo;
    @Mock
    private Neo4jComponentNodeRepository componentRepo;
    @Mock
    private CrossServiceFactReader crossServiceFactReader;

    @InjectMocks
    private KnowledgeGraphController controller;

    private static MethodNode node(String repo, String className, String methodName) {
        String nodeId = repo + ":" + className + "." + methodName + ".hash";
        return MethodNode.builder()
                .nodeId(nodeId)
                .className(className)
                .methodName(methodName)
                .signature(methodName + "()")
                .projectPath(repo)
                .build();
    }

    private void stubEmptyGraph() {
        lenient().when(methodRepo.findCalleesWithRelation(anyString())).thenReturn(List.of());
        lenient().when(methodRepo.findCallersWithRelation(anyString())).thenReturn(List.of());
        lenient().when(methodRepo.findEntryPointsCallingMethodByPaths(anyString(), anyList())).thenReturn(List.of());
        lenient().when(methodRepo.findEntryPointsCallingMethodCrossService(anyString())).thenReturn(List.of());
    }

    @Test
    void calleesTreeRejectsAmbiguousMethodAcrossRepos() {
        MethodNode a = node(REPO_A, "com.x.Dup", "go");
        MethodNode b = node(REPO_B, "com.x.Dup", "go");
        when(methodRepo.findByProjectPathsAndClassName(eq(List.of(REPO_A, REPO_B)), eq("com.x.Dup")))
                .thenReturn(List.of(a, b));

        ApiResponse<CallChainGraphResponse> resp = controller.getCalleesTree(
                "com.x.Dup", "go", null, List.of(REPO_A, REPO_B), 10, true, null);

        assertEquals(400, resp.getCode());
        assertNotNull(resp.getMessage());
        assertTrue(resp.getMessage().contains("多仓中存在同名方法"), resp.getMessage());
        assertTrue(resp.getMessage().contains(REPO_A) && resp.getMessage().contains(REPO_B), resp.getMessage());
    }

    @Test
    void calleesTreeProjectPathNarrowsAndNodeIdSelectsTargetRepo() {
        MethodNode a = node(REPO_A, "com.x.Dup", "go");
        MethodNode b = node(REPO_B, "com.x.Dup", "go");
        when(methodRepo.findByProjectPathsAndClassName(eq(List.of(REPO_A)), eq("com.x.Dup")))
                .thenReturn(List.of(a));
        when(methodRepo.findByNodeId(a.getNodeId())).thenReturn(Optional.of(a));
        when(methodRepo.findByNodeId(b.getNodeId())).thenReturn(Optional.of(b));
        lenient().when(methodRepo.findCalleesWithRelation(anyString())).thenReturn(List.of());
        lenient().when(crossServiceFactReader.serviceNames()).thenReturn(List.of());

        // projectPath 收窄到 repo_a（即便 projectPaths 还是双仓）
        ApiResponse<CallChainGraphResponse> byPath = controller.getCalleesTree(
                "com.x.Dup", "go", REPO_A, List.of(REPO_A, REPO_B), 10, true, null);
        assertEquals(200, byPath.getCode());
        assertEquals(a.getNodeId(), byPath.getData().getEntryId());

        // nodeId 精确选择 repo_b
        ApiResponse<CallChainGraphResponse> byNode = controller.getCalleesTree(
                null, null, null, List.of(REPO_A, REPO_B), 10, true, b.getNodeId());
        assertEquals(200, byNode.getCode());
        assertEquals(b.getNodeId(), byNode.getData().getEntryId());

        // className/methodName 与 nodeId 不一致拒绝
        ApiResponse<CallChainGraphResponse> mismatch = controller.getCalleesTree(
                "com.x.Other", "go", null, List.of(REPO_A, REPO_B), 10, true, b.getNodeId());
        assertEquals(400, mismatch.getCode());
    }

    @Test
    void rootEntriesAndAffectingRejectAmbiguityAndAcceptNodeId() {
        MethodNode a = node(REPO_A, "com.x.Dup", "go");
        MethodNode b = node(REPO_B, "com.x.Dup", "go");
        when(methodRepo.findByProjectPathsAndClassName(eq(List.of(REPO_A, REPO_B)), eq("com.x.Dup")))
                .thenReturn(List.of(a, b));
        when(methodRepo.findByNodeId(b.getNodeId())).thenReturn(Optional.of(b));
        stubEmptyGraph();

        ApiResponse<Map<String, Object>> rootAmbiguous = controller.getRootEntries(
                "com.x.Dup", "go", null, List.of(REPO_A, REPO_B), null, false);
        assertEquals(400, rootAmbiguous.getCode());
        assertTrue(rootAmbiguous.getMessage().contains("多仓中存在同名方法"), rootAmbiguous.getMessage());

        ApiResponse<Map<String, Object>> rootOk = controller.getRootEntries(
                null, null, null, List.of(REPO_A, REPO_B), b.getNodeId(), false);
        assertEquals(200, rootOk.getCode());

        ApiResponse<List<Map<String, Object>>> affectAmbiguous = controller.getCallChainsAffecting(
                "com.x.Dup", "go", null, List.of(REPO_A, REPO_B), false, null);
        assertEquals(400, affectAmbiguous.getCode());
        assertTrue(affectAmbiguous.getMessage().contains("多仓中存在同名方法"), affectAmbiguous.getMessage());

        ApiResponse<List<Map<String, Object>>> affectOk = controller.getCallChainsAffecting(
                null, null, null, List.of(REPO_A, REPO_B), false, b.getNodeId());
        assertEquals(200, affectOk.getCode());
    }

    @Test
    void byClassProjectPathNarrowsToOneRepo() {
        MethodNode a = node(REPO_A, "com.x.Dup", "go");
        when(methodRepo.findByProjectPathsAndClassName(eq(List.of(REPO_A)), eq("com.x.Dup")))
                .thenReturn(List.of(a));

        ApiResponse<List<Map<String, Object>>> resp = controller.getMethodsByClass(
                "com.x.Dup", REPO_A, List.of(REPO_A, REPO_B));

        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        assertEquals(a.getNodeId(), resp.getData().get(0).get("nodeId"));
    }

    @Test
    void entryKeyAmbiguityAcrossReposReturns400() {
        String entryKey = "DELETE /api/sessions/{id}";
        EntryPointNode a = EntryPointNode.builder()
                .entryId(REPO_A + ":HTTP_SessionController.delete")
                .entryType("HTTP")
                .entryKey(entryKey)
                .projectPath(REPO_A)
                .methodNodeId(REPO_A + ":com.x.SessionController.delete.hash")
                .build();
        EntryPointNode b = EntryPointNode.builder()
                .entryId(REPO_B + ":HTTP_SessionController.delete")
                .entryType("HTTP")
                .entryKey(entryKey)
                .projectPath(REPO_B)
                .methodNodeId(REPO_B + ":com.x.SessionController.delete.hash")
                .build();
        when(entryPointRepo.findByProjectPathsAndEntryKey(eq(List.of(REPO_A, REPO_B)), eq(entryKey)))
                .thenReturn(List.of(a, b));

        ApiResponse<Map<String, Object>> byKey = controller.getCallChainByKey(
                entryKey, null, List.of(REPO_A, REPO_B), false);
        assertEquals(400, byKey.getCode());
        assertTrue(byKey.getMessage().contains("多仓中存在同入口标识"), byKey.getMessage());
        assertTrue(byKey.getMessage().contains(REPO_A) && byKey.getMessage().contains(REPO_B), byKey.getMessage());

        ApiResponse<CallChainGraphResponse> graph = controller.getCallChainGraph(
                entryKey, null, List.of(REPO_A, REPO_B), true, 5, false);
        assertEquals(400, graph.getCode());
        assertTrue(graph.getMessage().contains("多仓中存在同入口标识"), graph.getMessage());
    }
}
