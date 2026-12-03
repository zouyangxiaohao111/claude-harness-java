package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.agent.CwdResolution;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.loop.AgentLoopContextFactory;
import com.nexusai.application.agent.messaging.MessageRecipientResolver;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.prompt.SystemPromptBlock;
import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.subagent.AgentDefinition;
import com.nexusai.application.agent.subagent.AgentMessage;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.subagent.ResumeQuota;
import com.nexusai.application.agent.subagent.ResumeService;
import com.nexusai.application.agent.subagent.SpawnInProcessTeammateRelauncher;
import com.nexusai.application.agent.subagent.TeammateRelauncher;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.tool.ToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.common.SessionKeys;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmCallScope;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.infra.llm.StreamIdleControl;
import com.nexusai.infra.llm.TaskBudgetParam;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.test.support.SessionProjectRootTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * [fix-resume + followup] 全链路真实闭环回归（零覆写 executeTeammateTurn、零抛错绕 LLM、零省略注入落 stub，仅 fake 外部 LlmProvider 边界）：
 * 1. 6 字段端到端直穿真实 SubagentExecutor -> LlmAgentLoop -> LlmProvider & baseTuc（含 ProbeInspect 工具、.jsonl 历史、稳定键无随机文件、轮末不标 finished、markRevived、更新后 leader cwd）；
 * 2. 稳定 agentIdOverride 首启 SubagentStart + 真实 LLM 闭环 + 零工具拒启门（首次 spawn 拒 vs 有历史真 resume 豁免 vs 空历史 resume 拒）+ 非 teammate 对照仍写 finished；
 * 3. bypassPermissions 剥离 + CC d(leaderMode, planModeRequired) + modePickedByPerson 全 5 场景实测；
 * 4. 4 态历史（MISSING/EMPTY/CORRUPT/IO_ERROR）+ 坏历史不覆写（SHA-256 不变）+ stale 帧不动；
 * 5. 门序（同会话活体优先 -> diskless -> meta_unreadable -> no_team_context）与禁止 NO_SESSION/user.dir 绕门；
 * 6. A/B 双会话隔离（真实 .jsonl 历史 + 真实 SubagentExecutor -> LlmProvider & baseTuc 消费 + 配额隔离）；
 * 7. 跨 owner 硬阻断（SpawnInProcess / 公开 Relauncher / SendMessage 活体前置 / Gate3 全部拒绝且 config 字节/名册/注册表/loop/meta/inbox 全不变 + 同 owner 正常成功对照）。
 */
@DisplayName("[fix-resume] Teammate 恢复全链真实闭环（Provider/baseTuc/首启/bypass/4态/门序/双会话/跨owner硬阻断）")
class TeammateResumeIsolationAndConfigTest {

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final List<Runnable> cleanups = new ArrayList<>();

