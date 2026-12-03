package com.nexusai.application.agent.subagent;

import com.nexusai.application.agent.tasks.NotificationQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StrandedAgentRetryManager · 可控调度零sleep、5次瞬态指数退避/抖动、分类边界与终态闭环")
class StrandedAgentRetryManagerTest {

    static final class FakeScheduler implements StrandedAgentRetryManager.RetryScheduler {
        static final class ScheduledTask {
            final long delayMs;
            final Runnable task;
            boolean cancelled;

            ScheduledTask(long delayMs, Runnable task) {
                this.delayMs = delayMs;
                this.task = task;
            }
        }

        final List<Long> delays = new ArrayList<>();
        final Deque<ScheduledTask> pending = new ArrayDeque<>();
        int cancelCount = 0;

        @Override
        public StrandedAgentRetryManager.Cancelable schedule(long delayMs, Runnable task) {
            delays.add(delayMs);
            ScheduledTask st = new ScheduledTask(delayMs, task);
            pending.addLast(st);
            return () -> {
                if (!st.cancelled) {
                    st.cancelled = true;
                    cancelCount++;
                }
            };
        }

        boolean fireNext() {
            while (!pending.isEmpty()) {
                ScheduledTask st = pending.pollFirst();
                if (!st.cancelled) {
                    st.task.run();
                    return true;
                }
            }
            return false;
        }
    }

    @Test
    @DisplayName("连续 6 次 TRANSIENT：上界 random=1.0 [2000,4000,8000,16000,32000]，下界 random=0.0 减半，第 6 次直达失败终态")
    void sixConsecutiveTransients_exactBackoffAndJitterBounds() {
        runTransientLadder(1.0, List.of(2000L, 4000L, 8000L, 16000L, 32000L));
        runTransientLadder(0.0, List.of(1000L, 2000L, 4000L, 8000L, 16000L));
    }

