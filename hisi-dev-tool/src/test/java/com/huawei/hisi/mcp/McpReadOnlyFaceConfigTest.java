package com.huawei.hisi.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerProperties;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v6.0 2.2：内网只读面只装白名单里的只读工具，写效果工具配了也上不去。 */
class McpReadOnlyFaceConfigTest {

    private static final List<String> ALL_NAMES = List.of(
            "kg_status", "hybrid_search", "log_query", "log_analyze", "act_start_analysis", "act_confirm_node",
            "apm_start_session", "apm_stop_session", "apm_execute_request", "apm_list_traces");

    private static SyncToolSpecification spec(String name) {
        McpSchema.Tool tool = McpSchema.Tool.builder().name(name).description(name)
                .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), null, null, null))
                .build();
        return new SyncToolSpecification(tool, (exchange, arguments) -> McpSchema.CallToolResult.builder().build());
    }

    private static List<SyncToolSpecification> allTools() {
        return ALL_NAMES.stream().map(McpReadOnlyFaceConfigTest::spec).toList();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<List<SyncToolSpecification>> providerOf(List<SyncToolSpecification> all) {
        ObjectProvider<List<SyncToolSpecification>> provider = mock(ObjectProvider.class);
        when(provider.stream()).thenReturn(Stream.of(List.of(all.get(0)), all.subList(1, all.size())));
        return provider;
    }

    @Test
    void onlyAllowedReadOnlyToolsAreSelected() {
        List<SyncToolSpecification> selected = McpReadOnlyFaceConfig.selectReadOnlyTools(allTools(),
                List.of("kg_status", "log_query", "apm_start_session", "act_start_analysis", "no_such_tool"));

        assertEquals(List.of("kg_status", "log_query"), selected.stream().map(s -> s.tool().name()).toList());
    }

    @Test
    void emptyAllowlistExposesNothing() {
        assertTrue(McpReadOnlyFaceConfig.selectReadOnlyTools(allTools(), List.of()).isEmpty());
        assertTrue(McpReadOnlyFaceConfig.selectReadOnlyTools(allTools(), null).isEmpty());
    }

    @Test
    void writeEffectToolsAreNeverExposedWhateverTheConfigSays() {
        for (String name : List.of("act_start_analysis", "act_confirm_node", "act_anything_new", "apm_start_session",
                "apm_stop_session", "apm_execute_request", "log_analyze")) {
            assertTrue(McpReadOnlyFaceConfig.isNeverExposed(name), name);
            assertFalse(McpReadOnlyFaceConfig.isReadOnlyTool(name, List.of(name)), name);
        }
        for (String name : List.of("kg_status", "hybrid_search", "log_query", "apm_list_traces", "log_report_status")) {
            assertFalse(McpReadOnlyFaceConfig.isNeverExposed(name), name);
        }
        assertFalse(McpReadOnlyFaceConfig.isReadOnlyTool("kg_status", List.of()), "没点名的工具不上只读面");
    }

    @Test
    void readOnlyFaceBuildsASecondServerHoldingOnlyTheAllowedTools() {
        McpFaceProperties faceProperties = new McpFaceProperties();
        faceProperties.setReadOnlyTools(List.of("kg_status", "hybrid_search", "log_analyze", "act_confirm_node", "typo_tool"));
        McpServerProperties serverProperties = new McpServerProperties();
        serverProperties.setName("hisi-mcp-inproc");
        serverProperties.setVersion("1.0.0");

        McpReadOnlyFaceConfig.ReadOnlyFace face = new McpReadOnlyFaceConfig().mcpReadOnlyFace(
                new ObjectMapper(), providerOf(allTools()), faceProperties, serverProperties,
                new McpServerStreamableHttpProperties());
        try {
            assertEquals(List.of("kg_status", "hybrid_search"), face.getToolNames());
            assertEquals(2, face.toolCount(), "只读服务端里确实只有这两个工具");
            assertEquals("hisi-mcp-inproc-readonly", face.getServerName());
            assertFalse(face.getToolNames().stream().anyMatch(McpReadOnlyFaceConfig::isNeverExposed));
        } finally {
            face.shutdown();
        }
    }

    @Test
    void defaultAllowlistInPropertiesIsEmptyUntilConfigured() {
        McpFaceProperties properties = new McpFaceProperties();

        assertTrue(properties.getReadOnlyTools().isEmpty());
        assertEquals(List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"), properties.getIntranetCidrs());
        assertEquals(List.of("127.0.0.0/8", "::1"), properties.getTrustProxies());
    }
}
