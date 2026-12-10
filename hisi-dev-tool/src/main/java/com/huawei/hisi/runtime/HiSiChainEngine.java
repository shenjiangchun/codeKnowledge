package com.huawei.hisi.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.PluginRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.SessionRepository;
import com.huawei.hisi.repository.SkillRepository;
import com.huawei.hisi.service.IssueTransitionService;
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
 */
@Slf4j
@Service
public class HiSiChainEngine {

    public static final String STAGE_EVIDENCE = "EVIDENCE";
    public static final String STAGE_PLAN = "PLAN";
    public static final String STAGE_GATE = "GATE";
    public static final String STAGE_SPEC = "SPEC";
    public static final String STAGE_TASKS = "TASKS";
    public static final String STAGE_DEV = "DEV";
    public static final String STAGE_TEST = "TEST";
    public static final String STAGE_DELIVER = "DELIVER";

    public static final int MAX_DEV_ROUNDS = 3;

    private final ChainStateRepository chainStateRepository;
    private final RuntimeRepository runtimeRepository;
    private final RuntimeProtocolService protocolService;
    private final IssueRepository issueRepository;
    private final IssueTransitionService issueTransitionService;
    private final AgentRepository agentRepository;
    private final SkillRepository skillRepository;
    private final PluginRepository pluginRepository;
    private final SessionRepository sessionRepository;
    private final CodeHubClient codeHubClient;
    private final ChainExecutor executor;
    private final ObjectMapper objectMapper;
    private final Path workdir;
    @Value("${hisi-runtime.push-branch:false}")
    private boolean pushBranch;

