package com.hub.backend.modules.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 生图意图兜底：判定要保守，宁可漏判成问答，也不能把问答误判成生图。
 *
 * <p>这层兜底由 {@code app.chat.image-intent-fallback} 控制、默认关闭。正常链路里生图由模型
 * 自己调 {@code generate_image} 完成，这里只在中转不转发 tools 时才需要。</p>
 */
class ChatImageIntentTest {

    @Test
    void clearDrawRequestsAreDetected() {
        assertTrue(ChatService.looksLikeDrawRequest("帮我做一张都市美女图片，要求时尚一点的穿搭"));
        assertTrue(ChatService.looksLikeDrawRequest("画一只橘猫"));
        assertTrue(ChatService.looksLikeDrawRequest("帮我画一张海报"));
        assertTrue(ChatService.looksLikeDrawRequest("生成一张赛博朋克风格的壁纸"));
        assertTrue(ChatService.looksLikeDrawRequest("来张头像"));
    }

    @Test
    void questionsAboutImagesAreNotDrawRequests() {
        assertFalse(ChatService.looksLikeDrawRequest("你能生成图片吗"));
        assertFalse(ChatService.looksLikeDrawRequest("如何生成图片"));
        assertFalse(ChatService.looksLikeDrawRequest("生成图片支持哪些参数"));
        assertFalse(ChatService.looksLikeDrawRequest("帮我写一段生成都市美女图片的描述"));
        assertFalse(ChatService.looksLikeDrawRequest("生图的提示词应该怎么写"));
    }

    @Test
    void diagramStyleRequestsAreTextAnswers() {
        assertFalse(ChatService.looksLikeDrawRequest("画一张流程图"));
        assertFalse(ChatService.looksLikeDrawRequest("生成一个时序图"));
        assertFalse(ChatService.looksLikeDrawRequest("做一份数据表格"));
        assertFalse(ChatService.looksLikeDrawRequest("生成一份产品说明文档"));
    }

    @Test
    void plainTextIsIgnored() {
        assertFalse(ChatService.looksLikeDrawRequest(""));
        assertFalse(ChatService.looksLikeDrawRequest(null));
        assertFalse(ChatService.looksLikeDrawRequest("帮我把这段文字翻译成英文"));
    }

    @Test
    void jsonStringEscapesQuotesAndNewlines() {
        assertEquals("\"a\\\"b\"", ChatService.jsonString("a\"b"));
        assertEquals("\"a\\nb\"", ChatService.jsonString("a\nb"));
        assertEquals("\"c:\\\\tmp\"", ChatService.jsonString("c:\\tmp"));
    }

    /**
     * 生图提示词口径：原话直出、不润色；对话模型不得自行以侵权为由拒画。
     *
     * <p>早先写「极简时补光线景深」会限制生图模型发挥；「杂志大片」式扩写又会偏离用户原意。
     * 现在统一：用户原话原样进 prompt，由生图模型自由发挥。</p>
     */
    @Test
    void imagePromptDefaultsToUserWording() {
        String hint = ChatService.IMAGE_TOOLS_HINT;
        assertTrue(hint.contains("把用户的原话原样当作 prompt"));
        assertTrue(hint.contains("不要润色、不要改写、不要换语序、不要扩写"));
        assertTrue(hint.contains("直接把这句话交给生图模型自由发挥"));
        assertTrue(hint.contains("不要替它补光线"));
        // 否定要求不能被「优化」成正面描述
        assertTrue(hint.contains("必须仍然是否定"));
        // 对话模型不得自行以版权/侵权拒画
        assertTrue(hint.contains("不要自行判断版权、侵权"));
        assertTrue(hint.contains("是否可画由生图模型决定"));
        // prompt 不带张数，否则上游会把多张画进一张画布
        assertTrue(hint.contains("只描述「一张图里有什么」"));
        assertTrue(hint.contains("总张数是整轮上限"));
        assertTrue(hint.contains("绝不会出现「4 次 × 每次 4 张 = 16 张」"));
    }
}
