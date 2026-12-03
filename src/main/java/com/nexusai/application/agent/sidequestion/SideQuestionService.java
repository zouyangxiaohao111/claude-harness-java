package com.nexusai.application.agent.sidequestion;

import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.QuerySource;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.compact.BoundaryReader;
import com.nexusai.application.agent.compact.fork.CacheSafeParams;
import com.nexusai.application.agent.compact.fork.ForkedAgentParams;
import com.nexusai.application.agent.compact.fork.ForkedAgentResult;
import com.nexusai.application.agent.compact.fork.QueryLoopForkedQuery;
import com.nexusai.application.agent.compact.fork.RunForkedAgent;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.ToolPermissionGate;
import com.nexusai.application.agent.permission.hook.HookPermissionResolver;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.common.SessionProjectRoot;
import com.nexusai.domain.session.MessageService;
import com.nexusai.infra.exception.BadGatewayException;
import com.nexusai.infra.exception.NotFoundException;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.SideQuestionResponse;
import com.nexusai.model.session.dto.ToolCallDto;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.repository.settings.entity.SettingsRecord;
import com.nexusai.repository.settings.mapper.SettingsMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;

/**
 * 旁问（/btw）应用服务 · 语义对齐 Claude Code {@code utils/sideQuestion.ts} 与
 * {@code commands/btw/btw.tsx}（{@code buildCacheSafeParams} + {@code runForkedAgent}）。
 *
 * <p>核心不变量：
 * <ol>
 *   <li><b>基于发起时的当前会话有效历史</b>：读取 DB 快照 → 主会话运行中时排除尾部在途用户消息 →
 *       {@link MessageService#listForResumeExcluding}（剔除 held / ragpipe / 未配对 tool_use）→
 *       {@link #stripInProgressAssistantMessage} → {@link BoundaryReader#getMessagesAfterCompactBoundary}
 *       （压缩边界之后 + preservedSegment 重挂 + snip 投影）。</li>
 *   <li><b>复用既有 fork 隔离子调用体系</b>：{@link RunForkedAgent#run} + {@link QueryLoopForkedQuery}
 *       （{@code querySource=SIDE_QUESTION} / {@code maxTurns=1} / {@code skipCacheWrite=true} /
 *       {@code canUseTool=恒 DENY}）。</li>
 *   <li><b>零主会话污染</b>：不抢 {@link LlmAgentLoop#tryClaim} 起轮权（主任务运行中可并行）；
 *       不写 messages 表、不写 transcript、不武装 appendListener、不推 STOMP 事件、不计入会话累计 usage。</li>
 *   <li><b>错误如实上抛</b>：API/模型错误透出为 {@link BadGatewayException}（HTTP 502），绝不吞成空回答；
 *       客户端关闭/中止时立即触发 {@link AbortController#abort(String)} 硬中断在途 LLM 流。</li>
 * </ol>
 */
@Service
public class SideQuestionService {

    private static final Logger log = LoggerFactory.getLogger(SideQuestionService.class);

    private static final String FORK_LABEL = "side_question";

    /**
     * 旁问被客户端主动取消时抛出的受控异常（由 Controller 映射为取消终态，不伪造成功回答）。
     */
    public static final class SideQuestionCancelledException extends RuntimeException {
        public SideQuestionCancelledException(String message) {
            super(message);
        }
    }

    /** 在途旁问登记项（供 {@code /btw/cancel} 与断开连接时即时硬中止）。 */
    record ActiveSideQuestion(String requestId, String sessionId, AbortController abortController, Future<?> worker) {}

    private final SessionMapper sessionMapper;
    private final MessageService messageService;
    private final RunForkedAgent.ForkedQuery forkedQuery;
    private final SessionAgentStateRegistry sessionAgentStateRegistry;
    private final SettingsMapper settingsMapper;
    private final ToolRegistry toolRegistry;

    private final ConcurrentHashMap<String, ActiveSideQuestion> activeRequests = new ConcurrentHashMap<>();

    @Autowired
    public SideQuestionService(
            SessionMapper sessionMapper,
            MessageService messageService,
            QueryLoopForkedQuery forkedQuery,
            @Autowired(required = false) SessionAgentStateRegistry sessionAgentStateRegistry,
            @Autowired(required = false) SettingsMapper settingsMapper,
            @Autowired(required = false) ToolRegistry toolRegistry) {
        this(sessionMapper, messageService, (RunForkedAgent.ForkedQuery) forkedQuery,
            sessionAgentStateRegistry, settingsMapper, toolRegistry);
    }

