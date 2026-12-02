package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 合入分析结果索引：归档文件的唯一事实源。
 *
 * <p>文件约定：{@code <worktree>/.hisi-devtool/merge-analysis/<runId>.json}——修复流的 E2E 阶段
 * 把合入分析结果（成功或失败）归档进去，agent 经 {@code ma_*} MCP 工具按需取明细，
 * 不全量塞进提示词（参照架构深度分析的 evidenceManifest + arch-evidence 归档范式）。
 * 归档失败只记日志，不阻塞修复流：影响的是 agent 按需取数，内联结果不受影响。
 */
public final class MergeAnalysisIndex {

    private static final Logger log = LoggerFactory.getLogger(MergeAnalysisIndex.class);

    /** worktree 内归档目录（与 arch-evidence 同级的 .hisi-devtool 约定）。 */
    public static final String DIR = ".hisi-devtool/merge-analysis";

    private MergeAnalysisIndex() {
    }

    public static Path file(Path worktree, long runId) {
        return worktree.resolve(DIR).resolve(runId + ".json");
    }

    public static void write(Path worktree, long runId, Map<String, Object> index, ObjectMapper objectMapper) {
        try {
            Path file = file(worktree, runId);
            Files.createDirectories(file.getParent());
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), index);
        } catch (Exception e) {
            log.warn("[MergeAnalysisIndex] 归档失败 {}: {}", file(worktree, runId), e.getMessage());
        }
    }
}
