package com.hub.backend.modules.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatImageEditIntentTest {

    @Test
    void prefersEditForCommonModifyPhrases() {
        assertTrue(ChatImageEditIntent.shouldPreferEdit("背景换成海边"));
        assertTrue(ChatImageEditIntent.shouldPreferEdit("把衣服改成红色"));
        assertTrue(ChatImageEditIntent.shouldPreferEdit("加一顶帽子"));
        assertTrue(ChatImageEditIntent.shouldPreferEdit("去掉旁边的人"));
        assertTrue(ChatImageEditIntent.shouldPreferEdit("更清晰一点"));
        assertTrue(ChatImageEditIntent.shouldPreferEdit("继续改，头发再长一点"));
        assertTrue(ChatImageEditIntent.shouldPreferEdit("基于上一张改成白天"));
    }

    @Test
    void doesNotPreferEditForNewDrawPhrases() {
        assertFalse(ChatImageEditIntent.shouldPreferEdit("另外画一只猫"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit("重新画一张风景"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit("换个主题画个机器人"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit("画一张新的海报"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit("不要参考上一张，重新生成"));
    }

    @Test
    void doesNotPreferEditForPlainNewSubjectWithoutEditVerb() {
        assertFalse(ChatImageEditIntent.shouldPreferEdit("画一只橘猫"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit("生成一张赛博朋克城市"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit("今天天气怎么样"));
        assertFalse(ChatImageEditIntent.shouldPreferEdit(""));
        assertFalse(ChatImageEditIntent.shouldPreferEdit(null));
    }

    @Test
    void instructionFromGenerateArgsReadsPrompt() {
        assertEquals(
                "换成白天",
                ChatImageEditIntent.instructionFromGenerateArgs(
                        "{\"prompt\":\"换成白天\"}", "背景改一下"));
        assertEquals(
                "背景改一下",
                ChatImageEditIntent.instructionFromGenerateArgs("{}", "背景改一下"));
        assertEquals(
                "用户原话",
                ChatImageEditIntent.instructionFromGenerateArgs("not-json", "用户原话"));
    }
}
