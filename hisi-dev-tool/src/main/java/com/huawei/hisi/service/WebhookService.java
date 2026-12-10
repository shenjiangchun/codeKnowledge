package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.WebhookRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CodeHub MR webhook（v7.0 M2.6）：签名校验 + 幂等 + 状态联动。
 * - MR 创建（opened）→ issue 置 in_review；MR 合并（merged）→ issue 置 done（技术债清零）
 * - 签名不符/重复投递 → 丢弃并记日志；MR 标题 #N 联动项目内 issue
 * - 合并事件同时触发 issue 的 mr_ci 唤醒规则（须在 done 关闭规则之前）
 * 真机联调待内网资源；本地以模拟件 E2E（GitLab 兼容 webhook 报文）。
 */
@Slf4j
@Service
public class WebhookService {

    public static final String EVENT_MERGE_REQUEST = "Merge Request Hook";
    public static final String SIGNATURE_HEADER = "X-Hub-Signature-256";
    public static final String EVENT_HEADER = "X-GitLab-Event";
    public static final String UUID_HEADER = "X-GitLab-Event-UUID";

    private static final Pattern ISSUE_REF = Pattern.compile("#(\\d+)");

    private final WebhookRepository webhookRepository;
    private final IssueRepository issueRepository;
    private final WakeupService wakeupService;
    private final NotificationService notificationService;
    private final ObjectMapper objectMapper;

    public WebhookService(WebhookRepository webhookRepository, IssueRepository issueRepository,
                          WakeupService wakeupService, NotificationService notificationService,
                          ObjectMapper objectMapper) {
        this.webhookRepository = webhookRepository;
        this.issueRepository = issueRepository;
        this.wakeupService = wakeupService;
        this.notificationService = notificationService;
        this.objectMapper = objectMapper;
    }

    public enum Result { OK, NO_WEBHOOK, SIGNATURE_MISMATCH, UNSUPPORTED_EVENT, DUPLICATE, NO_ISSUE, NO_STATE_CHANGE }

    public record Outcome(Result result, Long issueId, String detail) {}

    /** HMAC-SHA256 十六进制 + 常量时间比较（X-Hub-Signature-256: sha256=<hex>）。 */
    public static boolean verify(String secret, byte[] body, String signatureHeader) {
        if (secret == null || body == null || signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = HexFormat.of().parseHex(signatureHeader.substring("sha256=".length()));
            return MessageDigest.isEqual(expected, mac.doFinal(body));
        } catch (Exception e) {
            return false;
        }
    }

    public static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 处理一次 CodeHub webhook 投递（body 为原始字节，用于签名校验）。
     * 流程：定位项目 webhook 配置 → 校验签名 → 事件类型 → 幂等去重 → MR 标题 #N 联动 issue → 状态推进。
     */
    public Outcome process(String projectId, String eventType, String eventUuid, String signatureHeader,
                           byte[] body) {
        Optional<WebhookRepository.Webhook> webhook = webhookRepository.findActiveByProject(projectId);
        if (webhook.isEmpty()) {
            return new Outcome(Result.NO_WEBHOOK, null, "项目未配置 webhook");
        }
        if (!verify(webhook.get().secret(), body, signatureHeader)) {
            log.warn("[Webhook] 签名校验失败 project={}", projectId);
            return new Outcome(Result.SIGNATURE_MISMATCH, null, "签名不符，事件丢弃");
        }
        if (!EVENT_MERGE_REQUEST.equals(eventType)) {
            return new Outcome(Result.UNSUPPORTED_EVENT, null, "仅支持 Merge Request Hook");
        }
        String uuid = eventUuid == null || eventUuid.isBlank() ? sha256(new String(body, StandardCharsets.UTF_8)) : eventUuid;
        JsonNode payload;
        try {
            payload = objectMapper.readTree(body);
        } catch (Exception e) {
            return new Outcome(Result.NO_ISSUE, null, "报文不是合法 JSON");
        }
        String title = payload.path("object_attributes").path("title").asText("");
        String branch = payload.path("object_attributes").path("source_branch").asText("");
        String state = payload.path("object_attributes").path("state").asText("");
        Integer identifier = parseIdentifier(title, branch);
        if (identifier == null) {
            return new Outcome(Result.NO_ISSUE, null, "MR 标题/源分支未引用 #N");
        }
        Optional<TeamIssue> issue = issueRepository.findByProjectAndIdentifier(projectId, identifier);
        if (issue.isEmpty()) {
            return new Outcome(Result.NO_ISSUE, identifier == null ? null : identifier.longValue(),
                    "issue #" + identifier + " 不存在");
        }
        String targetStatus = "opened".equals(state) ? "in_review" : "merged".equals(state) ? "done" : null;
        if (targetStatus == null) {
            return new Outcome(Result.NO_STATE_CHANGE, issue.get().id(), "state=" + state + " 不推进状态");
        }
        // 幂等：重复投递丢弃，不产生错误状态变更
        if (!webhookRepository.recordDelivery(webhook.get().id(), uuid, state, issue.get().id())) {
            log.info("[Webhook] 重复投递忽略 webhook={} uuid={}", webhook.get().id(), uuid);
            return new Outcome(Result.DUPLICATE, issue.get().id(), "重复投递幂等丢弃");
        }
        // 合并事件先触发 mr_ci 唤醒（done 关闭规则之前）
        if ("merged".equals(state)) {
            wakeupService.onMrMerged(issue.get().id());
        }
        boolean ok = issueRepository.setStatus(issue.get().id(), issue.get().revision(), targetStatus);
        if (!ok) {
            log.warn("[Webhook] 状态推进冲突 issue={}（revision 不符，跳过）", issue.get().id());
            return new Outcome(Result.NO_STATE_CHANGE, issue.get().id(), "revision 冲突，未推进");
        }
        issueRepository.recordEvent(issue.get().id(), null, "webhook", issue.get().status(), targetStatus);
        wakeupService.onStatusChanged(issue.get().id(), targetStatus);
        // MR 创建 → in_review：通知项目负责人与管理员评审（MR_PENDING，M1.8 四类事件之一）
        if ("opened".equals(state)) {
            notificationService.notifyDecisionMakers(issue.get().projectId(), NotificationService.TYPE_MR_PENDING,
                    issue.get().id(), null, "MR 已创建：issue #" + identifier + "「" + issue.get().title() + "」待评审");
        }
        log.info("[Webhook] MR {} → issue={} 置 {}（#{}）", state, issue.get().id(), targetStatus, identifier);
        return new Outcome(Result.OK, issue.get().id(), "MR " + state + " → " + targetStatus);
    }

    /** 标题优先，其次源分支：提取第一个 #N。 */
    private Integer parseIdentifier(String title, String branch) {
        Matcher m = ISSUE_REF.matcher(title);
        if (!m.find()) {
            m = ISSUE_REF.matcher(branch);
            if (!m.find()) {
                return null;
            }
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
