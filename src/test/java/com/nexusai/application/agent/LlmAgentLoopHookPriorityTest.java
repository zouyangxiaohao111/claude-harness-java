package com.nexusai.application.agent;

import com.nexusai.application.agent.attachment.AttachmentMessageDto;
import com.nexusai.application.agent.hook.CollapseHookSummaries;
import com.nexusai.application.agent.loop.AgentLoopContext;
import com.nexusai.application.agent.loop.FeatureFlags;
import com.nexusai.application.agent.loop.LoopDeps;
import com.nexusai.application.agent.loop.QueryParams;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.hook.CommandHookExecutor;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookEvent;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.query.QueryConfig;
import com.nexusai.application.agent.query.TokenBudgetChecker;
import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.tasks.Task;
import com.nexusai.application.agent.tasks.TaskService;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * [fix-hooks] LlmAgentLoop 轮末 hook 消费优先级 + 多会话隔离回归。
 *
 * <p>对齐 CC 2.1.334 exe=366606800 / exe=366783316：
 * <ul>
 *   <li>Stop 批次同时含 exit 2 blockingError 与 continue:false → preventContinuation 恒胜出，
 *       返回 STOP_HOOK_PREVENTED、provider 只调 1 次、不重入；</li>
 *   <li>单 hook 同时返回 continue:false 与 decision:block → 同上停轮不重入；</li>
 *   <li>teammate TaskCompleted / TeammateIdle 单 hook 同时含 preventContinuation + blockingError →
 *       停轮不重入（不再因 blockingError!=null 忽略 preventContinuation）；</li>
 *   <li>JVM 多会话隔离：不同 sessionId 各自执行 Stop hook，preventContinuation/blockingError 互不串扰。</li>
 * </ul>
 */
@DisplayName("[fix-hooks] LlmAgentLoop 轮末 preventContinuation 优先于 blockingError + 多会话隔离")
class LlmAgentLoopHookPriorityTest {

