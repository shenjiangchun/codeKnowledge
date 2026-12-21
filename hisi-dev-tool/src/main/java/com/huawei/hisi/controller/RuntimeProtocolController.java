package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.RuntimeProtocolService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 运行时协议 v1（v7.0 M2.1）：/api/v1/runtime/*。
 * 鉴权：register 匿名（凭 owner 建号）；其余端点 X-Runtime-Token（运行时级）
 * 或 X-Task-Token（任务级，24h）；全部端点要求 protocol-version: 1。
 * 该路径整体豁免 AdminOnlyInterceptor（协议自带令牌鉴权，见 CorsConfig）。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/runtime")
@RequiredArgsConstructor
public class RuntimeProtocolController {

    private static final String PROTOCOL_VERSION = "1";
    private static final String HDR_RUNTIME_TOKEN = "X-Runtime-Token";
    private static final String HDR_TASK_TOKEN = "X-Task-Token";

    private final RuntimeProtocolService protocolService;
    private final RuntimeRepository repository;
    @Value("${hisi-runtime.version:7.0.0}")
    private String platformVersion;

    private boolean versionOk(HttpServletRequest request) {
        return PROTOCOL_VERSION.equals(request.getHeader("protocol-version"))
                || PROTOCOL_VERSION.equals(request.getHeader("X-Protocol-Version"));
    }

    private Optional<RuntimeRepository.RuntimeRow> runtimeOf(HttpServletRequest request) {
        return protocolService.authRuntime(request.getHeader(HDR_RUNTIME_TOKEN));
    }

    /** 任务令牌校验：哈希与任务绑定 + 24h 过期强校验（v7.0 M2.3）。 */
    private Optional<RuntimeRepository.TaskRow> taskOf(HttpServletRequest request, Long taskId) {
        String token = request.getHeader(HDR_TASK_TOKEN);
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null || !RuntimeProtocolService.sha256(token).equals(jdbcTaskTokenHash(taskId))) {
            return Optional.empty();
        }
        Long expiresAt = repository.taskTokenExpiresAt(taskId);
        if (expiresAt == null || expiresAt < System.currentTimeMillis() / 1000) {
            return Optional.empty();
        }
        return Optional.of(task);
    }

    private String jdbcTaskTokenHash(Long taskId) {
        // 令牌哈希单独查（TaskRow 不含该列，避免扩大投影面）
        return repository.taskTokenHash(taskId);
    }

    @PostMapping("/register")
    public Map<String, Object> register(HttpServletRequest request, @RequestBody Map<String, String> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        RuntimeProtocolService.RegisterResult result = protocolService.register(
                body.get("owner"), body.get("name"), body.get("version"),
                body.get("location") == null || body.get("location").isBlank()
                        ? "local" : body.get("location"));
        return ok(Map.of("runtimeId", String.valueOf(result.runtimeId()),
                "runtimeToken", result.runtimeToken(),
                "heartbeatIntervalMs", RuntimeProtocolService.HEARTBEAT_INTERVAL_MS,
                "platformVersion", platformVersion));
    }

    /** 版本检查（v7.0 M2.9）：运行时启动比较 platformVersion 决定是否提醒更新（托盘挂起待内网）。 */
    @GetMapping("/version")
    public Map<String, Object> version() {
        return ok(Map.of("platformVersion", platformVersion));
    }

    @PostMapping("/{runtimeId}/heartbeat")
    public Map<String, Object> heartbeat(HttpServletRequest request, @PathVariable Long runtimeId) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.RuntimeRow> runtime = runtimeOf(request);
        if (runtime.isEmpty() || !runtimeId.equals(runtime.get().id())) {
            return error(401, "运行时令牌无效");
        }
        protocolService.heartbeat(runtimeId);
        return ok(Map.of("status", "online"));
    }

    @PostMapping("/claim")
    public Map<String, Object> claim(HttpServletRequest request) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.RuntimeRow> runtime = runtimeOf(request);
        if (runtime.isEmpty()) {
            return error(401, "运行时令牌无效");
        }
        Optional<RuntimeProtocolService.ClaimResult> claimed = protocolService.claim(runtime.get().id());
        if (claimed.isEmpty()) {
            return ok(Map.of("task", Map.of()));
        }
        return ok(Map.of("task", Map.of(
                "taskId", String.valueOf(claimed.get().task().id()),
                "issueId", claimed.get().task().issueId() == null ? "" : String.valueOf(claimed.get().task().issueId()),
                "dispatchedAt", String.valueOf(claimed.get().task().dispatchedAt()),
                "taskToken", claimed.get().taskToken(),
                "taskTokenTtlMs", RuntimeProtocolService.TASK_TOKEN_TTL_MS)));
    }

    @PostMapping("/{taskId}/start")
    public Map<String, Object> start(HttpServletRequest request, @PathVariable Long taskId,
                                     @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        if (taskOf(request, taskId).isEmpty()) {
            return error(401, "任务令牌无效");
        }
        long dispatchedAt = Long.parseLong(String.valueOf(body.get("dispatchedAt")));
        RuntimeProtocolService.StartResult result = protocolService.start(taskId, dispatchedAt, null);
        return switch (result) {
            case OK -> ok(Map.of("status", "running"));
            case NOT_FOUND -> error(404, "任务不存在");
            case CONFLICT -> error(409, "dispatched_at 不一致或任务状态已变，放弃执行");
        };
    }

    @PostMapping("/{taskId}/progress")
    public Map<String, Object> progress(HttpServletRequest request, @PathVariable Long taskId,
                                        @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        if (taskOf(request, taskId).isEmpty()) {
            return error(401, "任务令牌无效");
        }
        protocolService.progress(taskId, ((Number) body.getOrDefault("progress", 0)).intValue());
        return ok(Map.of("accepted", true));
    }

    @PostMapping("/{taskId}/messages")
    public Map<String, Object> messages(HttpServletRequest request, @PathVariable Long taskId,
                                        @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        if (taskOf(request, taskId).isEmpty()) {
            return error(401, "任务令牌无效");
        }
        int seq = ((Number) body.getOrDefault("seq", 0)).intValue();
        String type = String.valueOf(body.getOrDefault("type", "text"));
        String content = String.valueOf(body.getOrDefault("content", ""));
        boolean truncated = Boolean.parseBoolean(String.valueOf(body.getOrDefault("outputTruncated", false)));
        protocolService.messages(taskId, seq, type, content, truncated);
        return ok(Map.of("accepted", true, "seq", seq));
    }

    @PostMapping("/{taskId}/complete")
    public Map<String, Object> complete(HttpServletRequest request, @PathVariable Long taskId,
                                        @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        if (taskOf(request, taskId).isEmpty()) {
            return error(401, "任务令牌无效");
        }
        boolean ok = protocolService.complete(taskId,
                body.get("model") == null ? null : String.valueOf(body.get("model")),
                body.get("inTokens") == null ? null : ((Number) body.get("inTokens")).intValue(),
                body.get("outTokens") == null ? null : ((Number) body.get("outTokens")).intValue(),
                body.get("durationMs") == null ? null : ((Number) body.get("durationMs")).intValue());
        return ok ? ok(Map.of("status", "succeeded")) : error(409, "complete 仅 running 有效");
    }

    @PostMapping("/{taskId}/fail")
    public Map<String, Object> fail(HttpServletRequest request, @PathVariable Long taskId,
                                    @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        if (taskOf(request, taskId).isEmpty()) {
            return error(401, "任务令牌无效");
        }
        boolean ok = protocolService.fail(taskId,
                body.get("reason") == null ? null : String.valueOf(body.get("reason")));
        return ok ? ok(Map.of("status", "failed")) : error(409, "任务不存在或已成功");
    }

    @PostMapping("/{taskId}/cancel-ack")
    public Map<String, Object> cancelAck(HttpServletRequest request, @PathVariable Long taskId) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        if (taskOf(request, taskId).isEmpty()) {
            return error(401, "任务令牌无效");
        }
        protocolService.cancelAck(taskId);
        return ok(Map.of("status", "cancelled"));
    }

    @GetMapping("/{taskId}/status")
    public Map<String, Object> status(HttpServletRequest request, @PathVariable Long taskId) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = repository.findTaskById(taskId);
        if (task.isEmpty()) {
            return error(404, "任务不存在");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", String.valueOf(task.get().id()));
        data.put("status", task.get().status());
        data.put("cancelRequested", task.get().cancelRequested());
        data.put("failureReason", task.get().failureReason() == null ? "" : task.get().failureReason());
        return ok(data);
    }

    /** 平台侧建任务（管理员，经用户 JWT 校验——本控制器整体豁免 ADMIN 拦截器，此处自检）。 */
    @PostMapping("/admin/tasks")
    public Map<String, Object> createTask(HttpServletRequest request, @RequestBody Map<String, Object> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return error(403, "仅管理员可建任务");
        }
        Long agentId = body.get("agentId") == null ? null : Long.parseLong(String.valueOf(body.get("agentId")));
        // 2026-12-21：智能体已经删了的，建出来的任务永远没人认领（平台运行时只认领有智能体的任务）——和定时任务建规则时一样拦住
        if (repository.agentWasDeleted(agentId)) {
            return error(400, "agent 不存在");
        }
        RuntimeRepository.TaskRow task = protocolService.createTask(
                agentId,
                body.get("issueId") == null ? null : Long.parseLong(String.valueOf(body.get("issueId"))),
                body.get("priorTaskId") == null ? null : Long.parseLong(String.valueOf(body.get("priorTaskId"))));
        return ok(Map.of("taskId", String.valueOf(task.id()), "status", task.status()));
    }

    private Map<String, Object> ok(Map<String, Object> data) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", 200);
        resp.put("data", data);
        return resp;
    }

    private Map<String, Object> error(int code, String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", code);
        resp.put("message", message);
        return resp;
    }
}
