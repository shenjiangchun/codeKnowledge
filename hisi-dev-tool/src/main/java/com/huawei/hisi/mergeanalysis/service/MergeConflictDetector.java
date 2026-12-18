package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.merge.MergeAlgorithm;
import org.eclipse.jgit.merge.MergeResult;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTree;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 合并冲突判定：把 {@code source} 合入 {@code target} 会不会冲突（F09）。
 *
 * <p>做法和 git 合并是同一套：找到共同祖先，分别看两边自共同祖先之后各改了哪些文件（带改名识别），
 * 两边都动过的文件做一次内存里的内容级三方合并（JGit {@link MergeAlgorithm}，文本逐行合并）。
 * 结论三选一：无冲突 / 有 N 个文件冲突（列文件） / 无法判定（写明原因，不猜）。
 *
 * <p>逐个文件的判定口径（与 git 一致）：
 * <ul>
 *   <li>两边改的是同一个文件：三方合并干净 → 无冲突；有交叠 → 冲突；两边改成一样 → 无冲突；</li>
 *   <li>一边改、另一边删（modify/delete）、一边挪走、另一边删（rename/delete）→ 冲突；</li>
 *   <li>两边把同一个文件挪到不同路径（rename/rename）→ 冲突；</li>
 *   <li>两边各自新建了同名文件且内容不同（add/add）、一边挪到某个路径而另一边在那个路径上新建了文件（rename/add）→ 冲突；</li>
 *   <li>一边新增文件、而它的上级目录在另一边是一个文件（directory/file）→ 冲突；</li>
 *   <li>二进制文件两边都改了 → 冲突（没法逐行合并）。</li>
 * </ul>
 *
 * <p>以下情况如实写「无法判定」：两条分支没有共同祖先；仓库对象不全（拉取时浅克隆、对象损坏）；文件大到没法在内存里合并。
 * 判定过程本身出任何错也归到「无法判定」，不抛给上层。
 *
 * <p>不改工作区、不写仓库，只读对象库。
 */
@Slf4j
public final class MergeConflictDetector {

    /** 单个文件超过这个大小就不在内存里做三方合并（整个结论转成「无法判定」）。 */
    static final long MAX_MERGE_BYTES = 50L * 1024 * 1024;

    private MergeConflictDetector() {
    }

    /** 判定过程中断掉时的内部信号：带着原因归到「无法判定」。 */
    private static final class Undeterminable extends Exception {
        Undeterminable(String message) {
            super(message);
        }
    }

