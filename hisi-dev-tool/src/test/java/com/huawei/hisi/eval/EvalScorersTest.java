package com.huawei.hisi.eval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("StableKeys 与打分器")
class EvalScorersTest {

    @Test
    @DisplayName("稳定键提取：FQCN#method，缺失字段跳过")
    void stableKeyExtraction() {
        Map<String, Object> golden = StableKeys.fromImpactOutput(Map.of(
                "methods_to_modify", List.of(
                        Map.of("className", "com.demo.OrderService", "methodName", "syncStatus"),
                        Map.of("className", "", "methodName", "x")),
                "affected_entries", Map.of(
                        "direct", List.of(Map.of("className", "com.demo.OrderController", "methodName", "update")),
                        "indirect", List.of())));
        assertThat(golden.get("target_methods")).isEqualTo(List.of("com.demo.OrderService#syncStatus"));
        @SuppressWarnings("unchecked")
        Map<String, Object> affected = (Map<String, Object>) golden.get("affected_entries");
        assertThat(affected.get("direct")).isEqualTo(List.of("com.demo.OrderController#update"));
    }

    @Test
    @DisplayName("impact 打分：golden 可解析率 + verify 检查通过率")
    void impactScoring() {
        com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository methodRepo =
                mock(com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository.class);
        when(methodRepo.findByProjectPathAndClassName("p", "com.demo.OrderService"))
                .thenReturn(List.of(com.huawei.hisi.neo4j.model.MethodNode.builder()
                        .nodeId("p:com.demo.OrderService.syncStatus.abc")
                        .className("com.demo.OrderService").methodName("syncStatus").projectPath("p").build()));
        KgProbe probe = new KgProbe(methodRepo);
        EvalScorers scorers = new EvalScorers();
        Map<String, Object> golden = Map.of(
                "target_methods", List.of("com.demo.OrderService#syncStatus", "com.demo.Gone#deleted"),
                "affected_entries", Map.of("direct", List.of(), "indirect", List.of()));
        Map<String, Object> verify = Map.of("checks", List.of(
                Map.of("passed", true), Map.of("passed", false), Map.of("passed", true)));

        Map<String, Object> score = scorers.scoreImpact("p", golden, verify, probe);

        assertThat(score.get("golden_resolution_rate")).isEqualTo(0.5);
        assertThat(score.get("stale")).isEqualTo(true); // 0.5 < 0.7 阈值
        assertThat(score.get("verify_checks_pass_rate")).isEqualTo(0.667);
    }

    @Test
    @DisplayName("fix 打分：DONE 但 tests 未过 → 不一致")
    void fixScoring() {
        EvalScorers scorers = new EvalScorers();
        assertThat(scorers.scoreFix("DONE", true, null).get("pipeline_self_consistency")).isEqualTo(true);
        assertThat(scorers.scoreFix("DONE", false, null).get("pipeline_self_consistency")).isEqualTo(false);
        assertThat(scorers.scoreFix("FAILED", false, null).get("pipeline_self_consistency")).isEqualTo(true);
    }
}
