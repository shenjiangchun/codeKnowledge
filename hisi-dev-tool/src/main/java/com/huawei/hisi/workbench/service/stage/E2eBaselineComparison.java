package com.huawei.hisi.workbench.service.stage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 工作台 SDD 自动修复 E2E 阶段的「修复前基线 vs 修复后」逐条对照判定器（纯确定性逻辑）。
 *
 * <p>口径：
 * <ul>
 *   <li><b>Spec 目标用例</b>（{@code source="spec"}）：本次修复必须达成，修复后未通过一律阻断
 *       （修复前失败→修复后通过 = {@code FIXED}；修复前通过→修复后通过 = {@code ALREADY_PASSED}；
 *       修复前失败→修复后仍失败 = {@code STILL_FAILING}；修复前通过→修复后失败 = {@code REGRESSION}）。</li>
 *   <li><b>合入分析冒烟用例</b>（{@code source="merge-analysis"}）：作为受影响入口的回归保护网——
 *       若修复前基线本来就失败且修复后未恶化（如夹具项目里与本次无关的既有 NPE 500），判为
 *       {@code PRE_EXISTING_FAILURE}（不阻断本次修复，报告标黄提醒）；若基线通过而修复后失败，
 *       判为 {@code REGRESSION}（阻断并回退开发）；无法获取基线且修复后失败时保守判
 *       {@code FAILED_NO_BASELINE}（fail-closed，阻断）。</li>
 * </ul>
 */
public final class E2eBaselineComparison {

    public static final String VERDICT_FIXED = "FIXED";
    public static final String VERDICT_ALREADY_PASSED = "ALREADY_PASSED";
    public static final String VERDICT_NEW_PASSED = "NEW_PASSED";
    public static final String VERDICT_PRE_EXISTING_FAILURE = "PRE_EXISTING_FAILURE";
    public static final String VERDICT_REGRESSION = "REGRESSION";
    public static final String VERDICT_STILL_FAILING = "STILL_FAILING";
    public static final String VERDICT_FAILED_NO_BASELINE = "FAILED_NO_BASELINE";

    private static final Pattern PATH_PARAM = Pattern.compile("\\{[^/}]+}");

    private E2eBaselineComparison() {}

    public record Report(
            List<Map<String, Object>> rows,
            Map<String, Object> summary,
            List<Map<String, Object>> blockingRows
    ) {
        public boolean allNonBlockingPassed() {
            return blockingRows.isEmpty();
        }

        public String summaryLine() {
            int fixed = intOf(summary.get("fixed"));
            int alreadyPassed = intOf(summary.get("alreadyPassed"));
            int newPassed = intOf(summary.get("newPassed"));
            int preExisting = intOf(summary.get("preExistingFailure"));
            int regression = intOf(summary.get("regression"));
            int stillFailing = intOf(summary.get("stillFailing"));
            int failedNoBase = intOf(summary.get("failedNoBaseline"));
            List<String> parts = new ArrayList<>();
            if (fixed > 0) parts.add("已修复 " + fixed);
            if (alreadyPassed > 0) parts.add("基线已通过 " + alreadyPassed);
            if (newPassed > 0) parts.add("新增通过 " + newPassed);
            if (preExisting > 0) parts.add("既有故障 " + preExisting + "（不阻断）");
            if (regression > 0) parts.add("回归退化 " + regression);
            if (stillFailing > 0) parts.add("仍未修复 " + stillFailing);
            if (failedNoBase > 0) parts.add("无基线失败 " + failedNoBase);
            return parts.isEmpty() ? "无 API 用例" : String.join("，", parts);
        }

        private static int intOf(Object o) {
            return o instanceof Number n ? n.intValue() : 0;
        }
    }

