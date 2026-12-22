package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 同轮回退链：主模型打头，候选去重、封顶；配置关掉或候选为空时就是只有主模型。 */
@DisplayName("ModelFallbackChain plans the retry order")
class ModelFallbackChainTest {

    private static PiAgentProperties.Fallback config(String... models) {
        PiAgentProperties.Fallback f = new PiAgentProperties.Fallback();
        f.setModels(List.of(models));
        return f;
    }

    @Test
    @DisplayName("主模型打头，候选按序去重封顶")
    void primaryLeadsAndCandidatesAreDeduplicatedAndCapped() {
        PiAgentProperties.Fallback f = config("a", "primary", "b", "c");
        f.setMax(3);

        assertThat(ModelFallbackChain.candidates("primary", f))
                .containsExactly("primary", "a", "b");
    }

    @Test
    @DisplayName("候选为空/配置关闭：只有主模型（回退是空操作）")
    void emptyOrDisabledConfigIsANoOp() {
        assertThat(ModelFallbackChain.candidates("primary", config())).containsExactly("primary");
        assertThat(ModelFallbackChain.candidates("primary", null)).containsExactly("primary");
        PiAgentProperties.Fallback off = config("a");
        off.setEnabled(false);
        assertThat(ModelFallbackChain.candidates("primary", off)).containsExactly("primary");
        assertThat(ModelFallbackChain.candidates("  ", config("a"))).isEmpty();
    }
}
