package com.huawei.hisi.archdiagnosis.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 源码级架构扫描（F15）：分层违规判到「类 → 它依赖的类型」、包级与类级循环依赖、超大类阈值。
 * 夹具是临时目录里的小仓库，断言的都是确定性的计数和字段。
 */
@DisplayName("架构诊断：源码扫描")
class SourceArchitectureScannerTest {

    @TempDir
    Path tempDir;

    private String repo;

    @BeforeEach
    void setUp() throws IOException {
        repo = ArchSourceFixture.build(tempDir.resolve("repo")).toString();
    }

    @Test
    @DisplayName("控制器直接依赖仓库 / Mapper / EntityManager / JDBC 模板 / 驱动 / 数据源：逐条列出，落在类型上")
    void layerViolationsAreDetectedPerType() {
        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.applicable()).isTrue();
        assertThat(result.controllerCount()).isEqualTo(4);
        assertThat(result.violatingControllerCount()).isEqualTo(2);
        assertThat(result.violationsByKind()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "REPOSITORY", 1, "MAPPER", 1, "ENTITY_MANAGER", 1, "JDBC", 1, "DATASOURCE", 1, "DRIVER", 1));

        List<SourceArchitectureScanner.LayerViolation> ofOrder = result.layerViolations().stream()
                .filter(v -> v.className().equals("com.x.web.OrderController")).toList();
        assertThat(ofOrder).extracting(SourceArchitectureScanner.LayerViolation::dependsOn)
                .containsExactly("DataSource", "EntityManager", "JdbcTemplate", "OrderMapper", "OrderRepository");
        SourceArchitectureScanner.LayerViolation repository = ofOrder.get(4);
        // 字段和构造参数里都有 OrderRepository：同一个（类型 × 成员名）只报一条
        assertThat(repository.via()).isEqualTo("FIELD");
        assertThat(repository.member()).isEqualTo("repository");
        assertThat(repository.line()).isGreaterThan(10);
        assertThat(repository.dependsOnFqn()).isEqualTo("com.x.repo.OrderRepository");
        assertThat(repository.packageName()).isEqualTo("com.x.web");
        assertThat(repository.filePath()).endsWith("com/x/web/OrderController.java");

        SourceArchitectureScanner.LayerViolation datasource = ofOrder.get(0);
        assertThat(datasource.via()).isEqualTo("LOCAL_VAR");
        assertThat(datasource.member()).isEqualTo("ds");
        assertThat(datasource.dependsOnFqn()).isEqualTo("javax.sql.DataSource");
        SourceArchitectureScanner.LayerViolation entityManager = ofOrder.get(1);
        assertThat(entityManager.via()).isEqualTo("METHOD_PARAM");
        assertThat(entityManager.member()).isEqualTo("em");
        assertThat(entityManager.dependsOnFqn()).isEqualTo("jakarta.persistence.EntityManager");
    }

    @Test
    @DisplayName("字段 / 变量名叫 repository、mapper，调用它的方法时不会把它当成类型")
    void variablesNamedLikeRepositoriesAreNotTypes() throws IOException {
        ArchSourceFixture.write(tempDir.resolve("repo"), "src/main/java/com/x/web/CallSiteController.java", """
                package com.x.web;

                import com.x.service.OrderService;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class CallSiteController {
                    private OrderService orderMapper;

                    public String call() {
                        OrderService repository = orderMapper;
                        return repository.find() + this.orderMapper.find() + System.lineSeparator();
                    }
                }
                """);

        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.layerViolations()).noneMatch(v -> v.className().equals("com.x.web.CallSiteController"));
        // 对静态工具类的静态调用仍然算依赖
        assertThat(result.controllerCount()).isEqualTo(5);
    }

    @Test
    @DisplayName("字段名叫仓库、类型是服务：不算；类名不带 Controller 但标了 @RestController：算")
    void fieldTypeMattersNotTheFieldName() {
        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        List<String> violators = result.layerViolations().stream()
                .map(SourceArchitectureScanner.LayerViolation::className).distinct().sorted().toList();
        assertThat(violators).containsExactly("com.x.web.AnnotatedEndpoint", "com.x.web.OrderController");
        SourceArchitectureScanner.LayerViolation endpoint = result.layerViolations().stream()
                .filter(v -> v.className().equals("com.x.web.AnnotatedEndpoint")).findFirst().orElseThrow();
        assertThat(endpoint.dependsOn()).isEqualTo("Neo4jClient");
        assertThat(endpoint.kind()).isEqualTo("DRIVER");
    }

    @Test
    @DisplayName("包级循环依赖：a → b → c → a 是一组；类级循环：C1 和 A2 互相调用是一组")
    void packageAndClassCycles() {
        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.packageCycles()).hasSize(1);
        assertThat(result.packageCycles().get(0).members()).containsExactly("com.x.a", "com.x.b", "com.x.c");
        assertThat(result.packageCycles().get(0).edgeCount()).isEqualTo(4);
        assertThat(result.packageCyclesTruncated()).isFalse();

        assertThat(result.classCycles()).hasSize(1);
        assertThat(result.classCycles().get(0).members()).containsExactly("com.x.a.A2", "com.x.c.C1");
        assertThat(result.classCycles().get(0).edgeCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("超大类：行数 ≥ 1500 或方法数 ≥ 60 的列出来，写明超的是哪一项，按行数从多到少")
    void oversizedClassesByLinesOrMethods() {
        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.oversizedClasses()).extracting(SourceArchitectureScanner.OversizedClass::className)
                .containsExactly("com.x.big.HugeService", "com.x.big.ManyMethods");
        SourceArchitectureScanner.OversizedClass huge = result.oversizedClasses().get(0);
        assertThat(huge.lines()).isEqualTo(ArchSourceFixture.HUGE_SERVICE_LINES);
        assertThat(huge.reasons()).hasSize(1);
        assertThat(huge.reasons().get(0)).startsWith("行数 " + ArchSourceFixture.HUGE_SERVICE_LINES + " ≥ 1500");
        SourceArchitectureScanner.OversizedClass many = result.oversizedClasses().get(1);
        assertThat(many.methodCount()).isEqualTo(ArchSourceFixture.MANY_METHODS);
        assertThat(many.reasons()).hasSize(1);
        assertThat(many.reasons().get(0)).startsWith("方法数 60 ≥ 60");
        assertThat(SourceArchitectureScanner.GOD_CLASS_MAX_LINES).isEqualTo(1500);
        assertThat(SourceArchitectureScanner.GOD_CLASS_MAX_METHODS).isEqualTo(60);
    }

    @Test
    @DisplayName("图谱里的类名在源码里还在不在、包名是什么（给架构诊断过滤过期条目用）")
    void classLookupForGraphItems() {
        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.classExists("com.x.web.OrderController")).isTrue();
        assertThat(result.classExists("com.x.web.OrderController$Inner")).isTrue();
        assertThat(result.classExists("OrderController")).isTrue();
        assertThat(result.classExists("com.x.web.GoneController")).isFalse();
        assertThat(result.classExists("GoneController")).isFalse();
        assertThat(result.isAmbiguous("Same")).isTrue();
        assertThat(result.classExists("Same")).isTrue();
        assertThat(result.classExists(null)).isTrue();
        assertThat(result.classExists(" ")).isTrue();
        assertThat(result.packageOf("com.x.web.OrderController")).isEqualTo("com.x.web");
        assertThat(result.packageOf("OrderController")).isEqualTo("com.x.web");
        assertThat(result.packageOf("Same")).isNull();
        assertThat(result.packageOf("no.such.Clazz")).isNull();
        assertThat(result.packageOf(null)).isNull();
        assertThat(result.packages().get("com.x.web")).isEqualTo(4);
        assertThat(result.scannedFiles()).isEqualTo(15);
        assertThat(result.parseFailures()).isZero();
    }

    @Test
    @DisplayName("不是 Java 仓库 / 目录不存在：不适用，各项为空")
    void notApplicableWhenNoJavaSources() throws IOException {
        Path empty = tempDir.resolve("empty");
        Files.createDirectories(empty);
        ArchSourceFixture.write(empty, "app/src/main/kotlin/com/x/App.kt", "package com.x\n");

        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(empty.toString(), tempDir.resolve("missing").toString()));

        assertThat(result.applicable()).isFalse();
        assertThat(result.layerViolations()).isEmpty();
        assertThat(result.packageCycles()).isEmpty();
        assertThat(result.classCycles()).isEmpty();
        assertThat(result.oversizedClasses()).isEmpty();
        assertThat(result.kotlinFilesSkipped()).isEqualTo(1);
        assertThat(result.classExists("com.x.App")).isFalse();
        assertThat(SourceArchitectureScanner.scan(null).applicable()).isFalse();
    }

    @Test
    @DisplayName("解析不了的文件：计入 parseFailures，类按文件名登记（不会被判成「已不存在」）")
    void unparsableFilesAreCounted() throws IOException {
        ArchSourceFixture.write(tempDir.resolve("repo"), "src/main/java/com/x/web/BrokenController.java",
                "package com.x.web; public class BrokenController { this is not java");

        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.parseFailures()).isEqualTo(1);
        assertThat(result.classExists("com.x.web.BrokenController")).isTrue();
    }

    @Test
    @DisplayName("哪些类型算基础设施：全限定名前缀、简单名名单；以 Repository / Mapper / Dao 结尾的只有项目里的类才算")
    void infraKindRules() {
        // 外部类型：认全限定名前缀和简单名名单
        assertThat(SourceArchitectureScanner.infraKind("Driver", "org.neo4j.driver.Driver", false)).isEqualTo("DRIVER");
        assertThat(SourceArchitectureScanner.infraKind("Session", "org.neo4j.ogm.session.Session", false)).isEqualTo("DRIVER");
        assertThat(SourceArchitectureScanner.infraKind("Connection", "java.sql.Connection", false)).isEqualTo("JDBC");
        assertThat(SourceArchitectureScanner.infraKind("DataSource", "javax.sql.DataSource", false)).isEqualTo("DATASOURCE");
        assertThat(SourceArchitectureScanner.infraKind("JpaRepository", "org.springframework.data.jpa.repository.JpaRepository", false))
                .isEqualTo("REPOSITORY");
        assertThat(SourceArchitectureScanner.infraKind("JdbcTemplate", null, false)).isEqualTo("JDBC");
        assertThat(SourceArchitectureScanner.infraKind("EntityManager", null, false)).isEqualTo("ENTITY_MANAGER");
        assertThat(SourceArchitectureScanner.infraKind("OrderService", "com.x.service.OrderService", false)).isNull();
        assertThat(SourceArchitectureScanner.infraKind("RepositoryHolder", null, false)).isNull();
        assertThat(SourceArchitectureScanner.infraKind("", "x", false)).isNull();
        assertThat(SourceArchitectureScanner.infraKind(null, "x", false)).isNull();
        // 解析不出全限定名（通配 import 进来的外部类型）：只好看后缀
        assertThat(SourceArchitectureScanner.infraKind("UserMapper", null, false)).isEqualTo("MAPPER");
        assertThat(SourceArchitectureScanner.infraKind("Connection", null, false)).isNull();

        // 项目里的类：按后缀算——项目自己叫 XxxRepository / XxxMapper 的就是仓库 / Mapper
        assertThat(SourceArchitectureScanner.infraKind("OrderRepository", "com.x.repo.OrderRepository", true)).isEqualTo("REPOSITORY");
        assertThat(SourceArchitectureScanner.infraKind("AccountDao", "x.y.AccountDao", true)).isEqualTo("DAO");
        assertThat(SourceArchitectureScanner.infraKind("OrderService", "com.x.service.OrderService", true)).isNull();

        // 外部类型名字像、其实不是数据访问：不算（JGit 的 Repository 是 git 仓库，Jackson 的 ObjectMapper 是 JSON 映射器）
        assertThat(SourceArchitectureScanner.infraKind("Repository", "org.eclipse.jgit.lib.Repository", false)).isNull();
        assertThat(SourceArchitectureScanner.infraKind("ObjectMapper", "com.fasterxml.jackson.databind.ObjectMapper", false)).isNull();
        assertThat(SourceArchitectureScanner.infraKind("ObjectMapper", null, false)).isNull();
    }

    @Test
    @DisplayName("强连通分量：迭代版 Tarjan，结果确定（成员升序、组按大小排）")
    void stronglyConnectedComponentsAreDeterministic() {
        Map<String, Set<String>> graph = Map.of(
                "a", Set.of("b"),
                "b", Set.of("c"),
                "c", Set.of("a", "d"),
                "d", Set.of("e"),
                "e", Set.of("d"),
                "f", Set.of("g"),
                "g", Set.of());

        List<SourceArchitectureScanner.Cycle> cycles = SourceArchitectureScanner.stronglyConnected(
                Set.of("a", "b", "c", "d", "e", "f", "g"), graph, null);

        assertThat(cycles).hasSize(2);
        assertThat(cycles.get(0).members()).containsExactly("a", "b", "c");
        assertThat(cycles.get(0).edgeCount()).isEqualTo(3);
        assertThat(cycles.get(1).members()).containsExactly("d", "e");
        assertThat(cycles.get(1).edgeCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("循环很多时最多列 50 组并标记截断")
    void cyclesAreCapped() throws IOException {
        // 60 对互相引用的类（60 个独立的两人环）
        for (int i = 0; i < 60; i++) {
            ArchSourceFixture.write(tempDir.resolve("repo"), "src/main/java/com/x/ring/P" + i + "Left.java",
                    "package com.x.ring; public class P" + i + "Left { P" + i + "Right r; }\n");
            ArchSourceFixture.write(tempDir.resolve("repo"), "src/main/java/com/x/ring/P" + i + "Right.java",
                    "package com.x.ring; public class P" + i + "Right { P" + i + "Left l; }\n");
        }

        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        // 类级：夹具里原有的 1 组 + 60 组新的；最多列 MAX_CYCLES 组
        assertThat(result.classCycles()).hasSize(SourceArchitectureScanner.MAX_CYCLES);
        assertThat(result.classCyclesTruncated()).isTrue();
        // 都在 com.x.ring 这一个包里：包级循环还是只有夹具里那一组
        assertThat(result.packageCycles()).hasSize(1);
    }

    @Test
    @DisplayName("同一个类的文件用平台编码（非 UTF-8）写：读得出来，行数和类型名可用")
    void nonUtf8SourcesAreStillCounted() throws IOException {
        // 用 ISO-8859-1 写入带重音字符的注释：按 UTF-8 读会抛异常，应该退回平台编码再读
        String text = "package com.x.enc;\n// caf\u00e9 r\u00e9sum\u00e9\npublic class EncodedController {\n"
                + "    private final com.x.repo.OrderRepository repository;\n}\n";
        Path file = tempDir.resolve("repo/src/main/java/com/x/enc/EncodedController.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.ISO_8859_1);

        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(repo));

        assertThat(result.classExists("com.x.enc.EncodedController")).isTrue();
        assertThat(result.layerViolations()).anyMatch(v -> v.className().equals("com.x.enc.EncodedController")
                && v.dependsOn().equals("OrderRepository") && v.via().equals("FIELD"));
    }

    @Test
    @DisplayName("框架入口：启动类（main）、配置类、方法上的回调注解都记下原因；普通类与嵌套类各算各的")
    void frameworkEntriesAreRecordedPerClass() throws IOException {
        // 2026-12-19 真机：Spring Boot 启动类在调用图里零出入度，被判成幽灵类——这类由框架调用的类要能从源码认出来
        Path entries = tempDir.resolve("entries");
        ArchSourceFixture.write(entries, "src/main/java/com/x/App.java", """
                package com.x;
                import org.springframework.boot.autoconfigure.SpringBootApplication;
                @SpringBootApplication
                public class App {
                    public static void main(String[] args) {}
                }
                """);
        ArchSourceFixture.write(entries, "src/main/java/com/x/Config.java", """
                package com.x;
                import org.springframework.context.annotation.Configuration;
                @Configuration
                public class Config {
                    public static class Nested {}
                }
                """);
        ArchSourceFixture.write(entries, "src/main/java/com/x/Job.java", """
                package com.x;
                import org.springframework.scheduling.annotation.Scheduled;
                public class Job {
                    @Scheduled(fixedDelay = 1000)
                    public void tick() {}
                }
                """);
        ArchSourceFixture.write(entries, "src/main/java/com/x/Plain.java",
                "package com.x;\npublic class Plain {\n    public int f() { return 1; }\n}\n");

        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(entries.toString()));

        assertThat(result.frameworkEntryReason("com.x.App")).isEqualTo("main 方法");
        assertThat(result.frameworkEntryReason("com.x.Config")).isEqualTo("类上标了 @Configuration");
        assertThat(result.frameworkEntryReason("com.x.Job")).isEqualTo("方法上标了 @Scheduled");
        assertThat(result.frameworkEntryReason("com.x.Plain")).isNull();
        // 图谱里嵌套类写成 Outer$Inner；不带包名的写法只在同名类唯一时判得了
        assertThat(result.frameworkEntryReason("com.x.Config$Nested")).isNull();
        assertThat(result.frameworkEntryReason("App")).isEqualTo("main 方法");
        assertThat(result.frameworkEntryReason("Plain")).isNull();
        assertThat(result.frameworkEntryReason("com.x.Missing")).isNull();
    }
}
