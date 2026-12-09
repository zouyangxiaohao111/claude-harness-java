package com.nexusai.infra.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;

import java.io.IOException;

/**
 * OpenAI 兼容流式响应的「必填字段修复」装饰器（Decorator / 责任链）。
 *
 * <p><b>上游事实</b>：部分 OpenAI 兼容实现（实测 Gemini 的 {@code /v1beta/openai}）在流式
 * tool_call 分片里不发 {@code delta.tool_calls[].index}，而 openai-java 把它定义为必填原始类型
 * ⇒ 反序列化抛 {@code OpenAIInvalidDataException: `index` is not set}，读循环只能丢弃该分片
 * ⇒ 工具调用与正文全丢，最终 {@code NO_ASSISTANT_TEXT}（2026-12-06 实测日志）。
 * 同类问题：spring-projects/spring-ai#7344（Gemini 与 SambaNova 均缺 index）。
 *
 * <p><b>WHY 不按 host / 模型名选择</b>：走中转站时 baseUrl 是用户自己的域名，host 判据失效；
 * 模型名也可能被中转站改名。因此本装饰器对<b>所有</b> openai_compatible 流式响应统一生效，
 * 只做「缺什么补什么」：
 * <ul>
 *   <li>{@code tool_calls[].index}：带 id = 新调用（0,1,…），无 id = 上一个调用的续片；</li>
 *   <li>{@code choices[].index}：缺失时补 0（本仓不请求 n&gt;1）。</li>
 * </ul>
 * <b>合规分片零改动</b>：字段已存在的响应一个字节都不改；非 SSE / 非 JSON / {@code [DONE]}
 * 原样透传。解析失败也不拦，交回原行让 SDK 自己报错（不把上游问题改成静默丢行）。
 *
 * <p>挂在 SDK 的 OkHttp 链上（{@code OpenAiSdkProvider.buildClient} 无条件注册）：OkHttp
 * Interceptor 本身就是标准装饰链，只包装响应体，不改请求、不改参数、不改业务。
 */
final class OpenAiSseSchemaRepairInterceptor implements Interceptor {

    @Override
    public Response intercept(Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        ResponseBody body = response.body();
        if (body == null) {
            return response;
        }
        MediaType contentType = body.contentType();
        if (contentType == null
            || !"text".equalsIgnoreCase(contentType.type())
            || !"event-stream".equalsIgnoreCase(contentType.subtype())) {
            return response;
        }
        SseSchemaRepairRewriter rewriter = new SseSchemaRepairRewriter();
        Source source = new IndexingSource(body.source(), rewriter);
        return response.newBuilder()
            .body(ResponseBody.create(Okio.buffer(source), contentType, -1L))
            .build();
    }

    /**
     * 单行 SSE 改写器（可单测）：{@code data: {json}} 行按需补必填字段，其余行原样返回。
     *
     * <p>状态（nextIndex/lastIndex）按一条响应流独立持有 —— 一个响应里多个 tool_call 从 0 递增。
     */
    static final class SseSchemaRepairRewriter {
        private static final ObjectMapper JSON = new ObjectMapper();
        private int nextIndex = 0;
        private int lastIndex = -1;

        String rewrite(String line) {
            if (line == null || line.isEmpty()) {
                return line;
            }
            boolean crlf = line.endsWith("\r");
            String payload = crlf ? line.substring(0, line.length() - 1) : line;
            if (!payload.startsWith("data:")) {
                return line;
            }
            String data = payload.substring("data:".length()).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) {
                return line;
            }
            try {
                JsonNode parsed = JSON.readTree(data);
                if (!(parsed instanceof ObjectNode root)) {
                    return line;
                }
                boolean changed = false;
                JsonNode choices = root.path("choices");
                if (choices.isArray()) {
                    for (JsonNode choiceNode : choices) {
                        if (!(choiceNode instanceof ObjectNode choice)) {
                            continue;
                        }
                        if (!choice.has("index")) {
                            choice.put("index", 0);
                            changed = true;
                        }
                        JsonNode delta = choice.path("delta");
                        if (!(delta instanceof ObjectNode)) {
                            continue;
                        }
                        JsonNode toolCalls = delta.path("tool_calls");
                        if (!toolCalls.isArray()) {
                            continue;
                        }
                        for (JsonNode callNode : toolCalls) {
                            if (!(callNode instanceof ObjectNode call)) {
                                continue;
                            }
                            if (call.has("index")) {
                                continue;
                            }
                            // 带 id = 新的 tool_call；无 id = 上一个 tool_call 的续片（Spring AI 同判据）
                            if (call.hasNonNull("id")) {
                                lastIndex = nextIndex++;
                            }
                            call.put("index", Math.max(lastIndex, 0));
                            changed = true;
                        }
                    }
                }
                // 必须保留 SSE 的 data: 前缀，否则 SDK 看不到事件（写回时统一加一个空格）
                return changed ? "data: " + JSON.writeValueAsString(root) : line;
            } catch (Exception e) {
                return line;
            }
        }
    }

    /** 行缓冲 Source：只在凑齐一整行时改写，保证流式增量不被整包缓冲。 */
    static final class IndexingSource extends ForwardingSource {
        private final SseSchemaRepairRewriter rewriter;
        private final Buffer pending = new Buffer();
        private final Buffer out = new Buffer();
        private boolean eof;

        IndexingSource(Source delegate, SseSchemaRepairRewriter rewriter) {
            super(delegate);
            this.rewriter = rewriter;
        }

        @Override
        public long read(Buffer sink, long byteCount) throws IOException {
            while (out.size() == 0) {
                if (eof) {
                    return -1L;
                }
                long newline = pending.indexOf((byte) '\n');
                if (newline >= 0) {
                    String line = pending.readUtf8(newline);
                    pending.skip(1);
                    out.writeUtf8(rewriter.rewrite(line)).writeUtf8("\n");
                    continue;
                }
                long read = super.read(pending, 8192);
                if (read == -1L) {
                    eof = true;
                    if (pending.size() > 0) {
                        out.writeUtf8(rewriter.rewrite(pending.readUtf8()));
                    }
                }
            }
            return out.read(sink, byteCount);
        }
    }
}