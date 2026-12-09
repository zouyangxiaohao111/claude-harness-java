package com.nexusai.infra.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code messages.thinking_signature} 列的信封解析（多 provider 共用）。
 *
 * <p>该列已被两类 provider 复用：Anthropic 存原始签名串（非 JSON）；Responses 存
 * {@code {"kind":"responses_output",...}} 的 JSON 信封。本类只回答一个事实：<b>这段字符串是不是
 * JSON 信封、kind 是什么</b>，供「只消费自己 kind」的 provider 做隔离判断。
 */
final class ThinkingSignatureEnvelopes {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ThinkingSignatureEnvelopes() {
    }

    /** JSON 信封的 kind；不是 JSON 对象 / 无 kind / 解析失败 → null。 */
    static String kindOf(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        String s = stored.trim();
        if (!s.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(s);
            if (!node.isObject()) {
                return null;
            }
            String kind = node.path("kind").asText(null);
            return kind == null || kind.isBlank() ? null : kind;
        } catch (Exception e) {
            return null;
        }
    }
}