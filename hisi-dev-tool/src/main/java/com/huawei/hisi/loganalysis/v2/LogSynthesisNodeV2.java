package com.huawei.hisi.loganalysis.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.agentflow.Citations;
import com.huawei.hisi.agentflow.EvidenceAnchor;
import com.huawei.hisi.agentflow.EvidencePack;
import com.huawei.hisi.agentflow.GroundingResult;
import com.huawei.hisi.agentflow.GroundingVerifier;
import com.huawei.hisi.loganalysis.orchestrator.LogAnalysisDagNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 日志分析 v2 的综合节点：把通过验证的假设写成根因分析，并产出修复建议。
 *
 * <p>与 v1 的区别：
 * <ul>
 *   <li>写作的输入只有「通过验证的假设 + 证据」，不让模型重新推理；</li>
 *   <li>写完之后再做一次引用校验，编造的引用会被替换成「未验证」标记并拉低置信度；</li>
 *   <li>证据清单由代码追加，保证与证据包一致；</li>
 *   <li>模型不可用、或给出的假设全部被否决时，由确定性内容成文，流程不中断：异常类型命中
 *       {@link LogExceptionRules 已知规则}就用规则结论（故障模式、原因、修复建议、相关位置）；
 *       没命中就如实写「自动规则未能确定根因」并列出异常类型、消息和栈顶几帧，不套固定建议表。</li>
 * </ul>
 *
 * <p>输出键与 v1 的 {@code ClaudeAnalyzeNode} 保持一致（供复用的 {@code ReportNode} 消费）：
 * {@code rootCauseAnalysis}、{@code fixSuggestions}、{@code analysisConfidence}、{@code patternType}、
 * {@code patternConfidence}；另附 {@code markdownGroundingV2}、{@code rawAnalysis}。
 */
@Slf4j
@Component
public class LogSynthesisNodeV2 implements LogAnalysisDagNode {

    static final String KEY_MARKDOWN_GROUNDING = "markdownGroundingV2";

    private static final String SYSTEM_PROMPT = """
            你是资深的 Java 后端工程师，负责把已经过验证的根因分析写成给开发者看的报告，使用中文 markdown。

            必须遵守的规则：
            1. 只能使用「已验证的假设」和「证据表」里的内容，不得补充证据之外的事实。
            2. 每一句事实性陈述都要用 [[E n]] 标注证据编号，且只能引用证据表中存在的编号。
            3. 「核实状态」只标在根因结论上，也就是每个假设的结论句末尾，取三种之一：「已由调用图证实」「堆栈已证实」「未验证」。
               验证结果里 chainStatus 为 verified 的写「已由调用图证实」，为 stack_verified 的写「堆栈已证实」，其余写「未验证」。
               引用证据的事实陈述（堆栈、调用关系、源码内容）不加核实状态，修复建议的标题里也不加。
            4. 不要把「未验证」的结论写成已确认的事实，也不要把它写成已排除。
            5. 如果给了「评审意见」，必须逐条回应：采纳并修正，或说明为何不采纳。

            直接输出 markdown 正文，不要加代码块围栏。结构：
            ## 根因结论
            ## 因果链
            ## 修复建议
            """;

    private static final int APPENDIX_MAX_ROWS = 20;
    /** 「未能确定根因」时列出的栈顶帧数。 */
    private static final int UNDETERMINED_TOP_FRAMES = 6;
    /** 「相关位置」里最多列几条没有角色标签的其它堆栈帧。 */
    private static final int OTHER_FRAME_ROWS = 3;

    private final AgentLlmClient llm;
    private final int maxTokens;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LogSynthesisNodeV2(AgentLlmClient llm,
                              @Value("${loganalysis.v2.synthesis-max-tokens:12000}") int maxTokens) {
        this.llm = llm;
        this.maxTokens = maxTokens;
    }

