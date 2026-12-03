package com.nexusai.application.agent.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.tasks.CronIdleExecutor;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.chat.ChatService;
import com.nexusai.domain.session.MessageService;
import com.nexusai.domain.session.SessionService;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.repository.provider.entity.ModelRecord;
import com.nexusai.repository.provider.entity.ProviderRecord;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.repository.settings.entity.SettingsRecord;
import com.nexusai.repository.settings.mapper.SettingsMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("RecoveryCrossSessionIsolationTest · 跨owner隔离、关闭栅栏零Provider、在途CANCELLED_IN_FLIGHT与settling核销")
class RecoveryCrossSessionIsolationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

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

    @Test
    @DisplayName("双会话 A/B 同名成员完全隔离：A 消耗 4 次并删会话，B 的 orphan 与 stranded 重试零受影响")
    void dualSessionIsolation_deleteA_leavesBIntact() throws Exception {
        String sessA = "sess-iso-A";
        String sessB = "sess-iso-B";
        writeOrphanMeta(sessA, "alice@tA", "alice", "tA");
        writeOrphanMeta(sessB, "alice@tB", "alice", "tB");

        NotificationQueue queue = new NotificationQueue();
        OrphanTeammateRecoveryService orphanSvc = new OrphanTeammateRecoveryService();
        orphanSvc.setSessionDirResolver(id -> tempDir);
        orphanSvc.setNotificationQueue(queue);

        StrandedAgentRetryManagerTest.FakeScheduler scheduler = new StrandedAgentRetryManagerTest.FakeScheduler();
        StrandedAgentRetryManager retryMgr = new StrandedAgentRetryManager();
        retryMgr.setRetryScheduler(scheduler);
        retryMgr.setRandomSource(() -> 1.0);
        retryMgr.setNotificationQueue(queue);

        AtomicInteger bDelivered = new AtomicInteger(0);
        AtomicInteger aAttempts = new AtomicInteger(0);
        retryMgr.setResumeInvoker((key, msgs) -> {
            if (sessA.equals(key.ownerSessionId())) {
                aAttempts.incrementAndGet();
                return StrandedAgentRetryManager.RetryDispatchResult.retryable(
                    StrandedRetryClass.TRANSIENT, "lockA");
            }
            bDelivered.incrementAndGet();
            return StrandedAgentRetryManager.RetryDispatchResult.ok();
        });

        // 仅恢复 A → 队列只出现 A 的通知，B 尚未扫描
        assertThat(orphanSvc.reconcileSessionOnce(sessA).status())
            .isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).hasSize(1);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER).get(0).sessionId()).isEqualTo(sessA);

        // A 排程并消耗 4 次 TRANSIENT，B 排程 1 次待触发
        retryMgr.enqueueAndSchedule(msg(sessA, "alice@tA", "alice", "tA", "msgA", null),
            StrandedRetryClass.TRANSIENT, "initA");
        scheduler.fireNext();
        scheduler.fireNext();
        scheduler.fireNext();
        assertThat(aAttempts.get()).isEqualTo(3); // + initial = 4 transient retries

        retryMgr.enqueueAndSchedule(msg(sessB, "alice@tB", "alice", "tB", "msgB", null),
            StrandedRetryClass.TRANSIENT, "initB");

        // 通过真实 SessionService.delete(sessA) 删除 A
        SessionService sessionService = buildSessionService(sessA, queue, orphanSvc, retryMgr);
        sessionService.delete(sessA);

        // A 已关闭且清理，B 的 timer 继续触发并成功交付，B 的 orphan 恢复正常通知
        assertThat(queue.isSessionClosedForTaskNotifications(sessA)).isTrue();
        assertThat(queue.isSessionClosedForTaskNotifications(sessB)).isFalse();
        assertThat(retryMgr.hasActiveState(sessA, "alice@tA")).isFalse();
        assertThat(retryMgr.hasActiveState(sessB, "alice@tB")).isTrue();

        while (scheduler.fireNext()) {
            // only B should run
        }
        assertThat(aAttempts.get()).as("删 A 后 A 不再触发重试").isEqualTo(3);
        assertThat(bDelivered.get()).as("B 毫发无损完成交付").isEqualTo(1);

        assertThat(orphanSvc.reconcileSessionOnce(sessB).status())
            .isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER))
            .allMatch(it -> sessB.equals(it.sessionId()));
    }

    @Test
    @DisplayName("在途 cancelSession：CountDownLatch 卡住 ResumeInvoker 期间删 A → 0 新 timer、0 入队、发本地 CANCELLED_IN_FLIGHT")
    void inFlightCancelSession_emitsLocalCancelledInFlight_zeroNewTimer_zeroEnqueue() throws Exception {
        String sessA = "sess-inflight-A";
        NotificationQueue queue = new NotificationQueue();
        StrandedAgentRetryManagerTest.FakeScheduler scheduler = new StrandedAgentRetryManagerTest.FakeScheduler();
        StrandedAgentRetryManager retryMgr = new StrandedAgentRetryManager();
        retryMgr.setRetryScheduler(scheduler);
        retryMgr.setNotificationQueue(queue);

        CountDownLatch enteredInvoker = new CountDownLatch(1);
        CountDownLatch releaseInvoker = new CountDownLatch(1);
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        retryMgr.addTerminalEventListener(events::add);

        retryMgr.setResumeInvoker((key, msgs) -> {
            enteredInvoker.countDown();
            try {
                releaseInvoker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return StrandedAgentRetryManager.RetryDispatchResult.retryable(
                StrandedRetryClass.TRANSIENT, "still busy");
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> f = pool.submit(() ->
                retryMgr.enqueueAndDispatch(msg(sessA, "alice@t1", "alice", "t1", "in-flight msg", null)));
            assertThat(enteredInvoker.await(5, TimeUnit.SECONDS)).isTrue();

            SessionService sessionService = buildSessionService(sessA, queue, null, retryMgr);
            sessionService.delete(sessA);

            releaseInvoker.countDown();
            f.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(scheduler.delays).as("在途取消后绝不排新 timer").isEmpty();
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).as("会话已删绝不向 NotificationQueue 入队").isEmpty();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).reason())
            .isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.CANCELLED_IN_FLIGHT);
        assertThat(events.get(0).ownerSessionId()).isEqualTo(sessA);
        assertThat(events.get(0).notificationEnqueued()).isFalse();
        assertThat(retryMgr.hasActiveState(sessA, "alice@t1")).isFalse();
    }

    @Test
    @DisplayName("ChatService & CronIdleExecutor 组合 postHistoryPersistEnabler：保留关闭/中止栅栏、零入队、零 LLM Provider 调用")
    void composedPostHistoryEnabler_preservesCloseAbortFence_zeroEnqueue_zeroProviderCalls() throws Exception {
        String sessClosed = "sess-closed-fence";
        writeOrphanMeta(sessClosed, "alice@t1", "alice", "t1");

        NotificationQueue queue = new NotificationQueue();
        OrphanTeammateRecoveryService orphanSvc = new OrphanTeammateRecoveryService();
        orphanSvc.setSessionDirResolver(id -> tempDir);
        orphanSvc.setNotificationQueue(queue);

        // 先关闭会话（等价 SessionService.delete 首步）
        queue.closeSessionForTaskNotifications(sessClosed);

        // 1) CronIdleExecutor 路径：真实 runAgentLoop，注入计数 LlmProvider，断言 0 Provider 调用、0 入队、保留关闭栅栏
        AtomicInteger providerCalls = new AtomicInteger(0);
        LlmProvider fakeProvider = mock(LlmProvider.class, inv -> {
            if ("type".equals(inv.getMethod().getName())) {
                return "mock";
            }
            providerCalls.incrementAndGet();
            throw new AssertionError("Closed session must NEVER invoke LLM Provider: " + inv.getMethod().getName());
        });

        CronIdleExecutor cron = new CronIdleExecutor();
        injectField(cron, "notificationQueue", queue);
        cron.setOrphanTeammateRecoveryService(orphanSvc);

        LlmProviderFactory factory = mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(fakeProvider);
        LlmAgentLoop spyLoop = new LlmAgentLoop(factory);
        injectField(cron, "loopProvider", singleProvider(spyLoop));

        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sessClosed);
        when(sessionMapper.selectOneById(sessClosed)).thenReturn(rec);
        injectField(cron, "sessionMapper", sessionMapper);

        SettingsMapper settingsMapper = mock(SettingsMapper.class);
        when(settingsMapper.selectOneById(1)).thenReturn(new SettingsRecord());
        injectField(cron, "settingsMapper", settingsMapper);

        ModelMapper modelMapper = mock(ModelMapper.class);
        ModelRecord mr = new ModelRecord();
        mr.setId("m1");
        mr.setName("mock-model");
        mr.setProviderId("p1");
        when(modelMapper.selectOneById("m1")).thenReturn(mr);
        injectField(cron, "modelMapper", modelMapper);

        ProviderMapper providerMapper = mock(ProviderMapper.class);
        ProviderRecord pr = new ProviderRecord();
        pr.setId("p1");
        pr.setName("mock");
        when(providerMapper.selectOneById("p1")).thenReturn(pr);
        injectField(cron, "providerMapper", providerMapper);

        NotificationQueue.QueueItem taskNotifCmd = new NotificationQueue.QueueItem(
            "<task-notification><summary>test</summary></task-notification>",
            NotificationQueue.MODE_TASK_NOTIFICATION,
            NotificationQueue.Priority.NEXT,
            null, "u-closed-1", true, null, false,
            new NotificationQueue.MessageOrigin("task-notification", null),
            sessClosed, null, null, null, null, null, null, null);

        Method runAgentLoop = CronIdleExecutor.class.getDeclaredMethod(
            "runAgentLoop", NotificationQueue.QueueItem.class, String.class, List.class);
        runAgentLoop.setAccessible(true);
        runAgentLoop.invoke(cron, taskNotifCmd, "mock-model", List.of());

        assertThat(providerCalls.get()).as("已关闭会话绝不得调用 LLM Provider").isZero();
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).as("已关闭会话绝不得新增孤儿通知").isEmpty();
        assertThat(orphanSvc.reconcileSessionOnce(sessClosed).status())
            .isEqualTo(OrphanTeammateRecoveryService.Status.SESSION_CLOSED);

        // 2) 验证 CronIdleExecutor 的 isTaskNotifWithSession postHistoryPersistEnabler 回调在会话运行时中途关闭仍会 abortStream
        String sessMidClose = "sess-mid-close";
        writeOrphanMeta(sessMidClose, "bob@t1", "bob", "t1");
        AtomicBoolean abortedDuringCallback = new AtomicBoolean(false);
        AtomicBoolean originalPersistRan = new AtomicBoolean(false);
        LlmAgentLoop capturingLoop = new LlmAgentLoop(factory) {
            private Consumer<AgentState> enabler;
            @Override
            public void setPostHistoryPersistEnabler(Consumer<AgentState> enabler) {
                this.enabler = enabler;
                super.setPostHistoryPersistEnabler(enabler);
            }
            @Override
            public AgentState run(com.nexusai.application.agent.RunRequest request) {
                // 在回调触发前关闭会话：验证 CronIdleExecutor:2050 关闭/中止栅栏未被覆盖
                queue.closeSessionForTaskNotifications(sessMidClose);
                AgentState st = new AgentState(sessMidClose);
                if (enabler != null) {
                    enabler.accept(st);
                }
                abortedDuringCallback.set(st.cancelled());
                return st;
            }
        };
        injectField(cron, "loopProvider", singleProvider(capturingLoop));
        ChatService mockChat = mock(ChatService.class);
        org.mockito.Mockito.doAnswer(inv -> {
            originalPersistRan.set(true);
            return null;
        }).when(mockChat).armRealTimePersist(any(), anyString(), anyString(), any(), any());
        injectField(cron, "chatService", mockChat);

        SessionRecord recMid = new SessionRecord();
        recMid.setId(sessMidClose);
        when(sessionMapper.selectOneById(sessMidClose)).thenReturn(recMid);

        NotificationQueue.QueueItem midCmd = new NotificationQueue.QueueItem(
            "<task-notification><summary>mid</summary></task-notification>",
            NotificationQueue.MODE_TASK_NOTIFICATION,
            NotificationQueue.Priority.NEXT,
            null, "u-mid-1", true, null, false,
            new NotificationQueue.MessageOrigin("task-notification", null),
            sessMidClose, null, null, null, null, null, null, null);
        runAgentLoop.invoke(cron, midCmd, "mock-model", List.of());

        assertThat(abortedDuringCallback.get())
            .as("CronIdleExecutor 原 close/abort 栅栏必须保留，未被 orphan 回调覆盖").isTrue();
        assertThat(originalPersistRan.get()).as("命中关闭栅栏后不得再执行 persist 或 orphan").isFalse();
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).isEmpty();

        // 3) 正常活跃会话通过 CronIdleExecutor 组合回调：先 persistEnabler 再 orphan reconcile
        String sessActive = "sess-active-compose";
        writeOrphanMeta(sessActive, "carol@t1", "carol", "t1");
        List<String> callOrder = new ArrayList<>();
        LlmAgentLoop activeLoop = new LlmAgentLoop(factory) {
            private Consumer<AgentState> enabler;
            @Override
            public void setPostHistoryPersistEnabler(Consumer<AgentState> enabler) {
                this.enabler = enabler;
                super.setPostHistoryPersistEnabler(enabler);
            }
            @Override
            public AgentState run(com.nexusai.application.agent.RunRequest request) {
                AgentState st = new AgentState(sessActive);
                if (enabler != null) {
                    enabler.accept(st);
                }
                return st;
            }
        };
        injectField(cron, "loopProvider", singleProvider(activeLoop));
        org.mockito.Mockito.doAnswer(inv -> {
            callOrder.add("persist");
            return null;
        }).when(mockChat).armRealTimePersist(any(), anyString(), anyString(), any(), any());
        SessionRecord recAct = new SessionRecord();
        recAct.setId(sessActive);
        when(sessionMapper.selectOneById(sessActive)).thenReturn(recAct);

        NotificationQueue.QueueItem actCmd = new NotificationQueue.QueueItem(
            "<task-notification><summary>act</summary></task-notification>",
            NotificationQueue.MODE_TASK_NOTIFICATION,
            NotificationQueue.Priority.NEXT,
            null, "u-act-1", true, null, false,
            new NotificationQueue.MessageOrigin("task-notification", null),
            sessActive, null, null, null, null, null, null, null);
        runAgentLoop.invoke(cron, actCmd, "mock-model", List.of());

        assertThat(callOrder).containsExactly("persist");
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).hasSize(1);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER).get(0).sessionId()).isEqualTo(sessActive);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER).get(0).value()).contains("<task-id>carol@t1</task-id>");
    }

    @Test
    @DisplayName("P2 settling 竞态按 mailboxMsgId 1对1核销：旧 loop 未读→重拉后核销零双投；旧 loop 已消费→0重拉")
    void settlingRace_mailboxMsgIdReconciliation_andAlreadyConsumedSkipsRelaunch() throws Exception {
        String sess = "sess-settling";
        String team = "settle-team";
        Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        writeTeamConfig(team, sess, "alice");

        // Sub-case 1: msg written to inbox, loop died before reading -> retry relaunches AND reconciles msg_id
        Optional<String> msgId1 = TeammateMailbox.writeToMailboxReturningId(
            "alice",
            new TeammateMailbox.TeammateMessage("team-lead", "do work 1", TeammateMailbox.isoNow(), false, null, "w1"),
            team, sess);
        assertThat(msgId1).isPresent();
        assertThat(TeammateMailbox.readUnreadMessages("alice", team)).hasSize(1);

        StrandedAgentRetryManagerTest.FakeScheduler sched = new StrandedAgentRetryManagerTest.FakeScheduler();
        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(sched);
        mgr.setSessionDirResolver(id -> tempDir);
        mgr.setTeamHelpers(new TeamHelpers());
        AtomicInteger relaunches = new AtomicInteger(0);
        mgr.setTeammateRelauncher(req -> {
            relaunches.incrementAndGet();
            return TeammateRelauncher.TeammateRelaunchResult.resumed("alice@" + team, 0);
        });

        assertThat(mgr.enqueueAndSchedule(
            msg(sess, "alice@" + team, "alice", team, "do work 1", msgId1.get()),
            StrandedRetryClass.STILL_STOPPING, "settling")).isTrue();
        sched.fireNext();

        assertThat(relaunches.get()).isEqualTo(1);
        assertThat(TeammateMailbox.readUnreadMessages("alice", team))
            .as("重拉成功后必须按 msg_id 核销 inbox，防新 loop 二次消费").isEmpty();

        // Sub-case 2: old loop ALREADY consumed msg_id before timer fired -> 0 relaunch, ALREADY_CONSUMED!
        Optional<String> msgId2 = TeammateMailbox.writeToMailboxReturningId(
            "alice",
            new TeammateMailbox.TeammateMessage("team-lead", "do work 2", TeammateMailbox.isoNow(), false, null, "w2"),
            team, sess);
        assertThat(msgId2).isPresent();

        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        mgr.addTerminalEventListener(events::add);

        assertThat(mgr.enqueueAndSchedule(
            msg(sess, "alice@" + team, "alice", team, "do work 2", msgId2.get()),
            StrandedRetryClass.STILL_STOPPING, "settling-2")).isTrue();
        // Simulate old loop consuming msgId2 before timer fires
        TeammateMailbox.markMessagesAsReadByPredicate("alice",
            m -> m != null && msgId2.get().equals(m.msgId()), team, sess);
        sched.fireNext();

        assertThat(relaunches.get()).as("旧 loop 已消费 msg_id，不得再重拉").isEqualTo(1);
        assertThat(events).anyMatch(e ->
            e.reason() == StrandedAgentRetryManager.RetryTerminationReason.ALREADY_CONSUMED);
    }

    @Test
    @DisplayName("每次重试重过当前 owner 门：排程后 team owner 易主 → 重试硬拒 TERMINAL，0 次重拉")
    void retryReevaluatesCurrentOwnerGate_noStalePermissionBypass() throws Exception {
        String sessA = "sess-gate-A";
        String sessB = "sess-gate-B";
        String team = "owner-change-team";
        Files.createDirectories(tempDir.resolve(sessA).resolve("subagents"));
        writeTeamConfig(team, sessA, "alice");

        StrandedAgentRetryManagerTest.FakeScheduler sched = new StrandedAgentRetryManagerTest.FakeScheduler();
        NotificationQueue queue = new NotificationQueue();
        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(sched);
        mgr.setNotificationQueue(queue);
        mgr.setSessionDirResolver(id -> tempDir);
        mgr.setTeamHelpers(new TeamHelpers());
        AtomicInteger relaunches = new AtomicInteger(0);
        mgr.setTeammateRelauncher(req -> {
            relaunches.incrementAndGet();
            return TeammateRelauncher.TeammateRelaunchResult.resumed("alice@" + team, 0);
        });
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        mgr.addTerminalEventListener(events::add);

        assertThat(mgr.enqueueAndSchedule(
            msg(sessA, "alice@" + team, "alice", team, "retry me", null),
            StrandedRetryClass.TRANSIENT, "lock")).isTrue();

        // 重试触发前 team 所有权变为 sessB
        writeTeamConfig(team, sessB, "alice");
        sched.fireNext();

        assertThat(relaunches.get()).as("owner 变化后必须重过 owner 门拒绝，0 次重拉").isZero();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).reason())
            .isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.TERMINAL_FAILURE);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).hasSize(1);
    }

    @Test
    @DisplayName("ChatService 真实 doProcessUserMessage 组合 postHistoryPersistEnabler：活跃会话先后执行原落库+孤儿恢复，已关闭会话拦截零入队")
    void chatService_composedPostHistoryEnabler_activeAndClosed() throws Exception {
        String sessActive = "sess-chat-active";
        String sessClosed = "sess-chat-closed";
        writeOrphanMeta(sessActive, "dana@t1", "dana", "t1");
        writeOrphanMeta(sessClosed, "erin@t1", "erin", "t1");

        NotificationQueue queue = new NotificationQueue();
        OrphanTeammateRecoveryService orphanSvc = new OrphanTeammateRecoveryService();
        orphanSvc.setSessionDirResolver(id -> tempDir);
        orphanSvc.setNotificationQueue(queue);

        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord recA = new SessionRecord();
        recA.setId(sessActive);
        SessionRecord recC = new SessionRecord();
        recC.setId(sessClosed);
        when(sessionMapper.selectOneById(sessActive)).thenReturn(recA);
        when(sessionMapper.selectOneById(sessClosed)).thenReturn(recC);

        MessageService msgService = mock(MessageService.class);
        LlmProvider stubProv = mock(LlmProvider.class);
        when(stubProv.type()).thenReturn("mock");
        LlmProviderFactory factory = mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(stubProv);
        org.springframework.messaging.simp.SimpMessagingTemplate ws =
            mock(org.springframework.messaging.simp.SimpMessagingTemplate.class);

        List<String> order = new ArrayList<>();
        ChatService chatService = new ChatService() {
            @Override
            public void armRealTimePersist(
                    AgentState state, String sid, String topic,
                    org.springframework.messaging.simp.SimpMessagingTemplate tpl, String uid) {
                order.add("armRealTimePersist:" + sid);
            }
        };
        injectField(chatService, "sessionMapper", sessionMapper);
        injectField(chatService, "messageMapper", mock(MessageMapper.class));
        injectField(chatService, "llmProviderFactory", factory);
        injectField(chatService, "messageService", msgService);
        injectField(chatService, "notificationQueue", queue);
        chatService.setOrphanTeammateRecoveryService(orphanSvc);

        LlmAgentLoop activeLoop = new LlmAgentLoop(factory) {
            private Consumer<AgentState> enabler;
            @Override
            public void setPostHistoryPersistEnabler(Consumer<AgentState> enabler) {
                this.enabler = enabler;
                super.setPostHistoryPersistEnabler(enabler);
            }
            @Override
            public AgentState run(com.nexusai.application.agent.RunRequest request) {
                AgentState st = new AgentState(request.sessionId());
                if (enabler != null) {
                    enabler.accept(st);
                }
                return st;
            }
        };
        injectField(chatService, "loopProvider", singleProvider(activeLoop));

        Method doProcess = ChatService.class.getDeclaredMethod(
            "doProcessUserMessage",
            String.class, String.class,
            com.nexusai.model.session.dto.SendMessageRequest.class,
            org.springframework.messaging.simp.SimpMessagingTemplate.class);
        doProcess.setAccessible(true);

        com.nexusai.model.session.dto.SendMessageRequest req =
            mock(com.nexusai.model.session.dto.SendMessageRequest.class);
        when(req.content()).thenReturn("hello");

        // 1) Active session -> original armRealTimePersist AND orphan recovery both run
        doProcess.invoke(chatService, sessActive, "u-chat-1", req, ws);
        assertThat(order).containsExactly("armRealTimePersist:" + sessActive);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).hasSize(1);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER).get(0).sessionId())
            .isEqualTo(sessActive);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER).get(0).value())
            .contains("<task-id>dana@t1</task-id>");

        // 2) Closed session -> close fence stops BEFORE armRealTimePersist & orphan reconcile (0 new items)
        queue.closeSessionForTaskNotifications(sessClosed);
        doProcess.invoke(chatService, sessClosed, "u-chat-2", req, ws);
        assertThat(order).as("已关闭会话不得再触发 armRealTimePersist").containsExactly("armRealTimePersist:" + sessActive);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER))
            .as("已关闭会话不得新增任何通知项").hasSize(1);
    }

    private void writeOrphanMeta(String sessionId, String agentId, String name, String team) throws Exception {
        Path subDir = Files.createDirectories(tempDir.resolve(sessionId).resolve("subagents"));
        ObjectNode meta = JSON.createObjectNode();
        meta.put("name", name);
        meta.put("teamName", team);
        meta.put("taskKind", "in_process_teammate");
        meta.put("agentType", "general-purpose");
        Files.writeString(subDir.resolve("agent-" + agentId + ".meta.json"), meta.toString());
        Files.writeString(subDir.resolve("agent-" + agentId + ".jsonl"),
            "{\"role\":\"assistant\",\"content\":\"orphan\"}\n");
    }

    private void writeTeamConfig(String team, String leadSessionId, String... memberNames) {
        TeamHelpers helpers = new TeamHelpers();
        ObjectNode config = JSON.createObjectNode();
        config.put("name", team);
        config.put("createdAt", System.currentTimeMillis());
        config.put("leadAgentId", "team-lead@" + team);
        config.put("leadSessionId", leadSessionId);
        ArrayNode members = config.putArray("members");
        for (String name : memberNames) {
            ObjectNode m = members.addObject();
            m.put("agentId", name + "@" + team);
            m.put("name", name);
            m.put("joinedAt", System.currentTimeMillis());
            m.put("tmuxPaneId", "");
            m.set("subscriptions", JSON.createArrayNode());
        }
        helpers.writeConfig(team, config.toString());
    }

    private SessionService buildSessionService(
            String sessionId, NotificationQueue queue,
            OrphanTeammateRecoveryService orphanSvc, StrandedAgentRetryManager retryMgr) throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sessionId);
        when(sessionMapper.selectOneById(sessionId)).thenReturn(rec);
        MessageMapper messageMapper = mock(MessageMapper.class);
        SessionFileMapper sessionFileMapper = mock(SessionFileMapper.class);
        SessionService svc = new SessionService();
        injectField(svc, "sessionMapper", sessionMapper);
        injectField(svc, "messageMapper", messageMapper);
        injectField(svc, "sessionFileMapper", sessionFileMapper);
        injectField(svc, "notificationQueue", queue);
        svc.setOrphanTeammateRecoveryService(orphanSvc);
        svc.setStrandedAgentRetryManager(retryMgr);
        return svc;
    }

    private static StrandedAgentRetryManager.StrandedMessage msg(
            String owner, String agentId, String name, String team, String text, String mailboxMsgId) {
        return new StrandedAgentRetryManager.StrandedMessage(
            null, owner, agentId, name, team, true,
            "team-lead", text, "sum", "coordinator", System.currentTimeMillis(),
            mailboxMsgId, false, null);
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
        throw new NoSuchFieldException(name);
    }

    private static <T> ObjectProvider<T> singleProvider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }
}
