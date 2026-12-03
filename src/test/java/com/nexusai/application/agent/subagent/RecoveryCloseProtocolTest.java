package com.nexusai.application.agent.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.loop.AgentLoopContextFactory;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.tool.AbortController;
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

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
 * [Fix-Recovery-Close] 关闭协议与并发线性化回归套：
 * <ul>
 *   <li>BLOCKER-1（NEW-1 回流）：{@code NotificationQueue.closeSessionForTaskNotifications} 锁外回调 +
 *       {@code SpawnInProcess.startupLock} 零反向锁，经 {@link ThreadMXBean#findDeadlockedThreads()} 实证 0 死锁；</li>
 *   <li>BLOCKER-2（NEW-3 回流 + 真实 ResumeService/SubagentTool/BackgroundTaskRunner 链）：
 *       普通 subagent 在途关闭/取消 0 RUNNING / 0 Framework / 0 Provider、真实 AbortController 传播、
 *       同 id 跨代际所有权保护与多 owner 严格隔离。</li>
 * </ul>
 */
@DisplayName("Fix-Recovery-Close · 关闭协议线性化、无死锁与普通 Subagent 在途取消")
class RecoveryCloseProtocolTest {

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
    // BLOCKER-1 (NEW-1 回流): ThreadMXBean 实证 SpawnInProcess.startupLock 与
    // NotificationQueue.closeSessionForTaskNotifications 无 AB-BA 死锁
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("NEW-1 回流：SpawnInProcess.startupLock 与 NQ.closeSession 无 AB-BA 死锁，且 ownerB 不受 ownerA 关闭影响")
    void new1_noDeadlockBetweenSpawnStartupLockAndNotificationQueueClose_andOwnerBIsolated() throws Exception {
        String sessA = "sess-close-new1-a";
        String sessB = "sess-close-new1-b";
        String teamA = "t-close-new1-a";
        String teamB = "t-close-new1-b";
        Files.createDirectories(tempDir.resolve(sessA).resolve("subagents"));
        Files.createDirectories(tempDir.resolve(sessB).resolve("subagents"));
        writeTeamConfig(teamA, sessA);
        writeTeamConfig(teamB, sessB);

        AtomicBoolean nqCalledInsideStartupLock = new AtomicBoolean(false);
        CountDownLatch spawnEnteredRegister = new CountDownLatch(1);
        CountDownLatch releaseSpawnRegister = new CountDownLatch(1);

        NotificationQueue queue = new NotificationQueue() {
            @Override
            public boolean isSessionClosedForTaskNotifications(String ownerSessionId) {
                for (StackTraceElement ste : Thread.currentThread().getStackTrace()) {
                    if (ste.getClassName().endsWith("SpawnInProcess")
                            && "spawnOrResume".equals(ste.getMethodName())
                            && ste.getLineNumber() >= 1110 && ste.getLineNumber() <= 1175) {
                        nqCalledInsideStartupLock.set(true);
                    }
                }
                return super.isSessionClosedForTaskNotifications(ownerSessionId);
            }
        };

        // 钩住 AgentNameRegistry.registerIfAbsent（处于 SpawnInProcess synchronized(startupLock) 内部），
        // 强制制造 "线程1持 startupLock，线程2并发调用 SessionService.delete -> NQ.closeSession" 的经典 AB-BA 窗口
        AgentNameRegistry nameReg = new AgentNameRegistry() {
            @Override
            public RegistrationOutcome registerIfAbsent(String ownerSessionId, String name, String agentId) {
                if (sessA.equals(ownerSessionId)) {
                    spawnEnteredRegister.countDown();
                    try {
                        releaseSpawnRegister.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.registerIfAbsent(ownerSessionId, name, agentId);
            }
        };
        TeamHelpers helpers = new TeamHelpers();
        TaskFrameworkService fw = new TaskFrameworkService();

        SpawnInProcess spawn = new SpawnInProcess(fw);
        spawn.setTeamHelpers(helpers);
        spawn.setAgentNameRegistry(nameReg);
        spawn.setNotificationQueue(queue);
        spawn.setSessionDirResolver(id -> tempDir);

        SessionService sessionSvcA = buildSessionService(sessA, queue, null, null, spawn, helpers);

        AtomicReference<SpawnInProcess.InProcessSpawnOutput> spawnOutA = new AtomicReference<>();
        AtomicReference<Throwable> spawnErr = new AtomicReference<>();
        AtomicReference<Throwable> deleteErr = new AtomicReference<>();

        Thread tSpawnA = new Thread(() -> {
            try {
                spawnOutA.set(spawn.spawnInProcessTeammate(
                    new SpawnInProcess.InProcessSpawnConfig("alice", teamA, "work-a", null, false, null),
                    new SpawnInProcess.SpawnContext(sessA, "tu-a")));
            } catch (Throwable t) {
                spawnErr.set(t);
            }
        }, "close-proto-spawn-a");
        tSpawnA.setDaemon(true);
        tSpawnA.start();

        assertThat(spawnEnteredRegister.await(3, TimeUnit.SECONDS))
            .as("tSpawnA 必须进入 startupLock 内部").isTrue();

        // 线程 2 调用 SessionService.delete(sessA) -> NQ.closeSessionForTaskNotifications 释放 NQ 锁后进 onSessionClose
        Thread tDeleteA = new Thread(() -> {
            try {
                sessionSvcA.delete(sessA);
            } catch (Throwable t) {
                deleteErr.set(t);
            }
        }, "close-proto-delete-a");
        tDeleteA.setDaemon(true);
        tDeleteA.start();

        // 等待 tDeleteA 等在 startupLock 上，此时验证 ownerB 仍可无阻塞操作 NQ 与 spawn！
        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline && tDeleteA.getState() != Thread.State.BLOCKED) {
            Thread.sleep(5);
        }

        // ownerB 此时执行 spawn，绝不被 ownerA 的 delete/startupLock 阻塞或污染
        AtomicReference<SpawnInProcess.InProcessSpawnOutput> spawnOutB = new AtomicReference<>();
        Thread tSpawnB = new Thread(() -> spawnOutB.set(spawn.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("bob", teamB, "work-b", null, false, null),
            new SpawnInProcess.SpawnContext(sessB, "tu-b"))), "close-proto-spawn-b");
        tSpawnB.setDaemon(true);
        tSpawnB.start();
        tSpawnB.join(2500);
        assertThat(tSpawnB.isAlive())
            .as("ownerB spawn 在 ownerA 回调等待 startupLock 期间绝不得被 NQ monitor 阻塞").isFalse();
        assertThat(spawnOutB.get()).isNotNull();
        assertThat(spawnOutB.get().success()).as("ownerB spawn 必须成功不受 ownerA 关闭影响").isTrue();

        // 放行 tSpawnA 退出 startupLock，校验 JVM ThreadMXBean 零死锁
        releaseSpawnRegister.countDown();
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        long[] deadlocked = null;
        long d2 = System.currentTimeMillis() + 2500L;
        while (System.currentTimeMillis() < d2) {
            deadlocked = mx.findDeadlockedThreads();
            if (deadlocked != null && deadlocked.length > 0) break;
            if (!tSpawnA.isAlive() && !tDeleteA.isAlive()) break;
            Thread.sleep(20);
        }
        if (deadlocked != null && deadlocked.length > 0) {
            StringBuilder diag = new StringBuilder("DETECTED JVM DEADLOCK:\n");
            for (ThreadInfo ti : mx.getThreadInfo(deadlocked, true, true)) {
                diag.append(ti.toString()).append("\n");
            }
            throw new AssertionError(diag.toString());
        }
        tSpawnA.join(2000);
        tDeleteA.join(2000);

        assertThat(tSpawnA.isAlive()).isFalse();
        assertThat(tDeleteA.isAlive()).isFalse();
        assertThat(spawnErr.get()).isNull();
        assertThat(deleteErr.get()).isNull();
        assertThat(nqCalledInsideStartupLock.get())
            .as("SpawnInProcess.startupLock 内部严禁反向调用 NotificationQueue").isFalse();
        assertThat(spawnOutA.get()).isNotNull();
        assertThat(spawnOutA.get().success()).isFalse();
        assertThat(spawn.registry().findByAgentId("alice@" + teamA))
            .as("ownerA teammate 必须已被终止并逐出").isEmpty();
        assertThat(spawn.registry().findByAgentId("bob@" + teamB))
            .as("ownerB teammate 必须继续存活不受 ownerA 清理影响").isPresent();

        spawn.registry().cleanupSession(sessB);
    }

    // ════════════════════════════════════════════════════════════════════
    // BLOCKER-2 (NEW-3 回流): 普通 Subagent 在 Manager 最后 guard 之后被阻塞
    // 时关闭 owner → 0 RUNNING / 0 Framework / 0 Provider
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("NEW-3 回流：普通 subagent 在 Manager 最后 guard 之后遇会话关闭 → 0 RUNNING / 0 Framework / 0 Provider")
    void new3_plainSubagentInFlightCancelAfterManagerGuard_zeroLeakAndZeroProvider() throws Exception {
        String sess = "sess-close-new3-subagent";
        String subId = "a1234567890abcdef";
        writePlainSubagentTranscriptAndMeta(sess, subId, "plain worker");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw);
        AgentNameRegistry nameReg = new AgentNameRegistry();
        AtomicInteger subagentProviderCalls = new AtomicInteger(0);
        CountDownLatch subagentStarted = new CountDownLatch(1);

        SubagentTool mockSubTool = mock(SubagentTool.class);
        doAnswer(inv -> {
            String agentIdArg = inv.getArgument(0);
            String promptArg = inv.getArgument(1);
            AgentDefinition selArg = inv.getArgument(2);
            String descArg = inv.getArgument(3);
            String createSessionIdArg = inv.getArgument(8);
            btr.registerAsyncAgent(agentIdArg, descArg, promptArg, selArg.agentType(), null, createSessionIdArg);
            Thread worker = new Thread(() -> {
                subagentProviderCalls.incrementAndGet();
                subagentStarted.countDown();
            }, "new3-backport-worker");
            worker.setDaemon(true);
            worker.start();
            return null;
        }).when(mockSubTool).executeResumeAsync(any(), any(), any(), any(), any(), any(), any(), any(), any());

        ResumeService resumeSvc = new ResumeService();
        resumeSvc.setBackgroundTaskRunner(btr);
        resumeSvc.setSubagentTool(mockSubTool);

        CountDownLatch enteredAfterLastCheck = new CountDownLatch(1);
        CountDownLatch allowResumeToProceed = new CountDownLatch(1);

        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setNotificationQueue(queue);
        mgr.setBackgroundTaskRunner(btr);
        mgr.setAgentNameRegistry(nameReg);
        mgr.setResumeServiceProvider(blockingProvider(resumeSvc, enteredAfterLastCheck, allowResumeToProceed));
        mgr.setSessionDirResolver(id -> tempDir);

        List<Runnable> scheduled = new CopyOnWriteArrayList<>();
        mgr.setRetryScheduler((d, r) -> {
            scheduled.add(r);
            return () -> {};
        });
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new CopyOnWriteArrayList<>();
        mgr.addTerminalEventListener(events::add);

        SessionService sessionSvc = buildSessionService(sess, queue, null, mgr, new SpawnInProcess(fw), new TeamHelpers());

        assertThat(mgr.enqueueAndSchedule(
            new StrandedAgentRetryManager.StrandedMessage(
                null, sess, subId, "sub-1", null, false,
                "coordinator", "do plain work", "s", "coordinator", NOW_MS),
            StrandedRetryClass.TRANSIENT, "initial-transient")).isTrue();
        assertThat(scheduled).hasSize(1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> f = pool.submit(scheduled.get(0));
            assertThat(enteredAfterLastCheck.await(3, TimeUnit.SECONDS)).isTrue();

            sessionSvc.delete(sess);
            allowResumeToProceed.countDown();
            f.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        subagentStarted.await(200, TimeUnit.MILLISECONDS);
        assertThat(btr.getTask(subId)).as("close-wins 必须 0 BackgroundTaskRunner 残留").isEmpty();
        assertThat(fw.getTask(subId)).as("close-wins 必须 0 TaskFrameworkService 残留").isEmpty();
        assertThat(subagentProviderCalls.get()).as("close-wins 必须 0 Provider 调用").isZero();
        assertThat(events).anyMatch(e -> e.reason() == StrandedAgentRetryManager.RetryTerminationReason.CANCELLED_IN_FLIGHT
            || e.reason() == StrandedAgentRetryManager.RetryTerminationReason.SESSION_CLOSED);
    }

    // ════════════════════════════════════════════════════════════════════
    // BLOCKER-2 (真实 ResumeService + 真实 SubagentTool): 取消先赢（注册前关闭）
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("普通 subagent 真实 ResumeService+SubagentTool：关闭先赢（进入前与注册前）→ 0 注册 / 0 Framework / 0 Provider")
    void plainSubagentRealChain_closeWinsBeforeRegister_zeroTaskZeroFrameworkZeroProvider() throws Exception {
        String sess = "sess-close-wins-real";
        String subId = "a234567890abcdef1";
        writePlainSubagentTranscriptAndMeta(sess, subId, "real worker close-wins");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw);
        AtomicInteger providerCalls = new AtomicInteger(0);

        SubagentTool realTool = buildRealSubagentTool(btr, queue, buildSimpleProviderFactory(providerCalls, null, null));

        // 1) 真实 ResumeService 在执行到 executeResumeAsync 前遭遇会话关闭
        CountDownLatch beforeSubTool = new CountDownLatch(1);
        CountDownLatch allowSubTool = new CountDownLatch(1);
        SubagentTool gateTool = new SubagentTool(
            List.of(), null, buildSimpleProviderFactory(providerCalls, null, null),
            null, "test-model", "", null, tempDir, List.of()) {
            @Override
            public void executeResumeAsync(String a, String p, AgentDefinition sel, String desc,
                                           String fp, List<AgentMessage> rm,
                                           String rw, com.nexusai.application.agent.tool.ContentReplacementState crs,
                                           String createSessionId) {
                beforeSubTool.countDown();
                try {
                    allowSubTool.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.executeResumeAsync(a, p, sel, desc, fp, rm, rw, crs, createSessionId);
            }
        };
        gateTool.setBackgroundTaskRunner(btr);
        gateTool.setNotificationQueue(queue);
        AgentLoopContextFactory gateCtxFactory = new AgentLoopContextFactory();
        gateCtxFactory.setNotificationQueue(queue);
        gateTool.setContextFactory(gateCtxFactory);

        ResumeService resumeSvc = new ResumeService();
        resumeSvc.setBackgroundTaskRunner(btr);
        resumeSvc.setSubagentTool(gateTool);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> fut = pool.submit(() -> resumeSvc.resumeAgentBackgroundForLineage(
                subId, "should not start", tempDir, sess, null, false, null));
            assertThat(beforeSubTool.await(3, TimeUnit.SECONDS)).isTrue();
            queue.closeSessionForTaskNotifications(sess);
            allowSubTool.countDown();
            assertThatThrownBy(() -> fut.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class);
        } finally {
            pool.shutdownNow();
        }

        assertThat(btr.getTask(subId)).as("关闭先赢不得在 BackgroundTaskRunner 残留任务").isEmpty();
        assertThat(fw.getTask(subId)).as("关闭先赢不得在 TaskFrameworkService 残留任务").isEmpty();
        assertThat(providerCalls.get()).as("关闭先赢必须 0 Provider 调用").isZero();

        // 2) 直接调用真实 SubagentTool.executeResumeAsync 于已关闭会话 → 立即拒绝且 0 副作用
        AgentDefinition general = BuiltInAgents.get("general-purpose");
        assertThat(general).isNotNull();
        assertThatThrownBy(() -> realTool.executeResumeAsync(
            subId, "late", general, "desc", null, List.of(), null, null, sess))
            .isInstanceOf(IllegalStateException.class);
        assertThat(btr.getTask(subId)).isEmpty();
        assertThat(fw.getTask(subId)).isEmpty();
        assertThat(providerCalls.get()).isZero();
    }

    // ════════════════════════════════════════════════════════════════════
    // BLOCKER-2 (真实 ResumeService + 真实 SubagentTool): 启动先赢后关闭 ownerA
    // 真实 AbortController 触发 abort（非仅 future 状态）+ 0 RUNNING / 0 Framework + ownerB 不受影响
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("普通 subagent 真实链启动先赢后关 ownerA：真实 AbortController 触发 abort、0 RUNNING/0 Framework、ownerB 不受影响")
    void plainSubagentRealChain_startWinsThenOwnerAClose_realAbortAndOwnerBIsolated() throws Exception {
        String sessA = "sess-start-wins-a";
        String sessB = "sess-start-wins-b";
        String subA = "a3333333333333333";
        String subB = "a4444444444444444";
        writePlainSubagentTranscriptAndMeta(sessA, subA, "worker-A");
        writePlainSubagentTranscriptAndMeta(sessB, subB, "worker-B");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw);

        AtomicInteger callsA = new AtomicInteger(0);
        AtomicInteger callsB = new AtomicInteger(0);
        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch enteredB = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);

        LlmProviderFactory factoryA = buildSimpleProviderFactory(callsA, enteredA, new CountDownLatch(1));
        LlmProviderFactory factoryB = buildSimpleProviderFactory(callsB, enteredB, releaseB);

        SubagentTool toolA = buildRealSubagentTool(btr, queue, factoryA);
        SubagentTool toolB = buildRealSubagentTool(btr, queue, factoryB);

        ResumeService resumeA = new ResumeService();
        resumeA.setBackgroundTaskRunner(btr);
        resumeA.setSubagentTool(toolA);

        ResumeService resumeB = new ResumeService();
        resumeB.setBackgroundTaskRunner(btr);
        resumeB.setSubagentTool(toolB);

        ResumeAgentResult resA = resumeA.resumeAgentBackgroundForLineage(subA, "run A", tempDir, sessA, null, false, null);
        ResumeAgentResult resB = resumeB.resumeAgentBackgroundForLineage(subB, "run B", tempDir, sessB, null, false, null);
        assertThat(resA.agentId()).isEqualTo(subA);
        assertThat(resB.agentId()).isEqualTo(subB);

        AbortController acA = btr.taskAbortController(subA);
        AbortController acB = btr.taskAbortController(subB);
        assertThat(acA).as("必须捕获真实 task-scoped AbortController A").isNotNull();
        assertThat(acB).as("必须捕获真实 task-scoped AbortController B").isNotNull();
        assertThat(acA).isNotSameAs(acB);

        assertThat(enteredA.await(5, TimeUnit.SECONDS)).as("worker A 启动先赢应进入执行").isTrue();
        assertThat(enteredB.await(5, TimeUnit.SECONDS)).as("worker B 启动先赢应进入执行").isTrue();
        assertThat(btr.getTask(subA)).isPresent();
        assertThat(btr.getTask(subB)).isPresent();

        AtomicBoolean realAbortListenerFiredA = new AtomicBoolean(false);
        acA.onCancel(c -> realAbortListenerFiredA.set(true));

        // 仅关闭 ownerA（通过真实 SessionService.delete）
        SessionService sessionSvcA = buildSessionService(sessA, queue, null, null, new SpawnInProcess(fw), new TeamHelpers());
        sessionSvcA.delete(sessA);

        // 断言 ownerA 真实 AbortController 已 abort（非仅 future.cancel）且双注册表零残留
        assertThat(acA.isCancelled()).as("ownerA 关闭必须真实触发 taskAbortController.abort()").isTrue();
        assertThat(realAbortListenerFiredA.get()).as("真实 AbortController 监听回调必须被触发").isTrue();
        assertThat(btr.getTask(subA)).as("ownerA 任务必须从 BackgroundTaskRunner 精确清除").isEmpty();
        assertThat(fw.getTask(subA)).as("ownerA 任务必须从 TaskFrameworkService 精确清除").isEmpty();

        // 断言 ownerB 完全不受 ownerA 关闭影响
        assertThat(acB.isCancelled()).as("ownerB AbortController 绝不得被 ownerA 关闭误杀").isFalse();
        assertThat(btr.getTask(subB)).isPresent();
        assertThat(btr.getTask(subB).orElseThrow().status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(fw.getTask(subB)).isPresent();
        assertThat(fw.getTask(subB).orElseThrow().status()).isEqualTo(BackgroundTaskStatus.RUNNING);

        // 清理 ownerB
        releaseB.countDown();
        queue.closeSessionForTaskNotifications(sessB);
        assertThat(acB.isCancelled()).isTrue();
        assertThat(btr.getTask(subB)).isEmpty();
        assertThat(fw.getTask(subB)).isEmpty();
    }

    // ════════════════════════════════════════════════════════════════════
    // BLOCKER-2 (代际所有权硬校验): taskId === agentId 场景下旧注册取消绝不杀后来同 id 新注册
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("普通 subagent owned-binding：taskId===agentId 时旧注册取消绝不误杀后来同 id 新注册（含同 owner 与跨 owner）")
    void plainSubagentOwnedBinding_staleCancelNeverKillsLaterSameAgentIdRegistration() {
        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw);

        String sharedId = "a5555555555555555";
        String ownerA = "sess-gen-a";
        String ownerB = "sess-gen-b";

        // Gen 1 注册
        BackgroundTask t1 = btr.registerAsyncAgent(sharedId, "gen-1", "p1", "general-purpose", null, ownerA);
        AbortController ac1 = btr.taskAbortController(t1.id());
        assertThat(ac1).isNotNull();

        // Gen 2 使用完全相同的 agentId/taskId 注册（跨 owner）
        BackgroundTask t2 = btr.registerAsyncAgent(sharedId, "gen-2", "p2", "general-purpose", null, ownerB);
        AbortController ac2 = btr.taskAbortController(t2.id());
        assertThat(ac2).isNotNull().isNotSameAs(ac1);

        // 旧 Gen 1 取消到达：必须只 abort 旧 ac1，绝不杀 Gen 2
        boolean killedCurrent = btr.cancelOwnedAsyncAgent(sharedId, ownerA, ac1, true);
        assertThat(killedCurrent).as("旧代际取消不得命中新注册实例").isFalse();
        assertThat(ac1.isCancelled()).isTrue();
        assertThat(ac2.isCancelled()).as("Gen 2 的新 AbortController 绝不得被旧取消 abort").isFalse();
        assertThat(btr.getTask(sharedId)).isPresent();
        assertThat(btr.getTask(sharedId).orElseThrow().status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(btr.getTask(sharedId).orElseThrow().sessionId()).isEqualTo(ownerB);
        assertThat(fw.getTask(sharedId)).isPresent();
        assertThat(fw.getTask(sharedId).orElseThrow().status()).isEqualTo(BackgroundTaskStatus.RUNNING);

        // 即使同 owner 下用同一 id 重新注册 Gen 3，旧 Gen 2 取消也绝不误杀 Gen 3
        BackgroundTask t3 = btr.registerAsyncAgent(sharedId, "gen-3", "p3", "general-purpose", null, ownerB);
        AbortController ac3 = btr.taskAbortController(t3.id());
        assertThat(ac3).isNotNull().isNotSameAs(ac2);

        assertThat(btr.cancelOwnedAsyncAgent(sharedId, ownerB, ac2, true)).isFalse();
        assertThat(ac2.isCancelled()).isTrue();
        assertThat(ac3.isCancelled()).as("同 owner 后续同 id 新注册 Gen 3 绝不得被旧 Gen 2 取消误杀").isFalse();
        assertThat(btr.getTask(sharedId).orElseThrow().status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(fw.getTask(sharedId).orElseThrow().status()).isEqualTo(BackgroundTaskStatus.RUNNING);

        // 持有 Gen 3 精确所有权句柄取消时，必须真实终止并清理双注册表
        assertThat(btr.cancelOwnedAsyncAgent(sharedId, ownerB, ac3, true)).isTrue();
        assertThat(ac3.isCancelled()).isTrue();
        assertThat(btr.getTask(sharedId)).isEmpty();
        assertThat(fw.getTask(sharedId)).isEmpty();
    }

    // ════════════════════════════════════════════════════════════════════
    // BLOCKER-2 (defaultInvokeSubagent 读取真实 ResumeAgentResult + Manager cancelAgent 补清)
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("defaultInvokeSubagent 读取真实 ResumeAgentResult 且不丢弃；在途 cancelAgent 经所有权句柄清理 RUNNING/Framework")
    void defaultInvokeSubagent_readsRealResumeResult_andInFlightCancelAgentCleansOwnedBinding() throws Exception {
        String sess = "sess-mgr-subagent-owned";
        String subId = "a6666666666666666";
        writePlainSubagentTranscriptAndMeta(sess, subId, "mgr worker");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw);

        // Part A: ResumeService 返回 null 时绝不能假成功 ok()，必须判 TERMINAL
        {
            ResumeService nullReturningResume = mock(ResumeService.class);
            when(nullReturningResume.resumeAgentBackgroundForLineage(any(), any(), any(), any(), any(), any(Boolean.class), any()))
                .thenReturn(null);
            StrandedAgentRetryManager mgrNull = new StrandedAgentRetryManager();
            mgrNull.setNotificationQueue(queue);
            mgrNull.setBackgroundTaskRunner(btr);
            mgrNull.setSessionDirResolver(id -> tempDir);
            mgrNull.setResumeServiceProvider(simpleProvider(nullReturningResume));
            List<Runnable> tasks = new CopyOnWriteArrayList<>();
            mgrNull.setRetryScheduler((d, r) -> { tasks.add(r); return () -> {}; });
            List<StrandedAgentRetryManager.RetryTerminalEvent> evts = new CopyOnWriteArrayList<>();
            mgrNull.addTerminalEventListener(evts::add);

            mgrNull.enqueueAndSchedule(new StrandedAgentRetryManager.StrandedMessage(
                null, sess, subId, "sub", null, false, "lead", "hi", "s", "coordinator", NOW_MS),
                StrandedRetryClass.TRANSIENT, "init");
            tasks.get(0).run();
            assertThat(evts).singleElement().satisfies(e ->
                assertThat(e.reason()).isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.TERMINAL_FAILURE));
        }

        // Part B: 在途执行期间，resume 成功注册了 LOCAL_AGENT，返回前 Manager 收到 cancelAgent（非 NQ 关闭）
        // -> executeAttempt 必须通过 RetryDispatchResult.cancelOwnedLaunch 清理本次注册实例并 abort 真实 controller
        CountDownLatch registeredInResume = new CountDownLatch(1);
        CountDownLatch allowResumeReturn = new CountDownLatch(1);
        AtomicReference<AbortController> capturedAbort = new AtomicReference<>();

        SubagentTool mockSubTool = mock(SubagentTool.class);
        doAnswer(inv -> {
            String aid = inv.getArgument(0);
            String pr = inv.getArgument(1);
            AgentDefinition sel = inv.getArgument(2);
            String desc = inv.getArgument(3);
            String csid = inv.getArgument(8);
            btr.registerAsyncAgent(aid, desc, pr, sel.agentType(), null, csid);
            capturedAbort.set(btr.taskAbortController(aid));
            registeredInResume.countDown();
            allowResumeReturn.await(5, TimeUnit.SECONDS);
            return null;
        }).when(mockSubTool).executeResumeAsync(any(), any(), any(), any(), any(), any(), any(), any(), any());

        ResumeService resumeSvc = new ResumeService();
        resumeSvc.setBackgroundTaskRunner(btr);
        resumeSvc.setSubagentTool(mockSubTool);

        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setNotificationQueue(queue);
        mgr.setBackgroundTaskRunner(btr);
        mgr.setSessionDirResolver(id -> tempDir);
        mgr.setResumeServiceProvider(simpleProvider(resumeSvc));
        List<Runnable> scheduled = new CopyOnWriteArrayList<>();
        mgr.setRetryScheduler((d, r) -> { scheduled.add(r); return () -> {}; });
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new CopyOnWriteArrayList<>();
        mgr.addTerminalEventListener(events::add);

        mgr.enqueueAndSchedule(new StrandedAgentRetryManager.StrandedMessage(
            null, sess, subId, "sub", null, false, "lead", "work", "s", "coordinator", NOW_MS),
            StrandedRetryClass.TRANSIENT, "init");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> fut = pool.submit(scheduled.get(0));
            assertThat(registeredInResume.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(btr.getTask(subId)).isPresent();
            assertThat(capturedAbort.get()).isNotNull();

            // 仅调用 Manager.cancelAgent（不关闭 NotificationQueue）
            mgr.cancelAgent(sess, subId, "cancelled-by-caller");
            allowResumeReturn.countDown();
            fut.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(capturedAbort.get().isCancelled())
            .as("Manager 在途取消必须经所有权句柄触发真实 AbortController.abort()").isTrue();
        assertThat(btr.getTask(subId)).as("Manager 在途取消后不得残留 RUNNING LOCAL_AGENT").isEmpty();
        assertThat(fw.getTask(subId)).as("Manager 在途取消后不得残留 TaskFrameworkService 任务").isEmpty();
        assertThat(events).anyMatch(e -> e.reason() == StrandedAgentRetryManager.RetryTerminationReason.CANCELLED_IN_FLIGHT);
    }

    // ════════════════════════════════════════════════════════════════════
    // NEW-3B 回流: 旧 worker 退出回调（finalize / finalizeKilled / clearStopPending）
    // 绝不污染同 id 新注册的 ownerB 实例
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("NEW-3B 回流：旧 resume worker 在 cancel 移除 A 且同 id B 注册后退出，绝不误杀 B 或清 B stopPending")
    void new3b_oldResumeWorkerFinalizerAndClearStopPending_neverContaminateSameIdNewRegistration() throws Exception {
        String sharedAgentId = "a3333333333333339";
        String ownerA = "sess-close-new3b-ownerA";
        String ownerB = "sess-close-new3b-ownerB";
        writePlainSubagentTranscriptAndMeta(ownerA, sharedAgentId, "gen-1-ownerA");

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        CountDownLatch workerClearCalled = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadA = new AtomicReference<>();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
            @Override
            public boolean clearStopPendingOwned(String taskId, String expectedOwnerSessionId,
                                                 AbortController expectedAbortController) {
                boolean res = super.clearStopPendingOwned(taskId, expectedOwnerSessionId, expectedAbortController);
                if (sharedAgentId.equals(taskId)
                        && ownerA.equals(expectedOwnerSessionId)
                        && Thread.currentThread().getName().startsWith("resume-subagent-")) {
                    workerThreadA.set(Thread.currentThread());
                    workerClearCalled.countDown();
                }
                return res;
            }
        };

        AtomicInteger providerCalls = new AtomicInteger(0);
        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch releaseOldWorker = new CountDownLatch(1);

        LlmProviderFactory factory = buildSimpleProviderFactory(providerCalls, providerEntered, releaseOldWorker);
        SubagentTool realTool = buildRealSubagentTool(btr, queue, factory);

        ResumeService resumeSvc = new ResumeService();
        resumeSvc.setBackgroundTaskRunner(btr);
        resumeSvc.setSubagentTool(realTool);
        resumeSvc.setNotificationQueue(queue);

        SessionService sessSvcA = buildSessionService(ownerA, queue, null, null, new SpawnInProcess(fw), new TeamHelpers());

        resumeSvc.resumeAgentBackground(sharedAgentId, "gen-1 prompt", tempDir, ownerA, null, true, false);
        assertThat(providerEntered.await(5, TimeUnit.SECONDS)).isTrue();
        AbortController ac1 = btr.taskAbortController(sharedAgentId);
        assertThat(ac1).isNotNull();

        // 关闭 ownerA → 精确 abort ac1 并从双表逐出 A
        sessSvcA.delete(ownerA);
        assertThat(ac1.isCancelled()).isTrue();
        assertThat(btr.getTask(sharedAgentId)).isEmpty();
        assertThat(fw.getTask(sharedAgentId)).isEmpty();

        // 在旧 worker A 退出前，同 agentId 注册 ownerB 实例 #2
        BackgroundTaskRunner.AsyncAgentRegistration reg2 = btr.registerAsyncAgentOwned(
            sharedAgentId, "gen-2 live worker", "gen-2 prompt", "general-purpose", null, ownerB);
        AbortController ac2 = reg2.abortController();
        assertThat(ac2).isNotSameAs(ac1);

        // 放行旧 worker A 并经真实 clearStopPendingOwned spy + worker thread join 确定性等待退出
        releaseOldWorker.countDown();
        assertThat(workerClearCalled.await(5, TimeUnit.SECONDS)).isTrue();
        workerThreadA.get().join(5_000);
        assertThat(workerThreadA.get().isAlive()).isFalse();

        BackgroundTask task2After = btr.getTaskById(sharedAgentId);
        Optional<BackgroundTask> fw2After = fw.getTask(sharedAgentId);
        boolean ac2Cancelled = ac2.isCancelled();
        List<NotificationQueue.QueueItem> ownerBNotifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
            .stream().filter(i -> ownerB.equals(i.sessionId())).toList();

        btr.cancelOwnedAsyncAgent(sharedAgentId, ownerB, ac2, true);

        assertThat(task2After).isNotNull();
        assertThat(task2After.sessionId()).isEqualTo(ownerB);
        assertThat(task2After.status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(ac2Cancelled).isFalse();
        assertThat(fw2After).isPresent().get().extracting(BackgroundTask::status)
            .isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(ownerBNotifs).isEmpty();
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

    private SubagentTool buildRealSubagentTool(BackgroundTaskRunner btr, NotificationQueue queue,
                                               LlmProviderFactory factory) throws Exception {
        SubagentTool tool = new SubagentTool(
            List.of(), null, factory, null, "test-model", "", null, tempDir, List.of());
        tool.setBackgroundTaskRunner(btr);
        tool.setNotificationQueue(queue);
        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setNotificationQueue(queue);
        injectField(ctxFactory, "llmProviderFactory", factory);
        tool.setContextFactory(ctxFactory);
        return tool;
    }

    private LlmProviderFactory buildSimpleProviderFactory(AtomicInteger calls,
                                                          CountDownLatch enteredLatch,
                                                          CountDownLatch holdLatch) {
        LlmProvider provider = mock(LlmProvider.class, inv -> {
            if ("type".equals(inv.getMethod().getName())) return "mock";
            if ("stream".equals(inv.getMethod().getName())) {
                calls.incrementAndGet();
                if (enteredLatch != null) enteredLatch.countDown();
                if (holdLatch != null) {
                    try {
                        holdLatch.await(3, TimeUnit.SECONDS);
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
                if (onChunk != null) onChunk.accept("ok");
                if (onAsst != null) onAsst.accept(new AssistantMessage("ok", "stop", List.of()));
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

    private static <T> ObjectProvider<T> blockingProvider(T bean, CountDownLatch entered, CountDownLatch release) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return bean; }
            @Override public T getObject(Object... args) { return bean; }
            @Override public T getIfAvailable() {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return bean;
            }
            @Override public T getIfUnique() { return getIfAvailable(); }
        };
    }

    private void writeTeamConfig(String team, String leadSessionId, String... memberNames) {
        TeamHelpers helpers = new TeamHelpers();
        ObjectNode cfg = JSON.createObjectNode();
        cfg.put("name", team);
        cfg.put("createdAt", NOW_MS);
        cfg.put("leadAgentId", "team-lead@" + team);
        cfg.put("leadSessionId", leadSessionId);
        ArrayNode members = cfg.putArray("members");
        for (String n : memberNames) {
            ObjectNode m = members.addObject();
            m.put("agentId", n + "@" + team);
            m.put("name", n);
            m.put("joinedAt", NOW_MS);
            m.put("tmuxPaneId", "");
            m.set("subscriptions", JSON.createArrayNode());
        }
        helpers.writeConfig(team, cfg.toString());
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
