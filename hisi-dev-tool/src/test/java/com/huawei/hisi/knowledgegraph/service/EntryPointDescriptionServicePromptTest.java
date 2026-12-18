package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.neo4j.model.MethodNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 入口合并单调用（P1.2）回归测试：
 * buildCallChainContext 的"有描述用描述、无描述用 类名.方法名+签名"补全口径与 3000 字预算；
 * buildCombinedPrompt 含 brief/detailed 双约束与术语段；parseCombinedResponse 容错解析。
 */
class EntryPointDescriptionServicePromptTest {

    private static MethodNode callee(String name, String desc) {
        MethodNode m = new MethodNode();
        m.setClassName("com.demo.Service");
        m.setMethodName(name);
        m.setSignature("void " + name + "(MsgCtx, int)");
        m.setDescription(desc);
        return m;
    }

    @Test
    @DisplayName("上下文:有描述用描述,缺失补 名称+签名")
    void contextPrefersDescription() {
        List<MethodNode> callees = new ArrayList<>();
        callees.add(callee("withDesc", "处理订单结算"));
        callees.add(callee("noDesc", null));
        String ctx = EntryPointDescriptionService.buildCallChainContext(callees, 3000);
        assertThat(ctx).contains("处理订单结算");
        assertThat(ctx).contains("com.demo.Service.noDesc");
        assertThat(ctx).contains("void noDesc(MsgCtx, int)");
    }

    @Test
    @DisplayName("上下文:3000 字预算截断,不超预算")
    void contextBudget() {
        List<MethodNode> callees = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            callees.add(callee("m" + i, "描述内容" + i + "号缓冲队列与补偿任务处理"));
        }
        String ctx = EntryPointDescriptionService.buildCallChainContext(callees, 3000);
        assertThat(ctx.length()).isLessThanOrEqualTo(3000 + 100); // 含最后一条截断余量
    }

    @Test
    @DisplayName("上下文:空列表给出占位")
    void contextEmpty() {
        assertThat(EntryPointDescriptionService.buildCallChainContext(List.of(), 3000))
                .contains("无调用链信息");
    }

    @Test
    @DisplayName("合并 prompt 含 brief/detailed 双约束 + 术语 + 入口信息 + 上下文")
    void combinedPromptShape() {
        String prompt = EntryPointDescriptionService.buildCombinedPrompt(
                "HTTP 接口", "POST /api/order", "ApiResp submit(SubmitReq)",
                "1. 处理订单\n2. 结算", "术语:订单");
        assertThat(prompt).contains("POST /api/order").contains("ApiResp submit(SubmitReq)");
        assertThat(prompt).contains("1. 处理订单");
        assertThat(prompt).contains("术语:订单");
        assertThat(prompt).contains("\"brief\"").contains("\"detailed\"");
        assertThat(prompt).contains("30字以内").contains("100-200字");
    }

    @Test
    @DisplayName("合并响应解析:干净 JSON 可解析;围栏/杂讯经清洗后解析;垃圾判 null")
    void parseCombinedResponse() {
        var ok = EntryPointDescriptionService.parseCombinedResponse(
                "{\"brief\": \"提交订单\", \"detailed\": \"该接口用于提交订单并触发结算。\"}");
        assertThat(ok).isNotNull();
        assertThat(ok.brief()).isEqualTo("提交订单");
        assertThat(ok.detailed()).contains("结算");

        var fenced = EntryPointDescriptionService.parseCombinedResponse(
                "```json\n{\"brief\": \"b1\", \"detailed\": \"d1\"}\n```");
        assertThat(fenced).isNotNull();
        assertThat(fenced.brief()).isEqualTo("b1");

        assertThat(EntryPointDescriptionService.parseCombinedResponse("这不是JSON")).isNull();
        assertThat(EntryPointDescriptionService.parseCombinedResponse(null)).isNull();
    }
}
