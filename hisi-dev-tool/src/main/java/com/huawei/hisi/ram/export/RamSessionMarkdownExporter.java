package com.huawei.hisi.ram.export;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 需求分析会话导出成可读的 Markdown：各节点的结果渲染成章节，不打印事件的原始 JSON。
 *
 * <p>结果全部从事件里取（检查点、人工门记录、澄清问答），当前节点按会话状态和事件推断，
 * 发起人取会话行上记下的用户。2026-12-14 真机实测：以前的导出件结果区只有对象 toString、
 * 校验结论显示「-」、用户一律是 anonymous、当前节点一直是 clarify。
 */
public final class RamSessionMarkdownExporter {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    /** 需求分析各节点的先后顺序（当前节点推断用）。 */
    private static final List<String> NODE_ORDER = List.of("clarify", "impact", "implement", "verify", "tech_plan");
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    /** 事件解析后的样子；payload 解析不了时是空对象（不展示原文）。 */
    private record Ev(EventType type, Map<String, Object> payload) {
        String nodeName() {
            return payload.get("nodeName") instanceof String s ? s : null;
        }
    }

    private RamSessionMarkdownExporter() {
    }

    public static String render(AgentSession session, List<AgentEvent> events, ObjectMapper objectMapper) {
        List<Ev> timeline = parse(events, objectMapper);
        SessionStatus status = session == null ? null : session.getStatus();
        Map<String, Map<String, Object>> outputs = latestOutputs(timeline);

        StringBuilder md = new StringBuilder();
        md.append("# 需求分析报告\n\n");

        md.append("## 基本信息\n\n");
        md.append("| 项目 | 内容 |\n|---|---|\n");
        row(md, "会话", session == null || session.getUuid() == null ? "-" : session.getUuid());
        row(md, "发起人", initiatorOf(session));
        row(md, "状态", statusLabel(status));
        row(md, "当前节点", nodeLabel(currentNodeOf(timeline, status)));
        if (session != null && session.getProjectPaths() != null && !session.getProjectPaths().isBlank()) {
            row(md, "项目路径", plainPaths(session.getProjectPaths(), objectMapper));
        }
        row(md, "创建时间", time(session == null ? 0 : session.getCreatedAt()));
        row(md, "最后更新", time(session == null ? 0 : session.getUpdatedAt()));
        md.append("\n");

        md.append("## 需求描述\n\n");
        String requirement = initialRequirement(timeline);
        if (requirement == null || requirement.isBlank()) {
            requirement = session == null ? null : session.getIntent();
        }
        md.append(requirement == null || requirement.isBlank() ? "（没有记录需求描述）" : requirement).append("\n\n");

        renderClarify(md, timeline, outputs);
        renderImpact(md, timeline, outputs);
        renderImplement(md, timeline, outputs);
        renderVerify(md, timeline, outputs);
        renderDecisions(md, timeline);
        return md.toString();
    }

    /**
     * 当前节点：按会话状态和事件推断。会话行上的 current_node 可能是旧的（老会话从不更新），以这里为准。
     */
    public static String currentNodeOf(List<AgentEvent> events, SessionStatus status, ObjectMapper objectMapper) {
        return currentNodeOf(parse(events, objectMapper), status);
    }

    static String currentNodeOf(List<Ev> timeline, SessionStatus status) {
        if (status == SessionStatus.WAITING_HITL || status == SessionStatus.WAITING_CONFIRM) {
            return orDefault(latestNode(timeline, EventType.HITL_REQ), () -> latestNode(timeline, EventType.CHECKPOINT));
        }
        if (status == SessionStatus.WAITING_CLARIFY) {
            return orDefault(latestNode(timeline, EventType.CLARIFY_REQ), () -> "clarify");
        }
        if (status == SessionStatus.FAILED) {
            String failed = orDefault(latestNode(timeline, EventType.ERROR), () -> latestNode(timeline, EventType.CHECKPOINT));
            return orDefault(failed, () -> "clarify");
        }
        if (status == SessionStatus.RUNNING) {
            // 正在跑的节点：有 NODE_START 还没有 NODE_COMPLETE
            String running = runningNode(timeline);
            if (running != null) {
                return running;
            }
        }
        String done = latestNode(timeline, EventType.CHECKPOINT);
        if (done == null) {
            return "clarify";
        }
        if (status != SessionStatus.RUNNING) {
            return done;
        }
        // 运行中但没有节点生命周期事件：最后一个出结果的节点的下一个
        int idx = NODE_ORDER.indexOf(done);
        return idx >= 0 && idx + 1 < NODE_ORDER.size() ? NODE_ORDER.get(idx + 1) : done;
    }

