package com.nexusai.infra.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openai.core.JsonValue;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;

import java.util.Locale;
import java.util.Map;

/**
 * Gemini thought signature 的编解码（唯一知道该协议差异的类）。
 *
 * <p><b>协议事实</b>：Gemini 3/4 在函数调用时要求把上一轮的 {@code thought_signature} 原样带回，
 * 否则 400（Google Thinking 文档）。OpenAI 兼容层把它放在
 * {@code tool_calls[].extra_content.google.thought_signature}；并行调用时只有第一个调用带签名。
 *
 * <p><b>两条路</b>（2026-12-06 拍板「混合」）：
 * <ul>
 *   <li>有真签名 → 回放真签名（保持推理连续性，无性能损失）；</li>
 *   <li>没有（旧会话 / 中转站剥掉字段）→ 回放 Google 文档化的免检标签
 *       {@value #SKIP_TAG}（保证能跑，官方说明有性能下降）。</li>
 * </ul>
 *
 * <p><b>存储</b>：复用 {@code thinkingSignature} 列（无迁移），封套
 * {@code {"kind":"gemini_tool_call","signature":"..."}} —— 与 Responses 的
 * {@code responses_output} 信封同模式；其它 provider 用 {@link ThinkingSignatureEnvelopes} 隔离。
 *
 * <p><b>目标判据</b>：模型名含 {@code gemini}（不看 host —— 中转站域名不是 Google 的）。
 */
final class GeminiThoughtSignature {

    static final String KIND = "gemini_tool_call";
    /** Google 文档化的 last-resort bypass：无法在 OpenAI 序列化中保留真签名时使用。 */
    static final String SKIP_TAG = "skip_thought_signature_validator";

    private static final ObjectMapper JSON = new ObjectMapper();

    private GeminiThoughtSignature() {
    }

    /**
     * 响应侧：从流式 tool_call 的 additionalProperties 里取真签名 → kind 信封。
     *
     * @param additionalProperties SDK typed 字段之外的未知字段（{@code _additionalProperties()}）
     * @return 信封 JSON；没有签名 / 形状不符 → null
     */
    static String capture(Map<String, JsonValue> additionalProperties) {
        if (additionalProperties == null || additionalProperties.isEmpty()) {
            return null;
        }
        try {
            JsonValue extra = additionalProperties.get("extra_content");
            if (extra == null) {
                return null;
            }
            Object converted = extra.convert(Object.class);
            if (!(converted instanceof Map<?, ?> extraMap)) {
                return null;
            }
            if (!(extraMap.get("google") instanceof Map<?, ?> google)) {
                return null;
            }
            Object signature = google.get("thought_signature");
            if (!(signature instanceof String sig) || sig.isBlank()) {
                return null;
            }
            ObjectNode root = JSON.createObjectNode();
            root.put("kind", KIND);
            root.put("signature", sig);
            return JSON.writeValueAsString(root);
        } catch (Exception e) {
            // 形状不认识 = 没有签名（回落免检标签），不把上游问题变成请求失败
            return null;
        }
    }

    /** 目标模型是否 Gemini（中转站保留模型名即可命中）。 */
    static boolean isGeminiModel(String modelName) {
        return modelName != null && modelName.toLowerCase(Locale.ROOT).contains("gemini");
    }

    /**
     * 请求侧：给回放的 assistant tool_call 挂 {@code extra_content}。
     *
     * <p>真签名优先；没有则免检标签；非 Gemini 目标零改动（DeepSeek/Qwen 出站字节不变）。
     *
     * @param builder          SDK 的 function tool_call 构建器
     * @param storedSignature  消息上留存的 {@code thinkingSignature}（可能是别的 provider 的信封）
     * @param targetModelName  本次请求的目标模型（SDK 裸名）
     */
    static void restore(ChatCompletionMessageFunctionToolCall.Builder builder,
                        String storedSignature, String targetModelName) {
        if (builder == null || !isGeminiModel(targetModelName)) {
            return;
        }
        String signature = realSignature(storedSignature);
        if (signature == null) {
            signature = SKIP_TAG;
        }
        ObjectNode google = JSON.createObjectNode();
        google.put("thought_signature", signature);
        ObjectNode extra = JSON.createObjectNode();
        extra.set("google", google);
        builder.putAdditionalProperty("extra_content", JsonValue.fromJsonNode(extra));
    }

    /** 信封 → 真签名；不是 {@link #KIND} 信封 → null。 */
    static String realSignature(String storedSignature) {
        if (!KIND.equals(ThinkingSignatureEnvelopes.kindOf(storedSignature))) {
            return null;
        }
        try {
            var node = JSON.readTree(storedSignature);
            String sig = node.path("signature").asText(null);
            return sig == null || sig.isBlank() ? null : sig;
        } catch (Exception e) {
            return null;
        }
    }
}