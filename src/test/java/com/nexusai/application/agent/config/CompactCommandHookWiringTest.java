package com.nexusai.application.agent.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.UserInputDispatcher;
import com.nexusai.application.agent.command.CompactCommand;
import com.nexusai.application.agent.compact.CompactConversation;
import com.nexusai.application.agent.compact.CompactConversationContext;
import com.nexusai.application.agent.compact.CompactProgressEvent;
import com.nexusai.application.agent.compact.CompactProgressState;
import com.nexusai.application.agent.compact.PartialCompactService;
import com.nexusai.application.agent.compact.PreCompactBlockedException;
import com.nexusai.application.agent.compact.ReactiveCompactor;
import com.nexusai.application.agent.compact.StreamCompactSummary;
import com.nexusai.application.agent.lsp.LspManager;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.hook.CommandHook;
import com.nexusai.application.agent.permission.hook.CommandHookExecutor;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookMatcherEngine;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.permission.hook.HooksConfigSnapshot;
import com.nexusai.application.agent.permission.hook.HooksSettings;
import com.nexusai.application.agent.permission.source.PermissionRuleValueParser;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.domain.session.MessageService;
import com.nexusai.domain.session.SessionService;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.PartialCompactRequest;
import com.nexusai.model.session.dto.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ContextAnnotationAutowireCandidateResolver;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 生产装配实证：ToolRegistrationConfig 经真实 Spring @Autowired 复用同一 HookRegistry bean，
 * 覆盖实际 compactCommandRegistration handler（标准 + reactive-only）、双 owner、无 hook 与 parent abort。
 */
@DisplayName("ToolRegistrationConfig /compact PreCompact HookRegistry 生产接线")
class CompactCommandHookWiringTest {

    private static final boolean WINDOWS =
        System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final String OWNER_A = "sess-manual-owner-a";
    private static final String OWNER_B = "sess-manual-owner-b";

    @AfterEach
    void cleanup() {
        CompactProgressState.removeSessionAbort(OWNER_A);
        CompactProgressState.removeSessionAbort(OWNER_B);
    }

    private static List<ChatMessageDto> historyFor(String sessionId) {
        OffsetDateTime t = OffsetDateTime.parse("2026-12-03T02:10:00+08:00");
        List<ChatMessageDto> list = new ArrayList<>();
        list.add(new ChatMessageDto("m-u1", sessionId, Role.user, "user",
            "manual-payload-u1-" + sessionId, null, List.of(), FinishReason.stop, 1200, null, "刚刚",
            t, null, null, null, List.of(), List.of(), null, false, false));
        list.add(new ChatMessageDto("m-a1", sessionId, Role.assistant, "assistant",
            "manual-payload-a1-" + sessionId, null, List.of(), FinishReason.stop, 1500, 220, "刚刚",
            t.plusSeconds(3), null, null, null, List.of(), List.of(), null, false, false));
        list.add(new ChatMessageDto("m-u2", sessionId, Role.user, "user",
            "manual-payload-u2-" + sessionId, null, List.of(), FinishReason.stop, 1800, null, "刚刚",
            t.plusSeconds(6), null, null, null, List.of(), List.of(), null, false, false));
        list.add(new ChatMessageDto("m-a2", sessionId, Role.assistant, "assistant",
            "manual-payload-a2-" + sessionId, null, List.of(), FinishReason.stop, 2100, 320, "刚刚",
            t.plusSeconds(9), null, null, null, List.of(), List.of(), null, false, false));
        return list;
    }

