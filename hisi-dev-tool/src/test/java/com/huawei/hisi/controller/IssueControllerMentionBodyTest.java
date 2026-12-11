package com.huawei.hisi.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @提及通知正文（v7.0 体验补全）：带评论摘要，对方不点进去也知道说了什么。
 */
class IssueControllerMentionBodyTest {

    @Test
    @DisplayName("短评论原样带上；多行压成一行")
    void shortCommentKeptAndFlattened() {
        assertEquals("alice 在评论中 @了你：这段逻辑 再看一眼",
                IssueController.mentionBody("alice", " 这段逻辑\n  再看一眼 "));
    }

    @Test
    @DisplayName("长评论截到 60 个字并加省略号")
    void longCommentTruncated() {
        String body = IssueController.mentionBody("bob", "甲".repeat(80));
        assertTrue(body.startsWith("bob 在评论中 @了你：" + "甲".repeat(60)));
        assertTrue(body.endsWith("…"));
        assertEquals(60, body.chars().filter(c -> c == '甲').count());
    }

    @Test
    @DisplayName("按码点截断：不会把 emoji（代理对）从中间切开")
    void surrogatePairNotSplit() {
        String comment = "a".repeat(59) + "😀" + "bcd";
        String body = IssueController.mentionBody("carol", comment);
        assertTrue(body.contains("a".repeat(59) + "😀…"), body);
        assertFalse(body.contains("bc"), "超出 60 码点的部分不应出现");
    }
}
