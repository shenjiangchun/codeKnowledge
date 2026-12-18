package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用量看板（v7.0 M2.4）：按人/项目/模型聚合（task_usage × task × runtime × issue）。
 * 权限：管理员全员；负责人本项目；成员仅自己（自己的运行时产生的用量）。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/usage")
@RequiredArgsConstructor
public class UsageController {

    private final JdbcTemplate jdbc;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;

    @GetMapping("/summary")
    public ApiResponse<Map<String, Object>> summary(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }

        // 可见任务过滤子句
        String eligibleFilter = "";
        if (!ctx.isAdmin()) {
            Long userId = userRepository.findByUsername(ctx.username())
                    .map(UserRepository.UserWithPassword::id).orElse(null);
            if (userId == null) {
                return ApiResponse.success(emptySummary());
            }
            eligibleFilter = """
                     AND t.id IN (
                        SELECT tt.id FROM team_task tt
                        LEFT JOIN team_runtime r ON r.id = tt.runtime_id
                        WHERE r.owner = ?
                           OR tt.issue_id IN (
                                SELECT i.id FROM team_issue i
                                WHERE i.project_id IN (
                                    SELECT m.project_id FROM sys_project_member m
                                    WHERE m.user_id = ? AND m.role = 'LEAD' AND m.status = 'APPROVED'))
                     )
                    """;
            List<Map<String, Object>> totals = jdbc.queryForList("""
                    SELECT COALESCE(SUM(u.in_tokens), 0) AS in_tokens,
                           COALESCE(SUM(u.out_tokens), 0) AS out_tokens,
                           COALESCE(SUM(u.duration_ms), 0) AS duration_ms,
                           COUNT(DISTINCT u.task_id) AS tasks
                    FROM team_task_usage u JOIN team_task t ON t.id = u.task_id
                    WHERE 1=1
                    """ + eligibleFilter,
                    ctx.username(), userId);
            Map<String, Object> row = totals.isEmpty() ? Map.of("in_tokens", 0, "out_tokens", 0, "duration_ms", 0, "tasks", 0) : totals.get(0);
            return ApiResponse.success(Map.of(
                    "total", row,
                    "byUser", aggregateBy("COALESCE(r.owner, '?')", "用户", ctx, userId, eligibleFilter),
                    "byProject", aggregateBy("COALESCE(i.project_id, '?')", "项目", ctx, userId, eligibleFilter),
                    "byModel", aggregateBy("COALESCE(u.model, '?')", "模型", ctx, userId, eligibleFilter)));
        }

