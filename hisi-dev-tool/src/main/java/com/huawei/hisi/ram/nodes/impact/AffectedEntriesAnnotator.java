package com.huawei.hisi.ram.nodes.impact;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.kg.dto.MethodBodyInfo;
import com.huawei.hisi.ram.nodes.RejectionFeedback;
import com.huawei.hisi.ram.nodes.impact.MethodTargetResolver.MethodTarget;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Uses AI (via {@link AgentLlmClient}) to classify upstream entry points
 * as {@code DIRECT} or {@code INDIRECT} relative to a requirement.
 *
 * <p>When the AI is unavailable or the call fails, all entries are
 * conservatively classified as {@code INDIRECT} with a reason explaining
 * the fallback.</p>
 *
 * <p>模型返回的 {@code nodeId} 与入口对不上时（2026-12-14 真机实测：驳回后重跑，三个入口全变成了
 * 「未标注，默认间接」），先带着合法的 nodeId 清单重试一次，仍对不上才回退成「未标注，默认间接」。</p>
 */
@Slf4j
@Component
public class AffectedEntriesAnnotator {

    private final AgentLlmClient llm;
    private final KgMcpClient kg;

    /**
     * Constructs an annotator with the required AI and knowledge-graph clients.
     *
     * @param llm the LLM client for AI classification
     * @param kg  the knowledge-graph MCP client (reserved for future enrichment)
     */
    public AffectedEntriesAnnotator(AgentLlmClient llm, KgMcpClient kg) {
        this.llm = llm;
        this.kg = kg;
    }

    /** An annotated entry with DIRECT/INDIRECT relevance and deep analysis. */
    public record AnnotatedEntry(
            String nodeId, String className, String methodName,
            String type, String relevance, String reason,
            String businessFunction, String impactMechanism,
            String changeBehavior, String callPath) {

        /** Create an entry with deep analysis fields defaulting to empty. */
        public static AnnotatedEntry shallow(String nodeId, String className, String methodName,
                                             String type, String relevance, String reason) {
            return new AnnotatedEntry(nodeId, className, methodName, type, relevance, reason,
                    "", "", "", "");
        }
    }

    /**
     * Result of annotation: split into direct and indirect entries。
     *
     * @param feedbackResponses 模型对人工门驳回意见的逐条回应；没有被驳回时为空
     */
    public record AnnotatedEntries(
            List<AnnotatedEntry> direct, List<AnnotatedEntry> indirect, List<String> feedbackResponses) {

        public AnnotatedEntries(List<AnnotatedEntry> direct, List<AnnotatedEntry> indirect) {
            this(direct, indirect, List.of());
        }
    }

    private static final String SYSTEM_PROMPT = """
            你是一名资深 Java 架构师，负责判断系统入口与需求的关联性，并给出深度影响分析。

            给定一个需求描述和一组受影响的上游入口（Controller、定时任务、MQ消费者等），
            判断每个入口是"直接相关"还是"间接相关"，并对每个入口提供深度影响分析。

            判断标准：
            - DIRECT: 此入口的功能与需求直接相关，用户这次改动的逻辑会直接体现在此入口的行为中
            - INDIRECT: 此入口只是调用链上被关联影响的，并非需求直接目标

            对每个入口，必须提供以下深度分析字段：
            - business_function: 此入口的业务功能是什么（如"协作交付接口：下游项目接收上游需求交付的HTTP端点"）
            - impact_mechanism: 修改如何影响到此入口（如"deliver内部调用syncReqStatus，状态回卷逻辑修改会改变deliver的返回状态值"）
            - change_behavior: 修改后此入口的行为变化（如"原逻辑：交付后状态不变；新逻辑：交付后若下游状态>上游则回卷"）

            返回 JSON:
            {
              "analysis": [
                {
                  "nodeId": "...",
                  "relevance": "DIRECT",
                  "reason": "一句话理由",
                  "business_function": "业务功能说明",
                  "impact_mechanism": "影响机制",
                  "change_behavior": "行为变化"
                },
                {
                  "nodeId": "...",
                  "relevance": "INDIRECT",
                  "reason": "一句话理由",
                  "business_function": "...",
                  "impact_mechanism": "...",
                  "change_behavior": "..."
                }
              ]
            }

            核心原则：
            1. business_function 必须说明此入口在系统中的业务角色，不要只重复方法名
            2. impact_mechanism 必须说明调用链上的传导机制，不要只说"会受影响"
            3. change_behavior 必须包含"原逻辑→新逻辑"的对比
            4. INDIRECT条目的深度分析也必须填写，但可以更简略

            nodeId 必须原样复制「受影响的上游入口」清单里给出的 nodeId，一个字符都不能改，也不要写成类名.方法名。
            每个入口都要出现在 analysis 里；与需求完全不相关的写 INDIRECT 并在 reason 里说明。
            只返回 DIRECT 和 INDIRECT 的条目。
            所有自然语言值使用简体中文。
            """;

