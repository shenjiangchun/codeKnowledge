package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.ram.contract.SchemaValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SuppressWarnings("unchecked")
@ExtendWith(MockitoExtension.class)
class VerifyNodeTest {

    private SchemaValidator schemaValidator;
    private VerifyNode verifyNode;
    @Mock
    private VerifyInputAssembler inputAssembler;

    @BeforeEach
    void setUp() {
        schemaValidator = new SchemaValidator();
        verifyNode = new VerifyNode(schemaValidator, inputAssembler);
    }

    private Map<String, Object> implementWith(List<String> steps,
                                               List<Map<String, Object>> apiChanges) {
        Map<String, Object> biz = new java.util.LinkedHashMap<>();
        biz.put("steps", steps);
        biz.put("data_flow", "x");
        return Map.of(
                "biz_plan", biz,
                "api_changes", apiChanges,
                "state_machine_changes", List.of(),
                "data_model_changes", List.of(),
                "config_changes", List.of()
        );
    }

    private Map<String, Object> impactWith(boolean validationPassed, List<String> violations) {
        return Map.of(
                "validation", Map.of("passed", validationPassed, "violations", violations),
                "affected_entries", Map.of("direct", List.of(), "indirect", List.of()),
                "methods_to_modify", List.of()
        );
    }

    @Test
    @DisplayName("runs 6 checks and passes when all are green")
    void verify_runs6ChecksAndPassesWhenAllGreen() {
        Map<String, Object> impact = Map.of(
                "validation", Map.of("passed", true, "violations", List.of()),
                "affected_entries", Map.of(
                        "direct", List.of(Map.of("className", "ReqController", "methodName", "deliver", "type", "CONTROLLER")),
                        "indirect", List.of()
                ),
                "methods_to_modify", List.of(
                        Map.of("className", "RequireStatusServiceImpl", "methodName", "syncReqStatus")
                )
        );
        Map<String, Object> implement = Map.of(
                "biz_plan", Map.of("steps", List.of("修改syncReqStatus方法，满足AC1要求"), "data_flow", "x"),
                "api_changes", List.of(
                        Map.of("endpoint", "POST /api/req/deliver",
                               "current_behavior", "不变", "new_behavior", "回卷",
                               "method_ref", "ReqController#deliver"),
                        Map.of("endpoint", "internal",
                               "current_behavior", "只同步", "new_behavior", "同步+回卷",
                               "method_ref", "RequireStatusServiceImpl#syncReqStatus")
                ),
                "state_machine_changes", List.of(Map.of(
                        "enum_type", "ReqStatus",
                        "old_values", List.of("初始", "已发行"),
                        "new_values", List.of("初始", "设计"),
                        "migration_note", "存量已发行→设计"
                )),
                "data_model_changes", List.of(),
                "config_changes", List.of()
        );
        Map<String, Object> input = Map.of(
                "implement", implement,
                "impact", impact,
                "acceptance_criteria", List.of("AC1"),
                "intent", "需求状态回卷修改"
        );

        Map<String, Object> out = verifyNode.execute(input);

        assertThat((Boolean) out.get("pass")).isTrue();
        assertThat((List<?>) out.get("blockers")).isEmpty();
        List<Map<String, Object>> checks = (List<Map<String, Object>>) out.get("checks");
        assertThat(checks).hasSize(6);
        assertThat(checks.stream().map(c -> c.get("name")).toList())
                .containsExactly(
                        "acceptance_criteria_addressed",
                        "api_changes_consistent",
                        "state_changes_complete",
                        "data_migration_covered",
                        "impact_validation_passed",
                        "change_coverage_ratio"
                );
    }

    @Test
    @DisplayName("fails when acceptance criteria not addressed by biz_plan.steps")
    void verify_failsWhenACNotAddressed() {
        Map<String, Object> input = Map.of(
                "implement", implementWith(List.of("Generic step"), List.of()),
                "impact", impactWith(true, List.of()),
                "acceptance_criteria", List.of("AC1", "AC2"),
                "intent", "fix bug"
        );

        Map<String, Object> out = verifyNode.execute(input);

        assertThat((Boolean) out.get("pass")).isFalse();
        assertThat((List<Object>) out.get("blockers"))
                .contains("AC not addressed: AC1", "AC not addressed: AC2");
    }

    /** 2026-12-14 真机实测那份：5 条整句的验收标准，实现方案带 AC1–AC5 的映射，步骤没有原样复述标准。 */
    private static final List<String> REAL_CRITERIA = List.of(
            "以 java -jar 启动且用命令行参数 --spring.config.additional-location=file:./config/ 指定配置目录时，"
                    + "SettingsController 能解析到与实际被 Spring 加载一致的 config/application.yml（不能依赖 System.getProperty）。",
            "在没有任何外部 application.yml 存在时，POST /api/settings/config 保存到 Spring Boot 默认搜索位置。",
            "已经用 spring.config.additional-location 指定配置文件的部署保存行为不回退。",
            "新增单元测试：验证 additional-location 仅作为 Spring Environment 属性时能被正确解析。",
            "POST /api/settings/config 返回成功且文件实际写入，读取来源与写入来源为同一文件。");

