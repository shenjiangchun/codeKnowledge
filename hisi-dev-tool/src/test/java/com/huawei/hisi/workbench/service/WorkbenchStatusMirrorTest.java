package com.huawei.hisi.workbench.service;

import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.service.IssueTransitionService;
import com.huawei.hisi.service.WakeupService;
import com.huawei.hisi.workbench.config.WorkbenchSchemaInitializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 技术债待办 ⇄ 源 issue 状态镜像（2026-12-17 归一拍板）在真实 SQLite 上的行为。
 *
 * <p>重点回归：正向流（待办 IGNORED → issue done）触发 applyStatus 的债务钩子反向回写时，
 * 不得把待办自己的 IGNORED 改写成 DONE（IGNORED 与 DONE 都映射 done，逆向必须收敛到不动）。
 */
class WorkbenchStatusMirrorTest {

    private JdbcTemplate jdbc;
    private IssueRepository issueRepository;
    private IssueTransitionService transitions;
    private WorkbenchStatusMirror mirror;
    private long itemId;

    /** 打破镜像 ⇄ 流转服务的循环依赖：占位镜像先构造流转服务，再把真实镜像挂进去（Spring 里用 @Lazy 完成同一件事）。 */
    private static final class DelegatingMirror extends WorkbenchStatusMirror {
        WorkbenchStatusMirror target;

        DelegatingMirror(JdbcTemplate jdbc, IssueRepository issueRepository) {
            super(jdbc, issueRepository, null);
        }

