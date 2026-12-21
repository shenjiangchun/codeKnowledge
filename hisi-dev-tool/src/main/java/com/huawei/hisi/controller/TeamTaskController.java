package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.runtime.HiSiPlatformWorker;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 团队任务（v7.0 会话页补齐；2026-12-15 补上列表的阶段与进度、取消、重试）。
 * 权限：管理员全员；任务绑定 issue 时该项目 APPROVED 成员可读可取消；无 issue 的任务仅管理员。
 */
@RestController
@RequestMapping("/api/team/tasks")
@RequiredArgsConstructor
public class TeamTaskController {

    private final RuntimeRepository runtimeRepository;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final AgentRepository agentRepository;
    /** 取消「等待决策」的任务 = 放弃这个方案：issue 退回待办、现场清掉（见 AgentRunIssueStatus）。 */
    private final com.huawei.hisi.runtime.AgentRunIssueStatus issueStatus;
    /** 平台同时跑的任务数上限（和 HiSiPlatformWorker 用同一个配置）：算「排队原因」时用。 */
    @Value("${hisi-runtime.max-parallel:2}")
    private int maxParallel = 2;
    /** 运行中的任务这么久没有任何活动（没有转录、没有心跳）就提示「可能卡住」（最终轮 #12）。 */
    @Value("${hisi-runtime.stuck-after-seconds:1200}")
    private long stuckAfterSeconds = 1200;

