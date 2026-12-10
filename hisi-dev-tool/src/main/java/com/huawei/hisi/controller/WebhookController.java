package com.huawei.hisi.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.WebhookRepository;
import com.huawei.hisi.service.WebhookService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * CodeHub MR webhook（v7.0 M2.6）。
 * - 入站：POST /api/team/webhook/codehub/{projectId} —— 无登录态，签名即身份（服务层校验）
 * - 配置：/api/team/projects/{projectId}/webhook —— 读登录可见（secret 不返回）；写仅管理员
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class WebhookController {

    private final WebhookService webhookService;
    private final WebhookRepository webhookRepository;

    /** 入站 webhook：读原始 body 字节做签名校验；HTTP 状态供外部系统重试语义。 */
    @PostMapping("/api/team/webhook/codehub/{projectId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> inbound(HttpServletRequest request,
                                                                    @PathVariable String projectId) {
        byte[] body;
        try {
            body = request.getInputStream().readAllBytes();
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(
                    ApiResponse.<Map<String, Object>>builder().code(400).message("报文读取失败").build());
        }
        WebhookService.Outcome outcome = webhookService.process(projectId,
                request.getHeader(WebhookService.EVENT_HEADER),
                request.getHeader(WebhookService.UUID_HEADER),
                request.getHeader(WebhookService.SIGNATURE_HEADER),
                body);
        HttpStatus status = switch (outcome.result()) {
            case NO_WEBHOOK -> HttpStatus.NOT_FOUND;
            case SIGNATURE_MISMATCH -> HttpStatus.FORBIDDEN;
            case UNSUPPORTED_EVENT -> HttpStatus.BAD_REQUEST;
            default -> HttpStatus.OK; // 幂等/无法联动也接受，避免外部系统无限重试
        };
        return ResponseEntity.status(status).body(ApiResponse.<Map<String, Object>>builder()
                .code(status.value())
                .message(outcome.detail())
                .data(Map.of("result", outcome.result().name(), "issueId", String.valueOf(outcome.issueId())))
                .build());
    }

    /** 配置读取：登录可见，secret 永不返回。 */
    @GetMapping("/api/team/projects/{projectId}/webhook")
    public ApiResponse<Map<String, Object>> config(@PathVariable String projectId) {
        return webhookRepository.findActiveByProject(projectId)
                .<ApiResponse<Map<String, Object>>>map(w -> ApiResponse.success(Map.of(
                        "id", String.valueOf(w.id()), "projectId", w.projectId(),
                        "events", w.events(), "active", w.active())))
                .orElseGet(() -> ApiResponse.<Map<String, Object>>builder().code(404).message("未配置 webhook").build());
    }

    /** 配置写入（仅管理员，AdminOnlyInterceptor 兜底）：已配置则轮换 secret。 */
    @PostMapping("/api/team/projects/{projectId}/webhook")
    public ApiResponse<Map<String, Object>> upsert(@PathVariable String projectId,
                                                   @RequestBody Map<String, Object> body) {
        String secret = body.get("secret") == null ? null : String.valueOf(body.get("secret"));
        if (secret == null || secret.length() < 8) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("secret 至少 8 位").build();
        }
        String events = body.get("events") == null ? "merge_request" : String.valueOf(body.get("events"));
        WebhookRepository.Webhook webhook = webhookRepository.findActiveByProject(projectId)
                .map(w -> {
                    webhookRepository.update(w.id(), secret, events, true);
                    return webhookRepository.findById(w.id()).orElse(w);
                })
                .orElseGet(() -> webhookRepository.create(projectId, secret, events));
        return ApiResponse.success(Map.of(
                "id", String.valueOf(webhook.id()), "projectId", webhook.projectId(),
                "events", webhook.events(), "active", webhook.active()));
    }

    /** 停用/删除（仅管理员）：停用 = 入站 404 不再联动。 */
    @DeleteMapping("/api/team/projects/{projectId}/webhook")
    public ApiResponse<Void> disable(@PathVariable String projectId) {
        boolean removed = webhookRepository.findActiveByProject(projectId)
                .map(w -> webhookRepository.update(w.id(), null, null, false)).orElse(false);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("未配置 webhook").build();
    }
}
