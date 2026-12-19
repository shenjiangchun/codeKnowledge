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
 * .hisi-devtool/merge-analysis/&lt;run&gt;.json 和 e2e-start.log）。真实 git 仓库。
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
