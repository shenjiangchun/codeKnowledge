package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 工具门禁账本（2026-12-22，Piora 内核借鉴 P1）：护栏（pi 侧）在每次工具调用执行前打审计行、
 * 在 ask/review 模式拦下没有授权的写/执行类工具并打 pending-approval 行；这里落两张表：
 * {@code agent_tool_audit}（每次调用一条）与 {@code agent_tool_approval}（审批单）。
 * 批准按「工具 + 参数指纹」生效：同一工具换一组参数就是另一张审批单。
 *
 * <p>时序说明：审计行由 pi 侧 {@code tool_call} 钩子在执行前写到 stderr，后端收到即落库——
 * 跨进程所以做不到「落库完成后工具才执行」的硬保证（ask/review 模式下被拦的工具本来就是先审计后拦截）；
 * auto 模式里审计落库与工具执行在毫秒级窗口内并发，账本语义是「逐条记录」而非「同步闸门」。
 */
@Slf4j
@Component
public class ToolAuditService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ToolAuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 一条审计事件（tool_audit / tool_audit_result）。解析失败只记日志。 */
    public void handleAuditEvent(String type, Map<String, Object> payload, String flow, String sessionId) {
        try {
            String tool = str(payload.get("tool"));
            if (tool == null) {
                return;
            }
            String fp = str(payload.get("fp"));
            String session = payload.get("s") instanceof String s && !s.isBlank() ? s : sessionId;
            boolean result = "tool_audit_result".equals(type);
            boolean error = result && payload.get("err") instanceof Number n && n.intValue() != 0;
            jdbc.update("INSERT INTO agent_tool_audit (session_id, flow, tool, fingerprint, phase, error) VALUES (?,?,?,?,?,?)",
                    session, flow, tool, fp == null ? "" : fp, result ? "result" : "call", error ? 1 : 0);
        } catch (Exception e) {
            log.warn("[ToolAudit] 审计落库失败: {}", e.getMessage());
        }
    }

    /** ask/review 模式被拦的调用：建一张待批审批单（同会话同工具同指纹只建一次）。 */
    public void handlePendingApproval(Map<String, Object> payload, String sessionId) {
        try {
            String tool = str(payload.get("tool"));
            String fp = str(payload.get("fp"));
            if (tool == null || fp == null) {
                return;
            }
            String session = payload.get("s") instanceof String s && !s.isBlank() ? s : sessionId;
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_tool_approval WHERE session_id=? AND tool=? AND fingerprint=? AND status='pending'",
                    Integer.class, session, tool, fp);
            if (count == null || count == 0) {
                jdbc.update("INSERT INTO agent_tool_approval (session_id, tool, fingerprint, status) VALUES (?,?,?,'pending')",
                        session, tool, fp);
            }
        } catch (Exception e) {
            log.warn("[ToolAudit] 审批单建单失败: {}", e.getMessage());
        }
    }

    /** 本会话已批准的（工具, 指纹）清单 → 写进批准文件，下次启动 pi 时护栏按它放行。 */
    public void writeApprovalsFile(Path sessionDir, String sessionId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT tool, fingerprint FROM agent_tool_approval WHERE session_id=? AND status='approved'", sessionId);
            List<Map<String, Object>> approved = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                approved.add(Map.of("tool", str(row.get("tool")), "fingerprint", str(row.get("fingerprint"))));
            }
            Files.createDirectories(sessionDir);
            Files.writeString(sessionDir.resolve("approvals.json"),
                    objectMapper.writeValueAsString(Map.of("approved", approved)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("[ToolAudit] 批准文件写入失败（门禁按无批准处理）: {}", e.getMessage());
        }
    }

    /** 待批审批单（管理员界面用）。 */
    public List<Map<String, Object>> pendingApprovals(int limit) {
        return jdbc.queryForList("SELECT id, session_id, tool, fingerprint, created_at FROM agent_tool_approval "
                + "WHERE status='pending' ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 200)));
    }

    /**
     * 导入一个会话的文件改动账（护栏写的 file-changes.jsonl）：按行解析，前后行数差算增删。
     * 文件可能很大，只取行数不做全量 diff；导入后删除账本文件（一次会话只导一次）。
     */
    public int importFileChanges(Path sessionDir, String sessionId, String flow) {
        Path ledger = sessionDir == null ? null : sessionDir.resolve("file-changes.jsonl");
        if (ledger == null || !Files.isRegularFile(ledger)) {
            return 0;
        }
        int imported = 0;
        try {
            for (String line : Files.readAllLines(ledger, StandardCharsets.UTF_8)) {
                try {
                    Map<?, ?> entry = objectMapper.readValue(line, Map.class);
                    String path = str(entry.get("path"));
                    if (path == null || path.isBlank()) {
                        continue;
                    }
                    String before = str(entry.get("before"));
                    String after = str(entry.get("after"));
                    long added = after == null ? 0 : after.lines().count() - (before == null ? 0 : before.lines().count());
                    long removed = before == null ? 0 : before.lines().count() - (after == null ? 0 : after.lines().count());
                    jdbc.update("INSERT INTO agent_file_change (session_id, flow, path, before, after, added, removed) VALUES (?,?,?,?,?,?,?)",
                            sessionId, flow, path, before, after,
                            Math.max(0, Math.min(added, 100_000)), Math.max(0, Math.min(removed, 100_000)));
                    imported++;
                } catch (Exception e) {
                    log.warn("[ToolAudit] 文件改动行解析失败: {}", e.getMessage());
                }
            }
            Files.deleteIfExists(ledger);
        } catch (Exception e) {
            log.warn("[ToolAudit] 文件改动账导入失败: {}", e.getMessage());
        }
        return imported;
    }

    /** 某次修复运行的改动汇总（开发阶段的会话 id 前缀是 wb-dev-<runId>-）。 */
    public List<Map<String, Object>> fileChangesForRun(long runId, int limit) {
        return jdbc.queryForList("SELECT id, session_id, path, added, removed, created_at FROM agent_file_change "
                + "WHERE session_id LIKE ? ORDER BY id DESC LIMIT " + Math.max(1, Math.min(limit, 500)),
                "wb-dev-" + runId + "-%");
    }

    /** 批准/驳回一张审批单。 */
    public boolean decide(long id, boolean approve) {
        return jdbc.update("UPDATE agent_tool_approval SET status=? WHERE id=? AND status='pending'",
                approve ? "approved" : "denied", id) > 0;
    }

    /** 按（会话, 工具, 指纹）直接批准（独立审阅模型判「允许」时用）：已有 pending 就改状态，没有就插 approved。 */
    public void approveByFingerprint(String sessionId, String tool, String fingerprint) {
        try {
            int updated = jdbc.update("UPDATE agent_tool_approval SET status='approved' WHERE session_id=? AND tool=? AND fingerprint=?",
                    sessionId, tool, fingerprint);
            if (updated == 0) {
                jdbc.update("INSERT INTO agent_tool_approval (session_id, tool, fingerprint, status) VALUES (?,?,?,'approved')",
                        sessionId, tool, fingerprint);
            }
        } catch (Exception e) {
            log.warn("[ToolAudit] 自动批准落库失败: {}", e.getMessage());
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
