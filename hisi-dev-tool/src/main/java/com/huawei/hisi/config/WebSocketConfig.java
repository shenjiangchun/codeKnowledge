package com.huawei.hisi.config;

import com.huawei.hisi.apm.handler.ApmWebSocketHandler;
import com.huawei.hisi.loganalysis.websocket.LogAnalysisWebSocketHandler;
import com.huawei.hisi.loganalysis.websocket.LogFollowupWebSocketHandler;
import com.huawei.hisi.ram.chat.RamChatWebSocketHandler;

import com.huawei.hisi.websocket.UnifiedWebSocketHandler;
import com.huawei.hisi.websocket.team.TeamWebSocketHandler;
import com.huawei.hisi.websocket.team.TeamWsHandshakeInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;

/**
 * WebSocket 配置类
 * 用于终端实时通信和 Agent 诊断事件推送
 *
 * 安全说明：
 * - 使用配置化的 allowedOrigins，不使用 "*" 通配符
 * - 与 CorsConfig 保持一致的配置源
 * - v6.0 T1.4：全部端点经 {@link JwtHandshakeInterceptor} 握手鉴权
 *   （?token= 缺失或无效一律拒连）
 */
@Slf4j
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final ApmWebSocketHandler apmWebSocketHandler;
    private final RamChatWebSocketHandler ramChatWebSocketHandler;
    private final LogAnalysisWebSocketHandler logAnalysisWebSocketHandler;
    private final LogFollowupWebSocketHandler logFollowupWebSocketHandler;
    private final UnifiedWebSocketHandler unifiedWebSocketHandler;
    private final TeamWebSocketHandler teamWebSocketHandler;
    private final TeamWsHandshakeInterceptor teamWsHandshakeInterceptor;
    private final JwtTokenProvider tokenProvider;

    // 默认允许的源（开发环境）- 与 CorsConfig 保持一致
    private static final String DEFAULT_ALLOWED_ORIGINS =
            "http://localhost:5173,http://localhost:5174,http://localhost:5175,http://localhost:3000";

    @Value("${cors.allowed-origins:" + DEFAULT_ALLOWED_ORIGINS + "}")
    private String allowedOriginsConfig;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // 解析允许的源列表
        String[] allowedOrigins = parseAllowedOrigins();

        // 注册 APM WebSocket 处理器
        registry.addHandler(apmWebSocketHandler, "/ws/apm")
                .setAllowedOrigins(allowedOrigins)
                .addInterceptors(new JwtHandshakeInterceptor(tokenProvider));

        // 注册 RAM Chat WebSocket 处理器
        // 同时支持 query-based (/ws/ram-chat?sessionId=xxx) 和 path-based (/ws/ram-chat/{sid})
        registry.addHandler(ramChatWebSocketHandler, "/ws/ram-chat", "/ws/ram-chat/*")
                .setAllowedOrigins(allowedOrigins)
                .addInterceptors(new JwtHandshakeInterceptor(tokenProvider));

        // 注册日志分析节点进度 WebSocket 处理器
        registry.addHandler(logAnalysisWebSocketHandler, "/ws/log-analysis")
                .setAllowedOrigins(allowedOrigins)
                .addInterceptors(new JwtHandshakeInterceptor(tokenProvider));

        // 注册日志分析追问 WebSocket 处理器
        registry.addHandler(logFollowupWebSocketHandler, "/ws/log-followup")
                .setAllowedOrigins(allowedOrigins)
                .addInterceptors(new JwtHandshakeInterceptor(tokenProvider));

        // 注册统一 Agent WebSocket 网关（频道化路由，保留旧端点兼容）
        registry.addHandler(unifiedWebSocketHandler, "/ws/agent")
                .setAllowedOrigins(allowedOrigins)
                .addInterceptors(new JwtHandshakeInterceptor(tokenProvider));

        // v7.0 M1.11：统一团队 WS 频道（主题订阅 + 一次性票据握手）
        registry.addHandler(teamWebSocketHandler, "/ws/team")
                .setAllowedOrigins(allowedOrigins)
                .addInterceptors(teamWsHandshakeInterceptor);

        log.info("WebSocket handlers registered with allowed origins: {}", Arrays.toString(allowedOrigins));
    }

    /**
     * 解析允许的源配置
     * 与 CorsConfig 保持一致的解析逻辑
     */
    private String[] parseAllowedOrigins() {
        String originsConfig = (allowedOriginsConfig != null && !allowedOriginsConfig.isEmpty())
                ? allowedOriginsConfig
                : DEFAULT_ALLOWED_ORIGINS;

        return Arrays.stream(originsConfig.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
    }
}