    /** 包级构造器：供单测直接注入 fake {@link RunForkedAgent.ForkedQuery} 验证契约。 */
    public SideQuestionService(
            SessionMapper sessionMapper,
            MessageService messageService,
            RunForkedAgent.ForkedQuery forkedQuery,
            SessionAgentStateRegistry sessionAgentStateRegistry,
            SettingsMapper settingsMapper,
            ToolRegistry toolRegistry) {
        this.sessionMapper = sessionMapper;
        this.messageService = messageService;
        this.forkedQuery = forkedQuery;
        this.sessionAgentStateRegistry = sessionAgentStateRegistry;
        this.settingsMapper = settingsMapper;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 登记在途旁问（供客户端关闭面板时经 {@link #cancel(String, String)} 即时中止）。
     */
    public void registerActive(String requestId, String sessionId, AbortController abort, Future<?> worker) {
        if (requestId == null || requestId.isBlank() || abort == null) {
            return;
        }
        activeRequests.put(requestId, new ActiveSideQuestion(requestId, sessionId, abort, worker));
    }

    /** 清理已完成/已中止的在途旁问登记。 */
    public void unregisterActive(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            return;
        }
        activeRequests.remove(requestId);
    }

    /**
     * 中止在途旁问。
     *
     * @param sessionId 会话 ID（防跨会话误取消）
     * @param requestId 指定请求 ID；为空时取消该会话下全部在途旁问
     * @return 实际触发中止的请求数量
     */
    public int cancel(String sessionId, String requestId) {
        int cancelled = 0;
        if (requestId != null && !requestId.isBlank()) {
            ActiveSideQuestion active = activeRequests.remove(requestId);
            if (active != null && (sessionId == null || sessionId.equals(active.sessionId()))) {
                abortEntry(active, "client-cancelled");
                cancelled = 1;
            }
            return cancelled;
        }
        for (Map.Entry<String, ActiveSideQuestion> entry : activeRequests.entrySet()) {
            ActiveSideQuestion active = entry.getValue();
            if (active != null && sessionId != null && sessionId.equals(active.sessionId())) {
                if (activeRequests.remove(entry.getKey(), active)) {
                    abortEntry(active, "client-cancelled");
                    cancelled++;
                }
            }
        }
        return cancelled;
    }

    private void abortEntry(ActiveSideQuestion active, String reason) {
        try {
            active.abortController().abort(reason);
        } catch (Exception e) {
            log.debug("[SideQuestion] abortController.abort 异常: requestId={} err={}",
                active.requestId(), e.toString());
        }
        if (active.worker() != null) {
            active.worker().cancel(true);
        }
        log.info("[SideQuestion] 已中止在途旁问: session={} requestId={} reason={}",
            active.sessionId(), active.requestId(), reason);
    }

    /**
     * 执行一次单轮、禁工具、不写主会话的旁问调用。
     *
     * @param sessionId       会话 ID
     * @param rawQuestion     用户问题原文
     * @param abortController 客户端取消信号（不可为 null）
     * @return 旁问回答与本次隔离调用的 usage
     */
    public SideQuestionResponse ask(String sessionId, String rawQuestion, AbortController abortController) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new ValidationException("sessionId 不能为空");
        }
        String question = rawQuestion != null ? rawQuestion.trim() : "";
        if (question.isEmpty()) {
            throw new ValidationException("旁问内容不能为空");
        }
        AbortController abort = abortController != null ? abortController : new AbortController();
        if (abort.isCancelled()) {
            throw new SideQuestionCancelledException("旁问已取消");
        }

        SessionRecord session = sessionMapper != null ? sessionMapper.selectOneById(sessionId) : null;
        if (session == null) {
            throw new NotFoundException("会话不存在: " + sessionId);
        }

        AgentState activeState = sessionAgentStateRegistry != null
            ? sessionAgentStateRegistry.get(sessionId) : null;
        boolean mainActive = LlmAgentLoop.isSessionActive(sessionId);

        // 1. 捕获发起时的当前有效会话历史（压缩边界之后 + 排除尾部在途用户消息 + 剔除未完成 assistant）
        List<ChatMessageDto> forkContextMessages = loadForkContextMessages(sessionId, activeState, mainActive);

        // 2. 构造隔离的 CacheSafeParams（复用会话当前模型、安全 effectiveCwd、不写主会话状态）
        String effectiveModel = resolveModelName(session, activeState);
        String projectRoot = SessionProjectRoot.getForSession(sessionId);
        CacheSafeParams cacheSafeParams = buildCacheSafeParams(
            sessionId, activeState, forkContextMessages, effectiveModel, projectRoot);

