package com.nexusai.eventbus.ws;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 子代理实时增量 · 与主会话 {@code message.chunk} <b>同 topic 不同 type</b>。
 *
 * <p><b>WHY 不复用 message.chunk</b>：主会话 chunk 必须挂 {@code assistantMessageId} 才能归位到
 * 某个气泡；子代理是异步执行、没有主会话的 assistant 消息 id（{@code resolveAssistantMessageId}
 * 常为 null），复用会被静默跳过，或把子代理内容混进主代理气泡。
 * 本事件自带 {@code agentId}（= 右栏子代理身份键），前端按它写进子代理视图。
 *
 * <p><b>载荷</b>：
 * <ul>
 *   <li>{@code kind=text} —— 正文增量，{@code delta} 为增量文本</li>
 *   <li>{@code kind=reasoning} —— 思考增量，{@code delta} 为增量文本</li>
 *   <li>{@code kind=tool} —— 一次工具调用出现，{@code toolName} 工具名、{@code delta} 原始参数 JSON
 *       （可能为空串）</li>
 * </ul>
 *
 * <p>topic：{@code /topic/sessions/{sessionId}/stream}（沿用会话级单流，靠 {@code type} 区分）。
 * 前端只把本事件写进 {@code subagentStore.liveBySession}，⛔ 绝不进主会话消息列表。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SubagentStreamEvent extends StreamEvent {

    /** 事件类型常量（前端 isSubagentStream 同值）。 */
    public static final String TYPE = "subagent_stream";

    /** 子代理 id（a+16hex；与 transcript / 右栏面板同一身份）。 */
    private final String agentId;

    /** 增量种类：text / reasoning / tool。 */
    private final String kind;

    /** 增量内容（tool 时为参数 JSON，可能为空串）。 */
    private final String delta;

    /** 工具名（仅 kind=tool 有值）。 */
    private final String toolName;

    public SubagentStreamEvent(String sessionId, String agentId, String kind,
                               String delta, String toolName) {
        super(TYPE, sessionId, null);
        this.agentId = agentId;
        this.kind = kind;
        this.delta = delta;
        this.toolName = toolName;
    }

    public static SubagentStreamEvent text(String sessionId, String agentId, String delta) {
        return new SubagentStreamEvent(sessionId, agentId, "text", delta, null);
    }

    public static SubagentStreamEvent reasoning(String sessionId, String agentId, String delta) {
        return new SubagentStreamEvent(sessionId, agentId, "reasoning", delta, null);
    }

    public static SubagentStreamEvent tool(String sessionId, String agentId,
                                           String toolName, String arguments) {
        return new SubagentStreamEvent(sessionId, agentId, "tool", arguments, toolName);
    }

    @JsonProperty("agentId")
    public String getAgentId() { return agentId; }

    public String getKind() { return kind; }

    public String getDelta() { return delta; }

    public String getToolName() { return toolName; }
}