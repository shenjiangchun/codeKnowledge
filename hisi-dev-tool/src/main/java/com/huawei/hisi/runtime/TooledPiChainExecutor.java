package com.huawei.hisi.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.piagent.FlowToolManifest;
import com.huawei.hisi.piagent.PiFlowClient;
import com.huawei.hisi.workbench.service.exec.CommandRunner;
import com.huawei.hisi.workbench.service.stage.DevelopStage;
import com.huawei.hisi.workbench.service.stage.E2eStage;
import com.huawei.hisi.workbench.service.stage.TestsStage;
import lombok.extern.slf4j.Slf4j;
import com.huawei.hisi.v8.V8Identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 带工具的执行器（批次 1 第一步，2026-12-15）：让团队链路真的干活。
 *
 * <p>方案、规格、任务清单、答复：带只读工具的 pi（{@code workbench-read}），先读代码再下结论。
 * 开发、测试两步：带工具的 pi（{@code workbench-dev}：读写文件、执行命令、图谱只读工具）在
 * worktreeBase 下的隔离开发目录里实现任务清单、写测试、编译（P0-5 起：{@code clone --shared} 项目主仓的
 * 独立副本，并行 run 互不可见，主仓全程只读）；平台自己复核编译、跑回归、提交到修复分支，
 * 交付时把分支引回主仓、带上分支/提交号/改动文件和回归结果，随后回收开发目录。
 * 用户的工作目录和现有分支全程不动，推送按设置（默认关）。
 *
 * <p>只出文字的那一半委托 {@link PiChainExecutor}：pi 用不了（没装、会话超时）时文字步骤退回无工具生成并说明。
 */
@Slf4j
public class TooledPiChainExecutor implements ChainExecutor {

    /** 只读推理用的流（读代码不改）与开发用的流（读写 + 执行命令）。 */
    static final String READ_FLOW = "workbench-read";
    static final String DEV_FLOW = FlowToolManifest.WORKBENCH_DEV;
    /** pi 报告完成后平台复核；不过就带着问题让它接着修，最多这么多轮。 */
    static final int VERIFY_ROUNDS = 2;
    private static final int COMPILE_TIMEOUT_MINUTES = 15;
    private static final int TEST_TIMEOUT_MINUTES = 30;
    private static final int DEPENDENCY_TIMEOUT_MINUTES = 15;
    /** 平台提交用的作者：不依赖本机有没有配 git 身份，评审时也一眼看得出是智能体提交的。 */
    static final String GIT_AUTHOR_NAME = "HiSi Bot";
    static final String GIT_AUTHOR_EMAIL = "hisi-bot@hisi.local";

    /** 测试源码：`src/test/java|kotlin|groovy/…`（仓库根或某个模块目录下都算），取括号里的测试类路径。 */
    private static final Pattern TEST_SOURCE =
            Pattern.compile("^(?:.*/)?src/test/(?:java|kotlin|groovy)/(.+)\\.(?:java|kt|groovy)$");
    private static final Pattern PY_TEST = Pattern.compile("(^|/)test_[^/]*\\.py$|(^|/)[^/]*_test\\.py$");
    private static final Map<String, String> STAGE_LABEL = Map.of(
            "plan", "方案", "spec", "规格", "tasks", "任务清单", "answer", "答复");

    private final PiChainExecutor text;
    private final PiFlowClient pi;
    private final Path worktreeBase;
    private final boolean isolateHome;
    private final boolean pushBranch;
    private final CommandRunner runner = new CommandRunner();

    public TooledPiChainExecutor(PiChainExecutor text, PiFlowClient pi, Path worktreeBase,
                                 boolean isolateHome, boolean pushBranch) {
        this.text = text;
        this.pi = pi;
        this.worktreeBase = worktreeBase;
        this.isolateHome = isolateHome;
        this.pushBranch = pushBranch;
    }

    @Override
    public String produce(String stage, ChainContext ctx) {
        return switch (stage) {
            case "dev" -> develop(ctx);
            case "test" -> regress(ctx);
            default -> reason(stage, ctx);
        };
    }

    @Override
    public String name() {
        return "pi（带工具）";
    }

    /** 能在修复分支的 worktree 里读写代码并运行测试。 */
    @Override
    public boolean canModifyCode() {
        return true;
    }

    @Override
    public String capability() {
        return "带工具：先读项目代码再出方案，在修复分支的 worktree 里改代码、写测试并运行回归；需要项目登记代码目录（git 仓库）";
    }

    // ──────────────────────────── 方案 / 规格 / 任务清单 / 答复 ────────────────────────────

    /** 带只读工具先读代码；项目没登记代码目录、或带工具的会话没完成时，退回不看代码的生成并在开头说明。 */
    private String reason(String stage, ChainContext ctx) {
        Path root = readingRoot(ctx);
        if (pi != null && root != null) {
            String sessionId = "team-" + ctx.issueId() + "-" + stage + "-" + shortId();
            ctx.report("先读代码再写" + STAGE_LABEL.getOrDefault(stage, stage));
            try {
                PiFlowClient.PiResult result = pi.run(READ_FLOW, sessionId, root, null, REASON_SYSTEM_PROMPT,
                        text.promptFor(stage, ctx, true), event -> reportTool(event, ctx), ctx::isCancelled);
                accumulateUsage(result, ctx);
                if (ctx.isCancelled()) {
                    return "FAILED: 任务已取消";
                }
                if (result.timedOut()) {
                    ctx.report("读代码的会话超时，这一步退回不看代码的生成");
                } else if (!isBlank(result.finalText())) {
                    return result.finalText();
                }
            } catch (IllegalStateException e) {
                ctx.report("带工具的会话起不来（" + e.getMessage() + "），这一步退回不看代码的生成");
            }
        }
        String plain = text.produce(stage, ctx);
        if (isBlank(plain) || plain.startsWith("FAILED:")) {
            return plain;
        }
        return "（这一步没有读代码：项目没有登记可用的代码目录，或带工具的会话没能完成；以下内容仅依据 issue 信息。）\n\n" + plain;
    }

    /** 把一次 pi 会话的 token 用量累计进现场（链引擎在任务完成时按基线差记账，供用量看板用）。 */
    private static void accumulateUsage(PiFlowClient.PiResult result, ChainContext ctx) {
        if (result == null || (result.totalInputTokens() == null && result.totalOutputTokens() == null)) {
            return;
        }
        Map<String, Object> state = ctx.state();
        long in = (state.get("usageIn") instanceof Number n ? n.longValue() : 0L)
                + (result.totalInputTokens() == null ? 0 : result.totalInputTokens());
        long out = (state.get("usageOut") instanceof Number n ? n.longValue() : 0L)
                + (result.totalOutputTokens() == null ? 0 : result.totalOutputTokens());
        state.put("usageIn", in);
        state.put("usageOut", out);
    }

