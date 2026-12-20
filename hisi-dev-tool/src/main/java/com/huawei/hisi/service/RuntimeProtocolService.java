package com.huawei.hisi.service;

import com.huawei.hisi.repository.RuntimeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;

/**
 * 运行时协议 v1（v7.0 M2.1）：状态机与常量照 design 2.1。
 * - 常量：心跳 15s / 判定离线 150s / 重连宽限 3h / 认领后 90s 内 start / dispatched 超 5 分钟判失败 / 任务令牌 24h
 * - claim 是取任务唯一途径；start 回传 dispatched_at 逐字校验（不匹配 409 放弃执行）
 * - complete 仅 running 有效；messages seq 递增不重
 */
@Slf4j
@Service
public class RuntimeProtocolService {

    public static final long HEARTBEAT_INTERVAL_MS = 15_000L;
    public static final long OFFLINE_THRESHOLD_MS = 150_000L;
    public static final long GRACE_MS = 3L * 3600 * 1000;
    public static final long CLAIM_LEASE_MS = 90_000L;
    public static final long DISPATCHED_FAIL_MS = 5L * 60 * 1000;
    public static final long TASK_TOKEN_TTL_MS = 24L * 3600 * 1000;
    /** 长期运行时令牌：30 天轮换（v7.0 M2.3）。 */
    public static final long RUNTIME_TOKEN_TTL_MS = 30L * 24 * 3600 * 1000;

    private final RuntimeRepository repository;
    private final JdbcTemplate jdbc;
    private final WakeupService wakeupService;
    private final SecureRandom secureRandom = new SecureRandom();

    public RuntimeProtocolService(RuntimeRepository repository, JdbcTemplate jdbc, WakeupService wakeupService) {
        this.repository = repository;
        this.jdbc = jdbc;
        this.wakeupService = wakeupService;
    }

    public record RegisterResult(Long runtimeId, String runtimeToken) {}

    public record ClaimResult(RuntimeRepository.TaskRow task, String taskToken) {}

    // ──────────────────────────── register / tokens ────────────────────────────

    public RegisterResult register(String owner, String name, String version) {
        return register(owner, name, version, "local");
    }

    /** v7.0 M5.7：远程环境注册为执行位置（协议复用本地运行时，location=remote）。 */
    public RegisterResult register(String owner, String name, String version, String location) {
        String token = randomToken();
        long expiresAt = System.currentTimeMillis() / 1000 + RUNTIME_TOKEN_TTL_MS / 1000;
        RuntimeRepository.RuntimeRow runtime = repository.createRuntime(owner, name, version,
                sha256(token), expiresAt, location);
        return new RegisterResult(runtime.id(), token);
    }

    /** 轮换长期令牌（30 天周期）：旧令牌立即失效。 */
    public String rotateRuntimeToken(Long runtimeId) {
        String token = randomToken();
        long expiresAt = System.currentTimeMillis() / 1000 + RUNTIME_TOKEN_TTL_MS / 1000;
        repository.rotateToken(runtimeId, sha256(token), expiresAt);
        return token;
    }

    public void revokeRuntimeToken(Long runtimeId) {
        repository.revokeToken(runtimeId);
    }

    public Optional<RuntimeRepository.RuntimeRow> authRuntime(String runtimeToken) {
        if (runtimeToken == null || runtimeToken.isBlank()) {
            return Optional.empty();
        }
        return repository.findRuntimeByTokenHash(sha256(runtimeToken));
    }

    // ──────────────────────────── heartbeat ────────────────────────────

    public boolean heartbeat(Long runtimeId) {
        if (repository.findRuntimeById(runtimeId).isEmpty()) {
            return false;
        }
        repository.heartbeat(runtimeId, System.currentTimeMillis() / 1000);
        return true;
    }

    // ──────────────────────────── claim / start ────────────────────────────

    /** claim：取最早 queued 任务（原子抢单），签发 24h 任务令牌。 */
    public Optional<ClaimResult> claim(Long runtimeId) {
        long now = System.currentTimeMillis();
        for (RuntimeRepository.TaskRow task : repository.listQueued()) {
            boolean won = repository.claim(task.id(), runtimeId, now / 1000,
                    (now + CLAIM_LEASE_MS) / 1000);
            if (won) {
                String token = randomToken();
                long tokenExpiresAt = System.currentTimeMillis() / 1000 + TASK_TOKEN_TTL_MS / 1000;
                jdbc.update("UPDATE team_task SET task_token_hash = ?, task_token_expires_at = ? WHERE id = ?",
                        sha256(token), tokenExpiresAt, task.id());
                RuntimeRepository.TaskRow fresh = repository.findTaskById(task.id()).orElseThrow();
                log.info("[Runtime] 任务认领 task={} runtime={}", task.id(), runtimeId);
                return Optional.of(new ClaimResult(fresh, token));
            }
        }
        return Optional.empty();
    }

    /** start：dispatched → running；dispatched_at 不一致 409（运行时 MUST 放弃执行）。 */
    public enum StartResult { OK, NOT_FOUND, CONFLICT }

