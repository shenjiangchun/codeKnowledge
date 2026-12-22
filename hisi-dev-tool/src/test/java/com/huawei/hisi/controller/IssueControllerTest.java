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
        controller = new IssueController(issueRepository, projectRepository, userRepository, accessService, attachmentService, notificationService, wakeupService, transition, mock(RuntimeGateService.class), mock(com.huawei.hisi.service.TeamProjectRepositoryService.class));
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
    @DisplayName("最终轮 #20：建单可以直接指定负责人；指定的人不存在时 400，不建单")
    void creatingWithAnAssigneeChecksThePersonExists() {
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.create(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(issue(2L, 9L, 1));
        when(userRepository.existsById(9L)).thenReturn(true);

        ApiResponse<TeamIssue> ok = controller.create(request, "p1", Map.of("title", "有人负责", "assigneeId", 9));
        assertEquals(200, ok.getCode());
        verify(issueRepository).create(anyString(), anyString(), eq("有人负责"), any(), anyString(), anyString(), eq(9L), any());

        ApiResponse<TeamIssue> bad = controller.create(request, "p1", Map.of("title", "查无此人", "assigneeId", 99));
        assertEquals(400, bad.getCode());
        verify(issueRepository, never()).create(anyString(), anyString(), eq("查无此人"), any(), anyString(), anyString(), any(), any());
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

    private TeamIssue inReview(Long id, Long assigneeId) {
        return new TeamIssue(id, 1, "p1", "task", "标题", "描述", "in_review", "medium",
                assigneeId, "someone", "alice", null, null, null, null, null, 1, 1L, 1L, null);
    }

    @Test
    @DisplayName("最终轮 #10：详情带当前登录人的权限——能改什么、不能改的原因；页面据此把下拉置灰并说明")
    void detailCarriesPermissionsAndWhyTheyAreLocked() {
        // bob：项目成员，但 issue 归 alice，也不是项目负责人
        approvedMember("bob", 8L, "MEMBER");
        when(projectRepository.isLead("p1", 8L)).thenReturn(false);
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        when(issueRepository.listProperties(10L)).thenReturn(java.util.List.of());
        when(issueRepository.listEvents(10L)).thenReturn(java.util.List.of());

        Map<?, ?> locked = (Map<?, ?>) controller.detail(request, "p1", 10L).getData().get("permissions");
        assertEquals(false, locked.get("status"));
        assertEquals(false, locked.get("priority"));
        assertEquals(false, locked.get("assignee"));
        assertEquals(false, locked.get("review"), "不是提单人 / 负责人 / 项目负责人：不能评审");
        assertEquals("仅自己负责的 issue 可流转状态（负责人/管理员不限）", locked.get("statusLockedReason"));
        assertEquals("优先级仅负责人/管理员可改", locked.get("priorityLockedReason"));

        // alice：负责人（也是提单人）；issue 还在待办
        approvedMember("alice", 7L, "MEMBER");
        when(projectRepository.isLead("p1", 7L)).thenReturn(false);
        Map<?, ?> owner = (Map<?, ?>) controller.detail(request, "p1", 10L).getData().get("permissions");
        assertEquals(true, owner.get("status"));
        assertEquals(false, owner.get("priority"), "负责人能流转状态；优先级只有项目负责人 / 管理员能改");
        assertEquals("", owner.get("statusLockedReason"));
        assertEquals(false, owner.get("review"), "待办状态没有可评审的东西");

        when(issueRepository.findById(11L)).thenReturn(Optional.of(inReview(11L, 7L)));
        when(issueRepository.listProperties(11L)).thenReturn(java.util.List.of());
        when(issueRepository.listEvents(11L)).thenReturn(java.util.List.of());
        assertEquals(true, ((Map<?, ?>) controller.detail(request, "p1", 11L).getData().get("permissions")).get("review"),
                "待验收 + 提单人 / 负责人：可以评审");
    }

    @Test
    @DisplayName("最终轮 #10：评审通过 → 完成；驳回必须写原因 → 回到进行中，原因留在评论里；非评审人 / 非待验收被拒")
    void reviewApprovesOrRejectsWithAReason() {
        approvedMember("bob", 8L, "MEMBER");
        when(projectRepository.isLead("p1", 8L)).thenReturn(false);
        when(issueRepository.findById(10L)).thenReturn(Optional.of(inReview(10L, 7L)));
        assertEquals(403, controller.review(request, "p1", 10L, Map.of("action", "approve")).getCode(), "不是评审人");

        approvedMember("alice", 7L, "MEMBER");
        when(projectRepository.isLead("p1", 7L)).thenReturn(false);
        assertEquals(400, controller.review(request, "p1", 10L, Map.of("action", "reject")).getCode(), "驳回要写原因");
        assertEquals(400, controller.review(request, "p1", 10L, Map.of("action", "maybe")).getCode());

        when(transition.applyStatus(10L, "in_progress", "alice", null)).thenReturn(true);
        assertEquals(200, controller.review(request, "p1", 10L, Map.of("action", "reject", "comment", "边界没处理")).getCode());
        verify(issueRepository).addComment(10L, "alice", "评审驳回：边界没处理");

        when(transition.applyStatus(11L, "done", "alice", null)).thenReturn(true);
        when(issueRepository.findById(11L)).thenReturn(Optional.of(inReview(11L, 7L)));
        assertEquals(200, controller.review(request, "p1", 11L, Map.of("action", "approve", "comment", "可以上线")).getCode());
        verify(issueRepository).addComment(11L, "alice", "评审通过：可以上线");

        // 待办状态的 issue 没有可评审的东西
        when(issueRepository.findById(12L)).thenReturn(Optional.of(issue(12L, 7L, 1)));
        assertEquals(409, controller.review(request, "p1", 12L, Map.of("action", "approve")).getCode());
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
    @DisplayName("最终轮 #8：@ 了智能体却没有规则会唤醒它——评论照发，返回里带「它不会动」的提示和能不能直接派")
    void mentioningAnAgentNoRuleWouldWakeReturnsAHint() {
        when(issueRepository.findById(10L)).thenReturn(Optional.of(issue(10L, 7L, 1)));
        approvedMember("alice", 7L, "MEMBER");
        when(issueRepository.addComment(10L, "alice", "@研发助手 帮我看看")).thenReturn(
                new IssueRepository.Comment(4L, 10L, "alice", "@研发助手 帮我看看", 1, null, 1L));
        when(wakeupService.unarmedMention(10L, "alice", "@研发助手 帮我看看")).thenReturn(
                new com.huawei.hisi.repository.AgentRepository.Agent(
                        5L, "zhaolei", "研发助手", null, null, null, "PROJECT", null, 1, null, null));
        when(wakeupService.canDispatch(5L, "alice", 7L, false)).thenReturn(true);

        ApiResponse<IssueRepository.Comment> added =
                controller.addComment(request, "p1", 10L, Map.of("body", "@研发助手 帮我看看"));

        assertEquals(200, added.getCode(), "评论照发");
        assertEquals("@研发助手 帮我看看", added.getData().body());
        assertEquals(Map.of("agentId", 5L, "agentName", "研发助手", "dispatchable", true), added.getData().wakeupHint());

        // 有规则会唤醒（或没 @ 智能体）：不带提示
        when(issueRepository.addComment(10L, "alice", "随便看看")).thenReturn(
                new IssueRepository.Comment(5L, 10L, "alice", "随便看看", 1, null, 1L));
        assertEquals(null, controller.addComment(request, "p1", 10L, Map.of("body", "随便看看")).getData().wakeupHint());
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