    /** 给「需要修改的方法」补「说明」用的一次结构化调用。 */
    private static final String REASON_SYSTEM_PROMPT = """
            你是一名资深 Java 架构师。给定需求与一批需要修改的方法（附源码），为每个方法写一句说明：
            这个方法为什么要改、具体改什么。30 到 80 个字，简体中文，不要只重复方法名。

            只输出一个 JSON 对象：
            {
              "reasons": [
                {"key": "<原样返回清单里给出的 key>", "reason": "说明"}
              ]
            }

            key 必须原样复制清单里给出的 key，一个字符都不能改。每个方法都要出现。
            """;

    /** 源码片段在提示词里的最大长度。 */
    private static final int MAX_BODY_CHARS = 1500;

    /**
     * Classify upstream entries into DIRECT and INDIRECT.
     *
     * @param intent       the user's requirement
     * @param upstream     root entry points from rootEntryAncestors
     * @param targetNodeId the primary method being modified (for context)
     * @param projectPath  Neo4j projectPath
     * @return annotated entries split into direct and indirect
     */
    public AnnotatedEntries annotate(String intent, List<Entry> upstream,
                                     String targetNodeId, String projectPath) {
        return annotate(intent, upstream, targetNodeId, projectPath, null);
    }

    /**
     * 同上，并带上人工门的驳回意见：意见写进提示词，要求模型逐条回应。
     *
     * @param feedback 决策人的驳回意见原文；没有被驳回时为 null
     */
    public AnnotatedEntries annotate(String intent, List<Entry> upstream,
                                     String targetNodeId, String projectPath, String feedback) {
        if (upstream == null || upstream.isEmpty()) {
            return new AnnotatedEntries(List.of(), List.of());
        }
        if (!llm.isAvailable()) {
            log.info("[AffectedEntriesAnnotator] LLM unavailable -- heuristic fallback");
            return heuristicFallback(upstream, targetNodeId);
        }

        try {
            Map<String, Object> result = llm.completeJson(SYSTEM_PROMPT,
                    buildPrompt(intent, upstream, targetNodeId, feedback, null), 4096);
            Map<String, String[]> annotations = collectAnnotations(result, upstream);
            List<String> responses = RejectionFeedback.responsesOf(result);

            // 对不上的入口带着合法 nodeId 清单重试一次
            List<Entry> unmatched = upstream.stream().filter(e -> !annotations.containsKey(e.nodeId())).toList();
            if (!unmatched.isEmpty()) {
                log.info("[AffectedEntriesAnnotator] {} 个入口的标注对不上 nodeId，带合法清单重试一次: {}",
                        unmatched.size(), unmatched.stream().map(Entry::nodeId).toList());
                Map<String, Object> retry = llm.completeJson(SYSTEM_PROMPT,
                        buildPrompt(intent, unmatched, targetNodeId, feedback, validIdList(unmatched)), 4096);
                collectAnnotations(retry, unmatched).forEach(annotations::putIfAbsent);
                if (responses.isEmpty()) {
                    responses = RejectionFeedback.responsesOf(retry);
                }
            }
            return assemble(upstream, annotations, responses);
        } catch (Exception ex) {
            log.warn("[AffectedEntriesAnnotator] AI annotation failed -- heuristic fallback: {}",
                    ex.getMessage());
            return heuristicFallback(upstream, targetNodeId);
        }
    }

    /**
     * 给「需要修改的方法」里说明为空的那些补一句说明。
     * 澄清阶段给出的 target_methods 不带说明，影响分析表里的「说明」列于是整列为空（2026-12-14 真机实测）。
     *
     * @return key → 说明；只包含模型补出来、且 key 与清单对得上的条目。模型不可用或失败时为空
     */
    public Map<String, String> fillReasons(String intent, List<MethodTarget> targets, String projectPath, String feedback) {
        List<MethodTarget> pending = targets == null ? List.of() : targets.stream()
                .filter(t -> t != null && (t.reason() == null || t.reason().isBlank()))
                .toList();
        if (pending.isEmpty() || !llm.isAvailable()) {
            return Map.of();
        }
        try {
            Map<String, MethodBodyInfo> bodies = loadBodies(pending, projectPath);
            Map<String, Object> result = llm.completeJson(REASON_SYSTEM_PROMPT,
                    buildReasonPrompt(intent, pending, bodies, feedback, null), 4096);
            Map<String, String> reasons = collectReasons(result, pending);
            List<MethodTarget> unmatched = pending.stream().filter(t -> !reasons.containsKey(reasonKey(t))).toList();
            if (!unmatched.isEmpty()) {
                log.info("[AffectedEntriesAnnotator] {} 个方法的说明对不上 key，带合法清单重试一次", unmatched.size());
                Map<String, Object> retry = llm.completeJson(REASON_SYSTEM_PROMPT,
                        buildReasonPrompt(intent, unmatched, bodies, feedback,
                                unmatched.stream().map(AffectedEntriesAnnotator::reasonKey).toList()),
                        4096);
                collectReasons(retry, unmatched).forEach(reasons::putIfAbsent);
            }
            return reasons;
        } catch (Exception ex) {
            log.warn("[AffectedEntriesAnnotator] 补写方法说明失败，保留空白: {}", ex.getMessage());
            return Map.of();
        }
    }