    /**
     * @param repository   仓库（只读对象库）
     * @param source       要合入的那个提交
     * @param target       被合入的那个提交
     * @param mergeBase    共同祖先；没有（无关的两条历史）时传 null
     * @param sourceLabel  提示语里对 source 的叫法（分支名）
     * @param targetLabel  提示语里对 target 的叫法
     */
    public static DiffResult.MergeConflict detect(Repository repository, RevCommit source, RevCommit target,
                                                  RevCommit mergeBase, String sourceLabel, String targetLabel) {
        String src = sourceLabel == null ? "source" : sourceLabel;
        String dst = targetLabel == null ? "target" : targetLabel;
        try (ObjectReader reader = repository.newObjectReader()) {
            if (mergeBase == null) {
                return DiffResult.MergeConflict.undeterminable(
                        src + " 和 " + dst + " 没有共同祖先（两条无关的历史），没有可用的三方合并基准");
            }
            RevTree sourceTree = tree(reader, source);
            RevTree targetTree = tree(reader, target);
            RevTree baseTree = tree(reader, mergeBase);
            String baseName = mergeBase.getId().abbreviate(8).name();

            List<DiffEntry> srcChanges = diff(repository, baseTree, sourceTree);
            List<DiffEntry> tgtChanges = diff(repository, baseTree, targetTree);

            // target 自共同祖先之后没有新提交：直接快进，不存在冲突
            if (mergeBase.getId().equals(target.getId())) {
                return DiffResult.MergeConflict.none(
                        "无冲突：" + dst + " 自共同祖先 " + baseName + " 之后没有改动，" + src + "（改了 "
                                + srcChanges.size() + " 个文件）可以直接快进合入",
                        baseName, true, srcChanges.size(), 0, 0);
            }
            // source 没有共同祖先之后的新改动：合进去等于什么都没变
            if (mergeBase.getId().equals(source.getId())) {
                return DiffResult.MergeConflict.none(
                        "无冲突：" + src + " 自共同祖先 " + baseName + " 之后没有改动，合入 " + dst + " 不会带来变化",
                        baseName, false, 0, tgtChanges.size(), 0);
            }

            Set<String> conflicts = new TreeSet<>();
            int bothChanged = walk(reader, baseTree, sourceTree, targetTree, srcChanges, tgtChanges, conflicts);

            if (!conflicts.isEmpty()) {
                return DiffResult.MergeConflict.conflict(new ArrayList<>(conflicts), baseName,
                        srcChanges.size(), tgtChanges.size(), bothChanged);
            }
            return DiffResult.MergeConflict.none(
                    "无冲突：" + src + " 合入 " + dst + " 可以自动合并（共同祖先 " + baseName + "；" + src + " 改了 "
                            + srcChanges.size() + " 个文件，" + dst + " 改了 " + tgtChanges.size()
                            + " 个文件，两边都改过的 " + bothChanged + " 个文件都能自动合并）",
                    baseName, false, srcChanges.size(), tgtChanges.size(), bothChanged);
        } catch (Undeterminable e) {
            return DiffResult.MergeConflict.undeterminable(e.getMessage());
        } catch (Exception e) {
            log.warn("[MergeConflict] 判定失败: {}", e.getMessage());
            return DiffResult.MergeConflict.undeterminable(
                    "仓库对象不全或读取出错，做不了三方合并（" + brief(e) + "）");
        }
    }

    /** 这个提交的树；对象不在本机（浅克隆、缺包）时转成「无法判定」。 */
    private static RevTree tree(ObjectReader reader, RevCommit commit) throws Undeterminable {
        try {
            RevTree tree = commit.getTree();
            reader.open(tree.getId()); // 树对象本身也得在
            return tree;
        } catch (Exception e) {
            throw new Undeterminable("仓库对象不全，读不到提交 " + commit.getId().abbreviate(8).name()
                    + " 的树（" + brief(e) + "）");
        }
    }

    /** 两棵树之间的改动清单（带改名识别，阈值沿用 JGit 默认的 60%）。 */
    private static List<DiffEntry> diff(Repository repository, RevTree from, RevTree to) throws Undeterminable {
        try (DiffFormatter formatter = new DiffFormatter(OutputStream.nullOutputStream())) {
            formatter.setRepository(repository);
            formatter.setDetectRenames(true);
            return formatter.scan(from, to);
        } catch (Exception e) {
            throw new Undeterminable("仓库对象不全，算不出两边的改动清单（" + brief(e) + "）");
        }
    }

    // ─────────────────────── 逐个路径判定 ───────────────────────

    /** 每一侧的改动，按「共同祖先里的路径」索引（新增的文件按新路径）。 */
    private static Map<String, DiffEntry> indexByBasePath(List<DiffEntry> changes) {
        Map<String, DiffEntry> out = new LinkedHashMap<>();
        for (DiffEntry e : changes) {
            out.put(e.getChangeType() == DiffEntry.ChangeType.ADD ? e.getNewPath() : e.getOldPath(), e);
        }
        return out;
    }

    private static Set<String> renameTargets(List<DiffEntry> changes) {
        Set<String> out = new LinkedHashSet<>();
        for (DiffEntry e : changes) {
            if (e.getChangeType() == DiffEntry.ChangeType.RENAME) {
                out.add(e.getNewPath());
            }
        }
        return out;
    }

