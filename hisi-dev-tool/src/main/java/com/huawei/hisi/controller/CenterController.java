package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.piagent.PlanStore;
import com.huawei.hisi.piagent.ToolAuditService;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.service.Phase2ProgressRegistry;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 待确认中心 / 运行托盘的聚合接口（跨域只读）。
 *
 * <p>各数据源能力不一：需求会话的 {@code current_node} 列从不更新（恒为 clarify），
 * 日志报告没有阶段百分比、精准定位的进度在进程内存——缺的字段以 null 填充，
 * 消费端按 kind 决定展示什么。统一条目 {@link CenterItem}。
 */
@RestController
@RequestMapping("/api/center")
@RequiredArgsConstructor
public class CenterController {

    private static final int LIMIT = 50;

    private final WorkbenchFixRunRepository runRepository;
    private final WorkbenchRepository workbenchRepository;
    private final AgentSessionRepository sessionRepository;
    private final GenerationTaskRepository generationTaskRepository;
    private final LogAnalysisRepository logAnalysisRepository;
    private final Phase2ProgressRegistry phase2ProgressRegistry;
    private final RuntimeRepository runtimeRepository;
    private final AgentRepository agentRepository;
    private final ChainStateRepository chainStateRepository;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ToolAuditService toolAuditService;
    private final PlanStore planStore;

    /** 统一条目：kind = fix-run | ram-demand | merge | phase2 | kg-task | vector-task | log-report | team-task | gate。 */
    public record CenterItem(
            String kind, String id, String title, String status,
            Map<String, Object> progress, String projectPath,
            Long startedAt, Long updatedAt, String url, Long issueId) {

        /** 不带 issueId 的条目（待确认/托盘里大多数数据源都没有 issue 概念）。 */
        public CenterItem(String kind, String id, String title, String status,
                          Map<String, Object> progress, String projectPath,
                          Long startedAt, Long updatedAt, String url) {
            this(kind, id, title, status, progress, projectPath, startedAt, updatedAt, url, null);
        }
    }

    // ──────────────── 待确认中心 ────────────────

    /**
     * P0-2（2026-12-18 体验轮）：条目按归属过滤——管理员看全部；成员只看「自己发起/参与项目」的条目。
     * 修复运行按 created_by、分析会话按 userId、团队链人工门按「issue 项目成员」判定。
     */
    @GetMapping("/pending")
    public ApiResponse<List<CenterItem>> pending(HttpServletRequest request) {
        Viewer v = viewerOf(request);
        List<CenterItem> out = new ArrayList<>();
        pendingFixRuns(out, v);
        pendingSessions(out, v);
        pendingGates(out, v);
        // P8 修复（2026-12-22）：ask/review 门禁拦下的工具调用、智能体提交的待审计划，进待确认中心 + 顶栏徽标（仅管理员可见）
        pendingToolApprovals(out, v);
        pendingPlans(out, v);
        out.sort((a, b) -> Long.compare(b.updatedAt() == null ? 0 : b.updatedAt(),
                a.updatedAt() == null ? 0 : a.updatedAt()));
        return ApiResponse.success(out);
    }

    /** 待确认/托盘共用的可见性判定（非静态内部类：借用控制器的 projectRepository/userRepository）。 */
    private final class Viewer {
        final String username;
        final Long userId;
        final boolean admin;

        Viewer(String username, Long userId, boolean admin) {
            this.username = username;
            this.userId = userId;
            this.admin = admin;
        }

        boolean owns(String owner) {
            return admin || (owner != null && owner.equals(username));
        }

        boolean memberOf(String projectId) {
            if (admin) {
                return true;
            }
            return userId != null && projectId != null && projectRepository.findMember(projectId, userId).isPresent();
        }
    }

    private Viewer viewerOf(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        String username = ctx == null ? null : ctx.username();
        Long userId = username == null ? null
                : userRepository.findByUsername(username).map(UserRepository.UserWithPassword::id).orElse(null);
        return new Viewer(username, userId, ctx != null && ctx.isAdmin());
    }

    private void pendingFixRuns(List<CenterItem> out, Viewer v) {
        for (WorkbenchFixRun run : runRepository.listByStatus(WorkbenchFixRun.STATUS_WAITING_CONFIRM)) {
            if (!v.owns(run.getCreatedBy())) {
                continue;
            }
            WorkbenchItem item = workbenchRepository.findByKey(run.getItemKey());
            out.add(new CenterItem(
                    "fix-run", String.valueOf(run.getId()),
                    "修复运行 #" + run.getId() + " · " + (item != null && item.getLocation() != null ? item.getLocation() : ""),
                    run.getStatus(), null, run.getProjectPath(), run.getCreatedAt(), run.getUpdatedAt(),
                    "/workbench/run/" + run.getId()));
        }
    }

