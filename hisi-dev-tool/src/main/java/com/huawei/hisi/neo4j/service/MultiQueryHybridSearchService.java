package com.huawei.hisi.neo4j.service;

import com.huawei.hisi.neo4j.config.RerankProperties;
import com.huawei.hisi.neo4j.config.SearchIntentProperties;
import com.huawei.hisi.neo4j.model.*;
import com.huawei.hisi.ram.nodes.impact.QueryDecomposer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
public class MultiQueryHybridSearchService {

    private static final Logger log = LoggerFactory.getLogger(MultiQueryHybridSearchService.class);
    private static final int DEFAULT_LIMIT = 10;

    private final HybridSearchService hybridSearchService;
    private final QueryDecomposer queryDecomposer;
    private final SearchIntentProperties intentProperties;
    private final RerankProperties rerankProperties;
    private final RerankService rerankService;

    public MultiQueryHybridSearchService(
            HybridSearchService hybridSearchService,
            @Autowired(required = false) QueryDecomposer queryDecomposer,
            SearchIntentProperties intentProperties,
            RerankProperties rerankProperties,
            RerankService rerankService) {
        this.hybridSearchService = hybridSearchService;
        this.queryDecomposer = queryDecomposer;
        this.intentProperties = intentProperties;
        this.rerankProperties = rerankProperties;
        this.rerankService = rerankService;
    }

