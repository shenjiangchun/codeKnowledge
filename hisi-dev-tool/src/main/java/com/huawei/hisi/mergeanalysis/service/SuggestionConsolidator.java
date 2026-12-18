package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回归建议按主题归并。
 *
 * <p>各批入口点的建议是并发生成的，同一件事会在不同批里换着说法出现。文本相似度解决不了这种重复
 * （真机一次 61 条建议，两两最大相近度只有 0.497，一条也合并不了），所以所有批次出完后再调一次模型：
 * 按主题分组，意思相近的合成一条。
 *
 * <p>只做归并：不新增建议、不丢具体信息。下面任何一种情况都保留归并前的清单——
 * 模型调用失败、回的不是约定格式、合出来的条数反而不降、
 * 或者原有建议里有太多条在新清单里找不到对应（等于被模型吞掉了）。
 */
@Slf4j
class SuggestionConsolidator {

    /** 不到这么多条不做归并：条数少的时候重复不明显，不值得多调一次模型 */
    static final int MIN_SUGGESTIONS = 10;
    /** 最多分几个主题 */
    static final int MAX_TOPICS = 8;
    /** 原有建议里至少这个比例能在新清单里找到对应，否则认为模型把内容吞了 */
    static final double MIN_COVERAGE = 0.7;
    /** 送去归并的条数上限：再多时前面的送去归并，其余原样留在清单末尾 */
    static final int MAX_INPUT = 120;
    private static final int MAX_OUTPUT_TOKENS = 8192;

    private static final String SYSTEM_PROMPT = """
            你是代码合并分析的收尾助手。输入是一次分析里各批接口分别给出的补充回归建议——因为各批是分开写的，
            同一件事会在多条建议里换着说法重复出现（比如 7 条都提「认证」，措辞各不相同）。
            请把它们按主题归并。只做归并，不做总结：
            1. 意思相同或相近的建议必须合成一条，把各条里的具体信息（接口路径、类名、场景、要验证的点）全部保留在这一条里，
               宁可这条长一点，也不能丢信息
            2. 不新增任何原来没有的建议或结论；也不能把不同主题硬并成一条
            3. 归并后的总条数必须少于原来的条数——这是硬性要求；确实完全没有重复时，才允许原样返回并说明理由
            4. 最多分 %d 个主题，主题名 2 到 10 个字；相关的、重要的排前面
            5. 每个主题的 suggestions 里：同一主题下合并过的写合并后的一条（几条合并成一条，不是原样列几条）
            输出纯 JSON（不要 markdown 包装），格式：
            {
              "topics": [
                {"topic": "主题名", "suggestions": ["建议", "建议"]}
              ]
            }
            """.formatted(MAX_TOPICS);

    /** 接口路径、类名、字段名这类标识符：一条建议被并进另一条时，标识符应该跟着过去 */
    private static final Pattern ASCII_ANCHOR = Pattern.compile("[A-Za-z][A-Za-z0-9_./{}\\-]{3,}");
    private static final Pattern CJK_CHAR = Pattern.compile("[\\u4e00-\\u9fff]");
    /** 差不多每条建议都有的词，拿它们判断「说的是不是同一件事」没有区分度 */
    private static final Set<String> STOP_BIGRAMS = Set.of(
            "回归", "建议", "确保", "验证", "接口", "确认", "检查", "进行", "相关", "功能", "场景", "情况",
            "测试", "用例", "数据", "正确", "异常", "需要", "以及", "是否", "各种", "所有", "新增", "修改");

    private final AgentLlmClient llm;

    SuggestionConsolidator(AgentLlmClient llm) {
        this.llm = llm;
    }

    /**
     * @param topics        归并后的分组（没有做或没成功时为空）
     * @param merged        最终的建议清单：归并成功时是各组的平铺，否则是原清单
     * @param before        归并之前的清单（没有做时为 null）
     * @param note          给人看的一句说明
     */
    record Result(List<TestScopeResult.SuggestionTopic> topics, List<String> merged, List<String> before, String note) {
        boolean applied() {
            return !topics.isEmpty();
        }
    }

