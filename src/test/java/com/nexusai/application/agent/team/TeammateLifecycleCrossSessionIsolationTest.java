package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.apis.team.TeamController;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.subagent.ResumeQuota;
import com.nexusai.application.agent.tasks.*;
import com.nexusai.domain.session.SessionService;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.test.support.SessionProjectRootTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Fix-Lifecycle · A/B 双会话严格隔离 + SpawnInProcess 生产装配接线 + @PreDestroy 仅停内存 + 并发 kill/removeMember 去重。
 */
@DisplayName("Fix-Lifecycle · A/B 双会话隔离 + Spawn 生产接线 + 并发终态去重")
class TeammateLifecycleCrossSessionIsolationTest {

    @TempDir
    Path tempDir;

    private static final String SESS_A = "sess-isoaaaa1";
    private static final String SESS_B = "sess-isobbbb2";
    private static final String TEAM_A = "team-iso-a";
    private static final String TEAM_B = "team-iso-b";

    private TaskFrameworkService framework;
    private SdkEventQueue sdkQueue;
    private TaskService taskService;
    private TeamHelpers teamHelpers;
    private NotificationQueue notificationQueue;
    private AgentNameRegistry agentNames;
    private ResumeQuota quota;
    private SpawnInProcess spawner;
    private TeamStatusPublisher publisher;
    private final List<String> stompEvents = new CopyOnWriteArrayList<>();
    /** 本 fixture 创建/被逐出的 loop 引用，用于 teardown 在恢复全局属性前精确收口。 */
    private final List<AutonomousAgentLoop> fixtureLoops = new CopyOnWriteArrayList<>();
    private String originalConfigDir;
    private String originalAgentTeams;

    @BeforeEach
    void setUp() throws Exception {
        TeammateMailbox.resetLedgerForTest();
        TaskSystemConfig.clearForTest();
        originalConfigDir = System.getProperty("nexusai.task.config-dir");
        originalAgentTeams = System.getProperty("nexusai.experimental.agent-teams");
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
        SessionProjectRootTestSupport.declareNoDatabase();
        Files.createDirectories(tempDir.resolve(SESS_A).resolve("subagents"));
        Files.createDirectories(tempDir.resolve(SESS_B).resolve("subagents"));

        sdkQueue = new SdkEventQueue();
        framework = new TaskFrameworkService(sdkQueue);
        taskService = new TaskService(tempDir);
        teamHelpers = new TeamHelpers();
        teamHelpers.setDeleteRetryBackoffMs(0L);
        notificationQueue = new NotificationQueue();
        agentNames = new AgentNameRegistry();
        agentNames.setSessionDirResolver(sid -> tempDir);
        quota = new ResumeQuota(4);

        SimpMessagingTemplate fakeWs = mock(SimpMessagingTemplate.class);
        doAnswer(inv -> {
            stompEvents.add(inv.getArgument(0) + "|" + inv.getArgument(1));
            return null;
        }).when(fakeWs).convertAndSend(anyString(), any(Object.class));
        publisher = new TeamStatusPublisher();
        ReflectionTestUtils.setField(publisher, "teamHelpers", teamHelpers);
        ReflectionTestUtils.setField(publisher, "ws", fakeWs);

        spawner = new SpawnInProcess(framework);
        spawner.setSdkEventQueue(sdkQueue);
        spawner.setTaskService(taskService);
        spawner.setTeamHelpers(teamHelpers);
        spawner.setTeamStatusPublisher(publisher);
        spawner.setNotificationQueue(notificationQueue);
        spawner.setAgentNameRegistry(agentNames);
        spawner.setResumeQuota(quota);
        spawner.setSessionDirResolver(sid -> tempDir);
        spawner.registry().setKilledEvictAfterMs(0L);

        createTeam(TEAM_A, SESS_A);
        createTeam(TEAM_B, SESS_B);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        // 先按对象归属收口本 fixture 的 loop（含被 session cleanup/evict 移出 registry 的实例），
        // 再等精确名 teammate 线程真实退出，最后才恢复全局 sysprop —— 否则残留 runner 会按
        // 下一用例重解析的 config-dir 继续写盘。
        List<AutonomousAgentLoop> loops = new ArrayList<>(fixtureLoops);
        for (AutonomousAgentLoop loop : spawner.registry().listLoops()) {
            if (!loops.contains(loop)) {
                loops.add(loop);
            }
        }
        Set<String> threadNames = new HashSet<>();
        for (AutonomousAgentLoop loop : loops) {
            String agentId = agentIdOf(loop);
            if (agentId != null) {
                threadNames.add("teammate-" + agentId);
            }
            loop.terminateForSessionCleanup();
        }
        spawner.registry().cleanupSession(SESS_A);
        spawner.registry().cleanupSession(SESS_B);
        awaitThreadsGone(threadNames, 10_000L);
        TeammateMailbox.resetLedgerForTest();
        SessionProjectRootTestSupport.clearNoDatabase();
        restoreProperty("nexusai.task.config-dir", originalConfigDir);
        restoreProperty("nexusai.experimental.agent-teams", originalAgentTeams);
        TaskSystemConfig.clearForTest();
    }

