package com.huawei.hisi.loganalysis.v2;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.agentflow.EvidenceAnchor;
import com.huawei.hisi.agentflow.EvidencePack;
import com.huawei.hisi.loganalysis.nodes.ParseNode;
import com.huawei.hisi.loganalysis.nodes.ReportNode;
import com.huawei.hisi.loganalysis.v2.LogHypothesisNodeV2Test.FakeLlm;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 模型不可用、或模型的假设全部被否决时的兜底报告。
 * 夹具是 2026-12-14 真机评测那段真实堆栈：POST 打到了只支持 GET 的接口，
 * 当时兜底报告给的却是「故障模式：外部依赖、抛出点 OtlpLoopbackFilter、确认下游服务的地址」。
 */
class LogAnalysisV2FallbackReportTest {

    private static final String PATH = "D:/repo/devtool";
    private static final String THROW_SITE =
            "org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.handleNoMatch";
    private static final String FILTER = "com.huawei.hisi.config.OtlpLoopbackFilter.doFilterInternal";
    private static final String CONTROLLER_CLASS = "com.huawei.hisi.controller.ProjectController";
    private static final String CONTROLLER = CONTROLLER_CLASS + ".scanGitRepositories";
    private static final String CONTROLLER_NODE = PATH + ":" + CONTROLLER + ".1a2b";

    /** 不在已知规则里的自定义异常。 */
    private static final String UNKNOWN_STACK = String.join("\n",
            "com.example.workflow.exception.ApprovalFlowException: 审批节点【部门负责人】找不到处理人",
            "\tat com.example.workflow.service.ApprovalService.resolveAssignee(ApprovalService.java:142)",
            "\tat com.example.workflow.service.ApprovalService.start(ApprovalService.java:88)",
            "\tat com.example.workflow.controller.ApprovalController.start(ApprovalController.java:51)");

