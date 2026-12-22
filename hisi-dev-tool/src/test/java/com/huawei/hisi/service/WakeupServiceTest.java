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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
                """,
                // 触发后写一条系统消息（Piora 内核借鉴 P3）
                """
                CREATE TABLE team_task_message (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER NOT NULL, seq INTEGER NOT NULL,
                    type TEXT NOT NULL, content TEXT, output_truncated INTEGER DEFAULT 0, content_full TEXT,
                    dedup_key TEXT, created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (task_id, seq))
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
        assertEquals(0, queuedTaskCount(), "P0-4：没有 @智能体 的普通评论不再唤醒");

        service.onComment(1L, "bob", "@agent-agentowner 请再跑一遍");
        assertEquals(1, queuedTaskCount(), "限定人评论且 @绑定智能体才触发一次运行");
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
    @DisplayName("绑定的智能体已被删除：到点不建任务，规则自动停用（否则每次到点都白试一遍）；规则本身还在")
    void ruleWhoseAgentWasDeletedIsDeactivatedWithoutCreatingATask() {
        AgentRepository.Agent agent = newAgent("gone");
        WakeupRepository.Wakeup periodic = service.create(1L, WakeupService.KIND_TIME_PERIODIC,
                "{\"intervalSeconds\":60}", null, agent.id());
        jdbc.update("DELETE FROM team_agent WHERE id = ?", agent.id());

        service.sweep();

        assertEquals(0, queuedTaskCount(), "不建任务");
        assertEquals(0, wakeupRepository.countActiveByIssue(1L), "规则停用");
        assertTrue(wakeupRepository.listByIssue(1L).stream().anyMatch(w -> w.id().equals(periodic.id())), "规则本身还在");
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

    @Test
    @DisplayName("评论唤醒（2026-12-15 修正）：智能体属主本人的评论照常触发；运行时（智能体自己）的评论不唤醒")
    void theAgentOwnerTriggersButRuntimeCommentsDoNot() {
        AgentRepository.Agent agent = newAgent("zhaolei");
        service.create(1L, WakeupService.KIND_COMMENT, "{}", null, agent.id());

        service.onComment(1L, WakeupService.RUNTIME_AUTHOR, "交付完成：分支 fix/issue-1");
        assertEquals(0, queuedTaskCount(), "智能体自己的评论不唤醒自己");

        service.onComment(1L, "zhaolei", "我看了，再补一个用例");
        assertEquals(0, queuedTaskCount(), "P0-4：没有 @智能体 的评论不唤醒");

        service.onComment(1L, "zhaolei", "@agent-zhaolei 我看了，再补一个用例");
        assertEquals(1, queuedTaskCount(), "属主作为负责人评论且 @智能体时触发（以前比属主，反而不生效）");
    }

    @Test
    @DisplayName("最终轮 #8：@ 了智能体却没有规则会唤醒它——报告是哪个智能体，页面才能说「它不会动」；有规则会触发时不报告")
    void anAgentMentionedWithNoRuleToWakeItIsReported() {
        AgentRepository.Agent agent = newAgent("zhaolei");

        assertNull(service.unarmedMention(1L, "alice", "随便看看"), "没有 @ 任何人");
        assertNull(service.unarmedMention(1L, "alice", "@路人甲 看一下"), "@ 的不是团队智能体");
        AgentRepository.Agent reported = service.unarmedMention(1L, "alice", "@agent-zhaolei 帮我看看");
        assertNotNull(reported, "没有规则：它不会动");
        assertEquals(agent.id(), reported.id());
        assertEquals("agent-zhaolei", reported.name());

        // 限 bob 的评论规则：alice @ 它仍然不会触发；bob @ 它会
        service.create(1L, WakeupService.KIND_COMMENT, "{\"username\":\"bob\"}", null, agent.id());
        assertNotNull(service.unarmedMention(1L, "alice", "@agent-zhaolei 帮我看看"), "规则只认 bob 的评论");
        assertNull(service.unarmedMention(1L, "bob", "@agent-zhaolei 帮我看看"), "有规则会唤醒：不报告");
        assertNull(service.unarmedMention(1L, "bob", "驳回 @agent-zhaolei，重新分析"), "人工门回复另走续接");
        assertNull(service.unarmedMention(1L, WakeupService.RUNTIME_AUTHOR, "@agent-zhaolei 汇报"), "智能体自己的评论不报告");
        assertNull(service.unarmedMention(null, "alice", "@agent-zhaolei"), "没有 issue");
    }

    @Test
    @DisplayName("现在就交给智能体：排一个任务；同一个智能体在这个 issue 上忙着的就不重复排；结束后可以再派")
    void dispatchQueuesOneTaskAtATime() {
        AgentRepository.Agent agent = newAgent("zhaolei");

        RuntimeRepository.TaskRow task = service.dispatch(7L, agent.id());
        assertNotNull(task);
        assertEquals(RuntimeRepository.STATUS_QUEUED, task.status());
        assertEquals(7L, task.issueId());
        assertNull(service.dispatch(7L, agent.id()), "已有排队中的任务：不重复排");

        runtimeRepository.setStatus(task.id(), RuntimeRepository.STATUS_FAILED, "x");
        assertNotNull(service.dispatch(7L, agent.id()), "上一个结束了，可以再派");
        assertNull(service.dispatch(null, agent.id()));
        assertNull(service.dispatch(8L, null));
    }

    @Test
    @DisplayName("能不能派：管理员可以派任何智能体；成员只能派自己可见的（自己的 / 同项目共享的）")
    void dispatchIsLimitedToUsableAgents() {
        jdbc.execute("CREATE TABLE sys_user (id INTEGER PRIMARY KEY, username TEXT)");
        jdbc.execute("CREATE TABLE sys_project_member (id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, user_id INTEGER, status TEXT)");
        jdbc.update("INSERT INTO sys_user (id, username) VALUES (1, 'zhaolei'), (2, 'lily'), (3, 'outsider')");
        jdbc.update("INSERT INTO sys_project_member (project_id, user_id, status) VALUES ('p1', 1, 'APPROVED'), ('p1', 2, 'APPROVED')");
        AgentRepository.Agent own = newAgent("zhaolei");
        AgentRepository.Agent shared = agentRepository.create("lily", "shared", null, null, null,
                AgentRepository.ACCESS_PROJECT, null, 1);
        AgentRepository.Agent foreign = newAgent("outsider");

        assertTrue(service.canDispatch(own.id(), "zhaolei", 1L, false), "自己的");
        assertTrue(service.canDispatch(shared.id(), "zhaolei", 1L, false), "同项目成员共享的");
        assertFalse(service.canDispatch(foreign.id(), "zhaolei", 1L, false), "别人的私有智能体");
        assertTrue(service.canDispatch(foreign.id(), "zhaolei", 1L, true), "管理员不限");
        assertFalse(service.canDispatch(999L, "zhaolei", 1L, true), "不存在的智能体");
        assertFalse(service.canDispatch(null, "zhaolei", 1L, false));
        assertFalse(service.canDispatch(own.id(), null, 1L, false));
    }
}
