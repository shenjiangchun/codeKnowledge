package com.huawei.hisi.knowledgegraph.vector;

import com.huawei.hisi.neo4j.model.ApiClientNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.FrontendRouteNode;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jComponentNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jFrontendRouteNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 前端节点向量化单测：描述生成 + 批量向量写回 + 失败不阻断。
 * 2026-12-17 起走批量契约（batchGenerateEmbeddings），批失败降级逐条 generateEmbedding。
 */
@ExtendWith(MockitoExtension.class)
class FrontendNodeVectorizerTest {

    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private Neo4jComponentNodeRepository componentNodeRepository;
    @Mock
    private Neo4jFrontendRouteNodeRepository frontendRouteNodeRepository;
    @Mock
    private Neo4jApiClientNodeRepository apiClientNodeRepository;

    private FrontendNodeVectorizer vectorizer;

    @BeforeEach
    void setUp() {
        vectorizer = new FrontendNodeVectorizer(embeddingService,
                componentNodeRepository, frontendRouteNodeRepository, apiClientNodeRepository);
    }

    @Test
    @DisplayName("三类节点均生成向量并写回（批量路径，每类一次批量调用）")
    void vectorize_allThreeTypes_writesEmbeddings() {
        ComponentNode comp = ComponentNode.builder().componentId("c1").componentName("Home").description("首页").build();
        FrontendRouteNode route = FrontendRouteNode.builder().frontendRouteId("r1").path("/home").componentName("Home").build();
        ApiClientNode client = ApiClientNode.builder().apiClientId("a1").method("GET").url("/api/x").sourceFile("x.ts").build();

        when(componentNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of(comp));
        when(frontendRouteNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of(route));
        when(apiClientNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of(client));
        when(embeddingService.batchGenerateEmbeddings(anyList()))
                .thenAnswer(inv -> ((List<String>) inv.getArgument(0)).stream()
                        .map(t -> new float[]{0.1f, 0.2f})
                        .toList());

        Map<String, Object> result = vectorizer.vectorize("/fe");

        assertThat(result.get("componentEmbeddings")).isEqualTo(1);
        assertThat(result.get("routeEmbeddings")).isEqualTo(1);
        assertThat(result.get("apiClientEmbeddings")).isEqualTo(1);
        assertThat(result.get("totalEmbeddings")).isEqualTo(3);
        verify(componentNodeRepository).updateDescriptionEmbedding(anyString(), any());
        verify(frontendRouteNodeRepository).updateDescriptionEmbedding(anyString(), any());
        verify(apiClientNodeRepository).updateDescriptionEmbedding(anyString(), any());
    }

    @Test
    @DisplayName("批量失败且逐条也失败:不抛异常,仅计数 0,不写库")
    void vectorize_failureDoesNotAbortOthers() {
        ComponentNode comp = ComponentNode.builder().componentId("c1").componentName("Home").build();
        when(componentNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of(comp));
        when(frontendRouteNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of());
        when(apiClientNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of());
        when(embeddingService.batchGenerateEmbeddings(anyList()))
                .thenThrow(new RuntimeException("timeout"));
        when(embeddingService.generateEmbedding(anyString()))
                .thenThrow(new RuntimeException("timeout"));

        Map<String, Object> result = vectorizer.vectorize("/fe");

        // 失败不抛异常，仅计数为 0
        assertThat(result.get("componentEmbeddings")).isEqualTo(0);
        assertThat(result.get("totalEmbeddings")).isEqualTo(0);
        verify(componentNodeRepository, never()).updateDescriptionEmbedding(anyString(), any());
    }

    @Test
    @DisplayName("批量响应条数不匹配:整批降级逐条,逐条成功则计数")
    void vectorize_batchSizeMismatch_fallsBackToSingle() {
        ComponentNode comp = ComponentNode.builder().componentId("c1").componentName("Home").build();
        when(componentNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of(comp));
        when(frontendRouteNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of());
        when(apiClientNodeRepository.findWithoutEmbeddingByProjectPath("/fe")).thenReturn(List.of());
        when(embeddingService.batchGenerateEmbeddings(anyList())).thenReturn(List.of()); // 短响应
        when(embeddingService.generateEmbedding(anyString())).thenReturn(new float[]{0.1f, 0.2f});

        Map<String, Object> result = vectorizer.vectorize("/fe");

        assertThat(result.get("componentEmbeddings")).isEqualTo(1);
        verify(componentNodeRepository).updateDescriptionEmbedding(anyString(), any());
    }
}
