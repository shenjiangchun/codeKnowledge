package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import com.huawei.hisi.agentflow.AgentLlmClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 测试范围生成：受影响入口点逐个全覆盖。
 *
 * <p>不再按入口数量切换「逐入口 / 按文根概括」两种口径——概括口径只给高层描述，不出每个入口的用例。
 * 现在统一按「服务 × URL 文根」分批，每批最多 {@code merge-analysis.test-scope.batch-size} 个入口、一次 LLM 调用，
 * 批之间并发（{@code max-concurrency}）。每批给入口编号（E1、E2…），要求模型在测试组的 {@code coveredEntries}
 * 里回写编号，代码按编号逐个对账：
 * <ol>
 *   <li>有遗漏 → 只把漏掉的入口再问一次；</li>
 *   <li>批次调用失败（超时 / 不是 JSON）→ 把这一批拆成两半重试，一直拆到单个入口；</li>
 *   <li>单个入口仍拿不到结果 → 生成一条通用冒烟用例兜底（标 {@code degraded}），不丢入口。</li>
 * </ol>
 * 所以 {@code coveredEntryCount == totalEntryCount} 恒成立；慢一点没关系，可以慢，不能不全。
 * 单批的输入输出都很小，不会撞模型的输入 / 输出上限。
 */
@Service
@Slf4j
public class TestScopeService {

    /** 每批最多多少个入口点。25 个入口的输入约 1.5k token、输出约 3k token，远在模型上限之内。 */
    private final int batchSize;
    private final int maxConcurrency;
    private final AgentLlmClient llm;

    public TestScopeService(AgentLlmClient llm,
                            @Value("${merge-analysis.test-scope.batch-size:25}") int batchSize,
                            @Value("${merge-analysis.test-scope.max-concurrency:4}") int maxConcurrency) {
        this.llm = llm;
        this.batchSize = Math.max(1, batchSize);
        this.maxConcurrency = Math.max(1, maxConcurrency);
    }

    private static final int MAX_OUTPUT_TOKENS = 8192;
    /** 提示词里最多列这么多变更文件，再多只给计数 */
    private static final int MAX_PROMPT_FILES = 60;
    private static final Pattern ENTRY_ID = Pattern.compile("^E(\\d+)$");
    /** 条目文本里出现的入口编号：前面不能紧挨字母数字（避免把 "ITEM1" 之类误当编号），后面不能紧跟数字 */
    private static final Pattern ENTRY_ID_ANYWHERE = Pattern.compile("(?<![A-Za-z0-9])E(\\d+)(?![0-9])");

    private static final String SYSTEM_PROMPT = """
            你是测试范围分析专家。根据代码变更和本批受影响的入口点，生成测试范围建议。
            硬性要求：
            1. 输入列出的每一个入口点都必须被覆盖：出现在至少一个测试组的 coveredEntries 里，一个都不能漏
            2. coveredEntries 里每一项必须是输入中给出的入口编号（E1、E2…），逐字照抄，不要改写成方法名
            3. 同一类 / 相近功能的入口点可以合并为一个测试组；不同微服务的入口点不要放进同一组
            4. 每组至少 2 条测试用例，高风险组至少 3 条；用例要具体到「调哪个接口、什么入参、验证什么」
            5. 标了「跨服务」的入口属于别的微服务：它们隔着 Feign / Dubbo / HTTP / MQ 调用了本次变更的代码，
               要按「调用方接口 + 上下游联调」的思路单独设计回归用例
            6. regressionSuggestions 只写和本批入口直接相关的补充建议，最多 5 条；不要写每一批都适用的泛泛之词
               （比如「做好认证鉴权」「确认 schema 迁移」），各批的建议最后会合并去重、按主题归并
            输出纯 JSON（不要 markdown 包装），格式:
            {
              "groups": [
                {
                  "entryPointName": "组名，如 OrderController.create",
                  "urlPattern": "/api/orders",
                  "serviceName": "order-service",
                  "riskLevel": "HIGH|MEDIUM|LOW",
                  "coveredEntries": ["E1", "E2"],
                  "coveredMethods": "create, cancel",
                  "testCases": [
                    {"description": "测试描述", "riskLevel": "HIGH|MEDIUM|LOW", "reason": "原因"}
                  ]
                }
              ],
              "regressionSuggestions": ["建议1", "建议2"]
            }
            """;

    // ─────────────────────── 入口 ───────────────────────

    public TestScopeResult generateTestScope(ImpactResult impactResult, DiffResult diffResult) {
        return generateTestScope(impactResult, diffResult, null);
    }

