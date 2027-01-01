package com.huawei.hisi.loganalysis.v2;

import com.huawei.hisi.agentflow.EvidenceAnchor;
import com.huawei.hisi.agentflow.EvidencePack;
import com.huawei.hisi.loganalysis.orchestrator.LogAnalysisDagNode;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Bridge;
import com.huawei.hisi.ram.kg.dto.CallTreeNode;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.kg.dto.MethodBodyInfo;
import com.huawei.hisi.ram.kg.dto.Seed;
import com.huawei.hisi.ram.kg.dto.SqlMapping;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日志分析 v2 的图谱取证节点：精确优先，产出带编号的证据包。
 *
 * <p>与 v1 的 {@code KgSearchNode} 的区别：
 * <ul>
 *   <li>堆栈帧本身就是精确坐标，先按「类名.方法名」精确命中，未命中才回退语义检索并标记为模糊证据；</li>
 *   <li>「抛出点」是异常栈真正的栈顶帧——可能是框架类，也可能是项目类，标签上写明是哪一种；
 *       项目代码里离栈顶最近的一帧另有角色「项目内最近调用方」，不再被当成抛出点
 *       （2026-12-14 真机实测：Spring 在 handler mapping 里抛的异常，被贴成了过滤器 {@code OtlpLoopbackFilter} 抛的）；</li>
 *   <li>除下游调用树外，还取上游调用链（谁调到了出事的方法），这是判断「症状 vs 根因」的依据；</li>
 *   <li>把抛出点的直接下游方法的源码一并取出，让模型能核对「下游返回了 null」这类说法是否属实；
 *       图谱里没有源码的方法，按堆栈的文件名与行号从本地源码读取；</li>
 *   <li>SQL 相关异常补取 Mapper 的 SQL 映射，跨服务调用补取桥接关系；</li>
 *   <li>日志首行里带请求地址时（如 {@code POST /api/x}），到图谱里找出它对应的控制器方法。</li>
 * </ul>
 *
 * <p>输出键：{@code evidencePackV2}、{@code evidenceAnchors}、{@code codeBodiesV2}、{@code upstreamChainsV2}、
 * {@code throwSiteV2}、{@code stackCallersV2}、{@code projectNearestCallerV2}、{@code stackTopFramesV2}、
 * {@code requestControllerV2}、{@code entryPoints}。
 */
@Slf4j
@Component
public class LogKgEvidenceNodeV2 implements LogAnalysisDagNode {

    static final String KEY_EVIDENCE_PACK = "evidencePackV2";
    static final String KEY_EVIDENCE_ANCHORS = "evidenceAnchors";
    static final String KEY_CODE_BODIES = "codeBodiesV2";
    static final String KEY_UPSTREAM = "upstreamChainsV2";
    /** 抛出点：最深层异常真正的第一帧（项目类或框架类），形如 {@code 类名.方法名}。 */
    static final String KEY_THROW_SITE = "throwSiteV2";
    /** 抛出点之后的帧，按离抛出点由近到远排列，即本次调用的上游。 */
    static final String KEY_STACK_CALLERS = "stackCallersV2";
    /** 项目内离栈顶最近的一帧（「项目内最近调用方」），形如 {@code 类名.方法名}；堆栈里没有项目帧时不输出。 */
    static final String KEY_PROJECT_CALLER = "projectNearestCallerV2";
    /** 最深层异常的栈顶几帧原文（含框架帧），给「规则未能确定根因」的报告如实列出。 */
    static final String KEY_STACK_TOP = "stackTopFramesV2";
    /** 日志里的请求在图谱里对应的控制器方法：className、methodName、httpMethod、urlPattern。 */
    static final String KEY_REQUEST_CONTROLLER = "requestControllerV2";

    /** 角色标签的共同前缀：抛出点后面跟「·项目类」或「·框架类」。 */
    static final String ROLE_THROW_SITE = "抛出点";
    static final String ROLE_THROW_SITE_PROJECT = ROLE_THROW_SITE + "·项目类";
    static final String ROLE_THROW_SITE_FRAMEWORK = ROLE_THROW_SITE + "·框架类";
    static final String ROLE_PROJECT_CALLER = "项目内最近调用方";
    static final String ROLE_CALLER = "调用方";
    static final String ROLE_OUTER = "外层异常调用方";
    static final String ROLE_FRAME = "堆栈帧";

    /** 栈顶原文保留的帧数。 */
    private static final int STACK_TOP_LIMIT = 6;

