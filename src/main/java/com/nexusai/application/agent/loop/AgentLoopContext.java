package com.nexusai.application.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mybatisflex.core.query.QueryWrapper;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.CommandLifecycleNotifier;
import com.nexusai.application.agent.attachment.AttachmentMessageDto;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.QuerySource;
import com.nexusai.application.agent.compact.CompactConstants;
import com.nexusai.application.agent.compact.AutoCompactor;
import com.nexusai.application.agent.compact.MicroCompactor;
import com.nexusai.application.agent.compact.CompactThresholdSystem;
import com.nexusai.application.agent.compact.PlanModeAttachments;
import com.nexusai.application.agent.compact.PlanProvider;
import com.nexusai.application.agent.compact.PlanProviderImpl;
import com.nexusai.application.agent.compact.ReactiveCompactor;
import com.nexusai.application.agent.compact.SnipCompactor;
import com.nexusai.application.agent.compact.ContextUsageCalculator;
import com.nexusai.application.agent.compact.TokenEstimator;
import com.nexusai.application.agent.AgentEvent;
import com.nexusai.application.agent.diff.TraceEvent;
import com.nexusai.application.agent.diff.TraceRecorder;
import com.nexusai.application.agent.agent.CwdResolution;
import com.nexusai.application.agent.api.PromptSuggestion;
import com.nexusai.application.agent.memory.AutoDreamConsolidator;
import com.nexusai.application.agent.memory.ExtractMemoriesAgent;
import com.nexusai.application.agent.memory.MemoryPrefetcher;
import com.nexusai.application.agent.memory.MemoryStorage;
import com.nexusai.application.agent.permission.InputSanitizer;
import com.nexusai.application.agent.permission.PermissionContextBuilder;
import com.nexusai.application.agent.permission.PermissionPipeline;
import com.nexusai.application.agent.permission.PermissionPrompter;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.PermissionResult;
import com.nexusai.application.agent.permission.ToolInputValidator;
import com.nexusai.application.agent.permission.ToolPermissionContext;
import com.nexusai.application.agent.permission.ToolPermissionGate;
import com.nexusai.application.agent.permission.hook.AsyncHookRegistry;
import com.nexusai.application.agent.permission.hook.HookJSONOutput;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.permission.hook.HookSpecificOutput;
import com.nexusai.application.agent.subagent.ForkSubagentMessages;
import com.nexusai.application.agent.subagent.createSubagentContext.AgentOptions;
import com.nexusai.application.agent.query.QueryConfig;
import com.nexusai.application.agent.query.TokenBudgetChecker;
import com.nexusai.application.agent.query.ToolUseSummaryGenerator;
import com.nexusai.application.agent.recovery.MaxTokensHandler;
import com.nexusai.application.agent.recovery.TransientErrorHandler;
import com.nexusai.application.agent.skill.SkillCatalog;
import com.nexusai.application.agent.skill.SkillDiscoveryPrefetch;
import com.nexusai.application.agent.skillsearch.SkillSearchPrefetch;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.QueueEventPublisher;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.Task;
import com.nexusai.application.agent.tasks.TaskService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.telemetry.Telemetry;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.AgentUsage;
import com.nexusai.application.agent.tool.ContentReplacementState;
import com.nexusai.application.agent.tool.StreamingToolExecutor;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.tool.ToolDecisionInfo;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.tool.ToolResultApplier;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.AgentToolConstants;
import com.nexusai.application.agent.tool.ToolNameConstants;
import com.nexusai.domain.mcp.McpServerService;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmProvider.ChatRequestOptions.ThinkingConfig;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ModelNameResolver;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import com.nexusai.repository.provider.entity.ModelRecord;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * [H7-arch Phase 5 P1] loop 基础设施依赖容器 · 不可变 record。
 *
 * <p><b>WHY 存在</b>: 原 loop 主体通过 {@code carrier.xxx}（LlmAgentLoop 实例）访问
 * 基础设施 bean。Phase 5 目标 ②（deps getter 真抽象）+ ④（删 carrier 模型）要求 loop 成为
 * 纯函数——基础设施作为不可变 context 显式传入。本 record 收敛 26 个基础设施字段 +
 * 3 个 feature-gated 组件（{@link #reactiveCompactor()} / {@link #contextCollapse()} /
 * {@link #skillDiscoveryPrefetch()}）+ {@link #featureFlags()}，与
 * {@link LoopDeps}（窄 IO）+ {@link com.nexusai.application.agent.tool.ToolUseContext}
 * （per-call 隔离输入）构成三载体模型，对齐 CC {@code query.ts} 的
 * {@code params}（窄 deps 注入 + toolUseContext 隔离 + 模块级基础设施）。
 *
 * <p><b>[H7-arch Phase 5-2 P3 D5] 组件扩展 32 → 37</b>: 新增 4 个内聚组件（3 个嵌套 holder
 * record + {@link PermissionContextBuilder}）承载原 LlmAgentLoop 实例字段（供
 * {@link #buildStreamingExecutor} / {@link #handleToolCallsTurn} P3-⑤ 消费）+ 1 个
 * 会话级可变状态容器 {@link LoopSessionState}（18 个轻方法 static 化后 per-run 可变状态
 * 的唯一载体）。{@code toLoopContext()} 与 {@link AgentLoopContextFactory} 负责装配。
 *
 * <p><b>P3-① + P3-⑤ static 化</b>: 原 {@code Behaviors} 门面（已删除）全部方法提升为本 record 的
 * static 方法（首参 {@code AgentLoopContext ctx}），loop 主体直接调用。两个重方法
 * （buildStreamingExecutor / handleToolCallsTurn）经 P3-⑤ base-TUC 线程化后 static 化
 * （工具来源 = per-turn TUC 的 {@code availableTools()}）。
 *
 * <p><b>三载体分工</b>:
 * <ol>
 *   <li>{@link LoopDeps} — IO 行为（callModel/microcompact/autocompact/uuid + 事件发射），可注入 fake</li>
 *   <li>{@link AgentLoopContext} — 基础设施 bean 引用（共享），不可变</li>
 *   <li>{@link com.nexusai.application.agent.tool.ToolUseContext} — per-call 隔离输入
 *       （availableTools/abortController/queryTracking），已有</li>
 * </ol>
 *
 * <p><b>可空语义</b>: 基础设施字段可空，对齐 {@code @Autowired(required=false)}
 * 容错（无 bean 场景 loop 走老路径跳过）。唯一特例：{@link #sessionState()} 在 compact ctor
 * 中 null → 新建（等价每次 queryLoop 全新 per-run 会话状态，对齐 LlmAgentLoop 原型实例字段
 * 初始化——这是"不得静默 null 兜底"的文档化例外：提供等价初始状态而非置空）。
 */
public record AgentLoopContext(
        ToolRegistry toolRegistry,
        HookRegistry hookRegistry,
        McpServerService mcpServerService,
        NotificationQueue notificationQueue,
        CommandLifecycleNotifier commandLifecycleNotifier,
        SkillCatalog skillCatalog,
        MemoryPrefetcher memoryPrefetcher,
        MemoryStorage memoryStorage,
        TokenBudgetChecker tokenBudgetChecker,
        QueryConfig queryConfig,
        LlmProviderFactory llmProviderFactory,
        TransientErrorHandler transientErrorHandler,
        MaxTokensHandler maxTokensHandler,
        ExtractMemoriesAgent extractMemoriesAgent,
        AutoDreamConsolidator autoDreamConsolidator,
        SimpMessagingTemplate wsTemplate,
        String streamTopic,
        String streamSessionId,
        String streamUserMessageId,
        FeatureFlags featureFlags,
        ReactiveCompactor reactiveCompactor,
        ContextCollapse contextCollapse,
        SkillDiscoveryPrefetch skillDiscoveryPrefetch,
        // [C-30] skill-search 预取模块 · 并行 skillDiscoveryPrefetch 模式（未来结构归宿；CC 源缺失 → 生产无 bean）
        SkillSearchPrefetch skillSearchPrefetch,
        ToolUseSummaryGenerator toolUseSummaryGenerator,
        // [H7-arch Phase 5-2 P3 D5] 新增 5 组件（4 个 holder / builder + 1 个会话级状态容器）
        ToolExecutionBeans toolExecutionBeans,
        TokenBudgetBeans tokenBudgetBeans,
        EventBridge eventBridge,
        PermissionContextBuilder permissionContextBuilder,
        // [H6-FIX] PromptSuggestion 注入点（@Autowired(required=false) 模式，无 bean 时 null → stop 路径
        // executePromptSuggestion 显式跳过，不再用静态 no-op 假触发 —— CHANGELOG 0.2.29 H6-2）
        PromptSuggestion promptSuggestion,
        LoopSessionState sessionState,
        // [IMP-M-P2-4] claudemd 引擎（getClaudeMds · 对齐 CC claudemd.ts；FIX-CL 删 claudemd 侧 prepend
        // 双轨，前置渲染走本类 prependUserContext）。可空：null → loop 跳过 claudeMd 注入（无 bean 容错）。
        com.nexusai.application.agent.context.ClaudemdEngine claudemdEngine,
        // [RV14B-WIRE-04] 共享配置解析器 · Haiku 站点解析真实 (config, providerType)。
        //   可空：测试 / 无 Spring 场景 → null → 站点 warn+skip（不落 mock）。
        com.nexusai.infra.llm.ModelConfigResolver modelConfigResolver,
        // [OPD-TS-22 · WF3-01] SDK 事件队列（进程级单例）· turn 顶部 drain 出站 /topic/tasks。
        //   可空：非 Spring fallback（buildMainLoopContext 用 32 参 compat ctor 置 null）→ 跳过 SDK 出站。
        SdkEventQueue sdkEventQueue,
        // [queue-first] 排队出站事件发布器 · mid-turn drain 消费 busy-queued 后推 queue.drained
        //   （前端排队框移除该行）。可空：非 Spring fallback（buildMainLoopContext 用 32 参 compat
        //   ctor 置 null）→ 跳过排队事件出站（CronIdleExecutor 路径经其自身字段注入，不受影响）。
        QueueEventPublisher queueEventPublisher,
        // [V-TOK] 模型计费纯函数（DeepSeek 双档 · 元/百万 tokens）· static loop() 每 message_delta
        //   经 ctx 取用折算 cost 进 AgentState 会话累计（LlmAgentLoop E2/E3）。可空：非 Spring
        //   fallback / 单测 → null → 仅累计 input tokens，cost/桶跳过。
        com.nexusai.application.agent.cost.ModelCostCalculator modelCostCalculator,
        // [G1 接线] micro 压缩器 · 子代理/fork/hook 三路的来源（三者 ctx 均出自同一
        //   AgentLoopContextFactory，故只需工厂装配一次）。形参优先：3/4/8 参 queryLoop 重载传
        //   null 且 TestContexts 经 compat ctor 置 null ⇒ 既有单测行为逐字不变；工厂路径非 null
        //   ⇒ 子代理 s08 自动压缩链可用。
        MicroCompactor microCompactor,
        // [G1 接线] auto 压缩器 · 同 microCompactor。接线后 loop 内 rcOwnsBlocking /
        //   collapseOwnsBlocking 的 `autoCompactor != null` 生产恒真 ⇒ 与 CC query.ts:633 的全局
        //   isAutoCompactEnabled() 行为等价（子代理不再被 blocking 预检硬退）。测试路径仍 null ⇒ 保持 null-safe。
        AutoCompactor autoCompactor,
        // [goal V253] 目标（/goal）服务 · 对齐 CC claude.exe v2.1.212 的 goal 机制。
        //   loop() 是 static 方法，拿不到 LlmAgentLoop 的实例字段 ⇒ 经 ctx 传递。
        //
        //   <p><b>WHY 存 ObjectProvider 而不是实例</b>：GoalService 依赖 SessionService，
        //   而 SessionService → ChatService → … → AgentLoopContextFactory → 本 record
        //   ⇒ 直接持实例会形成 Spring 启动期循环依赖
        //   （「Relying upon circular references is discouraged and they are prohibited by default」）。
        //   ⇒ 存 provider，运行时 getIfAvailable() 懒解析。
        //   可空：未接线 / 单测 → null ⇒ 目标机制整体不生效（老路径行为不变）。
        org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.goal.GoalService> goalServiceProvider,
        // [goal V253] 任务框架服务 · 「该会话是否还有未完成后台工作」的探针
        //   （TaskFrameworkService.hasPendingBackgroundWork）。同款懒解析理由（它在同一条深链上）。
        //   可空：未接线 → 跳过门控（等价「无后台工作」，评估照常进行）。
        org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.tasks.TaskFrameworkService> taskFrameworkServiceProvider
) {

    /** [goal V253] 目标服务（懒解析；未接线 → null ⇒ 目标机制不生效）。 */
    public com.nexusai.application.agent.goal.GoalService goalService() {
        return goalServiceProvider == null ? null : goalServiceProvider.getIfAvailable();
    }

    /** [goal V253] 任务框架服务（懒解析；未接线 → null ⇒ 跳过后台门控）。 */
    public com.nexusai.application.agent.tasks.TaskFrameworkService taskFrameworkService() {
        return taskFrameworkServiceProvider == null ? null : taskFrameworkServiceProvider.getIfAvailable();
    }
    private static final Logger log = LoggerFactory.getLogger(AgentLoopContext.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    // ── 常量（原 LlmAgentLoop 私有常量复制，static 化后独立于实例）──
    private static final int DEFAULT_TOKEN_BUDGET = 180_000;
    private static final int ANT_TOKEN_BUDGET = 8_000;
    private static final int FALLBACK_TOKEN_BUDGET = 200_000;
    /** [H7-arch Phase 5 P4 C1] blocking-limit 缓冲 · 对齐 CC autoCompact.ts:65 MANUAL_COMPACT_BUFFER_TOKENS=3_000。 */
    private static final int MANUAL_COMPACT_BUFFER_TOKENS = 3_000;
    /** s05-P1-3: reminder 文本 · 逐字对齐 CC utils/messages.ts:3668。 */
    private static final String TODO_REMINDER_TEXT =
        "The TodoWrite tool hasn't been used recently. If you're working on tasks that would "
      + "benefit from tracking progress, consider using the TodoWrite tool to track progress. "
      + "Also consider cleaning up the todo list if has become stale and no longer matches what "
      + "you are working on. Only use it if it's relevant to the current work. This is just a "
      + "gentle reminder - ignore if not applicable. Make sure that you NEVER mention this "
      + "reminder to the user\n";

    // record compact ctor：唯一特殊处理是 sessionState null → 新建（文档化例外，见类 javadoc）。
    // 基础设施字段为单例引用，无需防御性 copy（record 本身不可变）。
    public AgentLoopContext {
        if (sessionState == null) {
            sessionState = new LoopSessionState();
        }
    }

    /**
     * [RV14B-WIRE-04] 32 参兼容构造器 · modelConfigResolver 默认 null（测试 / 非 Spring 场景 →
     * 站点 warn+skip 不落 mock）。生产经 {@link AgentLoopContextFactory} 用 34 参 canonical ctor 注入 resolver。
     */
    public AgentLoopContext(
            ToolRegistry toolRegistry,
            HookRegistry hookRegistry,
            McpServerService mcpServerService,
            NotificationQueue notificationQueue,
            CommandLifecycleNotifier commandLifecycleNotifier,
            SkillCatalog skillCatalog,
            MemoryPrefetcher memoryPrefetcher,
            MemoryStorage memoryStorage,
            TokenBudgetChecker tokenBudgetChecker,
            QueryConfig queryConfig,
            LlmProviderFactory llmProviderFactory,
            TransientErrorHandler transientErrorHandler,
            MaxTokensHandler maxTokensHandler,
            ExtractMemoriesAgent extractMemoriesAgent,
            AutoDreamConsolidator autoDreamConsolidator,
            SimpMessagingTemplate wsTemplate,
            String streamTopic,
            String streamSessionId,
            String streamUserMessageId,
            FeatureFlags featureFlags,
            ReactiveCompactor reactiveCompactor,
            ContextCollapse contextCollapse,
            SkillDiscoveryPrefetch skillDiscoveryPrefetch,
            SkillSearchPrefetch skillSearchPrefetch,
            ToolUseSummaryGenerator toolUseSummaryGenerator,
            ToolExecutionBeans toolExecutionBeans,
            TokenBudgetBeans tokenBudgetBeans,
            EventBridge eventBridge,
            PermissionContextBuilder permissionContextBuilder,
            PromptSuggestion promptSuggestion,
            LoopSessionState sessionState,
            com.nexusai.application.agent.context.ClaudemdEngine claudemdEngine) {
        this(toolRegistry, hookRegistry, mcpServerService,
            notificationQueue, commandLifecycleNotifier,
            skillCatalog, memoryPrefetcher, memoryStorage, tokenBudgetChecker,
            queryConfig, llmProviderFactory,
            transientErrorHandler, maxTokensHandler,
            extractMemoriesAgent, autoDreamConsolidator, wsTemplate, streamTopic,
            streamSessionId, streamUserMessageId,
            featureFlags, reactiveCompactor, contextCollapse, skillDiscoveryPrefetch,
            skillSearchPrefetch, toolUseSummaryGenerator,
            toolExecutionBeans, tokenBudgetBeans, eventBridge, permissionContextBuilder,
            promptSuggestion, sessionState, claudemdEngine,
            null, // modelConfigResolver（32 参 compat 不传 → null）
            null, // sdkEventQueue（32 参 compat 不传 → null · 非 Spring fallback 跳过 SDK 出站）
            null, // queueEventPublisher（32 参 compat 不传 → null · 非 Spring fallback 跳过排队事件出站）
            null, // modelCostCalculator（32 参 compat 不传 → null · 非 Spring 单测跳过计费累计）
            null, // [G1] microCompactor（32 参 compat 不传 → null · 无压缩器，行为同接线前）
            null, // [G1] autoCompactor（32 参 compat 不传 → null · 无压缩器，行为同接线前）
            null, // [goal V253] goalServiceProvider（compat 不传 → null · 目标机制不生效）
            null); // [goal V253] taskFrameworkServiceProvider（compat 不传 → null · 跳过后台门控）
    }

    /**
     * [goal V253] 35 参兼容构造器 · 承接「加了 goalService / taskFrameworkService 之前」的
     * canonical 调用形态（goalService / taskFrameworkService 默认 null）。
     *
     * <p>WHY 需要它：{@code AgentLoopContext} 是 record，全仓 **55 处构造点 / 48 个文件**
     * （生产 2 + 测试 53）。直接加字段会让这 55 处全部编译失败 ⇒ 用转发构造器承接，
     * 既有调用点零改动（与 {@code GenericHook.HookResult} 的 18 参转发构造器同款做法）。
     */
    public AgentLoopContext(
            ToolRegistry toolRegistry,
            HookRegistry hookRegistry,
            McpServerService mcpServerService,
            NotificationQueue notificationQueue,
            CommandLifecycleNotifier commandLifecycleNotifier,
            SkillCatalog skillCatalog,
            MemoryPrefetcher memoryPrefetcher,
            MemoryStorage memoryStorage,
            TokenBudgetChecker tokenBudgetChecker,
            QueryConfig queryConfig,
            LlmProviderFactory llmProviderFactory,
            TransientErrorHandler transientErrorHandler,
            MaxTokensHandler maxTokensHandler,
            ExtractMemoriesAgent extractMemoriesAgent,
            AutoDreamConsolidator autoDreamConsolidator,
            SimpMessagingTemplate wsTemplate,
            String streamTopic,
            String streamSessionId,
            String streamUserMessageId,
            FeatureFlags featureFlags,
            ReactiveCompactor reactiveCompactor,
            ContextCollapse contextCollapse,
            SkillDiscoveryPrefetch skillDiscoveryPrefetch,
            SkillSearchPrefetch skillSearchPrefetch,
            ToolUseSummaryGenerator toolUseSummaryGenerator,
            ToolExecutionBeans toolExecutionBeans,
            TokenBudgetBeans tokenBudgetBeans,
            EventBridge eventBridge,
            PermissionContextBuilder permissionContextBuilder,
            PromptSuggestion promptSuggestion,
            LoopSessionState sessionState,
            com.nexusai.application.agent.context.ClaudemdEngine claudemdEngine,
            com.nexusai.infra.llm.ModelConfigResolver modelConfigResolver,
            SdkEventQueue sdkEventQueue,
            QueueEventPublisher queueEventPublisher,
            com.nexusai.application.agent.cost.ModelCostCalculator modelCostCalculator,
            MicroCompactor microCompactor,
            AutoCompactor autoCompactor) {
        this(toolRegistry, hookRegistry, mcpServerService,
            notificationQueue, commandLifecycleNotifier,
            skillCatalog, memoryPrefetcher, memoryStorage, tokenBudgetChecker,
            queryConfig, llmProviderFactory,
            transientErrorHandler, maxTokensHandler,
            extractMemoriesAgent, autoDreamConsolidator, wsTemplate, streamTopic,
            streamSessionId, streamUserMessageId,
            featureFlags, reactiveCompactor, contextCollapse, skillDiscoveryPrefetch,
            skillSearchPrefetch, toolUseSummaryGenerator,
            toolExecutionBeans, tokenBudgetBeans, eventBridge, permissionContextBuilder,
            promptSuggestion, sessionState, claudemdEngine,
            modelConfigResolver, sdkEventQueue, queueEventPublisher,
            modelCostCalculator, microCompactor, autoCompactor,
            null, // [goal V253] goalServiceProvider（35 参 compat 不传 → null）
            null); // [goal V253] taskFrameworkServiceProvider（35 参 compat 不传 → null）
    }
    // [IMP-15] max_output_tokens 接线 · 对齐 CC claude.ts getMaxOutputTokensForModel + query.ts max_output_tokens_escalate
    // ════════════════════════════════════════════════════════════════════

    /**
     * [IMP-15] 按模型解析 maxOutputTokens · 对齐 CC {@code services/api/claude.ts:3399-3419
     * getMaxOutputTokensForModel}（完整解析：模型族 default + tengu_otk_slot_v1 cap +
     * CLAUDE_CODE_MAX_OUTPUT_TOKENS env override）。
     *
     * <p>[G-18] <b>单源委托</b> {@link com.nexusai.infra.llm.AnthropicSdkProvider#resolveMaxOutputTokensForModel(String)}
     * （DB 优先 models.max_tokens → CC 家族表回落，请求体/压缩链/恢复错误信息同源）。
     * 供 loop 恢复层 / 测试统一取模型解析值，避免各侧自建简化表（D-29 双实现漂移防线）。
     *
     * @param model 模型名
     * @return max_tokens 默认值
     */
    public static int getMaxOutputTokensForModel(String model) {
        // [G-18] 单源：DB 优先 → CC 家族表回落（恢复错误信息需反映请求体实际下发的 max_tokens，
        //   buildMessageParams 现为 DB 优先，家族表仅回落）
        return com.nexusai.infra.llm.AnthropicSdkProvider.resolveMaxOutputTokensForModel(model);
    }

    /**
     * [IMP-15] max_output_tokens 恢复接线 · 计算下一轮请求的 max_tokens · 对齐 CC query.ts:1213
     * {@code maxOutputTokensOverride: ESCALATED_MAX_TOKENS}。
     *
     * <p><b>WHY</b>: 升级后（override 非 null，CC query.ts:1201 maxOutputTokensOverride !==
     * undefined），下一请求必须携带该 override 值（DRIFT-10：旧实现只置标志、provider body
     * 恒 4096，升级值从未到达 API）。本方法收敛"override 非 null 取 override / 否则按模型解析"
     * 的接线决策。
     *
     * <p><b>[ER-IMP-07 / DC-22]</b>：升级信号从 RecoveryState.hasEscalated 粘性字段改为
     * {@code maxOutputTokensOverride} 参数（CC query.ts:1201 override===undefined re-arm）。
     *
     * @param model                   当前模型名
     * @param maxOutputTokensOverride 上一请求携带的 max_tokens 覆盖（CC query.ts:1213；null=未升级按模型解析）
     * @return 下一请求的 max_tokens
     */
    public static int resolveRecoveryMaxTokens(String model, Integer maxOutputTokensOverride) {
        if (maxOutputTokensOverride != null) {
            if (log.isInfoEnabled()) {
                log.info("AgentLoopContext max_output_tokens 接线: override 已设 → 下一请求 max_tokens={} · CC query.ts:1213",
                    maxOutputTokensOverride);
            }
            return maxOutputTokensOverride;
        }
        return getMaxOutputTokensForModel(model);
    }

    // ════════════════════════════════════════════════════════════════════
    // [H7-arch Phase 5-2 P3 D5] 嵌套 holder record
    // ════════════════════════════════════════════════════════════════════

    /**
     * [D5] 工具执行 beans · 供 buildStreamingExecutor / handleToolCallsTurn 使用
     * （P3-⑤ 才消费；本任务仅装配进 ctx）。
     */
    public record ToolExecutionBeans(
            Telemetry telemetry,
            ToolPermissionGate permissionGate,
            PermissionPipeline permissionPipeline,
            PermissionPrompter permissionPrompter,
            InputSanitizer inputSanitizer,
            ToolInputValidator inputValidator,
            boolean transcriptClassifierEnabled,
            // [H8 v2 补全 H8-GAP-1] Bash sandbox 管理器 · 透传给 StreamingToolExecutor →
            //   HookPermissionResolver.checkRuleBasedPermissions 的 sandbox auto-allow (CC permissions.ts:1186-1205)
            com.nexusai.application.agent.permission.sandbox.SandboxManager sandboxManager,
            // [canUseTool v2] Ask 分发链三 handler · 生产接线 (gate createSpringBean 6 参重载)
            com.nexusai.application.agent.permission.CoordinatorPermissionHandler coordinatorHandler,
            com.nexusai.application.agent.permission.SwarmWorkerPermissionHandler swarmWorkerHandler,
            com.nexusai.application.agent.permission.InteractiveHandler interactiveHandler,
            // [U6-A1] BASH_CLASSIFIER 特性开关 · 投机竞速门控 (gate fallback 路径透传,
            //   feature 恒 false → 竞速恒跳过回落 interactive)
            com.nexusai.application.agent.permission.BashClassifierFeature bashClassifierFeature,
            // [Hook v2.1.325] Stop/SubagentStop session_crons 数据源（可空）
            com.nexusai.domain.schedule.ScheduleService scheduleService) {
        /** 兼容构造器 · 旧 12 参调用点 scheduleService=null。 */
        public ToolExecutionBeans(Telemetry telemetry, ToolPermissionGate permissionGate,
                                  PermissionPipeline permissionPipeline, PermissionPrompter permissionPrompter,
                                  InputSanitizer inputSanitizer, ToolInputValidator inputValidator,
                                  boolean transcriptClassifierEnabled,
                                  com.nexusai.application.agent.permission.sandbox.SandboxManager sandboxManager,
                                  com.nexusai.application.agent.permission.CoordinatorPermissionHandler coordinatorHandler,
                                  com.nexusai.application.agent.permission.SwarmWorkerPermissionHandler swarmWorkerHandler,
                                  com.nexusai.application.agent.permission.InteractiveHandler interactiveHandler,
                                  com.nexusai.application.agent.permission.BashClassifierFeature bashClassifierFeature) {
            this(telemetry, permissionGate, permissionPipeline, permissionPrompter, inputSanitizer,
                inputValidator, transcriptClassifierEnabled, sandboxManager, coordinatorHandler,
                swarmWorkerHandler, interactiveHandler, bashClassifierFeature, null);
        }
    }

    /**
     * [D5] token 预算 beans · 供 estimateTurnTokens / estimateMessagesTokens /
     * computeBudgetFromGates 使用。ModelMapper/ProviderMapper 是 MyBatis mapper 接口。
     */
    public record TokenBudgetBeans(
            TokenEstimator tokenEstimator,
            ModelMapper modelMapper,
            ProviderMapper providerMapper) {}

    /**
     * [D5] 事件桥 · 供 publishEvent / traceEmit 使用。
     *
     * <p><b>override 通道</b>: {@link #overridePublisher()} 捕获 {@code LlmAgentLoop}
     * 的 {@code overrideEventPublisher}（VerifyChatController.setEventPublisher 注入）。
     * 由于 toLoopContext() 在 queryLoop 入口（run() 完成 setEventPublisher 之后）构建 ctx，
     * 捕获即生效，无需可变 setter（record 不可变）。主 publisher null 时回落 override。
     */
    public record EventBridge(
            ApplicationEventPublisher publisher,
            TraceRecorder traceRecorder,
            ApplicationEventPublisher overridePublisher) {}

    /**
     * [D5] loop 会话级可变状态容器 · 18 个轻方法 static 化后 per-run 可变状态的唯一载体。
     *
     * <p><b>WHY</b>: AgentLoopContext 是不可变 record（final 引用），但这些引用指向的对象
     * 本身可变（ConcurrentHashMap / AtomicBoolean / ContentReplacementState）。原 LlmAgentLoop
     * 原型实例字段（sentSkillNames / todoReminderCache /
     * contentReplacementState 等）经 {@code toLoopContext()} 注入本容器（集合引用共享，
     * 标量拷贝），使 static 方法可读/写 per-run 状态而无需 LlmAgentLoop 实例。
     *
     * <p><b>生命周期</b>: ctx 每次 queryLoop 调用创建一次（MainLoopDeps.context() →
     * toLoopContext()），等价 LlmAgentLoop 原型实例每 run 全新字段。P3-③ factory 接入后由
     * factory 每 session 创建全新实例。
     */
    public static final class LoopSessionState {

        /** [bg-wait-hint Layer-1] doRun(实例) 暂存的"后台任务运行中勿轮询"提示；static loop 首轮消费一次后清空。 */
        private volatile String pendingBgWaitHint;

        public void setPendingBgWaitHint(String hint) {
            this.pendingBgWaitHint = hint;
        }

        public String takePendingBgWaitHint() {
            String h = this.pendingBgWaitHint;
            this.pendingBgWaitHint = null;
            return h;
        }

        /**
         * workspaceDir 默认解析 · <b>无会话兜底</b>（{@code CwdResolution.getOriginalCwdLayerForNonSession()}
         * = 归一化进程 {@code user.dir}）。
         *
         * <p>[F1 2026-09-16] 原 javadoc 以「CC subagent transcript 锚
         * {@code getProjectDir(getOriginalCwd())}（sessionStorage.ts:202-205）」为由解释本默认值 ——
         * 该理由<b>已不成立</b>：transcript 锚已迁至稳定槽 {@code SessionStorage.sessionProjectRoot}
         * （= {@link CwdResolution#getProjectRoot}），不再取 originalCwd 层。本方法取的是
         * {@link CwdResolution#getOriginalCwdLayerForNonSession()}（<b>无会话命名出口</b>），
         * 与 transcript 锚无隶属关系（二者只在「确无会话」时同为 {@code user.dir}）。
         *
         * <p>[批 3c] 显式传 {@code null} = <b>本处无会话来源</b>：唯一调用点是本类字段初始化
         * （{@code private Path workspaceDir = Path.of(resolveDefaultWorkspaceDir())}，静态方法，
         * 实例构造期）→ 无 sessionId 形参/字段可穿透。生产路径由工厂
         * {@code AgentLoopContextFactory.freshSession(projectRoot, sessionId)}（同包，已改为显式
         * sessionId 入参）显式 {@code setWorkspaceDir} 覆盖，本默认值只在直接 new
         * LoopSessionState（测试/非 Spring）时生效 → CwdResolution 回落 user.dir，与旧实现
         * （构造线程无 MDC）行为零变化。
         */
        private static String resolveDefaultWorkspaceDir() {
            String cwd = CwdResolution.getOriginalCwdLayerForNonSession();
            return cwd != null && !cwd.isBlank() ? cwd : System.getProperty("user.dir", ".");
        }

        /**
         * [P1-10·skill-listing-cc-align 降级为遗留] per-run 已发送 skill name 集合。
         *
         * <p><b>2026-09-10 起</b>：真正的 skill_listing 去重状态已迁至进程级
         * {@link com.nexusai.application.agent.skill.SkillListingSentRegistry}（键 sessionId+agentKey，跨 run 存活）。
         * 本字段不再被注入逻辑消费，保留原因：① {@code AgentLoopContextFactory.build()} 仍把它注册进
         * {@link com.nexusai.application.agent.skill.SkillChangeDetector} 静态表，使 skill 文件变更时
         * {@code resetSentSkillNames()} 的「清全部已注册 sentSkillNames」契约在测试中可验证；
         * ② 既有测试（SkillChangeDetectorTest / AgentLoopContextFactoryTest）直接读写本字段。
         */
        private ConcurrentHashMap<String, Set<String>> sentSkillNames = new ConcurrentHashMap<>();
        /**
         * [P1-10·skill-listing-cc-align 降级为遗留] 旧 resume suppress latch（per-run）。
         *
         * <p><b>2026-09-10 起</b>：resume 抑制由 {@code SkillListingSentRegistry} 的 initialized 标记决定
         * （resume 且未 initialized → 抑制），本 latch 不再被注入逻辑消费。保留原因：① 同上被工厂注册进
         * {@code SkillChangeDetector} 静态表；② {@code PostCompactAttachmentRestorer.restoreSkillStateFromMessages}
         * 仍在检测到转录 skill_listing 附件时置真（对齐 CC conversationRecovery 的 suppress 钩子），
         * LlmAgentLoopResumeRestoreEntryTest 断言该置真行为。
         */
        private AtomicBoolean suppressNextSkillListing = new AtomicBoolean(false);
        /** [R27-8] todo reminder 文本 memoization 缓存。 */
        private ConcurrentHashMap<String, String> todoReminderCache = new ConcurrentHashMap<>();
        /** s05-P1-3: todo reminder 配置（默认 CC 值 10/10，可配置）。 */
        private LlmAgentLoop.TodoReminderConfig todoReminderConfig = LlmAgentLoop.TodoReminderConfig.DEFAULT;
        /**
         * [P2] task reminder 遗留总开关 · 默认 false。CTX-02 起不再作为唯一门：实际门控 =
         * DB task_reminder_enabled（{@link #promptAlignSettingsResolver} 实时读源，null 回落
         * {@link TaskSystemConfig#isTodoV2Enabled()} 交互会话默认开；对齐 CC messages.ts:3681）。
         * 本字段保留仅为兼容 setEnableTaskReminder/初始化路径，注入侧已不消费（静态
         * maybeInjectTaskReminder/computeTaskReminderAttachments 均走 DB/fallback 门控公式）。
         */
        private boolean enableTaskReminder = false;
        /** [P2] task reminder 配置（默认 CC 值 10/10，可配置）。 */
        private LlmAgentLoop.TaskReminderConfig taskReminderConfig = LlmAgentLoop.TaskReminderConfig.DEFAULT;
        /** [P2] 自上次 task 管理调用起的 assistant turn 数（仅日志契约）。 */
        private int turnsSinceLastTaskManagement = 0;
        /** [P2] 自上次 task_reminder 注入起的 assistant turn 数（仅日志契约）。 */
        private int turnsSinceLastTaskReminder = 0;
        /** [P2] Task service（Spring bean · null 时 listTasks 降级空列表）。 */
        private TaskService taskService;
        /**
         * [attach-busy-resolve 2026-09-18] 附件表统一 contentId 解析（Spring bean · 同
         * {@link #taskService} 范式：bean 引用随 per-run 容器下传，使 static 方法无需 LlmAgentLoop 实例）。
         *
         * <p><b>用途</b>：mid-turn drain 消费 busy-queued 携附件时，为 contentId 通道的媒体/大图附件
         * 拼「真实落盘路径」说明（{@code buildMediaAttachmentNotes} / {@code buildLargeImagePathNotes}
         * 的 ②号通道）；{@code doRun} 实例字段 {@code this.attachmentService} 到不了 static drain。
         * null（非 Spring 单测 / 工厂未接线）→ 同既有语义：仅 path 直读通道可用。
         */
        private com.nexusai.domain.session.AttachmentService attachmentService;
        /**
         * [attach-busy-resolve 2026-09-18] 媒体（video/audio/file）附件存储（Spring bean · 同上范式）。
         *
         * <p><b>用途</b>：mid-turn drain 消费 busy-queued 携媒体附件时，附件表未命中 → 回退 store 记录
         * 拼路径说明（{@code buildMediaAttachmentNotes} ③号通道）。null → 该回退通道跳过。
         */
        private com.nexusai.application.agent.attachment.MediaAttachmentStore mediaAttachmentStore;
        /**
         * [prompt-align CTX-02] settings 门控实时读源（DB task_reminder_enabled）· 对齐 taskService
         * 字段范式（同 :398 邻域）。null = 无 resolver（非 Spring / 工厂未接线）→ task_reminder
         * 门控回落 {@link TaskSystemConfig#isTodoV2Enabled()}（MDC isInteractive 会话感知）。
         */
        private com.nexusai.application.agent.prompt.PromptAlignSettingsResolver promptAlignSettingsResolver;
        /** [R28-3] per-conversation content replacement state。 */
        private ContentReplacementState contentReplacementState = ContentReplacementState.create();
        /** workspace dir · 默认 user.dir；测试可覆盖。
         *
         *  <p>cwd-align-ext：默认取 {@code CwdResolution.getOriginalCwdLayerForNonSession()}
         *  （<b>无会话命名出口</b> = 归一化进程 user.dir），空/空白再回落 raw user.dir
         *  （方案 1，零行为变化）。
         *  [F1 2026-09-16] 原注称「CC subagent transcript 锚 getProjectDir(getOriginalCwd())
         *  sessionStorage.ts:202-205」—— <b>已不成立</b>：transcript 锚 = 稳定槽
         *  {@code SessionStorage.sessionProjectRoot}（= {@code CwdResolution.getProjectRoot}），
         *  本默认值与 transcript 锚无关。 */
        private Path workspaceDir = Path.of(resolveDefaultWorkspaceDir());
        /**
         * [批 4b-2] 本 run 的<b>显式项目锚</b>（该回合的项目根，<b>非</b>会话键）· 唯一生产来源 =
         * {@code RunRequest.boundProject()}（CronIdleExecutor 的 DURABLE cron fire 把
         * {@code QueueItem.boundProject()} 挂上）。
         *
         * <p><b>为什么必须独立于 {@link #workspaceDir()}</b>：workspaceDir 虽然也承载该锚，但它的
         * <b>默认值</b>是 {@code CwdResolution.getOriginalCwdLayerForNonSession() ?? user.dir}
         * （见 {@link #resolveDefaultWorkspaceDir()}）—— 消费方<b>无法区分</b>「真的携带了显式锚」
         * 与「进程工作目录兜底」。auto-memory 的会话项目根判据恰好要求「确定有锚才注入」
         * （⛔ 否则就是用 user.dir 冒充项目根，正是 ThreadLocal 改造要消灭的缺陷）。
         *
         * <p><b>默认 {@code null} = 本 run 不携带显式锚</b> ⇒ 消费方回落既有会话解析路径
         * （行为零变化：主循环无锚 run / 子代理 / hook agent 三路均不写本字段，context 工厂
         * {@code freshSession} 新建的实例亦恒 null）。</p>
         */
        private Path explicitProjectAnchor;
        /** [cache-hit-fix B] 会话级 GitStatusProvider · CC context.ts:97 会话开始一次快照、会话内不更新。
         *  doRun 建 mainCtx 后经 SessionGitStatusRegistry 注入（跨 run 共享同一实例，system 尾字节稳定 →
         *  保护 deepseek 单前缀缓存）；null = 未注入（非 Spring / 无 sessionId）→ loop() 回落每 run new。 */
        private com.nexusai.application.agent.prompt.GitStatusProvider gitStatusProvider;
        /** [S05] 会话级 appState 读通道 · 对齐 CC Tool.ts:182 getAppState（LlmAgentLoop.getAppStateSnapshot 接线）。 */
        private java.util.function.Function<java.util.Map<String, Object>, java.util.Map<String, Object>> appStateReader;
        /** [Fix-Plan 方案 A] SpawnInProcess 延迟提供器（仅 FAl 运行时解析 registry，构造期绝不 get）。 */
        private org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.team.SpawnInProcess> spawnInProcessProvider;

        public ConcurrentHashMap<String, Set<String>> sentSkillNames() { return sentSkillNames; }
        public void setSentSkillNames(ConcurrentHashMap<String, Set<String>> v) { this.sentSkillNames = v; }
        public AtomicBoolean suppressNextSkillListing() { return suppressNextSkillListing; }
        public void setSuppressNextSkillListing(AtomicBoolean v) { this.suppressNextSkillListing = v; }
        public ConcurrentHashMap<String, String> todoReminderCache() { return todoReminderCache; }
        public void setTodoReminderCache(ConcurrentHashMap<String, String> v) { this.todoReminderCache = v; }
        public LlmAgentLoop.TodoReminderConfig todoReminderConfig() { return todoReminderConfig; }
        public void setTodoReminderConfig(LlmAgentLoop.TodoReminderConfig v) { this.todoReminderConfig = v; }
        public boolean enableTaskReminder() { return enableTaskReminder; }
        public void setEnableTaskReminder(boolean v) { this.enableTaskReminder = v; }
        public LlmAgentLoop.TaskReminderConfig taskReminderConfig() { return taskReminderConfig; }
        public void setTaskReminderConfig(LlmAgentLoop.TaskReminderConfig v) { this.taskReminderConfig = v; }
        public int turnsSinceLastTaskManagement() { return turnsSinceLastTaskManagement; }
        public void setTurnsSinceLastTaskManagement(int v) { this.turnsSinceLastTaskManagement = v; }
        public int turnsSinceLastTaskReminder() { return turnsSinceLastTaskReminder; }
        public void setTurnsSinceLastTaskReminder(int v) { this.turnsSinceLastTaskReminder = v; }
        public TaskService taskService() { return taskService; }
        public void setTaskService(TaskService v) { this.taskService = v; }
        public com.nexusai.application.agent.prompt.PromptAlignSettingsResolver promptAlignSettingsResolver() {
            return promptAlignSettingsResolver;
        }
        public void setPromptAlignSettingsResolver(
                com.nexusai.application.agent.prompt.PromptAlignSettingsResolver v) {
            this.promptAlignSettingsResolver = v;
        }
        public ContentReplacementState contentReplacementState() { return contentReplacementState; }
        public void setContentReplacementState(ContentReplacementState v) { this.contentReplacementState = v; }
        public Path workspaceDir() { return workspaceDir; }
        public void setWorkspaceDir(Path v) { this.workspaceDir = v; }
        /** [批 4b-2] 显式项目锚（{@code RunRequest.boundProject} 的显式下传载体）；null = 本 run 无锚。 */
        public Path explicitProjectAnchor() { return explicitProjectAnchor; }
        public void setExplicitProjectAnchor(Path v) { this.explicitProjectAnchor = v; }
        public com.nexusai.application.agent.prompt.GitStatusProvider gitStatusProvider() { return gitStatusProvider; }
        public void setGitStatusProvider(com.nexusai.application.agent.prompt.GitStatusProvider v) { this.gitStatusProvider = v; }
        public java.util.function.Function<java.util.Map<String, Object>, java.util.Map<String, Object>> appStateReader() {
            return appStateReader;
        }
        public void setAppStateReader(java.util.function.Function<java.util.Map<String, Object>, java.util.Map<String, Object>> v) {
            this.appStateReader = v;
        }
        /** 见字段 {@link #attachmentService} 说明。 */
        public com.nexusai.domain.session.AttachmentService attachmentService() { return attachmentService; }
        public void setAttachmentService(com.nexusai.domain.session.AttachmentService v) { this.attachmentService = v; }
        /** 见字段 {@link #mediaAttachmentStore} 说明。 */
        public com.nexusai.application.agent.attachment.MediaAttachmentStore mediaAttachmentStore() {
            return mediaAttachmentStore;
        }
        public void setMediaAttachmentStore(com.nexusai.application.agent.attachment.MediaAttachmentStore v) {
            this.mediaAttachmentStore = v;
        }
        /** [Fix-Plan 方案 A] SpawnInProcess 延迟提供器（仅 FAl 执行时解析）。 */
        public org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.team.SpawnInProcess> spawnInProcessProvider() {
            return spawnInProcessProvider;
        }
        public void setSpawnInProcessProvider(
                org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.team.SpawnInProcess> v) {
            this.spawnInProcessProvider = v;
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // [H7-arch Phase 5-2 P3-①a] 18 个轻方法 static 化（原 Behaviors 委托 → static-with-ctx，Behaviors 已删）
    // ════════════════════════════════════════════════════════════════════

    /**
     * 工具结果 per-message aggregate budget 检查 · static 化自 LlmAgentLoop#applyPerMessageBudget。
     * <p>实例依赖映射：contentReplacementState / workspaceDir → {@link LoopSessionState}。
     *
     * <p><b>OD-01 S4（B5）</b>: 聚合预算 = {@code getPerMessageBudgetLimit()} =
     * {@code MAX_TOOL_RESULTS_PER_MESSAGE_CHARS = 200_000}（CC toolLimits.ts:49 ·
     * getPerMessageBudgetLimit toolResultStorage.ts:421-434）。per-tool 50_000 持久化阈值
     * （CC {@code DEFAULT_MAX_RESULT_SIZE_CHARS}，toolLimits.ts:13，单工具结果超阈值即 persist 到磁盘 +
     * preview 替换）由 per-tool 路径 {@code applyToolResultBudget}（本类 :1678）承担 ——
     * 两常量语义不同（OD-10 曾把聚合预算误设为 per-tool 50K，S4 B5 修正）。
     *
     * <p><b>OD-01 S4（B7）</b>: {@code skipToolNames} = 工具集里 {@code maxResultSizeChars} 非有限
     * （Infinity）的工具名集合（CC query.ts:389-393 options.tools filter !finite）。此类工具（Read）
     * 结果仅 markSeen（frozen 化）不落盘，不参与 freshSize（CC toolResultStorage.ts:816-823）。
     *
     * <p><b>OD-01 S4（③ gate）</b>: budgetAggregateGate（tengu_hawthorn_steeple）默认关，
     * 关时整段跳过 = no-op（CC query.ts:369-372 contentReplacementState=undefined）。
     * persist gate {@code LlmAgentLoop.shouldPersistReplacements}（REPL_MAIN_THREAD 前缀 /
     * AGENT_ 前缀才写 sessionStorage）属实。
     *
     * <p><b>[R3 2026-09-12] 改为返回替换后的投影列表（对齐 CC 请求级纯局部预算）</b>：
     * CC {@code query.ts:379-393} = {@code messagesForQuery = await applyToolResultBudget(
     * messagesForQuery, toolUseContext.contentReplacementState, …)} —— 结果**赋回投影数组**，
     * 同一请求模型即见 preview；且 {@code toolResultStorage.ts:699-728 replaceToolResultContents}
     * 只返回**新的 Message[]**、**不改持久化 messages**（CC 每轮靠 mustReapply 从
     * {@code contentReplacementState} 重放已替换项）。故本方法：① 入参 = 本轮投影
     * {@code messagesForQuery}，返回 = 替换后的新列表（无替换时返回入参原引用）；
     * ② **不再写 state** —— 原 {@code replaceMessageContent → state.replaceMessages} 已删除
     * （nexusai 原「只写 state」使触发轮仍发全量原文、晚一轮才生效）。
     *
     * <p><b>顺序不变量</b>：调用点位于 snip/micro 之前（CC query.ts:379 budget 早于 :401 snip /
     * :414 micro，同处注释 "Runs BEFORE microcompact"）。
     *
     * @return 替换后的投影列表（无任何替换时返回 {@code messagesForQuery} 原引用）
     */
    public static java.util.List<ChatMessageDto> applyPerMessageBudget(AgentLoopContext ctx, AgentState state,
            QuerySource querySource, java.util.Set<String> skipToolNames,
            java.util.List<ChatMessageDto> messagesForQuery) {
        if (messagesForQuery == null || messagesForQuery.isEmpty()) return messagesForQuery;
        // OD-01 S4 ③ gate：budgetAggregateGate（tengu_hawthorn_steeple）关 → 整段跳过
        // （CC query.ts:369-372 contentReplacementState=undefined 时 applyToolResultBudget no-op）
        if (ctx == null || ctx.featureFlags() == null || !ctx.featureFlags().budgetAggregateGate()) {
            if (log.isDebugEnabled()) {
                log.debug("[applyPerMessageBudget] budgetAggregateGate=false（tengu_hawthorn_steeple 关）跳过聚合预算"
                    + "（CC query.ts:369-372 contentReplacementState=undefined no-op）");
            }
            return messagesForQuery;
        }
        // [R3] 读侧判据 = 入参投影数组（CC query.ts:379 `applyToolResultBudget(messagesForQuery, …)`）。
        java.util.List<ChatMessageDto> budgetAnalysisView = messagesForQuery;
        // B5：聚合预算 = MAX_TOOL_RESULTS_PER_MESSAGE_CHARS = 200K（CC toolLimits.ts:49 · getPerMessageBudgetLimit）
        int limit = com.nexusai.application.agent.tool.ToolResultStorage.getPerMessageBudgetLimit();
        LoopSessionState session = ctx.sessionState();
        ContentReplacementState contentReplacementState = session.contentReplacementState();
        Path workspaceDir = session.workspaceDir();

        // B7: skipToolNames 非空时构建 tool_use_id→tool_name map · 对齐 CC buildToolNameMap
        //（toolResultStorage.ts:536-549）· 仅按需构建（skipToolNames.size > 0，CC :780-782）。
        java.util.Map<String, String> nameByToolUseId = (skipToolNames != null && !skipToolNames.isEmpty())
            ? buildToolNameMap(budgetAnalysisView) : null;

        // 1. 收集 group: 连续 tool message 视为同一 API-level user message group
        // [IMP-22/IMP-13] 统一宿主：ToolResultStorage.collectCandidatesByMessage（D-05 迁移去重 +
        // D-17 宿主迁回 CC 真源同名类 toolResultStorage.ts，3 处留 1）
        java.util.List<java.util.List<ChatMessageDto>> groups =
            com.nexusai.application.agent.tool.ToolResultStorage.collectCandidatesByMessage(budgetAnalysisView);
        if (groups.isEmpty()) return messagesForQuery;

        // 2. 累积 total size
        int totalSize = 0;
        for (java.util.List<ChatMessageDto> group : groups) {
            for (ChatMessageDto m : group) {
                totalSize += com.nexusai.application.agent.tool.ToolResultStorage.budgetSizeOf(m);
            }
        }
        if (totalSize <= limit) return messagesForQuery;

        // [R3] CC replacementMap（toolResultStorage.ts:775）：mustReapply（cached 重放）+ 本轮新替换的
        //   preview 都进同一张表，最后一次性 replaceToolResultContents 作用于投影数组（CC :906）。
        java.util.Map<String, String> replacementMap = new java.util.LinkedHashMap<>();

        // 3. 处理每个 group
        for (java.util.List<ChatMessageDto> group : groups) {
            // 3a. partition: mustReapply / frozen / fresh
            java.util.List<ChatMessageDto> mustReapply = new java.util.ArrayList<>();
            java.util.List<ChatMessageDto> frozen = new java.util.ArrayList<>();
            java.util.List<ChatMessageDto> fresh = new java.util.ArrayList<>();
            for (ChatMessageDto m : group) {
                if (contentReplacementState.isSeen(m.toolCallId())) {
                    String cached = contentReplacementState.getReplacement(m.toolCallId());
                    if (cached != null) {
                        mustReapply.add(m);
                    } else {
                        frozen.add(m);
                    }
                } else {
                    fresh.add(m);
                }
            }
            // [R3] CC :784 `mustReapply.forEach(c => replacementMap.set(c.toolUseId, c.replacement))`
            //   —— cached preview 重放到**本请求投影**（不再写 state）。
            for (ChatMessageDto m : mustReapply) {
                String cached = contentReplacementState.getReplacement(m.toolCallId());
                if (cached != null) {
                    replacementMap.put(m.toolCallId(), cached);
                }
            }
            if (fresh.isEmpty()) continue;  // 全部已 seen

            // B7: skipped（toolName ∈ skipToolNames，如 Read）→ 仅 markSeen（frozen 化），
            // eligible = fresh − skipped；freshSize 只计 eligible · CC toolResultStorage.ts:816-823。
            java.util.List<ChatMessageDto> skipped = new java.util.ArrayList<>();
            java.util.List<ChatMessageDto> eligible = new java.util.ArrayList<>();
            for (ChatMessageDto m : fresh) {
                String toolName = nameByToolUseId != null ? nameByToolUseId.get(m.toolCallId()) : null;
                if (toolName != null && skipToolNames.contains(toolName)) {
                    skipped.add(m);
                } else {
                    eligible.add(m);
                }
            }
            skipped.forEach(m -> contentReplacementState.markSeen(m.toolCallId()));

            // 3b. 计算 size（freshSize 只计 eligible）
            int frozenSize = sumSize(frozen);
            int freshSize = sumSize(eligible);
            if (frozenSize + freshSize <= limit) continue;

            // 3c. selectFreshToReplace(eligible,...): 按 size 降序，累加超过 limit 选最大
            java.util.List<ChatMessageDto> selected = selectFreshToReplace(eligible, frozenSize, limit);

            // 3d. 标记 seen（同步）—— selected 之外的 fresh + frozen 都标记 seen
            java.util.Set<String> selectedIds = new java.util.HashSet<>();
            for (ChatMessageDto m : selected) selectedIds.add(m.toolCallId());
            for (ChatMessageDto m : group) {
                if (!selectedIds.contains(m.toolCallId())) {
                    contentReplacementState.markSeen(m.toolCallId());
                }
            }

            // 3e. R28-3.10 同步 await persist（对齐 CC Promise.all await）+ 替换 ChatMessageDto
            for (ChatMessageDto m : selected) {
                String toolUseId = m.toolCallId();
                String content = m.content();
                if (toolUseId == null || content == null) continue;
                String sessionId = state.sessionId() != null ? state.sessionId() : "default";
                com.nexusai.application.agent.tool.ToolResultStorage.PersistedToolResult persisted;
                try {
                    persisted = com.nexusai.application.agent.tool.ToolResultStorage.persistToolResult(
                        workspaceDir, sessionId, content, toolUseId).join();
                } catch (Exception e) {
                    log.warn("[R28-3.10] per-message persist join failed: toolUseId={} error={}",
                        toolUseId, e.toString());
                    continue;
                }
                if (persisted == null) {
                    log.warn("[R28-3.10] per-message persistence failed for toolUseId={} — leaving full content",
                        toolUseId);
                    continue;
                }
                String preview = com.nexusai.application.agent.tool.ToolResultStorage
                    .buildLargeToolResultMessage(persisted);
                contentReplacementState.recordReplacement(toolUseId, preview);
                // R28-3.6: 同步持久化到 sessionStorage（querySource gate）
                if (com.nexusai.application.agent.LlmAgentLoop.shouldPersistReplacements(querySource)) {
                    String agentIdStr = state.agentId() != null ? state.agentId().toString() : null;
                    com.nexusai.application.agent.tool.SessionStorage.writeContentReplacement(
                        workspaceDir, sessionId, agentIdStr, toolUseId, preview);
                }
                // [R3] 进 replacementMap（CC :906 replaceToolResultContents 的应用面），随本请求返回；
                //   不再写 state（纯局部，对齐 CC toolResultStorage.ts:699-728）。
                replacementMap.put(toolUseId, preview);
                log.info("[R28-3.5] per-message budget: persisted toolUseId={} path={}",
                    toolUseId, persisted.filepath());
            }
            // 3f. [R3] mustReapply 的 cached 重放已在 partition 后写入 replacementMap（CC :784）；
            //   旧 `replaceMessageContent(state, …)` 写 state 分支已删（CC 不改持久化 messages）。
        }

        // [R3] 无任何替换 → 返回入参原引用（CC :896-898 replacementMap.size()==0 → 原数组）；
        //   有替换 → 一次性 replaceToolResultContents 应用到投影数组（CC :906）。
        if (replacementMap.isEmpty()) return messagesForQuery;
        return replaceToolResultContents(messagesForQuery, replacementMap);
    }

    /** 计算 messages 的 content length 总和（null-safe）· 含图片的结果按 2000 计（对齐 CC OHr） */
    private static int sumSize(java.util.List<ChatMessageDto> messages) {
        int total = 0;
        for (ChatMessageDto m : messages) {
            total += com.nexusai.application.agent.tool.ToolResultStorage.budgetSizeOf(m);
        }
        return total;
    }

    /**
     * 从 assistant 消息 tool_use 块构建 tool_use_id→tool_name map · 对齐 CC buildToolNameMap
     * （toolResultStorage.ts:536-549）。tool_use 先于 tool_result，预算执行时名字必已知。
     * Java 等价：ChatMessageDto(Role.assistant).toolCalls() 的 ToolCallDto.id/name。
     */
    private static java.util.Map<String, String> buildToolNameMap(java.util.List<ChatMessageDto> messages) {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        if (messages == null) return map;
        for (ChatMessageDto m : messages) {
            if (m.role() != Role.assistant || m.toolCalls() == null) continue;
            for (com.nexusai.model.session.dto.ToolCallDto tc : m.toolCalls()) {
                if (tc.id() != null) map.put(tc.id(), tc.name());
            }
        }
        return map;
    }

    /** 选最大 fresh 累积超过 limit (CC selectFreshToReplace 镜像)。 */
    private static java.util.List<ChatMessageDto> selectFreshToReplace(
            java.util.List<ChatMessageDto> fresh, int frozenSize, int limit) {
        java.util.List<ChatMessageDto> sorted = new java.util.ArrayList<>(fresh);
        sorted.sort((a, b) -> Integer.compare(
            b.content() != null ? b.content().length() : 0,
            a.content() != null ? a.content().length() : 0));
        java.util.List<ChatMessageDto> selected = new java.util.ArrayList<>();
        int remaining = frozenSize + sumSize(fresh);
        for (ChatMessageDto m : sorted) {
            if (remaining <= limit) break;
            selected.add(m);
            int size = m.content() != null ? m.content().length() : 0;
            remaining -= size;
        }
        return selected;
    }

    /**
     * 返回新的列表：toolCallId ∈ replacementMap 的消息 content 替换为 preview，其余**按引用透传** ·
     * 对齐 CC {@code replaceToolResultContents}（toolResultStorage.ts:699-728）。
     *
     * <p>CC：{@code messages.map(message => …)} —— 需要替换的消息返回**新对象**（tool_result 内容换成
     * replacement），无需替换的**按引用透传**；**入参数组不被修改**（故 CC 需每轮 mustReapply 重放）。
     */
    private static java.util.List<ChatMessageDto> replaceToolResultContents(
            java.util.List<ChatMessageDto> messages, java.util.Map<String, String> replacementMap) {
        java.util.List<ChatMessageDto> out = new java.util.ArrayList<>(messages.size());
        for (ChatMessageDto m : messages) {
            String replacement = m.toolCallId() != null ? replacementMap.get(m.toolCallId()) : null;
            out.add(replacement == null ? m : m.withContent(replacement));
        }
        return out;
    }

    // [skill-listing-cc-align 2026-09-10] 旧 computeSkillListingDelta / SkillListingDelta 已删除：
    //   sent 集合存在 ctx.sessionState()（LoopSessionState 每 run 重建）→ 每 run isInitial=true、
    //   newSkills=全量，delta 机器被架空；且其返回值只喂遥测/Haiku，不决定注入什么。决策迁至进程级
    //   SkillListingSentRegistry.decide(...)（键 sessionId+agentKey，跨 run 存活），注入消息构造见
    //   skillListingMessage(...)。

    /**
     * skill catalog 异步 Haiku 摘要 · static 化自 LlmAgentLoop#triggerSkillCatalogHaikuSummaryAsync。
     *
     * <p>[usage-gateway] 旁路单发收口：本 static 方法无 Spring 字段可用 ⇒ 由调用方（LlmAgentLoop 实例，
     * bean）把 {@code LlmSideCallClient} 显式传参进来；归属从 {@link AgentState} 形参取
     * （sessionId={@code state.sessionId()}、agentId={@code state.agentId()}），类别 SIDE_CALL
     * （技能目录摘要 = 主会话派生的旁路调用）。
     */
    public static void triggerSkillCatalogHaikuSummaryAsync(AgentLoopContext ctx, AgentState state,
                                                            String catalogText,
                                                            com.nexusai.application.agent.cost.LlmSideCallClient sideCallClient) {
        LlmProviderFactory llmProviderFactory = ctx.llmProviderFactory();
        // [usage-gateway] sideCallClient 未装配（非 Spring 单测）→ 保持原「无 LLM 基建即跳过」语义。
        if (llmProviderFactory == null || sideCallClient == null || state == null) return;
        // [RV14B-WIRE-04] 调用方线程先 resolve 真实配置（DB/settings 访问不在 ForkJoinPool 公共池），
        //   捕获进 runAsync lambda；解析失败 → warn+skip 不落 mock（对齐 CC queryHaiku 失败即无结果）。
        com.nexusai.infra.llm.ModelConfigResolver.ResolvedModel resolved = resolveHaikuModelConfig(ctx);
        if (resolved == null || resolved.config() == null || !resolved.config().isUsable()) {
            log.warn("[R25-6 A8 Haiku skill summary] 模型配置解析失败，跳过（warn+skip 不落 mock，RV14B-GATE-01）");
            return;
        }
        String modelName = resolveHaikuModelName(ctx);
        try {
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try {
                    String prompt = "请用 1-2 句话总结当前可用技能列表的核心能力分类:\n"
                        + catalogText
                        + "\n\n只输出 1-2 句中文摘要, 不要前缀.";
                    // [usage-gateway] 归属来源：AgentState 形参 state —— sessionId=state.sessionId()、
                    //   agentId=state.agentId()（UUID → String）；技能目录摘要 = 主会话派生旁路单发 → SIDE_CALL。
                    String summary = sideCallClient.chat(
                        resolved.config(),
                        modelName,
                        "你是技能目录摘要专家. 用一句话总结可用技能的核心能力.",
                        prompt,
                        null,
                        com.nexusai.application.agent.cost.LlmSideCallClient.SideCallUsage.inSession(
                            state.sessionId(),
                            state.agentId() != null ? state.agentId().toString() : null,
                            com.nexusai.infra.llm.UsageCategory.SIDE_CALL,
                            "skill-catalog-summary"));
                    if (summary != null && !summary.isBlank()) {
                        state.appendAttachment(new com.nexusai.application.agent.attachment.AttachmentMessageDto(
                            null, "attachment", "skill_catalog_summary",
                            summary, null, null, null));
                        log.info("[R25-6 A8 Haiku skill summary] turn={} chars={} model={}",
                            state.turnCount(), summary.length(), modelName);
                    }
                } catch (Exception e) {
                    log.warn("[R25-6 A8 Haiku skill summary] failed: {}", e.getMessage());
                }
            });
        } catch (Exception e) {
            log.warn("[R25-6 A8 Haiku skill summary] trigger failed: {}", e.getMessage());
        }
    }

    /**
     * [RV14B-WIRE-04] 解析 Haiku 模型真实配置 · fast 模型名 → DB 名 → (config, providerType)。
     *
     * <p>对齐 CC claude.ts:3278 {@code queryHaiku({ model: getSmallFastModel() })} +
     * model.ts:36-37 {@code getSmallFastModel() = ANTHROPIC_SMALL_FAST_MODEL || getDefaultHaikuModel()}。
     * Java 端无 ANTHROPIC_SMALL_FAST_MODEL env → settings fast/main → DB 名（fallback "claude-haiku-4-5-20251001"）。
     * 解析失败 → null → 调用方 warn+skip。
     *
     * @return 真实 (config, providerType)；解析失败 / ctx 无 resolver → null
     */
    private static com.nexusai.infra.llm.ModelConfigResolver.ResolvedModel resolveHaikuModelConfig(AgentLoopContext ctx) {
        com.nexusai.infra.llm.ModelConfigResolver resolver = ctx.modelConfigResolver();
        if (resolver == null) {
            log.warn("AgentLoopContext: ModelConfigResolver 未注入，跳过 Haiku 配置解析（warn+skip 不落 mock）");
            return null;
        }
        String modelName = resolveHaikuModelName(ctx);
        if (modelName == null || modelName.isBlank()) return null;
        return resolver.resolve(modelName);
    }

    /**
     * [RV14B-WIRE-04] 解析 Haiku 模型 DB 名。
     *
     * @return DB 可用 fast 模型名；ctx 无 resolver → fallback 字面量（测试兜底）
     */
    private static String resolveHaikuModelName(AgentLoopContext ctx) {
        com.nexusai.infra.llm.ModelConfigResolver resolver = ctx.modelConfigResolver();
        if (resolver == null) return "claude-haiku-4-5-20251001";
        String fastName = resolver.resolveFastModelName("claude-haiku-4-5-20251001");
        return fastName != null && !fastName.isBlank() ? fastName : "claude-haiku-4-5-20251001";
    }

    /** 从配置/模型元数据计算 token budget · static 化自 LlmAgentLoop#computeBudgetFromGates。 */
    public static Integer computeBudgetFromGates(AgentLoopContext ctx,
            com.nexusai.application.agent.query.QueryConfig cfg,
            String modelName) {
        if (cfg != null && cfg.gates() != null && cfg.gates().isAnt()) {
            return ANT_TOKEN_BUDGET;
        }
        ModelMapper modelMapper = ctx.tokenBudgetBeans() != null ? ctx.tokenBudgetBeans().modelMapper() : null;
        ProviderMapper providerMapper = ctx.tokenBudgetBeans() != null ? ctx.tokenBudgetBeans().providerMapper() : null;
        if (modelName != null && !modelName.isBlank() && modelMapper != null && providerMapper != null) {
            // W1-2: 统一走全名解析器（providerName/modelName 联合查, 无 / 回退按 name 查第一条）
            // [2026-10-29] token budget 是上下文统计口径（不是选模型）→ 宽松解析，裸名歧义不打 ERROR
            ModelRecord model = ModelNameResolver.resolveQuiet(modelMapper, providerMapper, modelName);
            // W2-1: 模型级窗口优先（models.max_context_tokens）——provider 级不再读取（探查确认死源）
            if (model != null && model.getMaxContextTokens() != null) {
                if (log.isDebugEnabled()) {
                    log.debug("[LlmAgentLoop] token budget from model metadata: model={} budget={} default={}",
                        modelName, model.getMaxContextTokens(), DEFAULT_TOKEN_BUDGET);
                }
                return model.getMaxContextTokens();
            }
        }
        return FALLBACK_TOKEN_BUDGET;
    }

    /**
     * 获取最后一条 assistant 消息 · CC utils/messages.ts getLastAssistantMessage。
     *
     * <p>反向遍历 state.rawMessages()，返回第一条 role=assistant 的消息。
     * 供 D1 消息级 PTL 判定（isWithheld413 = isApiErrorMessage && isPromptTooLongMessage）使用。
     *
     * @param state AgentState
     * @return 最后一条 assistant 消息（null = 无）
     */
    public static ChatMessageDto getLastAssistantMessage(AgentState state) {
        if (state == null || state.rawMessages() == null) return null;
        for (int i = state.rawMessages().size() - 1; i >= 0; i--) {
            ChatMessageDto m = state.rawMessages().get(i);
            if (m.role() == Role.assistant) return m;
        }
        return null;
    }

    /** 估算当前 turn 的 token 用量 · static 化自 LlmAgentLoop#estimateTurnTokens。 */
    public static int estimateTurnTokens(AgentLoopContext ctx, AgentState state) {
        if (state == null || state.rawMessages() == null) return 0;
        TokenEstimator tokenEstimator = ctx.tokenBudgetBeans() != null ? ctx.tokenBudgetBeans().tokenEstimator() : null;
        if (tokenEstimator != null) {
            int total = 0;
            for (ChatMessageDto m : state.rawMessages()) {
                total += tokenEstimator.estimateMessageTokens(m);
            }
            return total;
        }
        int chars = 0;
        for (ChatMessageDto m : state.rawMessages()) {
            if (m.content() != null) chars += m.content().length();
        }
        return chars / 4;
    }

    /** [H7-arch Phase 5 P4 C1] 估算指定消息列表 token 用量 · static 化自 LlmAgentLoop#estimateMessagesTokens。 */
    public static int estimateMessagesTokens(AgentLoopContext ctx, List<ChatMessageDto> messages) {
        if (messages == null || messages.isEmpty()) return 0;
        TokenEstimator tokenEstimator = ctx.tokenBudgetBeans() != null ? ctx.tokenBudgetBeans().tokenEstimator() : null;
        if (tokenEstimator != null) {
            int total = 0;
            for (ChatMessageDto m : messages) {
                total += tokenEstimator.estimateMessageTokens(m);
            }
            return total;
        }
        int chars = 0;
        for (ChatMessageDto m : messages) {
            if (m.content() != null) chars += m.content().length();
        }
        return chars / 4;
    }

    /**
     * [IMP-06] blocking-limit 统一窗口来源 · 对齐 CC {@code autoCompact.ts:93-145 calculateTokenWarningState}
     * 的 blocking 分支（effectiveWindow − MANUAL_COMPACT_BUFFER_TOKENS(3_000) + CLAUDE_CODE_BLOCKING_LIMIT_OVERRIDE）。
     *
     * <p><b>WHY（D-18 局部解除）</b>: blocking 预检此前用 {@link #computeBudgetFromGates}（provider.maxContextTokens）
     * 与 auto-compact 固定 200k 两套窗口（探查 S-2/S-3/DRIFT-4），且 blocking-limit 消费方与
     * {@code estimateMessageTokens} 双用途耦合。本方法把 blocking 窗口统一到 {@link CompactThresholdSystem}
     * 的阈值体系（与 auto 阈值同源，OD-12）：先经 {@link CompactThresholdSystem#getBlockingLimit(String)}
     * 计算（effectiveWindow − 3_000）。阈值体系经 autoCompactor（承载共享 bean）访问——GR-3 删除
     * 旧编排器后，AutoCompactor 成为阈值体系的唯一生产载体。
     *
     * <p><b>null-safety</b>: autoCompactor 未接线（单测/无 bean）时回落旧预算窗口 − 3_000 ——
     * 仅防御性兜底（非双轨实现），生产 autoCompactor 恒由 ToolRegistrationConfig 注入。
     *
     * @param ctx           loop 基础设施（兜底 computeBudgetFromGates 窗口来源）
     * @param model         当前模型名（blocking 窗口 model-aware）
     * @param autoCompactor auto 自动压缩器（承载共享 CompactThresholdSystem；null → 兜底）
     * @return blocking-limit token 数（≥ 0）
     */
    public static int computeBlockingLimit(AgentLoopContext ctx, String model, AutoCompactor autoCompactor) {
        if (autoCompactor != null) {
            CompactThresholdSystem thresholdSystem = autoCompactor.getThresholdSystem();
            if (thresholdSystem != null) {
                // 与 auto 阈值同源: blocking = effectiveWindow − 3_000（含 CLAUDE_CODE_BLOCKING_LIMIT_OVERRIDE）
                return Math.max(0, thresholdSystem.getBlockingLimit(model));
            }
        }
        // 兜底（autoCompactor 未接线）: 旧预算窗口 − 3_000
        int window = computeBudgetFromGates(ctx, ctx.queryConfig(), model);
        return Math.max(0, window - CompactConstants.MANUAL_COMPACT_BUFFER_TOKENS);
    }

    /** 发布 Agent 事件（AgentTurnStarted/Completed）· static 化自 LlmAgentLoop#publishEvent。 */
    public static void publishEvent(AgentLoopContext ctx, Object event) {
        // [D5 EventBridge] 主 publisher 优先（EventBridge.publisher），null 时回落 override
        //（VerifyChatController.setEventPublisher 注入，经 toLoopContext 捕获）。EVENT_BUFFER
        // ThreadLocal 与 LlmAgentLoop 共享（runStream 消费），经 public static 助手访问。
        EventBridge bridge = ctx.eventBridge();
        ApplicationEventPublisher publisher = bridge != null ? bridge.publisher() : null;
        if (publisher == null && bridge != null) {
            publisher = bridge.overridePublisher();
        }
        if (publisher == null && LlmAgentLoop.isEventBufferEmpty()) return;
        try {
            if (publisher != null) {
                publisher.publishEvent(event);
            }
        } catch (Exception e) {
            log.warn("LlmAgentLoop event publish failed (listener threw): event={} err={}",
                event.getClass().getSimpleName(), e.toString());
        }
        // FIX-LOOP-7: 把 Spring event 适配为 AgentEvent sealed 形式 (供 runStream 消费)
        AgentEvent ae = LlmAgentLoop.adaptToAgentEvent(event);
        if (ae != null) LlmAgentLoop.bufferEvent(ae);
    }

    /** streaming 工具执行是否启用 · static 化自 LlmAgentLoop#isStreamingToolExecutionEnabled。 */
    public static boolean isStreamingToolExecutionEnabled(AgentLoopContext ctx) {
        if (ctx.queryConfig() == null || ctx.queryConfig().gates() == null) return true;
        return ctx.queryConfig().gates().streamingToolExecution();
    }

    /** todo reminder 注入 · static 化自 LlmAgentLoop#maybeInjectTodoReminder。 */
    public static List<ChatMessageDto> maybeInjectTodoReminder(AgentLoopContext ctx, AgentState state,
                                                         List<ChatMessageDto> messagesForLlm) {
        ToolRegistry toolRegistry = ctx.toolRegistry();
        if (toolRegistry == null) {
            return messagesForLlm;
        }
        if (state.turnsSinceLastTodoWrite() < ctx.sessionState().todoReminderConfig().turnsSinceWrite()
            || state.turnsSinceLastTodoReminder() < ctx.sessionState().todoReminderConfig().turnsBetweenReminders()) {
            return messagesForLlm;
        }
        Tool tool = toolRegistry.get("TodoWrite").orElse(null);
        if (!(tool instanceof com.nexusai.application.agent.tool.impl.TodoWriteTool todoTool)
            || !todoTool.isEnabled()) {
            // 对齐 CC attachments.ts:3270-3277: TodoWrite 不在工具集时不 nag
            return messagesForLlm;
        }

        // [S05] 读侧迁移：todo 桶从会话 appState 读取（对齐 CC attachments.ts:3304-3306
        //   const todoKey = toolUseContext.agentId ?? getSessionId()
        //   const todos = appState.todos[todoKey] ?? []）
        // [session-id-short] 类型拆分后无法合成单值（agentId=UUID、sessionId=String）→
        // 双参直传；readTodosFromAppState 内主线程回退键 = state.sessionId()（short，与写侧
        // TodoWriteTool resolveTodoKey 收敛，防 EV-TDV3-TV1-033 复发）。
        var todos = readTodosFromAppState(ctx, state.agentId(), state.sessionId());
        // [R27-8 / R26-2] memoization: turnsSinceWrite + todosHash 决定 reminder text
        int turnsSinceWrite = state.turnsSinceLastTodoWrite();
        String todosHash = Integer.toHexString(todos.hashCode());
        String cacheKey = turnsSinceWrite + ":" + todosHash;
        String reminderText = ctx.sessionState().todoReminderCache().get(cacheKey);
        if (reminderText == null) {
            StringBuilder sb = new StringBuilder(TODO_REMINDER_TEXT);
            if (!todos.isEmpty()) {
                // 对齐 CC messages.ts:3664-3671: `${index + 1}. [${todo.status}] ${todo.content}`
                sb.append("\n\nHere are the existing contents of your todo list:\n\n[");
                for (int i = 0; i < todos.size(); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(i + 1).append(". [").append(todos.get(i).status().toValue())
                      .append("] ").append(todos.get(i).content());
                }
                sb.append(']');
            }
            reminderText = sb.toString();
            ctx.sessionState().todoReminderCache().put(cacheKey, reminderText);
        }

        List<ChatMessageDto> withReminder = new ArrayList<>(messagesForLlm);
        withReminder.add(new ChatMessageDto(
            UUID.randomUUID().toString(), null, Role.user, "system",
            reminderText, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of()));
        state.resetTurnsSinceLastTodoReminder();
        // 记录 attachment（对齐 CC createAttachmentMessage({type: 'todo_reminder', ...})）
        state.appendAttachment(new com.nexusai.application.agent.attachment.AttachmentMessageDto(
            null, "attachment", "todo_reminder", reminderText, null, null, null));
        log.info("LlmAgentLoop todo_reminder injected: turn={} turnsSinceWrite={} todos={}",
            state.turnCount(), state.turnsSinceLastTodoWrite(), todos.size());
        return withReminder;
    }

    /**
     * [S05] 读侧从会话 appState 读 todo 桶 · 对齐 CC attachments.ts:3304-3306。
     *
     * <p>todoKey 解析与 execute 一致（CC {@code context.agentId ?? getSessionId()}）：
     * 调用方已归一 effectiveAgentId = agentId != null ? agentId : state.sessionId()
     * （IM1：主线程回退 sessionUuid，对齐写侧 LlmAgentLoop.buildBaseToolUseContext effectiveAgentId）。
     * 此处 agentId 非 null → agentId 字符串；两者皆 null（shared/standalone ctx）→ 回退
     * streamSessionId，仍 null → 空列表。
     *
     * <p>appStateReader 由 LlmAgentLoop.buildSessionStateFromInstance 注入
     * {@code session.setAppStateReader(prev -> getAppStateSnapshot())}（per-session 隔离）；
     * null（单测/standalone 构造路径）→ 无 todo 历史，返回空列表。
     */
    private static java.util.List<com.nexusai.application.agent.tool.impl.TodoWriteTool.TodoItem> readTodosFromAppState(
            AgentLoopContext ctx, String agentId, String sessionId) {
        java.util.function.Function<java.util.Map<String, Object>, java.util.Map<String, Object>> reader =
            ctx.sessionState().appStateReader();
        if (reader == null) {
            return java.util.List.of();
        }
        // [session-id-short] 主线程回退键 = sessionId（short，与写侧 TodoWriteTool resolveTodoKey 收敛）
        String todoKey = agentId != null ? agentId : sessionId;
        if (todoKey == null) {
            return java.util.List.of();
        }
        return com.nexusai.application.agent.tool.impl.TodoWriteTool.readTodosFromAppState(
            reader.apply(java.util.Map.of()), todoKey);
    }

    /** fallback 后 per-turn 状态复位 · static 化自 LlmAgentLoop#resetPerTurnStateOnFallback。 */
    public static void resetPerTurnStateOnFallback(AgentLoopContext ctx) {
        // Java 端 per-turn 数组 (capturedMsg/errored/acc/reasoningBuf/seenToolCalls/seenToolIds)
        // 在 do-while 下一轮迭代由 loop 内自动重新初始化. 这里仅日志与契约文档.
        log.info("[R25-8 fallback reset] Java per-turn arrays auto-reset at next loop iteration");
    }

    /** diff engine trace 发射 · static 化自 LlmAgentLoop#traceEmit。 */
    public static void traceEmit(AgentLoopContext ctx, TraceEvent event) {
        EventBridge bridge = ctx.eventBridge();
        TraceRecorder traceRecorder = bridge != null ? bridge.traceRecorder() : null;
        if (traceRecorder != null) traceRecorder.record(event);
    }

    /** LLM 阶段日志 · static 化自 LlmAgentLoop#logLlmPhase。 */
    public static void logLlmPhase(AgentLoopContext ctx, int turn, AssistantMessage msg, String text, int chunkCount) {
        String reasoning = msg == null ? null : msg.reasoning();
        boolean hasReasoning = reasoning != null && !reasoning.isBlank();
        boolean hasText = text != null && !text.isEmpty();
        boolean hasTools = msg != null && msg.hasToolCalls();

        if (hasReasoning) {
            log.info("LLM call#{} phase=reasoning len={} preview=\"{}\"",
                turn, reasoning.length(), abbreviate(reasoning, 80));
        }
        if (hasTools) {
            List<ToolUseBlock> calls = msg.toolCalls();
            StringBuilder sb = new StringBuilder();
            sb.append("LLM call#").append(turn).append(" phase=tool_use calls=").append(calls.size());
            for (int i = 0; i < calls.size(); i++) {
                ToolUseBlock c = calls.get(i);
                if (i > 0) sb.append(", ");
                sb.append(c.name()).append("(").append(abbreviate(jsonNodeToString(c.input()), 60)).append(")");
            }
            if (hasText) {
                sb.append(" preamble=\"").append(abbreviate(text, 60)).append("\"");
            }
            log.info(sb.toString());
        } else if (hasText) {
            String label = hasReasoning ? "preamble" : "text";
            log.info("LLM call#{} phase={} len={} chunks={} preview=\"{}\"",
                turn, label, text.length(), chunkCount, abbreviate(text, 80));
        }
        // 既无 text 也无 tools 也无 reasoning → 空响应（前面 STREAM_ERROR 已处理）
    }

    /** 生成任务摘要 attachment · static 化自 LlmAgentLoop#generateTaskSummaryAttachment。 */
    public static void generateTaskSummaryAttachment(AgentLoopContext ctx, AgentState state) {
        if (state == null) return;
        AgentState.ExitReason reason = state.exitReason();
        if (reason == AgentState.ExitReason.MAX_TURNS || reason == AgentState.ExitReason.ABORTED
            || reason == AgentState.ExitReason.STOP_HOOK_PREVENTED
            || reason == AgentState.ExitReason.HOOK_STOPPED) {
            log.debug("[A11 task_summary] skipped (reason={} has own attachment)", reason);
            return;
        }
        try {
            String summary = String.format(
                "task_summary: turns=%d exit_reason=%s finished_at=%d",
                state.turnCount(),
                state.exitReason(),
                System.currentTimeMillis());
            state.appendAttachment(new com.nexusai.application.agent.attachment.AttachmentMessageDto(
                null, "attachment", "task_summary", summary, null, null, null));
            log.info("[A11 task_summary] generated: turns={} exit_reason={}",
                state.turnCount(), state.exitReason());
        } catch (Exception e) {
            log.warn("[A11 task_summary] failed: {}", e.getMessage());
        }
    }


    /** task reminder 注入 · static 化自 LlmAgentLoop#maybeInjectTaskReminder。 */
    public static List<ChatMessageDto> maybeInjectTaskReminder(AgentLoopContext ctx, AgentState state,
                                                         List<ChatMessageDto> messagesForLlm) {
        // [prompt-align CTX-02] 门控切 DB task_reminder_enabled（null→TaskSystemConfig.isTodoV2Enabled()，
        //   MDC isInteractive 会话感知，保留现状不迁移）。CC 真源 messages.ts:3680-3698 case 'task_reminder'
        //   先判 !isTodoV2Enabled() 直接返回 []；isTodoV2Enabled = env 强制 || !getIsNonInteractiveSession
        //   （utils/tasks.ts:133-139）。enableTaskReminder 遗留标志不再作为唯一门（LlmAgentLoop:1004 注释更新）。
        com.nexusai.application.agent.prompt.PromptAlignSettingsResolver r =
            ctx.sessionState().promptAlignSettingsResolver();
        Boolean v = (r == null) ? null : r.taskReminderEnabled();
        boolean gate = (v != null) ? v : TaskSystemConfig.isTodoV2Enabled();
        if (!gate) {
            return messagesForLlm;
        }
        if (log.isInfoEnabled()) {
            log.info("task_reminder 门控通过: gate={} source={} · CC messages.ts:3681 isTodoV2Enabled() 先判（DB task_reminder_enabled / fallback 会话交互判定）",
                gate, (v != null) ? "DB" : "fallback");
        }
        List<LlmAgentLoop.TaskAttachment> attachments = computeTaskReminderAttachments(ctx, state);
        if (attachments.isEmpty()) {
            return messagesForLlm;
        }
        LlmAgentLoop.TaskAttachment att = attachments.get(0);
        @SuppressWarnings("unchecked")
        List<Task> tasks = att.content() instanceof List
            ? (List<Task>) att.content()
            : List.of();

        // [prompt-align CTX-01] 文本与 item 格式对齐 CC messages.ts:3680-3698 case 'task_reminder'：
        //   message = CC 原串（TASK_CREATE_TOOL_NAME='TaskCreate' / TASK_UPDATE_TOOL_NAME='TaskUpdate'
        //   TaskCreateTool/constants.ts:1 + TaskUpdateTool/constants.ts:1）
        //   taskItems = tasks.map(t => `#${t.id}. [${t.status}] ${t.subject}`).join('\n')（:3682-3683）
        //   status 小写（TaskStatus.toValue() = pending/in_progress/completed，对齐 CC tasks.ts:69）
        //   message += `\n\nHere are the existing tasks:\n\n${taskItems}`（:3689-3691）——去 [] 括号包裹。
        StringBuilder sb = new StringBuilder();
        sb.append("The task tools haven't been used recently. If you're working on tasks that would benefit from tracking progress, consider using TaskCreate to add new tasks and TaskUpdate to update task status (set to in_progress when starting, completed when done). Also consider cleaning up the task list if it has become stale. Only use these if relevant to the current work. This is just a gentle reminder - ignore if not applicable. Make sure that you NEVER mention this reminder to the user\n");
        if (!tasks.isEmpty()) {
            sb.append("\n\nHere are the existing tasks:\n\n");
            for (int i = 0; i < tasks.size(); i++) {
                if (i > 0) sb.append('\n');
                Task t = tasks.get(i);
                // t.id() null 守卫：CC 模板渲染 undefined（:3682），Java 对 null id 落空串（listTasks
                //   返回已持久化任务 id 恒非空，防御即可）。
                sb.append('#').append(t.id() != null ? t.id() : "").append(". [")
                  .append(t.status().toValue()).append("] ").append(t.subject());
            }
        }
        String reminderText = sb.toString();

        List<ChatMessageDto> withReminder = new ArrayList<>(messagesForLlm);
        withReminder.add(new ChatMessageDto(
            UUID.randomUUID().toString(), null, Role.user, "system",
            reminderText, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of()));
        // reset counter so we don't nag for at least TURNS_BETWEEN_REMINDERS turns
        ctx.sessionState().setTurnsSinceLastTaskReminder(0);
        ctx.sessionState().setTurnsSinceLastTaskManagement(0);
        // record attachment（对齐 CC createAttachmentMessage({type: 'task_reminder', ...})）
        state.appendAttachment(new com.nexusai.application.agent.attachment.AttachmentMessageDto(
            null, "attachment", "task_reminder", reminderText, null, null, null));
        if (log.isInfoEnabled()) {
            log.info("LlmAgentLoop task_reminder injected: turnsSinceManagement={} turnsSinceReminder={} tasks={}",
                ctx.sessionState().turnsSinceLastTaskManagement(),
                ctx.sessionState().turnsSinceLastTaskReminder(), tasks.size());
        }
        return withReminder;
    }

    /** [P2] 核心 task_reminder 计算 · static 化自 LlmAgentLoop#computeTaskReminderAttachments。 */
    private static List<LlmAgentLoop.TaskAttachment> computeTaskReminderAttachments(AgentLoopContext ctx, AgentState state) {
        // [prompt-align CTX-02] 门控与 maybeInjectTaskReminder 同一公式（DB task_reminder_enabled →
        //   fallback isTodoV2Enabled）——防御双入口一致（CC messages.ts:3681 先判 isTodoV2Enabled）。
        com.nexusai.application.agent.prompt.PromptAlignSettingsResolver r =
            ctx.sessionState().promptAlignSettingsResolver();
        Boolean v = (r == null) ? null : r.taskReminderEnabled();
        boolean gate = (v != null) ? v : TaskSystemConfig.isTodoV2Enabled();
        if (!gate || state == null) {
            return List.of();
        }
        List<ChatMessageDto> messages = state.rawMessages();
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        LlmAgentLoop.TaskReminderTurnCounts counts = getTaskReminderTurnCounts(state, messages);
        if (counts.turnsSinceManagement() < ctx.sessionState().taskReminderConfig().turnsSinceWrite()
            || counts.turnsSinceReminder() < ctx.sessionState().taskReminderConfig().turnsBetweenReminders()) {
            return List.of();
        }
        // [S1-T11] 会话/身份**显式**取自 state（原无会话形参版本已删除）：
        //   sessionId = state.sessionId()（会话级任务列表，不再回退全进程共享 UUID）；
        //   teammate 身份 = 本会话最后一次 per-turn TUC 的显式字段（主会话/cron 路径恒 null）。
        List<Task> tasks = listTasks(ctx.sessionState().taskService(),
            TaskSystemConfig.getDefaultTaskListId(
                state.sessionId(),
                state.currentToolUseContext() != null
                    ? state.currentToolUseContext().teammateIdentity() : null));
        if (tasks == null || tasks.isEmpty()) {
            return List.of();
        }
        List<LlmAgentLoop.TaskAttachment> result = new ArrayList<>(1);
        result.add(new LlmAgentLoop.TaskAttachment("task_reminder", tasks, tasks.size()));
        return result;
    }

    /** [P2] 反向扫描 messages + attachments 计算 task reminder turn 计数 · static 化自 LlmAgentLoop。 */
    private static LlmAgentLoop.TaskReminderTurnCounts getTaskReminderTurnCounts(AgentState state, List<ChatMessageDto> messages) {
        int turnsSinceManagement = 0;
        int turnsSinceReminder = 0;
        boolean foundManagement = false;
        boolean foundReminder = false;

        if (messages != null) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                ChatMessageDto m = messages.get(i);
                if (m == null) {
                    continue;
                }
                if (m.role() == com.nexusai.model.session.dto.Role.assistant) {
                    // Check for TaskCreate/TaskUpdate BEFORE incrementing counter
                    if (!foundManagement && m.toolCalls() != null) {
                        for (com.nexusai.model.session.dto.ToolCallDto tc : m.toolCalls()) {
                            if (tc == null) continue;
                            String n = tc.name();
                            if ("TaskCreate".equals(n) || "TaskUpdate".equals(n)) {
                                foundManagement = true;
                                break;
                            }
                        }
                    }
                    if (!foundManagement) {
                        turnsSinceManagement++;
                    }
                    if (!foundReminder) {
                        turnsSinceReminder++;
                    }
                }
                if (foundManagement && foundReminder) {
                    break;
                }
            }
        }

        if (!foundReminder && state != null) {
            List<com.nexusai.application.agent.attachment.AttachmentMessageDto> attachments = state.attachments();
            for (int i = attachments.size() - 1; i >= 0; i--) {
                com.nexusai.application.agent.attachment.AttachmentMessageDto a = attachments.get(i);
                if (a != null && "task_reminder".equals(a.type())) {
                    foundReminder = true;
                    break;
                }
            }
        }

        return new LlmAgentLoop.TaskReminderTurnCounts(turnsSinceManagement, foundReminder ? 0 : turnsSinceReminder);
    }

    /** [P2] 列出 task 列表 · taskService 为 null 时返回空列表（降级不注入 reminder）。 */
    private static List<Task> listTasks(TaskService taskService, String taskListId) {
        if (taskService == null || taskListId == null) {
            return List.of();
        }
        try {
            List<Task> tasks = taskService.listTasks(taskListId);
            return tasks != null ? tasks : List.of();
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("listTasks({}) failed: {}", taskListId, e.getMessage());
            }
            return List.of();
        }
    }

    /** 截断字符串（static 化自 LlmAgentLoop#abbreviate）。 */
    private static String abbreviate(String s, int max) {
        if (s == null) return "(null)";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…(" + s.length() + ")";
    }

    /** JsonNode → String（static 化自 LlmAgentLoop#jsonNodeToString）。 */
    private static String jsonNodeToString(JsonNode node) {
        if (node == null) return "{}";
        try {
            return JSON.writeValueAsString(node);
        } catch (Exception e) {
            return node.toString();
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // [H7-arch Phase 5-2 P3-⑤] base-TUC 线程化 + 重方法 static 化
    //   原 Behaviors（已删）2 个重方法（buildStreamingExecutor / handleToolCallsTurn）+ 私有辅助
    //   （toolExecContext / runTools / applyToolResultBudget 等）从 LlmAgentLoop 提升为
    //   static-with-ctx。工具来源 = per-turn TUC 的 availableTools()（对齐 CC toolUseContext.
    //   options.tools），经 ToolRegistry.from 适配，不再读 ctx.toolRegistry()。
    // ════════════════════════════════════════════════════════════════════

    /**
     * 从 base TUC 派生每轮 per-turn TUC · static 化自 LlmAgentLoop#toolExecContext（P3-⑤ 线程化）。
     *
     * <p><b>每轮派生</b>：queryTracking stamp（A2 已有）+ messages 快照（state.rawMessages()）+
     * permission context 重建（ctx.permissionContextBuilder()）。会话 UI/C2/session 回调、
     * abortController、availableTools、nonInteractiveSession、onCompactProgress 均从 base TUC
     * 继承（会话级不变）。派生结果经 {@code state.setCurrentToolUseContext} stamp（对齐 CC
     * state.toolUseContext query.ts:1715-1727），供 SubagentTool 读为 parentTUC。
     *
     * @param ctx           loop 基础设施（permissionContextBuilder 来源）
     * @param baseTuc       入口一次性构造的完整 base TUC（会话 UI/C2/session 回调载体）
     * @param state         AgentState（messages 快照来源 + stamp 目标）
     * @param queryTracking 本轮 queryTracking（loop 已递增，null-safe）
     * @return per-turn TUC（baseTuc null / state null → null）
     */
    public static com.nexusai.application.agent.tool.ToolUseContext toolExecContext(
            AgentLoopContext ctx,
            com.nexusai.application.agent.tool.ToolUseContext baseTuc,
            AgentState state,
            Map<String, Object> queryTracking) {
        if (baseTuc == null || state == null) {
            return null;
        }
        // [对抗核验 H13-GAP-1 v3] hook agent 专属 permCtx 保留（不重建）· 对齐 CC getAppState override。
        //   ExecAgentHook 构造的 base TUC 携带 mode=DONT_ASK 的专属 permCtx（父规则 ∪ Read + dontAsk）。
        //   若照常走 builder 重建（恒返回 DEFAULT mode 空规则）, hook 的 Read(transcriptPath) 规则会丢失
        //   → DONT_ASK 下 Read 被 R26 hook 层拒绝, hook 无法读 transcript 验证条件。
        //   识别信号: 仅 ExecAgentHook 构造 mode=DONT_ASK 的 ToolPermissionContext（builder 从不产 DONT_ASK）。
        com.nexusai.application.agent.permission.ToolPermissionContext basePermCtx = baseTuc.permissionContext();
        if (basePermCtx != null && basePermCtx.mode() == PermissionMode.DONT_ASK) {
            if (log.isDebugEnabled()) {
                log.debug("AgentLoopContext toolExecContext: hook agent DONT_ASK permCtx 保留 (不重建)");
            }
            // [D10 双视图] 选边 = modelView()（模型面）：CC query.ts:744-746 把
            //   toolUseContext.messages **重新绑定**为 messagesForQuery —— per-turn TUC 是
            //   工具（SnipTool 数目标 user / SubagentTool 取 fork 上下文）与 fork 的上下文来源，
            //   必须是投影面，否则被 snip 删除 / pre-boundary 内容经工具通道回流。
            com.nexusai.application.agent.tool.ToolUseContext hookTuc = baseTuc
                .withQueryTracking(queryTracking)
                .withMessages(state.modelView())
                // [sendmessage-cross-session · B] peer 来源随 per-turn TUC 透传（与主分支同口径）。
                .withPeerExecutionOrigin(effectivePeerOrigin(baseTuc, state));
            state.setCurrentToolUseContext(hookTuc);
            return hookTuc;
        }
        // [P3-⑤] permission context 每轮重建 · 对齐 CC 每轮 rebuildPermissionContext
        com.nexusai.application.agent.permission.ToolPermissionContext permCtx = null;
        PermissionMode permMode = baseTuc.permissionMode();
        if (ctx.permissionContextBuilder() != null) {
            try {
                // [H9-v2 未登记缺口] awaitAutomatedChecksBeforeDialog 生产来源 · 对齐 CC
                // runAgent.ts:457-464 — bubble mode (fork 子 agent 冒泡 = CC 异步后台 agent
                // 且能弹窗) 置 true: 先 await 自动化检查再弹窗. 非 bubble → false (主线程/同步子 agent).
                boolean awaitAutomatedChecks =
                    baseTuc.permissionMode() == PermissionMode.BUBBLE;
                // [H9 v3 Gap①] 把 base TUC 的 permissionMode 显式传入 buildPermissionContext,
                // 让重建后的 permCtx.mode() 携带 BUBBLE — 否则 permMode = permCtx.mode() 会把
                // BUBBLE 覆盖回 DEFAULT, per-turn TUC permissionMode() 恒 DEFAULT, gate 的
                // bubble 分支 (ToolPermissionGate L680) 与 coordinator 分支 (L522) 生产不可达.
                // [B-2] shouldAvoidPermissionPrompts 每轮保真 · 对齐 CC runAgent.ts:440-451:
                //   SubagentExecutor 已把 flag 写入子 base TUC permCtx (standalone 亦有最小载体),
                //   此处读 base 透传 builder — 防每轮重建 (旧实现硬编码 false) 把 flag 覆盖回 false.
                boolean shouldAvoidPrompts = baseTuc.permissionContext() != null
                    && baseTuc.permissionContext().shouldAvoidPermissionPrompts();
                // [F1-BY] isBypassPermissionsModeAvailable 保留 base 值（对齐 CC per-turn 保留语义：
                //   applyPermissionUpdate setMode {...context, mode} spread，PermissionUpdate.ts:60-67）。
                //   不再经 4 参重载硬编码 true，否则 org/settings 启动时禁用 bypass 会在 per-turn
                //   重建被翻回 true（CheckLayer2a_BypassMode:80 禁用门失效）。base permCtx==null → false
                //   （对齐 CC Tool.ts:147 默认 false）。
                boolean baseBypassAvailable = baseTuc.permissionContext() != null
                    && baseTuc.permissionContext().isBypassPermissionsModeAvailable();
                permCtx = ctx.permissionContextBuilder().buildPermissionContext(state,
                    awaitAutomatedChecks, baseTuc.permissionMode(), shouldAvoidPrompts,
                    baseBypassAvailable);
                // [P0-2 + 批 A2] 合并 appState 的会话级授权到 per-turn permCtx ·
                //   对齐 CC setToolPermissionContext（PermissionContext.ts:139-147）+
                //   SkillTool.ts:790-801 (contextModifier 改 appState.toolPermissionContext).
                //   批 A2 起由「只搬 COMMAND 一个桶」扩为「8 source 全桶 + mode + 附加目录」，
                //   使 destination=SESSION 的授权（文件类「本会话允许」）真正跨轮存活。
                permCtx = mergeAppStatePermissionRules(baseTuc, permCtx);
                if (permCtx != null) {
                    permMode = permCtx.mode();
                }
            } catch (Exception e) {
                log.warn("AgentLoopContext toolExecContext permission rebuild failed, fallback to base: {}",
                    e.getMessage());
            }
        }
        // [openai-lazy 乙-1] 解析当前 turn 目标 provider 类型 · 单一来源 ModelConfigResolver.resolveProviderType。
        //   R8（2026-09-11）后的真实消费方（渲染侧已无 provider 分支 —— ToolSearchTool 对齐 CC
        //   ToolSearchTool.ts:462-469「零分支恒发 tool_reference」）：
        //     (1) LlmAgentLoop.llmToolsArray 门控 AND：
        //         isToolSearchEnabled(...) && ToolSearchService.toolReferenceUsable(本字段, modelName)
        //         —— 非 anthropic / 判不出 → useToolSearch=false → 排除 ToolSearch + 其余工具完整 schema 内联直发；
        //     (2) PostCompactAttachmentRestorer 两处 gate（deferred_tools_delta / chrome instructions）。
        //   解析值语义：resolver null / modelName null-blank / DB 未命中 / provider 未 enabled / apiKey 空 → null。
        //   注意 ModelConfigResolver.resolve 内 provider.type==null 会回落 "openai_compatible"（既有契约，本轮不动）——
        //   该回落会掩盖「anthropic provider 但 type 未填」的情形，使其静默退化为无 tool search。
        String resolvedProviderType = com.nexusai.infra.llm.ModelConfigResolver.resolveProviderType(
            ctx.modelConfigResolver(), state.currentModel());
        if (resolvedProviderType == null) {
            log.warn("[openai-lazy 乙-1] provider 类型解析不出 → toolReferenceUsable 判不支持 → tool search 对本轮关闭"
                    + "（保守退化，工具不会丢，但失去懒加载）: sessionId={} currentModel={}",
                state.sessionId(),
                state.currentModel() != null ? state.currentModel() : "(null)");
        }
        com.nexusai.application.agent.tool.ToolUseContext perTurnTuc = baseTuc
            .withQueryTracking(queryTracking)
            // [D10 双视图] 选边 = modelView()（模型面）：CC query.ts:744-746 把
            //   toolUseContext.messages 重新绑定为 messagesForQuery（本方法 JavaDoc :1304 同义）。
            .withMessages(state.modelView())
            .withPermissionContext(permCtx, permMode)
            // [openai-lazy] 注入当前 turn 有效模型名（模型能力解析消费：ReadFileTool / fork 直传等）。
            //   state.currentModel() = LlmAgentLoop doRun 入口 + 每轮 effectiveModel 覆盖写。
            .withEffectiveModelName(state.currentModel())
            // [openai-lazy 乙-1] 注入当前 turn 目标 provider 类型（消费方见上方解析处注释）。
            .withEffectiveProviderType(resolvedProviderType)
            // [sendmessage-cross-session · B] peer 来源：base TUC 的初始值 + **轮内更新**
            //   （drain 收到 peer 项时写 state.peerExecutionOrigin，本行使<b>后续每一轮</b>的
            //   per-turn TUC 立即带上该来源；C 批守卫在工具 execute 前读同一字段）。
            //   同值短路：非 peer 回合零新实例。
            .withPeerExecutionOrigin(effectivePeerOrigin(baseTuc, state));
        state.setCurrentToolUseContext(perTurnTuc);
        if (log.isDebugEnabled()) {
            log.debug("AgentLoopContext toolExecContext stamp: sessionId={} queryTracking={} effectiveModel={} effectiveProviderType={}",
                state.sessionId(),
                perTurnTuc.queryTracking() != null ? perTurnTuc.queryTracking() : "(null)",
                perTurnTuc.effectiveModelName() != null ? perTurnTuc.effectiveModelName() : "(null)",
                perTurnTuc.effectiveProviderType() != null ? perTurnTuc.effectiveProviderType() : "(null)");
        }
        return perTurnTuc;
    }

    /**
     * [sendmessage-cross-session · B] per-turn TUC 的 peer 来源取值：
     * <b>state 优先（drain 轮内更新），base 兜底</b>。
     *
     * <p>为什么两源：base TUC 是 run 入口按 {@code RunRequest.peerExecutionOrigin} 盖的值（本 run 起始
     * 来源）；mid-turn 若在同一 run 里收到 peer 消息，{@code LlmAgentLoop.drainAndInjectQueued} 会把
     * 新来源写到 {@code state.peerExecutionOrigin}（sticky），后续工具轮必须以它为准 —— 否则「用户轮里
     * 收到 peer」时守卫仍按用户轮判（漏防）。二源同值时不产生新实例（withPeerExecutionOrigin 短路）。
     *
     * @param baseTuc run 入口的 base TUC（可 null）
     * @param state   本 run 状态（可 null）
     * @return 本轮生效的 peer 来源；两者皆无 → null（非 peer 回合）
     */
    private static com.nexusai.application.agent.messaging.PeerExecutionOrigin effectivePeerOrigin(
            com.nexusai.application.agent.tool.ToolUseContext baseTuc, AgentState state) {
        if (state != null && state.peerExecutionOrigin() != null) {
            return state.peerExecutionOrigin();
        }
        return baseTuc != null ? baseTuc.peerExecutionOrigin() : null;
    }

    /**
     * [P0-2 + 批 A2] 把 appState 里的会话级权限上下文合并进 per-turn permCtx ·
     * 对齐 CC {@code PermissionContext.persistPermissions}（PermissionContext.ts:139-147：
     * {@code persistPermissionUpdates} → {@code applyPermissionUpdates} →
     * {@code setToolPermissionContext}）+ SkillTool.ts:790-801（contextModifier 改
     * {@code appState.toolPermissionContext.alwaysAllowRules.command}）。
     *
     * <p><b>WHY（批 A2 · SESSION 死目的地）</b>：CC 的 {@code appState.toolPermissionContext}
     * 是<b>长效对象</b>——「Yes, allow all edits during this session」(destination=session) /
     * 「Always allow Read(…)」等授权经 {@code setToolPermissionContext} 写入 appState 后，
     * 后续每次权限检查都读同一对象。Java 端 per-turn permCtx 由
     * {@link PermissionContextBuilder} <b>每轮从盘重建</b>（只遍历 source loader，不读 appState，
     * PermissionContextBuilder.java:346-379）⇒ 只写进 appState 的 SESSION 规则 / mode /
     * 附加目录在<b>下一轮全部丢失</b>（点了等于没点）。
     *
     * <p><b>合并语义（是叠加，不是替换）</b>：{@code permCtx} 是<b>基座</b>（每轮从盘重读
     * user / project / local 三条桶的既有语义不破），appState 侧只做叠加：
     * <ol>
     *   <li><b>allow / deny / ask 三条桶 × 全 source</b> union —— 原先只搬 {@code COMMAND}
     *       一个桶（技能 allowedTools），扩到 8 个 source（CC 桶 key 即归属）。这是 SESSION
     *       {@code addRules} 跨轮存活的主通道；</li>
     *   <li><b>mode</b> —— appState 侧的 setMode 结果胜出（CC {@code applyPermissionUpdate}
     *       case {@code 'setMode'} 直接改 {@code context.mode}，PermissionUpdate.ts:59-67）。
     *       这是文件类「Yes, allow all edits during this session」=
     *       {@code SetMode(session, acceptEdits)}（PermissionUpdates.java:254-255）生效的必要条件；
     *       plan 模式的 {@code setMode(session, plan)}（EnterPlanModeTool.java:278-292）同路；</li>
     *   <li><b>additionalWorkingDirectories</b> —— SESSION {@code addDirectories}
     *       （「允许本会话访问该目录」，PermissionUpdates.java:262-263）叠加（putIfAbsent，不删既有）。</li>
     * </ol>
     *
     * <p><b>刻意不取</b> appState 侧的 {@code isBypassPermissionsModeAvailable} /
     * {@code shouldAvoidPermissionPrompts} / {@code awaitAutomatedChecksBeforeDialog} /
     * {@code strippedDangerousRules} / {@code prePlanMode}：这 5 个字段由调用方按 base TUC
     * 逐轮保真（F1-BY / B-2 / H9-v2），取 appState 值会回归。
     *
     * <p><b>BUBBLE 守卫</b>：fork 子 agent（{@code permissionMode='bubble'}）的
     * {@code shareSetAppState=true}（SubagentExecutor.java:1696 {@code !isAsync}，fork 定义
     * {@code background=empty} ⇒ isAsync=false），其「本会话允许」授权会写回<b>父</b> appState，
     * 而回写的 ctx 带的是子 agent 自己的 {@code mode=BUBBLE}。BUBBLE 是 fork 子 agent 的
     * <b>冒泡内部标记</b>（CC types/permissions.ts:34-41 的用户可寻址集合不含 bubble；
     * PermissionUpdatePersister.java:269 同判 AUTO/BUBBLE 为 internal），不是主循环的授权模式
     * ⇒ 不得采纳，否则顶层 gate 的 bubble 分支（ToolPermissionGate.java:1224
     * {@code ctx.permissionMode()==BUBBLE}）会在主线程误触发。
     *
     * <p><b>不落盘</b>：本方法只读 appState 内存快照、不写任何 settings 文件 ——
     * SESSION 仍然不持久化（CC {@code supportsPersistence} 只认 user/project/localSettings，
     * PermissionUpdate.ts:208-216）。
     *
     * <p><b>生命周期边界（批 A2 已知残留）</b>：appState 载体 = {@code LlmAgentLoop.appStateRef}
     * （实例字段，LlmAgentLoop.java:626），而 LlmAgentLoop 是 prototype bean
     * （每 send 新实例，ChatService.java:900 {@code loopProvider.getObject()}）⇒ 本合并保证的是
     * <b>同一次 run 内跨轮</b>（do-while 迭代，LlmAgentLoop.java:5981）存活；跨用户消息（跨 send）
     * 不在本批范围。同轮内第 2+ 个 tool call 亦不即时生效（per-turn ctx 每轮只构造一次）。
     *
     * <p><b>空安全</b>：appState 无 toolPermissionContext / 无任何叠加项 / getAppState 抛异常
     * → 原样返回 permCtx（不阻断 per-turn 构建；异常 fail-loud 以 warn 日志暴露）。
     *
     * @param baseTuc  loop base TUC（getAppState 桥接会话 appStateRef 快照）
     * @param permCtx  重建后的 per-turn permission context
     * @return 叠加 appState 会话级授权后的 permCtx；无叠加项时原样返回（同一实例）
     */
    private static com.nexusai.application.agent.permission.ToolPermissionContext
            mergeAppStatePermissionRules(
            com.nexusai.application.agent.tool.ToolUseContext baseTuc,
            com.nexusai.application.agent.permission.ToolPermissionContext permCtx) {
        if (baseTuc == null || permCtx == null) {
            return permCtx;
        }
        try {
            Map<String, Object> snapshot = baseTuc.getAppState().apply(null);
            if (snapshot == null) {
                return permCtx;
            }
            Object tpcObj = snapshot.get("toolPermissionContext");
            if (!(tpcObj instanceof com.nexusai.application.agent.permission.ToolPermissionContext tpc)) {
                return permCtx;
            }
            // ① 三条 behavior 桶 × 全 source union（per-turn 基座优先，appState 只做叠加去重）
            Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                    Set<com.nexusai.application.agent.permission.PermissionRule>> allow =
                mergeAppStateRuleBuckets(permCtx.alwaysAllowRules(), tpc.alwaysAllowRules());
            Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                    Set<com.nexusai.application.agent.permission.PermissionRule>> deny =
                mergeAppStateRuleBuckets(permCtx.alwaysDenyRules(), tpc.alwaysDenyRules());
            Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                    Set<com.nexusai.application.agent.permission.PermissionRule>> ask =
                mergeAppStateRuleBuckets(permCtx.alwaysAskRules(), tpc.alwaysAskRules());
            // ② mode：appState 侧 setMode 胜出（BUBBLE 守卫见方法 javadoc）
            PermissionMode mode = (tpc.mode() != null && tpc.mode() != PermissionMode.BUBBLE)
                ? tpc.mode() : permCtx.mode();
            // ③ 附加工作目录：SESSION addDirectories 叠加（既有目录优先，不覆盖不删）
            Map<String, com.nexusai.application.agent.permission.AdditionalWorkingDirectory> dirs =
                mergeAppStateWorkingDirectories(permCtx.additionalWorkingDirectories(),
                    tpc.additionalWorkingDirectories());

            boolean unchanged = mode == permCtx.mode()
                && allow.equals(permCtx.alwaysAllowRules())
                && deny.equals(permCtx.alwaysDenyRules())
                && ask.equals(permCtx.alwaysAskRules())
                && dirs.equals(permCtx.additionalWorkingDirectories());
            if (unchanged) {
                return permCtx;
            }
            if (log.isDebugEnabled()) {
                log.debug("AgentLoopContext mergeAppStatePermissionRules: sessionId={} 合并 appState 会话级授权"
                        + " (allow {}→{} / deny {}→{} / ask {}→{} 条, 附加目录 {}→{}, mode {}→{})",
                    baseTuc.sessionId(), countRules(permCtx.alwaysAllowRules()), countRules(allow),
                    countRules(permCtx.alwaysDenyRules()), countRules(deny),
                    countRules(permCtx.alwaysAskRules()), countRules(ask),
                    permCtx.additionalWorkingDirectories().size(), dirs.size(),
                    permCtx.mode(), mode);
            }
            return new com.nexusai.application.agent.permission.ToolPermissionContext(
                mode, allow, deny, ask, dirs,
                permCtx.isBypassPermissionsModeAvailable(),
                permCtx.isAutoModeAvailable(), permCtx.strippedDangerousRules(),
                permCtx.shouldAvoidPermissionPrompts(), permCtx.awaitAutomatedChecksBeforeDialog(),
                permCtx.prePlanMode());
        } catch (Exception e) {
            log.warn("AgentLoopContext mergeAppStatePermissionRules failed, fallback permCtx: {}",
                e.toString());
            return permCtx;
        }
    }

    /**
     * [批 A2] 规则桶叠加：{@code base} 全量保留（每轮从盘重读的既有语义），{@code overlay}
     * 逐 source 逐规则 union 进去（{@link com.nexusai.application.agent.permission.PermissionRule}
     * record 逐字段 equals 天然去重）。
     *
     * @param base    per-turn 重建结果（基座）
     * @param overlay appState 侧快照（叠加）
     * @return 叠加后的新 map（调用方负责去重判断）；overlay 为空时返回 {@code base} 原实例
     */
    private static Map<com.nexusai.application.agent.permission.PermissionRuleSource,
            Set<com.nexusai.application.agent.permission.PermissionRule>> mergeAppStateRuleBuckets(
            Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                Set<com.nexusai.application.agent.permission.PermissionRule>> base,
            Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                Set<com.nexusai.application.agent.permission.PermissionRule>> overlay) {
        if (overlay == null || overlay.isEmpty()) {
            return base;
        }
        Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                Set<com.nexusai.application.agent.permission.PermissionRule>> merged =
            new EnumMap<>(com.nexusai.application.agent.permission.PermissionRuleSource.class);
        base.forEach((source, rules) -> merged.put(source, new LinkedHashSet<>(rules)));
        overlay.forEach((source, rules) -> {
            if (rules == null || rules.isEmpty()) {
                return;
            }
            merged.computeIfAbsent(source, k -> new LinkedHashSet<>()).addAll(rules);
        });
        return merged;
    }

    /**
     * [批 A2] 附加工作目录叠加：{@code base}（symlink PWD 注入等）优先，{@code overlay}
     * （appState 侧 SESSION {@code addDirectories}）按路径 putIfAbsent 补入。
     *
     * <p>不删任何既有目录（移除走 {@code removeDirectories} 更新，与 CC
     * PermissionUpdate.ts:104-120 同语义）。
     *
     * @param base    per-turn 重建的目录集
     * @param overlay appState 侧目录集
     * @return 叠加后的新 map；overlay 为空时返回 {@code base} 原实例
     */
    private static Map<String, com.nexusai.application.agent.permission.AdditionalWorkingDirectory>
            mergeAppStateWorkingDirectories(
            Map<String, com.nexusai.application.agent.permission.AdditionalWorkingDirectory> base,
            Map<String, com.nexusai.application.agent.permission.AdditionalWorkingDirectory> overlay) {
        if (overlay == null || overlay.isEmpty()) {
            return base;
        }
        Map<String, com.nexusai.application.agent.permission.AdditionalWorkingDirectory> merged =
            new java.util.LinkedHashMap<>(base);
        overlay.forEach(merged::putIfAbsent);
        return merged;
    }

    /**
     * [批 A2] 数所有 source 的 rule 总数（合并 debug 日志用）。
     *
     * @param map source → rule set 映射
     * @return 所有 source 的 rule 总数
     */
    private static int countRules(
            Map<com.nexusai.application.agent.permission.PermissionRuleSource,
                Set<com.nexusai.application.agent.permission.PermissionRule>> map) {
        if (map == null) {
            return 0;
        }
        int total = 0;
        for (Set<com.nexusai.application.agent.permission.PermissionRule> rules : map.values()) {
            total += rules.size();
        }
        return total;
    }

    /**
     * 构建 streaming 工具执行器 · static 化自 LlmAgentLoop#buildStreamingExecutor（P3-⑤）。
     *
     * <p>工具来源 = {@code perTurnTuc.availableTools()}（对齐 CC toolUseContext.options.tools），
     * 经 {@link ToolRegistry#from(List)} 适配为临时隔离 registry；守卫从原 {@code toolRegistry == null}
     * 改为 {@code perTurnTuc == null || perTurnTuc.availableTools().isEmpty()}。gate/hook/sanitizer/
     * validator/telemetry/transcriptClassifierEnabled 均从 {@link #toolExecutionBeans()} 读取。
     *
     * @param ctx              loop 基础设施（ToolExecutionBeans + hookRegistry）
     * @param perTurnTuc       本轮 per-turn TUC（executor 的 tool ctx + 工具来源）
     * @param state            AgentState（lineage + extended result apply）
     * @return StreamingToolExecutor；perTurnTuc 无工具时返回 null（调用方跳过）
     */
    public static StreamingToolExecutor buildStreamingExecutor(AgentLoopContext ctx,
            com.nexusai.application.agent.tool.ToolUseContext perTurnTuc,
            AgentState state,
            String turnAssistantId,
            java.util.function.BiConsumer<AgentToolResult<?>, String> extendedHandler,
            boolean deferredModifier,
            AgentOptions agentOptions,
            ForkSubagentMessages.Message assistantMessage) {
        // [5b] 8 参兼容入口 · canUseTool=null → 回落 beans.permissionGate（三路生产路径逐位不变）
        return buildStreamingExecutor(ctx, perTurnTuc, state, turnAssistantId, extendedHandler,
            deferredModifier, agentOptions, assistantMessage, null);
    }

    /**
     * [5b · canUseTool 通道] 9 参 buildStreamingExecutor · 透传受限 canUseTool 覆盖。
     *
     * <p><b>优先级（本方法即优先级决策点）</b>：{@code canUseToolOverride}（来自
     * {@code QueryParams.canUseTool}，CC 第 5 必填字段 query.ts:243）<b>优先于</b>
     * 单例 {@code beans.permissionGate()} —— 对齐 CC {@code StreamingToolExecutor(tools,
     * canUseTool, toolUseContext)}（query.ts:763）：CC 侧 executor 只持调用方给的 canUseTool，
     * 没有"单例 gate"这一层；Java 的 gate 只是 canUseTool 的<b>默认实现</b>。
     *
     * <p><b>未传（null）时零行为变化</b>：gate 解析路径（beans.permissionGate → createSpringBean
     * fallback → null）与日志逐位不变，executor 内层决策表达式在 canUseTool==null 时与 5b 前
     * 逐位等价 → 主线程 / 子代理 / hook agent 三条生产路径行为不变。
     *
     * @param ctx                 loop 基础设施（ToolExecutionBeans + hookRegistry）
     * @param perTurnTuc          本轮 per-turn TUC（executor 的 tool ctx + 工具来源）
     * @param state               AgentState（lineage + extended result apply）
     * @param turnAssistantId     本轮 assistant 消息 id
     * @param extendedHandler     ExtendedToolResult 应用回调
     * @param deferredModifier    deferred context modifier 开关
     * @param agentOptions        子代理执行上下文（可 null）
     * @param assistantMessage    完整 assistant 消息回调载体（可 null）
     * @param canUseToolOverride  受限 canUseTool 覆盖（null → 回落 beans.permissionGate，现状）
     * @return StreamingToolExecutor；perTurnTuc 无工具时返回 null（调用方跳过）
     * @since 5b
     */
    public static StreamingToolExecutor buildStreamingExecutor(AgentLoopContext ctx,
            com.nexusai.application.agent.tool.ToolUseContext perTurnTuc,
            AgentState state,
            String turnAssistantId,
            java.util.function.BiConsumer<AgentToolResult<?>, String> extendedHandler,
            boolean deferredModifier,
            AgentOptions agentOptions,
            ForkSubagentMessages.Message assistantMessage,
            com.nexusai.application.agent.permission.hook.HookPermissionResolver.CanUseTool canUseToolOverride) {
        if (perTurnTuc == null || perTurnTuc.availableTools().isEmpty()) {
            return null;
        }
        ToolExecutionBeans beans = ctx.toolExecutionBeans();
        ToolPermissionGate gate;
        if (beans != null && beans.permissionGate() != null) {
            gate = beans.permissionGate();
        } else if (beans != null && beans.permissionPipeline() != null && beans.permissionPrompter() != null) {
            // [Session H9] createSpringBean 3 参重载 · 让 gate 的 logPermissionDecision
            //   遥测 (tengu_* 事件 + code-edit counter) 持有真实 telemetry
            // [canUseTool v2] 6 参重载 · 生产接线三 handler
            //   (coordinator / swarm / interactive 不再是恒 null 死路径)
            // [REV-FIX-4 WF-3 缝隙2] 8 参重载 · 追加 ctx.hookRegistry() 让 headless 场景
            //   PermissionRequest hook 链生产接线（对齐 CC permissions.ts:932-951：headless
            //   恒先跑 hook 链，无 hook 决策才 auto-deny asyncAgent）
            gate = ToolPermissionGate.createSpringBean(
                beans.permissionPipeline(), beans.permissionPrompter(),
                beans.telemetry(),
                beans.coordinatorHandler(),
                beans.swarmWorkerHandler(),
                beans.interactiveHandler(),
                beans.bashClassifierFeature(),
                ctx.hookRegistry());
            if (log.isDebugEnabled()) {
                log.debug("AgentLoopContext buildStreamingExecutor: gate 走 createSpringBean fallback, "
                        + "hookRegistry={}（headless PermissionRequest hook 链{}）",
                    ctx.hookRegistry() != null,
                    ctx.hookRegistry() != null ? "已接线" : "未注入→auto-deny");
            }
        } else {
            gate = null;
        }
        StreamingToolExecutor exec = new StreamingToolExecutor(
            ToolRegistry.from(perTurnTuc.availableTools()),
            perTurnTuc,
            extendedHandler != null
                ? extendedHandler
                : (er, id) -> ToolResultApplier.apply(er, state.rawMessages(), state, id),
            gate,
            canUseToolOverride,
            ctx.hookRegistry());
        exec.setSubagentExecutionContext(agentOptions, assistantMessage);
        if (beans != null && beans.telemetry() != null) {
            exec.setTelemetry(beans.telemetry());
        }
        // [P2-1] hook 抛错时 telemetry 埋点注入到 HookRegistry 层（loop 外层 catch 不可达）
        if (beans != null && beans.telemetry() != null && ctx.hookRegistry() != null) {
            ctx.hookRegistry().setTelemetry(beans.telemetry());
        }
        exec.setAgentState(state);
        // [工具调用实时推] 注入 tool_stream 推送通道 · 仅按 wsTemplate 存在门控 (不依赖
        //   streamingToolExecution gate, executor 两路径都建). background task topic
        //   (/topic/tasks/{taskId}/stream, setTaskStreamContext) 同机制生效,
        //   streamUserMessageId=null 时事件字段被 @JsonInclude(NON_NULL) 省略.
        //   assistantMessageId 不在此注入 — 经 t.parent.assistantMessageId()
        //   (LlmAgentLoop turnAssistantId 逐工具注入 ToolParent) 取.
        if (ctx.wsTemplate() != null && ctx.streamTopic() != null) {
            exec.setToolStreamPublisher(ctx.wsTemplate(), ctx.streamTopic(),
                ctx.streamSessionId(), ctx.streamUserMessageId());
        }
        if (beans != null && beans.inputSanitizer() != null) {
            exec.setInputSanitizer(beans.inputSanitizer());
        }
        if (beans != null && beans.inputValidator() != null) {
            exec.setInputValidator(beans.inputValidator());
        }
        exec.setDeferContextModifier(deferredModifier);
        if (ctx.hookRegistry() != null) {
            exec.setPermissionDeniedHookExecutor(
                new com.nexusai.application.agent.permission.PermissionDeniedHookExecutor(ctx.hookRegistry()));
        }
        exec.setRetryMessageFactory(new com.nexusai.application.agent.permission.RetryMessageFactory());
        exec.setTranscriptClassifierEnabled(beans != null && beans.transcriptClassifierEnabled());
        // [H8 v2 补全 H8-GAP-1] Bash sandbox manager → HookPermissionResolver 的 sandbox auto-allow
        //   (CC permissions.ts:1186-1205); null-safe (无 bean 时 sandbox 语义关闭 = 登记前行为)
        if (beans != null && beans.sandboxManager() != null) {
            exec.setSandboxManager(beans.sandboxManager());
        }
        if (log.isDebugEnabled()) {
            log.debug("AgentLoopContext buildStreamingExecutor: telemetry={} gate={} hook={} sanitizer={} validator={} deferred={} assistantId={} tools={}",
                beans != null && beans.telemetry() != null, gate != null, ctx.hookRegistry() != null,
                beans != null && beans.inputSanitizer() != null, beans != null && beans.inputValidator() != null,
                deferredModifier, abbreviate(turnAssistantId, 12), perTurnTuc.availableTools().size());
        }
        if (canUseToolOverride != null) {
            // [5b] 受限 canUseTool 覆盖生效 · 决策优先级 canUseTool > gate（CC query.ts:763）
            log.info("AgentLoopContext buildStreamingExecutor: 受限 canUseTool 覆盖已生效 "
                    + "(gate={} 不被消费) tools={} · 对齐 CC query.ts:763 StreamingToolExecutor(tools, canUseTool, ctx)",
                gate != null, perTurnTuc.availableTools().size());
        }
        return exec;
    }

    /**
     * [R32-b15 Stage 2 C4] 顶层 runTools 统一入口 · static 化自 LlmAgentLoop#runTools（P3-⑤）。
     *
     * <p>streaming 路径拿已 add 的 executor 同步收集 results + drain deferred modifier；
     * fallback 路径经 {@link #buildStreamingExecutor} 新建 executor 后按 tool_call 原序 add。
     */
    private static com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome runTools(
            AgentLoopContext ctx,
            com.nexusai.application.agent.tool.ToolUseContext perTurnTuc,
            AgentState state,
            List<ToolUseBlock> toolCalls,
            String turnAssistantId,
            StreamingToolExecutor streamingExec,
            java.util.function.BiConsumer<AgentToolResult<?>, String> extendedHandler,
            AgentOptions agentOptions,
            ForkSubagentMessages.Message assistantMessage,
            java.util.function.Consumer<Tool.ToolProgress> onToolProgress,
            com.nexusai.application.agent.permission.hook.HookPermissionResolver.CanUseTool canUseTool) {
        com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome outcome;
        if (streamingExec != null) {
            streamingExec.setSubagentExecutionContext(agentOptions, assistantMessage);
            log.info("AgentLoopContext runTools 顶层入口 [streaming path]: exec.size={} calls={}",
                streamingExec.size(), toolCalls.size());
            List<com.nexusai.application.agent.tool.ToolResult> results;
            try {
                // [DEC-2 / OPD-TOOL-EX-01] streaming 路径直接消费惰性 stream (增量实现核心),
                //   替代阻塞 getRemainingResults (allOf 一次性收集 → 慢工具拖快工具).
                results = streamingExec.getRemainingResultsStream().toList();
            } catch (Exception e) {
                state.setError("tool await failed: " + e.getMessage());
                state.setExitReason(AgentState.ExitReason.STREAM_ERROR);
                log.error("AgentLoopContext tool await failed", e);
                streamingExec.applyDeferredContextModifiers(perTurnTuc);
                return new com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome(List.of(),
                    java.util.Map.copyOf(state.assistantIdByToolUseId()), java.util.Map.of(), List.of());
            }
            streamingExec.applyDeferredContextModifiers(perTurnTuc);
            outcome = new com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome(results,
                java.util.Map.copyOf(state.assistantIdByToolUseId()),
                streamingExec.getResultErrorFlags(),
                streamingExec.drainedToolUseIds());
            if (log.isInfoEnabled()) {
                log.info("AgentLoopContext runTools [streaming]: results={} lineageSize={}",
                    outcome.results().size(), outcome.assistantIdByToolUseId().size());
            }
        } else {
            log.warn("AgentLoopContext runTools 顶层入口 [fallback path]: batch mode, calls={}",
                toolCalls.size());
            StreamingToolExecutor exec = buildStreamingExecutor(ctx, perTurnTuc, state, turnAssistantId,
                extendedHandler, true /* deferredModifier */, agentOptions, assistantMessage, canUseTool);
            if (exec == null) {
                return new com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome(List.of(), java.util.Map.of(), java.util.Map.of(), List.of());
            }
            for (ToolUseBlock call : toolCalls) {
                state.bindToolUseIdToAssistantId(call.id(), turnAssistantId);
                com.nexusai.application.agent.tool.ToolParent parent =
                    com.nexusai.application.agent.tool.ToolParent.of(turnAssistantId);
                // [REW-PROGRESS R32-03] onToolProgress 注入 · CC original:
                //   toolExecution.ts:550 createProgressMessage（tool.call progress 回调 →
                //   query.ts:1380-1387 yield update.message → runAgent.ts:792-805 yield progress）。
                //   子 agent 流式路径非 null（构造 SubagentMessage.ProgressMessage 发射 messageSink）；
                //   主循环 null（CC 主循环不 yield progress 给上层）。
                exec.add(call, parent, onToolProgress);
            }
            List<com.nexusai.application.agent.tool.ToolResult> results;
            try {
                // [DEC-2 / OPD-TOOL-EX-01] fallback 路径直接消费惰性 stream (增量实现核心),
                //   与 streaming 路径一致, 避免阻塞 allOf 一次性收集.
                results = exec.getRemainingResultsStream().toList();
            } catch (Exception e) {
                state.setError("tool execution failed: " + e.getMessage());
                state.setExitReason(AgentState.ExitReason.STREAM_ERROR);
                log.error("AgentLoopContext tool execution failed", e);
                exec.applyDeferredContextModifiers(perTurnTuc);
                return new com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome(List.of(),
                    java.util.Map.copyOf(state.assistantIdByToolUseId()), java.util.Map.of(), List.of());
            }
            exec.applyDeferredContextModifiers(perTurnTuc);
            outcome = new com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome(results,
                java.util.Map.copyOf(state.assistantIdByToolUseId()),
                exec.getResultErrorFlags(),
                exec.drainedToolUseIds());
            if (log.isInfoEnabled()) {
                log.info("AgentLoopContext runTools [fallback]: results={} lineageSize={}",
                    outcome.results().size(), outcome.assistantIdByToolUseId().size());
            }
        }
        return outcome;
    }

    /**
     * [fix-toolcall-fault A/R3] 结果↔调用**按 toolUseId** 配对（静态缝 Pattern #14）。
     *
     * <p>{@code results} 与 {@code resultIds} 同序同量（{@code StreamingToolExecutor.drainedToolUseIds}
     * 契约）。为什么不能按位置：①drain 顺序 = 完成批序（并行调用快者先出），未必等于 tool_calls 的
     * index 序；②幽灵槽（流式期不入队）经 catch-up 补 add 只能落在尾部。任一情况下位置配对都会把
     * A 调用的结果写到 B 调用 id 下（内容错配）。
     *
     * @param results   执行器结果（drain 顺序）
     * @param resultIds 与 results 同序的 toolUseId（缺/短 → 该结果无主，交由配对侧补 synthetic error）
     * @return toolUseId → 结果（LinkedHashMap；重复 id 只留首个）
     */
    static java.util.Map<String, com.nexusai.application.agent.tool.ToolResult> pairResultsByToolUseId(
            java.util.List<com.nexusai.application.agent.tool.ToolResult> results,
            java.util.List<String> resultIds) {
        java.util.Map<String, com.nexusai.application.agent.tool.ToolResult> byId =
            new java.util.LinkedHashMap<>();
        if (results == null) {
            return byId;
        }
        for (int i = 0; i < results.size(); i++) {
            String rid = resultIds != null && i < resultIds.size() ? resultIds.get(i) : null;
            if (rid != null) {
                byId.putIfAbsent(rid, results.get(i));
            }
        }
        return byId;
    }

    /**
     * [R32-b15 Stage 2 C4] 唯一顶层 runTools 入口封装 · static 化自 LlmAgentLoop#handleToolCallsTurn（P3-⑤）。
     *
     * <p>处理一个含 tool_calls 的 turn：append assistant + 跑工具 + append tool results。
     * 返回 "continue" 表示让外层 loop 继续。telemetryContext 取 per-turn TUC（A2 queryTracking
     * 已 stamp + isNonInteractiveSession 继承 base TUC）。工具隔离守卫从原 {@code toolRegistry == null}
     * 改为 {@code perTurnTuc.availableTools().isEmpty()}。
     */
    public static String handleToolCallsTurn(AgentLoopContext ctx,
            com.nexusai.application.agent.tool.ToolUseContext perTurnTuc,
            AgentState state,
            AssistantMessage msg,
            String assistantText,
            int chunkCount,
            String turnAssistantId,
            StreamingToolExecutor streamingExec,
            List<ToolUseBlock> seenToolCalls,
            QuerySource querySource,
            ThinkingConfig thinkingConfig,
            Map<String, PermissionResult.Allow> allowedDecisions,
            Map<String, ToolDecisionInfo> toolDecisions,
            java.util.function.Consumer<Tool.ToolProgress> onToolProgress,
            Long reasoningDurationMs,
            Long decodeMs) {
        // [5b] 16 参兼容入口 · canUseTool=null → 回落 beans.permissionGate（三路生产路径逐位不变）
        // [D] onMessage=null → 紧凑构造器归一 no-op（本兼容入口不承载消息级回调，见 17 参入口）
        return handleToolCallsTurn(ctx, perTurnTuc, state, msg, assistantText, chunkCount,
            turnAssistantId, streamingExec, seenToolCalls, querySource, thinkingConfig,
            allowedDecisions, toolDecisions, onToolProgress, reasoningDurationMs, decodeMs, null, null);
    }

    /**
     * [5b · canUseTool 通道] 17 参 handleToolCallsTurn · 透传受限 canUseTool 覆盖。
     *
     * <p><b>为何需要</b>：本方法的 fallback 路径（{@code streamingExec == null}）会经
     * {@link #runTools} → {@link #buildStreamingExecutor} 新建 executor —— 该路径也必须
     * 拿到受限 canUseTool，否则「fork 在 streaming 关闭时权限不受限」（INV-6 破坏）。
     * 优先级与零行为变化同 8/9 参 {@code buildStreamingExecutor}。
     *
     * @param canUseTool 受限 canUseTool 覆盖（null → 回落 beans.permissionGate，现状）
     * @param onMessage  [D] 消息级回调（每条真实模型产出消息 append 时回调一条）· 本方法内是
     *                   <b>2 个发射点</b>：assistant(tool_calls) 与 tool_result（对齐 CC
     *                   forkedAgent.ts:578 消费侧 onMessage —— query() yield 的 assistant 与
     *                   user(=tool_result) 两类）。null → 紧凑构造器归一 no-op（对齐 onMessage?.()）。
     *                   沿 {@code onToolProgress} 既有参数链透传（同一范式，不新造机制）。
     * @since 5b
     */
    public static String handleToolCallsTurn(AgentLoopContext ctx,
            com.nexusai.application.agent.tool.ToolUseContext perTurnTuc,
            AgentState state,
            AssistantMessage msg,
            String assistantText,
            int chunkCount,
            String turnAssistantId,
            StreamingToolExecutor streamingExec,
            List<ToolUseBlock> seenToolCalls,
            QuerySource querySource,
            ThinkingConfig thinkingConfig,
            Map<String, PermissionResult.Allow> allowedDecisions,
            Map<String, ToolDecisionInfo> toolDecisions,
            java.util.function.Consumer<Tool.ToolProgress> onToolProgress,
            Long reasoningDurationMs,
            Long decodeMs,
            com.nexusai.application.agent.permission.hook.HookPermissionResolver.CanUseTool canUseTool,
            java.util.function.Consumer<com.nexusai.model.session.dto.ChatMessageDto> onMessage) {
        if (perTurnTuc == null || perTurnTuc.availableTools().isEmpty()) {
            state.setError("assistant returned tool_calls but per-turn TUC has no availableTools");
            state.setExitReason(AgentState.ExitReason.STREAM_ERROR);
            log.error("AgentLoopContext: {}", state.lastError());
            return "exit";
        }
        Telemetry telemetry = ctx.toolExecutionBeans() != null ? ctx.toolExecutionBeans().telemetry() : null;
        // [R32-b12 D-4] 注入 toolDecisions 到 StreamingToolExecutor（decision_source/type 埋点）
        if (streamingExec != null && toolDecisions != null && !toolDecisions.isEmpty()) {
            streamingExec.setToolDecisions(toolDecisions);
        }

        boolean hasStructuredOutputCall = msg.toolCalls().stream()
            .anyMatch(call -> com.nexusai.application.agent.tool.ToolNameConstants.SYNTHETIC_OUTPUT_TOOL_NAME
                .equals(call.name()));
        boolean structuredOutputNonInteractive = false;
        if (hasStructuredOutputCall) {
            structuredOutputNonInteractive = perTurnTuc != null
                && perTurnTuc.isNonInteractiveSession();
            if (telemetry != null) {
                telemetry.logOTelEvent("tengu_structured_output_enabled",
                    Map.of("isNonInteractiveSession", structuredOutputNonInteractive));
            }
        }

        log.info("AgentLoopContext turn {} got {} tool calls",
            state.turnCount(), msg.toolCalls().size());

        // 1. Append assistant message WITH toolCalls
        List<com.nexusai.model.session.dto.ToolCallDto> toolCallDtos = new ArrayList<>(msg.toolCalls().size());
        for (ToolUseBlock call : msg.toolCalls()) {
            toolCallDtos.add(LlmAgentLoop.toolCallDto(call));
        }
        // [DEC-04] tool-call assistant 消息携带 provider usage · CC message.usage 逐消息透传
        //   （agentToolUtils.ts:238-256; mid-turn 退出时 extractUsageFromMessages 取本消息 usage）
        // [reasoningDurationMs] 工具轮 reasoning 直接取 msg.reasoning()（不传 reasoningBuf），
        //   计时值由外层 run() 算好经 handleToolCallsTurn 第 15 参传入（null = 无 reasoning）。
        com.nexusai.model.session.dto.ChatMessageDto assistantToolCallsMsg =
            LlmAgentLoop.assistantMessageWithToolCalls(
                // [2026-11-01 可观测性] 传真实 sessionId —— 此前硬编码 null ⇒ 下游
                //   ToolResultPairingRepair 告警打 session=null，运维无法定位会话（纯字段补充，
                //   不参与任何判定：配对逻辑不读 sessionId）。
                assistantText, toolCallDtos, msg.reasoning(), turnAssistantId, state.sessionId())
                // [thinking-passthrough] thinking 块签名随消息走 —— Anthropic thinking 模式
                //   要求下一轮把该轮的 thinking 块（thinking + signature）原样回传。
                .withThinkingSignature(msg.thinkingSignature())
                .withUsage(msg.usage())
                // [V52 B3] cache 用量透传（S4-2b）：Tokens.Usage.of 压缩基线/估算取真实 cache
                .withUsageCache(
                    msg.usage() != null && msg.usage().cacheReadInputTokens() != null
                        ? Math.toIntExact(msg.usage().cacheReadInputTokens()) : null,
                    msg.usage() != null && msg.usage().cacheCreationInputTokens() != null
                        ? Math.toIntExact(msg.usage().cacheCreationInputTokens()) : null)
                .withReasoningDurationMs(reasoningDurationMs)
                // [B7-R9] 输出解码耗时 decodeMs 挂载（工具轮 assistant 消息；外层 run() 算好传入，null = 无计时）
                .withDecodeMs(decodeMs);
        // [content-blocks] 内容块顺序挂载（须在其它 with* 之后）· 对齐 CC「一块一行 + apiBlockIndex」
        assistantToolCallsMsg = assistantToolCallsMsg.withBlocks(
            LlmAgentLoop.blocksOf(assistantToolCallsMsg, msg));
        state.appendMessage(assistantToolCallsMsg);
        // [D] 发射点 ①：assistant(tool_calls) 真实模型产出 → onMessage（对齐 CC forkedAgent.ts:578
        //   消费侧 onMessage?.(message)；CC query() yield 的 assistant 消息类型之一）。
        //   null 判空 = CC `onMessage?.()`（本方法允许 onMessage=null：16 参兼容入口与测试直调）。
        if (onMessage != null) {
            onMessage.accept(assistantToolCallsMsg);
        }
        // [usage-push] 工具轮 assistant 消息逐条 usage 实时推 + run 级累计（append withUsage 后立即；
        //   对齐 CC claude.ts:2244-2248 message.usage 写回 UI）。static 本方法在
        //   com.nexusai.application.agent.loop 包 → publishMessageUsage 需 public（LlmAgentLoop
        //   assistantMessageWithToolCalls 先例）。模型 = state.currentModel()；userMessageId 派生 =
        //   state.lastUserMessageId() ?? ctx.streamUserMessageId()（同 turnUserMessageId 推导，消息链优先）。
        com.nexusai.application.agent.LlmAgentLoop.publishMessageUsage(
            ctx, state,
            state.currentModel(),
            state.lastUserMessageId() != null ? state.lastUserMessageId() : ctx.streamUserMessageId(),
            turnAssistantId,
            msg, decodeMs);

        // 2. runTools 顶层入口（streaming 已 add / fallback 新建统一收集）
        com.nexusai.application.agent.LlmAgentLoop.ToolRunOutcome outcome;
        AgentOptions subagentOptions = LlmAgentLoop.buildSubagentAgentOptions(querySource, thinkingConfig);
        ForkSubagentMessages.Message forkAssistantMessage =
            LlmAgentLoop.toForkAssistantMessage(turnAssistantId, msg);
        if (streamingExec != null && streamingExec.size() > 0) {
            // [fix-toolcall-fault A/R3] **catch-up add**：流式期未入队的 tool_calls（幽灵槽哨兵名
            //   等 isComplete() 恒 false 的槽）在派发前补齐 —— 否则 results 少一项 ⇒ 该调用只能拿
            //   "Tool result missing" 合成错误（而非 CC 同形的 No such tool available），且结果-调用
            //   错配（见下方按 id 配对）。复用 fallback 分支同款 add 循环语义（:1939-1949）。
            int catchUp = 0;
            for (ToolUseBlock call : msg.toolCalls()) {
                if (streamingExec.hasToolCall(call.id())) {
                    continue;
                }
                state.bindToolUseIdToAssistantId(call.id(), turnAssistantId);
                com.nexusai.application.agent.tool.ToolParent catchUpParent =
                    com.nexusai.application.agent.tool.ToolParent.of(turnAssistantId);
                streamingExec.add(call, catchUpParent, onToolProgress);
                catchUp++;
            }
            if (catchUp > 0) {
                log.warn("AgentLoopContext handleToolCallsTurn catch-up add: {} 个 tool_call 流式期未入队"
                        + "（幽灵槽/不完整槽）→ 派发前补齐 (calls={} exec.size={})",
                    catchUp, msg.toolCalls().size(), streamingExec.size());
            }
            outcome = runTools(ctx, perTurnTuc, state, msg.toolCalls(), turnAssistantId, streamingExec,
                (er, id) -> ToolResultApplier.apply(er, state.rawMessages(), state, id),
                subagentOptions, forkAssistantMessage, onToolProgress, canUseTool);
        } else {
            outcome = runTools(ctx, perTurnTuc, state, msg.toolCalls(), turnAssistantId, null,
                (er, id) -> ToolResultApplier.apply(er, state.rawMessages(), state, id),
                subagentOptions, forkAssistantMessage, onToolProgress, canUseTool);
        }
        List<com.nexusai.application.agent.tool.ToolResult> results = outcome.results();
        // [IMP-C2] toolUseId → isError 透传（ToolResult 4 字段契约删除 isError，执行器推导）
        java.util.Map<String, Boolean> resultErrorFlags = outcome.resultErrorFlags();

        // [A2-P0-1 修复] 删除外层 PostToolUse / PostToolUseFailure hook 调用块。
        //   WHY: handleToolCallsTurn 的所有 results 都来自 runTools → StreamingToolExecutor
        //   (streaming / fallback 两条路径均消费 getRemainingResultsStream().toList()
        //    [DEC-2 / OPD-TOOL-EX-01], fallback 路径经 buildStreamingExecutor 新建 executor).
        //   内层 StreamingToolExecutor.executeAsync 已覆盖完整 hook 串联语义。外层重复触发导致
        //   PostToolUse 副作用 (logging/metrics/外部调用) 双发 + PostToolUseFailure 失败事件双发。
        //   对齐 CC toolExecution.ts:1483 runPostToolUseHooks 只在 tool-execution 层跑一次。
        //   行为等价性: 内层 mutation t.result → 惰性 stream drain 已透传, 外层 results.set 是冗余的。

        // ── s11.x: aborted_tools 检测 · 对齐 CC query.ts:1485-1515 ──
        if (state.cancelled()) {
            // [IMP-C2] completedIds 改用 resultErrorFlags 键（ToolResult 4 字段契约删除
            //   toolUseId；执行器已在错误路径推导 isError 并经 ToolRunOutcome 透传）。
            //   未完成工具的 synthetic error result 由执行器 getRemainingResults 在 drain 时
            //   补齐（createSyntheticErrorMessage/streaming_fallback）；本处不再 append 到
            //   results（append 会破坏结果-调用位置配对），只登记 missing 计数日志。
            java.util.Set<String> completedIds = resultErrorFlags == null
                ? new java.util.HashSet<>() : new java.util.HashSet<>(resultErrorFlags.keySet());
            int syntheticCount = 0;
            for (ToolUseBlock call : msg.toolCalls()) {
                if (!completedIds.contains(call.id())) {
                    syntheticCount++;
                }
            }
            if (syntheticCount > 0) {
                log.info("AgentLoopContext aborted_tools: {} 个未完成工具（synthetic error 由执行器补齐）",
                    syntheticCount);
            }
            // [OD-3/OD-12] 读活通道 AbortController.reason()（CC AbortSignal.reason 字符串）
            // 不再用死字段 state.abortReason()（AbortReason 枚举已删除）。
            String abortReasonStr = state.currentToolUseContext() != null
                ? state.currentToolUseContext().abortController().reason()
                : null;
            // [ER-IMP-12] 门翻转 · 对齐 CC query.ts:1501 signal.reason !== 'interrupt'
            //   除 submit-interrupt（CC 'interrupt'）外，所有中断统一附加
            //   createUserInterruptionMessage({toolUse:true}）· messages.ts:545-554。
            if (!LlmAgentLoop.isSubmitInterrupt(abortReasonStr)) {
                state.appendMessage(LlmAgentLoop.createUserInterruptionMessage(true));
                log.info("AgentLoopContext aborted_tools: reason={} → 附加 user interruption (for tool use) 消息 · CC query.ts:1501",
                    abortReasonStr);
            }
        }
        // 3. Append tool result messages（按 add 顺序）
        java.util.Map<String, String> toolNameById = new java.util.HashMap<>();
        for (ToolUseBlock call : msg.toolCalls()) {
            toolNameById.put(call.id(), call.name());
        }
        // [fix-toolcall-fault A/R3] 结果-调用配对改**按 toolUseId**（IMP-C2 位置配对缺陷修复）：
        //   ⛔ 原「按 add 顺序位置配对」在两种情况下会串内容：①results 顺序 = **完成批序**
        //   （并行调用快者先出；见 StreamingToolExecutor.drainNextBatch → getCompletedResults），
        //   未必等于 tool_calls 的 index 序；②幽灵槽（流式期不入队）经 catch-up 补 add 只能落在尾部。
        //   ToolResult 4 字段契约不存 toolUseId ⇒ id 由执行器 drain 时按同序记录
        //   （StreamingToolExecutor.drainedToolUseIds）经 ToolRunOutcome 透传。
        //   aborted_tools 路径在 results 尾部追加 synthetic error（对齐 CC query.ts:1485-1515）——
        //   按 id 配对时尾部多余结果自然无对应 call（不再需要位置豁免）。
        java.util.List<String> resultIds = outcome.resultToolUseIds();
        java.util.Map<String, com.nexusai.application.agent.tool.ToolResult> resultById =
            pairResultsByToolUseId(results, resultIds);
        // [BUG-6] 本批成功 append 了 tool_result 的调用（按 toolCalls 原序）——全部 tool_result
        //   落完之后再逐个 flush 其 newMessages（见下方 3b），否则 Skill 的 user 指令会紧跟其
        //   tool_result flush，把同批后续工具（如 lookup_entity）的 tool_result 隔断 →
        //   ToolResultPairingRepair 丢弃真实结果并伪造 "[Tool result missing]"。
        List<ToolUseBlock> toolsToFlush = new ArrayList<>(msg.toolCalls().size());
        for (ToolUseBlock call : msg.toolCalls()) {
            com.nexusai.application.agent.tool.ToolResult r = resultById.remove(call.id());
            if (r == null) {
                // [fix-toolcalls-400 B] 配对防御：该 tool_call 无执行器结果（空参工具未入队 /
                //   catch-up 也补不上等）时为它生成 synthetic error tool_result，保证每个 tool_call
                //   都有 tool 响应。否则 state.rawMessages() 变 [assistant(N calls), tool(S<N results)]
                //   → OpenAI 400 "insufficient tool messages following tool_calls message"
                //   （对齐 CC yieldMissingToolResultBlocks query.ts:123-149，
                //   handleModelFallback:7368-7380 同款；turnAssistantId = CC sourceToolAssistantUUID 等价位）。
                log.warn("AgentLoopContext handleToolCallsTurn 配对缺口: toolUseId={} 无执行器结果 → "
                        + "synthetic error tool_result (calls={} results={} ids={})",
                    call.id(), msg.toolCalls().size(), results.size(),
                    resultIds != null ? resultIds.size() : -1);
                state.appendMessage(LlmAgentLoop.toolResultMessage(
                    com.nexusai.application.agent.tool.ToolResult.error(call.id(), "Tool result missing"),
                    call.id(), true, null, turnAssistantId, null, List.of(), List.of(), Map.of()));
                traceEmit(ctx, new com.nexusai.application.agent.diff.TraceEvent(
                    com.nexusai.application.agent.diff.TraceEvent.Kind.TOOL_RESULT,
                    call.name(), System.currentTimeMillis(),
                    java.util.Map.of("id", call.id(), "isError", true)));
                continue;
            }
            String toolName = call.name();
            // [G2] 按 toolName 解析 Tool 实例（per-turn TUC 可用工具表 + alias 兜底），
            // toolResultMessage 经 per-tool mapToToolResultBlockParam 构造 tool_result 块
            // （对齐 CC toolExecution.ts:1292）；MCP/未命中 → null 走默认兜底。
            Tool tool = resolveToolForResult(perTurnTuc, toolName);
            String toolUseId = call.id();
            boolean isError = resultErrorFlags != null
                ? Boolean.TRUE.equals(resultErrorFlags.get(toolUseId)) : false;
            com.nexusai.application.agent.tool.ToolResult applied =
                applyToolResultBudget(ctx, state, r, toolName, toolUseId, isError, querySource);
            PermissionResult.Allow allowDecision = allowedDecisions == null
                ? null : allowedDecisions.get(toolUseId);
            // [IT-6] 载体注入：structuredOutput 仅作 ChatMessageDto 内部载体（DB/hook/outbound），
            // provider 不再序列化发模型；structured_output attachment 已在 ToolResultApplier 落地
            // state.attachments()（对齐 CC toolExecution.ts:1272-1279 附件通道）。
            Map<String, Object> structuredOutput = state.takeStructuredOutput(toolUseId);
            String parentAssistantId = turnAssistantId;
            if (turnAssistantId != null && state.assistantIdByToolUseId().containsKey(toolUseId)) {
                parentAssistantId = state.assistantIdByToolUseId().get(toolUseId);
            }
            ChatMessageDto toolResultMsg;
            if (allowDecision != null
                    && (allowDecision.acceptFeedback() != null
                        || (allowDecision.contentBlocks() != null
                            && !allowDecision.contentBlocks().isEmpty()))) {
                int imageCount = LlmAgentLoop.countImageBlocks(allowDecision.contentBlocks());
                List<String> imageIds = LlmAgentLoop.generateImagePasteIds(
                    LlmAgentLoop.computeNextImagePasteId(state.rawMessages()), imageCount);
                toolResultMsg = LlmAgentLoop.toolResultMessage(applied,
                    toolUseId, isError,
                    tool,
                    parentAssistantId,
                    allowDecision.acceptFeedback(),
                    allowDecision.contentBlocks(),
                    imageIds,
                    structuredOutput);
            } else {
                toolResultMsg = LlmAgentLoop.toolResultMessage(applied,
                    toolUseId, isError,
                    tool,
                    parentAssistantId,
                    null, List.of(), List.of(),
                    structuredOutput);
            }
            // [IMP-WF3-TC-01] 工具结果 payload 附带 matchedRule（前端显示自动批准规则）·
            //   对齐 CC UserToolSuccessMessage.tsx:47-50 —— 渲染点读取 classifier 自动批准规则
            //   （bash matchedRule，StreamingToolExecutor.releaseClassifierApproval 已按
            //   toolUseId 暂存 AgentState.classifierMatchedRules）→ 附带 ChatMessageDto.matchedRule
            //   → 前端"已自动批准（规则X）"。null = 非 classifier 放行（无规则）。
            String matchedRule = state.takeClassifierMatchedRule(toolUseId);
            if (matchedRule != null) {
                toolResultMsg = toolResultMsg.withMatchedRule(matchedRule);
                if (log.isInfoEnabled()) {
                    log.info("TOOL result payload attached matchedRule: toolUseId={} matchedRule={}",
                        abbreviate(toolUseId, 24), matchedRule);
                }
            }
            state.appendMessage(toolResultMsg);
            // [D] 发射点 ②：tool_result 真实产出（模型 tool_call 的执行结果，CC query() yield 的
            //   user(=tool_result) 消息类型）→ onMessage（对齐 CC forkedAgent.ts:578）。
            //   排在 flushNewMessagesAfterToolResult 之前：本发射点只发 tool_result 本身，
            //   工具 newMessages（isMeta image 等）非模型产出 → 不发射（取舍边界见 QueryParams#onMessage）。
            if (onMessage != null) {
                onMessage.accept(toolResultMsg);
            }
            // [fix-toolcalls-400 C] 该工具 newMessages 的 flush **延迟到 3b**（全部 tool_result
            //   落完之后）· 对齐 CC toolExecution.ts:1478 addToolResult 先 / :1566-1570 newMessages 后。
            //   工具执行期 (StreamingToolExecutor dispatch → ToolResultApplier.apply) 只把 newMessages
            //   暂存进 AgentState (stashNewMessages, 不立即 addAll)。
            //   ⛔ [BUG-6] 不得在此处逐工具 flush：Skill 的 user 技能指令会落在它自己的 tool_result
            //   之后、把同一 assistant 后续工具的 tool_result 隔断 → 内存序变成
            //   assistant(N calls) → tool(Skill) → user(技能指令) → tool(lookup_entity)，
            //   ToolResultPairingRepair 在 user 处截断结果区段，丢弃真实 lookup 结果并伪造错误。
            //   正确顺序 = assistant(N calls) → tool(1..N) → user(newMessages...)。
            toolsToFlush.add(call);
            traceEmit(ctx, new com.nexusai.application.agent.diff.TraceEvent(
                com.nexusai.application.agent.diff.TraceEvent.Kind.TOOL_RESULT,
                toolName, System.currentTimeMillis(),
                java.util.Map.of("id", toolUseId, "isError", isError)));
        }
        // 3b. [BUG-6] 全部 tool_result 已连续落完 → 再按 toolCalls 原序逐个 flush 该工具的
        //   newMessages。保证内存序恒为 assistant(N calls) → tool(1..N) → user(newMessages...)，
        //   同批任一工具的 user 指令都不会夹在 tool_result 之间（Skill + lookup_entity 等批调用）。
        for (ToolUseBlock call : toolsToFlush) {
            flushNewMessagesAfterToolResult(state, call.id(), call.name());
        }
        // [fix-toolcalls-400 C] 兜底 drain: aborted/synthetic/配对缺口 等边缘路径下, 工具执行期已暂存
        //   但未在本轮任一 tool_result 后 flush 的 newMessages, 在全部 tool_result 之后统一落盘,
        //   保证仍不夹在 assistant(tool_calls) 与 tool_result 之间 (且不跨 turn 泄漏)。
        if (state.hasPendingNewMessages()) {
            drainLeftoverNewMessages(state);
        }

        if (hasStructuredOutputCall) {
            // [IMP-C2] isError 由执行器在错误路径推导（ToolResult 4 字段契约）；SyntheticOutput
            //   失败判定改按结果-调用位置配对 + 结果 data 为 error 语义（schema 失败 →
            //   execute 返回 error result）。
            boolean structuredFailure = false;
            for (int i = 0; i < results.size() && i < msg.toolCalls().size(); i++) {
                com.nexusai.application.agent.tool.ToolResult r = results.get(i);
                ToolUseBlock call = msg.toolCalls().get(i);
                if (com.nexusai.application.agent.tool.ToolNameConstants.SYNTHETIC_OUTPUT_TOOL_NAME
                        .equals(call.name()) && r != null) {
                    Object d = r.data();
                    // [错误通道] 结构判定优先：失败载荷 ToolError 即失败（不再靠文案前缀）；
                    //   前缀分支仅保留给历史 String 载荷，行为不变。
                    boolean failure = com.nexusai.application.agent.LlmAgentLoop.isToolErrorData(d);
                    if (!failure) {
                        String ds = d instanceof String s ? s : String.valueOf(d);
                        // schema 失败 / 中断 → 判定为 structured failure（fail-loud 语义）
                        failure = ds.startsWith("Output does not match") || ds.startsWith("StructuredOutput")
                            || ds.startsWith("unknown error") || ds.startsWith("Interrupted");
                    }
                    if (failure) {
                        structuredFailure = true;
                        break;
                    }
                }
            }
            if (structuredFailure && telemetry != null) {
                telemetry.logOTelEvent("tengu_structured_output_failure",
                    Map.of("isNonInteractiveSession", structuredOutputNonInteractive));
            }
            int maxRetries = ctx.queryConfig() == null
                ? com.nexusai.application.agent.query.QueryConfig.DEFAULT_MAX_STRUCTURED_OUTPUT_RETRIES
                : ctx.queryConfig().maxStructuredOutputRetries();
            int structuredCalls = LlmAgentLoop.countStructuredOutputToolCalls(state);
            if (structuredFailure && maxRetries >= 0 && structuredCalls >= maxRetries) {
                String message = "Failed to provide valid structured output after "
                    + maxRetries + " attempts";
                state.setError("error_max_structured_output_retries: " + message);
                // [ER-IMP-01] ExitReason.MAX_RETRIES 删除（DC-12）→ MODEL_ERROR：
                //   CC query.ts:996 catch withRetry throw 后 return { reason: 'model_error' }。
                //   TODO(ER-IMP-02)：若后续引入 CannotRetryError 需复查本映射。
                state.setExitReason(AgentState.ExitReason.MODEL_ERROR);
                log.error("StructuredOutput 重试次数达到上限: calls={} max={}",
                    structuredCalls, maxRetries);
                return "exit";
            }
        }

        // ── [Wave2-G] PostToolBatch hook · 对齐 claude.exe v2.1.325 ──
        //   一批工具调用全部 resolved 后、下一模型请求前**只触发一次**（PostToolUse 是逐工具并发触发）。
        //   输入 tool_calls[] 用真实 toolName/input/useId/response（response = 该工具真实 ToolResult.data）。
        //   输出 additionalContext → 本轮内存消息（appendSilently，对齐 CC「本批附件」不落 transcript）;
        //   continue:false → 终止本轮（对齐 executeHooks 通用 preventContinuation 语义）。
        if (runPostToolBatchHook(ctx, perTurnTuc, state, msg.toolCalls(), results,
                outcome.resultToolUseIds())) {
            String stopReason = "Stopped by PostToolBatch hook";
            log.info("HOOK PostToolBatch prevented continuation（session={}）", state.sessionId());
            state.appendMessage(LlmAgentLoop.toMessage(Role.assistant, stopReason, null));
            state.setExitReason(AgentState.ExitReason.NORMAL);
            return "exit";
        }

        state.setFinishReason("tool_calls");
        publishEvent(ctx, new com.nexusai.application.agent.event.AgentTurnCompletedEvent(
            state, state.turnCount(), chunkCount, assistantText.length(), "tool_calls"));

        log.info("TOOL batch done: {} calls · {} results", msg.toolCalls().size(), results.size());

        if (!state.needsFollowUp()) {
            state.markNeedsFollowUp();
        }
        return "continue";
    }

    /**
     * [fix-toolcalls-400 C] 单个工具 {@code tool_result} 落地后 flush 其暂存 newMessages ·
     * 对齐 CC toolExecution.ts:1478 addToolResult 先 / :1566-1570 newMessages 后。
     *
     * <p>newMessages（Read pdf pages isMeta image user 消息 / SkillTool 指令 / hook 普通消息 /
     * permission retry isMeta 消息等）由工具执行期 {@code ToolResultApplier.apply} 按 toolUseId
     * 暂存进 AgentState（不立即 addAll），此处取出并追加到 state.messages 尾 —— 顺序保证
     * assistant(tool_calls) → tool(tool_result) → user(newMessages)。无 newMessages 的工具
     * （多数）取到空 List，本方法 no-op。
     *
     * <p><b>落盘通道（[snip-boundary-persist] 定向分流）</b>: 逐条经
     * {@link #appendFlushedNewMessage} —— {@code snip_boundary} 走 {@code state.appendMessage}
     * （触 appendListener → {@code ChatService.persistAppendedMessage} 落 DB + STOMP，对齐 CC
     * {@code /force-snip} 的 {@code setMessages} 追加 → {@code recordTranscript}）；其余 newMessages
     * 维持 [fix-toolcalls-400 C] 旁路（{@code appendSilently} 不触监听器）。顺序仍为
     * assistant(tool_calls) → tool(tool_result) → newMessages，逐条 add 与 addAll 等价。
     */
    private static void flushNewMessagesAfterToolResult(AgentState state, String toolUseId, String toolName) {
        if (state == null || toolUseId == null) return;
        List<com.nexusai.model.session.dto.ChatMessageDto> pending = state.takeNewMessages(toolUseId);
        if (pending != null && !pending.isEmpty()) {
            for (com.nexusai.model.session.dto.ChatMessageDto m : pending) {
                appendFlushedNewMessage(state, m);
            }
            if (log.isDebugEnabled()) {
                log.debug("TOOL newMessages flush after tool_result: toolName={} id={} count={} · CC toolExecution.ts:1478 addToolResult 先 / :1566 newMessages 后",
                    toolName, abbreviate(toolUseId, 24), pending.size());
            }
        }
    }

    /**
     * [Wave2-G] PostToolBatch hook · 对齐 claude.exe v2.1.325（exe 输入 schema off≈311,040,xxx
     * {@code R2}：{@code {hook_event_name, tool_calls[]}}）。
     *
     * <p><b>WHY</b>: CC 的 PostToolUse 逐工具并发触发（一批 10 个工具 = 10 次），没有「整批看完再判」
     * 的时机；PostToolBatch 补上这个点（整批审计 / 统一改写 / 给分类器补上下文）。
     *
     * <p><b>输入真实性</b>: {@code tool_calls[]} 逐项取本批真实 {@link ToolUseBlock}（name/input/id）
     * 与真实结果 {@code ToolResult.data}（按 {@code drainedToolUseIds} 配对）；没有结果（aborted /
     * 配对缺口）时省略 {@code tool_response}，⛔ 不编造。
     *
     * <p><b>短路</b>: {@code hookRegistry == null} 或配置里没有该事件 → 直接返回
     * （{@link HookRegistry#hasHookForEvent} 廉价门，避免每批无条件序列化 tool_calls）。
     *
     * <p><b>输出消费</b>:
     * <ul>
     *   <li>{@code additionalContext} → 一条 {@code hook_additional_context} 内存消息
     *       （{@link AgentState#appendSilently}：对齐 CC「本批附件」语义，不落 transcript，
     *       避免每批持久化使历史无限增长）；</li>
     *   <li>{@code continue:false} → 返回 true，调用方终止本轮（通用 preventContinuation）；</li>
     *   <li>CC 的 PostToolBatch hookSpecificOutput 只有 {@code additionalContext}，无专属权限决策字段，
     *       故顶层 {@code decision:block} 只留 warn 可观测，不改变控制流。</li>
     * </ul>
     *
     * @param ctx        loop 基础设施（取 hookRegistry）
     * @param perTurnTuc 本轮 ToolUseContext（agent hook 继承父权限规则用）
     * @param state      会话状态（sessionId / agentId / rawMessages 来源）
     * @param calls      本批 tool_calls（顺序 = LLM 产出序）
     * @param results    drain 出的真实结果（与 {@code resultIds} 同序）
     * @param resultIds  结果对应的 toolUseId
     * @return true = hook 要求终止本轮；false = 继续
     */
    private static boolean runPostToolBatchHook(AgentLoopContext ctx,
                                                com.nexusai.application.agent.tool.ToolUseContext perTurnTuc,
                                                AgentState state,
                                                List<ToolUseBlock> calls,
                                                List<com.nexusai.application.agent.tool.ToolResult> results,
                                                List<String> resultIds) {
        HookRegistry registry = ctx != null ? ctx.hookRegistry() : null;
        if (registry == null || state == null || calls == null || calls.isEmpty()) {
            return false;
        }
        try {
            String eventName = com.nexusai.application.agent.permission.hook.HookEventType
                .POST_TOOL_BATCH.ccName();
            String sessionId = state.sessionId();
            if (!registry.hasHookForEvent(eventName, sessionId)) {
                return false;
            }
            java.util.Map<String, com.nexusai.application.agent.tool.ToolResult> byId =
                pairResultsByToolUseId(results, resultIds);
            List<java.util.Map<String, Object>> toolCalls = new java.util.ArrayList<>(calls.size());
            for (ToolUseBlock call : calls) {
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("tool_name", call.name());
                m.put("tool_input", call.input());
                m.put("tool_use_id", call.id());
                com.nexusai.application.agent.tool.ToolResult r = byId.get(call.id());
                if (r != null && r.data() != null) {
                    m.put("tool_response", r.data());
                }
                toolCalls.add(m);
            }
            com.nexusai.application.agent.permission.hook.HookEvent event =
                com.nexusai.application.agent.permission.hook.HookEvent.postToolBatch(
                    toolCalls, sessionId, state.agentId() != null ? state.agentId().toString() : null);
            com.nexusai.application.agent.permission.hook.GenericHook.HookResult r =
                registry.executeEvent(event, state.rawMessages(), perTurnTuc);
            if (r == null) {
                return false;
            }
            List<String> raw = r.additionalContexts();
            if (raw != null && !raw.isEmpty()) {
                List<String> contexts = new java.util.ArrayList<>(raw.size());
                for (String ac : raw) {
                    if (ac != null && !ac.isBlank()) {
                        contexts.add(ac);
                    }
                }
                if (!contexts.isEmpty()) {
                    String wrapped = "<system-reminder>\nPostToolBatch hook additional context: "
                        + String.join("\n", contexts) + "\n</system-reminder>";
                    com.nexusai.model.session.dto.ChatMessageDto dto =
                        LlmAgentLoop.toMessage(Role.user, wrapped, null,
                            java.util.UUID.randomUUID().toString(), true);
                    // 仅内存（CC：该附件属本批，不进 transcript）
                    state.appendSilently(dto);
                    if (log.isDebugEnabled()) {
                        log.debug("HOOK PostToolBatch additionalContext 注入 {} 段（calls={} session={}）",
                            contexts.size(), calls.size(), sessionId);
                    }
                }
            }
            if (r.preventContinuation()) {
                return true;
            }
            if (r.blockingError() != null) {
                log.warn("HOOK PostToolBatch 返回 blockingError（CC 该事件无专属决策字段，不改变控制流）: {}",
                    r.blockingError().blockingError());
            }
            return false;
        } catch (Exception e) {
            // hook 异常不影响工具批结果（对齐 CC best-effort）
            log.warn("HOOK PostToolBatch 执行失败（忽略）: {}", e.toString());
            return false;
        }
    }

    /**
     * [fix-toolcalls-400 C] 兜底 drain：step 3 主循环结束后仍有未配对的暂存 newMessages（aborted /
     * synthetic / 配对缺口等边缘路径）→ 在全部 tool_result 之后统一落盘。
     *
     * <p>WHY: 即使个别工具没有对应 tool_result 配对，其 newMessages 也不能跨 turn 泄漏在暂存 map
     * 里；统一追加到末尾仍满足「newMessages 不夹在 assistant(tool_calls) 与 tool_result 之间」
     * 的 provider 顺序约束（此时 tool_result 已全部落地）。map 迭代序无依赖 —— 仅取剩余集合追加。
     *
     * <p><b>落盘通道</b>: 与 {@link #flushNewMessagesAfterToolResult} <b>同批</b>逐条经
     * {@link #appendFlushedNewMessage} 定向分流（snip_boundary → appendMessage 落库；其余 → 旁路）。
     * 两处必须同改，否则 abort / 配对缺口路径仍漏 boundary。
     */
    private static void drainLeftoverNewMessages(AgentState state) {
        if (state == null) return;
        List<com.nexusai.model.session.dto.ChatMessageDto> leftovers = new java.util.ArrayList<>();
        // 先快照 key（避免迭代同时 take 从并发 map 移除的边迭代边删风险；CHM 弱一致迭代虽不抛
        // CME，但快照更稳）。map 迭代序无依赖 —— 仅取剩余集合追加。
        java.util.List<String> pendingIds = new java.util.ArrayList<>(
            state.pendingNewMessagesByToolUseId().keySet());
        for (String toolUseId : pendingIds) {
            List<com.nexusai.model.session.dto.ChatMessageDto> msgs = state.takeNewMessages(toolUseId);
            if (msgs != null) leftovers.addAll(msgs);
        }
        if (!leftovers.isEmpty()) {
            for (com.nexusai.model.session.dto.ChatMessageDto m : leftovers) {
                appendFlushedNewMessage(state, m);
            }
            if (log.isDebugEnabled()) {
                log.debug("TOOL newMessages leftover drain (无 tool_result 配对): count={}", leftovers.size());
            }
        }
    }

    /**
     * [snip-boundary-persist] flush/drain 落盘通道分流 · 对齐 CC 边界消息的「消息存储追加」语义。
     *
     * <p><b>WHY</b>: 工具 {@code newMessages} 有 7 个生产者，其中多数（Read pdf 页图 / SkillTool
     * 指令 / hook 普通消息 / permission retry isMeta user 消息等）按 [fix-toolcalls-400 C] 约定
     * 只进 {@code state.rawMessages()} 不上落盘通道；但 {@code snip_boundary} 是例外 —— CC
     * {@code /force-snip} 命令直接 {@code setMessages(prev => [...prev, boundary])}
     * （commands/force-snip.ts:42），boundary 属「消息存储追加」，必被 {@code recordTranscript}
     * 写盘（sessionStorage.ts:2003-2010 自述：不落盘 → resume 立即 PTL）。nexusai 等价物 =
     * {@code state.appendMessage}（触 {@code appendListener} = 生产
     * {@code ChatService.persistAppendedMessage} 的 snip 分支 → DB 行 + MessageBoundaryEvent）。
     *
     * <p>故按 {@code role==system && subtype==snip_boundary} <b>定向</b>分流，而非整通道切
     * {@code appendMessage}：后者会让其余 6 个生产者在子代理运行中开始写侧链 transcript + 推父流
     * （{@code SubagentExecutor} 的 appendListener 对任意 role 无条件消费），超出本缺陷范围。
     *
     * @param state 当前 AgentState
     * @param m     待追加消息（可能 null，防御性跳过）
     */
    private static void appendFlushedNewMessage(AgentState state,
            com.nexusai.model.session.dto.ChatMessageDto m) {
        if (m == null) return;
        if (m.role() == Role.system && SnipCompactor.SUBTYPE_SNIP_BOUNDARY.equals(m.subtype())) {
            // boundary：消息存储追加（触监听器 → persistAppendedMessage 落库 + STOMP）
            state.appendMessage(m);
        } else {
            // 其余 newMessages：维持既有旁路（顺序追加，不触监听器）
            state.appendSilently(m);
        }
    }

    /**
     * [G2] 按 toolName 解析 Tool 实例 · 对齐 CC {@code findToolByName}（Tool.ts:355-360）。
     *
     * <p>从 per-turn TUC 的 availableTools 按 name 精确匹配，再按 {@link Tool#aliases()} 兜底
     * （与 {@link ToolRegistry#get} 双路径语义一致）。未命中（MCP 动态工具 / TUC null）→ null，
     * 调用方走默认 mapper 兜底，不阻塞工具结果消息构造。
     *
     * @param perTurnTuc per-turn 工具调用上下文（可 null）
     * @param toolName   工具名（LLM tool_use 的 name）
     * @return 命中的 Tool 实例；未命中 → null
     */
    private static Tool resolveToolForResult(
            com.nexusai.application.agent.tool.ToolUseContext perTurnTuc, String toolName) {
        if (perTurnTuc == null || perTurnTuc.availableTools() == null || toolName == null) {
            return null;
        }
        for (Tool t : perTurnTuc.availableTools()) {
            if (toolName.equals(t.name())) {
                return t;
            }
            java.util.List<String> aliases = t.aliases();
            if (aliases != null && aliases.contains(toolName)) {
                return t;
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("AgentLoopContext: 未在 per-turn 可用工具表命中 {}（MCP/动态工具 → mapper 走默认兜底）",
                toolName);
        }
        return null;
    }

    /** 单条工具结果按 CC persistence 语义处理 · static 化自 LlmAgentLoop#applyToolResultBudget。
     *  [IMP-C2] toolUseId/isError 由调用方从调用块推导透传（ToolResult 4 字段契约，组 2-1 拍板）。 */
    private static com.nexusai.application.agent.tool.ToolResult<?> applyToolResultBudget(AgentLoopContext ctx,
            AgentState state, com.nexusai.application.agent.tool.ToolResult<?> r, String toolName,
            String toolUseId, boolean isError, QuerySource querySource) {
        // [Agent-budget-fix 2026-11-20] CC 的落盘判据作用在**渲染后的 tool_result 文本**上
        // （{@code mapToolResultToToolResultBlockParam} 产物），不是原始 data 类型。
        // Agent 子代理结果 data = ObjectNode，但模型侧看到的是它的 JSON 文本
        // （Tool 默认 mapper → {@link com.nexusai.application.agent.tool.ToolResult#renderToolResultPayloadText}
        // → {@code node.toString()}）⇒ 必须用同一文本参与预算，否则子代理报告永不落盘：
        // 超 50K 也原样进父上下文（实测缺陷：sync Agent 结果绕过 budget）。
        // 其他结构化 data（image/块数组等）仍按原语义跳过 —— 压平会破坏结构化 content。
        // [A1·退役 content()/metadata()] String data 路径逐位等价原实现。
        if (r == null) {
            return r;
        }
        String dc0;
        if (r.data() instanceof String s) {
            dc0 = s;
        } else if (r.data() instanceof com.fasterxml.jackson.databind.JsonNode node
                && (com.nexusai.application.agent.tool.AgentToolConstants.AGENT_TOOL_NAME.equals(toolName)
                    || com.nexusai.application.agent.tool.AgentToolConstants.LEGACY_AGENT_TOOL_NAME.equals(toolName))) {
            dc0 = node.toString();
        } else {
            return r;
        }
        if (dc0.trim().isEmpty()) {
            log.debug("[R28-3.7 §1.7] empty tool result: toolName={} toolUseId={}", toolName, toolUseId);
            return new com.nexusai.application.agent.tool.ToolResult<>(
                "(" + toolName + " completed with no output)", null, null, null);
        }
        int declaredMax = getDeclaredMaxResultSize(ctx, toolName);
        int threshold = com.nexusai.application.agent.tool.ToolResultStorage.getPersistenceThreshold(
            toolName, declaredMax);
        if (dc0.length() <= threshold) {
            return r;
        }
        ContentReplacementState contentReplacementState = ctx.sessionState().contentReplacementState();
        if (declaredMax == Integer.MAX_VALUE) {
            log.debug("[R28-3.8 §1.5] skipToolNames: toolName={} maxResultSizeChars=Infinity, mark seen only",
                toolName);
            contentReplacementState.markSeen(toolUseId);
            return r;
        }
        if (contentReplacementState.isSeen(toolUseId)) {
            String cached = contentReplacementState.getReplacement(toolUseId);
            if (cached != null) {
                return new com.nexusai.application.agent.tool.ToolResult<>(cached, null, null, null);
            }
        }
        contentReplacementState.markSeen(toolUseId);
        String sessionId = state.sessionId() != null ? state.sessionId() : "default";
        com.nexusai.application.agent.tool.ToolResultStorage.PersistedToolResult persisted;
        try {
            persisted = com.nexusai.application.agent.tool.ToolResultStorage.persistToolResult(
                ctx.sessionState().workspaceDir(), sessionId, dc0, toolUseId).join();
        } catch (Exception e) {
            log.warn("[R28-3.10] persist join failed: toolUseId={} error={}", toolUseId, e.toString());
            return r;
        }
        if (persisted == null) {
            log.warn("[R28-3.10] persistence failed for toolUseId={} — model sees full content", toolUseId);
            return r;
        }
        String preview = com.nexusai.application.agent.tool.ToolResultStorage
            .buildLargeToolResultMessage(persisted);
        contentReplacementState.recordReplacement(toolUseId, preview);
        if (LlmAgentLoop.shouldPersistReplacements(querySource)) {
            String agentIdStr = state.agentId() != null ? state.agentId().toString() : null;
            com.nexusai.application.agent.tool.SessionStorage.writeContentReplacement(
                ctx.sessionState().workspaceDir(), sessionId, agentIdStr, toolUseId, preview);
        }
        log.info("[R28-3] tool_result persisted: toolUseId={} path={} size={} querySource={}",
            toolUseId, persisted.filepath(), persisted.originalSize(), querySource);
        return new com.nexusai.application.agent.tool.ToolResult<>(preview, null, null, null);
    }

    /** getDeclaredMaxResultSize · static 化自 LlmAgentLoop（ctx.toolRegistry() 查表，null-safe 兜底 DEFAULT）。 */
    private static int getDeclaredMaxResultSize(AgentLoopContext ctx, String toolName) {
        if (ctx.toolRegistry() == null || toolName == null) {
            return com.nexusai.application.agent.tool.ToolResultStorage.DEFAULT_MAX_RESULT_SIZE_CHARS;
        }
        try {
            return ctx.toolRegistry().get(toolName)
                .map(t -> (int) Math.min(t.maxResultSizeChars(), Integer.MAX_VALUE))
                .orElse(com.nexusai.application.agent.tool.ToolResultStorage.DEFAULT_MAX_RESULT_SIZE_CHARS);
        } catch (Exception e) {
            return com.nexusai.application.agent.tool.ToolResultStorage.DEFAULT_MAX_RESULT_SIZE_CHARS;
        }
    }

    /**
     * [Session H10 · 对抗核验修复] async hook 响应注入 · 对齐 CC {@code getAsyncHookResponseAttachments}
     * (attachments.ts:3465) + {@code async_hook_response} 消息转换 (messages.ts:4026-4043).
     *
     * <p><b>WHY (GAP-修复)</b>: 对抗核验发现 async hook 响应<b>生产无消费方</b> — CC 主线程每 LLM 调用前
     * 经 {@code getAsyncHookResponseAttachments()} 调 {@code checkForAsyncHookResponses()} 并把响应
     * 转成 user message (systemMessage / hookSpecificOutput.additionalContext) 注入上下文; Java 端
     * HookRegistry 不再引用 AsyncHookRegistry → 响应静默丢失. 本方法补齐生产交付环路: 每轮 drain
     * {@link HookRegistry#collectAsyncHookResponses()} 并把每条响应 (systemMessage +
     * additionalContext) 注入 messagesForLlm 队首 (对齐 CC createUserMessage isMeta:true).
     *
     * <p>行为契约:
     * <ul>
     *   <li>hookRegistry 未接线 (null) → 原样返回 (不破坏老路径)</li>
     *   <li>无待交付响应 → 原样返回 (零行为变化)</li>
     *   <li>有响应 → 每条 (systemMessage / additionalContext) 各生成一条 user-role 元消息 prepend</li>
     * </ul>
     *
     * @param ctx            loop 基础设施 (hookRegistry 承载 AsyncHookRegistry 引用)
     * @param state          AgentState (供 appendAttachment 记录交付)
     * @param messagesForLlm 当前 LLM 请求消息列表
     * @return 注入后的消息列表; 无注入 → 原引用
     */
    public static List<ChatMessageDto> maybeInjectAsyncHookResponses(AgentLoopContext ctx, AgentState state,
                                                                     List<ChatMessageDto> messagesForLlm) {
        if (ctx == null || ctx.hookRegistry() == null) {
            return messagesForLlm;
        }
        List<AsyncHookRegistry.AsyncHookResponse> responses;
        try {
            responses = ctx.hookRegistry().collectAsyncHookResponses();
        } catch (Exception e) {
            if (log.isWarnEnabled()) {
                log.warn("HOOK async hook 响应采集异常, 本轮跳过注入: {}", e.toString());
            }
            return messagesForLlm;
        }
        if (responses == null || responses.isEmpty()) {
            return messagesForLlm;
        }
        List<ChatMessageDto> withResponses = new ArrayList<>(messagesForLlm);
        for (AsyncHookRegistry.AsyncHookResponse r : responses) {
            // [prompt-align CTX-04] CC messages.ts:4026-4043：先 push systemMessage 再 push
            //   additionalContext → 顺序 [systemMessage, additionalContext]；return
            //   wrapMessagesInSystemReminder(messages) 每条包 `<system-reminder>\n...\n</system-reminder>`
            //   （:3097-3100 wrapInSystemReminder）。旧实现两条 add(0,..) 反转顺序 → 收局部 list
            //   按 CC 顺序整体插队首（addAll(0, asyncMsgs) 保持 systemMessage→additionalContext）。
            HookJSONOutput.SyncHookOutput sync = r.response();
            List<ChatMessageDto> asyncMsgs = new ArrayList<>(2);
            if (sync != null && sync.systemMessage() != null && !sync.systemMessage().isBlank()) {
                asyncMsgs.add(metaUserMessage("<system-reminder>\n" + sync.systemMessage() + "\n</system-reminder>"));
            }
            // CC messages.ts:4030: 'additionalContext' in hookSpecificOutput → user message
            String additionalContext = additionalContextOf(sync);
            if (additionalContext != null && !additionalContext.isBlank()) {
                asyncMsgs.add(metaUserMessage("<system-reminder>\n" + additionalContext + "\n</system-reminder>"));
            }
            withResponses.addAll(0, asyncMsgs);
            // 记录交付 (对齐 CC createAttachmentMessage({type:'async_hook_response'}))
            if (state != null) {
                state.appendAttachment(new com.nexusai.application.agent.attachment.AttachmentMessageDto(
                    null, "attachment", "async_hook_response",
                    (sync != null ? sync.systemMessage() : null),
                    null, null, null,
                    r.hookName(), null, r.hookEvent(), null));
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("HOOK async hook 响应注入 {} 条响应 → messagesForLlm", responses.size());
        }
        return withResponses;
    }

    /**
     * [Session H8 v2 对抗核验修复] hook attachment → LLM 上下文注入 · 对齐 CC
     * {@code utils/messages.ts normalizeAttachmentForAPI:4090-4136}.
     *
     * <p>WHY (修复对抗核验缺口): H8 交付只完成了<b>生产者侧</b> — StreamingToolExecutor 把
     * AHR.message()/additionalContext/blockingError/stoppedContinuation 转成
     * {@code hook_user_message/hook_additional_context/hook_blocking_error/
     * hook_stopped_continuation} attachment 存入 {@code state.attachments()}, 但消费者侧
     * (LlmAgentLoop 组装 messagesForLlm) 从不读取 attachments → 这些 hook 附件实际到不了 LLM,
     * "不再只写不读 / LLM 可见" 停止条件只满足一半. CC 端 hook attachment 是 transcript 内的
     * AttachmentMessage, 每次 LLM 调用经 normalizeAttachmentForAPI 渲染为 isMeta user message
     * 注入上下文 (attachments 常驻 transcript 每轮重渲染); 本方法等价: 每轮把
     * {@code state.attachments()} 中 LLM 可见的 hook_* attachment 渲染为 meta user message
     * 注入 messagesForLlm <b>队尾 (push tail)</b>.
     *
     * <p><b>[IMP-ST-02 TC-04] 送达位置对齐 CC push tail (OPD-TC-04 对齐)</b>:
     * CC hook 附件经 {@code toolExecution.ts:1483-1587} 的 {@code hookResults} 在
     * {@code resultingMessages} <b>末尾</b> flush (isMcpTool → addToolResult 之后;
     * toolHooks.ts:146-151 updatedMCPToolOutput 最后 yield) —— hook 附件在<b>工具结果之后</b>送达.
     * Java 旧实现 {@code prepend 队首} (附件在 tool_result 之前) 与 CC 可观测相对序相反
     * (X-PROBE EV-XP-W3-021/024). 改为 {@code append 队尾} 对齐 CC.
     *
     * <p>CC 渲染映射 (messages.ts):
     * <ul>
     *   <li>hook_user_message (Java 特有, CC result.message → 普通 user message) → <b>不走
     *       attachment 渲染</b>: 两端生产已改普通消息通道结算 (PreToolUse → newMessages;
     *       非 PreToolUse → state.rawMessages() 一次性 user 消息), 渲染 case 已删除 (下 :2175)</li>
     *   <li>hook_blocking_error (:4090-4097) → "{hookName} hook blocking error: {content}"
     *       (CC 含 command 字段, Java AttachmentMessageDto 未承载 → 仅 error 文本)</li>
     *   <li>hook_stopped_continuation (:4130-4136) → "{hookName} hook stopped continuation: {content}"</li>
     *   <li>hook_additional_context (:4117-4128, content 非空) → "{hookName} hook additional context: {content}"</li>
     *   <li>hook_success (:4099-4115, 仅 SessionStart/UserPromptSubmit + content 非空) →
     *       "{hookName} hook success: {content}"</li>
     *   <li>[P1-6-READ-2] invoked_skills (:3644-3662, skills 非空) → per-skill
     *       {@code ### Skill: name\nPath: path\n\ncontent} join {@code \n\n---\n\n} +
     *       前导文本 + {@code <system-reminder>} 包裹;skills 空 → 不注入 (CC return [])</li>
     *   <li>hook_cancelled / hook_error_during_execution / hook_non_blocking_error /
     *       hook_system_message / hook_permission_decision (:4255-4260) → <b>不注入</b> (CC 返回 [])</li>
     * </ul>
     *
     * <p><b>不处理 async_hook_response</b>: 该类型由 {@link #maybeInjectAsyncHookResponses} 从
     * registry drain 注入 (fresh 消费), attachments 中的 async_hook_response 仅是交付记录,
     * 此处渲染会双发.
     *
     * @param ctx           上下文 (本方法不使用, 保持与 maybeInjectAsyncHookResponses 签名一致)
     * @param state         AgentState (供读取 state.attachments())
     * @param messagesForLlm 当前 LLM 请求消息列表
     * @return 注入后的消息列表; 无 LLM 可见 hook attachment → 原引用
     */
    public static List<ChatMessageDto> maybeInjectHookAttachments(AgentLoopContext ctx, AgentState state,
                                                                  List<ChatMessageDto> messagesForLlm) {
        if (state == null || state.attachments().isEmpty()) {
            return messagesForLlm;
        }
        List<String> renderedTexts = new ArrayList<>();
        for (AttachmentMessageDto a : state.attachments()) {
            if (a == null) {
                continue;
            }
            // [WF6 R1] 跳过 plan_mode/plan_mode_reentry/plan_mode_exit：三者由
            // maybeInjectPlanModeAttachments 专用注入路径每 tool 轮渲染（含节流 + full/sparse 周期），
            // 此处每轮 hook 重渲染会破坏 TURNS_BETWEEN_ATTACHMENTS=5 节流 + 双发。
            // 注意：plan_file_reference 不在跳过名单——它由 compact 重建链写入 state.attachments()，
            // 经本方法渲染为 system-reminder（对齐 CC compact.ts:545-548 createPlanAttachmentIfNeeded）。
            if (isPlanModeAttachmentType(a.type())) {
                continue;
            }
            // [CTX-10] 跳过 hook_stopped_continuation：终止信号跨 turn 不得由本方法重渲染注入
            //   （CC query.ts:1519-1520 shouldPreventContinuation → 同 query 内渲染结果随 toolResults
            //   丢弃，永不送达后续 LLM 调用；Java attachments() 跨 loop 常驻，若此处注入会把「终止」
            //   误当「续行」——ER-IMP-09 本应修复的'渲染注入继续'）。终止已由
            //   LlmAgentLoop.hasHookStoppedContinuation + ExitReason.HOOK_STOPPED 承载（:6408/:8488），
            //   renderHookAttachmentForLlm 的 case 产文本仅形状对齐 CC（messages.ts:4130-4136），
            //   此处 skip 保证其永不被 LLM 消费。
            if ("hook_stopped_continuation".equals(a.type())) {
                continue;
            }
            // [skill-listing-cc-align 2026-09-10] skill_listing 现由 LlmAgentLoop.doRun 每 run 经
            //   SkillListingSentRegistry.decide 决策、以真实消息（state.appendMessage → 实时落库）尾随
            //   当前用户消息注入 —— 不再经 state.attachments() + 本方法队尾重放（避免同内容每轮重复 +
            //   位置随 transcript 增长漂移）。此处恒跳过 skill_listing attachment 渲染：既防与真实注入
            //   消息双份，也令历史/遗留 attachment 不复活。其它 hook attachment（todo_reminder/memory/
            //   invoked_skills 等）仍走队尾原样。
            if ("skill_listing".equals(a.type())) {
                continue;
            }
            String text = renderHookAttachmentForLlm(a);
            if (text != null) {
                renderedTexts.add(text);
            }
        }
        if (renderedTexts.isEmpty()) {
            return messagesForLlm;
        }
        // CC hook attachment 常驻 transcript 每轮重渲染 → 本轮全部注入
        // [IMP-ST-02 TC-04] 送达位置对齐 CC push tail (OPD-TC-04 对齐):
        //   CC hook 附件经 hookResults → resultingMessages 末尾 flush (toolExecution.ts:1585-1587),
        //   在 addToolResult(tool_result) 之后送达; Java 旧实现 prepend 队首 (附件在 tool_result
        //   之前) 与 CC 可观测相对序相反 (X-PROBE EV-XP-W3-021/024). 改为 append 队尾.
        List<ChatMessageDto> hookMessages = new ArrayList<>(renderedTexts.size());
        for (String text : renderedTexts) {
            hookMessages.add(metaUserMessage(text));
        }
        List<ChatMessageDto> withHooks = new ArrayList<>(messagesForLlm.size() + hookMessages.size());
        withHooks.addAll(messagesForLlm);
        withHooks.addAll(hookMessages);
        if (log.isDebugEnabled()) {
            log.debug("HOOK hook attachment 注入 {} 条 → messagesForLlm (CC normalizeAttachmentForAPI)",
                renderedTexts.size());
        }
        return withHooks;
    }

    /**
     * [Batch2 B1] 每轮 LLM 调用前注入 leader inbox 未读 teammate 消息 · 对齐 CC
     * attachments.ts:959-960 {@code maybe('teammate_mailbox', getTeammateMailboxAttachments)} +
     * getTeammateMailboxAttachments :3614-3796。
     *
     * <p><b>WHY</b>：teammate→leader 消息无 attachment 注入队长 LLM loop —— leader 看不到队友回复
     * （探查 B1 P0 断链）。leader（isTeamLead）读自身 inbox 未读消息（过滤结构化协议消息 + idle 折叠），
     * 渲染为 {@code <teammate-message>} XML 的 meta user message 追加 messagesForLlm 队尾，
     * <b>构建后标已读</b>（build before mark read，attachments.ts:3758-3796）——使 leader 下一轮
     * LLM query 能看到 teammate 回复且不重复注入。
     *
     * <p><b>动态注入不持久化</b>（Batch2 设计决策）：每 query 读 inbox + 标已读（对齐 CC），避免
     * 经 {@code maybeInjectHookAttachments} 每轮重渲染同一 teammate 消息造成上下文重复膨胀；
     * transcript 持久化归 Batch4 A4/A5 会话级化。
     *
     * <p><b>会话隔离</b>：leader 判定基于 appState.teamContext（会话级），不依赖
     * {@link TaskSystemConfig} sysprop（teammate 上下文会污染 sysprop）。
     *
     * @param ctx            loop 基础设施（未使用，保持签名一致）
     * @param state          AgentState（未使用，保持签名一致）
     * @param tuc            本轮 per-turn ToolUseContext（appState 读 teamContext；可为 null → 跳过）
     * @param messagesForLlm 当前 LLM 请求消息列表
     * @return 注入后的消息列表；门控未过 / inbox 空 → 原引用
     */
    public static List<ChatMessageDto> maybeInjectTeammateMailbox(AgentLoopContext ctx, AgentState state,
            com.nexusai.application.agent.tool.ToolUseContext tuc,
            List<ChatMessageDto> messagesForLlm) {
        return maybeInjectTeammateMailbox(ctx, state, tuc, messagesForLlm, null);
    }

    /**
     * [Fix-Plan] 测试重载：允许直传 {@code taskRegistryOverride}，生产 4 参入口传 null 并在 FAl 真正执行时
     * 从 {@code ctx.sessionState().spawnInProcessProvider()} 延迟解析单例 registry。
     */
    public static List<ChatMessageDto> maybeInjectTeammateMailbox(AgentLoopContext ctx, AgentState state,
            com.nexusai.application.agent.tool.ToolUseContext tuc,
            List<ChatMessageDto> messagesForLlm,
            com.nexusai.application.agent.team.InProcessTeammateTaskRegistry taskRegistryOverride) {
        // 门控 1：agent-swarms 关闭 → 原样（CC attachments.ts:3617-3619 isAgentSwarmsEnabled）
        if (!TaskSystemConfig.isAgentSwarmsEnabled()) {
            return messagesForLlm;
        }
        // 门控 2：无 per-turn TUC / 无 appState → 原样（读不到 teamContext）
        if (tuc == null || tuc.getAppState() == null) {
            return messagesForLlm;
        }
        // 门控 3：in-process teammate 上下文 → 原样（防 teammate loop 误读 leader inbox，
        //   对齐 CC attachments.ts:3690-3692 isInProcessTeammate() 守卫 —— teammate 只经
        //   文件 mailbox + waitForNextPromptOrShutdown 收消息）
        // [S1-T6] 判据改读**显式 TUC 载体**（原读 ThreadLocal）。identity 由 base TUC 盖章后随
        //   TUC 显式下传（本方法已持有 per-turn tuc）；null = 非 teammate，与旧语义等价。
        if (tuc.teammateIdentity() != null) {
            return messagesForLlm;
        }
        try {
            Map<String, Object> appState = tuc.getAppState().apply(null);
            if (appState == null) {
                return messagesForLlm;
            }
            // [C1] 键复用 TeamCreateTool.APPSTATE_TEAM_CONTEXT（不新造第二个字面量散点）
            Object tcObj = appState.get(
                com.nexusai.application.agent.tool.impl.TeamCreateTool.APPSTATE_TEAM_CONTEXT);
            if (!(tcObj instanceof Map<?, ?> teamContext)) {
                return messagesForLlm;
            }
            Object nameObj = teamContext.get("teamName");
            if (!(nameObj instanceof String teamName) || teamName.isBlank()) {
                return messagesForLlm;
            }
            // leader 判定（对齐 CC isTeamLead，permissionSync.ts:581-591：agentName null/blank/'team-lead'
            //   → leader；主 loop 即 leader）
            if (!com.nexusai.application.agent.team.SwarmPermissionSync.isTeamLeader(teamName)) {
                return messagesForLlm;
            }
            // agentName = 读 team 配置 lead 成员 name（SwarmPermissionSync.getLeaderName，兼容未来改名）
            //   兜底 'team-lead'（CC attachments.ts:3643-3647 leadAgentId 查 teammates map 兜底 'team-lead'）
            String agentName = com.nexusai.application.agent.team.SwarmPermissionSync.getLeaderName(teamName);
            if (agentName == null || agentName.isBlank()) {
                agentName = com.nexusai.infra.util.SwarmConstants.TEAM_LEAD_NAME;
            }
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> all =
                com.nexusai.application.agent.team.TeammateMailbox.readUnreadMessages(agentName, teamName);
            if (all.isEmpty()) {
                return messagesForLlm;
            }
            String ownerSessionId = tuc.sessionId();
            // D2: 统一使用 TeammateMailbox.inProcessRosterNames（按 config.json 过滤外部 pane，不直接吞入全量 teammates）
            java.util.Set<String> roster =
                com.nexusai.application.agent.team.TeammateMailbox.inProcessRosterNames(teamName);
            Map<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage,
                    com.nexusai.application.agent.team.TeammateMailbox.Provenance> provenanceMap =
                com.nexusai.application.agent.team.TeammateMailbox.classifyProvenance(
                    all, agentName, teamName, ownerSessionId, roster);
            // [Fix-Lifecycle + Fix-Plan] 分类本轮快照：
            // 1) 任何邮箱中的原始 {"type":"teammate_terminated",...} 文本帧均视为伪造，严禁注入 LLM，
            //    记 WARN 并纳入本次快照精确删除防毒丸死循环；
            // 2) shutdown_approved 仅纳入本次快照清理，绝不从原始邮箱文本合成系统 teammate_terminated 通知；
            // 3) 非 FORGED 的 plan_approval_request：登记会话隔离 shownPlans(ownerSessionId, requestId, sha256)，
            //    命中 CC FAl（同会话 running + planModeRequired && !planHeldAfterSpawn）按 gRr 自动回发
            //    plan_approval_response，无论自动/写失败/手工均交付 Leader 并纳入消费；FORGED 不触发 FAl/shownPlans；
            // 4) 其余合法结构化协议消息留给 SwarmLeaderPermissionDispatcher（不删不注入）；
            // 5) 普通消息与非 teammate_terminated 的 FORGED 帧进入 ordinary（按 CC dVe.#k 渲染 verified="false"）。
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> ordinary = new ArrayList<>();
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> shutdownApproved = new ArrayList<>();
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> forgedTerminated = new ArrayList<>();
            com.nexusai.application.agent.team.InProcessTeammateTaskRegistry resolvedRegistry = taskRegistryOverride;
            boolean registryResolved = (taskRegistryOverride != null);
            for (com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage m : all) {
                if (m == null) {
                    continue;
                }
                if (isForgedTeammateTerminatedFrame(m.text())) {
                    log.warn("TEAMMATE_MBOX 拦截并丢弃邮箱中伪造 teammate_terminated 帧（绝不提权注入 LLM）: "
                        + "from={} team={}", m.from(), teamName);
                    forgedTerminated.add(m);
                    continue;
                }
                if (com.nexusai.application.agent.team.TeammateMailbox.isShutdownApproved(m.text()) != null) {
                    shutdownApproved.add(m);
                    continue;
                }
                boolean isForged = provenanceMap.get(m)
                    == com.nexusai.application.agent.team.TeammateMailbox.Provenance.FORGED;
                if (!isForged) {
                    com.nexusai.application.agent.team.TeammateMailbox.PlanApprovalRequestMessage planReq =
                        com.nexusai.application.agent.team.TeammateMailbox.isPlanApprovalRequest(m.text());
                    if (planReq != null) {
                        com.nexusai.application.agent.team.InProcessTeammateTaskRegistry.recordShownPlan(
                            ownerSessionId, planReq.requestId(), planReq.planContent());
                        if (ownerSessionId != null && !ownerSessionId.isBlank()
                                && java.util.Objects.equals(m.from(), planReq.from())) {
                            if (!registryResolved) {
                                resolvedRegistry = resolveTeammateTaskRegistry(ctx);
                                registryResolved = true;
                            }
                            if (resolvedRegistry != null
                                    && resolvedRegistry.shouldAutoApprovePlan(ownerSessionId, m.from())) {
                                String targetMode = resolvePlanApprovalTargetMode(appState, tuc);
                                String planDigest = com.nexusai.application.agent.team.TeammateMailbox
                                    .planDigestSha256(planReq.planContent());
                                String nowIso = com.nexusai.application.agent.team.TeammateMailbox.isoNow();
                                com.nexusai.application.agent.team.TeammateMailbox.PlanApprovalResponseMessage autoResp =
                                    new com.nexusai.application.agent.team.TeammateMailbox.PlanApprovalResponseMessage(
                                        "plan_approval_response", planReq.requestId(), true, null,
                                        nowIso, targetMode, planDigest);
                                java.util.Optional<String> written = com.nexusai.application.agent.team.TeammateMailbox
                                    .writeToMailboxReturningId(
                                        m.from(),
                                        new com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage(
                                            com.nexusai.infra.util.SwarmConstants.TEAM_LEAD_NAME,
                                            com.nexusai.application.agent.team.TeammateMailbox.toCompactJson(autoResp),
                                            nowIso, false, null, null),
                                        teamName,
                                        ownerSessionId);
                                if (written.isEmpty()) {
                                    log.error("[InboxPoller] FAILED to write auto plan_approval_response to {} "
                                        + "(request {}) — teammate is still awaiting approval",
                                        m.from(), planReq.requestId());
                                } else {
                                    log.info("[InboxPoller] Auto-approved plan from {} (request {}, mode={})",
                                        m.from(), planReq.requestId(), targetMode);
                                }
                            }
                        }
                        ordinary.add(m);
                        continue;
                    }
                }
                if (isForged || !com.nexusai.application.agent.team.TeammateMailbox.isStructuredProtocolMessage(m.text())) {
                    ordinary.add(m);
                }
            }
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> toConsume =
                new ArrayList<>(ordinary.size() + shutdownApproved.size() + forgedTerminated.size());
            toConsume.addAll(ordinary);
            toConsume.addAll(shutdownApproved);
            toConsume.addAll(forgedTerminated);
            if (toConsume.isEmpty()) {
                return messagesForLlm;
            }
            List<ChatMessageDto> result = messagesForLlm;
            if (!ordinary.isEmpty()) {
                // idle 折叠：同 agent 多条 idle_notification 只保留最新（对齐 CC attachments.ts:3726-3747）
                List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> collapsed =
                    collapseIdleNotifications(ordinary);
                if (!collapsed.isEmpty()) {
                    // 渲染 + 注入队尾（仅 FORGED 输出 verified="false"；VERIFIED/UNVERIFIABLE 不输出 verified 属性）
                    String content = com.nexusai.application.agent.team.TeammateMailbox.formatTeammateMessages(
                        collapsed, provenanceMap);
                    List<ChatMessageDto> withMailbox = new ArrayList<>(messagesForLlm);
                    withMailbox.add(metaUserMessage(content));
                    result = withMailbox;
                    if (log.isDebugEnabled()) {
                        log.debug("TEAMMATE_MBOX 注入 {} 条 teammate 消息 → messagesForLlm (CC getTeammateMailboxAttachments)",
                            collapsed.size());
                    }
                }
            }
            // 投递后按精确快照集合 toConsume 删除（保留并发写入边界：后到 M2 / 同内容副本 M1_dup 绝不误删）
            boolean deleted = com.nexusai.application.agent.team.TeammateMailbox.deleteDeliveredMessages(
                agentName, teamName, toConsume, ownerSessionId);
            if (!deleted) {
                log.warn("TEAMMATE_MBOX 精确删除已消费快照未落盘（可能下轮重投）: agent={} team={} count={}",
                    agentName, teamName, toConsume.size());
            }
            return result;
        } catch (Exception e) {
            // 注入失败不阻断 LLM 调用（fail loud 仅 log.warn，CC 附件生成失败不抛 → 不阻断 query）
            log.warn("TEAMMATE_MBOX 注入 teammate 消息失败（跳过本轮）: {}", e.toString());
            return messagesForLlm;
        }
    }

    /** [Fix-Plan 方案 A] FAl 运行时延迟解析 SpawnInProcess 单例 registry（绝不在构造期 get，绝不反查 ToolRegistry）。 */
    private static com.nexusai.application.agent.team.InProcessTeammateTaskRegistry resolveTeammateTaskRegistry(
            AgentLoopContext ctx) {
        if (ctx == null || ctx.sessionState() == null) {
            return null;
        }
        org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.team.SpawnInProcess> provider =
            ctx.sessionState().spawnInProcessProvider();
        if (provider == null) {
            return null;
        }
        com.nexusai.application.agent.team.SpawnInProcess sip = provider.getIfAvailable();
        return sip != null ? sip.registry() : null;
    }

    /**
     * [Fix-Plan 附录 D.6] 计算 Leader 授予 teammate 的目标权限模式（对齐 CC {@code gRr} + {@code le}）：
     * <ul>
     *   <li>Leader mode 取值链：{@code appState.toolPermissionContext.mode} →
     *       {@code tuc.permissionContext().mode()} → {@code tuc.permissionMode()}（严禁读 {@code tuc.mode()}）；</li>
     *   <li>Leader 处于 {@code plan} / {@code bubble} / {@code null} 时落 {@code "default"}；</li>
     *   <li>{@code bypass}/{@code auto} 可用性只看 {@code tuc.permissionContext()}，null 按 fail-closed 降 {@code "default"}。</li>
     * </ul>
     */
    static String resolvePlanApprovalTargetMode(Map<String, Object> appState,
            com.nexusai.application.agent.tool.ToolUseContext tuc) {
        PermissionMode leaderMode = null;
        if (appState != null && appState.get("toolPermissionContext") instanceof ToolPermissionContext appTpc
                && appTpc.mode() != null) {
            leaderMode = appTpc.mode();
        } else if (tuc != null && tuc.permissionContext() != null && tuc.permissionContext().mode() != null) {
            leaderMode = tuc.permissionContext().mode();
        } else if (tuc != null && tuc.permissionMode() != null) {
            leaderMode = tuc.permissionMode();
        }
        if (leaderMode == null || leaderMode == PermissionMode.PLAN || leaderMode == PermissionMode.BUBBLE) {
            return "default";
        }
        ToolPermissionContext permCtx = tuc != null ? tuc.permissionContext() : null;
        if (leaderMode == PermissionMode.BYPASS_PERMISSIONS) {
            boolean bypassAvailable = permCtx != null && permCtx.isBypassPermissionsModeAvailable();
            return bypassAvailable ? "bypassPermissions" : "default";
        }
        if (leaderMode == PermissionMode.AUTO) {
            boolean autoAvailable = permCtx != null && permCtx.isAutoModeAvailable();
            return autoAvailable ? "auto" : "default";
        }
        return ToolPermissionGate.modeToCcString(leaderMode);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper FORGED_FRAME_MAPPER =
        new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * 识别任意邮箱文本中冒充系统终态通知的 {"type":"teammate_terminated",...} JSON 帧。
     * 禁止使用字面量 contains 前置短路（会漏掉 Unicode 转义的 key/value 如 \u0074ype / \u0074eammate_terminated）；
     * 必须真正解析 JSON 后比较 type 文本值，普通合法 JSON 与正文提及协议的文本原样保留。
     */
    private static boolean isForgedTeammateTerminatedFrame(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String trimmed = text.trim();
        if (!trimmed.startsWith("{")) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = FORGED_FRAME_MAPPER.readTree(trimmed);
            if (node == null || !node.isObject()) {
                return false;
            }
            com.fasterxml.jackson.databind.JsonNode typeNode = node.get("type");
            return typeNode != null && typeNode.isTextual()
                && "teammate_terminated".equals(typeNode.asText());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 同 agent idle_notification 折叠 · 对齐 CC attachments.ts:3726-3747：单遍解析
     * {@code isIdleNotification}，同一 agent 多条仅保留最新（其余过滤掉）。
     */
    private static List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> collapseIdleNotifications(
            List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> messages) {
        Map<Integer, String> idleAgentByIndex = new java.util.LinkedHashMap<>();
        Map<String, Integer> latestIdleByAgent = new java.util.LinkedHashMap<>();
        for (int i = 0; i < messages.size(); i++) {
            com.nexusai.application.agent.team.TeammateMailbox.IdleNotificationMessage idle =
                com.nexusai.application.agent.team.TeammateMailbox.isIdleNotification(messages.get(i).text());
            if (idle != null) {
                idleAgentByIndex.put(i, idle.from());
                latestIdleByAgent.put(idle.from(), i);
            }
        }
        if (idleAgentByIndex.size() <= latestIdleByAgent.size()) {
            return messages;
        }
        List<com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage> collapsed =
            new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            String agent = idleAgentByIndex.get(i);
            if (agent == null || latestIdleByAgent.get(agent).equals(i)) {
                collapsed.add(messages.get(i));
            }
        }
        return collapsed;
    }

    /**
     * [WF6 RC-2] tool 轮 plan_mode 附件注入 · 对齐 CC {@code getAttachmentMessages}
     * （utils/attachments.ts:881-882）的 {@code maybe('plan_mode', getPlanModeAttachments)} +
     * {@code maybe('plan_mode_exit', getPlanModeExitAttachment)} 生产分支。
     *
     * <p><b>WHY</b>: CC 在 plan 模式每个 tool 轮经 getPlanModeAttachments 注入 plan_mode 附件
     * （携带 planFilePath + planExists），模型据此知道 plan 文件应写到哪；Java 端 EnterPlanModeTool
     * 只置 mode=PLAN 无 planFilePath → 模型永不写 plan 文件 → getPlan 恒 null → plan_file_reference
     * 恒不注入（读侧依赖写侧）。本方法闭合 tool 轮生产侧：每轮读 appState 的 plan 模式 flag +
     * permission mode，经 {@link PlanModeAttachments} 生产 plan_mode/plan_mode_reentry/plan_mode_exit，
     * 渲染为 system-reminder 前置注入。
     *
     * <p><b>[WF6 R1] 计数源累积</b>: 生产出的 plan_mode 附件同步 append 进 {@code state.attachments()}
     * （对齐 CC transcript 累积语义），使 {@code countPlanModeAttachmentsSinceLastExit} 的计数源真正
     * 积累 plan_mode → reminderType 随 attachmentCount 在 full/sparse 间周期切换（%5===1→full）。
     * 配套守卫：{@link #maybeInjectHookAttachments} 渲染循环跳过 plan_mode/plan_mode_reentry/
     * plan_mode_exit（三者由本方法专用注入路径渲染，避免每轮 hook 重渲染破坏节流 + 双发）。
     *
     * @param ctx             loop 基础设施（未使用，保持签名一致）
     * @param state           AgentState（sessionId/agentId/turnCount/messages/attachments 数据源）
     * @param tuc             本轮 per-turn ToolUseContext（appState 读 mode + plan 模式 flag）
     * @param messagesForLlm  当前 LLM 请求消息列表
     * @return 注入后的消息列表；非 plan 模式 / 节流命中 → 原引用
     */
    public static List<ChatMessageDto> maybeInjectPlanModeAttachments(
            AgentLoopContext ctx, AgentState state,
            com.nexusai.application.agent.tool.ToolUseContext tuc,
            List<ChatMessageDto> messagesForLlm) {
        if (state == null || tuc == null) {
            return messagesForLlm;
        }
        try {
            Map<String, Object> appState = tuc.getAppState().apply(null);
            PermissionMode mode = readAppStatePlanMode(appState);
            // ⛔ 不能在这里按「非 PLAN 直接返回」：CC 的 plan_mode_exit 恰恰只在**退出后**
            //   （mode !== 'plan'）产出（exe Ajs: `if (Z(o).mode === "plan") return []`）。
            //   旧实现先早退再调 getPlanModeExitAttachment，后者永远不可达 —— 模型收不到
            //   「已退出计划模式」的一次性提醒。这里改为：两个生产器都调，内部各自判模式。
            PlanProvider provider = new PlanProviderImpl(state.sessionId());
            // 会话级 flags（生产 appState 是不可变快照，且跨 send 不活）
            PlanModeAttachments.PlanModeFlags flags =
                PlanModeAttachments.getOrCreateFlagsBySession(state.sessionId());

            List<AttachmentMessageDto> produced = new ArrayList<>();
            // [D10 双视图] 选边 = modelView()（模型面）：plan_mode 附件是**注入给模型的**
            //   attachment（本方法入参 messagesForLlm 的同类），其 messages 判据源 = CC
            //   attachments.ts getPlanModeAttachments 的 messagesForQuery。
            produced.addAll(PlanModeAttachments.getPlanModeAttachments(
                state.modelView(), state.attachments(), mode, state.agentId(), provider, flags, state.turnCount()));
            produced.addAll(PlanModeAttachments.getPlanModeExitAttachment(
                mode, state.agentId(), provider, flags));

            if (produced.isEmpty()) {
                return messagesForLlm;
            }
            // [WF6 R1] 累积进 state.attachments()（对齐 CC transcript 累积语义），使
            // countPlanModeAttachmentsSinceLastExit 的计数源真正积累 plan_mode →
            // attachmentCount 随轮次递增 → reminderType 在 full/sparse 间周期切换
            // （此前从不 append，计数源恒空 → attachmentCount 恒 1 → reminderType 恒 full，sparse 死代码）。
            for (AttachmentMessageDto a : produced) {
                state.appendAttachment(a);
            }
            if (log.isDebugEnabled()) {
                log.debug("[WF6 R1] tool 轮 plan_mode 附件累积到 state.attachments()：本次 {} 条（累计计数源，供 full/sparse 周期）",
                    produced.size());
            }
            List<ChatMessageDto> withPlan = new ArrayList<>(produced.size() + messagesForLlm.size());
            for (AttachmentMessageDto a : produced) {
                String text = renderHookAttachmentForLlm(a);
                if (text != null) {
                    withPlan.add(metaUserMessage(text));
                }
            }
            withPlan.addAll(messagesForLlm);
            return withPlan;
        } catch (Exception e) {
            log.warn("[WF6 RC-2] tool 轮 plan_mode 附件注入失败（跳过，不中断 LLM 调用）: {}", e.getMessage());
            return messagesForLlm;
        }
    }

    /**
     * [ER-IMP-2026-04 P-21] 每迭代 output_token_usage 附件注入 · 对齐 CC
     * {@code getAttachmentMessages} 的 {@code maybe('output_token_usage', () => Promise.resolve(getOutputTokenUsageAttachment()))}
     * （utils/attachments.ts:980-982，mainThreadAttachments 分支）+ {@code getOutputTokenUsageAttachment()}
     * （utils/attachments.ts:3828-3844）。
     *
     * <p><b>门控（对齐 CC 真源）</b>：
     * <ol>
     *   <li>{@code feature('TOKEN_BUDGET')}（attachments.ts:3829）→ ctx.featureFlags().tokenBudget()</li>
     *   <li>{@code budget === null || budget <= 0 → []}（attachments.ts:3831-3833）→ turnTokenBudget 判空</li>
     *   <li>mainThreadAttachments = isMainThread 才注入（attachments.ts:944）；CC isMainThread =
     *       querySource.startsWith('repl_main_thread')||'sdk'（query.ts:1567-1568）。Java 以
     *       state.agentId()==null 近似（与 checkTokenBudget agentId 语义同源，LlmAgentLoop:4923-4933：
     *       主线程 agentId=undefined）。</li>
     * </ol>
     *
     * <p><b>不持久化</b>: CC getOutputTokenUsageAttachment 为纯函数每迭代重算（值随累计变化），
     * 不写 transcript；Java 同样动态生成注入，不 append state.attachments()（避免跨迭代累积 +
     * 每轮重渲染陈旧值）。注入位置：消息流队尾（对齐 CC query.ts:1588 yield attachment 在既有消息之后；
     * 与 maybeInjectHookAttachments 的队尾 append 路径一致——[IMP-ST-02 TC-04] hook 附件已改 push tail）。
     *
     * @param ctx                   loop 上下文（featureFlags 门控源）
     * @param state                 AgentState（turnTokenBudget/sessionOutputTokens/agentId 数据源）
     * @param cumulativeOutputTokens 本 turn 累计输出 tokens（= CC getTurnOutputTokens()，经 LlmAgentLoop 两累计点）
     * @param messagesForLlm        当前 LLM 请求消息列表
     * @return 注入后的消息列表；门控未过 → 原引用
     */
    public static List<ChatMessageDto> maybeInjectOutputTokenUsage(
            AgentLoopContext ctx, AgentState state,
            int cumulativeOutputTokens,
            List<ChatMessageDto> messagesForLlm) {
        if (state == null || ctx == null || ctx.featureFlags() == null
                || !ctx.featureFlags().tokenBudget()) {
            return messagesForLlm;
        }
        Integer budget = state.turnTokenBudget();
        if (budget == null || budget <= 0) {
            return messagesForLlm;
        }
        if (state.agentId() != null) {
            return messagesForLlm;
        }
        AttachmentMessageDto usage = AttachmentMessageDto.outputTokenUsage(
            cumulativeOutputTokens, (int) state.sessionOutputTokens(), budget);
        String text = renderHookAttachmentForLlm(usage);
        if (text == null) {
            return messagesForLlm;
        }
        List<ChatMessageDto> withUsage = new ArrayList<>(messagesForLlm.size() + 1);
        withUsage.addAll(messagesForLlm);
        withUsage.add(metaUserMessage(text));
        if (log.isDebugEnabled()) {
            log.debug("[LlmAgentLoop] output_token_usage 注入 LLM: turn={} session={} budget={} · CC attachments.ts:980-982/:3828-3844",
                cumulativeOutputTokens, state.sessionOutputTokens(), budget);
        }
        return withUsage;
    }

    /**
     * [prompt-align CTX-06] 每迭代 token_usage 附件注入 · 对齐 CC
     * {@code getAttachmentMessages} 的 {@code maybe('token_usage', () => Promise.resolve(getTokenUsageAttachment(messages, mainLoopModel)))}
     * （utils/attachments.ts:976-978，mainThreadAttachments 分支）+ {@code getTokenUsageAttachment()}
     * （utils/attachments.ts:3806-3821）+ 渲染（messages.ts:4058-4064）。
     *
     * <p><b>门控（对齐 CC 真源）</b>：
     * <ol>
     *   <li>{@code isEnvTruthy(CLAUDE_CODE_ENABLE_TOKEN_USAGE_ATTACHMENT)}（attachments.ts:3808）→
     *       Java 读 sysprop {@code nexusai.enable-token-usage-attachment} + env 双通道</li>
     *   <li>mainThreadAttachments = isMainThread 才注入（attachments.ts:944）；Java 以
     *       state.agentId()==null 近似（与 maybeInjectOutputTokenUsage 同源）</li>
     * </ol>
     *
     * <p><b>数据源</b>：used = {@link TokenEstimator#tokenCountFromLastAPIResponse}（最近消息 usage 反向
     * 扫描，tokens.ts:55-66）；total = {@link #computeBudgetFromGates}（模型 metadata max_context_tokens，
     * = CC getEffectiveContextWindowSize 的 Java 等价）；remaining = total - used（clamp ≥0）。
     *
     * <p><b>不持久化</b>: CC 纯函数每迭代重算，不写 transcript；Java 同 maybeInjectOutputTokenUsage
     * 动态生成注入队尾，不 append state.attachments()。
     *
     * @param ctx           loop 上下文（tokenEstimator / queryConfig 数据源）
     * @param state         AgentState（agentId 主线程守卫）
     * @param model         主循环模型名（context window 解析）
     * @param messagesForLlm 当前 LLM 请求消息列表
     * @return 注入后的消息列表；门控未过 / 数据源缺失 → 原引用
     */
    public static List<ChatMessageDto> maybeInjectTokenUsage(
            AgentLoopContext ctx, AgentState state, String model,
            List<ChatMessageDto> messagesForLlm) {
        if (ctx == null || state == null
                || !envUtilsIsTruthy("CLAUDE_CODE_ENABLE_TOKEN_USAGE_ATTACHMENT", "nexusai.enable-token-usage-attachment")) {
            return messagesForLlm;
        }
        if (state.agentId() != null) {
            return messagesForLlm;
        }
        com.nexusai.application.agent.compact.TokenEstimator te =
            ctx.tokenBudgetBeans() != null ? ctx.tokenBudgetBeans().tokenEstimator() : null;
        if (te == null) {
            return messagesForLlm;
        }
        // [A5-2] 求和 provider 分派：token_usage 注入 used 按 model 判 anthropic（deepseek input 已含
        //   cache hit，4 项和双计 → 注入给模型的 used 虚高）。mapper 不可得（测试）→ 回落 anthropic 语义。
        AgentLoopContext.TokenBudgetBeans beans = ctx.tokenBudgetBeans();
        boolean anthropic = (beans != null && beans.modelMapper() != null && beans.providerMapper() != null)
            ? ContextUsageCalculator.isAnthropic(beans.modelMapper(), beans.providerMapper(), model)
            : true;
        int used = te.tokenCountFromLastAPIResponse(messagesForLlm, anthropic);
        Integer total = computeBudgetFromGates(ctx, ctx.queryConfig(), model);
        if (total == null || total <= 0) {
            return messagesForLlm;
        }
        int remaining = Math.max(0, total - used);
        AttachmentMessageDto usage = AttachmentMessageDto.tokenUsage(used, total, remaining);
        String text = renderHookAttachmentForLlm(usage);
        if (text == null) {
            return messagesForLlm;
        }
        List<ChatMessageDto> withUsage = new ArrayList<>(messagesForLlm.size() + 1);
        withUsage.addAll(messagesForLlm);
        withUsage.add(metaUserMessage(text));
        if (log.isDebugEnabled()) {
            log.debug("[prompt-align CTX-06] token_usage 注入 LLM: used={} total={} remaining={} · CC attachments.ts:976-978/:3806-3821",
                used, total, remaining);
        }
        return withUsage;
    }

    /** 读 env/sysprop 双通道布尔 · CC isEnvTruthy（envUtils.ts:32-37，1/true/yes/on 不区分大小写）。 */
    private static boolean envUtilsIsTruthy(String envName, String syspropName) {
        String sysprop = System.getProperty(syspropName);
        if (sysprop != null && !sysprop.isBlank()) {
            return com.nexusai.application.agent.tasks.TaskSystemConfig.isEnvTruthy(sysprop);
        }
        String env = System.getenv(envName);
        return com.nexusai.application.agent.tasks.TaskSystemConfig.isEnvTruthy(env);
    }

    /**
     * [snip nudge] context_efficiency nudge 注入 · 对齐 CC attachments.ts:929-937（getAttachments 中
     * {@code maybe('context_efficiency', () => getContextEfficiencyAttachment(messages ?? []))}）+
     * attachments.ts:3963-3983（getContextEfficiencyAttachment）+ messages.ts:4148-4161（渲染）。
     *
     * <p><b>CC 触发链（四门 AND）</b>:
     * <ol>
     *   <li>getAttachments 门：{@code feature('HISTORY_SNIP')}（attachments.ts:934）——context_efficiency
     *       在 {@code allThreadAttachments} 共享数组（attachments.ts:915-941），<b>非 mainThread 也评估</b>
     *       （不在 mainThreadAttachments），故不加 agentId 守卫。</li>
     *   <li>getContextEfficiencyAttachment 门：{@code feature('HISTORY_SNIP')}（attachments.ts:3966）</li>
     *   <li>{@code isSnipRuntimeEnabled()}（attachments.ts:3974 · 恒 true，snipCompact.ts:154-156）</li>
     *   <li>{@code shouldNudgeForSnips(messages)}（attachments.ts:3978 · 消息数 ≥ 30，snipCompact.ts:163-165）
     *       —— <b>[snip-nudge-percent 2026-09-13] Java 侧门 4 改为「上下文剩余百分比 ≤ 阈值」，
     *       偏离 CC 的 snip nudge（CC 用消息条数）；口径与注入形态对齐 CC 的 compaction_reminder</b>
     *       （窗口 = DB models.max_context_tokens，已用 = 真实 API usage；缺值 → 不注入）</li>
     * </ol>
     * Java 端单一 {@code historySnip()} 门覆盖第 1/2 门（同一 CC flag）；isSnipRuntimeEnabled 保留显式调用
     * （对齐 CC 两函数引用，恒 true）。
     *
     * <p><b>渲染</b>（messages.ts:4148-4161）: {@code wrapMessagesInSystemReminder([
     * createUserMessage({ content: SNIP_NUDGE_TEXT, isMeta: true })])} → Java =
     * {@code "<system-reminder>\n" + SNIP_NUDGE_TEXT + "\n</system-reminder>"} 的 isMeta user 消息
     * （{@link #metaUserMessage}，对齐 CC wrapInSystemReminder messages.ts:3097-3099）。
     *
     * <p><b>计数源（snip-nudge-count 修复，对齐 CCB query.ts:1894-1902）</b>: CC 真源 getAttachmentMessages
     * 实参 = {@code messagesForQuery.concat(assistantMessages, toolResults)} —— <b>snip 投影后的模型可见
     * 消息</b>（messagesForQuery 已由 query.ts:591-592 snipCompactIfNeeded 剔除 removedUuids；CCB store
     * 同样 append-only，但判据数的是投影面）。Java 侧相应取 {@code messagesForLlm}（本方法注入目标，初值
     * = 本迭代 messagesForQuery · LlmAgentLoop:5301，snip 投影在 :5014 / autocompact :5138 已就位），即
     * 「本轮实际发给模型的消息链」。<b>不能数 {@code state.rawMessages()} 全量</b>：Java snip 是请求级投影
     * （B5 d-2，state 保留被 snip 消息不删），若数全量则模型越 snip、判据不降，达阈值后每轮重复注入 nudge
     * （旧缺陷，固化见 LlmAgentLoopSnipMicroWiringTest）。state 参数仅保留用于守卫 + 诊断日志
     * （全量 vs 可见条数对比，可确认 snip 生效）。注入位置 = 消息流队尾（对齐 CC query.ts:1588 yield
     * attachment 在既有消息之后）。动态生成不持久化（CC 纯函数每迭代重算，同
     * {@link #maybeInjectOutputTokenUsage}）。
     *
     * <p><b>WHY nudge 是给模型看的 isMeta 消息</b>: CC SNIP_NUDGE_TEXT 提示「模型考虑 /force-snip 或 snip
     * 工具」压缩（snipCompact.ts:17-18），createUserMessage isMeta:true（messages.ts:4154-4156）——
     * isMeta 消息不污染用户转录、渲染层按 isMeta 隐藏，Java ChatMessageDto.isMeta 同语义（R32-c-1）。
     *
     * @param ctx           loop 上下文（featureFlags.historySnip 门控源）
     * @param settingsResolver 压缩配置 DB 实时读源（可 null；DB settings.history_snip_enabled 覆盖
     *                          FeatureFlags，null 回落；snipNudgeThreshold 门 4 阈值 DB 覆盖）
     * @param model         当前有效模型名（窗口计算入参；可 null）
     * @param state         AgentState（仅守卫 + 诊断日志用；判据不依赖它，见上「计数源」）
     * @param messagesForLlm 当前 LLM 请求消息列表（注入目标）
     * @return 注入后的消息列表；任一门未过 → 原引用
     */
    public static List<ChatMessageDto> maybeInjectContextEfficiencyNudge(
            AgentLoopContext ctx,
            com.nexusai.application.agent.compact.CompactSettingsResolver settingsResolver,
            String model,
            AgentState state,
            List<ChatMessageDto> messagesForLlm) {
        // [V52 X1-3] HISTORY_SNIP 门 DB-aware：DB settings.history_snip_enabled 有值覆盖
        // ctx.featureFlags().historySnip()（null 回落 FeatureFlags，零行为变化）。单次 DB 读。
        boolean historySnipEnabled;
        Boolean dbSnip = settingsResolver != null ? settingsResolver.historySnipEnabled() : null;
        if (dbSnip != null) {
            historySnipEnabled = dbSnip;
        } else {
            historySnipEnabled = ctx != null && ctx.featureFlags() != null && ctx.featureFlags().historySnip();
        }
        if (state == null || ctx == null || ctx.featureFlags() == null || !historySnipEnabled) {
            // CC 门 1/2：attachments.ts:934 + attachments.ts:3966 同一 feature('HISTORY_SNIP')
            if (log.isDebugEnabled()) {
                log.debug("[LlmAgentLoop] context_efficiency nudge 跳过: HISTORY_SNIP 关 · CC attachments.ts:934/:3966");
            }
            return messagesForLlm;
        }
        // CC 门 3：isSnipRuntimeEnabled()（attachments.ts:3974，恒 true，snipCompact.ts:154-156）
        if (!SnipCompactor.isSnipRuntimeEnabled()) {
            if (log.isDebugEnabled()) {
                log.debug("[LlmAgentLoop] context_efficiency nudge 跳过: isSnipRuntimeEnabled=false · CC attachments.ts:3974");
            }
            return messagesForLlm;
        }
        // CC 门 4：[snip-nudge-percent 2026-09-13] 判据 = 上下文剩余百分比 ≤ 阈值
        //   （原为「模型可见消息条数 ≥ 窗口自适应档位」，与真实上下文压力脱钩：实测 1M 窗口下
        //    900 条约等于已用 40%，远未满就开始每轮提示，当日 363 次）。
        //   口径见 contextRemainingPercent：窗口 = DB models.max_context_tokens，已用 = 真实 API usage。
        //   缺值（无 usage / beans 缺失 / 模型名为空）→ 不注入（宁可不提示，也不臆测）。
        int remainingThreshold = SnipCompactor.resolveSnipNudgeRemainingPercent(
            settingsResolver != null ? settingsResolver.snipNudgeThreshold() : null);
        Integer remainingPct = contextRemainingPercent(ctx, model, messagesForLlm);
        if (remainingPct == null || remainingPct > remainingThreshold) {
            if (log.isDebugEnabled()) {
                log.debug("[LlmAgentLoop] context_efficiency nudge 跳过: 上下文剩余={}%（阈值≤{}%，null=数据缺失）· snip-nudge-percent",
                    remainingPct, remainingThreshold);
            }
            return messagesForLlm;
        }
        // CC 渲染（messages.ts:4148-4161）：SNIP_NUDGE_TEXT 包 <system-reminder> 的 isMeta user 消息
        String text = "<system-reminder>\n" + SnipCompactor.SNIP_NUDGE_TEXT + "\n</system-reminder>";
        List<ChatMessageDto> withNudge = new ArrayList<>(messagesForLlm.size() + 1);
        withNudge.addAll(messagesForLlm);
        withNudge.add(metaUserMessage(text));
        if (log.isInfoEnabled()) {
            log.info("[LlmAgentLoop] context_efficiency nudge 注入 LLM 队尾: 上下文剩余={}% ≤ 阈值{}%, isMeta=true · snip-nudge-percent",
                remainingPct, remainingThreshold);
        }
        return withNudge;
    }

    /**
     * [snip-nudge-percent 2026-09-13] 反扫「最近一条携带 usage 的 assistant 消息」并投影为 AgentUsage。
     *
     * <p><b>姐妹实现</b>：{@code SubagentExecutor.extractUsageFromMessages}
     * （backend/src/main/java/com/nexusai/application/agent/tool/impl/SubagentExecutor.java:4849，
     * 包级 static 不可跨包调用，故此处另写一份）。两者<b>刻意不同构</b>，差异全在「无数据」语义上：
     * <ul>
     *   <li><b>终值</b>：姐妹实现无 assistant → {@link AgentUsage#EMPTY}；本实现 → {@code null}。
     *       WHY: EMPTY 会让 snapshot 算出 used=0 → 剩余 100%，而 null 让调用方走「不注入」——
     *       两者在阈值=100 时行为相反，nudge 判据必须能区分「没数据」与「用量为零」。</li>
     *   <li><b>回扫深度</b>：姐妹实现只试末条 assistant，命中即返回（内容为 EMPTY 或 0/0 也返回）；
     *       本实现跳过「无 usage 且 input/output 双双为 null」的 assistant 继续向前找。</li>
     *   <li><b>null 元素</b>：姐妹实现直接解引用 {@code msg.role()}；本实现跳过 null 元素。</li>
     * </ul>
     *
     * <p><b>本实现独有</b>：cache 字段为 null 时用 {@link ChatMessageDto} 的
     * {@code inputCacheReadTokens/inputCacheCreationTokens} 组件回填 —— DB 水合后的消息
     * {@code usage().cacheXxx} 恒为 null（MessageService 经 {@link AgentUsage#fromInputOutput} 构造，
     * cache 值只落到 DTO 组件），直接用会让 Anthropic 协议少算 cache → used 偏小 → 剩余偏大
     * → 该提示时不提示。
     *
     * @param messages 消息列表（可为 null）
     * @return 最近 assistant 消息的 usage；**无可用数据 → null**（刻意不返回 {@link AgentUsage#EMPTY}：
     *         EMPTY 会让 snapshot 算出 used=0 → 剩余 100%，与「没有数据」在阈值=100 时行为相反）
     */
    public static AgentUsage extractContextUsage(List<ChatMessageDto> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto msg = messages.get(i);
            if (msg == null || msg.role() != Role.assistant) {
                continue;
            }
            AgentUsage usage = msg.usage();
            if (usage == null) {
                if (msg.inputTokens() == null && msg.outputTokens() == null) {
                    continue;
                }
                usage = AgentUsage.fromInputOutput(msg.inputTokens(), msg.outputTokens());
            }
            Long cacheRead = usage.cacheReadInputTokens() != null
                ? usage.cacheReadInputTokens()
                : (msg.inputCacheReadTokens() != null ? msg.inputCacheReadTokens().longValue() : null);
            Long cacheCreate = usage.cacheCreationInputTokens() != null
                ? usage.cacheCreationInputTokens()
                : (msg.inputCacheCreationTokens() != null ? msg.inputCacheCreationTokens().longValue() : null);
            if (cacheRead != null || cacheCreate != null) {
                usage = new AgentUsage(usage.inputTokens(), usage.outputTokens(),
                    cacheCreate, cacheRead,
                    usage.serverToolUse(), usage.serviceTier(), usage.cacheCreation(),
                    usage.inferenceGeo(), usage.iterations(), usage.speed(),
                    usage.cacheDeletedInputTokens());
            }
            return usage;
        }
        return null;
    }

    /**
     * [snip-nudge-percent 2026-09-13] 取「当前上下文剩余百分比」· 口径 = {@link ContextUsageCalculator#snapshot}。
     *
     * <p><b>口径</b>（用户 2026-09-13 裁定）：窗口 = DB {@code models.max_context_tokens}（按当前模型名
     * 反查；未配置回落 {@code CompactConstants.CONTEXT_WINDOW_UNCONFIGURED_DEFAULT = 1_048_576}，
     * 回落路径打 WARN）；已用 = <b>真实 API 返回的 usage token（非估算）</b>。该口径即本仓
     * {@code ContextUsageCalculator} 类 javadoc 声明的「[P3-d] 上下文口径唯一权威」，本方法把它接到
     * nudge 注入链上（此前 nudge 用的是「阈值口径」，两套口径对同一刻给出不同数字）。
     *
     * <p><b>为什么不用 CompactThresholdSystem.getEffectiveContextWindowSize</b>：那是「阈值口径」
     * （原始窗口 − summary 预留 − settings 收窄），与展示口径非同一数；且它在非主线程 loop 里由上层
     * 置 null → effectiveWindow=0 → 阈值回落（实测子代理路径 264/414 次落此分支）。本方法自行查 DB
     * 窗口，**不依赖 thresholdSystem**，故子代理路径自动正确。
     *
     * @param ctx      loop 上下文（TokenBudgetBeans 提供 ModelMapper/ProviderMapper）
     * @param model    当前有效模型名（窗口与协议分派的入参）
     * @param messages 当前 LLM 请求消息列表（反扫 usage 的数据源）
     * @return 剩余百分比（0..100）；数据源缺失（无 usage / beans 缺失 / 模型名为空）→ null
     */
    public static Integer contextRemainingPercent(
            AgentLoopContext ctx, String model, List<ChatMessageDto> messages) {
        if (ctx == null || model == null || model.isBlank()) {
            return null;
        }
        AgentLoopContext.TokenBudgetBeans beans = ctx.tokenBudgetBeans();
        if (beans == null) {
            return null;
        }
        AgentUsage usage = extractContextUsage(messages);
        if (usage == null) {
            return null;
        }
        ContextUsageCalculator.Snapshot snap = ContextUsageCalculator.snapshot(
            beans.modelMapper(), beans.providerMapper(), model, usage);
        if (log.isDebugEnabled()) {
            log.debug("[snip-nudge-percent] 上下文剩余={}%（window={} used={}）model={} · 口径 ContextUsageCalculator.snapshot",
                snap.percentLeft(), snap.contextWindow(), snap.contextTokensUsed(), model);
        }
        return snap.percentLeft();
    }

    /**
     * [snip-ccb-align] 对齐 CCB messages.ts:2667-2686 + appendMessageTagToUserMessage
     * （messages.ts:1913-1968）：HISTORY_SNIP 门控给 user 消息（非 isMeta）的 API-bound 副本
     * 末尾追加 {@code \n[id:<6位短id>]} tag，让模型能引用消息 ID 调用 SnipTool
     * （CCB "This lets Claude reference message IDs when calling the snip tool"）。
     *
     * <p><b>只改 API-bound 副本，不污染 state.rawMessages()</b>（CCB messages.ts:1914-1916
     * "Only mutates the API-bound copy, not the stored message"）：ChatMessageDto 不可变，
     * 用 {@code withContent(content + tag)} 构造副本。门控与 CCB messages.ts:2673-2685 一致：
     * HISTORY_SNIP 开 + isSnipRuntimeEnabled() —— "don't inject [id:] tags when the tool
     * isn't available (confuses the model and wastes tokens on every non-meta user message)"。
     *
     * <p><b>发送边界</b>：LlmAgentLoop ModelRequest 构造前（:5194）调用 —— 与 CCB 在
     * normalizeMessagesForAPI（API 发送前）注入同位置。
     *
     * @param ctx           loop 上下文（featureFlags.historySnip 门控源）
     * @param settingsResolver 压缩配置 DB 实时读源（可 null；DB settings.history_snip_enabled
     *                          覆盖 FeatureFlags，null 回落）
     * @param messagesForLlm 当前 LLM 请求消息列表（注入目标；只改副本）
     * @return 注入后的列表；任一门未过 / 无 user 消息 → 原引用
     */
    public static List<ChatMessageDto> maybeAppendSnipIdTags(
            AgentLoopContext ctx,
            com.nexusai.application.agent.compact.CompactSettingsResolver settingsResolver,
            List<ChatMessageDto> messagesForLlm) {
        if (messagesForLlm == null || messagesForLlm.isEmpty()) {
            return messagesForLlm;
        }
        boolean historySnipEnabled;
        Boolean dbSnip = settingsResolver != null ? settingsResolver.historySnipEnabled() : null;
        if (dbSnip != null) {
            historySnipEnabled = dbSnip;
        } else {
            historySnipEnabled = ctx != null && ctx.featureFlags() != null && ctx.featureFlags().historySnip();
        }
        if (!historySnipEnabled || !SnipCompactor.isSnipRuntimeEnabled()) {
            if (log.isDebugEnabled()) {
                log.debug("[LlmAgentLoop] snip [id:] tag 注入跳过: HISTORY_SNIP={} isSnipRuntime={} · CCB messages.ts:2673-2685",
                    historySnipEnabled, SnipCompactor.isSnipRuntimeEnabled());
            }
            return messagesForLlm;
        }
        List<ChatMessageDto> out = null;
        // [snip-protect-recent 2026-09-13 · D4 后为「首尾双保护」] 受保护的非 meta 用户消息不打 [id:] 标记
        //   = {首条} ∪ {最后 SnipCompactor.KEEP_RECENT_USER_TURNS 条} —— 模型看不到 id 即无法点名
        //   （三层保护的「防误操」层；真正的保护是 SnipTool 的硬门）。
        //   判据与 SnipCompactor.protectedUserIndices 单点共享，过滤条件必须与之【语义一致】
        //   （role==user && !isMeta：本循环取反 continue 见下方循环首行守卫，
        //   彼处断言式判定见 SnipCompactor.isNonMetaUser(Object)）—— 改一处必须同步改另一处，
        //   否则会出现「打了标记但不可裁」或「没打标记却可裁」的不一致（规则十一：同一能力只留一套判据）。
        //   两处形态不同（取反 continue vs 断言式判定），刻意不抽公共谓词：抽出会把「候选过滤」
        //   与「保护决策」两件事耦合起来。
        Set<Integer> protectedIdx = SnipCompactor.protectedUserIndices(messagesForLlm);
        for (int i = 0; i < messagesForLlm.size(); i++) {
            ChatMessageDto m = messagesForLlm.get(i);
            if (m == null || m.role() != Role.user || Boolean.TRUE.equals(m.isMeta())) {
                continue;   // 非目标消息：out 已初始化时元素已在复制中，无需额外处理
            }
            if (protectedIdx.contains(i)) {
                continue;   // 受保护（首条 + 最后 N 条非 meta 用户消息，D4 首尾双保护）：不打标记
            }
            String tag = "\n[id:" + SnipCompactor.deriveShortMessageId(m.id()) + "]";
            String content = m.content() == null ? tag : m.content() + tag;
            if (out == null) {
                // 惰性复制：首个待注入 user 才复制（否则返回原引用，零行为变化）
                out = new java.util.ArrayList<>(messagesForLlm);
            }
            out.set(i, m.withContent(content));
        }
        return out != null ? out : messagesForLlm;
    }

    /** 读 appState.toolPermissionContext.mode（对齐 CompactConversationContext.isInPlanMode 读侧）。 */
    private static PermissionMode readAppStatePlanMode(Map<String, Object> appState) {
        if (appState == null) {
            return PermissionMode.DEFAULT;
        }
        Object tpc = appState.get("toolPermissionContext");
        if (tpc instanceof ToolPermissionContext p) {
            return p.mode();
        }
        return PermissionMode.DEFAULT;
    }

    /**
     * [P1-2] per-turn 动态技能 attachment 装配 · 对齐 CC utils/attachments.ts:2547-2601
     * {@code getDynamicSkillAttachments}。
     *
     * <p>读文件工具（Write/Edit/Read）写入的 {@code dynamicSkillDirTriggers}（共享可变 Set），
     * 逐目录 readdir 子目录 + stat SKILL.md 存在过滤（CC :2565-2573），构建
     * {@code type='dynamic_skill'} attachment（CC :2588-2593）append 到 state.attachments()
     * （transcript/UI 记录），最后 clear()（CC :2597）。
     *
     * <p><b>不注入 LLM</b>：CC messages.ts:3723-3727 明确 {@code case 'dynamic_skill': return []} ——
     * 动态技能仅供 UI，技能本身已加载并可经 Skill tool 使用。故渲染层
     * {@link #renderHookAttachmentForLlm} default 分支返回 null，本方法仅写 transcript。
     *
     * <p>try-catch 不阻塞主链（CC :2579-2582 忽略目录读取失败）+ 中文日志。
     *
     * @param state                  AgentState（appendAttachment 记录）
     * @param dynamicSkillDirTriggers 共享可变触发 Set（文件工具 .add / 本方法 clear）
     * @param cwd                    展示路径基准（CC getCwd() 等价 · displayPath = relative(cwd, skillDir)）
     */
    /**
     * @param skillAllowlist 会话级技能白名单（null = 不过滤；空列表 = 全禁）· 对齐 CC
     *                       dynamic_skill 生产侧 {@code if(e.agentId===void 0) y=Tve(y,DX())}
     *                       （仅主线程套用，由调用方判定后传入）
     */
    public static void collectDynamicSkillAttachments(AgentState state,
                                                      java.util.Set<String> dynamicSkillDirTriggers,
                                                      Path cwd,
                                                      java.util.List<String> skillAllowlist) {
        if (state == null || dynamicSkillDirTriggers == null || dynamicSkillDirTriggers.isEmpty()) {
            return;
        }
        java.util.List<String> dirs = new java.util.ArrayList<>(dynamicSkillDirTriggers);
        try {
            for (String skillDir : dirs) {
                try {
                    java.util.List<String> skillNames = new java.util.ArrayList<>();
                    try (java.util.stream.Stream<Path> entries = Files.list(Paths.get(skillDir))) {
                        java.util.List<Path> children = entries.collect(java.util.stream.Collectors.toList());
                        for (Path child : children) {
                            if (!Files.isDirectory(child)) {
                                continue;
                            }
                            // stat(resolve(skillDir, name, 'SKILL.md')) 存在过滤（CC :2568）
                            if (Files.isRegularFile(child.resolve("SKILL.md"))) {
                                skillNames.add(child.getFileName().toString());
                            }
                        }
                    }
                    // [CC 对齐] 白名单只作用在「新发现技能」的名字上（null = 不过滤）。
                    java.util.List<String> allowedNames =
                        com.nexusai.application.agent.skill.SessionSkillAllowlistRegistry
                            .filterNamesByAllowlist(skillNames, skillAllowlist);
                    if (allowedNames != null && !allowedNames.isEmpty()) {
                        String displayPath = displayPathOf(cwd, skillDir);
                        state.appendAttachment(AttachmentMessageDto.dynamicSkill(skillDir, allowedNames, displayPath));
                        if (log.isInfoEnabled()) {
                            log.info("[P1-2] 动态技能 attachment 装配: dir={} skills={} display={} · CC attachments.ts:2547-2601",
                                skillDir, allowedNames.size(), displayPath);
                        }
                    }
                } catch (Exception e) {
                    // 忽略目录读取失败（CC :2579-2582 catch → {skillDir, skillNames:[]}）
                    if (log.isDebugEnabled()) {
                        log.debug("[P1-2] 动态技能目录读取失败, 跳过: dir={} cause={}", skillDir, e.toString());
                    }
                }
            }
        } finally {
            // 每 turn 装配后 clear · 对齐 CC attachments.ts:2597（per-turn 语义，避免跨 turn 残留）
            dynamicSkillDirTriggers.clear();
        }
    }

    /** displayPath = relative(cwd, skillDir) · CC attachments.ts:2592 relative(getCwd(), skillDir)。 */
    private static String displayPathOf(Path cwd, String skillDir) {
        if (cwd == null) {
            return skillDir;
        }
        try {
            return cwd.toAbsolutePath().normalize()
                .relativize(Paths.get(skillDir).toAbsolutePath().normalize()).toString();
        } catch (IllegalArgumentException e) {
            return skillDir; // 跨盘符 → 绝对路径兜底
        }
    }

    /**
     * [WF6 R1] 判定是否 tool 轮 plan 类型附件（由 maybeInjectPlanModeAttachments 专用路径渲染）。
     * 仅 plan_mode / plan_mode_reentry / plan_mode_exit —— 三者经 tool 轮生产器每轮渲染（含节流 +
     * full/sparse 周期），持久化进 state.attachments() 仅作计数源，不得再由 hook 路径重渲染。
     * plan_file_reference 不在此列（compact 重建链写入，经 hook 路径渲染为 system-reminder）。
     */
    private static boolean isPlanModeAttachmentType(String type) {
        return "plan_mode".equals(type) || "plan_mode_reentry".equals(type) || "plan_mode_exit".equals(type);
    }

    /**
     * 单个 attachment → LLM 可见文本 · 对齐 CC {@code normalizeAttachmentForAPI}
     * (utils/messages.ts:4090-4136; invoked_skills 见 :3644-3662). 返回 null 表示该类型不注入 LLM
     * (CC 返回 []).
     */
    /**
     * [prompt-align CTX-05] plan_mode V2 agent 数 · 对齐 CC {@code getPlanModeV2AgentCount()}
     * （utils/planModeV2.ts:5-17）：env {@code CLAUDE_CODE_PLAN_V2_AGENT_COUNT} 优先（parseInt 1-10），
     * 否则按订阅制（max/enterprise/team=3）——Java 无订阅模型 → 默认 1（CC 非 max/enterprise/team 默认）。
     * env 读 sysprop + env 双通道（isEnvTruthy 前例）。
     *
     * @return Plan agent 并行数（1-10）
     */
    private static int planModeV2AgentCount() {
        String v = readPlanModeV2Env("CLAUDE_CODE_PLAN_V2_AGENT_COUNT", "nexusai.plan-v2-agent-count");
        int count = parsePlanModeV2Count(v);
        return count > 0 ? count : 1;
    }

    /**
     * [prompt-align CTX-05] plan_mode V2 explore agent 数 · 对齐 CC {@code getPlanModeV2ExploreAgentCount()}
     * （utils/planModeV2.ts:19-31）：env {@code CLAUDE_CODE_PLAN_V2_EXPLORE_AGENT_COUNT} 优先（1-10），
     * 否则默认 3（CC :43）。Java 无订阅模型 → 默认 3。
     *
     * @return Explore agent 并行数（1-10）
     */
    private static int planModeV2ExploreAgentCount() {
        String v = readPlanModeV2Env("CLAUDE_CODE_PLAN_V2_EXPLORE_AGENT_COUNT", "nexusai.plan-v2-explore-agent-count");
        int count = parsePlanModeV2Count(v);
        return count > 0 ? count : 3;
    }

    /** 读 plan_mode V2 env · sysprop 优先、env 兜底（CC process.env 读 env；Java 双通道）。 */
    private static String readPlanModeV2Env(String envName, String syspropName) {
        String sysprop = System.getProperty(syspropName);
        if (sysprop != null && !sysprop.isBlank()) {
            return sysprop;
        }
        return System.getenv(envName);
    }

    /** [GLB-07] 读 CLAUDE_CODE_VERIFY_PLAN env · sysprop+env 双通道（对齐 readPlanModeV2Env 前例）。 */
    private static String readVerifyPlanEnv() {
        return readPlanModeV2Env("CLAUDE_CODE_VERIFY_PLAN", "nexusai.verify-plan");
    }

    /** 解析 plan_mode V2 agent 数 · CC parseInt 1-10（NaN/越界 → 无效返回 -1，调用方回落默认）。 */
    private static int parsePlanModeV2Count(String v) {
        if (v == null || v.isBlank()) {
            return -1;
        }
        try {
            int count = Integer.parseInt(v.trim());
            return (count > 0 && count <= 10) ? count : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String renderHookAttachmentForLlm(AttachmentMessageDto a) {
        String type = a.type();
        String hookName = a.hookName() != null ? a.hookName() : "?";
        String content = a.content();
        switch (type) {
            // [hook message 普通消息通道] hook_user_message 渲染 case 已删除: CC 中 hook
            //   message 是普通 user 消息 (toolHooks.ts:478-480 → toolExecution.ts:815
            //   resultingMessages → query.ts:1395 filter type==='user'), 非 attachment.
            //   两端生产均已改普通消息通道结算, 不再产生 hook_user_message attachment:
            //   - PreToolUse: StreamingToolExecutor injectPreToolUseHookAttachments →
            //     pendingHookUserMessages → newMessages 桥 (与 tool_result 同批, 一次性).
            //   - 非 PreToolUse (SessionStart/Setup/UserPromptSubmit/SessionEnd/failure):
            //     LlmAgentLoop.injectHookResultMessage → appendPlainHookMessage →
            //     state.rawMessages() 一次性 user 消息 (对齐 CC sessionStart.ts:141-142).
            //   若仍残留 hook_user_message attachment (防御), 走 default → 不渲染, 避免
            //   常驻 attachment 每轮重渲染成 isMeta 消息.
            case "hook_blocking_error":
                // [batch1-A · wrap 补齐] CC messages.ts:4530-4538（真源，非注释）:
                //   createUserMessage({ content: wrapInSystemReminder(
                //     `${attachment.hookName} hook blocking error from command: "` +
                //     `${attachment.blockingError.command}": ${attachment.blockingError.blockingError}`),
                //     isMeta: true })
                //   wrapInSystemReminder = `<system-reminder>\n${content}\n</system-reminder>`（:3488-3490，
                //   前后各一换行、无缩进）。Java AttachmentMessageDto 已承载 command
                //   （AttachmentMessageDto.java:76-78，[H3 v3 修复]；生产方 HookRegistry:2867/2960/
                //   3189/3281 与 HookOutputParser:464 均传 blockingError.command()）→ 补 `from command:` 段。
                //   保留 content 空→null 守卫（CC 无此门，恒渲染；Java 防御，走 maybeInjectHookAttachments
                //   队尾注入）。包裹写法沿用同 switch 既有先例（hook_stopped_continuation :3104 /
                //   skill_listing :3144）。
                return (content == null || content.isBlank()) ? null
                    : "<system-reminder>\n" + hookName + " hook blocking error from command: \""
                        + (a.command() != null ? a.command() : "") + "\": " + content + "\n</system-reminder>";
            case "hook_stopped_continuation":
                // [V-SH-2 · 修订 CTX-10] 渲染形状对齐 CC normalizeAttachmentForAPI
                //   （messages.ts:4130-4136）：`{hookName} hook stopped continuation: {message}`
                //   wrapInSystemReminder（<system-reminder>\n{content}\n</system-reminder>, :3097-3100）
                //   + isMeta:true。终止语义不变：CC 同一 query() 内 shouldPreventContinuation → 立即
                //   return {reason:'hook_stopped'}（query.ts:1519-1520），渲染结果随 toolResults 丢弃，
                //   同次 query() 后续 LLM 调用永不送达模型。Java 跨 turn 防重注入由
                //   maybeInjectHookAttachments 跳过名单承担（下 :2288 之后补 hook_stopped_continuation
                //   continue）——终止已由 LlmAgentLoop.hasHookStoppedContinuation + ExitReason.HOOK_STOPPED
                //   承载（:6408/:8488），渲染可产文本（对齐 CC 写法）但永不被 LLM 消费（对齐 CC 同 query
                //   丢弃）。content 空 → null 守卫保留（CC 渲染 message 恒非空，防御）。原 return null
                //   亦为防跨 turn 注入，现等价由跳过名单承担。
                return (content == null || content.isBlank()) ? null
                    : "<system-reminder>\n" + hookName + " hook stopped continuation: " + content + "\n</system-reminder>";
            case "hook_additional_context":
                // [batch1-A · wrap 补齐] CC messages.ts:4557-4569（真源，非注释）:
                //   if (attachment.content.length === 0) return []                    // :4558-4560
                //   createUserMessage({ content: wrapInSystemReminder(
                //     `${attachment.hookName} hook additional context: ${attachment.content.join('\n')}`),
                //     isMeta: true })                                                // :4561-4567
                //   join('\n') 已由 AttachmentMessageDto.hookAdditionalContext 工厂承担
                //   （AttachmentMessageDto.java:623-632 → String.join("\n", contexts)）→ 此处 content 即已 join 串。
                return (content == null || content.isBlank()) ? null
                    : "<system-reminder>\n" + hookName + " hook additional context: " + content
                        + "\n</system-reminder>";
            case "hook_success":
                // [batch1-A · wrap 补齐] CC messages.ts:4539-4556（真源，非注释）:
                //   if (hookEvent !== 'SessionStart' && hookEvent !== 'UserPromptSubmit') return []  // :4540-4545
                //   if (attachment.content === '') return []                                        // :4546-4548
                //   createUserMessage({ content: wrapInSystemReminder(
                //     `${attachment.hookName} hook success: ${attachment.content}`), isMeta: true })  // :4549-4555
                //   注：Java 空内容门用 isBlank()（比 CC 的 === '' 更宽，防御串 " "）—— 既有约定，本批未动。
                String ev = a.hookEvent();
                boolean sessionEvent = "SessionStart".equals(ev) || "UserPromptSubmit".equals(ev);
                if (!sessionEvent || content == null || content.isBlank()) {
                    return null;
                }
                return "<system-reminder>\n" + hookName + " hook success: " + content + "\n</system-reminder>";
            case "skill_listing":
                // [skill-listing-cc-align 2026-09-10 纠偏] 对齐 CC utils/messages.ts:4160-4170
                //   normalizeAttachmentForAPI case 'skill_listing'（**非**旧注释误引的 :3728-3738 —— 该区间是
                //   plan-mode pair-planning 指令文本，与 skill_listing 无关；skill_listing 分支经 grep 确认为
                //   :4160 唯一命中）:
                //     if (!attachment.content) return []                              // :4161-4163
                //     return wrapMessagesInSystemReminder([createUserMessage({        // :4164-4170
                //       content: `The following skills are available for use with the Skill tool:\n\n${attachment.content}`,
                //       isMeta: true })])
                //   wrapInSystemReminder = `<system-reminder>\n${content}\n</system-reminder>`。
                //   注：本 case 现为「形状保留」路径 —— skill_listing 注入自本批起改由 LlmAgentLoop 每 run
                //   构造真实 user 消息（AgentLoopContext.skillListingMessage）尾随当前用户消息，且本方法
                //   调用点已 `continue` 跳过 skill_listing（防双份）；保留本 case 仅为与 CC
                //   normalizeAttachmentForAPI 的 case 面对齐（CC 有对应物，属死代码决策规则的「保留」侧）。
                return (content == null || content.isBlank()) ? null
                    : "<system-reminder>\nThe following skills are available for use with the Skill tool:\n\n"
                        + content + "\n</system-reminder>";
            case "skill_discovery":
                // [C-30] 对齐 CC utils/messages.ts:3503-3520 normalizeAttachmentForAPI case 'skill_discovery'
                //   （在 feature('EXPERIMENTAL_SKILL_SEARCH') 守卫块内处理，Java 端 type 恒由 C-30 消费点注入）:
                //   - attachment.skills.length === 0 → return [] (:3507)
                //   - lines = skills.map(s => `- ${s.name}: ${s.description}`) (:3508)
                //   - content = `Skills relevant to your task:\n\n${lines.join('\n')}\n\n` +
                //     `These skills encode project-specific conventions. ` +
                //     `Invoke via Skill("<name>") for complete instructions.` (:3511-3515)
                //   - wrapInSystemReminder `<system-reminder>\n${content}\n</system-reminder>` (:3097-3100)
                java.util.List<AttachmentMessageDto.SkillDiscoveryRef> discovered = a.discoveredSkills();
                if (discovered == null || discovered.isEmpty()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[C-30] skill_discovery 渲染: skills 为空 → 不注入 (CC messages.ts:3507 skills.length===0 return [])");
                    }
                    return null;
                }
                String discoveryLines = discovered.stream()
                    .map(s -> "- " + s.name() + ": " + (s.description() != null ? s.description() : ""))
                    .collect(java.util.stream.Collectors.joining("\n"));
                String discoveryBody = "Skills relevant to your task:\n\n" + discoveryLines
                    + "\n\nThese skills encode project-specific conventions. "
                    + "Invoke via Skill(\"<name>\") for complete instructions.";
                if (log.isDebugEnabled()) {
                    log.debug("[C-30] skill_discovery 渲染: skills={} 注入 LLM (CC messages.ts:3503-3520)",
                        discovered.size());
                }
                return "<system-reminder>\n" + discoveryBody + "\n</system-reminder>";
            case "invoked_skills":
                // [P1-6-READ-2] 对齐 CC utils/messages.ts:3644-3662 normalizeAttachmentForAPI
                // case 'invoked_skills' (CC 真源, 非注释):
                //   - skills 空 → return [] (:3645-3646)
                //   - per-skill `### Skill: ${name}\nPath: ${path}\n\n${content}` join `\n\n---\n\n` (:3652-3654)
                //   - 前导 `The following skills were invoked in this session. Continue to follow these guidelines:\n\n` (:3658)
                //   - wrapInSystemReminder `<system-reminder>\n${content}\n</system-reminder>` (:3656-3661 + :3097-3100)
                java.util.List<AttachmentMessageDto.SkillRef> invokedSkills = a.skills();
                if (invokedSkills == null || invokedSkills.isEmpty()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[P1-6-READ-2] invoked_skills 渲染: skills 为空 → 不注入 (CC messages.ts:3645-3646 return [])");
                    }
                    return null;
                }
                String skillsContent = invokedSkills.stream()
                    .map(s -> "### Skill: " + s.name() + "\nPath: " + s.path() + "\n\n"
                        + (s.content() != null ? s.content() : ""))
                    .collect(java.util.stream.Collectors.joining("\n\n---\n\n"));
                String skillsBody = "The following skills were invoked in this session. Continue to follow these guidelines:\n\n"
                    + skillsContent;
                if (log.isInfoEnabled()) {
                    log.info("[P1-6-READ-2] invoked_skills 渲染首次命中: skills={} 注入 LLM (CC messages.ts:3644-3662)",
                        invokedSkills.size());
                }
                if (log.isDebugEnabled()) {
                    log.debug("[P1-6-READ-2] invoked_skills 渲染: skills={} 已注入 LLM", invokedSkills.size());
                }
                return "<system-reminder>\n" + skillsBody + "\n</system-reminder>";
            case "file": {
                // [P3-CROSS-1] 对齐 CC utils/messages.ts:3545-3590 normalizeAttachmentForAPI case 'file'
                //   (tool_use(FileRead)+tool_result 对) — Java 端降级为 meta user message 内嵌截断后文件内容
                //   (Java provider 不支持经 attachment 通道注入 tool_use/tool_result 对, 降级路径在 plan 内明示)
                AttachmentMessageDto.FileRef fileRef = a.file();
                if (fileRef == null || fileRef.content() == null || fileRef.content().isBlank()) {
                    return null;
                }
                String fileNote = fileRef.truncated()
                    ? " Note: The file " + fileRef.filename() + " was too large and has been truncated to the first "
                        + CompactConstants.POST_COMPACT_MAX_TOKENS_PER_FILE
                        + " tokens. Don't tell the user about this truncation. Use Read to read more of the file if you need."
                    : "";
                return "<system-reminder>\nThe following file was read before the last conversation was summarized:\n\n### "
                    + fileRef.filename() + "\n\n" + fileRef.content() + fileNote + "\n</system-reminder>";
            }
            case "compact_file_reference": {
                // [prompt-align GLB-08] 对齐 CC utils/messages.ts:3592-3599 case 'compact_file_reference'：
                //   content = `Note: ${attachment.filename} was read before the last conversation was summarized,
                //   but the contents are too large to include. Use ${FileReadTool.name} tool if you need to access
                //   it.`（:3595，FileReadTool.name='Read' 常量化 FILE_READ_TOOL_NAME）。wrapInSystemReminder + isMeta。
                //   filename null/blank → 不注入（Java 防御）。归 compact 域：Java 无 compact_file_reference
                //   producer（压缩后大文件引用走既有 file case）→ render 防御纯渲染。
                String cfFilename = a.referenceFilename();
                if (cfFilename == null || cfFilename.isBlank()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[GLB-08] compact_file_reference 渲染: filename 空 → 不注入 (CC messages.ts:3595)");
                    }
                    return null;
                }
                String cfContent = "Note: " + cfFilename
                    + " was read before the last conversation was summarized, but the contents are too large to include. Use "
                    + ToolNameConstants.FILE_READ_TOOL_NAME + " tool if you need to access it.";
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-08] compact_file_reference 渲染: filename={} 注入 LLM (CC messages.ts:3592-3599)",
                        cfFilename);
                }
                return "<system-reminder>\n" + cfContent + "\n</system-reminder>";
            }
            case "pdf_reference": {
                // [prompt-align GLB-09] 对齐 CC utils/messages.ts:3600-3612 case 'pdf_reference'：
                //   content = `PDF file: ${filename} (${pageCount} pages, ${formatFileSize(fileSize)}). ` +
                //   `This PDF is too large to read all at once. You MUST use the ${FILE_READ_TOOL_NAME} tool
                //   with the pages parameter to read specific page ranges (e.g., pages: "1-5"). Do NOT call
                //   ${FILE_READ_TOOL_NAME} without the pages parameter or it will fail. Start by reading the
                //   first few pages to understand the structure, then read more as needed. Maximum 20 pages per
                //   request.`（:3604-3608，FILE_READ_TOOL_NAME='Read'）。wrapInSystemReminder + isMeta。
                //   pdf null → 不注入（Java 防御）。归 attachments/pdf 域：Java 有 PDF 上传通道但无该
                //   注入提示 → render 防御保留，producer 接线登记 pdf 域未来。
                AttachmentMessageDto.PdfRef pdfRef = a.pdfReference();
                if (pdfRef == null) {
                    if (log.isDebugEnabled()) {
                        log.debug("[GLB-09] pdf_reference 渲染: pdf 引用空 → 不注入 (CC messages.ts:3600-3612)");
                    }
                    return null;
                }
                String pdfContent = "PDF file: " + pdfRef.filename() + " (" + pdfRef.pageCount()
                    + " pages, " + formatFileSize(pdfRef.fileSize()) + "). "
                    + "This PDF is too large to read all at once. You MUST use the "
                    + ToolNameConstants.FILE_READ_TOOL_NAME + " tool with the pages parameter "
                    + "to read specific page ranges (e.g., pages: \"1-5\"). Do NOT call "
                    + ToolNameConstants.FILE_READ_TOOL_NAME + " without the pages parameter "
                    + "or it will fail. Start by reading the first few pages to understand the structure, then read more as needed. "
                    + "Maximum 20 pages per request.";
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-09] pdf_reference 渲染: filename={} pages={} 注入 LLM (CC messages.ts:3600-3612)",
                        pdfRef.filename(), pdfRef.pageCount());
                }
                return "<system-reminder>\n" + pdfContent + "\n</system-reminder>";
            }
            case "directory": {
                // [prompt-align GLB-01] 对齐 CC utils/messages.ts:3525-3537 case 'directory'：
                //   CC 原为 Bash ls tool_use + tool_result 对（:3527-3535，command=`ls ${quote([path])}`，
                //   stdout=attachment.content）；Java provider 不支持经 attachment 通道注入
                //   tool_use/tool_result 对 → 降级为 meta user message（P3-CROSS-1 file case 降级范式，
                //   CC quote([path]) shell 引号在降级路径不适用）。文案镜像 file case 结构
                //   （'The following directory was listed before the last conversation was summarized:'）。
                //   path/content null/blank → 不注入（Java 防御）。Java 无目录附件通道（生产零 producer）
                //   → 防御纯渲染，登记 N/A。
                AttachmentMessageDto.DirectoryRef dir = a.directory();
                if (dir == null || dir.path() == null || dir.path().isBlank()
                    || dir.content() == null || dir.content().isBlank()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[GLB-01] directory 渲染: path/content 空 → 不注入 (CC messages.ts:3525-3537)");
                    }
                    return null;
                }
                String dirContent = "The following directory was listed before the last conversation was summarized:\n\n### "
                    + dir.path() + "\n\n" + dir.content();
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-01] directory 渲染: path={} 降级注入 LLM (CC messages.ts:3525-3537)",
                        dir.path());
                }
                return "<system-reminder>\n" + dirContent + "\n</system-reminder>";
            }
            case "diagnostics": {
                // [prompt-align GLB-02] 对齐 CC utils/messages.ts:3812-3825 case 'diagnostics'：
                //   files.length===0 → return []（:3813）→ Java null 不注入；否则
                //   summary = DiagnosticTrackingService.formatDiagnosticsSummary(files)（:3816-3817）→
                //   content = `<new-diagnostics>The following new diagnostic issues were detected:\n\n${summary}
                //   </new-diagnostics>`（:3821）wrapInSystemReminder + isMeta。formatDiagnosticsSummary
                //   等价见本类私有助手（对齐 services/diagnosticTracking.ts:352-394，含 figures 符号映射 +
                //   MAX_DIAGNOSTICS_SUMMARY_CHARS=4000 截断 + '…[truncated]' U+2026）。
                //   归 LSP 域：Java 有 LspDiagnosticRegistry 基建但无该 attachment 渲染与 producer →
                //   render 防御保留，producer 接线登记 LSP 域未来。
                java.util.List<AttachmentMessageDto.DiagnosticsFileRef> diagFiles = a.diagnosticsFiles();
                if (diagFiles == null || diagFiles.isEmpty()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[GLB-02] diagnostics 渲染: files 空 → 不注入 (CC messages.ts:3813 files.length===0 return [])");
                    }
                    return null;
                }
                String diagSummary = formatDiagnosticsSummary(diagFiles);
                String diagContent = "<new-diagnostics>The following new diagnostic issues were detected:\n\n"
                    + diagSummary + "</new-diagnostics>";
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-02] diagnostics 渲染: files={} 注入 LLM (CC messages.ts:3812-3825)",
                        diagFiles.size());
                }
                return "<system-reminder>\n" + diagContent + "\n</system-reminder>";
            }
            case "agent_listing_delta": {
                // [prompt-align GLB-04] 对齐 CC utils/messages.ts:4194-4215 case 'agent_listing_delta'：
                //   三段拼装 parts.join('\n\n')（:4195-4214）：
                //   - addedLines 非空 → header = isInitial ? 'Available agent types for the Agent tool:'
                //     : 'New agent types are now available for the Agent tool:'，+ '\n' + addedLines.join('\n')
                //   - removedTypes 非空 → 'The following agent types are no longer available:\n' +
                //     removedTypes.map(t=>'- '+t).join('\n')
                //   - isInitial && showConcurrencyNote → 并发提示段
                //   wrapInSystemReminder + isMeta。addedLines 空 且 removedTypes 空 → 不注入（Java 防御；
                //   CC 不守卫空 parts 会渲染空串，Java 以 null 等价不注入）。
                //   归 subagent/agent 域：Java 无 agent_listing_delta producer → 防御纯渲染。
                AttachmentMessageDto.AgentListingDeltaRef ald = a.agentListingDelta();
                if (ald == null) {
                    return null;
                }
                java.util.List<String> aldAdded = ald.addedLines() != null ? ald.addedLines() : java.util.List.of();
                java.util.List<String> aldRemoved = ald.removedTypes() != null ? ald.removedTypes() : java.util.List.of();
                if (aldAdded.isEmpty() && aldRemoved.isEmpty()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[GLB-04] agent_listing_delta 渲染: added/removed 均空 → 不注入 (CC messages.ts:4194-4215)");
                    }
                    return null;
                }
                java.util.List<String> aldParts = new java.util.ArrayList<>();
                if (!aldAdded.isEmpty()) {
                    String aldHeader = ald.isInitial()
                        ? "Available agent types for the Agent tool:"
                        : "New agent types are now available for the Agent tool:";
                    aldParts.add(aldHeader + "\n" + String.join("\n", aldAdded));
                }
                if (!aldRemoved.isEmpty()) {
                    aldParts.add("The following agent types are no longer available:\n"
                        + aldRemoved.stream().map(t -> "- " + t).collect(java.util.stream.Collectors.joining("\n")));
                }
                if (ald.isInitial() && ald.showConcurrencyNote()) {
                    aldParts.add("Launch multiple agents concurrently whenever possible, to maximize performance; to do that, use a single message with multiple tool uses.");
                }
                String aldContent = String.join("\n\n", aldParts);
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-04] agent_listing_delta 渲染: added={} removed={} 注入 LLM (CC messages.ts:4194-4215)",
                        aldAdded.size(), aldRemoved.size());
                }
                return "<system-reminder>\n" + aldContent + "\n</system-reminder>";
            }
            case "mcp_instructions_delta": {
                // [prompt-align GLB-05] 对齐 CC utils/messages.ts:4216-4231 case 'mcp_instructions_delta'：
                //   两段拼装 parts.join('\n\n')（:4217-4230）：
                //   - addedBlocks 非空 → '# MCP Server Instructions\n\nThe following MCP servers have provided
                //     instructions for how to use their tools and resources:\n\n' + addedBlocks.join('\n\n')
                //   - removedNames 非空 → 'The following MCP servers have disconnected. Their instructions above
                //     no longer apply:\n' + removedNames.join('\n')
                //   wrapInSystemReminder + isMeta。addedBlocks/removedNames 均空 → 不注入（Java 防御）。
                //   与 SP-30 静态 mcp_instructions section（SystemPromptSections，会话冻结）区分——本 case 是
                //   MCP 指令增删事件 attachment 的动态渲染。消费方（A1 已接线）：
                //   ① 发送边界 {@link #maybeRenderDeltaAttachmentsForApi} —— 把持久化的 delta JSON
                //      payload 渲染成本文案（附件结构化持久化 + 发送时渲染）；
                //   ② 本类 hook 附件注入链（{@link #maybeInjectHookAttachments}）。
                AttachmentMessageDto.McpInstructionsDeltaRef mid = a.mcpInstructionsDelta();
                if (mid == null) {
                    return null;
                }
                java.util.List<String> midAdded = mid.addedBlocks() != null ? mid.addedBlocks() : java.util.List.of();
                java.util.List<String> midRemoved = mid.removedNames() != null ? mid.removedNames() : java.util.List.of();
                if (midAdded.isEmpty() && midRemoved.isEmpty()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[GLB-05] mcp_instructions_delta 渲染: added/removed 均空 → 不注入 (CC messages.ts:4216-4231)");
                    }
                    return null;
                }
                java.util.List<String> midParts = new java.util.ArrayList<>();
                if (!midAdded.isEmpty()) {
                    midParts.add("# MCP Server Instructions\n\nThe following MCP servers have provided instructions for how to use their tools and resources:\n\n"
                        + String.join("\n\n", midAdded));
                }
                if (!midRemoved.isEmpty()) {
                    midParts.add("The following MCP servers have disconnected. Their instructions above no longer apply:\n"
                        + String.join("\n", midRemoved));
                }
                String midContent = String.join("\n\n", midParts);
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-05] mcp_instructions_delta 渲染: added={} removed={} 注入 LLM (CC messages.ts:4216-4231)",
                        midAdded.size(), midRemoved.size());
                }
                return "<system-reminder>\n" + midContent + "\n</system-reminder>";
            }
            case "plan_file_reference": {
                // [P3-CROSS-1] 对齐 CC utils/messages.ts:3636-3643 case 'plan_file_reference'
                //   content: `A plan file exists from plan mode at: ${attachment.planFilePath}\n\nPlan contents:\n\n
                //   ${attachment.planContent}\n\nIf this plan is relevant to the current work and not already
                //   complete, continue working on it.`
                AttachmentMessageDto.PlanRef plan = a.plan();
                if (plan == null || plan.planFilePath() == null
                    || plan.planContent() == null || plan.planContent().isBlank()) {
                    return null;
                }
                return "<system-reminder>\nA plan file exists from plan mode at: " + plan.planFilePath()
                    + "\n\nPlan contents:\n\n" + plan.planContent()
                    + "\n\nIf this plan is relevant to the current work and not already complete, continue working on it.\n</system-reminder>";
            }
            case "plan_mode": {
                // [prompt-align CTX-05] 对齐 CC getPlanModeV2Instructions（messages.ts:3207-3300）——
                //   头部（Plan mode is active...+## Plan File Info+planFileInfo+READ-ONLY note :3227-3232 已对齐）
                //   之后补全 `## Plan Workflow` Phase 1-5 全文（含 agentCount/exploreAgentCount 动态插值 +
                //   getPlanPhase4Section PLAN_PHASE4_CONTROL + AskUserQuestion/ExitPlanMode/Explore/Plan 常量）。
                //   Java 常量：BuiltInAgents.EXPLORE/PLAN 已存在（:36-37），工具名用字面量 'AskUserQuestion'/
                //   'ExitPlanMode'（AskUserQuestionTool/prompt.ts:3 + ExitPlanModeTool/constants.ts:1）。
                //   CC isPlanModeInterviewPhaseEnabled（3P 默认关）与 getPewterLedgerVariant trim/cut/cap 实验臂
                //   （planModeV2.ts:5-38，Java 无 Statsig 通道）不实现，登记注释。
                //   isSubAgent 守卫：CC getPlanModeV2Instructions 对 subAgent 返回 []（:3214-3216）；Java
                //   plan_mode attachment 仅主线程生产（PermissionMode.PLAN 判定），防御返回 null。
                String planFilePath = a.plan() != null ? a.plan().planFilePath() : null;
                // 子代理分支（CC rqi）：子代理不能写计划文件、不能走主会话审批，只要求它把结论
                // 完整写进最终消息。旧实现 return null 把这条约束整条丢掉了。
                if (a.isSubAgent()) {
                    String subPlanFileInfo = a.planExists() && planFilePath != null
                        ? "A plan file already exists at " + planFilePath
                            + ". You can read it and make incremental edits using the Edit tool if you need to."
                        : planFilePath != null
                            ? "No plan file exists yet. You should create your plan at " + planFilePath
                                + " using the Write tool if you need to."
                            : "No plan file exists yet. Do not write a plan file.";
                    String subContent = "Plan mode is active. The user indicated that they do not want you to execute yet "
                        + "-- you MUST NOT make any edits, run any non-readonly tools (including changing configs or "
                        + "making commits), or otherwise make any changes to the system. This supercedes any other "
                        + "instructions you have received (for example, to make edits). Instead, you should:\n\n"
                        + "## Plan File Info:\n" + subPlanFileInfo + "\n"
                        + "You should build your plan incrementally by writing to or editing this file. NOTE that this "
                        + "is the only file you are allowed to edit - other than this you are only allowed to take "
                        + "READ-ONLY actions.\nAnswer the user's query comprehensively, using the AskUserQuestion tool "
                        + "if you need to ask the user clarifying questions. If you do use AskUserQuestion, make sure "
                        + "you ask all clarifying questions you need to fully understand the user's intent before proceeding.";
                    return "<system-reminder>\n" + subContent + "\n</system-reminder>";
                }
                // sparse 分支（CC oqi）：完整五阶段只在首轮/状态变化时发，其余轮发一句简短提醒。
                // 旧实现不看 reminderType，每个 tool 轮都重复整份 workflow（约 4.7K 字符）。
                if ("sparse".equals(a.reminderType())) {
                    String sparsePath = planFilePath != null ? planFilePath : "(no plan file)";
                    String sparseContent = "Plan mode still active (see full instructions earlier in conversation). "
                        + "Read-only except plan file (" + sparsePath + "). Follow 5-phase workflow. "
                        + "End turns with AskUserQuestion (for clarifications) or ExitPlanMode (for plan approval). "
                        + "Never ask about plan approval via text or AskUserQuestion.";
                    return "<system-reminder>\n" + sparseContent + "\n</system-reminder>";
                }
                String planFileInfo;
                if (a.planExists() && planFilePath != null) {
                    planFileInfo = "A plan file already exists at " + planFilePath
                        + ". You can read it and make incremental edits using the Edit tool.";
                } else if (planFilePath != null) {
                    planFileInfo = "No plan file exists yet. You should create your plan at " + planFilePath
                        + " using the Write tool.";
                } else {
                    planFileInfo = "No plan file exists yet. You should create your plan and write it to the plan file.";
                }
                // CC getPlanModeV2AgentCount / getPlanModeV2ExploreAgentCount（planModeV2.ts:5-38）：
                //   env 覆盖（1-10）优先；Java 无订阅模型（max/enterprise/team=3）→ 默认 agentCount=1、
                //   exploreAgentCount=3（CC 非 max/enterprise/team 默认值）。env 读 sysprop+env 双通道。
                int agentCount = planModeV2AgentCount();
                int exploreAgentCount = planModeV2ExploreAgentCount();
                StringBuilder wf = new StringBuilder();
                wf.append("### Phase 1: Initial Understanding\n");
                wf.append("Goal: Gain a comprehensive understanding of the user's request by reading through code and asking them questions. Critical: In this phase you should only use the Explore subagent type.\n\n");
                wf.append("1. Focus on understanding the user's request and the code associated with their request. Actively search for existing functions, utilities, and patterns that can be reused — avoid proposing new code when suitable implementations already exist.\n\n");
                wf.append("2. **Launch up to ").append(exploreAgentCount).append(" Explore agents IN PARALLEL** (single message, multiple tool calls) to efficiently explore the codebase.\n");
                wf.append("   - Use 1 agent when the task is isolated to known files, the user provided specific file paths, or you're making a small targeted change.\n");
                wf.append("   - Use multiple agents when: the scope is uncertain, multiple areas of the codebase are involved, or you need to understand existing patterns before planning.\n");
                wf.append("   - Quality over quantity - ").append(exploreAgentCount).append(" agents maximum, but you should try to use the minimum number of agents necessary (usually just 1)\n");
                wf.append("   - If using multiple agents: Provide each agent with a specific search focus or area to explore. Example: One agent searches for existing implementations, another explores related components, a third investigating testing patterns\n\n");
                wf.append("### Phase 2: Design\n");
                wf.append("Goal: Design an implementation approach.\n\n");
                wf.append("Launch Plan agent(s) to design the implementation based on the user's intent and your exploration results from Phase 1.\n\n");
                wf.append("You can launch up to ").append(agentCount).append(" agent(s) in parallel.\n\n");
                wf.append("**Guidelines:**\n");
                wf.append("- **Default**: Launch at least 1 Plan agent for most tasks - it helps validate your understanding and consider alternatives\n");
                wf.append("- **Skip agents**: Only for truly trivial tasks (typo fixes, single-line changes, simple renames)\n");
                if (agentCount > 1) {
                    // CC :3257-3272 agentCount>1 才拼接的多 agent 段
                    wf.append("- **Multiple agents**: Use up to ").append(agentCount).append(" agents for complex tasks that benefit from different perspectives\n\n");
                    wf.append("Examples of when to use multiple agents:\n");
                    wf.append("- The task touches multiple parts of the codebase\n");
                    wf.append("- It's a large refactor or architectural change\n");
                    wf.append("- There are many edge cases to consider\n");
                    wf.append("- You'd benefit from exploring different approaches\n\n");
                    wf.append("Example perspectives by task type:\n");
                    wf.append("- New feature: simplicity vs performance vs maintainability\n");
                    wf.append("- Bug fix: root cause vs workaround vs prevention\n");
                    wf.append("- Refactoring: minimal change vs clean architecture\n");
                }
                wf.append("\nIn the agent prompt:\n");
                wf.append("- Provide comprehensive background context from Phase 1 exploration including filenames and code path traces\n");
                wf.append("- Describe requirements and constraints\n");
                wf.append("- Request a detailed implementation plan\n\n");
                wf.append("### Phase 3: Review\n");
                wf.append("Goal: Review the plan(s) from Phase 2 and ensure alignment with the user's intentions.\n");
                wf.append("1. Read the critical files identified by agents to deepen your understanding\n");
                wf.append("2. Ensure that the plans align with the user's original request\n");
                wf.append("3. Use AskUserQuestion to clarify any remaining questions with the user\n\n");
                // CC getPlanPhase4Section（messages.ts:3190-3204）：getPewterLedgerVariant()=null 默认 → PLAN_PHASE4_CONTROL（:3156-3164）
                wf.append("### Phase 4: Final Plan\n");
                wf.append("Goal: Write your final plan to the plan file (the only file you can edit).\n");
                wf.append("- Begin with a **Context** section: explain why this change is being made — the problem or need it addresses, what prompted it, and the intended outcome\n");
                wf.append("- Include only your recommended approach, not all alternatives\n");
                wf.append("- Ensure that the plan file is concise enough to scan quickly, but detailed enough to execute effectively\n");
                wf.append("- Include the paths of critical files to be modified\n");
                wf.append("- Reference existing functions and utilities you found that should be reused, with their file paths\n");
                wf.append("- Include a verification section describing how to test the changes end-to-end (run the code, use MCP tools, run tests)\n\n");
                wf.append("### Phase 5: Call ExitPlanMode\n");
                wf.append("At the very end of your turn, once you have asked the user questions and are happy with your final plan file - you should always call ExitPlanMode to indicate to the user that you are done planning.\n");
                wf.append("This is critical - your turn should only end with either using the AskUserQuestion tool OR calling ExitPlanMode. Do not stop unless it's for these 2 reasons\n\n");
                wf.append("**Important:** Use AskUserQuestion ONLY to clarify requirements or choose between approaches. Use ExitPlanMode to request plan approval. Do NOT ask about plan approval in any other way - no text questions, no AskUserQuestion. Phrases like \"Is this plan okay?\", \"Should I proceed?\", \"How does this plan look?\", \"Any changes before we start?\", or similar MUST use ExitPlanMode.\n\n");
                wf.append("NOTE: At any point in time through this workflow you should feel free to ask the user questions or clarifications using the AskUserQuestion tool. Don't make large assumptions about user intent. The goal is to present a well researched plan to the user, and tie any loose ends before implementation begins.");

                String planModeContent = "Plan mode is active. The user indicated that they do not want you to execute yet "
                    + "-- you MUST NOT make any edits (with the exception of the plan file mentioned below), run any "
                    + "non-readonly tools (including changing configs or making commits), or otherwise make any changes "
                    + "to the system. This supercedes any other instructions you have received.\n\n## Plan File Info:\n"
                    + planFileInfo
                    + "\nYou should build your plan incrementally by writing to or editing this file. NOTE that this is "
                    + "the only file you are allowed to edit - other than this you are only allowed to take READ-ONLY actions."
                    + "\n\n## Plan Workflow\n\n"
                    + wf;
                return "<system-reminder>\n" + planModeContent + "\n</system-reminder>";
            }
            case "plan_mode_reentry": {
                // [WF6 RC-2] 对齐 CC utils/messages.ts:3829-3846 case 'plan_mode_reentry'：
                //   一次性提示模型重新进入 plan 模式，先读旧 plan 再决定覆盖/续写。
                AttachmentMessageDto.PlanRef reentryPlan = a.plan();
                String reentryPath = reentryPlan != null ? reentryPlan.planFilePath() : null;
                if (reentryPath == null) {
                    return null;
                }
                String reentryContent = "## Re-entering Plan Mode\n\n"
                    + "You are returning to plan mode after having previously exited it. A plan file exists at "
                    + reentryPath + " from your previous planning session.\n\n"
                    + "**Before proceeding with any new planning, you should:**\n"
                    + "1. Read the existing plan file to understand what was previously planned\n"
                    + "2. Evaluate the user's current request against that plan\n"
                    + "3. Decide how to proceed:\n"
                    + "   - **Different task**: If the user's request is for a different task—even if it's similar or related—start fresh by overwriting the existing plan\n"
                    + "   - **Same task, continuing**: If this is explicitly a continuation or refinement of the exact same task, modify the existing plan while cleaning up outdated or irrelevant sections\n"
                    + "4. Continue on with the plan process and most importantly you should always edit the plan file one way or the other before calling ExitPlanMode\n\n"
                    + "Treat this as a fresh planning session. Do not assume the existing plan is relevant without evaluating it first.";
                return "<system-reminder>\n" + reentryContent + "\n</system-reminder>";
            }
            case "plan_mode_exit": {
                // [WF6 RC-2] 对齐 CC utils/messages.ts:3848-3857 case 'plan_mode_exit'：
                //   一次性提示模型已退出 plan 模式可执行变更；planExists → 附 plan 文件路径。
                AttachmentMessageDto.PlanRef exitPlan = a.plan();
                String exitPath = exitPlan != null ? exitPlan.planFilePath() : null;
                String planReference = a.planExists() && exitPath != null
                    ? " The plan file is located at " + exitPath + " if you need to reference it."
                    : "";
                String exitContent = "## Exited Plan Mode\n\n"
                    + "You have exited plan mode. You can now make edits, run tools, and take actions."
                    + planReference;
                return "<system-reminder>\n" + exitContent + "\n</system-reminder>";
            }
            case "auto_mode": {
                // [prompt-align GLB-03] 对齐 CC getAutoModeInstructions（utils/messages.ts:3419-3451）：
                //   attachment.reminderType 'full'|'sparse' 分派（CC original: attachment.reminderType,
                //   :3419-3426）—— sparse 前缀 → getAutoModeSparseInstructions（:3446 单行）；其余（含 null）
                //   → getAutoModeFullInstructions（:3428-3438 全文：'## Auto Mode Active' + 6 条 bullet，
                //   em dash U+2014）。wrapInSystemReminder `<system-reminder>\n${content}\n</system-reminder>`
                //   （:3097-3100）+ isMeta。
                //   门控归 producer 侧（permissions 域未来接线）：CC getAutoModeAttachments
                //   （utils/attachments.ts:1336-1373）按 runtime permissionContext.mode==='auto' ||
                //   (mode==='plan' && isAutoModeActive())（:1341-1347）+ turn 节流（:1349-1361）+ full/sparse
                //   周期（:1363-1371）产出；Java 无 auto_mode producer（生产零命中）→ 本 case 为防御纯渲染。
                String autoContent = "sparse".equals(a.reminderType())
                    ? "Auto mode still active (see full instructions earlier in conversation). Execute autonomously, minimize interruptions, prefer action over planning."
                    : "## Auto Mode Active\n\n"
                        + "Auto mode is active. The user chose continuous, autonomous execution. You should:\n\n"
                        + "1. **Execute immediately** — Start implementing right away. Make reasonable assumptions and proceed on low-risk work.\n"
                        + "2. **Minimize interruptions** — Prefer making reasonable assumptions over asking questions for routine decisions.\n"
                        + "3. **Prefer action over planning** — Do not enter plan mode unless the user explicitly asks. When in doubt, start coding.\n"
                        + "4. **Expect course corrections** — The user may provide suggestions or course corrections at any point; treat those as normal input.\n"
                        + "5. **Do not take overly destructive actions** — Auto mode is not a license to destroy. Anything that deletes data or modifies shared or production systems still needs explicit user confirmation. If you reach such a decision point, ask and wait, or course correct to a safer method instead.\n"
                        + "6. **Avoid data exfiltration** — Post even routine messages to chat platforms or work tickets only if the user has directed you to. You must not share secrets (e.g. credentials, internal documentation) unless the user has explicitly authorized both that specific secret and its destination.";
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-03] auto_mode 渲染: reminderType={} 注入 LLM (CC messages.ts:3419-3451)",
                        a.reminderType());
                }
                return "<system-reminder>\n" + autoContent + "\n</system-reminder>";
            }
            case "auto_mode_exit": {
                // [prompt-align GLB-03] 对齐 CC utils/messages.ts:3863-3871 case 'auto_mode_exit'：
                //   静态文本 '## Exited Auto Mode'（:3864-3866 逐字），无 payload 守卫。wrapInSystemReminder
                //   + isMeta。门控归 producer 侧：CC getAutoModeExitAttachment（utils/attachments.ts:1380-1399）
                //   需 needsAutoModeExitAttachment() 且非 auto 活动态；Java 无 producer（生产零命中）→ 防御纯渲染。
                String autoExitContent = "## Exited Auto Mode\n\n"
                    + "You have exited auto mode. The user may now want to interact more directly. "
                    + "You should ask clarifying questions when the approach is ambiguous rather than making assumptions.";
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-03] auto_mode_exit 渲染: 静态文本注入 LLM (CC messages.ts:3863-3871)");
                }
                return "<system-reminder>\n" + autoExitContent + "\n</system-reminder>";
            }
            case "task_status": {
                // [P3-CROSS-1] 对齐 CC utils/messages.ts:3954-4024 case 'task_status' 三状态分支
                //   (killed 简短 / running 防重复 spawn 提示 / completed 含 deltaSummary+outputFilePath)
                AttachmentMessageDto.TaskStatusRef t = a.taskStatus();
                if (t == null) {
                    return null;
                }
                String displayStatus = "killed".equals(t.status()) ? "stopped" : t.status();
                if ("killed".equals(t.status())) {
                    // CC:3958-3969 — 中断的工作, 原始 transcript delta 无用 → 简短提示
                    return "<system-reminder>\nTask \"" + t.description() + "\" (" + t.taskId()
                        + ") was stopped by the user.\n</system-reminder>";
                }
                if ("running".equals(t.status())) {
                    // CC:3973-3995 — 防重复 spawn (该 attachment 仅压缩后 emit, 原始 spawn 消息已消失)
                    // [prompt-align CTX-08] running 分支补 with SendMessage（claude.exe 2.1.328 无文件分支原文）
                    StringBuilder parts = new StringBuilder("Background agent \"" + t.description() + "\" ("
                        + t.taskId() + ") is still running.");
                    if (t.deltaSummary() != null && !t.deltaSummary().isBlank()) {
                        parts.append(" Progress: ").append(t.deltaSummary());
                    }
                    if (t.outputFilePath() != null && !t.outputFilePath().isBlank()) {
                        parts.append(" Do NOT spawn a duplicate. You will be notified when it completes. You can read partial output at ")
                            .append(t.outputFilePath()).append(" or send it a message with SendMessage.");
                    } else {
                        parts.append(" Do NOT spawn a duplicate. You will be notified when it completes. Send it a message with SendMessage if you need a progress report before then.");
                    }
                    return "<system-reminder>\n" + parts + "\n</system-reminder>";
                }
                // CC:3997-4024 — completed/failed 含完整 delta
                StringBuilder msg = new StringBuilder("Task " + t.taskId());
                msg.append(" (type: ").append(t.taskType()).append(")");
                msg.append(" (status: ").append(displayStatus).append(")");
                msg.append(" (description: ").append(t.description()).append(")");
                if (t.deltaSummary() != null && !t.deltaSummary().isBlank()) {
                    msg.append(" Delta: ").append(t.deltaSummary());
                }
                if (t.outputFilePath() != null && !t.outputFilePath().isBlank()) {
                    msg.append(" Read the output file to retrieve the result: ").append(t.outputFilePath());
                } else {
                    // [prompt-align CTX-08] completed 无文件分支：claude.exe 2.1.328 原文（TaskOutput 已移除）
                    msg.append(" Send it a message with SendMessage to retrieve its result.");
                }
                return "<system-reminder>\n" + msg + "\n</system-reminder>";
            }
            case "token_usage": {
                // [prompt-align CTX-06] 对齐 CC utils/messages.ts:4058-4064 normalizeAttachmentForAPI
                //   case 'token_usage'：`Token usage: ${used}/${total}; ${remaining} remaining`（:4062）
                //   wrapInSystemReminder（:3097-3100）+ isMeta:true。生产方 CC getTokenUsageAttachment
                //   （attachments.ts:3806-3821）门控 env CLAUDE_CODE_ENABLE_TOKEN_USAGE_ATTACHMENT；
                //   used=tokenCountFromLastAPIResponse / total=getEffectiveContextWindowSize /
                //   remaining=total-used。缺任一数值 → null（Java 防御；CC 恒三值齐备）。
                Integer tokUsed = a.tokenUsed();
                Integer tokTotal = a.tokenTotal();
                Integer tokRemaining = a.tokenRemaining();
                if (tokUsed == null || tokTotal == null || tokRemaining == null) {
                    return null;
                }
                return "<system-reminder>\nToken usage: " + tokUsed + "/" + tokTotal
                    + "; " + tokRemaining + " remaining\n</system-reminder>";
            }
            case "budget_usd": {
                // [prompt-align CTX-07] 对齐 CC utils/messages.ts:4066-4074 normalizeAttachmentForAPI
                //   case 'budget_usd'：`USD budget: $${used}/$${total}; $${remaining} remaining`（:4070）
                //   wrapInSystemReminder + isMeta:true。生产方 CC getMaxBudgetUsdAttachment
                //   （attachments.ts:3846-3858）门控 maxBudgetUsd!==undefined；used=getTotalCostUSD /
                //   total=maxBudgetUsd / remaining=maxBudgetUsd-used。Java 无 maxBudgetUsd 配置源
                //   （全仓 grep 零命中）→ producer 接线登记 N/A，本 render case 防御保留。缺值 → null。
                Integer budUsed = a.budgetUsed();
                Integer budTotal = a.budgetTotal();
                Integer budRemaining = a.budgetRemaining();
                if (budUsed == null || budTotal == null || budRemaining == null) {
                    return null;
                }
                return "<system-reminder>\nUSD budget: $" + budUsed + "/$" + budTotal
                    + "; $" + budRemaining + " remaining\n</system-reminder>";
            }
            case "output_token_usage": {
                // [ER-IMP-2026-04 P-21] 对齐 CC utils/messages.ts:4076-4089
                // normalizeAttachmentForAPI case 'output_token_usage':
                //   turnText = budget !== null ? `${formatNumber(turn)} / ${formatNumber(budget)}`
                //                             : formatNumber(turn)（:4078-4080）
                //   content = `Output tokens — turn: ${turnText} · session: ${formatNumber(session)}`
                //   wrapInSystemReminder + isMeta: true（:4083-4086）
                //   formatNumber = compact 小写 k/m/b（utils/format.ts:124-131），非千分位；
                //   与 AttachmentMessageDto.outputTokenUsage 工厂共用 formatOutputTokenNumber 单源。
                Integer outTurn = a.outputTokenTurn();
                Integer outSession = a.outputTokenSession();
                Integer outBudget = a.outputTokenBudget();
                if (outTurn == null || outSession == null) {
                    return null;
                }
                String turnText = outBudget != null
                    ? AttachmentMessageDto.formatOutputTokenNumber(outTurn) + " / "
                        + AttachmentMessageDto.formatOutputTokenNumber(outBudget)
                    : AttachmentMessageDto.formatOutputTokenNumber(outTurn);
                return "<system-reminder>\nOutput tokens \u2014 turn: " + turnText
                    + " \u00b7 session: " + AttachmentMessageDto.formatOutputTokenNumber(outSession)
                    + "\n</system-reminder>";
            }
            case "verify_plan_reminder": {
                // [prompt-align GLB-07] 对齐 CC utils/messages.ts:4240-4251 case 'verify_plan_reminder'：
                //   toolName = CLAUDE_CODE_VERIFY_PLAN==='true' ? 'VerifyPlanExecution' : ''（:4243-4246，
                //   外部构建恒 ''；Java env 读 sysprop+env 双通道，对齐 readPlanModeV2Env 前例）→
                //   content = `You have completed implementing the plan. Please call the "${toolName}" tool
                //   directly (NOT the ${AGENT_TOOL_NAME} tool or an agent) to verify that all plan items were
                //   completed correctly.`（:4247，AGENT_TOOL_NAME='Agent' 常量化）。wrapInSystemReminder + isMeta。
                //   恒渲染（无 payload 守卫）。门控归 producer 侧（plan 域未来接线）：Java 无
                //   verify_plan_reminder producer（生产零命中）→ 防御纯渲染；全局 settings 列门控
                //   resolver.verifyPlanReminderEnabled()（PromptAlignSettingsResolver:194，G0-03
                //   settings 全局 11 列 verify_plan_reminder_enabled，非会话列）接线点属
                //   producer 注入，render 不读。
                String vpToolName = "true".equals(readVerifyPlanEnv())
                    ? ToolNameConstants.VERIFY_PLAN_EXECUTION_TOOL_NAME : "";
                String vpContent = "You have completed implementing the plan. Please call the \""
                    + vpToolName + "\" tool directly (NOT the " + AgentToolConstants.AGENT_TOOL_NAME
                    + " tool or an agent) to verify that all plan items were completed correctly.";
                if (log.isDebugEnabled()) {
                    log.debug("[GLB-07] verify_plan_reminder 渲染: toolName='{}' 注入 LLM (CC messages.ts:4240-4251)",
                        vpToolName);
                }
                return "<system-reminder>\n" + vpContent + "\n</system-reminder>";
            }
            // ─── [prompt-align GLB-10] CTX-S1..S9 九渲染分支 · 对齐 CC messages.ts 各 case ───
            //   全部 wrapInSystemReminder 形状（<system-reminder>\n{content}\n</system-reminder>,
            //   messages.ts:3097-3100）；九分支 Java 均无 producer（Web N/A）→ 防御纯渲染
            //   （对齐批次G directory/diagnostics 范式），producer 接线登记各域未来。
            case "date_change": {
                // [对齐 CC 2.1.322 · mLt offset 299045186] changed 分支逐字：
                //   `The date has changed. Today's date is now ${e.date}. No need to announce the new date
                //    \u2014 the user's own clock shows it.`
                // ⛔ 旧文案（2.1.88）是 `DO NOT mention this to the user explicitly because they are
                //   already aware.`，且外层包 <system-reminder>。2.1.322 的 date 附件是**裸内容**
                //   （只有 session_context 那类才包 system-reminder）⇒ 本 case 不再包裹。
                String dc = a.dateChange();
                return (dc == null || dc.isBlank()) ? null
                    : "The date has changed. Today's date is now " + dc + ". "
                        + "No need to announce the new date \u2014 the user's own clock shows it.";
            }
            case "ultrathink_effort": {
                // CC messages.ts:4168-4172 case 'ultrathink_effort'：content = `The user has requested
                //   reasoning effort level: ${attachment.level}. Apply this to the current turn.`
                String ul = a.ultrathinkLevel();
                return (ul == null || ul.isBlank()) ? null
                    : "<system-reminder>\nThe user has requested reasoning effort level: " + ul
                        + ". Apply this to the current turn.\n</system-reminder>";
            }
            case "critical_system_reminder": {
                // CC messages.ts:3872-3875 case 'critical_system_reminder'：content = attachment.content
                //   （wrapMessagesInSystemReminder + isMeta）。复用 a.content()（空 → null 守卫）。
                return (content == null || content.isBlank()) ? null
                    : "<system-reminder>\n" + content + "\n</system-reminder>";
            }
            case "mcp_resource": {
                // CC messages.ts:3877-3952 case 'mcp_resource'：空 contents → `<mcp-resource server=".."
                //   uri="..">(No content)</mcp-resource>`；text 块 → 'Full contents of resource:' +
                //   itemText + 'Do NOT read this resource again...'；blob → '[Binary content: {mimeType}]'
                //   （Java 无 mimeType 承载 → producer 侧常量 application/octet-stream，已知差异）。
                //   Java McpResourceRef.contents 单 String 承载，render 走 text 块形状（无 producer，
                //   防御纯渲染，blob 占位由 producer 决定）。
                AttachmentMessageDto.McpResourceRef mcp = a.mcpResource();
                if (mcp == null || mcp.server() == null || mcp.uri() == null) {
                    return null;
                }
                String mcpContents = mcp.contents();
                if (mcpContents == null || mcpContents.isBlank()) {
                    return "<system-reminder>\n<mcp-resource server=\"" + mcp.server() + "\" uri=\""
                        + mcp.uri() + "\">(No content)</mcp-resource>\n</system-reminder>";
                }
                return "<system-reminder>\nFull contents of resource:\n" + mcpContents
                    + "\nDo NOT read this resource again unless you think it may have changed, since you already have the full contents.\n</system-reminder>";
            }
            case "agent_mention": {
                // CC messages.ts:3947-3952 case 'agent_mention'：content = `The user has expressed a
                //   desire to invoke the agent "${attachment.agentType}". Please invoke the agent
                //   appropriately, passing in the required context to it. `（句尾含空格，逐字对齐）。
                String agt = a.agentType();
                return (agt == null || agt.isBlank()) ? null
                    : "<system-reminder>\nThe user has expressed a desire to invoke the agent \"" + agt
                        + "\". Please invoke the agent appropriately, passing in the required context to it. \n</system-reminder>";
            }
            case "compaction_reminder":
                // CC messages.ts:4139-4146 case 'compaction_reminder'：静态长文本（无 payload），
                //   em dash U+2014 逐字对齐。恒渲染。
                return "<system-reminder>\nAuto-compact is enabled. When the context window is nearly full, older messages will be automatically summarized so you can continue working seamlessly. There is no need to stop or rush — you have unlimited context through automatic compaction.\n</system-reminder>";
            case "selected_lines_in_ide": {
                // CC messages.ts:3613-3621 case 'selected_lines_in_ide'：content >2000 截断 +
                //   '\n... (truncated)'（ASCII 三点）；content = `The user selected the lines ${lineStart}
                //   to ${lineEnd} from ${filename}:\n${content}\n\nThis may or may not be related to the
                //   current task.`
                AttachmentMessageDto.LineSelectionRef sel = a.lineSelection();
                if (sel == null || sel.filename() == null || sel.lineStart() == null || sel.lineEnd() == null) {
                    return null;
                }
                String selContent = sel.content() != null ? sel.content() : "";
                if (selContent.length() > 2000) {
                    selContent = selContent.substring(0, 2000) + "\n... (truncated)";
                }
                return "<system-reminder>\nThe user selected the lines " + sel.lineStart() + " to "
                    + sel.lineEnd() + " from " + sel.filename() + ":\n" + selContent
                    + "\n\nThis may or may not be related to the current task.\n</system-reminder>";
            }
            case "opened_file_in_ide": {
                // CC messages.ts:3622-3627 case 'opened_file_in_ide'：content = `The user opened the file
                //   ${filename} in the IDE. This may or may not be related to the current task.`（复用
                //   LineSelectionRef.filename）
                AttachmentMessageDto.LineSelectionRef sel = a.lineSelection();
                if (sel == null || sel.filename() == null) {
                    return null;
                }
                return "<system-reminder>\nThe user opened the file " + sel.filename()
                    + " in the IDE. This may or may not be related to the current task.\n</system-reminder>";
            }
            case "edited_text_file": {
                // CC messages.ts:3538-3543 case 'edited_text_file'：content = `Note: ${filename} was
                //   modified, either by the user or by a linter. This change was intentional, so make sure
                //   to take it into account as you proceed (ie. don't revert it unless the user asks you
                //   to). Don't tell the user this, since they are already aware. Here are the relevant
                //   changes (shown with line numbers):\n${snippet}`（复用 LineSelectionRef.filename/snippet）
                AttachmentMessageDto.LineSelectionRef sel = a.lineSelection();
                if (sel == null || sel.filename() == null || sel.snippet() == null) {
                    return null;
                }
                return "<system-reminder>\nNote: " + sel.filename()
                    + " was modified, either by the user or by a linter. This change was intentional, so make sure to take it into account as you proceed (ie. don't revert it unless the user asks you to). Don't tell the user this, since they are already aware. Here are the relevant changes (shown with line numbers):\n"
                    + sel.snippet() + "\n</system-reminder>";
            }
            // ─── [prompt-align GLB-06] companion_intro 修复对齐 · CC messages.ts:4232-4239 +
            //     buddy/prompt.ts:7-14 companionIntroText 全文（em dash U+2014 + 撇号逐字对齐）───
            case "companion_intro": {
                // CC buddy/prompt.ts:7-14 companionIntroText 全文；name/species null → 防御不注入。
                //   Java companion producer 未接线（Web 前端 companion 场景未来）→ 防御纯渲染 +
                //   登记 producer 待前端对接.md。
                AttachmentMessageDto.CompanionRef comp = a.companion();
                if (comp == null || comp.name() == null || comp.species() == null) {
                    return null;
                }
                String compName = comp.name();
                return "<system-reminder>\n# Companion\n\nA small " + comp.species() + " named " + compName
                    + " sits beside the user's input box and occasionally comments in a speech bubble. You're not " + compName
                    + " — it's a separate watcher.\n\nWhen the user addresses " + compName
                    + " directly (by name), its bubble will answer. Your job in that moment is to stay out of the way: respond in ONE line or less, or just answer any part of the message meant for you. Don't explain that you're not " + compName
                    + " — they know. Don't narrate what " + compName
                    + " might say — the bubble handles that.\n</system-reminder>";
            }
            default:
                // hook_cancelled / hook_error_during_execution / hook_non_blocking_error /
                // hook_system_message / hook_permission_decision / async_hook_response /
                // todo_reminder / task_reminder / max_turns_reached / dynamic_skill → 不渲染 (CC :4255-4260 返回 [])
                return null;
        }
    }

    /**
     * [prompt-align GLB-09] 文件大小人类可读格式化 · 对齐 CC utils/format.ts:9-23
     * {@code formatFileSize}：{@code kb = size/1024}；kb<1 → '{n} bytes'；kb<1024 →
     * '{kb.toFixed(1).replace(/\.0$/,'')}KB'；mb<1024 → MB；否则 GB。
     * JS toFixed(1) 四舍五入 + replace 去尾 '.0' → Java {@code String.format("%.1f")}
     * （HALF_UP）+ 去尾 '.0' 等价。
     *
     * @param sizeInBytes 文件字节数（≥0）
     * @return 人类可读大小（如 '2.0KB'→'2KB'、'900 bytes'、'1.5MB'、'3GB'）
     */
    private static String formatFileSize(long sizeInBytes) {
        double kb = sizeInBytes / 1024.0;
        if (kb < 1) {
            return sizeInBytes + " bytes";
        }
        if (kb < 1024) {
            return trimTrailingZero(String.format(java.util.Locale.ROOT, "%.1f", kb)) + "KB";
        }
        double mb = kb / 1024;
        if (mb < 1024) {
            return trimTrailingZero(String.format(java.util.Locale.ROOT, "%.1f", mb)) + "MB";
        }
        double gb = mb / 1024;
        return trimTrailingZero(String.format(java.util.Locale.ROOT, "%.1f", gb)) + "GB";
    }

    /** 去尾 '.0' · 对齐 CC {@code .replace(/\.0$/, '')}（仅末尾一处，非全局）。 */
    private static String trimTrailingZero(String s) {
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /**
     * [prompt-align GLB-02] LSP 诊断摘要格式化 · 对齐 CC
     * services/diagnosticTracking.ts:352-380 {@code DiagnosticTrackingService.formatDiagnosticsSummary}：
     * <pre>
     *   per file:   {filename}:\n{diagnostics}            filename = uri.split('/').pop() || uri
     *   per diag:   '  {severitySymbol} [Line {l+1}:{c+1}] {message}{ [code]}{(source)}' join '\n'
     *   files:      join '\n\n'
     *   >4000(MAX_DIAGNOSTICS_SUMMARY_CHARS) → slice(0, 4000-13) + '…[truncated]'（U+2026）
     * </pre>
     *
     * @param files 诊断文件列表（uri + diagnostics[]）
     * @return 格式化摘要（空列表 → 空串，调用方已守卫）
     */
    private static String formatDiagnosticsSummary(
            java.util.List<AttachmentMessageDto.DiagnosticsFileRef> files) {
        final int maxChars = 4000; // CC MAX_DIAGNOSTICS_SUMMARY_CHARS=4000 (diagnosticTracking.ts:12)
        final String truncationMarker = "…[truncated]"; // CC '…[truncated]' (diagnosticTracking.ts:353)
        String result = files.stream()
            .map(f -> {
                String uri = f.uri() != null ? f.uri() : "";
                // CC uri.split('/').pop() || uri（无 '/' 分段时回退 uri 全串）
                String filename = uri.contains("/") ? uri.substring(uri.lastIndexOf('/') + 1) : uri;
                StringBuilder diagLines = new StringBuilder();
                if (f.diagnostics() != null) {
                    for (AttachmentMessageDto.DiagnosticItemRef d : f.diagnostics()) {
                        if (diagLines.length() > 0) {
                            diagLines.append('\n');
                        }
                        diagLines.append("  ").append(getSeveritySymbol(d.severity()))
                            .append(" [Line ").append(d.line() + 1)
                            .append(":").append(d.character() + 1).append("] ")
                            .append(d.message() != null ? d.message() : "")
                            .append(d.code() != null && !d.code().isBlank() ? " [" + d.code() + "]" : "")
                            .append(d.source() != null && !d.source().isBlank() ? " (" + d.source() + ")" : "");
                    }
                }
                return filename + ":\n" + diagLines;
            })
            .collect(java.util.stream.Collectors.joining("\n\n"));
        if (result.length() > maxChars) {
            return result.substring(0, maxChars - truncationMarker.length()) + truncationMarker;
        }
        return result;
    }

    /**
     * [prompt-align GLB-02] 诊断严重级别符号映射 · 对齐 CC
     * services/diagnosticTracking.ts:385-393 {@code getSeveritySymbol}（npm figures 包常量，
     * Java 喂 LLM 用 Unicode 原值）：Error→✖ / Warning→⚠ / Info→ℹ / Hint→★ / 其他→·。
     *
     * @param severity CC original: d.severity
     * @return figures 符号
     */
    private static String getSeveritySymbol(String severity) {
        if ("Error".equals(severity)) {
            return "✖";   // figures.cross ✖
        }
        if ("Warning".equals(severity)) {
            return "⚠";   // figures.warning ⚠
        }
        if ("Info".equals(severity)) {
            return "ℹ";   // figures.info ℹ
        }
        if ("Hint".equals(severity)) {
            return "★";   // figures.star ★
        }
        return "·";       // figures.bullet ·
    }

    /** isMeta=true 的 user-role 系统消息 · 对齐 CC createUserMessage({content, isMeta:true}). */
    private static ChatMessageDto metaUserMessage(String content) {
        return new ChatMessageDto(
            UUID.randomUUID().toString(), null, Role.user, "system",
            content, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of(), null, true);
    }

    /**
     * userContext 前置 meta user 消息 · 对齐 CC {@code prependUserContext}
     * （CC original: utils/api.ts:449-474）。
     *
     * <p>把 user 通道上下文（claudeMd? / currentDate）渲染为 {@code <system-reminder>} 包裹的
     * isMeta user message 置于消息队首（CLAUDE.md 顶部上下文即由此通道注入）。空 map → 原样返回。
     *
     * @param messages    当前 LLM 调用消息（memory/todo/hook attachment 已注入后）
     * @param userContext user 通道上下文 map（CC getUserContext 产物：claudeMd? + currentDate）
     * @return 前置后的消息列表（空 context → 原列表）
     */
    public static java.util.List<ChatMessageDto> prependUserContext(
            java.util.List<ChatMessageDto> messages,
            java.util.Map<String, String> userContext) {
        if (userContext == null || userContext.isEmpty()) {
            return messages;
        }
        StringBuilder content = new StringBuilder("<system-reminder>\n"
            + "As you answer the user's questions, you can use the following context:\n");
        int idx = 0;
        for (java.util.Map.Entry<String, String> e : userContext.entrySet()) {
            if (idx++ > 0) {
                content.append('\n');
            }
            content.append("# ").append(e.getKey()).append('\n').append(e.getValue());
        }
        content.append("\n\n      IMPORTANT: this context may or may not be relevant to your tasks. "
            + "You should not respond to this context unless it is highly relevant to your task.\n</system-reminder>\n");
        java.util.List<ChatMessageDto> result = new java.util.ArrayList<>(messages);
        result.add(0, metaUserMessage(content.toString()));
        return result;
    }

    /**
     * [步骤 5 · 跨午夜] date_change <b>尾部</b>投递 · 对齐 CC {@code getDateChangeAttachments}
     * （Open-ClaudeCode/src/utils/attachments.ts:1406-1443）及其注册点
     * {@code maybe('date_change', () => Promise.resolve(getDateChangeAttachments(messages)))}（:830，
     * 位于 {@code allThreadAttachments} 段 :815-941 —— 即<b>每轮迭代、所有线程</b>都评估）。
     *
     * <h2>CC 真源逐行（本方法的判据）</h2>
     * <pre>
     * const currentDate = getLocalISODate()                                   // :1419
     * const lastDate = getLastEmittedDate()                                   // :1420
     * if (lastDate === null) { setLastEmittedDate(currentDate); return [] }    // :1422-1426 首轮只记录
     * if (currentDate === lastDate) return []                                 // :1428-1430 同日无动作
     * setLastEmittedDate(currentDate)                                         // :1432
     * return [{ type: 'date_change', newDate: currentDate }]                  // :1443
     * </pre>
     *
     * <h2>⛔ 为什么不回写头部（本方法存在的全部理由）</h2>
     * CC 源码注释（:1403-1418）逐字：date_change 附件<b>追加在会话尾部</b>，模型由此得知新日期，
     * <b>而不改动被缓存的前缀</b>；{@code messages[0]}（来自
     * {@code getUserContext → prependUserContext}）<b>故意保留旧日期</b> —— 清那层缓存会重新生成
     * 前缀，把整条会话在下一轮变成 cache_creation（该注释给出的量级：通宵会话每次跨午夜约
     * <b>920K 有效 token</b>）。⇒ 本方法<b>只追加尾部真实消息</b>，⛔ 绝不触碰 {@code messages[0]}，
     * 也⛔ 不调用任何清集合入口（{@code SessionPromptCacheRegistry.clearPromptCaches}）。
     *
     * <h2>本仓映射（三处差异，均为显式登记而非静默简化）</h2>
     * <ol>
     *   <li><b>状态承载</b>：CC {@code STATE.lastEmittedDate}（bootstrap/state.ts:205/:401，
     *       读 :1658 写 :1662）是<b>进程级</b>；本仓一 JVM 多会话 ⇒ 按 sessionId 分区承载在
     *       {@code SessionPromptCacheStore.lastEmittedDate()}（该类「承载物③」，同一映射原则见该类
     *       javadoc 的语义映射段）。</li>
     *   <li><b>投递形态</b>：CC 把附件 yield 进消息流（query.ts:1580-1588
     *       {@code yield attachment; toolResults.push(attachment)}）⇒ 它成为<b>会话里的一条真实消息</b>
     *       并随转录持久化（下一次请求仍在，位置固定）。本仓同走真实消息通道
     *       （{@code state.appendMessage}，与 skill_listing 的
     *       {@code injectSkillListingForRun} 同一先例）—— ⛔ <b>不用</b>「每轮重渲染的瞬时注入」
     *       （如 {@code maybeInjectHookAttachments} 那种 attachments 队尾重放）：那种形态下该消息在
     *       请求中的位置会随转录增长而漂移，等于把「尾部追加」做成「尾部改写」，与 CC 的 append-only
     *       语义相反，也会让本方法每轮重复注入同一提醒。</li>
     *   <li><b>线程范围</b>：CC 放在 {@code allThreadAttachments} ⇒ <b>子代理也评估</b>
     *       （不加 {@code isMainThread} 守卫）；本仓同 —— 且因 {@code lastEmittedDate} 按会话分区，
     *       子代理与主线程<b>共享同一槽位</b>，与 CC 进程级共享一致（一日只播报一次，
     *       不因进入子代理而重复播报）。</li>
     * </ol>
     *
     * <p><b>无会话标识的守卫</b>：会话标识为空时<b>只记录不追加</b> —— 本仓 meta 消息的落库通道
     * 需要 sessionId（{@code messages.session_id NOT NULL}），而 CC 侧 simple（{@code --bare}）
     * 模式同样禁用附件（constants/common.ts:21-23 注释：宁可日期陈旧，也不整会话缓存失效）。
     * 两者语义等价：无持久化通道时保留陈旧日期。
     *
     * @param state AgentState（{@code promptCacheStore()} 提供会话级 lastEmittedDate 槽；
     *              {@code appendMessage} 提供尾部投递通道）
     */
    public static void maybeEmitDateChange(AgentState state) {
        // CC {@code Ci(e,n,{querySource,...})}：querySource 只用于 auxiliary 分类；
        // 无来源（null）时 CC {@code ns(undefined)} 返回 undefined ⇒ 非 auxiliary ⇒ 走「有变化即发」。
        maybeEmitDateChange(state, null);
    }

    /**
     * 日期附件投递（带 querySource 分类）· 对齐 CC 2.1.322 {@code Ci}
     * （exe offset 308664520 定义 / offset 308666094 日期段）。
     *
     * <h2>CC 真源逐字</h2>
     * <pre>
     * function Ci(e,n,{querySource:r,resumeActive:s,stamp:y,announcementWalk:h}){
     *   if(s||n.bare)return[];                 // resumeActive / bare 直接不发
     *   let S=ns(r)==="auxiliary";
     *   ...
     *   let Y=uPs(), oe=Fki(e);                // 今天 / 历史最后一条 date 的 date 字段
     *   if(S? oe===undefined : oe!==Y)         // auxiliary 只看「从未发过」；其余看「有变化」
     *     E.push(on({type:"date",date:Y,
     *       ...oe!==undefined&&{changed:!0},
     *       ...Ml()&&{assumedUtc:!0}},y));
     * }
     * </pre>
     *
     * <h2>本仓映射</h2>
     * <ul>
     *   <li>{@code changed} 用 subtype 编码：{@code !changed → "date"} / {@code changed → "date_change"}
     *       （CC 用 boolean 字段；本仓复用既有 subtype 通道，语义一一对应）。</li>
     *   <li>判据读<b>本 agent 自己的消息历史</b>（CC {@code Fki(e)} 的 {@code e}），不是会话级槽位 ——
     *       子代理历史从 initialMessages 起 ⇒ 天然「从未发过」⇒ 首轮就发。</li>
     *   <li>{@code resumeActive} / {@code bare}：CC 直接不产附件。本仓 {@link AgentState}
     *       无等价位，故不实现（结构性 N/A）。</li>
     * </ul>
     *
     * @param state       AgentState（消息历史 + appendMessage 通道）
     * @param querySource 本次 query 来源（null ⇒ 按非 auxiliary 处理，同 CC {@code ns(undefined)}）
     */
    public static void maybeEmitDateChange(AgentState state,
                                           com.nexusai.application.agent.QuerySource querySource) {
        if (state == null) {
            return;
        }
        // [对齐 CC 2.1.322 · Ci 开头] {@code if(s||n.bare)return[]} —— 共享父级 prompt 缓存的
        //   fork/compaction 系循环**一律不发**：
        //   · {@code n.bare}：CC {@code options.bareFork}（只有 resume_cache_warm 置 true）
        //   · {@code s}（resumeActive）：CC compact 路径显式传 {@code resumeActive:y}
        //     （exe offset 308671854 {@code Ci(P,w,{querySource:s,resumeActive:y,...})}）
        //   本仓等价位 = 这些 querySource（它们都复用父上下文/前缀缓存，多一条尾部消息会
        //   让 send 边界与父不一致）⇒ 直接不产附件。
        //   ⛔ 少了这道门，fork/compact 契约测试会各多一条 date 消息（实测 6 红）。
        if (isBareOrResumeForkSource(querySource)) {
            if (log.isDebugEnabled()) {
                log.debug("[date] 跳过：querySource={} 属 fork/compaction 系（CC Ci 的 bare/resumeActive 门）",
                    querySource);
            }
            return;
        }
        com.nexusai.application.agent.prompt.SessionPromptCacheStore store = state.promptCacheStore();
        String currentDate = com.nexusai.application.agent.prompt.SessionPromptCacheStore.localIsoDate();
        String lastDate = lastEmittedDateFromHistory(state.rawMessages());
        boolean auxiliary = isAuxiliaryQuerySource(querySource);
        // CC: S ? oe===undefined : oe!==Y
        boolean shouldEmit = auxiliary
            ? lastDate == null
            : !currentDate.equals(lastDate);
        if (!shouldEmit) {
            return;
        }
        // CC: ...(oe!==undefined && {changed:!0}) —— 历史有过日期才算「变更」，否则是首次告知
        boolean changed = lastDate != null;
        boolean assumedUtc = isAssumedUtcEnabled() && isAssumedUtc();
        store.setLastEmittedDate(currentDate);

        String sessionId = state.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("[date] 命中投递但无会话标识 ⇒ 只记录不投递（meta 消息落库需 sessionId）"
                    + " date={} changed={} · CC simple(--bare) 模式禁用附件同语义", currentDate, changed);
            }
            return;
        }
        ChatMessageDto msg = dateAttachmentMessage(sessionId, currentDate, changed, assumedUtc);
        if (msg == null) {
            return;
        }
        state.appendMessage(msg);
        log.info("[date] 尾部投递日期附件（独立消息 · 无免责声明包裹）: sessionId={} date={}"
            + " changed={} assumedUtc={} querySource={} · 对齐 CC 2.1.322 Ci offset 308666094",
            sessionId, currentDate, changed, assumedUtc, querySource);
    }

    // ════════════════════════════════════════════════════════════════════════
    // coordinator_context 动态附件 · 对齐 exe 2.1.328（producer @336413600 的 Ra()，
    // 渲染 @330697225；schema content/changed @325127619）
    // ════════════════════════════════════════════════════════════════════════

    /** 首次 worker 工具清单消息的 subtype。 */
    public static final String COORDINATOR_CONTEXT_SUBTYPE = "coordinator_context";
    /** 清单变化 / 模式结束的 subtype（changed=true 的一对）。 */
    public static final String COORDINATOR_CONTEXT_CHANGE_SUBTYPE = "coordinator_context_change";
    /** 模式结束的 subtype。 */
    public static final String COORDINATOR_CONTEXT_END_SUBTYPE = "coordinator_context_end";

    /** exe 渲染文案（@330697225）。 */
    private static final String COORDINATOR_CONTEXT_CHANGED_PREFIX =
        "The worker tools have changed; this replaces the earlier list.\n\n";
    private static final String COORDINATOR_CONTEXT_ENDED_TEXT =
        "Coordinator mode has ended; the earlier list of worker tools no longer applies.";

    /**
     * coordinator_context 附件投递 · 对齐 exe 2.1.328 {@code Ra()} 的 coordinator 段：
     * <pre>
     * let z = jy(e);                     // 历史最后一条 coordinator_context.content
     * let K = o.workerTools;             // 本轮 workerToolsContext
     * let X = qa();                      // isCoordinatorMode
     * if(X &amp;&amp; K!==void 0 &amp;&amp; (k ? z===void 0 : z!==K))
     *    push({type:"coordinator_context", content:K, ...(z!==void 0 &amp;&amp; {changed:!0})});
     * </pre>
     *
     * <p>本仓落点与 date 附件同款：<b>尾部真实消息</b>（{@code state.appendMessage}，subtype 区分
     * 首次 / 变化 / 结束），历史判据读本 agent 自己的消息数组。
     *
     * <p>只对<b>主线程</b>注入（{@code USER / REPL_MAIN_THREAD / SDK}）：协调者提示本身只作用于
     * 主线程，worker 收到协调者的工具清单会误导。
     *
     * @param state              AgentState（消息历史 + appendMessage 通道）
     * @param querySource        本次 query 来源
     * @param coordinatorActive  本轮 coordinator 门（会话列 / env 产物）
     * @param workerToolsContent 本轮 {@code workerToolsContext}（gate 真时非 null）
     */
    public static void maybeEmitCoordinatorContext(AgentState state,
            com.nexusai.application.agent.QuerySource querySource,
            boolean coordinatorActive, String workerToolsContent) {
        if (state == null) {
            return;
        }
        if (querySource != com.nexusai.application.agent.QuerySource.USER
                && querySource != com.nexusai.application.agent.QuerySource.REPL_MAIN_THREAD
                && querySource != com.nexusai.application.agent.QuerySource.SDK) {
            return;
        }
        String last = lastCoordinatorContextFromHistory(state.rawMessages());
        if (coordinatorActive) {
            if (workerToolsContent == null || workerToolsContent.isBlank()) {
                return;
            }
            boolean auxiliary = isAuxiliaryQuerySource(querySource);
            boolean shouldEmit = auxiliary ? last == null : !workerToolsContent.equals(last);
            if (!shouldEmit) {
                return;
            }
            boolean changed = last != null;
            String rendered = changed
                ? COORDINATOR_CONTEXT_CHANGED_PREFIX + workerToolsContent
                : workerToolsContent;
            emitCoordinatorContext(state,
                changed ? COORDINATOR_CONTEXT_CHANGE_SUBTYPE : COORDINATOR_CONTEXT_SUBTYPE,
                rendered, changed, querySource);
        } else if (last != null) {
            emitCoordinatorContext(state, COORDINATOR_CONTEXT_END_SUBTYPE,
                COORDINATOR_CONTEXT_ENDED_TEXT, true, querySource);
        }
    }

    private static void emitCoordinatorContext(AgentState state, String subtype,
            String rendered, boolean changed, com.nexusai.application.agent.QuerySource querySource) {
        String sessionId = state.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("[coordinator-context] 命中投递但无会话标识 ⇒ 只记录不投递 subtype={}", subtype);
            }
            return;
        }
        ChatMessageDto msg = attachmentMetaMessage(sessionId, rendered, subtype);
        if (msg == null) {
            return;
        }
        state.appendMessage(msg);
        log.info("[coordinator-context] 尾部投递 subtype={} changed={} querySource={}"
                + " · 对齐 exe 2.1.328 Ra() coordinator 段",
            subtype, changed, querySource);
    }

    /**
     * 尾部 meta 附件消息构造（isMeta=true user 消息，subtype 编码形态）。
     *
     * <p>coordinator_context / unattended_mode 共用：两者都只是「一次性告知模型一条状态变更」，
     * 走同一条 {@code state.appendMessage} 通道（落库 + STOMP），不占 system prompt（保前缀缓存）。
     */
    public static ChatMessageDto attachmentMetaMessage(String sessionId, String content, String subtype) {
        if (content == null || content.isBlank()) {
            return null;
        }
        return new ChatMessageDto(
            UUID.randomUUID().toString(), sessionId, Role.user, "attachment",
            content, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of(), null, true)
            .withSubtype(subtype);
    }

    /**
     * 历史里最后一条「有效」coordinator_context 内容（已剥掉 changed 前缀）。
     *
     * <p>遇到 {@code coordinator_context_end} 返回 null —— 模式结束后历史清单作废，
     * 再次进入时按「首次」处理。
     */
    static String lastCoordinatorContextFromHistory(java.util.List<ChatMessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m == null) {
                continue;
            }
            String sub = m.subtype();
            if (COORDINATOR_CONTEXT_END_SUBTYPE.equals(sub)) {
                return null;
            }
            if (COORDINATOR_CONTEXT_SUBTYPE.equals(sub)
                    || COORDINATOR_CONTEXT_CHANGE_SUBTYPE.equals(sub)) {
                String content = m.content();
                if (content == null) {
                    continue;
                }
                return content.startsWith(COORDINATOR_CONTEXT_CHANGED_PREFIX)
                    ? content.substring(COORDINATOR_CONTEXT_CHANGED_PREFIX.length())
                    : content;
            }
        }
        return null;
    }

    // ════════════════════════════════════════════════════════════════════════
    // unattended_mode 动态附件 · 无人值守开关的尾部提示
    //
    // 为什么需要它：无人值守会话把 AskUserQuestion 从工具池里摘掉了（ImUnattendedConfig），
    // 同时 SendUserMessage 被打开（SessionModeService.setUnattended ⇒ brief=on）。模型只知道
    // 「哪些工具在」，不知道「用户不在电脑前」——于是会把结论只留在正文里（用户看不到
    // 会话窗口），或反复尝试向用户提问。这里补一条状态提示。
    //
    // 为什么是尾部 meta 消息而不是 system prompt：system prompt 参与前缀缓存，
    // 按会话状态改写它会让缓存按会话/按开关分裂；尾部消息只在状态切换时投递一次。
    // ════════════════════════════════════════════════════════════════════════

    /** 无人值守「已开启」提示的 subtype。 */
    public static final String UNATTENDED_MODE_SUBTYPE = "unattended_mode";
    /** 无人值守「已结束」提示的 subtype。 */
    public static final String UNATTENDED_MODE_END_SUBTYPE = "unattended_mode_end";

    /** 开启文案（模型侧英文，与 coordinator_context 同一风格）。 */
    static final String UNATTENDED_MODE_TEXT =
        "The user has enabled unattended mode and is not at the computer. Communicate with the "
            + "user through the SendUserMessage tool, and send a short message with it before you "
            + "end your final reply.";

    /** 结束文案：避免用户回来后模型仍按「无人值守」行事（历史里的开启提示不会自己消失）。 */
    static final String UNATTENDED_MODE_ENDED_TEXT =
        "Unattended mode has ended; the user is back at the computer and reads your reply in the session.";

    /**
     * 无人值守开关的尾部提示 · 开/关各投递一次。
     *
     * <p>判据读两处：会话状态（{@code sessions.unattended_mode}，与工具池同一读源）与
     * 本 agent 自己历史里的上一条 unattended 提示。两者不一致才投递 —— 一致即无事可做，
     * 因此每个 tool 轮调用都是幂等的（第二次起零追加）。
     *
     * <p>只对主线程投递（{@code USER / REPL_MAIN_THREAD / SDK}）：子代理/后台 fork 不直接面向
     * 用户，提示它们用 SendUserMessage 只会误导。
     *
     * @param state       AgentState（消息历史 + appendMessage 通道）
     * @param querySource 本次 query 来源
     */
    public static void maybeEmitUnattendedModeNotice(AgentState state, QuerySource querySource) {
        if (state == null) {
            return;
        }
        if (querySource != QuerySource.USER
                && querySource != QuerySource.REPL_MAIN_THREAD
                && querySource != QuerySource.SDK) {
            return;
        }
        boolean unattended = com.nexusai.application.agent.config.ImUnattendedConfig
            .isUnattended(state.sessionId());
        boolean announced = lastUnattendedNoticeActive(state.rawMessages());
        if (unattended == announced) {
            // 状态与历史一致：已投递过开启提示，或本就未开启且未提示过 ⇒ 零追加
            return;
        }
        String sessionId = state.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String subtype = unattended ? UNATTENDED_MODE_SUBTYPE : UNATTENDED_MODE_END_SUBTYPE;
        ChatMessageDto msg = attachmentMetaMessage(sessionId,
            unattended ? UNATTENDED_MODE_TEXT : UNATTENDED_MODE_ENDED_TEXT, subtype);
        if (msg == null) {
            return;
        }
        state.appendMessage(msg);
        log.info("[unattended] 尾部投递 subtype={} session={} querySource={}",
            subtype, sessionId, querySource);
    }

    /**
     * 历史里最后一条 unattended 提示是否仍是「已开启」。
     *
     * <p>倒序扫描：先遇到 {@code unattended_mode} ⇒ true；先遇到
     * {@code unattended_mode_end} ⇒ false；都没有 ⇒ false（从未提示过）。
     *
     * @param messages 消息历史（可 null）
     * @return true = 历史里最后一条提示是「已开启」
     */
    static boolean lastUnattendedNoticeActive(java.util.List<ChatMessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m == null) {
                continue;
            }
            String sub = m.subtype();
            if (UNATTENDED_MODE_END_SUBTYPE.equals(sub)) {
                return false;
            }
            if (UNATTENDED_MODE_SUBTYPE.equals(sub)) {
                return true;
            }
        }
        return false;
    }

    // ════════════════════════════════════════════════════════════════════════
    // app_selection 动态附件 · 本轮选中应用（连接器 / MCP server）的尾部提示
    //
    // 为什么需要它：本轮工具池已按 selectedApps 收窄（只留 mcp__<server>__*），
    // 但模型只会看到「工具少了」——不知道原因是用户换了应用选择。这里在状态切换时
    // 补一条告知，并明确「以最新一条为准」，避免按旧清单行事。
    //
    // 形态与 coordinator_context / unattended_mode 同款（append-only 尾部 meta 消息，
    // ⛔ 不写 messages[0]、不进 system prompt，避免前缀缓存按选择值分裂）。
    // ════════════════════════════════════════════════════════════════════════

    /** 启动状态变化提示的 subtype（schema 门）。 */
    public static final String APP_ENABLED_CHANGE_SUBTYPE = "app_enabled_change";
    /** 本轮重点应用变化提示的 subtype（仅强调，不改 schema）。 */
    public static final String APP_EMPHASIS_CHANGE_SUBTYPE = "app_emphasis_change";

    /** 正文后缀。 */
    static final String APP_TEXT_SUFFIX = "。";
    /** 启动状态变化：引导语 / +启动 / -停止 / 当前已启动。 */
    static final String APP_ENABLED_LEAD = "应用启动状态已更新：";
    static final String APP_ENABLED_ADDED_PREFIX = "+启动 ";
    static final String APP_ENABLED_REMOVED_PREFIX = "-停止 ";
    static final String APP_CURRENT_ENABLED_PREFIX = "当前已启动：";
    /** 重点应用变化：引导语 / +新增 / -移除 / 当前重点。 */
    static final String APP_EMPHASIS_LEAD = "本轮重点应用已更新：";
    static final String APP_EMPHASIS_ADDED_PREFIX = "+新增 ";
    static final String APP_EMPHASIS_REMOVED_PREFIX = "-移除 ";
    static final String APP_CURRENT_EMPHASIS_PREFIX = "当前重点：";
    /** 空列表文案。 */
    static final String APP_NONE_TEXT = "无";

    /**
     * 启动状态变化提示（{@code app_enabled_change}，schema 门）· 变化时一条、无上限、原始工具名。
     *
     * <p>正文：{@code 应用启动状态已更新：+启动 X（工具：mcp__…）；-停止 Y；当前已启动：X、Z。}
     * 比较键 = 排序后的 enabled key 列表（工具集变化不算变化）。每 tool 轮幂等。
     *
     * @param state       AgentState
     * @param querySource 本次 query 来源（仅主线程）
     * @param enabledApps 会话当前有效启动集（raw key；{@code null} = 无来源 → 不投递）
     * @param appTools    应用 key（规范化）→ 原始 schema 工具名（{@link #mcpToolsByServer}）
     */
    public static void maybeEmitAppEnabledChange(AgentState state, QuerySource querySource,
                                                 java.util.List<String> enabledApps,
                                                 java.util.Map<String, java.util.List<String>> appTools) {
        if (state == null || !isMainThreadSource(querySource) || enabledApps == null) {
            return;
        }
        java.util.TreeSet<String> current = sortedAppKeys(enabledApps);
        java.util.TreeSet<String> previous = lastAppKeys(state.rawMessages(),
            APP_ENABLED_CHANGE_SUBTYPE, APP_CURRENT_ENABLED_PREFIX);
        if (previous == null && current.isEmpty()) {
            return; // 从未启动过任何应用 ⇒ 无事可报
        }
        if (previous != null && current.equals(previous)) {
            return; // 同状态 ⇒ 零追加
        }
        java.util.TreeSet<String> base = previous == null ? new java.util.TreeSet<>() : previous;
        String content = renderEnabledChange(current, base, appTools) + APP_TEXT_SUFFIX;
        appendAppNotice(state, querySource, APP_ENABLED_CHANGE_SUBTYPE, content, current);
    }

    /**
     * 本轮重点应用变化提示（{@code app_emphasis_change}，仅强调，⛔ 不改 schema）。
     *
     * <p>正文：{@code 本轮重点应用已更新：+新增 X、Y；-移除 Z；当前重点：X、Y。}
     * 比较键 = 排序后的 emphasis key 列表。每 tool 轮幂等。
     *
     * @param state       AgentState
     * @param querySource 本次 query 来源（仅主线程）
     * @param emphasisApps 本轮 selectedApps（{@code null}/空 = 无重点）
     */
    public static void maybeEmitAppEmphasisChange(AgentState state, QuerySource querySource,
                                                  java.util.List<String> emphasisApps) {
        if (state == null || !isMainThreadSource(querySource)) {
            return;
        }
        java.util.TreeSet<String> current = sortedAppKeys(emphasisApps);
        java.util.TreeSet<String> previous = lastAppKeys(state.rawMessages(),
            APP_EMPHASIS_CHANGE_SUBTYPE, APP_CURRENT_EMPHASIS_PREFIX);
        if (previous == null && current.isEmpty()) {
            return;
        }
        if (previous != null && current.equals(previous)) {
            return;
        }
        java.util.TreeSet<String> base = previous == null ? new java.util.TreeSet<>() : previous;
        String content = renderEmphasisChange(current, base) + APP_TEXT_SUFFIX;
        appendAppNotice(state, querySource, APP_EMPHASIS_CHANGE_SUBTYPE, content, current);
    }

    private static boolean isMainThreadSource(QuerySource qs) {
        return qs == QuerySource.USER || qs == QuerySource.REPL_MAIN_THREAD || qs == QuerySource.SDK;
    }

    private static void appendAppNotice(AgentState state, QuerySource querySource, String subtype,
                                        String content, java.util.TreeSet<String> current) {
        String sessionId = state.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        ChatMessageDto msg = attachmentMetaMessage(sessionId, content, subtype);
        if (msg == null) {
            return;
        }
        state.appendMessage(msg);
        log.info("[app-layer] 尾部投递 subtype={} apps={} session={} querySource={}",
            subtype, current, sessionId, querySource);
    }

    /**
     * 单应用片段：{@code <展示名>（工具：mcp__… / mcp__…）}（无工具 → 「工具：暂无」）。
     *
     * <p><b>不设上限</b>：全量列出原始 schema 工具名（不剥前缀）；内置应用显示展示名。
     */
    static String renderAppSegment(String app,
                                   java.util.Map<String, java.util.List<String>> appTools) {
        String normalized = com.nexusai.application.agent.mcp.McpStringUtils
            .normalizeNameForMCP(app);
        java.util.List<String> tools = appTools == null ? null : appTools.get(normalized);
        StringBuilder sb = new StringBuilder();
        sb.append(app).append("（工具：");
        if (tools == null || tools.isEmpty()) {
            sb.append("暂无");
        } else {
            for (int i = 0; i < tools.size(); i++) {
                if (i > 0) {
                    sb.append(" / ");
                }
                sb.append(tools.get(i));
            }
        }
        sb.append('）');
        return sb.toString();
    }

    /**
     * 启动状态变化正文：{@code +启动 X（工具：…）/ -停止 Y / 当前已启动：X、Z}。
     *
     * @param current  本轮启动集（排序）
     * @param previous 历史启动集（非 null；空集 = 首次）
     * @param appTools 应用 → 原始 schema 工具名
     * @return 正文（不含句号）
     */
    static String renderEnabledChange(java.util.TreeSet<String> current,
                                      java.util.TreeSet<String> previous,
                                      java.util.Map<String, java.util.List<String>> appTools) {
        java.util.TreeSet<String> added = new java.util.TreeSet<>(current);
        added.removeAll(previous);
        java.util.TreeSet<String> removed = new java.util.TreeSet<>(previous);
        removed.removeAll(current);

        StringBuilder sb = new StringBuilder(APP_ENABLED_LEAD);
        boolean any = false;
        if (!added.isEmpty()) {
            sb.append(APP_ENABLED_ADDED_PREFIX)
                .append(String.join("、", added.stream()
                    .map(app -> renderAppSegment(app, appTools))
                    .toList()));
            any = true;
        }
        if (!removed.isEmpty()) {
            if (any) {
                sb.append("；");
            }
            sb.append(APP_ENABLED_REMOVED_PREFIX)
                .append(joinLabels(removed));
            any = true;
        }
        if (any) {
            sb.append("；");
        }
        sb.append(APP_CURRENT_ENABLED_PREFIX)
            .append(current.isEmpty() ? APP_NONE_TEXT : joinLabels(current));
        return sb.toString();
    }

    /**
     * 重点应用变化正文：{@code +新增 X、Y / -移除 Z / 当前重点：X、Y}（不带工具名）。
     *
     * @param current  本轮重点（排序）
     * @param previous 历史重点（非 null；空集 = 首次）
     * @return 正文（不含句号）
     */
    static String renderEmphasisChange(java.util.TreeSet<String> current,
                                       java.util.TreeSet<String> previous) {
        java.util.TreeSet<String> added = new java.util.TreeSet<>(current);
        added.removeAll(previous);
        java.util.TreeSet<String> removed = new java.util.TreeSet<>(previous);
        removed.removeAll(current);

        StringBuilder sb = new StringBuilder(APP_EMPHASIS_LEAD);
        boolean any = false;
        if (!added.isEmpty()) {
            sb.append(APP_EMPHASIS_ADDED_PREFIX).append(joinLabels(added));
            any = true;
        }
        if (!removed.isEmpty()) {
            if (any) {
                sb.append("；");
            }
            sb.append(APP_EMPHASIS_REMOVED_PREFIX).append(joinLabels(removed));
            any = true;
        }
        if (any) {
            sb.append("；");
        }
        sb.append(APP_CURRENT_EMPHASIS_PREFIX)
            .append(current.isEmpty() ? APP_NONE_TEXT : joinLabels(current));
        return sb.toString();
    }

    /** key 列表 → {@code 、} 连接（应用层只含 MCP，key 即展示名）。 */
    private static String joinLabels(java.util.Collection<String> keys) {
        return String.join("、", keys);
    }

    /**
     * 工具池 → 应用 key（规范化 server 段）→ <b>原始 schema 工具名</b>。
     *
     * <p>判据与 allowlist 同源：{@code mcp__<server>__<tool>} 解析 server 段；工具名保持
     * 原始全名（如 {@code mcp__codegraph__explore}，协调者裁定不剥前缀）。非 MCP 形态工具
     * （Bash/Read/KB/IM）不参与。浏览器（{@code mcp__nexusai-in-chrome__*}）与 computer-use
     * （{@code mcp__computer-use__*}）同样是 mcp 形态 ⇒ 天然覆盖，无需第二套映射。
     *
     * @param tools 工具池（可 null）
     * @return 规范化 server 名 → 排序去重后的原始工具名（无 MCP 工具 → 空 map）
     */
    public static java.util.Map<String, java.util.List<String>> mcpToolsByServer(
            java.util.List<com.nexusai.application.agent.tool.Tool> tools) {
        if (tools == null || tools.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<String, java.util.TreeSet<String>> grouped = new java.util.HashMap<>();
        for (com.nexusai.application.agent.tool.Tool t : tools) {
            String name = t == null ? null : t.name();
            if (name == null) {
                continue;
            }
            com.nexusai.application.agent.mcp.McpStringUtils.McpInfo info =
                com.nexusai.application.agent.mcp.McpStringUtils.mcpInfoFromString(name);
            if (info == null) {
                continue;
            }
            grouped.computeIfAbsent(info.serverName(), k -> new java.util.TreeSet<>()).add(name);
        }
        if (grouped.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<String, java.util.List<String>> out = new java.util.HashMap<>();
        grouped.forEach((server, names) -> out.put(server, java.util.List.copyOf(names)));
        return java.util.Map.copyOf(out);
    }

    /** 去空/去重/排序后的应用 key（空串名单 → 空集）。 */
    static java.util.TreeSet<String> sortedAppKeys(java.util.List<String> selectedApps) {
        java.util.TreeSet<String> sorted = new java.util.TreeSet<>();
        if (selectedApps == null) {
            return sorted;
        }
        for (String app : selectedApps) {
            if (app == null || app.isBlank()) {
                continue;
            }
            sorted.add(app.trim());
        }
        return sorted;
    }

    /**
     * 历史里最后一条指定 subtype 通知的应用 key 集合（比较键）。
     *
     * <p>从正文的 {@code <currentPrefix><labels>。} 尾段解析（标签 → key 反解）；
     * 形态不符 ⇒ null（视为无历史，宁可再报一次）。
     *
     * @param messages      消息历史（可 null）
     * @param subtype       目标 subtype（{@code app_enabled_change} / {@code app_emphasis_change}）
     * @param currentPrefix 当前列表前缀（{@code 当前已启动：} / {@code 当前重点：}）
     * @return 应用 key 集合；没有该 subtype 的历史 ⇒ null
     */
    static java.util.TreeSet<String> lastAppKeys(java.util.List<ChatMessageDto> messages,
                                                 String subtype, String currentPrefix) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m == null || !subtype.equals(m.subtype())) {
                continue;
            }
            String content = m.content();
            if (content == null) {
                continue;
            }
            int idx = content.indexOf(currentPrefix);
            if (idx < 0) {
                return null;
            }
            String tail = content.substring(idx + currentPrefix.length());
            if (tail.endsWith(APP_TEXT_SUFFIX)) {
                tail = tail.substring(0, tail.length() - APP_TEXT_SUFFIX.length());
            }
            if (APP_NONE_TEXT.equals(tail.trim())) {
                return new java.util.TreeSet<>();
            }
            return keysFromLabels(tail.split("、"));
        }
        return null;
    }

    private static java.util.TreeSet<String> keysFromLabels(String[] labels) {
        java.util.TreeSet<String> keys = new java.util.TreeSet<>();
        for (String label : labels) {
            if (label != null && !label.isBlank()) {
                addKey(keys, label.trim());
            }
        }
        return keys;
    }

    /** 通知正文里的标签 → 应用 key（应用层只含 MCP ⇒ 恒等）。 */
    private static void addKey(java.util.TreeSet<String> keys, String label) {
        if (label != null && !label.isBlank()) {
            keys.add(label.trim());
        }
    }

    /**
     * CC {@code ns(querySource)} 的 auxiliary 分类 · 逐字对齐 exe offset 292529970：
     * <pre>
     * function ns(e){
     *   if(e===void 0)return;
     *   if(e.startsWith("repl_main_thread")||e==="sdk")return"main";
     *   if(e.startsWith("agent:")||e==="hook_agent")return"subagent";
     *   return"auxiliary";
     * }
     * </pre>
     *
     * <p><b>为什么 auxiliary 单独一档</b>：CC 对 auxiliary（compact / session_memory /
     * extract_memories / auto_dream / marble_origami / workflow）只在<b>从未发过</b>时投递一次 ——
     * 这些是短命后台查询，每次跨日重发只会污染它们的前缀。
     *
     * @param qs 本次 query 来源；null ⇒ false（CC {@code ns(undefined)} 返回 undefined ⇒
     *           {@code undefined==="auxiliary"} 为假）
     * @return true = auxiliary 档
     */
    static boolean isAuxiliaryQuerySource(com.nexusai.application.agent.QuerySource qs) {
        if (qs == null) {
            return false;
        }
        return switch (qs) {
            // main（repl_main_thread* / sdk）
            case USER, REPL_MAIN_THREAD, SDK,
                 // subagent（agent:* / hook_agent）：WORKFLOW 的 CC 值是裸 "workflow"，
                 // 不以 agent: 开头 ⇒ 归 auxiliary（见该枚举值的 javadoc 值域说明）
                 SUBAGENT, FORK, HOOK_AGENT -> false;
            // 其余一律 auxiliary
            default -> true;
        };
    }

    /**
     * 「共享父级上下文的 fork/compaction 系」判据 · 对齐 CC 2.1.322 {@code Ci} 的
     * {@code if(s||n.bare)return[]} 门（exe offset 308664520 开头）。
     *
     * <p>这些循环的共同点：<b>复用父级的 system prompt 字节 / 消息前缀</b>做 prompt cache 共享。
     * 若在其中追加一条 date 尾部消息，fork 的 send 边界就会比父线程多一条 ⇒ 破坏
     * 「fork 前缀 == 父前缀」的不变量（也是本仓 {@code ForkConvergenceCcContractTest} /
     * {@code StreamCompactSummaryForkUserContextTest} / {@code ForkQueryLoopProviderBoundaryEquivalenceTest}
     * 断言的消息条数契约）。
     *
     * @param qs querySource（null → false）
     * @return true = 不发日期附件
     */
    static boolean isBareOrResumeForkSource(com.nexusai.application.agent.QuerySource qs) {
        if (qs == null) {
            return false;
        }
        return qs == com.nexusai.application.agent.QuerySource.FORK
            || com.nexusai.application.agent.QuerySource.isBackgroundForkSource(qs);
    }

    /**
     * date_change 尾部消息构造 · 对齐 CC 附件经 {@code createAttachmentMessage}（attachments.ts:3201）
     * 成为会话消息的形态（{@code isMeta:true} 的 user 消息，渲染文案见
     * {@link #renderHookAttachmentForLlm} 的 case 'date_change' · CC messages.ts:4163-4167）。
     *
     * <p><b>author/subtype 取值理由</b>：与 {@link #skillListingMessage} 同一契约 ——
     * author={@code "attachment"} 标明它由 attachment 通道产出（转录可识别、前端按 {@code isMeta}
     * 隐藏），subtype={@code "date_change"} 与 CC {@code attachment.type} 同名。
     * ⚠ 消费侧按<b>精确子类型</b>匹配（{@code PostCompactAttachmentRestorer} 只认
     * invoked_skills / plan_mode / skill_listing 等已知值，{@code isToolUseSummaryRow} 只认
     * tool_use_summary）⇒ 本子类型不会被误当作上述任何一类处理，也不会被 {@code messagesForQuery}
     * 剔除（它必须真正进模型 —— 这正是投递的目的）。
     *
     * @param sessionId    目标会话 id（真实消息落库必需）
     * @param renderedText 已渲染文案（由 {@link #renderHookAttachmentForLlm} 产出，单一渲染实现）
     * @return isMeta=true 的 user 消息（author='attachment'，subtype='date_change'）；
     *         renderedText 空 → null（不投递）
     */
    public static ChatMessageDto dateChangeMessage(String sessionId, String renderedText) {
        if (renderedText == null || renderedText.isBlank()) {
            return null;
        }
        return new ChatMessageDto(
            UUID.randomUUID().toString(), sessionId, Role.user, "attachment",
            renderedText, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of(), null, true)
            .withSubtype("date_change");
    }

    /**
     * 日期附件消息构造 · 对齐 CC 2.1.322 {@code type:"date"} 附件形态
     * （schema exe offset 299044623：{@code u({date:o(), changed:I().optional(), assumedUtc:I().optional()})}）。
     *
     * <p><b>{@code changed} 用 subtype 编码</b>：CC 用 boolean 字段 {@code changed}；本仓复用既有
     * subtype 通道 —— {@code changed=false → "date"} / {@code changed=true → "date_change"}，
     * 语义一一对应，且与既有 {@code date_change} 消费者（前端 label、历史重放）零冲突。
     *
     * @param sessionId 目标会话 id（meta 消息落库必需）
     * @param isoDate   {@code YYYY-MM-DD}（{@code SessionPromptCacheStore.localIsoDate()} 现算）
     * @param changed   {@code 历史已有日期} ⇒ true（跨日）；首次告知 ⇒ false
     * @param assumedUtc 是否走 UTC 文案（见 {@link #isAssumedUtc()}）
     * @return isMeta=true 的 user 消息；isoDate 空 → null
     */
    public static ChatMessageDto dateAttachmentMessage(String sessionId, String isoDate,
                                                       boolean changed, boolean assumedUtc) {
        if (isoDate == null || isoDate.isBlank()) {
            return null;
        }
        return new ChatMessageDto(
            UUID.randomUUID().toString(), sessionId, Role.user, "attachment",
            dateAttachmentText(isoDate, changed, assumedUtc),
            null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of(), null, true)
            .withSubtype(changed ? "date_change" : "date");
    }

    /**
     * 首轮日期消息（{@code changed=false, assumedUtc=false}）· 便捷重载。
     *
     * @param sessionId 目标会话 id
     * @param isoDate   {@code YYYY-MM-DD}
     * @return 等价于 {@code dateAttachmentMessage(sessionId, isoDate, false, false)}
     */
    public static ChatMessageDto todayDateMessage(String sessionId, String isoDate) {
        return dateAttachmentMessage(sessionId, isoDate, false, false);
    }

    /**
     * 日期附件正文 · 逐字对齐 CC 2.1.322 {@code mLt}（exe offset 299045186）。
     *
     * <p>四分支（CC 原文逐字，含 em-dash U+2014）：
     * <ul>
     *   <li>assumedUtc + changed：{@code The UTC date is now X. The user's local date can differ. …}</li>
     *   <li>assumedUtc + !changed：{@code The UTC date is X. The user's local date can differ. …}</li>
     *   <li>!assumedUtc + changed：{@code The date has changed. Today's date is now X. No need to announce the new date — the user's own clock shows it.}</li>
     *   <li>!assumedUtc + !changed：{@code Today's date is X.}</li>
     * </ul>
     *
     * @param isoDate     {@code YYYY-MM-DD}
     * @param changed     是否「日期变更」
     * @param assumedUtc  是否 UTC 推断
     * @return 模型可见正文（<b>无</b> system-reminder 包裹 —— CC 的 date 附件是裸内容）
     */
    public static String dateAttachmentText(String isoDate, boolean changed, boolean assumedUtc) {
        if (assumedUtc) {
            return changed
                ? "The UTC date is now " + isoDate + ". The user's local date can differ. "
                    + "If a system-reminder in a user's message, other than an earlier \"Today's date is\" "
                    + "line (that was the UTC date), gives a date or time that is not marked UTC, that is the "
                    + "user's local date: treat it as today's date."
                : "The UTC date is " + isoDate + ". The user's local date can differ. "
                    + "If a system-reminder in a user's message gives a date or time that is not marked UTC, "
                    + "that is the user's local date: treat it as today's date.";
        }
        return changed
            ? "The date has changed. Today's date is now " + isoDate + ". "
                + "No need to announce the new date \u2014 the user's own clock shows it."
            : "Today's date is " + isoDate + ".";
    }

    /**
     * assumedUtc 门控 · 对齐 CC {@code Ml()}（exe offset 308658509）：
     * {@code return k("tengu_peppy_nest",!1)&&vYi()} —— GrowthBook flag 默认 <b>false</b>。
     *
     * <p>本仓无 GrowthBook；以静态开关承载，默认 false（与 CC 默认值一致 ⇒ 生产零行为变化）。
     * 测试可经 {@link #setAssumedUtcEnabledForTest(boolean)} 注入。
     */
    private static volatile boolean assumedUtcEnabled = false;

    /** 测试/诊断注入 assumedUtc 门（对齐 CC {@code tengu_peppy_nest} flag）。 */
    public static void setAssumedUtcEnabledForTest(boolean enabled) {
        assumedUtcEnabled = enabled;
    }

    private static boolean isAssumedUtcEnabled() {
        return assumedUtcEnabled;
    }

    /**
     * assumedUtc 判定 · 对齐 CC {@code vYi()}（exe offset 294054850）。
     *
     * <p>CC 原文：
     * <pre>
     * function vYi(){
     *   let e=a.peek(H());
     *   return e?.get()!==void 0 ? e.isAssumed()
     *     : en() && new Date().getTimezoneOffset()===0
     *         && (m(process.env.TZ,u) || Intl.DateTimeFormat().resolvedOptions().timeZone==="UTC")
     * }
     * </pre>
     * 其中 {@code m(e,t)} = {@code e==="UTC"||e==="Etc/UTC"}。
     *
     * <p>本仓等价：时区偏移为 0 <b>且</b>（{@code TZ} 环境变量为 UTC/Etc/UTC <b>或</b> JVM 默认
     * 时区 ID 为 UTC/Etc/UTC/GMT）。{@code a.peek(H())} 的会话级 isAssumed 状态本仓无等价位 ⇒ N/A。
     *
     * @return true = 当前环境被推断为 UTC
     */
    static boolean isAssumedUtc() {
        java.util.TimeZone tz = java.util.TimeZone.getDefault();
        if (tz.getRawOffset() != 0 || tz.getDSTSavings() != 0) {
            return false;
        }
        String envTz = System.getenv("TZ");
        if ("UTC".equals(envTz) || "Etc/UTC".equals(envTz)) {
            return true;
        }
        String id = tz.getID();
        return "UTC".equals(id) || "Etc/UTC".equals(id) || "GMT".equals(id);
    }

    /** 从 date / date_change 消息正文里取 {@code YYYY-MM-DD}。 */
    private static final java.util.regex.Pattern EMITTED_DATE_PATTERN =
        java.util.regex.Pattern.compile("(\\d{4}-\\d{2}-\\d{2})");

    /**
     * 从本 agent 的消息历史里取「最后一次已告知模型的日期」· 对齐 CC 2.1.322 {@code Fki(e)}
     * （exe offset 308666094 的判据来源）。
     *
     * <p><b>为什么按历史而不是按会话槽位</b>：CC 的判据是 {@code Fki(messages)} —— 每个 agent
     * 用<b>自己的</b>消息数组。子代理的消息从 {@code initialMessages} 起是全新的 ⇒ 天然命中
     * "历史无日期" ⇒ 首轮播报。若改读会话级槽位（{@code store.lastEmittedDate()}），子代理会因
     * 主线程当天已播报而恒判"同日" ⇒ <b>永远拿不到日期</b>。
     *
     * <p>倒序扫描，命中 {@code subtype} 为 {@code date} / {@code date_change} 的第一条即返回。
     * 正文里不是日期消息的普通用户文本不参与（只认这两个 subtype），不会误取用户提到的日期。
     *
     * @param messages 本 agent 的消息列表（null / 空 ⇒ null）
     * @return {@code YYYY-MM-DD}；历史里从未播报过 ⇒ null
     */
    static String lastEmittedDateFromHistory(java.util.List<ChatMessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m == null) {
                continue;
            }
            String sub = m.subtype();
            if (!"date".equals(sub) && !"date_change".equals(sub)) {
                continue;
            }
            String content = m.content();
            if (content == null) {
                continue;
            }
            java.util.regex.Matcher matcher = EMITTED_DATE_PATTERN.matcher(content);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }

    /**
     * <b>[步骤 7 · 投递层]</b> 变更文件<b>尾部</b>投递 · 对齐 CC
     * {@code maybe('changed_files', () => getChangedFiles(context))}（utils/attachments.ts:871）及其产物
     * 的消费链 {@code yield attachment; toolResults.push(attachment)}（query.ts:1580-1588）。
     *
     * <h2>为什么需要它（与 date_change 是同一对取舍的另一半）</h2>
     * 头部冻结（{@code userContext} / {@code systemPromptSectionCache} 跨 run 复用）之后，
     * 模型看到的 CLAUDE.md / rules 是<b>会话开始那一刻的字节</b>。CC 的做法不是「冻结了事」，而是
     * 另开一条<b>通用、无 feature 门控、每轮运行</b>的通道：上次读过的文件在磁盘上变了
     * （判据 {@code mtime > fileState.timestamp}），就在<b>会话尾部</b>告诉模型。
     * <ul>
     *   <li>CC 注册点 {@code attachments.ts:871} 位于 {@code allThreadAttachments} 段（:824-941）——
     *       <b>每轮迭代、所有线程</b>都评估，且<b>不在</b>任何 {@code feature(...)} 分支内
     *       （对照同段 :864 {@code feature('BUDDY')} 的写法即知）。⇒ 主线程与子代理都走。</li>
     *   <li>CLAUDE.md / rules 之所以能被这条通道看见，是因为 CC 在<b>会话启动</b>就把它们写进了
     *       readFileState，且<b>刻意以 {@code offset/limit = undefined}</code> 存入</b>
     *       （{@code REPL.tsx:3797-3818} + {@code attachments.ts:1737-1741} 注释自述）——
     *       本仓对应登记见 {@code ClaudemdEngine.registerMemoryFilesBaseline}。</li>
     * </ul>
     *
     * <h2>⛔ 为什么不回写头部（本方法存在的全部理由）</h2>
     * 检测到变更后<b>只追加尾部真实消息</b>（与 {@link #maybeEmitDateChange} 同一条 append-only 通道，
     * {@code state.appendMessage}），⛔ <b>绝不触碰 {@code messages[0]}</b>、⛔ 不调用任何清集合入口
     * （{@code SessionPromptCacheRegistry.clearPromptCaches}）。回写头部 = 重新生成整段前缀 ⇒
     * 缓存修复被这一下抹平（CC 在 date_change 处自述的量级：约 920K 有效 token 变 cache_creation）。
     *
     * <h2>本仓映射（差异显式登记，非静默简化）</h2>
     * <ol>
     *   <li><b>投递形态</b>：与 date_change 同选择 —— 真实消息（{@code state.appendMessage}，落库、
     *       位置固定、随转录重放还原），⛔ 不用「每轮重渲染的瞬时注入」
     *       （{@code maybeInjectHookAttachments} 那种队尾重放会让位置随转录增长漂移 = 把追加做成改写，
     *       且每轮重复注入同一提醒）。</li>
     *   <li><b>线程范围</b>：CC 放 {@code allThreadAttachments} ⇒ 子代理也评估。本仓由
     *       {@code queryLoop} 统一调用（主循环与子代理共用该函数），且子代理的 readFileState 是
     *       父缓存的 clone（{@code createSubagentContext}）⇒ 语义等价。</li>
     *   <li><b>无会话标识的守卫</b>：会话标识为空时<b>只检测不投递</b>（meta 消息落库需 sessionId），
     *       与 date_change 的同名守卫、CC simple（{@code --bare}）模式禁用附件的语义一致。</li>
     * </ol>
     *
     * <p><b>检测副作用</b>：命中 mtime 变更的文件会被写回 readFileState（新内容 + 新 mtime）⇒
     * 同一变更不会每轮重复投递（对齐 CC 的 {@code FileReadTool.call} 写回，见
     * {@code ChangedFilesDetector} 的判据链）。<b>[步骤 7 修正]</b> 本仓 readFileState 是 run 级
     * （每 run 新建）⇒ 上述写回本身活不过本 run，故本方法额外把写回后的状态固化进
     * <b>会话级基线表</b>（{@code SessionChangedFilesBaselineRegistry.syncFromRunCache}），
     * 使「同一变更只投一次」跨 run 成立；否则下一 run 的登记点又拿首次基线比对 ⇒ 每 run 重复投递。
     *
     * @param state AgentState（{@code sessionId()} 提供落库通道；{@code appendMessage} 提供尾部投递）
     * @param tuc   当前轮 ToolUseContext（提供 readFileState / permissionContext / effectiveCwd /
     *              fileReadingLimits —— CC 侧同一函数只收 {@code toolUseContext}）；null → no-op
     */
    public static void maybeEmitChangedFiles(AgentState state,
                                             com.nexusai.application.agent.tool.ToolUseContext tuc) {
        if (state == null || tuc == null) {
            return;
        }
        com.nexusai.application.agent.tool.FileStateCache readFileState = tuc.readFileState();
        if (readFileState == null || readFileState.size() == 0) {
            return;
        }
        // CC FileReadTool.ts:502-516 —— maxSizeBytes = fileReadingLimits?.maxSizeBytes ?? defaults.maxSizeBytes
        long maxFileSizeBytes = (tuc.fileReadingLimits() != null
                && tuc.fileReadingLimits().maxSizeBytes() != null)
            ? tuc.fileReadingLimits().maxSizeBytes()
            : com.nexusai.application.agent.tool.FileReadingLimits.DEFAULT_MAX_SIZE_BYTES;
        java.util.List<com.nexusai.application.agent.attachment.AttachmentMessageDto> changed =
            com.nexusai.application.agent.attachment.ChangedFilesDetector.detectChangedFiles(
                readFileState, tuc.permissionContext(),
                tuc.effectiveCwd() != null ? tuc.effectiveCwd().toString() : null,
                maxFileSizeBytes);
        // ── [步骤 7 修正] 把「投递后的新状态」固化回会话基线 ──
        //   WHY 必须紧跟检测且**先于**空列表早返回：检测器已把「新内容 + 新 mtime」写回 run 级
        //   readFileState（CC FileReadTool.ts:1032-1037 同序），而 run 级缓存在本 run 结束即销毁；
        //   不固化 ⇒ 下一 run 的登记点又拿「首次会话基线」比对 ⇒ 同一变更**每 run 重复投递**。
        //   固化后判据（mtime > 记录时间戳）对同一变更不再成立 ⇒ 只投一次（CC 靠会话级 readFileState
        //   天然获得该性质；本仓以会话级基线表等价表达，见 SessionChangedFilesBaselineRegistry）。
        //   无会话标识 / 无基线（该会话没登记过记忆文件）⇒ no-op。
        com.nexusai.application.agent.attachment.SessionChangedFilesBaselineRegistry
            .syncFromRunCache(state.sessionId(), readFileState);
        if (changed.isEmpty()) {
            // 绝大多数轮次走这里：零注入、零字节变化（前缀不受任何影响）
            if (log.isDebugEnabled()) {
                log.debug("[changed_files] 本轮无变更文件投递（readFileState 共 {} 条）· CC attachments.ts:871",
                    readFileState.size());
            }
            return;
        }
        String sessionId = state.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            log.info("[changed_files] 检测到 {} 个文件变更但无会话标识 ⇒ 无落库通道，不追加"
                + "（对齐 CC simple 模式禁用附件）· CC attachments.ts:871", changed.size());
            return;
        }
        int emitted = 0;
        for (com.nexusai.application.agent.attachment.AttachmentMessageDto att : changed) {
            String text = renderHookAttachmentForLlm(att);
            if (text == null) {
                // 防御：case 'edited_text_file' 对 filename/snippet 非空恒产文本；此处仅守不变量
                log.warn("[changed_files] 渲染为空（不应发生）⇒ 跳过该条 · CC messages.ts:3538-3543");
                continue;
            }
            state.appendMessage(changedFileMessage(sessionId, text));
            emitted++;
        }
        if (emitted > 0) {
            log.info("[changed_files] 变更文件尾部投递 {} 条 edited_text_file 消息"
                + "（头部字节不变，⛔ 绝不回写 messages[0]）: sessionId={} · CC attachments.ts:871 + query.ts:1580-1588",
                emitted, sessionId);
        }
    }

    /**
     * 变更文件尾部消息构造 · 对齐 CC 附件经 {@code createAttachmentMessage}（attachments.ts:3201）
     * 成为会话消息的形态（{@code isMeta:true} 的 user 消息，渲染文案见
     * {@link #renderHookAttachmentForLlm} 的 case 'edited_text_file' · CC messages.ts:3538-3543）。
     *
     * <p><b>author/subtype 取值理由</b>：与 {@link #dateChangeMessage} / {@link #skillListingMessage}
     * 同一契约 —— author={@code "attachment"} 标明由 attachment 通道产出（前端按 {@code isMeta} 隐藏），
     * subtype 与 CC {@code attachment.type} 同名（{@code edited_text_file}）。
     * ⚠ 消费侧按<b>精确子类型</b>匹配已知值（{@code PostCompactAttachmentRestorer} 只认
     * invoked_skills / plan_mode / skill_listing / deferred_tools_delta 等；{@code isToolUseSummaryRow}
     * 只认 tool_use_summary）⇒ 本子类型不会被误当作上述任何一类处理，也不会被 {@code messagesForQuery}
     * 剔除（它必须真正进模型 —— 这正是投递的目的）。
     *
     * @param sessionId    目标会话 id（真实消息落库必需）
     * @param renderedText 已渲染文案（由 {@link #renderHookAttachmentForLlm} 产出，单一渲染实现）
     * @return isMeta=true 的 user 消息（author='attachment'，subtype='edited_text_file'）；
     *         renderedText 空 → null（不投递）
     */
    public static ChatMessageDto changedFileMessage(String sessionId, String renderedText) {
        if (renderedText == null || renderedText.isBlank()) {
            return null;
        }
        return new ChatMessageDto(
            UUID.randomUUID().toString(), sessionId, Role.user, "attachment",
            renderedText, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of(), null, true)
            .withSubtype("edited_text_file");
    }

    /**
     * <b>[A1 · 每轮 mcp_instructions_delta 尾部投递]</b> · 对齐 CC 2.1.88 形态
     * {@code getAttachments} 的 {@code maybe('mcp_instructions_delta', ...)}（Open-ClaudeCode/src/
     * utils/attachments.ts:854-863，位于 {@code allThreadAttachments} 段 :824-941）。
     *
     * <h2>为什么是这个形态（形态对齐 2.1.88；门对齐 2.1.278）</h2>
     * 形态 = 挂在<b>每轮 attachments 流水线</b>上（2.1.88）：delta 经
     * {@code yield attachment; toolResults.push(attachment)}（query.ts:1580-1588）成为<b>会话尾部
     * 的一条真实消息</b>（append-only ⇒ 头部字节不动、变更即时可见）。本方法即该形态的 Java 等价：
     * {@code state.appendMessage(...)} 尾部追加，⛔ 绝不触碰 {@code messages[0]}、⛔ 不调任何清集合入口。
     * <p><b>门：本方法无门</b>（对齐 2.1.278，其发行产物已删除 isMcpInstructionsDeltaEnabled）；
     * 2.1.88 那层 feature/env 门不再存在。对照：2.1.278 的 {@code prefix_delta} 通道实测为<b>死通道</b>
     * （偏移 8041674 {@code dPr(){return "off"}} ⇒ 下游恒 return ⇒ 永不执行），本仓⛔ 不照抄该通道。
     *
     * <h2>内容来源（单一构造，⛔ 无第二套）</h2>
     * 复用既有 producer {@code PostCompactAttachmentRestorer.mcpInstructionsDeltaAttachment}
     * （attachments.ts:1559-1585 + mcpInstructionsDelta.ts:55-130）—— 与「压缩后重宣布」路径
     * （{@code appendPostCompactDeltaAttachments}）用的是<b>同一个</b>构造。追加的消息形态 = producer 的
     * 原样 JSON payload（role=user / author='attachment' / isMeta=true / subtype='mcp_instructions_delta'）。
     *
     * <p><b>✅ 落库事实（2026-09-21 用户裁定 ③ 后改写；此前本注释两次写反，本轮按代码改准）</b>：
     * 该消息<b>落库</b>。{@code state.appendMessage} 只负责「内存追加 + 触 appendListener」，真正写 DB 的是
     * {@code ChatService.persistAppendedMessage}，其 role=user 分支现有出口：图片回写 / mid-turn 排队
     * （{@code injectedQueuedById}）/ {@code author=hook & subtype=hook_additional_context} /
     * {@code subtype=skill_listing} / <b>[C1 ③ 新增] {@code author=attachment && isMeta}</b>。
     * 本形状（role=user / author='attachment' / isMeta=true / subtype='mcp_instructions_delta'）
     * 命中最后一个出口 ⇒ 经 {@code MessageService.appendMessage(dto, ts)} 落 DB 一行
     * （author/subtype/isMeta 全保留、seq 雪花自动取号、不 bump messageCount）。
     * 两支兄弟（{@code date_change} / {@code edited_text_file}，同段同通道，见
     * {@link #maybeEmitDateChange} / {@link #maybeEmitChangedFiles}）<b>同款落库</b>。
     * 依据：CC 2.1.278 发行产物（bin/claude.exe，{@code isLoggableMessage} 等价函数）的可记录性判据
     * 已翻转为<b>黑名单（默认放）</b>且拒绝集为空集 ⇒ 规则 = 「不排除任何附件类型」。
     * 测试：{@code ChatServiceAttachmentTailPersistTest}（正对照 hook/skill_listing 仍恰好一次、
     * 三支尾投各恰好一次）。
     *
     * <p><b>⚠️ 落库 content 是 producer 的 JSON payload，不是渲染文案</b>：DB 里存
     * {@code {type, addedNames, addedBlocks, removedNames}}（那是跨轮 diff 的扫描源），人可读文案在
     * <b>发送边界</b>由 {@link #maybeRenderDeltaAttachmentsForApi} 现场渲染（对齐 CC「附件结构化持久化 +
     * 发送时 normalizeAttachmentForAPI 渲染」）。该渲染每轮对 {@code messagesForLlm} 生效，
     * 包括从 DB 重建的历史行 ⇒ resume 重放给模型的是文案而非 JSON。
     *
     * <p><b>⇒ 对 producer 的 diff 扫描源（{@code scanAnnouncedDeltaNames}）意味着什么</b>：
     * 扫描源是 {@code state.rawMessages()}。落库后它<b>跨 run 也有效</b> —— 每个 run 从 DB 重建的历史里
     * 带着此前投递的 delta 行（content 仍是可解析 JSON），producer 据此得到非空的「已公告集合」
     * ⇒ 「内容未变 ⇒ 一条都不追加」在跨 run 同样成立（对齐 CC「attachment 进 transcript」）。
     * 落库前该性质只在 run 内成立（跨 run 每用户轮重公告一次）。
     *
     * <p>LLM 面看到的是<b>渲染后的人可读文案</b>（经 {@link #maybeRenderDeltaAttachmentsForApi}
     * 在发送边界复用既有渲染 case，CC messages.ts:4216-4231）—— 对齐 CC「结构化附件持久化 +
     * 发送时 normalizeAttachmentForAPI 渲染」，而不是把 JSON 直接甩给模型。
     *
     * <h2>门控（⛔ 无门 · 无条件每轮 · 对齐 2.1.278）</h2>
     * 本方法<b>不再有任何 off 开关</b>：2.1.88 的 producer 门
     * {@code isMcpInstructionsDeltaEnabled()}（mcpInstructionsDelta.ts:37-44）已在 2.1.278
     * 发行产物里被整体删除（{@code CLAUDE_CODE_MCP_INSTR_DELTA} / {@code tengu_basalt_3kr} 各 0
     * 命中，挂点与 producer 体内外均无 gate）。⇒ <b>「内容有变就必须投递」由本方法无条件保证</b>，
     * 「MCP 中途连接/断开不即时可见」的分歧随该门的删除而关闭（前提：会话冻结的 system 段
     * 仍在 C4=A2 保持冻结，指令变更只经本尾部通道曝光）。
     *
     * @param state AgentState（{@code rawMessages()} = producer 的 diff 扫描源；
     *              {@code appendMessage} = 尾部投递通道；{@code sessionId()} = 消息标识载体）
     * @param tuc   挂点传入的 ToolUseContext（CC 侧同一函数只收 toolUseContext；null → no-op）。
     *              ⚠️ 生产挂点传的是 LlmAgentLoop 的 <b>run 级 base TUC</b>
     *              （{@code params.toolUseContext()}，与 {@link #maybeEmitChangedFiles} 同参），
     *              而 {@code deferred_tools_delta} 兄弟用的是 per-turn TUC ⇒ base TUC 的
     *              {@code effectiveProviderType()} 恒 null（全仓唯一盖章点 =
     *              {@code toolExecContext} :1523）⇒ producer 内 clientSide chrome 子块的门
     *              （{@code toolReferenceUsable(null, model)} 恒 false）经本挂点<b>结构不可达</b>。
     *              已登记（待解 D），本批未改（改需在挂点重建 per-turn TUC，牵动 state 盖章）。
     * @param model 主循环模型名（producer 的 clientSide chrome 门：ToolSearch 乐观可用 + 模型支持）
     */
    public static void maybeEmitMcpInstructionsDelta(AgentState state,
            com.nexusai.application.agent.tool.ToolUseContext tuc, String model) {
        if (state == null || tuc == null) {
            return;
        }
        // [去门 · 2026-09-21] 原此处有 producer 门 isMcpInstructionsDeltaEnabled 的短路
        //   （默认 false ⇒ 零字节）。该门已按 2.1.278 整体删除 ⇒ 本挂点**无条件每轮**评估。
        if (log.isDebugEnabled()) {
            int connected = tuc.mcpClients() == null ? 0 : tuc.mcpClients().size();
            int raw = state.rawMessages() == null ? 0 : state.rawMessages().size();
            log.debug("[mcp_instructions_delta] 每轮无条件评估（无门）：已连接 server={} 条"
                + " · diff 扫描源 rawMessages={} 条 · CC attachments.ts:854-863", connected, raw);
        }
        ChatMessageDto dtd = com.nexusai.application.agent.compact.PostCompactAttachmentRestorer
                .mcpInstructionsDeltaAttachment(tuc, model, state.rawMessages());
        if (dtd == null) {
            // 无增量 = 已公告名称集合已覆盖当前连接集合（内容未变），**或**「既无连接、又从未公告过
            //   任何东西」（announced 空 + connected 空 → producer 统一的 added/removed 均空收口）。
            //   ⚠️ 连接非空但都无 instructions 且 announced 非空**不在**此列：那条路径 connectedNames
            //   非空 ⇒ 不产生 removedNames（CC 同语义）。
            // ⇒ 一条都不追加（要求 (a)/(c)：内容未变 / 首轮无需投递）
            if (log.isDebugEnabled()) {
                log.debug("[mcp_instructions_delta] producer 无增量（已公告集合已覆盖当前连接）⇒ 零追加"
                    + " · CC mcpInstructionsDelta.ts:95-110");
            }
            return;
        }
        String sessionId = state.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            log.info("[mcp_instructions_delta] 检测到增量但无会话标识 ⇒ 无落库通道，不追加"
                + "（对齐 CC simple 模式禁用附件的语义）");
            return;
        }
        // sessionId / isMeta 由本通道补正（[C1 ③ · 2026-09-21] 该消息**现已落库** ⇒ 两者都是当前生效的
        //   落库前置条件，见方法 javadoc 的「落库事实」段）：
        //   · sessionId：producer 的 envelope 走 attachments.ts:3201 形态（sessionId=null），而
        //     messages.session_id NOT NULL ⇒ 落库时不补即 insert 失败。
        //   · isMeta：producer 的 envelope 建的是 isMeta=false，而前端**只按 isMeta** 隐藏元消息
        //     （候选侧过滤现落 MessageService.listPivotCandidates 三判据一处；2026-10-08 dialog-ops-pivot 批）
        //     ⇒ 不拨正就会多出一条
        //     「用户消息」（内容还是给模型看的 system-reminder）。CC 侧该消息由
        //     normalizeAttachmentForAPI 以 {@code createUserMessage({isMeta:true})} 产出（messages.ts:4228-4230）。
        //   · 当前有效性：user 分支不推 STOMP ⇒ 该消息对 UI 不新增可见项（isMeta=true 前端隐藏，
        //     GET /messages 可见）；isMeta **不影响 provider 序列化**（R32C1 实证），故模型面照常看到
        //     （这正是投递目的）。
        state.appendMessage(dtd.withSessionId(sessionId).withIsMeta(true));
        log.info("[mcp_instructions_delta] 尾部追加 delta 消息（头部字节不变，⛔ 绝不回写 messages[0]）:"
            + " sessionId={} payloadLen={} · CC attachments.ts:854-863 + query.ts:1580-1588",
            sessionId, dtd.content() == null ? 0 : dtd.content().length());
    }

    /**
     * <b>[A1 · 发送边界渲染]</b> 把持久化的 {@code mcp_instructions_delta} JSON payload 渲染成
     * 人可读文案，<b>复用</b> {@link #renderHookAttachmentForLlm} 的 case
     * {@code 'mcp_instructions_delta'}（CC messages.ts:4216-4231）—— 单一渲染实现，⛔ 不另写模板。
     *
     * <p><b>WHY 必须有这一步</b>：CC 的附件是「<b>结构化持久化 + 发送时渲染</b>」——transcript 里存
     * {@code {type:'mcp_instructions_delta', addedBlocks, removedNames}}（mcpInstructionsDelta.ts:10-16，
     * 经 {@code createAttachmentMessage} 成为 AttachmentMessage），文案只在
     * {@code normalizeAttachmentForAPI}（= 出站边界）才生成。本仓的载体是
     * {@code ChatMessageDto.content}（单字段），其内容是 producer 的 JSON（既是<b>跨轮 diff 的扫描源</b>，
     * 也是<b>落 DB 的原文</b> —— [C1 ③ · 2026-09-21] 该消息现已落库，见
     * {@link #maybeEmitMcpInstructionsDelta} 的「落库事实」段）⇒ 若不做本步，模型看到的就是原始 JSON
     * （resume 从 DB 重建的历史行同理）。
     *
     * <p><b>为什么放在发送边界</b>：与 {@code wrapQueuedMessagesForApi} 同一处 ——
     * 那里的注释已把该点定义为「唯一发送边界 · 对齐 CC normalizeMessagesForAPI（messages.ts:2269-2291）」。
     *
     * <p><b>纯函数 / 幂等</b>：仅当 subtype 命中<b>且 content 仍是可解析的 delta JSON</b> 时替换
     * （{@code withContent}，id/role/isMeta/subtype 全透传）；同一 payload 每轮渲染出同一字节
     * ⇒ 前缀稳定性不受影响。已是渲染文案（非 JSON）→ 解析失败 → 原样返回。
     * 无命中 / 列表空 → <b>返回原引用</b>（零行为变化）。
     *
     * @param messagesForLlm 发送面消息列表（{@code wrapQueuedMessagesForApi} 之后）
     * @return 需要替换时的新列表；否则原引用
     */
    public static java.util.List<ChatMessageDto> maybeRenderDeltaAttachmentsForApi(
            java.util.List<ChatMessageDto> messagesForLlm) {
        if (messagesForLlm == null || messagesForLlm.isEmpty()) {
            return messagesForLlm;
        }
        java.util.List<ChatMessageDto> out = null;
        for (int i = 0; i < messagesForLlm.size(); i++) {
            ChatMessageDto m = messagesForLlm.get(i);
            if (m == null || m.content() == null
                    || !com.nexusai.application.agent.compact.PostCompactAttachmentRestorer
                        .DELTA_TYPE_MCP_INSTRUCTIONS.equals(m.subtype())) {
                continue;
            }
            com.nexusai.application.agent.attachment.AttachmentMessageDto att =
                com.nexusai.application.agent.compact.PostCompactAttachmentRestorer
                    .mcpInstructionsDeltaToAttachment(m.content());
            if (att == null) {
                // 已渲染 / 非 JSON（幂等分支）或两段均空（无可渲染内容）
                continue;
            }
            String text = renderHookAttachmentForLlm(att);
            if (text == null) {
                continue;
            }
            if (out == null) {
                // 惰性复制：只有真的命中才复制（否则返回原引用，零行为变化）
                out = new java.util.ArrayList<>(messagesForLlm);
            }
            out.set(i, m.withContent(text));
        }
        if (out != null && log.isDebugEnabled()) {
            log.debug("[mcp_instructions_delta] 发送边界渲染 {} 条 delta JSON → 人可读文案"
                + "（CC messages.ts:4216-4231，附件结构化持久化 + 发送时渲染）", out.size());
        }
        return out != null ? out : messagesForLlm;
    }

    /**
     * [E-1a] 「本 query 产出消息」切片 · 对齐 CC 的 {@code agentMessages} 语义
     * （Open-ClaudeCode/src/tools/AgentTool/agentToolUtils.ts:320 {@code countToolUses(agentMessages)} /
     * :355 {@code getLastAssistantMessage(agentMessages)} —— CC 的 agentMessages 是 query 循环
     * <b>产出</b>消息数组，不含 initialMessages/fork 前缀）。
     *
     * <p><b>WHY 需要它</b>：Java 的 {@code LoopResult.finalState.rawMessages()} =
     * <b>初始消息 + 产出消息</b>；而 fork 的 {@code ForkedAgentResult.messages()} 只有产出消息。
     * E-1b fork 走主循环后，要拿到与 {@code ForkedAgentResult.messages()} 同语义的列表，必须
     * 按「初始消息数」切片 —— 这是 {@code lastAssistantMessage} 取错消息的根因场景
     * （初始/父上下文以 assistant 结尾时，不切片会取到<b>父</b>的末尾 assistant）。
     *
     * <p>既有等价物 = {@code SubagentExecutor.countToolUses(messages, startInclusive)} 的起始下标
     * 约定（package-private，fork 侧不可达）—— 本方法是该切片语义的<b>单一可复用实现</b>。
     *
     * @param all         全量消息（{@code finalState.rawMessages()} / {@code state.rawMessages()}）
     * @param initialCount 初始消息数（{@code state.rawMessages().size()} 在循环启动前的快照）
     * @return 产出消息子列表（initialCount ≥ size → 空列表；元素共享，不深拷贝）
     */
    public static java.util.List<ChatMessageDto> producedMessages(
            java.util.List<ChatMessageDto> all, int initialCount) {
        if (all == null || initialCount >= all.size()) {
            return java.util.List.of();
        }
        return java.util.List.copyOf(all.subList(Math.max(initialCount, 0), all.size()));
    }

    /**
     * [skill-listing-cc-align 2026-09-10] skill_listing 注入消息构造 · 对齐 CC 渲染契约。
     *
     * <p><b>CC 真源（复核后）</b>：
     * <ul>
     *   <li>skill_listing 是 <b>attachment</b>，由 {@code processTextPrompt} 以
     *       {@code messages: [userMessage, ...attachmentMessages]} 返回（processTextPrompt.ts:97）
     *       —— 即位于<b>首条用户消息之后</b>，<b>非头部</b>。</li>
     *   <li>渲染分支 {@code case 'skill_listing'} 仅做 wrapMessagesInSystemReminder +
     *       {@code createUserMessage({content: `The following skills are available for use with the
     *       Skill tool:\n\n${attachment.content}`, isMeta:true})}（messages.ts:4160-4170），
     *       <b>无任何 add(0)/unshift/置首操作</b>。</li>
     * </ul>
     *
     * <p><b>纠偏记录</b>：nexusai 旧实现与旧注释声称「对齐 CC messages.ts:3728-3738 一次生成放头部」——
     * 经复核，CC {@code messages.ts:3728-3738} 是 plan-mode 的 pair-planning 指令文本，<b>与
     * skill_listing 无关</b>，该论证不成立，旧「恒定头部注入」机制系误引产物。现回归：本消息由
     * {@code LlmAgentLoop.doRun} 在<b>当前用户消息 append 之后</b> 经 {@code state.appendMessage}
     * 尾随注入并落库，位置与顺序随重放还原。
     *
     * @param sessionId   目标会话 id（真实消息落库必需；CC 无此字段，Java 持久化载体要求非 null）
     * @param listingText 预算内技能清单文本（{@code SkillCatalog.formatListing(...)} 产物，CC
     *                    original: attachment.content = formatCommandsWithinBudget(newSkills, ...)）
     * @return isMeta=true 的 user 消息（author='attachment'，subtype='skill_listing'）；
     *         listingText 空 / null → null（不注入）
     */
    public static ChatMessageDto skillListingMessage(String sessionId, String listingText) {
        if (listingText == null || listingText.isBlank()) {
            return null;
        }
        String body = "<system-reminder>\nThe following skills are available for use with the Skill tool:\n\n"
            + listingText + "\n</system-reminder>";
        // author='attachment' + subtype='skill_listing'：与 CC attachment 契约同名，
        //   使 PostCompactAttachmentRestorer.restoreSkillStateFromMessages 的转录扫描可识别
        //   （invoked_skills 同 author）。isMeta=true → 前端隐藏元消息（CC createUserMessage({isMeta:true})）。
        return new ChatMessageDto(
            UUID.randomUUID().toString(), sessionId, Role.user, "attachment",
            body, null, java.util.List.of(), null, null, null,
            "刚刚", java.time.OffsetDateTime.now(), null, null,
            null, java.util.List.of(), java.util.List.of(), null, true)
            .withSubtype("skill_listing");
    }

    /**
     * 提取 hookSpecificOutput.additionalContext · 对齐 CC messages.ts:4030
     * {@code 'additionalContext' in response.hookSpecificOutput}.
     *
     * <p>15 子类型中 8 个含 additionalContext 字段 (CC coreSchemas.ts:806-862).
     */
    private static String additionalContextOf(HookJSONOutput.SyncHookOutput sync) {
        if (sync == null || sync.hookSpecificOutput() == null) {
            return null;
        }
        HookSpecificOutput hso = sync.hookSpecificOutput();
        return switch (hso) {
            case HookSpecificOutput.PreToolUse pre -> pre.additionalContext();
            case HookSpecificOutput.UserPromptSubmit up -> up.additionalContext();
            case HookSpecificOutput.SessionStart ss -> ss.additionalContext();
            case HookSpecificOutput.Setup setup -> setup.additionalContext();
            case HookSpecificOutput.SubagentStart sa -> sa.additionalContext();
            case HookSpecificOutput.PostToolUse post -> post.additionalContext();
            case HookSpecificOutput.PostToolUseFailure pf -> pf.additionalContext();
            case HookSpecificOutput.Notification n -> n.additionalContext();
            default -> null;
        };
    }
}
