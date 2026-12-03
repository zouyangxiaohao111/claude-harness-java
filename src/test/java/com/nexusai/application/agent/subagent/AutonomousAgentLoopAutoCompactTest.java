package com.nexusai.application.agent.subagent;

import com.nexusai.application.agent.compact.AutoCompactor;
import com.nexusai.application.agent.compact.CompactBoundaryMessage;
import com.nexusai.application.agent.compact.CompactConversation;
import com.nexusai.application.agent.compact.CompactEnvProperties;
import com.nexusai.application.agent.compact.CompactThresholdSystem;
import com.nexusai.application.agent.compact.Tokens;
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
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ContentReplacementState;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.SubagentExecutor;
import com.nexusai.infra.util.AbortControllerFactory;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fix-Compact · AutonomousAgentLoop 真实 auto-compact + 隔离 + PreCompact 阻断契约测试。
 */
@DisplayName("Fix-Compact · AutonomousAgentLoop 真实 auto-compact 契约")
class AutonomousAgentLoopAutoCompactTest {

    private static List<AgentMessage> buildTurnsWithTools(int turns, String markerPrefix, int payloadChars) {
        List<AgentMessage> msgs = new ArrayList<>(turns * 3);
        OffsetDateTime base = OffsetDateTime.now().minusMinutes(turns + 1L);
        String body = "payload-".repeat(Math.max(1, payloadChars / 8));
        for (int i = 0; i < turns; i++) {
            String tuId = "tu-" + markerPrefix + "-" + i;
            msgs.add(new AgentMessage(
                "user", markerPrefix + "-user-" + i + " " + body, false, "alice@t1", true,
                "u-" + markerPrefix + "-" + i, null, List.of(), null,
                base.plusSeconds(i * 3L).toString(), null, false, "user", null, null));
            msgs.add(new AgentMessage(
                "assistant", markerPrefix + "-asst-" + i, false, "alice@t1", true,
                "a-" + markerPrefix + "-" + i, null,
                List.of(new AgentMessage.ToolCallInfo(tuId, "Read", "{\"path\":\"/tmp/f" + i + "\"}")),
                null, base.plusSeconds(i * 3L + 1L).toString(), null, false, "assistant", null, null));
            msgs.add(new AgentMessage(
                "tool", markerPrefix + "-tool-" + i + " " + body, false, "alice@t1", true,
                "t-" + markerPrefix + "-" + i, null, List.of(), tuId,
                base.plusSeconds(i * 3L + 2L).toString(), null, false, null, null, null));
        }
        return msgs;
    }

    private static AutoCompactor realAutoCompactor(
            Map<String, Integer> modelWindows,
            AutoCompactor.CompactCallback summaryCallback) {
        AutoCompactor compactor = new AutoCompactor(Tokens::roughTokenCountEstimationForMessages, summaryCallback);
        CompactThresholdSystem ts = new CompactThresholdSystem(new CompactEnvProperties());
        ts.setModelContextWindowResolver(m -> modelWindows.getOrDefault(m, 200_000));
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

    private static AutonomousAgentLoop newTeammateLoop(String name, String team, String sessionId, String model) {
        String agentId = name + "@" + team;
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        loop.setAgentId(agentId);
        loop.setAgentName(name);
        loop.setTeamName(team);
        loop.setTaskListId(sessionId);
        loop.setModel(model);
        AbortControllerFactory.AbortControllerRef ac = AbortControllerFactory.create();
        loop.setAbortController(ac);
        TeammateIdentity id = new TeammateIdentity(agentId, name, team, "blue", false, sessionId);
        loop.setTaskState(new InProcessTeammateTaskState(
            "t-" + name, id, "init", model, false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(),
            false, false, 0, 0, ac, null, () -> {}, new ArrayList<>(), List.of()));
        loop.setLeaderParentTuc(ToolUseContext.of(
            null, sessionId, PermissionMode.DEFAULT, List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(), false, "", null,
            null, null, null, null, null, null, null));
        return loop;
    }

    @Test
    @DisplayName("contentReplacementState: set/get 往返（per-teammate 跨 turn 持久化载体）")
    void contentReplacementState_roundTrip() {
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        ContentReplacementState state = ContentReplacementState.create();
        loop.setContentReplacementState(state);

        assertThat(loop.contentReplacementState()).isSameAs(state);
    }

    @Test
    @DisplayName("maybeAutoCompact: contentReplacementState==null 仍按阈值执行真实压缩且不凭空造 state（对齐 CC exe=392323468/392324170）")
    void maybeAutoCompact_nullReplacementState_stillCompactsRealHistoryWithoutFabricatingState() {
        AutonomousAgentLoop loop = newTeammateLoop("alice", "t1", "sess-null-crs", "small-model");
        loop.setContentReplacementState(null);
        // small-model 50k 窗 -> threshold = 50_000 - 20_000 - 13_000 = 17_000
        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, msgs, ctx) -> new CompactConversation.SummaryResult("<summary>NULL_CRS_REAL_SUMMARY</summary>", null));
        loop.setAutoCompactor(compactor);
        loop.setCompactThresholdSystem(compactor.getThresholdSystem());
        loop.setResumeMessages(buildTurnsWithTools(60, "ncrs", 1_000));

