package com.nexusai.infra.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.core.http.HttpResponseFor;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawContentBlockDeltaEvent;
import com.anthropic.models.messages.RawContentBlockStartEvent;
import com.anthropic.models.messages.RawMessageDeltaEvent;
import com.anthropic.models.messages.RawMessageStartEvent;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.ThinkingConfigEnabled;
import com.anthropic.models.messages.ThinkingConfigParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoice;
import com.anthropic.models.messages.ToolChoiceTool;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.BashCodeExecutionToolResultBlockParam;
import com.anthropic.models.messages.CodeExecutionToolResultBlockParam;
import com.anthropic.models.messages.ContainerUploadBlockParam;
import com.anthropic.models.messages.DocumentBlockParam;
import com.anthropic.models.messages.MidConversationSystemBlockParam;
import com.anthropic.models.messages.RedactedThinkingBlockParam;
import com.anthropic.models.messages.SearchResultBlockParam;
import com.anthropic.models.messages.ServerToolUseBlockParam;
import com.anthropic.models.messages.TextEditorCodeExecutionToolResultBlockParam;
import com.anthropic.models.messages.ThinkingBlockParam;
import com.anthropic.models.messages.ToolReferenceBlockParam;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolSearchToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.WebFetchToolResultBlockParam;
import com.anthropic.models.messages.WebSearchToolResultBlockParam;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.api.ApiErrors;
import com.nexusai.application.agent.compact.MicroCompactor;
import com.nexusai.application.agent.compact.MicroCompactResult;
import com.nexusai.application.agent.compact.PostCompactionState;
import com.nexusai.application.agent.tool.AgentUsage;
import com.nexusai.application.agent.prompt.CacheScope;
import com.nexusai.application.agent.prompt.PromptCaching;
import com.nexusai.application.agent.prompt.SystemPromptBlock;
import com.nexusai.application.agent.prompt.SystemPromptBlocksBuilder;
import com.nexusai.application.agent.recovery.ErrorClassifier;
import com.nexusai.application.agent.recovery.RetryDelayCalculator;
import com.nexusai.application.agent.recovery.RetryOptions;
import com.nexusai.application.agent.recovery.TransientErrorHandler;
import com.nexusai.application.agent.recovery.WithRetryEngine;
import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.telemetry.Telemetry;
import com.nexusai.application.agent.tool.ToolNameConstants;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Anthropic Provider · 官方 Java SDK 实现（anthropic-java）。
 *
 * <p>[DEC-RV-07] 引入 Anthropic 官方 Java SDK（{@code com.anthropic:anthropic-java:2.53.0}），
 * 替代旧 {@code AnthropicProvider} 的手写 HTTP（java.net.http + SSE 自解析；该类已整体删除）。
 * 行为对齐 CC {@code Open-ClaudeCode/src/services/api/claude.ts}：
 * <ul>
 *   <li><b>maxRetries=0</b>（claude.ts:1781）→ SDK client builder {@code .maxRetries(0)}，
 *       自动重试关闭，交由上层（LlmAgentLoop / WithRetryEngine / OAuth401Retry 外层）手工重试。</li>
 *   <li><b>raw stream</b>（claude.ts:1818，不用 SDK partial JSON）→
 *       {@code client.messages().createStreaming(params)} 逐 {@link RawMessageStreamEvent} 映射，
 *       不用 SDK 累加 partial JSON。</li>
 *   <li><b>withResponse 取 request_id</b>（claude.ts:1832）→
 *       {@code MessageService.WithRawResponse.create} 的 {@code HttpResponseFor.requestId()}。</li>
 * </ul>
 *
 * <p><b>OAuth 链路保留</b>（DEC-RV-07 硬约束）：本 provider 纯 API-key（x-api-key），
 * OAuth401Retry/OAuth401Refresher 为独立类零改动；SDK 未来 OAuth 需在 provider 外层 wrap。
 *
 * <p>[RV-MERGE] 旧 {@code AnthropicProvider} 已删除，其静态 max-token 工具
 * （{@link #getMaxOutputTokensForModel} / {@link #isMaxTokensCapEnabled} /
 * {@link #getModelMaxOutputTokens}）与 DEC-RV-03 流式→非流式
 * 回退链（{@link #shouldUseNonStreamingFallback} / {@link #computeInitialConsecutive529Errors} /
 * {@link #nonStreamingFallback}）全部迁入本类；MaxTokensHandler / AgentLoopContext 已重指向本类。
 *
 * @see LlmProvider
 */
@Component
public class AnthropicSdkProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(AnthropicSdkProvider.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** [IMP-16 REWORK] task_budget beta header · CC original: TASK_BUDGETS_BETA_HEADER (claude.ts betas.ts:16). */
    static final String TASK_BUDGETS_BETA_HEADER = "task-budgets-2026-03-13";
    /** [C-31] effort beta header · CC original: EFFORT_BETA_HEADER (claude.ts betas.ts:15). */
    static final String EFFORT_BETA_HEADER = "effort-2025-11-24";
    /** [FIX-FR] structured-outputs beta header · CC original: STRUCTURED_OUTPUTS_BETA_HEADER (betas.ts:8). */
    static final String STRUCTURED_OUTPUTS_BETA_HEADER = "structured-outputs-2025-12-15";
    /** [IMP-SP2-07 ✗-13] prompt-caching-scope beta header · CC original:
     *  PROMPT_CACHING_SCOPE_BETA_HEADER（constants/betas.ts:17-18）。firstParty 全局缓存场景
     *  必须随 anthropic-beta 下发（claude.ts:1217-1222），否则 API 400 / 缓存不生效（§10 风险 1）。 */
    static final String PROMPT_CACHING_SCOPE_BETA_HEADER = "prompt-caching-scope-2026-01-05";
    /** [claude-subscription-oauth] Claude 订阅态必须随 anthropic-beta 下发的两条 beta
     *  （CC 订阅登录的固定形状；缺任一条订阅令牌会被拒）。 */
    static final String CLAUDE_CODE_BETA = "claude-code-20250219";
    static final String OAUTH_BETA = "oauth-2025-04-20";
    /** 客户端层 anthropic-beta 单头两值（逗号分隔，与 CC 单头多值同形）。 */
    static final String CLAUDE_CODE_OAUTH_BETA_HEADER = CLAUDE_CODE_BETA + "," + OAUTH_BETA;
    /** [claude-subscription-oauth] CC CLI 身份头值（订阅态出站形状的一部分）。 */
    static final String CLAUDE_CLI_USER_AGENT = "claude-cli/2.1.75";
    static final String CLAUDE_CLI_X_APP = "cli";
    /** [claude-subscription-oauth] system 首段固定身份句（CC 订阅态逐字相同；ASCII 撇号）。 */
    static final String CLAUDE_CODE_IDENTITY_SYSTEM =
        "You are Claude Code, Anthropic's official CLI for Claude.";
    /** [DEC-RV-09] 非流式请求 max_tokens 硬 cap · CC original: MAX_NON_STREAMING_TOKENS
     *  (Open-ClaudeCode/src/services/api/claude.ts:3354) = 64_000。
     *  非流式请求有 10 分钟硬上限（platform docs long-requests）；SDK 默认 21333-token cap 由
     *  10min×128k tokens/hour 推导，CC 用 client 级 timeout 绕过 SDK cap 因此自行 cap 到 64_000。
     *  纯 const 硬编码，无 env / settings / feature-flag 配置入口（不可配置）。 */
    static final int MAX_NON_STREAMING_TOKENS = 64_000;
    /** [IMP-15] 未启用 slot cap 时模型族默认 max_tokens · CC original: MAX_OUTPUT_TOKENS_DEFAULT / MAX_OUTPUT_TOKENS_UPPER_LIMIT
     *  (Open-ClaudeCode/src/utils/context.ts:15-16)。 */
    static final int MAX_OUTPUT_TOKENS_DEFAULT = 32_000;
    static final int MAX_OUTPUT_TOKENS_UPPER_LIMIT = 64_000;
    /** CC original: CAPPED_DEFAULT_MAX_TOKENS (Open-ClaudeCode/src/utils/context.ts:24) = 8_000 · slot-reservation 上限。 */
    static final int CAPPED_DEFAULT_MAX_TOKENS = 8_000;
    /** [G-17] cap.max_tokens 生效下限 · CC original: {@code cap.max_tokens >= 4_096} (Open-ClaudeCode/src/utils/context.ts:204)。 */
    static final int MAX_OUTPUT_TOKENS_CAP_MIN = 4_096;
    /** [IMP-15] 64k 升级 feature gate 系统属性名 · CC original: {@code tengu_otk_slot_v1}
     *  growthbook flag（Open-ClaudeCode/src/query.ts:1195-1198 + claude.ts:3394-3397，默认 false）。 */
    static final String TENGU_OTK_SLOT_V1_PROPERTY = "nexusai.feature.tengu-otk-slot-v1";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.loop.FeatureFlags featureFlags;

    /** [A-13] Telemetry bean · per-LLM-call API terminal 事件发射（对齐 CC logging.ts:294/:461）；
     *  null（测试/未接线）→ 静默跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private volatile Telemetry telemetry;

    /** [G-17] models.max_tokens DB 能力来源（CC getModelCapability 的 Java 等价位）· 抬 upperLimit 用；
     *  null（测试/未接线）→ 静默回落家族表（等价 CC cap 未命中分支）。
     *  <p>实例注入供 {@link #bridgeDbMappersToStatic()} 桥接至静态持有（G-18 请求体 DB 优先单源）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private volatile ModelMapper modelMapper;

    /** [G-17] ProviderMapper · resolveMaxTokens 全名路径（providerName/modelName）用；null → 按 name 兼容路径。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private volatile ProviderMapper providerMapper;

    private volatile com.nexusai.application.agent.lsp.PromptCacheBreakDetection promptCacheBreak;

    // ════════════════════════════════════════════════════════════════════
    // [G-18] DB 优先 max_tokens 单源（请求体与压缩链同源）
    //   DB mapper 实例字段由 [G-17] 已注入（models.max_tokens 能力来源），本段仅桥接至静态持有
    // ════════════════════════════════════════════════════════════════════

    /** [G-18] Spring 装配后静态持有 DB mapper · 供 static {@code buildMessageParams} 请求体
     *  max_tokens DB 优先解析（static 方法无法读实例字段）；未接线 → null → 回落 CC 家族表。 */
    private static volatile ModelMapper staticModelMapper;
    private static volatile ProviderMapper staticProviderMapper;

    /**
     * [断流观测 2026-11-20] 当前进行中的流式调用数（同进程）。
     *
     * <p><b>WHY</b>：真实链路出现「思考阶段服务端零异常结束 SSE」（contentLen=0、无
     * message_delta/message_stop），而参数矩阵实测（max_tokens 384k/128k/32k、display 有无、
     * 3 并发、大上下文、tools、thinking 回传、cache_control/beta）全部正常 ⇒ 需要现场数据
     * 才能判断是否与「同账号并发流式请求」相关。本计数器只读观测，不改变任何行为。
     */
    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_STREAMS =
        new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [G-18] Spring 装配后桥接实例注入的 DB mapper 到静态持有（AgentColorCommand @PostConstruct
     * 同款模式）。plain JUnit（无 Spring 容器）不触发 → {@code static*} 恒 null → 请求体回落
     * CC 家族表，与 CompactThresholdSystem 未注入语义一致（fail loud：warn 记录）。
     */
    @PostConstruct
    public void bridgeDbMappersToStatic() {
        staticModelMapper = this.modelMapper;
        staticProviderMapper = this.providerMapper;
        if (staticModelMapper == null || staticProviderMapper == null) {
            log.warn("[AnthropicSdkProvider] modelMapper/providerMapper 未注入（无 Spring 上下文），"
                + "请求体 max_tokens 走 CC 家族表（G-18 DB 优先不可用，回落家族表保持单源）");
        }
    }

    @Override
    public String type() {
        return "anthropic";
    }

    // ════════════════════════════════════════════════════════════════════
    // client 构建 · 对齐 CC client.ts:143-144 + claude.ts:1781 maxRetries:0
    // ════════════════════════════════════════════════════════════════════

    /**
     * 单参重载：会话上下文缺失时用（现存唯一外部调用点 = {@code AnthropicSdkProviderTest:40}）。
     *
     * <p>仍会带上 {@code extraHeaders}（占位符落兜底常量）——<b>有意的降级安全网</b>：
     * 即便某调用点漏接 sessionId，自定义 header 也不会整体丢失。但 5 个真实调用点必须逐个显式
     * 传入解析出的 sessionId（见 {@link #buildClient(ProviderConfig, String)}），否则主链白白丢失缓存亲和。
     */
    static AnthropicClient buildClient(ProviderConfig config) {
        return buildClient(config, null);
    }

    /**
     * 构建 Anthropic SDK client · 对齐 CC {@code maxRetries: 0}（claude.ts:1781，
     * "Disabled auto-retry in favor of manual implementation"）。
     *
     * <p>每次请求按 {@link ProviderConfig} 构建（与 OpenAiSdkProvider 先例同构）；SDK
     * 内部 okhttp，baseUrl 非空时覆盖（默认 https://api.anthropic.com）。
     *
     * <p>[provider-custom-headers 任务 6] 按 provider 的 {@code extraHeaders} 注入自定义请求头 ——
     * 展开/敏感头过滤统一走 {@link ProviderHeaderInjector}（两个 provider 共用同一判据，不是两套）。
     * 加在 {@code .apiKey()} 之后只是可读性顺序：D5 已在写侧禁止撞名凭据头，顺序无安全语义
     * （T2 实测 {@code putHeader} 恒胜过 {@code .apiKey()}，且与调用顺序无关）。
     *
     * @param config    运行时配置（apiKey + 可选 baseUrl + extraHeaders）
     * @param sessionId 本次请求的会话 ID（见 {@link SessionIdResolver}）；
     *                  null → 占位符落 {@link DynamicHeaderExpander#STATIC_FALLBACK}
     */
    static AnthropicClient buildClient(ProviderConfig config, String sessionId) {
        return buildClient(config, sessionId, null);
    }

    /**
     * [流空闲看门狗 · 换挡说明] 带可选"流式读超时"的客户端构造：{@code readIdleMs != null} 时以
     * {@code Timeout.default().toBuilder().read(...)} <b>只覆盖 okhttp 读超时</b>（其余档保持
     * 默认——⛔ 不碰 request/callTimeout，那会把长活跃流按总时长误杀）。
     *
     * <p><b>WHY 读超时而非 close()</b>（实测证据，见 {@code StreamIdleAbortChannelProbeTest}）：
     * 消费若干事件后阻塞在 {@code it.next()} 时——① {@code StreamResponse.close()} <b>死锁</b>
     * （close 线程自身卡死、读者不解）；② {@code Thread.interrupt()} <b>不解阻塞</b>；
     * ③ SDK 未暴露 cancel/controller 句柄。读超时 = 唯一可控、且天然在<b>读线程内</b>抛
     * {@code SocketTimeoutException} 的通道 ⇒ 作为空闲看门狗的中止原语。语义 = CC 的字节级
     * 空闲看门狗家族（{@code CHn} "stream idle: no bytes for Nms"）；可观测结果与事件级看门狗
     * 一致：静默到阈值 → 流中止 → stall 判决矩阵。
     *
     * @param readIdleMs 流式读超时毫秒（null/≤0 = 不武装，保持现状）
     */
    static AnthropicClient buildClient(ProviderConfig config, String sessionId, Long readIdleMs) {
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder();
        // [claude-subscription-oauth] 凭据形态二选一：Claude 订阅 OAuth 令牌走
        //   `.authToken(...)`（SDK 侧 StaticAuthHeaders 只会落 `Authorization: Bearer <token>`，
        //   且 apiKey 为 null ⇒ 不发 x-api-key）；普通 API Key 路径逐字保持 `.apiKey(...)`。
        //   ⛔ 两条分支不共存：两者都设时 SDK 会同时发 x-api-key + Authorization。
        if (isClaudeOAuthToken(config.apiKey())) {
            builder.authToken(config.apiKey());
            // Claude Code 身份头（对齐 CC 订阅态出站形状）——**放在 ProviderHeaderInjector.apply 之前**，
            //   让 provider 自定义头仍可覆盖（injector 后写）。
            //   ⚠️ anthropic-beta 在 params 层另有一份（见 buildMessageParams 的 betas 列表）：
            //   SDK 的 PrepareRequest 先 putAllHeaders(clientOptions.headers()) 再
            //   replaceAllHeaders(params._headers())（anthropic-java-core 2.53.0 字节码实测），
            //   即**params 层同名头会整条替换**客户端层 → 只写客户端层会在 effort/task-budget 模型上被顶掉。
            builder.putHeader("anthropic-beta", CLAUDE_CODE_OAUTH_BETA_HEADER)
                .putHeader("user-agent", CLAUDE_CLI_USER_AGENT)
                .putHeader("x-app", CLAUDE_CLI_X_APP);
        } else {
            builder.apiKey(config.apiKey());
        }
        // [CC claude.ts:1781] Disabled auto-retry in favor of manual implementation
        builder.maxRetries(0);
        if (config.baseUrl() != null && !config.baseUrl().isBlank()) {
            builder.baseUrl(normalizeBaseUrl(config.baseUrl()));
        }
        // 出站代理：按 baseUrl 主机判断，只对境外提供商域名生效（与 OpenAiSdkProvider 同口径）。
        // baseUrl 留空 = SDK 默认 https://api.anthropic.com（境外）⇒ 同样走设置页的出站线路。
        String proxyTarget = (config.baseUrl() == null || config.baseUrl().isBlank())
            ? "https://api.anthropic.com" : config.baseUrl();
        java.net.Proxy outbound = OutboundProxy.httpProxyFor(proxyTarget);
        if (outbound != null) {
            builder.proxy(outbound);
        }
        if (readIdleMs != null && readIdleMs > 0) {
            // ⚠️ javac 无法直呼 Kotlin 方法名 `default`（Java 关键字）⇒ 经反射桥取默认实例，
            //   再 toBuilder() 只覆盖 read 档（其余三档保持 SDK 默认——行为零偏移）。
            builder.timeout(defaultTimeoutInstance().toBuilder()
                .read(java.time.Duration.ofMillis(readIdleMs))
                .build());
        }
        ProviderHeaderInjector.apply(builder::putHeader, config.extraHeaders(), sessionId);
        return builder.build();
    }

    /**
     * Claude 订阅 OAuth 令牌判定：上游同为凭证前缀判定（pi-ai providers/anthropic.js:583）。
     *
     * <p>判据 = 凭据字符串含 {@code sk-ant-oat}（OAuth access token 前缀）⇒ 走
     * {@code .authToken(...)} + CC 身份头 + system 身份段；否则普通 API Key 路径零变化。
     * ⚠️ 刻意<b>不</b>给 {@link ProviderConfig} 加「是否 OAuth」字段：该 record 有 57 处构造点，
     * 凭证前缀判定与上游同源，单点即可。
     */
    static boolean isClaudeOAuthToken(String apiKey) {
        return apiKey != null && apiKey.contains("sk-ant-oat");
    }

    /**
     * 取 SDK 默认 {@code Timeout} 实例。Kotlin 的 {@code Timeout.default()} 方法名是 Java 关键字，
     * javac 无法直呼 ⇒ 反射桥（静态优先，Companion 实例兜底）；失败 fail-loud。
     */
    private static com.anthropic.core.Timeout defaultTimeoutInstance() {
        try {
            return (com.anthropic.core.Timeout) com.anthropic.core.Timeout.class
                .getMethod("default").invoke(null);
        } catch (ReflectiveOperationException staticMiss) {
            try {
                Object companion = com.anthropic.core.Timeout.class.getField("Companion").get(null);
                return (com.anthropic.core.Timeout) companion.getClass()
                    .getMethod("default").invoke(companion);
            } catch (ReflectiveOperationException companionMiss) {
                throw new IllegalStateException(
                    "Anthropic SDK Timeout.default() 反射失败（SDK 版本变更？见 buildClient 换挡说明）",
                    companionMiss);
            }
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // stream · blocks 唯一重载（⊕C-1 已删除 String systemPrompt 兼容路径 · 发送契约数组态唯一）
    // ════════════════════════════════════════════════════════════════════


    @Override
    public void stream(ProviderConfig config,
                       String modelName,
                       List<SystemPromptBlock> systemPromptBlocks,
                       List<ChatMessageDto> history,
                       ArrayNode tools,
                       Integer maxOutputTokensOverride,
                       TaskBudgetParam taskBudget,
                       String effortValue,
                       String querySource,
                       Consumer<String> onChunk,
                       Consumer<AssistantMessage> onAssistantMessage,
                       Consumer<ToolUseBlock> onToolCallComplete,
                       Consumer<String> onReasoningChunk,
                       Runnable onStreamingFallback,
                       com.nexusai.application.agent.tool.AbortController abortController,
                       Consumer<Throwable> onError,
                       Runnable onComplete,
                       Boolean skipCacheWrite,
                       // [A#3 tuc-invoking-req] 显式 agent 归因上下文（null = 主线程 / 无归因）·
                       //   本方法跑在 STREAM_EXECUTOR 虚拟线程（LlmAgentLoop:6604），AgentContext
                       //   ThreadLocal 不可达 ⇒ 必须由调用方（ModelCaller，上下文有效线程）显式下传。
                       // [usage-gateway] 末参类型由 AgentContext 升级为 LlmCallScope（**形参个数不变**，
                       //   位置索引零漂移）：scope 内既有 agentContext（归因语义逐字保留，内部统一经
                       //   LlmCallScope.agentContextOf 取出），又新增 sink —— 每次尝试结局（结算/中断/
                       //   失败）都要写用量快照，用户裁定「流中断/取消/失败也要统计实际开销」。
                       LlmCallScope scope,
                       // [流空闲看门狗] 末参 · T4 在 doStream 内消费（注册关流监听 + stall 映射）；
                       //   本批（T3）先接签名、零行为。
                       com.nexusai.infra.llm.StreamIdleControl streamIdleControl) {
        AtomicBoolean aborted = new AtomicBoolean(false);
        if (abortController != null) {
            abortController.onCancel(ac -> {
                if (aborted.compareAndSet(false, true)) {
                    onError.accept(new java.util.concurrent.CancellationException(
                        ac.reason() != null ? ac.reason() : "stream aborted"));
                }
            });
        }
        // [流空闲看门狗 · 判决矩阵「降级非流式」] 对齐 CC retryWithoutStreaming（exe 223,028,125 Kke）：
        //   跳过流式直接走非流式发送（复用流式失败回退的重试壳；不触发 onStreamingFallback——
        //   CC 该路径同样不发 fallback 通知，exe 223,167,514 无 dh 调用）。
        if (streamIdleControl != null && streamIdleControl.forceNonStreaming()) {
            if (log.isInfoEnabled()) {
                log.info("[AnthropicSdkProvider] streamIdleControl.forceNonStreaming=true → 直接非流式发送"
                    + "（stall 判决矩阵 retryWithoutStreaming · CC exe 223,028,125）");
            }
            boolean ok = runNonStreamingWithRetries(config, modelName, systemPromptBlocks, history, tools,
                maxOutputTokensOverride, taskBudget, effortValue, null, aborted, null,
                onAssistantMessage, onComplete, skipCacheWrite, scope,
                null, false);   // [Wn] 强制入口不启用封顶（非 stall 来源）
            if (ok) {
                return;
            }
            onError.accept(new StreamIdleTimeoutError(StreamIdleTimeoutError.Progress.NOTHING, false,
                "stream idle fallback (non-streaming) failed"));
            return;
        }
        doStream(config, modelName, systemPromptBlocks, history, tools, maxOutputTokensOverride,
            taskBudget, effortValue, querySource,
            onChunk, onAssistantMessage, onToolCallComplete, onReasoningChunk,
            onStreamingFallback, aborted, onError, onComplete, skipCacheWrite, scope,
            streamIdleControl);   // [看门狗] 末参透传
    }

    // ════════════════════════════════════════════════════════════════════
    // [thinking-disabled-passthrough] 显式 thinkingConfig 的 stream 重载
    // ════════════════════════════════════════════════════════════════════
    //
    // LlmProvider 的默认实现「忽略 thinkingConfig、委托无 thinking 的重载」在 2026-10-10
    // 之前是安全的（buildMessageParams 当时不发 thinking ⇒ 等价 disabled）；现在
    // buildMessageParams **恒发 adaptive**，忽略 thinkingConfig 的等价物已变成 adaptive。
    // 因此本 provider 必须覆写这两个重载，把 {type:'disabled'} 真正折算到请求体。

    /**
     * String 重载 + thinkingConfig · 折单 block 后委托 blocks 重载（⊕C-1 blocks 唯一发送契约）。
     */
    @Override
    public void stream(ProviderConfig config,
                       String modelName,
                       String systemPrompt,
                       List<ChatMessageDto> history,
                       ArrayNode tools,
                       Integer maxOutputTokensOverride,
                       TaskBudgetParam taskBudget,
                       String effortValue,
                       LlmProvider.ChatRequestOptions.ThinkingConfig thinkingConfig,
                       Consumer<String> onChunk,
                       Consumer<AssistantMessage> onAssistantMessage,
                       Consumer<ToolUseBlock> onToolCallComplete,
                       Consumer<String> onReasoningChunk,
                       Runnable onStreamingFallback,
                       com.nexusai.application.agent.tool.AbortController abortController,
                       Consumer<Throwable> onError,
                       Runnable onComplete,
                       Boolean skipCacheWrite,
                       LlmCallScope scope,
                       com.nexusai.infra.llm.StreamIdleControl streamIdleControl) {
        stream(config, modelName,
            systemPrompt == null ? null
                : List.of(new SystemPromptBlock(systemPrompt, CacheScope.NULL)),
            history, tools, maxOutputTokensOverride, taskBudget, effortValue, null, thinkingConfig,
            onChunk, onAssistantMessage, onToolCallComplete, onReasoningChunk,
            onStreamingFallback, abortController, onError, onComplete, skipCacheWrite,
            scope, streamIdleControl);
    }

    /**
     * blocks 重载 + thinkingConfig · 折算为 effortValue 语义后委托既有 19-arg 发送链。
     *
     * <p>请求体 thinking 的唯一判据在 {@link #buildMessageParams}：off → disabled，其余 → adaptive。
     * 折算优先级（前端「关闭」必须生效）：
     * <ul>
     *   <li>{@code disabled} → {@code "off"}（覆盖任何会话档位）</li>
     *   <li>{@code adaptive} → 显式自适应，清掉 off（不被会话 off 压制）</li>
     *   <li>{@code null} → 原样保留 effortValue（默认档位行为零变化）</li>
     * </ul>
     * 生产侧 ThinkingConfig 只有 disabled/adaptive 两种来源（无 enabled 构造点），不引入
     * budgetTokens 发送路径；将来若出现 enabled，需在此扩展。
     */
    @Override
    public void stream(ProviderConfig config,
                       String modelName,
                       List<SystemPromptBlock> systemPromptBlocks,
                       List<ChatMessageDto> history,
                       ArrayNode tools,
                       Integer maxOutputTokensOverride,
                       TaskBudgetParam taskBudget,
                       String effortValue,
                       String querySource,
                       LlmProvider.ChatRequestOptions.ThinkingConfig thinkingConfig,
                       Consumer<String> onChunk,
                       Consumer<AssistantMessage> onAssistantMessage,
                       Consumer<ToolUseBlock> onToolCallComplete,
                       Consumer<String> onReasoningChunk,
                       Runnable onStreamingFallback,
                       com.nexusai.application.agent.tool.AbortController abortController,
                       Consumer<Throwable> onError,
                       Runnable onComplete,
                       Boolean skipCacheWrite,
                       LlmCallScope scope,
                       com.nexusai.infra.llm.StreamIdleControl streamIdleControl) {
        stream(config, modelName, systemPromptBlocks, history, tools,
            maxOutputTokensOverride, taskBudget,
            resolveEffortForThinking(effortValue, thinkingConfig), querySource,
            onChunk, onAssistantMessage, onToolCallComplete, onReasoningChunk,
            onStreamingFallback, abortController, onError, onComplete, skipCacheWrite,
            scope, streamIdleControl);
    }

    /**
     * ThinkingConfig → effortValue 语义折算 · Anthropic 通道单点。
     *
     * <p>{@code thinkingConfig == null} 时原样返回 {@code effortValue}——保证主对话默认档位
     * （adaptive）不受本次改动影响；只有显式 disabled 才覆盖成 off。
     */
    static String resolveEffortForThinking(String effortValue,
                                           LlmProvider.ChatRequestOptions.ThinkingConfig thinkingConfig) {
        if (thinkingConfig == null) {
            return effortValue;
        }
        String type = thinkingConfig.type();
        if ("disabled".equals(type)) {
            return EffortSupport.THINKING_OFF;
        }
        if ("adaptive".equals(type)) {
            return EffortSupport.isThinkingOff(effortValue) ? null : effortValue;
        }
        return effortValue;
    }

    // ════════════════════════════════════════════════════════════════════
    // doStream · SDK createStreaming + RawMessageStreamEvent 逐事件映射
    // ════════════════════════════════════════════════════════════════════


    /**
     * 流式核心 · blocks 变体 · SDK createStreaming + RawMessageStreamEvent 逐事件映射。
     *
     * <p>[DEC-RV-07] 替代手写 SSE 解析（原 AnthropicProvider.doStream + parseAnthropicEvent）。
     * 行为对齐 CC claude.ts:1818 raw stream（不用 SDK partial JSON）：SDK 把 SSE 解析为
     * {@link RawMessageStreamEvent} 密封 union，本方法逐事件映射到 {@link StreamState}：
     * <ul>
     *   <li>message_start → usage.cacheRead/cacheCreation + outputTokens（初始）</li>
     *   <li>content_block_start（tool_use）→ ToolCallAccumulator</li>
     *   <li>content_block_delta（text/input_json/thinking）→ onChunk / tool args / onReasoningChunk</li>
     *   <li>content_block_stop → onToolCallComplete</li>
     *   <li>message_delta → stop_reason（finishReason）+ usage.output_tokens（最终覆盖）</li>
     *   <li>message_stop → 流结束</li>
     *   <li>unknown（ping）→ no-op（SDK 把 ping 落入 {@code _json()}，校验通过不抛）</li>
     * </ul>
     *
     * <p>[H13-GAP-4 v3] 硬中断：abort 后消费循环在事件边界检查 aborted 停止，以
     * {@link java.util.concurrent.CancellationException} 调 onError（abort listener 已发）。
     */
    private void doStream(ProviderConfig config,
                          String modelName,
                          List<SystemPromptBlock> systemPromptBlocks,
                          List<ChatMessageDto> history,
                          ArrayNode tools,
                          Integer maxOutputTokensOverride,
                          TaskBudgetParam taskBudget,
                          String effortValue,
                          String querySource,
                          Consumer<String> onChunk,
                          Consumer<AssistantMessage> onAssistantMessage,
                          Consumer<ToolUseBlock> onToolCallComplete,
                          Consumer<String> onReasoningChunk,
                          Runnable onStreamingFallback,
                          AtomicBoolean aborted,
                          Consumer<Throwable> onError,
                          Runnable onComplete,
                          Boolean skipCacheWrite,
                          LlmCallScope scope,
                          // [流空闲看门狗] doStream 消费：注册关流监听 + 读循环后 stall 判定 + catch 映射
                          StreamIdleControl streamIdleControl) {
        // [usage-gateway] 归因上下文逐字保留：内部原有 agentContext 消费点语义不变，只是取值源由形参
        //   改为 scope.agentContext()（null 作用域安全 ⇒ 无 sink/无归因时行为与替换前一致）。
        AgentContext agentContext = LlmCallScope.agentContextOf(scope);
        if (config == null || !config.isUsable()) {
            // [usage-gateway] 尝试结局之一（请求未发出，无任何 usage 数据）—— 如实报 EMPTY+UNKNOWN+FAILED，
            //   不伪造估算值；快照下游按 hasTokens() 过滤零值行。
            recordAttempt(scope, AgentUsage.EMPTY, LlmUsagePhase.FAILED);
            onError.accept(new IllegalStateException(
                "AnthropicSdkProvider.stream called without usable ProviderConfig"));
            return;
        }

        long streamStartMs = System.currentTimeMillis(); // [A-13] per-LLM-call durationMs 起点 · CC logging.ts start
        // [usage-gateway] StreamState 提升到 try 之外：中断 / 失败出口要读「该次尝试已累积的 usage」
        //   （abort 时 message_start 事件已填 input/cache/output），声明在 try 内则 catch 不可达。
        StreamState state = new StreamState();
        // [断流观测 2026-11-20] 本次调用进入时的并发流数（同进程）。断流日志带该值，
        //   用于判断是否为「同账号并发流式请求」触发服务端掐流；不改变任何行为。
        int activeStreamsAtStart = ACTIVE_STREAMS.incrementAndGet();

        // [流空闲看门狗 · 对齐 CC 2.1.296（规格 §2-§3）]
        //   · stalledByWatchdog：看门狗触发标记（abort 监听置位；实际解阻塞由读超时完成，
        //     见 buildClient 换挡说明——close()/interrupt 经实测均不可用）
        //   · 三标志 = CC Gan 的 anyEvent/anyOutputShown/anyBlockFinished（exe 223,030,407）
        AtomicBoolean stalledByWatchdog = new AtomicBoolean(false);
        AtomicBoolean anyEvent = new AtomicBoolean(false);
        AtomicBoolean anyOutputShown = new AtomicBoolean(false);
        AtomicBoolean anyBlockFinished = new AtomicBoolean(false);

        // [看门狗] state 提前声明（catch 侧的 stall 映射要读 finishReason；try 内局部变量对 catch 不可见）
        //   —— 与上方 [usage-gateway] 的提前声明合并为同一处（两次声明同位置、同一意图）。

        try {
            // [provider-custom-headers 任务 6] 主链 sessionId 来源 = history（DB 真值，必中）。
            //   ⚠️ 刻意**不**在此处兜底任何环境态会话槽（原为裸 MDC，批 3c 已删该类）；残留槽可能给出
            //   别会话的 id，详见 SessionIdResolver 类 javadoc 与 ProviderSessionIdWiringGuardTest 的接线级护栏。
            String sessionId = SessionIdResolver.resolve(history, null);
            // [看门狗] 武装流式读超时（唯一可控解阻塞通道；见 buildClient 换挡说明）
            AnthropicClient client = buildClient(config, sessionId,
                streamIdleControl != null && streamIdleControl.idleTimeoutMs() > 0
                    ? streamIdleControl.idleTimeoutMs() : null);
            // [C] skipCacheWrite 透传（原硬编码 null → 流式路径 marker 移位永不触发）·
            //   CC claude.ts:3224/:3243 markerIndex = skipCacheWrite ? len-2 : len-1
            MessageCreateParams params = buildMessageParams(modelName, systemPromptBlocks, history, tools,
                maxOutputTokensOverride, taskBudget, effortValue, null, skipCacheWrite, null,
                StructuredOutputsSupport.isFirstPartyAnthropicBaseUrl(config.baseUrl()), config,
                isClaudeOAuthToken(config.apiKey()));   // [claude-subscription-oauth] system 身份段

            String resolvedEffort = EffortSupport.resolveAppliedEffort(modelName, effortValue);
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider stream → model={} messages={} tools={} maxOutputTokens={} taskBudget={} effort={} · CC claude.ts:479-500 + :1458",
                    modelName,
                    history == null ? 0 : history.size(),
                    tools == null ? 0 : tools.size(),
                    maxOutputTokensOverride,
                    taskBudget != null
                        ? "(" + taskBudget.total() + "," + taskBudget.remaining() + ")"
                        : "null",
                    resolvedEffort);
            }

            // [IMP-SP-08] promptCacheBreakDetection recordPromptState（发送前）· CC claude.ts:1471
            if (promptCacheBreakEnabled()) {
                try {
                    promptCacheBreakDetector().recordPromptState(
                        buildPromptStateSnapshot(systemPromptBlocks, tools, querySource, modelName, effortValue));
                } catch (Exception e) {
                    log.warn("[PromptCacheBreak] recordPromptState 失败: {}", e.toString());
                }
            }

            // [D-4] withRawResponse 捕获 request_id 头（CC claude.ts:1832-1834 withResponse →
            //   streamRequestId = result.request_id · req_xxx 格式，非 message id msg_xxx）·
            //   子 agent invokingRequestId 归因值源（AgentTool.tsx:723/:778 assistantMessage?.requestId）。
            HttpResponseFor<StreamResponse<RawMessageStreamEvent>> rawResp =
                client.messages().withRawResponse().createStreaming(params);
            String requestId = rawResp.requestId().orElse(null);

            // 逐事件消费 · [H13-GAP-4 v3] 迭代器 + aborted 事件边界检查
            //   （state 已在 try 外声明：中断/失败出口需读已累积 usage，见 [usage-gateway]）
            state.requestId = requestId;   // [看门狗] state 已在 try 前声明
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider 流式捕获 request_id={} · CC claude.ts:1834 streamRequestId=result.request_id",
                    requestId);
            }
            StreamResponse<RawMessageStreamEvent> resp = rawResp.parse();
            // [流空闲看门狗] 注册"触发标记"监听（⛔ 不调 close()——消费后静默场景 close 会死锁，
            //   见 buildClient 换挡说明；解阻塞交给读超时）
            if (streamIdleControl != null && streamIdleControl.watchdogController() != null) {
                streamIdleControl.watchdogController().onCancel(ac -> {
                    if (stalledByWatchdog.compareAndSet(false, true)) {
                        if (log.isWarnEnabled()) {
                            log.warn("[AnthropicSdkProvider] 看门狗触发（reason={}）；解阻塞由读超时（{}ms）完成",
                                ac.reason(), streamIdleControl.idleTimeoutMs());
                        }
                    }
                });
            }
            AtomicBoolean finished = new AtomicBoolean(false);
            java.util.Set<String> completedToolIds =
                onToolCallComplete == null ? null : java.util.concurrent.ConcurrentHashMap.newKeySet();

            java.util.Iterator<RawMessageStreamEvent> it = resp.stream().iterator();
            while (it.hasNext()) {
                if (aborted != null && aborted.get()) {
                    break; // 硬中断: 不再消费
                }
                if (finished.get()) break;
                if (stalledByWatchdog.get()) break;   // [看门狗] 关流后停止消费（下行走 stall 抛出）
                try {
                    RawMessageStreamEvent event = it.next();
                    updateWatchdogProgressFlags(event, anyEvent, anyOutputShown, anyBlockFinished);   // [看门狗]
                    mapStreamEvent(event, state, onChunk, onToolCallComplete, onReasoningChunk, completedToolIds);
                } catch (Exception e) {
                    // [看门狗] 读超时/触发竞争 = stall 主通道（读线程内抛出，天然解开阻塞）：
                    //   交付 stall 并退出（⛔ 继续循环会在每个空闲窗口重超时 → 空转）。
                    if (stalledByWatchdog.get() || isStreamIdleReadTimeout(e, streamIdleControl)) {
                        onError.accept(buildStreamIdleTimeoutError(anyBlockFinished.get(), anyOutputShown.get(),
                            anyEvent.get(), state));
                        return;
                    }
                    log.warn("AnthropicSdkProvider 事件映射失败: {}", e.toString());
                }
            }
            // [流空闲看门狗] 读循环「正常退出」也可能是关流所致（spike：close → hasNext()=false 干净收尾）
            //   ⇒ 成功路径之前先查 stall 标志（对齐 CC 干净出口自抛 Error，exe 223,151,231）。
            //   ⚠️ 交付必须走 onError（本方法契约：错误经回调，不向调用线程抛——调用方在
            //   STREAM_EXECUTOR 虚拟线程，抛出会被吞）。
            if (stalledByWatchdog.get()) {
                onError.accept(buildStreamIdleTimeoutError(anyBlockFinished.get(), anyOutputShown.get(),
                    anyEvent.get(), state));
                return;
            }

            // abort 后不触发 onAssistantMessage / onComplete（onError 已由 abort listener 发出）
            if (aborted != null && aborted.get()) {
                // [A-13] per-LLM-call 错误事件 · CC claude.ts:2738 APIUserAbortError 在 abort
                //   返回前也先 logAPIError（claude.ts:2720 logAPIError 先于 :2738 abort 返回）。
                emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName,
                    history == null ? 0 : history.size(),
                    new java.util.concurrent.CancellationException("stream aborted"),
                    querySource, streamStartMs), agentContext);
                // [usage-gateway] abort 出口 = 一次尝试结局（本分支跳过 onAssistantMessage/onComplete，
                //   否则被中断调用在上游已计费的 token 全丢）。Anthropic 协议下 message_start 事件起
                //   state 就已填 input/cache/output（mapStreamEvent），故直接上报已累积值 → UPSTREAM；
                //   若在 message_start 前就中断（零值）则记 UNKNOWN（不谎报来源）。WHY 必须报：
                //   用户裁定「流中断/取消时也要统计实际开销」= mid-stream abort 上游仍会按已生成 token 计费。
                recordAttempt(scope, usageOfState(state), LlmUsagePhase.ABORTED);
                log.info("AnthropicSdkProvider stream aborted: SDK 流消费已中断, 跳过 onComplete");
                return;
            }
            // [stream-integrity 2026-10-10] 流完整性校验（断流 fail loud）——
            //   事故 sess-bf736cb3（2026-10-10，8 条 out=0 + reasoning 半句）：DeepSeek /anthropic
            //   端点在思考生成中途结束响应——HTTP 层正常完成（SDK 静默 EOF，零异常）但 SSE 缺
            //   message_delta/message_stop。此前本仓把「流结束」一律当「正常说完」→ 断流被静默
            //   包装成「正常的空回复」（用户看到「没有工具调用直接结束」）。命中判据即抛 IOException
            //   → 外层 catch → 既有「非流式回退 + 重试」链接管（不再静默；正常流/合法「想完不说」
            //   有 usage 佐证、不受影响）。判据与反例矩阵见 streamLooksTruncated + wire 测试。
            if (streamLooksTruncated(state)) {
                // [断流观测 2026-11-20] 现场字段：inputTokens / requestId / 进入时并发流数 /
                //   msgs / tools / 本次请求 max_tokens —— 用于区分「并发触发」与「请求规模触发」
                //   与「服务端无关故障」。只加日志，不改判据。
                log.warn("AnthropicSdkProvider 流完整性校验失败（疑似服务端提前结束流·断流）: "
                        + "finishReason={} contentLen={} reasoningLen={} toolCalls={} outputTokens={} "
                        + "inputTokens={} requestId={} activeStreams={} msgs={} tools={} maxTokens={} "
                        + "→ 按失败处理：走非流式回退/重试链",
                    state.finishReason, state.content.length(), state.reasoning.length(),
                    state.toolCalls.size(), state.outputTokens,
                    state.inputTokens, state.requestId, activeStreamsAtStart,
                    history == null ? 0 : history.size(), tools == null ? 0 : tools.size(),
                    params.maxTokens());
                throw new java.io.IOException("AnthropicSdkProvider stream truncated: 流结束但缺有效终止信号"
                    + "（finishReason=" + state.finishReason + ", contentLen=" + state.content.length()
                    + ", reasoningLen=" + state.reasoning.length()
                    + ", outputTokens=" + state.outputTokens + "）");
            }
            consumePostCompactionAtApiSuccess(history);
            if (onAssistantMessage != null) {
                onAssistantMessage.accept(buildAssistantMessage(state));
            }

            if (promptCacheBreakEnabled()) {
                try {
                    promptCacheBreakDetector().checkResponseForCacheBreak(
                        querySource, state.cacheReadInputTokens, state.cacheCreationInputTokens,
                        null, null, null);
                } catch (Exception e) {
                    log.warn("[PromptCacheBreak] checkResponseForCacheBreak 失败: {}", e.toString());
                }
            }

            finished.set(true);
            // [A-13] per-LLM-call 流式成功事件 · CC claude.ts:2858 logAPISuccessAndDuration
            emitApiTerminalEvent("tengu_api_success", apiSuccessAttrs(modelName,
                history == null ? 0 : history.size(), state, querySource, streamStartMs), agentContext);
            // [usage-gateway] 正常完成结局：onComplete 前上报结算快照（onComplete 之后的代码不再执行
            //   —— loop 侧 onComplete 可能触发下一次调用/收尾）。usage 取 usageOfState（与
            //   buildAssistantMessage 同一映射，单一事实源），有值 → UPSTREAM。
            LlmCallScope.recordSettled(scope, usageOfState(state));
            onComplete.run();
        } catch (Exception e) {
            // [流空闲看门狗] stall 优先于一切分类：不走通用流式→非流式回退（那是 5xx/连接类错误的
            //   通道），由循环层按 progress 五态判决（规格 §2.4 · CC Bhr exe 223,026,053）。
            //   交付走 onError（同上：不向调用线程抛）。读超时（hasNext() 处抛出等）在此同判。
            if (stalledByWatchdog.get() || isStreamIdleReadTimeout(e, streamIdleControl)) {
                onError.accept(buildStreamIdleTimeoutError(anyBlockFinished.get(), anyOutputShown.get(),
                    anyEvent.get(), state));
                return;
            }
            RuntimeException translated = translateSdkError(e);
            // [A-13] per-LLM-call 流式错误事件 · CC claude.ts:2720/:2776 logAPIError
            //   （翻译后 error/status 面可用；abort 也先记录再返回）
            emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName,
                history == null ? 0 : history.size(), translated, querySource, streamStartMs), agentContext);
            if (aborted != null && aborted.get()) {
                // [usage-gateway] 中断（中断信号引发的异常）同样是一次尝试结局 ⇒ 上报已累积用量快照，
                //   否则取消路径的 upstream 计费无账可对（用户核心诉求：取消也要统计）。
                recordAttempt(scope, usageOfState(state), LlmUsagePhase.ABORTED);
                return;
            }
            // [usage-gateway] 流式尝试失败（即「回退前的那次尝试」）：上游可能已为该次尝试计费 ⇒ 必报
            //   FAILED 快照。若随后非流式回退成功，还会再落一条 SETTLED（见 nonStreamingFallback）——
            //   两条快照=两次尝试分别记账，是设计预期（LlmUsageSink 快照语义：按尝试各落一行，求和入账）。
            recordAttempt(scope, usageOfState(state), LlmUsagePhase.FAILED);
            // [P-1] 流式 SDK 异常先翻译 → LlmApiException（保留 headers）· CC claude.ts:2501/2451
            //   throw streamingError 恒为 APIError（headers 是重试链载荷 withRetry.ts:519-528/:814-822）；
            //   Java raw AnthropicServiceException 使 shouldUseNonStreamingFallback / nonStreamingFallback
            //   的 ErrorClassifier 类型闸（is529Error/isRetryable，LlmApiException instanceof 前置）与
            //   LlmAgentLoop Path3 instanceof LlmApiException 全失守 → 429/529 不可重试。
            //   IOException（连接中断）包 RuntimeException 后 isConnectionError 5 层 cause 解包仍可达
            //   （ErrorClassifier.isConnectionError:244-264）。
            // [RV-03-01] 流式中途失败 → 非流式回退 · 对齐 CC claude.ts:2505-2562 catch 分支：
            //   流式失败（连接中断等）时，除非用户中止/超时/门控禁用，否则切非流式重试，
            //   并预置流式 529 计数（claude.ts:2559 is529Error(streamingError) ? 1 : 0）。
            //   DEC-RV-03 回退链迁移自旧 AnthropicProvider.nonStreamingFallback。
            if (onStreamingFallback != null
                && shouldUseNonStreamingFallback(translated, aborted, streamingFallbackDisabled())) {
                // [Wn] 传回退请求自身超时值 + pm 判据（CC E1/j6e：529 / 5xx非529 / APIError
                //   api_error|timeout_error——第三项本仓 N/A：LlmApiException 无 error.type 形字段，
                //   translateSdkError 已将其归一为状态码/文案）；且流存活 ≥ rln（outlasted）
                long wnRln = nonStreamingTimeoutRlnMs();
                boolean wnOutlasted = (System.currentTimeMillis() - streamStartMs) >= wnRln;
                boolean wnPmClass = ErrorClassifier.is529Error(translated)
                    || (translated instanceof LlmApiException laePm
                        && laePm.status() >= 500 && laePm.status() < 600 && laePm.status() != 529);
                if (runNonStreamingWithRetries(config, modelName, systemPromptBlocks, history, tools,
                    maxOutputTokensOverride, taskBudget, effortValue, translated, aborted,
                    onStreamingFallback, onAssistantMessage, onComplete, skipCacheWrite, scope,
                    wnRln, wnPmClass && wnOutlasted)) {
                    return;
                }
                log.warn("[AnthropicSdkProvider] 非流式回退失败，走原始流式错误 · CC claude.ts:2562");
            }
            log.error("AnthropicSdkProvider.stream failed: {}", translated.toString());
            onError.accept(translated);
        } finally {
            ACTIVE_STREAMS.decrementAndGet();
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // [流空闲看门狗] helpers · 对齐 CC 2.1.296（progress 五态 / 事件标志）
    // ════════════════════════════════════════════════════════════════════

    /** [看门狗] CC Gan 的 progress 五态（exe 223,030,407 判定顺序照抄）。 */
    private static StreamIdleTimeoutError.Progress computeWatchdogProgress(boolean anyBlockFinished,
                                                                            boolean anyOutputShown,
                                                                            boolean anyEvent) {
        if (anyBlockFinished) {
            return anyOutputShown ? StreamIdleTimeoutError.Progress.OUTPUT
                : StreamIdleTimeoutError.Progress.THINKING_ONLY;
        }
        if (anyOutputShown) {
            return StreamIdleTimeoutError.Progress.PARTIAL_OUTPUT;
        }
        return anyEvent ? StreamIdleTimeoutError.Progress.STARTED : StreamIdleTimeoutError.Progress.NOTHING;
    }

    /**
     * [看门狗] 判定异常是否为"流式读超时"（仅当本请求已武装读超时；cause 链 ≤6 层）。
     * okhttp 阻塞读超时抛 {@code SocketTimeoutException("timeout")}（经 SDK/okio 可能被包多层）。
     */
    static boolean isStreamIdleReadTimeout(Throwable e, StreamIdleControl control) {
        return control != null && control.idleTimeoutMs() > 0 && isTimeoutInCauseChain(e);
    }

    /** [Wn/看门狗共用] cause 链 ≤6 层是否含超时类异常（SocketTimeoutException / InterruptedIOException:timeout）。 */
    static boolean isTimeoutInCauseChain(Throwable e) {
        Throwable t = e;
        for (int i = 0; i < 6 && t != null; i++, t = t.getCause()) {
            if (t instanceof java.net.SocketTimeoutException) {
                return true;
            }
            if (t instanceof java.io.InterruptedIOException && t.getMessage() != null
                    && t.getMessage().toLowerCase(java.util.Locale.ROOT).contains("timeout")) {
                return true;
            }
        }
        return false;
    }

    /**
     * [Wn · 非流式回退超时预算] 对齐 CC exe 223,010,874：
     * {@code Wn = env CLAUDE_CODE_NONSTREAMING_TIMEOUT_RETRIES ?? (CLAUDE_CODE_RETRY_WATCHDOG && failedStreamOutlastedTimeout ? 2 : 无)}。
     * 返回 -1 = 无值（本机制不介入，走通用重试路径）。
     *
     * <p>读码语义（"封顶"读法，CC 原文 {@code if(_e>=Wn) throw RetryError; _e++}）：命中
     * （超时类错误 + elapsed ≥ nonStreamingTimeoutMs×0.9）时——超预算 → 中止（对应 CC
     * {@code api_request_nonstreaming_timeout_exhausted}）；未超预算 → 计数后照走通用重试。
     * <b>默认（两 env 均未设）= 不介入</b>（CC 原样 · 用户裁定 10-10）。
     *
     * @param envRaw                          env CLAUDE_CODE_NONSTREAMING_TIMEOUT_RETRIES 原值（可 null）
     * @param retryWatchdogGate               env CLAUDE_CODE_RETRY_WATCHDOG 真值
     * @param failedStreamOutlastedTimeout    流式失败为 529/5xx且流存活 ≥rln（CC pm，见调用方）
     */
    static int resolveNonStreamingTimeoutRetryBudget(String envRaw, boolean retryWatchdogGate,
                                                     boolean failedStreamOutlastedTimeout) {
        if (envRaw != null && !envRaw.isBlank()) {
            try {
                int v = Integer.parseInt(envRaw.trim());
                if (v >= 0) {
                    return v;
                }
            } catch (NumberFormatException ignored) {
                // 非法值按未设处理（继续走门控链）
            }
        }
        return retryWatchdogGate && failedStreamOutlastedTimeout ? 2 : -1;
    }

    /** [Wn] 非流式回退请求自身超时值 = CC {@code rln()}：API_TIMEOUT_MS 优先，否则 300s（远程 120s 分支本仓 N/A）。 */
    static long nonStreamingTimeoutRlnMs() {
        long env = StreamIdleWatchdogSettings.parsePositiveLong(System.getenv("API_TIMEOUT_MS"));
        return env > 0 ? env : 300_000L;
    }

    /** [看门狗] 构造 stall 异常（message 对齐 CC 两条变体：partial / no chunks）。 */
    private static StreamIdleTimeoutError buildStreamIdleTimeoutError(boolean anyBlockFinished,
                                                                      boolean anyOutputShown,
                                                                      boolean anyEvent,
                                                                      StreamState state) {
        return new StreamIdleTimeoutError(
            computeWatchdogProgress(anyBlockFinished, anyOutputShown, anyEvent),
            state.finishReason != null,
            "Stream idle timeout - " + (anyBlockFinished ? "partial response received" : "no chunks received"));
    }

    /**
     * [看门狗] 每事件维护三标志：
     * anyEvent=任意事件；anyOutputShown=非思考块 start（对齐 CC Cl：非 thinking/redacted_thinking）；
     * anyBlockFinished=任意 content_block_stop。
     */
    static void updateWatchdogProgressFlags(RawMessageStreamEvent event, AtomicBoolean anyEvent,
                                            AtomicBoolean anyOutputShown, AtomicBoolean anyBlockFinished) {
        anyEvent.set(true);
        if (event.isContentBlockStart()) {
            var block = event.asContentBlockStart().contentBlock();
            if (!block.isThinking() && !block.isRedactedThinking()) {
                anyOutputShown.set(true);
            }
        } else if (event.isContentBlockStop()) {
            anyBlockFinished.set(true);
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // RV-03 · 流式→非流式回退（DEC-RV-03 · CC claude.ts:2404-2562）· 迁移自旧 AnthropicProvider
    // ════════════════════════════════════════════════════════════════════

    /**
     * [RV-03-03] 非流式回退禁用门 · CC original: claude.ts:2469-2474
     * {@code disableFallback = isEnvTruthy(process.env.CLAUDE_CODE_DISABLE_NONSTREAMING_FALLBACK)
     *   || getFeatureValue_CACHED_MAY_BE_STALE('tengu_disable_streaming_to_non_streaming_fallback', false)}。
     *
     * <p>门开启时流式失败不回退，直接抛流式错误（CC claude.ts:2476-2501 throw streamingError）。
     * 门存在的 WHY：mid-stream fallback 在流式工具执行激活时会双工具执行——流的部分工具已启动，
     * 非流式重试再产出同一 tool_use 又跑一次（inc-4258）。
     */
    private boolean streamingFallbackDisabled() {
        return ErrorClassifier.isEnvTruthy(System.getenv("CLAUDE_CODE_DISABLE_NONSTREAMING_FALLBACK"))
            || (featureFlags != null && featureFlags.tenguDisableStreamingToNonStreamingFallback());
    }

    /**
     * [RV-03-01] 流式失败→非流式回退资格判定 · 对齐 CC claude.ts:2434-2501 catch 分支。
     *
     * <p>CC catch 仅排除三类：用户中止（:2443 APIUserAbortError + signal.aborted → rethrow）、
     * SDK 超时（:2457 → throw APIConnectionTimeoutError）、门控禁用（:2476-2501 → throw streamingError）。
     * 其余流式错误一律回退非流式——<b>无 isRetryable 门</b>（非流式重试自带 withRetry 容错，
     * CC withRetry.ts:170-517；Java 回退循环等价）。Java 映射：aborted 标志 = signal.aborted；
     * HttpTimeoutException/SocketTimeoutException = SDK 超时；disabled = 门控。
     *
     * @param e        流式错误
     * @param aborted  用户中止标志（null=无中止信号）
     * @param disabled 门控禁用标志（{@link #streamingFallbackDisabled()}）
     * @return true=应回退非流式
     */
    static boolean shouldUseNonStreamingFallback(Throwable e, AtomicBoolean aborted, boolean disabled) {
        if (disabled) {
            return false;
        }
        if (aborted != null && aborted.get()) {
            return false;
        }
        // [quota-429] 额度/套餐耗尽的 429 是终态：非流式回退只会再撞同一面墙，且回退循环
        //   自带退避重试（Thread.sleep，无事件）⇒ 前端干等数分钟。直接上抛，让 loop 立即出错误卡。
        if (ApiErrors.isQuotaExhausted(e)) {
            return false;
        }
        if (e instanceof java.util.concurrent.CancellationException) {
            return false;
        }
        if (e instanceof java.net.http.HttpTimeoutException || e instanceof java.net.SocketTimeoutException) {
            return false;
        }
        return true;
    }

    /**
     * [RV-03-02] 流式 529 预置计数 · CC original: claude.ts:2559
     * {@code initialConsecutive529Errors: is529Error(streamingError) ? 1 : 0}。
     *
     * <p>WHY：流式失败本身是 529 时，非流式重试的连续 529 预算从 1 起算，保证无论过载打在
     * 流式还是非流式，模型降级前的总 529 数一致（CC 注释 github issue #1513）。预置值填入
     * {@link RetryOptions#initialConsecutive529Errors()} 由非流式回退循环消费（withRetry.ts:186
     * {@code consecutive529Errors = options.initialConsecutive529Errors ?? 0}）。
     *
     * @param streamingError 流式失败异常
     * @return 0（非 529）/ 1（529）
     */
    static int computeInitialConsecutive529Errors(Throwable streamingError) {
        return ErrorClassifier.is529Error(streamingError) ? 1 : 0;
    }

    /**
     * [RV-03-01] 非流式回退执行 · 对齐 CC executeNonStreamingRequest（claude.ts:818-910）+
     * withRetry（withRetry.ts:170-517）。
     *
     * <p>流式失败后：触发 onStreamingFallback（loop tombstone 部分消息）→ 非流式 messages.create
     * 重试（同 history/tools，max_tokens 按 {@link #MAX_NON_STREAMING_TOKENS} 封顶）→ 产出
     * AssistantMessage 走 onAssistantMessage/onComplete。非流式重试循环自带 withRetry 语义：
     * 连续 529 计数（初始 = 流式 529 预置值，withRetry.ts:186 {@code initialConsecutive529Errors ?? 0}）、
     * 退避重试、耗尽即失败。连续 529 达阈值 → 回退失败 → 上层 onError(原始流式错误) →
     * LlmAgentLoop Path3 以 loop 级 fallbackModel 做模型降级（fallbackModel 在 provider 不可见）。
     *
     * @return true=回退成功并已送达 onAssistantMessage/onComplete；false=回退失败（调用方走 onError 原错误）
     */
    private boolean nonStreamingFallback(ProviderConfig config, String modelName,
                                         List<SystemPromptBlock> systemPromptBlocks,
                                         List<ChatMessageDto> history, ArrayNode tools,
                                         Integer maxOutputTokensOverride, TaskBudgetParam taskBudget,
                                         String effortValue, Throwable streamingError,
                                         AtomicBoolean aborted, Runnable onStreamingFallback,
                                         Consumer<AssistantMessage> onAssistantMessage,
                                         Runnable onComplete,
                                         Boolean skipCacheWrite,
                                         LlmCallScope scope) {
        // [usage-gateway] scope 整份透传（归因 + 记账出口同源；由 runNonStreamingWithRetries 内部
        //   一次性取 agentContext）。
        return runNonStreamingWithRetries(config, modelName, systemPromptBlocks, history, tools,
            maxOutputTokensOverride, taskBudget, effortValue, streamingError, aborted,
            onStreamingFallback, onAssistantMessage, onComplete, skipCacheWrite, scope,
            null, false);   // [Wn] 兼容包装：不启用封顶（新调用点直接走 runNonStreamingWithRetries）
    }

    /**
     * [流空闲看门狗 · 规格 §3] 非流式发送 + 重试壳（由 {@link #nonStreamingFallback} 的既有实现
     * <b>原样搬出</b>，供两处复用）：
     * <ul>
     *   <li>A) 流式 catch 的自动回退（streamingError = 流式错误，带 529 预置计数）；</li>
     *   <li>B) forceNonStreaming 强制入口（streamingError = null，onStreamingFallback = null——
     *       CC retryWithoutStreaming 路径同样不发 fallback 通知，exe 223,167,514 无 dh 调用）。</li>
     * </ul>
     */
    private boolean runNonStreamingWithRetries(ProviderConfig config, String modelName,
                                         List<SystemPromptBlock> systemPromptBlocks,
                                         List<ChatMessageDto> history, ArrayNode tools,
                                         Integer maxOutputTokensOverride, TaskBudgetParam taskBudget,
                                         String effortValue, Throwable streamingError,
                                         AtomicBoolean aborted, Runnable onStreamingFallback,
                                         Consumer<AssistantMessage> onAssistantMessage,
                                         Runnable onComplete,
                                         Boolean skipCacheWrite,
                                         // [usage-gateway 合并] 末参由 AgentContext 升级为 LlmCallScope：
                                         //   本方法体内既有「归因」消费（nonStreamingSend / emitApiTerminalEvent）
                                         //   又有「用量结算」消费（recordSettled / recordAttempt），
                                         //   两处同源 ⇒ 与 doStream 同一取舍（类型替换保 positional 索引）。
                                         LlmCallScope scope,
                                         // [Wn] 见 resolveNonStreamingTimeoutRetryBudget；
                                         //   null/false = 本机制不介入（forceNonStreaming 入口即此）
                                         Long nonStreamingTimeoutMs, boolean failedStreamOutlastedTimeout) {
        // [usage-gateway] 归因上下文逐字保留：消费点不变，取值源由 scope.agentContext() 一次性取出
        //   （null 作用域安全 ⇒ 无 sink/无归因时行为与替换前一致）。
        AgentContext agentContext = LlmCallScope.agentContextOf(scope);
        // [Wn 封顶] 对齐 CC exe 223,010,874（预算 -1=不介入；env 与门控只读一次）
        int wnBudget = nonStreamingTimeoutMs != null
            ? resolveNonStreamingTimeoutRetryBudget(System.getenv("CLAUDE_CODE_NONSTREAMING_TIMEOUT_RETRIES"),
                ErrorClassifier.isEnvTruthy(System.getenv("CLAUDE_CODE_RETRY_WATCHDOG")),
                failedStreamOutlastedTimeout)
            : -1;
        int timeoutRetriesUsed = 0;
        if (onStreamingFallback != null) {
            try {
                onStreamingFallback.run();
            } catch (Exception ex) {
                log.warn("[AnthropicSdkProvider] onStreamingFallback 回调异常: {}", ex.toString());
            }
        }
        // CC claude.ts:2559：流式失败若为 529，非流式 529 预算从 1 起算（claude.ts:830/:903 透传）
        RetryOptions retryOptions = new RetryOptions(
            null, modelName, null, null, null, () -> aborted != null && aborted.get(),
            null, computeInitialConsecutive529Errors(streamingError));
        // withRetry.ts:186 consecutive529Errors = options.initialConsecutive529Errors ?? 0
        int consecutive529Errors = retryOptions.initialConsecutive529Errors() != null
            ? retryOptions.initialConsecutive529Errors() : 0;
        int maxRetries = WithRetryEngine.getDefaultMaxRetries();
        int attempts = 0;
        while (attempts++ < maxRetries + 1) {
            if (aborted != null && aborted.get()) {
                log.info("[AnthropicSdkProvider] 非流式回退中止，放弃");
                return false;
            }
            long attemptStartMs = System.currentTimeMillis(); // [A-13] 每次非流式尝试 = 一次真实 LLM 调用
            try {
                AssistantMessage msg = nonStreamingSend(config, modelName, systemPromptBlocks,
                    history, tools, maxOutputTokensOverride, taskBudget, effortValue, attemptStartMs,
                    skipCacheWrite, agentContext);
                // [usage-gateway] 回退尝试成功（B.4 流式回退非流式）：上报该次非流式结果的 usage。
                //   与失败流式尝试的 FAILED 快照各自一条，是预期行为——上游对两次尝试都可能已计费，
                //   账本按「尝试」逐条入账（用户裁定：中断/失败也要统计实际开销）。
                LlmCallScope.recordSettled(scope, msg.usage());
                if (onAssistantMessage != null) {
                    onAssistantMessage.accept(msg);
                }
                if (onComplete != null) {
                    onComplete.run();
                }
                log.info("[AnthropicSdkProvider] 流式失败→非流式回退成功 (attempt={}, model={}, 529预置={}) · CC claude.ts:2505-2562",
                    attempts, modelName, retryOptions.initialConsecutive529Errors());
                return true;
            } catch (Throwable e2) {
                if (aborted != null && aborted.get()) {
                    // [usage-gateway] 该次非流式尝试已在途被取消 → ABORTED 快照；非流式 create 抛错时
                    //   拿不到任何 usage 数据 ⇒ EMPTY+UNKNOWN（不伪造估算值，下游按 hasTokens() 过滤）。
                    recordAttempt(scope, AgentUsage.EMPTY, LlmUsagePhase.ABORTED);
                    return false;
                }
                if (e2 instanceof java.util.concurrent.CancellationException) {
                    recordAttempt(scope, AgentUsage.EMPTY, LlmUsagePhase.ABORTED);
                    return false;
                }
                // [usage-gateway] 该次非流式尝试失败 → FAILED 快照（每次尝试 = 一次真实 LLM 调用，
                //   上游可能已计费；重试循环里每次失败各落一行，账本按尝试求和）。
                recordAttempt(scope, AgentUsage.EMPTY, LlmUsagePhase.FAILED);
                // [P-1] catch 顶部翻译 SDK 异常 → LlmApiException（保留 headers）· CC withRetry.ts:331-334/:377-382
                //   raw AnthropicServiceException 使下方 is529Error / isRetryable（ErrorClassifier
                //   LlmApiException instanceof 类型闸）与 retry-after 提取（extractRetryAfterSeconds 仅认
                //   LlmApiException headers）全失守 → 回退循环实际不重试 429/529（偏离 CC :331-334/:377-382）。
                e2 = translateSdkError(e2);
                // [A-13] per-LLM-call 非流式尝试错误事件（每次尝试 = 一次真实 LLM 调用）· CC logAPIError
                emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName,
                    history == null ? 0 : history.size(), e2, null, attemptStartMs), agentContext);
                // [Wn 封顶 · 对齐 CC exe 223,010,874] 命中（超时类 + elapsed≥0.9×超时值）：
                //   超预算 → 中止；未超预算 → 计数后照走下方通用重试（"封顶"读法）
                if (wnBudget >= 0 && isTimeoutInCauseChain(e2)
                        && System.currentTimeMillis() - attemptStartMs
                            >= (long) (nonStreamingTimeoutMs * 0.9)) {
                    if (timeoutRetriesUsed >= wnBudget) {
                        log.error("[AnthropicSdkProvider] 非流式回退超时重试预算尽（Wn={}），放弃"
                            + " · CC api_request_nonstreaming_timeout_exhausted", wnBudget);
                        return false;
                    }
                    timeoutRetriesUsed++;
                    log.warn("[AnthropicSdkProvider] 非流式回退超时（elapsed≥90%×{}ms），重试 {}/{}",
                        nonStreamingTimeoutMs, timeoutRetriesUsed, wnBudget);
                }
                if (ErrorClassifier.is529Error(e2)) {
                    if (TransientErrorHandler.isEligibleFor529Fallback(modelName)) {
                        consecutive529Errors++;
                        if (consecutive529Errors >= ApiErrors.MAX_CONSECUTIVE_529) {
                            log.warn("[AnthropicSdkProvider] 非流式回退连续 {} 次 529（含流式预置 {}），放弃回退"
                                    + " → 上层 Path3 模型降级 · CC withRetry.ts:334-337",
                                consecutive529Errors, retryOptions.initialConsecutive529Errors());
                            return false;
                        }
                    } else {
                        log.warn("[AnthropicSdkProvider] 非流式回退 529 但主模型 {} 非降级资格，仅退避 · CC withRetry.ts:329-333",
                            modelName);
                    }
                }
                if (!ErrorClassifier.isRetryable(e2)) {
                    log.warn("[AnthropicSdkProvider] 非流式回退不可重试错误，放弃: {}", e2.toString());
                    return false;
                }
                long delayMs = RetryDelayCalculator.calculate(attempts,
                    e2 instanceof LlmApiException lae2 ? ErrorClassifier.extractRetryAfterSeconds(lae2) : null,
                    ApiErrors.MAX_DELAY_MS);
                log.warn("[AnthropicSdkProvider] 非流式回退重试 attempt={}/{} 退避 {}ms · CC withRetry.ts:429-463",
                    attempts, maxRetries, delayMs);
                if (delayMs > 0) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        }
        return false;
    }

    /**
     * [RV-03-01] 非流式单次发送 · 对齐 CC executeNonStreamingRequest 的
     * {@code anthropic.messages.create({...adjustedParams}, {signal, timeout})}（claude.ts:870-903）。
     *
     * <p>SDK 路径：buildMessageParams（同 history/tools）→ [DEC-RV-09] adjustParamsForNonStreaming
     * 对 max_tokens 封顶 {@link #MAX_NON_STREAMING_TOKENS}（claude.ts:3364-3389）→
     * {@code client.messages().create()}；解析 content blocks：text → content、tool_use → toolCalls、
     * thinking → reasoning、stop_reason → finishReason、usage.output_tokens → outputTokens。
     *
     * @return 完整 AssistantMessage（含 tool_use/thinking）
     */
    private AssistantMessage nonStreamingSend(ProviderConfig config, String modelName,
                                              List<SystemPromptBlock> systemPromptBlocks,
                                              List<ChatMessageDto> history, ArrayNode tools,
                                              Integer maxOutputTokensOverride, TaskBudgetParam taskBudget,
                                              String effortValue, long startMs,
                                              Boolean skipCacheWrite,
                                              com.nexusai.application.agent.subagent.AgentContext agentContext) {
        // [provider-custom-headers 任务 6] 流式失败回退路径同样解析 sessionId（history 是形参，必中）
        //   —— 不接则回退链的自定义 header 占位符只能落常量，与流式链语义不一致。
        String sessionId = SessionIdResolver.resolve(history, null);
        AnthropicClient client = buildClient(config, sessionId);
        // [C] 流式失败回退路径同样透传 skipCacheWrite（原硬编码 null）——回退链与流式链 marker 语义一致
        MessageCreateParams params = buildMessageParams(modelName, systemPromptBlocks, history, tools,
            maxOutputTokensOverride, taskBudget, effortValue, null, skipCacheWrite, null,
            StructuredOutputsSupport.isFirstPartyAnthropicBaseUrl(config.baseUrl()), config,
            isClaudeOAuthToken(config.apiKey()));
        // [DEC-RV-09] 非流式硬 cap 64000 · CC claude.ts:3364-3389 adjustParamsForNonStreaming
        //   （buildMessageParams 之后、create 之前无条件应用；claude.ts:857-860）
        params = adjustParamsForNonStreaming(params);
        Message message = client.messages().create(params);
        AssistantMessage msg = buildAssistantMessageFromMessage(message);
        // [A-13] per-LLM-call 非流式成功事件 · CC claude.ts:2858 logAPISuccessAndDuration
        Map<String, Object> attrs = nonStreamApiSuccessAttrs(modelName,
            history == null ? 0 : history.size(), msg.usage(), msg.finishReason(), null, startMs);
        attrs.put("didFallBackToNonStreaming", true); // 本路径恒为回退链（CC claude.ts:2593/:2686 fallbackMessage）
        emitApiTerminalEvent("tengu_api_success", attrs, agentContext);
        return msg;
    }

    /** 非流式 SDK Message → AssistantMessage（text / tool_use / thinking / stop_reason / output_tokens）。 */
    static AssistantMessage buildAssistantMessageFromMessage(Message message) {
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        StringBuilder thinkingSignature = new StringBuilder();
        List<ToolUseBlock> toolCalls = new ArrayList<>();
        // [content-blocks] 非流式 content 数组本就是真实顺序 → 直接按下标采集。
        List<com.nexusai.model.session.dto.ContentBlockDto> blocks = new ArrayList<>();
        int blockIndex = 0;
        for (var block : message.content()) {
            if (block.isText()) {
                String s = block.text().map(t -> t.text()).orElse(null);
                if (s != null) text.append(s);
                if (s != null && !s.isEmpty()) {
                    blocks.add(com.nexusai.model.session.dto.ContentBlockDto.text(s, blockIndex));
                }
                blockIndex++;
            } else if (block.isThinking()) {
                String s = null;
                String sig = null;
                if (block.thinking().isPresent()) {
                    var t = block.thinking().get();
                    s = t.thinking();
                    // [thinking-passthrough] 非流式响应里 signature 与 thinking 同块返回，
                    //   必须留存以回传（否则下一轮 thinking 块无签名）。
                    sig = t.signature();
                }
                if (s != null) reasoning.append(s);
                if (sig != null && !sig.isEmpty()) thinkingSignature.append(sig);
                blocks.add(com.nexusai.model.session.dto.ContentBlockDto.thinking(s, sig, blockIndex));
                blockIndex++;
            } else if (block.isToolUse()) {
                var tu = block.asToolUse();
                JsonNode input;
                try {
                    JsonNode converted = tu._input() != null ? tu._input().convert(JsonNode.class) : null;
                    input = converted != null ? converted : JSON.createObjectNode();
                } catch (Exception e) {
                    input = JSON.createObjectNode();
                }
                toolCalls.add(new ToolUseBlock(tu.id(), tu.name(), input));
                blocks.add(com.nexusai.model.session.dto.ContentBlockDto.toolUse(
                    tu.id(), tu.name(), input.toString(), blockIndex));
                blockIndex++;
            }
        }
        String finishReason = message.stopReason().map(Object::toString).orElse(null);
        // [DEC-04] 非流式 usage 全字段解析 · CC claude.ts:870-903 non-streaming usage 透传
        // [R32-06] 嵌套字段 (server_tool_use/service_tier/cache_creation) 一并解析 · 对齐
        //   CC agentToolUtils.ts:243-255 usage 7 子字段 (SDK Usage 已暴露三个 Optional 访问器)
        var usage = message.usage();
        AgentUsage agentUsage = new AgentUsage(
            usageLong(usage::inputTokens), usageLong(usage::outputTokens),
            usage.cacheCreationInputTokens().orElse(0L), usage.cacheReadInputTokens().orElse(0L),
            parseServerToolUse(usage),
            usage.serviceTier().map(com.anthropic.models.messages.Usage.ServiceTier::asString).orElse(null),
            parseCacheCreation(usage),
            // [OD-01 provider 接线] 累计 cache_deleted_input_tokens（CC message.usage 顶层字段，
            // microCompact.ts:374；非流式整响应 message.usage 同样携带）
            "", List.of(), "standard", parseCacheDeletedInputTokens(usage));
        if (log.isDebugEnabled()) {
            log.debug("AnthropicSdkProvider 非流式 usage: {} · CC claude.ts:870-903", agentUsage);
        }
        return new AssistantMessage(text.toString(), finishReason, toolCalls,
            reasoning.toString(), null, agentUsage, null,
            thinkingSignature.length() == 0 ? null : thinkingSignature.toString(),
            blocks);
    }

    /**
     * [DEC-04] 从 Anthropic SDK Usage 安全提取 long 字段。
     *
     * <p>SDK required accessor（{@code inputTokens()}/{@code outputTokens()}）在响应 JSON 缺字段时抛
     * AnthropicInvalidDataException（网关/测试响应可能只给 output_tokens 不给 input_tokens）；
     * 必须安全提取, 缺省 → 0（对齐 CC 缺省 0, tokens.ts:49-51 ?? 0）。
     *
     * @param required SDK required accessor（可抛 AnthropicInvalidDataException 的 Supplier）
     * @return 字段值; 缺失/异常 → 0
     */
    static long usageLong(java.util.function.Supplier<Long> required) {
        try {
            Long v = required.get();
            return v != null ? v : 0L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /**
     * [R32-06] 从 SDK Usage 解析 server_tool_use · 对齐 CC agentToolUtils.ts:243-248
     * {@code server_tool_use: { web_search_requests, web_fetch_requests }}（claude.ts:2947-2953
     * updateUsage 从 message_start usage 读取）。
     *
     * <p>Anthropic SDK {@code Usage.serverToolUse()} 返回 {@code Optional<ServerToolUsage>}（含
     * {@code webSearchRequests()}/{@code webFetchRequests()} 两个 required long）；缺失 → null
     * （对齐 CC nullable）。required 访问器在网关/测试响应缺字段时抛异常 → 经 {@link #usageLong}
     * 安全降 0。
     *
     * @param usage SDK message_start usage（可 null）
     * @return AgentUsage.ServerToolUse；usage 或 server_tool_use 缺失 → null
     */
    static AgentUsage.ServerToolUse parseServerToolUse(com.anthropic.models.messages.Usage usage) {
        if (usage == null) {
            return null;
        }
        return usage.serverToolUse()
            .map(stu -> new AgentUsage.ServerToolUse(
                usageLong(stu::webSearchRequests),
                usageLong(stu::webFetchRequests)))
            .orElse(null);
    }

    /**
     * [OD-01 provider 接线] 从 SDK Usage 解析累计 cache_deleted_input_tokens · CC
     * {@code lastAsst.message.usage.cache_deleted_input_tokens}（microCompact.ts:374 /
     * query.ts:874-878，API 字段累计/sticky，减基线得每次操作 delta）。
     *
     * <p>SDK {@code Usage} 无 cache_deleted_input_tokens 访问器（agentToolUtils.ts:238-256
     * usage 7 子字段不含它）→ 经 {@code usage._additionalProperties()} 读取未知 JSON 字段
     * （anthropic-java-core 2.53.0 javap 自验：Usage 仅有 cache_creation/cache_read/input/output
     * 及 {@code _additionalProperties(): Map<String, JsonValue>}）。
     *
     * @param usage SDK message_start usage（可 null）
     * @return 累计 cache_deleted_input_tokens；usage 或字段缺失/非数值 → 0
     */
    static long parseCacheDeletedInputTokens(com.anthropic.models.messages.Usage usage) {
        if (usage == null) {
            return 0L;
        }
        try {
            Object v = usage._additionalProperties().get("cache_deleted_input_tokens");
            if (v instanceof com.anthropic.core.JsonValue jv) {
                Number n = jv.convert(Number.class);
                if (n != null) {
                    return n.longValue();
                }
            }
        } catch (RuntimeException e) {
            // _additionalProperties 读取/转换异常（SDK 版本差异）→ 0，等价 CC 字段缺失 ?? 0
            log.debug("AnthropicSdkProvider parseCacheDeletedInputTokens 异常: {} → 0", e.toString());
        }
        return 0L;
    }

    /**
     * [R32-06] 从 SDK Usage 解析 cache_creation · 对齐 CC agentToolUtils.ts:250-255
     * {@code cache_creation: { ephemeral_1h_input_tokens, ephemeral_5m_input_tokens }}（claude.ts:2956-2963
     * updateUsage 从 message_start usage 读取；CC 注释明言 SDK BetaMessageDeltaUsage 缺该字段,
     * 故只在 message_start 解析一次）。
     *
     * <p>Anthropic SDK {@code Usage.cacheCreation()} 返回 {@code Optional<CacheCreation>}（含
     * {@code ephemeral1hInputTokens()}/{@code ephemeral5mInputTokens()} 两个 required long）；缺失
     * → null（对齐 CC nullable）。
     *
     * @param usage SDK message_start usage（可 null）
     * @return AgentUsage.CacheCreation；usage 或 cache_creation 缺失 → null
     */
    static AgentUsage.CacheCreation parseCacheCreation(com.anthropic.models.messages.Usage usage) {
        if (usage == null) {
            return null;
        }
        return usage.cacheCreation()
            .map(cc -> new AgentUsage.CacheCreation(
                usageLong(cc::ephemeral1hInputTokens),
                usageLong(cc::ephemeral5mInputTokens)))
            .orElse(null);
    }

    /** SDK RawMessageStreamEvent → StreamState 逐事件映射（含 unknown=ping no-op）。 */
    static void mapStreamEvent(RawMessageStreamEvent event,
                               StreamState state,
                               Consumer<String> onChunk,
                               Consumer<ToolUseBlock> onToolCallComplete,
                               Consumer<String> onReasoningChunk,
                               java.util.Set<String> completedToolIds) {
        if (event.isMessageStart()) {
            state.sawMessageStart = true; // [stream-integrity] CC partialMessage 等价物
            RawMessageStartEvent start = event.asMessageStart();
            var usage = start.message() != null ? start.message().usage() : null;
            if (usage != null) {
                // [DEC-04] message_start.usage 携带 input_tokens (最终值) + cache_read/cache_creation + 初始 output_tokens
                state.inputTokens = usageLong(usage::inputTokens);
                state.cacheReadInputTokens = usage.cacheReadInputTokens().orElse(0L);
                state.cacheCreationInputTokens = usage.cacheCreationInputTokens().orElse(0L);
                state.outputTokens = usageLong(usage::outputTokens);
                // [R32-06] 嵌套字段解析 · 对齐 CC claude.ts:2947-2963 updateUsage
                //   (server_tool_use/cache_creation/service_tier 只从 message_start usage 读)
                state.serverToolUse = parseServerToolUse(usage);
                state.serviceTier = usage.serviceTier()
                    .map(com.anthropic.models.messages.Usage.ServiceTier::asString).orElse(null);
                state.cacheCreation = parseCacheCreation(usage);
                // [OD-01 provider 接线] 累计 cache_deleted_input_tokens（input 侧字段随 message_start
                //   usage 上报）· CC microCompact.ts:374 / query.ts:874-878
                state.cacheDeletedInputTokens = parseCacheDeletedInputTokens(usage);
                if (log.isDebugEnabled()) {
                    log.debug("AnthropicSdkProvider message_start usage: input={} output={} cacheRead={} cacheCreation={} "
                            + "serverToolUse={} serviceTier={} cacheCreation(1h/5m)={}/{} cacheDeleted={} "
                            + "· CC claude.ts:2214 updateUsage + microCompact.ts:374",
                        state.inputTokens, state.outputTokens, state.cacheReadInputTokens, state.cacheCreationInputTokens,
                        state.serverToolUse, state.serviceTier,
                        state.cacheCreation != null ? state.cacheCreation.ephemeral1hInputTokens() : null,
                        state.cacheCreation != null ? state.cacheCreation.ephemeral5mInputTokens() : null,
                        state.cacheDeletedInputTokens);
                }
            }
        } else if (event.isMessageDelta()) {
            RawMessageDeltaEvent deltaEvent = event.asMessageDelta();
            var delta = deltaEvent.delta();
            if (delta != null && delta.stopReason().isPresent()) {
                state.finishReason = delta.stopReason().get().toString();
            }
            var usage = deltaEvent.usage();
            if (usage != null) {
                // [DEC-04] message_delta.usage.output_tokens 为最终覆盖值（CC claude.ts:2214 message_delta 分支）
                state.outputTokens = usageLong(usage::outputTokens);
            }
        } else if (event.isContentBlockStart()) {
            RawContentBlockStartEvent cb = event.asContentBlockStart();
            var block = cb.contentBlock();
            if (block.isToolUse()) {
                var tu = block.asToolUse();
                ToolCallAccumulator acc = new ToolCallAccumulator();
                acc.index = (int) cb.index();
                acc.id = tu.id();
                acc.name = tu.name();
                state.toolCalls.put(acc.index, acc);
                state.blockTypes.put(acc.index, "tool_use");
            } else if (block.isThinking()) {
                state.thinkingBlockIdx = (int) cb.index();
                state.blockTypes.put((int) cb.index(), "thinking");
                state.thinkingByIndex.computeIfAbsent((int) cb.index(), k -> new StringBuilder());
                // [thinking-passthrough] content_block_start 也可能直接带 signature
                //   （非增量形态的上游）；空串不动，保留后续 signature_delta 累积结果。
                String sig0 = block.asThinking().signature();
                if (sig0 != null && !sig0.isEmpty()) {
                    state.signature.append(sig0);
                }
            } else if (block.isText()) {
                state.blockTypes.put((int) cb.index(), "text");
                state.textByIndex.computeIfAbsent((int) cb.index(), k -> new StringBuilder());
            }
        } else if (event.isContentBlockDelta()) {
            RawContentBlockDeltaEvent d = event.asContentBlockDelta();
            int idx = (int) d.index();
            var delta = d.delta();
            if (delta.isText()) {
                String s = delta.asText().text();
                state.content.append(s);
                state.textByIndex.computeIfAbsent(idx, k -> new StringBuilder()).append(s == null ? "" : s);
                if (onChunk != null) onChunk.accept(s);
            } else if (delta.isInputJson()) {
                ToolCallAccumulator acc = state.toolCalls.get(idx);
                if (acc != null) {
                    String partial = delta.asInputJson().partialJson();
                    if (partial != null) {
                        acc.args += partial;
                    }
                }
            } else if (delta.isThinking()) {
                String s = delta.asThinking().thinking();
                if (s != null) {
                    state.reasoning.append(s);
                    state.thinkingByIndex.computeIfAbsent(idx, k -> new StringBuilder()).append(s);
                    if (onReasoningChunk != null) onReasoningChunk.accept(s);
                }
            } else if (delta.isSignature()) {
                // [thinking-passthrough] 签名增量（thinking 块收尾时上游下发一次）·
                //   回传给下一轮请求的 thinking 块（同一模型必须原样带回）。
                String sig = delta.asSignature().signature();
                if (sig != null) {
                    state.signature.append(sig);
                }
            }
        } else if (event.isContentBlockStop()) {
            state.sawCompletedBlock = true; // [stream-integrity] CC newMessages>0 等价信号（有完成块=有可用产出）
            int idx = (int) event.asContentBlockStop().index();
            ToolCallAccumulator acc = state.toolCalls.get(idx);
            if (acc != null && acc.isComplete() && completedToolIds != null
                && completedToolIds.add(acc.id)) {
                try {
                    if (onToolCallComplete != null) onToolCallComplete.accept(acc.toBlock());
                } catch (Throwable t) {
                    log.warn("onToolCallComplete callback threw: {}", t.toString());
                }
            }
        } else if (event.isMessageStop()) {
            // 流结束, no-op
        } else {
            // unknown（ping 等）→ no-op · SDK 把未识别 type 落入 _json()（校验通过不抛）
            log.debug("AnthropicSdkProvider unknown event: {}", event._json());
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // chat（非流式）· SDK create()
    // ════════════════════════════════════════════════════════════════════

    @Override
    public String chat(ProviderConfig config,
                       String modelName,
                       String systemPrompt,
                       String userMessage) {
        // [A#3] chat() 不在本批 12 个 terminal 发射点之列（那些点只在 chatWithRaw /
        //   chatWithOptions / chatWithOptionsMessage），但内部委托到 chatWithRaw，故显式传
        //   null —— 本入口不携带归因上下文（残差登记于批 2b 报告）。改走 chatWithRaw 的调用方
        //   才能携带。
        LlmRawResponse raw = chatWithRaw(config, modelName, systemPrompt, userMessage, null);
        return raw.content();
    }

    @Override
    public LlmRawResponse chatWithRaw(ProviderConfig config,
                                      String modelName,
                                      String systemPrompt,
                                      String userMessage,
                                      AgentContext agentContext) {
        if (config == null || !config.isUsable()) {
            throw new IllegalStateException(
                "AnthropicSdkProvider.chatWithRaw called without usable ProviderConfig");
        }
        long chatStartMs = System.currentTimeMillis(); // [A-13] per-LLM-call durationMs 起点
        try {
            // [provider-custom-headers 任务 6] chatWithRaw **既没有 history 也没有 options**
            //   （自造历史里 sessionId 恒 null）→ resolve(null, null) 恒 null → 占位符落兜底常量。
            //   ⚠️ 不要为了"好看"去翻 MDC —— 见 SessionIdResolver 类 javadoc。
            String sessionId = SessionIdResolver.resolve(null, null);
            AnthropicClient client = buildClient(config, sessionId);
            MessageCreateParams params = buildMessageParams(modelName, toSingleOrgBlock(systemPrompt),
                userMessage == null ? List.of() : List.of(
                    new ChatMessageDto(null, null, Role.user, null, userMessage,
                        null, null, null, null, null, null, null, null, null,
                        null, java.util.List.of(), java.util.List.of())),
                null, null, null, null, null, null, null,
                StructuredOutputsSupport.isFirstPartyAnthropicBaseUrl(config.baseUrl()), config,
                isClaudeOAuthToken(config.apiKey()));

            // [DEC-RV-09] 非流式硬 cap 64000（CC claude.ts:857-860 executeNonStreamingRequest 内
            // adjustParamsForNonStreaming(retryParams, MAX_NON_STREAMING_TOKENS)——buildMessageParams 之后、create 之前无条件应用）
            long rawMaxTokens = params.maxTokens();
            params = adjustParamsForNonStreaming(params);
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider 非流式 cap: 原始 max_tokens={} → capped={}（CC claude.ts:857-860 MAX_NON_STREAMING_TOKENS）",
                    rawMaxTokens, params.maxTokens());
            }

            // [CC claude.ts:1832 withResponse()] → request-id header (CC _request_id)
            HttpResponseFor<Message> raw = client.messages().withRawResponse().create(params);
            String requestId = raw.requestId().orElse(null);
            Message message = raw.parse();

            String messageId = message.id();
            StringBuilder textBuf = new StringBuilder();
            StringBuilder thinkingBuf = new StringBuilder();
            for (var block : message.content()) {
                if (block.isText()) {
                    String t = block.text().get().text();
                    if (t != null) textBuf.append(t);
                } else if (block.isThinking()) {
                    String t = block.thinking().get().thinking();
                    if (t != null) thinkingBuf.append(t);
                }
            }
            String contentStr = textBuf.toString();
            String thinkingStr = thinkingBuf.length() > 0 ? thinkingBuf.toString() : null;

            if (log.isInfoEnabled()) {
                log.info("[AnthropicSdkProvider] chatWithRaw 提取: messageId={} requestId={} contentLen={} thinkingBlocks={}",
                    messageId, requestId, contentStr.length(),
                    thinkingStr != null ? thinkingStr.length() : 0);
            }
            consumePostCompactionAtApiSuccess(null);
            // [A-13] per-LLM-call 非流式成功事件（chat 系列）· CC claude.ts:2858 logAPISuccessAndDuration
            emitApiTerminalEvent("tengu_api_success", nonStreamApiSuccessAttrs(modelName,
                userMessage == null ? 0 : 1, null, null, null, chatStartMs), agentContext);
            // [IMP-6 OPD-WF6-02-RV] usage 提取 · 对齐 CC extractUsage（yoloClassifier.ts:609-618）
            //   从 API 响应 message.usage 提取 4 token 字段（缺省 ?? 0，同 line 613-616）。
            //   SDK usage() 为 required accessor：响应缺 usage（网关/测试响应）时抛
            //   AnthropicInvalidDataException → try/catch 视为无 usage（null，如实暴露缺口）。
            LlmProvider.LlmUsage usage = null;
            try {
                var apiUsage = message.usage();
                usage = new LlmProvider.LlmUsage(
                    Math.toIntExact(usageLong(apiUsage::inputTokens)),
                    Math.toIntExact(usageLong(apiUsage::outputTokens)),
                    Math.toIntExact(apiUsage.cacheReadInputTokens().orElse(0L)),
                    Math.toIntExact(apiUsage.cacheCreationInputTokens().orElse(0L)));
            } catch (RuntimeException e) {
                if (log.isDebugEnabled()) {
                    log.debug("AnthropicSdkProvider chatWithRaw: usage 缺失/异常 → null（IMP-6 usage 通道）: {}",
                        e.getMessage());
                }
            }
            return new LlmRawResponse(contentStr, messageId, thinkingStr, requestId, usage);
        } catch (Exception e) {
            log.error("AnthropicSdkProvider.chatWithRaw failed: {}", e.toString());
            emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName,
                userMessage == null ? 0 : 1, e, null, chatStartMs), agentContext);
            throw new RuntimeException("Anthropic chatWithRaw failed: " + e.getMessage(), e);
        }
    }

    @Override
    public String chatWithOptions(ProviderConfig config, String modelName, String systemPrompt,
                                  String userMessage, LlmProvider.ChatRequestOptions options) {
        if (config == null || !config.isUsable()) {
            throw new IllegalStateException(
                "AnthropicSdkProvider.chatWithOptions called without usable ProviderConfig");
        }
        long chatStartMs = System.currentTimeMillis(); // [A-13] per-LLM-call durationMs 起点
        // [A#3 tuc-invoking-req] chat 家族显式归因载体：从 request 对象取，供本方法 terminal
        //   发射点（success/error）消费。null = 主线程 / 无归因（等价 CC undefined）。
        AgentContext agentContext = options != null ? options.agentContext() : null;
        List<ChatMessageDto> history = new ArrayList<>(); // [A-13] catch 需 messageCount → 提升到 try 外作用域
        try {
            if (options != null && options.history() != null) {
                history.addAll(options.history());
            }
            if (userMessage != null) {
                history.add(new ChatMessageDto(null, null, Role.user, null, userMessage,
                    null, null, null, null, null, null, null, null, null,
                    null, java.util.List.of(), java.util.List.of()));
            }
            ArrayNode tools = options != null ? options.tools() : null;
            // [P2-16] 对齐 CC claude.ts:744-745 abort 消费 — 请求前 signal.aborted 预检
            if (options != null && options.abortController() != null
                && options.abortController().isCancelled()) {
                throw new java.util.concurrent.CancellationException(
                    "AnthropicSdkProvider chatWithOptions aborted (CC claude.ts:744-745)");
            }
            Double temperature = options != null ? options.temperature() : null;
            Integer maxTokens = options != null ? options.maxTokens() : null;
            LlmProvider.ChatRequestOptions.OutputFormat outputFormat =
                options != null ? options.outputFormat() : null;
            Boolean skipCacheWrite = options != null ? options.skipCacheWrite() : null;

            // [provider-custom-headers 任务 6] chatWithOptions 系列：签名里没有 history 形参，
            //   ② 级来源 = options.history()（第 ① 级结构上不可达）。options 为 null → null → 落常量。
            //   ⚠️ 不读 MDC（见 SessionIdResolver 类 javadoc）。
            String sessionId = SessionIdResolver.resolve(null,
                options != null ? options.history() : null);
            AnthropicClient client = buildClient(config, sessionId);
            MessageCreateParams params = buildMessageParams(modelName, toSingleOrgBlock(systemPrompt), history, tools,
                maxTokens, null,
                // [thinking-disabled-passthrough] 非流式同样消费 options.thinkingConfig()
                //   （此前写死 null ⇒ disabled 被静默升级成 adaptive）
                resolveEffortForThinking(null,
                    options != null ? options.thinkingConfig() : null),
                outputFormat, skipCacheWrite,
                options != null ? options.enablePromptCaching() : null,
                StructuredOutputsSupport.isFirstPartyAnthropicBaseUrl(config.baseUrl()), config,
                isClaudeOAuthToken(config.apiKey()));
            if (temperature != null && params.thinking().isEmpty()) {
                // [P2-16] thinking disabled 时写 temperature（CC claude.ts:1693-1694）
                // [thinking-adaptive 2026-10-10] 判据显式化：请求带 thinking（现恒 adaptive）时不写
                //   temperature —— 对齐 CC（thinking 活跃时 API 要求 temperature=1，CC 仅在 disabled 时写）。
                params = params.toBuilder().temperature(temperature).build();
            }

            // [DEC-RV-09] 非流式硬 cap 64000（CC claude.ts:857-860 executeNonStreamingRequest 内
            // adjustParamsForNonStreaming(retryParams, MAX_NON_STREAMING_TOKENS)——buildMessageParams 之后、create 之前无条件应用）
            long rawMaxTokens = params.maxTokens();
            params = adjustParamsForNonStreaming(params);
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider 非流式 cap: 原始 max_tokens={} → capped={}（CC claude.ts:857-860 MAX_NON_STREAMING_TOKENS）",
                    rawMaxTokens, params.maxTokens());
            }

            // [WF3-04 explainer] 强制 tool_choice（CC options.tool_choice）→ ToolChoiceTool
            params = applyToolChoice(params, options);

            Message message = client.messages().create(params);
            StringBuilder textBuf = new StringBuilder();
            // AS-02（rev2）：多 text block 拼接对齐 CC getAssistantMessageText join('\n')
            // （messages.ts:2843-2856）——相邻 text block 之间补 '\n' 分隔；单 block 字节不变。
            // 差异限定 Anthropic 路径（OpenAI extractContent 单字符串无多 block 语义，EV-AS-29）。
            String text = extractAssistantText(message.content());
            textBuf.append(text);
            if (log.isInfoEnabled()) {
                log.info("[AnthropicSdkProvider] chatWithOptions: model={} contentLen={} messages={} temperature={} querySource={} skipCacheWrite={} enablePromptCaching={} agents={} hasAppendSystemPrompt={} mcpTools={}",
                    modelName, textBuf.length(), history.size(),
                    temperature, options != null ? options.querySource() : null,
                    options != null ? options.skipCacheWrite() : null,
                    options != null ? options.enablePromptCaching() : null,
                    options != null && options.agents() != null ? options.agents().size() : 0,
                    options != null ? options.hasAppendSystemPrompt() : null,
                    options != null && options.mcpTools() != null ? options.mcpTools().size() : 0);
            }
            consumePostCompactionAtApiSuccess(history);
            // [A-13] per-LLM-call 非流式成功事件（chat 系列）· CC claude.ts:2858 logAPISuccessAndDuration
            emitApiTerminalEvent("tengu_api_success", nonStreamApiSuccessAttrs(modelName, history.size(),
                null, null, options != null ? options.querySource() : null, chatStartMs), agentContext);
            return textBuf.toString();
        } catch (java.util.concurrent.CancellationException e) {
            // AS-04（rev2）：abort 预检 CancellationException 原样透传（不包装）——对齐 CC
            // APIUserAbortError 直达服务层（awaySummary.ts:68），服务层 catch(CancellationException)
            // 静默 null 无日志；旧实现包装 RuntimeException 使 abort 落入「generation failed」日志分支
            throw e;
        } catch (AnthropicServiceException e) {
            // [P-1] SDK HTTP 面异常（AnthropicServiceException，含 429/5xx 子类
            // RateLimitException/InternalServerException，javap 实证 statusCode()）→
            // translateSdkError 保留 headers 后透传 —— 对齐 CC isApiErrorMessage 分类
            // （awaySummary.ts:60-65）与 OpenAI 路径 translateSdkError（OpenAiSdkProvider:977-998）；
            // 服务层 catch(LlmApiException)「API error」debug 分支可达。旧实现 emptyMap 丢 headers
            // 使 retry-after / unified-reset 不可达（CC withRetry.ts:519-528 / :814-822 全读 headers）
            // → Path3 429/529 退避失守。AnthropicRetryableException extends AnthropicException
            // （非 ServiceException）不受影响，仍走下方包装面。
            RuntimeException translated = translateSdkError(e);
            // [A-13] per-LLM-call 错误事件 · CC claude.ts:2720/:2776 logAPIError
            emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName, history.size(), translated,
                options != null ? options.querySource() : null, chatStartMs), agentContext);
            throw translated;
        } catch (Exception e) {
            log.error("AnthropicSdkProvider.chatWithOptions failed: {}", e.toString());
            emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName, history.size(), e,
                options != null ? options.querySource() : null, chatStartMs), agentContext);
            throw new RuntimeException("Anthropic chatWithOptions failed: " + e.getMessage(), e);
        }
    }

    /**
     * AS-02（rev2）：提取 assistant 消息全部 text block 文本 · 对齐 CC getAssistantMessageText
     * （messages.ts:2843-2856）——过滤 text block 后 {@code join('\n')}。非 text block
     * （thinking/tool_use 等）跳过且不产生分隔符；text 为 null 时按空串占位（CC text 恒 string，
     * null 不可能，行为等价）。
     *
     * @param blocks SDK 响应 content blocks（Message.content()）
     * @return join('\n') 后的文本（无 trim——trim 语义在服务层/调用方表达）
     */
    static String extractAssistantText(List<com.anthropic.models.messages.ContentBlock> blocks) {
        StringBuilder textBuf = new StringBuilder();
        boolean firstText = true;
        for (var block : blocks) {
            if (block.isText()) {
                String t = block.text().get().text();
                if (!firstText) {
                    textBuf.append('\n');
                }
                if (t != null) {
                    textBuf.append(t);
                }
                firstText = false;
            }
        }
        return textBuf.toString();
     }
    /**
     * [usage-gateway] 非流式带选项单次调用的完整产物（内部载体）·
     * {@link #chatWithOptionsMessage}（既有 AssistantMessage 投影）与 {@link #invoke}（网关完整结果 +
     * sink 上报）<b>共用同一次请求</b> —— 为统计用量再发一次调用或复制整段请求构造都是错的。
     *
     * @param message   既有投影（content / finishReason / toolCalls / usage 全在）
     * @param messageId 上游消息 id（CC assistantMessage.id · msg_xxx）
     * @param requestId API request_id 头（CC _request_id · req_xxx）；无头 → null
     * @param elapsedMs 本次请求耗时（ms）
     */
    private record NonStreamOutcome(AssistantMessage message, String messageId, String requestId,
                                    long elapsedMs) {
    }

    /**
     * [usage-gateway] 非流式带选项请求体构造 + 执行（chatWithOptionsMessage / invoke 的单一实现）。
     *
     * <p>行为与原 {@code chatWithOptionsMessage} 逐字一致（回调触发时机/次数、异常翻译、abort 预检
     * 均不变）；仅两点：① 走 {@code withRawResponse()} 取 request_id 头（与 chatWithRaw 同款，
     * <b>wire 零变化</b>，只多一次 header 读取）；② 回收耗时供 {@link #invoke} 的 elapsedMs。
     *
     * <p>对齐 CC sideQuery 返回 content blocks（permissionExplainer.ts:178-186）：强制
     * {@code tool_choice} 下 LLM 以 tool_use 作答，文本 content 为空 —— usage/toolCalls 经
     * {@link #buildAssistantMessageFromMessage} 提取（usage 已在此解析，invoke 直接复用）。
     */
    private NonStreamOutcome createWithOptions(ProviderConfig config, String modelName,
                                               String systemPrompt, String userMessage,
                                               LlmProvider.ChatRequestOptions options) {
        if (config == null || !config.isUsable()) {
            throw new IllegalStateException(
                "AnthropicSdkProvider.chatWithOptionsMessage called without usable ProviderConfig");
        }
        long chatStartMs = System.currentTimeMillis(); // [A-13] per-LLM-call durationMs 起点
        // [A#3 tuc-invoking-req] chat 家族显式归因载体：从 request 对象取，供本方法 terminal
        //   发射点（success/error）消费。null = 主线程 / 无归因（等价 CC undefined）。
        AgentContext agentContext = options != null ? options.agentContext() : null;
        List<ChatMessageDto> history = new ArrayList<>(); // [A-13] catch 需 messageCount → 提升到 try 外作用域
        try {
            if (options != null && options.history() != null) {
                history.addAll(options.history());
            }
            if (userMessage != null) {
                history.add(new ChatMessageDto(null, null, Role.user, null, userMessage,
                    null, null, null, null, null, null, null, null, null,
                    null, java.util.List.of(), java.util.List.of()));
            }
            ArrayNode tools = options != null ? options.tools() : null;
            // [P2-16] 对齐 CC claude.ts:744-745 abort 消费 — 请求前 signal.aborted 预检
            if (options != null && options.abortController() != null
                && options.abortController().isCancelled()) {
                throw new java.util.concurrent.CancellationException(
                    "AnthropicSdkProvider chatWithOptionsMessage aborted (CC claude.ts:744-745)");
            }
            Double temperature = options != null ? options.temperature() : null;
            Integer maxTokens = options != null ? options.maxTokens() : null;
            LlmProvider.ChatRequestOptions.OutputFormat outputFormat =
                options != null ? options.outputFormat() : null;
            Boolean skipCacheWrite = options != null ? options.skipCacheWrite() : null;

            // [provider-custom-headers 任务 6] chatWithOptions 系列：签名里没有 history 形参，
            //   ② 级来源 = options.history()（第 ① 级结构上不可达）。options 为 null → null → 落常量。
            //   ⚠️ 不读 MDC（见 SessionIdResolver 类 javadoc）。
            String sessionId = SessionIdResolver.resolve(null,
                options != null ? options.history() : null);
            AnthropicClient client = buildClient(config, sessionId);
            MessageCreateParams params = buildMessageParams(modelName, toSingleOrgBlock(systemPrompt), history, tools,
                maxTokens, null,
                // [thinking-disabled-passthrough] 非流式同样消费 options.thinkingConfig()
                //   （此前写死 null ⇒ disabled 被静默升级成 adaptive）
                resolveEffortForThinking(null,
                    options != null ? options.thinkingConfig() : null),
                outputFormat, skipCacheWrite,
                options != null ? options.enablePromptCaching() : null,
                StructuredOutputsSupport.isFirstPartyAnthropicBaseUrl(config.baseUrl()), config,
                isClaudeOAuthToken(config.apiKey()));
            if (temperature != null && params.thinking().isEmpty()) {
                // [P2-16] thinking disabled 时写 temperature（CC claude.ts:1693-1694）
                // [thinking-adaptive 2026-10-10] 判据显式化：请求带 thinking（现恒 adaptive）时不写
                //   temperature —— 对齐 CC（thinking 活跃时 API 要求 temperature=1，CC 仅在 disabled 时写）。
                params = params.toBuilder().temperature(temperature).build();
            }
            params = adjustParamsForNonStreaming(params);
            params = applyToolChoice(params, options);

            // [usage-gateway] withRawResponse 取 request_id 头（CC claude.ts:1832 withResponse →
            //   _request_id · req_xxx）· 与 chatWithRaw 同款：wire 与 create() 逐字节相同，仅多读响应头。
            HttpResponseFor<Message> raw = client.messages().withRawResponse().create(params);
            String requestId = raw.requestId().orElse(null);
            Message message = raw.parse();
            AssistantMessage msg = buildAssistantMessageFromMessage(message);
            if (log.isInfoEnabled()) {
                log.info("[AnthropicSdkProvider] chatWithOptionsMessage: model={} contentLen={} toolCalls={} querySource={}",
                    modelName, msg.content() == null ? 0 : msg.content().length(),
                    msg.toolCalls().size(),
                    options != null ? options.querySource() : null);
            }
            consumePostCompactionAtApiSuccess(history);
            // [A-13] per-LLM-call 非流式成功事件（chat 系列，带 usage 全字段）· CC claude.ts:2858
            emitApiTerminalEvent("tengu_api_success", nonStreamApiSuccessAttrs(modelName, history.size(),
                msg.usage(), msg.finishReason(), options != null ? options.querySource() : null, chatStartMs), agentContext);
            return new NonStreamOutcome(msg, message.id(), requestId,
                System.currentTimeMillis() - chatStartMs);
        } catch (Exception e) {
            log.error("AnthropicSdkProvider.chatWithOptionsMessage failed: {}", e.toString());
            emitApiTerminalEvent("tengu_api_error", apiErrorAttrs(modelName, history.size(), e,
                options != null ? options.querySource() : null, chatStartMs), agentContext);
            throw new RuntimeException("Anthropic chatWithOptionsMessage failed: " + e.getMessage(), e);
        }
    }

    /**
     * [WF3-04 explainer] 带选项非流式 chat · 返回完整 AssistantMessage（含 tool_use 块）。
     *
     * <p>[usage-gateway] 本方法语义零变化（含 usage）：实际请求已抽到 {@link #createWithOptions}
     * —— 与 {@link #invoke} 共用同一次调用，避免为统计用量重复构造请求。
     */
    @Override
    public AssistantMessage chatWithOptionsMessage(ProviderConfig config, String modelName,
                                                   String systemPrompt, String userMessage,
                                                   LlmProvider.ChatRequestOptions options) {
        return createWithOptions(config, modelName, systemPrompt, userMessage, options).message();
    }

    /**
     * [usage-gateway] 非流式统一入口覆写 · 在接口默认实现（仅投影 chatWithOptionsMessage）之上补齐
     * 上游元数据（message id / request_id / thinking/reasoning），并在返回前把 usage 写入 sink
     * （复用 {@link LlmCallScope#recordSettled} 约定：有值 → UPSTREAM，零值/空 → UNKNOWN）。
     *
     * <p>WHY 覆写：默认实现丢弃 id/requestId（网关无 traceId 可归因），thinking 也为 null；
     * 而 Anthropic 响应同时携带三者，属既有能力，覆写零额外请求即可补齐。
     */
    @Override
    public LlmInvocationResult invoke(ProviderConfig config, String modelName, String systemPrompt,
                                      String userMessage, LlmProvider.ChatRequestOptions options,
                                      LlmCallScope scope) {
        NonStreamOutcome out = createWithOptions(config, modelName, systemPrompt, userMessage, options);
        AssistantMessage msg = out.message();
        // [usage-gateway] 返回前写 sink（非流式唯一用量出口；恒有 AgentUsage，无上报时 = EMPTY）
        LlmCallScope.recordSettled(scope, msg.usage());
        String thinking = msg.reasoning() == null || msg.reasoning().isEmpty() ? null : msg.reasoning();
        return new LlmInvocationResult(msg.content(), msg.finishReason(), msg.toolCalls(), msg.usage(),
            out.messageId(), thinking, out.requestId(), modelName, out.elapsedMs());
    }

    /** [Anthropic-SDK T-AN-01] anthropic-java 异常 → LlmApiException（P-1 类型化分类 · Kind.IMAGE 判定）·
     *  镜像 OpenAiSdkProvider.translateSdkError（T-OA-07，OpenAiSdkProvider.java:977-998）。
     *
     * <p><b>WHY（P-1 · CC claude.ts:2501 / withRetry.ts:519-528 / :814-822）</b>：CC 侧 SDK 错误恒为
     * {@code APIError} 且携带 headers——重试链从 {@code error.headers['retry-after']}
     * （withRetry.ts:519-528 getRetryAfter）与 {@code error.headers.get('anthropic-ratelimit-unified-reset')}
     * （withRetry.ts:814-822 getRateLimitResetDelayMs）读取退避载荷，错误消息面也读 headers
     * （errors.ts:489-490）。Java 旧实现把 raw {@link AnthropicServiceException} 交 onError / 用
     * emptyMap 构造 LlmApiException，headers 全丢 → Path3 {@code instanceof LlmApiException} 类型闸
     * （LlmAgentLoop:3923/3988/6473 域）失守 → Anthropic 流式路径 429/529 整链不可重试。本方法
     * 翻译后 headers（retry-after / unified-reset）保留可达。
     *
     * <p>分类语义与 OpenAI 镜像一致：{@link LlmApiException#isImageErrorBody} 命中 →
     * {@link LlmApiException#imageError}（Kind.IMAGE，LlmAgentLoop.isImageError:6204 类型化优先）；
     * {@link RuntimeException} 透传（CancellationException / HttpTimeoutException 等流式判定
     * 依赖的类型不变）；其余包装 RuntimeException。
     *
     * @param e SDK 异常（含 {@link AnthropicServiceException} 子类 RateLimitException/InternalServerException）
     * @return 翻译后 RuntimeException（LlmApiException 保留 status/headers/body）
     */
    static RuntimeException translateSdkError(Throwable e) {
        if (e instanceof AnthropicServiceException se) {
            int status = se.statusCode();
            Map<String, List<String>> headers = new LinkedHashMap<>();
            try {
                for (String name : se.headers().names()) {
                    headers.put(name, se.headers().values(name));
                }
            } catch (Exception ignore) {
                // header 转换失败不阻断错误上浮
            }
            String body = se.body() == null ? "" : String.valueOf(se.body());
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider translateSdkError: status={} headers={} body={} · CC APIError headers 保留",
                    status, headers, body);
            }
            return LlmApiException.isImageErrorBody(body)
                ? LlmApiException.imageError(status, headers, body)
                : new LlmApiException(status, headers, body);
        }
        if (e instanceof RuntimeException re) {
            return re;
        }
        return new RuntimeException(e);
    }

    // ════════════════════════════════════════════════════════════════════
    // A-13 · per-LLM-call API terminal 遥测（对齐 CC services/api/logging.ts）
    // ════════════════════════════════════════════════════════════════════

    /**
     * [A-13] per-LLM-call API terminal 遥测事件发射 · 对齐 CC logging.ts:294/:461
     * {@code consumeInvokingRequestId()}（error/success 两个 terminal API event 发射点）。
     *
     * <p><b>粒度（A-13 · R-3 边界事件删除后唯一保留）</b>：CC {@code services/api/logging.ts} 仅
     * per-LLM-call 事件（{@code tengu_api_query/error/success}，:196/:304/:463），无子代理边界事件；
     * 原子代理边界发射同名 {@code tengu_api_success/error} 已按 R-3 删除（对齐 CC，不再双轨）。
     * 本方法在 <b>infra/llm 层每次 LLM API 调用</b>终端发射（流式成功/失败、非流式回退 send、
     * chat 系列），对齐 CC claude.ts:2858 {@code logAPISuccessAndDuration} / :2720/:2776 {@code logAPIError}。
     *
     * <p><b>稀疏边消费</b>：CC logging.ts:294/:461 在每个 terminal 事件调
     * {@code consumeInvokingRequestId()}，edge 非 null 时 spread invokingRequestId/invocationKind
     * （:320-327/:493-500）。Java 经 {@link AgentContext#attachInvokingRequestEdge} 同语义——
     * 每次 invocation 的首个 per-LLM-call terminal 事件携带 spawn/resume 边界，之后事件 edge=null
     * （稀疏边，agentContext.ts:159-161）。
     *
     * <p>telemetry 未注入（null）→ 静默跳过 + debug 日志（测试/未接线零行为变化）。
     *
     * <p><b>[A#3 tuc-invoking-req] 稀疏边上下文改为显式传参</b>：本方法跑在
     * {@code STREAM_EXECUTOR} 虚拟线程（{@code LlmAgentLoop:6604}），{@code 已删的 ambient 归因 ThreadLocal}
     * 是 plain ThreadLocal、不在回放白名单 ⇒ 旧实现 {@code attachInvokingRequestEdge(attrs)}
     * （读 ThreadLocal）恒得 null ⇒ {@code invokingRequestId} 生产恒空。现由调用方把
     * {@code agentContext} 显式带到本方法，经
     * {@link AgentContext#attachInvokingRequestEdge(Map, AgentContext)} 消费。
     *
     * @param eventName    事件名（tengu_api_success / tengu_api_error）
     * @param attrs        事件属性（调用方构建；本方法经 attachInvokingRequestEdge 写入
     *                     invokingRequestId/invocationKind 后发射）
     * @param agentContext 显式 agent 归因上下文（null = 主线程 → 事件不带该属性，
     *                     等价 CC {@code context?.invokingRequestId} undefined）
     */
    private void emitApiTerminalEvent(String eventName, Map<String, Object> attrs,
                                      AgentContext agentContext) {
        AgentContext.InvokingRequestEdge edge = AgentContext.attachInvokingRequestEdge(attrs, agentContext);
        Telemetry t = this.telemetry;
        if (t == null) {
            if (log.isDebugEnabled()) {
                log.debug("[AnthropicSdkProvider] per-LLM-call API 事件跳过（telemetry 未注入）: event={} edge={} "
                        + "· CC logging.ts:294/:461", eventName, edge != null);
            }
            return;
        }
        t.recordEvent(eventName, attrs);
        // [A-13 R-3] OTel 事件名对齐 CC：analytics 用 tengu_api_*（logging.ts:463/:304），
        //   OTel 通道用 api_request/api_error（logging.ts:718/:368）+ snake_case attrs。
        //   CC 双通道分离（logEvent 1P/Statsig vs logOTelEvent OTLP），Java 双发射分名对齐。
        t.logOTelEvent(otelEventName(eventName), otelAttrs(eventName, attrs));
        if (log.isDebugEnabled()) {
            log.debug("[AnthropicSdkProvider] per-LLM-call API 事件已发射: analytics={} otel={} model={} invokingRequestId={} invocationKind={} "
                    + "· CC logging.ts:320-327/:493-500 spread + :368/:718 OTel", eventName, otelEventName(eventName),
                attrs.get("model"),
                edge != null ? edge.invokingRequestId() : null,
                edge != null ? edge.invocationKind() : null);
        }
    }

    /**
     * [A-13 R-3] analytics 事件名 → CC OTel 事件名映射（logging.ts:718 api_request / :368 api_error）。
     * tengu_api_success → api_request；其余（tengu_api_error）→ api_error。
     */
    private static String otelEventName(String analyticsEventName) {
        return "tengu_api_success".equals(analyticsEventName) ? "api_request" : "api_error";
    }

    /**
     * [A-13 R-3] analytics camelCase attrs → CC OTel snake_case attrs（String 值，对齐 logging.ts:718-726/:368-374）。
     * success：model/input_tokens/output_tokens/cache_read_tokens/cache_creation_tokens/duration_ms；
     * error：model/error/status_code/duration_ms/attempt。cost_usd/speed 需额外计算（fastMode）→ 受控省略（concerns 披露）。
     */
    private static Map<String, Object> otelAttrs(String eventName, Map<String, Object> attrs) {
        Map<String, Object> otel = new LinkedHashMap<>();
        Object model = attrs.get("model");
        if (model != null) {
            otel.put("model", model);
        }
        long durationMs = attrs.get("durationMs") instanceof Number n ? n.longValue() : 0L;
        otel.put("duration_ms", String.valueOf(durationMs));
        if ("tengu_api_success".equals(eventName)) {
            otel.put("input_tokens", String.valueOf(attrs.getOrDefault("inputTokens", 0L)));
            otel.put("output_tokens", String.valueOf(attrs.getOrDefault("outputTokens", 0L)));
            otel.put("cache_read_tokens", String.valueOf(attrs.getOrDefault("cachedInputTokens", 0L)));
            otel.put("cache_creation_tokens", String.valueOf(attrs.getOrDefault("uncachedInputTokens", 0L)));
        } else {
            Object err = attrs.get("error");
            if (err != null) {
                otel.put("error", err);
            }
            Object status = attrs.get("status");
            if (status != null) {
                otel.put("status_code", String.valueOf(status));
            }
            Object attempt = attrs.get("attempt");
            if (attempt != null) {
                otel.put("attempt", String.valueOf(attempt));
            }
        }
        return otel;
    }

    /**
     * [A-13] 流式成功事件属性 · 对齐 CC logging.ts:463-576 {@code tengu_api_success} 核心字段
     * （model/messageCount/input/output/cached/uncached tokens/durationMs/requestId/stop_reason/querySource/attempt）。
     * costUSD/gateway/betas/textContentLength 等需额外计算字段暂不发射（受控简化，concerns 披露）。
     */
    private Map<String, Object> apiSuccessAttrs(String model, int messageCount, StreamState state,
                                                String querySource, long startMs) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", model);
        attrs.put("provider", "anthropic");
        attrs.put("messageCount", messageCount);
        attrs.put("inputTokens", state != null ? state.inputTokens : 0L);
        attrs.put("outputTokens", state != null ? state.outputTokens : 0L);
        attrs.put("cachedInputTokens", state != null ? state.cacheReadInputTokens : 0L);
        attrs.put("uncachedInputTokens", state != null ? state.cacheCreationInputTokens : 0L);
        attrs.put("durationMs", System.currentTimeMillis() - startMs);
        attrs.put("requestId", state != null ? state.requestId : null);
        attrs.put("stop_reason", state != null ? state.finishReason : null);
        attrs.put("querySource", querySource);
        attrs.put("attempt", 1);
        return attrs;
    }

    /**
     * [A-13] 非流式成功事件属性（chat 系列 / 非流式回退 send）· 对齐 CC logging.ts:463-576 核心字段；
     * usage 可 null（chatWithRaw/chatWithOptions 不解析 usage → token 字段 0，CC 缺省 0 等价）。
     */
    private Map<String, Object> nonStreamApiSuccessAttrs(String model, int messageCount, AgentUsage usage,
                                                         String finishReason, String querySource, long startMs) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", model);
        attrs.put("provider", "anthropic");
        attrs.put("messageCount", messageCount);
        attrs.put("inputTokens", usage != null ? usage.inputTokens() : 0L);
        attrs.put("outputTokens", usage != null ? usage.outputTokens() : 0L);
        attrs.put("cachedInputTokens", usage != null && usage.cacheReadInputTokens() != null
            ? usage.cacheReadInputTokens() : 0L);
        attrs.put("uncachedInputTokens", usage != null && usage.cacheCreationInputTokens() != null
            ? usage.cacheCreationInputTokens() : 0L);
        attrs.put("durationMs", System.currentTimeMillis() - startMs);
        attrs.put("stop_reason", finishReason);
        attrs.put("querySource", querySource);
        attrs.put("attempt", 1);
        return attrs;
    }

    /**
     * [A-13] API 错误事件属性 · 对齐 CC logging.ts:304-365 {@code tengu_api_error} 核心字段
     * （model/messageCount/durationMs/querySource/attempt + error/status）。
     * status 仅 LlmApiException 可提取（CC {@code String(error.status)} 缺省 undefined）。
     */
    private Map<String, Object> apiErrorAttrs(String model, int messageCount, Throwable error,
                                              String querySource, long startMs) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", model);
        attrs.put("provider", "anthropic");
        attrs.put("messageCount", messageCount);
        attrs.put("durationMs", System.currentTimeMillis() - startMs);
        attrs.put("querySource", querySource);
        attrs.put("attempt", 1);
        attrs.put("error", error != null && error.getMessage() != null
            ? error.getMessage() : (error != null ? error.toString() : "unknown"));
        if (error instanceof LlmApiException lae) {
            attrs.put("status", lae.status());
        }
        return attrs;
    }

    /** [WF3-04 explainer] tool_choice 投影 · CC {type:'tool', name} → Anthropic ToolChoice.ofTool。 */
    private static MessageCreateParams applyToolChoice(
            MessageCreateParams params, LlmProvider.ChatRequestOptions options) {
        LlmProvider.ChatRequestOptions.ToolChoice tc = options != null ? options.toolChoice() : null;
        if (tc == null || tc.name() == null || tc.name().isBlank()) {
            return params;
        }
        return params.toBuilder()
            .toolChoice(ToolChoice.ofTool(ToolChoiceTool.builder().name(tc.name()).build()))
            .build();
    }

    // ════════════════════════════════════════════════════════════════════
    // buildMessageParams · 迁移自 AnthropicProvider.buildRequestBody
    // ════════════════════════════════════════════════════════════════════

    /**
     * 构造 MessageCreateParams · 迁移自旧 {@code AnthropicProvider.buildRequestBody}（12 重载，旧类已删除）。
     *
     * <p>字段映射：
     * <ul>
     *   <li>model / max_tokens / temperature → SDK 一等字段</li>
     *   <li>system → {@code systemOfTextBlockParams}（cache_control 由 SystemPromptBlocksBuilder 门控）</li>
     *   <li>messages → SDK MessageParam 数组（tool_result / tool_use / 多模态 content blocks）</li>
     *   <li>tools → OpenAI {type:function,...} → SDK ToolUnion</li>
     *   <li>output_config：task_budget / effort / format → OutputConfig + putAdditionalProperty</li>
     *   <li>anthropic-beta header（task-budgets / effort / structured-outputs / prompt-caching-scope，
     *       firstParty gate 追加）→ putAdditionalHeader</li>
     *   <li>messages 通道 exactly-one cache_control marker（skipCacheWrite → 倒数第二，否则最后）</li>
     * </ul>
     * @param skipCacheWrite fork/side-query 不写 API 缓存（可 null = 未显式设置 → marker 落最后一条）
     */

    /**
     * [⊕C-1] chat 域 String 文本 → 单 block ORG 包装（原 String buildMessageParams
     * :1028-1029 逻辑字节等价迁移）：null / blank → null blocks（= 无 system 字段），
     * 否则 {@link CacheScope#ORG} 单 block。chatWithRaw / chatWithOptions 唯一使用点。
     */
    private static List<SystemPromptBlock> toSingleOrgBlock(String sp) {
        return (sp != null && !sp.isBlank())
            ? List.of(new SystemPromptBlock(sp, CacheScope.ORG))
            : null;
    }
    /**
     * 全参构建 · blocks 变体（IMP-SP-06 发送边界契约 · ⊕C-1 后为唯一入口：
     * String systemPrompt 变体已删除，调用方以 null/isBlank → null blocks 表达"无 system 字段"）。
     *
     * <p><b>[COMPACT-40] context_management（context_management 请求参数）登记</b>：
     * SDK 支持传输（anthropic-java MessageCreateParams 无 typed context_management 字段，但外层
     * Builder {@code putAdditionalProperty(String, JsonValue)} 可序列化进请求 JSON，与
     * output_config.task_budget / cache_edits 同机制），但 Java {@code AnthropicSdkProvider}
     * ⚠️ [thinking-adaptive 2026-10-10 更新] 请求侧已**恒发** thinking:{type:"adaptive"}（buildMessageParams
     * 现含 .thinking 调用）—— 本条「恒不发送 thinking（buildMessageParams 无 .thinking() 调用）」字面
     * **作废**；下文「未来 Java 启用 thinking 时的对齐接线点」仍未实施（context_management 注入属另一轴：
     * 判据是「历史含 thinking block」的 hasThinking，与请求参 thinking 不同轴）。
     * <p>① <b>REQUEST BODY 零行为差异（成立）</b>：CC {@code getAPIContextManagement}
     * （apiMicrocompact.ts:64-153）非 ant 路径唯一策略 clear_thinking_20251015 需
     * {@code hasThinking && !isRedactThinkingActive}（apiMicrocompact.ts:82-84）恒不触发，且
     * 非 ant 提前 return（apiMicrocompact.ts:90）→ contextManagement 恒 undefined → body 注入
     * 门控（claude.ts:1718-1721 {@code contextManagement && useBetas &&
     * betasParams.includes(CONTEXT_MANAGEMENT_BETA_HEADER)}）恒不注入 → 与 CC 非 ant
     * thinking-disabled 基线在 context_management body 上零行为差异。
     * <p>② <b>anthropic-beta header 属明确登记偏离（非零差异）</b>：CC header 门控
     * （utils/betas.ts:300-311）为 {@code shouldIncludeFirstPartyOnlyBetas() &&
     * (antOptedIntoToolClearing || modelSupportsContextManagement(model))}，<b>与 hasThinking 无关</b>；
     * {@code modelSupportsContextManagement}（utils/betas.ts:125-137）对 firstParty 返回
     * {@code !canonical.includes('claude-3-')} → firstParty 非 claude-3 模型（claude-4+）即使
     * thinking disabled 也推送 CONTEXT_MANAGEMENT_BETA_HEADER。Java 不推（3P 安全：忠实推送会
     * 改变真实 firstParty 请求 anthropic-beta 头 → 代理 400 风险）。
     * <p>「未来 Java 启用 thinking 时的对齐接线点」：届时镜像非 ant 分支构建
     * {@code buildContextManagementConfig(hasThinking, isRedactThinkingActive, clearAllThinking)}
     * 返回 {@code JsonValue} 或 null，经 {@code putAdditionalProperty("context_management", ...)}
     * 注入，并以 CONTEXT_MANAGEMENT_BETA_HEADER（'context-management-2025-06-27'，
     * constants/betas.ts:7）门控。本批次不实施注入（Java hasThinking 恒 false →
     * buildContextManagementConfig 恒返回 null → 死代码），不改请求构造代码。
     */
    public static MessageCreateParams buildMessageParams(String modelName,
                                                         List<SystemPromptBlock> systemPromptBlocks,
                                                         List<ChatMessageDto> history,
                                                         ArrayNode tools,
                                                         Integer maxOutputTokensOverride,
                                                         TaskBudgetParam taskBudget,
                                                         String effortValue,
                                                         LlmProvider.ChatRequestOptions.OutputFormat outputFormat,
                                                         Boolean skipCacheWrite) {
        return buildMessageParams(modelName, systemPromptBlocks, history, tools, maxOutputTokensOverride,
            taskBudget, effortValue, outputFormat, skipCacheWrite, null);
    }

    /**
     * [W9-01 OPD-TS-29] 10 参 blocks 变体 · 额外承载 enablePromptCaching（CC claude.ts:1374-1375
     * 覆盖模型级 caching gate 语义，与字符串变体一致）。便捷重载 → 委托 11 参变体（firstParty=false，
     * 3P 默认：strict gate 关闭、beta 无 tool-search / prompt-caching-scope 追加，与旧行为一致）。
     * 注：[⊕C-1] String systemPrompt 变体已删除（master G4 的 String 重载不保留——语义由
     * toSingleOrgBlock + blocks 变体覆盖），发送契约数组态唯一。
     */
    public static MessageCreateParams buildMessageParams(String modelName,
                                                         List<SystemPromptBlock> systemPromptBlocks,
                                                         List<ChatMessageDto> history,
                                                         ArrayNode tools,
                                                         Integer maxOutputTokensOverride,
                                                         TaskBudgetParam taskBudget,
                                                         String effortValue,
                                                         LlmProvider.ChatRequestOptions.OutputFormat outputFormat,
                                                         Boolean skipCacheWrite,
                                                         Boolean enablePromptCaching) {
        return buildMessageParams(modelName, systemPromptBlocks, history, tools, maxOutputTokensOverride,
            taskBudget, effortValue, outputFormat, skipCacheWrite, enablePromptCaching, false);
    }

    /**
     * [G4+IMP-SP2-07 融合] 11 参 blocks 变体 · 额外承载 firstParty 判定（CC api.ts:185-192
     * 模型层门控）。enablePromptCaching 可 null（= 模型级 caching gate）。便捷重载 → 委托
     * 12 参核心（config=null → GlobalCacheScope gate false → beta 无 prompt-caching-scope push）。
     */
    public static MessageCreateParams buildMessageParams(String modelName,
                                                         List<SystemPromptBlock> systemPromptBlocks,
                                                         List<ChatMessageDto> history,
                                                         ArrayNode tools,
                                                         Integer maxOutputTokensOverride,
                                                         TaskBudgetParam taskBudget,
                                                         String effortValue,
                                                         LlmProvider.ChatRequestOptions.OutputFormat outputFormat,
                                                         Boolean skipCacheWrite,
                                                         Boolean enablePromptCaching,
                                                         boolean firstParty) {
        return buildMessageParams(modelName, systemPromptBlocks, history, tools, maxOutputTokensOverride,
            taskBudget, effortValue, outputFormat, skipCacheWrite, enablePromptCaching, firstParty, null);
    }

    /**
     * 全参构建 · blocks 变体 + enablePromptCaching + firstParty 判定 + ProviderConfig config
     * （IMP-SP-06 发送边界契约 + W9-01 缓存 gate + G4 strict gate + IMP-SP2-07 global-cache beta）。
     * firstParty = {@link StructuredOutputsSupport#isFirstPartyAnthropicBaseUrl} 结果（strict gate +
     * tool-search header 语义）；config = 运行时配置（GlobalCacheScope 判定 → prompt-caching-scope
     * header；可 null → gate false 零变化）。
     */
    public static MessageCreateParams buildMessageParams(String modelName,
                                                         List<SystemPromptBlock> systemPromptBlocks,
                                                         List<ChatMessageDto> history,
                                                         ArrayNode tools,
                                                         Integer maxOutputTokensOverride,
                                                         TaskBudgetParam taskBudget,
                                                         String effortValue,
                                                         LlmProvider.ChatRequestOptions.OutputFormat outputFormat,
                                                         Boolean skipCacheWrite,
                                                         Boolean enablePromptCaching,
                                                         boolean firstParty,
                                                         ProviderConfig config) {
        // 既有 public 签名保持不变（三条链 + 全仓测试沿用 12 参重载）· 非 OAuth 恒 false。
        return buildMessageParams(modelName, systemPromptBlocks, history, tools, maxOutputTokensOverride,
            taskBudget, effortValue, outputFormat, skipCacheWrite, enablePromptCaching, firstParty, config,
            false);
    }

    /**
     * [claude-subscription-oauth] 全参 + Claude Code 身份段判定 · 最终重载。
     *
     * <p>{@code claudeCodeIdentity=true}（= 订阅 OAuth 令牌）时 system 变<b>两段</b>：
     * 首段固定身份句 {@link #CLAUDE_CODE_IDENTITY_SYSTEM}（<b>不带</b> cache_control），
     * 第二段起是原有 blocks（cache_control 语义逐字不变）；原有 blocks 为空时仍发
     * <b>只有身份段</b>的 system（不可省略，订阅端点依赖该身份段）。
     * 非 OAuth 完全走原逻辑（含 {@code null blocks → 无 system 字段}）。
     */
    public static MessageCreateParams buildMessageParams(String modelName,
                                                         List<SystemPromptBlock> systemPromptBlocks,
                                                         List<ChatMessageDto> history,
                                                         ArrayNode tools,
                                                         Integer maxOutputTokensOverride,
                                                         TaskBudgetParam taskBudget,
                                                         String effortValue,
                                                         LlmProvider.ChatRequestOptions.OutputFormat outputFormat,
                                                         Boolean skipCacheWrite,
                                                         Boolean enablePromptCaching,
                                                         boolean firstParty,
                                                         ProviderConfig config,
                                                         boolean claudeCodeIdentity) {
        // [批 3c] 会话键解析（单点判据，与 header 注入链同源）——本次请求构造全程复用这一份，
        //   绝不读环境态会话槽（裸 MDC 会话槽已随批 3c 删除）。可能为 null（history 无会话
        //   标识）→ MicroCompactor 侧走一次性 WARN 兜底，不在此处发明。
        String sessionId = SessionIdResolver.fromHistory(history);

        // [OD-01 provider 接线] 请求构造前 consume 一次待下发 cache_edits 块 · 对齐 CC claude.ts:1528-1535
        //   （"Consume pending cache edits ONCE before paramsFromContext is defined"——CC 在 params 构造
        //   前 consume，避免 paramsFromContext 多轮调用（logging/retries）重复取走）。
        //   门控 = CC cachedMCEnabled（claude.ts:1198-1200：feature('CACHED_MICROCOMPACT') &&
        //   isCachedMicrocompactEnabled() && isModelSupportedForCacheEditing(options.model)）。
        //   取走即清空对齐 CC consume 语义；实际注入（insert + pin + pinned 重插）在 msgs 构造后、
        //   b.messages 前执行（injectCacheEditsBlocks，见下）。
        boolean cachedMcEnabled = MicroCompactor.cachedMicrocompactEnabledForModel(modelName);
        MicroCompactResult.CacheEditsBlock consumedCacheEdits =
            cachedMcEnabled ? MicroCompactor.consumePendingCacheEditsBlock(sessionId) : null;

        MessageCreateParams.Builder b = MessageCreateParams.builder()
            .model(modelName == null ? "" : modelName)
            .maxTokens(maxOutputTokensOverride != null
                ? maxOutputTokensOverride
                // [G-18] 请求体默认与压缩链同源：DB 优先（models.max_tokens）→ CC 家族表回落
                : resolveMaxOutputTokensForModel(modelName))
            // [thinking-adaptive] 统一发 thinking:{type:"adaptive"}
            //   ——对齐 CC 2.1.328 源码（services/api/claude.ts：adaptive 分支只发
            //   `thinking = { type: 'adaptive' }`，不带 display）。本仓此前额外发
            //   display:"omitted"，来源是一次抓包解读，但 CC 源码里不存在该字段 ⇒ 已删。
            //   本仓此前「恒不发 → 用上游默认」：第三方 ant 端点（DeepSeek）对 deepseek-flash
            //   默认 thinking 开，长上下文下「想完不写正文」→ 空收尾（用户报「直接结束」）。
            //   直连实测 adaptive 被 DeepSeek 端点接受、令模型「适可而止地想」。
            .thinking(com.nexusai.infra.llm.EffortSupport.isThinkingOff(effortValue)
                // 「关闭思考」档（sessions.effort_level='off'）⇒ 显式 disabled，对齐 CC
                // max_thinking_tokens=0 → {type:"disabled"}。⚠️ 极少数模型拒绝 disabled
                // （CC 能力表有 rejects_disabled_thinking，本仓暂无该表）—— 若端点报错，
                // 回落到 adaptive 即可，不改存储值。
                ? ThinkingConfigParam.ofDisabled(
                    com.anthropic.models.messages.ThinkingConfigDisabled.builder().build())
                : ThinkingConfigParam.ofAdaptive(
                    ThinkingConfigAdaptive.builder().build()));

        // [C-31] output_config: task_budget + effort + format 共享单节点（CC claude.ts:1559-1565）
        OutputConfig.Builder ocb = null;
        if (taskBudget != null) {
            ocb = OutputConfig.builder().putAdditionalProperty("task_budget", JsonValue.from(
                taskBudgetRemainingNode(taskBudget)));
        }
        String resolvedEffort = EffortSupport.resolveAppliedEffort(modelName, effortValue);
        if (modelSupportsEffortLocal(modelName) && resolvedEffort != null) {
            if (ocb == null) ocb = OutputConfig.builder();
            ocb.effort(OutputConfig.Effort.of(resolvedEffort));
        }
        if (outputFormat != null) {
            if (ocb == null) ocb = OutputConfig.builder();
            var fmtBuilder = com.anthropic.models.messages.JsonOutputFormat.builder();
            // [FIX-FR] wire = output_config.format = {type, schema}（CC sideQuery.ts:190）
            fmtBuilder.type(JsonValue.from(outputFormat.type()));
            if (outputFormat.schema() != null) {
                var schemaBuilder = com.anthropic.models.messages.JsonOutputFormat.Schema.builder();
                outputFormat.schema().fields().forEachRemaining(en ->
                    schemaBuilder.putAdditionalProperty(en.getKey(), JsonValue.fromJsonNode(en.getValue())));
                fmtBuilder.schema(schemaBuilder.build());
            }
            ocb.format(fmtBuilder.build());
        }
        if (ocb != null) {
            b.outputConfig(ocb.build());
        }

        // [⊕C-2] system blocks → text block 数组 · 单一实现收敛（IMP-SP2-05）：
        // 构建语义统一走 SystemPromptBlocksBuilder.buildSystemPromptBlocks（对齐 CC claude.ts:3213-3237），
        // 与 prompt state snapshot（recordPromptState）同源——cache_control 门控（caching && scope != NULL）
        // 与 ttl/scope 取值仅存在于 builder 一处，发送侧仅做 ArrayNode → SDK TextBlockParam 机械转换
        // （toSdkSystemBlocks，漂移风险结构性消除，SP-01 §10-4 风险 4）。
        // [W9-01] enablePromptCaching 非空 → 覆盖模型级 gate（CC claude.ts:1374-1375）
        boolean caching = enablePromptCaching != null
            ? enablePromptCaching
            : PromptCaching.getPromptCachingEnabled(modelName);
        boolean hasSystemBlocks = systemPromptBlocks != null && !systemPromptBlocks.isEmpty();
        if (claudeCodeIdentity) {
            // [claude-subscription-oauth] CC 订阅态 system = [身份句] + 原 blocks。
            //   身份段**不带** cache_control（不是缓存断点，附上会改变 CC 的断点语义）；
            //   原 blocks 的 cache_control 由 SystemPromptBlocksBuilder 产出、逐字保留。
            //   原 blocks 为空 → 仍发只有身份段的 system（不能省）。
            List<TextBlockParam> identitySystem = new ArrayList<>(hasSystemBlocks ? 3 : 1);
            identitySystem.add(TextBlockParam.builder().text(CLAUDE_CODE_IDENTITY_SYSTEM).build());
            if (hasSystemBlocks) {
                identitySystem.addAll(toSdkSystemBlocks(
                    SystemPromptBlocksBuilder.buildSystemPromptBlocks(systemPromptBlocks, caching)));
            }
            b.systemOfTextBlockParams(identitySystem);
        } else if (hasSystemBlocks) {
            b.systemOfTextBlockParams(toSdkSystemBlocks(
                SystemPromptBlocksBuilder.buildSystemPromptBlocks(systemPromptBlocks, caching)));
        }

        // messages 数组（tool_result / tool_use / 多模态）
        List<MessageParam> msgs = buildSdkMessages(history);

        // [ODF-B3] messages 通道 exactly-one cache_control marker（CC claude.ts:3078-3091）
        if (!msgs.isEmpty()) {
            boolean cachingEnabled = caching;
            if (cachingEnabled) {
                int markerIndex = (skipCacheWrite != null && skipCacheWrite)
                    ? msgs.size() - 2
                    : msgs.size() - 1;
                if (markerIndex >= 0) {
                    MessageParam target = msgs.get(markerIndex);
                    msgs.set(markerIndex, applyCacheMarker(target));
                }
            }
        }
        // [cached-MC 注入] 重插已钉住 cache_edits + 插入新 cache_edits（解法 A：JsonValue._json
        // 反射构造 ContentBlockParam）· 对齐 CC addCacheBreakpoints（claude.ts:3112-3162）。
        // 位置必须在 cache_control marker 之后、b.messages 之前——CC 顺序 = 先 marker（:3090-3106）
        // 后 cache_edits（:3127-3162）；注入读已附 marker 的 MessageParam content 再重建，marker 保留。
        if (cachedMcEnabled) {
            injectCacheEditsBlocks(msgs, consumedCacheEdits, sessionId);
            // [cache_reference] marker 之前 user 消息的 tool_result 块附 cache_reference · 对齐 CC
            // claude.ts:3164-3208（"Must be done AFTER cache_edits insertion since that modifies
            // content arrays"）。门控双重：外层 cachedMcEnabled = CC useCachedMC（:3108 早期 return
            // 在 cache_edits 与 cache_reference 之前），内层 caching = CC enablePromptCaching（:3166）。
            if (caching) {
                addCacheReferenceToToolResults(msgs);
            }
        }

        // SDK 校验 messages 必填；空数组与旧 buildRequestBody 恒产出 messages 数组一致
        b.messages(msgs);

        // tools 转换（OpenAI → Anthropic）
        if (tools != null && !tools.isEmpty()) {
            List<ToolUnion> sdkTools = new ArrayList<>();
            // [G4] strict 模型层门控：flag && model != null && firstParty && 白名单
            //   （CC api.ts:185-192 模型层 · betas.ts:142-157，防 Bedrock/Vertex 400）。
            //   意图层（ToolRegistry）已把 flag && tool.strict() 写入 JSON strict 字段。
            boolean strictModelGate = StructuredOutputsSupport.shouldTransmitStrictAnthropic(modelName, firstParty);
            for (JsonNode tool : tools) {
                ToolUnion tu = toSdkTool(tool, strictModelGate);
                if (tu != null) sdkTools.add(tu);
            }
            if (!sdkTools.isEmpty()) {
                b.tools(sdkTools);
            }
        }

        // anthropic-beta header（task-budgets / effort / structured-outputs / tool-search / prompt-caching-scope，逗号分隔）
        java.util.ArrayList<String> betas = new java.util.ArrayList<>(4);
        // [claude-subscription-oauth] 订阅态两条 beta 必须在算进 params 的 anthropic-beta：
        //   SDK 的 PrepareRequest 先 putAllHeaders(clientOptions.headers()) 再
        //   replaceAllHeaders(params._headers()) ⇒ params 层同名头**整条替换**客户端层，
        //   只在 buildClient 里写 anthropic-beta 会在 effort/task-budget 模型上被顶掉。
        if (claudeCodeIdentity) {
            betas.add(CLAUDE_CODE_BETA);
            betas.add(OAUTH_BETA);
        }
        if (taskBudget != null) betas.add(TASK_BUDGETS_BETA_HEADER);
        if (modelSupportsEffortLocal(modelName)) betas.add(EFFORT_BETA_HEADER);
        if (outputFormat != null) betas.add(STRUCTURED_OUTPUTS_BETA_HEADER);
        // [H4] tool-search beta header · 对齐 CC claude.ts:1174-1177（useToolSearch →
        //   getToolSearchBetaHeader() → betas.push，「required for defer_loading to be accepted」）·
        //   Java 无 API-provider 抽象 → 1P header（betas.ts:13），3P（Vertex/Bedrock）N/A。
        //   判定：tools ArrayNode 含 defer_loading:true 或 ToolSearch 名。
        if (toolsContainToolSearch(tools)) {
            betas.add(ToolNameConstants.TOOL_SEARCH_BETA_HEADER_1P);
        }
        // [IMP-SP2-07 ✗-13] global-scope prompt caching 是 firstParty 专属（betas.ts:227-233 同 gate）·
        //   CC claude.ts:1217-1222：useGlobalCacheFeature && !betas.includes(PROMPT_CACHING_SCOPE_BETA_HEADER)
        //   → push（去重；3P / config null → gate false → 零变化）。FQN 引用 GlobalCacheScope 单实现，
        //   不重写 firstParty 判定（OPD-SP-27 / REQ-R4-1 验收 4）。
        boolean useGlobalCacheFeature =
            com.nexusai.application.agent.compact.fork.GlobalCacheScope.shouldUseGlobalCacheScope(config);
        if (useGlobalCacheFeature && !betas.contains(PROMPT_CACHING_SCOPE_BETA_HEADER)) {
            betas.add(PROMPT_CACHING_SCOPE_BETA_HEADER);
        }
        if (!betas.isEmpty()) {
            b.putAdditionalHeader("anthropic-beta", String.join(",", betas));
        }

        return b.build();
    }

    /** CC original: adjustParamsForNonStreaming (Open-ClaudeCode/src/services/api/claude.ts:3364-3392)。
     *  非流式硬 cap：max_tokens = min(max_tokens, MAX_NON_STREAMING_TOKENS)（无条件 Math.min，仅超限时生效）；
     *  仅当 thinking enabled 且 budget_tokens 存在（&gt;0）时 budget_tokens = min(budget, capped-1)
     *  （满足 API 约束 max_tokens &gt; thinking.budget_tokens，至少比 max_tokens 小 1）。
     *  thinking 类型不改；其余字段经 toBuilder() 全部保留（等价 CC {...params, max_tokens: capped} spread）。
     *  Java 非流式现不传 thinking，budget 钳制为潜伏分支（对齐 CC 完整语义，未来非流式带 thinking 时自动正确）。 */
    public static MessageCreateParams adjustParamsForNonStreaming(MessageCreateParams params) {
        long cappedMaxTokens = Math.min(params.maxTokens(), MAX_NON_STREAMING_TOKENS);
        MessageCreateParams.Builder b = params.toBuilder().maxTokens(cappedMaxTokens);
        // thinking budget 同步（capped-1）——仅 type==='enabled' 且 budget_tokens truthy 才钳制（CC :3370-3385）
        params.thinking().ifPresent(t -> {
            if (t.isEnabled()) {
                ThinkingConfigEnabled enabled = t.asEnabled();
                long budget = enabled.budgetTokens();
                if (budget > 0) {
                    // CC {...thinking, budget_tokens: X} spread 等价：toBuilder() 保留全部字段
                    // （budgetTokens/display/additionalProperties/type），仅改写 budget_tokens。
                    // 不用 builder() 重建（会丢失 additionalProperties 等其余字段）。
                    ThinkingConfigEnabled.Builder enb = enabled.toBuilder()
                        .budgetTokens(Math.min(budget, cappedMaxTokens - 1L));
                    b.thinking(enb.build());
                }
            }
        });
        return b.build();
    }

    /** task_budget → {type:'tokens', total, remaining?}（CC claude.ts:479-500）。 */
    private static Map<String, Object> taskBudgetRemainingNode(TaskBudgetParam taskBudget) {
        Map<String, Object> tb = new LinkedHashMap<>();
        tb.put("type", "tokens");
        tb.put("total", taskBudget.total());
        if (taskBudget.remaining() != null) {
            tb.put("remaining", taskBudget.remaining());
        }
        return tb;
    }

    /**
     * messages 通道 marker：字符串 content → 转数组单 text block + cache_control；数组 → 末 block 附 marker。
     *
     * <p>[DEC-RV-07 REWORK-1] 对齐 CC claude.ts:599-663 —— userMessageToMessageParam /
     * assistantMessageToMessageParam 对末 block 附 cache_control 的规则：<b>除 thinking /
     * redacted_thinking 外任意 block 类型均可附</b>（user 恒附；assistant 排除 thinking 系）。
     * 旧实现仅 text 块附 marker，导致末消息为 tool_result / tool_use / image / document 时
     * 整个 messages 通道丢失唯一 cache 断点（mycro 本地 attention KV 页立即释放，缓存失效）。
     */
    private static MessageParam applyCacheMarker(MessageParam target) {
        var content = target.content();
        if (content.isString()) {
            String s = content.asString();
            List<ContentBlockParam> blocks = new ArrayList<>();
            blocks.add(ContentBlockParam.ofText(TextBlockParam.builder()
                .text(s)
                .cacheControl(CacheControlEphemeral.builder().build())
                .build()));
            return MessageParam.builder().role(target.role()).contentOfBlockParams(blocks).build();
        } else if (content.isBlockParams()) {
            List<ContentBlockParam> blocks = new ArrayList<>(content.asBlockParams());
            if (!blocks.isEmpty()) {
                ContentBlockParam marked = withCacheControl(blocks.get(blocks.size() - 1));
                if (marked != null) {
                    blocks.set(blocks.size() - 1, marked);
                }
            }
            return MessageParam.builder().role(target.role()).contentOfBlockParams(blocks).build();
        }
        return target;
    }

    /**
     * 注入 cache_edits 块到 messages（pinned 重插 + 新块插入）· 对齐 CC {@code addCacheBreakpoints}
     * （Open-ClaudeCode/src/services/api/claude.ts:3112-3162）。
     *
     * <p>顺序严格对齐 CC：
     * <ol>
     *   <li>重插所有已钉住块（CC :3127-3140）——for pinned of pinnedEdits → 目标 user 消息
     *       {@code insertBlockAfterToolResults}；跨块去重（seenDeleteRefs，:3112-3125）</li>
     *   <li>插入新块（CC :3141-3157）——从后往前找最后 user 消息 → 插入 → pinCacheEdits
     *       （钉住<b>原始</b>块，非 deduped，CC claude.ts:3153）</li>
     * </ol>
     *
     * @param msgs      SDK MessageParam 列表（目标消息原地重建并 set 回，等效 CC 原地 mutate msg.content）
     * @param newBlock  新待下发块（可 null = 仅重插 pinned，对齐 CC newCacheEdits undefined）
     * @param sessionId 显式会话 ID（cached-MC 状态桶键；由 {@link #buildMessageParams} 同一次解析
     *                  下传，见 {@code SessionIdResolver.fromHistory(history)}；可 null →
     *                  MicroCompactor 侧一次性 WARN 兜底）
     */
    private static void injectCacheEditsBlocks(List<MessageParam> msgs,
                                               MicroCompactResult.CacheEditsBlock newBlock,
                                               String sessionId) {
        if (msgs == null || msgs.isEmpty()) {
            return;
        }
        // 跨块去重：同一 tool_use_id 不得被多个 cache_edits 块重复删除（CC claude.ts:3112-3125）
        Set<String> seenDeleteRefs = new HashSet<>();
        // ① 重插已钉住块（CC :3127-3140）
        for (MicroCompactResult.PinnedCacheEdits pinned : MicroCompactor.getPinnedCacheEdits(sessionId)) {
            int idx = pinned.userMessageIndex();
            if (idx < 0 || idx >= msgs.size()) {
                continue;
            }
            MessageParam msg = msgs.get(idx);
            if (msg.role() != MessageParam.Role.USER) {
                continue;
            }
            MicroCompactResult.CacheEditsBlock deduped = deduplicateEdits(pinned.block(), seenDeleteRefs);
            if (deduped.edits() != null && !deduped.edits().isEmpty()) {
                msgs.set(idx, injectBlockIntoUserMessage(msg, deduped));
            }
        }
        // ② 插入新块（CC :3141-3157）
        if (newBlock != null) {
            MicroCompactResult.CacheEditsBlock dedupedNew = deduplicateEdits(newBlock, seenDeleteRefs);
            if (dedupedNew.edits() != null && !dedupedNew.edits().isEmpty()) {
                for (int i = msgs.size() - 1; i >= 0; i--) {
                    MessageParam msg = msgs.get(i);
                    if (msg.role() == MessageParam.Role.USER) {
                        msgs.set(i, injectBlockIntoUserMessage(msg, dedupedNew));
                        // CC 钉住原始块（claude.ts:3153 pinCacheEdits(i, newCacheEdits)——非 deduped，
                        // 下一请求重插时再行去重）
                        MicroCompactor.pinCacheEdits(i, newBlock, sessionId);
                        log.info("AnthropicSdkProvider: 已注入 cache_edits 块（{} 个删除）到 messages[{}]"
                                + " · CC claude.ts:3141-3157",
                            dedupedNew.edits().size(), i);
                        return;
                    }
                }
            }
        }
    }

    /**
     * 给 cache_control marker <b>之前</b> user 消息的 tool_result 块附加 cache_reference · 对齐 CC
     * {@code addCacheBreakpoints} 末尾段（Open-ClaudeCode/src/services/api/claude.ts:3164-3208）
     * —— "Add cache_reference to tool_result blocks that are within the cached prefix. Must be
     * done AFTER cache_edits insertion since that modifies content arrays."
     *
     * <p>逐行对齐 CC 语义：
     * <ol>
     *   <li>找最后一个含 cache_control marker 的消息下标 {@code lastCCMsg}（CC :3168-3178，
     *       Java 读 content block 的 {@code cacheControl()}）</li>
     *   <li>对 {@code lastCCMsg} <b>严格之前</b>（i &lt; lastCCMsg）的 user 消息（CC :3190
     *       {@code msg.role !== 'user' || !Array.isArray(msg.content)} → continue）：content 里每个
     *       type==tool_result 块重建并附 {@code cache_reference: block.tool_use_id}
     *       （CC :3201-3203 {@code Object.assign({}, block, {cache_reference: block.tool_use_id})}）</li>
     * </ol>
     *
     * <p><b>strict before 的 WHY</b>（CC :3180-3186 注释）：API 要求 cache_reference 出现在最后一个
     * cache_control "before or on"；CC 用严格 before 避免 cache_edits splice 移位块序的边界问题。
     *
     * <p><b>重建替换的 WHY</b>（CC :3184-3186 注释 "Create new objects instead of mutating in-place
     * to avoid contaminating blocks reused by secondary queries that use models without cache_editing
     * support"）：Java {@link MessageParam}/{@link ToolResultBlockParam} 不可变 → 经
     * {@code toBuilder().putAdditionalProperty("cache_reference", ...)} 重建并 set 回（等效 CC 新建对象），
     * 避免污染被复用块。
     *
     * @param msgs cache_edits 注入后的最终 SDK MessageParam 数组（含 marker；本方法原地重建并 set 回）
     */
    private static void addCacheReferenceToToolResults(List<MessageParam> msgs) {
        if (msgs == null || msgs.isEmpty()) {
            return;
        }
        // CC :3168-3178 —— 找最后一个含 cache_control marker 的消息下标
        int lastCCMsg = -1;
        for (int i = 0; i < msgs.size(); i++) {
            MessageParam msg = msgs.get(i);
            if (msg == null || !msg.content().isBlockParams()) {
                continue;
            }
            for (ContentBlockParam block : msg.content().asBlockParams()) {
                // 反射构造的 cache_edits 块访问器会抛（见 isCacheEditsBlock）→ 先跳过再读 cacheControl()
                if (block == null || isCacheEditsBlock(block)) {
                    continue;
                }
                if (block.cacheControl() != null && block.cacheControl().isPresent()) {
                    lastCCMsg = i;
                }
            }
        }
        if (lastCCMsg < 0) {
            return;
        }
        // CC :3187-3206 —— 严格 before（i < lastCCMsg）user 消息 tool_result 块附 cache_reference
        for (int i = 0; i < lastCCMsg; i++) {
            MessageParam msg = msgs.get(i);
            if (msg == null || msg.role() != MessageParam.Role.USER || !msg.content().isBlockParams()) {
                continue;
            }
            List<ContentBlockParam> content = msg.content().asBlockParams();
            List<ContentBlockParam> rebuilt = null;
            for (int j = 0; j < content.size(); j++) {
                ContentBlockParam block = content.get(j);
                if (block == null || isCacheEditsBlock(block) || !block.isToolResult()) {
                    continue;
                }
                ToolResultBlockParam tr = block.asToolResult();
                if (rebuilt == null) {
                    rebuilt = new ArrayList<>(content);
                }
                // CC :3201-3203 Object.assign({}, block, {cache_reference: block.tool_use_id})
                rebuilt.set(j, ContentBlockParam.ofToolResult(tr.toBuilder()
                    .putAdditionalProperty("cache_reference", JsonValue.from(tr.toolUseId()))
                    .build()));
            }
            if (rebuilt != null) {
                msgs.set(i, MessageParam.builder().role(msg.role()).contentOfBlockParams(rebuilt).build());
                if (log.isDebugEnabled()) {
                    log.debug("AnthropicSdkProvider: 已为 messages[{}] 的 tool_result 块附加 cache_reference"
                            + " · CC claude.ts:3187-3206", i);
                }
            }
        }
    }

    /**
     * 反射构造的 cache_edits 块安全识别 · 仅读 {@code _json()}（普通字段访问器，不触发 Visitor）——
     * 对未知块（如 cache_edits）调用任何类型访问器（cacheControl()/isToolResult() 等）会抛
     * {@code AnthropicInvalidDataException: Unknown ContentBlockParam}（ContentBlockParam.kt:945
     * Visitor.unknown，反射构造仅设 _json 字段）。镜像 {@link #buildCacheEditsContentBlock} 形状
     * {@code {type:'cache_edits', edits:[...]}}（cachedMicrocompact.ts:9-12）+ 测试先例
     * isCacheEditsBlock（AnthropicSdkProviderCacheEditsInjectionTest）。
     *
     * @param block 待判别 content block（可 null）
     * @return true = 反射构造的 cache_edits 块（遍历/重建时必须跳过，不能调用类型访问器）
     */
    private static boolean isCacheEditsBlock(ContentBlockParam block) {
        if (block == null || !block._json().isPresent()) {
            return false;
        }
        try {
            JsonValue json = block._json().get();
            JsonNode node = json.convert(JsonNode.class);
            return node != null && node.isObject() && "cache_edits".equals(node.path("type").asText());
        } catch (RuntimeException e) {
            // _json 读取/转换异常（防御，不阻断遍历）→ 视为非 cache_edits，走常规访问器（失败由访问器暴露）
            return false;
        }
    }

    /**
     * 跨块去重 cache_edits · 对齐 CC {@code deduplicateEdits(block)}（claude.ts:3116-3125）：
     * 已删除过的 cache_reference（Java tool_use_id）过滤，其余登记进 seenDeleteRefs 防后续块重复。
     *
     * @param block          源块（不修改，返回新块）
     * @param seenDeleteRefs 跨块去重登记表（调用方持有，pinned 与 new 共享）
     * @return 过滤后的新块（edits 可能为空——空则调用方跳过插入）
     */
    private static MicroCompactResult.CacheEditsBlock deduplicateEdits(
        MicroCompactResult.CacheEditsBlock block, Set<String> seenDeleteRefs) {
        List<MicroCompactResult.CacheEditsBlock.CacheEdit> unique = new ArrayList<>();
        for (MicroCompactResult.CacheEditsBlock.CacheEdit edit : block.edits()) {
            if (seenDeleteRefs.contains(edit.toolUseId())) {
                continue;
            }
            seenDeleteRefs.add(edit.toolUseId());
            unique.add(edit);
        }
        return new MicroCompactResult.CacheEditsBlock(block.type(), unique);
    }

    /**
     * 单条 user 消息插入 cache_edits 块 · 对齐 CC claude.ts:3147-3150（String content → 单 text
     * block 数组）+ {@code insertBlockAfterToolResults}（contentArray.ts:21-51）。以新 content 重建
     * MessageParam 返回（SDK MessageParam 不可变 → 重建替换，等效 CC 原地 mutate msg.content）。
     */
    private static MessageParam injectBlockIntoUserMessage(MessageParam msg,
                                                           MicroCompactResult.CacheEditsBlock block) {
        List<ContentBlockParam> content;
        if (msg.content().isBlockParams()) {
            content = new ArrayList<>(msg.content().asBlockParams());
        } else if (msg.content().isString()) {
            content = new ArrayList<>();
            content.add(ContentBlockParam.ofText(TextBlockParam.builder()
                .text(msg.content().asString()).build()));
        } else {
            return msg;
        }
        insertAfterToolResults(content, buildCacheEditsContentBlock(block));
        return MessageParam.builder().role(msg.role()).contentOfBlockParams(content).build();
    }

    /**
     * 在 content 数组最后一个 tool_result 块后插入 block · 对齐 CC
     * {@code insertBlockAfterToolResults}（Open-ClaudeCode/src/utils/contentArray.ts:21-51）：
     * <ul>
     *   <li>有 tool_result → 最后一个 tool_result 后插入；若插入后成为末元素 → 追加
     *       {@code {type:'text', text:'.'}} 延续块（部分 API 不允许 prompt 以非 text 内容结尾）</li>
     *   <li>无 tool_result → 在 content.length-1 位置插入（末块前）</li>
     * </ul>
     */
    private static void insertAfterToolResults(List<ContentBlockParam> content,
                                               ContentBlockParam block) {
        int lastToolResultIndex = -1;
        for (int i = 0; i < content.size(); i++) {
            if (content.get(i).isToolResult()) {
                lastToolResultIndex = i;
            }
        }
        if (lastToolResultIndex >= 0) {
            int insertPos = lastToolResultIndex + 1;
            content.add(insertPos, block);
            if (insertPos == content.size() - 1) {
                content.add(ContentBlockParam.ofText(TextBlockParam.builder().text(".").build()));
            }
        } else {
            int insertIndex = Math.max(0, content.size() - 1);
            content.add(insertIndex, block);
        }
    }

    /**
     * 反射构造 cache_edits 内容块（解法 A）· 对齐 CC {@code CacheEditsBlock}
     * （cachedMicrocompact.ts:9-12）序列化形状 {@code {type:'cache_edits',
     * edits:[{type:'delete_tool_result', tool_use_id}]}}。
     *
     * <p><b>WHY 反射</b>: anthropic-java 2.53.0 {@link ContentBlockParam} 为 sealed Kotlin 类，
     * 无 cache_edits 变体；SDK 序列化走 {@code _json} 通道（各模型类经 {@code _json()} 原样输出）。
     * 故用 ObjectMapper 构造 JSON → {@link JsonValue#fromJsonNode} → 反射调私有构造器
     * （18 参：17 个 block 参数 + 末参 {@code _json}）。<b>不得</b>调 {@code validate()}/
     * 内部构造器（会抛 Unknown ContentBlockParam）——仅反射构造，不触碰其他 SDK 逻辑。
     */
    private static ContentBlockParam buildCacheEditsContentBlock(MicroCompactResult.CacheEditsBlock block) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", block.type());
        ArrayNode edits = node.putArray("edits");
        for (MicroCompactResult.CacheEditsBlock.CacheEdit edit : block.edits()) {
            ObjectNode e = edits.addObject();
            e.put("type", edit.type());
            e.put("tool_use_id", edit.toolUseId());
        }
        JsonValue json = JsonValue.fromJsonNode(node);
        try {
            Constructor<ContentBlockParam> ctor = ContentBlockParam.class.getDeclaredConstructor(
                TextBlockParam.class, ImageBlockParam.class, DocumentBlockParam.class,
                SearchResultBlockParam.class, ThinkingBlockParam.class, RedactedThinkingBlockParam.class,
                ToolUseBlockParam.class, ToolResultBlockParam.class, ServerToolUseBlockParam.class,
                WebSearchToolResultBlockParam.class, WebFetchToolResultBlockParam.class,
                CodeExecutionToolResultBlockParam.class, BashCodeExecutionToolResultBlockParam.class,
                TextEditorCodeExecutionToolResultBlockParam.class, ToolSearchToolResultBlockParam.class,
                ContainerUploadBlockParam.class, MidConversationSystemBlockParam.class, JsonValue.class);
            ctor.setAccessible(true);
            return ctor.newInstance(null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, json);
        } catch (Exception e) {
            throw new IllegalStateException(
                "反射构造 cache_edits ContentBlockParam 失败（_json 通道）", e);
        }
    }

    /**
     * builder 产物（ArrayNode）→ SDK {@link TextBlockParam} 列表 · [⊕C-2] 纯机械字段映射。
     *
     * <p>逐 block 读 {@code text} / {@code cache_control.ttl} / {@code cache_control.scope}
     * 构造 SDK 对象；{@code cache_control} 缺失则不附。不含任何门控/ttl/scope 语义决策
     * （语义唯一实现 = {@link SystemPromptBlocksBuilder}，本方法仅做 JSON → SDK 形状转换）。
     */
    private static List<TextBlockParam> toSdkSystemBlocks(ArrayNode built) {
        List<TextBlockParam> out = new ArrayList<>(built.size());
        for (JsonNode n : built) {
            String text = n.has("text") ? n.get("text").asText() : "";
            TextBlockParam.Builder tbb = TextBlockParam.builder().text(text);
            JsonNode cc = n.get("cache_control");
            if (cc != null && cc.isObject()) {
                CacheControlEphemeral.Builder ccb = CacheControlEphemeral.builder();
                JsonNode ttl = cc.get("ttl");
                if (ttl != null && ttl.isTextual()) {
                    ccb.ttl(CacheControlEphemeral.Ttl.of(ttl.asText()));
                }
                JsonNode scope = cc.get("scope");
                if (scope != null && scope.isTextual()) {
                    ccb.putAdditionalProperty("scope", JsonValue.from(scope.asText()));
                }
                tbb.cacheControl(ccb.build());
            }
            out.add(tbb.build());
        }
        return out;
    }

    /** 单 block 附 cache_control · thinking/redacted_thinking 等不可附类型返回 null（CC claude.ts:599-663 排除规则）。 */
    private static ContentBlockParam withCacheControl(ContentBlockParam block) {
        if (block.isText()) {
            return ContentBlockParam.ofText(block.asText().toBuilder()
                .cacheControl(CacheControlEphemeral.builder().build()).build());
        }
        if (block.isToolResult()) {
            return ContentBlockParam.ofToolResult(block.asToolResult().toBuilder()
                .cacheControl(CacheControlEphemeral.builder().build()).build());
        }
        if (block.isToolUse()) {
            return ContentBlockParam.ofToolUse(block.asToolUse().toBuilder()
                .cacheControl(CacheControlEphemeral.builder().build()).build());
        }
        if (block.isImage()) {
            return ContentBlockParam.ofImage(block.asImage().toBuilder()
                .cacheControl(CacheControlEphemeral.builder().build()).build());
        }
        if (block.isDocument()) {
            return ContentBlockParam.ofDocument(block.asDocument().toBuilder()
                .cacheControl(CacheControlEphemeral.builder().build()).build());
        }
        return null;
    }

    /**
     * [thinking-passthrough] 该 assistant 消息是否应带 thinking 块。
     *
     * <p>判据 = {@code reasoning} 非空白（thinking 正文即推理文本，本仓与 CC 同构：
     * 响应侧把 thinking 正文存进 reasoning，签名另存 thinkingSignature）。
     * 空 reasoning 的消息（无思考轮 / 旧会话）不发 thinking 块 —— 出站字节与改动前一致。
     */
    static boolean hasThinkingBlock(ChatMessageDto m) {
        return m != null && m.reasoning() != null && !m.reasoning().isBlank();
    }

    /**
     * [thinking-passthrough] 往 assistant 的 content 数组头部追加 thinking 块 · 对齐 CC
     * {@code {type:'thinking', thinking, signature}}（thinking 必须在 text/tool_use 之前）。
     *
     * <p>signature 取消息上留存的 {@link ChatMessageDto#thinkingSignature()}；缺失时发空串
     * —— DeepSeek /anthropic 实测接受空签名（签名真校验只在真 Claude 端点，届时走 400 兜底链）。
     * 不带任何 cache_control（CC same：thinking block 不可附 cache_control）。
     */
    static void appendThinkingBlock(List<ContentBlockParam> blocks, ChatMessageDto m) {
        if (!hasThinkingBlock(m)) {
            return;
        }
        String signature = m.thinkingSignature() == null ? "" : m.thinkingSignature();
        // 其它 provider 的签名信封（Gemini gemini_tool_call / Responses responses_output）不是
        // Anthropic 签名，原样发出去会被真 Claude 校验拒绝 ⇒ 当空签名（本仓 DeepSeek 端点接受空串）。
        if (ThinkingSignatureEnvelopes.kindOf(signature) != null) {
            signature = "";
        }
        blocks.add(ContentBlockParam.ofThinking(ThinkingBlockParam.builder()
            .thinking(m.reasoning())
            .signature(signature)
            .build()));
    }

    /** ChatMessageDto 数组 → SDK MessageParam 数组（tool_result / tool_use / 多模态）。 */
    private static List<MessageParam> buildSdkMessages(List<ChatMessageDto> history) {
        List<MessageParam> msgs = new ArrayList<>();
        if (history == null) return msgs;
        // [P1 发送边界配对修复] CC original: ensureToolResultPairing（claude.ts:1324，主线程与 fork 共用
        //   同一处；forkedAgent.ts:538-541 明确「不在 fork 侧过滤悬挂 tool_use，下游统一修」）。
        //   Anthropic 通道唯一 DTO→wire 转换点（buildMessageParams → stream/chat/chatWithRaw/chatWithOptions
        //   及 fork 的 主循环 provider.stream 全经此）。
        history = ToolResultPairingRepair.ensureToolResultPairing(history);
        // [CC 对齐 · fork-400 专项 2026-10-10] tool 结果组合并器：连续的 Role.tool 消息
        //   合并进同一条 user MessageParam 的 content 数组（见 tool 分支注释与循环尾 flush）。
        List<ContentBlockParam> pendingToolResults = null;
        for (ChatMessageDto m : history) {
            if (m == null || m.role() == null) continue;
            if (m.role() == Role.system) {
                continue; // system 已在 top-level 处理
            }
            if (m.role() == Role.tool) {
                // [R4 收尾] 空串 == 缺失：toolCallId 为 "" 时 tool_result.tool_use_id 为空 →
                //   与 null 同等丢弃（防御性；上游 ToolResultPairingRepair 已按 null/isBlank 剥离）。
                if (m.toolCallId() == null || m.toolCallId().isBlank()) {
                    log.warn("skipping tool message without toolCallId");
                    continue;
                }
                List<ContentBlockParam> blocks = new ArrayList<>();
                ToolResultBlockParam.Builder trb = ToolResultBlockParam.builder()
                    .toolUseId(m.toolCallId());
                // [CC 双形态] tool 消息的 contentBlocks 在 CC 中按块类型分两种形状：
                //  1) tool_reference 块 → 嵌套进 tool_result.content 数组
                //     （ToolSearchTool.ts:462-469；content 非空时 text(content) 前置，纯 toolRef 时无 text）；
                //  2) image/text/document 块 → tool_result 的兄弟顶层块
                //     （toolExecution.ts:1418-1438 addToolResult allow 注入、1029-1046 拒绝路径均如此），
                //     绝不嵌套进 content。
                // 故按块类型拆分（仅 tool_reference 走 [X-1] 嵌套语义，其余块回退到 CC 兄弟形态）。
                List<ToolResultBlockParam.Content.Block> toolContent = null; // lazy：嵌套 tool_result.content 的块
                List<JsonNode> siblingBlocks = new ArrayList<>();            // 兄弟顶层块（image/text/document）
                // [IMP-C5] 空 payload + contentBlocks 非空 = per-tool mapper 产出的块数组
                //   （toolResultMessage serializeToolResultBlocks → payload=""）。典型为 FileReadTool
                //   image 独立块（CC FileReadTool.ts:654-669 tool_result.content=[image]）与
                //   ToolSearchTool tool_reference。此场景块须<b>嵌套进 tool_result.content</b>
                //   （CC 真源）；非空 payload（permission allow/ask 注入）时 image/text/document
                //   仍是兄弟顶层块（CC toolExecution.ts:1418-1438 addToolResult allow 注入）。
                boolean payloadEmpty = m.content() == null || m.content().isEmpty();
                if (m.contentBlocks() != null && !m.contentBlocks().isEmpty()) {
                    for (Object blockObj : m.contentBlocks()) {
                        if (!(blockObj instanceof JsonNode block) || !block.isObject()) continue;
                        String btype = block.has("type") ? block.get("type").asText() : null;
                        if ("tool_reference".equals(btype) || payloadEmpty) {
                            if (toolContent == null) {
                                toolContent = new ArrayList<>();
                                if (m.content() != null && !m.content().isEmpty()) {
                                    toolContent.add(ToolResultBlockParam.Content.Block.ofText(
                                        TextBlockParam.builder().text(m.content()).build()));
                                }
                            }
                            appendToolResultContentBlock(toolContent, block);
                        } else {
                            siblingBlocks.add(block);
                        }
                    }
                }
                if (toolContent != null) {
                    trb.contentOfBlocks(toolContent);
                } else {
                    trb.content(m.content() == null ? "" : m.content());
                }
                // [P1] is_error 透传 · CC original tool_result.is_error（messages.ts:4754；合成占位
                //   syntheticBlocks 恒 is_error:true，messages.ts:5796-5801）。缺此接线时
                //   ToolResultPairingRepair 的合成错误占位在 Anthropic wire 上与正常结果无法区分。
                //   仅 true 时写入（false 不显式下发，既有非错误结果的出站字节零变化）。
                if (m.isError()) {
                    trb.isError(true);
                }
                blocks.add(ContentBlockParam.ofToolResult(trb.build()));
                // [R32-b9-fix Fix E] acceptFeedback 独立 text block
                if (m.acceptFeedback() != null && !m.acceptFeedback().isBlank()) {
                    blocks.add(ContentBlockParam.ofText(TextBlockParam.builder()
                        .text(m.acceptFeedback()).build()));
                }
                // [CC toolExecution.ts:1432-1438] 非 tool_reference 块按原顺序追加为兄弟顶层块
                for (JsonNode block : siblingBlocks) {
                    appendSdkContentBlock(blocks, block);
                }
                // [CC 对齐 · fork-400 专项 2026-10-10] 连续 tool 结果合并进同一条 user 的 content 数组。
                //   CC original: mergeUserMessagesAndToolResults（messages.ts:2372）；调用点 :2283
                //   「If the last message is also a user message, merge them」+ hoistToolResults 提升
                //   tool_result。WHY：一轮 N 个 tool_use 的 N 条结果若各起一条 user（= 连续 user 消息），
                //   DeepSeek ant 端点按「immediately after」严格校验 → 400：
                //   「tool_use ids were found without tool_result blocks immediately after: call_0X」
                //   （fork 的 SM 提取 Edit×N 稳定触发；主链无一轮多工具故未暴露；wire 级测试
                //   AnthropicMultiToolWireTest 固化）。
                //   口径 = 只合并「连续 tool 消息组」（CC 还并相邻普通 user；那会改既有合法请求的出站字节、
                //   伤前缀缓存——本仓不并，仅消除「连续 tool 结果」这一非法形态）。
                if (pendingToolResults == null) {
                    pendingToolResults = new ArrayList<>();
                }
                pendingToolResults.addAll(blocks);
                continue;
            }
            // 非 tool、非 system（两者上面已 continue）⇒ 先收束 tool 结果组（flush），
            // 保证合并结果仍是「紧随 assistant 的同一条 user」。
            if (pendingToolResults != null) {
                if (!pendingToolResults.isEmpty()) {
                    msgs.add(MessageParam.builder().role(MessageParam.Role.USER)
                        .contentOfBlockParams(pendingToolResults).build());
                }
                pendingToolResults = null;
            }
            if (m.role() == Role.assistant && m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                List<ContentBlockParam> blocks = new ArrayList<>();
                // [thinking-passthrough 2026-11-12] thinking 块必须在 text/tool_use 之前回传。
                //   WHY：Anthropic thinking 模式下继续工具调用时，上游要求把上一轮 assistant 的
                //   content 数组（含 {type:'thinking', thinking, signature}）原样回传；不回传时
                //   DeepSeek /anthropic 端点按 tool_use id 恢复，恢复失败即 400
                //   「The `content[].thinking` in the thinking mode must be passed back to the API」
                //   （实测：未知 tool_use id ∧ 无 thinking 块 ⇒ 400；补任意 thinking 块 ⇒ 200）。
                //   CC original: assistantContent = [thinking?, text?, ...tool_use]（同模型原样透传）。
                appendThinkingBlock(blocks, m);
                if (m.content() != null && !m.content().isEmpty()) {
                    blocks.add(ContentBlockParam.ofText(TextBlockParam.builder()
                        .text(m.content()).build()));
                }
                for (var tc : m.toolCalls()) {
                    ToolUseBlockParam.Input.Builder inb = ToolUseBlockParam.Input.builder();
                    JsonNode inputJson;
                    try {
                        inputJson = (tc.arguments() == null || tc.arguments().isEmpty())
                            ? JSON.createObjectNode()
                            : JSON.readTree(tc.arguments());
                    } catch (Exception e) {
                        // [_raw fail-loud 2026-09-04] arguments 非法 JSON → 记录（含工具名/长度/异常），
                        //   执行层拦截 {_raw} 引导模型拆小（见 StreamingToolExecutor _raw 拦截）。
                        log.warn("AnthropicSdkProvider: tool_call arguments 非法 JSON（readTree 失败）"
                                + "name={} len={} err={} → _raw 兜底", tc.name(),
                            tc.arguments() == null ? 0 : tc.arguments().length(), e.toString());
                        var wrapper = JSON.createObjectNode();
                        wrapper.put("_raw", tc.arguments() == null ? "" : tc.arguments());
                        inputJson = wrapper;
                    }
                    if (inputJson.isObject()) {
                        inputJson.fields().forEachRemaining(en ->
                            inb.putAdditionalProperty(en.getKey(), JsonValue.fromJsonNode(en.getValue())));
                    }
                    blocks.add(ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                        .id(tc.id())
                        .name(tc.name())
                        .input(inb.build())
                        .build()));
                }
                msgs.add(MessageParam.builder().role(MessageParam.Role.ASSISTANT)
                    .contentOfBlockParams(blocks).build());
                continue;
            }
            // 普通 user / assistant
            if (m.role() == Role.user
                && m.contentBlocks() != null && !m.contentBlocks().isEmpty()) {
                List<ContentBlockParam> blocks = new ArrayList<>();
                for (Object blockObj : m.contentBlocks()) {
                    if (!(blockObj instanceof JsonNode block) || !block.isObject()) continue;
                    appendSdkContentBlock(blocks, block);
                }
                msgs.add(MessageParam.builder().role(MessageParam.Role.USER)
                    .contentOfBlockParams(blocks).build());
            } else {
                MessageParam.Role r = m.role() == Role.assistant
                    ? MessageParam.Role.ASSISTANT : MessageParam.Role.USER;
                // [thinking-passthrough] 纯文本 assistant 也带 thinking 块（同模型历史必须原样回传）。
                //   无 reasoning 时保持原 String content 形态 —— 出站字节零变化（老会话/无思考轮）。
                if (r == MessageParam.Role.ASSISTANT && hasThinkingBlock(m)) {
                    List<ContentBlockParam> blocks = new ArrayList<>();
                    appendThinkingBlock(blocks, m);
                    if (m.content() != null && !m.content().isEmpty()) {
                        blocks.add(ContentBlockParam.ofText(TextBlockParam.builder()
                            .text(m.content()).build()));
                    }
                    msgs.add(MessageParam.builder().role(MessageParam.Role.ASSISTANT)
                        .contentOfBlockParams(blocks).build());
                } else {
                    msgs.add(MessageParam.builder().role(r)
                        .content(m.content() == null ? "" : m.content()).build());
                }
            }
        }
        // [CC 对齐 · fork-400 专项 2026-10-10] 收尾 flush：历史以工具结果结尾时的最后一段 tool 结果组
        //   （run 内「刚采样完 assistant(tool_use) + 工具结果」是正常中间态——见配对修复头注）。
        if (pendingToolResults != null && !pendingToolResults.isEmpty()) {
            msgs.add(MessageParam.builder().role(MessageParam.Role.USER)
                .contentOfBlockParams(pendingToolResults).build());
        }
        return msgs;
    }

    /** 单块渲染 · document/image/text JsonNode → SDK ContentBlockParam（迁移自 AnthropicProvider.appendContentBlock）。 */
    private static void appendSdkContentBlock(List<ContentBlockParam> contentArr, JsonNode block) {
        String btype = block.has("type") ? block.get("type").asText() : null;
        if ("document".equals(btype)) {
            JsonNode src = block.has("source") ? block.get("source") : null;
            if (src != null && src.isObject() && src.has("type") && "base64".equals(src.get("type").asText())) {
                contentArr.add(ContentBlockParam.ofDocument(
                    com.anthropic.models.messages.DocumentBlockParam.builder()
                        .source(com.anthropic.models.messages.Base64PdfSource.builder()
                            .data(src.path("data").asText())
                            .mediaType(src.has("media_type") ? JsonValue.from(src.get("media_type").asText()) : JsonValue.from("application/pdf"))
                            .build())
                        .build()));
            } else if (src != null && src.isObject()) {
                contentArr.add(ContentBlockParam.ofDocument(
                    com.anthropic.models.messages.DocumentBlockParam.builder()
                        .title(block.has("title") ? block.get("title").asText() : null)
                        .source(com.anthropic.models.messages.DocumentBlockParam.Source.ofUrl(
                            com.anthropic.models.messages.UrlPdfSource.builder()
                                .url(src.path("url").asText())
                                .build()))
                        .build()));
            } else if (block.has("data") && block.has("media_type")) {
                contentArr.add(ContentBlockParam.ofDocument(
                    com.anthropic.models.messages.DocumentBlockParam.builder()
                        .source(com.anthropic.models.messages.Base64PdfSource.builder()
                            .data(block.get("data").asText())
                            .mediaType(JsonValue.from(block.get("media_type").asText()))
                            .build())
                        .build()));
            }
        } else if ("image".equals(btype)) {
            JsonNode src = block.has("source") ? block.get("source") : null;
            if (src != null && src.isObject() && src.has("type") && "base64".equals(src.get("type").asText())) {
                contentArr.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofBase64(
                        com.anthropic.models.messages.Base64ImageSource.builder()
                            .data(src.path("data").asText())
                            .mediaType(com.anthropic.models.messages.Base64ImageSource.MediaType.of(src.path("media_type").asText()))
                            .build()))
                    .build()));
            } else if (src != null && src.isObject() && src.has("type") && "url".equals(src.get("type").asText())) {
                contentArr.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofUrl(
                        com.anthropic.models.messages.UrlImageSource.builder()
                            .url(src.path("url").asText())
                            .build()))
                    .build()));
            } else if (block.has("data") && block.has("media_type")) {
                contentArr.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofBase64(
                        com.anthropic.models.messages.Base64ImageSource.builder()
                            .data(block.get("data").asText())
                            .mediaType(com.anthropic.models.messages.Base64ImageSource.MediaType.of(block.get("media_type").asText()))
                            .build()))
                    .build()));
            } else {
                // fallback: 整块作为 source（兼容 url 类型，R32B9 透传语义）
                if (src != null && src.isObject()) {
                    contentArr.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                        .source(ImageBlockParam.Source.ofUrl(
                            com.anthropic.models.messages.UrlImageSource.builder()
                                .url(src.has("url") ? src.get("url").asText() : src.toString())
                                .build()))
                        .build()));
                }
            }
        } else if ("text".equals(btype)) {
            String t = block.has("text") ? block.get("text").asText() : "";
            contentArr.add(ContentBlockParam.ofText(TextBlockParam.builder().text(t).build()));
        }
    }

    /** [X-1] tool_result.content 单块渲染 · text/image/document/tool_reference JsonNode
     *  → SDK ToolResultBlockParam.Content.Block（CC tool_result.content 嵌套块数组）。
     *  与 {@link #appendSdkContentBlock}（user 分支顶层块）镜像，差异仅在块嵌套进 tool_result.content 而非兄弟顶层块。 */
    private static void appendToolResultContentBlock(List<ToolResultBlockParam.Content.Block> contentArr, JsonNode block) {
        String btype = block.has("type") ? block.get("type").asText() : null;
        if ("document".equals(btype)) {
            JsonNode src = block.has("source") ? block.get("source") : null;
            if (src != null && src.isObject() && src.has("type") && "base64".equals(src.get("type").asText())) {
                contentArr.add(ToolResultBlockParam.Content.Block.ofDocument(
                    com.anthropic.models.messages.DocumentBlockParam.builder()
                        .source(com.anthropic.models.messages.Base64PdfSource.builder()
                            .data(src.path("data").asText())
                            .mediaType(src.has("media_type") ? JsonValue.from(src.get("media_type").asText()) : JsonValue.from("application/pdf"))
                            .build())
                        .build()));
            } else if (src != null && src.isObject()) {
                contentArr.add(ToolResultBlockParam.Content.Block.ofDocument(
                    com.anthropic.models.messages.DocumentBlockParam.builder()
                        .title(block.has("title") ? block.get("title").asText() : null)
                        .source(com.anthropic.models.messages.DocumentBlockParam.Source.ofUrl(
                            com.anthropic.models.messages.UrlPdfSource.builder()
                                .url(src.path("url").asText())
                                .build()))
                        .build()));
            } else if (block.has("data") && block.has("media_type")) {
                contentArr.add(ToolResultBlockParam.Content.Block.ofDocument(
                    com.anthropic.models.messages.DocumentBlockParam.builder()
                        .source(com.anthropic.models.messages.Base64PdfSource.builder()
                            .data(block.get("data").asText())
                            .mediaType(JsonValue.from(block.get("media_type").asText()))
                            .build())
                        .build()));
            }
        } else if ("image".equals(btype)) {
            JsonNode src = block.has("source") ? block.get("source") : null;
            if (src != null && src.isObject() && src.has("type") && "base64".equals(src.get("type").asText())) {
                contentArr.add(ToolResultBlockParam.Content.Block.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofBase64(
                        com.anthropic.models.messages.Base64ImageSource.builder()
                            .data(src.path("data").asText())
                            .mediaType(com.anthropic.models.messages.Base64ImageSource.MediaType.of(src.path("media_type").asText()))
                            .build()))
                    .build()));
            } else if (src != null && src.isObject() && src.has("type") && "url".equals(src.get("type").asText())) {
                contentArr.add(ToolResultBlockParam.Content.Block.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofUrl(
                        com.anthropic.models.messages.UrlImageSource.builder()
                            .url(src.path("url").asText())
                            .build()))
                    .build()));
            } else if (block.has("data") && block.has("media_type")) {
                contentArr.add(ToolResultBlockParam.Content.Block.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofBase64(
                        com.anthropic.models.messages.Base64ImageSource.builder()
                            .data(block.get("data").asText())
                            .mediaType(com.anthropic.models.messages.Base64ImageSource.MediaType.of(block.get("media_type").asText()))
                            .build()))
                    .build()));
            } else if (src != null && src.isObject()) {
                // fallback: 整块作为 source（兼容 url 类型，R32B9 透传语义）
                contentArr.add(ToolResultBlockParam.Content.Block.ofImage(ImageBlockParam.builder()
                    .source(ImageBlockParam.Source.ofUrl(
                        com.anthropic.models.messages.UrlImageSource.builder()
                            .url(src.has("url") ? src.get("url").asText() : src.toString())
                            .build()))
                    .build()));
            }
        } else if ("text".equals(btype)) {
            String t = block.has("text") ? block.get("text").asText() : "";
            contentArr.add(ToolResultBlockParam.Content.Block.ofText(TextBlockParam.builder().text(t).build()));
        } else if ("tool_reference".equals(btype)) {
            // [X-1] tool_reference 块：仅 type + tool_name 两字段（CC ToolSearchTool.ts:462-469）。
            String toolName = block.has("tool_name") ? block.get("tool_name").asText() : null;
            if (toolName == null || toolName.isBlank()) {
                log.warn("appendToolResultContentBlock: tool_reference 块 tool_name 缺失/空白，跳过该块（fail-loud，不静默丢弃）");
                return;
            }
            contentArr.add(ToolResultBlockParam.Content.Block.ofToolReference(
                ToolReferenceBlockParam.builder().toolName(toolName).build()));
            if (log.isDebugEnabled()) {
                log.debug("tool_reference 块序列化进 tool_result.content：tool_name={}", toolName);
            }
        } else {
            // 未知块类型：显式失败（fail-loud），不静默丢弃
            log.warn("appendToolResultContentBlock: 未知块类型 {}，跳过该块（fail-loud，不静默丢弃）", btype);
        }
    }

    /** OpenAI {type:function,function:{name,description,parameters}} → SDK ToolUnion（迁移自 buildRequestBody tools 转换）。
     *  @param strictModelGate [G4] 模型层门控结果（flag && model != null && firstParty && 白名单，
     *     由 buildMessageParams 循环计算 · CC api.ts:185-192 模型层）。 */
    private static ToolUnion toSdkTool(JsonNode tool, boolean strictModelGate) {
        if (tool == null || !tool.isObject()) return null;
        if (!tool.has("type") || !"function".equals(tool.get("type").asText())) return null;
        JsonNode fn = tool.get("function");
        if (fn == null || !fn.isObject()) return null;
        Tool.Builder tb = Tool.builder();
        if (fn.has("name")) tb.name(fn.get("name").asText());
        if (fn.has("description")) {
            tb.description(fn.get("description").asText());
        } else {
            tb.description("");
        }
        Tool.InputSchema.Builder isb = Tool.InputSchema.builder();
        JsonNode params = fn.get("parameters");
        if (params != null && params.isObject()) {
            // [schema-pattern-guard 2026-11-14] Anthropic/RE2 不接受含 UTF-16 代理项转义的 pattern
            //   （线上 400：rea MCP 的「^[U+D800-U+DFFF]$」 ⇒ "is not a regex"）⇒ 先剔除再透传。
            params = sanitizeAnthropicSchemaPatterns(params, fn.path("name").asText());
            // input_schema = parameters（type/properties/required 全字段透传）
            params.fields().forEachRemaining(en ->
                isb.putAdditionalProperty(en.getKey(), JsonValue.fromJsonNode(en.getValue())));
        }
        tb.inputSchema(isb.build());
        // [G4] strict 透传：JSON strict:true（意图层 flag && tool.strict()）且模型层门控通过 → SDK .strict(true)。
        //   门控失败静默降级不传（防 Bedrock/Vertex 400 · CC api.ts:219 per-request strict）。
        boolean strictMarked = fn.has("strict") && fn.get("strict").isBoolean() && fn.get("strict").asBoolean(false);
        if (strictMarked && strictModelGate) {
            tb.strict(true);
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider.toSdkTool: tool '{}' 透传 strict=true（模型层门控通过）",
                    fn.get("name").asText());
            }
        }
        // [H4] defer_loading 消费 · 对齐 CC api.ts:223-225（schema.defer_loading=true）·
        //   SDK Tool.Builder.deferLoading(boolean) 存在（javap 自验 anthropic-java 2.53.0
        //   com.anthropic.models.messages.Tool$Builder）。wrapper 顶层字段（与 type/function 同层）。
        JsonNode deferLoading = tool.get("defer_loading");
        if (deferLoading != null && deferLoading.isBoolean() && deferLoading.asBoolean(false)) {
            tb.deferLoading(true);
            if (log.isDebugEnabled()) {
                log.debug("AnthropicSdkProvider.toSdkTool: tool '{}' defer_loading=true 透传 SDK（CC api.ts:223-225）",
                    fn.get("name").asText());
            }
        }
        return ToolUnion.ofTool(tb.build());
    }

    /**
     * 把 JSON Schema {@code pattern} 改写成 Anthropic（RE2）能接受的等价写法。
     *
     * <p><b>WHY</b>（2026-11-14 线上 400）：接入 rea MCP 后 ant 通道报
     * {@code Invalid schema for function 'mcp__rea__extract_artifact': "...^[U+D800-U+DFFF]$" is not a regex}。
     * 该 pattern 由 MCP server 自己生成（本仓不生成）；Anthropic 侧用 RE2 校验，RE2 <b>不认</b>
     * {@code u 加四位十六进制} 的转义（要用 {@code \x{...}}）⇒ 整轮 400。
     *
     * <p>改写规则（纯文本改写，不需要 JS 引擎）：
     * <ol>
     *   <li>{@code uXXXX}（非代理区）→ {@code \x{XXXX}} —— 语义不变，只是换 RE2 认的写法</li>
     *   <li>{@code uXXXX uYYYY} 组成合法代理对（astral 字符）→ 合并成 {@code \x{1F600}} 这类单码点</li>
     *   <li>孤立代理项（RE2 的 Unicode 标量值不含 D800–DFFF，<b>无法表达</b>）→ 返回 {@code null}，
     *       调用方删除该 {@code pattern}（JSON/UTF-8 本就不允许孤立代理项，删了不损失可执行约束）</li>
     *   <li>{@code \\u}（转义反斜杠后跟 u，不是 Unicode 转义）与其它转义（{@code \d} 等）原样保留</li>
     * </ol>
     *
     * <p>只在 anthropic 通道做；openai 侧不改（JS 正则原生支持这些转义写法，改了反而错）。
     *
     * @param schema   工具 parameters（应为对象）
     * @param toolName 工具名（日志用）
     * @return 处理后的副本（不改入参；非对象原样返回）
     */
    static JsonNode sanitizeAnthropicSchemaPatterns(JsonNode schema, String toolName) {
        if (schema == null || !schema.isObject()) {
            return schema;
        }
        JsonNode copy = schema.deepCopy();
        rewritePatternsForRe2(copy, toolName);
        return copy;
    }

    /** 递归处理 {@code pattern}：RE2 能编译就原样发，否则改写，仍不行才删（其余字段一律不动）。 */
    private static void rewritePatternsForRe2(JsonNode node, String toolName) {
        if (node instanceof ObjectNode obj) {
            JsonNode pattern = obj.get("pattern");
            if (pattern != null && pattern.isTextual()) {
                String raw = pattern.asText();
                String resolved = resolvePatternForRe2(raw);
                if (resolved == null) {
                    obj.remove("pattern");
                    log.warn("AnthropicSdkProvider: 工具 '{}' 的 schema.pattern 无法用 RE2 表达，已剔除"
                        + "（否则 Anthropic 会整轮 400 invalid_request_error）：{}", toolName, raw);
                } else if (!resolved.equals(raw)) {
                    obj.put("pattern", resolved);
                    log.debug("AnthropicSdkProvider: 工具 '{}' 的 schema.pattern 已改写为 RE2 写法：{} → {}",
                        toolName, raw, resolved);
                }
            }
            obj.fields().forEachRemaining(e -> rewritePatternsForRe2(e.getValue(), toolName));
            return;
        }
        if (node instanceof ArrayNode arr) {
            for (JsonNode child : arr) {
                rewritePatternsForRe2(child, toolName);
            }
        }
    }

    /**
     * 把一个 JSON Schema {@code pattern} 归一成 RE2 能编译的写法（带缓存）。
     *
     * <p>顺序：<b>原样能编译就用原样</b>（绝大多数 pattern 走这条，零改写）→ 否则做 Unicode 转义
     * 改写后再编译 → 仍不行返回 {@code null}（调用方删掉 pattern）。
     *
     * <p>用 re2j 而不是自己枚举规则：RE2 拒绝的远不止 {@code uXXXX}——lookbehind、反向引用、
     * 原子组、占有量词等 JS 合法语法它都不认。让真正的 RE2 引擎判一次，才是「以后所有同类问题
     * 一次覆盖」，不用每遇到一种写法就补一条规则。
     *
     * @param raw 原 pattern
     * @return 归一后的 pattern；{@code null} = RE2 无法表达，应删除
     */
    static String resolvePatternForRe2(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        java.util.Optional<String> cached = RE2_PATTERN_CACHE.get(raw);
        if (cached != null) {
            return cached.orElse(null);
        }
        String resolved = computeRe2Pattern(raw);
        if (RE2_PATTERN_CACHE.size() < 4096) {
            RE2_PATTERN_CACHE.put(raw, java.util.Optional.ofNullable(resolved));
        }
        return resolved;
    }

    /** 实际决策：原样能过 → 原样；改写后能过 → 改写；都不行 → null。 */
    private static String computeRe2Pattern(String raw) {
        // 先判文字层：pattern 里若真的存在孤立代理项字符，序列化成 UTF-8 就已经是坏数据
        //   （re2j 对这类字符串可能照样编译通过，但服务端收到的是替换字符）⇒ 直接判不可用。
        if (hasLoneSurrogateChar(raw)) {
            return null;
        }
        if (compilesInRe2(raw)) {
            return raw;
        }
        String rewritten = toRe2Pattern(raw);
        if (rewritten != null && !rewritten.equals(raw) && compilesInRe2(rewritten)) {
            return rewritten;
        }
        return null;
    }

    /** 字符串里是否有孤立（未配对）的 UTF-16 代理项字符。 */
    static boolean hasLoneSurrogateChar(String p) {
        if (p == null || p.isEmpty()) {
            return false;
        }
        for (int k = 0; k < p.length(); k++) {
            char ch = p.charAt(k);
            if (Character.isHighSurrogate(ch)) {
                if (k + 1 >= p.length() || !Character.isLowSurrogate(p.charAt(k + 1))) {
                    return true;
                }
                k++;
            } else if (Character.isLowSurrogate(ch)) {
                return true;
            }
        }
        return false;
    }

    /** 用 re2j（纯 Java 的 RE2 移植）试编译。 */
    private static boolean compilesInRe2(String pattern) {
        try {
            com.google.re2j.Pattern.compile(pattern);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** pattern → 归一结果缓存（含「不可用」结论），避免每轮为同一批工具重复编译。 */
    private static final java.util.Map<String, java.util.Optional<String>> RE2_PATTERN_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 把 JS 风格的 Unicode 转义改写成 RE2 的 {@code \x{...}}。
     *
     * @param p 原 pattern
     * @return 改写后的 pattern；含无法表达的孤立代理项 → {@code null}
     */
    static String toRe2Pattern(String p) {
        if (p == null || p.isEmpty()) {
            return p;
        }
        // 字面孤立代理项（不是转义文本）：RE2 无法表达 ⇒ 直接判不可用
        if (hasLoneSurrogateChar(p)) {
            return null;
        }
        if (p.indexOf('\\') < 0) {
            return p;
        }
        StringBuilder out = new StringBuilder(p.length() + 8);
        int i = 0;
        int n = p.length();
        while (i < n) {
            char c = p.charAt(i);
            if (c != '\\' || i + 1 >= n) {
                out.append(c);
                i++;
                continue;
            }
            char next = p.charAt(i + 1);
            // `\\` = 转义的反斜杠本身：成对吐出，绝不当 Unicode 转义处理
            if (next == '\\') {
                out.append("\\\\");
                i += 2;
                continue;
            }
            if (next != 'u') {
                // 其它转义（\d \w \. 等）原样：吐 `\`，下一轮把 next 当普通字符
                out.append(c);
                i++;
                continue;
            }
            // 形式一：`u{1F600}`
            if (i + 2 < n && p.charAt(i + 2) == '{') {
                int close = p.indexOf('}', i + 3);
                if (close > 0) {
                    String hex = p.substring(i + 3, close);
                    int cp = parseCodePoint(hex);
                    if (cp >= 0) {
                        if (isSurrogate(cp)) {
                            return null;
                        }
                        out.append("\\x{").append(Integer.toHexString(cp)).append('}');
                        i = close + 1;
                        continue;
                    }
                }
                // 不是合法 `u{...}` → 按字面保留
                out.append(c);
                i++;
                continue;
            }
            // 形式二：`uXXXX`（可再跟 `uYYYY` 组成代理对）
            int first = parseHex4(p, i + 2);
            if (first < 0) {
                out.append(c);
                i++;
                continue;
            }
            if (Character.isHighSurrogate((char) first)) {
                int second = parseHex4(p, i + 8);
                if (second >= 0 && Character.isLowSurrogate((char) second)) {
                    int cp = Character.toCodePoint((char) first, (char) second);
                    out.append("\\x{").append(Integer.toHexString(cp)).append('}');
                    i += 12;
                    continue;
                }
                return null;   // 孤立高代理项
            }
            if (Character.isLowSurrogate((char) first)) {
                return null;   // 孤立低代理项
            }
            out.append("\\x{").append(Integer.toHexString(first)).append('}');
            i += 6;
        }
        return out.toString();
    }

    /** 解析 {@code p[pos..pos+4)} 为 4 位十六进制；不合法返回 -1。 */
    private static int parseHex4(String p, int pos) {
        if (pos < 0 || pos + 4 > p.length()) {
            return -1;
        }
        int v = 0;
        for (int k = 0; k < 4; k++) {
            int d = Character.digit(p.charAt(pos + k), 16);
            if (d < 0) {
                return -1;
            }
            v = (v << 4) | d;
        }
        return v;
    }

    /** 解析十六进制码点（1–6 位）；不合法或越界返回 -1。 */
    private static int parseCodePoint(String hex) {
        if (hex == null || hex.isEmpty() || hex.length() > 6) {
            return -1;
        }
        int v = 0;
        for (int k = 0; k < hex.length(); k++) {
            int d = Character.digit(hex.charAt(k), 16);
            if (d < 0) {
                return -1;
            }
            v = (v << 4) | d;
        }
        return v <= Character.MAX_CODE_POINT ? v : -1;
    }

    private static boolean isSurrogate(int cp) {
        return cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE;
    }

    /**
     * tools ArrayNode 是否含 tool-search 相关工具 · [H4] beta header 派生判定
     * （CC claude.ts:1174-1177 等价语义）· 任一 wrapper 顶层 {@code defer_loading:true}
     * 或 function.name == ToolSearch → true。
     *
     * @param tools OpenAI 风格 tools 数组（wrapper 顶层 = type/function/defer_loading）
     * @return true = 需推送 TOOL_SEARCH_BETA_HEADER_1P
     */
    private static boolean toolsContainToolSearch(ArrayNode tools) {
        if (tools == null) {
            return false;
        }
        for (JsonNode tool : tools) {
            JsonNode defer = tool.get("defer_loading");
            if (defer != null && defer.isBoolean() && defer.asBoolean(false)) {
                return true;
            }
            JsonNode fn = tool.get("function");
            if (fn != null && fn.isObject() && fn.has("name")
                && ToolNameConstants.TOOL_SEARCH_TOOL_NAME.equals(fn.get("name").asText())) {
                return true;
            }
        }
        return false;
    }

    // ════════════════════════════════════════════════════════════════════
    // 静态 max-token 工具 · 迁移自旧 AnthropicProvider（K1-K4，该类已删除）
    // ════════════════════════════════════════════════════════════════════

    private static boolean modelSupportsEffortLocal(String model) {
        return EffortSupport.modelSupportsEffort(model);
    }

    /** 模型族 max output tokens 解析结果 · CC original: getModelMaxOutputTokens 返回值 {default, upperLimit} (context.ts:149-210)。 */
    private record ModelMaxOutputTokens(int defaultTokens, int upperLimit) {}

    /**
     * 模型族 default / upperLimit 解析（含 cap 覆盖）· 对齐 CC {@code utils/context.ts:149-210
     * getModelMaxOutputTokens}。
     *
     * <p>[G-17] cap 来源 = DB {@code models.max_tokens}（前端可配，经 G-18
     * {@link #bridgeDbMappersToStatic()} 静态桥接的 mapper）· 对齐 CC {@code context.ts:203-207}：
     * {@code cap.max_tokens ≥ 4096 → upperLimit = cap.max_tokens，default = min(default, upperLimit)}
     * （upperLimit 可被 DB 抬升，env override 可命中更高上限）。mapper 未接线（null）→ 纯家族表
     * （等价 CC {@code getModelCapability} 未命中分支）。
     *
     * <p>省略 ant 分支（{@code USER_TYPE==='ant'}）。
     *
     * @param model 模型名（null → 默认 32k/64k）
     */
    static ModelMaxOutputTokens getModelMaxOutputTokens(String model) {
        return getModelMaxOutputTokens(model, staticModelMapper, staticProviderMapper);
    }

    /**
     * 模型族 default / upperLimit 解析（显式 mapper 变体）· cap 覆盖同上（G-17，CC context.ts:203-207）。
     *
     * @param model          模型名（null → 默认 32k/64k）
     * @param modelMapper    模型 mapper（null → 无 cap 覆盖，纯家族表）
     * @param providerMapper 提供商 mapper（null → resolveMaxTokens 走按 name 兼容路径）
     */
    static ModelMaxOutputTokens getModelMaxOutputTokens(String model, ModelMapper modelMapper, ProviderMapper providerMapper) {
        ModelMaxOutputTokens base = familyTableMaxOutputTokens(model);
        // CC context.ts:203-207 — cap.max_tokens ≥ 4096 → upperLimit = cap.max_tokens，default = min(default, upperLimit)
        Integer cap = ModelNameResolver.resolveMaxTokens(modelMapper, providerMapper, model);
        if (cap != null && cap >= MAX_OUTPUT_TOKENS_CAP_MIN) {
            int upperLimit = cap;
            int defaultTokens = Math.min(base.defaultTokens(), upperLimit);
            if (log.isDebugEnabled()) {
                log.debug("[AnthropicSdkProvider] max_tokens 能力覆盖生效: model={} cap={} default={}→{} upperLimit={}→{} · CC context.ts:203-207",
                    model, cap, base.defaultTokens(), defaultTokens, base.upperLimit(), upperLimit);
            }
            return new ModelMaxOutputTokens(defaultTokens, upperLimit);
        }
        return base;
    }

    /** 家族表核心（CC context.ts:156-201 模型族 default/upperLimit 表，不含 context.ts:203-207 cap 覆盖）。 */
    private static ModelMaxOutputTokens familyTableMaxOutputTokens(String model) {
        if (model == null) {
            return new ModelMaxOutputTokens(MAX_OUTPUT_TOKENS_DEFAULT, MAX_OUTPUT_TOKENS_UPPER_LIMIT);
        }
        String m = model.toLowerCase();
        if (m.contains("opus-4-6")) {
            return new ModelMaxOutputTokens(64_000, 128_000);
        } else if (m.contains("sonnet-4-6")) {
            return new ModelMaxOutputTokens(32_000, 128_000);
        } else if (m.contains("opus-4-5") || m.contains("sonnet-4") || m.contains("haiku-4")) {
            return new ModelMaxOutputTokens(32_000, 64_000);
        } else if (m.contains("opus-4-1") || m.contains("opus-4")) {
            return new ModelMaxOutputTokens(32_000, 32_000);
        } else if (m.contains("claude-3-opus")) {
            return new ModelMaxOutputTokens(4_096, 4_096);
        } else if (m.contains("claude-3-sonnet")) {
            return new ModelMaxOutputTokens(8_192, 8_192);
        } else if (m.contains("claude-3-haiku")) {
            return new ModelMaxOutputTokens(4_096, 4_096);
        } else if (m.contains("3-5-sonnet") || m.contains("3-5-haiku")) {
            return new ModelMaxOutputTokens(8_192, 8_192);
        } else if (m.contains("3-7-sonnet")) {
            return new ModelMaxOutputTokens(32_000, 64_000);
        }
        return new ModelMaxOutputTokens(MAX_OUTPUT_TOKENS_DEFAULT, MAX_OUTPUT_TOKENS_UPPER_LIMIT);
    }

    /**
     * [IMP-15] max_tokens 按模型解析 · 对齐 CC {@code services/api/claude.ts:3399-3419 getMaxOutputTokensForModel}。
     *
     * <p>D-29 删除硬编码默认 max_tokens 的替代实现：
     * <ol>
     *   <li>{@link #getModelMaxOutputTokens(String)} 取模型族 default / upperLimit（[G-17] 含 DB cap 覆盖）</li>
     *   <li>{@code tengu_otk_slot_v1} gate 开启时 default 被 cap 到
     *       {@code CAPPED_DEFAULT_MAX_TOKENS=8000}（CC claude.ts:3408-3410）</li>
     *   <li>{@code settings.maxOutputTokens} 有界 override 生效（CC envValidation.ts:9-38，迁移自
     *       {@code CLAUDE_CODE_MAX_OUTPUT_TOKENS} env）</li>
     * </ol>
     *
     * <p>[G-17] 经 G-18 {@link #bridgeDbMappersToStatic()} 静态桥接的 DB mapper 应用 cap 覆盖；
     * mapper 未接线 → 纯家族表（CC getModelCapability 未命中等价）。
     *
     * @param model 模型名
     * @return max_tokens 值（override 未显式传入时的请求体默认）
     */
    public static int getMaxOutputTokensForModel(String model) {
        return getMaxOutputTokensForModel(model, staticModelMapper, staticProviderMapper);
    }

    /**
     * [IMP-15] max_tokens 按模型解析（显式 mapper 变体）· 对齐 CC {@code services/api/claude.ts:3399-3419
     * getMaxOutputTokensForModel} + {@code utils/context.ts:203-207}（G-17 cap 覆盖）。
     *
     * <p>解析链：
     * <ol>
     *   <li>{@link #getModelMaxOutputTokens(String, ModelMapper, ProviderMapper)} 取模型族 default /
     *       upperLimit，并应用 DB {@code models.max_tokens ≥ 4096} 抬 upperLimit（G-17，CC context.ts:203-207）</li>
     *   <li>{@code tengu_otk_slot_v1} gate 开启时 default 被 cap 到
     *       {@code CAPPED_DEFAULT_MAX_TOKENS=8000}（CC claude.ts:3408-3410）</li>
     * </ol>
     *
     * <p>⚠️ 2026-11-12 撤掉 {@code settings.maxOutputTokens} 有界 override 层：
     * 输出上限的配置入口唯一化为 {@code models.max_tokens}（模型配置页「生成参数 · max tokens」）。
     * 本仓该设置项前端控件早已撤掉，只剩后端这一层在静默把 DB 值收窄，属半撤状态。
     *
     * @param model          模型名
     * @param modelMapper    模型 mapper（null → 纯家族表，无 cap）
     * @param providerMapper 提供商 mapper（null → resolveMaxTokens 走按 name 兼容路径）
     * @return max_tokens 值（override 未显式传入时的请求体默认）
     */
    public static int getMaxOutputTokensForModel(String model, ModelMapper modelMapper, ProviderMapper providerMapper) {
        ModelMaxOutputTokens maxOutputTokens = getModelMaxOutputTokens(model, modelMapper, providerMapper);
        return isMaxTokensCapEnabled()
            ? Math.min(maxOutputTokens.defaultTokens(), CAPPED_DEFAULT_MAX_TOKENS)
            : maxOutputTokens.defaultTokens();
    }

    /**
     * [G-18] max_tokens 单源解析（DB 优先 → CC 家族表回落）· 请求体与压缩链同源。
     *
     * <p><b>WHY</b>: 修复前请求体（buildMessageParams max_tokens）纯家族表链
     * （{@link #getMaxOutputTokensForModel(String)}），压缩链（{@link
     * com.nexusai.application.agent.compact.CompactThresholdSystem#getMaxOutputTokensForModel}）
     * DB 优先 → 同模型两值（G-18 DB 优先取值分裂，CC claude.ts:1591-1594 与 autoCompact.ts:33-37
     * 本为同一函数）。本方法为唯一"DB 优先（models.max_tokens，前端可配）→ CC 家族表全链回落"
     * 实现：请求体 buildMessageParams 与 CompactThresholdSystem 均委托本方法，两处同源。
     *
     * @param modelMapper    DB 模型 mapper（null → DB 跳过，回落家族表；无 Spring 上下文静默回落）
     * @param providerMapper DB 提供商 mapper（null → 按 name 兼容路径，无全名拆分）
     * @param model          模型名（可 null → DB 跳过）
     * @return max_tokens 解析值（DB 命中值 / CC 家族表全链）
     */
    public static int resolveMaxOutputTokensForModel(ModelMapper modelMapper, ProviderMapper providerMapper, String model) {
        Integer dbMaxTokens = ModelNameResolver.resolveMaxTokens(modelMapper, providerMapper, model);
        if (dbMaxTokens != null) {
            // ⚠️ 2026-11-12 撤掉 settings.maxOutputTokens 收窄层：DB 命中即该值，
            //   输出上限唯一入口 = 模型配置页「生成参数 · max tokens」（models.max_tokens）。
            if (log.isDebugEnabled()) {
                log.debug("[AnthropicSdkProvider] max_tokens DB 命中: model={} dbMaxTokens={}（G-18 单源）",
                    model, dbMaxTokens);
            }
            return dbMaxTokens;
        }
        if (log.isDebugEnabled()) {
            log.debug("[AnthropicSdkProvider] max_tokens DB 未命中/无效, 回落 CC 家族表: model={}",
                model);
        }
        return getMaxOutputTokensForModel(model);
    }

    /**
     * [G-18] 无显式 mapper 版本 · 请求体侧调用（static buildMessageParams）。
     *
     * <p>用 {@link #bridgeDbMappersToStatic()} @PostConstruct 静态持有的 DB mapper；未接线
     * （plain JUnit / 无 Spring 上下文）→ null → 回落 CC 家族表，与 CompactThresholdSystem
     * 未注入语义一致（单源：同一 models.max_tokens 列）。
     *
     * @param model 模型名
     * @return max_tokens 解析值
     */
    public static int resolveMaxOutputTokensForModel(String model) {
        return resolveMaxOutputTokensForModel(staticModelMapper, staticProviderMapper, model);
    }

    /**
     * [IMP-15] 64k 升级 gate · 对齐 CC {@code claude.ts:3394-3397 isMaxTokensCapEnabled}
     * （{@code tengu_otk_slot_v1} growthbook flag，3P 默认 false）。
     *
     * <p>Java 端以系统属性 {@code nexusai.feature.tengu-otk-slot-v1} 承载（默认 false，
     * 对齐 CC 3P 默认关闭）。
     *
     * @return true = 开启 slot-reservation cap（首次请求 default 被 cap 到 8000，截断后走 64k 升级）
     */
    public static boolean isMaxTokensCapEnabled() {
        return Boolean.parseBoolean(System.getProperty(TENGU_OTK_SLOT_V1_PROPERTY, "false"));
    }

    // ════════════════════════════════════════════════════════════════════
    // OD-17 消费压缩后标记 + PromptCacheBreak（K5/K6 迁移）
    // ════════════════════════════════════════════════════════════════════

    private static void consumePostCompactionAtApiSuccess(List<ChatMessageDto> history) {
        // 原私有 resolveSessionId 已提升为共享判据 SessionIdResolver.fromHistory（provider 自定义
        // header 的 ${session_id} 展开与这里同为「history 取第一条非空 sessionId」，
        // 本仓有「同一能力两套判据」的 R7 前科，故收敛到单点）。行为逐字等价。
        //
        // [批 3b] ⛔ 删除裸 MDC（会话槽，批 3c 已删该类）兜底：本方法跑在
        //   LlmAgentLoop.STREAM_EXECUTOR 虚拟线程（doStream 尾部）——虚拟线程不继承创建线程的
        //   ThreadLocal，MDC 要么 null（旧实现靠 LlmAgentLoop:6477 的显式回放兜住），要么是
        //   该虚拟线程上一个任务残留的别会话 id；回放装置本身违反「会话态一律显式传参」铁律。
        //   显式源 = history 内 ChatMessageDto.sessionId（DB 真值，主链必中）——与 header 展开
        //   链路的判据同源（SessionIdResolver，R7「同一能力两套判据」收敛点）。
        //   两源皆无 → null → PostCompactionState 回落进程级单布尔（本类既有语义，语义不丢），
        //   按缺值规则记 WARN（禁只 DEBUG）。
        String sessionId = SessionIdResolver.fromHistory(history);
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = null;
            log.warn("[AnthropicSdkProvider] consumePostCompactionAtApiSuccess 无会话态："
                + "history 未携带 sessionId（size={}）→ consume 回落进程级单布尔；thread={}",
                history == null ? 0 : history.size(), Thread.currentThread().getName());
        }
        boolean isPostCompaction = PostCompactionState.consumePostCompaction(sessionId);
        if (isPostCompaction) {
            if (log.isInfoEnabled()) {
                log.info("[AnthropicSdkProvider] 压缩后首次 API 成功事件 isPostCompaction=true "
                        + "（sessionId={}）· 对齐 CC logging.ts:452/573",
                    sessionId);
            }
        }
    }

    private com.nexusai.application.agent.lsp.PromptCacheBreakDetection promptCacheBreakDetector() {
        com.nexusai.application.agent.lsp.PromptCacheBreakDetection d = promptCacheBreak;
        if (d == null) {
            synchronized (this) {
                if (promptCacheBreak == null) {
                    promptCacheBreak =
                        com.nexusai.application.agent.lsp.PromptCacheBreakDetection.gatedBy(featureFlags);
                }
                d = promptCacheBreak;
            }
        }
        return d;
    }

    private boolean promptCacheBreakEnabled() {
        return featureFlags != null && featureFlags.promptCacheBreakDetection();
    }

    private static com.nexusai.application.agent.lsp.PromptCacheBreakDetection.PromptStateSnapshot
            buildPromptStateSnapshot(List<SystemPromptBlock> systemPromptBlocks,
                                     ArrayNode tools,
                                     String querySource,
                                     String modelName,
                                     String effortValue) {
        java.util.List<java.util.Map<String, Object>> system = new java.util.ArrayList<>();
        if (systemPromptBlocks != null && !systemPromptBlocks.isEmpty()) {
            var blocks = SystemPromptBlocksBuilder.buildSystemPromptBlocks(
                systemPromptBlocks, PromptCaching.getPromptCachingEnabled(modelName));
            for (var b : blocks) {
                system.add(JSON.convertValue(b, new com.fasterxml.jackson.core.type.TypeReference<>() {}));
            }
        }
        java.util.List<java.util.Map<String, Object>> toolSchemas = new java.util.ArrayList<>();
        if (tools != null) {
            for (var t : tools) {
                toolSchemas.add(JSON.convertValue(t, new com.fasterxml.jackson.core.type.TypeReference<>() {}));
            }
        }
        return new com.nexusai.application.agent.lsp.PromptCacheBreakDetection.PromptStateSnapshot(
            system, toolSchemas, querySource, modelName, null, false, null,
            java.util.List.of(), false, false, false, effortValue, null);
    }

    // ════════════════════════════════════════════════════════════════════
    // 内部累积器（SDK 事件 → AssistantMessage 映射中间态 · 迁移自 AnthropicProvider）
    // ════════════════════════════════════════════════════════════════════

    static class StreamState {
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        // [thinking-passthrough] thinking 块 signature 累积（流式 = signature_delta 事件，
        //   非流式 = block.signature）。Anthropic 协议要求 thinking 模式下继续工具调用时
        //   把上一轮 assistant 的 thinking 块（thinking + signature）原样回传，否则 400
        //   「The content[].thinking in the thinking mode must be passed back to the API」
        //   （第三方兼容端点按 tool_use id 恢复失败时）；真 Claude 还校验签名归属。
        //   CC original: claude.ts 流式分支 signature_delta → {type:'thinking',…,signature}。
        final StringBuilder signature = new StringBuilder();
        final Map<Integer, ToolCallAccumulator> toolCalls = new LinkedHashMap<>();
        int thinkingBlockIdx = -1;
        String finishReason = null;
        // [stream-integrity 对齐 CC claude.ts:2337-2364] 流完整性信号：
        //   sawMessageStart ≈ CC partialMessage；sawCompletedBlock ≈ CC newMessages.length>0
        //   （有 content block 完成 = 消息可成形 / 有可用产出）。
        boolean sawMessageStart = false;
        boolean sawCompletedBlock = false;
        // [D-4] 流式 request_id 头（CC claude.ts:1834 streamRequestId=result.request_id · req_xxx 格式，
        //   非 message id msg_xxx）· 透传到 AssistantMessage.requestId 供 invokingRequestId 归因。
        String requestId = null;
        long inputTokens = 0L;          // DEC-04 · message_start usage.input_tokens
        long cacheReadInputTokens = 0L;
        long cacheCreationInputTokens = 0L;
        long outputTokens = 0L;         // message_delta usage.output_tokens 最终覆盖
        // [OD-01 provider 接线] 累计 cache_deleted_input_tokens（微压缩 baseline/边界 delta 用）·
        //   CC microCompact.ts:374 / query.ts:874-878 从 lastAsst.message.usage 读取；SDK Usage 无
        //   等价访问器 → 经 usage.getAdditionalProperties() 解析（message_start，input 侧字段）。
        long cacheDeletedInputTokens = 0L;
        // [R32-06] 嵌套字段 · 只从 message_start usage 解析 (CC claude.ts:2947-2963 updateUsage,
        //   service_tier 恒取 message_start 值不随 delta 覆盖; BetaMessageDeltaUsage 缺 cache_creation)
        AgentUsage.ServerToolUse serverToolUse = null;
        String serviceTier = null;
        AgentUsage.CacheCreation cacheCreation = null;
        // [content-blocks] 按 content_block_start 的 index 记录块的到达顺序与类型
        //   （TreeMap 保升序）：text / thinking / tool_use。
        //   文本与思考按 index 分桶累积（多个 text 块不合并，顺序保留）。
        final TreeMap<Integer, String> blockTypes = new TreeMap<>();
        final Map<Integer, StringBuilder> textByIndex = new LinkedHashMap<>();
        final Map<Integer, StringBuilder> thinkingByIndex = new LinkedHashMap<>();
    }

    static class ToolCallAccumulator {
        int index;
        String id;
        String name;
        String args = "";

        ToolUseBlock toBlock() {
            JsonNode input;
            try {
                input = (args == null || args.isEmpty())
                    ? JSON.createObjectNode()
                    : JSON.readTree(args);
            } catch (Exception e) {
                // [_raw fail-loud 2026-09-04] arguments 非法 JSON → 记录（fail loud，见外层同款）
                log.warn("AnthropicSdkProvider.ToolCallAccumulator: tool_call arguments 非法 JSON"
                        + "（readTree 失败）name={} len={} err={} → _raw 兜底", name,
                    args == null ? 0 : args.length(), e.toString());
                var wrapper = JSON.createObjectNode();
                wrapper.put("_raw", args == null ? "" : args);
                input = wrapper;
            }
            return new ToolUseBlock(id, name, input);
        }

        boolean isComplete() {
            return id != null && !id.isEmpty()
                && name != null && !name.isEmpty();
        }
    }

    static AssistantMessage buildAssistantMessage(StreamState state) {
        List<ToolUseBlock> blocks = new ArrayList<>(state.toolCalls.size());
        for (ToolCallAccumulator acc : state.toolCalls.values()) {
            blocks.add(acc.toBlock());
        }
        String finishReason = state.finishReason == null ? "end_turn" : state.finishReason;
        // [ER-IMP-07] finishReason 归一化 · 对齐 CC claude.ts:2266-2292：
        //   max_tokens / model_context_window_exceeded → apiError='max_output_tokens'
        String apiError = ("max_tokens".equals(finishReason)
            || "model_context_window_exceeded".equals(finishReason))
            ? "max_output_tokens" : null;
        if (apiError != null && log.isDebugEnabled()) {
            log.debug("AnthropicSdkProvider finishReason 归一化: raw stop_reason={} → apiError={} · CC claude.ts:2266-2292",
                finishReason, apiError);
        }
        // [DEC-04] usage 全字段透传: input/output/cache_read/cache_creation + [R32-06] 嵌套 3 字段
        //   (server_tool_use/service_tier/cache_creation · CC agentToolUtils.ts:243-255)
        //   [OD-01 provider 接线] + 累计 cache_deleted_input_tokens（CC message.usage 顶层字段，
        //   microCompact.ts:374；非 agentToolResultSchema 7 子字段，经 AgentUsage 扩展承载）
        AgentUsage usage = usageOfState(state);   // [usage-gateway] 抽为单一事实源（中断/失败出口同映射）
        if (log.isDebugEnabled()) {
            log.debug("AnthropicSdkProvider 流式完成 usage: {} · CC finalizeAgentTool usage 透传 (agentToolUtils.ts:355)",
                usage);
        }
        if (log.isDebugEnabled()) {
            log.debug("AnthropicSdkProvider 流式产出 message requestId={} · CC AssistantMessage.requestId=streamRequestId(claude.ts:2201)",
                state.requestId);
        }
        // [content-blocks] 按 content_block_start 的 index 升序还原真实般到达顺序
        //   （工具应用与文本可交错；连续 text 合并交给渲染层，本处不合并）。
        java.util.List<com.nexusai.model.session.dto.ContentBlockDto> contentBlocks = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, String> e : state.blockTypes.entrySet()) {
            int idx = e.getKey();
            String kind = e.getValue();
            if ("text".equals(kind)) {
                StringBuilder sb = state.textByIndex.get(idx);
                String t = sb == null ? null : sb.toString();
                if (t != null && !t.isEmpty()) {
                    contentBlocks.add(com.nexusai.model.session.dto.ContentBlockDto.text(t, contentBlocks.size()));
                }
            } else if ("thinking".equals(kind)) {
                StringBuilder sb = state.thinkingByIndex.get(idx);
                String th = sb == null ? null : sb.toString();
                contentBlocks.add(com.nexusai.model.session.dto.ContentBlockDto.thinking(
                    th, state.signature.length() == 0 ? null : state.signature.toString(),
                    contentBlocks.size()));
            } else if ("tool_use".equals(kind)) {
                ToolCallAccumulator acc = state.toolCalls.get(idx);
                if (acc != null && acc.isComplete()) {
                    ToolUseBlock tb = acc.toBlock();
                    contentBlocks.add(com.nexusai.model.session.dto.ContentBlockDto.toolUse(
                        tb.id(), tb.name(), tb.input().toString(), contentBlocks.size()));
                }
            }
        }
        return new AssistantMessage(
            state.content.toString(),
            finishReason,
            blocks,
            state.reasoning.toString(),
            apiError,
            usage,
            state.requestId,
            state.signature.length() == 0 ? null : state.signature.toString(),
            contentBlocks
        );
    }

    /**
     * [usage-gateway] {@link StreamState} → {@link AgentUsage} 投影 · {@link #buildAssistantMessage}
     * 的 usage 单一事实源：正常完成（recordSettled）与中断/失败（record ABORTED/FAILED）三个出口
     * 共用同一映射，保证「结算快照」与「部分累积快照」同源同义（否则两处字段映射会各自漂移）。
     *
     * <p>嵌套 3 字段（server_tool_use / service_tier / cache_creation）只由 message_start 事件填充
     * （CC claude.ts:2947-2963 updateUsage），中断时若已过 message_start 亦随之带出。
     */
    static AgentUsage usageOfState(StreamState state) {
        return new AgentUsage(
            state.inputTokens, state.outputTokens,
            state.cacheCreationInputTokens, state.cacheReadInputTokens,
            state.serverToolUse, state.serviceTier, state.cacheCreation,
            "", List.of(), "standard", state.cacheDeletedInputTokens);
    }

    /**
     * [usage-gateway] 一次尝试结局的用量上报 · 来源按「是否真拿到 token 数值」判定（与
     * {@link LlmCallScope#recordSettled} 同一约定）：有值 → {@link UsageTokenSource#UPSTREAM}
     * （可与账单对账）；零值/空 → {@link AgentUsage#EMPTY} + {@link UsageTokenSource#UNKNOWN}
     * —— <b>绝不伪造估算值</b>（用户裁定：宁可标 UNKNOWN，也不填假数）。
     *
     * <p>WHY 单独抽出：中断 / 失败 / 结算三个出口共用同一判据，单点维护才不会三处漂移。
     *
     * @param scope 调用作用域（null / sink=null → {@link LlmCallScope#record} 内静默 no-op）
     * @param usage 该次尝试已累积的用量（可 null）
     * @param phase 尝试结局（ABORTED / FAILED；结算请直接用 {@link LlmCallScope#recordSettled}）
     */
    private static void recordAttempt(LlmCallScope scope, AgentUsage usage, LlmUsagePhase phase) {
        boolean hasTokens = usage != null && usage.totalTokens() > 0;
        LlmCallScope.record(scope, hasTokens ? usage : AgentUsage.EMPTY,
            hasTokens ? UsageTokenSource.UPSTREAM : UsageTokenSource.UNKNOWN, phase);
    }

    /**
     * [stream-integrity 2026-10-10] 流完整性检查 · 逐条对齐 CC claude.ts:2337-2364。
     *
     * <p><b>CC original（逐字摘录）</b>：
     * <pre>
     * // Detect when the stream completed without producing any assistant messages.
     * // This covers two proxy failure modes:
     * // 1. No events at all (!partialMessage): proxy returned 200 with non-SSE body
     * // 2. Partial events (partialMessage set but no content blocks completed AND
     * //    no stop_reason received): proxy returned message_start but stream ended
     * //    before content_block_stop and before message_delta with stop_reason
     * // Note: We must check stopReason to avoid false positives.
     * if (!partialMessage || (newMessages.length === 0 && !stopReason)) { … throw … }
     * </pre>
     *
     * <p><b>Java 映射</b>：{@code partialMessage} ≈ {@link StreamState#sawMessageStart}；
     * {@code newMessages.length > 0} ≈ {@link StreamState#sawCompletedBlock}（本仓单流单消息模型下，
     * 「有 content block 完成」即「消息可成形 / 有可用产出」）；{@code stopReason} ≈
     * {@link StreamState#finishReason}。命中 → doStream 抛 IOException → 既有「非流式回退 + 重试」
     * 链——与 CC {@code throw new Error('Stream ended without receiving any events')} →
     * non-streaming fallback（claude.ts:2353 comment 'triggering non-streaming fallback'）同构。
     *
     * <p><b>信任原则（对齐 CC 'We must check stopReason to avoid false positives'）</b>：
     * <ul>
     *   <li>见到 stop_reason 即视为合法完成（含合法空轮——如 structured output 的空响应）；</li>
     *   <li>有完成块即视为有可用产出（如工具块完成 → 参数可执行；即便随后流断也不判截断——
     *       与 CC newMessages&gt;0 放行一致）。</li>
     * </ul>
     *
     * <p>事故回放（sess-bf736cb3·8 条）：思考半句（块未闭合 → sawCompletedBlock=false）+
     * 无 message_delta（finishReason=null）→ 条件②命中 ✓。
     */
    static boolean streamLooksTruncated(StreamState state) {
        if (state == null) {
            return false;
        }
        // ① 无任何事件（连 message_start 都没有，CC !partialMessage）→ proxy 返回 200 非 SSE 类
        if (!state.sawMessageStart) {
            return true;
        }
        // ② 有 message_start、但无完成块、且未收到 stop_reason（CC 二条件 AND）→ 提前结束
        return !state.sawCompletedBlock && state.finishReason == null;
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("baseUrl is empty");
        }
        String u = baseUrl.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }
}
