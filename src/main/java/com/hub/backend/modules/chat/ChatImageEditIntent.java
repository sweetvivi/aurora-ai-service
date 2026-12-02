package com.hub.backend.modules.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.regex.Pattern;

/**
 * 判断用户本轮话是否更像「改已有图」而不是「新画一张」。
 *
 * <p>供 {@link ChatService} 在模型误调 {@code generate_image} 时 rewrite 到 {@code edit_image}。
 * 规则偏保守：宁可放过误调 generate，也不要把明确的新画请求改成改图。</p>
 */
public final class ChatImageEditIntent {

    /**
     * 明确要新主题 / 另起一张，即使会话里已有图也不 rewrite。
     */
    private static final Pattern NEW_DRAW = Pattern.compile(
            "另外画|另外生成|再画一(?!点)|再生成一|重新画|重新生成|画一张新|生成一张新"
                    + "|换个主题|换一个主题|全新主题|新画一|另画一|再来一张新"
                    + "|画一只不同|画一个不同|不要上一张|别用上一张|不要参考");

    /**
     * 修改已有画面的常见说法（含「换成 / 改成」这类不带「改」字根的）。
     */
    private static final Pattern EDIT_ACTION = Pattern.compile(
            "换背景|换个背景|换成|改为|改成|改一下|改下|改掉|修改|微调|调整"
                    + "|加个|加一|加上|加只|加件|添加|去掉|移除|删除|删掉"
                    + "|更清晰|更清楚|更真实|更精细|放大|缩小|提亮|变亮|变暗"
                    + "|继续改|接着改|再改|基于上一张|基于这张|在这张|把这张|把上一张"
                    + "|修一下|修图|润色一下|风格改");

    private static final ObjectMapper JSON = new ObjectMapper();

    private ChatImageEditIntent() {
    }

    /**
     * 会话已有（或本轮已有）参考图时，是否应优先走改图而不是文生图。
     */
    public static boolean shouldPreferEdit(String userText) {
        if (userText == null || userText.isBlank()) {
            return false;
        }
        String text = userText.strip();
        if (text.length() > 500) {
            return false;
        }
        if (NEW_DRAW.matcher(text).find()) {
            return false;
        }
        return EDIT_ACTION.matcher(text).find();
    }

    /**
     * 从 {@code generate_image} 参数里取出 prompt；没有则用用户原话。
     */
    public static String instructionFromGenerateArgs(String arguments, String userTextFallback) {
        String fallback = userTextFallback == null ? "" : userTextFallback.strip();
        if (arguments == null || arguments.isBlank()) {
            return fallback;
        }
        try {
            JsonNode args = JSON.readTree(arguments);
            String prompt = args.path("prompt").asText("");
            if (prompt.isBlank()) {
                prompt = args.path("instruction").asText("");
            }
            return prompt.isBlank() ? fallback : prompt.strip();
        } catch (JsonProcessingException ignored) {
            return fallback;
        }
    }
}
