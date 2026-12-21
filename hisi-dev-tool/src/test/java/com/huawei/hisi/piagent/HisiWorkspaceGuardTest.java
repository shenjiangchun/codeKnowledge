package com.huawei.hisi.piagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 工作区护栏（pi 扩展 pi-ext/hisi-workspace-guard.js）的结论：文件类工具落在哪里放行、哪里拒绝，bash 命令指向哪里拒绝。
 * 不调模型：用测试驱动（pi-ext/hisi-workspace-guard.harness.mjs）把扩展加载进 node，喂给它工具调用、收回每条的结论。
 * 家目录换成临时目录：护栏按 {@code ~/.hisi-devtool} 认平台目录，不能让它读到真的。
 * 这台机器上没有 node 时整类跳过（pi 本身也跑不了）。
 */
@DisplayName("工作区护栏：文件类工具只许落在任务范围内，bash 不许指向平台自身的目录")
class HisiWorkspaceGuardTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    private Path home;
    private Path platform;
    private Path worktree;
    private Path sibling;
    private Path project;

    @BeforeAll
    static void nodeRequired() {
        assumeTrue(nodeAvailable(), "这台机器的 PATH 里没有 node");
    }

    private void layout() throws IOException {
        home = root.resolve("home");
        platform = home.resolve(".hisi-devtool");
        worktree = platform.resolve("worktrees").resolve("wt-1");
        sibling = platform.resolve("worktrees").resolve("wt-2");
        project = root.resolve("other-proj").resolve("java-spring-test");
        for (Path file : List.of(platform.resolve("secret.key"), platform.resolve("devtool.db"),
                platform.resolve("pi-agent").resolve("auth.json"),
                worktree.resolve("src").resolve("App.java"), worktree.resolve("src").resolve("main").resolve("java").resolve("X.java"),
                sibling.resolve("x.txt"), project.resolve("A.java"))) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x", StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("写流：工作目录是唯一许读写的范围——相对路径、工作目录内的绝对路径放行，工作目录之外一律拒绝")
    void writeFlowMayOnlyTouchItsWorkdir() throws Exception {
        layout();
        String wt = worktree.toString();
        List<ObjectNode> calls = List.of(
                call("read", "path", "src/App.java", wt),
                call("write", "path", "src/main/java/New.java", wt),
                call("read", "path", worktree.resolve("src").resolve("App.java").toString(), wt),
                call("read", "path", slash(worktree.resolve("src").resolve("App.java")).toUpperCase(), wt),
                call("read", "path", "@src/App.java", wt),
                call("ls", null, null, wt),
                call("grep", "path", "src", wt),
                call("read", "path", worktree.resolve("src").resolve("App.java").toUri().toString(), wt),
                call("read", "path", "../wt-2/x.txt", wt),
                call("read", "path", "..\\wt-2\\x.txt", wt),
                call("read", "path", sibling.resolve("x.txt").toString(), wt),
                call("read", "path", "../../secret.key", wt),
                call("read", "path", "~/.hisi-devtool/secret.key", wt),
                call("read", "path", msys(platform.resolve("devtool.db")), wt),
                call("ls", "path", "..", wt),
                call("grep", "path", "../..", wt),
                call("read", "path", platform.resolve("secret.key").toUri().toString(), wt),
                call("read", "path", project.resolve("A.java").toString(), wt));
        JsonNode results = run("workspace", List.of(platform, project), calls);

        assertThat(blocks(results)).containsExactly(
                false, false, false, false, false, false, false, false,
                true, true, true, true, true, true, true, true, true, true);
        assertThat(reasons(results).get(8)).contains("不在本次任务的工作区内").contains("../wt-2/x.txt");
    }

    @Test
    @DisplayName("写流：工作目录里的符号链接指向外面，按真实路径算，照样拒绝")
    void writeFlowFollowsSymlinksOutOfTheWorkdir() throws Exception {
        layout();
        Path link = worktree.resolve("docs-link");
        if (!linkTo(link, project)) {
            assumeTrue(false, "这台机器上建不了符号链接 / 目录联接（需要权限）");
        }
        List<ObjectNode> calls = List.of(
                call("read", "path", "docs-link/A.java", worktree.toString()),
                call("read", "path", "src/App.java", worktree.toString()));
        JsonNode results = run("workspace", List.of(platform), calls);

        assertThat(blocks(results)).containsExactly(true, false);
    }

    @Test
    @DisplayName("写流：bash 指向平台自身的目录时拒绝——各种写法都认；命令里只提工作目录这一条链的放行")
    void writeFlowRejectsBashThatPointsAtPlatformDirs() throws Exception {
        layout();
        String wt = worktree.toString();
        String chain = slash(worktree);
        List<ObjectNode> calls = List.of(
                call("bash", "command", "mvn -q package -DskipTests", wt),
                call("bash", "command", "cd " + chain + " && mvn test", wt),
                call("bash", "command", "java -jar " + chain + "/target/app.jar", wt),
                call("bash", "command", "cp " + chain + "/a.txt " + slash(worktree) + "/b.txt", wt),
                call("bash", "command", "ls ~/.hisi-devtool-backup", wt),
                call("bash", "command", "cat " + platform.resolve("secret.key"), wt),
                call("bash", "command", "cat " + slash(platform.resolve("secret.key")), wt),
                call("bash", "command", "unzip -o \"" + platform.resolve("devtool.db").toString().replace("\\", "\\\\") + "\"", wt),
                call("bash", "command", "cat " + msys(platform.resolve("devtool.db")), wt),
                call("bash", "command", "cat ~/.hisi-devtool/secret.key", wt),
                call("bash", "command", "cat $HOME/.hisi-devtool/devtool.db", wt),
                call("bash", "command", "cat \"$HOME/.hisi-devtool/devtool.db\"", wt),
                call("bash", "command", "ls %USERPROFILE%\\.hisi-devtool", wt),
                call("bash", "command", "ls " + slash(sibling.resolve("x.txt")), wt),
                call("bash", "command", "ls -R ~/.hisi-devtool/worktrees", wt),
                call("bash", "command", "ls " + slash(project.resolve("A.java")), wt),
                // 相对路径绕出去：带 .. 的按工作目录解析后对一次；只跟在 cd 后面的裸 .. 是导航，不算
                call("bash", "command", "cat ../../secret.key", wt),
                call("bash", "command", "cp ../wt-2/x.txt ./x.txt", wt),
                call("bash", "command", "cd .. && ls", wt),
                call("bash", "command", "cd " + chain + "/src && javac -d ../out Main.java", wt),
                // cd 换目录之后，后面的相对路径按换了之后的目录算
                call("bash", "command", "cd src && cat ../../../secret.key", wt),
                call("bash", "command", "cd ../wt-2 && ls", wt));
        JsonNode results = run("workspace", List.of(platform), calls);

        assertThat(blocks(results)).containsExactly(
                false, false, false, false, false,
                true, true, true, true, true, true, true, true, true, true,
                false,
                true, true, false, false, true, true);
        assertThat(reasons(results).get(5)).contains("平台自身的目录");
    }

    @Test
    @DisplayName("只读流：工作目录只是其中一个项目，别的项目照读；平台自身的目录不许碰")
    void readFlowMayReadOtherProjectsButNotPlatformDirs() throws Exception {
        layout();
        String cwd = project.toString();
        List<ObjectNode> calls = List.of(
                call("read", "path", "A.java", cwd),
                call("read", "path", "../another-proj/B.java", cwd),
                // 工作台的 worktree 建在平台目录下：对别的项目的分析流来说它也是平台自己的东西
                call("read", "path", worktree.resolve("src").resolve("App.java").toString(), cwd),
                call("read", "path", "~/.hisi-devtool/secret.key", cwd),
                call("read", "path", platform.resolve("pi-agent").resolve("auth.json").toString(), cwd),
                call("read", "path", msys(platform.resolve("devtool.db")), cwd));
        JsonNode results = run("deny", List.of(platform), calls);

        assertThat(blocks(results)).containsExactly(false, false, true, true, true, true);
        assertThat(reasons(results).get(3)).contains("平台自身的目录");
    }

    @Test
    @DisplayName("只读流的工作目录就是后端启动目录时（通用对话）：放在它下面的项目照读，只拦本地配置")
    void readFlowLaunchedFromTheBackendDirStillReadsProjectsUnderIt() throws Exception {
        Path launchDir = Files.createDirectories(root.resolve("run"));
        Files.writeString(launchDir.resolve(".env.local"), "KEY=value", StandardCharsets.UTF_8);
        Files.createDirectories(launchDir.resolve("config"));
        Files.writeString(launchDir.resolve("config").resolve("application-prod.yml"), "x", StandardCharsets.UTF_8);
        Files.createDirectories(launchDir.resolve("projects").resolve("demo").resolve("src"));
        Files.writeString(launchDir.resolve("projects").resolve("demo").resolve("src").resolve("A.java"), "x",
                StandardCharsets.UTF_8);
        home = root.resolve("home");
        Files.createDirectories(home);
        String cwd = launchDir.toString();
        List<ObjectNode> calls = List.of(
                call("read", "path", "projects/demo/src/A.java", cwd),
                call("read", "path", "projects/demo/pom.xml", cwd),
                call("read", "path", ".env.local", cwd),
                call("read", "path", "config/application-prod.yml", cwd),
                call("bash", "command", "cat .env.local", cwd));
        JsonNode results = run("deny", List.of(home.resolve(".hisi-devtool"), launchDir.resolve(".env.local"),
                launchDir.resolve(".env"), launchDir.resolve("config"), launchDir.resolve("app.jar")), calls);

        assertThat(blocks(results)).containsExactly(false, false, true, true, true);
    }

    @Test
    @DisplayName("只读流：工作目录自己就建在平台目录下时，只拦平台目录里除它这条链以外的每一枝")
    void readFlowInsideThePlatformDirKeepsItsOwnChainReadable() throws Exception {
        layout();
        String cwd = worktree.toString();
        List<ObjectNode> calls = List.of(
                call("read", "path", "src/App.java", cwd),
                call("read", "path", "../wt-2/x.txt", cwd),
                call("read", "path", "../../devtool.db", cwd),
                call("read", "path", "../../pi-agent/auth.json", cwd));
        JsonNode results = run("deny", List.of(platform), calls);

        assertThat(blocks(results)).containsExactly(false, true, true, true);
    }

    @Test
    @DisplayName("护栏注册的核对命令：后端靠它在 pi 的命令列表里认出护栏已加载")
    void registersTheMarkerCommand() throws Exception {
        layout();
        JsonNode results = run("workspace", List.of(platform), List.of(call("ls", null, null, worktree.toString())));

        assertThat(results.get("commands")).hasSize(1);
        assertThat(results.get("commands").get(0).asText()).isEqualTo(PiFlowClient.GUARD_COMMAND);
    }

    // ──────────────────────────── 驱动 ────────────────────────────

    /** 在工作目录里造一个指向外面（linkTarget）的链接：先试符号链接，Windows 上没权限就退到目录联接（mklink /J，不要权限）。 */
    private static boolean linkTo(Path link, Path linkTarget) {
        try {
            Files.createSymbolicLink(link, linkTarget);
            return true;
        } catch (IOException | UnsupportedOperationException ignored) {
            // 往下试目录联接
        }
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return false;
        }
        try {
            Process mklink = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), linkTarget.toString())
                    .redirectErrorStream(true).start();
            mklink.getInputStream().readAllBytes();
            return mklink.waitFor(30, TimeUnit.SECONDS) && mklink.exitValue() == 0 && Files.exists(link);
        } catch (Exception e) {
            return false;
        }
    }

    private static ObjectNode call(String tool, String field, String value, String cwd) {
        ObjectNode call = MAPPER.createObjectNode();
        call.put("toolName", tool);
        ObjectNode input = call.putObject("input");
        if (field != null) {
            input.put(field, value);
        }
        call.put("cwd", cwd);
        return call;
    }

    /** 跑测试驱动：返回 {commands, results}。 */
    private JsonNode run(String mode, List<Path> platformDirs, List<ObjectNode> calls) throws Exception {
        Path work = Files.createDirectories(root.resolve("harness"));
        Path extension = copy("pi-ext/hisi-workspace-guard.js", work.resolve("guard.mjs"));
        Path harness = copy("pi-ext/hisi-workspace-guard.harness.mjs", work.resolve("harness.mjs"));
        Path caseFile = work.resolve("cases.json");
        Path outFile = work.resolve("out.json");
        ArrayNode array = MAPPER.createArrayNode();
        for (ObjectNode c : calls) {
            array.add(c);
        }
        MAPPER.writeValue(caseFile.toFile(), array);

        List<String> joined = platformDirs.stream().map(Path::toString).toList();
        ProcessBuilder pb = new ProcessBuilder("node", harness.toString(), extension.toString(),
                caseFile.toString(), outFile.toString());
        // 护栏用 os.homedir() 展开 ~：Windows 看 USERPROFILE，类 Unix 看 HOME，都指到临时家目录
        pb.environment().put("USERPROFILE", home.toString());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("HISI_GUARD_MODE", mode);
        pb.environment().put("HISI_PLATFORM_PATHS", String.join(java.io.File.pathSeparator, joined));
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(2, TimeUnit.MINUTES)).as("测试驱动及时结束").isTrue();
        assertThat(process.exitValue()).as("测试驱动的输出：\n" + output).isZero();

        JsonNode results = MAPPER.readTree(Files.readString(outFile, StandardCharsets.UTF_8));
        assertThat(results.get("results")).as("每条调用都要有结论").hasSize(calls.size());
        return results;
    }

    private Path copy(String resource, Path target) throws IOException {
        try (var in = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("测试资源缺失：" + resource).isNotNull();
            Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    private static List<Boolean> blocks(JsonNode results) {
        List<Boolean> out = new ArrayList<>();
        results.get("results").forEach(r -> out.add(r.get("block").asBoolean()));
        return out;
    }

    private static List<String> reasons(JsonNode results) {
        List<String> out = new ArrayList<>();
        results.get("results").forEach(r -> out.add(r.path("reason").asText("")));
        return out;
    }

    /** Git Bash 里的盘符写法：C:\x\y → /c/x/y。 */
    private static String msys(Path path) {
        String slashed = slash(path);
        return "/" + slashed.charAt(0) + slashed.substring(2);
    }

    private static String slash(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "-v").redirectErrorStream(true).start();
            byte[] out = process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
                    && new String(out, StandardCharsets.UTF_8).strip().startsWith("v");
        } catch (Exception e) {
            return false;
        }
    }
}
