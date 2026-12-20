package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.apm.service.TargetProcessManager;
import com.huawei.hisi.knowledgegraph.service.KnowledgeGraphQueries;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.ImpactAnalysisService;
import com.huawei.hisi.mergeanalysis.service.TestScopeService;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.piagent.PiFlowClient;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.service.InMemoryAgentEvents;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.WorkbenchEventSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 自动修复的安全护栏。2026-12-19 真机事故：一条「幽灵类（isolated）」待办其实指向 Spring Boot 启动类，
 * 证据阶段不读类源码、方案阶段把「删除启动类」列为 low 风险、回归只跑新测试、E2E 因「修复后没有启动类」
 * 只验构建——四层全部放行，修复流把一个能启动的项目修成了不能启动，还判了完成。这里逐层钉住。
 */
class FixSafetyGuardTest {

    @TempDir
    Path temp;

    // ──────────────────────────── 代码实证：类级待办与幽灵类前提 ────────────────────────────

    @Test
    void ghostClassThatIsTheStartupClassFailsTheRunInsteadOfLettingAnyoneDeleteIt() throws IOException {
        Path project = temp.resolve("p5");
        write(project, "src/main/java/com/hisi/library/LibraryApplication.java", """
                package com.hisi.library;

                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class LibraryApplication {
                    public static void main(String[] args) {
                    }
                }
                """);
        WorkbenchItem item = ghostItem(project, "com.hisi.library.LibraryApplication");

        Run run = evidenceOf(item);
        StageHandler.StageOutcome outcome = run.outcome();

        // 2026-12-20 拍板：不成立 ≠ 修复失败——运行按「待办不成立」收尾，待办直接置为已忽略并写明理由
        assertEquals(StageHandler.StageOutcome.INVALID, outcome.kind());
        assertTrue(outcome.message().startsWith("待办不成立：com.hisi.library.LibraryApplication 是框架入口类（main 方法）"),
                outcome.message());
        assertTrue(outcome.message().contains("删除会让项目起不来"), outcome.message());
        // 失败结论不带产物：证据包落在 checkpoint 里，报告页据此展示为什么不成立
        String evidence = run.checkpoint("evidence");
        assertTrue(evidence.contains("\"premise\":\"false\""), evidence);
        assertTrue(evidence.contains("@SpringBootApplication"), evidence);
    }

    @Test
    void methodHotspotBelowTheComplexityFloorIsJudgedInvalidBeforeAnyModelRuns() {
        // 2026-12-20 真机：这条待办走到方案确认，模型出了三个方案（给构造器加耗时日志）。现在证据阶段直接判不成立
        Path project = temp.resolve("p6");
        WorkbenchItem item = WorkbenchItem.builder().itemKey("arch:rule:" + project + ":45615")
                .source(WorkbenchItem.SOURCE_ARCH_RULE).projectPath(project.toString())
                .title("方法级热点（复杂度 1，风险分 0.009）").location("com.hisi.booking.RoomController#<init>")
                .severity("P2").evidenceJson("[\"检测来源：method-hotspot\",\"健康度快照：68 分 / C 级\"]").build();

        Run run = evidenceOf(item);

        assertEquals(StageHandler.StageOutcome.INVALID, run.outcome().kind());
        assertTrue(run.outcome().message().startsWith(
                "待办不成立：com.hisi.booking.RoomController#<init> 的圈复杂度是 1，低于方法级热点的下限 3"), run.outcome().message());
        assertTrue(run.outcome().message().contains("已自动忽略"), run.outcome().message());
        String evidence = run.checkpoint("evidence");
        assertTrue(evidence.contains("\"premise\":\"false\""), evidence);
        assertTrue(evidence.contains("检测来源：method-hotspot"), evidence);
    }

    @Test
    void methodHotspotAtOrAboveTheComplexityFloorStillGoesThroughEvidenceCollection() {
        Path project = temp.resolve("p6");
        WorkbenchItem item = WorkbenchItem.builder().itemKey("arch:rule:" + project + ":46896")
                .source(WorkbenchItem.SOURCE_ARCH_RULE).projectPath(project.toString())
                .title("方法级热点（复杂度 7，风险分 0.188）").location("com.hisi.booking.RoomService#create")
                .severity("P2").evidenceJson("[\"检测来源：method-hotspot\"]").build();

        Run run = evidenceOf(item);

        assertEquals(StageHandler.StageOutcome.DONE, run.outcome().kind(), "复杂度够高的热点照旧取证");
        assertFalse(run.checkpoint("evidence").contains("\"premise\":\"false\""));
    }

