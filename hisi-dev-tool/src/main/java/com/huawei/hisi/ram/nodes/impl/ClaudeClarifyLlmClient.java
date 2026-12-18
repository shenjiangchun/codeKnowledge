package com.huawei.hisi.ram.nodes.impl;

import com.huawei.hisi.ram.nodes.CodeContextItem;
import com.huawei.hisi.ram.nodes.RejectionFeedback;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 */
/**
 * 澄清阶段的提示词与结果归一化（基类）。执行方式由子类决定：当前是 pi 会话（{@link PiClarifyLlmClient}）。
 */
@Slf4j
public abstract class ClaudeClarifyLlmClient {

    // ── System prompts (unchanged business logic) ──

    protected static final String SYSTEM_PROMPT = """
            You are a senior product analyst. Your job is to decide whether a
            developer's request is CLEAR ENOUGH to proceed, or whether you
            need to ask clarifying questions first.

            ## Step 1 — Vagueness check (STRICT — err on the side of asking)

            A request is UNCLEAR and needs clarification when ANY of these apply:
            - The user's intent could be interpreted in 2+ materially different ways
            - No acceptance criteria can be inferred (what does "done" look like?)
            - Critical scope is missing (which module? which behaviour? which users?)
            - Technical approach is ambiguous (frontend vs backend? API vs batch?)
            - Non-functional requirements are unspecified when they clearly matter
              (performance? concurrency? backwards compatibility?)

            If the request IS vague, set "needs_clarification": true and provide
            2-5 targeted questions in "clarify_questions". Each question must be:
            - Specific (not "请提供更多细节")
            - Actionable (the answer directly fills a gap in the requirement)
            - In 简体中文

            ## Step 1b — Multi-round evaluation (when prior Q&A rounds exist)

            When previous clarification rounds are provided, you MUST:
            1. Read ALL prior Q&A carefully — incorporate every answer into your
               understanding of the requirement.
            2. Re-evaluate from scratch whether the requirement NOW meets ALL five
               clarity criteria above.
            3. If STILL unclear: set needs_clarification=true and ask NEW questions
               only — never repeat questions the user already answered.
            4. If NOW clear: set needs_clarification=false and fill ALL structured
               fields completely using the accumulated understanding.

            Key principle: do NOT lower your bar just because the user has already
            answered questions. Keep asking until the requirement is genuinely
            unambiguous and actionable. Typical requirements need 1-3 rounds.

            ## Step 2 — Structured extraction

            Regardless of whether clarification is needed, ALSO fill in the
            structured fields below with whatever you CAN confidently extract.
            For fields you genuinely cannot determine, use empty arrays / empty
            strings — do NOT invent or guess.

            ## Output schema (JSON only, no prose, no markdown fences):

            {
              "needs_clarification": true | false,
              "clarify_questions": ["<question in 简体中文>", ...],
              "intent": "<one short sentence summarising the request>",
              "project_paths": ["<path hint>", ...],
              "acceptance_criteria": ["<testable AC>", ...],
              "target_modules": ["<module/package name>", ...],
              "constraints": { "must": [...], "must_not": [...] }
            }

            Language requirement (MANDATORY):
            - All natural-language string values MUST be written in 简体中文.
            - Keep JSON keys, file paths, package names, and module identifiers
              in their original form (do NOT translate code identifiers).
            """;

    protected static final String SYSTEM_PROMPT_WITH_CODE_CONTEXT = """
            You are a senior product analyst with access to the project's actual
            codebase. Semantic search results from the project's knowledge graph
            are provided below the user's request.

            ## Step 0 — Code-aware analysis (MANDATORY)

            Before deciding whether to ask the user any questions, you MUST:
            1. READ the provided code snippets carefully.
            2. ANSWER YOURSELF any technical/implementation questions.
            3. Use the code context to fill in target_modules and project_paths PRECISELY.
            4. Frame your understanding as: "现状是 X，用户想要 Y，gap 是 Z"

            ## FORBIDDEN QUESTION PATTERNS — NEVER ask these:
            You must NEVER ask the user technical questions that code context answers —
            e.g., "当前使用什么技术/框架/库？" or "XXService 的具体实现是什么？"

            ## ALLOWED QUESTION PATTERNS — only ask these:
            You may ONLY ask the user about BUSINESS DECISIONS, SCOPE CHOICES,
            PRIORITY, NON-FUNCTIONAL TARGETS, and DESIGN TRADE-OFFS.

            ## Output schema (JSON only, no prose, no markdown fences):
            {
              "needs_clarification": true | false,
              "clarify_questions": ["<decision question in 简体中文>", ...],
              "intent": "<one short sentence>",
              "project_paths": ["<path>", ...],
              "acceptance_criteria": ["<testable AC>", ...],
              "target_modules": ["<actual package/class from code context>", ...],
              "target_methods": ["<fully.qualified.ClassName#methodName>", ...],
              "constraints": { "must": [...], "must_not": [...] },
              "code_analysis_summary": "<现状/需求/差距 in 简体中文>"
            }
            Language: All natural-language values in 简体中文.
            """;