    /**
     * @param progress 过程消息回调（可为 null）：分批开始 / 完成时各推一条，前端显示「第 N/M 批」
     */
    public TestScopeResult generateTestScope(ImpactResult impactResult, DiffResult diffResult, Consumer<String> progress) {
        List<ImpactResult.AffectedEntryPoint> entries = dedupe(impactResult.getAffectedEntryPoints());
        int entryCount = entries.size();
        int crossServiceEntries = (int) entries.stream().filter(e -> Boolean.TRUE.equals(e.getCrossService())).count();
        log.info("[TestScope] Generating test scope for {} entry points ({} from other services)", entryCount, crossServiceEntries);
        emit(progress, String.format("测试范围：共 %d 个受影响入口点（其中 %d 个来自别的微服务）", entryCount, crossServiceEntries));

        if (entryCount == 0) {
            return buildResult(new ArrayList<>(), List.of(), 0, 0, 0, crossServiceEntries, 0);
        }
        if (!llm.isAvailable()) {
            log.warn("[TestScope] LLM not available, returning empty result");
            return buildResult(new ArrayList<>(),
                    List.of("模型不可用，未能生成测试范围 — 请人工确认 " + entryCount + " 个受影响入口点"), entryCount, 0,
                    0, crossServiceEntries, entryCount);
        }

        List<List<ImpactResult.AffectedEntryPoint>> batches = planBatches(entries);
        int batchCount = batches.size();
        emit(progress, String.format("按「服务 × URL 文根」分成 %d 批（每批最多 %d 个入口），并发生成中", batchCount, batchSize));

        AtomicInteger finished = new AtomicInteger();
        List<Future<BatchOutcome>> futures = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(maxConcurrency, batchCount));
        try {
            for (int i = 0; i < batchCount; i++) {
                final int index = i + 1;
                final List<ImpactResult.AffectedEntryPoint> batch = batches.get(i);
                futures.add(pool.submit(() -> {
                    emit(progress, String.format("测试范围生成 第 %d/%d 批：%s", index, batchCount, describe(batch)));
                    BatchOutcome outcome = runBatch(batch, impactResult, diffResult);
                    emit(progress, String.format("第 %d/%d 批完成：%d 个测试组，覆盖 %d/%d 个入口%s", index, batchCount,
                            outcome.groups().size(), outcome.coveredIds().size(), batch.size(),
                            outcome.degraded() > 0 ? "（" + outcome.degraded() + " 个按冒烟用例兜底）" : ""));
                    finished.incrementAndGet();
                    return outcome;
                }));
            }
        } finally {
            pool.shutdown();
        }

        List<TestScopeResult.TestCaseGroup> groups = new ArrayList<>();
        List<RegressionSuggestions.Suggestion> rawSuggestions = new ArrayList<>();
        Set<String> covered = new LinkedHashSet<>();
        int degraded = 0;
        try {
            while (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
                // 批次在跑，继续等（单批最长几分钟，几百个入口十来批）
            }
            for (Future<BatchOutcome> f : futures) {
                BatchOutcome o = f.get();
                groups.addAll(o.groups());
                rawSuggestions.addAll(o.suggestions());
                covered.addAll(o.coveredIds());
                degraded += o.degraded();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            futures.forEach(f -> f.cancel(true));
            throw new IllegalStateException("测试范围生成被中断");
        } catch (java.util.concurrent.ExecutionException e) {
            // runBatch 自己兜住了所有失败；走到这里说明是没预料到的错误，如实抛出
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("测试范围生成失败: " + cause.getMessage(), cause);
        }

        // 回归建议跨批去重（同一批里、不同批之间都不重复；同一条只出现一次，相近的合并成一条）
        RegressionSuggestions.Outcome deduped = RegressionSuggestions.dedupe(rawSuggestions);
        List<String> suggestions = new ArrayList<>(deduped.kept());
        // 再按主题归并：各批是并发生成的，同一件事会在不同批里换着说法出现，文本相似度合并不了，交给模型归并一次。
        // 失败就保留去重后的清单；平台自己的说明（下面那条兜底提示）不送去归并
        SuggestionConsolidator.Result consolidated = new SuggestionConsolidator(llm).consolidate(suggestions);
        suggestions = new ArrayList<>(consolidated.merged());
        if (consolidated.applied()) {
            emit(progress, "回归建议" + consolidated.note());
        } else {
            log.info("[TestScope] suggestions not consolidated: {}", consolidated.note());
        }
        if (degraded > 0) {
            suggestions.add(degraded + " 个入口点模型未在测试组中覆盖，已按每入口一条冒烟用例兜底，建议人工补充");
        }
        if (!rawSuggestions.isEmpty()) {
            emit(progress, String.format("回归建议：%d 条，去重后 %d 条", rawSuggestions.size(), deduped.kept().size()));
        }
        emit(progress, String.format("测试范围生成完成：%d 批，%d 个测试组，覆盖 %d/%d 个入口", batchCount, groups.size(),
                covered.size(), entryCount));
        log.info("[TestScope] Generated {} groups in {} batches, covered {}/{} entries, degraded={}, suggestions {} -> {} -> {}",
                groups.size(), batchCount, covered.size(), entryCount, degraded, rawSuggestions.size(), deduped.kept().size(),
                consolidated.merged().size());
        return buildResult(groups, suggestions, entryCount, covered.size(), batchCount, crossServiceEntries, degraded,
                rawSuggestions.size(), deduped, consolidated);
    }