    /** 读代码的目录：已有 worktree 就读它（带着本轮改动），否则读项目登记的代码目录。 */
    private Path readingRoot(ChainContext ctx) {
        String saved = text(ctx.state(), "worktree");
        if (!saved.isEmpty() && Files.isDirectory(Path.of(saved))) {
            return Path.of(saved);
        }
        String codeRoot = ctx.codeRoot();
        return isBlank(codeRoot) || !Files.isDirectory(V8Identity.javaPath(codeRoot)) ? null : V8Identity.javaPath(codeRoot);
    }

    // ──────────────────────────── 开发 ────────────────────────────

    private String develop(ChainContext ctx) {
        Path worktree;
        try {
            worktree = worktree(ctx);
        } catch (IllegalStateException | IOException e) {
            return "BLOCKED: " + e.getMessage();
        }
        String sessionId = "team-dev-" + ctx.issueId() + "-" + shortId();
        String headBefore = text(ctx.state(), "headBefore");
        Verification verify = Verification.problem("", List.of());
        PiFlowClient.PiResult result;
        try {
            for (int round = 0; ; round++) {
                ctx.report(round == 0
                        ? "智能体开始开发：在修复分支 " + text(ctx.state(), "branch") + " 的 worktree 里实现任务清单、写测试并编译"
                        : "平台复核没过，让智能体接着修（第 " + round + " 轮）：" + verify.followUp());
                result = session(ctx, sessionId, worktree, round == 0 ? devPrompt(ctx, worktree) : verify.followUp());
                if (ctx.isCancelled()) {
                    return "FAILED: 任务已取消";
                }
                if (result == null) {
                    return "FAILED: 开发会话被中止";
                }
                verify = verify(ctx, worktree, headBefore);
                if (verify.ok()) {
                    ctx.state().put("devChanged", verify.changed());
                    ctx.report("开发完成：改了 " + verify.changed().size() + " 个文件，编译通过");
                    return developedText(ctx, worktree, verify, result);
                }
                if (verify.fatal() != null) {
                    return "FAILED: " + verify.fatal();
                }
                if (round >= VERIFY_ROUNDS || result.timedOut()) {
                    break;
                }
            }
        } catch (IllegalStateException e) {
            log.error("[HiSiRuntime] issue={} 开发会话无法进行: {}", ctx.issueId(), e.getMessage());
            return "FAILED: 开发会话无法进行：" + e.getMessage();
        }
        ctx.report("开发没有完成：" + verify.followUp());
        return "FAILED: " + verify.followUp();
    }

    private PiFlowClient.PiResult session(ChainContext ctx, String sessionId, Path worktree, String message) {
        PiFlowClient.PiResult result = pi.run(DEV_FLOW, sessionId, worktree, null, DEV_SYSTEM_PROMPT, message,
                event -> reportTool(event, ctx), ctx::isCancelled);
        accumulateUsage(result, ctx);
        return "cancelled".equals(result.stopReason()) || "aborted".equals(result.stopReason()) ? null : result;
    }

    /** 一次复核：{@code ok} 表示可以进入回归；{@code fatal} 非空表示这次改动不采纳；其余带着 {@code followUp} 回去修。 */
    private record Verification(boolean ok, String fatal, String followUp, List<String> changed) {
        static Verification ok(List<String> changed) {
            return new Verification(true, null, "", changed);
        }

        static Verification fatal(String why) {
            return new Verification(false, why, why, List.of());
        }

        static Verification problem(String followUp, List<String> changed) {
            return new Verification(false, null, followUp, changed);
        }
    }

    /** 以 git 为准：提交历史不能动、必须真有改动、平台自己编译一遍（不信智能体的自述）。 */
    private Verification verify(ChainContext ctx, Path worktree, String headBefore) {
        if (!headBefore.equals(git(worktree, "rev-parse", "HEAD").trim())) {
            return Verification.fatal("智能体改变了 worktree 的提交历史（HEAD 已变化），这次改动不采纳");
        }
        List<String> changed = DevelopStage.changesIn(worktree);
        if (changed.isEmpty()) {
            return Verification.problem("worktree 里没有任何文件被修改。请按任务清单实际修改文件（用 edit / write 工具），不要只描述做法。",
                    List.of());
        }
        ctx.report("平台复核：改了 " + changed.size() + " 个文件，编译验证中");
        // 构建根：根目录能直接认出来就是它；认不出来（pom 只在子模块里、而且有好几个）按改动文件落在哪个模块里定
        Path buildRoot = CommandRunner.mavenBuildRootFor(worktree, changed);
        if (buildRoot == null) {
            ctx.report("认不出这是 Maven 项目的哪种布局，平台没有统一编译命令；由回归一步兜底");
            return Verification.ok(changed);
        }
        CommandRunner.Result compile = compile(worktree, buildRoot);
        if (compile.timedOut()) {
            return Verification.problem("平台复核编译超过 " + COMPILE_TIMEOUT_MINUTES + " 分钟没有结束。请检查是不是有命令在等待输入。",
                    changed);
        }
        if (!compile.ok()) {
            return Verification.problem("平台复核编译没有通过（" + CommandRunner.mavenCommandText(worktree, buildRoot)
                    + " -q test-compile），请修到通过。编译输出：\n" + tail(compile.output(), 4000), changed);
        }
        return Verification.ok(changed);
    }

    private CommandRunner.Result compile(Path worktree, Path buildRoot) {
        List<String> command = new ArrayList<>(CommandRunner.mavenCommand(worktree, buildRoot));
        command.add("-q");
        command.add("test-compile");
        return runner.run(worktree, command, null, COMPILE_TIMEOUT_MINUTES, TimeUnit.MINUTES, null, null);
    }

    private String developedText(ChainContext ctx, Path worktree, Verification verify, PiFlowClient.PiResult result) {
        StringBuilder out = new StringBuilder("开发完成：在修复分支 ").append(text(ctx.state(), "branch"))
                .append(" 的 worktree 里改了 ").append(verify.changed().size()).append(" 个文件（以 git 为准）：");
        for (String file : verify.changed()) {
            out.append("\n- ").append(file);
        }
        Path buildRoot = CommandRunner.mavenBuildRootFor(worktree, verify.changed());
        out.append("\n编译：").append(buildRoot != null
                ? "通过（" + CommandRunner.mavenCommandText(worktree, buildRoot) + " -q test-compile）"
                : "非 Maven 项目，没有统一编译命令");
        String self = result.finalText();
        if (!isBlank(self)) {
            out.append("\n智能体的说明：\n").append(cut(self, 2000));
        }
        return out.toString();
    }

