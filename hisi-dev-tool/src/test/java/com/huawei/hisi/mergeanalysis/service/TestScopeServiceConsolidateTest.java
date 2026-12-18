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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归建议按主题归并走一遍完整流程：假模型在「各批」里每批回一条共有的建议和一条本批专用的，
 * 最后那次归并调用回按主题分好的结果。只断言确定性的结构和计数，不断言模型文字。
 */
@DisplayName("合入分析：回归建议主题归并（流程）")
class TestScopeServiceConsolidateTest {

    static final Pattern ENTRY_LINE = Pattern.compile("(?m)^- E(\\d+):");
    static final String SHARED = "回归认证与鉴权：确保所有新增接口均经过认证拦截";
    /** 9 条互不相像的本批专用建议（各带一个接口路径，归并结果里能按路径对上） */
    static final List<String> OWN = List.of(
            "回归 /api/orders 创建订单：金额为负数时应返回 400", "回归 /api/orders/cancel 取消订单：已发货的订单不能取消",
            "回归 /api/payments/refund 退款：退款金额超过原订单金额时拒绝", "回归 /api/stocks/deduct 扣库存：库存不足时返回 409",
            "回归 /api/coupons/apply 用券：过期券不能使用", "回归 /api/users/avatar 上传头像：超过 5MB 的文件要拒绝",
            "回归 /api/messages/consume 消费消息：重复投递时幂等", "回归 /api/exports/report 导出报表：文件编码是 UTF-8",
            "回归 /api/search/query 查询：关键词为空时的行为");
    /** 归并调用的回答：3 个主题 5 条 */
    static final String MERGED_AUTH = "回归认证与鉴权：所有新增接口都要经过认证拦截";
    static final String MERGED_TRADE = "回归 /api/orders 的创建与取消、/api/payments/refund 退款、/api/stocks/deduct 扣库存的边界";
    static final String MERGED_MISC = "回归 /api/coupons/apply 用券、/api/users/avatar 上传头像、/api/messages/consume 消费消息";
    static final String MERGED_EXPORT = "回归 /api/exports/report 导出报表：文件编码是 UTF-8";
    static final String MERGED_SEARCH = "回归 /api/search/query 查询：关键词为空时的行为";

    /**
     * 批次调用按提示词里有没有入口行来认；归并调用的提示词以「共 」开头，另记次数。
     *
     * @param returnGroups 批次调用回不回测试组：不回的话每个入口都会漏掉、再问一次、最后按冒烟用例兜底
     */
    static class FakeLlm implements AgentLlmClient {
        final AtomicInteger batchCalls = new AtomicInteger();
        final AtomicInteger consolidateCalls = new AtomicInteger();
        final List<String> prompts = new ArrayList<>();
        private final boolean returnGroups;

        FakeLlm(boolean returnGroups) {
            this.returnGroups = returnGroups;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String completeText(String systemPrompt, String userPrompt, int maxTokens) {
            return "";
        }

        @Override
        public synchronized Map<String, Object> completeJson(String systemPrompt, String userPrompt, int maxTokens) {
            prompts.add(userPrompt);
            if (userPrompt.startsWith("共 ")) {
                consolidateCalls.incrementAndGet();
                return Map.of("topics", List.of(
                        Map.of("topic", "认证与鉴权", "suggestions", List.of(MERGED_AUTH)),
                        Map.of("topic", "交易与库存", "suggestions", List.of(MERGED_TRADE)),
                        Map.of("topic", "优惠、资料与消息", "suggestions", List.of(MERGED_MISC, MERGED_EXPORT, MERGED_SEARCH))));
            }
            int call = batchCalls.incrementAndGet();
            List<String> ids = new ArrayList<>();
            Matcher m = ENTRY_LINE.matcher(userPrompt);
            while (m.find()) {
                ids.add("E" + m.group(1));
            }
            List<Map<String, Object>> groups = new ArrayList<>();
            if (returnGroups) {
                for (String id : ids) {
                    groups.add(Map.of("entryPointName", "组", "riskLevel", "MEDIUM", "coveredEntries", List.of(id),
                            "testCases", List.of(Map.of("description", "用例", "riskLevel", "MEDIUM", "reason", "r"))));
                }
            }
            return Map.of("groups", groups, "regressionSuggestions", List.of(SHARED, OWN.get((call - 1) % OWN.size())));
        }
    }

