package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.WebhookRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CodeHub MR webhook（v7.0 M2.6）：签名校验 / 幂等 / opened→in_review / merged→done + mr_ci 唤醒。
 */
class WebhookServiceTest {

    private static final String SECRET = "webhook-secret-123";

    private JdbcTemplate jdbc;
    private WebhookRepository webhookRepository;
    private IssueRepository issueRepository;
    private WakeupService wakeupService;
    private NotificationService notificationService;
    private WebhookService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_webhook (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, secret TEXT NOT NULL,
                    events TEXT NOT NULL DEFAULT 'merge_request', active INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_webhook_delivery (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, webhook_id INTEGER NOT NULL,
                    event_uuid TEXT NOT NULL, kind TEXT, issue_id INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (webhook_id, event_uuid))
                """)) {
            jdbc.execute(ddl);
        }
        webhookRepository = new WebhookRepository(jdbc);
        issueRepository = mock(IssueRepository.class);
        wakeupService = mock(WakeupService.class);
        notificationService = mock(NotificationService.class);
        service = new WebhookService(webhookRepository, issueRepository, wakeupService,
                notificationService, new ObjectMapper());
    }

    private static byte[] payload(String title, String state) {
        return ("{\"object_attributes\":{\"title\":\"" + title + "\",\"source_branch\":\"fix/3\",\"state\":\"" + state + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String hmac(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    private TeamIssue issue(String status) {
        return new TeamIssue(42L, 3, "p1", "task", "修复 #3 NPE", null, status, "medium",
                null, null, "alice", null, null, null, null, null, 5, 1L, 1L, List.of());
    }

    @Test
    @DisplayName("签名校验：正确 HMAC 通过，篡改/错误 secret 拒绝")
    void signatureVerification() throws Exception {
        byte[] body = payload("修复 #3", "opened");
        assertTrue(WebhookService.verify(SECRET, body, hmac(SECRET, body)));
        assertFalse(WebhookService.verify(SECRET, body, hmac("wrong-secret", body)));
        assertFalse(WebhookService.verify(SECRET, body, "sha256=deadbeef"));
        assertFalse(WebhookService.verify(SECRET, body, null));
    }

    @Test
    @DisplayName("未配置/签名不符/非 MR 事件 → 丢弃")
    void drops() throws Exception {
        byte[] body = payload("修复 #3", "opened");
        assertEquals(WebhookService.Result.NO_WEBHOOK,
                service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u1", hmac(SECRET, body), body).result());

        webhookRepository.create("p1", SECRET, "merge_request");
        assertEquals(WebhookService.Result.SIGNATURE_MISMATCH,
                service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u1", "sha256=bad", body).result());
        assertEquals(WebhookService.Result.UNSUPPORTED_EVENT,
                service.process("p1", "Push Hook", "u2", hmac(SECRET, body), body).result());
        verify(issueRepository, never()).setStatus(any(), anyInt(), anyString());
    }

    @Test
    @DisplayName("MR 创建 → in_review；状态事件与时间线落库 + MR_PENDING 通知")
    void openedTransitions() throws Exception {
        webhookRepository.create("p1", SECRET, "merge_request");
        when(issueRepository.findByProjectAndIdentifier("p1", 3)).thenReturn(Optional.of(issue("todo")));
        when(issueRepository.setStatus(42L, 5, "in_review")).thenReturn(true);

        WebhookService.Outcome outcome = service.process("p1", WebhookService.EVENT_MERGE_REQUEST,
                "u1", hmac(SECRET, payload("修复 #3", "opened")), payload("修复 #3", "opened"));
        assertEquals(WebhookService.Result.OK, outcome.result());
        assertEquals(42L, outcome.issueId());
        verify(issueRepository).setStatus(42L, 5, "in_review");
        verify(wakeupService).onStatusChanged(42L, "in_review");
        verify(notificationService).notifyDecisionMakers(eq("p1"), eq(NotificationService.TYPE_MR_PENDING),
                eq(42L), any(), anyString());
    }

    @Test
    @DisplayName("MR 合并 → done + mr_ci 唤醒（在关闭规则之前）")
    void mergedTransitions() throws Exception {
        webhookRepository.create("p1", SECRET, "merge_request");
        when(issueRepository.findByProjectAndIdentifier("p1", 3)).thenReturn(Optional.of(issue("in_review")));
        when(issueRepository.setStatus(42L, 5, "done")).thenReturn(true);

        WebhookService.Outcome outcome = service.process("p1", WebhookService.EVENT_MERGE_REQUEST,
                "u1", hmac(SECRET, payload("修复 #3", "merged")), payload("修复 #3", "merged"));
        assertEquals(WebhookService.Result.OK, outcome.result());
        verify(wakeupService).onMrMerged(42L);
        verify(issueRepository).setStatus(42L, 5, "done");
        verify(wakeupService).onStatusChanged(42L, "done");
    }

    @Test
    @DisplayName("重复投递幂等：第二次丢弃且不推进状态")
    void duplicateIsDropped() throws Exception {
        webhookRepository.create("p1", SECRET, "merge_request");
        when(issueRepository.findByProjectAndIdentifier("p1", 3)).thenReturn(Optional.of(issue("todo")));
        when(issueRepository.setStatus(42L, 5, "in_review")).thenReturn(true);

        byte[] body = payload("修复 #3", "opened");
        String sig = hmac(SECRET, body);
        assertEquals(WebhookService.Result.OK, service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u1", sig, body).result());
        assertEquals(WebhookService.Result.DUPLICATE, service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u1", sig, body).result());
        verify(issueRepository, times(1)).setStatus(42L, 5, "in_review");
    }

    @Test
    @DisplayName("标题未引用 #N / issue 不存在 / 无关 state → 不推进")
    void noIssueOrState() throws Exception {
        webhookRepository.create("p1", SECRET, "merge_request");
        assertEquals(WebhookService.Result.NO_ISSUE,
                service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u1",
                        hmac(SECRET, payload("没有编号", "opened")), payload("没有编号", "opened")).result());
        when(issueRepository.findByProjectAndIdentifier("p1", 9)).thenReturn(Optional.empty());
        assertEquals(WebhookService.Result.NO_ISSUE,
                service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u2",
                        hmac(SECRET, payload("修复 #9", "opened")), payload("修复 #9", "opened")).result());
        when(issueRepository.findByProjectAndIdentifier("p1", 3)).thenReturn(Optional.of(issue("todo")));
        assertEquals(WebhookService.Result.NO_STATE_CHANGE,
                service.process("p1", WebhookService.EVENT_MERGE_REQUEST, "u3",
                        hmac(SECRET, payload("修复 #3", "reopened")), payload("修复 #3", "reopened")).result());
        verify(issueRepository, never()).setStatus(any(), anyInt(), anyString());
    }
}
