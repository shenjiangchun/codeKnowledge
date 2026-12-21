package com.huawei.hisi.neo4j.service;

import com.huawei.hisi.neo4j.config.RerankProperties;
import com.huawei.hisi.neo4j.config.SearchIntentProperties;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.SearchResult;
import com.huawei.hisi.neo4j.model.SearchResultItem;
import com.huawei.hisi.neo4j.model.SubQuery;
import com.huawei.hisi.ram.nodes.impact.QueryDecomposer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-21 语义搜索的几路检索并行化（docs/23 §8.6：以前串行，9 路 6 秒）。并行只改「什么时候发出去」：
 * 这里验证两件事——各路确实同时在跑，以及不管谁先跑完，融合出来的顺序和串行时一个样
 * （固定的输入、固定的期望；期望和串行实现时通过的用例是同一套算法算出来的，见 MultiQueryHybridSearchServiceExpandedHitTest）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MultiQueryHybridSearchServiceParallelTest {

    @Mock HybridSearchService hybridSearchService;
    @Mock QueryDecomposer queryDecomposer;
    @Mock RerankService rerankService;

    private MultiQueryHybridSearchService service;

    @BeforeEach
    void setUp() {
        service = new MultiQueryHybridSearchService(hybridSearchService, queryDecomposer,
                new SearchIntentProperties(), new RerankProperties(), rerankService);
        when(hybridSearchService.extractCoreNouns(anyString())).thenReturn(List.of());
    }

    private static MethodNode node(String id) {
        return MethodNode.builder().nodeId(id).methodName("m-" + id).className("c." + id)
                .filePath("/src/main/" + id + ".java").build();
    }

    private static SearchResult result(String... nodeIds) {
        List<MethodNode> nodes = Arrays.stream(nodeIds).map(MultiQueryHybridSearchServiceParallelTest::node).toList();
        return SearchResult.builder().query("q").results(nodes)
                .items(nodes.stream().map(n -> SearchResultItem.builder().nodeId(n.getNodeId())
                        .filePath("/src/main/" + n.getNodeId() + ".java").build()).toList()).build();
    }

    private static List<String> ids(SearchResult result) {
        return result.getResults().stream().map(MethodNode::getNodeId).toList();
    }

    @Test
    @DisplayName("原查询那一路不依赖分词结果：分词（调模型）还没返回时它已经在跑")
    void theOriginalQueryIsSearchedWhileTheModelIsStillDecomposing() throws Exception {
        CountDownLatch primaryStarted = new CountDownLatch(1);
        when(hybridSearchService.hybridSearch(eq("原始查询"), any(), any(), any(), any(), eq(0))).thenAnswer(inv -> {
            primaryStarted.countDown();
            return result("n-orig");
        });
        AtomicBoolean overlapped = new AtomicBoolean();
        when(queryDecomposer.decompose("原始查询")).thenAnswer(inv -> {
            // 分词还在进行的时候，原查询那一路必须已经发出去了；要是等分词回来才发，这里等不到
            overlapped.set(primaryStarted.await(5, TimeUnit.SECONDS));
            return List.of(SubQuery.general("子查询甲"), SubQuery.general("子查询乙"));
        });
        when(hybridSearchService.hybridSearch(eq("子查询甲"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-a"));
        when(hybridSearchService.hybridSearch(eq("子查询乙"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-b"));

        SearchResult result = service.multiQuerySearch("原始查询", "/p", List.of("/p"), null, 10, 0);

        assertTrue(overlapped.get(), "原查询那一路应该在分词的同时就在跑");
        assertEquals(List.of("n-orig", "n-a", "n-b"), ids(result));
    }

    @Test
    @DisplayName("几路同时在跑；不管谁先跑完，融合出来的顺序都按通道原来的顺序")
    void channelsRunConcurrentlyAndFuseInChannelOrderWhateverFinishesFirst() throws Exception {
        CyclicBarrier pair = new CyclicBarrier(2);
        when(queryDecomposer.decompose("原始查询")).thenReturn(List.of(
                SubQuery.general("子查询甲"), SubQuery.general("子查询乙"), SubQuery.general("子查询丙")));
        when(hybridSearchService.hybridSearch(eq("原始查询"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-orig"));
        // 甲、乙互相等对方到了再返回（不同时在跑就等到超时抛异常）；丙最先返回
        when(hybridSearchService.hybridSearch(eq("子查询甲"), any(), any(), any(), any(), eq(0))).thenAnswer(inv -> {
            pair.await(5, TimeUnit.SECONDS);
            return result("n-a");
        });
        when(hybridSearchService.hybridSearch(eq("子查询乙"), any(), any(), any(), any(), eq(0))).thenAnswer(inv -> {
            pair.await(5, TimeUnit.SECONDS);
            return result("n-b");
        });
        when(hybridSearchService.hybridSearch(eq("子查询丙"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-c"));

        SearchResult result = service.multiQuerySearch("原始查询", "/p", List.of("/p"), null, 10, 0);

        // 三个扩展命中各命中一路、同分：按通道顺序甲、乙、丙，不是按完成顺序
        assertEquals(List.of("n-orig", "n-a", "n-b", "n-c"), ids(result));
    }

    @Test
    @DisplayName("同一条检索词只发一次：低置信度子查询的专用通道和兜底通道共用一份结果")
    void theSameQueryIsSearchedOnceForBothTheDedicatedAndTheFallbackChannel() {
        when(queryDecomposer.decompose("同步订单到网关，失败可取消")).thenReturn(List.of(
                new SubQuery("同步订单到网关", com.huawei.hisi.neo4j.model.IntentType.HTTP, 0.5), SubQuery.general("取消订单")));
        when(hybridSearchService.hybridSearch(anyString(), any(), any(), any(), any(), eq(0))).thenReturn(result("n-x"));

        service.multiQuerySearch("同步订单到网关，失败可取消", "/p", List.of("/p"), null, 10, 0);

        verify(hybridSearchService, times(1)).hybridSearch(eq("同步订单到网关"), any(), any(), any(), any(), eq(0));
        verify(hybridSearchService, times(3)).hybridSearch(anyString(), any(), any(), any(), any(), eq(0));
    }

    @Test
    @DisplayName("哪一路失败了照旧跳过：其余几路的结果和顺序不受影响")
    void aFailedChannelIsSkippedLikeBefore() {
        when(queryDecomposer.decompose("原始查询")).thenReturn(List.of(
                SubQuery.general("子查询甲"), SubQuery.general("子查询乙"), SubQuery.general("子查询丙")));
        when(hybridSearchService.hybridSearch(eq("原始查询"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-orig"));
        when(hybridSearchService.hybridSearch(eq("子查询甲"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-a"));
        when(hybridSearchService.hybridSearch(eq("子查询乙"), any(), any(), any(), any(), eq(0))).thenThrow(new RuntimeException("向量库超时"));
        when(hybridSearchService.hybridSearch(eq("子查询丙"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-c"));

        SearchResult result = service.multiQuerySearch("原始查询", "/p", List.of("/p"), null, 10, 0);

        assertEquals(List.of("n-orig", "n-a", "n-c"), ids(result));
    }
}