    // ──────────────────────────── 回归 ────────────────────────────

    private enum Outcome { PASSED, FAILED, INCONCLUSIVE }

    private record Regression(Outcome outcome, String summary) {
    }

    /**
     * 跑本轮新增或修改的测试类（一个都没有就跑全量），外加被改动的生产代码对应的既有测试类。
     * 通过才进交付；跑不完不算通过也不拦交付，但会写在交付说明里。
     */
    private String regress(ChainContext ctx) {
        Path worktree;
        try {
            worktree = worktree(ctx);
        } catch (IllegalStateException | IOException e) {
            return "BLOCKED: " + e.getMessage();
        }
        List<String> changed = DevelopStage.changesIn(worktree);
        if (changed.isEmpty()) {
            return "FAILED: worktree 里没有任何改动，没有可回归的内容";
        }
        List<String> testFiles = changed.stream().filter(TooledPiChainExecutor::isTestFile).toList();
        // 构建根：根目录能直接认出来就是它；认不出来（仓库根没有 pom、带 pom 的子模块有好几个）按改动文件落在哪个模块里定
        Path buildRoot = CommandRunner.mavenBuildRootFor(worktree, changed);
        Regression regression;
        try {
            if (buildRoot != null) {
                regression = maven(ctx, worktree, buildRoot, testFiles, changed);
            } else if (CommandRunner.isPythonProject(worktree)) {
                regression = pytest(ctx, worktree, testFiles);
            } else if (CommandRunner.isNodeProject(worktree)) {
                regression = node(ctx, worktree);
            } else {
                regression = new Regression(Outcome.INCONCLUSIVE,
                        "项目不是 Maven / Python / Node 项目（或是认不出布局的 Maven 多模块仓库），平台没有对应的回归执行器，这次没有运行自动化回归；需要人工运行项目自己的测试确认");
            }
        } catch (RuntimeException e) {
            regression = new Regression(Outcome.INCONCLUSIVE, "回归执行器出错：" + e.getMessage());
        }
        dropPlatformNoise(ctx, worktree, changed);
        ctx.state().put("testSummary", regression.summary());
        return switch (regression.outcome()) {
            case PASSED -> "回归通过：" + regression.summary();
            case INCONCLUSIVE -> "回归未完成：" + regression.summary();
            default -> "FAILED: 回归未通过：" + regression.summary();
        };
    }

    private Regression maven(ChainContext ctx, Path worktree, Path buildRoot, List<String> deliveredTests,
                             List<String> changed) {
        TestsStage.deleteSurefireReports(worktree);
        List<String> command = new ArrayList<>(CommandRunner.mavenCommand(worktree, buildRoot));
        command.add("-q");
        command.add("test");
        String described = CommandRunner.mavenCommandText(worktree, buildRoot) + " -q test";
        // 本轮没有新增或修改测试时跑全量，全量本来就包含既有测试；只有挑着跑的时候才需要把既有测试带上
        List<String> related = deliveredTests.isEmpty()
                ? List.of() : relatedExistingTests(worktree, buildRoot, changed, deliveredTests);
        List<Path> testPaths = new ArrayList<>();
        List<String> classes = new ArrayList<>();
        List<String> deliveredClasses = new ArrayList<>();
        for (String file : deliveredTests) {
            String name = testClassName(file);
            if (name != null) {
                testPaths.add(worktree.resolve(file));
                classes.add(name);
                deliveredClasses.add(name);
            }
        }
        List<String> relatedClasses = new ArrayList<>();
        for (String file : related) {
            String name = testClassName(file);
            if (name != null) {
                testPaths.add(worktree.resolve(file));
                classes.add(name);
                relatedClasses.add(name);
            }
        }
        if (classes.isEmpty()) {
            described += "（本轮没有新增或修改测试文件，跑全量）";
        } else {
            String module = TestsStage.mavenModuleOf(worktree, buildRoot, testPaths);
            if (module != null) {
                command.add("-pl");
                command.add(module);
            }
            command.add("-Dtest=" + String.join(",", classes));
            // 聚合 pom 下别的模块里没有这几个测试类时不报错（单模块没有影响）
            command.add("-Dsurefire.failIfNoSpecifiedTests=false");
            described += " -Dtest=" + String.join(",", classes);
        }
        String isolatedHome = isolatedHomeOrNull(ctx, worktree);
        if (isolatedHome != null) {
            command.add("-DargLine=-Duser.home=" + isolatedHome);
        }
        ctx.report("运行：" + described + (isolatedHome == null ? "" : "（测试 JVM 用独立的 user.home）"));
        CommandRunner.Result result = runner.run(worktree, command, null, TEST_TIMEOUT_MINUTES, TimeUnit.MINUTES, null, null);
        if (result.timedOut()) {
            return new Regression(Outcome.INCONCLUSIVE,
                    "回归超过 " + TEST_TIMEOUT_MINUTES + " 分钟没有跑完，结果未知；需要人工运行确认（" + described + "）");
        }
        Map<String, Object> surefire = CommandRunner.surefireSummary(worktree, buildRoot);
        int tests = ((Number) surefire.getOrDefault("tests", 0)).intValue();
        int failures = ((Number) surefire.getOrDefault("failures", 0)).intValue();
        int errors = ((Number) surefire.getOrDefault("errors", 0)).intValue();
        String ran = classes.isEmpty() ? "全量" : describeTestClasses(deliveredClasses, relatedClasses);
        String summary = "运行 " + ran + "，用例 " + tests + " 条，失败 " + failures + "，错误 " + errors;
        if (result.ok() && tests > 0 && failures == 0 && errors == 0) {
            return new Regression(Outcome.PASSED, summary);
        }
        if (tests == 0) {
            return new Regression(Outcome.FAILED, summary
                    + "；没有执行到任何用例（测试类没被跑到，或测试代码编译失败）\n" + tail(result.output(), 3000));
        }
        return new Regression(Outcome.FAILED, summary + "；失败的用例：" + surefire.get("failed")
                + "\n" + tail(result.output(), 4000));
    }

