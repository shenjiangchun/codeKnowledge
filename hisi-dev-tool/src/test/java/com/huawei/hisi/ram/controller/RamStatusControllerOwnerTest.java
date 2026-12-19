package com.huawei.hisi.ram.controller;

import com.huawei.hisi.config.SecurityContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 项目现状分析的会话归属。历史列表从 2026-12-16 起按人隔离（只列自己发起的），会话的 user_id 必须是发起人——
 * 2026-12-19 真机：会话写的是固定值「status-analysis」，成员刚跑完分析，「历史会话」仍是空的。
 */
@DisplayName("项目现状会话归属发起人")
class RamStatusControllerOwnerTest {

    @Test
    @DisplayName("登录成员发起的分析，会话归属写成成员的用户名")
    void sessionIsOwnedByTheRequestingUser() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext("p4_analyst", "MEMBER"));

        assertThat(RamStatusController.statusOwner(request)).isEqualTo("p4_analyst");
    }

    @Test
    @DisplayName("拿不到登录态时退回固定值（不会因为缺登录态而建不了会话）")
    void fallsBackWhenNoSecurityContext() {
        assertThat(RamStatusController.statusOwner(new MockHttpServletRequest())).isEqualTo("status-analysis");
        assertThat(RamStatusController.statusOwner(null)).isEqualTo("status-analysis");
    }
}
