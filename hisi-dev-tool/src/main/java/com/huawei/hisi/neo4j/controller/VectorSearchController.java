package com.huawei.hisi.neo4j.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.neo4j.model.SearchErrorCode;
import com.huawei.hisi.neo4j.model.SearchException;
import com.huawei.hisi.neo4j.model.SearchResult;
import com.huawei.hisi.neo4j.model.SearchResultItem;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import com.huawei.hisi.neo4j.service.FrontendNodeSearchService;
import com.huawei.hisi.neo4j.service.MultiQueryHybridSearchService;
import com.huawei.hisi.utils.PathUtils;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.huawei.hisi.v8.V8Identity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 向量搜索控制器
 * 提供混合检索API接口
 */
@RestController
@RequestMapping("/api/vector-search")
public class VectorSearchController {

    private static final Logger log = LoggerFactory.getLogger(VectorSearchController.class);

    /**
     * 最小查询长度
     */
    private static final int MIN_QUERY_LENGTH = 2;

    private final MultiQueryHybridSearchService multiQueryHybridSearchService;
    private final Neo4jMethodNodeRepository methodNodeRepository;
    private final EmbeddingService embeddingService;
    private final FrontendNodeSearchService frontendNodeSearchService;
    private final com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader frontendBackendFactReader;

    public VectorSearchController(
            MultiQueryHybridSearchService multiQueryHybridSearchService,
            Neo4jMethodNodeRepository methodNodeRepository,
            EmbeddingService embeddingService,
            FrontendNodeSearchService frontendNodeSearchService,
            com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader frontendBackendFactReader) {
        this.multiQueryHybridSearchService = multiQueryHybridSearchService;
        this.methodNodeRepository = methodNodeRepository;
        this.embeddingService = embeddingService;
        this.frontendNodeSearchService = frontendNodeSearchService;
        this.frontendBackendFactReader = frontendBackendFactReader;
    }

    /**
     * 范围展开：把经 CALLS_BACKEND 跨层边相连的前端项目并入搜索范围，去重合并。
     * 无绑定时退化为原路径集合（单项目模式，向后兼容）。
     */
    private List<String> expandBindingScope(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<String> expanded = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (String p : paths) {
            if (seen.add(p)) {
                expanded.add(p);
            }
            for (String resolved : frontendBackendFactReader.connectedProjectPaths(List.of(p))) {
                if (seen.add(resolved)) {
                    expanded.add(resolved);
                }
            }
        }
        return expanded;
    }

    /**
     * 构建错误响应
     */
    private ResponseEntity<ApiResponse<SearchResult>> buildErrorResponse(SearchErrorCode errorCode) {
        return ResponseEntity.status(errorCode.getHttpStatus())
                .body(ApiResponse.error(errorCode.getCode(), errorCode.getUserMessage()));
    }

    /**
     * 测试方法的去留（最终轮 #15）：默认拿掉 src/test/ 下的方法；includeTests=true 时保留。两种情况都裁回 limit。
     * 每条结果都标上 isTest，页面上「测试代码」和主代码才分得开。
     */
    static SearchResult withoutTestMethods(SearchResult result, boolean includeTests, int limit) {
        List<SearchResultItem> items = result.getItems() != null ? result.getItems() : List.of();
        List<SearchResultItem> kept = new ArrayList<>();
        java.util.Set<String> keptIds = new java.util.LinkedHashSet<>();
        for (SearchResultItem item : items) {
            boolean test = SemanticSearchController.isTestSource(item.getFilePath());
            item.setIsTest(test);
            if ((!test || includeTests) && kept.size() < limit) {
                kept.add(item);
                keptIds.add(item.getNodeId());
            }
        }
        result.setItems(kept);
        result.setTotalCount(kept.size());
        if (result.getResults() != null) {
            result.setResults(result.getResults().stream()
                    .filter(node -> keptIds.contains(node.getNodeId()))
                    .toList());
        }
        return result;
    }

