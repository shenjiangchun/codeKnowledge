package com.huawei.hisi.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.SessionRepository;
import com.huawei.hisi.repository.SkillRepository;
import com.huawei.hisi.repository.WakeupRepository;
import com.huawei.hisi.service.IssueTransitionService;
import com.huawei.hisi.service.RuntimeProtocolService;
import com.huawei.hisi.service.WakeupService;
import com.huawei.hisi.workbench.intranet.codehub.CodeHubClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * HiSi 链引擎（v7.0 M2.9）：全链机位/人工门保存现场与续接/驳回重出/开发 ≤3 轮/交付。
 * 用 Echo 执行器（无 LLM 开销）跑真状态机；运行时协议层为真实 SQLite。
 */
class HiSiChainEngineTest {

    private JdbcTemplate jdbc;
    private RuntimeRepository runtimeRepository;
    private ChainStateRepository chainStateRepository;
    private IssueRepository issueRepository;
    private IssueTransitionService issueTransitionService;
    private CodeHubClient codeHubClient;
    private HiSiChainEngine engine;
    private RuntimeProtocolService protocolService;
    private RuntimeGateService gateService;

    @TempDir
    Path tempDir;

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
                    type TEXT NOT NULL, content TEXT, output_truncated INTEGER DEFAULT 0, content_full TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (task_id, seq))
                """,
                """
                CREATE TABLE team_wakeup (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER NOT NULL, kind TEXT NOT NULL,
                    condition TEXT NOT NULL DEFAULT '{}', instruction TEXT, agent_id INTEGER,
                    active INTEGER NOT NULL DEFAULT 1, last_fired_at INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
                    instructions TEXT, model TEXT, skills TEXT, access TEXT NOT NULL DEFAULT 'OWNER',
                    runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1, plugins TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_plugin (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE,
                    version INTEGER NOT NULL DEFAULT 1, content TEXT, enabled INTEGER NOT NULL DEFAULT 1,
                    created_by TEXT, created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_runtime_chain (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, issue_id INTEGER NOT NULL UNIQUE,
                    agent_id INTEGER, stage TEXT NOT NULL, state_json TEXT NOT NULL DEFAULT '{}',
                    gate_posted_at INTEGER, last_reminded_at INTEGER,
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_skill (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE,
                    description TEXT, content TEXT, version INTEGER NOT NULL DEFAULT 1,
                    created_by TEXT, created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        runtimeRepository = new RuntimeRepository(jdbc);
        chainStateRepository = new ChainStateRepository(jdbc);
        WakeupService wakeupService = new WakeupService(new WakeupRepository(jdbc), runtimeRepository,
                new AgentRepository(jdbc), new ObjectMapper());
        protocolService = new RuntimeProtocolService(runtimeRepository, jdbc, wakeupService);
        issueRepository = mock(IssueRepository.class);
        issueTransitionService = mock(IssueTransitionService.class);
        codeHubClient = mock(CodeHubClient.class);
        engine = new HiSiChainEngine(chainStateRepository, runtimeRepository, protocolService,
                issueRepository, issueTransitionService, new AgentRepository(jdbc), new SkillRepository(jdbc),
                mock(SessionRepository.class), codeHubClient,
                new EchoChainExecutor(), new com.huawei.hisi.repository.PluginRepository(jdbc),
                new ObjectMapper(), tempDir.toString());
        gateService = new RuntimeGateService(chainStateRepository, runtimeRepository, issueRepository, new ObjectMapper());
    }

    private TeamIssue issue(Long id, String title) {
        return new TeamIssue(id, id.intValue(), "p1", "task", title, null, "todo", "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
    }

    private void runTask(Long taskId) {
        RuntimeRepository.TaskRow task = runtimeRepository.findTaskById(taskId).orElseThrow();
        engine.run(task);
    }

    private RuntimeRepository.TaskRow claimAndRun(Long issueId) {
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(9L, issueId, null);
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", "platform-builtin", "7.0.0");
        protocolService.claim(rt.runtimeId()).orElseThrow();
        protocolService.start(task.id(), runtimeRepository.findTaskById(task.id()).orElseThrow().dispatchedAt(), rt.runtimeId());
        return runtimeRepository.findTaskById(task.id()).orElseThrow();
    }

    private String taskStatus(Long taskId) {
        return runtimeRepository.findTaskById(taskId).orElseThrow().status();
    }

    @Test
    @DisplayName("全链：取证→方案→人工门（完成当前 run 保存现场 + 方案评论）")
    void runsToGate() {
        when(issueRepository.findById(1L)).thenReturn(Optional.of(issue(1L, "NPE 修复")));
        RuntimeRepository.TaskRow task = claimAndRun(1L);
        runTask(task.id());

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(task.id()), "门结束当前 run（succeeded）");
        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(1L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_GATE, state.stage());
        assertTrue(state.stateJson().contains("演示方案 v1"), "方案落现场 JSON");
        assertTrue(state.gatePostedAt() != null);
        verify(issueRepository).addComment(eq(1L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("演示方案 v1"));
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(task.id());
        assertTrue(messages.stream().anyMatch(m -> "gate".equals(m.type())));
        assertTrue(messages.stream().anyMatch(m -> "plan".equals(m.type())));
    }

    @Test
    @DisplayName("确认 A → 续接 Spec→任务→开发→测试→交付（issue 置 in_review，现场清空）")
    void confirmContinuesChain() {
        when(issueRepository.findById(2L)).thenReturn(Optional.of(issue(2L, "内存泄漏修复")));
        RuntimeRepository.TaskRow first = claimAndRun(2L);
        runTask(first.id());
        long firstTaskId = first.id();

        gateService.onGateReply(2L, "确认 A");
        RuntimeRepository.TaskRow follow = runtimeRepository.listQueued().get(0);
        assertEquals(2L, follow.issueId());
        // 运行时认领续接任务
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", "platform-builtin-2", "7.0.0");
        protocolService.claim(rt.runtimeId()).orElseThrow();
        protocolService.start(follow.id(), runtimeRepository.findTaskById(follow.id()).orElseThrow().dispatchedAt(), rt.runtimeId());
        runTask(follow.id());

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(follow.id()));
        assertTrue(chainStateRepository.findByIssue(2L).isEmpty(), "交付后现场清空");
        verify(issueTransitionService).applyStatus(2L, "in_review", "runtime", null);
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(follow.id());
        for (String type : List.of("spec", "tasks", "dev", "test", "deliver")) {
            assertTrue(messages.stream().anyMatch(m -> type.equals(m.type())), "缺消息 " + type);
        }
        verify(issueRepository).addComment(eq(2L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("fix/issue-2"));
    }

    @Test
    @DisplayName("驳回 → 恢复方案阶段带反馈重出（新 run 再上门）")
    void rejectReplans() {
        when(issueRepository.findById(3L)).thenReturn(Optional.of(issue(3L, "并发问题")));
        RuntimeRepository.TaskRow first = claimAndRun(3L);
        runTask(first.id());

        gateService.onGateReply(3L, "驳回：方案太浅，需含回滚策略");
        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(3L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_PLAN, state.stage());
        assertTrue(state.stateJson().contains("方案太浅"));
        assertEquals(1, runtimeRepository.listQueued().size(), "新 run 已排队");
    }

    @Test
    @DisplayName("追问 → 同链回答后再等（stage 保持 GATE + question 落现场）")
    void questionStaysAtGate() {
        when(issueRepository.findById(4L)).thenReturn(Optional.of(issue(4L, "性能问题")));
        RuntimeRepository.TaskRow first = claimAndRun(4L);
        runTask(first.id());

        gateService.onGateReply(4L, "追问：回滚窗口多长？");
        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(4L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_GATE, state.stage());
        assertTrue(state.stateJson().contains("回滚窗口"));
        assertEquals(1, runtimeRepository.listQueued().size());
    }

    @Test
    @DisplayName("开发失败 ≤3 轮：FLAKY 注入前两轮失败第三轮成功（dev_retry ×2）")
    void devRetriesUpToThree() {
        when(issueRepository.findById(5L)).thenReturn(Optional.of(issue(5L, "FLAKY 修复目标")));
        RuntimeRepository.TaskRow first = claimAndRun(5L);
        runTask(first.id());
        gateService.onGateReply(5L, "确认 A");

        RuntimeRepository.TaskRow follow = runtimeRepository.listQueued().get(0);
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", "platform-builtin-3", "7.0.0");
        protocolService.claim(rt.runtimeId()).orElseThrow();
        protocolService.start(follow.id(), runtimeRepository.findTaskById(follow.id()).orElseThrow().dispatchedAt(), rt.runtimeId());
        runTask(follow.id());

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(follow.id()), "第三轮成功后交付");
        long retries = runtimeRepository.listMessages(follow.id()).stream()
                .filter(m -> "dev_retry".equals(m.type())).count();
        assertEquals(2, retries, "前两轮失败带反馈重试");
    }

    @Test
    @DisplayName("未绑定 issue 的任务以失败结束（已知名单原因）")
    void unboundTaskFails() {
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(9L, null, null);
        runTask(task.id());
        assertEquals(RuntimeRepository.STATUS_FAILED, taskStatus(task.id()));
        assertEquals("任务未绑定 issue", runtimeRepository.findTaskById(task.id()).orElseThrow().failureReason());
    }

    @Test
    @DisplayName("技能绑定生效（v7.0 M4.1）：agent 绑定技能后方案产物带技能标记")
    void boundSkillsSurface() {
        new SkillRepository(jdbc).create("code-review", "评审规范", "审查要点内容", "root");
        new AgentRepository(jdbc).create("root", "skilled", null, null, "[\"code-review\"]",
                AgentRepository.ACCESS_TEAM, null, 1);
        // 任务 agentId=1（上面创建的 agent）
        when(issueRepository.findById(6L)).thenReturn(Optional.of(issue(6L, "技能验证")));
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(1L, 6L, null);
        runTask(task.id());

        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(6L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_GATE, state.stage());
        assertTrue(state.stateJson().contains("code-review"), "绑定技能名入现场");
        verify(issueRepository).addComment(eq(6L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("绑定技能：code-review"));
    }

    @Test
    @DisplayName("插件加载（v7.0 M5.5）：绑定且启用的插件随链生效；禁用即不加载")
    void boundPluginsSurface() {
        com.huawei.hisi.repository.PluginRepository pluginRepository =
                new com.huawei.hisi.repository.PluginRepository(jdbc);
        pluginRepository.install("lint-guard", "lint 规则", "root");
        pluginRepository.install("ci-gate", "ci 规则", "root");
        pluginRepository.setEnabled(pluginRepository.findByName("ci-gate").orElseThrow().id(), false);
        AgentRepository agents = new AgentRepository(jdbc);
        AgentRepository.Agent agent = agents.create("root", "plugged", null, null, null,
                AgentRepository.ACCESS_TEAM, null, 1);
        agents.setPlugins(agent.id(), "[\"lint-guard\",\"ci-gate\"]");

        when(issueRepository.findById(8L)).thenReturn(Optional.of(issue(8L, "插件验证")));
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(agent.id(), 8L, null);
        runTask(task.id());

        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(8L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_GATE, state.stage());
        assertTrue(state.stateJson().contains("lint-guard"), "启用插件入现场");
        assertTrue(!state.stateJson().contains("ci-gate"), "禁用插件不加载");
        verify(issueRepository).addComment(eq(8L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("插件：lint-guard"));
    }

    @Test
    @DisplayName("推送开启且 CodeHub 已配置（v7.0 M3.1）：交付建分支+MR，runtime 不合并")
    void deliverPushesToCodeHub() {
        when(issueRepository.findById(7L)).thenReturn(Optional.of(issue(7L, "推送目标")));
        when(codeHubClient.isConfigured()).thenReturn(true);
        when(codeHubClient.createMergeRequest(eq("p1"), eq("fix/issue-7"), isNull(), anyString()))
                .thenReturn(Map.of("iid", 42));
        ReflectionTestUtils.setField(engine, "pushBranch", true);

        RuntimeRepository.TaskRow first = claimAndRun(7L);
        runTask(first.id());
        gateService.onGateReply(7L, "确认 A");
        RuntimeRepository.TaskRow follow = runtimeRepository.listQueued().get(0);
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", "platform-builtin-4", "7.0.0");
        protocolService.claim(rt.runtimeId()).orElseThrow();
        protocolService.start(follow.id(), runtimeRepository.findTaskById(follow.id()).orElseThrow().dispatchedAt(),
                rt.runtimeId());
        runTask(follow.id());

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(follow.id()));
        verify(codeHubClient).createBranch("p1", "fix/issue-7", null);
        verify(codeHubClient).createMergeRequest(eq("p1"), eq("fix/issue-7"), isNull(), anyString());
        verify(issueRepository).addComment(eq(7L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("MR #42"));
    }
}
