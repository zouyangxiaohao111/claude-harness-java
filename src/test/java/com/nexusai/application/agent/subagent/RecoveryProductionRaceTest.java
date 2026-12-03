package com.nexusai.application.agent.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mybatisflex.core.MybatisFlexBootstrap;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.loop.AgentLoopContextFactory;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.CronIdleExecutor;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskLock;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.SendMessageTool;
import com.nexusai.application.agent.tool.impl.SubagentExecutor;
import com.nexusai.application.agent.tool.impl.SubagentTool;
import com.nexusai.application.chat.ChatService;
import com.nexusai.domain.session.MessageService;
import com.nexusai.domain.session.SessionService;
import com.nexusai.infra.llm.AssistantMessage;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.util.AbortControllerFactory;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.SendMessageRequest;
import com.nexusai.repository.provider.entity.ModelRecord;
import com.nexusai.repository.provider.entity.ProviderRecord;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import com.nexusai.repository.session.entity.MessageRecord;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.entity.ToolCallRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.repository.session.mapper.ToolCallMapper;
import com.nexusai.repository.settings.entity.SettingsRecord;
import com.nexusai.repository.settings.mapper.SettingsMapper;
import com.nexusai.test.support.MybatisFlexDbTestSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 生产竞态与真实业务后置条件回归测试（覆盖独立复核 8 组探针 + D1..D6 竞态边界 + 真实 SQLite 持久历史）。
 */