    private void pendingSessions(List<CenterItem> out, Viewer v) {
        for (AgentSession s : sessionRepository.listByStatusesAndSessionType(
                List.of(SessionStatus.WAITING_CLARIFY.name(), SessionStatus.WAITING_HITL.name()),
                SessionType.DEMAND.name(), LIMIT)) {
            if (!v.owns(s.getUserId())) {
                continue;
            }
            out.add(sessionItem(s, s.getStatus() == SessionStatus.WAITING_CLARIFY ? "ram-demand-clarify" : "ram-demand-hitl",
                    s.getStatus() == SessionStatus.WAITING_CLARIFY ? "等你回答澄清" : "等你确认节点产出"));
        }
        for (AgentSession s : sessionRepository.listByStatusesAndSessionType(
                List.of(SessionStatus.WAITING_CONFIRM.name()), SessionType.MERGE_ANALYSIS.name(), LIMIT)) {
            if (!v.owns(s.getUserId())) {
                continue;
            }
            out.add(sessionItem(s, "merge", "结论等你确认"));
        }
    }

    /** 团队链停在人工门的 issue：首页「等我决策 N」点进来得看得到（2026-12-16 角色复测：有计数没入口）。
     *  拍板 2（2026-12-18）：同一 issue 可能有多个等待决策的 run（重试/重复唤醒）——只显示最新一个，
     *  标题带 run 序号与时间，确认对象不再靠猜。 */
    private void pendingGates(List<CenterItem> out, Viewer v) {
        List<ChainStateRepository.ChainState> states = chainStateRepository.listWaitingGate();
        // 每 issue 只保留 gatePostedAt 最新的一条
        Map<Long, ChainStateRepository.ChainState> latest = new LinkedHashMap<>();
        for (ChainStateRepository.ChainState state : states) {
            ChainStateRepository.ChainState prev = latest.get(state.issueId());
            if (prev == null || (state.gatePostedAt() != null
                    && (prev.gatePostedAt() == null || state.gatePostedAt() > prev.gatePostedAt()))) {
                latest.put(state.issueId(), state);
            }
        }
        for (ChainStateRepository.ChainState state : latest.values()) {
            Optional<TeamIssue> found = issueRepository.findById(state.issueId());
            if (found.isEmpty()) {
                continue;
            }
            TeamIssue i = found.get();
            // P0-2：只给该 issue 项目的成员/管理员看（此前任何登录用户都能看到其它项目的门，点进去全是死路）
            if (!v.memberOf(i.projectId())) {
                continue;
            }
            String agentName = state.agentId() == null ? "智能体"
                    : agentRepository.findById(state.agentId()).map(AgentRepository.Agent::name).orElse("智能体");
            String title = "#" + i.identifier() + " " + i.title() + " · " + agentName;
            if (latest.size() > 1 || states.size() > latest.size()) {
                // 有不止一轮时把触发时间带上，确认对象可辨识
                title += " · 最新一轮 " + (state.gatePostedAt() == null ? "" : new java.text.SimpleDateFormat("MM-dd HH:mm").format(new java.util.Date(state.gatePostedAt() * 1000)));
            }
            out.add(new CenterItem("gate", String.valueOf(i.id()),
                    title, "等待决策", null, i.projectId(),
                    state.gatePostedAt(), state.gatePostedAt(),
                    "/team/issues?project=" + i.projectId(), i.id()));
        }
    }

    /** 门禁 ask/review 拦下的工具调用待批单（P8 修复 2026-12-22）：只有管理员看得到，进顶栏徽标计数。 */
    private void pendingToolApprovals(List<CenterItem> out, Viewer v) {
        if (!v.admin) {
            return;
        }
        for (Map<String, Object> a : toolAuditService.pendingApprovals(LIMIT)) {
            Object id = a.get("id");
            Object tool = a.get("tool");
            Object created = a.get("created_at");
            out.add(new CenterItem("tool-approval", String.valueOf(id),
                    "工具调用待批 · " + tool, "等待批准", null, null,
                    epochOf(created), epochOf(created), "/admin/tool-approvals", null));
        }
    }