    /**
     * 多路召回 + 加权意图感知 RRF 融合搜索。
     * 将查询分词为多个带意图类型的子查询，分别搜索后通过加权 RRF 聚合排序。
     * 当 QueryDecomposer 不可用或只有1个子查询时，退化为单次搜索。
     */
    public SearchResult multiQuerySearch(String query, String projectPath,
                                          List<String> projectPaths, String language,
                                          Integer limit, Integer graphDepth) {
        int effectiveLimit = limit != null ? limit : DEFAULT_LIMIT;

        // 原查询那一路不依赖分词结果，先发出去；分词（要调模型，几秒）和它并行
        long decomposeStart = System.currentTimeMillis();
        java.util.concurrent.Future<SearchResult> primarySearch = SearchChannelPool.submit(() ->
                hybridSearchService.hybridSearch(query, projectPath, projectPaths, language, effectiveLimit, 0));
        List<SubQuery> subQueries = decomposeQuery(query);
        if (subQueries.size() <= 1) {
            log.debug("Single query path (decomposer unavailable or single sub-query): {}", query);
            primarySearch.cancel(true);
            SearchResult result = hybridSearchService.hybridSearch(
                    query, projectPath, projectPaths, language, effectiveLimit, graphDepth);
            result.setSubQueries(List.of(query));
            return result;
        }

        log.info("Multi-query intent-aware search: {} sub-queries from original '{}'", subQueries.size(), query);

        // 原查询自己先走一路（最终轮 #15）：用户原话召回的结果才算「原始命中」，只被模型拆出的检索词召回的
        // 排在后面、标成「扩展命中」。以前原查询不是一路，模型拆出的词（哪怕是项目里没有的概念）召回来的结果
        // 和原查询召回的一样重，「会议室预订」的第一名是 RoomService.create
        List<Channel> channels = new ArrayList<>();
        channels.add(Channel.primary(query));
        // 展开低置信度双通道冗余
        channels.addAll(expandDualChannels(subQueries));

        // 多路召回：每个子查询只做纯向量+关键词检索（graphDepth=0），不做图扩展。
        // 2026-12-21：几路并行发出去（以前是串行，9 路要 6 秒），哪一路失败照旧跳过；融合仍按通道原来的顺序。
        // 同一条检索词只发一次：低置信度子查询的专用通道和 GENERAL 兜底通道发的是同一个请求、拿回同一份结果，
        // 以前串行发两遍，融合时两路各算各的权重——现在两路共用这一份，权重照旧各算各的
        long totalStart = System.currentTimeMillis();
        Map<String, java.util.concurrent.Future<SearchResult>> byQuery = new LinkedHashMap<>();
        byQuery.put(query, primarySearch);
        for (Channel channel : channels.subList(1, channels.size())) {
            byQuery.computeIfAbsent(channel.subQuery().query(), q -> SearchChannelPool.submit(() ->
                    hybridSearchService.hybridSearch(q, projectPath, projectPaths, language, effectiveLimit, 0)));
        }
        List<SearchResult> allResults = new ArrayList<>();
        List<Channel> effectiveChannels = new ArrayList<>();
        for (Channel channel : channels) {
            try {
                allResults.add(byQuery.get(channel.subQuery().query()).get());
                effectiveChannels.add(channel);
            } catch (java.util.concurrent.ExecutionException e) {
                log.warn("Sub-query '{}' failed: {}", channel.subQuery().query(),
                        e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Sub-query '{}' interrupted", channel.subQuery().query());
            }
        }
        long recallCostMs = System.currentTimeMillis() - totalStart;

        if (allResults.isEmpty()) {
            log.warn("All sub-queries failed, falling back to single query");
            SearchResult result = hybridSearchService.hybridSearch(
                    query, projectPath, projectPaths, language, effectiveLimit, 0);
            result.setSubQueries(subQueries.stream().map(SubQuery::query).collect(Collectors.toList()));
            return result;
        }

        // 加权意图感知 RRF 融合
        Map<String, Double> rrfScores = new LinkedHashMap<>();
        Map<String, MethodNode> nodeMap = new LinkedHashMap<>();
        Map<String, SearchResultItem> itemMap = new LinkedHashMap<>();
        Map<String, List<String>> matchedQueriesMap = new LinkedHashMap<>();
        Map<String, List<IntentType>> intentTypesMap = new LinkedHashMap<>();
        // Track max effective weight per node for normalization
        Map<String, Double> maxEffWeightMap = new LinkedHashMap<>();
        // 原查询那一路召回到的节点：其余的都是「扩展命中」（只被模型拆出的检索词召回）。
        // 原查询那一路没搜成（异常）时不做这个区分，免得整批结果都被标成扩展命中
        boolean originalSearched = effectiveChannels.stream().anyMatch(Channel::primary);
        Set<String> originalHits = new HashSet<>();

        int rrfK = intentProperties.getRrfK();

        for (int qi = 0; qi < allResults.size(); qi++) {
            Channel channel = effectiveChannels.get(qi);
            SubQuery sq = channel.subQuery();
            double wEff = intentProperties.effectiveWeight(sq.intentType());
            // 原查询的召回权重更高
            if (channel.primary()) {
                wEff *= intentProperties.getPrimaryQueryBoost();
            }
            // 兜底通道的权重打折：只靠它命中的结果排在原查询命中的后面（最终轮 #15）
            if (channel.fallback()) {
                wEff *= intentProperties.getExpandedHitFactor();
            }

            SearchResult sr = allResults.get(qi);

            // 必选词过滤（专用通道）
            List<MethodNode> results = sr.getResults();
            if (results != null && intentProperties.isRequiredWordFilterEnabled()
                    && sq.intentType() != IntentType.GENERAL && sq.intentType() != IntentType.KEYWORD_SUPPLEMENT) {
                List<String> requiredWords = hybridSearchService.extractCoreNouns(sq.query());
                if (!requiredWords.isEmpty()) {
                    results = results.stream()
                            .filter(node -> hybridSearchService.matchesAnyRequiredWord(node, requiredWords))
                            .collect(Collectors.toList());
                    if (results.size() != sr.getResults().size()) {
                        log.debug("[REQUIRED-WORD-FILTER] Sub-query '{}' filtered {}/{} results, required words={}",
                                sq.query(), sr.getResults().size() - results.size(),
                                sr.getResults().size(), requiredWords);
                    }
                }
            }

            // RRF 融合（加权）
            if (results != null) {
                for (int rank = 0; rank < results.size(); rank++) {
                    MethodNode node = results.get(rank);
                    String nodeId = node.getNodeId();
                    if (nodeId == null) continue;

                    // w_eff × 1/(K + rank)
                    double contribution = wEff / (rrfK + rank + 1);
                    rrfScores.merge(nodeId, contribution, Double::sum);
                    nodeMap.putIfAbsent(nodeId, node);
                    if (channel.primary()) {
                        originalHits.add(nodeId);
                    }
                    matchedQueriesMap.computeIfAbsent(nodeId, k -> new ArrayList<>()).add(sq.query());
                    intentTypesMap.computeIfAbsent(nodeId, k -> new ArrayList<>()).add(sq.intentType());
                    maxEffWeightMap.merge(nodeId, wEff, Double::max);
                }
            }

            // 融合 items (SearchResultItem)
            List<SearchResultItem> items = sr.getItems();
            if (items != null) {
                for (SearchResultItem item : items) {
                    if (item.getNodeId() != null) {
                        itemMap.putIfAbsent(item.getNodeId(), item);
                    }
                }
            }
        }

        // Post-filter 注解加分
        applyAnnotationBonus(rrfScores, nodeMap, intentTypesMap);

        // 多路命中归一化：cap = max(w_eff) × maxMultiHitRatio
        normalizeMultiHitScores(rrfScores, maxEffWeightMap);

        // Callee 权重传播
        applyCalleePropagation(rrfScores, nodeMap);

        // 只被模型拆出的检索词召回、原查询自己没召回的：分数打折，排在原始命中后面（最终轮 #15）
        if (originalSearched) {
            double factor = intentProperties.getExpandedHitFactor();
            rrfScores.replaceAll((nodeId, score) -> originalHits.contains(nodeId) ? score : score * factor);
        }

        // 排序：原查询召回的在前、扩展命中在后，两组内部按 RRF 得分降序。
        // 只按分数排不够：扩展命中被很多路拆出的词同时命中时，打了折仍可能越过只被原查询召回一条的结果（真机上出现过）
        List<Map.Entry<String, Double>> sorted = rrfScores.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Double>>comparingInt(e -> originalSearched && !originalHits.contains(e.getKey()) ? 1 : 0)
                        .thenComparing(Map.Entry.<String, Double>comparingByValue().reversed()))
                .collect(Collectors.toList());

        List<MethodNode> fusedResults = sorted.stream()
                .map(e -> nodeMap.get(e.getKey()))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        List<SearchResultItem> fusedItems = sorted.stream()
                .map(e -> {
                    SearchResultItem item = itemMap.get(e.getKey());
                    if (item != null) {
                        item.setSimilarityScore(e.getValue());
                        item.setMatchedSubQueries(matchedQueriesMap.getOrDefault(e.getKey(), Collections.emptyList()));
                        item.setIntentTypes(intentTypesMap.getOrDefault(e.getKey(), Collections.emptyList()));
                        item.setExpandedOnly(originalSearched && !originalHits.contains(e.getKey()));
                    }
                    return item;
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        Map<String, Double> finalRrfScores = sorted.stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue,
                        (a, b) -> a,
                        LinkedHashMap::new));

        // rerank 精排（仅主路径，开关默认关）：按 rerank 分重排，similarityScore 更新为 rerank 分，
        // rrfScores 保持 RRF 原值（D4 决策）
        if (rerankProperties.isEnabled() && !fusedResults.isEmpty()) {
            Map<String, Double> rerankScores = rerankService.rerank(query, fusedResults);
            if (!rerankScores.isEmpty()) {
                applyRerankOrder(fusedResults, fusedItems, rerankScores);
            }
        }

        long totalCostMs = System.currentTimeMillis() - totalStart;

        // 从第一个成功的结果中取 intent / queryType / searchTips / suggestions
        SearchResult first = allResults.get(0);

        List<String> subQueryStrings = subQueries.stream()
                .map(SubQuery::query)
                .collect(Collectors.toList());

        log.info("[Intent-Aware-RRF] original query + {} sub-queries ({} fallback channels) → {} unique nodes, "
                + "{} expanded-only, top-3 scores: {}, decompose={}ms, recall={}ms, total={}ms",
                subQueries.size(), channels.stream().filter(Channel::fallback).count(), fusedResults.size(),
                fusedItems.stream().filter(i -> Boolean.TRUE.equals(i.getExpandedOnly())).count(),
                sorted.stream().limit(3)
                        .map(e -> String.format("%.4f", e.getValue()))
                        .collect(Collectors.joining(", ")),
                totalStart - decomposeStart, recallCostMs, totalCostMs);

        return SearchResult.builder()
                .query(query)
                .intent(first.getIntent())
                .queryType(first.getQueryType())
                .results(fusedResults)
                .items(fusedItems)
                .totalCount(fusedResults.size())
                .costTimeMs(totalCostMs)
                .searchTips(first.getSearchTips())
                .suggestions(first.getSuggestions())
                .subQueries(subQueryStrings)
                .rrfScores(finalRrfScores)
                .build();
    }

