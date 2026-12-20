package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.workbench.event.WorkbenchItemsSyncedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 技术债迁移（v7.0 M1.7）：启动时把历史 workbench_item 全量映射为 issue（幂等）。
 * - 旧五态映射：NEW→todo、RUNNING→in_progress、WAITING→in_review、FAILED→todo、
 *   DONE→done、IGNORED→done（清零口径与现有概览一致：仅 DONE/IGNORED 算清零）
 * - source → evidence_source、location → evidence_location、severity → evidence_severity、
 *   why → evidence_root_cause（根因摘要）、suggestion → description
 * - 项目归属：按 canonical_root 找注册表项目，找不到则新建（PRIVATE）
 * - team_debt_issue_map 记录对应关系；旧表一律不删不改
 *
 * <p>启动之外，每轮待办汇总落库后也会补映射新增条目（见 onWorkbenchItemsSynced），
 * 技术债看板不必等下一次重启才更新。
 */
@Slf4j
@Component
public class DebtMigrationService implements ApplicationRunner {

    private final JdbcTemplate jdbc;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final NotificationService notificationService;

    public DebtMigrationService(JdbcTemplate jdbc, IssueRepository issueRepository,
                                ProjectRepository projectRepository, NotificationService notificationService) {
        this.jdbc = jdbc;
        this.issueRepository = issueRepository;
        this.projectRepository = projectRepository;
        this.notificationService = notificationService;
    }

    @Override
    public void run(ApplicationArguments args) {
        int migrated = migrate();
        if (migrated > 0) {
            log.info("[DebtMigration] 技术债迁移完成，新增 {} 条映射", migrated);
        }
    }

    /** 待办汇总落库后补映射：新增条目随即进入技术债看板，不必等下一次重启。 */
    @EventListener
    public void onWorkbenchItemsSynced(WorkbenchItemsSyncedEvent event) {
        int migrated = migrate();
        if (migrated > 0) {
            log.info("[DebtMigration] 汇总后新增 {} 条技术债映射（本轮新增待办 {} 条）", migrated, event.created());
        }
    }

    private record DebtRow(Long id, String itemKey, String source, String projectPath, String title,
                           String location, String severity, String status, String why, String suggestion) {}

    // 启动线程与汇总线程（定时/手动）都会进来：串行化，避免同一条待办被映射成两个 issue
    public synchronized int migrate() {
        Integer tableCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='workbench_item'", Integer.class);
        if (tableCount == null || tableCount == 0) {
            return 0;
        }
        List<DebtRow> rows = jdbc.query("""
                SELECT id, item_key, source, project_path, title, location, severity, status, why, suggestion
                FROM workbench_item ORDER BY id
                """, (rs, n) -> new DebtRow(rs.getLong("id"), rs.getString("item_key"), rs.getString("source"),
                rs.getString("project_path"), rs.getString("title"), rs.getString("location"),
                rs.getString("severity"), rs.getString("status"), rs.getString("why"),
                rs.getString("suggestion")));
        int migrated = 0;
        for (DebtRow row : rows) {
            if (isMapped(row.id())) {
                continue;
            }
            try {
                migrateRow(row);
                migrated++;
            } catch (Exception e) {
                log.error("[DebtMigration] 迁移失败 debt_id={} item_key={}", row.id(), row.itemKey(), e);
            }
        }
        return migrated;
    }

    private void migrateRow(DebtRow row) {
        String projectId = findOrCreateProject(row.projectPath());
        TeamIssue issue = issueRepository.create(projectId, "debt", row.title(),
                row.suggestion() == null ? "" : row.suggestion(),
                severityToPriority(row.severity()), "migration", null);
        issueRepository.updateDebtFields(issue.id(), row.source(), row.location(), row.severity(),
                row.why(), mapStatus(row.status()));
        issueRepository.recordEvent(issue.id(), "migration", "debt_migrated", row.status(), mapStatus(row.status()));
        jdbc.update("""
                INSERT INTO team_debt_issue_map (debt_id, issue_id, issue_identifier, project_path)
                VALUES (?, ?, ?, ?)
                """, row.id(), issue.id(), issue.identifier(), row.projectPath());
        // v7.0 M1.8：历史 FAILED（修复运行失败）→ 通知裁决者重新派发
        if ("FAILED".equals(row.status())) {
            notificationService.notifyDecisionMakers(projectId, NotificationService.TYPE_RUN_FAILED,
                    issue.id(), null, "技术债「" + row.title() + "」历史修复失败，待重新派发");
        }
    }

    private boolean isMapped(Long debtId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM team_debt_issue_map WHERE debt_id = ?", Integer.class, debtId);
        return count != null && count > 0;
    }

    /** 旧五态 → 新五态（v7.0 M1.7，见类注释）。 */
    private String mapStatus(String oldStatus) {
        return switch (oldStatus == null ? "NEW" : oldStatus) {
            case "RUNNING" -> "in_progress";
            case "WAITING" -> "in_review";
            case "DONE", "IGNORED", "VANISHED" -> "done";
            default -> "todo"; // NEW / FAILED → 可派发
        };
    }

    private String severityToPriority(String severity) {
        return switch (severity == null ? "P2" : severity) {
            case "P0" -> "urgent";
            case "P1" -> "high";
            default -> "medium";
        };
    }

    /** 按 canonical_root 匹配注册表项目；找不到则建一个 PRIVATE 项目承接。 */
    private String findOrCreateProject(String projectPath) {
        String canonical = projectPath == null ? "" : projectPath;
        Optional<Project> found = projectRepository.findAll().stream()
                .filter(p -> canonical.equals(p.canonicalRoot()))
                .findFirst();
        if (found.isPresent()) {
            return found.get().id();
        }
        Path path = Paths.get(canonical);
        String name = path.getFileName() == null ? "历史项目" : path.getFileName().toString();
        String id = UUID.randomUUID().toString();
        projectRepository.insert(new Project(id, name.isEmpty() ? "历史项目" : name, null, canonical,
                "master", "migration", null, null, ProjectRepository.VISIBILITY_PRIVATE));
        log.info("[DebtMigration] 为路径 {} 新建注册表项目 {}", canonical, id);
        return id;
    }
}
