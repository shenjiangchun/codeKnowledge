package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 浏览器工具后端：离线包解压出 CLI（与 pi 同一套校验/解压助手）、开关关闭不可用、离线包与 sha 配套。
 * 不在这里真起浏览器——真机冒烟（系统 Edge 的 open/snapshot/click）在验证探针里做。
 */
@DisplayName("BrowserToolService installs the agent-browser CLI offline")
class BrowserToolServiceTest {

    @TempDir
    Path dir;

    private final PiAgentInstaller installer = mock(PiAgentInstaller.class);
    private final PiAgentProperties properties = new PiAgentProperties();

    @Test
    @DisplayName("离线包解压出 CLI（无需网络）；同一安装目录重复调用不再重装")
    void theOfflinePackageInstallsTheCli() {
        when(installer.installDir()).thenReturn(dir.resolve("pi"));
        BrowserToolService service = new BrowserToolService(properties, installer);

        Path cli = service.ensureCli();

        assertThat(cli).isNotNull();
        assertThat(cli).exists();
        assertThat(cli.toString()).contains("agent-browser");
        assertThat(service.ensureCli()).isEqualTo(cli);
    }

    @Test
    @DisplayName("开关关闭：浏览器工具不可用（工具侧报「浏览器不可用」）")
    void disabledMeansUnavailable() {
        properties.getBrowser().setEnabled(false);
        BrowserToolService service = new BrowserToolService(properties, installer);

        assertThat(service.ensureCli()).isNull();
    }

    @Test
    @DisplayName("离线包随包发布且与摘要一致")
    void offlinePackageShipsWithMatchingChecksum() throws Exception {
        try (var zip = getClass().getClassLoader().getResourceAsStream(BrowserToolService.OFFLINE_PACKAGE);
             var sha = getClass().getClassLoader().getResourceAsStream(BrowserToolService.OFFLINE_SHA256)) {
            assertThat(zip).isNotNull();
            assertThat(sha).isNotNull();
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = zip.read(buf)) > 0) {
                digest.update(buf, 0, n);
            }
            String expected = new String(sha.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .trim().toLowerCase(java.util.Locale.ROOT);
            assertThat(java.util.HexFormat.of().formatHex(digest.digest())).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("离线包里有 win32-x64 的 CLI 可执行文件（中央目录锁定）")
    void theOfflinePackageCarriesTheWindowsCli() throws Exception {
        boolean found = false;
        try (var zip = new java.util.zip.ZipInputStream(
                getClass().getClassLoader().getResourceAsStream(BrowserToolService.OFFLINE_PACKAGE))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.getName().replace('\\', '/').endsWith("@agent-browser/cli-win32-x64-msvc/bin/agent-browser.exe")) {
                    found = true;
                    break;
                }
            }
        }
        assertThat(found).as("离线包里没有 win32-x64 的 agent-browser.exe（检查打包脚本）").isTrue();
    }
}