        // 3. 包装用户旁问为单轮禁工具 user 消息（对齐 CC sideQuestion.ts:61-78）
        ChatMessageDto promptMessage = buildSideQuestionUserMessage(sessionId, question);

        // 4. 通过既有 RunForkedAgent + QueryLoopForkedQuery 执行隔离单轮调用
        ForkedAgentParams params = new ForkedAgentParams(
            List.of(promptMessage),
            cacheSafeParams,
            createSideQuestionCanUseTool(),
            QuerySource.SIDE_QUESTION,
            FORK_LABEL,
            null,          // INV-7: fork 路径不设 maxOutputTokens
            1,             // maxTurns=1：严格单轮
            true,          // skipTranscript=true：不写任何 transcript
            true,          // skipCacheWrite=true：不写新 prompt cache 条目
            abort,         // 透传客户端取消信号，关闭面板即硬中断
            null,          // onMessage: 不推事件流
            null,          // readFileState: 不共享/不修改父缓存
            projectRoot);

        if (log.isInfoEnabled()) {
            log.info("[SideQuestion] 发起旁问: session={} mainActive={} historyMsgs={} model={} questionLen={}",
                sessionId, mainActive, forkContextMessages.size(), effectiveModel, question.length());
        }

        ForkedAgentResult result;
        try {
            result = RunForkedAgent.run(params, forkedQuery);
        } catch (RuntimeException ex) {
            if (abort.isCancelled() || Thread.currentThread().isInterrupted()) {
                throw new SideQuestionCancelledException("旁问已取消");
            }
            log.warn("[SideQuestion] 旁问执行异常: session={} err={}", sessionId, ex.toString());
            throw new BadGatewayException("旁问调用模型失败：" + safeErrorMessage(ex));
        }

        if (abort.isCancelled() || result.aborted() || Thread.currentThread().isInterrupted()) {
            throw new SideQuestionCancelledException("旁问已取消");
        }

        String answer = extractSideQuestionResponse(result);
        SideQuestionResponse.UsageDto usageDto = toUsageDto(result.totalUsage());

