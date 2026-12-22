package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.AttachmentService;
import com.huawei.hisi.service.IssueTransitionService;
import com.huawei.hisi.service.NotificationService;
import com.huawei.hisi.service.ProjectAccessService;
import com.huawei.hisi.service.WakeupService;
import com.huawei.hisi.runtime.RuntimeGateService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * issue 核心（v7.0 M1.3）：五态 + 优先级/标签/自定义属性/列定义 + 状态时间线。
 *
 * <p>权限（design §5）：issue 读写 = 项目 APPROVED 成员（常规编辑/状态流转限「自己负责」的 issue）；
 * 跨列流转/指派/标签/优先级/列定义 = ADMIN 或项目 LEAD。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/team/projects/{projectId}/issues")
@RequiredArgsConstructor
public class IssueController {

    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ProjectAccessService accessService;
    private final AttachmentService attachmentService;
    private final NotificationService notificationService;
    private final WakeupService wakeupService;
    private final IssueTransitionService issueTransitionService;
    private final RuntimeGateService runtimeGateService;
    private final com.huawei.hisi.service.TeamProjectRepositoryService teamProjectRepositoryService;

    /** 项目可见性裁决：非成员访问私有项目一律 404/403，不泄露存在性。 */
    private ApiResponse<Void> gate(HttpServletRequest request, String projectId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        ProjectAccessService.Grant grant = accessService.authorizeRead(
                new ProjectAccessService.Caller(ctx == null ? null : ctx.username(),
                        ctx != null && ctx.isAdmin()),
                projectId);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            return ApiResponse.<Void>builder().code(404).message("项目不存在").build();
        }
        if (grant.decision() == ProjectAccessService.Decision.FORBIDDEN) {
            return ApiResponse.<Void>builder().code(403).message("无权访问该项目").build();
        }
        return null;
    }

    private Long userIdOf(SecurityContext ctx) {
        if (ctx == null) {
            return null;
        }
        return userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
    }

    /** 项目成员身份（APPROVED 才算；拍板 2026-12-18：管理员视同成员——标准权限模型）。 */
    private Optional<ProjectMember> membershipOf(String projectId, Long userId, boolean admin) {
        if (admin) {
            return Optional.of(new ProjectMember(0L, projectId, userId, null, "LEAD", ProjectRepository.STATUS_APPROVED, 0L));
        }
        if (userId == null) {
            return Optional.empty();
        }
        return projectRepository.findMember(projectId, userId)
                .filter(m -> ProjectRepository.STATUS_APPROVED.equals(m.status()));
    }

    private boolean isLeadOrAdmin(HttpServletRequest request, String projectId, SecurityContext ctx, Long userId) {
        if (ctx != null && ctx.isAdmin()) {
            return true;
        }
        if (userId == null) {
            return false;
        }
        return projectRepository.isLead(projectId, userId);
    }

    /** 「自己负责」= 指派给我，或未指派时由创建者负责（v7.0 M1.3）。 */
    private boolean owns(TeamIssue issue, SecurityContext ctx, Long userId) {
        if (issue.assigneeId() != null && issue.assigneeId().equals(userId)) {
            return true;
        }
        return issue.assigneeId() == null && ctx != null
                && ctx.username() != null && ctx.username().equals(issue.reporter());
    }

    @GetMapping
    public ApiResponse<List<TeamIssue>> list(HttpServletRequest request, @PathVariable String projectId,
                                             @RequestParam(required = false) String status,
                                             @RequestParam(required = false) String priority,
                                             @RequestParam(required = false) Long assigneeId,
                                             @RequestParam(required = false) Long labelId,
                                             @RequestParam(required = false) String source,
                                             @RequestParam(required = false) String q,
                                             @RequestParam(required = false) Long excludeId,
                                             @RequestParam(required = false) Integer limit) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<TeamIssue>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        // assigneeId = 0 → 只看未指派；q 关键字（序号/标题/描述）；excludeId 排除自身；limit 截断（选择器下拉用，v7.0 体验补全）
        return ApiResponse.success(issueRepository.listByProject(projectId, status, priority, assigneeId,
                labelId, source, null, null, q, excludeId,
                limit == null || limit < 1 ? 0 : Math.min(limit, 200)));
    }

    @PostMapping
    public ApiResponse<TeamIssue> create(HttpServletRequest request, @PathVariable String projectId,
                                         @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (membershipOf(projectId, userId, ctx != null && ctx.isAdmin()).isEmpty()) {
            return ApiResponse.<TeamIssue>builder().code(403).message("仅项目成员可创建 issue").build();
        }
        String title = str(body.get("title"));
        if (title == null || title.isBlank()) {
            return ApiResponse.<TeamIssue>builder().code(400).message("标题不能为空").build();
        }
        String priority = str(body.get("priority"));
        if (priority != null && !List.of("low", "medium", "high", "urgent").contains(priority)) {
            return ApiResponse.<TeamIssue>builder().code(400).message("priority 只允许 low/medium/high/urgent").build();
        }
        Long assigneeId = toLong(body.get("assigneeId"));
        // 建单可以直接指定负责人（最终轮 #20：以前界面上只有负责人 / 管理员能填）；人和指派接口一样要真实存在
        if (assigneeId != null && !userRepository.existsById(assigneeId)) {
            return ApiResponse.<TeamIssue>builder().code(400).message("负责人不存在").build();
        }
        Long parentId = toLong(body.get("parentId"));
        if (parentId != null) {
            Optional<TeamIssue> parent = issueRepository.findById(parentId);
            if (parent.isEmpty() || !projectId.equals(parent.get().projectId())) {
                return ApiResponse.<TeamIssue>builder().code(400).message("父 issue 不存在或不属于该项目").build();
            }
        }
        TeamIssue issue = issueRepository.create(projectId, "task", title.trim(),
                str(body.get("description")), priority == null ? "medium" : priority,
                ctx.username(), assigneeId, parentId);
        // 建单时在描述里 @ 了人也要通知（之前只有评论里的 @ 才通知）
        if (issue != null) {
            notifyMentions(projectId, issue.id(), ctx.username(), issue.description(), "issue 描述", null);
        }
        return ApiResponse.success(issue);
    }

    @GetMapping("/{issueId}")
    public ApiResponse<Map<String, Object>> detail(HttpServletRequest request, @PathVariable String projectId,
                                                   @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Map<String, Object>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> issue = issueRepository.findById(issueId);
        if (issue.isEmpty() || !projectId.equals(issue.get().projectId())) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("issue 不存在").build();
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("issue", issue.get());
        detail.put("properties", issueRepository.listProperties(issueId));
        detail.put("events", issueRepository.listEvents(issueId));
        // 最终轮 #10：当前登录的人在这个 issue 上能改什么、不能改的原因——页面上据此把下拉置灰并说明，而不是点了没反应
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        boolean privileged = isLeadOrAdmin(request, projectId, ctx, userId);
        boolean own = owns(issue.get(), ctx, userId);
        Map<String, Object> permissions = new LinkedHashMap<>();
        permissions.put("status", privileged || own);
        permissions.put("priority", privileged);
        permissions.put("assignee", privileged);
        permissions.put("review", canReview(issue.get(), request, projectId, ctx, userId)
                && "in_review".equals(issue.get().status()));
        permissions.put("statusLockedReason", privileged || own ? "" : "仅自己负责的 issue 可流转状态（负责人/管理员不限）");
        permissions.put("priorityLockedReason", privileged ? "" : "优先级仅负责人/管理员可改");
        detail.put("permissions", permissions);
        return ApiResponse.success(detail);
    }

    /**
     * 评审（最终轮 #10，2026-12-20）：交付之后 issue 停在「待验收」，评审人要有明确的「通过 / 驳回」，
     * 而不是自己去状态下拉里挑。通过 → 完成；驳回（必须写原因）→ 回到进行中，原因留在评论里。
     * 谁能评：提单人、负责人（未指派时即提单人）、项目负责人、管理员。
     */
    @PostMapping("/{issueId}/review")
    public ApiResponse<TeamIssue> review(HttpServletRequest request, @PathVariable String projectId,
                                         @PathVariable Long issueId, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        String action = str(body.get("action"));
        if (!"approve".equals(action) && !"reject".equals(action)) {
            return ApiResponse.<TeamIssue>builder().code(400).message("action 只允许 approve / reject").build();
        }
        String comment = str(body.get("comment"));
        boolean approve = "approve".equals(action);
        if (!approve && (comment == null || comment.isBlank())) {
            return ApiResponse.<TeamIssue>builder().code(400).message("驳回请写明原因，处理的人才能照着改").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        TeamIssue issue = found.get();
        if (!canReview(issue, request, projectId, ctx, userId)) {
            return ApiResponse.<TeamIssue>builder().code(403).message("只有提单人、负责人或项目负责人可以评审").build();
        }
        if (!"in_review".equals(issue.status())) {
            return ApiResponse.<TeamIssue>builder().code(409)
                    .message("只有待验收的 issue 可以评审（当前状态：" + issue.status() + "）").build();
        }
        String author = ctx == null ? null : ctx.username();
        // 副作用（时间线 / 依赖收齐 / 唤醒钩子）与手动流转走同一条路
        if (!issueTransitionService.applyStatus(issueId, approve ? "done" : "in_progress", author, null)) {
            return ApiResponse.<TeamIssue>builder().code(409).message("内容已被他人修改，请刷新后重试").build();
        }
        String note = comment == null || comment.isBlank()
                ? (approve ? "评审通过" : "评审驳回")
                : (approve ? "评审通过：" : "评审驳回：") + comment.trim();
        issueRepository.addComment(issueId, author, note);
        return ApiResponse.success(issueRepository.findById(issueId).orElse(issue));
    }

    /** 能不能评审：提单人、负责人（或未指派时的提单人）、项目负责人、管理员。 */
    private boolean canReview(TeamIssue issue, HttpServletRequest request, String projectId, SecurityContext ctx,
                              Long userId) {
        return isLeadOrAdmin(request, projectId, ctx, userId) || owns(issue, ctx, userId)
                || (ctx != null && ctx.username() != null && ctx.username().equals(issue.reporter()));
    }

    /** 常规编辑（标题/描述/优先级仅负责人或管理员可改优先级；revision 防覆盖）。 */
    @PutMapping("/{issueId}")
    public ApiResponse<TeamIssue> update(HttpServletRequest request, @PathVariable String projectId,
                                         @PathVariable Long issueId, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        TeamIssue issue = found.get();
        boolean privileged = isLeadOrAdmin(request, projectId, ctx, userId);
        if (!privileged && !owns(issue, ctx, userId)) {
            return ApiResponse.<TeamIssue>builder().code(403).message("仅自己负责的 issue 可编辑（负责人/管理员不限）").build();
        }
        int revision = body.get("revision") == null ? issue.revision()
                : Math.toIntExact(toLong(body.get("revision")));
        String priority = str(body.get("priority"));
        if (priority != null && !privileged) {
            return ApiResponse.<TeamIssue>builder().code(403).message("优先级仅负责人/管理员可改").build();
        }
        boolean ok = issueRepository.updateCore(issueId, revision,
                str(body.get("title")) == null ? issue.title() : str(body.get("title")).trim(),
                str(body.get("description")) == null ? issue.description() : str(body.get("description")),
                priority == null ? issue.priority() : priority);
        if (!ok) {
            return ApiResponse.<TeamIssue>builder().code(409).message("内容已被他人修改，请刷新后重试").build();
        }
        // 描述里新 @ 到的人也通知（原来就有的不重复通知）
        notifyMentions(projectId, issueId, ctx == null ? null : ctx.username(), str(body.get("description")),
                "issue 描述", issue.description());
        return ApiResponse.success(issueRepository.findById(issueId).orElse(issue));
    }

    /** 状态常规流转：成员限自己负责的 issue；负责人/管理员不限。 */
    @PutMapping("/{issueId}/status")
    public ApiResponse<TeamIssue> changeStatus(HttpServletRequest request, @PathVariable String projectId,
                                               @PathVariable Long issueId, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        String status = str(body.get("status"));
        if (status == null || !IssueRepository.STATUSES.contains(status)) {
            return ApiResponse.<TeamIssue>builder().code(400).message("status 只允许 " + IssueRepository.STATUSES).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        TeamIssue issue = found.get();
        boolean privileged = isLeadOrAdmin(request, projectId, ctx, userId);
        if (!privileged && !owns(issue, ctx, userId)) {
            return ApiResponse.<TeamIssue>builder().code(403).message("仅自己负责的 issue 可流转状态").build();
        }
        // v7.0 M2.8：流转副作用（时间线/依赖收齐/唤醒钩子）统一走 IssueTransitionService
        boolean ok = issueTransitionService.applyStatus(issueId, status,
                ctx == null ? null : ctx.username(),
                body.get("revision") == null ? null : Math.toIntExact(toLong(body.get("revision"))));
        if (!ok) {
            return ApiResponse.<TeamIssue>builder().code(409).message("内容已被他人修改，请刷新后重试").build();
        }
        // v7.0 M1.8：技术债进入 in_review（待确认/待决策）→ 通知项目负责人与管理员
        if ("in_review".equals(status) && "debt".equals(issue.type())) {
            notificationService.notifyDecisionMakers(projectId, NotificationService.TYPE_DECISION_PENDING,
                    issueId, null, "技术债「" + issue.title() + "」等待确认/决策");
        }
        return ApiResponse.success(issueRepository.findById(issueId).orElse(issue));
    }

    /**
     * 依赖收齐事件已随状态流转副作用移到 {@link IssueTransitionService}（v7.0 M2.8），
     * 供 agent 工具路径共用同一语义。
     */

    /** 指派（负责人/管理员）。 */
    @PutMapping("/{issueId}/assignee")
    public ApiResponse<TeamIssue> assign(HttpServletRequest request, @PathVariable String projectId,
                                         @PathVariable Long issueId, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<TeamIssue>builder().code(403).message("指派仅负责人/管理员可操作").build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        Long assigneeId = toLong(body.get("assigneeId"));
        if (assigneeId != null && !userRepository.existsById(assigneeId)) {
            return ApiResponse.<TeamIssue>builder().code(400).message("用户不存在").build();
        }
        issueRepository.setAssignee(issueId, ctx.username(), assigneeId);
        issueRepository.recordEvent(issueId, ctx.username(), "assigned",
                String.valueOf(found.get().assigneeId()), String.valueOf(assigneeId));
        // v7.0 M1.8：指派给我
        Long operatorId = userIdOf(ctx);
        if (assigneeId != null && !assigneeId.equals(operatorId)) {
            notificationService.notify(assigneeId, NotificationService.TYPE_ASSIGNED,
                    issueId, null, "issue #" + found.get().identifier() + "「" + found.get().title() + "」已指派给你",
                    projectId);
        }
        return ApiResponse.success(issueRepository.findById(issueId).orElseThrow());
    }

    /** 优先级（负责人/管理员）。 */
    @PutMapping("/{issueId}/priority")
    public ApiResponse<TeamIssue> changePriority(HttpServletRequest request, @PathVariable String projectId,
                                                 @PathVariable Long issueId, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<TeamIssue>builder().code(403).message("优先级仅负责人/管理员可操作").build();
        }
        String priority = str(body.get("priority"));
        if (priority == null || !List.of("low", "medium", "high", "urgent").contains(priority)) {
            return ApiResponse.<TeamIssue>builder().code(400).message("priority 只允许 low/medium/high/urgent").build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        issueRepository.setPriority(issueId, ctx.username(), priority);
        issueRepository.recordEvent(issueId, ctx.username(), "priority", found.get().priority(), priority);
        return ApiResponse.success(issueRepository.findById(issueId).orElseThrow());
    }

    /** 标签（负责人/管理员）。 */
    @PutMapping("/{issueId}/labels")
    public ApiResponse<TeamIssue> setLabels(HttpServletRequest request, @PathVariable String projectId,
                                            @PathVariable Long issueId, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<TeamIssue>builder().code(403).message("标签仅负责人/管理员可操作").build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        Object raw = body.get("labelIds");
        List<Long> labelIds = raw instanceof List<?> list
                ? list.stream().filter(o -> o != null).map(this::toLong).filter(java.util.Objects::nonNull).toList()
                : List.of();
        issueRepository.setIssueLabels(issueId, labelIds);
        return ApiResponse.success(issueRepository.findById(issueId).orElseThrow());
    }

    /** 自定义属性值（负责人/管理员）。 */
    @PutMapping("/{issueId}/properties/{defId}")
    public ApiResponse<Void> setProperty(HttpServletRequest request, @PathVariable String projectId,
                                         @PathVariable Long issueId, @PathVariable Long defId,
                                         @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<Void>builder().code(403).message("自定义属性仅负责人/管理员可维护").build();
        }
        issueRepository.upsertProperty(issueId, defId, str(body.get("value")));
        return ApiResponse.success(null);
    }

    @GetMapping("/columns")
    public ApiResponse<List<IssueRepository.ColumnDef>> columns(HttpServletRequest request,
                                                                @PathVariable String projectId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<IssueRepository.ColumnDef>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(issueRepository.listColumnDefs(projectId));
    }

    @PostMapping("/columns")
    public ApiResponse<IssueRepository.ColumnDef> createColumn(HttpServletRequest request,
                                                               @PathVariable String projectId,
                                                               @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<IssueRepository.ColumnDef>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<IssueRepository.ColumnDef>builder().code(403).message("列定义仅负责人/管理员可维护").build();
        }
        String name = str(body.get("name"));
        String type = str(body.get("type"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<IssueRepository.ColumnDef>builder().code(400).message("列名不能为空").build();
        }
        if (type == null || !List.of("select", "text", "number").contains(type)) {
            return ApiResponse.<IssueRepository.ColumnDef>builder().code(400).message("type 只允许 select/text/number").build();
        }
        int order = body.get("sortOrder") instanceof Number n ? n.intValue() : 0;
        return ApiResponse.success(issueRepository.createColumnDef(projectId, name.trim(), type,
                str(body.get("options")), order));
    }

    @DeleteMapping("/columns/{defId}")
    public ApiResponse<Void> deleteColumn(HttpServletRequest request, @PathVariable String projectId,
                                          @PathVariable Long defId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<Void>builder().code(403).message("列定义仅负责人/管理员可维护").build();
        }
        boolean removed = issueRepository.deleteColumnDef(defId, projectId);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("列定义不存在").build();
    }

    @GetMapping("/labels")
    public ApiResponse<List<IssueRepository.Label>> labels(HttpServletRequest request,
                                                           @PathVariable String projectId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<IssueRepository.Label>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(issueRepository.listLabels(projectId));
    }

    @PostMapping("/labels")
    public ApiResponse<IssueRepository.Label> createLabel(HttpServletRequest request,
                                                          @PathVariable String projectId,
                                                          @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<IssueRepository.Label>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(request, projectId, ctx, userIdOf(ctx))) {
            return ApiResponse.<IssueRepository.Label>builder().code(403).message("标签仅负责人/管理员可维护").build();
        }
        String name = str(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<IssueRepository.Label>builder().code(400).message("标签名不能为空").build();
        }
        return ApiResponse.success(issueRepository.createLabel(projectId, name.trim(), str(body.get("color"))));
    }

    /** 子任务列表（parent_id 指向本 issue，v7.0 M1.4）。 */
    @GetMapping("/{issueId}/children")
    public ApiResponse<List<TeamIssue>> children(HttpServletRequest request, @PathVariable String projectId,
                                                 @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<TeamIssue>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        if (issueRepository.findById(issueId).filter(i -> projectId.equals(i.projectId())).isEmpty()) {
            return ApiResponse.<List<TeamIssue>>builder().code(404).message("issue 不存在").build();
        }
        return ApiResponse.success(issueRepository.listChildren(issueId));
    }

    /** 依赖关系列表（本 issue 的 from 侧，v7.0 M1.4）。 */
    @GetMapping("/{issueId}/relations")
    public ApiResponse<List<IssueRepository.Relation>> relations(HttpServletRequest request,
                                                                 @PathVariable String projectId,
                                                                 @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<IssueRepository.Relation>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        if (issueRepository.findById(issueId).filter(i -> projectId.equals(i.projectId())).isEmpty()) {
            return ApiResponse.<List<IssueRepository.Relation>>builder().code(404).message("issue 不存在").build();
        }
        return ApiResponse.success(issueRepository.listRelations(issueId));
    }

    /** 添加依赖关系：blocked_by/duplicates/related（自己负责的 issue 或负责人/管理员）。 */
    @PostMapping("/{issueId}/relations")
    public ApiResponse<IssueRepository.Relation> addRelation(HttpServletRequest request,
                                                             @PathVariable String projectId,
                                                             @PathVariable Long issueId,
                                                             @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<IssueRepository.Relation>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<IssueRepository.Relation>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (!isLeadOrAdmin(request, projectId, ctx, userId) && !owns(found.get(), ctx, userId)) {
            return ApiResponse.<IssueRepository.Relation>builder().code(403).message("仅自己负责的 issue 可维护依赖").build();
        }
        Long toId = toLong(body.get("toId"));
        String kind = str(body.get("kind")) == null ? "blocked_by" : str(body.get("kind"));
        if (!List.of("blocked_by", "duplicates", "related").contains(kind)) {
            return ApiResponse.<IssueRepository.Relation>builder().code(400)
                    .message("kind 只允许 blocked_by/duplicates/related").build();
        }
        if (toId == null || toId.equals(issueId)) {
            return ApiResponse.<IssueRepository.Relation>builder().code(400).message("toId 不能为空或自身").build();
        }
        Optional<TeamIssue> target = issueRepository.findById(toId);
        if (target.isEmpty() || !projectId.equals(target.get().projectId())) {
            return ApiResponse.<IssueRepository.Relation>builder().code(400).message("目标 issue 不存在或不属于该项目").build();
        }
        issueRepository.addRelation(issueId, toId, kind);
        // 挂到已 done 的阻塞目标：依赖已收齐，立即补发事件（幂等）
        if ("blocked_by".equals(kind) && "done".equals(target.get().status())) {
            if (!issueRepository.hasOpenBlockers(issueId)
                    && !issueRepository.hasEvent(issueId, "dependencies_resolved")) {
                issueRepository.recordEvent(issueId, ctx == null ? null : ctx.username(),
                        "dependencies_resolved", "blocked", "open");
            }
        }
        return ApiResponse.success(issueRepository.listRelations(issueId).stream()
                .filter(r -> r.toId().equals(toId) && r.kind().equals(kind)).findFirst().orElse(null));
    }

    @DeleteMapping("/{issueId}/relations/{relationId}")
    public ApiResponse<Void> removeRelation(HttpServletRequest request, @PathVariable String projectId,
                                            @PathVariable Long issueId, @PathVariable Long relationId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<Void>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (!isLeadOrAdmin(request, projectId, ctx, userId) && !owns(found.get(), ctx, userId)) {
            return ApiResponse.<Void>builder().code(403).message("仅自己负责的 issue 可维护依赖").build();
        }
        boolean removed = issueRepository.removeRelation(relationId);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("关系不存在").build();
    }

    // ──────────────────────────── 评论与附件（v7.0 M1.5） ────────────────────────────

    @GetMapping("/{issueId}/comments")
    public ApiResponse<List<IssueRepository.Comment>> comments(HttpServletRequest request,
                                                               @PathVariable String projectId,
                                                               @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<IssueRepository.Comment>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(issueRepository.listComments(issueId));
    }

    /** 评论（Markdown 原文 + @提及通知）：项目内任何成员都能评论（2026-12-15 放开：之前成员只能在「自己负责」的 issue 下评论）。 */
    @PostMapping("/{issueId}/comments")
    public ApiResponse<IssueRepository.Comment> addComment(HttpServletRequest request,
                                                           @PathVariable String projectId,
                                                           @PathVariable Long issueId,
                                                           @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<IssueRepository.Comment>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<IssueRepository.Comment>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (membershipOf(projectId, userId, ctx != null && ctx.isAdmin()).isEmpty()) {
            return ApiResponse.<IssueRepository.Comment>builder().code(403).message("仅项目成员可评论").build();
        }
        String text = str(body.get("body"));
        if (text == null || text.isBlank()) {
            return ApiResponse.<IssueRepository.Comment>builder().code(400).message("评论内容不能为空").build();
        }
        String author = ctx == null ? null : ctx.username();
        IssueRepository.Comment comment = issueRepository.addComment(issueId, author, text);
        // v7.0 M2.5：评论唤醒（agent 自己的评论/人工门格式回复不叠加）
        wakeupService.onComment(issueId, author, text);
        // v7.0 M2.9：人工门回复（确认/驳回/追问）→ 续接 HiSi 修复链（不触发唤醒，见 WakeupService 分工）
        runtimeGateService.onGateReply(issueId, text);
        // v7.0 M1.8：@提及 → 被提及者收件箱（本人提及自己除外；同一个人在同一条评论里只通知一次）
        notifyMentions(projectId, issueId, author, text, "评论", null);
        // 最终轮 #8（2026-12-20）：@ 了智能体却没有规则会唤醒它 → 评论照发，但要让发的人当场知道「它不会动」，
        // 并给出路（现在就交给智能体 / 添加唤醒规则）。以前页面上一声不吭，发的人以为智能体会处理
        AgentRepository.Agent unarmed = wakeupService.unarmedMention(issueId, author, text);
        if (unarmed == null) {
            return ApiResponse.success(comment);
        }
        return ApiResponse.success(comment.withWakeupHint(Map.of(
                "agentId", unarmed.id(),
                "agentName", unarmed.name(),
                "dispatchable", wakeupService.canDispatch(unarmed.id(), author, userId, ctx != null && ctx.isAdmin()))));
    }

    /** 「指派给我」：项目成员在没人负责的 issue 上把自己设为负责人；已被别人认领的返回 409。 */
    @PostMapping("/{issueId}/claim")
    public ApiResponse<TeamIssue> claim(HttpServletRequest request, @PathVariable String projectId,
                                        @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<TeamIssue>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<TeamIssue>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (membershipOf(projectId, userId, ctx != null && ctx.isAdmin()).isEmpty()) {
            return ApiResponse.<TeamIssue>builder().code(403).message("仅项目成员可认领").build();
        }
        TeamIssue issue = found.get();
        if (issue.assigneeId() != null && !issue.assigneeId().equals(userId)) {
            return ApiResponse.<TeamIssue>builder().code(409).message("这个 issue 已经有人负责，不能认领").build();
        }
        String author = ctx == null ? null : ctx.username();
        issueRepository.setAssignee(issueId, author, userId);
        issueRepository.recordEvent(issueId, author, "claimed", String.valueOf(issue.assigneeId()), String.valueOf(userId));
        return ApiResponse.success(issueRepository.findById(issueId).orElse(issue));
    }

    /**
     * 「现在就交给智能体」：项目成员把 issue 直接派给一个自己能用的智能体，不等唤醒规则。
     * 说明文字作为派发记录留在 issue 上（智能体读评论时能看到）；不走评论接口，免得再触发一轮评论唤醒。
     */
    @PostMapping("/{issueId}/dispatch")
    public ApiResponse<Map<String, Object>> dispatch(HttpServletRequest request, @PathVariable String projectId,
                                                     @PathVariable Long issueId,
                                                     @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Map<String, Object>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (membershipOf(projectId, userId, ctx != null && ctx.isAdmin()).isEmpty()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("仅项目成员可派发给智能体").build();
        }
        Long agentId = toLong(body.get("agentId"));
        if (agentId == null) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("请选择智能体").build();
        }
        if (!wakeupService.canDispatch(agentId, ctx == null ? null : ctx.username(), userId, ctx != null && ctx.isAdmin())) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("这个智能体不能在该项目中使用").build();
        }
        // hiapm 多仓团队方案（2026-12-22）：多仓且没有主仓时禁止派发，要求先定主仓或指定目标仓库（不取列表第一项）
        String repositoryKey = body.get("repositoryKey") == null ? null : String.valueOf(body.get("repositoryKey"));
        if (repositoryKey == null || repositoryKey.isBlank()) {
            if (teamProjectRepositoryService.requiresExplicitRepository(projectId)) {
                return ApiResponse.<Map<String, Object>>builder().code(409)
                        .message("这个团队有多个代码仓库且没有设置主仓库：请先设置主仓库，或指定 repositoryKey 再派发").build();
            }
        }
        RuntimeRepository.TaskRow task = wakeupService.dispatch(issueId, agentId);
        if (task == null) {
            return ApiResponse.<Map<String, Object>>builder().code(409)
                    .message("这个智能体在这个 issue 上已经有排队或运行中的任务").build();
        }
        String instruction = str(body.get("instruction"));
        if (instruction != null && !instruction.isBlank()) {
            issueRepository.addComment(issueId, ctx == null ? null : ctx.username(), "派发给智能体：" + instruction.trim());
        }
        return ApiResponse.success(Map.of("taskId", task.id(), "status", String.valueOf(task.status())));
    }

    /**
     * @提及通知的正文：带一段原文摘要（v7.0 体验补全）。
     * 只写「某某提及了你」，对方得点进去才知道说了什么。
     */
    static String mentionBody(String author, String comment) {
        return mentionBody(author, "评论", comment);
    }

    /** {@code where} 是被提及的地方（评论 / issue 描述）。 */
    static String mentionBody(String author, String where, String text) {
        String oneLine = text.replaceAll("\\s+", " ").trim();
        StringBuilder body = new StringBuilder(author).append(" 在");
        // 「issue 描述」以英文开头，和「在」之间留一个空格；「评论」不留
        if (!where.isEmpty() && where.charAt(0) < 0x80) {
            body.append(' ');
        }
        body.append(where).append("中 @了你：");
        // 按码点截断，不把代理对（emoji 等）从中间切开
        int end = oneLine.codePointCount(0, oneLine.length()) > MENTION_EXCERPT_CP
                ? oneLine.offsetByCodePoints(0, MENTION_EXCERPT_CP) : oneLine.length();
        return body.append(oneLine, 0, end).append(end < oneLine.length() ? "…" : "").toString();
    }

    private static final int MENTION_EXCERPT_CP = 60;
    private static final java.util.regex.Pattern MENTION = java.util.regex.Pattern.compile("@([a-zA-Z0-9_]{2,32})");

    /**
     * @提及 → 被提及者收件箱。同一段文字里同一个人只通知一次，本人提及自己除外；
     * {@code alreadyNotifiedIn} 里的提及不再通知（编辑描述时只通知新加的）。
     */
    private void notifyMentions(String projectId, Long issueId, String author, String text, String where,
                                String alreadyNotifiedIn) {
        if (text == null) {
            return;
        }
        java.util.Set<String> mentioned = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher matcher = MENTION.matcher(text);
        while (matcher.find()) {
            mentioned.add(matcher.group(1));
        }
        if (alreadyNotifiedIn != null) {
            java.util.regex.Matcher before = MENTION.matcher(alreadyNotifiedIn);
            while (before.find()) {
                mentioned.remove(before.group(1));
            }
        }
        for (String name : mentioned) {
            if (name.equals(author)) {
                continue;
            }
            userRepository.findByUsername(name).ifPresent(u -> notificationService.notify(u.id(),
                    NotificationService.TYPE_MENTION, issueId, null, mentionBody(author, where, text), projectId));
        }
    }

    /** 编辑评论（revision 防覆盖，409）：仅评论作者或负责人/管理员。 */
    @PutMapping("/{issueId}/comments/{commentId}")
    public ApiResponse<IssueRepository.Comment> updateComment(HttpServletRequest request,
                                                              @PathVariable String projectId,
                                                              @PathVariable Long issueId,
                                                              @PathVariable Long commentId,
                                                              @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<IssueRepository.Comment>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<IssueRepository.Comment> found = issueRepository.findComment(commentId);
        if (found.isEmpty() || !issueId.equals(found.get().issueId())) {
            return ApiResponse.<IssueRepository.Comment>builder().code(404).message("评论不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        boolean isAuthor = ctx != null && ctx.username() != null && ctx.username().equals(found.get().author());
        if (!isLeadOrAdmin(request, projectId, ctx, userId) && !isAuthor) {
            return ApiResponse.<IssueRepository.Comment>builder().code(403).message("仅评论作者可编辑").build();
        }
        String text = str(body.get("body"));
        if (text == null || text.isBlank()) {
            return ApiResponse.<IssueRepository.Comment>builder().code(400).message("评论内容不能为空").build();
        }
        int revision = body.get("revision") == null ? found.get().revision()
                : Math.toIntExact(toLong(body.get("revision")));
        boolean ok = issueRepository.updateComment(commentId, revision, text);
        if (!ok) {
            return ApiResponse.<IssueRepository.Comment>builder().code(409)
                    .message("评论已被他人修改，请刷新后重试").build();
        }
        return ApiResponse.success(issueRepository.findComment(commentId).orElseThrow());
    }

    @DeleteMapping("/{issueId}/comments/{commentId}")
    public ApiResponse<Void> deleteComment(HttpServletRequest request, @PathVariable String projectId,
                                           @PathVariable Long issueId, @PathVariable Long commentId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<IssueRepository.Comment> found = issueRepository.findComment(commentId);
        if (found.isEmpty() || !issueId.equals(found.get().issueId())) {
            return ApiResponse.<Void>builder().code(404).message("评论不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        boolean isAuthor = ctx != null && ctx.username() != null && ctx.username().equals(found.get().author());
        if (!isLeadOrAdmin(request, projectId, ctx, userId) && !isAuthor) {
            return ApiResponse.<Void>builder().code(403).message("仅评论作者可删除").build();
        }
        boolean removed = issueRepository.deleteComment(commentId);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("评论不存在").build();
    }

    @GetMapping("/{issueId}/attachments")
    public ApiResponse<List<IssueRepository.Attachment>> attachments(HttpServletRequest request,
                                                                     @PathVariable String projectId,
                                                                     @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<IssueRepository.Attachment>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(issueRepository.listAttachments(issueId));
    }

    /** 上传附件（文件系统落盘 + 元数据入表）。 */
    @PostMapping("/{issueId}/attachments")
    public ApiResponse<IssueRepository.Attachment> uploadAttachment(HttpServletRequest request,
                                                                    @PathVariable String projectId,
                                                                    @PathVariable Long issueId,
                                                                    @RequestParam("file") MultipartFile file) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<IssueRepository.Attachment>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<IssueRepository.Attachment>builder().code(404).message("issue 不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        if (!isLeadOrAdmin(request, projectId, ctx, userId) && !owns(found.get(), ctx, userId)) {
            return ApiResponse.<IssueRepository.Attachment>builder().code(403)
                    .message("仅自己负责的 issue 可传附件（负责人/管理员不限）").build();
        }
        if (file == null || file.isEmpty()) {
            return ApiResponse.<IssueRepository.Attachment>builder().code(400).message("文件不能为空").build();
        }
        try {
            IssueRepository.Attachment attachment = attachmentService.store(file, projectId, issueId,
                    ctx == null ? null : ctx.username());
            return ApiResponse.success(attachment);
        } catch (IOException e) {
            log.error("[Issue] 附件落盘失败 issue={}", issueId, e);
            return ApiResponse.<IssueRepository.Attachment>builder().code(500).message("附件保存失败").build();
        }
    }

    @GetMapping("/{issueId}/attachments/{attachmentId}/download")
    public ResponseEntity<org.springframework.core.io.Resource> downloadAttachment(
            HttpServletRequest request, @PathVariable String projectId, @PathVariable Long issueId,
            @PathVariable Long attachmentId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ResponseEntity.status(gate.getCode() == 404 ? 404 : 403).build();
        }
        Optional<IssueRepository.Attachment> attachment = issueRepository.findAttachment(attachmentId);
        if (attachment.isEmpty() || !issueId.equals(attachment.get().issueId())) {
            return ResponseEntity.notFound().build();
        }
        String storedPath = issueRepository.findAttachmentPath(attachmentId);
        org.springframework.core.io.Resource resource =
                new org.springframework.core.io.FileSystemResource(storedPath);
        if (!resource.exists()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + attachment.get().name() + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(resource);
    }

    @DeleteMapping("/{issueId}/attachments/{attachmentId}")
    public ApiResponse<Void> deleteAttachment(HttpServletRequest request, @PathVariable String projectId,
                                              @PathVariable Long issueId, @PathVariable Long attachmentId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<IssueRepository.Attachment> found = issueRepository.findAttachment(attachmentId);
        if (found.isEmpty() || !issueId.equals(found.get().issueId())) {
            return ApiResponse.<Void>builder().code(404).message("附件不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        boolean isUploader = ctx != null && ctx.username() != null
                && ctx.username().equals(found.get().uploader());
        if (!isLeadOrAdmin(request, projectId, ctx, userId) && !isUploader) {
            return ApiResponse.<Void>builder().code(403).message("仅上传者可删除附件").build();
        }
        String path = issueRepository.findAttachmentPath(attachmentId);
        issueRepository.deleteAttachment(attachmentId);
        if (path != null) {
            attachmentService.deleteFile(path);
        }
        return ApiResponse.success(null);
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 数字解析：全局 Jackson 配置把 Long 序列化为字符串（雪花 ID 防前端精度丢失），
     * 因此入参里的 id/revision 可能是字符串，Number 与数字字符串都接受。
     */
    private Long toLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && s.matches("\\d+")) {
            return Long.parseLong(s);
        }
        return null;
    }
}
