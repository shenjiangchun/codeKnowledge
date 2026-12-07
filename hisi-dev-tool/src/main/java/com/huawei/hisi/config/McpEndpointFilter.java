package com.huawei.hisi.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mcp.McpFaceProperties;
import com.huawei.hisi.mcp.McpReadOnlyFaceConfig;
import com.huawei.hisi.mcp.McpRequestContext;
import com.huawei.hisi.mcp.McpSourceClassifier;
import com.huawei.hisi.mcp.McpSourceClassifier.Face;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 进程内 MCP 端点（/mcp，streamable HTTP）的门卫（v6.0 team-platform 2.2 起为三态，来源判定见 {@link McpSourceClassifier}）：
 * <ul>
 *   <li><b>回环来源 → 全量面</b>：行为与改造前一致——照常按 MCP 会话 ID 记下用户令牌（见 {@link McpRequestContext}），
 *       写工具据此以用户身份调接口；</li>
 *   <li><b>内网来源 → 只读面</b>：不验令牌，转发到内部端点 {@link McpReadOnlyFaceConfig#READ_ONLY_ENDPOINT}
 *       （那里只有白名单工具），每条请求写一行审计日志（来源地址、时间、方法、工具名）；</li>
 *   <li><b>其余来源 → 拒绝</b>（403）。</li>
 * </ul>
 *
 * <p>直接访问内部只读端点同样按来源裁决：内网照常只读，回环拿到的也是只读面，其余拒绝。</p>
 *
 * <p>判「是不是 MCP 端点」用的是路由解析后的路径（{@link RoutePaths#of}），不是请求行里的原样 URI：
 * {@code /mcp;x=1}、{@code /m%63p} 照样会路由到 {@code /mcp}，必须同样过闸。</p>
 */
@Slf4j
@Component
public class McpEndpointFilter extends OncePerRequestFilter {

    /** 带用户令牌的请求所用的请求头名（与安装器写进 act 配置目录 mcp.json 的请求头一致）。 */
    public static final String TOKEN_HEADER = "X-Scope-Token";

    /** 全量面端点。 */
    public static final String FULL_ENDPOINT = "/mcp";

    static final String FORWARDED_FOR_HEADER = "X-Forwarded-For";
    /** 超过这个体积的请求体不缓存也不审计解析（正常 MCP 请求远小于此），原样放行。 */
    static final long MAX_AUDIT_BODY_BYTES = 1024 * 1024;

    private final McpRequestContext requestContext;
    private final McpSourceClassifier classifier;
    private final ObjectMapper objectMapper;

    @Autowired
    public McpEndpointFilter(McpRequestContext requestContext,
                             ObjectProvider<McpFaceProperties> faceProperties,
                             ObjectMapper objectMapper) {
        // 配置 bean 可选：@WebMvcTest 切片会把本过滤器装进上下文，但不会带 McpFaceProperties，此时用默认值
        this(requestContext, classifierOf(faceProperties.getIfAvailable(McpFaceProperties::new)), objectMapper);
    }

    private static McpSourceClassifier classifierOf(McpFaceProperties faceProperties) {
        return new McpSourceClassifier(faceProperties.getIntranetCidrs(), faceProperties.getTrustProxies());
    }

    McpEndpointFilter(McpRequestContext requestContext, McpSourceClassifier classifier, ObjectMapper objectMapper) {
        this.requestContext = requestContext;
        this.classifier = classifier;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        String path = RoutePaths.of(request);
        boolean fullFace = FULL_ENDPOINT.equals(path);
        if (!fullFace && !McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT.equals(path)) {
            chain.doFilter(request, response);
            return;
        }

        McpSourceClassifier.Verdict verdict =
                classifier.classify(request.getRemoteAddr(), request.getHeader(FORWARDED_FOR_HEADER));
        switch (verdict.face()) {
            case FULL -> {
                if (fullFace) {
                    requestContext.bind(request.getHeader("Mcp-Session-Id"), request.getHeader(TOKEN_HEADER));
                }
                chain.doFilter(request, response);
            }
            case READ_ONLY -> {
                // 内网面的请求体要读一遍做审计，读完还得让只读服务端再读一遍，所以先缓存
                HttpServletRequest cached = "POST".equals(request.getMethod())
                        ? CachedBodyRequest.wrap(request) : null;
                HttpServletRequest effective = cached != null ? cached : request;
                auditIntranet(verdict.clientAddress(), effective);
                if (fullFace) {
                    request.getRequestDispatcher(McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT)
                            .forward(effective, response);
                } else {
                    chain.doFilter(effective, response);
                }
            }
            case REJECTED -> {
                log.warn("[McpAudit] face=rejected src={} uri={} peer={}",
                        verdict.clientAddress(), uri, request.getRemoteAddr());
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType("text/plain;charset=UTF-8");
                response.getWriter().write("MCP endpoint is not available from this address");
            }
            default -> throw new IllegalStateException("未知的 MCP 面: " + verdict.face());
        }
    }

    /** 内网只读面每条请求一行：来源地址、会话、JSON-RPC 方法与工具名（GET/DELETE 或读不出请求体时只有 HTTP 方法）。 */
    private void auditIntranet(String clientAddress, HttpServletRequest request) {
        String session = request.getHeader("Mcp-Session-Id");
        List<String[]> calls = request instanceof CachedBodyRequest cached ? peekJsonRpc(cached.body()) : List.of();
        if (calls.isEmpty()) {
            log.info("[McpAudit] face=readonly src={} session={} method={} tool=-",
                    clientAddress, session, request.getMethod() + "(http)");
            return;
        }
        for (String[] call : calls) {
            log.info("[McpAudit] face=readonly src={} session={} method={} tool={}",
                    clientAddress, session, call[0], call[1]);
        }
    }

    /** 从 JSON-RPC 请求体里取 (method, 工具名)；批量请求逐条返回，解析不了返回空表。 */
    List<String[]> peekJsonRpc(byte[] body) {
        if (body == null || body.length == 0) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            List<JsonNode> messages = new ArrayList<>();
            if (root.isArray()) {
                root.forEach(messages::add);
            } else {
                messages.add(root);
            }
            List<String[]> calls = new ArrayList<>();
            for (JsonNode message : messages) {
                String method = message.path("method").asText("-");
                String tool = message.path("params").path("name").asText("-");
                calls.add(new String[]{method, "tools/call".equals(method) ? tool : "-"});
            }
            return calls;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 请求体读进内存后可重复读的包装。 */
    static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        private CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        /** 把请求体读进内存；读不出来或超过上限返回 null（调用方按原请求放行）。 */
        static HttpServletRequest wrap(HttpServletRequest request) {
            try {
                long declared = request.getContentLengthLong();
                if (declared > MAX_AUDIT_BODY_BYTES) {
                    return null;
                }
                byte[] body = request.getInputStream().readNBytes((int) MAX_AUDIT_BODY_BYTES + 1);
                if (body.length > MAX_AUDIT_BODY_BYTES) {
                    return null;
                }
                return new CachedBodyRequest(request, body);
            } catch (IOException e) {
                return null;
            }
        }

        byte[] body() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    // 同步读取，不需要监听
                }

                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            Charset charset = getCharset();
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), charset));
        }

        private Charset getCharset() {
            String encoding = getCharacterEncoding();
            if (encoding != null) {
                try {
                    return Charset.forName(encoding);
                } catch (Exception ignored) {
                    // 编码名不合法时按 UTF-8
                }
            }
            return StandardCharsets.UTF_8;
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
