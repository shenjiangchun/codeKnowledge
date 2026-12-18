package com.huawei.hisi.mergeanalysis.service;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 测试用的小仓库（临时目录里搭）。提交身份写在仓库自己的配置里、提交时再显式带上作者和提交人——
 * 测试 JVM 可能用隔离的 user.home，读不到全局的 user.name。
 */
final class GitFixture implements AutoCloseable {

    final Git git;
    final Path root;

    private GitFixture(Git git, Path root) {
        this.git = git;
        this.root = root;
    }

    static GitFixture init(Path root) throws Exception {
        Git git = Git.init().setDirectory(root.toFile()).call();
        StoredConfig config = git.getRepository().getConfig();
        config.setString("user", null, "name", "tester");
        config.setString("user", null, "email", "tester@example.com");
        config.save();
        return new GitFixture(git, root);
    }

    String path() {
        return root.toString();
    }

    GitFixture write(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return this;
    }

    GitFixture delete(String relative) throws IOException {
        Files.deleteIfExists(root.resolve(relative));
        return this;
    }

    RevCommit commit(String message) throws Exception {
        git.add().addFilepattern(".").call();
        git.add().addFilepattern(".").setUpdate(true).call();
        return git.commit().setMessage(message)
                .setAuthor(new PersonIdent("tester", "tester@example.com"))
                .setCommitter(new PersonIdent("tester", "tester@example.com"))
                .call();
    }

    /** 从 {@code from} 建一个新分支并切过去。 */
    GitFixture branch(String from, String name) throws Exception {
        git.checkout().setName(from).call();
        git.checkout().setCreateBranch(true).setName(name).call();
        return this;
    }

    GitFixture checkout(String name) throws Exception {
        git.checkout().setName(name).call();
        return this;
    }

    ObjectId resolve(String ref) throws IOException {
        return git.getRepository().resolve(ref);
    }

    /** 一个和 master 没有共同祖先的分支（空的根提交）。 */
    ObjectId orphan(String branchName) throws Exception {
        PersonIdent who = new PersonIdent("tester", "tester@example.com");
        ObjectId commitId;
        try (var inserter = git.getRepository().newObjectInserter()) {
            ObjectId tree = inserter.insert(Constants.OBJ_TREE, new byte[0]);
            StringBuilder body = new StringBuilder()
                    .append("tree ").append(tree.name()).append('\n')
                    .append("author ").append(who).append('\n')
                    .append("committer ").append(who).append('\n')
                    .append("\norphan\n");
            commitId = inserter.insert(Constants.OBJ_COMMIT,
                    body.toString().getBytes(StandardCharsets.UTF_8));
            inserter.flush();
        }
        RefUpdate update = git.getRepository().updateRef("refs/heads/" + branchName);
        update.setNewObjectId(commitId);
        update.update();
        return commitId;
    }

    /** 20 行编号文本，便于各改各的行。 */
    static String numbered() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            sb.append("line ").append(i).append('\n');
        }
        return sb.toString();
    }

    static String replaceLine(String text, int lineNumber, String replacement) {
        String[] lines = text.split("\n");
        lines[lineNumber - 1] = replacement;
        return String.join("\n", lines) + "\n";
    }

    /** 手工搭一个 linked worktree：{@code .git} 是个文件，HEAD 在 {@code .git/worktrees/<name>} 里，分支对象在主仓库里。 */
    Path linkedWorktree(String name, String branch) throws IOException {
        Path gitDir = root.resolve(".git/worktrees/" + name);
        Files.createDirectories(gitDir);
        Files.writeString(gitDir.resolve("commondir"), "../..\n");
        Files.writeString(gitDir.resolve("HEAD"), "ref: refs/heads/" + branch + "\n");
        Path worktree = root.resolveSibling(root.getFileName() + "-" + name);
        Files.createDirectories(worktree);
        Files.writeString(worktree.resolve(".git"), "gitdir: " + gitDir + "\n");
        return worktree;
    }

    static List<String> paths(List<?> entries) {
        return entries.stream().map(String::valueOf).toList();
    }

    @Override
    public void close() {
        git.close();
    }
}