    private TestScopeResult buildResult(List<TestScopeResult.TestCaseGroup> groups, List<String> suggestions,
                                        int total, int covered, int batchCount, int crossServiceEntries, int degraded) {
        return buildResult(groups, suggestions, total, covered, batchCount, crossServiceEntries, degraded,
                suggestions.size(), null, null);
    }

    private TestScopeResult buildResult(List<TestScopeResult.TestCaseGroup> groups, List<String> suggestions,
                                        int total, int covered, int batchCount, int crossServiceEntries, int degraded,
                                        int rawSuggestionCount, RegressionSuggestions.Outcome deduped,
                                        SuggestionConsolidator.Result consolidated) {
        return TestScopeResult.builder()
                .groups(groups)
                .regressionSuggestions(new ArrayList<>(new LinkedHashSet<>(suggestions)))
                .totalEntryCount(total)
                .coveredEntryCount(covered)
                .batchCount(batchCount)
                .crossServiceEntryCount(crossServiceEntries)
                .degradedEntryCount(degraded)
                .rawSuggestionCount(rawSuggestionCount)
                .mergedSuggestionCount(deduped == null ? 0 : deduped.mergedAway())
                .droppedSuggestionCount(deduped == null ? 0
                        : deduped.droppedByEntryCap() + deduped.droppedByTotalCap())
                .suggestionTopics(consolidated == null ? List.of() : consolidated.topics())
                .suggestionsBeforeConsolidation(consolidated == null ? null : consolidated.before())
                .suggestionsConsolidated(consolidated != null && consolidated.applied())
                .suggestionConsolidationNote(consolidated == null ? null : consolidated.note())
                .build();
    }

    // ─────────────────────── 分批 ───────────────────────

    /**
     * 分批：一批不跨服务（不同微服务的入口不混在一起问），同一服务内按「URL 文根 / 入口类」排好序再按 batchSize 切，
     * 这样同一文根的入口尽量落在同一批里，批也装得满——批数只取决于入口总数，不会因为文根多而碎成很多小批。
     */
    List<List<ImpactResult.AffectedEntryPoint>> planBatches(List<ImpactResult.AffectedEntryPoint> entries) {
        Map<String, List<ImpactResult.AffectedEntryPoint>> byService = new LinkedHashMap<>();
        for (var ep : entries) {
            byService.computeIfAbsent(nz(ep.getServiceName(), "未知服务"), k -> new ArrayList<>()).add(ep);
        }
        List<List<ImpactResult.AffectedEntryPoint>> batches = new ArrayList<>();
        for (List<ImpactResult.AffectedEntryPoint> serviceEntries : byService.values()) {
            List<ImpactResult.AffectedEntryPoint> ordered = new ArrayList<>(serviceEntries);
            // 稳定排序：同一服务内按文根 / 入口类聚拢
            ordered.sort(Comparator.comparing(this::bucketKey));
            for (int i = 0; i < ordered.size(); i += batchSize) {
                batches.add(new ArrayList<>(ordered.subList(i, Math.min(i + batchSize, ordered.size()))));
            }
        }
        return batches;
    }

    private String bucketKey(ImpactResult.AffectedEntryPoint ep) {
        String service = nz(ep.getServiceName(), "未知服务");
        if (isHttp(ep)) {
            String root = extractUrlRoot(ep.getUrlPattern());
            return service + " / " + (root == null || root.isBlank() ? "HTTP_OTHER" : root);
        }
        return service + " / " + nz(ep.getEntryType(), "ENTRY") + ":" + simpleName(ep.getClassName());
    }

    private static String describe(List<ImpactResult.AffectedEntryPoint> batch) {
        String service = nz(batch.get(0).getServiceName(), "未知服务");
        return String.format("%s，%d 个入口", service, batch.size());
    }

