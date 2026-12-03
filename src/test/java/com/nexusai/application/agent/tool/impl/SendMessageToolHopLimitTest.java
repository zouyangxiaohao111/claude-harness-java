package com.nexusai.application.agent.tool.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.messaging.MessageRecipientResolver;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentObserverService;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.subagent.ResumeQuota;
import com.nexusai.application.agent.subagent.StopMarkers;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Fix-Hop-Name Part A · 真实 SendMessageTool → TeammateMailbox 端到端 hop50 门禁测试：
 * <ul>
 *   <li>边界精确（前 50 放、第 51 拒 hop_loop、第 52 仍拒）；</li>
 *   <li>无序规范二元对（25+25=50 放，第 51 任一方向拒）；</li>
 *   <li>主会话重置（senderKey==null 永不自限且清空目标全部旧 pair）；</li>
 *   <li>第三方重置 + 防子串误删（a@t1 不得误删 ab@t1）；</li>
 *   <li>前置门禁（stoppedByPerson / observer / 结构化消息 / unresolved）不消耗 hop；</li>
 *   <li>后置失败（inbox 写盘失败 / ResumeQuota session_full）消耗 hop 不回滚，保留本地 ResumeQuota；</li>
 *   <li>同裸名跨 team / 跨会话（A/B 隔离，零跨 owner 副作用）；</li>
 *   <li>并发增计数与第三方重置同 owner 线性化。</li>
 * </ul>
 */
@DisplayName("SendMessageTool · Teammate/Subagent Hop50 门禁与多会话隔离")
class SendMessageToolHopLimitTest {

    private static final String SESS_A = "sess-hop-a";
    private static final String SESS_B = "sess-hop-b";
    private static final String TEAM_1 = "team-hop-1";
    private static final String TEAM_A = "team-hop-a";
    private static final String TEAM_B = "team-hop-b";

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    private SendMessageTool tool;
    private AgentNameRegistry agents;
    private SpawnInProcess spawner;
    private BackgroundTaskRunner runner;
    private StopMarkers stopMarkers;
    private AgentObserverService observerService;
    private final Map<String, BackgroundTask> tasksByKey = new LinkedHashMap<>();
    private final Map<String, Boolean> observerFlags = new LinkedHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        TaskSystemConfig.clearForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        for (String sess : List.of(SESS_A, SESS_B)) {
            SessionCwdHolder.set(sess, tempDir.toAbsolutePath().normalize().toString());
            SessionCwdHolder.setOriginalCwd(sess, tempDir.toAbsolutePath().normalize().toString());
            Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
        }

        agents = new AgentNameRegistry();
        agents.setSessionDirResolver(id -> tempDir);
        spawner = new SpawnInProcess((TaskFrameworkService) null);
        spawner.setAgentNameRegistry(agents);
        spawner.setSessionDirResolver(id -> tempDir);

        runner = mock(BackgroundTaskRunner.class);
        when(runner.findTask(anyString())).thenAnswer(inv ->
            Optional.ofNullable(tasksByKey.get(inv.getArgument(0, String.class))));
        when(runner.getTask(anyString())).thenAnswer(inv ->
            Optional.ofNullable(tasksByKey.get(inv.getArgument(0, String.class))));

        stopMarkers = new StopMarkers();
        observerService = mock(AgentObserverService.class);
        when(observerService.isObserverAgentId(anyString())).thenAnswer(inv ->
            Boolean.TRUE.equals(observerFlags.get(inv.getArgument(0, String.class))));

        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(agents);

