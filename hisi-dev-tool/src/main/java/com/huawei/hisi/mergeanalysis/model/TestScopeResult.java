package com.huawei.hisi.mergeanalysis.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 测试范围。需要能被 Jackson 反序列化（节点重跑时从事件表读回），原因见 {@link DiffResult}。
 *
 * <p>覆盖对账字段：{@code totalEntryCount} 是受影响入口总数，{@code coveredEntryCount} 是出现在至少一个测试组里的入口数，
 * 两者必须相等——生成流程按入口逐个校验，缺的补一轮，仍缺的按「每入口一条冒烟用例」兜底，不丢入口。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TestScopeResult {
    private List<TestCaseGroup> groups;
    private List<String> regressionSuggestions;
    private int totalEntryCount;
    private int coveredEntryCount;
    private int batchCount;
    /** 受影响入口里属于别的微服务的个数 */
    private int crossServiceEntryCount;
    /** 模型没覆盖、按冒烟用例兜底的入口数 */
    private int degradedEntryCount;
    // ─────────── F09 新增，只增不改；旧事件里是 0 ───────────
    /** 去重之前各批给出的回归建议总条数 */
    private int rawSuggestionCount;
    /** 其中和别的建议相同或相近、被合并掉的条数 */
    private int mergedSuggestionCount;
    /** 去重之后因为超过上限（每个入口 / 总数）略去的条数 */
    private int droppedSuggestionCount;
    // ─────────── 回归建议按主题归并（后补，只增不改；旧事件里是 null / false）───────────
    /** 归并成功后的分组：{@code regressionSuggestions} 是这些组平铺开来的清单。归并没做或没成功时为空 */
    private List<SuggestionTopic> suggestionTopics;
    /** 归并之前的建议清单（文本去重之后）；归并没做时为 null */
    private List<String> suggestionsBeforeConsolidation;
    /** 归并是否真的做了并且成功 */
    private boolean suggestionsConsolidated;
    /** 给人看的一句说明：已由模型按主题归并：N 条 → M 条；没做 / 没成功时写原因 */
    private String suggestionConsolidationNote;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SuggestionTopic {
        /** 主题名 */
        private String topic;
        /** 这个主题下的建议（意思相近的已经合成一条） */
        private List<String> suggestions;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TestCaseGroup {
        private String entryPointName;
        private String urlPattern;
        private String urlRoot;
        /** 这一组所属的微服务（跨服务时不同服务的入口不混在一组） */
        private String serviceName;
        private int coveredEntryCount;
        private String coveredMethods;
        /** 这一组覆盖的入口：nodeId 列表（与受影响入口逐个对应，导出与核对用） */
        private List<String> coveredEntryIds;
        /** 模型没覆盖、按冒烟用例兜底生成的组 */
        private boolean degraded;
        private String riskLevel;
        private List<TestCase> testCases;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TestCase {
        private String description;
        private String riskLevel;
        private String reason;
    }
}
