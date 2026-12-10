package com.huawei.hisi.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.service.SsoService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * SSO 登录（v7.0 M5.2）：企业统一身份断言 → 绑定邀请制账号 → 签发平台 JWT。
 * 未配置 → 404（回退邀请登录，密码/邀请路径不受影响）。
 */
@RestController
@RequestMapping("/api/auth/sso")
@RequiredArgsConstructor
public class SsoController {

    private final SsoService ssoService;

    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, Object> body) {
        String assertion = body.get("assertion") == null ? null : String.valueOf(body.get("assertion"));
        SsoService.LoginOutcome outcome = ssoService.login(assertion);
        return switch (outcome.result()) {
            case OK -> ApiResponse.success(Map.of("token", outcome.token()));
            case NOT_CONFIGURED -> ApiResponse.<Map<String, Object>>builder()
                    .code(404).message(outcome.message()).build();
            case BAD_TOKEN, EXPIRED -> ApiResponse.<Map<String, Object>>builder()
                    .code(401).message(outcome.message()).build();
            case NO_ACCOUNT, DISABLED -> ApiResponse.<Map<String, Object>>builder()
                    .code(403).message(outcome.message()).build();
        };
    }
}
