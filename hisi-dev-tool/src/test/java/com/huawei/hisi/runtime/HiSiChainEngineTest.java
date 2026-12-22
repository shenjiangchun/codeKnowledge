package com.huawei.hisi.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.PluginRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.SessionRepository;
import com.huawei.hisi.repository.SkillRepository;
import com.huawei.hisi.repository.WakeupRepository;
import com.huawei.hisi.service.IssueTransitionService;
import com.huawei.hisi.service.NotificationService;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    private ProjectRepository projectRepository;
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
                    type TEXT NOT NULL, content TEXT, output_truncated INTEGER DEFAULT 0, content_full TEXT, dedup_key TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (task_id, seq))
                """,
                // 一轮运行结束（完成、或停在人工门）时链会按墙钟耗时记一行用量；任务创建到结束只要跨过秒边界就会真的落库，
                // 这张表缺失时链在这一步抛异常、任务被判失败（2026-12-20 全量回归在机器忙时露出来：平时 0.4 秒跑完碰不到）
                """
                CREATE TABLE team_task_usage (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER NOT NULL, model TEXT,
                    in_tokens INTEGER, out_tokens INTEGER, duration_ms INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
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
        // 这条链跑在 9 号智能体名下（见 claimAndRun）：人工门回复要先看智能体还在不在，所以它得真存在
        jdbc.update("INSERT INTO team_agent (id, owner, name, access) VALUES (9, 'root', '链智能体', 'TEAM')");
        chainStateRepository = new ChainStateRepository(jdbc);
        WakeupService wakeupService = new WakeupService(new WakeupRepository(jdbc), runtimeRepository,
                new AgentRepository(jdbc), new ObjectMapper());
        protocolService = new RuntimeProtocolService(runtimeRepository, jdbc, wakeupService);
        issueRepository = mock(IssueRepository.class);
        issueTransitionService = mock(IssueTransitionService.class);
        codeHubClient = mock(CodeHubClient.class);
        projectRepository = mock(ProjectRepository.class);
        engine = engineWith(new EchoChainExecutor());
        gateService = new RuntimeGateService(chainStateRepository, runtimeRepository, issueRepository, new ObjectMapper());
    }

    private HiSiChainEngine engineWith(ChainExecutor executor) {
        return new HiSiChainEngine(chainStateRepository, runtimeRepository, protocolService,
                issueRepository, issueTransitionService, mock(NotificationService.class),
                new AgentRepository(jdbc), new SkillRepository(jdbc),
                mock(SessionRepository.class), codeHubClient, executor,
                new com.huawei.hisi.repository.PluginRepository(jdbc), projectRepository,
                mock(com.huawei.hisi.service.TeamProjectRepositoryService.class),
                new ObjectMapper(), new AgentRunIssueStatus(chainStateRepository, runtimeRepository,
                issueTransitionService, new ObjectMapper()), tempDir.toString());
    }

    private TeamIssue issue(Long id, String title) {
        return issue(id, title, "todo");
    }

    private TeamIssue issue(Long id, String title, String status) {
        return new TeamIssue(id, id.intValue(), "p1", "task", title, null, status, "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
    }

    private void runTask(Long taskId) {
        RuntimeRepository.TaskRow task = runtimeRepository.findTaskById(taskId).orElseThrow();
        engine.run(task);
    }

    private RuntimeRepository.TaskRow claimAndRun(Long issueId) {
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(9L, issueId, null);
        return startByRuntime(task, "platform-builtin");
    }

    /** 运行时认领并启动一个已排队的任务。 */
    private RuntimeRepository.TaskRow startByRuntime(RuntimeRepository.TaskRow task, String runtimeName) {
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", runtimeName, "7.0.0");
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

        // 最终轮 #9：停在人工门的是「等待决策」，不是成功——方案还在等人拍板
        assertEquals(RuntimeRepository.STATUS_WAITING_DECISION, taskStatus(task.id()), "门结束当前 run（等待决策）");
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
    @DisplayName("最终轮 #9：决策人回复后，等决策的任务按结论收尾（方案已确认 / 已驳回 / 已追问），不再是含糊的「已被取代」")
    void aDecidedGateTaskEndsWithTheDecision() {
        when(issueRepository.findById(3L)).thenReturn(Optional.of(issue(3L, "决策收尾")));
        RuntimeRepository.TaskRow gateTask = claimAndRun(3L);
        runTask(gateTask.id());

        gateService.onGateReply(3L, "驳回：边界没有处理");

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(gateTask.id()), "这一轮的工作完成了，结论是决策人给的");
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(gateTask.id());
        RuntimeRepository.MessageRow last = messages.get(messages.size() - 1);
        assertEquals(RuntimeRepository.MESSAGE_DECISION, last.type());
        assertTrue(last.content().startsWith("方案已驳回"), last.content());
        assertTrue(last.content().contains("后续见任务 #"), last.content());
    }

    @Test
    @DisplayName("最终轮 #11：智能体开始处理 → issue 进行中；停在人工门保持进行中；这一轮没交付 → 退回待办")
    void theIssueFollowsTheAgentRun() {
        when(issueTransitionService.applyStatus(eq(6L), eq("in_progress"), eq("runtime"), isNull())).thenReturn(true);
        // 第一轮开跑时是待办；续接那一轮开跑时已经是进行中（不会再转一次）
        when(issueRepository.findById(6L)).thenReturn(Optional.of(issue(6L, "状态跟随")),
                Optional.of(issue(6L, "状态跟随", "in_progress")));
        // 改不了代码的执行器：确认之后到交付步如实收尾（任务失败）
        HiSiChainEngine toolless = engineWith(new ToollessStub());
        RuntimeRepository.TaskRow gateTask = claimAndRun(6L);
        toolless.run(gateTask);

        verify(issueTransitionService).applyStatus(6L, "in_progress", "runtime", null);
        verify(issueTransitionService, never()).applyStatus(eq(6L), eq("todo"), any(), any());

        gateService.onGateReply(6L, "确认 A");
        RuntimeRepository.TaskRow started = startByRuntime(runtimeRepository.listQueued().get(0), "follow-6");
        toolless.run(started);

        assertEquals(RuntimeRepository.STATUS_FAILED, taskStatus(started.id()), "没有交付物：失败");
        verify(issueTransitionService).applyStatus(6L, "todo", "runtime", null);
    }

    @Test
    @DisplayName("最终轮 #11：不是智能体转的「进行中」不退回；绕过引擎的失败（外部上报、清扫器）由对账退回")
    void onlyAgentMadeInProgressIsReleasedAndReconcileCoversOutsideFailures() {
        when(issueRepository.findById(7L)).thenReturn(Optional.of(issue(7L, "人工进行中")));
        RuntimeRepository.TaskRow human = claimAndRun(7L);
        runTask(human.id());
        verify(issueTransitionService, never()).applyStatus(eq(7L), eq("todo"), any(), any());

        // 引擎自己转的：停在人工门后，等待决策的任务被外部判失败（issue 上没有任何在途任务了）→ 对账退回
        when(issueTransitionService.applyStatus(eq(8L), eq("in_progress"), eq("runtime"), isNull())).thenReturn(true);
        when(issueRepository.findById(8L)).thenReturn(Optional.of(issue(8L, "对账")));
        RuntimeRepository.TaskRow gateTask = claimAndRun(8L);
        runTask(gateTask.id());
        assertTrue(protocolService.fail(gateTask.id(), "外部上报失败"));
        verify(issueTransitionService, never()).applyStatus(eq(8L), eq("todo"), any(), any());

        assertEquals(1, engine.reconcileIssueStatus());
        verify(issueTransitionService).applyStatus(8L, "todo", "runtime", null);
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
        // 阶段一开始就记一条（真模型下一步要跑几分钟，不记的话这段时间页面显示的还是上一个阶段）：
        // 同一个阶段的第一条是「正在…」，最后一条才是产出
        List<RuntimeRepository.MessageRow> specMessages = messages.stream().filter(m -> "spec".equals(m.type())).toList();
        assertTrue(specMessages.size() >= 2, "spec 阶段至少有开始和产出两条");
        assertTrue(specMessages.get(0).content().contains("正在写实现规格"), "第一条是阶段开始");
        assertFalse(specMessages.get(specMessages.size() - 1).content().contains("正在写实现规格"), "最后一条是产出");
        verify(issueRepository).addComment(eq(2L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("确认前请对照 issue 的期望 / 验收逐条核对"));
        verify(issueRepository).addComment(eq(2L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("fix/issue-2"));
    }

    @Test
    @DisplayName("人工门评论里把 issue 的期望 / 验收条数和方案「验收对照」的条数并排写出来，提醒决策人逐条核对")
    void gateCommentCountsAcceptanceMapping() {
        TeamIssue described = new TeamIssue(21L, 21, "p1", "task", "导出文件乱码",
                "现象：导出的周报打开是乱码。\n\n期望：\n1. GBK 的周报能读出来；\n2. UTF-16 的周报能读出来。\n",
                "todo", "medium", null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
        when(issueRepository.findById(21L)).thenReturn(Optional.of(described));
        RuntimeRepository.TaskRow task = claimAndRun(21L);
        runTask(task.id());

        org.mockito.ArgumentCaptor<String> comment = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(issueRepository).addComment(eq(21L), eq("runtime"), comment.capture());
        assertTrue(comment.getValue().contains("最多的一组有 2 条"), comment.getValue());
        assertTrue(comment.getValue().contains("没有找到「验收对照」"), "演示执行器的方案里没有验收对照：如实提醒");
        assertTrue(comment.getValue().contains("确认前请对照 issue 的期望 / 验收逐条核对"));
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
    @DisplayName("追问 → 专门答复并以评论发出，然后回到人工门继续等（不重发方案）")
    void questionGetsAnsweredThenWaitsAtGate() {
        when(issueRepository.findById(4L)).thenReturn(Optional.of(issue(4L, "性能问题")));
        RuntimeRepository.TaskRow first = claimAndRun(4L);
        runTask(first.id());
        Long postedAt = chainStateRepository.findByIssue(4L).orElseThrow().gatePostedAt();

        gateService.onGateReply(4L, "追问：回滚窗口多长？");
        assertEquals(HiSiChainEngine.STAGE_ANSWER, chainStateRepository.findByIssue(4L).orElseThrow().stage());
        assertEquals(1, runtimeRepository.listQueued().size());

        RuntimeRepository.TaskRow follow = runtimeRepository.listQueued().get(0);
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", "platform-builtin-5", "7.0.0");
        protocolService.claim(rt.runtimeId()).orElseThrow();
        protocolService.start(follow.id(), runtimeRepository.findTaskById(follow.id()).orElseThrow().dispatchedAt(), rt.runtimeId());
        runTask(follow.id());

        // 最终轮 #9：答完追问回到人工门，这一轮同样是「等待决策」
        assertEquals(RuntimeRepository.STATUS_WAITING_DECISION, taskStatus(follow.id()));
        verify(issueRepository, times(2)).addComment(eq(4L), eq("runtime"), anyString());
        verify(issueRepository).addComment(eq(4L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("追问答复"));
        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(4L).orElseThrow();
        assertEquals(HiSiChainEngine.STAGE_GATE, state.stage());
        assertTrue(!state.stateJson().contains("question"), "追问已答，现场里不再挂着问题");
        assertEquals(postedAt, state.gatePostedAt(), "回到人工门不重置等待计时");
    }

    @Test
    @DisplayName("改不了代码的执行器：带上 issue 描述和评论，不进开发/测试，如实说明未交付，issue 不置待验收")
    void toollessExecutorDoesNotFakeDelivery() {
        ToollessStub stub = new ToollessStub();
        HiSiChainEngine toolless = engineWith(stub);
        when(issueRepository.findById(9L)).thenReturn(Optional.of(new TeamIssue(9L, 9, "p1", "task",
                "README 补 --help 说明", "现象：README 里没写 --help", "todo", "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of())));
        when(issueRepository.listComments(9L)).thenReturn(List.of(
                new IssueRepository.Comment(1L, 9L, "zhaolei", "确认 A", 1, null, 1L)));
        RuntimeRepository.TaskRow first = claimAndRun(9L);
        runTask(first.id());
        gateService.onGateReply(9L, "确认 A");

        RuntimeRepository.TaskRow follow = runtimeRepository.listQueued().get(0);
        RuntimeProtocolService.RegisterResult rt = protocolService.register("root", "platform-builtin-6", "7.0.0");
        protocolService.claim(rt.runtimeId()).orElseThrow();
        protocolService.start(follow.id(), runtimeRepository.findTaskById(follow.id()).orElseThrow().dispatchedAt(), rt.runtimeId());
        toolless.run(runtimeRepository.findTaskById(follow.id()).orElseThrow());

        RuntimeRepository.TaskRow done = runtimeRepository.findTaskById(follow.id()).orElseThrow();
        assertEquals(RuntimeRepository.STATUS_FAILED, done.status());
        assertTrue(String.valueOf(done.failureReason()).contains("未产生可验收的改动"));
        // 最终轮 #11：运行期间 issue 会短暂转「进行中」；不交付就退回待办——除它之外的任何状态都不许转（尤其不是待验收）
        verify(issueTransitionService, never()).applyStatus(any(),
                org.mockito.ArgumentMatchers.argThat((String status) -> !"in_progress".equals(status)), any(), any());
        verify(issueRepository).addComment(eq(9L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("没有产生可验收的改动"));
        verify(issueRepository, never()).addComment(eq(9L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("交付完成"));
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(follow.id());
        assertTrue(messages.stream().noneMatch(m -> "dev".equals(m.type()) || "test".equals(m.type())),
                "改不了代码就不该有开发/测试两步");
        assertTrue(messages.stream().anyMatch(m -> "deliver_blocked".equals(m.type())));
        assertTrue(chainStateRepository.findByIssue(9L).isEmpty(), "现场清空，之后可以重跑");
        // 执行器拿到的是带上下文的问题，不只是一个标题
        assertEquals("现象：README 里没写 --help", stub.last.description());
        assertTrue(stub.last.comments().contains("zhaolei：确认 A"), "人工门的回复要带给执行器");
    }

    @Test
    @DisplayName("开发重试超限后重新派发：轮数重新给满，带着上一次的失败原因接着做，能走到交付")
    void redispatchAfterRetryExhaustionGetsFreshRounds() {
        FlakyDevStub stub = new FlakyDevStub(5);
        HiSiChainEngine flaky = engineWith(stub);
        when(issueRepository.findById(12L)).thenReturn(Optional.of(issue(12L, "重试超限")));
        RuntimeRepository.TaskRow first = claimAndRun(12L);
        flaky.run(first);
        gateService.onGateReply(12L, "确认 A");
        RuntimeRepository.TaskRow exhausted = startByRuntime(runtimeRepository.listQueued().get(0), "platform-builtin-12");
        flaky.run(exhausted);

        assertEquals(RuntimeRepository.STATUS_FAILED, taskStatus(exhausted.id()));
        assertEquals(3, stub.devAttempts, "这一轮里开发试了 3 次就不再试了");
        assertTrue(chainStateRepository.findByIssue(12L).isPresent(), "现场留在开发机位");

        // 重新派发（比如决策人点了「重试」）：这时候开发已经能做过了
        stub.failuresLeft = 0;
        RuntimeRepository.TaskRow retried =
                startByRuntime(runtimeRepository.createTask(9L, 12L, exhausted.id()), "platform-builtin-12b");
        flaky.run(retried);

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(retried.id()));
        assertEquals(4, stub.devAttempts, "重新派发后只再做了一次开发，没有把 3 次机会当成用完了");
        assertEquals("FAILED: 编译不过", stub.feedbacks.get(stub.feedbacks.size() - 1), "带着上一次的失败原因接着做");
        assertTrue(chainStateRepository.findByIssue(12L).isEmpty(), "交付后现场清空");
        verify(issueRepository).addComment(eq(12L), eq("runtime"), org.mockito.ArgumentMatchers.contains("交付完成"));
    }

    /** 开发先连着失败、之后再恢复的执行器替身：记下每次开发拿到的上一轮失败原因。 */
    private static final class FlakyDevStub implements ChainExecutor {
        private int failuresLeft;
        int devAttempts;
        final List<String> feedbacks = new java.util.ArrayList<>();

        FlakyDevStub(int failures) {
            this.failuresLeft = failures;
        }

        @Override
        public String produce(String stage, ChainContext ctx) {
            if (!"dev".equals(stage)) {
                return "产物（" + stage + "）";
            }
            devAttempts += 1;
            feedbacks.add(String.valueOf(ctx.state().get("feedback")));
            return failuresLeft-- > 0 ? "FAILED: 编译不过" : "开发完成";
        }

        @Override
        public Delivery deliver(ChainContext ctx) {
            return new Delivery("fix/issue-12", "main", "abc12345", List.of("src/a.js"), "", "回归通过", false, "未推送", null, null);
        }

        @Override
        public String name() {
            return "flaky";
        }

        @Override
        public boolean canModifyCode() {
            return true;
        }
    }

    /** 真执行器的替身：和 PiChainExecutor 一样只能产出文字、改不了代码；记下最后一次拿到的上下文。 */
    private static final class ToollessStub implements ChainExecutor {
        private ChainContext last;

        @Override
        public String produce(String stage, ChainContext ctx) {
            last = ctx;
            return "文本产物（" + stage + "）";
        }

        @Override
        public String name() {
            return "stub";
        }
    }

    /** 带工具的执行器替身：能改代码，交付时给出一份交付物；开发那步可以指定答话；记下最后一次拿到的上下文。 */
    private static class TooledStub implements ChainExecutor {
        private ChainContext last;
        private final Delivery delivery;
        private final String devAnswer;

        TooledStub(Delivery delivery, String devAnswer) {
            this.delivery = delivery;
            this.devAnswer = devAnswer;
        }

        @Override
        public String produce(String stage, ChainContext ctx) {
            last = ctx;
            ctx.report("进度（" + stage + "）");
            return "dev".equals(stage) ? devAnswer : "带工具的产物（" + stage + "）";
        }

        @Override
        public Delivery deliver(ChainContext ctx) {
            return delivery;
        }

        @Override
        public String name() {
            return "stub（带工具）";
        }

        @Override
        public boolean canModifyCode() {
            return true;
        }
    }

    @Test
    @DisplayName("带工具的执行器：拿到项目登记的代码目录；交付评论里有分支、提交号、改动文件和回归结果，issue 置待验收")
    void tooledExecutorDeliversWithEvidence() {
        TooledStub stub = new TooledStub(new ChainExecutor.Delivery("fix/issue-10", "main", "abc1234567",
                List.of("src/merge.js", "src/merge.test.js"), "C:/wt/fix/issue-10", "运行 2 个测试类，用例 12 条，失败 0，错误 0",
                false, "未推送（推送开关关闭）", null, null), "开发完成");
        when(projectRepository.findById("p1")).thenReturn(Optional.of(new Project("p1", "周报助手", null,
                "C:/code/weekly", "main", "root", 1L, 1L, "TEAM")));
        HiSiChainEngine tooled = engineWith(stub);
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, "周报被覆盖")));
        RuntimeRepository.TaskRow first = claimAndRun(10L);
        tooled.run(first);
        gateService.onGateReply(10L, "确认 A");

        RuntimeRepository.TaskRow follow = startByRuntime(runtimeRepository.listQueued().get(0), "platform-builtin-10");
        tooled.run(follow);

        assertEquals(RuntimeRepository.STATUS_SUCCEEDED, taskStatus(follow.id()));
        assertEquals("C:/code/weekly", stub.last.codeRoot(), "项目登记的代码目录要带给执行器");
        assertEquals("#10", stub.last.state().get("issueRef"));
        verify(issueTransitionService).applyStatus(10L, "in_review", "runtime", null);
        for (String expected : List.of("交付完成", "fix/issue-10", "abc12345", "src/merge.js", "用例 12 条")) {
            verify(issueRepository).addComment(eq(10L), eq("runtime"), org.mockito.ArgumentMatchers.contains(expected));
        }
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(follow.id());
        assertTrue(messages.stream().anyMatch(m -> "progress".equals(m.type())), "执行器报的进度写进转录");
        assertTrue(messages.stream().anyMatch(m -> "dev".equals(m.type())) && messages.stream().anyMatch(m -> "test".equals(m.type())));
        assertTrue(chainStateRepository.findByIssue(10L).isEmpty(), "交付后现场清空");
    }

    @Test
    @DisplayName("带工具但做不了（比如项目没登记代码目录）：不重试，如实说明原因，不置待验收")
    void blockedDevelopmentIsReportedWithoutRetries() {
        TooledStub stub = new TooledStub(new ChainExecutor.Delivery("fix/issue-11", "main", "abc", List.of("a.js"), "C:/wt",
                "用例 3 条", false, "", null, null), "BLOCKED: 项目没有登记可用的代码目录");
        HiSiChainEngine tooled = engineWith(stub);
        when(issueRepository.findById(11L)).thenReturn(Optional.of(issue(11L, "空指针")));
        RuntimeRepository.TaskRow first = claimAndRun(11L);
        tooled.run(first);
        gateService.onGateReply(11L, "确认 A");

        RuntimeRepository.TaskRow follow = startByRuntime(runtimeRepository.listQueued().get(0), "platform-builtin-11");
        tooled.run(follow);

        RuntimeRepository.TaskRow done = runtimeRepository.findTaskById(follow.id()).orElseThrow();
        assertEquals(RuntimeRepository.STATUS_FAILED, done.status());
        assertTrue(String.valueOf(done.failureReason()).contains("项目没有登记可用的代码目录"), "原因是执行器说的那个");
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(follow.id());
        assertEquals(1, messages.stream().filter(m -> "dev_blocked".equals(m.type())).count(), "做不了只记一条「开发做不了」");
        assertTrue(messages.stream().noneMatch(m -> "dev_retry".equals(m.type()) || "test".equals(m.type())),
                "做不了就不该带着反馈重试，也不进回归");
        // 最终轮 #11：运行期间 issue 会短暂转「进行中」；不交付就退回待办——除它之外的任何状态都不许转（尤其不是待验收）
        verify(issueTransitionService, never()).applyStatus(any(),
                org.mockito.ArgumentMatchers.argThat((String status) -> !"in_progress".equals(status)), any(), any());
        verify(issueRepository, never()).addComment(eq(11L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("交付完成"));
    }

    @Test
    @DisplayName("决策人取消：任务按已取消收尾，现场保留在当前机位，不交付")
    void cancelRequestStopsTheChain() {
        when(issueRepository.findById(6L)).thenReturn(Optional.of(issue(6L, "取消我")));
        RuntimeRepository.TaskRow first = claimAndRun(6L);
        runTask(first.id());
        gateService.onGateReply(6L, "确认 A");

        RuntimeRepository.TaskRow follow = runtimeRepository.listQueued().get(0);
        RuntimeRepository.TaskRow started = startByRuntime(follow, "platform-builtin-12");
        runtimeRepository.requestCancel(started.id());
        runTask(started.id());

        assertEquals(RuntimeRepository.STATUS_CANCELLED, taskStatus(started.id()));
        verify(issueRepository).addComment(eq(6L), eq("runtime"), org.mockito.ArgumentMatchers.contains("任务已取消"));
        verify(issueRepository, never()).addComment(eq(6L), eq("runtime"),
                org.mockito.ArgumentMatchers.contains("交付完成"));
        // 最终轮 #11：运行期间 issue 会短暂转「进行中」；不交付就退回待办——除它之外的任何状态都不许转（尤其不是待验收）
        verify(issueTransitionService, never()).applyStatus(any(),
                org.mockito.ArgumentMatchers.argThat((String status) -> !"in_progress".equals(status)), any(), any());
        assertEquals(HiSiChainEngine.STAGE_SPEC, chainStateRepository.findByIssue(6L).orElseThrow().stage(),
                "现场保留，重新派发时从这里继续");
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
        AgentRepository.Agent skilled = new AgentRepository(jdbc).create("root", "skilled", null, null, "[\"code-review\"]",
                AgentRepository.ACCESS_TEAM, null, 1);
        // 任务挂在这个智能体名下（不写死 id：setUp 里已经有 9 号智能体，自增号不从 1 开始）
        when(issueRepository.findById(6L)).thenReturn(Optional.of(issue(6L, "技能验证")));
        RuntimeRepository.TaskRow task = runtimeRepository.createTask(skilled.id(), 6L, null);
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
                org.mockito.ArgumentMatchers.contains("合并请求 #42"));
    }
}
