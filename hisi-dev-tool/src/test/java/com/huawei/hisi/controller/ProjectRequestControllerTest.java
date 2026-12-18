package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.ProjectRequestRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 申请建团队项目（2026-12-15 试用修复：普通成员没有建项目的权限，也没有申请入口）。真实内存 SQLite。
 */
class ProjectRequestControllerTest {

    private JdbcTemplate jdbc;
    private UserRepository userRepository;
    private ProjectRepository projectRepository;
    private ProjectRequestRepository requestRepository;
    private NotificationService notificationService;
    private ProjectRequestController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of("""
                CREATE TABLE sys_user (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'ACTIVE',
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """, """
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT, codehub_url TEXT, canonical_root TEXT, git_branch_default TEXT,
                    created_by TEXT, visibility TEXT, created_at INTEGER, updated_at INTEGER)
                """, """
                CREATE TABLE sys_project_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, user_id INTEGER NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'APPROVED',
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (project_id, user_id))
                """, """
                CREATE TABLE team_project_request (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_name TEXT NOT NULL, reason TEXT,
                    requester_id INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING', decided_by TEXT,
                    decided_at INTEGER, comment TEXT, project_id TEXT, created_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        userRepository = new UserRepository(jdbc);
        projectRepository = new ProjectRepository(jdbc);
        requestRepository = new ProjectRequestRepository(jdbc);
        notificationService = mock(NotificationService.class);
        controller = new ProjectRequestController(requestRepository, userRepository, projectRepository, notificationService);
        userRepository.save("zhaolei", "x", "MEMBER");
        userRepository.save("root", "x", "ADMIN");
    }

    private MockHttpServletRequest as(String username, boolean admin) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext(username, admin ? "ADMIN" : "MEMBER"));
        return request;
    }

    private Long userId(String username) {
        return userRepository.findByUsername(username).orElseThrow().id();
    }

    @Test
    @DisplayName("成员提申请：落 PENDING、通知全体管理员；同名待处理的申请不重复提；未登录 401")
    void membersCanRequestAProject() {
        ApiResponse<Map<String, Object>> created = controller.create(as("zhaolei", false),
                new ProjectRequestController.CreateRequest("  周报助手 ", "把每周周报合并自动化"));

        assertEquals(200, created.getCode());
        assertEquals("周报助手", created.getData().get("name"));
        assertEquals("PENDING", created.getData().get("status"));
        assertEquals("zhaolei", created.getData().get("requesterName"));
        verify(notificationService).notify(eq(userId("root")), eq(NotificationService.TYPE_PROJECT_REQUEST),
                isNull(), isNull(), org.mockito.ArgumentMatchers.contains("申请建团队项目「周报助手」"), isNull());
        verify(notificationService, never()).notify(eq(userId("zhaolei")), any(), any(), any(), any(), any());

        assertEquals(409, controller.create(as("zhaolei", false),
                new ProjectRequestController.CreateRequest("周报助手", "再提一次")).getCode());
        assertEquals(400, controller.create(as("zhaolei", false),
                new ProjectRequestController.CreateRequest(" ", "x")).getCode());
        assertEquals(401, controller.create(new MockHttpServletRequest(),
                new ProjectRequestController.CreateRequest("x", "y")).getCode());
    }

    @Test
    @DisplayName("列表：成员只看自己的；管理员看全部并可按状态筛")
    void listIsScopedByIdentity() {
        controller.create(as("zhaolei", false), new ProjectRequestController.CreateRequest("项目 A", ""));
        userRepository.save("lily", "x", "MEMBER");
        controller.create(as("lily", false), new ProjectRequestController.CreateRequest("项目 B", ""));

        assertEquals(1, controller.list(as("zhaolei", false), null).getData().size());
        assertEquals("项目 A", controller.list(as("zhaolei", false), null).getData().get(0).get("name"));
        assertEquals(2, controller.list(as("root", true), null).getData().size());
        assertEquals(2, controller.list(as("root", true), "PENDING").getData().size());
        assertEquals(0, controller.list(as("root", true), "APPROVED").getData().size());
        assertEquals(401, controller.list(new MockHttpServletRequest(), null).getCode());
    }

    @Test
    @DisplayName("审批仅管理员：拒绝必须写原因；通过并带回 projectId 时申请人成为那个项目的负责人；处理过的不能重复处理")
    void onlyAdminsCanDecide() {
        ApiResponse<Map<String, Object>> created = controller.create(as("zhaolei", false),
                new ProjectRequestController.CreateRequest("项目 A", "想用"));
        Long id = ((Number) created.getData().get("id")).longValue();

        assertEquals(403, controller.decide(as("zhaolei", false), id,
                new ProjectRequestController.DecideRequest("approve", null, null)).getCode());
        assertEquals(400, controller.decide(as("root", true), id,
                new ProjectRequestController.DecideRequest("maybe", null, null)).getCode());

        projectRepository.insert(new com.huawei.hisi.model.Project("proj-1", "项目 A", null, null, "master",
                "root", 1L, 1L, "PRIVATE"));
        assertEquals(404, controller.decide(as("root", true), id,
                new ProjectRequestController.DecideRequest("approve", null, "no-such-project")).getCode());

        ApiResponse<Map<String, Object>> approved = controller.decide(as("root", true), id,
                new ProjectRequestController.DecideRequest("approve", "同意", "proj-1"));

        assertEquals(200, approved.getCode());
        assertEquals("APPROVED", approved.getData().get("status"));
        assertEquals("proj-1", approved.getData().get("projectId"));
        assertEquals("root", approved.getData().get("decidedBy"));
        ProjectMember role = projectRepository.findMember("proj-1", userId("zhaolei")).orElseThrow();
        assertEquals(ProjectRepository.ROLE_LEAD, role.role(), "申请人成为项目负责人");
        verify(notificationService).notify(eq(userId("zhaolei")), eq(NotificationService.TYPE_PROJECT_REQUEST),
                isNull(), isNull(), anyString(), eq("proj-1"));

        assertEquals(409, controller.decide(as("root", true), id,
                new ProjectRequestController.DecideRequest("reject", "改主意了", null)).getCode(), "已经处理过");
        assertEquals(404, controller.decide(as("root", true), 999L,
                new ProjectRequestController.DecideRequest("approve", null, null)).getCode());
    }

    @Test
    @DisplayName("拒绝：必须写原因，原因回给申请人；不带 projectId 也能通过（只是先把申请标记掉）")
    void rejectNeedsAReason() {
        Long first = requestRepository.create("项目 C", "", userId("zhaolei")).id();
        assertEquals(400, controller.decide(as("root", true), first,
                new ProjectRequestController.DecideRequest("reject", "  ", null)).getCode());

        ApiResponse<Map<String, Object>> rejected = controller.decide(as("root", true), first,
                new ProjectRequestController.DecideRequest("reject", "先并到现有项目里", null));
        assertEquals("REJECTED", rejected.getData().get("status"));
        assertEquals("先并到现有项目里", rejected.getData().get("comment"));
        assertTrue(requestRepository.findById(first).orElseThrow().decidedAt() != null);

        Long second = requestRepository.create("项目 D", "", userId("zhaolei")).id();
        ApiResponse<Map<String, Object>> bare = controller.decide(as("root", true), second,
                new ProjectRequestController.DecideRequest("approve", null, null));
        assertEquals("APPROVED", bare.getData().get("status"));
        assertEquals(null, bare.getData().get("projectId"));
        verify(notificationService).notify(eq(userId("zhaolei")), eq(NotificationService.TYPE_PROJECT_REQUEST),
                isNull(), isNull(), org.mockito.ArgumentMatchers.contains("未通过"), isNull());
        verify(notificationService).notify(eq(userId("zhaolei")), eq(NotificationService.TYPE_PROJECT_REQUEST),
                isNull(), isNull(), org.mockito.ArgumentMatchers.contains("已通过"), isNull());
    }
}