    @Override
    public String name() {
        return "SynthesisV2";
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> execute(Map<String, Object> input) {
        log.info("[SynthesisV2] 开始综合成文");

        Map<String, Object> output = new LinkedHashMap<>(input);
        EvidencePack pack = LogHypothesisNodeV2.packOf(input);
        List<Map<String, Object>> selected = input.get(LogVerifyNodeV2.KEY_SELECTED) instanceof List<?> l
                ? (List<Map<String, Object>>) l : List.of();
        List<String> evaluatorIssues = input.get(LogVerifyNodeV2.KEY_EVALUATOR_ISSUES) instanceof List<?> l
                ? (List<String>) l : List.of();
        String confidence = textOr(input.get("analysisConfidence"), "low");
        String patternType = textOr(input.get("patternType"), "其它");

        String markdown;
        if (selected.isEmpty()) {
            // 没有可用的假设：异常类型命中已知规则就用规则结论，没命中就只陈述事实
            LogExceptionRules.Facts facts = LogExceptionRules.factsOf(input);
            Optional<LogExceptionRules.Match> rule = LogExceptionRules.match(facts);
            if (rule.isPresent()) {
                LogExceptionRules.Match match = rule.get();
                log.info("[SynthesisV2] 无可用假设，异常类型命中已知规则: {} → {}", facts.exceptionType(), match.patternType());
                patternType = match.patternType();
                markdown = buildRuleMarkdown(input, pack, match, facts);
                output.put("fixSuggestions", withLocation(match.fixes(), codeLocationOf(facts, pack)));
                // 规则按异常类型下结论，不依赖被否决的假设；但规则看不到的东西（如校验的具体字段）仍要人核对
                confidence = "medium";
                output.put("patternConfidence", "high");
            } else {
                log.info("[SynthesisV2] 无可用假设，异常类型未命中已知规则: {}", facts.exceptionType());
                // 模型给的故障模式随假设一起作废，只认规则能从异常名判出来的
                patternType = LogHypothesisNodeV2.inferPatternType(parsedErrorOf(input), input.get("message"));
                markdown = buildUndeterminedMarkdown(input, pack, facts);
                output.put("fixSuggestions", List.of(undeterminedFix(codeLocationOf(facts, pack))));
                confidence = "low";
                output.put("patternConfidence", "low");
            }
            output.put("patternType", patternType);
        } else {
            output.put("fixSuggestions", fixSuggestionsOf(selected));
            markdown = null;
            if (llm.isAvailable()) {
                try {
                    markdown = llm.completeText(SYSTEM_PROMPT, buildUserPrompt(selected, evaluatorIssues, pack), maxTokens);
                } catch (Exception e) {
                    log.warn("[SynthesisV2] LLM 综合成文失败，改用确定性模板: {}", e.getMessage());
                }
            }
            if (markdown == null || markdown.isBlank()) {
                log.warn("[SynthesisV2] LLM 没有返回正文，改用结构化模板成文");
                markdown = buildMarkdownFromHypotheses(selected);
            }
        }

        // 先对原文做引用校验，再把编造的引用替换成「未验证」标记——替换之后就查不出它们了
        GroundingResult grounding = GroundingVerifier.verify(pack, markdown);
        markdown = Citations.toDisplay(Citations.markUnknown(markdown, pack::contains));
        output.put(KEY_MARKDOWN_GROUNDING,
                Map.of("citedIds", grounding.citedIds(), "unknownIds", grounding.unknownIds()));
        if (!grounding.unknownIds().isEmpty()) {
            markdown += "\n\n> 说明：" + Citations.UNVERIFIED_DISPLAY + " 在证据中找不到对应条目，相关表述未经证实。";
            confidence = "low";
        } else if (!selected.isEmpty() && !grounding.hasCitation()) {
            markdown = "> 注意：以下分析未引用任何图谱证据，请结合原始堆栈判断。\n\n" + markdown;
            confidence = "low";
        }
        markdown += renderEvidenceAppendix(pack, grounding.citedIds());

        output.put("rootCauseAnalysis", markdown);
        output.put("analysisConfidence", confidence);
        output.put("rawAnalysis", rawAnalysis(selected, evaluatorIssues));
        log.info("[SynthesisV2] 完成: hypotheses={}, evidence={}, cited={}, unknown={}, confidence={}",
                selected.size(), pack.size(), grounding.citedIds().size(), grounding.unknownIds().size(), confidence);
        return output;
    }

    private String buildUserPrompt(List<Map<String, Object>> selected, List<String> evaluatorIssues,
                                   EvidencePack pack) {
        StringBuilder sb = new StringBuilder("## 已验证的假设\n");
        for (Map<String, Object> h : selected) {
            sb.append("### ").append(h.get("id")).append(" ").append(h.get("title")).append('\n');
            sb.append("- 置信度：").append(h.get("confidence")).append('\n');
            sb.append("- 核实状态：").append(chainStatusLabel(String.valueOf(h.get("chainStatus")))).append('\n');
            sb.append("- 症状：").append(h.get("symptom")).append('\n');
            sb.append("- 根因：").append(h.get("rootCause")).append('\n');
            sb.append("- 因果链：\n");
            if (h.get("causalChain") instanceof List<?> chain) {
                chain.forEach(step -> sb.append("  - ").append(step).append('\n'));
            }
            Map<String, Object> fix = (Map<String, Object>) h.get("fix");
            sb.append("- 修复：[").append(fix.get("priority")).append("] ").append(fix.get("suggestion"))
                    .append("（").append(fix.get("affectedCode")).append("）；预期效果：")
                    .append(fix.get("expectedEffect")).append("\n\n");
        }
        if (!evaluatorIssues.isEmpty()) {
            sb.append("## 评审意见（必须逐条回应）\n");
            evaluatorIssues.forEach(issue -> sb.append("- ").append(issue).append('\n'));
        }
        sb.append("\n## 证据表（编号 | 类型 | 说明）\n").append(pack.render(12000));
        sb.append("\n请按规则输出报告，不要输出「证据清单」，它会被自动追加。");
        return sb.toString();
    }

    /** 命中已知规则时的报告：结论、原因、修复建议都来自规则，位置来自证据表里的堆栈帧与控制器。 */
    private String buildRuleMarkdown(Map<String, Object> input, EvidencePack pack,
                                     LogExceptionRules.Match match, LogExceptionRules.Facts facts) {
        StringBuilder sb = new StringBuilder("## 根因结论\n\n");
        sb.append(ruleBanner(input)).append("\n\n");
        sb.append("- 故障模式：").append(match.patternType()).append('\n');
        sb.append("- 结论：").append(match.conclusion()).append('\n');
        appendLocations(sb, facts, pack);

        sb.append("\n## 因果链\n\n");
        int no = 1;
        for (String cause : match.causes()) {
            sb.append(no++).append(". ").append(cause).append('\n');
        }
        appendUpstream(sb, pack);

        sb.append("\n## 修复建议\n\n");
        for (Map<String, Object> fix : withLocation(match.fixes(), codeLocationOf(facts, pack))) {
            sb.append("- **[").append(fix.get("priority")).append("]** ").append(fix.get("suggestion"));
            String code = textOr(fix.get("affectedCode"), "");
            if (!code.isEmpty()) {
                sb.append("（位置：`").append(code).append("`）");
            }
            sb.append("；预期效果：").append(fix.get("expectedEffect")).append('\n');
        }
        return sb.toString();
    }

    /**
     * 规则也没命中时的报告：只陈述从堆栈里直接读到的事实，明确写「自动规则未能确定根因」。
     * 不按故障模式套固定的修复建议——那样容易给出和真实原因不相干的结论。
     */
    private String buildUndeterminedMarkdown(Map<String, Object> input, EvidencePack pack,
                                             LogExceptionRules.Facts facts) {
        StringBuilder sb = new StringBuilder("## 根因结论\n\n");
        sb.append(fallbackBanner(input)).append("\n\n");
        sb.append("- **自动规则未能确定根因**：异常类型 ").append(code(typeLabel(facts)))
                .append(" 不在已知规则内，模型也没有给出通过验证的假设。下面只是从堆栈和日志里直接读到的事实，不是结论。\n");
        sb.append("- 异常消息：").append(facts.messageForDisplay() == null ? "（无）" : facts.messageForDisplay()).append('\n');
        String request = facts.requestLabel();
        if (request != null) {
            sb.append("- 日志里的请求：").append(request).append('\n');
        }
        appendLocations(sb, facts, pack);
        List<String> top = topFramesOf(input);
        sb.append("- 栈顶几帧：\n");
        if (top.isEmpty()) {
            sb.append("  - （堆栈里没有可解析的帧）\n");
        }
        for (int i = 0; i < top.size(); i++) {
            sb.append("  ").append(i + 1).append(". ").append(top.get(i)).append('\n');
        }

        sb.append("\n## 因果链\n\n");
        appendUpstream(sb, pack);

        sb.append("\n## 修复建议\n\n")
                .append("- 自动规则未能确定根因，这次不按故障模式套固定的修复建议。")
                .append("可以带上项目路径重新分析，让模型结合图谱和源码给出假设；或对照上面的异常类型、消息和栈顶帧人工判断。\n");
        return sb.toString();
    }

    /**
     * 命中已知规则时报告开头的说明：结论来自规则，不依赖被否决的假设。
     * 「模型没参与」与「模型给出的假设都没通过验证」要分开写（2026-12-08 全量 E2E 实测）。
     */
    static String ruleBanner(Map<String, Object> input) {
        Object total = hypothesesTotal(input);
        if (total instanceof Number n && n.intValue() > 0) {
            return "> 模型给出了 " + n + " 条根因假设，均未通过验证（理由见「验证结果」）；"
                    + "以下结论由已知规则按异常类型直接给出，不依赖这些假设。";
        }
        return "> LLM 未参与本次分析；以下结论由已知规则按异常类型直接给出。";
    }

    /** 规则也没命中时报告开头的说明。 */
    static String fallbackBanner(Map<String, Object> input) {
        Object total = hypothesesTotal(input);
        if (total instanceof Number n && n.intValue() > 0) {
            return "> 模型给出了 " + n + " 条根因假设，均未通过验证（理由见「验证结果」），自动规则也没能确定根因；"
                    + "以下只是从堆栈与调用图里读出的事实，置信度：低。";
        }
        return "> LLM 未参与本次分析，自动规则也没能确定根因；以下只是从堆栈与调用图里读出的事实，置信度：低。";
    }

    private static Object hypothesesTotal(Map<String, Object> input) {
        if (input.get(LogVerifyNodeV2.KEY_VERIFICATION) instanceof Map<?, ?> verification
                && verification.get("overall") instanceof Map<?, ?> overall) {
            return overall.get("total");
        }
        return null;
    }

    /** 「相关位置」的几行：图谱里对上的控制器方法、日志里的请求、抛出点与项目内最近调用方。 */
    private static void appendLocations(StringBuilder sb, LogExceptionRules.Facts facts, EvidencePack pack) {
        sb.append("- 相关位置：\n");
        String controller = facts == null ? null : facts.controllerRef();
        for (String location : LogExceptionRules.locationsOf(facts)) {
            sb.append("  - ").append(location);
            if (controller != null && location.startsWith("控制器方法")) {
                EvidenceAnchor entry = findAnchor(pack, "entry", controller);
                if (entry != null) {
                    sb.append(" [[").append(entry.id()).append("]]");
                }
            }
            sb.append('\n');
        }
        boolean thrownByFramework = false;
        int others = 0;
        for (EvidenceAnchor a : pack.list()) {
            if (!"frame".equals(a.kind())) {
                continue;
            }
            String role = roleOf(a.summary());
            if (LogKgEvidenceNodeV2.isThrowSite(role)) {
                thrownByFramework = LogKgEvidenceNodeV2.isFrameworkThrowSite(role);
                sb.append("  - 抛出点：`").append(a.methodRef()).append("()`（")
                        .append(thrownByFramework ? "框架类" : "项目类").append("） [[").append(a.id()).append("]]\n");
            } else if (LogKgEvidenceNodeV2.ROLE_PROJECT_CALLER.equals(role)) {
                sb.append("  - 项目内最近调用方：`").append(a.methodRef()).append("()`");
                if (thrownByFramework) {
                    // 别再把离栈顶最近的项目帧当成出错的地方（2026-12-14 真机实测：过滤器被贴成了抛出点）
                    sb.append("（异常不是这里抛的：它只是调用链上离栈顶最近的项目代码，与问题是否有关要看它的逻辑）");
                }
                sb.append(" [[").append(a.id()).append("]]\n");
            } else if (others < OTHER_FRAME_ROWS) {
                // 调用链上更靠外的帧；没有角色标签的旧数据也按堆栈帧列出，保证能被引用进证据清单
                others++;
                sb.append("  - 调用链上的其它帧：`").append(a.methodRef()).append("()` [[").append(a.id()).append("]]\n");
            }
        }
    }

    /** 因果链一节里来自调用图的部分：上游调用链与可达的入口点。 */
    private static void appendUpstream(StringBuilder sb, EvidencePack pack) {
        List<EvidenceAnchor> upstream = pack.list().stream().filter(a -> "upstream".equals(a.kind())).toList();
        if (upstream.isEmpty()) {
            sb.append("- 调用图中没有找到上游调用信息（项目未建图，或相关方法不在图中）。\n");
        } else {
            upstream.forEach(a -> sb.append("- ").append(a.summary()).append(" [[").append(a.id()).append("]]\n"));
        }
        // 日志里的请求对应的控制器方法已经在「相关位置」里列过，这里不重复
        List<EvidenceAnchor> entries = pack.list().stream()
                .filter(a -> "entry".equals(a.kind()) && !String.valueOf(a.summary()).startsWith("日志里的请求"))
                .toList();
        if (!entries.isEmpty()) {
            sb.append("\n可达的入口点：\n");
            entries.forEach(a -> sb.append("- ").append(a.summary()).append(" [[").append(a.id()).append("]]\n"));
        }
    }

    /**
     * 修复建议落在哪段代码上：图谱里对上的控制器方法，其次是项目类里的抛出点。
     * 异常是框架类抛的、又没对上控制器时不给位置（「项目内最近调用方」只是离栈顶最近的项目代码，
     * 把它当成要改的地方会误导）；请求行与调用方在报告的「相关位置」里另有说明。
     */
    static String codeLocationOf(LogExceptionRules.Facts facts, EvidencePack pack) {
        String controller = facts == null ? null : facts.controllerRef();
        if (controller != null) {
            return controller;
        }
        for (EvidenceAnchor a : pack.list()) {
            if ("frame".equals(a.kind()) && a.methodRef() != null
                    && LogKgEvidenceNodeV2.ROLE_THROW_SITE_PROJECT.equals(roleOf(a.summary()))) {
                return a.methodRef();
            }
        }
        return "";
    }

    /** 规则给的修复建议没写位置时，补上报告里定位到的代码位置。 */
    private static List<Map<String, Object>> withLocation(List<Map<String, Object>> fixes, String location) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> fix : fixes) {
            if (textOr(fix.get("affectedCode"), "").isEmpty() && !location.isEmpty()) {
                Map<String, Object> copy = new LinkedHashMap<>(fix);
                copy.put("affectedCode", location);
                out.add(copy);
            } else {
                out.add(fix);
            }
        }
        return out;
    }

    /** 规则没命中时唯一的一条建议：如实说没有结论，不套固定建议表。 */
    private static Map<String, Object> undeterminedFix(String location) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("suggestion", "自动规则未能确定根因，未给出修复建议：请带上项目路径重新分析，"
                + "或对照报告里的异常类型、消息和栈顶帧人工判断");
        s.put("priority", "P2");
        s.put("affectedCode", location);
        s.put("expectedEffect", "定位到真实根因后再给修复方案");
        return s;
    }

    /** 证据说明末尾方括号里的角色标签，如「抛出点·框架类」；没有则返回空串。 */
    private static String roleOf(String summary) {
        if (summary == null) {
            return "";
        }
        int open = summary.lastIndexOf('[');
        return open >= 0 && summary.endsWith("]") ? summary.substring(open + 1, summary.length() - 1) : "";
    }

    private static EvidenceAnchor findAnchor(EvidencePack pack, String kind, String methodRef) {
        return pack.list().stream()
                .filter(a -> kind.equals(a.kind()) && methodRef.equals(a.methodRef()))
                .findFirst()
                .orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static List<String> topFramesOf(Map<String, Object> input) {
        if (input.get(LogKgEvidenceNodeV2.KEY_STACK_TOP) instanceof List<?> listed) {
            return (List<String>) listed;
        }
        String stackTrace = input.get("stackTrace") instanceof String s ? s : null;
        return LogExceptionRules.topFrames(stackTrace, UNDETERMINED_TOP_FRAMES);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parsedErrorOf(Map<String, Object> input) {
        return input.get("parsedError") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    /** 异常的类型标签：简单类名，能拿到全限定名时一并写出。 */
    private static String typeLabel(LogExceptionRules.Facts facts) {
        String type = facts.exceptionType() == null ? "未知" : facts.exceptionType();
        return facts.exceptionFqcn() == null || facts.exceptionFqcn().equals(type) ? type
                : facts.exceptionFqcn() + "（" + type + "）";
    }

    private static String code(String s) {
        return "`" + s + "`";
    }

    /** LLM 综合成文失败时的报告：按假设逐条列出，不加工。 */
    @SuppressWarnings("unchecked")
    static String buildMarkdownFromHypotheses(List<Map<String, Object>> selected) {
        StringBuilder sb = new StringBuilder("## 根因结论\n\n");
        for (Map<String, Object> h : selected) {
            sb.append("### ").append(h.get("title"))
                    .append("（置信度：").append(h.get("confidence"))
                    .append("，").append(chainStatusLabel(String.valueOf(h.get("chainStatus")))).append("）\n\n");
            sb.append("- 症状：").append(h.get("symptom")).append('\n');
            sb.append("- 根因：").append(h.get("rootCause")).append('\n');
            sb.append("- 因果链：\n");
            if (h.get("causalChain") instanceof List<?> chain) {
                chain.forEach(step -> sb.append("  - ").append(step).append('\n'));
            }
            sb.append('\n');
        }
        sb.append("## 修复建议\n\n");
        for (Map<String, Object> h : selected) {
            Map<String, Object> fix = (Map<String, Object>) h.get("fix");
            sb.append("- **[").append(fix.get("priority")).append("]** ").append(fix.get("suggestion"))
                    .append("（`").append(fix.get("affectedCode")).append("`）").append('\n');
        }
        return sb.toString();
    }

    /** 从通过的假设里提取修复建议，键名与 v1 ReportNode 消费的一致。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> fixSuggestionsOf(List<Map<String, Object>> selected) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> h : selected) {
            Map<String, Object> fix = (Map<String, Object>) h.get("fix");
            String suggestion = textOr(fix.get("suggestion"), "");
            if (suggestion.isEmpty() || !seen.add(suggestion)) {
                continue;
            }
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("suggestion", suggestion);
            s.put("priority", textOr(fix.get("priority"), "P2"));
            s.put("affectedCode", fix.get("affectedCode"));
            s.put("expectedEffect", fix.get("expectedEffect"));
            out.add(s);
        }
        return out;
    }

    /** 证据清单由代码追加：优先列出正文引用过的证据。 */
    static String renderEvidenceAppendix(EvidencePack pack, List<String> citedIds) {
        List<EvidenceAnchor> rows = new ArrayList<>();
        if (citedIds.isEmpty()) {
            pack.list().stream().limit(APPENDIX_MAX_ROWS).forEach(rows::add);
        } else {
            for (String id : citedIds) {
                if (rows.size() >= APPENDIX_MAX_ROWS) {
                    break;
                }
                EvidenceAnchor a = pack.get(id);
                if (a != null) {
                    rows.add(a);
                }
            }
        }
        StringBuilder sb = new StringBuilder("\n\n## 证据清单\n\n| 编号 | 类型 | 说明 |\n|---|---|---|\n");
        for (EvidenceAnchor a : rows) {
            sb.append("| ").append(a.id()).append(" | ").append(a.kindLabel()).append(" | ")
                    .append(a.summary().replace("|", "\\|").replace("\n", " ").replace("\r", " "))
                    .append(" |\n");
        }
        return sb.toString();
    }

    static String chainStatusLabel(String chainStatus) {
        return switch (chainStatus) {
            case LogVerifyNodeV2.CHAIN_VERIFIED -> "已由调用图证实";
            case LogVerifyNodeV2.CHAIN_STACK_VERIFIED -> "堆栈已证实";
            default -> "未验证";
        };
    }

    private String rawAnalysis(List<Map<String, Object>> selected, List<String> evaluatorIssues) {
        try {
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("version", "v2.0");
            raw.put("hypotheses", selected.stream().map(h -> Map.of(
                    "id", textOr(h.get("id"), ""),
                    "title", textOr(h.get("title"), ""),
                    "confidence", textOr(h.get("confidence"), "low"),
                    "chainStatus", textOr(h.get("chainStatus"), "unknown"))).toList());
            raw.put("evaluatorIssues", evaluatorIssues);
            return objectMapper.writeValueAsString(raw);
        } catch (Exception e) {
            return "{\"version\":\"v2.0\"}";
        }
    }

    private static String textOr(Object raw, String fallback) {
        return raw == null || String.valueOf(raw).isBlank() ? fallback : String.valueOf(raw);
    }
}
