package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 合并冲突结论（F09）：临时 git 仓库里造三种情况——无冲突、有冲突（列出文件）、无法判定——
 * 以及几种 git 会特殊处理的合并（改名、改/删、双边新增、文件/目录、二进制、快进）。
 */
@DisplayName("合入分析：合并冲突判定")
class MergeConflictDetectorTest {

    private static final String MISSING_TREE = "0123456789012345678901234567890123456789";
    private static final String BROKEN_COMMIT = "tree " + MISSING_TREE + "\n"
            + "author tester <tester@example.com> 1700000000 +0800\n"
            + "committer tester <tester@example.com> 1700000000 +0800\n\nbroken\n";

    @TempDir
    Path tempDir;

    private final DiffExtractService service = new DiffExtractService();

    private GitFixture repo;

    @BeforeEach
    void setUp() throws Exception {
        repo = GitFixture.init(tempDir);
    }

    /** 在 master 上建一个两边都会去改的文件，然后从 master 拉 feature。 */
    private void baseWithSharedFile() throws Exception {
        repo.write("shared.txt", GitFixture.numbered()).write("readme.md", "x").commit("base");
        repo.branch("master", "feature");
    }

    @Test
    @DisplayName("两边改同一个文件的不同位置：无冲突")
    void noConflictWhenChangesDoNotOverlap() throws Exception {
        baseWithSharedFile();
        repo.write("shared.txt", GitFixture.replaceLine(GitFixture.numbered(), 2, "feature line")).commit("feature edit");
        repo.checkout("master").write("shared.txt", GitFixture.replaceLine(GitFixture.numbered(), 18, "master line"))
                .commit("master edit");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict).isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_NONE);
        assertThat(conflict.getConflictCount()).isZero();
        assertThat(conflict.getConflictFiles()).isEmpty();
        assertThat(conflict.isFastForward()).isFalse();
        assertThat(conflict.getBothChangedFiles()).isEqualTo(1);
        assertThat(conflict.getSourceChangedFiles()).isEqualTo(1);
        assertThat(conflict.getTargetChangedFiles()).isEqualTo(1);
        assertThat(conflict.getMergeBase()).hasSize(8);
        assertThat(conflict.getSummary()).startsWith("无冲突").contains("feature").contains("master");
    }

    @Test
    @DisplayName("两边改了同一行：有冲突，列出冲突文件")
    void conflictWhenSameLineChanged() throws Exception {
        baseWithSharedFile();
        repo.write("shared.txt", GitFixture.replaceLine(GitFixture.numbered(), 5, "from feature")).commit("feature edit");
        repo.checkout("master").write("shared.txt", GitFixture.replaceLine(GitFixture.numbered(), 5, "from master"))
                .commit("master edit");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_CONFLICT);
        assertThat(conflict.getConflictFiles()).containsExactly("shared.txt");
        assertThat(conflict.getConflictCount()).isEqualTo(1);
        assertThat(conflict.getSummary()).startsWith("有 1 个文件冲突").contains("shared.txt");
    }

    @Test
    @DisplayName("多个冲突文件按路径排序，能自动合并的不算")
    void conflictFilesAreSortedAndCleanFilesNotCounted() throws Exception {
        repo.write("a.txt", GitFixture.numbered()).write("b.txt", GitFixture.numbered())
                .write("c.txt", GitFixture.numbered()).commit("base");
        repo.branch("master", "feature");
        repo.write("a.txt", GitFixture.replaceLine(GitFixture.numbered(), 1, "feature"))
                .write("b.txt", GitFixture.replaceLine(GitFixture.numbered(), 3, "feature"))
                .write("c.txt", GitFixture.replaceLine(GitFixture.numbered(), 2, "feature")).commit("feature");
        repo.checkout("master");
        repo.write("a.txt", GitFixture.replaceLine(GitFixture.numbered(), 1, "master"))
                .write("b.txt", GitFixture.replaceLine(GitFixture.numbered(), 3, "master"))
                .write("c.txt", GitFixture.replaceLine(GitFixture.numbered(), 19, "master")).commit("master");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getConflictFiles()).containsExactly("a.txt", "b.txt");
        assertThat(conflict.getBothChangedFiles()).isEqualTo(3);
    }

    @Test
    @DisplayName("两条分支没有共同祖先：无法判定，写明原因，不猜")
    void undeterminableWhenNoMergeBase() throws Exception {
        repo.write("a.txt", "on master").commit("base");
        repo.orphan("orphan");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "orphan", "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_UNKNOWN);
        assertThat(conflict.getReason()).contains("共同祖先");
        assertThat(conflict.getSummary()).startsWith("无法判定").contains("共同祖先");
        assertThat(conflict.getMergeBase()).isNull();
    }

    @Test
    @DisplayName("仓库不在本机：只判冲突的入口不抛，返回无法判定")
    void undeterminableWhenRepositoryMissing() throws Exception {
        Path empty = tempDir.resolve("not-a-repo");
        Files.createDirectories(empty);

        DiffResult.MergeConflict conflict = service.detectMergeConflict(empty.toString(), "feature", "master");

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_UNKNOWN);
        assertThat(conflict.getSummary()).startsWith("无法判定");
    }

    @Test
    @DisplayName("分支解析不了：无法判定")
    void undeterminableWhenBranchUnknown() throws Exception {
        repo.write("a.txt", "on master").commit("base");

        DiffResult.MergeConflict conflict = service.detectMergeConflict(repo.path(), "feature", "master");

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_UNKNOWN);
        assertThat(conflict.getSummary()).startsWith("无法判定");
    }

    @Test
    @DisplayName("target 没动：可以直接快进，无冲突")
    void fastForwardHasNoConflict() throws Exception {
        repo.write("a.txt", "1").commit("base");
        repo.branch("master", "feature").write("b.txt", "2").commit("feature");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_NONE);
        assertThat(conflict.isFastForward()).isTrue();
        assertThat(conflict.getSourceChangedFiles()).isEqualTo(1);
        assertThat(conflict.getSummary()).contains("快进");
    }

    @Test
    @DisplayName("一边改名一边改、另一边改原路径：git 会跟着改名合并，无冲突")
    void renamePlusModifyIsClean() throws Exception {
        repo.write("old.txt", GitFixture.numbered()).commit("base");
        repo.branch("master", "feature");
        repo.delete("old.txt").write("new.txt", GitFixture.numbered() + "appended\n").commit("rename");
        repo.checkout("master").write("old.txt", GitFixture.replaceLine(GitFixture.numbered(), 4, "master"))
                .commit("master edit");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_NONE);
        assertThat(conflict.getBothChangedFiles()).isEqualTo(1);
    }

    @Test
    @DisplayName("一边删、另一边改：冲突（modify/delete）")
    void modifyVersusDeleteConflicts() throws Exception {
        repo.write("gone.txt", GitFixture.numbered()).write("kept.txt", "k").commit("base");
        repo.branch("master", "feature").delete("gone.txt").commit("feature deletes");
        repo.checkout("master").write("gone.txt", GitFixture.replaceLine(GitFixture.numbered(), 1, "master"))
                .commit("master edits");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_CONFLICT);
        assertThat(conflict.getConflictFiles()).containsExactly("gone.txt");
    }

    @Test
    @DisplayName("两边各自新建了同名文件：内容不同是冲突，内容相同不是")
    void addAddDependsOnContent() throws Exception {
        repo.write("base.txt", "b").commit("base");
        repo.branch("master", "feature").write("both.txt", "from feature").commit("feature adds");
        repo.checkout("master").write("both.txt", "from master").commit("master adds");

        assertThat(service.extractDiff(repo.path(), "feature", "master").getMergeConflict().getConflictFiles())
                .containsExactly("both.txt");

        repo.write("both.txt", "from feature").commit("master same");
        assertThat(service.extractDiff(repo.path(), "feature", "master").getMergeConflict().getStatus())
                .isEqualTo(DiffResult.MergeConflict.STATUS_NONE);
    }

    @Test
    @DisplayName("一边新增文件、另一边把同名路径建成目录（或反过来）：冲突")
    void fileVersusDirectoryConflicts() throws Exception {
        repo.write("base.txt", "b").commit("base");
        repo.branch("master", "feature").write("dir/file.txt", "f").commit("feature adds dir");
        repo.checkout("master").write("dir", "i am a file").commit("master adds file");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_CONFLICT);
        assertThat(conflict.getConflictFiles()).containsExactly("dir/file.txt");
    }

    @Test
    @DisplayName("二进制文件两边都改了：没法逐行合并，记冲突")
    void binaryChangedOnBothSidesConflicts() throws Exception {
        byte[] binary = new byte[] {0, 1, 2, 0, 0, 9, 7, 0};
        Files.write(tempDir.resolve("blob.bin"), binary);
        repo.commit("base");
        repo.branch("master", "feature");
        Files.write(tempDir.resolve("blob.bin"), new byte[] {0, 1, 3, 0, 0, 9, 7, 0});
        repo.commit("feature");
        repo.checkout("master");
        Files.write(tempDir.resolve("blob.bin"), new byte[] {0, 1, 4, 0, 0, 9, 7, 0});
        repo.commit("master");

        DiffResult.MergeConflict conflict = service.extractDiff(repo.path(), "feature", "master").getMergeConflict();

        assertThat(conflict.getConflictFiles()).containsExactly("blob.bin");
    }

    @Test
    @DisplayName("仓库对象不全（读不到提交的树）：无法判定，写明原因")
    void undeterminableWhenObjectsMissing() throws Exception {
        RevCommit base = repo.write("shared.txt", GitFixture.numbered()).write("readme.md", "x").commit("base");
        repo.branch("master", "feature").write("shared.txt", "x").commit("feature edit");
        repo.checkout("master").write("shared.txt", "y").commit("master edit");

        // 一个指向不存在的树对象的提交：浅克隆 / 对象损坏时就是这种情况
        RevCommit broken = RevCommit.parse(BROKEN_COMMIT.getBytes(StandardCharsets.US_ASCII));
        RevCommit alsoBroken = RevCommit.parse(BROKEN_COMMIT.replace(MISSING_TREE,
                "89abcdef89abcdef89abcdef89abcdef89abcdef").getBytes(StandardCharsets.US_ASCII));

        DiffResult.MergeConflict conflict = MergeConflictDetector.detect(
                repo.git.getRepository(), broken, alsoBroken, base, "feature", "master");

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_UNKNOWN);
        assertThat(conflict.getReason()).contains("对象不全");
        assertThat(conflict.getSummary()).startsWith("无法判定");
    }

    @Test
    @DisplayName("工作区差异（改动没提交）：无法判定，写明原因")
    void worktreeDiffIsUndeterminable() throws Exception {
        repo.write("a.txt", "1").commit("base");

        DiffResult.MergeConflict conflict = service.extractWorktreeDiff(repo.path(), "master").getMergeConflict();

        assertThat(conflict.getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_UNKNOWN);
        assertThat(conflict.getReason()).contains("没有提交");
    }

    @Test
    @DisplayName("新字段能跟着 DiffResult 一起序列化、再读回来（节点重跑时从事件表读回）")
    void mergeConflictSurvivesJacksonRoundTrip() throws Exception {
        baseWithSharedFile();
        repo.write("shared.txt", GitFixture.replaceLine(GitFixture.numbered(), 5, "feature")).commit("feature edit");
        repo.checkout("master").write("shared.txt", GitFixture.replaceLine(GitFixture.numbered(), 5, "master"))
                .commit("master edit");
        DiffResult original = service.extractDiff(repo.path(), "feature", "master");
        ObjectMapper mapper = new ObjectMapper();

        @SuppressWarnings("unchecked")
        Map<String, Object> asMap = mapper.convertValue(original, Map.class);
        DiffResult back = mapper.convertValue(asMap, DiffResult.class);

        assertThat(back.getMergeConflict()).isNotNull();
        assertThat(back.getMergeConflict().getStatus()).isEqualTo(DiffResult.MergeConflict.STATUS_CONFLICT);
        assertThat(back.getMergeConflict().getConflictFiles()).containsExactly("shared.txt");
        assertThat(back.getTotalFiles()).isEqualTo(original.getTotalFiles());
        // 旧事件没有这个字段：读回来是 null，不是报错
        asMap.remove("mergeConflict");
        assertThat(mapper.convertValue(asMap, DiffResult.class).getMergeConflict()).isNull();
    }
}
