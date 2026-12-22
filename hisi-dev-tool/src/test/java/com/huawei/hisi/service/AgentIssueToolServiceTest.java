package com.huawei.hisi.service;

import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * agent 的 issue 工具（v7.0 M2.8）：任务令牌身份下的 issue 操作 + 越权拒绝。
 */
class AgentIssueToolServiceTest {

    private IssueRepository issueRepository;
    private WakeupService wakeupService;
    private AgentRepository agentRepository;
    private IssueTransitionService issueTransitionService;
    private RuntimeRepository runtimeRepository;
    private AgentIssueToolService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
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
        runtimeRepository = new RuntimeRepository(jdbc);
        issueRepository = mock(IssueRepository.class);
        wakeupService = mock(WakeupService.class);
        agentRepository = mock(AgentRepository.class);
        issueTransitionService = mock(IssueTransitionService.class);
        service = new AgentIssueToolService(issueRepository, wakeupService, agentRepository,
                runtimeRepository, issueTransitionService);
    }

    private RuntimeRepository.TaskRow task(Long issueId) {
        return runtimeRepository.createTask(9L, issueId, null);
    }

    private TeamIssue issue(Long id) {
        return new TeamIssue(id, 1, "p1", "task", "标题", null, "todo", "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
    }

    @Test
    @DisplayName("越权：issue_get 目标非本运行绑定 → ACCESS_DENIED（不触达任何写操作）")
    void crossIssueDenied() {
        RuntimeRepository.TaskRow task = task(1L);
        assertEquals(AgentIssueToolService.ToolResult.ACCESS_DENIED,
                service.issueGet(task, 2L).result());
        assertEquals(AgentIssueToolService.ToolResult.ACCESS_DENIED,
                service.issueGet(task, 999L).result());
        verify(issueRepository, never()).addComment(anyLong(), anyString(), anyString());
        verify(issueTransitionService, never()).applyStatus(anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("未绑定 issue 的运行不可用 issue 工具")
    void unboundTaskDenied() {
        RuntimeRepository.TaskRow task = task(null);
        assertEquals(AgentIssueToolService.ToolResult.ACCESS_DENIED, service.issueGet(task, null).result());
    }

    @Test
    @DisplayName("issue_get：绑定 issue 返回明细")
    void issueGetOwnIssue() {
        RuntimeRepository.TaskRow task = task(1L);
        when(issueRepository.findById(1L)).thenReturn(Optional.of(issue(1L)));
        when(issueRepository.listProperties(1L)).thenReturn(List.of());
        when(issueRepository.listEvents(1L)).thenReturn(List.of());
        when(issueRepository.listComments(1L)).thenReturn(List.of());

        AgentIssueToolService.ToolOutcome outcome = service.issueGet(task, null);
        assertEquals(AgentIssueToolService.ToolResult.OK, outcome.result());
    }

    @Test
    @DisplayName("issue_comment：作者取 agent 属主，并走评论唤醒钩子")
    void commentAsAgentOwner() {
        RuntimeRepository.TaskRow task = task(1L);
        when(issueRepository.findById(1L)).thenReturn(Optional.of(issue(1L)));
        when(agentRepository.findById(9L)).thenReturn(Optional.of(
                new AgentRepository.Agent(9L, "bob", "a", null, null, null, "OWNER", null, 1, 1L, 1L)));
        when(issueRepository.addComment(eq(1L), eq("bob"), eq("我来汇报进展")))
                .thenReturn(new IssueRepository.Comment(1L, 1L, "bob", "我来汇报进展", 1, null, 1L));

        AgentIssueToolService.ToolOutcome outcome = service.issueComment(task, "我来汇报进展");
        assertEquals(AgentIssueToolService.ToolResult.OK, outcome.result());
        verify(wakeupService).onComment(1L, "bob", "我来汇报进展");
    }

    @Test
    @DisplayName("issue_set_status：非法状态 400；合法走流转服务")
    void setStatus() {
        RuntimeRepository.TaskRow task = task(1L);
        when(issueRepository.findById(1L)).thenReturn(Optional.of(issue(1L)));
        when(agentRepository.findById(9L)).thenReturn(Optional.of(
                new AgentRepository.Agent(9L, "bob", "a", null, null, null, "OWNER", null, 1, 1L, 1L)));
        assertEquals(AgentIssueToolService.ToolResult.BAD_REQUEST,
                service.issueSetStatus(task, "closed").result());
        when(issueTransitionService.applyStatus(anyLong(), anyString(), anyString(), any()))
                .thenReturn(true);
        assertEquals(AgentIssueToolService.ToolResult.OK,
                service.issueSetStatus(task, "in_progress").result());
        verify(issueTransitionService).applyStatus(1L, "in_progress", "agent:bob", null);
    }

    @Test
    @DisplayName("issue_wakeup：创建成功/上限拒绝")
    void wakeup() {
        RuntimeRepository.TaskRow task = task(1L);
        when(issueRepository.findById(1L)).thenReturn(Optional.of(issue(1L)));
        when(wakeupService.create(1L, "comment", "{}", null, 9L))
                .thenReturn(new com.huawei.hisi.repository.WakeupRepository.Wakeup(
                        1L, 1L, "comment", "{}", null, 9L, true, null, 1L));
        assertEquals(AgentIssueToolService.ToolResult.OK,
                service.issueWakeup(task, "comment", "{}", 9L).result());
        when(wakeupService.create(1L, "comment", "{}", null, 9L))
                .thenThrow(new IllegalArgumentException("每 issue 最多 32 条唤醒规则"));
        assertEquals(AgentIssueToolService.ToolResult.BAD_REQUEST,
                service.issueWakeup(task, "comment", "{}", 9L).result());
    }

    @Test
    @DisplayName("run_log：返回任务状态与转录消息")
    void runLog() {
        RuntimeRepository.TaskRow task = task(1L);
        runtimeRepository.appendMessage(task.id(), 1, "text", "第一段", false, null);
        runtimeRepository.appendMessage(task.id(), 2, "tool_use", "工具调用", false, null);
        AgentIssueToolService.ToolOutcome outcome = service.runLog(task);
        assertEquals(AgentIssueToolService.ToolResult.OK, outcome.result());
        assertEquals(2, ((java.util.Map<?, ?>) outcome.data()).get("messages")
                instanceof List<?> list ? list.size() : -1);
    }
}
