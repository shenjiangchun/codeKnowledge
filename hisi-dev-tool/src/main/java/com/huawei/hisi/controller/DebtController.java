package com.huawei.hisi.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 技术债看板（v7.0 M1.7）：全局 type='debt' 的 KPI 头（沿用现有概览口径）与筛选列表。
 * 登录可读（/api/team/** 读闸）。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/debt")
@RequiredArgsConstructor
public class DebtController {

    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;

    @GetMapping("/kpi")
    public ApiResponse<Map<String, Object>> kpi() {
        List<TeamIssue> debts = issueRepository.listDebt(null, null, null, null);
        long open = 0, running = 0, done = 0, cleared7d = 0, p0 = 0, p1 = 0, p2 = 0;
        long weekAgo = System.currentTimeMillis() / 1000L - 7L * 24 * 3600;

        Map<String, Map<String, Long>> byProject = new LinkedHashMap<>();
        for (TeamIssue issue : debts) {
            boolean isDone = "done".equals(issue.status());
            if (!isDone) {
                open++;
                switch (issue.evidenceSeverity() == null ? "P2" : issue.evidenceSeverity()) {
                    case "P0" -> p0++;
                    case "P1" -> p1++;
                    default -> p2++;
                }
            }
            if ("in_progress".equals(issue.status()) || "in_review".equals(issue.status())) {
                running++;
            }
            if (isDone) {
                done++;
                if (issue.updatedAt() != null && issue.updatedAt() >= weekAgo) {
                    cleared7d++;
                }
            }
            byProject.computeIfAbsent(issue.projectId(), k -> new LinkedHashMap<>())
                    .merge("total", 1L, Long::sum);
            if (isDone) {
                byProject.get(issue.projectId()).merge("done", 1L, Long::sum);
            } else {
                byProject.get(issue.projectId()).merge("open", 1L, Long::sum);
            }
        }

        // 项目分布补项目名
        List<Map<String, Object>> projectStats = byProject.entrySet().stream().map(e -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("projectId", e.getKey());
            row.put("name", projectRepository.findById(e.getKey()).map(com.huawei.hisi.model.Project::name).orElse(""));
            row.putAll(e.getValue());
            return row;
        }).toList();

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", debts.size());
        summary.put("open", open);
        summary.put("running", running);
        summary.put("done", done);
        summary.put("cleared7d", cleared7d);
        summary.put("p0", p0);
        summary.put("p1", p1);
        summary.put("p2", p2);
        summary.put("byProject", projectStats);
        return ApiResponse.success(summary);
    }

    @GetMapping("/board")
    public ApiResponse<List<TeamIssue>> board(@RequestParam(required = false) String status,
                                              @RequestParam(required = false) String source,
                                              @RequestParam(required = false) String severity,
                                              @RequestParam(required = false) String projectId) {
        return ApiResponse.success(issueRepository.listDebt(status, source, severity, projectId));
    }
}
