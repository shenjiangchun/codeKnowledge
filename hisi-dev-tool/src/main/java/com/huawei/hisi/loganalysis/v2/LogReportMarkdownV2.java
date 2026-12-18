package com.huawei.hisi.loganalysis.v2;

import com.huawei.hisi.repository.LogAnalysisRepository.LogAnalysisReportEntity;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 日志分析报告导出成可读的 Markdown。
 *
 * <p>v2 的报告在 {@code rootCause} 里多了 {@code evidenceAnchors} 与 {@code verification} 两段结构化数据。
 * 旧的导出（{@code service.ReportExportService}）不认识它们，把 Java 对象的 {@code toString()} 原样打了出来
 * （{@code {id=E1, kind=frame, …}}、{@code overall: {total=1, kept=0, …}}），还给没有源码的帧列了三个空标题
 * （2026-12-14 真机实测）。这里按字段渲染成表格和列表。
 */
public final class LogReportMarkdownV2 {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_REASON_CHARS = 300;

    private LogReportMarkdownV2() {
    }

    public static String render(LogAnalysisReportEntity report) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 日志分析报告 #").append(report.getReportNo() != null ? report.getReportNo() : report.getReportId()).append("\n\n");

        sb.append("## 基本信息\n\n| 字段 | 值 |\n|------|----|\n");
        row(sb, "报告编号", String.valueOf(report.getReportId()));
        row(sb, "状态", report.getStatus());
        row(sb, "异常类型", report.getErrorType());
        row(sb, "服务", report.getServiceName());
        row(sb, "TraceId", report.getTraceId());
        row(sb, "创建时间", time(report.getCreatedAt()));
        row(sb, "更新时间", time(report.getUpdatedAt()));
        sb.append('\n');

        // 错误摘要：v2 落的是结构化的 errorSummary，旧导出只看 logSummary 一列，所以一直显示「暂无」
        sb.append("## 错误摘要\n\n");
        Map<String, Object> errorSummary = mapOf(report.getErrorSummary());
        if (!errorSummary.isEmpty()) {
            bullet(sb, "异常类型", errorSummary.get("errorType"));
            bullet(sb, "根因异常", errorSummary.get("rootCauseException"));
            bullet(sb, "消息", errorSummary.get("message"));
        } else if (notBlank(report.getLogSummary())) {
            sb.append(report.getLogSummary()).append('\n');
        } else {
            sb.append("暂无\n");
        }
        sb.append('\n');

        Map<String, Object> rootCause = mapOf(report.getRootCause());
        sb.append("## 根本原因\n\n");
        Object markdown = rootCause.get("markdown");
        if (markdown instanceof String s && !s.isBlank()) {
            // 正文自带「根因结论 / 因果链 / 修复建议 / 证据清单」几个小节，整体降一级挂在「根本原因」下面
            sb.append(demoteHeadings(s)).append('\n');
        } else if (notBlank(report.getRootCauseText())) {
            sb.append(demoteHeadings(report.getRootCauseText())).append('\n');
        } else {
            sb.append("暂无\n");
        }

        // 修复建议
        sb.append("## 修复建议\n\n");
        List<Map<String, Object>> fixes = listOf(report.getFixSuggestions());
        if (fixes.isEmpty() && notBlank(report.getFixSuggestionText())) {
            sb.append(report.getFixSuggestionText()).append('\n');
        } else if (fixes.isEmpty()) {
            sb.append("暂无\n");
        }
        int no = 1;
        for (Map<String, Object> fix : fixes) {
            sb.append(no++).append(". ");
            String priority = str(fix.get("priority"));
            if (!priority.isEmpty()) {
                sb.append("**[").append(priority).append("]** ");
            }
            sb.append(str(fix.get("description"))).append('\n');
            String code = str(fix.get("affectedCode"));
            if (!code.isEmpty()) {
                sb.append("   - 相关位置：`").append(code).append("`\n");
            }
            String effect = str(fix.get("expectedEffect"));
            if (!effect.isEmpty()) {
                sb.append("   - 预期效果：").append(effect).append('\n');
            }
        }
        sb.append('\n');

        appendVerification(sb, rootCause);

        String stackTrace = notBlank(report.getFilteredStackTrace()) ? report.getFilteredStackTrace() : report.getLogStackTrace();
        if (notBlank(stackTrace)) {
            sb.append("## 错误堆栈\n\n```\n").append(stackTrace).append("\n```\n\n");
        }

