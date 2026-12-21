package com.huawei.hisi.workbench.service.stage;

import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.exec.CommandRunner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 阶段 6 · 用例回归：执行 Spec 阶段确定的 repro / unit 用例所在的测试类。
 *
 * <p>用例清单取自 Spec 产物（按名取，不依赖上一个阶段）。Spec 里没有可执行的回归用例时明确失败——
 * 没跑任何测试不能算通过。Java 项目按用例的落点找到测试类，跑这些类；找不到就跑全量。
 * 结果解析 surefire 报告；只要退出码非 0、有失败/错误、或一个用例都没执行到，就算未通过。
 */
@Slf4j
@Component
public class TestsStage implements StageHandler {

    private final CommandRunner runner = new CommandRunner();

    /**
     * 回归阶段的测试 JVM 是否使用独立的 user.home（与 E2E 服务启动共用一个开关）。
     * 被测项目的测试依赖真实 home 下的凭据或配置时可以关掉。
     */
    @Value("${workbench.fix.e2e.isolate-home:true}")
    private boolean isolateHome = true;

    /**
     * 回归要不要跑项目全量测试：{@code auto}（默认，构建根下的测试类不超过 {@link #fullSuiteMaxClasses} 就跑全量）/
     * {@code always} / {@code never}。只跑 Spec 点名的新测试类不够：2026-12-19 真机，修复把一条现有的
     * {@code @SpringBootTest} 契约测试降级成了 standalone，回归只跑了新写的「断言启动类已删除」的测试，照样通过。
     */
    @Value("${workbench.fix.tests.full-suite:auto}")
    private String fullSuite = "auto";

    /** {@code auto} 模式下跑全量的测试类数上限（全量太慢的大项目退回「Spec 用例 + 改动涉及的现有测试」）。 */
    @Value("${workbench.fix.tests.full-suite-max-classes:100}")
    private int fullSuiteMaxClasses = 100;

    @Override
    public String key() {
        return "tests";
    }