    /**
     * 跑一批：失败就拆成两半重试，一直拆到单个入口；单个入口还失败就按冒烟用例兜底。
     * 这里的「失败」指调用本身失败（超时 / 不是 JSON）；模型答了但有遗漏由 {@link #ask} 里的对账补一轮处理。
     */
    private BatchOutcome runBatch(List<ImpactResult.AffectedEntryPoint> batch, ImpactResult impact, DiffResult diff) {
        try {
            return ask(batch, impact, diff);
        } catch (Exception e) {
            log.warn("[TestScope] Batch of {} entries failed ({}), splitting and retrying", batch.size(), e.getMessage());
            if (batch.size() == 1) {
                var ep = batch.get(0);
                return new BatchOutcome(List.of(smokeGroup(ep)), List.of(), Set.of(ep.getNodeId()), 1);
            }
            int mid = (batch.size() + 1) / 2;
            BatchOutcome left = runBatch(batch.subList(0, mid), impact, diff);
            BatchOutcome right = runBatch(batch.subList(mid, batch.size()), impact, diff);
            List<TestScopeResult.TestCaseGroup> groups = new ArrayList<>(left.groups());
            groups.addAll(right.groups());
            Set<String> covered = new LinkedHashSet<>(left.coveredIds());
            covered.addAll(right.coveredIds());
            List<RegressionSuggestions.Suggestion> suggestions = new ArrayList<>(left.suggestions());
            suggestions.addAll(right.suggestions());
            return new BatchOutcome(groups, suggestions, covered, left.degraded() + right.degraded());
        }
    }

    /** 问一次并对账：有遗漏就只把漏掉的再问一次；仍有遗漏的按冒烟用例兜底。 */
    @SuppressWarnings("unchecked")
    private BatchOutcome ask(List<ImpactResult.AffectedEntryPoint> entries, ImpactResult impact, DiffResult diff) {
        Map<String, ImpactResult.AffectedEntryPoint> byId = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) byId.put("E" + (i + 1), entries.get(i));

        Map<String, Object> first = llm.completeJson(SYSTEM_PROMPT, buildPrompt(entries, impact, diff, false), MAX_OUTPUT_TOKENS);
        Parsed p = parse(first, byId);
        List<ImpactResult.AffectedEntryPoint> missing = new ArrayList<>();
        for (var ep : entries) {
            if (!p.coveredIds().contains(ep.getNodeId())) missing.add(ep);
        }
        int llmCalls = 1;

