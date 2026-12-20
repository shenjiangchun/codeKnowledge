package com.huawei.hisi.neo4j.controller;

import com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.SearchResult;
import com.huawei.hisi.neo4j.model.SearchResultItem;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import com.huawei.hisi.neo4j.service.FrontendNodeSearchService;
import com.huawei.hisi.neo4j.service.MultiQueryHybridSearchService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 最终轮 #15（2026-12-20）：语义搜索页调的是 /api/vector-search/v2——测试方法和主代码以前混排，
 * 「会议室预订」的第一名是 RoomService.create 而不是预订链。现在默认不返回测试方法、条数裁回 limit、
 * 每条标 isTest；只靠兜底通道命中的结果带 expandedOnly（服务层给的）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class VectorSearchControllerV2TestFilterTest {

    @Mock MultiQueryHybridSearchService multiQueryHybridSearchService;
    @Mock Neo4jMethodNodeRepository methodNodeRepository;
    @Mock EmbeddingService embeddingService;
    @Mock FrontendNodeSearchService frontendNodeSearchService;
    @Mock FrontendBackendFactReader frontendBackendFactReader;

    @InjectMocks VectorSearchController controller;

    private static SearchResultItem item(String id, String filePath, boolean expandedOnly) {
        return SearchResultItem.builder()
                .nodeId(id).nodeType("Method").className("c." + id).methodName("m" + id).filePath(filePath)
                .similarityScore(0.5).expandedOnly(expandedOnly).build();
    }

    private static MethodNode node(String id) {
        return MethodNode.builder().nodeId(id).methodName("m" + id).className("c." + id).build();
    }

    private VectorSearchController.SearchRequest request(Boolean includeTests) {
        VectorSearchController.SearchRequest req = new VectorSearchController.SearchRequest();
        req.setQuery("会议室预订");
        req.setProjectPath("C:/proj/booking");
        req.setLimit(3);
        req.setIncludeTests(includeTests);
        return req;
    }

    @Test
    void testMethodsAreDroppedByDefaultAndTheLimitIsRefilledFromTheExtraRows() {
        // 服务层按 2 倍 limit 取回 6 条：其中 3 条是 src/test/ 下的测试方法，剩下 3 条正好补满 limit
        List<SearchResultItem> items = List.of(
                item("t1", "C:/proj/booking/src/test/java/BookingServiceTest.java", false),
                item("m1", "C:/proj/booking/src/main/java/BookingService.java", false),
                item("m2", "C:/proj/booking/src/main/java/BookingController.java", true),
                item("t2", "C:\\proj\\booking\\src\\test\\java\\RoomServiceTest.java", false),
                item("m3", "C:/proj/booking/src/main/java/RoomService.java", false),
                item("m4", "C:/proj/booking/src/main/java/BookingRepository.java", false));
        SearchResult serviceResult = SearchResult.builder().query("q")
                .results(List.of(node("t1"), node("m1"), node("m2"), node("t2"), node("m3"), node("m4")))
                .items(items).totalCount(6).costTimeMs(20L).subQueries(List.of("会议室预订", "Room")).build();
        when(multiQueryHybridSearchService.multiQuerySearch(anyString(), anyString(), anyList(), any(), anyInt(), any()))
                .thenReturn(serviceResult);
        when(frontendNodeSearchService.search(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(frontendBackendFactReader.connectedProjectPaths(anyList())).thenReturn(List.of());

        ResponseEntity<?> response = controller.searchV2(request(null));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        SearchResult body = (SearchResult) ((com.huawei.hisi.model.ApiResponse<?>) response.getBody()).getData();
        // 测试方法拿掉，第 4 条主代码方法顶上来凑满 limit
        assertThat(body.getItems()).extracting(SearchResultItem::getNodeId).containsExactly("m1", "m2", "m3");
        assertThat(body.getResults()).extracting(MethodNode::getNodeId).containsExactly("m1", "m2", "m3");
        assertThat(body.getTotalCount()).isEqualTo(3);
        assertThat(body.getItems()).allSatisfy(i -> assertThat(i.getIsTest()).isEqualTo(false));
        // 服务层给的「扩展命中」标记原样透传
        assertThat(body.getItems()).extracting(SearchResultItem::getExpandedOnly).containsExactly(false, true, false);
        // 取数时多取了一倍
        verify(multiQueryHybridSearchService).multiQuerySearch(eq("会议室预订"), anyString(), anyList(), any(), eq(6), any());
    }

    @Test
    void includeTestsKeepsTheTestOnesFlagsThemAndStillCapsAtTheLimit() {
        // 4 条里 2 条是测试方法；limit 是 3：测试的留下，但总数还是裁到 3（以前勾了「包含测试代码」会把多路召回的全部结果都返回）
        List<SearchResultItem> items = List.of(
                item("t1", "src/test/java/BookingServiceTest.java", false),
                item("m1", "src/main/java/BookingService.java", false),
                item("t2", "src/test/java/BookingControllerTest.java", true),
                item("m2", "src/main/java/BookingController.java", false));
        SearchResult serviceResult = SearchResult.builder().query("q")
                .results(List.of(node("t1"), node("m1"), node("t2"), node("m2"))).items(items).totalCount(4).costTimeMs(20L).build();
        when(multiQueryHybridSearchService.multiQuerySearch(anyString(), anyString(), anyList(), any(), anyInt(), any()))
                .thenReturn(serviceResult);
        when(frontendNodeSearchService.search(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(frontendBackendFactReader.connectedProjectPaths(anyList())).thenReturn(List.of());

        ResponseEntity<?> response = controller.searchV2(request(true));

        @SuppressWarnings("unchecked")
        SearchResult body = (SearchResult) ((com.huawei.hisi.model.ApiResponse<?>) response.getBody()).getData();
        assertThat(body.getItems()).extracting(SearchResultItem::getNodeId).containsExactly("t1", "m1", "t2");
        assertThat(body.getItems()).extracting(SearchResultItem::getIsTest).containsExactly(true, false, true);
        assertThat(body.getResults()).extracting(MethodNode::getNodeId).containsExactly("t1", "m1", "t2");
        assertThat(body.getTotalCount()).isEqualTo(3);
        // 要测试代码时不多取
        verify(multiQueryHybridSearchService).multiQuerySearch(anyString(), anyString(), anyList(), any(), eq(3), any());
    }

    @Test
    void limitIsTakenFromTheRequestAndBlankIncludeTestsMeansFalse() {
        assertThat(Boolean.TRUE.equals(null)).isFalse();
        VectorSearchController.SearchRequest req = request(null);
        req.setLimit(null);
        when(multiQueryHybridSearchService.multiQuerySearch(anyString(), anyString(), anyList(), any(), anyInt(), any()))
                .thenReturn(SearchResult.builder().query("q").results(List.of()).items(List.of()).build());
        when(frontendNodeSearchService.search(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(frontendBackendFactReader.connectedProjectPaths(anyList())).thenReturn(List.of());

        controller.searchV2(req);

        // 没给 limit 按 10 算，再多取一倍
        verify(multiQueryHybridSearchService).multiQuerySearch(anyString(), anyString(), anyList(), any(), eq(20), any());
    }

    @Test
    void queryTooShortIsRejectedBeforeSearching() {
        VectorSearchController.SearchRequest req = request(null);
        req.setQuery("a");

        ResponseEntity<?> response = controller.searchV2(req);

        assertThat(response.getStatusCode().is4xxClientError()).isTrue();
        verify(multiQueryHybridSearchService, never()).multiQuerySearch(any(), any(), any(), any(), anyInt(), anyInt());
        verify(frontendNodeSearchService, never()).search(any(), any(), anyInt());
    }
}
