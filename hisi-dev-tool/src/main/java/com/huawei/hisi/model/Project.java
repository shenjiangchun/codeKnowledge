package com.huawei.hisi.model;

/**
 * 项目注册表条目（v6.0 team-platform）。
 * {@code id} 为稳定 projectId（UUID），与服务器本地路径解耦；图谱查询与运行时取证一律以它关联项目。
 */
public record Project(String id, String name, String codehubUrl, String canonicalRoot,
                      String gitBranchDefault, String createdBy, Long createdAt, Long updatedAt) {
}
