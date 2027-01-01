package com.huawei.hisi.v8;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * v8 数据初始化脚本入口：原 Neo4j 库 → 指定空 Neo4j 库、原 SQLite → 指定空 SQLite，
 * 同时在新库完成 v8 身份初始化，把所有原始物理路径改写为 project_id / repo_id 映射。
 *
 * <p>使用方式（既可用打包后的 Spring Boot 可执行 jar 通过 PropertiesLauncher 运行，
 * 也可由 {@code scripts/v8-init.sh|bat} 包装）：
 * <pre>
 * java -Dloader.main=com.huawei.hisi.v8.V8DataInitializer -cp hisi-dev-tool.jar \
 *   org.springframework.boot.loader.launch.PropertiesLauncher \
 *   --src-sqlite /data/devtool.db --dst-sqlite /data-v8/devtool.db \
 *   --src-neo4j-uri bolt://localhost:7687 --src-neo4j-user neo4j --src-neo4j-password *** \
 *   --dst-neo4j-uri bolt://localhost:7688 --dst-neo4j-user neo4j --dst-neo4j-password ***
 * </pre>
 * 也可用环境变量：V8_SRC_SQLITE / V8_DST_SQLITE / V8_SRC_NEO4J_URI / V8_SRC_NEO4J_USER /
 * V8_SRC_NEO4J_PASSWORD / V8_SRC_NEO4J_DATABASE / V8_DST_NEO4J_URI / V8_DST_NEO4J_USER /
 * V8_DST_NEO4J_PASSWORD / V8_DST_NEO4J_DATABASE；源 Neo4j 未单独指定时回退 NEO4J_URI/NEO4J_USERNAME/NEO4J_PASSWORD。
 * {@code --skip-neo4j} 可只迁移 SQLite（图谱稍后另行迁移）。
 */
public final class V8DataInitializer {

    private V8DataInitializer() {
    }

