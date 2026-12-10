package com.huawei.hisi.websocket.team;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.service.SseTicketService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * 统一团队频道的票据握手（v7.0 M1.11）：?ticket= 一次性票据（取用即焚），
 * 校验通过后把身份写入会话属性。票据由 /api/auth/sse-ticket（path=/ws/team）签发。
 */
@Slf4j
@Component
public class TeamWsHandshakeInterceptor implements HandshakeInterceptor {

    private static final String WS_PATH = "/ws/team/";

    private final SseTicketService sseTicketService;

    public TeamWsHandshakeInterceptor(SseTicketService sseTicketService) {
        this.sseTicketService = sseTicketService;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String ticket = UriComponentsBuilder.fromUri(request.getURI()).build()
                .getQueryParams().getFirst("ticket");
        if (ticket == null || ticket.isBlank()) {
            log.warn("[TeamWs] 握手拒绝：缺少 ticket");
            return false;
        }
        SecurityContext ctx = sseTicketService.consume(ticket, WS_PATH);
        if (ctx == null) {
            log.warn("[TeamWs] 握手拒绝：票据无效或已用");
            return false;
        }
        attributes.put(SecurityContext.ATTR_NAME, ctx);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // no-op
    }
}
