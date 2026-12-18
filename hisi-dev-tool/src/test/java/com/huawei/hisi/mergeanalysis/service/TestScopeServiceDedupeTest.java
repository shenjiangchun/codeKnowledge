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
 * 回归建议跨批去重走一遍完整流程（F09）：假模型每一批都回同一条「认证与鉴权」外加一条本批专用的建议，
 * 结果里前者只出现一次，各批专用的都在，去重前后的条数记在结果里。只断言确定性的计数和条目，不断言模型文字。
 */
@DisplayName("合入分析：回归建议跨批去重（流程）")
class TestScopeServiceDedupeTest {

    static final Pattern ENTRY_LINE = Pattern.compile("(?m)^- E(\\d+):");
    static final String SHARED = "回归认证与鉴权：确保所有新增接口均经过认证拦截";
    static final String SHARED_REWORDED = "1. 回归认证与鉴权：确保所有新增接口均经过认证拦截。";
    /** 每次调用各用一条互不相像的专用建议（24 条够 21 批用）；各说各事的建议不能被去重并掉。 */
    static final List<String> OWN = List.of(
            "登录态刷新与续期的回归", "订单金额计算与四舍五入的回归", "库存扣减与回补的回归", "消息消费幂等的回归",
            "分页边界与排序的回归", "导出文件编码的回归", "缓存失效后回源的回归", "重试补偿与死信的回归",
            "网关超时与兜底的回归", "权限变更后即时生效的回归", "并发下重复提交的回归", "空值与缺省值处理的回归",
            "时区与跨零点的回归", "长事务与锁等待的回归", "批量接口部分失败的回归", "附件大小上限的回归",
            "敏感字段脱敏的回归", "灰度开关兼容的回归", "历史数据迁移的回归", "审计日志完整性的回归",
            "限流与降级的回归", "配置热更新的回归", "跨服务事务一致性的回归", "版本兼容与回滚的回归");

    static class FakeLlm implements AgentLlmClient {
        final AtomicInteger calls = new AtomicInteger();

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
            int call = calls.incrementAndGet();
            List<String> ids = new ArrayList<>();
            Matcher m = ENTRY_LINE.matcher(userPrompt);
            while (m.find()) {
                ids.add("E" + m.group(1));
            }
            List<Map<String, Object>> groups = new ArrayList<>();
            for (String id : ids) {
                groups.add(Map.of("entryPointName", "组", "riskLevel", "MEDIUM", "coveredEntries", List.of(id),
                        "testCases", List.of(Map.of("description", "用例", "riskLevel", "MEDIUM", "reason", "r"))));
            }
            // 同一批里就把同一条建议换着写法写两遍；另一条是本批专用的
            return Map.of("groups", groups, "regressionSuggestions",
                    List.of(SHARED, OWN.get((call - 1) % OWN.size()), SHARED_REWORDED));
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
    @DisplayName("8 批都回了同一条建议（还有换写法的副本）：结果里只有一条，本批专用的都留着")
    void sharedSuggestionAppearsOnce() {
        FakeLlm llm = new FakeLlm();
        // 200 个入口、每批 25 个 → 8 批
        TestScopeResult r = new TestScopeService(llm, 25, 2).generateTestScope(impact(entries(200)), diff());

        assertThat(r.getBatchCount()).isEqualTo(8);
        assertThat(llm.calls.get()).isEqualTo(8);
        assertThat(r.getTotalEntryCount()).isEqualTo(200);
        assertThat(r.getCoveredEntryCount()).isEqualTo(200);
        // 8 批 × 3 条 = 24 条原始建议：同一条（8 次）和它的换写法副本（8 次）并成一条，8 条本批专用的各留一条
        assertThat(r.getRawSuggestionCount()).isEqualTo(24);
        assertThat(r.getMergedSuggestionCount()).isEqualTo(15);
        assertThat(r.getDroppedSuggestionCount()).isZero();
        assertThat(r.getRegressionSuggestions()).hasSize(9);
        assertThat(r.getRegressionSuggestions().stream().filter(SHARED::equals).count()).isEqualTo(1);
        assertThat(r.getRegressionSuggestions()).startsWith(SHARED);
        assertThat(r.getRegressionSuggestions().stream().filter(OWN::contains).count()).isEqualTo(8);
    }

    @Test
    @DisplayName("各批的建议互不相像、只有那一条是共有的：合并不了的都留着，不按总数截断")
    void unrelatedSuggestionsAreAllKept() {
        FakeLlm llm = new FakeLlm();
        // 525 个入口 → 21 批 → 21 条互不相同的专用建议，加上各批共有的那一条共 22 簇。
        // 真机那次的 61 条建议就是这样（两两最大相近度 0.497，一条也合并不了）：这种时候不能靠截断把列表砍短
        TestScopeResult r = new TestScopeService(llm, 25, 4).generateTestScope(impact(entries(525)), diff());

        assertThat(r.getBatchCount()).isEqualTo(21);
        assertThat(r.getRawSuggestionCount()).isEqualTo(63);
        // 合并掉的只有各批共有的那一条：21 次原样（并掉 20）+ 21 次换写法（并掉 21）= 41；21 条专用的互不相像，一条没并
        assertThat(r.getMergedSuggestionCount()).isEqualTo(41);
        assertThat(r.getDroppedSuggestionCount()).isZero();
        assertThat(r.getRegressionSuggestions()).hasSize(22);
        assertThat(r.getRegressionSuggestions().stream().filter(OWN::contains).count()).isEqualTo(21);
        assertThat(r.getCoveredEntryCount()).isEqualTo(525);
        // 22 条够得上主题归并的门槛，所以多调了一次模型；这个假模型回不了归并的格式 → 保留去重后的清单
        assertThat(llm.calls.get()).isEqualTo(22);
        assertThat(r.isSuggestionsConsolidated()).isFalse();
        assertThat(r.getSuggestionTopics()).isEmpty();
        assertThat(r.getSuggestionConsolidationNote()).contains("模型没有给出可用的归并结果").contains("保留归并前的清单");
    }

    @Test
    @DisplayName("模型没给建议：全是 0，不多出一条")
    void noSuggestions() {
        AgentLlmClient none = new AgentLlmClient() {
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
                return Map.of("regressionSuggestions", List.of());
            }
        };

        TestScopeResult r = new TestScopeService(none, 25, 2).generateTestScope(impact(entries(3)), diff());

        assertThat(r.getRegressionSuggestions()).hasSize(1); // 兜底冒烟用例的那条说明
        assertThat(r.getDegradedEntryCount()).isEqualTo(3);
        assertThat(r.getRawSuggestionCount()).isZero();
        assertThat(r.getMergedSuggestionCount()).isZero();
    }
}
