package com.huawei.hisi.archdiagnosis.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.ArrayCreationLevel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.ReferenceType;
import com.huawei.hisi.ram.kg.SourceFreshness;
import lombok.extern.slf4j.Slf4j;
import com.huawei.hisi.v8.V8Identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 源码级架构扫描（F15）：分层违规、循环依赖、超大类，三项都直接读源码得出，不依赖图谱、不调模型。
 *
 * <p>为什么要直接读源码：2026-12-14 真机实测，架构诊断报告里这三块全是空的——图谱那条链路一项都没查出来，
 * 同一个仓库手工数却有 25 个控制器直接持有仓库或驱动、最大的类 4250 行。所以这里用 JavaParser 解析 AST，判到「类 → 它依赖的类型」：
 * 字段、构造参数、方法参数、返回值、局部变量、继承 / 实现、new、静态调用里出现的类型都算，不看字段名叫什么。
 *
 * <p>只认主源码（复用 {@link SourceFreshness} 的文件清单，排除测试源集与构建目录）；只解析 Java，Kotlin 文件跳过并计数。
 * 逐个文件解析、只留摘要（每个类出现过的类型名和 import 表），不把语法树留在内存里；全部登记完再统一解析类型名。
 */
@Slf4j
public final class SourceArchitectureScanner {

    private SourceArchitectureScanner() {
    }

    /**
     * 超大类的行数阈值。依据：Checkstyle {@code FileLength} 的默认上限是 2000 行，SonarQube「文件不要太长」
     * （java:S138）默认 750 行有效代码；1500 取两者之间——一般的大控制器、大服务类不至于触发，
     * 像 HiSi 自己 4250 行的 {@code KnowledgeGraphController} 这种离群值一定会被列出来。行数按文件物理行算。
     */
    public static final int GOD_CLASS_MAX_LINES = 1500;

    /**
     * 超大类的方法数阈值。依据：SonarQube「类的方法不要太多」（java:S6544）默认 35 个，PMD 的 GodClass 规则在
     * WMC ≥ 47 时报；60 取两者之上——这里只数声明在顶层类上的方法、不折算复杂度，所以阈值比按复杂度算的略宽。
     */
    public static final int GOD_CLASS_MAX_METHODS = 60;

    /** 最多列这么多条分层违规明细（控制器 × 它依赖的基础设施类型）；超出只在计数里体现。 */
    public static final int MAX_LAYER_VIOLATIONS = 500;
    /** 循环依赖最多列这么多组（包级、类级各算）。 */
    public static final int MAX_CYCLES = 50;

    static final String KIND_REPOSITORY = "REPOSITORY";
    static final String KIND_MAPPER = "MAPPER";
    static final String KIND_DAO = "DAO";
    static final String KIND_ENTITY_MANAGER = "ENTITY_MANAGER";
    static final String KIND_JDBC = "JDBC";
    static final String KIND_DRIVER = "DRIVER";
    static final String KIND_DATASOURCE = "DATASOURCE";
    /** 类别的固定顺序（报告里按这个顺序列）。 */
    static final List<String> KIND_ORDER = List.of(KIND_REPOSITORY, KIND_MAPPER, KIND_DAO, KIND_ENTITY_MANAGER,
            KIND_JDBC, KIND_DRIVER, KIND_DATASOURCE);

    /** 一个顶层类。 */
    public record ClassInfo(String className, String packageName, String filePath,
                            long lines, int methodCount, boolean controller) {
    }

    /**
     * 分层违规：控制器直接依赖仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源。
     *
     * @param dependsOn    被依赖类型的简单名
     * @param dependsOnFqn 全限定名：项目里的类是它所属的顶层类；外部类型是显式 import 的那个；都对不上时为 null
     * @param kind         REPOSITORY / MAPPER / DAO / ENTITY_MANAGER / JDBC / DRIVER / DATASOURCE
     * @param via          这条依赖出现在哪：FIELD / CONSTRUCTOR_PARAM / METHOD_PARAM / RETURN_TYPE / LOCAL_VAR / EXTENDS / NEW …
     * @param member       相关的成员名（字段名、参数名、方法名），没有时为 null
     * @param line         源码行号，取不到时为 null
     */
    public record LayerViolation(String className, String packageName, String filePath, String dependsOn,
                                 String dependsOnFqn, String kind, String via, String member, Integer line) {
    }

    /** 超大类：行数或方法数超限。 */
    public record OversizedClass(String className, String packageName, String filePath,
                                 long lines, int methodCount, List<String> reasons) {
    }

    /** 一组循环依赖：成员（升序）和组内的依赖条数。 */
    public record Cycle(List<String> members, int edgeCount) {
        public int size() {
            return members.size();
        }
    }

    /** 一次扫描的结果。 {@code applicable} 为 false（没有解析到任何 Java 主源码）时各项为空，不能据此说「没有问题」。 */
    public static final class Result {
        private final boolean applicable;
        private final int scannedFiles;
        private final int parseFailures;
        private final int kotlinFilesSkipped;
        private final List<ClassInfo> classes;
        private final List<LayerViolation> layerViolations;
        private final int controllerCount;
        private final int violatingControllerCount;
        private final Map<String, Integer> violationsByKind;
        private final List<OversizedClass> oversizedClasses;
        private final List<Cycle> packageCycles;
        private final boolean packageCyclesTruncated;
        private final List<Cycle> classCycles;
        private final boolean classCyclesTruncated;
        private final Map<String, Integer> packages;
        /** 全限定名 → 类；简单名 → 全限定名们。给「图谱里的类还在不在」「包名是什么」用。 */
        private final Map<String, ClassInfo> byFqn;
        private final Map<String, List<String>> bySimple;
        /** 解析不了、只按文件名登记的类（简单名） */
        private final Set<String> placeholders;
        /** 框架入口（启动类 / 框架按注解回调的类）的全限定名 → 原因；嵌套类带 {@code $}，各自单独记。 */
        private final Map<String, String> frameworkEntries;

