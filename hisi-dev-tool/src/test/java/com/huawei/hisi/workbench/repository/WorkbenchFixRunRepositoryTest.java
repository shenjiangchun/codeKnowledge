package com.huawei.hisi.workbench.repository;

import com.huawei.hisi.workbench.config.WorkbenchSchemaInitializer;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 修复运行的持久化：基线分支（base_branch）的写入读回，以及老库补列。
 *
 * <p>base_branch 是合入分析接入自动修复流后新增的列——E2E 阶段用它做修复 diff 的基线。
 * 老库没有这一列，初始化器要幂等补上且不动已有行。
 */
class WorkbenchFixRunRepositoryTest {

    private static SingleConnectionDataSource dataSource() {
        // SQLite 的内存库按连接存在，所以全程复用同一个连接
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        return dataSource;
    }

    private static WorkbenchFixRunRepository repository(JdbcTemplate jdbcTemplate) {
        new WorkbenchSchemaInitializer(jdbcTemplate).initialize();
        return new WorkbenchFixRunRepository(jdbcTemplate);
    }

    private static WorkbenchFixRun run(String baseBranch) {
        return WorkbenchFixRun.builder()
                .itemKey("k1").sessionUuid("uuid-1").projectPath("P")
                .status(WorkbenchFixRun.STATUS_RUNNING)
                .baseBranch(baseBranch).build();
    }

    @Test
    void baseBranchIsPersistedAndReadBack() {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource());
        WorkbenchFixRunRepository repository = repository(jdbcTemplate);

        WorkbenchFixRun saved = repository.save(run("main"));
        assertEquals("main", repository.findById(saved.getId()).orElseThrow().getBaseBranch());

        saved.setBaseBranch("develop");
        repository.save(saved);
        assertEquals("develop", repository.findById(saved.getId()).orElseThrow().getBaseBranch());
    }

    @Test
    void initializerAddsTheColumnToAnOlderDatabaseWithoutTouchingExistingRows() {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource());
        // 老库结构：没有 base_branch 列，且已有一行数据
        jdbcTemplate.execute("""
            CREATE TABLE workbench_fix_run (
                id               INTEGER PRIMARY KEY AUTOINCREMENT,
                item_key         TEXT NOT NULL,
                session_uuid     TEXT UNIQUE NOT NULL,
                session_id       INTEGER,
                project_path     TEXT NOT NULL,
                status           TEXT DEFAULT 'RUNNING',
                current_stage    TEXT,
                stage_index      INTEGER DEFAULT 0,
                iteration        INTEGER DEFAULT 1,
                chosen_option    TEXT,
                push_requested   INTEGER DEFAULT 0,
                worktree_path    TEXT,
                branch_name      TEXT,
                commit_hash      TEXT,
                pushed           INTEGER DEFAULT 0,
                error_message    TEXT,
                created_at       INTEGER DEFAULT (strftime('%s','now')),
                updated_at       INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.execute("INSERT INTO workbench_fix_run (item_key, session_uuid, project_path) "
                + "VALUES ('old', 'uuid-old', 'P')");

        WorkbenchFixRunRepository repository = repository(jdbcTemplate);

        // 老行还在，补的列是空值；再初始化一次也不报错（幂等）
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM workbench_fix_run WHERE item_key = 'old'", Integer.class));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT base_branch FROM workbench_fix_run WHERE item_key = 'old'", String.class));
        new WorkbenchSchemaInitializer(jdbcTemplate).initialize();

        // 补列后新行可正常写入读回
        WorkbenchFixRun saved = repository.save(run("main"));
        assertEquals("main", repository.findById(saved.getId()).orElseThrow().getBaseBranch());
    }
}