        tool = new SendMessageTool(new TeamHelpers());
        tool.setRecipientResolver(resolver);
        tool.setAgentNameRegistry(agents);
        tool.setSpawnInProcess(spawner);
        tool.setBackgroundTaskRunner(runner);
        tool.setStopMarkers(stopMarkers);
        tool.setAgentObserverService(observerService);
        tool.setSessionDirResolver(id -> tempDir);
    }

    @AfterEach
    void tearDown() {
        for (String sess : List.of(SESS_A, SESS_B)) {
            SessionCwdHolder.clear(sess);
            SessionCwdHolder.clearOriginalCwd(sess);
        }
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
    }

    @Test
    @DisplayName("1. 边界精确：前 50 次交替互发全放行落 inbox，第 51/52 次拒 hop_loop 且不写 inbox")
    void boundary_50Allowed_51And52Rejected() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta");

        for (int i = 1; i <= 50; i++) {
            boolean aToB = (i % 2 == 1);
            String sender = aToB ? "alpha" : "beta";
            String recipient = aToB ? "beta" : "alpha";
            JsonNode out = sendPlain(SESS_A, TEAM_1, sender, recipient, "msg-" + i);
            assertThat(out.path("success").asBoolean())
                .as("第 %d 次发送必须放行", i).isTrue();
        }
        assertThat(TeammateMailbox.readMailbox("beta", TEAM_1)).hasSize(25);
        assertThat(TeammateMailbox.readMailbox("alpha", TEAM_1)).hasSize(25);

        JsonNode out51 = sendPlain(SESS_A, TEAM_1, "alpha", "beta", "msg-51");
        assertThat(out51.path("success").asBoolean()).as("第 51 次必须被拒").isFalse();
        assertThat(out51.path("degradedClass").asText()).isEqualTo("hop_loop");
        assertThat(out51.path("message").asText())
            .contains("Too many messages have gone between you and beta")
            .contains("Tell \"main\"");
        assertThat(TeammateMailbox.readMailbox("beta", TEAM_1))
            .as("hop_loop 拒绝后不得写盘到收件箱").hasSize(25);

        JsonNode out52 = sendPlain(SESS_A, TEAM_1, "beta", "alpha", "msg-52");
        assertThat(out52.path("success").asBoolean()).as("第 52 次未重置仍须拒").isFalse();
        assertThat(out52.path("degradedClass").asText()).isEqualTo("hop_loop");
    }

    @Test
    @DisplayName("2. 无序二元对：alpha->beta 25 次 + beta->alpha 25 次 = 50 放行，第 51 任一方向均拒")
    void unorderedPair_25Plus25_51RejectedEitherDirection() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta");

        for (int i = 1; i <= 25; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "a-" + i).path("success").asBoolean()).isTrue();
        }
        for (int i = 1; i <= 25; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "beta", "alpha", "b-" + i).path("success").asBoolean()).isTrue();
        }

        JsonNode rejectAB = sendPlain(SESS_A, TEAM_1, "alpha", "beta", "a-26");
        assertThat(rejectAB.path("success").asBoolean()).isFalse();
        assertThat(rejectAB.path("degradedClass").asText()).isEqualTo("hop_loop");

        JsonNode rejectBA = sendPlain(SESS_A, TEAM_1, "beta", "alpha", "b-26");
        assertThat(rejectBA.path("success").asBoolean()).isFalse();
        assertThat(rejectBA.path("degradedClass").asText()).isEqualTo("hop_loop");
    }

    @Test
    @DisplayName("3. 主会话重置：senderKey==null 永不自限且清空目标全部旧 pair")
    void mainSessionReset_alwaysAdmitsAndResetsRecipientPairs() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta");

        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "m-" + i).path("success").asBoolean()).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "m-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");

        // 主会话连发 55 条均须放行（不自限）且重置 (alpha@team-hop-1, beta@team-hop-1)
        for (int i = 1; i <= 55; i++) {
            JsonNode mainOut = sendFromMain(SESS_A, TEAM_1, "beta", "human-" + i);
            assertThat(mainOut.path("success").asBoolean())
                .as("主会话第 %d 条必放行、不自限", i).isTrue();
        }

        // 重置后 alpha -> beta 从第 1 次重新放行到 50，第 51 再拒
        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "after-" + i).path("success").asBoolean())
                .as("主会话重置后第 %d 次必须放行", i).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "after-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");
    }

    @Test
    @DisplayName("4. 第三方重置 + 严防子串误删（d->bob@t1 不得清零 super-bob@t1<->c@t1）")
    void thirdPartyReset_andNoSubstringFalseReset() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta", "gamma", "super-bob", "bob", "c", "d");

        // 4a. gamma -> beta 重置 (alpha, beta)
        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "m-" + i).path("success").asBoolean()).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "m-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");
        assertThat(sendPlain(SESS_A, TEAM_1, "gamma", "beta", "third-party").path("success").asBoolean()).isTrue();
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "resumed-1").path("success").asBoolean())
            .as("第三方给 beta 发消息后 (alpha, beta) 必须已清零").isTrue();

        // 4b. 防子串误删：(super-bob@t1, c@t1) 达 50，此时 d@t1 -> bob@t1
        //     注意 "super-bob@team-hop-1".contains("bob@team-hop-1") 为真，CC 原版 p.includes(r) 会误删！
        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "super-bob", "c", "sb-" + i).path("success").asBoolean()).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_1, "d", "bob", "substring-probe").path("success").asBoolean()).isTrue();

        JsonNode sbToC51 = sendPlain(SESS_A, TEAM_1, "super-bob", "c", "sb-51");
        assertThat(sbToC51.path("success").asBoolean())
            .as("d->bob@t1 绝不得误删 (super-bob@t1, c@t1)，第 51 次必拒").isFalse();
        assertThat(sbToC51.path("degradedClass").asText()).isEqualTo("hop_loop");
    }

    @Test
    @DisplayName("5. 前置门禁不消耗 hop：stoppedByPerson / observer / 结构化消息 / unresolved 均不计数")
    void preGates_doNotConsumeHops() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta", "stopped-mate", "obs-mate");

        // 5a. stoppedByPerson：退役态 + 停止标记 → 连续 60 次被拒
        String stoppedId = "stopped-mate@" + TEAM_1;
        String stoppedTaskId = findTaskId(stoppedId);
        tasksByKey.remove(stoppedId);
        tasksByKey.remove(stoppedTaskId);
        spawner.registry().kill(stoppedTaskId);
        agents.retireAgent(SESS_A, "stopped-mate", stoppedId, "killed", "user");
        stopMarkers.markStopped(stoppedId);
        for (int i = 1; i <= 60; i++) {
            JsonNode out = sendPlain(SESS_A, TEAM_1, "alpha", "stopped-mate", "s-" + i);
            assertThat(out.path("success").asBoolean()).isFalse();
            assertThat(out.path("degradedClass").asText()).isEqualTo("not_reachable");
        }
        // 恢复为运行态并清停止标记 → 第 1..50 次须全部放行（证明 60 次前置拒未消耗 hop）
        stopMarkers.clear(stoppedId);
        registerLiveTeammate(SESS_A, TEAM_1, "stopped-mate", "t-stopped-mate-2");
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "stopped-mate", "ok-1").path("success").asBoolean())
            .as("stoppedByPerson 拒绝不得消耗 hop").isTrue();

        // 5b. observer：连续 60 次被拒 → 解除 observer 后仍从第 1 次放行
        String obsId = "obs-mate@" + TEAM_1;
        observerFlags.put(obsId, true);
        for (int i = 1; i <= 60; i++) {
            JsonNode out = sendPlain(SESS_A, TEAM_1, "alpha", "obs-mate", "o-" + i);
            assertThat(out.path("success").asBoolean()).isFalse();
            assertThat(out.path("degradedClass").asText()).isEqualTo("not_reachable");
        }
        observerFlags.put(obsId, false);
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "obs-mate", "ok-obs-1").path("success").asBoolean())
            .as("observer 拒绝不得消耗 hop").isTrue();

        // 5c. 结构化消息（shutdown_request）与 unresolved 目标不消耗 (alpha, beta) 的 hop
        for (int i = 1; i <= 60; i++) {
            ObjectNode req = json.createObjectNode();
            req.put("to", "beta");
            ObjectNode msg = req.putObject("message");
            msg.put("type", "shutdown_request");
            msg.put("reason", "done-" + i);
            tool.execute(new ToolUseBlock(UUID.randomUUID().toString(), "SendMessage", req),
                teammateCtx(SESS_A, TEAM_1, "alpha"));

            tool.execute(plainBlock("ghost-no-one", "hi-" + i),
                teammateCtx(SESS_A, TEAM_1, "alpha"));
        }
        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "plain-" + i).path("success").asBoolean())
                .as("结构化消息与 unresolved 不得消耗普通消息 hop（第 %d 次）", i).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_1, "alpha", "beta", "plain-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");
    }

    @Test
    @DisplayName("6. 后置失败消耗 hop 且不回滚：inbox 写盘失败与 ResumeQuota session_full 均消耗计数")
    void postFailures_consumeHopsWithoutRollback_andPreserveResumeQuota() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta", "retired-mate");

        // 6a. inbox 写盘失败（非空目录占坑）触发 50 次失败
        Path blockedInbox = TeammateMailbox.getInboxPath("beta", TEAM_1);
        Files.createDirectories(blockedInbox);
        Files.writeString(blockedInbox.resolve("blocker"), "occupied");
        for (int i = 1; i <= 50; i++) {
            JsonNode out = sendPlain(SESS_A, TEAM_1, "alpha", "beta", "fail-write-" + i);
            assertThat(out.path("success").asBoolean()).isFalse();
            assertThat(out.path("message").asText()).contains("nothing was queued");
        }
        // 清理目录占坑后第 51 次必触发 hop_loop（证明前 50 次写盘失败消耗了 hop 未回滚）
        Files.delete(blockedInbox.resolve("blocker"));
        Files.delete(blockedInbox);
        JsonNode out51 = sendPlain(SESS_A, TEAM_1, "alpha", "beta", "after-unblock-51");
        assertThat(out51.path("success").asBoolean()).isFalse();
        assertThat(out51.path("degradedClass").asText()).isEqualTo("hop_loop");

        // 6b. ResumeQuota 满（D6 本地配额保留）触发 50 次 session_full → 释放槽后第 51 次必触发 hop_loop
        String retiredId = "retired-mate@" + TEAM_1;
        String retiredTaskId = findTaskId(retiredId);
        spawner.registry().kill(retiredTaskId);
        tasksByKey.remove(retiredId);
        tasksByKey.remove(retiredTaskId);
        agents.retireAgent(SESS_A, "retired-mate", retiredId, "completed", null);
        ResumeQuota quota = new ResumeQuota(1);
        ResumeQuota.Release held = quota.tryAcquire(SESS_A);
        assertThat(held).isNotNull();
        tool.setResumeQuota(quota);
        tool.setTeammateRelauncher(req ->
            com.nexusai.application.agent.subagent.TeammateRelauncher.TeammateRelaunchResult.resumed(
                req.agentName() + "@" + req.teamName(), 0));

        for (int i = 1; i <= 50; i++) {
            JsonNode out = sendPlain(SESS_A, TEAM_1, "alpha", "retired-mate", "quota-full-" + i);
            assertThat(out.path("success").asBoolean()).isFalse();
            assertThat(out.path("degradedClass").asText())
                .as("本地 ResumeQuota 满时必须返回 session_full（第 %d 次）", i).isEqualTo("session_full");
        }
        held.release();
        JsonNode outQuota51 = sendPlain(SESS_A, TEAM_1, "alpha", "retired-mate", "after-quota-51");
        assertThat(outQuota51.path("success").asBoolean()).isFalse();
        assertThat(outQuota51.path("degradedClass").asText())
            .as("ResumeQuota 失败已消耗 50 次 hop 不回滚，释放槽后第 51 次必触发 hop_loop")
            .isEqualTo("hop_loop");
    }

    @Test
    @DisplayName("7. 同裸名跨 team / 跨会话（A/B 严格隔离，B 主会话与第三方零影响 A）")
    void sessionAndTeamIsolation_sameBareNamesNeverCollideOrResetAcrossOwners() throws Exception {
        setupLiveTeam(SESS_A, TEAM_A, "alice", "bob");
        setupLiveTeam(SESS_B, TEAM_B, "alice", "bob");

        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_A, "alice", "bob", "a-" + i).path("success").asBoolean()).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_A, "alice", "bob", "a-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");

        // Session B 相同裸名 alice <-> bob 从第 1 次正常放行
        for (int i = 1; i <= 5; i++) {
            assertThat(sendPlain(SESS_B, TEAM_B, "alice", "bob", "b-" + i).path("success").asBoolean())
                .as("Session B 不得被 Session A 限流").isTrue();
        }
        // Session B 主会话向 bob@teamB 发消息，绝不重置 Session A 的 (alice@teamA, bob@teamA)
        assertThat(sendFromMain(SESS_B, TEAM_B, "bob", "b-main").path("success").asBoolean()).isTrue();

        JsonNode aAfterBMain = sendPlain(SESS_A, TEAM_A, "alice", "bob", "a-52");
        assertThat(aAfterBMain.path("success").asBoolean())
            .as("Session B 主会话绝不得重置 Session A 的 hop_loop").isFalse();
        assertThat(aAfterBMain.path("degradedClass").asText()).isEqualTo("hop_loop");

        // 同规范键跨会话隔离（即使规范键字面相同，ownerSessionId 分桶仍严格互不共享/互不重置）
        TeammateHopGuard guard = tool.teammateHopGuard();
        for (int i = 1; i <= 50; i++) {
            assertThat(guard.recordAndAdmit(SESS_A, "same@shared", "peer@shared")).isTrue();
        }
        assertThat(guard.recordAndAdmit(SESS_A, "same@shared", "peer@shared")).isFalse();
        assertThat(guard.recordAndAdmit(SESS_B, "same@shared", "peer@shared"))
            .as("Session B 相同规范键不得被 Session A 限流").isTrue();
        assertThat(guard.recordAndAdmit(SESS_B, null, "peer@shared")).isTrue();
        assertThat(guard.recordAndAdmit(SESS_A, "same@shared", "peer@shared"))
            .as("Session B 主会话重置相同规范键绝不得影响 Session A").isFalse();
    }

    @Test
    @DisplayName("8. 并发增计数同 owner 线性化：双线程并发共发 60 条恰好放行 50 条、拒 10 条")
    void concurrentIncrements_linearizedPerOwner_exact50Admitted() throws Exception {
        setupLiveTeam(SESS_A, TEAM_1, "alpha", "beta");

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger admitted = new AtomicInteger();
        AtomicInteger hopRejected = new AtomicInteger();
        try {
            Runnable workerA = () -> {
                ready.countDown();
                try { go.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                for (int i = 0; i < 30; i++) {
                    try {
                        JsonNode out = sendPlain(SESS_A, TEAM_1, "alpha", "beta", "ca-" + i);
                        if (out.path("success").asBoolean()) {
                            admitted.incrementAndGet();
                        } else if ("hop_loop".equals(out.path("degradedClass").asText())) {
                            hopRejected.incrementAndGet();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            };
            Runnable workerB = () -> {
                ready.countDown();
                try { go.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                for (int i = 0; i < 30; i++) {
                    try {
                        JsonNode out = sendPlain(SESS_A, TEAM_1, "beta", "alpha", "cb-" + i);
                        if (out.path("success").asBoolean()) {
                            admitted.incrementAndGet();
                        } else if ("hop_loop".equals(out.path("degradedClass").asText())) {
                            hopRejected.incrementAndGet();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            };
            Future<?> f1 = pool.submit(workerA);
            Future<?> f2 = pool.submit(workerB);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(admitted.get()).as("并发 60 次中恰好放行 50 次").isEqualTo(50);
        assertThat(hopRejected.get()).as("并发 60 次中恰好拒 10 次 hop_loop").isEqualTo(10);
    }

    @Test
    @DisplayName("9. clearHopStateForSession 线性化清理（无旧引用脱 map 错误）且零跨会话副作用")
    void clearSession_linearizedWithoutDetachedBucket_andZeroCrossSessionSideEffect() throws Exception {
        setupLiveTeam(SESS_A, TEAM_A, "alice", "bob");
        setupLiveTeam(SESS_B, TEAM_B, "alice", "bob");

        for (int i = 1; i <= 50; i++) {
            assertThat(sendPlain(SESS_A, TEAM_A, "alice", "bob", "a-" + i).path("success").asBoolean()).isTrue();
            assertThat(sendPlain(SESS_B, TEAM_B, "alice", "bob", "b-" + i).path("success").asBoolean()).isTrue();
        }
        assertThat(sendPlain(SESS_A, TEAM_A, "alice", "bob", "a-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");
        assertThat(sendPlain(SESS_B, TEAM_B, "alice", "bob", "b-51").path("degradedClass").asText())
            .isEqualTo("hop_loop");

        // 仅清理 Session A → Session A 从第 1 次重新放行，Session B 仍处于 hop_loop（零跨会话副作用）
        tool.clearHopStateForSession(SESS_A);
        assertThat(tool.teammateHopGuard().hasSessionState(SESS_A)).isFalse();
        assertThat(tool.teammateHopGuard().hasSessionState(SESS_B)).isTrue();
        assertThat(sendPlain(SESS_A, TEAM_A, "alice", "bob", "a-after-clear-1").path("success").asBoolean())
            .isTrue();
        assertThat(tool.teammateHopGuard().pairCount(SESS_A, "alice@" + TEAM_A, "bob@" + TEAM_A))
            .isEqualTo(1);
        assertThat(sendPlain(SESS_B, TEAM_B, "alice", "bob", "b-still-blocked").path("degradedClass").asText())
            .isEqualTo("hop_loop");

        // 并发压测 clearSession + recordAndAdmit + 第三方重置：绝不出现“写入已脱 map 旧桶导致计数丢失/状态漂移”
        TeammateHopGuard guard = new TeammateHopGuard(0); // <1 回落默认 50
        assertThat(guard.maxHops()).isEqualTo(50);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Future<?> inc = pool.submit(() -> {
                try { start.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                for (int i = 0; i < 400; i++) {
                    guard.recordAndAdmit("sess-race", "alpha@t1", "beta@t1");
                }
            });
            Future<?> reset = pool.submit(() -> {
                try { start.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                for (int i = 0; i < 200; i++) {
                    guard.recordAndAdmit("sess-race", "gamma@t1", "beta@t1");
                }
            });
            Future<?> clear = pool.submit(() -> {
                try { start.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                for (int i = 0; i < 200; i++) {
                    guard.clearSession("sess-race");
                }
            });
            start.countDown();
            inc.get(15, TimeUnit.SECONDS);
            reset.get(15, TimeUnit.SECONDS);
            clear.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        // 压测结束后执行一次 clearSession，确认桶彻底清空且随后写入 1 次计数精确为 1（无脱 map 残留）
        guard.clearSession("sess-race");
        assertThat(guard.hasSessionState("sess-race")).isFalse();
        assertThat(guard.recordAndAdmit("sess-race", "alpha@t1", "beta@t1")).isTrue();
        assertThat(guard.pairCount("sess-race", "alpha@t1", "beta@t1")).isEqualTo(1);
        // 同裸名跨 team 规范全限定键隔离：alpha@t1 <-> beta@t1 不受 alpha@t2 <-> beta@t2 影响
        for (int i = 2; i <= 50; i++) {
            assertThat(guard.recordAndAdmit("sess-race", "alpha@t1", "beta@t1")).isTrue();
        }
        assertThat(guard.recordAndAdmit("sess-race", "alpha@t1", "beta@t1")).isFalse();
        assertThat(guard.recordAndAdmit("sess-race", "alpha@t2", "beta@t2")).isTrue();
        assertThat(guard.recordAndAdmit("sess-race", "gamma@t2", "beta@t2")).isTrue();
        assertThat(guard.recordAndAdmit("sess-race", "alpha@t1", "beta@t1"))
            .as("同裸名跨 team 的第三方发送绝不得重置另一 team 的 hop_loop").isFalse();
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private void setupLiveTeam(String sessionId, String teamName, String... memberNames) {
        List<String> all = new ArrayList<>();
        all.add("team-lead");
        all.addAll(List.of(memberNames));
        writeTeamConfig(sessionId, teamName, all.toArray(String[]::new));
        for (String name : memberNames) {
            registerLiveTeammate(sessionId, teamName, name, "t-" + sessionId + "-" + name);
        }
    }

    private void registerLiveTeammate(String sessionId, String teamName, String name, String taskId) {
        String agentId = SpawnInProcess.formatAgentId(name, teamName);
        agents.register(sessionId, name, agentId);
        TeammateIdentity identity = new TeammateIdentity(agentId, name, teamName, null, false, sessionId);
        InProcessTeammateTaskState state = new InProcessTeammateTaskState(
            taskId, identity, "initial", null, false, "default", null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(),
            false, false, 0, 0, null, null, null, new ArrayList<>());
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        loop.setAgentId(agentId);
        loop.setAgentName(name);
        loop.setTeamName(teamName);
        loop.setTaskId(taskId);
        loop.setTaskListId(sessionId);
        loop.setTaskState(state);
        spawner.registry().register(state, loop, null);

        BackgroundTask task = new BackgroundTask(
            taskId, TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            name + ": initial", null, System.currentTimeMillis(), null, null,
            tempDir.resolve(taskId + ".output").toString(), 0L, false, null, true);
        tasksByKey.put(taskId, task);
        tasksByKey.put(agentId, task);
    }

    private String findTaskId(String agentId) {
        return spawner.registry().findByAgentId(agentId)
            .map(l -> l.taskState().taskId())
            .orElseThrow();
    }

    private JsonNode sendPlain(String sessionId, String teamName, String senderName,
                               String recipientName, String text) throws Exception {
        AgentToolResult<?> res = tool.execute(plainBlock(recipientName, text),
            teammateCtx(sessionId, teamName, senderName));
        return json.readTree(String.valueOf(res.data()));
    }

    private JsonNode sendFromMain(String sessionId, String teamName, String recipientName,
                                  String text) throws Exception {
        AgentToolResult<?> res = tool.execute(plainBlock(recipientName, text),
            mainCtx(sessionId, teamName));
        return json.readTree(String.valueOf(res.data()));
    }

    private ToolUseBlock plainBlock(String to, String message) {
        ObjectNode input = json.createObjectNode();
        input.put("to", to);
        input.put("message", message);
        input.put("summary", "hop-test");
        return new ToolUseBlock(UUID.randomUUID().toString(), "SendMessage", input);
    }

    private ToolUseContext teammateCtx(String sessionId, String teamName, String senderName) {
        Map<String, Object> appState = teamAppState(teamName);
        ToolUseContext base = ToolUseContext.of(
            null, sessionId, PermissionMode.DEFAULT,
            List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(),
            false, "", null, null, null, null,
            prev -> appState,
            updater -> {},
            null, null);
        String senderAgentId = SpawnInProcess.formatAgentId(senderName, teamName);
        return base.withTeammateIdentity(
            new TeammateIdentity(senderAgentId, senderName, teamName, "blue", false, sessionId));
    }

    private ToolUseContext mainCtx(String sessionId, String teamName) {
        Map<String, Object> appState = teamAppState(teamName);
        return ToolUseContext.of(
            null, sessionId, PermissionMode.DEFAULT,
            List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(),
            false, "", null, null, null, null,
            prev -> appState,
            updater -> {},
            null, null);
    }

    private Map<String, Object> teamAppState(String teamName) {
        Map<String, Object> appState = new LinkedHashMap<>();
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("teamName", teamName);
        tc.put("leadAgentId", "team-lead@" + teamName);
        Map<String, Object> mates = new LinkedHashMap<>();
        for (String member : new TeamHelpers().listMemberNames(teamName)) {
            if (!"team-lead".equals(member)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", member);
                mates.put(SpawnInProcess.formatAgentId(member, teamName), m);
            }
        }
        tc.put("teammates", mates);
        appState.put("teamContext", tc);
        return appState;
    }

    private void writeTeamConfig(String leadSessionId, String teamName, String... memberNames) {
        TeamHelpers helpers = new TeamHelpers();
        ObjectNode config = json.createObjectNode();
        config.put("name", teamName);
        config.put("createdAt", System.currentTimeMillis());
        config.put("leadAgentId", "team-lead@" + teamName);
        config.put("leadSessionId", leadSessionId);
        ArrayNode members = config.putArray("members");
        for (String name : memberNames) {
            ObjectNode member = members.addObject();
            member.put("agentId", name + "@" + teamName);
            member.put("name", name);
            member.put("joinedAt", System.currentTimeMillis());
            member.put("tmuxPaneId", "in-process");
            member.set("subscriptions", json.createArrayNode());
        }
        helpers.writeConfig(teamName, config.toString());
    }
}