    /**
     * 展开低置信度双通道冗余：confidence < threshold 的非 GENERAL 子查询
     * 同时走 GENERAL 通道作为兜底。
     */
    private List<Channel> expandDualChannels(List<SubQuery> subQueries) {
        List<Channel> expanded = new ArrayList<>();
        double threshold = intentProperties.getDualChannelThreshold();

        for (SubQuery sq : subQueries) {
            expanded.add(new Channel(sq, false));
            if (sq.needsDualChannel()) {
                SubQuery generalFallback = new SubQuery(sq.query(), IntentType.GENERAL, 1.0);
                expanded.add(new Channel(generalFallback, true));
                log.debug("[DUAL-CHANNEL] Low confidence ({}) for '{}' (type={}), adding GENERAL fallback",
                        String.format("%.2f", sq.confidence()), sq.query(), sq.intentType());
            }
        }
        return expanded;
    }

    /**
     * 一路召回：原查询自己（primary）、拆出来的子查询本身，或者低置信度时为它加的那一路 GENERAL 兜底通道。
     * primary = 用户原话那一路，它召回的才算原始命中；fallback = 兜底通道，权重打折。
     */
    private record Channel(SubQuery subQuery, boolean fallback, boolean primary) {
        Channel(SubQuery subQuery, boolean fallback) {
            this(subQuery, fallback, false);
        }