    @Override
    public StageOutcome execute(StageContext ctx) {
        Path worktree = Path.of(ctx.run().getWorktreePath());
        List<Map<String, Object>> cases = testCases(ctx.artifact("spec"), "repro", "unit");
        if (cases.isEmpty()) {
            ctx.publish("tests", Map.of("passed", false, "reason", "Spec 未定义 repro/unit 用例"));
            ctx.log("Spec 未定义 repro/unit 用例，回归无从执行");
            return StageOutcome.failed("Spec 未定义 repro/unit 用例，回归无从执行");
        }
        ctx.log("执行 Spec 确定的回归用例：" + cases.size() + " 条（repro/unit）");

        Map<String, Object> output = new LinkedHashMap<>();
        boolean allPassed;
        // 仓库根没有 pom、带 pom 的子模块有好几个的 Maven 多模块布局（本工具自己的仓库就是这样）：
        // 按这一轮改动的文件落在哪个模块里定构建根，团队链同款修法（2026-12-16 真机 wb-autofix 在这里失败过）
        boolean mavenProject = CommandRunner.isMavenProject(worktree);
        Path mavenBuildRoot = mavenProject ? CommandRunner.mavenBuildRoot(worktree)
                : CommandRunner.mavenBuildRootFor(worktree, DevelopStage.changesIn(worktree));
        if (mavenProject || mavenBuildRoot != null) {
            Map<Boolean, List<String>> targets = classTargets(cases);
            List<String> classes = targets.get(true);
            if (!targets.get(false).isEmpty()) {
                ctx.log("Spec 用例的 target 不是测试类名，不按测试类定位：" + String.join("、", targets.get(false)));
            }
            List<Path> testFiles = new ArrayList<>();
            List<String> missingClasses = new ArrayList<>();
            for (String className : classes) {
                Path file = CommandRunner.resolveTestSource(worktree, className);
                if (file != null) {
                    testFiles.add(file);
                } else {
                    missingClasses.add(className);
                }
            }
            // 修复动过的现有测试类也要跑：它们被改坏了（断言被削弱、依赖被删）光跑新测试类看不出来
            List<Path> touchedTests = new ArrayList<>();
            for (String file : DevelopStage.modifiedExistingFiles(worktree)) {
                Path resolved = worktree.resolve(file);
                if (file.endsWith(".java") && isTestSource(file) && Files.isRegularFile(resolved)
                        && !testFiles.contains(resolved)) {
                    touchedTests.add(resolved);
                }
            }
            List<Path> runFiles = new ArrayList<>(testFiles);
            runFiles.addAll(touchedTests);
            boolean located = !classes.isEmpty() && testFiles.size() == classes.size();
            boolean runWholeSuite = runFullSuite(mavenBuildRoot);
            List<String> command = new ArrayList<>(CommandRunner.mavenCommand(worktree, mavenBuildRoot));
            command.add("-q");
            command.add("test");
            String module = null;
            String described;
            if (runWholeSuite) {
                described = CommandRunner.mavenCommandText(worktree, mavenBuildRoot) + " -q test（全量：构建根下 "
                        + countTestClasses(mavenBuildRoot) + " 个测试类" + (located ? "" : "；Spec 用例的测试类未能全部定位："
                        + testFiles.size() + "/" + classes.size()) + "）";
            } else if (located) {
                module = mavenModuleOf(worktree, mavenBuildRoot, runFiles);
                if (module != null && !module.isBlank()) {
                    command.add("-pl");
                    command.add(module);
                }
                // 跑整个测试类：方法名以 Spec 为准未必和生成的一致，类级通过/失败足够判定
                List<String> names = new ArrayList<>(simpleNames(classes));
                for (Path touched : touchedTests) {
                    names.add(touched.getFileName().toString().replaceFirst("\\.java$", ""));
                }
                command.add("-Dtest=" + String.join(",", names));
                command.add("-Dsurefire.failIfNoSpecifiedTests=false");
                described = CommandRunner.mavenCommandText(worktree, mavenBuildRoot) + " -q test -Dtest=" + String.join(",", names)
                        + (module == null ? "" : " -pl " + module)
                        + (touchedTests.isEmpty() ? "" : "（含修复改动过的 " + touchedTests.size() + " 个现有测试类）");
            } else {
                described = CommandRunner.mavenCommandText(worktree, mavenBuildRoot) + " -q test（用例的测试类未能全部定位："
                        + testFiles.size() + "/" + classes.size() + "，跑全量）";
            }
            // surefire fork 出来的测试 JVM 用独立的 user.home：有的项目（比如本工具自己的旧版本）的测试会启动完整的
            // 应用上下文，连的是 ~/.xxx 下开发者的真实库和定时任务；Maven 本身不受影响，仍用真实的 ~/.m2
            String isolatedHome = isolateHome ? isolatedHomeOrNull(worktree, ctx) : null;
            if (isolatedHome != null) {
                command.add("-DargLine=-Duser.home=" + isolatedHome);
                described += "（测试 JVM 使用独立的 user.home，不读写开发者的真实数据）";
            }
            ctx.log("运行：" + described);
            // 统计是读 surefire 报告文件得出的：先清掉上一轮留下的报告，否则旧结果会混进这一轮
            deleteSurefireReports(worktree);
            CommandRunner.Result result = runner.run(worktree, command, ctx::log, 20, TimeUnit.MINUTES, null, null);

            Map<String, Object> surefire = CommandRunner.surefireSummary(worktree, mavenBuildRoot);
            int tests = ((Number) surefire.getOrDefault("tests", 0)).intValue();
            int failures = ((Number) surefire.getOrDefault("failures", 0)).intValue();
            int errors = ((Number) surefire.getOrDefault("errors", 0)).intValue();
            // Spec 用例的测试类没被写出来，等于那些用例没执行：即使现有的都通过也不能算通过
            allPassed = result.ok() && tests > 0 && failures == 0 && errors == 0 && missingClasses.isEmpty();

            output.put("runner", "maven");
            output.put("command", described);
            output.put("testClasses", Map.of("ran", testFiles.size(), "missing", missingClasses));
            output.put("touchedTestClasses", touchedTests.stream()
                    .map(p -> p.getFileName().toString().replaceFirst("\\.java$", "")).toList());
            output.put("fullSuite", runWholeSuite);
            output.put("surefire", surefire);
            output.put("exitCode", result.exitCode());
            output.put("timedOut", result.timedOut());
            // 回到开发时模型要看的失败现场
            output.put("outputTail", tail(result.output(), 6000));
            if (tests == 0) {
                output.put("reason", "没有执行到任何测试用例：Spec 用例的测试类没有被跑到。可能的原因：测试类文件不存在或类名与用例落点不一致；"
                        + "pom.xml 没有声明 maven-surefire-plugin 3.x（Maven 3.8 自带的 2.12.4 不支持 JUnit 5）；项目没有测试依赖");
            } else if (!missingClasses.isEmpty()) {
                output.put("reason", "Spec 用例的测试类没有创建出来（src/test/java 下找不到）：" + missingClasses
                        + "；请按 Spec 的落点新建这些测试类并写入对应用例");
            }
            ctx.log("用例 " + tests + "，失败 " + failures + "，错误 " + errors + "，退出码 " + result.exitCode());
        } else if (CommandRunner.isPythonProject(worktree)) {
            List<String> targets = new ArrayList<>(cases.stream()
                    .map(c -> String.valueOf(c.getOrDefault("target", "")))
                    .map(TestsStage::classNameOf)
                    .filter(t -> !t.isBlank())
                    .distinct()
                    .toList());
            // 修复动过的现有测试文件一并跑（同 Maven 分支）
            for (String file : DevelopStage.modifiedExistingFiles(worktree)) {
                if ((file.endsWith("_test.py") || file.contains("/test_") || file.startsWith("test_"))
                        && !targets.contains(file)) {
                    targets.add(file);
                }
            }
            List<String> command = new ArrayList<>(List.of("python", "-m", "pytest", "-q"));
            command.addAll(targets);
            CommandRunner.Result result = runner.run(worktree, command, ctx::log, 20, TimeUnit.MINUTES, null, null);
            allPassed = result.ok();
            output.put("runner", "pytest");
            output.put("exitCode", result.exitCode());
            output.put("timedOut", result.timedOut());
            output.put("outputTail", tail(result.output(), 6000));
        } else {
            List<Path> candidates = CommandRunner.mavenModulesIn(worktree);
            String why = candidates.size() > 1
                    ? "仓库根没有 pom.xml，一级子目录里有 " + candidates.size() + " 个 pom（" + candidates.stream()
                            .map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.joining("、"))
                            + "），无法确定在哪一个里回归；请在仓库根放聚合 pom，或把待修代码所在的模块单独作为项目目录"
                    : "项目语言没有对应的回归执行器";
            ctx.publish("tests", Map.of("passed", false, "reason", "不支持的构建工具"));
            ctx.log(why);
            return StageOutcome.failed("不支持的构建工具，无法执行回归（只有 Maven 与 pytest 有回归执行器）：" + why);
        }

