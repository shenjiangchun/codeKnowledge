package com.huawei.hisi.config;

import com.huawei.hisi.repository.UserRepository;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REL-5（2026-12-30）：/actuator 可观测面的 Filter 鉴权
 * （Actuator handler mapping 不经过 WebMvcConfigurer 拦截器）。
 */
@DisplayName("ActuatorMetricsGuardFilter")
class ActuatorMetricsGuardFilterTest {

    @SuppressWarnings("unchecked")
    private ActuatorMetricsGuardFilter filterWithRole(String role) throws Exception {
        JwtTokenProvider provider = mock(JwtTokenProvider.class);
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn("root");
        when(claims.get("role", String.class)).thenReturn(role);
        when(provider.validateToken(anyString())).thenReturn(claims);
        ObjectProvider<UserRepository> repoProvider = mock(ObjectProvider.class);
        UserRepository repo = mock(UserRepository.class);
        when(repo.findStatusByUsername("root")).thenReturn(Optional.of("ACTIVE"));
        when(repoProvider.getIfAvailable()).thenReturn(repo);
        return new ActuatorMetricsGuardFilter(provider, repoProvider);
    }

    private MockHttpServletRequest request(String uri, String token) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        if (token != null) {
            req.addHeader("Authorization", "Bearer " + token);
        }
        return req;
    }

    @Test
    @DisplayName("health 匿名放行；metrics/prometheus 匿名 401、成员 403、管理员放行")
    void gatesMetricsExceptHealth() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        ActuatorMetricsGuardFilter anonFilter = filterWithRole("ADMIN");

        MockHttpServletResponse healthResp = new MockHttpServletResponse();
        anonFilter.doFilter(request("/actuator/health", null), healthResp, chain);
        assertThat(healthResp.getStatus()).isEqualTo(200);
        org.mockito.Mockito.verify(chain, org.mockito.Mockito.times(1))
                .doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        for (String uri : new String[]{"/actuator/metrics", "/actuator/metrics/hisi.kg.queue.depth",
                "/actuator/prometheus", "/actuator/prometheus;x=1"}) {
            MockHttpServletResponse anon = new MockHttpServletResponse();
            anonFilter.doFilter(request(uri, null), anon, chain);
            assertThat(anon.getStatus()).as("anon " + uri).isEqualTo(401);

            MockHttpServletResponse member = new MockHttpServletResponse();
            filterWithRole("MEMBER").doFilter(request(uri, "tok"), member, chain);
            assertThat(member.getStatus()).as("member " + uri).isEqualTo(403);

            MockHttpServletResponse admin = new MockHttpServletResponse();
            filterWithRole("ADMIN").doFilter(request(uri, "tok"), admin, chain);
            assertThat(admin.getStatus()).as("admin " + uri).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("非 /actuator 请求直接放行")
    void nonActuatorPassesThrough() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filterWithRole("ADMIN").doFilter(request("/api/health", null), resp, chain);
        org.mockito.Mockito.verify(chain).doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
}
