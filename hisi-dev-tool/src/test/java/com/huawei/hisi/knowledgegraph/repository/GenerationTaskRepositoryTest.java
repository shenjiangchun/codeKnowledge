package com.huawei.hisi.knowledgegraph.repository;

import com.huawei.hisi.config.SQLiteSchemaInitializer;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 最终轮 #17（2026-12-20）：建图任务的阶段说明。图谱主体建完后任务保持 RUNNING、写明在跑哪个阶段，
 * 聚合跑完才标完成（完成时阶段说明清掉）。真内存 SQLite，走完整的建表 / 加列。
 */
class GenerationTaskRepositoryTest {

    private JdbcTemplate jdbc;
    private GenerationTaskRepository repository;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        new SQLiteSchemaInitializer(jdbc, new BCryptPasswordEncoder(), "").initialize();
        repository = new GenerationTaskRepository(jdbc);
    }

    private GenerationTask insertKg() {
        return repository.insert(GenerationTask.builder().taskType("KG").projectPath("C:/proj/booking").status("PENDING").build());
    }

    @Test
    @DisplayName("主体建完：计数落库、状态保持 RUNNING、写明阶段、没有结束时间；标完成后阶段说明清掉")
    void builtTaskStaysRunningWithItsStepUntilCompleted() {
        GenerationTask task = insertKg();
        repository.updateStarted(task.getId());

        repository.updateBuilt(task.getId(), 100, 42, 42, "聚合架构现状");

        Optional<GenerationTask> built = repository.findById(task.getId());
        assertThat(built).isPresent();
        assertThat(built.get().getStatus()).isEqualTo("RUNNING");
        assertThat(built.get().getCurrentStep()).isEqualTo("聚合架构现状");
        assertThat(built.get().getProgress()).isEqualTo(100);
        assertThat(built.get().getTotalCount()).isEqualTo(42);
        assertThat(built.get().getSuccessCount()).isEqualTo(42);
        assertThat(built.get().getFailCount()).isZero();
        assertThat(built.get().getFinishedAt()).isNull();

        repository.updateCurrentStep(task.getId(), "生成语义向量");
        assertThat(repository.findLatestByProjectPathAndType("C:/proj/booking", "KG").orElseThrow().getCurrentStep())
                .isEqualTo("生成语义向量");

        repository.updateCompleted(task.getId(), 100, 42, 42, 0);

        GenerationTask done = repository.findById(task.getId()).orElseThrow();
        assertThat(done.getStatus()).isEqualTo("COMPLETED");
        assertThat(done.getCurrentStep()).isNull();
        assertThat(done.getFinishedAt()).isNotNull();
    }

    @Test
    @DisplayName("聚合没跑完之前，按「运行中」查得到这个任务")
    void builtTaskCountsAsRunning() {
        GenerationTask task = insertKg();
        repository.updateStarted(task.getId());
        repository.updateBuilt(task.getId(), 100, 42, 42, "跨服务调用重连");

        List<GenerationTask> running = repository.findRunningOrPending("KG");

        assertThat(running).extracting(GenerationTask::getId).containsExactly(task.getId());
    }

    @Test
    @DisplayName("老库（建表时没有 current_step 列）：初始化器补上列，读写都正常")
    void oldDatabaseGetsTheColumnOnStartup() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate old = new JdbcTemplate(dataSource);
        // v7 之前的 generation_task 建表语句（没有 current_step）
        old.execute("""
                CREATE TABLE IF NOT EXISTS generation_task (
                    id            INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_type     TEXT NOT NULL,
                    project_path  TEXT NOT NULL,
                    status        TEXT DEFAULT 'PENDING',
                    progress      INTEGER DEFAULT 0,
                    total_count   INTEGER DEFAULT 0,
                    success_count INTEGER DEFAULT 0,
                    fail_count    INTEGER DEFAULT 0,
                    error_message TEXT,
                    started_at    INTEGER,
                    finished_at   INTEGER,
                    created_at    INTEGER DEFAULT (strftime('%s','now'))
                )
                """);
        old.update("INSERT INTO generation_task (task_type, project_path, status) VALUES ('KG', 'C:/proj/old', 'COMPLETED')");

        new SQLiteSchemaInitializer(old, new BCryptPasswordEncoder(), "").initialize();
        GenerationTaskRepository migrated = new GenerationTaskRepository(old);

        List<String> columns = old.queryForList("SELECT name FROM pragma_table_info('generation_task')", String.class);
        assertThat(columns).contains("current_step");
        GenerationTask legacy = migrated.findLatestByProjectPathAndType("C:/proj/old", "KG").orElseThrow();
        assertThat(legacy.getCurrentStep()).isNull();
        migrated.updateCurrentStep(legacy.getId(), "生成语义向量");
        assertThat(migrated.findById(legacy.getId()).orElseThrow().getCurrentStep()).isEqualTo("生成语义向量");
    }

    @Test
    @DisplayName("updateProgress 计数钳位在 total_count 以内（D4 兜底）")
    void updateProgressClampsCounters() {
        GenerationTask task = repository.insert(GenerationTask.builder()
                .taskType("VECTOR").projectPath("C:/proj/clamp").status("RUNNING").build());
        task.setTotalCount(10);
        repository.save(task);

        repository.updateProgress(task.getId(), 99, 80, 2);

        GenerationTask updated = repository.findById(task.getId()).orElseThrow();
        assertThat(updated.getProgress()).isEqualTo(10);
        assertThat(updated.getSuccessCount()).isEqualTo(10);
        assertThat(updated.getFailCount()).isEqualTo(2);
    }
}
