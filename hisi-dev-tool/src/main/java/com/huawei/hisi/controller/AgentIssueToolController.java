package com.huawei.hisi.controller;

import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.AgentIssueToolService;
import com.huawei.hisi.service.RuntimeProtocolService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Optional;

/**
 * agent 的 issue 工具端点（v7.0 M2.8）：/api/v1/runtime/tools/**。
 * 鉴权 = 任务令牌（X-Task-Token + 任务 id 路径参数，24h 过期强校验），无用户 JWT。
 * 工具：issue_get / issue_comment / issue_set_status / issue_wakeup / run_log。
 * 权限：运行只能操作自己绑定的 issue（越权 403），与 design 2.3 一致。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/runtime/tools")
@RequiredArgsConstructor
public class AgentIssueToolController {

    private static final String PROTOCOL_VERSION = "1";
    private static final String HDR_TASK_TOKEN = "X-Task-Token";

    private final AgentIssueToolService toolService;
    private final RuntimeRepository repository;
    private final RuntimeProtocolService protocolService;

    private boolean versionOk(HttpServletRequest request) {
        return PROTOCOL_VERSION.equals(request.getHeader("protocol-version"))
                || PROTOCOL_VERSION.equals(request.getHeader("X-Protocol-Version"));
    }

    /** 任务令牌校验（与 RuntimeProtocolController 同一语义：哈希绑定 + 24h 过期）。 */
    private Optional<RuntimeRepository.TaskRow> taskOf(HttpServletRequest request, Long taskId) {
        String token = request.getHeader(HDR_TASK_TOKEN);
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        RuntimeRepository.TaskRow task = repository.findTaskById(taskId).orElse(null);
        if (task == null || !RuntimeProtocolService.sha256(token).equals(repository.taskTokenHash(taskId))) {
            return Optional.empty();
        }
        Long expiresAt = repository.taskTokenExpiresAt(taskId);
        if (expiresAt == null || expiresAt < System.currentTimeMillis() / 1000) {
            return Optional.empty();
        }
        return Optional.of(task);
    }

    private Map<String, Object> ok(Object data) {
        return Map.of("code", 200, "message", "ok", "data", data == null ? Map.of() : data);
    }

    private Map<String, Object> error(int code, String message) {
        return Map.of("code", code, "message", message, "data", Map.of());
    }

    private Map<String, Object> outcome(AgentIssueToolService.ToolOutcome outcome) {
        return switch (outcome.result()) {
            case OK -> ok(outcome.data());
            case ACCESS_DENIED -> error(403, outcome.message());
            case NOT_FOUND -> error(404, outcome.message());
            case BAD_REQUEST -> error(400, outcome.message());
        };
    }

    @PostMapping("/{taskId}/issue_get")
    public Map<String, Object> issueGet(HttpServletRequest request, @PathVariable Long taskId,
                                        @RequestBody(required = false) Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = taskOf(request, taskId);
        if (task.isEmpty()) {
            return error(401, "任务令牌无效或已过期");
        }
        Long target = toLong(body == null ? null : body.get("issueId"));
        return outcome(toolService.issueGet(task.get(), target));
    }

    @PostMapping("/{taskId}/issue_comment")
    public Map<String, Object> issueComment(HttpServletRequest request, @PathVariable Long taskId,
                                            @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = taskOf(request, taskId);
        if (task.isEmpty()) {
            return error(401, "任务令牌无效或已过期");
        }
        return outcome(toolService.issueComment(task.get(),
                body == null ? null : (body.get("body") == null ? null : String.valueOf(body.get("body")))));
    }

    @PostMapping("/{taskId}/issue_set_status")
    public Map<String, Object> issueSetStatus(HttpServletRequest request, @PathVariable Long taskId,
                                              @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = taskOf(request, taskId);
        if (task.isEmpty()) {
            return error(401, "任务令牌无效或已过期");
        }
        return outcome(toolService.issueSetStatus(task.get(),
                body == null ? null : (body.get("status") == null ? null : String.valueOf(body.get("status")))));
    }

    @PostMapping("/{taskId}/issue_wakeup")
    public Map<String, Object> issueWakeup(HttpServletRequest request, @PathVariable Long taskId,
                                           @RequestBody Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = taskOf(request, taskId);
        if (task.isEmpty()) {
            return error(401, "任务令牌无效或已过期");
        }
        return outcome(toolService.issueWakeup(task.get(),
                body == null ? null : (body.get("kind") == null ? null : String.valueOf(body.get("kind"))),
                body == null ? null : (body.get("condition") == null ? null : String.valueOf(body.get("condition"))),
                body == null ? null : toLong(body.get("agentId"))));
    }

    @PostMapping("/{taskId}/run_log")
    public Map<String, Object> runLog(HttpServletRequest request, @PathVariable Long taskId) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = taskOf(request, taskId);
        if (task.isEmpty()) {
            return error(401, "任务令牌无效或已过期");
        }
        return outcome(toolService.runLog(task.get()));
    }

    @PostMapping("/{taskId}/evidence")
    public Map<String, Object> evidence(HttpServletRequest request, @PathVariable Long taskId,
                                        @RequestBody(required = false) Map<String, Object> body) {
        if (!versionOk(request)) {
            return error(400, "protocol-version 必须为 1");
        }
        Optional<RuntimeRepository.TaskRow> task = taskOf(request, taskId);
        if (task.isEmpty()) {
            return error(401, "任务令牌无效或已过期");
        }
        Long target = toLong(body == null ? null : body.get("issueId"));
        return outcome(toolService.evidence(task.get(), target));
    }

    private Long toLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && s.matches("\\d+")) {
            return Long.parseLong(s);
        }
        return null;
    }
}
