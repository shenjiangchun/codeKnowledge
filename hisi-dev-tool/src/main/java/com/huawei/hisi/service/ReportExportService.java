package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.loganalysis.v2.LogReportMarkdownV2;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import com.huawei.hisi.repository.LogAnalysisRepository.LogAnalysisReportEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 报告导出服务
 * 支持将日志分析报告导出为 Markdown 格式
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportExportService {

    private final LogAnalysisRepository logAnalysisRepository;
    private final AgentSessionRepository agentSessionRepository;
    private final AgentEventRepository agentEventRepository;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 合入分析报告「事件历史」里每条事件 payload 的最大预览长度 */
    private static final int MAX_EVENT_PAYLOAD_PREVIEW = 300;
    /** 合入分析报告里「已过滤的过期入口」最多举几个例子 */
    private static final int MAX_STALE_EXAMPLES = 8;

    /**
     * 将日志分析报告导出为 Markdown 格式
     *
     * @param reportId 报告 ID
     * @return Markdown 格式的报告内容
     * @throws IllegalArgumentException 如果报告不存在
     */
    public String exportLogReportAsMd(Long reportId) {
        LogAnalysisReportEntity report = logAnalysisRepository.findById(reportId);
        if (report == null) {
            throw new IllegalArgumentException("报告不存在: " + reportId);
        }
        // 2026-12-15：单份导出和 ZIP 批量导出都用可读版（证据、验证结果按字段渲染，不再把对象 toString 原样打出来）
        return LogReportMarkdownV2.render(report);
    }

    /**
     * 将 RAM 需求分析会话导出为 Markdown 格式
     * 优化：提取节点关键结果，不输出原始 JSON
     *
     * @param sessionId 前端 UUID 会话标识
     * @return Markdown 格式的会话内容
     * @throws IllegalArgumentException 如果会话不存在
     */
    public String exportRamSessionAsMd(String sessionId) {
        Optional<AgentSession> sessionOpt = agentSessionRepository.findByUuid(sessionId);
        if (sessionOpt.isEmpty()) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }

        AgentSession session = sessionOpt.get();
        long backendId = session.getId();
        List<AgentEvent> events = agentEventRepository.findBySessionId(backendId);
        ObjectMapper objectMapper = new ObjectMapper();

        StringBuilder sb = new StringBuilder();
        sb.append("# RAM 需求分析会话 #").append(sessionId).append("\n\n");

        // 基本信息
        sb.append("## 基本信息\n\n");
        sb.append("| 字段 | 值 |\n");
        sb.append("|------|----|\n");
        sb.append("| 会话ID | ").append(sessionId).append(" |\n");
        sb.append("| 用户 | ").append(session.getUserId() != null ? session.getUserId() : "-").append(" |\n");
        sb.append("| 状态 | ").append(session.getStatus() != null ? session.getStatus().name() : "-").append(" |\n");
        sb.append("| 类型 | ").append(session.getSessionType() != null ? session.getSessionType().name() : "DEMAND").append(" |\n");
        sb.append("| 当前节点 | ").append(session.getCurrentNode() != null ? session.getCurrentNode() : "-").append(" |\n");
        sb.append("| 创建时间 | ").append(formatEpoch(session.getCreatedAt())).append(" |\n");
        sb.append("| 更新时间 | ").append(formatEpoch(session.getUpdatedAt())).append(" |\n\n");

        // 需求描述
        sb.append("## 需求描述\n\n");
        if (session.getIntent() != null && !session.getIntent().isBlank()) {
            sb.append(session.getIntent()).append("\n\n");
        } else {
            sb.append("暂无\n\n");
        }

        // 项目路径
        sb.append("## 项目路径\n\n");
        if (session.getProjectPaths() != null && !session.getProjectPaths().isBlank()) {
            sb.append(session.getProjectPaths()).append("\n\n");
        } else {
            sb.append("暂无\n\n");
        }

        // 事件历史 - 列出所有事件类型与 payload 摘要
        sb.append("## 事件历史\n\n");
        for (AgentEvent event : events) {
            sb.append("- **").append(event.getType()).append("**");
            String payload = event.getPayload();
            if (payload != null && !payload.isBlank()) {
                sb.append(": `").append(payload).append("`");
            }
            sb.append("\n");
        }
        sb.append("\n");

        // 节点结果汇总（提取 CHECKPOINT 事件）
        sb.append("## 分析结果\n\n");
        boolean hasCheckpoint = false;
        for (AgentEvent event : events) {
            if (event.getType() == EventType.CHECKPOINT && event.getPayload() != null) {
                hasCheckpoint = true;
                try {
                    Map<String, Object> checkpoint = objectMapper.readValue(event.getPayload(), Map.class);
                    String nodeName = (String) checkpoint.get("nodeName");
                    if (nodeName == null) nodeName = "unknown";

                    sb.append("### ").append(nodeName).append("\n\n");

                    // 提取关键输出字段
                    extractAndFormatNodeOutput(sb, checkpoint, nodeName);
                } catch (Exception e) {
                    log.warn("解析 CHECKPOINT payload 失败: {}", e.getMessage());
                    sb.append("（解析失败）\n\n");
                }
            }
        }
        if (!hasCheckpoint) {
            sb.append("暂无分析结果\n\n");
        }

        // 澄清问答汇总
        sb.append("## 澄清问答\n\n");
        boolean hasClarify = false;
        for (AgentEvent event : events) {
            if (event.getType() == EventType.CLARIFY_REQ && event.getPayload() != null) {
                hasClarify = true;
                try {
                    Map<String, Object> clarify = objectMapper.readValue(event.getPayload(), Map.class);
                    Integer roundNo = event.getClarifyRoundNo();
                    sb.append("**澄清轮次 ").append(roundNo != null ? roundNo : 1).append("**\n\n");

                    String question = (String) clarify.get("question");
                    if (question != null && !question.isBlank()) {
                        sb.append("问: ").append(question).append("\n\n");
                    }
                } catch (Exception e) {
                    log.warn("解析 CLARIFY_REQ payload 失败: {}", e.getMessage());
                }
            }
            if (event.getType() == EventType.CLARIFY_RES && event.getPayload() != null) {
                try {
                    Map<String, Object> res = objectMapper.readValue(event.getPayload(), Map.class);
                    String answer = (String) res.get("answer");
                    if (answer != null && !answer.isBlank()) {
                        sb.append("答: ").append(answer).append("\n\n");
                    }
                } catch (Exception e) {
                    log.warn("解析 CLARIFY_RES payload 失败: {}", e.getMessage());
                }
            }
        }
        if (!hasClarify) {
            sb.append("暂无澄清记录\n\n");
        }

        return sb.toString();
    }

    /**
     * 提取并格式化节点输出
     */
    @SuppressWarnings("unchecked")
    private void extractAndFormatNodeOutput(StringBuilder sb, Map<String, Object> checkpoint, String nodeName) {
        // 根据节点类型提取不同的关键字段
        Map<String, Object> output = (Map<String, Object>) checkpoint.get("output");
        if (output == null || output.isEmpty()) {
            sb.append("暂无输出\n\n");
            return;
        }

        switch (nodeName) {
            case "clarify":
                // 澄清节点：提取澄清问题和答案
                formatClarifyOutput(sb, output);
                break;
            case "search":
                // 搜索节点：提取匹配方法列表
                formatSearchOutput(sb, output);
                break;
            case "impact":
                // 影响分析节点：提取影响范围
                formatImpactOutput(sb, output);
                break;
            case "techPlan":
                // 技术方案节点：提取方案内容
                formatTechPlanOutput(sb, output);
                break;
            case "implement":
                // 实现节点：提取代码改动
                formatImplementOutput(sb, output);
                break;
            case "verify":
                // 验证节点：提取验证结果
                formatVerifyOutput(sb, output);
                break;
            case "report":
                // 报告节点：提取最终报告
                formatReportOutput(sb, output);
                break;
            case "diff_extract":
                // 合入分析-差异：改动规模、合并冲突结论、按改动类型列文件（补丁正文不进报告）
                formatMergeDiffOutput(sb, output);
                break;
            case "impact_analysis":
                // 合入分析-影响面：冲突结论、数据新鲜度、被移除的接口先说，再列受影响入口（按服务全部列出，不省略，跨服务的标出来）
                formatMergeImpactOutput(sb, output);
                break;
            case "test_scope":
                // 合入分析-测试范围：每个测试组和用例全部列出，并给出覆盖对账
                formatMergeTestScopeOutput(sb, output);
                break;
            default:
                // 默认：提取主要字段
                formatGenericOutput(sb, output);
        }
    }

    /**
     * 合入分析-影响面。受影响入口可能有几百个，这里一个都不省略：报告要能直接当回归清单用。
     * 冲突结论、数据新鲜度、被移除的接口都是后端算好的事实，排在入口清单前面；旧会话的结果里没有这些字段，对应的行不出。
     */
    @SuppressWarnings("unchecked")
    private void formatMergeImpactOutput(StringBuilder sb, Map<String, Object> output) {
        Map<String, Object> impact = mergeResult(output, "impactResult", "riskLevel", "affectedEntryPoints");
        if (impact == null) {
            sb.append("暂无影响面结果\n\n");
            return;
        }
        sb.append("**风险等级:** ").append(str(impact.get("riskLevel"), "-")).append("\n\n");
        String summary = str(impact.get("businessImpactSummary"), null);
        if (summary != null) {
            sb.append("**业务影响:**\n").append(summary).append("\n\n");
        }
        // 影响面结果里带着 diff 那一次的冲突结论（驳回后重跑影响面时也是那一份）
        if (impact.containsKey("mergeConflict")) {
            appendMergeConflict(sb, impact.get("mergeConflict"));
        }
        String freshness = str(impact.get("freshnessSummary"), null);
        if (freshness != null) {
            sb.append("**数据新鲜度:** ").append(freshness).append("\n\n");
        }
        int stale = toInt(impact.get("staleEntryPointsFiltered"));
        if (stale > 0) {
            sb.append("**已过滤的过期入口:** ").append(stale).append(" 个（所属的类在当前源码里已经不存在，没有为它们生成回归用例");
            if (impact.get("staleEntryPointExamples") instanceof List<?> examples && !examples.isEmpty()) {
                sb.append("；举例：").append(examples.stream().limit(MAX_STALE_EXAMPLES)
                        .map(String::valueOf).collect(java.util.stream.Collectors.joining("、")));
            }
            sb.append("）\n\n");
        }
        List<Map<String, Object>> entries = asMaps(impact.get("affectedEntryPoints"));
        if (entries == null || entries.isEmpty()) {
            sb.append("**受影响入口点:** 无\n\n");
        } else {
            appendMergeEntries(sb, impact, entries);
        }
        appendMergeRemovedEntries(sb, impact);
        Object edges = impact.get("callChainEdges");
        if (edges instanceof List<?> edgeList && !edgeList.isEmpty()) {
            long crossEdges = edgeList.stream().filter(e -> e instanceof Map<?, ?> m && "CROSS_SERVICE".equals(m.get("callType"))).count();
            sb.append("**调用链上游:** 会调到变更类的方法共 ").append(edgeList.size()).append(" 个")
                    .append(crossEdges > 0 ? "，其中 " + crossEdges + " 个来自别的微服务" : "").append("\n\n");
        }
    }

    /** 受影响入口清单：按服务分组，全部列出。 */
    private static void appendMergeEntries(StringBuilder sb, Map<String, Object> impact, List<Map<String, Object>> entries) {
        int cross = toInt(impact.get("crossServiceEntryCount"));
        sb.append("**受影响入口点（共 ").append(entries.size()).append(" 个")
                .append(cross > 0 ? "，其中 " + cross + " 个来自别的微服务" : "").append("）:**\n\n");
        Map<String, List<Map<String, Object>>> byService = new java.util.LinkedHashMap<>();
        for (Map<String, Object> e : entries) {
            byService.computeIfAbsent(str(e.get("serviceName"), "-"), k -> new java.util.ArrayList<>()).add(e);
        }
        for (Map.Entry<String, List<Map<String, Object>>> svc : byService.entrySet()) {
            sb.append("- 服务 **").append(svc.getKey()).append("**（").append(svc.getValue().size()).append(" 个）\n");
            for (Map<String, Object> e : svc.getValue()) {
                appendMergeEntry(sb, e, "  ");
            }
        }
        sb.append('\n');
    }

    /** 将被移除的接口：所属的类被这次合并删掉了，合并后不复存在，不需要为它们做回归。 */
    private static void appendMergeRemovedEntries(StringBuilder sb, Map<String, Object> impact) {
        if (!(impact.get("removedEntryPoints") instanceof List<?> removed) || removed.isEmpty()) {
            return;
        }
        sb.append("**将被移除的接口（共 ").append(removed.size()).append(" 个）:** ")
                .append(str(impact.get("removedEntryNote"), "这些接口所属的类被这次合并删除，或者类还在但入口方法被这次合并删除，合并后不复存在，不需要为它们做回归"))
                .append("\n");
        for (Object o : removed) {
            if (o instanceof Map<?, ?> m) {
                appendMergeEntry(sb, (Map<String, Object>) m, "- ");
            }
        }
        sb.append('\n');
    }

    @SuppressWarnings("unchecked")
    private static void appendMergeEntry(StringBuilder sb, Map<String, Object> e, String indent) {
        sb.append(indent).append("- [").append(str(e.get("entryType"), "-")).append("] ")
                .append(str(e.get("className"), "-")).append('.').append(str(e.get("methodName"), "-"));
        String url = str(e.get("urlPattern"), null);
        if (url != null) {
            sb.append(" `").append(str(e.get("httpMethod"), "")).append(' ').append(url).append('`');
        } else {
            String key = str(e.get("entryKey"), null);
            if (key != null) {
                sb.append(" `").append(key).append('`');
            }
        }
        if (Boolean.TRUE.equals(e.get("crossService"))) {
            sb.append(" （跨服务）");
        }
        sb.append('\n');
    }

    /**
     * 合并冲突结论那一行：无冲突 / 有 N 个文件冲突（列文件）/ 无法判定（写明原因）。
     * 旧会话的结果里没有这个字段，如实写「这次分析没有做冲突判定」。
     */
    @SuppressWarnings("unchecked")
    private static void appendMergeConflict(StringBuilder sb, Object conflictObj) {
        sb.append("**合并冲突:** ");
        if (!(conflictObj instanceof Map<?, ?> m)) {
            sb.append("这次分析没有做冲突判定\n\n");
            return;
        }
        Map<String, Object> c = (Map<String, Object>) m;
        String status = str(c.get("status"), "");
        if ("CONFLICT".equals(status)) {
            sb.append("有 ").append(toInt(c.get("conflictCount"))).append(" 个文件冲突\n");
            if (c.get("conflictFiles") instanceof List<?> files) {
                for (Object f : files) {
                    sb.append("  - `").append(String.valueOf(f)).append("`\n");
                }
            }
            sb.append('\n');
        } else if ("NONE".equals(status)) {
            sb.append("无冲突\n\n");
        } else {
            String reason = str(c.get("reason"), null);
            sb.append("无法判定").append(reason != null ? "：" + reason : "").append("\n\n");
        }
    }

    /**
     * 合入分析-差异。报告要能直接当回归清单用，所以列的是「改了哪些文件」；
     * 补丁正文几百 KB 且页面上能看，不进报告。
     */
    @SuppressWarnings("unchecked")
    private static void formatMergeDiffOutput(StringBuilder sb, Map<String, Object> output) {
        Map<String, Object> diff = mergeResult(output, "diffResult", "totalFiles", "files");
        if (diff == null) {
            sb.append("暂无差异结果\n\n");
            return;
        }
        List<Map<String, Object>> files = asMaps(diff.get("files"));
        if (files == null) {
            files = List.of();
        }
        int totalFiles = toInt(diff.get("totalFiles"));
        sb.append("**改动规模:** ").append(totalFiles > 0 ? totalFiles : files.size()).append(" 个文件，+")
                .append(toInt(diff.get("totalAdditions"))).append(" / -").append(toInt(diff.get("totalDeletions"))).append('\n');
        String source = str(diff.get("sourceBranch"), null);
        String target = str(diff.get("targetBranch"), null);
        if (source != null || target != null) {
            sb.append("**分支:** ").append(source == null ? "-" : source).append(" → ").append(target == null ? "-" : target).append('\n');
        }
        String mergeBase = str(diff.get("mergeBase"), null);
        if (mergeBase != null) {
            sb.append("**对比基线（共同祖先）:** `").append(mergeBase).append("`\n");
        }
        sb.append('\n');
        appendMergeConflict(sb, diff.get("mergeConflict"));

        if (files.isEmpty()) {
            sb.append("**改动文件:** 无\n\n");
            return;
        }
        sb.append("**改动文件:**\n");
        Map<String, List<Map<String, Object>>> byType = new java.util.LinkedHashMap<>();
        for (Map<String, Object> f : files) {
            byType.computeIfAbsent(str(f.get("changeType"), "MODIFY"), k -> new java.util.ArrayList<>()).add(f);
        }
        for (Map.Entry<String, List<Map<String, Object>>> type : byType.entrySet()) {
            sb.append("- ").append(changeTypeLabel(type.getKey())).append("（").append(type.getValue().size()).append(" 个）\n");
            for (Map<String, Object> f : type.getValue()) {
                sb.append("  - `").append(str(f.get("filePath"), "-")).append("`（+").append(toInt(f.get("additions")))
                        .append(" / -").append(toInt(f.get("deletions"))).append("）\n");
            }
        }
        sb.append('\n');
    }

    private static String changeTypeLabel(String type) {
        return switch (type) {
            case "ADD" -> "新增";
            case "DELETE" -> "删除";
            case "RENAME" -> "重命名";
            case "MODIFY" -> "修改";
            default -> type;
        };
    }

    /**
     * 取节点结果。DagExecutor 的 output 是累积表，结果挂在 {@code <key>} 下；
     * 旧格式（节点重跑前留下的事件）里 output 本身就是结果，按 {@code ownKeys} 认出来。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mergeResult(Map<String, Object> output, String key, String... ownKeys) {
        if (output.get(key) instanceof Map<?, ?> nested) {
            return (Map<String, Object>) nested;
        }
        for (String ownKey : ownKeys) {
            if (output.containsKey(ownKey)) {
                return output;
            }
        }
        return null;
    }

    /** 结果里的清单字段：是 List 才当清单用（旧格式的事件里可能只写了个数），不是就当没有。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMaps(Object value) {
        if (!(value instanceof List<?> list)) {
            return null;
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    /** 合入分析-测试范围。先给覆盖对账，再逐组列出用例；兜底生成的组标「冒烟兜底」。 */
    @SuppressWarnings("unchecked")
    private void formatMergeTestScopeOutput(StringBuilder sb, Map<String, Object> output) {
        Map<String, Object> scope = (Map<String, Object>) output.get("testScopeResult");
        if (scope == null) {
            sb.append("暂无测试范围结果\n\n");
            return;
        }
        int total = toInt(scope.get("totalEntryCount"));
        int covered = toInt(scope.get("coveredEntryCount"));
        int batches = toInt(scope.get("batchCount"));
        int degraded = toInt(scope.get("degradedEntryCount"));
        sb.append("**覆盖对账:** 受影响入口 ").append(total).append(" 个，测试范围覆盖 ").append(covered).append(" 个");
        if (batches > 0) {
            sb.append("，分 ").append(batches).append(" 批生成");
        }
        if (degraded > 0) {
            sb.append("，其中 ").append(degraded).append(" 个入口按冒烟用例兜底");
        }
        sb.append(covered >= total && total > 0 ? "（全覆盖）" : "").append("\n\n");

        // nodeId → 入口标签：测试组里的 coveredEntryIds 要还原成人能读的入口
        Map<String, String> labels = new java.util.HashMap<>();
        Map<String, Object> impact = (Map<String, Object>) output.get("impactResult");
        if (impact != null && impact.get("affectedEntryPoints") instanceof List<?> entryList) {
            for (Object o : entryList) {
                if (o instanceof Map<?, ?> e) {
                    String label = str(e.get("className"), "-") + "." + str(e.get("methodName"), "-");
                    String url = str(e.get("urlPattern"), null);
                    if (url != null) label += " " + str(e.get("httpMethod"), "") + " " + url;
                    labels.put(str(e.get("nodeId"), ""), label);
                }
            }
        }

        List<Map<String, Object>> groups = (List<Map<String, Object>>) scope.get("groups");
        if (groups == null || groups.isEmpty()) {
            sb.append("**测试组:** 无\n\n");
        } else {
            sb.append("**测试组（共 ").append(groups.size()).append(" 组）:**\n\n");
            int no = 0;
            for (Map<String, Object> g : groups) {
                no++;
                String name = str(g.get("entryPointName"), null);
                String urlRoot = str(g.get("urlRoot"), null);
                boolean degradedGroup = Boolean.TRUE.equals(g.get("degraded"));
                sb.append("#### ").append(no).append(". ").append(name != null ? name : (urlRoot != null ? urlRoot : "测试组"))
                        .append(degradedGroup ? "（冒烟兜底）" : "").append('\n');
                sb.append("- 服务: ").append(str(g.get("serviceName"), "-"))
                        .append(" | 风险: ").append(str(g.get("riskLevel"), "-"))
                        .append(" | 覆盖入口: ").append(toInt(g.get("coveredEntryCount"))).append(" 个\n");
                if (g.get("coveredEntryIds") instanceof List<?> ids && !ids.isEmpty()) {
                    sb.append("- 覆盖入口: ").append(ids.stream()
                            .map(id -> labels.getOrDefault(String.valueOf(id), String.valueOf(id)))
                            .collect(java.util.stream.Collectors.joining("；"))).append('\n');
                }
                String methods = str(g.get("coveredMethods"), null);
                if (methods != null && !methods.isBlank()) {
                    sb.append("- 覆盖方法: ").append(methods).append('\n');
                }
                if (g.get("testCases") instanceof List<?> cases) {
                    int c = 0;
                    for (Object o : cases) {
                        if (!(o instanceof Map<?, ?> tc)) continue;
                        c++;
                        sb.append("  ").append(c).append(". [").append(str(tc.get("riskLevel"), "-")).append("] ")
                                .append(str(tc.get("description"), "")).append('\n');
                        String reason = str(tc.get("reason"), null);
                        if (reason != null && !reason.isBlank()) {
                            sb.append("     - 原因: ").append(reason).append('\n');
                        }
                    }
                }
                sb.append('\n');
            }
        }
        appendMergeSuggestions(sb, scope);
    }

    /**
     * 回归建议：模型按主题归并成功时按主题列（写明归并前后的条数），清单里不属于任何主题的条目
     * （比如平台的兜底说明）归到「其他」；没做归并的旧结果按平铺清单列。
     */
    @SuppressWarnings("unchecked")
    private static void appendMergeSuggestions(StringBuilder sb, Map<String, Object> scope) {
        if (!(scope.get("regressionSuggestions") instanceof List<?> suggestions) || suggestions.isEmpty()) {
            return;
        }
        if (!(scope.get("suggestionTopics") instanceof List<?> topics) || topics.isEmpty()
                || !Boolean.TRUE.equals(scope.get("suggestionsConsolidated"))) {
            sb.append("**回归建议:**\n");
            String note = str(scope.get("suggestionConsolidationNote"), null);
            if (note != null) {
                // 想做归并但没做成（或没做）：导出件里也写明，读者才知道为什么可能还有重复的说法
                sb.append("（").append(note).append("）\n");
            }
            for (Object s : suggestions) {
                sb.append("- ").append(String.valueOf(s)).append('\n');
            }
            sb.append('\n');
            return;
        }
        String note = str(scope.get("suggestionConsolidationNote"), null);
        sb.append("**回归建议（").append(note != null ? note : "已按主题归并").append("）:**\n");
        java.util.Set<String> grouped = new java.util.HashSet<>();
        for (Object t : topics) {
            if (!(t instanceof Map<?, ?> m) || !(m.get("suggestions") instanceof List<?> items) || items.isEmpty()) {
                continue;
            }
            List<String> shown = new java.util.ArrayList<>();
            for (Object s : items) {
                if (s == null || String.valueOf(s).trim().isEmpty()) continue;
                String text = String.valueOf(s);
                if (grouped.add(text)) {
                    shown.add(text);
                }
            }
            if (shown.isEmpty()) continue;
            sb.append("- **").append(str(m.get("topic"), "其他")).append("**（").append(shown.size()).append(" 条）\n");
            for (String s : shown) {
                sb.append("  - ").append(s).append('\n');
            }
        }
        List<String> rest = suggestions.stream().map(String::valueOf).filter(s -> !grouped.contains(s)).toList();
        if (!rest.isEmpty()) {
            sb.append("- **其他**（").append(rest.size()).append(" 条）\n");
            for (String s : rest) {
                sb.append("  - ").append(s).append('\n');
            }
        }
        sb.append('\n');
    }

    private static String str(Object value, String fallback) {
        if (value == null) return fallback;
        String s = String.valueOf(value).trim();
        return s.isEmpty() || "null".equals(s) ? fallback : s;
    }

    private static int toInt(Object value) {
        if (value instanceof Number n) return n.intValue();
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private void formatClarifyOutput(StringBuilder sb, Map<String, Object> output) {
        List<Map<String, Object>> questions = (List<Map<String, Object>>) output.get("questions");
        if (questions != null && !questions.isEmpty()) {
            sb.append("**澄清问题列表:**\n\n");
            for (int i = 0; i < questions.size(); i++) {
                Map<String, Object> q = questions.get(i);
                sb.append((i + 1)).append(". ").append(q.getOrDefault("question", "-")).append("\n");
            }
            sb.append("\n");
        }
        String summary = (String) output.get("summary");
        if (summary != null && !summary.isBlank()) {
            sb.append("**澄清总结:**\n").append(summary).append("\n\n");
        }
    }

    private void formatSearchOutput(StringBuilder sb, Map<String, Object> output) {
        List<Map<String, Object>> methods = (List<Map<String, Object>>) output.get("matchedMethods");
        if (methods != null && !methods.isEmpty()) {
            sb.append("**匹配方法 (共 ").append(methods.size()).append(" 个):**\n\n");
            for (int i = 0; i < Math.min(10, methods.size()); i++) {
                Map<String, Object> m = methods.get(i);
                String className = (String) m.getOrDefault("className", "-");
                String methodName = (String) m.getOrDefault("methodName", "-");
                sb.append("- ").append(className).append(".").append(methodName).append("\n");
            }
            if (methods.size() > 10) {
                sb.append("- ... (共 ").append(methods.size()).append(" 个)\n");
            }
            sb.append("\n");
        }
    }

    @SuppressWarnings("unchecked")
    private void formatImpactOutput(StringBuilder sb, Map<String, Object> output) {
        Map<String, Object> impact = (Map<String, Object>) output.get("impact");
        if (impact != null) {
            String riskLevel = (String) impact.getOrDefault("riskLevel", "-");
            sb.append("**风险评估:** ").append(riskLevel).append("\n\n");

            List<String> affectedClasses = (List<String>) impact.get("affectedClasses");
            if (affectedClasses != null && !affectedClasses.isEmpty()) {
                sb.append("**受影响类:**\n");
                for (String cls : affectedClasses) {
                    sb.append("- ").append(cls).append("\n");
                }
                sb.append("\n");
            }
        }
        String summary = (String) output.get("summary");
        if (summary != null && !summary.isBlank()) {
            sb.append("**影响分析:**\n").append(summary).append("\n\n");
        }
    }

    private void formatTechPlanOutput(StringBuilder sb, Map<String, Object> output) {
        String plan = (String) output.get("techPlan");
        if (plan != null && !plan.isBlank()) {
            sb.append("**技术方案:**\n\n").append(plan).append("\n\n");
        }
        List<String> steps = (List<String>) output.get("steps");
        if (steps != null && !steps.isEmpty()) {
            sb.append("**实现步骤:**\n\n");
            for (int i = 0; i < steps.size(); i++) {
                sb.append((i + 1)).append(". ").append(steps.get(i)).append("\n");
            }
            sb.append("\n");
        }
    }

    private void formatImplementOutput(StringBuilder sb, Map<String, Object> output) {
        String codeChanges = (String) output.get("codeChanges");
        if (codeChanges != null && !codeChanges.isBlank()) {
            sb.append("**代码改动:**\n\n```java\n").append(codeChanges).append("\n```\n\n");
        }
        List<String> files = (List<String>) output.get("modifiedFiles");
        if (files != null && !files.isEmpty()) {
            sb.append("**修改文件:**\n");
            for (String f : files) {
                sb.append("- ").append(f).append("\n");
            }
            sb.append("\n");
        }
    }

    private void formatVerifyOutput(StringBuilder sb, Map<String, Object> output) {
        String result = (String) output.getOrDefault("result", "-");
        sb.append("**验证结果:** ").append(result).append("\n\n");
        List<String> tests = (List<String>) output.get("testCases");
        if (tests != null && !tests.isEmpty()) {
            sb.append("**测试用例:**\n");
            for (String t : tests) {
                sb.append("- ").append(t).append("\n");
            }
            sb.append("\n");
        }
    }

    private void formatReportOutput(StringBuilder sb, Map<String, Object> output) {
        String summary = (String) output.get("summary");
        if (summary != null && !summary.isBlank()) {
            sb.append("**分析总结:**\n\n").append(summary).append("\n\n");
        }
        String recommendation = (String) output.get("recommendation");
        if (recommendation != null && !recommendation.isBlank()) {
            sb.append("**建议:**\n\n").append(recommendation).append("\n\n");
        }
    }

    @SuppressWarnings("unchecked")
    private void formatGenericOutput(StringBuilder sb, Map<String, Object> output) {
        // 提取常见字段
        String summary = (String) output.get("summary");
        if (summary != null && !summary.isBlank()) {
            sb.append("**摘要:**\n").append(summary).append("\n\n");
        }
        String result = (String) output.get("result");
        if (result != null && !result.isBlank()) {
            sb.append("**结果:**\n").append(result).append("\n\n");
        }
        List<String> items = (List<String>) output.get("items");
        if (items != null && !items.isEmpty()) {
            sb.append("**列表:**\n");
            for (String item : items) {
                sb.append("- ").append(item).append("\n");
            }
            sb.append("\n");
        }
    }

    /**
     * 格式化 epoch 秒为可读时间字符串
     */
    private String formatEpoch(long epochSeconds) {
        if (epochSeconds <= 0) {
            return "-";
        }
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneId.systemDefault())
                .format(TIME_FMT);
    }

    /**
     * 批量导出日志分析报告为 ZIP 文件
     *
     * @param startTime 开始时间
     * @param endTime 结束时间
     * @return ZIP 文件字节数组
     * @throws IOException 如果 ZIP 创建失败
     */
    public byte[] exportLogReportsAsZip(LocalDateTime startTime, LocalDateTime endTime) throws IOException {
        List<LogAnalysisReportEntity> reports = logAnalysisRepository.findByCreatedAtBetween(startTime, endTime);

        log.info("批量导出报告: 共 {} 条记录 ({} - {})", reports.size(), startTime, endTime);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (LogAnalysisReportEntity report : reports) {
                Long reportId = report.getReportId();
                if (reportId == null) {
                    log.warn("[Export] Skipping report with null reportId");
                    continue;
                }
                String mdContent = exportLogReportAsMd(reportId);
                String briefDesc = extractBriefDescription(report);
                String entryName = "report-" + reportId + "-" + briefDesc + ".md";
                ZipEntry entry = new ZipEntry(entryName);
                zos.putNextEntry(entry);
                zos.write(mdContent.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }

        return baos.toByteArray();
    }

    /**
     * 从报告实体中提取简要描述用于文件名。
     * 优先使用 errorType，其次从 logMessage 截取前50字符。
     * 清理文件名中的非法字符（Windows 不允许的字符）。
     */
    private String extractBriefDescription(LogAnalysisReportEntity report) {
        String desc = null;

        // 优先使用 errorType
        if (report.getErrorType() != null && !report.getErrorType().isBlank()) {
            desc = report.getErrorType();
        }

        // 其次尝试从 errorSummary 中获取 errorType
        if (desc == null && report.getErrorSummary() != null) {
            Object et = report.getErrorSummary().get("errorType");
            if (et instanceof String s && !s.isBlank()) {
                desc = s;
            }
        }

        // 最后从 logMessage 截取
        if (desc == null && report.getLogMessage() != null && !report.getLogMessage().isBlank()) {
            desc = report.getLogMessage();
            // 截取前50字符
            if (desc.length() > 50) {
                desc = desc.substring(0, 50);
            }
        }

        // 默认值
        if (desc == null || desc.isBlank()) {
            desc = "unknown";
        }

        // 清理文件名非法字符：\/:*?"<>| 以及换行符
        desc = desc.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_");
        // 去除多余空格
        desc = desc.trim().replaceAll("\\s+", "_");

        return desc;
    }

    /**
     * 将合入分析报告导出为 Markdown 格式
     * 优化：提取节点关键结果，不输出原始 JSON
     *
     * @param sessionId 前端 UUID 会话标识
     * @return Markdown 格式的报告内容
     * @throws IllegalArgumentException 如果会话不存在
     */
    @SuppressWarnings("unchecked")
    public String exportMergeReportAsMd(String sessionId) {
        Optional<AgentSession> sessionOpt = agentSessionRepository.findByUuid(sessionId);
        if (sessionOpt.isEmpty()) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }

        AgentSession session = sessionOpt.get();
        long backendId = session.getId();
        List<AgentEvent> events = agentEventRepository.findBySessionId(backendId);
        ObjectMapper objectMapper = new ObjectMapper();

        StringBuilder sb = new StringBuilder();
        sb.append("# 合入分析报告 #").append(sessionId).append("\n\n");

        // 基本信息
        sb.append("## 基本信息\n\n");
        sb.append("| 字段 | 值 |\n");
        sb.append("|------|----|\n");
        sb.append("| 会话ID | ").append(sessionId).append(" |\n");
        sb.append("| 项目路径 | ").append(session.getProjectPaths() != null ? session.getProjectPaths() : "-").append(" |\n");
        sb.append("| 源分支 | ").append(session.getSourceBranch() != null ? session.getSourceBranch() : "-").append(" |\n");
        sb.append("| 目标分支 | ").append(session.getTargetBranch() != null ? session.getTargetBranch() : "-").append(" |\n");
        sb.append("| 状态 | ").append(session.getStatus() != null ? session.getStatus().name() : "-").append(" |\n");
        sb.append("| 当前节点 | ").append(session.getCurrentNode() != null ? session.getCurrentNode() : "-").append(" |\n");
        sb.append("| 创建时间 | ").append(formatEpoch(session.getCreatedAt())).append(" |\n");
        sb.append("| 更新时间 | ").append(formatEpoch(session.getUpdatedAt())).append(" |\n\n");

        // 分析意图
        sb.append("## 分析意图\n\n");
        if (session.getIntent() != null && !session.getIntent().isBlank()) {
            sb.append(session.getIntent()).append("\n\n");
        } else {
            sb.append("暂无\n\n");
        }

        // 先把检查点解析出来：「结论摘要」取最后一份影响面结果里的报告开头，「分析过程」按节点格式化
        List<Map<String, Object>> checkpoints = new java.util.ArrayList<>();
        int unparsable = 0;
        for (AgentEvent event : events) {
            if (event.getType() == EventType.CHECKPOINT && event.getPayload() != null) {
                try {
                    checkpoints.add(objectMapper.readValue(event.getPayload(), Map.class));
                } catch (Exception e) {
                    unparsable++;
                    log.warn("解析 CHECKPOINT payload 失败: {}", e.getMessage());
                }
            }
        }
        List<String> reportHeader = null;
        for (Map<String, Object> checkpoint : checkpoints) {
            if (!"impact_analysis".equals(checkpoint.get("nodeName")) || !(checkpoint.get("output") instanceof Map<?, ?> out)
                    || !(out.get("impactResult") instanceof Map<?, ?> impact)) {
                continue;
            }
            if (impact.get("reportHeader") instanceof List<?> lines && !lines.isEmpty()) {
                reportHeader = lines.stream().map(String::valueOf).toList();
            }
        }

        // 结论摘要：数据新鲜度、合并冲突结论、将被移除的接口、已过滤的过期入口。都是后端算好的事实，不依赖模型
        sb.append("## 结论摘要\n\n");
        if (reportHeader == null) {
            sb.append("暂无（分析还没有跑到影响面，或者这份结果是旧版本分析的）\n\n");
        } else {
            for (String line : reportHeader) {
                sb.append("- ").append(line).append('\n');
            }
            sb.append('\n');
        }

        // 事件历史：列出所有事件。非检查点事件带 payload 摘要（进度消息本来就是给人看的）；
        // 检查点的 payload 是整份结果 JSON（几百个入口时几百 KB），完整内容在下面「分析过程」里按节点格式化，这里只写节点名
        sb.append("## 事件历史\n\n");
        for (AgentEvent event : events) {
            sb.append("- **").append(event.getType()).append("**");
            String payload = event.getPayload();
            if (event.getType() == EventType.CHECKPOINT) {
                sb.append("（节点 ").append(checkpointNodeName(objectMapper, payload)).append("，结果见下方「分析过程」）");
            } else if (payload != null && !payload.isBlank()) {
                appendEventPreview(sb, objectMapper, payload);
            }
            sb.append("\n");
        }
        sb.append("\n");

        // 节点结果汇总（提取 CHECKPOINT 事件）
        sb.append("## 分析过程\n\n");
        for (Map<String, Object> checkpoint : checkpoints) {
            String nodeName = checkpoint.get("nodeName") == null ? "unknown" : String.valueOf(checkpoint.get("nodeName"));
            sb.append("### ").append(nodeName).append("\n\n");
            extractAndFormatNodeOutput(sb, checkpoint, nodeName);
        }
        if (checkpoints.isEmpty()) {
            sb.append("暂无分析结果\n\n");
        }
        if (unparsable > 0) {
            sb.append("有 ").append(unparsable).append(" 条检查点解析失败，对应节点的结果没有写进这份报告\n\n");
        }

        // 澄清问答汇总
        sb.append("## 澄清问答\n\n");
        boolean hasClarify = false;
        for (AgentEvent event : events) {
            if (event.getType() == EventType.CLARIFY_REQ && event.getPayload() != null) {
                hasClarify = true;
                try {
                    Map<String, Object> clarify = objectMapper.readValue(event.getPayload(), Map.class);
                    Integer roundNo = event.getClarifyRoundNo();
                    sb.append("**澄清轮次 ").append(roundNo != null ? roundNo : 1).append("**\n\n");
                    String question = (String) clarify.get("question");
                    if (question != null && !question.isBlank()) {
                        sb.append("问: ").append(question).append("\n\n");
                    }
                } catch (Exception e) {
                    log.warn("解析 CLARIFY_REQ payload 失败: {}", e.getMessage());
                }
            }
            if (event.getType() == EventType.CLARIFY_RES && event.getPayload() != null) {
                try {
                    Map<String, Object> res = objectMapper.readValue(event.getPayload(), Map.class);
                    String answer = (String) res.get("answer");
                    if (answer != null && !answer.isBlank()) {
                        sb.append("答: ").append(answer).append("\n\n");
                    }
                } catch (Exception e) {
                    log.warn("解析 CLARIFY_RES payload 失败: {}", e.getMessage());
                }
            }
        }
        if (!hasClarify) {
            sb.append("暂无澄清记录\n\n");
        }

        return sb.toString();
    }

    /** 事件历史里检查点那一行只写节点名：payload 是整份结果 JSON，不往报告里倒。 */
    private static String checkpointNodeName(ObjectMapper objectMapper, String payload) {
        try {
            String nodeName = objectMapper.readTree(payload).path("nodeName").asText("");
            return nodeName.isEmpty() ? "-" : nodeName;
        } catch (Exception e) {
            return "-";
        }
    }

    /**
     * 事件历史里非检查点事件的那一行：payload 是能解析的小 JSON 时按人话写（进度事件带 message 就写 message，
     * 只有节点名的就写节点名）；解析不了的才退回原来的截断预览，不把整段 JSON 倒进报告。
     */
    private static void appendEventPreview(StringBuilder sb, ObjectMapper objectMapper, String payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            String message = node.path("message").asText("");
            if (!message.isBlank()) {
                sb.append("：").append(message);
                return;
            }
            String nodeName = node.path("nodeName").asText("");
            if (!nodeName.isBlank()) {
                sb.append("（节点 ").append(nodeName).append("）");
                return;
            }
        } catch (Exception ignored) {
            // 不是 JSON：按原文预览
        }
        sb.append(": `").append(payload.length() > MAX_EVENT_PAYLOAD_PREVIEW
                ? payload.substring(0, MAX_EVENT_PAYLOAD_PREVIEW) + "…（已截断）" : payload).append("`");
    }
}