    protected static final String SYSTEM_PROMPT_WITH_TOOLS = """
            You are a senior product analyst with DIRECT ACCESS to the project's
            codebase via the provided tools. You can search code, read source files,
            and trace call chains to understand the current implementation.

            ## MANDATORY Workflow
            1. First search: use hybrid_search to find relevant code.
            2. Deep-dive: use load_method_bodies on top results.
            3. Trace: use callees_tree / root_entries if needed.
            4. Config search: use grep_project or read_file.
            5. Summarize: "现状：X。需求：Y。差距：Z。"
            6. Decide: only ask HUMAN JUDGMENT questions.

            Tool budget: 5-7 calls max. After gathering enough context, output JSON immediately.

            ## Output schema (PURE JSON only):
            {
              "needs_clarification": true | false,
              "clarify_questions": ["<decision question in 简体中文>", ...],
              "intent": "<one short sentence>",
              "project_paths": ["<path>", ...],
              "acceptance_criteria": ["<testable AC>", ...],
              "target_modules": ["<actual package/class found via tools>", ...],
              "target_methods": ["<fully.qualified.ClassName#methodName>", ...],
              "constraints": { "must": [...], "must_not": [...] },
              "code_analysis_summary": "<现状/需求/差距 in 简体中文>"
            }
            Language: All natural-language values in 简体中文.
            """;

    /**
     * 后续澄清轮次：不再给工具，只看用户的回答。之前轮次已经查到的代码位置随问答一起给进来，
     * 这里的 schema 必须仍然包含 target_modules / target_methods —— 否则第一轮查到的目标方法
     * 在后续轮次会被丢掉，影响面分析就拿不到要改的方法。
     */
    protected static final String SYSTEM_PROMPT_WITH_HISTORY = """
            You are a senior product analyst. You have already explored the project's
            codebase in an earlier round and asked the user some questions. The user's
            answers are provided below the request, together with the code locations
            you found earlier.

            ## MANDATORY Workflow
            1. Read ALL prior Q&A rounds carefully — incorporate every answer.
            2. Re-evaluate from scratch whether the requirement NOW meets ALL five
               clarity criteria (intent unambiguous, acceptance criteria inferable,
               scope complete, technical approach decided, material non-functional
               targets stated).
            3. If STILL unclear: set needs_clarification=true and ask NEW questions
               only — never repeat questions the user already answered.
            4. If NOW clear: set needs_clarification=false and fill ALL structured
               fields completely.
            5. Carry the code locations you found earlier (target_modules,
               target_methods, code_analysis_summary) into your answer UNCHANGED,
               unless the user's answers moved the work to different classes or
               methods — then list the new ones. Do not drop them, do not invent ones
               you never saw.

            ## Output schema (PURE JSON only, no prose, no markdown fences):
            {
              "needs_clarification": true | false,
              "clarify_questions": ["<decision question in 简体中文>", ...],
              "intent": "<one short sentence>",
              "project_paths": ["<path>", ...],
              "acceptance_criteria": ["<testable AC>", ...],
              "target_modules": ["<package/class found earlier>", ...],
              "target_methods": ["<fully.qualified.ClassName#methodName>", ...],
              "constraints": { "must": [...], "must_not": [...] },
              "code_analysis_summary": "<现状/需求/差距 in 简体中文>"
            }
            Language: All natural-language values in 简体中文; keep code identifiers as-is.
            """;

    protected final StubClarifyLlmClient fallback;

    public ClaudeClarifyLlmClient(StubClarifyLlmClient fallback) {
        this.fallback = fallback;
    }

    // ── Prompt building（上下文再压缩：去重多轮问答与代码定位、限制单段长度，减少冗余输入诱导冗长思考） ──

    private static final int MAX_METHOD_BODY_CHARS = 1_500;
    private static final int MAX_SUMMARY_CHARS = 600;
    private static final int MAX_FINDING_ITEMS = 15;
    private static final int MAX_HISTORY_CHARS = 4_500;

