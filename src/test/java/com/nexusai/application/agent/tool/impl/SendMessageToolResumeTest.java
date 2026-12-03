package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.acp.AcpConversation;
import com.nexusai.application.agent.subagent.AgentDefinition;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.ResumeService;
import com.nexusai.application.agent.tasks.AsyncAgentResult;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SendMessage 对已停止 agent 的热启动 · 对齐 CC
 * 「names keep working after an agent completes (a send resumes it from its transcript)」。
 *
 * <h2>WHY（意图验证 · 规则九）</h2>
 * <p>如果只把消息塞进队列：agent 已结束时没有人消费它，消息<b>静默丢失</b>，
 * 调用方却拿到 success。本用例锁死「已停止 ⇒ 走 resume，不再 queue」。
 */
@DisplayName("[agent-resume-align] SendMessage 热启动已停止子代理")
class SendMessageToolResumeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("agent 已停止 ⇒ resume 同一 agent，不再只入队")
    void stoppedAgent_resumes() throws Exception {
        AgentNameRegistry registry = mock(AgentNameRegistry.class);
        when(registry.resolveEntry("sess-1", "researcher"))
            .thenReturn(new AgentNameRegistry.AgentNameEntry("sess-1", "researcher", "a1234567890abcdef"));
        ResumeService resume = mock(ResumeService.class);
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask completed = new BackgroundTask(
            "a1234567890abcdef", TaskType.LOCAL_AGENT, BackgroundTaskStatus.COMPLETED,
            "done", null, 1L, 2L, null, "", 0L, true, null, true, "sess-1",
            null, null, null, null, null, null);
        when(runner.getTask("a1234567890abcdef")).thenReturn(Optional.of(completed));

        SendMessageTool tool = new SendMessageTool(null);
        tool.setAgentNameRegistry(registry);
        tool.setResumeServiceProvider(provider(resume));
        tool.setBackgroundTaskRunner(runner);
        tool.setSessionDirResolver(s -> java.nio.file.Paths.get("."));
        ToolUseContext ctx = mock(ToolUseContext.class);
        when(ctx.sessionId()).thenReturn("sess-1");

        ToolResult<?> r = (ToolResult<?>) tool.execute(new ToolUseBlock("c1", "SendMessage",
            JSON.readTree("{\"to\":\"researcher\",\"message\":\"keep going\"}")), ctx);

        // 模型发起的自动 resume → userInitiated=false（stoppedByUser 门据此拦截用户停止过的 agent）；
        // [lineage] 发起方身份取 ToolUseContext（此处 mock 无 agentId → null，lineage 由 ResumeService 现算）
        verify(resume).resumeAgentBackgroundForLineage(any(), eq("keep going"), any(), eq("sess-1"),
            any(), eq(false), org.mockito.ArgumentMatchers.nullable(String.class));
        verify(registry, never()).queue(anyString(), anyString());
        // CC 成功文案逐字：`Resuming agent <name>`（偏移 356128040 ws()）
        assertThat(String.valueOf(r.data())).contains("Resuming agent researcher");
    }

    @Test
    @DisplayName("agent 仍在运行 ⇒ 只入队（不触发 resume）")
    void runningAgent_queues() throws Exception {
        AgentNameRegistry registry = mock(AgentNameRegistry.class);
        when(registry.resolveEntry("sess-1", "researcher"))
            .thenReturn(new AgentNameRegistry.AgentNameEntry("sess-1", "researcher", "a1234567890abcdef"));
        when(registry.queueWithOutcome("a1234567890abcdef", "sess-1", "team-lead", "status?", null, "coordinator"))
            .thenReturn(AgentNameRegistry.QueueOutcome.QUEUED_FOR_LIVE_AGENT);
        ResumeService resume = mock(ResumeService.class);
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask running = new BackgroundTask(
            "a1234567890abcdef", TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
            "working", null, 1L, null, null, "", 0L, false, null, true, "sess-1",
            null, null, null, null, null, null);
        when(runner.getTask("a1234567890abcdef")).thenReturn(Optional.of(running));

        SendMessageTool tool = new SendMessageTool(null);
        tool.setAgentNameRegistry(registry);
        tool.setResumeServiceProvider(provider(resume));
        tool.setBackgroundTaskRunner(runner);
        tool.setSessionDirResolver(s -> java.nio.file.Paths.get("."));
        ToolUseContext ctx = mock(ToolUseContext.class);
        when(ctx.sessionId()).thenReturn("sess-1");

        tool.execute(new ToolUseBlock("c2", "SendMessage",
            JSON.readTree("{\"to\":\"researcher\",\"message\":\"status?\"}")), ctx);

        // [agent-notice + Fix-Recovery] 入队走 queueWithOutcome（确认活体才返回 queued）
        verify(registry).queueWithOutcome("a1234567890abcdef", "sess-1", "team-lead", "status?", null, "coordinator");
        verify(resume, never()).resumeAgentBackgroundForLineage(any(), anyString(), any(), anyString(),
            any(), org.mockito.ArgumentMatchers.anyBoolean(),
            org.mockito.ArgumentMatchers.nullable(String.class));
    }

    @Test
    @DisplayName("Fix-Recovery P1：SUBAGENT_RESUME_ALREADY_RUNNING 且非活体不假 queued，改走 stranded_retry_scheduled")
    void p1_alreadyRunning_notLive_schedulesStrandedInsteadOfFakeQueued() throws Exception {
        String agentId = "a1234567890abcdef";
        AgentNameRegistry realRegistry = new AgentNameRegistry();
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.getTask(agentId)).thenReturn(Optional.empty());
        realRegistry.setBackgroundTaskRunner(runner);
        realRegistry.register("sess-p1", "worker", agentId);

        // 确认 queueWithOutcome 对非活体返回 TARGET_NOT_LIVE 且不入内存队列
        assertThat(realRegistry.queueWithOutcome(agentId, "sess-p1", "team-lead", "probe", null, "coordinator"))
            .isEqualTo(AgentNameRegistry.QueueOutcome.TARGET_NOT_LIVE);
        assertThat(realRegistry.hasPending(agentId)).isFalse();

        ResumeService resume = mock(ResumeService.class);
        when(resume.resumeAgentBackgroundForLineage(anyString(), anyString(), any(), anyString(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.nullable(String.class)))
            .thenThrow(new com.nexusai.application.agent.subagent.ResumeErrorCode.ResumeException(
                com.nexusai.application.agent.subagent.ResumeErrorCode.SUBAGENT_RESUME_ALREADY_RUNNING,
                "already running"));

        java.util.List<Long> delays = new java.util.ArrayList<>();
        com.nexusai.application.agent.subagent.StrandedAgentRetryManager mgr =
            new com.nexusai.application.agent.subagent.StrandedAgentRetryManager();
        mgr.setRetryScheduler((d, r) -> {
            delays.add(d);
            return () -> {};
        });

        SendMessageTool tool = new SendMessageTool(null);
        tool.setAgentNameRegistry(realRegistry);
        tool.setBackgroundTaskRunner(runner);
        tool.setResumeServiceProvider(provider(resume));
        tool.setStrandedAgentRetryManager(mgr);
        tool.setSessionDirResolver(s -> java.nio.file.Paths.get("."));
        ToolUseContext ctx = mock(ToolUseContext.class);
        when(ctx.sessionId()).thenReturn("sess-p1");

        ToolResult<?> r = (ToolResult<?>) tool.execute(new ToolUseBlock("c3", "SendMessage",
            JSON.readTree("{\"to\":\"worker\",\"message\":\"follow up\"}")), ctx);
        com.fasterxml.jackson.databind.JsonNode out = JSON.readTree(String.valueOf(r.data()));
        assertThat(out.path("success").asBoolean()).isTrue();
        assertThat(out.path("delivery").asText()).isEqualTo("stranded_retry_scheduled");
        assertThat(delays).hasSize(1);
    }

    @Test
    @DisplayName("Fix-Recovery P1：真实 ResumeService isStopPending → STILL_STOPPING 入 stranded；TERMINAL 错误 0 重试")
    void p1_realResumeService_stillStoppingRetries_terminalZeroRetries() throws Exception {
        String agentId = "aabcdef0123456789";
        AgentNameRegistry reg = new AgentNameRegistry();
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.isStopPending(agentId)).thenReturn(true);
        when(runner.getTask(agentId)).thenReturn(Optional.empty());
        reg.setBackgroundTaskRunner(runner);
        reg.register("sess-p1b", "worker2", agentId);

        ResumeService realResume = new ResumeService();
        realResume.setBackgroundTaskRunner(runner);

        java.util.List<Long> delays = new java.util.ArrayList<>();
        com.nexusai.application.agent.subagent.StrandedAgentRetryManager mgr =
            new com.nexusai.application.agent.subagent.StrandedAgentRetryManager();
        mgr.setRetryScheduler((d, r) -> {
            delays.add(d);
            return () -> {};
        });

        SendMessageTool tool = new SendMessageTool(null);
        tool.setAgentNameRegistry(reg);
        tool.setBackgroundTaskRunner(runner);
        tool.setResumeServiceProvider(provider(realResume));
        tool.setStrandedAgentRetryManager(mgr);
        tool.setSessionDirResolver(s -> java.nio.file.Paths.get("."));
        ToolUseContext ctx = mock(ToolUseContext.class);
        when(ctx.sessionId()).thenReturn("sess-p1b");

        ToolResult<?> r = (ToolResult<?>) tool.execute(new ToolUseBlock("c4", "SendMessage",
            JSON.readTree("{\"to\":\"worker2\",\"message\":\"wait and resume\"}")), ctx);
        com.fasterxml.jackson.databind.JsonNode out = JSON.readTree(String.valueOf(r.data()));
        assertThat(out.path("delivery").asText()).isEqualTo("stranded_retry_scheduled");
        assertThat(delays).hasSize(1);

        // P1-B: unregister leftover pending -> hands off to StrandedAgentRetryManager for subagent, NOT teammate
        BackgroundTask running = new BackgroundTask(
            agentId, TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
            "run", null, 1L, null, null, "", 0L, false, null, true, "sess-p1c",
            null, null, null, null, null, null);
        when(runner.getTask(agentId)).thenReturn(Optional.of(running));
        AgentNameRegistry regFlush = new AgentNameRegistry();
        regFlush.setBackgroundTaskRunner(runner);
        regFlush.setStrandedAgentRetryManager(mgr);
        regFlush.register("sess-p1c", "sub", agentId);
        assertThat(regFlush.queueWithOutcome(agentId, "sess-p1c", "team-lead", "leftover msg", null, "coordinator"))
            .isEqualTo(AgentNameRegistry.QueueOutcome.QUEUED_FOR_LIVE_AGENT);
        regFlush.unregister("sess-p1c", "sub", agentId);
        assertThat(mgr.hasActiveState("sess-p1c", agentId)).isTrue();
    }

    // ════════════════════════════════════════════════════════════════════
    // Fix-Recovery-TestBoundary: ACP / 外部 CLI RESUME_BG 代际 owned 终态回归
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("ACP 后台续接：旧 A 在同 id 新 B 注册后完成/失败，绝不改写 B 状态/controller/Framework 或向 ownerB 发错通知")
    void externalAcpBackgroundResume_staleACompleteAndFailAfterBReRegisters_neverCorruptsB() throws Exception {
        for (boolean staleFail : List.of(false, true)) {
            String sharedId = staleFail ? "a9100000000000002" : "a9100000000000001";
            String ownerA = "sess-acp-stale-A-" + staleFail;
            String ownerB = "sess-acp-stale-B-" + staleFail;
            String extType = "ext-acp-worker";
            writeExternalAgentMeta(ownerA, sharedId, extType, "acp-conv-1");

            NotificationQueue queue = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            CountDownLatch tailDone = new CountDownLatch(1);
            AtomicReference<Boolean> tailTransitioned = new AtomicReference<>();

            BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
                @Override
                public boolean completeOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                       AbortController expectedAbortController,
                                                       AsyncAgentResult result) {
                    boolean res = super.completeOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, result);
                    if (sharedId.equals(taskId) && ownerA.equals(expectedOwnerSessionId)) {
                        tailTransitioned.set(res);
                        tailDone.countDown();
                    }
                    return res;
                }

                @Override
                public boolean failOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                   AbortController expectedAbortController,
                                                   String error) {
                    boolean res = super.failOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, error);
                    if (sharedId.equals(taskId) && ownerA.equals(expectedOwnerSessionId)) {
                        tailTransitioned.set(res);
                        tailDone.countDown();
                    }
                    return res;
                }
            };

            AgentDefinition.ExternalAgentDefinition extDef = AgentDefinition.ExternalAgentDefinition
                .builder(extType, "acp test agent", "userSettings", "")
                .runtime("acp")
                .build();
            SubagentTool subTool = new SubagentTool(
                List.of(), null, null, null, "test-model", "", null, tempDir, List.of(extDef));

            CountDownLatch enteredPromptA = new CountDownLatch(1);
            CountDownLatch releasePromptA = new CountDownLatch(1);
            AtomicBoolean convClosed = new AtomicBoolean(false);

            AgentNameRegistry nameReg = new AgentNameRegistry();
            nameReg.register(ownerA, "acp-worker", sharedId);

            SendMessageTool tool = new SendMessageTool(null);
            tool.setAgentNameRegistry(nameReg);
            tool.setSubagentTool(subTool);
            tool.setBackgroundTaskRunner(btr);
            tool.setSessionDirResolver(s -> tempDir);
            tool.setAcpResumeLauncher((ext, model, cwd, convId, sess, agId, sum, ctx) -> new SendMessageTool.AcpResumeHandle() {
                @Override
                public AcpConversation.Turn prompt(String content) {
                    enteredPromptA.countDown();
                    try {
                        releasePromptA.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (staleFail) {
                        throw new RuntimeException("STALE_ACP_ERROR_FROM_A");
                    }
                    return new AcpConversation.Turn(null, "end_turn", "completed", "STALE_ACP_OUTPUT_A", null, 1, 15L);
                }

                @Override
                public void close() {
                    convClosed.set(true);
                }
            });

            ToolUseContext ctxA = mock(ToolUseContext.class);
            when(ctxA.sessionId()).thenReturn(ownerA);

            ToolResult<?> res = (ToolResult<?>) tool.execute(
                new ToolUseBlock("c-acp-" + staleFail, "SendMessage",
                    JSON.readTree("{\"to\":\"acp-worker\",\"message\":\"continue acp\"}")),
                ctxA);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("success").asBoolean()).isTrue();
            assertThat(enteredPromptA.await(5, TimeUnit.SECONDS)).isTrue();

            AbortController acA = btr.taskAbortController(sharedId);
            assertThat(acA).isNotNull();
            assertThat(btr.cancelOwnedAsyncAgent(sharedId, ownerA, acA, true)).isTrue();
            assertThat(btr.getTask(sharedId)).isEmpty();
            assertThat(fw.getTask(sharedId)).isEmpty();

            // 同 id 注册新代际 B（真实 ownerB + 独立 AbortController）
            BackgroundTaskRunner.AsyncAgentRegistration regB = btr.registerAsyncAgentOwned(
                sharedId, "live-B-acp", "work B", extType, null, ownerB);
            AbortController acB = regB.abortController();
            assertThat(acB).isNotSameAs(acA);

            // 放行旧 A 异步尾部完成/失败
            releasePromptA.countDown();
            assertThat(tailDone.await(5, TimeUnit.SECONDS))
                .as("旧 A 必须经 owned API 结束尾部并被 skip（staleFail=%s）", staleFail).isTrue();
            assertThat(tailTransitioned.get()).isFalse();

            BackgroundTask bAfter = btr.getTaskById(sharedId);
            Optional<BackgroundTask> fwB = fw.getTask(sharedId);
            AbortController ctrlAfter = btr.taskAbortController(sharedId);
            boolean acBCancelled = acB.isCancelled();
            List<NotificationQueue.QueueItem> ownerBNotifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
                .stream().filter(i -> ownerB.equals(i.sessionId())).toList();

            btr.cancelOwnedAsyncAgent(sharedId, ownerB, acB, true);

            assertThat(bAfter).isNotNull();
            assertThat(bAfter.status())
                .as("staleFail=%s: 旧 ACP 回调绝不得把 B 置为终态", staleFail)
                .isEqualTo(BackgroundTaskStatus.RUNNING);
            assertThat(bAfter.sessionId()).isEqualTo(ownerB);
            assertThat(bAfter.result()).isNull();
            assertThat(bAfter.error()).isNull();
            assertThat(ctrlAfter)
                .as("staleFail=%s: 旧 ACP 回调绝不得删除或替换 B 的 AbortController", staleFail)
                .isSameAs(acB);
            assertThat(acBCancelled).isFalse();
            assertThat(fwB).isPresent().get().satisfies(t -> {
                assertThat(t.status()).isEqualTo(BackgroundTaskStatus.RUNNING);
                assertThat(t.sessionId()).isEqualTo(ownerB);
            });
            assertThat(ownerBNotifs)
                .as("staleFail=%s: 旧 ACP 回调绝不得向 ownerB 发错主通知", staleFail)
                .isEmpty();
        }
    }

    @Test
    @DisplayName("外部 CLI 后台续接：旧 A 在同 id 新 B 注册后完成/失败/异常，B 状态/controller/Framework/通知均不变")
    void externalCliBackgroundResume_staleACompleteAndFailAfterBReRegisters_neverCorruptsB() throws Exception {
        for (String mode : List.of("completed", "failed", "throw")) {
            String sharedId = "a920000000000000" + Math.abs(mode.hashCode() % 10);
            String ownerA = "sess-cli-stale-A-" + mode;
            String ownerB = "sess-cli-stale-B-" + mode;
            String extType = "ext-codex-worker";
            writeExternalAgentMeta(ownerA, sharedId, extType, "codex-thread-1");

            NotificationQueue queue = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            CountDownLatch tailDone = new CountDownLatch(1);
            AtomicReference<Boolean> tailTransitioned = new AtomicReference<>();

            BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
                @Override
                public boolean completeOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                       AbortController expectedAbortController,
                                                       AsyncAgentResult result) {
                    boolean res = super.completeOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, result);
                    if (sharedId.equals(taskId) && ownerA.equals(expectedOwnerSessionId)) {
                        tailTransitioned.set(res);
                        tailDone.countDown();
                    }
                    return res;
                }

                @Override
                public boolean failOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                   AbortController expectedAbortController,
                                                   String error) {
                    boolean res = super.failOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, error);
                    if (sharedId.equals(taskId) && ownerA.equals(expectedOwnerSessionId)) {
                        tailTransitioned.set(res);
                        tailDone.countDown();
                    }
                    return res;
                }
            };

            AgentDefinition.ExternalAgentDefinition extDef = AgentDefinition.ExternalAgentDefinition
                .builder(extType, "codex test agent", "userSettings", "")
                .runtime("codex")
                .build();
            SubagentTool subTool = new SubagentTool(
                List.of(), null, null, null, "test-model", "", null, tempDir, List.of(extDef));

            CountDownLatch enteredCliA = new CountDownLatch(1);
            CountDownLatch releaseCliA = new CountDownLatch(1);

            AgentNameRegistry nameReg = new AgentNameRegistry();
            nameReg.register(ownerA, "cli-worker", sharedId);

            SendMessageTool tool = new SendMessageTool(null);
            tool.setAgentNameRegistry(nameReg);
            tool.setSubagentTool(subTool);
            tool.setBackgroundTaskRunner(btr);
            tool.setSessionDirResolver(s -> tempDir);
            tool.setExternalCliResumeRunner((ext, prompt, model, cwd, sess, agId, sum, convId) -> {
                enteredCliA.countDown();
                try {
                    releaseCliA.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if ("throw".equals(mode)) {
                    throw new RuntimeException("STALE_CLI_THROW_A");
                }
                if ("failed".equals(mode)) {
                    return SubagentExecutor.SubagentResult.failed("STALE_CLI_FAILED_A", 0, 10L, agId);
                }
                return SubagentExecutor.SubagentResult.completed("STALE_CLI_COMPLETED_A", 2, 20L, agId);
            });

            ToolUseContext ctxA = mock(ToolUseContext.class);
            when(ctxA.sessionId()).thenReturn(ownerA);

            ToolResult<?> res = (ToolResult<?>) tool.execute(
                new ToolUseBlock("c-cli-" + mode, "SendMessage",
                    JSON.readTree("{\"to\":\"cli-worker\",\"message\":\"continue cli\"}")),
                ctxA);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("success").asBoolean()).isTrue();
            assertThat(enteredCliA.await(5, TimeUnit.SECONDS)).isTrue();

            AbortController acA = btr.taskAbortController(sharedId);
            assertThat(acA).isNotNull();
            assertThat(btr.cancelOwnedAsyncAgent(sharedId, ownerA, acA, true)).isTrue();

            BackgroundTaskRunner.AsyncAgentRegistration regB = btr.registerAsyncAgentOwned(
                sharedId, "live-B-cli", "work B", extType, null, ownerB);
            AbortController acB = regB.abortController();

            releaseCliA.countDown();
            assertThat(tailDone.await(5, TimeUnit.SECONDS))
                .as("mode=%s: 旧 CLI 尾部必须走 owned API 并 skip", mode).isTrue();
            assertThat(tailTransitioned.get()).isFalse();

            BackgroundTask bAfter = btr.getTaskById(sharedId);
            Optional<BackgroundTask> fwB = fw.getTask(sharedId);
            AbortController ctrlAfter = btr.taskAbortController(sharedId);
            boolean acBCancelled = acB.isCancelled();
            List<NotificationQueue.QueueItem> ownerBNotifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
                .stream().filter(i -> ownerB.equals(i.sessionId())).toList();

            btr.cancelOwnedAsyncAgent(sharedId, ownerB, acB, true);

            assertThat(bAfter).isNotNull();
            assertThat(bAfter.status()).isEqualTo(BackgroundTaskStatus.RUNNING);
            assertThat(bAfter.sessionId()).isEqualTo(ownerB);
            assertThat(bAfter.result()).isNull();
            assertThat(bAfter.error()).isNull();
            assertThat(ctrlAfter).isSameAs(acB);
            assertThat(acBCancelled).isFalse();
            assertThat(fwB).isPresent().get().satisfies(t -> {
                assertThat(t.status()).isEqualTo(BackgroundTaskStatus.RUNNING);
                assertThat(t.sessionId()).isEqualTo(ownerB);
            });
            assertThat(ownerBNotifs).isEmpty();
        }
    }

    @Test
    @DisplayName("ACP 与外部 CLI 当前代际正向对照：正常完成与失败准确写终态并向真实 owner 通知恰一次")
    void externalBackgroundResume_currentGenerationCompleteAndFail_writesTerminalAndNotifiesOwnerOnce() throws Exception {
        for (String variant : List.of("acp-complete", "acp-fail", "cli-complete", "cli-fail")) {
            String agentId = "a930000000000000" + Math.abs(variant.hashCode() % 10);
            String owner = "sess-ext-pos-" + variant;
            boolean isAcp = variant.startsWith("acp-");
            boolean isFail = variant.endsWith("-fail");
            String extType = isAcp ? "ext-acp-pos" : "ext-cli-pos";
            writeExternalAgentMeta(owner, agentId, extType, "conv-pos-" + variant);

            NotificationQueue queue = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            CountDownLatch tailDone = new CountDownLatch(1);
            BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
                @Override
                public boolean completeOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                       AbortController expectedAbortController,
                                                       AsyncAgentResult result) {
                    boolean res = super.completeOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, result);
                    if (agentId.equals(taskId) && owner.equals(expectedOwnerSessionId)) {
                        tailDone.countDown();
                    }
                    return res;
                }

                @Override
                public boolean failOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                   AbortController expectedAbortController,
                                                   String error) {
                    boolean res = super.failOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, error);
                    if (agentId.equals(taskId) && owner.equals(expectedOwnerSessionId)) {
                        tailDone.countDown();
                    }
                    return res;
                }
            };

            AgentDefinition.ExternalAgentDefinition extDef = AgentDefinition.ExternalAgentDefinition
                .builder(extType, "pos ext agent", "userSettings", "")
                .runtime(isAcp ? "acp" : "codex")
                .build();
            SubagentTool subTool = new SubagentTool(
                List.of(), null, null, null, "test-model", "", null, tempDir, List.of(extDef));

            AgentNameRegistry nameReg = new AgentNameRegistry();
            nameReg.register(owner, "pos-worker", agentId);

            SendMessageTool tool = new SendMessageTool(null);
            tool.setAgentNameRegistry(nameReg);
            tool.setSubagentTool(subTool);
            tool.setBackgroundTaskRunner(btr);
            tool.setSessionDirResolver(s -> tempDir);
            tool.setAcpResumeLauncher((ext, model, cwd, convId, sess, agId, sum, ctx) -> new SendMessageTool.AcpResumeHandle() {
                @Override
                public AcpConversation.Turn prompt(String content) {
                    if (isFail) throw new RuntimeException("POS_FAIL_" + variant);
                    return new AcpConversation.Turn(null, "end_turn", "completed", "POS_OK_" + variant, null, 1, 12L);
                }
                @Override public void close() {}
            });
            tool.setExternalCliResumeRunner((ext, prompt, model, cwd, sess, agId, sum, convId) -> {
                if (isFail) return SubagentExecutor.SubagentResult.failed("POS_FAIL_" + variant, 0, 10L, agId);
                return SubagentExecutor.SubagentResult.completed("POS_OK_" + variant, 1, 12L, agId);
            });

            ToolUseContext ctx = mock(ToolUseContext.class);
            when(ctx.sessionId()).thenReturn(owner);

            ToolResult<?> res = (ToolResult<?>) tool.execute(
                new ToolUseBlock("c-pos-" + variant, "SendMessage",
                    JSON.readTree("{\"to\":\"pos-worker\",\"message\":\"run pos\"}")),
                ctx);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("success").asBoolean()).isTrue();
            assertThat(out.path("message").asText()).contains("You'll be notified when it finishes.");

            assertThat(tailDone.await(5, TimeUnit.SECONDS)).isTrue();

            BackgroundTask finalTask = btr.getTaskById(agentId);
            assertThat(finalTask).isNotNull();
            assertThat(finalTask.status())
                .isEqualTo(isFail ? BackgroundTaskStatus.FAILED : BackgroundTaskStatus.COMPLETED);
            assertThat(finalTask.sessionId()).isEqualTo(owner);
            assertThat(btr.taskAbortController(agentId)).isNull();
            assertThat(fw.getTask(agentId)).isEmpty();

            List<NotificationQueue.QueueItem> notifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
                .stream().filter(i -> owner.equals(i.sessionId())).toList();
            assertThat(notifs).hasSize(1);
            assertThat(notifs.get(0).value()).contains(isFail ? ("POS_FAIL_" + variant) : ("POS_OK_" + variant));
        }
    }

    @Test
    @DisplayName("外部后台续接：未注入 runner / owned 注册返回 null / 注册抛错 → 仍派发消息、不假称已追踪、零终态写入且不改他任务")
    void externalBackgroundResume_unregisteredOrRejected_dispatchesWithoutFakeTrackingOrTerminalWrites() throws Exception {
        String agentId = "a9400000000000001";
        String owner = "sess-ext-untracked";
        String extType = "ext-codex-untracked";
        writeExternalAgentMeta(owner, agentId, extType, "codex-untracked-1");

        AgentDefinition.ExternalAgentDefinition extDef = AgentDefinition.ExternalAgentDefinition
            .builder(extType, "untracked codex", "userSettings", "")
            .runtime("codex")
            .build();
        SubagentTool subTool = new SubagentTool(
            List.of(), null, null, null, "test-model", "", null, tempDir, List.of(extDef));

        ToolUseContext ctx = mock(ToolUseContext.class);
        when(ctx.sessionId()).thenReturn(owner);

        // Case 1: runner == null
        {
            AgentNameRegistry nameReg = new AgentNameRegistry();
            nameReg.register(owner, "untr-worker-1", agentId);
            CountDownLatch dispatched = new CountDownLatch(1);
            SendMessageTool tool = new SendMessageTool(null);
            tool.setAgentNameRegistry(nameReg);
            tool.setSubagentTool(subTool);
            tool.setSessionDirResolver(s -> tempDir);
            tool.setExternalCliResumeRunner((ext, prompt, model, cwd, sess, agId, sum, convId) -> {
                dispatched.countDown();
                return SubagentExecutor.SubagentResult.completed("OK_NO_RUNNER", 0, 5L, agId);
            });
            ToolResult<?> res = (ToolResult<?>) tool.execute(
                new ToolUseBlock("c-untr-1", "SendMessage",
                    JSON.readTree("{\"to\":\"untr-worker-1\",\"message\":\"dispatch without runner\"}")),
                ctx);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("success").asBoolean()).isTrue();
            assertThat(out.path("tracked").asBoolean(true)).isFalse();
            assertThat(out.path("message").asText()).doesNotContain("You'll be notified");
            assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
        }

        // Case 2: runner.registerAsyncAgentOwned returns null (ACP path: conv.close() runs strictly AFTER completeBackgroundResume)
        {
            String acpId = "a9400000000000002";
            String acpType = "ext-acp-untracked";
            writeExternalAgentMeta(owner, acpId, acpType, "acp-untracked-2");
            AgentDefinition.ExternalAgentDefinition acpDef = AgentDefinition.ExternalAgentDefinition
                .builder(acpType, "untracked acp", "userSettings", "")
                .runtime("acp")
                .build();
            SubagentTool acpSubTool = new SubagentTool(
                List.of(), null, null, null, "test-model", "", null, tempDir, List.of(acpDef));

            BackgroundTaskRunner mockRunner = mock(BackgroundTaskRunner.class);
            when(mockRunner.getTask(acpId)).thenReturn(Optional.empty());
            when(mockRunner.registerAsyncAgentOwned(any(), any(), any(), any(), any(), any())).thenReturn(null);
            when(mockRunner.registerAsyncAgent(any(), any(), any(), any(), any(), any()))
                .thenReturn(new BackgroundTask(acpId, TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
                    "legacy", null, 1L, null, null, "/tmp/x.out", 0L, false));

            AgentNameRegistry nameReg = new AgentNameRegistry();
            nameReg.register(owner, "untr-worker-2", acpId);
            CountDownLatch dispatched = new CountDownLatch(1);
            CountDownLatch closedAfterTail = new CountDownLatch(1);
            SendMessageTool tool = new SendMessageTool(null);
            tool.setAgentNameRegistry(nameReg);
            tool.setSubagentTool(acpSubTool);
            tool.setBackgroundTaskRunner(mockRunner);
            tool.setSessionDirResolver(s -> tempDir);
            tool.setAcpResumeLauncher((ext, model, cwd, convId, sess, agId, sum, c) -> new SendMessageTool.AcpResumeHandle() {
                @Override
                public AcpConversation.Turn prompt(String content) {
                    dispatched.countDown();
                    return new AcpConversation.Turn(null, "end_turn", "completed", "OK_NULL_REG", null, 0, 5L);
                }
                @Override
                public void close() {
                    closedAfterTail.countDown();
                }
            });
            ToolResult<?> res = (ToolResult<?>) tool.execute(
                new ToolUseBlock("c-untr-2", "SendMessage",
                    JSON.readTree("{\"to\":\"untr-worker-2\",\"message\":\"dispatch null owned\"}")),
                ctx);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("success").asBoolean()).isTrue();
            assertThat(out.path("tracked").asBoolean(true)).isFalse();
            assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(closedAfterTail.await(5, TimeUnit.SECONDS)).isTrue();

            verify(mockRunner, never()).registerAsyncAgent(any(), any(), any(), any(), any(), any());
            verify(mockRunner, never()).completeAsyncAgent(any(), any());
            verify(mockRunner, never()).failAsyncAgent(any(), any());
            verify(mockRunner, never()).completeOwnedAsyncAgent(any(), any(), any(), any());
            verify(mockRunner, never()).failOwnedAsyncAgent(any(), any(), any(), any());
        }

        // Case 3: runner.registerAsyncAgentOwned throws RuntimeException (still dispatches, zero terminal writes, does not touch live B)
        {
            String acpId3 = "a9400000000000003";
            String acpType3 = "ext-acp-untracked-3";
            writeExternalAgentMeta(owner, acpId3, acpType3, "acp-untracked-3");
            AgentDefinition.ExternalAgentDefinition acpDef3 = AgentDefinition.ExternalAgentDefinition
                .builder(acpType3, "untracked acp 3", "userSettings", "")
                .runtime("acp")
                .build();
            SubagentTool acpSubTool3 = new SubagentTool(
                List.of(), null, null, null, "test-model", "", null, tempDir, List.of(acpDef3));

            NotificationQueue queue = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            BackgroundTaskRunner throwingBtr = new BackgroundTaskRunner(queue, fw) {
                @Override
                public AsyncAgentRegistration registerAsyncAgentOwned(
                        String id, String desc, String prompt, String type,
                        AbortController parentAbort, String createSessionId) {
                    if (owner.equals(createSessionId)) {
                        throw new RuntimeException("simulated-registration-failure");
                    }
                    return super.registerAsyncAgentOwned(id, desc, prompt, type, parentAbort, createSessionId);
                }
            };
            AgentNameRegistry nameReg = new AgentNameRegistry();
            nameReg.register(owner, "untr-worker-3", acpId3);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch closedAfterTail = new CountDownLatch(1);
            SendMessageTool tool = new SendMessageTool(null);
            tool.setAgentNameRegistry(nameReg);
            tool.setSubagentTool(acpSubTool3);
            tool.setBackgroundTaskRunner(throwingBtr);
            tool.setSessionDirResolver(s -> tempDir);
            tool.setAcpResumeLauncher((ext, model, cwd, convId, sess, agId, sum, c) -> new SendMessageTool.AcpResumeHandle() {
                @Override
                public AcpConversation.Turn prompt(String content) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new AcpConversation.Turn(null, "end_turn", "completed", "UNTRACKED_OK", null, 0, 5L);
                }
                @Override
                public void close() {
                    closedAfterTail.countDown();
                }
            });

            ToolResult<?> res = (ToolResult<?>) tool.execute(
                new ToolUseBlock("c-untr-3", "SendMessage",
                    JSON.readTree("{\"to\":\"untr-worker-3\",\"message\":\"dispatch reg throws\"}")),
                ctx);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("success").asBoolean()).isTrue();
            assertThat(out.path("tracked").asBoolean(true)).isFalse();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            BackgroundTaskRunner.AsyncAgentRegistration regB = throwingBtr.registerAsyncAgentOwned(
                acpId3, "live-B-other", "work B", acpType3, null, "sess-other-B");
            AbortController acB = regB.abortController();

            release.countDown();
            assertThat(closedAfterTail.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(throwingBtr.getTaskById(acpId3).status()).isEqualTo(BackgroundTaskStatus.RUNNING);
            assertThat(throwingBtr.taskAbortController(acpId3)).isSameAs(acB);
            assertThat(fw.getTask(acpId3)).isPresent();
            throwingBtr.cancelOwnedAsyncAgent(acpId3, "sess-other-B", acB, true);
        }
    }

    private void writeExternalAgentMeta(String sessionId, String agentId, String agentType,
                                        String conversationId) throws Exception {
        String key = com.nexusai.application.agent.subagent.AgentContext.canonicalAgentId(agentId);
        Path metaPath = com.nexusai.application.agent.subagent.AgentTranscript.getMetadataPath(
            tempDir, sessionId, key != null ? key : agentId);
        Files.createDirectories(metaPath.getParent());
        ObjectNode meta = JSON.createObjectNode();
        meta.put("agentType", agentType);
        meta.put("description", "external agent");
        meta.put("conversationId", conversationId);
        Files.writeString(metaPath, meta.toString());
    }

    private static <T> org.springframework.beans.factory.ObjectProvider<T> provider(T value) {
        return new org.springframework.beans.factory.ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }
}
