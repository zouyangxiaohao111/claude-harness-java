package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.QuerySource;
import com.nexusai.application.agent.memory.AutoMemPaths;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.InputSanitizer;
import com.nexusai.application.agent.permission.ToolInputValidator;
import com.nexusai.application.agent.permission.ToolPermissionGate;
import com.nexusai.application.agent.permission.classifier.YoloClassifier;
import com.nexusai.application.agent.permission.classifier.YoloClassifierResult;
import com.nexusai.application.agent.permission.classifier.YoloPromptBuilder;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookBlockingError;
import com.nexusai.application.agent.permission.hook.HookEvent;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookMatcher;
import com.nexusai.infra.util.PluginOnlyPolicy;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.subagent.AgentDefinition;
import com.nexusai.application.agent.subagent.AgentMessage;
import com.nexusai.application.agent.subagent.AgentSummaryHandle;
import com.nexusai.application.agent.subagent.AgentSummaryService;
import com.nexusai.application.agent.subagent.SummarySummarizer;
import com.nexusai.application.agent.subagent.SummarySummarizerImpl;
import com.nexusai.application.agent.coordinator.CoordinatorMode;
import com.nexusai.application.agent.tasks.AgentProgressTracker;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.worktree.WorktreeCreateResult;
import com.nexusai.application.agent.worktree.WorktreePaths;
import com.nexusai.application.agent.permission.PermissionDeniedHookExecutor;
import com.nexusai.application.agent.permission.RetryMessageFactory;
import com.nexusai.application.agent.telemetry.Telemetry;
import com.nexusai.application.agent.subagent.ForkSubagent;
import com.nexusai.application.agent.subagent.ForkSubagentMessages;
import com.nexusai.application.agent.subagent.ForkWorktreePaths;
import com.nexusai.application.agent.subagent.createSubagentContext.AgentOptions;
import com.nexusai.application.agent.worktree.WorktreeService;
import com.nexusai.application.agent.subagent.AgentMcpServers;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.BuiltInAgents;
import com.nexusai.application.agent.subagent.FrontmatterHooks;
import com.nexusai.application.agent.subagent.MessageFilters;
import com.nexusai.application.agent.subagent.SkillPreloader;
import com.nexusai.application.agent.subagent.createSubagentContext;
import com.nexusai.application.agent.mcp.McpTransportFactory;
import com.nexusai.application.agent.mcp.McpElicitationStateMachine;
import com.nexusai.application.agent.skill.SkillContentLoader;
import com.nexusai.model.command.Command;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.StreamingToolExecutor;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.compact.ContextUsageCalculator;
import com.nexusai.application.agent.tool.AgentToolUtils;
import com.nexusai.application.agent.tool.ContentReplacementState;
import com.nexusai.application.agent.tool.AgentUsage;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.tool.ToolResult;
import com.nexusai.application.agent.tool.ToolResultBlockParam;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProvider.ChatRequestOptions.ThinkingConfig;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.ToolCallDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 子 Agent 执行器 · 对齐 CC runAgent.ts:248-860 22 步流程
 *
 * <p>架构变更（s06 fix）：不再复用 LlmAgentLoop.run() 作为子 Agent 主循环。
 * SubagentExecutor 拥有自己的内联查询循环（inline query loop），完全对齐 CC 的
 * runAgent → query 调用链，实现消息隔离、工具隔离、权限隔离、transcript 持久化。
 *
 * <h2>CC 22 步逐项对齐</h2>
 * <ol>
 *   <li>agentId —— createAgentId() / override</li>
 *   <li>transcriptSubdir —— setAgentTranscriptSubdir</li>
 *   <li>contextMessages + initialMessages 装配</li>
 *   <li>readFileState 克隆</li>
 *   <li>userContext + systemContext 解析</li>
 *   <li>toolPermissionContext 覆盖（agentPermissionMode / shouldAvoidPermissionPrompts / allowedTools）</li>
 *   <li>useExactTools 决策</li>
 *   <li>resolveAgentTools —— 按 Agent definition 过滤工具</li>
 *   <li>additionalWorkingDirectories</li>
 *   <li>agentSystemPrompt —— override / getAgentSystemPrompt</li>
 *   <li>agentAbortController</li>
 *   <li>executeSubagentStartHooks → 收集 additionalContexts</li>
 *   <li>推 additionalContexts 到 initialMessages</li>
 *   <li>registerFrontmatterHooks</li>
 *   <li>SkillPreloader.preload → 推入 initialMessages</li>
 *   <li>AgentMcpServers.initialize</li>
 *   <li>allTools uniqBy name（合并 resolvedTools + agentMcpTools）</li>
 *   <li>agentOptions 构造</li>
 *   <li>createSubagentContext.create</li>
 *   <li>recordSidechainTranscript + writeAgentMetadata</li>
 *   <li>query 主循环（内联，不委托 LlmAgentLoop.run）</li>
 *   <li>finally: clearAgentTranscriptSubdir + mcpCleanup + clearSessionHooks</li>
 * </ol>
 *
 * <h2>关键设计决策</h2>
 * <ul>
 *   <li><b>不委托 LlmAgentLoop.run()</b>：子 Agent 需要完全隔离的 messages[] / tools /
 *       permissionContext，LlmAgentLoop.run() 会创建共享的 AgentState 导致上下文泄露</li>
 *   <li><b>内联查询循环</b>：直接在 SubagentExecutor 内实现与 LlmAgentLoop.loop() 语义相同
 *       但上下文隔离的循环（独立的 messages list、独立的工具注册表）</li>
 *   <li><b>构造器兼容</b>：保持与 SubagentTool.java 的兼容性，接收 LlmAgentLoop 参数但不用
 *       作子 Agent 主循环（仅用于辅助操作如 tool 执行委托）</li>
 * </ul>
 *
 * @see com.nexusai.application.agent.tool.impl.SubagentTool
 * @see com.nexusai.application.agent.LlmAgentLoop
 */
public class SubagentExecutor {

    private static final Logger log = LoggerFactory.getLogger(SubagentExecutor.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 单次预加载技能数上限 · 对齐 CC exe runAgent 内 {@code var Hu=500, Ms=32}
     * （chunk 起点 + 相对偏移 110170，v2.1.322 实测）。
     *
     * <p>CC 真源：
     * <pre>
     *   $o = L(e.skills ?? []), Ks = $o.slice(0, Ms);
     *   if ($o.length > Ms) t(`[Agent: ${e.agentType}] Warning: the skills list has
     *     ${$o.length} different names; only the first ${Ms} are preloaded`, {level:"warn"});
     * </pre>
     * ⇒ 只预加载前 32 个并告警。本仓旧实现无上限：声明 100 个就预加载 100 份技能正文，
     * token 成本随声明数线性上涨（且 agent 作者通常不会意识到这一点）。
     */
    private static final int MAX_PRELOADED_SKILLS = 32;

    /**
     * [IMP-SUB-25 D-3] handoff 复核提示词 · CC original:
     * "Sub-agent has finished and is handing back control to the main agent. Review the sub-agent's work
     * based on the block rules and let the main agent know if any file is dangerous (the main agent will see the reason)."
     * (Open-ClaudeCode/src/tools/AgentTool/agentToolUtils.ts:416-418, classifyHandoffIfNeeded 内 user text block)。
     */
    private static final String HANDOFF_REVIEW_PROMPT =
        "Sub-agent has finished and is handing back control to the main agent. Review the sub-agent's work "
            + "based on the block rules and let the main agent know if any file is dangerous "
            + "(the main agent will see the reason).";

    /**
     * [IMP-SUB-25 D-3] 分类器不可用验证提示 · CC original (agentToolUtils.ts:469)：
     * {@code "Note: The safety classifier was unavailable when reviewing this sub-agent's work.
     * Please carefully verify the sub-agent's actions and output before acting on them."}
     */
    private static final String HANDOFF_UNAVAILABLE_NOTE =
        "Note: The safety classifier was unavailable when reviewing this sub-agent's work. "
            + "Please carefully verify the sub-agent's actions and output before acting on them.";

    /**
     * 子 Agent 执行结果 · 对齐 CC AgentTool.tsx:1253-1260 sync 结构化返回
     * (status: 'completed', content[], totalToolUseCount, totalDurationMs, agentId).
     *
     * <p>s06 P1-2 修补: 父 Agent 可获取子 Agent 的 token 数、工具调用次数、耗时等结构化元数据.
     * 之前 audit 偏差: execute() 返回纯 String, 父 Agent 无法访问结构化信息.
     *
     * <p>[S4 P1 差异项 2] 补 {@code totalTokens} + {@code usage}: CC agentToolUtils.ts:237-256
     * agentToolResultSchema 含 {@code totalTokens} + {@code usage{7 子字段}}; finalizeAgentTool (:319/355)
     * 从末尾 assistant message 提取. Java 端 ChatMessageDto 仅 inputTokens/outputTokens (S4-2b 数据源
     * 缺口, 嵌套字段未解析 → usage 兜底 EMPTY).
     *
     * @param summaryText      最终结论文本 (CC content[] 文本)
     * @param totalToolUseCount 工具调用计数 (CC totalToolUseCount)
     * @param totalDurationMs   总耗时 ms (CC totalDurationMs)
     * @param agentId           子 Agent UUID
     * @param status            completed / aborted / failed (CC status)；[fix-toolcall-fault B]
     *                          failed = 错误退出且无 assistant 文本（结论=错误文本，async 走 FAILED 通道）
     * @param totalTokens       总 token 数 (CC totalTokens, agentToolUtils.ts:237/319)
     * @param usage             usage 对象 (CC usage, agentToolUtils.ts:238-256)
     */
    public record SubagentResult(
            String summaryText,
            int totalToolUseCount,
            long totalDurationMs,
            String agentId,
            String status,
            long totalTokens,
            AgentUsage usage,
            List<ChatMessageDto> finalMessages
    ) {
        public SubagentResult {
            usage = Objects.requireNonNull(usage, "SubagentResult.usage 必填（对齐 CC usage 非空）");
            finalMessages = (finalMessages == null || finalMessages.isEmpty())
                ? List.of()
                : List.copyOf(finalMessages);
        }

        /** 外部 CLI / ACP 子进程等无进程内 modelView 的调用方使用的 7 参构造（finalMessages 恒空）。 */
        public SubagentResult(String summaryText, int totalToolUseCount, long totalDurationMs,
                              String agentId, String status, long totalTokens, AgentUsage usage) {
            this(summaryText, totalToolUseCount, totalDurationMs, agentId, status, totalTokens, usage, List.of());
        }

        public static SubagentResult completed(String summary, int toolUseCount, long durationMs, String agentId) {
            return completed(summary, toolUseCount, durationMs, agentId, 0L, AgentUsage.EMPTY, List.of());
        }

        public static SubagentResult completed(String summary, int toolUseCount, long durationMs,
                                               String agentId, long totalTokens, AgentUsage usage) {
            return completed(summary, toolUseCount, durationMs, agentId, totalTokens, usage, List.of());
        }

        public static SubagentResult completed(String summary, int toolUseCount, long durationMs,
                                               String agentId, long totalTokens, AgentUsage usage,
                                               List<ChatMessageDto> finalMessages) {
            return new SubagentResult(summary, toolUseCount, durationMs, agentId,
                "completed", totalTokens,
                Objects.requireNonNull(usage, "SubagentResult.usage 必填（对齐 CC usage 非空）"),
                finalMessages);
        }

        public static SubagentResult aborted(String summary, int toolUseCount, long durationMs, String agentId) {
            return aborted(summary, toolUseCount, durationMs, agentId, 0L, AgentUsage.EMPTY, List.of());
        }

        public static SubagentResult aborted(String summary, int toolUseCount, long durationMs,
                                             String agentId, long totalTokens, AgentUsage usage) {
            return aborted(summary, toolUseCount, durationMs, agentId, totalTokens, usage, List.of());
        }

        public static SubagentResult aborted(String summary, int toolUseCount, long durationMs,
                                             String agentId, long totalTokens, AgentUsage usage,
                                             List<ChatMessageDto> finalMessages) {
            return new SubagentResult(summary, toolUseCount, durationMs, agentId,
                "aborted", totalTokens,
                Objects.requireNonNull(usage, "SubagentResult.usage 必填（对齐 CC usage 非空）"),
                finalMessages);
        }

        /**
         * [fix-toolcall-fault B] 失败终态 · status="failed"（对齐 CC async 生命周期
         * {@code failAsyncAgent} → 通知 {@code status:'failed'}，agentToolUtils.ts:671-681）。
         *
         * <p>{@code summary} 承载错误文本（CC 失败通知的 {@code error} 段同源）—— async 路由据此
         * 走 {@code AsyncAgentFinalizer.finalizeFailed} 落 FAILED（而非被掩成 COMPLETED）。
         */
        public static SubagentResult failed(String summary, int toolUseCount, long durationMs, String agentId) {
            return failed(summary, toolUseCount, durationMs, agentId, 0L, AgentUsage.EMPTY, List.of());
        }

        public static SubagentResult failed(String summary, int toolUseCount, long durationMs,
                                            String agentId, long totalTokens, AgentUsage usage) {
            return failed(summary, toolUseCount, durationMs, agentId, totalTokens, usage, List.of());
        }

        public static SubagentResult failed(String summary, int toolUseCount, long durationMs,
                                            String agentId, long totalTokens, AgentUsage usage,
                                            List<ChatMessageDto> finalMessages) {
            return new SubagentResult(summary, toolUseCount, durationMs, agentId,
                "failed", totalTokens,
                Objects.requireNonNull(usage, "SubagentResult.usage 必填（对齐 CC usage 非空）"),
                finalMessages);
        }
    }

    /**
     * fork 缓存共享参数 · 对齐 CC runAgent.ts:249-269 runAgentParams 的 fork path 专属字段
     * + resumeAgent.ts:166-195 resume 专属字段.
     *
     * <p>WHY record 封装 (决策 S3-1 方案 A): CC TS 解构扁平 21 入参 → Java 无解构,
     * record 是 idiomatic 等价 (SubagentResult / AgentRunOptions / SubagentRuntime 同类
     * record 风格, CLAUDE.md 规则 11). 8 参扁平签名可读性差且易错位.
     *
     * <p>forkContextMessages 放本 record 而非 SubagentContextOverrides (决策 S3-2):
     * CC forkedAgent.ts:67 CacheSafeParams.forkContextMessages 是 fork 专属独立类型,
     * SubagentContextOverrides (:260-304) 无此字段; 放通用 overrides 会污染非 fork 路径.
     *
     * <p>resume 专属字段 (resumedMessages / resumedWorktreePath): 对齐 CC resumeAgent.ts:166-195
     * runAgentParams — {@code promptMessages = [...resumedMessages, createUserMessage({content: prompt})]},
     * {@code forkContextMessages: undefined} (transcript 已含父上下文切片, 重供会重复 tool_use ID),
     * {@code worktreePath: resumedWorktreePath}. resume 触发判定: {@code resumedMessages != null} →
     * Step 10 直接装配 resumed 消息链 + 用户 prompt (绕过 systemContext/userContext 与 fork 前缀装配).
     *
     * <p>{@code @JsonIgnore} local-only 约束 (对齐 BudgetTracker 教训): fork 消息前缀是
     * LLM API 构造中间产物, 非 outbound DTO, 禁止序列化到外部通道.
     *
     * @param assistantMessage     CC original: assistantMessage (Open-ClaudeCode/src/tools/AgentTool/AgentTool.tsx:512
     *                             buildForkedMessages 入参) — 父 agent 最后一条 assistant message
     *                             (含 tool_use), fork 前缀克隆源; null 时 Step 10 降级纯 user 消息
     * @param forkContextMessages  CC original: forkContextMessages (Open-ClaudeCode/src/tools/AgentTool/AgentTool.tsx:630
     *                             {@code isForkPath ? toolUseContext.messages : undefined}) — 父对话历史,
     *                             Step 10 经 filterIncompleteToolCalls 剔除残缺 tool_use 后前置
     * @param forkParentSystemPrompt CC original: forkParentSystemPrompt (Open-ClaudeCode/src/tools/AgentTool/AgentTool.tsx:493-497
     *                             renderedSystemPrompt 优先 / :504 fallback recompute) — 父 rendered
     *                             system prompt 字节, Step 9 直接透传 (runAgent.ts:508-509 override.systemPrompt)
     * @param parentThinkingConfig CC original: thinkingConfig (Open-ClaudeCode/src/tools/AgentTool/runAgent.ts:682-683
     *                             {@code useExactTools ? toolUseContext.options.thinkingConfig : ...}) — 父
     *                             thinkingConfig 继承源. 决策 S3-6 B: 经 ForkPathParams 直带 (绕开
     *                             LlmAgentLoop.buildSubagentAgentOptions 硬编码 null)
     * @param resumedMessages      resume 专属: 三层过滤后的 transcript 消息链 · CC original:
     *                             resumeAgent.ts:166-171 {@code promptMessages = [...resumedMessages, ...]};
     *                             null = 非 resume 模式 (标准 fork/普通执行行为不变)
     * @param resumedWorktreePath  resume 专属: 原 worktree 路径 (stat 校验通过) · CC original:
     *                             resumeAgent.ts:82-97 {@code worktreePath: resumedWorktreePath} —
     *                             Step 18 复用原 worktree (而非新建), effectiveCwd 落到该目录
     * @param agentIdOverride      resume 专属: 原 sub-agent UUID · CC original: resumeAgent.ts:240
     *                             {@code override: {..., agentId: asAgentId(agentBackgroundTask.agentId)}}
     *                             (runAgent.ts:347 {@code override?.agentId ? override.agentId : createAgentId()})
     *                             — Step 5 createSubagentContext 优先用此键 (而非 generate 新 UUID),
     *                             使 transcript/metadata 续写原键, 二次 resume 读到 pre-resume transcript;
     *                             null = 非 resume 路径 (标准 fork/普通执行) 保持 generate 新 UUID
     * @param contentReplacementState resume 专属: 重建的 ContentReplacementState · CC original:
     *                             resumeAgent.ts:194 {@code contentReplacementState: resumedReplacementState}
     *                             (reconstructForSubagentResume toolResultStorage.ts:1001-1012) — Step 20
     *                             runSubagentQueryLoop 注入 resumed 子 agent query loop session state,
     *                             query.ts:372-389 applyToolResultBudget 消费同一实例 (per-message budget);
     *                             null = 父 live state 不可得 (web 端点) → loop 保持默认 create
     *                             (CC :1006 {@code if (!parentState) return undefined} feature off)
     */
    public record ForkPathParams(
            @JsonIgnore ForkSubagentMessages.Message assistantMessage,
            @JsonIgnore List<?> forkContextMessages,
            @JsonIgnore String forkParentSystemPrompt,
            @JsonIgnore Object parentThinkingConfig,
            @JsonIgnore List<AgentMessage> resumedMessages,
            @JsonIgnore String resumedWorktreePath,
            @JsonIgnore String agentIdOverride,
            @JsonIgnore ContentReplacementState contentReplacementState
    ) {
        public ForkPathParams {
            if (forkParentSystemPrompt == null) forkParentSystemPrompt = "";
        }

        /**
         * 兼容 4 参构造（非 resume 调用方：SubagentTool / 测试），resume 字段默认 null。
         */
        public ForkPathParams(ForkSubagentMessages.Message assistantMessage, List<?> forkContextMessages,
                              String forkParentSystemPrompt, Object parentThinkingConfig) {
            this(assistantMessage, forkContextMessages, forkParentSystemPrompt, parentThinkingConfig,
                null, null, null, null);
        }
    }

    /**
     * 子 Agent 工具注册表（无 task 工具，防止递归）
     */
    private final ToolRegistry subagentToolRegistry;

    /**
     * Hook 注册表
     */
    private final HookRegistry hookRegistry;

    /**
     * [A1 撤外层] 工具执行权限门 · 注入后透传给 fresh carrier（Phase 2 queryLoop）,
     * 子 Agent 路径 StreamingToolExecutor 5 参构造器激活 gate check.
     *
     * <p>WHY 这里用 setter (而不是 ctor 参数): 现有 SubagentExecutor 5 个 setter
     * (worktreeService / backgroundTaskRunner / mcpTransportFactory /
     * skillContentLoader) 都是 setter 注入, 保持现有风格 (CLAUDE.md 规则 11).
     */
    // ⚠️ 必须有 Spring 注入：本字段被 ACP 分支直接传给 AcpPermissionBridge（:2031）。
    //   此前只有 setter、全仓无生产调用点 ⇒ 恒 null ⇒ ACP ask 模式一律「未注入 gate 默认拒绝」
    //   （2026-12-01 真机：policy=ask 时 agy 读文件得到 user denied）。setter 保留给单测直构。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private volatile ToolPermissionGate permissionGate;

    /**
     * [A1 撤外层] 工具输入消毒器 · （Phase 2: fresh carrier @Autowired 自带）.
     * null-safe: 未注入时 StreamingToolExecutor 跳过字段剥离 (向后兼容).
     */
    private volatile InputSanitizer inputSanitizer;

    /**
     * [A1 撤外层] 工具输入验证器 · （Phase 2: fresh carrier @Autowired 自带）.
     * null-safe: 未注入时 StreamingToolExecutor 跳过 schema + validateInput 校验.
     */
    private volatile ToolInputValidator inputValidator;

    /**
     * [ALI-3] Telemetry bean · 透传 → StreamingToolExecutor.setTelemetry.
     * 子 Agent 路径 telemetry 短路修复 (主路径 buildStreamingExecutor 已注入).
     */
    private volatile Telemetry telemetry;

    /**
     * [ALI-3] transcript classifier 开关 · 透传 → setTranscriptClassifierEnabled.
     * 默认 true (对齐 LlmAgentLoop @Value 默认), 关闭时 PermissionDenied retry hook 早返.
     */
    private volatile boolean transcriptClassifierEnabled = true;

    /**
     * [A5-2] 模型/provider mapper · 求和 provider 分派（isAnthropic）原料 · 子 Agent 预算
     * totalTokens 按 effectiveModel 判 anthropic（deepseek input 已含 cache hit → 4 项和双计
     * over-count）。由装配方（SubagentTool / ToolRegistrationConfig）经 {@link #setModelMapper}/
     * {@link #setProviderMapper} 注入；null = 未接线 → 回落 anthropic 语义（既有 4 项和，无行为变化）。
     */
    private volatile ModelMapper modelMapper;
    private volatile ProviderMapper providerMapper;

    /**
     * 注入模型 mapper（A5-2 · null 注入 = 复位回落 anthropic 语义）。
     *
     * @param modelMapper 模型 mapper（可 null）
     */
    public void setModelMapper(ModelMapper modelMapper) {
        this.modelMapper = modelMapper;
    }

    /**
     * 注入提供商 mapper（A5-2 · null 注入 = 复位回落 anthropic 语义）。
     *
     * @param providerMapper 提供商 mapper（可 null）
     */
    public void setProviderMapper(ProviderMapper providerMapper) {
        this.providerMapper = providerMapper;
    }

    /**
     * [IMP-SUB-25 D-3] handoff 安全分类器 · 对齐 CC agentToolUtils.ts:389-481
     * {@code classifyHandoffIfNeeded} 内的 {@code classifyYoloAction}（yoloClassifier.ts:1012）。
     *
     * <p>子 Agent 结束、交还控制权给父 Agent 前，用 auto-mode 分类器复核子 Agent 终态
     * transcript，阻断时给父 Agent 追加安全警告（CC 三调用点 agentToolUtils.ts:608 /
     * AgentTool.tsx:963/:1238）。由装配方经 {@link #setYoloClassifier} 注入；
     * null = 未接线 → handoff 分类跳过（对齐 PermissionPipeline:394 分类器不可用跳过约定）。
     */
    private volatile YoloClassifier yoloClassifier;

    /**
     * [ALI-3] deferred context modifier 模式 · 主路径统一开启, 子 Agent 路径补齐.
     */
    private volatile boolean deferContextModifier = true;

    /**
     * 父 Agent 的 LlmAgentLoop —— 不再用于子 Agent 主循环。
     * 保留此字段仅为保持 SubagentTool 构造器兼容性。
     */
    @SuppressWarnings("unused")
    private final LlmAgentLoop parentLoop;

    /**
     * [H7-arch Phase 5-2 P3-③] AgentLoopContext 共享工厂 · runSubagentQueryLoop 经 {@code shared()}
     * 构造隔离 ctx（工具隔离走 base TUC 的 availableTools=effectiveTools，不再换 carrier toolRegistry）。
     * null = 未注入 → fail loud IllegalStateException（SubagentTool 必须 setContextFactory）。
     */
    private com.nexusai.application.agent.loop.AgentLoopContextFactory contextFactory;

    /**
     * LLM provider factory
     */
    private final LlmProviderFactory llmProviderFactory;

    /**
     * Provider config（与父 Agent 共享）
     */
    private final ProviderConfig providerConfig;

    /**
     * 备用模型名（子 Agent 默认）
     */
    private final String fallbackModelName;

    /**
     * 备用系统提示（子 Agent 使用，可被 AgentDefinition.getSystemPrompt() 覆盖）
     */
    private final String fallbackSystemPrompt;

    /**
     * [Phase A 任务 4] 用解析后的 effectiveCwd 覆盖给定 ToolUseContext 中的 effectiveCwd 字段.
     *
     * <p>WHY static: 单测可纯函数验证 (避免起 execute() 需要 LLM), 实际 execute() 内部
     * 在 Step 18 计算 worktreePath 后调用此方法派生 subagentCtx (IMP-SUB-19 #23:
     * create() 直接返回 ToolUseContext), 让 runSubagentQueryLoop 通过 subagentCtx 读到一致的
     * effectiveCwd.
     *
     * <p>防御性: source == null → null; effectiveCwd == null → 透传 (compact ctor 兜底 user.dir).
     *
     * @param source       原始 ToolUseContext (来自 createSubagentContext.create)
     * @param effectiveCwd 解析后的有效工作目录 (来自 Step 18 worktreePath, 已是绝对路径)
     * @return 新 ToolUseContext, 14 字段与 source 一致, effectiveCwd 替换为给定值
     */
    public static ToolUseContext withEffectiveCwd(ToolUseContext source, Path effectiveCwd) {
        if (source == null) {
            return null;
        }
        Path resolved = effectiveCwd != null ? effectiveCwd.toAbsolutePath() : null;
        // [批 edit-gate-session-scope · C] 子代理 readFileState = 源的独立 clone（见下方实参处长注释）。
        com.nexusai.application.agent.tool.FileStateCache subReadFileState =
            ToolUseContext.cloneFileStateCache(source.readFileState());
        if (log.isDebugEnabled()) {
            log.debug("[edit-gate·子代理 readFileState] withEffectiveCwd 派生独立 clone: sessionId={} "
                + "源条数={} 子代理副本条数={} 与源同实例={}（同实例=false 是承重断言：子代理 cleanup "
                + "的 clear() 不得触到会话表）",
                source.sessionId(),
                source.readFileState() != null ? source.readFileState().size() : -1,
                subReadFileState.size(),
                subReadFileState == source.readFileState());
        }
        // [Session J 方案 A] 完整 47 字段透传 — querySource/assistantMessage 已撤回顶层 record;
        //   中间 28 字段 (Stage 3.2 C2 4 + Stage 3.3 UI 11 + Stage 3.4 session 13) 传 null → compact ctor 兜底.
        //   47 字段 fileReadingLimits 走 canonical ctor 透传 source (对齐 CC forkedAgent.ts:456), 见末段.
        return new ToolUseContext(
            source.agentId(),
            source.sessionId(),
            source.mode(),
            source.additionalWorkingDirectories(),
            source.availableTools(),
            source.taskListId(),
            source.abortController(),
            source.messages(),
            source.permissionContext(),
            source.permissionMode(),
            source.mcpClients(),
            source.isNonInteractiveSession(),
            source.renderedSystemPrompt(),
            resolved,
            source.inProgressToolUseIDs(),
            source.toolDecisions(),
            // [R32-b15 Stage 3.1 C13] 透传 onCompactProgress 到子 Agent 上下文
            // (子 Agent 触发压缩时仍走同一回调, 保持 session 级事件流一致)
            source.onCompactProgress(),
            // Stage 3.2 C2 4 字段 — getAppState **保留源**，其余 3 个（setAppState/setStreamMode/
            //   setSDKStatus）仍子 Agent 独立 (source=null)。
            // [T1-A1 · 2026-09-22] WHY getAppState 必须保留（改前置 null 是 Java 侧对 CC 的偏离）：
            //   · 它是**唯一的 appState 读通道** —— AgentLoopContext.mergeAppStatePermissionRules
            //     （AgentLoopContext.java:1604）经 `baseTuc.getAppState().apply(null)` 取快照，再把
            //     会话级 SESSION 档授权（本会话允许编辑 / 本会话允许读某目录）并进 per-turn permCtx。
            //   · 改前置 null ⇒ 紧凑构造器兜底**恒等函数** `s -> s`（ToolUseContext.java:469-470）
            //     ⇒ apply(null) 返回 null ⇒ 合并恒早退（:1605 `return permCtx;`）⇒「弹窗批准后下一轮
            //     免问」在**所有经本方法派生**的子代理路径失效：teammate（SpawnInProcess:283-285 的
            //     最小父 TUC 经本方法）、worktree 隔离子代理（Step 18 :2367 派生）。
            //   · CC 真源：forkedAgent.ts:274 `getAppState: overrides?.getAppState ??
            //     parentContext.getAppState`（= 继承父，不是置 undefined）；本仓 ToolUseContext.with()
            //     同判（:1941-1942 `override ?? parent`）⇒ 本方法是链上**唯一**把 getAppState 打成
            //     恒等的一环（两处独立造成：SpawnInProcess 侧未携 + 本处置 null）。
            //   · 保留后与 `with()` 语义一致（子代理读同一 appState 视图 = CC 的
            //     appState.toolPermissionContext 进程级单例语义在本仓的会话化等价物）。
            //   ⛔ setAppState 仍置 null（noop）：写通道本批不改（CC forkedAgent.ts:410-412 的
            //     share ? parent : ()=>{} 由 with() 决定），故子代理**本次 run 内**仍不回写 appState
            //     ——已知残留，跨轮/跨 send 由 DB 会话列（唯一持久通道）承担，见 SessionPermissionOverlay。
            source.getAppState(), null, null, null,
            // Stage 3.3 UI 10 字段 — 子 Agent 独立 (source=null; prompt 回调通道 已删 S9)
            null, null, null, null, null, null, null, null, null, null,
            // Stage 3.4 session 13 字段 — 子 Agent 独立 (source=null, 简化透传避免错乱)
            false,
            null, null, null, null,
            null,
            false, false,
            null, null, null,
            null, null,
            // [批 edit-gate-session-scope · C] readFileState <b>显式 clone</b>（⛔ 不再按引用透传）。
            //   ⚠️ 原注释「compact ctor 内部会 .clone() 出新 Map (兜底逻辑)」与事实相反：
            //      ToolUseContext 紧凑构造器（ToolUseContext.java:539-541）对非 null 实参
            //      是<b>原样持有引用</b>，不做任何复制（:537-538 明写「共享引用即可」）；
            //      只有实参为 null 时才 {@code createFileStateCache()} 新建——那是<b>新建空表</b>，
            //      不是 clone。⇒ 改造前这里是「父 cache 引用直传」，子代理与父/会话共用同一张表。
            //   WHY 必须改（不做就会让会话化反而更坏）：readFileState 会话化后，
            //      子代理若按引用拿到会话表，则本文件 :2605 子代理 cleanup 阶段的
            //      {@code subagentCtx.readFileState().clear()} 会清空<b>整个会话</b>的读状态
            //      （主线程 Read 过的文件全部作废 ⇒ 下一次 Edit 报 errorCode 6/2/9）。
            //   修法 = clone 语义（对齐 CC forkedAgent.ts:379-381
            //      {@code overrides?.readFileState ?? cloneFileStateCache(parentContext.readFileState)}）：
            //      子代理<b>继承</b>已读条目（fork 的 messages 里有父的 Read 结果，丢掉会让
            //      fork 内 Edit read-before-write 门禁误拒 —— 见 RunForkedAgent.java:369-373
            //      登记的依赖），但持有的是<b>独立副本</b> ⇒ 子代理写/清都污染不到会话表。
            //   ⛔ 不传 null：null 走构造器的「新建空表」分支，会静默丢掉上面那份继承语义。
            subReadFileState,
            // [MCP-I-9 Q-30] mcpServerConnections 透传 — 子 base TUC 继承父已建 MCP 连接,
            //   对齐 CC runAgent.ts:685 agentOptions.mcpClients = mergedMcpClients.
            //   (Step 15 计算 mergedClients 后经 withMcpServerConnections 写入; 此处仅透传 source)
            source.mcpServerConnections(),
            // [R2-D3 修复] fileReadingLimits 透传 — 子代理继承父 Read 上限 override,
            //   对齐 CC forkedAgent.ts:456 fileReadingLimits: parentContext.fileReadingLimits.
            //   原 46 参兼容构造器缺该字段 → compact ctor 兜底 null, 丢失父 override (R2 遗留).
            source.fileReadingLimits(),
            // [openai-lazy] effectiveModelName 透传 — 子代理共享父 turn 模型名
            source.effectiveModelName(),
            // [openai-lazy 乙-1] effectiveProviderType 透传 — 子代理共享父 turn 目标 provider
            //   （主循环门控 toolReferenceUsable 用；漏补则子代理侧回落 null → 判不支持 → 子代理
            //   tool search 被关闭、全量 schema 内联，与父不一致）
            source.effectiveProviderType(),
            // [tuc-subagent-identity] subagentName / isBuiltIn 透传 — 本方法是 TUC 的 record-copy
            //   wither（「派生视图」语义），非身份来源；不透传会把 Step 20 盖的身份清掉。
            //   真正的值由 Step 20 withSubagentIdentity 从 agentDefinition 单点写入。
            source.subagentName(),
            source.isBuiltIn(),
            // [批 5b-1] agentContext 透传 — 同 subagentName/isBuiltIn：本方法是 TUC 的 record-copy
            //   wither（「派生视图」语义），非身份来源；不透传会把盖章点（withAgentContext）的值清掉。
            source.agentContext(),
            // [S1-T1] teammateIdentity 透传 — 同 subagentName/isBuiltIn/agentContext：record-copy
            //   wither 只做派生视图，非身份来源；不透传会把盖章点（withTeammateIdentity）的值清掉。
            source.teammateIdentity(),
            // [request-extras 批 1] requestExtras 透传 — 同上：本方法是 TUC 的 record-copy wither
            //   （派生视图），非来源；漏传会让子代理侧丢掉请求级透传（当前生产恒空 map ⇒ 行为不变）。
            //   ⛔ record 加组件后**所有全参构造调用都必须跟上**，否则编译报「找不到匹配的构造器」。
            source.requestExtras(),
            // [V306] notifyChats 透传 — 同 requestExtras：本方法是 TUC 的 record-copy wither
            //   （派生视图），非来源；本字段是「本轮/本任务」范围（定时任务配的通知目标），
            //   不是「本 agent 身份」⇒ 子代理理应看到同一范围（父 null → 子 null，行为不变）。
            source.notifyChats(),
            // [sendmessage-cross-session · B] peer 来源**继承父**（本方法是派生视图，不是来源）：
            //   peer 回合里派生的子代理执行的是同一件事，置 null 会让守卫被「嵌套一层子代理」绕过。
            //   与 ToolUseContext.with(...) 的继承口径一致。
            source.peerExecutionOrigin()
        );
    }

    /**
     * 父会话项目根（Step 18 的 <b>worktree 创建基准</b> / worktree notice 的 parentCwd）·
     * <b>只接受会话态来源</b>。
     *
     * <p><b>为什么不能是 {@code System.getProperty("user.dir")}</b>：CC 用
     * {@code findCanonicalGitRoot(getCwd())}（worktree.ts:926）与 {@code buildWorktreeNotice(getCwd(), …)}
     * （AgentTool.tsx:751），其 {@code getCwd()} 读 {@code STATE.cwd} —— CC 一进程一会话，进程 cwd
     * 就是会话 cwd。本仓是<b>一 JVM 多会话 Web</b>（memory multi-session-vs-cc-single-session），
     * {@code user.dir} = <b>后端启动目录</b>，不是任何会话的项目根 ⇒ 形态像、语义反。
     *
     * <p>两档会话态来源（与 Step 8/9 的 userContext / agent-memory 取值同源）：
     * <ol>
     *   <li>{@code agentTuc.effectiveCwd()}（:1630 —— Step 18 之前的父会话 TUC 快照；
     *       {@code createSubagentContext.create} 已把父 effectiveCwd 继承给它）</li>
     *   <li>{@code CwdResolution.getCwd(sessionId)}（会话 cwd / 绑定项目；其 fail-loud 语义
     *       <b>原样保留</b>，不在此吞）—— ⛔ 只对<b>真 sessionId</b> 走：空白 / {@code NO_SESSION}
     *       哨兵一律不查（那会命中 CwdResolution 的「无会话出口」= 进程 user.dir，正是本批要清的
     *       隐形兜底）</li>
     * </ol>
     *
     * @param agentTuc  父会话 TUC 快照（Step 18 之前派生；可为 null）
     * @param sessionId 会话 id（可为 null/空白/哨兵）
     * @return 父会话项目根；两档皆取不到 ⇒ <b>null</b>（调用方决定 fail-loud 还是降级）
     */
    private static Path parentSessionCwdOrNull(ToolUseContext agentTuc, String sessionId) {
        if (agentTuc != null && agentTuc.effectiveCwd() != null) {
            return agentTuc.effectiveCwd();
        }
        if (sessionId != null && !sessionId.isBlank()
                && !com.nexusai.common.SessionKeys.isNoSession(sessionId)) {
            String resolved = com.nexusai.application.agent.agent.CwdResolution.getCwd(sessionId);
            if (resolved != null && !resolved.isBlank()) {
                return Path.of(resolved);
            }
        }
        return null;
    }

    /**
     * {@link #parentSessionCwdOrNull} 的<b>必需值</b>形态（worktree 创建基准）·
     * 取不到 ⇒ 抛（⛔ 不以进程 user.dir 冒充会话态）。
     *
     * @throws IllegalStateException 父 TUC effectiveCwd 为空且 sessionId 解析不出项目根
     *         —— 无基准建 tree，属数据链路异常（fail-loud，对齐 CC worktree.ts:925-932 throw）
     */
    private static Path parentSessionCwdForWorktree(ToolUseContext agentTuc, String sessionId) {
        Path resolved = parentSessionCwdOrNull(agentTuc, sessionId);
        if (resolved != null) {
            return resolved;
        }
        throw new IllegalStateException("[SubagentExecutor] isolation=worktree 需要父会话项目根作 worktree "
            + "创建基准（CC worktree.ts:926 findCanonicalGitRoot(getCwd())），但父 TUC effectiveCwd 为空且 "
            + "sessionId='" + sessionId + "' 解析不出项目根。⛔ 不以进程 user.dir 冒充会话态。");
    }

    /**
     * [批 5b-1 · Pattern #14 测试缝] 子代理 <b>TUC 定稿步</b>：一次盖齐两个显式归因载体。
     *
     * <p>WHY static seam（本类既有惯例，见 {@link #withEffectiveCwd}）：TUC 定稿步内联在
     * {@code executeStreaming} 中，其上游是 LLM 循环重依赖（provider / sessionDir / mcpCleanup …）
     * ⇒ 直接单测「盖章行」需要整套 {@code execute()} 夹具。抽成纯函数后同包单测可直达，
     * 且<b>写入端的断言不再缺失</b>（[批 5b-1 未决 ①] 诚实申报的覆盖缺口：原「删掉那行不会有
     * 测试变红」）。调用点删掉本方法调用会<b>编译不过</b>（{@code ctxForLoop} 在下方 lambda 中被使用）
     * ⇒ 接线本身由编译器保证，本缝负责保证「盖的是哪两个值」。
     *
     * <p>两个载体的分工（缺一即静默丢失，且都不可用 ThreadLocal 回放）：
     * <ul>
     *   <li>{@code subagentName}/{@code isBuiltIn} —— hook 侧归因
     *       （{@code SessionFileAccessHooks.subagentProps} 经 {@code HOOK_EXECUTOR} 取用）；</li>
     *   <li>{@link ToolUseContext#agentContext()} —— classifier / exec-prompt hook / tool-use summary
     *       侧归因（这些消费点跑在 <b>commonPool</b> worker 上，读线程环境变量
     *       plain ThreadLocal 恒 null）。</li>
     * </ul>
     *
     * @param subagentCtx       Step 18 派生的子代理 TUC（{@code withEffectiveCwd} 之后、进 query loop 之前）
     * @param agentContext      本子代理的归因上下文（{@code SubagentContext} 实例；null = 非 agent 上下文）
     * @param subagentName      子代理类型名（{@code SubagentIdentity.of(def)} 单一派生点，与 LLM 侧同源）
     * @param isBuiltIn         是否内置 agent（CC {@code agent.source === 'built-in'}）
     * @param teammateIdentity  [S1-T2b] 本轮的 <b>teammate 身份</b>（teammate 路径 = 该 teammate 的
     *                          {@code InProcessTeammateTaskState.identity()}；普通 Agent-tool 子代理 /
     *                          workflow / hook = <b>null</b> = 非 teammate）。与上方两个载体同点盖章，
     *                          沿 TUC 传递链显式下传（工具执行池线程据此判定 teammate 身份，⛔ 不读
     *                          ThreadLocal / 进程级槽）。
     * @return 盖章后的 TUC（record-copy 语义，null 入参按 {@code ToolUseContext} 契约处理）
     */
    static ToolUseContext stampSubagentLoopContext(
            ToolUseContext subagentCtx,
            AgentContext.SubagentContext agentContext,
            String subagentName,
            boolean isBuiltIn,
            com.nexusai.application.agent.team.TeammateIdentity teammateIdentity) {
        return subagentCtx.withSubagentIdentity(subagentName, isBuiltIn)
            .withAgentContext(agentContext)
            .withTeammateIdentity(teammateIdentity);
    }

    /**
     * 父 Agent 的 ToolUseContext（可选）· 用于 createSubagentContext.create() 时的
     * readFileState clone / setAppState 隔离 / additionalWorkingDirectories 继承。
     * null = standalone 模式（无父 Agent 上下文可继承）。
     */
    private final ToolUseContext parentToolUseContext;

    /**
     * [P0-D1] model → (ProviderConfig, providerType) 运行时解析器 · 单一来源（同
     * {@code SubagentTool:209 modelConfigResolver} / {@code ModelConfigResolver}）。
     *
     * <p><b>WHY（修「三条路径恒 mock」）</b>：{@link #providerConfig} 是<b>装配期</b>注入的常量，而
     * 生产 {@code ToolRegistrationConfig.subagentExecutor @Bean} 传的是 <b>null</b>（第 5 实参）⇒
     * {@code LlmProviderFactory:48-50}（{@code config==null → mockLlmProvider}）⇒ <b>本 bean 上跑的
     * 三条路径</b>的 query loop 恒为 MockLlmProvider：① 队友 {@code AutonomousAgentLoop:1169}
     * {@code executeStreaming}（{@code SpawnInProcess:60} {@code @Autowired} 注入的就是本单例）；
     * ② fork 技能 {@code SkillToolImpl:1660 executeForkedSkill}（经 {@code ToolRegistrationConfig:607}
     * {@code setSubagentExecutor(本单例)}）；③ workflow worker {@code ClaudeCodeBackendAdapter:290}。
     * 对照组：{@code SubagentTool} 每次调用 <b>new 私有实例</b>并经 {@code effectiveProviderConfig}
     * （{@code SubagentTool:1497-1508}）在<b>运行时</b>按模型名解析 ⇒ 那条路是好的。
     *
     * <p><b>为何是字段而不是 setter / 可变 providerConfig</b>：本类是 Spring 单例（
     * {@code ToolRegistrationConfig:683 @Bean} 无 {@code @Scope}），本类 :853-861 明令「不得退化为
     * 实例级裸字段」（per-session 状态会跨会话串值，有守护测试
     * {@code SubagentG4MetricsTest#resolveSystemContextText_sameExecutorTwoSessions_doNotShareGitAnchor}）。
     * 本字段承载的是<b>无状态单例服务引用</b>（会话无关，解析入参才是 per-call 模型名），故不构成串值面；
     * 而 {@code providerConfig} 保持 {@code final} 不变（per-call 值一律走局部变量下传）。
     *
     * <p>{@code @Autowired(required=false)}：测试直构（{@code new SubagentExecutor(...)}）不注入 →
     * 回落 {@code null} → {@link #effectiveProviderConfig} 退回 {@code providerConfig}（旧行为不变）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.infra.llm.ModelConfigResolver modelConfigResolver;

    /**
     * [P0-D2] settings 读取器 · 供 {@link #settingsSubagentModelId()}（settings.subagent_model_name
     * 全名/裸名反查为 DB models.name）。与 {@code SubagentTool:200 @Autowired(required=false)
     * SettingsMapper} 同款（同一解析链 {@code SubagentTool:2205 getAgentModel} → {@code AgentModelResolver}）。
     * 未注入（测试/手动直构）→ 返回 null（解析链回落 env / 'inherit'）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.repository.settings.mapper.SettingsMapper settingsMapper;

    /**
     * [usage-gateway] 会话账本注册表 · 子代理 run 启动时按 sessionId 取账本并把归属挂在子
     * {@link AgentState} 上，使子代理（含嵌套子代理）的每次 LLM 调用都记入**父会话同一账目**的子节点
     * （此前子代理用隔离 AgentState 且不落库 ⇒ 用量丢失）。
     *
     * <p>与 {@code LlmAgentLoop:1545 usageLedgerRegistry} 同款（主 agent 在 doRun 按同一注册表取账本）。
     * {@code @Autowired(required=false)}：测试直构（{@code new SubagentExecutor(...)}）不注入 →
     * 回落 null → 不装配归属（state 无账本 → 请求网关跳过记账，行为等价改造前，不 NPE）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.cost.SessionUsageAccountingRegistry usageLedgerRegistry;

    /**
     * s18 P1-5/6: Worktree 服务 — 用于 sub-agent 隔离 (isolation=worktree).
     * 可选注入, 未注入时回退到旧 user.dir stub 行为.
     */
    private WorktreeService worktreeService;

    /**
     * [IMP-SP2-08] PROMPT_CACHE_BREAK_DETECTION feature 门 · 对齐 CC runAgent.ts:824-826
     * {@code if (feature('PROMPT_CACHE_BREAK_DETECTION')) cleanupAgentTracking(agentId)}。
     * 可选注入（setFeatureFlags），未注入 / flag 关 → cleanupAgentTracking no-op
     * （OPD-SP-14 默认关，零行为变化）。
     */
    private com.nexusai.application.agent.loop.FeatureFlags featureFlags;

    /**
     * CC original: effectiveIsolation (AgentTool.tsx:431 isolation ?? selectedAgent.isolation)
     * — tool call input.isolation 的透传值. null = 未显式指定 → Step 18 回退
     * agentDefinition.isolation(). 由 {@link #setEffectiveIsolation(String)} 注入.
     */
    private volatile String effectiveIsolationOverride;

    /**
     * Phase 3: BackgroundTaskRunner — owner-scoped 批 kill (CC runAgent.ts:851).
     * 可选注入, 未注入时 killShellTasksForAgent noop (向后兼容).
     */
    private BackgroundTaskRunner backgroundTaskRunner;

    /**
     * OPD-TP-21: task-scoped AbortController · 对齐 CC runAgent.ts:524-525 override?.abortController
     * （AgentTool.tsx:735 传 taskState.abortController → killAsyncAgent abort 直接中断 worker）。
     * 由 SubagentTool 异步 worker 路径经 {@link #setTaskAbortController} 注入（runner
     * registerAsyncAgent 创建的同实例）；null = 未注入（标准 sync/fork/standalone 路径行为不变，
     * 回退 isAsync ? new AbortController() : 父引用）。
     */
    private AbortController taskAbortController;

    /**
     * [RF-1] 父 assistant message 的 requestId · 对齐 CC AgentTool.tsx:723/:778
     * {@code invokingRequestId: assistantMessage?.requestId}。由 SubagentTool 从父 assistant message
     * 提取经 {@link #setInvokingRequestId} 注入（sync / async worker / 降级 sync 三构造点）；resume
     * 路径无父 request_id → null。透传到 {@link #buildSubagentAgentContext} 的子
     * AgentContext.invokingRequestId（analytics sparse-edge 归因 spawn/resume 边界）。
     * null = 未透传（非 fork / 流式 provider 未捕获 request_id）。
     */
    private volatile String invokingRequestId;

    /**
     * P2.3: MCP transport factory · 用于 sub-agent MCP server 真接入 (transport.start +
     * initialize + tools/list). [S5 P0 差异 2] 必须注入 — 2 参 stub 分支已删, agent 声明
     * frontmatter MCP 而 factory 未注入时 fail loud (对齐 CC 总是真实 tools/list).
     */
    private McpTransportFactory mcpTransportFactory;

    /**
     * [S5 P1 差异 3][R31-03 返工] 周期摘要服务 · 对齐 CC agentToolUtils.ts:543-553 startAgentSummarization.
     * 可选注入 (未注入 → 不启动 summary). 触发门三 flag (coordinator / fork / SDK) 见
     * {@link #maybeStartSummary}.
     */
    private volatile AgentSummaryService summaryService;

    /** [S5 P1 差异 3] coordinator mode gate · CC resumeAgent.ts:250-253 enableSummarization 之一. */
    private volatile CoordinatorMode coordinatorMode;

    /**
     * [prompt-align UP-01] 提示词对齐门控实时读源 · 读 settings.coordinator_mode_enabled（DB 单行）。
     * 可选注入（未注入 → 回落 {@link CoordinatorMode#isCoordinatorMode()}，默认关 = 未配置零行为变化）。
     * 用于子代理 drain pending 消息的 coordinator 包裹门（对齐 CC getAgentPendingMessageAttachments
     * attachments.ts:1085-1102 → {type:'queued_command', origin:{kind:'coordinator'}, isMeta:true}）。
     */
    private volatile com.nexusai.application.agent.prompt.PromptAlignSettingsResolver promptAlignSettingsResolver;

    /**
     * [R31-03 返工] SDK agentProgressSummaries 门 · 对齐 CC bootstrap/state.ts:1077-1079
     * {@code getSdkAgentProgressSummariesEnabled()}（读 STATE.sdkAgentProgressSummariesEnabled，
     * 默认 false · state.ts:303；print.ts:2904-2909 SDK 消费者请求 agentProgressSummaries 时置 true）。
     *
     * <p>enableSummarization 三 flag 之一（async AgentTool.tsx:750 / sync :852 / backgrounded :934 /
     * resume resumeAgent.ts:250-253）。默认 false 对齐 CC 默认；由 SubagentTool 经
     * {@link #setSdkAgentProgressSummariesEnabled} 注入（@Value 配置 nexusai.agent.progress-summaries-enabled）。
     */
    private volatile boolean sdkAgentProgressSummariesEnabled;

    /**
     * [R31-03 返工] 注入 SDK agentProgressSummaries 门 · 对齐 CC bootstrap/state.ts:1077-1079
     * getSdkAgentProgressSummariesEnabled()。
     */
    public void setSdkAgentProgressSummariesEnabled(boolean sdkAgentProgressSummariesEnabled) {
        this.sdkAgentProgressSummariesEnabled = sdkAgentProgressSummariesEnabled;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] R31-03: sdkAgentProgressSummariesEnabled 注入={} "
                + "(CC bootstrap/state.ts:1077 getSdkAgentProgressSummariesEnabled)",
                sdkAgentProgressSummariesEnabled);
        }
    }

    /**
     * [R31-03 返工] 摘要门控 spawn 路径类型 · 对齐 CC 四个 summary 生产点三套门（规则三禁止
     * 统一为单一三 flag 或）:
     * <ul>
     *   <li>{@link SummarySpawnPath#ASYNC} — CC AgentTool.tsx:750 {@code isCoordinator ||
     *       isForkSubagentEnabled() || getSdkAgentProgressSummariesEnabled()}（三 flag 或）</li>
     *   <li>{@link SummarySpawnPath#SYNC} — CC AgentTool.tsx:852 {@code summaryTaskId &&
     *       getSdkAgentProgressSummariesEnabled()}（SDK 门 + 前台任务登记守卫）</li>
     *   <li>{@link SummarySpawnPath#BACKGROUNDED} — CC AgentTool.tsx:934 {@code
     *       getSdkAgentProgressSummariesEnabled()}（仅 SDK 门）</li>
     *   <li>{@link SummarySpawnPath#RESUME} — CC resumeAgent.ts:250-253 三 flag 或</li>
     * </ul>
     * 由 {@code SubagentTool.applySummaryWiring} 按 4 构造点注入（async worker → ASYNC /
     * executeSync+降级 sync → SYNC / resume → RESUME）。默认 ASYNC 对齐 fork skill
     * （executeForkedSkill）+ teammate（AutonomousAgentLoop）路径三 flag 或。
     */
    private volatile SummarySpawnPath summarySpawnPath = SummarySpawnPath.ASYNC;

    /**
     * [R31-03 返工] sync 路径前台任务登记守卫 · 对齐 CC AgentTool.tsx:818-833 + :843
     * {@code summaryTaskId = foregroundTaskId}（仅 {@code !isBackgroundTasksDisabled} 时
     * registerAgentForeground 成功才非 undefined）。Java 端 sync 路径无 registerAgentForeground
     * 等价物 → 恒 null → sync 摘要门 {@code summaryTaskId != null && sdk} 恒 false
     * （等价 CC 后台任务禁用态）。保留 setter 供未来前台登记接线后注入真实 taskId。
     */
    private volatile String summaryTaskId;

    /**
     * [R31-03 返工] 注入摘要门控 spawn 路径 · 对齐 CC 四生产点三套门（详见
     * {@link SummarySpawnPath}）。由 {@code SubagentTool.applySummaryWiring} 调用。
     */
    public void setSummarySpawnPath(SummarySpawnPath summarySpawnPath) {
        this.summarySpawnPath = summarySpawnPath;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] R31-03: 摘要门控 spawn 路径注入={} "
                + "(CC AgentTool.tsx:750/:852/:934 + resumeAgent.ts:250-253)", summarySpawnPath);
        }
    }

    /**
     * [R31-03 返工] 注入 sync 路径前台任务登记 ID · 对齐 CC AgentTool.tsx:843
     * {@code summaryTaskId = foregroundTaskId}。null = 无前台登记（Java 当前架构恒 null）。
     */
    public void setSummaryTaskId(String summaryTaskId) {
        this.summaryTaskId = summaryTaskId;
    }

    /**
     * [RF-2 ①] SDK 事件队列 · 对齐 CC utils/sdkEventQueue.ts（进程级单例）。
     * 由 SubagentTool 经 {@code applySummaryWiring} 注入；周期摘要回调经此发射
     * {@code task_progress} SDK 事件（CC updateAgentSummary → emitTaskProgress）。
     * 未注入（测试直构）→ 摘要仅记录不发射 SDK（等价 CC 测试无 bean 场景）。
     */
    private volatile SdkEventQueue sdkEventQueue;

    /** [RF-2 ①] 注入 SDK 事件队列。 */
    public void setSdkEventQueue(SdkEventQueue sdkEventQueue) {
        this.sdkEventQueue = sdkEventQueue;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] RF-2: sdkEventQueue 注入={} (CC utils/sdkEventQueue.ts)",
                sdkEventQueue != null);
        }
    }

    /**
     * [RF-2 ①] 关联父 tool_use block id · 对齐 CC {@code toolUseContext.toolUseId}。
     * 由 SubagentTool 注入（executeSync 首参 toolUseId）；周期摘要发射 task_progress 时透传。
     * null = 无父 tool_use（fork skill / teammate 等路径）。
     */
    private volatile String summaryToolUseId;

    /** [RF-2 ①] 注入关联 tool_use id。 */
    public void setSummaryToolUseId(String summaryToolUseId) {
        this.summaryToolUseId = summaryToolUseId;
    }

    /**
     * [RF-2 ②] 前台任务登记描述 · 对齐 CC registerAgentForeground 的 {@code description}
     * （AgentTool.tsx:821）。由 SubagentTool 注入；executeStreaming 内前台登记
     * （{@code summarySpawnPath == SYNC}）时作为 BackgroundTask.description。
     */
    private volatile String summaryDescription;

    /** [RF-2 ②] 注入前台任务登记描述。 */
    public void setSummaryDescription(String summaryDescription) {
        this.summaryDescription = summaryDescription;
    }

    /**
     * [S5 P0 差异 2] plugin-only policy settings supplier · 对齐 CC runAgent.ts:118
     * {@code isRestrictedToPluginOnly('mcp')}. 默认空 map (不锁), 由装配方注入真实 policy.
     */
    private volatile Supplier<Map<String, Object>> pluginOnlySettingsSupplier = Map::of;

    /**
     * [MCP-I-9 Q-32] MCP server 按名解析器 · 对齐 CC runAgent.ts:140-151 getMcpConfigByName
     * + services/mcp/config.ts:1033。string-ref spec（仅 name）→ 查 DB（Q-09=C DB 唯一运行时源）。
     * 由装配方注入（ToolRegistrationConfig 接 McpServerService）；null → string-ref 直接跳过。
     */
    private volatile java.util.function.Function<String, java.util.Optional<AgentMcpServers.McpServerSpec>>
        mcpServerNameResolver;

    /**
     * [S5 P0 差异 1] MCP tool 调用超时 ms · 对齐 CC getMcpToolTimeoutMs() (client.ts:224).
     * 从 nexusai.mcp.tool-timeout-ms 读取 (默认 60000)（McpTimeoutConfig 已删 MCP-I-9 T6，@Value 承载）.
     */
    private volatile long mcpToolTimeoutMs = 60_000L;

    /**
     * [S05] MCP URL elicitation 状态机 · 与生产轨共享同一实例（elicitation UI 队列不分裂）。
     * null（默认/未接线）→ agent 轨工具不接 -32042 elicitation（测试直连；
     * 生产接线登记 09：McpServerService.elicitationMachine() 依赖 McpToolPool 可见性提升，
     * 待 owner 拍板）。对齐 CC runAgent.ts:1880 context.handleElicitation。
     */
    private volatile McpElicitationStateMachine mcpElicitationMachine;

    /**
     * [IMP-G4 组11-1] Subagent hard_metrics 遥测 · 对齐 CC {@code logEvent}（AgentTool.tsx /
     * agentToolUtils.ts 的 tengu_agent_* 事件）。由装配方（SubagentTool 4 构造站点 /
     * ToolRegistrationConfig.subagentExecutor @Bean）注入；未注入（null）→ 事件跳过不发射
     * （不破坏既有调用）。
     */
    private volatile com.nexusai.application.agent.api.AnalyticsTracker analyticsTracker;

    /**
     * [IMP-G4 组11-1] 会话级 name→agentId 注册表（C7）· 对齐 CC appState.agentNameRegistry
     * （AgentTool.tsx:703-712 写点 / SendMessageTool.ts:804 读点）。由装配方注入；未注入 → no-op
     * （不破坏既有调用）。
     */
    private volatile com.nexusai.application.agent.subagent.AgentNameRegistry agentNameRegistry;

    /**
     * [IMP-G4 组11-1] 会话级 system/user 上下文提供者（F5）· 对齐 CC memoized getSystemContext()
     * （runAgent.ts:380-383）。由装配方注入；未注入 → 惰性构造 provider（gitStatus 通道，
     * <b>按 sessionId 键</b>，见 {@link #systemPromptContextProviderBySession}），保证子 agent
     * systemContext 非空。
     *
     * <p>⚠️ 注入路径<b>不含会话键</b>（同一实例对所有会话返回同一 provider）—— 注入方若跨会话复用
     * 同一 provider，等价于把 {@link #systemPromptContextProviderBySession} 的会话隔离绕开。
     * 当前全仓<b>无生产注入点</b>（唯一调用点在测试 {@code SubagentG4MetricsTest}），故生产恒走按会话
     * 键的兜底分支（P10b 实核）。
     */
    private volatile com.nexusai.application.agent.prompt.SystemPromptContextProvider systemPromptContextProvider;

    /**
     * [P10b] 按会话 provider 缓存容量上限 · 对齐 CC {@code memoizeWithLRU}（utils/memoize.ts:234-280）
     * 在本路径同族函数上的用法（git.ts:27 {@code findGitRootImpl} 用 {@code memoizeWithLRU}，max 50）。
     */
    private static final int SYSTEM_PROMPT_PROVIDER_CACHE_MAX = 64;

    /**
     * [P10b] 未注入时<b>按会话</b>惰性构造的 provider 缓存 · 键 = 会话 ID（null/空白归一为
     * {@link com.nexusai.common.SessionKeys#NO_SESSION}）。
     *
     * <p>⛔ <b>不得退化为实例级裸字段</b>：本类是 <b>Spring 单例</b>
     * （{@code ToolRegistrationConfig:682} {@code @Bean subagentExecutor} 无 {@code @Scope}），
     * 且生产有两条路径在这个单例上执行 —— {@code SkillToolImpl:1660 executeForkedSkill} 与
     * {@code AutonomousAgentLoop:1170 executeStreaming}（teammate）—— 二者都经
     * {@code executeStreaming} 到达 {@link #resolveSystemContextText(String)}。裸字段会让第 2 个
     * 会话复用第 1 个会话冻进去的 git 锚 / CLAUDE.md 扫描根 = <b>跨会话串值</b>
     * （P10b 守护测试 {@code SubagentG4MetricsTest#resolveSystemContextText_sameExecutorTwoSessions_doNotShareGitAnchor}
     * 在裸字段下实测红：会话 B 拿到会话 A 的 gitStatus 全文）。
     *
     * <p>按会话键与姊妹类 {@link com.nexusai.application.agent.prompt.SystemPromptContextProvider}
     * javadoc（:21-22）一致：CC {@code getIsGit} 是 {@code memoize(async () => …)}（git.ts:218，
     * <b>零参 ⇒ 进程级无键</b>），CC 单会话进程下「进程级 ≡ 会话级」；本仓是多会话 Web 服务，
     * 故该 memoize 必须显式按 sessionId 键承载。
     *
     * <p>⚠️ 淘汰即 {@link com.nexusai.application.agent.prompt.SystemPromptContextProvider#close()}
     * （构造期 self-register 于 {@code SystemPromptInjection} 静态清理表，见该类 :109-133
     * 「register/unregister 成对，静态表不再随实例创建有界累积」）—— 否则本缓存会把静态表变成
     * <b>按会话数无界增长</b>，那是本批修复本身引入的新泄漏。
     */
    private final java.util.Map<String,
        com.nexusai.application.agent.prompt.SystemPromptContextProvider>
        systemPromptContextProviderBySession =
        new java.util.LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(
                    java.util.Map.Entry<String, com.nexusai.application.agent.prompt.SystemPromptContextProvider> eldest) {
                if (size() <= SYSTEM_PROMPT_PROVIDER_CACHE_MAX) {
                    return false;
                }
                // 淘汰最久未用条目并注销其静态清理回调（close() 幂等，不抛）
                try {
                    eldest.getValue().close();
                } catch (Exception e) {
                    log.warn("[SubagentExecutor] [P10b] 会话 provider 淘汰注销失败（不阻断淘汰）: {}",
                        e.toString());
                }
                return true;
            }
        };

    /**
     * [IMP-G4 组11-1] 本 executor 是否承载 async 执行（完成/终止遥测 is_async 字段）· 对齐 CC
     * finalizeAgentTool metadata.isAsync（agentToolUtils.ts:342）。由 SubagentTool async worker /
     * executeResumeAsync 注入 true；sync / 降级 sync 默认 false。
     */
    private volatile boolean asyncExecution = false;

    /**
     * [agentId 统一返工] 外部注入的统一 agentId（packed UUID）· 对齐 CC AgentTool.tsx:580
     * {@code earlyAgentId} / forkedAgent.ts:448 {@code overrides?.agentId ?? createAgentId()}：
     * CC 子代理 agentId 只 createAgentId() 一次，taskId===agentId（LocalAgentTask.tsx:197-262）。
     * Java async 路径由 SubagentTool.executeAsync 生成 agentId（=taskId）后经
     * {@link #setAgentIdOverride(UUID)} 注入，SubagentExecutor Step 5 createSubagentContext
     * 优先使用该键（而非 create() 内部重新 createAgentId()）→ subagentCtx.agentId === taskId →
     * agentIdHex（transcript 键）=== unpackAgentId(taskId)，根治"执行记录找不到"。
     * resume 续写优先：Step 5 三元 {@code resumeAgentIdOverride != null ? resumeAgentIdOverride : this.agentIdOverride}
     * 保证 resume 原键（forkParams.agentIdOverride）胜出。null = 非统一路径（标准 sync/fork/测试）
     * 保持 create() 内部 generate 新 UUID 语义不变。
     */
    private volatile String agentIdOverride = null;

    /** [IMP-G4 组11-1] 子 agent assistant 消息计数（完成遥测 assistant_message_count）· 在
     * runSubagentQueryLoop appendListener 逐 assistant 消息累加（对齐 CC finalizeAgentTool
     * agentMessages.length）。单 executor 实例单 query loop，字段语义安全。 */
    private int assistantMessageCount = 0;

    /**
     * P2.2: Skill content loader · 用于 fork mode 加载技能内容注入 system prompt.
     * 默认 new SkillContentLoader()（SkillToolImpl 已有相同 fallback 模式）.
     */
    private SkillContentLoader skillContentLoader = new SkillContentLoader();

    /**
     * P1-11: 共享 SkillPreloader (@Component) · 消费共享 SkillRegistry bean 预加载 skills.
     *
     * <p>CC 真源：runAgent.ts:580 subagent preload 用模块级共享 memoized
     * {@code getSkillToolCommands}。Java 侧 SkillPreloader 为 @Component，经
     * {@link #setSkillPreloader} 注入；未注入且 agent 声明了 skills 时 Step 14 fail loud
     * （抛 IllegalStateException，无影子路径），避免静默降级到不预加载。
     */
    private SkillPreloader skillPreloader;

    /**
     * 构造器 · 保持 SubagentTool 兼容性（无 parent ToolUseContext）。
     */
    public SubagentExecutor(
            ToolRegistry subagentToolRegistry,
            HookRegistry hookRegistry,
            LlmAgentLoop parentLoop,
            LlmProviderFactory llmProviderFactory,
            ProviderConfig providerConfig,
            String fallbackModelName,
            String fallbackSystemPrompt) {
        this(subagentToolRegistry, hookRegistry, parentLoop,
             llmProviderFactory, providerConfig,
             fallbackModelName, fallbackSystemPrompt,
             null);  // standalone mode — no parent TUC
    }

    /**
     * 完整构造器（含 parent ToolUseContext）· 对齐 CC runAgent.ts:700 toolUseContext 透传
     *
     * @param subagentToolRegistry 子 Agent 工具注册表
     * @param hookRegistry         Hook 注册表
     * @param parentLoop           父 Agent 循环（不用于子 Agent 主循环）
     * @param llmProviderFactory   LLM 工厂
     * @param providerConfig       Provider 配置
     * @param fallbackModelName    备用模型名
     * @param fallbackSystemPrompt 备用系统提示
     * @param parentToolUseContext 父 Agent 的 ToolUseContext（可为 null，null=standalone）
     */
    public SubagentExecutor(
            ToolRegistry subagentToolRegistry,
            HookRegistry hookRegistry,
            LlmAgentLoop parentLoop,
            LlmProviderFactory llmProviderFactory,
            ProviderConfig providerConfig,
            String fallbackModelName,
            String fallbackSystemPrompt,
            ToolUseContext parentToolUseContext) {
        this.subagentToolRegistry = subagentToolRegistry;
        this.hookRegistry = hookRegistry;
        this.parentLoop = parentLoop;
        this.llmProviderFactory = llmProviderFactory;
        this.providerConfig = providerConfig;
        this.fallbackModelName = fallbackModelName;
        this.fallbackSystemPrompt = fallbackSystemPrompt;
        this.parentToolUseContext = parentToolUseContext;
        this.worktreeService = null; // 默认未注入 — 由 setWorktreeService 注入
    }

    /**
     * s18 P1-5/6: 注入 WorktreeService — 由 Spring 容器 (SubagentExecutorConfig) 注入,
     * 测试时可手动调本方法. 注入后 sub-agent 在 isolation=worktree 模式下真正获得隔离目录.
     */
    public void setWorktreeService(WorktreeService worktreeService) {
        this.worktreeService = worktreeService;
    }

    /**
     * [IMP-SP2-08] 注入 FeatureFlags · 由装配方（SubagentTool 4 构造站点 / ToolRegistrationConfig
     * subagentExecutor @Bean）注入；测试可手动调用。未注入（null）→
     * {@link #cleanupAgentTracking(String)} feature 门短路 → no-op（默认关行为保持）。
     *
     * <p>setter 注入风格对齐 {@link #setWorktreeService(WorktreeService)}：构造器不变，
     * 可选能力经 setter 接入。
     */
    public void setFeatureFlags(com.nexusai.application.agent.loop.FeatureFlags featureFlags) {
        this.featureFlags = featureFlags;
    }

    /**
     * [usage-gateway] 注入会话账本注册表 · 由装配方（{@code SubagentTool} 4 构造站点 /
     * {@code ToolRegistrationConfig.subagentExecutor @Bean}）注入；测试可手动调用（仓库范式：
     * 注入口用 setter，构造器不变）。未注入（null）→ 子代理不装配归属/账本
     * （请求网关跳过记账，行为等价改造前）。
     *
     * @param registry 会话账本注册表（同会话所有 agent 共享同一账本实例）
     */
    public void setUsageLedgerRegistry(
            com.nexusai.application.agent.cost.SessionUsageAccountingRegistry registry) {
        this.usageLedgerRegistry = registry;
    }

    /**
     * [agent-summary-providerType] 注入共享模型解析器 · 由装配方（{@code SubagentTool} 4 构造站点 /
     * {@code ToolRegistrationConfig.subagentExecutor @Bean}）注入；测试可手动调用。
     *
     * <p><b>WHY</b>：子代理周期摘要是真实出站 LLM 调用。{@link ProviderConfig} 只含 baseUrl+key，
     * 不含 provider 类型；不注入本解析器时摘要按工厂默认 {@code openai_sdk} 路由，遇到
     * {@code anthropic} 类型 provider（如 DeepSeek {@code /anthropic}）必然
     * {@code {InternalServerException: 550: Unknown}}。同时它负责 SDK 模型名剥前缀。
     * 未注入（测试直构）→ null ⇒ 摘要掉回改造前默认（不 NPE）。
     */
    public void setModelConfigResolver(com.nexusai.infra.llm.ModelConfigResolver resolver) {
        this.modelConfigResolver = resolver;
    }

    /**
     * CC original: effectiveIsolation (Open-ClaudeCode/src/tools/AgentTool/AgentTool.tsx:431
     * {@code effectiveIsolation = isolation ?? selectedAgent.isolation}).
     *
     * <p>由 {@code SubagentTool.doExecute} 从 tool call input.isolation 透传
     * (fork path 下 fork AgentDefinition 自身 isolation 恒为空, 只有 input 显式
     * {@code isolation="worktree"} 才触发 Step 18 真实 worktree 创建 — CC AgentTool.tsx:590-593).
     * null = 未透传 → Step 18 回退 {@code agentDefinition.isolation()}.
     *
     * @param effectiveIsolation input.isolation 透传值 (可为 null, null 表示未显式指定)
     */
    public void setEffectiveIsolation(String effectiveIsolation) {
        this.effectiveIsolationOverride = effectiveIsolation;
    }

    /**
     * Phase 3: 注入 BackgroundTaskRunner · 用于 finally cleanup 中 owner-scoped 批 kill.
     */
    public void setBackgroundTaskRunner(BackgroundTaskRunner backgroundTaskRunner) {
        this.backgroundTaskRunner = backgroundTaskRunner;
    }

    /**
     * [FORK-02] 把保留/复用的隔离 worktree 登记到 BackgroundTask（供终态通知透传
     * {@code <worktree>} 段）· 对齐 CC getWorktreeResult（AgentTool.tsx:644-685 保留才返回；
     * resumeAgent.ts:254 resume 恒返回 {@code {worktreePath}}）。
     *
     * <p>仅在 async 统一路径（{@link #setAgentIdOverride} 非 null，taskId = agentIdOverride）生效；
     * sync/standalone/测试直构无 task → no-op（零行为变化）。Step 21.0 判定保留后调用，早于
     * AsyncAgentFinalizer 终态通知（同 worker 线程，无跨线程竞态）。
     */
    private void registerTaskWorktreeForNotification(String worktreePath, String worktreeBranch) {
        if (backgroundTaskRunner == null || agentIdOverride == null || worktreePath == null
                || worktreePath.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] FORK-02: worktree 未登记 "
                    + "(backgroundTaskRunner={} agentIdOverride={} worktreePath={})",
                    backgroundTaskRunner != null, agentIdOverride != null, worktreePath);
            }
            return;
        }
        backgroundTaskRunner.registerTaskWorktree(agentIdOverride.toString(), worktreePath, worktreeBranch);
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] FORK-02: 已登记 task={} worktree={} branch={}",
                agentIdOverride, worktreePath, worktreeBranch);
        }
    }

    /**
     * OPD-TP-21: 注入 task-scoped AbortController（异步 worker 路径）。
     * 对齐 CC runAgent.ts:524-525 override.abortController 优先于 isAsync/new()/父引用。
     * 由 SubagentTool 从 BackgroundTaskRunner.taskAbortController(taskId) 取得同实例后注入，
     * 使 killAsyncAgent 的 abort() 能经本控制器直达 worker 查询循环（state.cancel → "aborted"）。
     *
     * @param taskAbortController runner 为该任务创建的 AbortController（null = 不注入）
     */
    public void setTaskAbortController(AbortController taskAbortController) {
        this.taskAbortController = taskAbortController;
    }

    /**
     * [RF-1] 注入父 assistant message 的 requestId · 对齐 CC AgentTool.tsx:723/:778
     * {@code invokingRequestId: assistantMessage?.requestId}。
     *
     * <p>由 SubagentTool 在 3 个 executor 构造点从父 assistant message 提取注入（sync /
     * async worker / 降级 sync）；resume 路径不注入（无父 request_id）。null = 未透传。
     *
     * @param invokingRequestId 父 assistant message 的 API request_id（CC assistantMessage?.requestId）
     */
    public void setInvokingRequestId(String invokingRequestId) {
        this.invokingRequestId = invokingRequestId;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [RF-1] invokingRequestId 注入={} (CC AgentTool.tsx:723/:778)",
                invokingRequestId);
        }
    }

    /**
     * [IMP-M-P2-2] agent-memory 目录解析器（生成期注入 · OPD-M-38）· 对齐 CC agentMemory.ts.
     *
     * <p>由 Spring 容器（ToolRegistrationConfig.subagentExecutor）注入；测试可手动调本方法。
     * 为 null 时 buildAgentSystemPrompt 跳过 agent-memory 注入（不破坏既有调用）。
     */
    private com.nexusai.application.agent.agent.AgentMemoryDirectory agentMemoryDirectory;

    public void setAgentMemoryDirectory(com.nexusai.application.agent.agent.AgentMemoryDirectory agentMemoryDirectory) {
        this.agentMemoryDirectory = agentMemoryDirectory;
    }

    /**
     * [IMP-G4 组11-1] 注入 Subagent hard_metrics 遥测（跨域 AnalyticsTracker）· 对齐 CC logEvent
     * tengu_agent_* 事件（AgentTool.tsx/agentToolUtils.ts）。null → 事件不发射（不破坏既有调用）。
     */
    public void setAnalyticsTracker(com.nexusai.application.agent.api.AnalyticsTracker analyticsTracker) {
        this.analyticsTracker = analyticsTracker;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [IMP-G4] analyticsTracker 注入={} (CC tengu_agent_* logEvent)",
                analyticsTracker != null);
        }
    }

    /**
     * [IMP-G4 组11-1] 注入会话级 name→agentId 注册表（C7）· 对齐 CC appState.agentNameRegistry
     * （AgentTool.tsx:703-712 / SendMessageTool.ts:804）。null → 路由/待办 no-op。
     */
    public void setAgentNameRegistry(com.nexusai.application.agent.subagent.AgentNameRegistry agentNameRegistry) {
        this.agentNameRegistry = agentNameRegistry;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [IMP-G4] agentNameRegistry 注入={} (CC agentNameRegistry)",
                agentNameRegistry != null);
        }
    }

    /**
     * [IMP-G4 组11-1] 注入会话级 system/user 上下文提供者（F5）· 对齐 CC memoized getSystemContext()
     * （runAgent.ts:380-383）。null → Step 8 惰性构造会话级 provider。
     */
    public void setSystemPromptContextProvider(
            com.nexusai.application.agent.prompt.SystemPromptContextProvider systemPromptContextProvider) {
        this.systemPromptContextProvider = systemPromptContextProvider;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [IMP-G4] systemPromptContextProvider 注入={} "
                + "(CC getSystemContext memoized, runAgent.ts:380-383)",
                systemPromptContextProvider != null);
        }
    }

    /**
     * [IMP-G4 组11-1] 标记本 executor 承载 async 执行（完成遥测 is_async）· 对齐 CC
     * finalizeAgentTool metadata.isAsync（agentToolUtils.ts:342）。SubagentTool async worker /
     * resume 注入 true；sync / 降级 sync 默认 false。
     */
    public void setAsyncExecution(boolean asyncExecution) {
        this.asyncExecution = asyncExecution;
    }

    /**
     * [agentId 统一返工] 注入统一 agentId（packed UUID）· 对齐 CC AgentTool.tsx:580
     * {@code earlyAgentId} / forkedAgent.ts:448 {@code overrides?.agentId ?? createAgentId()}。
     *
     * <p>调用方：SubagentTool.executeAsync async worker 路径（exec.execute 前）注入
     * {@code agentId}（= BackgroundTask.taskId 对应的 packed UUID）→ Step 5 createSubagentContext
     * 优先用此键 → subagentCtx.agentId === taskId → agentIdHex（transcript 键）=== unpackAgentId(taskId)，
     * 前端传 taskId 即可命中 transcript（根治"执行记录找不到"）。resume 续写优先：
     * forkParams.agentIdOverride（resumeForkParams 第 7 参）在 Step 5 三元中仍胜出。
     * null = 非统一路径保持 create() 内部 generate 新 UUID 语义。
     */
    public void setAgentIdOverride(String agentIdOverride) {
        this.agentIdOverride = agentIdOverride;
    }

    /**
     * [FIX-AM REQ-M-19] 自定义 agent 解析器（生产接线 · CC AgentTool.tsx:286
     * {@code toolUseContext.options.agentDefinitions.activeAgents.find(a => a.agentType === ...)}）。
     *
     * <p>由 {@link SubagentTool} 3 个 executor 构造点注入 {@code agentRegistry::findAgent}——
     * 使自定义 memory agent（.claude/agents/*.md）真实可达 {@link #resolveAgentDefinition}，
     * 不再因仅查 {@link BuiltInAgents} 抛 AgentNotFoundException。未注入时保持旧行为
     * （仅内置），不破坏既有调用（bean 路径/测试）。
     */
    private java.util.function.Function<String, AgentDefinition> agentDefinitionResolver;

    /** [agent-observer 2026-11-15] 观察者机制（可选；未装配 → 不投递 digest）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.subagent.AgentObserverService agentObserverService;

    public void setAgentDefinitionResolver(java.util.function.Function<String, AgentDefinition> agentDefinitionResolver) {
        this.agentDefinitionResolver = agentDefinitionResolver;
    }

    /**
     * [ODF-C3] 子 Agent 附加 agents · 对齐 CC print.ts:4381-4383
     * (SDK {@code request.agents} → {@code parseAgentsFromJson(request.agents,'flagSettings')}
     * → 并入子 Agent agents 列表)。
     *
     * <p>由 SubagentTool 装配点注入（fork/subagent 请求 DTO 携带的 agents map）。
     * {@link #resolveAgentDefinition} 优先命中本 map（merge 进子 Agent registry），
     * 未命中时回退 agentDefinitionResolver / BuiltInAgents（并入而非替换）。
     *
     * @param additionalAgentDefinitions agentType → AgentDefinition（flagSettings/plugin 等来源）
     */
    public void setAdditionalAgentDefinitions(Map<String, AgentDefinition> additionalAgentDefinitions) {
        if (additionalAgentDefinitions != null) {
            this.additionalAgentDefinitions = additionalAgentDefinitions;
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] ODF-C3: 附加 agents map 注入 size={} "
                    + "(对齐 CC print.ts:4381-4383 request.agents)",
                    additionalAgentDefinitions.size());
            }
        }
    }

    /** [ODF-C3] 附加 agents map · 子 Agent registry merge 输入（对齐 CC print.ts request.agents） */
    private volatile Map<String, AgentDefinition> additionalAgentDefinitions = Map.of();

    /**
     * [ODF-C3 返工#3] 子 loop 消费 AgentOptions.agentDefinitions · 对齐 CC runAgent.ts:700-714
     * {@code context.options.agentDefinitions} + print.ts:4381-4383（SDK request.agents 并入子 Agent）。
     *
     * <p>子 ctx.options() 携带的 agents map（经 buildForkAgentOptions / 装配注入塞进
     * AgentOptions.agentDefinitions）在此并入本 executor 的 {@code additionalAgentDefinitions}
     * （子 registry 最局部解析源，resolveAgentDefinition 优先命中）—— 验收 #2 的
     * "fork/subagent DTO 携带 agents map 并经子 loop merge，子 Agent 可列出 flagSettings agent" 闭环。
     *
     * <p>并入而非替换：options 携带的 map 与已注入 additionalAgentDefinitions 并存，
     * options 同名 type 覆盖已注入（后并优先，对齐 CC agentMap.set 覆盖语义）。
     *
     * @param options fork/子 Agent 的 AgentOptions（含 agentDefinitions()；null/空 → no-op）
     */
    void mergeOptionsAgentDefinitions(AgentOptions options) {
        if (options == null) {
            return;
        }
        Map<String, AgentDefinition> carried = options.agentDefinitions();
        if (carried == null || carried.isEmpty()) {
            return;
        }
        Map<String, AgentDefinition> merged = new java.util.HashMap<>(additionalAgentDefinitions);
        merged.putAll(carried);
        this.additionalAgentDefinitions = merged;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [ODF-C3 返工#3] 子 loop 消费 options().agentDefinitions(): "
                + "并入 {} 个 agent 到子 registry (CC runAgent.ts:700-714)",
                carried.size());
        }
    }

    /**
     * P2.3: 注入 McpTransportFactory · 注入后 {@link #initializeAgentMcp(AgentDefinition, List)}
     * 走 3 参重载（真接入 tools/list + tools/call）. 未注入时回退到 2 参 stub.
     *
     * @param factory Spring 自动装配的 {@link McpTransportFactory} bean, 或测试 stub
     */
    public void setMcpTransportFactory(McpTransportFactory factory) {
        this.mcpTransportFactory = factory;
    }

    /**
     * [S5 P1 差异 3] 注入周期摘要服务 · 对齐 CC agentToolUtils.ts:543-553.
     * 注入后 + CoordinatorMode.isCoordinatorMode()=true → 子 agent loop 启动前 start summary.
     */
    public void setSummaryService(AgentSummaryService summaryService) {
        this.summaryService = summaryService;
    }

    /** [S5 P1 差异 3] 注入 CoordinatorMode · enableSummarization 判定 (CC resumeAgent.ts:250-253). */
    public void setCoordinatorMode(CoordinatorMode coordinatorMode) {
        this.coordinatorMode = coordinatorMode;
    }

    /**
     * [prompt-align UP-01] 注入提示词对齐门控读源 · 读 settings.coordinator_mode_enabled（DB 实时）。
     * null → 回落 coordinatorMode.isCoordinatorMode()（feature+env 双真，默认关）。
     * 装配方 ToolRegistrationConfig.subagentExecutor 注入（batch0 resolver @Bean）。
     */
    public void setPromptAlignSettingsResolver(
            com.nexusai.application.agent.prompt.PromptAlignSettingsResolver promptAlignSettingsResolver) {
        this.promptAlignSettingsResolver = promptAlignSettingsResolver;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [UP-01] promptAlignSettingsResolver 注入={} "
                + "(coordinator 包裹门 DB 实时读源, CC attachments.ts:1085-1102)",
                promptAlignSettingsResolver != null);
        }
    }

    /**
     * [S5 P0 差异 2] 注入 plugin-only policy settings supplier · 对齐 CC runAgent.ts:118.
     * 默认 Map::of (不锁), 装配方按需注入真实 policy.
     */
    public void setPluginOnlySettingsSupplier(Supplier<Map<String, Object>> pluginOnlySettingsSupplier) {
        if (pluginOnlySettingsSupplier != null) {
            this.pluginOnlySettingsSupplier = pluginOnlySettingsSupplier;
        }
    }

    /**
     * [MCP-I-9 Q-32] 注入 MCP server 按名解析器 · 对齐 CC runAgent.ts:140-151 getMcpConfigByName.
     * string-ref spec（frontmatter 仅 name）→ 查 DB（Q-09=C 唯一运行时源）。未注入 → string-ref 跳过。
     *
     * @param resolver name → Optional&lt;McpServerSpec&gt;（命中 → DB config 构 spec；未命中 → empty）
     */
    public void setMcpServerNameResolver(
            java.util.function.Function<String, java.util.Optional<AgentMcpServers.McpServerSpec>> resolver) {
        this.mcpServerNameResolver = resolver;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] Q-32 MCP server 按名解析器已注入");
        }
    }

    /** [S5 P0 差异 1] MCP tool 超时 ms · 对齐 CC getMcpToolTimeoutMs() (client.ts:224), 默认 60000. */
    @org.springframework.beans.factory.annotation.Value("${nexusai.mcp.tool-timeout-ms:60000}")
    public void setMcpToolTimeoutMs(long mcpToolTimeoutMs) {
        this.mcpToolTimeoutMs = mcpToolTimeoutMs;
    }

    /**
     * [S05] 注入 MCP elicitation 状态机（null-safe）· 对齐 CC runAgent.ts:1880
     * {@code handleElicitation} 通道。null = 不接 elicitation（测试默认）。
     */
    public void setMcpElicitationMachine(McpElicitationStateMachine machine) {
        this.mcpElicitationMachine = machine;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] 注入 McpElicitationStateMachine（{}）",
                machine != null);
        }
    }

    /**
     * P2.2: 注入 SkillContentLoader · 主要用于测试覆写 (默认 new SkillContentLoader()).
     */
    public void setSkillContentLoader(SkillContentLoader loader) {
        if (loader != null) {
            this.skillContentLoader = loader;
        }
    }

    /**
     * P1-11: 注入共享 SkillPreloader (@Component) · 对齐 CC runAgent.ts:580 共享 memoized getSkillToolCommands.
     *
     * <p>由 SubagentTool 3 个构造站点（executeSync / async Thread / 降级同步）与
     * ToolRegistrationConfig.subagentExecutor() @Bean 注入。未注入时 agent 声明 skills →
     * Step 14 fail loud（抛 IllegalStateException）。
     */
    public void setSkillPreloader(SkillPreloader preloader) {
        this.skillPreloader = preloader;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] P1-11: 注入共享 SkillPreloader");
        }
    }

    /**
     * [A1 撤外层] 注入 ToolPermissionGate · 透传给 fresh carrier（Phase 2 queryLoop）,
     * 让子 Agent 路径 StreamingToolExecutor 激活权限门 check (CC useCanUseTool.tsx:27-191 对齐).
     * null-safe: 未注入时 fresh carrier 收到 null → StreamingToolExecutor 退化为 allow.
     */
    public void setPermissionGate(ToolPermissionGate permissionGate) {
        this.permissionGate = permissionGate;
    }

    /**
     * [H7-arch Phase 5-2 P3-③] 注入 AgentLoopContextFactory · runSubagentQueryLoop 走 queryLoop 用。
     * 对齐 CC runAgent 复用 query()：隔离 ctx + base TUC availableTools=effectiveTools。
     */
    public void setContextFactory(com.nexusai.application.agent.loop.AgentLoopContextFactory contextFactory) {
        this.contextFactory = contextFactory;
    }

    /**
     * [A1 撤外层] 注入 InputSanitizer · 透传给 fresh carrier（Phase 2 queryLoop）.
     * null-safe: 未注入时 StreamingToolExecutor 跳过字段剥离.
     */
    public void setInputSanitizer(InputSanitizer inputSanitizer) {
        this.inputSanitizer = inputSanitizer;
    }

    /**
     * [A1 撤外层] 注入 ToolInputValidator · 透传给 fresh carrier（Phase 2 queryLoop）.
     * null-safe: 未注入时 StreamingToolExecutor 跳过 schema + validateInput 校验.
     */
    public void setInputValidator(ToolInputValidator inputValidator) {
        this.inputValidator = inputValidator;
    }

    /**
     * [ALI-3] 注入 Telemetry · 透传给 AgentTurnExecutor.MultiTurnRequest →
     * executeAgentTurn → StreamingToolExecutor.setTelemetry. 子 Agent 路径
     * telemetry 短路修复 (之前只注入 inputSanitizer/inputValidator 2 个).
     */
    public void setTelemetry(Telemetry telemetry) {
        this.telemetry = telemetry;
    }

    /**
     * [ALI-3] transcript classifier 开关 · 透传 → StreamingToolExecutor.
     * 关闭状态下 PermissionDenied retry hook 早返 (LlmAgentLoop:4020-4031 三件套).
     */
    @org.springframework.beans.factory.annotation.Value("${nexusai.classifier.transcript.enabled:true}")
    public void setTranscriptClassifierEnabled(boolean transcriptClassifierEnabled) {
        this.transcriptClassifierEnabled = transcriptClassifierEnabled;
    }

    /**
     * [IMP-SUB-25 D-3] 注入 handoff 安全分类器 · 装配方（SubagentTool 构造点 /
     * ToolRegistrationConfig bean）注入；测试可手动调用。null = 未接线 → handoff
     * 分类跳过（对齐 PermissionPipeline:394 分类器不可用跳过约定）。
     *
     * @param yoloClassifier handoff 分类器（可为 null）
     */
    public void setYoloClassifier(YoloClassifier yoloClassifier) {
        this.yoloClassifier = yoloClassifier;
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类器注入={} (CC agentToolUtils.ts:389)",
                yoloClassifier != null ? yoloClassifier.getClass().getSimpleName() : null);
        }
    }

    /**
     * [ALI-3] deferred context modifier 模式 · 主路径统一开启 (CC
     * toolOrchestration.ts:30-62 queuedContextModifiers 按 add 顺序提交).
     * 子 Agent 路径之前按完成顺序提交 → prompt cache 风险.
     */
    public void setDeferContextModifier(boolean deferContextModifier) {
        this.deferContextModifier = deferContextModifier;
    }

    // [S3-4 决策 B] setSubagentExecutionContext 已删除:
    //   subagentAgentOptions / subagentAssistantMessage 是 S1/S2 落地的 WRITE-ONLY 死线
    //   (grep 自验: 两字段仅 setter 写入, 全文件无读取点). 父 thinkingConfig 改走
    //   ForkPathParams.parentThinkingConfig (S3-6 决策 B: SubagentTool.buildForkParams 从
    //   agentOptions.thinkingConfig() 直带, 绕开 LlmAgentLoop.buildSubagentAgentOptions 硬编码 null);
    //   assistantMessage 由 ForkPathParams.assistantMessage 承载. SubagentTool 3 个调用点已同步移除.

    private static boolean isForkAgentType(String agentType) {
        return "fork".equalsIgnoreCase(agentType);
    }

    /** [P0-D2] settings 单例行 id（同 {@code SubagentTool:241} / {@code ModelConfigResolver:44}）。 */
    private static final int SETTINGS_SINGLETON_ID = 1;

    /**
     * [P0-D1] 有效 ProviderConfig · 逻辑与 {@code SubagentTool:1497-1508 effectiveProviderConfig}
     * <b>逐字同构</b>（同一语义的单一来源，见该类 javadoc）。
     *
     * <p>解析顺序：装配期显式注入的 {@link #providerConfig}（非 null → 原样返回，<b>零行为变化</b>）
     * → 按 model 运行时解析（{@link com.nexusai.infra.llm.ModelConfigResolver#resolve}，与
     * {@code ChatService.buildConfigForModel} 同源）→ 都不可用 → {@code null}（由
     * {@code LlmProviderFactory:48-50} 落 mock 兜底，<b>不在此处构造 mock</b>）。
     *
     * <p><b>为何在 SubagentExecutor 内解析（而不是让三个调用方各自传）</b>：三条受害路径
     * （队友 / fork 技能 / workflow worker）共用<b>同一个 Spring 单例 bean</b>，调用方无从预知
     * per-call 模型；把解析下沉到本类 ⇒ 一处修、三条路径同时修好，且未来任何新的
     * {@code new SubagentExecutor(...)} / 复用本 bean 的调用点<b>默认安全</b>。
     *
     * @param effectiveModel 本子代理生效模型名（{@link #resolveEffectiveModel} 产物，可能 null/blank）
     * @return 有效 ProviderConfig；不可用 → null（调用方/工厂落 mock）
     */
    ProviderConfig effectiveProviderConfig(String effectiveModel) {
        if (providerConfig != null) {
            return providerConfig;
        }
        if (modelConfigResolver != null && effectiveModel != null && !effectiveModel.isBlank()) {
            com.nexusai.infra.llm.ModelConfigResolver.ResolvedModel resolved =
                modelConfigResolver.resolve(effectiveModel);
            if (resolved != null) {
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] [P0-D1] provider 运行时解析命中: model={} providerType={} "
                        + "（SubagentTool.effectiveProviderConfig 同源）",
                        effectiveModel, resolved.providerType());
                }
                return resolved.config();
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [P0-D1] provider 解析不可用: providerConfig={} resolver={} model={} "
                + "→ 返回 null（LlmProviderFactory 落 mock 兜底，不构造 mock）",
                providerConfig != null, modelConfigResolver != null, effectiveModel);
        }
        return null;
    }

    /**
     * [P0-D2] 子代理 effective model 解析 · 对齐 CC {@code getAgentModel}
     * （{@code utils/model/agent.ts:37-95}），与 {@code SubagentTool:2720 getAgentModel} 走
     * <b>同一条</b> {@link com.nexusai.application.agent.subagent.AgentModelResolver} 解析链。
     *
     * <p><b>WHY（修「字面量 gpt-4 兜底」）</b>：旧实现 =
     * {@code modelOverride != null ? modelOverride : agentDefinition.model().orElse(fallbackModelName)}，
     * 其中 {@code fallbackModelName} 是装配期字面量 {@code "gpt-4"}
     * （{@code ToolRegistrationConfig.subagentExecutor @Bean} 第 6 实参）。队友的 agentDefinition 是
     * {@code BuiltInAgents.GENERAL_PURPOSE_AGENT}（{@code BuiltInAgents:490-497} 未设 model ⇒
     * {@code model()} 为 {@code Optional.empty}）⇒ 落 {@code "gpt-4"}；而
     * {@code ModelConfigResolver.resolve} 是 <b>DB {@code models.name} 精确匹配</b>，库里没有
     * {@code gpt-4} 行 ⇒ 解析 null ⇒ <b>即便 provider 解析（P0-D1）修好也仍静默落 mock</b>。
     *
     * <p>解析链（{@code AgentModelResolver.resolveWithEnv} 实现，本方法只负责供料）：
     * <ol>
     *   <li>{@code modelOverride}（显式指定，最优先）—— 在调用点短路，不进本方法</li>
     *   <li>{@code settings.subagent_model_name}（DB 默认子代理模型；与 SubagentTool 同源）</li>
     *   <li>{@code CLAUDE_CODE_SUBAGENT_MODEL} env</li>
     *   <li>{@code agentDefinition.model() ?? 'inherit'} → {@code 'inherit'} 取
     *       <b>父线程当前模型</b>（CC {@code toolUseContext.options.mainLoopModel} 语义）</li>
     * </ol>
     * 全部不可用 → 回落 {@link #fallbackModelName}，但<b>必须告警</b>（旧实现是静默的；静默 =
     * 「模型以为用了 X、实际落 mock」的不可见失败）。
     *
     * @param agentDefinition 解析后的 agent 定义（model 可空 = CC 'inherit'）
     * @param permissionMode  父当前权限模式（供 'inherit' 的 plan 模式升级判断，可空）
     * @param parentTucOverride per-call 父 TUC 覆盖（fork 技能路径）；null → 回落构造器级字段
     * @return 生效模型名（恒非 null：最终回落 {@link #fallbackModelName}）
     */
    String resolveEffectiveModel(AgentDefinition agentDefinition, PermissionMode permissionMode,
                                 ToolUseContext parentTucOverride) {
        String resolved = com.nexusai.application.agent.subagent.AgentModelResolver.resolve(
            agentDefinition.model().orElse(null),
            parentModelName(parentTucOverride),
            null,   // toolSpecifiedModel：modelOverride 已在调用点短路（保持既有优先级，零行为变化）
            permissionMode == null ? null : permissionMode.name(),
            settingsSubagentModelId());
        if (resolved != null && !resolved.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [P0-D2] effective model 解析: type={} agentModel={} parentModel={} "
                    + "→ {}（CC getAgentModel, agent.ts:37-95）",
                    agentDefinition.agentType(), agentDefinition.model().orElse(null),
                    parentModelName(parentTucOverride), resolved);
            }
            return resolved;
        }
        log.warn("[SubagentExecutor] [P0-D2] effective model 全链不可解析（settings.subagent_model_name / "
            + "CLAUDE_CODE_SUBAGENT_MODEL / 父线程模型 均空）: type={} agentModel={} parentModel={} "
            + "→ 回落装配兜底 '{}'（该名可能不在 DB models.name ⇒ 下游 provider 解析落 mock；"
            + "这是<b>告警</b>而非静默，需要时请配置 settings.subagent_model_name）",
            agentDefinition.agentType(), agentDefinition.model().orElse(null),
            parentModelName(parentTucOverride), fallbackModelName);
        return fallbackModelName;
    }

    /**
     * 父线程当前模型名（CC {@code toolUseContext.options.mainLoopModel} 语义）。
     *
     * <p>来源 = {@link ToolUseContext#effectiveModelName()}（本仓 ToolUseContext:164 的
     * 「当前 turn 有效模型名」字段，Java 扩展，语义对齐 CC options.mainLoopModel）。
     * per-call 覆盖（fork 技能）优先于构造器级 {@code parentToolUseContext}；两者皆无
     * （队友 / workflow 等 standalone 路径）→ null ⇒ 解析链的 'inherit' 腿自行处理。
     */
    private String parentModelName(ToolUseContext parentTucOverride) {
        ToolUseContext tuc = parentTucOverride != null ? parentTucOverride : parentToolUseContext;
        if (tuc == null) {
            return null;
        }
        String m = tuc.effectiveModelName();
        return (m != null && !m.isBlank()) ? m : null;
    }

    /**
     * settings.subagent_model_name（DB 默认子代理模型）· 与 {@code SubagentTool:2754-2772
     * settingsSubagentModelId} 同语义。
     *
     * <p>未注入（测试/手动直构）/ 读取异常 → null（吞并，不向上传播进 async 线程）。
     */
    private String settingsSubagentModelId() {
        try {
            if (settingsMapper == null) {
                return null;
            }
            com.nexusai.repository.settings.entity.SettingsRecord s =
                settingsMapper.selectOneById(SETTINGS_SINGLETON_ID);
            String subagentRaw = s != null ? s.getSubagentModelName() : null;
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] settings.subagentModelName 读取: {}（[P0-D2] DB 优先）", subagentRaw);
            }
            return subagentRaw;
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] settings.subagentModelName 读取异常，回落 null: {}", e.toString());
            }
            return null;
        }
    }

    /**
     * 执行子 Agent · 22 步流程（对齐 CC runAgent.ts:248-860）
     *
     * @param prompt        用户提示
     * @param subagentType  子 Agent 类型名
     * @param modelOverride 模型覆盖（null = 使用 AgentDefinition 的 model 或 fallback）
     * @param forkParams    fork 缓存共享参数（非 fork path 传 null）· 对齐 CC runAgent.ts:249-269
     *                      runAgentParams 的 fork path 专属字段 (assistantMessage / forkContextMessages /
     *                      forkParentSystemPrompt / parentThinkingConfig). null = 非 fork path
     *                      (向后兼容 executeForkedSkill / SubagentTool 非 fork 调用点).
     * @return 最终结论文本
     */
    public SubagentResult execute(String prompt, String subagentType, String modelOverride,
                                  ForkPathParams forkParams) {
        // 决策 2: 非流式保留 — 阻塞委托 executeStreaming, sink=null (不逐消息回调).
        //   现有阻塞调用方 (executeForkedSkill / SubagentTool) 契约不变.
        return executeStreaming(prompt, subagentType, modelOverride, forkParams, null);
    }

    /**
     * 子 Agent 流式执行 · 对齐 CC {@code runAgent.ts:248} {@code AsyncGenerator<Message, void>}
     * (决策 2 主目标).
     *
     * <p>逐消息回调 {@code messageSink} · 对齐 CC {@code runAgent.ts:748-806} for-await yield 分发:
     * message_start stream_event 丢弃 / attachment 直接 accept / recordable 消息 accept.
     * [S4-1] 消息经 {@link AgentState#setAppendListener} mid-flight 单点武装 — {@code appendMessage}
     * 是唯一消息 append 通道, 回调在 append 后同步触发 (实时转录 + 逐消息 emit + lastRecordedUuid
     * 维护), 首消息早于终态, 与 CC for-await 逐消息 yield 语义一致 (LlmAgentLoop 零改动).
     *
     * @param prompt        用户提示
     * @param subagentType  子 Agent 类型名
     * @param modelOverride 模型覆盖 (null = 使用 AgentDefinition 的 model 或 fallback)
     * @param forkParams    fork 缓存共享参数 (非 fork path 传 null)
     * @param messageSink   逐消息回调 (null = 非流式, {@link #execute} 委托路径)
     * @return 终态 SubagentResult (含 usage/totalTokens)
     */
    public SubagentResult executeStreaming(String prompt, String subagentType, String modelOverride,
                                           ForkPathParams forkParams, Consumer<SubagentMessage> messageSink) {
        // [P0-1][P1-18] 内部 9 参重载: effortOverride=null + parentTucOverride=null + forkAllowedTools=null
        //   + abortControllerOverride=null + querySourceOverride=null + worktreePathOverride=null (标准路径行为不变)
        return executeStreaming(prompt, subagentType, modelOverride, forkParams, messageSink,
            null, null, null, null, null, null, null, null);
    }

    /**
     * W8-02 REWORK (GAP-6): 流式执行 + 显式 work abortController 覆盖 · 对齐 CC inProcessRunner.ts:1197
     * {@code override: { abortController: currentWorkAbortController }} —— teammate 每轮 Escape 只停本轮
     * 不杀队友（lifecycle abortController 仍 kill 整个 teammate）。
     *
     * @param abortControllerOverride 本轮 work abort 覆盖（teammate currentWorkAbortController 经桥传入）;
     *                                null = 标准决策（isAsync → 独立 new / 否则父引用，CC runAgent.ts:520-528）
     */
    public SubagentResult executeStreaming(String prompt, String subagentType, String modelOverride,
                                           ForkPathParams forkParams, Consumer<SubagentMessage> messageSink,
                                           AbortController abortControllerOverride) {
        return executeStreaming(prompt, subagentType, modelOverride, forkParams, messageSink,
            null, null, null, abortControllerOverride, null, null, null, null);
    }

    /**
     * [Fix-D4] 流式执行 + querySource 覆盖 · CC original: claudeCodeBackend.ts:304
     * {@code querySource: toolUseContext.options.querySource ?? 'workflow'}。
     *
     * <p>workflow 后端（ClaudeCodeBackendAdapter）委托 runAgent 时传 {@code 'workflow'} 语义
     * （CC :304 默认值）：workflow 子代理 querySource 恒 'workflow'，persist gate
     * （query.ts:376-378）不命中（非 agent:/repl_main_thread 前缀）→ content replacement
     * 不持久化。null = 标准派生（{@link #resolveQuerySource}：fork → FORK / 非 fork →
     * agentDefinition.querySourceForAgent()）。
     *
     * @param querySourceOverride workflow 语义 querySource（'workflow'）; null = 标准派生
     */
    public SubagentResult executeStreaming(String prompt, String subagentType, String modelOverride,
                                           ForkPathParams forkParams, Consumer<SubagentMessage> messageSink,
                                           AbortController abortControllerOverride, String querySourceOverride) {
        return executeStreaming(prompt, subagentType, modelOverride, forkParams, messageSink,
            null, null, null, abortControllerOverride, querySourceOverride, null, null, null);
    }

    /**
     * [Fix-D1] 流式执行 + 预创建隔离 worktree 路径透传 · CC original: {@code override.worktreePath}
     * (claudeCodeBackend.ts:311) + {@code runWithCwdOverride}（:235-240，utils/cwd.ts）。
     *
     * <p><b>WHY（规则 3 · 严格对齐 CC）</b>：workflow adapter（ClaudeCodeBackendAdapter）经
     * {@code AgentWorktreeManager} 预创建 {@code wf_<sha256>} 隔离 worktree（fail-closed，建树失败 →
     * dead{worktree-failed}，CC claudeCodeBackend.ts:227-233），本参数把 worktree 路径透传至
     * Step 18 作为子 agent effectiveCwd。工作目录铁律：该路径走 Step 18 {@code withEffectiveCwd} 派生
     * 子 ToolUseContext，是子 Agent 工具链看到有效 cwd 的唯一入口（对齐 CC runWithCwdOverride 等价面）。
     * <b>不触发内部 {@code createAgentWorktree}</b>（否则会按 fork slug 再建一个且 fail-open，
     * 与 wf_&lt;sha256&gt; fail-closed 语义互斥）。null = 标准路径（按 effectiveIsolation 内部决策）。
     *
     * @param abortControllerOverride 本轮 work abort 覆盖（teammate currentWorkAbortController 经桥传入）;
     *                                null = 标准决策（isAsync → 独立 new / 否则父引用，CC runAgent.ts:520-528）
     * @param querySourceOverride     workflow 语义 querySource（'workflow'）; null = 标准派生
     * @param worktreePathOverride    workflow adapter 预创建隔离 worktree 绝对路径（Fix-D1）；null = 标准路径
     */
    public SubagentResult executeStreaming(String prompt, String subagentType, String modelOverride,
                                           ForkPathParams forkParams, Consumer<SubagentMessage> messageSink,
                                           AbortController abortControllerOverride, String querySourceOverride,
                                           String worktreePathOverride) {
        return executeStreaming(prompt, subagentType, modelOverride, forkParams, messageSink,
            null, null, null, abortControllerOverride, querySourceOverride, worktreePathOverride, null, null);
    }

    /**
     * [S1-T2b] <b>teammate 路径入口</b>：流式执行 + 显式 teammate 身份（per-call，非可变字段）。
     *
     * <p><b>WHY 是「命名入口」而不是 {@code executeStreaming} 的又一个重载（T1 实证）</b>：
     * 本方法原为 7 参 {@code executeStreaming(..., AbortController, TeammateIdentity)} 重载；
     * T1 需要再加一个 per-call 形参（{@code parentTucOverride}）⇒ 变成 8 参 ⇒ 与既有 8 参重载
     * {@code executeStreaming(..., AbortController, String querySource, String worktreePath)}
     * <b>同 arity 且尾参均为引用类型</b> ⇒ 既有 matcher 调用点直接编译不过（实测：
     * {@code ClaudeCodeBackendAdapterTest:236/:304} 的
     * {@code executeStreaming(any(), any(), any(), isNull(), any(), any(), eq("workflow"), any())}
     * 报「对 executeStreaming 的引用不明确」）。⇒ 改用命名入口（对齐本类既有命名入口先例
     * {@link #executeForkedSkill}），调用点唯一且形参可读（无需与 8 参重载比位置）。
     *
     * <p><b>WHY 用 per-call 形参而不是 setter/字段</b>：{@code SubagentExecutor} 是 Spring
     * 单例 bean（{@code ToolRegistrationConfig.subagentExecutor @Bean}），多个会话 / 多个 teammate
     * 共享同一实例 —— 任何「per-teammate 可变字段」都会变成跨会话身份槽（本批正在消灭的形态，
     * 用户铁律：会话态一律显式传参）。本类既有 per-call 覆写先例：{@code abortControllerOverride}
     * / {@code querySourceOverride} / {@code worktreePathOverride}。
     *
     * <p>身份消费点（均在工具执行池线程 / 派生线程上读 TUC，不读 ThreadLocal）：
     * {@code CronCreateTool} durable 禁止规则 / {@code CronDeleteTool}·{@code CronListTool} 所有权 /
     * {@code SendMessageTool} sender 派生 / {@code TaskUpdateTool} completed 提醒 /
     * {@code AgentLoopContext.maybeInjectTeammateMailbox} 门控 3 / {@code SubagentTool} CC:272-278 守卫。
     *
     * @param teammateIdentityOverride 本 teammate 的身份；null = 非 teammate（普通 Agent-tool
     *                                 子代理 / workflow / hook agent 路径）
     * @param parentTucOverride        [T1 · 消除 no-session] 本 teammate 的 <b>Leader 归属父 TUC</b>
     *                                 （sessionId + effectiveCwd 由 SpawnInProcess 物化）。非 null ⇒
     *                                 Step 5 走 {@code createSubagentContext.create(parent, overrides)}
     *                                 的 <b>hasParent 分支</b>，sessionId/effectiveCwd 从 Leader 继承
     *                                 （对齐 CCB inProcessRunner.ts:1197-1200 复用 Leader toolUseContext）；
     *                                 null = 无法取得 Leader 归属 ⇒ 保持原 standalone 降级（NO_SESSION 哨兵）。
     */
    public SubagentResult executeTeammateTurn(String prompt, String subagentType, String modelOverride,
                                              ForkPathParams forkParams, Consumer<SubagentMessage> messageSink,
                                              AbortController abortControllerOverride,
                                              ToolUseContext parentTucOverride,
                                              com.nexusai.application.agent.team.TeammateIdentity teammateIdentityOverride,
                                              String effortOverride,
                                              PermissionMode permissionModeOverride) {
        return executeStreaming(prompt, subagentType, modelOverride, forkParams, messageSink,
            effortOverride, parentTucOverride, null, abortControllerOverride, null, null,
            teammateIdentityOverride, permissionModeOverride);
    }

    /**
     * [P0-1] 流式执行内部重载 · 追加 3 个 SkillTool fork 专属覆写.
     *
     * <p>与 5 参公开方法同 22 步流程, 差异:
     * <ul>
     *   <li>{@code effortOverride}: fork skill effort 合并 · 对齐 CC SkillTool.ts:208-212
     *       {@code agentDefinition = command.effort !== undefined ? {...baseAgent, effort: command.effort} : baseAgent}</li>
     *   <li>{@code parentTucOverride}: per-call 父 ToolUseContext · 对齐 CC SkillTool.ts:226-229
     *       runAgent toolUseContext: {@code {...context, getAppState: modifiedGetAppState}}.
     *       覆盖构造器级 {@link #parentToolUseContext} (bean 单例无法 per-call 注入), 供 fork 子代理
     *       继承父 agentId/sessionId/availableTools.</li>
     *   <li>{@code forkAllowedTools}: fork skill allowedTools · [P1-18] fork 工具授权核心落点, 经
     *       {@link #createForkGetAppStateWithAllowedTools} 包装 fork 子代理 getAppState, 使
     *       AgentLoopContext.mergeAppStateCommandRules 逐轮把技能工具并入子代理 permCtx
     *       (对齐 CC SkillTool.ts:227 modifiedGetAppState + forkedAgent.ts:147-171).
     *       null/空 = 不包装 (标准路径行为不变).</li>
     * </ul>
     */
    private SubagentResult executeStreaming(String prompt, String subagentType, String modelOverride,
                                            ForkPathParams forkParams, Consumer<SubagentMessage> messageSink,
                                            String effortOverride, ToolUseContext parentTucOverride,
                                            List<String> forkAllowedTools, AbortController abortControllerOverride,
                                            String querySourceOverride, String worktreePathOverride,
                                            com.nexusai.application.agent.team.TeammateIdentity teammateIdentityOverride,
                                            PermissionMode permissionModeOverride) {
        // s06 P1-2 修补: 真实 metrics — durationMs 通过本地变量注入 SubagentResult
        long startMs = System.currentTimeMillis();

        // ── [fail-loud · 2026-09-22 用户裁定] 「携带 teammateIdentity 但没走父 TUC 通道」⇒ 直接报错 ──
        // WHY（改前形态 · 已读码复核）: 本方法末尾的 Step 5 是**唯一**决定 teammate 执行 TUC 走
        //   hasParent 分支（继承 Leader sessionId/effectiveCwd）还是 standalone 分支
        //   （sessionId 置 SessionKeys.NO_SESSION 哨兵）的点，判据就是下面这个 effectiveParentTuc。
        //   改前 teammate 路径若拿到 null 父 TUC（例如新入口忘了传 / setLeaderParentTuc 未调用），
        //   这里**静默**降级：teammate 的 transcript/cwd/权限/file-history/hook 全挂 no-session 幻影键，
        //   且「批准后写进 Leader 会话列的授权」在下一轮**读不回来**（子代理路径不加载会话列，
        //   见 AgentLoopContext.mergeAppStatePermissionRules 的 getAppState 通道）—— e2e 反向实验已实证：
        //   该形态不抛、静默降级、授权被丢弃。用户裁定：「将来若出现『携带 teammateIdentity 但没走
        //   父 TUC 通道』的新路径**直接报错**」。
        // 判据语义（边界）:
        //   ① teammateIdentityOverride != null = 「这是 teammate 这条路」——teammate 是**会话内**概念
        //      （team lead + teammate 同属一个 Leader 会话，对齐 CC 一进程=一会话：CC/CCB 的 teammate
        //      直接复用 Leader 的 toolUseContext，inProcessRunner.ts:892-902/:1197-1200）
        //      ⇒ 「teammate 无父 TUC」在结构上就是错的，不存在合法形态。
        //   ② effectiveParentTuc == null = 「真会走到 no-session 哨兵那一步」（不是「参数没传」
        //      这种中间态，而是将要发生的行为本身）。per-call 通道优先、否则构造器级
        //      （与 Step 5 同一表达式 —— 本方法只算这一次，Step 5 复用该值，⛔ 不两处各算一次）。
        //   ③ 合法降级路径（identity == null）**不受影响**：普通 Agent-tool 子代理 / workflow worker /
        //      hook agent / 入站 MCP 的 standalone 无父场景仍照旧走 NO_SESSION 哨兵 + 命名出口
        //      —— 本断言只拦「teammate 这条路」，即任务书要求的边界。
        // ⛔ 位置选在本方法（12 参私有总入口）而非 executeTeammateTurn：本方法是**所有**
        //   teammateIdentity 注入路径的唯一汇聚点（executeTeammateTurn 只是当前唯一的生产入口；
        //   将来新入口若带 identity 直调本方法，本断言仍然生效）。⛔ 不放进 createSubagentContext.create：
        //   那里只有 (parent, overrides) 通用语义，**没有 teammate 概念**，塞进去会污染通用合同
        //   并让「合法无父」的通用路径跟着抛。
        ToolUseContext effectiveParentTuc =
            parentTucOverride != null ? parentTucOverride : parentToolUseContext;
        if (teammateWithoutParentTuc(teammateIdentityOverride, effectiveParentTuc)) {
            throw new com.nexusai.application.agent.team.MissingLeaderSessionException(
                "SubagentExecutor.executeStreaming（teammate 执行入口 · 父 TUC 断言）",
                "teammate 执行 TUC 的 Leader 归属父 TUC（内含 Leader sessionId；由 SpawnInProcess."
                    + "spawnInProcessTeammate 物化并经 AutonomousAgentLoop.setLeaderParentTuc 透传）",
                "teammateIdentity 非 null（agentId=" + teammateIdentityOverride.agentId()
                    + "，parentSessionId=" + teammateIdentityOverride.parentSessionId()
                    + "）但 effectiveParentTuc == null（per-call parentTucOverride=null 且构造器级 "
                    + "parentToolUseContext=null）⇒ 原本会静默降级到 standalone 分支："
                    + "sessionId 置 SessionKeys.NO_SESSION 哨兵、授权在下一轮读不回来",
                "由 teammate 的启动方显式提供父 TUC：AutonomousAgentLoop.leaderParentTuc "
                    + "（SpawnInProcess.setLeaderParentTuc 注入）/ 或 executeTeammateTurn 的 "
                    + "parentTucOverride 实参；⛔ 不得让 teammate 落到 standalone/no-session 形态");
        }

        // ── Step 1: 解析 AgentDefinition ──
        String effectiveType = subagentType != null ? subagentType : BuiltInAgents.GENERAL_PURPOSE;
        AgentDefinition agentDefinition = resolveAgentDefinition(effectiveType);
        // [P0-1 + C-31] effort 合并 · 对齐 CC SkillTool.ts:208-212: skill.effort 非空 →
        //   agentDefinition 携带 effort. [C-31] 消费点已打通: runSubagentQueryLoop 子 AgentState
        //   注入 agentDefinition.effort → LlmAgentLoop ModelRequest 构造读 state.effortValue →
        //   ModelCaller → AnthropicSdkProvider buildMessageParams (output_config.effort + beta header,
        //   claude.ts:1458)。merge 从数据形态变为真实 LLM 应用。
        if (effortOverride != null && !effortOverride.isBlank()) {
            AgentDefinition merged = withEffort(agentDefinition, effortOverride);
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [P0-1] effort 合并: type='{}' effort='{}' (CC SkillTool.ts:208-212)",
                        effectiveType, effortOverride);
            }
            agentDefinition = merged;
        }
        if (agentDefinition == null) {
            // s31 R-P1-7: 抛 AgentNotFoundException 替代静默 fallback general-purpose.
            //   对齐 CC AgentTool.tsx:345-353 (区分 not found vs denied).
            //   之前审计偏差: 静默 fallback → 模型以为指定了 X 实则跑通用, 不一致.
            //   现在: 显式抛 AgentNotFoundException, 外层 SubagentTool.executeSync 捕获
            //   后转 ToolResult.error 返回父 Agent, 模型可调整策略.
            // [external-agent 2026-11-04] 「可用列表」必须取**本会话 registry 全量**（含自定义 md /
            //   外部运行时 agent）。原实现只列 BuiltInAgents ⇒ 外部 agent 明明注册了，报错却说它不存在，
            //   模型会被误导成「这个类型根本没做」。
            String availableList = availableAgentTypesFor(effectiveType);
            log.warn("[SubagentExecutor] Agent type '{}' 未找到 — 抛出 AgentNotFoundException, "
                    + "可用: {}", effectiveType, availableList);
            throw new AgentNotFoundException("Agent type '" + effectiveType + "' 未找到。"
                    + "可用 Agent types: " + availableList);
        }

        // ── [KB 内置 Agent 对齐] quick-answer 模式不得当 ReAct 子代理执行 ──
        // 源站 Semantic：agent_mode=quick-answer 由固定 RAG 流水线承载（本仓 KbQaPipeline），
        // 不是 ReAct 工具循环。若把它当子代理跑，会出现两种错：
        //   ① 它声明 0 工具，ReAct 会一直「无工具可用」地空转；
        //   ② 它的人格是「依据参考材料作答」的 RAG 人格，没有检索工具就拿不到材料。
        // ⇒ 在分派点显式拒绝，并告诉模型该走哪条路。
        String kbAgentMode = agentDefinition.agentMode().orElse(null);
        if (com.nexusai.kb.agent.KbBuiltInAgentDefs.MODE_QUICK_ANSWER.equals(kbAgentMode)) {
            log.warn("[SubagentExecutor] 拒绝把 quick-answer agent 当作子代理执行 type={} "
                + "（应走 KbQaPipeline 的 RAG 流水线）", effectiveType);
            throw new IllegalStateException("Agent '" + effectiveType
                + "' 是快速问答模式（quick-answer），不使用工具、不能作为子代理执行。"
                + " 知识库问答请走问答链（POST /api/v1/knowledge-chat/{sessionId}）；"
                + " 需要多步检索与工具调用请改用 builtin-smart-reasoning 等 smart-reasoning 模式的 agent。");
        }

        // ── [external-agent 2026-11-04] 外部 CLI 运行时分支 ──
        //   WHY 在 Step 2 之前分叉：Step 2–19 全部服务于**进程内 LLM 循环**
        //   （工具白名单 / hooks / MCP / worktree / systemPrompt 装配），对外部进程毫无意义。
        //   外部路径自带 agentId / transcript / 三态结果，对外形态与进程内子代理一致
        //   ⇒ 右栏面板、SubagentController 两个端点、历史回看零改动。
        if (agentDefinition instanceof AgentDefinition.ExternalAgentDefinition externalDef) {
            String parentSessionId = (effectiveParentTuc != null && effectiveParentTuc.sessionId() != null
                    && !com.nexusai.common.SessionKeys.NO_SESSION.equals(effectiveParentTuc.sessionId()))
                    ? effectiveParentTuc.sessionId()
                    : null;
            if (parentSessionId == null) {
                log.warn("[SubagentExecutor] 外部运行时子代理无父会话（{}=null）→ transcript 无落盘根，"
                        + "右栏不可见。type={}", "effectiveParentTuc.sessionId", effectiveType);
            }
            // 工作目录：外部 CLI 必须在**父会话的项目根**里跑，否则它读不到仓库、
            // 写产物也落到进程 user.dir（真机上表现为「文件找不着」）。
            java.nio.file.Path externalCwd = null;
            if (effectiveParentTuc != null && effectiveParentTuc.effectiveCwd() != null) {
                externalCwd = effectiveParentTuc.effectiveCwd();
            }

            // ── [ACP 运行时 2026-11-23] ACP 分叉必须在 tryResolve 之前 ──
            // WHY：tryResolve 只认 ExternalRuntimeCatalog 的 4 个预设；runtime=acp 会命中
            //   「未知的外部运行时」不可用分支 → 下面 :2016-2026 静默回落内置 general-purpose，
            //   用户看到的是内置子代理在答。ACP 是 JSON-RPC 长连接，argv 模板 / streamFormat
            //   都不适用，故独立 runner + 独立规格（AcpRuntimeSpec）。
            if ("acp".equalsIgnoreCase(externalDef.runtime())) {
                // [acp-identity 2026-11-29] 与外部运行时分支同一条规则：async 路径必须用
                //   SubagentTool 注入的 agentIdOverride（=taskId/注册名），否则 ACP 自铸的 id
                //   与父代理按名解析到的 taskId 不一致 ⇒ 右栏查不到 transcript、
                //   SendMessage 也命不中（2026-11-29 真机：返回 a14d…，落盘 a5f7…）。
                String acpAgentId = agentIdOverride != null && !agentIdOverride.isBlank()
                        ? agentIdOverride
                        : com.nexusai.application.agent.subagent.external.ExternalAgentRunner
                                .newAgentId();
                log.info("[SubagentExecutor] 走 ACP 运行时: type={} cwd={} agentId={} permissionGate={} parentTuc={}",
                        effectiveType, externalCwd, acpAgentId,
                        permissionGate == null ? "null" : "ok",
                        effectiveParentTuc == null ? "null" : "ok");
                return com.nexusai.application.agent.acp.AcpAgentRunner.run(
                        externalDef, prompt, modelOverride, externalCwd,
                        parentSessionId, acpAgentId,
                        descriptionForExternal(prompt, effectiveType),
                        effectiveParentTuc, permissionGate);
            }

            // [简化口径 2026-11-04 用户] 「没有运行时会说明并采用默认的配置」：
            //   先探一次可用性；不可用就**回落内置 general-purpose**，并把原因写进日志。
            //   ⛔ 不在这里直接失败 —— 用户选了默认运行时但本机没装，不该让整个任务挂掉。
            var resolution = com.nexusai.application.agent.subagent.external.ExternalRuntimeSpec
                    .tryResolve(externalDef, modelOverride, externalCwd);
            if (!resolution.isAvailable()) {
                log.warn("[SubagentExecutor] 外部运行时不可用，回落内置子代理: type={} reason={}",
                        effectiveType, resolution.unavailableReason());
                // 回落：换成内置 general-purpose 继续走原有 22 步链路
                agentDefinition = BuiltInAgents.get(BuiltInAgents.GENERAL_PURPOSE);
                effectiveType = BuiltInAgents.GENERAL_PURPOSE;
                if (agentDefinition == null) {
                    throw new AgentNotFoundException(
                            "外部运行时不可用（" + resolution.unavailableReason()
                                    + "），且内置 general-purpose 也取不到");
                }
            } else {
                // [stdin-midturn 2026-11-28] 身份必须与 async 任务同一个 agentId（taskId）：
                //   旧实现自铸 newAgentId() ⇒ transcript/meta 落在 B，而父代理按名解析到的
                //   taskId=A（SubagentTool.registerAsyncAgentName）—— 右栏查不到、SendMessage
                //   到常驻会话也命不中（落到 mailbox「queued」= 假成功）。
                //   async 路径由 SubagentTool 注入统一键（setAgentIdOverride）；直调（测试/同步）
                //   仍可用 newAgentId() 兜底。
                String externalAgentId = agentIdOverride != null && !agentIdOverride.isBlank()
                        ? agentIdOverride
                        : com.nexusai.application.agent.subagent.external.ExternalAgentRunner
                                .newAgentId();
                log.info("[SubagentExecutor] 走外部运行时后端: type={} runtime={} capabilities={} agentId={} cwd={}",
                        effectiveType, externalDef.runtime(), externalDef.capabilities(),
                        externalAgentId, externalCwd);
                return com.nexusai.application.agent.subagent.external.ExternalAgentRunner.run(
                        externalDef, prompt, modelOverride, externalCwd,
                        parentSessionId, externalAgentId,
                        descriptionForExternal(prompt, effectiveType));
            }
        }

        // ── Step 2: toolPermissionContext ──
        boolean isAsync = agentDefinition.background().orElse(false);
        PermissionMode permissionMode = permissionModeOverride != null
                ? permissionModeOverride
                : resolvePermissionMode(agentDefinition);

        // ── [P0-D2] effective model ──
        //   旧实现 = modelOverride ?? agentDefinition.model() ?? fallbackModelName，其 fallbackModelName
        //   是装配期字面量 "gpt-4"（ToolRegistrationConfig.subagentExecutor @Bean 第 6 实参）。队友的
        //   agentDefinition 是 BuiltInAgents.GENERAL_PURPOSE_AGENT（BuiltInAgents:490-497 未设 model）
        //   ⇒ 落 "gpt-4"；而 ModelConfigResolver.resolve 是 DB models.name 精确匹配、库里无该行 ⇒ 解析
        //   null ⇒ 即便 provider 解析（P0-D1）修好也仍静默落 mock。现委托 resolveEffectiveModel，与
        //   SubagentTool:2720 getAgentModel 走同一条 AgentModelResolver 解析链（CC utils/model/agent.ts:37-95）。
        //   声明下移到 resolvePermissionMode 之后：仅为把父当前 permissionMode 供 'inherit' 的 plan 模式
        //   升级判断（CC agent.ts:84）；两处表达式均无副作用，语句顺序变化不影响任何行为。
        String effectiveModel = (modelOverride != null && !modelOverride.isBlank())
                ? modelOverride
                : resolveEffectiveModel(agentDefinition, permissionMode, parentTucOverride);
        // [B-2] shouldAvoidPermissionPrompts · 对齐 CC runAgent.ts:440-451 降级公式:
        //   shouldAvoidPrompts = canShowPermissionPrompts!==undefined ? !canShowPermissionPrompts
        //                       : (agentPermissionMode==='bubble' ? false : isAsync)
        //   Java AgentDefinition 无 canShowPermissionPrompts (完整透传留 P3, H9-GAP-6 已文档化)
        //   → 降级: bubble (fork) 子 agent 恒可冒泡弹窗 → false; 异步非 bubble → true (自动拒绝).
        //   修复: 旧实现 = isAsync (漏 bubble 例外) 且结果只传参不落地 (runSubagentQueryLoop 死参数).
        boolean shouldAvoidPermissionPrompts = resolveShouldAvoidPermissionPrompts(permissionMode, isAsync);

        // ── Step 3: useExactTools 决策 ──
        // 对齐 CC AgentTool.tsx:631-632: useExactTools=true 仅 fork path (CC AgentTool.tsx:323
        // isForkPath = (effectiveType==null); SubagentExecutor 收到 subagentType="fork" + forkParams 非 null).
        // useExactTools 继承父 tools/thinkingConfig/isNonInteractiveSession (runAgent.ts:500/668-669/682-683).
        boolean isForkPath = isForkAgentType(effectiveType) && forkParams != null;
        boolean useExactTools = isForkPath;
        // 零工具拒启豁免（对齐 CC 2.1.334 ft 的 !qe / Gt!==undefined）：
        //   fork 路径 = useExactTools（CC Gt 为 undefined）；
        //   teammate 每轮携带稳定 agentIdOverride（CC override.agentId），首次 spawn（resumedMessages 空）
        //   不是 resume（CC qe=recordedUuids.size>0），不得因 agentIdOverride 非空被误判为 resume 豁免。
        boolean zeroToolRefusalExempt = isForkPath
                || (forkParams != null
                    && (teammateIdentityOverride == null
                        ? (forkParams.agentIdOverride() != null || forkParams.resumedMessages() != null)
                        : (forkParams.resumedMessages() != null && !forkParams.resumedMessages().isEmpty())));

        // ── Step 4: resolveAgentTools ──
        // 条件性零工具拒启（对齐 CC 2.1.334 abs=363,553,002）：wildcard / 省略 tools / tools: [] /
        //   父池空 / MCP 补齐后非空 均放行零工具启动；只有「显式按名且一个都没识别出」在
        //   resolveAgentTools 或 Step 16（声明 mcpServers 时）拒启。
        List<Tool> resolvedTools = resolveAgentTools(agentDefinition, zeroToolRefusalExempt);

        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] Step 4: 已解析 {} 个工具: {}",
                    resolvedTools.size(),
                    resolvedTools.stream().map(Tool::name).collect(Collectors.joining(", ")));
        }

        // ── Step 5: createSubagentContext (agentId + ToolUseContext + runtime) ──
        // 对齐 CC runAgent.ts:700-714 + forkedAgent.ts:345-462
        // parentToolUseContext 非 null 时：readFileState clone / additionalWorkingDirectories 继承 / mode 继承
        // [Session B B 方案] parent + overrides 模式 · 与 CC forkedAgent.ts:345-462 object literal spread 严格同构.
        //   parentToolUseContext 为 null → create() 内部走 standalone 路径 (独立 sessionId + abort).
        //   isAsync=true 时显式传 shareSetAppState=false (CC forkedAgent.ts:410-411 async 不共享).
        ToolUseContext subagentCtx;
        // [P0-1] per-call 父 TUC 优先 (SkillTool fork 透传), 否则回退构造器级 (SubagentTool 路径)
        // [fail-loud] 本值在方法入口已算好（连同「teammate 无父 ⇒ 抛」断言，见方法开头）——
        //   ⛔ 此处不再重算，避免同一表达式两处求值后漂移。
        //   teammate 路径：断言保证 identity != null 时本值恒非 null（不会落到下面的 standalone 分支）。
        // [RES-R2] resume 二次续跑 agentId override · 对齐 CC runAgent.ts:347 override?.agentId ?
        //   override.agentId : createAgentId() + resumeAgent.ts:240 override.agentId=原 agentId。
        //   仅 resume 路径 (forkParams.agentIdOverride 非 null) 使用原键续写 transcript/metadata;
        //   null = 非 resume (标准 fork/普通执行) 保持 create() 内部 generate 新 UUID 语义。
        String resumeAgentIdOverride = forkParams != null ? forkParams.agentIdOverride() : null;
        if (effectiveParentTuc != null) {
            // [P1-18] fork 工具授权: 把 skill allowedTools 包装进子代理 getAppState ·
            //   对齐 CC forkedAgent.ts:206-209 modifiedGetAppState = createGetAppStateWithAllowedTools(
            //   context.getAppState, allowedTools) + SkillTool.ts:227 runAgent toolUseContext.getAppState.
            //   createSubagentContext.create effectiveOverrides 透传 overrides.getAppState()
            //   (createSubagentContext.java:365-377 14 字段 ctor), 子代理 TUC.getAppState() =
            //   包装函数; AgentLoopContext.mergeAppStateCommandRules 逐轮读 baseTuc.getAppState()
            //   .apply(null) 快照的 alwaysAllowRules[COMMAND] 并入 permCtx → 技能工具不被权限层阻断.
            Function<Map<String, Object>, Map<String, Object>> forkWrappedGetAppState =
                (forkAllowedTools != null && !forkAllowedTools.isEmpty())
                    ? createForkGetAppStateWithAllowedTools(effectiveParentTuc.getAppState(), forkAllowedTools,
                        effectiveParentTuc.permissionMode())
                    : null;
            if (log.isDebugEnabled() && forkWrappedGetAppState != null) {
                log.debug("[SubagentExecutor] [P1-18] fork 工具授权包装 getAppState: allowedTools={} "
                        + "(CC forkedAgent.ts:147-171)", forkAllowedTools);
            }
            // [B 返工 R-1] abortController: 对齐 CC runAgent.ts:520-528 决策层 —
            //   agentAbortController = override?.abortController
            //     ? override.abortController
            //     : isAsync ? new AbortController() : toolUseContext.abortController
            //   - OPD-TP-21: taskAbortController 注入时优先（= CC override.abortController，来自
            //     AgentTool.tsx:735 taskState.abortController → killAsyncAgent abort 直达 worker）
            //   - async: 独立 unlinked 控制器（子 Agent 独立运行, 父 abort 不级联, CC :526-527）
            //   - sync: 共享父控制器引用（父 abort 立即同步到子, CC :527-528）
            // 不再传 null 由 create() 按 hasParent 决策（旧实现无 async 分支 → async 子 agent 误共享父引用）
            // [WF-8 + OPD-TP-21] abort 覆盖决策（CC runAgent.ts:520-528 override?.abortController 胜出）：
            //   taskAbortController（OPD-TP-21 后台任务 kill 通道，优先级最高）
            //   → abortControllerOverride（GAP-6 teammate 每轮 work abort，Escape 只停本轮不杀队友）
            //   → 默认（isAsync → 独立 new / 否则父引用）
            AbortController abortOverride = taskAbortController != null
                ? taskAbortController
                : abortControllerOverride != null
                    ? abortControllerOverride
                    : (isAsync ? new AbortController() : effectiveParentTuc.abortController());
            ToolUseContext.SubagentContextOverrides overrides =
                new ToolUseContext.SubagentContextOverrides(
                    // agentId: [RES-R2] resume 续写原键 (CC resumeAgent.ts:240) 优先;
                    //   [agentId 统一返工] 非 resume → 外部注入统一 agentId
                    //   (CC forkedAgent.ts:448 overrides?.agentId ?? createAgentId() — 身份合一 taskId===agentId);
                    //   两者皆 null → create() 内部生成新 UUID (标准 sync/fork 语义不变)
                    resumeAgentIdOverride != null ? resumeAgentIdOverride : this.agentIdOverride,
                    effectiveType,                 // agentType: 子 Agent 类型 (CC :266, 449)
                    null,                          // messages: null → 从父继承 (CC :268, 446)
                    abortOverride,                 // abortController: sync=父引用 / async=独立 new (CC runAgent.ts:524-528)
                    null,                          // shareAbortController: null (abortController 已显式, CC :350-351 override 胜出)
                    null,                          // readFileState: null → 从父 clone (CC :270, 379-381)
                    null,                          // permissionContext: null → 从父继承
                    !isAsync,                      // shareSetAppState: async=false (CC :281, 410-411)
                    true,                          // shareSetResponseLength: true (CC :287, 426)
                    null,                          // criticalSystemReminder_EXPERIMENTAL: null → 从父继承
                    null,                          // contentReplacementState: null → create() 内部新建
                    null,                          // options: null → 继承父 availableTools (S7)
                    forkWrappedGetAppState,        // getAppState: [P1-18] fork 工具授权包装 (CC forkedAgent.ts:147-171)
                    null                           // requireCanUseTool: null → with() 兜底父 (S7)
                );
            if (isForkPath) {
                // 对齐 CC runAgent.ts:694 ...(useExactTools && { querySource }) + :682-683 thinkingConfig.
                // fork 子 agent 的 context.options 必须带 querySource='agent:builtin:fork'
                //   (抗 autocompact 递归守卫, 关闭 Pattern #11 bypass) + 继承父 thinkingConfig
                //   (cache key 一致) + useExactTools=true (CC AgentTool.tsx:631-632).
                // [ODF-C3] fork 子 ctx.options.agentDefinitions 携带附加 agents map
                //   (SDK request.agents 对齐 print.ts:4381-4383) — mergeOptionsAgentDefinitions 输入
                // [IMP-SUB-19 #23] 3 参 create(parent, overrides, options) 已删（options 原塞进
                //   已删除的 SubagentContext 包装 record）。fork AgentOptions 改由调用方本地持有，
                //   即时并入子 registry（对齐 CC createSubagentContext 直接返回 ToolUseContext +
                //   runAgent.ts:700-714 context.options.agentDefinitions）。
                AgentOptions forkAgentOptions = buildForkAgentOptions(forkParams, additionalAgentDefinitions);
                mergeOptionsAgentDefinitions(forkAgentOptions);
                subagentCtx = createSubagentContext.create(effectiveParentTuc, overrides);
            } else {
                subagentCtx = createSubagentContext.create(effectiveParentTuc, overrides);
            }
        } else {
            // standalone 路径 (无父 TUC) · 旧 6 参 ctor 已移除 (合并后 create 仅 2/3 参重载) —
            //   agentType 经 14 参 overrides 承载 (CC forkedAgent.ts:449 agentType 仅 override),
            //   create(parent=null, overrides) 内部走独立 sessionId + 独立 abort 的 standalone 路径.
            // OPD-TP-21: 注入 taskAbortController（如异步 worker 无父 TUC 场景），
            //   kill 通道仍可直达；null（既有路径）→ create() 内部独立 abort 语义不变。
            ToolUseContext.SubagentContextOverrides standaloneOverrides =
                new ToolUseContext.SubagentContextOverrides(
                    // [agentId 统一返工] resume 原键优先 (CC resumeAgent.ts:240), 否则外部注入统一 agentId
                    //   (CC forkedAgent.ts:448 overrides?.agentId ?? createAgentId() — taskId===agentId),
                    //   两者皆 null → create() 内部生成新 UUID (标准 sync/fork 语义不变)
                    resumeAgentIdOverride != null ? resumeAgentIdOverride : this.agentIdOverride,
                    effectiveType, null,
                    taskAbortController != null ? taskAbortController : abortControllerOverride,
                    null, null, null, null,
                    null, null, null, null, null, null);
            subagentCtx = createSubagentContext.create(null, standaloneOverrides);
        }

        ToolUseContext agentTuc = subagentCtx;
        // [agentid-cc-align] ToolUseContext.agentId 已是 CC 单一 String 形态（a+16hex）。
        String agentId = agentTuc.agentId();
        // [R3-WF-F IMP-SUB-12 返工] a+16hex 生产接线：ToolUseContext.agentId 为 packAgentId 可逆编码
        //   （S-12 桥），此处还原 CC 语义的 a+16hex（AgentTool.tsx:580 earlyAgentId / forkedAgent.ts:448
        //   createAgentId）。transcript/metadata/resume/analytics 键一律用 agentIdHex 输出。
        String agentIdHex = agentId;
        // [session-id-short] agentTuc.sessionId() 已 String（short）
        String sessionId = agentTuc.sessionId();

        log.info("[SubagentExecutor] Step 1-5: agentId={} (a+16hex={}) type={} model={} async={}",
                agentId, agentIdHex, agentDefinition.agentType(), effectiveModel, isAsync);

        // ── Step 6: transcriptSubdir ──
        // 对齐 CC runAgent.ts:351-353 setAgentTranscriptSubdir
        Path sessionDir = resolveSessionDir(sessionId);

        // ── Step 7: additionalWorkingDirectories ──
        // 对齐 CC runAgent.ts:504-506 Array.from(appState.toolPermissionContext
        //   .additionalWorkingDirectories.keys()) → 逐调用下传 getAgentSystemPrompt
        //   → enhanceSystemPromptWithEnvDetails → computeEnvInfo(modelId, dirs)。
        //   [R32-04] 旧实现此处取出 additionalWorkingDirs 却从未下传（BuiltInAgents 恒 List.of()），
        //   现转换为 keySet 列表下传 buildAgentSystemPrompt。
        Map<String, ToolUseContext.AdditionalWorkingDirectory> additionalWorkingDirs =
                agentTuc.additionalWorkingDirectories();
        List<String> additionalWorkingDirList = additionalWorkingDirs == null
                ? List.of()
                : new ArrayList<>(additionalWorkingDirs.keySet());

        // ── Step 8: resolve userContext + systemContext ──
        // 对齐 CC runAgent.ts:380-410。旧自建 env 块（## Environment / git HEAD 原始 ref 读取）
        // 已删除（DEL-SP-16，CC 子代理 systemContext 来自 memoized getSystemContext()，非自建 env 块）。
        // [IMP-G4 F5] systemContext 接 SystemPromptContextProvider.getSystemContext()（CC runAgent.ts:380-383
        //   memoized）：resolveSystemContextText() 惰性构造会话级 provider（未注入时）→ gitStatus/cacheBreaker
        //   map → "key: value" 行渲染（对齐 SystemPromptContextProvider.appendSystemContext :304-322 渲染格式）。
        // [批 4b-1] 显式传子代理会话 cwd（userContext = 会话项目根的 CLAUDE.md；原经 ThreadLocal 隐式读取）
        String userContext = userContextFor(agentDefinition, agentTuc != null && agentTuc.effectiveCwd() != null
            ? agentTuc.effectiveCwd().toString() : null);
        // [r10b · D3/D4] 会话标识显式下传（本作用域 :1692 已就绪）：兜底 provider 的 git 锚点 /
        //   CLAUDE.md 扫描根必须按本子代理会话解析，⛔ 不得用无参构造回落进程 user.dir。
        String systemContext = resolveSystemContextText(sessionId);

        // ── Step 9: agentSystemPrompt ──
        // 对齐 CC runAgent.ts:508-509: agentSystemPrompt = override?.systemPrompt ? override.systemPrompt : ...
        //   fork path 直接用父 rendered bytes (forkParentSystemPrompt) — prompt cache 共享前提,
        //   跳过 buildAgentSystemPrompt 重新构造; 非 fork path 保持 buildAgentSystemPrompt.
        //   惰性求值: CC 三元短路右侧不求值, Java 方法实参先求值 — 故包 Supplier 延迟构造,
        //   fork path 不白算 buildAgentSystemPrompt (C-7 残留清理, 对齐 CC runAgent.ts:508-509 短路语义).
        //   lambda 捕获需 effectively final: agentDefinition 在 effort 合并处 (:726) 被重新赋值,
        //   故取 final 引用供惰性构造使用.
        final AgentDefinition promptAgent = agentDefinition;
        String agentSystemPrompt = resolveForkAgentSystemPrompt(
            isForkPath, forkParams,
            () -> buildAgentSystemPrompt(isForkPath, promptAgent, resolvedTools, effectiveModel,
                additionalWorkingDirList, userContext,
                // [批 4b-1] 显式传子代理会话 cwd（agent-memory PROJECT/LOCAL 项目根；原经 ThreadLocal）
                agentTuc.effectiveCwd() != null ? agentTuc.effectiveCwd().toString() : null));
        log.info("[SubagentExecutor] Step 9: systemPrompt 长度={}", agentSystemPrompt.length());

        // ── Step 10: contextMessages + initialMessages 装配 ──
        // querySource: fork path 用常量 FORK_QUERY_SOURCE ('agent:builtin:fork' 无连字符, 对齐 CC
        //   AgentTool.tsx:332 + promptCategory.ts:23); 非 fork path 委托 AgentDefinition.querySourceForAgent()
        //   （对齐 CC promptCategory.ts:16-28 getQuerySourceForAgent: builtin → 'agent:builtin:<type>' /
        //   'agent:default', custom/plugin → 恒常量 'agent:custom'）。
        //   Pattern #11: 旧公式 'agent:'+source+':'+agentType 拼出 'agent:built-in:fork'/'agent:userSettings:<type>'
        //   与 CC 值面不符 (D13/D9 修复), 递归守卫 SubagentTool 检查 'agent:builtin:fork' (无连字符).
        //   【IMP-SUB-15 返工 R1b 死路径标注】resolveQuerySource 组合值当前只有**组合点值面**意义：
        //   AgentRunOptions.querySource (:3287) 全文件 0 读取点 (grep "agentOptions.querySource" = 空),
        //   运行时 QueryParams.querySource (:3642) 由 isForkPath 独立派生 (FORK/SUBAGENT 枚举),
        //   与本组合值无关。故非 fork 运行时 querySource 仍为聚合值 'agent:subagent'
        //   (QuerySource.java:98-101 文档化), 精确 agentType 值域复活归 IMP2-05。
        //   [Fix-D4] querySourceOverride 非空（workflow 后端委托，CC claudeCodeBackend.ts:304
        //   'workflow'）→ 优先使用 override，替代标准派生（resolveQuerySource）。override 同时
        //   经 AgentRunOptions.querySource → withQuerySourceValue 透传到 loop 发射侧。
        String querySource = querySourceOverride != null
            ? querySourceOverride
            : resolveQuerySource(isForkPath, agentDefinition);
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] Step 10: querySource={} isForkPath={} agentType={} "
                    + "querySourceOverride={} (CC promptCategory.ts:16-28 + claudeCodeBackend.ts:304)",
                querySource, isForkPath, agentDefinition.agentType(), querySourceOverride);
        }
        List<Map<String, Object>> initialMessages = new ArrayList<>();

        if (forkParams != null && forkParams.resumedMessages() != null) {
            // resume 模式 · 对齐 CC resumeAgent.ts:166-171 promptMessages + runAgent.ts:370-373:
            //   initialMessages = [...resumedMessages, createUserMessage({content: prompt})],
            //   forkContextMessages=undefined — transcript 已含父上下文切片 (含 fork 父前缀),
            //   重供会重复 tool_use ID (resumeAgent.ts:187-189 注释).
            //   三层过滤 (whitespace/orphaned-thinking/unresolved) 由 ResumeService 提前完成,
            //   此处直接透传, 不再二次 filterIncompleteToolCalls (CC resume 不跑该过滤).
            List<AgentMessage> resumed = forkParams.resumedMessages();
            initialMessages.addAll(resumedMessagesToMaps(resumed));
            // [...resumedMessages, createUserMessage({content: prompt})] — user prompt 追加在 resumed 链尾
            Map<String, Object> userPromptMsg = new LinkedHashMap<>();
            userPromptMsg.put("role", "user");
            userPromptMsg.put("content", prompt);
            initialMessages.add(userPromptMsg);
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 10: resume 模式装配 initialMessages, resumed.size={}, 尾接 user prompt (CC resumeAgent.ts:166-171)",
                        resumed == null ? 0 : resumed.size());
            }
        } else if (isForkPath) {
            // fork 缓存共享前缀 · 对齐 CC runAgent.ts:370-373:
            //   initialMessages = [...filterIncompleteToolCalls(forkContextMessages), ...promptMessages]
            //   promptMessages = buildForkedMessages(prompt, assistantMessage) (CC AgentTool.tsx:512).
            //   fork 子 agent 的 systemContext/userContext 不再独立注入 — 父的 systemContext 已含在
            //   forkParentSystemPrompt (Step 9) 字节内 (CC fork path 不 build 独立系统消息).
            initialMessages.addAll(assembleForkInitialMessages(prompt, forkParams));
        } else {
            // 非 fork path · 现有纯 user 消息装配 (systemContext + userContext + prompt)
            // 添加 systemContext 作为 system 消息（若存在）
            if (systemContext != null && !systemContext.isBlank()) {
                Map<String, Object> sysMsg = new LinkedHashMap<>();
                sysMsg.put("role", "system");
                sysMsg.put("content", systemContext);
                initialMessages.add(sysMsg);
            }

            // 添加 userContext 作为 user 消息（若存在）
            if (userContext != null && !userContext.isBlank()) {
                Map<String, Object> uctxMsg = new LinkedHashMap<>();
                uctxMsg.put("role", "user");
                uctxMsg.put("content", userContext);
                initialMessages.add(uctxMsg);
            }

        // 添加用户 prompt 作为 user 消息 — fork path 已在 :799 if(isForkPath) 分支经
        //   assembleForkInitialMessages (buildForkedMessages, CC AgentTool.tsx:512) 装配,
        //   此处仅非 fork 路径的普通 "role=user, content=prompt" 装配 (合并去重 2026-08-04).
        Map<String, Object> userPromptMsg = new LinkedHashMap<>();
        userPromptMsg.put("role", "user");
        userPromptMsg.put("content", prompt);
        initialMessages.add(userPromptMsg);
        }


        // ── Step 11-12: executeSubagentStartHooks → 收集 blockingMessages + additionalContexts 并推入 initialMessages ──
        // 对齐 CC 2.1.334 exe=363550409: blockingError 包装为 isMeta user 消息注入（先于 additionalContext），
        // 正常启动不拒启；preventContinuation 不作 SubagentStart 拒启门；经 effectiveParentTuc 透传父 abort。
        SubagentStartHookOutput startHookOutput = executeSubagentStartHooks(
                hookRegistry, agentIdHex, sessionId.toString(), agentDefinition.agentType(),
                effectiveParentTuc);
        applySubagentStartHookOutput(initialMessages, startHookOutput);

        // ── Step 13: registerFrontmatterHooks ──
        int registeredHookCount = 0;
        if (agentDefinition.hooks().isPresent() && !agentDefinition.hooks().get().isEmpty()) {
            try {
                // [IMP-HOOKS-S8 H8 CCJ-HOOKS-T8-02] 注册前 plugin-only 门控 · 对齐 CC
                //   runAgent.ts:564-566: hooksAllowedForThisAgent =
                //   !isRestrictedToPluginOnly('hooks') || isSourceAdminTrusted(agentDefinition.source)。
                //   policy (strictPluginOnlyCustomization) 锁 hooks 面且 agent 来源非 admin-trusted
                //   (userSettings/projectSettings/flagSettings) → 不注册；built-in/plugin/policySettings
                //   来源始终可注册 (ADMIN_TRUSTED_SOURCES)。与 SkillToolImpl:1158-1162 skill 侧
                //   门控同一语义（CC processSlashCommand.tsx:874-875）。
                // [Session S1 P1-4] FrontmatterHooks.fromMap 现返回 Map<HookEventType, List<HookMatcher>>
                // (27 事件全支持, 对齐 CC hooks.ts:211-213 HooksSchema partialRecord); 旧 HooksSettings
                // 5 具名字段 record 已删除, 22 种事件 hooks 不再静默丢弃.
                // [IMPL-10] DEL-L03-04: frontmatter hooks 改注册到 SessionHookStore（对齐 CC
                //   registerFrontmatterHooks.ts:56 addSessionHook, sessionId=agentId），不再走
                //   GenericHook 旧会话作用域机制；清理由 finally 的 clearSessionHooks(agentId) 承担。
                registeredHookCount = registerAgentFrontmatterHooks(
                        hookRegistry,
                        agentIdHex,
                        agentDefinition.agentType(),
                        agentDefinition.hooks(),
                        agentDefinition.source(),
                        pluginOnlySettingsSupplier);
                if (registeredHookCount > 0) {
                    log.info("[SubagentExecutor] Step 13: 已注册 {} 个 frontmatter hooks agent={} source={}",
                            registeredHookCount, agentId, agentDefinition.source());
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 13: frontmatter hook 注册失败: {} - {}",
                        e.getClass().getSimpleName(), e.getMessage());
            }
        }

        // ── Step 14: SkillPreloader.preload → 推入 initialMessages ──
        // P1-11: 消费共享 SkillPreloader bean（内部共享 SkillRegistry @Bean），
        //   对齐 CC runAgent.ts:580 getSkillToolCommands 共享 memoized 源；不再 per-call new SkillRegistry。
        //
        // skills() 语义（与 CC / CCB 一致，见 exe runAgent `$o=L(e.skills??[])` /
        //   CCB runAgent.ts:587）：
        //   · Optional.empty()  = 未声明 ⇒ 不预加载
        //   · Optional.of([])   = 显式 `skills: []` ⇒ 不预加载（与未声明同效）
        //   · Optional.of([a,b])= 点名 ⇒ 预加载 a/b 的正文
        //   · Optional.of(["*"])= CC 原样 ⇒ "*" 不是真技能名，findCommand 查不到 → warn + missingSkills
        //     （⛔ 不实现「* = 全部预加载」；那会与 CC 源站冲突且 token 成本不可控）
        //   ⚠️ 本字段只影响预加载，**不影响通告**（通告侧对 skills 零引用）。
        List<String> skillsToPreload = agentDefinition.skills().orElse(List.of());
        // [Ms=32 上限 · CC 对齐] 见 MAX_PRELOADED_SKILLS javadoc。超限只取前 32 个（CC 同款告警文案）。
        if (skillsToPreload.size() > MAX_PRELOADED_SKILLS) {
            log.warn("[SubagentExecutor] Step 14: agent '{}' 声明 {} 个 skills，超过上限 {} —— "
                    + "只预加载前 {} 个（CC exe runAgent: Ms=32）",
                    agentDefinition.agentType(), skillsToPreload.size(),
                    MAX_PRELOADED_SKILLS, MAX_PRELOADED_SKILLS);
            skillsToPreload = skillsToPreload.subList(0, MAX_PRELOADED_SKILLS);
        }
        if (!skillsToPreload.isEmpty()) {
            // fail loud: skillPreloader 未注入时不允许静默跳过预加载（无影子路径，规则十二）
            if (skillPreloader == null) {
                log.error("[SubagentExecutor] Step 14: skillPreloader 未注入 (agent={}), 无法预加载 skills={}",
                        agentId, skillsToPreload);
                throw new IllegalStateException(
                        "SkillPreloader not injected into SubagentExecutor; cannot preload skills: " + skillsToPreload);
            }
            try {
                // [P5-③] preload 携带会话 sessionId + fork 子代理 ToolUseContext（agentTuc）·
                //   对齐 CC runAgent.ts:617-627 skill.getPromptForCommand('', toolUseContext)：
                //   ${CLAUDE_SESSION_ID} = agentTuc.sessionId()（父会话 short 继承），shell 注入
                //   权限预检用 agentTuc（含 fork 工具授权 getAppState 包装）。
                String preloadSessionId = agentTuc != null ? agentTuc.sessionId() : null;
                SkillPreloader.PreloadResult preloadResult =
                    skillPreloader.preload(skillsToPreload, preloadSessionId, agentTuc,
                        agentDefinition.agentType());
                if (!preloadResult.initialMessages().isEmpty()) {
                    initialMessages.addAll(preloadResult.initialMessages());
                    log.info("[SubagentExecutor] Step 14: 已预加载 {} 个 skills agent={}",
                            preloadResult.initialMessages().size(), agentId);
                }
                if (!preloadResult.missingSkills().isEmpty()) {
                    log.warn("[SubagentExecutor] Step 14: 缺失 skills: {}",
                            String.join(", ", preloadResult.missingSkills()));
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 14: skill 预加载失败: {} - {}",
                        e.getClass().getSimpleName(), e.getMessage());
            }
        }

        // ── Step 15: AgentMcpServers.initialize ──
        // [MCP-I-9 Q-30] 传父连接：当前执行上下文（effectiveParentTuc）携带的
        //   mcpServerConnections（父 executor Step 15 写入的 mergedClients；主链 base TUC = 空）。
        //   对齐 CC runAgent.ts:653-656 initializeAgentMcpServers(agentDefinition,
        //   toolUseContext.options.mcpClients)。
        List<AgentMcpServers.McpServerConnection> inheritedParentClients =
            effectiveParentTuc != null
                ? (effectiveParentTuc.mcpServerConnections() != null
                    ? effectiveParentTuc.mcpServerConnections() : List.of())
                : List.of();
        AgentMcpServers.InitResult mcpInitResult = initializeAgentMcp(agentDefinition, inheritedParentClients);
        Runnable mcpCleanup = mcpInitResult.cleanup();
        List<Tool> agentMcpTools = mcpInitResult.tools();

        // ── Step 16: allTools uniqBy name ──
        List<Tool> allTools = mergeToolsUniqByName(resolvedTools, agentMcpTools);
        log.info("[SubagentExecutor] Step 15-16: {} 已解析 + {} mcp = {} 总工具数 (按 name 去重)",
                resolvedTools.size(), agentMcpTools.size(), allTools.size());
        // P1回退（对齐 CC 2.1.334 abs=363,553,002）：MCP 合并后的终闸同样走条件性判定 —
        //   wildcard / 省略 tools / tools: [] / 父池空 / MCP 补齐后非空 / fork-resume 豁免 全部放行；
        //   只有「显式按名且没有任何名字产出工具」才拒启。allTools.isEmpty() 仅是廉价前置，判定在 helper 内。
        if (allTools.isEmpty()) {
            try {
                boolean wildcard = agentDefinition.tools().isEmpty() || agentDefinition.usesAllTools();
                refuseZeroToolsIfApplicable(agentDefinition, allTools,
                        subagentToolRegistry.all(), wildcard, zeroToolRefusalExempt);
            } catch (IllegalStateException ex) {
                try {
                    mcpCleanup.run();
                } catch (Exception cleanupEx) {
                    log.warn("[SubagentExecutor] 零工具拒启后清理 MCP 失败: {}", cleanupEx.getMessage());
                }
                throw ex;
            }
        }

        // ── Step 17: agentOptions 构造 ──
        // thinkingConfig: 对齐 CC runAgent.ts:682-684 — fork path (useExactTools) 继承父 thinkingConfig
        //   (prompt cache key 一致), 非 fork path {type:'disabled'} (控制输出 token 成本). 旧硬编码
        //   isForkAgentType ? Map.of("type","enabled") : Map.of() 是偏差: fork 传 enabled 与父不同 →
        //   cache key 不一致 → prompt cache 失效 (S3-7).
        Map<String, Object> thinkingConfig = resolveForkThinkingConfig(isForkPath, forkParams);
        // DEL-SP-10：buildAgentOptions 第 8 实参原错传 agentSystemPrompt 给 appendSystemPrompt 参数
        //   （CC runAgent.ts:673 真语义是继承父 appendSystemPrompt，字段名与承载值双错）——删除该传递；
        //   agentSystemPrompt 仍由 Step 9 :864 resolve，并在 Step 20 runSubagentQueryLoop 使用，不受影响。
        // [agent-observer] fan-out：记录调用方（父）agent 类型，供子代理继承观察关系
        ToolUseContext observerParent = parentTucOverride != null ? parentTucOverride : parentToolUseContext;
        String parentAgentType = observerParent != null ? observerParent.agentType() : null;
        AgentRunOptions agentOptions = buildAgentOptions(allTools, effectiveModel, isAsync, useExactTools,
                agentDefinition, querySource, mcpInitResult.clients(),
                thinkingConfig, parentAgentType);

        // ── Step 18: writeAgentMetadata ──
        // s18 P1-5/6: effectiveIsolation == "worktree" 且 worktreeService 已注入时,
        //   创建真实 worktree 目录 (替代原 user.dir stub).
        //   agentSlug 用 agentId (UUID) 保证唯一性, 工作结束后 finally 块清理.
        //   对齐 CC AgentTool.tsx:431 effectiveIsolation = isolation ?? selectedAgent.isolation:
        //   fork AgentDefinition 自身 isolation 恒为空, 只有 SubagentTool 从 tool call
        //   input.isolation 透传 (setEffectiveIsolation) 的 "worktree" 才触发创建.
        String effectiveIsolation = effectiveIsolationOverride != null
            ? effectiveIsolationOverride
            : agentDefinition.isolation().orElse("");
        // [批 subcwd D1] 初值 = **显式「未设置」**（null），⛔ 不再以 `System.getProperty("user.dir")`
        //   作初值。user.dir 是**进程级值**（后端 JVM 启动目录），不是任何会话的项目根，且无法与
        //   「用户真的把会话设成了 user.dir」区分（[批 subcwd] 实测探针：非 worktree 子代理经下方
        //   withEffectiveCwd 无条件改写后 effectiveCwd = 服务器启动目录，**覆盖掉**从
        //   createSubagentContext.create 继承来的父会话项目根）。null = 未被改写 ⇒ 保留父继承值。
        String worktreePath = null;
        String agentWorktreeSlug = null;
        // [FORK-02] 保留 worktree 登记（对齐 CC getWorktreeResult — cleanupWorktreeIfNeeded
        //   AgentTool.tsx:644-685 仅在保留时返回 {worktreePath, worktreeBranch}）· Step 21.0
        //   判定 keep/remove 后经 registerTaskWorktree 写到 BackgroundTask，终态通知带 worktree 段。
        WorktreeCreateResult createdAgentWorktree = null;   // isolation=worktree 实际创建（供 keep 判定）
        String resumedWorktreePathForNotification = null;   // resume 复用路径（CC resumeAgent.ts:254 恒表面）
        if (worktreePathOverride != null && !worktreePathOverride.isBlank()) {
            // [Fix-D1] workflow adapter 预创建隔离 worktree（CC claudeCodeBackend.ts:311
            // override.worktreePath + :235-240 runWithCwdOverride 等价面）。直接作为 effectiveCwd，
            // 不触发内部 createAgentWorktree（否则会按 fork slug 再建一个且 fail-open，与
            // wf_<sha256> fail-closed 语义互斥——Step 18 下方 withEffectiveCwd 是子 Agent 工具链
            // 看到有效 cwd 的唯一入口，对齐 CC runWithCwdOverride）。
            worktreePath = worktreePathOverride;
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 18: 使用预创建隔离 worktree={}（Fix-D1 CC override.worktreePath）",
                        worktreePath);
            }
        } else if (forkParams != null && forkParams.resumedWorktreePath() != null
                && !forkParams.resumedWorktreePath().isBlank()) {
            // resume 模式 · 对齐 CC resumeAgent.ts:82-97/192: 复用原 worktree (stat 校验通过),
            //   不再新建隔离 worktree — effectiveCwd 落到原 worktree, metadata 重新持久化
            //   (CC "Re-persist so metadata survives runAgent's writeAgentMetadata overwrite").
            //   utimes bump 由 ResumeService 完成 (对齐 resumeAgent.ts:93-97 stale-worktree 清理保护).
            worktreePath = forkParams.resumedWorktreePath();
            // [FORK-02] resume 复用路径恒登记（CC resumeAgent.ts:254 getWorktreeResult
            //   {@code resumedWorktreePath ? { worktreePath: resumedWorktreePath } : {}}，
            //   无 keep/remove 判定）。
            resumedWorktreePathForNotification = worktreePath;
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 18: resume 复用原 worktree={} (不新建隔离 worktree, CC resumeAgent.ts:192)",
                        worktreePath);
            }
        } else if ("worktree".equalsIgnoreCase(effectiveIsolation)) {
            if (worktreeService != null) {
                // CC AgentTool.tsx:591: `agent-${earlyAgentId.slice(0, 8)}`
                //   [R-A11] 对齐 CC: slug 后缀 = a+16hex agentId (agentIdHex = unpackAgentId 还原的
                //   CC earlyAgentId 等价, :1387) 前 8 位 = 'a'+7 hex → 首字符恒 'a' (CC 同源)。
                //   旧实现 (packed UUID 前 8 位, 随机 hex 首字符 ≠ CC 'a') 已删除。
                agentWorktreeSlug = ForkWorktreePaths.buildWorktreeSlug(agentIdHex);
                // [批 subcwd] worktree 创建基准 = **父会话项目根**（对齐 CC worktree.ts:926
                //   `findCanonicalGitRoot(getCwd())` —— CC 的 getCwd() 是**会话 cwd**，不是进程 user.dir）。
                //   原实现传 `Paths.get(user.dir)` = 后端启动目录（[批 subcwd] 实测探针读数：
                //   worktreeBase = D:\...\nexusai\.claude\worktrees\subcwd\backend）。
                Path worktreeBase = parentSessionCwdForWorktree(agentTuc, sessionId);
                try {
                    WorktreeCreateResult wtResult = worktreeService.createAgentWorktree(
                            worktreeBase, agentWorktreeSlug);
                    worktreePath = wtResult.worktreePath().toString();
                    // [FORK-02] 捕获创建结果 → Step 21.0 keep 判定后登记 worktree 到 task
                    createdAgentWorktree = wtResult;
                    log.info("[SubagentExecutor] Step 18: 已创建 agent worktree 于 {} (slug={}, branch={})",
                            worktreePath, agentWorktreeSlug, wtResult.worktreeBranch());
                } catch (Exception e) {
                    // [批 subcwd D4] fail-loud（对齐 CC AgentTool.tsx:741-743 外层无 try/catch +
                    //   worktree.ts:925-932 `throw`）。原实现在此吞异常并**回落 user.dir** ⇒ 声明了
                    //   isolation=worktree 的子代理静默地「无隔离」运行，且 cwd 落到**后端启动目录**
                    //   （并发子代理写互踩 + 产物落错仓），只有一条 WARN。⛔ 不得改回 fail-open。
                    log.error("[SubagentExecutor] Step 18: createAgentWorktree 失败（fail-loud，⛔ 不回落 user.dir）"
                            + " base={} slug={}: {}", worktreeBase, agentWorktreeSlug, e.getMessage());
                    throw new IllegalStateException("[SubagentExecutor] 子代理 worktree 隔离创建失败"
                            + "（effectiveIsolation=worktree, base=" + worktreeBase
                            + ", slug=" + agentWorktreeSlug + "）: " + e.getMessage()
                            + "。⛔ 不回落进程 user.dir 冒充会话项目根（CC AgentTool.tsx:741-743 fail-loud）。", e);
                }
            } else {
                // [批 subcwd D10] 装配异常 ⇒ ≥WARN（原 debug）：无 worktreeService 时**不再回落
                //   user.dir**，保留父会话继承的 effectiveCwd（无隔离），并可观测。
                log.warn("[SubagentExecutor] Step 18: isolation=worktree 但 worktreeService 未注入"
                        + " ⇒ 无隔离（保留父会话继承的 effectiveCwd；⛔ 不再回落进程 user.dir stub）");
            }
        }
        String description = agentDefinition.whenToUse();
        // [Phase A 任务 4] 透传 effectiveCwd: 用 Step 18 计算的 worktreePath 作为子 ToolUseContext 的 effectiveCwd.
        //   [IMP-SUB-19 #23] create() 现直接返回 ToolUseContext（无包装 record 可重建）——
        //   直接以 withEffectiveCwd + withMcpServerConnections 派生新 TUC 即可；
        //   abort / runtime 状态仍由 TUC 承载（abortController/readFileState 同一实例）。
        //   runSubagentQueryLoop 通过 subagentCtx 读取, 故本次派生是子 Agent 工具链看到有效 cwd 的唯一入口.
        //   [MCP-I-9 Q-30] 派生时把 mergedClients（父+agent）写入子 base TUC → 嵌套第 2 层
        //   经 parentTUC.mcpServerConnections() 继承（连接对象传递）。对齐 CC runAgent.ts:685
        //   agentOptions.mcpClients = mergedMcpClients。
        // [批 subcwd D2] **仅当 worktreePath 真被改写**（override / resume 复用 / worktree 创建成功）
        //   才调 withEffectiveCwd；否则**不调用**，保留 createSubagentContext.create 继承的父会话
        //   项目根。对齐 CC AgentTool.tsx:793-794 `const cwdOverridePath = cwd ?? worktreeInfo?.worktreePath;
        //   wrapWithCwd = fn => cwdOverridePath ? runWithCwdOverride(cwdOverridePath, fn) : fn()`
        //   —— CC 没有 override 就是**继承环境值**（一进程一会话使其天然正确；本仓一 JVM 多会话，
        //   该继承必须显式落在 TUC 快照上，故「不调用」= 保留 create() 已继承的父 effectiveCwd）。
        subagentCtx = (worktreePath != null
                ? withEffectiveCwd(subagentCtx, Path.of(worktreePath))
                : subagentCtx)
            .withMcpServerConnections(mcpInitResult.clients());
        log.info("[SubagentExecutor] [Phase A 任务 4] effectiveCwd={} 透传到子 ToolUseContext (agent={},"
                + " worktreePathOverridden={}) · mcpServerConnections={}（Q-30 连接继承）",
                subagentCtx.effectiveCwd() != null ? subagentCtx.effectiveCwd().toString() : "<null>",
                agentDefinition.agentType(), worktreePath != null,
                mcpInitResult.clients() != null ? mcpInitResult.clients().size() : 0);

        // [IMP-D F4/M-08] worktree 隔离子代理：agent-memory project/local scope 根改绑
        // effectiveCwd（worktree 路径 · CC agentMemory.ts:43/59 getCwd 语义）；非 worktree
        // （保留父会话继承值）保持 projectRoot 绑定（T5 C3 约束：user.dir 不是 projectRoot 替身）。
        // 注：Step 9 的 prompt 注入早于 Step 18 worktree 创建（CC 在 spawn 层创建 worktree、
        //   Java 在 executeStreaming 内创建 —— 既有结构差异），本覆盖作用于 worktree 创建后
        //   的一切 agent-memory 根判定（CC runWithCwdOverride 等价面）。
        // [批 subcwd D5] 判据由「worktreePath != 进程 user.dir」改为**显式「cwd 已被改写」**
        //   （worktreePath != null）：原判据以进程 user.dir 为参照系，D1 之后失效；且
        //   override / resume 两条支路本就该改绑（它们是 runWithCwdOverride 等价面）。
        if (agentMemoryDirectory != null && worktreePath != null) {
            agentMemoryDirectory = agentMemoryDirectory.withEffectiveCwd(worktreePath);
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-D F4/M-08] agent-memory 根改绑 effectiveCwd={} "
                        + "(worktree 隔离)", worktreePath);
            }
        }
        try {
            // [#25] AgentMetadata.model 字段已删（对齐 CC sessionStorage.ts:264-272 无 model）——
            //   resume 模型改现算（ResumeService 读 AgentState.currentModel()，CC resumeAgent.ts:131），
            //   不再持久化 spawn 时有效模型。
            // 对齐 CC sidecar 的 cwd：记录该 agent 启动时的有效目录（隔离 worktree 优先，
            // 否则父会话项目根）。resume 侧据此判定 cwd_refused，不再静默换目录。
            Path metadataCwdPath = worktreePath != null
                ? java.nio.file.Paths.get(worktreePath)
                : parentSessionCwdOrNull(agentTuc, sessionId != null ? sessionId.toString() : null);
            AgentTranscript.writeMetadata(sessionDir, sessionId.toString(), agentIdHex,
                    new AgentTranscript.AgentMetadata(
                            agentDefinition.agentType(),
                            worktreePath,
                            description,
                            metadataCwdPath != null ? metadataCwdPath.toString() : null));
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 18: 已写入 agent 元数据 agent={} (a+16hex={}, worktree={})", agentId, agentIdHex, worktreePath);
            }
        } catch (Exception e) {
            log.warn("[SubagentExecutor] Step 18: writeMetadata 失败: {}", e.getMessage());
        }

        // ── Step 19: record initialMessages ──
        recordSidechainTranscript(sessionDir, sessionId.toString(), agentIdHex, initialMessages);

        // ── Step 19.5a: fork path worktree 提示注入 ──
        // 对齐 CC AgentTool.tsx:598-602: fork path + worktree 实际创建成功 → 追加
        //   buildWorktreeNotice(parentCwd, worktreeCwd) user 消息 (追加在 fork directive
        //   之后, 作为子 agent 看到的最新指引: 翻译路径 + 重读可能过期的文件).
        // [批 subcwd D5] 判据由「worktreePath != 进程 user.dir」改为**显式布尔** createdAgentWorktree
        //   != null（= Step 18 内部真创建成功）。对齐 CC AgentTool.tsx:747 `if (isForkPath && worktreeInfo)`
        //   —— CC 的 worktreeInfo 仅由内部 createAgentWorktree 赋值（override/resume 不设它）。
        // [批 subcwd D7] parentCwd 由进程 user.dir 改为**父会话 cwd**：CC AgentTool.tsx:751 传
        //   `getCwd()`（= 会话 cwd，此处 = Step 18 之前的父会话快照 agentTuc.effectiveCwd()）。
        if (isForkAgentType(effectiveType)
                && createdAgentWorktree != null) {
            Path parentCwdPath = parentSessionCwdOrNull(agentTuc, sessionId);
            String parentCwd = parentCwdPath != null ? parentCwdPath.toString() : null;
            String notice = ForkWorktreePaths.buildWorktreeNotice(parentCwd, worktreePath);
            Map<String, Object> noticeMsg = new LinkedHashMap<>();
            noticeMsg.put("role", "user");
            noticeMsg.put("content", notice);
            initialMessages.add(noticeMsg);
            log.info("[SubagentExecutor] fork path: worktree 隔离提示已注入, parentCwd={}, worktreeCwd={}",
                    parentCwd, worktreePath);
        }

        // ── Step 19.5: 给 initialMessages 每条 Map 补 "uuid" 键 (供 lastRecordedUuid parent chain) ──
        // 对齐 CC runAgent.ts:745 lastRecordedUuid = initialMessages.at(-1)?.uuid ?? null —
        //   Java 端 initialMessages 是 List<Map<String,Object>> 无 uuid 键 (S4-5), 需先装配.
        //   Pattern #9 修正: 旧代码 :767-769 用 UUID.randomUUID() 伪造 lastRecordedUuid (注释声称
        //   对齐 CC :745 实为撒谎), 随机 uuid 不对应任何已录制消息, transcript parent chain 断裂.
        assignInitialMessageUuids(initialMessages);
        String lastRecordedUuid = lastInitialMessageUuid(initialMessages);

        // ── Step 19.7: [RF-2 ②] sync 路径前台任务登记 (registerAgentForeground 等价) ──
        // 对齐 CC AgentTool.tsx:818-833 + :843：仅 sync 路径 (!isBackgroundTasksDisabled 时)
        // registerAgentForeground 成功才得 summaryTaskId = foregroundTaskId（agentId 合一）。
        // Java 端 agentId 在 Step 5 生成，故此处（Step 19.7）登记，随后 maybeStartSummary
        // 用 summaryTaskId 守卫 sync 门（summaryTaskId && sdk）。async/resume/backgrounded 不登记。
        // [RF-2 返工] 提取为 registerSyncForeground seam：生产链路测试可直达（Pattern #14），锁定
        //   「SubagentTool 注入 backgroundTaskRunner → registerAgentForeground → summaryTaskId 写回」
        //   全链，而非仅静态断言 maybeStartSummary 门（RF-2 反思 P0-② 假接线根因）。
        // Phase 4 (cron-notify): 透传创建会话 sessionId（sessionId = agentTuc.sessionId()，父继承
        // 会话，step 5 提取）——前台任务若被后台化，完成通知注入创建会话回合。
        BackgroundTask registeredForeground = registerSyncForeground(agentId, summaryDescription, prompt, effectiveType,
            sessionId != null ? sessionId.toString() : null);

        // ── Step 19.8: 接通周期摘要 (S5 P1 差异 3 · CC agentToolUtils.ts:543-553) ──
        // 在 agent loop 启动前 start; finally (Step 21) stop (CC :595/:639 success+catch 两路径).
        // [R31-03 返工] 透传 spawn 路径 + summaryTaskId → maybeStartSummary 分路径门
        //   (ASYNC/RESUME 三 flag 或 / SYNC summaryTaskId&&sdk / BACKGROUNDED 仅 sdk)。
        // [RF-2 ①] progressTracker = AgentProgress 通道（CC ProgressTracker），摘要回调经其发射
        //   task_progress SDK 事件。
        AgentProgressTracker progressTracker = new AgentProgressTracker(
            agentIdHex, summaryToolUseId, startMs);
        // [S1-T7] 归因上下文构造**上提到摘要服务启动之前**（原在 Step 20 的 try 内）：
        //   AgentSummaryService 是**异步周期摘要**（scheduler 池线程），其 LLM side-query 的
        //   归因上下文必须作为**值**在 start 时捕获并随状态下传（池线程读不到 ThreadLocal）。
        //   本块只是位置前移，取值来源与构造语义不变（defForLoop 仍取 agentDefinition 的 final 快照；
        //   agentDefinition 仅 :1476 一处重赋值，早于本点）。
        final boolean subagentResume = forkParams != null && forkParams.resumedMessages() != null;
        String invocationKind = subagentResume ? "resume" : "spawn";
        // lambda 捕获需 effectively final：subagentCtx（Step 18 rebuild）/ agentDefinition（Step 1
        //   effort merge）均被重赋值，取 final 引用供下方盖章/循环体使用。
        final AgentDefinition defForLoop = agentDefinition;
        // [tuc-subagent-identity] 唯一产出点：把子代理身份（subagentName + isBuiltIn）盖到子代理 TUC。
        //   WHY 在这里（而不是 createSubagentContext.create）：Step 18 的 withEffectiveCwd 派生链
        //   会把身份字段清成 null，必须在本步（TUC 定稿、进入 query loop 前）盖章；
        //   WHY 用 identityForLoop（SubagentIdentity.of(defForLoop) 单派生点）：LLM 侧
        //   AgentContext.subagentName 与 hook 侧 ToolUseContext.subagentName 必须同源，否则两侧
        //   归因漂移（原实现把 agentType()/instanceof 两个表达式在本处与下方 buildSubagentAgentContext
        //   各写一遍 = 漂移面）。
        //   hook 侧消费者：SessionFileAccessHooks.subagentProps(ctx)（PostToolUse 回调经
        //   HookRegistry:2596 supplyAsync(HOOK_EXECUTOR) 派发，ThreadLocal 不可达 → 必须显式载体）。
        final SubagentIdentity identityForLoop = SubagentIdentity.of(defForLoop);
        AgentContext.SubagentContext agentContext = buildSubagentAgentContext(
            agentId, identityForLoop.subagentName(), identityForLoop.isBuiltIn(),
            this.invokingRequestId,
            invocationKind);

        AgentSummaryHandle summaryHandle = maybeStartSummary(
            summarySpawnPath, summaryTaskId,
            summaryService, coordinatorMode, sdkAgentProgressSummariesEnabled,
            agentIdHex, sessionDir, sessionId.toString(),
            llmProviderFactory, effectiveProviderConfig(effectiveModel), effectiveModel,
            // [agent-summary-providerType] 摘要旁路与主链同协议（生产 bean 由 @Autowired 注入；
            //   测试直构未注入 → null，回落到改造前默认路由）。
            this.modelConfigResolver,
            progressTracker, sdkEventQueue,
            // [S1-T7] 本子代理的归因上下文（Step 19.8 之前已构造 · 见上方上提块）。
            agentContext,
            // [usage-gateway] 账本注册表透传（本方法为实例上下文，可直接读本实例字段）
            this.usageLedgerRegistry);
        // ── Step 20: query 主循环（内联，不委托 LlmAgentLoop.run）──
        // [批 2 · B 类清理] 原此处为
        //   {@code captureCurrentProjectRoot() + setCurrentProjectRoot(同一个值)} 自赋值空转
        //   （AutoMemPaths:113 返回值直接 set 回 ThreadLocal，恒 no-op），注释却声称
        //   「spawn 作用域注入会话 projectRoot（修 M-05/M-06）」——与实语句不符，已删除该 set。
        // [批 4b-1] 剩下的一对 capture/restore 亦已删：CURRENT_PROJECT_ROOT ThreadLocal 载体
        //   删除后无「本线程被未成对 set」可言（prompt 组装的项目根改由显式形参承载），
        //   线程复用串台的载体本身不复存在。
        SubagentResult loopResult = null;
        try {
            // [S1-T7-2] ⛔ 原 R2-CTX 的 runWithAgentContext 线程包裹（CC AgentTool.tsx:733/:785/:911，ambient
            //   ThreadLocal 归因作用域）已整体删除：该载体在本仓无读点（消费点全部跑在
            //   commonPool / tool-exec 池 / STREAM_EXECUTOR 虚拟线程上，plain ThreadLocal 不跨线程），
            //   保留它只会让人误以为「归因靠回放成立」。现行 = 下方 stampSubagentLoopContext
            //   把 agentContext 作为**值**盖到子代理 TUC，随 TUC 链显式下传（用户铁律：会话态
            //   一律不得经 ThreadLocal/MDC 读，回放不算合规）。query loop 直接内联调用，无包裹。
            // [P2-23 · 2026-09-11] resume 判据提升为局部变量（原只用于 analytics invocationKind）：
            //   同一判据同时驱动子代理 skill_listing 的续跑语义（透传 queryLoop skillListingResume）。
            //   resume = 复用原 agentId 续写 transcript（resumeAgent.ts:166-171 promptMessages =
            //   [...resumedMessages, ...]）——该 agentKey 在本进程已发过一次清单。
            // [批 5b-1] TUC 定稿步**同时**盖两个显式载体：① 子代理身份（subagentName/isBuiltIn，
            //   hook 侧归因）② agent 归因上下文（agentContext，classifier / exec-prompt hook /
            //   tool-use summary 侧归因）。WHY 在此点：本步是「TUC 定稿、进入 query loop 前」，
            //   而 Step 18 的 withEffectiveCwd 派生链只做 record-copy 透传（不清值），故此处盖章
            //   可覆盖整条 query loop 及其派生 TUC。
            //   WHY 必须显式盖（而不是让消费点读线程环境变量）：消费点
            //   （YoloClassifierImpl / ExecPromptHook / HaikuToolUseSummaryGenerator）跑在无 executor 的
            //   CompletableFuture(commonPool) 线程上，plain ThreadLocal 不跨线程 ⇒ 读恒 null
            //   ⇒ invokingRequestId/invocationKind 归因边静默丢失（CC 的 AsyncLocalStorage 自动传播，无此问题）。
            //   [欠账清理批] 盖章动作抽成 {@link #stampSubagentLoopContext} 静态缝（Pattern #14）
            //   ⇒ 写入端有直接单测（见 {@code SubagentLoopContextStampTest}）。
            final ToolUseContext ctxForLoop = stampSubagentLoopContext(
                subagentCtx, agentContext, identityForLoop.subagentName(), identityForLoop.isBuiltIn(),
                teammateIdentityOverride);
            log.info("[SubagentExecutor] [批 5b-1] 子代理 TUC 已盖 agent 归因上下文: agentId={} "
                    + "invokingRequestId={} invocationKind={}（commonPool 派生线程经显式载体可读）",
                agentId, this.invokingRequestId, invocationKind);
            log.info("[SubagentExecutor] [S1-T7-2] subagent 归因上下文已显式盖章（无线程包裹）: "
                    + "agentId={} (a+16hex={}) subagentName={} invocationKind={} (analytics 归因)",
                agentId, agentIdHex, defForLoop.agentType(), invocationKind);
            loopResult = runSubagentQueryLoop(
                ctxForLoop, defForLoop, initialMessages,
                agentSystemPrompt, agentOptions, allTools,
                effectiveModel, effectiveType, isForkPath, isAsync, permissionMode, shouldAvoidPermissionPrompts,
                sessionDir, lastRecordedUuid, messageSink,
                // [RES-R6] resume 专属: 重建的 ContentReplacementState（CC resumeAgent.ts:194）
                //   经 ForkPathParams 直带, null → loop 默认 create（非 resume / 父 live state 不可得）
                forkParams != null ? forkParams.contentReplacementState() : null,
                // [D-6] progressTracker 逐 assistant message 累积接入（CC updateProgressFromMessage）
                progressTracker,
                // [P2-23] 子代理 resume 判据 → skill_listing 续跑语义（见 runSubagentQueryLoop 尾参 javadoc）
                subagentResume,
                permissionModeOverride != null);
        } finally {
            // ── Step 21: finally cleanup (9 项) ──
            // 对齐 CC runAgent.ts:816-859: mcpCleanup → clearSessionHooks → clearAgentTranscriptSubdir →
            //   cleanupAgentTracking → readFileState.clear → initialMessages release →
            //   unregisterPerfettoAgent → todos cleanup → killShellTasksForAgent

            // [S5 P1 差异 3] 停止周期摘要 · 对齐 CC agentToolUtils.ts:595/:639 stopSummarization
            //   (success + catch 两路径) — agent loop 结束必须 stop, 否则定时器泄漏.
            if (summaryHandle != null) {
                try {
                    summaryHandle.stop();
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] [S5 P1] summary 已停止 agent={}", agentId);
                    }
                } catch (Exception e) {
                    log.warn("[SubagentExecutor] [S5 P1] summary 停止失败: {}", e.getMessage());
                }
            }

            // [RF-2 ②] 注销前台任务（未后台化直接完成）· 对齐 CC AgentTool.tsx:1162-1184。
            //   [IMP-G] G26②：补齐 CC 同处「非 wasBackgrounded → enqueueSdkEvent (subtype=task_notification)
            //   SDK bookend」（AgentTool.tsx:1167-1183）——foreground agent 未后台化完成时直接发射终态
            //   SDK 事件供前端消费（走 drainSdkEvents，不触发 print.ts XML task_notification 解析）。
            //   后台化任务由 async 生命周期收尾，不在此注销/发射（CC :1191 wasBackgrounded 分支）。
            if (registeredForeground != null && !registeredForeground.isBackgrounded()) {
                try {
                    backgroundTaskRunner.unregisterAgentForeground(registeredForeground.id());
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] RF-2: 前台任务已注销 taskId={} agent={}",
                            registeredForeground.id(), agentId);
                    }
                } catch (Exception e) {
                    log.warn("[SubagentExecutor] RF-2: 前台任务注销失败: {}", e.getMessage());
                }

                // [IMP-G] G26② sync task_notification SDK bookend · 对齐 CC AgentTool.tsx:1167-1183：
                //   status = syncAgentError ? 'failed' : wasAborted ? 'stopped' : 'completed'；
                //   output_file=''（CC :1175）；summary=description（CC :1176）；
                //   usage={total_tokens, tool_uses, duration_ms}（CC :1177-1181）。
                //   Java 等价：loopResult==null（runSubagentQueryLoop 抛异常）→ 'failed'；
                //   loopResult.status()=='aborted' → 'stopped'；否则 'completed'。
                if (sdkEventQueue != null) {
                    String bookendStatus;
                    if (loopResult == null) {
                        bookendStatus = "failed";
                    } else if ("aborted".equals(loopResult.status())) {
                        bookendStatus = "stopped";
                    } else if ("failed".equals(loopResult.status())) {
                        // [fix-toolcall-fault B · 返工 R2] 真零产出（CC throw 家族）→ SDK bookend 同步 failed。
                        //   CC 真源 AgentTool.tsx:1167-1183 的判据是 **syncAgentError**：
                        //   :1174 `status: syncAgentError ? 'failed' : wasAborted ? 'stopped' : 'completed'`
                        //   ——syncAgentError 由 sync catch 路径（:1223-1252）置位，与本仓
                        //   "failed 状态 = 零产出 throw 家族" 语义同源（CC query 内的错误 yield 成
                        //   assistant 消息 ⇒ 不进 syncAgentError ⇒ completed，见 resolveFinalConclusion）。
                        //   否则面板/前端收到 completed 与真实失败相矛盾。
                        bookendStatus = "failed";
                    } else {
                        bookendStatus = "completed";
                    }
                    int totalTokensInt = loopResult != null ? (int) loopResult.totalTokens() : 0;
                    int toolUsesInt = loopResult != null ? loopResult.totalToolUseCount() : 0;
                    long durationMs = System.currentTimeMillis() - startMs;
                    // C2 · 会话归属 = 前台任务登记时装入的创建会话（registerAgentForeground(createSessionId)）
                    sdkEventQueue.emitTaskTerminatedSdk(registeredForeground.sessionId(),
                        registeredForeground.id(), bookendStatus,
                        new com.nexusai.application.agent.tasks.SdkEventQueue.TaskTerminatedOpts(
                            summaryToolUseId, summaryDescription, "",
                            new com.nexusai.application.agent.tasks.SdkEventQueue.TaskUsage(
                                totalTokensInt, toolUsesInt, durationMs)));
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] G26② sync task_notification bookend: taskId={} status={} "
                                + "summaryLen={} usage=({},{},{}ms)（CC AgentTool.tsx:1167-1183）",
                            registeredForeground.id(), bookendStatus,
                            summaryDescription == null ? 0 : summaryDescription.length(),
                            totalTokensInt, toolUsesInt, durationMs);
                    }
                }
            }

            // s31 R-P0-2: 清理 sub-agent worktree (如果创建过). 对齐 CC AgentTool.tsx:644-685
            //   cleanupWorktreeIfNeeded — changed → keep; unchanged → remove. 之前审计偏差:
            //   finally 无条件 removeAgentWorktree, 用户产物丢失. 现在: 先 countChanges()
            //   探测变更, 有变更 → keepWorktree (保留 worktree + branch 供 review),
            //   无变更 → removeAgentWorktree (discardChanges=true, 安全删除空 worktree).
            if (agentWorktreeSlug != null && worktreeService != null) {
                try {
                    // [批 subcwd D6] gitRoot 由「进程 user.dir」改为**创建时同一个基准**
                    //   （createdAgentWorktree.gitRoot()）= Step 18 传入 parentSessionCwdForWorktree 的值。
                    //   WHY 必须同源：createWorktree(gitRoot, slug) 把树建在 <gitRoot>/.claude/worktrees/<slug>，
                    //   countChanges/keep/removeAgentWorktree(gitRoot, slug) 也从同一 gitRoot 定位它；
                    //   两侧用不同基准 ⇒ 清理找错仓（原实现以 user.dir 探测，与创建基准不一致）。
                    //   本分支内 agentWorktreeSlug != null ⟹ createdAgentWorktree != null（同一 try 赋值，
                    //   catch 分支已把 slug 置 null）。
                    Path gitRoot = createdAgentWorktree.gitRoot();
                    WorktreeService.WorktreeChanges changes =
                        worktreeService.countChanges(gitRoot, agentWorktreeSlug);
                    if (changes.hasAny()) {
                        worktreeService.keepWorktree(gitRoot, agentWorktreeSlug);
                        log.info("[SubagentExecutor] Step 21.0: 已保留 agent worktree slug={} "
                                + "(modifiedFiles={}, unpushedCommits={}) — 用户产物保留供 review",
                                agentWorktreeSlug, changes.modifiedFileCount(),
                                changes.unpushedCommitCount());
                        // [FORK-02] 保留 → 登记 worktree 到 task（终态通知带 <worktree> 段）
                        if (createdAgentWorktree != null) {
                            registerTaskWorktreeForNotification(
                                createdAgentWorktree.worktreePath().toString(),
                                createdAgentWorktree.worktreeBranch());
                        }
                    } else {
                        worktreeService.removeAgentWorktree(gitRoot, agentWorktreeSlug);
                        log.info("[SubagentExecutor] Step 21.0: 已移除 agent worktree slug={} "
                                + "(no changes)", agentWorktreeSlug);
                    }
                } catch (Exception e) {
                    log.warn("[SubagentExecutor] Step 21.0: worktree 清理失败 slug={}: {}",
                            agentWorktreeSlug, e.getMessage());
                    // 探测失败 → worktree 保留（未 remove），模型侧路径照常表面（对齐 CC 保留语义）
                    if (createdAgentWorktree != null) {
                        registerTaskWorktreeForNotification(
                            createdAgentWorktree.worktreePath().toString(),
                            createdAgentWorktree.worktreeBranch());
                    }
                }
            } else if (resumedWorktreePathForNotification != null) {
                // [FORK-02] resume 复用路径：无本地 keep/remove 判定，恒登记
                //   （CC resumeAgent.ts:254 getWorktreeResult {@code resumedWorktreePath ? {worktreePath} : {}}）
                registerTaskWorktreeForNotification(resumedWorktreePathForNotification, null);
            }

            try {
                mcpCleanup.run();
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] Step 21.1: MCP 清理完成 agent={}", agentId);
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 21.1: MCP 清理失败: {}", e.getMessage());
            }

            // [IMPL-10] DEL-L03-03: SUBAGENT_STOP finally 二次发射已删除 — 单发收敛到
            //   loop 内 stop 段（对齐 CC executeStopHooks hooks.ts:3653，无 finally 二次发射）。
            // [IMPL-10] DEL-L03-04: frontmatter hooks 已迁 SessionHookStore，Step 21.2
            //   unregister（GenericHook 注销）不再需要；清理由 clearSessionHooks(sessionId/agentId) 承担。
            // [T1 · A-4 伴改] sessionId 若是**从父（Leader）继承来的会话键**，则**不得**清那个桶
            //   —— 那不是本 agent 自有的会话，清它等于清 Leader 自己注册的 skill/运行时 hooks。
            //   说明见 {@link #sessionHookKeyToClear}。
            cleanupSessionHooks(sessionHookKeyToClear(sessionId, effectiveParentTuc), agentId);

            // 清除 agent transcript 子目录
            try {
                AgentTranscript.clearTranscript(sessionDir, sessionId, agentIdHex);
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] Step 21.3: 已清理 transcript agent={} (a+16hex={})", agentId, agentIdHex);
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 21.3: transcript 清理失败: {}", e.getMessage());
            }

            // 清理 agent tracking（对齐 CC cleanupAgentTracking）
            // [P-CC-02] FileStateCache API: invalidateAll() → clear() (CC fileStateCache.ts:58-60 命名).
            // [批 edit-gate-session-scope · C] ⭐ 同一性守卫（fail-loud）：readFileState 已<b>会话化</b>
            //   （SessionReadFileStateRegistry，键 = sessionId）。子代理正常拿到的应是本文件
            //   withEffectiveCwd 派生的<b>独立 clone</b>；万一将来有人把会话表直接交给子代理 TUC
            //   （例如删掉 C 处的 cloneFileStateCache），本行的 clear() 会静默清空<b>整个会话</b>
            //   的读状态（主线程 Read 过的文件全部作废）。⇒ 清之前先确认「我拿到的这张」不是
            //   会话注册表里的那一张；是则 log.error + 跳过，绝不静默执行。
            try {
                com.nexusai.application.agent.tool.FileStateCache sessionTable =
                    com.nexusai.application.agent.tool.SessionReadFileStateRegistry.peek(sessionId);
                if (sessionTable != null && sessionTable == subagentCtx.readFileState()) {
                    log.error("[SubagentExecutor] Step 21.4 同一性守卫命中 ⇒ 跳过 clear()：子代理 readFileState "
                        + "与会话级 readFileState 是<b>同一实例</b>（agent={} a+16hex={} sessionId={} 条数={}）"
                        + "—— 清除会作废整个会话的已读状态。请检查 withEffectiveCwd 的 cloneFileStateCache 是否被移除。",
                        agentId, agentIdHex, sessionId, sessionTable.size());
                } else {
                    subagentCtx.readFileState().clear();
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] Step 21.4: 已失效 readFileState agent={} (a+16hex={}) "
                            + "（是子代理自己的副本，非会话表）", agentId, agentIdHex);
                    }
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 21.4: fileState 清理失败: {}", e.getMessage());
            }

            // 释放 initialMessages 数组引用
            initialMessages.clear();

            // [IMP-SP2-08] cleanupAgentTracking 复活：feature('PROMPT_CACHE_BREAK_DETECTION') 开启时
            //   清理 PREVIOUS 中该 agent 的 cache-break tracking（对齐 CC runAgent.ts:824-826，
            //   finally 块内正常/abort/error 三路均执行；feature 默认关 → no-op，默认关零行为变化）。
            // [R3-WF-F REWORK-1] 键回传 packed UUID（agentId.toString()）——写入侧
            //   PromptCacheBreakDetection.getTrackingKey :152 用 agentId 原值作 key；
            //   a+16hex（agentIdHex）传入时 PREVIOUS.remove(a+16hex) 恒 miss → 静默泄漏。
            cleanupAgentTracking(agentId != null ? agentId.toString() : null);

            // 对齐 CC runAgent.ts:843-849 todos cleanup
            // [R3-WF-F REWORK-1] 键回传 packed UUID 字符串——TodoWriteTool:832 todoKey =
            //   ctx.agentId().toString()（packed UUID 字符串），cleanupAgentTodos 必须同键命中
            //   appState.todos 桶；a+16hex 传入 containsKey 恒 false → todo 桶泄漏。
            cleanupAgentTodos(agentId != null ? agentId.toString() : null);

            // 对齐 CC runAgent.ts:851 killShellTasksForAgent
            // [R3-WF-F REWORK-1] 键回传 packed UUID 字符串——BackgroundTaskRunner.killShellTasksForAgent
            //   以 UUID 匹配 task.agentId()（packed UUID）；safeParseUuid(agentIdHex) 抛
            //   IllegalArgumentException → null → 返回 0 no-op → 后台 shell 任务永不终止。
            killShellTasksForAgent(agentId != null ? agentId.toString() : null);

            // 对齐 CC runAgent.ts:852-861 killMonitorMcpTasksForAgent（feature('MONITOR_TOOL') 门控）
            // [R3-WF-F REWORK-1] 同上：packed UUID 字符串对齐 BackgroundTaskRunner UUID 匹配。
            killMonitorMcpTasksForAgent(agentId != null ? agentId.toString() : null);

            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 21: 完整清理已完成 agent={} (a+16hex={})", agentId, agentIdHex);
            }

            // [批 4b-1] 原 spawn 作用域退出复位（restoreCurrentProjectRoot(prevSubagentProjectRoot)）
            //   已删：ThreadLocal 载体删除，本作用域不再持有任何线程槽（用户铁律：会话态一律显式传参）。
        }

        // ── Step 22: extract conclusion ──
        String conclusion = loopResult != null ? loopResult.summaryText() : null;
        // [fix-toolcall-fault B / 返工 R1] **状态保真**：loopResult 的三态逐态传出，
        //   ⛔ 不得塌缩。原实现 `wasAborted ? aborted(...) : completed(...)` 把
        //   runSubagentQueryLoop 产出的 "failed" 吞回 completed ⇒ SubagentTool 的 failed 分支
        //   （finalizeFailed）与 SDK bookend 的 failed 分支**在生产不可达**（修复不生效）。
        String loopStatus = loopResult != null ? loopResult.status() : null;
        boolean wasAborted = "aborted".equals(loopStatus);
        boolean wasFailed = "failed".equals(loopStatus);
        if (conclusion == null || conclusion.isBlank()) {
            conclusion = SUBAGENT_NO_FINAL_ANSWER_PLACEHOLDER;
        }
        log.info("[SubagentExecutor] Step 22: 子 Agent 结束, status={} conclusionLength={}",
                loopStatus != null ? loopStatus : "completed", conclusion.length());

        // s06 P1-2 修补: 返回结构化 SubagentResult (对齐 CC AgentTool.tsx:1253-1260)
        // [Phase A 任务 3] 真实 totalToolUseCount 透传 · 直接复用 loopResult.totalToolUseCount(),
        //   该值已在 runSubagentQueryLoop 末尾从 LoopResult 取出.
        //   loopResult == null 时 (runSubagentQueryLoop 抛异常) 退回到 0 — 与异常路径
        //   保持一致 (异常时无法获得真实 metrics).
        long durationMs = System.currentTimeMillis() - startMs;
        // [R3-WF-F IMP-SUB-12 返工] SubagentResult.agentId 输出 a+16hex（对齐 CC AgentTool.tsx:1253-1260
        //   agentId = earlyAgentId = createAgentId() 格式）。
        String agentIdStr = agentIdHex != null ? agentIdHex : (agentId != null ? agentId.toString() : "");
        int toolUseCount = loopResult != null ? loopResult.totalToolUseCount() : 0;
        // [S4 P1 差异项 2] usage/totalTokens 从 runSubagentQueryLoop 返回透传 (对齐 CC
        //   agentToolUtils.ts:319/355 finalizeAgentTool). [DEC-04] SubagentResult.usage 必填非空
        //   (工厂 requireNonNull), loopResult.usage() 恒非 null → 直接透传; loopResult==null
        //   (异常路径) → EMPTY 零初始化哨兵 (对齐 CC EMPTY_USAGE).
        long totalTokens = loopResult != null ? loopResult.totalTokens() : 0L;
        AgentUsage usage = loopResult != null ? loopResult.usage() : AgentUsage.EMPTY;
        // [冲突裁决·并集] HEAD=IMP-G4 F17 hard_metrics（tengu_agent_tool_completed/terminated +
        //   tengu_cache_eviction_hint，CC finalizeAgentTool agentToolUtils.ts:322-357）；subagent_v3=仅注释
        //   （其 base 无 hard_metrics）。hard_metrics 依赖 method 参数 invokingRequestId 非 ThreadLocal 边，
        //   Step 22 发射无需 AgentContext 作用域，均对齐 CC，故保留 hard_metrics 块。
        //   [R-3] 原子代理边界 tengu_api_success/error 已删除（对齐 CC：logging.ts 仅 3 个 per-LLM-call
        //   事件 query/error/success，:196/:304/:463，无子代理边界事件）；per-LLM-call 事件由
        //   AnthropicSdkProvider 承担（A-13）。
        // [IMP-G4 F17] 完成/终止 hard_metrics · 对齐 CC finalizeAgentTool
        //   （agentToolUtils.ts:322-346 tengu_agent_tool_completed + :349-357 tengu_cache_eviction_hint）
        //   与 sync 终止事件（AgentTool.tsx:1132/1209 tengu_agent_tool_terminated）。
        //   metadata 对齐 CC：agentType/resolvedAgentModel/isBuiltInAgent/isAsync/startTime。
        //   abort → terminated（reason=user_cancel_sync 对齐 AgentTool.tsx:1136）；正常 → completed
        //   + cache_eviction_hint（scope=subagent_end，CC :349-357；last_request_id 需父 requestId，
        //   Java invokingRequestId 为父 request_id，语义等价注入）。
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("agent_type", agentDefinition.agentType());
        metrics.put("model", effectiveModel);
        metrics.put("prompt_char_count", prompt != null ? prompt.length() : 0);
        metrics.put("response_char_count", conclusion != null ? conclusion.length() : 0);
        metrics.put("assistant_message_count", assistantMessageCount);
        metrics.put("total_tool_uses", toolUseCount);
        metrics.put("duration_ms", durationMs);
        metrics.put("total_tokens", totalTokens);
        metrics.put("is_built_in_agent",
            com.nexusai.application.agent.subagent.BuiltInAgents.isBuiltIn(agentDefinition));
        metrics.put("is_async", asyncExecution);
        if (wasAborted) {
            metrics.put("reason", "user_cancel_sync");
            emitAgentMetrics(
                com.nexusai.application.agent.api.AnalyticsTracker.EventName.AGENT_TOOL_TERMINATED,
                metrics);
        } else {
            emitAgentMetrics(
                com.nexusai.application.agent.api.AnalyticsTracker.EventName.AGENT_TOOL_COMPLETED,
                metrics);
            // [IMP-G4 F17] tengu_cache_eviction_hint（CC agentToolUtils.ts:349-357）：
            //   scope='subagent_end' + last_request_id（Java 无逐消息 requestId 暴露，
            //   用父 invokingRequestId 注入近似 — CC lastAssistantMessage.requestId 与
            //   assistantMessage?.requestId 同源）
            Map<String, Object> eviction = new LinkedHashMap<>();
            eviction.put("scope", "subagent_end");
            eviction.put("last_request_id", invokingRequestId != null ? invokingRequestId : "");
            emitAgentMetrics(
                com.nexusai.application.agent.api.AnalyticsTracker.EventName.CACHE_EVICTION_HINT,
                eviction);
        }

        // [restart-rebuild + fix-resume] 终态落盘：写 meta 的 finished:true（合并保留其它键）。
        //   严格区分每轮 idle vs 整个成员终态：teammate 单轮结束只是进 idle 仍运行中，禁止标 finished:true；
        //   teammate 真正终态的 markFinished 由后续 Fix-Lifecycle 在 AutonomousAgentLoop.transitionToTerminal 落盘。
        if (teammateIdentityOverride == null && sessionDir != null && agentIdHex != null && sessionId != null) {
            AgentTranscript.markFinished(sessionDir, sessionId.toString(), agentIdHex);
        }
        // [R-3] 原子代理边界 terminal API 事件已删除（对齐 CC：logging.ts 仅 3 个 per-LLM-call 事件
        //   query/error/success，:196/:304/:463，无子代理边界事件）；此处仅保留 Step 22 结果组装。
        // [Fix-Compact] 每调用显式透传不可变 modelView 快照，杜绝全局/隐式 lastMessages 串台
        List<ChatMessageDto> exportedMessages = loopResult != null ? loopResult.finalMessages() : List.of();
        return wasAborted
                ? SubagentResult.aborted(conclusion, toolUseCount, durationMs, agentIdStr, totalTokens, usage, exportedMessages)
                : wasFailed
                    ? SubagentResult.failed(conclusion, toolUseCount, durationMs, agentIdStr, totalTokens, usage, exportedMessages)
                    : SubagentResult.completed(conclusion, toolUseCount, durationMs, agentIdStr, totalTokens, usage, exportedMessages);
    }

    /**
     * [T1 · A-4] 计算「本次收尾应当清理的 session hook 键」：**继承来的会话键一律不清**（返回 null）。
     *
     * <p><b>WHY（本批新增的唯一「会反向打到 Leader 自身状态」的下游）</b>：
     * <ul>
     *   <li>Step 21.2b 有<b>两条</b>清理：{@code clearSessionHooks(sessionId)} 与
     *       {@code clearSessionHooks(agentId)}。其中「按 sessionId 清」是 <b>Java 独有</b> ——
     *       CC/CCB 的 agent 收尾只清 agentId（上游 {@code Open-ClaudeCode/src/tools/AgentTool/
     *       runAgent.ts:821 clearSessionHooks(rootSetAppState, agentId)}，仅 agentId），sessionId 桶
     *       只在 SessionEnd 清（CCB {@code src/utils/hooks.ts:4298}）。</li>
     *   <li>而本仓子代理的 sessionId <b>是继承来的</b>（createSubagentContext.java:233-234
     *       {@code sessionId = parentToolUseContext.sessionId()}）——普通 Agent-tool 子代理继承主会话、
     *       本批之后 teammate 继承 Leader 会话。⇒ 按它清 = 清<b>Leader 自己</b>的桶，而 Leader 用 skill 时
     *       注册的 frontmatter/运行时 hooks 正是以会话键注册的（RegisterSkillHooks.java:110
     *       经 SkillToolImpl 以 sessionId 注册）⇒ Leader 的 skill hooks 会被子代理/teammate 收尾时清掉。
     *       本批 teammate 由「每会话一次」变为「<b>每轮一次</b>」（{@code runOneTurn} 每轮调
     *       {@code executeTeammateTurn}），若不加这个判据，Leader 的 hooks 会被 teammate 每轮清空一次。</li>
     *   <li>判据 = 「这个 sessionId 是不是我从父 TUC 继承来的」：继承来的不归本 agent 所有
     *       （standalone 路径的 {@code SessionKeys.NO_SESSION} 哨兵桶、以及未来万一出现「子代理自有独立
     *       会话」的形态，都仍然照清）。</li>
     * </ul>
     *
     * <p>⛔ 对齐取舍：sessionId 桶从此只在 SessionEnd 清（= CC/CCB 形态）。代价 = 子代理在**自己这一轮里**
     * 经 skill 注册到父会话键上的临时 hooks 会存活到 SessionEnd（CC 同形，见上引 runAgent.ts:821）。
     *
     * <p>package-private static seam（本类既有惯例，见 {@link #withEffectiveCwd} /
     * {@link #stampSubagentLoopContext}）：Step 21.2b 内联在 22 步主流程里，抽成纯函数后同包单测可直达。
     *
     * @param sessionId         本子代理 TUC 的会话键
     * @param effectiveParentTuc Step 5 生效的父 TUC（null = standalone）
     * @return 应当清理的会话键；null = 不清理（继承来的 / 无会话键）
     */
    static String sessionHookKeyToClear(String sessionId, ToolUseContext effectiveParentTuc) {
        if (sessionId == null) {
            return null;
        }
        if (effectiveParentTuc != null && sessionId.equals(effectiveParentTuc.sessionId())) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 21.2b: session={} 系从父 TUC 继承（非本 agent 自有）"
                    + "⇒ 跳过 clearSessionHooks(sessionId)，仅清 agentId（对齐 CC runAgent.ts:821）",
                    sessionId);
            }
            return null;
        }
        return sessionId;
    }

    /**
     * <b>[fail-loud 判据 · 2026-09-22 用户裁定]</b>「携带 teammateIdentity 但没走父 TUC 通道」⇒ true
     * （调用方 {@code executeStreaming} 方法入口据此抛 {@code MissingLeaderSessionException}）。
     *
     * <p>抽成 package-private static seam 的理由（本类既有惯例，见 {@link #withEffectiveCwd} /
     * {@link #sessionHookKeyToClear}）：断言本体在 22 步流程的入口，若只做「真调一次」的测试，
     * 反向对照必须让流程继续往下跑（依赖未注入的 LLM/mapper，会在更远处以无关异常失败 ⇒ 假绿/假红）。
     * 把判据抽成纯函数后，4 种组合（identity × parent）可**确定性地**各自断言，无需启动流程。
     *
     * <p><b>边界（为什么是这两个条件）</b>：{@code identity != null} = 「这是 teammate 这条路」
     * （teammate 是会话内概念，结构上必然属于某个 Leader 会话 ⇒ 不存在「teammate 无父」的合法形态）；
     * {@code effectiveParentTuc == null} = 「真会走到 no-session 哨兵那一步」。合法降级路径
     * （普通 Agent-tool 子代理 / workflow worker / hook agent / 入站 MCP）identity 恒 null ⇒ 本判据
     * 恒 false ⇒ 仍保留 {@code SessionKeys.NO_SESSION} 哨兵语义，不被本断言波及。
     *
     * @param teammateIdentityOverride 本轮 teammate 身份（null = 非 teammate 路径）
     * @param effectiveParentTuc       per-call 父 TUC ?? 构造器级父 TUC（null = 将走 standalone 哨兵）
     * @return true = 必须 fail-loud（teammate 却无父 TUC）
     */
    static boolean teammateWithoutParentTuc(
            com.nexusai.application.agent.team.TeammateIdentity teammateIdentityOverride,
            ToolUseContext effectiveParentTuc) {
        return teammateIdentityOverride != null && effectiveParentTuc == null;
    }

    /**
     * [Session H5] 清理 sub-agent 的临时 session hooks · 对齐 CC runAgent.ts:822
     * {@code clearSessionHooks} (sessionHooks.ts:437-447).
     *
     * <p>WHY (H5 v2 对抗核验未登记缺口): {@code execute} 的 finally 块 Step 21.2b 调用本方法 —
     * sub-agent 会话结束必须释放注册过的运行时临时 hook (addSessionHook/addFunctionHook 注册的),
     * 否则泄漏到后续会话复用 (注册了永不清理). 抽成 package-private 方法是为了让 finally 接线
     * 可被集成测试直接验证 (SessionHookStoreTest 只有 store 自身单测, 无 SubagentExecutor 接线兜底).
     *
     * <p>[IMPL-10] DEL-L03-04: frontmatter hooks 迁 SessionHookStore 后以 agentId 为 key
     * 注册（对齐 CC registerFrontmatterHooks sessionId=agentId），故两个 key 都要清：
     * sessionId（skill/运行时临时 hooks）+ agentId（frontmatter hooks）。
     *
     * @param sessionId sub-agent 会话 ID (HookRegistry.clearSessionHooks 的 key)
     * @param agentId   sub-agent agent ID (frontmatter hooks 的 key)
     */
    void cleanupSessionHooks(String sessionId, String agentId) {
        if (hookRegistry == null) {
            return;
        }
        if (sessionId != null) {
            try {
                // [session-id-short] sessionId 已 short，直传 clearSessionHooks
                hookRegistry.clearSessionHooks(sessionId);
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] Step 21.2b: 已清理 session hooks session={}", sessionId);
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 21.2b: clearSessionHooks(sessionId) 失败: {}", e.getMessage());
            }
        }
        if (agentId != null) {
            try {
                // [agentid-cc-align] frontmatter hooks 与 a+16hex 键同源（Step 13 agentIdHex）。
                hookRegistry.clearSessionHooks(agentId);
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] Step 21.2b: 已清理 frontmatter session hooks agent={}",
                        agentId);
                }
            } catch (Exception e) {
                log.warn("[SubagentExecutor] Step 21.2b: clearSessionHooks(agentId) 失败: {}", e.getMessage());
            }
        }
    }

    /**
     * [P1-6-CLEANUP-1] 清理子 agent 的 invokedSkills · 对齐 CC {@code clearInvokedSkillsForAgent}
     * (bootstrap/state.ts:1557-1563)。
     *
     * <p>权威清理接线点：{@link #runSubagentQueryLoop} finally 调用本方法，覆盖 CC 4 个调用方
     * （fork/通用/后台/失败子 agent 全部终结于 runSubagentQueryLoop 的隔离 state）：
     * <ul>
     *   <li>CC SkillTool.ts:287 — fork 子 agent finally {@code clearInvokedSkillsForAgent(agentId)}</li>
     *   <li>CC AgentTool.tsx:1032 — 后台化 agent finally {@code clearInvokedSkillsForAgent(syncAgentId)}</li>
     *   <li>CC AgentTool.tsx:1187 — 子 agent 完成路径
     *       （注释 'Clean up scoped skills so they don't accumulate in the global map'）</li>
     *   <li>CC agentToolUtils.ts:683 — killed/failed 路径 finally
     *       {@code clearInvokedSkillsForAgent(agentIdForCleanup)}</li>
     * </ul>
     *
     * <p>隔离 state（{@code runSubagentQueryLoop} 构造）即子 agent 写入侧落点 —— 子 agent 完成
     * 或失败后释放其 skill 全文（每条含完整 skill content，杜绝累积泄漏 / stale skill 注入）。
     * package-private 供同包测试直测（对齐 {@link #cleanupSessionHooks} 既有可测约定）。
     *
     * @param state   子 agent 隔离 AgentState（{@code runSubagentQueryLoop} 内构造）
     * @param agentId 子 agent UUID
     */
    void cleanSubagentInvokedSkills(AgentState state, String agentId) {
        if (state == null || agentId == null) {
            return;
        }
        int removed = state.getInvokedSkillsForAgent(agentId).size();
        state.clearInvokedSkillsForAgent(agentId);
        if (log.isDebugEnabled()) {
            log.debug("[P1-6-CLEANUP-1] 子 agent 完成/失败，清理 invokedSkills agent={} removed={}",
                    agentId, removed);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // P2.2: SkillTool fork mode 入口 · 对齐 CC SkillTool.ts:622-632 executeForkedSkill
    // ════════════════════════════════════════════════════════════════════════

    /**
     * executeForkedSkill · 对齐 CC SkillTool.ts:122-289 executeForkedSkill()
     * for-await runAgent + onProgress (子任务 a: skill_progress 上报).
     *
     * <p>复用 {@link #execute(String, String, String, ForkPathParams)} 22 步主流程（隔离 sub-agent
     * 上下文 + 独立 transcript + 独立 hook）, 但 prompt 由 caller 构造（CC: 注入技能
     * 内容到 system prompt 后整个调用 delegation）. agent 类型来自
     * {@link Command#getAgent()}（缺省 "general-purpose"）.
     *
     * <p>[P1-18] 新增 fork 工具授权: 读取 {@code skill.getAllowedTools()} 经
     * {@code executeStreaming} 内部 8 参重载透传, 使 fork 子代理 getAppState 被
     * {@link #createForkGetAppStateWithAllowedTools} 包装 (对齐 CC forkedAgent.ts:203-209
     * {@code allowedTools = parseToolListFromCLI(command.allowedTools ?? [])} +
     * {@code modifiedGetAppState = createGetAppStateWithAllowedTools(...)}).
     * 旧 4 参兼容壳已删除 (对齐 CC 单一 executeForkedSkill 签名, grep 自验零外部调用方).
     *
     * @param prompt      技能内容 (CC original: skillContent, forkedAgent.ts:224)
     * @param skill       技能命令 (读取 agent 类型 / 模型覆盖 / allowedTools / effort)
     * @param args        用户传入 args（仅日志记录）
     * @param parentTuc   父 Agent ToolUseContext（透传, 不再丢弃）· CC original: toolUseContext
     *                    (SkillTool.ts:226-229 runAgent toolUseContext: {...context, ...})
     * @param messageSink 逐消息回调 (null = 非流式) · 对齐 CC runAgent.ts:748-806 for-await yield,
     *                    供 caller (SkillToolImpl) 检测 tool 内容并上报 skill_progress (SkillTool.ts:240-261)
     * @return SubagentResult（与 {@link #execute} 22 步流程同结构）
     */
    public SubagentResult executeForkedSkill(String prompt, Command skill, String args,
                                            ToolUseContext parentTuc,
                                            Consumer<SubagentMessage> messageSink) {
        String subagentType = skill.getAgent() != null && !skill.getAgent().isBlank()
                ? skill.getAgent()
                : BuiltInAgents.GENERAL_PURPOSE;
        String modelOverride = skill.getModel();
        // [P1-18] fork 工具授权: skill frontmatter allowedTools → executeStreaming 透传
        //   (对齐 CC forkedAgent.ts:203 allowedTools = parseToolListFromCLI(command.allowedTools ?? [])).
        List<String> forkAllowedTools = skill.getAllowedTools() != null
                ? skill.getAllowedTools() : List.of();
        log.info("[SubagentExecutor] executeForkedSkill: skill='{}' subagentType='{}' model='{}' argsLen={} "
                + "effort={} allowedTools={}",
                skill.getName(), subagentType, modelOverride,
                args != null ? args.length() : 0, skill.getEffort(), forkAllowedTools);
        // 对齐 CC SkillTool.ts:208-212: skill.effort 非空 → 经 executeStreaming 内部重载合并进 agentDefinition.
        //   forkParams=null → 非 fork path (SkillTool 走普通 subagent, 不触发 fork 缓存共享前缀)
        return executeStreaming(prompt, subagentType, modelOverride, null, messageSink,
                skill.getEffort(), parentTuc, forkAllowedTools, null, null, null, null, null);
    }

    /**
     * [P1-18] 创建携带 allowedTools 的 fork getAppState 包装 · CC original:
     * {@code createGetAppStateWithAllowedTools(baseGetAppState, allowedTools)} (forkedAgent.ts:147-171).
     *
     * <p><b>CC 真源 (Read 实证)</b>:
     * <ol>
     *   <li>{@code if (allowedTools.length === 0) return baseGetAppState} (:151 no-op 守卫)</li>
     *   <li>{@code return () => { const appState = baseGetAppState(); return {...appState,
     *       toolPermissionContext: {...appState.toolPermissionContext, alwaysAllowRules:
     *       {...appState.toolPermissionContext.alwaysAllowRules, command: [...new Set([
     *       ...(appState.toolPermissionContext.alwaysAllowRules.command || []), ...allowedTools])]}}}}}
     *       (:153-166) — 把 allowedTools 去重合入 appState.toolPermissionContext.alwaysAllowRules.command</li>
     * </ol>
     *
     * <p><b>Java 表示</b>: getAppState 是 {@code Function<Map,Map>} (取 prev 快照返回 next 快照),
     * base 快照 = {@code baseGetAppState.apply(prev)}; 合并语义复用
     * {@link SkillToolImpl#mergeAllowedToolsIntoAppState} (package-private 单源, 避免双实现漂移),
     * 把 allowedTools 以 whole-tool ALLOW rule 并入快照 toolPermissionContext.alwaysAllowRules[COMMAND]
     * (去重). 消费方 {@code AgentLoopContext.mergeAppStateCommandRules} (:1140-1160) 逐轮读
     * {@code baseTuc.getAppState().apply(null)} 快照的 COMMAND 桶并入 fork 子代理 per-turn permCtx
     * → 技能声明工具在 fork 子代理内不再被权限层阻断.
     *
     * @param baseGetAppState 基础 getAppState (父 TUC.getAppState 桥接会话 appStateRef)
     * @param allowedTools    skill frontmatter allowedTools (CC original: parseToolListFromCLI 输出,
     *                        forkedAgent.ts:203); null/空 → no-op 原样返回 base
     * @param currentMode     父 TUC 有效权限模式（base 快照无 toolPermissionContext 时占位 ctx 的 mode
     *                        来源; [coordinator-bypass-inherit 2026-11-26] 防 DEFAULT 占位压掉会话 bypass）
     * @return 包装后 getAppState; allowedTools 空时返回原函数 (no-op 守卫, 对齐 :151)
     */
    static Function<Map<String, Object>, Map<String, Object>> createForkGetAppStateWithAllowedTools(
            Function<Map<String, Object>, Map<String, Object>> baseGetAppState,
            List<String> allowedTools, PermissionMode currentMode) {
        if (allowedTools == null || allowedTools.isEmpty()) {
            // CC forkedAgent.ts:151 no-op 守卫: allowedTools 空 → 原样返回 baseGetAppState
            return baseGetAppState;
        }
        return prev -> {
            Map<String, Object> baseSnapshot = baseGetAppState != null ? baseGetAppState.apply(prev) : null;
            // 复用 SkillToolImpl.mergeAllowedToolsIntoAppState 单源合并语义 (CC :160-166 command 桶去重)
            return SkillToolImpl.mergeAllowedToolsIntoAppState(baseSnapshot, allowedTools, currentMode);
        };
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 2 helper: resolve AgentDefinition
    // ════════════════════════════════════════════════════════════════════════

    // ════════════════════════════════════════════════════════════════════════
    // Step 2 helper: resolve AgentDefinition
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 解析 AgentDefinition · CC original: {@code activeAgents.find} (AgentTool.tsx:286)。
     *
     * <p>W-2a 可见性提升：由 package-private 扩为 public，供
     * {@link com.nexusai.application.agent.workflow.agent.ClaudeCodeBackendAdapter#resolveAgentDefinition}
     * （跨包，workflow.agent 域）复用 CC claudeCodeBackend.ts:47-56 的 activeAgents.find 语义。
     * 仅放宽访问修饰符，签名/行为不变（LOW risk）。
     */
    public AgentDefinition resolveAgentDefinition(String agentType) {
        // [ODF-C3] 附加 agents map 优先命中（对齐 CC print.ts:4381-4383 request.agents 并入
        //   子 Agent agents 列表 — SDK 传入 flagSettings agent 在子 loop 最局部可达）。
        if (additionalAgentDefinitions != null && agentType != null) {
            AgentDefinition extra = additionalAgentDefinitions.get(agentType);
            if (extra != null) {
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] resolveAgentDefinition 命中附加 agent: type={} source={}",
                        agentType, extra.source());
                }
                return extra;
            }
        }
        // [FIX-AM REQ-M-19] 生产接线：自定义 agent 解析器优先（SubagentTool 注入
        //   agentRegistry::findAgent，对齐 CC AgentTool.tsx:286 activeAgents.find）。
        //   自定义 memory agent（.claude/agents/*.md 带 memory 字段）由此可达，
        //   不再因仅查 BuiltInAgents 返回 null → AgentNotFoundException。
        if (agentDefinitionResolver != null && agentType != null) {
            AgentDefinition custom = agentDefinitionResolver.apply(agentType);
            if (custom != null) {
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] resolveAgentDefinition 命中自定义 agent: type={} source={}",
                        agentType, custom.source());
                }
                return custom;
            }
        }
        AgentDefinition builtIn = BuiltInAgents.get(agentType);
        if (builtIn != null) return builtIn;
        return null;
    }

    /**
     * 「可用 Agent types」列表 · 用于 AgentNotFoundException 的可操作提示。
     *
     * <p>[external-agent 2026-11-04] 原实现只列 {@code BuiltInAgents} ⇒ 自定义 md agent 与
     * 外部运行时 agent 明明在本会话 registry 里，报错却说「不存在」，会把模型引向
     * 「这个类型根本没做」的错误判断。现改为：registry 全量（含 per-session 自定义/外部）优先。
     */
    private String availableAgentTypesFor(String requestedType) {
        if (additionalAgentDefinitions != null && !additionalAgentDefinitions.isEmpty()) {
            return additionalAgentDefinitions.keySet().stream()
                    .sorted()
                    .collect(java.util.stream.Collectors.joining(", "));
        }
        return BuiltInAgents.getBuiltInAgents().stream()
                .map(AgentDefinition::agentType)
                .sorted()
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * 外部后端的任务描述（写 transcript meta 标题）。
     *
     * <p>本入口（{@code executeStreaming}）签名里没有 description —— 它属于工具层参数。
     * 用 prompt 首行截断是诚实的近似，⛔ 不要为此改动总入口签名。
     */
    private static String descriptionForExternal(String prompt, String agentType) {
        if (prompt == null || prompt.isBlank()) return agentType;
        String firstLine = prompt.lines().findFirst().orElse(prompt).trim();
        return firstLine.length() <= 120 ? firstLine : firstLine.substring(0, 120) + "…";
    }

    /**
     * [P0-1] effort 合并 · 对齐 CC SkillTool.ts:208-212 ({@code {...baseAgent, effort: command.effort}}).
     *
     * <p>CC 对象展开 ({@code ...baseAgent}) 等价 Java 端 Builder 全字段复制 + effort 覆盖.
     * {@link #resolveAgentDefinition} 经 [FIX-AM] agentDefinitionResolver 可产出自定义 agent;
     * 本方法仅 BuiltIn 分支做 Builder 全字段复制 (自定义 agent 已含自身 effort, 原样返回 fail-safe).
     *
     * @param base   基础 AgentDefinition (BuiltIn)
     * @param effort skill frontmatter effort 值 (Command.getEffort, Command.java:172)
     * @return 携带 effort 的新 AgentDefinition; 非 BuiltIn 类型原样返回
     */
    private static AgentDefinition withEffort(AgentDefinition base, String effort) {
        if (base instanceof AgentDefinition.BuiltInAgentDefinition b) {
            return AgentDefinition.BuiltInAgentDefinition.builder(
                    b.agentType(), b.whenToUse(), (modelId, dirs) -> b.getSystemPrompt(modelId, dirs))
                .tools(b.tools().orElse(null))
                .disallowedTools(b.disallowedTools().orElse(null))
                .skills(b.skills().orElse(null))
                .mcpServers(b.mcpServers().orElse(null))
                .hooks(b.hooks().orElse(null))
                .color(b.color().orElse(null))
                .model(b.model().orElse(null))
                .effort(effort)
                .permissionMode(b.permissionMode().orElse(null))
                .maxTurns(b.maxTurns().orElse(null))
                .criticalSystemReminder_EXPERIMENTAL(b.criticalSystemReminder_EXPERIMENTAL().orElse(null))
                .requiredMcpServers(b.requiredMcpServers().orElse(null))
                .background(b.background().orElse(null))
                .initialPrompt(b.initialPrompt().orElse(null))
                .memory(b.memory().orElse(null))
                .isolation(b.isolation().orElse(null))
                .omitClaudeMd(b.omitClaudeMd().orElse(null))
                .build();
        }
        return base;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 5 helper: resolvePermissionMode
    // ════════════════════════════════════════════════════════════════════════

    /**
     * [H9 v3 Gap①] 计算子 agent 最终生效的 permissionMode · 对齐 CC runAgent.ts:419-432.
     *
     * <p><b>WHY (H9 v3 对抗核验缺口①)</b>: CC 真源 — fork 子 agent 的
     * {@code agentPermissionMode = agentDefinition.permissionMode} (ForkSubagent 固定 "bubble")，
     * 覆盖子 {@code toolPermissionContext.mode}，但父 mode 为 {@code bypassPermissions /
     * acceptEdits / auto} 时父优先级更高不覆盖 (runAgent.ts:424-431)。本方法封装该覆盖决策，
     * 供 {@link #runSubagentQueryLoop} 应用到子 base TUC，让 BUBBLE 真正落到生产 TUC
     * （此前 resolvePermissionMode 结果只传参不落地）。
     *
     * @param agentDefinition 子 agent 定义 (读 permissionMode 是否显式定义)
     * @param resolvedMode    {@link #resolvePermissionMode(AgentDefinition)} 的解析结果
     *                        (agent 显式定义时的值; 未定义时为 DEFAULT)
     * @param parentMode      父 agent 的 permissionMode (子 TUC 当前继承值)
     * @return 最终生效的 permissionMode (agent 未定义 → 继承父; 父高优先级 → 父; 否则 → resolved)
     */
    static PermissionMode resolveEffectiveForkMode(AgentDefinition agentDefinition,
            PermissionMode resolvedMode, PermissionMode parentMode) {
        if (agentDefinition == null || agentDefinition.permissionMode().isEmpty()) {
            // agent 未定义 → 继承父 (子 TUC 已从父继承, 无需覆盖)
            return parentMode;
        }
        if (parentMode == PermissionMode.BYPASS_PERMISSIONS
                || parentMode == PermissionMode.ACCEPT_EDITS
                || parentMode == PermissionMode.AUTO) {
            // 父优先级更高 (CC runAgent.ts:424-431): bypassPermissions/acceptEdits/auto 不覆盖
            return parentMode;
        }
        return resolvedMode;
    }

    /**
     * [B-2] 计算子 agent 的 shouldAvoidPermissionPrompts · 对齐 CC runAgent.ts:440-451.
     *
     * <p><b>WHY (B-2 死参数收尾)</b>: 旧实现 {@code shouldAvoidPermissionPrompts = isAsync}
     * 漏掉 CC 的 bubble 例外, 且结果只传参不落地 (runSubagentQueryLoop 函数体未使用) —
     * 死参数. CC 真源 ({@code runAgent.ts:440-451}):
     * <pre>
     *   shouldAvoidPrompts = canShowPermissionPrompts !== undefined
     *     ? !canShowPermissionPrompts
     *     : (agentPermissionMode === 'bubble' ? false : isAsync)
     * </pre>
     * Java {@link AgentDefinition} 无 {@code canShowPermissionPrompts} 字段 (完整透传
     * 留 P3, H9-GAP-6 已文档化) → 本方法实现降级公式:
     * <ul>
     *   <li>agent 定义 mode == BUBBLE (fork 子 agent, CC forkSubagent.ts:67) → false
     *       (bubble 冒泡到父终端恒可弹窗, CC :443-445)</li>
     *   <li>其余 → isAsync (同步子 agent 可弹窗; 异步后台 agent 无 UI → 自动拒绝)</li>
     * </ul>
     *
     * @param agentPermissionMode 子 agent 定义解析出的 permissionMode (CC agentPermissionMode)
     * @param isAsync             是否异步后台 agent (CC isAsync)
     * @return 是否自动拒绝权限弹窗
     */
    static boolean resolveShouldAvoidPermissionPrompts(PermissionMode agentPermissionMode, boolean isAsync) {
        return agentPermissionMode != PermissionMode.BUBBLE && isAsync;
    }

    /**
     * 解析 agent 定义的 permissionMode 字符串 → {@link PermissionMode}（单一判据）。
     *
     * <p><b>判据① · CC 用户可寻址模式串</b>：走 {@link PermissionMode#fromString}，逐串镜像 CC
     * {@code permissionModeFromString}（PermissionMode.ts:112-116）的运行时集合
     * {@code PERMISSION_MODES = INTERNAL_PERMISSION_MODES}（types/permissions.ts:34-41）
     * = 5 个 external（acceptEdits / bypassPermissions / default / dontAsk / plan）+ auto；
     * <b>大小写敏感</b>；未识别 → default（不抛、不返 null）。
     *
     * <p>旧实现 {@code PermissionMode.valueOf(mode.toUpperCase())} 是**另一套判据**，且因枚举名
     * 带下划线（ACCEPT_EDITS / BYPASS_PERMISSIONS / DONT_ASK）而认不出对应的 CC 串
     * （acceptEdits / bypassPermissions / dontAsk）→ 三个**合法**串被静默折叠为 DEFAULT
     * （= 同一能力两套判据，本仓 R7）。
     *
     * <p><b>判据② · fork 专用 'bubble'</b>：CC 的 fork agent 定义是**程序化构造**的，
     * permissionMode 直接赋 {@code 'bubble'}，消费侧按原值使用（runAgent.ts:424
     * {@code agentPermissionMode = agentDefinition.permissionMode}；:443
     * {@code agentPermissionMode === 'bubble'}）—— CC 侧类型即 PermissionMode，无需字符串解析。
     * Java {@code AgentDefinition.permissionMode()} 是 String，故此处必须显式保留同义映射：
     * 否则 {@link ForkSubagent#PERMISSION_MODE} 会被折叠为 DEFAULT，fork 子 agent 权限冒泡失效
     * （{@link #resolveShouldAvoidPermissionPrompts} 与 {@code resolveEffectiveForkMode} 依赖 BUBBLE）。
     *
     * <p>注意 {@code 'bubble'} <b>不在</b> CC 的可寻址集合内（types/permissions.ts:34-41 注释自述
     * 「Runtime validation set: modes that are user-addressable」不含 bubble），故它是独立判据而非
     * 集合成员。
     *
     * @param agentDefinition 子代理定义
     * @return 已识别模式；未声明 → DEFAULT；真非法串 → DEFAULT + WARN
     */
    PermissionMode resolvePermissionMode(AgentDefinition agentDefinition) {
        String mode = agentDefinition.permissionMode().orElse(null);
        if (mode == null) return PermissionMode.DEFAULT;

        PermissionMode resolved = PermissionMode.fromString(mode);
        // fromString 对「字面量 'default'」与「未识别串」都返回 DEFAULT，需区分二者才能判断
        // 是否真非法。该判据直接派生自 fromString 本身（同源），不会与它漂移出两套名单。
        if (resolved == PermissionMode.DEFAULT && !"default".equals(mode)) {
            if (ForkSubagent.PERMISSION_MODE.equals(mode)) {
                return PermissionMode.BUBBLE;
            }
            // [SEC-FAIL-LOUD] 真非法串（CC 也不认）不得静默降级：agent 声明的权限模式落了空却零
            // 日志，事后无法反查「为什么这个 agent 的 permissionMode 没生效」。CC 同向（未识别 →
            // 'default'），本仓按 2026-09-13 裁定把级别升到 WARN 并写明原始值。
            log.warn("[SubagentExecutor] agent '{}' 的 permissionMode '{}' 既非 CC 权限模式串"
                + "（acceptEdits/bypassPermissions/default/dontAsk/plan/auto），也非 fork 专用 'bubble'"
                + " → 降级为 DEFAULT (对齐 CC PermissionMode.ts:112-116 未识别 → 'default')",
                agentDefinition.agentType(), mode);
            return PermissionMode.DEFAULT;
        }
        return resolved;
    }

    // ════════════════════════════════════════════════════════════════════════
    // S3 fork 缓存共享 helpers (对齐 CC runAgent.ts:508-509/682-684/694/866-904 + AgentTool.tsx:512/630/632)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Step 9 决策: agentSystemPrompt 来源 · 对齐 CC runAgent.ts:508-509
     * ({@code agentSystemPrompt = override?.systemPrompt ? override.systemPrompt : ...}).
     *
     * <p>fork path + forkParentSystemPrompt 非空 → 直接用父 rendered bytes (prompt cache 共享前提,
     * 跳过 buildAgentSystemPrompt 重新构造); 否则返回 {@code computedAgentSystemPrompt.get()}
     * (非 fork path / fork 但父提示缺失). 第三参为 Supplier 而非 String — CC 三元短路右侧
     * 不求值, 惰性化对齐 (C-7 残留清理), fork path 不执行 buildAgentSystemPrompt.
     *
     * <p>[RES-SP31-1 返工] append 为 fork-only：CC 真源复验确认 append 内容仅经
     * buildEffectiveSystemPrompt（systemPrompt.ts:115-122）达 fork 路径（resumeAgent.ts:135-141 在
     * isResumedFork 内）；非 fork resume override:undefined（resumeAgent.ts:183-185）→
     * runAgent.ts:508-518 getAgentSystemPrompt（:906-924 = [agentPrompt] + env）不含 append。故此处
     * 不追加 append：非 fork resume 返回 computed 原样；fork resume 的 forkParentSystemPrompt
     * （ResumeService rendered 补 append / 重建路径已含 append）原样直用，无重复追加。
     *
     * @param isForkPath              fork 路径标志
     * @param forkParams              fork 缓存共享参数 (forkParentSystemPrompt + resume 字段来源)
     * @param computedAgentSystemPrompt 非 fork path 的 buildAgentSystemPrompt 输出
     * @return 最终 agentSystemPrompt
     */
    static String resolveForkAgentSystemPrompt(boolean isForkPath, ForkPathParams forkParams,
            java.util.function.Supplier<String> computedAgentSystemPrompt) {
        if (isForkPath && forkParams != null
                && forkParams.forkParentSystemPrompt() != null
                && !forkParams.forkParentSystemPrompt().isBlank()) {
            String parentPrompt = forkParams.forkParentSystemPrompt();
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] fork path: agentSystemPrompt 采用父 rendered bytes "
                        + "长度={}, 跳过 buildAgentSystemPrompt (prompt cache 共享前提, CC runAgent.ts:508-509)",
                    parentPrompt.length());
            }
            return parentPrompt;
        }
        String computed = computedAgentSystemPrompt.get();
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] 非 fork path: agentSystemPrompt 由 buildAgentSystemPrompt "
                    + "构造长度={}", computed.length());
        }
        return computed;
    }

    /**
     * Step 10 fork 前缀装配 · 对齐 CC runAgent.ts:370-373 + AgentTool.tsx:512/630.
     *
     * <p>WHY 缓存共享 (决策 1 目标 1+3): {@code initialMessages =
     * [...filterIncompleteToolCalls(forkContextMessages), ...buildForkedMessages(prompt, assistantMessage)]}.
     * forkContextMessages 是父对话历史, 经 {@link #filterIncompleteToolCalls} 剔除含未配对 tool_use
     * 的 assistant 消息 (避免 API 拒绝残缺序列); promptMessages 由 {@link ForkSubagentMessages#buildForkedMessages}
     * 构造 [克隆 assistant (tool_use) + tool_result 占位 + directive] — 激活 dead code.
     *
     * <p>边界: assistantMessage null / 非 {@link ForkSubagentMessages.AssistantMessage} → 降级纯
     * user 消息 (不 NPE, 对齐 CC forkSubagent.ts:127-139 无 tool_use 边界逻辑).
     *
     * @param prompt      用户指令 (buildForkedMessages directive)
     * @param forkParams  fork 缓存共享参数 (forkContextMessages + assistantMessage 来源)
     * @return initialMessages 前缀 Map 列表 (contextMessages + promptMessages)
     */
    static List<Map<String, Object>> assembleForkInitialMessages(String prompt, ForkPathParams forkParams) {
        List<Map<String, Object>> maps = new ArrayList<>();
        // 1. contextMessages = filterIncompleteToolCalls(forkContextMessages) 转 Map (CC runAgent.ts:370-371)
        List<?> rawContext = forkParams != null ? forkParams.forkContextMessages() : List.of();
        List<ChatMessageDto> contextMessages = filterIncompleteToolCalls(rawContext);
        for (ChatMessageDto cm : contextMessages) {
            maps.add(chatMessageToMap(cm));
        }
        // 2. promptMessages = buildForkedMessages(prompt, assistantMessage) 转 Map (CC AgentTool.tsx:512)
        ForkSubagentMessages.Message assistantMessage = forkParams != null ? forkParams.assistantMessage() : null;
        if (assistantMessage instanceof ForkSubagentMessages.AssistantMessage forkAssistant) {
            List<ForkSubagentMessages.Message> forkedMessages =
                ForkSubagentMessages.buildForkedMessages(prompt, forkAssistant);
            maps.addAll(toInitialMessageMaps(forkedMessages));
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] fork 缓存共享: buildForkedMessages 调用, "
                        + "forkContextMessages.size={} (过滤后 {}), forkedMessages.size={}",
                    rawContext.size(), contextMessages.size(), forkedMessages.size());
            }
        } else {
            // 边界: assistantMessage 缺失 → 降级纯 user 消息 (不 NPE)
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("role", "user");
            fallback.put("content", prompt);
            maps.add(fallback);
            if (log.isWarnEnabled()) {
                log.warn("[SubagentExecutor] fork path 但 assistantMessage 缺失, 降级为纯 user 消息 (不 NPE)");
            }
        }
        return maps;
    }

    /**
     * 剔除含未配对 tool_use 的 assistant 消息 · 对齐 CC runAgent.ts:866-904 filterIncompleteToolCalls.
     *
     * <p>WHY: fork 子 agent 的 initialMessages 前缀来自父对话历史 (forkContextMessages), 若其中
     * assistant 消息含 tool_use 但无对应 tool_result (压缩/中断残留), API 会拒绝残缺 tool_use 序列.
     * CC 收集有结果的 tool_use_id (tool_result 的 tool_use_id), 剔除含未配对 tool_use 的 assistant
     * 消息 (runAgent.ts:875-904).
     *
     * <p><b>@SharedLogic</b>: 算法委托 {@link MessageFilters#filterIncompleteToolCallsImpl} 单源,
     * 与 {@code MessageFilters.filterIncompleteToolCalls(List<AgentMessage>)} 共用同一实现, 两路语义
     * 等价对齐 CC runAgent.ts:866-904. 本方法仅做 ChatMessageDto accessor 适配 + 既有 fail-loud
     * 契约 (非 ChatMessageDto 元素剔除, rawContext 实际全为 ChatMessageDto 故此分支 dead).
     *
     * <p>类型映射: CC 端 tool_result 在 user 消息 content 内 (Anthropic 风格 BetaBlock[]);
     * Java 端 ChatMessageDto role=tool 消息的 toolCallId 即对应 tool_result 的 tool_use_id.
     * 泛型 accessor 方案不转类型, 字段零丢失 (reasoning/isError 等保留).
     *
     * @param messages 父对话历史 (List&lt;?&gt; 实为 List&lt;ChatMessageDto&gt;); null/空 → 空列表
     * @return 过滤后的消息列表 (非 assistant 消息 + toolCalls 全配对的 assistant 消息)
     */
    static List<ChatMessageDto> filterIncompleteToolCalls(List<?> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        // 保留既有 fail-loud 契约: 非 ChatMessageDto 元素剔除 (rawContext 实际全为 ChatMessageDto,
        // 此分支 dead, 但保留契约以防回归). 仅 ChatMessageDto 元素进入单源算法.
        List<ChatMessageDto> dtos = new ArrayList<>(messages.size());
        for (Object m : messages) {
            if (m instanceof ChatMessageDto dto) {
                dtos.add(dto);
            }
        }
        List<ChatMessageDto> filtered = MessageFilters.filterIncompleteToolCallsImpl(
            dtos,
            d -> d.role() == null ? null : d.role().name().toLowerCase(),
            ChatMessageDto::toolCallId,
            d -> d.toolCalls() == null ? null : d.toolCalls().stream().map(ToolCallDto::id).toList());
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] filterIncompleteToolCalls 委托 MessageFilters 单源, rawContext.size={}, 过滤后 size={}",
                messages.size(), filtered.size());
        }
        return filtered;
    }

    /**
     * ForkSubagentMessages.Message → initialMessages Map · 对齐 CC forkSubagent.ts:107-169.
     *
     * <p>Anthropic SDK BetaBlock[] → Java 消息 Map: assistant 消息的 tool_use 块 → toolCalls 键
     * (供 convertToChatMessageDto 还原 → provider 序列化 tool_use); user 消息的 tool_result 块 →
     * 独立 tool-role Map (toolCallId 键, 供 provider 序列化 tool_result), text 块 → user-role Map.
     *
     * @param messages buildForkedMessages 输出
     * @return initialMessages 格式 Map 列表
     */
    static List<Map<String, Object>> toInitialMessageMaps(List<ForkSubagentMessages.Message> messages) {
        List<Map<String, Object>> maps = new ArrayList<>();
        if (messages == null) {
            return maps;
        }
        for (ForkSubagentMessages.Message m : messages) {
            if (m instanceof ForkSubagentMessages.AssistantMessage am) {
                Map<String, Object> assistantMap = new LinkedHashMap<>();
                assistantMap.put("role", "assistant");
                StringBuilder text = new StringBuilder();
                List<Map<String, Object>> toolCalls = new ArrayList<>();
                for (ForkSubagentMessages.ContentBlock block : am.content()) {
                    if (block instanceof ForkSubagentMessages.BetaTextBlock tb) {
                        if (tb.text() != null && !tb.text().isBlank()) {
                            text.append(tb.text()).append("\n");
                        }
                    } else if (block instanceof ForkSubagentMessages.BetaToolUseBlock tu) {
                        Map<String, Object> tc = new LinkedHashMap<>();
                        tc.put("id", tu.id());
                        tc.put("name", tu.name());
                        tc.put("arguments", tu.input() != null ? tu.input().toString() : "{}");
                        toolCalls.add(tc);
                    }
                }
                if (text.length() > 0) {
                    assistantMap.put("content", text.toString().trim());
                }
                if (!toolCalls.isEmpty()) {
                    assistantMap.put("toolCalls", toolCalls);
                }
                maps.add(assistantMap);
            } else if (m instanceof ForkSubagentMessages.UserMessage um) {
                for (ForkSubagentMessages.ContentBlock block : um.content()) {
                    if (block instanceof ForkSubagentMessages.BetaToolResultBlock tr) {
                        Map<String, Object> toolMap = new LinkedHashMap<>();
                        toolMap.put("role", "tool");
                        toolMap.put("toolCallId", tr.toolUseId());
                        toolMap.put("content", ForkSubagentMessages.FORK_PLACEHOLDER_RESULT);
                        maps.add(toolMap);
                    } else if (block instanceof ForkSubagentMessages.BetaTextBlock tb) {
                        Map<String, Object> userMap = new LinkedHashMap<>();
                        userMap.put("role", "user");
                        userMap.put("content", tb.text() != null ? tb.text() : "");
                        maps.add(userMap);
                    }
                }
            }
        }
        return maps;
    }

    /**
     * resume 消息链 → initialMessages Map · 对齐 CC resumeAgent.ts:166-171 promptMessages 透传
     * (transcript 消息直用, 不二次过滤).
     *
     * <p>AgentMessage → initialMessages 格式 Map (供 {@link #convertToChatMessageDto} 还原):
     * <ul>
     *   <li>user/assistant/system → {role, content}</li>
     *   <li>assistant 含 toolCalls → 追加 toolCalls 键 (id/name/arguments) — provider 序列化 tool_use 块</li>
     *   <li>tool → {role=tool, toolCallId, content, isError=isApiError} — provider 序列化 tool_result</li>
     * </ul>
     * transcript 内部字段 (agentId/isSidechain/uuid/parentUuid) 剥离 — 对齐 CC resume 只取
     * messages 的 role/content/tool_use/tool_result 语义, uuid 链由 Step 19.5 重建.
     *
     * @param messages 三层过滤后的 AgentMessage 列表 (resumeAgent.ts:70-74)
     * @return initialMessages 格式 Map 列表
     */
    static List<Map<String, Object>> resumedMessagesToMaps(List<AgentMessage> messages) {
        List<Map<String, Object>> maps = new ArrayList<>();
        if (messages == null) {
            return maps;
        }
        for (AgentMessage m : messages) {
            if (m == null) {
                continue;
            }
            Map<String, Object> map = new LinkedHashMap<>();
            if (m.uuid() != null && !m.uuid().isBlank()) {
                map.put("uuid", m.uuid());
            }
            String role = m.role() != null ? m.role() : "user";
            map.put("role", role);
            String content = m.content() != null ? m.content() : "";
            map.put("content", content);
            if (m.reasoning() != null && !m.reasoning().isBlank()) {
                map.put("reasoning", m.reasoning());
            }
            if (m.isMeta()) {
                map.put("isMeta", true);
            }
            if (m.author() != null && !m.author().isBlank()) {
                map.put("author", m.author());
            }
            if (m.subtype() != null && !m.subtype().isBlank()) {
                map.put("subtype", m.subtype());
                if (com.nexusai.application.agent.compact.CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype())) {
                    // 压缩边界显式 parentUuid=null，切断 --continue 回溯链以保留审计历史同时避免重启回填旧全量
                    map.put("parentUuid", null);
                }
                if (com.nexusai.application.agent.compact.CompactConversation.SUMMARY_SUBTYPE.equals(m.subtype())) {
                    map.put("isCompactSummary", true);
                }
            }
            // [transcript-timestamp] 保留原行的时间戳（resume 透传的是**历史**事件）——
            //   丢了就只能由写入漏斗按「现在」补，会把旧消息排到本次新消息之后，破坏同批单调。
            if (m.timestamp() != null && !m.timestamp().isBlank()) {
                map.put("timestamp", m.timestamp());
            }
            if ("assistant".equals(role) && m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                List<Map<String, Object>> toolCalls = new ArrayList<>();
                for (AgentMessage.ToolCallInfo tc : m.toolCalls()) {
                    Map<String, Object> tcm = new LinkedHashMap<>();
                    tcm.put("id", tc.id());
                    tcm.put("name", tc.name());
                    tcm.put("arguments", tc.arguments() != null ? tc.arguments() : "{}");
                    toolCalls.add(tcm);
                }
                map.put("toolCalls", toolCalls);
            }
            if ("tool".equals(role)) {
                map.put("toolCallId", m.toolCallId());
                if (m.isApiError()) {
                    map.put("isError", true);
                }
            }
            maps.add(map);
        }
        return maps;
    }

    /**
     * Step 17 决策: thinkingConfig · 对齐 CC runAgent.ts:682-684.
     *
     * <p>fork path (useExactTools) → 继承父 thinkingConfig (ForkPathParams.parentThinkingConfig,
     * 决策 S3-6 B: 经 ForkPathParams 直带, 绕开 LlmAgentLoop.buildSubagentAgentOptions 硬编码 null);
     * 非 fork path → {@code {type:'disabled'}} (CC runAgent.ts:684, 控制输出 token 成本). 旧偏差
     * {@code isForkAgentType ? Map.of("type","enabled") : Map.of()} 是 S3-7: fork 传 enabled 与父
     * 不同 → cache key 不一致 → prompt cache 失效.
     *
     * @param isForkPath fork 路径标志
     * @param forkParams fork 缓存共享参数 (parentThinkingConfig 来源)
     * @return 最终 thinkingConfig (fork 继承父可能 null → AgentRunOptions compact ctor 兜底 Map.of())
     */
    static Map<String, Object> resolveForkThinkingConfig(boolean isForkPath, ForkPathParams forkParams) {
        if (isForkPath && forkParams != null && forkParams.parentThinkingConfig() instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> inherited = (Map<String, Object>) forkParams.parentThinkingConfig();
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] fork path: thinkingConfig 继承父={} "
                        + "(cache key 一致, 对齐 CC runAgent.ts:682-683)",
                    inherited);
            }
            return inherited;
        }
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] 非 fork path: thinkingConfig={type:'disabled'} "
                    + "(控制输出 token 成本, 对齐 CC runAgent.ts:684)");
        }
        return Map.of("type", "disabled");
    }

    /**
     * R1-THINK: 派生 thinkingConfig Map → {@link ThinkingConfig} record 转换 · 对齐 CC runAgent.ts:682-684
     * + thinking.ts:10-13 union 三态.
     *
     * <p><b>WHY</b>: {@code resolveForkThinkingConfig} 输出的 Map（落到 {@code AgentRunOptions.thinkingConfig}）
     * 此前在 {@code runSubagentQueryLoop} 零读取 —— {@code QueryParams.forLoop} 恒 null→disabled，fork child
     * 运行时未继承父 thinking → 子请求 thinking 与父不一致 → cache key 偏移 → prompt cache 失效
     * （DISC-SUB-03 EV-FK-014 / Q2）。本方法把派生 map 转回 {@code ThinkingConfig}
     * （{@code QueryParams.withThinkingConfig} 注入型），使 runSubagentQueryLoop 把继承的父 thinking
     * 真正注入 query loop（CC runAgent.ts:682-683 语义）。
     *
     * <p>Map 键约定（对齐 {@code resolveForkThinkingConfig} / {@code SubagentExecutorForkPathTest}）:
     * {@code type} 三态（disabled/adaptive/enabled）；{@code budget_tokens}（snake_case，仅 enabled 需要，
     * 与父 AgentOptions.thinkingConfig 及 API 线格式一致）。enabled 缺 budget_tokens 为畸形输入 →
     * 显式降级 disabled（规则十二 显式失败，不静默构造 enabled(0)）。
     *
     * @param thinkingMap 派生 thinkingConfig Map（{@code resolveForkThinkingConfig} 输出；可为 null）
     * @return ThinkingConfig（type 三态映射；null/空/畸形 → disabled）
     */
    static ThinkingConfig toThinkingConfig(Map<String, Object> thinkingMap) {
        if (thinkingMap == null || thinkingMap.isEmpty()) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] toThinkingConfig: 空/无 thinkingConfig map → disabled "
                        + "(CC thinking.ts:13)");
            }
            return ThinkingConfig.disabled();
        }
        Object typeObj = thinkingMap.get("type");
        String type = typeObj instanceof String s ? s : null;
        ThinkingConfig result;
        if ("enabled".equals(type)) {
            Object budgetObj = thinkingMap.get("budget_tokens");
            if (budgetObj instanceof Number n) {
                result = ThinkingConfig.enabled(n.intValue());
            } else {
                log.warn("[SubagentExecutor] toThinkingConfig: enabled 缺 budget_tokens（畸形输入），"
                        + "显式降级 disabled: {}", thinkingMap);
                result = ThinkingConfig.disabled();
            }
        } else if ("adaptive".equals(type)) {
            result = ThinkingConfig.adaptive();
        } else {
            result = ThinkingConfig.disabled();
        }
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] toThinkingConfig: 派生 map {} → ThinkingConfig(type={}, budgetTokens={})",
                thinkingMap, result.type(), result.budgetTokens());
        }
        return result;
    }

    /**
     * [R2-CTX] 构造 subagent spawn 的 AgentContext（analytics 归因）· 对齐 CC AgentTool.tsx:719-727/:772-780
     * {@code asyncAgentContext / syncAgentContext} object literal（每次 spawn 新建 context）。
     *
     * <p><b>WHY</b>: CC 每次 spawn 都把整个 agent 执行包进 {@code runWithAgentContext(context, ...)}（CC AgentTool.tsx:733 async
     * / :785 sync / :911 background 三处），使 query loop 内的事件能正确
     * 归因到该子 agent。本方法把 CC object literal 的字段映射为
     * {@link AgentContext.SubagentContext}；executeStreaming Step 20 经
     * {@code stampSubagentLoopContext} 把它作为**值**盖到子代理 TUC（⛔ 不做任何线程包裹 ——
     * 归因消费点跑在 commonPool / tool-exec 池上，plain ThreadLocal 不跨线程，回放不算合规）。
     *
     * <p>字段映射（CC AgentTool.tsx:719-727）:
     * <ul>
     *   <li>{@code agentId} — 子 agent UUID（Step 5 createSubagentContext 生成，CC createAgentId()）</li>
     *   <li>{@code parentSessionId} — null（CC :720 getParentSessionId()；main REPL subagent 为 undefined；
     *       Java 生产无 TeammateAgentContext 接线 → 恒 undefined 等价 null）</li>
     *   <li>{@code subagentName} — agent 类型名（CC :722 selectedAgent.agentType，如 "Explore"）</li>
     *   <li>{@code isBuiltIn} — 是否内置 agent（CC :723 isBuiltInAgent(selectedAgent)；
     *       Java 用 {@code instanceof AgentDefinition.BuiltInAgentDefinition} 等价）</li>
     *   <li>{@code invokingRequestId} — 父 assistant message 的 requestId（CC :726
     *       {@code assistantMessage?.requestId}；[RF-1] 经 ForkSubagentMessages.AssistantMessage.requestId
     *       透传，非 fork / 流式 provider 未捕获 request_id 时为 null）</li>
     *   <li>{@code invocationKind} — "spawn"|"resume"（CC :725；resume 由 forkParams.resumedMessages
     *       判定）</li>
     * </ul>
     *
     * <p><b>static seam（Pattern #14 RED-GREEN 双证）</b>: executeStreaming 全流程依赖 LLM 循环重依赖，
     * 单测无法起全流程；本方法为 package-private static，让 {@code SubagentAgentContextWiringTest} 直测
     * 字段映射语义 = 验证生产逻辑。
     *
     * @param agentId          子 agent UUID（Step 5 生成）
     * @param subagentName     agent 类型名（CC selectedAgent.agentType）
     * @param isBuiltIn        是否内置 agent（CC isBuiltInAgent）
     * @param invokingRequestId 父 assistant message 的 requestId（CC :726 assistantMessage?.requestId；
     *                          nullable，非 fork / 流式 provider 未捕获时为 null）
     * @param invocationKind   "spawn" | "resume"（CC AgentTool.tsx:725）
     * @return 不可变 SubagentContext（每次 spawn 新建，invocationEmitted=AtomicBoolean(false)）
     */
    /**
     * 子代理身份对（subagentName + isBuiltIn）· <b>单派生点</b>（[tuc-subagent-identity]）。
     *
     * <p><b>CC 真源</b>（AgentTool.tsx:721-723，逐字）：
     * <pre>{@code
     *   subagentName: selectedAgent.agentType,
     *   isBuiltIn: isBuiltInAgent(selectedAgent),   // loadAgentsDir.ts:168-172 = agent.source === 'built-in'
     * }</pre>
     * Java 等价：{@code isBuiltIn = def instanceof AgentDefinition.BuiltInAgentDefinition}
     * （{@code BuiltInAgentDefinition.source()} 恒 {@code "built-in"}，AgentDefinition.java:106）。
     *
     * <p><b>WHY 单派生点（而不是两处各写一遍表达式）</b>：这对值有<b>两个消费者</b>——
     * <ol>
     *   <li>LLM 侧归因：{@link #buildSubagentAgentContext} 装入 {@code AgentContext.SubagentContext}
     *       （→ telemetry invokingRequestId / agent_id 归因）；</li>
     *   <li>hook 侧归因：{@link ToolUseContext#withSubagentIdentity} 盖到子代理 TUC
     *       （→ {@code SessionFileAccessHooks.subagentProps} 的 {@code subagent_name}）。</li>
     * </ol>
     * 两侧必须是同一份值，否则同一个子代理在两条归因通道上会显示不同的身份。原实现把
     * {@code defForLoop.agentType()} / {@code defForLoop instanceof BuiltInAgentDefinition} 在两个
     * 消费点各写一遍 —— 任一处单独演化即静默漂移；收敛为本单点后，一致性由构造保证。
     *
     * <p><b>static seam 说明（Pattern #14 RED-GREEN 双证）</b>：{@code executeStreaming} 全流程依赖
     * LLM 循环重依赖，单测无法起全流程（同 {@link #buildSubagentAgentContext} javadoc）；本方法为
     * package-private static，供 {@code SubagentIdentityProducerTest} 用真实 {@link AgentDefinition}
     * 直测派生语义 = 验证生产逻辑。
     *
     * @param def 已解析的子代理定义（Step 1 {@code resolveAgentDefinition} 产物）
     * @return 身份对（不可变；def 为 null 时 {@code subagentName=null, isBuiltIn=false}）
     */
    record SubagentIdentity(String subagentName, boolean isBuiltIn) {

        /** CC original: {@code {subagentName: selectedAgent.agentType, isBuiltIn: isBuiltInAgent(selectedAgent)}}. */
        static SubagentIdentity of(AgentDefinition def) {
            if (def == null) {
                return new SubagentIdentity(null, false);
            }
            return new SubagentIdentity(
                def.agentType(),
                def instanceof AgentDefinition.BuiltInAgentDefinition);
        }
    }

    static AgentContext.SubagentContext buildSubagentAgentContext(
            String agentId, String subagentName, boolean isBuiltIn, String invokingRequestId, String invocationKind) {
        // [R3-WF-F IMP-SUB-12 返工] SubagentContext.agentId 输出 a+16hex（对齐 CC agentContext.ts:34
        //   SubagentContext.agentId = createAgentId() 产物；Java 经 S-12 pack/unpack 桥还原）。
        String agentIdHex = agentId;
        AgentContext.SubagentContext ctx = new AgentContext.SubagentContext(
            agentIdHex,           // agentId: CC :34 (a+16hex)
            null,                 // parentSessionId: main REPL subagent → undefined (CC :720)
            subagentName,         // subagentName: selectedAgent.agentType (CC :722)
            isBuiltIn,            // isBuiltIn: isBuiltInAgent(selectedAgent) (CC :723)
            invokingRequestId,    // invokingRequestId: assistantMessage?.requestId (CC :726)
            invocationKind        // invocationKind: 'spawn' | 'resume' (CC :725)
        );
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [R2-CTX] 构造 subagent AgentContext: agentId={} (a+16hex={}) subagentName={} "
                    + "isBuiltIn={} invokingRequestId={} invocationKind={} (CC AgentTool.tsx:719-727)",
                agentId, agentIdHex, subagentName, isBuiltIn, invokingRequestId, invocationKind);
        }
        return ctx;
    }

    /**
     * fork 子 Agent 专属 AgentOptions · 对齐 CC runAgent.ts:682-684 + :694 + AgentTool.tsx:631-632.
     *
     * <p>context.options 必须带 querySource='agent:builtin:fork' (抗 autocompact 递归守卫, 关闭
     * Pattern #11 bypass) + 继承父 thinkingConfig (cache key 一致) + useExactTools=true
     * (CC AgentTool.tsx:631-632).
     *
     * @param forkParams fork 缓存共享参数 (parentThinkingConfig 来源)
     * @return fork 专属 AgentOptions (Step 5 本地持有，经 mergeOptionsAgentDefinitions 并入子 registry；
     *         IMP-SUB-19 #23: 原"传入 3 参 create"通道已随包装 record 删除)
     */
    static AgentOptions buildForkAgentOptions(ForkPathParams forkParams) {
        return buildForkAgentOptions(forkParams, Map.of());
    }

    /**
     * [ODF-C3] fork 子 Agent 专属 AgentOptions + 附加 agents map · 对齐 CC runAgent.ts:682-684
     * + :694 + AgentTool.tsx:631-632 + print.ts:4381-4383 (SDK request.agents 并入子 ctx)。
     *
     * <p>context.options.agentDefinitions 必须携带 SDK/flag agents map，createSubagentContext
     * 才能 merge 进子 loop（验收 #2 子 Agent prompt 可列出 flagSettings agent）。
     * querySource='agent:builtin:fork'（抗 autocompact 递归守卫）+ useExactTools=true。
     *
     * @param forkParams                  fork 缓存共享参数 (parentThinkingConfig 来源)
     * @param additionalAgentDefinitions  附加 agents map（flagSettings/plugin 来源；null → 空）
     * @return fork 专属 AgentOptions (Step 5 本地持有，经 mergeOptionsAgentDefinitions 并入子 registry；
     *         IMP-SUB-19 #23: 原"传入 3 参 create"通道已随包装 record 删除)
     */
    static AgentOptions buildForkAgentOptions(ForkPathParams forkParams,
                                              Map<String, AgentDefinition> additionalAgentDefinitions) {
        Object parentThinkingConfig = forkParams != null ? forkParams.parentThinkingConfig() : null;
        Map<String, AgentDefinition> agentDefs = additionalAgentDefinitions != null
            ? additionalAgentDefinitions : Map.of();
        AgentOptions options = new AgentOptions(
            Map.of(),                            // tools: 子 agent 工具在 loop 内独立解析
            true,                                // useExactTools: fork path 恒 true (CC AgentTool.tsx:631-632)
            parentThinkingConfig,                // thinkingConfig: 继承父 (CC runAgent.ts:682-683)
            Map.of(), Map.of(), agentDefs,       // mcpClients / mcpResources / agentDefinitions (ODF-C3)
            ForkSubagent.FORK_QUERY_SOURCE,      // querySource: 'agent:builtin:fork' (CC runAgent.ts:694)
            false);                              // canReadOutputFile
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] fork 子 ctx.options: querySource={} useExactTools=true "
                    + "thinkingConfig={} (抗 autocompact 递归守卫, 对齐 CC runAgent.ts:688-694)",
                ForkSubagent.FORK_QUERY_SOURCE, parentThinkingConfig);
        }
        return options;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 7 helper: resolveAgentTools
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 解析子 Agent 可用工具 · 对齐 CC {@code resolveAgentTools} (agentToolUtils.ts:122-225).
     *
     * <p>[S4 P1 差异项 5] 内部必调 {@code filterToolsForAgent} (CC :142): 剔除 Agent/TaskOutput/
     * ExitPlanMode 等递归/主线程抽象工具 + CUSTOM_AGENT_DISALLOWED + async 白名单. 旧实现
     * {@code subagentToolRegistry.all()} 全量返回 (:1028/:1032) 不调 filter = 双路径漂移风险
     * (过滤靠 SubagentTool.createSubagentToolRegistry 外层做).
     *
     * <p>S4-6 决策: registry 由 createSubagentToolRegistry 预过滤 (async 白名单需 run_in_background
     * 真值, executor 无从得知), 本处再调 filterToolsForAgent 是对 registry 池的兜底过滤 — 该函数
     * 纯 membership 判定, 双过滤幂等, 不改变结果. plan-mode agent 的 ExitPlanMode 放行 (CC :88-93)
     * 需 registry 未删该工具才生效 — [OPD-SP-32] 已修正: createSubagentToolRegistry 现传真实
     * permissionMode, plan-mode agent 的 registry 保留 ExitPlanMode, 本层兜底过滤同源同参幂等,
     * S4-6 concerns 闭环.
     *
     * @param agentDefinition 子 Agent 定义 (tools/disallowedTools/source/permissionMode 来源)
     * @return 过滤 + 解析后的工具列表
     */
    List<Tool> resolveAgentTools(AgentDefinition agentDefinition) {
        return resolveAgentTools(agentDefinition, false);
    }

    /**
     * 条件性零工具拒启的可豁免入口（对齐 CC 2.1.334 abs=363,553,002 的 {@code !qe} 与
     * {@code Gt!==undefined} 两个豁免项）。
     *
     * @param zeroToolRefusalExempt fork / resume 续跑路径：CC fork = useExactTools（Gt 为 undefined）、
     *                             resume = 有 recordedUuids（qe=true），两者 ft 均不成立 ⇒ 不拒启
     */
    List<Tool> resolveAgentTools(AgentDefinition agentDefinition, boolean zeroToolRefusalExempt) {
        boolean isBuiltIn = "built-in".equals(agentDefinition.source());
        boolean isAsync = agentDefinition.background().orElse(false);
        PermissionMode permissionMode = resolvePermissionMode(agentDefinition);
        List<Tool> allAvailable = subagentToolRegistry.all();
        // CC agentToolUtils.ts:140-147: filteredAvailableTools = filterToolsForAgent({tools, isBuiltIn, isAsync, permissionMode})
        //   + :150-160 disallowedTools 精确剔除 (filterToolsForAgent 第 5 参已含).
        List<Tool> filtered = AgentToolUtils.filterToolsForAgent(
            allAvailable, isBuiltIn, isAsync, permissionMode,
            agentDefinition.disallowedTools());
        // 专家点名的「默认禁用集」工具（CU/KB）不受 async 白名单裁剪
        filtered = AgentToolUtils.augmentAgentNamedDefaultDisabled(
            allAvailable, filtered,
            agentDefinition.tools(), agentDefinition.disallowedTools());

        // CC :162-173 hasWildcard → return allowedAvailableTools (全量放行)
        // [S4-1 C-9] wildcard 仅 undefined / ['*'] (agentToolUtils.ts:163-165):
        //   Optional.empty() (= CC undefined) → wildcard; 显式空列表 (= CC []) → 非 wildcard,
        //   走 by-name 循环返回空工具集. 旧实现把空列表也当 wildcard (undefined 与空列表
        //   双语义混淆) 已删 — 对齐 CC :162-173 两分支显式处理.
        boolean hasWildcard = agentDefinition.tools().isEmpty() || agentDefinition.usesAllTools();
        List<String> toolNames = agentDefinition.tools().orElse(List.of());
        // 声明了 agent 级 mcpServers 时，最终集合可能由 Step 15-16 的 agentMcpTools 补齐，
        //   因此本层不早拒，交由 Step 16 对合并后的最终工具集判定（CC 同样在合并后看 Et.length）。
        boolean hasDeclaredMcpServers = agentDefinition.mcpServers()
                .map(list -> !list.isEmpty())
                .orElse(false);
        if (hasWildcard) {
            // [用户裁定 2026-11-15] 破坏性工具不得进通配池：通配子代理仍按 @ExclusiveTool 排除，
            //   只有 AgentDefinition.tools 逐名点名才可见（例如 feasibility-section-writer 点名检索工具）。
            //   CC 2.1.325 的 h0() 通配会返回整池（CC 无专属概念），但本仓知识库工具含 wiki 写/删，
            //   照搬 CC 会把删除能力下放给任意通配子代理 ⇒ 有意保留本仓语义，不跟 CC。
            List<Tool> commonOnly = new ArrayList<>(filtered.stream()
                    .filter(t -> com.nexusai.application.agent.tool.ToolScope.of(t)
                            == com.nexusai.application.agent.tool.ToolScope.COMMON)
                    .toList());
            if (log.isDebugEnabled() && commonOnly.size() != filtered.size()) {
                log.debug("[SubagentExecutor] 通配池隐藏 {} 个专属工具 agent={}",
                        filtered.size() - commonOnly.size(), agentDefinition.agentType());
            }
            // CC 2.1.334 (abs=363,553,002): hasWildcard=true ⇒ 拒启条件不成立，父池/通配展开为空
            //   也放行（允许零工具启动），不再用「最终集合为空」单独拒启。
            refuseZeroToolsIfApplicable(agentDefinition, commonOnly, allAvailable, true,
                    zeroToolRefusalExempt);
            return commonOnly;
        }
        // CC :175-216: by-name 解析 (availableToolMap 查表 + valid/invalid 拆分)
        List<Tool> resolved = new ArrayList<>();
        for (String name : toolNames) {
            filtered.stream().filter(t -> name.equals(t.name())).findFirst().ifPresent(resolved::add);
        }
        // 条件性零工具判定（对齐 CC 2.1.334 abs=363,553,002）：只有「显式按名、一个都没识别出、
        //   父池非空」才拒启；显式空列表 tools: [] / 部分命中 / 父池为空均放行。
        //   若声明了 agent 级 mcpServers，留到 Step 16 合并 agentMcpTools 后再复核。
        if (resolved.isEmpty() && !hasDeclaredMcpServers) {
            refuseZeroToolsIfApplicable(agentDefinition, resolved, allAvailable, false,
                    zeroToolRefusalExempt);
        }
        return resolved;
    }

    /**
     * 条件性零工具拒启守卫 · 对齐 CC 2.1.334 (abs=363,553,002 / throw 363,553,521)。
     *
     * <pre>
     * ft = tt !== "" &amp;&amp; Gt !== undefined &amp;&amp; !Gt.hasWildcard &amp;&amp; te.length &gt; 0 &amp;&amp; !qe
     * </pre>
     *
     * <p>本仓对照口径：
     * <ul>
     *   <li>wildcard / 省略 tools / {@code ['*']} → 不拒启（CC hasWildcard=true）；</li>
     *   <li>显式空列表 {@code tools: []} → 不拒启（逐条零次，invalid/unavailable 为空）；</li>
     *   <li>父池为空 → 不拒启（CC {@code te.length>0} 不成立）；</li>
     *   <li>有任一工具解析成功 → 不拒启（未识别名静默丢弃）；</li>
     *   <li>续跑 / fork 精确工具 → 不拒启（CC {@code !qe} / {@code Gt!==undefined}）；</li>
     *   <li>否则（显式按名全部没产出工具）→ 拒启，reason 段与 CC {@code tt} 同构：
     *       {@code unrecognized [...]}（名不在池）+ {@code not available to subagents [...]}
     *       （名在池但被权限/async 过滤）+ {@code recognized but matched no tools in this session [...]}
     *       （CC validTools：语法可识别但本会话无匹配实例，本仓映射为 MCP 服务器级声明），
     *       非空段以 "; " 连接。</li>
     * </ul>
     * 拒启时不因最终集合为空而泛化：wildcard/省略/[]/父池空一律允许零工具启动。
     *
     * @param resolvedTools 当前已解析出的工具（Step 16 调用时为 mcpServers 合并后的最终集合）
     * @param allAvailable  父会话可用工具池（用于区分未识别名与被过滤名）
     * @param wildcard      是否 wildcard 或省略 tools
     * @param exempt        续跑 / fork 精确工具路径（CC qe / useExactTools）
     */
    private void refuseZeroToolsIfApplicable(AgentDefinition agentDefinition, List<Tool> resolvedTools,
                                             List<Tool> allAvailable, boolean wildcard, boolean exempt) {
        // CC hasWildcard=true ⇒ ft=false：wildcard / 省略 tools 全部放行。
        if (wildcard) {
            return;
        }
        List<String> toolNames = agentDefinition.tools().orElse(List.of());
        // tools: [] 显式空列表：by-name 循环零次、invalid/unavailable 为空 ⇒ tt=""，放行。
        if (toolNames.isEmpty()) {
            return;
        }
        // 有任一工具解析成功（含 MCP 合并后非空）⇒ 放行，未识别名静默丢弃。
        if (!resolvedTools.isEmpty()) {
            return;
        }
        // 父池为空 ⇒ CC te.length>0 不成立，放行。
        if (allAvailable.isEmpty()) {
            return;
        }
        // CC !qe 与 Gt!==undefined：resume 续跑 / fork exact-tools 永不拒启。
        if (exempt) {
            return;
        }
        Set<String> poolNames = allAvailable.stream().map(Tool::name).collect(Collectors.toSet());
        Set<String> unrecognized = new LinkedHashSet<>();
        Set<String> unavailable = new LinkedHashSet<>();
        Set<String> recognizedNoMatch = new LinkedHashSet<>();
        for (String name : toolNames) {
            if (poolNames.contains(name)) {
                // 名在池中但没进 resolved：被权限 / async / plan 等过滤（CC unavailableTools）。
                unavailable.add(name);
            } else if (isMcpServerLevelSpec(name)) {
                // CC validTools：MCP 服务器级声明（mcp__server / mcp__server__*）语法可识别，
                //   但本会话池中没有该服务器产出的实例工具（CC abs=363,553,002 第三段）。
                recognizedNoMatch.add(name);
            } else {
                unrecognized.add(name);
            }
        }
        if (unrecognized.isEmpty() && unavailable.isEmpty() && recognizedNoMatch.isEmpty()) {
            return;
        }
        List<String> segments = new ArrayList<>();
        if (!unrecognized.isEmpty()) {
            segments.add("unrecognized [" + String.join(", ", unrecognized) + "]");
        }
        if (!unavailable.isEmpty()) {
            segments.add("not available to subagents [" + String.join(", ", unavailable) + "]");
        }
        if (!recognizedNoMatch.isEmpty()) {
            segments.add("recognized but matched no tools in this session ["
                    + String.join(", ", recognizedNoMatch) + "]");
        }
        String detail = String.join("; ", segments);
        log.warn("[SubagentExecutor] 拒绝启动零工具子代理: agentType={} detail={}",
                agentDefinition.agentType(), detail);
        throw new IllegalStateException("Agent '" + agentDefinition.agentType()
                + "' would be spawned with zero tools \u2014 refusing. "
                + "Its tools list resolved to nothing: " + detail
                + ". Fix the agent's tools frontmatter or pass a different subagent_type.");
    }

    /**
     * 判断声明名是否为 MCP **服务器级**规格 · CC {@code IB} validTools 的识别来源之一。
     *
     * <p>CC 认 {@code mcp__<server>} 与 {@code mcp__<server>__*}（abs=363,634,858 的
     * validTools 分支）；两者语法可识别，若该服务器在本会话没有产出任何工具实例，则落入
     * CC 第三段 {@code recognized but matched no tools in this session}。
     *
     * <p>本仓工具池只有具体工具名 {@code mcp__<server>__<tool>}，没有服务器级声明的解析器，
     * 故此处仅做**语法映射**：不展开服务器、不连 MCP，只把这类声明从 {@code unrecognized}
     * 归入第三段（不编造不存在的解析能力）。CC 的另一 validTools 来源 {@code Agent(...)}
     * 规格本仓无对应语法，不会出现，故不实现。
     *
     * @param name 声明的工具名
     * @return true = 形如 {@code mcp__server} 或 {@code mcp__server__*}
     */
    private static boolean isMcpServerLevelSpec(String name) {
        if (name == null || !name.startsWith("mcp__")) {
            return false;
        }
        String server = name.substring("mcp__".length());
        if (server.isEmpty() || "*".equals(server)) {
            return false;
        }
        if (server.endsWith("__*")) {
            return server.length() > "__*".length();
        }
        return !server.contains("__");
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 8 helper: buildAgentSystemPrompt
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 构建 agent system prompt · 对齐 CC getAgentSystemPrompt (runAgent.ts:508-518)
     *
     * <p>CC 的 getAgentSystemPrompt() 会注入 toolUseContext、model、dirs、tools 等信息。
     */
    private String buildAgentSystemPrompt(boolean isForkPath, AgentDefinition agentDefinition,
                                          List<Tool> resolvedTools, String effectiveModel,
                                          List<String> additionalWorkingDirectories, String userContext,
                                          String sessionProjectRoot) {
        // [R2-ENVINFO] 模型经 getSystemPrompt(modelId, dirs) 逐调用显式传参 · 对齐 CC enhanceSystemPromptWithEnvDetails
        //   入参 resolvedAgentModel（runAgent.ts:340）。CC 无进程级/线程级静态模型槽——旧实现
        //   SubagentEnvInfo.setDefaultModelId(ThreadLocal) 静态槽已删，effectiveModel 直接作为显式参数
        //   穿过 getSystemPrompt(modelId, dirs) → BuiltInAgents.buildSystemPrompt → computeEnvInfo(modelId, dirs)：
        //   built-in 子代理 env 块恒含 modelDescription 行（marketing 名 → "named {m}. The exact model ID
        //   is {id}."，否则 "You are powered by the model {id}."）；null/blank → 抑制模型描述行
        //   （对齐 CC undercover 分支 prompts.ts:621-623，不编造模型名）。
        // [R32-04] additionalWorkingDirectories 经本方法显式下传（CC runAgent.ts:504-518 同链路），
        //   env 块渲染 Additional working directories 行（prompts.ts:631-633）。
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] buildAgentSystemPrompt 模型+附加目录显式传参: agentType={} model={} additionalWorkingDirectories={}",
                agentDefinition.agentType(), effectiveModel, additionalWorkingDirectories);
        }
        String agentPrompt = agentDefinition.getSystemPrompt(effectiveModel, additionalWorkingDirectories);
        if (agentPrompt == null || agentPrompt.isBlank()) {
            agentPrompt = fallbackSystemPrompt != null ? fallbackSystemPrompt : "";
        }

        // 增强：注入工具列表信息（对齐 CC getAgentSystemPrompt 增强逻辑）
        StringBuilder enhanced = new StringBuilder(agentPrompt);

        // [IMP-M-P2-2] 生成期 agent-memory 注入（OPD-M-38）· 对齐 CC loadAgentsDir.ts:481-488/726-732
        //   getSystemPrompt = () => { if (isAutoMemoryEnabled() && memory) return systemPrompt + '\n\n' + loadAgentMemoryPrompt(...) }
        //   Java 端 CustomAgentDefinition.getSystemPrompt 是静态内容（无 CC 闭包），故注入点在
        //   消费端 buildAgentSystemPrompt；[OPD-CM5-F-25] isAutoMemoryEnabled 门控在此调用方
        //   （对齐 CC 调用方门控，loadAgentMemoryPrompt 已去内部门控）。
        String memoryPrompt = agentMemoryPrompt(agentDefinition, sessionProjectRoot);
        if (memoryPrompt != null && !memoryPrompt.isEmpty()) {
            enhanced.append("\n\n").append(memoryPrompt);
        }

        // [IMP-F2-3] 子代理记忆遥测 · 对齐 CC AgentTool.tsx:522-531（非 fork else 分支）：
        //   if (selectedAgent.memory) logEvent('tengu_agent_memory_loaded', { scope, source: 'subagent' })
        //   门控 = memory 字段存在（shouldEmitAgentMemoryLoaded：CC 不 gate isAutoMemoryEnabled，
        //   事件语义="agent 定义带记忆"，与 memoryPrompt 是否实际注入无关——CC 门控 selectedAgent.memory
        //   truthy，AgentTool.tsx:523）；fork path 不发射（CC :482-513 fork 分支无本事件，含 fork 但
        //   父 prompt 缺失回退 buildAgentSystemPrompt 的场景）。
        //   发射 = 真实 Telemetry 通道 emitAgentMemoryLoaded（recordEvent + logOTelEvent），
        //   替代 AnalyticsTracker stub 计数（DC-V5-09 删除）；属性 = scope + source（CC 恒不发射
        //   agent_type：条件 "external" === 'ant' 恒 false，AgentTool.tsx:525-527）。
        if (shouldEmitAgentMemoryLoaded(isForkPath, agentDefinition)) {
            emitAgentMemoryLoaded(agentDefinition);
        }

        // 注入可用工具摘要
        if (!resolvedTools.isEmpty()) {
            enhanced.append("\n\n## Available Tools\n");
            for (Tool t : resolvedTools) {
                enhanced.append("- **").append(t.name()).append("**: ").append(t.description()).append("\n");
            }
        }

        // 注入 user context (CLAUDE.md 等)
        if (userContext != null && !userContext.isBlank()) {
            enhanced.append("\n\n## User Context\n").append(userContext);
        }

        return enhanced.toString();
    }

    /**
     * [IMP-M-P2-2] agent-memory prompt（生成期注入 · OPD-M-38）· 对齐 CC
     * {@code loadAgentsDir.ts:481-488/726-732} 的 getSystemPrompt 闭包语义。
     *
     * <p>[OPD-CM5-F-25] isAutoMemoryEnabled 门控在<b>本调用方</b>（CC {@code if (isAutoMemoryEnabled()
     * && memory)}）：auto-memory 禁用或 agentDefinition.memory() 无值（user/project/local 三 scope
     * 之一）时返回 null（不追加）。agentMemoryDirectory 未注入 → null（不破坏既有调用路径）。
     *
     * @param agentDefinition 待生成 system prompt 的 agent 定义
     * @return memory prompt 文本或 null
     */
    private String agentMemoryPrompt(AgentDefinition agentDefinition, String agentCwd) {
        if (agentMemoryDirectory == null) {
            return null;
        }
        // [OPD-CM5-F-25] 门控移调用方：CC loadAgentsDir.ts:481-488/726-732
        //   if (isAutoMemoryEnabled() && memory) —— 禁用时跳过注入（loadAgentMemoryPrompt 已去内部门控）
        if (!com.nexusai.application.agent.skill.BundledSkillEnabledGates.isAutoMemoryEnabled()) {
            return null;
        }
        java.util.Optional<String> memory = agentDefinition.memory();
        if (memory.isEmpty() || memory.get().isBlank()) {
            return null;
        }
        com.nexusai.application.agent.agent.AgentMemoryDirectory.AgentMemoryScope scope =
            com.nexusai.application.agent.agent.AgentMemoryDirectory.fromName(memory.get());
        if (scope == null) {
            return null;
        }
        // [批 4b-1] 显式传子代理会话 cwd（= ToolUseContext.effectiveCwd = CwdResolution.getCwd(sessionId)
        //   / worktree 显式覆盖）：agent-memory PROJECT/LOCAL scope 的项目根原先经
        //   AutoMemPaths.CURRENT_PROJECT_ROOT ThreadLocal 隐式读取，载体已删 ⇒ 必须显式下传，
        //   否则 PROJECT/LOCAL 记忆直接 fail-loud（(a)：本该有却没有）。
        String prompt = agentMemoryDirectory.loadAgentMemoryPrompt(
            agentDefinition.agentType(), scope, agentCwd);
        if (prompt == null || prompt.isEmpty()) {
            return null;
        }
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] buildAgentSystemPrompt 生成期注入 agent-memory prompt: agentType={} scope={}",
                agentDefinition.agentType(), scope);
        }
        return prompt;
    }

    /**
     * [IMP-CM-18] 子代理记忆遥测门控 · 对齐 CC AgentTool.tsx:524-530：
     *   {@code if (selectedAgent.memory) logEvent('tengu_agent_memory_loaded', { scope, source: 'subagent' })}。
     *
     * <p>仅非 fork 子代理路径发射（CC 事件位于 AgentTool 的 else 非 fork 分支，
     *   AgentTool.tsx:482-513 fork 分支无本事件）；scope 判定 = agentDefinition.memory()
     *   有非空值（CC {@code selectedAgent.memory} truthy，'user'/'project'/'local' 三 scope 之一，
     *   loadAgentsDir.ts:92）。仅判定 memory 字段存在——CC 不门控 isAutoMemoryEnabled
     *   （事件语义 = "agent 定义带记忆" 而非 "记忆内容实际注入"）。
     *
     * @param isForkPath       fork 路径标志（CC AgentTool.tsx:482 isForkPath）
     * @param agentDefinition  子代理定义（null → false）
     * @return true 表示应发射 tengu_agent_memory_loaded（source='subagent'）
     */
    static boolean shouldEmitAgentMemoryLoaded(boolean isForkPath, AgentDefinition agentDefinition) {
        if (isForkPath) {
            return false;
        }
        if (agentDefinition == null) {
            return false;
        }
        java.util.Optional<String> memory = agentDefinition.memory();
        return memory.isPresent() && !memory.get().isBlank();
    }

    /**
     * [IMP-CM-18] 子代理记忆遥测发射 · 对齐 CC AgentTool.tsx:524-530
     *   {@code logEvent('tengu_agent_memory_loaded', { scope: selectedAgent.memory, source: 'subagent' })}。
     *
     * <p>双发射 recordEvent + logOTelEvent（IMP-CM-17 遥测通道）；telemetry=null → 静默跳过
     *   （测试/未接线零行为变化，同 MemoryPromptBuilder.emitMemdirLoaded :630-637 惯例）。
     *   CC original {@code agent_type} 属性恒不发射：其条件 {@code "external" === 'ant'}
     *   （AgentTool.tsx:525-527）恒 false → 运行时事件属性仅 {@code scope} + {@code source}。
     *
     * @param agentDefinition 子代理定义（memory 无值时 no-op）
     */
    void emitAgentMemoryLoaded(AgentDefinition agentDefinition) {
        if (agentDefinition == null) {
            return;
        }
        java.util.Optional<String> memory = agentDefinition.memory();
        if (memory.isEmpty() || memory.get().isBlank()) {
            return;
        }
        Telemetry t = this.telemetry;
        if (t == null) {
            return;
        }
        java.util.Map<String, Object> attrs = new java.util.LinkedHashMap<>();
        // CC original: scope = selectedAgent.memory (AgentTool.tsx:527) · 'user'/'project'/'local'
        attrs.put("scope", memory.get());
        // CC original: source = 'subagent' (AgentTool.tsx:529)
        attrs.put("source", "subagent");
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] 子代理记忆遥测: tengu_agent_memory_loaded scope={} source=subagent agentType={}",
                memory.get(), agentDefinition.agentType());
        }
        t.recordEvent("tengu_agent_memory_loaded", attrs);
        t.logOTelEvent("tengu_agent_memory_loaded", attrs);
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 10 helper: executeSubagentStartHooks
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 收集单条 additionalContext · 对齐 CC hooks.ts:2783-2789
     * ({@code if (result.additionalContext) yield { additionalContexts: [result.additionalContext] }}).
     *
     * <p>WHY static seam (Pattern #14 RED-GREEN 双证): executeSubagentStartHooks 是 private, 单测
     * 无法起 execute() 全流程; 抽成 package-private static 让测试验证 additionalContext 提取语义
     * (直接 push 原文, 非 "[Hook: ...]" 包装 — 旧代码 stopReason 误用 Pattern #9 已删). Java
     * GenericHook.HookResult.additionalContext 是单值 String (H3 已对齐 CC utils/hooks.ts:347),
     * 故单个 HookResult 至多贡献 1 条 context; 多 hook 聚合缺口见 concerns S4-2b (executeEvent
     * 聚合为单 HookResult). 入参取 String 而非 HookResult: 构造 HookResult 需 package-private
     * 构造器 (hook 包), 抽 String 让测试零依赖.
     *
     * @param additionalContext hook 聚合结果的 additionalContext (可为 null)
     * @return additionalContext 列表 (无 → 空列表, 不包装 "[Hook: ...]")
     */
    static List<String> collectAdditionalContext(String additionalContext) {
        List<String> contexts = new ArrayList<>();
        if (additionalContext != null && !additionalContext.isBlank()) {
            contexts.add(additionalContext);
        }
        return contexts;
    }

    /**
     * [IMP-HOOKS-S8 H8 CCJ-HOOKS-T8-02] Step 13 seam · 门控 + 注册 agent frontmatter hooks.
     *
     * <p>对齐 CC runAgent.ts:564-575:
     * <pre>
     *   const hooksAllowedForThisAgent =
     *     !isRestrictedToPluginOnly('hooks') || isSourceAdminTrusted(agentDefinition.source)
     *   if (agentDefinition.hooks && hooksAllowedForThisAgent) registerFrontmatterHooks(..., true)
     * </pre>
     * policy (strictPluginOnlyCustomization) 锁 hooks 面且 agent source 非 admin-trusted
     * (userSettings/projectSettings/flagSettings) → 拒绝注册 (debug 日志跳过, 权限面不绕过);
     * built-in/plugin/policySettings 来源 (ADMIN_TRUSTED_SOURCES) 始终放行。与
     * SkillToolImpl:1158-1162 skill 侧门控 (CC processSlashCommand.tsx:874-875) 同一语义。
     *
     * <p>WHY static seam (Pattern #14, collectAdditionalContext 先例): Step 13 位于 9 参
     * executeStreaming 22 步流程内部, 单测无法起全流程; 抽 package-private static 让测试
     * 直接验证「policy 锁 hooks 面 → userSettings agent 0 注册 / plugin agent 注册」门控语义。
     *
     * @param hookRegistry                session hook 注册目标 (null → 0)
     * @param agentId                     agent UUID 字符串 (session hook key, CC addSessionHook sessionId=agentId)
     * @param agentType                   agent 类型名 (日志)
     * @param rawHooks                    agent frontmatter hooks raw Map (CC agentDefinition.hooks)
     * @param source                      agent 来源 (CC agentDefinition.source: built-in/userSettings/
     *                                    projectSettings/policySettings/flagSettings/plugin)
     * @param pluginOnlySettingsSupplier  strictPluginOnlyCustomization 策略设置 (缺省 Map::of = 不锁)
     * @return 实际注册的 hook 命令数 (门控拒绝 → 0)
     */
    static int registerAgentFrontmatterHooks(
            HookRegistry hookRegistry,
            String agentId,
            String agentType,
            Optional<Map<String, Object>> rawHooks,
            String source,
            Supplier<Map<String, Object>> pluginOnlySettingsSupplier) {
        if (hookRegistry == null || rawHooks == null || rawHooks.isEmpty() || rawHooks.get().isEmpty()) {
            return 0;
        }
        boolean hooksAllowedForThisAgent =
                !PluginOnlyPolicy.isRestrictedToPluginOnly(PluginOnlyPolicy.SURFACE_HOOKS,
                        pluginOnlySettingsSupplier)
                || PluginOnlyPolicy.isSourceAdminTrusted(source);
        if (!hooksAllowedForThisAgent) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] Step 13: 权限门控跳过 agent frontmatter hooks 注册 "
                                + "(source={}, strictPluginOnlyCustomization 锁 hooks 面) "
                                + "(CC runAgent.ts:564-566)",
                        source);
            }
            return 0;
        }
        Map<HookEventType, List<HookMatcher>> hooks = FrontmatterHooks.fromMap(rawHooks.get());
        int registered = FrontmatterHooks.register(hookRegistry, agentId, agentType, hooks);
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] Step 13: 已注册 {} 个 frontmatter hooks agent={} source={}",
                    registered, agentId, source);
        }
        return registered;
    }

    /**
     * [fix-hooks] SubagentStart hooks 收集结果值对象（每次调用独立生成，无 static 状态）。
     *
     * @param blockingMessages   blockingError 转换出的 isMeta user 初始消息（CC yTn("SubagentStart", ...)）
     * @param additionalContexts 逐条收集的 additionalContext 原文列表
     */
    record SubagentStartHookOutput(
            List<Map<String, Object>> blockingMessages,
            List<String> additionalContexts) {
    }

    /**
     * 执行 SubagentStart hooks 并收集 blockingMessages 与 additionalContexts。
     *
     * <p>对齐 CC 2.1.334 exe=363550409（runAgent.ts:531-555）：
     * <ul>
     *   <li>经 2 参 {@code executeEventAll(startEvent, parentTuc)} 透传父 abort；</li>
     *   <li>{@code blockingError != null} → 构造 {@code role=user, isMeta=true} 消息注入，不拒启；</li>
     *   <li>{@code additionalContexts} 逐条收集，保持既有逻辑；</li>
     *   <li>{@code preventContinuation} 不作为 SubagentStart 拒启门（CC 不消费）。</li>
     * </ul>
     */
    static SubagentStartHookOutput executeSubagentStartHooks(
            HookRegistry hookRegistry, String agentId, String sessionId, String agentType,
            ToolUseContext parentTuc) {
        List<Map<String, Object>> blockingMessages = new ArrayList<>();
        List<String> contexts = new ArrayList<>();
        if (hookRegistry == null) {
            return new SubagentStartHookOutput(blockingMessages, contexts);
        }

        try {
            HookEvent startEvent = HookEvent.subagentStart(agentId, agentType, sessionId);
            // [fix-hooks] 2 参重载经 parentTuc.abortController() 透传父 abort（HookRegistry:3670-3676）
            List<GenericHook.HookResult> results = hookRegistry.executeEventAll(startEvent, parentTuc);
            for (GenericHook.HookResult result : results) {
                if (result == null) {
                    continue;
                }
                if (result.preventContinuation()) {
                    log.warn("[SubagentExecutor] SubagentStart hook 阻断 continuation agent={}({}) (CC 不拒启)",
                            agentId, agentType);
                }
                if (result.blockingError() != null) {
                    blockingMessages.add(createHookBlockingErrorMessage(result.blockingError()));
                }
                // [H-WF5a-02 折叠链项2] HookResult.additionalContexts 已是 List<String> →
                //   直接遍历全保留 (CC 逐结果 yield additionalContexts 数组). collectAdditionalContext
                //   String seam 保留供测试, 生产改走 List 通道.
                if (result.additionalContexts() != null) {
                    for (String ac : result.additionalContexts()) {
                        if (ac != null && !ac.isBlank()) {
                            contexts.add(ac);
                        }
                    }
                }
            }

            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] SubagentStart hooks 已执行 agent={} ({}): 收集 {} 个 blockingError, {} 个 context",
                        agentId, agentType, blockingMessages.size(), contexts.size());
            }
        } catch (Exception e) {
            log.warn("[SubagentExecutor] SubagentStart hook 失败: {}", e.getMessage());
        }
        return new SubagentStartHookOutput(blockingMessages, contexts);
    }

    /**
     * [fix-hooks] Step 12 初始消息装配：按 CC exe=363550409 顺序，先推 blockingMessages，再推 additionalContexts。
     */
    static void applySubagentStartHookOutput(
            List<Map<String, Object>> initialMessages,
            SubagentStartHookOutput hookOutput) {
        if (hookOutput == null) {
            return;
        }
        if (hookOutput.blockingMessages() != null && !hookOutput.blockingMessages().isEmpty()) {
            initialMessages.addAll(hookOutput.blockingMessages());
            log.info("[SubagentExecutor] Step 11-12: 已推入 {} 个 SubagentStart blockingError 消息",
                    hookOutput.blockingMessages().size());
        }
        if (hookOutput.additionalContexts() != null && !hookOutput.additionalContexts().isEmpty()) {
            Map<String, Object> contextMessage = createHookContextMessage(hookOutput.additionalContexts());
            initialMessages.add(contextMessage);
            log.info("[SubagentExecutor] Step 11-12: 已推入 {} 个 additionalContext 片段",
                    hookOutput.additionalContexts().size());
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 11 helpers: createHookBlockingErrorMessage / createHookContextMessage
    // ════════════════════════════════════════════════════════════════════════

    private static Map<String, Object> createHookBlockingErrorMessage(HookBlockingError blockingError) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("isMeta", true);
        List<Map<String, Object>> content = new ArrayList<>();
        String errText = blockingError.blockingError() != null ? blockingError.blockingError() : "";
        String text = "<system-reminder>\nSubagentStart hook blocking error: "
                + errText
                + "\n</system-reminder>";
        Map<String, Object> textBlock = new LinkedHashMap<>();
        textBlock.put("type", "text");
        textBlock.put("text", text);
        content.add(textBlock);
        message.put("content", content);
        return message;
    }

    private static Map<String, Object> createHookContextMessage(List<String> additionalContexts) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("isMeta", true);
        List<Map<String, Object>> content = new ArrayList<>();
        // [S4-1 C-8] 对齐 CC messages.ts:4117-4128 hook_additional_context 序列化:
        //   createUserMessage({ content: wrapInSystemReminder(`${attachment.hookName} hook
        //   additional context: ${attachment.content.join('\n')}`), isMeta: true })
        //   wrapInSystemReminder (messages.ts:3097-3099) = `<system-reminder>\n${content}\n</system-reminder>`;
        //   hookName 常量 'SubagentStart' (createAttachmentMessage, runAgent.ts:546-555).
        //   Pattern #9 修正: 旧头部 "[SubagentStart hook context]" 是自创格式非 CC 字节, 已整行替换.
        String text = "<system-reminder>\nSubagentStart hook additional context: "
                + String.join("\n", additionalContexts)
                + "\n</system-reminder>";
        Map<String, Object> textBlock = new LinkedHashMap<>();
        textBlock.put("type", "text");
        textBlock.put("text", text);
        content.add(textBlock);

        message.put("content", content);
        return message;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 14 helper: initializeAgentMcp
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 初始化 Agent MCP servers · 对齐 CC runAgent.ts:92-218 initializeAgentMcpServers.
     *
     * <p>[MCP-I-9 Q-30] 新增 {@code parentClients} 参数：子代理继承父 MCP 连接 ·
     * CC runAgent.ts:653-656 {@code initializeAgentMcpServers(agentDefinition,
     * toolUseContext.options.mcpClients)}。无 frontmatter MCP → 直接返 parentClients
     * （CC :104-110）；有 → merged = 父 + agent（CC :213-217）。父连接来源：
     * 父 executor Step 15 写入子 base TUC 的 mcpServerConnections（嵌套第 2 层
     * 收到第 1 层 mergedClients，连接对象传递）。
     *
     * @param agentDefinition Agent 定义
     * @param parentClients   父 Agent 继承的 MCP 连接（CC original: toolUseContext.options.mcpClients）
     * @return 初始化结果（含真实 tools[]，非 stub）
     */
    AgentMcpServers.InitResult initializeAgentMcp(
            AgentDefinition agentDefinition,
            List<AgentMcpServers.McpServerConnection> parentClients) {
        List<AgentMcpServers.McpServerConnection> effectiveParentClients =
            parentClients != null ? parentClients : List.of();
        if (agentDefinition.mcpServers().isEmpty() || agentDefinition.mcpServers().get().isEmpty()) {
            // CC runAgent.ts:104-110 无 frontmatter MCP → 直接返 parentClients（共享继承）
            return new AgentMcpServers.InitResult(effectiveParentClients, List.of(), () -> {});
        }

        List<AgentMcpServers.McpServerSpec> specs = new ArrayList<>();
        for (Map<String, Object> mcpMap : agentDefinition.mcpServers().get()) {
            // ── [MCP-I-9 返工 R3] CC 判别 (runAgent.ts:140-170 / loadAgentsDir.ts:66) ──
            // CC mcpServers item = union(string, z.record([name]: config))：
            //   * keyed inline（CC 真源 schema） = {[serverName]: config} —— 单 key 且 value 为 config Map
            //   * string-ref = {"name": ref}（loadAgentsDir 把 string 项包成 {"name": ref}）
            //   * flat inline（Java 既有测试形态）= {name, command, type, args, env} 顶层配置
            // 首轮判别器 command.isBlank() && !has type && !has command 对 keyed 形式顶层
            // 无 command/type → 误判 string-ref（name=「unnamed」查 DB miss → 静默丢弃），
            // 违反 CC runAgent.ts:152-170（inline 取 entries[0] 键为 name）。
            if (mcpMap.size() == 1 && mcpMap.values().iterator().next() instanceof Map) {
                Map.Entry<String, Object> entry = mcpMap.entrySet().iterator().next();
                @SuppressWarnings("unchecked")
                Map<String, Object> cfg = (Map<String, Object>) entry.getValue();
                specs.add(AgentMcpServers.fromConfig(entry.getKey(), cfg));
                log.info("[SubagentExecutor] keyed inline MCP server '{}' (type={}, 对齐 CC runAgent.ts:163-169)",
                        entry.getKey(), cfg.getOrDefault("type", "stdio"));
                continue;
            }
            // keyed inline 多 key → CC runAgent.ts:155-162 entries.length !== 1 → warn + continue（跳过）
            if (!mcpMap.isEmpty() && mcpMap.values().stream().allMatch(v -> v instanceof Map)) {
                log.warn("[SubagentExecutor] 无效 keyed MCP spec（应恰含一个 serverName→config 键，"
                        + "对齐 CC runAgent.ts:155-162 entries.length!==1）: {} → 跳过", mcpMap.keySet());
                continue;
            }
            // string-ref：仅 {"name": ref}（value 为 String）· [MCP-I-9 Q-32] 对齐 CC runAgent.ts:140-151
            if (mcpMap.size() == 1 && mcpMap.containsKey("name")
                    && mcpMap.get("name") instanceof String) {
                String refName = (String) mcpMap.get("name");
                if (mcpServerNameResolver != null) {
                    java.util.Optional<AgentMcpServers.McpServerSpec> resolved =
                        mcpServerNameResolver.apply(refName);
                    if (resolved.isPresent()) {
                        specs.add(resolved.get());
                        log.info("[SubagentExecutor] Q-32 按名解析 MCP server '{}' 命中 DB（string-ref）",
                                refName);
                    } else {
                        // CC runAgent.ts:145-151 找不到 → warn + continue（跳过，不抛）
                        log.warn("[SubagentExecutor] Q-32 MCP server 未找到: '{}'（string-ref，跳过；"
                                + "对齐 CC runAgent.ts:145-151）", refName);
                    }
                } else {
                    // 双轨缺口兜底：resolver 未注入 → warn + 跳过（不再 fall-through 空 command）
                    log.warn("[SubagentExecutor] string-ref '{}' 但按名解析器未注入 → 跳过（需接线 "
                            + "setMcpServerNameResolver，对齐 CC runAgent.ts:140-151）", refName);
                }
                continue;
            }
            // flat inline（Java 既有测试形态）：顶层 name/command/type/args/env
            String name = Objects.toString(mcpMap.get("name"), "unnamed");
            String command = Objects.toString(mcpMap.get("command"), "");
            @SuppressWarnings("unchecked")
            List<String> args = mcpMap.get("args") instanceof List
                    ? (List<String>) mcpMap.get("args") : List.of();
            @SuppressWarnings("unchecked")
            Map<String, String> env = mcpMap.get("env") instanceof Map
                    ? (Map<String, String>) mcpMap.get("env") : Map.of();
            // [MCP-I-9 Q-32] inline spec 保持 stdio 缺省（McpServerSpec 4 参 ctor 兜底 type=stdio）
            specs.add(new AgentMcpServers.McpServerSpec(name, command, args, env));
        }

        if (mcpTransportFactory == null) {
            // [S5 P0 差异 2] 2 参 stub 分支已删 (AgentMcpServers 的 @Deprecated 2 参重载 +
            //   connectToServerStdio 已删除). 有 frontmatter MCP 必须注入 factory — 对齐 CC 总是
            //   真实 tools/list (CC runAgent.ts 无 'stub without transportFactory' 路径).
            throw new IllegalStateException(
                "initializeAgentMcp: McpTransportFactory required for frontmatter MCP servers "
                    + "(2 参 stub 已删, 强制注入 factory)");
        }
        try {
            // [S5 P0 差异 2] 传 agentDefinition.source (CC runAgent.ts:117 isSourceAdminTrusted)
            //   + pluginOnlySettingsSupplier (CC :118 isRestrictedToPluginOnly('mcp'))
            //   + mcpToolTimeoutMs (CC client.ts:224 getMcpToolTimeoutMs).
            log.info("[SubagentExecutor] initializeAgentMcp: 走 7 参重载（factory 已注入, {} specs, "
                    + "source={}, timeoutMs={}, parentClients={}, elicitationMachine={}）", specs.size(),
                    agentDefinition.source(), mcpToolTimeoutMs, effectiveParentClients.size(),
                    mcpElicitationMachine != null);
            return AgentMcpServers.initialize(
                    Optional.of(specs), effectiveParentClients, mcpTransportFactory,
                    agentDefinition.source(), pluginOnlySettingsSupplier, mcpToolTimeoutMs,
                    mcpElicitationMachine);
        } catch (Exception e) {
            log.warn("[SubagentExecutor] AgentMcpServers.initialize 失败: {} - {}",
                    e.getClass().getSimpleName(), e.getMessage());
            // [MCP-I-9 Q-30] 失败也保留 parentClients（父连接共享不受子 agent MCP 失败影响）
            return new AgentMcpServers.InitResult(effectiveParentClients, List.of(), () -> {});
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 15 helper: maybeStartSummary (S5 P1 差异 3 · CC agentToolUtils.ts:543-553)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 摘要门控 spawn 路径枚举 · 对齐 CC 四个 summary 生产点三套门语义（规则三禁止统一为单一三 flag 或）。
     *
     * <p>CC 真源（Read 实证）:
     * <ul>
     *   <li>{@code ASYNC} — async-from-start: {@code isCoordinator || isForkSubagentEnabled() ||
     *       getSdkAgentProgressSummariesEnabled()}（AgentTool.tsx:750，三 flag 或）</li>
     *   <li>{@code SYNC} — sync: {@code summaryTaskId && getSdkAgentProgressSummariesEnabled()}
     *       （AgentTool.tsx:852，SDK 门 + 前台任务登记守卫）</li>
     *   <li>{@code BACKGROUNDED} — backgrounded: {@code getSdkAgentProgressSummariesEnabled()}
     *       （AgentTool.tsx:934，仅 SDK 门）</li>
     *   <li>{@code RESUME} — resume: {@code isCoordinatorMode() || isForkSubagentEnabled() ||
     *       getSdkAgentProgressSummariesEnabled()}（resumeAgent.ts:250-253，三 flag 或）</li>
     * </ul>
     */
    public enum SummarySpawnPath {
        /** CC AgentTool.tsx:750 async-from-start · 三 flag 或. */
        ASYNC,
        /** CC AgentTool.tsx:852 sync · summaryTaskId && sdk（前台任务登记守卫）. */
        SYNC,
        /** CC AgentTool.tsx:934 backgrounded · 仅 sdk 门. */
        BACKGROUNDED,
        /** CC resumeAgent.ts:250-253 resume · 三 flag 或. */
        RESUME
    }

    /**
     * [RF-2 返工] sync 路径前台任务登记 seam（Step 19.7 提取，供生产链路级测试直达）。
     *
     * <p>对齐 CC AgentTool.tsx:818-833 + :843：仅 sync 路径（{@code !isBackgroundTasksDisabled} 时）
     * {@code registerAgentForeground} 成功才得 {@code summaryTaskId = foregroundTaskId}（taskId===agentId
     * 合一，LocalAgentTask.tsx:132/406）。返回的 {@code BackgroundTask} 由 Step 21 finally 注销
     * （CC AgentTool.tsx:1162-1184 unregisterAgentForeground 等价）。
     *
     * <p>此前该逻辑内联于 executeStreaming，测试只能静态断言 {@link #maybeStartSummary} 门，无法覆盖
     * 「SubagentTool 注入 backgroundTaskRunner → 此处登记 → summaryTaskId 写回」生产接线（RF-2 反思
     * P0-② 假接线：setBackgroundTaskRunner 全仓 0 调用 → 守卫恒 false）。提取后生产链路测试可直达本
     * seam，锁定全链而非仅静态门。
     *
     * @param agentId          子代理 UUID（CC 合一 taskId）
     * @param description      任务描述（CC registerAgentForeground description，AgentTool.tsx:821）
     * @param prompt           agent prompt（CC LocalAgentTask.tsx:119）
     * @param agentType        Agent 类型名（general-purpose 等）
     * @param createSessionId  创建会话 sessionId（Phase 4 cron-notify：由 executeStreaming 的
     *                         {@code agentTuc.sessionId()}（父继承会话）透传；tool-exec 池线程无 MDC）
     * @return 已登记的前台 BackgroundTask；spawnPath 非 SYNC 或 runner 未注入 → null
     */
    BackgroundTask registerSyncForeground(String agentId, String description, String prompt, String agentType,
                                          String createSessionId) {
        if (summarySpawnPath != SummarySpawnPath.SYNC || backgroundTaskRunner == null) {
            return null;
        }
        BackgroundTask registered = backgroundTaskRunner.registerAgentForeground(
            agentId, description, prompt, agentType, createSessionId);
        this.summaryTaskId = registered.id();
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] RF-2: sync 路径前台任务已登记 summaryTaskId={} agent={}",
                this.summaryTaskId, agentId);
        }
        return registered;
    }

    /**
     * 子 agent loop 启动前接通周期摘要 · 对齐 CC agentToolUtils.ts:543-553
     * ({@code onCacheSafeParams → startAgentSummarization(taskId, asAgentId(taskId), params, rootSetAppState)}).
     *
     * <p><b>[R31-03 返工] CC 触发门按 spawn 路径拆分（三套门，规则三禁止统一为单一三 flag 或）</b>:
     * <ul>
     *   <li>{@link SummarySpawnPath#ASYNC} — {@code isCoordinator || isForkSubagentEnabled() ||
     *       getSdkAgentProgressSummariesEnabled()}（三 flag 或 · AgentTool.tsx:750）</li>
     *   <li>{@link SummarySpawnPath#RESUME} — 同三 flag 或（resumeAgent.ts:250-253）</li>
     *   <li>{@link SummarySpawnPath#SYNC} — {@code summaryTaskId != null && sdk}（SDK 门 + 前台
     *       任务登记守卫 · AgentTool.tsx:852/:818-833/:843）</li>
     *   <li>{@link SummarySpawnPath#BACKGROUNDED} — {@code sdk}（仅 SDK 门 · AgentTool.tsx:934）</li>
     * </ul>
     *
     * <p>修复前（S5-9 TODO → R31-03 初返工）：统一三 flag 合取，缺 sync {@code summaryTaskId &&}
     * 守卫（reverify-t3r1 §8 #5 判 △）。本次按 CC 四生产点三套门逐路径对齐。
     *
     * <p>static seam (Pattern #14): executeStreaming Step 19/20 之间调用本方法; 单测直接验证
     * 各 spawn 路径门 → start 被调 (activeAgents 含 agentId), 门关 → null.
     *
     * @param spawnPath                    spawn 路径类型（ASYNC/SYNC/BACKGROUNDED/RESUME），决定门语义
     * @param summaryTaskId                sync 路径前台任务登记 ID（CC AgentTool.tsx:843
     *                                     foregroundTaskId）；Java 无前台登记恒 null → sync 门恒 false
     * @return AgentSummaryHandle; summaryService/coordinatorMode 未注入或对应路径门关 → null
     */
    public static AgentSummaryHandle maybeStartSummary(
            SummarySpawnPath spawnPath,
            String summaryTaskId,
            AgentSummaryService summaryService,
            CoordinatorMode coordinatorMode,
            boolean sdkAgentProgressSummariesEnabled,
            String agentId,
            Path sessionDir,
            String sessionId,
            LlmProviderFactory llmProviderFactory,
            ProviderConfig providerConfig,
            String modelName,
            // [agent-summary-providerType] 摘要旁路的协议/模型名解析来源（见
            // SummarySummarizerImpl#setModelConfigResolver 的 WHY）。null = 测试直构，
            // 摘要回落到改造前默认路由（不 NPE）。
            com.nexusai.infra.llm.ModelConfigResolver modelConfigResolver,
            AgentProgressTracker progressTracker,
            SdkEventQueue sdkEventQueue,
            com.nexusai.application.agent.subagent.AgentContext agentContext,
            // [usage-gateway] 会话账本注册表（可 null = 不记账）· 逐级显式传递到 SummarySummarizerImpl，
            //   使「子代理周期摘要」这次非流式旁路调用的用量记入同一会话账目（此前完全不计费）。
            //   WHY 作为形参而非读实例字段：本方法是 static seam（Pattern #14，单测直接调用），
            //   实例字段在静态上下文不可达（用户铁律：不用 ThreadLocal 绕）。
            com.nexusai.application.agent.cost.SessionUsageAccountingRegistry usageLedgerRegistry) {
        if (summaryService == null || coordinatorMode == null) {
            return null;
        }
        // [coordinator 单一来源] coordinator 项走唯一判定（DB 覆盖 → 回落本形参 feature+env），
        //   与工具池 / 权限链 / fork 互斥同源；此前只读形参 ⇒ DB-only 激活时 ASYNC 摘要门漏开。
        // [coordinator-session V75] 会话感知入口（静态槽 + 会话列）· 会话层来源 = 本方法形参 sessionId
        boolean coordinator = com.nexusai.application.agent.prompt.PromptAlignSettingsResolver
            .staticCoordinatorModeActiveForSession(sessionId, coordinatorMode);
        boolean fork = ForkSubagent.isForkSubagentEnabled();
        boolean sdk = sdkAgentProgressSummariesEnabled;
        // CC 三套分路径门 (AgentTool.tsx:750/:852/:934 + resumeAgent.ts:250-253):
        //   ASYNC/RESUME → coordinator || fork || sdk
        //   SYNC         → summaryTaskId != null && sdk
        //   BACKGROUNDED → sdk
        boolean enableSummarization = switch (spawnPath) {
            case ASYNC, RESUME -> coordinator || fork || sdk;
            case SYNC -> summaryTaskId != null && sdk;
            case BACKGROUNDED -> sdk;
        };
        if (!enableSummarization) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] R31-03: 摘要门未命中, 跳过 summary 启动 spawnPath={} agent={} "
                    + "(coordinator={} fork={} sdk={} summaryTaskId={})",
                    spawnPath, agentId, coordinator, fork, sdk, summaryTaskId);
            }
            return null;
        }
        // CC agentSummary.ts:46 startAgentSummarization + :68 readTranscript 用同一 sessionDir/sessionId
        SummarySummarizer summarizer = new SummarySummarizerImpl(
            sessionDir, sessionId, llmProviderFactory, providerConfig, modelName);
        // [usage-gateway] 摘要调用（非流式旁路）也要记账：把会话账本注册表交给摘要器，
        //   使其内部经请求网关记账（未装配 → 不记账，行为等价改造前）。
        if (summarizer instanceof SummarySummarizerImpl impl) {
            impl.setUsageLedgerRegistry(usageLedgerRegistry);
            // [agent-summary-providerType] 与主链同协议：类型 + SDK 模型名由共享解析器给出。
            //   缺失时（测试直构）→ null，网关回落默认（行为等价改造前）。
            impl.setModelConfigResolver(modelConfigResolver);
        }
        // [RF-2 ①] updateCallback 由 no-op → AgentProgress 通道 · 对齐 CC updateAgentSummary
        //   （LocalAgentTask.tsx:359-407）：写入 progress.summary + 按 sdk 门发射 task_progress。
        AgentSummaryHandle handle = summaryService.start(
            agentId, agentId, summarizer, summary -> {
                if (progressTracker != null) {
                    // C2 · 会话归属显式化：sessionId 为本方法形参（= 子代理继承的父会话，CC
                    //   agentSummary.ts:46 与 startAgentSummarization 同源），显式捕获进回调，
                    //   发射 task_progress 时归属该会话。
                    progressTracker.applySummary(summary, sdk, sdkEventQueue, sessionId);
                }
            },
            // [S1-T7] 归因上下文以值捕获后随摘要状态下传到 scheduler 池线程（见 maybeStartSummary javadoc）。
            agentContext);
        log.info("[SubagentExecutor] [S5 P1] summary 已接通: spawnPath={} agent={} session={} "
            + "(coordinator={} fork={} sdk={} summaryTaskId={})",
            spawnPath, agentId, sessionId, coordinator, fork, sdk, summaryTaskId);
        return handle;
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 15 helper: mergeToolsUniqByName
    // ════════════════════════════════════════════════════════════════════════

    List<Tool> mergeToolsUniqByName(List<Tool> resolved, List<Tool> mcpTools) {
        if (mcpTools.isEmpty()) return new ArrayList<>(resolved);
        Map<String, Tool> merged = new LinkedHashMap<>();
        // resolved tools 优先级更高（先放）
        for (Tool t : resolved) merged.put(t.name(), t);
        // MCP tools 补充（不覆盖）
        for (Tool t : mcpTools) merged.putIfAbsent(t.name(), t);
        return new ArrayList<>(merged.values());
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 16 helper: buildAgentOptions
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Agent 运行选项 · 对齐 CC runAgent.ts:667-695 agentOptions 11 字段
     * （DEL-SP-10 已删 appendSystemPrompt 错标字段，见 buildAgentOptions Javadoc）
     *
     * <p>替代原有的 {@code Map<String, Object>}，提供类型安全的 agent 运行配置。
     */
    record AgentRunOptions(
            List<Tool> tools,
            boolean useExactTools,
            boolean isNonInteractiveSession,
            String mainLoopModel,
            Map<String, Object> thinkingConfig,
            // [IMP2-05 运行时接线] querySource 字段复活：runSubagentQueryLoop 构建 QueryParams 时
            //   经 .withQuerySourceValue(agentOptions.querySource()) 消费（:3979 接线），值源自
            //   resolveQuerySource(isForkPath, agentDefinition)（:1445 组合点，对齐 CC promptCategory.ts:16-28
            //   getQuerySourceForAgent → AgentTool.tsx:609 + runAgent.ts:694 fork 子继承父）：fork →
            //   'agent:builtin:fork'；非 fork 内置 → 'agent:builtin:<type>' / 'agent:default'；自定义/插件 →
            //   'agent:custom'。枚举 QuerySource（FORK/SUBAGENT）仍独立承担守卫类别（autocompact 递归守卫 /
            //   persist gate / 529 / main-thread 判定），本字段承担 agentType 级精确值。
            String querySource,
            // [MCP-I-9 Q-30] int mcpClientCount → List<McpServerConnection> mcpClients
            //   · 对齐 CC runAgent.ts:685 agentOptions.mcpClients = mergedMcpClients
            //   (连接对象传递，非 int 计数；0 读取点契约替换，符合「未上线可破约」).
            List<AgentMcpServers.McpServerConnection> mcpClients,
            Map<String, Object> mcpResources,
            Map<String, AgentDefinition> agentDefinitions,
            boolean verbose,
            // [OD-11 对齐 CC 无默认] null = 无限轮 (CC query.ts:190 不设默认值)
            Integer maxTurns,
            /** [agent-observer 2026-11-15] 调用方（父）agent 类型 · observer fan-out 用。 */
            String parentAgentType) {
        AgentRunOptions {
            if (tools == null) tools = List.of();
            if (thinkingConfig == null) thinkingConfig = Map.of();
            if (mcpClients == null) mcpClients = List.of();
            if (mcpResources == null) mcpResources = Map.of();
            if (agentDefinitions == null) agentDefinitions = Map.of();
        }
    }

    /**
     * 派生子代理 querySource 组合值 · 对齐 CC promptCategory.ts:16-28 + runAgent.ts:694。
     *
     * <p><b>IMP-SUB-15 返工 R2（规则九）</b>：原 :1361-1363 三元内联于 execute() Step 10，
     * 无法被测试锁定——4 条 helper 测试打在 {@code AgentDefinition.querySourceForAgent()} 上，
     * 即使把非 fork 分支改回旧公式或删除整段组合仍全绿，对生产接线零保护。抽取为
     * package-private 静态方法后接线本体可回归（非 fork 值面 + fork 常量直接锁在此方法）。
     *
     * <p><b>死路径披露（返工 R1b）</b>：返回值非 fork 分支当前**无运行时消费点**——
     * {@code AgentRunOptions.querySource}（本文件 :3287）0 读取点；运行时 querySource 由
     * QueryParams（:3642）经 {@code isForkPath} 独立派生（FORK/SUBAGENT 枚举 →
     * {@code 'agent:builtin:fork'}/{@code 'agent:subagent'}）。非 fork 精确值域
     * （{@code agent:builtin:&lt;type&gt;}/{@code agent:custom}）复活归 IMP2-05。
     *
     * @param isForkPath      是否 fork 子 agent 路径（true → 恒 FORK_QUERY_SOURCE）
     * @param agentDefinition 目标 AgentDefinition（非 fork 路径用于派生 CC 值面）
     * @return fork → {@code ForkSubagent.FORK_QUERY_SOURCE}（{@code 'agent:builtin:fork'}）；
     *         非 fork → {@code agentDefinition.querySourceForAgent()}
     */
    static String resolveQuerySource(boolean isForkPath, AgentDefinition agentDefinition) {
        return isForkPath
            ? ForkSubagent.FORK_QUERY_SOURCE
            : agentDefinition.querySourceForAgent();
    }

    /**
     * 构建 agentOptions · 对齐 CC runAgent.ts:667-695
     *
     * <p>CC 12 字段：tools, useExactTools, isNonInteractiveSession, mainLoopModel,
     * thinkingConfig, querySource, mcpClients, mcpResources, agentDefinitions,
     * appendSystemPrompt, verbose, maxTurns。
     * Java 记录 11 字段：appendSystemPrompt 为错标死字段（DEL-SP-10）已删 —— 调用点 :995
     * 实传的是 agentSystemPrompt，而 CC runAgent.ts:673 真语义是继承父 appendSystemPrompt，
     * 字段名与承载值双错；无任何读取点（grep agentOptions.appendSystemPrompt() 全仓库 0 命中）。
     */
    private AgentRunOptions buildAgentOptions(
            List<Tool> allTools, String effectiveModel, boolean isAsync,
            boolean useExactTools, AgentDefinition agentDefinition,
            String querySource, List<AgentMcpServers.McpServerConnection> mcpClients,
            Map<String, Object> inheritedThinkingConfig, String parentAgentType) {
        // [OD-11 对齐 CC 无默认] null = 无限轮 (CC query.ts:190 不设默认值)
        Integer maxTurns = agentDefinition.maxTurns().orElse(null);
        // [ODF-C3] 非 fork 子 Agent 同样携带附加 agents map（SDK request.agents 对齐 print.ts:4381-4383）
        Map<String, AgentDefinition> agentDefs = additionalAgentDefinitions != null
            ? additionalAgentDefinitions : Map.of();
        // [MCP-I-9 Q-30] 直传 mergedClients（父+agent）· CC runAgent.ts:685
        //   agentOptions.mcpClients = mergedMcpClients（旧 int mcpClientCount > 0 ? : 0 已删）
        return new AgentRunOptions(
                allTools, useExactTools, isAsync, effectiveModel,
                inheritedThinkingConfig, querySource,
                mcpClients,
                Map.of(), agentDefs,
                false, maxTurns, parentAgentType);
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 5 helper: createSubagentToolUseContext → delegated to createSubagentContext.create()
    // 对齐 CC runAgent.ts:700-714 + forkedAgent.ts:345-462
    // 实际调用在 execute() Step 5，不再使用独立 helper 方法
    // ════════════════════════════════════════════════════════════════════════

    // ════════════════════════════════════════════════════════════════════════
    // Step 18 helper: resolveSessionDir + record transcripts
    // ════════════════════════════════════════════════════════════════════════

    // [R-A11] buildWorktreeSlug 已迁移至 ForkWorktreePaths.buildWorktreeSlug(String earlyAgentId)
    //   (CC AgentTool.tsx:591 对齐)。旧 UUID 实现基于 packed UUID 前 8 位随机 hex 首字符,
    //   与 CC earlyAgentId.slice(0,8) ('a' 前缀) 语义不同 (R3-WF-F concerns-4), 已删除。

    /**
     * 会话目录根 · [R1] 旧 {java.io.tmpdir}/nexusai-sessions 平铺根 → config-home 项目 slug 目录
     * （{@link com.nexusai.application.agent.tool.SessionStorage#sessionProjectDir}）。
     *
     * <p><b>[F1 2026-09-16] 锚 = 稳定会话绑定项目根</b>（{@code CwdResolution.getProjectRoot}，
     * 经 {@code SessionStorage.sessionProjectRoot} 单点）—— 原「对齐 CC
     * {@code getProjectDir(getOriginalCwd())}」的说法<b>已不成立</b>：originalCwd 层被
     * {@code EnterWorktreeTool} 重锚 ⇒ 进 worktree 后换根，与读侧（hook 的 agent_transcript_path）
     * 分裂。⛔ 勿改回。详见 {@code SessionStorage.sessionProjectRoot} javadoc（含 CC gh-30217 对照）。
     *
     * <p>供 subagent sidechain transcript（AgentTranscript.getTranscriptPath/recordSidechainTranscript）
     * 使用 —— 与读侧 seam {@code SessionStorage.getAgentTranscriptPathForSession}、
     * 底层 {@code SessionStorage.getAgentTranscriptPath} 同根，双根分裂消除（AgentTranscript 双根统一）。
     *
     * @param sessionId 主会话 ID。null / 空白 / {@code SessionKeys.NO_SESSION} 哨兵 ⇒ 走<b>无会话命名出口</b>
     *                  （值 = 进程 {@code user.dir}，并打 ≥WARN）；DB 明确答「无此会话」/ 会话存在但未绑定
     *                  项目 / <b>无法判定</b>（回源器未接线、抛错、违约返回 null）⇒ <b>fail-loud 抛</b>
     *                  （⛔ 不是「回落 user.dir 兜底层」）
     */
    private Path resolveSessionDir(String sessionId) {
        return com.nexusai.application.agent.tool.SessionStorage.sessionProjectDir(sessionId);
    }

    private void recordSidechainTranscript(Path sessionDir, String sessionId,
                                           String agentId, List<Map<String, Object>> messages) {
        try {
            AgentTranscript.recordSidechainTranscript(sessionDir, sessionId, agentId, messages);
        } catch (Exception e) {
            log.warn("[SubagentExecutor] recordSidechainTranscript 失败: {}", e.getMessage());
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Step 20: subagent query loop · [H7-arch Phase 2] 改调 queryLoop（单一循环源）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * [RES-R6] resume 重建的 ContentReplacementState 注入 resumed 子 agent query loop session state。
     *
     * <p>对齐 CC resumeAgent.ts:194 {@code runAgentParams.contentReplacementState = resumedReplacementState}
     * → query.ts:372-389 {@code applyToolResultBudget(messages, toolUseContext.contentReplacementState, ...)}
     * 消费同一实例（per-message tool result budget 决策保真，prompt cache 前缀稳定）。
     *
     * <p>{@code state == null}（父 live state 不可得 / 非 resume）→ no-op，loop 保持默认 create
     * （CC toolResultStorage.ts:1006 {@code if (!parentState) return undefined} feature off 同语义）。
     *
     * @param deps  子 agent query loop deps（{@link com.nexusai.application.agent.loop.SubagentLoopDeps}，持隔离 {@code AgentLoopContext}）
     * @param state resume 重建的 ContentReplacementState（可为 null）
     */
    static void injectContentReplacementState(
            com.nexusai.application.agent.loop.SubagentLoopDeps deps, ContentReplacementState state) {
        if (deps == null || state == null) {
            return;
        }
        deps.context().sessionState().setContentReplacementState(state);
        log.info("[RES-R6] resume 重建的 ContentReplacementState 已注入 resumed 子 agent query loop: "
                + "seenIds={} replacements={} (CC resumeAgent.ts:194 → query.ts:372-389)",
            state.seenIds().size(), state.replacements().size());
    }

    /**
     * [usage-gateway] 解析子代理的记账归属 = 父节点派生的下一级 {@code child(子 agentId, SUBAGENT, label)}。
     *
     * <p><b>用户裁定</b>：子代理（含经它衍生的嵌套子代理）的 LLM 用量必须并入<b>父会话同一账目</b>的
     * 子节点；归属用父节点派生以保留层级（session → 主 agent(0) → 子代理(1) → 嵌套子代理(2)…），
     * 账本按此树聚合「费用与 token 用量的层级信息」。
     *
     * <p>父归属解析优先级（父节点键 = 该 agent 在账本树中的节点 id = 其 agentId 渲染）：
     * <ol>
     *   <li><b>发起方（spawn 上下文）节点</b>：{@code spawningTuc.agentId()} 非 null ⇒ 本子代理是由
     *       <b>某个子代理</b>再 spawn（嵌套）⇒ 其节点键 = 父代理的 a+16hex（父代理自己的
     *       runSubagentQueryLoop 已按同一渲染注册）⇒ 嵌套子代理拿到<b>真实 depth</b>。
     *       （主 agent 发起时该 TUC 的 agentId 恒 null ⇒ 本候选跳过。）</li>
     *   <li><b>本 agent 自身节点已存在</b>（resume 续跑复用原 agentId）⇒ 复用该节点归属：层级/父链
     *       保持，且与账本 {@code attach} 的 {@code computeIfAbsent} 语义一致（不重开节点、不改树）。</li>
     *   <li><b>会话根节点</b> = {@code UsageAttribution.top(sessionId, sessionId, MAIN, null)}
     *       （与 {@code LlmAgentLoop.doRun} 主 agent 装配逐字一致）。</li>
     *   <li><b>无会话</b>（null / 空白 / {@code SessionKeys.NO_SESSION} 哨兵）⇒
     *       {@code UsageAttribution.unknown(sessionId)}，不伪造层级。</li>
     * </ol>
     *
     * @param ledger          本会话账本（{@code registry.forSession(sessionId)} 产物）
     * @param spawningTuc     发起方（spawn）TUC（构造器级 {@code parentToolUseContext}；null = standalone）
     * @param childAgentId    子 agentId 字符串（本类既有渲染：a+16hex 优先，退化到 UUID 串）
     * @param taskDescription 子代理**任务名**（CC {@code AgentTool} 的 {@code description}：3-5 词任务短名
     *                        —— 与任务注册表 {@code registerSyncForeground(agentId, summaryDescription,…)}
     *                        同源 ⇒ 前端「统计/用量」两页显示同一个名字）；拿不到则 null/空白
     * @param subagentName    子代理**类型**名（{@code general-purpose} / {@code Explore} / {@code Plan}…）；
     *                        仅作 taskDescription 缺失时的回退
     * @param sessionId       子代理归属会话（父会话继承值 / 无会话哨兵）
     * @return 子归属（父归属派生；账本节点键 = {@link com.nexusai.infra.llm.UsageAttribution#nodeKey()}）
     */
    static com.nexusai.infra.llm.UsageAttribution subagentUsageAttribution(
            com.nexusai.application.agent.cost.SessionUsageLedger ledger,
            ToolUseContext spawningTuc,
            String childAgentId,
            String taskDescription,
            String subagentName,
            String sessionId) {
        com.nexusai.infra.llm.UsageAttribution parentAttribution = null;
        if (spawningTuc != null && spawningTuc.agentId() != null) {
            parentAttribution = ledger.attributionOf(spawningTuc.agentId());
        }
        if (parentAttribution == null && childAgentId != null) {
            parentAttribution = ledger.attributionOf(childAgentId);
        }
        if (parentAttribution == null) {
            boolean noSession = sessionId == null || sessionId.isBlank()
                || com.nexusai.common.SessionKeys.isNoSession(sessionId);
            parentAttribution = noSession
                ? com.nexusai.infra.llm.UsageAttribution.unknown(sessionId)
                : com.nexusai.infra.llm.UsageAttribution.top(sessionId, sessionId,
                    com.nexusai.infra.llm.UsageCategory.MAIN, null);
        }
        // [usage-label] 归属 label = **具体任务名**（见上 @param taskDescription）。
        //   WHY 不能直接用 subagentName：它是 agent **类型**名（general-purpose / Explore / Plan…），
        //   同一会话可跑多个同型子代理 ⇒ 「按代理层级」行名全一样（实测渲染成「通用型」「探索型」），
        //   用户读不出是哪一个（实测反馈：应显示具体名称而不是 xx 型）。
        //   taskDescription 缺失（teammate / fork-skill / workflow 三条走共享单例的路径不设该字段）
        //   → 回落类型名，⛔ 不伪造空串。
        String usageLabel = taskDescription != null && !taskDescription.isBlank()
            ? taskDescription
            : subagentName;
        return parentAttribution.child(childAgentId,
            com.nexusai.infra.llm.UsageCategory.SUBAGENT, usageLabel);
    }

    /**
     * 子 Agent 查询循环 · [H7-arch Phase 2] 改调 {@link LlmAgentLoop#queryLoop}（单一循环源）。
     *
     * <p>对齐 CC {@code runAgent.ts:748}：{@code for await (const message of query({...}))} -- subagent
     * 复用主 {@code query()}，LLM 循环全部委托。Java 等价：[H7-arch Phase 5-2 P3-③] 经
     * {@code contextFactory.shared()} 构造隔离 ctx + base TUC availableTools=effectiveTools
     * （工具隔离走 ToolUseContext，不再 fresh carrier），自动获得主循环已对齐的 5 步压缩管线 +
     * budgetTracker + stopHook + taskBudget 能力。
     *
     * <p>三障碍解决：
     * <ul>
     *   <li>abort：{@code abortControllerRef.onCancel(state::cancel)} -> loop {@code state.cancelled()}</li>
     *   <li>工具隔离：base TUC {@code withAvailableTools(effectiveTools)}（对齐 CC runAgent 工具隔离）</li>
     *   <li>state 构造：{@code new AgentState(systemPrompt, sessionId, agentId)} + appendMessage</li>
     * </ul>
     *
     * @param skillListingResume [P2-23 · 2026-09-11] 本子代理 run 是否续跑（= 复用原 agentId 的 resume
     *                          调用，由调用方经 {@code forkParams.resumedMessages() != null} 判定）·
     *                          透传 {@link LlmAgentLoop#queryLoop} 的 skill_listing 续跑判据：
     *                          {@code true} → 不整份重发清单（对齐 CC 同 agentId 的 {@code sent} 非空
     *                          → {@code newSkills} 空 → 不注入，attachments.ts:2799-2809）；
     *                          {@code false} → 该 agent 首份整份（CC 新 agentId {@code sent} 空 →
     *                          isInitial，attachments.ts:2672-2676）。
     */
    private SubagentResult runSubagentQueryLoop(
            ToolUseContext subagentCtx,
            AgentDefinition agentDefinition,
            List<Map<String, Object>> initialMessages,
            String agentSystemPrompt,
            AgentRunOptions agentOptions,
            List<Tool> allTools,
            String effectiveModel,
            String effectiveType,
            boolean isForkPath,
            boolean isAsync,
            PermissionMode permissionMode,
            boolean shouldAvoidPermissionPrompts,
            Path sessionDir,
            String lastRecordedUuid,
            Consumer<SubagentMessage> messageSink,
            ContentReplacementState contentReplacementState,
            AgentProgressTracker progressTracker,
            boolean skillListingResume,
            boolean explicitPermissionModeOverride) {

        // [agentid-cc-align] 已是 CC 单一 String 形态（a+16hex）。
        String agentId = subagentCtx.agentId();
        // [R3-WF-F IMP-SUB-12 返工] transcript/SubagentResult 键还原 a+16hex（S-12 桥），
        //   对齐 CC AgentTool.tsx:580 earlyAgentId = createAgentId() 格式。
        String agentIdHex = agentId;
        // [session-id-short] subagentCtx.sessionId() 已 String（short）
        String sessionId = subagentCtx.sessionId();

        // [OD-11 对齐 CC 无默认] null = 无限轮
        Integer maxTurns = agentOptions.maxTurns();

        // [ODF-C3 返工#3] 子 loop 消费 AgentOptions.agentDefinitions（SDK request.agents 语义）
        // 对齐 CC runAgent.ts:700-714 context.options.agentDefinitions + print.ts:4381-4383。
        // [IMP-SUB-19 #23] mergeOptionsAgentDefinitions 已前移至 Step 5（fork 路径构建
        // forkAgentOptions 后即时并入 additionalAgentDefinitions），此处不再经 subagentCtx 二次 merge。

        // [H7-arch Phase 5-2 P3-③] 工具隔离改 base TUC availableTools=effectiveTools
        //（对齐 CC runAgent toolUseContext.options.tools），不再换 carrier toolRegistry。
        if (contextFactory == null) {
            log.error("[SubagentExecutor] contextFactory 未注入, 无法走 queryLoop (P3-③ 要求 SubagentTool 注入 factory)");
            throw new IllegalStateException("contextFactory not injected - SubagentTool must setContextFactory(...)");
        }

        // 构造 subagent AgentState（隔离 messages/turnCount/maxTurns/systemPrompt）
        AgentState state = new AgentState(agentSystemPrompt, sessionId, agentId);
        // [agent-align 2026-11-15] Agent 定义的 omitClaudeMd ⇒ 本子代理 run 不注入 CLAUDE.md
        //   （对齐 CC：子代理不继承 user/project/local 的 CLAUDE.md；managed policy 仍保留）。
        if (agentDefinition != null) {
            if (Boolean.TRUE.equals(agentDefinition.omitClaudeMd().orElse(false))) {
                state.setOmitClaudeMd(true);
            }
            // [agent-align 2026-11-15] agent 级 compact 窗口（只收窄本 run）
            agentDefinition.autoCompactWindow().ifPresent(state::setAutoCompactWindow);
        }
        // ── [usage-gateway] 子代理记账归属 + 会话账本绑定 ──
        // 用户裁定：子代理用量必须并入父会话账目；归属用父节点派生以保留层级
        // （session → 主 agent(depth 0) → 子代理(1) → 嵌套子代理(2)…），账本按此树聚合
        // 「费用与 token 用量的层级信息」。此前子代理用隔离 AgentState 且不落库 ⇒ 用量丢失，
        // 本块把子归属显式挂到子 state（组装 ModelRequest 时由 loop 盖章给请求网关）。
        // 父归属解析优先级（嵌套真实 depth / resume 复用 / 会话根 / 无会话）见
        // {@link #subagentUsageAttribution}；未注入 registry（测试/手动直构）→ 不装配（等价改造前）。
        if (usageLedgerRegistry != null) {
            com.nexusai.application.agent.cost.SessionUsageLedger subagentLedger =
                usageLedgerRegistry.forSession(sessionId);
            // 子 agentId 字符串 = 本类既有渲染（a+16hex 优先，退化到 UUID 串），不新造格式。
            String childUsageAgentId = agentIdHex != null
                ? agentIdHex
                : (agentId != null ? agentId.toString() : null);
            // 顺序：先挂归属再挂账本（attachUsageLedger 在归属非空时才向账本登记本节点）。
            // [usage-label] 第 4 参 = 本次子代理的**具体任务名**（summaryDescription = CC AgentTool
            //   description，由 SubagentTool 在 execute 前设入）；第 5 参 = 类型名（回退用）。
            //   ⚠️ 只有 SubagentTool 会 setSummaryDescription，且它每次 new 本类（单次执行）⇒ 无跨调用残留；
            //   走共享单例的 teammate / fork-skill / workflow 路径该字段恒 null ⇒ 回落类型名。
            state.attachUsageAttribution(subagentUsageAttribution(
                subagentLedger, parentToolUseContext, childUsageAgentId,
                summaryDescription, subagentCtx.subagentName(), sessionId));
            state.attachUsageLedger(subagentLedger);
            if (log.isDebugEnabled()) {
                log.debug("[usage-gateway] 子代理记账归属已装配: sessionId={} agentId={} parentAgentId={} "
                        + "depth={} label={} ledgerCalls={}",
                    sessionId, childUsageAgentId,
                    state.usageAttribution().parentAgentId(), state.usageAttribution().depth(),
                    state.usageAttribution().label(), subagentLedger.totalCalls());
            }
        }
        // [C-31] fork effort 注入 · 对齐 CC SkillTool.ts:208-212（fork effort 合并进 agentDefinition）
        //   → query.ts:694（appState.effortValue 逐轮注入）。子 AgentState.effortValue 经
        //   LlmAgentLoop ModelRequest 构造（:2762 等价）自动携带到 fork LLM 请求 → AnthropicSdkProvider
        //   buildMessageParams（output_config.effort）。数据形态合并（withEffort）由此变为真实 LLM 应用。
        if (agentDefinition.effort().isPresent()) {
            state.setEffortValue(agentDefinition.effort().get());
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [C-31] 子 AgentState 注入 effortValue={} (CC SkillTool.ts:208-212)",
                        agentDefinition.effort().get());
            }
        }
        try {
            state.maxTurns(maxTurns);
            for (Map<String, Object> raw : initialMessages) {
                ChatMessageDto msg = convertToChatMessageDto(raw, sessionId);
                if (msg != null) state.appendMessage(msg);
            }
            // [IMP-G4 C7] 按名路由待办消息 · 启动瞬间先取出（CC queuePendingMessage →
            //   LocalAgentTask 每轮消费）。⚠️ 此刻 appendListener 尚未武装（下方 S4-1 才接线）——
            //   若直接 appendMessage，这批消息只进 state、不写转录、不推实时，resume/刷新即丢。
            //   故这里只 drain 暂存，等 listener 武装后统一 append（见下方「启动段待办落地」）。
            java.util.List<com.nexusai.application.agent.subagent.AgentNameRegistry.PendingAgentMessage>
                startupPending = agentNameRegistry != null
                    ? agentNameRegistry.drainPending(agentId.toString())
                    : java.util.List.of();
            int initialMsgCount = state.rawMessages().size();

            // [S4-1 流式化] 初始消息加载完成后武装 appendListener (mid-flight 单点方案):
            //   对齐 CC runAgent.ts:748-806 for-await 逐消息 yield — appendMessage 是唯一消息
            //   append 通道 (AgentState.java:698 单点, LlmAgentLoop 14 处 append + AgentLoopContext
            //   :1499/:1575/:1582 + StreamingToolExecutor 回写全部汇聚), 回调 = 实时转录
            //   (CC :794-800 recordSidechainTranscript) + 流式 emit (CC :804 yield message) +
            //   lastRecordedUuid 逐消息维护 (CC :801-802, progress 不更新).
            //   旧后置批量循环已删除 (P0-2 根因: 首消息不早于终态, 与 CC 实时语义相悖).
            //   回调体线程安全约束: StreamingToolExecutor 异步 append 跨线程触发, record 写文件 +
            //   sink.accept 均不持锁.
            java.util.concurrent.atomic.AtomicReference<String> currentParentUuid =
                new java.util.concurrent.atomic.AtomicReference<>(lastRecordedUuid);
            // [G2] 已落转录的 uuid 集合 · 供压缩落盘去重（"只写转录尚未有的消息"，对齐 CC
            //   runAgent.ts:792-805「Record only the new message with correct parent」）。
            //   并发集合：StreamingToolExecutor 异步 append 跨线程触发 listener（见上方线程安全约束）。
            //   两个来源都必须预置（缺任一都会写出重复内容）：
            //   ① initialMessages 的 "uuid" 键 = **c:2133 批量写入转录时实际落在文件里的 uuid**
            //      （AgentTranscript.enrichTranscriptMessage 就地回填，且 assignInitialMessageUuids
            //      幂等不覆盖 ⇒ 二者同值，即文件真值）；
            //   ② state 现存消息的 id = **DTO id 真值** —— ⚠️ 实测：convertToChatMessageDto
            //      （本类 :5901）对 user/assistant/tool 三分支**一律 UUID.randomUUID() 新建 id**，
            //      从不读 map 的 "uuid" ⇒ 初始批的 DTO id 与文件 uuid **不相等**；而压缩落盘回调
            //      收到的 postCompact 是 **DTO** 列表、只能按 DTO id 去重 ⇒ 只预置 ①（文件 uuid）
            //      对初始批**结构性不命中**，必须同时预置 ② 才真能挡住重复写入。
            Set<String> recordedIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
            for (Map<String, Object> m : initialMessages) {
                Object u = m != null ? m.get("uuid") : null;
                if (u != null) {
                    recordedIds.add(String.valueOf(u));
                }
            }
            for (ChatMessageDto m : state.rawMessages()) {
                if (m != null && m.id() != null) {
                    recordedIds.add(m.id());
                }
            }
            // [IMP-G4 E5] assistant 消息响应长度累计（setResponseLength 通道）· 对齐 CC
            //   AgentTool.tsx:1094-1102 getAssistantMessageContentLength → setResponseLength。
            //   Java setResponseLength 是 Consumer<String>（接收累计长度，StreamCompactSummary :651-652
            //   累加语义），此处按 CC 逐 assistant 消息累加 contentLength，total 经 accept 透传
            //   （fork 共享父 setResponseLength，子 agent 运行期间 spinner 反映子 agent 响应长度）。
            java.util.concurrent.atomic.AtomicLong subagentResponseLength =
                new java.util.concurrent.atomic.AtomicLong(0L);
            // [agent-observer 2026-11-15] 逐轮 digest 收集器（CC：每轮结束投递一次）
            com.nexusai.application.agent.subagent.ObserverDigestCollector observerDigest =
                new com.nexusai.application.agent.subagent.ObserverDigestCollector();
            // observer 类型存在性校验集合（CC bbr：declared observer 必须匹配可用 agent type）
            java.util.Set<String> observerAvailableTypes = new java.util.HashSet<>();
            for (AgentDefinition d : BuiltInAgents.getBuiltInAgents()) {
                if (d != null) observerAvailableTypes.add(d.agentType());
            }
            observerAvailableTypes.addAll(additionalAgentDefinitions.keySet());
            // observer 定义解析（resume 需要 selectedAgent）
            java.util.function.Function<String, AgentDefinition> observerDefResolver = type -> {
                AgentDefinition d = BuiltInAgents.get(type);
                return d != null ? d : additionalAgentDefinitions.get(type);
            };
            // [agent-observer fan-out] 子代理自身无 observer 时，继承父的观察关系（depth+1，上限 2）
            final AgentDefinition observerOwnerDef;
            final int observerFanoutDepth;
            AgentDefinition inheritedObserver = null;
            if (agentObserverService != null && agentDefinition.observer().isEmpty()
                    && agentOptions.parentAgentType() != null) {
                inheritedObserver = agentObserverService
                    .observedDefinitionOf(agentOptions.parentAgentType());
            }
            if (inheritedObserver != null) {
                observerOwnerDef = inheritedObserver;
                observerFanoutDepth = 1;
            } else {
                observerOwnerDef = agentDefinition;
                observerFanoutDepth = 0;
            }
            state.setAppendListener(msg -> {
                // [agent-observer] 收集本轮活动（assistant 文本 / 工具调用 / 工具结果）
                try {
                    if (msg.role() == Role.assistant) {
                        if (msg.content() != null && !msg.content().isBlank()) {
                            observerDigest.assistant(msg.content());
                        }
                        if (msg.toolCalls() != null) {
                            for (var tc : msg.toolCalls()) {
                                observerDigest.toolCall(tc.name(), tc.arguments());
                            }
                        }
                    } else if (msg.role() == Role.tool) {
                        observerDigest.toolResult(msg.content());
                    }
                } catch (Exception ignored) {
                    // 收集失败不影响主链（observer 是旁路能力）
                }
                // [IMP-G4 E5] assistant 消息 token 计数接线 · 对齐 CC AgentTool.tsx:1094-1102：
                //   getAssistantMessageContentLength（tokens.ts:183-207 文本/thinking/tool_use input 求和）
                //   → setResponseLength(len => len + contentLength)。Java ChatMessageDto content=文本、
                //   toolCalls=tool_use 列表，取两者长度和近似 CC contentLength。
                if (msg.role() == Role.assistant) {
                    int contentLength = msg.content() != null ? msg.content().length() : 0;
                    if (msg.toolCalls() != null) {
                        for (var tc : msg.toolCalls()) {
                            if (tc.arguments() != null) {
                                contentLength += tc.arguments().length();
                            }
                        }
                    }
                    if (contentLength > 0) {
                        long total = subagentResponseLength.addAndGet(contentLength);
                        // [冲突裁决·并集修复] IMP-SUB-19 #23 已删 SubagentContext 包装（create() 直接返回
                        //   ToolUseContext），subagentCtx 即 ToolUseContext —— 原 master IMP-G4 E5 的
                        //   subagentCtx.toolUseContext() 解包装调用改为直调（CC AgentTool.tsx:1094-1102
                        //   setResponseLength 语义不变）。
                        if (subagentCtx.setResponseLength() != null) {
                            subagentCtx.setResponseLength().accept(String.valueOf(total));
                        }
                    }
                    // [IMP-G4 F17] assistant 消息计数（完成遥测 assistant_message_count · 对齐 CC
                    //   finalizeAgentTool agentMessages.length）
                    assistantMessageCount++;
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] [IMP-G4 E5] assistant 消息响应长度累计: "
                                + "contentLength={} total={} count={} (CC AgentTool.tsx:1094-1102)",
                            contentLength, subagentResponseLength.get(), assistantMessageCount);
                    }
                }
                // [D-6] 逐 assistant message 进度累积 · 对齐 CC agentToolUtils.ts:571
                //   updateProgressFromMessage(tracker, message, ...) → getProgressUpdate(tracker)
                //   (LocalAgentTask.tsx:68-104)。CC 在 for-await 逐消息 yield 处调用；Java 等价位
                //   = appendListener（appendMessage 单点通道）。仅 assistant 消息累积，user/tool
                //   跳过（CC updateProgressFromMessage 首行 message.type !== 'assistant' return）。
                //   usage==null（OpenAI non-streaming 未解析，AgentUsage 已登记缺口）跳过——
                //   CC assistant message 恒有 usage，Java 数据缺口不伪造、不重置 latestInputTokens。
                if (progressTracker != null && msg.role() == Role.assistant && msg.usage() != null) {
                    int toolUseInMessage = msg.toolCalls() != null ? msg.toolCalls().size() : 0;
                    long beforeToolUse = progressTracker.toolUseCount();
                    long beforeToken = progressTracker.tokenCount();
                    progressTracker.accumulateFromMessage(msg.usage(), toolUseInMessage);
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] [D-6] progress 累积: agent={} assistant 消息 "
                                + "toolUse+{} → toolUse={} token={} (前 toolUse={} token={})",
                            agentId, toolUseInMessage,
                            progressTracker.toolUseCount(), progressTracker.tokenCount(),
                            beforeToolUse, beforeToken);
                    }
                }
                // 实时转录 + parent chain · 对齐 CC runAgent.ts:794-800
                //   recordSidechainTranscript([message], agentId, lastRecordedUuid)
                recordMessageTranscript(sessionDir, sessionId.toString(), agentIdHex,
                        msg, currentParentUuid.get());
                // [G2] 登记已落转录的 DTO id → 压缩落盘回调据此跳过「转录已有」的消息（去重）。
                //   注意顺序：本登记必须在 recordMessageTranscript **之后**（写成功才算已落）。
                if (msg.id() != null) {
                    recordedIds.add(msg.id());
                }
                // [P1-18] 2 参 toSubagentMessage: 注入 fork agentId + toolContent 判定,
                //   供 SkillToolImpl.buildForkProgressSink 回填 SkillProgressData.agentId
                //   (CC SkillTool.ts:256) 与 tool 块过滤 (CC SkillTool.ts:246-248).
                SubagentMessage out = toSubagentMessage(msg, agentIdHex);
                if (messageSink != null) {
                    if (log.isDebugEnabled()) {
                        log.debug("[SubagentExecutor] [S4-1 mid-flight] sink 接收 type={} parentUuid={} "
                                + "内容长度={} toolContent={} agentId={}",
                                out.getClass().getSimpleName(),
                                currentParentUuid.get() != null ? currentParentUuid.get() : "null",
                                msg.content() != null ? msg.content().length() : 0,
                                out.toolContent(), out.agentId());
                    }
                    messageSink.accept(out);
                }
                // CC runAgent.ts:801-802: progress 不更新 lastRecordedUuid, 其余消息更新。
                // ProgressMessage 现经 withOnToolProgress 独立通道产出（本方法下方 [REW-PROGRESS R32-03]
                //   .withOnToolProgress → toProgressMessage → messageSink），不落 appendListener
                //   （progress 非 AgentState 消息，独立通道是设计而非"不产出"）。本分支保留对齐
                //   CC runAgent.ts:801 progress 不更新 lastRecordedUuid；DEC-25 降级
                //   （messageSink==null async/非流式不产出）仍成立。
                if (!(out instanceof SubagentMessage.ProgressMessage) && msg.id() != null) {
                    currentParentUuid.set(msg.id());
                }
                // [agent-observer 2026-11-15] assistant 且没有后续工具调用 ⇒ 本轮结束 →
                //   渲染 digest（nonce/标签/2000/64000 截断）并投递。CC 每轮一次。
                if (agentObserverService != null && agentDefinition != null
                        && msg.role() == Role.assistant
                        && (msg.toolCalls() == null || msg.toolCalls().isEmpty())
                        && !observerDigest.isEmpty()) {
                    try {
                        observerDigest.turnEnded(msg.finishReason() != null
                            ? String.valueOf(msg.finishReason()) : "completed");
                        String rendered = observerDigest.render(
                            java.util.UUID.randomUUID().toString(),
                            agentDefinition.agentType(),
                            observerOwnerDef.observerMessage().orElse(null));
                        agentObserverService.publishDigest(
                            observerOwnerDef, rendered, subagentCtx, sessionId,
                            observerAvailableTypes, observerDefResolver, observerFanoutDepth);
                    } catch (Exception e) {
                        log.warn("[SubagentExecutor] observer digest 投递失败 agentId={}: {}",
                            agentId, e.toString());
                    } finally {
                        observerDigest.reset();
                    }
                }
            });

            // ── 启动段待办落地 · listener 已武装，append 才同时落转录 + 推实时 ──
            //   对齐 CC pending message 消费：每条成为一条真实 user 消息，追加在初始消息之后；
            //   coordinator 门控只改模型副本（本轮 messagesForQuery 从 state 重建，故此处不包壳，
            //   与运行中 drain 的「历史存原文」契约一致）。
            if (!startupPending.isEmpty()) {
                for (com.nexusai.application.agent.subagent.AgentNameRegistry.PendingAgentMessage pm
                        : startupPending) {
                    state.appendMessage(com.nexusai.application.agent.subagent.AgentNotificationMessages
                        .toChatMessage(pm));
                }
                log.info("[SubagentExecutor] [agent-notice] 启动段消费按名路由待办消息 {} 条 → "
                        + "落 state/转录/实时 (agentId={}, CC queuePendingMessage)",
                    startupPending.size(), agentId);
            }

            // ── [G2] 压缩产物落进**子代理自己的** transcript · 对齐 CC runAgent.ts:792-805 ──
            //   CC 把压缩产物当普通消息 yield 出 query()，子代理侧 isRecordableMessage
            //   （runAgent.ts:238-246 显式收纳 'system'+subtype==='compact_boundary'，:798）逐条
            //   recordSidechainTranscript ⇒ 落进**子代理自己的** jsonl。Java 子代理此前只武装
            //   appendListener（只覆盖 appendMessage 通道），压缩产物经
            //   AgentState.persistCompactedMessages（独立通道）⇒ 无人落盘 ⇒
            //   LlmAgentLoop.persistCompactedMessages 恒走 fail-loud「无落库通道」ERROR，
            //   且下轮 resume 从转录读回**压缩前全量** ⇒ 压缩白做。
            //   ⛔ 绝不写父会话 DB 表：子代理 boundary 若进父会话表，父会话加载时按「最后一个
            //   boundary」剪枝（ChatService:1291-1293 + BoundaryReader.findLastCompactBoundaryIndex）
            //   ⇒ 父真实历史被整段跳过（CC 取 leaf 时显式排除 sidechain，sessionStorage.ts:3900）。
            //   监听器本体抽到 {@link #compactTranscriptPersistListener}（同实现，零行为变化）——
            //   目的是让它成为同包测试可直接驱动的 seam（否则该 lambda 在私有方法内，接线只能靠
            //   全量 run 观测 ⇒ 「工厂/接线是否有守护」缺口，本仓已复现 6 次的同型问题）。
            armCompactTranscriptPersist(state, sessionDir, sessionId.toString(), agentIdHex,
                recordedIds, currentParentUuid);
    
            log.info("[SubagentExecutor] [H7-arch Phase 2] queryLoop 启动: agentId={} maxTurns={} initialMsgs={} tools={} model={}",
                    agentId, maxTurns, initialMsgCount, allTools.size(), effectiveModel);
    
            // [Phase A 任务 2] 启动前 abort 早停守卫 · 避免无意义的 LLM 调用.
            if (subagentCtx.abortController() != null
                    && subagentCtx.abortController().isCancelled()) {
                log.info("[SubagentExecutor] Query loop 启动前已 abort, 跳过 LLM 调用: agentId={}", agentId);
                // [S4] usage/totalTokens 兜底 (无 LLM 调用 → 0/EMPTY, 对齐 CC 无 assistant message 路径)
                return SubagentResult.aborted(
                        extractConclusionFromMessages(state.rawMessages()), 0, 0L, agentIdHex,
                        0L, AgentUsage.EMPTY, List.copyOf(state.modelView()));
            }
    
            // [H7-arch Phase 2] abort 关联 · abortControllerRef.onCancel -> state.cancel()
            // 对齐 CC query 内部检查 signal.aborted；Java loop L1798 state.cancelled() 由 abortController 驱动.
            // sync 模式 abortControllerRef = parentAbort（共享父引用），父 abort 立即触发 state.cancel().
            AbortController abortRef = subagentCtx.abortController();
            if (abortRef != null) {
                abortRef.onCancel(ac -> {
                    if (!state.cancelled()) {
                        state.cancel();
                        log.info("[SubagentExecutor] [H7-arch Phase 2] abortController 触发 state.cancel: agentId={}", agentId);
                    }
                });
            }
    
            com.nexusai.application.agent.loop.LoopResult result;
            // [IMP-SUB-25 返工 R1 门2] effectiveForkMode 提升到内层 try 外作用域：
            //   handoff 门 2（下方 :3716 classifyHandoffIfNeeded 调用点）需读子 agent 实际生效 mode
            //   （CC toolPermissionContext.mode 语义，runAgent.ts:415-432），而该值在内层 try 内派生
            //   （:3588 resolveEffectiveForkMode），try 结束即出作用域。初始值 = permissionMode（方法参数，
            //   仅在内层 try 异常提前返回时兜底；成功路径必被 :3588 覆盖后才走到 handoff 调用点）。
            PermissionMode effectiveForkMode = permissionMode;
            try {
                // [H7-arch Phase 5-2 P3-③] 接口层：SubagentLoopDeps 持 AgentLoopContext（factory.shared() 隔离 ctx）。
                // base TUC = subagentCtx（IMP-SUB-19 #23: create() 直接返回 ToolUseContext；
                //   fork 继承父回调 + queryTracking 新链）+ 修正 availableTools=effectiveTools
                // （对齐 CC runAgent 工具隔离）。
                com.nexusai.application.agent.loop.SubagentLoopDeps deps =
                    new com.nexusai.application.agent.loop.SubagentLoopDeps(
                        // [IMP-D F4/M-07] 子代理 LoopSessionState.workspaceDir 注入会话 projectRoot
                        //   （修 M-07 user.dir 兜底链：STOP hook transcript_path → P/<session>/subagents/...）。
                        //   本线程已由 spawn 作用域注入（Step 20），读 holder 即会话值。
                        // [批 4b-1] 原接线 AutoMemPaths.currentSessionProjectRootOrNull()（ThreadLocal 载体已删
                        //   ⇒ 恒 null）→ 改**按本子代理会话 id 查冻结表**（用户铁律：直传或按 sessionId 查；
                        //   ⛔ 不回落 config home）。来源覆盖全部调度线程（含原回放覆盖不到的 teammate 裸
                        //   线程）；查不到（未绑定会话）→ null → shared(null) 走既有「无会话上下文」分支。
                        contextFactory.shared(subagentCtx != null && subagentCtx.sessionId() != null
                            ? com.nexusai.common.SessionProjectRoot.getForSession(
                                subagentCtx.sessionId().toString())
                            : null));
                // [RES-R6] resume 重建的 ContentReplacementState 注入 query loop session state
                // （对齐 CC resumeAgent.ts:194 runAgentParams.contentReplacementState → query.ts:372-389
                //   applyToolResultBudget 消费同一实例）。null（父 live state 不可得 / 非 resume）→
                //   loop 保持默认 create（CC :1006 reconstructForSubagentResume 返 undefined feature off）。
                injectContentReplacementState(deps, contentReplacementState);
                java.util.List<String> consumedCommandUuids = new ArrayList<>();
                ToolUseContext baseTuc = subagentCtx.withAvailableTools(allTools);
                // [H9 v3 Gap①] 应用 agent 的 permissionMode 到子 base TUC (对齐 CC runAgent.ts:415-432)
                //   — 之前 resolvePermissionMode(agentDefinition) 的结果只传给 runSubagentQueryLoop
                //   但从未落到 base TUC, 导致 fork 子 agent 的 BUBBLE mode 生产不可达.
                //   CC 真源: agentPermissionMode 定义时覆盖 toolPermissionContext.mode (runAgent.ts:419-432),
                //   父 mode 为 bypassPermissions/acceptEdits/auto 时父优先级更高不覆盖 (:424-431).
                //   fork 的 ForkSubagentAgentDefinition permissionMode="bubble" → BUBBLE → toolExecContext
                //   据此派生 awaitAutomatedChecksBeforeDialog=true → gate coordinator 分支生产可达.
                PermissionMode parentMode = subagentCtx.permissionMode();
                effectiveForkMode = explicitPermissionModeOverride
                    ? permissionMode
                    : resolveEffectiveForkMode(agentDefinition, permissionMode, parentMode);
                // [B-2] shouldAvoidPermissionPrompts 落地 · 对齐 CC runAgent.ts:440-451:
                //   CC 经 agentGetAppState wrapper 每次读 state 时把 shouldAvoidPrompts 写入
                //   toolPermissionContext; Java 无函数式 getAppState wrapper → 等价位 = 在子
                //   base TUC permCtx 落 flag, 再由 AgentLoopContext.toolExecContext →
                //   PermissionContextBuilder 每轮重建时保真 (builder 4 参重载).
                //   覆盖条件: base TUC 已有 permCtx (父继承) 且 flag 不同 → 重建;
                //   standalone 无 permCtx 且应避免弹窗 → 新建最小 permCtx 作 flag 载体
                //   (否则 per-turn 重建拿不到 flag, 恒 false).
                com.nexusai.application.agent.permission.ToolPermissionContext basePermCtx = baseTuc.permissionContext();
                boolean baseAvoidFlag = basePermCtx != null
                    && basePermCtx.shouldAvoidPermissionPrompts();
                if (explicitPermissionModeOverride || effectiveForkMode != parentMode
                        || baseAvoidFlag != shouldAvoidPermissionPrompts) {
                    com.nexusai.application.agent.permission.ToolPermissionContext targetPermCtx;
                    if (basePermCtx != null) {
                        // 父继承的 permCtx 原样保留, 仅替换 shouldAvoidPermissionPrompts（显式 override 时同步 mode）
                        targetPermCtx = new com.nexusai.application.agent.permission.ToolPermissionContext(
                            explicitPermissionModeOverride ? effectiveForkMode : basePermCtx.mode(),
                            basePermCtx.alwaysAllowRules(), basePermCtx.alwaysDenyRules(),
                            basePermCtx.alwaysAskRules(), basePermCtx.additionalWorkingDirectories(),
                            basePermCtx.isBypassPermissionsModeAvailable(), basePermCtx.isAutoModeAvailable(),
                            basePermCtx.strippedDangerousRules(), shouldAvoidPermissionPrompts,
                            basePermCtx.awaitAutomatedChecksBeforeDialog(), basePermCtx.prePlanMode());
                    } else {
                        // standalone 无父 permCtx: 新建最小 permCtx 携带 flag (规则集空 — 与
                        // standalone TUC 现状一致, 仅补 flag 载体; per-turn 重建以 builder 结果为准)
                        targetPermCtx = new com.nexusai.application.agent.permission.ToolPermissionContext(
                            effectiveForkMode, java.util.Map.of(), java.util.Map.of(), java.util.Map.of(),
                            java.util.Map.of(), true, true, java.util.Map.of(),
                            shouldAvoidPermissionPrompts, false, null);
                    }
                    baseTuc = baseTuc.withPermissionContext(targetPermCtx, effectiveForkMode);
                    log.info("[SubagentExecutor] [H9 v3 Gap① + B-2] 子 base TUC permissionMode={}, "
                            + "shouldAvoidPermissionPrompts={} (agent={})",
                        effectiveForkMode, shouldAvoidPermissionPrompts, agentDefinition.agentType());
                }
                // [H7-arch Phase 5-2 B1] 调用方收敛：构造 loop.QueryParams（deps 从 params 读）。
                // [Q-3 fork querySource 递归守卫闭环] 对齐 CC runAgent.ts:694
                //   ...(useExactTools && { querySource }) + AgentTool.tsx:332 主检查读
                //   context.options.querySource === 'agent:builtin:fork'. fork 子 agent 的
                //   QueryParams.querySource 必须为 FORK, 经 buildSubagentAgentOptions(FORK) 映射回
                //   'agent:builtin:fork' 字符串注入 AgentOptions.querySource, 抗 autocompact 递归守卫
                //   (autocompact 只重写 messages 不重写 context.options). 非 fork path 保持 SUBAGENT.
                // [IMP2-05 运行时接线 · 分工] 枚举 forkQuerySource 承担守卫类别（autocompact 递归守卫 /
                //   persist gate / 529 / main-thread 判定消费 canonical），agentType 级精确值由
                //   agentOptions.querySource() 承担 —— 该值源自 resolveQuerySource(isForkPath,
                //   agentDefinition)（Step 10 :1445 组合点）：fork → 'agent:builtin:fork'
                //   （ForkSubagent.FORK_QUERY_SOURCE，对齐 CC runAgent.ts:694 fork 子继承父 querySource）；
                //   非 fork → agentDefinition.querySourceForAgent()（对齐 CC promptCategory.ts:16-28
                //   getQuerySourceForAgent → AgentTool.tsx:609 toolUseContext.options.querySource ??
                //   getQuerySourceForAgent(...)：内置 → 'agent:builtin:<type>' / 'agent:default'，
                //   自定义/插件 → 恒常量 'agent:custom'）。经 QueryParams.withQuerySourceValue 透传到
                //   loop 发射侧（LlmAgentLoop :3830 effectiveValue 优先取用），复活
                //   AgentRunOptions.querySource 死路径（:3522，原 0 读取点）。
                // [Fix-D4] workflow 后端委托（querySourceOverride='workflow'）→ agentOptions.querySource()
                //   已含该值（Step 10 组合点），守卫类别经 fromString 归一 WORKFLOW 枚举（canonical
                //   'workflow'）。persist gate（query.ts:376-378）按 canonical 前缀判定：'workflow'
                //   非 agent:/repl_main_thread → 不持久化（对齐 CC claudeCodeBackend.ts:304 'workflow'
                //   语义）。无法归一（标准子代理精确值 'agent:builtin:<type>'）→ 回退 isForkPath 派生
                //   （FORK/SUBAGENT）。fork 精确值 'agent:builtin:fork' 经 fromString 归一 FORK（守卫不变性）。
                QuerySource overrideCategory = QuerySource.fromString(agentOptions.querySource());
                QuerySource forkQuerySource = overrideCategory != null
                    ? overrideCategory
                    : (isForkPath ? QuerySource.FORK : QuerySource.SUBAGENT);
                String exactQuerySource = agentOptions.querySource();
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] [IMP2-05] querySource 派生: isForkPath={} 守卫类别={} "
                            + "精确值={} agentType={} (CC promptCategory.ts:16-28 + AgentTool.tsx:609 + runAgent.ts:694 + claudeCodeBackend.ts:304)",
                            isForkPath, forkQuerySource, exactQuerySource, agentDefinition.agentType());
                }
                com.nexusai.application.agent.loop.QueryParams queryParams =
                    com.nexusai.application.agent.loop.QueryParams.forLoop(
                        // [prompt-assembly-B] forLoop 第 2 实参 = QueryParams.systemPrompt（CC SystemPrompt
                        //   段数组语义）——本行仍传 List.of() 占位，真实值由 forLoop 之后的
                        //   collectRunMaterial 回灌（调用方 = CC QueryEngine.ts:302 位置）。子代理真实提示
                        //   来源 = AgentState.systemPrompt()（new AgentState(agentSystemPrompt, ...)）。
                        state.rawMessages(), java.util.List.of(), baseTuc,
                        forkQuerySource, effectiveModel, maxTurns, null, null, null, null,
                        deps, effectiveProviderConfig(effectiveModel))
                        // [IMP2-05 运行时接线] 注入 agentType 级精确 querySource（CC querySource 值域
                        //   唯一来源：promptCategory.ts:16-28 getQuerySourceForAgent → AgentTool.tsx:609
                        //   toolUseContext.options.querySource ?? getQuerySourceForAgent(...)，fork 子
                        //   继承父 runAgent.ts:694）。null 防护：resolveQuerySource 两分支均返回非 null
                        //   （常量 / querySourceForAgent 默认方法），withQuerySourceValue(null) 时发射侧
                        //   回退 category.canonical()（'agent:subagent' 聚合占位，向后兼容）。
                        .withQuerySourceValue(exactQuerySource)
                        // [R1-THINK] 注入派生 thinkingConfig（fork 继承父 / 非 fork disabled）——
                        //   forLoop 恒 null→disabled 是硬默认；此处用 withThinkingConfig 把 Step 17
                        //   派生结果（resolveForkThinkingConfig → AgentRunOptions.thinkingConfig）真正
                        //   注入 query loop，使 fork child 运行时继承父 thinking（CC runAgent.ts:682-684，
                        //   关闭 DISC-SUB-03 EV-FK-014 应用层惰性缺口）.
                        .withThinkingConfig(toThinkingConfig(agentOptions.thinkingConfig()))
                        // [REW-PROGRESS R32-03] 工具进度 → ProgressMessage 产出接线 · CC original:
                        //   toolExecution.ts:550 createProgressMessage（tool.call progress 回调 →
                        //   query.ts:1380-1387 yield update.message）→ runAgent.ts:792-805 yield progress
                        //   （isRecordableMessage('progress') 命中；progress 不更新 lastRecordedUuid :801-802）。
                        //   QueryParams.onToolProgress → AgentLoopContext/LlmAgentLoop exec.add(call,parent,
                        //   onProgress) → StreamingToolExecutor wrappedCallback（:1520-1540）转发到本消费者。
                        //   DEC-25 降级保留: messageSink==null（async worker / 非流式 execute）→ 不产出
                        //   （对齐 CC S4-7 async 无实时进度；仅流式 sink 消费端可见 progress）。
                        .withOnToolProgress(progress -> {
                            if (messageSink != null) {
                                SubagentMessage pm = toProgressMessage(progress);
                                if (log.isDebugEnabled()) {
                                    String desc = pm instanceof SubagentMessage.ProgressMessage pp
                                        ? pp.description() : "";
                                    log.debug("[SubagentExecutor] [REW-PROGRESS] sink 产出 ProgressMessage: "
                                            + "toolUseId={} desc={} (CC runAgent.ts:792-805 yield progress)",
                                            progress.toolUseId(),
                                            desc != null && desc.length() > 80 ? desc.substring(0, 80) + "..." : desc);
                                }
                                messageSink.accept(pm);
                            }
                        });
                // [prompt-assembly-B] 材料收集归位调用方（CC 分层第 1 层）：queryLoop 只消费已折好的
                //   systemPrompt/userContext/systemContext（query.ts:393-411「Immutable params」）。
                queryParams = LlmAgentLoop.collectRunMaterial(
                    queryParams.deps().context(), queryParams, state);
                log.info("[SubagentExecutor] [R1-THINK] thinkingConfig 注入 QueryParams: type={} budgetTokens={} "
                        + "(fork 继承父 / 非 fork disabled · CC runAgent.ts:682-684)",
                        queryParams.thinkingConfig().type(), queryParams.thinkingConfig().budgetTokens());
                log.info("[SubagentExecutor] [IMP2-05] 子 agent querySource 精确值注入: 守卫类别={} 精确值={} "
                        + "有效值={} agentType={} (CC promptCategory.ts:16-28 + AgentTool.tsx:609 + runAgent.ts:694)",
                        forkQuerySource, exactQuerySource,
                        QuerySource.effectiveValue(queryParams.querySource(), queryParams.querySourceValue()),
                        agentDefinition.agentType());
                // [P2-23 · 2026-09-11] skillListingResume 透传（原经 3 参重载硬传 false）：
                //   子代理 resume（复用原 agentId）→ true → SkillListingSentRegistry.decide 落
                //   「resume 且未初始化 → 抑制」/「已初始化 → 只发增量」分支，不再清 sent 重发整份
                //   （对齐 CC：同 agentId 的 sent 非空 → newSkills 空 → 不注入，attachments.ts:2799-2809）。
                //   全新 spawn → false → 该 agent 首份整份清单（CC 新 agentId sent 空 → isInitial，
                //   attachments.ts:2672-2676 turn-0 listing 保证不变）。
                // [批 5a-2] 压缩推送通道不再需要子代理补偿注册：
                //   · 进度 sink（[批 5a]）经 base TUC 透传（SubagentExecutor:460 source.onCompactProgress()）；
                //   · token-warning push 上下文由 LlmAgentLoop.compactWarningPushContext 在**消费点就地构造**
                //     —— 其输入 ctx.wsTemplate() / state.sessionId() 在子代理路径同样可得，且
                //     state.sessionId() == subagentCtx.sessionId()（本文件 :4032 → :4050），
                //     与原注册用的值同源 ⇒ 推送 topic 逐字不变。
                //   原「ThreadLocal 不跨线程 ⇒ 必须补偿注册」的成因（值在线程上不可达）已随载体删除消失。
                result = LlmAgentLoop.queryLoop(queryParams, state, consumedCommandUuids, skillListingResume);
            } catch (Exception e) {
                log.error("[SubagentExecutor] [H7-arch Phase 2] queryLoop 抛出: {}", e.toString());
                String fallbackText = extractConclusionFromMessages(state.rawMessages());
                // [S4] 异常路径 usage 兜底: 从已累积的 state.rawMessages() 提取 (可能含已产出的 assistant 消息)
                AgentUsage fallbackUsage = extractUsageFromMessages(state.rawMessages());
                // [A5-2] 子 Agent 预算求和分派：按 effectiveModel 判 anthropic（deepseek input 已含
                //   cache hit，4 项和双计 over-count）。mapper 不可得 → 回落 anthropic 语义。
                boolean fallbackAnthropic = (modelMapper != null && providerMapper != null)
                    ? ContextUsageCalculator.isAnthropic(modelMapper, providerMapper, effectiveModel)
                    : true;
                long fallbackTokens = extractTotalTokens(state.rawMessages(), fallbackAnthropic);
                // [R-A2] A-2 异常 catch 路径 totalToolUseCount 真实计数 · 对齐 CC agentToolUtils.ts:262-274
                //   countToolUses —— queryLoop 异常时 state.rawMessages() 可能已累积部分 assistant 消息
                //   （已产出的 tool_use 块），原两分支硬编码 0 会让父 Agent 在异常场景系统性低估子
                //   Agent 工具用量（tool budget / task-notification usage 段）。与正常完成路径 :4033
                //   同口径：从 initialMsgCount 起计数（父 context / fork 前缀 tool_use 不计入子 Agent）。
                int fallbackToolUseCount = countToolUses(state.rawMessages(), initialMsgCount);
                if (log.isInfoEnabled()) {
                    log.info("[SubagentExecutor] [R-A2] queryLoop 异常路径 totalToolUseCount 真实计数: "
                            + "agentId={} toolUseCount={} aborted={} (CC countToolUses agentToolUtils.ts:262-274)",
                            agentId, fallbackToolUseCount,
                            subagentCtx.abortController().isCancelled());
                }
                // [IMP-SUB-25 返工 R6] sync 错误恢复分类 · 对齐 CC AgentTool.tsx:1223-1252：
                //   syncAgentError 但已产出 assistant 消息（部分输出可能含危险动作）→ CC 仍运行
                //   classifyHandoffIfNeeded 并前置警告（:1235-1252）。Java 本 catch = 同场景的
                //   sync 错误恢复（返回 completed），非 abort 时镜像该语义。async 异常路径保持
                //   不分类（对齐 CC async catch agentToolUtils.ts:638- killAsyncAgent 无分类），
                //   故仅 !isAsync 分支走错误恢复分类。
                if (!subagentCtx.abortController().isCancelled() && !isAsync) {
                    fallbackText = applySyncErrorRecoveryClassification(
                            state.rawMessages(), effectiveForkMode, effectiveType,
                            fallbackToolUseCount,
                            subagentCtx, fallbackText);
                }
                // [fix-toolcall-fault B · 返工 R2] **throw 家族**（异常穿出 queryLoop）· 对齐 CC
                //   runAsyncAgentLifecycle catch → failAsyncAgent(taskId, msg)（agentToolUtils.ts:670-681）：
                //   零 assistant 文本（无任何交付物）→ status=failed + 结论=异常原文。
                //   ⚠️ 与模型/流错误分流：后者在 query 内被 yield 成 assistant 错误消息（query.ts:990-992）
                //   ⇒ 由正常收尾判 completed（见 resolveFinalConclusion ③）；本路径是 CC 的 throw 家族
                //   （agentToolUtils.ts:297-300 throw → catch :671），只有它落 failed。
                //   有部分产出时保持既有语义（completed + 部分结果 + sync 错误恢复分类，CC :1223-1252）。
                boolean zeroOutput = lastAssistantTextOrNull(state.rawMessages()) == null;
                String errText = e.getMessage() != null && !e.getMessage().isBlank()
                    ? e.getMessage() : e.toString();
                if (zeroOutput) {
                    log.warn("[SubagentExecutor] [fix-toolcall-fault B] queryLoop 异常 ∧ 零 assistant 文本 "
                            + "→ status=failed 结论=异常原文: agentId={} err={} "
                            + "(CC :297-300 throw → :671 failAsyncAgent 等价位)",
                        agentId, errText);
                } else if (isAsync && !subagentCtx.abortController().isCancelled()) {
                    // [对齐 CC async] 异常穿出 + 有部分产出：CC async 生命周期 catch 非 AbortError
                    //   → failAsyncAgent(status:'failed') + error:msg（agentToolUtils.ts:670-681）；
                    //   sync 同场景才保留 completed + 部分结果（AgentTool.tsx:1223-1252）。
                    log.warn("[SubagentExecutor] [CC async 对齐] queryLoop 异常 ∧ 部分产出 ∧ async "
                            + "→ status=failed 结论=异常原文: agentId={} err={}", agentId, errText);
                }
                return classifyThrownAfterPartial(fallbackText, errText, fallbackToolUseCount,
                    agentIdHex, fallbackTokens, fallbackUsage,
                    subagentCtx.abortController().isCancelled(), zeroOutput, isAsync,
                    List.copyOf(state.modelView()));
            }
    
            // [S4-1 流式化] 后置批量 transcript 录制 + 逐消息 emit 循环已删除 —
            //   实时性由 appendListener mid-flight 回调承担 (武装于初始消息加载后,
            //   见上方 setAppendListener), 本循环若保留会产生双 emit/双转录 (P0-2 根因).
            //   usage/totalTokens 仍从终态消息提取 (对齐 CC finalizeAgentTool agentToolUtils.ts:319/355).
            AgentState finalState = result.finalState();
    
            boolean aborted = result.aborted() || (finalState != null && finalState.cancelled());
            List<ChatMessageDto> summarySource = finalState != null ? finalState.rawMessages() : state.rawMessages();
            // [fix-toolcall-fault B] 收尾判定改单一判定点（结论 + 状态）· 对齐 CC 真源结构：
            //   ① 错误退出 ∧ 零 assistant 文本 ∧ **有错误文本** → completed + 结论=错误文本
            //      （CC query.ts:990-992 错误被 yield 成 assistant 消息 ⇒ 生命周期照常收下 ⇒
            //       finalizeAgentTool 取到该文本；旧实现落占位 "Subagent completed without final answer."
            //       ⇒ 父 Agent 拿到"完成"的空话、真错误被掩盖 = 用户报障"子代理没干成活"）
            //   ② 错误退出 ∧ 零文本 ∧ **连错误文本都没有（真零产出）** → status=failed
            //      （CC agentToolUtils.ts:297-300 throw → :671 failAsyncAgent 等价位）
            //   ③ 有文本 / 非错误退出 → 行为不变（completed + 原文 / 占位兜底）
            FinalConclusion conclusion = resolveFinalConclusion(aborted, summarySource, finalState);
            String summary = conclusion.summary();
            if (finalState != null && isFailureExit(finalState.exitReason())) {
                // [fix-toolcall-fault B] 错误退出的收尾可观测点（幽灵槽/上游故障的判读入口）：
                //   有错误文本 ⇒ completed + 错误文本（CC 错误消息恒为最后一条 assistant 消息）
                //   agentToolUtils.ts:296-318 + query.ts:990-992；零产出 ⇒ failed（:297-300 → :671）。
                log.warn("[SubagentExecutor] [fix-toolcall-fault B] 子代理错误退出收尾: "
                        + "agentId={} exitReason={} → status={} hasAssistantText={} errTextLen={}",
                    agentId, finalState.exitReason(), conclusion.status(),
                    lastAssistantTextOrNull(summarySource) != null, summary.length());
            }
            // [IMP-SUB-03] D3 totalToolUseCount 恒 0 修复 · 对齐 CC agentToolUtils.ts:262-274
            //   countToolUses(agentMessages) —— 从消息历史 tool_use 计数填充。原恒 0 的
            //   LoopResult.totalToolUseCount 死字段（queryLoop 硬编码 0，全仓无消费方）已在
            //   IMP-SUB-03 返工时从 LoopResult record 删除，真实计数只走本处 countToolUses。
            //   CC finalizeAgentTool 在 finalize 站点（agentToolUtils.ts:320）计数而非 query 循环，
            //   Java 等价位 = 本 result 构造点。CC agentMessages = query 循环产出消息
            //   （AgentTool.tsx:786 空数组 + :1065 push，不含 initialMessages/fork 前缀）；
            //   Java finalState.rawMessages() 含 initialMsgCount 前缀（父 context 的 tool_use 不应计入
            //   子 agent 自身计数），故从 initialMsgCount 起计数。
            int totalToolUseCount = countToolUses(summarySource, initialMsgCount);
            int totalTurns = result.totalTurns();
            // [S4 P1 差异项 2] usage/totalTokens 从末尾 assistant 消息提取 (对齐 CC agentToolUtils.ts:319/355)
            AgentUsage usage = extractUsageFromMessages(summarySource);
            // [A5-2] 子 Agent 预算求和分派：按 effectiveModel 判 anthropic（deepseek input 已含
            //   cache hit，4 项和双计 over-count）。mapper 不可得 → 回落 anthropic 语义。
            boolean anthropic = (modelMapper != null && providerMapper != null)
                ? ContextUsageCalculator.isAnthropic(modelMapper, providerMapper, effectiveModel)
                : true;
            long totalTokens = extractTotalTokens(summarySource, anthropic);
    
            log.info("[SubagentExecutor] [H7-arch Phase 2] queryLoop 完成: agentId={} turns={} toolUseCount={} msgs={} aborted={} totalTokens={}",
                    agentId, totalTurns, totalToolUseCount,
                    finalState != null ? finalState.rawMessages().size() : initialMsgCount, aborted, totalTokens);

            // [IMP-SUB-25 D-3] handoff 安全分类 · 对齐 CC AgentTool.tsx:1238 / agentToolUtils.ts:608
            //   （completed 终态复核；abort 路径不分类）。
            //   [返工 R6 注释更正] "失败路径 CC 一律不分类" 的断言与 CC 真源不符：sync 错误恢复
            //   已有 assistant 消息时 CC 仍运行 classifyHandoffIfNeeded（AgentTool.tsx:1223-1252，
            //   :1226-1228 无 assistant 消息才重抛、:1235-1252 有则 finalize + 分类 + 前置）。
            //   该 sync 错误恢复分支由下方 catch 路径 applySyncErrorRecoveryClassification 承接；
            //   此处为正常完成终态（sync/async 均分类）分支。
            if (!aborted) {
                // [IMP-SUB-25 返工 R1 门2] 传 effectiveForkMode（子 agent 实际生效 mode，:3588）而非
                //   permissionMode（agent 声明/DEFAULT）：对齐 CC toolPermissionContext.mode（runAgent.ts:415-432
                //   父 auto 不覆盖 + TRANSCRIPT_CLASSIFIER 开启时父 auto 恒保留）——父会话 auto-mode + 子 agent
                //   无声明 mode（内置 general-purpose 常见）→ effectiveForkMode=AUTO → handoff 分类器运行，
                //   与 CC 同场景行为一致（旧实现 permissionMode=DEFAULT → 门 2 跳过 → 分类器永不运行）。
                String handoffWarning = classifyHandoffIfNeeded(
                        summarySource, effectiveForkMode, effectiveType, totalToolUseCount,
                        subagentCtx);
                if (handoffWarning != null) {
                    if (log.isInfoEnabled()) {
                        log.info("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 警告前置到最终消息: agentId={} "
                            + "warnLen={} (CC AgentTool.tsx:1246-1251)", agentId, handoffWarning.length());
                    }
                    // [IMP-SUB-25 返工 R4] 静态 seam（Pattern #14）抽取前置拼接：同包单测验证
                    //   "安全警告必须随危险输出浮出"（规则九 WHY）。
                    summary = prependHandoffWarning(handoffWarning, summary);
                }
            }

            // [Fix-Compact] 每轮导出不可变 modelView 快照（含本轮新增消息及轮内触发的压缩产物），防旧 worker 后续改写
            List<ChatMessageDto> exportedModelView = List.copyOf(
                finalState != null ? finalState.modelView() : state.modelView());
            // [fix-toolcall-fault B] 三态路由：aborted → killed 通道 / failed → FAILED 通道
            //   （SubagentTool 按 status 分派 AsyncAgentFinalizer）/ 其余 → completed。
            return switch (conclusion.status()) {
                case "aborted" -> SubagentResult.aborted(summary, totalToolUseCount, 0L, agentIdHex, totalTokens, usage, exportedModelView);
                case "failed" -> SubagentResult.failed(summary, totalToolUseCount, 0L, agentIdHex, totalTokens, usage, exportedModelView);
                default -> SubagentResult.completed(summary, totalToolUseCount, 0L, agentIdHex, totalTokens, usage, exportedModelView);
            };
        } finally {
            // [S4-1 流式化] finally 解除 appendListener (防泄漏: 本 state 为子 agent 隔离实例,
            //   不解除则异常/早退路径残留回调引用; 对齐 CC runAgent.ts:816-859 finally 清理).
            state.clearAppendListener();
            // [G2] 同点解除压缩落盘监听（AgentState.clearCompactPersistListener javadoc:
            //   "run 收口必调，防泄漏跨 run 复用陈旧 PersistCtx"）—— 本 state 为子 agent 隔离
            //   实例，但 resume 路径复用同一 state 时不解除会残留指向上一 run 的 sessionDir 闭包。
            state.clearCompactPersistListener();
            // [P1-6-CLEANUP-1] 子 agent 完成/失败路径释放 invokedSkills (对齐 CC 4 调用方)
            cleanSubagentInvokedSkills(state, agentId);
            // [P2-12 · 2026-09-11] 子 agent 结束点回收 skill_listing 槽位（防进程内无界增长）。
            //   子代理每次执行 = 新 agentId（resume 复用 {@code forkParams.agentIdOverride} 场景除外）
            //   → 每个 (会话, 子代理调用) 在 SkillListingSentRegistry 留一份 Set<技能名>。
            //   key 口径与注入侧一致（LlmAgentLoop.agentKey(state) = state.agentId().toString()）；
            //   主线程槽（agentKey=""）不受影响。放 finally 覆盖完成/失败/中断所有出口。
            try {
                com.nexusai.application.agent.skill.SkillListingSentRegistry
                    .removeAgentKey(sessionId, agentId.toString());
            } catch (Exception e) {
                log.warn("[SubagentExecutor] 回收 skill_listing 槽失败 agentId={}: {}", agentId, e.getMessage());
            }
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Query loop helpers
    // ════════════════════════════════════════════════════════════════════════

    // [Phase 2 PR 1 删除] executeToolCallsWithPermissions 已删除, 由 StreamingToolExecutor +
    // ToolPermissionGate 替代 (CC useCanUseTool.tsx:27-191 真实权限门 + query.ts:1062 插入点).
    // 历史: 原 4 层决策 (BYPASS_PERMISSIONS / shouldAvoidPermissionPrompts / ACCEPT_EDITS / DEFAULT)
    // 仅是 10 层 PermissionPipeline 的子集, 缺 ask rule / deny rule / safetyCheck / classifier 等真实规则.

    // [Phase 2 PR 1 删除] canUseTool 4 层决策方法已删除, 由 PermissionPipeline 10 层 +
    // ToolPermissionGate 三态分支 (ALLOW/DENY/ASK) 替代. 对齐 CC hasPermissionsToUseToolInner
    // permissions.ts:1158-1319 真实决策树.

    /**
     * [IMP-SUB-25 返工 R4] handoff 安全警告前置到最终消息 · 对齐 CC AgentTool.tsx:1246-1251
     * （sync {@code agentResult.content} 前置语义：警告块在子 Agent 结论之前）。
     *
     * <p>static seam（Pattern #14）：同包单测直接验证「危险输出时安全警告必须随结论文本浮出」
     * （规则九 WHY）——若业务逻辑变更而测试仍绿，即该行为被破坏。
     *
     * @param warning handoff 分类警告字符串（null → 原样返回 summary）
     * @param summary 子 Agent 最终结论文本
     * @return {@code warning + "\n\n" + summary}；warning 为 null → summary 原样
     */
    static String prependHandoffWarning(String warning, String summary) {
        return warning != null ? warning + "\n\n" + summary : summary;
    }

    // ════════════════════════════════════════════════════════════════════════
    // [fix-toolcall-fault R5 登记 · 可核对载体] 未修项 / 下游影响（本轮不修，供复核与后续立批）
    //
    // 1) id-less 幽灵槽变体（与 name 空对称的洞）：OpenAiToolCallAccumulator.toBlock() 只兜 name 空；
    //    id 空/纯空白仍会被 ToolUseBlock 构造器（ToolUseBlock.java:18-19 id.isBlank()）抛出 ⇒ 同款
    //    「整个回合死」。上游 vLLM 实测形态**只有 name 空**（id 皆有值），且 id 是「结果↔调用」配对
    //    主键（合成 id 会动配对契约）⇒ 未修，待上游实证后再立批。
    //
    // 2) status=="failed" 的下游消费方（本轮全部未改；修通后该状态首次可现于生产）：
    //    ① SubagentTool.executeSync（:3096-3104）：把 result.status() 填入 structuredOutput("status")
    //       ——现在可能是 "failed"。⚠️ 与 CC 的差异一并登记：CC sync 的零产出异常走
    //       **throw syncAgentError**（AgentTool.tsx:1226-1228，无 assistant 消息 → 重抛）⇒ 工具框架
    //       产 is_error tool_result；本仓同场景返回 ToolResult.success + 错误文本 + status="failed"
    //       （父 Agent 收到内容而非工具错误）。另注：CC sync 成功返回 status 恒 'completed'
    //       （AgentTool.tsx:1255 硬编码），本仓 sync 现可能出现 "failed"。
    //    ② ClaudeCodeBackendAdapter:306：只判 "aborted"；status=="failed"（非 abort）会继续走
    //       :328-340 构造 AgentRunResultOk ⇒ workflow 既不死（dead）也不重试（失败按成功交付）。
    //    ③ AutonomousAgentLoop:1274-1276：判据 "aborted".equals(status) && !isAborted()；
    //       failed 不触发该分支（teammate 轮次归类不受影响，但也不区分失败）。
    //    ④ SkillToolImpl:1670-1674（fork skill）：forkData 硬编码 success=true + status="forked"，
    //       result=summaryText；子代理 failed 时父侧仍读作成功 fork（内容=错误文本）。
    //    交叉核对：以上 4 处与审查员独立枚举的 4 处一一对应、无缺漏无多出；全仓 grep SubagentResult
    //    的 status 读点亦仅此 4 处 + 本类 Step 22/bookend + SubagentTool 三态路由（已按本批对齐）。
    //
    // 3) 「错误落成一条 assistant 消息」的结构级全同形（可选后续）：CC 的错误文本经 query.ts:990-992
    //    进入**消息通道**（LLM 可见、进 transcript、usage 归因一致）；本仓现经 lastError/attachment
    //    通道，由收尾判定"翻译"为结论文本（行为等价、结构不同——R2 取舍：本轮采判据精确化路线）。
    //    若后续做 LlmAgentLoop 结构改造（错误 yield 成 messages），上面 ①②③④ 可一并收敛。
    //
    // 4) [本轮新增未决项] queryLoop 内部 catch（异常穿出 queryLoop）在**有部分产出**时的状态 ——
    //    **async 等价位未对齐**（本轮只做了零产出→failed，未按 isAsync 分流）：
    //    ① 现状：该 catch 在「有非空 assistant 文本」时**恒返回 completed**（本文件 :5196-5212 ——
    //       仅 cancelled→aborted / 零产出→failed 两个前置分支，**无 isAsync 分支**），不区分 sync/async。
    //    ② CC sync 同场景 = AgentTool.tsx:1223-1252（syncAgentError 且**有** assistant 消息 → 不重抛，
    //       finalize → status:'completed'，把部分进展交还父 Agent）⇒ **本仓 sync 侧已对齐**。
    //    ③ CC async 同场景 = 异常穿出 → runAsyncAgentLifecycle catch（非 AbortError）→
    //       {@code failAsyncAgent} + 通知 {@code status:'failed'} / {@code error:msg}
    //       （agentToolUtils.ts:670-681）⇒ **本仓 async 报 completed 与 CC 不符（async 等价位未对齐）**
    //       —— 本项登记的核心价值。
    //    ④ F1（错误文本优先）仅作用于 finalState 收尾路径（resolveFinalConclusion），**不覆盖本 catch 路径**
    //       （catch 直接用 lastAssistantTextOrNull + fallbackText，不读 exitReason）。
    //    修法方向（未做，待立批）：按 isAsync 分流 —— async 且非 abort → failed（错误=异常原文）；
    //    sync 保持 completed + 部分文本 + 错误恢复分类（CC :1223-1252 对齐）。
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 从消息历史中提取最终结论。
     * 从后往前找最后一条 assistant 消息的文本。
     */
    private String extractConclusionFromMessages(List<ChatMessageDto> messages) {
        String text = lastAssistantTextOrNull(messages);
        return text != null ? text : SUBAGENT_NO_FINAL_ANSWER_PLACEHOLDER;
    }

    /** [fix-toolcall-fault B] 子代理无任何非空 assistant 文本时的占位结论（最后兜底）。 */
    static final String SUBAGENT_NO_FINAL_ANSWER_PLACEHOLDER = "Subagent completed without final answer.";

    /**
     * [fix-toolcall-fault B · F4] failed 终态的**独立**结论文案 —— 不得复用 completed 的占位
     * （否则 FAILED 通知渲染成 {@code failed: Subagent completed without final answer.}：自相矛盾，
     * 且正是用户反感的占位语）。
     */
    static final String SUBAGENT_NO_OUTPUT_FAILURE_TEXT = "Subagent produced no output.";

    /**
     * [fix-toolcall-fault B] 收尾三态判定结果 · {@code status ∈ {"completed","aborted","failed"}}
     * （CC AgentTool.tsx:1253-1260 agentResult.status）。
     */
    record FinalConclusion(String summary, String status) { }

    /**
     * [fix-toolcall-fault B] 逆序取最后一条非空 assistant 文本；无 → null（与
     * {@link #extractConclusionFromMessages} 同口径，唯一区别是 null vs 占位，供收尾判定区分
     * "真有产出" 与 "无产出"）。对齐 CC {@code getLastAssistantMessage} + 逆序回退
     * (agentToolUtils.ts:297-315)。
     */
    static String lastAssistantTextOrNull(List<ChatMessageDto> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto msg = messages.get(i);
            if (msg != null && msg.role() == Role.assistant
                    && msg.content() != null && !msg.content().isBlank()) {
                return msg.content();
            }
        }
        return null;
    }

    /**
     * [fix-toolcall-fault B] 退出原因是否属「错误退出」· 对齐 CC query.ts:955-996 的 model_error 家族
     * （catch → {@code yield createAssistantAPIErrorMessage({content: errorMessage})} +
     * {@code return {reason:'model_error'}}）。
     *
     * <p><b>语义（R2 精确化）</b>：错误退出**不是**"落 failed"的同义词 —— CC 里模型/流错误被
     * yield 成一条 assistant 错误消息，子代理生命周期照常收下 ⇒ **completed + 交付错误文本**；
     * failed 只留给「连一条 assistant 消息都没有」的 throw 家族（{@code agentToolUtils.ts:297-300}
     * throw → catch {@code :671 failAsyncAgent}）。故本判据只用于「无 assistant 文本时的兜底归类」。
     *
     * <p>排除：NORMAL（正常收尾）/ ABORTED 与 INTERRUPTED（用户中断，走 killed 三态 —— 见
     * {@link #isAbortExit}，对齐 CC AbortError → killAsyncAgent agentToolUtils.ts:640-668）/
     * MAX_TURNS（步数上限，CC 亦按正常收尾处理）/ STOP_HOOK_PREVENTED 与 HOOK_STOPPED（hook 优雅终止）/
     * MAX_OUTPUT_TOKENS（死枚举，已不生产）。
     *
     * <p>穷尽 switch（无 default）：新增 ExitReason 时编译期强制表态。
     */
    static boolean isFailureExit(AgentState.ExitReason reason) {
        if (reason == null) {
            return false;
        }
        return switch (reason) {
            case STREAM_ERROR, MODEL_ERROR, STREAM_TIMEOUT, NO_ASSISTANT_TEXT,
                 PROMPT_TOO_LONG, IMAGE_ERROR, BLOCKING_LIMIT,
                 STRUCTURED_OUTPUT_RETRIES_EXCEEDED, STOP_HOOK_BLOCKING_LIMIT_EXCEEDED -> true;
            case NORMAL, ABORTED, INTERRUPTED, MAX_TURNS, MAX_OUTPUT_TOKENS,
                 STOP_HOOK_PREVENTED, HOOK_STOPPED -> false;
        };
    }

    /**
     * [fix-toolcall-fault B · R2.3] 退出原因是否属「abort 家族」（→ killed/aborted 通道）。
     *
     * <p>判读依据：CC 里只有**用户/上层 abort**（{@code AbortError}）走 killed
     * （{@code agentToolUtils.ts:640-668} catch {@code error instanceof AbortError} → killAsyncAgent）。
     * Java 侧等价位 = {@link AgentState.ExitReason#INTERRUPTED}（LlmAgentLoop:7314-7318 等待流完成时
     * 被中断 → {@code setError("interrupted")} + 该退出码）。{@code ABORTED} 由调用方经
     * {@code result.aborted()/state.cancelled()} 传入，不在此重复判定。
     */
    static boolean isAbortExit(AgentState.ExitReason reason) {
        return reason == AgentState.ExitReason.INTERRUPTED;
    }

    /**
     * [fix-toolcall-fault B] 错误文本落点解析（结论 = 错误文本的来源）· 对齐 CC
     * {@code createAssistantAPIErrorMessage({content: errorMessage})}（query.ts:990-992）：
     * CC 把模型/流错误原文作为 assistant 消息可见交付；Java 侧对应落点两处 ——
     *
     * <ol>
     *   <li>{@code state.lastError()}（LlmAgentLoop:7239 流错误 / :9121-9126 重试耗尽 /
     *       :7304 超时 等全部错误退出点均 setError）—— 主来源；</li>
     *   <li>兜底：{@code assistant_api_error} attachment 的 content（LlmAgentLoop:8133-8136
     *       yield 的错误载文；lastError 缺失/被清时仍有原文）。</li>
     * </ol>
     *
     * @return 错误文本；两处均无 → null（调用方回落占位）
     */
    static String failureExitErrorText(AgentState finalState) {
        if (finalState == null) {
            return null;
        }
        String lastError = finalState.lastError();
        if (lastError != null && !lastError.isBlank()) {
            return lastError;
        }
        List<com.nexusai.application.agent.attachment.AttachmentMessageDto> attachments = finalState.attachments();
        if (attachments != null) {
            for (int i = attachments.size() - 1; i >= 0; i--) {
                var att = attachments.get(i);
                if (att != null && "assistant_api_error".equals(att.type())
                        && att.content() != null && !att.content().isBlank()) {
                    return att.content();
                }
            }
        }
        return null;
    }

    /**
     * [fix-toolcall-fault B] 收尾结论 + 状态判定（单一判定点 · 静态缝 Pattern #14）· 返工 R2 精确化 + F1 优先级对齐。
     *
     * <p><b>CC 真源结构（决定判据与优先级）</b>：
     * <ul>
     *   <li><b>取文本的顺序</b>：{@code finalizeAgentTool}（agentToolUtils.ts:296-318）先取**最后一条**
     *       assistant 消息的 text，仅当其为空才逆序回退到更早的含文本 assistant 消息。</li>
     *   <li><b>模型/流错误（yield 家族）→ completed + 错误文本</b>：CC 把错误 yield 成一条 assistant
     *       消息（query.ts:990-992 {@code createAssistantAPIErrorMessage} + :996 model_error）——该消息
     *       **总是最后一条且必有 text** ⇒ 按上面的顺序，CC **永远交付错误文本**（更早的部分产出不进
     *       content）。</li>
     *   <li><b>failed 只留给真·零产出</b>：{@code finalizeAgentTool} 连一条 assistant 消息都没有时
     *       {@code throw new Error('No assistant messages found')}（:297-300）→ async 生命周期 catch →
     *       {@code failAsyncAgent} + 通知 {@code status:'failed'}（:670-681）。</li>
     *   <li><b>AbortError → killed</b>（:640-668），即 Java 的 abort/INTERRUPTED 家族。</li>
     * </ul>
     *
     * <p>判定顺序（1:1 映射上述结构 · F1 后「错误文本优先」）：
     * <ol>
     *   <li><b>abort 家族</b>（调用方 aborted 或 exitReason=INTERRUPTED）→ status=aborted，结论取文本
     *       （CC extractPartialResult :658），无则占位；</li>
     *   <li>yield 家族（{@link #isFailureExit}）∧ <b>有错误文本</b> → status=completed +
     *       <b>结论=错误文本（优先于任何更早 assistant 文本）</b> —— CC 里该错误就是最后一条 assistant
     *       消息（:296-318 + query.ts:990-992），故错误文本胜出；</li>
     *   <li>有非空 assistant 文本 → status=completed + 原文（非 yield 家族，或 yield 家族但无错误文本）；</li>
     *   <li>yield 家族 ∧ 无文本 ∧ <b>无错误文本（真零产出）</b> → status=<b>failed</b> +
     *       {@link #SUBAGENT_NO_OUTPUT_FAILURE_TEXT}（CC throw 家族等价位 · F4 独立文案）；</li>
     *   <li>其余（非错误退出且无文本）→ status=completed + {@link #SUBAGENT_NO_FINAL_ANSWER_PLACEHOLDER}。</li>
     * </ol>
     */
    /**
     * queryLoop 异常穿出后的终态判定 · 对齐 CC 的 sync/async 分叉。
     *
     * <ul>
     *   <li>cancelled → {@code aborted}（CC AbortError → killAsyncAgent / sync aborted）</li>
     *   <li>零 assistant 文本 → {@code failed}（CC throw syncAgentError → 工具错误；async 同理）</li>
     *   <li>有部分产出 + async → {@code failed}（CC async catch → failAsyncAgent，agentToolUtils.ts:670-681）</li>
     *   <li>有部分产出 + sync → {@code completed}（CC AgentTool.tsx:1223-1252 保留部分进展）</li>
     * </ul>
     */
    static SubagentResult classifyThrownAfterPartial(String fallbackText, String errText,
            int toolUseCount, String agentIdHex, long tokens, AgentUsage usage,
            boolean cancelled, boolean zeroOutput, boolean isAsync) {
        return classifyThrownAfterPartial(fallbackText, errText, toolUseCount, agentIdHex,
            tokens, usage, cancelled, zeroOutput, isAsync, List.of());
    }

    static SubagentResult classifyThrownAfterPartial(String fallbackText, String errText,
            int toolUseCount, String agentIdHex, long tokens, AgentUsage usage,
            boolean cancelled, boolean zeroOutput, boolean isAsync,
            List<ChatMessageDto> finalMessages) {
        if (cancelled) {
            return SubagentResult.aborted(fallbackText, toolUseCount, 0L, agentIdHex, tokens, usage, finalMessages);
        }
        if (zeroOutput || isAsync) {
            return SubagentResult.failed(errText, toolUseCount, 0L, agentIdHex, tokens, usage, finalMessages);
        }
        return SubagentResult.completed(fallbackText, toolUseCount, 0L, agentIdHex, tokens, usage, finalMessages);
    }

    static FinalConclusion resolveFinalConclusion(boolean aborted,
                                                  List<ChatMessageDto> summarySource,
                                                  AgentState finalState) {
        String text = lastAssistantTextOrNull(summarySource);
        boolean abortLike = aborted
            || (finalState != null && isAbortExit(finalState.exitReason()));
        if (abortLike) {
            return new FinalConclusion(
                text != null ? text : SUBAGENT_NO_FINAL_ANSWER_PLACEHOLDER, "aborted");
        }
        boolean failureExit = finalState != null && isFailureExit(finalState.exitReason());
        String errorText = failureExit ? failureExitErrorText(finalState) : null;
        if (errorText != null) {
            // [F1] yield 家族：CC 的 API 错误消息恒为最后一条 assistant 消息且必有 text
            //   ⇒ 交付内容 = 错误文本，**优先于任何更早 assistant 文本**（对齐 agentToolUtils.ts:296-318）。
            return new FinalConclusion(errorText, "completed");
        }
        if (text != null) {
            return new FinalConclusion(text, "completed");
        }
        if (failureExit) {
            // 真零产出（连错误文本都没有）→ CC finalizeAgentTool throw 家族等价位
            return new FinalConclusion(SUBAGENT_NO_OUTPUT_FAILURE_TEXT, "failed");
        }
        return new FinalConclusion(SUBAGENT_NO_FINAL_ANSWER_PLACEHOLDER, "completed");
    }

    /**
     * [IMP-SUB-25 D-3] handoff 安全分类 · 对齐 CC {@code classifyHandoffIfNeeded}
     * (Open-ClaudeCode/src/tools/AgentTool/agentToolUtils.ts:389-481)。
     *
     * <p>子 Agent 结束、交还控制权给父 Agent 前，用 auto-mode 分类器复核子 Agent 的
     * 工作终态（transcript + 复核提示词）。阻断时返回安全警告字符串，由调用方前置到
     * 最终消息（CC 三调用点：agentToolUtils.ts:608 / AgentTool.tsx:963 / :1238）。
     *
     * <p>门控（逐条对齐 CC）：
     * <ol>
     *   <li>{@code feature('TRANSCRIPT_CLASSIFIER')}（:404）→ Java {@link #transcriptClassifierEnabled}</li>
     *   <li>{@code toolPermissionContext.mode !== 'auto'}（:405）→ Java {@link PermissionMode#AUTO}</li>
     *   <li>{@code buildTranscriptForClassifier(agentMessages, tools)} 为空（:407-408）→ 跳过</li>
     *   <li>分类器不可用（null / !isAvailable）→ 跳过（对齐 PermissionPipeline:394 分类器不可用跳过约定）</li>
     * </ol>
     *
     * <p>决策（:426-459）→ {@code unavailable | blocked | allowed}，数据流日志输出（CC
     * {@code tengu_auto_mode_decision}）；命中 shouldBlock 时返回 CC 原文警告（:461-477）。
     *
     * <p><b>[返工 R3 接口缺口已收口]</b> CC handoff action 是 user 文本块（yoloClassifier.ts:418-421
     * {@code "User: {text}\n"}），本方法经 {@link YoloClassifier#classifyTextAction} 建模该
     * user-text action（YoloClassifierImpl 以 {@code "User: " + userText + "\n"} 作 actionCompact，
     * 非空 → 走真实 2-stage LLM 分类，不再短路 ALLOW）。{@code subagentType} 仅作决策日志
     * agentType 字段消费，不再投影作 toolName。
     *
     * @param agentMessages    子 Agent 终态消息（finalState.rawMessages()）
     * @param effectiveMode    子 Agent 实际生效权限模式（CC toolPermissionContext.mode 语义，
     *                         调用点传 {@code effectiveForkMode} 而非 agent 声明 mode）
     * @param subagentType     子 Agent 类型（CC subagentType，:440 agentType，仅决策日志用）
     * @param totalToolUseCount 子 Agent 总工具调用数（CC totalToolUseCount，:442 toolUseCount）
     * @param ctx              子 Agent ToolUseContext（供分类器 abort 判定，CC abortSignal）
     * @return 安全警告字符串；无需警告返回 null
     */
    // [IMP-SUB-25 返工 R4] private → 包可见（Pattern #14 测试 seam）：同包单测直接调用聚焦验证
    //   安全警告必须随危险输出浮出（规则九 WHY）；不改行为。
    String classifyHandoffIfNeeded(
            List<ChatMessageDto> agentMessages,
            PermissionMode effectiveMode,
            String subagentType,
            int totalToolUseCount,
            ToolUseContext ctx) {
        // 门 1: feature('TRANSCRIPT_CLASSIFIER') (agentToolUtils.ts:404)
        if (!transcriptClassifierEnabled) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类跳过：TRANSCRIPT_CLASSIFIER 关闭");
            }
            return null;
        }
        // 门 2: toolPermissionContext.mode === 'auto' (agentToolUtils.ts:405)
        // [返工 R1] 判定用子 agent 实际生效 mode（effectiveMode = effectiveForkMode），
        //   对齐 CC toolPermissionContext.mode（父 auto 不覆盖，runAgent.ts:424-431）。
        if (effectiveMode != PermissionMode.AUTO) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类跳过：effectiveMode={} != auto",
                    effectiveMode);
            }
            return null;
        }
        // 门 3: buildTranscriptForClassifier 为空 → 跳过 (agentToolUtils.ts:407-408)
        String agentTranscript = buildTranscriptForClassifier(agentMessages);
        if (agentTranscript == null || agentTranscript.isEmpty()) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类跳过：classifier transcript 为空");
            }
            return null;
        }
        // 门 4: 分类器不可用 → 跳过 (对齐 PermissionPipeline:394 分类器不可用跳过约定)
        if (yoloClassifier == null || !yoloClassifier.isAvailable()) {
            if (log.isWarnEnabled()) {
                log.warn("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类器不可用 → 跳过 handoff 复核 "
                    + "(subagentType={})", subagentType);
            }
            return null;
        }
        // 复核提示词 · CC agentToolUtils.ts:416-418（user text action）·
        // [返工 R3] 经 classifyTextAction 建模 user-text action（CC yoloClassifier.ts:418-421
        //   "User: {text}\n"），actionCompact 非空 → 真实走 2-stage LLM 分类（不再因投影
        //   subagentType 失配短路 ALLOW）。
        YoloClassifierResult classifierResult;
        try {
            classifierResult = yoloClassifier.classifyTextAction(
                HANDOFF_REVIEW_PROMPT, agentMessages, ctx).get();
        } catch (Exception e) {
            // CC classifyYoloAction 全路径不抛（错误收敛为 unavailable 结果）；Java 兜底跳过。
            if (log.isWarnEnabled()) {
                log.warn("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类调用失败 → 跳过 (subagentType={}): {}",
                    subagentType, e.toString());
            }
            return null;
        }
        // 决策 · CC agentToolUtils.ts:426-430 handoffDecision
        // [S06] YoloClassifierResult 对齐 CC 布尔 shouldBlock（⊕-02）—— 不再经 PermissionBehavior 三态
        boolean unavailable = Boolean.TRUE.equals(classifierResult.unavailable());
        boolean shouldBlock = classifierResult.shouldBlock();
        String handoffDecision = unavailable ? "unavailable" : shouldBlock ? "blocked" : "allowed";
        // 数据流日志 · CC :431-459 logEvent('tengu_auto_mode_decision', {...}) 的 Java 消费面
        if (log.isInfoEnabled()) {
            log.info("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类决策: decision={} unavailable={} "
                    + "subagentType={} toolUseCount={} agentMsgId={} classifierModel={} "
                    + "stage={} stage1RequestId={} stage2RequestId={} stage1MsgId={} stage2MsgId={} "
                    + "(CC tengu_auto_mode_decision agentToolUtils.ts:431)",
                handoffDecision, unavailable, subagentType, totalToolUseCount,
                getLastAssistantMessageId(agentMessages),
                classifierResult.model(), classifierResult.stage(),
                classifierResult.stage1RequestId(), classifierResult.stage2RequestId(),
                classifierResult.stage1MsgId(), classifierResult.stage2MsgId());
        }
        if (shouldBlock) {
            if (unavailable) {
                // CC :461-470 — 分类器不可用但命中 shouldBlock → 放行但附验证提示
                if (log.isWarnEnabled()) {
                    log.warn("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类器不可用，放行子 Agent 输出并附验证警告");
                }
                return HANDOFF_UNAVAILABLE_NOTE;
            }
            // CC :472-476 — 分类器标记子 Agent 输出 → SECURITY WARNING（reason 透传）
            if (log.isWarnEnabled()) {
                log.warn("[SubagentExecutor] [IMP-SUB-25 D-3] handoff 分类器标记子 Agent 输出: {}",
                    classifierResult.reason());
            }
            return "SECURITY WARNING: This sub-agent performed actions that may violate security policy. Reason: "
                + classifierResult.reason()
                + ". Review the sub-agent's actions carefully before acting on its output.";
        }
        return null;
    }

    /**
     * [IMP-SUB-25 返工 R6] sync 错误恢复 handoff 分类 · 对齐 CC AgentTool.tsx:1223-1252
     * 错误恢复语义（{@code syncAgentError && hasAssistantMessages} → 仍运行
     * {@code classifyHandoffIfNeeded} 并前置警告）。
     *
     * <p>门（CC :1225-1229）：子 Agent 消息含 assistant 消息（部分输出）才复核——有部分输出
     * 才可能含危险动作；无输出（CC :1226-1228 重抛、Java 错误恢复返回 completed）无产物可复核
     * → 不分类。镜像 CC 语义后调用 {@link #classifyHandoffIfNeeded}，命中警告则前置到结论文本
     * （CC :1246-1251 content 前置语义）。
     *
     * <p>包可见 seam（Pattern #14，同包单测经 mock YoloClassifier 验证 sync 错误恢复两分支
     * 有/无 assistant 消息）；本方法需经 {@link #classifyHandoffIfNeeded} 读
     * {@code yoloClassifier}/{@code transcriptClassifierEnabled} 字段，故为实例方法而非 static。
     *
     * @param messages       异常时已累积的子 Agent 消息（state.rawMessages()，含 initialMsgCount 前缀）
     * @param effectiveMode  子 Agent 生效权限模式（effectiveForkMode：成功派生则真实解析值，
     *                       :3593 之前异常时为 permissionMode 兜底）
     * @param subagentType   子 Agent 类型（CC subagentType，决策日志 agentType 用）
     * @param totalToolUseCount 子 Agent 工具调用计数（异常路径经 countToolUses 重数）
     * @param ctx            子 Agent ToolUseContext（分类器 abort 判定，CC abortSignal）
     * @param fallbackText   异常路径结论文本（extractConclusionFromMessages 结果）
     * @return 命中警告时前置后的结论文本；无警告 / 无 assistant 消息 → 原样返回 fallbackText
     */
    String applySyncErrorRecoveryClassification(
            List<ChatMessageDto> messages,
            PermissionMode effectiveMode,
            String subagentType,
            int totalToolUseCount,
            ToolUseContext ctx,
            String fallbackText) {
        // CC AgentTool.tsx:1225-1229 hasAssistantMessages 门 —— 无 assistant 消息（无部分输出）→
        //   CC 重抛错误（:1228）；Java 错误恢复（返回 completed）无产物可复核 → 不分类。
        boolean hasAssistantMessages = messages.stream().anyMatch(m -> m.role() == Role.assistant);
        if (!hasAssistantMessages) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-SUB-25 R6] sync 错误恢复无 assistant 消息 → "
                        + "不分类（CC AgentTool.tsx:1226-1228 无部分输出不复核）");
            }
            return fallbackText;
        }
        String handoffWarning = classifyHandoffIfNeeded(
                messages, effectiveMode, subagentType, totalToolUseCount, ctx);
        if (handoffWarning != null) {
            if (log.isInfoEnabled()) {
                log.info("[SubagentExecutor] [IMP-SUB-25 R6] sync 错误恢复 handoff 警告前置到 "
                        + "结论文本: warnLen={} (CC AgentTool.tsx:1246-1251)", handoffWarning.length());
            }
            return prependHandoffWarning(handoffWarning, fallbackText);
        }
        return fallbackText;
    }

    /**
     * [IMP-SUB-25 D-3] 构建分类器转录 · 对齐 CC {@code buildTranscriptForClassifier}
     * (yoloClassifier.ts:434-442)：逐消息 {@code toCompact} 拼接。
     *
     * @param messages 子 Agent 终态消息
     * @return 拼接后的紧凑转录；空 → ""（调用方跳过）
     */
    private String buildTranscriptForClassifier(List<ChatMessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        YoloPromptBuilder promptBuilder = new YoloPromptBuilder();
        Map<String, Tool> projectionLookup = buildClassifierProjectionLookup(
            subagentToolRegistry != null ? subagentToolRegistry.all() : List.of());
        StringBuilder sb = new StringBuilder();
        for (YoloPromptBuilder.CompactMessage entry : promptBuilder.buildTranscriptEntries(messages, projectionLookup)) {
            if (entry != null && entry.content() != null) {
                sb.append(entry.content());
            }
        }
        return sb.toString();
    }

    /**
     * [IMP-SUB-25 D-3] 构建分类器投影 lookup · 对齐 CC {@code buildToolLookup}
     * (yoloClassifier.ts:364-374)：name + 每个 alias → Tool。
     *
     * @param tools 子 Agent 工具集
     * @return name/alias → Tool 查表（不可变视图，可为空）
     */
    private static Map<String, Tool> buildClassifierProjectionLookup(List<Tool> tools) {
        if (tools == null || tools.isEmpty()) {
            return Map.of();
        }
        Map<String, Tool> lookup = new HashMap<>();
        for (Tool tool : tools) {
            lookup.put(tool.name(), tool);
            for (String alias : tool.aliases()) {
                if (alias != null && !alias.isBlank()) {
                    lookup.put(alias, tool);
                }
            }
        }
        return lookup;
    }

    /**
     * [IMP-SUB-25 D-3] 取末尾 assistant 消息 ID · 对齐 CC {@code getLastAssistantMessage}
     * (agentToolUtils.ts:447 {@code getLastAssistantMessage(agentMessages)?.message.id})。
     *
     * @param messages 子 Agent 终态消息
     * @return 末尾 assistant 消息的 id；无 → null
     */
    private static String getLastAssistantMessageId(List<ChatMessageDto> messages) {
        if (messages != null) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                ChatMessageDto msg = messages.get(i);
                if (msg.role() == Role.assistant) {
                    return msg.id();
                }
            }
        }
        return null;
    }

    /**
     * 从消息历史提取 usage · 对齐 CC {@code lastAssistantMessage.message.usage} 直接透传
     * (agentToolUtils.ts:355) — 取 <b>末尾 assistant 消息</b> 的 usage (无 text 要求, 对齐
     * finalizeAgentTool {@code getLastAssistantMessage}).
     *
     * <p>[DEC-04 数据源闭环] 优先读 {@code ChatMessageDto.usage()} (provider 解析的完整 AgentUsage,
     * LlmAgentLoop withUsage 填充) — 与 CC message.usage 同构. 回退链 (消息未携带 usage 对象时):
     * ① DB 持久化/旧构造消息仅 inputTokens/outputTokens → fromInputOutput 投影; ② 无 assistant →
     * AgentUsage.EMPTY 零初始化哨兵 (对齐 CC emptyUsage.ts:8). 不再有"assistant 有 tokens 但读成
     * null"的半对齐 (DEC-04 症状: 恒 0/EMPTY).
     *
     * @param messages 子 Agent 完整消息历史 (finalState.rawMessages())
     * @return usage record (末尾 assistant 消息的完整 usage; 无 assistant → EMPTY)
     */
    static AgentUsage extractUsageFromMessages(List<ChatMessageDto> messages) {
        if (messages != null) {
            for (int i = messages.size() - 1; i >= 0; i--) {
                ChatMessageDto msg = messages.get(i);
                if (msg.role() == Role.assistant) {
                    AgentUsage usage = msg.usage();
                    if (usage != null) {
                        return usage;
                    }
                    // 旧/DB 消息仅 2 字段 → 投影回退
                    return AgentUsage.fromInputOutput(msg.inputTokens(), msg.outputTokens());
                }
            }
        }
        return AgentUsage.EMPTY;
    }

    /**
     * 计算总 token 数 · 对齐 CC {@code getTokenCountFromUsage} (tokens.ts:46-53):
     * {@code input + (cache_creation ?? 0) + (cache_read ?? 0) + output} · finalizeAgentTool
     * (agentToolUtils.ts:319) 同公式.
     *
     * <p><b>A5-2</b>: 1 参 = anthropic 语义（4 项和，CC 原生）——保持既有测试/seam 兼容；
     * 子 Agent 预算分派请用 {@link #extractTotalTokens(List, boolean)} 传 isAnthropic
     * （由调用点按 effectiveModel 判，deepseek input 已含 cache hit → 4 项和双计 over-count）。
     *
     * @param messages 子 Agent 完整消息历史
     * @return 末尾 assistant 消息的 4 token 字段之和 (无 assistant → 0)
     */
    static long extractTotalTokens(List<ChatMessageDto> messages) {
        return extractTotalTokens(messages, true);
    }

    /**
     * 计算总 token 数 · 协议分派重载（A5-2 · deepseek 双计修复）。
     *
     * @param messages  子 Agent 完整消息历史
     * @param anthropic 协议判定：true=4 项和；false=仅 input+output（子 Agent 预算口径）
     * @return 末尾 assistant 消息的 token 之和 (无 assistant → 0)
     */
    static long extractTotalTokens(List<ChatMessageDto> messages, boolean anthropic) {
        AgentUsage usage = extractUsageFromMessages(messages);
        return usage.totalTokens(anthropic);
    }

    /**
     * 统计消息历史中 assistant 消息的 tool_use 块总数 · 对齐 CC
     * {@code countToolUses} (Open-ClaudeCode/src/tools/AgentTool/agentToolUtils.ts:262-274)。
     *
     * <p>CC 逐条遍历消息：assistant 消息 content 中 type==='tool_use' 的块计数。Java 端
     * ChatMessageDto assistant 消息的 tool_use 块等价表示 = {@code toolCalls} 字段
     * （LlmAgentLoop append assistant 时写入，见 LlmAgentLoop.java:3871；SubagentExecutor
     * progressTracker 累积同口径 :3442）。CC 调用点 finalizeAgentTool 传 {@code agentMessages}
     * （仅 query 循环产出消息，不含 initialMessages/fork 前缀），故本方法带
     * {@code startInclusive} 起始下标（initialMsgCount），跳过初始/fork 前缀消息 —— 父
     * context 的 tool_use 不应计入子 agent 自身工具调用计数。
     *
     * @param messages       子 Agent 消息历史（finalState.rawMessages()）
     * @param startInclusive 起始下标（initialMsgCount = 初始/fork 前缀消息数，0 = 全量计数）
     * @return tool_use 块总数
     */
    static int countToolUses(List<ChatMessageDto> messages, int startInclusive) {
        int count = 0;
        if (messages != null) {
            for (int i = startInclusive; i < messages.size(); i++) {
                ChatMessageDto m = messages.get(i);
                if (m.role() == Role.assistant && m.toolCalls() != null) {
                    count += m.toolCalls().size();
                }
            }
        }
        return count;
    }

    /**
     * 取 initialMessages 末尾消息的 uuid · 对齐 CC {@code runAgent.ts:745}
     * {@code lastRecordedUuid = initialMessages.at(-1)?.uuid ?? null}.
     *
     * <p>WHY static seam (Pattern #14): 验证 lastRecordedUuid parent chain 可复现 (非 random).
     * 空列表 → null (对齐 CC {@code ?? null}).
     *
     * @param initialMessages Step 10-14 装配的初始消息 Map 列表
     * @return 末尾消息 "uuid" 键值; null/空列表 → null
     */
    static String lastInitialMessageUuid(List<Map<String, Object>> initialMessages) {
        if (initialMessages == null || initialMessages.isEmpty()) {
            return null;
        }
        Object uuid = initialMessages.get(initialMessages.size() - 1).get("uuid");
        return uuid != null ? String.valueOf(uuid) : null;
    }

    /**
     * 给 initialMessages 每条 Map 补 "uuid" 键 · 对齐 CC Message.uuid 语义.
     *
     * <p>CC 每条 message 自带 uuid (runAgent.ts:745 {@code initialMessages.at(-1)?.uuid}); Java 端
     * initialMessages 是 {@code List<Map<String,Object>>} 无 uuid 键 (S4-5 决策 a: 给 map 加键,
     * 非类型化为 Message — 最小改动, 不触 $4.4 偏移 1 大重构). 幂等: 已有 uuid 键不覆盖.
     *
     * @param initialMessages Step 10-14 装配的初始消息 Map 列表 (就地修改)
     */
    static void assignInitialMessageUuids(List<Map<String, Object>> initialMessages) {
        if (initialMessages == null) {
            return;
        }
        for (Map<String, Object> m : initialMessages) {
            if (m != null && m.get("uuid") == null) {
                m.put("uuid", UUID.randomUUID().toString());
            }
        }
    }

    /**
     * ChatMessageDto → SubagentMessage · 对齐 CC runAgent.ts:792-805 recordable 消息 yield.
     *
     * <p>assistant → AssistantMessage (含 usage, CC agentToolUtils.ts:355); user/tool →
     * UserMessage; 其它 → SystemMessage. ProgressMessage 不落 AgentState (progress 是独立
     * 进度通道, 非消息历史) — 由 {@link #toProgressMessage} 经 {@code QueryParams.withOnToolProgress}
     * 单独产出 (R32-03, 见 runSubagentQueryLoop 接线); stream_event 由 CC 丢弃 (非 yield 类型),
     * 无对应 Java 子类型.
     *
     * @param msg 子 Agent 消息
     * @return 对应 SubagentMessage 子类型
     */
    static SubagentMessage toSubagentMessage(ChatMessageDto msg) {
        // [P1-18] 无 agentId 上下文 (测试/独立调用) → 委托 2 参版, agentId=null (SkillProgressData.agentId 兜底)
        return toSubagentMessage(msg, null);
    }

    /**
     * [P1-18] ChatMessageDto → SubagentMessage · 追加 agentId + toolContent 判定.
     *
     * <p><b>toolContent 判定 (对齐 CC SkillTool.ts:246-248)</b>: CC 检查消息 content 含
     * tool_use/tool_result 块. Java ChatMessageDto 中 assistant 消息的 tool_use 落在
     * {@code toolCalls()} (List&lt;ToolCallDto&gt;), role=tool 的 tool_result 落在 {@code toolCallId()};
     * 任一非空 → toolContent=true (等价 CC "content 含 tool 块"). 该标志供
     * {@link SkillToolImpl#buildForkProgressSink} 精确过滤 skill_progress 上报.
     *
     * <p><b>agentId 载体 (对齐 CC SkillTool.ts:256)</b>: fork agentId 由本类内部创建
     * (createSubagentContext), 消息发射点 (runSubagentQueryLoop) 已持有 → 注入每条
     * assistant/user 消息, 供 SkillToolImpl 回填 SkillProgressData.agentId (不再硬编码 null).
     *
     * @param msg     源消息
     * @param agentId 产出该消息的 fork 子 agent id (非 fork / 测试路径传 null)
     * @return SubagentMessage (assistant/user 消息携带 toolContent + agentId)
     */
    static SubagentMessage toSubagentMessage(ChatMessageDto msg, String agentId) {
        if (msg.role() == Role.assistant) {
            boolean toolContent = msg.toolCalls() != null && !msg.toolCalls().isEmpty();
            // [DEC-04] 优先透传完整 usage (msg.usage()), 旧 2 字段消息投影回退 (fromInputOutput)
            AgentUsage usage = msg.usage() != null
                ? msg.usage()
                : AgentUsage.fromInputOutput(msg.inputTokens(), msg.outputTokens());
            return new SubagentMessage.AssistantMessage(
                msg.content() != null ? msg.content() : "",
                usage,
                toolContent, agentId,
                msg.toolCalls() != null ? msg.toolCalls() : List.of());
        }
        if (msg.role() == Role.user || msg.role() == Role.tool) {
            boolean toolContent = msg.role() == Role.tool && msg.toolCallId() != null;
            return new SubagentMessage.UserMessage(
                msg.content() != null ? msg.content() : "",
                toolContent, agentId);
        }
        return new SubagentMessage.SystemMessage(
            msg.content() != null ? msg.content() : "", null);
    }

    /**
     * Tool.ToolProgress → SubagentMessage.ProgressMessage · 对齐 CC
     * {@code createProgressMessage} (utils/messages.ts:603-618) + {@code runAgent.ts:792-805}
     * yield progress 的 Java 生产接线点（R32-03 闭环）。
     *
     * <p>CC 真源（已 grep 自验）: 工具执行时 {@code tool.call(..., progress => onToolProgress({
     * toolUseID: progress.toolUseID, data: progress.data }))} (toolExecution.ts:1216-1219) →
     * {@code createProgressMessage} 组装 {@code {type:'progress', data, toolUseID, parentToolUseID}}
     * (messages.ts:603-618) → query.ts:1380-1387 {@code yield update.message} → runAgent.ts:792-805
     * {@code isRecordableMessage('progress')} → recordSidechainTranscript（progress 不更新
     * lastRecordedUuid, runAgent.ts:801-802）→ yield 给上层。Java 端 {@code ProgressMessage}
     * 仅 description 一字段，description = 进度数据的可读渲染（String.valueOf(data)，忠实 CC
     * data 原样载荷，不猜测结构化字段）。
     *
     * <p>调用方: {@code runSubagentQueryLoop} 经 {@code QueryParams.withOnToolProgress} 接线——
     * 子 agent 工具（McpServerTool:538 / SkillToolImpl fork:1535）报告进度时构造 ProgressMessage
     * 发射 messageSink（CC AgentTool.tsx:1084-1092 对 bash/powershell progress 转父 onProgress，
     * 其它 progress 记录于 agentMessages；Java 端统一经 ProgressMessage 载体给 sink 消费端裁量）。
     *
     * @param progress 工具进度事件（CC toolExecution.ts:1216 progress 回调入参）
     * @return ProgressMessage（description = 进度数据可读形式；data null → 空串）
     */
    static SubagentMessage toProgressMessage(Tool.ToolProgress progress) {
        return new SubagentMessage.ProgressMessage(
            progress != null && progress.data() != null ? String.valueOf(progress.data()) : "");
    }

    /**
     * [G2] 武装「压缩产物落子代理自己 transcript」监听器到 {@code state} · <b>接线点唯一入口</b>。
     *
     * <p><b>WHY 抽成独立方法（R4 补闭 · 本仓第 7 次「seam 有守护 ≠ 接线被守护」的处置）</b>：
     * 原实现把 {@code state.setCompactPersistListener(...)} 内联在私有方法
     * {@code runSubagentQueryLoop} 的 19 步重依赖之后 ⇒ 单测到不了（本仓既有记载：
     * {@code SubagentExecutorInvokedSkillCleanupTest:22}「runSubagentQueryLoop 依赖 LLM 循环等
     * 重依赖无法在单测跑全流程」；同型先例 {@code SubagentIdentityProducerTest} 类 javadoc）。
     * 抽出后「武装动作」可被同包测试直接驱动（行为级）。<b>⚠️ 守护粒度（如实声明）</b>：
     * 本方法 + 其单测守护的是「**武装动作**」（调用后 {@code state.isCompactPersistArmed()} 为真、
     * 且经真实派发面 {@code AgentState.persistCompactedMessages} 收到 postCompact 时产物真的落进
     * 子代理自己的转录）；**不**守护「{@code runSubagentQueryLoop} 是否调用了本方法」——
     * 后者由源级守卫 {@code SubagentCompactTranscriptPersistG2Test} 承担（该 repo 对
     * {@code SubagentExecutor} 接线层的既有标准即源级守卫，见 {@code SubagentIdentityProducerTest}）。
     *
     * @param state             子代理的 AgentState（武装目标）
     * @param sessionDir        transcript 根目录
     * @param sessionId         会话 id
     * @param agentId           子 agent id（a+16hex）
     * @param recordedIds       已落转录 id 集（就地写入）
     * @param currentParentUuid 当前链尾（就地更新）
     */
    /**
     * 构建只读活动摘要 · 供 observer 消费（CC digest 的最小版本）。
     *
     * <p>只取子代理自身消息（跳过 initialMsgCount 前缀）的 assistant 文本，尾部附最终结论；
     * 上限 10 段，避免观察者被整段 transcript 淹没（CC 也有 16KB/64KB 的 delivery cap）。
     */
    static String buildObserverDigest(List<com.nexusai.model.session.dto.ChatMessageDto> messages,
                                      int from, String summary) {
        StringBuilder sb = new StringBuilder();
        int taken = 0;
        if (messages != null) {
            for (int i = Math.max(0, from); i < messages.size() && taken < 10; i++) {
                com.nexusai.model.session.dto.ChatMessageDto m = messages.get(i);
                if (m == null || m.role() != com.nexusai.model.session.dto.Role.assistant) continue;
                String text = m.content();
                if (text == null || text.isBlank()) continue;
                sb.append("- assistant: ").append(clip(text, 400)).append('\n');
                taken++;
            }
        }
        if (summary != null && !summary.isBlank()) {
            sb.append("- final: ").append(clip(summary, 1200)).append('\n');
        }
        return sb.toString();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    static void armCompactTranscriptPersist(AgentState state, Path sessionDir, String sessionId,
                                            String agentId, Set<String> recordedIds,
                                            java.util.concurrent.atomic.AtomicReference<String> currentParentUuid) {
        state.setCompactPersistListener(compactTranscriptPersistListener(
            sessionDir, sessionId, agentId, recordedIds, currentParentUuid));
    }

    /**
     * [G2] 压缩产物落进**子代理自己的** transcript 的监听器 · 对齐 CC runAgent.ts:792-805
     * （压缩产物当普通消息 yield 出 query()，子代理侧 isRecordableMessage:238-246 收纳
     * {@code 'system'+subtype==='compact_boundary'}，:798-800 逐条 recordSidechainTranscript）。
     *
     * <p><b>⛔ 与「复用主代理 compactPersistListener / 写父会话 DB 表」的区别（本批最危险的错路）</b>：
     * 那些路会**静默截断父会话真实历史** —— 父会话加载时按「最后一个 boundary」剪枝
     * （{@code ChatService:1291-1293} + {@code BoundaryReader.findLastCompactBoundaryIndex}），
     * 子代理的 boundary 一旦进父会话表即成为「最后一条」⇒ 父会话下次从子代理那个书签往后读，
     * 前面整段被跳过。本监听器<b>只</b>写子代理自己的 jsonl（经 {@link #recordMessageTranscript}），
     * 与父会话 DB 零接触（CC 取 leaf 时亦显式排除 sidechain，sessionStorage.ts:3900）。
     *
     * <p><b>去重</b>：{@code recordedIds} = 已落转录的 id 集（appendListener 逐条登记 + 初始批预置）。
     * 只写「转录尚未有的」消息，对齐 CC "Record only the new message with correct parent"。
     *
     * <p><b>boundary 的 {@code parentUuid = null}</b> 是「压缩后成为新链」的关键
     * （CC sessionStorage.ts:1391-1407 注释逐字 "correct: truncates --continue chain at compact
     * boundary"）；写完后 {@code currentParentUuid} 置为 boundary 的 id，后续消息挂到它上面。
     *
     * <p><b>为什么抽成独立静态方法</b>：原实现是内联在私有方法 {@code runSubagentQueryLoop} 里的
     * lambda，测试无法驱动 ⇒ 「监听器是否真的落盘 / 是否真的置链头」只能靠全量 run 观测
     * （= 本仓已复现 6 次的「seam 层有守护 ≠ 接线被守护」缺口）。抽取为同包可见的静态 seam 后，
     * 行为逐位不变，但可被测试直接 apply() 驱动。
     *
     * @param sessionDir        transcript 根目录
     * @param sessionId         会话 id
     * @param agentId           子 agent id（a+16hex）
     * @param recordedIds       已落转录 id 集（就地写入；并发集，跨线程 append 安全）
     * @param currentParentUuid 当前链尾（就地更新）
     * @return {@code UnaryOperator} 语义的监听器：返回**入参列表**（无 DB 归一化 ⇒ 内存用压缩后视图替换）
     */
    static java.util.function.UnaryOperator<List<ChatMessageDto>> compactTranscriptPersistListener(
            Path sessionDir, String sessionId, String agentId,
            Set<String> recordedIds,
            java.util.concurrent.atomic.AtomicReference<String> currentParentUuid) {
        return postCompact -> {
            if (postCompact == null) {
                return null;
            }
            for (ChatMessageDto m : postCompact) {
                if (m == null || m.id() == null) {
                    continue;
                }
                // 转录已有（appendListener 已写 / 初始批已写）→ 跳过，只写「尚未有的」。
                if (!recordedIds.add(m.id())) {
                    continue;
                }
                boolean isBoundary =
                    com.nexusai.application.agent.compact.CompactBoundaryMessage
                        .SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype());
                // boundary 显式 parentUuid=null = 新链头；其余消息挂当前链尾。
                String parentForMsg = isBoundary ? null : currentParentUuid.get();
                recordMessageTranscript(sessionDir, sessionId, agentId, m, parentForMsg);
                // 本条写完后成为链尾（CC runAgent.ts:801-802 lastRecordedUuid = message.uuid）。
                currentParentUuid.set(m.id());
            }
            return postCompact;
        };
    }

    /**
     * 记录单条消息 transcript（per-message 实时录制）· 对齐 CC runAgent.ts per-message
     * transcript 录制模式 (runAgent.ts:792-805 逐消息 recordSidechainTranscript)。
     *
     * <p>[S4-1 差异项 4 收尾] parentUuid 显式注入 · CC original: {@code recordSidechainTranscript(
     * [message], agentId, lastRecordedUuid)} (runAgent.ts:794-800, sessionStorage.ts:1451-1462
     * {@code startingParentUuid}) — Java 端单条录制时 AgentTranscript.enrichTranscriptMessage 的
     * prevUuid=null 无法自链, 必须由调用方携带 lastRecordedUuid 作为本条消息的 parentUuid,
     * 否则 transcript parent chain 断裂 (resume 时消息链重建错乱)。
     *
     * <p>[G2] 改为 {@code static} + package-private：本方法只用静态依赖（{@code chatMessageToMap}
     * + {@code AgentTranscript.recordSidechainTranscript} + 静态 log），无实例状态；提升后
     * {@link #compactTranscriptPersistListener} 才能做成可被同包测试直接驱动的静态 seam
     * （对齐本类既有「package-private 供同包测试验证」约定，如 {@code injectContentReplacementState}）。
     *
     * @param sessionDir  transcript 根目录
     * @param sessionId   会话 id
     * @param agentId     子 agent id
     * @param msg         待录制的消息 (id 经 chatMessageToMap 写入 map 的 "uuid" 键)
     * @param parentUuid  lastRecordedUuid (上一已录制消息的 uuid; null = **显式链首**)
     */
    static void recordMessageTranscript(Path sessionDir, String sessionId, String agentId,
                                        ChatMessageDto msg, String parentUuid) {
        List<Map<String, Object>> msgs = new ArrayList<>();
        Map<String, Object> map = chatMessageToMap(msg);
        // [G2] parentUuid **无条件**落键（含 null）：null 必须作为「链首」被显式写出，
        //   否则 AgentTranscript.enrichTranscriptMessage 会把 prevUuid 回填进来，boundary 就无法
        //   成为新链头（CC sessionStorage.ts:1391-1407 "truncates --continue chain at compact
        //   boundary" 依赖的正是显式 parentUuid=null）。单条写入路径 startingParentUuid 恒 null
        //   ⇒ 本改动对既有 appendListener 路径逐位等价（原先「不落键」解析结果同样是 null）。
        map.put("parentUuid", parentUuid);
        msgs.add(map);
        try {
            AgentTranscript.recordSidechainTranscript(sessionDir, sessionId, agentId, msgs);
        } catch (Exception e) {
            log.warn("[SubagentExecutor] recordMessageTranscript 失败: {}", e.getMessage());
        }
    }

    /**
     * 记录单条 tool result transcript（per-message 录制）
     *
     * <p>[transcript-timestamp] 时间戳取**本方法执行时刻**（工具结果产生/落盘时刻），与其它行同格式
     * （{@code OffsetDateTime.toString()}）。WHY：本方法直接构造 raw map，不经
     * {@code chatMessageToMap} 的 createdAt 通道；此前不写 timestamp ⇒ tool 行成为无时序叶子。
     */
    private void recordToolResultTranscript(Path sessionDir, String sessionId, String agentId,
                                            ToolResult tr, String toolUseId, boolean isError) {
        Map<String, Object> trMap = new LinkedHashMap<>();
        trMap.put("role", "tool");
        trMap.put("toolCallId", toolUseId);
        trMap.put("content", tr.data() instanceof String s ? s : String.valueOf(tr.data()));
        trMap.put("isError", isError);
        trMap.put("timestamp", OffsetDateTime.now().toString());
        try {
            AgentTranscript.recordSidechainTranscript(sessionDir, sessionId, agentId, List.of(trMap));
        } catch (Exception e) {
            log.warn("[SubagentExecutor] recordToolResultTranscript 失败: {}", e.getMessage());
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Finally cleanup helpers（对齐 CC runAgent.ts:816-859）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * [IMP-SP2-08] 清理 agent tracking · 对齐 CC runAgent.ts:824-826
     * {@code if (feature('PROMPT_CACHE_BREAK_DETECTION')) cleanupAgentTracking(agentId)}
     * + promptCacheBreakDetection.ts:700-702 {@code previousStateBySource.delete(agentId)}。
     *
     * <p><b>feature 门控在调用点</b>（对齐 CC runAgent.ts:824）：{@code featureFlags != null &&
     * promptCacheBreakDetection()} 开启时才经 gatedBy 实例删除 PREVIOUS 对应 key；默认关
     * （OPD-SP-14，未注入/flag 关）→ no-op，零行为变化。cleanup 本身无 enabled 检查
     * （与 CC promptCacheBreakDetection.ts:700-702 一致 —— delete 不经 feature 检查）。
     *
     * <p>finally 调用点：{@link #executeStreaming} Step 21（:1490-1493 一带），正常/abort/error
     * 三路均执行（CC runAgent.ts:816 finally 块）。
     *
     * <p>package-private：同包测试直测接线（对齐 {@link #cleanupSessionHooks(String, UUID)} 可测约定）。
     *
     * @param agentId 子 agent UUID 字符串（null → no-op，独立操作不抛异常）
     */
    void cleanupAgentTracking(String agentId) {
        if (featureFlags != null && featureFlags.promptCacheBreakDetection()) {
            com.nexusai.application.agent.lsp.PromptCacheBreakDetection.gatedBy(featureFlags)
                .cleanupAgentTracking(agentId);
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] cleanupAgentTracking: 已清理 agent={} 的 cache-break tracking（CC runAgent.ts:824-826）", agentId);
            }
        } else if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] cleanupAgentTracking: noop（PROMPT_CACHE_BREAK_DETECTION 未启用）agent={}", agentId);
        }
    }
    /**
     * [P2-3 废弃] 注销 Perfetto agent · 对齐 CC runAgent.ts:840 unregisterPerfettoAgent.
     *
     * <p>Perfetto tracing 未集成, 保留方法签名 + @Deprecated 注释, finally 调用点已删除.
     * Phase 3 集成 Perfetto tracing 后真正接入并复活调用。
     */
    @Deprecated
    private void unregisterPerfettoAgent(String agentId) {
        // Perfetto tracing not integrated; noop.
        // CC: unregisterPerfettoAgent(agentId)
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] unregisterPerfettoAgent: noop agent={}", agentId);
        }
    }

    /**
     * 清理 agent 的 todos · 对齐 CC runAgent.ts:843-849 rootSetAppState todos cleanup
     *
     * <p>[S05] 存储介质迁移（OD-TDV1-1）：todo 桶存于会话级 appState（子 Agent 经继承父 TUC 的
     * setAppState 通道写入，createSubagentContext parent+overrides 路径），清理改经
     * {@link #parentToolUseContext} 的 setAppState 通道移除该 agentId 桶。
     * CC: rootSetAppState(prev => { const { [agentId]: _, ...todos } = prev.todos; return { ...prev, todos } })
     *
     * <p>无父会话 ToolUseContext（standalone 模式）时 noop（无会话 appState 可清，
     * 与迁移前 todoWriteTool 未注入 noop 行为等价）。
     */
    private void cleanupAgentTodos(String agentId) {
        if (parentToolUseContext == null) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] cleanupAgentTodos: 无父会话 ToolUseContext（standalone），noop agent={}", agentId);
            }
            return;
        }
        try {
            cleanupAgentTodosFromAppState(parentToolUseContext, agentId);
            log.info("[SubagentExecutor] cleanupAgentTodos: agent {} 的 todo 桶已从会话 appState 清理", agentId);
        } catch (Exception e) {
            log.warn("[SubagentExecutor] cleanupAgentTodos 失败 (agent={}): {}", agentId, e.getMessage());
        }
    }

    /**
     * [S05] 从父会话 appState 移除 agent 的 todo 桶 · 对齐 CC runAgent.ts:843-849。
     *
     * <p>static seam（Pattern #14 RED-GREEN 双证先例，参照 executeSubagentStartHooks :1578 抽法）：
     * 供单测直接验证清理语义（桶移除/其他桶保留/无桶 no-op），不经 22 步 execute。
     *
     * <p>CC 语义：{@code rootSetAppState(prev => { const { [agentId]: _, ...todos } = prev.todos;
     * return { ...prev, todos } })} —— 键不存在时结果与 prev 同值（no-op 等价）。
     *
     * @param parentTuc 父会话 ToolUseContext（其 setAppState 通道接线到会话 appStateRef，
     *                  LlmAgentLoop.java:3542 区域）
     * @param agentId   子 Agent ID 字符串（桶键）
     */
    static void cleanupAgentTodosFromAppState(ToolUseContext parentTuc, String agentId) {
        if (parentTuc == null || agentId == null) {
            return;
        }
        parentTuc.setAppState().accept(prev -> {
            Object todosObj = prev.get("todos");
            if (!(todosObj instanceof Map<?, ?> todosMap)) {
                return prev; // 无 todos 桶 → no-op
            }
            if (!todosMap.containsKey(agentId)) {
                return prev; // 桶不存在 → no-op（对齐 CC 解构后同值）
            }
            Map<String, Object> next = new java.util.HashMap<>(prev);
            Map<String, Object> nextTodos = new java.util.HashMap<>();
            todosMap.forEach((k, v) -> {
                if (!agentId.equals(k)) {
                    nextTodos.put(String.valueOf(k), v);
                }
            });
            next.put("todos", nextTodos);
            return next;
        });
    }

    /**
     * 杀死 agent 的后台 shell 任务 · 对齐 CC runAgent.ts:851 killShellTasksForAgent
     *
     * <p>Phase 3: 真实化 — 委托 {@link BackgroundTaskRunner#killShellTasksForAgent}.
     * CC: killShellTasksForAgent(agentId, toolUseContext.getAppState, rootSetAppState)
     *
     * <p>未注入 BackgroundTaskRunner 时 noop (向后兼容测试环境).
     */
    private void killShellTasksForAgent(String agentId) {
        if (backgroundTaskRunner == null) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] killShellTasksForAgent: runner 未注入, noop agent={}", agentId);
            }
            return;
        }
        try {
            // [agentid-cc-align] 双方都是 CC 单一 String 形态，无需再转 UUID。
            int killed = backgroundTaskRunner.killShellTasksForAgent(agentId);
            log.info("[SubagentExecutor] killShellTasksForAgent: agent {} 终止 {} 个后台 shell 任务",
                agentId, killed);
        } catch (Exception e) {
            log.warn("[SubagentExecutor] killShellTasksForAgent 失败 (agent={}): {}", agentId, e.getMessage());
        }
    }

    /**
     * 杀死 agent 的 monitor_mcp 后台任务 · 对齐 CC runAgent.ts:852-861
     * killMonitorMcpTasksForAgent（feature('MONITOR_TOOL') → MonitorMcpTask module；
     * runAgent 无条件 killShellTasksForAgent + MONITOR_TOOL 门控 killMonitorMcpTasksForAgent）。
     *
     * <p>OPD-TS-25：委托 {@link BackgroundTaskRunner#killMonitorMcpTasksForAgent}。
     * CC: killMonitorMcpTasksForAgent(agentId, toolUseContext.getAppState, rootSetAppState)
     *
     * <p>未注入 BackgroundTaskRunner 时 noop (向后兼容测试环境).
     */
    private void killMonitorMcpTasksForAgent(String agentId) {
        if (backgroundTaskRunner == null) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] killMonitorMcpTasksForAgent: runner 未注入, noop agent={}", agentId);
            }
            return;
        }
        try {
            int killed = backgroundTaskRunner.killMonitorMcpTasksForAgent(agentId);
            log.info("[SubagentExecutor] killMonitorMcpTasksForAgent: agent {} 终止 {} 个 monitor 任务",
                agentId, killed);
        } catch (Exception e) {
            log.warn("[SubagentExecutor] killMonitorMcpTasksForAgent 失败 (agent={}): {}", agentId, e.getMessage());
        }
    }

    /** 安全解析 UUID (CC agentId 已是 UUID, 但 call site 用 String 传, 兼容非法输入). */
    private UUID safeParseUuid(String agentId) {
        if (agentId == null) return null;
        try {
            return UUID.fromString(agentId);
        } catch (IllegalArgumentException e) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] safeParseUuid: agentId={} 不是合法 UUID, 返回 null", agentId);
            }
            return null;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // userContext / systemContext 解析（对齐 CC runAgent.ts:380-410）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 解析 userContext · 对齐 CC resolvedUserContext
     *
     * <p>读取项目根目录的 CLAUDE.md 内容。
     *
     * <p>[IMP-D F4/M-12] 根 = 会话 projectRoot（修 M-12：原 {@code Paths.get("")} = JVM user.dir，
     * 会话绑 P≠user.dir 时子代理收不到 P/CLAUDE.md）。spawn 入口（IMP-D Step 20）/ 工具线程
     * （IMP-C 传播）注入后，本线程读 holder 即会话值。
     *
     * <p>[TL-W3 Phase A] 无会话上下文（teammate 裸线程 SpawnInProcess / HOOK_EXECUTOR 上由
     * 无回放线程调度者）原回落 CLAUDE_PROJECT_DIR env ?? config home ⇒ 加载**配置主目录的
     * CLAUDE.md** 注入子代理 userContext（读错项目上下文，且静默）。改 orNull：无会话上下文
     * → 返回空串（不注入 userContext），绝不拿 config home 冒充项目根。
     */
    private String resolveUserContext(String sessionProjectRoot) {
        try {
            if (sessionProjectRoot == null || sessionProjectRoot.isBlank()) {
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] resolveUserContext 无会话 projectRoot（无会话上下文线程）"
                        + " → 不注入 userContext（不回落 config home）");
                }
                return "";
            }
            Path projectRoot = Path.of(sessionProjectRoot);
            Path claudeMd = projectRoot.resolve("CLAUDE.md");
            if (Files.isRegularFile(claudeMd)) {
                String content = Files.readString(claudeMd);
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] 已加载 userContext 自 {} ({} 字符)",
                            claudeMd, content.length());
                }
                return content;
            }
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] 无法加载 userContext: {}", e.getMessage());
            }
        }
        return "";
    }

    /**
     * 解析 Agent 的 userContext，并遵守 omitClaudeMd 契约。
     *
     * <p>WHY: master 的 {@code SubagentExecutorOmitContextTest} 通过该 helper 验证契约；
     * rebase 后保留单一生产调用点，避免测试契约与 Step 8 内联逻辑再次漂移。
     */
    String userContextFor(AgentDefinition agentDefinition) {
        return userContextFor(agentDefinition, null);
    }

    /**
     * [批 4b-1] 显式会话项目根版本 · 见 {@link #userContextFor(AgentDefinition)}。
     *
     * <p>WHY 需要显式根：userContext = 会话项目根的 {@code CLAUDE.md}。该根原先经
     * {@code AutoMemPaths.currentSessionProjectRootOrNull()}（ThreadLocal）隐式读取，载体已删
     * ⇒ 会话线程必须显式传入；缺失 ⇒ 返回空串（不注入，⛔ 绝不回落 config home 冒充项目根）。
     *
     * @param sessionProjectRoot 会话绑定项目根（{@code ToolUseContext.effectiveCwd()} 等）；null → 不注入
     */
    String userContextFor(AgentDefinition agentDefinition, String sessionProjectRoot) {
        boolean omitClaudeMd = agentDefinition != null
                && agentDefinition.omitClaudeMd().orElse(false);
        return omitClaudeMd ? "" : resolveUserContext(sessionProjectRoot);
    }

    // ── systemContext 解析（DEL-SP-16 + IMP-G4 F5）──
    // 旧双 overload 解析（## Environment 块：Working Directory/OS/Java + git HEAD 原始 ref 读取）
    // 已整段删除 —— CC 子代理 systemContext 来自 memoized getSystemContext()
    // （context.ts:116-150，经 runAgent.ts:381-395），非自建 env 块，语义完全漂移。
    // [IMP-G4 F5] Step 8 调用点改接 SystemPromptContextProvider.getSystemContext()：
    //   注入 provider 用其 getSystemContext()（gitStatus/cacheBreaker），未注入时惰性构造
    //   会话级 provider（gitStatus 通道），保证子 agent systemContext 非空（CC runAgent.ts:380-383）。

    /**
     * [IMP-G4 F5] 解析子 agent systemContext 文本 · 对齐 CC runAgent.ts:380-383
     * {@code systemContext = getSystemContext()}（memoized）+ 渲染为 system 消息 content。
     *
     * <p>渲染格式对齐 {@link com.nexusai.application.agent.prompt.SystemPromptContextProvider#appendSystemContext}
     * （:304-322）：{@code "key: value"} 行，多键换行拼接，空串过滤。未注入 provider 时惰性构造
     * <b>按会话缓存</b>的实例（见 {@link #systemPromptContextProviderBySession}）。
     *
     * <p><b>[P10b 2026-09-15 · 旧注释纠错]</b>原文称「CC 会话级 memoize 因 Java 无会话字段化承载
     * 而近似到 executor 实例边界」——<b>两处都不对</b>：① CC 的 {@code getIsGit} 是
     * {@code memoize(async () => …)}（{@code claude-code-best/src/utils/git.ts:218}，<b>零参 ⇒ 进程级
     * 无键</b>），并非 per-session memoize；CC 之所以无问题，只因它是<b>单会话进程</b>（进程级 ≡ 会话级）。
     * ② 本仓 executor 是 Spring 单例，「实例边界」= 进程边界 ⇒ 近似落回 CC 的进程级粒度，
     * 在多会话 Web 服务下等效于<b>跨会话串值</b>（已由 P10b 守护测试实测红灯证实）。
     *
     * <p><b>[r10b · D3/D4 2026-09-15] 会话态显式传参</b>：兜底 provider 的 git 锚点与
     * CLAUDE.md 扫描根改为按<b>本子代理会话</b>解析（原写死无会话 ⇒ 锚进程 {@code user.dir}）。
     * ⚠️ 原 javadoc 称「有会话的子代理上下文由上游注入 engine/provider，不经本兜底」——
     * <b>该说法与代码不符</b>：全仓唯一 {@code setSystemPromptContextProvider} 调用点在测试
     * （{@code SubagentG4MetricsTest}），两个构造器均不注入该字段 ⇒ 本兜底是<b>生产路径</b>。
     *
     * @param sessionId 子代理会话 ID（[r10b · D3/D4] 兜底 provider 的 git 锚点按本会话解析；
     *                  null = 确无会话 ⇒ 走无会话命名出口）
     * @return systemContext 文本；无 gitStatus/cacheBreaker → 空串（CC 空 systemContext 等价，
     *         Step 10 非 fork path 仅当非空才注入 system 消息）
     */
    String resolveSystemContextText(String sessionId) {
        try {
            com.nexusai.application.agent.prompt.SystemPromptContextProvider provider =
                systemPromptContextProvider(sessionId);
            if (provider == null) {
                return "";
            }
            Map<String, String> ctx = provider.getSystemContext();
            if (ctx == null || ctx.isEmpty()) {
                return "";
            }
            StringBuilder joined = new StringBuilder();
            int idx = 0;
            for (Map.Entry<String, String> e : ctx.entrySet()) {
                if (idx++ > 0) {
                    joined.append('\n');
                }
                joined.append(e.getKey()).append(": ").append(e.getValue());
            }
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-G4 F5] systemContext 渲染: keys={} 长度={} "
                    + "(CC runAgent.ts:380-383 getSystemContext)",
                    ctx.keySet(), joined.length());
            }
            return joined.toString();
        } catch (Exception e) {
            // fail-loud: 不静默吞异常 — systemContext 解析失败登记日志并回退空串（CC 无异常路径，
            // Java provider 可能因 git 命令环境异常抛错，回退不阻断子 agent 启动）
            log.warn("[SubagentExecutor] [IMP-G4 F5] systemContext 解析异常, 回退空串: {}", e.toString());
            return "";
        }
    }

    /**
     * [IMP-G4 F5] 会话级 SystemPromptContextProvider 惰性构造 · 未注入时新建（<b>按 sessionId 键</b>
     * 缓存，见 {@link #systemPromptContextProviderBySession}）。
     *
     * <p>构造参数对齐 LlmAgentLoop:2641-2644（sessionStartDate + UserContextProvider(claudemdEngine)
     * + GitStatusProvider）：getSystemContext() 仅消费 GitStatusProvider（gitStatus/cacheBreaker），
     * UserContextProvider(claudemdEngine=null) 为占位（回退单文件子集），sessionStartDate 用
     * 当前日期（getSystemContext 不消费 sessionStartDate）。
     *
     * @param sessionId 子代理会话 ID（[r10b · D3/D4] 会话态显式传参：git 锚点与 CLAUDE.md
     *                  扫描根均按本会话解析；null/空白 = 确无会话 ⇒ 归一为
     *                  {@link com.nexusai.common.SessionKeys#NO_SESSION} 作缓存键，
     *                  其解析出口与 null 同为「无会话命名出口」）
     * @return 注入的 provider，或本会话惰性构造的 provider（构造抛错时由调用方
     *         {@link #resolveSystemContextText(String)} 捕获并回退空串）
     */
    private com.nexusai.application.agent.prompt.SystemPromptContextProvider systemPromptContextProvider(
            String sessionId) {
        // 注入方优先：注入路径本身不含会话键，其会话隔离由装配方负责（见字段 javadoc）。
        com.nexusai.application.agent.prompt.SystemPromptContextProvider injected =
            systemPromptContextProvider;
        if (injected != null) {
            return injected;
        }
        // 未注入 ⇒ 按本会话惰性构造并**按会话缓存**。
        // ⭐ [P10b] 键必须是 sessionId（⛔ 不是实例边界）：executor 是 Spring 单例，
        //   实例级缓存 = 进程级缓存 ⇒ 多会话下第 2 个会话复用第 1 个会话的 git 锚。
        //   null/空白 → NO_SESSION 哨兵（LinkedHashMap 不允许 null 键；且 CwdResolution 对
        //   两者解析出口相同，归一后缓存身份与构造输入一致、不依赖到达顺序）。
        String key = (sessionId == null || sessionId.isBlank())
            ? com.nexusai.common.SessionKeys.NO_SESSION : sessionId;
        // accessOrder=true 的 LinkedHashMap 非线程安全 ⇒ 读写同锁（冷路径：每会话至多一次构造）
        synchronized (systemPromptContextProviderBySession) {
            com.nexusai.application.agent.prompt.SystemPromptContextProvider cached =
                systemPromptContextProviderBySession.get(key);
            if (cached != null) {
                return cached;
            }
            com.nexusai.application.agent.prompt.SystemPromptContextProvider built =
                new com.nexusai.application.agent.prompt.SystemPromptContextProvider(
                    java.time.LocalDate.now().toString(),
                    // [批 3c] 此处引擎恒 null（回退单文件子集）。
                    // [r10b · D4] 会话态显式传参：原写死 null（= 显式无会话 ⇒ 引擎扫描根回落进程
                    //   user.dir），但本兜底是**生产路径**（全仓唯一 setSystemPromptContextProvider
                    //   调用点在测试 SubagentG4MetricsTest），会话标识在 Step 8 调用点已就绪 ⇒ 改传
                    //   本子代理会话，使 CLAUDE.md 扫描根锚会话项目根。
                    new com.nexusai.application.agent.prompt.UserContextProvider(
                        (com.nexusai.application.agent.context.ClaudemdEngine) null, key),
                    // [r10b · D3] 同 D1/D2：git 锚点必须按会话 cwd（CC getIsGit = findGitRoot(getCwd())），
                    //   ⛔ 无参构造锚进程 user.dir（后端启动目录）。
                    new com.nexusai.application.agent.prompt.GitStatusProvider(
                        java.nio.file.Path.of(com.nexusai.application.agent.agent.CwdResolution
                            .getCwd(key))));
            systemPromptContextProviderBySession.put(key, built);
            if (log.isDebugEnabled()) {
                log.debug("[SubagentExecutor] [IMP-G4 F5] 惰性构造 SystemPromptContextProvider "
                    + "(未注入, 按会话缓存 · sessionId={})", key);
            }
            return built;
        }
    }

    /**
     * [IMP-G4 组11-1] Subagent hard_metrics 事件发射 · 对齐 CC {@code logEvent}
     * （AgentTool.tsx/agentToolUtils.ts）。未注入 analyticsTracker → no-op（不破坏既有调用）。
     *
     * <p>[IMP-T REWORK] 由 {@code track(EventName, Map)} 迁移为 {@code logEvent(CC事件名, Map)}
     * —— 原 track 忽略 metadata，hard_metrics 值域全部丢失；现按 CC 事件名发射并把 String 值经
     * {@link com.nexusai.application.agent.api.AnalyticsTracker#verified(String)} 包装
     * （CC AnalyticsMetadata_I_VERIFIED_THIS_IS_NOT_CODE_OR_FILEPATHS 标记等价；本批次各事件
     * String 值均为非 code/filepath 的枚举串：agent_type/model/reason/scope/last_request_id/source）。
     *
     * @param eventName 事件枚举（tengu_agent_* 映射见 {@link com.nexusai.application.agent.api.AnalyticsTracker.EventName}）
     * @param properties 事件属性 map（CC snake_case 键，经 CC logEvent properties 参数）
     */
    void emitAgentMetrics(com.nexusai.application.agent.api.AnalyticsTracker.EventName eventName,
                          Map<String, Object> properties) {
        if (analyticsTracker == null) {
            return;
        }
        String ccEventName = switch (eventName) {
            case AGENT_TOOL_SELECTED -> "tengu_agent_tool_selected";     // AgentTool.tsx:419-428
            case AGENT_TOOL_COMPLETED -> "tengu_agent_tool_completed";   // agentToolUtils.ts:322-346
            case AGENT_TOOL_TERMINATED -> "tengu_agent_tool_terminated"; // AgentTool.tsx:997/1132/1209
            // [IMP-F2-3] AGENT_MEMORY_LOADED 已改走真实 Telemetry 通道（emitAgentMemoryLoaded，
            //   SubagentExecutor.buildAgentSystemPrompt），不再经 AnalyticsTracker stub（DC-V5-09 删除）。
            case CACHE_EVICTION_HINT -> "tengu_cache_eviction_hint";     // agentToolUtils.ts:349-357
            default -> null;
        };
        if (ccEventName == null) {
            log.warn("[SubagentExecutor] emitAgentMetrics 未知事件枚举={}（跳过：无 CC 事件名映射）",
                eventName);
            return;
        }
        Map<String, Object> verifiedProps = new LinkedHashMap<>(properties.size());
        for (Map.Entry<String, Object> e : properties.entrySet()) {
            Object v = e.getValue();
            verifiedProps.put(e.getKey(),
                v instanceof String s
                    ? com.nexusai.application.agent.api.AnalyticsTracker.verified(s)
                    : v);
        }
        analyticsTracker.logEvent(ccEventName, verifiedProps);
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] [IMP-G4] 发射 hard_metrics: event={} ccEvent={} props={}",
                eventName, ccEventName, properties);
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Message conversion utilities
    // ════════════════════════════════════════════════════════════════════════

    // ────────────────────────────────────────────────────────────────────────────
    // Fork 消息转换 (buildForkedMessages 产物 → initialMessages Map 格式)
    // 对齐 CC AgentTool.tsx:512 fork path: promptMessages = buildForkedMessages(...)
    // ────────────────────────────────────────────────────────────────────────────

    /**
     * 把 {@link ForkSubagentMessages#buildForkedMessages} 的返回消息列表转换为
     * {@code initialMessages} 的 Map 格式 (role + content)。
     *
     * <p><b>WHY 不复用 {@link #convertToChatMessageDto}</b>: 现有转换只提取 content 数组的
     * text 块, fork assistant 消息的 tool_use blocks 会被丢弃 — 破坏 CC "保留全部 content
     * blocks" 契约 (forkSubagent.ts:113-120 克隆保留 thinking/text/tool_use)。
     * 本转换保留 blocks 数组原样 (tool_use / tool_result / text 结构), 与 CC
     * {@code createUserMessage({content: [...]})} 序列化形态一致。
     *
     * @param forkMessages buildForkedMessages 返回值 — 2 条 [cloned assistant, user]
     *                     或边界 1 条 [user] (无 tool_use 时, CC forkSubagent.ts:127-139)
     * @return 与 initialMessages 同构的 List&lt;Map&gt; (role=assistant|user, content=blocks 数组)
     */
    private List<Map<String, Object>> forkMessagesToInitialMessages(
            List<ForkSubagentMessages.Message> forkMessages) {
        List<Map<String, Object>> result = new ArrayList<>(forkMessages.size());
        for (ForkSubagentMessages.Message message : forkMessages) {
            if (message instanceof ForkSubagentMessages.AssistantMessage assistant) {
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("role", "assistant");
                List<Map<String, Object>> blocks = forkContentBlocksToMaps(assistant.content());
                msg.put("content", blocks);
                result.add(msg);
                if (log.isDebugEnabled()) {
                    long toolUseCount = blocks.stream()
                        .filter(b -> "tool_use".equals(b.get("type")))
                        .count();
                    log.debug("[SubagentExecutor] fork path: assistant 消息转换保留全部 {} blocks, "
                            + "tool_use={} (对齐 CC '保留全部 content blocks' 契约)",
                        blocks.size(), toolUseCount);
                }
            } else if (message instanceof ForkSubagentMessages.UserMessage user) {
                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("role", "user");
                List<Map<String, Object>> blocks = forkContentBlocksToMaps(user.content());
                msg.put("content", blocks);
                result.add(msg);
                if (log.isDebugEnabled()) {
                    long toolResultCount = blocks.stream()
                        .filter(b -> "tool_result".equals(b.get("type")))
                        .count();
                    long placeholderConsistent = blocks.stream()
                        .filter(b -> "tool_result".equals(b.get("type")))
                        .filter(b -> {
                            Object content = b.get("content");
                            if (!(content instanceof List<?> inner)) return false;
                            return inner.stream().anyMatch(item ->
                                item instanceof Map<?, ?> block
                                    && "text".equals(block.get("type"))
                                    && ForkSubagentMessages.FORK_PLACEHOLDER_RESULT.equals(block.get("text")));
                        })
                        .count();
                    // directive 文本 = user 消息最后一个 text block (buildChildMessage 产物,
                    //   尾部 = FORK_DIRECTIVE_PREFIX + directive, CC forkSubagent.ts:158-166/197)
                    String directiveTail = blocks.stream()
                        .filter(b -> "text".equals(b.get("type")))
                        .reduce((first, second) -> second)
                        .map(b -> String.valueOf(b.get("text")))
                        .orElse("");
                    if (directiveTail.length() > 100) {
                        directiveTail = directiveTail.substring(directiveTail.length() - 100);
                    }
                    log.debug("[SubagentExecutor] fork path: user 消息转换 blocks={}, tool_result={}, "
                            + "placeholder 一致={}/{} (FORK_PLACEHOLDER_RESULT='{}' 缓存共享约束), "
                            + "directive 尾部='{}'",
                        blocks.size(), toolResultCount, placeholderConsistent, toolResultCount,
                        ForkSubagentMessages.FORK_PLACEHOLDER_RESULT, directiveTail);
                }
            }
        }
        return result;
    }

    /**
     * fork 消息的 content blocks → initialMessages 的 blocks Map 数组。
     * 对齐 CC forkSubagent.ts:113-120 + 142-166 的 block 结构:
     * tool_use(id/name/input) / tool_result(tool_use_id/content) / text(text) 全部原样保留。
     */
    private List<Map<String, Object>> forkContentBlocksToMaps(
            List<ForkSubagentMessages.ContentBlock> contentBlocks) {
        List<Map<String, Object>> blocks = new ArrayList<>(contentBlocks.size());
        for (ForkSubagentMessages.ContentBlock block : contentBlocks) {
            Map<String, Object> map = new LinkedHashMap<>();
            if (block instanceof ForkSubagentMessages.BetaToolUseBlock toolUse) {
                map.put("type", "tool_use");
                map.put("id", toolUse.id());
                map.put("name", toolUse.name());
                map.put("input", toolUse.input());
            } else if (block instanceof ForkSubagentMessages.BetaToolResultBlock toolResult) {
                map.put("type", "tool_result");
                map.put("tool_use_id", toolResult.toolUseId());
                List<Map<String, Object>> innerBlocks = new ArrayList<>(toolResult.content().size());
                for (ForkSubagentMessages.BetaTextBlock textBlock : toolResult.content()) {
                    Map<String, Object> inner = new LinkedHashMap<>();
                    inner.put("type", "text");
                    inner.put("text", textBlock.text());
                    innerBlocks.add(inner);
                }
                map.put("content", innerBlocks);
            } else if (block instanceof ForkSubagentMessages.BetaTextBlock text) {
                map.put("type", "text");
                map.put("text", text.text());
            }
            blocks.add(map);
        }
        return blocks;
    }

    /**
     * 统计 initialMessages (fork 前缀) 中的 tool_use block 总数 — 供关键分支日志使用。
     */
    private static int countToolUseBlocks(List<Map<String, Object>> forkInitialMessages) {
        int count = 0;
        for (Map<String, Object> msg : forkInitialMessages) {
            Object content = msg.get("content");
            if (content instanceof List<?> blocks) {
                for (Object block : blocks) {
                    if (block instanceof Map<?, ?> b && "tool_use".equals(b.get("type"))) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    @SuppressWarnings("unchecked")
    private ChatMessageDto convertToChatMessageDto(Map<String, Object> raw, String sessionId) {
        String roleStr = Objects.toString(raw.get("role"), "user");
        Role role;
        try {
            role = Role.valueOf(roleStr.toLowerCase());
        } catch (IllegalArgumentException e) {
            role = Role.user;
        }
        String content = Objects.toString(raw.get("content"), "");

        // 处理 content 为数组的情况（如 hook context message）
        if (raw.get("content") instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object item : (List<Object>) raw.get("content")) {
                if (item instanceof Map) {
                    Map<String, Object> block = (Map<String, Object>) item;
                    if ("text".equals(block.get("type")) && block.get("text") != null) {
                        sb.append(block.get("text")).append("\n");
                    }
                }
            }
            content = sb.toString().trim();
        }

        String msgId = raw.get("uuid") != null && !Objects.toString(raw.get("uuid"), "").isBlank()
            ? Objects.toString(raw.get("uuid"), "")
            : UUID.randomUUID().toString();
        OffsetDateTime createdAt = parseOffsetDateTimeOrNow(raw.get("timestamp"));
        String author = raw.get("author") != null ? Objects.toString(raw.get("author"), null) : null;
        String reasoning = raw.get("reasoning") != null ? Objects.toString(raw.get("reasoning"), null) : null;
        boolean isMeta = raw.get("isMeta") instanceof Boolean b && b;
        String subtype = raw.get("subtype") != null ? Objects.toString(raw.get("subtype"), null) : null;
        boolean isCompactSummary = (raw.get("isCompactSummary") instanceof Boolean b && b)
            || com.nexusai.application.agent.compact.CompactConversation.SUMMARY_SUBTYPE.equals(subtype);

        // [S3] fork 前缀 tool 消息: toolCallId 透传 (对齐 CC tool_result.tool_use_id) → AnthropicSdkProvider
        //   序列化为 {type:'tool_result', tool_use_id}. role=tool 但无 toolCallId → 无法配对, 丢弃
        //   (fail loud, 避免残缺 tool_result 进 provider).
        String toolCallId = raw.get("toolCallId") != null ? Objects.toString(raw.get("toolCallId"), null) : null;
        if (role == Role.tool) {
            if (toolCallId == null || toolCallId.isBlank()) {
                if (log.isDebugEnabled()) {
                    log.debug("[SubagentExecutor] convertToChatMessageDto: role=tool 无 toolCallId, 丢弃该消息");
                }
                return null;
            }
            boolean isError = raw.get("isError") instanceof Boolean b && b;
            return new ChatMessageDto(
                    msgId, sessionId, Role.tool, author,
                    content, null, null, null, null, null, null, createdAt,
                    toolCallId, null, null, List.of(), List.of(), null, isMeta, isError);
        }

        // [S3] fork 前缀 assistant 消息: toolCalls 透传 (对齐 CC assistant tool_use 块) →
        //   AnthropicSdkProvider 序列化为 tool_use block. 空 toolCalls → 普通 assistant 消息.
        List<ToolCallDto> toolCalls = null;
        if (raw.get("toolCalls") instanceof List) {
            toolCalls = new ArrayList<>();
            for (Object tco : (List<Object>) raw.get("toolCalls")) {
                if (tco instanceof Map) {
                    Map<String, Object> tcm = (Map<String, Object>) tco;
                    toolCalls.add(new ToolCallDto(
                            Objects.toString(tcm.get("id"), null),
                            Objects.toString(tcm.get("name"), null),
                            Objects.toString(tcm.get("arguments"), "{}"),
                            null, null));
                }
            }
            if (toolCalls.isEmpty()) toolCalls = null;
        }
        if (role == Role.assistant && toolCalls != null && !toolCalls.isEmpty()) {
            return new ChatMessageDto(
                    msgId, sessionId.toString(), Role.assistant, author,
                    content, reasoning, toolCalls, FinishReason.tool_calls,
                    null, null, null, createdAt, null, null,
                    null, List.of(), List.of(), null, isMeta, false);
        }

        if (subtype != null || isMeta || isCompactSummary || author != null || reasoning != null || raw.get("uuid") != null) {
            return new ChatMessageDto(
                    msgId,
                    sessionId.toString(),
                    role,
                    author,
                    content,
                    reasoning,
                    null,
                    null,
                    null,
                    null,
                    null,
                    createdAt,
                    null,
                    null,
                    null,
                    java.util.List.of(),
                    java.util.List.of(),
                    null,
                    isMeta,
                    false,
                    null,
                    subtype,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    isCompactSummary,
                    isCompactSummary);
        }

        return buildChatMessage(sessionId.toString(), role, content, null);
    }

    private static OffsetDateTime parseOffsetDateTimeOrNow(Object rawTs) {
        if (rawTs != null) {
            String s = Objects.toString(rawTs, "").trim();
            if (!s.isEmpty() && !"null".equals(s)) {
                try {
                    return OffsetDateTime.parse(s);
                } catch (Exception ignore) {
                    try {
                        return java.time.Instant.parse(s).atOffset(java.time.ZoneOffset.UTC);
                    } catch (Exception ignored2) {
                        // fall back to now
                    }
                }
            }
        }
        return OffsetDateTime.now();
    }

    private ChatMessageDto buildChatMessage(String sessionId, Role role, String content, String reasoning) {
        return new ChatMessageDto(
                UUID.randomUUID().toString(),
                sessionId,
                role,
                null,       // author
                content,
                reasoning,
                null,       // toolCalls
                null,       // finishReason
                null,       // inputTokens
                null,       // outputTokens
                null,       // time
                OffsetDateTime.now(),
                null,       // toolCallId
                null,        // assistantMessageId
                null,       // R32-b9 acceptFeedback
                java.util.List.of(),  // R32-b9 contentBlocks
                java.util.List.of()   // R32-b9 imagePasteIds
        );
    }

    private ChatMessageDto buildAssistantWithToolCalls(
            String sessionId, String content, String reasoning, List<ToolUseBlock> toolCalls) {
        List<ToolCallDto> toolCallDtos = new ArrayList<>();
        for (ToolUseBlock block : toolCalls) {
            String argsJson;
            try {
                argsJson = JSON.writeValueAsString(block.input());
            } catch (Exception e) {
                argsJson = "{}";
            }
            toolCallDtos.add(new ToolCallDto(block.id(), block.name(), argsJson, null, null));
        }
        return new ChatMessageDto(
                UUID.randomUUID().toString(),
                sessionId.toString(),
                Role.assistant,
                null,       // author
                content,
                reasoning,
                toolCallDtos.isEmpty() ? null : toolCallDtos,
                toolCallDtos.isEmpty() ? null : FinishReason.tool_calls,
                null, null, null, OffsetDateTime.now(), null, null,
                null,                          // R32-b9 acceptFeedback
                java.util.List.of(),           // R32-b9 contentBlocks
                java.util.List.of()            // R32-b9 imagePasteIds
        );
    }

    /**
     * [对抗核验 H13-GAP v3] 构建 tool-role 消息 · isError 从 ToolResult.isError 透传。
     *
     * <p>WHY (对抗核验登记 H13-GAP-7 遗留): ChatMessageDto.isError（CC tool_result.is_error,
     * messages.ts:4754）已由 LlmAgentLoop.toolResultMessage 透传（主路径经 queryLoop 覆盖）；
     * 但 SubagentExecutor 自有同名方法（本方法）旧实现走 17 参兼容构造器 → isError 恒 false。
     * 子 Agent 专用 tool-role 消息若不经 queryLoop 主路径（独立构造场景），错误标志会丢失,
     * StructuredOutputEnforcementHook.hasSuccessfulToolCall 会误判失败工具为成功。
     * package-private 供同包测试验证（对齐 cleanupSessionHooks 既有约定）。
     *
     * <p><b>WF2-R4（返工）</b>: 载荷改走 per-tool {@link Tool#mapToToolResultBlockParam}
     * 构造 tool_result 块（对齐 CC {@code toolExecution.ts:1292}
     * {@code tool.mapToolResultToToolResultBlockParam(result.data, toolUseID)} —— 主/子循环共享 mapper）。
     * 旧实现直走 {@link ToolResult#renderToolResultPayloadText} 旁路，ReadFileTool 等 per-tool
     * override 在 mapper 序列化层拼行号前缀（CC {@code FileReadTool.ts:692-715} text case
     * {@code freshness + formatFileLines→addLineNumbers + reminder}），旁路直拼会丢行号（raw）。
     * tool 为 null / mapper 返回 null / 块 content 非字符串时回退默认渲染器
     * （与 {@link LlmAgentLoop#toolResultMessage} 同一回退契约）。
     *
     * <p><b>[C6 错误通道 · CCJ-ERR-016]</b> 与主循环 {@code LlmAgentLoop.toolResultMessage} 收敛为
     * <b>同一双路径契约</b>：成功 → per-tool mapper；失败（{@code isError} 或 data 为
     * {@link com.nexusai.application.agent.tool.ToolError}）→ 直构错误块且<b>不调 mapper</b>。
     * WHY：CC 的错误块只在错误点直构（toolExecution.ts:469-489/:616-680/:717-732/:1033），
     * mapper 仅在 call() 成功返回后调用（:1288-1292）；子代理若仍无条件走 mapper，Edit/Write 等
     * 不看 isError 的 mapper 会把失败渲染成成功文案（同主循环的假成功）。
     *
     * <p>3 参重载同样按<b>载荷结构</b>推导 isError（{@link ToolResult#isErrorData}），不再硬编码 false。
     *
     * <p><b>调用方</b>：本类方法无生产调用方（主/子路径均经 {@code LlmAgentLoop.toolResultMessage}）；
     * 保留供同包测试与后续接入，故与主循环保持逐条同构。
     *
     * @param sessionId 会话 ID
     * @param result    工具执行结果（data 为 raw content + structuredOutput 呈现元数据）
     * @param tool      产生该结果的 Tool 实例（CC original: toolExecution.ts:1292 的 tool；
     *                  synthetic error / 未知工具路径传 null → 回退默认渲染器）
     */
    ChatMessageDto toolResultMessage(String sessionId, ToolResult result, Tool tool) {
        // [IMP-C2] ToolResult 4 字段契约：toolUseId/isError 由 mapper 参数推导（组 2-1 拍板）。
        //   本方法无生产调用方（仅定义），toolUseId 传 null（调用方接入时透传）；
        //   [C6 错误通道] isError 改由**载荷结构**推导 —— 3 参重载不再硬编码 false，
        //   否则 ToolError 载荷会被当成成功（与主循环同款的假成功）。
        return toolResultMessage(sessionId, result, tool, null,
            result != null && ToolResult.isErrorData(result.data()));
    }

    ChatMessageDto toolResultMessage(String sessionId, ToolResult result, Tool tool,
                                     String toolUseId, boolean isError) {
        // [WF2-R4] 成功路径走 per-tool mapper（对齐 CC toolExecution.ts:1292）；
        //   [C6 错误通道 · CCJ-ERR-014/016] 失败路径**不调 mapper**、直构错误块 ——
        //   与主循环 LlmAgentLoop.toolResultMessage 同一双路径契约。WHY：CC 只在 tool.call()
        //   正常返回后调 mapper（toolExecution.ts:1288-1292），错误块在错误点直构；
        //   本仓若把失败交给 mapper，Edit/Write 等不看 isError 的 mapper 会渲染成
        //   "The file … has been updated successfully."（实测假成功）。
        boolean errorFlag = isError
            || (result != null && ToolResult.isErrorData(result.data()));
        ToolResultBlockParam block;
        String errorText = null;
        if (errorFlag) {
            com.nexusai.application.agent.tool.ToolError err =
                result != null && result.data() instanceof com.nexusai.application.agent.tool.ToolError te
                    ? te
                    : new com.nexusai.application.agent.tool.ToolError(
                        result == null ? "unknown error" : ToolResult.renderToolResultPayloadText(result),
                        com.nexusai.application.agent.tool.ToolErrorKind.CALL_THREW);
            errorText = err.kind().wrapsWithToolUseErrorShell()
                ? "<tool_use_error>" + err.message() + "</tool_use_error>"
                : err.message();
            // toolUseId 可为 null（3 参重载：本类方法无生产调用方，调用方接入时透传）——
            //   ToolResultBlockParam 契约要求非空 id，此时仅用 errorText 作为载荷，不构造块。
            block = (toolUseId != null && !toolUseId.isBlank())
                ? new ToolResultBlockParam(toolUseId, "tool_result", errorText, true)
                : null;
        } else {
            // [WF2-R4] per-tool mapper 构造 tool_result 块（对齐 CC toolExecution.ts:1292）
            block = (tool != null)
                ? tool.mapToToolResultBlockParam(result, toolUseId, false) : null;
        }
        String payload = errorText != null
            ? errorText
            : (block != null && block.content() instanceof String s)
                ? s
                : ToolResult.renderToolResultPayloadText(result);
        if (log.isDebugEnabled()) {
            log.debug("[SubagentExecutor] toolResultMessage 载荷来源: toolUseId={} tool={} 路径={} isError={} payloadLen={}"
                    + "（CC toolExecution.ts:1288-1292 成功走 mapper / 错误直构）",
                toolUseId,
                tool != null ? tool.name() : "null",
                errorFlag ? "错误直构" : (block != null ? "mapper命中" : "回退默认渲染器"),
                errorFlag,
                payload.length());
        }
        return new ChatMessageDto(
                UUID.randomUUID().toString(),
                sessionId.toString(),
                Role.tool,
                null,
                payload,
                null,
                null,
                null,
                null, null,
                null, OffsetDateTime.now(),
                toolUseId, null,
                null,                          // R32-b9 acceptFeedback
                java.util.List.of(),           // R32-b9 contentBlocks
                java.util.List.of(),           // R32-b9 imagePasteIds
                null,                          // structuredOutput
                false,                         // isMeta
                errorFlag                      // isError · 执行层真值（含 ToolError 载荷结构判定）
        );
    }

    /**
     * ChatMessageDto → transcript JSONL map.
     *
     * <p>[G2] package-private（原 private）：让同包测试能直接验证「写入侧字段契约」
     * （subtype / timestamp / compactMetadata / logicalParentUuid / isCompactSummary）——
     * 这些字段缺失时 boundary 在转录里**认不出来也排不出先后**，而该缺陷只会在运行期静默
     * 退化成「压缩白做」。对齐本类既有「package-private 供同包测试验证」约定。
     */
    static Map<String, Object> chatMessageToMap(ChatMessageDto msg) {
        Map<String, Object> map = new LinkedHashMap<>();
        // [S4-1 差异项 4] 保留消息创建时 uuid · CC 每条 message 自带 uuid (runAgent.ts:745);
        //   transcript 录制时 AgentTranscript.enrichTranscriptMessage 对无 uuid 的消息随机生成
        //   → parent chain 断裂. msg.id() 即该消息创建时 uuid (toMessage/convertToChatMessageDto
        //   均 UUID.randomUUID), 显式写入 map 供录制保留. fork 父对话消息经
        //   convertToChatMessageDto 重建后 id 为新建随机 uuid — 父前缀 uuid 保留由
        //   assignInitialMessageUuids 幂等键承担 (已有 uuid 不覆盖).
        if (msg.id() != null) {
            map.put("uuid", msg.id());
        }
        map.put("role", msg.role().name().toLowerCase());
        map.put("content", msg.content());
        if (msg.reasoning() != null) map.put("reasoning", msg.reasoning());
        if (msg.toolCalls() != null) {
            List<Map<String, Object>> tcs = new ArrayList<>();
            for (ToolCallDto tc : msg.toolCalls()) {
                Map<String, Object> tcMap = new LinkedHashMap<>();
                tcMap.put("id", tc.id());
                tcMap.put("name", tc.name());
                tcMap.put("arguments", tc.arguments());
                tcs.add(tcMap);
            }
            map.put("toolCalls", tcs);
        }
        // [S3] fork 前缀 tool 消息: 透传 toolCallId + isError (对齐 CC tool_result.tool_use_id /
        //   messages.ts:4754 is_error), 供 convertToChatMessageDto 还原 → provider 序列化.
        //   WHY: 不透传则 fork child 看到的父 tool_result 缺 tool_use_id, AnthropicSdkProvider 直接跳过
        //   (子 agent 上下文残缺) 且 StructuredOutputEnforcementHook 误判失败工具.
        if (msg.role() == Role.tool) {
            if (msg.toolCallId() != null) {
                map.put("toolCallId", msg.toolCallId());
            }
            map.put("isError", msg.isError());
        }
        // ── [G2] 压缩产物可辨识 + 可排序 · 对齐 CC JSONL 消息字段 ──
        //   WHY（两个字段此前**完全没有**，写了 boundary 也认不出来/排不出先后）：
        //   ① subtype —— 读侧 isCompactBoundaryMessage（messages.ts:4608）按
        //      subtype==='compact_boundary' 判别边界；缺该键则 boundary 退化成普通 system 消息。
        //   ② timestamp —— 读侧「取最新 leaf」（AgentTranscript.findLatestLeaf，对齐
        //      sessionStorage.ts:2046-2059 findLatestMessage）只能靠它判链头先后；
        //      缺则压缩前旧链与压缩后新链无法排序 ⇒ 修好 leaf 判据也白修。
        //   ③ compactMetadata / logicalParentUuid —— CC messages.ts:4540-4553；读侧
        //      preservedSegment 重挂（logicalParentUuid = 压缩前最后消息 uuid）与元数据可观察性。
        //   ④ isCompactSummary —— CC messages.ts:465/480（摘要 user 消息标记）。
        //   惰性写入（null / false 不落键）· 读侧缺省与 CC undefined 同义（非双轨）。
        if (msg.subtype() != null) {
            map.put("subtype", msg.subtype());
        }
        if (msg.createdAt() != null) {
            // ISO-8601 带偏移（OffsetDateTime.toString）→ 读侧 OffsetDateTime/Instant 均可解析。
            map.put("timestamp", msg.createdAt().toString());
        } else {
            // [transcript-timestamp] 缺 createdAt 也必须落时间戳（CC 每行都有 timestamp）。
            //   WHY：LlmAgentLoop.toolResultMessage 构造的 tool 消息 createdAt=null（工具结果行），
            //   旧实现「createdAt != null 才落键」⇒ 工具行无 timestamp ⇒ 真实会话里出现
            //   多个 timestamp=null 的叶子，findLatestLeaf 只能靠文件序兜底（见 AgentTranscript）。
            //   这里取**落盘时刻** = 该行事件的发生时刻，与既有行同格式（OffsetDateTime.toString）；
            //   有 createdAt 的消息一律原样使用，⛔ 不统一成同一时间。
            map.put("timestamp", OffsetDateTime.now().toString());
        }
        if (msg.compactMetadata() != null) {
            map.put("compactMetadata", msg.compactMetadata());
        }
        if (msg.logicalParentUuid() != null) {
            map.put("logicalParentUuid", msg.logicalParentUuid());
        }
        if (msg.isCompactSummary()) {
            map.put("isCompactSummary", true);
        }
        // [2026-11-02] 系统注入三件套（isMeta / author）· CC original: msg.isMeta / msg.author
        //
        //   WHY（用户实测「<system-reminder> 被渲染成用户气泡」）：subtype 上面已写，但消费侧
        //   仍无法区分「用户真打的字」与「系统注入的 meta 行」—— 因为 skill_listing /
        //   edited_text_file / date_change / changed_files / hook 回执这些行在 DTO 里都是
        //   role=user，缺 isMeta 时右栏只能当普通提问渲染（实测把几 KB 的技能清单渲染成用户气泡）。
        //   惰性写入（null / false 不落键）· 读侧缺省 false/null 与 CC undefined 同义。
        if (msg.isMeta()) {
            map.put("isMeta", true);
        }
        if (msg.author() != null) {
            map.put("author", msg.author());
        }
        // [agent-notice] SendMessage 通知行的 UI 摘要 · 见 AgentNotificationMessages：
        //   summary 放在 structuredOutput.agent_summary（provider 不序列化该字段，模型不可见）。
        //   只有通知行会携带；普通消息无此键（惰性写入，读侧缺省 null）。
        if (msg.structuredOutput() != null) {
            Object agentSummary = msg.structuredOutput().get("agent_summary");
            if (agentSummary instanceof String s && !s.isBlank()) {
                map.put("summary", s);
            }
        }
        // [content-blocks] assistant 内容块顺序 · 对齐 CC「一块一行 + apiBlockIndex」。
        //   与主库 messages.content_blocks（V331）同构（同一 ContentBlockDto）；
        //   provider 已按 content_block_start 下标采集则用真实到达顺序，否则规范回退。
        //   null = 非 assistant / 无块 → 不落键（读侧缺省 = 旧格式，非双轨）。
        java.util.List<com.nexusai.model.session.dto.ContentBlockDto> blocks =
            com.nexusai.model.session.dto.MessageContentBlocks.resolve(msg);
        if (blocks != null && !blocks.isEmpty()) {
            java.util.List<Map<String, Object>> blockMaps = new ArrayList<>(blocks.size());
            for (com.nexusai.model.session.dto.ContentBlockDto b : blocks) {
                blockMaps.add(com.nexusai.model.session.dto.MessageContentBlocks.toMap(b));
            }
            map.put("blocks", blockMaps);
        }
        return map;
    }
}
