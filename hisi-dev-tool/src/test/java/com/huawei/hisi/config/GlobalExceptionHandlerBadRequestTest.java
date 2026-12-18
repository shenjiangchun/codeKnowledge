package com.huawei.hisi.config;

import com.huawei.hisi.model.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 回归（2026-12 试用）：不合法的路径参数以前返回 500，并带着「Failed to convert value of type 'java.lang.String'
 * to required type 'java.lang.Long'…」的 Java 异常原文。调用方传错参数是 400。
 */
@DisplayName("GlobalExceptionHandler：参数不对返回 400")
class GlobalExceptionHandlerBadRequestTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private static HttpServletRequest request(String method, String uri) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn(uri);
        when(request.getMethod()).thenReturn(method);
        return request;
    }

    @Test
    @DisplayName("路径或查询参数类型不对 → 400，消息是人话，不带 Java 异常原文")
    void typeMismatchIs400WithAPlainMessage() {
        HttpServletRequest req = request("POST", "/api/team/tasks/abc/cancel");

        ResponseEntity<ApiResponse<Void>> resp = handler.handleTypeMismatch(
                new MethodArgumentTypeMismatchException("abc", Long.class, "taskId", null,
                        new NumberFormatException("For input string: \"abc\"")), req);

        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(400, resp.getBody().getCode());
        assertEquals("参数「taskId」的格式不对，应为整数", resp.getBody().getMessage());
        assertFalse(String.valueOf(resp.getBody().getMessage()).contains("NumberFormatException"));
        assertFalse(String.valueOf(resp.getBody().getMessage()).contains("java.lang"));
    }

    @Test
    @DisplayName("类型名写成人话：整数 / true 或 false / 枚举各值 / 其它")
    void friendlyTypeNames() {
        assertEquals("整数", GlobalExceptionHandler.friendlyType(Long.class));
        assertEquals("整数", GlobalExceptionHandler.friendlyType(int.class));
        assertEquals("true 或 false", GlobalExceptionHandler.friendlyType(Boolean.class));
        assertEquals("READ_ONLY / WRITE", GlobalExceptionHandler.friendlyType(Access.class));
        assertEquals("String", GlobalExceptionHandler.friendlyType(String.class));
        assertEquals("其它类型", GlobalExceptionHandler.friendlyType(null));
    }

    private enum Access { READ_ONLY, WRITE }

    @Test
    @DisplayName("请求体不是合法 JSON → 400，不带 Jackson 的异常原文")
    void unreadableBodyIs400() {
        HttpServletRequest req = request("POST", "/api/team/projects");

        ResponseEntity<ApiResponse<Void>> resp = handler.handleUnreadableBody(
                new HttpMessageNotReadableException("JSON parse error: Unexpected character ('x')", (Throwable) null), req);

        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(400, resp.getBody().getCode());
        assertEquals("请求体不是合法的 JSON，或其中字段的类型不对", resp.getBody().getMessage());
    }
}
