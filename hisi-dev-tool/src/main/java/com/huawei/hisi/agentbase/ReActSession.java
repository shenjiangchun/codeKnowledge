package com.huawei.hisi.agentbase;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.piagent.ModelErrorClassifier;
import com.huawei.hisi.piagent.ModelFallbackChain;
import com.huawei.hisi.piagent.PiAgentInstaller;
import com.huawei.hisi.piagent.PiFlowClient;
import com.huawei.hisi.piagent.context.JsonPayload;
import com.huawei.hisi.ram.contract.SchemaValidator;
import com.huawei.hisi.ram.contract.ValidationResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 按 {@link AgentRegistry.ReactAgent} 声明装配并执行一次 pi 会话——统一入口下所有 ReAct agent 的公共执行方式。
 *
 * <p>装配内容全部来自声明：工具清单由 {@code flow} 键解析（PiFlowClient）、skill 由 {@code skills} 名解析到
 * pi 的 skills 目录（安装器启动时已同步）、契约由 {@code contractSchema} 校验。声明有契约时，输出不合契约
 * 就带着具体问题开新会话修正（最多 {@code repairRounds} 轮，修正轮里只改格式、不动结论——上下文预算与
 * 会话压缩由 PiFlowClient 统一处理，这里不管）。
 *
 * <p>自由文本 agent（{@code contractSchema} 为 null）不做任何解析，正文原样返回，由调用方决定怎么用。
 */
@Slf4j
@Component
public class ReActSession {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PiFlowClient pi;
    private final PiAgentInstaller installer;
    private final SchemaValidator validator;

    public ReActSession(PiFlowClient pi, PiAgentInstaller installer, SchemaValidator validator) {
        this.pi = pi;
        this.installer = installer;
        this.validator = validator;
    }

    /** 一次 ReAct 会话的结果：正文 + 已过契约的 JSON（自由文本 agent 时 {@code json} 为 null）。 */
    public record Result(String text, Map<String, Object> json, String note) {
        public static Result of(String text, Map<String, Object> json, String note) {
            return new Result(text, json, note);
        }
    }

    public Result run(AgentRegistry.ReactAgent agent, String sessionId, Path workdir,
                      String systemPrompt, String userPrompt,
                      Consumer<Map<String, Object>> eventSink, BooleanSupplier cancelled) {
        // skill 目录要等 pi 装好才同步出来，所以得先确认已安装，再解析 skill 路径；
        // 没就绪（后台安装中或装失败）就直接交给 pi 客户端报"pi 未就绪"，不去碰还不存在的目录
        installer.ensureReady();
        List<Path> skills = new ArrayList<>();
        for (String name : installer.ready() ? agent.skills() : List.<String>of()) {
            Path skill = installer.skillPath(name);
            if (java.nio.file.Files.isDirectory(skill)) {
                skills.add(skill);
            } else {
                log.warn("[ReActSession] skill 未同步到 pi 目录: {}（安装器启动时会同步，忽略即可）", name);
            }
        }
        PiFlowClient.PiResult first = runWithFallback(agent, sessionId, workdir, skills, systemPrompt, userPrompt,
                eventSink, cancelled);
        if (first.timedOut()) {
            return Result.of(first.finalText(), null, "pi 会话超时");
        }
        boolean lengthTruncatedEmpty = first.note() != null && first.finalText().isBlank()
                && first.note().contains("stop=length");
        if (first.note() != null && first.finalText().isBlank()
                && !(lengthTruncatedEmpty && agent.contractSchema() != null && agent.repairRounds() > 0)) {
            return Result.of("", null, first.note());
        }
        if (agent.contractSchema() == null) {
            return Result.of(first.finalText(), null, null);
        }

        String text = first.finalText();
        Map<String, Object> json = firstObject(text);
        String problem = lengthTruncatedEmpty
                ? first.note()
                : (json == null ? "输出不是 JSON" : contractProblem(json, agent.contractSchema()));
        for (int round = 0; problem != null && round < agent.repairRounds(); round++) {
            log.info("[ReActSession] agent={} 第 {} 轮修正：{}", agent.key(), round + 1, problem);
            PiFlowClient.PiResult repair = runWithFallback(agent, sessionId + "-fix" + (round + 1), workdir, skills,
                    systemPrompt, repairPrompt(text, problem, userPrompt), eventSink, cancelled);
            if ("cancelled".equals(repair.stopReason()) || "aborted".equals(repair.stopReason())) {
                return Result.of(repair.finalText(), json, "已取消");
            }
            if (repair.timedOut() || repair.finalText().isBlank()) {
                return Result.of(text, json, problem);
            }
            text = repair.finalText();
            json = firstObject(text);
            problem = json == null ? "输出不是 JSON" : contractProblem(json, agent.contractSchema());
        }
        if (problem != null) {
            return Result.of(text, json, problem);
        }
        return Result.of(text, json, null);
    }