    @Test
    void ghostClassStillReferencedByMainSourcesFailsTheRun() throws IOException {
        Path project = temp.resolve("ref");
        write(project, "src/main/java/com/x/Helper.java",
                "package com.x;\n\npublic class Helper {\n    public static final int N = 1;\n}\n");
        write(project, "src/main/java/com/x/Other.java",
                "package com.x;\n\nimport com.x.Helper;\n\npublic class Other {\n    int n = Helper.N;\n}\n");
        WorkbenchItem item = ghostItem(project, "com.x.Helper");

        StageHandler.StageOutcome outcome = evidenceOf(item).outcome();

        assertEquals(StageHandler.StageOutcome.INVALID, outcome.kind());
        // import 行也算：类删了，这条 import 就编译不过
        assertTrue(outcome.message().contains("在项目主源码 / 配置里仍有 2 处引用（src/main/java/com/x/Other.java:3）"),
                outcome.message());
    }

    @Test
    void unreferencedPlainClassKeepsTheRunGoingAndSaysSo() throws IOException {
        Path project = temp.resolve("dead");
        write(project, "src/main/java/com/x/Dead.java",
                "package com.x;\n\npublic class Dead {\n    public int f() {\n        return 1;\n    }\n}\n");
        // 测试源码里的引用不算：死类连着死测试一起删是合理的；构建产物里的旧副本更不算
        write(project, "src/test/java/com/x/DeadTest.java",
                "package com.x;\n\npublic class DeadTest {\n    Dead d = new Dead();\n}\n");
        write(project, "target/generated-sources/com/x/Copy.java",
                "package com.x;\n\npublic class Copy {\n    Dead d;\n}\n");

        StageHandler.StageOutcome outcome = evidenceOf(ghostItem(project, "com.x.Dead")).outcome();

        assertEquals(StageHandler.StageOutcome.DONE, outcome.kind());
        String anchors = String.valueOf(outcome.output().get("anchors"));
        assertTrue(anchors.contains("没有其它文件引用 Dead"), anchors);
        assertTrue(anchors.contains("类 com.x.Dead"), anchors);
        assertTrue(anchors.contains("public int f()"), anchors);
        assertTrue(anchors.contains("id=E1"), anchors);
        assertNull(outcome.output().get("premise"));
    }

    @Test
    void locationsThatAreNotRealClassesDoNotChangeTheOldBehaviour() {
        // 架构规则待办在类名缺失时位置是维度名（class / method），不是类
        WorkbenchItem item = WorkbenchItem.builder().itemKey("k").source(WorkbenchItem.SOURCE_ARCH_RULE)
                .projectPath(temp.toString()).title("幽灵类：class（isolated）").location("class").build();

        StageHandler.StageOutcome outcome = evidenceOf(item).outcome();

        assertEquals(StageHandler.StageOutcome.DONE, outcome.kind());
        assertNull(outcome.output().get("className"));
    }

    private static WorkbenchItem ghostItem(Path project, String className) {
        return WorkbenchItem.builder().itemKey("arch:rule:" + project + ":1")
                .source(WorkbenchItem.SOURCE_ARCH_RULE).projectPath(project.toString())
                .title("幽灵类：" + className + "（isolated）").location(className).severity("P2").build();
    }

    /** 一次阶段执行的结论与它发布的事件：失败结论不带 output，阶段产物只落在 checkpoint 里。 */
    private record Run(StageHandler.StageOutcome outcome, InMemoryAgentEvents events, long sessionId) {
        String checkpoint(String stage) {
            return events.findBySessionId(sessionId).stream()
                    .filter(e -> e.getType() == EventType.CHECKPOINT)
                    .map(e -> String.valueOf(e.getPayload()))
                    .filter(p -> p.contains("\"nodeName\":\"" + stage + "\""))
                    .reduce((first, second) -> second).orElse("");
        }
    }

