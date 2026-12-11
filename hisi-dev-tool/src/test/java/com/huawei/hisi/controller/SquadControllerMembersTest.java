package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.SquadRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.ProjectAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 小队列表姓名回填（v7.0 体验补全）：members[{id, username}] / leadName，
 * memberIds 保留；查不到用户的成员回落「用户N」而不是让整页报错。
 */
class SquadControllerMembersTest {

    private SquadController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT, status TEXT, created_at INTEGER DEFAULT 0)",
                """
                CREATE TABLE team_squad (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, name TEXT NOT NULL,
                    lead_id INTEGER, created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, name))
                """,
                """
                CREATE TABLE team_squad_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, squad_id INTEGER NOT NULL,
                    user_id INTEGER NOT NULL, created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (squad_id, user_id))
                """)) {
            jdbc.execute(ddl);
        }
        UserRepository userRepository = new UserRepository(jdbc);
        userRepository.save("alice", "x", "MEMBER");   // 1
        userRepository.save("bob", "x", "MEMBER");     // 2
        SquadRepository squadRepository = new SquadRepository(jdbc);
        ProjectAccessService accessService = mock(ProjectAccessService.class);
        // 默认拒绝；只有 p1 放行
        when(accessService.authorizeRead(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new ProjectAccessService.Grant(ProjectAccessService.Decision.FORBIDDEN, null));
        when(accessService.authorizeRead(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("p1")))
                .thenReturn(new ProjectAccessService.Grant(ProjectAccessService.Decision.OK,
                        new Project("p1", "demo", null, null, "master", "root", 1L, 1L, "PRIVATE")));
        controller = new SquadController(squadRepository, mock(IssueRepository.class),
                mock(ProjectRepository.class), userRepository, accessService);

        SquadRepository.Squad squad = squadRepository.create("p1", "后端组", 1L);
        squadRepository.addMember(squad.id(), 1L);
        squadRepository.addMember(squad.id(), 2L);
        squadRepository.addMember(squad.id(), 99L);   // 没有对应 sys_user 行的历史数据
    }

    @Test
    @DisplayName("列表带成员姓名与负责人姓名；memberIds 兼容保留")
    @SuppressWarnings("unchecked")
    void listCarriesMemberNames() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));

        ApiResponse<List<Map<String, Object>>> resp = controller.list(request, "p1");
        assertEquals(200, resp.getCode());
        Map<String, Object> row = resp.getData().get(0);
        assertEquals("alice", row.get("leadName"));
        List<Map<String, Object>> members = (List<Map<String, Object>>) row.get("members");
        assertEquals("alice", members.get(0).get("username"));
        assertEquals("bob", members.get(1).get("username"));
        assertEquals("用户99", members.get(2).get("username"));
        assertEquals(3, ((List<?>) row.get("memberIds")).size());
    }

    @Test
    @DisplayName("非项目成员 403")
    void nonMemberForbidden() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("alice", "MEMBER"));
        assertEquals(403, controller.list(request, "p-other").getCode());
    }
}
