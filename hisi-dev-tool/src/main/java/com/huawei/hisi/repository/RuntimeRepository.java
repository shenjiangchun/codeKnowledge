package com.huawei.hisi.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/**
 * 运行时协议 v1 仓储（v7.0 M2.1）：team_runtime / team_task / team_task_message / team_task_usage。
 * 状态机：queued → dispatched → running → succeeded|failed|cancelled（waiting_local_directory 可选态）。
 */
@Repository
public class RuntimeRepository {

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_DISPATCHED = "dispatched";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_WAITING_LOCAL_DIR = "waiting_local_directory";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_CANCELLED = "cancelled";
    /**
     * 链停在人工门等决策人回复（最终轮 #9，2026-12-20）：这一轮运行已经结束，但事情没有结论——
     * 决策之后才给这个 run 定论（成功 + 决策说明）。以前直接记成「成功」，任务卡片上显示「成功」，
     * 而方案其实还在等人拍板。
     */
    public static final String STATUS_WAITING_DECISION = "waiting_decision";
    /** 任务转录里的决策说明消息：人工门的结论（已确认 / 已驳回 / 已追问）写在等决策的那个任务上。 */
    public static final String MESSAGE_DECISION = "decision";

    private final JdbcTemplate jdbc;

    public RuntimeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ──────────────────────────── runtime ────────────────────────────

    // 令牌哈希不进这一行（同 TaskRow 的做法）：RuntimeRow 会原样出现在管理接口的返回里，
    // 认证只按哈希查行，不需要把哈希读出来
    public record RuntimeRow(Long id, String owner, String name, String version,
                             String status, Long lastSeenAt, Long createdAt,
                             Long tokenExpiresAt, String location) {}

    private static final RowMapper<RuntimeRow> RUNTIME_MAPPER = (rs, n) ->
            new RuntimeRow(rs.getLong("id"), rs.getString("owner"), rs.getString("name"),
                    rs.getString("version"), rs.getString("status"),
                    rs.getLong("last_seen_at") == 0 ? null : rs.getLong("last_seen_at"),
                    rs.getLong("created_at"),
                    rs.getLong("token_expires_at") == 0 ? null : rs.getLong("token_expires_at"),
                    rs.getString("location"));

    public RuntimeRow createRuntime(String owner, String name, String version, String tokenHash, long tokenExpiresAt) {
        return createRuntime(owner, name, version, tokenHash, tokenExpiresAt, "local");
    }

