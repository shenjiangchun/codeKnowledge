package com.huawei.hisi.controller;

import com.huawei.hisi.config.JwtTokenProvider;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.InvitationService;
import com.huawei.hisi.service.SseTicketService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final UserRepository userRepo;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider tokenProvider;
    private final SseTicketService sseTicketService;
    private final InvitationService invitationService;

    public AuthController(UserRepository userRepo, PasswordEncoder passwordEncoder, JwtTokenProvider tokenProvider,
                          SseTicketService sseTicketService, InvitationService invitationService) {
        this.userRepo = userRepo;
        this.passwordEncoder = passwordEncoder;
        this.tokenProvider = tokenProvider;
        this.sseTicketService = sseTicketService;
        this.invitationService = invitationService;
    }

    /**
     * SSE 一次性票据（v6.0 T1.4）：EventSource 无法携带 Authorization 头，
     * 前端先经本端点（Bearer 鉴权）换取 60 秒一次性票据，再以 ?ticket= 打开流。
     */
    @PostMapping("/sse-ticket")
    public ApiResponse<Map<String, Object>> sseTicket(HttpServletRequest request, @RequestBody Map<String, String> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.error(401, "请先登录");
        }
        String path = body == null ? null : body.get("path");
        if (!sseTicketService.isAllowedPath(path)) {
            return ApiResponse.error(400, "非法的 SSE 路径");
        }
        String ticket = sseTicketService.mint(ctx.username(), ctx.role(), path);
        return ApiResponse.success(Map.of("ticket", ticket, "expiresIn", SseTicketService.TTL_MS / 1000));
    }

    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, String> body) {
        String username = body.get("username");
        String password = body.get("password");
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return ApiResponse.error(400, "用户名和密码不能为空");
        }

        var userOpt = userRepo.findByUsername(username);
        if (userOpt.isEmpty() || !passwordEncoder.matches(password, userOpt.get().password())) {
            return ApiResponse.error(401, "用户名或密码错误");
        }
        var user = userOpt.get();
        if ("DISABLED".equals(user.status())) {
            return ApiResponse.error(403, "账号已禁用，请联系管理员");
        }
        if ("INVITED".equals(user.status())) {
            return ApiResponse.error(403, "账号尚未激活，请先通过邀请链接设置密码");
        }
        String token = tokenProvider.generateToken(user.username(), user.role());
        return ApiResponse.success(loginPayload(token, user.username(), user.role(), user.id()));
    }

    /** 登录态响应：令牌 + 用户名 + 角色 + 姓名（2026-12-15：没填姓名时是空串，页面退回显示用户名）。 */
    private Map<String, Object> loginPayload(String token, String username, String role, Long userId) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("token", token);
        out.put("username", username);
        out.put("role", role);
        out.put("displayName", displayNameOf(userId));
        return out;
    }

    private String displayNameOf(Long userId) {
        return userId == null ? "" : userRepo.findById(userId).map(User::displayName).filter(n -> !n.isBlank()).orElse("");
    }

    /** 邀请信息（匿名）：邀请页展示被邀用户名与绑定项目。 */
    @GetMapping("/invite-info")
    public ApiResponse<Map<String, Object>> inviteInfo(@RequestParam String token) {
        Optional<UserRepository.InviteRow> row = invitationService.resolve(token);
        if (row.isEmpty()) {
            return ApiResponse.error(404, "邀请不存在或已过期");
        }
        UserRepository.InviteRow invite = row.get();
        return ApiResponse.success(Map.of(
                "username", invite.username(),
                "role", invite.role(),
                "projectId", invite.projectId() == null ? "" : invite.projectId()
        ));
    }

    /** 邀请激活（匿名）：被邀者凭一次性令牌设置密码，激活后自动登录（v7.0 M1 邀请制）。可以顺手填姓名（≤32 字）。 */
    @PostMapping("/activate")
    public ApiResponse<Map<String, Object>> activate(@RequestBody Map<String, String> body) {
        String token = body.get("token");
        String password = body.get("password");
        if (token == null || token.isBlank()) {
            return ApiResponse.error(400, "缺少邀请令牌");
        }
        if (password == null || password.length() < 4) {
            return ApiResponse.error(400, "密码长度不能少于4位");
        }
        String displayName = body.get("displayName");
        if (displayName != null && displayName.trim().length() > 32) {
            return ApiResponse.error(400, "姓名不能超过 32 个字");
        }
        Optional<User> activated = invitationService.activate(token, password);
        if (activated.isEmpty()) {
            return ApiResponse.error(404, "邀请不存在、已过期或已激活");
        }
        User user = activated.get();
        if (displayName != null && !displayName.isBlank()) {
            userRepo.setDisplayName(user.id(), displayName);
        }
        String jwt = tokenProvider.generateToken(user.username(), user.role());
        return ApiResponse.success(loginPayload(jwt, user.username(), user.role(), user.id()));
    }

    @GetMapping("/me")
    public ApiResponse<Map<String, String>> me(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.success(null);
        }
        Map<String, String> out = new java.util.LinkedHashMap<>();
        out.put("username", ctx.username());
        out.put("role", ctx.role());
        out.put("displayName", userRepo.findByUsername(ctx.username())
                .flatMap(u -> userRepo.findById(u.id()).map(User::displayName))
                .filter(n -> n != null && !n.isBlank()).orElse(""));
        return ApiResponse.success(out);
    }
}
