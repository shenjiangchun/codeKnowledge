package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.ram.contract.SchemaValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 验收标准算不算「已覆盖」要看实现方案里的「验收标准 → 步骤」映射。真实输出里这个映射在
 * {@code biz_plan} 下面（契约、归一化、兜底桩都这样放），只认顶层会漏掉，正常方案就被判没过。
 */
@DisplayName("VerifyNode 验收映射在 biz_plan 下也算覆盖")
class VerifyNodeMappingLevelTest {

    private static final List<String> CRITERIA = List.of(
            "整句验收标准一，步骤里不会原样复述",
            "整句验收标准二，步骤里不会原样复述");

    private final VerifyNode verifyNode = new VerifyNode(new SchemaValidator(), mock(VerifyInputAssembler.class));

    private Map<String, Object> implement(Map<String, Object> mapping, boolean nested) {
        Map<String, Object> biz = new java.util.LinkedHashMap<>();
        biz.put("steps", List.of("修改 SettingsController：新增 Environment 依赖", "重写 resolveConfigPath()"));
        biz.put("data_flow", "x");
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (nested) {
            biz.put("acceptance_mapping", mapping);
            out.put("biz_plan", biz);
        } else {
            out.put("biz_plan", biz);
            out.put("acceptance_mapping", mapping);
        }
        out.put("api_changes", List.of());
        out.put("state_machine_changes", List.of());
        out.put("data_model_changes", List.of());
        return out;
    }

    private Map<String, Object> run(Map<String, Object> implement) {
        Map<String, Object> impact = Map.of(
                "affected_entries", Map.of("direct", List.of()),
                "methods_to_modify", List.of());
        return verifyNode.execute(Map.of(
                "implement", implement,
                "impact", impact,
                "acceptance_criteria", CRITERIA,
                "intent", "修复设置页保存配置后重启不生效"));
    }

    @Test
    @DisplayName("映射在 biz_plan 下面（真实输出的位置）：逐条映射到步骤就算覆盖，校验通过")
    void mappingUnderBizPlanCountsAsAddressed() {
        Map<String, Object> out = run(implement(Map.of("AC1", List.of("Step1"), "AC2", List.of("Step2")), true));

        assertThat(out.get("pass")).isEqualTo(true);
        assertThat(out.get("blockers")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> checks = (List<Map<String, Object>>) out.get("checks");
        assertThat(String.valueOf(checks.get(0).get("detail"))).contains("acceptance_mapping 覆盖 2 条");
    }

    @Test
    @DisplayName("映射在顶层（旧写法）：同样算覆盖")
    void mappingAtTheTopLevelStillCounts() {
        Map<String, Object> out = run(implement(Map.of("AC1", List.of("Step1"), "AC2", List.of("Step2")), false));

        assertThat(out.get("pass")).isEqualTo(true);
    }

    @Test
    @DisplayName("没有映射、步骤也不复述标准：仍然如实判没过，并给出阻塞项")
    void noMappingStillFails() {
        Map<String, Object> out = run(implement(Map.of(), true));

        assertThat(out.get("pass")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<String> blockers = (List<String>) out.get("blockers");
        assertThat(blockers).hasSize(2).allMatch(b -> b.startsWith("AC not addressed:"));
    }
}
