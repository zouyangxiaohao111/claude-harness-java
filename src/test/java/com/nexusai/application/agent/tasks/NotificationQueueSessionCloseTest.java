package com.nexusai.application.agent.tasks;

import com.nexusai.common.SessionKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Fix-Lifecycle 附录 D · NotificationQueue 会话关闭栅栏与线性化")
class NotificationQueueSessionCloseTest {

    private static NotificationQueue.QueueItem taskNotif(String sessionId, String value) {
        return new NotificationQueue.QueueItem(
            value,
            NotificationQueue.MODE_TASK_NOTIFICATION,
            NotificationQueue.Priority.NEXT,
            null, null, true, null, false,
            new NotificationQueue.MessageOrigin("task-notification", null),
            sessionId, null, null);
    }

    @Test
    @DisplayName("closeSessionForTaskNotifications 原子移除本会话通知、登记关闭态并拒绝晚到入队（A/B 严格隔离）")
    void closeSession_atomicallyRemovesAndRejectsLateEnqueues_isolatedByOwner() {
        NotificationQueue queue = new NotificationQueue();
        String sessA = "sess-aaaaaaaa";
        String sessB = "sess-bbbbbbbb";

        assertThat(queue.tryEnqueuePendingNotification(taskNotif(sessA, "notif-A-1"))).isTrue();
        assertThat(queue.tryEnqueuePendingNotification(taskNotif(sessB, "notif-B-1"))).isTrue();
        assertThat(queue.size()).isEqualTo(2);

        List<NotificationQueue.QueueItem> removed = queue.closeSessionForTaskNotifications(sessA);
        assertThat(removed).hasSize(1);
        assertThat(removed.get(0).value()).isEqualTo("notif-A-1");
        assertThat(queue.isSessionClosedForTaskNotifications(sessA)).isTrue();
        assertThat(queue.isSessionClosedForTaskNotifications(sessB)).isFalse();

        // 晚到入队到已关闭会话 A 必须被原子拒绝（返回 false 且不进队列）
        assertThat(queue.tryEnqueuePendingNotification(taskNotif(sessA, "late-A"))).isFalse();
        // [Fix-Lifecycle B1] 禁止 deprecated SessionKeys 别名猜测：派生 UUID 与 8 位裸 hex 均视为不同 owner，绝不串关闭
        String derivedUuidA = SessionKeys.canonicalUuid(sessA).toString();
        assertThat(queue.isSessionClosedForTaskNotifications(derivedUuidA)).isFalse();
        assertThat(queue.isSessionClosedForTaskNotifications("aaaaaaaa")).isFalse();

        // 会话 B 完全不受影响
        assertThat(queue.tryEnqueuePendingNotification(taskNotif(sessB, "notif-B-2"))).isTrue();
        assertThat(queue.size()).isEqualTo(2);
        List<NotificationQueue.QueueItem> drainedB = queue.drainForQuery(true, null, sessB);
        assertThat(drainedB).extracting(NotificationQueue.QueueItem::value)
            .containsExactly("notif-B-1", "notif-B-2");

        // 独立验证 deadbeef vs sess-deadbeef 不串关闭、不串删
        NotificationQueue hexQueue = new NotificationQueue();
        assertThat(hexQueue.tryEnqueuePendingNotification(taskNotif("deadbeef", "bare-hex"))).isTrue();
        assertThat(hexQueue.closeSessionForTaskNotifications("sess-deadbeef")).isEmpty();
        assertThat(hexQueue.isSessionClosedForTaskNotifications("deadbeef")).isFalse();
        assertThat(hexQueue.drainForQuery(true, null, "deadbeef")).hasSize(1);
    }

