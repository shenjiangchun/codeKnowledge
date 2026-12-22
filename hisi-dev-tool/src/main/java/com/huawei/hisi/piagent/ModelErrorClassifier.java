package com.huawei.hisi.piagent;

import java.util.Locale;

/**
 * 模型错误分类（2026-12-21，Piora 内核借鉴 P1）：一次 pi 运行没拿到完整结论时，
 * 判断这个失败是「模型服务不可用、换一个模型/重试可能就好」还是「结论性问题、重试也没用」。
 *
 * <p>只认服务不可用类：鉴权（401/402/403）、额度、限流（429）、5xx、网络与连接错误、超时、
 * 模型侧停顿（停滞看门狗）。明确排除：内容拒绝（refusal）、上下文超限、无效请求（参数错、
 * 「该模型始终思考」1210——那是思考档位问题，有专门的自愈路径）、长度截断（stop=length）、
 * 压缩失败、取消/中止。分类错了的代价不对称：误判成「不可用」只是多跑一次候选；
 * 误判成「结论性」会丢掉一次本可救回的运行。
 */
public final class ModelErrorClassifier {

    private ModelErrorClassifier() {
    }

    /** 整轮 deadline 超时算服务不可用（重试有救）。 */
    public static boolean unavailable(PiFlowClient.PiResult result) {
        if (result == null) {
            return false;
        }
        if (result.timedOut()) {
            return true;
        }
        String note = result.note();
        if (note == null || note.isBlank()) {
            return false;
        }
        // 停顿看门狗的结果：进程活着但模型侧静默——换模型/重试是正解
        if (note.contains("模型停顿超时")) {
            return true;
        }
        if (!note.startsWith("模型调用失败：")) {
            return false;
        }
        String error = note.substring("模型调用失败：".length()).toLowerCase(Locale.ROOT);
        return isUnavailableError(error);
    }

    /** 对「模型调用失败：」后面的原文做词面分类。 */
    static boolean isUnavailableError(String error) {
        // 内容拒绝（pi 用 refusal 标记）不是服务不可用；注意「connection refused」是网络错误，
        // 不能按裸词 refused 排除（2026-12-21 单测抓过：ECONNREFUSED 会被误判成内容拒绝）
        if (error.contains("refusal")) {
            return false;
        }
        if (error.contains("context") && (error.contains("exceed") || error.contains("limit")
                || error.contains("too long") || error.contains("window"))) {
            return false;
        }
        if (error.contains("1210") || error.contains("不支持关闭思考")) {
            return false;
        }
        return error.contains("401") || error.contains("402") || error.contains("403")
                || error.contains("429")
                || error.contains("500") || error.contains("502") || error.contains("503")
                || error.contains("504") || error.contains("5xx")
                || error.contains("timeout") || error.contains("timed out") || error.contains("terminated")
                || error.contains("connection") || error.contains("refused") || error.contains("reset")
                || error.contains("network") || error.contains("econn") || error.contains("socket")
                || error.contains("上游") || error.contains("超时") || error.contains("额度")
                || error.contains("余额") || error.contains("quota") || error.contains("rate limit")
                || error.contains("insufficient");
    }
}