    /** 跑一遍代码实证；图谱查询全部返回空（幽灵类嫌疑在图里本来就孤立）。 */
    private static Run evidenceOf(WorkbenchItem item) {
        KnowledgeGraphQueries graph = mock(KnowledgeGraphQueries.class);
        when(graph.getMethodsByClass(anyString(), isNull(), anyList()))
                .thenReturn(ApiResponse.<List<Map<String, Object>>>success(List.of()));
        InMemoryAgentEvents events = new InMemoryAgentEvents();
        StageContext ctx = new StageContext(
                WorkbenchFixRun.builder().id(9L).itemKey(item.getItemKey()).sessionId(78L).build(), item,
                new WorkbenchEventSink(events, new ObjectMapper()), new HashMap<>(), null);
        return new Run(new EvidenceStage(graph, mock(AgentEventRepository.class), new ObjectMapper()).execute(ctx),
                events, 78L);
    }

    /** 跑一遍 E2E 阶段，连同它发布的事件一起返回。 */
    private static Run e2eOf(Map<String, Object> spec, Path worktree, Path project) {
        InMemoryAgentEvents events = new InMemoryAgentEvents();
        StageContext ctx = new StageContext(
                WorkbenchFixRun.builder().id(5L).itemKey("k1").sessionId(77L).worktreePath(worktree.toString()).build(),
                WorkbenchItem.builder().itemKey("k1").projectPath(project.toString()).title("t").build(),
                new WorkbenchEventSink(events, new ObjectMapper()), Map.of("spec", spec), null);
        return new Run(new E2eStage(mock(TargetProcessManager.class),
                mock(DiffExtractService.class), mock(ImpactAnalysisService.class), mock(TestScopeService.class),
                mock(PiFlowClient.class), new ObjectMapper()).execute(ctx), events, 77L);
    }

    @Test
    void rootEntryLookupCountsOnlyWhenRootEntriesHasSomething() {
        // 入口查询的返回永远带着 4 个键（空的也是空数组）：空数组不算「在入口点的调用链上」
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("rootEntries", new ArrayList<>());
        empty.put("directCallers", new ArrayList<>());
        assertFalse(EvidenceStage.hasRootEntries(empty));
        assertFalse(EvidenceStage.hasRootEntries(null));
        assertTrue(EvidenceStage.hasRootEntries(roots(Map.of("entryKey", "POST /api/bookings"))));
        assertEquals("POST /api/bookings，DELETE /api/bookings/{id}", EvidenceStage.rootEntryLabels(roots(
                Map.of("entryKey", "POST /api/bookings"), Map.of("entryKey", "DELETE /api/bookings/{id}"))));
        // 没有入口键时退回「全限定类名.方法」（真实数据总带 entryKey，这条只是兜底）
        assertEquals("com.x.BookingService.cancel", EvidenceStage.rootEntryLabels(
                roots(Map.of("className", "com.x.BookingService", "methodName", "cancel"))));
    }

    @Test
    void callerLabelSummarisesAChainInsteadOfDumpingTheMap() {
        // 反查入口给的是整条链：锚点只留「入口键 ← 类.方法」，不把带方法体 / 路径的整张 Map 拍成文本
        Map<Object, Object> chain = new LinkedHashMap<>();
        chain.put(0, List.of(Map.of("className", "com.x.BookingController", "methodName", "create", "methodBody", "x".repeat(500))));
        chain.put(1, List.of(Map.of("className", "com.x.BookingService", "methodName", "createBooking")));
        Map<String, Object> affecting = new LinkedHashMap<>();
        affecting.put("entryKey", "POST /api/bookings");
        affecting.put("chain", chain);
        assertEquals("POST /api/bookings ← com.x.BookingController#create ← com.x.BookingService#createBooking",
                EvidenceStage.callerLabel(affecting));

        // 经 JSON 往返后深度键会变成字符串
        Map<Object, Object> stringKeys = new LinkedHashMap<>();
        stringKeys.put("0", List.of(Map.of("className", "A", "methodName", "a")));
        stringKeys.put("1", List.of(Map.of("className", "B", "methodName", "b")));
        Map<String, Object> roundTripped = new LinkedHashMap<>();
        roundTripped.put("entryKey", "GET /x");
        roundTripped.put("chain", stringKeys);
        assertEquals("GET /x ← A#a ← B#b", EvidenceStage.callerLabel(roundTripped));

        // 同一层方法多时只带前几个
        Map<Object, Object> wide = new LinkedHashMap<>();
        wide.put(0, List.of(Map.of("className", "A", "methodName", "a"), Map.of("className", "B", "methodName", "b"),
                Map.of("className", "C", "methodName", "c"), Map.of("className", "D", "methodName", "d")));
        Map<String, Object> many = new LinkedHashMap<>();
        many.put("entryKey", "GET /w");
        many.put("chain", wide);
        assertEquals("GET /w ← A#a / B#b / C#c …共 4 个", EvidenceStage.callerLabel(many));

        assertEquals("com.x.A#m", EvidenceStage.callerLabel(Map.of("className", "com.x.A", "methodName", "m")));
    }