    @Test
    @DisplayName("在飞 dispatch 租约与 closeSession 严格线性化：关闭前登记触发取消，关闭后登记返回 null")
    void activeDispatchLease_linearizesWithCloseSession() throws Exception {
        NotificationQueue queue = new NotificationQueue();
        String sessA = "sess-cccccccc";
        AtomicInteger cancelCount = new AtomicInteger();

        AutoCloseable lease = queue.registerActiveTaskNotificationDispatch(sessA, cancelCount::incrementAndGet);
        assertThat(lease).isNotNull();

        queue.closeSessionForTaskNotifications(sessA);
        assertThat(cancelCount.get()).as("已登记在飞回调必须被关闭动作同步触发一次").isEqualTo(1);
        lease.close();

        // 关闭后再尝试登记在飞租约必须返回 null（绝不启动）
        AutoCloseable afterClose = queue.registerActiveTaskNotificationDispatch(sessA, cancelCount::incrementAndGet);
        assertThat(afterClose).isNull();
        assertThat(cancelCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("非法 ownerSessionId（null / 空白 / NO_SESSION）不得构造受信通知或污染关闭表")
    void invalidOwnerSessionId_rejected() {
        NotificationQueue queue = new NotificationQueue();
        assertThat(NotificationQueue.createTrustedTeammateTerminatedItem(null, "t", "a@t", "a", "bye")).isNull();
        assertThat(NotificationQueue.createTrustedTeammateTerminatedItem("  ", "t", "a@t", "a", "bye")).isNull();
        assertThat(NotificationQueue.createTrustedTeammateTerminatedItem(SessionKeys.NO_SESSION, "t", "a@t", "a", "bye")).isNull();
        assertThat(queue.closeSessionForTaskNotifications(SessionKeys.NO_SESSION)).isEmpty();
        assertThat(queue.isSessionClosedForTaskNotifications(SessionKeys.NO_SESSION)).isFalse();
    }

    @Test
    @DisplayName("[Fix-Recovery-Close BLOCKER-1] closeSession 释放 NQ monitor 后再执行回调：可重入 NQ、单回调异常不跳过余者、ownerB 不受阻塞")
    void closeSession_executesCallbacksOutsideMonitor_allowsReentrancy_isolatesExceptionsAndOwnerB() throws Exception {
        NotificationQueue queue = new NotificationQueue();
        String sessA = "sess-a-close-lockfree";
        String sessB = "sess-b-unaffected";

        AtomicBoolean heldLockInCb1 = new AtomicBoolean(true);
        AtomicBoolean heldLockInCb2 = new AtomicBoolean(true);
        AtomicBoolean reentrantClosedVisible = new AtomicBoolean(false);
        AtomicBoolean reentrantEnqueueRejected = new AtomicBoolean(false);
        AtomicBoolean reentrantRegisterNull = new AtomicBoolean(false);
        AtomicInteger completedCallbacks = new AtomicInteger(0);
        CountDownLatch cb2Entered = new CountDownLatch(1);
        CountDownLatch allowCb2Exit = new CountDownLatch(1);

        AutoCloseable lease1 = queue.registerActiveTaskNotificationDispatch(sessA, () -> {
            heldLockInCb1.set(Thread.holdsLock(queue));
            reentrantClosedVisible.set(queue.isSessionClosedForTaskNotifications(sessA));
            reentrantEnqueueRejected.set(!queue.tryEnqueuePendingNotification(taskNotif(sessA, "reentrant-A")));
            reentrantRegisterNull.set(queue.registerActiveTaskNotificationDispatch(sessA, () -> {}) == null);
            completedCallbacks.incrementAndGet();
            throw new RuntimeException("simulated-callback-1-failure");
        });
        AutoCloseable lease2 = queue.registerActiveTaskNotificationDispatch(sessA, () -> {
            heldLockInCb2.set(Thread.holdsLock(queue));
            cb2Entered.countDown();
            try {
                allowCb2Exit.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            completedCallbacks.incrementAndGet();
        });
        AutoCloseable lease3 = queue.registerActiveTaskNotificationDispatch(sessA, completedCallbacks::incrementAndGet);
        AtomicInteger ownerBCancelCount = new AtomicInteger(0);
        AutoCloseable leaseB = queue.registerActiveTaskNotificationDispatch(sessB, ownerBCancelCount::incrementAndGet);
        assertThat(lease1).isNotNull();
        assertThat(lease2).isNotNull();
        assertThat(lease3).isNotNull();
        assertThat(leaseB).isNotNull();

        AtomicReference<Throwable> closeErr = new AtomicReference<>();
        Thread closeThread = new Thread(() -> {
            try {
                queue.closeSessionForTaskNotifications(sessA);
            } catch (Throwable t) {
                closeErr.set(t);
            }
        }, "nq-close-sessA");
        closeThread.start();

        assertThat(cb2Entered.await(3, TimeUnit.SECONDS))
            .as("回调 2 必须被执行（即使回调 1 抛出异常也不得跳过）").isTrue();

        // 当 sessA 回调阻塞执行期间，ownerB 操作 NQ 绝不得被 sessA 回调阻塞（证明 NQ monitor 已释放）
        AtomicBoolean ownerBEnqueuedWhileCb2Blocked = new AtomicBoolean(false);
        Thread ownerBThread = new Thread(() -> {
            boolean ok = queue.tryEnqueuePendingNotification(taskNotif(sessB, "notif-B-concurrent"));
            ownerBEnqueuedWhileCb2Blocked.set(ok && !queue.isSessionClosedForTaskNotifications(sessB));
        }, "nq-ownerB-concurrent");
        ownerBThread.start();
        ownerBThread.join(2000);
        assertThat(ownerBThread.isAlive())
            .as("ownerB 线程在 sessA 回调执行期间绝不得因 NQ monitor 被阻塞").isFalse();
        assertThat(ownerBEnqueuedWhileCb2Blocked.get()).isTrue();

        allowCb2Exit.countDown();
        closeThread.join(3000);
        assertThat(closeThread.isAlive()).isFalse();
        assertThat(closeErr.get()).isNull();

        assertThat(heldLockInCb1.get()).as("回调 1 执行时绝不得持有 NotificationQueue.this 监视器").isFalse();
        assertThat(heldLockInCb2.get()).as("回调 2 执行时绝不得持有 NotificationQueue.this 监视器").isFalse();
        assertThat(reentrantClosedVisible.get()).as("回调内重入查询必须可见关闭栅栏").isTrue();
        assertThat(reentrantEnqueueRejected.get()).as("回调内重入入队到已关闭会话必须被原子拒绝").isTrue();
        assertThat(reentrantRegisterNull.get()).as("回调内重入注册必须返回 null").isTrue();
        assertThat(completedCallbacks.get()).as("全部 3 条回调均须执行完毕，单回调异常不可跳过余者").isEqualTo(3);
        assertThat(ownerBCancelCount.get()).as("ownerB 取消回调绝不得被 ownerA 关闭误触发").isZero();

        // 幂等重复关闭不得重跑回调
        queue.closeSessionForTaskNotifications(sessA);
        assertThat(completedCallbacks.get()).isEqualTo(3);

        lease1.close();
        lease2.close();
        lease3.close();
        leaseB.close();
    }
}
