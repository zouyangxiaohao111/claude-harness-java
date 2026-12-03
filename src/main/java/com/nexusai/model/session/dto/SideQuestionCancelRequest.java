package com.nexusai.model.session.dto;

/**
 * 旁问（/btw）取消请求体 · {@code POST /api/v1/sessions/{sessionId}/btw/cancel}。
 *
 * @param requestId 可选：指定取消某次旁问；为空时取消该会话下全部在途旁问
 */
public record SideQuestionCancelRequest(
        String requestId
) {}