        static Channel primary(String query) {
            return new Channel(SubQuery.general(query), false, true);
        }
    }

    /**
     * Post-filter 注解加分：对 SCHEDULE/LISTENER 等专用意图类型的子查询结果，
     * 如果方法节点包含关联注解（如 @Scheduled），给予额外加分。
     * 只做加分不排除，避免丢失精准向量结果。
     */
    private void applyAnnotationBonus(Map<String, Double> rrfScores,
                                       Map<String, MethodNode> nodeMap,
                                       Map<String, List<IntentType>> intentTypesMap) {
        double bonusScore = intentProperties.getAnnotationBonusScore();
        if (bonusScore <= 0) return;

        // 收集所有需要注解检查的 intentType
        Set<IntentType> typesNeedingAnnotation = Arrays.stream(IntentType.values())
                .filter(t -> t.associatedAnnotations().length > 0)
                .collect(Collectors.toSet());

        // 收集需要检查的 nodeId（只检查命中了专用意图类型的节点）
        Set<String> nodesToCheck = new HashSet<>();
        for (Map.Entry<String, List<IntentType>> entry : intentTypesMap.entrySet()) {
            for (IntentType it : entry.getValue()) {
                if (typesNeedingAnnotation.contains(it)) {
                    nodesToCheck.add(entry.getKey());
                    break;
                }
            }
        }

        if (nodesToCheck.isEmpty()) return;

        List<String> nodeList = new ArrayList<>(nodesToCheck);

        for (IntentType intentType : typesNeedingAnnotation) {
            String[] annotations = intentType.associatedAnnotations();
            try {
                Map<String, Set<String>> matched = hybridSearchService.batchCheckAnnotations(nodeList, annotations);
                for (Map.Entry<String, Set<String>> match : matched.entrySet()) {
                    String nodeId = match.getKey();
                    if (!match.getValue().isEmpty()) {
                        rrfScores.merge(nodeId, bonusScore, Double::sum);
                        log.debug("[POST-FILTER-BOOST] Node {} matched annotations {} for {}, bonus={}",
                                nodeId, match.getValue(), intentType, bonusScore);
                    }
                }
            } catch (Exception e) {
                log.debug("[POST-FILTER-BOOST] annotation check failed for {}: {}", intentType, e.getMessage());
            }
        }
    }

    /**
     * 多路命中归一化：限制单一节点的总 RRF 得分不超过
     * max(w_eff) × maxMultiHitRatio，防止弱相关多路堆叠超越精准单路命中。
     */
    private void normalizeMultiHitScores(Map<String, Double> rrfScores,
                                          Map<String, Double> maxEffWeightMap) {
        double ratio = intentProperties.getMaxMultiHitRatio();
        if (ratio <= 0) return; // 0 or negative means no normalization

        for (Map.Entry<String, Double> entry : rrfScores.entrySet()) {
            String nodeId = entry.getKey();
            Double maxW = maxEffWeightMap.get(nodeId);
            if (maxW == null) continue;
            double cap = maxW * ratio;
            if (entry.getValue() > cap) {
                log.debug("[MULTI-HIT-NORM] Node {} capped: {} → {} (maxW={}, ratio={})",
                        nodeId, String.format("%.4f", entry.getValue()),
                        String.format("%.4f", cap), String.format("%.2f", maxW), ratio);
                entry.setValue(cap);
            }
        }
    }

