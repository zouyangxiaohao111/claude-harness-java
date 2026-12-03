package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.messaging.MessageRecipientResolver;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.subagent.AgentMessage;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.subagent.SpawnInProcessTeammateRelauncher;
import com.nexusai.application.agent.subagent.TeammateRelauncher;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.SendMessageTool;
import com.nexusai.test.support.SessionProjectRootTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Fix-Hop-Name Part B · 新 spawn 自动后缀 (-2/-3)、真 resume 保原名、并发唯一命名与跨 owner 防护：
 * <ul>
 *   <li>新 spawn 连续撞名 → worker / worker-2 / worker-3，12 字段配置完整保留；</li>
 *   <li>与磁盘 team.members 大小写不敏感撞名（即使 agentNameRegistry 空）→ Worker-2；</li>
 *   <li>与活 subagent 撞名 → alice-2，原 subagent 保号；</li>
 *   <li>保留名 / agent-id 形 / session-id UUID 形 / 控制字符 → 硬拒不绕过；</li>
 *   <li>真 resume（含历史缺失降级 resume）经公开 SendMessageTool → Relauncher → SpawnInProcess 必须保持原名与原 agentId，绝不造 -2 副本；</li>
 *   <li>并行多新 spawn 请求同名 → 全部唯一、config.json 与 registry 零覆写；</li>
 *   <li>A/B 双会话隔离 + 合法 owner 与跨 owner 零副作用。</li>
 * </ul>
 */
@DisplayName("SpawnInProcess · 新 spawn 撞名 -2/-3 / 真 resume 保原名 / 并发唯一 / Owner 隔离")
class SpawnInProcessNameConflictTest {

    private static final String SESS_A = "sess-name-a";
    private static final String SESS_B = "sess-name-b";
    private static final String TEAM_A = "team-name-a";
    private static final String TEAM_B = "team-name-b";

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    private TaskFrameworkService framework;
    private AgentNameRegistry names;
    private TeamHelpers teamHelpers;
    private SpawnInProcess spawner;
    private SpawnInProcessTeammateRelauncher relauncher;
    private final List<String> spawnedTaskIds = new CopyOnWriteArrayList<>();
    /** 本 fixture 创建/被逐出的 loop 引用（含 registry 已删除者），用于 teardown 精确收口。 */
    private final List<AutonomousAgentLoop> fixtureLoops = new CopyOnWriteArrayList<>();
    private String originalConfigDir;

    @BeforeEach
    void setUp() throws Exception {
        TaskSystemConfig.clearForTest();
        originalConfigDir = System.getProperty("nexusai.task.config-dir");
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        SessionProjectRootTestSupport.declareNoDatabase();
        for (String sess : List.of(SESS_A, SESS_B)) {
            Files.createDirectories(tempDir.resolve(sess).resolve("subagents"));
            SessionCwdHolder.set(sess, tempDir.toAbsolutePath().normalize().toString());
            SessionCwdHolder.setOriginalCwd(sess, tempDir.toAbsolutePath().normalize().toString());
        }

        framework = new TaskFrameworkService(new SdkEventQueue());
        names = new AgentNameRegistry();
        names.setSessionDirResolver(id -> tempDir);
        teamHelpers = new TeamHelpers();
        spawner = new SpawnInProcess(framework);
        spawner.setAgentNameRegistry(names);
        spawner.setTeamHelpers(teamHelpers);
        spawner.setSessionDirResolver(id -> tempDir);

        relauncher = new SpawnInProcessTeammateRelauncher();
        relauncher.setSpawnInProcess(spawner);

        writeTeamConfig(SESS_A, TEAM_A, "team-lead");
        writeTeamConfig(SESS_B, TEAM_B, "team-lead");
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        // 先按对象归属收口本 fixture 的 loop（含 complete 后已被 registry 逐出的实例），
        // 再等它们对应的精确名线程真实退出，最后才恢复全局 sysprop —— 否则残留线程会用
        // 下一用例的 config-dir 继续写盘。
        Set<String> threadNames = new HashSet<>();
        for (AutonomousAgentLoop loop : collectFixtureLoops()) {
            String agentId = agentIdOf(loop);
            if (agentId != null) {
                threadNames.add("teammate-" + agentId);
            }
            loop.terminateForSessionCleanup();
        }
        spawner.registry().cleanupSession(SESS_A);
        spawner.registry().cleanupSession(SESS_B);
        awaitThreadsGone(threadNames, 10_000L);
        for (String sess : List.of(SESS_A, SESS_B)) {
            SessionCwdHolder.clear(sess);
            SessionCwdHolder.clearOriginalCwd(sess);
        }
        SessionProjectRootTestSupport.clearNoDatabase();
        restoreProperty("nexusai.task.config-dir", originalConfigDir);
        TaskSystemConfig.clearForTest();
    }

