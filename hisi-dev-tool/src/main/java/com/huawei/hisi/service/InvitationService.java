package com.huawei.hisi.service;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;

/**
 * 邀请制账号（v7.0 M1）：管理员/项目负责人建号或生成一次性邀请链接（可绑定项目），
 * 被邀者凭令牌设置密码激活；令牌只落库哈希，7 天有效，激活即失效。
 */
@Service
public class InvitationService {

    /** 邀请令牌有效期：7 天。 */
    static final long INVITE_TTL_SECONDS = 7L * 24 * 3600;

    private final UserRepository userRepo;
    private final ProjectRepository projectRepo;
    private final PasswordEncoder passwordEncoder;
    private final SecureRandom secureRandom = new SecureRandom();

    public InvitationService(UserRepository userRepo, ProjectRepository projectRepo,
                             PasswordEncoder passwordEncoder) {
        this.userRepo = userRepo;
        this.projectRepo = projectRepo;
        this.passwordEncoder = passwordEncoder;
    }

    /** 建号结果：initialPassword 模式无令牌；邀请模式带一次性明文令牌（仅此一次可见）。 */
    public record CreateResult(User user, String inviteToken, long expiresAtSeconds) {}

    /**
     * 创建用户。校验失败抛 {@link IllegalArgumentException}（控制器映射为 400）。
     * 权限：ADMIN 可建任何账号；非 ADMIN 仅可为「自己负责的项目」建绑定账号。
     */
    public CreateResult createInvite(SecurityContext creator, String username, String role,
                                     String projectId, String initialPassword) {
        return createInvite(creator, username, role, projectId, initialPassword, null);
    }

    /** 同上，并登记姓名（2026-12-15：建号时可以填姓名）。 */
    public CreateResult createInvite(SecurityContext creator, String username, String role,
                                     String projectId, String initialPassword, String displayName) {
        if (creator == null) {
            throw new IllegalArgumentException("未登录");
        }
        if (username == null || username.length() < 2 || username.length() > 32) {
            throw new IllegalArgumentException("用户名长度需在2-32之间");
        }
        if (!"ADMIN".equals(role) && !"MEMBER".equals(role)) {
            throw new IllegalArgumentException("角色必须是 ADMIN 或 MEMBER");
        }
        if (!creator.isAdmin()) {
            if (projectId == null) {
                throw new IllegalArgumentException("仅管理员可创建无项目绑定的用户");
            }
            Long creatorId = userRepo.findByUsername(creator.username())
                    .map(UserRepository.UserWithPassword::id).orElse(null);
            boolean lead = creatorId != null
                    && projectRepo.findMember(projectId, creatorId)
                    .filter(m -> "LEAD".equals(m.role())).isPresent();
            if (!lead) {
                throw new IllegalArgumentException("仅管理员或该项目负责人可创建绑定该项目的用户");
            }
        }
        if (userRepo.existsByUsername(username)) {
            throw new IllegalArgumentException("用户名已存在");
        }

        if (initialPassword != null && !initialPassword.isBlank()) {
            User user = userRepo.save(username, passwordEncoder.encode(initialPassword), role, displayName);
            return new CreateResult(user, null, 0);
        }
        String token = randomToken();
        long expiresAt = System.currentTimeMillis() / 1000 + INVITE_TTL_SECONDS;
        User user = userRepo.saveInvited(username, role, sha256(token), expiresAt, projectId, displayName);
        return new CreateResult(user, token, expiresAt);
    }

    /** 按明文令牌解析待激活邀请（未过期、未激活）。 */
    public Optional<UserRepository.InviteRow> resolve(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return userRepo.findInvitedByTokenHash(sha256(token), System.currentTimeMillis() / 1000);
    }

    /**
     * 激活：设置密码 → ACTIVE，令牌一次性失效；邀请绑定项目时同时生效成员身份。
     */
    public Optional<User> activate(String token, String password) {
        Optional<UserRepository.InviteRow> row = resolve(token);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        UserRepository.InviteRow invite = row.get();
        boolean ok = userRepo.activate(invite.id(), passwordEncoder.encode(password));
        if (!ok) {
            return Optional.empty();
        }
        if (invite.projectId() != null) {
            projectRepo.upsertMember(invite.projectId(), invite.id(), "MEMBER");
        }
        return Optional.of(new User(invite.id(), invite.username(), invite.role(), "ACTIVE", null, null));
    }

    /**
     * 重发邀请：给待激活账号换一枚新令牌，旧的立即作废。返回带明文令牌的结果（仅此一次可见）；
     * 不是待激活账号返回空（2026-12-15 之前邀请链接发出去就没法再发）。
     */
    public Optional<CreateResult> resendInvite(Long userId) {
        String token = randomToken();
        long expiresAt = System.currentTimeMillis() / 1000 + INVITE_TTL_SECONDS;
        if (!userRepo.reinvite(userId, sha256(token), expiresAt)) {
            return Optional.empty();
        }
        return Optional.of(new CreateResult(userRepo.findById(userId).orElse(null), token, expiresAt));
    }

    /**
     * 管理员直接给待激活账号设密码：账号随即激活，原邀请链接作废，邀请绑定的项目成员身份照常生效。
     * 2026-12-15 之前「重置密码」用在待激活账号上提示成功，但账号还是待激活，对方仍然登录不了。
     *
     * @return 是不是走了「激活」这条路（false 表示账号本来就不是待激活状态）
     */
    public boolean setPasswordAndActivate(Long userId, String rawPassword) {
        Optional<String> projectId = userRepo.findInviteProjectId(userId);
        if (!userRepo.activate(userId, passwordEncoder.encode(rawPassword))) {
            return false;
        }
        projectId.ifPresent(id -> projectRepo.upsertMember(id, userId, "MEMBER"));
        return true;
    }

    static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
