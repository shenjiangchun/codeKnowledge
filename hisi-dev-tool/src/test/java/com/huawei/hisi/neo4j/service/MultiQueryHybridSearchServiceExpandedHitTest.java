package com.huawei.hisi.neo4j.service;

import com.huawei.hisi.neo4j.config.RerankProperties;
import com.huawei.hisi.neo4j.config.SearchIntentProperties;
import com.huawei.hisi.neo4j.model.IntentType;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.SearchResult;
import com.huawei.hisi.neo4j.model.SearchResultItem;
import com.huawei.hisi.neo4j.model.SubQuery;
import com.huawei.hisi.ram.nodes.impact.QueryDecomposer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 最终轮 #15（2026-12-20）：原查询的召回权重更高。
 * 多路召回时用户原话自己先走一路，它召回的才算「原始命中」；只被模型拆出的检索词召回的结果分数打折、
 * 标成「扩展命中」排在后面。以前原查询不是一路，模型拆出的词（哪怕是项目里没有的概念，如「会议室预订数据表 @Mapper」）
 * 召回来的结果和原查询召回的一样重，「会议室预订」的第一名是 RoomService.create。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MultiQueryHybridSearchServiceExpandedHitTest {

    @Mock HybridSearchService hybridSearchService;
    @Mock QueryDecomposer queryDecomposer;
    @Mock RerankService rerankService;

    private final SearchIntentProperties properties = new SearchIntentProperties();
    private MultiQueryHybridSearchService service;

    @BeforeEach
    void setUp() {
        service = new MultiQueryHybridSearchService(hybridSearchService, queryDecomposer, properties,
                new RerankProperties(), rerankService);
        when(hybridSearchService.extractCoreNouns(anyString())).thenReturn(List.of());
    }

    private static MethodNode node(String id) {
        return MethodNode.builder().nodeId(id).methodName("m-" + id).className("c." + id).filePath("/src/main/" + id + ".java").build();
    }

    private static SearchResult result(String... nodeIds) {
        List<MethodNode> nodes = Arrays.stream(nodeIds).map(MultiQueryHybridSearchServiceExpandedHitTest::node).toList();
        return SearchResult.builder().query("q").results(nodes)
                .items(nodes.stream().map(n -> item(n.getNodeId())).toList()).build();
    }

    private static SearchResultItem item(String nodeId) {
        return SearchResultItem.builder().nodeId(nodeId).filePath("/src/main/" + nodeId + ".java").build();
    }

    private static Map<String, SearchResultItem> byNodeId(SearchResult result) {
        Map<String, SearchResultItem> out = new HashMap<>();
        for (SearchResultItem item : result.getItems()) {
            out.put(item.getNodeId(), item);
        }
        return out;
    }

    /** 一路通道命中一次的分：权重 / (K + 第 1 名) */
    private double channel(double weight) {
        return weight / (properties.getRrfK() + 1);
    }

    @Test
    void theOriginalQueryIsItsOwnChannelAndOutranksWhatOnlyModelExpandedWordsRecall() {
        SubQuery invented = SubQuery.general("会议室预订数据表 @Mapper");
        SubQuery translated = SubQuery.general("meeting room booking service");
        when(queryDecomposer.decompose("会议室预订")).thenReturn(List.of(invented, translated));

        // 原查询自己那一路召回的是预订服务；两路模型拆出的词都把「创建会议室」排在前面
        when(hybridSearchService.hybridSearch(eq("会议室预订"), any(), any(), any(), any(), eq(0)))
                .thenReturn(result("booking-create"));
        when(hybridSearchService.hybridSearch(eq("会议室预订数据表 @Mapper"), any(), any(), any(), any(), eq(0)))
                .thenReturn(result("room-create"));
        when(hybridSearchService.hybridSearch(eq("meeting room booking service"), any(), any(), any(), any(), eq(0)))
                .thenReturn(result("room-create", "booking-create"));

        SearchResult result = service.multiQuerySearch("会议室预订", "/p", List.of("/p"), null, 10, 0);

        Map<String, SearchResultItem> items = byNodeId(result);
        assertEquals(List.of("booking-create", "room-create"),
                result.getResults().stream().map(MethodNode::getNodeId).toList(),
                "原查询召回的排在只被拆出的词召回的前面");
        assertEquals(false, items.get("booking-create").getExpandedOnly(), "原查询自己召回的：原始命中");
        assertEquals(true, items.get("room-create").getExpandedOnly(), "只被模型拆出的词召回：扩展命中");
        assertTrue(items.get("booking-create").getMatchedSubQueries().contains("会议室预订"), "原查询也是一路，出现在命中分词里");
        // 原始命中：原查询一路（权重 × 倍数，排第 1）+ 翻译那一路（排第 2）；
        // 扩展命中：两路都排第 1，但打了折——两路命中也排在后面
        double boost = properties.getPrimaryQueryBoost();
        double general = properties.effectiveWeight(IntentType.GENERAL);
        assertEquals(channel(general * boost) + general / (properties.getRrfK() + 2),
                items.get("booking-create").getSimilarityScore(), 1e-9);
        assertEquals((channel(general) + channel(general)) * properties.getExpandedHitFactor(),
                items.get("room-create").getSimilarityScore(), 1e-9);
        assertTrue(items.get("room-create").getSimilarityScore() < items.get("booking-create").getSimilarityScore());
    }

    @Test
    void fallbackOnlyResultsStayExpandedHitsAndLoseTheDiscountTwice() {
        SubQuery shaky = new SubQuery("同步订单到网关", IntentType.HTTP, 0.5);   // 置信度低：同时走 GENERAL 兜底通道
        SubQuery solid = SubQuery.general("取消订单");
        when(queryDecomposer.decompose("同步订单到网关，失败可取消")).thenReturn(List.of(shaky, solid));

        when(hybridSearchService.hybridSearch(eq("同步订单到网关，失败可取消"), any(), any(), any(), any(), eq(0)))
                .thenReturn(result("n-original", "n-other"));
        // 专用通道和 GENERAL 兜底通道发的是同一个请求、拿回同一份结果（2026-12-21 起只发一次）；
        // 两路的差别在后面的必选词过滤：专用通道（HTTP 意图）只留匹配必选词的，兜底通道不过滤
        when(hybridSearchService.hybridSearch(eq("同步订单到网关"), any(), any(), any(), any(), eq(0)))
                .thenReturn(result("n-fallback", "n-original"));
        when(hybridSearchService.extractCoreNouns("同步订单到网关")).thenReturn(List.of("sync"));
        when(hybridSearchService.matchesAnyRequiredWord(any(), eq(List.of("sync")))).thenAnswer(inv ->
                "n-original".equals(((MethodNode) inv.getArgument(0)).getNodeId()));
        when(hybridSearchService.hybridSearch(eq("取消订单"), any(), any(), any(), any(), eq(0)))
                .thenReturn(result("n-other"));

        SearchResult result = service.multiQuerySearch("同步订单到网关，失败可取消", "/p", List.of("/p"), null, 10, 0);

        Map<String, SearchResultItem> items = byNodeId(result);
        assertEquals(false, items.get("n-original").getExpandedOnly(), "原查询召回过：不算扩展命中");
        assertEquals(false, items.get("n-other").getExpandedOnly());
        assertEquals(true, items.get("n-fallback").getExpandedOnly(), "只靠兜底通道命中，原查询也没召回");
        assertEquals(List.of("同步订单到网关"), items.get("n-fallback").getMatchedSubQueries());
        // 兜底通道的权重先打一次折，融合后因为是扩展命中再打一次
        double factor = properties.getExpandedHitFactor();
        assertEquals(channel(properties.effectiveWeight(IntentType.GENERAL) * factor) * factor,
                items.get("n-fallback").getSimilarityScore(), 1e-9);
        assertEquals(List.of("n-original", "n-other", "n-fallback"),
                result.getResults().stream().map(MethodNode::getNodeId).toList());
    }

    @Test
    void anExpandedHitStillRanksAfterOriginalHitsEvenWhenItsDiscountedScoreIsHigher() {
        // 原查询只召回 1 条；4 路拆出的词都命中另一条——打了折之后的分数（4 × 0.5 = 2 路的分）仍高于原查询那一条（1.5 倍）
        when(queryDecomposer.decompose("预订冲突")).thenReturn(List.of(
                SubQuery.general("预订冲突校验"), SubQuery.general("booking conflict check"),
                SubQuery.general("预订时间重叠"), SubQuery.general("conflict validation")));
        when(hybridSearchService.hybridSearch(eq("预订冲突"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-orig"));
        for (String sub : List.of("预订冲突校验", "booking conflict check", "预订时间重叠", "conflict validation")) {
            when(hybridSearchService.hybridSearch(eq(sub), any(), any(), any(), any(), eq(0))).thenReturn(result("n-exp"));
        }

        SearchResult result = service.multiQuerySearch("预订冲突", "/p", List.of("/p"), null, 10, 0);

        Map<String, SearchResultItem> items = byNodeId(result);
        assertEquals(List.of("n-orig", "n-exp"), result.getResults().stream().map(MethodNode::getNodeId).toList(),
                "扩展命中的分数再高也排在原查询召回的后面");
        assertEquals(true, items.get("n-exp").getSimilarityScore() > items.get("n-orig").getSimilarityScore(),
                "前提：打折后的分数确实更高");
        assertEquals(true, items.get("n-exp").getExpandedOnly());
    }

    @Test
    void nothingIsMarkedExpandedWhenTheOriginalQueryItselfFailedToSearch() {
        SubQuery a = SubQuery.general("订单校验");
        SubQuery b = SubQuery.general("订单保存");
        when(queryDecomposer.decompose("下单")).thenReturn(List.of(a, b));
        when(hybridSearchService.hybridSearch(eq("下单"), any(), any(), any(), any(), eq(0)))
                .thenThrow(new RuntimeException("向量库超时"));
        when(hybridSearchService.hybridSearch(eq("订单校验"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-a"));
        when(hybridSearchService.hybridSearch(eq("订单保存"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-b"));

        SearchResult result = service.multiQuerySearch("下单", "/p", List.of("/p"), null, 10, 0);

        Map<String, SearchResultItem> items = byNodeId(result);
        assertEquals(2, result.getResults().size(), "原查询那一路失败了，其余照常返回");
        assertFalse(items.get("n-a").getExpandedOnly(), "没法和原查询比，就不标扩展命中");
        assertFalse(items.get("n-b").getExpandedOnly());
        // 也没有打折：两路各命中一次，分数就是一路的分
        assertEquals(channel(properties.effectiveWeight(IntentType.GENERAL)), items.get("n-a").getSimilarityScore(), 1e-9);
    }

    @Test
    void aSingleSubQueryStillTakesThePlainSingleSearch() {
        when(queryDecomposer.decompose("取消预订")).thenReturn(List.of(SubQuery.general("取消预订")));
        when(hybridSearchService.hybridSearch(eq("取消预订"), any(), any(), any(), any(), eq(0))).thenReturn(result("n-cancel"));

        SearchResult result = service.multiQuerySearch("取消预订", "/p", List.of("/p"), null, 10, 0);

        assertEquals(List.of("n-cancel"), result.getResults().stream().map(MethodNode::getNodeId).toList());
        assertEquals(List.of("取消预订"), result.getSubQueries());
    }
}