    @Test
    void failingApiCasesThatAlsoFailOnTheBaselineAreNotHeldAgainstTheFix() {
        // 2026-12-19 真机：Spec 的用例假设「会议室 1 已存在」、期望 200（契约是 201）。修复前后是同样的结果——
        // 用例自身的问题，不能算到修复头上（算了就把智能体打回开发，它为了过用例往服务里加了「启动时预置默认会议室」）
        List<Map<String, Object>> fix = new ArrayList<>();
        fix.add(apiResult("参数非法 400", true, 400));
        fix.add(apiResult("创建预订（假设会议室 1 已存在）", false, 404));
        fix.add(apiResult("修复新增的接口", false, 500));
        fix.add(apiResult("期望码写成 200", false, 201));
        fix.add(apiResult("路径不存在", false, null));
        fix.add(apiResult("基线能过、修复后挂", false, 500));
        List<Map<String, Object>> baseline = List.of(
                apiResult("创建预订", false, 404),       // 两边都 404：用例自身的问题
                apiResult("修复新增的接口", false, null), // 基线没有这个路由（没有状态码）：不算
                apiResult("期望码写成 200", false, 201),  // 两边都 201：用例自身的问题
                apiResult("路径不存在", false, null),
                apiResult("基线能过、修复后挂", true, 200)); // 修复引入的失败：必须算

        int excused = E2eStage.markBaselineFailed(fix, List.of(1, 2, 3, 4, 5), baseline);

        assertEquals(2, excused);
        assertEquals(true, fix.get(1).get("baselineFailed"));
        assertEquals(true, fix.get(3).get("baselineFailed"));
        assertNull(fix.get(2).get("baselineFailed"));
        assertNull(fix.get(4).get("baselineFailed"));
        assertNull(fix.get(5).get("baselineFailed"));
        assertEquals(List.of("参数非法 400", "修复新增的接口", "路径不存在", "基线能过、修复后挂"),
                E2eStage.counted(fix).stream().map(r -> String.valueOf(r.get("name"))).toList());
        assertEquals("创建预订（假设会议室 1 已存在）（两边都是 404）、期望码写成 200（两边都是 201）",
                E2eStage.baselineFailedNames(fix));
    }

    @Test
    void aCaseThatDiesInTheSameSetupStepOnBothSidesIsTheCasesOwnProblem() {
        // 2026-12-20 真机：Spec 给「先查一下列表」写了 capture，空库上两边都记不下值，
        // 却被报成「修复前都能通过，是这次修复引入的问题」，智能体被冤枉着打回了开发
        String setupError = "前置步骤 GET /api/rooms 的响应里没有 id，capture「beforeRooms」记不下值";
        List<Map<String, Object>> fix = new ArrayList<>();
        fix.add(setupFailure("新建会议室（先查列表）", setupError));
        fix.add(apiResult("修复本该新增的接口", false, null));
        fix.add(setupFailure("修复把建会议室的接口改坏了",
                "前置步骤未通过：POST /api/rooms → 500（用例依赖的数据没有造出来）"));
        fix.add(apiResult("路径不存在", false, null));
        List<Map<String, Object>> baseline = List.of(
                setupFailure("新建会议室（先查列表）", setupError),  // 两边同样的前置步骤失败：用例自身的问题
                apiResult("修复本该新增的接口", false, null),       // 路径不在接口映射中，不是前置步骤的失败：不算
                apiResult("建会议室的接口在基线上是好的", true, 201), // 修复前前置步骤能过：修复引入的失败，必须算
                setupFailure("路径不存在", "路径不在代码的接口映射中"));

        int excused = E2eStage.markBaselineFailed(fix, List.of(0, 1, 2, 3), baseline);

        assertEquals(1, excused);
        assertEquals(true, fix.get(0).get("baselineFailed"));
        assertEquals(setupError, fix.get(0).get("baselineError"));
        assertNull(fix.get(1).get("baselineFailed"));
        assertNull(fix.get(2).get("baselineFailed"));
        assertNull(fix.get(3).get("baselineFailed"));
        assertEquals(List.of("修复本该新增的接口", "修复把建会议室的接口改坏了", "路径不存在"),
                E2eStage.counted(fix).stream().map(r -> String.valueOf(r.get("name"))).toList());
        assertEquals("新建会议室（先查列表）（两边都没有走到主请求：" + setupError + "）",
                E2eStage.baselineFailedNames(fix));
    }

