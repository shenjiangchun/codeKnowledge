package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.Environment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 启动自检：pi 是否算“已安装”，以及没装上时会不会在流执行前补装。
 * 不真的跑 node/npm——安装本身由真机冷启动验证，这里锁死判据与补装的触发条件。
 */
@DisplayName("PiAgentInstaller 启动自检与补装")
class PiAgentInstallerTest {

    private static final String VERSION = "1.6.0";

    private final ObjectMapper mapper = new ObjectMapper();

    @TempDir
    Path dir;

    @Test
    @DisplayName("进程内 MCP 条目只有 type 与 url：绝不带令牌请求头或环境变量引用")
    void inprocMcpEntryNeverCarriesTokenHeader() {
        Map<String, Object> entry = PiAgentInstaller.inprocServerEntry("http://localhost:8080/mcp");

        assertThat(entry.keySet()).containsExactlyInAnyOrder("type", "url");
        assertThat(entry.get("url")).isEqualTo("http://localhost:8080/mcp");
        assertThat(entry.toString()).as("无用户令牌管道，任何环境变量引用都会让 MCP 服务连接失败")
                .doesNotContain("${")
                .doesNotContain("X-Scope-Token")
                .doesNotContain("HISI_SCOPE_TOKEN");
    }

    @Test
    @DisplayName("版本一致且 CLI 入口在 → 已安装")
    void matchingVersionWithCliEntryIsInstalled() throws Exception {
        writePackageJson(VERSION);
        touch(cli());

        assertThat(PiAgentInstaller.isInstalled(packageJson(), cli(), VERSION, mapper)).isTrue();
    }

    @Test
    @DisplayName("有 package.json 但入口缺失（装到一半被打断）→ 不算已安装")
    void packageJsonWithoutCliEntryIsNotInstalled() throws Exception {
        writePackageJson(VERSION);

        assertThat(PiAgentInstaller.isInstalled(packageJson(), cli(), VERSION, mapper))
                .as("只看 package.json 会把半截安装当成已安装").isFalse();
    }

    @Test
    @DisplayName("入口在但版本与锁定版本不一致 → 不算已安装")
    void versionMismatchIsNotInstalled() throws Exception {
        writePackageJson("1.5.0");
        touch(cli());

        assertThat(PiAgentInstaller.isInstalled(packageJson(), cli(), VERSION, mapper)).isFalse();
    }

    @Test
    @DisplayName("什么都没装 → 不算已安装")
    void nothingInstalledIsNotInstalled() {
        assertThat(PiAgentInstaller.isInstalled(packageJson(), cli(), VERSION, mapper)).isFalse();
    }

    @Test
    @DisplayName("平台自身的路径：平台主目录、启动目录里的本地配置都在；落在平台主目录里的不再单列，另配在别处的配置目录单列")
    void platformPathsAreDedupedByContainment() {
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        Path launchDir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();

        List<Path> defaults = PiAgentInstaller.platformPaths(home.resolve(".hisi-devtool").resolve("pi-agent"), null);

        assertThat(defaults).contains(home.resolve(".hisi-devtool"), launchDir.resolve(".env.local"),
                launchDir.resolve(".env"), launchDir.resolve("config"));
        assertThat(defaults).noneMatch(p -> p.getFileName().toString().equals("pi-agent"));
        // 启动目录本身不整个算进来：项目常常就放在它下面
        assertThat(defaults).doesNotContain(launchDir);

        Path customAgentDir = dir.resolve("elsewhere-agent");
        assertThat(PiAgentInstaller.platformPaths(customAgentDir, null)).contains(customAgentDir);
    }

