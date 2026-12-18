package com.huawei.hisi.project.remote.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitCredentialServiceTest {

    private GitCredentialService service;

    @BeforeEach
    void setUp() {
        service = new GitCredentialService("test-key-0fedcba9876543210fedcba987654321");
    }

    @Test
    @DisplayName("encrypt then decrypt returns original password")
    void encryptDecrypt_roundTrip() {
        String original = "my-secret-password";
        String encrypted = service.encrypt(original);
        assertThat(encrypted).isNotEqualTo(original);
        String decrypted = service.decrypt(encrypted);
        assertThat(decrypted).isEqualTo(original);
    }

    @Test
    @DisplayName("encrypt produces different ciphertext each time (random IV)")
    void encrypt_differentIvEachTime() {
        String encrypted1 = service.encrypt("same-password");
        String encrypted2 = service.encrypt("same-password");
        assertThat(encrypted1).isNotEqualTo(encrypted2);
    }

    @Test
    @DisplayName("null or empty input returns as-is")
    void encryptDecrypt_nullOrEmpty() {
        assertThat(service.encrypt(null)).isNull();
        assertThat(service.encrypt("")).isEmpty();
        assertThat(service.decrypt(null)).isNull();
        assertThat(service.decrypt("")).isEmpty();
    }

    @Test
    @DisplayName("没配密钥：不再用代码里那个公开的默认密钥——在本机生成随机密钥存成文件，重启后还能解开")
    void withoutAConfiguredKeyARandomKeyIsGeneratedAndReused(@TempDir Path dir) throws Exception {
        Path keyFile = dir.resolve(".hisi-devtool/secret.key");
        GitCredentialService first = new GitCredentialService(null, keyFile);
        String encrypted = first.encrypt("git-password");

        assertThat(keyFile).exists();
        assertThat(Files.readString(keyFile).trim()).hasSizeGreaterThanOrEqualTo(32)
                .doesNotContain(GitCredentialService.LEGACY_DEFAULT_KEY);

        GitCredentialService afterRestart = new GitCredentialService(null, keyFile);
        assertThat(afterRestart.decrypt(encrypted)).isEqualTo("git-password");

        // 新密钥加密的东西，拿着旧的默认密钥解不开
        GitCredentialService withLegacyKey = new GitCredentialService(GitCredentialService.LEGACY_DEFAULT_KEY, keyFile);
        assertThatThrownBy(() -> withLegacyKey.decrypt(encrypted)).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("升级前用默认密钥加密的凭据仍然解得开（现密钥解不开时兜底再试一次旧密钥）；真解不开的照旧报错")
    void credentialsEncryptedWithTheOldDefaultKeyStillDecrypt(@TempDir Path dir) {
        Path keyFile = dir.resolve("secret.key");
        String legacy = new GitCredentialService(GitCredentialService.LEGACY_DEFAULT_KEY, keyFile).encrypt("old-password");

        GitCredentialService upgraded = new GitCredentialService("a-proper-key-configured-0123456789", keyFile);

        assertThat(upgraded.decrypt(legacy)).isEqualTo("old-password");
        assertThatThrownBy(() -> upgraded.decrypt("not-a-valid-ciphertext")).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("配了密钥就用配的，不读也不写密钥文件；密钥文件写不了时用临时随机密钥，不退回公开的默认密钥")
    void configuredKeyWinsAndUnwritableKeyFileDoesNotFallBackToThePublicDefault(@TempDir Path dir) throws Exception {
        Path unused = dir.resolve("secret.key");
        GitCredentialService configured = new GitCredentialService("configured-key-0123456789abcdef", unused);
        assertThat(configured.decrypt(configured.encrypt("x"))).isEqualTo("x");
        assertThat(unused).doesNotExist();

        Path blocker = dir.resolve("blocker");
        Files.writeString(blocker, "a file where a directory would need to be");
        GitCredentialService scratch = new GitCredentialService(null, blocker.resolve("secret.key"));
        assertThat(scratch.decrypt(scratch.encrypt("x"))).isEqualTo("x");
        String scratchEncrypted = scratch.encrypt("y");
        GitCredentialService withLegacyKey = new GitCredentialService(GitCredentialService.LEGACY_DEFAULT_KEY, unused);
        assertThatThrownBy(() -> withLegacyKey.decrypt(scratchEncrypted))
                .as("临时随机密钥加密的东西，旧默认密钥解不开")
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("太短的密钥不算配置了（和以前一样），同样走密钥文件")
    void tooShortKeyCountsAsUnconfigured(@TempDir Path dir) {
        Path keyFile = dir.resolve("secret.key");
        new GitCredentialService("short", keyFile);
        assertThat(keyFile).exists();
    }
}