    private void runTransientLadder(double randomSample, List<Long> expectedDelays) {
        FakeScheduler scheduler = new FakeScheduler();
        NotificationQueue queue = new NotificationQueue();
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        AtomicInteger invokeCount = new AtomicInteger(0);

        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(scheduler);
        mgr.setRandomSource(() -> randomSample);
        mgr.setNotificationQueue(queue);
        mgr.addTerminalEventListener(events::add);
        mgr.setResumeInvoker((key, msgs) -> {
            invokeCount.incrementAndGet();
            return StrandedAgentRetryManager.RetryDispatchResult.retryable(
                StrandedRetryClass.TRANSIENT, "config lock contention");
        });

        boolean accepted = mgr.enqueueAndDispatch(plainMsg("sess-a", "alice@team1", "hello"));
        assertThat(accepted).isTrue();
        while (scheduler.fireNext()) {
            // drain deterministically, 0 Thread.sleep
        }

        assertThat(invokeCount.get()).isEqualTo(6);
        assertThat(scheduler.delays).containsExactlyElementsOf(expectedDelays);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).reason())
            .isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.TRANSIENT_EXHAUSTED);
        assertThat(events.get(0).transientCount()).isEqualTo(6);
        assertThat(events.get(0).notificationEnqueued()).isTrue();

        List<NotificationQueue.QueueItem> notices = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER);
        assertThat(notices).hasSize(1);
        NotificationQueue.QueueItem notice = notices.get(0);
        assertThat(notice.sessionId()).isEqualTo("sess-a");
        assertThat(notice.mode()).isEqualTo(NotificationQueue.MODE_TASK_NOTIFICATION);
        assertThat(notice.isMeta()).isTrue();
        assertThat(NotificationQueue.isTeammateTerminationNotification(notice))
            .as("stranded 失败通知不得冒充受信 teammate_terminated").isFalse();
        assertThat(notice.value()).contains("<task-id>stranded_failed:alice@team1</task-id>");
        assertThat(notice.value()).doesNotContain("<summary>Background command ");
        assertThat(mgr.hasActiveState("sess-a", "alice@team1")).isFalse();
        assertThat(mgr.pendingCount("sess-a", "alice@team1")).isZero();
    }

    @Test
    @DisplayName("穿插 3×IN_PROGRESS + 3×STILL_STOPPING + 5×TRANSIENT + 第6次TRANSIENT：仅 TRANSIENT 耗配额，attempt>=6 封顶 60s/30s")
    void interleavedRetryClasses_onlyTransientConsumesQuota_andCap60s() {
        runInterleavedCap(1.0, List.of(
            2000L, 4000L, 8000L,          // 3 IN_PROGRESS (attempt 1..3)
            16000L, 32000L, 60000L,       // 3 STILL_STOPPING (attempt 4..6 -> capped 60000)
            60000L, 60000L, 60000L, 60000L, 60000L // 5 TRANSIENT (attempt 7..11 -> capped 60000)
        ));
        runInterleavedCap(0.0, List.of(
            1000L, 2000L, 4000L,
            8000L, 16000L, 30000L,
            30000L, 30000L, 30000L, 30000L, 30000L
        ));
    }

    private void runInterleavedCap(double randomSample, List<Long> expectedDelays) {
        FakeScheduler scheduler = new FakeScheduler();
        NotificationQueue queue = new NotificationQueue();
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        Deque<StrandedRetryClass> sequence = new ArrayDeque<>(List.of(
            StrandedRetryClass.IN_PROGRESS, StrandedRetryClass.IN_PROGRESS, StrandedRetryClass.IN_PROGRESS,
            StrandedRetryClass.STILL_STOPPING, StrandedRetryClass.STILL_STOPPING, StrandedRetryClass.STILL_STOPPING,
            StrandedRetryClass.TRANSIENT, StrandedRetryClass.TRANSIENT, StrandedRetryClass.TRANSIENT,
            StrandedRetryClass.TRANSIENT, StrandedRetryClass.TRANSIENT, StrandedRetryClass.TRANSIENT
        ));

        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(scheduler);
        mgr.setRandomSource(() -> randomSample);
        mgr.setNotificationQueue(queue);
        mgr.addTerminalEventListener(events::add);
        mgr.setResumeInvoker((key, msgs) ->
            StrandedAgentRetryManager.RetryDispatchResult.retryable(sequence.pollFirst(), "step"));

        mgr.enqueueAndDispatch(plainMsg("sess-inter", "bob@t1", "work"));
        while (scheduler.fireNext()) {
            // drain
        }

        assertThat(sequence).isEmpty();
        assertThat(scheduler.delays).containsExactlyElementsOf(expectedDelays);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).reason())
            .isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.TRANSIENT_EXHAUSTED);
        assertThat(events.get(0).attempt()).isEqualTo(12);
        assertThat(events.get(0).transientCount()).isEqualTo(6);
    }

    @Test
    @DisplayName("未知异常含 'timeout transient lock' 文案与 TERMINAL 均 0 重试；协议帧与 cron 拒入队")
    void unknownExceptionWithTransientMessage_zeroRetries_andRejectProtocolAndCron() {
        FakeScheduler scheduler = new FakeScheduler();
        NotificationQueue queue = new NotificationQueue();
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger(0);

        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(scheduler);
        mgr.setNotificationQueue(queue);
        mgr.addTerminalEventListener(events::add);
        mgr.setResumeInvoker((key, msgs) -> {
            calls.incrementAndGet();
            throw new RuntimeException("timeout transient lock busy retry please");
        });

        mgr.enqueueAndDispatch(plainMsg("sess-term", "charlie@t1", "hi"));
        assertThat(calls.get()).isEqualTo(1);
        assertThat(scheduler.delays).as("未知异常绝不按文案猜 TRANSIENT").isEmpty();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).reason())
            .isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.TERMINAL_FAILURE);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).hasSize(1);

        // 协议帧与 cron origin 永不接入
        assertThat(mgr.enqueueAndSchedule(
            plainMsg("sess-term", "charlie@t1",
                "{\"type\":\"shutdown_request\",\"requestId\":\"s1\",\"from\":\"team-lead\"}"),
            StrandedRetryClass.TRANSIENT, "should reject")).isFalse();
        assertThat(mgr.enqueueAndSchedule(
            new StrandedAgentRetryManager.StrandedMessage(
                "m-cron", "sess-term", "charlie@t1", "charlie", "t1", true,
                "cron", "scheduled task", null, "WORKLOAD_CRON", 1L),
            StrandedRetryClass.TRANSIENT, "should reject cron")).isFalse();
        assertThat(mgr.enqueueAndSchedule(
            plainMsg("sess-term", "charlie@t1", "normal"),
            StrandedRetryClass.TERMINAL, "terminal must reject")).isFalse();
    }

    @Test
    @DisplayName("唤醒前 StopMarkers 标记用户停止 → 0 次调 invoker，清队列并通知 leader；dispose 后旧回调 no-op")
    void stopMarkersAbortBeforeInvoke_andDisposeMakesOldCallbacksNoOp() {
        FakeScheduler scheduler = new FakeScheduler();
        NotificationQueue queue = new NotificationQueue();
        StopMarkers stopMarkers = new StopMarkers();
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        AtomicInteger invokeCount = new AtomicInteger(0);

        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(scheduler);
        mgr.setNotificationQueue(queue);
        mgr.setStopMarkers(stopMarkers);
        mgr.addTerminalEventListener(events::add);
        mgr.setResumeInvoker((key, msgs) -> {
            invokeCount.incrementAndGet();
            return StrandedAgentRetryManager.RetryDispatchResult.ok();
        });

        assertThat(mgr.enqueueAndSchedule(
            plainMsg("sess-stop", "dave@t1", "do not wake"),
            StrandedRetryClass.TRANSIENT, "lock")).isTrue();
        stopMarkers.markStopped("dave@t1");

        scheduler.fireNext();

        assertThat(invokeCount.get()).as("用户停止后唤醒复核必须拦截，0 次调用 invoker").isZero();
        assertThat(events).hasSize(1);
        assertThat(events.get(0).reason())
            .isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.STOPPED_BY_USER);
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).hasSize(1);

        // dispose 取消全部 timer，强制执行旧回调亦 no-op
        FakeScheduler.ScheduledTask captured;
        List<FakeScheduler.ScheduledTask> allScheduled = new ArrayList<>();
        mgr.setRetryScheduler((d, r) -> {
            FakeScheduler.ScheduledTask st = new FakeScheduler.ScheduledTask(d, r);
            allScheduled.add(st);
            return () -> st.cancelled = true;
        });
        assertThat(mgr.enqueueAndSchedule(
            plainMsg("sess-disp", "eve@t1", "hi"),
            StrandedRetryClass.IN_PROGRESS, "busy")).isTrue();
        captured = allScheduled.get(0);
        mgr.dispose();
        assertThat(captured.cancelled).isTrue();
        captured.task.run(); // force-run old callback
        assertThat(invokeCount.get()).isZero();
    }

    @Test
    @DisplayName("终态通知入队失败可观测计数（NotificationQueue 未注入时 notificationEnqueueFailureCount 递增）")
    void notificationEnqueueFailure_isObservable() {
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler(new FakeScheduler());
        mgr.setNotificationQueue(null);
        mgr.addTerminalEventListener(events::add);
        mgr.setResumeInvoker((k, m) -> StrandedAgentRetryManager.RetryDispatchResult.terminal("boom"));

        mgr.enqueueAndDispatch(plainMsg("sess-noq", "f@t1", "hi"));
        assertThat(mgr.notificationEnqueueFailureCount()).isEqualTo(1L);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).notificationEnqueued()).isFalse();
    }

    private static StrandedAgentRetryManager.StrandedMessage plainMsg(String owner, String agentId, String text) {
        int at = agentId.indexOf('@');
        String name = at > 0 ? agentId.substring(0, at) : agentId;
        String team = at > 0 ? agentId.substring(at + 1) : null;
        return new StrandedAgentRetryManager.StrandedMessage(
            null, owner, agentId, name, team, at > 0,
            "team-lead", text, "sum", "coordinator", 1000L);
    }
}
