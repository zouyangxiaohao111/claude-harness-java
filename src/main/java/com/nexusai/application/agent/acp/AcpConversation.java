package com.nexusai.application.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.nexusai.application.agent.permission.ToolPermissionGate;
import com.nexusai.application.agent.subagent.AgentDefinition;
import com.nexusai.application.agent.tool.ToolUseContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ACP 常驻会话 · 在同一个 sessionId 上<b>多次</b> {@code session/prompt}（steering），
 * 以及按 sessionId 走 {@code session/resume} 恢复会话（不重放历史）。
 *
 * <p><b>与 {@link AcpAgentRunner#run} 的分工</b>：{@code run} 是「一问一答即收尾」的
 * 一次性委派（进程用完就关）；本类持有活着的子进程 + JSON-RPC 连接，由调用方决定
 * 何时再发 prompt、何时 {@link #close()}。启动/收尾顺序与 {@code run} 同源
 * （先 quiesce 子进程再关传输），避免 Windows 上 stdout close 与 readLine 互等。
 *
 * <p><b>多轮事件归属</b>：ACP 的 {@code session/update} 不带轮次标识。在飞轮次按
 * <b>发起顺序排队</b>（对端按到达顺序处理 prompt），update 一律记到队首那一轮；
 * 每轮结算后再等一个通知屏障（{@link AcpTransport#awaitNotifications}），保证本轮
 * update 已入账。对端若把 steering 并入当前轮处理，正文切分只能是近似 —— 但轮次归属
 * 与两轮的 result 都是确定的。
 */
public final class AcpConversation implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AcpConversation.class);

    /** steering 的异步执行器（daemon，避免吊住 JVM）。 */
    private static final ExecutorService STEER_EXEC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "acp-steer");
        t.setDaemon(true);
        return t;
    });

    /** 结算后等本轮 update 入账的上限（通知线程被下游拖住时放弃等待）。 */
    private static final long AWAIT_UPDATES_MS = 2_000L;

    /**
     * 开一个<b>全新</b>会话（session/new）。
     *
     * @throws AcpException 启动/握手失败（含对端版本不支持）
     */
    public static AcpConversation open(AcpRuntimeSpec spec, AgentDefinition.ExternalAgentDefinition def,
                                       String sessionId, String agentId, String description,
                                       AcpEventSink sink, ToolPermissionGate permissionGate,
                                       ToolUseContext parentTuc) throws IOException {
        return start(spec, def, null, sessionId, agentId, description, sink, permissionGate, parentTuc);
    }

    /**
     * 按已有 sessionId 恢复会话（session/resume）。对端需声明支持恢复
     * （agy initialize 的 {@code sessionCapabilities.resume} / {@code loadSession}）；
     * 不支持时以 RPC 错误抛出，调用方可回落 {@link #open}。
     */
    public static AcpConversation resume(AcpRuntimeSpec spec, String existingSessionId,
                                         AgentDefinition.ExternalAgentDefinition def,
                                         String sessionId, String agentId, String description,
                                         AcpEventSink sink, ToolPermissionGate permissionGate,
                                         ToolUseContext parentTuc) throws IOException {
        if (existingSessionId == null || existingSessionId.isBlank()) {
            throw new AcpException("resume 需要非空 existingSessionId");
        }
        return start(spec, def, existingSessionId, sessionId, agentId, description,
                sink, permissionGate, parentTuc);
    }

    private static AcpConversation start(AcpRuntimeSpec spec, AgentDefinition.ExternalAgentDefinition def,
                                         String resumeFrom, String sessionId, String agentId,
                                         String description, AcpEventSink sink,
                                         ToolPermissionGate permissionGate, ToolUseContext parentTuc)
            throws IOException {
        AcpProcess.Started started = AcpProcess.start(spec.fullArgv(), spec.cwd(), spec.env());
        try {
            return handshake(AcpTransport.forProcess(started), started, spec, def, resumeFrom,
                    sessionId, agentId, description, sink, permissionGate, parentTuc);
        } catch (RuntimeException e) {
            // 握手失败必须立刻收进程，不留孤儿
            AcpProcess.quiesce(started.process(), AcpAgentRunner.EOF_GRACE_MS);
            throw e;
        }
    }

    /**
     * 握手（initialize → session/new | session/resume）· 包内可见，单测用内存管道
     * （{@code started = null}）替换真实子进程，协议链与生产完全同源。
     */
    static AcpConversation handshake(AcpTransport transport, AcpProcess.Started started,
                                     AcpRuntimeSpec spec, AgentDefinition.ExternalAgentDefinition def,
                                     String resumeFrom, String sessionId, String agentId,
                                     String description, AcpEventSink sink,
                                     ToolPermissionGate permissionGate, ToolUseContext parentTuc) {
        AcpClient client = new AcpClient(transport);
        client.setPermissionBridge(new AcpPermissionBridge(
                permissionGate, parentTuc, spec.cwd(), spec.permissionPolicy()));
        AcpConversation conversation = new AcpConversation(
                spec, def, sessionId, agentId, description, sink, started, transport, client);
        client.setUpdateListener(conversation::onUpdate);
        transport.start();
        try {
            conversation.initializeResult = client.initialize(AcpAgentRunner.INIT_TIMEOUT_MS);
            if (resumeFrom == null) {
                client.newSession(spec.cwd(), AcpAgentRunner.SESSION_TIMEOUT_MS);
            } else {
                client.resumeSession(resumeFrom, spec.cwd(), AcpAgentRunner.SESSION_TIMEOUT_MS);
            }
            conversation.sessionInfo = client.sessionResult();
        } catch (RuntimeException e) {
            conversation.close();
            throw e;
        }
        log.info("[AcpConversation] 就绪: sessionId={} resumed={} bin={}",
                conversation.sessionId(), resumeFrom != null, spec.bin());
        return conversation;
    }

    private final AcpRuntimeSpec spec;
    private final AgentDefinition.ExternalAgentDefinition def;
    private final String appSessionId;
    private final String agentId;
    private final String description;
    private final AcpEventSink sink;
    private final AcpProcess.Started started;
    private final AcpTransport transport;
    private final AcpClient client;
    /** 在飞轮次（队首 = 当前正文归属的那一轮）。 */
    private final java.util.concurrent.ConcurrentLinkedDeque<TurnContext> inFlight =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    private volatile JsonNode initializeResult;
    private volatile JsonNode sessionInfo;
    private volatile boolean closed;

    private AcpConversation(AcpRuntimeSpec spec, AgentDefinition.ExternalAgentDefinition def,
                            String appSessionId, String agentId, String description,
                            AcpEventSink sink, AcpProcess.Started started,
                            AcpTransport transport, AcpClient client) {
        this.spec = spec;
        this.def = def;
        this.appSessionId = appSessionId;
        this.agentId = agentId;
        this.description = description;
        this.sink = sink == null ? AcpEventSink.NOOP : sink;
        this.started = started;
        this.transport = transport;
        this.client = client;
    }

    /** 对端分配的 ACP 会话 id（session/new 或 session/resume 之后可读）。 */
    public String sessionId() {
        return client.sessionId();
    }

    /** initialize 的 result 原样（authMethods / agentCapabilities / agentInfo）。 */
    public JsonNode initializeResult() {
        return initializeResult;
    }

    /** session/new 或 session/resume 的 result 原样（models / modes / configOptions）。 */
    public JsonNode sessionInfo() {
        return sessionInfo;
    }

    /** 一轮 prompt 的结算结果。 */
    public record Turn(JsonNode result, String stopReason, String status, String text,
                       String reasoning, int toolCount, long durationMs) {
    }

    /**
     * 在同一会话上发一轮 prompt 并等待结算（阻塞）。
     *
     * <p>第二轮起就是「带上下文的追问」；若对端仍在处理上一轮，本调用会与上一轮
     * 并发排队（对端按到达顺序处理）。
     */
    public Turn prompt(String text) {
        return prompt(text, spec.timeoutMs());
    }

    /** 指定超时的单轮 prompt（阻塞）。 */
    public Turn prompt(String text, long timeoutMs) {
        if (closed) {
            throw new AcpException("ACP 会话已关闭，无法再发 prompt");
        }
        TurnContext turn = new TurnContext(new AcpAgentRunner.RunState(), safeAssistantId());
        inFlight.addLast(turn);
        long startMs = System.currentTimeMillis();
        JsonNode result = null;
        RuntimeException failure = null;
        try {
            result = client.prompt(text, timeoutMs);
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            // 结算后先等本轮 update 入账，再离开队首（否则尾部 update 会算到下一轮）
            transport.awaitNotifications(AWAIT_UPDATES_MS);
            inFlight.remove(turn);
        }
        if (failure != null) {
            // 中途失败也要落盘本轮已收到的内容（与一次性 runner 同口径）
            recordTranscript(turn.state, true, failure.getMessage());
            throw failure;
        }
        String stopReason = result == null ? "" : result.path("stopReason").asText("");
        long durationMs = System.currentTimeMillis() - startMs;
        recordTranscript(turn.state, false, null);
        log.info("[AcpConversation] 一轮结束: sessionId={} stopReason={} textLen={} durationMs={}",
                sessionId(), stopReason, turn.state.text.length(), durationMs);
        return new Turn(result, stopReason, AcpAgentRunner.mapStopReason(stopReason),
                turn.state.text.toString(), turn.state.reasoning.toString(),
                turn.state.toolCount(), durationMs);
    }

    /**
     * 运行中追加一轮 prompt（steering）· 不阻塞调用线程。
     *
     * <p>用于「会话仍在跑，用户又发了一条消息」：对端把第二条当作同一会话的新输入，
     * 第一条按其自身节奏结算。返回的 future 在第二轮结算时完成。
     */
    public CompletableFuture<Turn> steer(String text) {
        return CompletableFuture.supplyAsync(() -> prompt(text), STEER_EXEC);
    }

    /** 尽力取消当前轮（通知）；进程与连接保持可用，可继续 prompt。 */
    public void cancel() {
        client.cancel();
    }

    /** 子进程是否仍然活着（内存管道测试环境无子进程 ⇒ false）。 */
    public boolean isAlive() {
        return !closed && started != null && started.process().isAlive();
    }

    private void onUpdate(JsonNode update) {
        TurnContext turn = inFlight.peekFirst();
        if (turn == null) {
            // 没有在飞轮次（例如 session/new 阶段的 update）⇒ 丢弃，不伪造归属
            return;
        }
        AcpAgentRunner.onUpdate(update, turn.state, sink, appSessionId, turn.assistantMessageId);
    }

    private String safeAssistantId() {
        try {
            return sink.resolveAssistantMessageId(appSessionId);
        } catch (RuntimeException e) {
            log.debug("[AcpConversation] 解析 assistantMessageId 失败: {}", e.getMessage());
            return null;
        }
    }

    private void recordTranscript(AcpAgentRunner.RunState state, boolean isError, String errorText) {
        AcpAgentRunner.recordTranscript(appSessionId, agentId, description, def, state,
                isError, errorText, spec.cwd());
    }

    /**
     * 收尾 · 与 {@link AcpAgentRunner#run} 同序：关 stdin → 宽限 → 杀树，再关传输。
     * 幂等。
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (started != null) {
            AcpProcess.quiesce(started.process(), AcpAgentRunner.EOF_GRACE_MS);
            started.awaitStderr(1_500L);
        }
        try {
            transport.close();
        } catch (RuntimeException ignore) {
            // 已关闭
        }
        log.info("[AcpConversation] 已收尾: sessionId={}", sessionId());
    }

    /** 当前轮的累积状态 + 该轮实时事件挂载的消息 id。 */
    private record TurnContext(AcpAgentRunner.RunState state, String assistantMessageId) {
    }
}