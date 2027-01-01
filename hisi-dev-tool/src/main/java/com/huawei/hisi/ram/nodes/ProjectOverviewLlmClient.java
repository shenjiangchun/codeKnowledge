package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.ram.kg.dto.CallTreeNode;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.kg.dto.Seed;
import com.huawei.hisi.agentflow.AgentLlmClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLM client for generating project overview reports.
 *
 * <p>Takes KG-collected data and produces a Markdown report
 * helping new employees understand project structure, core call chains,
 * modules, and technology stack.</p>
 */
@Slf4j
@Component
public class ProjectOverviewLlmClient {

    private static final String SYSTEM_PROMPT = """
            你是一名资深技术导师，负责根据用户问题分析项目代码并生成技术报告。
            你将收到知识图谱（KG）收集的项目数据和用户的具体问题，需要分析并生成一份易懂的Markdown报告。

            你必须返回一个 JSON 对象（不要 prose、不要 markdown fences），结构如下：

            {
              "entry_points_summary": "与用户问题相关的入口点概览",
              "core_call_chains": [
                {
                  "method": "类名#方法名",
                  "description": "调用链描述（需说明与用户问题的关联）",
                  "depth": 3,
                  "key_callees": ["下游方法1", "下游方法2"]
                }
              ],
              "modules_analysis": "模块划分分析（聚焦用户问题相关部分）",
              "tech_stack": {
                "framework": "框架名称",
                "database": "数据库",
                "mq": "消息队列",
                "external_services": ["外部服务1", "外部服务2"]
              },
              "recommendations": [
                {
                  "topic": "建议主题",
                  "detail": "建议详情",
                  "basis": "这条建议依据的是上面哪条数据（入口 / 调用链 / 扫描结果）：直接写那条数据，不用以「依据」开头"
                }
              ],
              "markdown_report": "完整Markdown格式报告（使用\\n换行）"
            }

            核心原则：
            1. **必须聚焦用户问题**：报告内容应直接回答用户的问题，不相关的信息可省略
            2. 使用通俗易懂的语言，避免过多技术术语
            3. 入口点按类型分类，重点说明与问题相关的入口点
            4. 核心调用链以「核心入口调用链」为准（平台已按入口重要度从图谱展开、并原样写进了报告）：
               每条写清业务含义和与问题的关联；关键词检索到的调用链作为补充。不要在 markdown_report 里重抄整棵调用树
            5. 模块分析聚焦问题涉及的模块
            6. 技术栈识别基于桥接类型推断
            7. 推荐部分指导如何解决问题或深入理解
            8. markdown_report 包含完整报告，结构清晰，直接回答用户问题
            9. **绝对禁止**在 JSON 之外添加任何文本——只输出纯 JSON
            10. 提示词里给了「确定性扫描结果（以此为准）」：包体量、文件行数、哪些控制器直接持有仓库或驱动、图谱新鲜度、测试源码规模，
                这些数字直接引用，不要按图谱检索结果另估；「最该治理的包」按扫描出的体量和控制器依赖来排；
                扫描结果里没有列出的事实不要写成「没有」或「缺乏」——有没有测试、测试多大规模以扫描给出的测试源码数字为准
            11. **建议必须有依据**：每条建议的 basis 写明它依据上面哪条数据（入口、调用链、扫描结果），markdown_report 里的建议也把这句依据带上。
                数据里看不出项目有没有某项能力（校验、异常处理、并发控制等）时，不要断言「缺少 / 没有」并建议补，写成「建议核对：…」；
                调用链里已经能看到的方法，不要再建议补
            """;

    private final AgentLlmClient llm;

    public ProjectOverviewLlmClient(AgentLlmClient llm) {
        this.llm = llm;
    }