    // ─────────────────────── 各章节 ───────────────────────

    private static void renderClarify(StringBuilder md, List<Ev> timeline, Map<String, Map<String, Object>> outputs) {
        md.append("## 需求澄清\n\n");
        List<LinkedHashMap<String, String>> rounds = clarifyRounds(timeline);
        if (rounds.isEmpty()) {
            md.append("这次分析没有向决策人提问（需求描述足够明确，或澄清阶段还没走到提问）。\n");
        } else {
            for (int i = 0; i < rounds.size(); i++) {
                md.append("**第 ").append(i + 1).append(" 轮**\n\n");
                rounds.get(i).forEach((q, a) -> md.append("- 问：").append(q).append("\n  答：").append(a).append("\n"));
                md.append("\n");
            }
        }

        Map<String, Object> clarify = outputs.get("clarify");
        if (clarify == null) {
            md.append("\n澄清阶段还没有产出需求理解。\n\n");
            return;
        }
        renderRejection(md, timeline, "clarify", clarify);
        md.append("\n### 需求理解\n\n");
        md.append("**意图**：").append(text(clarify.get("intent"), "-")).append("\n\n");
        listSection(md, "验收标准", numbered(strings(clarify.get("acceptance_criteria")), "AC"));
        listSection(md, "目标模块", strings(clarify.get("target_modules")));
        listSection(md, "目标方法", strings(clarify.get("target_methods")));
        Map<String, Object> constraints = map(clarify.get("constraints"));
        if (!constraints.isEmpty()) {
            listSection(md, "必须满足", strings(constraints.get("must")));
            listSection(md, "不能违反", strings(constraints.get("must_not")));
        }
        if (has(clarify.get("code_analysis_summary"))) {
            md.append("**代码现状**：").append(clarify.get("code_analysis_summary")).append("\n\n");
        }
        responses(md, clarify);
    }

    private static void renderImpact(StringBuilder md, List<Ev> timeline, Map<String, Map<String, Object>> outputs) {
        md.append("## 影响分析\n\n");
        Map<String, Object> impact = outputs.get("impact");
        if (impact == null) {
            md.append("影响分析还没有产出结果。\n\n");
            return;
        }
        renderRejection(md, timeline, "impact", impact);

        md.append("### 需要修改的方法\n\n");
        List<Map<String, Object>> methods = maps(impact.get("methods_to_modify"));
        if (methods.isEmpty()) {
            md.append("没有识别出需要修改的方法。\n\n");
        } else {
            md.append("| # | 方法 | 说明 |\n|---|---|---|\n");
            int i = 1;
            for (Map<String, Object> m : methods) {
                md.append("| ").append(i++).append(" | `").append(cell(methodRef(m))).append("` | ")
                        .append(cell(text(m.get("reason"), "（未填写说明）"))).append(" |\n");
            }
            md.append("\n");
        }

        Map<String, Object> affected = map(impact.get("affected_entries"));
        renderEntries(md, "直接受影响的入口", maps(affected.get("direct")));
        renderEntries(md, "间接受影响的入口", maps(affected.get("indirect")));

        md.append("### 风险与校验\n\n");
        Map<String, Object> risk = map(impact.get("risk"));
        md.append("- 风险等级：").append(riskLabel(risk.get("level")));
        if (risk.get("score") != null) {
            md.append("（").append(risk.get("score")).append(" / 100）");
        }
        md.append("\n");
        Map<String, Object> validation = map(impact.get("validation"));
        md.append("- 影响分析的确定性校验：")
                .append(Boolean.FALSE.equals(validation.get("passed")) ? "未通过" : "通过").append("\n");
        for (String v : strings(validation.get("violations"))) {
            md.append("  - ").append(v).append("\n");
        }
        md.append("\n");
    }

