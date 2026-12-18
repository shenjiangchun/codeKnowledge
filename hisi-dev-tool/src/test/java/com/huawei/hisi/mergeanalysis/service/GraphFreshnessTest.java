package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.neo4j.model.GenerationCheckpointNode;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.ram.kg.SourceFreshness;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner;
import com.huawei.hisi.ram.kg.GraphFreshness;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 图谱新鲜度的薄包装（F11）：读代码当前提交（普通仓库、linked worktree、不是仓库）、读图库记的构建提交、
 * 组装出的那句话和项目现状一个口径。
 */
@DisplayName("合入分析 / 架构诊断：图谱新鲜度")
class GraphFreshnessTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("普通仓库：读得到当前提交（缩写 8 位）和分支")
    void readsHeadOfPlainRepository() throws Exception {
        try (GitFixture repo = GitFixture.init(tempDir)) {
            var commit = repo.write("a.txt", "1").commit("base");

            ProjectFactsScanner.GitHead head = GraphFreshness.codeHead(repo.path());

            assertThat(head.known()).isTrue();
            assertThat(head.commit()).hasSize(8).isEqualTo(commit.getId().abbreviate(8).name());
            assertThat(head.branch()).isEqualTo("master");
            assertThat(head.commitTime()).isNotNull();
        }
    }

    @Test
    @DisplayName("linked worktree：.git 是个文件、分支在主仓库里，也读得到它自己的提交")
    void readsHeadOfLinkedWorktree() throws Exception {
        try (GitFixture repo = GitFixture.init(tempDir)) {
            repo.write("a.txt", "1").commit("base");
            repo.branch("master", "topic");
            var topic = repo.write("b.txt", "2").commit("topic work");
            var masterHead = repo.checkout("master").write("c.txt", "3").commit("master work");
            Path worktree = repo.linkedWorktree("wt-topic", "topic");

            ProjectFactsScanner.GitHead head = GraphFreshness.codeHead(worktree.toString());

            assertThat(head.known()).isTrue();
            assertThat(head.commit()).isEqualTo(topic.getId().abbreviate(8).name());
            assertThat(head.branch()).isEqualTo("topic");
            // 主仓库自己的 HEAD 还是 master，两者不能混
            ProjectFactsScanner.GitHead main = GraphFreshness.codeHead(repo.path());
            assertThat(main.branch()).isEqualTo("master");
            assertThat(main.commit()).isEqualTo(masterHead.getId().abbreviate(8).name());
        }
    }

    @Test
    @DisplayName("不是 git 仓库、路径不存在：各项为 null，不抛")
    void unknownWhenNotARepository() throws Exception {
        Path plain = tempDir.resolve("plain");
        Files.createDirectories(plain);

        assertThat(GraphFreshness.codeHead(plain.toString()).known()).isFalse();
        assertThat(GraphFreshness.codeHead(tempDir.resolve("missing").toString()).known()).isFalse();
        assertThat(GraphFreshness.codeHead(null).known()).isFalse();
        assertThat(GraphFreshness.codeHead(" ").known()).isFalse();
    }

    @Test
    @DisplayName("没有提交的空仓库：读不到提交号")
    void unknownWhenNoCommits() throws Exception {
        try (GitFixture repo = GitFixture.init(tempDir)) {
            assertThat(GraphFreshness.codeHead(repo.path()).known()).isFalse();
        }
    }

    @Test
    @DisplayName("图库记了构建提交、和代码不一致：那句话写明两边各是哪个提交、图谱落后")
    void summaryComparesGraphCommitWithCodeCommit() throws Exception {
        try (GitFixture repo = GitFixture.init(tempDir)) {
            repo.write("a.txt", "1").commit("base");
            repo.branch("master", "feature").write("b.txt", "2").commit("feature");
            GenerationCheckpointNode checkpoint = new GenerationCheckpointNode();
            checkpoint.setLastCommit("deadbeef");
            checkpoint.setLastBranch("master");
            checkpoint.setGeneratedAt(Instant.parse("2026-12-10T08:00:00Z"));
            @SuppressWarnings("unchecked")
            ObjectProvider<Neo4jGenerationCheckpointRepository> provider = mock(ObjectProvider.class);
            Neo4jGenerationCheckpointRepository repository = mock(Neo4jGenerationCheckpointRepository.class);
            when(provider.getIfAvailable()).thenReturn(repository);
            when(repository.findByProjectPath(org.mockito.ArgumentMatchers.anyString()))
                    .thenReturn(Optional.of(checkpoint));

            GraphFreshness freshness = new GraphFreshness(provider);
            SourceFreshness.Result check = SourceFreshness.check(tempDir, List.of("no.such.Thing"));
            ProjectFactsScanner.Freshness f = freshness.freshness(repo.path(), true, check.missingCount(), check.missing());

            assertThat(f.graphMatchesCode()).isFalse();
            assertThat(f.summary())
                    .startsWith("图谱构建于 ")
                    .contains("对应提交 deadbeef（master）")
                    .contains("图谱落后于代码")
                    .contains("图谱里有 1 个类在源码里已经不存在，已过滤");
            Map<String, Object> asMap = GraphFreshness.toMap(f);
            assertThat(asMap).containsKeys("summary", "graph_commit", "graph_branch", "graph_generated_at",
                    "code_commit", "code_commit_time", "stale_classes", "stale_examples", "source_scan_applicable");
            assertThat(asMap.get("graph_commit")).isEqualTo("deadbeef");
        }
    }

    @Test
    @DisplayName("图库没有记录：如实写「图谱没有记录构建时间与对应的提交」；代码当前提交读不到时也是 null")
    void summaryWhenGraphHasNoCheckpoint() {
        @SuppressWarnings("unchecked")
        ObjectProvider<Neo4jGenerationCheckpointRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);

        ProjectFactsScanner.Freshness f = new GraphFreshness(provider).freshness(tempDir.resolve("nope").toString(), false, 0, List.of());

        // 那句话的措辞来自 BE-1 的 Freshness.summary()：图库没有记录时它不提代码当前提交
        assertThat(f.summary())
                .doesNotContain("图谱构建于")
                .contains("图谱没有记录构建时间与对应的提交")
                .contains("源码扫描不适用");
        assertThat(f.graphMatchesCode()).isFalse();
        assertThat(GraphFreshness.toMap(f)).containsEntry("code_commit", null).containsEntry("graph_commit", null);
    }

    @Test
    @DisplayName("图库读不出来（没连上）：不抛，按没有记录处理")
    void graphCheckpointFailureIsTolerated() {
        @SuppressWarnings("unchecked")
        ObjectProvider<Neo4jGenerationCheckpointRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenThrow(new IllegalStateException("neo4j down"));

        assertThat(new GraphFreshness(provider).graphCheckpoint("/x/y")).isNull();
        assertThat(GraphFreshness.unknown(true).summary()).contains("图谱没有记录构建时间与对应的提交");
    }
}