        loop.maybeAutoCompact();

        List<ChatMessageDto> after = loop.allMessages();
        assertThat(after).as("即便 contentReplacementState 为 null，超阈值仍必须触发真实压缩")
            .anyMatch(m -> m.role() == Role.system && CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(after)
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("NULL_CRS_REAL_SUMMARY"));
        assertThat(Tokens.roughTokenCountEstimationForMessages(after))
            .as("压缩后 token 必须显著低于阈值")
            .isLessThan(compactor.getThresholdSystem().getAutoCompactThreshold("small-model"));
        assertThat(loop.contentReplacementState())
            .as("原 state 为 null 时不得凭空创建 state（CC if (_) _ = jqr()）")
            .isNull();
    }

    @Test
    @DisplayName("maybeAutoCompact: token 超阈值 → 真实压缩产出 boundary+summary 且 reset contentReplacementState")
    void maybeAutoCompact_overThreshold_resetsState() {
        AutonomousAgentLoop loop = newTeammateLoop("alice", "t1", "sess-over", "small-model");
        ContentReplacementState original = ContentReplacementState.create();
        original.markSeen("tool-1");
        original.recordReplacement("tool-1", "preview-text");
        loop.setContentReplacementState(original);

        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, msgs, ctx) -> new CompactConversation.SummaryResult("<summary>OVER_THRESHOLD_SUMMARY</summary>", null));
        loop.setAutoCompactor(compactor);
        loop.setCompactThresholdSystem(compactor.getThresholdSystem());
        List<AgentMessage> initial = buildTurnsWithTools(60, "over", 1_000);
        loop.setResumeMessages(initial);

        loop.maybeAutoCompact();

        List<ChatMessageDto> compacted = loop.allMessages();
        assertThat(compacted).anyMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(compacted).anyMatch(m -> m.isCompactSummary() && m.content().contains("OVER_THRESHOLD_SUMMARY"));
        assertThat(compacted.size()).isLessThan(initial.size());

        ContentReplacementState reset = loop.contentReplacementState();
        assertThat(reset).as("reset 后必须为非 null 新实例").isNotNull();
        assertThat(reset).as("reset 后必须是新实例（清 stale Map 条目）").isNotSameAs(original);
        assertThat(reset.isSeen("tool-1")).as("reset 后旧 seen 条目必须清空").isFalse();
    }

    @Test
    @DisplayName("maybeAutoCompact: token 未超阈值 → 不压缩、保留原 allMessages 与同一 contentReplacementState 实例")
    void maybeAutoCompact_underThreshold_keepsState() {
        AutonomousAgentLoop loop = newTeammateLoop("alice", "t1", "sess-under", "large-model");
        ContentReplacementState original = ContentReplacementState.create();
        original.markSeen("tool-1");
        loop.setContentReplacementState(original);

        AtomicInteger summarizeCalls = new AtomicInteger();
        AutoCompactor compactor = realAutoCompactor(
            Map.of("large-model", 200_000),
            (p, msgs, ctx) -> {
                summarizeCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>SHOULD_NOT_RUN</summary>", null);
            });
        loop.setAutoCompactor(compactor);
        loop.setCompactThresholdSystem(compactor.getThresholdSystem());
        loop.setResumeMessages(buildTurnsWithTools(2, "small", 80));

        loop.maybeAutoCompact();

        assertThat(summarizeCalls.get()).isZero();
        assertThat(loop.allMessages()).hasSize(6);
        assertThat(loop.allMessages()).noneMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(loop.contentReplacementState()).as("未达阈值必须保留同一实例").isSameAs(original);
        assertThat(loop.contentReplacementState().isSeen("tool-1")).isTrue();
    }

    @Test
    @DisplayName("60 轮完整历史超阈值（UI cap-50 镜像不足阈值）→ 真 AutoCompactor/CompactConversation 绕 SM 压缩 + 下轮入参替换 + A/B 严格隔离")
    void teammateAutoCompact_runsRealAutoCompactorPipelineBeyondCap50AndPreservesIsolation(@TempDir Path smDir) throws Exception {
        // 准备可用的 SessionMemory 文件以证明 teammate 绕过 SM 优先分支直通 AUTO
        SessionMemoryService smService = new SessionMemoryService(smDir);
        smService.setSmSessionMemoryEnabled(true);
        smService.setSmCompactEnabled(true);
        Path smFile = smDir.resolve("sess-iso").resolve("session-memory").resolve("summary.md");
        Files.createDirectories(smFile.getParent());
        Files.writeString(smFile, "# Session Title\nSM_SHOULD_BE_BYPASSED\n# Current State\nrunning\n");

        AutoCompactor sharedCompactor = realAutoCompactor(
            Map.of("small-model", 50_000, "large-model", 200_000),
            (p, msgs, ctx) -> new CompactConversation.SummaryResult(
                "<summary>ALICE_REAL_SUMMARY_AFTER_60_TURNS</summary>", null));
        sharedCompactor.setSessionMemoryService(smService);

        AutonomousAgentLoop alice = newTeammateLoop("alice", "t1", "sess-iso", "small-model");
        AutonomousAgentLoop bob = newTeammateLoop("bob", "t1", "sess-iso", "large-model");
        ContentReplacementState aliceCrs = ContentReplacementState.create();
        aliceCrs.markSeen("alice-tool-old");
        ContentReplacementState bobCrs = ContentReplacementState.create();
        bobCrs.markSeen("bob-tool-keep");
        alice.setContentReplacementState(aliceCrs);
        bob.setContentReplacementState(bobCrs);
        alice.setAutoCompactor(sharedCompactor);
        bob.setAutoCompactor(sharedCompactor);

        // 60 轮 = 180 条消息（含 tool_calls + tool_result），完整历史 > 17k 阈值，而 cap-50 UI 镜像为空/极小（远低于阈值）
        List<AgentMessage> sixtyTurns = buildTurnsWithTools(60, "alice60", 1_000);
        alice.setResumeMessages(sixtyTurns);
        bob.setResumeMessages(buildTurnsWithTools(5, "bob5", 1_000));
        // 往 alice UI 镜像只塞 50 条短文本（镜像总估算 < 500 tokens << 17_000）
        for (int i = 0; i < 60; i++) {
            alice.injectUserMessage("short-" + i);
        }
        int mirrorTokens = alice.messages().stream().mapToInt(Tokens::roughTokenCountEstimation).sum();
        int threshold = sharedCompactor.getThresholdSystem().getAutoCompactThreshold("small-model");
        assertThat(mirrorTokens).as("前置：cap-50 UI 镜像估算必须远低于阈值").isLessThan(threshold);

        int preTokens = Tokens.roughTokenCountEstimationForMessages(
            sixtyTurns.stream().map(m -> new ChatMessageDto(
                m.uuid(), "sess-iso", Role.valueOf(m.role()), null, m.content(), null, null, null,
                null, null, null, OffsetDateTime.now(), m.toolCallId(), null, null, List.of(), List.of())).toList());
        assertThat(preTokens).as("前置：完整 180 条历史必须高于阈值").isGreaterThan(threshold);

        // 捕获下一轮 executeTeammateTurn 实际收到的 forkParams.resumedMessages()
        AtomicReference<SubagentExecutor.ForkPathParams> capturedForkParams = new AtomicReference<>();
        SubagentExecutor capturingExecutor = new SubagentExecutor(
                new com.nexusai.application.agent.tool.ToolRegistry(), null, null, null, null, "small-model", "sys") {
            @Override
            public SubagentResult executeTeammateTurn(
                    String prompt, String subagentType, String modelOverride,
                    ForkPathParams forkParams, java.util.function.Consumer<com.nexusai.application.agent.tool.impl.SubagentMessage> messageSink,
                    AbortController abortControllerOverride, ToolUseContext parentTucOverride,
                    TeammateIdentity teammateIdentityOverride, String effortOverride,
                    PermissionMode permissionModeOverride) {
                capturedForkParams.set(forkParams);
                return SubagentResult.completed("next-turn-ok", 0, 1L, "alice@t1");
            }
        };
        alice.setSubagentExecutor(capturingExecutor);

        // 先压缩，再执行下一轮
        alice.maybeAutoCompact();
        bob.maybeAutoCompact();
        alice.runOneTurn("follow-up after compact", AbortControllerFactory.create());

        // (a) 压缩产物真实包含 compact_boundary + isCompactSummary=true，未走 SM，token 显著下降
        List<ChatMessageDto> aliceAfter = alice.allMessages();
        assertThat(aliceAfter).anyMatch(m -> m.role() == Role.system
            && CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(aliceAfter).anyMatch(m -> m.isCompactSummary()
            && m.content().contains("ALICE_REAL_SUMMARY_AFTER_60_TURNS")
            && !m.content().contains("SM_SHOULD_BE_BYPASSED"));
        int postTokens = Tokens.roughTokenCountEstimationForMessages(aliceAfter);
        assertThat(postTokens).as("压缩后 token 必须显著下降").isLessThan(preTokens);

        // (b) alice contentReplacementState 被重置为新空实例
        assertThat(alice.contentReplacementState()).isNotNull().isNotSameAs(aliceCrs);
        assertThat(alice.contentReplacementState().isSeen("alice-tool-old")).isFalse();

        // (c) 下一轮 executeTeammateTurn 实际收到的 resumedMessages 为压缩后新历史，而非原始 60 轮
        SubagentExecutor.ForkPathParams fp = capturedForkParams.get();
        assertThat(fp).isNotNull();
        assertThat(fp.resumedMessages()).isNotNull();
        assertThat(fp.resumedMessages().size()).isLessThan(sixtyTurns.size());
        assertThat(fp.resumedMessages())
            .anyMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(fp.resumedMessages())
            .anyMatch(m -> CompactConversation.SUMMARY_SUBTYPE.equals(m.subtype())
                && m.content().contains("ALICE_REAL_SUMMARY_AFTER_60_TURNS"));
        assertThat(fp.resumedMessages())
            .noneMatch(m -> m.content().contains("alice60-user-0"));

        // (d) bob 历史与状态零变化
        assertThat(bob.allMessages()).hasSize(15);
        assertThat(bob.allMessages()).noneMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(bob.contentReplacementState()).isSameAs(bobCrs);
        assertThat(bob.contentReplacementState().isSeen("bob-tool-keep")).isTrue();
    }

    @Test
    @DisplayName("PreCompact hook 阻断：保留完整原历史、不重置 contentReplacementState、不递增失败计数、本轮正常续跑且不重试")
    void teammateAutoCompact_preCompactBlockedContinuesTurnUncompactedWithoutSwallowingMessages() {
        HookRegistry hookRegistry = blockingPreCompactHookRegistry("precompact-policy-denied");

        AtomicInteger summarizeCalls = new AtomicInteger();
        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, msgs, ctx) -> {
                summarizeCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>MUST_NOT_SUMMARIZE</summary>", null);
            });

        AutonomousAgentLoop loop = newTeammateLoop("alice", "t1", "sess-hook", "small-model");
        ContentReplacementState crs = ContentReplacementState.create();
        crs.markSeen("keep-after-block");
        loop.setContentReplacementState(crs);
        loop.setAutoCompactor(compactor);
        loop.setHookRegistry(hookRegistry);

        List<AgentMessage> initial = buildTurnsWithTools(60, "blk", 1_000);
        loop.setResumeMessages(initial);

        AtomicReference<List<AgentMessage>> turnReceivedHistory = new AtomicReference<>();
        loop.setSubagentExecutor(new SubagentExecutor(
                new com.nexusai.application.agent.tool.ToolRegistry(), null, null, null, null, "small-model", "sys") {
            @Override
            public SubagentResult executeTeammateTurn(
                    String prompt, String subagentType, String modelOverride,
                    ForkPathParams forkParams, java.util.function.Consumer<com.nexusai.application.agent.tool.impl.SubagentMessage> messageSink,
                    AbortController abortControllerOverride, ToolUseContext parentTucOverride,
                    TeammateIdentity teammateIdentityOverride, String effortOverride,
                    PermissionMode permissionModeOverride) {
                turnReceivedHistory.set(forkParams != null ? forkParams.resumedMessages() : List.of());
                return SubagentResult.completed("turn-ok-uncompacted", 0, 1L, "alice@t1");
            }
        });

        loop.maybeAutoCompact();
        boolean workAborted = loop.runOneTurn("continue work", AbortControllerFactory.create());

        assertThat(summarizeCalls.get()).as("PreCompact 阻断后绝不可调用摘要器").isZero();
        assertThat(workAborted).isFalse();
        assertThat(loop.allMessages()).as("原历史一条不丢").hasSize(initial.size());
        assertThat(loop.allMessages()).noneMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(loop.contentReplacementState()).as("阻断后不得重置 contentReplacementState").isSameAs(crs);
        assertThat(loop.contentReplacementState().isSeen("keep-after-block")).isTrue();
        assertThat(loop.autoCompactTracking().getConsecutiveFailures()).as("hook 阻断不计入熔断失败数").isZero();
        assertThat(turnReceivedHistory.get()).as("本轮 runOneTurn 带着完整未压缩历史照常执行").hasSize(initial.size());
    }

    @Test
    @DisplayName("全局 DISABLE_COMPACT=1 或 autoCompactEnabled=false 时跳过压缩、不重置 contentReplacementState")
    void teammateAutoCompact_disableCompactSkipsCompaction() {
        AtomicInteger summarizeCalls = new AtomicInteger();
        AutoCompactor envDisabled = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, msgs, ctx) -> {
                summarizeCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>DISABLED</summary>", null);
            });
        envDisabled.setEnvProvider(k -> "DISABLE_COMPACT".equals(k) ? "1" : null);

        AutonomousAgentLoop loop1 = newTeammateLoop("alice", "t1", "sess-dis-1", "small-model");
        ContentReplacementState crs1 = ContentReplacementState.create();
        crs1.markSeen("stay-1");
        loop1.setContentReplacementState(crs1);
        loop1.setAutoCompactor(envDisabled);
        loop1.setResumeMessages(buildTurnsWithTools(60, "dis1", 1_000));

        loop1.maybeAutoCompact();

        assertThat(summarizeCalls.get()).isZero();
        assertThat(loop1.allMessages()).hasSize(180);
        assertThat(loop1.contentReplacementState()).isSameAs(crs1);

        // 也验证全局 autoCompactEnabled=false 开关被尊重
        AutoCompactor globalOff = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, msgs, ctx) -> {
                summarizeCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>OFF</summary>", null);
            });
        globalOff.setAutoCompactEnabled(false);

        AutonomousAgentLoop loop2 = newTeammateLoop("bob", "t1", "sess-dis-2", "small-model");
        ContentReplacementState crs2 = ContentReplacementState.create();
        loop2.setContentReplacementState(crs2);
        loop2.setAutoCompactor(globalOff);
        loop2.setResumeMessages(buildTurnsWithTools(60, "dis2", 1_000));

        loop2.maybeAutoCompact();

        assertThat(summarizeCalls.get()).isZero();
        assertThat(loop2.allMessages()).hasSize(180);
        assertThat(loop2.contentReplacementState()).isSameAs(crs2);
    }

    @Test
    @DisplayName("非阻断压缩异常仅递增本成员熔断计数（3 次开闸）不串成员 B；生命周期 abort 中断不改状态")
    void teammateAutoCompact_failureBreakerPerMemberAndAbortClean() {
        AtomicInteger callsA = new AtomicInteger();
        AtomicInteger callsB = new AtomicInteger();
        AutoCompactor shared = realAutoCompactor(
            Map.of("small-model", 50_000),
            (p, msgs, ctx) -> {
                if ("alice@t1".equals(ctx.getAgentId())) {
                    callsA.incrementAndGet();
                    throw new RuntimeException("upstream-500");
                }
                callsB.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>BOB_OK</summary>", null);
            });

        AutonomousAgentLoop alice = newTeammateLoop("alice", "t1", "sess-brk", "small-model");
        AutonomousAgentLoop bob = newTeammateLoop("bob", "t1", "sess-brk", "small-model");
        ContentReplacementState aliceCrs = ContentReplacementState.create();
        alice.setContentReplacementState(aliceCrs);
        alice.setAutoCompactor(shared);
        bob.setAutoCompactor(shared);
        alice.setResumeMessages(buildTurnsWithTools(60, "fa", 1_000));
        bob.setResumeMessages(buildTurnsWithTools(60, "fb", 1_000));

        // alice 连续失败 3 次后熔断打开，第 4 次跳过调用
        for (int i = 0; i < 4; i++) {
            alice.maybeAutoCompact();
        }
        assertThat(callsA.get()).as("第 4 次必须被本成员熔断器拦住").isEqualTo(3);
        assertThat(alice.autoCompactTracking().getConsecutiveFailures()).isEqualTo(3);
        assertThat(alice.contentReplacementState()).isSameAs(aliceCrs);

        // bob 不受 alice 熔断影响，正常压缩成功
        bob.maybeAutoCompact();
        assertThat(callsB.get()).isEqualTo(1);
        assertThat(bob.autoCompactTracking().getConsecutiveFailures()).isZero();
        assertThat(bob.allMessages()).anyMatch(m -> m.isCompactSummary() && m.content().contains("BOB_OK"));

        // 生命周期 abort 期间跳过压缩、不改状态
        AutonomousAgentLoop abortedLoop = newTeammateLoop("carol", "t1", "sess-abt", "small-model");
        AtomicInteger abortCalls = new AtomicInteger();
        abortedLoop.setAutoCompactor(realAutoCompactor(Map.of("small-model", 50_000), (p, m, c) -> {
            abortCalls.incrementAndGet();
            return new CompactConversation.SummaryResult("<summary>NO</summary>", null);
        }));
        abortedLoop.setResumeMessages(buildTurnsWithTools(60, "abt", 1_000));
        abortedLoop.taskState().abortController().abort("killed");

        abortedLoop.maybeAutoCompact();
        assertThat(abortCalls.get()).isZero();
    }

    @Test
    @DisplayName("同享 AutoCompactor 上成员 A/B 按各自模型窗口独立判定阈值（small-model 压、large-model 不压）")
    void teammateAutoCompact_modelThresholdDiffersPerMemberOnSharedCompactor() {
        Map<String, Integer> windows = new HashMap<>();
        windows.put("small-50k", 50_000);   // threshold = 17_000
        windows.put("large-200k", 200_000); // threshold = 167_000
        AutoCompactor shared = realAutoCompactor(
            windows,
            (p, msgs, ctx) -> new CompactConversation.SummaryResult("<summary>MODEL_SCOPED_" + ctx.getModel() + "</summary>", null));

        AutonomousAgentLoop smallMember = newTeammateLoop("alice", "t1", "sess-mdl", "small-50k");
        AutonomousAgentLoop largeMember = newTeammateLoop("bob", "t1", "sess-mdl", "large-200k");
        smallMember.setAutoCompactor(shared);
        largeMember.setAutoCompactor(shared);

        // 相同历史（约 30k tokens）：高于 small-50k 的 17k，低于 large-200k 的 167k
        List<AgentMessage> sharedHistory = buildTurnsWithTools(60, "mdl", 1_000);
        smallMember.setResumeMessages(sharedHistory);
        largeMember.setResumeMessages(sharedHistory);

        smallMember.maybeAutoCompact();
        largeMember.maybeAutoCompact();

        assertThat(smallMember.allMessages())
            .anyMatch(m -> m.isCompactSummary() && m.content().contains("MODEL_SCOPED_small-50k"));
        assertThat(largeMember.allMessages())
            .hasSize(sharedHistory.size())
            .noneMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
    }

    @Test
    @DisplayName("基于当前实际上下文 token 估计（而非累计终身 usage）判定触发：多轮累计 usage 高但当前上下文小不误触")
    void teammateAutoCompact_usesCurrentContextTokensNotCumulativeLifetimeUsage() {
        // small-50k 阈值 = 17_000；若错用累计终身 usage（10 轮 × 5_000 = 50_000）会误触，
        // 而真实当前上下文（末条 assistant usage 1_500 + 尾部小消息）远低于 17_000，绝不误触。
        AtomicInteger summarizeCalls = new AtomicInteger();
        AutoCompactor compactor = realAutoCompactor(
            Map.of("small-50k", 50_000),
            (p, msgs, ctx) -> {
                summarizeCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>FALSE_TRIGGER</summary>", null);
            });

        AutonomousAgentLoop loop = newTeammateLoop("alice", "t1", "sess-cur-ctx", "small-50k");
        loop.setAutoCompactor(compactor);
        loop.setCompactThresholdSystem(compactor.getThresholdSystem());
        ContentReplacementState crs = ContentReplacementState.create();
        loop.setContentReplacementState(crs);

        // 模拟 10 轮短消息通过真实 SubagentResult.finalMessages 写回（累计 usage 很高，当前上下文很小）
        List<ChatMessageDto> currentContext = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            currentContext.add(new ChatMessageDto(
                "cu-" + i, "sess-cur-ctx", Role.user, "user", "short-q-" + i, null, null, null,
                null, null, null, OffsetDateTime.now(), null, null, null, List.of(), List.of()));
            currentContext.add(new ChatMessageDto(
                "ca-" + i, "sess-cur-ctx", Role.assistant, "assistant", "short-a-" + i, null, null, null,
                1_200, 300, null, OffsetDateTime.now(), null, null, null, List.of(), List.of()));
        }
        loop.setSubagentExecutor(new SubagentExecutor(
                new com.nexusai.application.agent.tool.ToolRegistry(), null, null, null, null, "small-50k", "sys") {
            @Override
            public SubagentResult executeTeammateTurn(
                    String prompt, String subagentType, String modelOverride,
                    ForkPathParams forkParams, java.util.function.Consumer<com.nexusai.application.agent.tool.impl.SubagentMessage> messageSink,
                    AbortController abortControllerOverride, ToolUseContext parentTucOverride,
                    TeammateIdentity teammateIdentityOverride, String effortOverride,
                    PermissionMode permissionModeOverride) {
                return SubagentResult.completed("ok", 0, 1L, "alice@t1", 50_000L,
                    com.nexusai.application.agent.tool.AgentUsage.fromInputOutput(40_000, 10_000),
                    currentContext);
            }
        });

        loop.runOneTurn("turn-1", AbortControllerFactory.create());
        loop.maybeAutoCompact();

        assertThat(summarizeCalls.get())
            .as("累计终身 usage 虽达 50k，但当前实际上下文仅 ~1.5k << 17k，不得误触发压缩")
            .isZero();
        assertThat(loop.allMessages()).hasSize(20)
            .noneMatch(m -> CompactBoundaryMessage.SUBTYPE_COMPACT_BOUNDARY.equals(m.subtype()));
        assertThat(loop.contentReplacementState()).isSameAs(crs);
    }
}
