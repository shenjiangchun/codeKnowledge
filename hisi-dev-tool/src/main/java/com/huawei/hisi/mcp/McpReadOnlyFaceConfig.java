package com.huawei.hisi.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.WebMvcStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerProperties;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code /mcp} 的内网只读面（v6.0 team-platform 2.2，design §4.3）。
 *
 * <p>MCP 服务的工具表在启动时就定死，没有「按请求过滤」的口子，所以只读面是同一进程里的第二个 MCP 服务：
 * 挂在内部端点 {@link #READ_ONLY_ENDPOINT} 上，只装白名单里的工具。对外仍然只有 {@code /mcp} 一个地址，
 * 由 {@code McpEndpointFilter} 按来源把内网请求转发过来；回环请求照常走全量面，行为不变。</p>
 *
 * <p>只在全量面用 streamable HTTP 时创建（与自动配置启用 {@code /mcp} 的条件一致）；换成 SSE 协议时没有 /mcp，
 * 也就不需要只读面。</p>
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "spring.ai.mcp.server.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(name = "spring.ai.mcp.server.protocol", havingValue = "STREAMABLE")
public class McpReadOnlyFaceConfig {

    /** 只读面的内部端点：只经 McpEndpointFilter 转发到达（回环直连也只拿到只读面）。 */
    public static final String READ_ONLY_ENDPOINT = "/mcp-readonly";

    /** 动作工具一律不上只读面，配置里写了也会被剔除。 */
    static final String NEVER_EXPOSED_PREFIX = "act_";

    /** 已知的写效果工具：起停 APM 会话、代发 HTTP 请求、发起日志分析（调模型）、拆子代理（起子进程）、操作浏览器、提交计划（写计划账）。 */
    static final Set<String> NEVER_EXPOSED = Set.of(
            "apm_start_session", "apm_stop_session", "apm_execute_request", "log_analyze",
            "subagent_launch", "subagent_send", "subagent_output", "subagent_stop",
            "browser_open", "browser_snapshot", "browser_click", "browser_type", "browser_screenshot",
            "browser_close", "browser_wait_for_user",
            "plan_submit", "plan_update_steps", "plan_update_goal",
            "ssh_exec", "ssh_read", "ssh_write");

    /**
     * 只读面的 MCP 服务。不把 {@link McpSyncServer} / 传输器本身暴露成 bean：自动配置按类型判「已存在」，
     * 那样会把全量面的服务顶掉。
     */
    public static final class ReadOnlyFace {

        private final McpSyncServer server;
        private final RouterFunction<ServerResponse> router;
        private final List<String> toolNames;

        ReadOnlyFace(McpSyncServer server, RouterFunction<ServerResponse> router, List<String> toolNames) {
            this.server = server;
            this.router = router;
            this.toolNames = toolNames;
        }

        public List<String> getToolNames() {
            return toolNames;
        }

        /** 只读服务端当前登记的工具数（与 toolNames 一致）。 */
        int toolCount() {
            return server.listTools().size();
        }

        public String getServerName() {
            return server.getServerInfo().name();
        }

        @PreDestroy
        void shutdown() {
            server.closeGracefully();
        }
    }

    @Bean("mcpReadOnlyFace")
    public ReadOnlyFace mcpReadOnlyFace(ObjectMapper objectMapper,
                                        ObjectProvider<List<McpServerFeatures.SyncToolSpecification>> toolLists,
                                        McpFaceProperties faceProperties,
                                        McpServerProperties serverProperties,
                                        McpServerStreamableHttpProperties httpProperties) {
        // 与自动配置给全量面收集工具的方式一致：每个带 @McpTool 的 bean 贡献一组，这里摊平成一份
        List<McpServerFeatures.SyncToolSpecification> all = toolLists.stream().flatMap(List::stream).toList();
        List<McpServerFeatures.SyncToolSpecification> tools =
                selectReadOnlyTools(all, faceProperties.getReadOnlyTools());

        WebMvcStreamableServerTransportProvider transport = WebMvcStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .mcpEndpoint(READ_ONLY_ENDPOINT)
                .keepAliveInterval(httpProperties.getKeepAliveInterval())
                .disallowDelete(httpProperties.isDisallowDelete())
                .build();
        McpSyncServer server = McpServer.sync(transport)
                .serverInfo(serverProperties.getName() + "-readonly", serverProperties.getVersion())
                .capabilities(McpSchema.ServerCapabilities.builder().tools(true).build())
                .tools(tools)
                // Servlet 传输下工具在请求线程里同步执行，不能被框架的执行队列截断（与自动配置的全量面一致）
                .immediateExecution(true)
                .build();
        List<String> names = tools.stream().map(t -> t.tool().name()).toList();
        log.info("[McpFace] 内网只读面就绪: endpoint={} tools={}（全量面 {} 个）", READ_ONLY_ENDPOINT, names.size(), all.size());
        return new ReadOnlyFace(server, transport.getRouterFunction(), names);
    }

    @Bean("mcpReadOnlyFaceRouter")
    public RouterFunction<ServerResponse> mcpReadOnlyFaceRouter(ReadOnlyFace face) {
        return face.router;
    }

    /**
     * 从全量工具里挑出只读面的工具：只保留配置点名、且不是写效果的；配置了但不存在的名字告警（拼错不会被静默吞掉）。
     */
    static List<McpServerFeatures.SyncToolSpecification> selectReadOnlyTools(
            List<McpServerFeatures.SyncToolSpecification> all, List<String> allowed) {
        List<String> allow = allowed == null ? List.of() : allowed;
        Set<String> existing = new LinkedHashSet<>();
        for (McpServerFeatures.SyncToolSpecification spec : all) {
            existing.add(spec.tool().name());
        }
        for (String name : allow) {
            if (!existing.contains(name)) {
                log.warn("[McpFace] hisi.mcp.read-only-tools 里的 {} 不是已注册的 MCP 工具，忽略", name);
            } else if (isNeverExposed(name)) {
                log.warn("[McpFace] {} 是写效果工具，不允许上只读面，已剔除", name);
            }
        }
        return all.stream()
                .filter(spec -> isReadOnlyTool(spec.tool().name(), allow))
                .toList();
    }

    static boolean isReadOnlyTool(String name, List<String> allowed) {
        return allowed.contains(name) && !isNeverExposed(name);
    }

    static boolean isNeverExposed(String name) {
        return name.startsWith(NEVER_EXPOSED_PREFIX) || NEVER_EXPOSED.contains(name);
    }
}