    /** 前置步骤就失败的用例结果：没有 status，带 setupFailed。 */
    private static Map<String, Object> setupFailure(String name, String error) {
        Map<String, Object> result = apiResult(name, false, null);
        result.put("setupFailed", true);
        result.put("error", error);
        return result;
    }

    private static Map<String, Object> apiResult(String name, boolean passed, Integer status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("passed", passed);
        if (status != null) {
            result.put("status", status);
        }
        return result;
    }

    @Test
    void ghostClassWhoseMethodsAreOnAnEntryPointCallChainFailsTheRun() throws IOException {
        Path project = temp.resolve("onchain");
        write(project, "src/main/java/com/x/Helper.java",
                "package com.x;\n\npublic class Helper {\n    public int f() {\n        return 1;\n    }\n}\n");
        // 图谱说这个方法从入口可达（控制器调它）：别的文件一个字都没提它，也不是幽灵类
        KnowledgeGraphQueries graph = mock(KnowledgeGraphQueries.class);
        when(graph.getMethodsByClass(anyString(), isNull(), anyList()))
                .thenReturn(ApiResponse.<List<Map<String, Object>>>success(List.of(Map.of("methodName", "f"))));
        when(graph.getRootEntries(anyString(), anyString(), isNull(), anyList()))
                .thenReturn(ApiResponse.success(roots(Map.of("entryKey", "POST /api/x"))));
        InMemoryAgentEvents events = new InMemoryAgentEvents();
        WorkbenchItem item = ghostItem(project, "com.x.Helper");
        StageContext ctx = new StageContext(
                WorkbenchFixRun.builder().id(9L).itemKey(item.getItemKey()).sessionId(78L).build(), item,
                new WorkbenchEventSink(events, new ObjectMapper()), new HashMap<>(), null);

        StageHandler.StageOutcome outcome = new EvidenceStage(graph, mock(AgentEventRepository.class), new ObjectMapper()).execute(ctx);

        assertEquals(StageHandler.StageOutcome.INVALID, outcome.kind());
        assertTrue(outcome.message().contains("的方法在入口点的调用链上"), outcome.message());
        assertTrue(String.valueOf(events.findBySessionId(78L)).contains("POST /api/x"));
    }