    @GetMapping("/{taskId}/messages")
    public ApiResponse<Map<String, Object>> messages(HttpServletRequest request, @PathVariable Long taskId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        RuntimeRepository.TaskRow task = runtimeRepository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("任务不存在").build();
        }
        if (!visible(ctx, userIdOf(ctx), task)) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("无权查看该任务转录").build();
        }
        Map<String, Object> taskInfo = new LinkedHashMap<>(row(task));
        return ApiResponse.success(Map.of(
                "task", taskInfo,
                "messages", runtimeRepository.listMessages(taskId)));
    }

    /**
     * 任务列表（会话页、issue 抽屉用）：本人相关 = 任务绑定 issue 属于我加入的项目，或管理员全员。
     * 每行带阶段与进度（取自任务转录里最后一条阶段消息）。
     */
    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request,
                                                      @RequestParam(required = false) String status,
                                                      @RequestParam(required = false) Long issueId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(401).message("请先登录").build();
        }
        Long userId = userIdOf(ctx);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        // 算「排队原因」要看全部任务（这个智能体还有几个在跑、平台是不是满了）：取一次，不逐行查
        List<RuntimeRepository.TaskRow> allTasks = runtimeRepository.listAllTasks();
        for (RuntimeRepository.TaskRow task : allTasks) {
            if (status != null && !status.isBlank() && !status.equals(task.status())) {
                continue;
            }
            if (issueId != null && !issueId.equals(task.issueId())) {
                continue;
            }
            if (!visible(ctx, userId, task)) {
                continue;
            }
            rows.add(row(task, allTasks));
        }
        return ApiResponse.success(rows);
    }

    /** 取消：排队中的直接取消；已认领或运行中的置取消请求位，运行时发现后收尾。已经结束的不能取消。 */
    @PostMapping("/{taskId}/cancel")
    public ApiResponse<Map<String, Object>> cancel(HttpServletRequest request, @PathVariable Long taskId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        RuntimeRepository.TaskRow task = runtimeRepository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("任务不存在").build();
        }
        if (!visible(ctx, userIdOf(ctx), task)) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("无权取消该任务").build();
        }
        if (RuntimeRepository.STATUS_SUCCEEDED.equals(task.status()) || RuntimeRepository.STATUS_FAILED.equals(task.status())
                || RuntimeRepository.STATUS_CANCELLED.equals(task.status())) {
            return ApiResponse.<Map<String, Object>>builder().code(409).message("任务已经结束，不能取消").build();
        }
        if (RuntimeRepository.STATUS_QUEUED.equals(task.status())) {
            runtimeRepository.setStatus(taskId, RuntimeRepository.STATUS_CANCELLED, "取消：还没开始就取消了");
        } else if (RuntimeRepository.STATUS_WAITING_DECISION.equals(task.status())) {
            // 等决策的任务没有运行线程在跑：置取消位没人读。直接取消 = 放弃这个方案，issue 退回待办、现场清掉
            runtimeRepository.setStatus(taskId, RuntimeRepository.STATUS_CANCELLED, "取消：方案作废，没有执行");
            issueStatus.abandon(task.issueId());
        } else {
            runtimeRepository.requestCancel(taskId);
        }
        return ApiResponse.success(row(runtimeRepository.findTaskById(taskId).orElse(task)));
    }

    /** 重试：失败或已取消的任务重新排一个（智能体、issue 不变，prior 指向原任务）；同一个智能体在这个 issue 上忙着的就不重复排。 */
    @PostMapping("/{taskId}/retry")
    public ApiResponse<Map<String, Object>> retry(HttpServletRequest request, @PathVariable Long taskId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        RuntimeRepository.TaskRow task = runtimeRepository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("任务不存在").build();
        }
        if (!visible(ctx, userIdOf(ctx), task)) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("无权重试该任务").build();
        }
        if (!RuntimeRepository.STATUS_FAILED.equals(task.status()) && !RuntimeRepository.STATUS_CANCELLED.equals(task.status())) {
            return ApiResponse.<Map<String, Object>>builder().code(409).message("只有失败或已取消的任务可以重试").build();
        }
        if (task.agentId() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(409).message("这个任务没有绑定智能体，无法重试").build();
        }
        // 2026-12-21：智能体已经删了的，重新排队只会多出一条永远没人认领的任务（卡片上又是「智能体已不存在…」）——
        // 智能体被删除时它的排队任务已经自动取消，这里的「重试」按钮还在，要拦住并说清怎么办
        if (agentRepository.findById(task.agentId()).isEmpty()) {
            return ApiResponse.<Map<String, Object>>builder().code(409)
                    .message("这个任务的智能体已被删除，无法重试；要再跑，请在 issue 上重新派给一个智能体").build();
        }
        boolean busy = runtimeRepository.listAllTasks().stream().anyMatch(t ->
                task.agentId().equals(t.agentId()) && task.issueId() != null && task.issueId().equals(t.issueId())
                        && (RuntimeRepository.STATUS_QUEUED.equals(t.status())
                                || RuntimeRepository.STATUS_DISPATCHED.equals(t.status())
                                || RuntimeRepository.STATUS_RUNNING.equals(t.status())));
        if (busy) {
            return ApiResponse.<Map<String, Object>>builder().code(409).message("这个智能体在这个 issue 上已经有排队或运行中的任务").build();
        }
        return ApiResponse.success(row(runtimeRepository.createTask(task.agentId(), task.issueId(), task.id())));
    }

    // ──────────────────────────── 行与阶段 ────────────────────────────

    private Map<String, Object> row(RuntimeRepository.TaskRow task) {
        return row(task, null);
    }

    /**
     * 任务行。除状态、阶段、进度外，带智能体名、执行位置名和排队原因（2026-12-15：页面上原来只能显示「智能体 #id」，
     * 排队原因靠前端猜）。
     *
     * @param allTasks 这次请求里已经取过的任务清单（算排队原因要用）；没有就现取。
     */
    private Map<String, Object> row(RuntimeRepository.TaskRow task, List<RuntimeRepository.TaskRow> allTasks) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("taskId", task.id());
        row.put("status", task.status());
        row.put("agentId", task.agentId());
        row.put("issueId", task.issueId());
        row.put("runtimeId", task.runtimeId());
        AgentRepository.Agent agent = task.agentId() == null ? null : agentRepository.findById(task.agentId()).orElse(null);
        // 执行位置名：已认领的看认领它的运行时；还没人认领（排队中）的看智能体绑定的运行时
        Long runtimeId = task.runtimeId() != null ? task.runtimeId() : agent == null ? null : agent.runtimeId();
        row.put("agentName", agent == null ? null : agent.name());
        row.put("runtimeName", runtimeNameOf(runtimeId));
        row.put("queueReason", RuntimeRepository.STATUS_QUEUED.equals(task.status())
                ? queueReason(agent, runtimeId, allTasks == null ? runtimeRepository.listAllTasks() : allTasks) : "");
        List<RuntimeRepository.MessageRow> messages = runtimeRepository.listMessages(task.id());
        row.putAll(stageOf(messages));
        if (RuntimeRepository.STATUS_FAILED.equals(task.status())) {
            row.put("stage", "failed");
            row.put("stageLabel", "失败");
        } else if (RuntimeRepository.STATUS_CANCELLED.equals(task.status())) {
            row.put("stage", "cancelled");
            row.put("stageLabel", "已取消");
        } else if (RuntimeRepository.STATUS_WAITING_DECISION.equals(task.status())) {
            row.put("stageLabel", "等待决策");
        }
        row.put("failureReason", task.failureReason() == null ? "" : task.failureReason());
        row.put("cancelRequested", task.cancelRequested());
        row.put("createdAt", task.createdAt());
        row.put("startedAt", task.startedAt());
        row.put("updatedAt", task.updatedAt());
        row.putAll(activityOf(task, messages));
        return row;
    }

    /**
     * 最近活动与「可能卡住」（最终轮 #12）：卡片原来只有阶段名和一个多分钟不动的百分比，看不出智能体是在干活还是挂了。
     * 最近活动时间取转录里最后一条消息与任务心跳里较新的那个；附带最近一条过程说明、当前阶段里的步骤数。
     */
    private Map<String, Object> activityOf(RuntimeRepository.TaskRow task, List<RuntimeRepository.MessageRow> messages) {
        Map<String, Object> out = new LinkedHashMap<>();
        RuntimeRepository.MessageRow last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
        long lastActivityAt = last != null && last.createdAt() != null ? last.createdAt()
                : task.startedAt() != null ? task.startedAt() : task.createdAt() == null ? 0L : task.createdAt();
        if (task.lastHeartbeatAt() != null && task.lastHeartbeatAt() > lastActivityAt) {
            lastActivityAt = task.lastHeartbeatAt();
        }
        long now = System.currentTimeMillis() / 1000;
        long idleSeconds = Math.max(0, now - lastActivityAt);
        // 子进度：最后一个阶段消息之后，执行器报告了多少条过程说明
        int steps = 0;
        for (int i = messages.size() - 1; i >= 0 && !STAGES.containsKey(String.valueOf(messages.get(i).type())); i--) {
            if ("progress".equals(messages.get(i).type())) {
                steps++;
            }
        }
        out.put("lastActivityAt", lastActivityAt);
        out.put("idleSeconds", idleSeconds);
        out.put("lastMessage", last == null ? "" : excerpt(last.content()));
        out.put("stepsInStage", steps);
        out.put("stuck", RuntimeRepository.STATUS_RUNNING.equals(task.status()) && idleSeconds > stuckAfterSeconds);
        return out;
    }

    /** 过程说明的摘要：压成一行、最多 120 字。 */
    static String excerpt(String content) {
        if (content == null) {
            return "";
        }
        String oneLine = content.strip().replaceAll("\\s+", " ");
        return oneLine.length() <= 120 ? oneLine : oneLine.substring(0, 120) + "…";
    }

    private record Stage(String key, String label, int percent) {
    }

    /** 引擎在每个阶段开始或结束时写一条同名消息；progress 是过程说明，不代表阶段。 */
    private static final Map<String, Stage> STAGES = Map.ofEntries(
            Map.entry("evidence", new Stage("evidence", "取证", 10)),
            Map.entry("plan", new Stage("plan", "出方案", 25)),
            Map.entry("gate", new Stage("gate", "等待决策", 35)),
            Map.entry("answer", new Stage("answer", "答复追问", 35)),
            Map.entry("spec", new Stage("spec", "写规格", 45)),
            Map.entry("tasks", new Stage("tasks", "拆任务", 55)),
            Map.entry("dev", new Stage("dev", "开发", 70)),
            Map.entry("dev_retry", new Stage("dev", "开发（带反馈重试）", 65)),
            Map.entry("dev_blocked", new Stage("dev", "开发做不了", 65)),
            Map.entry("test", new Stage("test", "回归", 85)),
            Map.entry("test_retry", new Stage("test", "回归未过，回开发", 85)),
            Map.entry("test_blocked", new Stage("test", "回归做不了", 85)),
            Map.entry("deliver", new Stage("deliver", "交付", 100)),
            Map.entry("deliver_blocked", new Stage("deliver", "没有交付", 100)),
            Map.entry("cancelled", new Stage("cancelled", "已取消", 100)));

    /**
     * 阶段与进度：转录里最后一条阶段消息；一条都没有就是还没开始。
     * 人工门上有了结论的任务，最后一条是决策说明（方案已确认 / 已驳回 / 已追问）：阶段名换成结论，进度仍取那个阶段的。
     */
    static Map<String, Object> stageOf(List<RuntimeRepository.MessageRow> messages) {
        String decision = null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            String type = String.valueOf(messages.get(i).type());
            if (RuntimeRepository.MESSAGE_DECISION.equals(type)) {
                decision = messages.get(i).content();
                continue;
            }
            Stage stage = STAGES.get(type);
            if (stage != null) {
                return decision == null
                        ? Map.of("stage", stage.key(), "stageLabel", stage.label(), "progress", stage.percent())
                        : Map.of("stage", stage.key(), "stageLabel", decision, "progress", stage.percent(),
                        "decision", true);
            }
        }
        return Map.of("stage", "queued", "stageLabel", "排队中", "progress", 0);
    }

    // ──────────────────────────── 智能体、执行位置、排队原因 ────────────────────────────

    private String runtimeNameOf(Long runtimeId) {
        return runtimeId == null ? "" : runtimeRepository.findRuntimeById(runtimeId)
                .map(RuntimeRepository.RuntimeRow::name).orElse("");
    }

    /**
     * 排队原因：按平台认领任务的顺序判断（见 HiSiPlatformWorker.tick）——智能体在不在、这个智能体的并发满没满、
     * 执行位置在不在 / 在不在线、平台手上的活满没满。判断不了的给一句如实的「等执行位置来认领」，不猜。
     */
    private String queueReason(AgentRepository.Agent agent, Long runtimeId, List<RuntimeRepository.TaskRow> allTasks) {
        if (agent == null) {
            return "智能体已不存在，这个任务不会开始，可以取消";
        }
        long busy = allTasks.stream().filter(t -> agent.id().equals(t.agentId())
                && (RuntimeRepository.STATUS_RUNNING.equals(t.status()) || RuntimeRepository.STATUS_DISPATCHED.equals(t.status()))).count();
        if (busy >= agent.maxConcurrent()) {
            return "「" + agent.name() + "」同时最多跑 " + agent.maxConcurrent() + " 个任务，现在都忙着；前面的做完就开始";
        }
        if (runtimeId == null) {
            // 没绑执行位置的智能体由平台内置运行时认领（HiSiPlatformWorker.tick），排队只是等认领，
            // 不是「没有可用的执行位置」那种故障（2026-12-16 角色复测：这句吓到了用户，且 3 秒后就被认领）
            return "等平台内置运行时认领：这个智能体没绑定执行位置，平台会直接跑它（想自己跑就给智能体选一个执行位置）";
        }
        Optional<RuntimeRepository.RuntimeRow> found = runtimeRepository.findRuntimeById(runtimeId);
        if (found.isEmpty()) {
            return "执行位置已被删除：给这个智能体重新选一个执行位置";
        }
        RuntimeRepository.RuntimeRow runtime = found.get();
        if (!"ONLINE".equals(runtime.status())) {
            return "执行位置「" + runtime.name() + "」离线，它上线后才会开始";
        }
        boolean onPlatform = "platform".equals(runtime.location()) || HiSiPlatformWorker.PLATFORM_RUNTIME_NAME.equals(runtime.name());
        if (onPlatform) {
            long running = allTasks.stream().filter(t -> RuntimeRepository.STATUS_RUNNING.equals(t.status())).count();
            if (running >= maxParallel) {
                return "平台同时在跑的任务已到上限（" + maxParallel + " 个），前面的做完就开始";
            }
            return "排队中，马上开始";
        }
        return "等执行位置「" + runtime.name() + "」来认领：它在线，正忙时要等它手上的任务做完";
    }

    // ──────────────────────────── 权限 ────────────────────────────

    private Long userIdOf(SecurityContext ctx) {
        return userRepository.findByUsername(ctx.username()).map(UserRepository.UserWithPassword::id).orElse(null);
    }

    /** 管理员看全部；成员看任务绑定 issue 属于自己加入（已通过）的项目；无 issue 的任务仅管理员。 */
    private boolean visible(SecurityContext ctx, Long userId, RuntimeRepository.TaskRow task) {
        if (ctx.isAdmin()) {
            return true;
        }
        if (task.issueId() == null || userId == null) {
            return false;
        }
        return issueRepository.findById(task.issueId())
                .map(issue -> projectRepository.findMember(issue.projectId(), userId)
                        .map(m -> ProjectRepository.STATUS_APPROVED.equals(m.status()))
                        .orElse(false))
                .orElse(false);
    }
}
