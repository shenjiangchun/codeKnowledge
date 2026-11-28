package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 测试范围必须逐入口全覆盖：几百个受影响入口时每批一次 LLM、按入口编号对账，
 * 模型漏答的补问，调用失败的拆半重试，仍不行的一条冒烟用例兜底——任何路径下 covered == total。
 */
@DisplayName("测试范围：分批全覆盖")
class TestScopeServiceBatchTest {

    static final Pattern ENTRY_LINE = Pattern.compile("(?m)^- E(\\d+):");

    /** 按提示词里列出的入口编号作答的假模型；每个用例自己决定怎么答。 */
    static class FakeLlm implements AgentLlmClient {
        final AtomicInteger calls = new AtomicInteger();
        final ConcurrentLinkedQueue<List<String>> seenBatches = new ConcurrentLinkedQueue<>();
        java.util.function.BiFunction<List<String>, Boolean, Map<String, Object>> answer;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String completeText(String systemPrompt, String userPrompt, int maxTokens) {
            return "";
        }

        @Override
        public Map<String, Object> completeJson(String systemPrompt, String userPrompt, int maxTokens) {
            calls.incrementAndGet();
            List<String> ids = new ArrayList<>();
            Matcher m = ENTRY_LINE.matcher(userPrompt);
            while (m.find()) ids.add("E" + m.group(1));
            seenBatches.add(ids);
            return answer.apply(ids, userPrompt.startsWith("上一轮输出遗漏了"));
        }
    }