    /** 智能体提交的待审计划（P8 修复 2026-12-22）：同样只给管理员看。 */
    private void pendingPlans(List<CenterItem> out, Viewer v) {
        if (!v.admin) {
            return;
        }
        for (Map<String, Object> p : planStore.pending(LIMIT)) {
            Object id = p.get("id");
            Object session = p.get("session_id");
            Object created = p.get("created_at");
            out.add(new CenterItem("plan", String.valueOf(id),
                    "智能体计划待批 · 会话 " + session, "等待批准", null, null,
                    epochOf(created), epochOf(created), "/admin/plans", null));
        }
    }

    private static Long epochOf(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return null;
    }

    private CenterItem sessionItem(AgentSession s, String kind, String statusText) {
        SessionType type = s.getSessionType();
        String url = type == SessionType.DEMAND ? "/ram/draft/" + s.getUuid()
                : type == SessionType.MERGE_ANALYSIS ? "/merge-analysis/result?sid=" + s.getUuid()
                : type == SessionType.PHASE2 ? "/ram/phase2/" + s.getUuid() : null;
        return new CenterItem(kind, s.getUuid(), s.getIntent(), statusText, null,
                s.getProjectPaths(), s.getCreatedAt(), s.getUpdatedAt(), url);
    }

    // ──────────────── 运行中托盘 ────────────────

    @GetMapping("/running")
    public ApiResponse<List<CenterItem>> running(HttpServletRequest request) {
        Viewer v = viewerOf(request);
        List<CenterItem> out = new ArrayList<>();
        runningFixRuns(out, v);
        runningSessions(out, v);
        runningTasks(out, v);
        runningLogReports(out);
        out.sort((a, b) -> Long.compare(b.updatedAt() == null ? 0 : b.updatedAt(),
                a.updatedAt() == null ? 0 : a.updatedAt()));
        return ApiResponse.success(out);
    }

    private void runningFixRuns(List<CenterItem> out, Viewer v) {
        for (WorkbenchFixRun run : runRepository.listByStatus(WorkbenchFixRun.STATUS_RUNNING)) {
            if (!v.owns(run.getCreatedBy())) {
                continue;
            }
            WorkbenchItem item = workbenchRepository.findByKey(run.getItemKey());
            out.add(new CenterItem(
                    "fix-run", String.valueOf(run.getId()),
                    "修复运行 #" + run.getId() + " · " + (item != null && item.getLocation() != null ? item.getLocation() : ""),
                    run.getStatus(), Map.of("stage", run.getCurrentStage() == null ? "" : run.getCurrentStage()),
                    run.getProjectPath(), run.getCreatedAt(), run.getUpdatedAt(),
                    "/workbench/run/" + run.getId()));
        }
        // 排队中的运行：按先来后到给位次
        List<WorkbenchFixRun> queued = runRepository.listByStatus(WorkbenchFixRun.STATUS_QUEUED);
        int position = 0;
        for (WorkbenchFixRun run : queued) {
            if (!v.owns(run.getCreatedBy())) {
                continue;
            }
            position++;
            WorkbenchItem item = workbenchRepository.findByKey(run.getItemKey());
            out.add(new CenterItem(
                    "fix-run", String.valueOf(run.getId()),
                    "修复运行 #" + run.getId() + " · " + (item != null && item.getLocation() != null ? item.getLocation() : ""),
                    run.getStatus(), Map.of("queuePosition", position, "queuedTotal", queued.size()),
                    run.getProjectPath(), run.getCreatedAt(), run.getUpdatedAt(),
                    "/workbench/run/" + run.getId()));
        }
    }

    private void runningSessions(List<CenterItem> out, Viewer v) {
        for (AgentSession s : sessionRepository.listByStatusesAndSessionType(
                List.of(SessionStatus.RUNNING.name()), SessionType.DEMAND.name(), LIMIT)) {
            if (!v.owns(s.getUserId())) {
                continue;
            }
            // current_node 列不更新（恒为 clarify）：进度缺失，消费端只显示「进行中」
            out.add(sessionItem(s, "ram-demand", "进行中"));
        }
        for (AgentSession s : sessionRepository.listByStatusesAndSessionType(
                List.of(SessionStatus.RUNNING.name()), SessionType.MERGE_ANALYSIS.name(), LIMIT)) {
            if (!v.owns(s.getUserId())) {
                continue;
            }
            out.add(sessionItem(s, "merge", "进行中"));
        }
        for (AgentSession s : sessionRepository.listByStatusesAndSessionType(
                List.of(SessionStatus.RUNNING.name()), SessionType.PHASE2.name(), LIMIT)) {
            if (!v.owns(s.getUserId())) {
                continue;
            }
            Phase2ProgressRegistry.Progress p = phase2ProgressRegistry.get(s.getId());
            Map<String, Object> progress = p == null ? null : Map.of(
                    "chainsTotal", p.chainsTotal(), "chainsCompleted", p.chainsCompleted(), "currentChain", p.currentChain());
            out.add(new CenterItem("phase2", s.getUuid(), s.getIntent(), "进行中", progress,
                    s.getProjectPaths(), s.getCreatedAt(), s.getUpdatedAt(), "/ram/phase2/" + s.getUuid()));
        }
    }