    private static final List<String> REAL_STEPS = List.of(
            "修改 SettingsController：新增 Environment 依赖，构造函数改为 SettingsController(ProxyConfig, Environment)。",
            "重写 resolveConfigPath()：改用 environment.getProperty(\"spring.config.additional-location\")。",
            "修改 saveConfig()：回退路径改为 <user.dir>/config/application.yml。",
            "修改 updateProxySettings() 与 persistProxyToYaml()。",
            "新增 SettingsControllerTest.java。");

    private Map<String, Object> implementWithMapping(Map<String, Object> mapping) {
        Map<String, Object> biz = new java.util.LinkedHashMap<>();
        biz.put("steps", REAL_STEPS);
        biz.put("data_flow", "x");
        Map<String, Object> implement = new java.util.LinkedHashMap<>();
        implement.put("biz_plan", biz);
        implement.put("api_changes", List.of());
        implement.put("state_machine_changes", List.of());
        implement.put("data_model_changes", List.of());
        implement.put("config_changes", List.of());
        if (mapping != null) {
            implement.put("acceptance_mapping", mapping);
        }
        return implement;
    }

    @Test
    @DisplayName("验收标准按 acceptance_mapping 算覆盖：整句标准 + 步骤不复述 = 通过（真机实测被判失败的那份）")
    void verify_mappingCountsAsAddressed() {
        Map<String, Object> input = Map.of(
                "implement", implementWithMapping(Map.of(
                        "AC1", List.of("Step2"),
                        "AC2", List.of("Step3", "Step5"),
                        "AC3", List.of("Step2", "Step4"),
                        "AC4", List.of("Step6"),
                        "AC5", List.of("Step2", "Step3", "Step5"))),
                "impact", impactWith(true, List.of()),
                "acceptance_criteria", REAL_CRITERIA,
                "intent", "修复设置页保存配置后重启不生效"
        );

        Map<String, Object> out = verifyNode.execute(input);

        List<Map<String, Object>> checks = (List<Map<String, Object>>) out.get("checks");
        assertThat(checks.get(0))
                .containsEntry("name", "acceptance_criteria_addressed")
                .containsEntry("passed", true);
        assertThat(String.valueOf(checks.get(0).get("detail"))).contains("acceptance_mapping 覆盖 5 条");
        assertThat(acBlockers(out)).isEmpty();
    }

    private static List<Object> acBlockers(Map<String, Object> out) {
        return ((List<Object>) out.get("blockers")).stream()
                .filter(b -> String.valueOf(b).startsWith("AC not addressed"))
                .toList();
    }

    @Test
    @DisplayName("没有映射、步骤也不复述标准：仍然判未覆盖；映射里值为空的不算覆盖")
    void verify_mappingIsRequiredOrVerbatim() {
        Map<String, Object> noMapping = Map.of(
                "implement", implementWithMapping(null),
                "impact", impactWith(true, List.of()),
                "acceptance_criteria", REAL_CRITERIA,
                "intent", "修复设置页保存配置后重启不生效"
        );
        assertThat(acBlockers(verifyNode.execute(noMapping))).hasSize(5);

        Map<String, Object> partiallyMapped = Map.of(
                "implement", implementWithMapping(Map.of(
                        "1", List.of("Step2"),
                        "ac2", List.of("Step3"),
                        "AC3", List.of(),
                        "AC4", " ",
                        "AC5", List.of("Step2"))),
                "impact", impactWith(true, List.of()),
                "acceptance_criteria", REAL_CRITERIA,
                "intent", "修复设置页保存配置后重启不生效"
        );
        assertThat(acBlockers(verifyNode.execute(partiallyMapped)))
                .containsExactly("AC not addressed: " + REAL_CRITERIA.get(2), "AC not addressed: " + REAL_CRITERIA.get(3));
    }

    @Test
    @DisplayName("fails when impact.validation.passed is false")
    void verify_failsWhenImpactValidationViolated() {
        Map<String, Object> input = Map.of(
                "implement", implementWith(List.of("Address AC1"), List.of()),
                "impact", impactWith(false, List.of("EntryX not in KG")),
                "acceptance_criteria", List.of("AC1"),
                "intent", "fix bug"
        );

        Map<String, Object> out = verifyNode.execute(input);

        assertThat((Boolean) out.get("pass")).isFalse();
        assertThat((List<Object>) out.get("blockers")).contains("EntryX not in KG");
    }

