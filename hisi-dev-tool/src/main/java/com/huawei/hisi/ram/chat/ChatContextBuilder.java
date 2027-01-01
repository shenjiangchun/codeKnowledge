package com.huawei.hisi.ram.chat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentbase.AgentRegistry;
import com.huawei.hisi.piagent.FlowToolManifest;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 对话上下文：系统提示词 + 用户提示词。
 *
 * <p>2026-12-14 真机实测的两处不实：历史只带了上一条回答的第一行（之前的提问都没带），
 * 第三轮纯回忆的问题还要 9 次工具调用；系统提示里的工具名和实际绑定的对不上，轮数上限也不存在。
 * 现在带最近 {@value #RECENT_TURN_LIMIT} 轮完整的提问与回答，工具清单从实际绑定的工具生成。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatContextBuilder {

    /** ram-chat 在 {@link AgentRegistry} 里的键；工具清单按它声明的流查。 */
    static final String CHAT_AGENT = "ram-chat";

    /** 带进提示词的最近几轮问答。 */
    static final int RECENT_TURN_LIMIT = 3;
    /** 较早几轮回答的最大长度；最近一轮尽量完整。 */
    static final int MAX_OLDER_ANSWER_CHARS = 3000;
    static final int MAX_LATEST_ANSWER_CHARS = 12_000;
    static final int MAX_QUESTION_CHARS = 2000;

    private final AgentEventRepository eventRepo;
    private final ObjectMapper objectMapper;

    /** 与 RamChatOrchestrator 同一个配置：一轮对话的时限（秒）。复杂多仓项目需要更充裕的探索时间。 */
    @Value("${ram.chat.timeout-seconds:900}")
    private long timeoutSeconds = 900;

    public record ChatContext(String systemPrompt, String userPrompt) {}

    /** 历史上的一轮问答。 */
    record PastTurn(String question, String answer, boolean interrupted) {}

    /** 拼装中的一轮。 */
    private static final class TurnBuilder {
        private final String question;
        private String answer;
        private boolean interrupted;

        private TurnBuilder(String question) {
            this.question = question;
        }
    }

    public ChatContext buildContext(long sessionId, String currentQuestion, List<String> projectPaths) {
        String history = buildRecentTurns(sessionId, currentQuestion);
        String systemPrompt = buildSystemPrompt(projectPaths);
        String userPrompt = buildUserPrompt(history, currentQuestion);
        return new ChatContext(systemPrompt, userPrompt);
    }

    private String buildRecentTurns(long sessionId, String currentQuestion) {
        List<PastTurn> turns = recentTurns(eventRepo.findBySessionId(sessionId), currentQuestion);
        if (turns.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("[历史会话上下文 / Recent Conversation]（最近 ").append(turns.size()).append(" 轮问答，按时间先后）\n");
        for (int i = 0; i < turns.size(); i++) {
            PastTurn turn = turns.get(i);
            boolean latest = i == turns.size() - 1;
            sb.append("--- 第 ").append(i + 1).append(" 轮").append(latest ? "（最近一轮）" : "").append(" ---\n");
            sb.append("问：").append(truncate(turn.question(), MAX_QUESTION_CHARS)).append('\n');
            sb.append("答：").append(truncate(turn.answer(), latest ? MAX_LATEST_ANSWER_CHARS : MAX_OLDER_ANSWER_CHARS));
            if (turn.interrupted()) {
                sb.append("（这一轮的回答被用户打断，只留下前面这些）");
            }
            sb.append("\n\n");
        }
        return sb.toString();
    }

    /**
     * 从会话事件里还原历史上的问答轮次，取最近 {@value #RECENT_TURN_LIMIT} 轮，按时间先后。
     * 提问是 {@code USER_MSG{text}}，回答是同一 {@code turnId} 的 {@code CHECKPOINT{finalText}}
     * （被打断的是 {@code TURN_INTERRUPTED{partialText}}）。
     *
     * @param currentQuestion 本轮的问题。编排器在拼上下文之前已经把本轮的提问记成了事件，
     *                        那一条不算历史
     */
    List<PastTurn> recentTurns(List<AgentEvent> events, String currentQuestion) {
        if (events == null) {
            return List.of();
        }
        List<TurnBuilder> ordered = new ArrayList<>();
        Map<String, TurnBuilder> byTurnId = new LinkedHashMap<>();
        TurnBuilder lastAsked = null;
        for (AgentEvent ev : events) {
            if (ev == null || ev.getType() == null) {
                continue;
            }
            Map<String, Object> payload = parse(ev.getPayload());
            String turnId = string(payload.get("turnId"));
            if (ev.getType() == EventType.USER_MSG) {
                // 需求分析会话的 USER_MSG 带的是 initialInput，不是对话提问
                String text = string(payload.get("text"));
                if (text == null) {
                    continue;
                }
                TurnBuilder turn = new TurnBuilder(text);
                ordered.add(turn);
                if (turnId != null) {
                    byTurnId.put(turnId, turn);
                }
                lastAsked = turn;
            } else if (ev.getType() == EventType.CHECKPOINT || ev.getType() == EventType.TURN_INTERRUPTED) {
                TurnBuilder turn = turnId != null ? byTurnId.get(turnId) : lastAsked;
                if (turn == null) {
                    // 老格式的检查点没有对应的提问：当作一轮只有回答
                    turn = new TurnBuilder(null);
                    ordered.add(turn);
                }
                if (turn.answer == null) {
                    turn.answer = answerOf(ev.getType(), payload);
                    turn.interrupted = ev.getType() == EventType.TURN_INTERRUPTED;
                }
            }
        }
        if (!ordered.isEmpty()) {
            TurnBuilder last = ordered.get(ordered.size() - 1);
            if (last.answer == null && currentQuestion != null && currentQuestion.equals(last.question)) {
                // 本轮刚记下的提问
                ordered.remove(ordered.size() - 1);
            }
        }
        // 没有留下回答的轮次（出错了）不进历史
        List<PastTurn> answered = new ArrayList<>();
        for (TurnBuilder turn : ordered) {
            if (turn.answer != null) {
                answered.add(new PastTurn(turn.question == null ? "（问题未记录）" : turn.question,
                        turn.answer, turn.interrupted));
            }
        }
        int from = Math.max(0, answered.size() - RECENT_TURN_LIMIT);
        return List.copyOf(answered.subList(from, answered.size()));
    }

    private static String answerOf(EventType type, Map<String, Object> payload) {
        if (type == EventType.TURN_INTERRUPTED) {
            return string(payload.get("partialText"));
        }
        String text = string(payload.get("finalText"));
        if (text == null) {
            text = string(payload.get("summary"));
        }
        if (text == null) {
            text = string(payload.get("finalJson"));
        }
        return text;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        if (text.isBlank()) {
            return "（这一轮没有留下回答）";
        }
        return text.length() <= max ? text : text.substring(0, max) + "\n…（已截断，原文共 " + text.length() + " 字）";
    }

    private static String string(Object raw) {
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    private Map<String, Object> parse(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(payloadJson, PAYLOAD_TYPE);
        } catch (Exception e) {
            log.warn("Failed to parse event payload: {}", e.getMessage());
            return Map.of();
        }
    }

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {};

    // ─────────────────────── 系统提示词 ───────────────────────

    /** 工具的一句话说明；没写到的只列名字。 */
    private static final Map<String, String> TOOL_DESCRIPTIONS = Map.ofEntries(
            Map.entry("read", "读取文件内容"),
            Map.entry("grep", "在文件里按模式搜索"),
            Map.entry("find", "按名称查找文件"),
            Map.entry("ls", "列出目录"),
            Map.entry("codemode", "在沙箱脚本里批量调用其它工具（工具名用下面列出的原名）"),
            Map.entry("hybrid_search", "语义 + 关键词混合检索方法节点"),
            Map.entry("kg_list_projects", "列出图谱里有哪些项目"),
            Map.entry("kg_method_detail", "方法详情"),
            Map.entry("kg_method_by_class", "按类列出方法"),
            Map.entry("kg_root_entries", "获取上游入口来源"),
            Map.entry("kg_callees_tree", "获取下游调用链"),
            Map.entry("kg_entry_points", "列出所有入口点（Controller / MQ / Feign）"),
            Map.entry("kg_bridges", "跨服务调用桥接"),
            Map.entry("kg_mybatis_sql", "方法对应的 MyBatis SQL"));

    /** 实际绑定给 ram-chat 的工具：按它声明的流查工具清单；查不到（没注册）就当没有工具。 */
    static Set<String> boundTools() {
        return AgentRegistry.agent(CHAT_AGENT)
                .map(agent -> FlowToolManifest.forFlow(agent.flow()).tools())
                .orElse(Set.of());
    }

    String buildSystemPrompt(List<String> projectPaths) {
        return buildSystemPrompt(projectPaths, boundTools());
    }

    String buildSystemPrompt(List<String> projectPaths, Set<String> tools) {
        String pathsBlock;
        if (projectPaths == null || projectPaths.isEmpty()) {
            pathsBlock = "(未指定)";
        } else if (projectPaths.size() == 1) {
            pathsBlock = com.huawei.hisi.v8.V8Identity.describeScope(projectPaths.get(0));
        } else {
            StringBuilder pb = new StringBuilder();
            for (String path : projectPaths) {
                pb.append(pb.length() == 0 ? "- " : "\n- ")
                        .append(com.huawei.hisi.v8.V8Identity.describeScope(path));
            }
            pb.append("\n（本会话绑定多个仓库：请按仓库名/物理路径对应查询与读文件，引用代码时写清所属仓库，不要混淆不同仓库。）");
            pathsBlock = pb.toString();
        }
        String toolsBlock;
        if (tools == null || tools.isEmpty()) {
            toolsBlock = "                   （本会话没有绑定工具，直接根据已有信息回答）";
        } else {
            toolsBlock = tools.stream()
                    .map(tool -> "                   - " + tool + toolDescription(tool))
                    .reduce((a, b) -> a + "\n" + b)
                    .orElse("");
        }
        // 统一运行时没有固定的轮数上限，真实的是时限；时限拿不到（<=0）就不提
        String limitLine = timeoutSeconds > 0
                ? "4. 本轮有时限：约 " + timeoutSeconds + " 秒，超时会强制结束；能一次调用查清的不要拆成多次"
                : "4. 能一次调用查清的不要拆成多次";
        // P8 修复（2026-12-22）：MCP 工具只能经 codemode 的 api() 调用（pi 1.10 直连绑定缺失）——
        // 只在清单里真有 MCP 工具时才提示，无工具会话不出现 mcp__ 字样（HistoryTest.noToolsSaysSo 守的就是这个）
        boolean hasMcp = tools != null && tools.stream().anyMatch(t -> t.startsWith("mcp__"));
        String mcpLine = hasMcp
                ? "3. MCP 工具（mcp__hisi_mcp_inproc__ 开头，如 kg_*、browser_*）在本会话里只能经 codemode 的 api() 调用：直接调用会得到 not found。read / grep / find / ls 等内置工具可直接调用。"
                : "3. 本会话没有绑定 MCP 工具，直接用已有信息回答";
        return """
                你是项目现状分析助手，帮助开发者快速理解代码库结构、核心调用链、技术栈。

                [项目路径 / Project Path]
                %s

                [工作方式 / Working Mode]
                1. 用户用自然语言提问，你根据需要调用工具收集信息
                2. 可用工具（就是本次会话实际绑定的工具，名称原样使用）：
                %s
                %s
                %s
                5. 如果用户问题是追问，参考 [历史会话上下文] 中的前文，不要重复调用已调用过的工具

                [输出约束 / Output Constraints]
                1. 使用 Markdown 输出：正文可以包含标题、代码块（```lang）、有序/无序列表、表格。
                2. 优先在正文顶部用一句话点明核心结论，然后再展开细节，方便前端做摘要与滚动。
                3. 若引用到具体代码位置，使用 `path:line` 形式，便于用户跳转。
                4. 图表（如序列图、类关系）使用 mermaid 代码块。
                """.formatted(pathsBlock, toolsBlock, mcpLine, limitLine);
    }

    private static String toolDescription(String tool) {
        // 进程内 MCP 工具带 mcp__<服务名>__ 前缀
        int sep = tool.lastIndexOf("__");
        String shortName = sep >= 0 ? tool.substring(sep + 2) : tool;
        String description = TOOL_DESCRIPTIONS.get(shortName);
        return description == null ? "" : "：" + description;
    }

    private String buildUserPrompt(String history, String currentQuestion) {
        StringBuilder sb = new StringBuilder();
        if (!history.isBlank()) {
            sb.append(history).append('\n');
        }
        sb.append("[当前问题 / Current Question]\n").append(currentQuestion);
        return sb.toString();
    }
}
