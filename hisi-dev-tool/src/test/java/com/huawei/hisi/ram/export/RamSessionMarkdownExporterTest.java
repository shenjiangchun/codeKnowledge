package com.huawei.hisi.ram.export;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用 2026-12-14 真机评测那次需求分析会话的真实事件（fixtures/ram/demand-events.json，只把本机路径换成了占位符）
 * 导出 Markdown：各节点要有可读的章节，不能是事件的原始 JSON，当前节点和发起人要准。
 */
@DisplayName("RamSessionMarkdownExporter 真实会话导出")
class RamSessionMarkdownExporterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private List<AgentEvent> events;

    @BeforeEach
    void loadRealEvents() throws Exception {
        events = new ArrayList<>();
        try (InputStream in = getClass().getResourceAsStream("/fixtures/ram/demand-events.json")) {
            assertThat(in).as("夹具文件要在测试资源里").isNotNull();
            List<Map<String, Object>> raw = objectMapper.readValue(in, new TypeReference<>() {});
            long seq = 0;
            for (Map<String, Object> item : raw) {
                events.add(AgentEvent.builder()
                        .sessionId(7L).seq(++seq)
                        .type(EventType.valueOf(String.valueOf(item.get("type"))))
                        .payload(objectMapper.writeValueAsString(item.get("payload")))
                        .createdAt(Long.parseLong(String.valueOf(item.get("createdAt"))) / 1000)
                        .build());
            }
        }
        assertThat(events).as("真实会话的 14 条事件").hasSize(14);
    }

    /** 老会话行上的 current_node 从不更新（一直是 clarify），导出件不能直接用它。 */
    private AgentSession session(SessionStatus status) {
        return AgentSession.builder()
                .id(7L).uuid("22d1cb1a-260f-4c0a-84aa-be6ec8700fe9")
                .userId("zhangsan")
                .status(status)
                .currentNode("clarify")
                .projectPaths("[\"/repos/hisi\"]")
                .createdAt(1797262600L).updatedAt(1797263825L)
                .build();
    }

    @Test
    @DisplayName("真实会话：影响分析、实现方案、校验结论三个小节都有可读内容，没有事件原始 JSON")
    void rendersEveryStageFromTheRealSession() {
        String md = RamSessionMarkdownExporter.render(session(SessionStatus.DONE), events, objectMapper);

        assertThat(md).startsWith("# 需求分析报告\n");
        assertThat(md).contains("| 发起人 | zhangsan |");
        assertThat(md).contains("| 状态 | 已完成 |");
        assertThat(md).contains("| 当前节点 | 校验（verify） |");
        assertThat(section(md, "## 需求描述")).contains("设置页保存的配置在重启后不生效");

        String clarify = section(md, "## 需求澄清");
        assertThat(clarify).contains("这次分析没有向决策人提问").contains("AC1：").contains("**必须满足**");

        String impact = section(md, "## 影响分析");
        assertThat(impact)
                .contains("### 需要修改的方法")
                .contains("| `SettingsController#resolveConfigPath` | （未填写说明） |")
                // 真机数据里，驳回后重做的那一版三个入口全成了「未标注，默认间接」（F08 修的就是这个）；导出件如实呈现
                .contains("### 直接受影响的入口（0 个）")
                .contains("### 间接受影响的入口（3 个）")
                .contains("未标注，默认间接")
                .contains("风险等级：低")
                // 影响分析被人驳回过一次，这一版是对意见的重做
                .contains("### 这一份是对驳回意见的重做")
                .contains("驳回：影响分析漏了三点")
                .contains("对意见的回应：这一版没有写明");

        String implement = section(md, "## 实现方案");
        assertThat(implement)
                .contains("Step1.")
                .contains("Step6.")
                .contains("### 验收标准与实现步骤的对应")
                .contains("| AC1：")
                .contains("Step2：")
                .contains("### 接口变化（3 项）");

        String verify = section(md, "## 校验结论");
        assertThat(verify)
                .contains("**结论：未通过**")
                .contains("| 验收标准都有步骤覆盖 | 未通过 |")
                .contains("### 阻塞项（5 条）")
                .contains("AC not addressed");

        // 人工确认记录
        assertThat(section(md, "## 人工确认记录")).contains("| 影响分析（impact） | 驳回 |");

        // 不是事件的原始 JSON
        assertThat(md.lines().filter(line -> line.startsWith("{\"")).toList()).isEmpty();
        assertThat(md).doesNotContain("inputsHash").doesNotContain("idempotencyKey");
        assertNoEmptyHeadings(md);
    }

    @Test
    @DisplayName("停在 verify 的人工门上：当前节点是 verify，校验结论里写明在等决策人处理")
    void currentNodeAndVerifyNoteFollowTheGateState() {
        List<AgentEvent> gated = new ArrayList<>(events);
        gated.add(AgentEvent.builder().sessionId(7L).seq(15L).type(EventType.HITL_REQ).payload(objectMapper.createObjectNode()
                .put("nodeName", "verify").put("kind", "verify_rework").put("title", "校验未通过，需要返工")
                .toString()).build());

        String md = RamSessionMarkdownExporter.render(session(SessionStatus.WAITING_HITL), gated, objectMapper);

        assertThat(md).contains("| 状态 | 等待人工确认 |").contains("| 当前节点 | 校验（verify） |");
        assertThat(section(md, "## 校验结论")).contains("当前停在人工确认");
    }

    @Test
    @DisplayName("运行中：最后一个出结果的是影响分析，当前节点是实现方案")
    void runningSessionPointsAtTheNextNode() {
        String node = RamSessionMarkdownExporter.currentNodeOf(events.subList(0, 5), SessionStatus.RUNNING, objectMapper);

        assertThat(node).isEqualTo("implement");
        assertThat(RamSessionMarkdownExporter.currentNodeOf(events.subList(0, 5), SessionStatus.DONE, objectMapper))
                .isEqualTo("impact");
        assertThat(RamSessionMarkdownExporter.currentNodeOf(List.of(), SessionStatus.RUNNING, objectMapper))
                .isEqualTo("clarify");
    }

    @Test
    @DisplayName("空会话：每个小节都有说明文字，没有空标题，也不抛异常")
    void emptySessionStillReadsWell() {
        AgentSession fresh = AgentSession.newRunning("lisi", com.huawei.hisi.ram.model.SessionType.DEMAND);

        String md = RamSessionMarkdownExporter.render(fresh, List.of(), objectMapper);

        assertThat(md).contains("| 发起人 | lisi |").contains("| 当前节点 | 需求澄清（clarify） |");
        assertThat(section(md, "## 影响分析")).contains("还没有产出结果");
        assertThat(section(md, "## 校验结论")).contains("还没有产出结果");
        assertNoEmptyHeadings(md);
    }

    @Test
    @DisplayName("验收标准与步骤的编号能对回原文；对不上时原样保留")
    void numbersResolveBackToTheOriginalText() {
        List<String> acs = List.of("标准一", "标准二");
        List<String> steps = List.of("步骤一", "步骤二", "步骤三");

        assertThat(RamSessionMarkdownExporter.criteriaText("AC2", acs)).isEqualTo("AC2：标准二");
        assertThat(RamSessionMarkdownExporter.criteriaText("AC9", acs)).isEqualTo("AC9");
        assertThat(RamSessionMarkdownExporter.criteriaText("自定义", acs)).isEqualTo("自定义");
        assertThat(RamSessionMarkdownExporter.stepRefs(List.of("Step2", "Step3"), steps))
                .isEqualTo("Step2：步骤二；Step3：步骤三");
        assertThat(RamSessionMarkdownExporter.stepRefs(List.of("全部"), steps)).isEqualTo("全部");
    }

    /** 从一级小标题到下一个一级小标题之间的内容。 */
    private static String section(String md, String heading) {
        int start = md.indexOf("\n" + heading + "\n");
        assertThat(start).as("导出件里要有小标题 " + heading).isGreaterThanOrEqualTo(0);
        int end = md.indexOf("\n## ", start + 1);
        return md.substring(start, end < 0 ? md.length() : end);
    }

    /**
     * 任何小标题下面都不能紧跟同级或更高级的标题、也不能直接结束。
     * 上级标题下面跟子小节是正常结构，不算空。
     */
    private static void assertNoEmptyHeadings(String md) {
        List<String> lines = md.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).startsWith("#")) {
                continue;
            }
            int j = i + 1;
            while (j < lines.size() && lines.get(j).isBlank()) {
                j++;
            }
            assertThat(j).as("标题下面没有内容: " + lines.get(i)).isLessThan(lines.size());
            String next = lines.get(j);
            assertThat(next.startsWith("#") && level(next) <= level(lines.get(i)))
                    .as("标题下面紧跟另一个标题: " + lines.get(i)).isFalse();
        }
    }

    private static int level(String line) {
        int level = 0;
        while (level < line.length() && line.charAt(level) == '#') {
            level++;
        }
        return level;
    }
}
