package com.nexusai.infra.llm;

import com.anthropic.models.messages.ContentBlockParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.ToolCallDto;
import com.openai.core.JsonValue;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gemini thought signature 混合策略单测。
 *
 * <p>钉住四件事：
 * <ol>
 *   <li>响应侧能从 {@code extra_content} 取到真签名并封成 {@code gemini_tool_call} 信封；</li>
 *   <li>回放侧：真签名优先；没有则官方免检标签；非 Gemini 目标零改动；</li>
 *   <li>签名只贴第一个 tool_call；</li>
 *   <li>旧 1 参回放入口（modelName=null）不改变任何 wire（DeepSeek/Qwen 零影响）。</li>
 * </ol>
 */
class GeminiThoughtSignatureTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL = "gemini-4-hydrogen";

    // ───────────────────────── 响应侧 capture ─────────────────────────

    @Test
    @DisplayName("capture：extra_content.google.thought_signature → gemini_tool_call 信封")
    void captureBuildsEnvelope() {
        Map<String, JsonValue> props = Map.of(
            "extra_content", JsonValue.from(Map.of(
                "google", Map.of("thought_signature", "SIG-1"))));

        String envelope = GeminiThoughtSignature.capture(props);

        assertNotNull(envelope);
        assertEquals(GeminiThoughtSignature.KIND, ThinkingSignatureEnvelopes.kindOf(envelope));
        assertEquals("SIG-1", GeminiThoughtSignature.realSignature(envelope));
    }

    @Test
    @DisplayName("capture：没有 extra_content / 没有签名 → null（非 Gemini 分片零影响）")
    void captureWithoutSignatureReturnsNull() {
        assertNull(GeminiThoughtSignature.capture(Map.of()));
        assertNull(GeminiThoughtSignature.capture(Map.of(
            "extra_content", JsonValue.from(Map.of("google", Map.of())))));
        assertNull(GeminiThoughtSignature.capture(Map.of(
            "something_else", JsonValue.from("x"))));
    }

    @Test
    @DisplayName("流式 parseChunk → 累加器签名 → AssistantMessage.thinkingSignature")
    void parseChunkCarriesSignatureIntoAssistantMessage() throws Exception {
        ChatCompletionChunk chunk = chunk("{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":0,"
            + "\"model\":\"gemini-4-hydrogen\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
            + "\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
            + "\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"},"
            + "\"extra_content\":{\"google\":{\"thought_signature\":\"SIG-1\"}}}]},"
            + "\"finish_reason\":null}]}");

        OpenAiStreamState state = new OpenAiStreamState();
        OpenAiSdkProvider provider = new OpenAiSdkProvider();
        provider.parseChunk(chunk, state, null, null, null, ConcurrentHashMap.newKeySet());

        assertEquals("SIG-1", GeminiThoughtSignature.realSignature(
            state.toolCalls.get(0).signature));
        assertEquals(GeminiThoughtSignature.KIND,
            ThinkingSignatureEnvelopes.kindOf(provider.buildAssistantMessage(state).thinkingSignature()));
    }

    // ───────────────────────── 请求侧 restore ─────────────────────────

    @Test
    @DisplayName("restore：有真签名 → 回放真签名")
    void restoreRealSignature() {
        String envelope = envelope("SIG-1");
        ChatCompletionMessageFunctionToolCall call = buildCall(MODEL, envelope);
        assertEquals("SIG-1", signatureOf(call));
    }

    @Test
    @DisplayName("restore：没有签名（旧会话/中转站剥字段）→ 官方免检标签")
    void restoreFallsBackToSkipTag() {
        ChatCompletionMessageFunctionToolCall call = buildCall(MODEL, null);
        assertEquals(GeminiThoughtSignature.SKIP_TAG, signatureOf(call));
    }

    @Test
    @DisplayName("restore：非 Gemini 目标 → 不加 extra_content（DeepSeek/Qwen 字节不变）")
    void restoreNoopForNonGemini() {
        assertNull(signatureOf(buildCall("deepseek-chat", envelope("SIG-1"))));
        assertNull(signatureOf(buildCall("qwen4-max", null)));
    }

    @Test
    @DisplayName("restore：别的 provider 的信封 → 不复用，回落免检标签")
    void foreignEnvelopeIsNotReused() {
        ChatCompletionMessageFunctionToolCall call = buildCall(MODEL,
            "{\"kind\":\"responses_output\",\"items\":[]}");
        assertEquals(GeminiThoughtSignature.SKIP_TAG, signatureOf(call));
    }

    // ───────────────────────── wire 回放 ─────────────────────────

    @Test
    @DisplayName("回放：签名只贴第一个 tool_call，第二个不带")
    void replayAttachesOnlyToFirstToolCall() {
        ChatMessageDto m = assistantWithCalls(envelope("SIG-1"));

        List<ChatCompletionMessageParam> params = OpenAiSdkProvider.toSdkMessageParams(List.of(m), MODEL);
        List<ChatCompletionMessageFunctionToolCall> calls = params.get(0).asAssistant()
            .toolCalls().orElseThrow().stream()
            .map(c -> c.asFunction())
            .toList();

        assertEquals(2, calls.size());
        assertEquals("SIG-1", signatureOf(calls.get(0)));
        assertNull(signatureOf(calls.get(1)));
    }

    @Test
    @DisplayName("回放：旧 1 参入口（modelName=null）零改动")
    void legacyEntrypointDoesNotInject() {
        ChatMessageDto m = assistantWithCalls(envelope("SIG-1"));
        List<ChatCompletionMessageParam> params = OpenAiSdkProvider.toSdkMessageParams(List.of(m));
        List<ChatCompletionMessageFunctionToolCall> calls = params.get(0).asAssistant()
            .toolCalls().orElseThrow().stream()
            .map(c -> c.asFunction())
            .toList();
        assertNull(signatureOf(calls.get(0)));
    }

    // ───────────────────────── Anthropic 隔离 ─────────────────────────

    @Test
    @DisplayName("Anthropic 隔离：Gemini 信封当空签名，不冒充 Anthropic thinking signature")
    void anthropicIgnoresForeignEnvelope() {
        ChatMessageDto gemini = assistantWithThinking("think", envelope("SIG-1"));
        List<ContentBlockParam> blocks = new ArrayList<>();

        AnthropicSdkProvider.appendThinkingBlock(blocks, gemini);

        assertEquals(1, blocks.size());
        assertEquals("", blocks.get(0).asThinking().signature());
    }

    @Test
    @DisplayName("Anthropic 原始签名不被误清")
    void anthropicKeepsOwnRawSignature() {
        ChatMessageDto claude = assistantWithThinking("think", "EpoGCpcGAXLI2nx");
        List<ContentBlockParam> blocks = new ArrayList<>();

        AnthropicSdkProvider.appendThinkingBlock(blocks, claude);

        assertEquals("EpoGCpcGAXLI2nx", blocks.get(0).asThinking().signature());
    }

    @Test
    @DisplayName("isGeminiModel：中转站保留模型名即可命中")
    void geminiModelDetection() {
        assertTrue(GeminiThoughtSignature.isGeminiModel("gemini-4-hydrogen"));
        assertTrue(GeminiThoughtSignature.isGeminiModel("google/gemini-4-carbon"));
        assertTrue(!GeminiThoughtSignature.isGeminiModel("deepseek-chat"));
        assertTrue(!GeminiThoughtSignature.isGeminiModel(null));
    }

    // ───────────────────────── helpers ─────────────────────────

    private static ChatCompletionChunk chunk(String json) throws Exception {
        return com.openai.core.ObjectMappers.jsonMapper()
            .convertValue(JSON.readTree(json), ChatCompletionChunk.class);
    }

    private static String envelope(String signature) {
        return "{\"kind\":\"" + GeminiThoughtSignature.KIND + "\",\"signature\":\"" + signature + "\"}";
    }

    private static ChatCompletionMessageFunctionToolCall buildCall(String model, String stored) {
        ChatCompletionMessageFunctionToolCall.Builder b =
            ChatCompletionMessageFunctionToolCall.builder()
                .id("call_1")
                .type(JsonValue.from("function"))
                .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                    .name("read_file")
                    .arguments("{}")
                    .build());
        GeminiThoughtSignature.restore(b, stored, model);
        return b.build();
    }

    /** 读回 extra_content.google.thought_signature；没有 → null。 */
    private static String signatureOf(ChatCompletionMessageFunctionToolCall call) {
        JsonValue extra = call._additionalProperties().get("extra_content");
        if (extra == null) {
            return null;
        }
        JsonNode node = JSON.valueToTree(extra.convert(Object.class));
        return node.path("google").path("thought_signature").asText(null);
    }

    private static ChatMessageDto assistantWithThinking(String reasoning, String signature) {
        ChatMessageDto m = new ChatMessageDto(
            "m1", null, Role.assistant, "assistant", "", reasoning,
            List.of(), FinishReason.stop, null, null, "now", OffsetDateTime.now(),
            null, null, null, List.of(), List.of());
        return m.withThinkingSignature(signature);
    }

    private static ChatMessageDto assistantWithCalls(String thinkingSignature) {
        ChatMessageDto m = new ChatMessageDto(
            "m1", null, Role.assistant, "assistant", "", null,
            List.of(new ToolCallDto("c1", "read_file", "{}", null, null),
                new ToolCallDto("c2", "list_dir", "{}", null, null)),
            FinishReason.tool_calls, null, null, "now", OffsetDateTime.now(),
            null, null, null, List.of(), List.of());
        return m.withThinkingSignature(thinkingSignature);
    }
}