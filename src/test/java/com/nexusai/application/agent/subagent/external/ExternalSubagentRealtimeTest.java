package com.nexusai.application.agent.subagent.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.eventbus.ws.SubagentStreamEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 外部 CLI 子代理的<b>实时输出可见</b>（正文/思考/工具推给前端）。
 *
 * <h2>WHY（规则九 · 意图而非行为）</h2>
 * <p>旧实现把解析器增量推给 {@code AcpStreamPublisher.chunk(sessionId, assistantMessageId, ...)}，
 * 而子代理是<b>异步</b>的 —— {@code resolveAssistantMessageId} 常为 null ⇒ 推送被静默跳过
 * （右栏子代理视图运行中永远是空的）；即便非空也会把子代理内容混进主代理气泡。
 *
 * <p>⇒ 本组用例钉住三件承重事实：
 * <ol>
 *   <li><b>无 assistantMessageId 也推</b>：sink 注入后，text/reasoning/tool 三种增量全部到达，不经过
 *       任何 assistant 消息 id 判定（无 Spring 环境即「取不到 id」的最坏情况）。</li>
 *   <li><b>载荷形状</b>：type={@code subagent_stream}、agentId/kind/delta/toolName 对得上，
 *       且不带 {@code userMessageId}（不冒充主会话消息）。</li>
 *   <li><b>投递地址</b>：生产实现在会话流 topic {@code /topic/sessions/{sid}/stream} 上发，
 *       前端已有订阅，无需新开通道。</li>
 * </ol>
 *
 * <h2>RED（改坏哪条红）</h2>
 * <ul>
 *   <li>把 wireRealtime 改回复用 AcpStreamPublisher/依赖 assistantMessageId ⇒ 用例 1 红（零增量）；</li>
 *   <li>tool 事件漏带 toolName（或把参数塞进 text）⇒ 用例 1 红；</li>
 *   <li>topic 改成子代理私有路径 ⇒ 用例 3 红（前端 useChatSocket 不订阅它）。</li>
 * </ul>
 */
