package com.huawei.hisi.model;

/**
 * 项目成员关系（v6.0 team-platform）。
 * role 取值 {@code LEAD}（项目负责人）或 {@code MEMBER}。
 */
public record ProjectMember(Long id, String projectId, Long userId, String username, String role, Long createdAt) {
}
