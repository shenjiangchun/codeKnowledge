package com.huawei.hisi.runtime;

import com.huawei.hisi.agentcli.CliRunRequest;
import com.huawei.hisi.agentcli.CliRunResult;
import com.huawei.hisi.agentcli.PiCliAdapter;
import lombok.extern.slf4j.Slf4j;
import com.huawei.hisi.v8.V8Identity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真 LLM 执行器（v7.0 M2.9）：pi one-shot（无工具、关思考），按阶段拼提示词。
 *
 * <p>提示词带 issue 描述、最近评论和决策人在人工门的意见；阶段之间把上一步的产物传下去
 * （2026-12-14 真机实测：只给标题时，方案靠猜代码结构，规格里漏出工具调用标记，测试一步写着
 * 「无法判定」却被当成通过）。本执行器不能读写代码，{@link #canModifyCode()} 如实返回 false。</p>
 */
@Slf4j
public class PiChainExecutor implements ChainExecutor {

    /** 带进提示词的评论条数上限，以及单条评论、上一步产物的长度上限。 */
    static final int MAX_COMMENTS = 10;
    static final int MAX_COMMENT_CHARS = 1500;
    static final int MAX_STAGE_OUTPUT_CHARS = 6000;

    /** 模型自陈「没法执行」的说法：开发、测试两步出现即按失败处理，不能当成结论。 */
    private static final Pattern REFUSAL = Pattern.compile(
            "无法执行|无法判定|不能执行|无法运行|没有(?:提供)?(?:任何)?工具|no tools available|cannot execute",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private final PiCliAdapter pi;

    public PiChainExecutor(PiCliAdapter pi) {
        this.pi = pi;
    }

    @Override
    public String produce(String stage, ChainContext ctx) {
        String prompt = promptFor(stage, ctx);
        CliRunResult result = pi.run(CliRunRequest.of(prompt, workdirOf(ctx), CliRunRequest.DEFAULT_DEADLINE_MS));
        if (!result.ok()) {
            return "FAILED: " + result.error();
        }
        String output = result.output();
        String refusal = ("dev".equals(stage) || "test".equals(stage)) ? refusal(output) : null;
        return refusal == null ? output : "FAILED: 执行器没有工具，这一步没有真正执行——" + refusal;
    }

    /** 输出里自陈没法执行的那一句；没有返回 null。 */
    static String refusal(String output) {
        if (output == null) {
            return null;
        }
        Matcher matcher = REFUSAL.matcher(output);
        if (!matcher.find()) {
            return null;
        }
        int end = Math.min(output.length(), matcher.end() + 160);
        return output.substring(matcher.start(), end).replace('\n', ' ');
    }

    private Path workdirOf(ChainContext ctx) {
        if (ctx.codeRoot() != null && !ctx.codeRoot().isBlank()) {
            Path root = V8Identity.javaPath(ctx.codeRoot());
            if (Files.isDirectory(root)) {
                return root;
            }
        }
        return Path.of(System.getProperty("java.io.tmpdir"));
    }

    String promptFor(String stage, ChainContext ctx) {
        return promptFor(stage, ctx, false);
    }

    /**
     * @param readOnlyTools 这次带只读工具（能读项目代码、不能改文件）：环境说明相应改写，
     *                      要求先看代码再下结论。带工具的执行器给方案、规格、任务清单、答复这几步用它。
     */
    String promptFor(String stage, ChainContext ctx, boolean readOnlyTools) {
        Map<String, Object> state = ctx.state();
        // 给模型看的是 issue 编号（#15，和页面上的一致），不是库里自增的内部 id（实测里方案的标题和测试名都写成了「issue #73」）
        String issueRef = state.get("issueRef") == null || String.valueOf(state.get("issueRef")).isBlank()
                ? "#" + ctx.issueId() : String.valueOf(state.get("issueRef"));
        StringBuilder base = new StringBuilder("你是修复流水线里的执行 agent。issue ").append(issueRef)
                .append("：").append(ctx.title());
        if (ctx.description() != null && !ctx.description().isBlank()) {
            base.append("\n【issue 描述】\n").append(cut(ctx.description()));
        }
        if (ctx.comments() != null && !ctx.comments().isEmpty()) {
            base.append("\n【issue 上的评论（时间序，决策人的意见以此为准）】");
            for (String comment : ctx.comments()) {
                base.append("\n- ").append(cut(comment, MAX_COMMENT_CHARS));
            }
        }
        if (ctx.codeRoot() != null && !ctx.codeRoot().isBlank()) {
            base.append("\n【项目代码目录】").append(ctx.codeRoot());
        }
        base.append(readOnlyTools
                ? "\n【执行环境】你可以读项目代码（只读：read / grep / find，工作目录就是项目代码目录），但这次不能改文件、不能执行命令。"
                        + "下结论前先找到并读相关代码，引用真实的类名、方法名和文件路径；不要猜代码结构，拿不准的就说明拿不准。"
                : "\n【执行环境】你这次没有任何工具：不能读文件、不能执行命令，也不要输出工具调用标记。")
                .append("需要看代码或运行结果才能确定的内容，直接说明缺什么，不要猜代码结构。");
        if (state.get("skills") instanceof Map<?, ?> skills && !skills.isEmpty()) {
            base.append("\n本 agent 绑定的技能（按技能约束执行）：");
            for (Map.Entry<?, ?> entry : skills.entrySet()) {
                base.append("\n## ").append(entry.getKey()).append("\n").append(entry.getValue());
            }
        }
        String feedback = state.get("feedback") == null ? "" : String.valueOf(state.get("feedback"));
        return switch (stage) {
            case "plan" -> base + (feedback.isEmpty() ? "" : "\n上一版方案被驳回，原因：" + feedback + "\n必须逐条回应驳回原因。")
                    // 2026-12-15 真模型实测：方案照着仓库里的旧需求写、悄悄改掉了 issue 的验收标准（要「按 GBK 读出来」被写成「只支持 UTF-8」）。
                    // 强制先逐条对照 issue 的期望 / 验收，做不到的那一条必须单独交给决策人，不能自己定。
                    + "\n请产出修复方案（含定位与修复思路）。开头先写「验收对照」：【issue 描述】里的期望 / 验收有几条就列几行，"
                    + "每行写「issue 的要求 → 本方案怎么满足」；哪一条不满足、做不到，或者和仓库里的旧文档 / 旧需求冲突，"
                    + "写进「需要决策人确认的点」交决策人定——不要自行降低、改写或替换验收标准，也不要改成旧文档的说法。"
                    + "然后是定位、改法、验证办法、风险。直接给方案正文。";
            case "spec" -> base + "\n已确认方案：\n" + cut(String.valueOf(state.get("plan")))
                    + "\n请产出实现规格（Spec）。规格里的验收标准要覆盖 issue 描述里的每一条期望 / 验收，编号对应，不要少条、不要换说法。";
            case "tasks" -> base + "\n已确认方案：\n" + cut(String.valueOf(state.get("plan")))
                    + "\n规格：\n" + cut(String.valueOf(state.get("spec")))
                    + "\n请把规格拆成可执行任务清单。规格里的每一条验收标准都要有对应的任务（实现 + 测试），不要漏。";
            case "dev" -> base + "\n规格：" + cut(String.valueOf(state.get("spec")))
                    + "\n任务：" + cut(String.valueOf(state.get("tasks")))
                    + (feedback.isEmpty() ? "" : "\n上一轮失败原因：" + feedback)
                    + "\n请产出本轮代码改动。";
            case "test" -> base + "\n本轮代码改动：\n" + cut(String.valueOf(state.get("dev")))
                    + "\n请说明这次改动需要哪些测试、预期结果是什么。你不能实际执行测试：拿不到运行结果就写明「无法判定」，不要写成通过。";
            case "answer" -> base + "\n当前方案：\n" + cut(String.valueOf(state.get("plan")))
                    + "\n决策人追问：" + state.get("question")
                    + "\n请针对追问直接回答；需要看代码才能回答的部分，说明缺什么信息。";
            default -> base + "\n请继续。";
        };
    }

    private static String cut(String text) {
        return cut(text, MAX_STAGE_OUTPUT_CHARS);
    }

    private static String cut(String text, int limit) {
        if (text == null) {
            return "";
        }
        return text.length() <= limit ? text : text.substring(0, limit) + "…（已截断）";
    }

    @Override
    public String name() {
        return "pi";
    }

    /** 一次性文本生成，没有工具：不能读写代码，也不能运行测试。 */
    @Override
    public boolean canModifyCode() {
        return false;
    }
}
