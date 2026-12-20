package com.huawei.hisi.archdiagnosis.domain;

import com.huawei.hisi.knowledgegraph.aggregation.llm.DeepseekJsonClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 垂直领域命名单测：缓存命中跳过 LLM；LLM 成功命名并写缓存；LLM 失败回退领域词原文。
 */
@ExtendWith(MockitoExtension.class)
class VerticalDomainNamerTest {

    @Mock
    private DeepseekJsonClient deepseekJsonClient;

    @Mock
    private JdbcTemplate jdbcTemplate;

    private VerticalDomainNamer namer;

    @BeforeEach
    void setUp() {
        namer = new VerticalDomainNamer(deepseekJsonClient, jdbcTemplate);
    }

    private static VerticalDomain domain(String word, String... roles) {
        List<ClassRoleRecord> members = List.of(
            new ClassRoleRecord(word + "Controller", "CONTROLLER"));
        return new VerticalDomain(word, members, Set.of(roles), true);
    }

    @Test
    @DisplayName("LLM 失败（返回 null）回退领域词原文")
    void llmFailureFallsBackToDomainWord() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any()))
            .thenReturn(List.of()); // 缓存未命中
        when(deepseekJsonClient.chatJson(any(), any(), any())).thenReturn(null);

        List<VerticalDomain> result = namer.nameDomains(List.of(domain("Order", "CONTROLLER", "SERVICE")));

        assertThat(result).hasSize(1);
        assertThat(result.get(0).name()).isEqualTo("Order");
    }

    @Test
    @DisplayName("LLM 成功命名并写缓存")
    void llmSuccessAppliesNameAndStoresToCache() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any()))
            .thenReturn(List.of()); // 缓存未命中
        VerticalDomainNamer.DomainNameGrouping grouping = new VerticalDomainNamer.DomainNameGrouping(
            List.of(new VerticalDomainNamer.DomainNameItem("Order", "订单域")));
        when(deepseekJsonClient.chatJson(any(), any(), any())).thenReturn(grouping);

        List<VerticalDomain> result = namer.nameDomains(List.of(domain("Order", "CONTROLLER", "SERVICE")));

        assertThat(result.get(0).name()).isEqualTo("订单域");
        verify(jdbcTemplate).update(contains("INSERT OR REPLACE"), eq("Order"), eq("订单域"));
    }

    @Test
    @DisplayName("缓存命中直接复用，跳过 LLM")
    void cacheHitSkipsLlm() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any()))
            .thenReturn(List.of("订单域")); // 缓存命中

        List<VerticalDomain> result = namer.nameDomains(List.of(domain("Order", "CONTROLLER", "SERVICE")));

        assertThat(result.get(0).name()).isEqualTo("订单域");
        verify(deepseekJsonClient, never()).chatJson(any(), any(), any());
    }

    @Test
    @DisplayName("清空缓存执行 DELETE")
    void clearCacheDeletesAll() {
        namer.clearCache();

        verify(jdbcTemplate).update(eq("DELETE FROM vertical_domain_name"));
    }

    @Test
    @DisplayName("最终轮 #20：带项目背景命名——提示词里有项目说明和成员类，缓存键按项目分开，别的项目命过名也不复用")
    void namingCarriesTheProjectBackgroundAndIsCachedPerProject() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any())).thenReturn(List.of());
        VerticalDomainNamer.DomainNameGrouping grouping = new VerticalDomainNamer.DomainNameGrouping(
                List.of(new VerticalDomainNamer.DomainNameItem("Room", "会议室域")));
        when(deepseekJsonClient.chatJson(any(), any(), any())).thenReturn(grouping);
        VerticalDomainNamer.ProjectContext context = new VerticalDomainNamer.ProjectContext(
                "C:/p6-project", "项目目录名: p6-project\n项目说明（README 开头）: 会议室预订系统");

        List<VerticalDomain> result = namer.nameDomains(List.of(domain("Room", "SERVICE")), context);

        assertThat(result.get(0).name()).isEqualTo("会议室域");
        org.mockito.ArgumentCaptor<String> cacheKey = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> system = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(deepseekJsonClient).chatJson(system.capture(), prompt.capture(), any());
        // 提示词：项目背景在前，领域词带上成员类，规则要求以项目背景判断词义
        assertThat(prompt.getValue())
                .startsWith("项目背景（判断词义以此为准）：\n项目目录名: p6-project")
                .contains("会议室预订系统")
                .contains("- 领域词: Room（分层角色: SERVICE；成员类: RoomController）");
        assertThat(system.getValue()).contains("在酒店系统里是");
        // 缓存：读、写都用「项目路径|领域词」
        verify(jdbcTemplate).query(cacheKey.capture(), any(RowMapper.class), eq("C:/p6-project|Room"));
        verify(jdbcTemplate).update(contains("INSERT OR REPLACE"), eq("C:/p6-project|Room"), eq("会议室域"));
    }

    @Test
    @DisplayName("没有项目背景时缓存键还是领域词本身（老缓存照样能用）")
    void withoutAProjectTheCacheKeyIsTheBareWord() {
        assertThat(VerticalDomainNamer.cacheKey(null, "Order")).isEqualTo("Order");
        assertThat(VerticalDomainNamer.cacheKey("", "Order")).isEqualTo("Order");
        assertThat(VerticalDomainNamer.cacheKey("C:/p6-project", "Order")).isEqualTo("C:/p6-project|Order");
    }

    @Test
    @DisplayName("项目背景：目录名 + README 开头（去掉 markdown 符号、限长）；没有 README、路径不存在时只有目录名")
    void projectBackgroundComesFromTheReadmeHead(@org.junit.jupiter.api.io.TempDir java.nio.file.Path repo)
            throws Exception {
        java.nio.file.Files.writeString(repo.resolve("README.md"), """
                # meeting-room-booking

                ![build](https://example.invalid/build.svg)

                一个 **会议室预订** 系统：`Room` 是会议室，支持 `Booking` 预订与取消。

                ## 接口
                - `POST /api/bookings` 创建预订
                """);

        VerticalDomainNamer.ProjectContext context = VerticalDomainNamer.ProjectContext.of(List.of(repo.toString()));

        assertThat(context.scope()).isEqualTo(repo.toString());
        assertThat(context.background())
                .startsWith("项目目录名: " + repo.getFileName())
                .contains("项目说明（README 开头）: meeting-room-booking 一个 会议室预订 系统：Room 是会议室")
                .contains("接口 - POST /api/bookings 创建预订")
                .doesNotContain("![build]", "build.svg", "<", "#");

        // 没有 README 的目录
        java.nio.file.Path plain = java.nio.file.Files.createDirectory(repo.resolve("plain"));
        VerticalDomainNamer.ProjectContext bare = VerticalDomainNamer.ProjectContext.of(List.of(plain.toString()));
        assertThat(bare.background()).isEqualTo("项目目录名: plain");

        // README 很长：只取开头一段
        String longText = "词".repeat(VerticalDomainNamer.ProjectContext.README_MAX_CHARS + 200);
        assertThat(VerticalDomainNamer.ProjectContext.excerptOf(longText))
                .hasSize(VerticalDomainNamer.ProjectContext.README_MAX_CHARS + 1)
                .endsWith("…");

        assertThat(VerticalDomainNamer.ProjectContext.of(List.of()).background()).isEmpty();
    }
}
