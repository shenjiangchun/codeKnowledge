package com.huawei.hisi.service;

import com.huawei.hisi.config.JwtTokenProvider;
import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SSO（v7.0 M5.2）：未配置回退 / 断言签名与有效期 / 绑定邀请制账号 / 签发 JWT。
 */
class SsoServiceTest {

    private UserRepository userRepository;
    private JwtTokenProvider jwtTokenProvider;
    private SsoService service;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        jwtTokenProvider = mock(JwtTokenProvider.class);
        service = new SsoService(userRepository, jwtTokenProvider);
    }

    private void enable(String secret) {
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "secret", secret);
    }

    private String assertion(String secret, String username, long expires) {
        String payload = username + "." + expires;
        return payload + "." + SsoService.signWith(secret, payload);
    }

    @Test
    @DisplayName("未配置 → NOT_CONFIGURED（回退邀请登录）；配置完整才启用")
    void notConfiguredFallsBack() {
        assertEquals(SsoService.LoginResult.NOT_CONFIGURED, service.login("x.y.z").result());
        assertFalse(service.isEnabled());
        enable("secret-123");
        assertTrue(service.isEnabled());
    }

    @Test
    @DisplayName("签名不符/过期 → 拒绝；未邀请账号 → 不自动建号")
    void rejects() {
        enable("secret-123");
        long future = System.currentTimeMillis() / 1000 + 3600;
        assertEquals(SsoService.LoginResult.BAD_TOKEN,
                service.login(assertion("wrong-secret", "alice", future)).result());
        assertEquals(SsoService.LoginResult.BAD_TOKEN, service.login("garbage").result());
        assertEquals(SsoService.LoginResult.EXPIRED,
                service.login(assertion("secret-123", "alice", System.currentTimeMillis() / 1000 - 10)).result());

        when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());
        assertEquals(SsoService.LoginResult.NO_ACCOUNT,
                service.login(assertion("secret-123", "ghost", future)).result());
    }

    @Test
    @DisplayName("合法断言 → 绑定已邀请账号 → 签发平台 JWT")
    void okLogin() {
        enable("secret-123");
        long future = System.currentTimeMillis() / 1000 + 3600;
        when(userRepository.findByUsername("alice")).thenReturn(Optional.of(
                new UserRepository.UserWithPassword(1L, "alice", "x", "MEMBER", "ACTIVE", 1L)));
        when(jwtTokenProvider.generateToken("alice", "MEMBER")).thenReturn("jwt-token");
        SsoService.LoginOutcome outcome = service.login(assertion("secret-123", "alice", future));
        assertEquals(SsoService.LoginResult.OK, outcome.result());
        assertEquals("jwt-token", outcome.token());
        assertNull(outcome.message());
    }
}