    /** v1 ParseNode 产出的几组帧，已经滤掉了框架类与生成方法。 */
    private static final List<String> PARSE_NODE_FRAME_KEYS =
            List.of("rootCauseFrames", "businessFrames", "keyFrames", "otherNonFrameworkFrames");

    /**
     * 一行堆栈帧。类名允许带模块前缀（{@code java.base/java.lang.Thread}），
     * 位置既可以是 {@code 文件名:行号}，也可以是 {@code Unknown Source}、{@code Native Method} 这类没有行号的写法。
     */
    private static final Pattern FRAME_LINE = Pattern.compile(
            "^\\s*at\\s+([\\w.$]+(?:/[\\w.$]+)*)\\.([\\w$<>]+)\\((?:([\\w.$]+):(\\d+)|([^()]*))\\)\\s*$");
    private static final Pattern CAUSED_BY = Pattern.compile("Caused by:");

    private static final List<String> SQL_KEYWORDS = List.of(
            "SQL", "JDBC", "MYBATIS", "HIBERNATE", "JPA", "DATAACCESS", "DUPLICATEKEY",
            "LOCKWAIT", "DEADLOCK", "CONNECTION", "RESULTSET", "STATEMENT");

    /** 一条堆栈帧及其角色。 */
    record FrameRef(String className, String methodName, String lineNumber,
                    String fileName, String simpleClassName, String role) {
        String key() {
            return className + "#" + methodName;
        }

        String methodRef() {
            return className + "." + methodName;
        }

        FrameRef withRole(String newRole) {
            return new FrameRef(className, methodName, lineNumber, fileName, simpleClassName, newRole);
        }
    }

    private final ObjectProvider<KgMcpClient> kgProvider;
    private final int maxFrames;
    private final int maxBodies;
    private final int bodyChars;
    private final int upstreamDepth;

    public LogKgEvidenceNodeV2(ObjectProvider<KgMcpClient> kgProvider,
                               @Value("${loganalysis.v2.max-frames:8}") int maxFrames,
                               @Value("${loganalysis.v2.max-bodies:6}") int maxBodies,
                               @Value("${loganalysis.v2.body-chars:1500}") int bodyChars,
                               @Value("${loganalysis.v2.upstream-depth:4}") int upstreamDepth) {
        this.kgProvider = kgProvider;
        this.maxFrames = maxFrames;
        this.maxBodies = maxBodies;
        this.bodyChars = bodyChars;
        this.upstreamDepth = upstreamDepth;
    }

    @Override
    public String name() {
        return "KgEvidenceV2";
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> input) {
        log.info("[KgEvidenceV2] 开始精确优先的图谱取证");

        EvidencePack pack = new EvidencePack();
        List<MethodBodyInfo> bodies = new ArrayList<>();
        Map<String, List<String>> upstreamChains = new LinkedHashMap<>();
        List<Entry> entryPoints = new ArrayList<>();
        // 已经取到源码的方法（类名.方法名），本地源码兜底时据此判断还缺谁
        Set<String> sourcedRefs = new HashSet<>();

        // 1. 堆栈帧本身是确定性证据，先登记
        List<FrameRef> frames = collectFrames(input);
        for (FrameRef f : frames) {
            pack.add("frame", frameSummary(f), null, f.className(), f.methodName(), null, true);
        }

        // 2. 图谱取证
        List<String> paths = parseProjectPaths((String) input.get("projectPath"));
        KgMcpClient kg = kgProvider.getIfAvailable();
        Map<String, Object> requestController = null;
        if (kg == null || paths.isEmpty()) {
            log.info("[KgEvidenceV2] 图谱不可用或未提供 projectPath，跳过图谱取证 (kg={}, paths={})",
                    kg != null, paths.size());
        } else {
            requestController = collectFromGraph(kg, paths, frames, input, pack, bodies, upstreamChains,
                    entryPoints, sourcedRefs);
        }

        // 3. 图谱里没有源码的方法，按堆栈的行号从本地文件读
        if (!paths.isEmpty()) {
            addLocalSource(paths, frames, pack, bodies, sourcedRefs);
        }

        FrameRef throwSite = frames.isEmpty() ? null : frames.get(0);
        FrameRef projectCaller = frames.stream().filter(f -> ROLE_PROJECT_CALLER.equals(f.role())).findFirst().orElse(null);
        log.info("[KgEvidenceV2] 取证完成: frames={}, throwSite={}（{}）, projectCaller={}, evidence={}, bodies={}, upstreamChains={}, entryPoints={}, requestController={}",
                frames.size(), throwSite == null ? null : throwSite.methodRef(), throwSite == null ? null : throwSite.role(),
                projectCaller == null ? null : projectCaller.methodRef(),
                pack.size(), bodies.size(), upstreamChains.size(), entryPoints.size(),
                requestController == null ? null : requestController.get("className"));

        Map<String, Object> output = new LinkedHashMap<>(input);
        output.put(KEY_EVIDENCE_PACK, pack);
        output.put(KEY_EVIDENCE_ANCHORS, pack.toMaps());
        output.put(KEY_CODE_BODIES, bodies);
        output.put(KEY_UPSTREAM, upstreamChains);
        output.put(KEY_THROW_SITE, throwSite == null ? null : throwSite.methodRef());
        output.put(KEY_STACK_CALLERS, frames.stream().skip(1).map(FrameRef::methodRef).toList());
        if (projectCaller != null) {
            output.put(KEY_PROJECT_CALLER, projectCaller.methodRef());
        }
        List<String> stackTop = LogExceptionRules.topFrames(stackTraceOf(input), STACK_TOP_LIMIT);
        if (!stackTop.isEmpty()) {
            output.put(KEY_STACK_TOP, stackTop);
        }
        if (requestController != null) {
            output.put(KEY_REQUEST_CONTROLLER, requestController);
        }
        if (!entryPoints.isEmpty()) {
            output.put("entryPoints", entryPoints);
        }
        return output;
    }

