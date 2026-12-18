package com.huawei.hisi.runtime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 方案和 issue 验收的条目清点（只数条数，不判内容）。用例里的 issue 描述取自 2026-12-15 真机实测用的那两个真实缺陷。
 */
class AcceptanceMappingTest {

    private static final String WEEKLY = """
            现象：同事用旧版 Windows 记事本把周报「另存为 ANSI」（GBK 编码），文件名符合「姓名-YYYY-Www.md」。运行后这个人的条目一条都没进合并结果。

            期望：
            1. GBK（含 GB18030）编码的周报：自动按 GBK 读出来，内容正常进入合并结果；stderr 提示「已按 GBK 读取」。
            2. 带 BOM 的 UTF-16（LE / BE）：识别 BOM 并正确读取，stderr 提示「已按 UTF-16 读取」。
            3. 既不是 UTF-8、也解不出 GBK / UTF-16 的文件：退出码为 1，不能悄悄丢内容。
            4. UTF-8（带不带 BOM）的行为完全不变：

            验收（写成自动化测试放进 test/，npm test 全过）：
            - 用 GBK 编码的样例跑 main()：stdout 里有该人的「### 姓名」和条目。
            - 用带 BOM 的 UTF-16LE 样例跑 main()：同上。
            - 一个认不出编码的字节序列：退出码 1。
            - 现有 3 份 UTF-8 样例的输出和现在一致。

            项目说明：零依赖的 Node 命令行小工具；测试命令：npm test。
            """;

    private static final String INVITE = """
            现象：管理员在账号管理里给一个还没激活的账号点了「重置密码」，页面提示成功；但对方用新密码登录时仍然报「账号尚未激活」。

            期望：
            1. 待激活账号重置密码后立即变为已激活，可以直接用新密码登录；
            2. 原来的邀请链接随之作废；
            3. 邀请时绑定了项目的，激活后项目成员身份照常生效；
            4. 接口返回里说明「账号已激活」；
            5. 已激活账号的重置密码行为不变。

            验收（后端 hisi-dev-tool 模块，新增单元测试）：
            - 待激活账号 → 重置密码 → 状态 ACTIVE、密码已更新、邀请令牌清空；
            - 已激活账号重置密码：只换密码；
            - 账号不存在返回 404，密码太短返回 400。
            """;

    @Test
    @DisplayName("数得出 issue 描述里「期望」「验收」各有多少条；以冒号结尾的条目、带「验收」字样的条目不会被当成小节标题")
    void countsExpectationItems() {
        assertEquals(List.of(4, 4), AcceptanceMapping.expectationSections(WEEKLY));
        assertEquals(4, AcceptanceMapping.expectedItems(WEEKLY));
        assertEquals(List.of(5, 3), AcceptanceMapping.expectationSections(INVITE), "条目以分号结尾也照数");
        assertEquals(5, AcceptanceMapping.expectedItems(INVITE), "按最多的那一组算");
        assertEquals(0, AcceptanceMapping.expectedItems("登录页在手机上显示不全，帮忙看一下。"));
        assertEquals(0, AcceptanceMapping.expectedItems(null));
    }

    @Test
    @DisplayName("Markdown 写法（## 期望、**验收标准**：）和一句话说完的「期望：xxx」也认")
    void recognisesMarkdownHeadings() {
        String md = "# 缺陷\n\n## 现象\n\n出错了。\n\n## 期望\n\n* A 要能做到\n* B 要能做到\n\n**验收标准**：\n\n1. 跑一遍不报错\n2. 退出码为 0\n";
        assertEquals(List.of(2, 2), AcceptanceMapping.expectationSections(md));
        assertEquals(1, AcceptanceMapping.expectedItems("期望：导出的文件能用记事本直接打开。\n\n别的说明：无"));
    }

    @Test
    @DisplayName("数得出方案里「验收对照」小节的条数（表格行或列表条目，表头不算）；没有这个小节返回 -1")
    void countsMappedItems() {
        String table = "# issue #15 修复方案\n\n## 验收对照\n\n| issue 的要求 | 本方案怎么满足 |\n|---|---|\n| 1. GBK 读出来 | 新增 GBK 探测 |\n| 2. UTF-16 读出来 | 识别 BOM |\n| 3. 认不出就退出码 1 | fatal 解码 |\n| 4. UTF-8 不变 | 现有测试兜底 |\n\n## 定位\n\n……";
        assertEquals(4, AcceptanceMapping.mappedItems(table));

        String list = "### 0. 验收对照（issue 的期望 → 本方案）\n\n1. GBK → 满足\n2. UTF-16 → 满足\n3. 认不出 → 满足\n\n## 一、根因\n……";
        assertEquals(3, AcceptanceMapping.mappedItems(list), "下一个小节开始就停");

        assertEquals(-1, AcceptanceMapping.mappedItems("# 方案\n\n## 修复目标\n\n只支持 UTF-8。"));
        assertEquals(-1, AcceptanceMapping.mappedItems(""));
        assertEquals(-1, AcceptanceMapping.mappedItems(null));
    }

    @Test
    @DisplayName("给决策人的那句话：条数对得上就只报数；少了、或方案里没有「验收对照」，提醒核对；描述里没有期望类小节就不说")
    void describesTheMapping() {
        String four = "## 验收对照\n\n| a | b |\n|---|---|\n| 1 | x |\n| 2 | x |\n| 3 | x |\n| 4 | x |\n\n## 定位\n";
        assertEquals("issue 的「期望 / 验收」最多的一组有 4 条；方案开头的「验收对照」列了 4 条。\n\n",
                AcceptanceMapping.describe(WEEKLY, four));
        String three = "## 验收对照\n\n- 1\n- 2\n- 3\n\n## 定位\n";
        String shortNote = AcceptanceMapping.describe(WEEKLY, three);
        assertTrue(shortNote.contains("列了 3 条，少于 issue 的条数，请核对有没有漏掉的"), shortNote);

        String missing = AcceptanceMapping.describe(WEEKLY, "# 方案\n\n## 修复目标\n\n只支持 UTF-8，不做 GBK / UTF-16 转码。");
        assertTrue(missing.contains("没有找到「验收对照」，请对照 issue 逐条核对"), missing);

        assertEquals("", AcceptanceMapping.describe("登录页在手机上显示不全。", "# 方案"));
    }
}
