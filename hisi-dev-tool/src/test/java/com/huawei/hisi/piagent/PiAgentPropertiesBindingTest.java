package com.huawei.hisi.piagent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link PiAgentProperties#oneShotThinkingLevel} 的配置键绑定回归：
 * 真机上「按文档配了 low 却每次重启仍撞一次 1210」的根因是键名用了点分形式
 * {@code piagent.one-shot.thinking-level}——Spring 的 relaxed binding 把它当不存在的嵌套字段静默忽略
 * （ignoreUnknownFields 默认开，不报错也不生效）。正确键是连字符形式 {@code piagent.one-shot-thinking-level}。
 */
@DisplayName("piagent one-shot 思考档位：配置键绑定")
class PiAgentPropertiesBindingTest {

    @Test
    @DisplayName("连字符形式 piagent.one-shot-thinking-level=low 绑定生效")
    void hyphenatedKeyBinds() {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "piagent.one-shot-thinking-level", "low")));
        PiAgentProperties props = binder.bind("piagent", Bindable.of(PiAgentProperties.class)).get();
        assertEquals("low", props.getOneShotThinkingLevel());
    }

    @Test
    @DisplayName("点分形式 piagent.one-shot.thinking-level 静默不生效——文档/示例只能用连字符形式")
    void dottedKeyIsSilentlyIgnored() {
        // 带上另一个 piagent.* 键让 bean 整体有值可绑，只盯 thinking-level 字段本身
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(
                "piagent.enabled", "true",
                "piagent.one-shot.thinking-level", "low")));
        PiAgentProperties props = binder.bind("piagent", Bindable.of(PiAgentProperties.class)).get();
        assertEquals("off", props.getOneShotThinkingLevel(),
                "点分形式绑定不到 oneShotThinkingLevel 字段（真机按此键配置无效的根因）");
    }
}