    public static void main(String[] args) {
        try {
            Map<String, Object> report = run(args);
            ObjectMapper om = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
            System.out.println("=== V8 INIT REPORT ===");
            System.out.println(om.writeValueAsString(report));
            String reportPath = null;
            for (int i = 0; i < args.length; i++) {
                if ("--report".equals(args[i]) && i + 1 < args.length) {
                    reportPath = args[i + 1];
                } else if (args[i].startsWith("--report=")) {
                    reportPath = args[i].substring("--report=".length());
                }
            }
            if (reportPath != null && !reportPath.isBlank()) {
                Path rp = Path.of(reportPath).toAbsolutePath();
                if (rp.getParent() != null) {
                    Files.createDirectories(rp.getParent());
                }
                om.writeValue(rp.toFile(), report);
            }
        } catch (IllegalArgumentException e) {
            System.err.println("[V8Init] 参数错误: " + e.getMessage());
            System.err.println(usage());
            System.exit(2);
        } catch (Exception e) {
            System.err.println("[V8Init] 迁移失败: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    static String usage() {
        return """
                用法: v8-init [--src-sqlite <原SQLite文件>] [--dst-sqlite <空SQLite文件>]
                              [--src-neo4j-uri <bolt://...>] [--src-neo4j-user <user>] [--src-neo4j-password <pwd>]
                              [--src-neo4j-database <db，默认 neo4j>]
                              [--dst-neo4j-uri <bolt://...>] [--dst-neo4j-user <user>] [--dst-neo4j-password <pwd>]
                              [--dst-neo4j-database <db，默认 neo4j>]
                              [--overwrite-sqlite] [--skip-neo4j] [--batch-size 500] [--report <json文件>]
                说明: 目标 SQLite 必须不存在或为空文件（--overwrite-sqlite 才覆盖）；目标 Neo4j 库必须为空，脚本不会清空非空库；
                      也可用 V8_* 环境变量提供参数（见类注释）。
                """;
    }

    public static Map<String, Object> run(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        if (opts.containsKey("help")) {
            System.out.println(usage());
            return Map.of("help", true);
        }
        Map<String, String> env = new LinkedHashMap<>();
        // 环境变量兜底（参数优先）
        Map<String, String> resolved = new LinkedHashMap<>();
        String[][] envMap = {
                {"src-sqlite", "V8_SRC_SQLITE"},
                {"dst-sqlite", "V8_DST_SQLITE"},
                {"src-neo4j-uri", "V8_SRC_NEO4J_URI"},
                {"src-neo4j-user", "V8_SRC_NEO4J_USER"},
                {"src-neo4j-password", "V8_SRC_NEO4J_PASSWORD"},
                {"src-neo4j-database", "V8_SRC_NEO4J_DATABASE"},
                {"dst-neo4j-uri", "V8_DST_NEO4J_URI"},
                {"dst-neo4j-user", "V8_DST_NEO4J_USER"},
                {"dst-neo4j-password", "V8_DST_NEO4J_PASSWORD"},
                {"dst-neo4j-database", "V8_DST_NEO4J_DATABASE"}
        };
        for (String[] pair : envMap) {
            String v = opts.get(pair[0]);
            if (v == null || v.isBlank()) {
                v = System.getenv(pair[1]);
            }
            if ((v == null || v.isBlank()) && pair[0].startsWith("src-neo4j-")) {
                v = switch (pair[0].substring("src-neo4j-".length())) {
                    case "uri" -> firstEnv("NEO4J_URI");
                    case "user" -> firstEnv("NEO4J_USERNAME", "NEO4J_USER");
                    case "password" -> firstEnv("NEO4J_PASSWORD");
                    case "database" -> firstEnv("NEO4J_DATABASE");
                    default -> null;
                };
            }
            resolved.put(pair[0], v == null ? "" : v.trim());
        }
        if (resolved.get("src-neo4j-database").isBlank()) {
            resolved.put("src-neo4j-database", "neo4j");
        }
        if (resolved.get("dst-neo4j-database").isBlank()) {
            resolved.put("dst-neo4j-database", "neo4j");
        }
        boolean overwriteSqlite = opts.containsKey("overwrite-sqlite") || "true".equals(opts.get("overwrite-sqlite"));
        boolean skipNeo4j = opts.containsKey("skip-neo4j") && !"false".equals(opts.get("skip-neo4j"));
        int batchSize = parseInt(opts.getOrDefault("batch-size", "500"), 500);

        String srcSqlite = required(resolved, "src-sqlite", "--src-sqlite / V8_SRC_SQLITE");
        String dstSqlite = required(resolved, "dst-sqlite", "--dst-sqlite / V8_DST_SQLITE");
        Path srcSqlitePath = Path.of(srcSqlite).toAbsolutePath().normalize();
        Path dstSqlitePath = Path.of(dstSqlite).toAbsolutePath().normalize();
        if (!Files.isRegularFile(srcSqlitePath)) {
            throw new IllegalArgumentException("源 SQLite 不存在: " + srcSqlitePath);
        }
        if (srcSqlitePath.equals(dstSqlitePath)
                || srcSqlitePath.toString().equalsIgnoreCase(dstSqlitePath.toString())
                || (Files.exists(dstSqlitePath) && Files.isSameFile(srcSqlitePath, dstSqlitePath))) {
            throw new IllegalArgumentException("源与目标 SQLite 不能是同一个文件（拒绝执行，避免覆盖源库）");
        }
        if (!skipNeo4j) {
            required(resolved, "src-neo4j-uri", "--src-neo4j-uri / NEO4J_URI");
            required(resolved, "dst-neo4j-uri", "--dst-neo4j-uri / V8_DST_NEO4J_URI");
            if (sameNeo4jTarget(resolved.get("src-neo4j-uri"), resolved.get("src-neo4j-database"),
                    resolved.get("dst-neo4j-uri"), resolved.get("dst-neo4j-database"))) {
                throw new IllegalArgumentException("源与目标 Neo4j 不能是同一个库（同 URI 同 database；拒绝执行，避免写入源库）");
            }
        }

        Consumer<String> log = s -> System.out.println("[V8Init] " + s);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("startedAt", LocalDateTime.now().toString());
        report.put("srcSqlite", srcSqlitePath.toString());
        report.put("dstSqlite", dstSqlitePath.toString());
        report.put("skipNeo4j", skipNeo4j);
        report.put("srcNeo4j", skipNeo4j ? null : (resolved.get("src-neo4j-uri") + " db=" + resolved.get("src-neo4j-database")));
        report.put("dstNeo4j", skipNeo4j ? null : (resolved.get("dst-neo4j-uri") + " db=" + resolved.get("dst-neo4j-database")));

        // ── 1. SQLite 复制 ─────────────────────────────────────────
        if (Files.exists(dstSqlitePath)) {
            if (overwriteSqlite) {
                Files.deleteIfExists(dstSqlitePath);
                Files.deleteIfExists(Path.of(dstSqlitePath + "-wal"));
                Files.deleteIfExists(Path.of(dstSqlitePath + "-shm"));
                log.accept("--overwrite-sqlite：已删除既有目标 SQLite " + dstSqlitePath);
            } else if (V8SqliteMigrator.sqliteHasUserTables(dstSqlitePath)) {
                throw new IllegalArgumentException("目标 SQLite 已有表数据（不是空库）: " + dstSqlitePath
                        + "；确需覆盖请加 --overwrite-sqlite");
            } else {
                Files.deleteIfExists(dstSqlitePath);
            }
        }
        if (dstSqlitePath.getParent() != null) {
            Files.createDirectories(dstSqlitePath.getParent());
        }
        String sourceSqliteShaBefore = sha256OfFile(srcSqlitePath);
        vacuumInto(srcSqlitePath, dstSqlitePath);
        String sourceSqliteShaAfterCopy = sha256OfFile(srcSqlitePath);
        if (!sourceSqliteShaBefore.equals(sourceSqliteShaAfterCopy)) {
            throw new IllegalStateException("源 SQLite 在复制期间发生了变化（请先停止使用源 SQLite 的后端/进程再迁移）: "
                    + srcSqlitePath);
        }
        log.accept("SQLite 已复制（只读源，SHA-256 前后一致）: " + srcSqlitePath + " → " + dstSqlitePath);

        // ── 2. 收集源图谱 projectPath（用于补建未登记旧路径的项目+仓库） ──
        Set<String> graphPaths = new LinkedHashSet<>();
        Driver srcDriver = null;
        Driver dstDriver = null;
        try {
            if (!skipNeo4j) {
                srcDriver = openDriver(resolved.get("src-neo4j-uri"), resolved.get("src-neo4j-user"),
                        resolved.get("src-neo4j-password"));
                srcDriver.verifyConnectivity();
                graphPaths.addAll(V8Neo4jMigrator.collectProjectPaths(srcDriver, resolved.get("src-neo4j-database")));
                log.accept("源图谱 projectPath 值 " + graphPaths.size() + " 个");

                // 目标空库检查尽早失败（在动 SQLite 迁移前确认参数连通性）
                dstDriver = openDriver(resolved.get("dst-neo4j-uri"), resolved.get("dst-neo4j-user"),
                        resolved.get("dst-neo4j-password"));
                dstDriver.verifyConnectivity();
            }

            // ── 3. 目标 SQLite 全量 v8 初始化/重写 ─────────────────
            SingleConnectionDataSource ds = new SingleConnectionDataSource(
                    "jdbc:sqlite:" + dstSqlitePath.toString().replace('\\', '/'), true);
            try {
                JdbcTemplate jdbc = new JdbcTemplate(ds);
                V8SqliteMigrator.SqliteMigrationStats sqliteStats =
                        V8SqliteMigrator.migrate(jdbc, graphPaths, log);
                report.put("sqlite", sqliteStats);
                List<String> allWarnings = new ArrayList<>(sqliteStats.warnings());

                // ── 4. Neo4j 全量复制 + 重写 ───────────────────────
                if (!skipNeo4j) {
                    Map<String, String> rawToRepoId = new LinkedHashMap<>();
                    for (Map<String, Object> row : jdbc.queryForList(
                            "SELECT old_path, repo_id FROM path_id_mapping ORDER BY LENGTH(old_path) DESC")) {
                        rawToRepoId.put(String.valueOf(row.get("old_path")), String.valueOf(row.get("repo_id")));
                    }
                    V8PathRewriter.Rules rules = V8PathRewriter.build(rawToRepoId);
                    log.accept("图谱重写规则 " + rules.patternCount() + " 条，开始复制 Neo4j 节点/关系...");
                    V8Neo4jMigrator.GraphCopyStats graphStats = V8Neo4jMigrator.copyAll(
                            srcDriver, resolved.get("src-neo4j-database"),
                            dstDriver, resolved.get("dst-neo4j-database"),
                            rules, batchSize);
                    report.put("neo4j", graphStats);
                    allWarnings.addAll(graphStats.warnings());
                    if (graphStats.sourceNodes() != graphStats.copiedNodes()
                            || graphStats.sourceRelationships() != graphStats.copiedRelationships()) {
                        throw new IllegalStateException("图谱复制数量不一致：节点 " + graphStats.copiedNodes()
                                + "/" + graphStats.sourceNodes() + "，关系 " + graphStats.copiedRelationships()
                                + "/" + graphStats.sourceRelationships());
                    }
                }
                report.put("dataQualityWarnings", allWarnings);
            } finally {
                ds.destroy();
            }
        } finally {
            if (srcDriver != null) {
                try {
                    srcDriver.close();
                } catch (Exception ignored) {
                }
            }
            if (dstDriver != null) {
                try {
                    dstDriver.close();
                } catch (Exception ignored) {
                }
            }
        }
        report.put("finishedAt", LocalDateTime.now().toString());
        // 最终再校验一次源 SQLite（只读连接 + 迁移结束哈希复核，报告里明确给出结论）
        String sourceSqliteShaFinal = sha256OfFile(srcSqlitePath);
        if (!sourceSqliteShaBefore.equals(sourceSqliteShaFinal)) {
            throw new IllegalStateException("源 SQLite 在迁移过程中发生了变化（请确认已停止源后端后重试）: " + srcSqlitePath);
        }
        report.put("sourceSqliteUnchanged", true);
        report.put("sourceSqliteSha256", sourceSqliteShaBefore);
        report.put("success", true);
        return report;
    }

    private static void vacuumInto(Path src, Path dst) throws Exception {
        String srcUrl = "jdbc:sqlite:" + src.toString().replace('\\', '/');
        String dstLiteral = dst.toString().replace('\\', '/').replace("'", "''");
        // 源库以只读连接打开：SQLite 层直接拒绝任何对源库的写入，VACUUM INTO 只读取源库并写出新文件
        org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig();
        cfg.setReadOnly(true);
        try (Connection c = cfg.createConnection(srcUrl);
             Statement st = c.createStatement()) {
            st.execute("VACUUM INTO '" + dstLiteral + "'");
        }
    }

    /** 迁移前后校验源 SQLite 文件未被改动（流式 SHA-256，不依赖文件锁/进程是否停止）。 */
    private static String sha256OfFile(Path file) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return java.util.HexFormat.of().formatHex(md.digest());
    }

    private static Driver openDriver(String uri, String user, String password) {
        if (user == null || user.isBlank()) {
            return GraphDatabase.driver(uri, AuthTokens.none());
        }
        return GraphDatabase.driver(uri, AuthTokens.basic(user, password == null ? "" : password));
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> opts = new LinkedHashMap<>();
        if (args == null) {
            return opts;
        }
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a == null || a.isBlank()) {
                continue;
            }
            if ("--help".equals(a) || "-h".equals(a)) {
                opts.put("help", "true");
                continue;
            }
            if (!a.startsWith("--")) {
                continue;
            }
            String key = a.substring(2);
            if (key.contains("=")) {
                int idx = key.indexOf('=');
                opts.put(key.substring(0, idx), key.substring(idx + 1));
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                opts.put(key, args[i + 1]);
                i++;
            } else {
                opts.put(key, "true");
            }
        }
        return opts;
    }

    private static String required(Map<String, String> resolved, String key, String hint) {
        String v = resolved.get(key);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("缺少参数 " + hint);
        }
        return v;
    }

    private static String firstEnv(String... names) {
        for (String n : names) {
            String v = System.getenv(n);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static int parseInt(String v, int fallback) {
        try {
            return Integer.parseInt(v.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 判断源/目标 Neo4j 是否指向同一个库（URI 去掉末尾斜杠、host 大小写不敏感；database 去空白大小写不敏感）。 */
    static boolean sameNeo4jTarget(String srcUri, String srcDb, String dstUri, String dstDb) {
        String a = stripUri((srcUri));
        String b = stripUri((dstUri));
        String adb = srcDb == null ? "" : srcDb.trim();
        String bdb = dstDb == null ? "" : dstDb.trim();
        return a.equalsIgnoreCase(b) && adb.equalsIgnoreCase(bdb);
    }

    private static String stripUri(String uri) {
        String s = uri == null ? "" : uri.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 供单测/嵌入调用：执行 SQLite + 图谱迁移（直接传连接/驱动）。 */
    public static Map<String, Object> runLibrary(String srcSqlite, String dstSqlite,
                                                 boolean overwriteSqlite, boolean skipNeo4j,
                                                 String srcUri, String srcUser, String srcPass, String srcDb,
                                                 String dstUri, String dstUser, String dstPass, String dstDb,
                                                 int batchSize, Consumer<String> log) throws Exception {
        List<String> a = new java.util.ArrayList<>();
        if (srcSqlite != null) {
            a.add("--src-sqlite");
            a.add(srcSqlite);
        }
        if (dstSqlite != null) {
            a.add("--dst-sqlite");
            a.add(dstSqlite);
        }
        if (overwriteSqlite) {
            a.add("--overwrite-sqlite");
        }
        if (skipNeo4j) {
            a.add("--skip-neo4j");
        }
        if (srcUri != null && !srcUri.isBlank()) {
            a.add("--src-neo4j-uri");
            a.add(srcUri);
        }
        if (srcUser != null && !srcUser.isBlank()) {
            a.add("--src-neo4j-user");
            a.add(srcUser);
        }
        if (srcPass != null && !srcPass.isBlank()) {
            a.add("--src-neo4j-password");
            a.add(srcPass);
        }
        if (srcDb != null && !srcDb.isBlank()) {
            a.add("--src-neo4j-database");
            a.add(srcDb);
        }
        if (dstUri != null && !dstUri.isBlank()) {
            a.add("--dst-neo4j-uri");
            a.add(dstUri);
        }
        if (dstUser != null && !dstUser.isBlank()) {
            a.add("--dst-neo4j-user");
            a.add(dstUser);
        }
        if (dstPass != null && !dstPass.isBlank()) {
            a.add("--dst-neo4j-password");
            a.add(dstPass);
        }
        if (dstDb != null && !dstDb.isBlank()) {
            a.add("--dst-neo4j-database");
            a.add(dstDb);
        }
        a.add("--batch-size");
        a.add(String.valueOf(batchSize));
        return run(a.toArray(String[]::new));
    }
}
