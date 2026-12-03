package com.nexusai.application.agent.subagent;

import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskService;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.infra.util.AbortControllerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W8-01 · AutonomousAgentLoop 终端转换（completed/failed/killed）+ notified/endTime/evict/SDK 链 +
 * tryAutoClaimAndExecute 接线 · 对齐 CC inProcessRunner.ts:1419-1533 + spawnInProcess.ts:227-328。
 *
 * <p><b>WHY（规则九）</b>：CC 终端转换的核心价值是<b>防双发</b>——killInProcessTeammate
 * 已置 killed + notified:true 后，runner 的 completed/failed 转换必须通过
 * {@code status !== 'running'} 守卫跳过（inProcessRunner.ts:1428/:1479 alreadyTerminal），
 * 否则会 killed→completed 翻转 + 重复 emitTaskTerminatedSdk 双发 bookend。本测试验证 Java
 * 侧同样守卫：terminal 后再调用转换必须 no-op 且不重复发 SDK 事件。
 */
@DisplayName("W8-01 · AutonomousAgentLoop 终端转换 + notified/endTime/evict/SDK 链 + claim 接线")
class AutonomousAgentLoopTerminalTest {

    @TempDir
    Path tempDir;

    /** 记录 updateTaskState 最后一次写入的 terminal state (evict 前捕获) */
    static final class RecordingFramework extends TaskFrameworkService {
        BackgroundTask lastTerminal;
        RecordingFramework(SdkEventQueue sdkQueue) { super(sdkQueue); }
        @Override
        public void updateTaskState(String taskId, BackgroundTask newState) {
            this.lastTerminal = newState;
            super.updateTaskState(taskId, newState);
        }
    }

    /** C2 · 注册任务与 drain 必须用同一会话键（旧实现的 null 全量取已被会话桶取代）。 */
    private static final String SESSION = "sess-term";

    private RecordingFramework framework;
    private SdkEventQueue sdkQueue;
    private TaskService taskService;
    private AutonomousAgentLoop loop;

    private void setUp(String taskId) {
        sdkQueue = new SdkEventQueue();
        framework = new RecordingFramework(sdkQueue);
        taskService = new TaskService(tempDir);
        loop = new AutonomousAgentLoop();
        loop.setTaskFrameworkService(framework);
        loop.setSdkEventQueue(sdkQueue);
        loop.setTaskService(taskService);
        loop.setTaskId(taskId);
        loop.setAgentId("alice");
        loop.setAgentName("alice");
        loop.setTeamName("research-team");
        // 注册一个 running 的 in_process_teammate 任务
        BackgroundTask task = new BackgroundTask(
            taskId, TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "alice teammate", null,
            System.currentTimeMillis(), null, null,
            "/tmp/" + taskId + ".out", 0L, false,
            null, true)
            // C2 · 任务必须带归属会话，否则终态 task_notification 无法归属（会被队列 fail-loud 丢弃）
            .withSessionId(SESSION);
        framework.registerTask(task);
    }

    private SdkEventQueue.TaskNotificationEvent onlyNotification(String session) {
        return sdkQueue.drainSdkEvents(session).stream()
            .map(SdkEventQueue.DrainedSdkEvent::event)
            .filter(e -> e instanceof SdkEventQueue.TaskNotificationEvent)
            .map(e -> (SdkEventQueue.TaskNotificationEvent) e)
            .findFirst()
            .orElse(null);
    }

    @Test
    @DisplayName("complete(): 仅 running 可转换; 已 terminal 时 no-op 且不重复发 SDK（inProcessRunner.ts:1420-1461）")
    void complete_onlyRunning_guardPreventsDoubleEmit() {
        // WHY: CC :1428 alreadyTerminal 守卫 —— kill 后 completed 不应翻转/双发
        setUp("t1");
        loop.setAbortController(AbortControllerFactory.create());

        boolean first = loop.complete();
        assertThat(first).as("running 任务应转换成功").isTrue();

        // 状态 + notified + endTime（evict 前捕获）
        BackgroundTask after = framework.lastTerminal;
        assertThat(after).as("updateTaskState 必须被调用").isNotNull();
        assertThat(after.status()).isEqualTo(BackgroundTaskStatus.COMPLETED);
        assertThat(after.notified()).as("completed 必须 notified:true").isTrue();
        assertThat(after.endTime()).as("completed 必须设置 endTime").isNotNull();

        // SDK bookend 只发一次 completed
        SdkEventQueue.TaskNotificationEvent evt = onlyNotification(SESSION);
        assertThat(evt).as("必须发出 task_notification").isNotNull();
        assertThat(evt.status()).isEqualTo("completed");

        // 再次调用 → no-op（alreadyTerminal）
        boolean second = loop.complete();
        assertThat(second).as("已 terminal 时 complete 必须 no-op").isFalse();
        assertThat(onlyNotification(SESSION)).as("不得重复发 SDK").isNull();
    }