@DisplayName("[external-agent] 子代理实时输出")
class ExternalSubagentRealtimeTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SID = "sess-realtime-1";
    private static final String AGENT = "a0123456789abcdef";

    /** 记录型 sink（不启动 Spring / WebSocket）。 */
    private static final class RecordingSink implements SubagentStreamSink {
        final List<String[]> events = new ArrayList<>();

        @Override
        public void stream(String sessionId, String agentId, String kind, String delta, String toolName) {
            events.add(new String[]{sessionId, agentId, kind, delta, toolName});
        }
    }

    @Test
    @DisplayName("无 assistantMessageId（无 Spring 环境）也照推：正文 / 思考 / 工具三种增量都到 sink")
    void pushesWithoutAssistantMessageId() {
        // 无 Spring 实例 ⇒ resolveAssistantMessageId 必为 null —— 旧实现在这里直接 return。
        assertThat(com.nexusai.application.agent.acp.AcpStreamPublisher.current()
                .resolveAssistantMessageId(SID))
                .as("无 Spring 环境必须取不到 assistantMessageId（这正是旧实现丢推送的前置条件）")
                .isNull();

        ExternalStreamParser.Accumulator acc = ExternalStreamParser.accumulator("claude-stream-json");
        RecordingSink sink = new RecordingSink();
        ExternalAgentRunner.wireRealtime(acc, SID, AGENT, sink);

        acc.acceptLine("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"你好\"}}");
        acc.acceptLine("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"先看目录\"}}");
        acc.acceptLine("{\"type\":\"assistant\",\"message\":{\"content\":["
                + "{\"type\":\"tool_use\",\"name\":\"Bash\",\"input\":{\"command\":\"ls\"}}]}}");

        assertThat(sink.events).hasSize(3);
        assertThat(sink.events.get(0)).containsExactly(SID, AGENT, "text", "你好", null);
        assertThat(sink.events.get(1)).containsExactly(SID, AGENT, "reasoning", "先看目录", null);
        assertThat(sink.events.get(2)[2]).isEqualTo("tool");
        assertThat(sink.events.get(2)[4]).isEqualTo("Bash");
        assertThat(sink.events.get(2)[3]).contains("ls");
    }

    @Test
    @DisplayName("sessionId / agentId 缺失 ⇒ 不推（无归属的增量不落任何视图）")
    void skipsWithoutIdentity() {
        RecordingSink sink = new RecordingSink();
        ExternalStreamParser.Accumulator acc = ExternalStreamParser.accumulator("claude-stream-json");
        ExternalAgentRunner.wireRealtime(acc, " ", AGENT, sink);
        ExternalAgentRunner.wireRealtime(acc, SID, null, sink);
        acc.acceptLine("{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"x\"}}");
        assertThat(sink.events).isEmpty();
    }

    @Test
    @DisplayName("事件形状：type=subagent_stream + agentId/kind/delta/toolName，且不带 userMessageId")
    void eventPayloadShape() throws Exception {
        SubagentStreamEvent text = SubagentStreamEvent.text(SID, AGENT, "hi");
        JsonNode node = JSON.readTree(JSON.writeValueAsString(text));
        assertThat(node.path("type").asText()).isEqualTo("subagent_stream");
        assertThat(node.path("sessionId").asText()).isEqualTo(SID);
        assertThat(node.path("agentId").asText()).isEqualTo(AGENT);
        assertThat(node.path("kind").asText()).isEqualTo("text");
        assertThat(node.path("delta").asText()).isEqualTo("hi");
        assertThat(node.has("userMessageId")).as("不得冒充主会话消息").isFalse();
        assertThat(node.has("toolName")).as("非 tool 增量不带 toolName").isFalse();

        SubagentStreamEvent tool = SubagentStreamEvent.tool(SID, AGENT, "Bash", "{\"command\":\"ls\"}");
        JsonNode toolNode = JSON.readTree(JSON.writeValueAsString(tool));
        assertThat(toolNode.path("kind").asText()).isEqualTo("tool");
        assertThat(toolNode.path("toolName").asText()).isEqualTo("Bash");
        assertThat(toolNode.path("delta").asText()).isEqualTo("{\"command\":\"ls\"}");

        SubagentStreamEvent result = SubagentStreamEvent.toolResult(SID, AGENT, "t-1", "a.txt", true);
        JsonNode resultNode = JSON.readTree(JSON.writeValueAsString(result));
        assertThat(resultNode.path("kind").asText()).isEqualTo("tool_result");
        assertThat(resultNode.path("toolCallId").asText()).isEqualTo("t-1");
        assertThat(resultNode.path("delta").asText()).isEqualTo("a.txt");
        assertThat(resultNode.path("isError").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("生产实现投递到会话流 topic（前端已有订阅，不新开通道）+ 盖会话内 seq")
    void publisherSendsToSessionStreamTopic() {
        SimpMessagingTemplate ws = mock(SimpMessagingTemplate.class);
        SubagentStreamPublisher publisher = new SubagentStreamPublisher();
        publisher.setWsTemplate(ws);

        publisher.stream(SID, AGENT, "text", "hi", null);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(ws).convertAndSend(eq("/topic/sessions/" + SID + "/stream"), captor.capture());
        assertThat(captor.getValue()).isInstanceOf(SubagentStreamEvent.class);
        SubagentStreamEvent sent = (SubagentStreamEvent) captor.getValue();
        assertThat(sent.getAgentId()).isEqualTo(AGENT);
        assertThat(sent.getKind()).isEqualTo("text");
        assertThat(sent.getDelta()).isEqualTo("hi");
        assertThat(sent.getSeq()).as("StreamEventSeq 必须盖序号（前端缺口检测依赖它）").isGreaterThan(0);
    }

    @Test
    @DisplayName("推送失败 best-effort：ws 抛错不向外冒泡（外部进程不受影响）")
    void publisherSwallowsFailures() {
        SimpMessagingTemplate ws = mock(SimpMessagingTemplate.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("broker down"))
                .when(ws).convertAndSend(eq("/topic/sessions/" + SID + "/stream"), any(Object.class));
        SubagentStreamPublisher publisher = new SubagentStreamPublisher();
        publisher.setWsTemplate(ws);

        publisher.stream(SID, AGENT, "text", "hi", null);   // 不抛即通过

        // 无 wsTemplate（无 Spring 环境）同样静默
        new SubagentStreamPublisher().stream(SID, AGENT, "text", "hi", null);
    }
}