    private KgMcpClient kg;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        kg = mock(KgMcpClient.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void realMethodNotSupportedStackGivesTheRuleConclusion() {
        // 图谱里这个地址只有 GET 入口
        when(kg.entryPoints(List.of(PATH), "HTTP")).thenReturn(List.of(
                new Entry(CONTROLLER_NODE, CONTROLLER_CLASS, "scanGitRepositories", "HTTP", PATH, "devtool",
                        "GET /api/projects/scan-git-repos", "GET", "/api/projects/scan-git-repos")));

        Map<String, Object> out = orchestrator(new FakeLlm(), false).analyzeLog(
                LogRealFixtures.LOG0_HEAD, LogRealFixtures.LOG0_STACK, PATH, null, null, null);

        assertFalse(out.containsKey("errorNode"), () -> String.valueOf(out.get("errorMessage")));
        // 抛出点是 Spring 真正抛异常的那一帧；过滤器只是项目内离栈顶最近的调用方
        assertEquals(THROW_SITE, out.get(LogKgEvidenceNodeV2.KEY_THROW_SITE));
        assertEquals(FILTER, out.get(LogKgEvidenceNodeV2.KEY_PROJECT_CALLER));
        EvidencePack pack = (EvidencePack) out.get(LogKgEvidenceNodeV2.KEY_EVIDENCE_PACK);
        EvidenceAnchor throwSite = pack.list().get(0);
        assertTrue(throwSite.summary().contains("handleNoMatch() 第 267 行"), throwSite.summary());
        assertTrue(throwSite.summary().endsWith("[抛出点·框架类]"), throwSite.summary());
        EvidenceAnchor filter = pack.list().stream().filter(a -> FILTER.equals(a.methodRef())).findFirst().orElseThrow();
        assertTrue(filter.summary().endsWith("[项目内最近调用方]"), filter.summary());
        // 日志里的请求地址在图谱里落到了具体的控制器方法上
        Map<String, Object> controller = (Map<String, Object>) out.get(LogKgEvidenceNodeV2.KEY_REQUEST_CONTROLLER);
        assertEquals(CONTROLLER_CLASS, controller.get("className"));
        assertEquals("scanGitRepositories", controller.get("methodName"));
        assertEquals("GET", controller.get("httpMethod"));

        String markdown = String.valueOf(out.get("rootCauseAnalysis"));
        assertTrue(markdown.contains("请求方法不支持"));
        assertTrue(markdown.contains("请求方法不匹配"));
        assertTrue(markdown.contains("`" + CONTROLLER + "`"), markdown);
        assertTrue(markdown.contains("该接口声明的请求方法是 `GET`"), markdown);
        assertTrue(markdown.contains("`POST /api/projects/scan-git-repos`"), markdown);
        // 异常不是过滤器抛的，报告里要写清楚
        assertTrue(markdown.contains("异常不是这里抛的"), markdown);
        // 不再出现「外部依赖」那条建议，也不再打印对象 toString
        assertFalse(markdown.contains("外部依赖"), markdown);
        assertFalse(markdown.contains("确认下游服务的地址"), markdown);
        assertFalse(markdown.contains("{id="), markdown);
        assertFalse(markdown.contains("[["), markdown);
        assertNoEmptyHeadings(markdown);

        List<Map<String, Object>> fixes = (List<Map<String, Object>>) out.get("fixSuggestions");
        assertFalse(fixes.isEmpty());
        assertEquals(CONTROLLER, fixes.get(0).get("affectedCode"));
        assertEquals("P1", fixes.get(0).get("priority"));
        assertTrue(fixes.stream().noneMatch(f -> String.valueOf(f.get("suggestion")).contains("下游服务")),
                () -> "不应再出现「外部依赖」那条建议: " + fixes);
        assertEquals("请求方法不支持", out.get("patternType"));
        assertEquals("medium", out.get("analysisConfidence"));

        Map<String, Object> finalReport = (Map<String, Object>) out.get("finalReport");
        List<Map<String, Object>> reportFixes = (List<Map<String, Object>>) finalReport.get("fixSuggestions");
        assertTrue(String.valueOf(reportFixes.get(0).get("description")).contains("请求方法"), String.valueOf(reportFixes));
        assertEquals("请求方法不支持", finalReport.get("patternType"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectedHallucinationFallsBackToTheRuleConclusion() {
        when(kg.entryPoints(List.of(PATH), "HTTP")).thenReturn(List.of(
                new Entry(CONTROLLER_NODE, CONTROLLER_CLASS, "scanGitRepositories", "HTTP", PATH, "devtool",
                        "GET /api/projects/scan-git-repos", "GET", "/api/projects/scan-git-repos")));
        // 第一轮：模型像真机那次一样把过滤器当成了根因；第二轮：评审把它当幻觉否掉
        QueuedLlm llm = new QueuedLlm();
        llm.json.add(Map.of("patternType", "外部依赖", "hypotheses", List.of(Map.of(
                "title", "OtlpLoopbackFilter 对不支持的方法处理不当，导致 POST /api/projects/scan-git-repos 被误判为不支持",
                "confidence", "medium",
                "reasoning", "过滤器在调用链上",
                "symptom", "POST 请求返回 405",
                "rootCause", "过滤器对不支持的方法处理不当 [[E2]]",
                "causalChain", List.of("请求先经过过滤器 [[E2]]"),
                "rootCauseFrame", Map.of("className", "com.huawei.hisi.config.OtlpLoopbackFilter", "methodName", "doFilterInternal"),
                "fix", Map.of("suggestion", "在过滤器里放行该请求", "priority", "P1",
                        "affectedCode", "com.huawei.hisi.config.OtlpLoopbackFilter.doFilterInternal", "expectedEffect", "请求通过")))));
        llm.json.add(Map.of("acceptedIds", List.of(), "issues", List.of(
                Map.of("id", "H1", "type", "hallucination", "detail", "证据表仅给出堆栈帧和行号，无法支持“误判为不支持”的结论"))));

        Map<String, Object> out = orchestrator(llm, true).analyzeLog(
                LogRealFixtures.LOG0_HEAD, LogRealFixtures.LOG0_STACK, PATH, null, null, null);

        Map<String, Object> overall = (Map<String, Object>) ((Map<String, Object>) out.get(LogVerifyNodeV2.KEY_VERIFICATION)).get("overall");
        assertEquals(1, overall.get("total"));
        assertEquals(0, overall.get("kept"));
        assertEquals(1, ((List<?>) out.get(LogVerifyNodeV2.KEY_EVALUATOR_ISSUES)).size());
        String markdown = String.valueOf(out.get("rootCauseAnalysis"));
        // 模型参与了但假设没通过：不能写成「未参与」，结论改由规则给出
        assertTrue(markdown.contains("模型给出了 1 条根因假设，均未通过验证"), markdown);
        assertTrue(markdown.contains("以下结论由已知规则按异常类型直接给出"), markdown);
        assertFalse(markdown.contains("LLM 未参与本次分析"), markdown);
        assertTrue(markdown.contains("请求方法不支持"));
        assertTrue(markdown.contains("`" + CONTROLLER + "`"), markdown);
        assertFalse(markdown.contains("在过滤器里放行该请求"), markdown);
        assertEquals("请求方法不支持", out.get("patternType"));
        List<Map<String, Object>> fixes = (List<Map<String, Object>>) out.get("fixSuggestions");
        assertTrue(fixes.stream().noneMatch(f -> String.valueOf(f.get("suggestion")).contains("放行该请求")));
        assertNoEmptyHeadings(markdown);
    }

    @Test
    @SuppressWarnings("unchecked")
    void unknownExceptionWithoutProjectIsReportedAsUndetermined() {
        // 粘贴入口：不带项目路径，图谱不可用
        Map<String, Object> out = orchestrator(new FakeLlm(), false).analyzeLog(
                UNKNOWN_STACK.split("\n")[0], UNKNOWN_STACK, null, null, null, null);

        assertFalse(out.containsKey("errorNode"));
        assertEquals("com.example.workflow.service.ApprovalService.resolveAssignee",
                out.get(LogKgEvidenceNodeV2.KEY_THROW_SITE));
        assertEquals("com.example.workflow.service.ApprovalService.start", out.get(LogKgEvidenceNodeV2.KEY_PROJECT_CALLER));
        EvidencePack pack = (EvidencePack) out.get(LogKgEvidenceNodeV2.KEY_EVIDENCE_PACK);
        assertTrue(pack.list().get(0).summary().endsWith("[抛出点·项目类]"), pack.list().get(0).summary());

        String markdown = String.valueOf(out.get("rootCauseAnalysis"));
        assertTrue(markdown.contains("自动规则未能确定根因"), markdown);
        // 如实列出异常类型、消息和栈顶几帧
        assertTrue(markdown.contains("com.example.workflow.exception.ApprovalFlowException"), markdown);
        assertTrue(markdown.contains("审批节点【部门负责人】找不到处理人"), markdown);
        assertTrue(markdown.contains("ApprovalService.resolveAssignee(ApprovalService.java:142)"), markdown);
        assertTrue(markdown.contains("ApprovalController.start(ApprovalController.java:51)"), markdown);
        // 不瞎猜：没有结论、没有套固定建议
        assertFalse(markdown.contains("故障模式："), markdown);
        assertFalse(markdown.contains("下游服务"), markdown);
        assertFalse(markdown.contains("{id="), markdown);
        assertNoEmptyHeadings(markdown);
        List<Map<String, Object>> fixes = (List<Map<String, Object>>) out.get("fixSuggestions");
        assertEquals(1, fixes.size());
        assertTrue(String.valueOf(fixes.get(0).get("suggestion")).contains("自动规则未能确定根因"));
        assertEquals("com.example.workflow.service.ApprovalService.resolveAssignee", fixes.get(0).get("affectedCode"));
        assertEquals("low", out.get("analysisConfidence"));
        assertEquals("其它", out.get("patternType"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void hypothesisPromptCarriesTheKnownRuleAndEvidence() {
        ObjectProvider<KgMcpClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(kg);
        Map<String, Object> parsed = new ParseNode(null).execute(new LinkedHashMap<>(Map.of(
                "message", LogRealFixtures.LOG0_HEAD, "stackTrace", LogRealFixtures.LOG0_STACK, "projectPath", PATH)));
        Map<String, Object> evidence = new LogKgEvidenceNodeV2(provider, 8, 6, 1500, 4).execute(parsed);

        FakeLlm llm = new FakeLlm();
        llm.json = Map.of("hypotheses", List.of());
        Map<String, Object> out = new LogHypothesisNodeV2(llm, 4000, 12000).execute(evidence);

        String prompt = String.valueOf(llm.lastUserPrompt);
        // 证据表的第一条就是框架类的抛出点，模型不用再猜异常是谁抛的
        assertTrue(prompt.contains("E1 | 堆栈帧 | org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.handleNoMatch()"), prompt);
        assertTrue(prompt.contains("[抛出点·框架类]"), prompt);
        assertTrue(prompt.contains("[项目内最近调用方]"), prompt);
        assertTrue(prompt.contains("已知规则参考"), prompt);
        assertTrue(prompt.contains("请求方法不支持"), prompt);
        assertEquals("请求方法不支持", out.get("patternType"));
        // 兜底判定与规则用同一套故障模式名称
        assertEquals("参数类型不匹配", LogHypothesisNodeV2.inferPatternType(
                Map.of("rootCauseException", "MethodArgumentTypeMismatchException"), null));
        assertEquals("参数校验失败", LogHypothesisNodeV2.inferPatternType(Map.of(
                "rootCauseException", "BindException", "stackTrace", "org.springframework.validation.BindException: x"),
                null));
        // java.net.BindException 是端口被占，不能当成参数绑定失败
        assertEquals("其它", LogHypothesisNodeV2.inferPatternType(Map.of(
                "rootCauseException", "BindException", "stackTrace", "java.net.BindException: Address already in use: bind"),
                null));
    }

    @Test
    void extractsFactsFromRealLogLines() {
        LogExceptionRules.Facts facts = LogExceptionRules.factsOf(Map.of(
                "message", LogRealFixtures.LOG0_HEAD, "stackTrace", LogRealFixtures.LOG0_STACK));
        assertEquals("HttpRequestMethodNotSupportedException", facts.exceptionType());
        assertEquals("org.springframework.web.HttpRequestMethodNotSupportedException", facts.exceptionFqcn());
        assertEquals("Request method 'POST' is not supported", facts.exceptionMessage());
        assertEquals("POST", facts.requestMethod());
        assertEquals("/api/projects/scan-git-repos", facts.requestPath());

        // 粘贴入口只有异常首行：请求方法从异常消息里取
        LogExceptionRules.Facts pasted = LogExceptionRules.factsOf(Map.of(
                "message", "org.springframework.web.HttpRequestMethodNotSupportedException: Request method 'POST' is not supported",
                "stackTrace", LogRealFixtures.LOG0_STACK));
        assertEquals("Request method 'POST' is not supported", pasted.exceptionMessage());
        assertNull(pasted.requestPath());

        // 参数类型不匹配：把参数名、要求的类型、实际传入的值抠进结论
        LogExceptionRules.Facts mismatch = LogExceptionRules.factsOf(Map.of("message", String.join("\n",
                "org.springframework.web.method.annotation.MethodArgumentTypeMismatchException: Method parameter 'issueId': "
                        + "Failed to convert value of type 'java.lang.String' to required type 'java.lang.Long'; For input string: \"views\"",
                "\tat org.springframework.web.method.annotation.AbstractNamedValueMethodArgumentResolver.convertIfNecessary(AbstractNamedValueMethodArgumentResolver.java:301)")));
        LogExceptionRules.Match match = LogExceptionRules.match(mismatch).orElseThrow();
        assertEquals("参数类型不匹配", match.patternType());
        assertTrue(match.conclusion().contains("`issueId`"), match.conclusion());
        assertTrue(match.conclusion().contains("`Long`"), match.conclusion());
        assertTrue(match.conclusion().contains("`views`"), match.conclusion());
        assertEquals("com.example.workflow.exception.ApprovalFlowException",
                LogExceptionRules.exceptionFqcn(UNKNOWN_STACK, null));
        assertEquals(List.of("com.example.workflow.service.ApprovalService.resolveAssignee(ApprovalService.java:142)",
                        "com.example.workflow.service.ApprovalService.start(ApprovalService.java:88)",
                        "com.example.workflow.controller.ApprovalController.start(ApprovalController.java:51)"),
                LogExceptionRules.topFrames(UNKNOWN_STACK, 6));
    }

    @Test
    void ruleMatrixCoversTheSpringMvcExceptions() {
        String[][] cases = {
                {"HttpMediaTypeNotSupportedException", "Content-Type 'text/plain;charset=UTF-8' is not supported.", "媒体类型不支持", "text/plain;charset=UTF-8"},
                {"HttpMediaTypeNotAcceptableException", "", "媒体类型不支持", "Accept"},
                {"MissingServletRequestParameterException", "Required request parameter 'name' for method parameter type String is not present", "缺少请求参数", "`name`"},
                {"MissingRequestHeaderException", "Required request header 'X-Token' for method parameter type String is not present", "缺少请求参数", "请求头"},
                {"MissingPathVariableException", "Missing URI template variable 'id' for method parameter type Long!", "缺少请求参数", "`id`"},
                {"HttpMessageNotReadableException", "Required request body is missing: public org.springframework.http.ResponseEntity com.svc.web.OrderController.create(com.svc.OrderDto)", "请求体解析失败", "com.svc.web.OrderController.create"},
                {"HttpMessageNotReadableException", "JSON parse error: Cannot deserialize value of type `java.lang.Long` from String \"abc\"; nested exception is com.fasterxml.jackson.databind.exc.InvalidFormatException", "请求体解析失败", "Cannot deserialize"},
                {"NoResourceFoundException", "No static resource api/orders.", "接口不存在", "`/api/orders`"},
                {"NoHandlerFoundException", "No endpoint GET /api/missing.", "接口不存在", "`GET /api/missing`"},
                {"MethodArgumentNotValidException", "", "参数校验失败", "BindingResult"},
                {"ConstraintViolationException", "", "参数校验失败", "constraintViolations"},
                {"NullPointerException", "Cannot invoke \"String.length()\" because \"name\" is null", "空指针", "name"},
                {"NumberFormatException", "For input string: \"abc\"", "类型转换", "`abc`"},
                {"IndexOutOfBoundsException", "Index 5 out of bounds for length 3", "下标越界", "Index 5"},
                {"IllegalStateException", "订单已关闭", "非法状态", "订单已关闭"},
                {"IllegalArgumentException", "数量必须为正", "非法参数", "数量必须为正"},
                {"ArithmeticException", "/ by zero", "算术异常", "/ by zero"},
        };
        for (String[] c : cases) {
            LogExceptionRules.Facts facts = LogExceptionRules.factsOf(Map.of("message",
                    "org.example." + c[0] + ": " + c[1], "stackTrace", "org.example." + c[0] + ": " + c[1]
                            + "\n\tat com.svc.A.b(A.java:1)"));
            LogExceptionRules.Match match = LogExceptionRules.match(facts)
                    .orElseThrow(() -> new AssertionError("没有命中规则: " + c[0]));
            assertEquals(c[2], match.patternType(), c[0]);
            assertTrue(match.conclusion().contains(c[3]), c[0] + " → " + match.conclusion());
            assertFalse(match.fixes().isEmpty(), c[0]);
            // 每条建议都要有位置、优先级和预期效果，字段与 v1 ReportNode 消费的一致
            for (Map<String, Object> fix : match.fixes()) {
                assertEquals(List.of("suggestion", "priority", "affectedCode", "expectedEffect"), new java.util.ArrayList<>(fix.keySet()));
            }
        }
        // Spring 的参数绑定异常才算「参数校验失败」；端口被占的 java.net.BindException 不下结论
        assertTrue(LogExceptionRules.match(LogExceptionRules.factsOf(Map.of("message", "java.net.BindException: Address already in use: bind"))).isEmpty());
        assertTrue(LogExceptionRules.match(LogExceptionRules.factsOf(Map.of("message", "com.example.CustomThing: whatever"))).isEmpty());
        assertTrue(LogExceptionRules.match(new LogExceptionRules.Facts(null, null, null, null, null, null, null)).isEmpty());
    }

    @Test
    void exportRendersReadableMarkdownAndTheV2EndpointServesIt() {
        java.time.LocalDateTime now = java.time.LocalDateTime.of(2026, 12, 14, 23, 33, 32);
        com.huawei.hisi.repository.LogAnalysisRepository.LogAnalysisReportEntity report =
                new com.huawei.hisi.repository.LogAnalysisRepository.LogAnalysisReportEntity();
        report.setReportId(390889050610995200L);
        report.setStatus("completed");
        report.setErrorType("HttpRequestMethodNotSupportedException");
        report.setCreatedAt(now);
        report.setUpdatedAt(now);
        report.setLogStackTrace("org.springframework.web.HttpRequestMethodNotSupportedException: Request method 'POST' is not supported\n\tat a.b.C.m(C.java:1)");
        report.setErrorSummary(new LinkedHashMap<>(Map.of(
                "errorType", "HttpRequestMethodNotSupportedException",
                "rootCauseException", "HttpRequestMethodNotSupportedException",
                "message", "POST /api/projects/scan-git-repos | message=Request method 'POST' is not supported")));
        Map<String, Object> rootCause = new LinkedHashMap<>();
        rootCause.put("rootCauseType", "HttpRequestMethodNotSupportedException");
        rootCause.put("markdown", "## 根因结论\n\n- 故障模式：请求方法不支持\n\n## 因果链\n\n1. 请求方法与映射不一致\n\n"
                + "## 修复建议\n\n- **[P1]** 核对调用方\n\n## 证据清单\n\n| 编号 | 类型 | 说明 |\n|---|---|---|\n| E1 | 堆栈帧 | a |\n");
        rootCause.put("confidence", "medium");
        rootCause.put("evidenceAnchors", List.of(new LinkedHashMap<>(Map.of(
                "id", "E1", "kind", "frame", "kindLabel", "堆栈帧",
                "summary", "org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.handleNoMatch() 第 267 行（RequestMappingInfoHandlerMapping.java）[抛出点·框架类]",
                "className", "org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping",
                "methodName", "handleNoMatch", "exact", true))));
        rootCause.put("verification", new LinkedHashMap<>(Map.of(
                "overall", Map.of("total", 1, "kept", 0, "chainVerifiedCount", 0, "evaluated", true),
                "hypotheses", List.of(new LinkedHashMap<>(Map.of(
                        "id", "H1",
                        "title", "OtlpLoopbackFilter 对不支持的方法处理不当",
                        "confidence", "low",
                        "chainStatus", "at_throw_site",
                        "kept", false,
                        "reasons", List.of("根因落在异常抛出处，未见更上游的依据", "评审未通过：证据里没有提到过滤器的逻辑")))))));
        report.setRootCause(rootCause);
        report.setFixSuggestions(List.of(new LinkedHashMap<>(Map.of(
                "description", "核对调用方，把请求方法改成该接口声明的方法（GET）",
                "priority", "P1", "affectedCode", CONTROLLER, "expectedEffect", "请求能正常进入控制器方法"))));
        // v2 落库的 codeSnippets 只有位置、没有源码
        report.setCodeSnippets(List.of(Map.of(
                "className", "OtlpLoopbackFilter", "methodName", "doFilterInternal", "lineNumber", 28, "fileName", "OtlpLoopbackFilter.java")));

        String md = LogReportMarkdownV2.render(report);

        // 不再打印对象 toString
        assertFalse(md.contains("{id="), md);
        assertFalse(md.contains("{total="), md);
        assertFalse(md.contains("exact=true"), md);
        // 错误摘要不再是「暂无」
        assertTrue(md.contains("## 错误摘要\n\n- 异常类型：HttpRequestMethodNotSupportedException"), md);
        // 正文自带的小节整体降一级，挂在「根本原因」下面
        assertTrue(md.contains("### 根因结论"), md);
        assertFalse(md.contains("\n## 根因结论"), md);
        assertTrue(md.contains("| E1 | 堆栈帧 | org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping.handleNoMatch() 第 267 行（RequestMappingInfoHandlerMapping.java）[抛出点·框架类] |"), md);
        assertTrue(md.contains("| H1 | OtlpLoopbackFilter 对不支持的方法处理不当 | 低 | 根因落在抛出点 | 排除 | 根因落在异常抛出处，未见更上游的依据；评审未通过：证据里没有提到过滤器的逻辑 |"), md);
        assertTrue(md.contains("模型的根因假设：共 1 条，通过验证 0 条。"), md);
        assertTrue(md.contains("1. **[P1]** 核对调用方，把请求方法改成该接口声明的方法（GET）"), md);
        assertTrue(md.contains("   - 相关位置：`" + CONTROLLER + "`"), md);
        assertTrue(md.contains("## 错误堆栈"), md);
        // 没有源码片段就不列「相关代码」的空标题
        assertFalse(md.contains("## 相关代码"), md);
        assertNoEmptyHeadings(md);

        // v2 的导出接口：报告不存在 404，存在时返回 Markdown
        com.huawei.hisi.repository.LogAnalysisRepository repository = mock(com.huawei.hisi.repository.LogAnalysisRepository.class);
        LogAnalysisV2Controller controller = new LogAnalysisV2Controller(repository,
                mock(com.huawei.hisi.utils.SnowflakeIdGenerator.class), mock(LogAnalysisExecutorV2.class),
                mock(com.huawei.hisi.controller.LogAnalysisController.class));
        assertEquals(404, controller.exportReportMd(1L).getStatusCode().value());
        when(repository.findById(2L)).thenReturn(report);
        org.springframework.http.ResponseEntity<String> response = controller.exportReportMd(2L);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("text/markdown; charset=utf-8", response.getHeaders().getFirst("Content-Type"));
        assertFalse(response.getBody().contains("{id="));
    }

    @SuppressWarnings("unchecked")
    private LogAnalysisV2Orchestrator orchestrator(AgentLlmClient llm, boolean evaluatorEnabled) {
        ObjectProvider<KgMcpClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(kg);
        ObjectProvider<com.huawei.hisi.loganalysis.event.LogAnalysisEventEmitter> emitter = mock(ObjectProvider.class);
        return new LogAnalysisV2Orchestrator(
                new ParseNode(null),
                new LogKgEvidenceNodeV2(provider, 8, 6, 1500, 4),
                new LogHypothesisNodeV2(llm, 4000, 12000),
                new LogVerifyNodeV2(llm, evaluatorEnabled, 1500),
                new LogSynthesisNodeV2(llm, 4000),
                new ReportNode(),
                emitter);
    }

    /**
     * 任何小标题下面都不能紧跟同级或更高级的标题、也不能直接结束（2026-12-14 真机实测出现过「相关代码」三个空标题）。
     * 上级标题下面跟子小节是正常结构，不算空。
     */
    private static void assertNoEmptyHeadings(String markdown) {
        List<String> lines = markdown.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).startsWith("#")) {
                continue;
            }
            int j = i + 1;
            while (j < lines.size() && lines.get(j).isBlank()) {
                j++;
            }
            String heading = lines.get(i);
            assertTrue(j < lines.size(), "标题下面没有内容: " + heading);
            String next = lines.get(j);
            assertFalse(next.startsWith("#") && headingLevel(next) <= headingLevel(heading),
                    "标题下面紧跟另一个标题: " + heading + " → " + next);
        }
    }

    private static int headingLevel(String line) {
        int level = 0;
        while (level < line.length() && line.charAt(level) == '#') {
            level++;
        }
        return level;
    }

    /** 按调用顺序依次返回预设 JSON 的假模型。 */
    private static final class QueuedLlm implements AgentLlmClient {
        final Deque<Map<String, Object>> json = new ArrayDeque<>();

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String completeText(String systemPrompt, String userPrompt, int maxTokens) {
            return null;
        }

        @Override
        public Map<String, Object> completeJson(String systemPrompt, String userPrompt, int maxTokens) {
            return json.poll();
        }
    }
}
