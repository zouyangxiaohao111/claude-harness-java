package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.compact.AutoCompactor;
import com.nexusai.application.agent.compact.CompactBoundaryMessage;
import com.nexusai.application.agent.compact.CompactConversation;
import com.nexusai.application.agent.compact.CompactEnvProperties;
import com.nexusai.application.agent.compact.CompactThresholdSystem;
import com.nexusai.application.agent.compact.StreamCompactSummary;
import com.nexusai.application.agent.compact.TokenEstimator;
import com.nexusai.application.agent.compact.Tokens;
import com.nexusai.application.agent.loop.AgentLoopContextFactory;
import com.nexusai.application.agent.memory.SessionMemoryService;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.source.PermissionRuleValueParser;
import com.nexusai.application.agent.permission.hook.CommandHook;
import com.nexusai.application.agent.permission.hook.CommandHookExecutor;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookMatcherEngine;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.permission.hook.HooksConfigSnapshot;
import com.nexusai.application.agent.permission.hook.HooksSettings;
import com.nexusai.application.agent.prompt.SystemPromptBlock;
import com.nexusai.application.agent.subagent.AgentMessage;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.subagent.ResumeService;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ContentReplacementState;
import com.nexusai.application.agent.tool.PathGuard;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.tool.impl.ReadFileTool;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.impl.SubagentExecutor;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmCallScope;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.infra.llm.StreamIdleControl;
import com.nexusai.infra.llm.TaskBudgetParam;
import com.nexusai.infra.util.AbortControllerFactory;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import com.nexusai.test.support.SessionProjectRootTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Fix-Compact · 真实生产链 E2E 接线测试（真实 SpawnInProcess + AutonomousAgentLoop + SubagentExecutor
 * + LlmAgentLoop.queryLoop + AutoCompactor + CompactConversation + HookRegistry + ResumeService，
 * 仅 fake 外部 LlmProvider 边界）。
 */
@DisplayName("Fix-Compact · Teammate 自动压缩真实生产链闭环测试")
class TeammateAutoCompactProductionChainTest {

    @TempDir
    Path tempDir;

    private final List<Runnable> cleanups = new ArrayList<>();

    /** 本 fixture 自己 spawn 的 producer 平台线程（按精确 agent identity 捕获；只 join 自己创建的线程）。 */
    private final List<Thread> producerThreads = new CopyOnWriteArrayList<>();

    /** loop → 其 producer 线程的精确对照（IdentityHashMap：同名成员多次 spawn 也能区分，只触本 fixture 对象）。 */
    private final java.util.Map<AutonomousAgentLoop, Thread> ownedProducers =
        java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    /** spawn 调用前的存活线程快照，用于把本次新起的 producer 与同名旧线程（同 agent 多次 spawn）区分开。 */
    private java.util.Set<Thread> spawnThreadSnapshot;

    private record ProviderRequestSnapshot(String model, List<ChatMessageDto> history) {}

    @BeforeEach
    void setUp() {
        TaskSystemConfig.clearForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        SessionProjectRootTestSupport.declareNoDatabase();
    }

    @AfterEach
    void tearDown() {
        for (Runnable r : cleanups) {
            try {
                r.run();
            } catch (Exception ignored) {
                // best-effort cleanup
            }
        }
        cleanups.clear();
        try {
            // 生产 registry.kill() 只 abort + 终态，不 join producer 线程；且 kill 对非 RUNNING
            // （已 complete/evict 的旧代，如 case5 人工 complete 的 loop1）为 no-op，不 abort ⇒ 线程不会退出。
            // 测试自有资源收口：对本 fixture 持有的**全部** loop 调既有 terminateForSessionCleanup
            // （abortController.abort() + 终态，抑制 idle/终态通知、不落 finished marker），
            // 再 join 捕获的真实平台线程。只操作本 fixture 对象，不触他人/生产。
            for (AutonomousAgentLoop loop : new ArrayList<>(ownedProducers.keySet())) {
                try {
                    loop.terminateForSessionCleanup();
                } catch (Exception ignored) {
                    // best-effort：随后的 join + !alive 断言负责如实失败
                }
            }
            // 必须等本 fixture 自己 spawn 的 producer 真正退出，才允许 @TempDir 删除（否则
            // teams/<team>/inboxes 晚写与目录删除竞态 → DirectoryNotEmpty）。
            for (Thread producer : producerThreads) {
                try {
                    producer.join(15_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                assertThat(producer.isAlive())
                    .as("producer 线程 %s 必须在 TempDir 清理前退出（晚写会与目录删除竞态）", producer.getName())
                    .isFalse();
            }
            long aliveCount = producerThreads.stream().filter(Thread::isAlive).count();
            System.out.println("QUIESCE-ALIVE captured=" + producerThreads.size() + " alive=" + aliveCount);
            assertThat(aliveCount).as("close 后本 fixture 捕获的 producer 必须全部退出").isZero();
        } finally {
            producerThreads.clear();
            ownedProducers.clear();
            SessionCwdHolder.reset();
            SessionProjectRootTestSupport.clearNoDatabase();
            TaskSystemConfig.clearForTest();
            System.clearProperty("nexusai.task.config-dir");
        }
    }

    private static LlmProviderFactory recordingProviderFactory(
            List<ProviderRequestSnapshot> recorded,
            java.util.function.BiFunction<Integer, List<ChatMessageDto>, String> responder) {
        AtomicInteger seq = new AtomicInteger();
        LlmProvider provider = new LlmProvider() {
            @Override public String type() { return "test-fake"; }
            @Override
            public void stream(ProviderConfig config, String model, List<SystemPromptBlock> systemBlocks,
                               List<ChatMessageDto> history, ArrayNode tools, Integer maxOutputTokensOverride,
                               TaskBudgetParam taskBudget, String effortValue, String querySource,
                               Consumer<String> onChunk, Consumer<AssistantMessage> onAssistant,
                               Consumer<ToolUseBlock> onToolCall, Consumer<String> onReasoning,
                               Runnable onFallback, AbortController abortController,
                               Consumer<Throwable> onError, Runnable onComplete,
                               Boolean skipCacheWrite, LlmCallScope scope, StreamIdleControl idleControl) {
                int idx = seq.incrementAndGet();
                List<ChatMessageDto> copy = history != null ? List.copyOf(history) : List.of();
                recorded.add(new ProviderRequestSnapshot(model, copy));
                String reply = responder.apply(idx, copy);
                if (onChunk != null) onChunk.accept(reply);
                if (onAssistant != null) onAssistant.accept(new AssistantMessage(reply, "stop", List.of(), "", null, 12L));
                if (onComplete != null) onComplete.run();
            }
            @Override public String chat(ProviderConfig config, String model, String sp, String userMessage) {
                return "chat-unused";
            }
        };
        LlmProviderFactory factory = Mockito.mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(provider);
        when(factory.getProvider(any())).thenReturn(provider);
        return factory;
    }

    private static SubagentExecutor realSubagentExecutor(LlmProviderFactory factory, String defaultModel) {
        SubagentExecutor executor = new SubagentExecutor(
            new ToolRegistry(), null, null, factory, null, defaultModel, "sys");
        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setLlmProviderFactory(factory);
        executor.setContextFactory(ctxFactory);
        return executor;
    }

    private static AutoCompactor realAutoCompactor(
            Map<String, Integer> windows,
            AutoCompactor.CompactCallback summaryCallback) {
        AutoCompactor compactor = new AutoCompactor(Tokens::roughTokenCountEstimationForMessages, summaryCallback);
        CompactThresholdSystem ts = new CompactThresholdSystem(new CompactEnvProperties());
        ts.setModelContextWindowResolver(m -> windows.getOrDefault(m, 200_000));
        compactor.setThresholdSystem(ts);
        return compactor;
    }

    private static HookRegistry blockingPreCompactHookRegistry(String reason) {
        HookRegistry registry = new HookRegistry();
        registry.setHookMatcherEngine(new HookMatcherEngine(
            new HooksConfigSnapshot(new HooksSettings()), new PermissionRuleValueParser()));
        registry.setCommandHookExecutor(new CommandHookExecutor());
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        CommandHook exit2Hook = windows
            ? new CommandHook("[Console]::Error.WriteLine('" + reason + "'); exit 2",
                null, "powershell", 15, null, null, null, null)
            : new CommandHook("echo '" + reason + "' >&2; exit 2",
                null, "bash", 15, null, null, null, null);
        registry.registerRegisteredHookMatcher(
            HookEventType.PRE_COMPACT, "", null, null, null, null, List.of(exit2Hook));
        return registry;
    }

    private static List<AgentMessage> largeResumeHistory(String agentId, int turns, String marker, int payloadChars) {
        List<AgentMessage> msgs = new ArrayList<>(turns * 2);
        OffsetDateTime base = OffsetDateTime.now().minusMinutes(turns + 2L);
        String pad = "chunk-data-".repeat(Math.max(1, payloadChars / 11));
        for (int i = 0; i < turns; i++) {
            msgs.add(new AgentMessage(
                "user", marker + "-USER-" + i + " " + pad, false, agentId, true,
                "u-" + marker + "-" + i, null, List.of(), null,
                base.plusSeconds(i * 2L).toString(), null, false, "user", null, null));
            msgs.add(new AgentMessage(
                "assistant", marker + "-ASST-" + i + " " + pad, false, agentId, true,
                "a-" + marker + "-" + i, null, List.of(), null,
                base.plusSeconds(i * 2L + 1L).toString(), null, false, "assistant", null, null));
        }
        return msgs;
    }

    private AutonomousAgentLoop spawnAndWaitTurn(
            SpawnInProcess spawner, String name, String team, String sessionId, String model,
            List<AgentMessage> resumeMessages, String effort, String permissionMode,
            List<ProviderRequestSnapshot> providerCalls, int expectedMinCalls) throws Exception {
        SpawnInProcess.InProcessSpawnConfig cfg = new SpawnInProcess.InProcessSpawnConfig(
            name, team, "initial-task", "blue", false, model, "general-purpose", null,
            resumeMessages, effort, permissionMode, permissionMode != null);
        spawnThreadSnapshot = threadSnapshot();
        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            cfg, new SpawnInProcess.SpawnContext(sessionId, "tu-" + name));
        assertThat(out.success()).as("spawn 成功: %s", out.error()).isTrue();
        AutonomousAgentLoop loop = spawner.registry().get(out.taskId()).orElseThrow();
        registerProducer(loop);
        cleanups.add(() -> spawner.registry().kill(out.taskId()));
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline
                && (providerCalls.size() < expectedMinCalls || !loop.isIdle())) {
            Thread.sleep(20);
        }
        assertThat(providerCalls.size())
            .as("首轮必须真正触达 Provider (expected>=%d)", expectedMinCalls)
            .isGreaterThanOrEqualTo(expectedMinCalls);
        assertThat(loop.isIdle()).as("首轮完成后必须进入 idle").isTrue();
        return loop;
    }