        Result(boolean applicable, int scannedFiles, int parseFailures, int kotlinFilesSkipped,
               List<ClassInfo> classes, List<LayerViolation> layerViolations, int controllerCount,
               int violatingControllerCount, Map<String, Integer> violationsByKind, List<OversizedClass> oversizedClasses,
               List<Cycle> packageCycles, boolean packageCyclesTruncated,
               List<Cycle> classCycles, boolean classCyclesTruncated, Map<String, Integer> packages,
               Map<String, ClassInfo> byFqn, Map<String, List<String>> bySimple, Set<String> placeholders,
               Map<String, String> frameworkEntries) {
            this.applicable = applicable;
            this.scannedFiles = scannedFiles;
            this.parseFailures = parseFailures;
            this.kotlinFilesSkipped = kotlinFilesSkipped;
            this.classes = classes;
            this.layerViolations = layerViolations;
            this.controllerCount = controllerCount;
            this.violatingControllerCount = violatingControllerCount;
            this.violationsByKind = violationsByKind;
            this.oversizedClasses = oversizedClasses;
            this.packageCycles = packageCycles;
            this.packageCyclesTruncated = packageCyclesTruncated;
            this.classCycles = classCycles;
            this.classCyclesTruncated = classCyclesTruncated;
            this.packages = packages;
            this.byFqn = byFqn;
            this.bySimple = bySimple;
            this.placeholders = placeholders;
            this.frameworkEntries = frameworkEntries;
        }

        /** 扫描适不适用：一个 Java 主源码都没解析到（目录不可读、不是 Java 仓库）时为 false。 */
        public boolean applicable() {
            return applicable;
        }

        public int scannedFiles() {
            return scannedFiles;
        }

        /** 解析失败的文件数（语法太新、文件损坏）；这些文件只按文件名登记，没有依赖信息。 */
        public int parseFailures() {
            return parseFailures;
        }

        public int kotlinFilesSkipped() {
            return kotlinFilesSkipped;
        }

        public List<ClassInfo> classes() {
            return classes;
        }

        public List<LayerViolation> layerViolations() {
            return layerViolations;
        }

        /** 控制器总数（类名以 Controller 结尾，或标了 @Controller / @RestController）。 */
        public int controllerCount() {
            return controllerCount;
        }

        /** 直接依赖了仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源的控制器个数。 */
        public int violatingControllerCount() {
            return violatingControllerCount;
        }

        /** 分层违规按类别计数（控制器 × 类型）。 */
        public Map<String, Integer> violationsByKind() {
            return violationsByKind;
        }

        public List<OversizedClass> oversizedClasses() {
            return oversizedClasses;
        }

        public List<Cycle> packageCycles() {
            return packageCycles;
        }

        public boolean packageCyclesTruncated() {
            return packageCyclesTruncated;
        }

        public List<Cycle> classCycles() {
            return classCycles;
        }

        public boolean classCyclesTruncated() {
            return classCyclesTruncated;
        }

        /** 包 → 顶层类数，按包名升序。 */
        public Map<String, Integer> packages() {
            return packages;
        }

        /** 图谱里的类名（全限定名或简单名，嵌套类带 {@code $}）在当前源码里还有没有对应的文件。 */
        public boolean classExists(String className) {
            return locate(className) != Locate.MISSING;
        }

        /** 这个类名只能按简单名对上、并且同名的不止一个：判不了，调用方当作「说不准」。 */
        public boolean isAmbiguous(String className) {
            return locate(className) == Locate.AMBIGUOUS;
        }

        /** 类名对应的包名（从源码的 package 声明来）；对不上或有歧义时为 null。 */
        public String packageOf(String className) {
            if (className == null || className.isBlank()) {
                return null;
            }
            ClassInfo info = byFqn.get(outerName(className.strip()));
            if (info == null) {
                List<String> cands = bySimple.get(outerName(className.strip()));
                info = cands != null && cands.size() == 1 ? byFqn.get(cands.get(0)) : null;
            }
            return info == null ? null : info.packageName();
        }

        /**
         * 这个类是不是框架入口（启动类 / 框架按注解回调的类）：是的话返回原因（{@code main 方法}、{@code 类上标了 @Configuration} …），
         * 不是或对不上时返回 null。图谱里嵌套类写成 {@code Outer$Inner}，这里登记的是 {@code Outer.Inner}；
         * 只有简单名的条目要同名类唯一才判得了。
         */
        public String frameworkEntryReason(String className) {
            if (className == null || className.isBlank()) {
                return null;
            }
            String name = className.strip();
            if (name.indexOf('.') >= 0) {
                // 带包名的全限定名：图谱里嵌套类写成 Outer$Inner，这里登记的是 Outer.Inner
                return frameworkEntries.get(name.replace('$', '.'));
            }
            int dollar = name.indexOf('$');
            if (dollar < 0) {
                List<String> cands = bySimple.get(name);
                return cands != null && cands.size() == 1 ? frameworkEntries.get(cands.get(0)) : null;
            }
            List<String> cands = bySimple.get(name.substring(0, dollar));
            return cands != null && cands.size() == 1
                    ? frameworkEntries.get(cands.get(0) + name.substring(dollar).replace('$', '.')) : null;
        }

        private enum Locate { PRESENT, AMBIGUOUS, MISSING }

        private Locate locate(String className) {
            if (className == null || className.isBlank()) {
                return Locate.PRESENT; // 没有类名的条目不判
            }
            String outer = outerName(className.strip());
            if (byFqn.containsKey(outer)) {
                return Locate.PRESENT;
            }
            List<String> cands = bySimple.get(outer);
            if (cands == null) {
                // 解析不了的文件只按文件名登记过（拿不到 package 声明）：全限定名的最后一段正好是这么一个文件时，
                // 说不准它是不是还在——不当成「已不存在」
                int dot = outer.lastIndexOf('.');
                String simple = dot > 0 ? outer.substring(dot + 1) : null;
                List<String> byFileName = simple == null ? null : bySimple.get(simple);
                if (byFileName != null && placeholders.containsAll(byFileName)) {
                    return byFileName.size() == 1 ? Locate.PRESENT : Locate.AMBIGUOUS;
                }
                return Locate.MISSING;
            }
            return cands.size() == 1 ? Locate.PRESENT : Locate.AMBIGUOUS;
        }
    }