    @Test
    @DisplayName("fails when direct entries lack api_changes")
    void verify_failsWhenDirectEntriesLackApiChanges() {
        Map<String, Object> impact = Map.of(
                "validation", Map.of("passed", true, "violations", List.of()),
                "affected_entries", Map.of(
                        "direct", List.of(Map.of("className", "OrderController", "methodName", "createOrder", "type", "HTTP")),
                        "indirect", List.of()
                ),
                "methods_to_modify", List.of()
        );
        Map<String, Object> implement = Map.of(
                "biz_plan", Map.of("steps", List.of("修改Order"), "data_flow", "x"),
                "api_changes", List.of(), // Empty — no api_change for OrderController#createOrder
                "state_machine_changes", List.of(),
                "data_model_changes", List.of(),
                "config_changes", List.of()
        );
        Map<String, Object> input = Map.of(
                "implement", implement,
                "impact", impact,
                "acceptance_criteria", List.of("Order"),
                "intent", "modify order"
        );

        Map<String, Object> out = verifyNode.execute(input);

        assertThat((Boolean) out.get("pass")).isFalse();
        assertThat((List<Object>) out.get("blockers"))
                .anyMatch(b -> b.toString().contains("Direct entry not in api_changes"));
    }

    @Test
    @DisplayName("fails when intent mentions state changes but state_machine_changes is empty")
    void verify_failsWhenStateChangesMissing() {
        Map<String, Object> input = Map.of(
                "implement", implementWith(List.of("修改状态逻辑"), List.of()),
                "impact", impactWith(true, List.of()),
                "acceptance_criteria", List.of("状态"),
                "intent", "需求状态变更回卷逻辑修改"
        );

        Map<String, Object> out = verifyNode.execute(input);

        List<Map<String, Object>> checks = (List<Map<String, Object>>) out.get("checks");
        Map<String, Object> stateCheck = checks.stream()
                .filter(c -> "state_changes_complete".equals(c.get("name")))
                .findFirst().orElseThrow();
        assertThat(stateCheck.get("passed")).isEqualTo(false);
    }

    @Test
    @DisplayName("fails when state_machine_changes lack migration_note or data_model_changes")
    void verify_failsWhenStateChangesLackMigration() {
        Map<String, Object> implement = Map.of(
                "biz_plan", Map.of("steps", List.of("修改状态"), "data_flow", "x"),
                "api_changes", List.of(),
                "state_machine_changes", List.of(Map.of(
                        "enum_type", "ReqStatus",
                        "old_values", List.of("初始"),
                        "new_values", List.of("设计"),
                        "migration_note", "" // Empty — no migration plan
                )),
                "data_model_changes", List.of(), // Also empty
                "config_changes", List.of()
        );
        Map<String, Object> input = Map.of(
                "implement", implement,
                "impact", impactWith(true, List.of()),
                "acceptance_criteria", List.of("修改状态"),
                "intent", "状态变更"
        );

        Map<String, Object> out = verifyNode.execute(input);

        List<Map<String, Object>> checks = (List<Map<String, Object>>) out.get("checks");
        Map<String, Object> migrationCheck = checks.stream()
                .filter(c -> "data_migration_covered".equals(c.get("name")))
                .findFirst().orElseThrow();
        assertThat(migrationCheck.get("passed")).isEqualTo(false);
    }

    @Test
    @DisplayName("change_coverage_ratio calculates correctly")
    void verify_changeCoverageRatioCalculatesCorrectly() {
        Map<String, Object> impact = Map.of(
                "validation", Map.of("passed", true, "violations", List.of()),
                "affected_entries", Map.of("direct", List.of(), "indirect", List.of()),
                "methods_to_modify", List.of(
                        Map.of("className", "RequireStatusServiceImpl", "methodName", "syncReqStatus"),
                        Map.of("className", "ReqController", "methodName", "deliver")
                )
        );
        // api_change only covers ReqController#deliver, not RequireStatusServiceImpl#syncReqStatus
        Map<String, Object> implement = Map.of(
                "biz_plan", Map.of("steps", List.of("修改回卷"), "data_flow", "x"),
                "api_changes", List.of(Map.of(
                        "endpoint", "POST /api/deliver",
                        "current_behavior", "不变",
                        "new_behavior", "回卷",
                        "method_ref", "ReqController#deliver"
                )),
                "state_machine_changes", List.of(),
                "data_model_changes", List.of(),
                "config_changes", List.of()
        );
        Map<String, Object> input = Map.of(
                "implement", implement,
                "impact", impact,
                "acceptance_criteria", List.of("回卷"),
                "intent", "回卷逻辑"
        );

        Map<String, Object> out = verifyNode.execute(input);

        List<Map<String, Object>> checks = (List<Map<String, Object>>) out.get("checks");
        Map<String, Object> ratioCheck = checks.stream()
                .filter(c -> "change_coverage_ratio".equals(c.get("name")))
                .findFirst().orElseThrow();
        String detail = (String) ratioCheck.get("detail");
        assertThat(detail).contains("50%"); // 1 out of 2 methods covered
    }
}