    private List<AutonomousAgentLoop> collectFixtureLoops() {
        List<AutonomousAgentLoop> loops = new ArrayList<>(fixtureLoops);
        for (AutonomousAgentLoop loop : spawner.registry().listLoops()) {
            if (!loops.contains(loop)) {
                loops.add(loop);
            }
        }
        return loops;
    }

    @Test
    @DisplayName("1. 新 spawn 连续撞名 worker / worker-2 / worker-3 + 磁盘大小写撞名 Worker-2 + 活 subagent 撞名 + 12 字段保全")
    void newSpawn_autoSuffixes2And3_diskCaseInsensitive_subagentConflict_andConfigPreserved() throws Exception {
        SpawnInProcess.InProcessSpawnOutput s1 = spawnFull(SESS_A, TEAM_A, "worker", "claude-opus-4-6",
            "blue", true, "high", "acceptEdits", true);
        SpawnInProcess.InProcessSpawnOutput s2 = spawnFull(SESS_A, TEAM_A, "worker", "claude-sonnet-4-6",
            "green", false, "medium", "acceptEdits", true);
        SpawnInProcess.InProcessSpawnOutput s3 = spawnFull(SESS_A, TEAM_A, "worker", "claude-haiku-4-5",
            "purple", false, "low", "default", false);

        assertThat(s1.success()).isTrue();
        assertThat(s2.success()).isTrue();
        assertThat(s3.success()).isTrue();
        assertThat(s1.agentId()).isEqualTo("worker@" + TEAM_A);
        assertThat(s2.agentId()).isEqualTo("worker-2@" + TEAM_A);
        assertThat(s3.agentId()).isEqualTo("worker-3@" + TEAM_A);

        // 三个 worker 的首轮由各自 producer 线程完成；配置读取/成员名断言前先等本轮 idle 入箱
        // 且 isActive 显式为 false，避免读到 producer 首轮写盘中途的半截 JSON。
        captureLoop(s1);
        captureLoop(s2);
        captureLoop(s3);
        awaitRoundIdleInactive("worker", TEAM_A, "worker@" + TEAM_A, 1);
        awaitRoundIdleInactive("worker-2", TEAM_A, "worker-2@" + TEAM_A, 1);
        awaitRoundIdleInactive("worker-3", TEAM_A, "worker-3@" + TEAM_A, 1);

        assertThat(names.resolveActiveEntry(SESS_A, "worker").agentId()).isEqualTo("worker@" + TEAM_A);
        assertThat(names.resolveActiveEntry(SESS_A, "worker-2").agentId()).isEqualTo("worker-2@" + TEAM_A);
        assertThat(names.resolveActiveEntry(SESS_A, "worker-3").agentId()).isEqualTo("worker-3@" + TEAM_A);
        assertThat(teamHelpers.listMemberNames(TEAM_A))
            .contains("worker", "worker-2", "worker-3");

        // 校验改名后 copyWithName 完整保留 12 字段（model/color/effort/permissionMode/modePickedByPerson）
        AgentTranscript.MetaExtras meta2 = AgentTranscript.readMetaExtras(tempDir, SESS_A, "worker-2@" + TEAM_A);
        assertThat(meta2.name()).isEqualTo("worker-2");
        assertThat(meta2.model()).isEqualTo("claude-sonnet-4-6");
        assertThat(meta2.color()).isEqualTo("green");
        assertThat(meta2.effort()).isEqualTo("medium");
        assertThat(meta2.permissionMode()).isEqualTo("acceptEdits");
        assertThat(meta2.modePickedByPerson()).isTrue();

        // 磁盘 team.members 存在 "diskonly" 但 agentNameRegistry 为空 → 新 spawn "DiskOnly"（大小写不敏感）得 "DiskOnly-2"
        assertThat(teamHelpers.appendTeamMember(TEAM_A, new TeamHelpers.TeamMemberRef(
            "diskonly@" + TEAM_A, "diskonly", "general-purpose", null, "seed", null, false,
            "in-process", tempDir.toString(), "in-process"))).isTrue();
        SpawnInProcess.InProcessSpawnOutput diskHit = spawnBasic(SESS_A, TEAM_A, "DiskOnly");
        captureLoop(diskHit);
        assertThat(diskHit.success()).isTrue();
        assertThat(diskHit.agentId()).isEqualTo("DiskOnly-2@" + TEAM_A);

        // 同会话活 subagent 占 "alice" → 新 teammate 自动分配 "alice-2"，原 subagent 保号
        String subId = "a0123456789abcdef";
        assertThat(names.register(SESS_A, "alice", subId).registered()).isTrue();
        SpawnInProcess.InProcessSpawnOutput subHit = spawnBasic(SESS_A, TEAM_A, "alice");
        captureLoop(subHit);
        assertThat(subHit.success()).isTrue();
        assertThat(subHit.agentId()).isEqualTo("alice-2@" + TEAM_A);
        assertThat(names.resolveActiveEntry(SESS_A, "alice").agentId()).isEqualTo(subId);
    }

