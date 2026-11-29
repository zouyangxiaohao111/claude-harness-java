package com.nexusai.application.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.nexusai.application.agent.subagent.AgentDefinition;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真机 E2E · {@code agy acp} 的三件事：initialize（4 种 authMethods）/ session/new（模型列表）
 * / 同一 session 二次 prompt（上下文延续），以及<b>换一个进程</b>用 session/resume 恢复。
 *
 * <p>默认<b>跳过</b>：{@code NEXUSAI_ACP_AGY_E2E=1} 才跑（需要本机装 agy 且能出网）。
 * 出口代理经 {@code NEXUSAI_ACP_PROXY} 或默认 {@code 127.0.0.1:7897} 注入子进程 ——
 * agy（Google）在本机直连不通。
 *
 * <p>证据口径：断言之外把 initialize/session/turn 原文打到 stdout，便于回报真机原始输出。
 */
@DisplayName("[acp] 真机 agy 多轮 / resume E2E（默认跳过）")
class AcpRealAgyConversationTest {

    private static final String AGY = "C:/Users/WIN/AppData/Local/agy/bin/agy.exe";

    @Test
    void agyMultiTurnAndResume() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("NEXUSAI_ACP_AGY_E2E")),
                "NEXUSAI_ACP_AGY_E2E!=1，跳过真机 E2E");
        Assumptions.assumeTrue(Files.isExecutable(Path.of(AGY)), "本机未找到 agy: " + AGY);

        Path cwd = Path.of(System.getProperty("java.io.tmpdir"));
        String acpSessionId;
        String firstAnswer;
        String secondAnswer;

        // ── 第一进程：initialize → session/new → 两轮 prompt ──
        try (AcpConversation conversation = AcpConversation.open(
                spec(cwd), def(), null, null, null, AcpEventSink.NOOP, null, null)) {

            JsonNode init = conversation.initializeResult();
            System.out.println("[agy-e2e] initialize=" + init);
            assertThat(init.path("protocolVersion").asInt()).isGreaterThanOrEqualTo(1);
            assertThat(init.path("authMethods")).hasSize(4);
            List<String> authIds = new ArrayList<>();
            init.path("authMethods").forEach(m -> authIds.add(m.path("id").asText()));
            assertThat(authIds).contains("oauth-personal", "oauth-business",
                    "gemini-api-key", "agent-platform");

            JsonNode sessionInfo = conversation.sessionInfo();
            System.out.println("[agy-e2e] session/new=" + sessionInfo);
            JsonNode models = sessionInfo.path("models").path("availableModels");
            assertThat(models.isArray()).isTrue();
            assertThat(models).isNotEmpty();
            System.out.println("[agy-e2e] sessionId=" + conversation.sessionId()
                    + " models=" + models.size());

            AcpConversation.Turn first =
                    conversation.prompt("记住暗号：紫罗兰42。只回复两个字：收到");
            firstAnswer = first.text();
            System.out.println("[agy-e2e] turn1=" + first);
            assertThat(first.status()).isEqualTo("completed");

            AcpConversation.Turn second = conversation.prompt("我刚才让你记的暗号是什么？只回答暗号本身");
            secondAnswer = second.text();
            System.out.println("[agy-e2e] turn2=" + second);
            assertThat(second.status()).isEqualTo("completed");

            acpSessionId = conversation.sessionId();
            assertThat(acpSessionId).isNotBlank();
        }

        // 同一 session 的第二轮必须能带出第一轮的暗号（上下文延续，不是新会话）
        System.out.println("[agy-e2e] turn1.text=" + firstAnswer + " turn2.text=" + secondAnswer);
        assertThat(secondAnswer).contains("紫罗兰");

        // ── 第二进程：initialize → session/resume(上面的 sessionId) → prompt ──
        try (AcpConversation resumed = AcpConversation.resume(
                spec(cwd), acpSessionId, def(), null, null, null, AcpEventSink.NOOP, null, null)) {

            System.out.println("[agy-e2e] resume.sessionId=" + resumed.sessionId()
                    + " resume.result=" + resumed.sessionInfo());
            assertThat(resumed.sessionId()).isEqualTo(acpSessionId);

            AcpConversation.Turn third = resumed.prompt("我让你记的暗号是什么？只回答暗号本身");
            System.out.println("[agy-e2e] turn3(after resume)=" + third);
            assertThat(third.status()).isEqualTo("completed");
            assertThat(third.text()).contains("紫罗兰");
        }
    }

    /**
     * 运行中追加 prompt（steering）：第一轮还没结算就往同一 session 再发一条，
     * 两轮都必须拿到 result，且第二条的正文被对端采纳。
     */
    @Test
    void agyAcceptsSteerWhileTurnInFlight() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("NEXUSAI_ACP_AGY_E2E")),
                "NEXUSAI_ACP_AGY_E2E!=1，跳过真机 E2E");
        Assumptions.assumeTrue(Files.isExecutable(Path.of(AGY)), "本机未找到 agy: " + AGY);

        Path cwd = Path.of(System.getProperty("java.io.tmpdir"));
        try (AcpConversation conversation = AcpConversation.open(
                spec(cwd), def(), null, null, null, AcpEventSink.NOOP, null, null)) {

            java.util.concurrent.CompletableFuture<AcpConversation.Turn> steer =
                    conversation.steer("别数了，只回复 STEER_OK");
            AcpConversation.Turn first =
                    conversation.prompt("请从1数到200，每个数字之间写一个逗号，不要省略");

            AcpConversation.Turn second = steer.get(180, java.util.concurrent.TimeUnit.SECONDS);
            System.out.println("[agy-e2e] steer turn1=" + first);
            System.out.println("[agy-e2e] steer turn2=" + second);

            assertThat(first.stopReason()).isNotBlank();
            assertThat(second.stopReason()).isNotBlank();
            assertThat(second.text()).contains("STEER_OK");
        }
    }

    private static AcpRuntimeSpec spec(Path cwd) {
        Map<String, String> env = new LinkedHashMap<>();
        String proxy = System.getenv("NEXUSAI_ACP_PROXY") == null
                ? "http://127.0.0.1:7897" : System.getenv("NEXUSAI_ACP_PROXY");
        env.put("HTTPS_PROXY", proxy);
        env.put("HTTP_PROXY", proxy);
        env.put("NEXUSAI_SUBAGENT_DEPTH", "1");
        return new AcpRuntimeSpec("acp", AGY, List.of("acp"), Map.copyOf(env), null,
                cwd.toAbsolutePath(), 180_000L, AcpPermissionBridge.POLICY_REJECT);
    }

    private static AgentDefinition.ExternalAgentDefinition def() {
        return AgentDefinition.ExternalAgentDefinition
                .builder("agy-e2e", "e2e", "e2e", "")
                .runtime("acp").build();
    }
}