    /**
     * Extract technical keywords from user's natural language question.
     * Converts Chinese business concepts to likely code naming patterns.
     *
     * @param question User's natural language question (e.g., "知识图谱是如何生成的")
     * @return List of technical search terms (e.g., ["KnowledgeGraphBuilder", "scanProject", "parseFile"])
     */
    public List<String> extractKeywords(String question) {
        log.info("[RAM][ProjectOverviewLlmClient] extractKeywords from: {}", question);

        if (question == null || question.isBlank()) {
            return List.of("main handler process service");
        }

        if (!llm.isAvailable()) {
            log.warn("[RAM][ProjectOverviewLlmClient] Claude unavailable — using fallback keywords");
            return fallbackKeywords(question);
        }

        String keywordPrompt = """
                你是一个技术助手，负责从用户的自然语言问题中提取可能用于搜索代码的技术关键词。

                用户问题：%s

                请分析问题，提取可能相关的代码命名模式，返回 JSON 数组格式：
                {
                  "keywords": ["Keyword1", "Keyword2", "Keyword3", "method_pattern", "class_pattern"]
                }

                规则：
                1. 将中文概念转换为可能的英文技术术语（如"知识图谱" → "KnowledgeGraph", "KG", "Graph"）
                2. 提取可能的方法名模式（如"生成" → "generate", "build", "create", "scan", "parse"）
                3. 提取可能的类名模式（如"服务" → "Service", "Handler", "Controller"）
                4. 使用驼峰命名风格（如"KnowledgeGraphBuilder"）
                5. 返回 5-8 个关键词，按相关性排序
                6. 只返回 JSON，不要其他文本
                """.formatted(question);

        try {
            Map<String, Object> raw = llm.completeJson(
                    "你是一个技术关键词提取助手，只返回 JSON 格式结果。", keywordPrompt, 1024);

            if (raw != null && raw.get("keywords") instanceof List<?> list) {
                List<String> keywords = list.stream()
                        .filter(String.class::isInstance)
                        .map(String.class::cast)
                        .toList();
                log.info("[RAM][ProjectOverviewLlmClient] extracted keywords: {}", keywords);
                return keywords.isEmpty() ? fallbackKeywords(question) : keywords;
            }
        } catch (Exception ex) {
            log.warn("[RAM][ProjectOverviewLlmClient] keyword extraction failed: {}", ex.getMessage());
        }

        return fallbackKeywords(question);
    }

    /**
     * Fallback keyword extraction when LLM is unavailable.
     */
    private List<String> fallbackKeywords(String question) {
        // Simple heuristic mapping
        List<String> keywords = new java.util.ArrayList<>();

        // Add common mappings
        if (question.contains("知识图谱")) {
            keywords.add("KnowledgeGraph");
            keywords.add("KG");
            keywords.add("Graph");
        }
        if (question.contains("生成") || question.contains("构建")) {
            keywords.add("generate");
            keywords.add("build");
            keywords.add("create");
        }
        if (question.contains("解析") || question.contains("分析")) {
            keywords.add("parse");
            keywords.add("analyze");
            keywords.add("resolve");
        }
        if (question.contains("服务") || question.contains("接口")) {
            keywords.add("Service");
            keywords.add("Controller");
            keywords.add("Handler");
        }
        if (question.contains("数据库") || question.contains("存储")) {
            keywords.add("Repository");
            keywords.add("Mapper");
            keywords.add("Dao");
        }
        if (question.contains("日志")) {
            keywords.add("Log");
            keywords.add("Logger");
        }

        // Default fallback
        if (keywords.isEmpty()) {
            keywords.add("main");
            keywords.add("process");
            keywords.add("handler");
        }

        return keywords;
    }

    /**
     * Generate project overview report from KG context.
     * If question is provided, the report is customized to answer the question.
     */
    public Map<String, Object> generate(ProjectOverviewNode.ProjectOverviewContext context, String projectPath, String question) {
        return generate(context, projectPath, question, Map.of());
    }

    /** 带节点输入（F6）：有驳回意见时写进提示词，要求逐条回应。 */
    public Map<String, Object> generate(ProjectOverviewNode.ProjectOverviewContext context, String projectPath,
                                        String question, Map<String, Object> nodeInput) {
        log.info("[RAM][ProjectOverviewLlmClient] generate for projectPath={} question={}", projectPath, question);

        if (!llm.isAvailable()) {
            log.warn("[RAM][ProjectOverviewLlmClient] Claude unavailable — returning minimal output");
            return minimalOutput(context, question);
        }

        String userPrompt = buildUserPrompt(context, projectPath, question, nodeInput);

        try {
            Map<String, Object> raw = llm.completeJson(SYSTEM_PROMPT, userPrompt, 4096);

            log.info("[RAM][ProjectOverviewLlmClient] Claude returned keys={}",
                    raw == null ? "null" : raw.keySet());

            return normalize(raw, context, question);
        } catch (Exception ex) {
            log.error("[RAM][ProjectOverviewLlmClient] Claude call FAILED: {}", ex.getMessage(), ex);
            return minimalOutput(context, question);
        }
    }

    private String buildUserPrompt(ProjectOverviewNode.ProjectOverviewContext ctx, String projectPath, String question) {
        return buildUserPrompt(ctx, projectPath, question, Map.of());
    }

