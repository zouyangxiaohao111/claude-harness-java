package com.nexusai.application.agent.compact;

import com.fasterxml.jackson.databind.JsonNode;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.SessionAgentStateRegistry;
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
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.PartialCompactRequest;
import com.nexusai.model.session.dto.PartialCompactResponse;
import com.nexusai.model.session.dto.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor;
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
 * 生产装配实证：PartialCompactService 经真实 Spring @Autowired 复用同一 HookRegistry bean，
 * 在 partialCompact 真实入口经 CommandHookExecutor exit 2 脚本阻断 PreCompact。
 */
@DisplayName("PartialCompactService PreCompact HookRegistry 生产接线")
class PartialCompactServiceHookWiringTest {

    private static final boolean WINDOWS =
        System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final String OWNER_A = "sess-partial-owner-a";
    private static final String OWNER_B = "sess-partial-owner-b";

    @AfterEach
    void cleanup() {
        CompactProgressState.removeSessionAbort(OWNER_A);
        CompactProgressState.removeSessionAbort(OWNER_B);
    }

    private static List<ChatMessageDto> historyFor(String sessionId) {
        OffsetDateTime t = OffsetDateTime.parse("2026-12-03T02:00:00+08:00");
        List<ChatMessageDto> list = new ArrayList<>();
        list.add(new ChatMessageDto("u0", sessionId, Role.user, "user",
            "payload-u0-" + sessionId, null, List.of(), FinishReason.stop, 1200, null, "刚刚",
            t, null, null, null, List.of(), List.of(), null, false, false));
        list.add(new ChatMessageDto("a0", sessionId, Role.assistant, "assistant",
            "payload-a0-" + sessionId, null, List.of(), FinishReason.stop, 1500, 200, "刚刚",
            t.plusSeconds(2), null, null, null, List.of(), List.of(), null, false, false));
        list.add(new ChatMessageDto("u1", sessionId, Role.user, "user",
            "payload-u1-" + sessionId, null, List.of(), FinishReason.stop, 1800, null, "刚刚",
            t.plusSeconds(4), null, null, null, List.of(), List.of(), null, false, false));
        list.add(new ChatMessageDto("a1", sessionId, Role.assistant, "assistant",
            "payload-a1-" + sessionId, null, List.of(), FinishReason.stop, 2100, 300, "刚刚",
            t.plusSeconds(6), null, null, null, List.of(), List.of(), null, false, false));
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
            String summaryText = "<summary>partial-summary-ok</summary>";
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

    private static AgentState liveOwnerState(String sessionId, List<ChatMessageDto> history) {
        AgentState state = new AgentState("sys-" + sessionId, sessionId, null);
        state.setCurrentModel("claude-sonnet-4-5");
        state.setCurrentToolUseContext(ToolUseContext.of(
            "main", sessionId, PermissionMode.DEFAULT, List.of(), "", new AbortController()));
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
        PartialCompactService service,
        MessageService messageService,
        SessionService sessionService,
        SessionAgentStateRegistry stateRegistry,
        SimpMessagingTemplate wsTemplate,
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
            List<ChatMessageDto> historyA,
            List<ChatMessageDto> historyB,
            Consumer<JsonNode> onWsEvent) {
        AtomicInteger providerCalls = new AtomicInteger();
        AtomicInteger persistCalls = new AtomicInteger();
        List<JsonNode> sentEvents = new CopyOnWriteArrayList<>();

        MessageService messageService = mock(MessageService.class);
        when(messageService.listForResume(OWNER_A)).thenReturn(historyA);
        if (historyB != null) {
            when(messageService.listForResume(OWNER_B)).thenReturn(historyB);
        }
        when(messageService.appendPostCompactMessages(anyString(), anyList())).thenAnswer(inv -> {
            persistCalls.incrementAndGet();
            return inv.getArgument(1);
        });

        SessionService sessionService = mock(SessionService.class);
        StreamCompactSummary summary = countingStreamCompactSummary(providerCalls);

        SessionAgentStateRegistry stateRegistry = new SessionAgentStateRegistry();
        stateRegistry.register(OWNER_A, liveOwnerState(OWNER_A, historyA));
        if (historyB != null) {
            stateRegistry.register(OWNER_B, liveOwnerState(OWNER_B, historyB));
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

        // 真实轻量 Spring 容器：AutowiredAnnotationBeanPostProcessor + ContextAnnotationAutowireCandidateResolver
        GenericApplicationContext springCtx = new GenericApplicationContext();
        springCtx.getDefaultListableBeanFactory().setAutowireCandidateResolver(
            new ContextAnnotationAutowireCandidateResolver());
        springCtx.registerBean(PropertySourcesPlaceholderConfigurer.class);
        springCtx.registerBean(AutowiredAnnotationBeanPostProcessor.class);
        springCtx.getBeanFactory().registerSingleton("messageService", messageService);
        springCtx.getBeanFactory().registerSingleton("sessionService", sessionService);
        springCtx.getBeanFactory().registerSingleton("streamCompactSummary", summary);
        springCtx.getBeanFactory().registerSingleton("sessionAgentStateRegistry", stateRegistry);
        springCtx.getBeanFactory().registerSingleton("wsTemplate", wsTemplate);
        springCtx.registerBean(HookRegistry.class);
        springCtx.registerBean(PartialCompactService.class);
        springCtx.refresh();

        HookRegistry registry = springCtx.getBean(HookRegistry.class);
        PartialCompactService service = springCtx.getBean(PartialCompactService.class);
        return new SpringHarness(springCtx, registry, service, messageService, sessionService,
            stateRegistry, wsTemplate, sentEvents, providerCalls, persistCalls);
    }

    @Test
    @DisplayName("轻量 Spring 容器自动装配单例 HookRegistry + 真实 OS exit2 脚本阻断 partialCompact（Provider/persist/CompactStart=0）")
    void springWiredPartialCompact_realExit2ScriptBlocksAndPreventsProviderAndPersist() {
        assertThat(HookRegistry.class.isAnnotationPresent(Component.class)).isTrue();
        assertThat(PartialCompactService.class.isAnnotationPresent(Service.class)).isTrue();

        List<ChatMessageDto> history = historyFor(OWNER_A);
        List<ChatMessageDto> snapshot = new ArrayList<>(history);
        AtomicInteger hookCalls = new AtomicInteger();
        List<String> observedOwners = new CopyOnWriteArrayList<>();

        try (SpringHarness h = bootSpringHarness(history, null, null)) {
            CommandHook exit2Hook = osHook(
                "Write-Host -NoNewline ''; [Console]::Error.WriteLine('partial-policy-block-reason'); exit 2",
                "echo 'partial-policy-block-reason' >&2; exit 2");
            armCommandExecution(h.hookRegistry(), List.of(exit2Hook));
            h.hookRegistry().register("observer", ev -> {
                if (ev.type() == HookEventType.PRE_COMPACT) {
                    hookCalls.incrementAndGet();
                    observedOwners.add(ev.sessionId());
                }
                return GenericHook.HookResult.proceed();
            }, HookEventType.PRE_COMPACT);

            PreCompactBlockedException blocked = null;
            try {
                h.service().partialCompact(
                    OWNER_A, new PartialCompactRequest("u1", PartialCompactRequest.Direction.FROM, "focus"));
            } catch (PreCompactBlockedException ex) {
                blocked = ex;
            }

            assertThat(h.providerCalls().get()).as("阻断后 Provider 摘要调用必须为 0").isZero();
            assertThat(h.persistCalls().get()).as("阻断后落库调用必须为 0").isZero();
            assertThat(blocked).as("必须抛出 PreCompactBlockedException").isNotNull();
            assertThat(blocked.blockedBy()).contains("partial-policy-block-reason");
            assertThat(blocked.blockedBy()).doesNotStartWith("[[");
            assertThat(blocked.getMessage()).startsWith(PreCompactBlockedException.PREFIX);
            assertThat(countOccurrences(blocked.getMessage(), PreCompactBlockedException.PREFIX))
                .as("无重复 PreCompactBlockedException.PREFIX")
                .isEqualTo(1);
            assertThat(hookCalls.get()).as("PreCompact hook 必被调用一次").isEqualTo(1);
            assertThat(observedOwners).as("hook 携带明确目标 owner sessionId").containsExactly(OWNER_A);
            verify(h.messageService(), never()).appendPostCompactMessages(anyString(), anyList());
            verify(h.sessionService(), never()).updateConversationId(anyString(), anyString());

            assertThat(h.sentEvents()).anyMatch(n -> "hooks_start".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).anyMatch(n -> "compact_end".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).noneMatch(n -> "compact_start".equals(n.path("type").asText()));
            assertThat(history).as("原历史逐条不变").isEqualTo(snapshot);
        }
    }

    @Test
    @DisplayName("双 owner 共享同一 HookRegistry bean：仅按目标 session_id 阻断 A，放行 B，不串会话")
    void dualOwnerSessions_sharedSingletonRegistry_blocksOnlyOwnerA() {
        List<ChatMessageDto> historyA = historyFor(OWNER_A);
        List<ChatMessageDto> snapA = new ArrayList<>(historyA);
        List<ChatMessageDto> historyB = historyFor(OWNER_B);
        List<String> observedOwners = new CopyOnWriteArrayList<>();

        try (SpringHarness h = bootSpringHarness(historyA, historyB, null)) {
            CommandHook perOwnerScript = osHook(
                "$j = [Console]::In.ReadToEnd() | ConvertFrom-Json; "
                    + "if ($j.session_id -eq '" + OWNER_A + "') { "
                    + "[Console]::Error.WriteLine('owner-a-partial-locked'); exit 2 } else { exit 0 }",
                "input=$(cat); if echo \"$input\" | grep -q '" + OWNER_A + "'; then "
                    + "echo 'owner-a-partial-locked' >&2; exit 2; else exit 0; fi");
            armCommandExecution(h.hookRegistry(), List.of(perOwnerScript));
            h.hookRegistry().register("owner-observer", ev -> {
                if (ev.type() == HookEventType.PRE_COMPACT) {
                    observedOwners.add(ev.sessionId());
                }
                return GenericHook.HookResult.proceed();
            }, HookEventType.PRE_COMPACT);

            assertThatThrownBy(() -> h.service().partialCompact(
                    OWNER_A, new PartialCompactRequest("u1", PartialCompactRequest.Direction.FROM, null)))
                .isInstanceOf(PreCompactBlockedException.class)
                .hasMessageContaining("owner-a-partial-locked");

            assertThat(h.providerCalls().get()).isZero();
            assertThat(h.persistCalls().get()).isZero();
            assertThat(historyA).isEqualTo(snapA);

            PartialCompactResponse respB = h.service().partialCompact(
                OWNER_B, new PartialCompactRequest("u1", PartialCompactRequest.Direction.FROM, null));
            assertThat(respB).isNotNull();
            assertThat(respB.messages()).anyMatch(m -> CompactConversation.SUMMARY_SUBTYPE.equals(m.subtype()));
            assertThat(h.providerCalls().get()).isEqualTo(1);
            assertThat(h.persistCalls().get()).isEqualTo(1);
            assertThat(observedOwners).containsExactly(OWNER_A, OWNER_B);
        }
    }

    @Test
    @DisplayName("空 HookRegistry 正常无 hook 路径不退化：Provider=1、persist=1 正常返回")
    void emptyHookRegistry_normalPartialCompactSucceeds() {
        List<ChatMessageDto> history = historyFor(OWNER_A);
        try (SpringHarness h = bootSpringHarness(history, null, null)) {
            PartialCompactResponse resp = h.service().partialCompact(
                OWNER_A, new PartialCompactRequest("u1", PartialCompactRequest.Direction.FROM, null));

            assertThat(resp.messages()).hasSize(4);
            assertThat(resp.messages().get(0).subtype()).isEqualTo("compact_boundary");
            assertThat(resp.messages().get(3).subtype()).isEqualTo(CompactConversation.SUMMARY_SUBTYPE);
            assertThat(h.providerCalls().get()).isEqualTo(1);
            assertThat(h.persistCalls().get()).isEqualTo(1);
            assertThat(h.sentEvents()).anyMatch(n -> "compact_start".equals(n.path("type").asText()));
            assertThat(h.sentEvents()).anyMatch(n -> "compact_end".equals(n.path("type").asText()));
        }
    }

    @Test
    @DisplayName("parent abort 不退化：PreCompact hooks 整批跳过且不误报为 hook 阻断，Provider/persist=0")
    void parentAbortBeforePreCompact_skipsHooksAndDoesNotMisreportAsHookBlocked() {
        List<ChatMessageDto> history = historyFor(OWNER_A);
        AtomicInteger hookCalls = new AtomicInteger();

        // 模拟前端 Esc/父级取消在 hooks_start 后、executePreCompactHooks 前置位
        try (SpringHarness h = bootSpringHarness(history, null, node -> {
            if ("hooks_start".equals(node.path("type").asText())) {
                CompactProgressState.abortForSession(OWNER_A);
            }
        })) {
            GenericHook.HookResult blocked = CommandHookExecutor.toHookResult(
                new CommandHookExecutor.CommandHookResult("", "must-not-run", "must-not-run", 2, false, false),
                "guard.sh", "guard", "PreCompact", null, "PreCompact", 10L);
            h.hookRegistry().register("guard", ev -> {
                hookCalls.incrementAndGet();
                return ev.type() == HookEventType.PRE_COMPACT ? blocked : null;
            }, HookEventType.PRE_COMPACT);

            assertThatThrownBy(() -> h.service().partialCompact(
                    OWNER_A, new PartialCompactRequest("u1", PartialCompactRequest.Direction.FROM, null)))
                .isInstanceOf(RuntimeException.class)
                .satisfies(ex -> assertThat(ex)
                    .as("父级 abort 不得误报为 PreCompactBlockedException")
                    .isNotInstanceOf(PreCompactBlockedException.class));

            assertThat(hookCalls.get()).as("aborted signal 下 hooks 整批跳过").isZero();
            assertThat(h.providerCalls().get()).as("parent abort 后 Provider 必须为 0").isZero();
            assertThat(h.persistCalls().get()).as("parent abort 后 persist 必须为 0").isZero();
        }
    }
}