    /** 嵌套类 {@code Outer$Inner} 的外层类名。 */
    static String outerName(String className) {
        int dollar = className.indexOf('$');
        return dollar > 0 ? className.substring(0, dollar) : className;
    }

    /** 全限定名的最后一段（嵌套类带 {@code $} 的也切到段尾）。 */
    static String shortName(String className) {
        if (className == null) {
            return "?";
        }
        int cut = Math.max(className.lastIndexOf('.'), className.lastIndexOf('$'));
        return cut >= 0 ? className.substring(cut + 1) : className;
    }

    // ─────────────────────── 扫描 ───────────────────────

    /** 扫描若干个仓库根目录；目录不可读、不是 Java 仓库时得到 {@code applicable=false} 的结果。 */
    public static Result scan(List<String> projectPaths) {
        Set<Path> seen = new LinkedHashSet<>();
        List<Path> javaFiles = new ArrayList<>();
        int kotlin = 0;
        if (projectPaths != null) {
            for (String root : projectPaths) {
                if (root == null || root.isBlank() || !Files.isDirectory(V8Identity.javaPath(root))) {
                    continue;
                }
                for (SourceFreshness.SourceFile source : SourceFreshness.index(V8Identity.javaPath(root)).sources()) {
                    if (source.kotlin()) {
                        kotlin++;
                    } else if (seen.add(source.path())) {
                        javaFiles.add(source.path());
                    }
                }
            }
        }
        if (javaFiles.isEmpty()) {
            return new Result(false, 0, 0, kotlin, List.of(), List.of(), 0, 0, Map.of(), List.of(),
                    List.of(), false, List.of(), false, Map.of(), Map.of(), Map.of(), Set.of(), Map.of());
        }
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
        Registry registry = new Registry();
        int parseFailures = 0;
        for (Path file : javaFiles) {
            if (!scanFile(parser, file, registry)) {
                parseFailures++;
            }
        }
        return registry.finish(javaFiles.size(), parseFailures, kotlin);
    }

    /** 解析一个文件并登记里面的顶层类；解析不了时按文件名登记一个占位的类（这样它不会被当成「已不存在」）。 */
    private static boolean scanFile(JavaParser parser, Path file, Registry registry) {
        String text;
        long lines;
        try {
            text = read(file);
            lines = text.lines().count();
        } catch (IOException | RuntimeException e) {
            return false;
        }
        String rel = file.toString().replace('\\', '/');
        try {
            ParseResult<CompilationUnit> parsed = parser.parse(text);
            if (parsed.isSuccessful() && parsed.getResult().isPresent()) {
                collect(parsed.getResult().get(), rel, lines, registry);
                return true;
            }
            log.debug("[SourceArch] 解析不了 {}: {}", rel, parsed.getProblems());
        } catch (RuntimeException | StackOverflowError e) {
            // 个别文件语法太新或者太大：记一笔，不拖垮整次扫描
            log.debug("[SourceArch] 解析出错 {}: {}", rel, e.toString());
        }
        registry.registerPlaceholder(rel, lines);
        return false;
    }

    private static void collect(CompilationUnit cu, String file, long fileLines, Registry registry) {
        String pkg = cu.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        List<TypeDeclaration<?>> types = cu.getTypes();
        for (int i = 0; i < types.size(); i++) {
            TypeDeclaration<?> type = types.get(i);
            // 主类型（文件里第一个顶层类型）按整个文件算行数（和 wc -l 一致）；同文件里的其它顶层类按自己的声明范围算。
            // 不能拿 getPrimaryType() 来比：它每次返回的是一份克隆，引用永远不相等
            long lines = i == 0 ? fileLines
                    : type.getRange().map(r -> (long) (r.end.line - r.begin.line + 1)).orElse(0L);
            registry.register(new ClassInfo(fqn(pkg, type.getNameAsString()), pkg, file, lines,
                    declaredMethods(type), isController(type)), type, cu, pkg);
        }
    }