    private static void renderEntries(StringBuilder md, String title, List<Map<String, Object>> entries) {
        md.append("### ").append(title).append("（").append(entries.size()).append(" 个）\n\n");
        if (entries.isEmpty()) {
            md.append("无。\n\n");
            return;
        }
        boolean deep = entries.stream().anyMatch(e -> has(e.get("business_function"))
                || has(e.get("impact_mechanism")) || has(e.get("change_behavior")));
        if (!deep) {
            md.append("| 入口 | 类型 | 理由 |\n|---|---|---|\n");
            for (Map<String, Object> e : entries) {
                md.append("| `").append(cell(methodRef(e))).append("` | ")
                        .append(cell(text(e.get("type"), "-"))).append(" | ")
                        .append(cell(text(e.get("reason"), "-"))).append(" |\n");
            }
        } else {
            // 深度分析的字段都比较长，用列表比七列的表格好读
            for (Map<String, Object> e : entries) {
                md.append("- `").append(cell(methodRef(e))).append("`（").append(cell(text(e.get("type"), "-")))
                        .append("，").append("DIRECT".equalsIgnoreCase(text(e.get("relevance"), "")) ? "直接相关" : "间接相关")
                        .append("）\n");
                md.append("  - 理由：").append(cell(text(e.get("reason"), "-"))).append("\n");
                detailLine(md, "业务功能", e.get("business_function"));
                detailLine(md, "影响机制", e.get("impact_mechanism"));
                detailLine(md, "行为变化", e.get("change_behavior"));
                detailLine(md, "调用路径", e.get("call_path"));
            }
        }
        md.append("\n");
    }

    private static void renderImplement(StringBuilder md, List<Ev> timeline, Map<String, Map<String, Object>> outputs) {
        md.append("## 实现方案\n\n");
        Map<String, Object> implement = outputs.get("implement");
        if (implement == null) {
            md.append("实现方案还没有产出结果。\n\n");
            return;
        }
        renderRejection(md, timeline, "implement", implement);

        Map<String, Object> biz = map(implement.get("biz_plan"));
        List<String> steps = strings(biz.get("steps"));
        md.append("### 实现步骤\n\n");
        if (steps.isEmpty()) {
            md.append("没有给出实现步骤。\n");
        } else {
            for (int i = 0; i < steps.size(); i++) {
                md.append("Step").append(i + 1).append(". ").append(steps.get(i)).append("\n");
            }
        }
        md.append("\n**数据流向**：").append(text(biz.get("data_flow"), "-")).append("\n\n");

        Map<String, Object> mapping = map(biz.get("acceptance_mapping"));
        if (mapping.isEmpty()) {
            mapping = map(implement.get("acceptance_mapping"));
        }
        md.append("### 验收标准与实现步骤的对应\n\n");
        if (mapping.isEmpty()) {
            md.append("实现方案没有给出「验收标准 → 步骤」的对应关系。\n\n");
        } else {
            List<String> acs = outputs.get("clarify") == null
                    ? List.of() : strings(outputs.get("clarify").get("acceptance_criteria"));
            md.append("| 验收标准 | 覆盖它的步骤 |\n|---|---|\n");
            for (Map.Entry<String, Object> entry : mapping.entrySet()) {
                md.append("| ").append(cell(criteriaText(entry.getKey(), acs))).append(" | ")
                        .append(cell(stepRefs(entry.getValue(), steps))).append(" |\n");
            }
            md.append("\n");
        }

        List<Map<String, Object>> apiChanges = maps(implement.get("api_changes"));
        md.append("### 接口变化（").append(apiChanges.size()).append(" 项）\n\n");
        if (apiChanges.isEmpty()) {
            md.append("无。\n\n");
        } else {
            md.append("| 接口 | 现在的行为 | 修改后的行为 | 涉及方法 |\n|---|---|---|---|\n");
            for (Map<String, Object> c : apiChanges) {
                md.append("| `").append(cell(text(c.get("endpoint"), "-"))).append("` | ")
                        .append(cell(text(c.get("current_behavior"), "-"))).append(" | ")
                        .append(cell(text(c.get("new_behavior"), "-"))).append(" | ")
                        .append(cell(text(c.get("method_ref"), "-"))).append(" |\n");
            }
            md.append("\n");
        }

        tableOrNone(md, "状态机 / 枚举变化", maps(implement.get("state_machine_changes")),
                new String[]{"enum_type", "old_values", "new_values", "migration_note"},
                new String[]{"枚举 / 状态类型", "原有取值", "新取值", "迁移说明"});
        tableOrNone(md, "数据模型变化", maps(implement.get("data_model_changes")),
                new String[]{"entity", "field", "change_type", "detail"},
                new String[]{"实体", "字段", "变更类型", "说明"});
        tableOrNone(md, "配置变化", maps(implement.get("config_changes")),
                new String[]{"key", "old_value", "new_value"},
                new String[]{"配置项", "原值", "新值"});

        responses(md, implement);
    }