        output.put("passed", allPassed);
        ctx.publish("tests", output);
        if (allPassed) {
            ctx.log("回归通过");
            return StageOutcome.done(output);
        }
        String reason = String.valueOf(output.getOrDefault("reason", "用例回归未通过"));
        return StageOutcome.retry(output, reason);
    }

    /** 用例落点 {@code com.example.FooTest#method} 取类名部分；只有名字没有包的写法不当成类。 */
    /**
     * Spec 的 repro / unit 用例的 target 里，像测试类名的和不像的分开。
     * 2026-12-21 真机：Spec 把接口式的用例（「POST /users」）写进了 unit 用例的 target——它不是测试类名，以前会带着空格去拼
     * 源码路径，Windows 上整个阶段抛 InvalidPathException。不像类名的只记一笔、不拿去定位（定位不全时会走全量）。
     */
    static Map<Boolean, List<String>> classTargets(List<Map<String, Object>> cases) {
        return cases.stream()
                .map(c -> String.valueOf(c.getOrDefault("target", "")))
                .map(TestsStage::classNameOf)
                .filter(t -> t.contains("."))
                .distinct()
                .collect(java.util.stream.Collectors.partitioningBy(CommandRunner::looksLikeClassName));
    }

    static String classNameOf(String target) {
        String text = target.trim();
        int method = text.indexOf('#');
        if (method >= 0) {
            text = text.substring(0, method);
        }
        return text.replace('/', '.').replace("\\", ".");
    }

    /** 测试源码文件：Maven / Gradle 的 test 源集，或者按惯例命名的测试类（{@code *Test.java} / {@code *Tests.java}）。 */
    static boolean isTestSource(String path) {
        if (path.contains("/src/test/") || path.contains("/src/tests/")
                || path.startsWith("src/test/") || path.startsWith("src/tests/")) {
            return true;
        }
        return path.endsWith("Test.java") || path.endsWith("Tests.java");
    }

    /** 按配置决定回归是否跑全量（见 {@link #fullSuite}）。 */
    private boolean runFullSuite(Path buildRoot) {
        return switch (fullSuite.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "always" -> true;
            case "never" -> false;
            default -> countTestClasses(buildRoot) <= fullSuiteMaxClasses;
        };
    }

    /** 一个目录下的测试类个数（不进构建产物和依赖目录）；目录不可读时按 0 个算。 */
    static int countTestClasses(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return 0;
        }
        Map<String, Boolean> moduleRoots = new HashMap<>();
        try (var walk = Files.walk(root, 12)) {
            return (int) walk.filter(Files::isRegularFile)
                    .filter(p -> !DevelopStage.isBuildOutput(root.relativize(p).toString().replace('\\', '/'), root, moduleRoots))
                    .filter(p -> isTestSource("/" + root.relativize(p).toString().replace('\\', '/')))
                    .count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** Spec 里指定类型的用例；字段缺失或类型不符的条目不算。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> testCases(Map<String, Object> spec, String... types) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(spec.get("testCases") instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            String type = String.valueOf(map.get("type"));
            for (String wanted : types) {
                if (wanted.equalsIgnoreCase(type)) {
                    out.add((Map<String, Object>) map);
                }
            }
        }
        return out;
    }

    /** 测试 JVM 的独立 user.home（放在构建产物目录下，不进版本库）；建不出来就返回 null（不隔离，并留日志）。 */
    private static String isolatedHomeOrNull(Path worktree, StageContext ctx) {
        try {
            return E2eStage.isolatedHome(worktree).toAbsolutePath().normalize().toString().replace('\\', '/');
        } catch (Exception e) {
            ctx.log("无法为测试 JVM 创建独立的 user.home，本次回归不隔离：" + e.getMessage());
            return null;
        }
    }

    /** 删掉 worktree 里所有 surefire-reports 目录下的文件（只清报告，不动编译产物）。团队链路的回归也用它。 */
    public static void deleteSurefireReports(Path root) {
        try (var dirs = java.nio.file.Files.walk(root, 6)) {
            for (Path dir : dirs.filter(p -> "surefire-reports".equals(String.valueOf(p.getFileName())))
                    .filter(java.nio.file.Files::isDirectory).toList()) {
                try (var files = java.nio.file.Files.list(dir)) {
                    for (Path file : files.toList()) {
                        java.nio.file.Files.deleteIfExists(file);
                    }
                }
            }
        } catch (Exception e) {
            // 清不掉时旧报告会被算进这一轮的统计，留一条日志备查
            log.warn("[WorkbenchFix] 清理 surefire 旧报告失败 {}: {}", root, e.getMessage());
        }
    }

    /**
     * 全部测试文件在同一个模块时返回 {@code -pl} 要的模块路径（相对构建根，{@link CommandRunner#mavenBuildRoot}），否则返回 null。
     * 测试类都在构建根自己这个模块里时不需要 -pl：仓库根没有 pom、pom 只在 hisi-dev-tool/ 这样的子目录里时就是这种情况。
     */
    public static String mavenModuleOf(Path worktree, List<Path> testFiles) {
        return mavenModuleOf(worktree, CommandRunner.mavenBuildRoot(worktree), testFiles);
    }

    /** 同上，构建根由调用方给（见 {@link CommandRunner#mavenBuildRootFor}）；测试类都在构建根自己这个模块里时不需要 -pl。 */
    public static String mavenModuleOf(Path worktree, Path buildRoot, List<Path> testFiles) {
        String module = moduleOfAll(worktree, testFiles);
        if (module == null) {
            return null;
        }
        if (buildRoot == null || buildRoot.equals(worktree)) {
            return module;
        }
        String buildRootPath = worktree.toAbsolutePath().normalize().relativize(buildRoot.toAbsolutePath().normalize())
                .toString().replace('\\', '/');
        if (module.equals(buildRootPath)) {
            return null;
        }
        // -pl 的路径是相对 -f 指定的那个 pom 的：把构建根这一段去掉
        return module.startsWith(buildRootPath + "/") ? module.substring(buildRootPath.length() + 1) : module;
    }

    /** 全部测试文件在同一个模块时返回模块相对仓库根的路径，否则返回 null。 */
    private static String moduleOfAll(Path worktree, List<Path> testFiles) {
        String module = null;
        for (Path file : testFiles) {
            String current = CommandRunner.moduleOf(worktree, file);
            if (module == null) {
                module = current;
            } else if (!java.util.Objects.equals(module, current)) {
                return null;
            }
        }
        return module;
    }

    private static List<String> simpleNames(List<String> classes) {
        List<String> out = new ArrayList<>();
        for (String cls : classes) {
            int lastDot = cls.lastIndexOf('.');
            out.add(lastDot < 0 ? cls : cls.substring(lastDot + 1));
        }
        return out;
    }

    private static String tail(String text, int max) {
        return text == null ? "" : (text.length() <= max ? text : text.substring(text.length() - max));
    }
}