    @Test
    @DisplayName("fail(): FAILED + notified + endTime + SDK 'failed' + alreadyTerminal 守卫")
    void fail_setsFailedState() {
        // WHY: CC :1465-1533 —— 异常退出也必须闭合 bookend, 否则 task_started 无对偶
        setUp("t2");

        boolean ok = loop.fail("boom");
        assertThat(ok).isTrue();

        BackgroundTask after = framework.lastTerminal;
        assertThat(after).isNotNull();
        assertThat(after.status()).isEqualTo(BackgroundTaskStatus.FAILED);
        assertThat(after.notified()).isTrue();
        assertThat(after.endTime()).isNotNull();

        SdkEventQueue.TaskNotificationEvent evt = onlyNotification(SESSION);
        assertThat(evt).as("必须发出 task_notification").isNotNull();
        assertThat(evt.status()).isEqualTo("failed");

        // alreadyTerminal 守卫
        assertThat(loop.fail("again")).as("已 failed 时 fail 必须 no-op").isFalse();
        assertThat(onlyNotification(SESSION)).as("不得重复发 SDK").isNull();
    }

    @Test
    @DisplayName("kill(): abortController 触发 + KILLED + notified + SDK 'stopped'（spawnInProcess.ts:227-328）")
    void kill_abortsAndSetsKilled() {
        // WHY: CC :256 abort + :280-296 status:'killed'+notified:true+endTime —— 中断路径
        //      必须闭合 bookend, 且 abort 必须真实触发以停止运行中的 worker
        setUp("t3");
        AbortControllerFactory.AbortControllerRef abort = AbortControllerFactory.create();
        loop.setAbortController(abort);

        boolean killed = loop.kill();
        assertThat(killed).isTrue();
        assertThat(abort.aborted().get()).as("kill 必须触发 abortController.abort()").isTrue();

        BackgroundTask after = framework.lastTerminal;
        assertThat(after).isNotNull();
        assertThat(after.status()).isEqualTo(BackgroundTaskStatus.KILLED);
        assertThat(after.notified()).isTrue();
        assertThat(after.endTime()).isNotNull();

        SdkEventQueue.TaskNotificationEvent evt = onlyNotification(SESSION);
        assertThat(evt).as("必须发出 task_notification").isNotNull();
        assertThat(evt.status()).isEqualTo("stopped");

        // 重复 kill → no-op
        assertThat(loop.kill()).isFalse();
        assertThat(onlyNotification(SESSION)).as("不得重复发 SDK").isNull();
    }

    @Test
    @DisplayName("tryAutoClaimAndExecute(): 认领 pending 未 owner 任务并置 in_progress（inProcessRunner.ts:624-657）")
    void tryAutoClaimAndExecute_claimsPendingTask() {
        // WHY: CC tryClaimNextTask —— 轮询 task-list 认领未认领任务; Java 当前恒 false (W8-J-01)
        //      接线后应真实认领, 否则 teammate 永远不干活
        sdkQueue = new SdkEventQueue();
        framework = new RecordingFramework(sdkQueue);
        taskService = new TaskService(tempDir);
        loop = new AutonomousAgentLoop();
        loop.setTaskService(taskService);
        loop.setTaskListId("team-list");
        loop.setAgentName("alice");

        taskService.createTask("team-list", new com.nexusai.application.agent.tasks.Task(
            "9", "do thing", "desc", null, null,
            com.nexusai.application.agent.tasks.Task.TaskStatus.PENDING,
            List.of(), List.of(), Map.of()));

        Optional<String> claimed = loop.tryAutoClaimAndExecute();
        assertThat(claimed).as("应认领一个 pending 任务").isPresent();

        com.nexusai.application.agent.tasks.Task after =
            taskService.listTasks("team-list").get(0);
        assertThat(after.owner()).as("认领后 owner 应写入 alice").isEqualTo("alice");
        assertThat(after.status()).as("认领后应置 in_progress").isEqualTo(
            com.nexusai.application.agent.tasks.Task.TaskStatus.IN_PROGRESS);
    }

