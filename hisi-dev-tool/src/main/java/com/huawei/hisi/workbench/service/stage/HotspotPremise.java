package com.huawei.hisi.workbench.service.stage;

import com.huawei.hisi.archdiagnosis.service.ArchDiagnosisReportService;
import com.huawei.hisi.workbench.model.WorkbenchItem;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 方法级热点待办的前提核验（确定性门禁，2026-12-20 拍板 B）。
 *
 * <p>诊断从 2026-12-20 起只把圈复杂度不低于 {@link ArchDiagnosisReportService#METHOD_HOTSPOT_MIN_COMPLEXITY}
 * 的方法算作热点；在这之前落库的待办里还有复杂度 1、2 的（构造方法、单分支方法）。这种待办不是债，不该进修复流：
 * 2026-12-20 真机，一条「方法级热点（复杂度 1）」指向控制器的默认构造器，证据包里只有接口清单和检测来源，
 * 模型判不了，照样出了三个方案（给构造器加耗时日志）并确认开发。</p>
 *
 * <p>只看确定性的事实：待办自己写的复杂度。读不到复杂度（旧格式的标题）就不拦，照旧交给后面的阶段。</p>
 */
final class HotspotPremise {

    private static final Pattern COMPLEXITY = Pattern.compile("复杂度\\s*(\\d+)");
    private static final String DETECTION = "method-hotspot";

    private HotspotPremise() {
    }

    /** 是不是方法级热点待办：证据里写着检测来源，或者标题就是「方法级热点」 */
    static boolean isMethodHotspot(WorkbenchItem item) {
        String evidence = item.getEvidenceJson();
        String title = item.getTitle();
        return (evidence != null && evidence.contains(DETECTION))
                || (title != null && title.startsWith("方法级热点"));
    }

    /** 标题「方法级热点（复杂度 N，风险分 …）」里的 N；读不到返回 null */
    static Integer complexityOf(WorkbenchItem item) {
        String title = item.getTitle();
        if (title == null) {
            return null;
        }
        Matcher m = COMPLEXITY.matcher(title);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    /**
     * 前提不成立时的理由；前提成立、或者不是方法级热点待办、或者判断不了时返回 null。
     *
     * @param minComplexity 诊断的热点下限（{@link ArchDiagnosisReportService#METHOD_HOTSPOT_MIN_COMPLEXITY}）
     */
    static String reasonIfBelowFloor(WorkbenchItem item, int minComplexity) {
        if (!isMethodHotspot(item)) {
            return null;
        }
        Integer complexity = complexityOf(item);
        if (complexity == null || complexity >= minComplexity) {
            return null;
        }
        return item.getLocation() + " 的圈复杂度是 " + complexity + "，低于方法级热点的下限 " + minComplexity
                + "（没有分支或只有一个分支的方法不算热点，构造方法、getter 这类），没有可修的热点";
    }
}