    public StartResult start(Long taskId, long expectedDispatchedAt, Long runtimeId) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return StartResult.NOT_FOUND;
        }
        if (!RuntimeRepository.STATUS_DISPATCHED.equals(task.status())
                || task.dispatchedAt() == null || task.dispatchedAt() != expectedDispatchedAt) {
            return StartResult.CONFLICT;
        }
        long now = System.currentTimeMillis() / 1000;
        repository.start(taskId, expectedDispatchedAt, now);
        log.info("[Runtime] 任务启动 task={}", taskId);
        return StartResult.OK;
    }

    // ──────────────────────────── progress / messages ────────────────────────────

    public boolean progress(Long taskId, int progressPercent) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return false;
        }
        // 进度上报同心跳语义：刷新 last_heartbeat_at（离线判定依据）
        repository.heartbeatTask(taskId, System.currentTimeMillis() / 1000);
        return true;
    }

    /** 转录预览截断阈值（v7.0 M2.4）：tool_result 超 8k 字符存预览 + 全量可选。 */
    public static final int TOOL_RESULT_PREVIEW_CHARS = 8000;

    /** messages：seq 递增不重（重复 seq 忽略）；tool_result 超阈值截断（全量进 content_full）。 */
    public boolean messages(Long taskId, int seq, String type, String content, boolean truncated) {
        if (repository.findTaskById(taskId).isEmpty()) {
            return false;
        }
        String preview = content == null ? "" : content;
        String full = null;
        boolean isTruncated = truncated;
        if ("tool_result".equals(type) && preview.length() > TOOL_RESULT_PREVIEW_CHARS) {
            full = preview;
            preview = preview.substring(0, TOOL_RESULT_PREVIEW_CHARS);
            isTruncated = true;
        }
        repository.appendMessage(taskId, seq, type, preview, isTruncated, full);
        return true;
    }

    // ──────────────────────────── complete / fail / cancel ────────────────────────────

    /** complete 仅 running 有效（幂等：5xx 重试安全）。 */
    public boolean complete(Long taskId, String model, Integer inTokens, Integer outTokens, Integer durationMs) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null || !RuntimeRepository.STATUS_RUNNING.equals(task.status())) {
            return false;
        }
        repository.setStatus(taskId, RuntimeRepository.STATUS_SUCCEEDED, null);
        if (model != null || inTokens != null || outTokens != null || durationMs != null) {
            repository.recordUsage(taskId, model, inTokens, outTokens, durationMs);
        }
        // v7.0 M2.5：运行结束 → run_done 唤醒规则
        wakeupService.onRunDone(task.issueId());
        log.info("[Runtime] 任务成功 task={}", taskId);
        return true;
    }

    /**
     * 链停在人工门（最终轮 #9）：这一轮运行结束、等决策人回复。用量照记（这一段真实花掉的 token），
     * 任务状态是「等待决策」而不是成功；run_done 照旧触发（与改动前一致：以前这一步就是按 run 结束处理的）。
     * 结论由决策落下时补上（{@link RuntimeGateService}）。
     */
    public boolean waitDecision(Long taskId, String model, Integer inTokens, Integer outTokens, Integer durationMs) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null || !RuntimeRepository.STATUS_RUNNING.equals(task.status())) {
            return false;
        }
        repository.setStatus(taskId, RuntimeRepository.STATUS_WAITING_DECISION, null);
        if (model != null || inTokens != null || outTokens != null || durationMs != null) {
            repository.recordUsage(taskId, model, inTokens, outTokens, durationMs);
        }
        if (wakeupService != null) {
            wakeupService.onRunDone(task.issueId());
        }
        log.info("[Runtime] 任务停在人工门等待决策 task={}", taskId);
        return true;
    }

    public boolean fail(Long taskId, String reason) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return false;
        }
        if (RuntimeRepository.STATUS_SUCCEEDED.equals(task.status())) {
            return false; // 终态不可回退
        }
        repository.setStatus(taskId, RuntimeRepository.STATUS_FAILED, reason);
        log.info("[Runtime] 任务失败 task={} reason={}", taskId, reason);
        return true;
    }

    /** 授权者取消：置取消请求位，运行时 ≤5s status 轮询发现并终止本地进程。 */
    public boolean requestCancel(Long taskId) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null || RuntimeRepository.STATUS_SUCCEEDED.equals(task.status())
                || RuntimeRepository.STATUS_FAILED.equals(task.status())) {
            return false;
        }
        repository.requestCancel(taskId);
        return true;
    }

    /** 运行时回 cancel-ack：状态落 cancelled。 */
    public boolean cancelAck(Long taskId) {
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return false;
        }
        repository.setStatus(taskId, RuntimeRepository.STATUS_CANCELLED, null);
        return true;
    }

    // ──────────────────────────── query / admin ────────────────────────────

    public Optional<RuntimeRepository.TaskRow> status(Long taskId) {
        return repository.findTaskById(taskId);
    }

    public RuntimeRepository.TaskRow createTask(Long agentId, Long issueId, Long priorTaskId) {
        return repository.createTask(agentId, issueId, priorTaskId);
    }

    // ──────────────────────────── utils ────────────────────────────

    public static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