    /** 一条堆栈帧的说明：方法、位置、角色。没有行号时（Unknown Source / Native Method）不写行号。 */
    static String frameSummary(FrameRef f) {
        String where = f.lineNumber() == null
                ? "（" + (f.fileName() == null ? "位置未知" : f.fileName()) + "）"
                : String.format(" 第 %s 行（%s）", f.lineNumber(), f.fileName());
        return f.methodRef() + "()" + where + "[" + f.role() + "]";
    }

    /** 是否是抛出点（项目类或框架类）。 */
    static boolean isThrowSite(String role) {
        return role != null && role.startsWith(ROLE_THROW_SITE);
    }

    /** 是否是框架类的抛出点：这类帧不去图谱里找，也不读本地源码。 */
    static boolean isFrameworkThrowSite(String role) {
        return ROLE_THROW_SITE_FRAMEWORK.equals(role);
    }

    @SuppressWarnings("unchecked")
    private static String stackTraceOf(Map<String, Object> input) {
        if (input.get("stackTrace") instanceof String s && !s.isBlank()) {
            return s;
        }
        Map<String, Object> parsed = input.get("parsedError") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        return parsed.get("stackTrace") instanceof String s ? s : null;
    }

    /**
     * 取 v1 ParseNode 产出的帧（已滤掉框架帧），再按堆栈里的先后顺序排列：
     * 最深层异常的栈顶帧是抛出点，其后是本次调用的上游。
     */
    @SuppressWarnings("unchecked")
    List<FrameRef> collectFrames(Map<String, Object> input) {
        Set<String> kept = new HashSet<>();
        List<FrameRef> parseNodeFrames = new ArrayList<>();
        Set<String> seenInParseNode = new HashSet<>();
        for (String listKey : PARSE_NODE_FRAME_KEYS) {
            if (!(input.get(listKey) instanceof List<?> frames)) {
                continue;
            }
            for (Object o : frames) {
                if (!(o instanceof Map<?, ?> m) || m.get("className") == null || m.get("methodName") == null) {
                    continue;
                }
                Map<String, Object> f = (Map<String, Object>) m;
                kept.add(f.get("className") + "#" + f.get("methodName") + ":" + f.get("lineNumber"));
                FrameRef ref = new FrameRef(String.valueOf(f.get("className")), String.valueOf(f.get("methodName")),
                        f.get("lineNumber") == null ? null : String.valueOf(f.get("lineNumber")),
                        f.get("fileName") == null ? null : String.valueOf(f.get("fileName")),
                        f.get("simpleClassName") == null ? null : String.valueOf(f.get("simpleClassName")), ROLE_FRAME);
                if (seenInParseNode.add(ref.key())) {
                    parseNodeFrames.add(ref);
                }
            }
        }

        List<FrameRef> ordered = orderFrames(stackTraceOf(input), kept);
        if (ordered.isEmpty()) {
            // 从堆栈里排不出顺序时（例如只有 capture 载荷），退回 ParseNode 的分组顺序
            ordered = parseNodeFrames;
        }
        return ordered.size() > maxFrames ? new ArrayList<>(ordered.subList(0, maxFrames)) : ordered;
    }

