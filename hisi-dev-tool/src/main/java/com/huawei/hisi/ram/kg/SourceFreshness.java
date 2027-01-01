package com.huawei.hisi.ram.kg;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 源码新鲜度：图谱里记着的类，在仓库当前的源码里还在不在。
 *
 * <p>不依赖 Spring，给一个项目路径和一批全限定类名就能查。2026-12-14 真机实测：真实图库里 18% 的入口
 * 属于已经删除的类，项目现状、合入分析、架构诊断都拿它们当例子。各条链路在把图里的类交给模型之前，
 * 先用这里过一遍。</p>
 *
 * <p>只认主源码：{@code <模块>/src/<源集>/java|kotlin/<包路径>/<类名>.java|kt}，排除 test 源集，
 * 以及 .git、target、build、node_modules、dist 这些目录。只看 Java / Kotlin，其它语言的仓库查不到
 * （结果一律算「不存在」，调用方要按「扫描不适用」处理，见 {@link Index#isEmpty()}）。</p>
 */
public final class SourceFreshness {

    private SourceFreshness() {
    }

    /** 检查结果：present / missing 都按输入顺序、去重。 */
    public record Result(List<String> present, List<String> missing) {
        public int presentCount() {
            return present.size();
        }

        public int missingCount() {
            return missing.size();
        }
    }

    /**
     * 一个主源码文件。
     *
     * @param path   文件路径
     * @param module 模块与源集，如 {@code app/src/main}（仓库根下的模块直接就是 {@code src/main}）
     * @param pkg    包名（点号分隔，默认包是空串）
     * @param kotlin 是不是 Kotlin 文件
     */
    public record SourceFile(Path path, String module, String pkg, boolean kotlin) {
    }

    /** 仓库主源码的索引：{@link #index} 遍历一次得到，之后的查询都查内存。 */
    public static final class Index {
        private final List<SourceFile> sources;
        /** 测试源集（src/test 等）下的源码文件：不算「主源码里还存在」，只用来数测试规模。 */
        private final List<SourceFile> tests;
        /** 源码根以下的相对路径（{@code 包路径/文件名}），按类名查在不在用。 */
        private final Set<String> underSourceRoot;

        private Index(List<SourceFile> sources, List<SourceFile> tests, Set<String> underSourceRoot) {
            this.sources = sources;
            this.tests = tests;
            this.underSourceRoot = underSourceRoot;
        }

        /** 全部主源码文件，按路径排序。 */
        public List<SourceFile> sources() {
            return sources;
        }

        /** 测试源集下的源码文件，按路径排序（模块记成 {@code app/src/test}）。 */
        public List<SourceFile> tests() {
            return tests;
        }

        /** 一个主源码都没扫到：路径不可读，或者不是 Java / Kotlin 仓库。这时查不到不能算「类不存在」。 */
        public boolean isEmpty() {
            return sources.isEmpty();
        }

        /** 全限定类名在仓库当前的主源码里还有没有对应的文件。 */
        public boolean exists(String fullyQualifiedClassName) {
            if (fullyQualifiedClassName == null || fullyQualifiedClassName.isBlank()) {
                return false;
            }
            String candidate = fullyQualifiedClassName.strip();
            while (true) {
                String asPath = candidate.replace('.', '/');
                if (underSourceRoot.contains(asPath + ".java") || underSourceRoot.contains(asPath + ".kt")) {
                    return true;
                }
                // 嵌套类：Outer$Inner、Outer$1（Java）或 Outer.Inner（Kotlin）都在外层类所在的文件里
                int dollar = candidate.lastIndexOf('$');
                if (dollar > 0) {
                    candidate = candidate.substring(0, dollar);
                    continue;
                }
                int dot = candidate.lastIndexOf('.');
                if (dot <= 0) {
                    return false;
                }
                candidate = candidate.substring(0, dot);
            }
        }
    }

    /** 构建产物与工具目录：里面即使有源码也不是主源码（含 git worktree 副本、harness 状态目录）。 */
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "target", "build", "node_modules", "dist",
            ".gradle", ".idea", ".worktrees", ".claude", ".hisi-devtool");
    /** 测试源集：只在测试里有的类不算「主源码里还存在」。 */
    private static final Set<String> TEST_SOURCE_SETS = Set.of(
            "test", "tests", "androidtest", "testfixtures", "integrationtest", "unittests");
    private static final Set<String> SOURCE_DIRS = Set.of("java", "kotlin");

    /** 遍历仓库的主源码（顺带记下测试源集里的文件）；路径不可读时得到空索引。 */
    public static Index index(Path projectRoot) {
        List<SourceFile> sources = new ArrayList<>();
        List<SourceFile> tests = new ArrayList<>();
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return new Index(sources, tests, Set.of());
        }
        Path root = projectRoot.toAbsolutePath().normalize();
        int rootDepth = root.getNameCount();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.getNameCount() == rootDepth) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 已经在源码根下面就不再跳过任何目录：包名里也可能有 build、out 这样的词
                    if (sourceRootStart(dir, rootDepth) < 0 && sourceRootStart(dir, rootDepth, true) < 0
                            && SKIPPED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = file.getFileName().toString();
                    boolean kotlin = name.endsWith(".kt");
                    if (!kotlin && !name.endsWith(".java")) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path abs = file.toAbsolutePath().normalize();
                    int start = sourceRootStart(abs, rootDepth);
                    boolean testFile = false;
                    if (start < 0) {
                        start = sourceRootStart(abs, rootDepth, true);
                        testFile = start >= 0;
                    }
                    if (start < 0) {
                        return FileVisitResult.CONTINUE;
                    }
                    int count = abs.getNameCount();
                    // start 是源码根（java/kotlin 目录）之后第一个元素的下标；它前面两位是「源集」和「src」
                    String module = join(abs, rootDepth, start - 2);
                    String pkg = count - start - 1 > 0 ? join(abs, start, count - 2).replace('/', '.') : "";
                    SourceFile sourceFile = new SourceFile(abs, module, pkg, kotlin);
                    if (testFile) {
                        tests.add(sourceFile);
                    } else {
                        sources.add(sourceFile);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException e) {
            // 读到一半失败：已经扫到的照常可用
        }
        Comparator<SourceFile> byPath = Comparator.comparing((SourceFile s) -> s.path().toString());
        sources.sort(byPath);
        tests.sort(byPath);
        Set<String> underSourceRoot = new LinkedHashSet<>();
        for (SourceFile s : sources) {
            String fileName = s.path().getFileName().toString();
            underSourceRoot.add(s.pkg().isEmpty() ? fileName : s.pkg().replace('.', '/') + "/" + fileName);
        }
        return new Index(List.copyOf(sources), List.copyOf(tests), underSourceRoot);
    }

    /**
     * 路径里主源码根（{@code src/<非测试源集>/java|kotlin}）之后的第一个元素的下标；不在主源码根下面时为 -1。
     */
    private static int sourceRootStart(Path path, int rootDepth) {
        return sourceRootStart(path, rootDepth, false);
    }

    /** 同上；{@code test} 为 true 时找的是测试源码根（{@code src/test|tests|…/java|kotlin}）。 */
    private static int sourceRootStart(Path path, int rootDepth, boolean test) {
        int count = path.getNameCount();
        for (int i = rootDepth; i + 2 < count - 1; i++) {
            if (!"src".equals(path.getName(i).toString())) {
                continue;
            }
            String sourceSet = path.getName(i + 1).toString().toLowerCase(Locale.ROOT);
            if (TEST_SOURCE_SETS.contains(sourceSet) != test) {
                continue;
            }
            if (SOURCE_DIRS.contains(path.getName(i + 2).toString())) {
                return i + 3;
            }
        }
        return -1;
    }

    /** 下标 [from, to]（含两端）的路径元素，用 / 连起来。 */
    private static String join(Path path, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i <= to; i++) {
            if (!sb.isEmpty()) {
                sb.append('/');
            }
            sb.append(path.getName(i));
        }
        return sb.toString();
    }

    /** 一批全限定类名 → 哪些在仓库主源码里还存在。 */
    public static Result check(Path projectRoot, Collection<String> fullyQualifiedClassNames) {
        return check(index(projectRoot), fullyQualifiedClassNames);
    }

    /** 同上，索引已经建好时用这个，不必重复遍历仓库。 */
    public static Result check(Index index, Collection<String> fullyQualifiedClassNames) {
        Set<String> present = new LinkedHashSet<>();
        Set<String> missing = new LinkedHashSet<>();
        if (fullyQualifiedClassNames == null) {
            return new Result(List.of(), List.of());
        }
        for (String name : fullyQualifiedClassNames) {
            if (name == null || name.isBlank()) {
                continue;
            }
            (index.exists(name) ? present : missing).add(name.strip());
        }
        return new Result(List.copyOf(present), List.copyOf(missing));
    }
}
