package com.huawei.hisi.controller;

import com.huawei.hisi.config.JwtProperties;
import com.huawei.hisi.config.JwtTokenProvider;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.InvitationService;
import com.huawei.hisi.service.SseTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 登录态里的姓名（2026-12-15）：登录、激活、/me 都带 displayName，页面右上角显示的是人名而不是一串账号名；
 * 被邀的人激活时可以顺手填姓名。真实内存 SQLite。
 */
class AuthControllerDisplayNameTest {

    private UserRepository userRepo;
    private InvitationService invitationService;
    private AuthController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE sys_user (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'ACTIVE',
                    invite_token TEXT, invite_expires_at INTEGER, invite_project_id TEXT, display_name TEXT,
                    created_at INTEGER DEFAULT 0, updated_at INTEGER)
                """);
        userRepo = new UserRepository(jdbc);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenAnswer(call -> "enc:" + call.getArgument(0));
        when(encoder.matches(anyString(), anyString())).thenReturn(true);
        invitationService = new InvitationService(userRepo, new ProjectRepository(jdbc), encoder);
        JwtTokenProvider tokens = new JwtTokenProvider(new JwtProperties("unit-test-signing-key-zqxjvkbwtrpm", 60_000));
        ReflectionTestUtils.invokeMethod(tokens, "init");   // 不起 Spring 容器：@PostConstruct 要手工调
        controller = new AuthController(userRepo, encoder, tokens, mock(SseTicketService.class), invitationService);
    }

    private MockHttpServletRequest as(String username) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext(username, "MEMBER"));
        return request;
    }

    @Test
    @DisplayName("登录和 /me 带 displayName；没填姓名是空串；改了姓名后 /me 立刻跟着变")
    void loginAndMeCarryTheDisplayName() {
        Long id = userRepo.save("zhaolei", "enc:x", "MEMBER").id();
        userRepo.setDisplayName(id, "赵雷");
        userRepo.save("plain", "enc:x", "MEMBER");

        Map<String, Object> named = controller.login(Map.of("username", "zhaolei", "password", "x")).getData();
        assertEquals("赵雷", named.get("displayName"));
        assertEquals("zhaolei", named.get("username"), "用户名不变：页面靠它判断「是不是我」");
        assertNotNull(named.get("token"));

        Map<String, Object> unnamed = controller.login(Map.of("username", "plain", "password", "x")).getData();
        assertEquals("", unnamed.get("displayName"), "没填姓名给空串，不给 null（前端不用判空）");

        assertEquals("赵雷", controller.me(as("zhaolei")).getData().get("displayName"));
        assertEquals("", controller.me(as("plain")).getData().get("displayName"));
        assertEquals("", controller.me(as("ghost")).getData().get("displayName"), "账号已不存在也不报错");

        userRepo.setDisplayName(id, "老赵");
        assertEquals("老赵", controller.me(as("zhaolei")).getData().get("displayName"));

        assertEquals(null, controller.me(new MockHttpServletRequest()).getData(), "未登录：没有登录态");
    }

    @Test
    @DisplayName("邀请激活时可以填姓名（去掉首尾空白、最长 32 字）；不填也行")
    void activationAcceptsADisplayName() {
        InvitationService.CreateResult created = invitationService.createInvite(
                new SecurityContext("root", "ADMIN"), "qianyi", "MEMBER", null, null);
        Long id = created.user().id();

        assertEquals(400, controller.activate(Map.of("token", created.inviteToken(), "password", "Passw0rd",
                "displayName", "名".repeat(33))).getCode(), "太长：400，账号保持待激活");
        assertEquals("INVITED", userRepo.findById(id).orElseThrow().status());

        Map<String, Object> activated = controller.activate(Map.of("token", created.inviteToken(), "password", "Passw0rd",
                "displayName", " 钱一 ")).getData();
        assertEquals("钱一", activated.get("displayName"), "激活完直接带着姓名登录");
        User user = userRepo.findById(id).orElseThrow();
        assertEquals("ACTIVE", user.status());
        assertEquals("钱一", user.displayName());

        InvitationService.CreateResult bare = invitationService.createInvite(
                new SecurityContext("root", "ADMIN"), "nameless", "MEMBER", null, null);
        assertEquals("", controller.activate(Map.of("token", bare.inviteToken(), "password", "Passw0rd"))
                .getData().get("displayName"));
        assertEquals(404, controller.activate(Map.of("token", created.inviteToken(), "password", "Passw0rd")).getCode(),
                "同一个令牌只能用一次");
    }
}