        Map<String, Object> totalRow = jdbc.queryForList("""
                SELECT COALESCE(SUM(u.in_tokens), 0) AS in_tokens,
                       COALESCE(SUM(u.out_tokens), 0) AS out_tokens,
                       COALESCE(SUM(u.duration_ms), 0) AS duration_ms,
                       COUNT(DISTINCT u.task_id) AS tasks
                FROM team_task_usage u
                """).get(0);
        return ApiResponse.success(Map.of(
                "total", totalRow,
                "byUser", aggregateBy("COALESCE(r.owner, '?')", "用户", ctx, null, ""),
                "byProject", aggregateBy("COALESCE(i.project_id, '?')", "项目", ctx, null, ""),
                "byModel", aggregateBy("COALESCE(u.model, '?')", "模型", ctx, null, "")));
    }

    private List<Map<String, Object>> aggregateBy(String groupExpr, String label, SecurityContext ctx,
                                                  Long userId, String eligibleFilter) {
        String sql = """
                SELECT %s AS key, COALESCE(SUM(u.in_tokens), 0) AS in_tokens,
                       COALESCE(SUM(u.out_tokens), 0) AS out_tokens,
                       COALESCE(SUM(u.duration_ms), 0) AS duration_ms,
                       COUNT(DISTINCT u.task_id) AS tasks
                FROM team_task_usage u
                JOIN team_task t ON t.id = u.task_id
                LEFT JOIN team_runtime r ON r.id = t.runtime_id
                LEFT JOIN team_issue i ON i.id = t.issue_id
                WHERE 1=1 %s
                GROUP BY key ORDER BY in_tokens DESC
                """.formatted(groupExpr, eligibleFilter);
        List<Map<String, Object>> rows = userId == null
                ? jdbc.queryForList(sql)
                : jdbc.queryForList(sql, ctx.username(), userId);
        // P1-4（2026-12-18 体验轮）：keyLabel 原来固定写死成「用户/项目/模型」三个维度词，
        // 拆分行里的名称列显示的不是真实名称。现在按 key 解析真实名称（缺失显示「未知」）。
        rows.forEach(row -> row.put("keyLabel", resolveLabel(label, String.valueOf(row.get("key")))));
        return rows;
    }

    /** 拆分行的名称列：用户 → 用户名；项目 → 项目名；模型 → 模型名本身；'?'/空 → 未知。 */
    private String resolveLabel(String dimension, String key) {
        if (key == null || key.isBlank() || "?".equals(key)) {
            return "未知";
        }
        if ("模型".equals(dimension)) {
            return key;
        }
        if ("用户".equals(dimension)) {
            return key;   // owner 记的就是用户名，直接显示
        }
        try {
            return projectRepository.findById(key).map(Project::name).orElse("项目 " + key);
        } catch (Exception e) {
            log.warn("[Usage] 解析项目名失败 key={}: {}", key, e.getMessage());
            return key;
        }
    }

    /** 趋势图（v7.0 M4.3）：按天聚合（人/项目/模型同 summary 口径）。 */
    @GetMapping("/trend")
    public ApiResponse<List<Map<String, Object>>> trend(HttpServletRequest request,
                                                        @org.springframework.web.bind.annotation.RequestParam(defaultValue = "7") int days) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(401).message("请先登录").build();
        }
        String eligibleFilter = "";
        Long userId = null;
        if (!ctx.isAdmin()) {
            userId = userRepository.findByUsername(ctx.username())
                    .map(UserRepository.UserWithPassword::id).orElse(null);
            if (userId == null) {
                return ApiResponse.success(List.of());
            }
            eligibleFilter = """
                     AND t.id IN (
                        SELECT tt.id FROM team_task tt
                        LEFT JOIN team_runtime r ON r.id = tt.runtime_id
                        WHERE r.owner = ?
                           OR tt.issue_id IN (
                                SELECT i.id FROM team_issue i
                                WHERE i.project_id IN (
                                    SELECT m.project_id FROM sys_project_member m
                                    WHERE m.user_id = ? AND m.role = 'LEAD' AND m.status = 'APPROVED'))
                     )
                    """;
        }
        int safeDays = Math.max(1, Math.min(days, 90));
        // 注意：不能用 String.formatted —— SQLite 的 strftime('%s',...) 里的 %s 会被当格式符吃掉
        String sql = """
                SELECT date(u.created_at, 'unixepoch', 'localtime') AS day,
                       COALESCE(SUM(u.in_tokens), 0) AS in_tokens,
                       COALESCE(SUM(u.out_tokens), 0) AS out_tokens,
                       COALESCE(SUM(u.duration_ms), 0) AS duration_ms,
                       COUNT(DISTINCT u.task_id) AS tasks
                FROM team_task_usage u JOIN team_task t ON t.id = u.task_id
                WHERE u.created_at >= strftime('%s','now') - ? * 86400
                """ + eligibleFilter + """
                 GROUP BY day ORDER BY day
                """;
        List<Map<String, Object>> rows = userId == null
                ? jdbc.queryForList(sql, safeDays)
                : jdbc.queryForList(sql, safeDays, ctx.username(), userId);
        return ApiResponse.success(rows);
    }

    private Map<String, Object> emptySummary() {
        return Map.of(
                "total", Map.of("in_tokens", 0, "out_tokens", 0, "duration_ms", 0, "tasks", 0),
                "byUser", List.of(),
                "byProject", List.of(),
                "byModel", List.of());
    }
}