    @Test
    @DisplayName("W8-04 REWORK E4: complete() 经 outboundSink 投递 task_status attachment（通知链真实闭环）")
    void complete_deliversTaskStatusAttachmentToOutboundSink() {
        // WHY: 反射器 E4 —— 之前 outboundSink 无生产/测试调用方，终端转换产出的 task_status
        //      attachment 被丢弃（if(outboundSink!=null) 恒不成立），不进入会话消息库 → 折叠链
        //      GET /messages 无 in_process_teammate 输入。本测试验证接线后 complete() 真实经
        //      outboundSink 投递 task_status attachment（生产接线 = SpawnInProcess 指向
        //      MessageService.appendMessage 落库，反射器要求通知链闭环有输入）。
        setUp("t4");
        loop.setAbortController(AbortControllerFactory.create());
        List<com.nexusai.model.session.dto.ChatMessageDto> received = new java.util.ArrayList<>();
        loop.setOutboundSink(received::add);

        boolean advanced = loop.complete();
        assertThat(advanced).as("running 任务应转换成功").isTrue();

        assertThat(received).as("complete() 必须经 outboundSink 投递 1 条 task_status attachment").hasSize(1);
        com.nexusai.model.session.dto.ChatMessageDto att = received.get(0);
        assertThat(att.author()).as("attachment.author = 'attachment'").isEqualTo("attachment");
        assertThat(att.subtype()).as("attachment.subtype = 'task_status'").isEqualTo("task_status");
        assertThat(att.content()).as("载荷含 taskType=in_process_teammate + status=completed")
            .contains("\"taskType\":\"in_process_teammate\"")
            .contains("\"status\":\"completed\"");
        // 折叠链可命中：两条该产物 → 折叠为 teammate_shutdown_batch（完成通知链 = 折叠链输入）
        List<com.nexusai.model.session.dto.ChatMessageDto> collapsed =
            com.nexusai.application.agent.team.TeammateMessageFoldingChain.collapse(
                List.of(att, att));
        assertThat(collapsed).as("两条 teammate shutdown attachment 折叠为 1 条 batch").hasSize(1);
        assertThat(collapsed.get(0).subtype()).isEqualTo("teammate_shutdown_batch");
    }

