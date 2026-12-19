package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.ram.kg.SourceFreshness;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner.ClassStat;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner.Freshness;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner.GitHead;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner.InfraHolder;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner.PackageStat;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner.ProjectFacts;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 项目现状的确定性扫描：哪些控制器直接持有仓库或驱动、各包体量、最大的类、代码当前的提交。
 * 夹具是临时目录里的小仓库（{@link SourceRepoFixture}）。
 */
@DisplayName("ProjectFactsScanner 确定性扫描")
class ProjectFactsScannerTest {

    @TempDir
    Path repo;

    @Test
    @DisplayName("扫出直接持有仓库 / EntityManager / JdbcTemplate 的控制器；只依赖业务的控制器、非控制器、test 源集里的都不算")
    void findsControllersThatHoldInfrastructure() throws IOException {
        SourceRepoFixture.build(repo);

        ProjectFacts facts = ProjectFactsScanner.scan(repo);

        assertThat(facts.isEmpty()).isFalse();
        assertThat(facts.sourceFiles()).as("6 个 Java 主源码 + 1 个 Kotlin；test 源集里的不算").isEqualTo(7);
        assertThat(facts.kotlinFiles()).isEqualTo(1);
        assertThat(facts.testFiles()).as("test 源集里的文件单独计数，不算进主源码").isEqualTo(1);
        assertThat(facts.testLines()).isPositive();
        assertThat(facts.index().tests()).extracting(SourceFreshness.SourceFile::path)
                .singleElement().asString().endsWith("TestController.java");
        long mainLines = 0;
        for (SourceFreshness.SourceFile source : facts.index().sources()) {
            mainLines += Files.readString(source.path()).lines().count();
        }
        assertThat(facts.sourceLines()).as("主源码行数只含主源码文件").isEqualTo(mainLines);
        assertThat(facts.controllersHoldingInfra())
                .extracting(InfraHolder::className)
                .containsExactly("com.x.svc.BigController", "com.x.web.AnnotatedEndpoint",
                        "com.x.web.GoodsController", "com.x.web.OrderController");
        assertThat(facts.controllersHoldingInfra())
                .filteredOn(h -> h.className().endsWith("OrderController"))
                .singleElement()
                .satisfies(h -> {
                    assertThat(h.holds()).containsExactly("OrderRepository");
                    assertThat(h.file()).endsWith("OrderController.java");
                });
        assertThat(facts.controllersHoldingInfra())
                .filteredOn(h -> h.className().endsWith("BigController"))
                .singleElement()
                .extracting(InfraHolder::holds)
                .as("Kotlin 主构造参数里注入的仓库也算持有")
                .isEqualTo(List.of("RepoRepository"));
    }

    @Test
    @DisplayName("各包体量按行数从多到少，只算包内直接的文件；最大的类按行数列出")
    void packageSizesAndLargestClasses() throws IOException {
        SourceRepoFixture.build(repo);

        ProjectFacts facts = ProjectFactsScanner.scan(repo);

        assertThat(facts.packages()).extracting(PackageStat::pkg).containsExactly("com.x.svc", "com.x.web");
        PackageStat svc = facts.packages().get(0);
        assertThat(svc.module()).isEqualTo("lib/src/main");
        assertThat(svc.files()).isEqualTo(1);
        assertThat(svc.lines()).isEqualTo(SourceRepoFixture.BIG_SERVICE_LINES);
        PackageStat web = facts.packages().get(1);
        assertThat(web.module()).isEqualTo("app/src/main");
        assertThat(web.files()).isEqualTo(6);
        assertThat(facts.sourceLines()).isGreaterThan(SourceRepoFixture.BIG_SERVICE_LINES);
        assertThat(facts.largestClasses()).extracting(ClassStat::className)
                .containsExactly("com.x.svc.BigController");
    }

