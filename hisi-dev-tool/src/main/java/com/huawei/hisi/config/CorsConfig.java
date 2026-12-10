package com.huawei.hisi.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

/**
 * CORS 跨域配置 + 角色拦截器注册
 */
@Configuration
@RequiredArgsConstructor
public class CorsConfig implements WebMvcConfigurer {

    private final AdminOnlyInterceptor adminOnlyInterceptor;

    // 默认允许所有来源（内网环境）
    private static final String DEFAULT_ALLOWED_ORIGINS = "*";

    @Value("${cors.allowed-origins:" + DEFAULT_ALLOWED_ORIGINS + "}")
    private String allowedOriginsConfig;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // v6.0 T1.4：/api/search、/api/vector-search、/api/ram 收进权限闸——
        // 页面读登录可见、写操作 ADMIN（拦截器统一裁决），不再整体排除。
        registry.addInterceptor(adminOnlyInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns("/api/auth/**",
                        // 进程内 MCP 端点：来源三态（回环=全量、内网=只读、其余拒绝）与令牌绑定见 McpEndpointFilter；
                        // /mcp-readonly 是内网只读面的内部端点，由该过滤器转发到达
                        "/mcp",
                        "/mcp-readonly",
                        // pi 模型出口代理：只供本机 pi 进程调用（回环 + 代理令牌校验见 LlmProxyController）
                        "/api/llm-proxy/**",
                        // OTLP trace 上报：被测目标进程是另一个 JVM，带不了用户 JWT；回环限制见 OtlpLoopbackFilter
                        "/v1/traces",
                        // v7.0 M2.1 运行时协议：自带运行时/任务令牌鉴权（protocol-version 头），不走用户 JWT
                        "/api/v1/runtime/**");
    }

    @Bean
    public CorsFilter corsFilter() {
        CorsConfiguration config = new CorsConfiguration();

        // 从环境变量读取允许的源，支持逗号分隔的多个源
        // 使用 null 检查确保在非Spring环境下也能工作
        String originsConfig = (allowedOriginsConfig != null && !allowedOriginsConfig.isEmpty())
                ? allowedOriginsConfig
                : DEFAULT_ALLOWED_ORIGINS;

        String[] origins = Arrays.stream(originsConfig.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);

        // 使用允许的源模式而不是精确匹配，支持内网访问
        for (String origin : origins) {
            config.addAllowedOriginPattern(origin);
        }

        // 允许所有请求头
        config.addAllowedHeader("*");

        // 允许所有 HTTP 方法
        config.addAllowedMethod("*");

        // 允许携带凭证（Cookie、Authorization 等）
        config.setAllowCredentials(true);

        // 预检请求缓存时间（秒）
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);

        return new CorsFilter(source);
    }
}