    private static void renderVerify(StringBuilder md, List<Ev> timeline, Map<String, Map<String, Object>> outputs) {
        md.append("## 校验结论\n\n");
        Map<String, Object> verify = outputs.get("verify");
        if (verify == null) {
            md.append("校验阶段还没有产出结果。\n\n");
            return;
        }
        boolean pass = Boolean.TRUE.equals(verify.get("pass"));
        md.append("**结论：").append(pass ? "通过" : "未通过").append("**\n\n");

        if (!pass) {
            boolean reworked = timeline.stream().anyMatch(ev -> ev.type() == EventType.HITL_RES
                    && "implement".equals(ev.nodeName()) && Boolean.TRUE.equals(ev.payload().get("auto")));
            if (reworked) {
                md.append("校验没通过后，已自动把实现方案重做一次；下面是重做之后的结论。\n\n");
            }
            Ev gate = latestGateAfterCheckpoint(timeline, "verify");
            if (gate == null) {
                md.append("校验结论还没有经过决策人处理。\n\n");
            } else if (gate.type() == EventType.HITL_REQ) {
                md.append("当前停在人工确认：等待决策人确认接受这些阻塞项，或修改方案后重跑。\n\n");
            } else if ("reject".equals(gate.payload().get("action"))) {
                md.append("决策人驳回了方案，等待重做后再次校验。\n\n");
            } else {
                md.append("决策人已确认接受以下阻塞项。\n\n");
            }
        }

        md.append("| 检查项 | 结果 | 说明 |\n|---|---|---|\n");
        for (Map<String, Object> c : maps(verify.get("checks"))) {
            md.append("| ").append(cell(checkLabel(text(c.get("name"), "-")))).append(" | ")
                    .append(Boolean.FALSE.equals(c.get("passed")) ? "未通过" : "通过").append(" | ")
                    .append(cell(text(c.get("detail"), "-"))).append(" |\n");
        }
        md.append("\n");

        List<String> blockers = strings(verify.get("blockers"));
        md.append("### 阻塞项（").append(blockers.size()).append(" 条）\n\n");
        if (blockers.isEmpty()) {
            md.append("无。\n\n");
        } else {
            for (int i = 0; i < blockers.size(); i++) {
                md.append(i + 1).append(". ").append(blockers.get(i)).append("\n");
            }
            md.append("\n");
        }
    }

    /** 人工门的每一次决定，按时间顺序。 */
    private static void renderDecisions(StringBuilder md, List<Ev> timeline) {
        md.append("## 人工确认记录\n\n");
        boolean any = false;
        for (Ev ev : timeline) {
            if (ev.type() != EventType.HITL_RES) {
                continue;
            }
            if (!any) {
                md.append("| 节点 | 决定 | 意见 |\n|---|---|---|\n");
                any = true;
            }
            boolean auto = Boolean.TRUE.equals(ev.payload().get("auto"));
            String decision = switch (text(ev.payload().get("action"), "")) {
                case "approve" -> "批准";
                case "reject" -> auto ? "驳回（校验门自动发出，意见是校验的阻塞项）" : "驳回";
                case "edit" -> "编辑后提交";
                default -> text(ev.payload().get("action"), "-");
            };
            md.append("| ").append(cell(nodeLabel(ev.nodeName()))).append(" | ").append(cell(decision)).append(" | ")
                    .append(cell(text(ev.payload().get("feedback"), "-"))).append(" |\n");
        }
        if (!any) {
            md.append("没有人工确认记录。\n");
        }
        md.append("\n");
    }

