package com.huawei.hisi.mergeanalysis.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 回归建议去重（F09）：纯函数，不依赖 Spring、不依赖模型，也不做主题分类。
 *
 * <p>以前每一批各自生成建议、原样拼接，同一件事换个说法就重复四五遍。这里只用确定性的文本办法：
 * <ol>
 *   <li><b>完全相同</b>：去掉序号、项目符号、空白和标点差异（{@link #normalize}）之后一样的，只留一条；</li>
 *   <li><b>相近</b>：规范化之后字符二元组的 Dice 相似度 ≥ {@link #NEAR_THRESHOLD}，或一条被另一条完整包含，
 *       算同一条；保留覆盖面最广的措辞（规范化后最长的那条；一样长取先出现的）；</li>
 *   <li><b>上限</b>：同一个入口上最多 {@link #MAX_PER_ENTRY} 条（按建议里提到的入口编号算），
 *       总数最多 {@link #MAX_TOTAL} 条；超出的略去并计数。</li>
 * </ol>
 * 同一批里和不同批之间一视同仁：所有批的建议按出现顺序一起过一遍。结果按首次出现的先后排列，可复现。
 */
final class RegressionSuggestions {

    private RegressionSuggestions() {
    }

    /**
     * 总数的安全上限。只是防模型跑题时一次吐出几百条，不是为了让列表变短：
     * 拿真机那次的 61 条建议试算，没有一对能合并（两两最大相近度 0.497），这种情况下按总数截断只会把不重复的建议砍掉。
     * 平时到不了（提示词要求每批最多 5 条，要 40 批以上才碰得到）。
     */
    static final int MAX_TOTAL = 200;
    /** 同一个入口上最多留这么多条建议：一条入口的回归要点通常就两三条，再多基本是重复。 */
    static final int MAX_PER_ENTRY = 3;
    /**
     * 相近的阈值。说明里要的是确定性的办法、不做主题分类，所以只认「换个写法的同一条」：
     * 人工构造的换说法样例（「验证数据库 schema 迁移脚本在升级链路中可重复执行」和
     * 「检查数据库 schema 迁移脚本在升级链路中的可重复执行性」）在 0.8 上下。
     * 真机那次的 61 条里两两最大相近度只有 0.497——里面「认证」「schema 迁移」这类各说各话题的条目，
     * 字面上差得很远，靠文本相近度合并不了（那需要主题归类，不在这里做）。
     */
    static final double NEAR_THRESHOLD = 0.8;
    /** 一条被另一条完整包含、并且短的那条至少有这么长，才算相近（太短的片段谁都能包含）。 */
    static final int CONTAIN_MIN_LEN = 6;

    /** 一条建议：原文 + 它提到的入口（nodeId；没提到任何入口时为空集）。 */
    record Suggestion(String text, Set<String> entryIds) {
        static Suggestion of(String text, Set<String> entryIds) {
            return new Suggestion(text, entryIds == null ? Set.of() : Set.copyOf(entryIds));
        }
    }

    /** 去重结果：留下的建议（按首次出现的先后）和各步略去的条数。 */
    record Outcome(List<String> kept, int mergedAway, int droppedByEntryCap, int droppedByTotalCap) {
    }

    // 序号 / 项目符号：「1.」「1、」「1)」「(1)」「①」「第一条」「-」「*」「•」「#」
    private static final Pattern LEADING_MARKER = Pattern.compile(
            "^(?:[-*•·▪◦‣—–#]+\\s*"
                    + "|(?:第)?[0-9０-９一二三四五六七八九十]+(?:[、.．)）]|条)\\s*"
                    + "|[（(][0-9０-９]+[)）]\\s*"
                    + "|[①-⑳]\\s*)");

    /**
     * 文本规范化：去掉开头的序号 / 项目符号；全角字符转半角、字母转小写；去掉所有空白和标点，只留字母和数字。
     * 中日韩文字算字母，保留。
     */
    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String s = text.strip();
        for (int i = 0; i < 4; i++) {
            String stripped = LEADING_MARKER.matcher(s).replaceFirst("").strip();
            if (stripped.equals(s)) {
                break;
            }
            s = stripped;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            cp = toHalfWidth(cp);
            if (Character.isLetterOrDigit(cp)) {
                sb.appendCodePoint(Character.toLowerCase(cp));
            }
        }
        return sb.toString();
    }

    /** 全角的 ASCII 区（！-～）转半角，全角空格转普通空格。 */
    private static int toHalfWidth(int cp) {
        if (cp >= 0xFF01 && cp <= 0xFF5E) {
            return cp - 0xFEE0;
        }
        if (cp == 0x3000) {
            return ' ';
        }
        return cp;
    }

    /** 两条规范化文本的相近程度：0 到 1；完全相同或互相包含是 1，否则是字符二元组的 Dice 系数。 */
    static double similarity(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) {
            return a.equals(b) ? 1.0 : 0.0;
        }
        if (a.equals(b)) {
            return 1.0;
        }
        if ((a.contains(b) && b.length() >= CONTAIN_MIN_LEN) || (b.contains(a) && a.length() >= CONTAIN_MIN_LEN)) {
            return 1.0;
        }
        Map<String, Integer> left = grams(a);
        Map<String, Integer> right = grams(b);
        int leftTotal = 0;
        int rightTotal = 0;
        int common = 0;
        for (int n : left.values()) {
            leftTotal += n;
        }
        for (int n : right.values()) {
            rightTotal += n;
        }
        for (Map.Entry<String, Integer> e : left.entrySet()) {
            Integer n = right.get(e.getKey());
            if (n != null) {
                common += Math.min(e.getValue(), n);
            }
        }
        return (double) (2 * common) / (double) (leftTotal + rightTotal);
    }

    /** 字符二元组（相邻两个字符）；只有一个字符时用它自己。 */
    private static Map<String, Integer> grams(String s) {
        int[] cps = s.codePoints().toArray();
        Map<String, Integer> out = new HashMap<>();
        int width = cps.length >= 2 ? 2 : 1;
        for (int i = 0; i + width <= cps.length; i++) {
            out.merge(new String(cps, i, width), 1, Integer::sum);
        }
        return out;
    }

    /**
     * 去重。输入按出现顺序（批号从小到大），输出按首次出现的先后。
     */
    static Outcome dedupe(List<Suggestion> raw) {
        // 一个簇：保留下来的那条（覆盖面最广的措辞）+ 簇里所有建议提到的入口
        class Cluster {
            Suggestion kept;
            final Set<String> entries = new LinkedHashSet<>();
        }
        List<Cluster> clusters = new ArrayList<>();
        Map<String, Integer> byNorm = new HashMap<>();
        int mergedAway = 0;
        for (Suggestion s : raw) {
            if (s == null || s.text() == null || s.text().isBlank()) {
                continue;
            }
            String norm = normalize(s.text());
            if (norm.isEmpty()) {
                continue;
            }
            Cluster hit = null;
            Integer exact = byNorm.get(norm);
            if (exact != null) {
                hit = clusters.get(exact);
            } else {
                // 先和已经有的代表逐个比，相近的归进第一个对上的簇
                for (Cluster c : clusters) {
                    if (similarity(norm, normalize(c.kept.text())) >= NEAR_THRESHOLD) {
                        hit = c;
                        break;
                    }
                }
            }
            if (hit != null) {
                mergedAway++;
                hit.entries.addAll(s.entryIds());
                // 覆盖面最广：规范化后更长的留下；一样长留原文更短的那个（不带序号、项目符号的那种写法）；
                // 还是一样就不动（先出现的优先）
                int keptLength = normalize(hit.kept.text()).length();
                if (norm.length() > keptLength
                        || (norm.length() == keptLength && s.text().length() < hit.kept.text().length())) {
                    hit.kept = s;
                    byNorm.put(norm, clusters.indexOf(hit));
                }
            } else {
                Cluster c = new Cluster();
                c.kept = s;
                c.entries.addAll(s.entryIds());
                clusters.add(c);
                byNorm.put(norm, clusters.size() - 1);
            }
        }

        // 上限：先按入口，再按总数
        Map<String, Integer> perEntry = new LinkedHashMap<>();
        List<String> kept = new ArrayList<>();
        int droppedByEntryCap = 0;
        List<Cluster> survived = new ArrayList<>();
        for (Cluster c : clusters) {
            boolean over = false;
            for (String entry : c.entries) {
                if (perEntry.getOrDefault(entry, 0) >= MAX_PER_ENTRY) {
                    over = true;
                    break;
                }
            }
            if (over) {
                droppedByEntryCap++;
                continue;
            }
            survived.add(c);
            for (String entry : c.entries) {
                perEntry.merge(entry, 1, Integer::sum);
            }
        }
        int droppedByTotalCap = Math.max(0, survived.size() - MAX_TOTAL);
        for (int i = 0; i < survived.size() - droppedByTotalCap; i++) {
            kept.add(survived.get(i).kept.text());
        }
        return new Outcome(List.copyOf(kept), mergedAway, droppedByEntryCap, droppedByTotalCap);
    }
}