    /**
     * 捕获本 fixture 自己 spawn 的 producer 平台线程（对齐 {@code SpawnInProcess} 的
     * {@code new Thread(..., "teammate-" + agentId)}）。只按精确线程名 + isAlive 命中平台线程，
     * 仅 join 本 fixture 创建的线程（不枚举模糊前缀、不杀他人线程）。
     */
    private void registerProducer(AutonomousAgentLoop loop) {
        String name = "teammate-" + loop.taskState().identity().agentId();
        java.util.Set<Thread> before = spawnThreadSnapshot;
        spawnThreadSnapshot = null;
        List<Thread> matches = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (name.equals(t.getName()) && t.isAlive()
                    && (before == null || !before.contains(t))) {
                matches.add(t);
            }
        }
        assertThat(matches)
            .as("必须捕获到唯一存活的 producer 平台线程 %s（实际 %d 个）", name, matches.size())
            .hasSize(1);
        Thread producer = matches.get(0);
        assertThat(producer.isVirtual()).as("producer 必须是平台线程（非 virtual）").isFalse();
        producerThreads.add(producer);
        ownedProducers.put(loop, producer);
    }

    private static java.util.Set<Thread> threadSnapshot() {
        return new java.util.HashSet<>(Thread.getAllStackTraces().keySet());
    }

    /**
     * 本 fixture 自有 loop 的确定性收口：调用既有 {@link AutonomousAgentLoop#terminateForSessionCleanup()}
     * （abort + 终态；对已 complete/evict 的非 RUNNING 旧代同样 abort），再 join 其真实平台线程并断言已退出。
     * 生产 {@code registry.kill()} 对非 RUNNING 为 no-op（不 abort），因此已 complete 的旧代必须走本收口，
     * 不能以「idle 帧已出现」冒充线程已退出（idle ≠ 资源关闭）。
     */
    private void terminateOwnedProducer(AutonomousAgentLoop loop) throws Exception {
        Thread producer = ownedProducers.get(loop);
        loop.terminateForSessionCleanup();
        if (producer != null) {
            producer.join(15_000L);
            assertThat(producer.isAlive())
                .as("terminateForSessionCleanup 后 producer %s 必须已退出", producer.getName())
                .isFalse();
        }
    }

    @Test
    @DisplayName("1 · SpawnInProcess 生产接线：注入 AutoCompactor / CompactThresholdSystem / HookRegistry + 每成员独立可变状态")
    void spawnInProcess_wiresRealAutoCompactorAndThresholdSystem() throws Exception {
        TaskFrameworkService framework = new TaskFrameworkService(new SdkEventQueue());
        SpawnInProcess spawner = new SpawnInProcess(framework);
        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, m, c) -> new CompactConversation.SummaryResult("<summary>WIRED</summary>", null));
        HookRegistry hookRegistry = new HookRegistry();
        spawner.setAutoCompactor(compactor);
        spawner.setCompactThresholdSystem(compactor.getThresholdSystem());
        spawner.setHookRegistry(hookRegistry);

        List<ProviderRequestSnapshot> calls = new CopyOnWriteArrayList<>();
        spawner.setSubagentExecutor(realSubagentExecutor(recordingProviderFactory(calls, (i, h) -> "ok-" + i), "small-model"));

        AutonomousAgentLoop alice = spawnAndWaitTurn(spawner, "alice", "team-wire", "sess-wire", "small-model", null, "high", "default", calls, 1);
        AutonomousAgentLoop bob = spawnAndWaitTurn(spawner, "bob", "team-wire", "sess-wire", "small-model", null, "low", "default", calls, 2);

        assertThat(alice.autoCompactor()).isSameAs(compactor);
        assertThat(alice.compactThresholdSystem()).isSameAs(compactor.getThresholdSystem());
        assertThat(alice.hookRegistry()).isSameAs(hookRegistry);
        assertThat(alice.contentReplacementState()).isNotNull();
        assertThat(bob.contentReplacementState()).isNotNull();
        assertThat(alice.contentReplacementState())
            .as("成员 A/B 必须持有各自独立的 ContentReplacementState 实例")
            .isNotSameAs(bob.contentReplacementState());
        assertThat(alice.autoCompactTracking())
            .as("成员 A/B 必须持有各自独立的 AutoCompactTrackingState 实例")
            .isNotSameAs(bob.autoCompactTracking());
    }

    @Test
    @DisplayName("2 · 完整视图 >50（非 cap-50 镜像）触发真实压缩 → summary 进入下次真实 Provider 请求且下一轮不覆回 raw 旧全量")
    void teammateFullViewNotCap50_andSummaryEntersNextLlmRequest() throws Exception {
        List<ProviderRequestSnapshot> providerCalls = new CopyOnWriteArrayList<>();
        LlmProviderFactory factory = recordingProviderFactory(providerCalls, (i, h) -> "turn-reply-" + i);
        SubagentExecutor realExecutor = realSubagentExecutor(factory, "small-50k");

        SessionMemoryService sm = new SessionMemoryService(tempDir.resolve("sm-root"));
        sm.setSmSessionMemoryEnabled(true);
        sm.setSmCompactEnabled(true);
        Path smFile = tempDir.resolve("sm-root").resolve("sess-e2e-view").resolve("session-memory").resolve("summary.md");
        Files.createDirectories(smFile.getParent());
        Files.writeString(smFile, "# Session Title\nSM_FORBIDDEN_FOR_TEAMMATE\n# Current State\nok\n");

        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-50k", 50_000),
            (p, m, c) -> new CompactConversation.SummaryResult("<summary>REAL_SUMMARY_MARKER_V1</summary>", null));
        compactor.setSessionMemoryService(sm);

        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(realExecutor);
        spawner.setAutoCompactor(compactor);
        spawner.setCompactThresholdSystem(compactor.getThresholdSystem());

        String sessionId = "sess-e2e-view";
        String agentId = "alice@team-view";
        Path sessionDir = ResumeService.resolveSessionDir(sessionId);
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(sessionDir, sessionId, agentId));
                Files.deleteIfExists(AgentTranscript.getMetadataPath(sessionDir, sessionId, agentId));
            } catch (Exception ignored) {}
        });

        // 传入 60 轮（120 条）完整历史 > 17k 阈值，在首轮 runTeammateLoop 前由 maybeAutoCompact() 触发真实压缩
        List<AgentMessage> sixtyTurns = largeResumeHistory(agentId, 60, "RAW_OLD_MARKER", 1_000);
        AutonomousAgentLoop loop = spawnAndWaitTurn(
            spawner, "alice", "team-view", sessionId, "small-50k", sixtyTurns, "medium", "default", providerCalls, 1);

        // 断言第 1 次真实 Provider 请求收到压缩后的 compact_boundary + summary，而不是原始 60 轮
        assertThat(providerCalls).hasSizeGreaterThanOrEqualTo(1);
        List<ChatMessageDto> req1 = providerCalls.get(0).history();
        assertThat(req1)
            .as("Provider 请求必须包含真实 compact_boundary")
            .anyMatch(m -> m.role() == Role.system && CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(req1)
            .as("Provider 请求必须包含真实压缩 summary 且不走 SM")
            .anyMatch(m -> m.isCompactSummary()
                && m.content().contains("REAL_SUMMARY_MARKER_V1")
                && !m.content().contains("SM_FORBIDDEN_FOR_TEAMMATE"));
        assertThat(req1)
            .as("Provider 请求不得再携带被压缩掉的旧 raw 历史")
            .noneMatch(m -> m.content() != null && m.content().contains("RAW_OLD_MARKER-USER-0"));

        // 执行下一轮：验证下一轮 Provider 请求延续 summary + 上一轮回复，绝不从 raw 覆回旧全量
        loop.injectUserMessage("second-turn-question");
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && (providerCalls.size() < 2 || !loop.isIdle())) {
            Thread.sleep(20);
        }
        assertThat(providerCalls).hasSizeGreaterThanOrEqualTo(2);
        List<ChatMessageDto> req2 = providerCalls.get(1).history();
        assertThat(req2)
            .as("下一轮 Provider 请求仍必须以压缩 summary 为上下文基线")
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("REAL_SUMMARY_MARKER_V1"));
        assertThat(req2)
            .as("下一轮 Provider 请求必须包含上一轮真实回复")
            .anyMatch(m -> m.role() == Role.assistant && m.content().contains("turn-reply-1"));
        assertThat(req2)
            .as("下一轮绝不能从 raw 历史把旧消息覆回")
            .noneMatch(m -> m.content() != null && m.content().contains("RAW_OLD_MARKER-USER-0"));
    }

    @Test
    @DisplayName("3 · 双成员双会话隔离：共享同一 SubagentExecutor 与 AutoCompactor，A 压缩不串 B，无全局 lastMessages")
    void teammateOwnerIsolation_twoMembersTwoSessions() throws Exception {
        List<ProviderRequestSnapshot> providerCalls = new CopyOnWriteArrayList<>();
        LlmProviderFactory factory = recordingProviderFactory(providerCalls, (i, h) -> "iso-reply-" + i);
        SubagentExecutor sharedExecutor = realSubagentExecutor(factory, "small-50k");

        AutoCompactor sharedCompactor = realAutoCompactor(
            Map.of("small-50k", 50_000, "large-200k", 200_000),
            (p, m, c) -> new CompactConversation.SummaryResult(
                "<summary>SUMMARY_FOR_" + c.getSessionId() + "</summary>", null));

        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(sharedExecutor);
        spawner.setAutoCompactor(sharedCompactor);
        spawner.setCompactThresholdSystem(sharedCompactor.getThresholdSystem());

        String sessA = "sess-iso-A";
        String sessB = "sess-iso-B";
        String agentId = "alice@team-iso";
        Path dirA = ResumeService.resolveSessionDir(sessA);
        Path dirB = ResumeService.resolveSessionDir(sessB);
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(dirA, sessA, agentId));
                Files.deleteIfExists(AgentTranscript.getMetadataPath(dirA, sessA, agentId));
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(dirB, sessB, agentId));
                Files.deleteIfExists(AgentTranscript.getMetadataPath(dirB, sessB, agentId));
            } catch (Exception ignored) {}
        });

        AutonomousAgentLoop loopA = spawnAndWaitTurn(
            spawner, "alice", "team-iso", sessA, "small-50k",
            largeResumeHistory(agentId, 60, "SESS_A_RAW", 1_000), null, "default", providerCalls, 1);
        AutonomousAgentLoop loopB = spawnAndWaitTurn(
            spawner, "alice", "team-iso", sessB, "large-200k",
            largeResumeHistory(agentId, 4, "SESS_B_RAW", 200), null, "default", providerCalls, 2);

        // A 被压缩，携带 SUMMARY_FOR_sess-iso-A；B 未达阈值，保持 SESS_B_RAW 且不含 A 的任何内容
        assertThat(loopA.allMessages())
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("SUMMARY_FOR_sess-iso-A"))
            .noneMatch(m -> m.content() != null && m.content().contains("SESS_B_RAW"));
        assertThat(loopB.allMessages())
            .anyMatch(m -> m.content() != null && m.content().contains("SESS_B_RAW-USER-0"))
            .noneMatch(m -> m.content() != null && m.content().contains("SUMMARY_FOR_sess-iso-A"))
            .noneMatch(m -> m.content() != null && m.content().contains("SESS_A_RAW"));
    }

    @Test
    @DisplayName("4 · 真实 HookRegistry 阻断 PreCompact：真实 Provider 收到原完整历史、状态未重置、失败计数为 0")
    void teammatePreCompactBlocked_keepsOriginalHistoryAndDoesNotCountFailure() throws Exception {
        HookRegistry hookRegistry = blockingPreCompactHookRegistry("blocked-by-e2e-hook");

        List<ProviderRequestSnapshot> providerCalls = new CopyOnWriteArrayList<>();
        SubagentExecutor realExecutor = realSubagentExecutor(
            recordingProviderFactory(providerCalls, (i, h) -> "uncompacted-ok"), "small-50k");
        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-50k", 50_000),
            (p, m, c) -> new CompactConversation.SummaryResult("<summary>NEVER_PRODUCED</summary>", null));

        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(realExecutor);
        spawner.setAutoCompactor(compactor);
        spawner.setHookRegistry(hookRegistry);

        String sess = "sess-e2e-blk";
        String agentId = "alice@team-blk";
        Path dir = ResumeService.resolveSessionDir(sess);
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(dir, sess, agentId));
                Files.deleteIfExists(AgentTranscript.getMetadataPath(dir, sess, agentId));
            } catch (Exception ignored) {}
        });

        AutonomousAgentLoop loop = spawnAndWaitTurn(
            spawner, "alice", "team-blk", sess, "small-50k",
            largeResumeHistory(agentId, 60, "KEEP_ALL", 1_000), null, "default", providerCalls, 1);

        assertThat(providerCalls).hasSizeGreaterThanOrEqualTo(1);
        List<ChatMessageDto> sent = providerCalls.get(0).history();
        assertThat(sent).anyMatch(m -> m.content() != null && m.content().contains("KEEP_ALL-USER-0"));
        assertThat(sent).noneMatch(m -> m.content() != null && m.content().contains("NEVER_PRODUCED"));
        assertThat(loop.autoCompactTracking().getConsecutiveFailures()).isZero();
        assertThat(loop.allMessages()).anyMatch(m -> m.content() != null && m.content().contains("KEEP_ALL-USER-0"));
    }

    @Test
    @DisplayName("5 · 重启/恢复上下文契约：压缩后重启恢复沿用 summary 基线不回填旧 raw，且原始审计 JSONL 保留 + 终态 marker 落盘")
    void restartResume_contextContract() throws Exception {
        String sess = "sess-e2e-resume-" + java.util.UUID.randomUUID();
        String team = "team-res";
        String agentId = "alice@" + team;
        Path cwd = tempDir.resolve("cwd-resume");
        Files.createDirectories(cwd);
        String cwdStr = cwd.toAbsolutePath().normalize().toString();
        SessionCwdHolder.set(sess, cwdStr);
        SessionCwdHolder.setOriginalCwd(sess, cwdStr);

        Path sessionDir = ResumeService.resolveSessionDir(sess);
        Files.createDirectories(sessionDir.resolve(sess).resolve("subagents"));
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(sessionDir, sess, agentId));
                Files.deleteIfExists(AgentTranscript.getMetadataPath(sessionDir, sess, agentId));
            } catch (Exception ignored) {}
        });

        List<ProviderRequestSnapshot> providerCalls = new CopyOnWriteArrayList<>();
        SubagentExecutor realExecutor = realSubagentExecutor(
            recordingProviderFactory(providerCalls, (i, h) -> "res-reply-" + i), "small-50k");
        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-50k", 50_000),
            (p, m, c) -> new CompactConversation.SummaryResult("<summary>RESUME_COMPACT_SUMMARY_BASELINE</summary>", null));

        // 阶段 1：运行首轮（大输出写进原始 .jsonl 审计日志）
        SpawnInProcess spawner1 = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner1.setSessionDirResolver(s -> sessionDir);
        spawner1.setSubagentExecutor(realExecutor);
        spawner1.setAutoCompactor(compactor);
        spawner1.setCompactThresholdSystem(compactor.getThresholdSystem());

        // Turn 1：写入含 RAW_AUDIT_TURN1_MARKER 的超阈值历史并完成一轮（压缩前直接写 raw 历史，再运行 Turn 1 压缩）
        // 先落真实 Turn 1 原始审计记录到同一稳定 agentId jsonl
        List<Map<String, Object>> turn1Audit = new ArrayList<>();
        OffsetDateTime oldTs = OffsetDateTime.now().minusSeconds(10);
        Map<String, Object> oldUser = new java.util.LinkedHashMap<>();
        oldUser.put("uuid", "audit-u-1");
        oldUser.put("role", "user");
        oldUser.put("content", "RAW_AUDIT_TURN1_MARKER " + "z".repeat(400));
        oldUser.put("timestamp", oldTs.toString());
        Map<String, Object> oldAsst = new java.util.LinkedHashMap<>();
        oldAsst.put("uuid", "audit-a-1");
        oldAsst.put("role", "assistant");
        oldAsst.put("content", "RAW_AUDIT_TURN1_REPLY");
        oldAsst.put("timestamp", oldTs.plusSeconds(1).toString());
        turn1Audit.add(oldUser);
        turn1Audit.add(oldAsst);
        AgentTranscript.recordSidechainTranscript(sessionDir, sess, agentId, turn1Audit);

        // 触发真实压缩 + Turn 2（通过真实 SpawnInProcess + AutonomousAgentLoop + SubagentExecutor）
        List<AgentMessage> bigHistory = largeResumeHistory(agentId, 60, "PRE_COMPACT_RAW", 1_000);
        AutonomousAgentLoop loop1 = spawnAndWaitTurn(
            spawner1, "alice", team, sess, "small-50k", bigHistory, "high", "plan", providerCalls, 1);

        // 确认压缩后真实执行并落盘，终态 complete() 写 finished marker
        loop1.complete();
        assertThat(loop1.lastFinishedMarkerPersisted()).as("终态 finished marker 必须成功落盘").isTrue();
        // complete() 后 producer 线程按生产语义不会退出（kill 对非 RUNNING no-op、不 abort）；
        // 新代 resume 前用既有 terminateForSessionCleanup 显式终止旧代并等其真实退出（idle ≠ 线程关闭）。
        terminateOwnedProducer(loop1);

        // 验证磁盘 JSONL 保留了原始审计历史（RAW_AUDIT_TURN1_MARKER 仍在文件中）
        Path transcriptPath = AgentTranscript.getTranscriptPath(sessionDir, sess, agentId);
        assertThat(transcriptPath).exists();
        String rawJsonl = Files.readString(transcriptPath);
        assertThat(rawJsonl).as("原始审计历史必须保留在 append-only JSONL 中").contains("RAW_AUDIT_TURN1_MARKER");
        assertThat(rawJsonl).as("压缩 boundary 必须写入 JSONL").contains("compact_boundary");
        assertThat(rawJsonl).as("压缩 summary 必须写入 JSONL").contains("RESUME_COMPACT_SUMMARY_BASELINE");

        // 阶段 2：模拟重启恢复 —— 走真实 ResumeService.loadTeammateResumeResult 读取同一稳定键
        ResumeService.TeammateResumeLoadResult loaded =
            ResumeService.loadTeammateResumeResult(sessionDir, sess, agentId);
        assertThat(loaded.status()).isEqualTo(AgentTranscript.TranscriptLoadStatus.OK);
        assertThat(loaded.messages())
            .as("恢复历史必须从 compact_boundary + summary 起步，不回填旧 raw 历史")
            .anyMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()))
            .anyMatch(m -> m.content().contains("RESUME_COMPACT_SUMMARY_BASELINE"))
            .noneMatch(m -> m.content().contains("RAW_AUDIT_TURN1_MARKER"))
            .noneMatch(m -> m.content().contains("PRE_COMPACT_RAW-USER-0"));

        // 阶段 3：把恢复结果交给新 SpawnInProcess / 新 loop 跑重启后首轮，验证 Provider 消费 summary 且保留稳定 id / effort / permissionMode
        int callsBeforeRestart = providerCalls.size();
        SpawnInProcess spawner2 = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner2.setSessionDirResolver(s -> sessionDir);
        spawner2.setSubagentExecutor(realExecutor);
        spawner2.setAutoCompactor(compactor);
        spawner2.setCompactThresholdSystem(compactor.getThresholdSystem());

        AutonomousAgentLoop revived = spawnAndWaitTurn(
            spawner2, "alice", team, sess, "small-50k", loaded.messages(), "high", "plan",
            providerCalls, callsBeforeRestart + 1);

        assertThat(revived.effort()).isEqualTo("high");
        assertThat(revived.taskState().permissionMode()).isEqualTo("plan");
        assertThat(revived.taskState().identity().agentId()).isEqualTo(agentId);
        assertThat(providerCalls.size()).isGreaterThan(callsBeforeRestart);
        List<ChatMessageDto> restartedReq = providerCalls.get(callsBeforeRestart).history();
        assertThat(restartedReq)
            .as("重启后 Provider 请求必须延续旧 summary 基线，不被 raw 历史回填")
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("RESUME_COMPACT_SUMMARY_BASELINE"))
            .noneMatch(m -> m.content() != null && m.content().contains("RAW_AUDIT_TURN1_MARKER"))
            .noneMatch(m -> m.content() != null && m.content().contains("PRE_COMPACT_RAW-USER-0"));
    }

    // ============ 请求级覆盖：同一 executeTeammateTurn 内连续工具结果撑大真实历史 ============
    // 生产内层子代理走 4 参 queryLoop(param=null) 回退 ctx.autoCompactor()；ctx 由
    // AgentLoopContextFactory 的 @Autowired 字段装配。下列用例只经真实 spawn + 真实 AutoCompactor /
    // CompactConversation 管线，唯一 fake = 外部 LlmProvider。A 为负控制（工厂未注入 ⇒ 无每请求压缩）。

    private record TurnRequest(String model, String querySource,
                               List<ChatMessageDto> history, AbortController abort) {}

    /**
     * 唯一外部 fake：前 N 次请求投 Read 工具调用（工具结果真实撑大下一请求 history），随后投 stop。
     * ⛔ 必须回填真实 usage（inputTokens=当前 history 估算），否则 usage-walk 以 0 为锚、上下文系统性低估。
     */
    private static final class ScriptedToolGrowthProvider implements LlmProvider {
        private final List<Path> files;
        private final Consumer<Integer> onRequest;
        final List<TurnRequest> requests = new CopyOnWriteArrayList<>();
        private final AtomicInteger seq = new AtomicInteger();

        ScriptedToolGrowthProvider(List<Path> files, Consumer<Integer> onRequest) {
            this.files = files;
            this.onRequest = onRequest;
        }

        @Override public String type() { return "test-scripted-tool-growth"; }

        @Override
        public void stream(ProviderConfig config, String model, List<SystemPromptBlock> systemBlocks,
                           List<ChatMessageDto> history, ArrayNode tools, Integer maxOutputTokensOverride,
                           TaskBudgetParam taskBudget, String effortValue, String querySource,
                           Consumer<String> onChunk, Consumer<AssistantMessage> onAssistant,
                           Consumer<ToolUseBlock> onToolCall, Consumer<String> onReasoning,
                           Runnable onFallback, AbortController abortController,
                           Consumer<Throwable> onError, Runnable onComplete,
                           Boolean skipCacheWrite, LlmCallScope scope, StreamIdleControl idleControl) {
            int n = seq.incrementAndGet();
            requests.add(new TurnRequest(model, querySource, List.copyOf(history), abortController));
            if (onRequest != null) {
                onRequest.accept(n);
            }
            com.nexusai.application.agent.tool.AgentUsage usage =
                new com.nexusai.application.agent.tool.AgentUsage(
                    Tokens.roughTokenCountEstimationForMessages(history),
                    10L, null, null, null, null, null);
            String reply = "tool-growth-reply-" + n;
            if (n <= files.size()) {
                com.fasterxml.jackson.databind.node.ObjectNode input =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                input.put("file_path", files.get(n - 1).toString());
                if (onAssistant != null) {
                    onAssistant.accept(new AssistantMessage(reply, "tool_calls",
                        List.of(new ToolUseBlock("tu-" + n, "Read", input)), "", null, usage));
                }
            } else if (onAssistant != null) {
                onAssistant.accept(new AssistantMessage(reply, "stop", List.of(), "", null, usage));
            }
            if (onComplete != null) {
                onComplete.run();
            }
        }

        @Override public String chat(ProviderConfig config, String model, String sp, String userMessage) {
            return "chat-unused";
        }
    }

    /**
     * 与 {@link #realSubagentExecutor} 同构，额外经 {@code ctxFactory.setAutoCompactor} 注入
     * （对齐生产 {@code AgentLoopContextFactory.autoCompactor} 的 @Autowired 字段注入），
     * 并装配真实 {@code Read} 工具，使单 turn 内工具结果能真实撑大 history。
     */
    private SubagentExecutor realSubagentExecutorWithCtxCompactor(
            LlmProviderFactory factory, String defaultModel, AutoCompactor ctxCompactor) {
        ToolRegistry registry = new ToolRegistry().register(new ReadFileTool(new PathGuard(tempDir)));
        SubagentExecutor executor = new SubagentExecutor(
            registry, null, null, factory, null, defaultModel, "sys");
        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setLlmProviderFactory(factory);
        ctxFactory.setAutoCompactor(ctxCompactor);
        executor.setContextFactory(ctxFactory);
        return executor;
    }

    private LlmProviderFactory scriptedFactory(ScriptedToolGrowthProvider provider) {
        LlmProviderFactory factory = Mockito.mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(provider);
        when(factory.getProvider(any())).thenReturn(provider);
        return factory;
    }

    private List<Path> writeToolGrowthFiles() throws Exception {
        List<Path> files = new ArrayList<>();
        for (String tag : List.of("A", "B", "C", "D")) {
            Path p = tempDir.resolve("tool-growth-" + tag + ".txt");
            Files.writeString(p, "PROBE_RAW_" + tag + "_MARKER\n" + (tag + "_").repeat(20_000));
            files.add(p.toAbsolutePath());
        }
        return files;
    }

    private static AutoCompactor requestLevelCompactor(int window, AutoCompactor.CompactCallback callback) {
        AutoCompactor compactor = new AutoCompactor(new TokenEstimator()::tokenCountWithEstimation, callback);
        CompactThresholdSystem ts = new CompactThresholdSystem(new CompactEnvProperties());
        ts.setModelContextWindowResolver(m -> window);
        compactor.setThresholdSystem(ts);
        return compactor;
    }

    private static int tokensOf(List<ChatMessageDto> history) {
        return new TokenEstimator().tokenCountWithEstimation(history);
    }

    private SpawnInProcess.InProcessSpawnOutput spawnSingleTurn(SpawnInProcess spawner, String model) {
        SpawnInProcess.InProcessSpawnConfig cfg = new SpawnInProcess.InProcessSpawnConfig(
            "alice", "team-req", "initial-task", "blue", false, model, "general-purpose", null,
            null, "medium", "default", true);
        spawnThreadSnapshot = threadSnapshot();
        return spawner.spawnInProcessTeammate(
            cfg, new SpawnInProcess.SpawnContext("sess-req", "tu-req"));
    }

    @Test
    @DisplayName("6 · 单 turn 工具增长负控制：工厂未注入 AutoCompactor ⇒ 无每请求压缩、原始工具结果仍在")
    void singleTurnToolGrowth_factoryWithoutAutoCompactor_noPerRequestCompaction() throws Exception {
        List<Path> files = writeToolGrowthFiles();
        ScriptedToolGrowthProvider provider = new ScriptedToolGrowthProvider(files, null);
        AutoCompactor outerCompactor = requestLevelCompactor(60_000,
            (p, m, c) -> new CompactConversation.SummaryResult("<summary>REQ_SUMMARY_MARKER</summary>", null));

        LlmProviderFactory factory = scriptedFactory(provider);
        ToolRegistry registry = new ToolRegistry().register(new ReadFileTool(new PathGuard(tempDir)));
        SubagentExecutor executor = new SubagentExecutor(
            registry, null, null, factory, null, "small-40k", "sys");
        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setLlmProviderFactory(factory);
        // ⛔ 故意不调 ctxFactory.setAutoCompactor —— 即现状测试工厂的「未注入」形态。
        executor.setContextFactory(ctxFactory);

        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(executor);
        spawner.setAutoCompactor(outerCompactor); // 仅 outer（轮间），不影响内层每请求
        spawner.setCompactThresholdSystem(outerCompactor.getThresholdSystem());

        SpawnInProcess.InProcessSpawnOutput out = spawnSingleTurn(spawner, "small-40k");
        assertThat(out.success()).as("spawn 成功: %s", out.error()).isTrue();
        AutonomousAgentLoop loop = spawner.registry().get(out.taskId()).orElseThrow();
        registerProducer(loop);
        cleanups.add(() -> spawner.registry().kill(out.taskId()));

        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline
                && (provider.requests.size() < 5 || !loop.isIdle())) {
            Thread.sleep(20);
        }
        assertThat(provider.requests.size())
            .as("单 turn 内必须真实多次触达 Provider").isGreaterThanOrEqualTo(5);
        assertThat(loop.isIdle()).as("单 turn 完成后必须 idle").isTrue();

        assertThat(provider.requests)
            .as("工厂未注入 AutoCompactor ⇒ 单 turn 内不得出现 compact_boundary")
            .noneMatch(r -> r.history().stream()
                .anyMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype())));
        List<ChatMessageDto> lastHistory = provider.requests.get(provider.requests.size() - 1).history();
        assertThat(lastHistory)
            .as("未压缩时原始工具结果必须一直留在每请求 history 里")
            .anyMatch(m -> m.content() != null && m.content().contains("PROBE_RAW_A_MARKER"))
            .anyMatch(m -> m.content() != null && m.content().contains("PROBE_RAW_B_MARKER"));
        assertThat(lastHistory).noneMatch(ChatMessageDto::isCompactSummary);
        System.out.println("REQ-A reqs=" + provider.requests.size()
            + " lastTokens=" + tokensOf(lastHistory));
    }

    @Test
    @DisplayName("7 · 单 turn 工具增长正例：真实工厂 compactor ⇒ 轮内压缩、summary 进后续请求且旧 raw 不回填")
    void singleTurnToolGrowth_realFactoryAutoCompactor_compactsMidTurnAndSummaryFeedsNextRequest() throws Exception {
        List<Path> files = writeToolGrowthFiles();
        ScriptedToolGrowthProvider provider = new ScriptedToolGrowthProvider(files, null);
        AtomicInteger preCompactTokens = new AtomicInteger();
        AutoCompactor ctxCompactor = requestLevelCompactor(60_000, (p, m, c) -> {
            preCompactTokens.set(tokensOf(List.copyOf(m)));
            return new CompactConversation.SummaryResult("<summary>REQ_SUMMARY_MARKER</summary>", null);
        });
        String model = "small-40k";

        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(realSubagentExecutorWithCtxCompactor(
            scriptedFactory(provider), model, ctxCompactor));
        spawner.setAutoCompactor(ctxCompactor);
        spawner.setCompactThresholdSystem(ctxCompactor.getThresholdSystem());

        SpawnInProcess.InProcessSpawnOutput out = spawnSingleTurn(spawner, model);
        assertThat(out.success()).as("spawn 成功: %s", out.error()).isTrue();
        AutonomousAgentLoop loop = spawner.registry().get(out.taskId()).orElseThrow();
        registerProducer(loop);
        cleanups.add(() -> spawner.registry().kill(out.taskId()));

        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline
                && (provider.requests.size() < 5 || !loop.isIdle())) {
            Thread.sleep(20);
        }
        assertThat(provider.requests.size())
            .as("单 turn 内必须真实多次触达 Provider").isGreaterThanOrEqualTo(5);
        assertThat(loop.isIdle()).as("单 turn 完成后必须 idle").isTrue();

        int idx = -1;
        for (int i = 0; i < provider.requests.size(); i++) {
            if (provider.requests.get(i).history().stream()
                    .anyMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()))) {
                idx = i;
                break;
            }
        }
        assertThat(idx).as("注入真实工厂 compactor 后单 turn 内必须出现真实 compact_boundary")
            .isGreaterThanOrEqualTo(0);
        assertThat(idx).as("压缩必须发生在轮内（非首个请求，且有后续请求）")
            .isBetween(1, provider.requests.size() - 1);

        List<ChatMessageDto> before = provider.requests.get(idx - 1).history();
        List<ChatMessageDto> compacted = provider.requests.get(idx).history();
        List<ChatMessageDto> lastHistory = provider.requests.get(provider.requests.size() - 1).history();
        assertThat(compacted)
            .as("压缩后的请求必须携带真实 summary")
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("REQ_SUMMARY_MARKER"));
        assertThat(compacted)
            .as("被压缩掉的 raw 工具结果不得回填").noneMatch(m ->
                m.content() != null && m.content().contains("PROBE_RAW_A_MARKER"));
        assertThat(lastHistory)
            .as("后续请求仍以 summary 为基线、不回填旧 raw")
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("REQ_SUMMARY_MARKER"))
            .noneMatch(m -> m.content() != null && m.content().contains("PROBE_RAW_A_MARKER"));

        int threshold = ctxCompactor.getThresholdSystem().getAutoCompactThreshold(model);
        int beforeTokens = tokensOf(before);
        int afterTokens = tokensOf(compacted);
        assertThat(preCompactTokens.get()).as("压缩输入必须达到真实推导阈值")
            .isGreaterThanOrEqualTo(threshold);
        assertThat(afterTokens).as("压缩后请求预算必须小于压缩输入")
            .isLessThan(preCompactTokens.get());
        assertThat(afterTokens).as("压缩后请求预算必须低于压缩前").isLessThan(beforeTokens);

        assertThat(provider.requests).allMatch(r -> model.equals(r.model()));
        assertThat(provider.requests)
            .allMatch(r -> "agent:builtin:general-purpose".equals(r.querySource()));
        assertThat(loop.taskState().identity().agentId()).isEqualTo("alice@team-req");
        assertThat(loop.taskState().model()).isEqualTo(model);
        System.out.println("REQ-B reqs=" + provider.requests.size() + " compactReqIdx=" + idx
            + " beforeTokens=" + beforeTokens + " preCompactTokens=" + preCompactTokens.get()
            + " threshold=" + threshold + " afterTokens=" + afterTokens);
    }

    @Test
    @DisplayName("8 · 单 turn 生命周期 kill：本轮 Provider AbortController 被真实取消且不再发下一请求")
    void singleTurnLifecycleKill_cancelsInFlightProviderRequest_noFurtherModelCall() throws Exception {
        List<Path> files = writeToolGrowthFiles();
        CountDownLatch secondReached = new CountDownLatch(1);
        AtomicInteger callsAfterAbort = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<ScriptedToolGrowthProvider> providerRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        ScriptedToolGrowthProvider provider = new ScriptedToolGrowthProvider(files, n -> {
            if (n == 2) {
                secondReached.countDown();
                long waitUntil = System.currentTimeMillis() + 15_000;
                while (System.currentTimeMillis() < waitUntil) {
                    AbortController ab = providerRef.get().requests.get(n - 1).abort();
                    if (ab != null && ab.isCancelled()) {
                        break;
                    }
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            } else if (n > 2) {
                callsAfterAbort.incrementAndGet();
            }
        });
        providerRef.set(provider);

        AutoCompactor compactor = requestLevelCompactor(60_000,
            (p, m, c) -> new CompactConversation.SummaryResult("<summary>REQ_SUMMARY_MARKER</summary>", null));
        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(realSubagentExecutorWithCtxCompactor(
            scriptedFactory(provider), "small-40k", compactor));
        spawner.setAutoCompactor(compactor);
        spawner.setCompactThresholdSystem(compactor.getThresholdSystem());

        SpawnInProcess.InProcessSpawnOutput out = spawnSingleTurn(spawner, "small-40k");
        assertThat(out.success()).as("spawn 成功: %s", out.error()).isTrue();
        AutonomousAgentLoop loop = spawner.registry().get(out.taskId()).orElseThrow();
        registerProducer(loop);
        cleanups.add(() -> spawner.registry().kill(out.taskId()));

        assertThat(secondReached.await(30, TimeUnit.SECONDS))
            .as("必须真实到达第 2 次 Provider 请求").isTrue();
        spawner.registry().kill(out.taskId());

        long settleDeadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < settleDeadline && !loop.isAborted()) {
            Thread.sleep(20);
        }
        assertThat(loop.isAborted()).as("kill 后 loop 必须进入 aborted").isTrue();
        assertThat(provider.requests.get(1).abort().isCancelled())
            .as("本轮 Provider 收到的 AbortController 必须被真实取消").isTrue();
        assertThat(provider.requests.size()).as("kill 后不得再发第 3 次模型请求").isEqualTo(2);
        assertThat(callsAfterAbort.get()).isZero();
        System.out.println("REQ-C reqs=" + provider.requests.size()
            + " aborted2=" + provider.requests.get(1).abort().isCancelled()
            + " loopAborted=" + loop.isAborted());
    }

    // ============ 真实 StreamCompactSummary 摘要 Provider 流补测（追加，不改既有用例/helper） ============
    // 既有 case 2/3/5/7 的 summary 均由 fake CompactCallback 预造 CompactResult，未走真实
    // StreamCompactSummary → LlmProvider。本段新 case 使用真实 StreamCompactSummary 作为
    // AutoCompactor 的 CompactCallback（既有 factory.setAutoCompactor 注入链），fake 仅外部
    // LlmProvider，证明同一 turn 内真实摘要组件确实发起一次摘要 Provider 调用并被后续请求消费。

    /**
     * 真实 CompactPrompt 构建的摘要请求的可识别字面量（两处私有常量，测试用字面量，勿 import 私有符号）：
     * 真实 {@code buildCompactPrompt()} = {@code NO_TOOLS_PREAMBLE + BASE_COMPACT_PROMPT + ...}，
     * 故请求以 no-tools 前导开头、并包含 BASE 首句（实测生产顺序，非「BASE 首句开头」）。
     */
    private static final String SUMMARY_NO_TOOLS_PREAMBLE_PREFIX =
        "CRITICAL: Respond with TEXT ONLY. Do NOT call any tools.";
    private static final String SUMMARY_REQUEST_PREFIX =
        "Your task is to create a detailed summary of the conversation so far";

    private static final String REAL_STREAM_SUMMARY_MARKER = "REAL_STREAM_SUMMARY_MARKER";

    /** 摘要请求判定：末条为真实 StreamCompactSummary 构建的 user 消息（含 BASE_COMPACT_PROMPT 首句）。 */
    private static boolean isSummaryRequest(List<ChatMessageDto> history) {
        if (history == null || history.isEmpty()) {
            return false;
        }
        ChatMessageDto last = history.get(history.size() - 1);
        return last != null && last.role() == Role.user && last.content() != null
            && last.content().contains(SUMMARY_REQUEST_PREFIX);
    }

    private static String lastUserContent(List<ChatMessageDto> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessageDto m = history.get(i);
            if (m != null && m.role() == Role.user && m.content() != null) {
                return m.content();
            }
        }
        return "";
    }

    /**
     * 独立 fake 外部 LlmProvider（仅外部 LLM 边界）：
     * <ul>
     *   <li>普通请求：前 N 次投 Read 工具调用（工具结果真实撑大下一请求 history），随后 stop；
     *       回填真实 usage（inputTokens=当前 history 估算），避免 usage-walk 上下文低估。</li>
     *   <li>摘要请求（末条 user 以真实 BASE_COMPACT_PROMPT 首句开头）：返回含
     *       {@link #REAL_STREAM_SUMMARY_MARKER} 的摘要文本（&lt;analysis&gt;/&lt;summary&gt;）。</li>
     * </ul>
     */
    private static final class RealStreamSummaryProvider implements LlmProvider {
        private final List<Path> files;
        final List<TurnRequest> requests = new CopyOnWriteArrayList<>();
        final List<Integer> summaryIndices = new CopyOnWriteArrayList<>();
        private final AtomicInteger normalSeq = new AtomicInteger();
        final AtomicInteger summaryCalls = new AtomicInteger();
        final AtomicInteger summaryInputTokens = new AtomicInteger();

        RealStreamSummaryProvider(List<Path> files) {
            this.files = files;
        }

        @Override public String type() { return "test-real-summary-stream"; }

        @Override
        public void stream(ProviderConfig config, String model, List<SystemPromptBlock> systemBlocks,
                           List<ChatMessageDto> history, ArrayNode tools, Integer maxOutputTokensOverride,
                           TaskBudgetParam taskBudget, String effortValue, String querySource,
                           Consumer<String> onChunk, Consumer<AssistantMessage> onAssistant,
                           Consumer<ToolUseBlock> onToolCall, Consumer<String> onReasoning,
                           Runnable onFallback, AbortController abortController,
                           Consumer<Throwable> onError, Runnable onComplete,
                           Boolean skipCacheWrite, LlmCallScope scope, StreamIdleControl idleControl) {
            List<ChatMessageDto> copy = history != null ? List.copyOf(history) : List.of();
            int pos = requests.size();
            requests.add(new TurnRequest(model, querySource, copy, abortController));

            if (isSummaryRequest(copy)) {
                summaryIndices.add(pos);
                summaryCalls.incrementAndGet();
                summaryInputTokens.set(tokensOf(copy));
                String summary = "<analysis>real-stream-summary</analysis><summary>"
                    + REAL_STREAM_SUMMARY_MARKER + "</summary>";
                if (onChunk != null) {
                    onChunk.accept(summary);
                }
                if (onAssistant != null) {
                    onAssistant.accept(new AssistantMessage(summary, "stop", List.of(), "", null,
                        new com.nexusai.application.agent.tool.AgentUsage(
                            tokensOf(copy), 24L, null, null, null, null, null)));
                }
                if (onComplete != null) {
                    onComplete.run();
                }
                return;
            }

            int n = normalSeq.incrementAndGet();
            com.nexusai.application.agent.tool.AgentUsage usage =
                new com.nexusai.application.agent.tool.AgentUsage(
                    Tokens.roughTokenCountEstimationForMessages(copy),
                    10L, null, null, null, null, null);
            String reply = "real-summary-growth-reply-" + n;
            if (n <= files.size()) {
                com.fasterxml.jackson.databind.node.ObjectNode input =
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
                input.put("file_path", files.get(n - 1).toString());
                if (onAssistant != null) {
                    onAssistant.accept(new AssistantMessage(reply, "tool_calls",
                        List.of(new ToolUseBlock("tu-" + n, "Read", input)), "", null, usage));
                }
            } else if (onAssistant != null) {
                onAssistant.accept(new AssistantMessage(reply, "stop", List.of(), "", null, usage));
            }
            if (onComplete != null) {
                onComplete.run();
            }
        }

        @Override public String chat(ProviderConfig config, String model, String sp, String userMessage) {
            return "chat-unused";
        }
    }

    /** 为本段独立 provider 提供工厂 seam（不改既有 {@code scriptedFactory}，避免影响旧 8 用例）。 */
    private static LlmProviderFactory providerFactoryFor(LlmProvider provider) {
        LlmProviderFactory factory = Mockito.mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(provider);
        when(factory.getProvider(any())).thenReturn(provider);
        return factory;
    }

    @Test
    @DisplayName("9 · 同一 turn 真实 StreamCompactSummary：摘要 Provider 调用恰 1 次 → 后续请求消费真实摘要、旧 raw 不回填")
    void sameTurn_realStreamCompactSummary_summaryProviderCallCapturedOnce() throws Exception {
        List<Path> files = writeToolGrowthFiles();
        RealStreamSummaryProvider provider = new RealStreamSummaryProvider(files);
        String model = "small-40k";

        // 真实摘要组件（唯一外部 fake = provider）；spy 仅做调用计数，callRealMethod，不 stub 结果。
        StreamCompactSummary realSummary = new StreamCompactSummary(
            () -> provider, () -> model, () -> new ProviderConfig("http://localhost", "test-key"));
        StreamCompactSummary summarySpy = Mockito.spy(realSummary);

        AutoCompactor ctxCompactor = requestLevelCompactor(60_000, summarySpy);

        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setSubagentExecutor(realSubagentExecutorWithCtxCompactor(
            providerFactoryFor(provider), model, ctxCompactor));
        spawner.setAutoCompactor(ctxCompactor);
        spawner.setCompactThresholdSystem(ctxCompactor.getThresholdSystem());

        SpawnInProcess.InProcessSpawnOutput out = spawnSingleTurn(spawner, model);
        assertThat(out.success()).as("spawn 成功: %s", out.error()).isTrue();
        AutonomousAgentLoop loop = spawner.registry().get(out.taskId()).orElseThrow();
        registerProducer(loop);
        cleanups.add(() -> spawner.registry().kill(out.taskId()));

        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline
                && (provider.requests.size() < 6 || !loop.isIdle())) {
            Thread.sleep(20);
        }
        assertThat(loop.isIdle()).as("单 turn 完成后必须 idle").isTrue();

        assertThat(provider.summaryCalls.get())
            .as("真实 StreamCompactSummary 摘要 Provider 调用必须恰好 1 次").isEqualTo(1);
        assertThat(provider.summaryIndices).hasSize(1);
        int summaryIdx = provider.summaryIndices.get(0);
        assertThat(summaryIdx).as("摘要调用必须落在同一 turn 请求序列中间（非首/非末）")
            .isBetween(1, provider.requests.size() - 1);

        List<ChatMessageDto> summaryHistory = provider.requests.get(summaryIdx).history();
        String summaryPrompt = lastUserContent(summaryHistory);
        assertThat(summaryPrompt)
            .as("摘要请求末条 user 必须由真实 CompactPrompt 构建（no-tools 前导开头）")
            .startsWith(SUMMARY_NO_TOOLS_PREAMBLE_PREFIX);
        assertThat(summaryPrompt)
            .as("摘要请求末条 user 必须包含真实 BASE_COMPACT_PROMPT 首句")
            .contains(SUMMARY_REQUEST_PREFIX);
        assertThat(summaryHistory)
            .as("摘要输入不得已经包含对外 summary marker（否则非真实摘要流）")
            .noneMatch(m -> m.content() != null && m.content().contains(REAL_STREAM_SUMMARY_MARKER));

        int firstNormalAfter = -1;
        for (int i = summaryIdx + 1; i < provider.requests.size(); i++) {
            if (!isSummaryRequest(provider.requests.get(i).history())) {
                firstNormalAfter = i;
                break;
            }
        }
        assertThat(firstNormalAfter).as("摘要之后必须存在正常请求消费 summary").isGreaterThan(summaryIdx);
        List<ChatMessageDto> compacted = provider.requests.get(firstNormalAfter).history();
        assertThat(compacted)
            .as("压缩后正常请求必须携带真实 StreamCompactSummary marker")
            .anyMatch(m -> m.isCompactSummary() && m.content().contains(REAL_STREAM_SUMMARY_MARKER));
        assertThat(compacted)
            .as("被压缩掉的 raw 工具结果不得回填").noneMatch(m ->
                m.content() != null && m.content().contains("PROBE_RAW_A_MARKER"));

        List<ChatMessageDto> lastNormal = null;
        for (int i = provider.requests.size() - 1; i >= 0; i--) {
            if (!isSummaryRequest(provider.requests.get(i).history())) {
                lastNormal = provider.requests.get(i).history();
                break;
            }
        }
        assertThat(lastNormal).as("必须存在正常请求").isNotNull();
        assertThat(lastNormal)
            .as("压缩后的后续正常请求仍以真实摘要为基线")
            .anyMatch(m -> m.isCompactSummary() && m.content().contains(REAL_STREAM_SUMMARY_MARKER))
            .noneMatch(m -> m.content() != null && m.content().contains("PROBE_RAW_A_MARKER"));

        int preCompactInputTokens = provider.summaryInputTokens.get();
        int lastTokens = tokensOf(lastNormal);
        int threshold = ctxCompactor.getThresholdSystem().getAutoCompactThreshold(model);
        assertThat(preCompactInputTokens).as("摘要输入必须达到 fixture 真实阈值")
            .isGreaterThanOrEqualTo(threshold);
        assertThat(lastTokens).as("摘要后请求预算必须小于摘要调用输入").isLessThan(preCompactInputTokens);
        assertThat(lastTokens).as("摘要后请求预算必须低于 fixture 真实阈值").isLessThan(threshold);

        Mockito.verify(summarySpy, Mockito.times(1))
            .summarize(Mockito.anyString(), Mockito.anyList(), Mockito.any());

        assertThat(loop.taskState().identity().agentId()).isEqualTo("alice@team-req");
        assertThat(loop.taskState().model()).isEqualTo(model);
        assertThat(provider.requests.get(firstNormalAfter).model()).isEqualTo(model);
        assertThat(provider.requests.get(firstNormalAfter).querySource())
            .as("正常请求沿用子代理 querySource").isEqualTo("agent:builtin:general-purpose");
        assertThat(provider.requests.get(summaryIdx).querySource())
            .as("摘要请求走 compact 源（真实 StreamCompactSummary）").isEqualTo("compact");

        System.out.println("REQ-D reqs=" + provider.requests.size() + " summaryIdx=" + summaryIdx
            + " preCompactInputTokens=" + preCompactInputTokens + " threshold=" + threshold
            + " lastTokens=" + lastTokens + " identity=" + loop.taskState().identity().agentId()
            + " normalQuerySource=" + provider.requests.get(firstNormalAfter).querySource()
            + " summaryQuerySource=" + provider.requests.get(summaryIdx).querySource());
    }
}
