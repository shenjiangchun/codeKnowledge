package com.huawei.hisi.v8;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * v8 身份模型所需的 schema 增量（幂等，可对旧库/新库/迁移后的库反复执行）。
 *
 * <p>新增：
 * <ul>
 *   <li>{@code sys_project.project_key}（唯一 slug）</li>
 *   <li>{@code sys_project_repository.repo_id}（稳定仓库 ID，唯一）</li>
 *   <li>{@code path_id_mapping}：旧物理路径 → project_id / repo_id 映射（迁移审计 + 兼容解析）</li>
 *   <li>{@code v8_meta}：k/v（identity_mode=id|path、migrated_at 等）</li>
 *   <li>路径键表（generation_task / kg_schedule / glossary_term / apm_session / apm_test_case /
 *       app_log_config / architecture_diagnosis_snapshot / workbench_item / team_debt_issue_map）
 *       补 {@code project_id}、{@code repo_id} 列</li>
 * </ul>
 */
public final class V8Schema {

    private V8Schema() {
    }

    /** 带 project_path 或 scope 作为作用域键的表。 */
    public static final List<String> PATH_TABLES = List.of(
            "generation_task",
            "kg_schedule",
            "glossary_term",
            "apm_session",
            "apm_test_case",
            "app_log_config",
            "architecture_diagnosis_snapshot",
            "workbench_item",
            "team_debt_issue_map",
            "workbench_fix_run",
            "eval_case"
    );

    public static void ensureSchema(JdbcTemplate jdbc) {
        addColumn(jdbc, "sys_project", "project_key", "TEXT");
        addColumn(jdbc, "sys_project_repository", "repo_id", "TEXT");
        try {
            jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_sys_project_key ON sys_project(project_key)");
        } catch (Exception ignored) {
            // 旧库里可能有空值/重复：运行时 slug 生成器会避免；索引留给迁移脚本清理后再建
        }
        try {
            // repo_id 允许重复（同一物理仓库被多个团队项目绑定时共享同一个确定性 repoId；路径→ID 映射要求一致）；
            // 早期版本建过唯一索引，这里删掉换成普通索引。
            jdbc.execute("DROP INDEX IF EXISTS ux_sys_project_repository_repo_id");
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_sys_project_repository_repo_id ON sys_project_repository(repo_id)");
        } catch (Exception ignored) {
        }
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS path_id_mapping (
                        old_path        TEXT PRIMARY KEY,
                        normalized_path TEXT NOT NULL,
                        project_id      TEXT,
                        repo_id         TEXT NOT NULL,
                        created_at      INTEGER DEFAULT (strftime('%s','now'))
                    )
                    """);
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_path_id_mapping_repo ON path_id_mapping(repo_id)");
        } catch (Exception ignored) {
        }
        try {
            jdbc.execute("CREATE TABLE IF NOT EXISTS v8_meta (k TEXT PRIMARY KEY, v TEXT)");
        } catch (Exception ignored) {
        }
        for (String table : PATH_TABLES) {
            addColumn(jdbc, table, "project_id", "TEXT");
            addColumn(jdbc, table, "repo_id", "TEXT");
            addIndex(jdbc, "idx_" + table + "_repo_id", table, "repo_id");
            addIndex(jdbc, "idx_" + table + "_project_id", table, "project_id");
        }
    }

    private static void addColumn(JdbcTemplate jdbc, String table, String column, String type) {
        try {
            jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        } catch (Exception ignored) {
            // 列已存在或无此表
        }
    }

    private static void addIndex(JdbcTemplate jdbc, String index, String table, String column) {
        try {
            jdbc.execute("CREATE INDEX IF NOT EXISTS " + index + " ON " + table + "(" + column + ")");
        } catch (Exception ignored) {
        }
    }
}
