package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ListBranchCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.springframework.stereotype.Service;
import com.huawei.hisi.v8.V8Identity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

@Service
@Slf4j
public class DiffExtractService {

    public List<String> listBranches(String projectPath) {
        Set<String> branchNames = new LinkedHashSet<>();
        try (Git git = Git.open(V8Identity.file(projectPath))) {
            List<Ref> localBranches = git.branchList().call();
            for (Ref ref : localBranches) {
                branchNames.add(Repository.shortenRefName(ref.getName()));
            }

            List<Ref> remoteBranches = git.branchList()
                    .setListMode(ListBranchCommand.ListMode.REMOTE)
                    .call();
            for (Ref ref : remoteBranches) {
                branchNames.add(Repository.shortenRefName(ref.getName()));
            }
        } catch (Exception e) {
            log.error("Failed to list branches for {}: {}", projectPath, e.getMessage());
            throw new RuntimeException("Failed to list branches: " + e.getMessage(), e);
        }
        return new ArrayList<>(branchNames);
    }

    public DiffResult extractDiff(String projectPath, String sourceBranch, String targetBranch) {
        log.info("[DiffExtract] extractDiff called: projectPath={}, sourceBranch={}, targetBranch={}",
                projectPath, sourceBranch, targetBranch);

        try (Git git = Git.open(V8Identity.file(projectPath))) {
            Repository repository = git.getRepository();

            ObjectId sourceId = resolveRef(repository, sourceBranch);
            ObjectId targetId = resolveRef(repository, targetBranch);
            log.info("[DiffExtract] Resolved: sourceBranch={} -> ObjectId={}, targetBranch={} -> ObjectId={}",
                    sourceBranch, sourceId, targetBranch, targetId);

            RevTree sourceTree;
            RevTree mergeBaseTree;
            // 冲突判定要用的三个提交：source、target、共同祖先（可能没有）
            RevCommit sourceCommit;
            RevCommit targetCommit;
            RevCommit mergeBase = null;
            try (RevWalk revWalk = new RevWalk(repository)) {
                sourceCommit = revWalk.parseCommit(sourceId);
                targetCommit = revWalk.parseCommit(targetId);

                // Find merge-base (common ancestor) to diff only source's changes
                mergeBase = findMergeBase(repository, sourceCommit, targetCommit);
                if (mergeBase != null) {
                    log.info("[DiffExtract] Merge-base found: {}", mergeBase.name());
                    mergeBaseTree = mergeBase.getTree();
                } else {
                    log.warn("[DiffExtract] No merge-base found, falling back to target tree");
                    mergeBaseTree = targetCommit.getTree();
                }
                sourceTree = sourceCommit.getTree();
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            List<DiffResult.FileDiff> fileDiffs = new ArrayList<>();
            int totalAdditions = 0;
            int totalDeletions = 0;

            try (DiffFormatter formatter = new DiffFormatter(out)) {
                formatter.setRepository(repository);
                formatter.setDetectRenames(true);

                List<DiffEntry> entries = formatter.scan(mergeBaseTree, sourceTree);

                for (DiffEntry entry : entries) {
                    out.reset();
                    formatter.format(entry);
                    String patch = out.toString(StandardCharsets.UTF_8);

                    String filePath = entry.getChangeType() == DiffEntry.ChangeType.DELETE
                            ? entry.getOldPath()
                            : entry.getNewPath();

                    int additions = 0;
                    int deletions = 0;
                    for (String line : patch.split("\n")) {
                        if (line.startsWith("+") && !line.startsWith("+++")) {
                            additions++;
                        } else if (line.startsWith("-") && !line.startsWith("---")) {
                            deletions++;
                        }
                    }

                    fileDiffs.add(DiffResult.FileDiff.builder()
                            .filePath(filePath)
                            .changeType(entry.getChangeType().name())
                            .additions(additions)
                            .deletions(deletions)
                            .patch(patch)
                            .build());

                    totalAdditions += additions;
                    totalDeletions += deletions;
                }
            }

            DiffResult result = DiffResult.builder()
                    .sourceBranch(sourceBranch)
                    .targetBranch(targetBranch)
                    .totalFiles(fileDiffs.size())
                    .totalAdditions(totalAdditions)
                    .totalDeletions(totalDeletions)
                    .files(fileDiffs)
                    .build();
            // 这对分支合并会不会冲突（F09）：和上面用同一个共同祖先，判定不了就如实写「无法判定：原因」
            result.setMergeConflict(conflictOf(repository, sourceCommit, targetCommit, mergeBase, sourceBranch, targetBranch));
            return result;

        } catch (Exception e) {
            log.error("Failed to extract diff between {} and {} in {}: {}",
                    sourceBranch, targetBranch, projectPath, e.getMessage());
            throw new RuntimeException("Failed to extract diff: " + e.getMessage(), e);
        }
    }

    /** 冲突判定。判定本身出任何错都不影响 diff，结论记成「无法判定」。 */
    private static DiffResult.MergeConflict conflictOf(Repository repository, RevCommit sourceCommit,
                                                       RevCommit targetCommit, RevCommit mergeBase,
                                                       String sourceBranch, String targetBranch) {
        try {
            return MergeConflictDetector.detect(repository, sourceCommit, targetCommit, mergeBase,
                    sourceBranch, targetBranch);
        } catch (RuntimeException | LinkageError e) {
            log.warn("[DiffExtract] 冲突判定没有跑起来: {}", e.toString());
            return DiffResult.MergeConflict.undeterminable("冲突判定没有跑起来（" + e.getClass().getSimpleName() + "）");
        }
    }

    /**
     * 只判冲突、不出 diff。仓库不在本机、打不开、分支解析不了的时候不抛，返回「无法判定：原因」。
     */
    public DiffResult.MergeConflict detectMergeConflict(String projectPath, String sourceBranch, String targetBranch) {
        try (Git git = Git.open(V8Identity.file(projectPath))) {
            Repository repository = git.getRepository();
            ObjectId sourceId = resolveRef(repository, sourceBranch);
            ObjectId targetId = resolveRef(repository, targetBranch);
            try (RevWalk revWalk = new RevWalk(repository)) {
                RevCommit sourceCommit = revWalk.parseCommit(sourceId);
                RevCommit targetCommit = revWalk.parseCommit(targetId);
                return MergeConflictDetector.detect(repository, sourceCommit, targetCommit,
                        findMergeBase(repository, sourceCommit, targetCommit), sourceBranch, targetBranch);
            }
        } catch (Exception | LinkageError e) {
            log.warn("[DiffExtract] 无法判定 {} → {}（{}）的合并冲突: {}", sourceBranch, targetBranch, projectPath,
                    e.getMessage());
            return DiffResult.MergeConflict.undeterminable("仓库不在本机、打不开，或者分支解析不了（"
                    + e.getClass().getSimpleName() + ": " + e.getMessage() + "）");
        }
    }

    /**
     * 工作区差异：{@code targetBranch} 的树 → 当前工作区（含未跟踪的新文件）。
     *
     * <p>修复流的 E2E 阶段用：pi 的改动在 worktree 里还没提交（提交由 Ship 阶段做），
     * 两个 ref 一样，普通的分支 diff（{@link #extractDiff}）算出来是空的。
     * 已跟踪文件的改动走 JGit 工作区迭代器；未跟踪的新文件单独按「整文件新增」计入，
     * 文件清单以 git status 为准，两种来源按路径去重。
     */
    public DiffResult extractWorktreeDiff(String projectPath, String targetBranch) {
        log.info("[DiffExtract] extractWorktreeDiff: projectPath={}, targetBranch={}", projectPath, targetBranch);

        OpenedRepo opened;
        try {
            opened = openWorktreeRepository(V8Identity.file(projectPath));
        } catch (IOException e) {
            log.error("Failed to open repository {}: {}", projectPath, e.getMessage());
            throw new RuntimeException("Failed to open repository: " + e.getMessage(), e);
        }
        try (Repository repository = opened.repository()) {

            ObjectId targetId = resolveRef(repository, targetBranch);
            RevTree targetTree;
            try (RevWalk revWalk = new RevWalk(repository)) {
                targetTree = revWalk.parseCommit(targetId).getTree();
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            List<DiffResult.FileDiff> fileDiffs = new ArrayList<>();
            int totalAdditions = 0;
            int totalDeletions = 0;

            // 已跟踪文件的改动：目标树 → 工作区（新增的未跟踪文件不在这里，下一步单独计入）
            try (DiffFormatter formatter = new DiffFormatter(out);
                 ObjectReader reader = repository.newObjectReader()) {
                formatter.setRepository(repository);
                formatter.setDetectRenames(true);

                CanonicalTreeParser oldTree = new CanonicalTreeParser();
                oldTree.reset(reader, targetTree);
                List<DiffEntry> entries = formatter.scan(oldTree, new FileTreeIterator(repository));
                for (DiffEntry entry : entries) {
                    String filePath = entry.getChangeType() == DiffEntry.ChangeType.DELETE
                            ? entry.getOldPath()
                            : entry.getNewPath();
                    if (skipPath(filePath)) {
                        continue;
                    }
                    out.reset();
                    formatter.format(entry);
                    String patch = out.toString(StandardCharsets.UTF_8);
                    int[] counts = countDiffLines(patch);
                    fileDiffs.add(DiffResult.FileDiff.builder()
                            .filePath(filePath)
                            .changeType(entry.getChangeType().name())
                            .additions(counts[0])
                            .deletions(counts[1])
                            .patch(patch)
                            .build());
                    totalAdditions += counts[0];
                    totalDeletions += counts[1];
                }
            }

            // 未跟踪的新文件：整个文件按新增计入（含未跟踪目录里的文件）
            Set<String> untracked = new LinkedHashSet<>();
            Status status = new Git(repository).status().call();
            untracked.addAll(status.getUntracked());
            for (String folder : status.getUntrackedFolders()) {
                Path dir = Path.of(V8Identity.fsPath(projectPath), folder);
                try (Stream<Path> walk = Files.walk(dir)) {
                    walk.filter(Files::isRegularFile).forEach(file -> {
                        String rel = dir.relativize(file).toString().replace('\\', '/');
                        untracked.add(folder.endsWith("/") ? folder + rel : folder + "/" + rel);
                    });
                } catch (IOException e) {
                    log.warn("[DiffExtract] 未跟踪目录 {} 遍历失败: {}", folder, e.getMessage());
                }
            }
            Set<String> seen = fileDiffs.stream()
                    .map(DiffResult.FileDiff::getFilePath)
                    .collect(java.util.stream.Collectors.toSet());
            for (String path : untracked) {
                if (seen.contains(path) || skipPath(path)) {
                    continue;
                }
                String text;
                try {
                    text = Files.readString(Path.of(V8Identity.fsPath(projectPath), path));
                } catch (IOException e) {
                    log.warn("[DiffExtract] 未跟踪文件 {} 读取失败: {}", path, e.getMessage());
                    continue;
                }
                int additions = (int) text.lines().count();
                StringBuilder patch = new StringBuilder();
                patch.append("diff --git a/").append(path).append(" b/").append(path).append('\n');
                patch.append("new file mode 100644\n--- /dev/null\n+++ b/").append(path).append('\n');
                for (String line : text.split("\\R", -1)) {
                    patch.append('+').append(line).append('\n');
                }
                fileDiffs.add(DiffResult.FileDiff.builder()
                        .filePath(path)
                        .changeType("ADD")
                        .additions(additions)
                        .deletions(0)
                        .patch(patch.toString())
                        .build());
                totalAdditions += additions;
            }

            String branch = worktreeBranch(opened.gitDir());
            DiffResult result = DiffResult.builder()
                    .sourceBranch(branch == null ? "worktree" : branch)
                    .targetBranch(targetBranch)
                    .totalFiles(fileDiffs.size())
                    .totalAdditions(totalAdditions)
                    .totalDeletions(totalDeletions)
                    .files(fileDiffs)
                    .build();
            // 改动还在工作区里、没提交：没有两个提交可做三方合并，如实写无法判定
            result.setMergeConflict(DiffResult.MergeConflict.undeterminable(
                    "改动还在工作区里没有提交，没有可做三方合并的两个提交"));
            return result;

        } catch (Exception e) {
            log.error("Failed to extract worktree diff against {} in {}: {}",
                    targetBranch, projectPath, e.getMessage());
            throw new RuntimeException("Failed to extract worktree diff: " + e.getMessage(), e);
        }
    }

    /** 构建产物与 VCS 目录不算变更（与 DevelopStage.changesIn 的口径一致）。 */
    private static boolean skipPath(String path) {
        return path.startsWith("target/") || path.startsWith(".git/");
    }

    /**
     * 打开仓库（支持 linked worktree）。JGit 4.5 不认 gitfile / commondir，
     * 这里手动解析：{@code .git} 文件指向 主仓库 .git/worktrees/&lt;name&gt;，该目录里的 {@code commondir}
     * 再指向主仓库 .git（refs / objects 都在主仓库）。以「主仓库 gitDir + 显式 workTree」构造，
     * 工作区迭代与状态都落在 worktree 上，refs 解析落在主仓库上——正是 linked worktree 的语义。
     */
    private record OpenedRepo(Repository repository, File gitDir) {}

    private static OpenedRepo openWorktreeRepository(File worktreeDir) throws IOException {
        FileRepositoryBuilder builder = new FileRepositoryBuilder();
        File dotGit = new File(worktreeDir, ".git");
        if (!dotGit.isFile()) {
            // 普通仓库：.git 是目录，原样打开
            return new OpenedRepo(builder.setGitDir(dotGit).setWorkTree(worktreeDir).build(), dotGit);
        }
        String pointer = Files.readString(dotGit.toPath()).trim();
        String prefix = "gitdir:";
        if (!pointer.startsWith(prefix)) {
            throw new IOException("无法解析 gitfile: " + dotGit);
        }
        File gitDir = new File(pointer.substring(prefix.length()).trim());
        File commonDirFile = new File(gitDir, "commondir");
        File commonDir = gitDir;
        if (commonDirFile.isFile()) {
            String common = Files.readString(commonDirFile.toPath()).trim();
            commonDir = new File(common).isAbsolute() ? new File(common) : new File(gitDir, common);
        }
        return new OpenedRepo(builder.setGitDir(commonDir).setWorkTree(worktreeDir).build(), gitDir);
    }

    /** linked worktree 当前检出的分支：HEAD 在 worktree 的 gitdir 里（主仓库 HEAD 是它自己的分支）。 */
    private static String worktreeBranch(File gitDir) {
        try {
            String head = Files.readString(new File(gitDir, "HEAD").toPath()).trim();
            return head.startsWith("ref: refs/heads/") ? head.substring("ref: refs/heads/".length()) : head;
        } catch (IOException e) {
            return null;
        }
    }

    /** patch 文本里的新增 / 删除行数。 */
    private static int[] countDiffLines(String patch) {
        int additions = 0;
        int deletions = 0;
        for (String line : patch.split("\n")) {
            if (line.startsWith("+") && !line.startsWith("+++")) {
                additions++;
            } else if (line.startsWith("-") && !line.startsWith("---")) {
                deletions++;
            }
        }
        return new int[] { additions, deletions };
    }

    private ObjectId resolveRef(Repository repository, String branchName) throws Exception {
        log.debug("[DiffExtract] resolveRef called for branchName: {}", branchName);
        // Strip common prefixes that shortenRefName may leave
        String name = branchName;
        if (name.startsWith("origin/")) {
            String stripped = name.substring("origin/".length());
            ObjectId id = repository.resolve("refs/remotes/origin/" + stripped);
            if (id != null) {
                log.debug("[DiffExtract] Resolved '{}' via refs/remotes/origin/{} -> {}", branchName, stripped, id);
                return id;
            }
        }

        ObjectId id = repository.resolve("refs/heads/" + name);
        if (id != null) {
            log.debug("[DiffExtract] Resolved '{}' via refs/heads/{} -> {}", branchName, name, id);
            return id;
        }

        id = repository.resolve("refs/remotes/origin/" + name);
        if (id != null) {
            log.debug("[DiffExtract] Resolved '{}' via refs/remotes/origin/{} -> {}", branchName, name, id);
            return id;
        }

        // Last resort: let JGit resolve it as-is (handles full refs/ paths, HEAD, etc.)
        id = repository.resolve(name);
        if (id != null) {
            log.debug("[DiffExtract] Resolved '{}' directly -> {}", branchName, id);
            return id;
        }

        log.error("[DiffExtract] Failed to resolve branch: {}", branchName);
        throw new IllegalArgumentException("Cannot resolve branch: " + branchName);
    }

    /**
     * 两个提交的最近共同祖先（merge-base）；没有共同祖先时为 null。
     *
     * <p>两次遍历都在各自的 {@link RevWalk} 里用<b>提交号</b>重新解析。{@code RevCommit} 上的 SEEN 标记是跟着对象走的：
     * 以前第一次遍历把共同祖先标成了「见过」，第二次遍历直接跳过它，结果永远找不到共同祖先，
     * diff 退化成「目标分支 → 源分支」，冲突判定也只能判成「无法判定」。
     *
     * <p>有多个互不包含的共同祖先（交叉合并）时取提交时间最新的那个，和 {@code git merge-base} 的常见结果一致。
     */
    private RevCommit findMergeBase(Repository repository, RevCommit source, RevCommit target) throws IOException {
        return findMergeBase(repository, source.getId(), target.getId());
    }

    static RevCommit findMergeBase(Repository repository, ObjectId sourceId, ObjectId targetId) throws IOException {
        // 只留提交号，不留提交对象：大仓库几十万个提交时占的内存小得多
        Set<ObjectId> targetSide = ancestors(repository, targetId);
        Set<ObjectId> common = new HashSet<>();
        Set<ObjectId> older = new HashSet<>();
        // 从 source 往下走：既是 target 祖先的那些就是共同祖先；它们各自的父提交都是「更远的」
        try (RevWalk walk = new RevWalk(repository)) {
            walk.markStart(walk.parseCommit(sourceId));
            RevCommit c;
            while ((c = walk.next()) != null) {
                ObjectId id = c.getId().copy();
                if (targetSide.contains(id)) {
                    common.add(id);
                    for (RevCommit parent : c.getParents()) {
                        older.add(parent.getId().copy());
                    }
                }
            }
        }
        common.removeAll(older);
        if (common.isEmpty()) {
            return null;
        }
        // 不止一个（交叉合并）：取提交时间最新的那个
        RevCommit best = null;
        try (RevWalk walk = new RevWalk(repository)) {
            for (ObjectId id : common) {
                RevCommit c = walk.parseCommit(id);
                if (best == null || c.getCommitTime() > best.getCommitTime()) {
                    best = c;
                }
            }
        }
        return best;
    }

    /** 一个提交和它的全部祖先的提交号（含它自己）。 */
    private static Set<ObjectId> ancestors(Repository repository, ObjectId start) throws IOException {
        Set<ObjectId> out = new HashSet<>();
        try (RevWalk walk = new RevWalk(repository)) {
            walk.markStart(walk.parseCommit(start));
            RevCommit c;
            while ((c = walk.next()) != null) {
                out.add(c.getId().copy());
            }
        }
        return out;
    }
}
