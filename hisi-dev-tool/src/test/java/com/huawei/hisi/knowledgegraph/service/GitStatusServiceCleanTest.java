package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.model.GitStatus;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 「工作目录是否干净」对工具自己写进被分析项目的产物（.hisi-devtool/）的口径。
 * 背景：深度分析把证据包归档到 <项目>/.hisi-devtool/arch-evidence/（daad7dc），而建图入口把未跟踪文件也算作
 * 「未提交的更改」——做过一次深度分析的项目就再也建不了图（2026-12-08 全量 E2E 的建图排队步暴露）。
 */
class GitStatusServiceCleanTest {

    private final GitStatusService service = new GitStatusService();

    @Test
    @DisplayName("porcelain 行：只有 ?? .hisi-devtool/ 及其下的未跟踪文件算工具自己的产物")
    void ownUntrackedArtifact_porcelainLines() {
        assertThat(GitStatusService.isOwnUntrackedArtifact("?? .hisi-devtool/")).isTrue();
        assertThat(GitStatusService.isOwnUntrackedArtifact("?? .hisi-devtool/arch-evidence/arch-1.json")).isTrue();
        assertThat(GitStatusService.isOwnUntrackedArtifact("?? \".hisi-devtool/arch-evidence/\\345\\212\\225.json\"")).isTrue();
        // 已跟踪文件的改动（哪怕在工具目录下）、其它未跟踪文件、名字相近的目录都不算
        assertThat(GitStatusService.isOwnUntrackedArtifact(" M .hisi-devtool/arch-evidence/arch-1.json")).isFalse();
        assertThat(GitStatusService.isOwnUntrackedArtifact("?? src/New.java")).isFalse();
        assertThat(GitStatusService.isOwnUntrackedArtifact("?? .hisi-devtool-other/x")).isFalse();
        assertThat(GitStatusService.isOwnUntrackedArtifact("?? sub/.hisi-devtool/x")).isFalse();
        assertThat(GitStatusService.isOwnUntrackedArtifact(null)).isFalse();
    }

    @Test
    @DisplayName("仓库里只有工具自己的未跟踪产物：算干净")
    void onlyOwnArtifacts_clean(@TempDir Path tempDir) throws Exception {
        initRepoWithOneCommit(tempDir);
        Files.createDirectories(tempDir.resolve(".hisi-devtool/arch-evidence"));
        Files.writeString(tempDir.resolve(".hisi-devtool/arch-evidence/arch-1.json"), "{}");

        assertThat(service.isWorkingDirectoryClean(tempDir.toString())).isTrue();
        GitStatus status = service.getGitStatus(tempDir.toString());
        assertThat(status.isClean()).isTrue();
        assertThat(status.isHasUncommittedChanges()).isFalse();
    }

    @Test
    @DisplayName("工具自己的产物之外还有用户的未跟踪文件：仍算不干净")
    void ownArtifactsPlusUserFile_dirty(@TempDir Path tempDir) throws Exception {
        initRepoWithOneCommit(tempDir);
        Files.createDirectories(tempDir.resolve(".hisi-devtool/arch-evidence"));
        Files.writeString(tempDir.resolve(".hisi-devtool/arch-evidence/arch-1.json"), "{}");
        Files.writeString(tempDir.resolve("New.java"), "class New {}");

        assertThat(service.isWorkingDirectoryClean(tempDir.toString())).isFalse();
    }

    @Test
    @DisplayName("工具目录下的文件被提交后又改动：算不干净（那是提交过的内容）")
    void trackedArtifactModified_dirty(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(cliGitAvailable(), "被测方法走 git 命令行，本机没有 git 时跳过");
        Files.createDirectories(tempDir.resolve(".hisi-devtool"));
        try (Git git = Git.init().setDirectory(tempDir.toFile()).call()) {
            Files.writeString(tempDir.resolve("App.java"), "class App {}");
            Files.writeString(tempDir.resolve(".hisi-devtool/kept.json"), "{}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").call();
        }
        Files.writeString(tempDir.resolve(".hisi-devtool/kept.json"), "{\"changed\":true}");

        assertThat(service.isWorkingDirectoryClean(tempDir.toString())).isFalse();
    }

    @Test
    @DisplayName("对照：没有任何工具产物时，刚提交的仓库算干净、已跟踪文件被改动算不干净")
    void control_cleanThenModified(@TempDir Path tempDir) throws Exception {
        initRepoWithOneCommit(tempDir);
        assertThat(service.isWorkingDirectoryClean(tempDir.toString())).isTrue();

        Files.writeString(tempDir.resolve("App.java"), "class App { int changed; }");
        assertThat(service.isWorkingDirectoryClean(tempDir.toString())).isFalse();
    }

    @Test
    @DisplayName("git status 非零退出时收紧为不干净，并在 GitStatus.checkError 透出原因（不再静默放行）")
    void gitStatusNonZeroExit_failClosedWithError(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve(".git"));
        GitStatusService failingService = new GitStatusService() {
            @Override
            CommandResult runGitCommand(String workingDirectory, String... command) {
                return new CommandResult(128, "fatal: detected dubious ownership in repository");
            }
        };

        assertThat(failingService.isWorkingDirectoryClean(tempDir.toString())).isFalse();
        GitStatus status = failingService.getGitStatus(tempDir.toString());
        assertThat(status.isClean()).isFalse();
        assertThat(status.isHasUncommittedChanges()).isFalse();
        assertThat(status.getCheckError())
                .contains("退出码 128")
                .contains("dubious ownership");
    }

    @Test
    @DisplayName("git 命令抛 IOException 时收紧为不干净，并在 checkError 透出原因")
    void gitStatusIoException_failClosedWithError(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve(".git"));
        GitStatusService brokenService = new GitStatusService() {
            @Override
            CommandResult runGitCommand(String workingDirectory, String... command) throws IOException {
                throw new IOException("git binary missing");
            }
        };

        assertThat(brokenService.isWorkingDirectoryClean(tempDir.toString())).isFalse();
        GitStatus status = brokenService.getGitStatus(tempDir.toString());
        assertThat(status.isClean()).isFalse();
        assertThat(status.getCheckError()).contains("git binary missing");
    }

    @Test
    @DisplayName("损坏的 .git 目录（真实 git 进程返回非零）不再按干净放行")
    void brokenGitDir_realProcessFailsClosed(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(cliGitAvailable(), "被测方法走 git 命令行，本机没有 git 时跳过");
        Files.createDirectories(tempDir.resolve(".git"));
        // 空 .git 目录不是合法仓库，git status 会返回退出码 128
        assertThat(service.isWorkingDirectoryClean(tempDir.toString())).isFalse();
        GitStatus status = service.getGitStatus(tempDir.toString());
        assertThat(status.isClean()).isFalse();
        assertThat(status.getCheckError()).isNotBlank().contains("退出码");
    }

    private static void initRepoWithOneCommit(Path dir) throws Exception {
        Assumptions.assumeTrue(cliGitAvailable(), "被测方法走 git 命令行，本机没有 git 时跳过");
        try (Git git = Git.init().setDirectory(dir.toFile()).call()) {
            Files.writeString(dir.resolve("App.java"), "class App {}");
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").call();
        }
    }

    private static boolean cliGitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            byte[] output = process.getInputStream().readAllBytes();
            process.waitFor();
            return process.exitValue() == 0 && new String(output).contains("git version");
        } catch (Exception e) {
            return false;
        }
    }
}