    @Test
    @DisplayName("2. 保留名 / agent-id 形 / session-id UUID 形 / 控制字符全部硬拒且不生成 -2")
    void reservedAndInvalidNames_hardRejected_neverBypassedWithSuffix() {
        List<String> forbidden = List.of(
            "main", "MAIN", "team-lead", "User", "system",
            "a0123456789abcdef",
            "11111111-1111-1111-1111-111111111111",
            "alice\u0000bob", "alice\nbob", "alice\tbob"
        );
        for (String bad : forbidden) {
            SpawnInProcess.InProcessSpawnOutput out = spawnBasic(SESS_A, TEAM_A, bad);
            assertThat(out.success()).as("非法/保留名 '%s' 必须硬拒", bad).isFalse();
            assertThat(out.taskId()).as("拒绝不得产生 taskId (%s)", bad).isNull();
        }
        assertThat(spawner.registry().size()).isZero();
        assertThat(teamHelpers.listMemberNames(TEAM_A)).containsExactly("team-lead");
    }

    @Test
    @DisplayName("3. 真 resume（含历史缺失降级）保原名与原 agentId，绝不造 -2；他占仍拒 resume_failed")
    void realResume_preservesOriginalName_evenWithoutTranscript_andRejectsOccupiedByOther() throws Exception {
        // 1) 初启 alice@team-name-a 并写完整 12 字段与 transcript
        SpawnInProcess.InProcessSpawnOutput first = spawnFull(SESS_A, TEAM_A, "alice",
            "claude-opus-4-6", "cyan", false, "high", "acceptEdits", true);
        AutonomousAgentLoop loop1 = captureLoop(first);
        assertThat(first.success()).isTrue();
        assertThat(first.agentId()).isEqualTo("alice@" + TEAM_A);
        assertThat(loop1).as("spawn 成功后必须能捕获本 fixture loop").isNotNull();
        // 首轮 producer 完成态：idle 已入 team-lead 箱且 config 显式 isActive=false（缺字段/解析失败都不放行）。
        awaitRoundIdleInactive("alice", TEAM_A, "alice@" + TEAM_A, 1);
        int idleSeen = idleCountFrom("alice", TEAM_A);
        assertThat(teamHelpers.listMemberNames(TEAM_A)).contains("alice");

        // 写 2 条 transcript，然后正常完成退役（config.json members[] 仍保留 alice！）
        AgentTranscript.recordSidechainTranscript(tempDir, SESS_A, "alice@" + TEAM_A, List.of(
            new LinkedHashMap<>(Map.of("role", "user", "content", "task 1")),
            new LinkedHashMap<>(Map.of("role", "assistant", "content", "done 1"))));
        spawner.registry().setEvictAfterMs(0);
        spawner.registry().complete(first.taskId());
        awaitUntil(() -> names.resolveActiveEntry(SESS_A, "alice") == null, 3_000);
        // registry 已删不等于线程已退：先确认逐出完成，再对本实例 terminate 并等精确线程退出，
        // 之后才允许 resume 下一代（否则 old runner 仍可能晚写 config，与新 pick 并发）。
        awaitUntil(() -> spawner.registry().get(first.taskId()).isEmpty(), 3_000);
        loop1.terminateForSessionCleanup();
        awaitThreadsGone(Set.of("teammate-" + first.agentId()), 10_000L);
        assertThat(teamHelpers.listMemberNames(TEAM_A))
            .as("退役后 config.json members[] 仍含原成员 alice").contains("alice");

        SendMessageTool sendTool = buildSendMessageTool();

        // 2) 经真实 SendMessageTool → SpawnInProcessTeammateRelauncher → SpawnInProcess 重拉（带历史）
        JsonNode resumed1 = sendFromMain(sendTool, SESS_A, TEAM_A, "alice", "resume with transcript");
        assertThat(resumed1.path("success").asBoolean())
            .as("带历史 resume 必须成功，实际=%s", resumed1).isTrue();
        assertThat(resumed1.path("agentId").asText())
            .as("真 resume 必须保持原 agentId，绝不生成 alice-2").isEqualTo("alice@" + TEAM_A);
        AutonomousAgentLoop loop2 = captureActiveLoop("alice@" + TEAM_A);
        assertThat(loop2).as("resume1 成功后必须能捕获新 loop").isNotNull();
        awaitRoundIdleInactive("alice", TEAM_A, "alice@" + TEAM_A, idleSeen + 1);
        idleSeen = idleCountFrom("alice", TEAM_A);
        assertThat(teamHelpers.listMemberNames(TEAM_A))
            .as("resume 后不得产生 alice-2 副本")
            .doesNotContain("alice-2");
        assertThat(names.resolveActiveEntry(SESS_A, "alice").agentId()).isEqualTo("alice@" + TEAM_A);
        assertThat(names.resolveActiveEntry(SESS_A, "alice-2")).isNull();

        // 验证 12 字段配置（model/color/effort/permissionMode/modePickedByPerson）在 resume 后完好无损
        AgentTranscript.MetaExtras metaAfter1 = AgentTranscript.readMetaExtras(tempDir, SESS_A, "alice@" + TEAM_A);
        assertThat(metaAfter1.model()).isEqualTo("claude-opus-4-6");
        assertThat(metaAfter1.color()).isEqualTo("cyan");
        assertThat(metaAfter1.effort()).isEqualTo("high");
        assertThat(metaAfter1.permissionMode()).isEqualTo("acceptEdits");
        assertThat(metaAfter1.modePickedByPerson()).isTrue();

        // 3) 再次正常完成退役并删除 transcript 文件（历史缺失降级 resume）→ 仍必须保持原名 alice@team-name-a，绝不走 -2！
        String task2 = loop2.taskState().taskId();
        spawnedTaskIds.add(task2);
        spawner.registry().complete(task2);
        awaitUntil(() -> names.resolveActiveEntry(SESS_A, "alice") == null, 3_000);
        awaitUntil(() -> spawner.registry().get(task2).isEmpty(), 3_000);
        loop2.terminateForSessionCleanup();
        awaitThreadsGone(Set.of("teammate-alice@" + TEAM_A), 10_000L);
        assertThat(teamHelpers.listMemberNames(TEAM_A)).contains("alice");
        Path transcriptFile = tempDir.resolve(SESS_A).resolve("subagents")
            .resolve("agent-alice@" + TEAM_A + ".jsonl");
        Files.deleteIfExists(transcriptFile);

        JsonNode resumed2 = sendFromMain(sendTool, SESS_A, TEAM_A, "alice", "resume without transcript");
        assertThat(resumed2.path("success").asBoolean())
            .as("历史缺失降级 resume 必须成功，实际=%s", resumed2).isTrue();
        assertThat(resumed2.path("agentId").asText())
            .as("历史缺失降级 resume 也绝不得自动改名成 alice-2").isEqualTo("alice@" + TEAM_A);
        assertThat(teamHelpers.listMemberNames(TEAM_A)).doesNotContain("alice-2");
        AutonomousAgentLoop loop3 = captureActiveLoop("alice@" + TEAM_A);
        assertThat(loop3).as("resume2 成功后必须能捕获新 loop").isNotNull();
        awaitRoundIdleInactive("alice", TEAM_A, "alice@" + TEAM_A, idleSeen + 1);
        idleSeen = idleCountFrom("alice", TEAM_A);
        String task3 = loop3.taskState().taskId();
        spawnedTaskIds.add(task3);

        // 4) 若名字已被另一个活跃实例占用（如异 id 子代理）→ resume 拒且返回 resume_failed，绝不造副本
        spawner.registry().complete(task3);
        awaitUntil(() -> names.resolveActiveEntry(SESS_A, "alice") == null, 3_000);
        awaitUntil(() -> spawner.registry().get(task3).isEmpty(), 3_000);
        loop3.terminateForSessionCleanup();
        awaitThreadsGone(Set.of("teammate-alice@" + TEAM_A), 10_000L);
        assertThat(names.register(SESS_A, "alice", "a9999999999999999").registered()).isTrue();
        TeammateRelauncher.TeammateRelaunchResult occupiedRes = relauncher.relaunch(
            new TeammateRelauncher.RelaunchRequest("alice", TEAM_A, SESS_A, "general-purpose",
                "hi", List.of(), "cyan", false, "claude-opus-4-6", "high", "acceptEdits", true));
        assertThat(occupiedRes.success()).as("名字被他人占用时 resume 必须拒绝").isFalse();
        assertThat(occupiedRes.errorClass()).isEqualTo("resume_failed");
        assertThat(names.resolveActiveEntry(SESS_A, "alice-2")).isNull();
    }

