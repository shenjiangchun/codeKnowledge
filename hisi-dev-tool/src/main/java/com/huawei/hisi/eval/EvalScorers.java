package com.huawei.hisi.eval;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 确定性打分器（零算力）。指标命名如实：
 *
 * <ul>
 *   <li>{@code golden_resolution_rate}：golden 稳定键在当前图谱中的可解析比例——
 *       这是「数据体检」，不是质量分；低于阈值即 STALE_GOLDEN。</li>
 *   <li>{@code verify_checks_pass_rate}：RAM_IMPACT 会话 verify 检查点的六项检查通过率
 *       （Phase 0 修复 verify 真空后，这个指标才有信号）。</li>
 *   <li>{@code pipeline_self_consistency}：WB_FIX 运行终态与 tests/e2e 客观结果的
 *       一致率——测试用例与修复出自同一模型，只说明流程自洽，不说明修复正确。</li>
 * </ul>
 */
@Component
public class EvalScorers {

    /** golden 漂移阈值：可解析比例低于它即 STALE_GOLDEN。 */
    private static final double STALE_THRESHOLD = 0.7;

    /** RAM_IMPACT / MERGE_IMPACT：golden 可解析率 + verify 检查通过率。 */
    public Map<String, Object> scoreImpact(String projectPath, Map<String, Object> golden,
                                           Map<String, Object> verifyOutput, KgProbe probe) {
        Map<String, Object> score = new LinkedHashMap<>();
        Map<String, List<String>> keys = StableKeys.extract(golden);
        List<String> all = keys.values().stream().flatMap(List::stream).distinct().toList();

        Map<String, Boolean> resolution = probe.resolve(projectPath, all);
        long resolved = resolution.values().stream().filter(Boolean::booleanValue).count();
        double rate = all.isEmpty() ? 1.0 : (double) resolved / all.size();
        score.put("golden_resolution_rate", round(rate));
        score.put("resolved", resolved);
        score.put("total", all.size());
        score.put("stale", rate < STALE_THRESHOLD);

        if (verifyOutput != null && verifyOutput.get("checks") instanceof List<?> checks) {
            long passed = checks.stream()
                    .filter(c -> c instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("passed")))
                    .count();
            score.put("verify_checks_pass_rate", checks.isEmpty() ? 1.0 : round((double) passed / checks.size()));
            score.put("verify_checks_total", checks.size());
        }
        return score;
    }

    /** WB_FIX：终态与 tests/e2e 客观结论的一致率。 */
    public Map<String, Object> scoreFix(String runStatus, Boolean testsPassed, Boolean e2ePassed) {
        Map<String, Object> score = new LinkedHashMap<>();
        boolean done = "DONE".equals(runStatus);
        // DONE 的运行 tests 必须通过；e2e 有结果时必须通过（无 e2e 结果视为未覆盖，不判不一致）
        boolean consistent = !done || (Boolean.TRUE.equals(testsPassed)
                && (e2ePassed == null || Boolean.TRUE.equals(e2ePassed)));
        score.put("run_status", runStatus);
        score.put("tests_passed", testsPassed);
        score.put("e2e_passed", e2ePassed);
        score.put("pipeline_self_consistency", consistent);
        return score;
    }

    private static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
