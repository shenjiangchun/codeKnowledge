package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.ram.kg.SourceFreshness;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 项目现状的确定性扫描：不靠模型，直接读仓库源码和 git，把「数得清的事实」先算出来。
 *
 * <p>2026-12-14 真机实测：项目现状完全靠模型对图谱检索结果做归纳，把最小的包排成第一优先级，
 * 「哪些控制器直接持有仓库」这种问题答不上来。现在先扫一遍源码，结果作为
 * 「确定性扫描结果（以此为准）」写进提示词，模型只负责解读。</p>
 *
 * <p>扫的内容：主源码的文件数与行数；直接持有仓库、Mapper、EntityManager、数据库驱动等的控制器清单；
 * 各包的文件数与行数；最大的类；代码当前的提交号与最后提交时间（JGit）。</p>
 */
public final class ProjectFactsScanner {

    private ProjectFactsScanner() {
    }

    /** 直接持有仓库或驱动的控制器。 */
    public record InfraHolder(String className, String file, List<String> holds) {
    }

    /** 一个包（模块内）自己的文件与行数，不含子包。 */
    public record PackageStat(String module, String pkg, int files, long lines) {
    }

    /** 一个类（源码文件）的行数。 */
    public record ClassStat(String className, String file, long lines) {
    }

    /**
     * 代码当前的提交。
     *
     * @param commit      缩写提交号；不是 git 仓库或还没有提交时为 null
     * @param branch      分支名；读不到时为 null
     * @param commitTime  最后提交时间（epoch 秒）；读不到时为 null
     */
    public record GitHead(String commit, String branch, Long commitTime) {
        public boolean known() {
            return commit != null;
        }
    }

    /** 扫描结果。 */
    public record ProjectFacts(int sourceFiles, int kotlinFiles, long sourceLines,
                               List<InfraHolder> controllersHoldingInfra,
                               List<PackageStat> packages,
                               List<ClassStat> largestClasses,
                               GitHead gitHead,
                               SourceFreshness.Index index,
                               int testFiles, long testLines) {
        /** 一个主源码都没扫到：路径不可读，或者不是 Java / Kotlin 仓库。 */
        public boolean isEmpty() {
            return sourceFiles == 0;
        }
    }

    /** 什么都没扫到（路径不可读）时的结果。 */
    static final ProjectFacts EMPTY = new ProjectFacts(0, 0, 0, List.of(), List.of(), List.of(),
            new GitHead(null, null, null), SourceFreshness.index(null), 0, 0);

    /** 提示词里最多列多少个包、多少个最大的类。 */
    static final int MAX_PACKAGES = 12;
    static final int MAX_LARGEST_CLASSES = 10;
    /** 最大的类至少要有这么多行才列出来。 */
    static final long LARGE_CLASS_MIN_LINES = 300;
    /** 提示词里最多列多少个持有仓库的控制器。 */
    static final int MAX_INFRA_HOLDERS = 20;

    private static final Pattern CONTROLLER_ANNOTATION = Pattern.compile("@(?:RestController|Controller)\\b");
    private static final Pattern JAVA_FIELD = Pattern.compile(
            "(?m)^\\s*(?:(?:private|protected|public|final|static|transient|volatile)\\s+)+"
                    + "([\\w.]+)(?:<[^;=]*?>)?(?:\\[\\])?\\s+\\w+\\s*(?:;|=|,)");
    private static final Pattern JAVA_RECORD_PARAMS = Pattern.compile("\\brecord\\s+\\w+\\s*\\(([^)]*)\\)");
    private static final Pattern KOTLIN_PROPERTY = Pattern.compile(
            "(?m)^\\s*(?:(?:private|protected|public|internal|override|open|final|lateinit)\\s+)*(?:val|var)\\s+\\w+\\s*:\\s*([\\w.]+)");
    private static final Pattern KOTLIN_PRIMARY_CONSTRUCTOR = Pattern.compile(
            "\\bclass\\s+\\w+[^({]*?\\(([^)]*)\\)");
    /** 构造参数：Java 是 {@code Type name}，Kotlin 是 {@code name: Type}。 */
    private static final Pattern JAVA_PARAM = Pattern.compile("(?:^|,|\\()\\s*(?:final\\s+)?([\\w.]+(?:<[^,>]*>)?)(?:\\[\\])?\\s+\\w+\\s*(?=,|\\)|$)");
    private static final Pattern KOTLIN_PARAM = Pattern.compile("\\w+\\s*:\\s*([\\w.]+)");

