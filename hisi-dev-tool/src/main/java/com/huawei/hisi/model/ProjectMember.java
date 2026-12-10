package com.huawei.hisi.model;

/**
 * 项目成员关系（v6.0 team-platform）。
 * role 取值 {@code LEAD}（项目负责人）或 {@code MEMBER}；
 * status 取值 {@code APPROVED} / {@code PENDING}（成员自行申请待负责人审批，v7.0 M1）。
 */
public record ProjectMember(Long id, String projectId, Long userId, String username, String role,
                            String status, Long createdAt) {
}