    /**
     * 多路召回 + RRF 融合混合检索（v2）
     * 将查询分词为多个子查询，分别搜索后通过 RRF 聚合排序。
     * 返回的 SearchResult 额外包含 subQueries 和 rrfScores 字段。
     *
     * @param request 搜索请求（与 v1 相同的 DTO）
     * @return 带分词信息和 RRF 分数的搜索结果
     */
    @PostMapping("/v2")
    public ResponseEntity<ApiResponse<SearchResult>> searchV2(@Valid @RequestBody SearchRequest request) {
        // v8：projectPath / projectPaths token 统一解析为当前模式作用域键（repoId 或物理路径）
        List<String> rawTokens = new ArrayList<>();
        if (request.getProjectPaths() != null && !request.getProjectPaths().isEmpty()) {
            rawTokens.addAll(request.getProjectPaths());
        } else if (request.getProjectPath() != null && !request.getProjectPath().isBlank()) {
            rawTokens.add(request.getProjectPath());
        }
        List<String> resolved = com.huawei.hisi.v8.V8Identity.resolveTokens(rawTokens);
        String normalizedProjectPath = resolved.isEmpty() ? "" : resolved.get(0);
        List<String> normalizedProjectPaths = resolved.isEmpty() ? null : resolved;

        log.info("收到 v2 搜索请求: query={}, projectPath={}, projectPaths={}, language={}, limit={}, graphDepth={}",
                request.getQuery(), normalizedProjectPath, normalizedProjectPaths, request.getLanguage(),
                request.getLimit(), request.getGraphDepth());

        if (request.getQuery() == null || request.getQuery().trim().length() < MIN_QUERY_LENGTH) {
            return buildErrorResponse(SearchErrorCode.QUERY_TOO_SHORT);
        }

        try {
            List<String> paths = normalizedProjectPaths != null && !normalizedProjectPaths.isEmpty()
                    ? normalizedProjectPaths
                    : normalizedProjectPath != null && !normalizedProjectPath.isBlank()
                            ? List.of(normalizedProjectPath)
                            : List.of();

            // 绑定范围展开：给定任一目录，展开为「自身 + 绑定对中的对侧目录」
            List<String> expandedPaths = expandBindingScope(paths);

            // 最终轮 #15（2026-12-20）：默认不把测试方法混进结果（src/test/ 下）；要看测试代码时显式传 includeTests=true。
            // 过滤会减少条数，所以先多取一倍再裁回 limit
            boolean includeTests = Boolean.TRUE.equals(request.getIncludeTests());
            int limit = request.getLimit() != null && request.getLimit() > 0 ? request.getLimit() : 10;
            int fetchLimit = includeTests ? limit : Math.min(limit * 2, 200);

            // 前端节点语义检索和后端的多路召回互不依赖：一起发出去（2026-12-21；以前排在后面串行跑）
            java.util.concurrent.Future<List<SearchResultItem>> frontendSearch = java.util.concurrent.CompletableFuture.completedFuture(List.of());
            if (expandedPaths != null && !expandedPaths.isEmpty()) {
                frontendSearch = com.huawei.hisi.neo4j.service.SearchChannelPool.submit(() -> frontendNodeSearchService.search(
                        request.getQuery(), expandedPaths, request.getLimit() != null ? request.getLimit() : 10));
            }

            SearchResult result = multiQueryHybridSearchService.multiQuerySearch(
                    request.getQuery(),
                    normalizedProjectPath,
                    expandedPaths,
                    request.getLanguage(),
                    fetchLimit,
                    request.getGraphDepth()
                );
            if (result == null) {
                // 服务层没给出结果（异常被它自己吞了）：按「没有命中」返回，不让页面拿到 500
                result = SearchResult.builder().query(request.getQuery()).results(List.of()).items(List.of())
                        .totalCount(0).costTimeMs(0L).build();
            }
            result = withoutTestMethods(result, includeTests, limit);

            // 前端节点语义检索：合并前端节点命中（nodeType 区分）
            List<SearchResultItem> frontendItems;
            try {
                frontendItems = frontendSearch.get();
            } catch (java.util.concurrent.ExecutionException e) {
                // 和以前一样：前端检索自己抛出来的错照旧往外抛，由下面的分支转成错误响应
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new IllegalStateException(cause);
            }
            if (!frontendItems.isEmpty()) {
                List<SearchResultItem> merged = new ArrayList<>(result.getItems());
                merged.addAll(frontendItems);
                result.setItems(merged);
                result.setTotalCount(merged.size());
            }

            log.info("v2 搜索完成: totalCount={}, subQueries={}, costTimeMs={}, frontendHits={}",
                    result.getTotalCount(),
                    result.getSubQueries() != null ? result.getSubQueries().size() : 0,
                    result.getCostTimeMs(),
                    frontendItems.size());

            return ResponseEntity.ok(ApiResponse.success(result));

        } catch (SearchException e) {
            log.warn("v2 搜索异常: errorCode={}, message={}", e.getErrorCode(), e.getMessage());
            return buildErrorResponse(e.getErrorCode());

        } catch (IllegalArgumentException e) {
            log.warn("v2 搜索请求参数无效: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(ApiResponse.error(400, e.getMessage()));

        } catch (Exception e) {
            log.error("v2 搜索失败: {}", e.getMessage(), e);
            return buildErrorResponse(SearchErrorCode.UNKNOWN_ERROR);
        }
    }

    /**
     * 向量索引诊断接口
     * 用于排查向量搜索不返回结果的问题
     */
    @GetMapping("/diagnose/{projectPath}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> diagnose(
            @PathVariable String projectPath,
            @RequestParam(required = false) String testQuery) {
        // v8：token → 作用域键（repo_id），path 模式保持物理路径
        projectPath = PathUtils.normalize(com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath));
        try {
            Map<String, Object> diagnosis = new HashMap<>();

            // 1. 基本统计
            long totalMethods = methodNodeRepository.countByProjectPath(projectPath);
            long withDescriptionEmbedding = methodNodeRepository.countByProjectPathWithDescriptionEmbedding(projectPath);
            long withCodeEmbedding = methodNodeRepository.countWithCodeEmbedding(projectPath);
            diagnosis.put("totalMethods", totalMethods);
            diagnosis.put("withDescriptionEmbedding", withDescriptionEmbedding);
            diagnosis.put("withCodeEmbedding", withCodeEmbedding);

            // 2. 向量维度检查
            List<Map<String, Object>> dimensions = methodNodeRepository.diagnosticCheckVectorDimensions(projectPath);
            // Unwrap nested "info" map projection for API response
            List<Map<String, Object>> unwrappedDimensions = dimensions.stream()
                    .map(dim -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> info = dim.get("info") instanceof Map ? (Map<String, Object>) dim.get("info") : dim;
                        return info;
                    })
                    .toList();
            diagnosis.put("vectorDimensions", unwrappedDimensions);

            // 3. 索引配置检查
            List<Map<String, Object>> indexes = methodNodeRepository.diagnosticCheckVectorIndexes();
            List<Map<String, Object>> unwrappedIndexes = indexes.stream()
                    .map(idx -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> info = idx.get("info") instanceof Map ? (Map<String, Object>) idx.get("info") : idx;
                        return info;
                    })
                    .toList();
            diagnosis.put("vectorIndexes", unwrappedIndexes);

