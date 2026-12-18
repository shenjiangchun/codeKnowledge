package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.DocRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.ProjectAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 协作文档权限（2026-12-15 试用修复）：默认是阅读视图，只有作者和管理员能改、能删；以前任何项目成员都能改、能删。
 */
class DocControllerPermissionTest {

    private DocRepository docRepository;
    private UserRepository userRepository;
    private ProjectRepository projectRepository;
    private ProjectAccessService accessService;
    private DocController controller;

    @BeforeEach
    void setUp() {
        docRepository = mock(DocRepository.class);
        userRepository = mock(UserRepository.class);
        projectRepository = mock(ProjectRepository.class);
        accessService = mock(ProjectAccessService.class);
        controller = new DocController(docRepository, mock(IssueRepository.class), projectRepository,
                userRepository, accessService);
        when(accessService.authorizeRead(any(), eq("p1"))).thenReturn(
                new ProjectAccessService.Grant(ProjectAccessService.Decision.OK,
                        new Project("p1", "demo", null, null, "master", "root", 1L, 1L, "PRIVATE")));
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(7L, "alice", "x", "MEMBER", "ACTIVE", 1L)));
        when(userRepository.findByUsername("bob")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(8L, "bob", "x", "MEMBER", "ACTIVE", 1L)));
        when(userRepository.findByUsername("root")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(1L, "root", "x", "ADMIN", "ACTIVE", 1L)));
        for (long id : new long[]{1L, 7L, 8L}) {
            when(projectRepository.findMember(eq("p1"), eq(id))).thenReturn(Optional.of(
                    new ProjectMember(id, "p1", id, "x", "MEMBER", "APPROVED", 1L)));
        }
        when(docRepository.findById(5L)).thenReturn(Optional.of(
                new DocRepository.Doc(5L, "p1", "验收标准", "正文 @#3", "alice", 1, 1L, 1L)));
    }

    private MockHttpServletRequest as(String username, boolean admin) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext(username, admin ? "ADMIN" : "MEMBER"));
        return request;
    }

    @Test
    @DisplayName("改、删只限作者和管理员；其他成员只读（403，提示说得清楚）")
    void onlyTheAuthorOrAnAdminCanModify() {
        ApiResponse<DocRepository.Doc> bobEdit = controller.update(as("bob", false), "p1", 5L, Map.of("content", "我随手改改"));
        assertEquals(403, bobEdit.getCode());
        assertEquals(403, controller.delete(as("bob", false), "p1", 5L).getCode());
        verify(docRepository, never()).update(any(), anyInt(), anyString(), anyString());
        verify(docRepository, never()).delete(any());

        when(docRepository.update(eq(5L), anyInt(), anyString(), anyString())).thenReturn(true);
        assertEquals(200, controller.update(as("alice", false), "p1", 5L, Map.of("content", "作者改")).getCode(), "作者可改");

        when(docRepository.delete(5L)).thenReturn(true);
        when(docRepository.findById(6L)).thenReturn(Optional.of(
                new DocRepository.Doc(6L, "p1", "另一篇", "正文", "alice", 1, 1L, 1L)));
        when(docRepository.delete(6L)).thenReturn(true);
        assertEquals(200, controller.delete(as("root", true), "p1", 5L).getCode(), "管理员可删别人的");
        assertEquals(200, controller.delete(as("alice", false), "p1", 6L).getCode(), "作者可删自己的");
    }

    @Test
    @DisplayName("阅读不设限：任何项目成员都能看列表和详情")
    void everyMemberCanRead() {
        assertEquals(200, controller.list(as("bob", false), "p1").getCode());
        assertEquals(200, controller.detail(as("bob", false), "p1", 5L).getCode());
        assertEquals(200, controller.create(as("bob", false), "p1", Map.of("title", "新文档", "content", "x")).getCode(),
                "建文档仍然对所有成员开放（建的人就是作者）");
    }
}
