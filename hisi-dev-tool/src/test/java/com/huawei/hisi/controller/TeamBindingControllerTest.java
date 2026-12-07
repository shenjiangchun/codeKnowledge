package com.huawei.hisi.controller;

import com.huawei.hisi.config.JwtTokenProvider;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.UserRepository.UserWithPassword;
import com.huawei.hisi.service.MulticaBindingService;
import com.huawei.hisi.service.MulticaClient;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TeamBindingControllerTest {

    private static final String VALID_PAT = "mul_" + "a".repeat(40);

    private MulticaBindingService bindingService;
    private UserRepository userRepository;
    private JwtTokenProvider tokenProvider;
    private TeamBindingController controller;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        bindingService = mock(MulticaBindingService.class);
        userRepository = mock(UserRepository.class);
        tokenProvider = mock(JwtTokenProvider.class);
        controller = new TeamBindingController(bindingService, userRepository, tokenProvider);
        request = mock(HttpServletRequest.class);
    }

    private void asUser(String username, String role, Long id) {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext(username, role));
        when(userRepository.findByUsername(username))
                .thenReturn(Optional.of(new UserWithPassword(id, username, "x", role, 1L)));
    }

    @Test
    void bindFirstTimeAsMember() {
        asUser("alice", "MEMBER", 2L);
        when(userRepository.getMulticaUserId(2L)).thenReturn(Optional.empty());
        when(bindingService.bind(eq(2L), eq("alice"), anyString()))
                .thenReturn(new MulticaBindingService.BindResult("mul-user-1", "a@b.c", "alice"));
        when(tokenProvider.generateToken("alice", "MEMBER")).thenReturn("jwt-new");
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest(VALID_PAT));
        assertEquals(200, resp.getCode());
        assertEquals("mul-user-1", resp.getData().get("multicaUserId"));
        assertNotNull(resp.getData().get("token"), "绑定成功应签发（刷新）HiSi 会话");
    }

    @Test
    void bindRejectsMalformedPat() {
        asUser("alice", "MEMBER", 2L);
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest("not-a-pat"));
        assertEquals(400, resp.getCode());
        verify(bindingService, never()).bind(anyLong(), anyString(), anyString());
    }

    @Test
    void rebindByMemberForbidden() {
        asUser("alice", "MEMBER", 2L);
        when(userRepository.getMulticaUserId(2L)).thenReturn(Optional.of("mul-user-1"));
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest(VALID_PAT));
        assertEquals(403, resp.getCode());
        verify(bindingService, never()).bind(anyLong(), anyString(), anyString());
    }

    @Test
    void rebindByAdminAllowed() {
        asUser("root", "ADMIN", 1L);
        when(userRepository.getMulticaUserId(1L)).thenReturn(Optional.of("mul-user-1"));
        when(bindingService.bind(eq(1L), eq("root"), anyString()))
                .thenReturn(new MulticaBindingService.BindResult("mul-user-2", "r@b.c", "root"));
        when(tokenProvider.generateToken("root", "ADMIN")).thenReturn("jwt-new");
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest(VALID_PAT));
        assertEquals(200, resp.getCode());
        assertEquals("mul-user-2", resp.getData().get("multicaUserId"));
    }

    @Test
    void bindInvalidPatFromMultica() {
        asUser("alice", "MEMBER", 2L);
        when(userRepository.getMulticaUserId(2L)).thenReturn(Optional.empty());
        when(bindingService.bind(eq(2L), eq("alice"), anyString()))
                .thenThrow(new IllegalArgumentException("PAT 无效"));
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest(VALID_PAT));
        assertEquals(400, resp.getCode());
    }

    @Test
    void bindMulticaUnreachable() {
        asUser("alice", "MEMBER", 2L);
        when(userRepository.getMulticaUserId(2L)).thenReturn(Optional.empty());
        when(bindingService.bind(eq(2L), eq("alice"), anyString()))
                .thenThrow(new MulticaClient.MulticaUnreachableException("down"));
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest(VALID_PAT));
        assertEquals(502, resp.getCode());
    }

    @Test
    void bindDuplicateMulticaAccount() {
        asUser("alice", "MEMBER", 2L);
        when(userRepository.getMulticaUserId(2L)).thenReturn(Optional.empty());
        when(bindingService.bind(eq(2L), eq("alice"), anyString()))
                .thenThrow(new IllegalStateException("该 multica 账号已绑定其他 HiSi 账号"));
        ApiResponse<Map<String, Object>> resp = controller.bind(request,
                new TeamBindingController.BindRequest(VALID_PAT));
        assertEquals(409, resp.getCode());
    }

    @Test
    void unbindByMemberForbidden() {
        asUser("alice", "MEMBER", 2L);
        ApiResponse<Void> resp = controller.unbind(request, "bob");
        assertEquals(403, resp.getCode());
        verify(bindingService, never()).unbind(anyLong(), anyString());
    }

    @Test
    void unbindByAdminTargetsTheGivenUser() {
        asUser("root", "ADMIN", 1L);
        when(userRepository.findByUsername("alice"))
                .thenReturn(Optional.of(new UserWithPassword(2L, "alice", "x", "MEMBER", 1L)));
        ApiResponse<Void> resp = controller.unbind(request, "alice");
        assertEquals(200, resp.getCode());
        verify(bindingService).unbind(2L, "alice");
    }

    @Test
    void unbindMissingUserReturns404() {
        asUser("root", "ADMIN", 1L);
        when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());
        ApiResponse<Void> resp = controller.unbind(request, "ghost");
        assertEquals(404, resp.getCode());
        verify(bindingService, never()).unbind(anyLong(), anyString());
    }

    @Test
    void statusRequiresLogin() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(null);
        ApiResponse<Map<String, Object>> resp = controller.status(request);
        assertEquals(401, resp.getCode());
    }

    @Test
    void statusShowsBinding() {
        asUser("alice", "MEMBER", 2L);
        when(userRepository.getMulticaUserId(2L)).thenReturn(Optional.of("mul-user-1"));
        ApiResponse<Map<String, Object>> resp = controller.status(request);
        assertEquals(200, resp.getCode());
        assertEquals(true, resp.getData().get("bound"));
        assertEquals("mul-user-1", resp.getData().get("multicaUserId"));
    }
}