            // 4. 如果有测试查询，进行查询测试
            if (testQuery != null && !testQuery.isBlank() && withDescriptionEmbedding > 0) {
                // 生成查询向量
                float[] embedding = embeddingService.generateEmbedding(testQuery);
                List<Double> embeddingList = new ArrayList<>(embedding.length);
                for (float v : embedding) {
                    embeddingList.add((double) v);
                }
                diagnosis.put("queryEmbeddingDimension", embedding.length);

                // 直接相似度搜索（不使用索引）
                List<Map<String, Object>> directResults = methodNodeRepository.diagnosticDirectSimilaritySearch(
                        projectPath, embeddingList, 0.0, 10);
                List<Map<String, Object>> unwrappedDirectResults = directResults.stream()
                        .map(row -> {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> info = row.get("info") instanceof Map ? (Map<String, Object>) row.get("info") : row;
                            return info;
                        })
                        .toList();
                diagnosis.put("directSearchResults", unwrappedDirectResults);

                // 索引搜索（不带阈值）
                List<Map<String, Object>> indexResults = methodNodeRepository.diagnosticTopScoresByDescription(
                        projectPath, embeddingList, 10);
                List<Map<String, Object>> unwrappedIndexResults = indexResults.stream()
                        .map(row -> {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> info = row.get("info") instanceof Map ? (Map<String, Object>) row.get("info") : row;
                            return info;
                        })
                        .toList();
                diagnosis.put("indexSearchResults", unwrappedIndexResults);
            }

            return ResponseEntity.ok(ApiResponse.success(diagnosis));
        } catch (Exception e) {
            log.error("诊断失败: {}", e.getMessage(), e);
            return ResponseEntity.status(500)
                    .body(ApiResponse.error(500, "诊断失败: " + e.getMessage()));
        }
    }

    /**
     * 搜索请求DTO
     */
    public static class SearchRequest {

        /**
         * 查询文本
         */
        @NotBlank(message = "查询不能为空")
        private String query;

        /**
         * 项目路径
         */
        @NotBlank(message = "项目路径不能为空")
        private String projectPath;

        /**
         * 可选: 返回结果数量限制
         */
        private Integer limit;

        /**
         * 可选: 图遍历深度
         */
        private Integer graphDepth;

        /**
         * 可选: 项目路径列表（多项目跨服务检索）
         * 为空时退化为按 projectPath 单项目检索。
         */
        private List<String> projectPaths;

        /**
         * 可选: 语言过滤（"java" / "python"）
         * 为空时不做语言过滤；旧节点 language=null 会被视为 java 兼容。
         */
        private String language;

        /**
         * 可选: 显式检索类型（METHOD/CLASS/SQL/ENTRY/ALL）
         * 为空时回退到 QueryTypeDetector 自动检测（向后兼容）。
         */
        private String searchType;

        /**
         * 可选: 要不要把测试代码（src/test/ 下的方法）也放进结果；默认不放（最终轮 #15）
         */
        private Boolean includeTests;

        public Boolean getIncludeTests() {
            return includeTests;
        }

        public void setIncludeTests(Boolean includeTests) {
            this.includeTests = includeTests;
        }

        public String getQuery() {
            return query;
        }

        public void setQuery(String query) {
            this.query = query;
        }

        public String getProjectPath() {
            return projectPath;
        }

        public void setProjectPath(String projectPath) {
            this.projectPath = projectPath;
        }

        public Integer getLimit() {
            return limit;
        }

        public void setLimit(Integer limit) {
            this.limit = limit;
        }

        public Integer getGraphDepth() {
            return graphDepth;
        }

        public void setGraphDepth(Integer graphDepth) {
            this.graphDepth = graphDepth;
        }

        public List<String> getProjectPaths() {
            return projectPaths;
        }

        public void setProjectPaths(List<String> projectPaths) {
            this.projectPaths = projectPaths;
        }

        public String getLanguage() {
            return language;
        }

        public void setLanguage(String language) {
            this.language = language;
        }

        public String getSearchType() {
            return searchType;
        }

        public void setSearchType(String searchType) {
            this.searchType = searchType;
        }
    }
}
