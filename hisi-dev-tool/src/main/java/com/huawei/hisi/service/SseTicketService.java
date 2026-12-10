package com.huawei.hisi.service;

import com.huawei.hisi.config.SecurityContext;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SSE 一次性票据（v6.0 T1.4）：SSE/EventSource 无法携带 Authorization 头，
 * 原先用长期 JWT 走 {@code ?token=} 查询参数（有泄漏进日志/转发头的风险）。
 *
 * <p>改为：前端先经 {@code POST /api/auth/sse-ticket}（正常 Bearer 鉴权）换取
 * 一次性票据，再用 {@code ?ticket=} 打开流。票据 60 秒有效、只可用一次、
 * 绑定签发时的目标路径（单端点）。取用即焚。</p>
 */
@Service
public class SseTicketService {

    public static final long TTL_MS = 60_000L;

    /** 允许签发票据的 SSE 流路径前缀（白名单，防止票据被滥用于任意端点）。 */
    private static final String[] ALLOWED_PREFIXES = {
            // 工作流只走 /api/v2/workflow（/api/workflow 前缀已退役）：漏掉 v2 时票换得到、流却打不开
            "/api/v2/workflow/sessions/",
            "/api/ram/sessions/",
            "/api/merge-analysis/sessions/",
            // 统一团队 WS 频道（v7.0 M1.11）：票据握手，取用即焚
            "/ws/team",
    };

    private record Ticket(String username, String role, String path, long expiresAt) {
    }

    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();

    public boolean isAllowedPath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        for (String prefix : ALLOWED_PREFIXES) {
            if (path.startsWith(prefix) && path.length() > prefix.length()) {
                return true;
            }
        }
        return false;
    }

    public String mint(String username, String role, String path) {
        sweep();
        String id = UUID.randomUUID().toString();
        tickets.put(id, new Ticket(username, role, path, System.currentTimeMillis() + TTL_MS));
        return id;
    }

    /**
     * 核销票据：存在、路径匹配、未过期才返回身份；票据一次性（取即删）。
     */
    public SecurityContext consume(String ticketId, String path) {
        if (ticketId == null || path == null) {
            return null;
        }
        Ticket ticket = tickets.remove(ticketId);
        if (ticket == null || ticket.expiresAt() < System.currentTimeMillis()) {
            return null;
        }
        if (!ticket.path().equals(path)) {
            return null;
        }
        return new SecurityContext(ticket.username(), ticket.role());
    }

    private void sweep() {
        long now = System.currentTimeMillis();
        tickets.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
    }
}