    @Test
    @DisplayName("Fix-Lifecycle 终态 finished marker：合法会话落盘 finished:true 且不删历史；非法会话/坏盘失败完全可见且绝不写 user.dir")
    void persistTerminalFinishedMarker_realSuccessAndObservableFailures_noUserDirFallback() throws Exception {
        java.nio.file.Path goodRoot = tempDir.resolve("good-sessions");
        java.nio.file.Files.createDirectories(goodRoot.resolve(SESSION).resolve("subagents"));
        String stableAgentId = "alice@research-team";
        java.nio.file.Path jsonl = goodRoot.resolve(SESSION).resolve("subagents").resolve("agent-" + stableAgentId + ".jsonl");
        java.nio.file.Files.writeString(jsonl, "{\"role\":\"user\",\"content\":\"hi\"}\n");

        setUp("t-fin-ok");
        loop.setAgentId(stableAgentId);
        loop.setSessionDirResolver(sid -> goodRoot);
        loop.setTaskState(new com.nexusai.application.agent.team.InProcessTeammateTaskState(
            "t-fin-ok",
            new com.nexusai.application.agent.team.TeammateIdentity(stableAgentId, "alice", "research-team", null, false, SESSION),
            "init", null, false, null, null, new java.util.ArrayList<>(), java.util.Set.of(), new java.util.ArrayList<>(),
            false, false, 0, 0, AbortControllerFactory.create(), null, () -> {}, new java.util.ArrayList<>()));

        assertThat(loop.complete()).isTrue();
        assertThat(loop.lastFinishedMarkerPersisted()).isTrue();
        assertThat(loop.lastFinishedMarkerFailureReason()).isNull();
        assertThat(java.nio.file.Files.exists(jsonl)).as("绝不删除 .jsonl 历史").isTrue();
        assertThat(AgentTranscript.readFinishedFlag(goodRoot, SESSION, stableAgentId)).contains(Boolean.TRUE);

        // 故障 1：NO_SESSION 必须拦截，绝不调用 sessionDirResolver 或写 user.dir
        java.util.List<String> failureEvents = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean resolverCalledForNoSession = new java.util.concurrent.atomic.AtomicBoolean(false);
        AutonomousAgentLoop badNoSess = new AutonomousAgentLoop();
        badNoSess.setAgentId(stableAgentId);
        badNoSess.setSessionDirResolver(sid -> {
            resolverCalledForNoSession.set(true);
            return goodRoot;
        });
        badNoSess.setPersistenceFailureListener((k, r) -> failureEvents.add(k + ":" + r));
        badNoSess.setTaskState(new com.nexusai.application.agent.team.InProcessTeammateTaskState(
            "t-no-sess",
            new com.nexusai.application.agent.team.TeammateIdentity(stableAgentId, "alice", "research-team", null, false,
                com.nexusai.common.SessionKeys.NO_SESSION),
            "init", null, false, null, null, new java.util.ArrayList<>(), java.util.Set.of(), new java.util.ArrayList<>(),
            false, false, 0, 0, null, null, () -> {}, new java.util.ArrayList<>()));
        assertThat(badNoSess.persistTerminalFinishedMarker()).isFalse();
        assertThat(resolverCalledForNoSession.get()).as("NO_SESSION 绝不得进入 sessionDirResolver").isFalse();
        assertThat(badNoSess.lastFinishedMarkerPersisted()).isFalse();
        assertThat(badNoSess.lastFinishedMarkerFailureReason()).isEqualTo("missing_parent_session_id");
        assertThat(failureEvents).contains(stableAgentId + ":missing_parent_session_id");

        // 故障 2：目标 .meta.json 损坏（非 JSON 对象）→ AgentTranscript.markFinished 返回 false → 失败完全可见
        java.nio.file.Path corruptMeta = goodRoot.resolve(SESSION).resolve("subagents").resolve("agent-corrupt@t.meta.json");
        java.nio.file.Files.writeString(corruptMeta, "[not-an-object");
        AutonomousAgentLoop badIo = new AutonomousAgentLoop();
        badIo.setAgentId("corrupt@t");
        badIo.setSessionDirResolver(sid -> goodRoot);
        badIo.setPersistenceFailureListener((k, r) -> failureEvents.add(k + ":" + r));
        badIo.setTaskState(new com.nexusai.application.agent.team.InProcessTeammateTaskState(
            "t-corrupt",
            new com.nexusai.application.agent.team.TeammateIdentity("corrupt@t", "corrupt", "t", null, false, SESSION),
            "init", null, false, null, null, new java.util.ArrayList<>(), java.util.Set.of(), new java.util.ArrayList<>(),
            false, false, 0, 0, null, null, () -> {}, new java.util.ArrayList<>()));
        assertThat(badIo.persistTerminalFinishedMarker()).isFalse();
        assertThat(badIo.lastFinishedMarkerPersisted()).isFalse();
        assertThat(badIo.lastFinishedMarkerFailureReason()).isEqualTo("mark_finished_io_failed");
        assertThat(failureEvents).contains("corrupt@t:mark_finished_io_failed");
    }