    public HiSiChainEngine(ChainStateRepository chainStateRepository, RuntimeRepository runtimeRepository,
                           RuntimeProtocolService protocolService, IssueRepository issueRepository,
                           IssueTransitionService issueTransitionService, AgentRepository agentRepository,
                           SkillRepository skillRepository, SessionRepository sessionRepository,
                           CodeHubClient codeHubClient, ChainExecutor executor,
                           PluginRepository pluginRepository, ObjectMapper objectMapper,
                           @Value("${hisi-runtime.workdir:${user.home}/.hisi-devtool/v7-runtime}") String workdir) {
        this.chainStateRepository = chainStateRepository;
        this.runtimeRepository = runtimeRepository;
        this.protocolService = protocolService;
        this.issueRepository = issueRepository;
        this.issueTransitionService = issueTransitionService;
        this.agentRepository = agentRepository;
        this.skillRepository = skillRepository;
        this.sessionRepository = sessionRepository;
        this.codeHubClient = codeHubClient;
        this.executor = executor;
        this.pluginRepository = pluginRepository;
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
        // v7.0 M4.1：agent 绑定的技能随链上下文生效（技能名 → 内容）
        ctx.put("skills", boundSkills(task.agentId()));
        // v7.0 M5.5：agent 绑定的插件随链上下文生效（仅启用的插件；禁用即不加载）
        ctx.put("plugins", boundPlugins(task.agentId()));
        // v7.0 M4.2：运行时 CLI 会话统一入会话页（每次 run 一条，归属 agent 属主）
        recordSession(task, issue);
        log.info("[HiSiRuntime] 任务启动 task={} issue={} stage={}", task.id(), issueId, stage);

        try {
            while (true) {
                // 每个阶段入口落现场：进程崩溃后从该机位恢复
                save(issueId, task.agentId(), stage, ctx);
                switch (stage) {
                    case STAGE_EVIDENCE -> {
                        report(task, 10, "evidence", "取证完成（issue 明细 + 评论 + 事件）");
                        writeArtifact(issueId, "evidence.md", "取证包：\n" + issue.title() + "\n评论与事件见 issue 详情");
                        stage = STAGE_PLAN;
                    }
                    case STAGE_PLAN -> {
                        String plan = executor.produce("plan", new ChainExecutor.ChainContext(issueId, issue.title(), ctx));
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
                                + ctx.get("plan") + "\n\n请决策：回复「确认 A」继续；「驳回：原因」重出方案；「追问：问题」补充说明";
                        issueRepository.addComment(issueId, "runtime", comment);
                        chainStateRepository.markGatePosted(issueId);
                        report(task, 35, "gate", "人工门等待决策");
                        protocolService.complete(task.id(), null, null, null, null);
                        log.info("[HiSiRuntime] 人工门等待 task={} issue={}", task.id(), issueId);
                        return;
                    }
                    case STAGE_SPEC -> {
                        String spec = executor.produce("spec", new ChainExecutor.ChainContext(issueId, issue.title(), ctx));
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
                        String tasks = executor.produce("tasks", new ChainExecutor.ChainContext(issueId, issue.title(), ctx));
                        if (isFailed(tasks)) {
                            failKnown(task, "LLM 产出无效（任务清单）");
                            return;
                        }
                        ctx.put("tasks", tasks);
                        writeArtifact(issueId, "tasks.md", tasks);
                        report(task, 55, "tasks", tasks);
                        stage = STAGE_DEV;
                    }
                    case STAGE_DEV -> {
                        String dev = executor.produce("dev", new ChainExecutor.ChainContext(issueId, issue.title(), ctx));
                        if (isFailed(dev)) {
                            int round = ctx.get("round") instanceof Number n ? n.intValue() : 1;
                            if (round >= MAX_DEV_ROUNDS) {
                                failKnown(task, "开发重试超限（3 次）");
                                return;
                            }
                            ctx.put("round", round + 1);
                            ctx.put("feedback", dev);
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
                        String test = executor.produce("test", new ChainExecutor.ChainContext(issueId, issue.title(), ctx));
                        if (isFailed(test)) {
                            // 测试失败回开发重试（同样计入 ≤3 轮约束）
                            int round = ctx.get("round") instanceof Number n ? n.intValue() : 1;
                            if (round >= MAX_DEV_ROUNDS) {
                                failKnown(task, "开发重试超限（3 次，测试未过）");
                                return;
                            }
                            ctx.put("round", round + 1);
                            ctx.put("feedback", test);
                            report(task, 60 + round * 5, "test_retry", "测试失败回开发重试：" + test);
                            stage = STAGE_DEV;
                            continue;
                        }
                        writeArtifact(issueId, "test.md", test);
                        report(task, 85, "test", test);
                        stage = STAGE_DELIVER;
                    }
                    case STAGE_DELIVER -> {
                        deliver(task, issue);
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
            protocolService.fail(task.id(), "现场不可恢复：" + e.getMessage());
        }
    }

    /** 交付：分支名带 issue 标识；推送按设置；runtime 不自行合并。 */
    private void deliver(RuntimeRepository.TaskRow task, TeamIssue issue) {
        String branch = "fix/issue-" + issue.identifier();
        String deliverNote;
        if (pushBranch) {
            if (!codeHubClient.isConfigured()) {
                deliverNote = "交付完成：分支 " + branch + "（推送开关开启但 CodeHub 未配置，仅记录产物）";
            } else {
                try {
                    codeHubClient.createBranch(issue.projectId(), branch, null);
                    Map<String, Object> mr = codeHubClient.createMergeRequest(issue.projectId(), branch, null,
                            "修复 #" + issue.identifier() + " " + issue.title());
                    String mrIid = String.valueOf(mr.getOrDefault("iid", "?"));
                    deliverNote = "交付完成：分支 " + branch + " 已推送并创建 MR #" + mrIid
                            + "（合并由评审权限把关，runtime 不自行合并）";
                } catch (Exception e) {
                    protocolService.fail(task.id(), "交付失败：CodeHub 推送异常 — " + e.getMessage());
                    log.warn("[HiSiRuntime] 交付推送失败 task={} {}", task.id(), e.getMessage());
                    return;
                }
            }
        } else {
            deliverNote = "交付完成：分支 " + branch + "（推送按设置关闭，仅记录产物）";
        }
        writeArtifact(task.issueId(), "deliver.md", deliverNote);
        report(task, 100, "deliver", deliverNote);
        issueRepository.addComment(task.issueId(), "runtime", deliverNote);
        issueTransitionService.applyStatus(task.issueId(), "in_review", "runtime", null);
        chainStateRepository.delete(task.issueId());
        protocolService.complete(task.id(), null, null, null, null);
        log.info("[HiSiRuntime] 交付完成 task={} issue={} branch={}", task.id(), task.issueId(), branch);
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
