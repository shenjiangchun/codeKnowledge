package com.huawei.hisi.knowledgegraph.repository;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Unified generation task repository (SQLite).
 * Replaces KnowledgeGraphTaskRepository, VectorGenerationTaskRepository,
 * and KgGenerationLogRepository.
 *
 * Table created by SQLiteSchemaInitializer as "generation_task".
 */
@Repository
public class GenerationTaskRepository {

    private static final Logger LOG = LoggerFactory.getLogger(GenerationTaskRepository.class);

    private final JdbcTemplate jdbcTemplate;

    public GenerationTaskRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final RowMapper<GenerationTask> ROW_MAPPER = (rs, rowNum) -> GenerationTask.builder()
        .id(rs.getLong("id"))
        .taskType(rs.getString("task_type"))
        .projectPath(rs.getString("project_path"))
        .status(rs.getString("status"))
        .progress(rs.getObject("progress") != null ? rs.getInt("progress") : 0)
        .totalCount(rs.getObject("total_count") != null ? rs.getInt("total_count") : 0)
        .successCount(rs.getObject("success_count") != null ? rs.getInt("success_count") : 0)
        .failCount(rs.getObject("fail_count") != null ? rs.getInt("fail_count") : 0)
        .errorMessage(rs.getString("error_message"))
        .currentStep(rs.getString("current_step"))
        .startedAt(rs.getObject("started_at") != null ? rs.getLong("started_at") : null)
        .finishedAt(rs.getObject("finished_at") != null ? rs.getLong("finished_at") : null)
        .createdAt(rs.getObject("created_at") != null ? rs.getLong("created_at") : null)
        .build();

    // ==================== Insert ====================

