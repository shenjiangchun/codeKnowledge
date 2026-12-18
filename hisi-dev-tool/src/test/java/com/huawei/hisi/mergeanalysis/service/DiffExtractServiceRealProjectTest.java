package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integration test using the real test project at test-projects/java-spring-test（主工作树的夹具，带
 * master / feature-a / feature-b 三个分支）。夹具不存在时按「跳过」处理（assumeTrue），不再假装跑过。
 */
class DiffExtractServiceRealProjectTest {

    // 夹具在主工作树里；v7 工作树导出没有 test-projects。可用 -DtestProjectPath=… 覆盖
    private static final String TEST_PROJECT_PATH = System.getProperty("testProjectPath",
            Paths.get("C:/Users/47583/projects/hisi_dev_tool v5.0/test-projects/java-spring-test")
                    .normalize().toString());

    private static DiffExtractService service;
    private static boolean projectExists;

    @BeforeAll
    static void setUp() {
        service = new DiffExtractService();
        Path projectPath = Paths.get(TEST_PROJECT_PATH);
        projectExists = projectPath.toFile().exists() && projectPath.toFile().isDirectory();
    }

    @Test
    @DisplayName("List branches from real test project")
    void listBranches_realProject() {
        assumeTrue(projectExists, "测试夹具不存在：" + TEST_PROJECT_PATH);

        List<String> branches = service.listBranches(TEST_PROJECT_PATH);

        assertThat(branches).isNotEmpty();
        assertThat(branches).contains("master");
    }

    @Test
    @DisplayName("Different feature branches produce different diffs against master")
    void differentBranches_differentDiffs() {
        assumeTrue(projectExists, "测试夹具不存在：" + TEST_PROJECT_PATH);

        List<String> branches = service.listBranches(TEST_PROJECT_PATH);
        assumeTrue(branches.contains("feature-a") && branches.contains("feature-b"),
                "feature-a / feature-b 分支不存在");

        // Extract diff for feature-a vs master
        DiffResult resultA = service.extractDiff(TEST_PROJECT_PATH, "feature-a", "master");

        // Extract diff for feature-b vs master
        DiffResult resultB = service.extractDiff(TEST_PROJECT_PATH, "feature-b", "master");

        List<String> filesA = resultA.getFiles().stream()
                .map(DiffResult.FileDiff::getFilePath).toList();
        List<String> filesB = resultB.getFiles().stream()
                .map(DiffResult.FileDiff::getFilePath).toList();

        // feature-a should have changed UserController.java
        assertThat(filesA).contains("src/main/java/com/example/controller/UserController.java");

        // feature-b should have changed UserService.java
        assertThat(filesB).contains("src/main/java/com/example/service/UserService.java");

        // The file lists should NOT be identical
        assertThat(filesA).isNotEqualTo(filesB);
    }

    @Test
    @DisplayName("Same branch pair returns consistent result")
    void sameBranchPair_consistentResult() {
        assumeTrue(projectExists, "测试夹具不存在：" + TEST_PROJECT_PATH);
        assumeTrue(service.listBranches(TEST_PROJECT_PATH).contains("feature-a"), "feature-a 分支不存在");

        // Call extractDiff twice with same parameters
        DiffResult result1 = service.extractDiff(TEST_PROJECT_PATH, "feature-a", "master");
        DiffResult result2 = service.extractDiff(TEST_PROJECT_PATH, "feature-a", "master");

        // Should return identical results
        assertThat(result1.getTotalFiles()).isEqualTo(result2.getTotalFiles());
        assertThat(result1.getTotalAdditions()).isEqualTo(result2.getTotalAdditions());
    }
}