    private Regression pytest(ChainContext ctx, Path worktree, List<String> testFiles) {
        List<String> command = new ArrayList<>(List.of("python", "-m", "pytest", "-q"));
        command.addAll(testFiles);
        String described = testFiles.isEmpty() ? "pytest（全量）" : "pytest " + String.join(" ", testFiles);
        ctx.report("运行：" + described);
        CommandRunner.Result result = runner.run(worktree, command, null, TEST_TIMEOUT_MINUTES, TimeUnit.MINUTES, null, null);
        if (result.timedOut()) {
            return new Regression(Outcome.INCONCLUSIVE, "回归超过 " + TEST_TIMEOUT_MINUTES + " 分钟没有跑完，结果未知；需要人工运行确认（" + described + "）");
        }
        if (result.exitCode() < 0 || result.output() != null && result.output().contains("No module named pytest")) {
            return new Regression(Outcome.INCONCLUSIVE, "回归没有跑起来（本机没装 pytest？）：" + tail(result.output(), 500));
        }
        String summary = "运行 " + described + "，退出码 " + result.exitCode();
        return result.ok()
                ? new Regression(Outcome.PASSED, summary + "：" + tail(result.output(), 300).strip())
                : new Regression(Outcome.FAILED, summary + "\n" + tail(result.output(), 4000));
    }

    /** Node 项目：worktree 是新检出的，依赖不在版本库里，先按锁文件装依赖，再跑 package.json 里的 test 脚本（整包）。 */
    private Regression node(ChainContext ctx, Path worktree) {
        String testScript = testScriptOf(worktree);
        if (testScript == null) {
            return new Regression(Outcome.INCONCLUSIVE,
                    "项目的 package.json 没有配置 test 脚本，平台不知道该怎么跑它的测试；这次没有运行自动化回归，需要人工运行确认");
        }
        if (!Files.isDirectory(worktree.resolve("node_modules")) && declaresNodeDependencies(worktree)) {
            Regression install = installNodeDependencies(ctx, worktree);
            if (install != null) {
                return install;
            }
        }
        String described = "npm test（" + testScript + "）";
        ctx.report("运行：" + described);
        CommandRunner.Result result = runner.run(worktree, List.of(CommandRunner.npm(), "test"), null,
                TEST_TIMEOUT_MINUTES, TimeUnit.MINUTES, null, null);
        if (result.timedOut()) {
            return new Regression(Outcome.INCONCLUSIVE, "回归超过 " + TEST_TIMEOUT_MINUTES + " 分钟没有跑完，结果未知；需要人工运行确认（" + described + "）");
        }
        if (result.exitCode() < 0) {
            return new Regression(Outcome.INCONCLUSIVE, "回归没有跑起来：" + tail(result.output(), 500));
        }
        String summary = "运行 " + described + "，退出码 " + result.exitCode();
        return result.ok()
                ? new Regression(Outcome.PASSED, summary + passCounts(result.output()))
                : new Regression(Outcome.FAILED, summary + "\n" + tail(result.output(), 4000));
    }

