package com.huawei.hisi.workbench.service;

import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.service.IssueTransitionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * 技术债待办 ⇄ 源 issue 的状态镜像（2026-12-17 用户拍板「归一，不要出现歧义和分叉点」）。
 *
 * <p>issue 只是待办的一种来源（其余还有日志报告、架构规则/AI、内网平台）。所有待办来源的状态变化
 * 都应当回写到待办状态；反过来，待办在修复流/手动操作里的状态变化也回写源 issue——
 * 同一件事在「技术债看板」和「Issues」两处永远只有一个状态。</p>
 *
 * <p>口径与 {@code DebtMigrationService.mapStatus} 完全一致：
 * NEW/FAILED→todo、RUNNING→in_progress、WAITING→in_review、DONE/IGNORED/VANISHED→done；
 * 反向：todo→NEW、in_progress→RUNNING、in_review→WAITING、done→DONE。</p>
 *
 * <p>幂等收敛（两层）：① 正向回写（待办→issue）触发 applyStatus，其债务钩子又反向回调（issue→待办）——
 * 用线程级「正向进行中」标记直接跳过，待办状态以正向写入者为准（否则 IGNORED→done 会把待办自己的
 * IGNORED 改写成 DONE）；② 外部 issue 状态变化反向回写前，待办当前状态映射回 issue 已是目标态的也跳过
 * （IGNORED / VANISHED 与 DONE 都映射 done，外部关单不应把它们改成 DONE）。</p>
 */
@Slf4j
@Service
public class WorkbenchStatusMirror {

    private final JdbcTemplate jdbc;
    private final IssueRepository issueRepository;
    private final IssueTransitionService issueTransitionService;

    /** 正向回写进行中（本线程）：applyStatus 的债务钩子反向回调时直接跳过——待办状态由正向写入者决定。 */
    private final ThreadLocal<Boolean> forwardInProgress = ThreadLocal.withInitial(() -> false);

    public WorkbenchStatusMirror(JdbcTemplate jdbc, IssueRepository issueRepository,
                                 IssueTransitionService issueTransitionService) {
        this.jdbc = jdbc;
        this.issueRepository = issueRepository;
        this.issueTransitionService = issueTransitionService;
    }

    /** 待办状态 → issue 状态（与 DebtMigrationService 同口径）。 */
    public static String itemToIssue(String itemStatus) {
        return switch (itemStatus == null ? "NEW" : itemStatus) {
            case "RUNNING" -> "in_progress";
            case "WAITING" -> "in_review";
            case "DONE", "IGNORED", "VANISHED" -> "done";
            default -> "todo"; // NEW / FAILED → 可派发
        };
    }

    /** issue 状态 → 待办状态（itemToIssue 的逆）。 */
    public static String issueToItem(String issueStatus) {
        return switch (issueStatus == null ? "todo" : issueStatus) {
            case "in_progress" -> "RUNNING";
            case "in_review" -> "WAITING";
            case "done" -> "DONE";
            default -> "NEW";
        };
    }

    /** 待办状态变化（修复流/手动操作）→ 回写源 issue（仅 debt 类型的映射 issue）。 */
    public void onItemStatusChanged(String itemKey, String newStatus) {
        onItemStatusChanged(itemKey, newStatus, null);
    }

    /**
     * 同上。{@code reason} 非空时原样作为回写评论：平台自动关单/恢复（已消失、待办不成立、再次出现）
     * 要在 issue 上说清为什么，不能只留一句「状态同步为 done」。
     */
    public void onItemStatusChanged(String itemKey, String newStatus, String reason) {
        Long issueId = issueIdByItemKey(itemKey);
        if (issueId == null) {
            return;
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !"debt".equals(found.get().type())) {
            return;
        }
        TeamIssue issue = found.get();
        String target = itemToIssue(newStatus);
        if (target.equals(issue.status())) {
            return;
        }
        forwardInProgress.set(true);
        try {
            if (issueTransitionService.applyStatus(issueId, target, "runtime", null)) {
                issueRepository.addComment(issueId, "runtime", reason != null ? reason
                        : "由技术债看板驱动：待办状态变为「" + newStatus + "」，issue 状态同步为「" + target + "」");
                log.info("[WorkbenchMirror] 待办→issue：item={} → issue={} status={}", itemKey, issueId, target);
            }
        } finally {
            forwardInProgress.remove();
        }
    }

    /** 源 issue 状态变化 → 回写待办状态（todo/in_progress/in_review/done 之外的状态不动待办）。 */
    public void onIssueStatusChanged(Long issueId, String issueStatus) {
        // 正向回写触发的反向回调：跳过（避免 IGNORED 被自己的回写改写成 DONE）
        if (forwardInProgress.get()) {
            return;
        }
        Long debtId = debtIdByIssue(issueId);
        if (debtId == null) {
            return;
        }
        String target = issueToItem(issueStatus);
        // 幂等收敛：待办当前状态映射回 issue 已是同一状态时跳过——IGNORED / VANISHED 与 DONE 都映射 done，
        // 外部关单不应把它们改写成 DONE
        List<String> current = jdbc.query(
                "SELECT status FROM workbench_item WHERE id = ? LIMIT 1",
                (rs, n) -> rs.getString("status"), debtId);
        if (!current.isEmpty() && issueStatus.equals(itemToIssue(current.get(0)))) {
            return;
        }
        // 状态是外部改的：清掉平台写入的关闭理由（已消失 / 不成立），待办不再带着旧理由
        int updated = jdbc.update(
                "UPDATE workbench_item SET status = ?, close_reason = NULL WHERE id = ? AND status <> ?",
                target, debtId, target);
        if (updated > 0) {
            log.info("[WorkbenchMirror] issue→待办：issue={} → debtId={} status={}", issueId, debtId, target);
        }
    }

    private Long issueIdByItemKey(String itemKey) {
        List<Long> rows = jdbc.query("""
                SELECT m.issue_id FROM team_debt_issue_map m
                JOIN workbench_item i ON i.id = m.debt_id
                WHERE i.item_key = ? LIMIT 1
                """, (rs, n) -> rs.getLong("issue_id"), itemKey);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Long debtIdByIssue(Long issueId) {
        List<Long> rows = jdbc.query(
                "SELECT debt_id FROM team_debt_issue_map WHERE issue_id = ? LIMIT 1",
                (rs, n) -> rs.getLong("debt_id"), issueId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
