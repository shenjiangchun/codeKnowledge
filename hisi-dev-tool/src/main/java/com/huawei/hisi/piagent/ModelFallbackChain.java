package com.huawei.hisi.piagent;

import java.util.ArrayList;
import java.util.List;

/**
 * 同轮模型回退链（2026-12-21，Piora 内核借鉴 P1）：主模型 + 配置的候选模型（去重、封顶）。
 * 回退语义是「换模型重跑同一份提示词」——pi 子进程模型下等价于新起一个会话，原会话里已经落盘的
 * 文件改动保留，会话上下文不保留；与合约修复循环（ReActSession）同一条路径。
 */
public final class ModelFallbackChain {

    private ModelFallbackChain() {
    }

    /** 有序候选：主模型打头，后面跟配置的候选（去掉与主模型重复的），总量不超过 max+1。 */
    public static List<String> candidates(String primaryModelId, PiAgentProperties.Fallback config) {
        List<String> out = new ArrayList<>();
        if (primaryModelId == null || primaryModelId.isBlank()) {
            // 主模型没配：首次运行本身就起不来，回退链无从谈起——返回空（调用方只跑主模型，让首错先报出来）
            return out;
        }
        out.add(primaryModelId);
        if (config == null || !config.isEnabled() || config.getModels() == null) {
            return out;
        }
        for (String next : config.getModels()) {
            if (next == null || next.isBlank() || out.contains(next)) {
                continue;
            }
            out.add(next);
            if (out.size() > config.getMax()) {
                out.remove(out.size() - 1);
                break;
            }
        }
        return out;
    }
}
