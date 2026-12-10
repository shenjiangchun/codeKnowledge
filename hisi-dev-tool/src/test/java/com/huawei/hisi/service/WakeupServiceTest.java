package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.WakeupRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 唤醒规则（v7.0 M2.5）：8 类条件评估 + 上限 32 + done 关闭 + 评论不叠加 + 周期扫描。
 * 触发动作 = 为绑定 agent 创建 queued 平台任务；一次性规则触发即关闭。
 */
class WakeupServiceTest {

    private JdbcTemplate jdbc;
    private WakeupRepository wakeupRepository;
    private RuntimeRepository runtimeRepository;
    private AgentRepository agentRepository;
    private WakeupService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_wakeup (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER NOT NULL, kind TEXT NOT NULL,
                    condition TEXT NOT NULL DEFAULT '{}', instruction TEXT, agent_id INTEGER,
                    active INTEGER NOT NULL DEFAULT 1, last_fired_at INTEGER,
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
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
                    instructions TEXT, model TEXT, skills TEXT, access TEXT NOT NULL DEFAULT 'OWNER',
                    runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        wakeupRepository = new WakeupRepository(jdbc);
        runtimeRepository = new RuntimeRepository(jdbc);
        agentRepository = new AgentRepository(jdbc);
        service = new WakeupService(wakeupRepository, runtimeRepository, agentRepository, new ObjectMapper());
    }

    private AgentRepository.Agent newAgent(String owner) {
        return agentRepository.create(owner, "agent-" + owner, null, null, null,
                AgentRepository.ACCESS_OWNER, null, 1);
    }

    private long queuedTaskCount() {
        return runtimeRepository.listQueued().size();
    }

    @Test
    @DisplayName("上限 32 条/issue：第 33 条拒绝")
    void capOf32PerIssue() {
        for (int i = 0; i < WakeupService.MAX_RULES_PER_ISSUE; i++) {
            service.create(1L, WakeupService.KIND_RAW_EVENT, "{}", null, null);
        }
        assertEquals(WakeupService.MAX_RULES_PER_ISSUE, wakeupRepository.countActiveByIssue(1L));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(1L, WakeupService.KIND_RAW_EVENT, "{}", null, null));
    }

    @Test
    @DisplayName("评论唤醒：限某人 + agent 自己的评论不唤醒 + 人工门回复不叠加")
    void commentRules() {
        AgentRepository.Agent agent = newAgent("agentowner");
        // 限 bob 的评论规则
        service.create(1L, WakeupService.KIND_COMMENT, "{\"username\":\"bob\"}", null, agent.id());

        service.onComment(1L, "alice", "随便看看");
        assertEquals(0, queuedTaskCount(), "非限定人评论不触发");

        service.onComment(1L, "agentowner", "这是我自己的评论");
        assertEquals(0, queuedTaskCount(), "agent 自己的评论不唤醒自己");

        service.onComment(1L, "bob", "驳回，重新分析");
        assertEquals(0, queuedTaskCount(), "人工门格式回复触发新 run，不与唤醒叠加");

        service.onComment(1L, "bob", "请再跑一遍");
        assertEquals(1, queuedTaskCount(), "限定人普通评论触发一次运行");
        RuntimeRepository.TaskRow task = runtimeRepository.listQueued().get(0);
        assertEquals(agent.id(), task.agentId());
        assertEquals(1L, task.issueId());
        assertEquals(RuntimeRepository.STATUS_QUEUED, task.status());
    }

    @Test
    @DisplayName("字段变化：状态匹配触发；done 后规则全部关闭")
    void fieldChangeAndDeactivateOnDone() {
        AgentRepository.Agent agent = newAgent("lead");
        service.create(1L, WakeupService.KIND_FIELD_CHANGE, "{\"value\":\"in_review\"}", null, agent.id());
        service.create(1L, WakeupService.KIND_COMMENT, "{}", null, agent.id());

        service.onStatusChanged(1L, "open");
        assertEquals(0, queuedTaskCount(), "状态不匹配不触发");

        service.onStatusChanged(1L, "in_review");
        assertEquals(1, queuedTaskCount(), "状态匹配触发");

        service.onStatusChanged(1L, "done");
        assertEquals(0, wakeupRepository.countActiveByIssue(1L), "done 后规则全部关闭");
        service.onComment(1L, "someone", "结束后再评论");
        assertEquals(1, queuedTaskCount(), "已关闭规则不再触发");
    }

    @Test
    @DisplayName("运行结束/子任务收齐触发")
    void runDoneAndSubtasksDone() {
        AgentRepository.Agent agent = newAgent("lead");
        service.create(1L, WakeupService.KIND_RUN_DONE, "{}", null, agent.id());
        service.create(2L, WakeupService.KIND_SUBTASKS_DONE, "{}", null, agent.id());

        service.onRunDone(1L);
        assertEquals(1, queuedTaskCount());
        service.onSubtasksDone(2L);
        assertEquals(2, queuedTaskCount());
    }

    @Test
    @DisplayName("时间规则：一次性到期触发即关闭；周期按 interval 触发")
    void timeRulesSweep() {
        AgentRepository.Agent agent = newAgent("lead");
        long now = System.currentTimeMillis() / 1000;

        // 一次性：未来时间不触发，到期触发且关闭
        WakeupRepository.Wakeup once = service.create(1L, WakeupService.KIND_TIME_ONCE,
                "{\"at\":" + (now + 3600) + "}", null, agent.id());
        service.sweep();
        assertEquals(0, queuedTaskCount(), "未到期不触发");
        jdbc.update("UPDATE team_wakeup SET condition = ? WHERE id = ?", "{\"at\":" + (now - 1) + "}", once.id());
        service.sweep();
        assertEquals(1, queuedTaskCount(), "到期触发");
        assertEquals(0, wakeupRepository.countActiveByIssue(1L), "一次性规则触发即关闭");

        // 周期：首次触发后，间隔内不重复触发
        service.create(2L, WakeupService.KIND_TIME_PERIODIC, "{\"intervalSeconds\":60}", null, agent.id());
        service.sweep();
        assertEquals(2, queuedTaskCount(), "周期规则首次到点触发");
        service.sweep();
        assertEquals(2, queuedTaskCount(), "间隔内不重复触发");
    }

    @Test
    @DisplayName("删除与关闭：delete 需归属 issue；raw_event/mr_ci 不走扫描")
    void deleteAndInertKinds() {
        AgentRepository.Agent agent = newAgent("lead");
        WakeupRepository.Wakeup raw = service.create(1L, WakeupService.KIND_RAW_EVENT, "{}", null, agent.id());
        service.create(1L, WakeupService.KIND_MR_CI, "{}", null, agent.id());

        service.sweep();
        assertEquals(0, queuedTaskCount(), "raw_event/mr_ci 事件类规则不被扫描触发");

        assertTrue(service.delete(1L, raw.id()));
        assertFalse(service.delete(999L, raw.id()), "跨 issue 删除被拒");
        assertFalse(service.delete(1L, raw.id()), "重复删除返回 false");
    }
}