    @Test
    @DisplayName("主会话：Stop 批次同时含 exit 2 与 continue:false → STOP_HOOK_PREVENTED，provider 只调 1 次不重入")
    void mainSession_stopBatchExit2AndContinueFalse_stopsWithoutReentry() {
        AtomicInteger providerCalls = new AtomicInteger(0);
        LlmProviderFactory factory = mockProviderFactory(providerCalls, 100L);

        // 真实经 CommandHookExecutor.toHookResult 产出两个结果，经真实 HookRegistry 聚合
        GenericHook.HookResult exit2Result = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult("", "lint failed", "lint failed", 2, false, false),
            "lint.sh", "lint", "Stop", null, "Stop", 10L);
        GenericHook.HookResult continueFalseResult = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult("{\"continue\":false,\"stopReason\":\"halt-now\"}", "", "", 0, false, false),
            "halt.sh", "halt", "Stop", null, "Stop", 5L);

        HookRegistry hookRegistry = new HookRegistry();
        hookRegistry.register("lint-exit2", ev -> ev.type() == HookEventType.STOP ? exit2Result : null);
        hookRegistry.register("halt-continue-false", ev -> ev.type() == HookEventType.STOP ? continueFalseResult : null);

        AgentState state = runMainLoop("sess-stop-batch", hookRegistry, factory);

        assertThat(state.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(providerCalls.get())
            .as("preventContinuation 胜出时必须直接停当前轮，不得重入再次调用 provider")
            .isEqualTo(1);
    }

    @Test
    @DisplayName("主会话：单 hook {\"continue\":false,\"decision\":\"block\"} → STOP_HOOK_PREVENTED，不重入")
    void mainSession_singleHookContinueFalseAndDecisionBlock_stopsWithoutReentry() {
        AtomicInteger providerCalls = new AtomicInteger(0);
        LlmProviderFactory factory = mockProviderFactory(providerCalls, 100L);

        GenericHook.HookResult combined = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult(
                "{\"continue\":false,\"decision\":\"block\",\"reason\":\"must fix\",\"stopReason\":\"user-stop\"}",
                "", "", 0, false, false),
            "combo.sh", "combo", "Stop", null, "Stop", 8L);
        assertThat(combined.preventContinuation()).isTrue();
        assertThat(combined.blockingError()).isNotNull();

        // 真实 HookRegistry（不用 mock 业务链）：双置结果必须经真实 executeStopHooksCollecting 聚合
        HookRegistry hookRegistry = new HookRegistry();
        hookRegistry.register("single-combo",
            ev -> ev.type() == HookEventType.STOP ? combined : null);

        AgentState state = runMainLoop("sess-stop-combo", hookRegistry, factory);

        assertThat(state.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(providerCalls.get())
            .as("单 hook 同时返回 continue:false 与 decision:block 时必须停轮不重入")
            .isEqualTo(1);
        // 真实 collector 必须把「preventContinuation + blockingError 共存」累计为 preventedContinuation=true
        assertThat(state.stopHookSummaries().stream()
            .anyMatch(m -> m.preventedContinuation()
                && m.hookErrors().contains("must fix")
                && "user-stop".equals(m.stopReason())))
            .as("真实 HookRegistry 汇总必须标记 preventedContinuation=true（不得因 blockingError 丢标志）")
            .isTrue();
    }

    @Test
    @DisplayName("主会话：单 hook exit 2 + JSON {\"continue\":false} → STOP_HOOK_PREVENTED，不重入安全阀")
    void mainSession_singleHookExit2JsonContinueFalse_stopsWithoutReentry() {
        AtomicInteger providerCalls = new AtomicInteger(0);
        LlmProviderFactory factory = mockProviderFactory(providerCalls, 100L);

        // 生产路径：exit 2 + 合法 JSON {"continue":false} → HookOutputParser 用 stderr 合成
        // blockingError，同时保留 preventContinuation=true（双置）
        GenericHook.HookResult combined = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult(
                "{\"continue\":false,\"stopReason\":\"halt-exit2\"}",
                "stderr blocking detail", "", 2, false, false),
            "combo-exit2.sh", "combo-exit2", "Stop", null, "Stop", 8L);
        assertThat(combined.preventContinuation()).isTrue();
        assertThat(combined.blockingError()).isNotNull();
        assertThat(combined.outcome()).isEqualTo(GenericHook.HookOutcome.BLOCKING);

        HookRegistry hookRegistry = new HookRegistry();
        hookRegistry.register("single-combo-exit2",
            ev -> ev.type() == HookEventType.STOP ? combined : null);

        AgentState state = runMainLoop("sess-stop-combo-exit2", hookRegistry, factory);

        assertThat(state.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(providerCalls.get())
            .as("exit2 + continue:false 双置必须停轮，不得撞 STOP_HOOK_BLOCKING_LIMIT_EXCEEDED 安全阀")
            .isEqualTo(1);
    }

    @Test
    @DisplayName("teammate：TaskCompleted 单 hook 同时含 preventContinuation + blockingError → STOP_HOOK_PREVENTED 不重入")
    void teammate_taskCompletedPreventContinuationAndBlockingError_stopsWithoutReentry() {
        AtomicInteger providerCalls = new AtomicInteger(0);
        AgentState state = runTeammateWithCombinedHook(HookEventType.TASK_COMPLETED, providerCalls);

        assertThat(state.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(providerCalls.get())
            .as("TaskCompleted preventContinuation 必须优先于 blockingError，不重入")
            .isEqualTo(1);
        assertThat(state.attachments().stream()
            .filter(AttachmentMessageDto.class::isInstance)
            .map(AttachmentMessageDto.class::cast)
            .anyMatch(att -> "hook_stopped_continuation".equals(att.type())
                && "TaskCompleted".equals(att.hookEvent())))
            .as("必须写入 TaskCompleted hook_stopped_continuation 附件")
            .isTrue();
    }

    @Test
    @DisplayName("teammate：TeammateIdle 单 hook 同时含 preventContinuation + blockingError → STOP_HOOK_PREVENTED 不重入")
    void teammate_teammateIdlePreventContinuationAndBlockingError_stopsWithoutReentry() {
        AtomicInteger providerCalls = new AtomicInteger(0);
        AgentState state = runTeammateWithCombinedHook(HookEventType.TEAMMATE_IDLE, providerCalls);

        assertThat(state.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(providerCalls.get())
            .as("TeammateIdle preventContinuation 必须优先于 blockingError，不重入")
            .isEqualTo(1);
        assertThat(state.attachments().stream()
            .filter(AttachmentMessageDto.class::isInstance)
            .map(AttachmentMessageDto.class::cast)
            .anyMatch(att -> "hook_stopped_continuation".equals(att.type())
                && "TeammateIdle".equals(att.hookEvent())))
            .as("必须写入 TeammateIdle hook_stopped_continuation 附件")
            .isTrue();
    }

    @Test
    @DisplayName("teammate 跨会话隔离：同名 alice/同 taskId，不同 sessionId 的 TeammateIdle 结果互不串扰")
    void teammateCrossSessionIsolation_sameNameAndTaskDoNotLeakBetweenSessions() {
        AtomicInteger callsA = new AtomicInteger(0);
        AtomicInteger callsB = new AtomicInteger(0);
        GenericHook.HookResult combined = teammateCombinedResult(HookEventType.TEAMMATE_IDLE);

        // 共享同一个真实 HookRegistry，按 ev.sessionId() 分流；两条 AgentState 用同名 teammate alice
        // 与同一 taskId（TaskService 夹具固定 t-1/alice），验证隔离只靠 sessionId 而非名字/任务
        HookRegistry sharedRegistry = new HookRegistry();
        sharedRegistry.register("tm-per-session", ev -> {
            if (ev.type() != HookEventType.TEAMMATE_IDLE) {
                return null;
            }
            return "sess-tm-iso-A".equals(ev.sessionId()) ? combined : GenericHook.HookResult.proceed();
        });

        AgentState stateA = runTeammate("sess-tm-iso-A", sharedRegistry, callsA);
        AgentState stateB = runTeammate("sess-tm-iso-B", sharedRegistry, callsB);

        assertThat(stateA.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(callsA.get()).isEqualTo(1);
        assertThat(stateA.attachments().stream()
            .filter(AttachmentMessageDto.class::isInstance)
            .map(AttachmentMessageDto.class::cast)
            .anyMatch(att -> "hook_stopped_continuation".equals(att.type())
                && "TeammateIdle".equals(att.hookEvent())))
            .as("会话 A 必须写入自己的 TeammateIdle hook_stopped_continuation 附件")
            .isTrue();

        assertThat(stateB.exitReason()).isNotEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(callsB.get())
            .as("会话 B proceed() 正常结束，不得受会话 A 的 preventContinuation 污染")
            .isEqualTo(1);
        assertThat(stateB.attachments().stream()
            .filter(AttachmentMessageDto.class::isInstance)
            .map(AttachmentMessageDto.class::cast)
            .noneMatch(att -> "hook_stopped_continuation".equals(att.type())))
            .as("会话 B 不得出现会话 A 的 hook_stopped_continuation 附件")
            .isTrue();
    }

    @Test
    @DisplayName("跨会话隔离：不同 sessionId 各自执行 Stop hook，preventContinuation 与 blockingError 互不串扰")
    void crossSessionIsolation_stopHookOutcomesDoNotLeakBetweenSessions() {
        AtomicInteger callsA = new AtomicInteger(0);
        AtomicInteger callsB = new AtomicInteger(0);
        LlmProviderFactory factoryA = mockProviderFactory(callsA, 100L);
        LlmProviderFactory factoryB = mockProviderFactory(callsB, 100L);

        AtomicInteger sessBStopCount = new AtomicInteger(0);
        // 会话 A：单 hook 双置（continue:false + decision:block）→ 必须由真实 collector 判停轮
        GenericHook.HookResult comboA = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult(
                "{\"continue\":false,\"decision\":\"block\",\"reason\":\"fix-A\",\"stopReason\":\"stop-A\"}",
                "", "", 0, false, false),
            "stopA.sh", "stopA", "Stop", null, "Stop", 3L);
        // 会话 B：非 JSON exit 2（仅 blockingError，preventContinuation=false）→ 首次重入、第二次放行
        GenericHook.HookResult exit2Block = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult("", "retry-B", "retry-B", 2, false, false),
            "retryB.sh", "retryB", "Stop", null, "Stop", 3L);

        // 共享同一个 JVM HookRegistry 实例，按 event.sessionId() 显式分流（无 static 当前会话槽）
        HookRegistry sharedRegistry = new HookRegistry();
        sharedRegistry.register("per-session-stop", ev -> {
            if (ev.type() != HookEventType.STOP) {
                return null;
            }
            if ("sess-iso-A".equals(ev.sessionId())) {
                return comboA;
            }
            if ("sess-iso-B".equals(ev.sessionId())) {
                // 首次 exit 2 阻断（preventContinuation=false）→ 重入；第二次放行
                return sessBStopCount.incrementAndGet() == 1 ? exit2Block : GenericHook.HookResult.proceed();
            }
            return null;
        });

        AgentState stateA = runMainLoop("sess-iso-A", sharedRegistry, factoryA);
        AgentState stateB = runMainLoop("sess-iso-B", sharedRegistry, factoryB);

        assertThat(stateA.exitReason()).isEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(callsA.get()).isEqualTo(1);

        assertThat(stateB.exitReason()).isNotEqualTo(AgentState.ExitReason.STOP_HOOK_PREVENTED);
        assertThat(callsB.get())
            .as("会话 B 的纯 exit 2 仅重入一次后正常结束，不得受会话 A 的 preventContinuation 污染")
            .isEqualTo(2);
    }

    // ────────────────────────────────────────────────────────────────────
    // Harness helpers（复用 LlmAgentLoopStopHookBlockingIsMetaTest / TeammateHookIsMetaTest 风格）
    // ────────────────────────────────────────────────────────────────────

    private static LlmProviderFactory mockProviderFactory(AtomicInteger callCounter, long outputTokens) {
        LlmProvider provider = Mockito.mock(LlmProvider.class);
        Mockito.doAnswer(inv -> {
            callCounter.incrementAndGet();
            Consumer<String> onChunk = inv.getArgument(9);
            Consumer<AssistantMessage> onMsg = inv.getArgument(10);
            Runnable onComplete = inv.getArgument(16);
            onChunk.accept("reply");
            onMsg.accept(new AssistantMessage("reply", "stop", List.of(), "", null, outputTokens));
            onComplete.run();
            return null;
        }).when(provider).stream(any(), anyString(), anyList(), anyList(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        LlmProviderFactory factory = Mockito.mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(provider);
        return factory;
    }

    private static AgentState runMainLoop(String sessionId, HookRegistry hookRegistry, LlmProviderFactory factory) {
        AgentState state = new AgentState("sys", sessionId, null);
        state.appendMessage(new ChatMessageDto(
            "m1", null, Role.user, "user", "question", null, List.of(),
            FinishReason.stop, null, null, "刚刚", OffsetDateTime.now(),
            null, null, null, List.of(), List.of()));
        TokenBudgetChecker checker = new TokenBudgetChecker();
        state.setBudgetTracker(checker.createBudgetTracker());

        AgentLoopContext ctx = new AgentLoopContext(
            Mockito.mock(ToolRegistry.class),
            hookRegistry, null, null, null, null, null, null,
            checker,
            new QueryConfig("s", new QueryConfig.Gates(false, false, false, true)),
            factory,
            null, null, null, null, null, null, null, null,
            FeatureFlags.ALL_DISABLED,
            null, null, null, null,
            null, null, null, null, null, null, null, null);
        LoopDeps deps = new LoopDeps() {
            @Override public AgentLoopContext context() { return ctx; }
            @Override public boolean isMainLoop() { return true; }
            @Override public String resolveModel() { return "test-model"; }
        };

        QueryParams rawParams = QueryParams.forLoop(
            state.rawMessages(), null,
            newTuc(sessionId).withAvailableTools(List.of(TestContexts.dummyTool("Bash"))),
            QuerySource.USER, "test-model", null, null, null, null, null,
            deps, ProviderConfig.empty());
        QueryParams callerParams = LlmAgentLoop.collectRunMaterial(rawParams.deps().context(), rawParams, state);
        assertThatCode(() -> LlmAgentLoop.queryLoop(callerParams, state, new ArrayList<>()))
            .doesNotThrowAnyException();
        return state;
    }

    private static AgentState runTeammateWithCombinedHook(HookEventType targetEvent, AtomicInteger providerCalls) {
        GenericHook.HookResult combined = teammateCombinedResult(targetEvent);
        assertThat(combined.preventContinuation()).isTrue();
        assertThat(combined.blockingError()).isNotNull();

        // 真实 HookRegistry（不用 mock）：teammate 段 TaskCompleted 走 2 参 executeEventAll、
        // TeammateIdle 走 1 参 executeEventAll，programmatic hook 注册方式需真实执行
        HookRegistry hookRegistry = new HookRegistry();
        hookRegistry.register("tm-combo", ev -> ev.type() == targetEvent ? combined : null);

        return runTeammate("sess-tm-" + targetEvent.name(), hookRegistry, providerCalls);
    }

    private static GenericHook.HookResult teammateCombinedResult(HookEventType targetEvent) {
        String eventName = targetEvent == HookEventType.TASK_COMPLETED ? "TaskCompleted" : "TeammateIdle";
        return CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult(
                "{\"continue\":false,\"decision\":\"block\",\"reason\":\"still open\",\"stopReason\":\"stop-teammate\"}",
                "", "", 0, false, false),
            "tm.sh", "tm", eventName, null, eventName, 5L);
    }

    private static AgentState runTeammate(String sid, HookRegistry hookRegistry,
                                          AtomicInteger providerCalls) {
        LlmProviderFactory factory = mockProviderFactory(providerCalls, 1000L);
        AgentLoopContext.LoopSessionState sessionState = new AgentLoopContext.LoopSessionState();
        TaskService taskService = Mockito.mock(TaskService.class);
        when(taskService.listTasks(anyString())).thenReturn(List.of(
            new Task("t-1", "subject", "desc", null, "alice",
                Task.TaskStatus.IN_PROGRESS, List.of(), List.of(), Map.of())));
        sessionState.setTaskService(taskService);

        AgentState state = new AgentState("sys", sid, null);
        state.appendMessage(new ChatMessageDto(
            "m-user", null, Role.user, "user", "work", null, List.of(),
            FinishReason.stop, null, null, "刚刚", OffsetDateTime.now(),
            null, null, null, List.of(), List.of()));
        TokenBudgetChecker checker = new TokenBudgetChecker();
        state.setBudgetTracker(checker.createBudgetTracker());
        state.setTurnTokenBudget(1000);

        AgentLoopContext ctx = new AgentLoopContext(
            Mockito.mock(ToolRegistry.class),
            hookRegistry, null, null, null, null, null, null,
            checker,
            new QueryConfig("s", new QueryConfig.Gates(false, false, false, true)),
            factory,
            null, null, null, null, null, null, null, null,
            FeatureFlags.ALL_DISABLED,
            null, null, null, null,
            null, null, null, null, null, null, sessionState, null);
        LoopDeps deps = new LoopDeps() {
            @Override public AgentLoopContext context() { return ctx; }
            @Override public boolean isMainLoop() { return true; }
            @Override public String resolveModel() { return "test-model"; }
        };

        ToolUseContext tuc = newTuc(sid)
            .withTeammateIdentity(new TeammateIdentity("a1", "alice", "team1", "blue", false, "p1"))
            .withAvailableTools(List.of(TestContexts.dummyTool("Bash")));
        QueryParams rawParams = QueryParams.forLoop(
            state.rawMessages(), null, tuc,
            QuerySource.USER, "test-model", null, null, null, null, null,
            deps, ProviderConfig.empty());
        QueryParams callerParams = LlmAgentLoop.collectRunMaterial(rawParams.deps().context(), rawParams, state);
        assertThatCode(() -> LlmAgentLoop.queryLoop(callerParams, state, new ArrayList<>()))
            .doesNotThrowAnyException();
        return state;
    }

    private static ToolUseContext newTuc(String sessionId) {
        return new ToolUseContext(
            AgentContext.createAgentId(), sessionId, PermissionMode.DEFAULT,
            Map.of(), List.of(), null, AbortController.NOOP, List.of(), null, PermissionMode.DEFAULT,
            Map.of(), false, null, null, null, Map.of(), p -> {},
            null, null, null, null,
            null, null, null, null, null, null, null, null, null, null);
    }
}
