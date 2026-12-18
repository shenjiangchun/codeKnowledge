package com.huawei.hisi.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 方案有没有逐条对着 issue 的期望 / 验收写（2026-12-15 真机实测：方案照着仓库里的旧需求把验收标准改写了一遍，
 * 偏离藏在长文的第二节里，人工门那里没人对照出来）。
 *
 * 这里只做确定性的清点，不判断内容对不对：数一数 issue 描述里「期望」「验收」这类小节各有多少条、
 * 方案开头的「验收对照」列了多少条，把数字写在人工门评论里给决策人对照用。描述或方案不合这个形状时如实说「没找到」，不猜。
 */
final class AcceptanceMapping {

    private AcceptanceMapping() {
    }

    private static final String KEYWORDS = "期望|验收|预期|要求|应当|应该|需要做到|修复要求|功能要求|需求";

    /** 期望类小节标题（带冒号的写法）：以「期望 / 验收 / 预期 / 要求」这类词开头、以冒号结尾的短句。 */
    private static final Pattern EXPECTATION_WITH_COLON = Pattern.compile(
            "^[#*\\s>]*(?:" + KEYWORDS + ")[^。；;\\n]{0,40}[:：]\\s*(.*)$");

    /** 期望类小节标题（不带冒号的写法）：整行只有这个词，可以带一对括号说明、可以包在 Markdown 标题或粗体里。 */
    private static final Pattern EXPECTATION_BARE = Pattern.compile(
            "^(?:#{1,6}\\s+|\\*\\*|__)?\\s*(?:" + KEYWORDS + ")(?:[（(][^）)\\n]{0,40}[）)])?\\s*(?:\\*\\*|__)?\\s*$");

    /** 任何小节标题：以冒号结尾的短句，或 Markdown 标题——遇到不属于期望类的小节就结束当前小节。 */
    private static final Pattern ANY_HEADING = Pattern.compile("^[#>].*|^[^。；;\\n]{1,30}[:：]\\s*$");

    /** 列表条目：1. / 1、/ 1) / - / * / •（`**` 开头的是粗体，不算条目） */
    private static final Pattern ITEM = Pattern.compile("^(?:\\d+[.、)）]|[-•·]|\\*(?!\\*))\\s*\\S.*");

    private static final Pattern MAPPING_HEADING = Pattern.compile("^[#*\\s>]*(?:\\d+[.、]\\s*)?验收对照[^\\n]*$");
    private static final Pattern MD_HEADING = Pattern.compile("^#{1,6}\\s+\\S");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\|?\\s*:?-{2,}.*");

    /** 每一个期望类小节的条目数（按出现顺序）。描述里没有这类小节返回空表。 */
    static List<Integer> expectationSections(String description) {
        List<Integer> counts = new ArrayList<>();
        if (description == null || description.isBlank()) {
            return counts;
        }
        boolean inSection = false;
        for (String raw : description.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            // 条目先认：条目自己可能以冒号结尾、也可能以「验收」开头，不能当成小节标题
            if (inSection && ITEM.matcher(line).matches()) {
                counts.set(counts.size() - 1, counts.get(counts.size() - 1) + 1);
                continue;
            }
            Matcher withColon = EXPECTATION_WITH_COLON.matcher(line);
            if (withColon.matches()) {
                inSection = true;
                counts.add(withColon.group(1).isBlank() ? 0 : 1);   // 「期望：一句话说完」也算一条
                continue;
            }
            if (EXPECTATION_BARE.matcher(line).matches()) {
                inSection = true;
                counts.add(0);
                continue;
            }
            if (ANY_HEADING.matcher(line).matches()) {
                inSection = false;   // 别的小节（现象、复现步骤……）：期望类小节到此为止
            }
        }
        return counts;
    }

    /** 期望类小节里条目最多的那组有多少条；没有这类小节返回 0。 */
    static int expectedItems(String description) {
        return expectationSections(description).stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    /** 方案里「验收对照」小节列了多少条（表格行或列表条目）；没有这个小节返回 -1。 */
    static int mappedItems(String plan) {
        if (plan == null || plan.isBlank()) {
            return -1;
        }
        String[] lines = plan.split("\\R");
        boolean inSection = false;
        int rows = 0;
        boolean headerSkipped = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (!inSection) {
                inSection = MAPPING_HEADING.matcher(line).matches();
                continue;
            }
            if (MD_HEADING.matcher(line).matches() || ANY_HEADING.matcher(line).matches() && !line.startsWith("|")) {
                break;   // 下一个小节
            }
            if (line.startsWith("|")) {
                if (TABLE_SEPARATOR.matcher(line).matches()) {
                    continue;
                }
                if (!headerSkipped) {
                    headerSkipped = true;   // 表头
                    continue;
                }
                rows++;
            } else if (ITEM.matcher(line).matches()) {
                rows++;
            }
        }
        return inSection ? rows : -1;
    }

    /** 写进人工门评论的一句话；描述里没有期望类小节（没什么可对照的）返回空串。 */
    static String describe(String description, String plan) {
        int expected = expectedItems(description);
        if (expected == 0) {
            return "";
        }
        int mapped = mappedItems(plan);
        if (mapped < 0) {
            return "issue 的「期望 / 验收」最多的一组有 " + expected + " 条；这份方案里没有找到「验收对照」，请对照 issue 逐条核对。\n\n";
        }
        String note = mapped < expected ? "，少于 issue 的条数，请核对有没有漏掉的" : "";
        return "issue 的「期望 / 验收」最多的一组有 " + expected + " 条；方案开头的「验收对照」列了 " + mapped + " 条" + note + "。\n\n";
    }
}