    /** v7.0 M5.7：执行位置（local/remote/platform）。 */
    public RuntimeRow createRuntime(String owner, String name, String version, String tokenHash,
                                    long tokenExpiresAt, String location) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_runtime (owner, name, version, token_hash, status, last_seen_at, token_expires_at, location)
                    VALUES (?, ?, ?, ?, 'ONLINE', strftime('%s','now'), ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, owner);
            ps.setString(2, name);
            ps.setString(3, version);
            ps.setString(4, tokenHash);
            ps.setLong(5, tokenExpiresAt);
            ps.setString(6, location == null ? "local" : location);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findRuntimeById(id).orElseThrow();
    }

    public Optional<RuntimeRow> findRuntimeById(Long id) {
        return jdbc.query("SELECT * FROM team_runtime WHERE id = ?", RUNTIME_MAPPER, id).stream().findFirst();
    }

    /** 按名字找运行时（平台内置运行时复用同一行，避免重启后重复注册）。 */
    public Optional<RuntimeRow> findRuntimeByName(String name) {
        return jdbc.query("SELECT * FROM team_runtime WHERE name = ?", RUNTIME_MAPPER, name).stream().findFirst();
    }

    public Optional<RuntimeRow> findRuntimeByTokenHash(String tokenHash) {
        return jdbc.query("""
                SELECT * FROM team_runtime
                WHERE token_hash = ?
                  AND (token_expires_at IS NULL OR token_expires_at > strftime('%s','now'))
                """, RUNTIME_MAPPER, tokenHash).stream().findFirst();
    }

    /** 轮换运行时令牌（新哈希 + 30 天过期）。 */
    public void rotateToken(Long runtimeId, String newTokenHash, long expiresAt) {
        jdbc.update("UPDATE team_runtime SET token_hash = ?, token_expires_at = ? WHERE id = ?",
                newTokenHash, expiresAt, runtimeId);
    }

    /** 吊销：清令牌（所有请求 401，需管理员重新签发）。 */
    public void revokeToken(Long runtimeId) {
        jdbc.update("UPDATE team_runtime SET token_hash = NULL, token_expires_at = NULL WHERE id = ?", runtimeId);
    }

    public List<RuntimeRow> findAllRuntimes() {
        return jdbc.query("SELECT * FROM team_runtime ORDER BY id", RUNTIME_MAPPER);
    }

    public void heartbeat(Long runtimeId, long now) {
        jdbc.update("""
                UPDATE team_runtime SET last_seen_at = ?, status = 'ONLINE' WHERE id = ?
                """, now, runtimeId);
    }

    public List<RuntimeRow> listOfflineSince(long thresholdSeconds) {
        return jdbc.query("""
                SELECT * FROM team_runtime
                WHERE status = 'ONLINE'
                  AND (last_seen_at IS NULL OR last_seen_at < ?)
                """, RUNTIME_MAPPER, thresholdSeconds);
    }

    public void markOffline(Long runtimeId) {
        jdbc.update("UPDATE team_runtime SET status = 'OFFLINE' WHERE id = ?", runtimeId);
    }

    // ──────────────────────────── task ────────────────────────────

    public record TaskRow(Long id, Long agentId, Long runtimeId, Long issueId, String status,
                          Long dispatchedAt, Long leaseExpiresAt, Long startedAt, Long lastHeartbeatAt,
                          Long graceDeadlineAt, boolean cancelRequested, String failureReason,
                          Long priorTaskId, Long createdAt, Long updatedAt) {}

    private static final RowMapper<TaskRow> TASK_MAPPER = (rs, n) ->
            new TaskRow(rs.getLong("id"), rs.getLong("agent_id") == 0 ? null : rs.getLong("agent_id"),
                    rs.getLong("runtime_id") == 0 ? null : rs.getLong("runtime_id"),
                    rs.getLong("issue_id") == 0 ? null : rs.getLong("issue_id"),
                    rs.getString("status"),
                    rs.getLong("dispatched_at") == 0 ? null : rs.getLong("dispatched_at"),
                    rs.getLong("lease_expires_at") == 0 ? null : rs.getLong("lease_expires_at"),
                    rs.getLong("started_at") == 0 ? null : rs.getLong("started_at"),
                    rs.getLong("last_heartbeat_at") == 0 ? null : rs.getLong("last_heartbeat_at"),
                    rs.getLong("grace_deadline_at") == 0 ? null : rs.getLong("grace_deadline_at"),
                    rs.getInt("cancel_requested") != 0,
                    rs.getString("failure_reason"),
                    rs.getLong("prior_task_id") == 0 ? null : rs.getLong("prior_task_id"),
                    rs.getLong("created_at"), rs.getLong("updated_at"));

    public TaskRow createTask(Long agentId, Long issueId, Long priorTaskId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_task (agent_id, issue_id, prior_task_id)
                    VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            if (agentId == null) {
                ps.setNull(1, java.sql.Types.INTEGER);
            } else {
                ps.setLong(1, agentId);
            }
            if (issueId == null) {
                ps.setNull(2, java.sql.Types.INTEGER);
            } else {
                ps.setLong(2, issueId);
            }
            if (priorTaskId == null) {
                ps.setNull(3, java.sql.Types.INTEGER);
            } else {
                ps.setLong(3, priorTaskId);
            }
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findTaskById(id).orElseThrow();
    }

    public Optional<TaskRow> findTaskById(Long id) {
        return jdbc.query("SELECT * FROM team_task WHERE id = ?", TASK_MAPPER, id).stream().findFirst();
    }

    public List<TaskRow> listTasksByRuntime(Long runtimeId) {
        return jdbc.query("SELECT * FROM team_task WHERE runtime_id = ? ORDER BY id DESC", TASK_MAPPER, runtimeId);
    }

    public List<TaskRow> listQueued() {
        return jdbc.query("SELECT * FROM team_task WHERE status = 'queued' ORDER BY id", TASK_MAPPER);
    }

    /** 全部任务（会话页/管理用，按 id 倒序）。 */
    public List<TaskRow> listAllTasks() {
        return jdbc.query("SELECT * FROM team_task ORDER BY id DESC", TASK_MAPPER);
    }

    /** claim：仅 queued → dispatched 原子成功（claim 是取任务唯一途径）。 */
    public boolean claim(Long taskId, Long runtimeId, long dispatchedAt, long leaseExpiresAt) {
        int rows = jdbc.update("""
                UPDATE team_task
                SET runtime_id = ?, status = 'dispatched', dispatched_at = ?, lease_expires_at = ?,
                    updated_at = strftime('%s','now')
                WHERE id = ? AND status = 'queued'
                """, runtimeId, dispatchedAt, leaseExpiresAt, taskId);
        return rows > 0;
    }

    /** start：dispatched → running，dispatched_at 逐字校验（不匹配 409 语义）。 */
    public boolean start(Long taskId, long expectedDispatchedAt, long now) {
        int rows = jdbc.update("""
                UPDATE team_task
                SET status = 'running', started_at = ?, last_heartbeat_at = ?,
                    updated_at = strftime('%s','now')
                WHERE id = ? AND status = 'dispatched' AND dispatched_at = ?
                """, now, now, taskId, expectedDispatchedAt);
        return rows > 0;
    }

    public boolean setStatus(Long taskId, String status, String failureReason) {
        int rows = jdbc.update("""
                UPDATE team_task SET status = ?, failure_reason = ?, updated_at = strftime('%s','now')
                WHERE id = ?
                """, status, failureReason, taskId);
        return rows > 0;
    }

    public void heartbeatTask(Long taskId, long now) {
        jdbc.update("UPDATE team_task SET last_heartbeat_at = ? WHERE id = ?", now, taskId);
    }

    public void setGraceDeadline(Long taskId, long deadline) {
        jdbc.update("UPDATE team_task SET grace_deadline_at = ? WHERE id = ?", deadline, taskId);
    }

    public void requestCancel(Long taskId) {
        jdbc.update("UPDATE team_task SET cancel_requested = 1 WHERE id = ?", taskId);
    }

    /** 智能体已不存在、排队任务被自动取消时写进任务的原因（删除智能体时、启动兜底时都写它）。 */
    public static final String ORPHAN_TASK_REASON = "智能体已删除，这个任务不会开始，已自动取消";

    /** 这个智能体还在排队的任务直接取消（智能体被删除时调）：没有人会来认领它们了。返回取消的条数。 */
    public int cancelQueuedOfAgent(Long agentId, String reason) {
        return jdbc.update("""
                UPDATE team_task SET status = 'cancelled', failure_reason = ?, updated_at = strftime('%s','now')
                WHERE agent_id = ? AND status = 'queued'
                """, reason, agentId);
    }

    /** 从头就没绑智能体、排队任务被自动取消时写进任务的原因（启动兜底）。 */
    public static final String NO_AGENT_TASK_REASON = "这个任务没有绑定智能体，不会开始，已自动取消";

    /** 这个智能体曾经建过、现在已经被删除了（null = 从来没绑，不算「被删除」）。 */
    public boolean agentWasDeleted(Long agentId) {
        if (agentId == null) {
            return false;
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM team_agent WHERE id = ?", Integer.class, agentId);
        return count == null || count == 0;
    }

    /**
     * 还在排队、但没有智能体会来认领的任务直接取消（启动时兜底）。两种：
     * - 智能体已经不存在：智能体是在「删除时一并取消」上线之前删掉的；
     * - 从头就没绑智能体：平台运行时只认领有智能体的任务（HiSiPlatformWorker.tick 直接跳过），也没有哪里会事后补上——
     *   研究环境里 3 条这样的任务排了 5 天，卡片上写着「智能体已不存在…可以取消」等人来点（docs/23 §8.6）。
     * 只动排队中的；已被认领或在跑的有人管，不碰。返回取消的条数。
     */
    public int cancelQueuedNoAgentWillRun(String deletedAgentReason, String noAgentReason) {
        int deleted = jdbc.update("""
                UPDATE team_task SET status = 'cancelled', failure_reason = ?, updated_at = strftime('%s','now')
                WHERE status = 'queued' AND agent_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM team_agent a WHERE a.id = team_task.agent_id)
                """, deletedAgentReason);
        int unbound = jdbc.update("""
                UPDATE team_task SET status = 'cancelled', failure_reason = ?, updated_at = strftime('%s','now')
                WHERE status = 'queued' AND agent_id IS NULL
                """, noAgentReason);
        return deleted + unbound;
    }

    /** 租约到期重投：dispatched 且租约过期 → queued（清 runtime/时间戳）。 */
    public int redeliverExpiredLeases(long now) {
        return jdbc.update("""
                UPDATE team_task
                SET status = 'queued', runtime_id = NULL, dispatched_at = NULL,
                    lease_expires_at = NULL, updated_at = strftime('%s','now')
                WHERE status = 'dispatched' AND lease_expires_at IS NOT NULL AND lease_expires_at < ?
                """, now);
    }

    /** dispatched 超 5 分钟未启动判失败（外层兜底）。 */
    public int failStaleDispatched(long thresholdSeconds) {
        return jdbc.update("""
                UPDATE team_task
                SET status = 'failed', failure_reason = 'dispatched 超时未启动',
                    updated_at = strftime('%s','now')
                WHERE status = 'dispatched' AND dispatched_at IS NOT NULL AND dispatched_at < ?
                """, thresholdSeconds);
    }

    /** 离线运行中任务超过宽限期判失败（重连宽限 3h 内不失败）。 */
    public int failTasksPastGrace(long now) {
        return jdbc.update("""
                UPDATE team_task
                SET status = 'failed', failure_reason = '离线超过宽限期',
                    updated_at = strftime('%s','now')
                WHERE status = 'running' AND grace_deadline_at IS NOT NULL AND grace_deadline_at < ?
                """, now);
    }

    public List<TaskRow> listRunning() {
        return jdbc.query("SELECT * FROM team_task WHERE status = 'running'", TASK_MAPPER);
    }

    // ──────────────────────────── messages / usage ────────────────────────────

    public record MessageRow(Long id, Long taskId, int seq, String type, String content,
                             boolean outputTruncated, String contentFull, Long createdAt) {}

    /** seq 递增不重（唯一约束防重放）；tool_result 超 8k 时 content 存预览、content_full 存全量。 */
    public int appendMessage(Long taskId, int seq, String type, String content, boolean truncated,
                             String contentFull) {
        jdbc.update("""
                INSERT OR IGNORE INTO team_task_message (task_id, seq, type, content, output_truncated, content_full)
                VALUES (?, ?, ?, ?, ?, ?)
                """, taskId, seq, type, content, truncated ? 1 : 0, contentFull);
        return seq;
    }

    /**
     * 系统消息（2026-12-22，Piora 内核借鉴 P3）：定时任务/唤醒规则的触发说明，转录里看得见谁在什么时间建了这条任务。
     * 同任务同 dedupKey 只写一条——触发方重跑/崩溃恢复时对账「这次投递有没有发生过」就用它。
     */
    public void appendSystemMessage(Long taskId, String dedupKey, String content) {
        jdbc.update("""
                INSERT OR IGNORE INTO team_task_message (task_id, seq, type, content, output_truncated, content_full, dedup_key)
                VALUES (?, (SELECT COALESCE(MAX(seq), 0) + 1 FROM team_task_message WHERE task_id = ?),
                        'system', ?, 0, ?, ?)
                """, taskId, taskId, content, content, dedupKey);
    }

    public List<MessageRow> listMessages(Long taskId) {
        return jdbc.query("""
                SELECT id, task_id, seq, type, content, output_truncated, content_full, created_at
                FROM team_task_message WHERE task_id = ? ORDER BY seq
                """, (rs, n) -> new MessageRow(rs.getLong("id"), rs.getLong("task_id"), rs.getInt("seq"),
                rs.getString("type"), rs.getString("content"), rs.getInt("output_truncated") != 0,
                rs.getString("content_full"), rs.getLong("created_at")), taskId);
    }

    public void recordUsage(Long taskId, String model, Integer inTokens, Integer outTokens, Integer durationMs) {
        jdbc.update("""
                INSERT INTO team_task_usage (task_id, model, in_tokens, out_tokens, duration_ms)
                VALUES (?, ?, ?, ?, ?)
                """, taskId, model, inTokens, outTokens, durationMs);
    }

    /** 任务令牌哈希（独立列，避免扩大 TaskRow 投影面）。 */
    public String taskTokenHash(Long taskId) {
        List<String> rows = jdbc.query(
                "SELECT task_token_hash FROM team_task WHERE id = ?",
                (rs, n) -> rs.getString("task_token_hash"), taskId);
        return rows.stream().findFirst().orElse(null);
    }

    /** 任务令牌过期时间（v7.0 M2.3：24h 强校验）。 */
    public Long taskTokenExpiresAt(Long taskId) {
        List<Long> rows = jdbc.query(
                "SELECT task_token_expires_at FROM team_task WHERE id = ?",
                (rs, n) -> rs.getLong("task_token_expires_at") == 0 ? null : rs.getLong("task_token_expires_at"),
                taskId);
        return rows.stream().findFirst().orElse(null);
    }
}