    @Test
    @DisplayName("跑 jar 时的代码来源：从 Spring Boot 可执行 jar 的 jar:nested:… 里取外层 jar 文件，不交给 Path.of(URI)")
    void codeSourceOfANestedJarIsTheJarFile() {
        // 2026-12-21 真机：Path.of(URI) 对这个地址给的是 zip 文件系统里的根目录，换成 Windows 路径就是盘符根 C:\——
        // 整个 C 盘被当成了「平台自身的目录」，需求分析的智能体连项目根目录都 ls 不了
        assertThat(PiAgentInstaller.localFilePath(java.net.URI.create(
                "jar:nested:file:///C:/tmp/hisi_kb/ux_study/run/devTools-7.0.0.125438.jar/!BOOT-INF/classes/!/")))
                .isEqualTo(Path.of("C:/tmp/hisi_kb/ux_study/run/devTools-7.0.0.125438.jar"));
        assertThat(PiAgentInstaller.localFilePath(java.net.URI.create("jar:file:///C:/x/app.jar!/BOOT-INF/classes/")))
                .isEqualTo(Path.of("C:/x/app.jar"));
        assertThat(PiAgentInstaller.localFilePath(java.net.URI.create("file:///C:/x/classes/")))
                .isEqualTo(Path.of("C:/x/classes"));
        // 认不出是本机文件的不要（宁可少列一条平台路径，也不能列出一个把什么都套进去的）
        assertThat(PiAgentInstaller.localFilePath(java.net.URI.create("jar:nested:/C:/x/app.jar/!x!/"))).isNull();
        assertThat(PiAgentInstaller.localFilePath(null)).isNull();
    }

    @Test
    @DisplayName("护栏放开的技能目录：装在 skills/<名字> 下的给整个 skills 目录，落在它里面的不再单列；没给技能时为空")
    void readableKitsCollapseToTheSkillsRoot() {
        Path agent = dir.resolve("agent");

        List<Path> kits = PiAgentInstaller.readableKits(List.of(
                agent.resolve("skills").resolve("architecture-review"),
                agent.resolve("skills").resolve("java-fix-tdd"),
                agent.resolve("skills").resolve("deep").resolve("kit"),
                Path.of("D:/elsewhere/my-skill")));

        assertThat(kits).containsExactlyInAnyOrder(agent.resolve("skills"), Path.of("D:/elsewhere/my-skill"));
        assertThat(PiAgentInstaller.readableKits(List.of())).isEmpty();
        assertThat(PiAgentInstaller.readableKits(null)).isEmpty();
    }

    @Test
    @DisplayName("护栏扩展随包发布：落在配置目录的 extensions/ 下，内容就是 pi-ext/ 里的那份")
    void guardExtensionShipsAsAClasspathResource() throws Exception {
        assertThat(PiAgentInstaller.guardExtensionIn(dir))
                .isEqualTo(dir.resolve("extensions").resolve("hisi-workspace-guard.js"));
        try (var in = getClass().getClassLoader().getResourceAsStream("pi-ext/hisi-workspace-guard.js")) {
            assertThat(in).as("护栏扩展缺失时，带文件工具的流会因「护栏缺失」拒绝执行").isNotNull();
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(text).contains("tool_call").contains(PiFlowClient.GUARD_COMMAND).contains("HISI_PLATFORM_PATHS")
                    .contains("HISI_SKILL_PATHS");
        }
    }

    @Test
    @DisplayName("未就绪且总开关开启 → 流执行前重新触发安装")
    void notReadyTriggersInstallAgain() {
        PiAgentProperties properties = new PiAgentProperties();
        properties.setEnabled(true);
        PiAgentInstaller installer = spy(new PiAgentInstaller(properties, mock(Environment.class), new com.huawei.hisi.llmgateway.LlmGatewayProperties(), new com.huawei.hisi.skill.SkillCatalog()));
        doNothing().when(installer).ensure();

        installer.ensureReady();

        verify(installer).ensure();
    }

    @Test
    @DisplayName("总开关关闭 → 不反复重试")
    void disabledNeverRetries() {
        PiAgentProperties properties = new PiAgentProperties();
        properties.setEnabled(false);
        PiAgentInstaller installer = spy(new PiAgentInstaller(properties, mock(Environment.class), new com.huawei.hisi.llmgateway.LlmGatewayProperties(), new com.huawei.hisi.skill.SkillCatalog()));
        doNothing().when(installer).ensure();

        installer.ensureReady();

        verify(installer, never()).ensure();
    }

    private Path packageJson() {
        return dir.resolve("node_modules").resolve("@earendil-works").resolve("pi-coding-agent").resolve("package.json");
    }

    private Path cli() {
        return packageJson().resolveSibling("dist").resolve("bundle").resolve("cli.js");
    }

    private void writePackageJson(String version) throws Exception {
        Files.createDirectories(packageJson().getParent());
        Files.writeString(packageJson(), "{\"version\": \"" + version + "\"}");
    }

    private static void touch(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        Files.createFile(file);
    }
}