        if (!missing.isEmpty()) {
            // 只把漏掉的再问一次：入口更少、更聚焦，模型更容易答全
            Map<String, ImpactResult.AffectedEntryPoint> missingById = new LinkedHashMap<>();
            for (int i = 0; i < missing.size(); i++) missingById.put("E" + (i + 1), missing.get(i));
            log.info("[TestScope] {}/{} entries not covered by the first answer, asking again for the missing ones",
                    missing.size(), entries.size());
            try {
                Map<String, Object> second = llm.completeJson(SYSTEM_PROMPT,
                        buildPrompt(missing, impact, diff, true), MAX_OUTPUT_TOKENS);
                Parsed q = parse(second, missingById);
                p = new Parsed(concat(p.groups(), q.groups()), concat(p.suggestions(), q.suggestions()),
                        union(p.coveredIds(), q.coveredIds()));
                llmCalls++;
            } catch (Exception e) {
                log.warn("[TestScope] Retry for {} missing entries failed: {}", missing.size(), e.getMessage());
            }
            List<TestScopeResult.TestCaseGroup> groups = new ArrayList<>(p.groups());
            // 兜底的冒烟用例同样算覆盖了这个入口，对账时不能把它漏掉
            Set<String> coveredAll = new LinkedHashSet<>(p.coveredIds());
            int degraded = 0;
            for (var ep : missing) {
                if (!coveredAll.contains(ep.getNodeId())) {
                    groups.add(smokeGroup(ep));
                    coveredAll.add(ep.getNodeId());
                    degraded++;
                }
            }
            log.info("[TestScope] Batch of {} entries: {} covered by the model, {} degraded to smoke cases ({} LLM calls)",
                    entries.size(), entries.size() - degraded, degraded, llmCalls);
            return new BatchOutcome(groups, p.suggestions(), coveredAll, degraded);
        }
        return new BatchOutcome(p.groups(), p.suggestions(), p.coveredIds(), 0);
    }

    // ─────────────────────── 提示词 ───────────────────────

    private String buildPrompt(List<ImpactResult.AffectedEntryPoint> entries, ImpactResult impact, DiffResult diff,
                               boolean onlyMissing) {
        StringBuilder sb = new StringBuilder();
        if (onlyMissing) {
            sb.append("上一轮输出遗漏了下面这些入口点，请只为它们补充测试组（同样每个入口都必须出现在 coveredEntries 里）。\n\n");
        }
        sb.append("变更概述:\n");
        sb.append(String.format("- 分支: %s → %s\n", diff.getSourceBranch(), diff.getTargetBranch()));
        sb.append(String.format("- 变更文件数: %d, 新增: %d行, 删除: %d行\n",
                diff.getTotalFiles(), diff.getTotalAdditions(), diff.getTotalDeletions()));
        sb.append(String.format("- 风险等级: %s\n", nz(impact.getRiskLevel(), "-")));
        sb.append(String.format("- 业务影响: %s%n", nz(impact.getBusinessImpactSummary(), "-")));

        sb.append(String.format("%n本批需要覆盖的受影响入口点（共 %d 个）:%n", entries.size()));
        for (int i = 0; i < entries.size(); i++) {
            var ep = entries.get(i);
            sb.append(String.format("- E%d: %s%s.%s", i + 1, serviceTag(ep), nz(ep.getClassName(), "?"), nz(ep.getMethodName(), "?")));
            if (isHttp(ep)) {
                sb.append("  [").append(nz(ep.getEntryType(), "")).append(" ").append(nz(ep.getHttpMethod(), "")).append(' ')
                        .append(nz(ep.getUrlPattern(), "")).append(']');
            } else {
                sb.append("  [").append(nz(ep.getEntryType(), "")).append(nz(ep.getEntryKey(), "")).append(']');
            }
            if (Boolean.TRUE.equals(ep.getCrossService())) sb.append("  「跨服务」");
            sb.append('\n');
        }

        sb.append("\n变更文件:\n");
        int shown = 0;
        for (DiffResult.FileDiff file : diff.getFiles()) {
            if (shown++ >= MAX_PROMPT_FILES) {
                sb.append(String.format("- ...（其余 %d 个文件略）%n", diff.getFiles().size() - MAX_PROMPT_FILES));
                break;
            }
            sb.append(String.format("- %s [%s] (+%d/-%d)\n",
                    file.getFilePath(), file.getChangeType(), file.getAdditions(), file.getDeletions()));
        }
        return sb.toString();
    }

    private static String serviceTag(ImpactResult.AffectedEntryPoint ep) {
        String service = nz(ep.getServiceName(), null);
        return service == null ? "" : "[" + service + "] ";
    }

    // ─────────────────────── 解析与对账 ───────────────────────

    private record Parsed(List<TestScopeResult.TestCaseGroup> groups, List<RegressionSuggestions.Suggestion> suggestions,
                          Set<String> coveredIds) {
    }

    private record BatchOutcome(List<TestScopeResult.TestCaseGroup> groups, List<RegressionSuggestions.Suggestion> suggestions,
                                Set<String> coveredIds, int degraded) {
    }

    @SuppressWarnings("unchecked")
    private Parsed parse(Map<String, Object> response, Map<String, ImpactResult.AffectedEntryPoint> byId) {
        List<TestScopeResult.TestCaseGroup> groups = new ArrayList<>();
        List<RegressionSuggestions.Suggestion> suggestions = new ArrayList<>();
        Set<String> covered = new LinkedHashSet<>();
        List<String> unrecognized = new ArrayList<>();
        int g = 0;
        Object groupsObj = response.get("groups");
        if (groupsObj instanceof List<?> groupsList) {
            for (Object item : groupsList) {
                if (!(item instanceof Map<?, ?> rawGroupMap)) continue;
                Map<String, Object> groupMap = (Map<String, Object>) rawGroupMap;
                g++;
                List<String> coveredEntryIds = new ArrayList<>();
                Set<String> methodNames = new LinkedHashSet<>();
                for (String token : coveredTokens(groupMap)) {
                    ImpactResult.AffectedEntryPoint hit = matchEntry(token, byId);
                    if (hit == null) {
                        unrecognized.add(token);
                        continue;
                    }
                    if (!coveredEntryIds.contains(hit.getNodeId())) {
                        coveredEntryIds.add(hit.getNodeId());
                        covered.add(hit.getNodeId());
                        if (hit.getMethodName() != null) methodNames.add(hit.getMethodName());
                    }
                }

                List<TestScopeResult.TestCase> testCases = new ArrayList<>();
                Object casesObj = groupMap.get("testCases");
                if (casesObj instanceof List<?> casesList) {
                    for (Object c : casesList) {
                        if (c instanceof Map<?, ?> rawCaseMap) {
                            Map<String, Object> caseMap = (Map<String, Object>) rawCaseMap;
                            String description = String.valueOf(caseMap.getOrDefault("description", "")).trim();
                            if (description.isEmpty()) continue;
                            testCases.add(TestScopeResult.TestCase.builder()
                                    .description(description)
                                    .riskLevel(riskLevel(caseMap.get("riskLevel"), "MEDIUM"))
                                    .reason(String.valueOf(caseMap.getOrDefault("reason", "")))
                                    .build());
                        }
                    }
                }

                var first = coveredEntryIds.isEmpty() ? null : byId.get(coveredEntryIds.get(0));
                String urlPattern = str(groupMap.get("urlPattern"));
                String urlRoot = urlPattern == null && first != null ? extractUrlRoot(first.getUrlPattern()) : extractUrlRoot(urlPattern);
                groups.add(TestScopeResult.TestCaseGroup.builder()
                        .entryPointName(orDefault(str(groupMap.get("entryPointName")), groupName(first, g)))
                        .urlPattern(urlPattern)
                        .urlRoot(urlRoot)
                        // 组所属的服务以代码事实为准：模型没填就取这组第一个入口的服务
                        .serviceName(orDefault(str(groupMap.get("serviceName")), first != null ? first.getServiceName() : null))
                        .coveredEntryCount(coveredEntryIds.size())
                        .coveredEntryIds(coveredEntryIds)
                        .coveredMethods(String.join(", ", methodNames))
                        .degraded(false)
                        .riskLevel(riskLevel(groupMap.get("riskLevel"), "MEDIUM"))
                        .testCases(testCases.isEmpty() ? List.of(smokeCase(first, g)) : testCases)
                        .build());
            }
        }
        Object suggestionsObj = response.get("regressionSuggestions");
        if (suggestionsObj instanceof List<?> sugList) {
            for (Object s : sugList) {
                String text = String.valueOf(s).trim();
                if (!text.isEmpty()) {
                    // 记下这条建议提到了本批的哪些入口：后面按「每个入口的建议数」设上限用
                    suggestions.add(RegressionSuggestions.Suggestion.of(text, mentionedEntries(text, byId)));
                }
            }
        }
        if (!unrecognized.isEmpty()) {
            // 认不出的回写不计入覆盖（留给对账补一轮）；留下样例，便于核对模型到底回的是什么格式
            log.info("[TestScope] answer maps {}/{} entries; {} covered-entry tokens could not be mapped, samples: {}",
                    covered.size(), byId.size(), unrecognized.size(), unrecognized.stream().limit(5).toList());
        }
        return new Parsed(groups, suggestions, covered);
    }

    /** 模型回写「这组覆盖了哪些入口」用的键名不固定，常见的几个都认。 */
    private static final String[] COVERED_KEYS = {"coveredEntries", "coveredEntryIds", "coveredEntryPoints", "entryIds", "entries"};

    /**
     * 一条回归建议提到了本批的哪些入口（nodeId）：入口编号（E1、E2…，「E1-E25」「E1/E2」这种写法两头的都算），
     * 或者带边界的「类.方法」。都没提到就是空集。
     */
    private static Set<String> mentionedEntries(String text, Map<String, ImpactResult.AffectedEntryPoint> byId) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = ENTRY_ID_ANYWHERE.matcher(text);
        while (m.find()) {
            ImpactResult.AffectedEntryPoint ep = byId.get("E" + m.group(1));
            if (ep != null && ep.getNodeId() != null) {
                out.add(ep.getNodeId());
            }
        }
        for (ImpactResult.AffectedEntryPoint ep : byId.values()) {
            String method = nz(ep.getMethodName(), "");
            if (method.isEmpty() || ep.getNodeId() == null) {
                continue;
            }
            String label = simpleName(ep.getClassName()) + "." + method;
            if (Pattern.compile(Pattern.quote(label) + "(?![A-Za-z0-9_])").matcher(text).find()) {
                out.add(ep.getNodeId());
            }
        }
        return out;
    }

    /** 取出这一组回写的覆盖条目：字符串原样；对象元素取它各种「编号」属性的值。 */
    @SuppressWarnings("unchecked")
    private static List<String> coveredTokens(Map<String, Object> groupMap) {
        List<String> out = new ArrayList<>();
        for (String key : COVERED_KEYS) {
            if (!(groupMap.get(key) instanceof List<?> list)) continue;
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> mm = (Map<String, Object>) m;
                    for (String k : new String[] {"id", "entryId", "entry", "e", "name"}) {
                        if (mm.get(k) != null) out.add(String.valueOf(mm.get(k)));
                    }
                    if (mm.containsKey("nodeId")) out.add(String.valueOf(mm.get("nodeId")));
                } else if (o != null) {
                    String text = String.valueOf(o);
                    // 一项里写了多个编号（"E1, E2, E3"）：按分隔符拆开
                    int idCount = 0;
                    Matcher mm = ENTRY_ID_ANYWHERE.matcher(text);
                    while (mm.find()) idCount++;
                    if (idCount > 1) {
                        for (String part : text.split("[,，;；、\\s]+")) {
                            if (!part.isBlank()) out.add(part);
                        }
                    } else {
                        out.add(text);
                    }
                }
            }
        }
        return out;
    }

    /**
     * 把模型回写的一条「覆盖条目」对应到本批的一个入口。按从稳到松的顺序：
     * nodeId / E编号 → 条目里出现的唯一 E编号 → 带边界的「类.方法」→ 「动词 路径」或路径模板。
     * 对不上（或有歧义）返回 null，不计入覆盖，留给对账补一轮——宁可多问一次，不把没覆盖的入口记成已覆盖。
     */
    private static ImpactResult.AffectedEntryPoint matchEntry(String rawToken, Map<String, ImpactResult.AffectedEntryPoint> byId) {
        String token = rawToken.trim();
        if (token.isEmpty()) return null;

        // 1) 原样就是 E编号 或 nodeId
        ImpactResult.AffectedEntryPoint byKey = byId.get(token);
        if (byKey != null) return byKey;
        Matcher exact = ENTRY_ID.matcher(token);
        if (exact.matches()) return byId.get("E" + Integer.parseInt(exact.group(1)));
        for (var ep : byId.values()) {
            if (token.equals(ep.getNodeId())) return ep;
        }

        // 2) 条目里出现的唯一 E编号（"E1 - [user-service] BatchController1.item0 …" 这种整行标签）
        Set<String> ids = new LinkedHashSet<>();
        Matcher m = ENTRY_ID_ANYWHERE.matcher(token);
        while (m.find()) ids.add("E" + m.group(1));
        if (ids.size() == 1 && byId.get(ids.iterator().next()) != null) {
            return byId.get(ids.iterator().next());
        }

        // 3) 「类.方法」带右边界（item1 不能匹配到 item10），唯一命中才算
        List<ImpactResult.AffectedEntryPoint> hits = new ArrayList<>();
        for (var ep : byId.values()) {
            String method = nz(ep.getMethodName(), "");
            if (method.isEmpty()) continue;
            Pattern p = Pattern.compile(Pattern.quote(simpleName(ep.getClassName()) + "." + method) + "(?![A-Za-z0-9_])");
            if (p.matcher(token).find()) hits.add(ep);
        }
        if (hits.size() == 1) return hits.get(0);

        // 4) HTTP：条目里写着路径模板，唯一命中才算；同一路径有多个动词时再用「动词 路径」区分
        List<ImpactResult.AffectedEntryPoint> urlHits = new ArrayList<>();
        for (var ep : byId.values()) {
            String url = ep.getUrlPattern();
            if (url != null && !url.isBlank() && token.contains(url)) urlHits.add(ep);
        }
        if (urlHits.size() == 1) return urlHits.get(0);
        if (urlHits.size() > 1) {
            String upper = token.toUpperCase(java.util.Locale.ROOT);
            List<ImpactResult.AffectedEntryPoint> verbHits = urlHits.stream()
                    .filter(ep -> ep.getHttpMethod() != null && upper.contains(ep.getHttpMethod() + " " + ep.getUrlPattern()))
                    .toList();
            if (verbHits.size() == 1) return verbHits.get(0);
        }
        return null;
    }

    /** 模型没覆盖到的入口：给一条通用冒烟用例，保证这个入口在测试范围里有一个落点。 */
    private TestScopeResult.TestCaseGroup smokeGroup(ImpactResult.AffectedEntryPoint ep) {
        List<TestScopeResult.TestCase> cases = new ArrayList<>();
        cases.add(smokeCase(ep, 0));
        cases.add(TestScopeResult.TestCase.builder()
                .description("异常与边界：入参非法 / 依赖不可用时，" + label(ep) + " 的返回符合约定（错误码、不影响其它数据）")
                .riskLevel("MEDIUM")
                .reason("模型未在测试组中覆盖该入口，按最小冒烟用例兜底，保证入口不遗漏")
                .build());
        return TestScopeResult.TestCaseGroup.builder()
                .entryPointName(label(ep))
                .urlPattern(isHttp(ep) ? ep.getUrlPattern() : null)
                .urlRoot(isHttp(ep) ? extractUrlRoot(ep.getUrlPattern()) : nz(ep.getEntryType(), "ENTRY") + ":" + simpleName(ep.getClassName()))
                .serviceName(ep.getServiceName())
                .coveredEntryCount(1)
                .coveredEntryIds(ep.getNodeId() == null ? List.of() : List.of(ep.getNodeId()))
                .coveredMethods(nz(ep.getMethodName(), ""))
                .degraded(true)
                .riskLevel("MEDIUM")
                .testCases(cases)
                .build();
    }

    private static TestScopeResult.TestCase smokeCase(ImpactResult.AffectedEntryPoint ep, int groupNo) {
        return TestScopeResult.TestCase.builder()
                .description("冒烟：" + (ep != null ? label(ep) : "第 " + groupNo + " 组") + " 主流程可正常调用，返回与变更前一致")
                .riskLevel("MEDIUM")
                .reason("模型未在测试组中覆盖该入口，按最小冒烟用例兜底，保证入口不遗漏")
                .build();
    }

    private static String label(ImpactResult.AffectedEntryPoint ep) {
        return simpleName(ep.getClassName()) + "." + nz(ep.getMethodName(), "?");
    }

    private static String groupName(ImpactResult.AffectedEntryPoint first, int groupNo) {
        return first != null ? simpleName(first.getClassName()) + " 相关入口" : "第 " + groupNo + " 组";
    }

    // ─────────────────────── 工具 ───────────────────────

    /**
     * Extract URL root (文根) from a URL pattern.
     * E.g. "/api/requirement/status" → "/api/requirement",
     *      "/api/rms/change/approve" → "/api/rms/change"
     * Keeps up to 3 path segments (excluding the version segment like /v1/).
     */
    String extractUrlRoot(String urlPattern) {
        if (urlPattern == null || urlPattern.isBlank()) return null;
        String normalized = urlPattern.split("\\?")[0].trim();
        String[] segments = normalized.split("/");
        // Skip leading empty segment from leading /
        int start = 0;
        if (segments.length > 0 && segments[0].isEmpty()) start = 1;
        // Skip version segments like v1, v2
        while (start < segments.length && segments[start].matches("v\\d+.*")) start++;
        // Take up to 2 meaningful segments after api/base prefix
        int end = Math.min(start + 3, segments.length);
        StringBuilder root = new StringBuilder();
        for (int i = 0; i < start + 2 && i < end; i++) {
            if (i < start) continue;
            root.append("/").append(segments[i]);
        }
        // If we only got 1 segment, try to take one more for better grouping
        if (root.length() == 0 && start < segments.length) {
            for (int i = start; i < Math.min(start + 2, segments.length); i++) {
                root.append("/").append(segments[i]);
            }
        }
        String result = root.toString();
        return result.isEmpty() ? normalized : result;
    }

    /** 入口按「项目 + 方法」去重，HTTP 入口优先（同一方法可能还登记了机机接口契约，是同一个端点）。 */
    private static List<ImpactResult.AffectedEntryPoint> dedupe(List<ImpactResult.AffectedEntryPoint> entries) {
        if (entries == null) return new ArrayList<>();
        Map<String, ImpactResult.AffectedEntryPoint> byMethod = new LinkedHashMap<>();
        for (var ep : entries) {
            if (ep == null || ep.getNodeId() == null) continue;
            String key = nz(ep.getProjectPath(), "") + "|" + ep.getNodeId();
            ImpactResult.AffectedEntryPoint prev = byMethod.get(key);
            if (prev == null || (isHttp(ep) && !isHttp(prev))) byMethod.put(key, ep);
        }
        return new ArrayList<>(byMethod.values());
    }

    private static boolean isHttp(ImpactResult.AffectedEntryPoint ep) {
        return "HTTP".equalsIgnoreCase(ep.getEntryType()) || "FASTAPI_ROUTE".equalsIgnoreCase(ep.getEntryType());
    }

    private static String simpleName(String className) {
        if (className == null) return "?";
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    private static String riskLevel(Object value, String fallback) {
        String v = str(value);
        return v != null && (v.equalsIgnoreCase("HIGH") || v.equalsIgnoreCase("MEDIUM") || v.equalsIgnoreCase("LOW"))
                ? v.toUpperCase(java.util.Locale.ROOT) : fallback;
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static String orDefault(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private static String nz(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    private static <T> List<T> concat(List<T> a, List<T> b) {
        List<T> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private static <T> Set<T> union(Set<T> a, Set<T> b) {
        Set<T> out = new LinkedHashSet<>(a);
        out.addAll(b);
        return out;
    }

    private static void emit(Consumer<String> progress, String message) {
        if (progress != null) {
            try {
                progress.accept(message);
            } catch (Exception ignored) {
                // 过程消息推不出去不影响生成
            }
        }
    }
}