    @Test
    @DisplayName("Fix-Lifecycle D6-1 反例回归：连续 5 次删盘失败后恢复 + 插入高优消息/shutdown_request 不重复投递旧消息，且磁盘真正清净")
    void d6_1_consecutiveDeleteFailureRecoveryWithHighPriority_neverDuplicatesAndCleansDisk() throws Exception {
        com.nexusai.application.agent.team.TeammateMailbox.resetLedgerForTest();
        com.nexusai.application.agent.tasks.TaskSystemConfig.clearForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        System.setProperty("nexusai.experimental.agent-teams", "true");
        try {
            String team = "d61-team";
            String sessA = "sess-d61-a";
            String sessB = "sess-d61-b";
            java.nio.file.Path teamDir = tempDir.resolve("teams").resolve(team);
            java.nio.file.Files.createDirectories(teamDir);
            java.nio.file.Files.writeString(teamDir.resolve("config.json"),
                "{\"name\":\"" + team + "\",\"leadAgentId\":\"team-lead@" + team + "\",\"leadSessionId\":\"" + sessA
                + "\",\"members\":[{\"agentId\":\"team-lead@" + team + "\",\"name\":\"team-lead\",\"tmuxPaneId\":\"\"},"
                + "{\"agentId\":\"alice@" + team + "\",\"name\":\"alice\",\"tmuxPaneId\":\"in-process\"},"
                + "{\"agentId\":\"bob@" + team + "\",\"name\":\"bob\",\"tmuxPaneId\":\"in-process\"}]}");

            // 写入两条无 msg_id 的同内容旧帧（验证多重集精确计数）+ 一条带 msg_id 新帧 m1
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.writeToMailboxReturningId(
                "alice", com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage.of(
                    "bob", "m1-from-bob", com.nexusai.application.agent.team.TeammateMailbox.isoNow(), null),
                team, sessA)).isPresent();

            AutonomousAgentLoop loopA = new AutonomousAgentLoop();
            loopA.setAgentName("alice");
            loopA.setTeamName(team);
            loopA.setTaskState(new com.nexusai.application.agent.team.InProcessTeammateTaskState(
                "t-d61-a",
                new com.nexusai.application.agent.team.TeammateIdentity("alice@" + team, "alice", team, null, false, sessA),
                "init", null, false, null, null, new java.util.ArrayList<>(), java.util.Set.of(), new java.util.ArrayList<>(),
                true, false, 0, 0, AbortControllerFactory.create(), null, () -> {}, new java.util.ArrayList<>()));

            java.lang.reflect.Method poll =
                AutonomousAgentLoop.class.getDeclaredMethod("pollMailboxForNextPrompt", String.class, String.class);
            poll.setAccessible(true);

            java.nio.file.Path inboxA = com.nexusai.application.agent.team.TeammateMailbox.getInboxPath("alice", team);
            assertThat(inboxA.toFile().setReadOnly()).isTrue();
            try {
                // 内存人类直发不受磁盘只读拒门影响
                loopA.injectUserMessage("direct-user-prompt");
                AutonomousAgentLoop.WaitResult direct = loopA.waitForNextPromptOrShutdown();
                assertThat(direct.origin()).isEqualTo(AutonomousAgentLoop.WaitResult.Origin.IN_MEMORY_USER);
                assertThat(direct.text()).isEqualTo("direct-user-prompt");

                // 连续 4 次失败重试，第 5 次投递 m1 并记入 deliveredUnmarkedCounts
                for (int i = 0; i < 4; i++) {
                    assertThat((Optional<?>) poll.invoke(loopA, "alice", team)).isEmpty();
                }
                @SuppressWarnings("unchecked")
                Optional<AutonomousAgentLoop.WaitResult> r5 =
                    (Optional<AutonomousAgentLoop.WaitResult>) poll.invoke(loopA, "alice", team);
                assertThat(r5).isPresent();
                assertThat(r5.get().text()).isEqualTo("m1-from-bob");

                // 会话 B 完全不受会话 A 只读故障阻塞
                String teamB = "d61-team-b";
                assertThat(com.nexusai.application.agent.team.TeammateMailbox.writeToMailboxReturningId(
                    "carol", com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage.of(
                        "team-lead", "msg-for-B", com.nexusai.application.agent.team.TeammateMailbox.isoNow(), null),
                    teamB, sessB)).isPresent();
                AutonomousAgentLoop loopB = new AutonomousAgentLoop();
                loopB.setAgentName("carol");
                loopB.setTeamName(teamB);
                loopB.setTaskState(new com.nexusai.application.agent.team.InProcessTeammateTaskState(
                    "t-d61-b",
                    new com.nexusai.application.agent.team.TeammateIdentity("carol@" + teamB, "carol", teamB, null, false, sessB),
                    "init", null, false, null, null, new java.util.ArrayList<>(), java.util.Set.of(), new java.util.ArrayList<>(),
                    true, false, 0, 0, AbortControllerFactory.create(), null, () -> {}, new java.util.ArrayList<>()));
                @SuppressWarnings("unchecked")
                Optional<AutonomousAgentLoop.WaitResult> rB =
                    (Optional<AutonomousAgentLoop.WaitResult>) poll.invoke(loopB, "carol", teamB);
                assertThat(rB).isPresent();
                assertThat(rB.get().text()).isEqualTo("msg-for-B");
            } finally {
                inboxA.toFile().setWritable(true);
            }

            // 磁盘恢复可写 + 插入高优 team-lead 消息 m2
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.writeToMailboxReturningId(
                "alice", com.nexusai.application.agent.team.TeammateMailbox.TeammateMessage.of(
                    "team-lead", "m2-from-lead", com.nexusai.application.agent.team.TeammateMailbox.isoNow(), null),
                team, sessA)).isPresent();

