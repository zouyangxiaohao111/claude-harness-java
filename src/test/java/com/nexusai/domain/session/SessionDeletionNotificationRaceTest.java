package com.nexusai.domain.session;

import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.RunRequest;
import com.nexusai.application.agent.tasks.CronIdleExecutor;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Fix-Lifecycle 附录 D · 三条 Session 删除与 NotificationQueue / CronIdleExecutor 竞态的可控 latch 证明：
 * <ol>
 *   <li>Race A1：已出队在飞，到达 loop.run() 前被 SessionService.delete 原子取消 → 0 headless / 0 LLM；</li>
 *   <li>Race A2：TOCTOU 检查后进入 loop.run()，登记 AgentState 时经 postHistoryPersistEnabler 立即 abortStream；</li>
 *   <li>Race B：出队后 tryClaim 失败 → SessionService.delete → requeueAfterDispatchFailure 不回队、0 headless；</li>
 *   <li>Race C：delete 后晚到回调入队被拒、不唤醒 headless；未关闭 legacy R4 仍保留；A 删不影响 B。</li>
 * </ol>
 */
@DisplayName("Fix-Lifecycle 附录 D · SessionService.delete 与空闲消费者三类 Race 线性化证明")
class SessionDeletionNotificationRaceTest {

    private static SessionService buildSessionService(SessionMapper sessionMapper, NotificationQueue queue) {
        SessionService svc = new SessionService();
        ReflectionTestUtils.setField(svc, "sessionMapper", sessionMapper);
        ReflectionTestUtils.setField(svc, "messageMapper", mock(MessageMapper.class));
        ReflectionTestUtils.setField(svc, "sessionFileMapper", mock(SessionFileMapper.class));
        ReflectionTestUtils.setField(svc, "notificationQueue", queue);
        return svc;
    }

    @Test
    @DisplayName("Race A1: 已出队在飞任务在 loop.run() 前遭遇 SessionService.delete → 线性化中止，零 headless 启动")
    void raceA1_inFlightDequeuedBeforeRunLoop_cancelledBySessionDelete() throws Exception {
        String sid = "sess-race0001";
        NotificationQueue queue = new NotificationQueue();
        AtomicBoolean sessionAlive = new AtomicBoolean(true);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sid);
        when(sessionMapper.selectOneById(sid)).thenAnswer(inv -> sessionAlive.get() ? rec : null);
        when(sessionMapper.deleteById(sid)).thenAnswer(inv -> {
            sessionAlive.set(false);
            return 1;
        });

        SessionService sessionService = buildSessionService(sessionMapper, queue);
        CronIdleExecutor executor = new CronIdleExecutor();
        ReflectionTestUtils.setField(executor, "notificationQueue", queue);
        ReflectionTestUtils.setField(executor, "sessionMapper", sessionMapper);

