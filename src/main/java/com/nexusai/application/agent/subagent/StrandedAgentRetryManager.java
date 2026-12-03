package com.nexusai.application.agent.subagent;

import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeammateMailbox;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Stranded pending 普通消息按 {@code (ownerSessionId, agentId)} 隔离的重试状态机
 * （对齐 CC 2.1.334 {@code Cpn=5 / Gl=2000 / jl=60000 / kCi / qur}，适配 JVM 多会话）。
 *
 * <p>核心契约：
 * <ul>
 *   <li>仅 {@link StrandedRetryClass#IN_PROGRESS} / {@link StrandedRetryClass#STILL_STOPPING} /
 *       {@link StrandedRetryClass#TRANSIENT} 可重试；</li>
 *   <li>仅 {@link StrandedRetryClass#TRANSIENT} 消耗 5 次上限（第 6 次直达失败终态）；
 *       {@code IN_PROGRESS}/{@code STILL_STOPPING} 与队列本身不自设魔数硬上限，受关闭/取消/用户停止/终态四门约束；</li>
 *   <li>每次重试均重新走当前 owner / 停止 / 权限 / 历史 / 配额门，绝不缓存旧许可绕门；</li>
 *   <li>P2 settling 竞态按 {@code mailboxMsgId} 1 对 1 校验与核销，零双投；</li>
 *   <li>在途 cancel 仅使用本地 {@link RetryTerminationReason#CANCELLED_IN_FLIGHT}，不改动全局任务状态枚举；</li>
 *   <li>失败终态通知走普通 {@link NotificationQueue.QueueItem}（{@code trustedNotificationToken == null}）
 *       并调用 {@link NotificationQueue#tryEnqueuePendingNotification}。</li>
 * </ul>
 */
@Component
public class StrandedAgentRetryManager {

    private static final Logger log = LoggerFactory.getLogger(StrandedAgentRetryManager.class);

    /** CC 2.1.334 {@code Cpn = 5}（仅 TRANSIENT 消耗）。 */
    public static final int MAX_TRANSIENT_RETRIES = 5;
    /** CC 2.1.334 {@code Gl = 2000}。 */
    public static final long BASE_DELAY_MS = 2_000L;
    /** CC 2.1.334 {@code jl = 60000}。 */
    public static final long MAX_DELAY_MS = 60_000L;
    public static final String STRANDED_FAILED_PREFIX = "stranded_failed:";

    private static final Set<String> RESUMABLE_PERMISSION_MODES =
        Set.of("default", "acceptEdits", "plan", "dontAsk", "auto");

    public record SessionAgentKey(String ownerSessionId, String agentId) {}

    /** 纯本地重试终结原因枚举（严禁新增/修改全局 BackgroundTaskStatus）。 */
    public enum RetryTerminationReason {
        DELIVERED,
        ALREADY_CONSUMED,
        TERMINAL_FAILURE,
        TRANSIENT_EXHAUSTED,
        STOPPED_BY_USER,
        CANCELLED_IN_FLIGHT,
        SESSION_CLOSED,
        CANCELLED_BY_CALLER,
        DISPOSED
    }

    public record RetryTerminalEvent(
        RetryTerminationReason reason,
        String ownerSessionId,
        String agentId,
        int attempt,
        int transientCount,
        int undeliveredCount,
        String detail,
        boolean notificationEnqueued
    ) {}

    public record StrandedMessage(
        String id,
        String ownerSessionId,
        String agentId,
        String agentName,
        String teamName,
        boolean teammate,
        String from,
        String text,
        String summary,
        String origin,
        long enqueuedAtMs,
        String mailboxMsgId,
        boolean alreadyPersistedInTranscript,
        String initiatorAgentId
    ) {
        public StrandedMessage(
                String id, String ownerSessionId, String agentId, String agentName,
                String teamName, boolean teammate, String from, String text,
                String summary, String origin, long enqueuedAtMs) {
            this(id, ownerSessionId, agentId, agentName, teamName, teammate,
                from, text, summary, origin, enqueuedAtMs, null, false, null);
        }
    }

    public record RetryDispatchResult(
        boolean delivered,
        StrandedRetryClass retryClass,
        String detail,
        boolean reconcileMailboxIds,
        String spawnedTaskId,
        boolean alreadyConsumed,
        Runnable cancelOwnedLaunch
    ) {
        public RetryDispatchResult(boolean delivered, StrandedRetryClass retryClass, String detail) {
            this(delivered, retryClass, detail, delivered, null, false, null);
        }

        public RetryDispatchResult(boolean delivered, StrandedRetryClass retryClass, String detail,
                                   boolean reconcileMailboxIds) {
            this(delivered, retryClass, detail, reconcileMailboxIds, null, false, null);
        }

        public RetryDispatchResult(boolean delivered, StrandedRetryClass retryClass, String detail,
                                   boolean reconcileMailboxIds, String spawnedTaskId, boolean alreadyConsumed) {
            this(delivered, retryClass, detail, reconcileMailboxIds, spawnedTaskId, alreadyConsumed, null);
        }

        public static RetryDispatchResult ok() {
            return new RetryDispatchResult(true, null, null, true, null, false, null);
        }

        /** 已通过新拉起实例交付，透传本次唯一 taskId 并在启动前已完成原子所有权接管（不再做返回后补删）。 */
        public static RetryDispatchResult okWithTaskId(String spawnedTaskId, boolean reconcileMailboxIds) {
            return new RetryDispatchResult(true, null, null, reconcileMailboxIds, spawnedTaskId, false, null);
        }

        /**
         * [Fix-Recovery-Close BLOCKER-2] 已通过新拉起/续跑实例交付，透传真实 taskId 与本次注册的
         * 精确取消所有权回调（在途取消时按 owner + 真实 taskId + controller 引用清理，不误杀后续同 id 新注册）。
         */
        public static RetryDispatchResult okWithOwnedTask(
                String spawnedTaskId, boolean reconcileMailboxIds, Runnable cancelOwnedLaunch) {
            return new RetryDispatchResult(
                true, null, null, reconcileMailboxIds, spawnedTaskId, false, cancelOwnedLaunch);
        }

        /** 全部待投递 settling 消息在重拉启动前已被原循环消费，无需启动新实例。 */
        public static RetryDispatchResult okAlreadyConsumed() {
            return new RetryDispatchResult(true, null,
                "all settling mailbox messages already consumed before relaunch", false, null, true, null);
        }

        /** 已由活体目标通过既有邮箱消费/接收，无需将 mailboxMsgId 标为已读以免吞掉活体待读项。 */
        public static RetryDispatchResult okWithoutMailboxReconcile() {
            return new RetryDispatchResult(true, null, null, false, null, false, null);
        }

        public static RetryDispatchResult retryable(StrandedRetryClass retryClass, String detail) {
            if (retryClass == null || !retryClass.isRetryable()) {
                throw new IllegalArgumentException("retryClass must be retryable: " + retryClass);
            }
            return new RetryDispatchResult(false, retryClass, detail, false, null, false, null);
        }

        public static RetryDispatchResult terminal(String detail) {
            return new RetryDispatchResult(false, StrandedRetryClass.TERMINAL, detail, false, null, false, null);
        }
    }

    @FunctionalInterface
    public interface Cancelable {
        void cancel();
    }

    @FunctionalInterface
    public interface RetryScheduler {
        Cancelable schedule(long delayMs, Runnable task);
    }

    @FunctionalInterface
    public interface ResumeInvoker {
        RetryDispatchResult invoke(SessionAgentKey key, List<StrandedMessage> messages);
    }

    @FunctionalInterface
    public interface TerminalEventListener {
        void onTerminal(RetryTerminalEvent event);
    }

    private static final class RetryState {
        int attempt;
        int transientCount;
        Cancelable timer;
        boolean inFlight;
        boolean cancelRequested;
        String cancelDetail;
        boolean sessionClosedCancel;
    }

    /** CC 2.1.334 {@code kCi(e, n)}: {@code r = min(60000, 2000 * 2^max(0, e-1)); round(r/2 + n*r/2)}。 */
    public static long computeDelayMs(int attempt, double randomSample) {
        int exp = Math.min(Math.max(0, attempt - 1), 30);
        long raw = Math.min(MAX_DELAY_MS, BASE_DELAY_MS * (1L << exp));
        double clamped = Math.max(0.0, Math.min(1.0, randomSample));
        return Math.round(raw / 2.0 + clamped * (raw / 2.0));
    }

    private final ConcurrentHashMap<SessionAgentKey, Deque<StrandedMessage>> strandedQueues =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SessionAgentKey, RetryState> retryStates =
        new ConcurrentHashMap<>();
    private final Set<String> cancelledSessions = ConcurrentHashMap.newKeySet();
    private final List<TerminalEventListener> terminalListeners = new CopyOnWriteArrayList<>();
    private final AtomicLong notificationEnqueueFailures = new AtomicLong(0L);

    private volatile boolean disposed = false;
    private volatile ScheduledExecutorService defaultExecutor;
    private volatile RetryScheduler retryScheduler;
    private volatile ResumeInvoker resumeInvokerOverride;
    private volatile DoubleSupplier randomSource = () -> ThreadLocalRandom.current().nextDouble();
    private volatile LongSupplier clockMs = System::currentTimeMillis;
    private volatile Function<String, Path> sessionDirResolver = ResumeService::resolveSessionDir;

    @Autowired(required = false)
    private NotificationQueue notificationQueue;

    @Autowired(required = false)
    private StopMarkers stopMarkers;

    @Autowired(required = false)
    private ResumeQuota resumeQuota;

    @Autowired(required = false)
    @Lazy
    private TeamHelpers teamHelpers;

    @Autowired(required = false)
    @Lazy
    private SpawnInProcess spawnInProcess;

    @Autowired(required = false)
    @Lazy
    private TeammateRelauncher teammateRelauncher;

    @Autowired(required = false)
    @Lazy
    private AgentNameRegistry agentNameRegistry;

    @Autowired(required = false)
    @Lazy
    private BackgroundTaskRunner backgroundTaskRunner;

    @Autowired(required = false)
    private ObjectProvider<ResumeService> resumeServiceProvider;

    public StrandedAgentRetryManager() {
        this.retryScheduler = this::scheduleWithDefaultExecutor;
    }

    public void setRetryScheduler(RetryScheduler scheduler) {
        this.retryScheduler = scheduler != null ? scheduler : this::scheduleWithDefaultExecutor;
    }

    public void setResumeInvoker(ResumeInvoker invoker) {
        this.resumeInvokerOverride = invoker;
    }

    public void setRandomSource(DoubleSupplier randomSource) {
        this.randomSource = randomSource != null
            ? randomSource : () -> ThreadLocalRandom.current().nextDouble();
    }

    public void setClockMs(LongSupplier clockMs) {
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    public void setSessionDirResolver(Function<String, Path> resolver) {
        this.sessionDirResolver = resolver != null ? resolver : ResumeService::resolveSessionDir;
    }

    public void setNotificationQueue(NotificationQueue notificationQueue) {
        this.notificationQueue = notificationQueue;
    }

    public void setStopMarkers(StopMarkers stopMarkers) {
        this.stopMarkers = stopMarkers;
    }

    public void setResumeQuota(ResumeQuota resumeQuota) {
        this.resumeQuota = resumeQuota;
    }

    public void setTeamHelpers(TeamHelpers teamHelpers) {
        this.teamHelpers = teamHelpers;
    }

    public void setSpawnInProcess(SpawnInProcess spawnInProcess) {
        this.spawnInProcess = spawnInProcess;
    }

    public void setTeammateRelauncher(TeammateRelauncher teammateRelauncher) {
        this.teammateRelauncher = teammateRelauncher;
    }

    public void setAgentNameRegistry(AgentNameRegistry agentNameRegistry) {
        this.agentNameRegistry = agentNameRegistry;
    }

    public void setBackgroundTaskRunner(BackgroundTaskRunner backgroundTaskRunner) {
        this.backgroundTaskRunner = backgroundTaskRunner;
    }

    public void setResumeServiceProvider(ObjectProvider<ResumeService> provider) {
        this.resumeServiceProvider = provider;
    }

    public void addTerminalEventListener(TerminalEventListener listener) {
        if (listener != null) {
            terminalListeners.add(listener);
        }
    }

    public void removeTerminalEventListener(TerminalEventListener listener) {
        if (listener != null) {
            terminalListeners.remove(listener);
        }
    }

    public long notificationEnqueueFailureCount() {
        return notificationEnqueueFailures.get();
    }

    public int pendingCount(String rawOwnerSessionId, String agentId) {
        String owner = NotificationQueue.canonicalOwnerSessionKey(rawOwnerSessionId);
        if (owner == null || agentId == null) {
            return 0;
        }
        Deque<StrandedMessage> q = strandedQueues.get(new SessionAgentKey(owner, agentId));
        if (q == null) {
            return 0;
        }
        synchronized (q) {
            return q.size();
        }
    }

    public boolean hasActiveState(String rawOwnerSessionId, String agentId) {
        String owner = NotificationQueue.canonicalOwnerSessionKey(rawOwnerSessionId);
        if (owner == null || agentId == null) {
            return false;
        }
        return retryStates.containsKey(new SessionAgentKey(owner, agentId));
    }

    /**
     * 入队普通消息并按首次已得 typed 可重试分类排程下一次重试（适用于调用方已完成首次尝试或 settling 竞态）。
     *
     * @return true = 已安全寄存并排程（或并入已有在途/待触发重试）；false = 拒收（非法参数/协议帧/cron/会话已关/TERMINAL/disposed）
     */
    public boolean enqueueAndSchedule(StrandedMessage rawMessage, StrandedRetryClass initialFailureClass,
                                      String initialDetail) {
        if (initialFailureClass == null || !initialFailureClass.isRetryable()) {
            return false;
        }
        StrandedMessage message = validateAndNormalize(rawMessage);
        if (message == null) {
            return false;
        }
        SessionAgentKey key = new SessionAgentKey(message.ownerSessionId(), message.agentId());
        RetryState state = retryStates.computeIfAbsent(key, k -> new RetryState());
        RetryTerminalEvent exhaustedEvent = null;
        synchronized (state) {
            if (disposed || state.cancelRequested
                    || cancelledSessions.contains(key.ownerSessionId())
                    || isSessionClosed(key.ownerSessionId())) {
                retryStates.remove(key, state);
                return false;
            }
            Deque<StrandedMessage> q = strandedQueues.computeIfAbsent(key, k -> new ArrayDeque<>());
            synchronized (q) {
                q.addLast(message);
            }
            // 若已在途或已有未触发 timer，仅追加消息进 FIFO 队列，避免重复排程或提前消耗计数
            if (state.inFlight || state.timer != null) {
                return true;
            }
            state.attempt++;
            if (initialFailureClass == StrandedRetryClass.TRANSIENT) {
                state.transientCount++;
            }
            if (state.transientCount > MAX_TRANSIENT_RETRIES) {
                exhaustedEvent = finishTerminalLocked(key, state, RetryTerminationReason.TRANSIENT_EXHAUSTED,
                    "still failing after " + MAX_TRANSIENT_RETRIES + " transient retries", true);
            } else {
                long delayMs = computeDelayMs(state.attempt, randomSource.getAsDouble());
                scheduleTimerLocked(key, state, delayMs);
                log.info("[StrandedRetry] 已排程恢复重试: owner={} agentId={} class={} attempt={} "
                        + "transientCount={} delayMs={} detail={}",
                    key.ownerSessionId(), key.agentId(), initialFailureClass, state.attempt,
                    state.transientCount, delayMs, initialDetail);
                return true;
            }
        }
        if (exhaustedEvent != null) {
            emitTerminalEvent(exhaustedEvent);
        }
        return true;
    }

    /**
     * 入队普通消息并立即同步执行首次派发（失败若可重试则按 CC 退避排程 timer；TERMINAL 直达终态）。
     */
    public boolean enqueueAndDispatch(StrandedMessage rawMessage) {
        StrandedMessage message = validateAndNormalize(rawMessage);
        if (message == null) {
            return false;
        }
        SessionAgentKey key = new SessionAgentKey(message.ownerSessionId(), message.agentId());
        RetryState state = retryStates.computeIfAbsent(key, k -> new RetryState());
        synchronized (state) {
            if (disposed || state.cancelRequested
                    || cancelledSessions.contains(key.ownerSessionId())
                    || isSessionClosed(key.ownerSessionId())) {
                retryStates.remove(key, state);
                return false;
            }
            Deque<StrandedMessage> q = strandedQueues.computeIfAbsent(key, k -> new ArrayDeque<>());
            synchronized (q) {
                q.addLast(message);
            }
            if (state.inFlight || state.timer != null) {
                return true;
            }
        }
        executeAttempt(key, state);
        return true;
    }

    /**
     * 取消指定 owner 会话的全部待触发 timer、队列与在途重试（100% owner 隔离，绝不影响其他会话）。
     */
    public void cancelSession(String rawOwnerSessionId) {
        String owner = NotificationQueue.canonicalOwnerSessionKey(rawOwnerSessionId);
        if (owner == null) {
            return;
        }
        cancelledSessions.add(owner);
        List<Map.Entry<SessionAgentKey, RetryState>> matchingStates = new ArrayList<>();
        for (Map.Entry<SessionAgentKey, RetryState> entry : retryStates.entrySet()) {
            if (NotificationQueue.matchesOwnerSession(entry.getKey().ownerSessionId(), owner)) {
                matchingStates.add(entry);
            }
        }
        for (Map.Entry<SessionAgentKey, RetryState> entry : matchingStates) {
            SessionAgentKey key = entry.getKey();
            RetryState state = entry.getValue();
            int removedCount = clearQueueReturningCount(key);
            RetryTerminalEvent toEmit = null;
            synchronized (state) {
                cancelTimerLocked(state);
                state.cancelRequested = true;
                state.sessionClosedCancel = true;
                if (!state.inFlight) {
                    retryStates.remove(key, state);
                    toEmit = new RetryTerminalEvent(
                        RetryTerminationReason.SESSION_CLOSED,
                        key.ownerSessionId(), key.agentId(),
                        state.attempt, state.transientCount, removedCount,
                        "session deleted/closed", false);
                }
            }
            if (toEmit != null) {
                emitTerminalEvent(toEmit);
            }
        }
        // 清扫无 RetryState 的残留队列项
        for (SessionAgentKey key : new ArrayList<>(strandedQueues.keySet())) {
            if (NotificationQueue.matchesOwnerSession(key.ownerSessionId(), owner)) {
                strandedQueues.remove(key);
            }
        }
    }

    /**
     * 取消单个 {@code (ownerSessionId, agentId)} 的重试；若会话未关且 {@code terminalReason != null}
     * 且有未送达消息，向原 owner 发单条普通失败通知。
     */
    public void cancelAgent(String rawOwnerSessionId, String agentId, String terminalReason) {
        String owner = NotificationQueue.canonicalOwnerSessionKey(rawOwnerSessionId);
        if (owner == null || agentId == null || agentId.isBlank()) {
            return;
        }
        SessionAgentKey key = new SessionAgentKey(owner, agentId);
        RetryState state = retryStates.get(key);
        if (state == null) {
            List<StrandedMessage> leftover = drainAllFromQueue(key);
            if (!leftover.isEmpty() && terminalReason != null && !isSessionClosedOrCancelled(owner)) {
                boolean sent = enqueueTerminalFailureNotification(key, leftover, terminalReason);
                emitTerminalEvent(new RetryTerminalEvent(
                    RetryTerminationReason.CANCELLED_BY_CALLER,
                    owner, agentId, 0, 0, leftover.size(), terminalReason, sent));
            }
            return;
        }
        RetryTerminalEvent toEmit = null;
        synchronized (state) {
            cancelTimerLocked(state);
            state.cancelRequested = true;
            state.cancelDetail = terminalReason;
            if (!state.inFlight) {
                List<StrandedMessage> leftover = drainAllFromQueue(key);
                retryStates.remove(key, state);
                boolean sent = false;
                if (terminalReason != null && !leftover.isEmpty() && !isSessionClosedOrCancelled(owner)) {
                    sent = enqueueTerminalFailureNotification(key, leftover, terminalReason);
                }
                toEmit = new RetryTerminalEvent(
                    RetryTerminationReason.CANCELLED_BY_CALLER,
                    owner, agentId, state.attempt, state.transientCount,
                    leftover.size(), terminalReason, sent);
            }
        }
        if (toEmit != null) {
            emitTerminalEvent(toEmit);
        }
    }

    @PreDestroy
    public void dispose() {
        disposed = true;
        for (Map.Entry<SessionAgentKey, RetryState> entry : new ArrayList<>(retryStates.entrySet())) {
            SessionAgentKey key = entry.getKey();
            RetryState state = entry.getValue();
            int removed = clearQueueReturningCount(key);
            RetryTerminalEvent toEmit = null;
            synchronized (state) {
                cancelTimerLocked(state);
                state.cancelRequested = true;
                state.sessionClosedCancel = true;
                if (!state.inFlight) {
                    retryStates.remove(key, state);
                    toEmit = new RetryTerminalEvent(
                        RetryTerminationReason.DISPOSED,
                        key.ownerSessionId(), key.agentId(),
                        state.attempt, state.transientCount, removed,
                        "manager disposed", false);
                }
            }
            if (toEmit != null) {
                emitTerminalEvent(toEmit);
            }
        }
        strandedQueues.clear();
        ScheduledExecutorService exec = defaultExecutor;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    private StrandedMessage validateAndNormalize(StrandedMessage msg) {
        if (disposed || msg == null || msg.text() == null) {
            return null;
        }
        String canonicalOwner = NotificationQueue.canonicalOwnerSessionKey(msg.ownerSessionId());
        if (canonicalOwner == null) {
            return null;
        }
        if (msg.agentId() == null || msg.agentId().isBlank()) {
            return null;
        }
        if (cancelledSessions.contains(canonicalOwner) || isSessionClosed(canonicalOwner)) {
            return null;
        }
        // 严格拒绝结构化协议帧与 cron workload
        if (TeammateMailbox.isStructuredProtocolMessage(msg.text())) {
            return null;
        }
        if ("cron".equalsIgnoreCase(msg.origin()) || "WORKLOAD_CRON".equalsIgnoreCase(msg.origin())) {
            return null;
        }
        String id = (msg.id() != null && !msg.id().isBlank()) ? msg.id() : UUID.randomUUID().toString();
        long ts = msg.enqueuedAtMs() > 0L ? msg.enqueuedAtMs() : clockMs.getAsLong();
        return new StrandedMessage(
            id, canonicalOwner, msg.agentId().trim(),
            (msg.agentName() != null && !msg.agentName().isBlank()) ? msg.agentName().trim() : msg.agentId().trim(),
            msg.teamName(), msg.teammate(),
            (msg.from() != null && !msg.from().isBlank()) ? msg.from() : "team-lead",
            msg.text(), msg.summary(), msg.origin(), ts,
            msg.mailboxMsgId(), msg.alreadyPersistedInTranscript(), msg.initiatorAgentId());
    }

    private void onTimerFired(SessionAgentKey key, RetryState expectedState) {
        executeAttempt(key, expectedState);
    }

    private void executeAttempt(SessionAgentKey key, RetryState state) {
        List<StrandedMessage> snapshot;
        synchronized (state) {
            if (retryStates.get(key) != state) {
                return;
            }
            if (disposed || state.cancelRequested || isSessionClosedOrCancelled(key.ownerSessionId())) {
                cancelTimerLocked(state);
                int removed = clearQueueReturningCount(key);
                retryStates.remove(key, state);
                RetryTerminationReason reason = disposed
                    ? RetryTerminationReason.DISPOSED
                    : RetryTerminationReason.SESSION_CLOSED;
                emitTerminalEvent(new RetryTerminalEvent(
                    reason, key.ownerSessionId(), key.agentId(),
                    state.attempt, state.transientCount, removed,
                    "aborted before retry dispatch", false));
                return;
            }
            if (state.inFlight) {
                return;
            }
            snapshot = snapshotQueue(key);
            if (snapshot.isEmpty()) {
                cancelTimerLocked(state);
                retryStates.remove(key, state);
                return;
            }
            state.timer = null;
            state.inFlight = true;
        }

        // ── 锁外执行前置复核与 ResumeInvoker（不阻塞并发 cancelSession）──
        List<StrandedMessage> activeMessages = filterAlreadyConsumedMailboxMessages(key, snapshot);
        if (activeMessages.isEmpty()) {
            RetryTerminalEvent toEmit = null;
            synchronized (state) {
                state.inFlight = false;
                removeMessagesById(key, snapshot);
                if (state.cancelRequested || disposed || isSessionClosedOrCancelled(key.ownerSessionId())) {
                    retryStates.remove(key, state);
                    strandedQueues.remove(key);
                    toEmit = new RetryTerminalEvent(
                        state.cancelRequested ? RetryTerminationReason.CANCELLED_IN_FLIGHT
                            : RetryTerminationReason.SESSION_CLOSED,
                        key.ownerSessionId(), key.agentId(),
                        state.attempt, state.transientCount, 0,
                        "cancelled while verifying consumption", false);
                } else if (isQueueEmpty(key)) {
                    retryStates.remove(key, state);
                    strandedQueues.remove(key);
                    toEmit = new RetryTerminalEvent(
                        RetryTerminationReason.ALREADY_CONSUMED,
                        key.ownerSessionId(), key.agentId(),
                        state.attempt, state.transientCount, 0,
                        "all settling mailbox messages already consumed by previous loop", false);
                } else {
                    state.attempt = 0;
                    state.transientCount = 0;
                    scheduleTimerLocked(key, state, computeDelayMs(1, randomSource.getAsDouble()));
                }
            }
            if (toEmit != null) {
                emitTerminalEvent(toEmit);
            }
            return;
        }

        // 每次重试前实时复核 stoppedByUser（绝不复活用户停止的成员，绝不复用旧许可）
        StrandedMessage sample = activeMessages.get(0);
        if (isStoppedByUserNow(key.ownerSessionId(), key.agentId(), sample.agentName(),
                sample.teamName(), sample.teammate())) {
            RetryTerminalEvent toEmit;
            synchronized (state) {
                state.inFlight = false;
                if (state.cancelRequested || disposed || isSessionClosedOrCancelled(key.ownerSessionId())) {
                    int removed = clearQueueReturningCount(key);
                    retryStates.remove(key, state);
                    toEmit = new RetryTerminalEvent(
                        state.cancelRequested ? RetryTerminationReason.CANCELLED_IN_FLIGHT
                            : RetryTerminationReason.SESSION_CLOSED,
                        key.ownerSessionId(), key.agentId(),
                        state.attempt, state.transientCount, removed,
                        "cancelled during stop check", false);
                } else {
                    toEmit = finishTerminalLocked(key, state, RetryTerminationReason.STOPPED_BY_USER,
                        "agent was stopped by the user; delivery cancelled", true);
                }
            }
            emitTerminalEvent(toEmit);
            return;
        }

        RetryDispatchResult result;
        try {
            ResumeInvoker invoker = resumeInvokerOverride != null
                ? resumeInvokerOverride : this::defaultInvoke;
            result = invoker.invoke(key, activeMessages);
            if (result == null) {
                result = RetryDispatchResult.terminal("resume invoker returned null");
            }
        } catch (ResumeErrorCode.ResumeException re) {
            StrandedRetryClass rc = re.errorCode() != null
                ? re.errorCode().retryClass() : StrandedRetryClass.TERMINAL;
            result = rc.isRetryable()
                ? RetryDispatchResult.retryable(rc, re.getMessage())
                : RetryDispatchResult.terminal(re.getMessage());
        } catch (Throwable t) {
            // 严禁按异常文案猜测 TRANSIENT！未知未分类异常一律 TERMINAL。
            result = RetryDispatchResult.terminal(
                t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }

        RetryTerminalEvent eventToEmit = null;
        String taskIdToCleanupOnCancel = null;
        Runnable ownedCancelToRun = null;
        synchronized (state) {
            state.inFlight = false;
            if (state.cancelRequested || disposed || isSessionClosedOrCancelled(key.ownerSessionId())) {
                if (result.delivered()) {
                    if (result.cancelOwnedLaunch() != null) {
                        ownedCancelToRun = result.cancelOwnedLaunch();
                    }
                    if (result.spawnedTaskId() != null && !result.spawnedTaskId().isBlank()) {
                        taskIdToCleanupOnCancel = result.spawnedTaskId();
                    }
                }
                List<StrandedMessage> remaining = drainAllFromQueue(key);
                retryStates.remove(key, state);
                RetryTerminationReason reason = state.cancelRequested
                    ? RetryTerminationReason.CANCELLED_IN_FLIGHT
                    : (disposed ? RetryTerminationReason.DISPOSED : RetryTerminationReason.SESSION_CLOSED);
                boolean sendNotice = !state.sessionClosedCancel
                    && !disposed
                    && !isSessionClosedOrCancelled(key.ownerSessionId())
                    && state.cancelDetail != null
                    && !remaining.isEmpty();
                boolean sent = false;
                if (sendNotice) {
                    sent = enqueueTerminalFailureNotification(key, remaining, state.cancelDetail);
                }
                eventToEmit = new RetryTerminalEvent(
                    reason, key.ownerSessionId(), key.agentId(),
                    state.attempt, state.transientCount,
                    remaining.size(),
                    state.cancelDetail != null ? state.cancelDetail : "cancelled in flight",
                    sent);
            } else if (result.delivered()) {
                if (result.reconcileMailboxIds()) {
                    reconcileMailboxMsgIds(key.ownerSessionId(), activeMessages);
                }
                removeMessagesById(key, snapshot);
                if (isQueueEmpty(key)) {
                    retryStates.remove(key, state);
                    strandedQueues.remove(key);
                    eventToEmit = new RetryTerminalEvent(
                        result.alreadyConsumed()
                            ? RetryTerminationReason.ALREADY_CONSUMED
                            : RetryTerminationReason.DELIVERED,
                        key.ownerSessionId(), key.agentId(),
                        state.attempt, state.transientCount, 0,
                        result.alreadyConsumed()
                            ? (result.detail() != null ? result.detail() : "already consumed")
                            : "delivered",
                        false);
                } else {
                    // 在途期间有新消息到达，重置退避计数并排程继续投递
                    state.attempt = 0;
                    state.transientCount = 0;
                    scheduleTimerLocked(key, state, computeDelayMs(1, randomSource.getAsDouble()));
                }
            } else {
                StrandedRetryClass rc = result.retryClass() != null
                    ? result.retryClass() : StrandedRetryClass.TERMINAL;
                if (!rc.isRetryable()) {
                    eventToEmit = finishTerminalLocked(key, state, RetryTerminationReason.TERMINAL_FAILURE,
                        result.detail() != null ? result.detail() : "terminal failure", true);
                } else {
                    state.attempt++;
                    if (rc == StrandedRetryClass.TRANSIENT) {
                        state.transientCount++;
                    }
                    if (state.transientCount > MAX_TRANSIENT_RETRIES) {
                        eventToEmit = finishTerminalLocked(key, state,
                            RetryTerminationReason.TRANSIENT_EXHAUSTED,
                            "still failing after " + MAX_TRANSIENT_RETRIES + " transient retries"
                                + (result.detail() != null ? ": " + result.detail() : ""),
                            true);
                    } else {
                        long delayMs = computeDelayMs(state.attempt, randomSource.getAsDouble());
                        scheduleTimerLocked(key, state, delayMs);
                        log.info("[StrandedRetry] 重试未成功，继续退避: owner={} agentId={} class={} "
                                + "attempt={} transientCount={} nextDelayMs={} detail={}",
                            key.ownerSessionId(), key.agentId(), rc, state.attempt,
                            state.transientCount, delayMs, result.detail());
                    }
                }
            }
        }
        if (ownedCancelToRun != null) {
            try {
                ownedCancelToRun.run();
            } catch (Exception e) {
                log.warn("[StrandedRetry] 在途取消按所有权句柄清理失败 taskId={}: {}",
                    taskIdToCleanupOnCancel, e.toString());
            }
        } else if (taskIdToCleanupOnCancel != null && spawnInProcess != null && spawnInProcess.registry() != null) {
            try {
                com.nexusai.application.agent.team.InProcessTeammateTaskRegistry reg = spawnInProcess.registry();
                String tid = taskIdToCleanupOnCancel;
                reg.get(tid).ifPresent(loop -> {
                    loop.terminateForSessionCleanup();
                    reg.evictTerminalTask(tid);
                });
            } catch (Exception e) {
                log.warn("[StrandedRetry] 在途取消按精确 taskId={} 清理失败: {}",
                    taskIdToCleanupOnCancel, e.toString());
            }
        }
        if (eventToEmit != null) {
            emitTerminalEvent(eventToEmit);
        }
    }

    private RetryTerminalEvent finishTerminalLocked(SessionAgentKey key, RetryState state,
                                                    RetryTerminationReason reason, String detail,
                                                    boolean notifyOwner) {
        cancelTimerLocked(state);
        List<StrandedMessage> undeliverable = drainAllFromQueue(key);
        retryStates.remove(key, state);
        reconcileMailboxMsgIds(key.ownerSessionId(), undeliverable);
        boolean sent = false;
        if (notifyOwner && !undeliverable.isEmpty() && !isSessionClosedOrCancelled(key.ownerSessionId())) {
            sent = enqueueTerminalFailureNotification(key, undeliverable, detail);
        }
        return new RetryTerminalEvent(
            reason, key.ownerSessionId(), key.agentId(),
            state.attempt, state.transientCount, undeliverable.size(), detail, sent);
    }

    private void scheduleTimerLocked(SessionAgentKey key, RetryState state, long delayMs) {
        cancelTimerLocked(state);
        RetryScheduler scheduler = this.retryScheduler;
        state.timer = scheduler.schedule(delayMs, () -> onTimerFired(key, state));
    }

    private static void cancelTimerLocked(RetryState state) {
        Cancelable existing = state.timer;
        state.timer = null;
        if (existing != null) {
            try {
                existing.cancel();
            } catch (Exception ignore) {
                // best-effort cancel
            }
        }
    }

    private boolean isSessionClosed(String ownerSessionId) {
        return notificationQueue != null && notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId);
    }

    private boolean isSessionClosedOrCancelled(String ownerSessionId) {
        return cancelledSessions.contains(ownerSessionId) || isSessionClosed(ownerSessionId);
    }

    /**
     * 生产默认 ResumeInvoker：每次调用均从零重走当前 owner / team / 停止 / 权限 / 配额 / 历史门，
     * 绝不保存旧许可绕门。
     */
    private RetryDispatchResult defaultInvoke(SessionAgentKey key, List<StrandedMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return RetryDispatchResult.ok();
        }
        StrandedMessage first = messages.get(0);
        String owner = key.ownerSessionId();
        String agentId = key.agentId();
        if (isSessionClosedOrCancelled(owner)) {
            return RetryDispatchResult.terminal("owner session closed");
        }
        String combinedPrompt = messages.stream()
            .map(StrandedMessage::text)
            .filter(t -> t != null && !t.isBlank())
            .collect(Collectors.joining("\n\n"));

        if (first.teammate()) {
            return defaultInvokeTeammate(key, owner, agentId, first, messages, combinedPrompt);
        }
        return defaultInvokeSubagent(owner, agentId, first, messages, combinedPrompt);
    }

    private RetryDispatchResult defaultInvokeTeammate(
            SessionAgentKey key, String owner, String agentId, StrandedMessage first,
            List<StrandedMessage> messages, String combinedPrompt) {
        String name = first.agentName();
        String teamName = first.teamName();
        if ((teamName == null || teamName.isBlank()) && agentId.contains("@")) {
            int idx = agentId.indexOf('@');
            if (name == null || name.isBlank()) {
                name = agentId.substring(0, idx);
            }
            teamName = agentId.substring(idx + 1);
        }
        Path sessionDir = resolveSessionDirSafe(owner);
        if (sessionDir == null || !Files.isDirectory(sessionDir.resolve(owner))) {
            return RetryDispatchResult.terminal("teammate resume refused in a session with no disk (diskless)");
        }
        if (name == null || name.isBlank() || teamName == null || teamName.isBlank()) {
            return RetryDispatchResult.terminal("no team context for teammate retry");
        }
        if (teamHelpers != null) {
            if (!teamHelpers.teamExists(teamName)) {
                return RetryDispatchResult.terminal("team \"" + teamName + "\" no longer exists");
            }
            String leadSessionId = teamHelpers.leadSessionId(teamName);
            if (leadSessionId == null || !owner.equals(leadSessionId)) {
                return RetryDispatchResult.terminal("team \"" + teamName + "\" is not owned by session " + owner);
            }
        }

        // 若目标 teammate 已恢复活体且归属同 owner：
        if (spawnInProcess != null && spawnInProcess.registry() != null) {
            AutonomousAgentLoop existingLoop = spawnInProcess.registry().findByAgentId(agentId).orElse(null);
            if (existingLoop != null) {
                String loopOwner = existingLoop.taskState() != null && existingLoop.taskState().identity() != null
                    ? existingLoop.taskState().identity().parentSessionId() : null;
                if (!owner.equals(loopOwner)) {
                    return RetryDispatchResult.terminal("cross-session teammate owner conflict");
                }
                boolean running = !existingLoop.isAborted() && isTeammateLoopRunning(agentId, existingLoop);
                if (running) {
                    // 未写入邮箱的消息写盘；已有 unread mailboxMsgId 的消息不重复写、也不标已读
                    for (StrandedMessage m : messages) {
                        if (m.mailboxMsgId() != null && !m.mailboxMsgId().isBlank()) {
                            continue;
                        }
                        Optional<String> written = TeammateMailbox.writeToMailboxReturningId(
                            name,
                            new TeammateMailbox.TeammateMessage(
                                m.from(), m.text(), TeammateMailbox.isoNow(), false, null, m.summary()),
                            teamName,
                            owner);
                        if (written.isEmpty()) {
                            return RetryDispatchResult.terminal("writing to live teammate inbox failed");
                        }
                    }
                    return RetryDispatchResult.okWithoutMailboxReconcile();
                }
            }
        }

        // 若活跃名册仍挂着同 agentId 的已终态条目（非 running 且非 aborted），先清窗避免误拦；异 agentId 占名直接 TERMINAL
        if (agentNameRegistry != null) {
            AgentNameRegistry.AgentNameEntry activeEntry =
                agentNameRegistry.resolveActiveEntry(owner, name);
            if (activeEntry != null) {
                if (!agentId.equalsIgnoreCase(activeEntry.agentId())) {
                    return RetryDispatchResult.terminal(
                        "teammate name \"" + name + "\" is occupied by \"" + activeEntry.agentId() + "\"");
                }
                AutonomousAgentLoop occupiedLoop = (spawnInProcess != null && spawnInProcess.registry() != null)
                    ? spawnInProcess.registry().findByAgentId(activeEntry.agentId()).orElse(null) : null;
                if (occupiedLoop == null || (!occupiedLoop.isAborted() && !isTeammateLoopRunning(agentId, occupiedLoop))) {
                    if (occupiedLoop != null && occupiedLoop.taskState() != null
                            && occupiedLoop.taskState().taskId() != null
                            && spawnInProcess != null && spawnInProcess.registry() != null) {
                        spawnInProcess.registry().evictTerminalTask(occupiedLoop.taskState().taskId());
                    }
                    if (agentNameRegistry.resolveActiveEntry(owner, name) != null) {
                        agentNameRegistry.retireAgent(owner, name, activeEntry.agentId(), null, null);
                    }
                }
            }
        }

        // 严格重过 sidecar / 停止 / 配额 / 历史 4 态 / 权限白名单门
        AgentTranscript.MetadataState metaState = AgentTranscript.metadataState(sessionDir, owner, agentId);
        if (metaState == AgentTranscript.MetadataState.UNREADABLE) {
            return RetryDispatchResult.terminal("teammate metadata unreadable");
        }
        String agentType = null;
        String model = null;
        String color = null;
        boolean planModeRequired = false;
        String rawEffort = null;
        String rawPermissionMode = null;
        Boolean rawModePickedByPerson = null;
        if (metaState == AgentTranscript.MetadataState.OK) {
            AgentTranscript.MetaExtras extras = AgentTranscript.readMetaExtras(sessionDir, owner, agentId);
            if (extras != null) {
                agentType = extras.agentType();
                model = extras.model();
                color = extras.color();
                planModeRequired = Boolean.TRUE.equals(extras.planModeRequired());
                rawEffort = extras.effort();
                rawPermissionMode = extras.permissionMode();
                rawModePickedByPerson = extras.modePickedByPerson();
            }
        }
        String stopRefusal = TeammateResumeGate.refusalText(
            sessionDir, owner, agentId, name, false, false, stopMarkers);
        if (stopRefusal != null) {
            return RetryDispatchResult.terminal(stopRefusal);
        }
        if (teammateRelauncher == null) {
            return RetryDispatchResult.terminal("TeammateRelauncher not wired");
        }
        if (resumeQuota != null && !resumeQuota.hasRoom(owner)) {
            return RetryDispatchResult.terminal(ResumeErrorCode.sessionFullText(name));
        }
        ResumeService.TeammateResumeLoadResult loadResult =
            ResumeService.loadTeammateResumeResult(sessionDir, owner, agentId);
        if (loadResult.status() == AgentTranscript.TranscriptLoadStatus.CORRUPT
                || loadResult.status() == AgentTranscript.TranscriptLoadStatus.IO_ERROR) {
            return RetryDispatchResult.terminal("Cannot resume teammate: transcript load failed ("
                + loadResult.status() + ")");
        }

        String restoredPermissionMode = null;
        boolean restoredModePickedByPerson = false;
        if (rawPermissionMode != null) {
            String trimmedMode = rawPermissionMode.trim();
            if (!"bypassPermissions".equalsIgnoreCase(trimmedMode)
                    && RESUMABLE_PERMISSION_MODES.contains(trimmedMode)) {
                restoredPermissionMode = trimmedMode;
                restoredModePickedByPerson = Boolean.TRUE.equals(rawModePickedByPerson);
            }
        }
        String restoredEffort = SpawnInProcess.normalizeAbsoluteEffort(rawEffort);

        // ── [Fix-Recovery D2] 新 loop 启动前原子认领 settling mailboxMsgId 为首轮 prompt 唯一所有权 ──
        // 严禁在 relaunch 返回后补删：否则新 loop 首轮与第二轮可能在 relaunch 返回前就跑完并从 inbox 重复消费同一条 msg_id。
        // 通过 TeammateMailbox.markMessagesAsReadByPredicate 在同一文件锁内按 msg_id 精确摘除：
        // - 并发同文本新 msg_id 不在 targetMsgIds 中，保持 unread 由新 loop 正常消费；
        // - 已被旧 loop 消费的 msg_id 不会进入 claimedMsgIds，自动剔除不重复交付；
        // - 文件锁/写盘失败立即返回 TRANSIENT，绝不启动新 loop、绝不假成功。
        String effectivePrompt = combinedPrompt;
        Set<String> targetMsgIds = new HashSet<>();
        for (StrandedMessage m : messages) {
            if (m != null && m.mailboxMsgId() != null && !m.mailboxMsgId().isBlank()) {
                targetMsgIds.add(m.mailboxMsgId());
            }
        }
        if (!targetMsgIds.isEmpty()) {
            Set<String> claimedMsgIds = new HashSet<>();
            boolean claimOk;
            try {
                claimOk = TeammateMailbox.markMessagesAsReadByPredicate(
                    name,
                    tm -> {
                        if (tm != null && !tm.read() && tm.msgId() != null
                                && targetMsgIds.contains(tm.msgId())) {
                            claimedMsgIds.add(tm.msgId());
                            return true;
                        }
                        return false;
                    },
                    teamName,
                    owner);
            } catch (Exception e) {
                log.warn("[StrandedRetry] 启动前原子认领 mailbox msg_id 异常: owner={} agent={} team={} err={}",
                    owner, name, teamName, e.toString());
                claimOk = false;
            }
            if (!claimOk) {
                return RetryDispatchResult.retryable(
                    StrandedRetryClass.TRANSIENT,
                    "failed to atomically claim settling mailbox msg_id before relaunch");
            }
            List<StrandedMessage> ownedMessages = new ArrayList<>(messages.size());
            List<StrandedMessage> alreadyConsumedMessages = new ArrayList<>();
            for (StrandedMessage m : messages) {
                if (m != null && m.mailboxMsgId() != null && !m.mailboxMsgId().isBlank()) {
                    if (claimedMsgIds.contains(m.mailboxMsgId())) {
                        ownedMessages.add(m);
                    } else {
                        alreadyConsumedMessages.add(m);
                    }
                } else if (m != null) {
                    ownedMessages.add(m);
                }
            }
            if (!alreadyConsumedMessages.isEmpty()) {
                removeMessagesById(key, alreadyConsumedMessages);
            }
            if (!claimedMsgIds.isEmpty()) {
                clearClaimedMailboxMsgIds(key, claimedMsgIds);
            }
            if (ownedMessages.isEmpty()) {
                return RetryDispatchResult.okAlreadyConsumed();
            }
            effectivePrompt = ownedMessages.stream()
                .map(StrandedMessage::text)
                .filter(t -> t != null && !t.isBlank())
                .collect(Collectors.joining("\n\n"));
        }

        TeammateRelauncher.RelaunchRequest req = new TeammateRelauncher.RelaunchRequest(
            name, teamName, owner, agentType, effectivePrompt, loadResult.messages(),
            color, planModeRequired, model, restoredEffort,
            restoredPermissionMode, restoredModePickedByPerson);
        TeammateRelauncher.TeammateRelaunchResult res = teammateRelauncher.relaunch(req);
        if (res != null && res.success()) {
            if (res.agentId() != null && !res.agentId().isBlank() && !agentId.equalsIgnoreCase(res.agentId())) {
                return RetryDispatchResult.terminal("teammate relaunch produced renamed copy: " + res.agentId());
            }
            TeammateResumeGate.clearAfterResume(sessionDir, owner, agentId, stopMarkers);
            // 启动前已完成原子认领（targetMsgIds 已从 inbox 移除），不再做返回后补删
            return RetryDispatchResult.okWithTaskId(res.taskId(), false);
        }
        StrandedRetryClass rc = (res != null && res.retryClass() != null)
            ? res.retryClass() : StrandedRetryClass.TERMINAL;
        String detail = (res != null && res.errorMessage() != null)
            ? res.errorMessage() : "teammate relaunch failed";
        return rc.isRetryable()
            ? RetryDispatchResult.retryable(rc, detail)
            : RetryDispatchResult.terminal(detail);
    }

    private RetryDispatchResult defaultInvokeSubagent(
            String owner, String agentId, StrandedMessage first,
            List<StrandedMessage> messages, String combinedPrompt) {
        if (isSessionClosedOrCancelled(owner)) {
            return RetryDispatchResult.terminal("owner session closed");
        }
        String effectivePrompt = combinedPrompt;
        // 若子代理现已活体，直接经 queueWithOutcome 真实入队；若批次中途变为非活体，仅续跑未入队剩余消息
        if (agentNameRegistry != null) {
            List<StrandedMessage> remaining = new ArrayList<>();
            boolean fellThrough = false;
            for (StrandedMessage m : messages) {
                if (fellThrough) {
                    remaining.add(m);
                    continue;
                }
                AgentNameRegistry.QueueOutcome outcome = agentNameRegistry.queueWithOutcome(
                    agentId, owner, m.from(), m.text(), m.summary(), m.origin());
                if (outcome != AgentNameRegistry.QueueOutcome.QUEUED_FOR_LIVE_AGENT) {
                    fellThrough = true;
                    remaining.add(m);
                }
            }
            if (!fellThrough) {
                return RetryDispatchResult.ok();
            }
            if (!remaining.isEmpty() && remaining.size() < messages.size()) {
                effectivePrompt = remaining.stream()
                    .map(StrandedMessage::text)
                    .filter(t -> t != null && !t.isBlank())
                    .collect(Collectors.joining("\n\n"));
            }
        }

        // [Fix-Recovery-Close BLOCKER-2] 普通 subagent resume 全链绑定同一 ownerSessionId 的
        // NotificationQueue 关闭租约与精确 (taskId, owner, AbortController) 取消所有权：
        // - 阻塞在 Manager 最后 guard 之后（如 resumeServiceProvider / resolveSessionDir / ResumeService / SubagentTool）
        //   遇关闭立即拦截，0 注册 / 0 RUNNING / 0 Framework / 0 Provider；
        // - 绝不丢弃 ResumeAgentResult 直接 ok()；回传真实 taskId + 所有权取消句柄，旧取消绝不杀同 id 新注册。
        final Object launchLock = new Object();
        final java.util.concurrent.atomic.AtomicBoolean cancelledBySessionClose =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<String> launchedTaskIdRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<com.nexusai.application.agent.tool.AbortController> launchedAbortRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        NotificationQueue nq = notificationQueue != null
            ? notificationQueue
            : (backgroundTaskRunner != null ? backgroundTaskRunner.notificationQueue() : null);
        AutoCloseable sessionCloseLease = null;
        if (nq != null) {
            sessionCloseLease = nq.registerActiveTaskNotificationDispatch(owner, () -> {
                String tid;
                com.nexusai.application.agent.tool.AbortController ac;
                synchronized (launchLock) {
                    cancelledBySessionClose.set(true);
                    tid = launchedTaskIdRef.get();
                    ac = launchedAbortRef.get();
                }
                if (tid != null && ac != null && backgroundTaskRunner != null) {
                    boolean cancelled = backgroundTaskRunner.cancelOwnedAsyncAgent(tid, owner, ac, true);
                    if (!cancelled) {
                        log.info("[StrandedRetry] 会话关闭取消未命中当前代际（已逐出或换代），明确跳过不回落: taskId={} owner={}",
                            tid, owner);
                    }
                } else if (ac != null) {
                    ac.abort();
                } else if (tid != null) {
                    log.warn("[StrandedRetry] 会话关闭时缺少 owned AbortController 绑定，明确跳过取消避免误杀他代际: taskId={} owner={}",
                        tid, owner);
                }
            });
            if (sessionCloseLease == null) {
                return RetryDispatchResult.terminal("owner session closed");
            }
        }
        try {
            ResumeService resume = resumeServiceProvider != null ? resumeServiceProvider.getIfAvailable() : null;
            if (cancelledBySessionClose.get() || isSessionClosedOrCancelled(owner)) {
                return RetryDispatchResult.terminal("owner session closed");
            }
            if (resume == null) {
                return RetryDispatchResult.terminal("ResumeService not wired");
            }
            Path sessionDir = resolveSessionDirSafe(owner);
            if (cancelledBySessionClose.get() || isSessionClosedOrCancelled(owner)) {
                return RetryDispatchResult.terminal("owner session closed");
            }
            if (sessionDir == null) {
                return RetryDispatchResult.terminal("session directory unavailable");
            }
            com.nexusai.application.agent.tool.AbortController preLaunchAbort =
                backgroundTaskRunner != null ? backgroundTaskRunner.taskAbortController(agentId) : null;
            ResumeAgentResult resumeResult = resume.resumeAgentBackgroundForLineage(
                agentId, effectivePrompt, sessionDir, owner, null, false, first.initiatorAgentId());
            if (resumeResult == null || resumeResult.agentId() == null || resumeResult.agentId().isBlank()) {
                return RetryDispatchResult.terminal("ResumeService returned empty ResumeAgentResult");
            }
            String returnedId = resumeResult.agentId();
            String ownedTaskId = null;
            com.nexusai.application.agent.tool.AbortController ownedAbort = null;
            if (backgroundTaskRunner != null) {
                BackgroundTaskRunner.AsyncAgentRegistration reg =
                    backgroundTaskRunner.getOwnedAsyncAgentRegistration(returnedId, owner);
                // [Fix-Recovery-Finalizer] 仅当本次调用实际新建了新的 AbortController 实例且归属匹配时才绑定；
                // 删除死 if/else，未知绑定绝不回落按 id 误杀当前同 id 任务或 abort 他代际 controller
                if (reg != null && reg.abortController() != null && reg.abortController() != preLaunchAbort) {
                    ownedTaskId = reg.task().id();
                    ownedAbort = reg.abortController();
                }
            }
            boolean closedDuringLaunch;
            synchronized (launchLock) {
                launchedTaskIdRef.set(ownedTaskId);
                launchedAbortRef.set(ownedAbort);
                closedDuringLaunch = cancelledBySessionClose.get();
            }
            if (closedDuringLaunch || isSessionClosedOrCancelled(owner)) {
                if (ownedTaskId != null && ownedAbort != null && backgroundTaskRunner != null) {
                    boolean cancelled = backgroundTaskRunner.cancelOwnedAsyncAgent(ownedTaskId, owner, ownedAbort, true);
                    if (!cancelled) {
                        log.info("[StrandedRetry] 启动途中关闭 cancelOwnedAsyncAgent 未命中（已逐出或换代），明确跳过不回落: taskId={} owner={}",
                            ownedTaskId, owner);
                    }
                } else {
                    log.warn("[StrandedRetry] 启动途中关闭但未捕获有效 owned 绑定，明确跳过取消避免误杀他代际: agentId={} owner={}",
                        returnedId, owner);
                }
                return RetryDispatchResult.terminal("owner session closed during subagent resume");
            }
            final String ownedTaskIdFinal = ownedTaskId;
            final com.nexusai.application.agent.tool.AbortController ownedAbortFinal = ownedAbort;
            final String reportedTaskId = ownedTaskIdFinal != null ? ownedTaskIdFinal : returnedId;
            Runnable cancelOwnedLaunch;
            if (ownedTaskIdFinal != null && ownedAbortFinal != null && backgroundTaskRunner != null) {
                cancelOwnedLaunch = () -> {
                    boolean cancelled = backgroundTaskRunner.cancelOwnedAsyncAgent(
                        ownedTaskIdFinal, owner, ownedAbortFinal, true);
                    if (!cancelled) {
                        log.info("[StrandedRetry] 在途取消 cancelOwnedAsyncAgent 未命中（已逐出或换代），明确跳过不回落: taskId={} owner={}",
                            ownedTaskIdFinal, owner);
                    }
                };
            } else {
                cancelOwnedLaunch = () -> log.warn(
                    "[StrandedRetry] 子代理续跑未捕获有效 owned 绑定，明确跳过在途取消避免误杀他代际: agentId={} owner={}",
                    returnedId, owner);
            }
            return RetryDispatchResult.okWithOwnedTask(reportedTaskId, false, cancelOwnedLaunch);
        } catch (ResumeErrorCode.ResumeException re) {
            StrandedRetryClass rc = re.errorCode() != null
                ? re.errorCode().retryClass() : StrandedRetryClass.TERMINAL;
            return rc.isRetryable()
                ? RetryDispatchResult.retryable(rc, re.getMessage())
                : RetryDispatchResult.terminal(re.getMessage());
        } catch (ResumeErrorCode.ResumeTranscriptMissingException e) {
            return RetryDispatchResult.terminal(e.getMessage());
        } catch (Exception e) {
            return RetryDispatchResult.terminal(
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            if (sessionCloseLease != null) {
                try {
                    sessionCloseLease.close();
                } catch (Exception ignore) {
                    // best-effort lease release
                }
            }
        }
    }

    private boolean isTeammateLoopRunning(String agentId, AutonomousAgentLoop loop) {
        if (loop == null || loop.isAborted()) {
            return false;
        }
        if (backgroundTaskRunner != null) {
            String taskId = loop.taskState() != null ? loop.taskState().taskId() : null;
            if (taskId != null && !taskId.isBlank()) {
                Optional<BackgroundTask> bt = backgroundTaskRunner.findTask(taskId)
                    .or(() -> backgroundTaskRunner.getTask(taskId));
                if (bt.isPresent()) {
                    return bt.get().status() == BackgroundTaskStatus.RUNNING;
                }
            }
            Optional<BackgroundTask> byAgent = backgroundTaskRunner.findTask(agentId)
                .or(() -> backgroundTaskRunner.getTask(agentId));
            if (byAgent.isPresent()) {
                return byAgent.get().status() == BackgroundTaskStatus.RUNNING;
            }
        }
        return loop.isRunningInProcessTeammate();
    }

    private List<StrandedMessage> filterAlreadyConsumedMailboxMessages(
            SessionAgentKey key, List<StrandedMessage> snapshot) {
        boolean anyMailboxId = false;
        for (StrandedMessage m : snapshot) {
            if (m.teammate() && m.mailboxMsgId() != null && !m.mailboxMsgId().isBlank()) {
                anyMailboxId = true;
                break;
            }
        }
        if (!anyMailboxId) {
            return snapshot;
        }
        StrandedMessage sample = snapshot.get(0);
        String agentName = sample.agentName();
        String teamName = sample.teamName();
        if (agentName == null || agentName.isBlank() || teamName == null || teamName.isBlank()) {
            return snapshot;
        }
        Set<String> unreadIds = new HashSet<>();
        try {
            List<TeammateMailbox.TeammateMessage> unread =
                TeammateMailbox.readUnreadMessages(agentName, teamName);
            for (TeammateMailbox.TeammateMessage tm : unread) {
                if (tm != null && tm.msgId() != null) {
                    unreadIds.add(tm.msgId());
                }
            }
        } catch (Exception e) {
            log.warn("[StrandedRetry] 读取未读邮箱校验 settling msg_id 失败（保守视为未消费）agent={} team={}: {}",
                agentName, teamName, e.toString());
            return snapshot;
        }
        List<StrandedMessage> remaining = new ArrayList<>();
        List<StrandedMessage> alreadyConsumed = new ArrayList<>();
        for (StrandedMessage m : snapshot) {
            if (m.teammate() && m.mailboxMsgId() != null && !m.mailboxMsgId().isBlank()
                    && !unreadIds.contains(m.mailboxMsgId())) {
                alreadyConsumed.add(m);
            } else {
                remaining.add(m);
            }
        }
        if (!alreadyConsumed.isEmpty()) {
            removeMessagesById(key, alreadyConsumed);
        }
        return remaining;
    }

    private void reconcileMailboxMsgIds(String ownerSessionId, List<StrandedMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        Set<String> msgIds = new HashSet<>();
        String agentName = null;
        String teamName = null;
        for (StrandedMessage m : messages) {
            if (m.teammate() && m.mailboxMsgId() != null && !m.mailboxMsgId().isBlank()) {
                msgIds.add(m.mailboxMsgId());
                if (agentName == null) {
                    agentName = m.agentName();
                }
                if (teamName == null) {
                    teamName = m.teamName();
                }
            }
        }
        if (msgIds.isEmpty() || agentName == null || agentName.isBlank()
                || teamName == null || teamName.isBlank()) {
            return;
        }
        try {
            boolean ok = TeammateMailbox.markMessagesAsReadByPredicate(
                agentName,
                tm -> tm != null && tm.msgId() != null && msgIds.contains(tm.msgId()),
                teamName,
                ownerSessionId);
            if (!ok) {
                log.warn("[StrandedRetry] 核销 mailbox msg_id 未落盘: owner={} agent={} team={} ids={}",
                    ownerSessionId, agentName, teamName, msgIds);
            }
        } catch (Exception e) {
            log.warn("[StrandedRetry] 核销 mailbox msg_id 异常: owner={} agent={} team={} err={}",
                ownerSessionId, agentName, teamName, e.toString());
        }
    }

    private boolean isStoppedByUserNow(String ownerSessionId, String agentId, String agentName,
                                       String teamName, boolean teammate) {
        try {
            if (stopMarkers != null && stopMarkers.isStopped(agentId)) {
                return true;
            }
            if (agentNameRegistry != null) {
                RetiredAgentRegistry.RetiredAgent r = agentNameRegistry.retiredEntryById(agentId);
                if (r != null && r.stoppedByUser()) {
                    return true;
                }
            }
            Path dir = resolveSessionDirSafe(ownerSessionId);
            if (dir != null) {
                if (teammate) {
                    String refusal = TeammateResumeGate.refusalText(
                        dir, ownerSessionId, agentId, agentName, false, false, stopMarkers);
                    if (refusal != null) {
                        return true;
                    }
                } else {
                    String canonical = AgentContext.canonicalAgentId(agentId);
                    String key = canonical != null ? canonical : agentId;
                    if (AgentTranscript.isStoppedByUserOrMeta(dir, ownerSessionId, key)
                            || AgentTranscript.isStoppedByUserOrMeta(dir, ownerSessionId, agentId)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private boolean enqueueTerminalFailureNotification(
            SessionAgentKey key, List<StrandedMessage> undeliverable, String detail) {
        if (isSessionClosedOrCancelled(key.ownerSessionId())) {
            return false;
        }
        String agentName = (!undeliverable.isEmpty() && undeliverable.get(0).agentName() != null)
            ? undeliverable.get(0).agentName() : key.agentId();
        String safeDetail = (detail != null && !detail.isBlank()) ? detail : "delivery failed";
        StringBuilder xml = new StringBuilder();
        xml.append("<task-notification>\n");
        xml.append("<task-id>").append(STRANDED_FAILED_PREFIX)
            .append(escapeXml(key.agentId())).append("</task-id>\n");
        xml.append("<status>failed</status>\n");
        xml.append("<summary>Failed to deliver ").append(undeliverable.size())
            .append(" pending message(s) to ").append(escapeXml(agentName))
            .append(" (").append(escapeXml(key.agentId())).append("): ")
            .append(escapeXml(safeDetail)).append("</summary>\n");
        xml.append("<result>Undeliverable message(s) for ").append(escapeXml(key.agentId()))
            .append(" (count=").append(undeliverable.size()).append("): ")
            .append(escapeXml(safeDetail)).append("</result>\n");
        xml.append("</task-notification>");

        // 普通 17 参构造（trustedNotificationToken == null），绝不冒充受信 teammate_terminated
        NotificationQueue.QueueItem item = new NotificationQueue.QueueItem(
            xml.toString(),
            NotificationQueue.MODE_TASK_NOTIFICATION,
            NotificationQueue.Priority.NEXT,
            null,
            UUID.randomUUID().toString(),
            true,
            null,
            false,
            new NotificationQueue.MessageOrigin("task-notification", null),
            key.ownerSessionId(),
            null, null, null, null, null, null, null
        );

        if (notificationQueue == null) {
            notificationEnqueueFailures.incrementAndGet();
            log.error("[StrandedRetry] NotificationQueue 未注入，无法投递终态失败通知: owner={} agentId={} count={}",
                key.ownerSessionId(), key.agentId(), undeliverable.size());
            return false;
        }
        try {
            boolean accepted = notificationQueue.tryEnqueuePendingNotification(item);
            if (!accepted) {
                notificationEnqueueFailures.incrementAndGet();
                log.error("[StrandedRetry] 终态失败通知被 NotificationQueue 拒绝: owner={} agentId={} count={}",
                    key.ownerSessionId(), key.agentId(), undeliverable.size());
            }
            return accepted;
        } catch (Exception e) {
            notificationEnqueueFailures.incrementAndGet();
            log.error("[StrandedRetry] 终态失败通知入队异常: owner={} agentId={} err={}",
                key.ownerSessionId(), key.agentId(), e.toString());
            return false;
        }
    }

    private List<StrandedMessage> snapshotQueue(SessionAgentKey key) {
        Deque<StrandedMessage> q = strandedQueues.get(key);
        if (q == null) {
            return List.of();
        }
        synchronized (q) {
            return new ArrayList<>(q);
        }
    }

    private List<StrandedMessage> drainAllFromQueue(SessionAgentKey key) {
        Deque<StrandedMessage> q = strandedQueues.remove(key);
        if (q == null) {
            return List.of();
        }
        synchronized (q) {
            List<StrandedMessage> copy = new ArrayList<>(q);
            q.clear();
            return copy;
        }
    }

    private int clearQueueReturningCount(SessionAgentKey key) {
        return drainAllFromQueue(key).size();
    }

    private void removeMessagesById(SessionAgentKey key, List<StrandedMessage> toRemove) {
        Deque<StrandedMessage> q = strandedQueues.get(key);
        if (q == null || toRemove == null || toRemove.isEmpty()) {
            return;
        }
        Set<String> ids = new HashSet<>();
        for (StrandedMessage m : toRemove) {
            if (m != null && m.id() != null) {
                ids.add(m.id());
            }
        }
        synchronized (q) {
            q.removeIf(m -> m != null && ids.contains(m.id()));
        }
    }

    /**
     * 清除已在启动前被本管理器原子认领的 {@code mailboxMsgId}，确保若后续 {@code relaunch}
     * 瞬态失败进入下一次重试，不会误被 {@link #filterAlreadyConsumedMailboxMessages} 当作已消费丢弃。
     */
    private void clearClaimedMailboxMsgIds(SessionAgentKey key, Set<String> claimedMsgIds) {
        Deque<StrandedMessage> q = strandedQueues.get(key);
        if (q == null || claimedMsgIds == null || claimedMsgIds.isEmpty()) {
            return;
        }
        synchronized (q) {
            if (q.isEmpty()) {
                return;
            }
            List<StrandedMessage> updated = new ArrayList<>(q.size());
            boolean changed = false;
            for (StrandedMessage m : q) {
                if (m != null && m.mailboxMsgId() != null && claimedMsgIds.contains(m.mailboxMsgId())) {
                    updated.add(new StrandedMessage(
                        m.id(), m.ownerSessionId(), m.agentId(), m.agentName(),
                        m.teamName(), m.teammate(), m.from(), m.text(),
                        m.summary(), m.origin(), m.enqueuedAtMs(),
                        null, m.alreadyPersistedInTranscript(), m.initiatorAgentId()));
                    changed = true;
                } else {
                    updated.add(m);
                }
            }
            if (changed) {
                q.clear();
                q.addAll(updated);
            }
        }
    }

    private boolean isQueueEmpty(SessionAgentKey key) {
        Deque<StrandedMessage> q = strandedQueues.get(key);
        if (q == null) {
            return true;
        }
        synchronized (q) {
            return q.isEmpty();
        }
    }

    private Path resolveSessionDirSafe(String ownerSessionId) {
        try {
            Function<String, Path> resolver = sessionDirResolver;
            return resolver != null ? resolver.apply(ownerSessionId) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void emitTerminalEvent(RetryTerminalEvent event) {
        if (event == null) {
            return;
        }
        for (TerminalEventListener listener : terminalListeners) {
            try {
                listener.onTerminal(event);
            } catch (Exception e) {
                log.warn("[StrandedRetry] TerminalEventListener 回调异常: {}", e.toString());
            }
        }
    }

    private Cancelable scheduleWithDefaultExecutor(long delayMs, Runnable task) {
        ScheduledExecutorService exec = ensureDefaultExecutor();
        ScheduledFuture<?> future = exec.schedule(task, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    private ScheduledExecutorService ensureDefaultExecutor() {
        ScheduledExecutorService exec = defaultExecutor;
        if (exec == null) {
            synchronized (this) {
                exec = defaultExecutor;
                if (exec == null) {
                    exec = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "stranded-agent-retry");
                        t.setDaemon(true);
                        return t;
                    });
                    defaultExecutor = exec;
                }
            }
        }
        return exec;
    }

    private static String escapeXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
