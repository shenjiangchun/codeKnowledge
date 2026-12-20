package com.huawei.hisi.fixengine.executor;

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
 * 交付提交时不带平台自己落在工作区里的文件（2026-12-19 真机：交付分支里多了
 * .hisi-devtool/merge-analysis/&lt;run&gt;.json 和 e2e-start.log）；交付也可以只提交调用方给定的路径
 * （工作台用 DevelopStage.changesIn 定清单，构建产物不在里面——2026-12-20 真机：交付分支带了 28 个
 * target/ 下的文件，含 19.6 MB 的 jar）。真实 git 仓库。
 */
@DisplayName("交付提交排除平台自己的路径")
class GitExecutorTest {

    @TempDir
    Path repo;

    @Test
    @DisplayName("默认暂存命令：全部改动，但排除 .hisi-devtool 与 e2e-start.log")
    void defaultStageCommandExcludesPlatformOwnPaths() {
        assertThat(GitExecutor.addAllCommand()).containsExactly(
                "git", "add", "-A", "--", ".", ":(exclude).hisi-devtool", ":(exclude)e2e-start.log");
    }

    @Test
    @DisplayName("平台自己的路径：本身、它下面的都算；只是名字开头像的不算")
    void platformOwnPathsAreRecognisedAlsoBelowTheTopLevel() {
        assertThat(GitExecutor.isPlatformOwnPath(".hisi-devtool")).isTrue();
        assertThat(GitExecutor.isPlatformOwnPath(".hisi-devtool/merge-analysis/7.json")).isTrue();
        assertThat(GitExecutor.isPlatformOwnPath(".hisi-devtool\\e2e\\app.log")).isTrue();
        assertThat(GitExecutor.isPlatformOwnPath("e2e-start.log")).isTrue();
        assertThat(GitExecutor.isPlatformOwnPath("e2e-start.log.1")).isFalse();
        assertThat(GitExecutor.isPlatformOwnPath("docs/e2e-start.log")).isFalse();
        assertThat(GitExecutor.isPlatformOwnPath("src/main/java/App.java")).isFalse();
    }

    @Test
    @DisplayName("只提交给定的路径：改了的、新加的、删了的都进；没列的（比如构建产物）不进，也还留在工作区")
    void commitPathsCommitsExactlyTheGivenPaths() throws Exception {
        assumeTrue(gitAvailable(), "这台机器的 PATH 里没有 git");
        git("init", "-q");
        git("config", "user.email", "tester@example.com");
        git("config", "user.name", "tester");
        write("src/A.java", "old\n");
        write("src/B.java", "to be deleted\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");

        write("src/A.java", "new\n");
        Files.delete(repo.resolve("src/B.java"));
        write("src/C.java", "new file\n");
        write("target/classes/A.class", "class\n");
        write("notes.txt", "没列在清单里\n");

        String head = new GitExecutor().commitPaths(repo.toString(), "fix: 自动修复（SDD 流程）",
                List.of("src/A.java", "src/B.java", "src/C.java"));

        assertThat(head).isEqualTo(git("rev-parse", "HEAD").trim());
        assertThat(committed()).containsExactlyInAnyOrder("src/A.java", "src/B.java", "src/C.java");
        assertThat(git("status", "--porcelain", "--untracked-files=all"))
                .isEqualTo("?? notes.txt\n?? target/classes/A.class\n");
    }

    @Test
    @DisplayName("清单是空的：提交一个空提交，不往里收任何东西")
    void commitPathsWithNothingToDeliverMakesAnEmptyCommit() throws Exception {
        assumeTrue(gitAvailable(), "这台机器的 PATH 里没有 git");
        git("init", "-q");
        git("config", "user.email", "tester@example.com");
        git("config", "user.name", "tester");
        write("src/A.java", "old\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
        write("target/classes/A.class", "class\n");

        String head = new GitExecutor().commitPaths(repo.toString(), "fix: 自动修复（SDD 流程）", List.of());

        assertThat(head).isNotBlank();
        assertThat(committed()).isEmpty();
        assertThat(git("rev-list", "--count", "HEAD").trim()).isEqualTo("2");
    }

    /** HEAD 这一次提交带上的文件。 */
    private List<String> committed() throws Exception {
        String out = git("--no-pager", "show", "--pretty=format:", "--name-only", "HEAD");
        List<String> files = new ArrayList<>();
        for (String line : out.split("\\R")) {
            if (!line.isBlank()) {
                files.add(line.trim());
            }
        }
        return files;
    }

    @Test
    @DisplayName("在真实仓库里执行：源码改动与新增文件被暂存，平台自己的两个路径不被暂存")
    void platformOwnPathsStayOutOfTheStagedSet() throws Exception {
        assumeTrue(gitAvailable(), "这台机器的 PATH 里没有 git");
        git("init", "-q");
        git("config", "user.email", "tester@example.com");
        git("config", "user.name", "tester");
        write("src/Main.java", "old\n");
        git("add", "-A");
        git("commit", "-q", "-m", "init");

        write("src/Main.java", "new\n");
        write("src/New.java", "new file\n");
        write(".hisi-devtool/merge-analysis/7.json", "{}\n");
        write("e2e-start.log", "started\n");

        // addAllCommand() 自带开头的 "git"；这里的 git(...) 只收参数
        List<String> add = GitExecutor.addAllCommand();
        git(add.subList(1, add.size()).toArray(new String[0]));

        assertThat(staged()).containsExactlyInAnyOrder("src/Main.java", "src/New.java");
    }

    private List<String> staged() throws Exception {
        String out = git("--no-pager", "diff", "--cached", "--name-only");
        List<String> files = new ArrayList<>();
        for (String line : out.split("\\R")) {
            if (!line.isBlank()) {
                files.add(line.trim());
            }
        }
        return files;
    }

    private void write(String relative, String content) throws IOException {
        Path file = repo.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private String git(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(1, TimeUnit.MINUTES)).as("git " + String.join(" ", args) + " 及时结束").isTrue();
        assertThat(process.exitValue()).as("git " + String.join(" ", args) + "：" + output).isZero();
        return output;
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
