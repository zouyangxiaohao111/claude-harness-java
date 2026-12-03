package com.nexusai.model.session.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 旁问（/btw）响应体 · {@code POST /api/v1/sessions/{sessionId}/btw}。
 *
 * <p>旁问为单次隔离调用：回答不写入主会话 messages 表、不写 transcript、不推消息流、
 * 不计入会话累计 usage；此处 {@code usage} 仅回传本次隔离调用的真实 token 消耗。
 *
 * @param answer 模型对旁问的直接回答文本
 * @param usage  本次旁问调用的 token 用量（provider 未上报时为 null，序列化省略）
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SideQuestionResponse(
        String answer,
        UsageDto usage
) {
    /**
     * 本次旁问调用的 token 用量（不计入主会话累计账本）。
     */
    public record UsageDto(
            long inputTokens,
            long outputTokens,
            long cacheReadInputTokens,
            long cacheCreationInputTokens
    ) {}
}
