package com.nexusai.application.agent.acp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.subagent.external.SubagentStreamSink;

import java.util.Map;

/**
 * ACP 子代理事件出口 · {@link AcpEventSink} → {@link SubagentStreamSink}。
 *
 * <p><b>WHY 不复用 {@link AcpStreamPublisher}</b>：ACP 子代理是<b>异步</b>执行的，父会话
 * 当前轮的 {@code assistantMessageId} 属于主代理 —— 走 AcpStreamPublisher 会把子代理的
 * 正文/思考/工具卡混进主代理气泡（2026-12-01 真机：主会话出现重复的 PowerShell 工具卡）。
 * 本适配器把事件改写成 {@code subagent_stream}（自带 {@code agentId}），前端写进子代理视图，
 * ⛔ 绝不进主会话消息列表 —— 与 {@code ExternalAgentRunner#wireRealtime} 同一条口径。
 *
 * <p>{@code assistantMessageId} 入参<b>全部忽略</b>：子代理通道不需要它，也不需要
 * {@link #resolveAssistantMessageId}（默认 null，调用方据此知道「不按主气泡归属」）。
 * 工具结果（{@code tool_call_update} completed/failed）以 {@code kind=tool_result} 实时推，
 * 带 {@code toolCallId} —— 右栏复用主对话 {@code ToolCard}，结果按 id 挂回对应卡片的 OUT 区。
 */
final class AcpSubagentEventSink implements AcpEventSink {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SubagentStreamSink sink;
    private final String sessionId;
    private final String agentId;

    AcpSubagentEventSink(SubagentStreamSink sink, String sessionId, String agentId) {
        this.sink = sink == null ? SubagentStreamSink.NOOP : sink;
        this.sessionId = sessionId;
        this.agentId = agentId;
    }

    @Override
    public void chunk(String eventSessionId, String assistantMessageId, String delta, String reasoning) {
        if (reasoning != null && !reasoning.isEmpty()) {
            sink.stream(sessionId, agentId, "reasoning", reasoning, null);
        } else if (delta != null && !delta.isEmpty()) {
            sink.stream(sessionId, agentId, "text", delta, null);
        }
    }

    @Override
    public void toolCall(String eventSessionId, String assistantMessageId, String toolCallId,
                         String toolName, Map<String, Object> arguments) {
        sink.toolEvent(sessionId, agentId, "tool", toolCallId, toolName, argumentJson(arguments), null);
    }

    @Override
    public void toolResult(String eventSessionId, String assistantMessageId, String toolCallId,
                           String result, boolean isError, Long durationMs) {
        // 结果按 toolCallId 挂回同名的工具卡（右栏与主对话共用 ToolCard 的 OUT 区）。
        sink.toolEvent(sessionId, agentId, "tool_result", toolCallId, null,
                result == null ? "" : result, isError);
    }

    /** 参数 Map → 原始 JSON 串（{@code subagent_stream.delta} 的既有形状）。 */
    private static String argumentJson(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return "";
        }
        try {
            return JSON.writeValueAsString(arguments);
        } catch (Exception e) {
            return "";
        }
    }
}