    /**
     * 走一遍所有被动过的路径，冲突的文件放进 {@code conflicts}；返回两边都动过、做了内容级合并的文件数。
     */
    private static int walk(ObjectReader reader, RevTree baseTree, RevTree sourceTree, RevTree targetTree,
                           List<DiffEntry> srcChanges, List<DiffEntry> tgtChanges, Set<String> conflicts)
            throws IOException, Undeterminable {
        Map<String, DiffEntry> srcAt = indexByBasePath(srcChanges);
        Map<String, DiffEntry> tgtAt = indexByBasePath(tgtChanges);
        Set<String> srcRenameTo = renameTargets(srcChanges);
        Set<String> tgtRenameTo = renameTargets(tgtChanges);

        TreeSet<String> keys = new TreeSet<>(srcAt.keySet());
        keys.addAll(tgtAt.keySet());

        int bothChanged = 0;
        for (String path : keys) {
            DiffEntry s = srcAt.get(path);
            DiffEntry t = tgtAt.get(path);
            ObjectId baseBlob = blob(reader, baseTree, path);

            if (baseBlob == null) {
                // 共同祖先里没有这个路径：有一边（或两边）新建了它
                boolean sourceAdds = s != null && s.getChangeType() == DiffEntry.ChangeType.ADD;
                boolean targetAdds = t != null && t.getChangeType() == DiffEntry.ChangeType.ADD;
                if (sourceAdds && targetAdds) {
                    bothChanged++;
                    if (!cleanMerge(reader, null, blob(reader, sourceTree, path), blob(reader, targetTree, path))) {
                        conflicts.add(path);
                    }
                } else if (sourceAdds) {
                    // add/rename：target 把别的文件挪到了同一个路径
                    if (tgtRenameTo.contains(path) || directoryIsFileOnTheOtherSide(reader, targetTree, path)) {
                        conflicts.add(path);
                    }
                } else if (targetAdds) {
                    if (srcRenameTo.contains(path) || directoryIsFileOnTheOtherSide(reader, sourceTree, path)) {
                        conflicts.add(path);
                    }
                }
                continue;
            }

            boolean sourceTouched = s != null;
            boolean targetTouched = t != null;
            if (!sourceTouched || !targetTouched) {
                // 只有一边动过：另一边照旧。会出问题的只有「动的那边把文件挪到了另一边新建的路径上」
                DiffEntry c = sourceTouched ? s : t;
                if (c.getChangeType() == DiffEntry.ChangeType.RENAME) {
                    // rename/add：挪过去的那个路径上，另一边自己也新建了文件
                    String to = c.getNewPath();
                    RevTree otherTree = sourceTouched ? targetTree : sourceTree;
                    Set<String> otherRenames = sourceTouched ? tgtRenameTo : srcRenameTo;
                    if (otherRenames.contains(to)
                            || (blob(reader, otherTree, to) != null && blob(reader, baseTree, to) == null)) {
                        conflicts.add(to);
                    }
                }
                continue;
            }

            // 两边都动过这个文件
            bothChanged++;
            boolean sourceDeletes = s.getChangeType() == DiffEntry.ChangeType.DELETE;
            boolean targetDeletes = t.getChangeType() == DiffEntry.ChangeType.DELETE;
            if (sourceDeletes && targetDeletes) {
                continue;
            }
            if (sourceDeletes || targetDeletes) {
                // 一边改（或挪走）、另一边删
                conflicts.add(path);
                continue;
            }
            boolean sourceRenames = s.getChangeType() == DiffEntry.ChangeType.RENAME;
            boolean targetRenames = t.getChangeType() == DiffEntry.ChangeType.RENAME;
            if (sourceRenames && targetRenames && !s.getNewPath().equals(t.getNewPath())) {
                // 两边把同一个文件挪到了不同的路径
                conflicts.add(path);
                continue;
            }
            String resultPath = sourceRenames ? s.getNewPath() : targetRenames ? t.getNewPath() : path;

            // rename/add：一边挪到某个路径，另一边在那个路径上自己新建了文件
            if (sourceRenames && !targetRenames && blob(reader, targetTree, resultPath) != null
                    && blob(reader, baseTree, resultPath) == null) {
                conflicts.add(resultPath);
                continue;
            }
            if (targetRenames && !sourceRenames && blob(reader, sourceTree, resultPath) != null
                    && blob(reader, baseTree, resultPath) == null) {
                conflicts.add(resultPath);
                continue;
            }

            ObjectId ours = blob(reader, sourceTree, sourceRenames ? resultPath : path);
            ObjectId theirs = blob(reader, targetTree, targetRenames ? resultPath : path);
            if (ours == null || theirs == null) {
                // 改动清单和树对不上（改名相似度没过阈值之类）：不猜，按冲突计
                conflicts.add(resultPath);
                continue;
            }
            if (!cleanMerge(reader, baseBlob, ours, theirs)) {
                conflicts.add(resultPath);
            }
        }
        return bothChanged;
    }

