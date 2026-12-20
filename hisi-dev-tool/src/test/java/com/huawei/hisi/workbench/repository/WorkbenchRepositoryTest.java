package com.huawei.hisi.workbench.repository;

import com.huawei.hisi.workbench.config.WorkbenchSchemaInitializer;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 待办状态在真实 SQLite 里的持久化。
 *
 * <p>以前仓库里只有 upsertItem 一个写入口，它的冲突分支不写 status：修复流程改状态、用户点忽略，
 * 全都没有落库——待办永远显示「待处理」，清零进度永远是 0。业务单测里仓库是 mock 的，所以一直没被发现。
 */
class WorkbenchRepositoryTest {

    private WorkbenchRepository repository;

    @BeforeEach
    void setUp() {
        // SQLite 的内存库按连接存在，所以全程复用同一个连接
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        new WorkbenchSchemaInitializer(jdbcTemplate).initialize();
        repository = new WorkbenchRepository(jdbcTemplate);
    }

    private static WorkbenchItem item(String key, String title) {
        return WorkbenchItem.builder()
                .itemKey(key).source(WorkbenchItem.SOURCE_LOG).projectPath("P").title(title)
                .severity("P1").status(WorkbenchItem.STATUS_NEW).build();
    }

    @Test
    void statusChangesArePersistedForItemsThatAlreadyExist() {
        repository.upsertItem(item("log:P:1", "空指针"));
        WorkbenchItem stored = repository.findByKey("log:P:1");
        assertEquals(WorkbenchItem.STATUS_NEW, stored.getStatus());

        // 发起修复 → 等待确认 → 完成，是三条对同一行的状态更新
        repository.updateStatus(stored.getId(), WorkbenchItem.STATUS_RUNNING, 9L);
        WorkbenchItem running = repository.findByKey("log:P:1");
        assertEquals(WorkbenchItem.STATUS_RUNNING, running.getStatus());
        assertEquals(9L, running.getCurrentRunId());

        repository.updateStatus(stored.getId(), WorkbenchItem.STATUS_WAITING, 9L);
        assertEquals(WorkbenchItem.STATUS_WAITING, repository.findByKey("log:P:1").getStatus());

        repository.updateStatus(stored.getId(), WorkbenchItem.STATUS_DONE, null);
        WorkbenchItem done = repository.findByKey("log:P:1");
        assertEquals(WorkbenchItem.STATUS_DONE, done.getStatus());
        assertNull(done.getCurrentRunId());
    }

    @Test
    void ignoringAnItemSticks() {
        repository.upsertItem(item("log:P:1", "空指针"));
        WorkbenchItem stored = repository.findByKey("log:P:1");

        repository.updateStatus(stored.getId(), WorkbenchItem.STATUS_IGNORED, null);

        assertEquals(WorkbenchItem.STATUS_IGNORED, repository.findByKey("log:P:1").getStatus());
    }

    @Test
    void theAggregationSyncRefreshesContentWithoutTouchingTheStatus() {
        repository.upsertItem(item("log:P:1", "空指针"));
        WorkbenchItem stored = repository.findByKey("log:P:1");
        repository.updateStatus(stored.getId(), WorkbenchItem.STATUS_IGNORED, null);

        // 聚合同步：同一条待办带着新标题再来一次
        repository.upsertItem(item("log:P:1", "空指针（更新）"));

        WorkbenchItem after = repository.findByKey("log:P:1");
        assertEquals("空指针（更新）", after.getTitle());
        assertEquals(WorkbenchItem.STATUS_IGNORED, after.getStatus(), "同步不能覆盖用户的状态决定");
    }

    // ──────────────────────────── 关闭理由 / 已消失（2026-12-20 拍板） ────────────────────────────

    @Test
    void closeReasonIsStoredWithTheAutoClosedStatusAndClearedByLaterStatusChanges() {
        repository.upsertItem(item("log:P:1", "空指针"));
        long id = repository.findByKey("log:P:1").getId();

        // 证据阶段判不成立：待办已忽略 + 理由
        repository.updateStatus(id, WorkbenchItem.STATUS_IGNORED, 5L, "待办不成立：类是框架入口类");
        WorkbenchItem ignored = repository.findByKey("log:P:1");
        assertEquals(WorkbenchItem.STATUS_IGNORED, ignored.getStatus());
        assertEquals("待办不成立：类是框架入口类", ignored.getCloseReason());

        // 用户恢复：三参数的状态更新不带理由，旧理由必须清掉
        repository.updateStatus(id, WorkbenchItem.STATUS_NEW, 5L);
        WorkbenchItem restored = repository.findByKey("log:P:1");
        assertEquals(WorkbenchItem.STATUS_NEW, restored.getStatus());
        assertNull(restored.getCloseReason());
        assertEquals(false, restored.getManualKeep());
    }

    @Test
    void restoringAVanishedItemFlagsItAsManuallyKept() {
        repository.upsertItem(item("arch:rule:P:1", "循环依赖"));
        long id = repository.findByKey("arch:rule:P:1").getId();
        repository.updateStatus(id, WorkbenchItem.STATUS_VANISHED, null, "最新健康度快照里已不存在此问题");

        repository.restoreVanished(id);
        WorkbenchItem restored = repository.findByKey("arch:rule:P:1");

        assertEquals(WorkbenchItem.STATUS_NEW, restored.getStatus());
        assertNull(restored.getCloseReason(), "恢复后不再显示消失理由");
        assertEquals(true, restored.getManualKeep(), "之后的同步不能再把它自动转回已消失");

        // 来源里再次出现：恢复正常跟踪
        repository.clearManualKeep(id);
        assertEquals(false, repository.findByKey("arch:rule:P:1").getManualKeep());
    }

    @Test
    void anOldDatabaseWithoutTheNewColumnsIsUpgradedAndKeepsItsRows() {
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        // 升级前的表结构：除 close_reason / manual_keep 以外列都在
        jdbcTemplate.execute("""
            CREATE TABLE workbench_item (
                id INTEGER PRIMARY KEY AUTOINCREMENT, item_key TEXT UNIQUE NOT NULL, source TEXT NOT NULL,
                project_path TEXT NOT NULL, title TEXT NOT NULL, location TEXT, severity TEXT DEFAULT 'P2',
                status TEXT DEFAULT 'NEW', confidence TEXT, chain_status TEXT, why TEXT, suggestion TEXT,
                evidence_json TEXT, source_ref_json TEXT, occurrence_count INTEGER DEFAULT 1,
                first_seen_at INTEGER, last_seen_at INTEGER, current_run_id INTEGER,
                created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now'))
            )
            """);
        jdbcTemplate.update("INSERT INTO workbench_item (item_key, source, project_path, title, status) "
                + "VALUES ('arch:rule:P:old', 'arch_rule', 'P', '旧待办', 'NEW')");

        new WorkbenchSchemaInitializer(jdbcTemplate).initialize();
        WorkbenchRepository upgraded = new WorkbenchRepository(jdbcTemplate);

        WorkbenchItem old = upgraded.findByKey("arch:rule:P:old");
        assertEquals("旧待办", old.getTitle());
        assertNull(old.getCloseReason());
        assertEquals(false, old.getManualKeep());
        upgraded.updateStatus(old.getId(), WorkbenchItem.STATUS_VANISHED, null, "理由");
        assertEquals("理由", upgraded.findByKey("arch:rule:P:old").getCloseReason());
    }
}