    @Test
    @DisplayName("4. 并发撞名原子唯一：8 线程同时新 spawn 同名 worker → 8 个全部唯一、零覆盖")
    void concurrentNewSpawns_sameName_allReceiveUniqueNamesAtomically() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<SpawnInProcess.InProcessSpawnOutput>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return spawnBasic(SESS_A, TEAM_A, "worker");
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            Set<String> agentIds = new HashSet<>();
            List<SpawnInProcess.InProcessSpawnOutput> workerOuts = new ArrayList<>();
            for (Future<SpawnInProcess.InProcessSpawnOutput> f : futures) {
                SpawnInProcess.InProcessSpawnOutput out = f.get(30, TimeUnit.SECONDS);
                assertThat(out.success()).as("并发 spawn 均应成功: %s", out.error()).isTrue();
                agentIds.add(out.agentId());
                workerOuts.add(out);
            }
            assertThat(agentIds).as("8 个并发新 spawn 必须拿到 8 个互不相同的 agentId")
                .hasSize(threads)
                .contains("worker@" + TEAM_A, "worker-2@" + TEAM_A, "worker-8@" + TEAM_A);
            assertThat(spawner.registry().size()).isEqualTo(threads);
            // 8 个 worker 各自 producer 完成态（本轮 idle 已入箱 + 显式 isActive=false）稳定后再读 config。
            for (SpawnInProcess.InProcessSpawnOutput out : workerOuts) {
                captureLoop(out);
            }
            awaitAllRoundIdleInactive(TEAM_A, agentIds, 1, 15_000L);
            List<String> diskMembers = teamHelpers.listMemberNames(TEAM_A);
            assertThat(diskMembers).hasSize(threads + 1); // team-lead + 8 unique workers
        } finally {
            pool.shutdownNow();
        }

        // 无 agentNameRegistry（仅真实 TeamHelpers）下并发同名新 spawn 亦须全部唯一
        SpawnInProcess diskOnlySpawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        diskOnlySpawner.setTeamHelpers(teamHelpers);
        diskOnlySpawner.setSessionDirResolver(id -> tempDir);
        ExecutorService pool2 = Executors.newFixedThreadPool(4);
        CountDownLatch ready2 = new CountDownLatch(4);
        CountDownLatch go2 = new CountDownLatch(1);
        List<Future<SpawnInProcess.InProcessSpawnOutput>> futures2 = new ArrayList<>();
        List<AutonomousAgentLoop> diskLoops = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                futures2.add(pool2.submit(() -> {
                    ready2.countDown();
                    go2.await(5, TimeUnit.SECONDS);
                    return diskOnlySpawner.spawnInProcessTeammate(
                        new SpawnInProcess.InProcessSpawnConfig("solo", TEAM_B, "work", null, false, null,
                            "general-purpose", tempDir.toString()),
                        new SpawnInProcess.SpawnContext(SESS_B, "tu-solo"));
                }));
            }
            assertThat(ready2.await(5, TimeUnit.SECONDS)).isTrue();
            go2.countDown();
            Set<String> soloIds = new HashSet<>();
            List<SpawnInProcess.InProcessSpawnOutput> diskOuts = new ArrayList<>();
            List<String> soloAgentIds = new ArrayList<>();
            for (Future<SpawnInProcess.InProcessSpawnOutput> f : futures2) {
                SpawnInProcess.InProcessSpawnOutput o = f.get(30, TimeUnit.SECONDS);
                assertThat(o.success()).isTrue();
                soloIds.add(o.agentId());
                soloAgentIds.add(o.agentId());
                diskOuts.add(o);
                captureLoop(diskOnlySpawner, o, diskLoops);
            }
            awaitAllRoundIdleInactive(TEAM_B, soloAgentIds, 1, 15_000L);
            for (SpawnInProcess.InProcessSpawnOutput o : diskOuts) {
                diskOnlySpawner.registry().kill(o.taskId());
            }
            assertThat(soloIds).hasSize(4)
                .containsExactlyInAnyOrder("solo@" + TEAM_B, "solo-2@" + TEAM_B, "solo-3@" + TEAM_B, "solo-4@" + TEAM_B);
        } finally {
            pool2.shutdownNow();
            diskOnlySpawner.registry().cleanupSession(SESS_B);
            Set<String> threadNames = new HashSet<>();
            for (AutonomousAgentLoop loop : diskLoops) {
                String agentId = agentIdOf(loop);
                if (agentId != null) {
                    threadNames.add("teammate-" + agentId);
                }
                loop.terminateForSessionCleanup();
            }
            awaitThreadsGone(threadNames, 10_000L);
        }
    }

    @Test
    @DisplayName("5. A/B 双会话隔离 + 跨 owner 调 relauncher 与新 spawn 均早拒且零副作用")
    void dualSessionIsolation_andCrossOwnerZeroSideEffects() throws Exception {
        // 合法双会话各自首次 spawn 同裸名 alice → 互不触发 -2
        SpawnInProcess.InProcessSpawnOutput outA = spawnBasic(SESS_A, TEAM_A, "alice");
        SpawnInProcess.InProcessSpawnOutput outB = spawnBasic(SESS_B, TEAM_B, "alice");
        assertThat(outA.success()).isTrue();
        assertThat(outB.success()).isTrue();
        assertThat(outA.agentId()).isEqualTo("alice@" + TEAM_A);
        assertThat(outB.agentId()).isEqualTo("alice@" + TEAM_B);

        // 先等 alice 首轮真正跑完再拍快照：生产顺序为「写 idle_notification → setMemberActive(false)」，
        // 实测首轮结束后 isActive 的稳定值是 false（不是 true）；若快照早于首轮写盘，跨 owner 段之后
        // 再比较 config 会多出 isActive 字段而偶发红（原红因，仅测试夹具时序问题，生产无越权）。
        awaitFirstRoundSettled("alice", TEAM_A);
        // 记录 teamA 磁盘快照，验证跨 owner 企图进入 teamA 零副作用
        String configABefore = teamHelpers.readConfig(TEAM_A);
        int regSizeBefore = spawner.registry().size();

        // B 通过公开 relauncher 企图 resume/进入 A 的 teamA → 必须拒绝且零写入
        TeammateRelauncher.TeammateRelaunchResult crossResume = relauncher.relaunch(
            new TeammateRelauncher.RelaunchRequest("alice", TEAM_A, SESS_B, "general-purpose",
                "intrude", List.of(), "red", false, "m1", "high", "default", false));
        assertThat(crossResume.success()).as("跨 owner relaunch 必须被 owner 门硬拒").isFalse();

        // B 通过公开 spawnInProcessTeammate / resumeInProcessTeammate 企图进入 A 的 teamA → 必须拒绝且零写入
        SpawnInProcess.InProcessSpawnOutput crossSpawn = spawnBasic(SESS_B, TEAM_A, "intruder");
        assertThat(crossSpawn.success()).as("跨 owner spawn 必须被 owner 门硬拒").isFalse();
        SpawnInProcess.InProcessSpawnOutput crossDirectResume = spawner.resumeInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", TEAM_A, "intrude-direct", "red", false, "m1",
                "general-purpose", tempDir.toString(), List.of(), "high", "default", false),
            new SpawnInProcess.SpawnContext(SESS_B, "tu-cross-resume"));
        assertThat(crossDirectResume.success()).as("跨 owner resumeInProcessTeammate 必须走同一 owner 防护硬拒").isFalse();

        assertThat(teamHelpers.readConfig(TEAM_A)).as("teamA config.json 零修改").isEqualTo(configABefore);
        assertThat(spawner.registry().size()).as("registry 零新增 loop").isEqualTo(regSizeBefore);
        assertThat(names.resolveActiveEntry(SESS_B, "intruder")).isNull();
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private SpawnInProcess.InProcessSpawnOutput spawnBasic(String sessionId, String teamName, String name) {
        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig(name, teamName, "do work", null, false, null,
                "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext(sessionId, "tu-" + UUID.randomUUID()));
        if (out.success() && out.taskId() != null) {
            spawnedTaskIds.add(out.taskId());
        }
        return out;
    }

    private SpawnInProcess.InProcessSpawnOutput spawnFull(String sessionId, String teamName, String name,
            String model, String color, boolean planMode, String effort,
            String permMode, boolean modePicked) {
        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig(name, teamName, "do work", color, planMode, model,
                "general-purpose", tempDir.toString(), null, effort, permMode, modePicked),
            new SpawnInProcess.SpawnContext(sessionId, "tu-" + UUID.randomUUID()));
        if (out.success() && out.taskId() != null) {
            spawnedTaskIds.add(out.taskId());
        }
        return out;
    }

    private SendMessageTool buildSendMessageTool() {
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.findTask(anyString())).thenAnswer(inv ->
            framework.getTask(inv.getArgument(0, String.class)));
        when(runner.getTask(anyString())).thenAnswer(inv ->
            framework.getTask(inv.getArgument(0, String.class)));

        MessageRecipientResolver resolver = new MessageRecipientResolver();
        resolver.setAgentNameRegistry(names);

        SendMessageTool tool = new SendMessageTool(teamHelpers);
        tool.setRecipientResolver(resolver);
        tool.setAgentNameRegistry(names);
        tool.setSpawnInProcess(spawner);
        tool.setBackgroundTaskRunner(runner);
        tool.setTeammateRelauncher(relauncher);
        tool.setSessionDirResolver(id -> tempDir);
        return tool;
    }

    private JsonNode sendFromMain(SendMessageTool tool, String sessionId, String teamName,
                                  String to, String message) throws Exception {
        ObjectNode input = json.createObjectNode();
        input.put("to", to);
        input.put("message", message);
        input.put("summary", "resume-test");
        Map<String, Object> appState = new LinkedHashMap<>();
        Map<String, Object> tc = new LinkedHashMap<>();
        tc.put("teamName", teamName);
        tc.put("leadAgentId", "team-lead@" + teamName);
        appState.put("teamContext", tc);
        ToolUseContext ctx = ToolUseContext.of(
            null, sessionId, PermissionMode.DEFAULT,
            List.of(), "", AbortController.NOOP,
            List.of(), null, PermissionMode.DEFAULT, Map.of(),
            false, "", null, null, null, null,
            prev -> appState, updater -> {}, null, null);
        AgentToolResult<?> res = tool.execute(
            new ToolUseBlock(UUID.randomUUID().toString(), "SendMessage", input), ctx);
        return json.readTree(String.valueOf(res.data()));
    }

    private void writeTeamConfig(String leadSessionId, String teamName, String... memberNames) {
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
        teamHelpers.writeConfig(teamName, config.toString());
    }

    private static void awaitUntil(java.util.function.BooleanSupplier cond, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(cond.getAsBoolean()).isTrue();
    }

    /**
     * 有界等待 alice 首轮真正结束并写盘稳定：team-lead 收件箱已有其 idle_notification，
     * 且 config.json 中该成员 isActive 已写成生产实际轮末值 false。两者都由 producer 自身顺序保证
     * （写 idle 后再 setMemberActive(false)），故条件同时成立即首轮写盘已完成、可安全拍快照。
     */
    private void awaitFirstRoundSettled(String agentName, String teamName) throws InterruptedException {
        String agentId = agentName + "@" + teamName;
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (hasIdleNotificationFrom(agentName, teamName) && isMemberActive(teamName, agentId, false)) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(hasIdleNotificationFrom(agentName, teamName))
            .as("首轮 idle_notification 未在 10s 内进入 team-lead 收件箱; config=%s",
                teamHelpers.readConfig(teamName))
            .isTrue();
        assertThat(isMemberActive(teamName, agentId, false))
            .as("首轮轮末 isActive=false 未在 10s 内写稳定; config=%s", teamHelpers.readConfig(teamName))
            .isTrue();
    }

    private AutonomousAgentLoop captureLoop(SpawnInProcess.InProcessSpawnOutput out) {
        if (out == null || out.taskId() == null) {
            return null;
        }
        return spawner.registry().get(out.taskId()).map(loop -> {
            fixtureLoops.add(loop);
            return loop;
        }).orElse(null);
    }

    private static void captureLoop(SpawnInProcess owner, SpawnInProcess.InProcessSpawnOutput out,
            List<AutonomousAgentLoop> sink) {
        if (out == null || out.taskId() == null) {
            return;
        }
        owner.registry().get(out.taskId()).ifPresent(sink::add);
    }

    private AutonomousAgentLoop captureActiveLoop(String agentId) {
        return spawner.registry().findByAgentId(agentId).map(loop -> {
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

    private int idleCountFrom(String agentName, String teamName) {
        return countIdle(TeammateMailbox.readMailbox("team-lead", teamName), agentName);
    }

    private int countIdle(List<TeammateMailbox.TeammateMessage> inbox, String agentName) {
        int count = 0;
        for (TeammateMailbox.TeammateMessage m : inbox) {
            if (!agentName.equals(m.from()) || m.text() == null) {
                continue;
            }
            try {
                JsonNode node = json.readTree(m.text());
                if (node != null && "idle_notification".equals(node.path("type").asText())) {
                    count++;
                }
            } catch (Exception ignore) {
                // 非 JSON / 半写帧不算命中
            }
        }
        return count;
    }

    private Boolean explicitIsActive(String teamName, String agentId) {
        return isActiveExplicitIn(teamHelpers.readConfig(teamName), agentId);
    }

    private Boolean isActiveExplicitIn(String config, String agentId) {
        if (config == null || config.isBlank()) {
            return null;
        }
        try {
            JsonNode root = json.readTree(config);
            for (JsonNode member : root.path("members")) {
                if (agentId.equals(member.path("agentId").asText())) {
                    JsonNode active = member.path("isActive");
                    if (active.isMissingNode() || active.isNull() || !active.isBoolean()) {
                        return null;
                    }
                    return active.asBoolean();
                }
            }
        } catch (Exception ignore) {
            return null;
        }
        return null; // 成员不存在 ⇒ 未就绪，绝不当作 false
    }

    private void awaitRoundIdleInactive(String agentName, String teamName, String agentId, int minIdle)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        int idle = -1;
        Boolean active = null;
        while (System.currentTimeMillis() < deadline) {
            idle = idleCountFrom(agentName, teamName);
            if (idle >= minIdle) {
                active = explicitIsActive(teamName, agentId);
                if (Boolean.FALSE.equals(active)) {
                    return;
                }
            }
            Thread.sleep(20);
        }
        int inboxSize = TeammateMailbox.readMailbox("team-lead", teamName).size();
        assertThat(Boolean.FALSE.equals(active) && idle >= minIdle)
            .as("第 %d 轮 idle+显式 isActive=false 未在 10s 内就绪: agent=%s idle=%d inbox=%d isActive=%s config=%s",
                minIdle, agentId, idle, inboxSize, active, teamHelpers.readConfig(teamName))
            .isTrue();
    }

    private void awaitAllRoundIdleInactive(String teamName, Collection<String> agentIds, int minIdle,
            long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Set<String> pending = new HashSet<>();
        while (System.currentTimeMillis() < deadline) {
            List<TeammateMailbox.TeammateMessage> inbox = TeammateMailbox.readMailbox("team-lead", teamName);
            String config = teamHelpers.readConfig(teamName);
            pending.clear();
            for (String agentId : agentIds) {
                int at = agentId.indexOf('@');
                String agentName = at > 0 ? agentId.substring(0, at) : agentId;
                int idle = countIdle(inbox, agentName);
                Boolean active = isActiveExplicitIn(config, agentId);
                if (idle < minIdle || !Boolean.FALSE.equals(active)) {
                    pending.add(agentId + " idle=" + idle + " active=" + active);
                }
            }
            if (pending.isEmpty()) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(pending).as("成员未在 %dms 内达到本轮 idle+显式 isActive=false: %s config=%s",
            timeoutMs, pending, teamHelpers.readConfig(teamName)).isEmpty();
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

    private static boolean hasIdleNotificationFrom(String from, String teamName) {
        for (TeammateMailbox.TeammateMessage m : TeammateMailbox.readUnreadMessages("team-lead", teamName)) {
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

    private boolean isMemberActive(String teamName, String agentId, boolean expected) {
        String config = teamHelpers.readConfig(teamName);
        if (config == null) {
            return false;
        }
        try {
            JsonNode root = json.readTree(config);
            for (JsonNode member : root.path("members")) {
                if (agentId.equals(member.path("agentId").asText())) {
                    JsonNode active = member.path("isActive");
                    if (active.isMissingNode() || active.isNull()) {
                        return false;
                    }
                    return active.asBoolean() == expected;
                }
            }
        } catch (Exception ignore) {
            // 半写帧：按未就绪处理，下一轮继续等
        }
        return false;
    }
}
