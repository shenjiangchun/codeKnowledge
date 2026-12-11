package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.ProjectMember;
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
    private TeamTaskController controller;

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
                    type TEXT NOT NULL, content TEXT, output_truncated INTEGER DEFAULT 0, content_full TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (task_id, seq))
                """)) {
            jdbc.execute(ddl);
        }
        runtimeRepository = new RuntimeRepository(jdbc);
        issueRepository = mock(IssueRepository.class);
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        controller = new TeamTaskController(runtimeRepository, issueRepository, projectRepository, userRepository);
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

        ApiResponse<?> aliceList = controller.list(request("alice", false), null);
        assertEquals(200, aliceList.getCode());
        assertEquals(1, ((List<?>) aliceList.getData()).size(), "alice 只见 p1 任务");
        ApiResponse<?> rootList = controller.list(request("root", true), null);
        assertEquals(2, ((List<?>) rootList.getData()).size(), "root 全员");
    }
}
