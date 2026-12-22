package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 团队任务转录读接口（v7.0 会话页补齐）：权限 = 管理员 / 任务绑定 issue 的项目成员。
 */
class TeamTaskControllerTest {

    private RuntimeRepository runtimeRepository;
    private IssueRepository issueRepository;
    private ProjectRepository projectRepository;
    private UserRepository userRepository;
    private AgentRepository agentRepository;
    private com.huawei.hisi.runtime.AgentRunIssueStatus issueStatus;
    private TeamTaskController controller;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        this.jdbc = jdbc;
        for (String ddl : List.of(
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
                """)) {
            jdbc.execute(ddl);
        }
        jdbc.execute("""
                CREATE TABLE team_runtime (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT, version TEXT, token_hash TEXT,
                    status TEXT NOT NULL DEFAULT 'ONLINE', last_seen_at INTEGER, token_expires_at INTEGER, location TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        runtimeRepository = new RuntimeRepository(jdbc);
        issueRepository = mock(IssueRepository.class);
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        agentRepository = mock(AgentRepository.class);
        issueStatus = mock(com.huawei.hisi.runtime.AgentRunIssueStatus.class);
        controller = new TeamTaskController(runtimeRepository, issueRepository, projectRepository, userRepository,
                agentRepository, issueStatus);
    }

    private java.util.Map<?, ?> rowOfTask(Long taskId) {
        for (Object row : (List<?>) controller.list(request("root", true), null, null).getData()) {
            if (((Number) ((java.util.Map<?, ?>) row).get("taskId")).longValue() == taskId) {
                return (java.util.Map<?, ?>) row;
            }
        }
        throw new AssertionError("任务列表里没有任务 " + taskId);
    }

    @Test
    @DisplayName("任务行带智能体名、执行位置名和排队原因（并发已满 / 马上开始 / 执行位置离线 / 智能体没了）；不在排队中的没有排队原因")
    void taskRowsCarryAgentRuntimeAndQueueReason() {
        RuntimeRepository.RuntimeRow platform = runtimeRepository.createRuntime("root", "platform-builtin", "7.0.0", "h", 0, "platform");
        RuntimeRepository.RuntimeRow laptop = runtimeRepository.createRuntime("zhaolei", "赵雷的笔记本", "7.0.0", "h", 0, "local");
        AgentRepository.Agent solo = new AgentRepository.Agent(5L, "root", "周报助手开发智能体", null, null, null,
                "TEAM", platform.id(), 1, 1L, 1L);
        when(agentRepository.findById(5L)).thenReturn(Optional.of(solo));
        // 这个智能体并发上限是 1，已经有一个在平台上跑
        RuntimeRepository.TaskRow running = runtimeRepository.createTask(5L, null, null);
        long now = System.currentTimeMillis() / 1000;
        assertTrue(runtimeRepository.claim(running.id(), platform.id(), now, now + 600));
        runtimeRepository.setStatus(running.id(), RuntimeRepository.STATUS_RUNNING, null);
        RuntimeRepository.TaskRow queued = runtimeRepository.createTask(5L, null, null);

        java.util.Map<?, ?> runningRow = rowOfTask(running.id());
        assertEquals("周报助手开发智能体", runningRow.get("agentName"));
        assertEquals("platform-builtin", runningRow.get("runtimeName"));
        assertEquals("", runningRow.get("queueReason"), "不在排队中的没有排队原因");
        java.util.Map<?, ?> queuedRow = rowOfTask(queued.id());
        assertEquals("周报助手开发智能体", queuedRow.get("agentName"));
        assertEquals("platform-builtin", queuedRow.get("runtimeName"), "排队中的还没人认领：显示智能体绑定的执行位置");
        assertTrue(String.valueOf(queuedRow.get("queueReason")).contains("同时最多跑 1 个任务"), String.valueOf(queuedRow.get("queueReason")));

        runtimeRepository.setStatus(running.id(), RuntimeRepository.STATUS_SUCCEEDED, null);
        assertEquals("排队中，马上开始", rowOfTask(queued.id()).get("queueReason"));

        when(agentRepository.findById(6L)).thenReturn(Optional.of(new AgentRepository.Agent(6L, "root", "绑定笔记本的智能体",
                null, null, null, "TEAM", laptop.id(), 1, 1L, 1L)));
        RuntimeRepository.TaskRow onLaptop = runtimeRepository.createTask(6L, null, null);
        assertTrue(String.valueOf(rowOfTask(onLaptop.id()).get("queueReason")).startsWith("等执行位置「赵雷的笔记本」来认领"));
        runtimeRepository.markOffline(laptop.id());
        assertEquals("执行位置「赵雷的笔记本」离线，它上线后才会开始", rowOfTask(onLaptop.id()).get("queueReason"));
        assertEquals("赵雷的笔记本", rowOfTask(onLaptop.id()).get("runtimeName"));

        RuntimeRepository.TaskRow orphan = runtimeRepository.createTask(99L, null, null);
        java.util.Map<?, ?> orphanRow = rowOfTask(orphan.id());
        assertEquals(null, orphanRow.get("agentName"));
        assertTrue(String.valueOf(orphanRow.get("queueReason")).startsWith("智能体已不存在"));
    }

    private MockHttpServletRequest request(String username, boolean admin) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        SecurityContext ctx = new SecurityContext(username, admin ? "ADMIN" : "MEMBER");
        req.setAttribute(SecurityContext.ATTR_NAME, ctx);
        return req;
    }

    private RuntimeRepository.TaskRow taskWithIssue(Long issueId) {
        return runtimeRepository.createTask(1L, issueId, null);
    }

    @Test
    @DisplayName("任务绑定 issue：项目成员可读转录；非成员 403")
    void memberOfIssueProjectCanRead() {
        RuntimeRepository.TaskRow task = taskWithIssue(10L);
        runtimeRepository.appendMessage(task.id(), 1, "text", "第一段", false, null);
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(7L, "alice", "x", "MEMBER", "ACTIVE", 1L)));
        when(issueRepository.findById(10L)).thenReturn(Optional.of(
                new com.huawei.hisi.model.TeamIssue(10L, 1, "p1", "task", "标题", null, "in_progress", "medium",
                        null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of())));
        when(projectRepository.findMember("p1", 7L)).thenReturn(Optional.of(
                new ProjectMember(1L, "p1", 7L, "alice", "MEMBER", "APPROVED", 1L)));

