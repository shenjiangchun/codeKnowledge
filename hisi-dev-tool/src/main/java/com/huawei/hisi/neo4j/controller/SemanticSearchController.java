package com.huawei.hisi.neo4j.controller;

import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.SearchResult;
import com.huawei.hisi.neo4j.model.SearchResultItem;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.service.FrontendNodeSearchService;
import com.huawei.hisi.neo4j.service.MultiQueryHybridSearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.huawei.hisi.v8.V8Identity;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 语义搜索控制器
 * 提供前端 SemanticSearchView 所需的 API 端点
 *
 * 端点列表:
 * - POST /api/search/semantic/v2 - 语义搜索（多路召回 + RRF 融合）
 * - GET  /api/search/history   - 搜索历史
 * - GET  /api/search/node/{id} - 获取代码节点详情
 * - GET  /api/search/node/{id}/relations - 获取节点关系
 * - GET  /api/search/suggestions - 搜索建议
 */
@RestController
@RequestMapping("/api/search")
public class SemanticSearchController {

    private static final Logger log = LoggerFactory.getLogger(SemanticSearchController.class);

    private final MultiQueryHybridSearchService multiQueryHybridSearchService;
    private final Neo4jMethodNodeRepository methodNodeRepository;
    private final FrontendNodeSearchService frontendNodeSearchService;
    private final com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader frontendBackendFactReader;

    /**
     * 内存中的搜索历史（按项目路径分组）
     * 最多保留每个项目最近20条
     */
    private final ConcurrentHashMap<String, LinkedList<String>> searchHistoryMap = new ConcurrentHashMap<>();
    private static final int MAX_HISTORY_PER_PROJECT = 20;

    public SemanticSearchController(
            MultiQueryHybridSearchService multiQueryHybridSearchService,
            Neo4jMethodNodeRepository methodNodeRepository,
            FrontendNodeSearchService frontendNodeSearchService,
            com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader frontendBackendFactReader) {
        this.multiQueryHybridSearchService = multiQueryHybridSearchService;
        this.methodNodeRepository = methodNodeRepository;
        this.frontendNodeSearchService = frontendNodeSearchService;
        this.frontendBackendFactReader = frontendBackendFactReader;
    }

