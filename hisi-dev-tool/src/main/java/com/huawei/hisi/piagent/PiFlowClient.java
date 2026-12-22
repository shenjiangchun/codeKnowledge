package com.huawei.hisi.piagent;

import com.huawei.hisi.piagent.context.PromptBudget;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 修复/分析流与 pi 之间的高层客户端：按流清单组装进程参数、并发限流、
 * 把 pi 事件转发给监听器、施加 deadline 并保证进程回收。
 *
 * <p>上下文管理是底座的通用能力，对流透明：提交前由 {@link PromptBudget} 做预算检查与保形压缩
 * （输入这一层）；运行中由 pi 自带的会话压缩接管（阈值触发、溢出后压缩重试），这里的
 * {@code settings.json} 把它显式配置好，压缩事件原样透给监听器，失败原因记进 {@link PiResult#note()}。
 */
@Slf4j
@Component
public class PiFlowClient {

    private final PiAgentProperties properties;
    private final PiAgentInstaller installer;
    private final Semaphore concurrency;
    private final int deadlineMinutes;
    private final String anthropicApiKey;
    private final com.huawei.hisi.llmgateway.LlmGatewayProperties gatewayProperties;
    private final com.huawei.hisi.llmgateway.LlmProxyController llmProxyController;
    /** 通用上下文管理的第一层：提交前预算检查与保形压缩（所有流自动生效）。 */
    private final PromptBudget promptBudget;
    /** 工具门禁账本：审计落库、审批单、批准文件（2026-12-22，Piora 内核借鉴 P1）。 */
    private final ToolAuditService toolAuditService;
    /** review 模式的独立审阅模型（2026-12-22，Piora 内核借鉴 D4）；空 = review 行为同 ask。 */
    private final ToolReviewer toolReviewer;

    private final Set<PiProcess> live = ConcurrentHashMap.newKeySet();
    /** 会话 → 工作目录（子代理继承父会话的工作目录用；会话结束时清掉）。 */
    private final Map<String, Path> sessionWorkdirs = new ConcurrentHashMap<>();

    public PiFlowClient(PiAgentProperties properties,
                        PiAgentInstaller installer,
                        @Value("${anthropic.api-key:}") String anthropicApiKey,
                        com.huawei.hisi.llmgateway.LlmGatewayProperties gatewayProperties,
                        com.huawei.hisi.llmgateway.LlmProxyController llmProxyController,
                        ToolAuditService toolAuditService,
                        @org.springframework.context.annotation.Lazy ToolReviewer toolReviewer) {
        this.properties = properties;
        this.installer = installer;
        this.anthropicApiKey = anthropicApiKey;
        this.gatewayProperties = gatewayProperties;
        this.llmProxyController = llmProxyController;
        this.promptBudget = new PromptBudget(properties.getContext(), installer::resolvedCapabilities);
        this.concurrency = new Semaphore(properties.getMaxConcurrentProcesses());
        this.deadlineMinutes = properties.getDeadlineMinutes();
        this.toolAuditService = toolAuditService;
        this.toolReviewer = toolReviewer;
    }

    /**
     * 一次 pi 流的结果。
     *
     * @param note 没拿到正常结论时的原因说明（上下文压缩失败、输出被截断等），正常结束时为 null
     */
    /**
     * @param note               没拿到正常结论时的原因说明（上下文压缩失败、输出被截断等），正常结束时为 null
     * @param totalInputTokens   整轮会话累计输入 token（拿不到为 null）
     * @param totalOutputTokens  整轮会话累计输出 token（拿不到为 null）
     */
    public record PiResult(String finalText, List<Map<String, Object>> toolCalls,
                           String stopReason, boolean timedOut, String note,
                           Long totalInputTokens, Long totalOutputTokens) {
        public static final String SETTLED = "agent_settled";

        public PiResult(String finalText, List<Map<String, Object>> toolCalls, String stopReason, boolean timedOut) {
            this(finalText, toolCalls, stopReason, timedOut, null, null, null);
        }

        public PiResult(String finalText, List<Map<String, Object>> toolCalls, String stopReason, boolean timedOut,
                        String note) {
            this(finalText, toolCalls, stopReason, timedOut, note, null, null);
        }
    }

    /**
     * 跑一次流：起一个 pi 进程，prompt 后收集事件直到 {@code agent_settled} 或 deadline。
     *
     * @param flow         清单键（arch-react / workbench-dev / …）
     * @param sessionId    会话 id（跨进程恢复用）
     * @param workdir      pi 的工作目录（写流=worktree，只读流=项目根）
     * @param skillPaths   注入的 skill 路径（可空）
     * @param systemPrompt 系统提示词（--system-prompt）
     * @param userPrompt   用户任务（prompt 命令）
     * @param listener     事件回调（进度展示）；可为 null
     */
    public PiResult run(String flow, String sessionId, Path workdir, List<Path> skillPaths,
                        String systemPrompt, String userPrompt, Consumer<Map<String, Object>> listener,
                        java.util.function.BooleanSupplier cancelled) {
        return runWithModel(flow, sessionId, workdir, skillPaths, systemPrompt, userPrompt, listener, cancelled, null);
    }

    /**
     * 指定模型的重载（同轮模型回退用）：{@code modelId} 为空时用配置的主模型。
     * 换模型 = 新会话（{@code sessionId} 由调用方加后缀区分），同一份提示词重跑。
     */
    public PiResult runWithModel(String flow, String sessionId, Path workdir, List<Path> skillPaths,
                                 String systemPrompt, String userPrompt, Consumer<Map<String, Object>> listener,
                                 java.util.function.BooleanSupplier cancelled, String modelId) {
        // 启动时没装上不算定局：这里是所有流的必经入口，缺就在这儿再装一次
        installer.ensureReady();
        if (!installer.ready()) {
            throw new IllegalStateException("pi 未就绪（piagent.enabled=false，或安装失败——见后端日志 [PiAgent]），无法执行流 " + flow);
        }
        FlowToolManifest manifest = FlowToolManifest.forFlow(flow);
        boolean acquired = false;
        try {
            if (!concurrency.tryAcquire(2, TimeUnit.MINUTES)) {
                throw new IllegalStateException("等待 pi 进程槽位超时（并发上限 " + properties.getMaxConcurrentProcesses() + "）");
            }
            acquired = true;
            // 提交前的上下文预算：所有流都过这一道，超预算先压缩再发给 pi（运行中的压缩由 pi 自己做）
            Path sessionDir = sessionDir(sessionId);
            try {
                Files.createDirectories(sessionDir);
            } catch (IOException e) {
                throw new IllegalStateException("无法创建会话目录: " + sessionDir, e);
            }
            PromptBudget.Fitted fitted = promptBudget.fit(sessionDir, systemPrompt, userPrompt);
            if (fitted.report().compacted()) {
                PromptBudget.Report report = fitted.report();
                log.info("[PiAgent] 上下文预算 flow={} session={}：提示词 {} → {} 字符（约 {} → {} token，{}，截断 {} 个列表，完整原文 {}）",
                        flow, sessionId, report.beforeChars(), report.afterChars(),
                        report.estimatedTokensBefore(), report.estimatedTokensAfter(),
                        report.structured() ? "保形压缩" : "保留首尾", report.truncatedLists(), report.fullPromptFile());
                notifyListener(listener, contextCompactionEvent(report));
            }
            return runProcess(flow, sessionId, sessionDir, workdir, skillPaths, fitted.systemPrompt(), fitted.userPrompt(),
                    manifest, listener, cancelled, modelId == null ? properties.getModelId() : modelId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 pi 进程槽位被中断");
        } finally {
            if (acquired) {
                concurrency.release();
            }
        }
    }

    /** 主模型 ID（同轮回退链的打头项）。 */
    public String primaryModelId() {
        return properties.getModelId();
    }

    /** 会话的工作目录（子代理继承用）；会话没登记/已结束返回 null。 */
    public Path workdirOf(String sessionId) {
        return sessionId == null ? null : sessionWorkdirs.get(sessionId);
    }

    /** 同轮回退配置（候选模型与上限）。 */
    public PiAgentProperties.Fallback fallbackConfig() {
        return properties.getFallback();
    }

    /** 换模型重跑时告诉监听器：界面上能看见「模型不可用，已切换」。 */
    public static Map<String, Object> modelFallbackEvent(String flow, String sessionId, String from, String to, String reason) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "model_fallback");
        event.put("flow", flow);
        event.put("session", sessionId);
        event.put("from", from);
        event.put("to", to);
        event.put("reason", reason);
        return event;
    }

    /** 不带取消检查的便利重载。 */
    public PiResult run(String flow, String sessionId, Path workdir, List<Path> skillPaths,
                        String systemPrompt, String userPrompt, Consumer<Map<String, Object>> listener) {
        return run(flow, sessionId, workdir, skillPaths, systemPrompt, userPrompt, listener, () -> false);
    }

    private Path sessionDir(String sessionId) {
        return installer.agentDir().resolve("sessions").resolve(sessionId);
    }

    /** 底座自己做了一次输入压缩：告诉监听器压缩了多少，界面上能看见。 */
    static Map<String, Object> contextCompactionEvent(PromptBudget.Report report) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "context_compaction");
        event.put("phase", "prompt");
        event.put("beforeChars", report.beforeChars());
        event.put("afterChars", report.afterChars());
        event.put("estimatedTokensBefore", report.estimatedTokensBefore());
        event.put("estimatedTokensAfter", report.estimatedTokensAfter());
        event.put("structured", report.structured());
        event.put("truncatedLists", report.truncatedLists());
        event.put("fullPromptFile", String.valueOf(report.fullPromptFile()));
        return event;
    }

    /**
     * 系统提示词不放进命令行，而是写进会话目录里的文件、只把路径传给 pi
     * （{@code --system-prompt <text|path>}：给出已存在文件的路径时读取其内容，语义同为「替换默认提示词」）。
     *
     * <p>原因：Windows 上 {@link ProcessBuilder} 把 argv 拼成命令行时，对含双引号的参数转义不完整——
     * 提示词正文里的 {@code "} 会打乱参数边界，把其中一段泄漏成独立参数，被 pi 当成未知选项直接退出
     * （真机：技术方案节点的提示词含 Mermaid 示例，pi 报 {@code Unknown option: -->|是|}，exitValue=1）。
     * 是否触发取决于双引号出现的位置，属于定时炸弹；走文件则与内容完全无关。
     * 空提示词保持原样直传，不产生文件。
     */
    static String systemPromptArg(Path sessionDir, String systemPrompt) {
        if (systemPrompt == null || systemPrompt.isEmpty()) {
            return systemPrompt == null ? "" : systemPrompt;
        }
        Path file = sessionDir.resolve("system-prompt.md");
        try {
            Files.createDirectories(sessionDir);
            Files.writeString(file, systemPrompt, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("无法写入系统提示词文件: " + file, e);
        }
        return file.toString();
    }

    public static void notifyListener(Consumer<Map<String, Object>> listener, Map<String, Object> event) {
        if (listener == null) {
            return;
        }
        try {
            listener.accept(event);
        } catch (Exception e) {
            log.warn("[PiAgent] 事件监听器异常: {}", e.getMessage());
        }
    }

    private PiResult runProcess(String flow, String sessionId, Path sessionDir, Path workdir, List<Path> skillPaths,
                                String systemPrompt, String userPrompt, FlowToolManifest manifest,
                                Consumer<Map<String, Object>> listener, java.util.function.BooleanSupplier cancelled,
                                String modelId) {
        List<String> command = new ArrayList<>();
        command.add("node");
        command.add(installer.cliEntry().toString());
        command.add("--mode"); command.add("rpc");
        command.add("--session-id"); command.add(sessionId);
        command.add("--session-dir"); command.add(sessionDir.toString());
        command.add("--model"); command.add(modelRef(manifest, modelId));
        command.add("--system-prompt"); command.add(systemPromptArg(sessionDir, systemPrompt));
        command.addAll(manifest.cliArgs());
        if (manifest.guard() != FlowToolManifest.Guard.NONE) {
            Path guard = installer.guardExtension();
            if (guard == null || !Files.isRegularFile(guard)) {
                // 护栏是安全边界：没有它，写流的智能体能读写机器上任何目录。宁可不跑
                throw new IllegalStateException("工作区护栏扩展缺失（" + guard + "），拒绝执行带文件工具的流 " + flow);
            }
            command.add("--extension");
            command.add(guard.toString());
        }
        if (skillPaths != null) {
            for (Path skill : skillPaths) {
                command.add("--skill");
                command.add(skill.toString());
            }
        }

        Map<String, String> env = new LinkedHashMap<>();
        env.put("PI_CODING_AGENT_DIR", installer.agentDir().toString());
        // 网关开启时给 pi 的是代理令牌（真密钥只留在 Java 进程）；关闭时直连上游用真密钥
        env.put("HISI_LLM_KEY", gatewayProperties.isProxyEnabled()
                ? llmProxyController.proxyToken()
                : (anthropicApiKey == null ? "" : anthropicApiKey));
        // pi 按 HTTP_PROXY 选代理且不豁免回环：显式加 NO_PROXY，否则回环代理/MCP 连接会被本机代理劫持
        String noProxy = System.getenv("NO_PROXY");
        env.put("NO_PROXY", (noProxy == null || noProxy.isBlank() ? "" : noProxy + ",") + "127.0.0.1,localhost,::1");
        if (manifest.guard() != FlowToolManifest.Guard.NONE) {
            // 工作区护栏（hisi-workspace-guard.js）的开关：模式 + 平台自身路径的清单
            env.put("HISI_GUARD_MODE", manifest.guard() == FlowToolManifest.Guard.WORKSPACE ? "workspace" : "deny");
            env.put("HISI_PLATFORM_PATHS", installer.platformPaths().stream().map(Path::toString)
                    .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
            // 技能目录不算平台自身的文件：智能体用技能时要 read SKILL.md 和它带的文件
            List<Path> kits = PiAgentInstaller.readableKits(skillPaths);
            if (!kits.isEmpty()) {
                env.put("HISI_SKILL_PATHS", kits.stream().map(Path::toString)
                        .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
            }
            // 流程专属的可读目录（和技能同待遇）：架构深度分析的证据包在 ~/.hisi-devtool/arch-evidence/，
            // 后端把路径交给模型去 read（PiReActAgentNode 落盘时就是这语义），护栏按平台目录拦就是误伤——
            // 2026-12-22 真机 02 用例的深度分析卡在这上面
            List<Path> extraReadable = extraReadablePaths(flow);
            if (!extraReadable.isEmpty()) {
                env.put("HISI_EXTRA_READ_PATHS", extraReadable.stream().map(Path::toString)
                        .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
            }
            // 工具门禁（2026-12-22）：审计会话标识 + 门禁模式；ask/review 模式先写本会话的批准文件
            PiAgentProperties.ToolPermission tp = properties.getToolPermission();
            String permMode = tp == null || tp.getMode() == null ? "auto" : tp.getMode();
            if (tp != null && tp.isAudit()) {
                env.put("HISI_AUDIT_SESSION", sessionId);
            }
            env.put("HISI_TOOL_PERMISSION_MODE", permMode);
            if ("ask".equals(permMode) || "review".equals(permMode)) {
                toolAuditService.writeApprovalsFile(sessionDir, sessionId);
                env.put("HISI_TOOL_APPROVALS", sessionDir.resolve("approvals.json").toString());
            }
            // 文件改动捕获（Piora 内核借鉴 P2）：护栏把 write/edit 前后内容写进会话目录的账本，跑完导入
            env.put("HISI_SESSION_DIR", sessionDir.toString());
        }

        PiProcess pi = null;
        RunState state = new RunState(listener, auditSink(flow, sessionId));
        Map<String, Object> stop = new LinkedHashMap<>();

        try {
            pi = new PiProcess(command, workdir, env, state::accept);
            live.add(pi);
            sessionWorkdirs.put(sessionId, workdir);
            log.info("[PiAgent] flow={} session={} workdir={} tools={} guard={}", flow, sessionId, workdir,
                    manifest.tools().size(), manifest.guard());

            verifyGuardLoaded(pi, flow, manifest);

            // prompt 的响应只表示「已受理」：success=false 或被扩展直接处理（没有起 run）时不能干等 agent_settled
            Map<String, Object> accepted = pi.prompt(userPrompt).get(5, TimeUnit.MINUTES);
            if (!Boolean.TRUE.equals(accepted.get("success"))) {
                throw new IllegalStateException("pi 未受理 prompt：" + accepted.get("error"));
            }
            Object disposition = accepted.get("data") instanceof Map<?, ?> data ? data.get("disposition") : null;
            if ("handled".equals(disposition)) {
                log.info("[PiAgent] flow={} session={} prompt 被扩展直接处理，没有启动 run", flow, sessionId);
                return state.result("handled", false);
            }

            // 轮询等待 agent_settled：期间响应取消、进程意外退出、模型停顿与整轮 deadline
            long acceptedAt = System.currentTimeMillis();
            long deadlineAt = acceptedAt + TimeUnit.MINUTES.toMillis(deadlineMinutes);
            PiAgentProperties.Stall stall = properties.getStall();
            long firstTokenMs = TimeUnit.SECONDS.toMillis(stall.getFirstTokenSeconds());
            long idleMs = TimeUnit.SECONDS.toMillis(stall.getIdleSeconds());
            while (true) {
                try {
                    stop = state.settled.get(5, TimeUnit.SECONDS);
                    break;
                } catch (java.util.concurrent.TimeoutException ignored) {
                    if (cancelled.getAsBoolean()) {
                        log.info("[PiAgent] flow={} session={} 已取消，中止 pi 进程", flow, sessionId);
                        pi.kill();
                        return state.result("cancelled", false);
                    }
                    if (!pi.isAlive()) {
                        log.warn("[PiAgent] flow={} session={} pi 进程在结束前退出", flow, sessionId);
                        return state.result("process_died", false);
                    }
                    if (System.currentTimeMillis() > deadlineAt) {
                        log.warn("[PiAgent] flow={} session={} 超时（{} 分钟），强杀", flow, sessionId, deadlineMinutes);
                        pi.kill();
                        return state.result("timeout", true);
                    }
                    if (stall.isEnabled()) {
                        String stalled = stallSince(state.lastModelActivityAt(), acceptedAt, firstTokenMs, idleMs);
                        if (stalled != null) {
                            log.warn("[PiAgent] flow={} session={} 模型停顿超时（{}），强杀", flow, sessionId, stalled);
                            pi.kill();
                            return state.result("stalled", false, "模型停顿超时：" + stalled);
                        }
                    }
                }
            }
            if (Boolean.TRUE.equals(stop.get("aborted"))) {
                return state.result("aborted", false);
            }
            PiResult result = state.result(PiResult.SETTLED, false);
            if (result.note() != null) {
                log.warn("[PiAgent] flow={} session={} 结束但没有拿到完整结论：{}（stopReason={}）",
                        flow, sessionId, result.note(), result.stopReason());
            }
            return result;
        } catch (Exception e) {
            if (pi != null) {
                pi.kill();
            }
            throw new IllegalStateException("pi 流执行失败（flow=" + flow + "）: " + e.getMessage(), e);
        } finally {
            if (pi != null) {
                live.remove(pi);
                pi.stop();
            }
            sessionWorkdirs.remove(sessionId);
            // 文件改动账导入：护栏在会话目录里写的 file-changes.jsonl 落 agent_file_change（写流才有，读流空跑一次）
            try {
                int imported = toolAuditService.importFileChanges(sessionDir, sessionId, flow);
                if (imported > 0) {
                    log.info("[PiAgent] flow={} session={} 文件改动账导入 {} 条", flow, sessionId, imported);
                }
            } catch (Exception e) {
                log.warn("[PiAgent] 文件改动账导入失败: {}", e.getMessage());
            }
        }
    }

    /** 流程专属的可读目录（护栏里与技能目录同待遇，只读工具两种模式都可读）。 */
    private static List<Path> extraReadablePaths(String flow) {
        if ("arch-react".equals(flow)) {
            // 架构深度分析的证据包：PiReActAgentNode 落盘到 ~/.hisi-devtool/arch-evidence/ 并让模型 read
            return List.of(Path.of(System.getProperty("user.home", "."), ".hisi-devtool", "arch-evidence"));
        }
        return List.of();
    }

    /** 审计关闭时不给审计汇；开着时护栏的审计/审批事件在这里落库。 */
    private Consumer<Map<String, Object>> auditSink(String flow, String sessionId) {        PiAgentProperties.ToolPermission tp = properties.getToolPermission();
        if (tp == null || !tp.isAudit()) {
            return null;
        }
        return event -> {
            String type = String.valueOf(event.getOrDefault("type", ""));
            Object raw = event.get("payload");
            Map<String, Object> payload = raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            try {
                if ("tool_approval_pending".equals(type)) {
                    // review 模式：先交给独立审阅模型——判「允许」就按指纹自动批准（下一次同参数调用放行），
                    // 判「拒绝」或审阅失败落人工队列（宁缺毋滥）
                    String mode = properties.getToolPermission() == null ? "auto" : properties.getToolPermission().getMode();
                    if ("review".equals(mode) && toolReviewer != null) {
                        String decision = toolReviewer.review(sessionId,
                                payload.get("tool") == null ? null : String.valueOf(payload.get("tool")),
                                payload.get("args") == null ? null : String.valueOf(payload.get("args")));
                        if ("approve".equals(decision)
                                && payload.get("fp") != null) {
                            toolAuditService.approveByFingerprint(sessionId,
                                    String.valueOf(payload.get("tool")), String.valueOf(payload.get("fp")));
                            return;
                        }
                    }
                    toolAuditService.handlePendingApproval(payload, sessionId);
                } else {
                    toolAuditService.handleAuditEvent(type, payload, flow, sessionId);
                }
            } catch (Exception e) {
                log.warn("[PiAgent] 审计事件处理失败: {}", e.getMessage());
            }
        };
    }

    /**
     * 模型停顿的两档判断：受理后一直没输出按「首 token」档，有输出之后按「空闲」档。没停顿返回 null。
     */
    static String stallSince(long lastModelActivityAt, long acceptedAt, long firstTokenMs, long idleMs) {
        long now = System.currentTimeMillis();
        if (lastModelActivityAt == 0L) {
            if (now - acceptedAt > firstTokenMs) {
                return "受理后 " + (now - acceptedAt) / 1000 + " 秒没有首个输出（首 token 档 " + firstTokenMs / 1000 + " 秒）";
            }
        } else if (now - lastModelActivityAt > idleMs) {
            return "两次输出之间空闲 " + (now - lastModelActivityAt) / 1000 + " 秒（空闲档 " + idleMs / 1000 + " 秒）";
        }
        return null;
    }

    /**
     * 护栏是安全边界，而 pi 加载扩展失败时只在 stderr 记一条、照常运行。发 prompt 之前先问一句 get_commands：
     * 护栏扩展会注册一个空命令 hisi-guard，命令列表里看不到它就说明没加载上，拒绝往下跑
     * （抛出后由调用方结束进程；真机核实过 pi 启动后第一条命令就能看到它）。
     */
    private void verifyGuardLoaded(PiProcess pi, String flow, FlowToolManifest manifest) throws Exception {
        if (manifest.guard() == FlowToolManifest.Guard.NONE) {
            return;
        }
        Map<String, Object> response = pi.send("get_commands", Map.of()).get(1, TimeUnit.MINUTES);
        if (!Boolean.TRUE.equals(response.get("success")) || !guardCommandListed(response)) {
            throw new IllegalStateException("工作区护栏没有加载上（pi 的命令列表里没有 hisi-guard），拒绝执行 flow=" + flow);
        }
    }

    /** get_commands 的响应里有没有护栏注册的命令。 */
    static boolean guardCommandListed(Map<String, Object> response) {
        if (!(response.get("data") instanceof Map<?, ?> data) || !(data.get("commands") instanceof List<?> commands)) {
            return false;
        }
        for (Object command : commands) {
            if (command instanceof Map<?, ?> entry && GUARD_COMMAND.equals(String.valueOf(entry.get("name")))) {
                return true;
            }
        }
        return false;
    }

    /** 护栏扩展注册的空命令的名字（pi-ext/hisi-workspace-guard.js）；在这里出现即说明护栏已加载。 */
    static final String GUARD_COMMAND = "hisi-guard";

    /** 护栏每拦下一次调用，在 pi 的 stderr 上打一行以它开头的日志。 */
    static final String GUARD_BLOCK_MARK = "[hisi-guard] blocked";

    static boolean isAssistant(Map<String, Object> event) {
        return event.get("message") instanceof Map<?, ?> message && "assistant".equals(String.valueOf(message.get("role")));
    }

    /** 流式增量：{@code message_update.assistantMessageEvent} 的 {@code text_delta.delta}。 */
    static void appendDelta(Map<String, Object> event, StringBuilder buffer) {
        if (event.get("assistantMessageEvent") instanceof Map<?, ?> update
                && "text_delta".equals(String.valueOf(update.get("type")))
                && update.get("delta") != null) {
            buffer.append(update.get("delta"));
        }
    }

    /**
     * 权威文本：{@code message_end.message.content} 里的 text 块（content 也可能是纯字符串）。
     * 只有带正文的消息才覆盖——最后一条回复没有正文时（比如被截断、只剩思考），不能把前面的结论冲掉。
     */
    static void replaceFinalText(Map<String, Object> event, StringBuilder buffer) {
        String text = assistantText(event);
        if (text != null && !text.isBlank()) {
            buffer.setLength(0);
            buffer.append(text);
        }
    }

    /** 助手消息里的正文（text 块拼接）；不是助手消息时返回 null。 */
    static String assistantText(Map<String, Object> event) {
        if (!isAssistant(event)) {
            return null;
        }
        Object content = ((Map<?, ?>) event.get("message")).get("content");
        if (content instanceof String text) {
            return text;
        }
        if (!(content instanceof List<?> blocks)) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (Object block : blocks) {
            if (block instanceof Map<?, ?> b && "text".equals(String.valueOf(b.get("type"))) && b.get("text") != null) {
                text.append(b.get("text"));
            }
        }
        return text.toString();
    }

    static boolean isCompactionEvent(String type) {
        return "auto_compaction_start".equals(type) || "auto_compaction_end".equals(type)
                || "compaction_start".equals(type) || "compaction_end".equals(type);
    }

    /** pi 的会话压缩结束事件里的失败原因；成功时为 null。 */
    static String compactionError(Map<String, Object> event) {
        Object error = event.get("errorMessage");
        return error == null ? null : String.valueOf(error);
    }

    static String stopReasonOf(Map<String, Object> event) {
        if (!isAssistant(event)) {
            return null;
        }
        Object reason = ((Map<?, ?>) event.get("message")).get("stopReason");
        return reason == null ? null : String.valueOf(reason);
    }

    /** 助手消息里的模型报错（stopReason=error 时才有）；没有返回 null。 */
    static String modelErrorOf(Map<String, Object> event) {
        if (!isAssistant(event)) {
            return null;
        }
        Object error = ((Map<?, ?>) event.get("message")).get("errorMessage");
        return error == null ? null : String.valueOf(error);
    }

    /** 清单决定用哪个 provider：传了 thinking 档位的流走声明了推理能力的那个副本，pi 才会按档位显式发请求。 */
    private String modelRef(FlowToolManifest manifest, String modelId) {
        String provider = PiAgentInstaller.MODEL_PROVIDER
                + (manifest.hasThinkingLevel() ? PiAgentInstaller.NO_THINK_PROVIDER_SUFFIX : "");
        return provider + "/" + modelId;
    }

    /**
     * 一次运行里从 pi 事件流累积的状态：最终文本、工具调用、结束原因，以及没拿到完整结论时的说明。
     */
    static final class RunState {

        final CompletableFuture<Map<String, Object>> settled = new CompletableFuture<>();
        final StringBuilder finalText = new StringBuilder();
        final List<Map<String, Object>> toolCalls = new ArrayList<>();
        final AtomicReference<String> lastStopReason = new AtomicReference<>();
        final AtomicReference<String> compactionError = new AtomicReference<>();
        final AtomicReference<String> modelError = new AtomicReference<>();
        volatile long lastInputTokens = -1;
        volatile long lastOutputTokens = -1;
        volatile long lastReasoningTokens = -1;
        /** 最近一次模型侧输出的时间戳；0 = 还没有输出（停顿看门狗用）。 */
        volatile long lastModelActivityAt;
        /** 整轮会话累计（每条消息的 usage 相加）：用量看板按任务记账用，与「最后一次消息」的 last* 分开。 */
        volatile long totalInputTokens = 0;
        volatile long totalOutputTokens = 0;
        private final Consumer<Map<String, Object>> listener;
        /** 护栏审计/审批事件的汇（tool_audit / tool_audit_result / tool_approval_pending）；可空 = 不记。 */
        private final Consumer<Map<String, Object>> auditSink;

        RunState(Consumer<Map<String, Object>> listener) {
            this(listener, null);
        }

        RunState(Consumer<Map<String, Object>> listener, Consumer<Map<String, Object>> auditSink) {
            this.listener = listener;
            this.auditSink = auditSink;
        }

        void accept(Map<String, Object> event) {
            String type = String.valueOf(event.getOrDefault("type", ""));
            if ("agent_settled".equals(type)) {
                settled.complete(event);
            } else if ("message_update".equals(type)) {
                appendDelta(event, finalText);
                markModelActivity();
            } else if ("message_end".equals(type) && isAssistant(event)) {
                // message_end.message 是权威的完整消息：覆盖之前按增量拼出来的文本
                replaceFinalText(event, finalText);
                lastStopReason.set(stopReasonOf(event));
                recordUsage(event);
                markModelActivity();
                // 模型调用出错（鉴权失败、限流…）时 pi 照常「结束」：把原因记下来，别让调用方只看到空结果
                String error = modelErrorOf(event);
                if (error != null) {
                    modelError.set(error);
                } else {
                    // 网关卡顿一类的中途出错，pi 会把出错的那条从上下文里拿掉自己重试；后面的助手消息正常收尾，
                    // 说明已经翻篇，只认最后一条——否则整轮其实拿到了完整结论，日志和页面却还挂着那次出错（2026-12-21 真实栈）
                    modelError.set(null);
                }
            } else if ("tool_execution_start".equals(type) || "tool_execution_end".equals(type)) {
                toolCalls.add(event);
                markModelActivity();
            } else if (isCompactionEvent(type)) {
                // pi 自带的会话压缩：事件原样交给监听器展示；失败原因记下来，结束时说明白
                if (type.endsWith("_end") && compactionError(event) != null) {
                    compactionError.set(compactionError(event));
                }
            } else if ("tool_audit".equals(type) || "tool_audit_result".equals(type)
                    || "tool_approval_pending".equals(type)) {
                // 护栏审计/审批事件：只进审计汇（落库），不进界面事件流
                if (auditSink != null) {
                    auditSink.accept(event);
                }
                return;
            }
            notifyListener(listener, event);
        }

        /** 最近一次模型侧输出的时间（0 = 还没有任何输出）；停顿看门狗的两档判断都用它。 */
        long lastModelActivityAt() {
            return lastModelActivityAt;
        }

        private void markModelActivity() {
            lastModelActivityAt = System.currentTimeMillis();
        }

        private void recordUsage(Map<String, Object> event) {
            if (!(event.get("message") instanceof Map<?, ?> msg) || !(msg.get("usage") instanceof Map<?, ?> usage)) {
                return;
            }
            long in = longField(usage, "input", "input_tokens", "prompt_tokens");
            long out = longField(usage, "output", "output_tokens", "completion_tokens");
            long reason = longField(usage, "reasoning", "reasoning_tokens", "thinking_tokens");
            if (in >= 0) {
                lastInputTokens = in;
                totalInputTokens += in;
            }
            if (out >= 0) {
                lastOutputTokens = out;
                totalOutputTokens += out;
            }
            if (reason >= 0) {
                lastReasoningTokens = reason;
            }
        }

        private static long longField(Map<?, ?> map, String... keys) {
            for (String k : keys) {
                Object v = map.get(k);
                if (v instanceof Number n) {
                    return n.longValue();
                }
            }
            return -1;
        }

        /** 没拿到完整结论时的原因；正常结束返回 null。 */
        String note() {
            String error = modelError.get();
            if (error != null) {
                return "模型调用失败：" + error;
            }
            error = compactionError.get();
            if (error != null) {
                return "pi 会话压缩失败：" + error;
            }
            if ("length".equals(lastStopReason.get())) {
                String bodyHint = finalText.toString().isBlank() ? "没有产出正文" : "只拿到之前的正文";
                if (lastReasoningTokens > 0 && finalText.toString().isBlank()) {
                    return "模型最后一次回复没写完就被截断（stop=length，" + bodyHint
                            + "；思考消耗 " + lastReasoningTokens + " / 输出 " + lastOutputTokens
                            + " token，输入 " + lastInputTokens + " token），思考链耗尽了 maxTokens 输出上限";
                }
                if (lastOutputTokens > 0) {
                    return "模型最后一次回复没写完就被截断（stop=length，" + bodyHint
                            + "；输入 " + lastInputTokens + " token、输出 " + lastOutputTokens + " token）";
                }
                return "模型最后一次回复没写完就被截断（stop=length，" + bodyHint + "），可能触达输出上限或上下文窗口上限";
            }
            String reason = lastStopReason.get();
            boolean normalEnd = reason == null || "end".equals(reason) || "stop".equals(reason) || "end_turn".equals(reason);
            if (!normalEnd) {
                // 其它非正常收尾（max_turns / tool_error / error 等）也要把原因带回给调用方，
                // 否则上游只能看到一句「pi 会话未产出结果」，无法定位是循环上限还是工具故障
                return "pi 会话以 stopReason=" + reason + " 结束，没有产出完整结论";
            }
            return null;
        }

        PiResult result(String stopReason, boolean timedOut) {
            return new PiResult(finalText.toString(), List.copyOf(toolCalls), stopReason, timedOut, note(),
                    totalInputTokens > 0 ? totalInputTokens : null, totalOutputTokens > 0 ? totalOutputTokens : null);
        }

        /** 停顿/取消这类原因在事件流之外：原因由调用方给（note() 只从事件里推导）。 */
        PiResult result(String stopReason, boolean timedOut, String explicitNote) {
            return new PiResult(finalText.toString(), List.copyOf(toolCalls), stopReason, timedOut, explicitNote,
                    totalInputTokens > 0 ? totalInputTokens : null, totalOutputTokens > 0 ? totalOutputTokens : null);
        }
    }

    @PreDestroy
    public void shutdown() {
        for (PiProcess pi : live) {
            pi.kill();
        }
        live.clear();
    }
}
