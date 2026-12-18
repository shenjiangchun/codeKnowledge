package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.UserRepository.UserWithPassword;
import com.huawei.hisi.service.AttachmentService;
import com.huawei.hisi.service.IssueTransitionService;
import com.huawei.hisi.service.NotificationService;
import com.huawei.hisi.service.ProjectAccessService;
import com.huawei.hisi.service.WakeupService;
import com.huawei.hisi.runtime.RuntimeGateService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue 控制器权限矩阵（v7.0 M1.3）：成员建单/流转自己负责的 issue；
 * 指派/优先级/标签/列定义仅负责人/管理员；revision 冲突 409。
 */
class IssueControllerTest {

    private IssueRepository issueRepository;
    private ProjectRepository projectRepository;
    private UserRepository userRepository;
    private ProjectAccessService accessService;
    private AttachmentService attachmentService;
    private IssueTransitionService transition;
    private NotificationService notificationService;
    private WakeupService wakeupService;
    private IssueController controller;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        issueRepository = mock(IssueRepository.class);
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        accessService = mock(ProjectAccessService.class);
        attachmentService = mock(AttachmentService.class);
        transition = mock(IssueTransitionService.class);
        notificationService = mock(NotificationService.class);
        wakeupService = mock(WakeupService.class);
        controller = new IssueController(issueRepository, projectRepository, userRepository, accessService, attachmentService, notificationService, wakeupService, transition, mock(RuntimeGateService.class));
        request = mock(HttpServletRequest.class);
        allowAccess();
    }

    private void allowAccess() {
        when(accessService.authorizeRead(any(), eq("p1"))).thenReturn(
                new ProjectAccessService.Grant(ProjectAccessService.Decision.OK,
                        new Project("p1", "demo", null, null, "master", "root", 1L, 1L, "PRIVATE")));
    }

    private void asAdmin() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext("root", "ADMIN"));
    }

    private void asUser(String username, Long userId) {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext(username, "MEMBER"));
        when(userRepository.findByUsername(username))
                .thenReturn(Optional.of(new UserWithPassword(userId, username, "x", "MEMBER", "ACTIVE", 1L)));
    }

    private void approvedMember(String username, Long userId, String role) {
        asUser(username, userId);
        when(projectRepository.findMember("p1", userId)).thenReturn(Optional.of(
                new ProjectMember(1L, "p1", userId, username, role, "APPROVED", 1L)));
    }

    private TeamIssue issue(Long id, Long assigneeId, int revision) {
        return new TeamIssue(id, 1, "p1", "task", "标题", "描述", "todo", "medium",
                assigneeId, "someone", "alice", null, null, null, null, null,
                revision, 1L, 1L, null);
    }

    @Test
    @DisplayName("项目成员可建单；非成员 403")
    void memberCanCreateNonMemberCannot() {
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.create(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(issue(1L, 7L, 1));
        ApiResponse<TeamIssue> ok = controller.create(request, "p1", Map.of("title", "新单"));
        assertEquals(200, ok.getCode());

        asUser("bob", 8L);
        when(projectRepository.findMember("p1", 8L)).thenReturn(Optional.empty());
        ApiResponse<TeamIssue> denied = controller.create(request, "p1", Map.of("title", "越权"));
        assertEquals(403, denied.getCode());
        verify(issueRepository, never()).create(anyString(), anyString(), eq("越权"), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("状态流转：成员限自己负责的 issue；负责人不限")
    void statusFlowOwnershipRule() {
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 9L, 1)));
        ApiResponse<TeamIssue> notOwn = controller.changeStatus(request, "p1", 10L, Map.of("status", "done"));
        assertEquals(403, notOwn.getCode());

        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        when(transition.applyStatus(10L, "in_progress", "alice", 1)).thenReturn(true);
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 2)));
        ApiResponse<TeamIssue> own = controller.changeStatus(request, "p1", 10L, Map.of("status", "in_progress", "revision", 1));
        assertEquals(200, own.getCode());
        verify(transition).applyStatus(10L, "in_progress", "alice", 1);
    }

    @Test
    @DisplayName("状态流转 revision 冲突 409")
    void statusRevisionConflict() {
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 3)));
        when(transition.applyStatus(10L, "done", "alice", 1)).thenReturn(false);
        ApiResponse<TeamIssue> resp = controller.changeStatus(request, "p1", 10L,
                Map.of("status", "done", "revision", 1));
        assertEquals(409, resp.getCode());
    }

    @Test
    @DisplayName("非法状态 400")
    void invalidStatusRejected() {
        asAdmin();
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        ApiResponse<TeamIssue> resp = controller.changeStatus(request, "p1", 10L, Map.of("status", "closed"));
        assertEquals(400, resp.getCode());
    }

    @Test
    @DisplayName("指派/优先级/标签/列定义：普通成员 403，负责人放行")
    void privilegedOpsNeedLeadOrAdmin() {
        approvedMember("alice", 7L, "MEMBER");
        when(projectRepository.isLead("p1", 7L)).thenReturn(false);
        assertEquals(403, controller.assign(request, "p1", 10L, Map.of("assigneeId", 9L)).getCode());
        assertEquals(403, controller.changePriority(request, "p1", 10L, Map.of("priority", "high")).getCode());
        assertEquals(403, controller.setLabels(request, "p1", 10L, Map.of("labelIds", java.util.List.of(1L))).getCode());
        assertEquals(403, controller.createColumn(request, "p1", Map.of("name", "环境", "type", "select")).getCode());

        when(projectRepository.isLead("p1", 7L)).thenReturn(true);
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 9L, 1)));
        when(userRepository.existsById(9L)).thenReturn(true);
        when(issueRepository.setAssignee(eq(10L), anyString(), eq(9L))).thenReturn(true);
        assertEquals(200, controller.assign(request, "p1", 10L, Map.of("assigneeId", 9L)).getCode());
    }

    @Test
    @DisplayName("常规编辑：成员限自己负责，revision 冲突 409，优先级仅负责人可改")
    void editRules() {
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        when(issueRepository.updateCore(eq(10L), anyInt(), anyString(), anyString(), anyString())).thenReturn(true);
        ApiResponse<TeamIssue> ok = controller.update(request, "p1", 10L, Map.of("title", "改标题", "revision", 1));
        assertEquals(200, ok.getCode());

        // 成员改优先级被拒
        ApiResponse<TeamIssue> denied = controller.update(request, "p1", 10L, Map.of("priority", "high"));
        assertEquals(403, denied.getCode());

        // revision 冲突
        when(issueRepository.updateCore(eq(10L), eq(1), anyString(), anyString(), anyString())).thenReturn(false);
        ApiResponse<TeamIssue> conflict = controller.update(request, "p1", 10L, Map.of("title", "改标题", "revision", 1));
        assertEquals(409, conflict.getCode());
    }

    @Test
    @DisplayName("详情返回属性与时间线")
    void detailAssemblesPropertiesAndEvents() {
        asAdmin();
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        when(issueRepository.listProperties(10L)).thenReturn(java.util.List.of());
        when(issueRepository.listEvents(10L)).thenReturn(java.util.List.of());
        ApiResponse<Map<String, Object>> resp = controller.detail(request, "p1", 10L);
        assertEquals(200, resp.getCode());
        assertEquals(10L, ((TeamIssue) resp.getData().get("issue")).id());
    }

    @Test
    @DisplayName("字符串数字入参（全局 Long→String 序列化协议）：labelIds/assigneeId/revision 均可解析")
    void stringNumericInputsAreParsed() {
        asAdmin();
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 3)));
        ApiResponse<TeamIssue> labels = controller.setLabels(request, "p1", 10L,
                Map.of("labelIds", java.util.List.of("2", "3")));
        assertEquals(200, labels.getCode());
        verify(issueRepository).setIssueLabels(10L, java.util.List.of(2L, 3L));

        when(userRepository.existsById(9L)).thenReturn(true);
        when(issueRepository.setAssignee(eq(10L), anyString(), eq(9L))).thenReturn(true);
        assertEquals(200, controller.assign(request, "p1", 10L, Map.of("assigneeId", "9")).getCode());

        when(transition.applyStatus(10L, "done", "root", 3)).thenReturn(true);
        assertEquals(200, controller.changeStatus(request, "p1", 10L,
                Map.of("status", "done", "revision", "3")).getCode());
    }

    @Test
    @DisplayName("评论：成员限自己负责；编辑 revision 冲突 409；非作者编辑 403")
    void commentRules() {
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        when(issueRepository.addComment(10L, "alice", "你好 @bob")).thenReturn(
                new IssueRepository.Comment(1L, 10L, "alice", "你好 @bob", 1, null, 1L));
        ApiResponse<IssueRepository.Comment> added = controller.addComment(request, "p1", 10L, Map.of("body", "你好 @bob"));
        assertEquals(200, added.getCode());
        verify(issueRepository).addComment(10L, "alice", "你好 @bob");

        // 编辑：revision 冲突
        when(issueRepository.findComment(1L)).thenReturn(Optional.of(
                new IssueRepository.Comment(1L, 10L, "alice", "你好 @bob", 2, null, 1L)));
        when(issueRepository.updateComment(1L, 1, "改")).thenReturn(false);
        ApiResponse<IssueRepository.Comment> conflict = controller.updateComment(request, "p1", 10L, 1L,
                Map.of("body", "改", "revision", 1));
        assertEquals(409, conflict.getCode());

        // 非作者编辑
        asUser("bob", 8L);
        when(projectRepository.findMember("p1", 8L)).thenReturn(Optional.of(
                new ProjectMember(2L, "p1", 8L, "bob", "MEMBER", "APPROVED", 1L)));
        when(projectRepository.isLead("p1", 8L)).thenReturn(false);
        ApiResponse<IssueRepository.Comment> denied = controller.updateComment(request, "p1", 10L, 1L,
                Map.of("body", "改", "revision", 2));
        assertEquals(403, denied.getCode());
    }

    @Test
    @DisplayName("评论（2026-12-15 放开）：项目成员在别人负责的 issue 下也能评论；非项目成员 403")
    void anyProjectMemberCanComment() {
        // issue 归 alice（7L），bob（8L）是同项目的普通成员
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        approvedMember("bob", 8L, "MEMBER");
        when(issueRepository.addComment(10L, "bob", "我也遇到了")).thenReturn(
                new IssueRepository.Comment(2L, 10L, "bob", "我也遇到了", 1, null, 1L));

        ApiResponse<IssueRepository.Comment> added = controller.addComment(request, "p1", 10L, Map.of("body", "我也遇到了"));

        assertEquals(200, added.getCode());
        verify(issueRepository).addComment(10L, "bob", "我也遇到了");
        verify(wakeupService).onComment(10L, "bob", "我也遇到了");

        asUser("mallory", 9L);
        when(projectRepository.findMember("p1", 9L)).thenReturn(Optional.empty());
        assertEquals(403, controller.addComment(request, "p1", 10L, Map.of("body", "路人")).getCode());
    }

    @Test
    @DisplayName("认领：没人负责的 issue 成员可以认领；已被别人认领的 409")
    void membersCanClaimUnassignedIssues() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, null, 1)));
        when(issueRepository.setAssignee(eq(10L), eq("bob"), eq(8L))).thenReturn(true);
        approvedMember("bob", 8L, "MEMBER");

        ApiResponse<TeamIssue> claimed = controller.claim(request, "p1", 10L);

        assertEquals(200, claimed.getCode());
        verify(issueRepository).setAssignee(10L, "bob", 8L);
        verify(issueRepository).recordEvent(10L, "bob", "claimed", "null", "8");

        when(issueRepository.findById(11L)).thenReturn(Optional.of(issue(11L, 7L, 1)));
        assertEquals(409, controller.claim(request, "p1", 11L).getCode(), "alice 负责的 issue，bob 不能认领");

        asUser("mallory", 9L);
        when(projectRepository.findMember("p1", 9L)).thenReturn(Optional.empty());
        assertEquals(403, controller.claim(request, "p1", 10L).getCode());
    }

    @Test
    @DisplayName("现在就交给智能体：项目成员、智能体可用才派得出去；忙着的 409；说明留在 issue 上且不走评论接口")
    void dispatchHandsTheIssueToAnAgent() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        approvedMember("bob", 8L, "MEMBER");

        assertEquals(400, controller.dispatch(request, "p1", 10L, Map.of()).getCode(), "没选智能体");
        when(wakeupService.canDispatch(5L, "bob", 8L, false)).thenReturn(false);
        assertEquals(403, controller.dispatch(request, "p1", 10L, Map.of("agentId", 5)).getCode(), "这个智能体 bob 用不了");

        when(wakeupService.canDispatch(5L, "bob", 8L, false)).thenReturn(true);
        when(wakeupService.dispatch(10L, 5L)).thenReturn(null);
        assertEquals(409, controller.dispatch(request, "p1", 10L, Map.of("agentId", 5)).getCode(), "已有排队或运行中的任务");

        when(wakeupService.dispatch(10L, 5L)).thenReturn(new com.huawei.hisi.repository.RuntimeRepository.TaskRow(
                77L, 5L, null, 10L, "queued", null, null, null, null, null, false, null, null, 1L, 1L));
        ApiResponse<Map<String, Object>> dispatched = controller.dispatch(request, "p1", 10L,
                Map.of("agentId", "5", "instruction", "先补单测再改实现"));

        assertEquals(200, dispatched.getCode());
        assertEquals("77", String.valueOf(dispatched.getData().get("taskId")));
        verify(issueRepository).addComment(10L, "bob", "派发给智能体：先补单测再改实现");
        verify(wakeupService, never()).onComment(any(), any(), any());
    }

    @Test
    @DisplayName("描述里 @ 的人也通知：建单时通知一次；同一个人 @ 两次只通知一次；编辑描述只通知新 @ 的人")
    void mentionsInTheDescriptionAreNotified() {
        when(userRepository.findByUsername("bob")).thenReturn(Optional.of(new UserWithPassword(8L, "bob", "x", "MEMBER", "ACTIVE", 1L)));
        when(userRepository.findByUsername("carol")).thenReturn(Optional.of(
                new UserWithPassword(12L, "carol", "x", "MEMBER", "ACTIVE", 1L)));
        approvedMember("alice", 7L, "MEMBER");
        // 控制器走的是带 parentId 的那个重载
        when(issueRepository.create(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(new TeamIssue(30L, 1, "p1", "task", "标题", "请 @bob 和 @bob 看一下", "todo", "medium",
                        null, null, "alice", null, null, null, null, null, 1, 1L, 1L, null));

        controller.create(request, "p1", Map.of("title", "标题", "description", "请 @bob 和 @bob 看一下"));

        verify(notificationService, org.mockito.Mockito.times(1)).notify(eq(8L), eq("MENTION"), eq(30L), any(),
                org.mockito.ArgumentMatchers.contains("alice 在 issue 描述中 @了你"), eq("p1"));

        // 编辑描述：bob 原来就被 @ 过，不再通知；carol 是新 @ 的，通知
        when(issueRepository.findById(30L)).thenReturn(Optional.of(new TeamIssue(30L, 1, "p1", "task", "标题",
                "请 @bob 和 @bob 看一下", "todo", "medium", null, null, "alice", null, null, null, null, null, 1, 1L, 1L, null)));
        when(issueRepository.updateCore(eq(30L), anyInt(), anyString(), anyString(), anyString())).thenReturn(true);
        controller.update(request, "p1", 30L, Map.of("description", "请 @bob 和 @carol 看一下", "revision", 1));

        verify(notificationService, org.mockito.Mockito.times(1)).notify(eq(12L), eq("MENTION"), eq(30L), any(),
                org.mockito.ArgumentMatchers.contains("alice 在 issue 描述中 @了你"), eq("p1"));
        verify(notificationService, org.mockito.Mockito.times(1)).notify(eq(8L), eq("MENTION"), eq(30L), any(), anyString(), eq("p1"));
    }

    @Test
    @DisplayName("评论里 @ 的人只通知一次；@ 自己不通知")
    void mentionsInACommentAreDeduplicated() {
        when(userRepository.findByUsername("bob")).thenReturn(Optional.of(new UserWithPassword(8L, "bob", "x", "MEMBER", "ACTIVE", 1L)));
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        when(issueRepository.addComment(eq(10L), eq("alice"), anyString())).thenReturn(
                new IssueRepository.Comment(3L, 10L, "alice", "x", 1, null, 1L));

        controller.addComment(request, "p1", 10L, Map.of("body", "@bob @alice 再看一眼 @bob"));

        verify(notificationService, org.mockito.Mockito.times(1)).notify(eq(8L), eq("MENTION"), eq(10L), any(),
                org.mockito.ArgumentMatchers.contains("在评论中 @了你"), eq("p1"));
        verify(notificationService, org.mockito.Mockito.times(1)).notify(any(), any(), any(), any(), any(), any());
    }
}
