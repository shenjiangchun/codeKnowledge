package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.glossary.model.GlossaryTerm;
import com.huawei.hisi.glossary.repository.GlossaryTermRepository;
import com.huawei.hisi.neo4j.model.EntryPointNode;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import com.huawei.hisi.service.UnifiedTextService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 入口点描述生成服务
 *
 * 全量 KG 生成后，遍历所有入口点，基于完整调用链路中的方法描述生成入口的简要和详细描述。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EntryPointDescriptionService {

    private final Neo4jMethodNodeRepository methodNodeRepository;
    private final GlossaryTermRepository glossaryTermRepository;
    private final UnifiedTextService textService;
    private final EmbeddingService embeddingService;

    private static final int MAX_CALL_DEPTH = 3;
    private static final int MAX_DESCRIPTION_CHARS = 3000;
    private static final int BRIEF_MAX_LENGTH = 30;
    private static final int DETAILED_MIN_LENGTH = 100;
    private static final int DETAILED_MAX_LENGTH = 200;

    private static final String ENTRY_BRIEF_PROMPT = """
你是代码语义解析专家，请为以下代码入口点生成简要描述（30字以内）。

## 入口信息
类型：{{entryType}}
标识：{{entryKey}}
方法签名：{{signature}}

## 调用链关键方法（按重要性排序）
{{methodDescriptions}}

## 输出要求
- 一句话概括该入口的核心功能
- 不要输出代码细节
- 必须使用术语表中的术语

## 术语规范
{{glossary}}

直接输出描述，无额外内容。
""";

    private static final String ENTRY_DETAILED_PROMPT = """
你是代码语义解析专家，请为以下代码入口点生成详细描述（100-200字）。

## 入口信息
类型：{{entryType}}
标识：{{entryKey}}
方法签名：{{signature}}

## 完整调用链
{{methodDescriptions}}

## 输出要求
- 描述该入口的业务场景和触发条件
- 概述主要处理流程（3-5个关键步骤）
- 指出关键数据流转和外部依赖
- 使用术语表中的术语

## 术语规范
{{glossary}}

直接输出描述，无额外内容。
""";

    /** 合并单调用（P1.2）system prompt：只输出 JSON 对象。 */
    static final String COMBINED_SYSTEM = "你是代码语义解析专家。只输出一个 JSON 对象，不要输出任何其他内容。";

    /** 合并单调用（P1.2）prompt：一次产出 brief + detailed（2026-12-17 真实场景 demo 验证）。 */
    static final String COMBINED_PROMPT = """
你是代码语义解析专家，请为以下代码入口点生成简要描述和详细描述。

## 入口信息
类型：{{entryType}}
标识：{{entryKey}}
方法签名：{{signature}}

## 完整调用链
{{methodDescriptions}}

## 术语规范
{{glossary}}

## 输出要求
- 简要描述（brief）：一句话概括该入口的核心功能，{{briefMax}}字以内
- 详细描述（detailed）：{{detailedMin}}-{{detailedMax}}字，覆盖业务场景与触发条件、主要处理流程（3-5个关键步骤）、关键数据流转和外部依赖
- 必须使用术语表中的术语，不要输出代码细节

只输出一个 JSON 对象：{"brief": "...", "detailed": "..."}，除此之外不得有任何内容。
""";

    /** 合并调用响应（brief + detailed）。 */
    public record CombinedEntry(String brief, String detailed) {}

    /**
     * 构建调用链上下文（P1.2 补全口径）：有描述用描述，无描述用 类名.方法名(签名)。
     *
     * <p>真实图库实测（2026-12-17）：工作区项目 5051 个方法仅 100 条有描述，
     * 旧逻辑只喂描述导致入口 prompt 几乎为空（8 字符）；补全口径已 demo 验证
     * 显著提升入口描述质量。按生产口径排序（短描述优先）并受 maxChars 预算约束。
     */
    static String buildCallChainContext(List<MethodNode> callees, int maxChars) {
        if (callees == null || callees.isEmpty()) {
            return "（无调用链信息）";
        }
        List<MethodNode> sorted = new ArrayList<>(callees);
        sorted.sort(Comparator.comparingInt(m ->
                m.getDescription() != null ? m.getDescription().length() : Integer.MAX_VALUE));
        StringBuilder sb = new StringBuilder();
        int total = 0;
        int idx = 0;
        for (MethodNode m : sorted) {
            String desc = m.getDescription();
            String text;
            if (desc != null && !desc.isBlank()) {
                text = desc.trim();
            } else {
                text = m.getClassName() + "." + m.getMethodName()
                        + "(" + (m.getSignature() != null ? m.getSignature() : "") + ")";
            }
            if (total + text.length() > maxChars) {
                int remaining = maxChars - total;
                if (remaining > 50) {
                    sb.append(++idx).append(". ").append(text, 0, Math.min(100, remaining)).append("\n");
                }
                break;
            }
            sb.append(++idx).append(". ").append(text).append("\n");
            total += text.length();
        }
        return sb.toString().trim();
    }

    /**
     * 构建合并单调用 prompt（P1.2），含 brief/detailed 双约束与术语段。
     */
    static String buildCombinedPrompt(String entryType, String entryKey, String signature,
                                      String methodDescriptions, String glossary) {
        return COMBINED_PROMPT
                .replace("{{entryType}}", entryType)
                .replace("{{entryKey}}", entryKey)
                .replace("{{signature}}", signature)
                .replace("{{methodDescriptions}}", methodDescriptions)
                .replace("{{glossary}}", glossary == null ? "" : glossary)
                .replace("{{briefMax}}", String.valueOf(BRIEF_MAX_LENGTH))
                .replace("{{detailedMin}}", String.valueOf(DETAILED_MIN_LENGTH))
                .replace("{{detailedMax}}", String.valueOf(DETAILED_MAX_LENGTH));
    }

    /**
     * 解析合并响应 JSON（容错清洗后）。brief/detailed 全空返回 null。
     */
    static CombinedEntry parseCombinedResponse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode root = new ObjectMapper().readTree(
                    com.huawei.hisi.service.UnifiedTextService.cleanJsonResponse(raw));
            String brief = root.has("brief") ? root.get("brief").asText("").trim() : "";
            String detailed = root.has("detailed") ? root.get("detailed").asText("").trim() : "";
            if (brief.isEmpty() && detailed.isEmpty()) {
                return null;
            }
            return new CombinedEntry(brief, detailed);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 合并单调用生成入口描述（P1.2）：
     * 一次 json_object 调用产出 {brief, detailed}，解析失败降级为两次调用。
     *
     * @param glossary 术语表片段（由调用方批外查询一次后传入，避免每入口重复查库）
     */
    public CombinedEntry generateCombined(EntryPointNode entry, String projectPath, String glossary) {
        String methodNodeId = entry.getMethodNodeId();
        List<MethodNode> callees = (methodNodeId == null || methodNodeId.isEmpty())
                ? List.of()
                : methodNodeRepository.findCalleesUpToDepth(methodNodeId, MAX_CALL_DEPTH);
        String ctx = buildCallChainContext(callees, MAX_DESCRIPTION_CHARS);
        String prompt = buildCombinedPrompt(entry.getEntryType(), entry.getEntryKey(),
                extractSignature(entry), ctx, glossary == null ? "" : glossary);
        try {
            String raw = textService.chatJson(COMBINED_SYSTEM, prompt, 600);
            CombinedEntry parsed = parseCombinedResponse(raw);
            if (parsed != null && !parsed.brief().isBlank()) {
                return parsed;
            }
            log.warn("[入口描述] 合并响应解析失败, 降级两次调用: entryId={}", entry.getEntryId());
        } catch (Exception e) {
            log.warn("[入口描述] 合并调用失败, 降级两次调用: entryId={}, error={}",
                    entry.getEntryId(), e.getMessage());
        }
        // 降级: 两次调用（详细描述走 generateTextWithLimit，不再被 100 字截断）
        String briefPrompt = ENTRY_BRIEF_PROMPT
                .replace("{{entryType}}", entry.getEntryType())
                .replace("{{entryKey}}", entry.getEntryKey())
                .replace("{{signature}}", extractSignature(entry))
                .replace("{{methodDescriptions}}", ctx)
                .replace("{{glossary}}", glossary == null ? "" : glossary);
        String detailedPrompt = ENTRY_DETAILED_PROMPT
                .replace("{{entryType}}", entry.getEntryType())
                .replace("{{entryKey}}", entry.getEntryKey())
                .replace("{{signature}}", extractSignature(entry))
                .replace("{{methodDescriptions}}", ctx)
                .replace("{{glossary}}", glossary == null ? "" : glossary);
        String brief = textService.generateText(briefPrompt);
        String detailed = textService.generateTextWithLimit(detailedPrompt, DETAILED_MAX_LENGTH);
        return new CombinedEntry(brief, detailed);
    }

    /**
     * 为入口点生成描述（简要 + 详细）和向量 —— 旧路径，保留用于逐入口降级兜底。
     * 上下文改用 buildCallChainContext（无描述时补 名称+签名）；详细描述不再被 100 字截断。
     */
    public EntryPointDescription generateDescription(EntryPointNode entry, String projectPath) {
        log.debug("[入口描述] 生成描述: entryId={}, entryKey={}", entry.getEntryId(), entry.getEntryKey());

        // 1. 获取入口方法
        String methodNodeId = entry.getMethodNodeId();
        if (methodNodeId == null || methodNodeId.isEmpty()) {
            log.warn("[入口描述] 入口点无关联方法: entryId={}", entry.getEntryId());
            return generateFallbackDescription(entry, projectPath);
        }

        // 2. 获取调用链（限制深度）
        List<MethodNode> callees = methodNodeRepository.findCalleesUpToDepth(methodNodeId, MAX_CALL_DEPTH);

        // 3. 上下文（补全口径：无描述用 名称+签名）
        String methodDescriptions = buildCallChainContext(callees, MAX_DESCRIPTION_CHARS);

        // 4. 获取术语表
        String glossarySegment = buildGlossarySegment(projectPath);

        // 5. 构建 Prompt 并调用 LLM
        String briefPrompt = ENTRY_BRIEF_PROMPT
                .replace("{{entryType}}", entry.getEntryType())
                .replace("{{entryKey}}", entry.getEntryKey())
                .replace("{{signature}}", extractSignature(entry))
                .replace("{{methodDescriptions}}", methodDescriptions)
                .replace("{{glossary}}", glossarySegment);

        String detailedPrompt = ENTRY_DETAILED_PROMPT
                .replace("{{entryType}}", entry.getEntryType())
                .replace("{{entryKey}}", entry.getEntryKey())
                .replace("{{signature}}", extractSignature(entry))
                .replace("{{methodDescriptions}}", methodDescriptions)
                .replace("{{glossary}}", glossarySegment);

        String brief = textService.generateText(briefPrompt);
        String detailed = textService.generateTextWithLimit(detailedPrompt, DETAILED_MAX_LENGTH);

        // 6. 生成向量
        float[] briefEmbedding = embeddingService.generateEmbedding(brief);
        float[] detailedEmbedding = embeddingService.generateEmbedding(detailed);

        return new EntryPointDescription(brief, detailed, briefEmbedding, detailedEmbedding);
    }

    /**
     * 收集方法描述（截断策略，按深度排序）
     */
    private List<String> collectMethodDescriptions(List<MethodNode> callees) {
        List<String> descriptions = new ArrayList<>();
        int totalChars = 0;

        // 按描述长度排序（短描述优先，避免超出限制）
        List<MethodNode> sortedCallees = callees.stream()
                .sorted(Comparator.comparingInt(m ->
                    m.getDescription() != null ? m.getDescription().length() : Integer.MAX_VALUE))
                .collect(Collectors.toList());

        for (MethodNode method : sortedCallees) {
            String desc = method.getDescription();
            if (desc != null && !desc.isEmpty()) {
                // 截断超长描述
                if (totalChars + desc.length() > MAX_DESCRIPTION_CHARS) {
                    int remaining = MAX_DESCRIPTION_CHARS - totalChars;
                    if (remaining > 50) {
                        desc = desc.substring(0, Math.min(100, remaining));
                        descriptions.add(desc);
                        totalChars += desc.length();
                    }
                    break;
                }
                descriptions.add(desc);
                totalChars += desc.length();
            }
        }

        return descriptions;
    }

    /**
     * 格式化方法描述列表
     */
    private String formatMethodDescriptions(List<String> descriptions) {
        if (descriptions.isEmpty()) {
            return "（无调用链信息）";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < descriptions.size(); i++) {
            sb.append(i + 1).append(". ").append(descriptions.get(i)).append("\n");
        }
        return sb.toString();
    }

    /**
     * 从入口点提取方法签名
     */
    private String extractSignature(EntryPointNode entry) {
        // 从 entryInfo JSON 中提取签名信息
        String entryInfo = entry.getEntryInfo();
        if (entryInfo != null && entryInfo.contains("handlerMethod")) {
            // 简化处理：直接返回 entryKey
            return entry.getEntryKey();
        }
        return entry.getEntryKey();
    }

    /**
     * 构建术语表片段（package-private：调用方批外查询一次，避免每入口重复查库）
     */
    String buildGlossarySegment(String projectPath) {
        if (projectPath == null || projectPath.isBlank()) {
            return "";
        }
        List<GlossaryTerm> terms = glossaryTermRepository.findByProjectPath(projectPath);
        if (terms.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (GlossaryTerm t : terms) {
            sb.append("- 「").append(t.getTerm()).append("」");
            if (t.getSynonym() != null && !t.getSynonym().isBlank()) {
                sb.append("（同义词：").append(t.getSynonym()).append("）");
            }
            sb.append("：请统一使用「").append(t.getTerm()).append("」");
            if (t.getContext() != null && !t.getContext().isBlank()) {
                sb.append("（").append(t.getContext()).append("）");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /**
     * 生成降级描述（当无关联方法时）
     */
    private EntryPointDescription generateFallbackDescription(EntryPointNode entry, String projectPath) {
        String brief = entry.getEntryType() + " 入口：" + entry.getEntryKey();
        String detailed = "该入口点为 " + entry.getEntryType() + " 类型，标识为 " + entry.getEntryKey() + "。" +
                "暂无关联方法信息，无法生成详细描述。";

        float[] briefEmbedding = embeddingService.generateEmbedding(brief);
        float[] detailedEmbedding = embeddingService.generateEmbedding(detailed);

        return new EntryPointDescription(brief, detailed, briefEmbedding, detailedEmbedding);
    }

    /**
     * 入口点描述结果
     */
    public record EntryPointDescription(
        String brief,
        String detailed,
        float[] briefEmbedding,
        float[] detailedEmbedding
    ) {}
}