        @Override
        public void onIssueStatusChanged(Long issueId, String issueStatus) {
            if (target != null) {
                target.onIssueStatusChanged(issueId, issueStatus);
            }
        }
    }

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        new WorkbenchSchemaInitializer(jdbc).initialize();
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS team_debt_issue_map (
                    debt_id          INTEGER PRIMARY KEY,
                    issue_id         INTEGER NOT NULL,
                    issue_identifier INTEGER NOT NULL,
                    project_path     TEXT,
                    created_at       INTEGER DEFAULT (strftime('%s','now'))
                )
                """);
        // 一条待办（NEW）与它的债务 issue（22，todo）已建立映射
        jdbc.update("INSERT INTO workbench_item (item_key, source, project_path, title, severity, status) "
                + "VALUES ('arch:rule:P:e1', 'arch_rule', 'P', '长方法', 'P1', 'NEW')");
        itemId = jdbc.queryForObject("SELECT id FROM workbench_item WHERE item_key = 'arch:rule:P:e1'", Long.class);
        jdbc.update("INSERT INTO team_debt_issue_map (debt_id, issue_id, issue_identifier) VALUES (?, 22, 2201)", itemId);

        issueRepository = mock(IssueRepository.class);
        when(issueRepository.findById(22L)).thenReturn(Optional.of(issue(22L, "debt", "todo")));
        when(issueRepository.setStatus(anyLong(), anyInt(), anyString())).thenReturn(true);
        // done 流转的依赖收齐副作用：无未解阻依赖
        when(issueRepository.findResolvedBlockersOf(anyLong())).thenReturn(List.of());

        DelegatingMirror delegating = new DelegatingMirror(jdbc, issueRepository);
        transitions = new IssueTransitionService(issueRepository, mock(WakeupService.class), delegating);
        mirror = new WorkbenchStatusMirror(jdbc, issueRepository, transitions);
        delegating.target = mirror;
    }

    private static TeamIssue issue(Long id, String type, String status) {
        return new TeamIssue(id, 1, "p1", type, "长方法", null, status, "medium",
                null, null, "alice", null, null, null, null, null, 1, 1L, 1L, List.of());
    }

    private String itemStatus() {
        return jdbc.queryForObject("SELECT status FROM workbench_item WHERE id = ?", String.class, itemId);
    }

    @Test
    @DisplayName("正向：待办 IGNORED → issue done，且待办保持 IGNORED 不被反向回写改写成 DONE")
    void ignoreWritesIssueDoneButDoesNotOverwriteItemIgnored() {
        // 生产顺序：调用方先落待办状态，再走镜像回写 issue
        jdbc.update("UPDATE workbench_item SET status = 'IGNORED' WHERE id = ?", itemId);
        mirror.onItemStatusChanged("arch:rule:P:e1", "IGNORED");

        verify(issueRepository).setStatus(22L, 1, "done");
        assertEquals("IGNORED", itemStatus(), "IGNORED 与 DONE 都映射 done，反向回写必须收敛到不动");
    }

    @Test
    @DisplayName("正向：待办 DONE → issue done；反向回写落在 DONE 上不动")
    void doneRoundTripIsStable() {
        jdbc.update("UPDATE workbench_item SET status = 'DONE' WHERE id = ?", itemId);
        mirror.onItemStatusChanged("arch:rule:P:e1", "DONE");

        verify(issueRepository).setStatus(22L, 1, "done");
        assertEquals("DONE", itemStatus());
    }

    @Test
    @DisplayName("正向：待办 RUNNING → issue in_progress（反向回写跳过，待办保持 RUNNING）")
    void runningWritesIssueInProgress() {
        jdbc.update("UPDATE workbench_item SET status = 'RUNNING' WHERE id = ?", itemId);
        mirror.onItemStatusChanged("arch:rule:P:e1", "RUNNING");

        verify(issueRepository).setStatus(22L, 1, "in_progress");
        assertEquals("RUNNING", itemStatus());
    }

    @Test
    @DisplayName("反向：外部把 issue 置 in_progress → 待办 NEW 变 RUNNING")
    void externalIssueChangeMovesItem() {
        when(issueRepository.findById(22L)).thenReturn(Optional.of(issue(22L, "debt", "in_progress")));

        mirror.onIssueStatusChanged(22L, "in_progress");

        assertEquals("RUNNING", itemStatus());
    }

    @Test
    @DisplayName("反向：issue 置 done，待办 IGNORED（与 done 同口径）保持不动")
    void externalIssueDoneKeepsIgnoredItem() {
        jdbc.update("UPDATE workbench_item SET status = 'IGNORED' WHERE id = ?", itemId);

        mirror.onIssueStatusChanged(22L, "done");

        assertEquals("IGNORED", itemStatus(), "IGNORED 与 issue done 同口径，外部关单不应把待办改成 DONE");
    }

    @Test
    @DisplayName("无映射的待办/issue 不回写也不报错")
    void noMappingIsNoOp() {
        mirror.onItemStatusChanged("no:such:item", "DONE");
        mirror.onIssueStatusChanged(999L, "done");
        assertEquals("NEW", itemStatus());
    }

    @Test
    @DisplayName("正向：待办已消失 → issue done，评论写明消失理由；待办保持 VANISHED")
    void vanishedClosesTheIssueWithTheGivenReason() {
        jdbc.update("UPDATE workbench_item SET status = 'VANISHED', close_reason = '快照里已不存在' WHERE id = ?", itemId);

        mirror.onItemStatusChanged("arch:rule:P:e1", "VANISHED", "待办已消失，自动关单：快照里已不存在。可以恢复。");

        verify(issueRepository).setStatus(22L, 1, "done");
        // 自动关单不能只留一句「状态同步为 done」：理由要原样写到 issue 上
        verify(issueRepository).addComment(22L, "runtime", "待办已消失，自动关单：快照里已不存在。可以恢复。");
        assertEquals("VANISHED", itemStatus(), "VANISHED 与 DONE 都映射 done，反向回写必须收敛到不动");
    }

    @Test
    @DisplayName("反向：外部重新打开 issue → 已消失的待办回到 NEW，并清掉平台写的消失理由")
    void externalReopenRestoresAVanishedItemAndClearsTheCloseReason() {
        jdbc.update("UPDATE workbench_item SET status = 'VANISHED', close_reason = '快照里已不存在' WHERE id = ?", itemId);
        // setUp 里 issue 是 todo：相当于有人在 Issues 页把它重新打开了

        mirror.onIssueStatusChanged(22L, "todo");

        assertEquals("NEW", itemStatus());
        assertNull(jdbc.queryForObject("SELECT close_reason FROM workbench_item WHERE id = ?", String.class, itemId));
    }
}
