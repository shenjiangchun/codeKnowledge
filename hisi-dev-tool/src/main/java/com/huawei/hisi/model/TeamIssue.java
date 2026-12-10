package com.huawei.hisi.model;

import java.util.List;

/**
 * issue（v7.0 M1.3，team_issue）。状态五态：backlog/todo/in_progress/in_review/done；
 * 优先级：low/medium/high/urgent；type：task（技术债在 1.7 映射时落 debt）。
 */
public record TeamIssue(Long id, Integer identifier, String projectId, String type, String title,
                        String description, String status, String priority, Long assigneeId,
                        String assigneeName, String reporter, String evidenceSource,
                        String evidenceLocation, String evidenceSeverity, String evidenceRootCause,
                        Long parentId, Integer revision, Long createdAt, Long updatedAt,
                        List<String> labels) {
}
