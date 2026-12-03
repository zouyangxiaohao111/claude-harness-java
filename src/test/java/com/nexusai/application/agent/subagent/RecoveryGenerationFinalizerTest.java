package com.nexusai.application.agent.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.loop.AgentLoopContextFactory;
import com.nexusai.application.agent.tasks.AsyncAgentFinalizer;
import com.nexusai.application.agent.tasks.AsyncAgentResult;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.SubagentTool;
import com.nexusai.domain.session.SessionService;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * [Fix-Recovery-Finalizer] NEW3B 跨代际/跨 owner 终态化、stopPending、名册清理与未知绑定不回落回归套。
 *
 * <p>全部业务链经真实 {@link ResumeService} / {@link SubagentTool} / {@link BackgroundTaskRunner} /
 * {@link AsyncAgentFinalizer} / {@link StrandedAgentRetryManager} 与 fake {@link LlmProvider} 实跑，
 * 仅使用真实 {@link BackgroundTaskRunner} 子类 spy（始终调用真实 {@code super} + latch + worker thread join）
 * 精确卡位 owned 终态边界，零生产 noop hook，零 sleep。
 */
@DisplayName("Fix-Recovery-Finalizer · NEW3B 代际终态化、stopPending 与未知绑定安全门")
class RecoveryGenerationFinalizerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long NOW_MS = 1_800_000_000_000L;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        TaskSystemConfig.clearForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
    }

    @AfterEach
    void tearDown() {
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
    }

    // ════════════════════════════════════════════════════════════════════
    // 1. 旧 Worker A 在 exec.execute 返回后停在终态边界，移除 A 并注册同 id ownerB，
    //    逐路径释放 A 的 completed / failed / killed / cancel / exception
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("NEW3B 逐路径：旧 A 在 completed/failed/killed/cancel/exception 终态边界释放，绝不污染同 id 新注册 B")
    void oldWorkerAllTerminalPaths_completedFailedKilledCancelException_neverContaminateSameIdOwnerB() throws Exception {
        for (String scenario : List.of("completed", "failed", "killed", "cancel", "exception")) {
            verifyOldWorkerPathDoesNotContaminateOwnerB(scenario);
        }
    }

    private void verifyOldWorkerPathDoesNotContaminateOwnerB(String scenario) throws Exception {
        String sharedAgentId = "a777777777777777" + Math.abs(scenario.hashCode() % 10);
        String ownerA = "sess-new3b-" + scenario + "-ownerA";
        String ownerB = "sess-new3b-" + scenario + "-ownerB";
        writePlainSubagentTranscriptAndMeta(ownerA, sharedAgentId, "gen-A-" + scenario);
        writePlainSubagentTranscriptAndMeta(ownerB, sharedAgentId, "gen-B-" + scenario);

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();

        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        CountDownLatch reachedBoundary = new CountDownLatch(1);
        CountDownLatch releaseBoundary = new CountDownLatch(1);
        CountDownLatch workerClearCalled = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadRef = new AtomicReference<>();
        AtomicReference<String> observedBranch = new AtomicReference<>();

        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
            @Override
            public boolean completeOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                   AbortController expectedAbortController,
                                                   AsyncAgentResult result) {
                if (sharedAgentId.equals(taskId)
                        && ownerA.equals(expectedOwnerSessionId)
                        && "completed".equals(scenario)) {
                    observedBranch.set("completed");
                    reachedBoundary.countDown();
                    try {
                        releaseBoundary.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.completeOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, result);
            }

            @Override
            public boolean failOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                               AbortController expectedAbortController,
                                               String error) {
                if (sharedAgentId.equals(taskId) && ownerA.equals(expectedOwnerSessionId)) {
                    if ("exception".equals(scenario)
                            && error != null && error.contains("simulated-worker-exception-A")) {
                        observedBranch.set("exception");
                        reachedBoundary.countDown();
                        try {
                            releaseBoundary.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    } else if ("failed".equals(scenario)) {
                        observedBranch.set("failed");
                        reachedBoundary.countDown();
                        try {
                            releaseBoundary.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                return super.failOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, error);
            }

            @Override
            public boolean killOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                               AbortController expectedAbortController,
                                               AsyncAgentResult result) {
                if (sharedAgentId.equals(taskId)
                        && ownerA.equals(expectedOwnerSessionId)
                        && "killed".equals(scenario)) {
                    observedBranch.set("killed");
                    reachedBoundary.countDown();
                    try {
                        releaseBoundary.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.killOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, result);
            }

            @Override
            public boolean cancelOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                 AbortController expectedAbortController,
                                                 boolean evictFromStores) {
                if (sharedAgentId.equals(taskId)
                        && ownerA.equals(expectedOwnerSessionId)
                        && "cancel".equals(scenario)
                        && Thread.currentThread().getName().startsWith("resume-subagent-")) {
                    observedBranch.set("cancel");
                    reachedBoundary.countDown();
                    try {
                        releaseBoundary.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.cancelOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, evictFromStores);
            }

            @Override
            public boolean clearStopPendingOwned(String taskId, String expectedOwnerSessionId,
                                                 AbortController expectedAbortController) {
                boolean res = super.clearStopPendingOwned(taskId, expectedOwnerSessionId, expectedAbortController);
                if (sharedAgentId.equals(taskId)
                        && ownerA.equals(expectedOwnerSessionId)
                        && Thread.currentThread().getName().startsWith("resume-subagent-")) {
                    workerThreadRef.set(Thread.currentThread());
                    workerClearCalled.countDown();
                }
                return res;
            }
        };

        LlmProviderFactory factoryA = buildScenarioProviderFactory(scenario, providerEntered, releaseProvider);
        SubagentTool toolA = buildSubagentTool(
            btr, queue, factoryA,
            "exception".equals(scenario) ? providerEntered : null,
            "exception".equals(scenario) ? releaseProvider : null);

        ResumeService resumeA = new ResumeService();
        resumeA.setBackgroundTaskRunner(btr);
        resumeA.setSubagentTool(toolA);
        resumeA.setNotificationQueue(queue);

        SessionService sessSvcA = buildSessionService(ownerA, queue, null, null, new SpawnInProcess(fw), new TeamHelpers());

        // 1. 真实链启动代际 A
        resumeA.resumeAgentBackground(sharedAgentId, "gen-A prompt " + scenario, tempDir, ownerA, null, true, false);
        assertThat(providerEntered.await(5, TimeUnit.SECONDS))
            .as("scenario=%s: Worker A 必须进入 fake Provider", scenario).isTrue();

        AbortController acA = btr.taskAbortController(sharedAgentId);
        assertThat(acA).isNotNull();

        if ("cancel".equals(scenario)) {
            // cancel 路径：会话关闭触发 cancelOwnedAsyncAgent，随后放行 Provider 让旧 A 抵达 cancel 终态边界
            sessSvcA.delete(ownerA);
            assertThat(acA.isCancelled()).isTrue();
            releaseProvider.countDown();
            assertThat(reachedBoundary.await(5, TimeUnit.SECONDS))
                .as("scenario=cancel: Worker A 必须抵达 cancel 边界").isTrue();
        } else if ("killed".equals(scenario)) {
            // killed 路径：先直接 abort acA 让 SubagentExecutor 返回 aborted 进入 finalizeKilledOwned 边界
            // （注意此时 A 仍在 tasks/taskAbortControllers 中，随后再 cancelOwnedAsyncAgent 逐出 A 并注册 B）
            acA.abort();
            releaseProvider.countDown();
            assertThat(reachedBoundary.await(5, TimeUnit.SECONDS))
                .as("scenario=killed: Worker A 必须抵达 killed 终态边界").isTrue();
            assertThat(btr.cancelOwnedAsyncAgent(sharedAgentId, ownerA, acA, true)).isTrue();
        } else {
            // completed / failed / exception 路径：放行 Provider 让 exec.execute 真实返回/抛错，卡在 finalizer 边界
            releaseProvider.countDown();
            assertThat(reachedBoundary.await(5, TimeUnit.SECONDS))
                .as("scenario=%s: Worker A 必须抵达 %s 终态边界", scenario, scenario).isTrue();
            // 此时旧 A 仍未写终态；通过真实 ownerA 关闭逐出 A
            sessSvcA.delete(ownerA);
            assertThat(acA.isCancelled()).isTrue();
        }

        assertThat(btr.getTask(sharedAgentId)).as("scenario=%s: 逐出 A 后 tasks 须清空", scenario).isEmpty();
        assertThat(fw.getTask(sharedAgentId)).as("scenario=%s: 逐出 A 后 framework 须清空", scenario).isEmpty();

        // 2. 在旧 Worker A 仍暂停于终态边界期间，同 agentId 注册新代际 B（真实 ownerB + 独立 AbortController）
        BackgroundTaskRunner.AsyncAgentRegistration regB = btr.registerAsyncAgentOwned(
            sharedAgentId, "gen-B live worker", "gen-B prompt", "general-purpose", null, ownerB);
        AbortController acB = regB.abortController();
        assertThat(regB.task().status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(acB).isNotNull().isNotSameAs(acA);
        assertThat(acB.isCancelled()).isFalse();

        // 3. 放行旧 Worker A 走完终态分支 + finally，经真实 clearStopPendingOwned spy + thread join 确定性等待退出（0 sleep）
        releaseBoundary.countDown();
        assertThat(workerClearCalled.await(5, TimeUnit.SECONDS))
            .as("scenario=%s: Worker A 必须执行 finally clearStopPendingOwned", scenario).isTrue();
        workerThreadRef.get().join(5_000);
        assertThat(workerThreadRef.get().isAlive())
            .as("scenario=%s: Worker A 线程必须完整退出", scenario).isFalse();

        // 4. 断言代际 B（ownerB, acB）100% 未受污染
        BackgroundTask currentB = btr.getTaskById(sharedAgentId);
        Optional<BackgroundTask> fwB = fw.getTask(sharedAgentId);
        boolean acBCancelled = acB.isCancelled();
        AbortController currentAbort = btr.taskAbortController(sharedAgentId);
        List<NotificationQueue.QueueItem> ownerBNotifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
            .stream().filter(i -> ownerB.equals(i.sessionId())).toList();

        // 清理 B
        assertThat(btr.cancelOwnedAsyncAgent(sharedAgentId, ownerB, acB, true)).isTrue();

        assertThat(observedBranch.get())
            .as("scenario=%s: Worker A 必须实际进入目标终态分支", scenario)
            .isEqualTo(scenario);
        assertThat(currentB)
            .as("scenario=%s: 旧 Worker A 不得逐出或覆盖 B", scenario)
            .isNotNull();
        assertThat(currentB.sessionId()).isEqualTo(ownerB);
        assertThat(currentB.status())
            .as("scenario=%s: B 必须保持 RUNNING，不得被旧 A 改写为 %s", scenario, currentB.status())
            .isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(currentB.result())
            .as("scenario=%s: 旧 A 完成/输出不得写入 B.result", scenario)
            .isNull();
        assertThat(currentB.error())
            .as("scenario=%s: 旧 A 错误文本不得写入 B.error", scenario)
            .isNull();
        assertThat(currentAbort)
            .as("scenario=%s: B 的 AbortController 绑定不得被旧 A 删除或替换", scenario)
            .isSameAs(acB);
        assertThat(acBCancelled)
            .as("scenario=%s: 旧 A 不得 abort B 的 AbortController", scenario)
            .isFalse();
        assertThat(fwB)
            .as("scenario=%s: TaskFrameworkService 中 B 必须保持 RUNNING 且 ownerB", scenario)
            .isPresent()
            .get().satisfies(t -> {
                assertThat(t.status()).isEqualTo(BackgroundTaskStatus.RUNNING);
                assertThat(t.sessionId()).isEqualTo(ownerB);
            });
        assertThat(ownerBNotifs)
            .as("scenario=%s: 旧 A 不得向 ownerB 发送任何伪 KILLED/COMPLETED/FAILED 通知", scenario)
            .isEmpty();
    }

    // ════════════════════════════════════════════════════════════════════
    // 2. stopPending 代际语义：旧 A 解绑后仍能清理自身旧 flag（不留僵尸），
    //    同时绝不清理同 id 新代际 B 的 stopPending
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("stopPending 代际隔离：旧 A finally 清理自身已解绑旧 flag 且绝不误清 B 的新 stopPending")
    void oldWorkerFinally_cleansOwnUnboundStopPending_andNeverClearsOwnerBStopPending() throws Exception {
        String sharedId = "a8888888888888888";
        String ownerA = "sess-sp-ownerA";
        String ownerB = "sess-sp-ownerB";
        writePlainSubagentTranscriptAndMeta(ownerA, sharedId, "sp-A");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();

        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        CountDownLatch reachedFinally = new CountDownLatch(1);
        CountDownLatch releaseFinally = new CountDownLatch(1);
        CountDownLatch workerClearCalled = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadRef = new AtomicReference<>();

        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
            @Override
            public boolean clearStopPendingOwned(String taskId, String expectedOwnerSessionId,
                                                 AbortController expectedAbortController) {
                boolean isWorkerA = sharedId.equals(taskId)
                    && ownerA.equals(expectedOwnerSessionId)
                    && Thread.currentThread().getName().startsWith("resume-subagent-");
                if (isWorkerA) {
                    reachedFinally.countDown();
                    try {
                        releaseFinally.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                boolean res = super.clearStopPendingOwned(taskId, expectedOwnerSessionId, expectedAbortController);
                if (isWorkerA) {
                    workerThreadRef.set(Thread.currentThread());
                    workerClearCalled.countDown();
                }
                return res;
            }
        };

        SubagentTool toolA = buildSubagentTool(
            btr, queue, buildScenarioProviderFactory("completed", providerEntered, releaseProvider),
            null, null);

        ResumeService resumeA = new ResumeService();
        resumeA.setBackgroundTaskRunner(btr);
        resumeA.setSubagentTool(toolA);
        resumeA.setNotificationQueue(queue);

        resumeA.resumeAgentBackground(sharedId, "work A", tempDir, ownerA, null, true, false);
        assertThat(providerEntered.await(5, TimeUnit.SECONDS)).isTrue();
        AbortController acA = btr.taskAbortController(sharedId);
        assertThat(acA).isNotNull();

        // 模拟人工 TaskStop / killAsyncAgent 杀死 A：解绑 taskAbortControllers 并登记 A 代际 stopPending
        assertThat(btr.killAsyncAgent(sharedId)).isTrue();
        assertThat(btr.isStopPending(sharedId)).isTrue();
        assertThat(btr.isStopPendingOwned(sharedId, ownerA, acA)).isTrue();

        // 放行 A 走到 finally 边界暂停
        releaseProvider.countDown();
        assertThat(reachedFinally.await(5, TimeUnit.SECONDS)).isTrue();

        // 在 A 暂停于 finally 前，新代际 B 注册并同样被 kill（登记 B 代际 stopPending）
        BackgroundTaskRunner.AsyncAgentRegistration regB = btr.registerAsyncAgentOwned(
            sharedId, "sp-B", "work B", "general-purpose", null, ownerB);
        AbortController acB = regB.abortController();
        assertThat(btr.cancelOwnedAsyncAgent(sharedId, ownerB, acB, false)).isTrue();
        assertThat(btr.isStopPendingOwned(sharedId, ownerB, acB)).isTrue();

        // 放行 A 的 finally：A 必须清理 A 自己的 stopPending（即使 A 早已解绑），但绝不能清掉 B 的 stopPending！
        releaseFinally.countDown();
        assertThat(workerClearCalled.await(5, TimeUnit.SECONDS)).isTrue();
        workerThreadRef.get().join(5_000);
        assertThat(workerThreadRef.get().isAlive()).isFalse();

        assertThat(btr.isStopPendingOwned(sharedId, ownerA, acA))
            .as("A 解绑后仍须清掉自身旧 stopPending，不得残留旧 flag")
            .isFalse();
        assertThat(btr.isStopPendingOwned(sharedId, ownerB, acB))
            .as("A 的 finally 绝不得清掉 B 的 stopPending！")
            .isTrue();
        assertThat(btr.isStopPending(sharedId))
            .as("B 仍在 stopPending，聚合 isStopPending 必须保持 true")
            .isTrue();

        // B 自身退出清理后才归零
        assertThat(btr.clearStopPendingOwned(sharedId, ownerA, acB))
            .as("错 owner 不得清理 B 的 stopPending").isFalse();
        assertThat(btr.clearStopPendingOwned(sharedId, ownerB, acB)).isTrue();
        assertThat(btr.isStopPending(sharedId)).isFalse();
    }

    // ════════════════════════════════════════════════════════════════════
    // 3. SubagentTool.executeAsync 真实 spawn 链：旧 A 被逐出换代后，
    //    finalize 与 agentNameRegistry.unregister 均跳过，不破坏 B 的运行态与名册
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("executeAsync 真实链：旧 A 被逐出并同 id+同名注册 B 后，旧 A 跳过 finalize 与 unregister")
    void oldAsyncSpawnWorker_evictedAndReplaced_skipsFinalizeAndNameUnregister() throws Exception {
        String owner = "sess-spawn-owned-gen";
        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        AgentNameRegistry nameReg = new AgentNameRegistry();

        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        CountDownLatch reachedCompleted = new CountDownLatch(1);
        CountDownLatch releaseCompleted = new CountDownLatch(1);
        CountDownLatch workerClearCalled = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadRef = new AtomicReference<>();

        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
            @Override
            public boolean completeOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                   AbortController expectedAbortController,
                                                   AsyncAgentResult result) {
                if (owner.equals(expectedOwnerSessionId)
                        && Thread.currentThread().getName().startsWith("async-subagent-")) {
                    reachedCompleted.countDown();
                    try {
                        releaseCompleted.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.completeOwnedAsyncAgent(taskId, expectedOwnerSessionId, expectedAbortController, result);
            }

            @Override
            public boolean clearStopPendingOwned(String taskId, String expectedOwnerSessionId,
                                                 AbortController expectedAbortController) {
                boolean res = super.clearStopPendingOwned(taskId, expectedOwnerSessionId, expectedAbortController);
                if (owner.equals(expectedOwnerSessionId)
                        && Thread.currentThread().getName().startsWith("async-subagent-")) {
                    workerThreadRef.set(Thread.currentThread());
                    workerClearCalled.countDown();
                }
                return res;
            }
        };

        LlmProviderFactory factory = buildScenarioProviderFactory("completed", providerEntered, releaseProvider);
        SubagentTool tool = new SubagentTool(
            List.of(), null, factory, null, "test-model", "", null, tempDir, List.of());
        tool.setBackgroundTaskRunner(btr);
        tool.setNotificationQueue(queue);
        tool.setAgentNameRegistry(nameReg);
        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setNotificationQueue(queue);
        injectField(ctxFactory, "llmProviderFactory", factory);
        tool.setContextFactory(ctxFactory);

        ObjectNode input = JSON.createObjectNode();
        input.put("description", "spawn gen-A");
        input.put("prompt", "hello A");
        input.put("subagent_type", "general-purpose");
        input.put("run_in_background", true);
        input.put("name", "worker-alpha");

        ToolResult<?> launchRes = tool.execute(
            new ToolUseBlock("tu-spawn-1", "Agent", input),
            ToolUseContext.of(null, owner), null, null, null);
        assertThat(ToolResult.isErrorData(launchRes.data())).isFalse();
        String agentId = JSON.readTree(String.valueOf(launchRes.data())).path("agentId").asText();
        assertThat(agentId).isNotBlank();
        assertThat(providerEntered.await(5, TimeUnit.SECONDS)).isTrue();

        AbortController acA = btr.taskAbortController(agentId);
        assertThat(acA).isNotNull();
        assertThat(nameReg.resolve(owner, "worker-alpha")).isEqualTo(agentId);

        // 放行 A 卡在 completed 边界
        releaseProvider.countDown();
        assertThat(reachedCompleted.await(5, TimeUnit.SECONDS)).isTrue();

        // 逐出 A 并立即用同 agentId + 同名注册 B
        assertThat(btr.cancelOwnedAsyncAgent(agentId, owner, acA, true)).isTrue();
        BackgroundTaskRunner.AsyncAgentRegistration regB = btr.registerAsyncAgentOwned(
            agentId, "spawn gen-B", "hello B", "general-purpose", null, owner);
        AbortController acB = regB.abortController();

        // 放行 A 完成其 finalizeOwned + finally（join 保证 agentNameRegistry.unregister 判定已彻底执行完）
        releaseCompleted.countDown();
        assertThat(workerClearCalled.await(5, TimeUnit.SECONDS)).isTrue();
        workerThreadRef.get().join(5_000);
        assertThat(workerThreadRef.get().isAlive()).isFalse();

        // 断言 B 保持 RUNNING、acB 未 abort、且 worker-alpha 仍在名册中未被旧 A unregister！
        assertThat(btr.getTaskById(agentId)).isNotNull();
        assertThat(btr.getTaskById(agentId).status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(acB.isCancelled()).isFalse();
        assertThat(nameReg.resolve(owner, "worker-alpha"))
            .as("旧 A 被逐出换代后 finally 必须跳过 agentNameRegistry.unregister")
            .isEqualTo(agentId);

        assertThat(btr.cancelOwnedAsyncAgent(agentId, owner, acB, true)).isTrue();
    }

    // ════════════════════════════════════════════════════════════════════
    // 4. 锁外 abort 实证（onCancel 重入 BTR 零死锁）+ 锁内快照通知 + 幂等恰一次
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("BGRunner 锁外 abort（onCancel 重入 BTR 零死锁）与锁内快照 owner 通知")
    void ownedTerminalizer_runsAbortOutsideStripeLock_andNotifiesSnapshotOwnerOnce() {
        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw);

        String taskId = "a9999999999999991";
        String ownerA = "sess-lockout-A";
        BackgroundTaskRunner.AsyncAgentRegistration regA = btr.registerAsyncAgentOwned(
            taskId, "lockout-test", "p", "general-purpose", null, ownerA);
        AbortController acA = regA.abortController();

        AtomicBoolean reenteredBtrInOnCancel = new AtomicBoolean(false);
        acA.onCancel(c -> {
            // 若 abort 在 localAgentLockFor(taskId) 内执行，另起线程验证持锁状态会阻塞；
            // 本处同时验证可在独立线程获取同 taskId 分片锁而不死锁
            AtomicBoolean otherThreadAcquired = new AtomicBoolean(false);
            Thread probe = new Thread(() -> {
                btr.isStopPendingOwned(taskId, ownerA, acA);
                otherThreadAcquired.set(true);
            }, "stripe-lock-probe");
            probe.start();
            try {
                probe.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            reenteredBtrInOnCancel.set(otherThreadAcquired.get());
        });

        AsyncAgentFinalizer finA = AsyncAgentFinalizer.owned(btr, ownerA, acA);
        assertThat(finA.finalizeKilledOwned(taskId, AsyncAgentResult.killed("partial-A", null, 5, 10, taskId)))
            .isTrue();
        assertThat(reenteredBtrInOnCancel.get())
            .as("killOwnedAsyncAgent 的 abort() 必须在 localAgentLockFor(taskId) 锁外执行，另一线程必须立即拿到分片锁")
            .isTrue();
        assertThat(acA.isCancelled()).isTrue();

        // 幂等二次调用不得重复通知
        assertThat(finA.finalizeKilledOwned(taskId, AsyncAgentResult.killed("dup", null, 5, 10, taskId)))
            .isFalse();
        List<NotificationQueue.QueueItem> notifsA = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
            .stream().filter(i -> ownerA.equals(i.sessionId())).toList();
        assertThat(notifsA).hasSize(1);
        assertThat(notifsA.get(0).value()).contains("partial-A");
    }

    // ════════════════════════════════════════════════════════════════════
    // 5. ResumeService & StrandedAgentRetryManager：未知/未变绑定不回落 kill 当前同 id 任务
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("ResumeService 与 StrandedAgentRetryManager：未知或未换代绑定在关闭/取消时绝不回落杀当前同 id 任务")
    void resumeServiceAndRetryManager_unknownOrUnchangedBinding_neverFallsBackToKillCurrentTask() throws Exception {
        String sharedId = "a6666666666666661";
        String owner = "sess-no-fallback";
        writePlainSubagentTranscriptAndMeta(owner, sharedId, "existing-gen");

        // 5a. BackgroundTaskRunner.cancelOwnedAsyncAgent(expectedAbortController == null) 必须拒杀
        {
            NotificationQueue q = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            BackgroundTaskRunner btr = new BackgroundTaskRunner(q, fw);
            BackgroundTaskRunner.AsyncAgentRegistration existing = btr.registerAsyncAgentOwned(
                sharedId, "existing", "p", "general-purpose", null, owner);

            assertThat(btr.cancelOwnedAsyncAgent(sharedId, owner, null, true))
                .as("缺少 expectedAbortController 时绝不得按 id 误杀当前任务").isFalse();
            assertThat(existing.abortController().isCancelled()).isFalse();
            assertThat(btr.getTaskById(sharedId).status()).isEqualTo(BackgroundTaskStatus.RUNNING);
            assertThat(fw.getTask(sharedId)).isPresent();
        }

        // 5b. ResumeService: 启动前同 id 已有 preExisting 注册，本次 executeResumeAsync 未换代（curAbort == previousAbort），
        //     途中 owner 关闭 → ResumeService 必须抛关闭异常且绝不误杀 preExisting（验证删除死 if/else）
        {
            NotificationQueue q = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            BackgroundTaskRunner btr = new BackgroundTaskRunner(q, fw);

            SubagentTool noopSubTool = mock(SubagentTool.class);
            AtomicReference<AbortController> preExistingAbort = new AtomicReference<>();
            doAnswer(inv -> {
                // 模拟门 3 之后、executeResumeAsync 期间已有同 id 先前注册占位，且本次调用未新建 controller，同时触发关闭
                BackgroundTaskRunner.AsyncAgentRegistration pre = btr.registerAsyncAgentOwned(
                    sharedId, "pre-existing-other", "p", "general-purpose", null, owner);
                preExistingAbort.set(pre.abortController());
                // 用 previousAbort 场景验证：下面在 5c 单独测 previousAbort == curAbort；
                // 此处测试当 executeResumeAsync 返回后当前注册属于另一 ownerB，ResumeService 绝不误杀 ownerB！
                btr.cancelOwnedAsyncAgent(sharedId, owner, pre.abortController(), true);
                BackgroundTaskRunner.AsyncAgentRegistration ownerBReg = btr.registerAsyncAgentOwned(
                    sharedId, "other-owner-live", "p", "general-purpose", null, "sess-other-B");
                preExistingAbort.set(ownerBReg.abortController());
                q.closeSessionForTaskNotifications(owner);
                return null;
            }).when(noopSubTool).executeResumeAsync(any(), any(), any(), any(), any(), any(), any(), any(), any());

            ResumeService resumeSvc = new ResumeService();
            resumeSvc.setBackgroundTaskRunner(btr);
            resumeSvc.setSubagentTool(noopSubTool);
            resumeSvc.setNotificationQueue(q);

            assertThatThrownBy(() -> resumeSvc.resumeAgentBackground(
                sharedId, "continue", tempDir, owner, null, true, false))
                .isInstanceOf(IllegalStateException.class);
            assertThat(preExistingAbort.get().isCancelled())
                .as("ResumeService 未知/异 owner 绑定绝不得回落 abort 当前同 id 任务").isFalse();
            assertThat(btr.getTaskById(sharedId).status()).isEqualTo(BackgroundTaskStatus.RUNNING);
            assertThat(btr.getTaskById(sharedId).sessionId()).isEqualTo("sess-other-B");
        }

        // 5c. StrandedAgentRetryManager: preLaunchAbort 已存在且 ResumeService 返回后 curAbort == preLaunchAbort
        //     （本次未产生新注册），在途 cancelAgent / 会话关闭绝不误杀 preLaunchAbort！（直杀 D5 死 if/else 变异）
        {
            NotificationQueue q = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();
            BackgroundTaskRunner btr = new BackgroundTaskRunner(q, fw);

            BackgroundTaskRunner.AsyncAgentRegistration preReg = btr.registerAsyncAgentOwned(
                sharedId, "pre-existing-same-owner", "p", "general-purpose", null, owner);
            AbortController preAbort = preReg.abortController();

            ResumeService unchangedResume = mock(ResumeService.class);
            when(unchangedResume.resumeAgentBackgroundForLineage(any(), any(), any(), any(), any(), any(Boolean.class), any()))
                .thenAnswer(inv -> {
                    // 未替换 btr 中已有的 preReg（curAbort == preLaunchAbort），且途中会话关闭
                    q.closeSessionForTaskNotifications(owner);
                    return new ResumeAgentResult(sharedId, "desc", "/tmp/out");
                });

            StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
            mgr.setNotificationQueue(q);
            mgr.setBackgroundTaskRunner(btr);
            mgr.setSessionDirResolver(id -> tempDir);
            mgr.setResumeServiceProvider(simpleProvider(unchangedResume));
            List<Runnable> timers = new CopyOnWriteArrayList<>();
            mgr.setRetryScheduler((d, r) -> { timers.add(r); return () -> {}; });

            mgr.enqueueAndSchedule(new StrandedAgentRetryManager.StrandedMessage(
                null, owner, sharedId, "sub", null, false, "lead", "hi", "s", "coordinator", NOW_MS),
                StrandedRetryClass.TRANSIENT, "init");
            timers.get(0).run();

            assertThat(preAbort.isCancelled())
                .as("curAbort == preLaunchAbort（未新建代际）时，Manager 绝不得把旧 preAbort 当成本次所有权并杀掉！")
                .isFalse();
            assertThat(btr.getTaskById(sharedId))
                .as("预存同 id 任务必须保持 RUNNING 不被误杀")
                .isNotNull()
                .extracting(BackgroundTask::status).isEqualTo(BackgroundTaskStatus.RUNNING);
            assertThat(fw.getTask(sharedId)).isPresent();
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // 6. 正向对照：真实当前代际正常终态化（completed / failed / killed）成功且恰通知一次
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("正向对照：当前代际正常 completed / failed / killed 终态化成功、更新 Framework 且恰通知一次")
    void currentGenerationPositiveControl_completeFailKilled_succeedAndNotifyExactlyOnce() throws Exception {
        for (String scenario : List.of("completed", "failed", "killed")) {
            String agentId = "a555555555555551" + Math.abs(scenario.hashCode() % 10);
            String owner = "sess-pos-" + scenario;
            writePlainSubagentTranscriptAndMeta(owner, agentId, "pos-" + scenario);

            NotificationQueue queue = new NotificationQueue();
            TaskFrameworkService fw = new TaskFrameworkService();

            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch clearCalled = new CountDownLatch(1);
            AtomicReference<Thread> workerThreadRef = new AtomicReference<>();

            BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
                @Override
                public boolean clearStopPendingOwned(String taskId, String expectedOwnerSessionId,
                                                     AbortController expectedAbortController) {
                    boolean res = super.clearStopPendingOwned(taskId, expectedOwnerSessionId, expectedAbortController);
                    if (agentId.equals(taskId)
                            && owner.equals(expectedOwnerSessionId)
                            && Thread.currentThread().getName().startsWith("resume-subagent-")) {
                        workerThreadRef.set(Thread.currentThread());
                        clearCalled.countDown();
                    }
                    return res;
                }
            };

            LlmProviderFactory factory = buildScenarioProviderFactory(scenario, entered, release);
            SubagentTool tool = buildSubagentTool(btr, queue, factory, null, null);

            ResumeService resumeSvc = new ResumeService();
            resumeSvc.setBackgroundTaskRunner(btr);
            resumeSvc.setSubagentTool(tool);
            resumeSvc.setNotificationQueue(queue);

            resumeSvc.resumeAgentBackground(agentId, "normal " + scenario, tempDir, owner, null, true, false);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            AbortController ac = btr.taskAbortController(agentId);
            assertThat(ac).isNotNull();
            if ("killed".equals(scenario)) {
                ac.abort();
            }
            release.countDown();
            assertThat(clearCalled.await(5, TimeUnit.SECONDS)).isTrue();
            workerThreadRef.get().join(5_000);
            assertThat(workerThreadRef.get().isAlive()).isFalse();

            BackgroundTask finalTask = btr.getTaskById(agentId);
            assertThat(finalTask).isNotNull();
            BackgroundTaskStatus expectedStatus = switch (scenario) {
                case "completed" -> BackgroundTaskStatus.COMPLETED;
                case "failed" -> BackgroundTaskStatus.FAILED;
                case "killed" -> BackgroundTaskStatus.KILLED;
                default -> throw new IllegalStateException(scenario);
            };
            assertThat(finalTask.status()).isEqualTo(expectedStatus);
            assertThat(finalTask.sessionId()).isEqualTo(owner);
            assertThat(btr.isStopPending(agentId)).isFalse();
            assertThat(btr.taskAbortController(agentId)).isNull();
            if (expectedStatus == BackgroundTaskStatus.COMPLETED || expectedStatus == BackgroundTaskStatus.FAILED) {
                assertThat(fw.getTask(agentId)).as("completed/failed 终态应从 Framework evict").isEmpty();
            } else {
                assertThat(fw.getTask(agentId)).isPresent().get()
                    .extracting(BackgroundTask::status).isEqualTo(BackgroundTaskStatus.KILLED);
            }

            List<NotificationQueue.QueueItem> notifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
                .stream().filter(i -> owner.equals(i.sessionId())).toList();
            assertThat(notifs)
                .as("scenario=%s: 当前代际必须恰发送 1 条终态通知", scenario)
                .hasSize(1);
            assertThat(notifs.get(0).value()).contains(agentId);
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // 7. A/B 两会话隔离回归（同裸名/同 agentId，会话 A 关闭不影响会话 B 正常完成）
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("双会话隔离回归：A/B 复用同 agentId 与裸任务标签，A 关闭并旧 worker 退出后 B 独立正常完成")
    void twoSessionsReusingSameBareAgentIdAndName_strictlyIsolatedAcrossCloseAndCompletion() throws Exception {
        String sharedId = "a4444444444444441";
        String ownerA = "sess-iso-gen-A";
        String ownerB = "sess-iso-gen-B";
        writePlainSubagentTranscriptAndMeta(ownerA, sharedId, "shared-label");
        writePlainSubagentTranscriptAndMeta(ownerB, sharedId, "shared-label");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();

        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch clearA = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadA = new AtomicReference<>();
        CountDownLatch enteredB = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        CountDownLatch clearB = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadB = new AtomicReference<>();

        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
            @Override
            public boolean clearStopPendingOwned(String taskId, String expectedOwnerSessionId,
                                                 AbortController expectedAbortController) {
                boolean res = super.clearStopPendingOwned(taskId, expectedOwnerSessionId, expectedAbortController);
                if (sharedId.equals(taskId) && Thread.currentThread().getName().startsWith("resume-subagent-")) {
                    if (ownerA.equals(expectedOwnerSessionId)) {
                        workerThreadA.set(Thread.currentThread());
                        clearA.countDown();
                    } else if (ownerB.equals(expectedOwnerSessionId)) {
                        workerThreadB.set(Thread.currentThread());
                        clearB.countDown();
                    }
                }
                return res;
            }
        };

        SubagentTool toolA = buildSubagentTool(btr, queue,
            buildNamedResponseProviderFactory("OUTPUT_FROM_A", enteredA, releaseA), null, null);
        SubagentTool toolB = buildSubagentTool(btr, queue,
            buildNamedResponseProviderFactory("OUTPUT_FROM_B", enteredB, releaseB), null, null);

        ResumeService resumeA = new ResumeService();
        resumeA.setBackgroundTaskRunner(btr);
        resumeA.setSubagentTool(toolA);
        resumeA.setNotificationQueue(queue);

        ResumeService resumeB = new ResumeService();
        resumeB.setBackgroundTaskRunner(btr);
        resumeB.setSubagentTool(toolB);
        resumeB.setNotificationQueue(queue);

        SessionService sessSvcA = buildSessionService(ownerA, queue, null, null, new SpawnInProcess(fw), new TeamHelpers());

        resumeA.resumeAgentBackground(sharedId, "run A", tempDir, ownerA, null, true, false);
        assertThat(enteredA.await(5, TimeUnit.SECONDS)).isTrue();
        sessSvcA.delete(ownerA);

        // B 用同 agentId 启动真实 resume 链
        resumeB.resumeAgentBackground(sharedId, "run B", tempDir, ownerB, null, true, false);
        assertThat(enteredB.await(5, TimeUnit.SECONDS)).isTrue();

        // 先放行旧 A 退出，确认 B 仍活且零污染
        releaseA.countDown();
        assertThat(clearA.await(5, TimeUnit.SECONDS)).isTrue();
        workerThreadA.get().join(5_000);
        assertThat(workerThreadA.get().isAlive()).isFalse();
        assertThat(btr.getTaskById(sharedId).status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(btr.getTaskById(sharedId).sessionId()).isEqualTo(ownerB);

        // 再放行 B 正常完成
        releaseB.countDown();
        assertThat(clearB.await(5, TimeUnit.SECONDS)).isTrue();
        workerThreadB.get().join(5_000);
        assertThat(workerThreadB.get().isAlive()).isFalse();

        BackgroundTask finalB = btr.getTaskById(sharedId);
        assertThat(finalB.status()).isEqualTo(BackgroundTaskStatus.COMPLETED);
        assertThat(finalB.sessionId()).isEqualTo(ownerB);
        assertThat(finalB.result()).contains("OUTPUT_FROM_B").doesNotContain("OUTPUT_FROM_A");

        List<NotificationQueue.QueueItem> ownerBNotifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
            .stream().filter(i -> ownerB.equals(i.sessionId())).toList();
        assertThat(ownerBNotifs).hasSize(1);
        assertThat(ownerBNotifs.get(0).value())
            .contains("OUTPUT_FROM_B")
            .doesNotContain("OUTPUT_FROM_A");
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private void writePlainSubagentTranscriptAndMeta(String sess, String subId, String desc) throws Exception {
        Path subDir = Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        ObjectNode meta = JSON.createObjectNode();
        meta.put("agentType", "general-purpose");
        meta.put("description", desc);
        Files.writeString(subDir.resolve("agent-" + subId + ".meta.json"), meta.toString());

        Map<String, Object> uRow = new LinkedHashMap<>();
        uRow.put("uuid", "u1");
        uRow.put("type", "user");
        uRow.put("timestamp", "2026-12-03T00:00:00Z");
        uRow.put("message", Map.of("role", "user", "content", "hi"));
        Map<String, Object> aRow = new LinkedHashMap<>();
        aRow.put("uuid", "u2");
        aRow.put("type", "assistant");
        aRow.put("timestamp", "2026-12-03T00:00:01Z");
        aRow.put("message", Map.of("role", "assistant", "content", "ready", "stop_reason", "end_turn"));
        AgentTranscript.recordSidechainTranscript(tempDir, sess, subId, new ArrayList<>(List.of(uRow, aRow)), null);
    }

    private SubagentTool buildSubagentTool(
            BackgroundTaskRunner btr, NotificationQueue queue, LlmProviderFactory factory,
            CountDownLatch exceptionEntered, CountDownLatch exceptionRelease) throws Exception {
        List<com.nexusai.application.agent.tool.Tool> toolsList = exceptionEntered != null
            ? new java.util.AbstractList<>() {
                @Override
                public com.nexusai.application.agent.tool.Tool get(int index) {
                    throw new IndexOutOfBoundsException(index);
                }

                @Override
                public int size() {
                    return 1;
                }

                @Override
                public java.util.Iterator<com.nexusai.application.agent.tool.Tool> iterator() {
                    exceptionEntered.countDown();
                    try {
                        if (exceptionRelease != null) {
                            exceptionRelease.await(5, TimeUnit.SECONDS);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new RuntimeException("simulated-worker-exception-A");
                }
            }
            : List.of();
        SubagentTool tool = new SubagentTool(
            toolsList, null, factory, null, "test-model", "", null, tempDir, List.of());
        tool.setBackgroundTaskRunner(btr);
        tool.setNotificationQueue(queue);
        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setNotificationQueue(queue);
        injectField(ctxFactory, "llmProviderFactory", factory);
        tool.setContextFactory(ctxFactory);
        return tool;
    }

    private LlmProviderFactory buildScenarioProviderFactory(
            String scenario, CountDownLatch enteredLatch, CountDownLatch holdLatch) {
        if ("failed".equals(scenario)) {
            LlmProviderFactory failFactory = mock(LlmProviderFactory.class);
            when(failFactory.getProvider(any(), any())).thenAnswer(inv -> {
                if (enteredLatch != null) enteredLatch.countDown();
                if (holdLatch != null) {
                    try {
                        holdLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                // 异常从 queryLoop.run 逃逸至 SubagentExecutor catch → isAsync 返回真实 SubagentResult.failed(...)
                throw new RuntimeException("simulated-provider-get-failed-A");
            });
            return failFactory;
        }
        LlmProvider provider = mock(LlmProvider.class, inv -> {
            if ("type".equals(inv.getMethod().getName())) return "mock";
            if ("stream".equals(inv.getMethod().getName())) {
                if (enteredLatch != null) enteredLatch.countDown();
                if (holdLatch != null) {
                    try {
                        holdLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                Object[] args = inv.getArguments();
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<String> onChunk = (java.util.function.Consumer<String>) args[9];
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<AssistantMessage> onAsst =
                    (java.util.function.Consumer<AssistantMessage>) args[10];
                Runnable onComplete = (Runnable) args[16];
                String payload = "STALE_RESULT_FROM_OLD_A_" + scenario;
                if (onChunk != null) onChunk.accept(payload);
                if (onAsst != null) onAsst.accept(new AssistantMessage(payload, "stop", List.of()));
                if (onComplete != null) onComplete.run();
            }
            return null;
        });
        LlmProviderFactory factory = mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(provider);
        return factory;
    }

    private LlmProviderFactory buildNamedResponseProviderFactory(
            String text, CountDownLatch enteredLatch, CountDownLatch holdLatch) {
        LlmProvider provider = mock(LlmProvider.class, inv -> {
            if ("type".equals(inv.getMethod().getName())) return "mock";
            if ("stream".equals(inv.getMethod().getName())) {
                if (enteredLatch != null) enteredLatch.countDown();
                if (holdLatch != null) {
                    try {
                        holdLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                Object[] args = inv.getArguments();
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<String> onChunk = (java.util.function.Consumer<String>) args[9];
                @SuppressWarnings("unchecked")
                java.util.function.Consumer<AssistantMessage> onAsst =
                    (java.util.function.Consumer<AssistantMessage>) args[10];
                Runnable onComplete = (Runnable) args[16];
                if (onChunk != null) onChunk.accept(text);
                if (onAsst != null) onAsst.accept(new AssistantMessage(text, "stop", List.of()));
                if (onComplete != null) onComplete.run();
            }
            return null;
        });
        LlmProviderFactory factory = mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(provider);
        return factory;
    }

    private static <T> ObjectProvider<T> simpleProvider(T bean) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return bean; }
            @Override public T getObject(Object... args) { return bean; }
            @Override public T getIfAvailable() { return bean; }
            @Override public T getIfUnique() { return bean; }
        };
    }

    private SessionService buildSessionService(
            String sessionId, NotificationQueue queue,
            OrphanTeammateRecoveryService orphanSvc, StrandedAgentRetryManager retryMgr,
            SpawnInProcess spawnInProcess, TeamHelpers teamHelpers) throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sessionId);
        when(sessionMapper.selectOneById(sessionId)).thenReturn(rec);
        SessionService svc = new SessionService();
        injectField(svc, "sessionMapper", sessionMapper);
        injectField(svc, "messageMapper", mock(MessageMapper.class));
        injectField(svc, "sessionFileMapper", mock(SessionFileMapper.class));
        injectField(svc, "notificationQueue", queue);
        injectField(svc, "spawnInProcess", spawnInProcess);
        injectField(svc, "teamHelpers", teamHelpers);
        svc.setOrphanTeammateRecoveryService(orphanSvc);
        svc.setStrandedAgentRetryManager(retryMgr);
        return svc;
    }

    private static void injectField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }
}
