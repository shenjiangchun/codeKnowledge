package com.huawei.hisi.service;

import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.WakeupRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行时协议 v1 协议级测试（v7.0 M2.1）：真实内存 SQLite。
 * 覆盖：claim 唯一途径/start 逐字校验 409/租约重投/dispatched 超时判失败/
 * 离线宽限/complete 幂等/messages seq 不重/取消 ack。
 */
class RuntimeProtocolServiceTest {

    private JdbcTemplate jdbc;
    private RuntimeRepository repository;
    private RuntimeProtocolService service;
    private RuntimeSweeper sweeper;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_runtime (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT NOT NULL,
                    version TEXT, token_hash TEXT, status TEXT NOT NULL DEFAULT 'ONLINE',
                    last_seen_at INTEGER, token_expires_at INTEGER, location TEXT DEFAULT 'local',
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_task (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, agent_id INTEGER, runtime_id INTEGER,
                    issue_id INTEGER, status TEXT NOT NULL DEFAULT 'queued', task_token_hash TEXT, task_token_expires_at INTEGER,
                    dispatched_at INTEGER, lease_expires_at INTEGER, started_at INTEGER,
                    last_heartbeat_at INTEGER, grace_deadline_at INTEGER,
                    cancel_requested INTEGER DEFAULT 0, failure_reason TEXT, prior_task_id INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_task_message (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER NOT NULL, seq INTEGER NOT NULL,
                    type TEXT NOT NULL, content TEXT, output_truncated INTEGER DEFAULT 0, content_full TEXT, dedup_key TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (task_id, seq))
                """,
                """
                CREATE TABLE team_task_usage (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER NOT NULL, model TEXT,
                    in_tokens INTEGER, out_tokens INTEGER, duration_ms INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
                    instructions TEXT, model TEXT, skills TEXT, access TEXT NOT NULL DEFAULT 'OWNER',
                    runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_wakeup (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER NOT NULL, kind TEXT NOT NULL,
                    condition TEXT NOT NULL DEFAULT '{}', instruction TEXT, agent_id INTEGER,
                    active INTEGER NOT NULL DEFAULT 1, last_fired_at INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        repository = new RuntimeRepository(jdbc);
        WakeupService wakeupService = new WakeupService(new WakeupRepository(jdbc), repository,
                new AgentRepository(jdbc), new ObjectMapper());
        service = new RuntimeProtocolService(repository, jdbc, wakeupService);
        sweeper = new RuntimeSweeper(repository);
    }

    private RuntimeProtocolService.RegisterResult registerRuntime(String name) {
        return service.register("alice", name, "1.0");
    }

    @Test
    @DisplayName("claim 是取任务唯一途径：queued → dispatched + 任务令牌；start 逐字校验")
    void claimAndStartFlow() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");

        // 认领前无人能看到任务为「可取」以外状态
        assertEquals(RuntimeRepository.STATUS_QUEUED, task.status());

        Optional<RuntimeProtocolService.ClaimResult> claimed = service.claim(rt.runtimeId());
        assertTrue(claimed.isPresent());
        assertEquals(RuntimeRepository.STATUS_DISPATCHED, claimed.get().task().status());
        assertEquals(rt.runtimeId(), claimed.get().task().runtimeId());
        assertTrue(claimed.get().taskToken() != null);

        // start：dispatched_at 逐字一致 → running
        assertEquals(RuntimeProtocolService.StartResult.OK,
                service.start(task.id(), claimed.get().task().dispatchedAt(), rt.runtimeId()));
        assertEquals(RuntimeRepository.STATUS_RUNNING, repository.findTaskById(task.id()).orElseThrow().status());

        // 第二个运行时 claim 同一任务 → 拿不到（claim 唯一途径 + 已被取走）
        assertTrue(service.claim(registerRuntime("worker-2").runtimeId()).isEmpty());
    }

    @Test
    @DisplayName("start 的 dispatched_at 不一致 → 409 语义（CONFLICT），运行时放弃执行")
    void startWithMismatchedDispatchedAtConflicts() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        RuntimeProtocolService.ClaimResult claimed = service.claim(rt.runtimeId()).orElseThrow();

        assertEquals(RuntimeProtocolService.StartResult.CONFLICT,
                service.start(task.id(), claimed.task().dispatchedAt() + 1, rt.runtimeId()));
        assertEquals(RuntimeRepository.STATUS_DISPATCHED,
                repository.findTaskById(task.id()).orElseThrow().status());
    }

    @Test
    @DisplayName("租约到期（90s 未 start）重投 queued；dispatched 超 5 分钟判失败")
    void leaseRedeliveryAndDispatchedTimeout() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        service.claim(rt.runtimeId()).orElseThrow();

        // 租约到期
        jdbc.update("UPDATE team_task SET lease_expires_at = ? WHERE id = ?",
                System.currentTimeMillis() / 1000 - 1, task.id());
        sweeper.sweep();
        assertEquals(RuntimeRepository.STATUS_QUEUED, repository.findTaskById(task.id()).orElseThrow().status());

        // 再次认领后 dispatched 超 5 分钟
        RuntimeProtocolService.ClaimResult again = service.claim(rt.runtimeId()).orElseThrow();
        jdbc.update("UPDATE team_task SET dispatched_at = ? WHERE id = ?",
                System.currentTimeMillis() / 1000 - 301, task.id());
        sweeper.sweep();
        assertEquals(RuntimeRepository.STATUS_FAILED, repository.findTaskById(task.id()).orElseThrow().status());
        assertNotEquals(null, repository.findTaskById(task.id()).orElseThrow().failureReason());
    }

