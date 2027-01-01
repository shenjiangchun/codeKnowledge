package com.huawei.hisi.workbench.service.stage;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.exec.CommandRunner;
import com.huawei.hisi.workbench.service.exec.HttpMappingScanner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.huawei.hisi.v8.V8Identity;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 阶段 3 · Spec 生成：背景、目标、可验证的验收标准、非目标，以及——
 * 最重要的——测试用例清单（复现 / 单元 / API / E2E）。测试用例在这一步确定，
 * 后面的回归与 E2E 阶段只执行这份清单，不做临时发挥。
 *
 * <p>Spec 必须建立在证据上：提示词带上证据锚点、全部候选方案与选定的方案、代码里真实的 HTTP 接口映射。
 * 产出要过结构检查（字段齐全、至少一条可执行的回归用例、至少一条全链路用例、api 用例的路径确实存在于代码），
 * 不符时把问题反馈给模型重试一次。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SpecStage implements StageHandler {

    private static final Pattern LEADING_VERB = Pattern.compile("^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+(.+)$", Pattern.CASE_INSENSITIVE);
    /** api 用例的名称或通过标准里出现这些词，说明它依赖测试替身而不是真实服务。 */
    private static final Pattern TEST_DOUBLE = Pattern.compile(
            "(?i)mockbean|mockito|@mock|\\bmock\\b|testresttemplate|@springboottest|@webmvctest|webtestclient|@autowired");
    private static final List<String> CASE_TYPES = List.of("repro", "unit", "api", "e2e");

    private final AgentLlmClient llm;

    /** 与 E2E 阶段同一个开关：不启动服务做接口验证时，Spec 不要求 api / e2e 用例。 */
    @Value("${workbench.fix.e2e.start-service:true}")
    private boolean serviceE2e = true;

    @Override
    public String key() {
        return "spec";
    }

    @Override
    public StageOutcome execute(StageContext ctx) {
        ctx.log("撰写 Spec：目标、验收标准与测试用例");

        Map<String, Object> evidence = ctx.artifact("evidence");
        Map<String, Object> proposal = ctx.artifact("proposal");
        String chosen = ctx.run().getChosenOption();

        String system = """
                你是 Spec-Driven Development 的规范编写者。基于证据和已确认的修复方案，产出一份修复 Spec。
                硬性要求：
                - 目标与验收标准必须可验证、可自动化，且与证据一致；证据没有支持的结论不要写成事实；
                - testCases 是这份 Spec 的核心，把验收标准落成具体用例：
                  repro=能稳定复现问题的用例，unit=单元/回归用例，api=通过 HTTP 调用服务接口的全链路用例，e2e=前端端到端用例；
                  每个用例给出 name（用例名）、target（落点）、verify（通过标准）；
                  repro/unit 的 target 写测试类的全限定名；api 的 target 写「方法 路径」，例如 GET /users/{id}；e2e 的 target 写前端测试文件；
                  api 用例的 target 反例（会被拒绝）：写成用例名或描述，如「通过根路径触发构建」「构建接口」；正例：POST /api/knowledge-graph/tasks/generate；
                  POST / PUT 的 api 用例需要请求体时加 body 字段（JSON 字符串）；
                  api 用例依赖的数据必须由用例自己造，不要假设库里已经有某条记录：用 setup 字段写前置步骤（先建后用），
                  每一步 {"target":"方法 路径","body":"请求体（可选）","capture":"变量名（可选）"}，
                  capture 只用来把这一步响应里的 id 记下来（对象里的 id，列表接口的数组里取不到），而且只在其后的步骤或用例用同名占位符时才写，
                  例如 {"target":"POST /api/rooms","capture":"roomId"} → GET /api/rooms/{roomId}；只是先发一个请求的步骤不要写 capture；
                  setup 的路径同样只能取自接口清单；
                  注意：api 用例自身的请求体写在用例的 body 字段，不要写进 setup；setup 只放「为了让主请求能成功执行而必须先创建的其它数据」，
                  每一步都必须成功（2xx）；不要把主请求本身（相同 target / 请求体）写进 setup（否则前置步骤会按 2xx 校验而失败）；
                  期望 4xx 的负向用例通常不需要 setup，直接对 target 发请求并在 verify 写期望状态码；
                - api 用例是黑盒请求：对真实启动的服务直接发请求、断言可观察的结果（状态码、响应体字段）；
                  不能靠 mock、@MockBean、测试替身或测试上下文预设内部状态，这类场景写成 unit 用例；
                  同一路径的不同用例要靠请求本身区分（不同的 id、参数、请求体），通过标准必须是真实服务在这些请求上的实际行为；
                """ + (serviceE2e
                ? "                - 至少 1 条 repro 或 unit 用例；项目有 HTTP 接口（见「HTTP 接口清单」）时，至少 1 条 api 或 e2e 用例；\n"
                : "                - 至少 1 条 repro 或 unit 用例；这次修复不启动服务做接口验证，不要写 api / e2e 用例；\n")
                + """
                - api 用例的路径只能取自「HTTP 接口清单」，清单里没有的路径不得出现；只发不需要登录的请求；
                - verify 里涉及接口时写明期望的状态码，例如「返回 200，响应的 id 为 1」；
                - 用例要贴合项目语言与测试框架，不要写项目里不存在的框架；
                - 只输出下面这个结构的 JSON 对象：顶层必须是对象，不要代码围栏，不要解释文字，字段名逐字一致。
                {"background":"问题背景","goal":"本次修复要达到的目标","acceptanceCriteria":["可验证的验收标准"],"testCases":[{"type":"repro","name":"用例名","target":"落点","verify":"通过标准，涉及接口状态码时写明，例如：返回 404"},{"type":"api","name":"查询刚创建的会议室","target":"GET /api/rooms/{roomId}","verify":"返回 200，响应的 name 与创建时一致","setup":[{"target":"POST /api/rooms","body":"{\\"name\\":\\"E2E-会议室\\"}","capture":"roomId"}]}],"nonGoals":["明确不做的事"]}
                """;
        StringBuilder user = new StringBuilder();
        user.append("待办：").append(ctx.item().getTitle()).append('\n');
        user.append("项目：").append(ctx.item().getProjectPath()).append('\n');
        if (ctx.item().getLocation() != null) {
            user.append("位置：").append(ctx.item().getLocation()).append('\n');
        }
        user.append("背景：").append(ctx.item().getWhy() == null ? "（无）" : ctx.item().getWhy()).append('\n');

        user.append("\n候选方案：\n");
        for (Map<String, Object> option : optionsOf(proposal)) {
            user.append("- ").append(option.get("id")).append("：").append(option.get("summary")).append('\n');
        }
        user.append("已选定的方案：").append(chosen).append('\n');

        user.append("\n证据：\n");
        for (String anchor : anchorTexts(evidence)) {
            user.append("  - ").append(anchor).append('\n');
        }

        List<String> mappings = mappingsOf(evidence);
        Path project = V8Identity.javaPath(ctx.item().getProjectPath());
        user.append("\nHTTP 接口清单（api 用例的路径只能取自这里）：\n");
        if (mappings.isEmpty()) {
            user.append("  （代码里没有找到接口映射；不要编写 api 用例，改用 unit 用例覆盖）\n");
        } else {
            for (String mapping : mappings) {
                user.append("  - ").append(mapping).append('\n');
            }
        }
        // 前置步骤（先建后用）要用的创建类接口未必在目标类的清单里：把项目其余的接口也列出来，只允许用在 setup 里
        List<String> setupMappings = setupMappingsOf(project, mappings);
        if (!mappings.isEmpty() && !setupMappings.isEmpty()) {
            user.append("前置步骤（setup）可以用的其它接口（只用于造数据；api 用例本身的 target 仍只能取自上面的清单）：\n");
            for (String mapping : setupMappings) {
                user.append("  - ").append(mapping).append('\n');
            }
        }
        // 2026-12-20 拍板 D：把项目自己写下来的接口契约摆到模型面前——README 的接口说明、现有测试里的调用与状态码断言
        List<String> contracts = ApiContracts.collect(project);
        if (!contracts.isEmpty()) {
            user.append("\n接口契约参考（README 与现有测试里写明的接口行为）：用例的路径、状态码、前置依赖以它为准；"
                    + "这里没写到的行为不要臆造期望值。\n");
            for (String line : contracts) {
                user.append("  - ").append(line).append('\n');
            }
        }
        String projectNote = CommandRunner.springContextNote(project);
        if (!projectNote.isEmpty()) {
            user.append("\n项目现状（用例必须遵守）：\n").append(projectNote);
        }

        Map<String, Object> payload = null;
        List<String> problems = List.of("尚未生成");
        // 项目没有启动类时 E2E 阶段启动不了服务：校验与 E2E 阶段共用同一个判定，两边不会互相矛盾
        boolean projectStartable = CommandRunner.hasSpringBootApplication(V8Identity.javaPath(ctx.item().getProjectPath()));
        for (int attempt = 0; attempt < 2; attempt++) {
            String prompt = user.toString();
            if (attempt > 0) {
                prompt = prompt + "\n\n上一次输出不符合要求：" + problems
                        + "。请严格按约定的 JSON 对象结构重新输出，字段名逐字一致。"
                        + "\n修法提示：api 用例的 target 必须写成「大写 HTTP 方法 + 一个空格 + 以 / 开头的路径」，"
                        + "例如 GET /users/{id}——路径从上面的「HTTP 接口清单」里原样挑一条，不要写描述性文字；"
                        + "repro/unit 的 target 写测试类的全限定名。";
            }
            try {
                payload = llm.completeJson(system, prompt, 12000);
            } catch (Exception e) {
                log.warn("[WorkbenchFix] Spec 生成失败 runId={} attempt={}: {}", ctx.run().getId(), attempt, e.getMessage());
                payload = null;
                continue;
            }
            // 2026-12-31 探索：模型偶发把主请求的 body 写进 setup（同 target 步骤）、主请求本身无 body，
            // 导致 E2E 前置步骤按 2xx 校验而必败（wb-r28 真机：负向用例 POST /users email=null 被放进 setup → 400 → “前置步骤未通过”）。先确定性归位再校验。
            if (normalizeApiCases(payload)) {
                log.info("[WorkbenchFix] Spec 规范化：把 setup 中与主请求同 target 的请求体归位到用例 body runId={}", ctx.run().getId());
            }
            problems = problemsOf(payload, mappings, serviceE2e, projectStartable,
                    unionMappings(mappings, setupMappings));
            if (problems.isEmpty()) {
                break;
            }
            log.warn("[WorkbenchFix] Spec 结构不符 runId={} attempt={}: {}", ctx.run().getId(), attempt, problems);
        }
        if (payload == null || !problems.isEmpty()) {
            return StageOutcome.failed("Spec 生成失败：两次尝试均不符合要求（" + problems + "）");
        }

        Map<String, Object> output = new LinkedHashMap<>(payload);
        output.putIfAbsent("nonGoals", List.of());
        output.putIfAbsent("background", ctx.item().getWhy() == null ? "" : ctx.item().getWhy());
        output.put("chosenOption", chosen);
        // 接口清单跟着 Spec 往下走：任务拆分与开发阶段据此约束改动
        if (!mappings.isEmpty()) {
            output.put("httpMappings", mappings);
        }
        // OpenSpec 三件套（proposal.md / spec 增量）由契约确定性转换：不依赖模型再写一遍文档。
        // 任务清单部分在 TasksStage 补 tasks.md；DevelopStage 落盘到 worktree 的 openspec/changes/<id>/。
        String changeId = com.huawei.hisi.workbench.service.OpenSpecDocs.changeId(ctx.run().getId());
        String capability = com.huawei.hisi.workbench.service.OpenSpecDocs.capabilityOf(ctx.item());
        Map<String, Object> openspec = new LinkedHashMap<>();
        openspec.put("changeId", changeId);
        openspec.put("capability", capability);
        openspec.put("proposalMd", com.huawei.hisi.workbench.service.OpenSpecDocs.proposalMd(
                ctx.item(), evidence, proposal, chosen));
        openspec.put("specDeltaMd", com.huawei.hisi.workbench.service.OpenSpecDocs.specDeltaMd(output));
        output.put("openspec", openspec);
        ctx.publish("spec", output);
        ctx.log("Spec 完成：" + caseCount(output) + " 条测试用例（OpenSpec 变更 " + changeId + "）");
        return StageOutcome.done(output);
    }

    // ──────────────────────────── 结构检查 ────────────────────────────

    /** 只检查后续阶段与界面真正依赖的东西：字段齐全、用例可执行、覆盖完整、接口路径真实。 */
    @SuppressWarnings("unchecked")
    static List<String> problemsOf(Map<String, Object> payload, List<String> httpMappings) {
        return problemsOf(payload, httpMappings, true);
    }

    /** @param serviceE2e 这次修复是否会启动服务做接口验证；不会时不要求 api / e2e 用例 */
    static List<String> problemsOf(Map<String, Object> payload, List<String> httpMappings, boolean serviceE2e) {
        return problemsOf(payload, httpMappings, serviceE2e, true);
    }

    static List<String> problemsOf(Map<String, Object> payload, List<String> httpMappings, boolean serviceE2e,
                                   boolean projectStartable) {
        return problemsOf(payload, httpMappings, serviceE2e, projectStartable, httpMappings);
    }

    /**
     * @param serviceE2e       这次修复是否会启动服务做接口验证；不会时不要求 api / e2e 用例
     * @param projectStartable 项目有 {@code @SpringBootApplication} 启动类；没有时 E2E 阶段启动不了服务，
     *                         要求 api/e2e 用例等于要求写必然执行不了的用例——同样不要求
     * @param setupMappings    api 用例前置步骤（setup）可以用的接口：接口清单 ∪ 项目其余接口
     */
    static List<String> problemsOf(Map<String, Object> payload, List<String> httpMappings, boolean serviceE2e,
                                   boolean projectStartable, List<String> setupMappings) {
        List<String> problems = new ArrayList<>();
        if (payload == null) {
            problems.add("没有返回内容");
            return problems;
        }
        if (blank(payload.get("goal"))) {
            problems.add("缺少 goal");
        }
        if (!(payload.get("acceptanceCriteria") instanceof List<?> criteria) || criteria.isEmpty()) {
            problems.add("缺少非空的 acceptanceCriteria");
        }
        if (!(payload.get("testCases") instanceof List<?> cases) || cases.isEmpty()) {
            problems.add("缺少非空的 testCases");
            return problems;
        }

        boolean hasRegression = false;
        boolean hasEndToEnd = false;
        for (int i = 0; i < cases.size(); i++) {
            if (!(cases.get(i) instanceof Map<?, ?> testCase)) {
                problems.add("testCases[" + i + "] 不是对象");
                continue;
            }
            String type = String.valueOf(testCase.get("type")).toLowerCase(Locale.ROOT);
            if (!CASE_TYPES.contains(type)) {
                problems.add("testCases[" + i + "] 的 type 必须是 repro/unit/api/e2e 之一");
                continue;
            }
            if (blank(testCase.get("name")) || blank(testCase.get("target")) || blank(testCase.get("verify"))) {
                problems.add("testCases[" + i + "] 的 name/target/verify 不能为空");
            }
            hasRegression |= type.equals("repro") || type.equals("unit");
            hasEndToEnd |= type.equals("api") || type.equals("e2e");
            if (type.equals("api")) {
                String rawTarget = String.valueOf(testCase.get("target"));
                String[] request = parseRequest(rawTarget);
                if (request == null) {
                    // 模型把用例名 / 描述写进了 target（真机 2026-12-16 两个待办都复现）：从用例文本里找真实路径，
                    // 命中的话确定性修好再校验——路径来自模型自己的文本或接口清单，不引入任何猜测
                    String repaired = repairApiTarget(rawTarget, testCase, httpMappings);
                    if (repaired != null) {
                        ((Map<String, Object>) testCase).put("target", repaired);
                        request = parseRequest(repaired);
                    }
                }
                if (request == null) {
                    problems.add("api 用例「" + testCase.get("name") + "」的 target 应形如「GET /users/{id}」");
                } else if (!httpMappings.isEmpty() && !HttpMappingScanner.matches(httpMappings, request[0], request[1])) {
                    problems.add("api 用例「" + testCase.get("name") + "」的路径 " + request[0] + " " + request[1]
                            + " 不在 HTTP 接口清单中");
                }
                // E2E 是对真实启动的服务发请求：靠 mock 预设状态的 api 用例在 E2E 里永远跑不过
                if (TEST_DOUBLE.matcher(testCase.get("name") + " " + testCase.get("verify")).find()) {
                    problems.add("api 用例「" + testCase.get("name") + "」必须是黑盒请求：对真实启动的服务直接发请求，"
                            + "不能依赖 mock / 测试上下文预设内部状态（这类场景写成 unit 用例）");
                }
                // 前置步骤的格式与路径在 Spec 阶段就校验，别等 E2E 才发现数据造不出来
                Object setup = testCase.get("setup");
                if (setup != null && !(setup instanceof List<?>)) {
                    problems.add("api 用例「" + testCase.get("name") + "」的 setup 必须是步骤数组");
                } else if (setup instanceof List<?> setupSteps) {
                    for (int s = 0; s < setupSteps.size(); s++) {
                        Object step = setupSteps.get(s);
                        String[] setupRequest = step instanceof Map<?, ?> setupMap
                                ? parseRequest(String.valueOf(setupMap.get("target"))) : null;
                        if (setupRequest == null) {
                            problems.add("api 用例「" + testCase.get("name") + "」的 setup[" + s
                                    + "] 的 target 应形如「POST /api/rooms」");
                        } else if (!setupMappings.isEmpty()
                                && !HttpMappingScanner.matches(setupMappings, setupRequest[0], setupRequest[1])) {
                            problems.add("api 用例「" + testCase.get("name") + "」的 setup[" + s + "] 的路径 "
                                    + setupRequest[0] + " " + setupRequest[1] + " 不在接口清单中");
                        }
                        // 2026-12-20 真机：模型给「先查一下列表」的步骤也写了 capture（beforeRooms）——capture 只会取响应里的 id，
                        // 列表接口取不到，E2E 上这条用例必然失败。后面没有同名占位符要填的 capture 在这里就拒掉
                        if (step instanceof Map<?, ?> setupMap && !blank(setupMap.get("capture"))) {
                            String variable = setupMap.get("capture").toString().trim();
                            boolean used = placeholderUsed(testCase.get("target"), variable)
                                    || placeholderUsed(testCase.get("body"), variable);
                            for (int later = s + 1; later < setupSteps.size() && !used; later++) {
                                if (setupSteps.get(later) instanceof Map<?, ?> laterStep) {
                                    used = placeholderUsed(laterStep.get("target"), variable)
                                            || placeholderUsed(laterStep.get("body"), variable);
                                }
                            }
                            if (!used) {
                                problems.add("api 用例「" + testCase.get("name") + "」的 setup[" + s + "] 的 capture「" + variable
                                        + "」后面没有用到：capture 只用来把这一步响应里的 id 记给后面的同名占位符 {" + variable
                                        + "}；只是先发一个请求、不取 id 的前置步骤不要写 capture（列表接口的响应里也没有 id）");
                            }
                        }
                    }
                    // 2026-12-31：主请求 body 为空、setup 却有同 target 的步骤 → 模型把主请求放进了 setup（E2E 前置步骤按 2xx 校验必败）
                    if (request != null && blank(testCase.get("body"))) {
                        for (Object step : setupSteps) {
                            if (step instanceof Map<?, ?> setupMap
                                    && sameRequest(parseRequest(String.valueOf(setupMap.get("target"))), request)) {
                                problems.add("api 用例「" + testCase.get("name") + "」把主请求写进了 setup：主请求的请求体应写在用例自身的 body，"
                                        + "setup 只放其它造数接口（且每一步必须成功返回 2xx）");
                                break;
                            }
                        }
                    }
                }
            }
        }
        if (!hasRegression) {
            problems.add("至少需要 1 条 repro 或 unit 用例");
        }
        // 没有启动服务做接口验证时写不出 api 用例；有接口且会启动服务时，必须有用例打到接口上。
        // 项目本身没有启动类时 E2E 阶段启动不了服务（与配置无关），同样不要求。
        if (!hasEndToEnd && serviceE2e && projectStartable && !httpMappings.isEmpty()) {
            problems.add("项目有 HTTP 接口，至少需要 1 条 api 或 e2e 用例");
        }
        return problems;
    }

    /**
     * 2026-12-31 探索（wb-r28 真机）：模型偶发把主请求的请求体放进 setup（同 method+path 的步骤）、主请求自身无 body，
     * 前置步骤要求成功（2xx），负向用例（期望 4xx）因此必败。这里做一次确定性归位：把同 target 的 setup 步骤的 body
     * 提回用例自身的 body 并移除该步骤（只处理无 capture 的步骤；带 capture 的留给校验报错让模型修）。
     *
     * @return 是否发生了改动
     */
    @SuppressWarnings("unchecked")
    static boolean normalizeApiCases(Map<String, Object> payload) {
        if (payload == null || !(payload.get("testCases") instanceof List<?> cases)) {
            return false;
        }
        boolean changed = false;
        for (Object item : cases) {
            if (!(item instanceof Map<?, ?>)) {
                continue;
            }
            Map<String, Object> testCase = (Map<String, Object>) item;
            if (!"api".equalsIgnoreCase(String.valueOf(testCase.get("type"))) || !blank(testCase.get("body"))) {
                continue;
            }
            String[] main = parseRequest(String.valueOf(testCase.getOrDefault("target", "")));
            if (main == null || !(testCase.get("setup") instanceof List<?> setup)) {
                continue;
            }
            List<Object> kept = new ArrayList<>();
            boolean caseChanged = false;
            for (Object step : setup) {
                if (step instanceof Map<?, ?> rawStep) {
                    Map<String, Object> setupMap = (Map<String, Object>) rawStep;
                    if (sameRequest(parseRequest(String.valueOf(setupMap.getOrDefault("target", ""))), main)
                            && !blank(setupMap.get("body")) && blank(setupMap.get("capture"))) {
                        testCase.put("body", String.valueOf(setupMap.get("body")).trim());
                        caseChanged = true;
                        continue;
                    }
                }
                kept.add(step);
            }
            if (caseChanged) {
                testCase.put("setup", kept);
                changed = true;
            }
        }
        return changed;
    }

    private static boolean sameRequest(String[] a, String[] b) {
        return a != null && b != null && a[0].equals(b[0]) && a[1].equals(b[1]);
    }

    /**
     * api 用例的 target 里塞了用例名 / 描述时，从用例文本（target + name + verify）里找一个真实路径：
     * 候选路径必须命中 HTTP 接口清单，方法优先取文本里出现的 POST / PUT / DELETE / PATCH，缺省 GET。
     * 找不到合适的返回 null（保持原样，由校验如实报错）。
     */
    private static String repairApiTarget(String rawTarget, Map<?, ?> testCase, List<String> mappings) {
        if (mappings.isEmpty()) {
            return null;
        }
        String text = rawTarget + " " + testCase.get("name") + " " + testCase.get("verify");
        Matcher paths = API_PATH.matcher(text);
        while (paths.find()) {
            String candidate = paths.group(1);
            String verb = methodMentioned(text, paths.start()) == null ? "GET" : methodMentioned(text, paths.start());
            if (HttpMappingScanner.matches(mappings, verb, candidate)) {
                return verb + " " + candidate;
            }
            // 动词对不上时换 GET 再试（GET 与清单里 ANY/GET 都能对）
            if (!"GET".equals(verb) && HttpMappingScanner.matches(mappings, "GET", candidate)) {
                return "GET " + candidate;
            }
        }
        return null;
    }

    private static final Pattern API_PATH = Pattern.compile("(/[A-Za-z0-9_\\-./{}*]+)");
    /** setup 的 capture 对应的同名占位符 {@code {name}}：只认标识符形式，JSON 里的花括号不算 */
    private static final Pattern CAPTURE_PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /** 文本里是否出现了 {@code {variable}} 占位符。 */
    static boolean placeholderUsed(Object text, String variable) {
        if (text == null) {
            return false;
        }
        Matcher m = CAPTURE_PLACEHOLDER.matcher(text.toString());
        while (m.find()) {
            if (m.group(1).equals(variable)) {
                return true;
            }
        }
        return false;
    }

    /** 从路径出现的位置往前找最近的 HTTP 方法词；没有时返回 null。 */
    private static String methodMentioned(String text, int before) {
        Matcher m = METHOD_WORD.matcher(text.substring(0, before));
        String last = null;
        while (m.find()) {
            last = m.group().toUpperCase(Locale.ROOT);
        }
        return last;
    }

    private static final Pattern METHOD_WORD = Pattern.compile("\\b(GET|POST|PUT|DELETE|PATCH|HEAD)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * 把 api 用例的落点拆成「方法 + 路径」：接受 {@code GET /users/{id}}，也接受只有路径的写法（按 GET 处理）。
     * 格式不对时返回 null。
     */
    static String[] parseRequest(String target) {
        String text = target.trim();
        Matcher verb = LEADING_VERB.matcher(text);
        String method = "GET";
        if (verb.matches()) {
            method = verb.group(1).toUpperCase(Locale.ROOT);
            text = verb.group(2).trim();
        }
        if (text.startsWith("http://") || text.startsWith("https://")) {
            int pathStart = text.indexOf('/', text.indexOf("//") + 2);
            text = pathStart < 0 ? "/" : text.substring(pathStart);
        }
        int query = text.indexOf('?');
        if (query >= 0) {
            text = text.substring(0, query);
        }
        return text.startsWith("/") ? new String[]{method, text} : null;
    }

    // ──────────────────────────── 工具 ────────────────────────────

    /** 前置步骤可以用的其它接口：项目全部接口映射里不在接口清单中的那些（最多 40 条）。 */
    static List<String> setupMappingsOf(Path project, List<String> mappings) {
        List<String> out = new ArrayList<>();
        for (String mapping : HttpMappingScanner.scan(project)) {
            if (!mappings.contains(mapping)) {
                out.add(mapping);
                if (out.size() >= 40) {
                    break;
                }
            }
        }
        return out;
    }

    /** 接口清单 ∪ 前置步骤可用的接口（去重，保持顺序）。 */
    static List<String> unionMappings(List<String> first, List<String> second) {
        List<String> out = new ArrayList<>(first);
        for (String mapping : second) {
            if (!out.contains(mapping)) {
                out.add(mapping);
            }
        }
        return out;
    }

    private static boolean blank(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    private static int caseCount(Map<String, Object> spec) {
        return spec.get("testCases") instanceof List<?> list ? list.size() : 0;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> optionsOf(Map<String, Object> proposal) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (proposal.get("options") instanceof List<?> options) {
            for (Object option : options) {
                if (option instanceof Map<?, ?> map) {
                    out.add((Map<String, Object>) map);
                }
            }
        }
        return out;
    }

    private static List<String> anchorTexts(Map<String, Object> evidence) {
        List<String> out = new ArrayList<>();
        if (evidence.get("anchors") instanceof List<?> anchors) {
            for (Object anchor : anchors) {
                if (anchor instanceof Map<?, ?> map && map.get("text") != null) {
                    String text = String.valueOf(map.get("text"));
                    out.add(map.get("id") + " " + (text.length() > 1600 ? text.substring(0, 1600) + "…（截断）" : text));
                }
                if (out.size() >= 24) {
                    break;
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> mappingsOf(Map<String, Object> evidence) {
        return evidence.get("httpMappings") instanceof List<?> mappings ? (List<String>) mappings : List.of();
    }
}