    private static StreamCompactSummary countingStreamCompactSummary(AtomicInteger providerCalls) {
        LlmProvider mockProvider = mock(LlmProvider.class);
        doAnswer(inv -> {
            providerCalls.incrementAndGet();
            @SuppressWarnings("unchecked")
            Consumer<String> onChunk = inv.getArgument(9);
            @SuppressWarnings("unchecked")
            Consumer<AssistantMessage> onMsg = inv.getArgument(10);
            Runnable onComplete = inv.getArgument(16);
            String summaryText = "<summary>manual-summary-ok</summary>";
            onChunk.accept(summaryText);
            if (onMsg != null) {
                onMsg.accept(new AssistantMessage(summaryText, "stop", List.of()));
            }
            onComplete.run();
            return null;
        }).when(mockProvider).stream(
            any(), anyString(), anyList(), anyList(), any(), any(), any(), any(), any(),
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        return new StreamCompactSummary(
            () -> mockProvider,
            () -> "claude-sonnet-4-5",
            ProviderConfig::empty,
            null, null, false, false, false,
            s -> { }, m -> { }, n -> { });
    }

    private static CommandHook osHook(String psScript, String shScript) {
        return new CommandHook(
            WINDOWS ? psScript : shScript,
            null,
            WINDOWS ? "powershell" : "bash",
            15,
            null, null, null, null);
    }

    private static void armCommandExecution(HookRegistry registry, List<CommandHook> hooks) {
        registry.setHookMatcherEngine(new HookMatcherEngine(
            new HooksConfigSnapshot(new HooksSettings()), new PermissionRuleValueParser()));
        registry.setCommandHookExecutor(new CommandHookExecutor());
        registry.registerRegisteredHookMatcher(
            HookEventType.PRE_COMPACT, "", null, null, null, null, hooks);
    }

    private static AgentState liveOwnerState(String sessionId, List<ChatMessageDto> history, AbortController abort) {
        AgentState state = new AgentState("sys-" + sessionId, sessionId, null);
        state.setCurrentModel("claude-sonnet-4-5");
        state.setCurrentToolUseContext(ToolUseContext.of(
            "main", sessionId, PermissionMode.DEFAULT, List.of(), "",
            abort != null ? abort : new AbortController()));
        for (ChatMessageDto m : history) {
            state.appendMessage(m);
        }
        return state;
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private record SpringHarness(
        GenericApplicationContext springCtx,
        HookRegistry hookRegistry,
        ToolRegistrationConfig config,
        PartialCompactService partialService,
        UserInputDispatcher dispatcher,
        SessionAgentStateRegistry stateRegistry,
        StreamCompactSummary summary,
        MessageService messageService,
        List<JsonNode> sentEvents,
        AtomicInteger providerCalls,
        AtomicInteger persistCalls
    ) implements AutoCloseable {
        @Override
        public void close() {
            springCtx.close();
        }
    }

    private static SpringHarness bootSpringHarness(
            AgentState stateA,
            AgentState stateB,
            ReactiveCompactor reactiveCompactor,
            Consumer<JsonNode> onWsEvent) {
        AtomicInteger providerCalls = new AtomicInteger();
        AtomicInteger persistCalls = new AtomicInteger();
        List<JsonNode> sentEvents = new CopyOnWriteArrayList<>();

        MessageService messageService = mock(MessageService.class);
        when(messageService.listForResume(OWNER_A)).thenReturn(stateA.rawMessages());
        when(messageService.appendPostCompactMessages(anyString(), anyList())).thenAnswer(inv -> {
            persistCalls.incrementAndGet();
            return inv.getArgument(1);
        });

        SessionService sessionService = mock(SessionService.class);
        StreamCompactSummary summary = countingStreamCompactSummary(providerCalls);
        SessionAgentStateRegistry stateRegistry = new SessionAgentStateRegistry();
        stateRegistry.register(OWNER_A, stateA);
        if (stateB != null) {
            stateRegistry.register(OWNER_B, stateB);
        }

        SimpMessagingTemplate wsTemplate = mock(SimpMessagingTemplate.class);
        doAnswer(inv -> {
            Object payload = inv.getArgument(1);
            if (payload instanceof JsonNode node) {
                sentEvents.add(node);
                if (onWsEvent != null) {
                    onWsEvent.accept(node);
                }
            }
            return null;
        }).when(wsTemplate).convertAndSend(anyString(), any(Object.class));

        // 真实轻量 Spring 容器：同一容器内由 AutowiredAnnotationBeanPostProcessor 注入同一 HookRegistry 单例
        GenericApplicationContext springCtx = new GenericApplicationContext();
        springCtx.getDefaultListableBeanFactory().setAutowireCandidateResolver(
            new ContextAnnotationAutowireCandidateResolver());
        springCtx.registerBean(PropertySourcesPlaceholderConfigurer.class);
        springCtx.registerBean(AutowiredAnnotationBeanPostProcessor.class);
        springCtx.getBeanFactory().registerSingleton("lspManager", mock(LspManager.class));
        springCtx.getBeanFactory().registerSingleton("messageService", messageService);
        springCtx.getBeanFactory().registerSingleton("sessionService", sessionService);
        springCtx.getBeanFactory().registerSingleton("streamCompactSummary", summary);
        springCtx.getBeanFactory().registerSingleton("sessionAgentStateRegistry", stateRegistry);
        springCtx.getBeanFactory().registerSingleton("wsTemplate", wsTemplate);
        springCtx.registerBean(HookRegistry.class);
        springCtx.registerBean(PartialCompactService.class);
        springCtx.registerBean(ToolRegistrationConfig.class);
        springCtx.refresh();

        HookRegistry hookRegistry = springCtx.getBean(HookRegistry.class);
        ToolRegistrationConfig config = springCtx.getBean(ToolRegistrationConfig.class);
        PartialCompactService partialService = springCtx.getBean(PartialCompactService.class);
        UserInputDispatcher dispatcher = new UserInputDispatcher();
        LlmProviderFactory providerFactory = mock(LlmProviderFactory.class);

        config.compactCommandRegistration(
            dispatcher, stateRegistry, reactiveCompactor, summary,
            null, null, null, providerFactory,
            null, null, null, null, null, null, messageService);

        return new SpringHarness(springCtx, hookRegistry, config, partialService, dispatcher,
            stateRegistry, summary, messageService, sentEvents, providerCalls, persistCalls);
    }

    @Test
    @DisplayName("同一轻量 Spring 容器装配：PartialCompactService 与 ToolRegistrationConfig 复用唯一生产 HookRegistry bean")
    void springContainerSharesSingleHookRegistryAcrossPartialAndManual() {
        assertThat(HookRegistry.class.isAnnotationPresent(Component.class)).isTrue();
        assertThat(PartialCompactService.class.isAnnotationPresent(Service.class)).isTrue();
        assertThat(ToolRegistrationConfig.class.isAnnotationPresent(Configuration.class)).isTrue();

        AgentState stateA = liveOwnerState(OWNER_A, historyFor(OWNER_A), null);
        AtomicInteger hookCalls = new AtomicInteger();

        try (SpringHarness h = bootSpringHarness(stateA, null, null, null)) {
            // refresh 之后向容器唯一 HookRegistry bean 注册阻断 hook，证明双方共享同一实例而非各自 new HookRegistry()
            GenericHook.HookResult blocked = CommandHookExecutor.toHookResult(
                new CommandHookExecutor.CommandHookResult("", "shared-bean-policy", "shared-bean-policy", 2, false, false),
                "shared.sh", "shared", "PreCompact", null, "PreCompact", 5L);
            h.hookRegistry().register("shared-guard", ev -> {
                if (ev.type() == HookEventType.PRE_COMPACT) {
                    hookCalls.incrementAndGet();
                    return blocked;
                }
                return null;
            }, HookEventType.PRE_COMPACT);

            // 1) PartialCompactService 命中同一 bean
            assertThatThrownBy(() -> h.partialService().partialCompact(
                    OWNER_A, new PartialCompactRequest("m-u2", PartialCompactRequest.Direction.FROM, null)))
                .isInstanceOf(PreCompactBlockedException.class)
                .hasMessageContaining("shared-bean-policy");

            // 2) ToolRegistrationConfig /compact handler 命中同一 bean
            UserInputDispatcher.LocalCommandResult r = h.dispatcher().dispatchResult("/compact", OWNER_A, null);
            assertThat(r).isNotNull();
            assertThat(r.value()).contains(PreCompactBlockedException.PREFIX).contains("shared-bean-policy");
            assertThat(hookCalls.get()).isEqualTo(2);
            assertThat(h.providerCalls().get()).isZero();
            assertThat(h.persistCalls().get()).isZero();
        }
    }

    @Test
    @DisplayName("实际 compactCommandRegistration handler（标准路径）经真实 OS exit2 脚本阻断：Provider/persist/CompactStart=0")
    void compactCommandRegistrationHandler_standardPath_realExit2ScriptBlocks() {
        List<ChatMessageDto> history = historyFor(OWNER_A);
        List<ChatMessageDto> snapshot = new ArrayList<>(history);
        AgentState stateA = liveOwnerState(OWNER_A, history, null);
        AtomicInteger hookCalls = new AtomicInteger();
        List<String> observedOwners = new CopyOnWriteArrayList<>();

        try (SpringHarness h = bootSpringHarness(stateA, null, null, null)) {
            CommandHook exit2Hook = osHook(
                "Write-Host -NoNewline ''; [Console]::Error.WriteLine('manual-std-block-reason'); exit 2",
                "echo 'manual-std-block-reason' >&2; exit 2");
            armCommandExecution(h.hookRegistry(), List.of(exit2Hook));
            h.hookRegistry().register("observer", ev -> {
                if (ev.type() == HookEventType.PRE_COMPACT) {
                    hookCalls.incrementAndGet();
                    observedOwners.add(ev.sessionId());
                }
                return GenericHook.HookResult.proceed();
            }, HookEventType.PRE_COMPACT);

            UserInputDispatcher.LocalCommandResult result =
                h.dispatcher().dispatchResult("/compact focus-sql", OWNER_A, null);

            assertThat(h.providerCalls().get()).as("标准路径阻断后 Provider=0").isZero();
            assertThat(h.persistCalls().get()).as("标准路径阻断后 persist=0").isZero();
            assertThat(result).isNotNull();
            assertThat(result.value()).contains(PreCompactBlockedException.PREFIX);
            assertThat(countOccurrences(result.value(), PreCompactBlockedException.PREFIX))
                .as("无重复 PreCompactBlockedException.PREFIX").isEqualTo(1);
            assertThat(result.value()).contains("manual-std-block-reason");
            assertThat(result.value()).doesNotContain(CompactCommand.ERROR_PREFIX);
            assertThat(result.value()).doesNotContain("[[");

            assertThat(hookCalls.get()).isEqualTo(1);
            assertThat(observedOwners).containsExactly(OWNER_A);
            verify(h.messageService(), never()).appendPostCompactMessages(anyString(), anyList());

            assertThat(h.sentEvents()).anyMatch(n -> "hooks_start".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).anyMatch(n -> "compact_end".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).noneMatch(n -> "compact_start".equals(n.path("type").asText()));
            assertThat(stateA.rawMessages()).as("原历史不变").isEqualTo(snapshot);

            // 同 Spring 装配 config 直接校验通知数：仅 1 条 warning，无重复 error 通知
            List<CompactConversation.CompactionNotification> notifs = new ArrayList<>();
            CompactCommand.CompactCommandContext cmdCtx = h.config().buildCompactCommandContext(
                history, OWNER_A, null, "claude-sonnet-4-5", null, h.summary(), null,
                stateA.currentToolUseContext(), null, null, null, null, false, null,
                new AbortController(), ev -> { }, null);
            CompactConversationContext produced = cmdCtx.compactConversationContextSupplier().get();
            assertThat(produced.getHookRegistry()).isSameAs(h.hookRegistry());
            assertThat(produced.getSessionId()).isEqualTo(OWNER_A);
            assertThat(produced.getToolUseContext()).isSameAs(stateA.currentToolUseContext());
            CompactCommand.CompactCommandContext notifCtx = new CompactCommand.CompactCommandContext(
                cmdCtx.messages(), cmdCtx.sessionId(), cmdCtx.agentId(), cmdCtx.querySource(),
                cmdCtx.verbose(), cmdCtx.abortController(), cmdCtx.sessionMemoryService(),
                cmdCtx.microCompactor(), cmdCtx.reactiveCompactor(),
                () -> cmdCtx.compactConversationContextSupplier().get().setNotification(notifs::add),
                cmdCtx.notifyCompaction(), cmdCtx.clearUserContextCache(), cmdCtx.toolUseContext(),
                cmdCtx.sysPromptCtxProvider(), cmdCtx.defaultSysPromptAssemble(),
                cmdCtx.customSystemPrompt(), cmdCtx.appendSystemPrompt(),
                cmdCtx.useGlobalCacheScope(), cmdCtx.promptCacheBreakDetectionGate(),
                cmdCtx.warningPushContext(), cmdCtx.progressSink());
            assertThatThrownBy(() -> CompactCommand.call("focus", notifCtx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasCauseInstanceOf(PreCompactBlockedException.class)
                .hasMessageStartingWith(PreCompactBlockedException.PREFIX)
                .hasMessageNotContaining(CompactCommand.ERROR_PREFIX);
            assertThat(notifs).hasSize(1);
            assertThat(notifs.get(0).key()).isEqualTo("compaction-blocked-by-hook");
            assertThat(notifs.get(0).color()).isEqualTo("warning");
            assertThat(h.providerCalls().get()).isZero();
        }
    }

    @Test
    @DisplayName("实际 compactCommandRegistration handler（reactive-only 路径）经真实 OS exit2 脚本阻断")
    void compactCommandRegistrationHandler_reactiveOnlyPath_realExit2ScriptBlocks() {
        List<ChatMessageDto> history = historyFor(OWNER_A);
        List<ChatMessageDto> snapshot = new ArrayList<>(history);
        AgentState stateA = liveOwnerState(OWNER_A, history, null);
        AtomicInteger hookCalls = new AtomicInteger();
        AtomicInteger reactiveEntryCalls = new AtomicInteger();

        ReactiveCompactor reactiveOnly = new ReactiveCompactor(msgs -> 1000) {
            @Override
            public boolean isReactiveOnlyMode() {
                return true;
            }

            @Override
            public ReactiveCompactOutcome reactiveCompactOnPromptTooLong(
                    List<ChatMessageDto> messages, CompactConversationContext ccCtx, String customInstructions) {
                reactiveEntryCalls.incrementAndGet();
                return super.reactiveCompactOnPromptTooLong(messages, ccCtx, customInstructions);
            }
        };

        try (SpringHarness h = bootSpringHarness(stateA, null, reactiveOnly, null)) {
            CommandHook exit2Hook = osHook(
                "Write-Host -NoNewline ''; [Console]::Error.WriteLine('manual-reactive-block-reason'); exit 2",
                "echo 'manual-reactive-block-reason' >&2; exit 2");
            armCommandExecution(h.hookRegistry(), List.of(exit2Hook));
            h.hookRegistry().register("observer", ev -> {
                if (ev.type() == HookEventType.PRE_COMPACT) {
                    hookCalls.incrementAndGet();
                }
                return GenericHook.HookResult.proceed();
            }, HookEventType.PRE_COMPACT);

            UserInputDispatcher.LocalCommandResult result =
                h.dispatcher().dispatchResult("/compact", OWNER_A, null);

            assertThat(h.providerCalls().get()).as("reactive-only 阻断后 Provider=0").isZero();
            assertThat(h.persistCalls().get()).as("reactive-only 阻断后 persist=0").isZero();
            assertThat(reactiveEntryCalls.get()).as("reactive-only 阻断后不得进入 reactiveCompactOnPromptTooLong").isZero();
            assertThat(result).isNotNull();
            assertThat(result.value()).contains(PreCompactBlockedException.PREFIX);
            assertThat(countOccurrences(result.value(), PreCompactBlockedException.PREFIX)).isEqualTo(1);
            assertThat(result.value()).contains("manual-reactive-block-reason");
            assertThat(result.value()).doesNotContain(CompactCommand.ERROR_PREFIX);
            assertThat(result.value()).doesNotContain("[[");

            assertThat(hookCalls.get()).isEqualTo(1);
            assertThat(h.sentEvents()).anyMatch(n -> "hooks_start".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).anyMatch(n -> "compact_end".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).noneMatch(n -> "compact_start".equals(n.path("type").asText()));
            assertThat(stateA.rawMessages()).isEqualTo(snapshot);
        }
    }

    @Test
    @DisplayName("双 owner 共享同一 HookRegistry bean：/compact 仅阻断 A、放行 B，无跨会话串台")
    void dualOwnerSessions_sharedSingletonRegistry_onlyBlocksOwnerA() {
        List<ChatMessageDto> historyA = historyFor(OWNER_A);
        List<ChatMessageDto> snapA = new ArrayList<>(historyA);
        AgentState stateA = liveOwnerState(OWNER_A, historyA, null);
        AgentState stateB = liveOwnerState(OWNER_B, historyFor(OWNER_B), null);
        List<String> observedOwners = new CopyOnWriteArrayList<>();

        try (SpringHarness h = bootSpringHarness(stateA, stateB, null, null)) {
            CommandHook perOwnerScript = osHook(
                "$j = [Console]::In.ReadToEnd() | ConvertFrom-Json; "
                    + "if ($j.session_id -eq '" + OWNER_A + "') { "
                    + "[Console]::Error.WriteLine('owner-a-manual-locked'); exit 2 } else { exit 0 }",
                "input=$(cat); if echo \"$input\" | grep -q '" + OWNER_A + "'; then "
                    + "echo 'owner-a-manual-locked' >&2; exit 2; else exit 0; fi");
            armCommandExecution(h.hookRegistry(), List.of(perOwnerScript));
            h.hookRegistry().register("owner-observer", ev -> {
                if (ev.type() == HookEventType.PRE_COMPACT) {
                    observedOwners.add(ev.sessionId());
                }
                return GenericHook.HookResult.proceed();
            }, HookEventType.PRE_COMPACT);

            UserInputDispatcher.LocalCommandResult resA = h.dispatcher().dispatchResult("/compact", OWNER_A, null);
            assertThat(resA.value()).contains(PreCompactBlockedException.PREFIX).contains("owner-a-manual-locked");
            assertThat(h.providerCalls().get()).isZero();
            assertThat(h.persistCalls().get()).isZero();
            assertThat(stateA.rawMessages()).isEqualTo(snapA);

            UserInputDispatcher.LocalCommandResult resB = h.dispatcher().dispatchResult("/compact", OWNER_B, null);
            assertThat(resB.value()).doesNotContain(PreCompactBlockedException.PREFIX);
            assertThat(resB.value()).contains("Compacted");
            assertThat(h.providerCalls().get()).isEqualTo(1);
            assertThat(h.persistCalls().get()).isEqualTo(1);
            assertThat(observedOwners).containsExactly(OWNER_A, OWNER_B);
        }
    }

    @Test
    @DisplayName("空 HookRegistry 正常无 hook 路径不退化：标准与 reactive-only 均正常完成压缩")
    void emptyHookRegistry_standardAndReactiveOnlySucceed() {
        AgentState stateStd = liveOwnerState(OWNER_A, historyFor(OWNER_A), null);
        try (SpringHarness h = bootSpringHarness(stateStd, null, null, null)) {
            UserInputDispatcher.LocalCommandResult res = h.dispatcher().dispatchResult("/compact", OWNER_A, null);
            assertThat(res.value()).contains("Compacted").doesNotContain(PreCompactBlockedException.PREFIX);
            assertThat(h.providerCalls().get()).isEqualTo(1);
            assertThat(h.persistCalls().get()).isEqualTo(1);
            assertThat(h.sentEvents()).anyMatch(n -> "compact_start".equals(n.path("type").asText()));
        }

        AgentState stateReactive = liveOwnerState(OWNER_B, historyFor(OWNER_B), null);
        AtomicInteger reactiveEntryCalls = new AtomicInteger();
        ReactiveCompactor reactiveOnly = new ReactiveCompactor(msgs -> 1000) {
            @Override
            public boolean isReactiveOnlyMode() {
                return true;
            }

            @Override
            public ReactiveCompactOutcome reactiveCompactOnPromptTooLong(
                    List<ChatMessageDto> messages, CompactConversationContext ccCtx, String customInstructions) {
                reactiveEntryCalls.incrementAndGet();
                return super.reactiveCompactOnPromptTooLong(messages, ccCtx, customInstructions);
            }
        };
        try (SpringHarness h = bootSpringHarness(liveOwnerState(OWNER_A, historyFor(OWNER_A), null),
                stateReactive, reactiveOnly, null)) {
            UserInputDispatcher.LocalCommandResult res = h.dispatcher().dispatchResult("/compact", OWNER_B, null);
            assertThat(res.value()).contains("Compacted").doesNotContain(PreCompactBlockedException.PREFIX);
            assertThat(reactiveEntryCalls.get()).as("必须真正走 reactive-only 分支").isEqualTo(1);
            assertThat(h.providerCalls().get()).isEqualTo(1);
            assertThat(h.persistCalls().get()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("parent abort 不退化：PreCompact hooks 整批跳过，翻译为 Compaction canceled. 且 Provider/persist=0")
    void parentAbortBeforePreCompact_skipsHooksAndTranslatesToCompactionCanceled() {
        AbortController preAborted = new AbortController();
        preAborted.abort("parent_cancelled");
        AgentState stateA = liveOwnerState(OWNER_A, historyFor(OWNER_A), preAborted);
        AtomicInteger hookCalls = new AtomicInteger();

        try (SpringHarness h = bootSpringHarness(stateA, null, null, null)) {
            GenericHook.HookResult blocked = CommandHookExecutor.toHookResult(
                new CommandHookExecutor.CommandHookResult("", "must-not-run", "must-not-run", 2, false, false),
                "guard.sh", "guard", "PreCompact", null, "PreCompact", 10L);
            h.hookRegistry().register("guard", ev -> {
                hookCalls.incrementAndGet();
                return ev.type() == HookEventType.PRE_COMPACT ? blocked : null;
            }, HookEventType.PRE_COMPACT);

            // 1) buildCompactCommandContext 携带已 abort 的父 AbortController
            List<CompactProgressEvent> events = new ArrayList<>();
            CompactCommand.CompactCommandContext cmdCtx = h.config().buildCompactCommandContext(
                stateA.rawMessages(), OWNER_A, null, "claude-sonnet-4-5",
                null, h.summary(), null, stateA.currentToolUseContext(),
                null, null, null, null, false, null,
                preAborted, events::add, null);

            assertThatThrownBy(() -> CompactCommand.call("", cmdCtx))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(CompactCommand.ERROR_COMPACTION_CANCELED);
            assertThat(hookCalls.get()).as("aborted signal 下 hooks 整批跳过").isZero();
            assertThat(h.providerCalls().get()).as("parent abort 后 Provider=0").isZero();
            assertThat(h.persistCalls().get()).as("parent abort 后 persist=0").isZero();
            assertThat(events).anyMatch(e -> e instanceof CompactProgressEvent.CompactEnd);
        }

        // 2) compactCommandRegistration handler 路径在 hooks_start 触发会话取消 + state.cancel()
        AgentState stateCancel = liveOwnerState(OWNER_B, historyFor(OWNER_B), null);
        stateCancel.cancel();
        AtomicInteger handlerHookCalls = new AtomicInteger();
        try (SpringHarness h = bootSpringHarness(liveOwnerState(OWNER_A, historyFor(OWNER_A), null),
                stateCancel, null, node -> {
                    if ("hooks_start".equals(node.path("type").asText())) {
                        CompactProgressState.abortForSession(OWNER_B);
                    }
                })) {
            GenericHook.HookResult blocked = CommandHookExecutor.toHookResult(
                new CommandHookExecutor.CommandHookResult("", "must-not-run", "must-not-run", 2, false, false),
                "guard.sh", "guard", "PreCompact", null, "PreCompact", 10L);
            h.hookRegistry().register("guard", ev -> {
                handlerHookCalls.incrementAndGet();
                return ev.type() == HookEventType.PRE_COMPACT ? blocked : null;
            }, HookEventType.PRE_COMPACT);

            UserInputDispatcher.LocalCommandResult r = h.dispatcher().dispatchResult("/compact", OWNER_B, null);
            assertThat(r.value()).contains(CompactCommand.ERROR_COMPACTION_CANCELED);
            assertThat(r.value()).doesNotContain(PreCompactBlockedException.PREFIX);
            assertThat(handlerHookCalls.get()).isZero();
            assertThat(h.providerCalls().get()).isZero();
            assertThat(h.persistCalls().get()).isZero();
        }
    }
}