    /** 新增的文件 {@code path} 的某级上级目录，在另一边的树里是一个文件（directory/file 冲突）。 */
    private static boolean directoryIsFileOnTheOtherSide(ObjectReader reader, RevTree otherTree, String path)
            throws IOException {
        for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
            String dir = path.substring(0, slash);
            try (TreeWalk tw = TreeWalk.forPath(reader, dir, otherTree)) {
                if (tw != null && !tw.isSubtree()) {
                    return true;
                }
            }
        }
        return false;
    }

    // ─────────────────────── 内容级三方合并 ───────────────────────

    /** 树里这个路径上的文件对象；路径不存在或是个目录时为 null。 */
    private static ObjectId blob(ObjectReader reader, RevTree tree, String path) throws IOException {
        if (path == null || tree == null) {
            return null;
        }
        try (TreeWalk tw = TreeWalk.forPath(reader, path, tree)) {
            if (tw == null || tw.isSubtree() || FileMode.GITLINK.equals(tw.getFileMode(0))) {
                return null;
            }
            return tw.getObjectId(0);
        }
    }

    /**
     * 内容级三方合并干不干净。base 可以为 null（两边各自新建了同名文件，按空文件做基准，和 git 一致）。
     */
    private static boolean cleanMerge(ObjectReader reader, ObjectId base, ObjectId ours, ObjectId theirs)
            throws IOException, Undeterminable {
        if (ours == null || theirs == null) {
            return false;
        }
        if (ours.equals(theirs)) {
            return true; // 两边改成了一样
        }
        if (base != null && (base.equals(ours) || base.equals(theirs))) {
            return true;
        }
        byte[] baseBytes = base == null ? new byte[0] : bytes(reader, base);
        byte[] ourBytes = bytes(reader, ours);
        byte[] theirBytes = bytes(reader, theirs);
        if (RawText.isBinary(baseBytes) || RawText.isBinary(ourBytes) || RawText.isBinary(theirBytes)) {
            return false; // 二进制文件两边都改了：没法逐行合并，git 也记冲突
        }
        MergeResult<RawText> result = new MergeAlgorithm().merge(RawTextComparator.DEFAULT,
                new RawText(baseBytes), new RawText(ourBytes), new RawText(theirBytes));
        return !result.containsConflicts();
    }

    private static byte[] bytes(ObjectReader reader, ObjectId blobId) throws IOException, Undeterminable {
        ObjectLoader loader = reader.open(blobId);
        if (loader.getSize() > MAX_MERGE_BYTES) {
            throw new Undeterminable("文件大到没法在内存里做三方合并（对象 " + blobId.abbreviate(8).name()
                    + "，" + loader.getSize() + " 字节）");
        }
        return loader.getCachedBytes((int) MAX_MERGE_BYTES);
    }

    private static String brief(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        String oneLine = message.split("\\R", 2)[0];
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "…" : oneLine;
    }
}
