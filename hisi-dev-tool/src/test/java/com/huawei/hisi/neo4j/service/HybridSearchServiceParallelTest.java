package com.huawei.hisi.neo4j.service;

import com.huawei.hisi.neo4j.config.SearchIntentProperties;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.QueryType;
import com.huawei.hisi.neo4j.model.SearchResult;
import com.huawei.hisi.neo4j.model.SearchResultItem;
import com.huawei.hisi.neo4j.repository.Neo4jClassNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository.CalleeWithRelationBySource;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository.CallerWithRelationByTarget;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository.MethodWithScore;
import com.huawei.hisi.neo4j.repository.Neo4jSqlNodeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 2026-12-21 一次混合检索内部的几路并行化：分词的向量检索、图扩展里每个种子的上下游、结果项的四个上下文批量查询
 * （以前都是串行：4 个分词要 1 秒）。并行只改「什么时候发出去」：这里验证各路确实同时在跑，
 * 且合并出来的顺序、算出来的分数和串行时一个样；哪一路失败的兜底也和以前一致。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HybridSearchServiceParallelTest {

    @Mock Neo4jMethodNodeRepository methodNodeRepository;
    @Mock Neo4jSqlNodeRepository sqlNodeRepository;
    @Mock Neo4jEntryPointNodeRepository entryPointRepository;
    @Mock Neo4jClassNodeRepository classNodeRepository;
    @Mock EmbeddingService embeddingService;
    @Mock QueryTypeDetector queryTypeDetector;
    @Mock Neo4jVectorIndexService vectorIndexService;
    @Mock QueryEmbeddingCache queryEmbeddingCache;
    @Mock TokenRouter tokenRouter;

    private HybridSearchService service;

    @BeforeEach
    void setUp() {
        service = new HybridSearchService(methodNodeRepository, sqlNodeRepository, entryPointRepository,
                classNodeRepository, embeddingService, queryTypeDetector, vectorIndexService, queryEmbeddingCache,
                new SearchIntentProperties(), tokenRouter);
    }

    private static MethodNode node(String id) {
        return MethodNode.builder().nodeId(id).methodName("m-" + id).className("c." + id)
                .filePath("/src/main/" + id + ".java").projectPath("/p").build();
    }

    private static MethodWithScore hit(String id, double score) {
        return new MethodWithScore(id, "c." + id, "m" + id, "sig" + id, "/src/main/" + id + ".java",
                1, 2, 1, List.of(), List.of(), null, "/p", null, null, null, score);
    }

    private static List<String> ids(List<MethodNode> nodes) {
        return nodes.stream().map(MethodNode::getNodeId).toList();
    }

    @Test
    @DisplayName("分词的几路向量检索同时在跑；拉通排序、命中次数加成和分数与串行时一致")
    void tokenRoutesRunConcurrentlyAndRankTheSameAsInSeries() throws Exception {
        when(queryTypeDetector.detect("user create")).thenReturn(QueryType.NATURAL_LANGUAGE);
        when(tokenRouter.tokenizeAndRoute("user create")).thenReturn(List.of(
                new TokenRouter.TokenRoute("user", TokenRouter.RouteType.DESCRIPTION),
                new TokenRouter.TokenRoute("create", TokenRouter.RouteType.DESCRIPTION)));
        // 两个分词各要一次向量：互相等对方到了再返回（不同时在跑就等到超时抛异常）
        CyclicBarrier pair = new CyclicBarrier(2);
        when(queryEmbeddingCache.getOrGenerate(eq("user"), any())).thenAnswer(inv -> {
            pair.await(5, TimeUnit.SECONDS);
            return new float[]{1f};
        });
        when(queryEmbeddingCache.getOrGenerate(eq("create"), any())).thenAnswer(inv -> {
            pair.await(5, TimeUnit.SECONDS);
            return new float[]{2f};
        });
        when(methodNodeRepository.findByDescriptionVectorIndexWithScoreByProjectPaths(
                eq(List.of("/p")), anyList(), eq(0.5), anyInt())).thenAnswer(inv -> {
            double first = (Double) ((List<?>) inv.getArgument(1)).get(0);
            return first == 1.0 ? List.of(hit("a", 0.9), hit("b", 0.8)) : List.of(hit("b", 0.95), hit("c", 0.7));
        });

        SearchResult result = service.hybridSearch("user create", "/p", List.of("/p"), null, 10, 0);

        // 按相似度拉通：b(.95) a(.9) b(.8) c(.7)；b 命中 2 次、a 和 c 各 1 次 → RRF 基础分 × √命中次数
        assertEquals(List.of("b", "a", "c"), ids(result.getResults()));
        assertEquals(1.0 / 61 * Math.sqrt(2) + 1.0 / 63 * Math.sqrt(2), score(result, "b"), 1e-12);
        assertEquals(1.0 / 62, score(result, "a"), 1e-12);
        assertEquals(1.0 / 64, score(result, "c"), 1e-12);
    }

    @Test
    @DisplayName("图扩展：每个种子的上下游同时查；合并仍按种子原来的顺序（种子、上游、下游）")
    void graphExpansionQueriesSeedsConcurrentlyAndMergesInSeedOrder() throws Exception {
        CyclicBarrier pair = new CyclicBarrier(2);
        when(methodNodeRepository.findCallersUpToDepth("s1", 1)).thenAnswer(inv -> {
            pair.await(5, TimeUnit.SECONDS);
            return List.of(node("c1a"), node("c1b"));
        });
        when(methodNodeRepository.findCalleesUpToDepth("s1", 1)).thenAnswer(inv -> {
            pair.await(5, TimeUnit.SECONDS);
            return List.of(node("e1"));
        });
        when(methodNodeRepository.findCallersUpToDepth("s2", 1)).thenReturn(List.of(node("c2")));
        when(methodNodeRepository.findCalleesUpToDepth("s2", 1)).thenReturn(List.of(node("e2a"), node("e2b")));

        List<MethodNode> expanded = service.graphExpansion(List.of(node("s1"), node("s2")), "/p", 1);

        assertEquals(List.of("s1", "s2", "c1a", "c1b", "e1", "c2", "e2a", "e2b"), ids(expanded));
    }

    @Test
    @DisplayName("图扩展某一路查不成：下游失败上游照留，上游失败不看下游——和串行时一致")
    void graphExpansionKeepsTheSameFallbackAsInSeries() {
        when(methodNodeRepository.findCallersUpToDepth("s1", 1)).thenReturn(List.of(node("c1")));
        when(methodNodeRepository.findCalleesUpToDepth("s1", 1)).thenThrow(new RuntimeException("neo4j down"));
        when(methodNodeRepository.findCallersUpToDepth("s2", 1)).thenThrow(new RuntimeException("neo4j down"));
        when(methodNodeRepository.findCalleesUpToDepth("s2", 1)).thenReturn(List.of(node("e2")));
        when(methodNodeRepository.findCallersUpToDepth("s3", 1)).thenReturn(List.of(node("c3")));
        when(methodNodeRepository.findCalleesUpToDepth("s3", 1)).thenReturn(List.of(node("e3")));

        List<MethodNode> expanded = service.graphExpansion(List.of(node("s1"), node("s2"), node("s3")), "/p", 1);

        // s1：上游留下；s2：上游失败，下游即使查到了也不算；s3 不受影响
        assertEquals(List.of("s1", "s2", "s3", "c1", "c3", "e3"), ids(expanded));
    }

    @Test
    @DisplayName("结果项的上下文批量查询并行跑：调用者那一路失败只少调用者，被调用者照常带上")
    void aFailedContextQueryOnlyDropsItsOwnContext() {
        when(queryTypeDetector.detect("logout")).thenReturn(QueryType.NATURAL_LANGUAGE);
        when(tokenRouter.tokenizeAndRoute("logout")).thenReturn(List.of(
                new TokenRouter.TokenRoute("logout", TokenRouter.RouteType.DESCRIPTION)));
        when(queryEmbeddingCache.getOrGenerate(eq("logout"), any())).thenReturn(new float[]{1f});
        when(methodNodeRepository.findByDescriptionVectorIndexWithScoreByProjectPaths(
                eq(List.of("/p")), anyList(), eq(0.5), anyInt())).thenReturn(List.of(hit("logout", 0.9)));
        when(methodNodeRepository.findCallersByNodeIds(anyList())).thenThrow(new RuntimeException("neo4j down"));
        when(methodNodeRepository.findCalleesByNodeIds(anyList())).thenReturn(List.of(
                new CalleeWithRelationBySource("logout", "e1", "c.Dao", "save", "save()", "DIRECT", 10)));

        SearchResultItem item = service.hybridSearch("logout", "/p", List.of("/p"), null, 10, 0).getItems().get(0);

        assertEquals("logout", item.getNodeId());
        assertEquals(List.of(), item.getCallers());
        assertEquals(1, item.getCallees().size());
        assertEquals("save", item.getCallees().get(0).getMethodName());
    }

    private static double score(SearchResult result, String nodeId) {
        for (SearchResultItem item : result.getItems()) {
            if (nodeId.equals(item.getNodeId())) {
                return item.getSimilarityScore();
            }
        }
        throw new AssertionError("结果里没有 " + nodeId);
    }
}
