package com.huawei.hisi.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 人工门回复（v7.0 M2.9）：确认/驳回/追问语义 + 7 天超时仅提醒一次。
 */
class RuntimeGateServiceTest {

    private JdbcTemplate jdbc;
    private ChainStateRepository chainStateRepository;
    private RuntimeRepository runtimeRepository;
    private IssueRepository issueRepository;
    private RuntimeGateService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_runtime_chain (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER NOT NULL UNIQUE,
                    agent_id INTEGER, stage TEXT NOT NULL, state_json TEXT NOT NULL DEFAULT '{}',
                    gate_posted_at INTEGER, last_reminded_at INTEGER,
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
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
                // 人工门回复要给续接任务找智能体：链绑定的智能体还在不在
                """
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
                    instructions TEXT, model TEXT, skills TEXT, access TEXT NOT NULL DEFAULT 'OWNER',
                    runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        jdbc.update("INSERT INTO team_agent (id, owner, name, access) VALUES (9, 'root', '链智能体', 'TEAM')");
        chainStateRepository = new ChainStateRepository(jdbc);
        runtimeRepository = new RuntimeRepository(jdbc);
        issueRepository = mock(IssueRepository.class);
        service = new RuntimeGateService(chainStateRepository, runtimeRepository, issueRepository, new ObjectMapper());
    }

    private void atGate(Long issueId, String stateJson) {
        chainStateRepository.upsert(issueId, 9L, HiSiChainEngine.STAGE_GATE, stateJson);
        chainStateRepository.markGatePosted(issueId);
    }

    @Test
    @DisplayName("确认 → SPEC + 新 run 排队；驳回 → PLAN 带反馈；追问 → ANSWER 带问题（答完回到人工门）")
    void gateSemantics() {
        atGate(1L, "{\"plan\":\"方案\"}");
        service.onGateReply(1L, "确认 A");
        assertEquals(HiSiChainEngine.STAGE_SPEC, chainStateRepository.findByIssue(1L).orElseThrow().stage());
        assertEquals(1, runtimeRepository.listQueued().size());
        assertEquals(1L, runtimeRepository.listQueued().get(0).issueId());

        atGate(2L, "{\"plan\":\"方案\"}");
        service.onGateReply(2L, "驳回：太浅");
        ChainStateRepository.ChainState rejected = chainStateRepository.findByIssue(2L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_PLAN, rejected.stage());
        assertTrue(rejected.stateJson().contains("太浅"));

        atGate(3L, "{\"plan\":\"方案\"}");
        service.onGateReply(3L, "追问：窗口多长");
        ChainStateRepository.ChainState asked = chainStateRepository.findByIssue(3L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_ANSWER, asked.stage());
        assertTrue(asked.stateJson().contains("窗口多长"));
        assertEquals(3, runtimeRepository.listQueued().size());
    }

    @Test
    @DisplayName("链绑定的智能体已被删除：回复不建续接任务，等决策的任务按失败收尾，现场清掉，issue 上留评论说怎么办")
    void replyIsNotExecutedWhenTheAgentWasDeleted() {
        atGate(1L, "{\"plan\":\"方案\"}");
        Long waiting = runtimeRepository.createTask(9L, 1L, null).id();
        runtimeRepository.setStatus(waiting, RuntimeRepository.STATUS_WAITING_DECISION, null);
        jdbc.update("DELETE FROM team_agent WHERE id = 9");

        service.onGateReply(1L, "确认 A");

        assertTrue(chainStateRepository.findByIssue(1L).isEmpty(), "现场清掉：不再每周提醒一个没有人能接着跑的门");
        assertEquals(0, runtimeRepository.listQueued().size(), "不建续接任务");
        RuntimeRepository.TaskRow closed = runtimeRepository.findTaskById(waiting).orElseThrow();
        assertEquals(RuntimeRepository.STATUS_FAILED, closed.status(), "等决策的那个任务不再干等");
        assertTrue(String.valueOf(closed.failureReason()).contains("智能体已被删除"), String.valueOf(closed.failureReason()));
        verify(issueRepository, times(1)).addComment(eq(1L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("重新派给一个智能体"));
    }

    @Test
    @DisplayName("非门格式评论 / 无链状态 → 不创建新 run")
    void nonGateCommentsIgnored() {
        atGate(1L, "{\"plan\":\"方案\"}");
        service.onGateReply(1L, "随便聊聊");
        service.onGateReply(2L, "确认 A");
        assertEquals(0, runtimeRepository.listQueued().size());
    }

    @Test
    @DisplayName("7 天超时仅提醒一次（不自动放行/取消）")
    void remindOnceAfterSevenDays() {
        atGate(1L, "{\"plan\":\"方案\"}");
        long now = System.currentTimeMillis() / 1000;
        jdbc.update("UPDATE team_runtime_chain SET gate_posted_at = ? WHERE issue_id = 1",
                now - RuntimeGateService.GATE_REMIND_AFTER_SECONDS - 10);

        service.remindOverdue();
        verify(issueRepository, times(1)).addComment(eq(1L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("超 7 天"));
        assertEquals(HiSiChainEngine.STAGE_GATE, chainStateRepository.findByIssue(1L).orElseThrow().stage(),
                "提醒不放行");

        service.remindOverdue();
        verify(issueRepository, times(1)).addComment(eq(1L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("超 7 天"));
        verify(issueRepository, never()).addComment(eq(1L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("自动确认"));
    }
}