    private void createTeam(String team, String leadSession) throws Exception {
        Path dir = tempDir.resolve("teams").resolve(team);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("config.json"),
            "{\"name\":\"" + team + "\",\"leadAgentId\":\"team-lead@" + team + "\",\"leadSessionId\":\"" + leadSession
            + "\",\"members\":[{\"agentId\":\"team-lead@" + team + "\",\"name\":\"team-lead\",\"tmuxPaneId\":\"\"}]}");
        teamHelpers.registerTeamForSessionCleanup(leadSession, team);
    }

    @Test
    @DisplayName("SpawnInProcess 真实装配接线：kill 发出 member_left、解绑任务、入队受信 teammate_terminated、落 finished:true 且不串 B")
    void dualSessionIsolation_killInA_doesNotAffectB_andWiresProductionCollaborators() throws Exception {
        SpawnInProcess.InProcessSpawnOutput outA = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_A, "work A", null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(SESS_A, "tu-a"));
        SpawnInProcess.InProcessSpawnOutput outB = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_B, "work B", null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(SESS_B, "tu-b"));
        assertThat(outA.success()).isTrue();
        assertThat(outB.success()).isTrue();

        // 写 A/B 的 transcript jsonl 以验证终态绝不删历史
        Path jsonlA = tempDir.resolve(SESS_A).resolve("subagents").resolve("agent-" + outA.agentId() + ".jsonl");
        Files.writeString(jsonlA, "{\"role\":\"user\",\"content\":\"hello\"}\n");

        // 给 A 和 B 各自挂一个 in_progress 任务
        String taskA = taskService.createTask(TEAM_A,
            new Task(null, "Task A", "desc A", "working", outA.agentId(), Task.TaskStatus.IN_PROGRESS, List.of(), List.of(), Map.of()));
        String taskB = taskService.createTask(TEAM_B,
            new Task(null, "Task B", "desc B", "working", outB.agentId(), Task.TaskStatus.IN_PROGRESS, List.of(), List.of(), Map.of()));

        stompEvents.clear();
        // 先取 loop（不改变断言语义），再等首轮真正跑完：alice 的轮末 idle_notification 已入
        // team-lead 收件箱后才 clearMailbox；否则首轮结束较晚会把 available idle 补写进来，
        // 令下方“KILLED 不得补发 idle_notification”断言偶发红（生产顺序：写 idle → setMemberActive(false)）。
        AutonomousAgentLoop loopA = captureLoop(outA);
        assertThat(loopA).isNotNull();
        captureLoop(outB);
        awaitFirstRoundIdleFrom("alice", TEAM_A);
        // 清理首轮后台运行已发送的正常轮末 available idle_notification，专门锁定 kill() 本身绝不发任何 idle_notification
        TeammateMailbox.clearMailbox("team-lead", TEAM_A, SESS_A);

        // 仅 kill 会话 A 的 alice@team-iso-a
        assertThat(spawner.registry().kill(outA.taskId())).isTrue();

        // A 断言：member_left 发给 A、任务解绑、受信 teammate_terminated 仅入队 A、无 idle_notification、finished:true 落盘且 jsonl 保留
        assertThat(stompEvents).anyMatch(e -> e.contains(TEAM_A) && e.contains("member_left"));
        assertThat(stompEvents).noneMatch(e -> e.contains(TEAM_B) && e.contains("member_left"));
        assertThat(taskService.getTask(TEAM_A, taskA).orElseThrow().status()).isEqualTo(Task.TaskStatus.PENDING);
        assertThat(taskService.getTask(TEAM_A, taskA).orElseThrow().owner()).isNull();
        assertThat(TeammateMailbox.readUnreadMessages("team-lead", TEAM_A))
            .as("KILLED 不得补发 idle_notification(interrupted)").isEmpty();

        List<NotificationQueue.QueueItem> drainedA = notificationQueue.drainForQuery(false, null, SESS_A);
        assertThat(drainedA).hasSize(1);
        assertThat(drainedA.get(0).mode()).isEqualTo(NotificationQueue.MODE_TASK_NOTIFICATION);
        assertThat(drainedA.get(0).priority()).isEqualTo(NotificationQueue.Priority.NEXT);
        assertThat(drainedA.get(0).isMeta()).isTrue();
        assertThat(drainedA.get(0).agentId()).isNull();
        assertThat(drainedA.get(0).origin().kind()).isEqualTo("task-notification");
        assertThat(drainedA.get(0).value()).contains(NotificationQueue.TEAMMATE_TERMINATED_TAG).contains("Task A");

        assertThat(loopA.lastFinishedMarkerPersisted()).isTrue();
        assertThat(Files.exists(jsonlA)).as("终态绝不得删除 .jsonl 历史").isTrue();
        assertThat(AgentTranscript.readFinishedFlag(tempDir, SESS_A, outA.agentId())).contains(Boolean.TRUE);

        // B 断言：完全不受 A 的 kill / 逐出 / 配额释放 / 通知影响
        assertThat(spawner.registry().get(outB.taskId())).isPresent();
        assertThat(taskService.getTask(TEAM_B, taskB).orElseThrow().status()).isEqualTo(Task.TaskStatus.IN_PROGRESS);
        assertThat(taskService.getTask(TEAM_B, taskB).orElseThrow().owner()).isEqualTo(outB.agentId());
        assertThat(notificationQueue.drainForQuery(true, null, SESS_B)).isEmpty();
        assertThat(quota.inUse(SESS_A)).isZero();
        assertThat(quota.inUse(SESS_B)).isEqualTo(1);
    }

    @Test
    @DisplayName("leader 退出清理隔离：SessionService.delete(A) 同步清 A 的 loop/目录/通知，绝不伤及 B")
    void sessionDeleteA_syncCleanup_doesNotTouchSessionB() {
        SpawnInProcess.InProcessSpawnOutput outA = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_A, "work A", null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(SESS_A, "tu-a"));
        SpawnInProcess.InProcessSpawnOutput outB = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_B, "work B", null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(SESS_B, "tu-b"));

        captureLoop(outA);
        captureLoop(outB);

        SessionMapper sm = mock(SessionMapper.class);
        SessionRecord recA = new SessionRecord();
        recA.setId(SESS_A);
        when(sm.selectOneById(SESS_A)).thenReturn(recA);

        SessionService sessionService = new SessionService();
        ReflectionTestUtils.setField(sessionService, "sessionMapper", sm);
        ReflectionTestUtils.setField(sessionService, "messageMapper", mock(MessageMapper.class));
        ReflectionTestUtils.setField(sessionService, "sessionFileMapper", mock(SessionFileMapper.class));
        ReflectionTestUtils.setField(sessionService, "spawnInProcess", spawner);
        ReflectionTestUtils.setField(sessionService, "teamHelpers", teamHelpers);
        ReflectionTestUtils.setField(sessionService, "notificationQueue", notificationQueue);

        sessionService.delete(SESS_A);

        assertThat(spawner.registry().get(outA.taskId())).as("A 必须同步逐出").isEmpty();
        assertThat(Files.exists(teamHelpers.teamDir(TEAM_A))).as("A team 目录必须已删").isFalse();
        assertThat(spawner.registry().get(outB.taskId())).as("B loop 必须存活").isPresent();
        assertThat(Files.exists(teamHelpers.teamDir(TEAM_B))).as("B team 目录绝不可删").isTrue();
    }

    @Test
    @DisplayName("SpawnInProcess @PreDestroy 仅中止内存线程，绝不删除磁盘 team 目录")
    void preDestroy_abortsMemoryOnly_neverDeletesDiskTeamDirs() {
        SpawnInProcess.InProcessSpawnOutput outA = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_A, "work A", null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(SESS_A, "tu-a"));
        AutonomousAgentLoop loopA = captureLoop(outA);
        assertThat(loopA).isNotNull();

        spawner.shutdownActiveTeammatesOnJvmExit();

        assertThat(loopA.isAborted()).as("@PreDestroy 必须中止内存 abortController").isTrue();
        assertThat(Files.exists(teamHelpers.teamDir(TEAM_A)))
            .as("@PreDestroy 绝不得删除磁盘 team 目录").isTrue();
    }

    @Test
    @DisplayName("REST TeamController.removeMember 与 kill 并发竞态：仅解绑一次、仅发一次 teammate_terminated")
    void concurrentKillAndRemoveMember_unassignsAndNotifiesOnlyOnce() {
        spawner.registry().setKilledEvictAfterMs(3_000L); // 保持 loop 在表内验证 claimTerminalCleanup 去重
        SpawnInProcess.InProcessSpawnOutput outA = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_A, "work A", null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(SESS_A, "tu-a"));
        captureLoop(outA);
        taskService.createTask(TEAM_A,
            new Task(null, "Task A", "desc A", "working", outA.agentId(), Task.TaskStatus.IN_PROGRESS, List.of(), List.of(), Map.of()));

        TeamController controller = new TeamController();
        ReflectionTestUtils.setField(controller, "teamHelpers", teamHelpers);
        ReflectionTestUtils.setField(controller, "teamStatusPublisher", publisher);
        ReflectionTestUtils.setField(controller, "spawnInProcess", spawner);
        ReflectionTestUtils.setField(controller, "taskService", taskService);
        ReflectionTestUtils.setField(controller, "notificationQueue", notificationQueue);

        // 先 removeMember 抢占成功
        controller.removeMember(TEAM_A, outA.agentId());
        // 随后 kill 再次触发：不得双发 member_left、不得双发 teammate_terminated
        stompEvents.clear();
        assertThat(spawner.registry().kill(outA.taskId())).isTrue();

        assertThat(stompEvents).noneMatch(e -> e.contains("member_left"));
        List<NotificationQueue.QueueItem> drained = notificationQueue.drainForQuery(false, null, SESS_A);
        assertThat(drained).as("removeMember + kill 并发只产生 1 条受信 teammate_terminated").hasSize(1);
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private AutonomousAgentLoop captureLoop(SpawnInProcess.InProcessSpawnOutput out) {
        if (out == null || out.taskId() == null) {
            return null;
        }
        return spawner.registry().get(out.taskId()).map(loop -> {
            fixtureLoops.add(loop);
            return loop;
        }).orElse(null);
    }

    private static String agentIdOf(AutonomousAgentLoop loop) {
        if (loop == null || loop.taskState() == null || loop.taskState().identity() == null) {
            return null;
        }
        return loop.taskState().identity().agentId();
    }

    private static Set<String> liveThreads(Collection<String> exactNames) {
        Set<String> live = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (exactNames.contains(thread.getName())) {
                live.add(thread.getName() + "(" + thread.getState() + ")");
            }
        }
        return live;
    }

    private static void awaitThreadsGone(Collection<String> exactNames, long timeoutMs)
            throws InterruptedException {
        if (exactNames == null || exactNames.isEmpty()) {
            return;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        Set<String> live = liveThreads(exactNames);
        while (!live.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            live = liveThreads(exactNames);
        }
        assertThat(live).as("本 fixture 的 teammate 线程未在 %dms 内退出: %s", timeoutMs, exactNames).isEmpty();
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /**
     * 有界等待 alice 首轮轮末 idle_notification 真正进入 team-lead 收件箱（不固定 sleep、不重跑赌绿）。
     * 生产顺序（AutonomousAgentLoop: sendIdleNotification）为「写 idle → setMemberActive(false)」，
     * 故本条件成立即证明首轮已跑完、轮末通知已落盘；随后 clearMailbox 不会与迟到补写相撞。
     */
    private void awaitFirstRoundIdleFrom(String from, String team) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (hasIdleNotificationFrom(from, team)) {
                return;
            }
            Thread.sleep(20);
        }
        List<TeammateMailbox.TeammateMessage> inbox = TeammateMailbox.readUnreadMessages("team-lead", team);
        String first = inbox.isEmpty() ? "<empty>"
            : inbox.get(0).from() + "/" + envelopeType(inbox.get(0).text());
        assertThat(hasIdleNotificationFrom(from, team))
            .as("首轮 idle_notification 未在 10s 内进入 team-lead 收件箱（inbox大小=%d, 首条 from/type=%s）",
                inbox.size(), first)
            .isTrue();
    }

    private static boolean hasIdleNotificationFrom(String from, String team) {
        for (TeammateMailbox.TeammateMessage m : TeammateMailbox.readUnreadMessages("team-lead", team)) {
            if (!from.equals(m.from()) || m.text() == null) {
                continue;
            }
            try {
                JsonNode node = new ObjectMapper().readTree(m.text());
                if (node != null && "idle_notification".equals(node.path("type").asText())) {
                    return true;
                }
            } catch (Exception ignore) {
                // 非 JSON / 半写帧不算命中，继续等待
            }
        }
        return false;
    }

    private static String envelopeType(String text) {
        if (text == null) {
            return "<null>";
        }
        try {
            JsonNode node = new ObjectMapper().readTree(text);
            String type = node == null ? null : node.path("type").asText(null);
            return type != null ? type : "<no-type>";
        } catch (Exception e) {
            return "<unparsable>";
        }
    }
}
