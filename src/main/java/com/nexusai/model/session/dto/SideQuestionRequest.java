package com.nexusai.model.session.dto;

/**
 * 旁问（/btw）请求体 · {@code POST /api/v1/sessions/{sessionId}/btw}。
 *
 * @param question  用户旁问内容（必填，非空白）
 * @param requestId 可选客户端请求 ID（用于 {@code POST /btw/cancel} 精确中止本次旁问）
 */
public record SideQuestionRequest(
        String question,
        String requestId
) {}