    /**
     * Callee 权重传播：高权入口方法的 callee 继承部分权重。
     * 例如 @Scheduled 方法权重高，其调用的 syncReqStatus 方法应继承部分权重。
     */
    private void applyCalleePropagation(Map<String, Double> rrfScores,
                                         Map<String, MethodNode> nodeMap) {
        double propagationRatio = intentProperties.getCalleePropagationRatio();
        if (propagationRatio <= 0) return;

        // 只对高权节点做传播（w_eff > 1.0 的节点）
        List<String> highWeightNodes = rrfScores.entrySet().stream()
                .filter(e -> e.getValue() > 1.0 / (intentProperties.getRrfK() + 1)) // 非最低分
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(20) // 限制传播源数量，避免过度传播
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        if (highWeightNodes.isEmpty()) return;

        try {
            Map<String, List<String>> calleesMap = hybridSearchService.get1HopCallees(highWeightNodes);
            Map<String, Double> propagatedScores = new HashMap<>();

            for (Map.Entry<String, List<String>> entry : calleesMap.entrySet()) {
                String sourceNodeId = entry.getKey();
                Double sourceScore = rrfScores.get(sourceNodeId);
                if (sourceScore == null || sourceScore <= 0) continue;

                double propagationAmount = sourceScore * propagationRatio;
                for (String calleeId : entry.getValue()) {
                    propagatedScores.merge(calleeId, propagationAmount, Double::sum);
                }
            }

            // 应用传播分数
            for (Map.Entry<String, Double> entry : propagatedScores.entrySet()) {
                String calleeId = entry.getKey();
                rrfScores.merge(calleeId, entry.getValue(), Double::sum);
                // 如果 callee 不在 nodeMap 中，从 repository 加载
                if (!nodeMap.containsKey(calleeId)) {
                    // 跳过，callee 可能不在当前搜索范围内
                    // nodeMap 中没有的话，最终排序会过滤掉
                }
            }

            if (!propagatedScores.isEmpty()) {
                log.debug("[CALLEE-PROP] Propagated weights to {} callee nodes from {} source nodes",
                        propagatedScores.size(), highWeightNodes.size());
            }
        } catch (Exception e) {
            log.debug("[CALLEE-PROP] Failed: {}", e.getMessage());
        }
    }

    /**
     * 按 rerank 分重排候选（仅主路径）。
     * 顺序与 similarityScore 跟 rerank 走；rrfScores 保持 RRF 原值（由调用方持有）。
     */
    private void applyRerankOrder(List<MethodNode> fusedResults,
                                  List<SearchResultItem> fusedItems,
                                  Map<String, Double> rerankScores) {
        // nodeId → item 映射，用于同步重排 items 并写回 rerank 分
        Map<String, SearchResultItem> itemByNodeId = new HashMap<>();
        for (SearchResultItem item : fusedItems) {
            if (item != null && item.getNodeId() != null) {
                itemByNodeId.put(item.getNodeId(), item);
            }
        }

        // 按 rerank 分降序重排 fusedResults；rerank 缺失的节点保持原相对顺序排后
        fusedResults.sort(Comparator.comparingDouble(
                (MethodNode n) -> rerankScores.getOrDefault(n.getNodeId(), Double.NEGATIVE_INFINITY)).reversed());

        // 同步重建 fusedItems，写回 rerank 分；缺失 rerank 分的节点写回 0.0，
        // 保证「排序靠后」与「分数低」一致（避免部分响应时分数/顺序错位）
        fusedItems.clear();
        for (MethodNode node : fusedResults) {
            SearchResultItem item = itemByNodeId.get(node.getNodeId());
            if (item != null) {
                item.setSimilarityScore(rerankScores.getOrDefault(node.getNodeId(), 0.0));
                fusedItems.add(item);
            }
        }
    }

    private List<SubQuery> decomposeQuery(String query) {
        if (queryDecomposer == null) {
            return List.of(SubQuery.general(query));
        }
        try {
            List<SubQuery> subQueries = queryDecomposer.decompose(query);
            return subQueries.isEmpty() ? List.of(SubQuery.general(query)) : subQueries;
        } catch (Exception e) {
            log.warn("Query decomposition failed, using original query: {}", e.getMessage());
            return List.of(SubQuery.general(query));
        }
    }
}
