package com.huawei.hisi.ram.kg;

import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import com.huawei.hisi.neo4j.model.GenerationCheckpointNode;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import com.huawei.hisi.v8.V8Identity;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图谱新鲜度（F11）：合入分析、架构诊断两条链路用的薄包装。
 *
 * <p>口径和项目现状（{@code ram/nodes/ProjectOverviewNode}）一致，结论那句话直接用 BE-1 的
 * {@link ProjectFactsScanner.Freshness#summary()}：「图谱构建于某时 / 某提交 → 代码当前提交；有 N 个类在源码里已经不存在，已过滤」。
 * 这里只补两件 BE-1 的工具没有对外提供的东西：
 * <ul>
 *   <li>读图库记的构建时间与提交（{@code Neo4jGenerationCheckpointRepository}）；</li>
 *   <li>读代码当前的提交。{@code ProjectFactsScanner.scan} 要读全部源码才给出提交号，分析链路只需要提交号，
 *       所以这里单独读 HEAD（认 linked worktree）。</li>
 * </ul>
 * 过滤入口用的仍然是 {@link SourceFreshness}。不依赖本类的调用方拿到的 Freshness 各项为 null / false，
 * 文字上如实写「读不到」「扫描不适用」。
 */
@Slf4j
@Component
public class GraphFreshness {

    /** 举例最多列这么多。 */
    public static final int MAX_STALE_EXAMPLES = 8;

    private final ObjectProvider<Neo4jGenerationCheckpointRepository> checkpointProvider;

    public GraphFreshness(ObjectProvider<Neo4jGenerationCheckpointRepository> checkpointProvider) {
        this.checkpointProvider = checkpointProvider;
    }

    /** 什么都没读到的提交信息。 */
    public static ProjectFactsScanner.GitHead unknownHead() {
        return new ProjectFactsScanner.GitHead(null, null, null);
    }

    // ─────────────────────── 读取 ───────────────────────

    /** 图库记下的这个项目的构建提交与时间；没连图库、没有记录或读失败时为 null。 */
    public GenerationCheckpointNode graphCheckpoint(String projectPath) {
        try {
            Neo4jGenerationCheckpointRepository repo =
                    checkpointProvider == null ? null : checkpointProvider.getIfAvailable();
            if (repo == null || projectPath == null || projectPath.isBlank()) {
                return null;
            }
            return repo.findByProjectPath(ProjectPathResolver.normalize(projectPath)).orElse(null);
        } catch (RuntimeException e) {
            log.warn("[GraphFreshness] 读图谱构建时间失败（{}）: {}", projectPath, e.getMessage());
            return null;
        }
    }

    /** 代码当前的提交号与最后提交时间；不是 git 仓库、没有提交或读不了时各项为 null。只读，不写仓库。 */
    public static ProjectFactsScanner.GitHead codeHead(String projectPath) {
        if (projectPath == null || projectPath.isBlank()) {
            return unknownHead();
        }
        Path root = V8Identity.javaPath(projectPath);
        if (!Files.isDirectory(root)) {
            return unknownHead();
        }
        try (Git git = Git.open(root.toFile())) {
            Repository repo = git.getRepository();
            String branch = repo.getBranch();
            ObjectId id = headCommitId(repo);
            if (id != null) {
                return new ProjectFactsScanner.GitHead(id.abbreviate(8).name(), branch, commitTime(repo, id));
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            log.debug("[GraphFreshness] 直接读 HEAD 失败（{}）: {}", projectPath, e);
        }
        // 没读到或者读不出提交号：可能是个 linked worktree（.git 是个文件，分支在主仓库里），再试一次
        ProjectFactsScanner.GitHead linked = linkedWorktreeHead(root);
        return linked != null ? linked : unknownHead();
    }

    /** {@code HEAD} 指向的提交号；没有提交（空仓库）或分支解析不了时为 null。 */
    private static ObjectId headCommitId(Repository repo) throws IOException {
        Ref head = repo.exactRef("HEAD");
        int guard = 0;
        while (head != null && head.isSymbolic() && guard++ < 8) {
            head = repo.exactRef(head.getTarget().getName());
        }
        return head == null ? null : head.getObjectId();
    }

    private static Long commitTime(Repository repo, ObjectId id) {
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit commit = walk.parseCommit(id);
            return (long) commit.getCommitTime();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * linked worktree 的当前提交：{@code .git} 文件指向 {@code <主仓库>/.git/worktrees/<name>}，
     * HEAD 在那个目录里，分支对象在主仓库里。不是 linked worktree 或读不到时为 null。
     */
    private static ProjectFactsScanner.GitHead linkedWorktreeHead(Path root) {
        try {
            File dotGit = new File(root.toFile(), ".git");
            if (!dotGit.isFile()) {
                return null;
            }
            String pointer = Files.readString(dotGit.toPath()).trim();
            String prefix = "gitdir:";
            if (!pointer.startsWith(prefix)) {
                return null;
            }
            File gitDir = new File(pointer.substring(prefix.length()).trim());
            File commonDirFile = new File(gitDir, "commondir");
            File commonDir = gitDir;
            if (commonDirFile.isFile()) {
                String common = Files.readString(commonDirFile.toPath()).trim();
                commonDir = new File(common).isAbsolute() ? new File(common) : new File(gitDir, common);
            }
            File headFile = new File(gitDir, "HEAD");
            if (!headFile.isFile()) {
                return null;
            }
            String head = Files.readString(headFile.toPath()).trim();
            try (Repository main = new FileRepositoryBuilder().setGitDir(commonDir).build()) {
                if (head.startsWith("ref: ")) {
                    String refName = head.substring("ref: ".length()).trim();
                    ObjectId id = main.resolve(refName);
                    if (id == null) {
                        return null;
                    }
                    return new ProjectFactsScanner.GitHead(id.abbreviate(8).name(),
                            Repository.shortenRefName(refName), commitTime(main, id));
                }
                ObjectId id = ObjectId.fromString(head);
                return new ProjectFactsScanner.GitHead(id.abbreviate(8).name(), head, commitTime(main, id));
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            log.debug("[GraphFreshness] 读 linked worktree 的 HEAD 失败（{}）: {}", root, e);
            return null;
        }
    }

    // ─────────────────────── 组装 ───────────────────────

    /**
     * 组装新鲜度结论。{@code facts} 传 null：两条分析链路不做项目现状那种全量统计，
     * {@link ProjectFactsScanner.Freshness} 的文字部分（summary / describe）用不到它。
     *
     * @param scanApplicable 源码扫描适不适用（不是 Java / Kotlin 仓库或目录不可读时为 false，这时不能说「类不存在」）
     * @param staleCount     已不存在、被过滤的个数（口径由调用方定：入口数或类数）
     * @param staleExamples  举例
     */
    public ProjectFactsScanner.Freshness freshness(String projectPath, boolean scanApplicable,
                                                   int staleCount, List<String> staleExamples) {
        GenerationCheckpointNode graph = graphCheckpoint(projectPath);
        return new ProjectFactsScanner.Freshness(
                null,
                graph == null ? null : graph.getLastCommit(),
                graph == null ? null : graph.getLastBranch(),
                graph == null ? null : graph.getGeneratedAt(),
                codeHead(projectPath),
                staleCount,
                staleExamples == null ? List.of() : staleExamples,
                scanApplicable);
    }

    /** 没有接入图库时的结论：图谱那一半如实写「读不到」，代码当前提交照常读，过滤掉的个数照常带。 */
    public static ProjectFactsScanner.Freshness withoutCheckpoint(String projectPath, boolean scanApplicable,
                                                                   int staleCount, List<String> staleExamples) {
        return new ProjectFactsScanner.Freshness(null, null, null, null, codeHead(projectPath), staleCount,
                staleExamples == null ? List.of() : staleExamples, scanApplicable);
    }

    /** 什么都没读到的结论（图库和仓库都没接）：各项如实写「读不到」。 */
    public static ProjectFactsScanner.Freshness unknown(boolean scanApplicable) {
        return new ProjectFactsScanner.Freshness(null, null, null, null, unknownHead(), 0, List.of(), scanApplicable);
    }

    /** 写进结果 JSON 的字段，键名与项目现状的 {@code freshness} 一致。 */
    public static Map<String, Object> toMap(ProjectFactsScanner.Freshness f) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", f.summary());
        out.put("graph_commit", f.graphCommit());
        out.put("graph_branch", f.graphBranch());
        out.put("graph_generated_at", f.graphGeneratedAt() == null ? null : f.graphGeneratedAt().toString());
        out.put("code_commit", f.codeHead() == null ? null : f.codeHead().commit());
        out.put("code_commit_time", f.codeHead() == null ? null : formatTime(f.codeHead().commitTime()));
        out.put("stale_classes", f.staleClasses());
        out.put("stale_examples", f.staleExamples());
        out.put("source_scan_applicable", f.scanApplicable());
        return out;
    }

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** epoch 秒写成 {@code yyyy-MM-dd HH:mm}（与项目现状同一个格式）；没有时为 null。 */
    public static String formatTime(Long epochSeconds) {
        return epochSeconds == null ? null : TIME.format(Instant.ofEpochSecond(epochSeconds));
    }

    /** 图谱构建时间写成 {@code yyyy-MM-dd HH:mm}；没有记录时为 null。 */
    public static String formatGraphTime(Instant generatedAt) {
        return generatedAt == null ? null : TIME.format(generatedAt);
    }
}
