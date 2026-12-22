package com.huawei.hisi.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.PluginRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.SessionRepository;
import com.huawei.hisi.repository.SkillRepository;
import com.huawei.hisi.service.IssueTransitionService;
import com.huawei.hisi.service.NotificationService;
import com.huawei.hisi.service.RuntimeProtocolService;
import com.huawei.hisi.workbench.intranet.codehub.CodeHubClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * HiSi 厚运行时 SDD 链引擎（v7.0 M2.9）：认领 → 取证 → 方案 → 人工门（保存现场等回复）
 * → Spec → 任务 → 开发（失败重试 ≤3）→ 测试/E2E → 交付（分支名带 issue 标识，推送按设置）。
 * <p>阶段推进用 task 消息与进度上报（转录即 messages）；现场落盘 workdir + team_runtime_chain
 * （DB 状态机，重启恢复）；人工门=完成当前 run 并保存现场，决策人评论触发新 run 续接。</p>
 * <p>失败原因用已知名单：LLM 产出无效 / 开发重试超限（3 次）/ 现场不可恢复。</p>
 * <p>交付以执行器给的交付物为准（2026-12-15）：带工具的执行器给出分支、提交号、改动文件和回归结果才发「交付完成」；
 * 演示执行器照旧走完整流程；改不了代码或拿不出改动的，如实说明并把任务按失败收尾。</p>
 */
@Slf4j
@Service
public class HiSiChainEngine {

    public static final String STAGE_EVIDENCE = "EVIDENCE";
    public static final String STAGE_PLAN = "PLAN";
    public static final String STAGE_GATE = "GATE";
    /** 决策人追问后的答复步：答完回到人工门继续等，不重发方案。 */
    public static final String STAGE_ANSWER = "ANSWER";
    public static final String STAGE_SPEC = "SPEC";
    public static final String STAGE_TASKS = "TASKS";
    public static final String STAGE_DEV = "DEV";
    public static final String STAGE_TEST = "TEST";
    public static final String STAGE_DELIVER = "DELIVER";

    public static final int MAX_DEV_ROUNDS = 3;

    /** 执行器说「这一轮做不了」（没登记代码目录、不是 git 仓库）：不重试，直接到交付步如实收尾。 */
    static final String BLOCKED_PREFIX = "BLOCKED: ";

    private final ChainStateRepository chainStateRepository;
    private final RuntimeRepository runtimeRepository;
    private final RuntimeProtocolService protocolService;
    private final IssueRepository issueRepository;
    private final IssueTransitionService issueTransitionService;
    /** 智能体运行期间 issue 的状态（进行中 ↔ 待办），见 {@link AgentRunIssueStatus}。 */
    private final AgentRunIssueStatus issueStatus;
    private final NotificationService notificationService;
    private final AgentRepository agentRepository;
    private final SkillRepository skillRepository;
    private final PluginRepository pluginRepository;
    private final SessionRepository sessionRepository;
    private final ProjectRepository projectRepository;
    private final com.huawei.hisi.service.TeamProjectRepositoryService teamProjectRepositoryService;
    private final CodeHubClient codeHubClient;
    private final ChainExecutor executor;
    private final ObjectMapper objectMapper;
    private final Path workdir;
    @Value("${hisi-runtime.push-branch:false}")
    private boolean pushBranch;
    /**
     * 演示执行器每个阶段之间停顿的毫秒数（默认 0，阶段之间瞬间完成）。只对演示执行器生效：
     * 演示和端到端回归里用它让进度、取消这些行为看得见、测得到；真实执行器本来就慢，不受影响。
     */
    @Value("${hisi-runtime.echo-stage-delay-ms:0}")
    private long echoStageDelayMs = 0;

