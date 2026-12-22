package com.huawei.hisi.piagent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * agent-browser CLI 的安装与调用（2026-12-22，Piora 内核借鉴 P2）：浏览器工具的后端。
 * 调研结论（用户拍板）：CLI 本体是原生 Rust（本机 25 MB，含 win32-x64 二进制），零 Playwright/Puppeteer 依赖，
 * 浏览器内核走 CDP——用 {@code AGENT_BROWSER_EXECUTABLE_PATH} 指向系统 Edge/Chrome（Windows 自带，零捆绑）；
 * 机器上没有浏览器时 CLI 自己会报错。离线包与 pi 同一套打法：classpath zip + SHA-256 校验 + 首启解压，npm 兜底。
 */
@Slf4j
@Component
public class BrowserToolService {

    /** 离线包（classpath 资源）：agent-browser 全量 node_modules 的 zip。 */
    public static final String OFFLINE_PACKAGE = "pi-offline/agent-browser.zip";
    /** 离线包的 SHA-256。 */
    public static final String OFFLINE_SHA256 = "pi-offline/agent-browser.zip.sha256";
    /** 锁定版本（zip 里的 package.json 版本按它复核）。 */
    public static final String PACKAGE_VERSION = "0.45.1";

    private final PiAgentProperties properties;
    private final PiAgentInstaller installer;

    private volatile Path cli;

    public BrowserToolService(PiAgentProperties properties, PiAgentInstaller installer) {
        this.properties = properties;
        this.installer = installer;
    }

    /** 装好并返回 CLI 可执行文件路径；装不上返回 null（工具报「浏览器不可用」）。 */
    public synchronized Path ensureCli() {
        if (cli != null && Files.isExecutable(cli)) {
            return cli;
        }
        PiAgentProperties.Browser cfg = properties.getBrowser();
        if (cfg == null || !cfg.isEnabled()) {
            return null;
        }
        try {
            Path root = installer.installDir() == null
                    ? Path.of(properties.getInstallDir()).toAbsolutePath().normalize()
                    : installer.installDir();
            Path dir = root.resolve("browser");
            Path entry = dir.resolve("node_modules").resolve("@agent-browser").resolve("cli-win32-x64-msvc")
                    .resolve("bin").resolve("agent-browser.exe");
            if (!Files.exists(entry)) {
                if (!installOffline(dir) && !installNpm(dir)) {
                    return null;
                }
            }
            cli = entry;
            log.info("[BrowserTool] 就绪: {}", entry);
            return cli;
        } catch (Exception e) {
            log.warn("[BrowserTool] 安装/初始化失败: {}", e.getMessage());
            return null;
        }
    }

    private boolean installOffline(Path dir) throws Exception {
        ClassLoader loader = getClass().getClassLoader();
        if (loader.getResource(OFFLINE_PACKAGE) == null || loader.getResource(OFFLINE_SHA256) == null) {
            return false;
        }
        String expected = new String(loader.getResourceAsStream(OFFLINE_SHA256).readAllBytes(), StandardCharsets.UTF_8)
                .trim().toLowerCase(Locale.ROOT);
        Files.createDirectories(dir);
        Path temp = dir.resolve(".agent-browser-offline-" + System.nanoTime() + ".zip");
        try {
            String actual;
            try (InputStream in = loader.getResourceAsStream(OFFLINE_PACKAGE);
                 OutputStream out = Files.newOutputStream(temp)) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                actual = HexFormat.of().formatHex(digest.digest());
            }
            if (!expected.equals(actual)) {
                log.warn("[BrowserTool] 离线包 SHA-256 不符，回退 npm");
                return false;
            }
            int files = PiAgentInstaller.unzipTo(temp, dir);
            log.info("[BrowserTool] 离线安装完成（{} 个文件，无需网络）", files);
            return true;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private boolean installNpm(Path dir) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String npm = windows ? "npm.cmd" : "npm";
        ProcessBuilder pb = new ProcessBuilder(npm, "install",
                "--prefix", dir.toString(), "--no-save", "--no-audit", "--no-fund", "--loglevel", "error",
                "--registry", properties.getRegistry(), "agent-browser@" + PACKAGE_VERSION);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(5, TimeUnit.MINUTES) || process.exitValue() != 0) {
            log.warn("[BrowserTool] npm install 失败：{}", output.substring(Math.max(0, output.length() - 500)));
            return false;
        }
        return true;
    }

    /** 跑一条 CLI 命令（会话默认，超时按命令类型给）。返回 {exitCode, output}；CLI 不可用返回 null。 */
    public RunResult run(List<String> args, long timeoutSeconds) {
        Path cliPath = ensureCli();
        if (cliPath == null) {
            return null;
        }
        try {
            List<String> command = new ArrayList<>();
            command.add(cliPath.toString());
            command.addAll(args);
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            String executable = properties.getBrowser() == null ? null : properties.getBrowser().getExecutablePath();
            if (executable != null && !executable.isBlank()) {
                pb.environment().put("AGENT_BROWSER_EXECUTABLE_PATH", executable);
            }
            Process process = pb.start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return new RunResult(-1, "浏览器命令超时（" + timeoutSeconds + "s）", true);
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new RunResult(process.exitValue(), output.trim(), false);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("[BrowserTool] 调用失败: {}", e.getMessage());
            return new RunResult(-1, "浏览器命令执行失败：" + e.getMessage(), true);
        }
    }

    public record RunResult(int exitCode, String output, boolean timedOut) {
    }
}