    /**
     * 语义搜索 v2 — 多路召回 + RRF 融合
     * 将查询分词为多个子查询，分别搜索后通过 RRF 聚合排序。
     * 返回额外包含 subQueries 和 rrfScores 字段。
     */
    @PostMapping("/semantic/v2")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> semanticSearchV2(@RequestBody Map<String, Object> request) {
        String query = (String) request.get("query");
        String projectPath = (String) request.get("projectPath");
        List<String> projectPaths = request.get("projectPaths") != null ? (List<String>) request.get("projectPaths") : null;
        Integer limit = request.get("limit") != null ? ((Number) request.get("limit")).intValue() : 20;
        // 最终轮 #15（2026-12-20）：默认不把测试方法混进结果（src/test/ 下）；要看测试代码时显式传 includeTests=true
        boolean includeTests = Boolean.TRUE.equals(request.get("includeTests"));
        // 过滤会让条数变少：多取一倍再截到 limit，免得结果比用户要的少一截
        int fetchLimit = includeTests ? limit : Math.min(limit * 2, 200);

        // 从 filters 或顶层提取 language 参数
        String language = null;
        if (request.get("filters") instanceof Map) {
            Map<String, Object> filters = (Map<String, Object>) request.get("filters");
            if (filters.get("language") instanceof String lang && !lang.isBlank()) {
                language = lang;
            }
        }
        if (language == null && request.get("language") instanceof String lang && !lang.isBlank()) {
            language = lang;
        }

        if (query == null || query.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "查询不能为空",
                    "results", Collections.emptyList(),
                    "total", 0,
                    "queryTime", 0
            ));
        }

        // 构建搜索路径
        List<String> searchPaths = new ArrayList<>();
        if (projectPaths != null && !projectPaths.isEmpty()) {
            searchPaths.addAll(projectPaths);
        } else if (projectPath != null && !projectPath.trim().isEmpty()) {
            searchPaths.add(projectPath);
        } else {
            List<String> projects = methodNodeRepository.findDistinctProjectPaths();
            if (projects.isEmpty()) {
                return ResponseEntity.ok(Map.of(
                        "results", Collections.emptyList(),
                        "total", 0,
                        "queryTime", 0,
                        "suggestedQueries", Collections.emptyList(),
                        "subQueries", Collections.emptyList()
                ));
            }
            searchPaths.add(projects.get(0));
        }

        // v8：token（repoId / projectId / 物理路径）→ 当前模式作用域键
        searchPaths = com.huawei.hisi.v8.V8Identity.resolveTokens(searchPaths);
        // 绑定范围展开：给定任一目录，展开为「自身 + 绑定对中的对侧目录」
        List<String> expandedPaths = expandBindingScope(searchPaths);

        int graphDepth = request.get("graphDepth") != null ? ((Number) request.get("graphDepth")).intValue() : 0;
        long startTime = System.currentTimeMillis();

        try {
            // 使用多路召回+RRF服务
            SearchResult searchResult = multiQueryHybridSearchService.multiQuerySearch(
                    query, expandedPaths.get(0), expandedPaths, language, fetchLimit, graphDepth);

            // 前端节点语义检索合并（nodeType 区分）
            List<SearchResultItem> frontendItems = frontendNodeSearchService.search(query, expandedPaths, limit);
            List<SearchResultItem> mergedItems = new ArrayList<>();
            if (searchResult.getItems() != null) {
                mergedItems.addAll(searchResult.getItems());
            }
            mergedItems.addAll(frontendItems);

            // 构建 nodeId -> similarityScore 映射（此处已是 RRF 分数）
            Map<String, Double> scoreMap = new HashMap<>();
            // nodeId -> 召回项：带着它是被哪几路子查询命中的、原查询自己有没有召回它（最终轮 #15）
            Map<String, SearchResultItem> itemByNodeId = new HashMap<>();
            for (SearchResultItem item : mergedItems) {
                if (item.getNodeId() != null) {
                    if (item.getSimilarityScore() != null) {
                        scoreMap.put(item.getNodeId(), item.getSimilarityScore());
                    }
                    itemByNodeId.putIfAbsent(item.getNodeId(), item);
                }
            }

            List<Map<String, Object>> formattedResults = searchResult.getResults().stream()
                    .filter(node -> includeTests || !isTestSource(node.getFilePath()))
                    .limit(limit)
                    .map(node -> convertToSemanticResult(node, scoreMap.getOrDefault(node.getNodeId(), 0.0),
                            itemByNodeId.get(node.getNodeId())))
                    .collect(Collectors.toList());

            // 前端节点转为前端语义结果格式（type=component/route/apiClient）
            for (SearchResultItem item : frontendItems) {
                formattedResults.add(convertFrontendItemToSemanticResult(item));
            }

            long queryTime = System.currentTimeMillis() - startTime;
            recordSearchHistory(expandedPaths.get(0), query);

            // 构建响应（额外包含 subQueries 和 rrfScores）
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("results", formattedResults);
            response.put("total", formattedResults.size());
            response.put("queryTime", queryTime);
            response.put("suggestedQueries", searchResult.getSuggestions() != null ? searchResult.getSuggestions() : Collections.emptyList());
            response.put("subQueries", searchResult.getSubQueries() != null ? searchResult.getSubQueries() : Collections.emptyList());
            response.put("rrfScores", searchResult.getRrfScores() != null ? searchResult.getRrfScores() : Collections.emptyMap());

            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("v2 语义搜索失败: {}", e.getMessage(), e);
            long queryTime = System.currentTimeMillis() - startTime;
            return ResponseEntity.ok(Map.of(
                    "results", Collections.emptyList(),
                    "total", 0,
                    "queryTime", queryTime,
                    "suggestedQueries", Collections.emptyList(),
                    "subQueries", Collections.emptyList()
            ));
        }
    }

    /**
     * 获取搜索历史
     */
    @GetMapping("/history")
    public ResponseEntity<List<String>> getSearchHistory(
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(required = false) String projectPath) {

        // 如果未指定项目路径，合并所有项目的历史
        if (projectPath == null || projectPath.trim().isEmpty()) {
            List<String> allHistory = searchHistoryMap.values().stream()
                    .flatMap(List::stream)
                    .distinct()
                    .limit(limit)
                    .collect(Collectors.toList());
            return ResponseEntity.ok(allHistory);
        }

        List<String> historyScopes = com.huawei.hisi.v8.V8Identity.resolveTokens(List.of(projectPath));
        String historyKey = historyScopes.isEmpty() ? projectPath : historyScopes.get(0);
        LinkedList<String> history = searchHistoryMap.getOrDefault(historyKey, new LinkedList<>());
        return ResponseEntity.ok(history.stream().limit(limit).collect(Collectors.toList()));
    }

    /**
     * 获取代码节点详情
     */
    @GetMapping("/node/{nodeId}")
    public ResponseEntity<Map<String, Object>> getCodeNode(@PathVariable String nodeId) {
        return methodNodeRepository.findByNodeId(nodeId)
                .map(node -> ResponseEntity.ok(convertToSemanticResult(node)))
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * 获取代码节点的关系（调用者和被调用者）
     */
    @GetMapping("/node/{nodeId}/relations")
    public ResponseEntity<List<Map<String, Object>>> getNodeRelations(@PathVariable String nodeId) {
        List<Map<String, Object>> relations = new ArrayList<>();

        // 获取调用者
        List<MethodNode> callers = methodNodeRepository.findCallers(nodeId);
        for (MethodNode caller : callers) {
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("sourceId", caller.getNodeId());
            rel.put("targetId", nodeId);
            rel.put("type", "calls");
            rel.put("weight", 1.0);
            relations.add(rel);
        }

        // 获取被调用者
        List<MethodNode> callees = methodNodeRepository.findCallees(nodeId);
        for (MethodNode callee : callees) {
            Map<String, Object> rel = new LinkedHashMap<>();
            rel.put("sourceId", nodeId);
            rel.put("targetId", callee.getNodeId());
            rel.put("type", "calls");
            rel.put("weight", 1.0);
            relations.add(rel);
        }

        return ResponseEntity.ok(relations);
    }

    /**
     * 获取搜索建议
     * 基于搜索历史提供前缀匹配建议
     */
    @GetMapping("/suggestions")
    public ResponseEntity<List<String>> getSearchSuggestions(
            @RequestParam String query,
            @RequestParam(defaultValue = "5") int limit) {

        if (query == null || query.trim().isEmpty()) {
            return ResponseEntity.ok(Collections.emptyList());
        }

        // 从搜索历史中匹配
        List<String> suggestions = searchHistoryMap.values().stream()
                .flatMap(List::stream)
                .filter(h -> h.contains(query))
                .distinct()
                .limit(limit)
                .collect(Collectors.toList());

        return ResponseEntity.ok(suggestions);
    }

    // ==================== 私有方法 ====================

    /**
     * 范围展开：把经 CALLS_BACKEND 跨层边相连的前端项目并入搜索范围，去重合并。
     */
    private List<String> expandBindingScope(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<String> expanded = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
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
     * 将前端节点 SearchResultItem 转为前端语义结果格式（nodeType 区分）。
     */
    private Map<String, Object> convertFrontendItemToSemanticResult(SearchResultItem item) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", item.getNodeId());
        result.put("nodeId", item.getNodeId());
        result.put("type", item.getNodeType() != null ? item.getNodeType().toLowerCase() : "frontend");
        result.put("nodeType", item.getNodeType());
        result.put("name", item.getComponentName() != null ? item.getComponentName()
                : (item.getRoutePath() != null ? item.getRoutePath()
                : (item.getUrl() != null ? item.getUrl() : item.getNodeId())));
        result.put("filePath", item.getFilePath() != null ? item.getFilePath() : "");
        result.put("codeSnippet", item.getDescription() != null ? truncate(item.getDescription(), 500) : "");
        result.put("relevanceScore", item.getSimilarityScore() != null ? item.getSimilarityScore() : 0.0);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("componentName", item.getComponentName());
        metadata.put("routePath", item.getRoutePath());
        metadata.put("url", item.getUrl());
        metadata.put("nodeType", item.getNodeType());
        result.put("metadata", metadata);

        return result;
    }

    /**
     * 将 SearchResultItem（含 similarityScore）转换为前端格式
     */
    private Map<String, Object> convertFromSearchResultItem(SearchResultItem item) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", item.getNodeId());
        result.put("nodeId", item.getNodeId());
        result.put("type", "method");
        result.put("name", item.getMethodName());
        result.put("filePath", item.getFilePath() != null ? item.getFilePath() : "");
        result.put("lineNumber", item.getStartLine() != null ? item.getStartLine() : 0);
        result.put("endLineNumber", item.getEndLine() != null ? item.getEndLine() : 0);
        result.put("codeSnippet", item.getDescription() != null ?
                truncate(item.getDescription(), 500) : "");
        result.put("relevanceScore", item.getSimilarityScore() != null ? item.getSimilarityScore() : 0.0);

        // 元数据
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("className", item.getClassName());
        metadata.put("methodName", item.getMethodName());
        metadata.put("signature", item.getSignature());
        metadata.put("documentation", item.getDescription());
        result.put("metadata", metadata);

        return result;
    }

    /**
     * 将 MethodNode 转换为前端 SemanticSearchResult 格式（带分数）
     */
    private Map<String, Object> convertToSemanticResult(MethodNode node, double relevanceScore) {
        return convertToSemanticResult(node, relevanceScore, null);
    }

    /**
     * 同上，并带上召回信息（最终轮 #15）：{@code matchedSubQueries} 是哪几路子查询命中了它，
     * {@code expandedOnly} 表示原查询自己没有召回、只被模型拆出的检索词带进来——前端标成「扩展命中」并排在原查询命中之后。
     */
    private Map<String, Object> convertToSemanticResult(MethodNode node, double relevanceScore,
                                                        SearchResultItem recall) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", node.getNodeId());
        result.put("nodeId", node.getNodeId());
        result.put("type", "method");
        result.put("name", node.getMethodName());
        result.put("filePath", node.getFilePath() != null ? node.getFilePath() : "");
        result.put("lineNumber", node.getStartLine() != null ? node.getStartLine() : 0);
        result.put("endLineNumber", node.getEndLine() != null ? node.getEndLine() : 0);
        result.put("codeSnippet", node.getMethodBody() != null ?
                truncate(node.getMethodBody(), 500) : "");
        result.put("relevanceScore", relevanceScore);
        result.put("isTest", isTestSource(node.getFilePath()));
        result.put("matchedSubQueries", recall == null || recall.getMatchedSubQueries() == null
                ? Collections.emptyList() : recall.getMatchedSubQueries());
        result.put("expandedOnly", recall != null && Boolean.TRUE.equals(recall.getExpandedOnly()));

        // 元数据
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("className", node.getClassName());
        metadata.put("methodName", node.getMethodName());
        metadata.put("signature", node.getSignature());
        metadata.put("documentation", node.getDescription());
        result.put("metadata", metadata);

        return result;
    }

    /** 测试源码（{@code src/test/} 下）。路径分隔符两种写法都认。 */
    static boolean isTestSource(String filePath) {
        if (filePath == null) {
            return false;
        }
        String normalized = filePath.replace('\\', '/');
        return normalized.contains("/src/test/") || normalized.startsWith("src/test/");
    }

    /**
     * 将 MethodNode 转换为前端 SemanticSearchResult 格式（无分数，用于节点详情查询）
     */
    private Map<String, Object> convertToSemanticResult(MethodNode node) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", node.getNodeId());
        result.put("nodeId", node.getNodeId());
        result.put("type", "method");
        result.put("name", node.getMethodName());
        result.put("filePath", node.getFilePath() != null ? node.getFilePath() : "");
        result.put("lineNumber", node.getStartLine() != null ? node.getStartLine() : 0);
        result.put("endLineNumber", node.getEndLine() != null ? node.getEndLine() : 0);
        result.put("codeSnippet", node.getMethodBody() != null ?
                truncate(node.getMethodBody(), 500) : "");
        result.put("relevanceScore", 0.0);

        // 元数据
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("className", node.getClassName());
        metadata.put("methodName", node.getMethodName());
        metadata.put("signature", node.getSignature());
        metadata.put("documentation", node.getDescription());
        result.put("metadata", metadata);

        return result;
    }

    /**
     * 记录搜索历史
     */
    private void recordSearchHistory(String projectPath, String query) {
        searchHistoryMap.compute(projectPath, (key, history) -> {
            if (history == null) {
                history = new LinkedList<>();
            }
            // 去重：如果已存在则移到最前
            history.remove(query);
            history.addFirst(query);
            // 限制历史数量
            while (history.size() > MAX_HISTORY_PER_PROJECT) {
                history.removeLast();
            }
            return history;
        });
    }

    /**
     * 截断文本
     */
    private String truncate(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }
}