    /**
     * 一次 pi 运行 + 同轮模型回退：结果按「模型服务不可用」分类（见 {@link ModelErrorClassifier}）时，
     * 按 {@link ModelFallbackChain} 的候选换模型重跑同一份提示词。换模型 = 新会话（-fb 后缀），
     * 原会话里已经落盘的文件改动保留，会话上下文不保留——与合约修复循环同一条路径。
     */
    private PiFlowClient.PiResult runWithFallback(AgentRegistry.ReactAgent agent, String sessionId, Path workdir,
                                                  List<Path> skills, String systemPrompt, String userPrompt,
                                                  Consumer<Map<String, Object>> eventSink, BooleanSupplier cancelled) {
        String primary = pi.primaryModelId();
        List<String> chain = ModelFallbackChain.candidates(primary, pi.fallbackConfig());
        List<Path> skillArgs = skills.isEmpty() ? null : skills;
        PiFlowClient.PiResult result = pi.run(agent.flow(), sessionId, workdir, skillArgs, systemPrompt, userPrompt,
                eventSink, cancelled);
        int tried = 1;
        while (ModelErrorClassifier.unavailable(result) && tried < chain.size()) {
            String next = chain.get(tried);
            log.info("[ReActSession] agent={} 模型不可用（{}），换 {} 重跑（候选 {}/{}）",
                    agent.key(), result.note(), next, tried, chain.size() - 1);
            PiFlowClient.notifyListener(eventSink,
                    PiFlowClient.modelFallbackEvent(agent.flow(), sessionId, chain.get(tried - 1), next, result.note()));
            result = pi.runWithModel(agent.flow(), sessionId + "-fb" + tried, workdir, skillArgs,
                    systemPrompt, userPrompt, eventSink, cancelled, next);
            tried++;
        }
        return result;
    }

    /** 契约校验的问题描述；符合契约返回 null。 */
    String contractProblem(Map<String, Object> json, String contractSchema) {
        ValidationResult result = validator.validate(contractSchema, json);
        return result.passed() ? null : "契约校验未过：" + result.missingFields() + result.violations();
    }

    /** 修正提示：带着具体的契约问题，在上一份输出基础上只修格式，不重查。 */
    static String repairPrompt(String previousOutput, String problem) {
        return repairPrompt(previousOutput, problem, null);
    }

    static String repairPrompt(String previousOutput, String problem, String originalUserPrompt) {
        String prev = previousOutput == null ? "" : previousOutput.trim();
        // 上一份输出为空或被截断（stop=length）时，带上精简后的原始任务上下文让模型直接输出紧凑 JSON，
        // 避免新修正会话拿不到需求原文与澄清历史而无从作答
        if (prev.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("你上一次的回答没有产出可用的输出。\n问题：").append(problem).append("\n\n")
                    .append("请精简思考过程，直接输出最终结果，要求：\n")
                    .append("1. 只输出一个紧凑的 JSON 对象，字段与系统提示词里的 schema 逐项一致；\n")
                    .append("2. 不要调用任何工具，不要重复冗长分析，不要输出 JSON 以外的任何文字或标记；\n")
                    .append("3. 直接基于下方任务上下文给出最终答案。");
            if (originalUserPrompt != null && !originalUserPrompt.isBlank()) {
                String excerpt = originalUserPrompt.length() > 3_000
                        ? originalUserPrompt.substring(0, 3_000) + "\n...(原始上下文已精简)..."
                        : originalUserPrompt;
                sb.append("\n\n任务上下文：\n").append(excerpt);
            }
            return sb.toString();
        }
        return "你上一次的输出没有通过契约校验。\n问题：" + problem + "\n\n"
                + "请在上一份输出基础上修正后重新输出，要求：\n"
                + "1. 只输出一个 JSON 对象，字段与系统提示词里的 schema 逐项一致；\n"
                + "2. 不要调用任何工具，不要输出 JSON 以外的任何文字、说明或标记；\n"
                + "3. 不改变已经得出的结论，只修格式与不符的字段。\n\n"
                + "上一份输出：\n" + prev;
    }

    /** 正文里第一个能解析成 JSON 对象的片段（最外层优先）；整段都不是时返回 null。 */
    public static Map<String, Object> firstObject(String text) {
        for (String candidate : JsonPayload.objectCandidates(text)) {
            try {
                Map<String, Object> parsed = MAPPER.readValue(candidate, new TypeReference<Map<String, Object>>() {});
                if (!parsed.isEmpty()) {
                    return parsed;
                }
            } catch (Exception ignored) {
                // 不是 JSON，试下一个片段
            }
        }
        return null;
    }
}