        ApiResponse<?> resp = controller.messages(request("alice", false), task.id());
        assertEquals(200, resp.getCode(), "成员可读");
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) resp.getData();
        assertEquals(1, ((List<?>) data.get("messages")).size());

        when(projectRepository.findMember("p1", 8L)).thenReturn(Optional.empty());
        when(userRepository.findByUsername("mallory")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(8L, "mallory", "x", "MEMBER", "ACTIVE", 1L)));
        ApiResponse<?> denied = controller.messages(request("mallory", false), task.id());
        assertEquals(403, denied.getCode(), "非成员 403");
    }

    @Test
    @DisplayName("无 issue 的任务仅管理员；任务不存在 404")
    void unboundTaskAdminOnly() {
        RuntimeRepository.TaskRow task = taskWithIssue(null);
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(7L, "alice", "x", "MEMBER", "ACTIVE", 1L)));
        assertEquals(403, controller.messages(request("alice", false), task.id()).getCode());
        assertEquals(200, controller.messages(request("root", true), task.id()).getCode());
        assertEquals(404, controller.messages(request("root", true), 999L).getCode());
    }

    @Test
    @DisplayName("任务列表：成员只见自己项目的任务，管理员全员")
    void taskListVisibility() {
        RuntimeRepository.TaskRow t1 = taskWithIssue(10L);
        taskWithIssue(11L);
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(7L, "alice", "x", "MEMBER", "ACTIVE", 1L)));
        when(issueRepository.findById(10L)).thenReturn(Optional.of(
                new com.huawei.hisi.model.TeamIssue(10L, 1, "p1", "task", "A", null, "todo", "medium",
                        null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of())));
        when(issueRepository.findById(11L)).thenReturn(Optional.of(
                new com.huawei.hisi.model.TeamIssue(11L, 2, "p2", "task", "B", null, "todo", "medium",
                        null, null, "bob", null, null, null, null, null, 1, 1L, 1L, List.of())));
        when(projectRepository.findMember("p1", 7L)).thenReturn(Optional.of(
                new ProjectMember(1L, "p1", 7L, "alice", "MEMBER", "APPROVED", 1L)));
        when(projectRepository.findMember("p2", 7L)).thenReturn(Optional.empty());

        ApiResponse<?> aliceList = controller.list(request("alice", false), null, null);
        assertEquals(200, aliceList.getCode());
        assertEquals(1, ((List<?>) aliceList.getData()).size(), "alice 只见 p1 任务");
        ApiResponse<?> rootList = controller.list(request("root", true), null, null);
        assertEquals(2, ((List<?>) rootList.getData()).size(), "root 全员");
        assertEquals(1, ((List<?>) controller.list(request("root", true), null, 11L).getData()).size(), "按 issue 过滤");
    }

    private java.util.Map<?, ?> rowOf(Long issueId) {
        List<?> rows = (List<?>) controller.list(request("root", true), null, issueId).getData();
        assertEquals(1, rows.size());
        return (java.util.Map<?, ?>) rows.get(0);
    }

    @Test
    @DisplayName("任务列表每行带阶段与进度：取转录里最后一条阶段消息，过程说明不算；失败有自己的状态名和原因")
    void taskRowsCarryStageAndProgress() {
        RuntimeRepository.TaskRow task = taskWithIssue(10L);
        runtimeRepository.appendMessage(task.id(), 1, "evidence", "取证完成", false, null);
        runtimeRepository.appendMessage(task.id(), 2, "plan", "方案", false, null);
        runtimeRepository.appendMessage(task.id(), 3, "gate", "等待决策", false, null);
        runtimeRepository.appendMessage(task.id(), 4, "progress", "读代码中", false, null);

        java.util.Map<?, ?> row = rowOf(10L);

        assertEquals(task.id().longValue(), ((Number) row.get("taskId")).longValue());
        assertEquals("gate", row.get("stage"));
        assertEquals("等待决策", row.get("stageLabel"));
        assertEquals(35, row.get("progress"));
        assertEquals(false, row.get("cancelRequested"));

        runtimeRepository.setStatus(task.id(), RuntimeRepository.STATUS_FAILED, "LLM 产出无效（方案）");
        java.util.Map<?, ?> failed = rowOf(10L);
        assertEquals("failed", failed.get("stage"));
        assertEquals("失败", failed.get("stageLabel"));
        assertEquals("LLM 产出无效（方案）", failed.get("failureReason"));

        taskWithIssue(12L);
        java.util.Map<?, ?> fresh = rowOf(12L);
        assertEquals("queued", fresh.get("stage"));
        assertEquals("排队中", fresh.get("stageLabel"));
        assertEquals(0, fresh.get("progress"));
    }

    @Test
    @DisplayName("取消：排队中的直接取消；运行中的置取消请求位；已结束的 409；重试给失败任务重新排一个")
    void cancelAndRetry() {
        RuntimeRepository.TaskRow queued = taskWithIssue(null);
        assertEquals(200, controller.cancel(request("root", true), queued.id()).getCode());
        assertEquals(RuntimeRepository.STATUS_CANCELLED, runtimeRepository.findTaskById(queued.id()).orElseThrow().status());
        assertEquals(403, controller.cancel(request("alice", false), queued.id()).getCode(), "无 issue 的任务成员无权操作");

        RuntimeRepository.TaskRow running = taskWithIssue(null);
        jdbc.update("UPDATE team_task SET status = 'running' WHERE id = ?", running.id());
        assertEquals(200, controller.cancel(request("root", true), running.id()).getCode());
        RuntimeRepository.TaskRow marked = runtimeRepository.findTaskById(running.id()).orElseThrow();
        assertTrue(marked.cancelRequested(), "运行中的只置请求位，由运行时收尾");
        assertEquals(RuntimeRepository.STATUS_RUNNING, marked.status());

        assertEquals(409, controller.cancel(request("root", true), queued.id()).getCode(), "已取消的不能再取消");
        assertEquals(409, controller.retry(request("root", true), running.id()).getCode(), "运行中的不能重试");

        when(agentRepository.findById(1L)).thenReturn(Optional.of(liveAgent(1L)));
        ApiResponse<?> retried = controller.retry(request("root", true), queued.id());
        assertEquals(200, retried.getCode());
        assertEquals(RuntimeRepository.STATUS_QUEUED, ((java.util.Map<?, ?>) retried.getData()).get("status"));
        Long newId = ((Number) ((java.util.Map<?, ?>) retried.getData()).get("taskId")).longValue();
        assertEquals(queued.id(), runtimeRepository.findTaskById(newId).orElseThrow().priorTaskId(), "新任务的 prior 指向原任务");
        assertEquals(1L, runtimeRepository.findTaskById(newId).orElseThrow().agentId());
    }

    @Test
    @DisplayName("同一个智能体在这个 issue 上已经有排队或运行中的任务时不重复排")
    void retryIsRefusedWhileAnotherTaskIsBusy() {
        when(agentRepository.findById(1L)).thenReturn(Optional.of(liveAgent(1L)));   // taskWithIssue 建的任务都挂在 1 号智能体名下
        RuntimeRepository.TaskRow first = taskWithIssue(20L);
        jdbc.update("UPDATE team_task SET status = 'failed' WHERE id = ?", first.id());
        assertEquals(200, controller.retry(request("root", true), first.id()).getCode(), "第一次重试：排上");
        RuntimeRepository.TaskRow second = taskWithIssue(20L);
        jdbc.update("UPDATE team_task SET status = 'cancelled' WHERE id = ?", second.id());
        ApiResponse<?> refused = controller.retry(request("root", true), second.id());
        assertEquals(409, refused.getCode(), "同一个智能体在这个 issue 上已经有排队中的任务");
    }

    @Test
    @DisplayName("智能体已被删除的任务不能重新排队（否则又多一条永远没人认领的任务），提示里说怎么办；智能体还在的照常")
    void retryRefusedWhenTheAgentWasDeleted() {
        RuntimeRepository.TaskRow cancelled = taskWithIssue(null);
        jdbc.update("UPDATE team_task SET status = 'cancelled' WHERE id = ?", cancelled.id());

        ApiResponse<?> refused = controller.retry(request("root", true), cancelled.id());
        assertEquals(409, refused.getCode());
        assertTrue(String.valueOf(refused.getMessage()).contains("智能体已被删除"), String.valueOf(refused.getMessage()));
        assertTrue(String.valueOf(refused.getMessage()).contains("重新派给一个智能体"));
        assertEquals(1, runtimeRepository.listAllTasks().size(), "没有新建任务");

        when(agentRepository.findById(1L)).thenReturn(Optional.of(liveAgent(1L)));
        assertEquals(200, controller.retry(request("root", true), cancelled.id()).getCode(), "智能体还在：照常重新排队");
        assertEquals(2, runtimeRepository.listAllTasks().size());
    }

    private static AgentRepository.Agent liveAgent(long id) {
        return new AgentRepository.Agent(id, "root", "智能体" + id, null, null, null, "TEAM", null, 1, 1L, 1L);
    }

    @Test
    @DisplayName("最终轮 #9：等决策的任务显示「等待决策」；决策落下后显示结论（方案已确认 / 已驳回），不是「已被取代」")
    void aGateTaskShowsWaitingThenTheDecision() {
        RuntimeRepository.TaskRow task = taskWithIssue(30L);
        runtimeRepository.appendMessage(task.id(), 1, "plan", "方案", false, null);
        runtimeRepository.appendMessage(task.id(), 2, "gate", "人工门等待决策", false, null);
        runtimeRepository.appendMessage(task.id(), 3, "answer", "答复", false, null);
        jdbc.update("UPDATE team_task SET status = ? WHERE id = ?", RuntimeRepository.STATUS_WAITING_DECISION, task.id());

        java.util.Map<?, ?> waiting = rowOf(30L);
        assertEquals(RuntimeRepository.STATUS_WAITING_DECISION, waiting.get("status"));
        assertEquals("等待决策", waiting.get("stageLabel"), "等决策期间：阶段名就是等待决策（答复追问之后也一样）");
        assertEquals(false, waiting.get("stuck"), "等人拍板不是卡住");

        // 决策人确认：补一条决策说明，任务按成功收尾
        runtimeRepository.appendMessage(task.id(), 4, RuntimeRepository.MESSAGE_DECISION, "方案已确认 · 后续见任务 #57", false, null);
        runtimeRepository.setStatus(task.id(), RuntimeRepository.STATUS_SUCCEEDED, null);
        java.util.Map<?, ?> decided = rowOf(30L);
        assertEquals("方案已确认 · 后续见任务 #57", decided.get("stageLabel"));
        assertEquals("answer", decided.get("stage"), "阶段仍是人工门那一段，进度不变");
        assertEquals(35, decided.get("progress"));
        assertEquals(true, decided.get("decision"));
    }

    @Test
    @DisplayName("最终轮 #9：取消等决策的任务 = 放弃这个方案：直接取消（没有运行线程在读取消位），issue 退回待办、现场清掉")
    void cancellingAWaitingDecisionTaskAbandonsThePlan() {
        RuntimeRepository.TaskRow task = taskWithIssue(31L);
        jdbc.update("UPDATE team_task SET status = ? WHERE id = ?", RuntimeRepository.STATUS_WAITING_DECISION, task.id());

        assertEquals(200, controller.cancel(request("root", true), task.id()).getCode());

        RuntimeRepository.TaskRow after = runtimeRepository.findTaskById(task.id()).orElseThrow();
        assertEquals(RuntimeRepository.STATUS_CANCELLED, after.status());
        assertEquals(false, after.cancelRequested());
        org.mockito.Mockito.verify(issueStatus).abandon(31L);
    }

    @Test
    @DisplayName("最终轮 #12：任务行带最近活动、当前阶段的步骤数；运行中太久没动静标记「可能卡住」")
    void rowsCarryActivityAndFlagStuckRuns() {
        RuntimeRepository.TaskRow task = taskWithIssue(32L);
        jdbc.update("UPDATE team_task SET status = 'running', started_at = ? WHERE id = ?",
                System.currentTimeMillis() / 1000 - 3000, task.id());
        runtimeRepository.appendMessage(task.id(), 1, "test", "正在回归：运行测试", false, null);
        runtimeRepository.appendMessage(task.id(), 2, "progress", "mvn test -pl api", false, null);
        runtimeRepository.appendMessage(task.id(), 3, "progress", "Running UserControllerTest", false, null);
        runtimeRepository.appendMessage(task.id(), 4, "progress", "Tests run: 12, Failures: 0\n最后一行", false, null);
        // 最后一条消息是 40 分钟前，心跳也没再跳
        long stale = System.currentTimeMillis() / 1000 - 2400;
        jdbc.update("UPDATE team_task_message SET created_at = ? WHERE task_id = ?", stale, task.id());
        runtimeRepository.heartbeatTask(task.id(), stale);

        java.util.Map<?, ?> stuck = rowOf(32L);
        assertEquals(true, stuck.get("stuck"));
        assertTrue(((Number) stuck.get("idleSeconds")).longValue() >= 2400, String.valueOf(stuck.get("idleSeconds")));
        assertEquals(3, stuck.get("stepsInStage"), "回归阶段里执行器报告了 3 条过程说明");
        assertEquals("Tests run: 12, Failures: 0 最后一行", stuck.get("lastMessage"), "摘要压成一行");
        assertEquals(stale, ((Number) stuck.get("lastActivityAt")).longValue());

        // 有新的过程说明就不算卡住
        runtimeRepository.appendMessage(task.id(), 5, "progress", "Tests run: 56, Failures: 0", false, null);
        java.util.Map<?, ?> active = rowOf(32L);
        assertEquals(false, active.get("stuck"));
        assertEquals(4, active.get("stepsInStage"));
        assertEquals("Tests run: 56, Failures: 0", active.get("lastMessage"));
    }

    @Test
    @DisplayName("最终轮 #12：只有运行中的任务会被标记卡住；排队 / 等决策 / 已结束的不标")
    void onlyRunningTasksCanBeStuck() {
        RuntimeRepository.TaskRow queued = taskWithIssue(null);
        assertEquals(false, rowOfTask(queued.id()).get("stuck"));
    }
}