    /** 说明的 key：有 nodeId 用 nodeId，否则用「类名.方法名」。 */
    static String reasonKey(MethodTarget t) {
        return t.nodeId() != null && !t.nodeId().isBlank() ? t.nodeId() : t.className() + "." + t.methodName();
    }

    /**
     * Heuristic fallback when AI annotation is unavailable or fails.
     * Classifies entries as DIRECT if their short class#method appears in
     * the target summary string, otherwise INDIRECT.
     */
    private AnnotatedEntries heuristicFallback(List<Entry> upstream, String targetSummary) {
        List<AnnotatedEntry> direct = new ArrayList<>();
        List<AnnotatedEntry> indirect = new ArrayList<>();
        for (Entry e : upstream) {
            String shortRef = shortClassMethod(e.className(), e.methodName());
            boolean matches = shortRef != null && targetSummary != null
                    && targetSummary.contains(shortRef);
            if (matches) {
                direct.add(AnnotatedEntry.shallow(e.nodeId(), e.className(), e.methodName(),
                        e.type(), "DIRECT", "与修改目标直接相关（启发式标注）"));
            } else {
                indirect.add(AnnotatedEntry.shallow(e.nodeId(), e.className(), e.methodName(),
                        e.type(), "INDIRECT", "调用链间接受影响（启发式标注）"));
            }
        }
        return new AnnotatedEntries(direct, indirect);
    }

    private String shortClassMethod(String className, String methodName) {
        if (className == null && methodName == null) return null;
        String shortClass = className;
        if (className != null && className.contains(".")) {
            shortClass = className.substring(className.lastIndexOf('.') + 1);
        }
        if (shortClass != null && methodName != null) return shortClass + "#" + methodName;
        return methodName != null ? methodName : shortClass;
    }