        if (log.isInfoEnabled()) {
            log.info("[SideQuestion] 旁问完成: session={} answerLen={} usageInput={} usageOutput={}",
                sessionId, answer.length(),
                usageDto != null ? usageDto.inputTokens() : 0L,
                usageDto != null ? usageDto.outputTokens() : 0L);
        }
        return new SideQuestionResponse(answer, usageDto);
    }

    /**
     * 加载发起时的当前会话有效历史：
     * <ul>
     *   <li>若主会话正在运行，定位尾部尚未获得回复的在途用户消息并排除（避免向旁问模型发送悬空 user）；</li>
     *   <li>经 {@link MessageService#listForResumeExcluding} 剔除 pending/declined held 行、ragpipe、
     *       未配对 tool_use、孤立 thinking-only 与纯空白 assistant；</li>
     *   <li>经 {@link #stripInProgressAssistantMessage} 剥离尾部进行中的 assistant（对齐 CC btw.tsx:201-207）；</li>
     *   <li>经 {@link BoundaryReader#getMessagesAfterCompactBoundary} 切片保留压缩边界之后（含 preservedSegment 重挂与 snip 投影）。</li>
     * </ul>
     */
    List<ChatMessageDto> loadForkContextMessages(String sessionId, AgentState activeState, boolean mainActive) {
        List<ChatMessageDto> raw = messageService.listRawForTranscript(sessionId);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        String excludeUserId = resolveTrailingInFlightUserMessageId(raw, activeState, mainActive);
        List<ChatMessageDto> resumed = messageService.listForResumeExcluding(raw, excludeUserId);
        List<ChatMessageDto> stripped = stripInProgressAssistantMessage(resumed);
        List<ChatMessageDto> afterBoundary = BoundaryReader.getMessagesAfterCompactBoundary(stripped);
        return afterBoundary != null ? afterBoundary : List.of();
    }

    /**
     * 当主会话处于运行中时，判定是否需要排除尾部在途用户消息。
     *
     * <p>只有当该在途用户消息处于非 meta 序列末尾（尚无后续已落库 assistant/tool 消息）时才排除；
     * 若主任务已经跑完前几步工具并落库了 assistant/tool_result，则保留它们以提供更完整的当前上下文。
     */
    static String resolveTrailingInFlightUserMessageId(
            List<ChatMessageDto> raw, AgentState activeState, boolean mainActive) {
        if (!mainActive || raw == null || raw.isEmpty()) {
            return null;
        }
        ChatMessageDto trailingNonMeta = null;
        for (int i = raw.size() - 1; i >= 0; i--) {
            ChatMessageDto m = raw.get(i);
            if (m != null && !m.isMeta()) {
                trailingNonMeta = m;
                break;
            }
        }
        if (trailingNonMeta == null || trailingNonMeta.role() != Role.user) {
            return null;
        }
        String activeUserId = activeState != null ? activeState.lastUserMessageId() : null;
        if (activeUserId != null && !activeUserId.isBlank()) {
            return activeUserId.equals(trailingNonMeta.id()) ? activeUserId : null;
        }
        // 主任务刚 claim + 落库 user 消息、doRun 尚未 register AgentState 的短暂窗口
        return trailingNonMeta.id();
    }

    /**
     * 剥离尾部进行中的 assistant 消息 · 对齐 CC {@code stripInProgressAssistantMessage}（btw.tsx:201-207）。
     */
    static List<ChatMessageDto> stripInProgressAssistantMessage(List<ChatMessageDto> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        ChatMessageDto last = messages.get(messages.size() - 1);
        if (last != null
                && last.role() == Role.assistant
                && last.finishReason() == null
                && (last.content() == null || last.content().isBlank())
                && (last.toolCalls() == null || last.toolCalls().isEmpty())) {
            return new ArrayList<>(messages.subList(0, messages.size() - 1));
        }
        return messages;
    }

    /**
     * 复用会话当前模型配置：活跃主 AgentState.currentModel → session.modelName → settings.mainModelName → null（交 QueryLoopForkedQuery 回落）。
     */
    String resolveModelName(SessionRecord session, AgentState activeState) {
        if (activeState != null && activeState.currentModel() != null && !activeState.currentModel().isBlank()) {
            return activeState.currentModel();
        }
        if (session != null && session.getModelName() != null && !session.getModelName().isBlank()) {
            return session.getModelName();
        }
        if (settingsMapper != null) {
            try {
                SettingsRecord settings = settingsMapper.selectOneById(1);
                if (settings != null && settings.getMainModelName() != null && !settings.getMainModelName().isBlank()) {
                    return settings.getMainModelName();
                }
            } catch (Exception e) {
                log.warn("[SideQuestion] 读取 settings.mainModelName 失败，交由 fork supplier 回落: {}", e.toString());
            }
        }
        return null;
    }

    private CacheSafeParams buildCacheSafeParams(
            String sessionId,
            AgentState activeState,
            List<ChatMessageDto> forkContextMessages,
            String effectiveModel,
            String projectRoot) {
        ToolUseContext parentTuc = activeState != null ? activeState.currentToolUseContext() : null;
        Path safeCwd = resolveSafeEffectiveCwd(parentTuc, projectRoot);
        List<Tool> tools = resolveToolsForSchema(parentTuc);
        ToolUseContext baseCtx = new ToolUseContext(
            null,
            RunForkedAgent.resolveForkSessionId(sessionId, "SideQuestionService"),
            PermissionMode.DEFAULT,
            Map.of(),
            tools,
            "",
            AbortController.NOOP,
            List.of(),
            null,
            PermissionMode.DEFAULT,
            Map.of(),
            false,
            "",
            safeCwd,
            null);
        if (effectiveModel != null && !effectiveModel.isBlank()) {
            baseCtx = baseCtx.withEffectiveModelName(effectiveModel);
        }

        List<String> systemPrompt = List.of();
        if (activeState != null && activeState.systemPrompt() != null && !activeState.systemPrompt().isBlank()) {
            systemPrompt = List.of(activeState.systemPrompt());
        }
        return new CacheSafeParams(
            systemPrompt,
            Map.of(),
            Map.of(),
            baseCtx,
            forkContextMessages,
            false,
            projectRoot);
    }

    private List<Tool> resolveToolsForSchema(ToolUseContext parentTuc) {
        if (parentTuc != null && parentTuc.availableTools() != null && !parentTuc.availableTools().isEmpty()) {
            return parentTuc.availableTools();
        }
        return toolRegistry != null ? toolRegistry.all() : List.of();
    }

    private static Path resolveSafeEffectiveCwd(ToolUseContext parentTuc, String projectRoot) {
        if (parentTuc != null && parentTuc.effectiveCwd() != null) {
            return parentTuc.effectiveCwd();
        }
        if (projectRoot != null && !projectRoot.isBlank()) {
            return Path.of(projectRoot);
        }
        return Path.of(System.getProperty("user.dir", "."));
    }

    /**
     * 旁问权限门：无条件拒绝全部工具调用（对齐 CC {@code sideQuestion.ts:86-90}）。
     */
    public static HookPermissionResolver.CanUseTool createSideQuestionCanUseTool() {
        return (tool, input, ctx, toolUseId, forceDecision) ->
            ToolPermissionGate.DecisionResult.deny(null);
    }

    /**
     * 按 CC {@code sideQuestion.ts:61-78} 包装旁问提示词，明确告知模型无工具、单轮、基于现有上下文直接回答。
     */
    public static String wrapQuestion(String question) {
        return "<system-reminder>This is a side question from the user. You must answer this question directly in a single response.\n\n"
            + "IMPORTANT CONTEXT:\n"
            + "- You are a separate, lightweight agent spawned to answer this one question\n"
            + "- The main agent is NOT interrupted - it continues working independently in the background\n"
            + "- You share the conversation context but are a completely separate instance\n"
            + "- Do NOT reference being interrupted or what you were \"previously doing\" - that framing is incorrect\n\n"
            + "CRITICAL CONSTRAINTS:\n"
            + "- You have NO tools available - you cannot read files, run commands, search, or take any actions\n"
            + "- This is a one-off response - there will be no follow-up turns\n"
            + "- You can ONLY provide information based on what you already know from the conversation context\n"
            + "- NEVER say things like \"Let me try...\", \"I'll now...\", \"Let me check...\", or promise to take any action\n"
            + "- If you don't know the answer, say so - do not offer to look it up or investigate\n\n"
            + "Simply answer the question with the information you have.</system-reminder>\n\n"
            + question;
    }

    private static ChatMessageDto buildSideQuestionUserMessage(String sessionId, String question) {
        return new ChatMessageDto(
            UUID.randomUUID().toString(),
            sessionId,
            Role.user,
            "user",
            wrapQuestion(question),
            null,
            List.of(),
            null,
            null,
            null,
            "刚刚",
            OffsetDateTime.now(),
            null,
            null,
            null,
            List.of(),
            List.of(),
            null,
            false);
    }

    /**
     * 从 fork 产出消息提取回答文本 · 对齐 CC {@code extractSideQuestionResponse}（sideQuestion.ts:125-155）。
     *
     * <p>跨全部 assistant 消息聚合文本（避免 thinking-only 消息遮蔽后续 text）；
     * 如遇模型尝试调用工具则显式告知；如遇 API 错误或无有效内容则抛 {@link BadGatewayException}，
     * 绝不把错误吞成空回答。
     */
    static String extractSideQuestionResponse(ForkedAgentResult result) {
        if (result == null) {
            throw new BadGatewayException("旁问未收到模型响应");
        }
        List<String> textParts = new ArrayList<>();
        String attemptedTool = null;
        String apiErrorDetail = null;

        for (ChatMessageDto m : result.messages()) {
            if (m == null) {
                continue;
            }
            if (m.isApiErrorMessage()) {
                if (apiErrorDetail == null) {
                    apiErrorDetail = firstNonBlank(m.errorDetails(), m.error(), m.content(), m.apiError());
                }
                continue;
            }
            if (m.role() == Role.assistant) {
                if (m.content() != null && !m.content().isBlank()) {
                    textParts.add(m.content().trim());
                }
                if (attemptedTool == null && m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                    ToolCallDto first = m.toolCalls().get(0);
                    attemptedTool = first != null && first.name() != null && !first.name().isBlank()
                        ? first.name() : "tool";
                }
            }
        }

        if (!textParts.isEmpty()) {
            return String.join("\n\n", textParts);
        }
        if (attemptedTool != null) {
            return "（模型尝试调用工具 " + attemptedTool + " 而未直接回答，请换个问法或在主对话中提问。）";
        }
        if (apiErrorDetail != null) {
            throw new BadGatewayException("旁问调用模型失败：" + apiErrorDetail);
        }
        if (result.errorMessage() != null && !result.errorMessage().isBlank()) {
            throw new BadGatewayException("旁问调用模型失败：" + result.errorMessage());
        }
        throw new BadGatewayException("旁问未收到模型有效回复");
    }

    private static SideQuestionResponse.UsageDto toUsageDto(ForkedAgentResult.ForkUsage u) {
        if (u == null) {
            return null;
        }
        if (u.inputTokens() == 0L
                && u.outputTokens() == 0L
                && u.cacheReadInputTokens() == 0L
                && u.cacheCreationInputTokens() == 0L) {
            return null;
        }
        return new SideQuestionResponse.UsageDto(
            u.inputTokens(),
            u.outputTokens(),
            u.cacheReadInputTokens(),
            u.cacheCreationInputTokens());
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    private static String safeErrorMessage(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String msg = t.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : t.getClass().getSimpleName();
    }
}