    private static final Set<String> INFRA_SUFFIXES = Set.of("Repository", "Mapper", "Dao");
    private static final Set<String> INFRA_SIMPLE_NAMES = Set.of(
            "EntityManager", "EntityManagerFactory", "JdbcTemplate", "DataSource", "Neo4jClient", "Neo4jTemplate",
            "GraphDatabaseService", "Driver", "SqlSession", "SessionFactory");

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** 扫描一个仓库根目录；读不出来时各项为空。 */
    public static ProjectFacts scan(Path projectRoot) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return EMPTY;
        }
        SourceFreshness.Index index = SourceFreshness.index(projectRoot);
        long lines = 0;
        int kotlin = 0;
        List<InfraHolder> holders = new ArrayList<>();
        Map<String, long[]> packageTotals = new LinkedHashMap<>();
        Map<String, String> packageNames = new LinkedHashMap<>();
        List<ClassStat> classes = new ArrayList<>();
        for (SourceFreshness.SourceFile source : index.sources()) {
            String text = read(source.path());
            if (text == null) {
                continue;
            }
            long fileLines = text.lines().count();
            lines += fileLines;
            if (source.kotlin()) {
                kotlin++;
            }
            String fileName = source.path().getFileName().toString();
            String className = fileName.substring(0, fileName.lastIndexOf('.'));
            classes.add(new ClassStat(source.pkg().isEmpty() ? className : source.pkg() + "." + className,
                    source.module() + "/" + (source.pkg().isEmpty() ? "" : source.pkg().replace('.', '/') + "/") + fileName,
                    fileLines));
            String key = source.module() + ":" + source.pkg();
            long[] totals = packageTotals.computeIfAbsent(key, k -> new long[2]);
            totals[0]++;
            totals[1] += fileLines;
            packageNames.putIfAbsent(key, source.pkg().isEmpty() ? "(默认包)" : source.pkg());

            if (isController(fileName, text)) {
                Set<String> holds = infraHeld(text, source.kotlin());
                if (!holds.isEmpty()) {
                    holders.add(new InfraHolder(
                            source.pkg().isEmpty() ? className : source.pkg() + "." + className,
                            source.module() + "/" + fileName, List.copyOf(holds)));
                }
            }
        }
        holders.sort(java.util.Comparator.comparing(InfraHolder::className));
        List<PackageStat> packages = new ArrayList<>();
        packageTotals.forEach((key, totals) -> packages.add(new PackageStat(
                key.substring(0, key.indexOf(':')), packageNames.get(key), (int) totals[0], totals[1])));
        packages.sort(java.util.Comparator.comparingLong(PackageStat::lines).reversed()
                .thenComparing(PackageStat::toString));
        classes.sort(java.util.Comparator.comparingLong(ClassStat::lines).reversed()
                .thenComparing(ClassStat::toString));
        List<ClassStat> largest = classes.stream()
                .filter(c -> c.lines() >= LARGE_CLASS_MIN_LINES)
                .limit(MAX_LARGEST_CLASSES)
                .toList();
        // 测试源码只数规模：不数的话模型看到「源码 11 个文件」会把没列出来的测试写成「无测试」（2026-12-19 真机）
        long testLines = 0;
        int testFiles = 0;
        for (SourceFreshness.SourceFile test : index.tests()) {
            String text = read(test.path());
            if (text == null) {
                continue;
            }
            testFiles++;
            testLines += text.lines().count();
        }
        return new ProjectFacts(index.sources().size(), kotlin, lines, List.copyOf(holders),
                packages.stream().limit(MAX_PACKAGES).toList(), largest, gitHead(projectRoot), index,
                testFiles, testLines);
    }

    /** 代码当前的提交号与最后提交时间；不是 git 仓库、没有提交或读不了时各项为 null。 */
    static GitHead gitHead(Path projectRoot) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return new GitHead(null, null, null);
        }
        try (Git git = Git.open(projectRoot.toFile())) {
            Repository repo = git.getRepository();
            String branch = repo.getBranch();
            Ref head = repo.exactRef("HEAD");
            if (head == null) {
                return new GitHead(null, branch, null);
            }
            while (head.isSymbolic()) {
                Ref target = repo.exactRef(head.getTarget().getName());
                if (target == null) {
                    return new GitHead(null, branch, null);
                }
                head = target;
            }
            ObjectId id = head.getObjectId();
            if (id == null) {
                return new GitHead(null, branch, null);
            }
            try (RevWalk walk = new RevWalk(repo)) {
                RevCommit commit = walk.parseCommit(id);
                return new GitHead(id.abbreviate(8).name(), branch, (long) commit.getCommitTime());
            }
        } catch (IOException | RuntimeException | NoClassDefFoundError e) {
            return new GitHead(null, null, null);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            try {
                // 有仓库不是 UTF-8：按平台编码再读一次，行数和类型名仍然可用
                return Files.readString(file);
            } catch (IOException | RuntimeException e2) {
                return null;
            }
        }
    }

    /** 类名以 Controller 结尾，或者类上标了 @RestController / @Controller。 */
    static boolean isController(String fileName, String text) {
        if (fileName.endsWith("Controller.java") || fileName.endsWith("Controller.kt")) {
            return true;
        }
        return CONTROLLER_ANNOTATION.matcher(text).find();
    }

    /** 这个文件里直接持有的仓库 / Mapper / EntityManager / 驱动（字段、record 组件或主构造参数），简单类名。 */
    static Set<String> infraHeld(String text, boolean kotlin) {
        Set<String> types = new LinkedHashSet<>();
        Matcher field = kotlin ? KOTLIN_PROPERTY.matcher(text) : JAVA_FIELD.matcher(text);
        while (field.find()) {
            types.add(field.group(1));
        }
        // 构造参数：record 组件、Kotlin 主构造；显式构造器里的参数多半与注入的字段同名同类型，字段那条已经覆盖
        Matcher params = (kotlin ? KOTLIN_PRIMARY_CONSTRUCTOR : JAVA_RECORD_PARAMS).matcher(text);
        while (params.find()) {
            Matcher param = kotlin ? KOTLIN_PARAM.matcher(params.group(1)) : JAVA_PARAM.matcher(params.group(1));
            while (param.find()) {
                types.add(param.group(1));
            }
        }
        Set<String> holds = new LinkedHashSet<>();
        for (String type : types) {
            String simple = simpleName(type);
            if (simple != null && isInfra(simple)) {
                holds.add(simple);
            }
        }
        return holds;
    }

    static boolean isInfra(String simpleTypeName) {
        String name = simpleTypeName.toLowerCase(Locale.ROOT);
        boolean suffix = INFRA_SUFFIXES.stream().anyMatch(s -> name.endsWith(s.toLowerCase(Locale.ROOT)));
        return suffix || INFRA_SIMPLE_NAMES.contains(simpleTypeName);
    }

    /** 去掉泛型与数组，取简单类名；基本类型与 Java 常见类型不算。 */
    private static String simpleName(String type) {
        if (type == null) {
            return null;
        }
        int generic = type.indexOf('<');
        if (generic >= 0) {
            type = type.substring(0, generic);
        }
        int dot = type.lastIndexOf('.');
        return dot < 0 ? type : type.substring(dot + 1);
    }

    // ─────────────────────── 写成给人看的文字 ───────────────────────

    /** 「确定性扫描结果」整段，写进提示词。 */
    public static String promptBlock(ProjectFacts facts, Freshness freshness) {
        StringBuilder sb = new StringBuilder("## 确定性扫描结果（以此为准）\n");
        sb.append("下面是直接读仓库源码和 git 得到的事实，数字以此为准，不要再按图谱检索结果估算。\n");
        if (facts == null || facts.isEmpty()) {
            sb.append("- 源码扫描：没有扫到主源码（目录不可读，或者不是 Java / Kotlin 仓库），包体量与控制器依赖情况未知。\n");
        } else {
            sb.append("- 主源码：").append(facts.sourceFiles()).append(" 个文件（其中 Kotlin ")
                    .append(facts.kotlinFiles()).append(" 个），共 ").append(facts.sourceLines()).append(" 行。\n");
            sb.append(testLine(facts)).append("\n");
            sb.append("- 直接持有仓库 / Mapper / EntityManager / 数据库驱动的控制器：")
                    .append(facts.controllersHoldingInfra().size()).append(" 个");
            if (!facts.controllersHoldingInfra().isEmpty()) {
                sb.append("：");
                sb.append(facts.controllersHoldingInfra().stream().limit(MAX_INFRA_HOLDERS)
                        .map(h -> shortName(h.className()) + "[" + String.join(", ", h.holds()) + "]")
                        .reduce((a, b) -> a + "、" + b).orElse(""));
                if (facts.controllersHoldingInfra().size() > MAX_INFRA_HOLDERS) {
                    sb.append(" 等");
                }
            }
            sb.append("。\n");
            sb.append("- 各包体量（只算包内直接的文件，不含子包；按行数从多到少，前 ")
                    .append(facts.packages().size()).append(" 个）：\n");
            for (PackageStat p : facts.packages()) {
                sb.append("  - ").append(p.module()).append(' ').append(p.pkg())
                        .append("：").append(p.files()).append(" 个文件 / ").append(p.lines()).append(" 行\n");
            }
            if (facts.largestClasses().isEmpty()) {
                sb.append("- 最大的类：没有超过 ").append(LARGE_CLASS_MIN_LINES).append(" 行的类。\n");
            } else {
                sb.append("- 最大的类（行数）：");
                sb.append(facts.largestClasses().stream()
                        .map(c -> shortName(c.className()) + "（" + c.file() + "，" + c.lines() + " 行）")
                        .reduce((a, b) -> a + "、" + b).orElse(""));
                sb.append("\n");
            }
        }
        if (freshness != null) {
            sb.append(freshness.describe());
        }
        sb.append("\n解读这些数字时直接引用；确定性扫描没有覆盖的方面（调用关系、业务含义等）再结合图谱数据回答。\n");
        sb.append("扫描结果里没有列出的事实，不要写成「没有」或「缺乏」：例如有没有测试、测试规模多大，以上面的测试源码数字为准。\n");
        return sb.toString();
    }

    /** 测试源码那一行：有就给规模，没有就明说没扫到。 */
    static String testLine(ProjectFacts facts) {
        return facts.testFiles() == 0
                ? "- 测试源码：src/test 等测试源集下没有扫到 Java / Kotlin 文件。"
                : "- 测试源码：" + facts.testFiles() + " 个文件，共 " + facts.testLines() + " 行。";
    }

    private static String shortName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }

    static String formatTime(Long epochSeconds) {
        return epochSeconds == null ? "-" : TIME.format(Instant.ofEpochSecond(epochSeconds));
    }

    /**
     * 图谱新鲜度：图库记的构建时间与提交，对上代码当前的提交；以及有多少图谱里的类在源码里已经不存在。
     *
     * @param facts 确定性扫描的结果（新鲜度说明里要引用代码的提交），为 null 表示没扫
     */
    public record Freshness(ProjectFacts facts, String graphCommit, String graphBranch, Instant graphGeneratedAt,
                            GitHead codeHead, int staleClasses, List<String> staleExamples, boolean scanApplicable) {

        /** 图谱与代码是不是同一个提交；任一边读不到时为 false。 */
        public boolean graphMatchesCode() {
            return codeHead != null && codeHead.known() && sameCommit(graphCommit, codeHead.commit());
        }

        /** 一两句话的结论：图谱与代码是否一致、过期了多少类。 */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            if (graphCommit == null && graphGeneratedAt == null) {
                sb.append("图谱没有记录构建时间与对应的提交");
            } else {
                Long generatedAt = graphGeneratedAt == null ? null : graphGeneratedAt.getEpochSecond();
                sb.append("图谱构建于 ").append(formatTime(generatedAt));
                if (graphCommit != null) {
                    sb.append("，对应提交 ").append(graphCommit);
                    if (graphBranch != null) {
                        sb.append("（").append(graphBranch).append("）");
                    }
                }
                if (codeHead != null && codeHead.known()) {
                    sb.append(graphMatchesCode()
                            ? "，与代码当前提交一致" : "；代码当前提交是 " + codeHead.commit() + "，图谱落后于代码");
                } else {
                    sb.append("；代码当前的提交读不到（不是 git 仓库）");
                }
            }
            if (!scanApplicable) {
                sb.append("；源码扫描不适用（不是 Java / Kotlin 仓库），无法判断图谱里的类是否还存在");
            } else if (staleClasses > 0) {
                sb.append("；图谱里有 ").append(staleClasses).append(" 个类在源码里已经不存在，已过滤");
            } else {
                sb.append("；抽查的类在源码里都还存在");
            }
            return sb.toString();
        }

        /** 写进提示词的几行。 */
        public String describe() {
            StringBuilder sb = new StringBuilder("- 图谱新鲜度：").append(summary()).append("\n");
            if (codeHead != null && codeHead.known()) {
                sb.append("  - 代码当前提交 ").append(codeHead.commit())
                        .append("，最后提交时间 ").append(formatTime(codeHead.commitTime())).append("\n");
            }
            if (!staleExamples().isEmpty()) {
                sb.append("  - 已不存在、被过滤掉的类（举例）：")
                        .append(String.join("、", staleExamples())).append("\n");
            }
            return sb.toString();
        }

        static boolean sameCommit(String graphCommit, String codeCommit) {
            if (graphCommit == null || codeCommit == null) {
                return false;
            }
            return graphCommit.startsWith(codeCommit) || codeCommit.startsWith(graphCommit);
        }
    }
}
