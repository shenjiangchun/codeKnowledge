package com.huawei.hisi.repository;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.huawei.hisi.config.SqliteWriteQueue;
import com.huawei.hisi.model.TeamIssue;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * issue 仓储（v7.0 M1.3，team_issue / team_label / team_issue_label /
 * team_column_def / team_issue_property / team_issue_event）。
 */
@Repository
public class IssueRepository {

    public static final List<String> STATUSES =
            List.of("backlog", "todo", "in_progress", "in_review", "done");

    private final JdbcTemplate jdbc;
    private final SqliteWriteQueue writeQueue;

    /** 测试/工具构造：不经单写者队列。 */
    public IssueRepository(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public IssueRepository(JdbcTemplate jdbc, SqliteWriteQueue writeQueue) {
        this.jdbc = jdbc;
        this.writeQueue = writeQueue;
    }

    private <T> T write(Supplier<T> action) {
        return writeQueue != null ? writeQueue.write(action) : action.get();
    }

    private static final RowMapper<TeamIssue> ROW_MAPPER = (rs, rowNum) ->
            new TeamIssue(rs.getLong("id"), rs.getInt("identifier"), rs.getString("project_id"),
                    rs.getString("type"), rs.getString("title"), rs.getString("description"),
                    rs.getString("status"), rs.getString("priority"),
                    rs.getLong("assignee_id") == 0 ? null : rs.getLong("assignee_id"),
                    rs.getString("assignee_name"), rs.getString("reporter"),
                    rs.getString("evidence_source"), rs.getString("evidence_location"),
                    rs.getString("evidence_severity"), rs.getString("evidence_root_cause"),
                    rs.getLong("parent_id") == 0 ? null : rs.getLong("parent_id"),
                    rs.getInt("revision"), rs.getLong("created_at"), rs.getLong("updated_at"),
                    null);

    private static final String BASE_SELECT = """
            SELECT i.id, i.identifier, i.project_id, i.type, i.title, i.description,
                   i.status, i.priority, COALESCE(i.assignee_id, 0) AS assignee_id,
                   u.username AS assignee_name, i.reporter, i.evidence_source,
                   i.evidence_location, i.evidence_severity, i.evidence_root_cause,
                   COALESCE(i.parent_id, 0) AS parent_id, i.revision, i.created_at, i.updated_at
            FROM team_issue i LEFT JOIN sys_user u ON u.id = i.assignee_id
            """;

    public record ColumnDef(Long id, String projectId, String name, String type, String options, int sortOrder) {}

    public record IssueProperty(Long defId, String name, String value) {}

    public record IssueEvent(Long id, String actor, String kind, String fromValue, String toValue, Long createdAt) {}

    public TeamIssue create(String projectId, String type, String title, String description,
                            String priority, String reporter, Long assigneeId) {
        return create(projectId, type, title, description, priority, reporter, assigneeId, null);
    }

    public TeamIssue create(String projectId, String type, String title, String description,
                            String priority, String reporter, Long assigneeId, Long parentId) {
        return write(() -> {
            int identifier = nextIdentifier(projectId);
            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO team_issue (identifier, project_id, type, title, description, priority, reporter, assignee_id, parent_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setInt(1, identifier);
                ps.setString(2, projectId);
                ps.setString(3, type);
                ps.setString(4, title);
                ps.setString(5, description == null ? "" : description);
                ps.setString(6, priority == null ? "medium" : priority);
                ps.setString(7, reporter);
                if (assigneeId == null) {
                    ps.setNull(8, java.sql.Types.INTEGER);
                } else {
                    ps.setLong(8, assigneeId);
                }
                if (parentId == null) {
                    ps.setNull(9, java.sql.Types.INTEGER);
                } else {
                    ps.setLong(9, parentId);
                }
                return ps;
            }, keyHolder);
            Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
            recordEvent(id, reporter, "created", null, "todo");
            return findById(id).orElseThrow();
        });
    }