    @Test
    @DisplayName("不是 git 仓库时提交读不到；有了提交就给出缩写提交号与最后提交时间")
    void gitHeadOfTheWorkingCopy() throws Exception {
        SourceRepoFixture.build(repo);
        assertThat(ProjectFactsScanner.gitHead(repo).known()).as("还没 git init").isFalse();

        try (Git git = Git.init().setDirectory(repo.toFile()).call()) {
            git.add().addFilepattern(".").call();
            git.commit().setMessage("init").setAuthor("tester", "tester@example.com")
                    .setCommitter("tester", "tester@example.com").call();
        }

        GitHead head = ProjectFactsScanner.gitHead(repo);
        assertThat(head.known()).isTrue();
        assertThat(head.commit()).hasSize(8);
        assertThat(head.branch()).isNotBlank();
        assertThat(head.commitTime()).isNotNull().isPositive();
    }

    @Test
    @DisplayName("路径不可读时各项为空")
    void unreadablePathGivesEmptyFacts() {
        ProjectFacts facts = ProjectFactsScanner.scan(repo.resolve("nope"));

        assertThat(facts.isEmpty()).isTrue();
        assertThat(facts.controllersHoldingInfra()).isEmpty();
        assertThat(facts.gitHead().known()).isFalse();
        assertThat(ProjectFactsScanner.promptBlock(facts, null)).contains("没有扫到主源码");
    }

    @Test
    @DisplayName("没有测试源集时明说没扫到测试，不留给模型去猜")
    void noTestSourcesIsStatedExplicitly() throws IOException {
        Path plain = repo.resolve("plain");
        Files.createDirectories(plain.resolve("src/main/java/a"));
        Files.writeString(plain.resolve("src/main/java/a/A.java"), "package a;\nclass A {}\n");

        ProjectFacts facts = ProjectFactsScanner.scan(plain);

        assertThat(facts.testFiles()).isZero();
        assertThat(ProjectFactsScanner.promptBlock(facts, null))
                .contains("测试源码：src/test 等测试源集下没有扫到 Java / Kotlin 文件");
    }

    @Test
    @DisplayName("写进提示词的「确定性扫描结果」：清单与数字都在；图谱与代码是否同一提交、过期了几个类都说清楚")
    void promptBlockStatesFactsAndFreshness() {
        PackageStat web = new PackageStat("app/src/main", "com.x.web", 6, 40);
        PackageStat svc = new PackageStat("lib/src/main", "com.x.svc", 1, 320);
        ProjectFacts facts = new ProjectFacts(7, 1, 360,
                List.of(new InfraHolder("com.x.web.OrderController", "app/src/main/java/OrderController.java",
                        List.of("OrderRepository"))),
                List.of(svc, web),
                List.of(new ClassStat("com.x.svc.BigController", "lib/BigController.kt", 320L)),
                new GitHead("abc12345", "main", 1797262600L), SourceFreshness.index(null), 3, 410);

        String same = ProjectFactsScanner.promptBlock(facts, new Freshness(facts, "abc12345", "main",
                Instant.parse("2026-12-13T02:00:00Z"), facts.gitHead(), 2, List.of("com.x.web.GoneController"), true));
        assertThat(same)
                .contains("## 确定性扫描结果（以此为准）")
                .contains("7 个文件").contains("360 行")
                // 模型曾凭「源码 11 个文件」写出「项目无测试文件」（2026-12-19 真机，实际 45 个测试）：测试规模要作为事实给出
                .contains("测试源码：3 个文件，共 410 行")
                .contains("不要写成「没有」或「缺乏」")
                .contains("控制器：1 个：OrderController[OrderRepository]")
                .contains("lib/src/main com.x.svc：1 个文件 / 320 行")
                .contains("BigController（lib/BigController.kt，320 行）")
                .contains("图谱构建于").contains("abc12345")
                .contains("与代码当前提交一致")
                .contains("2 个类在源码里已经不存在，已过滤")
                .contains("com.x.web.GoneController");

        String stale = ProjectFactsScanner.promptBlock(facts, new Freshness(facts, "0000000aaaa", "main",
                Instant.parse("2026-12-13T02:00:00Z"), facts.gitHead(), 0, List.of(), true));
        assertThat(stale).contains("图谱落后于代码").contains("abc12345");

        String noGraph = ProjectFactsScanner.promptBlock(facts, new Freshness(facts, null, null, null,
                new GitHead(null, null, null), 0, List.of(), false));
        assertThat(noGraph)
                .contains("图谱没有记录构建时间与对应的提交")
                .contains("源码扫描不适用");
    }
}
