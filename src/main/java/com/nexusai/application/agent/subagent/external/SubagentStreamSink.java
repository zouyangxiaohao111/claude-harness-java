package com.nexusai.application.agent.subagent.external;

/**
 * 子代理实时增量出口 · 把外部 CLI 的 正文/思考/工具 增量推给前端子代理视图。
 *
 * <p>抽成接口的唯一目的：单测里换成记录型实现，不启动 Spring / WebSocket。
 * 生产实现是 {@link SubagentStreamPublisher}（{@code @Component}）。
 *
 * <p>为什么独立于 {@code AcpEventSink}：ACP 的出口要求挂主会话 {@code assistantMessageId}
 * （异步子代理取不到 ⇒ 旧路径被静默跳过）；本出口只认 {@code agentId}。
 */
public interface SubagentStreamSink {

    /** 无副作用实现（无 Spring 环境 / 测试默认值）。 */
    SubagentStreamSink NOOP = (sessionId, agentId, kind, delta, toolName) -> { };

    /**
     * 推一条增量。
     *
     * @param sessionId 归属会话（topic 段）
     * @param agentId   子代理 id（a+16hex / taskId，前端子代理视图的身份键）
     * @param kind      {@code text} | {@code reasoning} | {@code tool}
     * @param delta     增量内容；{@code kind=tool} 时为工具参数 JSON（可空）
     * @param toolName  工具名；仅 {@code kind=tool} 非空
     */
    void stream(String sessionId, String agentId, String kind, String delta, String toolName);

    /**
     * 带工具调用 id 的工具事件（{@code kind=tool} 出现 / {@code kind=tool_result} 完成）。
     *
     * <p>WHY 需要 id：右栏复用主对话的工具卡（{@code ToolCard} 的 OUT 区），结果必须按
     * {@code toolCallId} 挂回对应的那张卡；没有 id 只能按序猜，工具并发或重发时会挂错。
     *
     * <p>默认退化为 {@link #stream}（丢 id）：只产 call 不产 result 的实现（外部 CLI 一次性
     * 解析器）无需改动；ACP 等能拿到 id 的实现重写本方法。
     */
    default void toolEvent(String sessionId, String agentId, String kind, String toolCallId,
                           String toolName, String delta, Boolean isError) {
        stream(sessionId, agentId, kind, delta, toolName);
    }
}