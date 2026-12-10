package com.huawei.hisi.service;

import com.huawei.hisi.config.JwtTokenProvider;
import com.huawei.hisi.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;

/**
 * SSO（v7.0 M5.2）：企业统一身份登录绑定邀请制账号。
 * 未配置（sso.enabled=false）→ 回退邀请登录（/api/auth/sso/login 404，密码/邀请路径不受影响）。
 * 模拟件口径：IdP 断言 = HMAC-SHA256(secret) 签名的 `username.expiresEpoch`；平台只验证签名与有效期，
 * 再按用户名绑定已邀请账号（不自动建号——账号先经邀请制存在）。
 */
@Slf4j
@Service
public class SsoService {

    private final UserRepository userRepository;
    private final JwtTokenProvider jwtTokenProvider;

    @Value("${sso.enabled:false}")
    private boolean enabled;
    @Value("${sso.secret:}")
    private String secret;

    public SsoService(UserRepository userRepository, JwtTokenProvider jwtTokenProvider) {
        this.userRepository = userRepository;
        this.jwtTokenProvider = jwtTokenProvider;
    }

    public boolean isEnabled() {
        return enabled && secret != null && !secret.isBlank();
    }

    public enum LoginResult { OK, NOT_CONFIGURED, BAD_TOKEN, EXPIRED, NO_ACCOUNT, DISABLED }

    public record LoginOutcome(LoginResult result, String token, String message) {}

    /** 断言校验 + 账号绑定 + 签发平台 JWT。 */
    public LoginOutcome login(String assertion) {
        if (!isEnabled()) {
            return new LoginOutcome(LoginResult.NOT_CONFIGURED, null, "SSO 未配置，请使用邀请登录");
        }
        if (assertion == null || !assertion.contains(".")) {
            return new LoginOutcome(LoginResult.BAD_TOKEN, null, "断言格式非法");
        }
        int dot = assertion.lastIndexOf('.');
        String payload = assertion.substring(0, dot);
        String signature = assertion.substring(dot + 1);
        if (!signature.equals(sign(payload))) {
            return new LoginOutcome(LoginResult.BAD_TOKEN, null, "断言签名不符");
        }
        int sep = payload.lastIndexOf('.');
        if (sep <= 0) {
            return new LoginOutcome(LoginResult.BAD_TOKEN, null, "断言格式非法");
        }
        String username = payload.substring(0, sep);
        long expires;
        try {
            expires = Long.parseLong(payload.substring(sep + 1));
        } catch (NumberFormatException e) {
            return new LoginOutcome(LoginResult.BAD_TOKEN, null, "断言格式非法");
        }
        if (expires < System.currentTimeMillis() / 1000) {
            return new LoginOutcome(LoginResult.EXPIRED, null, "断言已过期");
        }
        Optional<UserRepository.UserWithPassword> user = userRepository.findByUsername(username);
        if (user.isEmpty()) {
            return new LoginOutcome(LoginResult.NO_ACCOUNT, null, "账号未经邀请制建号，无法绑定");
        }
        if (!"ACTIVE".equals(user.get().status())) {
            return new LoginOutcome(LoginResult.DISABLED, null, "账号已停用");
        }
        String jwt = jwtTokenProvider.generateToken(username, user.get().role());
        log.info("[SSO] 登录成功 username={}", username);
        return new LoginOutcome(LoginResult.OK, jwt, null);
    }

    /** 与模拟件共享的断言签名（供 E2E 生成/平台校验，双方用同一 sso.secret）。 */
    public static String signWith(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC 不可用", e);
        }
    }

    private String sign(String payload) {
        return signWith(secret, payload);
    }
}
