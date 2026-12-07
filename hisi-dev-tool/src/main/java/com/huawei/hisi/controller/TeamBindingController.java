package com.huawei.hisi.controller;

import com.huawei.hisi.config.JwtTokenProvider;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.UserRepository.UserWithPassword;
import com.huawei.hisi.service.MulticaBindingService;
import com.huawei.hisi.service.MulticaClient;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * multica 账号绑定（v6.0 team-platform，design §4.1）。
 *
 * <p>成员首次使用提交 multica PAT → 后端调 multica 核验身份 → 记录
 * multica_user_id 与 PAT 哈希 → 签发（刷新）HiSi 会话。换绑/解绑需 ADMIN。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/team/bind")
@RequiredArgsConstructor
public class TeamBindingController {

    private final MulticaBindingService bindingService;
    private final UserRepository userRepository;
    private final JwtTokenProvider tokenProvider;

    public record BindRequest(String pat) {
    }

    /** 当前绑定状态（自服务查询）。 */
    @GetMapping
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        UserWithPassword user = userRepository.findByUsername(ctx.username()).orElse(null);
        if (user == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        Map<String, Object> data = new HashMap<>();
        data.put("bound", userRepository.getMulticaUserId(user.id()).isPresent());
        data.put("multicaUserId", userRepository.getMulticaUserId(user.id()).orElse(null));
        return ApiResponse.success(data);
    }

    /** 绑定（首次绑定自服务）；已绑定后换绑需 ADMIN。 */
    @PostMapping
    public ApiResponse<Map<String, Object>> bind(HttpServletRequest request, @RequestBody BindRequest req) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        UserWithPassword user = userRepository.findByUsername(ctx.username()).orElse(null);
        if (user == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        if (!MulticaBindingService.looksLikePat(req == null ? null : req.pat())) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("PAT 格式无效（应为 mul_ 开头）").build();
        }
        boolean alreadyBound = userRepository.getMulticaUserId(user.id()).isPresent();
        if (alreadyBound && !ctx.isAdmin()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("换绑需管理员操作").build();
        }
        try {
            MulticaBindingService.BindResult result = bindingService.bind(user.id(), user.username(), req.pat());
            Map<String, Object> data = new HashMap<>();
            data.put("multicaUserId", result.multicaUserId());
            data.put("multicaEmail", result.multicaEmail());
            data.put("multicaName", result.multicaName());
            data.put("token", tokenProvider.generateToken(user.username(), user.role()));
            return ApiResponse.success(data);
        } catch (MulticaClient.MulticaUnreachableException e) {
            return ApiResponse.<Map<String, Object>>builder().code(502).message("multica 服务不可达").build();
        } catch (IllegalArgumentException e) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message(e.getMessage()).build();
        } catch (IllegalStateException e) {
            return ApiResponse.<Map<String, Object>>builder().code(409).message(e.getMessage()).build();
        }
    }

    /** 解绑指定用户（ADMIN；拦截器已对 DELETE 做 ADMIN 闸，此处兜底）。 */
    @DeleteMapping("/{username}")
    public ApiResponse<Void> unbind(HttpServletRequest request, @PathVariable String username) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<Void>builder().code(401).message("请先登录").build();
        }
        if (!ctx.isAdmin()) {
            return ApiResponse.<Void>builder().code(403).message("解绑需管理员操作").build();
        }
        UserWithPassword target = userRepository.findByUsername(username).orElse(null);
        if (target == null) {
            return ApiResponse.<Void>builder().code(404).message("用户不存在").build();
        }
        bindingService.unbind(target.id(), target.username());
        return ApiResponse.success(null);
    }
}
