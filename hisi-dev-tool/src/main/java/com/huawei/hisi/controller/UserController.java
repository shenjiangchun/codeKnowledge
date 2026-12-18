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
import java.util.Optional;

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
        // 姓名（2026-12-15 以前建号只有用户名，成员之间只认得出一串账号名）
        String displayName = blankToNull(body.get("displayName"));
        if (displayName != null && displayName.length() > 32) {
            return ApiResponse.error(400, "姓名不能超过 32 个字");
        }
        // 用户名格式校验（2026-12-16 角色复测：bad name!、带空格的账号被静默创建）
        String usernameProblem = usernameProblem(username);
        if (usernameProblem != null) {
            return ApiResponse.error(400, usernameProblem);
        }
        try {
            InvitationService.CreateResult result =
                    invitationService.createInvite(ctx, username, role, projectId, password, displayName);
            // v7.0 M5.6：建号后席位检查（达上限提醒 root，不阻断建号）
            seatService.checkAndRemind();
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("id", result.user().id());
            data.put("username", result.user().username());
            data.put("displayName", result.user().displayName() == null ? "" : result.user().displayName());
            data.put("role", result.user().role());
            data.put("status", result.user().status());
            if (result.inviteToken() == null) {
                data.put("mode", "password");
            } else {
                data.put("mode", "invite");
                data.put("inviteToken", result.inviteToken());
                data.put("expiresAt", result.expiresAtSeconds());
            }
            return ApiResponse.success(data);
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(400, e.getMessage());
        }
    }

    /** 改自己的姓名（登录即可）。 */
    @PutMapping("/me/display-name")
    public ApiResponse<Void> myDisplayName(HttpServletRequest request, @RequestBody Map<String, String> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.error(401, "请先登录");
        }
        Long id = userRepo.findByUsername(ctx.username()).map(UserRepository.UserWithPassword::id).orElse(null);
        return id == null ? ApiResponse.error(404, "用户不存在") : rename(id, body.get("displayName"));
    }

    /** 管理员改任何人的姓名（清空传空字符串）。 */
    @PutMapping("/{id}/display-name")
    public ApiResponse<Void> displayName(@PathVariable Long id, @RequestBody Map<String, String> body) {
        if (!userRepo.existsById(id)) {
            return ApiResponse.error(404, "用户不存在");
        }
        return rename(id, body.get("displayName"));
    }

    private ApiResponse<Void> rename(Long id, String raw) {
        String name = blankToNull(raw);
        if (name != null && name.length() > 32) {
            return ApiResponse.error(400, "姓名不能超过 32 个字");
        }
        return userRepo.setDisplayName(id, name) ? ApiResponse.success(null)
                : ApiResponse.error(500, "姓名没有保存成功：数据库还没有升级出「姓名」这一列，重启一次后端再试");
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

    /**
     * 重置密码（v7.0 M1）：管理员设置新密码，用户随后可用新密码登录。
     * 待激活的账号设完密码即激活（2026-12-15 之前提示成功，但账号还是待激活，对方仍然登录不了）；
     * 这时 {@code data.activated=true}。给用户看的说明同时放在顶层 message 和 data.message 里
     * （前端统一的请求封装在成功时只返回 data）。
     */
    @PostMapping("/{id}/reset-password")
    public ApiResponse<Map<String, Object>> resetPassword(@PathVariable Long id, @RequestBody Map<String, String> body) {
        String password = body.get("password");
        if (password == null || password.length() < 4) {
            return ApiResponse.error(400, "密码长度不能少于4位");
        }
        String note;
        boolean activated;
        if (invitationService.setPasswordAndActivate(id, password)) {
            activated = true;
            note = "密码已设置，账号已激活：可以直接用新密码登录，原邀请链接作废";
        } else {
            if (!userRepo.updatePassword(id, passwordEncoder.encode(password))) {
                return ApiResponse.error(404, "用户不存在");
            }
            activated = false;
            note = "密码已重置，下次登录请用新密码";
        }
        return ApiResponse.<Map<String, Object>>builder().code(200).message(note)
                .data(Map.<String, Object>of("activated", activated, "message", note)).build();
    }

    /** 重发邀请链接：给待激活账号换一枚新令牌（旧的作废）。明文令牌只在这一次返回里可见。 */
    @PostMapping("/{id}/resend-invite")
    public ApiResponse<Map<String, Object>> resendInvite(@PathVariable Long id) {
        Optional<InvitationService.CreateResult> resent = invitationService.resendInvite(id);
        if (resent.isEmpty()) {
            return ApiResponse.error(409, "只有待激活的账号可以重发邀请；已激活的直接用「重置密码」");
        }
        InvitationService.CreateResult result = resent.get();
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("id", result.user().id());
        data.put("username", result.user().username());
        data.put("displayName", result.user().displayName() == null ? "" : result.user().displayName());
        data.put("status", result.user().status());
        data.put("mode", "invite");
        data.put("inviteToken", result.inviteToken());
        data.put("expiresAt", result.expiresAtSeconds());
        return ApiResponse.success(data);
    }

    /** 删除账号：只能删从没激活过的（邀请发错了人）。已经在用的账号有各种记录引用着，请改为禁用。 */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable Long id) {
        String username = usernameOf(id);
        if (username.isEmpty()) {
            return ApiResponse.error(404, "用户不存在");
        }
        if ("root".equals(username)) {
            return ApiResponse.error(400, "root 账号不可删除");
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx != null && username.equals(ctx.username())) {
            return ApiResponse.error(400, "不能删除自己的账号");
        }
        if (!userRepo.deleteInvited(id)) {
            return ApiResponse.error(409, "只有还没激活过的账号可以删除；已经在用的账号请改为禁用");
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

    /**
     * 用户名格式校验（2026-12-16 角色复测：bad name!、带空格等用户名被静默创建）。
     * 合法 = 字母/数字/点/下划线/连字符，2–32 位；不合法返回给用户看的问题说明，合法返回 null。
     */
    private static String usernameProblem(String username) {
        if (username == null || username.isBlank()) {
            return "用户名不能为空";
        }
        String trimmed = username.trim();
        if (trimmed.length() < 2 || trimmed.length() > 32) {
            return "用户名要 2–32 个字符";
        }
        if (!trimmed.matches("[A-Za-z0-9._-]+")) {
            return "用户名只允许字母、数字、点、下划线、连字符（不能有空格或其它符号）";
        }
        if (!trimmed.equals(username)) {
            return "用户名首尾不能有空格";
        }
        return null;
    }
}
