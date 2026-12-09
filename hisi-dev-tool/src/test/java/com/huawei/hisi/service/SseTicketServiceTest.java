package com.huawei.hisi.service;

import com.huawei.hisi.config.SecurityContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SseTicketServiceTest {

    private static final String PATH = "/api/ram/sessions/s1/stream";

    private final SseTicketService service = new SseTicketService();

    @Test
    void mintAndConsumeOnce() {
        String ticket = service.mint("alice", "MEMBER", PATH);
        SecurityContext ctx = service.consume(ticket, PATH);
        assertNotNull(ctx);
        assertEquals("alice", ctx.username());
        assertEquals("MEMBER", ctx.role());
        // 一次性：第二次核销必须失败
        assertNull(service.consume(ticket, PATH));
    }

    @Test
    void consumeRejectsWrongPath() {
        String ticket = service.mint("alice", "MEMBER", PATH);
        assertNull(service.consume(ticket, "/api/v2/workflow/sessions/s1/stream"));
    }

    @Test
    void consumeRejectsUnknownTicket() {
        assertNull(service.consume("no-such-ticket", PATH));
        assertNull(service.consume(null, PATH));
    }

    @Test
    void allowedPathWhitelist() {
        // 工作流前端只走 v2（v1 前缀已退役）：漏了它，页面换不到工作流流的票
        assertTrue(service.isAllowedPath("/api/v2/workflow/sessions/s1/stream"));
        // 退役的 v1 前缀没有处理器，不再换票
        assertFalse(service.isAllowedPath("/api/workflow/sessions/s1/stream"));
        assertTrue(service.isAllowedPath("/api/ram/sessions/s1/stream"));
        assertTrue(service.isAllowedPath("/api/merge-analysis/sessions/s1/stream"));
        // 前缀白名单：更长的后缀也允许换票，但消费时按路径精确匹配（见 consumeRejectsWrongPath）
        assertTrue(service.isAllowedPath("/api/ram/sessions/s1/stream/extra"));
        assertFalse(service.isAllowedPath("/api/users"));
        assertFalse(service.isAllowedPath(null));
        assertFalse(service.isAllowedPath(""));
    }
}