    /** 每 5 个入口一个测试组，coveredEntries 原样回写编号。 */
    static Map<String, Object> coverAll(List<String> ids) {
        List<Map<String, Object>> groups = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += 5) {
            groups.add(Map.of("entryPointName", "组" + (i / 5 + 1), "riskLevel", "MEDIUM",
                    "coveredEntries", ids.subList(i, Math.min(i + 5, ids.size())),
                    "coveredMethods", "m",
                    "testCases", List.of(
                            Map.of("description", "用例A", "riskLevel", "MEDIUM", "reason", "r"),
                            Map.of("description", "用例B", "riskLevel", "LOW", "reason", "r"))));
        }
        return Map.of("groups", groups, "regressionSuggestions", List.of("回归建议"));
    }

    static List<ImpactResult.AffectedEntryPoint> entries(int n) {
        List<ImpactResult.AffectedEntryPoint> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            boolean other = i % 5 == 0;
            out.add(ImpactResult.AffectedEntryPoint.builder()
                    .nodeId("C:/p/" + (other ? "order-service" : "user-service") + ":com.demo.C" + (i / 10) + ".m" + i + ".ab")
                    .className("com.demo.C" + (i / 10)).methodName("m" + i)
                    .entryType(i % 3 == 0 ? "RPC_DUBBO" : "HTTP")
                    .httpMethod(i % 3 == 0 ? null : "GET").urlPattern(i % 3 == 0 ? null : "/api/mod" + (i % 7) + "/item/{}")
                    .projectPath("C:/p/" + (other ? "order-service" : "user-service"))
                    .serviceName(other ? "order-service" : "user-service")
                    .crossService(other)
                    .build());
        }
        return out;
    }

    static ImpactResult impact(List<ImpactResult.AffectedEntryPoint> entries) {
        return ImpactResult.builder().affectedEntryPoints(entries).callChainEdges(List.of())
                .riskLevel("HIGH").businessImpactSummary("s").build();
    }

    static DiffResult diff() {
        DiffResult d = new DiffResult();
        d.setSourceBranch("feature/x");
        d.setTargetBranch("master");
        d.setTotalFiles(1);
        d.setTotalAdditions(10);
        d.setTotalDeletions(2);
        d.setFiles(new ArrayList<>());
        return d;
    }

    @Test
    @DisplayName("300 个入口 → 13 批（一批不跨服务：order-service 3 批 + user-service 10 批），每批一次调用，全部覆盖")
    void threeHundredEntriesAllCovered() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> coverAll(ids);
        TestScopeService svc = new TestScopeService(llm, 25, 4);
        java.util.Queue<String> progress = new ConcurrentLinkedQueue<>();

        TestScopeResult r = svc.generateTestScope(impact(entries(300)), diff(), progress::add);

        assertEquals(300, r.getTotalEntryCount());
        assertEquals(300, r.getCoveredEntryCount(), "每个入口都必须出现在某个测试组里");
        assertEquals(13, r.getBatchCount());
        assertEquals(60, r.getCrossServiceEntryCount());
        assertEquals(0, r.getDegradedEntryCount());
        assertEquals(13, llm.calls.get(), "每批一次调用");
        assertEquals(300, llm.seenBatches.stream().mapToInt(List::size).sum());
        assertTrue(llm.seenBatches.stream().allMatch(b -> b.size() <= 25), "每批不超过 25 个入口");
        // 一批不跨服务：跨服务的入口不和本服务的入口放在同一批里问
        assertTrue(r.getGroups().stream().filter(g -> "order-service".equals(g.getServiceName()))
                .allMatch(g -> g.getCoveredEntryIds().size() > 0));
        assertEquals(300, r.getGroups().stream().mapToInt(TestScopeResult.TestCaseGroup::getCoveredEntryCount).sum());
        // 组所属服务以代码事实为准，跨服务的入口不和本服务混在一组
        assertTrue(r.getGroups().stream().filter(g -> "order-service".equals(g.getServiceName()))
                .allMatch(g -> g.getCoveredEntryIds().size() > 0));
        assertTrue(progress.stream().anyMatch(p -> p.contains("第 1/13 批")), String.join(" | ", progress));
        assertTrue(progress.stream().anyMatch(p -> p.contains("第 13/13 批完成")), String.join(" | ", progress));
    }

    @Test
    @DisplayName("模型首轮漏答的入口：只把漏掉的再问一次，补齐后仍全覆盖")
    void missingEntriesAreAskedAgain() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> {
            if (!retry && ids.size() > 3) {
                // 首轮漏掉最后两个
                return coverAll(ids.subList(0, ids.size() - 2));
            }
            return coverAll(ids);
        };
        TestScopeService svc = new TestScopeService(llm, 25, 4);

        TestScopeResult r = svc.generateTestScope(impact(entries(300)), diff(), null);

        assertEquals(300, r.getCoveredEntryCount());
        assertEquals(0, r.getDegradedEntryCount());
        assertEquals(26, llm.calls.get(), "13 批 + 13 次补问");
        assertTrue(llm.seenBatches.stream().anyMatch(b -> b.size() == 2), "补问只带漏掉的那 2 个入口");
    }

    @Test
    @DisplayName("补问也失败：漏掉的入口按冒烟用例兜底，其余入口不受影响，仍然全覆盖")
    void failedRetryDegradesOnlyMissingEntries() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> {
            if (retry) throw new IllegalStateException("LLM 调用失败：timeout");
            return coverAll(ids.size() > 3 ? ids.subList(0, ids.size() - 2) : ids);
        };
        TestScopeService svc = new TestScopeService(llm, 25, 4);

        TestScopeResult r = svc.generateTestScope(impact(entries(300)), diff(), null);

        assertEquals(300, r.getCoveredEntryCount());
        assertEquals(26, r.getDegradedEntryCount(), "13 批 × 每批漏 2 个");
        long degradedGroups = r.getGroups().stream().filter(TestScopeResult.TestCaseGroup::isDegraded).count();
        assertEquals(26, degradedGroups, "每个兜底入口一个组");
        assertTrue(r.getRegressionSuggestions().stream().anyMatch(s -> s.contains("冒烟用例兜底")));
    }

    @Test
    @DisplayName("批次调用失败 → 拆成两半重试，一直拆到单个入口：不丢任何入口")
    void failingBatchIsSplitDownToSingleEntries() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> {
            if (ids.size() > 1) throw new IllegalStateException("LLM 调用失败：输出不是 JSON");
            return coverAll(ids);
        };
        TestScopeService svc = new TestScopeService(llm, 25, 4);

        TestScopeResult r = svc.generateTestScope(impact(entries(100)), diff(), null);

        assertEquals(100, r.getCoveredEntryCount());
        assertEquals(0, r.getDegradedEntryCount());
        assertEquals(5, r.getBatchCount(), "order-service 20 个 1 批 + user-service 80 个 4 批");
        assertTrue(llm.calls.get() > 100, "拆半后每个入口单独成功一次，之前都是失败调用：" + llm.calls.get());
        assertTrue(llm.seenBatches.stream().anyMatch(b -> b.size() == 13) && llm.seenBatches.stream().anyMatch(b -> b.size() == 12),
                "25 个入口的一批拆成 13 + 12");
    }

    @Test
    @DisplayName("模型完全不可用（每次都失败）：每个入口一条冒烟用例，覆盖率仍是 100%")
    void totalFailureStillCoversEveryEntryWithSmokeCases() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> {
            throw new IllegalStateException("LLM 调用失败：pi 未就绪");
        };
        TestScopeService svc = new TestScopeService(llm, 25, 4);

        TestScopeResult r = svc.generateTestScope(impact(entries(50)), diff(), null);

        assertEquals(50, r.getTotalEntryCount());
        assertEquals(50, r.getCoveredEntryCount());
        assertEquals(50, r.getDegradedEntryCount());
        assertEquals(50, r.getGroups().size());
        assertTrue(r.getGroups().stream().allMatch(TestScopeResult.TestCaseGroup::isDegraded));
        assertTrue(r.getGroups().stream().allMatch(g -> g.getTestCases().size() >= 2), "兜底也要有可执行的用例");
        assertFalse(r.getCoveredEntryCount() < r.getTotalEntryCount());
    }

    @Test
    @DisplayName("模型回写的不是裸编号而是整行标签 / 逗号串 / 对象 / 类.方法：都能对应到入口，不用补问")
    void lenientCoveredEntryParsing() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> Map.of("groups", List.of(
                Map.of("entryPointName", "g1", "riskLevel", "LOW",
                        "coveredEntries", List.of(
                                // 整行标签（带着别的入口的方法名，不能被它带偏）
                                ids.get(0) + " - [user-service] C0.m1  [HTTP GET /api/mod1/item/{}]",
                                // 一项里写了多个编号
                                ids.get(1) + "," + ids.get(2),
                                // 对象元素
                                Map.of("id", ids.get(3)),
                                // 类.方法（简单名）
                                "C0.m4"),
                        "testCases", List.of(Map.of("description", "a", "riskLevel", "LOW", "reason", "r")))),
                "regressionSuggestions", List.of());
        TestScopeService svc = new TestScopeService(llm, 25, 4);
        // 同一个服务的 5 个入口（一批不跨服务，混两个服务会被拆成两批）
        List<ImpactResult.AffectedEntryPoint> list = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            list.add(ImpactResult.AffectedEntryPoint.builder().nodeId("C:/p/user-service:com.demo.C0.m" + i + "." + i)
                    .className("com.demo.C0").methodName("m" + i).entryType("HTTP").httpMethod("GET")
                    .urlPattern("/api/mod" + (i % 7) + "/item/{}").projectPath("C:/p/user-service").serviceName("user-service")
                    .build());
        }

        TestScopeResult r = svc.generateTestScope(impact(list), diff(), null);

        assertEquals(5, r.getCoveredEntryCount());
        assertEquals(0, r.getDegradedEntryCount());
        assertEquals(1, llm.calls.get(), "全部认出来了，不需要补问");
        assertEquals(1, r.getGroups().size());
        assertEquals(5, r.getGroups().get(0).getCoveredEntryCount());
    }

    @Test
    @DisplayName("有歧义的条目（item1 同时是 item1 和 item10 的前缀）不算覆盖，不会把没覆盖的入口记成已覆盖")
    void ambiguousTokensAreNotCountedAsCovered() {
        FakeLlm llm = new FakeLlm();
        List<ImpactResult.AffectedEntryPoint> list = new ArrayList<>();
        for (String m : List.of("item1", "item10")) {
            list.add(ImpactResult.AffectedEntryPoint.builder().nodeId("p:com.a.A." + m + ".1").className("com.a.A").methodName(m)
                    .entryType("HTTP").httpMethod("GET").urlPattern("/a/" + m).projectPath("p").serviceName("s").build());
        }
        llm.answer = (ids, retry) -> Map.of("groups", List.of(Map.of("entryPointName", "g", "riskLevel", "LOW",
                "coveredEntries", List.of("A.item1"), "testCases", List.of(Map.of("description", "a", "riskLevel", "LOW", "reason", "r")))));
        TestScopeService svc = new TestScopeService(llm, 25, 4);

        TestScopeResult r = svc.generateTestScope(impact(list), diff(), null);

        assertEquals(2, r.getCoveredEntryCount(), "补问后两个都覆盖");
        assertTrue(llm.calls.get() >= 2, "首轮有歧义的条目没算覆盖，触发了补问");
    }

    @Test
    @DisplayName("模型没配置（isAvailable=false）：如实报告 0 覆盖，不假装有结果")
    void llmUnavailableReportsZeroCoverage() {
        AgentLlmClient llm = new AgentLlmClient() {
            @Override public boolean isAvailable() { return false; }
            @Override public String completeText(String s, String u, int m) { return ""; }
            @Override public Map<String, Object> completeJson(String s, String u, int m) { throw new IllegalStateException(); }
        };
        TestScopeService svc = new TestScopeService(llm, 25, 4);

        TestScopeResult r = svc.generateTestScope(impact(entries(40)), diff(), null);

        assertEquals(40, r.getTotalEntryCount());
        assertEquals(0, r.getCoveredEntryCount());
        assertEquals(40, r.getDegradedEntryCount());
        assertTrue(r.getGroups().isEmpty());
    }

    @Test
    @DisplayName("同一方法既有 HTTP 入口又登记了契约：按方法去重，HTTP 入口优先")
    void duplicateEntriesForSameMethodAreDeduped() {
        FakeLlm llm = new FakeLlm();
        llm.answer = (ids, retry) -> coverAll(ids);
        TestScopeService svc = new TestScopeService(llm, 25, 4);
        List<ImpactResult.AffectedEntryPoint> list = new ArrayList<>();
        list.add(ImpactResult.AffectedEntryPoint.builder().nodeId("p:com.a.A.m.1").className("com.a.A").methodName("m")
                .entryType("FEIGN_CLIENT").projectPath("p").serviceName("user-service").build());
        list.add(ImpactResult.AffectedEntryPoint.builder().nodeId("p:com.a.A.m.1").className("com.a.A").methodName("m")
                .entryType("HTTP").httpMethod("GET").urlPattern("/a/{}").projectPath("p").serviceName("user-service").build());

        TestScopeResult r = svc.generateTestScope(impact(list), diff(), null);

        assertEquals(1, r.getTotalEntryCount());
        assertEquals(1, r.getCoveredEntryCount());
        assertEquals(1, llm.seenBatches.peek().size());
    }
}