    /**
     * Insert a new task. Returns the task with its generated id.
     *
     * <p>2026-12-30 REL-7：优先用 JDBC 生成键（{@code RETURN_GENERATED_KEYS}）取新 id，
     * 不再每次 insert 都回查 {@code ORDER BY id DESC LIMIT 1}（长年运行 generation_task 变大后是全表排序）；
     * 驱动拿不到生成键时才回退旧查询。</p>
     */
    public GenerationTask insert(GenerationTask task) {
        String sql = """
            INSERT INTO generation_task (task_type, project_path, status, progress, total_count,
                success_count, fail_count, error_message, started_at, finished_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        org.springframework.jdbc.support.GeneratedKeyHolder keyHolder =
                new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            java.sql.PreparedStatement ps = connection.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, task.getTaskType());
            ps.setString(2, task.getProjectPath());
            ps.setString(3, task.getStatus() != null ? task.getStatus() : "PENDING");
            ps.setInt(4, task.getProgress() != null ? task.getProgress() : 0);
            ps.setInt(5, task.getTotalCount() != null ? task.getTotalCount() : 0);
            ps.setInt(6, task.getSuccessCount() != null ? task.getSuccessCount() : 0);
            ps.setInt(7, task.getFailCount() != null ? task.getFailCount() : 0);
            ps.setString(8, task.getErrorMessage());
            ps.setObject(9, task.getStartedAt());
            ps.setObject(10, task.getFinishedAt());
            return ps;
        }, keyHolder);

        Number generatedId = null;
        try {
            generatedId = keyHolder.getKey();
        } catch (Exception ignored) {
            // 某些驱动返回多列/空键；走回退查询
        }
        if (generatedId != null) {
            long id = generatedId.longValue();
            Optional<GenerationTask> byId = findById(id);
            if (byId.isPresent()) {
                return byId.get();
            }
            task.setId(id);
            return task;
        }

        // Fallback: Retrieve the generated task by querying the latest for this project and type
        Optional<GenerationTask> insertedTask = findLatestByProjectPathAndType(task.getProjectPath(), task.getTaskType());
        if (insertedTask.isPresent()) {
            return insertedTask.get();
        }
        return task;
    }

    // ==================== Update ====================

    /**
     * Update task status and timestamps.
     */
    public int updateStatus(Long id, String status) {
        LOG.info("[updateStatus] Called with id={}, status={}", id, status);
        String sql = "UPDATE generation_task SET status = ? WHERE id = ?";
        int rows = jdbcTemplate.update(sql, status, id);
        LOG.info("[updateStatus] Updated {} rows for id={}, new status={}", rows, id, status);
        return rows;
    }

    /**
     * Mark task as started.
     */
    public int updateStarted(Long id) {
        LOG.info("[updateStarted] Called with id={}", id);
        String sql = "UPDATE generation_task SET status = 'RUNNING', started_at = strftime('%s','now') WHERE id = ?";
        int rows = jdbcTemplate.update(sql, id);
        LOG.info("[updateStarted] Updated {} rows for id={}", rows, id);
        return rows;
    }

    /**
     * Mark task as completed.
     */
    public int updateCompleted(Long id, int progress, int totalCount, int successCount, int failCount) {
        LOG.info("[updateCompleted] Called with id={}, progress={}, totalCount={}, successCount={}, failCount={}",
            id, progress, totalCount, successCount, failCount);
        // 全部失败时标记为 FAILED，而非 COMPLETED
        String status = (totalCount > 0 && successCount == 0 && failCount > 0) ? "FAILED" : "COMPLETED";
        String sql = """
            UPDATE generation_task SET status = ?,
                progress = ?, total_count = ?, success_count = ?, fail_count = ?,
                finished_at = strftime('%s','now'), current_step = NULL
            WHERE id = ?
            """;
        int rows = jdbcTemplate.update(sql, status, progress, totalCount, successCount, failCount, id);
        LOG.info("[updateCompleted] Updated {} rows for id={}, final progress={}/{}, success={}, fail={}, status={}",
            rows, id, progress, totalCount, successCount, failCount, status);
        return rows;
    }

    /**
     * 主体已经建完、后续阶段（跨服务重连 / 向量 / 架构现状聚合）还在跑：计数先落库，状态保持 RUNNING，
     * 并写明当前阶段。以前主体一建完就标 COMPLETED，之后聚合还要跑几分钟，这期间做的诊断读到的现状并不完整。
     */
    public int updateBuilt(Long id, int progress, int totalCount, int successCount, String currentStep) {
        LOG.info("[updateBuilt] id={}, progress={}, totalCount={}, currentStep={}", id, progress, totalCount, currentStep);
        String sql = """
            UPDATE generation_task SET status = 'RUNNING',
                progress = ?, total_count = ?, success_count = ?, fail_count = 0,
                current_step = ?, finished_at = NULL
            WHERE id = ?
            """;
        return jdbcTemplate.update(sql, progress, totalCount, successCount, currentStep, id);
    }

    /** RUNNING 期间换阶段说明，不碰状态与计数。 */
    public int updateCurrentStep(Long id, String currentStep) {
        return jdbcTemplate.update("UPDATE generation_task SET current_step = ? WHERE id = ?", currentStep, id);
    }

    /**
     * Mark task as failed.
     */
    public int updateFailed(Long id, String errorMessage) {
        LOG.info("[updateFailed] Called with id={}, errorMessage={}", id, errorMessage);
        String sql = """
            UPDATE generation_task SET status = 'FAILED',
                error_message = ?, finished_at = strftime('%s','now')
            WHERE id = ?
            """;
        int rows = jdbcTemplate.update(sql, errorMessage, id);
        LOG.info("[updateFailed] Updated {} rows for id={}", rows, id);
        return rows;
    }

    /**
     * 只更新说明列，不碰状态与计数：给「把结果摘要写进 error_message 做展示」的任务用。
     * 不要为了写说明再 {@link #save} 一遍任务实体——内存里的实体还是插入时的状态，会把刚写好的完成状态覆盖回去。
     */
    public int updateErrorMessage(Long id, String message) {
        return jdbcTemplate.update("UPDATE generation_task SET error_message = ? WHERE id = ?", message, id);
    }

    /**
     * Update progress counters (for in-progress tasks).
     */
    public int updateProgress(Long id, int progress, int successCount, int failCount) {
        LOG.info("[updateProgress] Called with id={}, progress={}, successCount={}, failCount={}",
            id, progress, successCount, failCount);
        // 2026-12-31 内网缺陷 D4 兜底：计数钳位在 total_count 以内（根治在 VectorGenerationService 传对本任务 taskId）
        String sql = "UPDATE generation_task SET progress = MIN(?, total_count), success_count = MIN(?, total_count), fail_count = ? WHERE id = ?";
        int rows = jdbcTemplate.update(sql, progress, successCount, failCount, id);
        LOG.info("[updateProgress] Updated {} rows for id={}, current progress={}/{}, success={}, fail={}",
            rows, id, progress, progress, successCount, failCount);
        return rows;
    }

    /**
     * Full update of a task.
     */
    public GenerationTask save(GenerationTask task) {
        LOG.info("[save] Called with task={}", task);
        if (task.getId() == null) {
            LOG.info("[save] Inserting new task");
            return insert(task);
        }
        String sql = """
            UPDATE generation_task SET task_type = ?, project_path = ?, status = ?,
                progress = ?, total_count = ?, success_count = ?, fail_count = ?,
                error_message = ?, started_at = ?, finished_at = ?
            WHERE id = ?
            """;
        int rows = jdbcTemplate.update(sql,
            task.getTaskType(),
            task.getProjectPath(),
            task.getStatus(),
            task.getProgress(),
            task.getTotalCount(),
            task.getSuccessCount(),
            task.getFailCount(),
            task.getErrorMessage(),
            task.getStartedAt(),
            task.getFinishedAt(),
            task.getId()
        );
        LOG.info("[save] Updated {} rows for task id={}", rows, task.getId());
        return findById(task.getId()).orElse(task);
    }

    // ==================== Find ====================

    /**
     * Find by ID.
     */
    public Optional<GenerationTask> findById(Long id) {
        String sql = "SELECT * FROM generation_task WHERE id = ?";
        List<GenerationTask> results = jdbcTemplate.query(sql, ROW_MAPPER, id);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Find the latest task for a given project path and task type.
     */
    public Optional<GenerationTask> findLatestByProjectPathAndType(String projectPath, String taskType) {
        String sql = "SELECT * FROM generation_task WHERE project_path = ? AND task_type = ? ORDER BY id DESC LIMIT 1";
        List<GenerationTask> results = jdbcTemplate.query(sql, ROW_MAPPER, projectPath, taskType);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Find the latest task for a given project path (any type).
     */
    public Optional<GenerationTask> findLatestByProjectPath(String projectPath) {
        String sql = "SELECT * FROM generation_task WHERE project_path = ? ORDER BY id DESC LIMIT 1";
        List<GenerationTask> results = jdbcTemplate.query(sql, ROW_MAPPER, projectPath);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Find latest tasks for multiple project paths (one per path, for a given type).
     */
    public List<GenerationTask> findLatestByProjectPaths(List<String> projectPaths, String taskType) {
        if (projectPaths == null || projectPaths.isEmpty()) {
            return List.of();
        }

        String placeholders = String.join(",", projectPaths.stream().map(s -> "?").toArray(String[]::new));
        String sql = """
            SELECT t.* FROM generation_task t
            INNER JOIN (
                SELECT project_path, MAX(id) as max_id FROM generation_task
                WHERE project_path IN (%s) AND task_type = ?
                GROUP BY project_path
            ) latest ON t.id = latest.max_id
            """.formatted(placeholders);

        Object[] params = new Object[projectPaths.size() + 1];
        for (int i = 0; i < projectPaths.size(); i++) {
            params[i] = projectPaths.get(i);
        }
        params[projectPaths.size()] = taskType;

        try {
            return jdbcTemplate.query(sql, ROW_MAPPER, params);
        } catch (Exception e) {
            LOG.warn("findLatestByProjectPaths failed: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Find all running or pending tasks (optionally filtered by type).
     */
    public List<GenerationTask> findRunningOrPending(String taskType) {
        if (taskType != null) {
            String sql = "SELECT * FROM generation_task WHERE status IN ('PENDING', 'RUNNING') AND task_type = ? ORDER BY created_at DESC";
            return jdbcTemplate.query(sql, ROW_MAPPER, taskType);
        }
        String sql = "SELECT * FROM generation_task WHERE status IN ('PENDING', 'RUNNING') ORDER BY created_at DESC";
        return jdbcTemplate.query(sql, ROW_MAPPER);
    }

    /**
     * Find tasks by project path and type, ordered by creation time descending.
     */
    public List<GenerationTask> findByProjectPathAndType(String projectPath, String taskType) {
        String sql = "SELECT * FROM generation_task WHERE project_path = ? AND task_type = ? ORDER BY created_at DESC";
        return jdbcTemplate.query(sql, ROW_MAPPER, projectPath, taskType);
    }

    /**
     * Find all tasks by task type.
     */
    public List<GenerationTask> findByTaskType(String taskType) {
        String sql = "SELECT * FROM generation_task WHERE task_type = ? ORDER BY id DESC";
        return jdbcTemplate.query(sql, ROW_MAPPER, taskType);
    }

    // ==================== Delete ====================

    /**
     * Delete all tasks for a given project path and type.
     */
    public void deleteByProjectPathAndType(String projectPath, String taskType) {
        String sql = "DELETE FROM generation_task WHERE project_path = ? AND task_type = ?";
        jdbcTemplate.update(sql, projectPath, taskType);
    }

    /**
     * Delete all tasks for a given project path (any type).
     */
    public void deleteByProjectPath(String projectPath) {
        String sql = "DELETE FROM generation_task WHERE project_path = ?";
        jdbcTemplate.update(sql, projectPath);
    }

    /**
     * 2026-12-30 REL-7：保留期清理——删除 cutoff 之前已结束（COMPLETED/FAILED）的任务行。
     * 此前 generation_task 只增不减，长年运行后按 project_path/type 的轮询查询越来越慢。
     *
     * @param cutoffEpochSeconds 以秒为单位的截止时间（created_at < cutoff 的行被删除）
     * @return 删除行数
     */
    public int deleteFinishedBefore(long cutoffEpochSeconds) {
        return jdbcTemplate.update(
                "DELETE FROM generation_task WHERE status IN ('COMPLETED','FAILED') "
                        + "AND created_at IS NOT NULL AND created_at < ?",
                cutoffEpochSeconds);
    }
}