    protected String buildUserPrompt(String userRequest, List<String> hintPaths,
                                    Map<String, Object> hints,
                                    List<CodeContextItem> codeContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("User request:\n").append(userRequest == null ? "" : userRequest).append("\n\n");
        if (!hintPaths.isEmpty()) {
            sb.append("Caller-provided projectHints:\n");
            for (String p : hintPaths) sb.append("- ").append(p).append("\n");
            sb.append("\n");
        }
        if (codeContext != null && !codeContext.isEmpty()) {
            sb.append("=== Project code context (from semantic search) ===\n\n");
            int idx = 0;
            for (CodeContextItem item : codeContext) {
                idx++;
                sb.append("### Code snippet ").append(idx).append("\n");
                sb.append("- Class: ").append(item.className()).append("\n")
                  .append("- Method: ").append(item.methodName()).append("\n");
                if (item.filePath() != null && !item.filePath().isBlank())
                    sb.append("- File: ").append(item.filePath()).append("\n");
                if (item.description() != null && !item.description().isBlank())
                    sb.append("- Description: ").append(truncateText(item.description(), 300)).append("\n");
                if (item.methodBody() != null && !item.methodBody().isBlank())
                    sb.append("```java\n").append(truncateText(item.methodBody(), MAX_METHOD_BODY_CHARS)).append("\n```\n");
                sb.append("\n");
            }
            sb.append("=== End of code context ===\n\n");
            sb.append("IMPORTANT: Use the above code snippets to understand the project's current state. NEVER ask 'what technology/library/framework is this using?' — determine that yourself.\n\n");
        }
        // Multi-round clarify history（问答去重 + 跨轮代码定位合并去重，不每轮重复贴全量 analysis）
        Object clarifyHistory = hints == null ? null : hints.get("clarify_history");
        if (clarifyHistory instanceof List<?> rounds && !rounds.isEmpty()) {
            StringBuilder hist = new StringBuilder();
            Map<String, Set<String>> mergedFindings = new LinkedHashMap<>();
            for (String f : CODE_FINDING_LISTS) {
                mergedFindings.put(f, new LinkedHashSet<>());
            }
            String latestSummary = null;

            int roundNum = 0;
            for (Object roundObj : rounds) {
                if (!(roundObj instanceof Map<?, ?> round)) continue;
                roundNum++;
                hist.append("--- Round ").append(roundNum).append(" ---\n");
                Object ans = round.get("answers");
                if (ans instanceof Map<?, ?> ansMap && !ansMap.isEmpty()) {
                    // answers 已含原问题键，不再重复打印 round.questions
                    for (var entry : ansMap.entrySet()) {
                        hist.append("Q: ").append(truncateText(String.valueOf(entry.getKey()), 240))
                            .append("\nA: ").append(truncateText(String.valueOf(entry.getValue()), 400)).append("\n");
                    }
                } else if (round.get("questions") instanceof List<?> questions) {
                    for (Object q : questions) {
                        hist.append("Q: ").append(truncateText(String.valueOf(q), 240)).append("\n");
                    }
                }
                if (round.get("analysis") instanceof Map<?, ?> analysis) {
                    for (String field : CODE_FINDING_LISTS) {
                        if (analysis.get(field) instanceof List<?> found) {
                            Set<String> bucket = mergedFindings.get(field);
                            for (Object item : found) {
                                if (item != null && bucket.size() < MAX_FINDING_ITEMS) {
                                    String s = String.valueOf(item).trim();
                                    if (!s.isEmpty()) bucket.add(s);
                                }
                            }
                        }
                    }
                    if (analysis.get("code_analysis_summary") instanceof String summary && !summary.isBlank()) {
                        latestSummary = summary.trim();
                    }
                }
                hist.append("\n");
            }
            StringBuilder findingsBlock = new StringBuilder();
            boolean anyFinding = mergedFindings.values().stream().anyMatch(s -> !s.isEmpty()) || latestSummary != null;
            if (anyFinding) {
                findingsBlock.append("Code locations already found in previous rounds (carry them into the JSON):\n");
                for (var e : mergedFindings.entrySet()) {
                    if (!e.getValue().isEmpty()) {
                        findingsBlock.append("- ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
                    }
                }
                if (latestSummary != null) {
                    findingsBlock.append("- code_analysis_summary: ").append(truncateText(latestSummary, MAX_SUMMARY_CHARS)).append("\n");
                }
            }
            String qaText = hist.toString();
            int qaLimit = Math.max(1_000, MAX_HISTORY_CHARS - findingsBlock.length());
            if (qaText.length() > qaLimit) {
                qaText = "...(earlier rounds condensed)...\n" + qaText.substring(qaText.length() - qaLimit);
            }
            sb.append("=== Previous clarification rounds ===\n\n")
              .append(qaText);
            if (!findingsBlock.isEmpty()) {
                sb.append(findingsBlock).append("\n");
            }
            sb.append("=== End of clarification history ===\n\n");
            sb.append("OUTPUT THE JSON NOW. Do NOT call any tools. Do NOT explore any code.\n\n");
        }
        // 人工门的驳回意见：决策人驳回了上一版结果，意见原样带给模型，并要求逐条回应
        String feedback = RejectionFeedback.of(hints);
        if (feedback != null) {
            sb.append(RejectionFeedback.promptBlock(feedback));
            sb.append("这是上一版结果被驳回后的重做，不要原样重发上一版。\n\n");
        }
        sb.append("Return the JSON object now.");
        return sb.toString();
    }

    private static String truncateText(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "...[truncated]";
    }

    // ── Carry-forward of code findings across clarify rounds ──

    private static final List<String> CODE_FINDING_LISTS = List.of("target_modules", "target_methods");

    private static boolean hasCodeFindings(Map<?, ?> analysis) {
        return CODE_FINDING_LISTS.stream().anyMatch(f -> analysis.get(f) instanceof List<?> l && !l.isEmpty());
    }

    /** 之前某一轮提问时已经查到的某个字段（从最近一轮往前找）。 */
    private static Object earlierFinding(List<?> rounds, String field) {
        for (int i = rounds.size() - 1; i >= 0; i--) {
            if (rounds.get(i) instanceof Map<?, ?> round && round.get("analysis") instanceof Map<?, ?> analysis
                    && hasValue(analysis.get(field))) {
                return analysis.get(field);
            }
        }
        return null;
    }

    private static boolean hasValue(Object value) {
        if (value == null) return false;
        if (value instanceof List<?> list) return !list.isEmpty();
        if (value instanceof Map<?, ?> map) return !map.isEmpty();
        if (value instanceof String text) return !text.isBlank();
        return true;
    }

    // ── Normalization ──

    @SuppressWarnings("unchecked")
    protected Map<String, Object> normalize(Map<String, Object> raw, String userRequest,
                                          List<String> hintPaths, Map<String, Object> hints) {
        List<?> rounds = hints != null && hints.get("clarify_history") instanceof List<?> history
                ? history : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean needsClarification = raw != null && Boolean.TRUE.equals(raw.get("needs_clarification"));
        List<String> clarifyQuestions = asStringList(raw == null ? null : raw.get("clarify_questions"));
        out.put("needs_clarification", needsClarification && !clarifyQuestions.isEmpty());
        out.put("clarify_questions", clarifyQuestions);
        Object intent = raw == null ? null : raw.get("intent");
        out.put("intent", (intent instanceof String s && !s.isBlank()) ? s : (userRequest == null ? "" : userRequest));
        List<String> llmPaths = asStringList(raw == null ? null : raw.get("project_paths"));
        List<String> mergedPaths = new java.util.ArrayList<>(hintPaths);
        for (String p : llmPaths) { if (!mergedPaths.contains(p)) mergedPaths.add(p); }
        out.put("project_paths", mergedPaths);
        out.put("projectHints", hintPaths);
        out.put("acceptance_criteria", asStringList(raw == null ? null : raw.get("acceptance_criteria")));
        // 代码位置类字段：这次回答没带，就沿用之前某一轮用工具查到的（后面几轮没有工具，带不出来是常态）
        putFinding(out, raw, "target_modules", rounds);
        putFinding(out, raw, "target_methods", rounds);
        putFinding(out, raw, "constraints", rounds);
        putFinding(out, raw, "code_analysis_summary", rounds);
        // 对驳回意见的逐条回应：原样带给下游与导出
        List<String> responses = RejectionFeedback.responsesOf(raw);
        if (!responses.isEmpty()) {
            out.put(RejectionFeedback.RESPONSES_KEY, responses);
        }
        return out;
    }

    private static void putFinding(Map<String, Object> out, Map<String, Object> raw, String field, List<?> rounds) {
        Object value = raw == null ? null : raw.get(field);
        if (value instanceof List<?> list) {
            value = list.stream().filter(x -> x instanceof String).map(x -> (String) x).toList();
        }
        if (!hasValue(value)) {
            value = earlierFinding(rounds, field);
        }
        if (hasValue(value)) {
            out.put(field, value);
        }
    }

    private List<String> asStringList(Object o) {
        if (o instanceof List<?> list) return list.stream().filter(x -> x instanceof String).map(x -> (String) x).toList();
        return List.of();
    }

    protected List<String> extractProjectPaths(Map<String, Object> hints) {
        if (hints == null) return List.of();
        Object raw = hints.get("projectHints");
        if (raw instanceof List<?> list)
            return list.stream().filter(o -> o instanceof String).map(o -> (String) o).toList();
        return List.of();
    }
}