    private void paceForDemo() {
        if (!executor.simulated() || echoStageDelayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(echoStageDelayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public HiSiChainEngine(ChainStateRepository chainStateRepository, RuntimeRepository runtimeRepository,
                           RuntimeProtocolService protocolService, IssueRepository issueRepository,
                           IssueTransitionService issueTransitionService, NotificationService notificationService,
                           AgentRepository agentRepository,
                           SkillRepository skillRepository, SessionRepository sessionRepository,
                           CodeHubClient codeHubClient, ChainExecutor executor,
                           PluginRepository pluginRepository, ProjectRepository projectRepository,
                           com.huawei.hisi.service.TeamProjectRepositoryService teamProjectRepositoryService,
                           ObjectMapper objectMapper,
                           AgentRunIssueStatus issueStatus,
                           @Value("${hisi-runtime.workdir:${user.home}/.hisi-devtool/v7-runtime}") String workdir) {
        this.chainStateRepository = chainStateRepository;
        this.runtimeRepository = runtimeRepository;
        this.protocolService = protocolService;
        this.issueRepository = issueRepository;
        this.issueTransitionService = issueTransitionService;
        this.issueStatus = issueStatus;
        this.notificationService = notificationService;
        this.agentRepository = agentRepository;
        this.skillRepository = skillRepository;
        this.sessionRepository = sessionRepository;
        this.codeHubClient = codeHubClient;
        this.executor = executor;
        this.pluginRepository = pluginRepository;
        this.projectRepository = projectRepository;
        this.teamProjectRepositoryService = teamProjectRepositoryService;
        this.objectMapper = objectMapper;
        this.workdir = Path.of(workdir);
    }

    /** 跑一个已认领的任务（从现场机位恢复或从头开始）。 */
    public void run(RuntimeRepository.TaskRow task) {
        if (task.issueId() == null) {
            protocolService.fail(task.id(), "任务未绑定 issue");
            return;
        }
        Long issueId = task.issueId();
        Optional<TeamIssue> found = issueRepository.findById(issueId);
        if (found.isEmpty()) {
            protocolService.fail(task.id(), "issue 不存在");
            return;
        }
        TeamIssue issue = found.get();
        ChainStateRepository.ChainState state = chainStateRepository.findByIssue(issueId).orElse(null);
        String stage = state == null ? STAGE_EVIDENCE : state.stage();
        Map<String, Object> ctx = state == null ? new HashMap<>() : parse(state.stateJson());
        // 用量记账基线：执行器把 LLM token 累计写进现场（跨 run 累加），本次 run 的用量 = 结束时的累计 - 开始时的基线
        long usageInBase = longOf(ctx, "usageIn");
        long usageOutBase = longOf(ctx, "usageOut");
        // 带进每个阶段的 issue 上下文：描述 + 最近评论（含决策人在人工门的意见）
        List<String> comments = recentComments(issue.id());
        // 项目登记的代码目录：带工具的执行器在这里建修复分支干活
        String codeRoot = codeRootOf(issue);
        ctx.put("issueRef", "#" + issue.identifier());
        // P0-5：项目配置的基线分支（默认 = 主仓 HEAD 分支）；隔离开发目录按它 checkout
        ctx.put("baseBranchConfig", baseBranchOf(issue));
        // 上一次在开发 / 回归机位失败、被取消或进程中断，之后重新派发：重试轮数重新给满，上一轮的失败原因留在现场里
        if (STAGE_DEV.equals(stage) || STAGE_TEST.equals(stage)) {
            ctx.put("round", 1);
        }
        // v7.0 M4.1：agent 绑定的技能随链上下文生效（技能名 → 内容）
        ctx.put("skills", boundSkills(task.agentId()));
        // v7.0 M5.5：agent 绑定的插件随链上下文生效（仅启用的插件；禁用即不加载）
        ctx.put("plugins", boundPlugins(task.agentId()));
        // v7.0 M4.2：运行时 CLI 会话统一入会话页（每次 run 一条，归属 agent 属主）
        recordSession(task, issue);
        // 最终轮 #11：智能体开始处理，issue 从待办转「进行中」（随现场记下是自己转的，失败 / 取消时退回）
        issueStatus.markStarted(issue, ctx);
        log.info("[HiSiRuntime] 任务启动 task={} issue={} stage={}", task.id(), issueId, stage);

        try {
            CancelCheck cancel = new CancelCheck(task.id());
            while (true) {
                paceForDemo();
                if (cancel.getAsBoolean()) {
                    cancelled(task, issueId, stage);
                    return;
                }
                // 每个阶段入口落现场：进程崩溃后从该机位恢复
                save(issueId, task.agentId(), stage, ctx);
                switch (stage) {
                    case STAGE_EVIDENCE -> {
                        writeArtifact(issueId, "evidence.md", "取证包：\n" + issue.title()
                                + (issue.description() == null || issue.description().isBlank() ? "" : "\n\n" + issue.description())
                                + (comments.isEmpty() ? "" : "\n\n评论（时间序）：\n" + String.join("\n", comments)));
                        report(task, 10, "evidence", "取证完成（issue 描述 + 最近 " + comments.size() + " 条评论）");
                        stage = STAGE_PLAN;
                    }
                    case STAGE_PLAN -> {
                        // 阶段一开始就记一条：真模型下一步要跑几分钟，不记的话这段时间页面上显示的还是上一个阶段
                        report(task, 15, "plan", "正在出方案：先读项目代码再下结论");
                        String plan = executor.produce("plan", context(issue, comments, codeRoot, task, ctx, cancel));
                        if (isFailed(plan)) {
                            failKnown(task, "LLM 产出无效（方案）");
                            return;
                        }
                        ctx.put("plan", plan);
                        writeArtifact(issueId, "plan.md", plan);
                        report(task, 25, "plan", plan);
                        stage = STAGE_GATE;
                    }
                    case STAGE_GATE -> {
                        // 人工门：保存现场 + 发方案评论（固定回复格式）+ 结束当前 run
                        ctx.put("round", 1);
                        save(issueId, task.agentId(), stage, ctx);
                        writeArtifact(issueId, "gate.md", "等待决策：确认 A / 驳回：原因 / 追问：问题");
                        String comment = "修复方案（run #" + task.id() + "，执行器 " + executor.name() + "）：\n"
                                + ctx.get("plan") + "\n\n"
                                // 把 issue 的期望 / 验收条数和方案里「验收对照」的条数并排写出来，决策人一眼能看出有没有少
                                + AcceptanceMapping.describe(issue.description(), String.valueOf(ctx.get("plan")))
                                + "确认前请对照 issue 的期望 / 验收逐条核对上面的方案，"
                                + "重点看开头的「验收对照」和「需要决策人确认的点」。\n\n"
                                + "请决策：回复「确认 A」继续；「驳回：原因」重出方案；「追问：问题」补充说明";
                        issueRepository.addComment(issueId, "runtime", comment);
                        chainStateRepository.markGatePosted(issueId);
                        // 人工门决策人是「看不见流程进展」的角色：发消息通知项目负责人+管理员，不能只发条评论等对方自己刷到
                        notificationService.notifyDecisionMakers(issue.projectId(),
                                NotificationService.TYPE_DECISION_PENDING, issueId, task.id(),
                                "「" + issue.title() + "」的修复方案已就绪，等待决策：回复「确认 A」继续，「驳回：原因」重出方案，「追问：问题」补充说明");
                        report(task, 35, "gate", "人工门等待决策");
                        // 最终轮 #9：停在人工门的任务记「等待决策」，不是成功；issue 保持「进行中」
                        endRun(task, ctx, usageInBase, usageOutBase, true);
                        log.info("[HiSiRuntime] 人工门等待 task={} issue={}", task.id(), issueId);
                        return;
                    }
                    case STAGE_SPEC -> {
                        report(task, 40, "spec", "正在写实现规格");
                        String spec = executor.produce("spec", context(issue, comments, codeRoot, task, ctx, cancel));
                        if (isFailed(spec)) {
                            failKnown(task, "LLM 产出无效（Spec）");
                            return;
                        }
                        ctx.put("spec", spec);
                        writeArtifact(issueId, "spec.md", spec);
                        report(task, 45, "spec", spec);
                        stage = STAGE_TASKS;
                    }
                    case STAGE_TASKS -> {
                        report(task, 50, "tasks", "正在拆任务清单");
                        String tasks = executor.produce("tasks", context(issue, comments, codeRoot, task, ctx, cancel));
                        if (isFailed(tasks)) {
                            failKnown(task, "LLM 产出无效（任务清单）");
                            return;
                        }
                        ctx.put("tasks", tasks);
                        writeArtifact(issueId, "tasks.md", tasks);
                        report(task, 55, "tasks", tasks);
                        // 改不了代码的执行器不进开发/测试：那两步只会产出文字，不会有改动
                        stage = canDeliverCode() ? STAGE_DEV : STAGE_DELIVER;
                    }
                    case STAGE_DEV -> {
                        report(task, 60, "dev", executor.simulated() ? "演示执行器：模拟开发"
                                : "正在开发：在修复分支上改代码、补测试");
                        String dev = executor.produce("dev", context(issue, comments, codeRoot, task, ctx, cancel));
                        if (isBlocked(dev)) {
                            ctx.put("blocked", dev.substring(BLOCKED_PREFIX.length()));
                            report(task, 65, "dev_blocked", "开发做不了：" + ctx.get("blocked"));
                            stage = STAGE_DELIVER;
                            continue;
                        }
                        if (isFailed(dev)) {
                            // 不管这次还有没有机会重试，失败原因都留给下一轮（包括重新派发后的那一轮）
                            ctx.put("feedback", dev);
                            int round = ctx.get("round") instanceof Number n ? n.intValue() : 1;
                            if (round >= MAX_DEV_ROUNDS) {
                                failKnown(task, "开发重试超限（3 次）");
                                return;
                            }
                            ctx.put("round", round + 1);
                            report(task, 60 + round * 5, "dev_retry",
                                    "开发失败第 " + round + " 轮，带反馈重试：" + dev);
                            continue;
                        }
                        ctx.remove("feedback");
                        ctx.put("dev", dev);
                        writeArtifact(issueId, "dev.md", dev);
                        report(task, 70, "dev", dev);
                        stage = STAGE_TEST;
                    }
                    case STAGE_TEST -> {
                        report(task, 80, "test", executor.simulated() ? "演示执行器：模拟回归" : "正在回归：运行测试");
                        String test = executor.produce("test", context(issue, comments, codeRoot, task, ctx, cancel));
                        if (isBlocked(test)) {
                            ctx.put("blocked", test.substring(BLOCKED_PREFIX.length()));
                            report(task, 85, "test_blocked", "回归做不了：" + ctx.get("blocked"));
                            stage = STAGE_DELIVER;
                            continue;
                        }
                        if (isFailed(test)) {
                            // 测试失败回开发重试（同样计入 ≤3 轮约束）；失败原因同样留给下一轮
                            ctx.put("feedback", test);
                            int round = ctx.get("round") instanceof Number n ? n.intValue() : 1;
                            if (round >= MAX_DEV_ROUNDS) {
                                failKnown(task, "开发重试超限（3 次，测试未过）");
                                return;
                            }
                            ctx.put("round", round + 1);
                            report(task, 60 + round * 5, "test_retry", "测试失败回开发重试：" + test);
                            stage = STAGE_DEV;
                            continue;
                        }
                        writeArtifact(issueId, "test.md", test);
                        report(task, 85, "test", test);
                        stage = STAGE_DELIVER;
                    }
                    case STAGE_ANSWER -> {
                        // 决策人追问：针对问题答复后回到人工门继续等；不重发方案
                        report(task, 35, "answer", "正在答复追问");
                        String answer = executor.produce("answer", context(issue, comments, codeRoot, task, ctx, cancel));
                        if (isFailed(answer)) {
                            failKnown(task, "LLM 产出无效（答复）");
                            return;
                        }
                        ctx.remove("question");
                        writeArtifact(issueId, "answer.md", answer);
                        issueRepository.addComment(issueId, "runtime", "答复（run #" + task.id() + "）：\n" + answer
                                + "\n\n方案仍待决策：回复「确认 A」继续；「驳回：原因」重出方案；「追问：问题」继续追问");
                        save(issueId, task.agentId(), STAGE_GATE, ctx);
                        report(task, 35, "answer", answer);
                        endRun(task, ctx, usageInBase, usageOutBase, true);
                        log.info("[HiSiRuntime] 追问已答复 task={} issue={}", task.id(), issueId);
                        return;
                    }
                    case STAGE_DELIVER -> {
                        if (executor.simulated()) {
                            deliverSimulated(task, issue, ctx, usageInBase, usageOutBase);
                        } else if (ctx.get("blocked") != null && !String.valueOf(ctx.get("blocked")).isBlank()) {
                            // 开发或回归一步已经说了做不了：不再问执行器要交付物（它给什么都不算数），直接如实收尾
                            undeliverable(task, issue, undeliverableReason(ctx));
                        } else {
                            ChainExecutor.ChainContext context = context(issue, comments, codeRoot, task, ctx, cancel);
                            ChainExecutor.Delivery delivery = executor.canModifyCode() ? executor.deliver(context) : null;
                            if (delivery == null) {
                                undeliverable(task, issue, undeliverableReason(ctx));
                            } else {
                                deliver(task, issue, delivery, ctx, usageInBase, usageOutBase);
                            }
                        }
                        return;
                    }
                    default -> {
                        failKnown(task, "现场不可恢复（未知机位 " + stage + "）");
                        return;
                    }
                }
            }
        } catch (Exception e) {
            log.error("[HiSiRuntime] 链异常 task={}", task.id(), e);
            issueStatus.release(issueId);
            protocolService.fail(task.id(), "现场不可恢复：" + e.getMessage());
        }
    }

    /**
     * issue 状态对账（平台 worker 定期调）：智能体转成「进行中」的 issue，运行已经不在了（外部上报失败、
     * 清扫器判失败、重启中断）却没人退回的，这里退回待办。返回退回的条数。
     */
    public int reconcileIssueStatus() {
        return issueStatus.reconcile();
    }

    /** 演示执行器的交付：分支名带 issue 标识；推送按设置；runtime 不自行合并。 */
    private void deliverSimulated(RuntimeRepository.TaskRow task, TeamIssue issue,
                                  Map<String, Object> ctx, long usageInBase, long usageOutBase) {
        String branch = "fix/issue-" + issue.identifier();
        String deliverNote;
        if (pushBranch) {
            String push = pushAndOpenMr(task, issue, branch);
            if (push == null) {
                return;
            }
            deliverNote = "交付完成【演示执行器（echo）：分支为演示产物，未真实改动代码库】：" + branch + "。" + push;
        } else {
            // P8 修复（2026-12-22）：演示执行器的交付全程无标注，成员会误读为真实交付（m2 体验轮）。
            // 真实交付请使用带 pi 编码能力的智能体。
            deliverNote = "交付完成【演示执行器（echo）：分支为演示产物，未真实改动代码库】：分支 " + branch
                    + "（推送按设置关闭，仅记录产物）。真实交付请使用带 pi 编码能力的智能体。";
        }
        writeArtifact(task.issueId(), "deliver.md", deliverNote);
        report(task, 100, "deliver", deliverNote);
        issueRepository.addComment(task.issueId(), "runtime", deliverNote);
        issueTransitionService.applyStatus(task.issueId(), "in_review", "runtime", null);
        chainStateRepository.delete(task.issueId());
        endRun(task, ctx, usageInBase, usageOutBase, false);
        log.info("[HiSiRuntime] 交付完成 task={} issue={} branch={}", task.id(), task.issueId(), branch);
    }

    /**
     * 真交付：以执行器给的交付物为准——分支、提交号、改动文件、回归结果都写在 issue 评论里，
     * 决策人照着评审；推送开关开着且代码平台已配置时再提合并请求。
     */
    private void deliver(RuntimeRepository.TaskRow task, TeamIssue issue, ChainExecutor.Delivery delivery,
                         Map<String, Object> ctx, long usageInBase, long usageOutBase) {
        String commit = delivery.commit() == null ? "?" : delivery.commit();
        // 推送情况那一行以执行器给的说明为准；worktree 没回收时（旧现场、或回收失败）再补一句目录在哪
        String pushLine = delivery.pushNote() == null || delivery.pushNote().isBlank()
                ? "改动在本机的 worktree：" + delivery.worktree() : delivery.pushNote();
        if (delivery.worktree() != null && !delivery.worktree().isBlank() && !pushLine.contains(delivery.worktree())) {
            pushLine = pushLine + "；worktree 在：" + delivery.worktree();
        }
        if (delivery.pushed() && pushBranch && codeHubClient.isConfigured()) {
            String mr = pushAndOpenMr(task, issue, delivery.branch());
            if (mr == null) {
                return;
            }
            pushLine = mr;
        }
        StringBuilder note = new StringBuilder("交付完成（run #").append(task.id()).append("，执行器 ").append(executor.name()).append("）\n")
                .append("- 分支：").append(delivery.branch())
                .append(delivery.baseBranch() == null ? "" : "（基于 " + delivery.baseBranch() + "）")
                .append("，提交 ").append(commit.substring(0, Math.min(8, commit.length()))).append('\n')
                .append("- 改动文件（").append(delivery.changedFiles().size()).append(" 个）：")
                .append(String.join("、", delivery.changedFiles())).append('\n')
                .append("- 回归：").append(delivery.testSummary() == null || delivery.testSummary().isBlank()
                        ? "没有回归结果" : delivery.testSummary()).append('\n')
                .append("- ").append(pushLine).append('\n');
        if (!delivery.pushed()) {
            // P8 修复（2026-12-22）：未推送时交付静默结束，盯修复的成员不知道下一步找谁（m2 体验轮）。
            note.append("\n下一步：改动尚未推送——请项目负责人推送分支 ").append(delivery.branch())
                    .append(" 并合入（本平台不自动合并主干）。\n");
        }
        note.append("\n请评审：通过就流转状态；有问题直接在本 issue 下评论或驳回。");
        String deliverNote = note.toString();
        writeArtifact(task.issueId(), "deliver.md", deliverNote);
        report(task, 100, "deliver", deliverNote);
        issueRepository.addComment(task.issueId(), "runtime", deliverNote);
        issueTransitionService.applyStatus(task.issueId(), "in_review", "runtime", null);
        chainStateRepository.delete(task.issueId());
        endRun(task, ctx, usageInBase, usageOutBase, false);
        log.info("[HiSiRuntime] 交付完成 task={} issue={} branch={} commit={}",
                task.id(), task.issueId(), delivery.branch(), commit);
    }

    /**
     * 推送开关开着且代码平台已配置：建分支、提合并请求。返回写进交付说明的那一句；
     * 推送异常时任务按失败收尾并返回 null。runtime 不自行合并。
     */
    private String pushAndOpenMr(RuntimeRepository.TaskRow task, TeamIssue issue, String branch) {
        if (!codeHubClient.isConfigured()) {
            return "推送开关开启但代码平台未配置，仅记录产物。";
        }
        try {
            codeHubClient.createBranch(issue.projectId(), branch, null);
            Map<String, Object> mr = codeHubClient.createMergeRequest(issue.projectId(), branch, null,
                    "修复 #" + issue.identifier() + " " + issue.title());
            return "已推送并创建合并请求 #" + mr.getOrDefault("iid", "?") + "（合并由评审把关，runtime 不自行合并）。";
        } catch (Exception e) {
            issueStatus.release(task.issueId());
            protocolService.fail(task.id(), "交付失败：代码平台推送异常 — " + e.getMessage());
            log.warn("[HiSiRuntime] 交付推送失败 task={} {}", task.id(), e.getMessage());
            return null;
        }
    }

    /** 执行器能不能带来可验收的改动：真能改代码，或者是演示（演示走完整流程）。 */
    private boolean canDeliverCode() {
        return executor.simulated() || executor.canModifyCode();
    }

    /** 没有交付物时怎么说：执行器给的原因优先，其次看执行器能不能改代码。 */
    private String undeliverableReason(Map<String, Object> ctx) {
        Object blocked = ctx.get("blocked");
        if (blocked != null && !String.valueOf(blocked).isBlank()) {
            return String.valueOf(blocked);
        }
        if (!executor.canModifyCode()) {
            return "当前执行器（" + executor.name() + "）不带工具，只能生成文字，不能读写代码，也不能运行测试。";
        }
        Object problem = ctx.get("deliverProblem");
        return problem == null ? "这一轮没有产生可验收的改动（worktree 里没有任何改动）。"
                : String.valueOf(problem);
    }

    /**
     * 没有交付物：如实说明原因、issue 状态不变，不发「交付完成」、不置待验收，
     * 任务按失败收尾（2026-12-14 真机实测：无工具执行器零改动却宣称交付）。
     */
    private void undeliverable(RuntimeRepository.TaskRow task, TeamIssue issue, String reason) {
        String note = "本轮没有产生可验收的改动：" + reason
                + " 方案见本 issue 上方的评论，规格和任务清单见任务转录；可以转人工处理，或解决原因后重新派发。issue 状态保持不变。";
        writeArtifact(issue.id(), "deliver.md", note);
        report(task, 100, "deliver_blocked", note);
        issueRepository.addComment(issue.id(), "runtime", note);
        // 先退回 issue 状态（标记在现场里），再清现场
        issueStatus.release(issue.id());
        chainStateRepository.delete(issue.id());
        protocolService.fail(task.id(), "未产生可验收的改动：" + reason);
        log.warn("[HiSiRuntime] 未交付 task={} issue={} 原因={}", task.id(), issue.id(), reason);
    }

    /** 决策人取消了任务：现场留在当前机位（重新派发时从这里继续），任务按已取消收尾。 */
    private void cancelled(RuntimeRepository.TaskRow task, Long issueId, String stage) {
        issueRepository.addComment(issueId, "runtime", "任务已取消（run #" + task.id() + "）。现场保留在「"
                + stage + "」，重新派发时从这里继续。");
        report(task, 100, "cancelled", "任务已取消");
        issueStatus.release(issueId);
        protocolService.cancelAck(task.id());
        log.info("[HiSiRuntime] 任务已取消 task={} issue={} stage={}", task.id(), issueId, stage);
    }

    /**
     * 每次运行自己的取消检查：最多每 2 秒读一次库（带工具的会话每个工具事件都会问一次）。
     * 引擎是单例、任务可能并行，所以不放在实例字段上。
     */
    private final class CancelCheck implements java.util.function.BooleanSupplier {
        private final Long taskId;
        private long checkedAt;
        private boolean flag;

        CancelCheck(Long taskId) {
            this.taskId = taskId;
        }

        @Override
        public boolean getAsBoolean() {
            long now = System.currentTimeMillis();
            if (now - checkedAt > 2000) {
                checkedAt = now;
                flag = runtimeRepository.findTaskById(taskId).map(RuntimeRepository.TaskRow::cancelRequested).orElse(false);
            }
            return flag;
        }
    }

    /** 项目登记的代码目录（主仓优先，兼容旧单仓字段）；没登记或项目找不到返回 null。 */
    private String codeRootOf(TeamIssue issue) {
        try {
            if (issue.projectId() == null) {
                return null;
            }
            String primary = teamProjectRepositoryService.resolvePrimaryRoot(issue.projectId());
            if (primary != null) {
                return primary;
            }
            return projectRepository.findById(issue.projectId()).map(Project::canonicalRoot).orElse(null);
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 读取项目代码目录失败 issue={} project={}: {}", issue.id(), issue.projectId(), e.getMessage());
            return null;
        }
    }

    /** 项目配置的基线分支（P0-5）；没配置返回空串 = 用主仓 HEAD 分支。 */
    private String baseBranchOf(TeamIssue issue) {
        try {
            return issue.projectId() == null ? ""
                    : projectRepository.findById(issue.projectId())
                            .map(p -> p.gitBranchDefault() == null ? "" : p.gitBranchDefault().trim())
                            .orElse("");
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 读取项目基线分支失败 issue={}: {}", issue.id(), e.getMessage());
            return "";
        }
    }

    private ChainExecutor.ChainContext context(TeamIssue issue, List<String> comments, String codeRoot,
                                               RuntimeRepository.TaskRow task, Map<String, Object> ctx,
                                               CancelCheck cancel) {
        return new ChainExecutor.ChainContext(issue.id(), issue.title(), issue.description(), comments, codeRoot, ctx,
                text -> protocolService.messages(task.id(), nextSeq(task.id()), "progress", text, false),
                cancel);
    }

    private boolean isBlocked(String output) {
        return output != null && output.startsWith(BLOCKED_PREFIX);
    }

    private static final int MAX_CONTEXT_COMMENTS = 10;

    /** issue 上最近的几条评论（时间序，「作者：正文」）；runtime 自己发的方案评论不带（方案在现场里）。 */
    List<String> recentComments(Long issueId) {
        try {
            List<IssueRepository.Comment> all = issueRepository.listComments(issueId);
            List<String> out = new ArrayList<>();
            for (int i = all.size() - 1; i >= 0 && out.size() < MAX_CONTEXT_COMMENTS; i--) {
                IssueRepository.Comment comment = all.get(i);
                if ("runtime".equals(comment.author()) && comment.body() != null
                        && comment.body().startsWith("修复方案（")) {
                    continue;
                }
                out.add(comment.author() + "：" + comment.body());
            }
            java.util.Collections.reverse(out);
            return out;
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 评论读取失败 issue={}: {}", issueId, e.getMessage());
            return List.of();
        }
    }

    /** agent 绑定的插件（team_agent.plugins JSON 名单）→ 启用插件的名字到版本映射。 */
    private Map<String, Object> boundPlugins(Long agentId) {
        if (agentId == null) {
            return Map.of();
        }
        Map<String, Object> plugins = new HashMap<>();
        for (String name : agentRepository.pluginNames(agentId)) {
            pluginRepository.findByName(name).filter(p -> p.enabled())
                    .ifPresent(p -> plugins.put(p.name(), p.version()));
        }
        return plugins;
    }

    /** v7.0 M4.2：运行时 CLI 会话入统一会话页（归属 agent 属主，每次 run 一条）。 */
    private void recordSession(RuntimeRepository.TaskRow task, TeamIssue issue) {
        if (task.agentId() == null) {
            return;
        }
        try {
            agentRepository.findById(task.agentId()).ifPresent(agent ->
                    sessionRepository.create(agent.owner(), "cli",
                            issue.title() + "（#" + issue.identifier() + "）", task.id()));
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 会话记录失败 task={}: {}", task.id(), e.getMessage());
        }
    }

    private boolean isFailed(String output) {
        return output == null || output.isBlank() || output.startsWith("FAILED:");
    }

    /** 已知名单失败原因。 */
    private void failKnown(RuntimeRepository.TaskRow task, String reason) {
        issueStatus.release(task.issueId());
        protocolService.fail(task.id(), reason);
        log.warn("[HiSiRuntime] 失败 task={} reason={}", task.id(), reason);
    }

    private void report(RuntimeRepository.TaskRow task, int percent, String type, String content) {
        protocolService.progress(task.id(), percent);
        protocolService.messages(task.id(), nextSeq(task.id()), type, content, false);
    }

    private int nextSeq(Long taskId) {
        return runtimeRepository.listMessages(taskId).size() + 1;
    }

    private void save(Long issueId, Long agentId, String stage, Map<String, Object> ctx) {
        try {
            chainStateRepository.upsert(issueId, agentId, stage, objectMapper.writeValueAsString(ctx));
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 现场保存失败 issue={}: {}", issueId, e.getMessage());
        }
    }

    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<HashMap<String, Object>>() {});
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    private static long longOf(Map<String, Object> ctx, String key) {
        Object value = ctx.get(key);
        return value instanceof Number n ? n.longValue() : 0L;
    }

    /**
     * 任务完成时把本 run 的 LLM 用量记进用量看板（2026-12-16 角色复测：看板永远全 0——recordUsage 一直没人调）。
     * token 以现场里的累计值为准（执行器按消息累加），与 run 开始时的基线相减得到本 run 的量；模型名执行器不报，
     * 时长用任务从创建到完成的墙钟耗时（ms）。
     */
    private void endRun(RuntimeRepository.TaskRow task, Map<String, Object> ctx,
                        long usageInBase, long usageOutBase, boolean atGate) {
        long in = Math.max(0, longOf(ctx, "usageIn") - usageInBase);
        long out = Math.max(0, longOf(ctx, "usageOut") - usageOutBase);
        Integer inTokens = in > 0 ? (int) Math.min(in, Integer.MAX_VALUE) : null;
        Integer outTokens = out > 0 ? (int) Math.min(out, Integer.MAX_VALUE) : null;
        // 用量看板按模型聚合：链上的模型取智能体配置的模型（执行器不逐条上报模型名）
        String model = task.agentId() == null ? null
                : agentRepository.findById(task.agentId()).map(AgentRepository.Agent::model).orElse(null);
        Integer durationMs = null;
        if (task.createdAt() != null) {
            long wall = System.currentTimeMillis() / 1000 - task.createdAt();
            if (wall > 0) {
                durationMs = (int) Math.min(wall * 1000, Integer.MAX_VALUE);
            }
        }
        // 停在人工门的那一轮：记「等待决策」而不是成功（最终轮 #9）
        if (atGate) {
            protocolService.waitDecision(task.id(), model, inTokens, outTokens, durationMs);
        } else {
            protocolService.complete(task.id(), model, inTokens, outTokens, durationMs);
        }
    }

    /** agent 绑定的技能（team_agent.skills JSON 名单）→ 名字到内容的映射。 */
    private Map<String, Object> boundSkills(Long agentId) {        if (agentId == null) {
            return Map.of();
        }
        Optional<AgentRepository.Agent> agent = agentRepository.findById(agentId);
        if (agent.isEmpty() || agent.get().skills() == null) {
            return Map.of();
        }
        try {
            List<String> names = objectMapper.readValue(agent.get().skills(), new TypeReference<List<String>>() {});
            Map<String, Object> skills = new HashMap<>();
            for (String name : names) {
                skillRepository.findByName(name)
                        .ifPresent(s -> skills.put(s.name(), s.content() == null ? "" : s.content()));
            }
            return skills;
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 技能名单解析失败 agent={}: {}", agentId, e.getMessage());
            return Map.of();
        }
    }

    private void writeArtifact(Long issueId, String name, String content) {
        try {
            Path dir = workdir.resolve(String.valueOf(issueId));
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(name), content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("[HiSiRuntime] 产物落盘失败 issue={} {}: {}", issueId, name, e.getMessage());
        }
    }
}