    /** 仅请求维度键（形如 {@code POST /users}），用于区分 Spec 与合入分析来源以及无名用例回退。 */
    public static String requestKey(Map<String, Object> entry) {
        if (entry == null) {
            return "";
        }
        Object req = entry.get("request");
        if (req instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        Object target = entry.get("target");
        if (target instanceof String t && !t.isBlank()) {
            String[] parsed = SpecStage.parseRequest(t);
            if (parsed != null) {
                String concretePath = PATH_PARAM.matcher(parsed[1]).replaceAll("1");
                String query = E2eStage.queryOf(t);
                return parsed[0] + " " + concretePath + query;
            }
        }
        return "";
    }

    /**
     * 唯一用例键：同接口不同请求体/期望的多个用例（如 3 条都打 {@code POST /users} 的 Spec 用例）必须靠
     * {@code request + name} 区分，不能只按 {@code request} 建索引，否则后一条会覆盖前一条的基线结果。
     */
    public static String caseKey(Map<String, Object> entry) {
        if (entry == null) {
            return "";
        }
        String req = requestKey(entry);
        String name = entry.get("name") == null ? "" : String.valueOf(entry.get("name")).trim();
        if (!req.isEmpty() && !name.isEmpty()) {
            return req + " :: " + name;
        }
        return !req.isEmpty() ? req : name;
    }

    public static Set<String> caseKeysOf(List<Map<String, Object>> cases) {
        Set<String> keys = new LinkedHashSet<>();
        if (cases == null) {
            return keys;
        }
        for (Map<String, Object> tc : cases) {
            String key = caseKey(tc);
            if (!key.isEmpty()) {
                keys.add(key);
            }
            String req = requestKey(tc);
            if (!req.isEmpty()) {
                keys.add(req);
            }
        }
        return keys;
    }

    /** 把 baseline checkpoint 里的 {@code apiResults} 建索引（按 {@link #caseKey}）。 */
    public static Map<String, Map<String, Object>> indexBaselineResults(Map<String, Object> baselineArtifact) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        if (baselineArtifact == null || !(baselineArtifact.get("apiResults") instanceof List<?> list)) {
            return byKey;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> raw) {
                Map<String, Object> entry = new LinkedHashMap<>();
                raw.forEach((k, v) -> entry.put(String.valueOf(k), v));
                String key = caseKey(entry);
                if (!key.isEmpty()) {
                    byKey.put(key, entry);
                }
            }
        }
        return byKey;
    }

    /** 逐条对照修复后结果与基线结果，产出结构化对照行、汇总统计与阻断列表。 */
    public static Report compare(List<Map<String, Object>> afterResults,
                                 Map<String, Map<String, Object>> baselineByKey,
                                 Set<String> specRequestKeys,
                                 String baselineStatus,
                                 String baselineNote) {
        // 仅当某条 request 在基线里唯一存在时才允许按纯 request 回退（兼容无名或老格式基线键），绝不跨用例串味
        Map<String, Map<String, Object>> uniqueByRequest = new LinkedHashMap<>();
        Set<String> ambiguousRequests = new LinkedHashSet<>();
        if (baselineByKey != null) {
            for (Map.Entry<String, Map<String, Object>> e : baselineByKey.entrySet()) {
                String req = requestKey(e.getValue());
                if (req.isEmpty()) {
                    req = e.getKey().contains(" :: ") ? e.getKey().substring(0, e.getKey().indexOf(" :: ")) : e.getKey();
                }
                if (uniqueByRequest.containsKey(req)) {
                    ambiguousRequests.add(req);
                } else {
                    uniqueByRequest.put(req, e.getValue());
                }
            }
            ambiguousRequests.forEach(uniqueByRequest::remove);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> blockingRows = new ArrayList<>();

        int fixed = 0;
        int alreadyPassed = 0;
        int newPassed = 0;
        int preExisting = 0;
        int regression = 0;
        int stillFailing = 0;
        int failedNoBaseline = 0;

        for (Map<String, Object> after : afterResults) {
            String key = caseKey(after);
            String reqKey = requestKey(after);
            boolean isSpec = isSpecCase(after, key, reqKey, specRequestKeys);
            String source = isSpec ? "spec" : "merge-analysis";
            Map<String, Object> before = baselineByKey == null ? null : baselineByKey.get(key);
            if (before == null && !reqKey.isEmpty()) {
                before = baselineByKey != null && baselineByKey.containsKey(reqKey)
                        ? baselineByKey.get(reqKey)
                        : uniqueByRequest.get(reqKey);
            }

            boolean afterPassed = Boolean.TRUE.equals(after.get("passed"));
            Boolean beforePassed = before == null ? null : Boolean.TRUE.equals(before.get("passed"));

            String verdict;
            boolean blocking;
            if (afterPassed) {
                blocking = false;
                if (beforePassed == null) {
                    verdict = VERDICT_NEW_PASSED;
                    newPassed++;
                } else if (beforePassed) {
                    verdict = VERDICT_ALREADY_PASSED;
                    alreadyPassed++;
                } else {
                    verdict = VERDICT_FIXED;
                    fixed++;
                }
            } else {
                if (beforePassed == null) {
                    verdict = VERDICT_FAILED_NO_BASELINE;
                    blocking = true;
                    failedNoBaseline++;
                } else if (beforePassed) {
                    verdict = VERDICT_REGRESSION;
                    blocking = true;
                    regression++;
                } else if (isSpec) {
                    verdict = VERDICT_STILL_FAILING;
                    blocking = true;
                    stillFailing++;
                } else if (isSamePreExistingFailure(before, after)) {
                    verdict = VERDICT_PRE_EXISTING_FAILURE;
                    blocking = false;
                    preExisting++;
                } else {
                    verdict = VERDICT_REGRESSION;
                    blocking = true;
                    regression++;
                }
            }

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", after.getOrDefault("name", "未命名用例"));
            row.put("request", after.getOrDefault("request", key));
            row.put("source", source);
            if (after.get("expected") != null) {
                row.put("expected", after.get("expected"));
            }
            if (before != null) {
                row.put("beforePassed", beforePassed);
                if (before.get("status") != null) row.put("beforeStatus", before.get("status"));
                if (before.get("error") != null) row.put("beforeError", before.get("error"));
            }
            row.put("afterPassed", afterPassed);
            if (after.get("status") != null) row.put("afterStatus", after.get("status"));
            if (after.get("error") != null) row.put("afterError", after.get("error"));
            row.put("verdict", verdict);
            row.put("blocking", blocking);
            rows.add(row);

            if (blocking) {
                blockingRows.add(row);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", rows.size());
        summary.put("fixed", fixed);
        summary.put("alreadyPassed", alreadyPassed);
        summary.put("newPassed", newPassed);
        summary.put("preExistingFailure", preExisting);
        summary.put("regression", regression);
        summary.put("stillFailing", stillFailing);
        summary.put("failedNoBaseline", failedNoBaseline);
        summary.put("blockingFailures", blockingRows.size());
        summary.put("baselineStatus", baselineStatus == null ? "NONE" : baselineStatus);
        if (baselineNote != null && !baselineNote.isBlank()) {
            summary.put("baselineNote", baselineNote);
        }

        return new Report(rows, summary, blockingRows);
    }

    private static boolean isSpecCase(Map<String, Object> result, String key, String reqKey, Set<String> specRequestKeys) {
        Object src = result.get("source");
        if ("spec".equals(src)) {
            return true;
        }
        if ("merge-analysis".equals(src)) {
            return false;
        }
        if (specRequestKeys != null && (specRequestKeys.contains(key) || (!reqKey.isEmpty() && specRequestKeys.contains(reqKey)))) {
            return true;
        }
        String name = String.valueOf(result.getOrDefault("name", ""));
        return !name.startsWith("合入分析");
    }

    /**
     * 判断非 Spec 入口的失败是否属于「修复前即存在的同级别既有故障」：
     * 两者都是 5xx、或状态码完全一致、或都没有拿到 HTTP 状态码（同为网络/路由错）。
     */
    private static boolean isSamePreExistingFailure(Map<String, Object> before, Map<String, Object> after) {
        Integer bStatus = intOrNull(before.get("status"));
        Integer aStatus = intOrNull(after.get("status"));
        if (bStatus != null && aStatus != null) {
            return bStatus.equals(aStatus) || (bStatus >= 500 && aStatus >= 500);
        }
        return bStatus == null && aStatus == null;
    }

    private static Integer intOrNull(Object o) {
        return o instanceof Number n ? n.intValue() : null;
    }
}