    /**
     * 读一个源码文件。按 UTF-8 宽松解码：不是 UTF-8 的文件（GBK 注释之类）不会抛异常，坏字节变成替换符——
     * 行数照旧，代码里的类名、类型名都是 ASCII，不受影响。
     */
    private static String read(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    /** 直接声明在这个类型上的方法数（不含构造器、嵌套类和匿名类里的）。 */
    private static int declaredMethods(TypeDeclaration<?> type) {
        int n = 0;
        for (MethodDeclaration m : type.findAll(MethodDeclaration.class)) {
            if (m.getParentNode().map(p -> p == type).orElse(false)) {
                n++;
            }
        }
        return n;
    }

    /** 类名以 Controller 结尾，或者类上标了 @RestController / @Controller（与项目现状那条链路的口径一致）。 */
    static boolean isController(TypeDeclaration<?> type) {
        if (type.getNameAsString().endsWith("Controller")) {
            return true;
        }
        for (AnnotationExpr a : type.getAnnotations()) {
            String n = a.getNameAsString();
            if ("Controller".equals(n) || "RestController".equals(n)
                    || n.endsWith(".Controller") || n.endsWith(".RestController")) {
                return true;
            }
        }
        return false;
    }

    // ─────────────────────── 登记与解析 ───────────────────────

    /** 一个文件里的类型引用上下文：import 表、通配 import、包名、当前类的全限定名。 */
    private record Ctx(String pkg, String self, Map<String, String> imports, List<String> wildcards) {
    }

    /** 一次出现：类型名 + 在哪 + 成员 + 行号。 */
    private record Ref(String typeName, String via, String member, Integer line) {
    }

    private static final class Registry {
        final Map<String, ClassInfo> byFqn = new LinkedHashMap<>();
        final Map<String, List<String>> bySimple = new HashMap<>();
        /** 全部类型（含嵌套类）的全限定名，只用来精确对名字 */
        final Set<String> allTypes = new HashSet<>();
        /** 顶层类全限定名 → 它出现过的类型名 → 解析上下文 */
        final Map<String, Map<String, Ctx>> references = new LinkedHashMap<>();
        /** 控制器全限定名 → 类型名 → 出现位置们 */
        final Map<String, Map<String, List<Ref>>> controllerRefs = new LinkedHashMap<>();
        /** 解析不了、只按文件名登记的类（简单名） */
        final Set<String> placeholders = new HashSet<>();
        /** 框架入口的全限定名 → 原因（见 {@link FrameworkEntries}）：幽灵类规则据此排除 */
        final Map<String, String> frameworkEntries = new LinkedHashMap<>();

        void registerPlaceholder(String file, long lines) {
            String name = file.substring(file.lastIndexOf('/') + 1).replaceFirst("\\.java$", "");
            // 解析不了就拿不到 package 声明：包名留空，类名按文件名登记（只为了「图谱里的类还在不在」能对上）
            ClassInfo info = new ClassInfo(name, "", file, lines, 0, name.endsWith("Controller"));
            byFqn.putIfAbsent(name, info);
            placeholders.add(name);
            List<String> cands = bySimple.computeIfAbsent(name, k -> new ArrayList<>());
            if (!cands.contains(name)) {
                cands.add(name);
            }
        }

        /** 框架入口（启动类 / 框架按注解回调的类）登记一条；不是入口的类不记。嵌套类的名字按 {@code Outer.Inner}。 */
        private void noteFrameworkEntry(String fqn, TypeDeclaration<?> type) {
            String reason = FrameworkEntries.reasonOf(type);
            if (reason != null) {
                frameworkEntries.put(fqn, reason);
            }
        }

        void register(ClassInfo info, TypeDeclaration<?> type, CompilationUnit cu, String pkg) {
            byFqn.put(info.className(), info);
            bySimple.computeIfAbsent(type.getNameAsString(), k -> new ArrayList<>()).add(info.className());
            allTypes.add(info.className());
            noteFrameworkEntry(info.className(), type);
            for (TypeDeclaration<?> nested : type.findAll(TypeDeclaration.class)) {
                if (nested == type) {
                    continue;
                }
                String nestedFqn = nestedName(pkg, nested);
                allTypes.add(nestedFqn);
                noteFrameworkEntry(nestedFqn, nested);
            }

            Map<String, String> imports = new HashMap<>();
            List<String> wildcards = new ArrayList<>();
            for (ImportDeclaration imp : cu.getImports()) {
                String name = imp.getNameAsString();
                if (imp.isAsterisk()) {
                    // import a.b.* / import static a.b.Foo.*：名字里带着「.*」，去掉后是包（或那个类）
                    wildcards.add(name.endsWith(".*") ? name.substring(0, name.length() - 2) : name);
                } else {
                    String simple = name.substring(name.lastIndexOf('.') + 1);
                    // 静态 import（import static a.b.Foo.bar）：类是 a.b.Foo
                    imports.put(simple, imp.isStatic() ? name.substring(0, name.lastIndexOf('.')) : name);
                }
            }
            Ctx ctx = new Ctx(pkg, info.className(), imports, wildcards);
            Map<String, Ctx> refs = new LinkedHashMap<>();
            references.put(info.className(), refs);
            Map<String, List<Ref>> controller = info.controller()
                    ? controllerRefs.computeIfAbsent(info.className(), k -> new LinkedHashMap<>()) : null;

            for (ClassOrInterfaceType ct : type.findAll(ClassOrInterfaceType.class)) {
                String name = dotted(ct);
                if (name.isEmpty()) {
                    continue;
                }
                refs.putIfAbsent(name, ctx);
                if (controller != null) {
                    controller.computeIfAbsent(name, k -> new ArrayList<>()).add(context(ct));
                }
            }
            // 静态调用、静态字段：Foo.bar() / Foo.CONST 里的 Foo 不是类型节点，单独收
            for (MethodCallExpr call : type.findAll(MethodCallExpr.class)) {
                String qualifier = call.getScope().map(Registry::qualifier).orElse(null);
                if (qualifier != null) {
                    note(qualifier, new Ref(qualifier, "STATIC_CALL", call.getNameAsString(), line(call)), refs, ctx, controller);
                }
            }
            for (FieldAccessExpr access : type.findAll(FieldAccessExpr.class)) {
                String qualifier = qualifier(access.getScope());
                if (qualifier != null) {
                    note(qualifier, new Ref(qualifier, "STATIC_FIELD", access.getNameAsString(), line(access)),
                            refs, ctx, controller);
                }
            }
        }

        /**
         * 调用 / 字段访问里作限定符的那个名字：{@code Foo.bar()} → Foo，{@code a.b.C.m()} → a.b.C。
         * 限定符是 this、super 或者别的表达式（实例调用）时为 null。
         */
        private static String qualifier(Expression scope) {
            if (scope instanceof NameExpr nameExpr) {
                return nameExpr.getNameAsString();
            }
            if (scope instanceof FieldAccessExpr field) {
                String prefix = qualifier(field.getScope());
                return prefix == null ? null : prefix + "." + field.getNameAsString();
            }
            return null;
        }

        private static void note(String name, Ref ref, Map<String, Ctx> refs, Ctx ctx, Map<String, List<Ref>> controller) {
            refs.putIfAbsent(name, ctx);
            if (controller != null) {
                controller.computeIfAbsent(name, k -> new ArrayList<>()).add(ref);
            }
        }

        Result finish(int scannedFiles, int parseFailures, int kotlin) {
            Map<String, ClassInfo> sortedFqn = new TreeMap<>(byFqn);
            Map<String, List<String>> sortedSimple = new TreeMap<>();
            bySimple.forEach((k, v) -> sortedSimple.put(k, v.stream().sorted().toList()));

            // 类 → 类 的项目内依赖（只算两个类都在这次扫描到的源码里的）
            Map<String, Set<String>> classDeps = new LinkedHashMap<>();
            for (var entry : references.entrySet()) {
                Set<String> targets = new TreeSet<>();
                for (var ref : entry.getValue().entrySet()) {
                    String resolved = resolve(ref.getKey(), ref.getValue(), allTypes, byFqn);
                    if (resolved != null && byFqn.containsKey(resolved) && !resolved.equals(entry.getKey())) {
                        targets.add(resolved);
                    }
                }
                if (!targets.isEmpty()) {
                    classDeps.put(entry.getKey(), targets);
                }
            }

            // 分层违规
            List<LayerViolation> violations = new ArrayList<>();
            Map<String, Integer> byKind = new TreeMap<>();
            Set<String> violatingControllers = new TreeSet<>();
            int totalPairs = 0;
            for (var entry : controllerRefs.entrySet()) {
                String className = entry.getKey();
                ClassInfo info = byFqn.get(className);
                // 同一个（类型 × 成员）只报一条：泛型、数组写法会让同一个字段出现好几次
                Set<String> seenPairs = new HashSet<>();
                for (var ref : entry.getValue().entrySet()) {
                    String simple = simpleName(ref.getKey());
                    Ref first = ref.getValue().get(0);
                    String resolved = resolve(ref.getKey(), references.get(className).get(ref.getKey()), allTypes, byFqn);
                    // Foo.bar() / Foo.CONST 里的 Foo 也可能是同名的局部变量：只有真能对上某个类型时才算
                    boolean staticUse = "STATIC_CALL".equals(first.via()) || "STATIC_FIELD".equals(first.via());
                    String kind = staticUse && resolved == null ? null
                            : infraKind(simple, resolved, resolved != null && byFqn.containsKey(resolved));
                    // 同一个类型的静态调用、静态字段引用不管出现多少次，算一条
                    String pairKey = staticUse ? simple + "|static" : simple + "|" + first.member();
                    if (kind == null || !seenPairs.add(pairKey)) {
                        continue;
                    }
                    violatingControllers.add(className);
                    byKind.merge(kind, 1, Integer::sum);
                    totalPairs++;
                    if (violations.size() < MAX_LAYER_VIOLATIONS && info != null) {
                        violations.add(new LayerViolation(className, info.packageName(), info.filePath(), simple,
                                resolved, kind, first.via(), first.member(), first.line()));
                    }
                }
            }
            violations.sort(Comparator.comparing(LayerViolation::className)
                    .thenComparing(LayerViolation::dependsOn)
                    .thenComparing(v -> v.member() == null ? "" : v.member())
                    .thenComparing(v -> v.line() == null ? Integer.MAX_VALUE : v.line()));

            // 超大类
            List<OversizedClass> oversized = new ArrayList<>();
            int controllerCount = 0;
            for (ClassInfo c : sortedFqn.values()) {
                if (c.controller()) {
                    controllerCount++;
                }
                List<String> reasons = new ArrayList<>();
                if (c.lines() >= GOD_CLASS_MAX_LINES) {
                    reasons.add("行数 " + c.lines() + " ≥ " + GOD_CLASS_MAX_LINES);
                }
                if (c.methodCount() >= GOD_CLASS_MAX_METHODS) {
                    reasons.add("方法数 " + c.methodCount() + " ≥ " + GOD_CLASS_MAX_METHODS);
                }
                if (!reasons.isEmpty()) {
                    oversized.add(new OversizedClass(c.className(), c.packageName(), c.filePath(), c.lines(),
                            c.methodCount(), List.copyOf(reasons)));
                }
            }
            oversized.sort(Comparator.comparingLong(OversizedClass::lines).reversed()
                    .thenComparing(Comparator.comparingInt(OversizedClass::methodCount).reversed())
                    .thenComparing(OversizedClass::className));

            // 循环依赖：类级直接在类图上找强连通分量；包级把类间依赖按包聚合
            Map<String, Set<String>> classGraph = new LinkedHashMap<>();
            classDeps.forEach((from, tos) -> classGraph.put(from, new LinkedHashSet<>(tos)));
            List<Cycle> classCycles = stronglyConnected(sortedFqn.keySet(), classGraph, null);
            boolean classTruncated = classCycles.size() > MAX_CYCLES;

            Map<String, Integer> packages = new TreeMap<>();
            Map<String, Map<String, Integer>> packageDeps = new TreeMap<>();
            for (ClassInfo c : sortedFqn.values()) {
                packages.merge(packageKey(c.packageName()), 1, Integer::sum);
            }
            for (var entry : classDeps.entrySet()) {
                String fromPkg = packageKey(byFqn.get(entry.getKey()).packageName());
                for (String to : entry.getValue()) {
                    String toPkg = packageKey(byFqn.get(to).packageName());
                    if (!fromPkg.equals(toPkg)) {
                        packageDeps.computeIfAbsent(fromPkg, k -> new TreeMap<>()).merge(toPkg, 1, Integer::sum);
                    }
                }
            }
            Map<String, Set<String>> packageGraph = new LinkedHashMap<>();
            packageDeps.forEach((from, tos) -> packageGraph.put(from, new LinkedHashSet<>(tos.keySet())));
            List<Cycle> packageCycles = stronglyConnected(packages.keySet(), packageGraph, packageDeps);
            boolean packageTruncated = packageCycles.size() > MAX_CYCLES;

            return new Result(true, scannedFiles, parseFailures, kotlin,
                    List.copyOf(sortedFqn.values()), List.copyOf(violations),
                    controllerCount, violatingControllers.size(), Map.copyOf(byKind),
                    List.copyOf(oversized),
                    List.copyOf(packageCycles.subList(0, Math.min(packageCycles.size(), MAX_CYCLES))), packageTruncated,
                    List.copyOf(classCycles.subList(0, Math.min(classCycles.size(), MAX_CYCLES))), classTruncated,
                    Collections.unmodifiableMap(packages), sortedFqn, sortedSimple, Set.copyOf(placeholders),
                    Map.copyOf(frameworkEntries));
        }

        private static String packageKey(String pkg) {
            return pkg.isEmpty() ? "(默认包)" : pkg;
        }
    }

    /** 嵌套类的全限定名：{@code 包.Outer.Inner}。 */
    private static String nestedName(String pkg, TypeDeclaration<?> nested) {
        StringBuilder name = new StringBuilder(nested.getNameAsString());
        Optional<Node> p = nested.getParentNode();
        while (p.isPresent() && p.get() instanceof TypeDeclaration<?> owner) {
            name.insert(0, '.');
            name.insert(0, owner.getNameAsString());
            p = p.get().getParentNode();
        }
        return pkg.isEmpty() ? name.toString() : pkg + "." + name;
    }

    /**
     * 把一个类型名解析成全限定名。项目里的类返回它所属的顶层类；外部类型只在显式 import（或代码里直接写了全限定名）时给出名字；
     * 同包 / 嵌套 / 通配 import 来的名字没登记过就不猜，返回 null。
     * 候选的先后按 Java 的查找顺序：当前类里的嵌套类 → 显式 import → 同包 → 通配 import。
     */
    static String resolve(String name, Ctx ctx, Set<String> allTypes, Map<String, ClassInfo> topLevel) {
        if (name == null || name.isEmpty() || ctx == null) {
            return null;
        }
        int dot = name.indexOf('.');
        String head = dot > 0 ? name.substring(0, dot) : name;
        String rest = dot > 0 ? name.substring(dot) : "";

        // 1) 当前类里的嵌套类（成员类型优先于同名的单类型 import）
        String nested = topLevelOf(ctx.self() + "." + name, allTypes, topLevel);
        if (nested != null) {
            return nested;
        }
        // 2) 显式 import：登记过是项目里的类，没登记是外部类型——名字就是 import 的那个
        String imported = ctx.imports().get(head);
        if (imported != null) {
            String candidate = imported + rest;
            String hit = topLevelOf(candidate, allTypes, topLevel);
            return hit != null ? hit : candidate;
        }
        // 3) 同包
        String samePackage = topLevelOf(ctx.pkg().isEmpty() ? name : ctx.pkg() + "." + name, allTypes, topLevel);
        if (samePackage != null) {
            return samePackage;
        }
        // 4) 通配 import
        for (String wildcard : ctx.wildcards()) {
            String hit = topLevelOf(wildcard + "." + name, allTypes, topLevel);
            if (hit != null) {
                return hit;
            }
        }
        // 5) 代码里直接写了全限定名（首段是小写的包名）；没登记过就当外部类型
        if (dot > 0 && Character.isLowerCase(head.charAt(0))) {
            String hit = topLevelOf(name, allTypes, topLevel);
            return hit != null ? hit : name;
        }
        return null;
    }

    /** 候选名精确对应某个已登记类型时，返回它所属的顶层类。 */
    private static String topLevelOf(String candidate, Set<String> allTypes, Map<String, ClassInfo> topLevel) {
        if (!allTypes.contains(candidate)) {
            return null;
        }
        String c = candidate;
        while (!topLevel.containsKey(c)) {
            int dot = c.lastIndexOf('.');
            if (dot <= 0) {
                return null;
            }
            c = c.substring(0, dot);
        }
        return c;
    }

    /** 类型节点的完整点分名字（含 scope，如 {@code Outer.Inner}）。 */
    private static String dotted(ClassOrInterfaceType type) {
        StringBuilder sb = new StringBuilder(type.getNameAsString());
        Optional<ClassOrInterfaceType> scope = type.getScope();
        while (scope.isPresent()) {
            sb.insert(0, ".");
            sb.insert(0, scope.get().getNameAsString());
            scope = scope.get().getScope();
        }
        return sb.toString();
    }

    /** 这个类型节点出现在哪种上下文里：字段、参数、返回值……以及相关的成员名和行号。 */
    private static Ref context(ClassOrInterfaceType type) {
        Node outer = type;
        while (true) {
            Optional<Node> parent = outer.getParentNode();
            if (parent.isEmpty()) {
                break;
            }
            Node p = parent.get();
            if (p instanceof ClassOrInterfaceType || p instanceof ArrayType) {
                outer = p;
                continue;
            }
            if (p instanceof ReferenceType) {
                // throws 里的异常类型：ReferenceType 外面才是方法 / 构造器
                Optional<Node> grand = p.getParentNode();
                if (grand.isPresent() && grand.get() instanceof MethodDeclaration md) {
                    return new Ref(dotted(type), "THROWS", md.getNameAsString(), line(md));
                }
                if (grand.isPresent() && grand.get() instanceof ConstructorDeclaration) {
                    return new Ref(dotted(type), "THROWS", null, line(type));
                }
                outer = p;
                continue;
            }
            String via;
            String member = null;
            Node lineNode = type;
            if (p instanceof VariableDeclarator vd) {
                boolean field = vd.getParentNode().map(pp -> pp instanceof FieldDeclaration).orElse(false);
                via = field ? "FIELD" : "LOCAL_VAR";
                member = vd.getNameAsString();
                lineNode = vd;
            } else if (p instanceof Parameter param) {
                boolean ctor = param.getParentNode().map(pp -> pp instanceof ConstructorDeclaration).orElse(false);
                via = ctor ? "CONSTRUCTOR_PARAM" : "METHOD_PARAM";
                member = param.getNameAsString();
                lineNode = param;
            } else if (p instanceof MethodDeclaration md) {
                via = "RETURN_TYPE";
                member = md.getNameAsString();
                lineNode = md;
            } else if (p instanceof TypeDeclaration<?> td) {
                via = "EXTENDS";
                member = td.getNameAsString();
            } else if (p instanceof ObjectCreationExpr || p instanceof ArrayCreationLevel) {
                via = "NEW";
            } else if (p instanceof CastExpr) {
                via = "CAST";
            } else if (p instanceof InstanceOfExpr) {
                via = "INSTANCE_OF";
            } else if (p instanceof TypeExpr) {
                via = "METHOD_REF";
            } else if (p instanceof AnnotationExpr) {
                via = "ANNOTATION";
            } else {
                via = "OTHER";
            }
            return new Ref(dotted(type), via, member, line(lineNode));
        }
        return new Ref(dotted(type), "OTHER", null, line(type));
    }

    private static Integer line(Node node) {
        return node.getRange().map(r -> Integer.valueOf(r.begin.line)).orElse(null);
    }

    private static String fqn(String pkg, String simpleName) {
        return pkg.isEmpty() ? simpleName : pkg + "." + simpleName;
    }

    private static String simpleName(String dotted) {
        int dot = dotted.lastIndexOf('.');
        return dot >= 0 ? dotted.substring(dot + 1) : dotted;
    }

    // ─────────────────────── 哪些类型算「基础设施」 ───────────────────────

    /** 靠简单名认的：外部类型没显式 import（通配 import）时全限定名解析不出来。 */
    private static final Map<String, String> INFRA_BY_SIMPLE_NAME = Map.ofEntries(
            Map.entry("EntityManager", KIND_ENTITY_MANAGER),
            Map.entry("EntityManagerFactory", KIND_ENTITY_MANAGER),
            Map.entry("SessionFactory", KIND_ENTITY_MANAGER),
            Map.entry("JdbcTemplate", KIND_JDBC),
            Map.entry("NamedParameterJdbcTemplate", KIND_JDBC),
            Map.entry("JdbcOperations", KIND_JDBC),
            Map.entry("JdbcClient", KIND_JDBC),
            Map.entry("SqlSession", KIND_JDBC),
            Map.entry("SqlSessionFactory", KIND_JDBC),
            Map.entry("DataSource", KIND_DATASOURCE),
            Map.entry("Driver", KIND_DRIVER),
            Map.entry("Neo4jClient", KIND_DRIVER),
            Map.entry("Neo4jTemplate", KIND_DRIVER),
            Map.entry("GraphDatabaseService", KIND_DRIVER));
    /** 靠全限定名认的：这类类型的简单名太泛（Session、Connection……），只认得出全限定名时才算。 */
    private static final Map<String, String> INFRA_BY_PREFIX = Map.ofEntries(
            Map.entry("jakarta.persistence.", KIND_ENTITY_MANAGER),
            Map.entry("javax.persistence.", KIND_ENTITY_MANAGER),
            Map.entry("org.hibernate.", KIND_ENTITY_MANAGER),
            Map.entry("org.springframework.orm.", KIND_ENTITY_MANAGER),
            Map.entry("org.neo4j.driver.", KIND_DRIVER),
            Map.entry("org.neo4j.ogm.session.", KIND_DRIVER),
            Map.entry("org.springframework.data.neo4j.", KIND_DRIVER),
            Map.entry("org.springframework.data.jpa.repository.", KIND_REPOSITORY),
            Map.entry("org.springframework.data.mongodb.repository.", KIND_REPOSITORY),
            Map.entry("org.springframework.data.redis.repository.", KIND_REPOSITORY),
            Map.entry("org.springframework.data.commons.repository.", KIND_REPOSITORY),
            Map.entry("java.sql.", KIND_JDBC),
            Map.entry("javax.sql.", KIND_DATASOURCE),
            Map.entry("com.zaxxer.hikari.", KIND_DATASOURCE),
            Map.entry("com.alibaba.druid.", KIND_DATASOURCE),
            Map.entry("org.apache.commons.dbcp", KIND_DATASOURCE),
            Map.entry("org.apache.ibatis.", KIND_MAPPER),
            Map.entry("org.mybatis.", KIND_MAPPER),
            Map.entry("com.baomidou.mybatisplus.", KIND_MAPPER),
            Map.entry("org.springframework.jdbc.", KIND_JDBC));

    /**
     * 类型是不是仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源，是的话返回类别，不是返回 null。
     * 先看全限定名前缀（能解析出来的话），再看简单名：以 Repository / Mapper / Dao 结尾，或者在名单里。
     * 项目里自己叫 {@code XxxRepository} / {@code XxxMapper} 的接口也算——它们就是仓库 / Mapper。
     * 局限：项目里叫 {@code XxxMapper} 的 DTO 转换器会被算进来（只看名字分不出）。
     */
    static String infraKind(String simpleName, String fqn) {
        return infraKind(simpleName, fqn, false);
    }

    /**
     * 同上。{@code projectType}：解析出来的全限定名是不是这次扫描到的项目里的类。
     * 外部类型只认全限定名前缀和简单名名单，不按「以 Repository / Mapper 结尾」猜——
     * {@code org.eclipse.jgit.lib.Repository} 是 git 仓库，{@code com.fasterxml.jackson.databind.ObjectMapper} 是 JSON 的映射器，都不是数据访问。
     * 项目里的类和解析不出全限定名的（通配 import 进来的外部类型）才按后缀算。
     */
    static String infraKind(String simpleName, String fqn, boolean projectType) {
        if (simpleName == null || simpleName.isBlank()) {
            return null;
        }
        boolean external = fqn != null && !projectType;
        if (fqn != null) {
            for (String notInfra : NOT_INFRA_BY_PREFIX) {
                if (fqn.startsWith(notInfra)) {
                    return null;
                }
            }
            for (Map.Entry<String, String> e : INFRA_BY_PREFIX.entrySet()) {
                if (fqn.startsWith(e.getKey())) {
                    return e.getValue();
                }
            }
        }
        String byName = INFRA_BY_SIMPLE_NAME.get(simpleName);
        if (byName != null) {
            return byName;
        }
        if (NOT_INFRA_BY_SIMPLE_NAME.contains(simpleName)) {
            return null;
        }
        if (external) {
            return null;
        }
        String lower = simpleName.toLowerCase(Locale.ROOT);
        if (lower.endsWith("repository")) {
            return KIND_REPOSITORY;
        }
        if (lower.endsWith("mapper")) {
            return KIND_MAPPER;
        }
        if (lower.endsWith("dao")) {
            return KIND_DAO;
        }
        return null;
    }

    /** 名字像数据访问、其实不是的包：git 仓库、JSON / 对象映射、浏览器驱动。 */
    private static final List<String> NOT_INFRA_BY_PREFIX = List.of(
            "com.fasterxml.jackson.",
            "org.eclipse.jgit.",
            "org.openqa.selenium.",
            "org.modelmapper.");
    /** 同上，按简单名：解析不出全限定名（通配 import）时也认得这两个最常见的。 */
    private static final Set<String> NOT_INFRA_BY_SIMPLE_NAME = Set.of("ObjectMapper", "ModelMapper");

    /** 类别的人话叫法。 */
    public static String kindLabel(String kind) {
        return switch (kind) {
            case KIND_REPOSITORY -> "仓库";
            case KIND_MAPPER -> "Mapper";
            case KIND_DAO -> "DAO";
            case KIND_ENTITY_MANAGER -> "EntityManager";
            case KIND_JDBC -> "JDBC 模板 / 连接";
            case KIND_DRIVER -> "数据库驱动";
            case KIND_DATASOURCE -> "数据源";
            default -> kind;
        };
    }

    /** 依赖出现位置的人话叫法。 */
    public static String viaLabel(String via) {
        return switch (via) {
            case "FIELD" -> "字段";
            case "CONSTRUCTOR_PARAM" -> "构造参数";
            case "METHOD_PARAM" -> "方法参数";
            case "RETURN_TYPE" -> "返回类型";
            case "LOCAL_VAR" -> "局部变量";
            case "EXTENDS" -> "继承 / 实现";
            case "NEW" -> "new";
            case "THROWS" -> "throws";
            case "STATIC_CALL" -> "静态调用";
            case "STATIC_FIELD" -> "静态字段引用";
            case "CAST" -> "强转";
            case "INSTANCE_OF" -> "instanceof";
            case "METHOD_REF" -> "方法引用";
            case "ANNOTATION" -> "注解";
            default -> via == null ? "其它" : via;
        };
    }

    // ─────────────────────── 强连通分量（循环依赖） ───────────────────────

    /**
     * 图里成员数 ≥ 2 的强连通分量，就是循环依赖组。迭代版 Tarjan（类图可能有几千个节点，不用递归）。
     *
     * @param weights 边的权重（包级是类间依赖的条数）；类级传 null，每条边算 1
     */
    static List<Cycle> stronglyConnected(Set<String> nodes, Map<String, Set<String>> successors,
                                         Map<String, Map<String, Integer>> weights) {
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> low = new HashMap<>();
        Deque<String> stack = new ArrayDeque<>();
        Set<String> onStack = new HashSet<>();
        List<List<String>> components = new ArrayList<>();
        int[] counter = {0};
        record Frame(String node, Iterator<String> next) {
        }
        for (String start : nodes) {
            if (index.containsKey(start)) {
                continue;
            }
            index.put(start, counter[0]);
            low.put(start, counter[0]);
            counter[0]++;
            stack.push(start);
            onStack.add(start);
            Deque<Frame> call = new ArrayDeque<>();
            call.push(new Frame(start, sorted(successors.get(start)).iterator()));
            while (!call.isEmpty()) {
                Frame top = call.peek();
                if (top.next().hasNext()) {
                    String next = top.next().next();
                    if (!index.containsKey(next)) {
                        index.put(next, counter[0]);
                        low.put(next, counter[0]);
                        counter[0]++;
                        stack.push(next);
                        onStack.add(next);
                        call.push(new Frame(next, sorted(successors.get(next)).iterator()));
                    } else if (onStack.contains(next)) {
                        low.put(top.node(), Math.min(low.get(top.node()), index.get(next)));
                    }
                } else {
                    call.pop();
                    if (!call.isEmpty()) {
                        Frame parent = call.peek();
                        low.put(parent.node(), Math.min(low.get(parent.node()), low.get(top.node())));
                    }
                    if (low.get(top.node()).equals(index.get(top.node()))) {
                        List<String> component = new ArrayList<>();
                        String member;
                        do {
                            member = stack.pop();
                            onStack.remove(member);
                            component.add(member);
                        } while (!member.equals(top.node()));
                        if (component.size() >= 2) {
                            components.add(component);
                        }
                    }
                }
            }
        }
        List<Cycle> cycles = new ArrayList<>();
        for (List<String> component : components) {
            Set<String> members = new HashSet<>(component);
            int edges = 0;
            for (String from : component) {
                for (String to : successors.getOrDefault(from, Set.of())) {
                    if (!members.contains(to)) {
                        continue;
                    }
                    edges += weights == null ? 1 : weights.getOrDefault(from, Map.of()).getOrDefault(to, 1);
                }
            }
            cycles.add(new Cycle(List.copyOf(new TreeSet<>(component)), edges));
        }
        cycles.sort(Comparator.comparingInt(Cycle::size).reversed()
                .thenComparing(Comparator.comparingInt(Cycle::edgeCount).reversed())
                .thenComparing(c -> String.join("|", c.members())));
        return cycles;
    }

    private static List<String> sorted(Set<String> set) {
        return set == null || set.isEmpty() ? List.of() : new ArrayList<>(new TreeSet<>(set));
    }
}
