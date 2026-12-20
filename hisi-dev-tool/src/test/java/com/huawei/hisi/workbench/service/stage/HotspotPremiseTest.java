package com.huawei.hisi.workbench.service.stage;

import com.huawei.hisi.archdiagnosis.service.ArchDiagnosisReportService;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方法级热点待办的前提核验（2026-12-20 拍板 B）：圈复杂度低于诊断下限的不是热点，证据阶段直接判待办不成立。
 * 2026-12-20 真机：旧口径落库的「方法级热点（复杂度 1）」指向控制器的默认构造器，模型照样出了三个方案。
 */
@DisplayName("方法级热点待办的前提核验")
class HotspotPremiseTest {

    private static WorkbenchItem hotspot(String title, String location) {
        return WorkbenchItem.builder().itemKey("arch:rule:/p:1").source(WorkbenchItem.SOURCE_ARCH_RULE).projectPath("/p")
                .title(title).location(location).severity("P2")
                .evidenceJson("[\"检测来源：method-hotspot\"]").build();
    }

    @Test
    void complexityBelowTheDiagnosisFloorIsNotAHotspot() {
        String reason = HotspotPremise.reasonIfBelowFloor(
                hotspot("方法级热点（复杂度 1，风险分 0.009）", "com.hisi.booking.RoomController#<init>"),
                ArchDiagnosisReportService.METHOD_HOTSPOT_MIN_COMPLEXITY);

        assertTrue(reason.startsWith("com.hisi.booking.RoomController#<init> 的圈复杂度是 1，低于方法级热点的下限 3"), reason);
        assertTrue(reason.contains("没有可修的热点"), reason);
    }

    @Test
    void complexityAtOrAboveTheFloorStaysARealHotspot() {
        int floor = ArchDiagnosisReportService.METHOD_HOTSPOT_MIN_COMPLEXITY;
        assertNull(HotspotPremise.reasonIfBelowFloor(hotspot("方法级热点（复杂度 " + floor + "，风险分 0.2）", "a.B#c"), floor));
        assertNull(HotspotPremise.reasonIfBelowFloor(hotspot("方法级热点（复杂度 16，风险分 0.32）", "a.B#c"), floor));
    }

    @Test
    void otherKindsOfItemsAndUnreadableComplexityAreLeftToTheLaterStages() {
        int floor = ArchDiagnosisReportService.METHOD_HOTSPOT_MIN_COMPLEXITY;
        // 不是热点待办：标题和证据都不提热点
        WorkbenchItem longMethod = WorkbenchItem.builder().itemKey("k").projectPath("/p")
                .title("超长方法：79 行").location("a.B#c").evidenceJson("[\"检测来源：long-method\"]").build();
        assertFalse(HotspotPremise.isMethodHotspot(longMethod));
        assertNull(HotspotPremise.reasonIfBelowFloor(longMethod, floor));
        // 是热点待办但标题里没写复杂度（旧格式）：判断不了，不拦
        WorkbenchItem noComplexity = hotspot("方法级热点", "a.B#c");
        assertTrue(HotspotPremise.isMethodHotspot(noComplexity));
        assertNull(HotspotPremise.complexityOf(noComplexity));
        assertNull(HotspotPremise.reasonIfBelowFloor(noComplexity, floor));
        // 没有标题
        assertNull(HotspotPremise.complexityOf(WorkbenchItem.builder().itemKey("k").projectPath("/p").build()));
    }

    @Test
    void complexityIsReadFromTheTitleWithOrWithoutSpaces() {
        assertEquals(7, HotspotPremise.complexityOf(hotspot("方法级热点（复杂度 7，风险分 0.188）", "a.B#c")));
        assertEquals(12, HotspotPremise.complexityOf(hotspot("方法级热点(复杂度12, 风险分 0.5)", "a.B#c")));
    }
}