        // 相关代码：只有真带了源码片段才出这一节，没有就不列空标题
        boolean sectionStarted = false;
        for (Map<String, Object> code : listOf(report.getCodeSnippets())) {
            String snippet = str(code.get("codeSnippet"));
            if (snippet.isBlank()) {
                continue;
            }
            if (!sectionStarted) {
                sb.append("## 相关代码\n\n");
                sectionStarted = true;
            }
            sb.append("### ").append(str(code.get("className"))).append('.').append(str(code.get("methodName"))).append("\n\n");
            sb.append("```java\n").append(snippet).append("\n```\n\n");
        }
        return sb.toString();
    }

    /** 假设的验证结论与证据表。 */
    private static void appendVerification(StringBuilder sb, Map<String, Object> rootCause) {
        Map<String, Object> verification = mapOf(rootCause.get("verification"));
        List<Map<String, Object>> hypotheses = listOf(verification.get("hypotheses"));
        List<Map<String, Object>> anchors = listOf(rootCause.get("evidenceAnchors"));
        if (hypotheses.isEmpty() && anchors.isEmpty()) {
            return;
        }
        sb.append("## 验证与证据\n\n");

        Map<String, Object> overall = mapOf(verification.get("overall"));
        if (!hypotheses.isEmpty()) {
            sb.append("模型的根因假设：共 ").append(num(overall.get("total"), hypotheses.size()))
                    .append(" 条，通过验证 ").append(num(overall.get("kept"), 0)).append(" 条");
            if (!"0".equals(num(overall.get("chainVerifiedCount"), 0))) {
                sb.append("，其中 ").append(num(overall.get("chainVerifiedCount"), 0)).append(" 条的因果链由调用图证实");
            }
            sb.append("。\n\n");
            sb.append("| 编号 | 假设 | 置信度 | 核实状态 | 结论 | 原因 |\n|---|---|---|---|---|---|\n");
            for (Map<String, Object> h : hypotheses) {
                boolean kept = Boolean.TRUE.equals(h.get("kept"));
                sb.append("| ").append(cell(h.get("id"))).append(" | ").append(cell(h.get("title")))
                        .append(" | ").append(cell(confidenceLabel(h.get("confidence"))))
                        .append(" | ").append(chainLabel(str(h.get("chainStatus"))))
                        .append(" | ").append(kept ? "保留" : "排除")
                        .append(" | ").append(cell(reasons(h.get("reasons")))).append(" |\n");
            }
            sb.append('\n');
        }

        if (!anchors.isEmpty()) {
            sb.append("证据（模型与分析结论只能引用这里列出的条目）：\n\n");
            sb.append("| 编号 | 类型 | 说明 |\n|---|---|---|\n");
            for (Map<String, Object> a : anchors) {
                sb.append("| ").append(cell(a.get("id"))).append(" | ").append(cell(a.get("kindLabel"))).append(" | ")
                        .append(cell(a.get("summary"))).append(" |\n");
            }
            sb.append('\n');
        }
    }

    private static String reasons(Object raw) {
        List<String> parts = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                String s = str(o);
                if (!s.isEmpty()) {
                    parts.add(s.length() > MAX_REASON_CHARS ? s.substring(0, MAX_REASON_CHARS) + "…" : s);
                }
            }
        }
        return String.join("；", parts);
    }

    private static String confidenceLabel(Object raw) {
        return switch (str(raw)) {
            case "high" -> "高";
            case "medium" -> "中";
            case "low" -> "低";
            default -> str(raw);
        };
    }

    /** 因果链的核实状态，口径与页面上的一致。 */
    private static String chainLabel(String chainStatus) {
        return switch (chainStatus) {
            case LogVerifyNodeV2.CHAIN_VERIFIED -> "已由调用图证实";
            case LogVerifyNodeV2.CHAIN_STACK_VERIFIED -> "堆栈已证实";
            case LogVerifyNodeV2.CHAIN_AT_THROW_SITE -> "根因落在抛出点";
            case LogVerifyNodeV2.CHAIN_UNVERIFIED -> "未证实";
            case LogVerifyNodeV2.CHAIN_UNKNOWN -> "无法判断";
            default -> chainStatus;
        };
    }

    private static String num(Object raw, Object fallback) {
        return str(raw).isEmpty() ? String.valueOf(fallback) : str(raw);
    }

    /** 把正文里的标题整体降一级（{@code ##} → {@code ###}），代码块里的行不动。 */
    static String demoteHeadings(String markdown) {
        StringBuilder out = new StringBuilder(markdown.length() + 32);
        boolean fenced = false;
        for (String line : markdown.split("\n", -1)) {
            if (line.stripLeading().startsWith("```")) {
                fenced = !fenced;
            } else if (!fenced && line.matches("^#{1,5}\\s.*")) {
                line = "#" + line;
            }
            out.append(line).append('\n');
        }
        return out.toString().stripTrailing();
    }

    private static void row(StringBuilder sb, String name, String value) {
        sb.append("| ").append(name).append(" | ").append(cell(value)).append(" |\n");
    }

    private static void bullet(StringBuilder sb, String name, Object value) {
        String s = str(value);
        if (!s.isEmpty()) {
            sb.append("- ").append(name).append("：").append(s.replace("\n", " ").replace("\r", " ")).append('\n');
        }
    }

    private static String cell(Object raw) {
        String s = str(raw);
        return s.isEmpty() ? "-" : s.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static String time(LocalDateTime time) {
        return time == null ? "-" : time.format(TIME_FMT);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String str(Object raw) {
        return raw == null ? "" : String.valueOf(raw);
    }

    private static Map<String, Object> mapOf(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    private static List<Map<String, Object>> listOf(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    out.add(mapOf(m));
                }
            }
        }
        return out;
    }
}
