package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.InvitationService;
import com.huawei.hisi.service.SeatService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 账号管理（2026-12-15 试用修复）：邀请链接可以重发；没激活过的账号可以删；
 * 「重置密码」用在待激活账号上会直接激活（以前提示成功，对方却仍然登录不了）。真实内存 SQLite。
 */
class UserControllerTest {

    private JdbcTemplate jdbc;
    private UserRepository userRepo;
    private InvitationService invitationService;
    private UserController controller;
    private SecurityContext admin = new SecurityContext("root", "ADMIN");

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : java.util.List.of("""
                CREATE TABLE sys_user (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'ACTIVE',
                    invite_token TEXT, invite_expires_at INTEGER, invite_project_id TEXT, display_name TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """, """
                CREATE TABLE sys_project_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, user_id INTEGER NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'APPROVED',
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (project_id, user_id))
                """)) {
            jdbc.execute(ddl);
        }
        userRepo = new UserRepository(jdbc);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenAnswer(call -> "enc:" + call.getArgument(0));
        invitationService = new InvitationService(userRepo, new ProjectRepository(jdbc), encoder);
        controller = new UserController(userRepo, invitationService, encoder, mock(SeatService.class));
    }

    private Long invite(String username, String projectId) {
        InvitationService.CreateResult created = invitationService.createInvite(admin, username, "MEMBER", projectId, null);
        return created.user().id();
    }

    @Test
    @DisplayName("重发邀请：换一枚新令牌，旧的立即作废；已激活的账号 409")
    void inviteLinkCanBeResent() {
        InvitationService.CreateResult created = invitationService.createInvite(admin, "newbie", "MEMBER", "p1", null);
        Long id = created.user().id();
        assertTrue(invitationService.resolve(created.inviteToken()).isPresent());

        ApiResponse<Map<String, Object>> resent = controller.resendInvite(id);

        assertEquals(200, resent.getCode());
        String newToken = (String) resent.getData().get("inviteToken");
        assertNotEquals(created.inviteToken(), newToken);
        assertEquals("invite", resent.getData().get("mode"));
        assertTrue(invitationService.resolve(created.inviteToken()).isEmpty(), "旧链接作废");
        assertTrue(invitationService.resolve(newToken).isPresent(), "新链接可用");

        userRepo.save("activated", "x", "MEMBER");
        Long activeId = userRepo.findByUsername("activated").orElseThrow().id();
        assertEquals(409, controller.resendInvite(activeId).getCode());
    }

    @Test
    @DisplayName("重置密码：待激活账号直接激活（邀请绑定的项目成员身份照常生效，原链接作废）；已激活的只换密码")
    void resettingThePasswordOfAnInvitedAccountActivatesIt() {
        InvitationService.CreateResult created = invitationService.createInvite(admin, "newbie", "MEMBER", "p1", null);
        Long id = created.user().id();
        String staleToken = created.inviteToken();

        ApiResponse<Map<String, Object>> reset = controller.resetPassword(id, Map.of("password", "NewPass1"));

        assertEquals(200, reset.getCode());
        assertEquals(true, reset.getData().get("activated"));
        assertTrue(reset.getMessage().contains("激活"), "提示要说清楚账号已激活：" + reset.getMessage());
        UserRepository.UserWithPassword user = userRepo.findByUsername("newbie").orElseThrow();
        assertEquals("ACTIVE", user.status());
        assertEquals("enc:NewPass1", user.password());
        Optional<ProjectMember> membership = new ProjectRepository(jdbc).findMember("p1", id);
        assertTrue(membership.isPresent() && "MEMBER".equals(membership.get().role()), "邀请绑定的项目随之生效");
        assertTrue(invitationService.resolve(staleToken).isEmpty(), "原邀请链接作废（令牌已清）");

        User active = userRepo.save("veteran", "enc:old", "MEMBER");
        ApiResponse<Map<String, Object>> plain = controller.resetPassword(active.id(), Map.of("password", "Again12"));
        assertEquals(false, plain.getData().get("activated"));
        assertEquals("enc:Again12", userRepo.findByUsername("veteran").orElseThrow().password());
        assertEquals(400, controller.resetPassword(active.id(), Map.of("password", "ab")).getCode());
        assertEquals(404, controller.resetPassword(999L, Map.of("password", "Again12")).getCode());
    }

    @Test
    @DisplayName("删除账号：只能删从没激活过的；已在用的 409（提示改为禁用）；不能删自己、不能删 root")
    void onlyNeverActivatedAccountsCanBeDeleted() {
        Long invited = invite("typo-user", null);
        assertEquals(200, controller.delete(new org.springframework.mock.web.MockHttpServletRequest(), invited).getCode());
        assertFalse(userRepo.existsById(invited));

        User veteran = userRepo.save("veteran", "x", "MEMBER");
        ApiResponse<Void> refused = controller.delete(new org.springframework.mock.web.MockHttpServletRequest(), veteran.id());
        assertEquals(409, refused.getCode());
        assertTrue(refused.getMessage().contains("禁用"));
        assertTrue(userRepo.existsById(veteran.id()));

        org.springframework.mock.web.MockHttpServletRequest self = new org.springframework.mock.web.MockHttpServletRequest();
        self.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("veteran", "ADMIN"));
        assertEquals(400, controller.delete(self, veteran.id()).getCode());

        userRepo.save("root", "x", "ADMIN");
        assertEquals(400, controller.delete(new org.springframework.mock.web.MockHttpServletRequest(),
                userRepo.findByUsername("root").orElseThrow().id()).getCode());
        assertEquals(404, controller.delete(new org.springframework.mock.web.MockHttpServletRequest(), 999L).getCode());
    }

    @Test
    @DisplayName("姓名：建号时可以填；成员能改自己的，管理员能改任何人的；没填的显示时退回用户名")
    void accountsHaveADisplayName() {
        MockHttpServletRequest root = new MockHttpServletRequest();
        root.setAttribute(SecurityContext.ATTR_NAME, admin);
        ApiResponse<Map<String, Object>> created = controller.create(root,
                Map.of("username", "zhaolei", "role", "MEMBER", "password", "Passw0rd", "displayName", " 赵雷 "));
        assertEquals(200, created.getCode());
        assertEquals("赵雷", created.getData().get("displayName"), "建号时就登记上（去掉首尾空格）");

        assertEquals(400, controller.create(root, Map.of("username", "toolong", "displayName", "名".repeat(33))).getCode());

        // 成员改自己的
        MockHttpServletRequest self = new MockHttpServletRequest();
        self.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("zhaolei", "MEMBER"));
        assertEquals(200, controller.myDisplayName(self, Map.of("displayName", "赵雷 Ray")).getCode());
        assertEquals("赵雷 Ray", userRepo.findById(createdUser("zhaolei")).orElseThrow().displayName());
        assertEquals(400, controller.myDisplayName(self, Map.of("displayName", "名".repeat(33))).getCode());

        // 管理员改别人的；清空
        ApiResponse<Void> byAdmin = controller.displayName(createdUser("zhaolei"), Map.of("displayName", "老赵"));
        assertEquals(200, byAdmin.getCode());
        assertEquals("老赵", userRepo.findById(createdUser("zhaolei")).orElseThrow().displayName());
        assertEquals(200, controller.displayName(createdUser("zhaolei"), Map.of("displayName", " ")).getCode());
        User cleared = userRepo.findById(createdUser("zhaolei")).orElseThrow();
        assertEquals(null, cleared.displayName());
        assertEquals("zhaolei", cleared.displayNameOrUsername(), "没填姓名时显示用户名");
        assertEquals("老赵", new User(9L, "lao", "MEMBER", "ACTIVE", 1L, "老赵").displayNameOrUsername());
        assertEquals(404, controller.displayName(999L, Map.of("displayName", "x")).getCode());
    }

    private Long createdUser(String username) {
        return userRepo.findByUsername(username).orElseThrow().id();
    }

    @Test
    @DisplayName("表里还没有姓名这一列（老库没完成补列、或单测里的精简表）：查询照常、姓名为空，写入返回失败而不是抛异常")
    void displayNameColumnIsOptional() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate bare = new JdbcTemplate(dataSource);
        bare.execute("""
                CREATE TABLE sys_user (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'ACTIVE',
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        UserRepository repository = new UserRepository(bare);

        User saved = repository.save("nocol", "x", "MEMBER", "起不了作用");
        assertEquals(null, saved.displayName());
        assertEquals("nocol", saved.displayNameOrUsername());
        assertEquals(1, repository.findAll().size());
        assertEquals(1, repository.searchDirectory("nocol", 10).size());
        assertEquals("nocol", repository.findUsernamesByIds(List.of(saved.id())).get(0).username());
        assertFalse(repository.setDisplayName(saved.id(), "x"), "没有这一列：如实返回失败");
    }
}