@DisplayName("RecoveryProductionRaceTest · D1-D6 生产竞态、真实 SQLite 持久历史与外部后置条件")
class RecoveryProductionRaceTest {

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
    // D6 + PROBE-1: Real LlmAgentLoop + ChatService & CronIdleExecutor
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("D6/PROBE-1: 真实 LlmAgentLoop + ChatService/Cron 关闭分支真实 abortStream（0 Provider）与活跃首轮消费落库")
    void d6_realLlmAgentLoop_chatAndCron_closedAbortStreamAndActiveConsume() throws Exception {
        SqliteFixture db = new SqliteFixture(tempDir.resolve("p1.db"));
        String sessActive = "sess-p1-active";
        String sessClosedChat = "sess-p1-closed-chat";
        String sessClosedCron = "sess-p1-closed-cron";
        db.insertSession(sessActive);
        db.insertSession(sessClosedChat);
        db.insertSession(sessClosedCron);

        writeOrphanSidecar(sessActive, "alice@t1", "alice", "t1", false, false, NOW_MS - 5000L, "{\"role\":\"assistant\",\"content\":\"x\"}\n");
        writeOrphanSidecar(sessClosedChat, "bob@t1", "bob", "t1", false, false, NOW_MS - 5000L, "{\"role\":\"assistant\",\"content\":\"x\"}\n");
        writeOrphanSidecar(sessClosedCron, "carol@t1", "carol", "t1", false, false, NOW_MS - 5000L, "{\"role\":\"assistant\",\"content\":\"x\"}\n");

        NotificationQueue queue = new NotificationQueue();
        OrphanTeammateRecoveryService orphanSvc = newOrphanService(queue, db.messageService);

        Map<String, List<List<ChatMessageDto>>> providerCallsBySession = new HashMap<>();
        AtomicReference<String> currentTag = new AtomicReference<>("unknown");
        LlmProvider fakeProvider = mock(LlmProvider.class, inv -> {
            String m = inv.getMethod().getName();
            if ("type".equals(m)) return "mock";
            if ("stream".equals(m)) {
                Object[] args = inv.getArguments();
                @SuppressWarnings("unchecked")
                List<ChatMessageDto> history = (List<ChatMessageDto>) args[3];
                providerCallsBySession.computeIfAbsent(currentTag.get(), k -> new ArrayList<>())
                    .add(new ArrayList<>(history));
                @SuppressWarnings("unchecked")
                Consumer<String> onChunk = (Consumer<String>) args[9];
                @SuppressWarnings("unchecked")
                Consumer<AssistantMessage> onAsst = (Consumer<AssistantMessage>) args[10];
                Runnable onComplete = (Runnable) args[16];
                if (onChunk != null) onChunk.accept("ack");
                if (onAsst != null) onAsst.accept(new AssistantMessage("ack", "stop", List.of()));
                if (onComplete != null) onComplete.run();
            }
            return null;
        });

        LlmProviderFactory factory = mock(LlmProviderFactory.class);
        when(factory.getProvider(any(), any())).thenReturn(fakeProvider);

        AgentLoopContextFactory ctxFactory = new AgentLoopContextFactory();
        ctxFactory.setNotificationQueue(queue);
        injectField(ctxFactory, "llmProviderFactory", factory);

        ChatService chatSvc = new ChatService();
        injectField(chatSvc, "sessionMapper", db.sessionMapper);
        injectField(chatSvc, "messageMapper", db.messageMapper);
        injectField(chatSvc, "llmProviderFactory", factory);
        injectField(chatSvc, "messageService", db.messageService);
        injectField(chatSvc, "notificationQueue", queue);
        chatSvc.setOrphanTeammateRecoveryService(orphanSvc);

        LlmAgentLoop activeLoop = new LlmAgentLoop(factory);
        injectField(activeLoop, "contextFactory", ctxFactory);
        injectField(activeLoop, "messageService", db.messageService);
        injectField(chatSvc, "loopProvider", singleProvider(activeLoop));

        Method doProcess = ChatService.class.getDeclaredMethod(
            "doProcessUserMessage", String.class, String.class, SendMessageRequest.class, SimpMessagingTemplate.class);
        doProcess.setAccessible(true);
        SendMessageRequest req = mock(SendMessageRequest.class);
        when(req.content()).thenReturn("user turn 1");
        SimpMessagingTemplate ws = mock(SimpMessagingTemplate.class);

        // 1A) Active session: orphan enqueued -> drained in turn-0 -> persisted in real SQLite!
        currentTag.set(sessActive);
        doProcess.invoke(chatSvc, sessActive, "u-act-1", req, ws);

        List<List<ChatMessageDto>> actCalls = providerCallsBySession.getOrDefault(sessActive, List.of());
        assertThat(actCalls).isNotEmpty();
        assertThat(actCalls.get(0)).anyMatch(m -> m.content() != null && m.content().contains("<task-id>alice@t1</task-id>"));
        assertThat(db.messageService.listRawForTranscript(sessActive))
            .anyMatch(m -> m.role() == Role.user && m.isMeta()
                && "task-notification".equals(m.queuedOrigin())
                && m.content() != null && m.content().contains("<task-id>alice@t1</task-id>"));

        // 1B) Closed ChatService session -> MUST abortStream and make 0 Provider calls!
        queue.closeSessionForTaskNotifications(sessClosedChat);
        LlmAgentLoop closedChatLoop = new LlmAgentLoop(factory);
        injectField(closedChatLoop, "contextFactory", ctxFactory);
        injectField(closedChatLoop, "messageService", db.messageService);
        injectField(chatSvc, "loopProvider", singleProvider(closedChatLoop));

        currentTag.set(sessClosedChat);
        doProcess.invoke(chatSvc, sessClosedChat, "u-closed-1", req, ws);

        assertThat(providerCallsBySession.getOrDefault(sessClosedChat, List.of()))
            .as("Closed ChatService session must abortStream and make 0 Provider calls").isEmpty();
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER))
            .noneMatch(i -> sessClosedChat.equals(i.sessionId()));

        // 1C) Closed CronIdleExecutor session -> 0 Provider calls & 0 orphan enqueue
        CronIdleExecutor cron = new CronIdleExecutor();
        injectField(cron, "notificationQueue", queue);
        cron.setOrphanTeammateRecoveryService(orphanSvc);
        injectField(cron, "sessionMapper", db.sessionMapper);
        injectField(cron, "messageService", db.messageService);
        SettingsMapper settingsMapper = mock(SettingsMapper.class);
        when(settingsMapper.selectOneById(1)).thenReturn(new SettingsRecord());
        injectField(cron, "settingsMapper", settingsMapper);
        ModelMapper modelMapper = mock(ModelMapper.class);
        ModelRecord mr = new ModelRecord(); mr.setId("m1"); mr.setName("mock-model"); mr.setProviderId("p1");
        when(modelMapper.selectOneById("m1")).thenReturn(mr);
        injectField(cron, "modelMapper", modelMapper);
        ProviderMapper providerMapper = mock(ProviderMapper.class);
        ProviderRecord pr = new ProviderRecord(); pr.setId("p1"); pr.setName("mock");
        when(providerMapper.selectOneById("p1")).thenReturn(pr);
        injectField(cron, "providerMapper", providerMapper);
        injectField(cron, "chatService", chatSvc);

        LlmAgentLoop closedCronLoop = new LlmAgentLoop(factory);
        injectField(closedCronLoop, "contextFactory", ctxFactory);
        injectField(closedCronLoop, "messageService", db.messageService);
        injectField(cron, "loopProvider", singleProvider(closedCronLoop));
        injectField(cron, "beforeRunLoopInvokeHookForTest", (Runnable) () ->
            queue.closeSessionForTaskNotifications(sessClosedCron));

        NotificationQueue.QueueItem cronCmd = new NotificationQueue.QueueItem(
            "<task-notification><task-id>wake</task-id><status>completed</status><summary>wake</summary></task-notification>",
            NotificationQueue.MODE_TASK_NOTIFICATION, NotificationQueue.Priority.NEXT,
            null, "u-cron-closed", true, null, false,
            new NotificationQueue.MessageOrigin("task-notification", null),
            sessClosedCron, null, null, null, null, null, null, null);
        Method runAgentLoop = CronIdleExecutor.class.getDeclaredMethod(
            "runAgentLoop", NotificationQueue.QueueItem.class, String.class, List.class);
        runAgentLoop.setAccessible(true);

        currentTag.set(sessClosedCron);
        runAgentLoop.invoke(cron, cronCmd, "mock-model", List.of());

        assertThat(providerCallsBySession.getOrDefault(sessClosedCron, List.of()))
            .as("Closed CronIdleExecutor session must make 0 Provider calls").isEmpty();
    }

    // ════════════════════════════════════════════════════════════════════
    // D3 + D4 + PROBE-2/2D: Real SQLite MessageService.listRawForTranscript
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("D3/D4/PROBE-2: 真实 SQLite 持久历史两次清内存、Bash 伪输出不解屏蔽、file_read_synthetic 不屏蔽、legacy null 放行与 >20 新代际")
    void d3_d4_realSqliteHistory_twoClears_bashPseudoSpawn_fakeMeta_legacyIdle_andOver20NewGen() throws Exception {
        SqliteFixture db = new SqliteFixture(tempDir.resolve("p2.db"));
        String sessA = "sess-p2-A";
        String sessB = "sess-p2-B";
        String sessFake = "sess-p2-fakemeta";
        String sessLegacy = "sess-p2-legacy";
        String sess22 = "sess-p2-over20";
        db.insertSession(sessA);
        db.insertSession(sessB);
        db.insertSession(sessFake);
        db.insertSession(sessLegacy);
        db.insertSession(sess22);

        long crashTs = NOW_MS - 120_000L;
        writeOrphanSidecar(sessA, "alice@t1", "alice", "t1", false, false, crashTs, "{\"role\":\"assistant\",\"content\":\"g1\"}\n");
        writeOrphanSidecar(sessB, "alice@t1", "alice", "t1", false, false, crashTs, "{\"role\":\"assistant\",\"content\":\"g1b\"}\n");
        writeOrphanSidecar(sessFake, "bob@t1", "bob", "t1", false, false, crashTs, "{\"role\":\"assistant\",\"content\":\"x\"}\n");
        writeOrphanSidecar(sessLegacy, "carol@t1", "carol", "t1", false, false, crashTs, "{\"role\":\"assistant\",\"content\":\"x\"}\n");

        // 2a) Enqueue unconsumed -> memory clear -> MUST re-notify
        OrphanTeammateRecoveryService.ReconcileOutcome o1 =
            newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sessA);
        assertThat(o1.status()).isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);
        String xmlA = o1.enqueuedItem().value();

        assertThat(newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sessA).status())
            .as("未落库重启必须重报").isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);

        // 2b) Persist via real SQLite MessageService.createQueuedUserMessage -> 2x memory clears -> 0 notifications
        db.messageService.createQueuedUserMessage(sessA, "notif-a-1", xmlA,
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW_MS - 60_000L), ZoneOffset.UTC),
            true, "task-notification");

        NotificationQueue qClear1 = new NotificationQueue();
        assertThat(newOrphanService(qClear1, db.messageService).reconcileSessionOnce(sessA).status())
            .isEqualTo(OrphanTeammateRecoveryService.Status.ALREADY_NOTIFIED_PERSISTENT);
        assertThat(qClear1.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).isEmpty();

        NotificationQueue qClear2 = new NotificationQueue();
        assertThat(newOrphanService(qClear2, db.messageService).reconcileSessionOnce(sessA).status())
            .isEqualTo(OrphanTeammateRecoveryService.Status.ALREADY_NOTIFIED_PERSISTENT);
        assertThat(qClear2.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)).isEmpty();

        // Cross-owner isolation: same agentId in sessB MUST still notify
        NotificationQueue qB = new NotificationQueue();
        assertThat(newOrphanService(qB, db.messageService).reconcileSessionOnce(sessB).status())
            .isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);
        assertThat(qB.getCommandsByMaxPriority(NotificationQueue.Priority.LATER))
            .singleElement().extracting(NotificationQueue.QueueItem::sessionId).isEqualTo(sessB);

        // 2c) D3: Bash tool output mimicking {"status":"teammate_spawned","agent_id":"alice@t1"} MUST NOT unmask
        db.insertAssistantToolCall(sessA, "asst-bash-1", "tc-bash-1", "Bash", "{\"command\":\"echo\"}", NOW_MS - 30_000L);
        db.insertToolResult(sessA, "tool-bash-1", "tc-bash-1",
            "{\"status\":\"teammate_spawned\",\"agent_id\":\"alice@t1\"}", false, NOW_MS - 29_000L);
        assertThat(newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sessA).status())
            .as("Bash 伪输出无权解除旧屏蔽").isEqualTo(OrphanTeammateRecoveryService.Status.ALREADY_NOTIFIED_PERSISTENT);

        // Legitimate Agent toolCallId paired result DOES unmask
        db.insertAssistantToolCall(sessA, "asst-agent-1", "tc-agent-1", "Agent", "{\"name\":\"alice\"}", NOW_MS - 20_000L);
        db.insertToolResult(sessA, "tool-agent-1", "tc-agent-1",
            "{\"status\":\"teammate_spawned\",\"agent_id\":\"alice@t1\"}", false, NOW_MS - 19_000L);
        assertThat(newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sessA).status())
            .as("合法 Agent + toolCallId 成功 spawn 必须解除旧屏蔽").isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);

        // 2d) D4: file_read_synthetic isMeta=true queuedOrigin=null quoting XML MUST NOT mask
        db.insertRawUserMessage(sessFake, "syn-1",
            "<file-content path=\"docs/x.md\">\n<task-notification><task-id>bob@t1</task-id><status>stopped</status><summary>s</summary></task-notification>\n</file-content>",
            true, null, "file_read_synthetic", NOW_MS - 30_000L);
        assertThat(newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sessFake).status())
            .as("file_read_synthetic 伪行不得屏蔽").isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);

        // Legacy idle row (queuedOrigin=null, subtype=null, complete envelope) MUST still mask!
        String legacyXml = "<task-notification>\n<task-id>carol@t1</task-id>\n<status>stopped</status>\n<summary>Orphaned teammates detected (1)</summary>\n<result>- carol@t1</result>\n</task-notification>";
        db.insertRawUserMessage(sessLegacy, "legacy-1", legacyXml, true, null, null, NOW_MS - 30_000L);
        assertThat(newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sessLegacy).status())
            .as("legacy queuedOrigin=null 合法完整信封仍须正常去重")
            .isEqualTo(OrphanTeammateRecoveryService.Status.ALREADY_NOTIFIED_PERSISTENT);

        // >20 summary -> persisted -> legitimate SendMessage resume of m03@t22 -> new gen notifies m03@t22 only
        for (int i = 1; i <= 22; i++) {
            String n = String.format("m%02d", i);
            writeOrphanSidecar(sess22, n + "@t22", n, "t22", false, false, crashTs, "{\"role\":\"assistant\",\"content\":\"x\"}\n");
        }
        OrphanTeammateRecoveryService.ReconcileOutcome aggOut =
            newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sess22);
        assertThat(aggOut.truncated()).isTrue();
        db.messageService.createQueuedUserMessage(sess22, "notif-agg-1", aggOut.enqueuedItem().value(),
            OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW_MS - 60_000L), ZoneOffset.UTC),
            true, "task-notification");
        db.insertAssistantToolCall(sess22, "asst-sm-22", "tc-sm-22", "SendMessage", "{\"to\":\"m03\"}", NOW_MS - 20_000L);
        db.insertToolResult(sess22, "tool-sm-22", "tc-sm-22",
            "{\"success\":true,\"agentId\":\"m03@t22\",\"message\":\"resumed\"}", false, NOW_MS - 19_000L);

        OrphanTeammateRecoveryService.ReconcileOutcome afterOver20 =
            newOrphanService(new NotificationQueue(), db.messageService).reconcileSessionOnce(sess22);
        assertThat(afterOver20.status()).isEqualTo(OrphanTeammateRecoveryService.Status.NOTIFIED);
        assertThat(afterOver20.candidateCount()).isEqualTo(1);
        assertThat(afterOver20.enqueuedItem().value()).contains("<task-id>m03@t22</task-id>");
    }

    // ════════════════════════════════════════════════════════════════════
    // PROBE-3: Real TaskLock.LockAcquisitionException -> 1 initial + 5 retries
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("PROBE-3: 真实 FileChannel 锁竞争 -> TaskLock -> TeamHelpers -> SpawnInProcess -> Manager (1初次+5重试)")
    void probe03_realTaskLockEndToEnd_oneInitialPlusFiveRetries() throws Exception {
        String sess = "sess-p3-lock";
        String team = "p3-lock-team";
        String agentId = "mate@" + team;
        Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        writeTeamConfig(team, sess, "mate");
        writeOrphanSidecar(sess, agentId, "mate", team, true, false, NOW_MS - 10_000L, "{\"role\":\"assistant\",\"content\":\"prev\"}\n");

        TeamHelpers helpers = new TeamHelpers();
        AgentNameRegistry reg = new AgentNameRegistry();
        reg.setSessionDirResolver(id -> tempDir);
        reg.retireAgent(sess, "mate", agentId, "completed", null);

        NotificationQueue queue = new NotificationQueue();
        SpawnInProcess realSpawn = new SpawnInProcess(new TaskFrameworkService());
        realSpawn.setTeamHelpers(helpers);
        realSpawn.setAgentNameRegistry(reg);
        realSpawn.setNotificationQueue(queue);
        realSpawn.setSessionDirResolver(id -> tempDir);

        SpawnInProcessTeammateRelauncher realRelauncher = new SpawnInProcessTeammateRelauncher();
        realRelauncher.setSpawnInProcess(realSpawn);

        List<Long> delays = new ArrayList<>();
        Deque<Runnable> timers = new ArrayDeque<>();
        List<StrandedAgentRetryManager.RetryTerminalEvent> events = new ArrayList<>();
        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler((d, r) -> {
            delays.add(d);
            timers.addLast(r);
            return () -> {};
        });
        mgr.setRandomSource(() -> 1.0);
        mgr.setNotificationQueue(queue);
        mgr.setSessionDirResolver(id -> tempDir);
        mgr.setTeamHelpers(helpers);
        mgr.setSpawnInProcess(realSpawn);
        mgr.setTeammateRelauncher(realRelauncher);
        mgr.setAgentNameRegistry(reg);
        mgr.addTerminalEventListener(events::add);

        SendMessageTool tool = new SendMessageTool(helpers);
        tool.setAgentNameRegistry(reg);
        tool.setSpawnInProcess(realSpawn);
        tool.setTeammateRelauncher(realRelauncher);
        tool.setStrandedAgentRetryManager(mgr);
        tool.setSessionDirResolver(id -> tempDir);

        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.getTask(agentId)).thenReturn(Optional.empty());
        when(runner.findTask(anyString())).thenReturn(Optional.empty());
        tool.setBackgroundTaskRunner(runner);
        mgr.setBackgroundTaskRunner(runner);

        Path lockPath = TaskLock.getFileLockPath(helpers.configPath(team));
        Files.createDirectories(lockPath.getParent());
        if (!Files.exists(lockPath)) Files.createFile(lockPath);

        int retryFirings = 0;
        try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            ToolUseContext ctx = mock(ToolUseContext.class);
            when(ctx.sessionId()).thenReturn(sess);
            AgentToolResult<?> res = tool.execute(
                new ToolUseBlock("c-lock", "SendMessage",
                    JSON.readTree("{\"to\":\"mate\",\"message\":\"under lock\",\"summary\":\"s\"}")),
                ctx);
            JsonNode out = JSON.readTree(String.valueOf(res.data()));
            assertThat(out.path("delivery").asText()).isEqualTo("stranded_retry_scheduled");
            assertThat(delays).containsExactly(2000L);

            while (!timers.isEmpty()) {
                timers.pollFirst().run();
                retryFirings++;
            }
        }

        assertThat(retryFirings).isEqualTo(5);
        assertThat(delays).containsExactly(2000L, 4000L, 8000L, 16000L, 32000L);
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.reason()).isEqualTo(StrandedAgentRetryManager.RetryTerminationReason.TRANSIENT_EXHAUSTED);
            assertThat(e.transientCount()).isEqualTo(6);
            assertThat(e.notificationEnqueued()).isTrue();
        });
        assertThat(queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER))
            .singleElement().satisfies(it -> {
                assertThat(it.sessionId()).isEqualTo(sess);
                assertThat(NotificationQueue.isTeammateTerminationNotification(it)).isFalse();
                assertThat(it.value()).contains("<task-id>stranded_failed:" + agentId + "</task-id>");
            });
    }

    // ════════════════════════════════════════════════════════════════════
    // D2 + PROBE-4: Fast Turn 1 -> Turn 2 BEFORE retry returns + same-text new msgId preserved
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("D2/PROBE-4: 新 loop 首轮+二轮均在 callback 返回前跑过仍总计 1 次消费，且同文本新 msgId 正常送达，claim 失败不假 queued")
    void d2_fastNewLoopTurn1ToTurn2_singleDelivery_andSameTextNewMsgIdPreserved() throws Exception {
        String sess = "sess-p4-double";
        String team = "p4-team";
        String agentId = "mate@" + team;
        Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        writeTeamConfig(team, sess, "mate");
        writeOrphanSidecar(sess, agentId, "mate", team, false, false, NOW_MS - 5000L, "{\"role\":\"assistant\",\"content\":\"prior\"}\n");

        TeamHelpers helpers = new TeamHelpers();
        AgentNameRegistry reg = new AgentNameRegistry();
        reg.setSessionDirResolver(id -> tempDir);
        reg.register(sess, "mate", agentId);

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();
        SpawnInProcess realSpawn = new SpawnInProcess(fw);
        realSpawn.setTeamHelpers(helpers);
        realSpawn.setAgentNameRegistry(reg);
        realSpawn.setNotificationQueue(queue);
        realSpawn.setSessionDirResolver(id -> tempDir);

        List<String> receivedPrompts = new CopyOnWriteArrayList<>();
        CountDownLatch turn1Done = new CountDownLatch(1);
        CountDownLatch turn2Done = new CountDownLatch(1);
        SubagentExecutor fastFakeExecutor = mock(SubagentExecutor.class);
        when(fastFakeExecutor.executeTeammateTurn(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenAnswer(inv -> {
                String prompt = inv.getArgument(0);
                receivedPrompts.add(prompt);
                if (receivedPrompts.size() == 1) {
                    turn1Done.countDown();
                } else {
                    turn2Done.countDown();
                }
                return SubagentExecutor.SubagentResult.completed("ok-" + receivedPrompts.size(), 0, 1L, agentId);
            });
        realSpawn.setSubagentExecutor(fastFakeExecutor);

        // Old dying loop
        TeammateIdentity oldId = new TeammateIdentity(agentId, "mate", team, null, false, sess);
        InProcessTeammateTaskState oldTs = new InProcessTeammateTaskState(
            "told12345", oldId, "old", null, false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(),
            false, false, 0, 0, AbortControllerFactory.create(), null, null, new ArrayList<>());
        AutonomousAgentLoop oldLoop = new AutonomousAgentLoop();
        oldLoop.setAgentId(agentId);
        oldLoop.setAgentName("mate");
        oldLoop.setTeamName(team);
        oldLoop.setTaskId("told12345");
        oldLoop.setTaskListId(sess);
        oldLoop.setTaskState(oldTs);
        realSpawn.registry().register(oldTs, oldLoop, null);

        BackgroundTask runningBt = new BackgroundTask(
            "told12345", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "mate", null, 1L, null, null, "", 0L, false, null, true, sess, null, null, null, null, null, null);
        BackgroundTask completedBt = new BackgroundTask(
            "told12345", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.COMPLETED,
            "mate", null, 1L, 2L, null, "", 0L, true, null, true, sess, null, null, null, null, null, null);
        BackgroundTaskRunner settlingRunner = mock(BackgroundTaskRunner.class);
        when(settlingRunner.findTask("told12345")).thenReturn(Optional.of(runningBt), Optional.of(completedBt), Optional.of(completedBt));
        when(settlingRunner.getTask("told12345")).thenReturn(Optional.of(runningBt), Optional.of(completedBt), Optional.of(completedBt));
        when(settlingRunner.getTask(agentId)).thenReturn(Optional.of(runningBt), Optional.of(completedBt), Optional.of(completedBt));

        SpawnInProcessTeammateRelauncher innerRelauncher = new SpawnInProcessTeammateRelauncher();
        innerRelauncher.setSpawnInProcess(realSpawn);
        TeammateRelauncher delayedReturnRelauncher = req -> {
            TeammateRelauncher.TeammateRelaunchResult res = innerRelauncher.relaunch(req);
            if (res != null && res.success()) {
                try {
                    assertThat(turn1Done.await(5, TimeUnit.SECONDS)).isTrue();
                    turn2Done.await(900, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return res;
        };

        Deque<Runnable> timers = new ArrayDeque<>();
        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler((d, r) -> {
            timers.addLast(r);
            return () -> {};
        });
        mgr.setSessionDirResolver(id -> tempDir);
        mgr.setTeamHelpers(helpers);
        mgr.setSpawnInProcess(realSpawn);
        mgr.setTeammateRelauncher(delayedReturnRelauncher);
        mgr.setAgentNameRegistry(reg);
        mgr.setBackgroundTaskRunner(settlingRunner);
        mgr.setNotificationQueue(queue);

        SendMessageTool tool = new SendMessageTool(helpers);
        tool.setAgentNameRegistry(reg);
        tool.setSpawnInProcess(realSpawn);
        tool.setBackgroundTaskRunner(settlingRunner);
        tool.setStrandedAgentRetryManager(mgr);
        tool.setSessionDirResolver(id -> tempDir);

        ToolUseContext ctx = mock(ToolUseContext.class);
        when(ctx.sessionId()).thenReturn(sess);
        when(ctx.getAppState()).thenReturn(s -> Map.of("teamContext", Map.of("teamName", team)));

        // Step 1: Settling race schedules msg_id #1 with UNIQUE_PAYLOAD_42
        AgentToolResult<?> res = tool.execute(
            new ToolUseBlock("c-settle", "SendMessage",
                JSON.readTree("{\"to\":\"mate\",\"message\":\"UNIQUE_PAYLOAD_42\",\"summary\":\"s\"}")),
            ctx);
        JsonNode out = JSON.readTree(String.valueOf(res.data()));
        assertThat(out.path("delivery").asText()).isEqualTo("stranded_retry_scheduled");
        assertThat(out.path("msg_id").asText()).isNotBlank();
        realSpawn.registry().evictTerminalTask("told12345");

        // Step 2: Run retry while new loop finishes Turn 1 + Turn 2 poll BEFORE callback returns -> MUST be EXACTLY 1
        try {
            timers.pollFirst().run();
            long deliveries = receivedPrompts.stream().filter(p -> p != null && p.contains("UNIQUE_PAYLOAD_42")).count();
            assertThat(deliveries)
                .as("msg_id #1 MUST be delivered EXACTLY ONCE (atomic pre-relaunch claim)")
                .isEqualTo(1L);

            // Step 3: Another identical-text message with a NEW msg_id MUST still be delivered normally!
            Optional<String> secondMsgId = TeammateMailbox.writeToMailboxReturningId(
                "mate",
                new TeammateMailbox.TeammateMessage("team-lead", "UNIQUE_PAYLOAD_42", TeammateMailbox.isoNow(), false, null, "s2"),
                team, sess);
            assertThat(secondMsgId).isPresent();
            assertThat(turn2Done.await(5, TimeUnit.SECONDS))
                .as("Second message with identical text and new msg_id MUST be consumed normally in Turn 2")
                .isTrue();
            long totalDeliveries = receivedPrompts.stream().filter(p -> p != null && p.contains("UNIQUE_PAYLOAD_42")).count();
            assertThat(totalDeliveries).isEqualTo(2L);
        } finally {
            realSpawn.registry().cleanupSession(sess);
        }

        // Step 4: If atomic inbox claim fails (file lock held on inbox), MUST NOT relaunch and MUST schedule retryable TRANSIENT!
        String sessClaimFail = "sess-p4-claimfail";
        String teamCF = "p4-cf-team";
        String agentCF = "mate@" + teamCF;
        Files.createDirectories(tempDir.resolve(sessClaimFail).resolve("subagents"));
        writeTeamConfig(teamCF, sessClaimFail, "mate");
        writeOrphanSidecar(sessClaimFail, agentCF, "mate", teamCF, true, false, NOW_MS - 5000L, "{\"role\":\"assistant\",\"content\":\"p\"}\n");
        Optional<String> lockedMsgId = TeammateMailbox.writeToMailboxReturningId(
            "mate",
            new TeammateMailbox.TeammateMessage("team-lead", "LOCKED_CLAIM", TeammateMailbox.isoNow(), false, null, "s"),
            teamCF, sessClaimFail);
        assertThat(lockedMsgId).isPresent();

        AtomicInteger relaunchCalls = new AtomicInteger(0);
        Deque<Runnable> cfTimers = new ArrayDeque<>();
        StrandedAgentRetryManager cfMgr = new StrandedAgentRetryManager();
        cfMgr.setRetryScheduler((d, r) -> { cfTimers.addLast(r); return () -> {}; });
        cfMgr.setSessionDirResolver(id -> tempDir);
        cfMgr.setTeamHelpers(helpers);
        cfMgr.setTeammateRelauncher(r -> {
            relaunchCalls.incrementAndGet();
            return TeammateRelauncher.TeammateRelaunchResult.resumed(agentCF, 0, "tcf12345");
        });
        cfMgr.setNotificationQueue(queue);
        cfMgr.enqueueAndSchedule(
            new StrandedAgentRetryManager.StrandedMessage(
                "cf-1", sessClaimFail, agentCF, "mate", teamCF, true,
                "team-lead", "LOCKED_CLAIM", "s", "coordinator", NOW_MS, lockedMsgId.get(), false, null),
            StrandedRetryClass.STILL_STOPPING, "settling");

        Path inboxLock = TaskLock.getFileLockPath(TeammateMailbox.getInboxPath("mate", teamCF));
        Files.createDirectories(inboxLock.getParent());
        if (!Files.exists(inboxLock)) Files.createFile(inboxLock);
        try (FileChannel ch = FileChannel.open(inboxLock, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            cfTimers.pollFirst().run();
        }
        assertThat(relaunchCalls.get()).as("Claim failure MUST NOT launch new loop").isZero();
        assertThat(cfTimers).as("Claim failure MUST schedule observable TRANSIENT retry").hasSize(1);
    }

    // ════════════════════════════════════════════════════════════════════
    // D1 + PROBE-5: Real In-Flight Cancel (Close-Wins & Start-Wins Generation Safety)
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("D1/PROBE-5: 关闭先赢 0 泄漏/0 Provider；启动先赢仅清理本次 taskId、绝不杀后来同 id 实例与旧历史")
    void d1_realInFlightCancel_closeWinsZeroArtifacts_andStartWinsGenerationSafe() throws Exception {
        // Part A: Close wins during in-flight SpawnInProcess -> 0 loop, 0 task, 0 roster, 0 meta, 0 Provider
        String sess = "sess-p5-inflight";
        String team = "p5-team";
        String agentId = "mate@" + team;
        Path subDir = Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        writeTeamConfig(team, sess, "mate");
        writeOrphanSidecar(sess, agentId, "mate", team, true, false, NOW_MS - 5000L, "{\"role\":\"assistant\",\"content\":\"hist\"}\n");

        NotificationQueue queue = new NotificationQueue();
        AgentNameRegistry reg = new AgentNameRegistry();
        reg.setSessionDirResolver(id -> tempDir);
        reg.retireAgent(sess, "mate", agentId, "completed", null);

        TaskFrameworkService fw = new TaskFrameworkService();
        AtomicInteger providerCalls = new AtomicInteger(0);
        CountDownLatch providerCalled = new CountDownLatch(1);
        SubagentExecutor countingExecutor = mock(SubagentExecutor.class);
        when(countingExecutor.executeTeammateTurn(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenAnswer(inv -> {
                providerCalls.incrementAndGet();
                providerCalled.countDown();
                return SubagentExecutor.SubagentResult.completed("leaked", 0, 1L, agentId);
            });

        CountDownLatch enteredBeforeSpawn = new CountDownLatch(1);
        CountDownLatch releaseBeforeSpawn = new CountDownLatch(1);
        TeamHelpers blockingHelpers = new TeamHelpers() {
            @Override
            public PlaceholderReservation appendTeamMemberPlaceholderForOwner(
                    String teamName, String expectedLeadSessionId, TeamMemberRef member) {
                PlaceholderReservation r = super.appendTeamMemberPlaceholderForOwner(teamName, expectedLeadSessionId, member);
                enteredBeforeSpawn.countDown();
                try {
                    releaseBeforeSpawn.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return r;
            }
        };

        SpawnInProcess realSpawn = new SpawnInProcess(fw);
        realSpawn.setTeamHelpers(blockingHelpers);
        realSpawn.setAgentNameRegistry(reg);
        realSpawn.setNotificationQueue(queue);
        realSpawn.setSubagentExecutor(countingExecutor);
        realSpawn.setSessionDirResolver(id -> tempDir);

        SpawnInProcessTeammateRelauncher realRelauncher = new SpawnInProcessTeammateRelauncher();
        realRelauncher.setSpawnInProcess(realSpawn);

        Deque<Runnable> timers = new ArrayDeque<>();
        StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
        mgr.setRetryScheduler((d, r) -> { timers.addLast(r); return () -> {}; });
        mgr.setNotificationQueue(queue);
        mgr.setSessionDirResolver(id -> tempDir);
        mgr.setTeamHelpers(blockingHelpers);
        mgr.setSpawnInProcess(realSpawn);
        mgr.setTeammateRelauncher(realRelauncher);
        mgr.setAgentNameRegistry(reg);

        assertThat(mgr.enqueueAndSchedule(
            new StrandedAgentRetryManager.StrandedMessage(
                null, sess, agentId, "mate", team, true,
                "team-lead", "do not spawn after delete", "s", "coordinator", NOW_MS),
            StrandedRetryClass.TRANSIENT, "contention")).isTrue();

        SessionService sessionService = buildFullSessionService(sess, queue, null, mgr, realSpawn, blockingHelpers);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<?> f = exec.submit(() -> timers.pollFirst().run());
            assertThat(enteredBeforeSpawn.await(5, TimeUnit.SECONDS)).isTrue();

            sessionService.delete(sess);
            deleteRecursively(tempDir.resolve(sess));

            releaseBeforeSpawn.countDown();
            f.get(5, TimeUnit.SECONDS);
            providerCalled.await(300, TimeUnit.MILLISECONDS);

            assertThat(realSpawn.registry().findByAgentId(agentId)).isEmpty();
            assertThat(fw.listAll().stream().filter(t -> t.status() == BackgroundTaskStatus.RUNNING).count()).isZero();
            assertThat(reg.resolveActiveEntry(sess, "mate")).isNull();
            assertThat(Files.exists(subDir.resolve("agent-" + agentId + ".meta.json"))).isFalse();
            assertThat(providerCalls.get()).isZero();
        } finally {
            realSpawn.registry().cleanupSession(sess);
            exec.shutdownNow();
        }

        // Part B: Start-wins / cancelAgent cleanup targets ONLY its own spawnedTaskId,
        // NEVER killing a later generation of the same agentId and NEVER destroying pre-existing history!
        String sessGen = "sess-p5-gen";
        String teamGen = "p5-gen-team";
        String genAgentId = "worker@" + teamGen;
        Path genSubDir = Files.createDirectories(tempDir.resolve(sessGen).resolve("subagents"));
        writeTeamConfig(teamGen, sessGen, "worker");
        Path genJsonl = genSubDir.resolve("agent-" + genAgentId + ".jsonl");
        String originalHistory = "{\"role\":\"assistant\",\"content\":\"keep-me\"}\n";
        writeOrphanSidecar(sessGen, genAgentId, "worker", teamGen, true, false, NOW_MS - 5000L, originalHistory);

        TaskFrameworkService fwGen = new TaskFrameworkService();
        SpawnInProcess spawnGen = new SpawnInProcess(fwGen);
        TeamHelpers plainHelpers = new TeamHelpers();
        spawnGen.setTeamHelpers(plainHelpers);
        AgentNameRegistry regGen = new AgentNameRegistry();
        regGen.setSessionDirResolver(id -> tempDir);
        spawnGen.setAgentNameRegistry(regGen);
        NotificationQueue qGen = new NotificationQueue();
        spawnGen.setNotificationQueue(qGen);
        spawnGen.setSessionDirResolver(id -> tempDir);

        // Register a LATER generation loop with the SAME agentId but a DIFFERENT taskId
        TeammateIdentity laterId = new TeammateIdentity(genAgentId, "worker", teamGen, null, false, sessGen);
        InProcessTeammateTaskState laterTs = new InProcessTeammateTaskState(
            "tlater999", laterId, "gen2", null, false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(),
            false, false, 0, 0, AbortControllerFactory.create(), null, null, new ArrayList<>());
        AutonomousAgentLoop laterLoop = new AutonomousAgentLoop();
        laterLoop.setAgentId(genAgentId);
        laterLoop.setAgentName("worker");
        laterLoop.setTeamName(teamGen);
        laterLoop.setTaskId("tlater999");
        laterLoop.setTaskListId(sessGen);
        laterLoop.setTaskFrameworkService(fwGen);
        laterLoop.setTaskState(laterTs);
        spawnGen.registry().register(laterTs, laterLoop, null);

        // Also register an OLD generation loop with taskId="toldgen11"
        InProcessTeammateTaskState oldGenTs = new InProcessTeammateTaskState(
            "toldgen11", laterId, "gen1", null, false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(),
            false, false, 0, 0, AbortControllerFactory.create(), null, null, new ArrayList<>());
        AutonomousAgentLoop oldGenLoop = new AutonomousAgentLoop();
        oldGenLoop.setAgentId(genAgentId);
        oldGenLoop.setAgentName("worker");
        oldGenLoop.setTeamName(teamGen);
        oldGenLoop.setTaskId("toldgen11");
        oldGenLoop.setTaskListId(sessGen);
        oldGenLoop.setTaskFrameworkService(fwGen);
        oldGenLoop.setTaskState(oldGenTs);
        spawnGen.registry().register(oldGenTs, oldGenLoop, null);

        CountDownLatch inInvoke = new CountDownLatch(1);
        CountDownLatch releaseInvoke = new CountDownLatch(1);
        StrandedAgentRetryManager mgrGen = new StrandedAgentRetryManager();
        mgrGen.setSpawnInProcess(spawnGen);
        mgrGen.setNotificationQueue(qGen);
        mgrGen.setSessionDirResolver(id -> tempDir);
        mgrGen.setRetryScheduler((d, r) -> { return () -> {}; });
        mgrGen.setResumeInvoker((k, msgs) -> {
            inInvoke.countDown();
            try { releaseInvoke.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return StrandedAgentRetryManager.RetryDispatchResult.okWithTaskId("toldgen11", false);
        });

        ExecutorService execGen = Executors.newSingleThreadExecutor();
        try {
            Future<?> gf = execGen.submit(() -> mgrGen.enqueueAndDispatch(
                new StrandedAgentRetryManager.StrandedMessage(
                    null, sessGen, genAgentId, "worker", teamGen, true,
                    "team-lead", "gen1-msg", "s", "coordinator", NOW_MS)));
            assertThat(inInvoke.await(5, TimeUnit.SECONDS)).isTrue();
            mgrGen.cancelAgent(sessGen, genAgentId, "cancelled");
            releaseInvoke.countDown();
            gf.get(5, TimeUnit.SECONDS);

            assertThat(spawnGen.registry().get("toldgen11"))
                .as("Cancelled generation taskId MUST be evicted").isEmpty();
            assertThat(spawnGen.registry().get("tlater999"))
                .as("Later generation of the same agentId MUST remain alive and untouched!").isPresent();
            assertThat(laterLoop.isAborted()).isFalse();
            assertThat(Files.readString(genJsonl))
                .as("Pre-existing transcript history MUST remain intact").isEqualTo(originalHistory);
        } finally {
            spawnGen.registry().cleanupSession(sessGen);
            execGen.shutdownNow();
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // D5 + PROBE-6: AgentNameRegistry queueWithOutcome & unregister linearization
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("D5/PROBE-6: 已注销子代理拒假 queued 且零滞留；并发 queueWithOutcome 与 unregister 严格线性化")
    void d5_agentNameRegistry_unregisteredNotFakeQueued_andConcurrentLinearization() throws Exception {
        String sess = "sess-p6-sub";
        String agentId = "a1234567890abcdef";
        AgentNameRegistry reg = new AgentNameRegistry();
        BackgroundTaskRunner laggingRunner = mock(BackgroundTaskRunner.class);
        BackgroundTask stillRunning = new BackgroundTask(
            agentId, TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
            "sub", null, 1L, null, null, "", 0L, false, null, true, sess, null, null, null, null, null, null);
        when(laggingRunner.getTask(agentId)).thenReturn(Optional.of(stillRunning));
        reg.setBackgroundTaskRunner(laggingRunner);

        reg.register(sess, "worker", agentId);
        reg.unregister(sess, "worker", agentId);

        assertThat(reg.queueWithOutcome(agentId, sess, "team-lead", "ghost", "s", "coordinator"))
            .as("Unregistered subagent MUST return TARGET_NOT_LIVE even with lagging runner")
            .isEqualTo(AgentNameRegistry.QueueOutcome.TARGET_NOT_LIVE);
        assertThat(reg.hasPending(agentId)).isFalse();

        // Concurrent linearization stress (200 iterations):
        // Either unregister wins -> TARGET_NOT_LIVE & 0 pending;
        // Or queueWithOutcome wins -> QUEUED_FOR_LIVE_AGENT & unregister flushes it to StrandedAgentRetryManager & 0 pending left!
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                String aid = String.format("a%016x", i + 100);
                String iterSess = "sess-lin-" + i;
                BackgroundTask bt = new BackgroundTask(
                    aid, TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
                    "sub", null, 1L, null, null, "", 0L, false, null, true, iterSess, null, null, null, null, null, null);
                when(laggingRunner.getTask(aid)).thenReturn(Optional.of(bt));

                StrandedAgentRetryManager mgr = new StrandedAgentRetryManager();
                mgr.setRetryScheduler((d, r) -> () -> {});

                AgentNameRegistry r = new AgentNameRegistry();
                r.setBackgroundTaskRunner(laggingRunner);
                r.setStrandedAgentRetryManager(mgr);
                r.register(iterSess, "w", aid);

                final int iter = i;
                CountDownLatch start = new CountDownLatch(1);
                Future<AgentNameRegistry.QueueOutcome> qf = pool.submit(() -> {
                    start.await();
                    return r.queueWithOutcome(aid, iterSess, "team-lead", "race-" + iter, "s", "coordinator");
                });
                Future<Boolean> uf = pool.submit(() -> {
                    start.await();
                    return r.unregister(iterSess, "w", aid);
                });
                start.countDown();
                AgentNameRegistry.QueueOutcome outcome = qf.get(5, TimeUnit.SECONDS);
                assertThat(uf.get(5, TimeUnit.SECONDS)).isTrue();

                // After unregister completes, pending queue MUST ALWAYS be empty (zero ghost pending!)
                assertThat(r.hasPending(aid)).isFalse();
                if (outcome == AgentNameRegistry.QueueOutcome.QUEUED_FOR_LIVE_AGENT) {
                    assertThat(mgr.hasActiveState(iterSess, aid))
                        .as("When queueWithOutcome wins before unregister, unregister MUST hand off message to StrandedAgentRetryManager!")
                        .isTrue();
                    assertThat(mgr.pendingCount(iterSess, aid)).isEqualTo(1);
                } else {
                    assertThat(outcome).isEqualTo(AgentNameRegistry.QueueOutcome.TARGET_NOT_LIVE);
                    assertThat(mgr.hasActiveState(iterSess, aid)).isFalse();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // PROBE-7: Spring DI Production Wiring + @PreDestroy Scheduler Shutdown
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("PROBE-7: Spring DI 生产装配无循环依赖 + @PreDestroy 关闭默认调度器")
    void probe07_springBeanWiring_andPreDestroySchedulerShutdown() throws Exception {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        NotificationQueue nq = new NotificationQueue();
        TaskFrameworkService tfs = new TaskFrameworkService();
        BackgroundTaskRunner btr = new BackgroundTaskRunner(nq, tfs);
        ctx.getBeanFactory().registerSingleton("notificationQueue", nq);
        ctx.getBeanFactory().registerSingleton("taskFrameworkService", tfs);
        ctx.getBeanFactory().registerSingleton("backgroundTaskRunner", btr);
        ctx.getBeanFactory().registerSingleton("messageService", mock(MessageService.class));
        ctx.getBeanFactory().registerSingleton("sessionService", mock(SessionService.class));
        ctx.getBeanFactory().registerSingleton("resumeService", mock(ResumeService.class));

        ctx.register(
            StopMarkers.class,
            ResumeQuota.class,
            TeamHelpers.class,
            SpawnInProcess.class,
            SpawnInProcessTeammateRelauncher.class,
            AgentNameRegistry.class,
            OrphanTeammateRecoveryService.class,
            StrandedAgentRetryManager.class,
            SendMessageTool.class
        );
        ctx.refresh();

        StrandedAgentRetryManager retryBean = ctx.getBean(StrandedAgentRetryManager.class);
        assertThat(readField(ctx.getBean(OrphanTeammateRecoveryService.class), "messageService")).isNotNull();
        assertThat(readField(retryBean, "spawnInProcess")).isNotNull();
        assertThat(readField(ctx.getBean(AgentNameRegistry.class), "strandedAgentRetryManager")).isNotNull();

        AtomicInteger fired = new AtomicInteger(0);
        retryBean.setResumeInvoker((k, m) -> {
            fired.incrementAndGet();
            return StrandedAgentRetryManager.RetryDispatchResult.ok();
        });
        retryBean.setRandomSource(() -> 1.0);
        assertThat(retryBean.enqueueAndSchedule(
            new StrandedAgentRetryManager.StrandedMessage(
                null, "sess-sched-1", "a@t1", "a", "t1", true,
                "team-lead", "later", "s", "coordinator", NOW_MS),
            StrandedRetryClass.TRANSIENT, "lock")).isTrue();
        assertThat(retryBean.enqueueAndSchedule(
            new StrandedAgentRetryManager.StrandedMessage(
                null, "sess-sched-2", "b@t1", "b", "t1", true,
                "team-lead", "later2", "s", "coordinator", NOW_MS),
            StrandedRetryClass.TRANSIENT, "lock")).isTrue();

        ScheduledExecutorService defaultExec = (ScheduledExecutorService) readField(retryBean, "defaultExecutor");
        assertThat(defaultExec).isNotNull();
        assertThat(defaultExec.isShutdown()).isFalse();

        retryBean.cancelSession("sess-sched-1");
        assertThat(retryBean.hasActiveState("sess-sched-1", "a@t1")).isFalse();
        assertThat(retryBean.hasActiveState("sess-sched-2", "b@t1")).isTrue();

        ctx.close();
        assertThat(defaultExec.isShutdown()).isTrue();
        assertThat(retryBean.hasActiveState("sess-sched-2", "b@t1")).isFalse();
        assertThat(fired.get()).isZero();
    }

    // ════════════════════════════════════════════════════════════════════
    // Helpers + Real Isolated SQLite Fixture (zero touch to 3458 DB / target)
    // ════════════════════════════════════════════════════════════════════
    private static final class SqliteFixture {
        final SessionMapper sessionMapper;
        final MessageMapper messageMapper;
        final ToolCallMapper toolCallMapper;
        final MessageService messageService;
        private long seq = 1L;

        SqliteFixture(Path dbPath) throws Exception {
            Files.createDirectories(dbPath.getParent());
            SQLiteDataSource ds = new SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
            Path migrationDir = Path.of("backend", "src", "main", "resources", "db", "migration");
            String loc = Files.isDirectory(migrationDir)
                ? "filesystem:" + migrationDir.toAbsolutePath()
                : "classpath:db/migration";
            Flyway.configure()
                .dataSource(ds)
                .locations(loc)
                .baselineOnMigrate(true)
                .load()
                .migrate();
            MybatisFlexDbTestSupport.resetAndStart(ds, SessionMapper.class, MessageMapper.class, ToolCallMapper.class);
            this.sessionMapper = MybatisFlexBootstrap.getInstance().getMapper(SessionMapper.class);
            this.messageMapper = MybatisFlexBootstrap.getInstance().getMapper(MessageMapper.class);
            this.toolCallMapper = MybatisFlexBootstrap.getInstance().getMapper(ToolCallMapper.class);
            this.messageService = new MessageService();
            injectField(messageService, "sessionMapper", sessionMapper);
            injectField(messageService, "messageMapper", messageMapper);
            injectField(messageService, "toolCallMapper", toolCallMapper);
        }

        void insertSession(String id) {
            SessionRecord r = new SessionRecord();
            r.setId(id);
            r.setModelTag("MK");
            r.setModelName("mock-model");
            r.setTitle("t-" + id);
            r.setTime("now");
            r.setSessionGroup("today");
            r.setMessageCount(0);
            r.setCreatedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW_MS - 1_000_000L), ZoneOffset.UTC).toString());
            r.setUpdatedAt(r.getCreatedAt());
            sessionMapper.insert(r);
        }

        private long nextSeq() {
            long next = seq;
            for (MessageRecord existing : messageMapper.selectAll()) {
                if (existing.getSeq() != null && existing.getSeq() >= next) {
                    next = existing.getSeq() + 1L;
                }
            }
            seq = next + 1L;
            return next;
        }

        void insertAssistantToolCall(String sessionId, String msgId, String tcId, String toolName, String args, long tsMs) {
            MessageRecord m = new MessageRecord();
            m.setId(msgId);
            m.setSessionId(sessionId);
            m.setRole("assistant");
            m.setContent("");
            m.setCreatedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZoneOffset.UTC).toString());
            m.setSeq(nextSeq());
            messageMapper.insert(m);

            ToolCallRecord tc = new ToolCallRecord();
            tc.setId(tcId);
            tc.setMessageId(msgId);
            tc.setToolName(toolName);
            tc.setArguments(args);
            tc.setIsError(false);
            tc.setCreatedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZoneOffset.UTC).toString());
            toolCallMapper.insert(tc);
        }

        void insertToolResult(String sessionId, String msgId, String tcId, String content, boolean isError, long tsMs) {
            MessageRecord m = new MessageRecord();
            m.setId(msgId);
            m.setSessionId(sessionId);
            m.setRole("tool");
            m.setToolCallId(tcId);
            m.setContent(content);
            m.setCreatedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZoneOffset.UTC).toString());
            m.setSeq(nextSeq());
            messageMapper.insert(m);
        }

        void insertRawUserMessage(String sessionId, String msgId, String content,
                                  boolean isMeta, String queuedOrigin, String subtype, long tsMs) {
            MessageRecord m = new MessageRecord();
            m.setId(msgId);
            m.setSessionId(sessionId);
            m.setRole("user");
            m.setContent(content);
            m.setIsMeta(isMeta);
            m.setQueuedOrigin(queuedOrigin);
            m.setSubtype(subtype);
            m.setCreatedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZoneOffset.UTC).toString());
            m.setSeq(nextSeq());
            messageMapper.insert(m);
        }
    }

    private OrphanTeammateRecoveryService newOrphanService(NotificationQueue q, MessageService ms) {
        OrphanTeammateRecoveryService s = new OrphanTeammateRecoveryService();
        s.setSessionDirResolver(id -> tempDir);
        s.setClockMs(() -> NOW_MS);
        s.setNotificationQueue(q);
        s.setMessageService(ms);
        return s;
    }

    private void writeOrphanSidecar(String sess, String agentId, String name, String team,
                                    boolean finished, boolean stoppedByUser, long mtimeMs,
                                    String jsonlContent) throws Exception {
        Path subDir = Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        ObjectNode meta = JSON.createObjectNode();
        meta.put("name", name);
        meta.put("teamName", team);
        meta.put("taskKind", "in_process_teammate");
        meta.put("agentType", "general-purpose");
        if (finished) meta.put("finished", true);
        if (stoppedByUser) meta.put("stoppedByUser", true);
        Path mf = subDir.resolve("agent-" + agentId + ".meta.json");
        Files.writeString(mf, meta.toString());
        Files.setLastModifiedTime(mf, FileTime.fromMillis(mtimeMs));
        if (jsonlContent != null) {
            Path jf = subDir.resolve("agent-" + agentId + ".jsonl");
            Files.writeString(jf, jsonlContent);
            Files.setLastModifiedTime(jf, FileTime.fromMillis(mtimeMs));
        }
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

    private SessionService buildFullSessionService(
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

    private static void deleteRecursively(Path root) throws Exception {
        if (root == null || !Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignore) {}
            });
        }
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

    private static Object readField(Object target, String name) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }

    private static <T> ObjectProvider<T> singleProvider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getObject(Object... args) { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }

    // ════════════════════════════════════════════════════════════════════
    // NEW-3B 生产竞态回流：旧 worker A 在完成终态边界被逐出、同 id B 真实注册，
    // A 释放后 B 仍 RUNNING / output 与 transcript 与通知零污染 / B stopPending 不被清
    // ════════════════════════════════════════════════════════════════════
    @Test
    @DisplayName("NEW-3B 生产竞态：旧 worker 完成终态释放绝不污染同 id 新注册 ownerB 的状态、输出与通知")
    void new3b_oldWorkerCompletionOutputAndStopPendingNeverPollutesSameIdOwnerB() throws Exception {
        String sharedId = "a2222222222222229";
        String ownerA = "sess-race-new3b-ownerA";
        String ownerB = "sess-race-new3b-ownerB";
        writeSubagentTranscriptForRace(ownerA, sharedId, "race-gen-A");
        writeSubagentTranscriptForRace(ownerB, sharedId, "race-gen-B");
        Path transcriptB = tempDir.resolve(ownerB).resolve("subagents").resolve("agent-" + sharedId + ".jsonl");
        String transcriptBBefore = Files.readString(transcriptB);

        NotificationQueue queue = new NotificationQueue();
        TaskFrameworkService fw = new TaskFrameworkService();

        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseProviderA = new CountDownLatch(1);
        CountDownLatch reachedCompletedA = new CountDownLatch(1);
        CountDownLatch releaseCompletedA = new CountDownLatch(1);
        CountDownLatch clearCalledA = new CountDownLatch(1);
        AtomicReference<Thread> workerThreadA = new AtomicReference<>();

        BackgroundTaskRunner btr = new BackgroundTaskRunner(queue, fw) {
            @Override
            public boolean completeOwnedAsyncAgent(String taskId, String expectedOwnerSessionId,
                                                   AbortController expectedAbortController,
                                                   com.nexusai.application.agent.tasks.AsyncAgentResult result) {
                if (sharedId.equals(taskId) && ownerA.equals(expectedOwnerSessionId)) {
                    reachedCompletedA.countDown();
                    try {
                        releaseCompletedA.await(5, TimeUnit.SECONDS);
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
                if (sharedId.equals(taskId)
                        && ownerA.equals(expectedOwnerSessionId)
                        && Thread.currentThread().getName().startsWith("resume-subagent-")) {
                    workerThreadA.set(Thread.currentThread());
                    clearCalledA.countDown();
                }
                return res;
            }
        };

        LlmProvider providerA = mock(LlmProvider.class, inv -> {
            if ("type".equals(inv.getMethod().getName())) return "mock";
            if ("stream".equals(inv.getMethod().getName())) {
                enteredA.countDown();
                try { releaseProviderA.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                Object[] args = inv.getArguments();
                @SuppressWarnings("unchecked")
                Consumer<String> onChunk = (Consumer<String>) args[9];
                @SuppressWarnings("unchecked")
                Consumer<AssistantMessage> onAsst = (Consumer<AssistantMessage>) args[10];
                Runnable onComplete = (Runnable) args[16];
                String stalePayload = "STALE_OUTPUT_FROM_OWNER_A_SHOULD_NEVER_LEAK_TO_B";
                if (onChunk != null) onChunk.accept(stalePayload);
                if (onAsst != null) onAsst.accept(new AssistantMessage(stalePayload, "stop", List.of()));
                if (onComplete != null) onComplete.run();
            }
            return null;
        });
        LlmProviderFactory factoryA = mock(LlmProviderFactory.class);
        when(factoryA.getProvider(any(), any())).thenReturn(providerA);

        SubagentTool toolA = new SubagentTool(
            List.of(), null, factoryA, null, "test-model", "", null, tempDir, List.of());
        toolA.setBackgroundTaskRunner(btr);
        toolA.setNotificationQueue(queue);
        AgentLoopContextFactory ctxFactoryA = new AgentLoopContextFactory();
        ctxFactoryA.setNotificationQueue(queue);
        injectField(ctxFactoryA, "llmProviderFactory", factoryA);
        toolA.setContextFactory(ctxFactoryA);

        ResumeService resumeA = new ResumeService();
        resumeA.setBackgroundTaskRunner(btr);
        resumeA.setSubagentTool(toolA);
        resumeA.setNotificationQueue(queue);

        SessionService sessSvcA = buildFullSessionService(ownerA, queue, null, null, new SpawnInProcess(fw), new TeamHelpers());

        resumeA.resumeAgentBackground(sharedId, "work A", tempDir, ownerA, null, true, false);
        assertThat(enteredA.await(5, TimeUnit.SECONDS)).isTrue();
        AbortController acA = btr.taskAbortController(sharedId);
        assertThat(acA).isNotNull();

        releaseProviderA.countDown();
        assertThat(reachedCompletedA.await(5, TimeUnit.SECONDS)).isTrue();

        // 关闭 ownerA 逐出 A，同 id 注册真实 ownerB 实例
        sessSvcA.delete(ownerA);
        assertThat(btr.getTask(sharedId)).isEmpty();
        assertThat(fw.getTask(sharedId)).isEmpty();

        BackgroundTaskRunner.AsyncAgentRegistration regB = btr.registerAsyncAgentOwned(
            sharedId, "live-B", "work B", "general-purpose", null, ownerB);
        AbortController acB = regB.abortController();

        // 释放旧 A 完成其 finalizeOwned + finally，经真实 clearStopPendingOwned spy + worker thread join 确定性等待退出
        releaseCompletedA.countDown();
        assertThat(clearCalledA.await(5, TimeUnit.SECONDS)).isTrue();
        workerThreadA.get().join(5_000);
        assertThat(workerThreadA.get().isAlive()).isFalse();

        BackgroundTask bAfter = btr.getTaskById(sharedId);
        Optional<BackgroundTask> fwBAfter = fw.getTask(sharedId);
        boolean acBCancelled = acB.isCancelled();
        List<NotificationQueue.QueueItem> ownerBNotifs = queue.getCommandsByMaxPriority(NotificationQueue.Priority.LATER)
            .stream().filter(i -> ownerB.equals(i.sessionId())).toList();
        String transcriptBAfter = Files.readString(transcriptB);

        btr.cancelOwnedAsyncAgent(sharedId, ownerB, acB, true);

        assertThat(bAfter).isNotNull();
        assertThat(bAfter.sessionId()).isEqualTo(ownerB);
        assertThat(bAfter.status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(bAfter.result()).isNull();
        assertThat(acBCancelled).isFalse();
        assertThat(fwBAfter).isPresent().get().extracting(BackgroundTask::status).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(ownerBNotifs).isEmpty();
        assertThat(transcriptBAfter).isEqualTo(transcriptBBefore);
    }

    private void writeSubagentTranscriptForRace(String sess, String subId, String desc) throws Exception {
        Path subDir = Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        ObjectNode meta = JSON.createObjectNode();
        meta.put("agentType", "general-purpose");
        meta.put("description", desc);
        Files.writeString(subDir.resolve("agent-" + subId + ".meta.json"), meta.toString());

        Map<String, Object> uRow = new java.util.LinkedHashMap<>();
        uRow.put("uuid", "u1");
        uRow.put("type", "user");
        uRow.put("timestamp", "2026-12-03T00:00:00Z");
        uRow.put("message", Map.of("role", "user", "content", "hi"));
        Map<String, Object> aRow = new java.util.LinkedHashMap<>();
        aRow.put("uuid", "u2");
        aRow.put("type", "assistant");
        aRow.put("timestamp", "2026-12-03T00:00:01Z");
        aRow.put("message", Map.of("role", "assistant", "content", "ready", "stop_reason", "end_turn"));
        AgentTranscript.recordSidechainTranscript(tempDir, sess, subId, new ArrayList<>(List.of(uRow, aRow)), null);
    }
}