    /**
     * package.json 里有没有声明依赖（dependencies / devDependencies / peerDependencies / optionalDependencies 任一非空）。
     * 没有声明就不用装：2026-12-15 真模型实测，一个零依赖项目被平台 npm install 写出了一份 package-lock.json。
     */
    static boolean declaresNodeDependencies(Path worktree) {
        try {
            JsonNode pkg = new ObjectMapper().readTree(worktree.resolve("package.json").toFile());
            for (String field : List.of("dependencies", "devDependencies", "peerDependencies", "optionalDependencies")) {
                if (pkg.path(field).isObject() && pkg.path(field).size() > 0) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return true;   // 读不了 package.json：按有依赖处理，让后面的步骤如实报错
        }
    }

    private static final Pattern TEST_COUNT = Pattern.compile("(?m)^\\s*(?:[ℹi#]|info)\\s*(tests|pass|fail)\\s+(\\d+)\\s*$");

    /** node --test 结尾的统计（ℹ tests 21 / ℹ pass 21 / ℹ fail 0）；不是这个格式（别的测试框架）返回空串。 */
    static String passCounts(String output) {
        if (output == null) {
            return "";
        }
        Map<String, String> counts = new HashMap<>();
        Matcher matcher = TEST_COUNT.matcher(output);
        while (matcher.find()) {
            counts.put(matcher.group(1), matcher.group(2));
        }
        if (!counts.containsKey("tests") || !counts.containsKey("pass") || !counts.containsKey("fail")) {
            return "";
        }
        return "，用例 " + counts.get("tests") + " 条，通过 " + counts.get("pass") + " 条，失败 " + counts.get("fail") + " 条";
    }

    /**
     * 回归一步里平台自己带出来的改动不进交付：装依赖写出的锁文件、跑测试生成的文件。
     * 只处理这一步新冒出来的路径——智能体在这一步之前改过的文件原样保留。还原不了的记一条进度，不影响回归结论。
     */
    private void dropPlatformNoise(ChainContext ctx, Path worktree, List<String> agentChanges) {
        for (String path : DevelopStage.changesIn(worktree)) {
            if (agentChanges.contains(path)) {
                continue;
            }
            boolean tracked = !gitQuiet(worktree, "ls-files", "--error-unmatch", "--", path).isBlank();
            try {
                if (tracked) {
                    git(worktree, "checkout", "HEAD", "--", path);
                } else {
                    // 直接删文件：清掉整个未跟踪目录会连带删掉智能体放在同一个新目录里的文件
                    Path file = worktree.resolve(path);
                    Files.deleteIfExists(file);
                    pruneEmptyParents(worktree, file);
                }
                ctx.report("平台装依赖 / 跑测试带出来的改动不进交付，已还原：" + path);
            } catch (IllegalStateException | IOException e) {
                ctx.report("没能还原平台带出来的改动 " + path + "：" + e.getMessage());
            }
        }
    }

    /** 删掉文件后，把因此空出来的上级目录一并删掉（到 worktree 根为止）。 */
    private static void pruneEmptyParents(Path worktree, Path file) throws IOException {
        Path root = worktree.toAbsolutePath().normalize();
        for (Path dir = file.getParent(); dir != null && !dir.toAbsolutePath().normalize().equals(root)
                && Files.isDirectory(dir); dir = dir.getParent()) {
            try (Stream<Path> entries = Files.list(dir)) {
                if (entries.findAny().isPresent()) {
                    return;
                }
            }
            Files.deleteIfExists(dir);
        }
    }

    /** 按锁文件装依赖：有 pnpm-lock.yaml 用 pnpm，有 yarn.lock 用 yarn，否则 npm（有 package-lock 用 ci）。装不了返回说明，装好了返回 null。 */
    private Regression installNodeDependencies(ChainContext ctx, Path worktree) {
        String lock = Files.isRegularFile(worktree.resolve("pnpm-lock.yaml")) ? "pnpm"
                : Files.isRegularFile(worktree.resolve("yarn.lock")) ? "yarn"
                : Files.isRegularFile(worktree.resolve("package-lock.json")) ? "npm-ci" : "npm-install";
        List<String> command = switch (lock) {
            case "pnpm" -> List.of(npmBinary("pnpm"), "install", "--frozen-lockfile");
            case "yarn" -> List.of(npmBinary("yarn"), "install", "--frozen-lockfile");
            case "npm-ci" -> List.of(CommandRunner.npm(), "ci", "--no-audit", "--no-fund");
            default -> List.of(CommandRunner.npm(), "install", "--no-audit", "--no-fund");
        };
        ctx.report("worktree 里没有依赖，先安装：" + String.join(" ", command));
        CommandRunner.Result result = runner.run(worktree, command, null, DEPENDENCY_TIMEOUT_MINUTES, TimeUnit.MINUTES, null, null);
        if (result.timedOut()) {
            return new Regression(Outcome.INCONCLUSIVE, "安装依赖超过 " + DEPENDENCY_TIMEOUT_MINUTES + " 分钟没有完成，回归没有运行");
        }
        if (!result.ok()) {
            return new Regression(Outcome.INCONCLUSIVE, "依赖安装失败，回归没有运行：" + tail(result.output(), 500));
        }
        return null;
    }

    private static String npmBinary(String name) {
        return System.getProperty("os.name", "").toLowerCase().contains("win") ? name + ".cmd" : name;
    }

    /** package.json 里的 test 脚本；没有返回 null。 */
    static String testScriptOf(Path worktree) {
        try {
            JsonNode scripts = new ObjectMapper().readTree(worktree.resolve("package.json").toFile()).path("scripts");
            String test = scripts.path("test").asText(null);
            return test == null || test.isBlank() ? null : test;
        } catch (Exception e) {
            return null;
        }
    }

    private String isolatedHomeOrNull(ChainContext ctx, Path worktree) {
        if (!isolateHome) {
            return null;
        }
        try {
            return E2eStage.isolatedHome(worktree).toAbsolutePath().normalize().toString().replace('\\', '/');
        } catch (IOException e) {
            ctx.report("无法为测试 JVM 创建独立的 user.home，本次回归不隔离：" + e.getMessage());
            return null;
        }
    }

    // ──────────────────────────── 交付 ────────────────────────────

    /** 把 worktree 里的改动提交到修复分支（只提交 git 看到的改动文件）；拿不出改动或提交失败返回 null，原因写进现场。 */
    @Override
    public Delivery deliver(ChainContext ctx) {
        Map<String, Object> state = ctx.state();
        String saved = text(state, "worktree");
        if (saved.isEmpty()) {
            return null;
        }
        Path worktree = Path.of(saved);
        if (!Files.isDirectory(worktree)) {
            state.put("deliverProblem", "worktree 目录不存在：" + worktree);
            return null;
        }
        List<String> changed = DevelopStage.changesIn(worktree);
        if (changed.isEmpty()) {
            state.put("deliverProblem", "worktree 里没有任何改动");
            return null;
        }
        String branch = text(state, "branch");
        String repo = text(state, "repo");
        try {
            for (String file : changed) {
                git(worktree, "add", "-A", "--", file);
            }
            Path message = Files.createTempFile("hisi-commit-", ".txt");
            Files.writeString(message, commitMessage(ctx, state), StandardCharsets.UTF_8);
            git(worktree, "-c", "user.name=" + GIT_AUTHOR_NAME, "-c", "user.email=" + GIT_AUTHOR_EMAIL,
                    "commit", "-F", message.toString());
            String commit = git(worktree, "rev-parse", "HEAD").trim();
            String shortCommit = commit.substring(0, Math.min(8, commit.length()));
            ctx.report("已提交到 " + branch + "：" + shortCommit + "（" + changed.size() + " 个文件）");
            // P0-5：把修复分支引回项目主仓（本地 ref 传播，无网络无凭据）——
            // 后续迭代读主仓、负责人人工合入都能看到它。失败不阻塞交付（分支仍留在临时目录里）
            if (!repo.isEmpty()) {
                CommandRunner.Result backport = runner.run(worktree,
                        List.of("git", "push", "--quiet", repo, "refs/heads/" + branch + ":refs/heads/" + branch),
                        null, 2, TimeUnit.MINUTES, null, null);
                if (!backport.ok()) {
                    log.warn("[HiSiRuntime] 修复分支引回主仓失败（不阻塞交付）: {}", tail(backport.output(), 300));
                }
            }
            boolean pushed = false;
            String where = "提交 " + shortCommit + " 在本地仓库 " + repo + " 的分支 " + branch + " 上";
            String pushNote = "未推送（推送开关关闭）；" + where + "，开发目录已回收";
            if (pushBranch) {
                CommandRunner.Result push = runner.run(worktree, List.of("git", "push", "-u", "origin", branch),
                        null, 5, TimeUnit.MINUTES, null, null);
                pushed = push.ok();
                pushNote = pushed ? "已推送到 origin/" + branch
                        : "推送失败（" + where + "，可手动推送）：" + tail(push.output(), 300).strip();
                ctx.report(pushNote);
            }
            recycleWorktree(state, worktree);
            // 本链的 LLM 用量（各阶段累计在现场里）：交付时一并给出，链引擎记账到用量看板
            Long usageIn = state.get("usageIn") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
            Long usageOut = state.get("usageOut") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
            return new Delivery(branch, text(state, "baseBranch"), commit, changed, text(state, "worktree"),
                    text(state, "testSummary"), pushed, pushNote, usageIn, usageOut);
        } catch (IllegalStateException | IOException e) {
            state.put("deliverProblem", "提交失败：" + e.getMessage());
            log.warn("[HiSiRuntime] issue={} 提交失败: {}", ctx.issueId(), e.getMessage());
            return null;
        }
    }

    /**
     * 交付后回收开发目录：提交已经在修复分支上（分支已引回主仓），检出目录（连同编译产物、装进去的依赖）
     * 没有用了，不回收的话每派一次单就在磁盘上多留一份完整检出。只回收「这一轮提交了全部改动」的目录——
     * 没交付成的（失败、被拦、取消）目录原样保留，方便人去看智能体改了什么。回收失败不影响交付。
     * P0-5 起开发目录是独立的临时 clone：直接递归删除；主仓从头到尾没被写过，无需清理主仓引用。
     */
    private void recycleWorktree(Map<String, Object> state, Path worktree) {
        String repo = text(state, "repo");
        if (repo.isEmpty()) {
            return;   // 早于回收功能的现场没记仓库路径：不动它
        }
        try {
            deleteRecursively(worktree);
            state.remove("worktree");
            state.put("worktreeRecycled", true);
        } catch (IOException e) {
            log.warn("[HiSiRuntime] 开发目录没有回收成功，目录保留：{} {}", worktree, e.getMessage());
        }
    }

    /** 递归删除目录（P0-5 起开发目录是独立 clone，不是 git worktree，没有主仓引用要清理）。 */
    private void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // Windows 下 .git 对象文件带只读属性：清掉再删
                    try {
                        Files.setAttribute(p, "dos:readonly", false);
                    } catch (IOException ignored) {
                        // 非 Windows / 属性不支持：忽略，下面再试一次
                    }
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    private String commitMessage(ChainContext ctx, Map<String, Object> state) {
        String issueRef = text(state, "issueRef");
        String ref = issueRef.isEmpty() ? "#" + ctx.issueId() : issueRef;
        // 回归说明只取第一行：后面是测试输出（失败时带上下文），放进提交说明里既长又没法读
        String regression = text(state, "testSummary");
        int breakAt = regression.indexOf('\n');
        return "fix(" + ref + "): " + ctx.title() + "\n\n"
                + "HiSi 智能体为 issue " + ref + " 生成的修复。\n"
                + "- 回归：" + (breakAt < 0 ? regression : regression.substring(0, breakAt)) + "\n"
                + "- 方案、规格与任务清单见 issue 评论和任务转录\n";
    }

    // ──────────────────────────── worktree ────────────────────────────

    /**
     * 这一轮干活的 worktree：现场里有就复用；没有就从项目代码目录的当前分支建一个修复分支。
     * 建不了的原因（没登记代码目录、不是 git 仓库）抛 {@link IllegalStateException}，链引擎据此如实收尾。
     */
    Path worktree(ChainContext ctx) throws IOException {
        Map<String, Object> state = ctx.state();
        String saved = text(state, "worktree");
        if (!saved.isEmpty()) {
            Path existing = Path.of(saved);
            if (Files.isDirectory(existing)) {
                return existing;
            }
            state.remove("worktree");
        }
        String codeRoot = ctx.codeRoot();
        if (isBlank(codeRoot) || !Files.isDirectory(V8Identity.javaPath(codeRoot))) {
            throw new IllegalStateException("项目没有登记可用的代码目录，带工具的执行器无从下手。"
                    + "请在团队项目设置里登记代码目录（本机上的 git 仓库路径）后重新派发。");
        }
        Path repo = V8Identity.javaPath(codeRoot).toAbsolutePath().normalize();
        String base = gitQuiet(repo, "rev-parse", "--abbrev-ref", "HEAD").trim();
        if (base.isEmpty() || "HEAD".equals(base)) {
            throw new IllegalStateException("项目代码目录不是 git 仓库或 HEAD 游离，无法创建修复分支：" + repo);
        }
        // P0-5：项目配置的基线分支优先（项目设置里可填；留空 = 主仓 HEAD 分支）
        String configuredBase = text(state, "baseBranchConfig").trim();
        if (!configuredBase.isEmpty() && branchExists(repo, configuredBase)) {
            base = configuredBase;
        }
        String issueRef = text(state, "issueRef").replace("#", "");
        String branch = "fix/issue-" + (issueRef.isEmpty() ? ctx.issueId() : issueRef);
        String seed = text(state, "worktreeSeed");
        if (seed.isEmpty()) {
            seed = shortId();
        }
        // 同一个 issue 再派一次（上一轮已交付）时分支名已被占用：带上现场里的种子另起一个
        String wanted = branch;
        if (branchTaken(repo, wanted) || Files.exists(worktreeBase.resolve(safe(wanted)))) {
            wanted = branch + "-" + seed;
        }
        // P0-5（2026-12-18 拍板）：隔离开发目录——在 worktreeBase 下 clone --shared 主仓
        // （同机共享对象库，秒级、不重复占盘），分支只存在于这个临时 clone，主仓保持只读；
        // 交付时把分支引回主仓供后续迭代/合入看到。并行 run 之间互不可见、互不干扰。
        Path clone = worktreeBase.resolve(safe(wanted));
        Files.createDirectories(worktreeBase);
        git(worktreeBase, "clone", "--shared", "-b", base, repo.toString(), clone.toString());
        git(clone, "checkout", "-b", wanted);
        state.put("worktree", clone.toString());
        state.put("repo", repo.toString());
        state.put("branch", wanted);
        state.put("baseBranch", base);
        state.put("worktreeSeed", seed);
        state.put("headBefore", git(clone, "rev-parse", "HEAD").trim());
        ctx.report("已创建隔离开发目录（基于 " + base + "），修复分支 " + wanted + "：" + clone);
        return clone;
    }

    private boolean branchExists(Path repo, String branch) {
        return gitQuiet(repo, "rev-parse", "--verify", "--quiet", "refs/heads/" + branch).length() > 0;
    }

    private boolean branchTaken(Path repo, String branch) {
        return gitQuiet(repo, "rev-parse", "--verify", "--quiet", "refs/heads/" + branch).length() > 0;
    }

    // ──────────────────────────── 提示词 ────────────────────────────

    static final String REASON_SYSTEM_PROMPT = """
            你是团队修复流水线里的技术负责人，负责修复方案、实现规格、任务清单和答疑。工作目录就是项目代码目录，你可以读代码，但不能改。
            要求：
            - 下结论前先读相关代码（入口、调用链、现有测试），引用真实的类名、方法名和文件路径；
            - 方案要写清：问题在哪、为什么这么改、改哪几个文件、怎么验证、有什么风险；
            - 规格要写成可以直接照着实现的验收标准；任务清单每条都要落到具体文件；
            - 与 issue 描述、决策人评论冲突的地方以决策人为准，并指出冲突；
            - 【issue 描述】里的「期望」「验收」是这次修复的验收依据，方案必须逐条满足：方案开头先写「验收对照」，
              把 issue 的期望 / 验收逐条列出，每条写本方案怎么满足。仓库里的旧文档、旧需求、README、以前留下的修复分支或提交
              与本 issue 不一致时，一律以本 issue 为准（它是决策人最新的决定），并把这条冲突写进「需要决策人确认的点」；
              不要改成旧文档的说法，不要悄悄降低、改写或替换验收标准。确实做不到或认为不该做的某一条，单独列出来交决策人定，不要自行决定；
            - 只读项目源码，不要去翻 .git 目录（日志、对象、引用都不是源码，也做不了 git 命令）；需要看提交历史或别的分支时，在方案里说明想看什么；
            - 读不到或拿不准的内容直接说明，不要编造代码结构。
            直接输出正文（Markdown），不要输出工具调用标记。
            """;

    static final String DEV_SYSTEM_PROMPT = """
            你是资深工程师，在一个独立的 git worktree 里完成一个 issue 的修复开发。工作目录就是 worktree 根，只能修改这个目录里的文件。

            工作方式：
            - 先读任务清单涉及的文件，弄清现状再动手；不要凭猜测改代码。
            - 按任务清单逐项实现；改动尽量小，只改完成任务必需的部分，不重写无关代码。
            - 规格里的验收标准是验收依据：把它们落成自动化测试，放进项目现有的测试目录和测试体系（JUnit 5 / pytest 等），
              沿用项目已有的测试依赖与版本，不要臆造类和包。不要为了用例通过去削弱断言——要修的是实现代码。
            - 测试类的硬性规则：只通过被测类对外的入口验证（Java 直接 new 被测类或 MockMvcBuilders.standaloneSetup）；
              不要用反射查私有字段，不要假设类里某个依赖字段存在，不要为了注入 mock 去改被测类的构造器或可见性；
              不确定的类型先用 grep / find 找到再 read，只用项目里真实存在的类型。
            - 需要调用关系（谁调用了要改的方法、入口在哪）时先用图谱只读工具（kg_callees_tree / kg_root_entries / kg_method_detail）；
              图谱里查不到（这个仓库没建图、或查出来是空的）就直接 grep / read 源码，不要反复查、不要把空的查询结果当成「没人调用」的结论。
            - 每完成一部分就编译验证（命令见任务说明），编译不过就修到通过；新增的测试要实际跑一遍确认通过。
            - 不要执行任何 git 写操作（add / commit / push / checkout / reset / stash / branch 等）——提交由平台完成；
              可以用 git status、git diff 查看自己的改动。
            - 不要启动服务，不要运行需要外部依赖（数据库、网络服务）的命令；不要安装依赖，除非任务清单明确要求。
            - 不要修改 worktree 之外的任何文件。

            全部完成后，最后一条消息只输出一个 JSON 对象（不要代码围栏、不要其它文字）：
            {"summary": "一句话说明做了什么", "files": ["改动的文件"], "tests": ["新增或修改的测试"], "compile": "passed | failed", "notes": "没做完或需要人确认的事"}
            """;

    /** 任务说明：issue、已确认的方案与规格、任务清单、技能、编译命令、项目现状、上一轮没通过的原因。 */
    static String devPrompt(ChainContext ctx, Path worktree) {
        Map<String, Object> state = ctx.state();
        StringBuilder user = new StringBuilder();
        user.append("issue ").append(text(state, "issueRef").isEmpty() ? "#" + ctx.issueId() : text(state, "issueRef"))
                .append("：").append(ctx.title()).append('\n');
        if (!isBlank(ctx.description())) {
            user.append("\n【issue 描述】\n").append(cut(ctx.description(), 4000));
        }
        if (ctx.comments() != null && !ctx.comments().isEmpty()) {
            user.append("\n【issue 上的评论（时间序，决策人的意见以此为准）】");
            for (String comment : ctx.comments()) {
                user.append("\n- ").append(cut(comment, 1500));
            }
        }
        user.append("\n【已确认的修复方案】\n").append(cut(text(state, "plan"), 8000));
        user.append("\n【实现规格】\n").append(cut(text(state, "spec"), 8000));
        user.append("\n【任务清单】\n").append(cut(text(state, "tasks"), 6000));
        user.append("\n【项目代码目录】worktree：").append(worktree)
                .append("（修复分支 ").append(text(state, "branch")).append("，基于 ").append(text(state, "baseBranch"))
                .append("；只改这里的文件）\n");
        if (state.get("skills") instanceof Map<?, ?> skills && !skills.isEmpty()) {
            user.append("\n【绑定的技能（按技能约束执行）】");
            for (Map.Entry<?, ?> entry : skills.entrySet()) {
                user.append("\n## ").append(entry.getKey()).append("\n").append(entry.getValue());
            }
        }
        String gaps = CommandRunner.testSetupGaps(worktree);
        if (!gaps.isEmpty()) {
            user.append("\n【项目缺测试基础设施，必须补上】\n").append(gaps)
                    .append("做法：依赖插在 </dependencies> 之前（pom 里没有 <dependencies> 就新建一个）；")
                    .append("插件放在 <build><plugins> 里，没有 <build> 就在 </project> 之前新建。\n");
        }
        String springNote = CommandRunner.springContextNote(worktree);
        if (!springNote.isEmpty()) {
            user.append("\n【项目现状（测试类必须遵守）】\n").append(springNote);
        }
        if (CommandRunner.isMavenProject(worktree)) {
            user.append("\n【编译验证命令（主代码和测试代码一起编译，完成后必须通过）】")
                    .append(CommandRunner.mavenCommandText(worktree)).append(" -q test-compile\n");
        } else if (!CommandRunner.mavenModulesIn(worktree).isEmpty()) {
            // 仓库根没有 pom、带 pom 的子模块有好几个（多模块仓库没有聚合 pom）：改哪个模块就在那个模块上编译、跑测试
            List<String> modules = CommandRunner.mavenModulesIn(worktree).stream()
                    .map(m -> worktree.toAbsolutePath().normalize().relativize(m.toAbsolutePath().normalize()).toString().replace('\\', '/'))
                    .toList();
            user.append("\n【编译验证命令】仓库根没有 pom.xml，带 pom.xml 的模块有：").append(String.join("、", modules))
                    .append("。任务清单要改的代码在哪个模块里，就在仓库根目录执行：mvn -f <模块目录>/pom.xml -q test-compile（完成后必须通过）；")
                    .append("跑测试用同一条命令把 test-compile 换成 test -Dtest=<测试类名> -Dsurefire.failIfNoSpecifiedTests=false。交付后平台按同一个模块复核编译和回归。\n");
        } else if (CommandRunner.isPythonProject(worktree)) {
            user.append("\n【测试命令】python -m pytest -q\n");
        } else if (CommandRunner.isNodeProject(worktree)) {
            user.append("\n【测试命令】").append(CommandRunner.npm()).append(" test（package.json 里的 test 脚本）；worktree 里没有依赖时先 ")
                    .append(CommandRunner.npm()).append(" install\n");
        }
        String feedback = text(state, "feedback");
        if (!feedback.isEmpty()) {
            user.append("\n【需要解决的问题（上一轮没通过，在现有改动的基础上继续修）】\n").append(cut(feedback, 6000)).append('\n');
        }
        return user.toString();
    }

    // ──────────────────────────── 工具 ────────────────────────────

    /** pi 的工具调用写进进度（只记工具名与对象，不记内容）。 */
    static void reportTool(Map<String, Object> event, ChainContext ctx) {
        if (!"tool_execution_start".equals(String.valueOf(event.get("type")))) {
            return;
        }
        String target = "";
        if (event.get("args") instanceof Map<?, ?> args) {
            for (String key : List.of("path", "file_path", "command", "pattern", "query")) {
                if (args.get(key) != null) {
                    target = String.valueOf(args.get(key));
                    break;
                }
            }
        }
        String brief = target.replace('\n', ' ');
        ctx.report("智能体 " + event.getOrDefault("toolName", "?")
                + (brief.isEmpty() ? "" : " " + brief.substring(0, Math.min(90, brief.length()))));
    }

    static boolean isTestFile(String path) {
        return TEST_SOURCE.matcher(path).matches() || PY_TEST.matcher(path).find();
    }

    /** 生产代码：`src/main/java|kotlin|groovy/…` */
    static final Pattern MAIN_SOURCE =
            Pattern.compile("^(?:.*/)?src/main/(?:java|kotlin|groovy)/(.+)\\.(?:java|kt|groovy)$");
    /** 既有测试类的文件名：以 Test / Tests / IT 结尾 */
    static final Pattern TEST_CLASS_FILE = Pattern.compile(".*(?:Test|Tests|IT)\\.(?:java|kt|groovy)$");
    /** 找测试源码时不进这些目录：构建输出、依赖、版本库里也有 .java，但不是仓库里的测试 */
    private static final Set<String> SKIPPED_DIRS = Set.of(
            "target", "build", "out", ".git", "node_modules", ".idea", "dist");
    /** 回归时最多带上多少个「被改动代码对应的既有测试类」；再多说明类名太泛（比如改了个 Base 类），后面交给人判断 */
    static final int MAX_RELATED_TESTS = 40;

    /**
     * 被改动的生产代码对应的既有测试类（仓库里原来就有的，不是这轮交付的）：{@code Foo.java} → 测试源码里
     * 以 Foo 开头、以 Test / Tests / IT 结尾的类（FooTest、FooControllerTest、FooServiceTest…）。
     * 只按类名对应，宁多勿漏：智能体改坏了已有测试时，平台的回归要能发现。
     * 只在 {@code searchRoot}（这次 mvn 在哪个目录跑）下面找：别的模块里的测试这一次 mvn 跑不到，列出来也是空话。
     * 返回相对仓库根的路径（/ 分隔），按路径排序。
     */
    static List<String> relatedExistingTests(Path worktree, Path searchRoot, List<String> changed,
                                             List<String> deliveredTests) {
        Set<String> produced = new TreeSet<>();
        for (String file : changed) {
            Matcher m = MAIN_SOURCE.matcher(file);
            if (!m.matches()) {
                continue;
            }
            String name = m.group(1);
            int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            String simple = slash < 0 ? name : name.substring(slash + 1);
            // 内部类文件 Outer$Inner.java：测它的类名一般还是以外部类开头
            int dollar = simple.indexOf('$');
            if (dollar > 0) {
                simple = simple.substring(0, dollar);
            }
            if (simple.length() >= 3) {
                produced.add(simple);
            }
        }
        if (produced.isEmpty()) {
            return List.of();
        }
        Set<String> delivered = new HashSet<>(deliveredTests);
        List<String> hits = new ArrayList<>();
        try {
            Files.walkFileTree(searchRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    Path fileName = dir.getFileName();
                    return !dir.equals(searchRoot) && fileName != null && SKIPPED_DIRS.contains(fileName.toString())
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String rel = worktree.relativize(file).toString().replace('\\', '/');
                    if (delivered.contains(rel) || !TEST_SOURCE.matcher(rel).matches()
                            || !TEST_CLASS_FILE.matcher(rel).matches()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = testClassName(rel);
                    if (name != null && produced.stream().anyMatch(name::startsWith)) {
                        hits.add(rel);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return List.of();
        }
        hits.sort(Comparator.naturalOrder());
        return hits.size() > MAX_RELATED_TESTS ? hits.subList(0, MAX_RELATED_TESTS) : hits;
    }

    /**
     * 回归说明里「运行了哪些测试类」那一段：交付的测试和带上的既有测试分开写，
     * 评审的人一眼看得出平台除了智能体自己写的测试还跑了什么。
     */
    static String describeTestClasses(List<String> delivered, List<String> related) {
        if (related.isEmpty()) {
            return delivered.size() + " 个测试类（" + String.join("、", delivered) + "）";
        }
        return (delivered.size() + related.size()) + " 个测试类（本轮新增或修改 " + delivered.size() + " 个："
                + String.join("、", delivered) + "；被改动代码对应的既有测试 " + related.size() + " 个："
                + String.join("、", related) + "）";
    }

    /** 测试文件路径取测试类的简单名（Maven 的 -Dtest 认简单名）；不是测试源码返回 null。 */
    static String testClassName(String path) {
        Matcher matcher = TEST_SOURCE.matcher(path);
        if (!matcher.matches()) {
            return null;
        }
        String name = matcher.group(1);
        int slash = name.lastIndexOf('/');
        return slash < 0 ? name : name.substring(slash + 1);
    }

    private String git(Path dir, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        CommandRunner.Result result = runner.run(dir, command, null, 5, TimeUnit.MINUTES, null, null);
        if (!result.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败：" + tail(result.output(), 400).strip());
        }
        return result.output() == null ? "" : result.output();
    }

    /** 失败不算错的探测命令：输出为空表示没查到。 */
    private String gitQuiet(Path dir, String... args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        CommandRunner.Result result = runner.run(dir, command, null, 2, TimeUnit.MINUTES, null, null);
        return result.ok() && result.output() != null ? result.output() : "";
    }

    private static String safe(String branch) {
        return branch.replace('/', '-');
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String text(Map<String, Object> state, String key) {
        Object value = state.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }

    private static String cut(String text, int limit) {
        if (text == null) {
            return "";
        }
        return text.length() <= limit ? text : text.substring(0, limit) + "…（已截断）";
    }

    private static String tail(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : "…（截断）\n" + text.substring(text.length() - max);
    }
}
