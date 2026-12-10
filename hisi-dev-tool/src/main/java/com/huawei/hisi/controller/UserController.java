package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.InvitationService;
import com.huawei.hisi.service.SeatService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/users")
public class UserController {

    private final UserRepository userRepo;
    private final InvitationService invitationService;
    private final PasswordEncoder passwordEncoder;
    private final SeatService seatService;

    public UserController(UserRepository userRepo, InvitationService invitationService,
                          PasswordEncoder passwordEncoder, SeatService seatService) {
        this.userRepo = userRepo;
        this.invitationService = invitationService;
        this.passwordEncoder = passwordEncoder;
        this.seatService = seatService;
    }

    @GetMapping
    public ApiResponse<List<User>> list() {
        return ApiResponse.success(userRepo.findAll());
    }

    /**
     * 邀请制建号（v7.0 M1）：ADMIN 可建任何账号；项目负责人仅可建绑定自己负责项目的账号。
     * body: {username, role, password?, projectId?}——不带 password 走邀请令牌激活，带 password 直接可登录。
     */
    @PostMapping
    public ApiResponse<Map<String, Object>> create(HttpServletRequest request, @RequestBody Map<String, String> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.error(401, "请先登录");
        }
        String username = body.get("username");
        String role = body.getOrDefault("role", "MEMBER");
        String password = body.get("password");
        String projectId = blankToNull(body.get("projectId"));
        try {
            InvitationService.CreateResult result =
                    invitationService.createInvite(ctx, username, role, projectId, password);
            // v7.0 M5.6：建号后席位检查（达上限提醒 root，不阻断建号）
            seatService.checkAndRemind();
            if (result.inviteToken() == null) {
                return ApiResponse.success(Map.of("id", result.user().id(),
                        "username", result.user().username(), "role", result.user().role(),
                        "status", result.user().status(), "mode", "password"));
            }
            return ApiResponse.success(Map.of("id", result.user().id(),
                    "username", result.user().username(), "role", result.user().role(),
                    "status", result.user().status(), "mode", "invite",
                    "inviteToken", result.inviteToken(), "expiresAt", result.expiresAtSeconds()));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(400, e.getMessage());
        }
    }

    @PutMapping("/{id}/role")
    public ApiResponse<Void> changeRole(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String role = body.get("role");
        if (!"ADMIN".equals(role) && !"MEMBER".equals(role)) {
            return ApiResponse.error(400, "角色必须是 ADMIN 或 MEMBER");
        }
        boolean ok = userRepo.updateRole(id, role);
        if (!ok) {
            return ApiResponse.error(404, "用户不存在");
        }
        return ApiResponse.success(null);
    }

    /** 禁用/启用（v7.0 M1）。root 不可禁用，避免平台失管。 */
    @PutMapping("/{id}/status")
    public ApiResponse<Void> changeStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String status = body.get("status");
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
            return ApiResponse.error(400, "状态必须是 ACTIVE 或 DISABLED");
        }
        if ("DISABLED".equals(status) && "root".equals(usernameOf(id))) {
            return ApiResponse.error(400, "root 账号不可禁用");
        }
        boolean ok = userRepo.setStatus(id, status);
        if (!ok) {
            return ApiResponse.error(404, "用户不存在");
        }
        return ApiResponse.success(null);
    }

    /** 重置密码（v7.0 M1）：管理员设置新密码，用户随后可用新密码登录。 */
    @PostMapping("/{id}/reset-password")
    public ApiResponse<Void> resetPassword(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String password = body.get("password");
        if (password == null || password.length() < 4) {
            return ApiResponse.error(400, "密码长度不能少于4位");
        }
        boolean ok = userRepo.updatePassword(id, passwordEncoder.encode(password));
        if (!ok) {
            return ApiResponse.error(404, "用户不存在");
        }
        return ApiResponse.success(null);
    }

    private String usernameOf(Long id) {
        return userRepo.findAll().stream().filter(u -> u.id().equals(id))
                .map(User::username).findFirst().orElse("");
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
