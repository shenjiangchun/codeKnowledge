package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.UserRepository.UserWithPassword;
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
    private ProjectRegistryController controller;

    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        controller = new ProjectRegistryController(projectRepository, userRepository);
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
                new Project(id, "demo", null, "C:\\proj\\demo", "master", "root", 1L, 1L)));
    }

    @Test
    void createGeneratesStableProjectId() {
        asAdmin();
        when(projectRepository.findById(anyString())).thenReturn(Optional.empty());
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("demo", null, "C:\\proj\\demo", null));
        assertEquals(200, resp.getCode());
        assertNotNull(resp.getData());
        assertEquals("demo", resp.getData().name());
        assertNotNull(resp.getData().id(), "projectId 必须稳定生成");
        verify(projectRepository).insert(any(Project.class));
    }

    @Test
    void createRejectsBlankName() {
        asAdmin();
        ApiResponse<Project> resp = controller.create(request,
                new ProjectRegistryController.CreateProjectRequest("  ", null, null, null));
        assertEquals(400, resp.getCode());
        verify(projectRepository, never()).insert(any(Project.class));
    }

    @Test
    void detailReturnsProject() {
        projectExists("p1");
        ApiResponse<Project> resp = controller.detail("p1");
        assertEquals(200, resp.getCode());
        assertEquals("p1", resp.getData().id());
    }

    @Test
    void detailMissingReturns404() {
        when(projectRepository.findById("nope")).thenReturn(Optional.empty());
        assertEquals(404, controller.detail("nope").getCode());
    }

    @Test
    void updatePersistsAndReturnsFresh() {
        projectExists("p1");
        when(projectRepository.findById("p1")).thenReturn(Optional.of(
                new Project("p1", "renamed", null, "C:\\proj\\demo", "main", "root", 1L, 2L)));
        ApiResponse<Project> resp = controller.update("p1",
                new ProjectRegistryController.UpdateProjectRequest("renamed", null, null, "main"));
        assertEquals(200, resp.getCode());
        assertEquals("renamed", resp.getData().name());
        verify(projectRepository).update(eq("p1"), eq("renamed"), any(), any(), eq("main"));
    }

    @Test
    void updateMissingReturns404() {
        when(projectRepository.exists("nope")).thenReturn(false);
        assertEquals(404, controller.update("nope",
                new ProjectRegistryController.UpdateProjectRequest("x", null, null, null)).getCode());
    }

    @Test
    void deleteRemovesProjectAndMembers() {
        projectExists("p1");
        ApiResponse<Void> resp = controller.delete("p1");
        assertEquals(200, resp.getCode());
        verify(projectRepository).delete("p1");
    }

    @Test
    void addMemberAllowedForAdmin() {
        projectExists("p1");
        asAdmin();
        when(userRepository.existsById(2L)).thenReturn(true);
        ProjectMember member = new ProjectMember(1L, "p1", 2L, "alice", "LEAD", 1L);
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
        projectExists("p1");
        when(projectRepository.listMembers("p1")).thenReturn(List.of(
                new ProjectMember(1L, "p1", 2L, "alice", "LEAD", 1L)));
        ApiResponse<List<ProjectMember>> resp = controller.members("p1");
        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().size());
        assertEquals("alice", resp.getData().get(0).username());
    }
}
