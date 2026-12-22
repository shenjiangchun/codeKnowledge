package com.huawei.hisi.ram.chat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ChatContextBuilderTest {

    // buildSystemPrompt does not touch the repository or ObjectMapper fields, so nulls are safe here.
    private final ChatContextBuilder builder = new ChatContextBuilder(null, null);

    @Test
    @DisplayName("system prompt no longer instructs JSON schema output")
    void systemPrompt_noJsonSchema() {
        String prompt = builder.buildSystemPrompt(List.of());

        assertThat(prompt)
            .doesNotContain("JSON 对象")
            .doesNotContain("{answer")
            .doesNotContain("key_findings");
    }

    @Test
    @DisplayName("system prompt instructs markdown output")
    void systemPrompt_hasMarkdownInstruction() {
        String prompt = builder.buildSystemPrompt(List.of());

        assertThat(prompt).containsIgnoringCase("markdown");
    }

    @Test
    @DisplayName("P8：清单里有 MCP 工具时才提示经 codemode 调用；无 MCP 工具时不出现 mcp__ 字样")
    void mcpToolsGetCodemodeHintOnlyWhenBound() {
        String withMcp = builder.buildSystemPrompt(List.of(), Set.of("read", "mcp__hisi_mcp_inproc__kg_entry_points"));
        assertThat(withMcp).contains("codemode").contains("mcp__");

        String withoutMcp = builder.buildSystemPrompt(List.of(), Set.of("read", "grep"));
        assertThat(withoutMcp).doesNotContain("mcp__");
    }
}