    /** 一帧在堆栈里的位置：{@code Caused by} 把堆栈分成的层号，越大越深。 */
    private record PositionedFrame(int block, FrameRef frame) {
    }

    /**
     * 按堆栈原文排列帧。{@code Caused by} 把堆栈分成若干层，最后一层是最深层异常：
     * 它的第一帧就是抛出点，哪怕是框架类也要登记（标签写明「框架类」）；之后只保留项目帧
     * （ParseNode 没当成框架帧滤掉的那些），离栈顶最近的一帧是「项目内最近调用方」。
     * 抛出点与项目帧之间的框架帧不登记——夹在中间的常有二三十帧，登记了只会把证据表撑满、把项目帧挤出上限。
     */
    static List<FrameRef> orderFrames(String stackTrace, Set<String> kept) {
        if (stackTrace == null || stackTrace.isBlank()) {
            return List.of();
        }
        List<PositionedFrame> parsed = new ArrayList<>();
        int block = 0;
        int deepest = -1;
        for (String line : stackTrace.split("\n")) {
            if (CAUSED_BY.matcher(line).find()) {
                block++;
                continue;
            }
            Matcher m = FRAME_LINE.matcher(line);
            if (!m.matches()) {
                continue;
            }
            String className = m.group(1);
            String methodName = m.group(2);
            String lineNumber = m.group(4);
            String fileName = m.group(3) != null ? m.group(3) : (m.group(5) == null || m.group(5).isBlank() ? null : m.group(5).strip());
            int dot = className.lastIndexOf('.');
            parsed.add(new PositionedFrame(block, new FrameRef(className, methodName, lineNumber, fileName,
                    dot < 0 ? className : className.substring(dot + 1), ROLE_FRAME)));
            deepest = Math.max(deepest, block);
        }
        if (parsed.isEmpty()) {
            return List.of();
        }
        // deepest 在上面的循环里被反复赋值，lambda 只能捕获事实上不变的副本
        final int deepestBlock = deepest;

        // 最深层异常的第一帧：真正的抛出点
        PositionedFrame top = parsed.stream().filter(p -> p.block() == deepestBlock).findFirst().orElse(null);

        // 项目帧：由内向外逐层排列，同一方法只留第一次出现
        Set<String> seen = new HashSet<>();
        List<PositionedFrame> project = new ArrayList<>();
        for (int b = deepestBlock; b >= 0; b--) {
            for (PositionedFrame p : parsed) {
                if (p.block() != b) {
                    continue;
                }
                FrameRef ref = p.frame();
                if (kept.contains(ref.className() + "#" + ref.methodName() + ":" + ref.lineNumber())
                        && seen.add(ref.className() + "#" + ref.methodName())) {
                    project.add(p);
                }
            }
        }

        List<FrameRef> out = new ArrayList<>();
        boolean topIsProject = top != null && !project.isEmpty() && sameFrame(top.frame(), project.get(0).frame());
        if (top != null && !topIsProject) {
            out.add(top.frame().withRole(ROLE_THROW_SITE_FRAMEWORK));
        }
        boolean callerAssigned = false;
        for (PositionedFrame p : project) {
            String role;
            if (topIsProject && out.isEmpty()) {
                role = ROLE_THROW_SITE_PROJECT;
            } else if (!callerAssigned) {
                role = ROLE_PROJECT_CALLER;
                callerAssigned = true;
            } else {
                role = p.block() == deepestBlock ? ROLE_CALLER : ROLE_OUTER;
            }
            out.add(p.frame().withRole(role));
        }
        return out;
    }

