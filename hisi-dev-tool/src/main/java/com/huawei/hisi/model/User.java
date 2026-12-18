package com.huawei.hisi.model;

/**
 * 用户（sys_user）。{@code status} 取值 ACTIVE / DISABLED / INVITED（v7.0 M1 邀请制账号）。
 * {@code displayName} 是姓名（2026-12-15 补：以前建号只有用户名，成员之间只认得出一串账号名）；没填时为 null。
 */
public record User(Long id, String username, String role, String status, Long createdAt, String displayName) {

    /** 给人看的名字：有姓名用姓名，没有就用用户名。 */
    public String displayNameOrUsername() {
        return displayName == null || displayName.isBlank() ? username : displayName;
    }
}