    private static Map<String, Object> roots(Map<String, Object>... entries) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rootEntries", new ArrayList<>(List.of(entries)));
        return out;
    }

    // ──────────────────────────── 全链路 E2E：基线护栏 ────────────────────────────

    @Test
    void e2eFailsWhenTheFixRemovedTheStartupClassTheProjectHadBefore() throws IOException {
        Path baseline = temp.resolve("baseline");
        write(baseline, "src/main/java/demo/DemoApplication.java", """
                package demo;

                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class DemoApplication {
                }
                """);
        Path worktree = temp.resolve("fix-without-app");
        Files.createDirectories(worktree);
        Map<String, Object> spec = specOf(
                testCase("unit", "服务可用", "com.a.DemoApplicationTest#a", "通过"),
                testCase("api", "查询", "GET /users/1", "返回 200"));

        Run run = e2eOf(spec, worktree, baseline);

        // 修复前能启动、修复后找不到启动类：失败结束，不降级成「只验构建」
        assertEquals(StageHandler.StageOutcome.FAILED, run.outcome().kind());
        assertEquals(E2eStage.LOST_STARTUP_CLASS, run.outcome().message());
        assertTrue(run.checkpoint("e2e").contains("\"passed\":false"), run.checkpoint("e2e"));
    }

    @Test
    void e2eStillOnlyVerifiesTheBuildWhenTheProjectNeverHadAStartupClass() throws IOException {
        // 两边都是没有启动类、也没有构建文件的空目录（构建步骤按解释型项目跳过，单测里不跑 Maven）
        Path baseline = temp.resolve("lib-only");
        Files.createDirectories(baseline);
        Path worktree = temp.resolve("lib-fix");
        Files.createDirectories(worktree);
        Map<String, Object> spec = specOf(testCase("unit", "工具类可用", "com.a.UtilTest#a", "通过"));

        StageHandler.StageOutcome outcome = e2eOf(spec, worktree, baseline).outcome();

        // 和以前一样只验证构建，不因基线护栏判失败
        assertEquals(StageHandler.StageOutcome.DONE, outcome.kind());
        assertEquals(false, outcome.output().get("serviceStarted"));
        assertTrue(String.valueOf(outcome.output().get("steps")).contains("项目没有 @SpringBootApplication 启动类"),
                String.valueOf(outcome.output().get("steps")));
    }

    // ──────────────────────────── 用例回归：改动的现有测试与全量 ────────────────────────────

    @Test
    void modifiedExistingFilesAreToldApartFromNewOnes() throws Exception {
        Path repo = temp.resolve("repo");
        write(repo, "pom.xml", "<project></project>");
        write(repo, "src/main/java/com/x/A.java", "package com.x;\npublic class A {}\n");
        write(repo, "src/test/java/com/x/ATest.java", "package com.x;\npublic class ATest {}\n");
        git(repo, "init", "-q");
        git(repo, "add", ".");
        git(repo, "commit", "-q", "-m", "init");
        write(repo, "src/test/java/com/x/ATest.java", "package com.x;\npublic class ATest { int changed; }\n");
        write(repo, "src/test/java/com/x/BTest.java", "package com.x;\npublic class BTest {}\n");
        write(repo, "target/junk.txt", "build output");

        // 修复改过的现有测试要能和 Spec 点名的新测试区分开
        assertEquals(List.of("src/test/java/com/x/ATest.java"), DevelopStage.modifiedExistingFiles(repo));
        assertTrue(DevelopStage.changesIn(repo).containsAll(
                List.of("src/test/java/com/x/ATest.java", "src/test/java/com/x/BTest.java")));
    }

    @Test
    void testSourcesAndTestClassCounts() throws IOException {
        assertTrue(TestsStage.isTestSource("src/test/java/com/a/FooTest.java"));
        assertTrue(TestsStage.isTestSource("module/src/test/java/com/a/FooTest.java"));
        assertTrue(TestsStage.isTestSource("src/main/java/com/a/FooTests.java"));
        assertTrue(TestsStage.isTestSource("src/test/kotlin/com/a/FooTest.kt"));
        assertFalse(TestsStage.isTestSource("src/main/java/com/a/Foo.java"));
        assertFalse(TestsStage.isTestSource("docs/FooTest.md"));

        Path repo = temp.resolve("count");
        write(repo, "src/test/java/com/a/OneTest.java", "class OneTest {}");
        write(repo, "module/src/test/java/com/a/TwoTests.java", "class TwoTests {}");
        write(repo, "target/surefire-reports/com/a/OneTest.java", "class OneTest {}");
        write(repo, "node_modules/pkg/src/test/java/x/ThreeTest.java", "class ThreeTest {}");
        write(repo, "src/main/java/com/a/Plain.java", "class Plain {}");

        // 构建产物与依赖目录里的不算
        assertEquals(2, TestsStage.countTestClasses(repo));
        assertEquals(0, TestsStage.countTestClasses(temp.resolve("nope")));
    }

    // ──────────────────────────── 工具 ────────────────────────────

    private static Map<String, Object> testCase(String type, String name, String target, String verify) {
        Map<String, Object> testCase = new LinkedHashMap<>();
        testCase.put("type", type);
        testCase.put("name", name);
        testCase.put("target", target);
        testCase.put("verify", verify);
        return testCase;
    }

    private static Map<String, Object> specOf(Map<String, Object>... cases) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("goal", "修复问题");
        spec.put("acceptanceCriteria", List.of("不再出错"));
        spec.put("testCases", new ArrayList<>(List.of(cases)));
        return spec;
    }

    private static void write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.add("-c");
        command.add("user.name=t");
        command.add("-c");
        command.add("user.email=t@example.com");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