        AtomicInteger runCalls = new AtomicInteger();
        LlmAgentLoop loop = mock(LlmAgentLoop.class);
        when(loop.run(any(RunRequest.class))).thenAnswer(inv -> {
            runCalls.incrementAndGet();
            return null;
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<LlmAgentLoop> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(loop);
        ReflectionTestUtils.setField(executor, "loopProvider", provider);

        // 先在存活态入队一条受信 teammate_terminated，并由真实 poll() 出队
        NotificationQueue.QueueItem item = NotificationQueue.createTrustedTeammateTerminatedItem(
            sid, "team-r1", "alice@team-r1", "alice", "alice has shut down.");
        assertThat(queue.tryEnqueuePendingNotification(item)).isTrue();
        AtomicReference<List<NotificationQueue.QueueItem>> dequeued = new AtomicReference<>();
        assertThat(executor.poll(dequeued::set)).isTrue();
        assertThat(queue.size()).isZero();

        CountDownLatch enteredBeforeRun = new CountDownLatch(1);
        CountDownLatch deleteFinished = new CountDownLatch(1);
        ReflectionTestUtils.setField(executor, "beforeRunLoopInvokeHookForTest", (Runnable) () -> {
            enteredBeforeRun.countDown();
            try {
                assertThat(deleteFinished.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> consumerFuture = pool.submit(() ->
                ReflectionTestUtils.invokeMethod(executor, "runOneAgentLoop", dequeued.get().get(0)));
            assertThat(enteredBeforeRun.await(5, TimeUnit.SECONDS)).isTrue();

            // 并发删除会话：原子关闭队列 + 触发在飞取消回调 + 删库
            sessionService.delete(sid);
            deleteFinished.countDown();

            consumerFuture.get(5, TimeUnit.SECONDS);
            assertThat(runCalls.get()).as("已出队在飞任务被 delete 线性化中止，绝不调用 loop.run").isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Race A2: 已进 loop.run() 在登记 AgentState 窗口内 delete → postHistoryPersistEnabler 立即 abortStream")
    void raceA2_insideRunLoopBeforeAgentStateRegistration_abortedDeterministically() throws Exception {
        String sid = "sess-race0002";
        NotificationQueue queue = new NotificationQueue();
        AtomicBoolean sessionAlive = new AtomicBoolean(true);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sid);
        when(sessionMapper.selectOneById(sid)).thenAnswer(inv -> sessionAlive.get() ? rec : null);
        when(sessionMapper.deleteById(sid)).thenAnswer(inv -> {
            sessionAlive.set(false);
            return 1;
        });

        SessionService sessionService = buildSessionService(sessionMapper, queue);
        CronIdleExecutor executor = new CronIdleExecutor();
        ReflectionTestUtils.setField(executor, "notificationQueue", queue);
        ReflectionTestUtils.setField(executor, "sessionMapper", sessionMapper);

        AtomicReference<Consumer<AgentState>> capturedEnabler = new AtomicReference<>();
        CountDownLatch enteredRun = new CountDownLatch(1);
        CountDownLatch deleteFinished = new CountDownLatch(1);
        AtomicBoolean stateCancelledBeforeModelCall = new AtomicBoolean(false);

        LlmAgentLoop loop = mock(LlmAgentLoop.class);
        doAnswer(inv -> {
            capturedEnabler.set(inv.getArgument(0));
            return null;
        }).when(loop).setPostHistoryPersistEnabler(any());
        when(loop.run(any(RunRequest.class))).thenAnswer(inv -> {
            // 模拟 LlmAgentLoop.doRun 刚刚进入但尚未构造/登记 AgentState 时遭遇并发 delete
            enteredRun.countDown();
            assertThat(deleteFinished.await(5, TimeUnit.SECONDS)).isTrue();
            AgentState freshState = new AgentState("sys", sid, null);
            Consumer<AgentState> enabler = capturedEnabler.get();
            assertThat(enabler).as("CronIdleExecutor 必须武装线性化取消钩子").isNotNull();
            enabler.accept(freshState);
            stateCancelledBeforeModelCall.set(freshState.cancelled());
            return freshState;
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<LlmAgentLoop> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(loop);
        ReflectionTestUtils.setField(executor, "loopProvider", provider);

        NotificationQueue.QueueItem item = NotificationQueue.createTrustedTeammateTerminatedItem(
            sid, "team-r2", "alice@team-r2", "alice", "alice has shut down.");
        assertThat(queue.tryEnqueuePendingNotification(item)).isTrue();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> consumerFuture = pool.submit(() ->
                executor.poll(cmds -> cmds.forEach(c -> ReflectionTestUtils.invokeMethod(executor, "runOneAgentLoop", c))));
            assertThat(enteredRun.await(5, TimeUnit.SECONDS)).isTrue();

            sessionService.delete(sid);
            deleteFinished.countDown();

            consumerFuture.get(5, TimeUnit.SECONDS);
            assertThat(stateCancelledBeforeModelCall.get())
                .as("检查后才构造 AgentState 时必须立即 abortStream(cancelled=true)，防止漏 cancel")
                .isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Race B: tryClaim 失败后删会话再 requeueAfterDispatchFailure → 不回队、后续 poll 零 headless")
    void raceB_tryClaimMissThenDelete_requeueDoesNotResurrectHeadless() {
        String sid = "sess-race0003";
        NotificationQueue queue = new NotificationQueue();
        AtomicBoolean sessionAlive = new AtomicBoolean(true);
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord rec = new SessionRecord();
        rec.setId(sid);
        when(sessionMapper.selectOneById(sid)).thenAnswer(inv -> sessionAlive.get() ? rec : null);
        when(sessionMapper.deleteById(sid)).thenAnswer(inv -> {
            sessionAlive.set(false);
            return 1;
        });

        SessionService sessionService = buildSessionService(sessionMapper, queue);
        CronIdleExecutor executor = new CronIdleExecutor();
        ReflectionTestUtils.setField(executor, "notificationQueue", queue);
        ReflectionTestUtils.setField(executor, "sessionMapper", sessionMapper);
        AtomicInteger runCalls = new AtomicInteger();
        LlmAgentLoop loop = mock(LlmAgentLoop.class);
        when(loop.run(any(RunRequest.class))).thenAnswer(inv -> {
            runCalls.incrementAndGet();
            return null;
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<LlmAgentLoop> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(loop);
        ReflectionTestUtils.setField(executor, "loopProvider", provider);
        ReflectionTestUtils.setField(executor, "cronExecutor", (java.util.concurrent.Executor) Runnable::run);

        NotificationQueue.QueueItem item = NotificationQueue.createTrustedTeammateTerminatedItem(
            sid, "team-r3", "alice@team-r3", "alice", "alice has shut down.");
        assertThat(queue.tryEnqueuePendingNotification(item)).isTrue();

        // 先出队（模拟 poll 已取走，随后主轮占用 claim）
        AtomicReference<List<NotificationQueue.QueueItem>> dequeued = new AtomicReference<>();
        assertThat(executor.poll(dequeued::set)).isTrue();
        assertThat(queue.size()).isZero();

        LlmAgentLoop.SessionClaim heldClaim = LlmAgentLoop.tryClaim(sid);
        assertThat(heldClaim).isNotNull();
        try {
            // 并发删会话（此刻 item 已被 poll 取走不在队列里）
            sessionService.delete(sid);
            // executeQueuedInput 因 tryClaim 失败走 requeueAfterDispatchFailure
            ReflectionTestUtils.invokeMethod(executor, "executeQueuedInput", dequeued.get());
        } finally {
            LlmAgentLoop.releaseClaim(heldClaim);
        }

        assertThat(queue.size()).as("已关闭会话的通知绝不得被 requeue 重新塞回队列").isZero();
        boolean processedAfter = executor.poll(cmds -> cmds.forEach(
            c -> ReflectionTestUtils.invokeMethod(executor, "runOneAgentLoop", c)));
        assertThat(processedAfter).isFalse();
        assertThat(runCalls.get()).isZero();
    }

    @Test
    @DisplayName("Race C + R4 兼容 + A/B 隔离：A 删后晚到拒入队、B 存活正常消费、未关闭 legacy 仍走 R4 headless")
    void raceC_lateEnqueueRejected_liveSessionBAndUnclosedLegacyR4Preserved() {
        String sessA = "sess-race000a";
        String sessB = "sess-race000b";
        String legacyDeleted = "sess-legacy01";

        NotificationQueue queue = new NotificationQueue();
        SessionMapper sessionMapper = mock(SessionMapper.class);
        SessionRecord recA = new SessionRecord();
        recA.setId(sessA);
        SessionRecord recB = new SessionRecord();
        recB.setId(sessB);
        AtomicBoolean aliveA = new AtomicBoolean(true);
        when(sessionMapper.selectOneById(sessA)).thenAnswer(inv -> aliveA.get() ? recA : null);
        when(sessionMapper.selectOneById(sessB)).thenReturn(recB);
        when(sessionMapper.selectOneById(legacyDeleted)).thenReturn(null);
        when(sessionMapper.deleteById(sessA)).thenAnswer(inv -> {
            aliveA.set(false);
            return 1;
        });

        SessionService sessionService = buildSessionService(sessionMapper, queue);
        sessionService.delete(sessA);

        // 1) A 删后晚到 teammate_terminated 被拒
        NotificationQueue.QueueItem lateA = NotificationQueue.createTrustedTeammateTerminatedItem(
            sessA, "teamA", "alice@teamA", "alice", "late after delete");
        assertThat(queue.tryEnqueuePendingNotification(lateA)).isFalse();

        // 2) B 存活：走真实 mid-turn drainForQuery 正常收到受信 teammate_terminated
        NotificationQueue.QueueItem liveB = NotificationQueue.createTrustedTeammateTerminatedItem(
            sessB, "teamB", "alice@teamB", "alice", "alice finished task #1");
        assertThat(queue.tryEnqueuePendingNotification(liveB)).isTrue();
        List<NotificationQueue.QueueItem> drainedB = queue.drainForQuery(false, null, sessB);
        assertThat(drainedB).hasSize(1);
        assertThat(drainedB.get(0).value()).contains("alice finished task #1");

        // 3) 从未调用 closeSessionForTaskNotifications 的普通后台任务通知仍保留 R4 headless
        CronIdleExecutor executor = new CronIdleExecutor();
        ReflectionTestUtils.setField(executor, "notificationQueue", queue);
        ReflectionTestUtils.setField(executor, "sessionMapper", sessionMapper);
        AtomicReference<RunRequest> capturedLegacy = new AtomicReference<>();
        LlmAgentLoop loop = mock(LlmAgentLoop.class);
        when(loop.run(any(RunRequest.class))).thenAnswer(inv -> {
            capturedLegacy.set(inv.getArgument(0));
            return null;
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<LlmAgentLoop> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(loop);
        ReflectionTestUtils.setField(executor, "loopProvider", provider);

        queue.enqueuePendingNotification(new NotificationQueue.QueueItem(
            "legacy background task done", NotificationQueue.MODE_TASK_NOTIFICATION,
            NotificationQueue.Priority.LATER, null, null, false, null, false, null, legacyDeleted, null, null));
        assertThat(executor.poll(cmds -> cmds.forEach(
            c -> ReflectionTestUtils.invokeMethod(executor, "runOneAgentLoop", c)))).isTrue();
        assertThat(capturedLegacy.get()).isNotNull();
        assertThat(capturedLegacy.get().sessionId()).as("R4 未关闭 legacy 通知仍走 headless(sessionId=null)").isNull();
    }
}