            // 第 6 轮投递高优 m2，同时把滞留 m1 一并从磁盘清除
            @SuppressWarnings("unchecked")
            Optional<AutonomousAgentLoop.WaitResult> r6 =
                (Optional<AutonomousAgentLoop.WaitResult>) poll.invoke(loopA, "alice", team);
            assertThat(r6).isPresent();
            assertThat(r6.get().text()).isEqualTo("m2-from-lead");

            // 磁盘必须已清净（不靠内存永久掩盖），且第 7 轮不再二次投递 m1
            assertThat(com.nexusai.application.agent.team.TeammateMailbox.readUnreadMessages("alice", team))
                .as("恢复删盘必须连带清除滞留 m1，不得靠内存永久掩盖磁盘残留").isEmpty();
            assertThat((Optional<?>) poll.invoke(loopA, "alice", team))
                .as("D6-1: m1 绝不得被二次投递").isEmpty();

            // 无 msg_id 同内容旧帧多重集精准性：两份完全相同的旧帧在只读下第 5 次投 1 份，恢复后第 2 份仍被投递
            java.nio.file.Files.writeString(inboxA,
                "[{\"from\":\"bob\",\"text\":\"dup-legacy\",\"timestamp\":\"2026-12-03T00:00:00Z\",\"read\":false},"
                + "{\"from\":\"bob\",\"text\":\"dup-legacy\",\"timestamp\":\"2026-12-03T00:00:00Z\",\"read\":false}]");
            assertThat(inboxA.toFile().setReadOnly()).isTrue();
            try {
                for (int i = 0; i < 4; i++) assertThat((Optional<?>) poll.invoke(loopA, "alice", team)).isEmpty();
                @SuppressWarnings("unchecked")
                Optional<AutonomousAgentLoop.WaitResult> legacy1 =
                    (Optional<AutonomousAgentLoop.WaitResult>) poll.invoke(loopA, "alice", team);
                assertThat(legacy1).isPresent();
                assertThat(legacy1.get().text()).isEqualTo("dup-legacy");
            } finally {
                inboxA.toFile().setWritable(true);
            }
            @SuppressWarnings("unchecked")
            Optional<AutonomousAgentLoop.WaitResult> legacy2 =
                (Optional<AutonomousAgentLoop.WaitResult>) poll.invoke(loopA, "alice", team);
            assertThat(legacy2).as("多重集计数=2 已投 1 份，剩余第 2 份旧帧仍必须投递").isPresent();
            assertThat(legacy2.get().text()).isEqualTo("dup-legacy");
            assertThat((Optional<?>) poll.invoke(loopA, "alice", team)).isEmpty();
        } finally {
            com.nexusai.application.agent.team.TeammateMailbox.resetLedgerForTest();
            com.nexusai.application.agent.tasks.TaskSystemConfig.clearForTest();
            System.clearProperty("nexusai.task.config-dir");
            System.clearProperty("nexusai.experimental.agent-teams");
        }
    }
}