    private void runningTasks(List<CenterItem> out, Viewer v) {
        generationTaskRepository.findRunningOrPending("KG").forEach(t -> out.add(new CenterItem(
                "kg-task", String.valueOf(t.getId()), "图谱构建 · " + t.getProjectPath(), t.getStatus(),
                Map.of("processed", t.getProgress() == null ? 0 : t.getProgress()), t.getProjectPath(),
                t.getStartedAt(), t.getFinishedAt() == null ? t.getCreatedAt() : t.getFinishedAt(), "/admin/projects")));
        generationTaskRepository.findRunningOrPending("VECTOR").forEach(t -> out.add(new CenterItem(
                "vector-task", String.valueOf(t.getId()), "向量生成 · " + t.getProjectPath(), t.getStatus(),
                Map.of("processed", t.getProgress() == null ? 0 : t.getProgress()), t.getProjectPath(),
                t.getStartedAt(), t.getFinishedAt() == null ? t.getCreatedAt() : t.getFinishedAt(), "/admin/projects")));
        // 团队链的智能体任务（排队 / 已派发 / 运行中）：首页卡片能看到，托盘里也得有（2026-12-16 真机发现托盘漏了它们）
        for (RuntimeRepository.TaskRow t : runtimeRepository.listAllTasks()) {
            if (!(RuntimeRepository.STATUS_QUEUED.equals(t.status())
                    || RuntimeRepository.STATUS_DISPATCHED.equals(t.status())
                    || RuntimeRepository.STATUS_RUNNING.equals(t.status()))) {
                continue;
            }
            // P0-2：有 issue 的任务按「项目成员」过滤；无 issue 的孤儿任务（智能体已不存在等）仅管理员可见
            if (t.issueId() != null) {
                Optional<TeamIssue> issueRow = issueRepository.findById(t.issueId());
                if (issueRow.isPresent() && !v.memberOf(issueRow.get().projectId())) {
                    continue;
                }
                if (issueRow.isEmpty() && !v.admin) {
                    continue;
                }
            } else if (!v.admin) {
                continue;
            }
            String agentName = t.agentId() == null ? "智能体"
                    : agentRepository.findById(t.agentId()).map(AgentRepository.Agent::name).orElse("智能体");
            // 状态原文 queued/dispatched/running 是协议字段，托盘里给人看要翻成中文（2026-12-16 角色复测）
            String statusText = switch (t.status()) {
                case RuntimeRepository.STATUS_QUEUED -> "排队中";
                case RuntimeRepository.STATUS_DISPATCHED -> "已派发";
                case RuntimeRepository.STATUS_RUNNING -> "进行中";
                default -> t.status();
            };
            // 没绑定智能体的任务只写「智能体任务」，不拼出「智能体任务 · 智能体」这种占位叠占位；
            // 有 issue 的把项目内序号和标题带出来，托盘里一眼看得出是哪件事（2026-12-16 复测建议）
            String title = t.agentId() == null ? "智能体任务" : "智能体任务 · " + agentName;
            if (t.issueId() != null) {
                Optional<TeamIssue> issueRow = issueRepository.findById(t.issueId());
                if (issueRow.isPresent()) {
                    title += " · #" + issueRow.get().identifier() + " " + issueRow.get().title();
                }
            }
            out.add(new CenterItem("team-task", String.valueOf(t.id()), title, statusText,
                    null, null, t.createdAt(), t.createdAt(), "/team/sessions?task=" + t.id()));
        }
    }

    private void runningLogReports(List<CenterItem> out) {
        for (String status : List.of("pending", "processing")) {
            for (LogAnalysisRepository.LogAnalysisReportEntity p : logAnalysisRepository.findByStatus(status)) {
                long created = p.getCreatedAt() == null ? 0L
                        : p.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant().getEpochSecond();
                out.add(new CenterItem(
                        "log-report", String.valueOf(p.getReportId()),
                        (p.getErrorType() == null ? "日志分析" : p.getErrorType()) + " · " + p.getServiceName(),
                        p.getStatus(), null, p.getAppId(), created, created,
                        "/log-analysis?reportId=" + p.getReportId()));
            }
        }
    }
}
