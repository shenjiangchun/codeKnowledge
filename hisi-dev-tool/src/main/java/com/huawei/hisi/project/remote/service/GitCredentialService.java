package com.huawei.hisi.project.remote.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Git 凭据的加解密（AES-GCM）。
 *
 * <p>密钥来源（2026-12-15 改）：配置了 {@code hisi.encrypt.key} 就用它；没配置时在本机数据目录下
 * （{@code ~/.hisi-devtool/secret.key}）生成一个随机密钥并保存——以前是退回代码里一个写死的默认密钥，
 * 而这份代码是公开的，等于没加密。用旧默认密钥加密过的凭据仍然解得开（解密时兜底再试一次旧密钥），
 * 新写入的一律用新密钥。</p>
 */
@Slf4j
@Service
public class GitCredentialService {

    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int GCM_TAG_LENGTH = 128;
    private static final int IV_LENGTH = 12;
    /** 密钥文件里至少要有这么多字符（生成的密钥是 32 字节随机数的 Base64，44 个字符）。 */
    private static final int MIN_STORED_KEY_CHARS = 32;

    /** 旧版本没配密钥时用的那个写死的密钥：只用来解开当年用它加密的凭据，不再用于加密任何新数据。 */
    static final String LEGACY_DEFAULT_KEY = "hisi-default-key-0123456789abcdef";

    private final SecretKeySpec keySpec;
    private final SecretKeySpec legacyKeySpec;

    @Autowired
    public GitCredentialService(@Value("${hisi.encrypt.key:#{null}}") String key) {
        this(key, Path.of(System.getProperty("user.home"), ".hisi-devtool", "secret.key"));
    }

    GitCredentialService(String key, Path keyFile) {
        this.keySpec = new SecretKeySpec(keyBytes(effectiveKey(key, keyFile)), "AES");
        this.legacyKeySpec = new SecretKeySpec(keyBytes(LEGACY_DEFAULT_KEY), "AES");
    }

    /** 生效的密钥：配置了就用配置的；没配置就用密钥文件里的，文件没有就生成一个写进去。 */
    static String effectiveKey(String configured, Path keyFile) {
        if (configured != null && configured.length() >= 16) {
            return configured;
        }
        try {
            if (Files.isRegularFile(keyFile)) {
                String stored = Files.readString(keyFile).trim();
                if (stored.length() >= MIN_STORED_KEY_CHARS) {
                    log.info("[GitCredentialService] 未配置 hisi.encrypt.key，使用本机数据目录下的密钥文件 {}", keyFile);
                    return stored;
                }
            }
            String generated = Base64.getEncoder().encodeToString(randomBytes());
            Files.createDirectories(keyFile.getParent());
            Files.writeString(keyFile, generated + "\n");
            restrictPermissions(keyFile);
            log.warn("[GitCredentialService] 未配置 hisi.encrypt.key：已在本机生成随机密钥并保存到 {}。"
                    + "换机器或删掉这个文件后，已保存的 Git 凭据将解不开、需要重新录入；正式环境请在配置里显式指定密钥。", keyFile);
            return generated;
        } catch (Exception e) {
            // 连密钥文件都写不了（只读目录之类）：这次运行先用临时随机密钥顶着，不退回那个公开的默认密钥
            log.error("[GitCredentialService] 密钥文件读写失败 {}：{}；本次运行使用临时随机密钥，重启后本次保存的凭据将解不开",
                    keyFile, e.getMessage());
            return Base64.getEncoder().encodeToString(randomBytes());
        }
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    /** 能设 POSIX 权限的系统上只留本人可读写；Windows 等设不了就算了（文件本来就在本人的 home 目录下）。 */
    private static void restrictPermissions(Path keyFile) {
        try {
            Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // 文件系统不支持 POSIX 权限
        } catch (Exception e) {
            log.debug("[GitCredentialService] 设置密钥文件权限失败: {}", e.getMessage());
        }
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) return plaintext;
        try {
            byte[] iv = new byte[IV_LENGTH];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(GCM_TAG_LENGTH, iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes());
            byte[] combined = new byte[IV_LENGTH + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, IV_LENGTH);
            System.arraycopy(encrypted, 0, combined, IV_LENGTH, encrypted.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new RuntimeException("Encryption failed", e);
        }
    }

    /** 现在的密钥解不开时，再用旧默认密钥试一次（兼容升级前保存的凭据）；都解不开才报错。 */
    public String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isEmpty()) return ciphertext;
        try {
            return decryptWith(keySpec, ciphertext);
        } catch (Exception currentKeyFailed) {
            try {
                String legacy = decryptWith(legacyKeySpec, ciphertext);
                log.warn("[GitCredentialService] 有一条凭据还是用升级前的默认密钥加密的；请重新保存一次，让它换成新密钥");
                return legacy;
            } catch (Exception legacyAlsoFailed) {
                throw new RuntimeException("Decryption failed", currentKeyFailed);
            }
        }
    }

    private static String decryptWith(SecretKeySpec key, String ciphertext) throws Exception {
        byte[] combined = Base64.getDecoder().decode(ciphertext);
        byte[] iv = new byte[IV_LENGTH];
        System.arraycopy(combined, 0, iv, 0, IV_LENGTH);
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_LENGTH, iv));
        byte[] decrypted = cipher.doFinal(combined, IV_LENGTH, combined.length - IV_LENGTH);
        return new String(decrypted);
    }

    /** 密钥字符串取前 32 字节当 AES-256 密钥（一直以来的做法，改了旧数据就解不开了）。 */
    private static byte[] keyBytes(String key) {
        byte[] keyBytes = key.getBytes();
        byte[] paddedKey = new byte[32];
        System.arraycopy(keyBytes, 0, paddedKey, 0, Math.min(keyBytes.length, 32));
        return paddedKey;
    }
}