    private String buildUserPrompt(ProjectOverviewNode.ProjectOverviewContext ctx, String projectPath,
                                   String question, Map<String, Object> nodeInput) {
        StringBuilder sb = new StringBuilder();
        List<ProjectOverviewNode.RepoScan> scans = ctx.repoScans == null ? List.of() : ctx.repoScans;
        boolean multiRepo = scans.size() > 1;

        if (!multiRepo) {
            sb.append("## 项目路径\n").append(projectPath).append("\n\n");
            sb.append(RejectionFeedback.promptBlock(RejectionFeedback.of(nodeInput)));
            // 先给确定性事实：包体量、控制器依赖、图谱新鲜度都以此为准，图谱数据只用来补充调用关系
            if (ctx.facts != null) {
                sb.append(ProjectFactsScanner.promptBlock(ctx.facts, ctx.freshness)).append("\n");
            }
        } else {
            sb.append("## 项目路径（多仓 ").append(scans.size()).append(" 个仓库）\n");
            for (ProjectOverviewNode.RepoScan scan : scans) {
                sb.append("- **").append(scan.label()).append("**：")
                        .append(com.huawei.hisi.v8.V8Identity.describeScope(scan.projectPath())).append("\n");
            }
            sb.append("\n本项目绑定多个仓库：请按仓库分别归纳，结论与证据必须标明所属仓库；"
                    + "不要把某个仓库的模块、类、入口或统计归到另一个仓库；每个仓库的确定性扫描与新鲜度见下。\n\n");
            sb.append(RejectionFeedback.promptBlock(RejectionFeedback.of(nodeInput)));
            for (ProjectOverviewNode.RepoScan scan : scans) {
                sb.append("### 仓库 ").append(scan.label()).append("（").append(scan.projectPath()).append("）\n");
                sb.append(ProjectFactsScanner.promptBlock(scan.facts(), scan.freshness())).append("\n");
            }
        }

        // User's question (if provided)
        if (question != null && !question.isBlank()) {
            sb.append("## 用户问题\n").append(question).append("\n\n");
            sb.append("**请分析项目数据，重点回答上述问题。**\n\n");
        }

        sb.append("## 入口点数据\n");
        List<Entry> entries = ctx.entryPoints == null ? List.of() : ctx.entryPoints;
        sb.append("共 ").append(entries.size()).append(" 个入口点");
        int staleCount = ctx.freshness == null ? 0 : ctx.freshness.staleClasses();
        if (staleCount > 0) {
            sb.append("（图谱里所属的类在所属仓库源码里已不存在、被过滤掉的另有 ").append(staleCount).append(" 个）");
        }
        sb.append("：\n");
        for (Entry e : entries.stream().limit(20).toList()) {
            if (multiRepo) {
                String label = labelOfProjectPath(scans, e.projectPath());
                if (!label.isBlank()) {
                    sb.append("- [").append(label).append("] ");
                } else {
                    sb.append("- ");
                }
            } else {
                sb.append("- ");
            }
            sb.append(e.type() != null ? e.type() : "UNKNOWN")
              .append(": ").append(e.className() != null ? e.className() : "?")
              .append("#").append(e.methodName() != null ? e.methodName() : "?");
            // HTTP 入口带上动词和路径，模型才说得出这条链是哪个业务接口
            if (e.httpMethod() != null && !e.httpMethod().isBlank() && e.urlPattern() != null && !e.urlPattern().isBlank()) {
                sb.append("  ").append(e.httpMethod()).append(" ").append(e.urlPattern());
            }
            sb.append("\n");
        }
        sb.append("\n");

        sb.append("## 桥接统计\n");
        BridgeStats stats = ctx.bridgeStats;
        sb.append("- 总调用关系: ").append(stats.getTotalCallRelations()).append("\n");
        sb.append("- Feign调用: ").append(stats.getFeignCallCount()).append("\n");
        sb.append("- MQ调用: ").append(stats.getMqCallCount()).append("\n");
        sb.append("- Mapper调用: ").append(stats.getMapperCallCount()).append("\n");
        sb.append("- HTTP调用: ").append(stats.getHttpCallCount()).append("\n");
        sb.append("- 外部服务: ").append(stats.getExternalServiceCalls() != null ? stats.getExternalServiceCalls().keySet() : "无").append("\n");
        sb.append("\n");

        sb.append("## 相关方法（根据问题检索）\n");
        sb.append("共 ").append(ctx.coreMethods.size()).append(" 个相关方法候选：\n");
        for (Seed s : ctx.coreMethods.stream().limit(15).toList()) {
            sb.append("- ").append(s.summary() != null ? s.summary() : s.nodeId()).append("\n");
        }
        sb.append("\n");

        if (ctx.entryChains != null && !ctx.entryChains.isEmpty()) {
            // 图谱直接展开的，报告里已经原样列出；以前只给根节点和第一层的 5 个，模型看不到业务链走没走到校验 / 落库
            sb.append("## 核心入口调用链（按入口重要度取样，报告里已原样列出）\n");
            sb.append("共 ").append(ctx.entryChains.size()).append(" 条，缩进表示调用层级：\n");
            for (ProjectOverviewNode.EntryChain chain : ctx.entryChains) {
                sb.append("入口 ").append(chain.label()).append("\n").append(ProjectOverviewNode.chainLines(chain));
            }
            sb.append("\n");
        }

        sb.append("## 调用链数据（关键词检索取样）\n");
        sb.append("共 ").append(ctx.callChains.size()).append(" 个调用链树，缩进表示调用层级：\n");
        for (CallTreeNode tree : ctx.callChains) {
            if (tree != null) {
                sb.append(ProjectOverviewNode.chainLines(new ProjectOverviewNode.EntryChain("", tree)));
            }
        }
        sb.append("\n");

        if (question != null && !question.isBlank()) {
            sb.append("\n请分析以上数据，生成报告 JSON，**重点回答用户问题**：").append(question).append("\n");
        } else {
            sb.append("\n请分析以上数据，生成项目现状报告 JSON。");
        }

        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> normalize(Map<String, Object> raw, ProjectOverviewNode.ProjectOverviewContext ctx, String question) {
        if (raw == null) return minimalOutput(ctx, question);

        Map<String, Object> out = new LinkedHashMap<>();

        out.put("entry_points_summary", raw.getOrDefault("entry_points_summary", ""));
        out.put("core_call_chains", asList(raw.get("core_call_chains")));
        out.put("modules_analysis", raw.getOrDefault("modules_analysis", ""));
        out.put("tech_stack", raw.get("tech_stack") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of());
        out.put("recommendations", withBasis(asList(raw.get("recommendations"))));
        out.put("markdown_report", raw.getOrDefault("markdown_report", ""));

        return out;
    }

    /** 模型没给依据时写在这条建议下面的话：如实说没给，不替它编一个。 */
    static final String NO_BASIS = "模型没有给出依据，采纳前请对照代码核对";

    /** 每条建议都带上依据（最终轮 #16：建议「补重叠校验」而代码里早就有）。 */
    private static List<Map<String, Object>> withBasis(List<Map<String, Object>> recommendations) {
        List<Map<String, Object>> out = new java.util.ArrayList<>(recommendations.size());
        for (Map<String, Object> rec : recommendations) {
            Map<String, Object> copy = new LinkedHashMap<>(rec);
            if (!(copy.get("basis") instanceof String basis) || basis.isBlank()) {
                copy.put("basis", NO_BASIS);
            } else {
                copy.put("basis", stripBasisPrefix(basis));
            }
            out.add(copy);
        }
        return out;
    }

    /** 模型常把「依据：」写进 basis；页面和 markdown 里自己会加「依据：」，这里去掉开头这两个字（真机：依据：依据核心入口调用链…） */
    static String stripBasisPrefix(String basis) {
        return basis.stripLeading().replaceFirst("^依据\\s*[:：]?\\s*", "").strip();
    }

    private static String labelOfProjectPath(List<ProjectOverviewNode.RepoScan> scans, String projectPath) {
        if (projectPath == null || projectPath.isBlank()) {
            return "";
        }
        for (ProjectOverviewNode.RepoScan scan : scans) {
            if (projectPath.equals(scan.projectPath())) {
                return scan.label();
            }
        }
        return com.huawei.hisi.v8.V8Identity.labelOfScope(projectPath);
    }

    private Map<String, Object> minimalOutput(ProjectOverviewNode.ProjectOverviewContext ctx, String question) {
        Map<String, Object> out = new LinkedHashMap<>();
        int entries = ctx.entryPoints != null ? ctx.entryPoints.size() : 0;
        out.put("entry_points_summary", "共 " + entries + " 个入口点");
        out.put("core_call_chains", List.of());
        boolean multiRepo = ctx.repoScans != null && ctx.repoScans.size() > 1;
        boolean scanned = (ctx.facts != null && !ctx.facts.isEmpty())
                || (ctx.repoScans != null && ctx.repoScans.stream().anyMatch(s -> s.facts() != null && !s.facts().isEmpty()));
        out.put("modules_analysis", scanned
                ? "模型不可用：各包体量、最大的类见报告里的确定性扫描结果。"
                : "请先生成知识图谱以获取详细模块分析");
        out.put("tech_stack", Map.of());
        String fallbackReport;
        if (scanned) {
            // 模型不可用，但确定性扫描结果是现成的：直接写成报告，不拿「数据不足」糊弄
            fallbackReport = deterministicReport(ctx, question);
        } else if (question != null && !question.isBlank()) {
            fallbackReport = "## 问题分析\n\n关于「" + question + "」的分析需要知识图谱数据，请先确保项目已生成知识图谱。";
        } else {
            fallbackReport = "## 项目现状分析\n\n数据不足，请先生成知识图谱。";
        }
        out.put("recommendations", List.of(
                Map.of("topic", "生成知识图谱", "detail", "运行知识图谱生成以获取完整项目分析",
                        "basis", "图谱里没有可用的数据")
        ));
        out.put("markdown_report", fallbackReport);
        return out;
    }

    /** 模型不可用时的报告：把确定性扫描结果排成表。 */
    private String deterministicReport(ProjectOverviewNode.ProjectOverviewContext ctx, String question) {
        if (ctx.repoScans != null && ctx.repoScans.size() > 1) {
            StringBuilder md = new StringBuilder("## 多仓项目现状（确定性扫描，模型不可用）\n\n");
            if (question != null && !question.isBlank()) {
                md.append("用户问题「").append(question).append("」需要模型结合图谱数据回答，本次没有生成。\n\n");
            }
            for (ProjectOverviewNode.RepoScan scan : ctx.repoScans) {
                md.append("### 仓库 ").append(scan.label()).append("（").append(scan.projectPath()).append("）\n\n");
                md.append(scan.freshness().summary()).append("\n\n");
                md.append(deterministicReportForFacts(scan.facts()));
                md.append("\n");
            }
            return md.toString();
        }
        ProjectFactsScanner.ProjectFacts facts = ctx.facts;
        StringBuilder md = new StringBuilder("## 项目现状（确定性扫描，模型不可用）\n\n");
        if (question != null && !question.isBlank()) {
            md.append("用户问题「").append(question).append("」需要模型结合图谱数据回答，本次没有生成。\n\n");
        }
        md.append(deterministicReportForFacts(facts));
        return md.toString();
    }

    private static String deterministicReportForFacts(ProjectFactsScanner.ProjectFacts facts) {
        StringBuilder md = new StringBuilder();
        md.append("主源码 ").append(facts.sourceFiles()).append(" 个文件（Kotlin ").append(facts.kotlinFiles())
                .append(" 个），共 ").append(facts.sourceLines()).append(" 行；");
        md.append(facts.testFiles() == 0 ? "没扫到测试源码" : "测试源码 " + facts.testFiles() + " 个文件、"
                + facts.testLines() + " 行").append("。\n\n");
        md.append("### 直接持有仓库 / Mapper / EntityManager / 数据库驱动的控制器（")
                .append(facts.controllersHoldingInfra().size()).append(" 个）\n\n");
        if (facts.controllersHoldingInfra().isEmpty()) {
            md.append("无。\n\n");
        } else {
            md.append("| 控制器 | 持有 |\n|---|---|\n");
            for (ProjectFactsScanner.InfraHolder h : facts.controllersHoldingInfra()) {
                md.append("| `").append(h.className()).append("` | ").append(String.join("、", h.holds())).append(" |\n");
            }
            md.append("\n");
        }
        md.append("### 各包体量（按行数从多到少，只算包内直接的文件）\n\n");
        md.append("| 模块 | 包 | 文件 | 行数 |\n|---|---|---|---|\n");
        for (ProjectFactsScanner.PackageStat p : facts.packages()) {
            md.append("| ").append(p.module()).append(" | `").append(p.pkg()).append("` | ")
                    .append(p.files()).append(" | ").append(p.lines()).append(" |\n");
        }
        md.append("\n### 最大的类\n\n");
        if (facts.largestClasses().isEmpty()) {
            md.append("没有超过 ").append(ProjectFactsScanner.LARGE_CLASS_MIN_LINES).append(" 行的类。\n");
        } else {
            md.append("| 类 | 文件 | 行数 |\n|---|---|---|\n");
            for (ProjectFactsScanner.ClassStat c : facts.largestClasses()) {
                md.append("| `").append(c.className()).append("` | ").append(c.file()).append(" | ").append(c.lines()).append(" |\n");
            }
        }
        return md.toString();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asList(Object raw) {
        if (raw instanceof List<?> list) {
            List<Map<String, Object>> out = new java.util.ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        return List.of();
    }
}