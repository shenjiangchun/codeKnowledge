package com.huawei.hisi.runtime;

import com.huawei.hisi.agentcli.CliRunRequest;
import com.huawei.hisi.agentcli.CliRunResult;
import com.huawei.hisi.agentcli.PiCliAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真执行器的提示词与失败判定。用例里的原话取自 2026-12-14 的真机实测：
 * 只给标题时方案靠猜代码结构，测试一步写着「无法判定」却被当成通过。
 */
class PiChainExecutorTest {

    private static final String CODE_ROOT = "C:/tmp/hisi_kb/ux_study/mini-project/weekly-report-helper";

    private static ChainExecutor.ChainContext ctx(Map<String, Object> state) {
        return new ChainExecutor.ChainContext(13L, "README 要补上 --help 的说明",
                "现象：node index.js --help 能打印用法，但 README 里没写。",
                List.of("zhaolei：追问：这个项目的代码目录是 " + CODE_ROOT), CODE_ROOT, state);
    }

    @Test
    @DisplayName("提示词带 issue 描述、评论和项目代码目录，并说明自己没有工具")
    void promptCarriesIssueContext() {
        String prompt = new PiChainExecutor(null).promptFor("plan", ctx(new HashMap<>()));

        assertTrue(prompt.contains("现象：node index.js --help 能打印用法"), "issue 描述要带上");
        assertTrue(prompt.contains("zhaolei：追问：这个项目的代码目录是 " + CODE_ROOT), "评论要带上");
        assertTrue(prompt.contains("【项目代码目录】" + CODE_ROOT));
        assertTrue(prompt.contains("你这次没有任何工具"), "明说没有工具，不要输出工具调用标记");
    }

    @Test
    @DisplayName("任务一步拿到方案和规格；测试一步拿到开发产出；答复一步拿到追问")
    void laterStagesSeeEarlierOutputs() {
        PiChainExecutor executor = new PiChainExecutor(null);
        Map<String, Object> state = new HashMap<>();
        state.put("plan", "方案正文PLAN");
        state.put("spec", "规格正文SPEC");
        state.put("tasks", "任务正文TASKS");
        state.put("dev", "改动正文DEV");
        state.put("question", "追问：回滚窗口多长？");

        String tasks = executor.promptFor("tasks", ctx(state));
        assertTrue(tasks.contains("方案正文PLAN"));
        assertTrue(tasks.contains("规格正文SPEC"));
        assertTrue(executor.promptFor("test", ctx(state)).contains("改动正文DEV"));
        assertTrue(executor.promptFor("answer", ctx(state)).contains("追问：回滚窗口多长？"));

        state.put("feedback", "驳回：不要给通用步骤");
        assertTrue(executor.promptFor("plan", ctx(state)).contains("上一版方案被驳回，原因：驳回：不要给通用步骤"));
    }

    @Test
    @DisplayName("方案一步要求先逐条对照 issue 的期望 / 验收；做不到的交决策人，不许自行改写（2026-12-15 真模型实测）")
    void planPromptForcesAcceptanceMapping() {
        PiChainExecutor executor = new PiChainExecutor(null);
        String plan = executor.promptFor("plan", ctx(new HashMap<>()));

        assertTrue(plan.contains("验收对照"), "要先逐条对照 issue 的期望 / 验收");
        assertTrue(plan.contains("不要自行降低、改写或替换验收标准"), "实测里方案照着仓库旧需求把「按 GBK 读出来」改成了「只支持 UTF-8」");
        assertTrue(plan.contains("需要决策人确认的点"), "做不到的那一条要交决策人");
        assertTrue(executor.promptFor("spec", ctx(Map.of("plan", "方案正文PLAN"))).contains("覆盖 issue 描述里的每一条期望 / 验收"));
        assertTrue(executor.promptFor("tasks", ctx(Map.of("plan", "方案正文PLAN", "spec", "规格正文SPEC"))).contains("都要有对应的任务"));
        assertTrue(TooledPiChainExecutor.REASON_SYSTEM_PROMPT.contains("以本 issue 为准"), "仓库里的旧文档和本 issue 不一致时以 issue 为准");
    }

    @Test
    @DisplayName("给模型看的是 issue 编号（#15，和页面一致），不是库里自增的内部 id；现场里没有编号才退回内部 id")
    void promptUsesTheIssueIdentifier() {
        PiChainExecutor executor = new PiChainExecutor(null);
        Map<String, Object> state = new HashMap<>();
        state.put("issueRef", "#15");

        String prompt = executor.promptFor("plan", ctx(state));

        assertTrue(prompt.contains("issue #15：README 要补上 --help 的说明"), "实测里方案的标题和测试名都写成了内部 id「issue #73」");
        assertFalse(prompt.contains("issue #13"));
        assertFalse(prompt.contains("issue #73"));
        assertTrue(executor.promptFor("plan", ctx(new HashMap<>())).contains("issue #13："), "旧现场没有编号：退回内部 id");
    }

    @Test
    @DisplayName("开发/测试一步里模型自陈「没法执行」的，按失败处理，不算通过")
    void refusalIsFailure() {
        PiCliAdapter pi = mock(PiCliAdapter.class);
        String real = "## 测试/E2E 结果说明\n\n**状态：无法执行（No tools available）**\n\n### 结论\n\n- **通过/失败：无法判定**";
        when(pi.run(any(CliRunRequest.class))).thenReturn(
                new CliRunResult("pi", true, 0, real, null, List.of(), 2500));

        String out = new PiChainExecutor(pi).produce("test", ctx(Map.of("dev", "改动")));

        assertTrue(out.startsWith("FAILED: "), "实测里这段被当成了通过");
        assertTrue(out.contains("没有真正执行"));
    }

    @Test
    @DisplayName("正常的测试说明不会被误判；方案、规格几步不做这个判定")
    void normalOutputIsNotRefusal() {
        assertNull(PiChainExecutor.refusal("测试/E2E：全部通过（演示）"));
        assertNull(PiChainExecutor.refusal(null));
        assertNull(PiChainExecutor.refusal("需要补两条单元测试，预计通过"));

        PiCliAdapter pi = mock(PiCliAdapter.class);
        when(pi.run(any(CliRunRequest.class))).thenReturn(
                new CliRunResult("pi", true, 0, "影响范围暂时无法判定，建议先补日志", null, List.of(), 1800));
        assertFalse(new PiChainExecutor(pi).produce("plan", ctx(new HashMap<>())).startsWith("FAILED:"));
    }

    @Test
    @DisplayName("一次性文本生成：如实声明自己改不了代码")
    void cannotModifyCode() {
        assertFalse(new PiChainExecutor(null).canModifyCode());
        assertFalse(new PiChainExecutor(null).simulated());
    }
}
