package com.huawei.hisi.model;

/**
 * 用户（sys_user）。{@code status} 取值 ACTIVE / DISABLED / INVITED（v7.0 M1 邀请制账号）。
 */
public record User(Long id, String username, String role, String status, Long createdAt) {
}