    private static boolean sameFrame(FrameRef a, FrameRef b) {
        return a.key().equals(b.key()) && String.valueOf(a.lineNumber()).equals(String.valueOf(b.lineNumber()));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> collectFromGraph(KgMcpClient kg, List<String> paths, List<FrameRef> frames,
                                                 Map<String, Object> input, EvidencePack pack,
                                                 List<MethodBodyInfo> bodies, Map<String, List<String>> upstreamChains,
                                                 List<Entry> entryPoints, Set<String> sourcedRefs) {
        // 框架类的抛出点（如 Spring 的 handler mapping）不去图谱里找：项目图谱里没有它，语义检索只会带回不相干的结果
        List<FrameRef> projectFrames = frames.stream().filter(f -> !isFrameworkThrowSite(f.role())).toList();

        // 1. 逐帧定位：精确优先，未命中才回退语义检索
        List<String> matchedNodeIds = new ArrayList<>();
        List<String> exactRefs = new ArrayList<>();
        // 精确命中的节点所属仓库/作用域：多条仓库里有同名类时，下游/上游/入口查询不能再用全量多仓，
        // 否则 calleesTree/rootEntries 按 className+methodName 会命中另一个仓库的同名类（v8 多仓实测：
        // LogAnalysisController 同时存在于 v5-root / v4 / legacy，抛出点命中 v5-root，下游 ApiResponse 却取到 v4）。
        Map<String, String> exactPathByRef = new LinkedHashMap<>();
        for (FrameRef f : projectFrames) {
            List<Seed> seeds = safe(() -> kg.representativeMethod(f.className(), paths, 30), "representativeMethod");
            List<Seed> exact = seeds.stream().filter(s -> f.methodName().equals(methodOf(s.nodeId()))).toList();
            if (!exact.isEmpty()) {
                matchedNodeIds.add(exact.get(0).nodeId());
                exactRefs.add(f.methodRef());
                String nodePath = pathOfNodeId(exact.get(0).nodeId(), paths);
                if (nodePath != null && !nodePath.isBlank()) {
                    exactPathByRef.put(f.methodRef(), nodePath);
                }
                pack.add("method", "精确命中 " + f.methodRef() + "（" + exact.size() + " 个重载）",
                        exact.get(0).nodeId(), f.className(), f.methodName(), null, true);
            } else {
                String query = (f.simpleClassName() != null ? f.simpleClassName() : f.className()) + " " + f.methodName();
                List<Seed> fuzzy = safe(() -> kg.hybridSearch(query, paths, 3), "hybridSearch");
                Seed first = fuzzy.stream().filter(s -> methodOf(s.nodeId()) != null).findFirst().orElse(null);
                if (first != null) {
                    pack.add("semantic", "未精确命中，语义相近：" + methodRef(first.nodeId())
                                    + (first.summary() != null ? " — " + first.summary() : ""),
                            first.nodeId(), classOf(first.nodeId()), methodOf(first.nodeId()), null, false);
                }
            }
        }

        // 2. 抛出点的下游调用树：既是证据，也用来取直接下游方法的源码，供模型核对
        FrameRef throwSite = frames.get(0);
        List<String> calleeNodeIds = new ArrayList<>();
        if (!isFrameworkThrowSite(throwSite.role()) && exactRefs.contains(throwSite.methodRef())) {
            List<String> throwPaths = pathsForFrame(throwSite, exactPathByRef, paths);
            CallTreeNode tree = safeCall(() -> kg.calleesTree(throwSite.className(), throwSite.methodName(), throwPaths, 2), "calleesTree");
            List<String> callees = new ArrayList<>();
            flatten(tree, 12, callees);
            if (!callees.isEmpty()) {
                pack.add("downstream", throwSite.methodRef() + "（抛出点）的下游调用：" + callees,
                        null, throwSite.className(), throwSite.methodName(), null, true);
            }
            if (tree != null) {
                for (CallTreeNode child : tree.children()) {
                    if (child.nodeId() != null && !calleeNodeIds.contains(child.nodeId()) && calleeNodeIds.size() < 3) {
                        calleeNodeIds.add(child.nodeId());
                    }
                }
            }
        }

        // 3. 源码：精确命中的方法，加上抛出点的直接下游方法
        if (!matchedNodeIds.isEmpty()) {
            List<String> uniqueIds = new ArrayList<>(new LinkedHashSet<>(matchedNodeIds));
            List<String> ids = uniqueIds.subList(0, Math.min(maxBodies, uniqueIds.size()));
            addBodies(safe(() -> kg.loadMethodBodies(ids, paths), "loadMethodBodies"), pack, bodies, false, sourcedRefs);
        }
        if (!calleeNodeIds.isEmpty()) {
            addBodies(safe(() -> kg.loadMethodBodies(calleeNodeIds, paths), "loadMethodBodies"), pack, bodies, true, sourcedRefs);
        }

        // 4. 上游调用链：抛出点优先，再看一个项目内的调用方
        for (FrameRef f : projectFrames.stream().limit(2).filter(f -> exactRefs.contains(f.methodRef())).toList()) {
            List<String> framePaths = pathsForFrame(f, exactPathByRef, paths);
            List<Entry> callers = safe(() -> kg.affecting(f.className(), f.methodName(), framePaths, upstreamDepth), "affecting");
            List<String> chain = callers.stream()
                    .map(e -> methodRef(e.nodeId()))
                    .filter(r -> r != null)
                    .distinct()
                    .limit(12)
                    .toList();
            if (!chain.isEmpty()) {
                upstreamChains.put(f.key(), chain);
                pack.add("upstream", "谁调用了 " + f.methodRef() + "（深度≤" + upstreamDepth + "）："
                                + String.join(" ← ", chain),
                        null, f.className(), f.methodName(), null, true);
            }
        }

        // 5. 入口点：调用方帧优先（没有则用抛出点）
        List<FrameRef> entryTargets = projectFrames.stream().skip(1).limit(3).toList();
        if (entryTargets.isEmpty()) {
            entryTargets = projectFrames.stream().limit(1).toList();
        }
        for (FrameRef f : entryTargets) {
            List<String> framePaths = pathsForFrame(f, exactPathByRef, paths);
            List<Entry> entries = safe(() -> kg.rootEntries(f.className(), f.methodName(), framePaths), "rootEntries");
            entryPoints.addAll(entries);
            if (!entries.isEmpty()) {
                pack.add("entry", "可达 " + f.methodRef() + " 的入口点：" + entries.stream()
                                .map(e -> methodRef(e.nodeId()) + "(" + e.type() + ")").limit(6).toList(),
                        null, f.className(), f.methodName(), null, true);
            }
        }

        // 6. SQL 映射：仅当异常与数据库相关且堆栈里有 Mapper / DAO 帧时
        if (isSqlRelated(input)) {
            frames.stream()
                    .filter(f -> f.className().endsWith("Mapper") || f.className().endsWith("Dao"))
                    .limit(2)
                    .forEach(f -> {
                        for (SqlMapping sql : safe(() -> kg.mybatisSql(f.className(), paths), "mybatisSql")) {
                            pack.add("sql", "Mapper " + sql.mapperInterface() + "." + f.methodName()
                                            + " → " + sql.statementType() + "，涉及字段 " + sql.tableFields(),
                                    null, f.className(), f.methodName(), null, true);
                        }
                    });
        }

        // 7. 跨服务调用：抛出点在图谱中的节点
        if (!matchedNodeIds.isEmpty()) {
            String nodeId = matchedNodeIds.get(0);
            for (Bridge b : safe(() -> kg.bridges(nodeId, paths), "bridges")) {
                pack.add("bridge", "跨服务调用：" + b.bridgeType() + " → " + b.target(),
                        b.nodeId(), null, null, null, true);
            }
        }

        // 8. 日志里的请求地址对应的控制器方法：规则结论里的「相关位置」靠它落到具体方法上
        LogExceptionRules.Facts facts = LogExceptionRules.factsOf(input);
        return facts.requestPath() == null ? null : resolveRequestController(kg, paths, facts, pack);
    }

    /** 从 nodeId 解析所属作用域（id 模式 repo_xxx:...；path 模式匹配已知路径前缀）。 */
    static String pathOfNodeId(String nodeId, List<String> paths) {
        if (nodeId == null || nodeId.isBlank()) {
            return null;
        }
        if (nodeId.startsWith("repo_")) {
            int colon = nodeId.indexOf(':');
            return colon > 0 ? nodeId.substring(0, colon) : null;
        }
        if (paths != null) {
            for (String p : paths) {
                if (p != null && !p.isBlank() && nodeId.startsWith(p + ":")) {
                    return p;
                }
            }
        }
        return null;
    }

    /** 精确命中节点所属的作用域清单；未知时退回全部入参路径。 */
    private static List<String> pathsForFrame(FrameRef f, Map<String, String> exactPathByRef, List<String> allPaths) {
        String p = exactPathByRef.get(f.methodRef());
        return p != null && !p.isBlank() ? List.of(p) : allPaths;
    }

    /**
     * 日志里的请求（如 {@code POST /api/x}）落在哪个控制器方法上：拿图谱里的 HTTP 入口按路径逐段比对，
     * 路径模板里的变量段按通配处理。同一路径有多个方法时优先取与请求方法一致的那个；
     * 都不一致时取第一个——这正好说明「该地址存在，但不支持这次用的请求方法」。
     */
    private Map<String, Object> resolveRequestController(KgMcpClient kg, List<String> paths,
                                                         LogExceptionRules.Facts facts, EvidencePack pack) {
        String requestPath = facts.requestPath();
        List<Entry> entries = safe(() -> kg.entryPoints(paths, "HTTP"), "entryPoints");
        List<Entry> samePath = entries.stream()
                .filter(e -> urlMatches(e.urlPattern(), requestPath))
                .toList();
        if (samePath.isEmpty()) {
            return null;
        }
        Entry best = samePath.stream()
                .filter(e -> supportsMethod(e.httpMethod(), facts.requestMethod()))
                .findFirst()
                .orElse(samePath.get(0));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("className", best.className());
        out.put("methodName", best.methodName());
        if (best.httpMethod() != null) {
            out.put("httpMethod", best.httpMethod());
        }
        if (best.urlPattern() != null) {
            out.put("urlPattern", best.urlPattern());
        }
        if (best.nodeId() != null) {
            out.put("nodeId", best.nodeId());
        }
        pack.add("entry", "日志里的请求 " + LogExceptionRules.requestText(facts.requestMethod(), requestPath)
                        + " 对应的控制器方法：" + best.className() + "." + best.methodName()
                        + (best.httpMethod() == null ? "" : "（该地址声明的请求方法：" + best.httpMethod() + "）"),
                best.nodeId(), best.className(), best.methodName(), null, true);
        return out;
    }

    /** 请求路径与图谱里的路径模板（变量段写成 {}）是否对得上：逐段比对，长度要相同，模板段含花括号即视为通配。 */
    static boolean urlMatches(String urlPattern, String requestPath) {
        if (urlPattern == null || urlPattern.isBlank() || requestPath == null || requestPath.isBlank()) {
            return false;
        }
        String[] pattern = stripSlashes(urlPattern);
        String[] actual = stripSlashes(requestPath);
        if (pattern.length != actual.length) {
            return false;
        }
        for (int i = 0; i < pattern.length; i++) {
            // {id}、{id:[0-9]+} 这类变量段
            if (pattern[i].contains("{")) {
                continue;
            }
            if (!pattern[i].equals(actual[i])) {
                return false;
            }
        }
        return true;
    }

    /** 图谱里一个入口的请求方法可能是「GET」「GET,POST」或「ANY」，判断它是否涵盖某个方法。 */
    static boolean supportsMethod(String declared, String method) {
        if (declared == null || declared.isBlank() || method == null || method.isBlank()) {
            return false;
        }
        for (String m : declared.split("[,;\\s]+")) {
            if (m.equalsIgnoreCase(method) || "ANY".equalsIgnoreCase(m) || "*".equals(m)) {
                return true;
            }
        }
        return false;
    }

    private static String[] stripSlashes(String p) {
        String s = p.strip();
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.split("/");
    }

    /** 把方法体登记为源码证据；{@code callee} 为真时注明它是抛出点的直接下游方法。 */
    private void addBodies(List<MethodBodyInfo> loaded, EvidencePack pack, List<MethodBodyInfo> bodies,
                           boolean callee, Set<String> sourcedRefs) {
        for (MethodBodyInfo body : loaded) {
            if (body == null || body.methodBody() == null || body.methodBody().isBlank()) {
                continue;
            }
            String trimmed = body.methodBody().length() > bodyChars
                    ? body.methodBody().substring(0, bodyChars) + "\n// …（已截断）" : body.methodBody();
            bodies.add(new MethodBodyInfo(body.nodeId(), body.className(), body.methodName(),
                    body.description(), trimmed, body.filePath()));
            pack.add("source", "源码 " + body.className() + "." + body.methodName() + "()"
                            + (body.filePath() != null ? "（" + body.filePath() + "）" : "")
                            + (callee ? "，抛出点的直接下游方法" : ""),
                    body.nodeId(), body.className(), body.methodName(), body.filePath(), true);
            sourcedRefs.add(body.className() + "." + body.methodName());
        }
    }

    /**
     * 图谱里没有源码的方法，按堆栈的文件名与行号从本地源码读取。
     * 只处理最前面的帧（抛出点与第一个调用方）——它们是判断根因最需要的两段代码。
     */
    private void addLocalSource(List<String> paths, List<FrameRef> frames, EvidencePack pack,
                                List<MethodBodyInfo> bodies, Set<String> sourcedRefs) {
        for (FrameRef f : frames.stream().filter(f -> !isFrameworkThrowSite(f.role())).limit(2).toList()) {
            if (sourcedRefs.contains(f.methodRef()) || f.lineNumber() == null) {
                continue;
            }
            int line;
            try {
                line = Integer.parseInt(f.lineNumber().trim());
            } catch (NumberFormatException e) {
                continue;
            }
            boolean throwSite = isThrowSite(f.role());
            SourceSnippetReader.Snippet snippet = SourceSnippetReader.read(paths, f.className(), f.methodName(), line,
                    throwSite ? "异常在这里抛出" : "堆栈指向这一行");
            if (snippet == null) {
                continue;
            }
            bodies.add(new MethodBodyInfo(null, f.className(), f.methodName(), null, snippet.text(), snippet.filePath()));
            // 写清楚「省略的是无关上下文、抛出行本身就在片段里」：模型曾把片段开头的「上方省略 N 行」误读成抛出点被截掉了
            pack.add("source", "源码 " + f.methodRef() + "()（" + snippet.filePath() + "），按堆栈行号从本地文件截取的片段：第 "
                            + line + " 行是" + (throwSite ? "抛出点" : "堆栈指向的行")
                            + "，这一行就在下面的「源码片段」里并用 <-- 注释标出；片段首尾省略的只是与它无关的上下文",
                    null, f.className(), f.methodName(), snippet.filePath(), true);
            sourcedRefs.add(f.methodRef());
        }
    }

    @SuppressWarnings("unchecked")
    private boolean isSqlRelated(Map<String, Object> input) {
        Map<String, Object> parsed = (Map<String, Object>) input.get("parsedError");
        String text = "";
        if (parsed != null) {
            text += " " + str(parsed.get("rootCauseException")) + " " + str(parsed.get("errorType")) + " "
                    + str(parsed.get("fullMessage"));
        }
        text += " " + str(input.get("message"));
        String upper = text.toUpperCase(Locale.ROOT);
        return SQL_KEYWORDS.stream().anyMatch(upper::contains);
    }

    private void flatten(CallTreeNode node, int limit, List<String> out) {
        if (node == null || out.size() >= limit) {
            return;
        }
        for (CallTreeNode child : node.children()) {
            if (out.size() >= limit) {
                return;
            }
            String ref = child.className() + "." + child.methodName();
            if (!out.contains(ref)) {
                out.add(ref);
            }
            flatten(child, limit, out);
        }
    }

    /** 图谱节点 ID 形如 {@code projectPath:className.methodName.sigHash}，拆出方法名；解析不了返回 null。 */
    static String methodOf(String nodeId) {
        int dot = nodeId == null ? -1 : nodeId.lastIndexOf('.');
        if (dot <= 0) {
            return null;
        }
        String head = nodeId.substring(0, dot);
        int sep = head.lastIndexOf('.');
        return sep < 0 ? null : head.substring(sep + 1);
    }

    /** 拆出节点 ID 里的类名；解析不了返回 null。 */
    static String classOf(String nodeId) {
        int dot = nodeId == null ? -1 : nodeId.lastIndexOf('.');
        if (dot <= 0) {
            return null;
        }
        String head = nodeId.substring(0, dot);
        int sep = head.lastIndexOf('.');
        if (sep < 0) {
            return null;
        }
        return head.substring(head.lastIndexOf(':') + 1, sep);
    }

    static String methodRef(String nodeId) {
        String method = methodOf(nodeId);
        String className = classOf(nodeId);
        return method != null && className != null ? className + "." + method : null;
    }

    /** projectPath 支持逗号分隔的多路径。 */
    static List<String> parseProjectPaths(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String p : raw.split("[,;]")) {
            if (!p.isBlank() && !out.contains(p.trim())) {
                out.add(p.trim());
            }
        }
        return out;
    }

    /** 图谱查询失败不应中断分析流程：记日志并返回空结果。 */
    private static <T> List<T> safe(Supplier<List<T>> call, String op) {
        try {
            List<T> result = call.get();
            return result == null ? List.of() : result;
        } catch (Exception e) {
            log.warn("[KgEvidenceV2] 图谱查询 {} 失败，按空结果继续: {}", op, e.getMessage());
            return List.of();
        }
    }

    private static <T> T safeCall(Supplier<T> call, String op) {
        try {
            return call.get();
        } catch (Exception e) {
            log.warn("[KgEvidenceV2] 图谱查询 {} 失败，按空结果继续: {}", op, e.getMessage());
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