    private String buildPrompt(String intent, List<Entry> upstream, String targetNodeId,
                               String feedback, List<String> validIds) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 需求\n").append(intent).append("\n\n");
        sb.append("## 修改目标方法\n").append(targetNodeId).append("\n\n");
        sb.append("## 受影响的上游入口\n\n");
        for (int i = 0; i < upstream.size(); i++) {
            Entry e = upstream.get(i);
            sb.append(i + 1).append(". nodeId=").append(e.nodeId());
            if (e.className() != null) {
                sb.append(" class=").append(e.className());
            }
            if (e.methodName() != null) {
                sb.append(" method=").append(e.methodName());
            }
            if (e.type() != null) {
                sb.append(" type=").append(e.type());
            }
            sb.append("\n");
        }
        if (validIds != null) {
            // 重试：上一轮返回的 nodeId 与清单对不上，把合法清单原样再给一遍
            sb.append("\n上一轮返回的 nodeId 与上面的清单对不上，这些标注全部作废。")
              .append("这次 nodeId 只能取下面清单里的值，原样复制：\n");
            validIds.forEach(id -> sb.append("- ").append(id).append("\n"));
            sb.append("\n");
        }
        sb.append("\n").append(RejectionFeedback.promptBlock(feedback));
        return sb.toString();
    }

    /**
     * 把模型的标注对回入口：先按 nodeId 精确对；模型把 nodeId 写成「类名.方法名」时，
     * 只有在该写法在清单里唯一时才认。对不上的不进结果。
     */
    private static Map<String, String[]> collectAnnotations(Map<String, Object> result, List<Entry> entries) {
        Map<String, String[]> out = new HashMap<>();
        if (result == null || !(result.get("analysis") instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            String nodeId = map.get("nodeId") instanceof String s ? s : null;
            String relevance = map.get("relevance") instanceof String s ? s : null;
            if (nodeId == null || relevance == null) {
                continue;
            }
            String[] fields = {relevance,
                    text(map.get("reason")), text(map.get("business_function")),
                    text(map.get("impact_mechanism")), text(map.get("change_behavior"))};
            Entry entry = resolve(nodeId.strip(), entries);
            if (entry != null) {
                out.putIfAbsent(entry.nodeId(), fields);
            }
        }
        return out;
    }

    private static Entry resolve(String nodeId, List<Entry> entries) {
        for (Entry e : entries) {
            if (nodeId.equals(e.nodeId())) {
                return e;
            }
        }
        List<Entry> byRef = entries.stream()
                .filter(e -> e.className() != null && e.methodName() != null
                        && nodeId.equals(e.className() + "." + e.methodName()))
                .toList();
        return byRef.size() == 1 ? byRef.get(0) : null;
    }

    private AnnotatedEntries assemble(List<Entry> upstream, Map<String, String[]> annotations, List<String> responses) {
        List<AnnotatedEntry> direct = new ArrayList<>();
        List<AnnotatedEntry> indirect = new ArrayList<>();
        for (Entry e : upstream) {
            String[] anno = annotations.get(e.nodeId());
            if (anno != null) {
                AnnotatedEntry ae = new AnnotatedEntry(e.nodeId(), e.className(), e.methodName(),
                        e.type(), anno[0], anno[1],
                        anno[2], anno[3], anno[4], "");
                if ("DIRECT".equalsIgnoreCase(anno[0])) {
                    direct.add(ae);
                } else {
                    indirect.add(ae);
                }
            } else {
                // 重试一次仍对不上：如实标注，不猜
                AnnotatedEntry ae = AnnotatedEntry.shallow(e.nodeId(), e.className(), e.methodName(),
                        e.type(), "INDIRECT", "未标注，默认间接");
                indirect.add(ae);
            }
        }
        return new AnnotatedEntries(direct, indirect, responses);
    }

    private String buildReasonPrompt(String intent, List<MethodTarget> targets,
                                     Map<String, MethodBodyInfo> bodies, String feedback, List<String> validKeys) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 需求\n").append(intent).append("\n\n");
        sb.append("## 需要修改的方法\n\n");
        for (int i = 0; i < targets.size(); i++) {
            MethodTarget t = targets.get(i);
            String key = reasonKey(t);
            sb.append(i + 1).append(". key=").append(key).append("\n");
            sb.append("   方法：").append(t.className()).append('.').append(t.methodName()).append("\n");
            MethodBodyInfo body = bodies.get(key);
            if (body != null && body.methodBody() != null && !body.methodBody().isBlank()) {
                String code = body.methodBody();
                sb.append("   源码（").append(body.filePath() != null ? body.filePath() : "").append("）：\n");
                sb.append("   ```java\n").append(code.length() > MAX_BODY_CHARS ? code.substring(0, MAX_BODY_CHARS) + "\n// …（已截断）" : code)
                        .append("\n   ```\n");
            } else {
                sb.append("   源码：图谱里没有这个方法的源码\n");
            }
            sb.append("\n");
        }
        if (validKeys != null) {
            sb.append("上一轮返回的 key 与清单对不上，这次 key 只能取下面清单里的值，原样复制：\n");
            validKeys.forEach(k -> sb.append("- ").append(k).append("\n"));
            sb.append("\n");
        }
        sb.append("\n").append(RejectionFeedback.promptBlock(feedback));
        return sb.toString();
    }

    private Map<String, MethodBodyInfo> loadBodies(List<MethodTarget> targets, String projectPath) {
        try {
            List<String> ids = targets.stream().map(MethodTarget::nodeId).filter(id -> id != null && !id.isBlank()).toList();
            if (ids.isEmpty()) {
                return Map.of();
            }
            List<MethodBodyInfo> bodies = kg.loadMethodBodies(ids, projectPath == null ? List.of() : List.of(projectPath));
            if (bodies == null) {
                return Map.of();
            }
            Map<String, MethodBodyInfo> out = new LinkedHashMap<>();
            for (MethodBodyInfo b : bodies) {
                if (b != null && b.nodeId() != null) {
                    out.putIfAbsent(b.nodeId(), b);
                }
            }
            return out;
        } catch (Exception ex) {
            log.debug("[AffectedEntriesAnnotator] 加载方法源码失败，不带源码补说明: {}", ex.getMessage());
            return Map.of();
        }
    }

    /** 模型的说明按 key 对回方法；对不上 key 的不进结果。 */
    private static Map<String, String> collectReasons(Map<String, Object> result, List<MethodTarget> targets) {
        Map<String, String> out = new LinkedHashMap<>();
        if (result == null || !(result.get("reasons") instanceof List<?> list)) {
            return out;
        }
        java.util.Set<String> known = targets.stream().map(AffectedEntriesAnnotator::reasonKey).collect(Collectors.toSet());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map) || !(map.get("key") instanceof String key)) {
                continue;
            }
            String reason = text(map.get("reason"));
            if (known.contains(key.strip()) && !reason.isBlank()) {
                out.putIfAbsent(key.strip(), reason.strip());
            }
        }
        return out;
    }

    private static List<String> validIdList(List<Entry> entries) {
        return entries.stream().map(Entry::nodeId).toList();
    }

    private static String text(Object raw) {
        return raw instanceof String s ? s : "";
    }
}
