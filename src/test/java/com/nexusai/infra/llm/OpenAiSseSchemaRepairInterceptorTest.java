package com.nexusai.infra.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okio.Buffer;
import okio.BufferedSource;
import okio.Okio;
import okio.Source;
import okio.Timeout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OpenAiSseSchemaRepairInterceptor.SseSchemaRepairRewriter} 单测。
 *
 * <p>钉住三件事：
 * <ol>
 *   <li>缺 {@code tool_calls[].index} 的分片被补号（带 id = 新调用，无 id = 续片）；</li>
 *   <li>合规分片与非 data 行<b>逐字不变</b>（不能为了兼容 Gemini 改动正常 provider 的 wire）；</li>
 *   <li>行被拆到多次 read 也能正确补齐（流式边界不是按行到达的）。</li>
 * </ol>
 *
 * <p>判据不依赖 host / 模型名 —— 中转站（自定义 baseUrl）同样命中。
 */
class OpenAiSseSchemaRepairInterceptorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 每条响应一个 rewriter（生产代码也是 per-response 新建），测试间不能共享计数状态。 */
    private OpenAiSseSchemaRepairInterceptor.SseSchemaRepairRewriter REWRITER;

    @BeforeEach
    void freshRewriter() {
        REWRITER = new OpenAiSseSchemaRepairInterceptor.SseSchemaRepairRewriter();
    }

    @Test
    @DisplayName("合规文本分片：逐字不变")
    void compliantTextChunkIsUnchanged() {
        String chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}";
        assertEquals(chunk, REWRITER.rewrite(chunk));
    }

    @Test
    @DisplayName("Gemini 形态：两个整块 tool_call 无 index → 补 0、1")
    void wholeToolCallsWithoutIndexAreNumbered() throws Exception {
        String a = REWRITER.rewrite("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}]}}]}");
        String b = REWRITER.rewrite("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"call_b\",\"type\":\"function\",\"function\":{\"name\":\"list_dir\",\"arguments\":\"{}\"}}]}}]}");

        assertEquals(0, toolCallIndex(a));
        assertEquals(1, toolCallIndex(b));
        assertTrue(a.contains("call_a"));
        assertTrue(b.contains("call_b"));
    }

    @Test
    @DisplayName("续片无 id → 沿用上一个 tool_call 的 index")
    void continuationWithoutIdKeepsLastIndex() throws Exception {
        REWRITER.rewrite("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"p\"}}]}}]}");
        String fragment = REWRITER.rewrite("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"function\":{\"arguments\":\"ath\\\":1}\"}}]}}]}");
        assertEquals(0, toolCallIndex(fragment));
    }

    @Test
    @DisplayName("已带 index 的分片逐字不变（不能给正常 provider 重排号）")
    void existingIndexIsUntouched() {
        String chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":7,\"id\":\"x\",\"type\":\"function\",\"function\":{\"name\":\"t\",\"arguments\":\"{}\"}}]}}]}";
        assertEquals(chunk, REWRITER.rewrite(chunk));
    }

    @Test
    @DisplayName("choices[].index 缺失时补 0")
    void choiceIndexAddedWhenMissing() throws Exception {
        String out = REWRITER.rewrite("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}");
        JsonNode choices = JSON.readTree(out.substring("data:".length()).trim()).path("choices");
        assertEquals(0, choices.get(0).path("index").asInt());
    }

    @Test
    @DisplayName("非 data 行与 [DONE] 原样透传")
    void nonDataAndDoneLinesAreUntouched() {
        assertEquals("", REWRITER.rewrite(""));
        assertEquals("event: message", REWRITER.rewrite("event: message"));
        assertEquals("data: [DONE]", REWRITER.rewrite("data: [DONE]"));
        assertEquals(": keep-alive", REWRITER.rewrite(": keep-alive"));
    }

    @Test
    @DisplayName("行跨多次 read 到达也能补齐（流式边界）")
    void splitLineAcrossReadsIsRepaired() {
        String sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{}\"}}]}}]}\n\n";
        Source trickle = trickle(sse, 7);
        BufferedSource out = Okio.buffer(new OpenAiSseSchemaRepairInterceptor.IndexingSource(
            trickle, new OpenAiSseSchemaRepairInterceptor.SseSchemaRepairRewriter()));
        try {
            String result = out.readUtf8();
            assertTrue(result.contains("\"index\":0"));
            assertTrue(result.contains("call_a"));
        } catch (Exception e) {
            throw new AssertionError("读取失败: " + e, e);
        }
    }

    private static int toolCallIndex(String sseLine) throws Exception {
        String data = sseLine.substring("data:".length()).trim();
        return JSON.readTree(data).path("choices").get(0).path("delta").path("tool_calls").get(0).path("index").asInt();
    }

    /** 每次最多吐 step 字节的 Source，模拟 TCP 分包。 */
    private static Source trickle(String text, int step) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new Source() {
            private int pos = 0;

            @Override
            public long read(Buffer sink, long byteCount) {
                if (pos >= bytes.length) {
                    return -1L;
                }
                int n = Math.min(step, bytes.length - pos);
                sink.write(bytes, pos, n);
                pos += n;
                return n;
            }

            @Override
            public Timeout timeout() {
                return Timeout.NONE;
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    @DisplayName("修复只增字段，不改工具名与参数")
    void repairDoesNotAlterPayloadFields() throws Exception {
        String out = REWRITER.rewrite("data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{\\\"path\\\":\\\"a.txt\\\"}\"}}]}}]}");
        assertFalse(out.contains("\"index\":null"));
        JsonNode call = JSON.readTree(out.substring("data:".length()).trim())
            .path("choices").get(0).path("delta").path("tool_calls").get(0);
        assertEquals("write_file", call.path("function").path("name").asText());
        assertEquals("{\"path\":\"a.txt\"}", call.path("function").path("arguments").asText());
    }
}