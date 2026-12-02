package com.nexusai.application.agent.acp;

import com.nexusai.application.agent.subagent.external.SubagentStreamSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ACP 子代理事件出口 · 必须走 {@code subagent_stream}（自带 agentId），⛔ 不挂主会话气泡。
 *
 * <h2>WHY（规则九 · 意图而非行为）</h2>
 * <p>2026-12-01 真机：主代理（协调者）派发 {@code acp-external} 子代理后，主会话气泡里出现
 * 重复的 PowerShell 工具卡。根因是 ACP 路径复用了 {@link AcpStreamPublisher} —— 它按父会话
 * 当前轮的 {@code assistantMessageId} 归属，子代理的正文/工具就混进了主代理气泡。
 * 本用例锁定：ACP 事件只走 {@link SubagentStreamSink}、永远带 agentId；工具结果带
 * {@code toolCallId} 实时推（右栏复用主对话 ToolCard 的 OUT 区，按 id 挂回对应卡片）。
 *
 * <h2>RED（改坏哪条红）</h2>
 * <ul>
 *   <li>适配器改回 {@code AcpStreamPublisher} / 丢掉 agentId ⇒ 用例 1 红（记录不到事件）；</li>
 *   <li>toolResult 不推 ⇒ 用例 4 红（工具卡运行中看不到结果）；</li>
 *   <li>工具事件不带 toolCallId ⇒ 用例 1/4 红（前端无法把结果挂回对应卡）。</li>
 * </ul>
 */
@DisplayName("[acp] AcpSubagentEventSink")
class AcpSubagentEventSinkTest {

    private record Push(String sessionId, String agentId, String kind, String toolCallId,
                        String toolName, String delta, Boolean isError) {
    }

    /** 记录型 sink：toolEvent 记录全部字段（stream 退化为不带 id 的普通增量）。 */
    private static final class RecordingSink implements SubagentStreamSink {
        final List<Push> events = new ArrayList<>();

        @Override
        public void stream(String sessionId, String agentId, String kind, String delta, String toolName) {
            events.add(new Push(sessionId, agentId, kind, null, toolName, delta, null));
        }

        @Override
        public void toolEvent(String sessionId, String agentId, String kind, String toolCallId,
                              String toolName, String delta, Boolean isError) {
            events.add(new Push(sessionId, agentId, kind, toolCallId, toolName, delta, isError));
        }
    }

    private static final String SID = "sess-1";
    private static final String AGENT = "a1234567890abcdef";

    @Test
    @DisplayName("正文/思考/工具都带 agentId 走子代理通道；工具带 toolCallId 与参数 JSON")
    void routesAllKindsWithAgentId() {
        RecordingSink sink = new RecordingSink();
        AcpEventSink acp = new AcpSubagentEventSink(sink, SID, AGENT);

        acp.chunk(SID, null, "hello", null);
        acp.chunk(SID, null, null, "thinking");
        acp.toolCall(SID, null, "t-1", "Bash", Map.of("command", "ls"));

        assertThat(sink.events).extracting(Push::kind).containsExactly("text", "reasoning", "tool");
        assertThat(sink.events).allSatisfy(p -> {
            assertThat(p.sessionId()).isEqualTo(SID);
            assertThat(p.agentId()).isEqualTo(AGENT);
        });
        assertThat(sink.events.get(0).delta()).isEqualTo("hello");
        assertThat(sink.events.get(1).delta()).isEqualTo("thinking");
        assertThat(sink.events.get(2).toolCallId()).isEqualTo("t-1");
        assertThat(sink.events.get(2).toolName()).isEqualTo("Bash");
        assertThat(sink.events.get(2).delta()).contains("\"command\"").contains("ls");
    }

    @Test
    @DisplayName("不返回 assistantMessageId（调用方据此知道不按主气泡归属）")
    void neverResolvesAssistantMessageId() {
        AcpEventSink acp = new AcpSubagentEventSink(new RecordingSink(), SID, AGENT);

        assertThat(acp.resolveAssistantMessageId(SID)).isNull();
    }

    @Test
    @DisplayName("工具参数为空 ⇒ delta 为空串（不写 null）")
    void emptyArgumentsBecomeEmptyString() {
        RecordingSink sink = new RecordingSink();
        AcpEventSink acp = new AcpSubagentEventSink(sink, SID, AGENT);

        acp.toolCall(SID, null, "t-1", "Read", null);

        assertThat(sink.events).hasSize(1);
        assertThat(sink.events.get(0).delta()).isEmpty();
    }

    @Test
    @DisplayName("工具结果实时推 kind=tool_result，带 toolCallId / 结果文本 / isError（挂回同一张卡）")
    void toolResultIsPushedWithCallId() {
        RecordingSink sink = new RecordingSink();
        AcpEventSink acp = new AcpSubagentEventSink(sink, SID, AGENT);

        acp.toolCall(SID, null, "t-1", "Bash", Map.of("command", "ls"));
        acp.toolResult(SID, null, "t-1", "a.txt\nb.txt", false, 42L);

        assertThat(sink.events).hasSize(2);
        Push result = sink.events.get(1);
        assertThat(result.kind()).isEqualTo("tool_result");
        assertThat(result.toolCallId()).isEqualTo("t-1");
        assertThat(result.delta()).isEqualTo("a.txt\nb.txt");
        assertThat(result.isError()).isFalse();
    }
}