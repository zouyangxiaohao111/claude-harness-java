package com.nexusai.application.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.nexusai.application.agent.subagent.AgentDefinition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ACP 常驻会话 · 同一 session 多轮 prompt（steering）与 session/resume。
 *
 * <p>用 {@link FakeAcpServer} 的内存管道走与生产同一条握手/分发链
 * （{@link AcpConversation#handshake}），不启真进程、不需要模型密钥。
 */
@DisplayName("[acp] AcpConversation 多轮 / resume")
class AcpConversationTest {

    private static final String FAKE_BIN = "fake-acp";

    @Test
    @DisplayName("同一 session 二次 prompt：只有一次 session/new，第二轮带上一轮上下文")
    void secondPromptReusesSameSession() throws Exception {
        List<String> seenPrompts = new CopyOnWriteArrayList<>();
        try (FakeAcpServer server = new FakeAcpServer().start()) {
            server.on("initialize", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(), Map.of("protocolVersion", 1))));
            server.on("session/new", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(), Map.of("sessionId", "s-multi"))));
            server.on("session/prompt", frame -> {
                String text = frame.path("params").path("prompt").get(0).path("text").asText();
                seenPrompts.add(text);
                // 第二轮的回包里能看到第一轮的暗号 ⇒ 上下文仍在
                String answer = seenPrompts.size() == 1 ? "收到" : "紫罗兰42";
                server.notifyClient("session/update", Map.of(
                        "sessionId", "s-multi",
                        "update", Map.of("sessionUpdate", "agent_message_chunk",
                                "content", Map.of("type", "text", "text", answer))));
                return List.of(FakeAcpServer.response(frame.get("id").asLong(),
                        Map.of("stopReason", "end_turn")));
            });
            AcpTransport transport = server.clientTransport();

            try (AcpConversation conversation = AcpConversation.handshake(
                    transport, null, spec(), def(), null, null, null, null,
                    AcpEventSink.NOOP, null, null)) {

                AcpConversation.Turn first = conversation.prompt("记住暗号：紫罗兰42，只回复收到");
                AcpConversation.Turn second = conversation.prompt("刚才的暗号是什么");

                assertThat(conversation.sessionId()).isEqualTo("s-multi");
                assertThat(first.status()).isEqualTo("completed");
                assertThat(first.stopReason()).isEqualTo("end_turn");
                assertThat(first.text()).isEqualTo("收到");
                assertThat(second.text()).isEqualTo("紫罗兰42");
                assertThat(seenPrompts).containsExactly(
                        "记住暗号：紫罗兰42，只回复收到", "刚才的暗号是什么");

                // 关键：第二轮没有新建会话
                assertThat(received(server, "session/new")).hasSize(1);
                List<JsonNode> prompts = received(server, "session/prompt");
                assertThat(prompts).hasSize(2);
                for (JsonNode prompt : prompts) {
                    assertThat(prompt.path("params").path("sessionId").asText()).isEqualTo("s-multi");
                }
            }
        }
    }

    @Test
    @DisplayName("resume：只发 session/resume，不发 session/new，后续 prompt 用恢复的 sessionId")
    void resumeUsesSessionResume() throws Exception {
        try (FakeAcpServer server = new FakeAcpServer().start()) {
            server.on("initialize", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(), Map.of("protocolVersion", 1))));
            server.on("session/resume", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(),
                            Map.of("sessionId", "s-resumed", "models", Map.of()))));
            server.on("session/prompt", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(), Map.of("stopReason", "end_turn"))));
            AcpTransport transport = server.clientTransport();

            try (AcpConversation conversation = AcpConversation.handshake(
                    transport, null, spec(), def(), "s-resumed", null, null, null,
                    AcpEventSink.NOOP, null, null)) {

                conversation.prompt("继续");

                assertThat(conversation.sessionId()).isEqualTo("s-resumed");
                JsonNode resume = received(server, "session/resume").get(0);
                assertThat(resume.path("params").path("sessionId").asText()).isEqualTo("s-resumed");
                assertThat(resume.path("params").path("cwd").asText()).isNotBlank();
                assertThat(resume.path("params").path("mcpServers").isArray()).isTrue();
                assertThat(received(server, "session/new")).isEmpty();
                assertThat(received(server, "session/prompt").get(0)
                        .path("params").path("sessionId").asText()).isEqualTo("s-resumed");
            }
        }
    }

    @Test
    @DisplayName("steering：第一轮未结算时发第二轮，两轮都能拿到 result")
    void steeringWhileFirstTurnInFlight() throws Exception {
        CompletableFuture<Long> firstPromptId = new CompletableFuture<>();
        CompletableFuture<Long> secondPromptId = new CompletableFuture<>();
        try (FakeAcpServer server = new FakeAcpServer().start()) {
            server.on("initialize", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(), Map.of("protocolVersion", 1))));
            server.on("session/new", frame -> List.of(
                    FakeAcpServer.response(frame.get("id").asLong(), Map.of("sessionId", "s-steer"))));
            server.on("session/prompt", frame -> {
                long id = frame.get("id").asLong();
                if (!firstPromptId.isDone()) {
                    firstPromptId.complete(id); // 先挂起，等第二轮到达再一起结算
                } else {
                    secondPromptId.complete(id);
                    // 两轮都到齐后才回包：证明并发请求可同时挂在途
                    CompletableFuture.runAsync(() -> {
                        server.respond(firstPromptId.join(), Map.of("stopReason", "end_turn"));
                        server.respond(id, Map.of("stopReason", "end_turn"));
                    });
                }
                return List.of();
            });
            AcpTransport transport = server.clientTransport();

            try (AcpConversation conversation = AcpConversation.handshake(
                    transport, null, spec(), def(), null, null, null, null,
                    AcpEventSink.NOOP, null, null)) {

                CompletableFuture<AcpConversation.Turn> steer = conversation.steer("别数了，只回复 STEER_OK");
                AcpConversation.Turn first = conversation.prompt("从1数到200");

                assertThat(first.stopReason()).isEqualTo("end_turn");
                assertThat(steer.get(5, TimeUnit.SECONDS).stopReason()).isEqualTo("end_turn");
                assertThat(received(server, "session/prompt")).hasSize(2);
                assertThat(received(server, "session/new")).hasSize(1);
            }
        }
    }

    private static AcpRuntimeSpec spec() {
        return new AcpRuntimeSpec("acp", FAKE_BIN, List.of(), Map.of(), null,
                Path.of(System.getProperty("java.io.tmpdir", ".")),
                5_000L, AcpPermissionBridge.POLICY_REJECT);
    }

    private static AgentDefinition.ExternalAgentDefinition def() {
        return AgentDefinition.ExternalAgentDefinition
                .builder("test-acp", "test", "test", "")
                .runtime("acp").build();
    }

    private static List<JsonNode> received(FakeAcpServer server, String method) {
        return server.received().stream()
                .filter(frame -> method.equals(frame.path("method").asText("")))
                .toList();
    }
}