    static List<ImpactResult.AffectedEntryPoint> entries(int n) {
        List<ImpactResult.AffectedEntryPoint> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(ImpactResult.AffectedEntryPoint.builder()
                    .nodeId("/svc:com.demo.C" + (i / 10) + ".m" + i + ".x")
                    .className("com.demo.C" + (i / 10)).methodName("m" + i)
                    .entryType("HTTP").httpMethod("GET").urlPattern("/api/mod" + (i % 4) + "/item/{}")
                    .projectPath("/svc").serviceName("svc").crossService(false)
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
        d.setSourceBranch("feature");
        d.setTargetBranch("master");
        d.setFiles(new ArrayList<>());
        return d;
    }

    @Test
    @DisplayName("10 批共 20 条建议：去重后 10 条，等所有批次出完后再调一次模型，按主题归并成 5 条")
    void suggestionsAreConsolidatedAfterAllBatches() {
        FakeLlm llm = new FakeLlm(true);
        List<String> progress = new ArrayList<>();
        // 250 个入口、每批 25 个 → 10 批；每批 2 条 → 20 条原始建议：共有的那条并成 1 条，9 条专用的各留一条（第 10 批重复了第 1 条）→ 10 条
        TestScopeResult r = new TestScopeService(llm, 25, 2).generateTestScope(impact(entries(250)), diff(), progress::add);

        assertThat(r.getBatchCount()).isEqualTo(10);
        assertThat(llm.batchCalls.get()).isEqualTo(10);
        assertThat(r.getCoveredEntryCount()).isEqualTo(250);
        assertThat(r.getRawSuggestionCount()).isEqualTo(20);
        assertThat(llm.consolidateCalls.get()).isEqualTo(1);
        // 归并是最后一步：归并调用的提示词排在所有批次之后
        assertThat(llm.prompts.get(llm.prompts.size() - 1)).startsWith("共 10 条建议：\n1. " + SHARED);

        assertThat(r.isSuggestionsConsolidated()).isTrue();
        assertThat(r.getSuggestionsBeforeConsolidation()).hasSize(10).startsWith(SHARED);
        assertThat(r.getSuggestionTopics()).extracting(TestScopeResult.SuggestionTopic::getTopic)
                .containsExactly("认证与鉴权", "交易与库存", "优惠、资料与消息");
        // regressionSuggestions 是各主题平铺开来的清单；平铺清单里的每一条都属于某个主题
        assertThat(r.getRegressionSuggestions()).containsExactly(MERGED_AUTH, MERGED_TRADE, MERGED_MISC, MERGED_EXPORT, MERGED_SEARCH);
        assertThat(r.getSuggestionConsolidationNote()).isEqualTo("已由模型按主题归并：10 条 → 5 条（3 个主题）");
        assertThat(progress).contains("回归建议已由模型按主题归并：10 条 → 5 条（3 个主题）");
        // 去重的计数不受归并影响，照旧记录
        assertThat(r.getMergedSuggestionCount()).isEqualTo(10);
    }

    @Test
    @DisplayName("平台的兜底说明不送去归并，归并之后接在清单最后")
    void platformNoteIsNotSentToTheModel() {
        FakeLlm llm = new FakeLlm(false);
        // 不回测试组 → 每批的入口都漏掉、再问一次、最后按冒烟用例兜底：10 批 × 2 次调用 = 20 次，建议还是共有的 1 条 + 专用的 9 条 = 10 条
        TestScopeResult r = new TestScopeService(llm, 25, 2).generateTestScope(impact(entries(250)), diff());

        String consolidationPrompt = llm.prompts.get(llm.prompts.size() - 1);
        assertThat(llm.consolidateCalls.get()).isEqualTo(1);
        assertThat(consolidationPrompt).startsWith("共 10 条建议：").doesNotContain("模型未在测试组中覆盖");

        assertThat(r.getSuggestionTopics()).hasSize(3);
        assertThat(r.getRegressionSuggestions()).hasSize(6)
                .startsWith(MERGED_AUTH)
                .endsWith("250 个入口点模型未在测试组中覆盖，已按每入口一条冒烟用例兜底，建议人工补充");
        assertThat(r.getDegradedEntryCount()).isEqualTo(250);
        assertThat(r.getSuggestionConsolidationNote()).isEqualTo("已由模型按主题归并：10 条 → 5 条（3 个主题）");
    }

    @Test
    @DisplayName("归并调用失败：保留去重后的清单，结果里写明原因")
    void failedConsolidationKeepsDedupedList() {
        AgentLlmClient flaky = new AgentLlmClient() {
            int batches;

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String completeText(String systemPrompt, String userPrompt, int maxTokens) {
                return "";
            }

            @Override
            public synchronized Map<String, Object> completeJson(String systemPrompt, String userPrompt, int maxTokens) {
                if (userPrompt.startsWith("共 ")) {
                    throw new IllegalStateException("timeout");
                }
                List<String> ids = new ArrayList<>();
                Matcher m = ENTRY_LINE.matcher(userPrompt);
                while (m.find()) {
                    ids.add("E" + m.group(1));
                }
                List<Map<String, Object>> groups = new ArrayList<>();
                for (String id : ids) {
                    groups.add(Map.of("coveredEntries", List.of(id),
                            "testCases", List.of(Map.of("description", "用例", "riskLevel", "MEDIUM", "reason", "r"))));
                }
                return Map.of("groups", groups, "regressionSuggestions", List.of(SHARED, OWN.get((batches++) % OWN.size())));
            }
        };

        TestScopeResult r = new TestScopeService(flaky, 25, 2).generateTestScope(impact(entries(250)), diff());

        assertThat(r.isSuggestionsConsolidated()).isFalse();
        assertThat(r.getSuggestionTopics()).isEmpty();
        assertThat(r.getSuggestionsBeforeConsolidation()).hasSize(10);
        assertThat(r.getRegressionSuggestions()).hasSize(10).startsWith(SHARED);
        assertThat(r.getSuggestionConsolidationNote()).isEqualTo("模型归并没有成功，保留归并前的清单");
    }
}
