package com.huawei.hisi.service;

import com.huawei.hisi.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * multica 账号绑定（v6.0 team-platform，design §4.1）。
 *
 * <p>成员首次使用时提交 multica PAT → 后端调 multica 核验身份 → 记录
 * multica_user_id 与 PAT 哈希（<b>PAT 不落库明文</b>）。换绑/解绑需管理员。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MulticaBindingService {

    private final MulticaClient multicaClient;
    private final UserRepository userRepository;

    /** 绑定结果：multica 身份 + 刷新后的 HiSi 会话令牌（"签发会话"）。 */
    public record BindResult(String multicaUserId, String multicaEmail, String multicaName) {
    }

    /** 校验 PAT 形状：mul_ + 40 位十六进制。 */
    public static boolean looksLikePat(String pat) {
        return pat != null && pat.matches("mul_[0-9a-f]{40}");
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 绑定（首次绑定自服务；已绑定的换绑由 ADMIN 调用方控制，见控制器）。 */
    public BindResult bind(Long userId, String username, String pat) {
        MulticaClient.MulticaIdentity identity;
        try {
            identity = multicaClient.verifyPat(pat);
        } catch (MulticaClient.MulticaUnreachableException e) {
            throw e;
        }
        if (identity == null) {
            throw new IllegalArgumentException("PAT 无效");
        }
        // 一个 multica 账号只允许绑定一个 HiSi 账号
        if (userRepository.existsByMulticaUserId(identity.userId(), userId)) {
            throw new IllegalStateException("该 multica 账号已绑定其他 HiSi 账号");
        }
        userRepository.updateMulticaBinding(userId, identity.userId(), sha256Hex(pat));
        log.info("[TeamBind] 绑定成功 user={} multica={}", username, identity.userId());
        return new BindResult(identity.userId(), identity.email(), identity.name());
    }

    public void unbind(Long userId, String username) {
        userRepository.clearMulticaBinding(userId);
        log.info("[TeamBind] 解绑 user={}", username);
    }
}
