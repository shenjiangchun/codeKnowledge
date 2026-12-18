package com.huawei.hisi.mergeanalysis.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

/**
 * 需要能被 Jackson 反序列化：节点重跑时上游输出从事件表读回，是 {@code Map} 而非内存对象，
 * {@code ImpactAnalysisDagNode} 会 {@code convertValue(map, DiffResult.class)}。
 * {@code @Builder} 会隐藏默认构造器，所以这里显式补回无参/全参构造器。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DiffResult {
    private String sourceBranch;
    private String targetBranch;
    private int totalFiles;
    private int totalAdditions;
    private int totalDeletions;
    private List<FileDiff> files;
    /**
     * 这两条分支合并会不会冲突（F09）。只增不改：旧事件里没有这个字段，读回来是 null，表示当时没有判定。
     */
    private MergeConflict mergeConflict;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FileDiff {
        private String filePath;
        private String changeType; // ADD, MODIFY, DELETE, RENAME
        private int additions;
        private int deletions;
        private String patch; // unified diff text
    }

    /**
     * 合并冲突结论。{@code status} 三选一：
     * {@code NONE} 无冲突；{@code CONFLICT} 有冲突（{@code conflictFiles} 列出文件）；
     * {@code UNKNOWN} 无法判定（{@code reason} 写明原因，不猜）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MergeConflict {
        public static final String STATUS_NONE = "NONE";
        public static final String STATUS_CONFLICT = "CONFLICT";
        public static final String STATUS_UNKNOWN = "UNKNOWN";

        /** NONE / CONFLICT / UNKNOWN */
        private String status;
        /** 冲突文件数；CONFLICT 时等于 conflictFiles.size()，其余为 0 */
        private int conflictCount;
        /** 冲突的文件（仓库相对路径）；CONFLICT 时非空 */
        private List<String> conflictFiles;
        /** 无法判定的原因；只有 UNKNOWN 时才有 */
        private String reason;
        /** 给人看的一句话结论：无冲突 / 有 N 个文件冲突 / 无法判定：原因 */
        private String summary;
        /** 共同祖先的缩写提交号；没有共同祖先或无法判定时为 null */
        private String mergeBase;
        /** target 自共同祖先之后没有改动，可以直接快进合并（这时一定无冲突） */
        private boolean fastForward;
        /** source 自共同祖先之后改了多少文件（含新增、删除、改名） */
        private int sourceChangedFiles;
        /** target 自共同祖先之后改了多少文件 */
        private int targetChangedFiles;
        /** 两边都改过、做了内容级三方合并的文件数 */
        private int bothChangedFiles;

        public static MergeConflict undeterminable(String reason) {
            return builder().status(STATUS_UNKNOWN).conflictCount(0).conflictFiles(List.of())
                    .reason(reason).summary("无法判定：" + reason).build();
        }

        public static MergeConflict none(String summary, String mergeBase, boolean fastForward,
                                        int sourceChangedFiles, int targetChangedFiles, int bothChangedFiles) {
            return builder().status(STATUS_NONE).conflictCount(0).conflictFiles(List.of())
                    .summary(summary).mergeBase(mergeBase).fastForward(fastForward)
                    .sourceChangedFiles(sourceChangedFiles).targetChangedFiles(targetChangedFiles)
                    .bothChangedFiles(bothChangedFiles).build();
        }

        public static MergeConflict conflict(List<String> conflictFiles, String mergeBase,
                                             int sourceChangedFiles, int targetChangedFiles, int bothChangedFiles) {
            List<String> files = List.copyOf(conflictFiles);
            return builder().status(STATUS_CONFLICT).conflictCount(files.size()).conflictFiles(files)
                    .summary(summarizeConflict(files)).mergeBase(mergeBase)
                    .sourceChangedFiles(sourceChangedFiles).targetChangedFiles(targetChangedFiles)
                    .bothChangedFiles(bothChangedFiles).build();
        }

        private static String summarizeConflict(List<String> files) {
            StringBuilder sb = new StringBuilder("有 ").append(files.size()).append(" 个文件冲突：");
            int shown = 0;
            for (String f : files) {
                if (shown++ >= 20) {
                    sb.append("…（其余 ").append(files.size() - 20).append(" 个见 conflictFiles）");
                    break;
                }
                if (shown > 1) {
                    sb.append("、");
                }
                sb.append(f);
            }
            return sb.toString();
        }
    }
}
