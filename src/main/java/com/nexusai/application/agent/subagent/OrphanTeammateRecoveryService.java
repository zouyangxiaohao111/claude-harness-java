package com.nexusai.application.agent.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.team.InProcessTeammateTaskRegistry;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.domain.session.MessageService;
import com.nexusai.infra.exception.NotFoundException;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.ToolCallDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按 {@code ownerSessionId} 严格隔离的孤儿 teammate 聚合恢复协调器（对齐 CC 2.1.334 48h / 20 条上限与
 * {@code __orphan_summary__} 持久主会话历史去重，适配 JVM 多会话）。
 *
 * <p>核心不变量：
 * <ul>
 *   <li>无全 JVM 广播、无 {@code ApplicationReadyEvent} 扫盘、不回落 {@code user.dir}；</li>
 *   <li>跨 JVM 去重唯一真源 = 主会话完整持久历史（{@link MessageService#listRawForTranscript}），
 *       仅在真实消费落库（{@code role=user, isMeta=true, queuedOrigin in {null,"task-notification"}}）后生效，
 *       绝不在入队时写假 marker，绝不回写 {@code .meta.json}；</li>
 *   <li>同 {@code name@team} 经后续成功 {@code teammate_spawned}/{@code resumeTeammate}（主链 seq 时序重放）
 *       或旁路 {@code revivedAt}/mtime 更新后自动解除旧代际屏蔽；</li>
 *   <li>严禁走 {@link NotificationQueue#createTrustedTeammateTerminatedItem}，必须普通构造
 *       （{@code trustedNotificationToken == null}）并经 {@link NotificationQueue#tryEnqueuePendingNotification}
 *       显式感知拒入队。</li>
 * </ul>
 */
@Component
public class OrphanTeammateRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(OrphanTeammateRecoveryService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** CC 2.1.334 {@code Ge = 172_800_000L}（48 小时严格小于窗口）。 */
    public static final long ORPHAN_WINDOW_MS = RetiredAgentRebuilder.ORPHAN_WINDOW_MS;
    /** CC 2.1.334 {@code Q = 20}（超过 20 条归入单条聚合截断摘要）。 */
    public static final int ORPHAN_SUMMARY_LIMIT = 20;
    /** CC 2.1.334 {@code re = "__orphan_summary"}。 */
    public static final String ORPHAN_SUMMARY_PREFIX = "__orphan_summary";
    /** CC 2.1.334 {@code me = "__orphan_summary__:"} + {@code "agent"}。 */
    public static final String ORPHAN_SUMMARY_AGENT_TAG = "__orphan_summary__:agent";
    /** CC 2.1.334 {@code he = "__orphan_summary_live__:"}。 */
    public static final String ORPHAN_SUMMARY_LIVE_PREFIX = "__orphan_summary_live__:";

    private static final Pattern TASK_ID_PATTERN = Pattern.compile("<task-id>([^<]+)</task-id>");
    private static final String TASK_NOTIFICATION_OPEN = "<task-notification>";
    private static final String TASK_NOTIFICATION_CLOSE = "</task-notification>";
    private static final Set<String> SPAWN_TOOL_NAMES = Set.of("Agent", "Task");
    private static final String SEND_MESSAGE_TOOL_NAME = "SendMessage";

    public enum Status {
        INVALID_SESSION,
        SESSION_CLOSED,
        ALREADY_RECONCILED,
        NO_SESSION_DIR,
        NONE,
        ALREADY_NOTIFIED_PERSISTENT,
        NOTIFIED,
        ENQUEUE_FAILED
    }

    public record ReconcileOutcome(
        Status status,
        String ownerSessionId,
        int candidateCount,
        int resumableCount,
        int nonResumableCount,
        boolean truncated,
        NotificationQueue.QueueItem enqueuedItem,
        String detail
    ) {
        public static ReconcileOutcome of(Status status, String ownerSessionId, String detail) {
            return new ReconcileOutcome(status, ownerSessionId, 0, 0, 0, false, null, detail);
        }

        public static ReconcileOutcome notified(
                String ownerSessionId, int candidateCount, int resumableCount,
                int nonResumableCount, boolean truncated, NotificationQueue.QueueItem item) {
            return new ReconcileOutcome(Status.NOTIFIED, ownerSessionId, candidateCount,
                resumableCount, nonResumableCount, truncated, item, null);
        }
    }

    /** 进程内防同轮重入护栏（跨 JVM 真源在主会话持久历史，内存表仅在 tryEnqueue 返回 true 后记）。 */
    private final ConcurrentHashMap<String, Boolean> reconciledSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private NotificationQueue notificationQueue;

    @Autowired(required = false)
    @Lazy
    private SpawnInProcess spawnInProcess;

    @Autowired(required = false)
    @Lazy
    private BackgroundTaskRunner backgroundTaskRunner;

    @Autowired(required = false)
    @Lazy
    private AgentNameRegistry agentNameRegistry;

    @Autowired(required = false)
    @Lazy
    private MessageService messageService;

    private volatile AgentNameRecovery.MessageSource messageSourceOverride;
    private volatile Function<String, Path> sessionDirResolver = ResumeService::resolveSessionDir;
    private volatile LongSupplier clockMs = System::currentTimeMillis;

    public void setNotificationQueue(NotificationQueue notificationQueue) {
        this.notificationQueue = notificationQueue;
    }

    public void setSpawnInProcess(SpawnInProcess spawnInProcess) {
        this.spawnInProcess = spawnInProcess;
    }

    public void setBackgroundTaskRunner(BackgroundTaskRunner backgroundTaskRunner) {
        this.backgroundTaskRunner = backgroundTaskRunner;
    }

    public void setAgentNameRegistry(AgentNameRegistry agentNameRegistry) {
        this.agentNameRegistry = agentNameRegistry;
    }

    public void setMessageService(MessageService messageService) {
        this.messageService = messageService;
    }

    public void setMessageSource(AgentNameRecovery.MessageSource messageSource) {
        this.messageSourceOverride = messageSource;
    }

    public void setSessionDirResolver(Function<String, Path> resolver) {
        this.sessionDirResolver = resolver != null ? resolver : ResumeService::resolveSessionDir;
    }

    public void setClockMs(LongSupplier clockMs) {
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    /** 供 SessionService.delete 清理该会话的内存幂等状态（不影响其他 owner）。 */
    public void clearSession(String rawOwnerSessionId) {
        String key = NotificationQueue.canonicalOwnerSessionKey(rawOwnerSessionId);
        if (key != null) {
            reconciledSessions.remove(key);
            sessionLocks.remove(key);
        }
        if (rawOwnerSessionId != null && !rawOwnerSessionId.isBlank()) {
            reconciledSessions.remove(rawOwnerSessionId);
            sessionLocks.remove(rawOwnerSessionId);
        }
    }

    /** 仅供测试模拟 JVM 重启后内存状态清零。 */
    public void resetForTest() {
        reconciledSessions.clear();
        sessionLocks.clear();
    }

    /**
     * 针对单个真实会话执行幂等孤儿 teammate 恢复扫描与单条聚合通报。
     */
    public ReconcileOutcome reconcileSessionOnce(String rawOwnerSessionId) {
        String ownerSessionId = NotificationQueue.canonicalOwnerSessionKey(rawOwnerSessionId);
        if (ownerSessionId == null) {
            return ReconcileOutcome.of(Status.INVALID_SESSION, rawOwnerSessionId,
                "invalid or no-session ownerSessionId");
        }
        if (notificationQueue != null && notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId)) {
            return ReconcileOutcome.of(Status.SESSION_CLOSED, ownerSessionId,
                "session closed for task notifications");
        }

        Object lock = sessionLocks.computeIfAbsent(ownerSessionId, k -> new Object());
        synchronized (lock) {
            if (notificationQueue != null && notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId)) {
                return ReconcileOutcome.of(Status.SESSION_CLOSED, ownerSessionId,
                    "session closed for task notifications");
            }
            if (Boolean.TRUE.equals(reconciledSessions.get(ownerSessionId))) {
                return ReconcileOutcome.of(Status.ALREADY_RECONCILED, ownerSessionId,
                    "already reconciled in current JVM");
            }

            Path sessionDir = resolveSessionDirSafe(ownerSessionId);
            if (sessionDir == null || !Files.isDirectory(sessionDir.resolve(ownerSessionId))) {
                reconciledSessions.put(ownerSessionId, Boolean.TRUE);
                return ReconcileOutcome.of(Status.NO_SESSION_DIR, ownerSessionId,
                    "session directory does not exist");
            }

            if (agentNameRegistry != null) {
                try {
                    agentNameRegistry.rebuildRetiredFromTranscripts(ownerSessionId);
                } catch (Exception e) {
                    log.warn("[OrphanRecovery] 重建退役表失败（不阻断孤儿扫描）session={}: {}",
                        ownerSessionId, e.toString());
                }
            }

            Set<String> liveTeammates = collectLiveTeammates(ownerSessionId);
            long nowMs = clockMs.getAsLong();
            List<RetiredAgentRebuilder.OrphanTeammateCandidate> scanned =
                RetiredAgentRebuilder.scanOrphanTeammates(
                    sessionDir, ownerSessionId,
                    id -> liveTeammates.contains(id) || isRunningInBackgroundRunner(id, ownerSessionId),
                    nowMs);
            if (scanned.isEmpty()) {
                reconciledSessions.put(ownerSessionId, Boolean.TRUE);
                return ReconcileOutcome.of(Status.NONE, ownerSessionId, "no orphan teammates found");
            }

            // 读取主会话完整持久历史（MessageService.listRawForTranscript，无 UI 窗口、无 cap50）
            HistoryLoadResult historyLoad = loadFullHistory(ownerSessionId);
            if (historyLoad.sessionDeleted) {
                return ReconcileOutcome.of(Status.SESSION_CLOSED, ownerSessionId,
                    "session not found in persistence store");
            }

            List<RetiredAgentRebuilder.OrphanTeammateCandidate> candidates =
                filterPersistentlyNotified(scanned, historyLoad.messages);
            if (candidates.isEmpty()) {
                reconciledSessions.put(ownerSessionId, Boolean.TRUE);
                return ReconcileOutcome.of(Status.ALREADY_NOTIFIED_PERSISTENT, ownerSessionId,
                    "all scanned orphan teammates already persistently notified in session history");
            }

            boolean truncated = candidates.size() > ORPHAN_SUMMARY_LIMIT;
            int resumableCount = 0;
            int nonResumableCount = 0;
            for (RetiredAgentRebuilder.OrphanTeammateCandidate c : candidates) {
                if (c.resumable()) {
                    resumableCount++;
                } else {
                    nonResumableCount++;
                }
            }

            String xml = buildOrphanNotificationXml(candidates, liveTeammates, truncated,
                resumableCount, nonResumableCount);
            // 普通 17 参构造（trustedNotificationToken == null），绝不冒充受信 teammate_terminated
            NotificationQueue.QueueItem item = new NotificationQueue.QueueItem(
                xml,
                NotificationQueue.MODE_TASK_NOTIFICATION,
                NotificationQueue.Priority.NEXT,
                null,
                UUID.randomUUID().toString(),
                true,
                null,
                false,
                new NotificationQueue.MessageOrigin("task-notification", null),
                ownerSessionId,
                null, null, null, null, null, null, null
            );

            if (notificationQueue == null) {
                log.warn("[OrphanRecovery] NotificationQueue 未注入，未标记 reconciled session={} candidates={}",
                    ownerSessionId, candidates.size());
                return ReconcileOutcome.of(Status.ENQUEUE_FAILED, ownerSessionId,
                    "NotificationQueue not wired");
            }
            if (notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId)) {
                return ReconcileOutcome.of(Status.SESSION_CLOSED, ownerSessionId,
                    "session closed before enqueue");
            }

            boolean accepted;
            try {
                accepted = notificationQueue.tryEnqueuePendingNotification(item);
            } catch (Exception e) {
                log.warn("[OrphanRecovery] tryEnqueuePendingNotification 抛异常，未标记 reconciled session={}: {}",
                    ownerSessionId, e.toString());
                return ReconcileOutcome.of(Status.ENQUEUE_FAILED, ownerSessionId,
                    "enqueue threw: " + e.toString());
            }
            if (!accepted) {
                if (notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId)) {
                    return ReconcileOutcome.of(Status.SESSION_CLOSED, ownerSessionId,
                        "enqueue rejected because session is closed");
                }
                log.warn("[OrphanRecovery] tryEnqueuePendingNotification 返回 false，未标记 reconciled session={}",
                    ownerSessionId);
                return ReconcileOutcome.of(Status.ENQUEUE_FAILED, ownerSessionId,
                    "tryEnqueuePendingNotification returned false");
            }

            reconciledSessions.put(ownerSessionId, Boolean.TRUE);
            log.info("[OrphanRecovery] 已入队孤儿 teammate 聚合通报: session={} total={} resumable={} "
                    + "nonResumable={} truncated={}",
                ownerSessionId, candidates.size(), resumableCount, nonResumableCount, truncated);
            return ReconcileOutcome.notified(ownerSessionId, candidates.size(),
                resumableCount, nonResumableCount, truncated, item);
        }
    }

    private Path resolveSessionDirSafe(String ownerSessionId) {
        try {
            Function<String, Path> resolver = sessionDirResolver;
            return resolver != null ? resolver.apply(ownerSessionId) : null;
        } catch (Exception e) {
            log.warn("[OrphanRecovery] 解析 sessionDir 失败 session={}: {}", ownerSessionId, e.toString());
            return null;
        }
    }

    private Set<String> collectLiveTeammates(String ownerSessionId) {
        Set<String> live = new TreeSet<>();
        if (spawnInProcess != null) {
            InProcessTeammateTaskRegistry registry = spawnInProcess.registry();
            if (registry != null) {
                for (AutonomousAgentLoop loop : registry.listLoops()) {
                    if (isLoopLiveForOwner(loop, ownerSessionId)) {
                        String id = loop.taskState().identity().agentId();
                        if (id != null && !id.isBlank()) {
                            live.add(id);
                        }
                    }
                }
            }
        }
        return live;
    }

    private boolean isLoopLiveForOwner(AutonomousAgentLoop loop, String ownerSessionId) {
        if (loop == null || loop.taskState() == null || loop.taskState().identity() == null) {
            return false;
        }
        if (!NotificationQueue.matchesOwnerSession(loop.taskState().identity().parentSessionId(), ownerSessionId)) {
            return false;
        }
        if (loop.isAborted()) {
            return false;
        }
        String taskId = loop.taskState().taskId();
        if (backgroundTaskRunner != null && taskId != null && !taskId.isBlank()) {
            Optional<BackgroundTask> bt = backgroundTaskRunner.findTask(taskId)
                .or(() -> backgroundTaskRunner.getTask(taskId));
            if (bt.isPresent()) {
                return bt.get().status() == BackgroundTaskStatus.RUNNING;
            }
        }
        if (loop.isRunningInProcessTeammate()) {
            return true;
        }
        String agentId = loop.taskState().identity().agentId();
        if (backgroundTaskRunner != null && agentId != null && !agentId.isBlank()) {
            Optional<BackgroundTask> byAgent = backgroundTaskRunner.findTask(agentId)
                .or(() -> backgroundTaskRunner.getTask(agentId));
            if (byAgent.isPresent()) {
                return byAgent.get().status() == BackgroundTaskStatus.RUNNING;
            }
        }
        return true;
    }

    private boolean isRunningInBackgroundRunner(String agentId, String ownerSessionId) {
        if (backgroundTaskRunner == null || agentId == null || agentId.isBlank()) {
            return false;
        }
        Optional<BackgroundTask> bt = backgroundTaskRunner.findTask(agentId)
            .or(() -> backgroundTaskRunner.getTask(agentId));
        if (bt.isEmpty()) {
            return false;
        }
        BackgroundTask task = bt.get();
        if (task.status() != BackgroundTaskStatus.RUNNING) {
            return false;
        }
        if (task.type() != null && task.type() != TaskType.IN_PROCESS_TEAMMATE) {
            return false;
        }
        return task.sessionId() == null || NotificationQueue.matchesOwnerSession(task.sessionId(), ownerSessionId);
    }

    private record HistoryLoadResult(boolean sessionDeleted, List<ChatMessageDto> messages) {}

    private HistoryLoadResult loadFullHistory(String ownerSessionId) {
        AgentNameRecovery.MessageSource source = messageSourceOverride != null
            ? messageSourceOverride
            : (messageService != null ? messageService::listRawForTranscript : null);
        if (source == null) {
            return new HistoryLoadResult(false, List.of());
        }
        try {
            List<ChatMessageDto> list = source.load(ownerSessionId);
            return new HistoryLoadResult(false, list != null ? list : List.of());
        } catch (NotFoundException e) {
            log.info("[OrphanRecovery] 会话在 DB 中已不存在，中止孤儿通报 session={}", ownerSessionId);
            return new HistoryLoadResult(true, List.of());
        } catch (Exception e) {
            log.warn("[OrphanRecovery] 读取主会话完整历史失败（降级按无历史标记处理）session={}: {}",
                ownerSessionId, e.toString());
            return new HistoryLoadResult(false, List.of());
        }
    }

    /**
     * 按主会话 {@code seq ASC} 时序重放历史（对齐 CC {@code jwe}/{@code F.delete}），
     * 并叠加既有 sidecar {@code revivedAt}/{@code metaMtime}/{@code transcriptMtime > notifiedRow.createdAt}
     * 旁路兜底（覆盖 REST spawn / 异步重拉）。
     */
    static List<RetiredAgentRebuilder.OrphanTeammateCandidate> filterPersistentlyNotified(
            List<RetiredAgentRebuilder.OrphanTeammateCandidate> scanned,
            List<ChatMessageDto> history) {
        if (scanned == null || scanned.isEmpty()) {
            return List.of();
        }
        if (history == null || history.isEmpty()) {
            return scanned;
        }

        Map<String, ToolCallDto> toolCallById = new HashMap<>();
        for (ChatMessageDto m : history) {
            if (m == null || m.role() != Role.assistant || m.toolCalls() == null) {
                continue;
            }
            for (ToolCallDto tc : m.toolCalls()) {
                if (tc != null && tc.id() != null && !tc.id().isBlank()) {
                    toolCallById.put(tc.id().trim(), tc);
                }
            }
        }

        Set<String> seenTeammates = new HashSet<>();
        Map<String, Long> notifiedAtMsByAgent = new HashMap<>();
        long lastAggregateSummaryMs = Long.MIN_VALUE;
        Set<String> lastAggregateLiveExclusions = Collections.emptySet();
        Set<String> clearedAfterAggregate = new HashSet<>();

        for (ChatMessageDto m : history) {
            if (m == null) {
                continue;
            }
            if (m.role() == Role.tool && !m.isError()) {
                String spawnedOrResumed = extractSpawnedOrResumedTeammateId(m, toolCallById);
                if (spawnedOrResumed != null) {
                    seenTeammates.add(spawnedOrResumed);
                    notifiedAtMsByAgent.remove(spawnedOrResumed);
                    clearedAfterAggregate.add(spawnedOrResumed);
                }
                continue;
            }
            if (!isTrustedPersistedTaskNotificationRow(m)) {
                continue;
            }
            List<String> taskIds = extractTaskIds(m.content());
            if (taskIds.isEmpty()) {
                continue;
            }
            long rowMs = m.createdAt() != null ? m.createdAt().toInstant().toEpochMilli() : 0L;
            boolean hasAggregateTag = false;
            Set<String> liveExclusions = new HashSet<>();
            for (String tid : taskIds) {
                if (ORPHAN_SUMMARY_AGENT_TAG.equals(tid)) {
                    hasAggregateTag = true;
                } else if (tid.startsWith(ORPHAN_SUMMARY_LIVE_PREFIX)) {
                    String liveId = tid.substring(ORPHAN_SUMMARY_LIVE_PREFIX.length()).trim();
                    if (!liveId.isEmpty()) {
                        liveExclusions.add(liveId);
                    }
                }
            }
            if (hasAggregateTag) {
                for (String seenId : seenTeammates) {
                    if (!liveExclusions.contains(seenId)) {
                        notifiedAtMsByAgent.put(seenId, rowMs);
                    }
                }
                lastAggregateSummaryMs = Math.max(lastAggregateSummaryMs, rowMs);
                lastAggregateLiveExclusions = liveExclusions;
                clearedAfterAggregate.clear();
            }
            for (String tid : taskIds) {
                if (!tid.startsWith(ORPHAN_SUMMARY_PREFIX)) {
                    notifiedAtMsByAgent.put(tid, rowMs);
                }
            }
        }

        List<RetiredAgentRebuilder.OrphanTeammateCandidate> remaining = new ArrayList<>();
        for (RetiredAgentRebuilder.OrphanTeammateCandidate c : scanned) {
            long latestActivityMs = Math.max(c.revivedAtMs(),
                Math.max(c.metaLastModifiedMs(), c.lastModifiedMs()));
            Long notifiedAtMs = notifiedAtMsByAgent.get(c.agentId());
            if (notifiedAtMs == null
                    && lastAggregateSummaryMs != Long.MIN_VALUE
                    && !lastAggregateLiveExclusions.contains(c.agentId())
                    && !clearedAfterAggregate.contains(c.agentId())
                    && latestActivityMs >= 0L
                    && latestActivityMs <= lastAggregateSummaryMs) {
                // 旁路 REST spawn 在旧聚合摘要之前停止且未被排除
                notifiedAtMs = lastAggregateSummaryMs;
            }
            if (notifiedAtMs == null) {
                remaining.add(c);
                continue;
            }
            // 旁路兜底：revivedAt / metaMtime / transcriptMtime 严格晚于旧通报落库时间 → 新代际解除屏蔽
            if (latestActivityMs > notifiedAtMs) {
                remaining.add(c);
            }
        }
        return remaining;
    }

    /**
     * 严格识别边界（防人类文本/模型助手/file_read_synthetic/skill 注入等伪造屏蔽，同时兼容
     * legacy {@code queuedOrigin == null} 合法 idle 消费历史）：
     * <ol>
     *   <li>{@code role == Role.user && isMeta == true}；</li>
     *   <li>排除非通知元数据来源：{@code subtype} 必须为空（阻断 {@code file_read_synthetic}、
     *       {@code agent_message} 等）、{@code sourceToolUseID} 必须为空、{@code !isCompactSummary()}、
     *       {@code author} 仅允许 null/空/{@code "user"}、排除 {@code msg-slash-meta-}；</li>
     *   <li>{@code queuedOrigin == null || "task-notification".equals(queuedOrigin)}；</li>
     *   <li>正文必须完全由一个或多个顶层完整 {@code <task-notification>...</task-notification>}
     *       信封组成（仅允许块间空白，严禁子串 {@code contains} 命中外层 {@code <file-content>}
     *       或普通文本），且每个信封均含真实 {@code <task-id>}、{@code <status>}、{@code <summary>} 边界。</li>
     * </ol>
     */
    static boolean isTrustedPersistedTaskNotificationRow(ChatMessageDto m) {
        if (m == null || m.role() != Role.user || !m.isMeta()) {
            return false;
        }
        if (m.subtype() != null && !m.subtype().isBlank()) {
            return false;
        }
        if (m.sourceToolUseID() != null && !m.sourceToolUseID().isBlank()) {
            return false;
        }
        if (m.isCompactSummary()) {
            return false;
        }
        if (m.author() != null && !m.author().isBlank() && !"user".equalsIgnoreCase(m.author().trim())) {
            return false;
        }
        if (m.id() != null && m.id().startsWith("msg-slash-meta-")) {
            return false;
        }
        String origin = m.queuedOrigin();
        if (origin != null && !"task-notification".equals(origin)) {
            return false;
        }
        return hasStrictTaskNotificationEnvelopes(m.content());
    }

    /**
     * 校验文本是否严格由一个或多个完整顶层 {@code <task-notification>...</task-notification>} 块构成，
     * 不含任何外层包装标签或普通文本，且每个块都具备完整结构字段（{@code <task-id>} + {@code <status>}
     * + {@code <summary>}）。
     */
    static boolean hasStrictTaskNotificationEnvelopes(String content) {
        if (content == null) {
            return false;
        }
        String trimmed = content.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        int pos = 0;
        int len = trimmed.length();
        int blockCount = 0;
        while (pos < len) {
            while (pos < len && Character.isWhitespace(trimmed.charAt(pos))) {
                pos++;
            }
            if (pos >= len) {
                break;
            }
            if (!trimmed.startsWith(TASK_NOTIFICATION_OPEN, pos)) {
                return false;
            }
            int bodyStart = pos + TASK_NOTIFICATION_OPEN.length();
            int closeIdx = trimmed.indexOf(TASK_NOTIFICATION_CLOSE, bodyStart);
            if (closeIdx < 0) {
                return false;
            }
            // 禁止嵌套/断裂的未闭合 <task-notification>
            int nestedOpen = trimmed.indexOf(TASK_NOTIFICATION_OPEN, bodyStart);
            if (nestedOpen >= 0 && nestedOpen < closeIdx) {
                return false;
            }
            String body = trimmed.substring(bodyStart, closeIdx);
            if (!hasCompleteNotificationEnvelopeFields(body)) {
                return false;
            }
            blockCount++;
            pos = closeIdx + TASK_NOTIFICATION_CLOSE.length();
        }
        return blockCount > 0;
    }

    private static boolean hasCompleteNotificationEnvelopeFields(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        return hasNonEmptyXmlTag(body, "task-id")
            && hasNonEmptyXmlTag(body, "status")
            && hasNonEmptyXmlTag(body, "summary");
    }

    private static boolean hasNonEmptyXmlTag(String body, String tag) {
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int start = body.indexOf(open);
        if (start < 0) {
            return false;
        }
        int valueStart = start + open.length();
        int end = body.indexOf(close, valueStart);
        if (end < 0) {
            return false;
        }
        return !body.substring(valueStart, end).isBlank();
    }

    static List<String> extractTaskIds(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        Matcher matcher = TASK_ID_PATTERN.matcher(content);
        while (matcher.find()) {
            String raw = matcher.group(1);
            if (raw != null && !raw.isBlank()) {
                ids.add(raw.trim());
            }
        }
        return ids;
    }

    /**
     * 严格按 {@code assistant.toolCalls} 的合法工具名（{@code Agent}/{@code Task} 或 {@code SendMessage}）
     * 与 {@code toolCallId} 关联提取真实成功 spawn/resume 的 teammateId；
     * {@code Bash}/{@code Read} 等任意其它工具输出或无配对 {@code toolCallId} 一律无权解除屏蔽。
     */
    static String extractSpawnedOrResumedTeammateId(
            ChatMessageDto m, Map<String, ToolCallDto> toolCallById) {
        if (m == null || m.role() != Role.tool || m.isError() || toolCallById == null) {
            return null;
        }
        String callId = m.toolCallId();
        if (callId == null || callId.isBlank()) {
            return null;
        }
        ToolCallDto call = toolCallById.get(callId.trim());
        if (call == null || Boolean.TRUE.equals(call.isError()) || call.name() == null) {
            return null;
        }
        String toolName = call.name().trim();
        boolean isSpawnTool = SPAWN_TOOL_NAMES.contains(toolName);
        boolean isSendMessageTool = SEND_MESSAGE_TOOL_NAME.equals(toolName);
        if (!isSpawnTool && !isSendMessageTool) {
            return null;
        }
        JsonNode root = parseJsonObjectQuiet(m.content());
        if (root == null && m.structuredOutput() != null && !m.structuredOutput().isEmpty()) {
            try {
                root = JSON.valueToTree(m.structuredOutput());
            } catch (Exception ignore) {
                root = null;
            }
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        if (isSpawnTool) {
            String status = textOrNull(root, "status");
            if ("teammate_spawned".equals(status)) {
                String id = textOrNull(root, "agent_id");
                if (id == null) {
                    id = textOrNull(root, "teammate_id");
                }
                return id;
            }
            return null;
        }
        // SendMessage 成功唤醒/重拉：排除仅 queued 或 stranded_retry_scheduled 尚未真实拉起
        if (root.path("success").asBoolean(false)) {
            String delivery = textOrNull(root, "delivery");
            if ("queued".equals(delivery) || "stranded_retry_scheduled".equals(delivery)) {
                return null;
            }
            String agentId = textOrNull(root, "agentId");
            if (agentId == null) {
                agentId = textOrNull(root, "resumedAgentId");
            }
            if (agentId == null) {
                agentId = textOrNull(root, "revivedAgentId");
            }
            if (agentId != null && agentId.contains("@")) {
                return agentId;
            }
        }
        return null;
    }

    private static JsonNode parseJsonObjectQuiet(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(trimmed);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String v = node.get(field).asText(null);
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static String buildOrphanNotificationXml(
            List<RetiredAgentRebuilder.OrphanTeammateCandidate> candidates,
            Set<String> liveTeammates,
            boolean truncated,
            int resumableCount,
            int nonResumableCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("<task-notification>\n");
        if (truncated) {
            sb.append("<task-id>").append(ORPHAN_SUMMARY_AGENT_TAG).append("</task-id>\n");
            if (liveTeammates != null) {
                for (String liveId : new LinkedHashSet<>(liveTeammates)) {
                    if (liveId != null && !liveId.isBlank()) {
                        sb.append("<task-id>").append(ORPHAN_SUMMARY_LIVE_PREFIX)
                            .append(escapeXml(liveId)).append("</task-id>\n");
                    }
                }
            }
            sb.append("<task-type>in_process_teammate</task-type>\n");
            sb.append("<status>failed</status>\n");
            sb.append("<summary>Orphaned teammates summary: ").append(candidates.size())
                .append(" teammates stopped unexpectedly (showing first ")
                .append(ORPHAN_SUMMARY_LIMIT).append(")</summary>\n");
            sb.append("<result>");
            int limit = Math.min(ORPHAN_SUMMARY_LIMIT, candidates.size());
            for (int i = 0; i < limit; i++) {
                RetiredAgentRebuilder.OrphanTeammateCandidate c = candidates.get(i);
                sb.append("- ").append(escapeXml(c.agentId()))
                    .append(" (failed)\n");
            }
            int more = candidates.size() - limit;
            if (more > 0) {
                sb.append("... and ").append(more).append(" more");
            }
            sb.append("</result>\n");
        } else {
            for (RetiredAgentRebuilder.OrphanTeammateCandidate c : candidates) {
                sb.append("<task-id>").append(escapeXml(c.agentId())).append("</task-id>\n");
            }
            sb.append("<task-type>in_process_teammate</task-type>\n");
            sb.append("<status>").append(resumableCount > 0 ? "stopped" : "failed").append("</status>\n");
            sb.append("<summary>Orphaned teammates detected (").append(candidates.size())
                .append("): ").append(resumableCount).append(" resumable within 48h, ")
                .append(nonResumableCount).append(" non-resumable</summary>\n");
            sb.append("<result>");
            for (RetiredAgentRebuilder.OrphanTeammateCandidate c : candidates) {
                sb.append("- ").append(escapeXml(c.agentId())).append(": ");
                if (c.resumable()) {
                    sb.append("stopped (resumable within 48h via SendMessage)");
                } else {
                    String reason = c.stoppedByUser()
                        ? "stoppedByUser"
                        : (!c.hasNonEmptyTranscript() ? "missing/empty transcript" : "expired (>=48h)");
                    sb.append("failed (non-resumable: ").append(reason).append(")");
                }
                sb.append('\n');
            }
            sb.append("</result>\n");
        }
        sb.append("</task-notification>");
        return sb.toString();
    }

    private static String escapeXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
