package com.huawei.hisi.workbench.service.stage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.archdiagnosis.service.ArchDiagnosisReportService;
import com.huawei.hisi.archdiagnosis.service.FrameworkEntries;
import com.huawei.hisi.knowledgegraph.service.KnowledgeGraphQueries;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.service.StageContext;
import com.huawei.hisi.workbench.service.exec.ArchEvidenceResolver;
import com.huawei.hisi.workbench.service.exec.HttpMappingScanner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import com.huawei.hisi.v8.V8Identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
/**
 * 阶段 1 · 代码实证：结合图谱把待办钉到具体代码上，产出带引用的证据包。
 *
 * <p>位置信息能解析出「类#方法」时查方法节点、上游调用方与入口点，再读本地源码取方法片段和
 * 该类的 HTTP 接口映射；查不到图谱时保留待办自带的证据，并明确标注置信度，不让流程在证据不足时装懂。
 *
 * <p>位置只有一个类名时（幽灵类、贫血数据类这类类级待办）同样读源码、查图谱、数全项目引用。
 * 幽灵类待办在这里先核验前提：类是框架入口、或者项目里仍有引用，就不是幽灵类，修复流到此终止——
 * 2026-12-19 真机，一条「幽灵类（isolated）」待办其实指向 Spring Boot 启动类，修复流把启动类删了还判了完成。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvidenceStage implements StageHandler {

    private final KnowledgeGraphQueries knowledgeGraphController;
    private final AgentEventRepository eventRepository;
    private final ObjectMapper objectMapper;

    @Override
    public String key() {
        return "evidence";
    }

    @Override
    @SuppressWarnings("unchecked")
    public StageOutcome execute(StageContext ctx) {
        WorkbenchItem item = ctx.item();
        ctx.log("开始代码实证：" + item.getLocation());
        List<String> projectPaths = List.of(item.getProjectPath());

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("location", item.getLocation());
        List<Map<String, Object>> anchors = new ArrayList<>();
        String graphStatus = "not_found";

        String className = null;
        String methodName = null;
        if (item.getLocation() != null && item.getLocation().contains("#")) {
            String[] parts = item.getLocation().split("#", 2);
            className = resolveClassName(item.getProjectPath(), parts[0].trim(), item.getEvidenceJson());
            methodName = parts[1].replaceAll(":\\d+$", "").trim();
        }

        if (className == null && methodName == null && WorkbenchItem.SOURCE_ARCH_AI.equals(item.getSource())) {
            // 架构类待办没有「类#方法」位置：证据来自产生它的那次深度分析
            collectArchEvidence(ctx, item, anchors);
        } else if (className != null && methodName != null) {
            graphStatus = collectGraphEvidence(ctx, className, methodName, projectPaths, anchors);
        }
        if (className == null && methodName == null) {
            // 类级待办（幽灵类、贫血数据类、超大类…）的位置是类名而不是「类#方法」：以前这类待办不读源码，
            // 证据包里只有「检测来源」和「健康分」两行，模型照样能据此提出「删除该类」
            className = classLocationOf(item);
        }
        boolean classLevel = className != null && methodName == null;
        // 方法级热点的前提核验（确定性门禁）：圈复杂度低于诊断下限的方法不是热点——旧口径落库的这类待办
        // 证据包里只有接口清单，模型判不了，2026-12-20 真机照样出了三个方案（给构造器加耗时日志）
        if (!classLevel) {
            String hotspotPremise = HotspotPremise.reasonIfBelowFloor(item, ArchDiagnosisReportService.METHOD_HOTSPOT_MIN_COMPLEXITY);
            if (hotspotPremise != null) {
                String reason = WorkbenchFixRun.INVALID_REASON_PREFIX + "：" + hotspotPremise
                        + "。已自动忽略，可在技术债看板恢复后人工复核；重新诊断后不会再报";
                output.put("className", className);
                output.put("methodName", methodName);
                output.put("graphStatus", "skipped");
                for (String line : parseList(item.getEvidenceJson())) {
                    addAnchor(anchors, "item", line);
                }
                output.put("anchors", numbered(anchors));
                output.put("premise", "false");
                output.put("premiseReason", reason);
                output.put("confidence", "high");
                ctx.publish("evidence", output);
                ctx.log(reason);
                return StageOutcome.invalid(reason);
            }
        }
        Path classFile = classLevel ? sourceFileOf(item.getProjectPath(), className) : null;
        String source = classFile != null ? readText(classFile)
                : className == null || classLevel ? null : readSource(item.getProjectPath(), className);
        if (classLevel) {
            ClassGraph graph = collectClassGraphEvidence(ctx, className, projectPaths, anchors);
            graphStatus = graph.status();
            addAnchor(anchors, "source", classSummary(className, source, classFile));
            String entryReason = FrameworkEntries.reasonOfSource(source);
            if (entryReason != null) {
                addAnchor(anchors, "framework_entry", className + " 是框架入口类（" + entryReason
                        + "）：由框架启动或回调，调用图里看不到它的调用方，不是死代码");
            }
            if (isGhostClass(item)) {
                References references = referencesInProject(item.getProjectPath(), className, classFile);
                addAnchor(anchors, "references", references.describe(className));

                // 幽灵类待办的前提核验（确定性门禁）：类是框架入口、方法挂着入口点、项目里仍有引用——占任何一条都不是幽灵类。
                // 不能交给后面的方案阶段去判断：2026-12-19 真机，模型自己写了「无法确认是否真的无运行期使用」，
                // 还是把「删除启动类」列成了 low 风险方案
                String premise = entryReason != null
                        ? className + " 是框架入口类（" + entryReason + "），由框架启动或回调，调用图里本来就看不到调用方，删除会让项目起不来或丢功能"
                        : graph.entryLinked()
                        ? className + " 的方法在入口点的调用链上（有入口点可达），不是死代码"
                        : !references.none()
                        ? className + " 在项目主源码 / 配置里仍有 " + references.total() + " 处引用（" + references.first()
                                + "）。调用图里零入度只说明没有方法调用边——常量引用、继承、配置里的类名都不产生调用边，删除会破坏引用它的代码"
                        : null;
                if (premise != null) {
                    // 2026-12-20 拍板：证据阶段判不成立的待办由平台直接忽略并写明理由，不再留给用户手动忽略
                    String reason = WorkbenchFixRun.INVALID_REASON_PREFIX + "：" + premise + "。已自动忽略，可在技术债看板恢复后人工复核";
                    if (entryReason != null || graph.entryLinked()) {
                        reason += "；幽灵类规则已不再把框架入口类计入，重新诊断后不会再报";
                    }
                    output.put("className", className);
                    output.put("methodName", null);
                    output.put("graphStatus", graphStatus);
                    output.put("anchors", numbered(anchors));
                    output.put("premise", "false");
                    output.put("premiseReason", reason);
                    output.put("confidence", confidenceOf(graphStatus, anchors.size()));
                    ctx.publish("evidence", output);
                    ctx.log(reason);
                    return StageOutcome.invalid(reason);
                }
            }
        }

        // 本地源码：目标方法的源码片段 + 该类的真实 HTTP 接口映射（Spec 里的 api 用例以此为准，不靠模型猜路径）
        if (className != null) {
            if (source != null) {
                List<String> mappings = HttpMappingScanner.scanFile(source);
                if (mappings.isEmpty()) {
                    // 出问题的类不在接入层（Service/Repository 等没有 @*Mapping 注解）时，单类扫不出接口。
                    // 回退到全项目扫描：修复可能触达 Controller，Spec 仍应有真实接口路径可依，
                    // 否则 httpMappings 为空会让 Spec 合法地不写 api/e2e 用例，而 E2E 阶段又要求它们（互相矛盾）。
                    mappings = HttpMappingScanner.scan(V8Identity.javaPath(item.getProjectPath()));
                    if (mappings.size() > 40) {
                        mappings = mappings.subList(0, 40);
                    }
                }
                output.put("httpMappings", mappings);
                for (String mapping : mappings) {
                    addAnchor(anchors, "http", "HTTP 入口：" + mapping);
                }
                if (methodName != null) {
                    String snippet = methodSnippet(source, methodName);
                    if (snippet != null) {
                        addAnchor(anchors, "source", className + "#" + methodName + " 的源码：\n" + snippet);
                    }
                }
                // 堆栈给了行号时，把那一行前后单独拿出来：方法很长时，按签名截取的片段覆盖不到抛出点
                int line = locationLine(item.getLocation());
                String around = line > 0 ? aroundLine(source, line, 12, 8) : null;
                if (around != null) {
                    addAnchor(anchors, "source", className + " 第 " + line + " 行附近（堆栈给出的抛出点，竖线左侧是文件里的真实行号）：\n" + around);
                }
            } else {
                ctx.log("未在本地找到 " + className + " 的源码文件");
            }
        }
        // 架构类待办没有单一入口类（或者类源码没找到）：给出项目全部接口映射（截断），供 Spec 挑选回归用的 api 用例。
        // 2026-12-17 真机：arch_rule 来源（控制器直接依赖仓库/超大类等规则发现）同样没有类#方法位置——
        // 此前只给 arch_ai 补接口清单，arch_rule 的 Spec 合法地只写 unit 用例，E2E 却按双空判失败（互相矛盾）
        if (!output.containsKey("httpMappings")
                && (WorkbenchItem.SOURCE_ARCH_AI.equals(item.getSource())
                    || WorkbenchItem.SOURCE_ARCH_RULE.equals(item.getSource()))) {
            List<String> all = HttpMappingScanner.scan(V8Identity.javaPath(item.getProjectPath()));
            if (!all.isEmpty()) {
                output.put("httpMappings", new ArrayList<>(all.subList(0, Math.min(all.size(), 40))));
            }
        }

        // 待办自带的证据同样入包（报告里的堆栈帧、检测来源等）
        for (String line : parseList(item.getEvidenceJson())) {
            addAnchor(anchors, "item", line);
        }
        if (anchors.isEmpty()) {
            addAnchor(anchors, "item", "待办未携带证据，位置：" + item.getLocation());
        }
        output.put("className", className);
        output.put("methodName", methodName);
        output.put("graphStatus", graphStatus);
        output.put("anchors", numbered(anchors));
        String confidence = confidenceOf(graphStatus, anchors.size());
        output.put("confidence", confidence);

        ctx.publish("evidence", output);
        ctx.log("证据包完成：锚点 " + anchors.size() + " 条，图谱 " + graphStatus);
        // 确定性门禁（observe 形态）：证据不足不阻断，只把风险显式留在运行日志里
        if ("low".equals(confidence)) {
            ctx.log("证据置信度 low：源码/图谱证据均不足，建议人工复核后再决定是否自动修复");
        }
        return StageOutcome.done(output);
    }

    private static void addAnchor(List<Map<String, Object>> anchors, String source, String text) {
        anchors.add(Map.of("source", source, "text", text));
    }

    /** 锚点编号最后统一分配：保证唯一且连续（报告自带的证据行里还有它自己的 [E1] 标签，不要混用）。 */
    private static List<Map<String, Object>> numbered(List<Map<String, Object>> anchors) {
        List<Map<String, Object>> out = new ArrayList<>(anchors.size());
        for (int i = 0; i < anchors.size(); i++) {
            Map<String, Object> numbered = new LinkedHashMap<>();
            numbered.put("id", "E" + (i + 1));
            numbered.putAll(anchors.get(i));
            out.add(numbered);
        }
        return out;
    }

    // ──────────────────────────── 类级待办 ────────────────────────────

    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_]\\w*(?:\\.[A-Za-z_]\\w*)*");

    /** 规则产出的幽灵类待办（标题形如「幽灵类：com.x.Foo（isolated）」）。 */
    static boolean isGhostClass(WorkbenchItem item) {
        return item != null && item.getTitle() != null && item.getTitle().trim().startsWith("幽灵类");
    }

    /**
     * 类级待办的位置是不是一个能找到源码的类：全限定名按路径找，简单名按文件名找。
     * 找不到源码的一律不当成类——架构规则待办在类名缺失时位置是维度名（class / method），
     * 深度分析的待办位置可能是包名或一段描述。
     */
    private String classLocationOf(WorkbenchItem item) {
        String location = item.getLocation() == null ? "" : item.getLocation().trim();
        if (location.isEmpty() || !CLASS_NAME.matcher(location).matches()) {
            return null;
        }
        String resolved = resolveClassName(item.getProjectPath(), location, item.getEvidenceJson());
        return resolved != null && sourceFileOf(item.getProjectPath(), resolved) != null ? resolved : null;
    }

    /** 类级证据（图谱）：这个类在图谱里的方法、各方法的上游调用方与可达入口。 */
    private record ClassGraph(String status, boolean entryLinked) {
    }

    private ClassGraph collectClassGraphEvidence(StageContext ctx, String className, List<String> projectPaths,
                                                 List<Map<String, Object>> anchors) {
        String status = "not_found";
        boolean entryLinked = false;
        List<String> methods = new ArrayList<>();
        try {
            ApiResponse<List<Map<String, Object>>> rows =
                    knowledgeGraphController.getMethodsByClass(className, null, projectPaths);
            if (rows.isSuccess() && rows.getData() != null) {
                for (Map<String, Object> row : rows.getData()) {
                    methods.add(String.valueOf(row.getOrDefault("methodName", "?")));
                }
            }
        } catch (Exception e) {
            ctx.log("类的方法检索失败：" + e.getMessage());
        }
        if (methods.isEmpty()) {
            addAnchor(anchors, "graph_class", "图谱里没有 " + className + " 的方法节点");
        } else {
            status = "found";
            addAnchor(anchors, "graph_class", "图谱里 " + className + " 有 " + methods.size() + " 个方法："
                    + String.join("、", methods));
        }
        int shown = 0;
        for (String method : methods) {
            if (shown++ >= MAX_CLASS_METHODS) {
                break;
            }
            try {
                ApiResponse<Map<String, Object>> entries =
                        knowledgeGraphController.getRootEntries(className, method, null, projectPaths);
                // 返回的 Map 永远带着 4 个键（空的也是空数组）：要看 rootEntries 里有没有东西，不能拿「Map 非空」当命中。
                // 2026-12-19 真机：按「Map 非空」判，任何类都被说成「挂着入口点」，待办不成立的理由是错的
                if (entries.isSuccess() && hasRootEntries(entries.getData())) {
                    entryLinked = true;
                    addAnchor(anchors, "entry", "可达入口（" + method + "）：" + rootEntryLabels(entries.getData()));
                }
            } catch (Exception e) {
                ctx.log("入口检索失败：" + e.getMessage());
            }
            try {
                ApiResponse<List<Map<String, Object>>> callers =
                        knowledgeGraphController.getCallChainsAffecting(className, method, null, projectPaths);
                if (callers.isSuccess() && callers.getData() != null) {
                    int count = Math.min(callers.getData().size(), 3);
                    for (int i = 0; i < count; i++) {
                        addAnchor(anchors, "caller", "上游调用方（" + method + "）：" + callerLabel(callers.getData().get(i)));
                    }
                }
            } catch (Exception e) {
                ctx.log("调用链检索失败：" + e.getMessage());
            }
        }
        return new ClassGraph(status, entryLinked);
    }

    /** 一个类的方法逐个查入口与调用方，最多查这么多（幽灵类嫌疑本来就只有零星几个方法）。 */
    private static final int MAX_CLASS_METHODS = 8;

    /** 入口查询的结果里，{@code rootEntries}（可达的根入口）非空才算「在入口点的调用链上」。 */
    static boolean hasRootEntries(Map<String, Object> rootEntries) {
        return rootEntries != null && rootEntries.get("rootEntries") instanceof List<?> roots && !roots.isEmpty();
    }

    /** 根入口的标签（最多 5 个）：{@code 入口键} 或 {@code 类.方法}。 */
    @SuppressWarnings("unchecked")
    static String rootEntryLabels(Map<String, Object> rootEntries) {
        List<String> out = new ArrayList<>();
        if (rootEntries != null && rootEntries.get("rootEntries") instanceof List<?> roots) {
            for (Object root : roots) {
                if (out.size() >= 5) {
                    break;
                }
                if (root instanceof Map<?, ?> entry) {
                    Map<String, Object> map = (Map<String, Object>) entry;
                    out.add(String.valueOf(map.getOrDefault("entryKey",
                            map.getOrDefault("className", "") + "." + map.getOrDefault("methodName", ""))));
                } else {
                    out.add(String.valueOf(root));
                }
            }
        }
        return String.join("，", out);
    }

    private static final Pattern METHOD_LINE = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|abstract|synchronized|native|default)\\s+)+[\\w.<>\\[\\],? ]+\\s+\\w+\\s*\\(");

    /** 类摘要：源码文件、类声明（连同类上的注解）、各方法签名。给模型看的摘要，不是完整源码。 */
    static String classSummary(String className, String source, Path file) {
        String simple = simpleName(className);
        String[] lines = source.replace("\r\n", "\n").split("\n");
        StringBuilder out = new StringBuilder("类 ").append(className).append("（源码文件 ")
                .append(file.toString().replace('\\', '/')).append("，共 ").append(lines.length).append(" 行）\n");
        int declaration = -1;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.startsWith("//") && !trimmed.startsWith("*")
                    && Pattern.compile("\\b(class|interface|enum|record|@interface)\\s+" + Pattern.quote(simple) + "\\b")
                            .matcher(lines[i]).find()) {
                declaration = i;
                break;
            }
        }
        if (declaration >= 0) {
            int from = declaration;
            while (from > 0 && lines[from - 1].trim().startsWith("@")) {
                from--;
            }
            for (int i = from; i <= declaration; i++) {
                out.append("  ").append(i + 1).append(" | ").append(lines[i].trim()).append('\n');
            }
        }
        List<String> signatures = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("//") && !trimmed.startsWith("*") && METHOD_LINE.matcher(line).find()) {
                signatures.add(trimmed);
            }
        }
        out.append("方法（").append(signatures.size()).append("）：")
                .append(signatures.isEmpty() ? "无" : String.join("；", signatures));
        return limit(out.toString(), 2400);
    }

    /** 全限定名的最后一段（嵌套类 {@code Outer$Inner} 取 {@code Inner}）。 */
    static String simpleName(String className) {
        int cut = Math.max(className.lastIndexOf('.'), className.lastIndexOf('$'));
        return cut >= 0 ? className.substring(cut + 1) : className;
    }

    /** 项目里其它文件对这个类的引用：总处数与举例（{@code 相对路径:行号}）。 */
    record References(int total, List<String> examples) {
        boolean none() {
            return total == 0;
        }

        String first() {
            return examples.isEmpty() ? "" : examples.get(0);
        }

        String describe(String className) {
            if (total == 0) {
                return "项目主源码 / 配置里没有其它文件引用 " + simpleName(className)
                        + "（*.java / *.kt / *.xml / *.yml / *.properties 整词匹配；测试源码与文档未计入）";
            }
            return "项目主源码 / 配置里引用 " + simpleName(className) + " 的位置共 " + total + " 处"
                    + (total > examples.size() ? "，举例" : "") + "：" + String.join("，", examples);
        }
    }

    /** 数引用时不进 的目录（构建产物、依赖、版本库；点开头的目录一律不进）。 */
    private static final Set<String> SKIPPED_DIRS = Set.of("target", "build", "node_modules", "out", "dist", "bin");
    /** 数引用时算数的文件：主源码与可能写类名的配置文件。 */
    private static final Set<String> REFERENCE_FILES = Set.of(
            "java", "kt", "groovy", "xml", "yml", "yaml", "properties");
    private static final int MAX_REFERENCE_FILES = 20000;

    /**
     * 项目里除了这个类自己的文件，还有哪些主源码 / 配置文件提到它的简单类名（整词匹配）。
     * 不读测试源码：死类连着死测试一起删是合理的；文档里提到不算引用。同名类会算进来——宁可多算，不能漏。
     */
    static References referencesInProject(String projectRoot, String className, Path ownFile) {
        if (projectRoot == null || className == null) {
            return new References(0, List.of());
        }
        Path root = V8Identity.javaPath(projectRoot);
        if (!Files.isDirectory(root)) {
            return new References(0, List.of());
        }
        Pattern word = Pattern.compile("\\b" + Pattern.quote(simpleName(className)) + "\\b");
        Path own = ownFile == null ? null : ownFile.toAbsolutePath().normalize();
        int total = 0;
        List<String> examples = new ArrayList<>();
        Deque<Path> queue = new ArrayDeque<>();
        queue.add(root);
        int scanned = 0;
        while (!queue.isEmpty() && scanned < MAX_REFERENCE_FILES) {
            Path dir = queue.poll();
            List<Path> children;
            try (Stream<Path> listed = Files.list(dir)) {
                children = listed.toList();
            } catch (IOException e) {
                continue;
            }
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (Files.isDirectory(child)) {
                    Path parent = child.getParent();
                    boolean sourceSet = parent != null && "src".equals(String.valueOf(parent.getFileName()));
                    if (!name.startsWith(".") && !SKIPPED_DIRS.contains(name)
                            && !(sourceSet && (name.equals("test") || name.equals("tests")))) {
                        queue.add(child);
                    }
                    continue;
                }
                int dot = name.lastIndexOf('.');
                if (dot < 0 || !REFERENCE_FILES.contains(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT))) {
                    continue;
                }
                Path normalized = child.toAbsolutePath().normalize();
                if (normalized.equals(own)) {
                    continue;
                }
                scanned++;
                String text;
                try {
                    if (Files.size(normalized) > 4L * 1024 * 1024) {
                        continue;
                    }
                    text = new String(Files.readAllBytes(normalized), StandardCharsets.UTF_8);
                } catch (IOException | RuntimeException e) {
                    continue;
                }
                String[] lines = text.split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    if (!word.matcher(lines[i]).find()) {
                        continue;
                    }
                    total++;
                    if (examples.size() < MAX_REFERENCE_EXAMPLES) {
                        examples.add(root.relativize(normalized).toString().replace('\\', '/') + ":" + (i + 1));
                    }
                }
            }
        }
        return new References(total, examples);
    }

    private static final int MAX_REFERENCE_EXAMPLES = 8;

    private static String readText(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static final String ARCH_EVIDENCE_PREFIX = "架构证据：";

    /**
     * 架构类待办的实证：回到产生它的那次深度分析，取三样东西——
     * 问题条目本身、证据引用在证据包里对应的具体条目（类、方法、文件路径、包依赖边）、治理路线图里对应的动作。
     */
    private void collectArchEvidence(StageContext ctx, WorkbenchItem item, List<Map<String, Object>> anchors) {
        Map<String, Object> sourceRef = parseMap(item.getSourceRefJson());
        long sessionId = asLong(sourceRef == null ? null : sourceRef.get("sessionId"));
        if (sessionId <= 0) {
            ctx.log("待办没有记录来源分析会话，无法回查架构证据包（在工作台点一次「立即聚合」可补全）");
            return;
        }
        String ref = sourceRef.get("ref") == null ? "" : String.valueOf(sourceRef.get("ref"));
        Map<String, Object> pack = null;
        Map<String, Object> result = null;
        for (AgentEvent event : eventRepository.findBySessionId(sessionId)) {
            if (event.getType() != EventType.CHECKPOINT || event.getPayload() == null) {
                continue;
            }
            Map<String, Object> payload = parseMap(event.getPayload());
            Map<String, Object> output = payload == null ? null : asMap(payload.get("output"));
            String node = payload == null ? "" : String.valueOf(payload.get("nodeName"));
            if ("arch_evidence_collect".equals(node) && output != null) {
                pack = asMap(output.get("evidencePack"));
            } else if ("arch_react_agent".equals(node) && output != null) {
                result = asMap(output.get("rootCauseResult"));
            }
        }
        if (pack != null) {
            ctx.log("已取回架构证据包（会话 " + sessionId + "）：健康度 " + pack.get("healthScore") + " 分 / " + pack.get("grade") + " 级");
        } else {
            ctx.log("会话 " + sessionId + " 里没有找到架构证据包，只能使用待办自带的证据行");
        }

        // 1. 问题条目与治理路线图
        List<Map<String, Object>> issues = result == null ? List.of() : asMapList(result.get("issues"));
        Map<String, Object> issue = null;
        for (Map<String, Object> candidate : issues) {
            if (ref.equals(String.valueOf(candidate.get("ref")))) {
                issue = candidate;
            }
        }
        if (issue != null) {
            addAnchor(anchors, "arch_issue", "架构深度分析的问题条目：\n" + limit(toJson(issue), 1600));
        }
        Map<String, Object> report = result == null ? null : asMap(result.get("report"));
        Map<String, Object> roadmap = report == null ? null : asMap(report.get("roadmap"));
        String level = "P0".equals(item.getSeverity()) ? "p0" : "P1".equals(item.getSeverity()) ? "p1" : "p2";
        if (roadmap != null && roadmap.get(level) instanceof List<?> actions && !actions.isEmpty()) {
            addAnchor(anchors, "arch_roadmap", "治理路线图（" + item.getSeverity() + "）：\n"
                    + limit(toJson(actions), 1400));
        }

        // 2. 证据引用 → 证据包里的具体条目
        int resolved = 0;
        for (String line : parseList(item.getEvidenceJson())) {
            if (!line.startsWith(ARCH_EVIDENCE_PREFIX)) {
                continue;
            }
            String evidenceRef = line.substring(ARCH_EVIDENCE_PREFIX.length()).trim();
            List<ArchEvidenceResolver.Hit> hits = ArchEvidenceResolver.resolve(pack, evidenceRef, 4, 2000);
            if (hits.isEmpty()) {
                continue;
            }
            resolved++;
            StringBuilder text = new StringBuilder("证据「").append(evidenceRef).append("」在证据包里的对应条目：\n");
            for (ArchEvidenceResolver.Hit hit : hits) {
                text.append("  ").append(hit.where()).append(" = ").append(hit.json()).append('\n');
            }
            addAnchor(anchors, "arch_evidence", limit(text.toString(), 2400));
        }
        ctx.log("架构证据引用已解析 " + resolved + " 条");
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private static long asLong(Object value) {
        try {
            return value == null ? 0 : Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> casted = (Map<String, Object>) map;
            return casted;
        }
        return null;
    }

    private static List<Map<String, Object>> asMapList(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> map = asMap(item);
                if (map != null) {
                    out.add(map);
                }
            }
        }
        return out;
    }

    private static String limit(String text, int max) {
        return text == null ? "" : (text.length() <= max ? text : text.substring(0, max) + "…（截断）");
    }

    private static final Pattern LINE_SUFFIX = Pattern.compile(":(\\d+)$");

    /** 位置里的行号：{@code UserController#getUser:20} → 20；没有行号返回 0。 */
    static int locationLine(String location) {
        if (location == null) {
            return 0;
        }
        Matcher line = LINE_SUFFIX.matcher(location.trim());
        try {
            return line.find() ? Integer.parseInt(line.group(1)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 文件第 line 行前后的源码，带文件里的真实行号；行号超出文件返回 null。 */
    static String aroundLine(String source, int line, int before, int after) {
        String[] lines = source.replace("\r\n", "\n").split("\n", -1);
        if (line < 1 || line > lines.length) {
            return null;
        }
        int from = Math.max(1, line - before);
        int to = Math.min(lines.length, line + after);
        int width = Math.max(3, String.valueOf(lines.length).length());
        StringBuilder out = new StringBuilder();
        for (int i = from; i <= to; i++) {
            out.append(String.format("%" + width + "d | %s\n", i, lines[i - 1]));
        }
        return out.toString();
    }

    private static final Pattern STACK_FRAME = Pattern.compile(
            "(?<![\\w.])((?:[a-z_][\\w]*\\.)+[A-Z]\\w*)\\.[A-Za-z_]\\w*\\(");

    /**
     * 待办里的位置常常只有简单类名（{@code UserController#getUser:20}），而图谱检索和源码读取都要全限定名：
     * 先在项目源码里按文件名找，找不到再从待办自带的证据（堆栈帧）里取。
     */
    static String resolveClassName(String projectRoot, String className, String evidenceJson) {
        if (className == null || className.contains(".")) {
            return className;
        }
        Path root = V8Identity.javaPath(projectRoot);
        for (Path sourceRoot : sourceRoots(root)) {
            try (var files = Files.walk(sourceRoot)) {
                Path found = files.filter(p -> p.getFileName() != null
                        && p.getFileName().toString().equals(className + ".java")).findFirst().orElse(null);
                if (found != null) {
                    return sourceRoot.relativize(found).toString().replace('\\', '/')
                            .replaceAll("\\.java$", "").replace('/', '.');
                }
            } catch (Exception ignored) {
                // 这个源码根读不了：看下一个
            }
        }
        Matcher frame = STACK_FRAME.matcher(evidenceJson == null ? "" : evidenceJson);
        return frame.find() ? frame.group(1) : className;
    }

    /** 项目根与一层子模块的 src/main/java（存在的那些）。 */
    private static List<Path> sourceRoots(Path root) {
        List<Path> roots = new ArrayList<>();
        roots.add(root.resolve("src/main/java"));
        try (var modules = Files.list(root)) {
            modules.filter(Files::isDirectory).map(module -> module.resolve("src/main/java"))
                    .filter(Files::isDirectory).forEach(roots::add);
        } catch (Exception ignored) {
            // 项目根列不出来：只看默认位置
        }
        return roots;
    }

    /** 按全限定名在项目根或一层子模块的 src/main/java 下找源码文件；嵌套类（Outer$Inner）在外层类自己的文件里。 */
    static Path sourceFileOf(String projectRoot, String className) {
        String outer = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
        Path relative = Path.of("src", "main", "java", outer.replace('.', '/') + ".java");
        Path root = V8Identity.javaPath(projectRoot);
        List<Path> candidates = new ArrayList<>();
        candidates.add(root.resolve(relative));
        try (var modules = Files.list(root)) {
            modules.filter(Files::isDirectory).map(module -> module.resolve(relative)).forEach(candidates::add);
        } catch (Exception ignored) {
            // 项目根列不出来：只试默认位置
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    static String readSource(String projectRoot, String className) {
        Path file = sourceFileOf(projectRoot, className);
        return file == null ? null : readText(file);
    }

    /** 取一个方法的源码：从方法签名前 3 行（带注解）到方法体结束，最多 60 行、2400 字符。 */
    static String methodSnippet(String source, String methodName) {
        String[] lines = source.replace("\r\n", "\n").split("\n");
        Pattern signature = Pattern.compile("^[^/]*\\b" + Pattern.quote(methodName) + "\\s*\\(");
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            if (signature.matcher(lines[i]).find() && !lines[i].trim().startsWith("//") && !lines[i].contains("." + methodName + "(")) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return null;
        }
        int from = Math.max(0, start - 3);
        int depth = 0;
        boolean opened = false;
        StringBuilder snippet = new StringBuilder();
        for (int i = from; i < lines.length && i < from + 60; i++) {
            snippet.append(lines[i]).append('\n');
            // 前面带上的几行（注解、上一个方法的收尾括号）不属于这个方法，不参与括号配对
            if (i < start) {
                continue;
            }
            for (char ch : lines[i].toCharArray()) {
                if (ch == '{') {
                    depth++;
                    opened = true;
                } else if (ch == '}') {
                    depth--;
                }
            }
            if (opened && depth <= 0) {
                break;
            }
        }
        return snippet.length() > 2400 ? snippet.substring(0, 2400) + "…（截断）" : snippet.toString();
    }

    /** 查方法节点、调用方、入口点；返回图谱命中状态并填充锚点。 */
    private String collectGraphEvidence(StageContext ctx, String className, String methodName,
                                        List<String> projectPaths, List<Map<String, Object>> anchors) {
        String status = "not_found";
        try {
            ApiResponse<List<Map<String, Object>>> methods = knowledgeGraphController
                    .searchMethods(className + " " + methodName, null, projectPaths, 3);
            if (methods.isSuccess() && methods.getData() != null && !methods.getData().isEmpty()) {
                status = "found";
                Map<String, Object> node = methods.getData().get(0);
                anchors.add(Map.of("source", "graph_method", "text",
                        "图谱方法：" + node.getOrDefault("className", className) + "#" + node.getOrDefault("methodName", methodName),
                        "nodeId", String.valueOf(node.getOrDefault("nodeId", ""))));
            }
        } catch (Exception e) {
            ctx.log("方法检索失败：" + e.getMessage());
        }
        try {
            ApiResponse<List<Map<String, Object>>> callers = knowledgeGraphController
                    .getCallChainsAffecting(className, methodName, null, projectPaths);
            if (callers.isSuccess() && callers.getData() != null) {
                int shown = Math.min(callers.getData().size(), 5);
                for (int i = 0; i < shown; i++) {
                    anchors.add(Map.of("source", "caller",
                            "text", "上游调用方：" + callerLabel(callers.getData().get(i))));
                }
                if (!callers.getData().isEmpty()) {
                    status = "found";
                }
            }
        } catch (Exception e) {
            ctx.log("调用链检索失败：" + e.getMessage());
        }
        try {
            ApiResponse<Map<String, Object>> entries = knowledgeGraphController
                    .getRootEntries(className, methodName, null, projectPaths);
            // 返回的 Map 永远带着 4 个键：原来把 keySet 当成了入口，锚点里写的是「[rootEntries, crossService, …]」
            if (entries.isSuccess() && hasRootEntries(entries.getData())) {
                anchors.add(Map.of("source", "entry",
                        "text", "可达入口：" + rootEntryLabels(entries.getData())));
                status = "found";
            }
        } catch (Exception e) {
            ctx.log("入口检索失败：" + e.getMessage());
        }
        return status;
    }

    static String callerLabel(Map<String, Object> caller) {
        Object cls = caller.get("className");
        Object method = caller.get("methodName");
        if (cls != null) {
            return cls + (method == null ? "" : "#" + method);
        }
        // 反查入口返回的是整条链 {entryKey, chain={深度=[节点…]}}：只留「入口键 ← 类.方法 ← …」。
        // 原来落到 String.valueOf(整张 Map)，把方法体、文件路径、行号全拍进证据锚点（2026-12-19 真机：一条锚点上千字）
        if (caller.get("chain") instanceof Map<?, ?> byDepth) {
            Map<Integer, List<Object>> ordered = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : byDepth.entrySet()) {
                Integer depth = e.getKey() instanceof Number n ? n.intValue() : depthOf(String.valueOf(e.getKey()));
                if (depth != null && e.getValue() instanceof List<?> nodes && !nodes.isEmpty()) {
                    ordered.computeIfAbsent(depth, k -> new ArrayList<>()).addAll(nodes);
                }
            }
            List<Integer> depths = new ArrayList<>(ordered.keySet());
            depths.sort(null);
            List<String> parts = new ArrayList<>();
            if (caller.get("entryKey") != null) {
                parts.add(String.valueOf(caller.get("entryKey")));
            }
            for (int i = 0; i < depths.size() && i < MAX_LABEL_DEPTH; i++) {
                List<String> level = new ArrayList<>();
                for (Object node : ordered.get(depths.get(i))) {
                    if (node instanceof Map<?, ?> m && m.get("methodName") != null) {
                        level.add(m.get("className") + "#" + m.get("methodName"));
                    }
                }
                if (level.isEmpty()) {
                    continue;
                }
                parts.add(level.size() > MAX_LABEL_LEVEL
                        ? String.join(" / ", level.subList(0, MAX_LABEL_LEVEL)) + " …共 " + level.size() + " 个"
                        : String.join(" / ", level));
            }
            if (depths.size() > MAX_LABEL_DEPTH) {
                parts.add("…共 " + depths.size() + " 层");
            }
            return String.join(" ← ", parts);
        }
        return String.valueOf(caller);
    }

    /** 上游调用链标签最多带多少层、每层带几个方法（锚点是给人和模型看的线索，不是调用链全文）。 */
    private static final int MAX_LABEL_DEPTH = 12;
    private static final int MAX_LABEL_LEVEL = 3;

    private static Integer depthOf(String key) {
        try {
            return Integer.valueOf(key);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String confidenceOf(String graphStatus, int anchorCount) {
        if ("found".equals(graphStatus) && anchorCount >= 2) {
            return "high";
        }
        return anchorCount >= 2 ? "medium" : "low";
    }

    private List<String> parseList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }
}