    /** 项目内序号：COALESCE(MAX)+1。并发写入的串行化由 1.10 单写者队列保证。 */
    private int nextIdentifier(String projectId) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(identifier), 0) FROM team_issue WHERE project_id = ?",
                Integer.class, projectId);
        return (max == null ? 0 : max) + 1;
    }

    public Optional<TeamIssue> findById(Long id) {
        List<TeamIssue> rows = jdbc.query(BASE_SELECT + " WHERE i.id = ?", ROW_MAPPER, id);
        return rows.stream().findFirst().map(this::withLabels);
    }

    public List<TeamIssue> listByProject(String projectId, String status) {
        return listByProject(projectId, status, null, null, null, null, null);
    }

    /**
     * 视图筛选（v7.0 M1.6）：状态/优先级/负责人/标签/来源（证据来源，技术债用）。
     * 任一条件为空即不过滤该维度。type（task/debt）由 1.7 技术债看板使用；squadId 由 M5.3 小队过滤使用。
     */
    public List<TeamIssue> listByProject(String projectId, String status, String priority,
                                         Long assigneeId, Long labelId, String source) {
        return listByProject(projectId, status, priority, assigneeId, labelId, source, null, null);
    }

    public List<TeamIssue> listByProject(String projectId, String status, String priority,
                                         Long assigneeId, Long labelId, String source, String type) {
        return listByProject(projectId, status, priority, assigneeId, labelId, source, type, null);
    }

    public List<TeamIssue> listByProject(String projectId, String status, String priority,
                                         Long assigneeId, Long labelId, String source, String type, Long squadId) {
        return listByProject(projectId, status, priority, assigneeId, labelId, source, type, squadId, null, null, 0);
    }

    /**
     * 带关键字检索的列表（v7.0 体验补全：issue 选择器 / 列表搜索框）。
     * q 非空时按「项目内序号或 id 精确命中 → 序号前缀 → 标题前缀 → 标题/描述包含」由近及远排序，
     * 其余情况仍按序号升序；assigneeId = 0 表示只看未指派；excludeId 排除自身（建依赖时选目标）；
     * limit &gt; 0 时截断（下拉只取前若干条，拼接的是已校验的 int）。
     */
    public List<TeamIssue> listByProject(String projectId, String status, String priority,
                                         Long assigneeId, Long labelId, String source, String type, Long squadId,
                                         String q, Long excludeId, int limit) {
        StringBuilder sql = new StringBuilder(BASE_SELECT).append(" WHERE i.project_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(projectId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND i.status = ?");
            args.add(status);
        }
        if (priority != null && !priority.isBlank()) {
            sql.append(" AND i.priority = ?");
            args.add(priority);
        }
        if (assigneeId != null && assigneeId == 0) {
            sql.append(" AND i.assignee_id IS NULL");
        } else if (assigneeId != null) {
            sql.append(" AND i.assignee_id = ?");
            args.add(assigneeId);
        }
        if (source != null && !source.isBlank()) {
            sql.append(" AND i.evidence_source = ?");
            args.add(source);
        }
        if (type != null && !type.isBlank()) {
            sql.append(" AND i.type = ?");
            args.add(type);
        }
        if (squadId != null) {
            sql.append(" AND i.squad_id = ?");
            args.add(squadId);
        }
        if (labelId != null) {
            sql.append(" AND i.id IN (SELECT issue_id FROM team_issue_label WHERE label_id = ?)");
            args.add(labelId);
        }
        if (excludeId != null) {
            sql.append(" AND i.id != ?");
            args.add(excludeId);
        }
        boolean hasQuery = q != null && !q.isBlank();
        Long number = null;
        if (hasQuery) {
            String needle = q.trim().toLowerCase();
            String bare = needle.startsWith("#") ? needle.substring(1) : needle;
            number = bare.matches("\\d{1,18}") ? Long.parseLong(bare) : null;
            String escaped = bare.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            sql.append(" AND (LOWER(i.title) LIKE ? ESCAPE '\\' OR LOWER(i.description) LIKE ? ESCAPE '\\'");
            args.add("%" + escaped + "%");
            args.add("%" + escaped + "%");
            if (number != null) {
                sql.append(" OR i.identifier = ? OR i.id = ? OR CAST(i.identifier AS TEXT) LIKE ?");
                args.add(number);
                args.add(number);
                args.add(number + "%");
            }
            sql.append(")");
            // 排序参数在 WHERE 参数之后绑定，先攒着最后追加
            List<Object> orderArgs = new ArrayList<>();
            sql.append(" ORDER BY CASE");
            int rank = 0;
            if (number != null) {
                sql.append(" WHEN i.identifier = ? THEN 0 WHEN i.id = ? THEN 1 WHEN CAST(i.identifier AS TEXT) LIKE ? THEN 2");
                orderArgs.add(number);
                orderArgs.add(number);
                orderArgs.add(number + "%");
                rank = 3;
            }
            sql.append(" WHEN LOWER(i.title) LIKE ? ESCAPE '\\' THEN ").append(rank)
                    .append(" ELSE ").append(rank + 1)
                    .append(" END, i.identifier DESC");
            orderArgs.add(escaped + "%");
            args.addAll(orderArgs);
        } else {
            sql.append(" ORDER BY i.identifier");
        }
        if (limit > 0) {
            sql.append(" LIMIT ").append(limit);
        }
        List<TeamIssue> rows = jdbc.query(sql.toString(), ROW_MAPPER, args.toArray());
        return rows.stream().map(this::withLabels).toList();
    }

    /** 技术债迁移（v7.0 M1.7）：证据字段 + 状态一次性回填。 */
    public void updateDebtFields(Long issueId, String source, String location, String severity,
                                 String rootCause, String status) {
        jdbc.update("""
                UPDATE team_issue
                SET evidence_source = ?, evidence_location = ?, evidence_severity = ?,
                    evidence_root_cause = ?, status = ?, updated_at = strftime('%s','now')
                WHERE id = ?
                """, source, location, severity, rootCause, status, issueId);
    }

    /** 技术债全局列表（v7.0 M1.7）：跨项目 type='debt'，按状态/来源/严重度/项目过滤。 */
    public List<TeamIssue> listDebt(String status, String source, String severity, String projectId) {
        StringBuilder sql = new StringBuilder(BASE_SELECT).append(" WHERE i.type = 'debt'");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append(" AND i.status = ?");
            args.add(status);
        }
        if (source != null && !source.isBlank()) {
            sql.append(" AND i.evidence_source = ?");
            args.add(source);
        }
        if (severity != null && !severity.isBlank()) {
            sql.append(" AND i.evidence_severity = ?");
            args.add(severity);
        }
        if (projectId != null && !projectId.isBlank()) {
            sql.append(" AND i.project_id = ?");
            args.add(projectId);
        }
        sql.append(" ORDER BY i.project_id, i.identifier");
        List<TeamIssue> rows = jdbc.query(sql.toString(), ROW_MAPPER, args.toArray());
        return rows.stream().map(this::withLabels).toList();
    }

    /** 编辑核心字段（revision 防覆盖）：revision 不符返回 false。 */
    public boolean updateCore(Long id, int expectedRevision, String title, String description, String priority) {
        int rows = jdbc.update("""
                UPDATE team_issue
                SET title = ?, description = ?, priority = ?, revision = revision + 1, updated_at = strftime('%s','now')
                WHERE id = ? AND revision = ?
                """, title, description, priority, id, expectedRevision);
        return rows > 0;
    }

    /** 按项目内序号定位 issue（v7.0 M2.6：webhook MR 标题 #N 联动）。 */
    public Optional<TeamIssue> findByProjectAndIdentifier(String projectId, int identifier) {
        return jdbc.query(BASE_SELECT + " WHERE i.project_id = ? AND i.identifier = ?",
                ROW_MAPPER, projectId, identifier).stream().findFirst();
    }

    public boolean setStatus(Long id, int expectedRevision, String status) {
        int rows = jdbc.update("""
                UPDATE team_issue
                SET status = ?, revision = revision + 1, updated_at = strftime('%s','now')
                WHERE id = ? AND revision = ?
                """, status, id, expectedRevision);
        return rows > 0;
    }

    public boolean setAssignee(Long id, String actor, Long assigneeId) {
        int rows = jdbc.update("""
                UPDATE team_issue
                SET assignee_id = ?, revision = revision + 1, updated_at = strftime('%s','now')
                WHERE id = ?
                """, assigneeId, id);
        return rows > 0;
    }

    public boolean setPriority(Long id, String actor, String priority) {
        int rows = jdbc.update("""
                UPDATE team_issue
                SET priority = ?, revision = revision + 1, updated_at = strftime('%s','now')
                WHERE id = ?
                """, priority, id);
        return rows > 0;
    }

    // ──────────────────────────── 标签 ────────────────────────────

    public record Label(Long id, String projectId, String name, String color) {}

    public List<Label> listLabels(String projectId) {
        return jdbc.query("SELECT id, project_id, name, color FROM team_label WHERE project_id = ? ORDER BY id",
                (rs, n) -> new Label(rs.getLong("id"), rs.getString("project_id"),
                        rs.getString("name"), rs.getString("color")),
                projectId);
    }

    public Label createLabel(String projectId, String name, String color) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO team_label (project_id, name, color) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, projectId);
            ps.setString(2, name);
            ps.setString(3, color == null || color.isBlank() ? "#909399" : color);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return jdbc.query("SELECT id, project_id, name, color FROM team_label WHERE id = ?",
                (rs, n) -> new Label(rs.getLong("id"), rs.getString("project_id"),
                        rs.getString("name"), rs.getString("color")),
                id).get(0);
    }

    public void setIssueLabels(Long issueId, List<Long> labelIds) {
        jdbc.update("DELETE FROM team_issue_label WHERE issue_id = ?", issueId);
        for (Long labelId : labelIds) {
            jdbc.update("INSERT OR IGNORE INTO team_issue_label (issue_id, label_id) VALUES (?, ?)", issueId, labelId);
        }
    }

    private TeamIssue withLabels(TeamIssue issue) {
        List<String> labels = jdbc.query("""
                SELECT l.name FROM team_issue_label il JOIN team_label l ON l.id = il.label_id
                WHERE il.issue_id = ? ORDER BY l.name
                """, (rs, n) -> rs.getString("name"), issue.id());
        return new TeamIssue(issue.id(), issue.identifier(), issue.projectId(), issue.type(),
                issue.title(), issue.description(), issue.status(), issue.priority(),
                issue.assigneeId(), issue.assigneeName(), issue.reporter(),
                issue.evidenceSource(), issue.evidenceLocation(), issue.evidenceSeverity(),
                issue.evidenceRootCause(), issue.parentId(), issue.revision(),
                issue.createdAt(), issue.updatedAt(), labels);
    }

    // ──────────────────────────── 列定义（项目自定义列 schema） ────────────────────────────

    public List<ColumnDef> listColumnDefs(String projectId) {
        return jdbc.query("""
                SELECT id, project_id, name, type, options, sort_order FROM team_column_def
                WHERE project_id = ? ORDER BY sort_order, id
                """, (rs, n) -> new ColumnDef(rs.getLong("id"), rs.getString("project_id"),
                rs.getString("name"), rs.getString("type"), rs.getString("options"), rs.getInt("sort_order")),
                projectId);
    }

    public ColumnDef createColumnDef(String projectId, String name, String type, String options, int sortOrder) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_column_def (project_id, name, type, options, sort_order)
                    VALUES (?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, projectId);
            ps.setString(2, name);
            ps.setString(3, type);
            ps.setString(4, options == null ? "[]" : options);
            ps.setInt(5, sortOrder);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return jdbc.query("SELECT id, project_id, name, type, options, sort_order FROM team_column_def WHERE id = ?",
                (rs, n) -> new ColumnDef(rs.getLong("id"), rs.getString("project_id"),
                        rs.getString("name"), rs.getString("type"), rs.getString("options"), rs.getInt("sort_order")),
                id).get(0);
    }

    public boolean deleteColumnDef(Long defId, String projectId) {
        jdbc.update("DELETE FROM team_issue_property WHERE def_id = ?", defId);
        int rows = jdbc.update("DELETE FROM team_column_def WHERE id = ? AND project_id = ?", defId, projectId);
        return rows > 0;
    }

    // ──────────────────────────── 自定义属性 ────────────────────────────

    public void upsertProperty(Long issueId, Long defId, String value) {
        jdbc.update("""
                INSERT INTO team_issue_property (issue_id, def_id, value) VALUES (?, ?, ?)
                ON CONFLICT(issue_id, def_id) DO UPDATE SET value = excluded.value
                """, issueId, defId, value);
    }

    public List<IssueProperty> listProperties(Long issueId) {
        return jdbc.query("""
                SELECT p.def_id, d.name, p.value
                FROM team_issue_property p JOIN team_column_def d ON d.id = p.def_id
                WHERE p.issue_id = ? ORDER BY d.sort_order
                """, (rs, n) -> new IssueProperty(rs.getLong("def_id"), rs.getString("name"), rs.getString("value")),
                issueId);
    }

    // ──────────────────────────── 时间线 ────────────────────────────

    public void recordEvent(Long issueId, String actor, String kind, String fromValue, String toValue) {
        jdbc.update("""
                INSERT INTO team_issue_event (issue_id, actor, kind, from_value, to_value)
                VALUES (?, ?, ?, ?, ?)
                """, issueId, actor, kind, fromValue, toValue);
    }

    public List<IssueEvent> listEvents(Long issueId) {
        return jdbc.query("""
                SELECT id, actor, kind, from_value, to_value, created_at FROM team_issue_event
                WHERE issue_id = ? ORDER BY id
                """, (rs, n) -> new IssueEvent(rs.getLong("id"), rs.getString("actor"), rs.getString("kind"),
                rs.getString("from_value"), rs.getString("to_value"), rs.getLong("created_at")),
                issueId);
    }

    // ──────────────────────────── 子任务与依赖（v7.0 M1.4） ────────────────────────────

    /** toIdentifier = 目标 issue 在项目内的序号（页面按 #序号 展示，与列表一致；v7.0 体验补全）。 */
    public record Relation(Long id, Long fromId, Long toId, String kind,
                           String toTitle, String toStatus, Long createdAt, int toIdentifier) {}

    public void addRelation(Long fromId, Long toId, String kind) {
        jdbc.update("""
                INSERT OR IGNORE INTO team_issue_relation (from_id, to_id, kind) VALUES (?, ?, ?)
                """, fromId, toId, kind);
    }

    public boolean removeRelation(Long relationId) {
        int rows = jdbc.update("DELETE FROM team_issue_relation WHERE id = ?", relationId);
        return rows > 0;
    }

    public List<Relation> listRelations(Long fromId) {
        return jdbc.query("""
                SELECT r.id, r.from_id, r.to_id, r.kind, i.title, i.status, r.created_at, i.identifier
                FROM team_issue_relation r JOIN team_issue i ON i.id = r.to_id
                WHERE r.from_id = ? ORDER BY r.id
                """, (rs, n) -> new Relation(rs.getLong("id"), rs.getLong("from_id"), rs.getLong("to_id"),
                rs.getString("kind"), rs.getString("title"), rs.getString("status"), rs.getLong("created_at"),
                rs.getInt("identifier")),
                fromId);
    }

    /** 子任务列表（parent_id 指向父 issue）。 */
    public List<TeamIssue> listChildren(Long parentId) {
        List<TeamIssue> rows = jdbc.query(BASE_SELECT + " WHERE i.parent_id = ? ORDER BY i.identifier", ROW_MAPPER, parentId);
        return rows.stream().map(this::withLabels).toList();
    }

    /** 被 issueId 阻塞的 from 方：其全部 blocked_by 目标是否都已 done。 */
    public List<TeamIssue> findResolvedBlockersOf(Long issueId) {
        return jdbc.query("""
                SELECT DISTINCT i.id FROM team_issue_relation r JOIN team_issue i ON i.id = r.from_id
                WHERE r.kind = 'blocked_by' AND r.to_id = ?
                  AND i.status <> 'done'
                  AND NOT EXISTS (
                      SELECT 1 FROM team_issue_relation r2 JOIN team_issue t ON t.id = r2.to_id
                      WHERE r2.from_id = r.from_id AND r2.kind = 'blocked_by' AND t.status <> 'done'
                  )
                """, (rs, n) -> rs.getLong("id"), issueId)
                .stream().map(this::findById).filter(java.util.Optional::isPresent)
                .map(java.util.Optional::get).toList();
    }

    /** 指定 issue 是否存在未解阻的 blocked_by 依赖。 */
    public boolean hasOpenBlockers(Long issueId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM team_issue_relation r JOIN team_issue t ON t.id = r.to_id
                WHERE r.from_id = ? AND r.kind = 'blocked_by' AND t.status <> 'done'
                """, Integer.class, issueId);
        return count != null && count > 0;
    }

    /** 是否已存在某类事件（幂等守卫：依赖收齐事件只发一次）。 */
    public boolean hasEvent(Long issueId, String kind) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM team_issue_event WHERE issue_id = ? AND kind = ?",
                Integer.class, issueId, kind);
        return count != null && count > 0;
    }

    // ──────────────────────────── 评论与附件（v7.0 M1.5） ────────────────────────────

    /**
     * {@code wakeupHint} 只在「发表评论」的返回里带：@ 了团队智能体却没有规则会唤醒它时的提示
     * （agentId / agentName / dispatchable）。列表与落库都不涉及，所以为空时不输出。
     */
    public record Comment(Long id, Long issueId, String author, String body,
                          Integer revision, Long editedAt, Long createdAt,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> wakeupHint) {

        public Comment(Long id, Long issueId, String author, String body, Integer revision, Long editedAt, Long createdAt) {
            this(id, issueId, author, body, revision, editedAt, createdAt, null);
        }

        public Comment withWakeupHint(Map<String, Object> hint) {
            return new Comment(id, issueId, author, body, revision, editedAt, createdAt, hint);
        }
    }

    public record Attachment(Long id, Long issueId, Long commentId, String name, Long size,
                             String mime, String uploader, Long createdAt) {}

    public Comment addComment(Long issueId, String author, String body) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO team_issue_comment (issue_id, author, body) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, issueId);
            ps.setString(2, author);
            ps.setString(3, body);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        recordEvent(issueId, author, "commented", null, null);
        return jdbc.query("""
                SELECT id, issue_id, author, body, revision, edited_at, created_at
                FROM team_issue_comment WHERE id = ?
                """, COMMENT_MAPPER, id).get(0);
    }

    /** 编辑评论（revision 防覆盖）：revision 不符返回 false。 */
    public boolean updateComment(Long commentId, int expectedRevision, String body) {
        int rows = jdbc.update("""
                UPDATE team_issue_comment
                SET body = ?, revision = revision + 1, edited_at = strftime('%s','now')
                WHERE id = ? AND revision = ?
                """, body, commentId, expectedRevision);
        return rows > 0;
    }

    public boolean deleteComment(Long commentId) {
        int rows = jdbc.update("DELETE FROM team_issue_comment WHERE id = ?", commentId);
        return rows > 0;
    }

    public List<Comment> listComments(Long issueId) {
        return jdbc.query("""
                SELECT id, issue_id, author, body, revision, edited_at, created_at
                FROM team_issue_comment WHERE issue_id = ? ORDER BY id
                """, COMMENT_MAPPER, issueId);
    }

    public Optional<Comment> findComment(Long commentId) {
        List<Comment> rows = jdbc.query("""
                SELECT id, issue_id, author, body, revision, edited_at, created_at
                FROM team_issue_comment WHERE id = ?
                """, COMMENT_MAPPER, commentId);
        return rows.stream().findFirst();
    }

    private static final RowMapper<Comment> COMMENT_MAPPER = (rs, rowNum) ->
            new Comment(rs.getLong("id"), rs.getLong("issue_id"), rs.getString("author"),
                    rs.getString("body"), rs.getInt("revision"),
                    rs.getLong("edited_at") == 0 ? null : rs.getLong("edited_at"),
                    rs.getLong("created_at"));

    public Attachment addAttachment(Long issueId, Long commentId, String name, long size,
                                    String path, String mime, String uploader) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_issue_attachment (issue_id, comment_id, name, size, path, mime, uploader)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, issueId);
            if (commentId == null) {
                ps.setNull(2, java.sql.Types.INTEGER);
            } else {
                ps.setLong(2, commentId);
            }
            ps.setString(3, name);
            ps.setLong(4, size);
            ps.setString(5, path);
            ps.setString(6, mime);
            ps.setString(7, uploader);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return jdbc.query("""
                SELECT id, issue_id, comment_id, name, size, mime, uploader, created_at
                FROM team_issue_attachment WHERE id = ?
                """, ATTACHMENT_MAPPER, id).get(0);
    }

    public List<Attachment> listAttachments(Long issueId) {
        return jdbc.query("""
                SELECT id, issue_id, comment_id, name, size, mime, uploader, created_at
                FROM team_issue_attachment WHERE issue_id = ? ORDER BY id
                """, ATTACHMENT_MAPPER, issueId);
    }

    public Optional<Attachment> findAttachment(Long attachmentId) {
        List<Attachment> rows = jdbc.query("""
                SELECT id, issue_id, comment_id, name, size, mime, uploader, created_at
                FROM team_issue_attachment WHERE id = ?
                """, ATTACHMENT_MAPPER, attachmentId);
        return rows.stream().findFirst();
    }

    public boolean deleteAttachment(Long attachmentId) {
        int rows = jdbc.update("DELETE FROM team_issue_attachment WHERE id = ?", attachmentId);
        return rows > 0;
    }

    public String findAttachmentPath(Long attachmentId) {
        List<String> rows = jdbc.query("SELECT path FROM team_issue_attachment WHERE id = ?",
                (rs, n) -> rs.getString("path"), attachmentId);
        return rows.stream().findFirst().orElse(null);
    }

    private static final RowMapper<Attachment> ATTACHMENT_MAPPER = (rs, rowNum) ->
            new Attachment(rs.getLong("id"), rs.getLong("issue_id"),
                    rs.getLong("comment_id") == 0 ? null : rs.getLong("comment_id"),
                    rs.getString("name"), rs.getLong("size"), rs.getString("mime"),
                    rs.getString("uploader"), rs.getLong("created_at"));
}