    /**
     * 这一份结果是因为哪次驳回重做的：节点最近一份检查点之前、上一份检查点之后的那次驳回。
     * 有就写出意见原文和这一版对意见的逐条回应。
     */
    private static void renderRejection(StringBuilder md, List<Ev> timeline, String node, Map<String, Object> output) {
        Map<String, Object> answered = null;
        Map<String, Object> pending = null;
        for (Ev ev : timeline) {
            if (!node.equals(ev.nodeName())) {
                continue;
            }
            if (ev.type() == EventType.HITL_RES) {
                // 驳回之后下一次出检查点，就是对这次驳回的重做；批准之后的不算
                pending = "reject".equals(ev.payload().get("action")) ? ev.payload() : null;
            } else if (ev.type() == EventType.CHECKPOINT) {
                answered = pending;
                pending = null;
            }
        }
        if (answered == null) {
            return;
        }
        md.append("### 这一份是对驳回意见的重做\n\n");
        md.append("驳回意见：\n\n");
        for (String line : text(answered.get("feedback"), "-").split("\n")) {
            md.append("> ").append(line).append("\n");
        }
        md.append("\n");
        responses(md, output);
    }

    private static void responses(StringBuilder md, Map<String, Object> output) {
        List<String> list = strings(output.get("feedback_responses"));
        md.append(list.isEmpty() ? "对意见的回应：这一版没有写明。\n\n" : "对意见的逐条回应：\n\n");
        for (int i = 0; i < list.size(); i++) {
            md.append(i + 1).append(". ").append(list.get(i)).append("\n");
        }
        if (!list.isEmpty()) {
            md.append("\n");
        }
    }

    // ─────────────────────── 取数 ───────────────────────

    private static List<Ev> parse(List<AgentEvent> events, ObjectMapper objectMapper) {
        List<Ev> out = new ArrayList<>();
        if (events == null) {
            return out;
        }
        for (AgentEvent ev : events) {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (ev.getType() != null && ev.getPayload() != null && !ev.getPayload().isBlank()) {
                try {
                    payload = objectMapper.readValue(ev.getPayload(), MAP_TYPE);
                } catch (Exception e) {
                    // 解析不了的 payload 不展示原文
                }
            }
            if (ev.getType() != null) {
                out.add(new Ev(ev.getType(), payload == null ? new LinkedHashMap<>() : payload));
            }
        }
        return out;
    }

