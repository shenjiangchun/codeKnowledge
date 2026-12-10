package com.huawei.hisi.service;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 邀请制账号全链（v7.0 M1）：建号/邀请 → 令牌解析 → 激活 → 项目绑定生效；
 * 令牌一次性、过期失效、仅落库哈希。真实内存 SQLite（与 WorkbenchRepositoryTest 同模式）。
 */
class InvitationServiceTest {

    private JdbcTemplate jdbc;
    private UserRepository userRepo;
    private ProjectRepository projectRepo;
    private InvitationService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE sys_user (
                    id         INTEGER PRIMARY KEY AUTOINCREMENT,
                    username   TEXT NOT NULL UNIQUE,
                    password   TEXT NOT NULL,
                    role       TEXT NOT NULL DEFAULT 'MEMBER',
                    status     TEXT NOT NULL DEFAULT 'ACTIVE',
                    invite_token TEXT,
                    invite_expires_at INTEGER,
                    invite_project_id TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now'))
                )
                """);
        jdbc.execute("""
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, codehub_url TEXT,
                    canonical_root TEXT, git_branch_default TEXT DEFAULT 'master',
                    created_by TEXT, created_at INTEGER DEFAULT (strftime('%s','now')),
                    updated_at INTEGER DEFAULT (strftime('%s','now'))
                )
                """);
        jdbc.execute("""
                CREATE TABLE sys_project_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    project_id TEXT NOT NULL, user_id INTEGER NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER',
                    status TEXT NOT NULL DEFAULT 'APPROVED',
                    created_at INTEGER DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, user_id)
                )
                """);
        userRepo = new UserRepository(jdbc);
        projectRepo = new ProjectRepository(jdbc);
        service = new InvitationService(userRepo, projectRepo, new BCryptPasswordEncoder());
    }

    private SecurityContext admin() {
        return new SecurityContext("root", "ADMIN");
    }

    private SecurityContext member(String name) {
        return new SecurityContext(name, "MEMBER");
    }

    @Test
    @DisplayName("管理员建号（无初始密码）→ 邀请令牌可解析、激活后 ACTIVE、令牌一次性失效")
    void inviteThenActivateFullLoop() {
        InvitationService.CreateResult created =
                service.createInvite(admin(), "alice", "MEMBER", null, null);
        assertNotNull(created.inviteToken());
        assertEquals("INVITED", created.user().status());
        // 连接池下拿自增 id 不得退化（真机曾因 last_insert_rowid 跨连接返回 0）
        assertTrue(created.user().id() != null && created.user().id() > 0);
        // 库中只有哈希，没有明文令牌
        String storedHash = userRepo.findByUsername("alice").orElseThrow().password();
        assertEquals("", storedHash);
        assertEquals(InvitationService.sha256(created.inviteToken()),
                jdbc.queryForObject("SELECT invite_token FROM sys_user WHERE username = 'alice'", String.class));

        Optional<UserRepository.InviteRow> resolved = service.resolve(created.inviteToken());
        assertTrue(resolved.isPresent());
        assertEquals("alice", resolved.get().username());

        Optional<User> activated = service.activate(created.inviteToken(), "pass1234");
        assertTrue(activated.isPresent());
        assertEquals("ACTIVE", activated.get().status());
        assertEquals("ACTIVE", userRepo.findByUsername("alice").orElseThrow().status());

        // 令牌一次性：二次激活失败
        assertTrue(service.activate(created.inviteToken(), "pass1234").isEmpty());
        // 激活后可凭密码登录语义：密码已设且可匹配
        assertTrue(new BCryptPasswordEncoder().matches("pass1234",
                userRepo.findByUsername("alice").orElseThrow().password()));
    }

    @Test
    @DisplayName("邀请绑定项目：激活同时生效项目成员身份")
    void inviteBoundToProjectAddsMemberOnActivate() {
        jdbc.update("INSERT INTO sys_project (id, name) VALUES ('p1', '项目一')");
        InvitationService.CreateResult created =
                service.createInvite(admin(), "bob", "MEMBER", "p1", null);
        assertTrue(service.activate(created.inviteToken(), "pass1234").isPresent());
        assertEquals(1, projectRepo.listMembers("p1").size());
        assertEquals("bob", projectRepo.listMembers("p1").get(0).username());
        assertEquals("MEMBER", projectRepo.listMembers("p1").get(0).role());
    }

    @Test
    @DisplayName("带初始密码建号：直接 ACTIVE、无邀请令牌")
    void createWithInitialPasswordIsActiveImmediately() {
        InvitationService.CreateResult created =
                service.createInvite(admin(), "carol", "MEMBER", null, "temp1234");
        assertEquals("ACTIVE", created.user().status());
        assertTrue(created.inviteToken() == null);
        assertTrue(new BCryptPasswordEncoder().matches("temp1234",
                userRepo.findByUsername("carol").orElseThrow().password()));
    }

    @Test
    @DisplayName("项目负责人可建绑定自己项目的账号；普通成员与无绑定建号被拒")
    void leadCanCreateBoundUserMemberCannot() {
        jdbc.update("INSERT INTO sys_project (id, name) VALUES ('p1', '项目一')");
        jdbc.update("INSERT INTO sys_user (username, password, role) VALUES ('lead1', 'x', 'MEMBER')");
        jdbc.update("INSERT INTO sys_user (username, password, role) VALUES ('plain', 'x', 'MEMBER')");
        Long leadId = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'lead1'", Long.class);
        jdbc.update("INSERT INTO sys_project_member (project_id, user_id, role) VALUES ('p1', ?, 'LEAD')", leadId);

        InvitationService.CreateResult byLead =
                service.createInvite(member("lead1"), "dave", "MEMBER", "p1", null);
        assertNotNull(byLead.inviteToken());

        assertThrows(IllegalArgumentException.class,
                () -> service.createInvite(member("plain"), "eve", "MEMBER", "p1", null));
        assertThrows(IllegalArgumentException.class,
                () -> service.createInvite(member("plain"), "eve", "MEMBER", null, null));
    }

    @Test
    @DisplayName("过期邀请解析为空")
    void expiredInviteResolvesEmpty() {
        InvitationService.CreateResult created =
                service.createInvite(admin(), "frank", "MEMBER", null, null);
        jdbc.update("UPDATE sys_user SET invite_expires_at = ? WHERE username = 'frank'",
                System.currentTimeMillis() / 1000 - 10);
        assertTrue(service.resolve(created.inviteToken()).isEmpty());
        assertTrue(service.activate(created.inviteToken(), "pass1234").isEmpty());
    }

    @Test
    @DisplayName("用户名冲突与非法输入被拒")
    void invalidInputRejected() {
        service.createInvite(admin(), "grace", "MEMBER", null, "temp1234");
        assertThrows(IllegalArgumentException.class,
                () -> service.createInvite(admin(), "grace", "MEMBER", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.createInvite(admin(), "h", "MEMBER", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.createInvite(admin(), "henry", "SUPERADMIN", null, null));
    }
}
