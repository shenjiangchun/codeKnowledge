package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.UserRepository.UserWithPassword;
import com.huawei.hisi.service.NotificationService;
import com.huawei.hisi.service.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProjectRegistryControllerTest {

    private ProjectRepository projectRepository;
    private UserRepository userRepository;
    private ProjectAccessService accessService;
    private NotificationService notificationService;
    private ProjectRegistryController controller;

    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        accessService = mock(ProjectAccessService.class);
        notificationService = mock(NotificationService.class);
        controller = new ProjectRegistryController(projectRepository, userRepository, accessService, notificationService,
                mock(com.huawei.hisi.service.TeamProjectRepositoryService.class));
        request = mock(HttpServletRequest.class);
    }

    private void asAdmin() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext("root", "ADMIN"));
    }

    private void asMember(String username, Long userId) {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext(username, "MEMBER"));
        when(userRepository.findByUsername(username))
                .thenReturn(Optional.of(new UserWithPassword(userId, username, "x", "MEMBER", "ACTIVE", 1L)));
    }

    private void projectExists(String id) {
        when(projectRepository.exists(id)).thenReturn(true);
        when(projectRepository.findById(id)).thenReturn(Optional.of(
                new Project(id, "demo", null, "C:\\proj\\demo", "master", "root", 1L, 1L, "PRIVATE")));
    }

    private void allowRead(String id) {
        projectExists(id);
        Project project = projectRepository.findById(id).orElseThrow();
        when(accessService.authorizeRead(any(), eq(id)))
                .thenReturn(new ProjectAccessService.Grant(ProjectAccessService.Decision.OK, project));
    }

    @Test
    void createGeneratesStableProjectId() {
        asAdmin();
        when(projectRepository.findById(anyString())).thenReturn(Optional.empty());
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("demo", null, "C:\\proj\\demo", null, "PRIVATE"));
        assertEquals(200, resp.getCode());
        assertNotNull(resp.getData());
        assertEquals("demo", resp.getData().name());
        assertNotNull(resp.getData().id(), "projectId 必须稳定生成");
        assertEquals("PRIVATE", resp.getData().visibility());
        verify(projectRepository).insert(any(Project.class));
    }

    @Test
    void createRejectsBlankName() {
        asAdmin();
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("  ", null, null, null, null));
        assertEquals(400, resp.getCode());
        verify(projectRepository, never()).insert(any(Project.class));
    }

    @Test
    void createRejectsBadVisibility() {
        asAdmin();
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("demo", null, null, null, "PUBLIC"));
        assertEquals(400, resp.getCode());
        verify(projectRepository, never()).insert(any(Project.class));
    }

    @Test
    void creatorAutomaticallyBecomesLead() {
        // 普通成员建项目：自动成为项目负责人——否则私有项目连自己都看不到、也建不了单
        asMember("alice", 7L);
        when(projectRepository.findById(anyString())).thenReturn(Optional.empty());
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("demo", null, null, null, "PRIVATE"));
        assertEquals(200, resp.getCode());
        verify(projectRepository).upsertMember(resp.getData().id(), 7L, "LEAD");
    }

    @Test
    void creatorWithoutUserRecordStillCreatesProject() {
        // 调用者账号在 sys_user 里查不到（极端情况）：项目照建，只是不落成员关系，不能因此 500
        asAdmin();
        when(userRepository.findByUsername("root")).thenReturn(Optional.empty());
        when(projectRepository.findById(anyString())).thenReturn(Optional.empty());
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("demo", null, null, null, "PRIVATE"));
        assertEquals(200, resp.getCode());
        verify(projectRepository, never()).upsertMember(anyString(), any(), anyString());
    }

    @Test
    void myMembershipsReturnsAllMyRolesInOneCall() {
        // 项目列表页的「我的身份」：一次请求带回全部，不再逐个项目查（N+1，项目多了会把连接占满）
        asMember("alice", 7L);
        when(projectRepository.listMembershipsOf(7L)).thenReturn(List.of(
                new ProjectMember(1L, "p1", 7L, "alice", "LEAD", "APPROVED", 1L),
                new ProjectMember(2L, "p2", 7L, "alice", "MEMBER", "PENDING", 2L)));
        ApiResponse<List<ProjectMember>> resp = controller.myMemberships(request);
        assertEquals(200, resp.getCode());
        assertEquals(2, resp.getData().size());
        assertEquals("LEAD", resp.getData().get(0).role());
        assertEquals("PENDING", resp.getData().get(1).status());
    }

    @Test
    void myMembershipsWithoutLoginIsEmpty() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(null);
        ApiResponse<List<ProjectMember>> resp = controller.myMemberships(request);
        assertEquals(200, resp.getCode());
        assertEquals(0, resp.getData().size());
        verify(projectRepository, never()).listMembershipsOf(any());
    }

    @Test
    void detailReturnsProjectWhenAuthorized() {
        allowRead("p1");
        asAdmin();
        ApiResponse<Project> resp = controller.detail(request, "p1");
        assertEquals(200, resp.getCode());
        assertEquals("p1", resp.getData().id());
    }

    @Test
    void detailForbiddenForNonMemberOfPrivateProject() {
        when(accessService.authorizeRead(any(), eq("p1"))).thenReturn(
                ProjectAccessService.Grant.of(ProjectAccessService.Decision.FORBIDDEN));
        ApiResponse<Project> resp = controller.detail(request, "p1");
        assertEquals(403, resp.getCode());
    }

    @Test
    void detailMissingReturns404() {
        when(accessService.authorizeRead(any(), eq("nope"))).thenReturn(
                ProjectAccessService.Grant.of(ProjectAccessService.Decision.PROJECT_NOT_FOUND));
        assertEquals(404, controller.detail(request, "nope").getCode());
    }

    @Test
    void listFiltersForPlainMember() {
        asMember("alice", 7L);
        when(projectRepository.findAllVisibleTo(7L)).thenReturn(List.of());
        ApiResponse<List<Project>> resp = controller.list(request);
        assertEquals(200, resp.getCode());
        verify(projectRepository).findAllVisibleTo(7L);
        verify(projectRepository, never()).findAll();
    }

    @Test
    void listReturnsAllForAdmin() {
        asAdmin();
        when(projectRepository.findAll()).thenReturn(List.of());
        ApiResponse<List<Project>> resp = controller.list(request);
        assertEquals(200, resp.getCode());
        verify(projectRepository).findAll();
        verify(projectRepository, never()).findAllVisibleTo(any());
    }

    @Test
    void updatePersistsAndReturnsFresh() {
        allowRead("p1");
        asAdmin();
        when(projectRepository.findById("p1")).thenReturn(Optional.of(
                new Project("p1", "renamed", null, "C:\\proj\\demo", "main", "root", 1L, 2L, "TEAM")));
        ApiResponse<Project> resp = controller.update(request, "p1",
                new ProjectRegistryController.UpdateProjectRequest("renamed", null, null, "main", "TEAM"));
        assertEquals(200, resp.getCode());
        assertEquals("renamed", resp.getData().name());
        verify(projectRepository).update(eq("p1"), eq("renamed"), any(), any(), eq("main"), eq("TEAM"));
    }

    @Test
    void updateForbiddenForPlainMember() {
        projectExists("p1");
        asMember("alice", 2L);
        when(projectRepository.isLead("p1", 2L)).thenReturn(false);
        ApiResponse<Project> resp = controller.update(request, "p1",
                new ProjectRegistryController.UpdateProjectRequest("x", null, null, null, "PRIVATE"));
        assertEquals(403, resp.getCode());
        verify(projectRepository, never()).update(anyString(), anyString(), any(), any(), anyString(), anyString());
    }

    @Test
    void updateMissingReturns404() {
        when(projectRepository.exists("nope")).thenReturn(false);
        assertEquals(404, controller.update(request, "nope",
                new ProjectRegistryController.UpdateProjectRequest("x", null, null, null, null)).getCode());
    }

    @Test
    void deleteRemovesProjectAndMembers() {
        projectExists("p1");
        asAdmin();
        ApiResponse<Void> resp = controller.delete(request, "p1");
        assertEquals(200, resp.getCode());
        verify(projectRepository).delete("p1");
    }

    @Test
    void deleteForbiddenForPlainMember() {
        projectExists("p1");
        asMember("alice", 2L);
        when(projectRepository.isLead("p1", 2L)).thenReturn(false);
        ApiResponse<Void> resp = controller.delete(request, "p1");
        assertEquals(403, resp.getCode());
        verify(projectRepository, never()).delete("p1");
    }

    @Test
    void applyCreatesPendingApplication() {
        projectExists("p1");
        asMember("alice", 7L);
        when(projectRepository.findMember("p1", 7L)).thenReturn(Optional.empty());
        ApiResponse<String> resp = controller.apply(request, "p1");
        assertEquals(200, resp.getCode());
        assertEquals("PENDING", resp.getData());
        verify(projectRepository).applyMember("p1", 7L);
    }

    @Test
    void applyRejectedWhenAlreadyMemberOrApplied() {
        projectExists("p1");
        asMember("alice", 7L);
        when(projectRepository.findMember("p1", 7L)).thenReturn(Optional.of(
                new ProjectMember(1L, "p1", 7L, "alice", "MEMBER", "PENDING", 1L)));
        ApiResponse<String> resp = controller.apply(request, "p1");
        assertEquals(409, resp.getCode());
        verify(projectRepository, never()).applyMember(anyString(), any());
    }

    @Test
    void addMemberAllowedForAdmin() {
        projectExists("p1");
        asAdmin();
        when(userRepository.existsById(2L)).thenReturn(true);
        ProjectMember member = new ProjectMember(1L, "p1", 2L, "alice", "LEAD", "APPROVED", 1L);
        when(projectRepository.findMember("p1", 2L)).thenReturn(Optional.of(member));
        ApiResponse<ProjectMember> resp = controller.addMember(request, "p1",
                new ProjectRegistryController.MemberRequest(2L, "LEAD"));
        assertEquals(200, resp.getCode());
        assertEquals("LEAD", resp.getData().role());
        verify(projectRepository).upsertMember("p1", 2L, "LEAD");
    }

    @Test
    void addMemberAllowedForLead() {
        projectExists("p1");
        asMember("lead1", 9L);
        when(projectRepository.isLead("p1", 9L)).thenReturn(true);
        when(userRepository.existsById(2L)).thenReturn(true);
        when(projectRepository.findMember("p1", 2L)).thenReturn(Optional.empty());
        ApiResponse<ProjectMember> resp = controller.addMember(request, "p1",
                new ProjectRegistryController.MemberRequest(2L, "MEMBER"));
        assertEquals(200, resp.getCode());
        verify(projectRepository).upsertMember("p1", 2L, "MEMBER");
    }

    @Test
    void addMemberForbiddenForPlainMember() {
        projectExists("p1");
        asMember("alice", 2L);
        when(projectRepository.isLead("p1", 2L)).thenReturn(false);
        ApiResponse<ProjectMember> resp = controller.addMember(request, "p1",
                new ProjectRegistryController.MemberRequest(3L, "MEMBER"));
        assertEquals(403, resp.getCode());
        verify(projectRepository, never()).upsertMember(anyString(), any(), anyString());
    }

    @Test
    void addMemberRejectsInvalidRole() {
        projectExists("p1");
        asAdmin();
        ApiResponse<ProjectMember> resp = controller.addMember(request, "p1",
                new ProjectRegistryController.MemberRequest(2L, "BOSS"));
        assertEquals(400, resp.getCode());
        verify(projectRepository, never()).upsertMember(anyString(), any(), anyString());
    }

    @Test
    void addMemberRejectsUnknownUser() {
        projectExists("p1");
        asAdmin();
        when(userRepository.existsById(99L)).thenReturn(false);
        ApiResponse<ProjectMember> resp = controller.addMember(request, "p1",
                new ProjectRegistryController.MemberRequest(99L, "MEMBER"));
        assertEquals(400, resp.getCode());
        verify(projectRepository, never()).upsertMember(anyString(), any(), anyString());
    }

    @Test
    void removeMemberAllowedForLead() {
        projectExists("p1");
        asMember("lead1", 9L);
        when(projectRepository.isLead("p1", 9L)).thenReturn(true);
        when(projectRepository.removeMember("p1", 2L)).thenReturn(true);
        ApiResponse<Void> resp = controller.removeMember(request, "p1", 2L);
        assertEquals(200, resp.getCode());
        verify(projectRepository).removeMember("p1", 2L);
    }

    @Test
    void membersListsWithUsernames() {
        allowRead("p1");
        asAdmin();
        when(projectRepository.listMembers("p1")).thenReturn(List.of(
                new ProjectMember(1L, "p1", 2L, "alice", "LEAD", "APPROVED", 1L)));
        ApiResponse<List<ProjectMember>> resp = controller.members(request, "p1");
        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        assertEquals("alice", resp.getData().get(0).username());
        assertEquals("APPROVED", resp.getData().get(0).status());
    }
}