    @Test
    @DisplayName("离线 150s 判离线 + 3h 宽限内不失败；超宽限判失败")
    void offlineGraceWindow() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        service.claim(rt.runtimeId()).orElseThrow();
        service.start(task.id(), repository.findTaskById(task.id()).orElseThrow().dispatchedAt(), rt.runtimeId());

        // 离线：last_seen 150s 前
        jdbc.update("UPDATE team_runtime SET last_seen_at = ? WHERE id = ?",
                System.currentTimeMillis() / 1000 - 151, rt.runtimeId());
        sweeper.sweep();
        assertEquals("OFFLINE", repository.findRuntimeById(rt.runtimeId()).orElseThrow().status());
        assertEquals(RuntimeRepository.STATUS_RUNNING, repository.findTaskById(task.id()).orElseThrow().status(),
                "宽限期内不失败");
        assertTrue(repository.findTaskById(task.id()).orElseThrow().graceDeadlineAt() != null);

        // 宽限过期
        jdbc.update("UPDATE team_task SET grace_deadline_at = ? WHERE id = ?",
                System.currentTimeMillis() / 1000 - 1, task.id());
        sweeper.sweep();
        assertEquals(RuntimeRepository.STATUS_FAILED, repository.findTaskById(task.id()).orElseThrow().status());
    }

    @Test
    @DisplayName("complete 仅 running 有效（重试幂等）；messages seq 递增不重；取消 ack")
    void completeMessagesAndCancel() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        service.claim(rt.runtimeId()).orElseThrow();
        service.start(task.id(), repository.findTaskById(task.id()).orElseThrow().dispatchedAt(), rt.runtimeId());

        // messages seq 不重
        assertTrue(service.messages(task.id(), 1, "text", "第一段", false));
        assertTrue(service.messages(task.id(), 1, "text", "重复段", false));
        assertTrue(service.messages(task.id(), 2, "tool_use", "工具调用", false));
        assertEquals(2, repository.listMessages(task.id()).size());
        assertEquals("第一段", repository.listMessages(task.id()).get(0).content());

        // complete 成功 + 重试幂等（状态保持 succeeded，不产生异常）
        assertTrue(service.complete(task.id(), "gpt", 100, 50, 3000));
        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, repository.findTaskById(task.id()).orElseThrow().status());
        assertFalse(service.complete(task.id(), null, null, null, null), "重试 complete 返回 false（已终态）");
        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, repository.findTaskById(task.id()).orElseThrow().status());

        // 取消流：新任务
        RuntimeRepository.TaskRow task2 = service.createTask(null, 2L, null);
        RuntimeProtocolService.ClaimResult c2 = service.claim(rt.runtimeId()).orElseThrow();
        service.start(task2.id(), c2.task().dispatchedAt(), rt.runtimeId());
        assertTrue(service.requestCancel(task2.id()));
        assertTrue(repository.findTaskById(task2.id()).orElseThrow().cancelRequested());
        assertEquals(RuntimeRepository.STATUS_RUNNING, repository.findTaskById(task2.id()).orElseThrow().status(),
                "取消靠轮询：未 ack 前仍 running（运行时 ≤5s 轮询发现）");
        assertTrue(service.cancelAck(task2.id()));
        assertEquals(RuntimeRepository.STATUS_CANCELLED, repository.findTaskById(task2.id()).orElseThrow().status());
    }

    @Test
    @DisplayName("最终轮 #9：停在人工门 → 等待决策（不是成功）；之后的 complete 不再把它补成成功")
    void waitingAtTheGateIsNotSuccess() {
        RuntimeRepository.TaskRow task = service.createTask(null, 3L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-gate");
        service.claim(rt.runtimeId()).orElseThrow();
        service.start(task.id(), repository.findTaskById(task.id()).orElseThrow().dispatchedAt(), rt.runtimeId());

        assertTrue(service.waitDecision(task.id(), "gpt", 100, 50, 3000));
        assertEquals(RuntimeRepository.STATUS_WAITING_DECISION, repository.findTaskById(task.id()).orElseThrow().status());
        assertFalse(service.complete(task.id(), null, null, null, null), "结论由决策给：不能被补成成功");
        assertEquals(RuntimeRepository.STATUS_WAITING_DECISION, repository.findTaskById(task.id()).orElseThrow().status());
        assertFalse(service.waitDecision(task.id(), null, null, null, null), "重复调用不再生效");
    }

    @Test
    @DisplayName("任务令牌哈希落库且与明文不对应")
    void taskTokenIsHashed() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        RuntimeProtocolService.ClaimResult claimed = service.claim(rt.runtimeId()).orElseThrow();

        String stored = repository.taskTokenHash(task.id());
        assertTrue(stored != null && !stored.equals(claimed.taskToken()));
        assertEquals(RuntimeProtocolService.sha256(claimed.taskToken()), stored);
    }

    @Test
    @DisplayName("令牌生命周期（2.3）：运行时令牌 30 天过期/轮换/吊销；任务令牌 24h 过期落库")
    void tokenLifecycle() {
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        assertTrue(service.authRuntime(rt.runtimeToken()).isPresent());

        // 过期：token_expires_at 置为过去 → auth 失败
        jdbc.update("UPDATE team_runtime SET token_expires_at = ? WHERE id = ?",
                System.currentTimeMillis() / 1000 - 1, rt.runtimeId());
        assertTrue(service.authRuntime(rt.runtimeToken()).isEmpty(), "过期令牌必须失效");

        // 轮换：新令牌可用，旧令牌立即失效
        String rotated = service.rotateRuntimeToken(rt.runtimeId());
        assertTrue(service.authRuntime(rotated).isPresent());
        assertTrue(service.authRuntime(rt.runtimeToken()).isEmpty());

        // 吊销：新令牌也失效
        service.revokeRuntimeToken(rt.runtimeId());
        assertTrue(service.authRuntime(rotated).isEmpty());

        // 任务令牌：claim 落 24h 过期时间
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt2 = registerRuntime("worker-2");
        service.claim(rt2.runtimeId()).orElseThrow();
        Long expiresAt = repository.taskTokenExpiresAt(task.id());
        long expected = System.currentTimeMillis() / 1000 + RuntimeProtocolService.TASK_TOKEN_TTL_MS / 1000;
        assertTrue(expiresAt != null && Math.abs(expiresAt - expected) <= 2, "expires=" + expiresAt);
    }

    @Test
    @DisplayName("转录截断（2.4）：tool_result 超 8k 存预览 + 全量进 content_full")
    void toolResultTruncation() {
        RuntimeRepository.TaskRow task = service.createTask(null, 1L, null);
        RuntimeProtocolService.RegisterResult rt = registerRuntime("worker-1");
        service.claim(rt.runtimeId()).orElseThrow();
        service.start(task.id(), repository.findTaskById(task.id()).orElseThrow().dispatchedAt(), rt.runtimeId());

        String longContent = "x".repeat(RuntimeProtocolService.TOOL_RESULT_PREVIEW_CHARS + 500);
        assertTrue(service.messages(task.id(), 1, "tool_result", longContent, false));
        RuntimeRepository.MessageRow stored = repository.listMessages(task.id()).get(0);
        assertEquals(RuntimeProtocolService.TOOL_RESULT_PREVIEW_CHARS, stored.content().length());
        assertTrue(stored.outputTruncated());
        assertEquals(longContent, stored.contentFull(), "全量可选：content_full 存原文");
    }
}
