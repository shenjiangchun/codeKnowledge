package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 计划账（2026-12-22，Piora 内核借鉴 E1/E2）：模型经计划工具（plan_submit/update_steps/update_goal）提交的
 * 计划落成「版本化 Markdown 文档 + 审批单」——可审、可改、可回溯，而不是散在转录里。审批结论与验收
 * 标准（steps / goal）都存在账里，交付审查与返工时引用。
 *
 * <p>如实说明：本实现是「记录 + 审批账」，不打断运行（子进程模型没有 steer，做不到 Piora 的
 * planning → awaiting_approval → 执行 状态机；打断式计划审批需要 SDK 进程内嵌入）。
 */
@Slf4j
@Component
public class PlanStore {

    private static final Pattern SAFE_SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final JdbcTemplate jdbc;
    private final PiAgentInstaller installer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public PlanStore(JdbcTemplate jdbc, PiAgentInstaller installer) {
        this.jdbc = jdbc;
        this.installer = installer;
    }

    /** 提交一份计划：版本 +1，写版本化 PLAN.md 并落一张待审单。返回 {version, status}。 */
    public Map<String, Object> submit(String sessionId, String flow, String markdown) {
        int version = nextVersion(sessionId);
        Path file = planFile(sessionId, version);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, markdown == null ? "" : markdown, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("[PlanStore] 计划文件写入失败: {}", e.getMessage());
        }
        jdbc.update("INSERT INTO agent_plan (session_id, flow, version, plan_md, status) VALUES (?,?,?,?,'pending')",
                sessionId, flow, version, markdown == null ? "" : markdown);
        return Map.of("version", version, "status", "pending",
                "note", "已记录为计划 v" + version + "，等待审批。本工具只记录不授权实施，也不会打断当前运行——"
                        + "审批结论供交付审查与返工参考（打断式计划审批需要 steer，子进程模型没有）。");
    }

    /** 把步骤清单（JSON 字符串）附到最近一份计划上。 */
    public boolean updateSteps(String sessionId, String stepsJson) {
        return attachLatest(sessionId, stepsJson, null);
    }

    /** 把验收标准（JSON 字符串，每项应带 evidence 字段）附到最近一份计划上。 */
    public boolean updateGoal(String sessionId, String goalJson) {
        return attachLatest(sessionId, null, goalJson);
    }

    private boolean attachLatest(String sessionId, String stepsJson, String goalJson) {
        Integer latest = latestId(sessionId);
        if (latest == null) {
            return false;
        }
        if (stepsJson != null) {
            jdbc.update("UPDATE agent_plan SET steps_json=? WHERE id=?", stepsJson, latest);
        }
        if (goalJson != null) {
            jdbc.update("UPDATE agent_plan SET goal_json=? WHERE id=?", goalJson, latest);
        }
        return true;
    }

    /** 待审计划（管理员界面用）。 */
    public List<Map<String, Object>> pending(int limit) {
        return jdbc.queryForList("SELECT id, session_id, flow, version, plan_md, steps_json, goal_json, created_at "
                + "FROM agent_plan WHERE status='pending' ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 100)));
    }

    /** 批准/驳回（驳回必须带理由）。 */
    public boolean decide(long id, boolean approve, String reason) {
        return jdbc.update("UPDATE agent_plan SET status=?, reject_reason=? WHERE id=? AND status='pending'",
                approve ? "approved" : "rejected", approve ? "" : (reason == null ? "" : reason), id) > 0;
    }

    /** 某会话的最新已批准计划全文（返工/续跑时引用）。 */
    public String latestApproved(String sessionId) {
        List<String> rows = jdbc.queryForList(
                "SELECT plan_md FROM agent_plan WHERE session_id=? AND status='approved' ORDER BY version DESC LIMIT 1",
                String.class, sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int nextVersion(String sessionId) {
        Integer max = jdbc.queryForObject("SELECT COALESCE(MAX(version),0) FROM agent_plan WHERE session_id=?",
                Integer.class, sessionId);
        return (max == null ? 0 : max) + 1;
    }

    private Integer latestId(String sessionId) {
        List<Integer> rows = jdbc.queryForList(
                "SELECT id FROM agent_plan WHERE session_id=? ORDER BY version DESC LIMIT 1", Integer.class, sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 会话目录下计划文件的位置；会话 ID 形态不过关（不该发生）时退回内存账（不写文件）。 */
    private Path planFile(String sessionId, int version) {
        if (!SAFE_SESSION.matcher(sessionId).matches()) {
            return installer.agentDir().resolve("plans").resolve("unknown-v" + version + ".md");
        }
        return installer.agentDir().resolve("plans").resolve(sessionId + "-v" + version + ".md");
    }
}