    private record LlmBoundaryCall(String model, String effort, List<ChatMessageDto> history) {}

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
        SessionCwdHolder.reset();
        SessionProjectRootTestSupport.clearNoDatabase();
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 1. 6 字段端到端直穿真实 SubagentExecutor -> LlmAgentLoop -> LlmProvider & baseTuc
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("1 · 6 字段端到端直穿真实 Provider & baseTuc：稳定键无随机文件 + .jsonl 消费 + 更新 leader cwd + 轮末不标 finished + markRevived")
    void endToEnd_fullClosedLoopToRealLlmBoundaryAndBaseTuc() throws Exception {
        String sessionId = "sess-llm-e2e-1";
        String team = "team-llm-e2e";
        String agentId = "alice@" + team;
        Path cwd1 = tempDir.resolve("cwd-v1");
        Path cwd2 = tempDir.resolve("cwd-v2");
        Files.createDirectories(cwd1);
        Files.createDirectories(cwd2);
        String cwd1Str = cwd1.toAbsolutePath().normalize().toString();
        String cwd2Str = cwd2.toAbsolutePath().normalize().toString();
        SessionCwdHolder.set(sessionId, cwd1Str);
        SessionCwdHolder.setOriginalCwd(sessionId, cwd1Str);

        Path realSessionDir = ResumeService.resolveSessionDir(sessionId);
        Path subagentsDir = realSessionDir.resolve(sessionId).resolve("subagents");
        Files.createDirectories(subagentsDir);
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getMetadataPath(realSessionDir, sessionId, agentId));
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(realSessionDir, sessionId, agentId));
            } catch (Exception ignored) {
                // ignore
            }
        });
        writeTeamConfig(team, sessionId, "team-lead");

        AtomicReference<ToolUseContext> capturedToolCtx = new AtomicReference<>();
        Tool probeTool = newProbeTool("ProbeInspect", capturedToolCtx);

        List<LlmBoundaryCall> llmCalls = new CopyOnWriteArrayList<>();
        AtomicInteger callSeq = new AtomicInteger();
        CountDownLatch initTurnFinished = new CountDownLatch(1);
        CountDownLatch resumedTurnFinished = new CountDownLatch(1);
        AtomicInteger phase = new AtomicInteger(1);

        LlmProvider fakeProvider = newScriptedProvider(llmCalls, (modelName, effort, history, onChunk, onAssistant, onToolCall, onComplete) -> {
            if (phase.get() == 2 && callSeq.incrementAndGet() == 1) {
                ToolUseBlock tb = new ToolUseBlock("tu-probe-1", "ProbeInspect", json.createObjectNode());
                if (onToolCall != null) onToolCall.accept(tb);
                if (onAssistant != null) onAssistant.accept(new AssistantMessage("", "tool_use", List.of(tb), ""));
                if (onComplete != null) onComplete.run();
            } else {
                if (onChunk != null) onChunk.accept("answer-phase-" + phase.get());
                if (onAssistant != null) {
                    onAssistant.accept(new AssistantMessage("answer-phase-" + phase.get(), "stop", List.of(), ""));
                }
                if (onComplete != null) onComplete.run();
                if (phase.get() == 1) initTurnFinished.countDown();
                if (phase.get() == 2) resumedTurnFinished.countDown();
            }
        });

        SubagentExecutor realExecutor = buildRealSubagentExecutor(
            ToolRegistry.from(List.of(probeTool)), new HookRegistry(), fakeProvider);

        TaskFrameworkService framework = new TaskFrameworkService(new SdkEventQueue());
        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> realSessionDir);
        TeamHelpers teamHelpers = new TeamHelpers();

        SpawnInProcess spawner = new SpawnInProcess(framework);
        spawner.setTeamHelpers(teamHelpers);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionDirResolver(s -> realSessionDir);
        spawner.setSubagentExecutor(realExecutor);
        cleanups.add(() -> spawner.registry().cleanupSession(sessionId));

        // 1) 首次 spawn 落真实 10 键 MetaExtras 并走完首轮真实 LLM 调用
        SpawnInProcess.InProcessSpawnOutput first = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig(
                "alice", team, "initial spawn", "blue", true, "opus-boundary-test",
                "code-reviewer", cwd1Str, null, "high", null, false),
            new SpawnInProcess.SpawnContext(sessionId, "tu-init"));
        assertThat(first.success()).isTrue();
        assertThat(initTurnFinished.await(8, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(150);

        // 退役 + 写入真实先序 .jsonl 历史 + 标记终态 finished:true
        spawner.registry().kill(first.taskId());
        spawner.registry().evictTerminalTask(first.taskId());
        names.retireAgent(sessionId, "alice", agentId, "completed", null);

        AgentTranscript.recordSidechainTranscript(realSessionDir, sessionId, agentId, List.of(
            msg("user", "prior-history-user-msg"),
            msg("assistant", "prior-history-assistant-msg")));
        assertThat(AgentTranscript.markFinished(realSessionDir, sessionId, agentId)).isTrue();

        // 更新当前 leader 会话 cwd 到 cwd2
        SessionCwdHolder.set(sessionId, cwd2Str);

        // 2) 经真实 SendMessageTool -> SpawnInProcessTeammateRelauncher -> SpawnInProcess -> AutonomousAgentLoop -> SubagentExecutor -> LlmAgentLoop 重拉
        SpawnInProcessTeammateRelauncher realRelauncher = new SpawnInProcessTeammateRelauncher();
        realRelauncher.setSpawnInProcess(spawner);
        BackgroundTaskRunner bgRunner = mock(BackgroundTaskRunner.class);
        when(bgRunner.getTask(agentId)).thenReturn(Optional.empty());
        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(names);

        SendMessageTool sendTool = new SendMessageTool(teamHelpers);
        sendTool.setRecipientResolver(resolver);
        sendTool.setAgentNameRegistry(names);
        sendTool.setSpawnInProcess(spawner);
        sendTool.setBackgroundTaskRunner(bgRunner);
        sendTool.setSessionDirResolver(s -> realSessionDir);
        sendTool.setTeammateRelauncher(realRelauncher);

        llmCalls.clear();
        callSeq.set(0);
        phase.set(2);
        AgentToolResult<?> res = sendTool.execute(block("alice", "resumed-llm-boundary-prompt"), teamCtx(team, sessionId));
        JsonNode out = json.readTree(String.valueOf(res.data()));
        assertThat(out.get("success").asBoolean()).isTrue();
        assertThat(out.get("agentId").asText()).isEqualTo(agentId);

        assertThat(resumedTurnFinished.await(8, TimeUnit.SECONDS))
            .as("真实 SubagentExecutor -> LlmAgentLoop -> LlmProvider 恢复轮必须执行完毕")
            .isTrue();

        // 核验真实 LLM 边界收到的 model / effort / 历史 + 新 prompt
        assertThat(llmCalls).isNotEmpty();
        LlmBoundaryCall resumedCall = llmCalls.get(0);
        assertThat(resumedCall.model()).isEqualTo("opus-boundary-test");
        assertThat(resumedCall.effort()).isEqualTo("high");
        String joinedHistory = resumedCall.history().stream()
            .map(ChatMessageDto::content).collect(Collectors.joining("\n"));
        assertThat(joinedHistory)
            .contains("prior-history-user-msg")
            .contains("resumed-llm-boundary-prompt");

        // 核验真实工具执行拿到的子 baseTuc（穿透 SubagentExecutor:5686-5720）
        ToolUseContext toolCtx = capturedToolCtx.get();
        assertThat(toolCtx).as("真实 ProbeInspect 工具必须收到子 baseTuc").isNotNull();
        assertThat(toolCtx.permissionMode()).isEqualTo(PermissionMode.PLAN);
        assertThat(toolCtx.permissionContext()).isNotNull();
        assertThat(toolCtx.permissionContext().mode()).isEqualTo(PermissionMode.PLAN);
        assertThat(toolCtx.effectiveCwd().toAbsolutePath().normalize().toString())
            .isEqualTo(CwdResolution.getCwd(sessionId))
            .isEqualTo(cwd2Str);
        assertThat(toolCtx.agentId()).isEqualTo(agentId);
        assertThat(toolCtx.sessionId()).isEqualTo(sessionId);

        Thread.sleep(250);
        // 稳定键严格校验：subagents/ 下不得产出任何随机 agent-a<16hex>.* 文件
        List<String> files = Files.list(subagentsDir).map(p -> p.getFileName().toString()).sorted().toList();
        assertThat(files)
            .containsExactlyInAnyOrder("agent-" + agentId + ".jsonl", "agent-" + agentId + ".meta.json");

        // 轮末 idle 无 finished:true、复活写 revivedAt、保留 custom agentType 及 10 键
        assertThat(AgentTranscript.readFinishedFlag(realSessionDir, sessionId, agentId)).isEmpty();
        JsonNode metaJson = json.readTree(Files.readString(
            AgentTranscript.getMetadataPath(realSessionDir, sessionId, agentId)));
        assertThat(metaJson.has(AgentTranscript.REVIVED_AT_KEY)).isTrue();
        AgentTranscript.MetaExtras afterMeta = AgentTranscript.readMetaExtras(realSessionDir, sessionId, agentId);
        assertThat(afterMeta.agentType()).isEqualTo("code-reviewer");
        assertThat(afterMeta.taskKind()).isEqualTo("in_process_teammate");
        assertThat(afterMeta.name()).isEqualTo("alice");
        assertThat(afterMeta.teamName()).isEqualTo(team);
        assertThat(afterMeta.model()).isEqualTo("opus-boundary-test");
        assertThat(afterMeta.color()).isEqualTo("blue");
        assertThat(afterMeta.planModeRequired()).isTrue();
        assertThat(afterMeta.effort()).isEqualTo("high");
        assertThat(afterMeta.permissionMode()).isEqualTo("plan");
    }

    // ════════════════════════════════════════════════════════════════════════
    // 2. 专项回归：稳定 agentIdOverride 首启 SubagentStart + 真实 LLM + 零工具门（首启/真resume/空resume）+ 轮末不标 finished
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("2 · 专项回归：稳定 agentIdOverride 首次 spawn 触发 SubagentStart 直达 LLM、单轮不标 finished、零工具门首启拒/有历史resume豁免/空历史拒")
    void stableAgentIdOverride_firstSpawn_firesSubagentStart_realLlm_zeroToolGateVsRealResume() throws Exception {
        String sessionId = "sess-start-hook-1";
        String team = "team-hook";
        String agentId = "alice@" + team;
        Path cwdDir = tempDir.resolve("cwd-start-hook");
        Files.createDirectories(cwdDir);
        String cwd = cwdDir.toAbsolutePath().normalize().toString();
        SessionCwdHolder.set(sessionId, cwd);
        SessionCwdHolder.setOriginalCwd(sessionId, cwd);

        Path realSessionDir = ResumeService.resolveSessionDir(sessionId);
        Files.createDirectories(realSessionDir.resolve(sessionId).resolve("subagents"));
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getMetadataPath(realSessionDir, sessionId, agentId));
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(realSessionDir, sessionId, agentId));
            } catch (Exception ignored) {
                // ignore
            }
        });

        assertThat(AgentTranscript.writeMetaExtras(realSessionDir, sessionId, agentId,
            new AgentTranscript.MetaExtras("code-reviewer", "in_process_teammate", "alice", team,
                "opus-test", "blue", true, "high", "plan", false))).isTrue();

        List<String> capturedHookEvents = new CopyOnWriteArrayList<>();
        HookRegistry hookRegistry = new HookRegistry();
        hookRegistry.register("capture-subagent-start", ev -> {
            if (ev.type() == HookEventType.SUBAGENT_START) {
                Object rawType = ev.data() != null ? ev.data().get("agent_type") : null;
                capturedHookEvents.add(ev.agentId() + "|" + rawType + "|" + ev.sessionId());
                return new GenericHook.HookResult(
                    false, null, null, List.of("start-hook-context-for-" + ev.agentId()),
                    null, null, null, null, null, GenericHook.HookOutcome.SUCCESS,
                    null, null, null, null, null, null, null, null);
            }
            return null;
        });

        List<LlmBoundaryCall> llmCalls = new CopyOnWriteArrayList<>();
        LlmProvider fakeProvider = newSimpleStopProvider(llmCalls, "ok-from-real-llm");
        SubagentExecutor realExecutor = buildRealSubagentExecutor(
            ToolRegistry.from(List.of()), hookRegistry, fakeProvider);

        TeammateIdentity identity = new TeammateIdentity(agentId, "alice", team, "blue", true, sessionId);
        ToolUseContext leaderParentTuc = SubagentExecutor.withEffectiveCwd(
            ToolUseContext.of(null, sessionId, PermissionMode.DEFAULT, List.of(), "",
                AbortController.NOOP, List.of(), null, PermissionMode.DEFAULT),
            cwdDir);

        SubagentExecutor.ForkPathParams firstTurnParams = new SubagentExecutor.ForkPathParams(
            null, null, "", null, null, null, agentId, null);

        SubagentExecutor.SubagentResult turn1 = realExecutor.executeTeammateTurn(
            "first spawn prompt", null, "opus-test", firstTurnParams, null,
            null, leaderParentTuc, identity, "high", PermissionMode.PLAN);
        assertThat(turn1).isNotNull();
        assertThat(turn1.status()).isEqualTo("completed");
        assertThat(turn1.agentId()).isEqualTo(agentId);

        // 1) SubagentStart 必须触发并到达真实 LLM 请求与 transcript
        assertThat(capturedHookEvents)
            .containsExactly(agentId + "|general-purpose|" + sessionId);
        assertThat(llmCalls).hasSize(1);
        assertThat(llmCalls.get(0).model()).isEqualTo("opus-test");
        assertThat(llmCalls.get(0).effort()).isEqualTo("high");
        assertThat(llmCalls.get(0).history().stream().map(ChatMessageDto::content).collect(Collectors.joining("\n")))
            .contains("start-hook-context-for-" + agentId)
            .contains("first spawn prompt");

        Path transcriptPath = AgentTranscript.getTranscriptPath(realSessionDir, sessionId, agentId);
        assertThat(transcriptPath).exists();
        assertThat(Files.readString(transcriptPath))
            .contains("start-hook-context-for-" + agentId)
            .contains("first spawn prompt");

        // 2) teammate 单轮 idle 不写 finished:true，且保留 custom agentType/10 键
        assertThat(AgentTranscript.readFinishedFlag(realSessionDir, sessionId, agentId))
            .as("teammate 单轮结束只是进 idle，禁止标记 finished:true（终态由 Fix-Lifecycle 负责）")
            .isEmpty();
        AgentTranscript.MetaExtras afterTurnMeta = AgentTranscript.readMetaExtras(
            realSessionDir, sessionId, agentId);
        assertThat(afterTurnMeta.agentType()).isEqualTo("code-reviewer");
        assertThat(afterTurnMeta.model()).isEqualTo("opus-test");
        assertThat(afterTurnMeta.effort()).isEqualTo("high");

        // 3) 第二轮（continuation）：稳定键不变、SubagentStart 正常触发、仍不写 finished:true
        SubagentExecutor.SubagentResult turn2 = realExecutor.executeTeammateTurn(
            "second turn prompt", null, "opus-test", firstTurnParams, null,
            null, leaderParentTuc, identity, "high", PermissionMode.PLAN);
        assertThat(turn2.status()).isEqualTo("completed");
        assertThat(capturedHookEvents).hasSize(2);
        assertThat(AgentTranscript.readFinishedFlag(realSessionDir, sessionId, agentId)).isEmpty();

        // 4) 对照组：非 teammate 普通 subagent 完成后必须继续写 finished:true
        String subagentId = "a00000000000000f1";
        cleanups.add(() -> {
            try {
                Files.deleteIfExists(AgentTranscript.getMetadataPath(realSessionDir, sessionId, subagentId));
                Files.deleteIfExists(AgentTranscript.getTranscriptPath(realSessionDir, sessionId, subagentId));
            } catch (Exception ignored) {
                // ignore
            }
        });
        SubagentExecutor.SubagentResult normalSub = realExecutor.executeTeammateTurn(
            "normal subagent prompt", null, "opus-test",
            new SubagentExecutor.ForkPathParams(null, null, "", null, null, null, subagentId, null),
            null, null, leaderParentTuc, null, null, null);
        assertThat(normalSub.status()).isEqualTo("completed");
        assertThat(AgentTranscript.readFinishedFlag(realSessionDir, sessionId, subagentId))
            .as("非 teammate 子代理结束后仍应标记 finished:true")
            .contains(true);

        // 5) 零工具拒启门三对照（真实 LlmProvider，零抛错捷径）：首次 spawn 拒 / 有历史真 resume 豁免走通 LLM / 空历史 resume 拒
        List<LlmBoundaryCall> ztLlmCalls = new CopyOnWriteArrayList<>();
        SubagentExecutor zeroToolExecutor = buildRealSubagentExecutor(
            ToolRegistry.from(List.of(mockTool("Bash"))), hookRegistry, newSimpleStopProvider(ztLlmCalls, "resumed-zt-ok"));
        zeroToolExecutor.setAgentDefinitionResolver(type ->
            AgentDefinition.BuiltInAgentDefinition.builder("bad-tools-agent", "test", (m, d) -> "sys")
                .tools(List.of("NonExistentToolXYZ"))
                .build());

        // 5a) 首次 spawn（resumedMessages == null）-> 拒启
        assertThatThrownBy(() -> zeroToolExecutor.executeTeammateTurn(
                "first spawn with bad tools", "bad-tools-agent", null, firstTurnParams, null,
                null, leaderParentTuc, identity, null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("zero tools");

        // 5b) 空历史 resume（resumedMessages == List.of()，CC qe = recordedUuids.size > 0 为 false）-> 拒启
        SubagentExecutor.ForkPathParams emptyResumeParams =
            new SubagentExecutor.ForkPathParams(null, null, "", null, List.of(), null, agentId, null);
        assertThatThrownBy(() -> zeroToolExecutor.executeTeammateTurn(
                "empty resume with bad tools", "bad-tools-agent", null, emptyResumeParams, null,
                null, leaderParentTuc, identity, null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("zero tools");

        // 5c) 有历史真 resume（resumedMessages 非空，CC qe == true）-> 豁免并跑通真实 LLM！
        AgentMessage prior = new AgentMessage("user", "prior history for zt", false, agentId, true, "u1", null, List.of(), null);
        SubagentExecutor.ForkPathParams realResumeParams =
            new SubagentExecutor.ForkPathParams(null, null, "", null, List.of(prior), null, agentId, null);
        SubagentExecutor.SubagentResult ztResumed = zeroToolExecutor.executeTeammateTurn(
            "real resume with bad tools", "bad-tools-agent", null, realResumeParams, null,
            null, leaderParentTuc, identity, null, null);
        assertThat(ztResumed.status()).isEqualTo("completed");
        assertThat(ztLlmCalls).hasSize(1);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 3. bypass 过滤 + d() 推导 + modePickedByPerson 跟随真实来源（全 5 矩阵场景）
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("3 · bypass 过滤 + CC d(leaderMode, planModeRequired) + modePickedByPerson 全 5 场景实测（真实 SubagentExecutor）")
    void bypassStrip_andLeaderModeDerivation_fullMatrix() throws Exception {
        assertBypassMatrixCase("m1", "bypassPermissions", true, false, "default",
            null, false, "default", false);
        assertBypassMatrixCase("m2", "bypassPermissions", true, true, "default",
            null, false, "plan", false);
        assertBypassMatrixCase("m3", "bypassPermissions", true, false, "bypassPermissions",
            null, false, "bypassPermissions", false);
        assertBypassMatrixCase("m4", "acceptEdits", true, false, "default",
            "acceptEdits", true, "acceptEdits", true);
        assertBypassMatrixCase("m5", "unknownMode", true, false, "plan",
            null, false, "default", false);
    }

    private void assertBypassMatrixCase(
            String suffix, String sidecarMode, boolean sidecarPicked, boolean planRequired,
            String leaderMode, String expectedReqMode, boolean expectedReqPicked,
            String expectedFinalMode, boolean expectedFinalPicked) throws Exception {
        String sessionId = "sess-" + suffix;
        String team = "team-" + suffix;
        String agentId = "alice@" + team;
        Path sessionRoot = tempDir.resolve("matrix-" + suffix);
        Path cwdDir = tempDir.resolve("cwd-" + suffix);
        Files.createDirectories(sessionRoot.resolve(sessionId).resolve("subagents"));
        Files.createDirectories(cwdDir);
        SessionCwdHolder.set(sessionId, cwdDir.toAbsolutePath().normalize().toString());
        SessionCwdHolder.setOriginalCwd(sessionId, cwdDir.toAbsolutePath().normalize().toString());
        writeTeamConfig(team, sessionId, "team-lead");

        AgentTranscript.writeMetaExtras(sessionRoot, sessionId, agentId,
            new AgentTranscript.MetaExtras("general-purpose", "in_process_teammate", "alice", team,
                "model-" + suffix, "cyan", planRequired, "medium", sidecarMode, sidecarPicked));

        SessionRecord leaderRec = new SessionRecord();
        leaderRec.setId(sessionId);
        leaderRec.setPermissionMode(leaderMode);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        when(sessionMapper.selectOneById(sessionId)).thenReturn(leaderRec);

        List<LlmBoundaryCall> llmCalls = new CopyOnWriteArrayList<>();
        CountDownLatch ran = new CountDownLatch(1);
        LlmProvider provider = newScriptedProvider(llmCalls, (m, e, h, onChunk, onAssistant, onTool, onComplete) -> {
            if (onChunk != null) onChunk.accept("ok");
            if (onAssistant != null) onAssistant.accept(new AssistantMessage("ok", "stop", List.of(), ""));
            if (onComplete != null) onComplete.run();
            ran.countDown();
        });
        SubagentExecutor realExec = buildRealSubagentExecutor(ToolRegistry.from(List.of()), new HookRegistry(), provider);

        TaskFrameworkService framework = new TaskFrameworkService(new SdkEventQueue());
        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> sessionRoot);
        names.register(sessionId, "alice", agentId);
        names.retireAgent(sessionId, "alice", agentId, "completed", null);

        TeamHelpers teamHelpers = new TeamHelpers();
        SpawnInProcess spawner = new SpawnInProcess(framework);
        spawner.setTeamHelpers(teamHelpers);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionMapper(sessionMapper);
        spawner.setSessionDirResolver(s -> sessionRoot);
        spawner.setSubagentExecutor(realExec);
        cleanups.add(() -> spawner.registry().cleanupSession(sessionId));

        SpawnInProcessTeammateRelauncher realRelauncher = new SpawnInProcessTeammateRelauncher();
        realRelauncher.setSpawnInProcess(spawner);

        AtomicReference<TeammateRelauncher.RelaunchRequest> capturedReq = new AtomicReference<>();
        TeammateRelauncher spyRelauncher = req -> {
            capturedReq.set(req);
            return realRelauncher.relaunch(req);
        };

        BackgroundTaskRunner bgRunner = mock(BackgroundTaskRunner.class);
        when(bgRunner.getTask(agentId)).thenReturn(Optional.empty());
        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(names);

        SendMessageTool tool = new SendMessageTool(teamHelpers);
        tool.setRecipientResolver(resolver);
        tool.setAgentNameRegistry(names);
        tool.setSpawnInProcess(spawner);
        tool.setBackgroundTaskRunner(bgRunner);
        tool.setSessionDirResolver(s -> sessionRoot);
        tool.setTeammateRelauncher(spyRelauncher);

        AgentToolResult<?> res = tool.execute(block("alice", "wake up"), teamCtx(team, sessionId));
        JsonNode out = json.readTree(String.valueOf(res.data()));
        assertThat(out.get("success").asBoolean())
            .as("bypass sidecar 不得禁止整成员复活 (%s)", suffix)
            .isTrue();
        assertThat(ran.await(8, TimeUnit.SECONDS)).isTrue();

        assertThat(capturedReq.get().permissionMode()).isEqualTo(expectedReqMode);
        assertThat(capturedReq.get().modePickedByPerson()).isEqualTo(expectedReqPicked);

        AutonomousAgentLoop resumedLoop = spawner.registry().findByAgentId(agentId).orElseThrow();
        assertThat(resumedLoop.taskState().permissionMode())
            .as("最终权限模式 (%s)", suffix)
            .isEqualTo(expectedFinalMode);
        assertThat(resumedLoop.modePickedByPerson())
            .as("最终 modePickedByPerson (%s)", suffix)
            .isEqualTo(expectedFinalPicked);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 4. 4 态历史 + 不覆写 + stale 帧不动
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("4 · 4 态历史：MISSING/EMPTY 降级空历史成功；CORRUPT/IO_ERROR 硬拒 transcript_load_failed 且不覆写、不清 stale 帧")
    void transcriptFourStates_missingEmptyFallback_corruptIoRefusedWithoutOverwriteOrPrune() throws Exception {
        String sessionId = "sess-4state";
        String team = "team-4state";
        String agentId = "alice@" + team;
        Path sessionRoot = tempDir.resolve("s4");
        Files.createDirectories(sessionRoot.resolve(sessionId).resolve("subagents"));
        SessionCwdHolder.set(sessionId, tempDir.toAbsolutePath().normalize().toString());
        SessionCwdHolder.setOriginalCwd(sessionId, tempDir.toAbsolutePath().normalize().toString());
        writeTeamConfig(team, sessionId, "team-lead");

        ResumeService.TeammateResumeLoadResult missingRes =
            ResumeService.loadTeammateResumeResult(sessionRoot, sessionId, agentId);
        assertThat(missingRes.status()).isEqualTo(AgentTranscript.TranscriptLoadStatus.MISSING);
        assertThat(missingRes.messages()).isEmpty();

        Path transcriptPath = AgentTranscript.getTranscriptPath(sessionRoot, sessionId, agentId);
        Files.writeString(transcriptPath, "   \n\n");
        ResumeService.TeammateResumeLoadResult emptyRes =
            ResumeService.loadTeammateResumeResult(sessionRoot, sessionId, agentId);
        assertThat(emptyRes.status()).isEqualTo(AgentTranscript.TranscriptLoadStatus.EMPTY);
        assertThat(emptyRes.messages()).isEmpty();

        String badContent = "{\"uuid\":\"u1\",\"role\":\"user\"}\n{broken-jsonl-line\n";
        Files.writeString(transcriptPath, badContent);
        String hashBefore = sha256Hex(Files.readAllBytes(transcriptPath));

        TeammateMailbox.writeToMailbox("alice",
            TeammateMailbox.TeammateMessage.of("team-lead",
                "{\"type\":\"permission_request\",\"request_id\":\"p-keep\"}", TeammateMailbox.isoNow(), null),
            team);

        AtomicInteger relaunchCalls = new AtomicInteger();
        SendMessageTool tool = buildRetiredTool(sessionId, team, agentId, sessionRoot, req -> {
            relaunchCalls.incrementAndGet();
            return TeammateRelauncher.TeammateRelaunchResult.resumed(agentId, 0);
        });

        AgentToolResult<?> corruptOut = tool.execute(block("alice", "try resume"), teamCtx(team, sessionId));
        JsonNode cJson = json.readTree(String.valueOf(corruptOut.data()));
        assertThat(cJson.get("success").asBoolean()).isFalse();
        assertThat(cJson.get("degradedClass").asText()).isEqualTo("transcript_load_failed");
        assertThat(relaunchCalls.get()).isZero();
        assertThat(sha256Hex(Files.readAllBytes(transcriptPath))).isEqualTo(hashBefore);
        assertThat(TeammateMailbox.readMailbox("alice", team)).hasSize(1);

        Files.delete(transcriptPath);
        Files.createDirectory(transcriptPath);
        ResumeService.TeammateResumeLoadResult ioRes =
            ResumeService.loadTeammateResumeResult(sessionRoot, sessionId, agentId);
        assertThat(ioRes.status()).isEqualTo(AgentTranscript.TranscriptLoadStatus.IO_ERROR);

        AgentToolResult<?> ioOut = tool.execute(block("alice", "try resume io"), teamCtx(team, sessionId));
        JsonNode ioJson = json.readTree(String.valueOf(ioOut.data()));
        assertThat(ioJson.get("success").asBoolean()).isFalse();
        assertThat(ioJson.get("degradedClass").asText()).isEqualTo("transcript_load_failed");
        assertThat(relaunchCalls.get()).isZero();
        assertThat(TeammateMailbox.readMailbox("alice", team)).hasSize(1);
    }

    // ════════════════════════════════════════════════════════════════════════
    // 5. 门序 + 同会话活体零回归 + 禁止 NO_SESSION / user.dir 兜底绕门
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("5 · 门序（同会话活体优先 → diskless → meta_unreadable → no_team_context）与禁止 NO_SESSION 绕门")
    void gateOrdering_liveFirst_noSessionDiskless_metaUnreadable_noTeamContext() throws Exception {
        String sessionId = "sess-gates";
        String team = "team-gates";
        String agentId = "alice@" + team;
        Path sessionRoot = tempDir.resolve("s-gates");
        Files.createDirectories(sessionRoot.resolve(sessionId).resolve("subagents"));
        SessionCwdHolder.set(sessionId, tempDir.toAbsolutePath().normalize().toString());
        SessionCwdHolder.setOriginalCwd(sessionId, tempDir.toAbsolutePath().normalize().toString());
        writeTeamConfig(team, sessionId, "team-lead");

        Files.writeString(AgentTranscript.getTranscriptPath(sessionRoot, sessionId, agentId), "{corrupt");
        AgentNameRegistry liveNames = new AgentNameRegistry();
        liveNames.register(sessionId, "alice", agentId);

        AutonomousAgentLoop liveLoop = newLiveLoop(agentId, "alice", team, "t-live001", sessionId);
        SpawnInProcess liveSpawn = new SpawnInProcess((TaskFrameworkService) null);
        liveSpawn.registry().register(liveLoop.taskState(), liveLoop, null);

        BackgroundTask runningTask = new BackgroundTask(
            "t-live001", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "alice: work", null, System.currentTimeMillis(), null, 0L, "", 0L, false, null, false);
        BackgroundTaskRunner liveRunner = mock(BackgroundTaskRunner.class);
        when(liveRunner.findTask("t-live001")).thenReturn(Optional.of(runningTask));
        MessageRecipientResolver liveResolver = new MessageRecipientResolver();
        liveResolver.setAgentNameRegistry(liveNames);

        SendMessageTool liveTool = new SendMessageTool(new TeamHelpers());
        liveTool.setRecipientResolver(liveResolver);
        liveTool.setAgentNameRegistry(liveNames);
        liveTool.setSpawnInProcess(liveSpawn);
        liveTool.setBackgroundTaskRunner(liveRunner);
        liveTool.setSessionDirResolver(s -> null); // 刻意 diskless

        AgentToolResult<?> liveOut = liveTool.execute(block("alice", "live msg"), teamCtx(team, sessionId));
        JsonNode liveJson = json.readTree(String.valueOf(liveOut.data()));
        assertThat(liveJson.get("success").asBoolean())
            .as("同会话活体 teammate 必须先于 diskless/坏历史门，直接入队成功")
            .isTrue();
        assertThat(liveJson.get("delivery").asText()).isEqualTo("queued");

        TeammateMailbox.writeToMailbox("alice",
            TeammateMailbox.TeammateMessage.of("team-lead",
                "{\"type\":\"permission_request\",\"request_id\":\"p-gate\"}", TeammateMailbox.isoNow(), null),
            team);
        Files.createDirectories(sessionRoot.resolve(SessionKeys.NO_SESSION).resolve("subagents"));
        AtomicInteger relaunchCalls = new AtomicInteger();
        SendMessageTool noSessTool = buildRetiredTool(SessionKeys.NO_SESSION, team, agentId, sessionRoot, req -> {
            relaunchCalls.incrementAndGet();
            return TeammateRelauncher.TeammateRelaunchResult.resumed(agentId, 0);
        });
        AgentToolResult<?> noSessRes = noSessTool.execute(
            block("alice", "try no-session"), teamCtx(team, SessionKeys.NO_SESSION));
        JsonNode noSessJson = json.readTree(String.valueOf(noSessRes.data()));
        assertThat(noSessJson.get("success").asBoolean()).isFalse();
        assertThat(noSessJson.get("degradedClass").asText()).isEqualTo("diskless");
        assertThat(relaunchCalls.get()).isZero();

        String deletedTeam = "deleted-team";
        String deletedAgent = "bob@" + deletedTeam;
        Path badMeta = AgentTranscript.getMetadataPath(sessionRoot, sessionId, deletedAgent);
        Files.writeString(badMeta, "{corrupt-meta");
        SendMessageTool gate2Tool = buildRetiredTool(sessionId, deletedTeam, deletedAgent, sessionRoot, req -> {
            relaunchCalls.incrementAndGet();
            return TeammateRelauncher.TeammateRelaunchResult.resumed(deletedAgent, 0);
        });
        AgentToolResult<?> gate2Res = gate2Tool.execute(block("bob", "hi"), teamCtx(deletedTeam, sessionId));
        JsonNode gate2Json = json.readTree(String.valueOf(gate2Res.data()));
        assertThat(gate2Json.get("success").asBoolean()).isFalse();
        assertThat(gate2Json.get("degradedClass").asText()).isEqualTo("meta_unreadable");

        Files.delete(badMeta);
        AgentToolResult<?> gate3Res = gate2Tool.execute(block("bob", "hi"), teamCtx(deletedTeam, sessionId));
        JsonNode gate3Json = json.readTree(String.valueOf(gate3Res.data()));
        assertThat(gate3Json.get("success").asBoolean()).isFalse();
        assertThat(gate3Json.get("degradedClass").asText()).isEqualTo("no_team_context");
        assertThat(gate3Json.get("message").asText())
            .isEqualTo("Cannot resume teammate: no team is active in this session");
        assertThat(relaunchCalls.get()).isZero();
        assertThat(TeammateMailbox.readMailbox("alice", team))
            .anyMatch(m -> m.text().contains("p-gate"));
    }

    // ════════════════════════════════════════════════════════════════════════
    // 6. A/B 双会话隔离（真实 .jsonl 历史 + 真实 SubagentExecutor -> LlmProvider & baseTuc + 配额隔离）
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("6 · A/B 双会话隔离（真实 .jsonl + 真实 Provider/baseTuc 消费）：同名 alice 交错 resume 互不串扰")
    void dualSessionIsolation_sameNameDifferentSessions_realJsonlAndRealRunnerLlmConsumption() throws Exception {
        String sessA = "sess-iso-A";
        String sessB = "sess-iso-B";
        String teamA = "team-iso-A";
        String teamB = "team-iso-B";
        String agentA = "alice@" + teamA;
        String agentB = "alice@" + teamB;

        Path sessionRoot = tempDir.resolve("iso-sessions");
        Path cwdA = tempDir.resolve("iso-cwd-A");
        Path cwdB = tempDir.resolve("iso-cwd-B");
        Files.createDirectories(sessionRoot.resolve(sessA).resolve("subagents"));
        Files.createDirectories(sessionRoot.resolve(sessB).resolve("subagents"));
        Files.createDirectories(cwdA);
        Files.createDirectories(cwdB);
        String cwdAStr = cwdA.toAbsolutePath().normalize().toString();
        String cwdBStr = cwdB.toAbsolutePath().normalize().toString();
        SessionCwdHolder.set(sessA, cwdAStr);
        SessionCwdHolder.setOriginalCwd(sessA, cwdAStr);
        SessionCwdHolder.set(sessB, cwdBStr);
        SessionCwdHolder.setOriginalCwd(sessB, cwdBStr);

        writeTeamConfig(teamA, sessA, "team-lead");
        writeTeamConfig(teamB, sessB, "team-lead");

        // 真实 MetaExtras + 真实各自独立 .jsonl 历史
        AgentTranscript.writeMetaExtras(sessionRoot, sessA, agentA,
            new AgentTranscript.MetaExtras("custom-A", "in_process_teammate", "alice", teamA,
                "model-A", "green", false, "high", "acceptEdits", true));
        AgentTranscript.recordSidechainTranscript(sessionRoot, sessA, agentA, List.of(
            msg("user", "history-only-A"), msg("assistant", "reply-only-A")));

        AgentTranscript.writeMetaExtras(sessionRoot, sessB, agentB,
            new AgentTranscript.MetaExtras("custom-B", "in_process_teammate", "alice", teamB,
                "model-B", "yellow", false, "low", "bypassPermissions", true));
        AgentTranscript.recordSidechainTranscript(sessionRoot, sessB, agentB, List.of(
            msg("user", "history-only-B"), msg("assistant", "reply-only-B")));

        SessionRecord recA = new SessionRecord();
        recA.setId(sessA);
        recA.setPermissionMode("default");
        SessionRecord recB = new SessionRecord();
        recB.setId(sessB);
        recB.setPermissionMode("auto");
        SessionMapper mapper = mock(SessionMapper.class);
        when(mapper.selectOneById(sessA)).thenReturn(recA);
        when(mapper.selectOneById(sessB)).thenReturn(recB);

        // 真实工具 + fake LlmProvider，按 model 区分 A/B 捕获真实 LLM 边界参数和子 baseTuc
        Map<String, ToolUseContext> toolCtxByAgent = new ConcurrentHashMap<>();
        Tool inspectTool = new Tool() {
            @Override public String name() { return "DualProbe"; }
            @Override public String description() { return "dual probe"; }
            @Override public ObjectNode inputSchema() { return json.createObjectNode(); }
            @Override public AgentToolResult execute(ToolUseBlock call) { return ToolResult.success(call.id(), "ok"); }
            @Override public AgentToolResult execute(ToolUseBlock call, ToolUseContext ctx) {
                toolCtxByAgent.put(ctx.agentId(), ctx);
                return ToolResult.success(call.id(), "ok-" + ctx.agentId());
            }
        };

        Map<String, LlmBoundaryCall> firstLlmByModel = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> seqByModel = new ConcurrentHashMap<>();
        CountDownLatch doneA = new CountDownLatch(1);
        CountDownLatch doneB = new CountDownLatch(1);
        LlmProvider dualProvider = newScriptedProvider(new CopyOnWriteArrayList<>(),
            (modelName, effort, history, onChunk, onAssistant, onTool, onComplete) -> {
                firstLlmByModel.putIfAbsent(modelName, new LlmBoundaryCall(modelName, effort, new ArrayList<>(history)));
                int seq = seqByModel.computeIfAbsent(modelName, k -> new AtomicInteger()).incrementAndGet();
                if (seq == 1) {
                    ToolUseBlock tb = new ToolUseBlock("tu-" + modelName, "DualProbe", json.createObjectNode());
                    if (onTool != null) onTool.accept(tb);
                    if (onAssistant != null) onAssistant.accept(new AssistantMessage("", "tool_use", List.of(tb), ""));
                    if (onComplete != null) onComplete.run();
                } else {
                    if (onChunk != null) onChunk.accept("done-" + modelName);
                    if (onAssistant != null) onAssistant.accept(new AssistantMessage("done-" + modelName, "stop", List.of(), ""));
                    if (onComplete != null) onComplete.run();
                    if ("model-A".equals(modelName)) doneA.countDown();
                    if ("model-B".equals(modelName)) doneB.countDown();
                }
            });

        SubagentExecutor realExecutor = buildRealSubagentExecutor(
            ToolRegistry.from(List.of(inspectTool)), new HookRegistry(), dualProvider);

        TaskFrameworkService framework = new TaskFrameworkService(new SdkEventQueue());
        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> sessionRoot);
        names.register(sessA, "alice", agentA);
        names.retireAgent(sessA, "alice", agentA, "completed", null);
        names.register(sessB, "alice", agentB);
        names.retireAgent(sessB, "alice", agentB, "completed", null);

        ResumeQuota quota = new ResumeQuota(1);
        TeamHelpers teamHelpers = new TeamHelpers();
        SpawnInProcess spawner = new SpawnInProcess(framework);
        spawner.setTeamHelpers(teamHelpers);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionMapper(mapper);
        spawner.setResumeQuota(quota);
        spawner.setSessionDirResolver(s -> sessionRoot);
        spawner.setSubagentExecutor(realExecutor);
        cleanups.add(() -> {
            spawner.registry().cleanupSession(sessA);
            spawner.registry().cleanupSession(sessB);
        });

        SpawnInProcessTeammateRelauncher realRelauncher = new SpawnInProcessTeammateRelauncher();
        realRelauncher.setSpawnInProcess(spawner);
        BackgroundTaskRunner bgRunner = mock(BackgroundTaskRunner.class);
        when(bgRunner.getTask(anyString())).thenReturn(Optional.empty());
        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(names);

        SendMessageTool sharedTool = new SendMessageTool(teamHelpers);
        sharedTool.setRecipientResolver(resolver);
        sharedTool.setAgentNameRegistry(names);
        sharedTool.setSpawnInProcess(spawner);
        sharedTool.setBackgroundTaskRunner(bgRunner);
        sharedTool.setResumeQuota(quota);
        sharedTool.setSessionDirResolver(s -> sessionRoot);
        sharedTool.setTeammateRelauncher(realRelauncher);

        // 1) A 配额满报 session_full 时，B 仍可正常 resume 并跑通真实 LLM 边界
        ResumeQuota.Release heldA = quota.tryAcquire(sessA);
        try {
            JsonNode fullA = json.readTree(String.valueOf(
                sharedTool.execute(block("alice", "for A"), teamCtx(teamA, sessA)).data()));
            assertThat(fullA.get("success").asBoolean()).isFalse();
            assertThat(fullA.get("degradedClass").asText()).isEqualTo("session_full");

            JsonNode okB = json.readTree(String.valueOf(
                sharedTool.execute(block("alice", "for B"), teamCtx(teamB, sessB)).data()));
            assertThat(okB.get("success").asBoolean()).isTrue();
        } finally {
            heldA.release();
        }

        // 2) 释放 A 配额后恢复 A
        JsonNode okA = json.readTree(String.valueOf(
            sharedTool.execute(block("alice", "for A after release"), teamCtx(teamA, sessA)).data()));
        assertThat(okA.get("success").asBoolean()).isTrue();

        assertThat(doneA.await(8, TimeUnit.SECONDS)).as("A 真实 runner 必须完成 LLM 轮次").isTrue();
        assertThat(doneB.await(8, TimeUnit.SECONDS)).as("B 真实 runner 必须完成 LLM 轮次").isTrue();

        // 3) 校验 A 与 B 在真实 LLM 边界 & 真实 baseTuc 均完全隔离
        LlmBoundaryCall llmA = firstLlmByModel.get("model-A");
        LlmBoundaryCall llmB = firstLlmByModel.get("model-B");
        assertThat(llmA).isNotNull();
        assertThat(llmB).isNotNull();
        assertThat(llmA.effort()).isEqualTo("high");
        assertThat(llmB.effort()).isEqualTo("low");
        String histA = llmA.history().stream().map(ChatMessageDto::content).collect(Collectors.joining("\n"));
        String histB = llmB.history().stream().map(ChatMessageDto::content).collect(Collectors.joining("\n"));
        assertThat(histA).contains("history-only-A").doesNotContain("history-only-B");
        assertThat(histB).contains("history-only-B").doesNotContain("history-only-A");

        ToolUseContext ctxA = toolCtxByAgent.get(agentA);
        ToolUseContext ctxB = toolCtxByAgent.get(agentB);
        assertThat(ctxA).isNotNull();
        assertThat(ctxB).isNotNull();
        assertThat(ctxA.permissionMode()).isEqualTo(PermissionMode.ACCEPT_EDITS);
        assertThat(ctxA.permissionContext().mode()).isEqualTo(PermissionMode.ACCEPT_EDITS);
        assertThat(ctxA.effectiveCwd().toAbsolutePath().normalize().toString()).isEqualTo(cwdAStr);
        assertThat(ctxA.sessionId()).isEqualTo(sessA);

        assertThat(ctxB.permissionMode()).isEqualTo(PermissionMode.AUTO);
        assertThat(ctxB.permissionContext().mode()).isEqualTo(PermissionMode.AUTO);
        assertThat(ctxB.effectiveCwd().toAbsolutePath().normalize().toString()).isEqualTo(cwdBStr);
        assertThat(ctxB.sessionId()).isEqualTo(sessB);

        AutonomousAgentLoop loopA = spawner.registry().findByAgentId(agentA).orElseThrow();
        AutonomousAgentLoop loopB = spawner.registry().findByAgentId(agentB).orElseThrow();
        assertThat(loopA.modePickedByPerson()).isTrue();
        assertThat(loopB.modePickedByPerson()).isFalse();
    }

    // ════════════════════════════════════════════════════════════════════════
    // 7. 跨 owner 全入口硬阻断（Spawn / 公开 Relauncher / 活体前置 / Gate3）+ 同 owner 成功对照
    // ════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("7 · 跨 owner 硬阻断：公开 Relauncher/Spawn/活体前置/Gate3 全拒绝且 A 的 config/名册/注册表/loop/meta/inbox 零变更，同 owner 正常成功")
    void crossOwner_spawnRelaunchLiveAndGate3_allRefusedWithZeroMutation() throws Exception {
        String sessA = "sess-own-A";
        String sessB = "sess-intruder-B";
        String teamA = "team-own-A";
        String teamB = "team-own-B";
        String agentA = "alice@" + teamA;

        Path sessionRoot = tempDir.resolve("cross-own-sessions");
        Path cwdA = tempDir.resolve("cross-own-cwd-A");
        Path cwdB = tempDir.resolve("cross-own-cwd-B");
        Files.createDirectories(sessionRoot.resolve(sessA).resolve("subagents"));
        Files.createDirectories(sessionRoot.resolve(sessB).resolve("subagents"));
        Files.createDirectories(cwdA);
        Files.createDirectories(cwdB);
        String cwdAStr = cwdA.toAbsolutePath().normalize().toString();
        String cwdBStr = cwdB.toAbsolutePath().normalize().toString();
        SessionCwdHolder.set(sessA, cwdAStr);
        SessionCwdHolder.setOriginalCwd(sessA, cwdAStr);
        SessionCwdHolder.set(sessB, cwdBStr);
        SessionCwdHolder.setOriginalCwd(sessB, cwdBStr);

        writeTeamConfig(teamA, sessA, "team-lead");
        writeTeamConfig(teamB, sessB, "team-lead");
        TeamHelpers teamHelpers = new TeamHelpers();
        Path teamAConfigPath = teamHelpers.configPath(teamA);
        byte[] teamAConfigBytesBefore = Files.readAllBytes(teamAConfigPath);

        // A 侧真实 sidecar + 真实 .jsonl + A inbox stale 协议帧
        AgentTranscript.writeMetaExtras(sessionRoot, sessA, agentA,
            new AgentTranscript.MetaExtras("general-purpose", "in_process_teammate", "alice", teamA,
                "model-own-A", "blue", false, "high", "acceptEdits", true));
        AgentTranscript.recordSidechainTranscript(sessionRoot, sessA, agentA, List.of(
            msg("user", "secret-A-history"), msg("assistant", "secret-A-reply")));
        TeammateMailbox.writeToMailboxReturningId("alice",
            TeammateMailbox.TeammateMessage.of("team-lead",
                "{\"type\":\"shutdown_request\",\"requestId\":\"sd-own-A\"}", TeammateMailbox.isoNow(), null),
            teamA, sessA);
        assertThat(TeammateMailbox.readMailbox("alice", teamA)).hasSize(1);

        List<LlmBoundaryCall> llmCalls = new CopyOnWriteArrayList<>();
        SubagentExecutor realExec = buildRealSubagentExecutor(
            ToolRegistry.from(List.of()), new HookRegistry(), newSimpleStopProvider(llmCalls, "ok-own"));

        TaskFrameworkService framework = new TaskFrameworkService(new SdkEventQueue());
        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> sessionRoot);
        names.register(sessA, "alice", agentA);
        names.retireAgent(sessA, "alice", agentA, "completed", null);

        SpawnInProcess spawner = new SpawnInProcess(framework);
        spawner.setTeamHelpers(teamHelpers);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionDirResolver(s -> sessionRoot);
        spawner.setSubagentExecutor(realExec);
        cleanups.add(() -> {
            spawner.registry().cleanupSession(sessA);
            spawner.registry().cleanupSession(sessB);
        });

        SpawnInProcessTeammateRelauncher realRelauncher = new SpawnInProcessTeammateRelauncher();
        realRelauncher.setSpawnInProcess(spawner);

        // ── 7a) 公开入口：B 调 SpawnInProcessTeammateRelauncher.relaunch 与 SpawnInProcess.spawnInProcessTeammate 企图进入 A 的 teamA ──
        TeammateRelauncher.TeammateRelaunchResult crossRelaunch = realRelauncher.relaunch(
            new TeammateRelauncher.RelaunchRequest(
                "alice", teamA, sessB, "general-purpose", "intruder relaunch",
                List.of(), "red", false, "evil-model", "low", null, false));
        assertThat(crossRelaunch.success()).isFalse();
        assertThat(crossRelaunch.errorMessage()).doesNotContain(sessA);

        SpawnInProcess.InProcessSpawnOutput crossSpawn = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("bob", teamA, "intruder spawn", "red", false,
                "evil-model", "general-purpose", cwdBStr, null, "low", null, false),
            new SpawnInProcess.SpawnContext(sessB, "tu-intruder"));
        assertThat(crossSpawn.success()).isFalse();
        assertThat(crossSpawn.error()).doesNotContain(sessA);

        // 验证 A 的 config 字节、名册、AgentNameRegistry、registry loop、B 下 meta、A 的 inbox 全部零变更
        assertThat(Files.readAllBytes(teamAConfigPath)).isEqualTo(teamAConfigBytesBefore);
        assertThat(spawner.registry().findByAgentId(agentA)).isEmpty();
        assertThat(spawner.registry().findByAgentId("bob@" + teamA)).isEmpty();
        assertThat(names.entryById(agentA))
            .as("byAgentId 必须仍归属原 owner sessA，绝不被 sessB 劫持")
            .isNotNull()
            .extracting(AgentNameRegistry.AgentNameEntry::ownerSessionId)
            .isEqualTo(sessA);
        assertThat(names.resolveActiveEntry(sessB, "alice")).isNull();
        assertThat(names.resolveActiveEntry(sessB, "bob")).isNull();
        assertThat(Files.exists(AgentTranscript.getMetadataPath(sessionRoot, sessB, agentA))).isFalse();
        assertThat(Files.exists(AgentTranscript.getMetadataPath(sessionRoot, sessB, "bob@" + teamA))).isFalse();
        assertThat(TeammateMailbox.readMailbox("alice", teamA)).hasSize(1);

        // ── 7b) Gate 3 跨 owner：即使 B 拥有指向 agentA 的退役名册或直入 resumeTeammate，Gate 3 在读历史/清 stale/relaunch 前硬拒 ──
        names.register(sessB, "alice", agentA);
        names.retireAgent(sessB, "alice", agentA, "completed", null);
        // 清理测试夹具 register 附带落盘的 name sidecar，以严格验证 SendMessageTool Gate 3 拒绝时零写盘
        Files.deleteIfExists(AgentTranscript.getMetadataPath(sessionRoot, sessB, agentA));
        BackgroundTaskRunner bgRunner = mock(BackgroundTaskRunner.class);
        when(bgRunner.getTask(anyString())).thenReturn(Optional.empty());
        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(names);

        AtomicInteger relaunchProbeCalls = new AtomicInteger();
        TeammateRelauncher countingRelauncher = req -> {
            relaunchProbeCalls.incrementAndGet();
            return realRelauncher.relaunch(req);
        };
        SendMessageTool tool = new SendMessageTool(teamHelpers);
        tool.setRecipientResolver(resolver);
        tool.setAgentNameRegistry(names);
        tool.setSpawnInProcess(spawner);
        tool.setBackgroundTaskRunner(bgRunner);
        tool.setSessionDirResolver(s -> sessionRoot);
        tool.setTeammateRelauncher(countingRelauncher);

        // 公开 SendMessageTool.execute（零反射）
        JsonNode crossExecJson = json.readTree(String.valueOf(
            tool.execute(block("alice", "hijack via execute"), teamCtx(teamB, sessB)).data()));
        assertThat(crossExecJson.get("success").asBoolean()).isFalse();
        assertThat(crossExecJson.path("degradedClass").asText()).isEqualTo("no_team_context");
        assertThat(crossExecJson.path("message").asText()).doesNotContain(sessA);
        assertThat(relaunchProbeCalls.get()).isZero();
        assertThat(Files.readAllBytes(teamAConfigPath)).isEqualTo(teamAConfigBytesBefore);
        assertThat(TeammateMailbox.readMailbox("alice", teamA))
            .as("Gate3 跨 owner 拒门必须早于 stale 清理，A 的 inbox 帧不得被删")
            .hasSize(1);
        assertThat(spawner.registry().findByAgentId(agentA)).isEmpty();
        assertThat(Files.exists(AgentTranscript.getMetadataPath(sessionRoot, sessB, agentA))).isFalse();

        // ── 7c) 活体前置跨 owner：A 的 alice@teamA 真在运行，B 即使直入 resumeTeammate 也绝不可入队/驱逐/占名 ──
        AutonomousAgentLoop liveLoopA = newLiveLoop(agentA, "alice", teamA, "t-live-A", sessA);
        spawner.registry().register(liveLoopA.taskState(), liveLoopA, null);
        BackgroundTask runningA = new BackgroundTask(
            "t-live-A", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "alice: work", null, System.currentTimeMillis(), null, 0L, "", 0L, false, null, false);
        when(bgRunner.findTask("t-live-A")).thenReturn(Optional.of(runningA));

        Method resumeMethod = SendMessageTool.class.getDeclaredMethod(
            "resumeTeammate", ToolUseBlock.class, String.class, String.class,
            String.class, String.class, ToolUseContext.class);
        resumeMethod.setAccessible(true);
        AgentToolResult<?> crossLiveRes = (AgentToolResult<?>) resumeMethod.invoke(
            tool, block(agentA, "hijack live A"), agentA, agentA,
            "hijack live A", "s", teamCtx(teamB, sessB));
        JsonNode crossLiveJson = json.readTree(String.valueOf(crossLiveRes.data()));
        assertThat(crossLiveJson.get("success").asBoolean())
            .as("B 绝不得向 A 的活体 teammate 入队或重拉")
            .isFalse();
        assertThat(crossLiveJson.path("degradedClass").asText()).isEqualTo("no_team_context");
        assertThat(crossLiveJson.path("message").asText()).doesNotContain(sessA);
        assertThat(relaunchProbeCalls.get()).isZero();
        assertThat(TeammateMailbox.readMailbox("alice", teamA))
            .as("A 的活体 inbox 不得收到 B 的注入消息")
            .hasSize(1);
        assertThat(spawner.registry().findByAgentId(agentA))
            .as("A 的活体 loop 不得被 B 驱逐")
            .isPresent();

        // 同会话合法活体对照：A 给自己的活体发消息仍然优先入队（不走历史门）
        tool.setSessionDirResolver(s -> null); // 刻意 diskless 验证合法活体优先于 diskless 门
        AgentToolResult<?> legitLiveRes = (AgentToolResult<?>) resumeMethod.invoke(
            tool, block(agentA, "legit live from A"), agentA, agentA,
            "legit live from A", "s", teamCtx(teamA, sessA));
        JsonNode legitLiveJson = json.readTree(String.valueOf(legitLiveRes.data()));
        assertThat(legitLiveJson.get("success").asBoolean()).isTrue();
        assertThat(legitLiveJson.get("delivery").asText()).isEqualTo("queued");
        assertThat(TeammateMailbox.readMailbox("alice", teamA))
            .anyMatch(m -> "legit live from A".equals(m.text()));

        // ── 7d) 合法同 owner 恢复对照：A 退役后由 A 自己恢复 alice@teamA 仍正常成功 ──
        spawner.registry().kill("t-live-A");
        spawner.registry().evictTerminalTask("t-live-A");
        when(bgRunner.findTask("t-live-A")).thenReturn(Optional.empty());
        tool.setSessionDirResolver(s -> sessionRoot);
        names.retireAgent(sessA, "alice", agentA, "completed", null);

        JsonNode legitResume = json.readTree(String.valueOf(
            tool.execute(block("alice", "legit resume by owner A"), teamCtx(teamA, sessA)).data()));
        assertThat(legitResume.get("success").asBoolean())
            .as("合法同 owner A 恢复自己的 alice@teamA 必须成功")
            .isTrue();
        assertThat(legitResume.get("agentId").asText()).isEqualTo(agentA);
        assertThat(spawner.registry().findByAgentId(agentA)).isPresent();
        assertThat(spawner.registry().findByAgentId(agentA).get().taskState().identity().parentSessionId())
            .isEqualTo(sessA);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    @FunctionalInterface
    private interface StreamScript {
        void onStream(String modelName, String effort, List<ChatMessageDto> history,
                      Consumer<String> onChunk, Consumer<AssistantMessage> onAssistant,
                      Consumer<ToolUseBlock> onToolCall, Runnable onComplete);
    }

    private static LlmProvider newSimpleStopProvider(List<LlmBoundaryCall> sink, String answer) {
        return newScriptedProvider(sink, (m, e, h, onChunk, onAssistant, onTool, onComplete) -> {
            if (onChunk != null) onChunk.accept(answer);
            if (onAssistant != null) onAssistant.accept(new AssistantMessage(answer, "stop", List.of(), ""));
            if (onComplete != null) onComplete.run();
        });
    }

    private static LlmProvider newScriptedProvider(List<LlmBoundaryCall> sink, StreamScript script) {
        return new LlmProvider() {
            @Override public String type() { return "anthropic"; }
            @Override public String chat(ProviderConfig config, String modelName, String systemPrompt, String userMessage) {
                return "ok";
            }
            @Override public void stream(ProviderConfig config, String modelName,
                    List<SystemPromptBlock> systemPromptBlocks, List<ChatMessageDto> history,
                    ArrayNode tools, Integer maxOutputTokensOverride, TaskBudgetParam taskBudget,
                    String effortValue, String querySource, Consumer<String> onChunk,
                    Consumer<AssistantMessage> onAssistantMessage, Consumer<ToolUseBlock> onToolCallComplete,
                    Consumer<String> onReasoningChunk, Runnable onStreamingFallback,
                    AbortController abortController, Consumer<Throwable> onError, Runnable onComplete,
                    Boolean skipCacheWrite, LlmCallScope scope, StreamIdleControl streamIdleControl) {
                sink.add(new LlmBoundaryCall(modelName, effortValue, new ArrayList<>(history)));
                script.onStream(modelName, effortValue, history, onChunk, onAssistantMessage, onToolCallComplete, onComplete);
            }
        };
    }

    private static SubagentExecutor buildRealSubagentExecutor(
            ToolRegistry registry, HookRegistry hookRegistry, LlmProvider fakeProvider) throws Exception {
        LlmProviderFactory factory = mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(fakeProvider);
        when(factory.getProvider(any())).thenReturn(fakeProvider);

        AgentLoopContextFactory realCtxFactory = new AgentLoopContextFactory();
        setField(realCtxFactory, "toolRegistry", registry);
        setField(realCtxFactory, "hookRegistry", hookRegistry);
        setField(realCtxFactory, "llmProviderFactory", factory);

        ProviderConfig localUnused = new ProviderConfig("http://127.0.0.1:1/unused", "dummy-local-test-key");
        SubagentExecutor exec = new SubagentExecutor(
            registry, hookRegistry, null, factory, localUnused, "fallback-model", "sys");
        exec.setContextFactory(realCtxFactory);
        return exec;
    }

    private Tool newProbeTool(String name, AtomicReference<ToolUseContext> sink) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return "probe"; }
            @Override public ObjectNode inputSchema() { return json.createObjectNode(); }
            @Override public AgentToolResult execute(ToolUseBlock call) { return ToolResult.success(call.id(), "ok"); }
            @Override public AgentToolResult execute(ToolUseBlock call, ToolUseContext ctx) {
                sink.set(ctx);
                return ToolResult.success(call.id(), "probe-ok");
            }
        };
    }

    private static AutonomousAgentLoop newLiveLoop(
            String agentId, String name, String team, String taskId, String ownerSessionId) {
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        loop.setAgentId(agentId);
        loop.setAgentName(name);
        loop.setTeamName(team);
        loop.setTaskId(taskId);
        loop.setTaskState(new InProcessTeammateTaskState(
            taskId, new TeammateIdentity(agentId, name, team, null, false, ownerSessionId),
            "work", null, false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(), false, false, 0, 0,
            null, null, null, new ArrayList<>()));
        return loop;
    }

    private static void setField(Object target, String name, Object val) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, val);
    }

    private SendMessageTool buildRetiredTool(
            String sessionId, String team, String agentId, Path sessionRoot, TeammateRelauncher relauncher) {
        String name = agentId.contains("@") ? agentId.substring(0, agentId.indexOf('@')) : agentId;
        AgentNameRegistry agents = new AgentNameRegistry();
        agents.register(sessionId, name, agentId);
        agents.retireAgent(sessionId, name, agentId, "completed", null);
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.getTask(agentId)).thenReturn(Optional.empty());
        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(agents);
        SendMessageTool tool = new SendMessageTool(new TeamHelpers());
        tool.setRecipientResolver(resolver);
        tool.setAgentNameRegistry(agents);
        tool.setSpawnInProcess(new SpawnInProcess((TaskFrameworkService) null));
        tool.setBackgroundTaskRunner(runner);
        tool.setSessionDirResolver(id -> sessionRoot);
        tool.setTeammateRelauncher(relauncher);
        return tool;
    }

    private static Tool mockTool(String name) {
        Tool t = mock(Tool.class);
        when(t.name()).thenReturn(name);
        when(t.isEnabled()).thenReturn(true);
        return t;
    }

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private void writeTeamConfig(String team, String leadSessionId, String... memberNames) {
        TeamHelpers helpers = new TeamHelpers();
        ObjectNode config = json.createObjectNode();
        config.put("name", team);
        config.put("createdAt", System.currentTimeMillis());
        config.put("leadAgentId", "team-lead@" + team);
        config.put("leadSessionId", leadSessionId);
        ArrayNode members = config.putArray("members");
        for (String name : memberNames) {
            ObjectNode member = members.addObject();
            member.put("agentId", name + "@" + team);
            member.put("name", name);
            member.put("joinedAt", System.currentTimeMillis());
            member.put("tmuxPaneId", "");
            member.set("subscriptions", json.createArrayNode());
        }
        helpers.writeConfig(team, config.toString());
    }

    private ToolUseBlock block(String to, String message) {
        ObjectNode input = json.createObjectNode();
        input.put("to", to);
        input.put("message", message);
        input.put("summary", "s");
        return new ToolUseBlock(UUID.randomUUID().toString(), "SendMessage", input);
    }

    private ToolUseContext teamCtx(String team, String sessionId) {
        Map<String, Object> appState = new LinkedHashMap<>();
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("teamName", team);
        tc.put("leadAgentId", "team-lead@" + team);
        appState.put("teamContext", tc);
        return ToolUseContext.of(
            AgentContext.createAgentId(), sessionId,
            PermissionMode.DEFAULT, List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(),
            false, "", null, null, null, null,
            prev -> appState, updater -> {}, null, null);
    }
}