    /** 每个节点最新一份检查点的输出。 */
    private static Map<String, Map<String, Object>> latestOutputs(List<Ev> timeline) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Ev ev : timeline) {
            if (ev.type() == EventType.CHECKPOINT && ev.nodeName() != null
                    && ev.payload().get("output") instanceof Map<?, ?> m) {
                out.put(ev.nodeName(), map(m));
            }
        }
        return out;
    }

    /** 澄清问答：按 CLARIFY_REQ → CLARIFY_RES 配对，每轮是有序的「问题 → 回答」。 */
    static List<LinkedHashMap<String, String>> clarifyRounds(List<Ev> timeline) {
        List<LinkedHashMap<String, String>> rounds = new ArrayList<>();
        List<String> pending = null;
        for (Ev ev : timeline) {
            if (ev.type() == EventType.CLARIFY_REQ) {
                pending = strings(ev.payload().get("questions"));
            } else if (ev.type() == EventType.CLARIFY_RES && pending != null) {
                Map<String, Object> answers = map(ev.payload().get("answers"));
                LinkedHashMap<String, String> round = new LinkedHashMap<>();
                for (String q : pending) {
                    Object a = answers.get(q);
                    round.put(q, a == null ? "（未回答）" : String.valueOf(a));
                }
                rounds.add(round);
                pending = null;
            }
        }
        return rounds;
    }

    private static String initialRequirement(List<Ev> timeline) {
        for (Ev ev : timeline) {
            if (ev.type() != EventType.USER_MSG) {
                continue;
            }
            Map<String, Object> initial = map(ev.payload().get("initialInput"));
            if (has(initial.get("userRequirement"))) {
                return String.valueOf(initial.get("userRequirement"));
            }
            if (has(initial.get("raw_input"))) {
                return String.valueOf(initial.get("raw_input"));
            }
        }
        return null;
    }

    private static String latestNode(List<Ev> timeline, EventType type) {
        for (int i = timeline.size() - 1; i >= 0; i--) {
            Ev ev = timeline.get(i);
            if (ev.type() == type && ev.nodeName() != null) {
                return ev.nodeName();
            }
        }
        return null;
    }

    /** 有 NODE_START 还没有 NODE_COMPLETE 的节点。 */
    private static String runningNode(List<Ev> timeline) {
        Map<String, Boolean> running = new LinkedHashMap<>();
        for (Ev ev : timeline) {
            if (ev.nodeName() == null) {
                continue;
            }
            if (ev.type() == EventType.NODE_START) {
                running.put(ev.nodeName(), Boolean.TRUE);
            } else if (ev.type() == EventType.NODE_COMPLETE) {
                running.remove(ev.nodeName());
            }
        }
        return running.isEmpty() ? null : running.keySet().iterator().next();
    }

    /** 某个节点最新一份检查点之后，最近的一条人工门事件（没有则为 null）。 */
    private static Ev latestGateAfterCheckpoint(List<Ev> timeline, String node) {
        for (int i = timeline.size() - 1; i >= 0; i--) {
            Ev ev = timeline.get(i);
            if (!node.equals(ev.nodeName())) {
                continue;
            }
            if (ev.type() == EventType.CHECKPOINT) {
                return null;
            }
            if (ev.type() == EventType.HITL_REQ || ev.type() == EventType.HITL_RES) {
                return ev;
            }
        }
        return null;
    }

    // ─────────────────────── 排版小工具 ───────────────────────

    private static void tableOrNone(StringBuilder md, String title, List<Map<String, Object>> rows,
                                    String[] keys, String[] titles) {
        md.append("### ").append(title).append("\n\n");
        if (rows.isEmpty()) {
            md.append("无。\n\n");
            return;
        }
        md.append("共 ").append(rows.size()).append(" 项：\n\n");
        md.append("| ").append(String.join(" | ", titles)).append(" |\n");
        md.append("|").append("---|".repeat(titles.length)).append("\n");
        for (Map<String, Object> row : rows) {
            md.append("|");
            for (String key : keys) {
                Object v = row.get(key);
                md.append(" ").append(cell(v instanceof List<?> l ? String.join("、", strings(l)) : text(v, "-"))).append(" |");
            }
            md.append("\n");
        }
        md.append("\n");
    }

    private static void listSection(StringBuilder md, String title, List<String> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        md.append("**").append(title).append("**\n\n");
        for (String item : items) {
            md.append("- ").append(item).append("\n");
        }
        md.append("\n");
    }

    private static List<String> numbered(List<String> items, String prefix) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            out.add(prefix + (i + 1) + "：" + items.get(i));
        }
        return out;
    }

    private static void detailLine(StringBuilder md, String label, Object value) {
        if (has(value)) {
            md.append("  - ").append(label).append("：").append(value).append("\n");
        }
    }

    private static void row(StringBuilder md, String key, String value) {
        md.append("| ").append(key).append(" | ").append(cell(value)).append(" |\n");
    }

    /** AC1 / 1 → 对应的验收标准原文；对不上时原样返回键。 */
    static String criteriaText(String key, List<String> acs) {
        Matcher m = NUMBER.matcher(key == null ? "" : key);
        if (m.find() && acs != null) {
            int idx = Integer.parseInt(m.group()) - 1;
            if (idx >= 0 && idx < acs.size()) {
                return "AC" + (idx + 1) + "：" + acs.get(idx);
            }
        }
        return key == null ? "-" : key;
    }

    /** 「Step2」「3」「步骤 3」→ 对应步骤的原文；对不上时原样返回。 */
    static String stepRefs(Object value, List<String> steps) {
        List<String> out = new ArrayList<>();
        for (String ref : strings(value)) {
            Matcher m = NUMBER.matcher(ref);
            String resolved = ref;
            if (m.find()) {
                int idx = Integer.parseInt(m.group()) - 1;
                if (idx >= 0 && idx < steps.size()) {
                    resolved = "Step" + (idx + 1) + "：" + steps.get(idx);
                }
            }
            out.add(resolved);
        }
        return String.join("；", out);
    }

    private static String methodRef(Map<String, Object> m) {
        String cls = text(m.get("className"), "");
        String method = text(m.get("methodName"), "");
        if (method.isEmpty()) {
            return cls.isEmpty() ? "-" : cls;
        }
        int dot = cls.lastIndexOf('.');
        return (dot < 0 ? cls : cls.substring(dot + 1)) + "#" + method;
    }

    static String statusLabel(SessionStatus status) {
        if (status == null) {
            return "-";
        }
        return switch (status) {
            case RUNNING -> "进行中";
            case WAITING_CLARIFY -> "等待澄清";
            case WAITING_HITL, WAITING_CONFIRM -> "等待人工确认";
            case PAUSED -> "已暂停";
            case DONE -> "已完成";
            case FAILED -> "失败";
            case ABORTED -> "已中止";
            case ARCHIVED -> "已归档";
        };
    }

    static String nodeLabel(String node) {
        if (node == null) {
            return "-";
        }
        return switch (node) {
            case "clarify" -> "需求澄清（clarify）";
            case "impact" -> "影响分析（impact）";
            case "implement" -> "实现方案（implement）";
            case "verify" -> "校验（verify）";
            case "tech_plan" -> "技术方案（tech_plan）";
            default -> node;
        };
    }

    private static String checkLabel(String name) {
        return switch (name) {
            case "acceptance_criteria_addressed" -> "验收标准都有步骤覆盖";
            case "api_changes_consistent" -> "直接受影响的入口都写进了接口变化";
            case "state_changes_complete" -> "状态变化写全了";
            case "data_migration_covered" -> "状态变化有迁移说明";
            case "impact_validation_passed" -> "影响分析的确定性校验通过";
            case "change_coverage_ratio" -> "要改的方法被变化项覆盖的比例";
            default -> name;
        };
    }

    private static String riskLabel(Object level) {
        return switch (text(level, "")) {
            case "LOW" -> "低";
            case "MEDIUM" -> "中";
            case "HIGH" -> "高";
            case "CRITICAL" -> "极高";
            default -> "-";
        };
    }

    private static String initiatorOf(AgentSession session) {
        if (session == null || !has(session.getUserId())) {
            return "（未记录）";
        }
        return session.getUserId();
    }

    /** 会话行上的项目路径是 JSON 数组或单个路径。 */
    private static String plainPaths(String raw, ObjectMapper objectMapper) {
        try {
            List<?> paths = objectMapper.readValue(raw, List.class);
            List<String> out = new ArrayList<>();
            for (Object p : paths) {
                if (p != null) {
                    out.add(String.valueOf(p));
                }
            }
            if (!out.isEmpty()) {
                return String.join("、", out);
            }
        } catch (Exception ignored) {
            // 不是 JSON 数组，按单个路径处理
        }
        return raw;
    }

    private static String time(long epochSeconds) {
        return epochSeconds <= 0 ? "-" : TIME.format(java.time.Instant.ofEpochSecond(epochSeconds));
    }

    /** 表格单元格里不能有竖线和换行。 */
    private static String cell(String s) {
        return s == null ? "-" : s.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
    }

    private static String orDefault(String value, java.util.function.Supplier<String> fallback) {
        return value != null ? value : fallback.get();
    }

    private static boolean has(Object v) {
        return v != null && !String.valueOf(v).isBlank();
    }

    private static String text(Object v, String fallback) {
        return has(v) ? String.valueOf(v) : fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private static List<Map<String, Object>> maps(Object v) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?>) {
                    out.add(map(o));
                }
            }
        }
        return out;
    }

    private static List<String> strings(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) {
                    out.add(String.valueOf(o));
                }
            }
        }
        return out;
    }
}