    Result consolidate(List<String> suggestions) {
        List<String> before = suggestions == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(suggestions));
        if (before.size() < MIN_SUGGESTIONS) {
            return new Result(List.of(), before, null, "条数不到 " + MIN_SUGGESTIONS + " 条，没有做主题归并");
        }
        List<String> sent = new ArrayList<>(before.subList(0, Math.min(MAX_INPUT, before.size())));
        List<String> rest = new ArrayList<>(before.subList(sent.size(), before.size()));
        try {
            Map<String, Object> response = llm.completeJson(SYSTEM_PROMPT, userPrompt(sent), MAX_OUTPUT_TOKENS);
            List<TestScopeResult.SuggestionTopic> topics = parse(response);
            if (topics.isEmpty()) {
                return failed(before, "模型没有给出可用的归并结果");
            }
            List<String> merged = flat(topics);
            if (merged.size() >= sent.size()) {
                return failed(before, "归并后的条数没有减少");
            }
            double coverage = coverage(sent, merged);
            if (coverage < MIN_COVERAGE) {
                return failed(before, String.format(Locale.ROOT, "原有建议只有 %.0f%% 能在归并结果里找到对应",
                        coverage * 100));
            }
            List<String> all = new ArrayList<>(merged);
            all.addAll(rest);
            return new Result(topics, all, before, String.format(Locale.ROOT, "已由模型按主题归并：%d 条 → %d 条（%d 个主题）",
                    before.size(), all.size(), topics.size()));
        } catch (Exception e) {
            log.warn("[TestScope] suggestion consolidation failed, keeping the list as it was: {}", e.getMessage());
            return failed(before, "模型归并没有成功");
        }
    }

    private static Result failed(List<String> before, String why) {
        return new Result(List.of(), before, before, why + "，保留归并前的清单");
    }

    static String userPrompt(List<String> suggestions) {
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(suggestions.size()).append(" 条建议：\n");
        for (int i = 0; i < suggestions.size(); i++) {
            sb.append(i + 1).append(". ").append(suggestions.get(i)).append('\n');
        }
        return sb.toString();
    }

    /** 模型回的 {@code {"topics":[{"topic":"…","suggestions":["…"]}]}}；主题名缺了归到「其他」，空串、重复的条目丢掉。 */
    @SuppressWarnings("unchecked")
    static List<TestScopeResult.SuggestionTopic> parse(Map<String, Object> response) {
        List<TestScopeResult.SuggestionTopic> topics = new ArrayList<>();
        if (response == null || !(response.get("topics") instanceof List<?> list)) {
            return topics;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || topics.size() >= MAX_TOPICS) continue;
            Map<String, Object> topicMap = (Map<String, Object>) m;
            Object topicObj = topicMap.get("topic");
            String topic = topicObj == null ? "" : String.valueOf(topicObj).trim();
            List<String> items = new ArrayList<>();
            if (topicMap.get("suggestions") instanceof List<?> sugList) {
                for (Object s : sugList) {
                    if (s == null) continue;
                    String text = String.valueOf(s).trim();
                    if (!text.isEmpty() && seen.add(text)) {
                        items.add(text);
                    }
                }
            }
            if (!items.isEmpty()) {
                topics.add(TestScopeResult.SuggestionTopic.builder()
                        .topic(topic.isEmpty() ? "其他" : topic).suggestions(items).build());
            }
        }
        return topics;
    }

    private static List<String> flat(List<TestScopeResult.SuggestionTopic> topics) {
        List<String> out = new ArrayList<>();
        for (TestScopeResult.SuggestionTopic t : topics) {
            out.addAll(t.getSuggestions());
        }
        return out;
    }

    /**
     * 原有建议里有多大比例能在新清单里找到对应：两条建议共用一个标识符（接口路径、类名…），
     * 或者共用至少 3 个不常见的汉字词组，就算说的还是那件事。
     */
    static double coverage(List<String> before, List<String> merged) {
        if (before.isEmpty()) {
            return 1;
        }
        Set<String> anchors = new LinkedHashSet<>();
        List<Set<String>> bigramSets = new ArrayList<>();
        for (String s : merged) {
            anchors.addAll(asciiAnchors(s));
            bigramSets.add(bigrams(s));
        }
        int found = 0;
        for (String s : before) {
            boolean hit = false;
            for (String a : asciiAnchors(s)) {
                if (anchors.contains(a)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                Set<String> mine = bigrams(s);
                for (Set<String> other : bigramSets) {
                    int shared = 0;
                    for (String b : mine) {
                        if (other.contains(b) && ++shared >= 3) {
                            hit = true;
                            break;
                        }
                    }
                    if (hit) break;
                }
            }
            if (hit) {
                found++;
            }
        }
        return (double) found / before.size();
    }

    private static Set<String> asciiAnchors(String s) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = ASCII_ANCHOR.matcher(s);
        while (m.find()) {
            out.add(m.group().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /** 相邻两个汉字组成的词组（去掉标点、空格和英文之后），去掉差不多每条建议都有的 */
    private static Set<String> bigrams(String s) {
        StringBuilder cjk = new StringBuilder();
        Matcher m = CJK_CHAR.matcher(s);
        while (m.find()) {
            cjk.append(m.group());
        }
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i + 1 < cjk.length(); i++) {
            String bg = cjk.substring(i, i + 2);
            if (!STOP_BIGRAMS.contains(bg)) {
                out.add(bg);
            }
        }
        return out;
    }
}
