package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskLock;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.test.support.SessionProjectRootTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [fix-resume-followup] TeamHelpers 原子 owner 占位写入与真实 TaskLock TOCTOU 并发回归。
 */
@DisplayName("[fix-resume-followup] TeamHelpers.appendTeamMemberPlaceholderForOwner 归属校验与 TOCTOU 竞态")
class TeamHelpersOwnershipTest {

    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path tempDir;

    private final List<Runnable> cleanups = new ArrayList<>();
    private TeamHelpers helpers;

    @BeforeEach
    void setUp() {
        TaskSystemConfig.clearForTest();
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        SessionProjectRootTestSupport.declareNoDatabase();
        helpers = new TeamHelpers();
    }

    @AfterEach
    void tearDown() {
        for (Runnable r : cleanups) {
            try {
                r.run();
            } catch (Exception ignored) {
                // best-effort cleanup
            }
        }
        cleanups.clear();
        SessionCwdHolder.reset();
        SessionProjectRootTestSupport.clearNoDatabase();
        TaskSystemConfig.clearForTest();
        System.clearProperty("nexusai.task.config-dir");
    }

    @Test
    @DisplayName("1 · owner 精确匹配：written=true、pending=true 写入；重复成员仅刷新 joinedAt 不重复追加")
    void ownerExactMatch_writesPendingPlaceholder_andRefreshesExistingMember() throws Exception {
        String team = "team-match";
        writeTeamConfig(team, "sess-A", true, true);

        TeamHelpers.TeamMemberRef member = memberRef("alice@" + team, "alice");
        TeamHelpers.PlaceholderReservation r1 =
            helpers.appendTeamMemberPlaceholderForOwner(team, "sess-A", member);
        assertThat(r1.written()).isTrue();
        assertThat(r1.existedBefore()).isFalse();
        assertThat(r1.joinedAt()).isPositive();

        JsonNode root1 = json.readTree(helpers.readConfig(team));
        assertThat(root1.get("members")).hasSize(2);
        JsonNode alice1 = root1.get("members").get(1);
        assertThat(alice1.path("agentId").asText()).isEqualTo("alice@" + team);
        assertThat(alice1.path("pending").asBoolean()).isTrue();
        long firstJoinedAt = alice1.path("joinedAt").asLong();

        Thread.sleep(15);
        TeamHelpers.PlaceholderReservation r2 =
            helpers.appendTeamMemberPlaceholderForOwner(team, "sess-A", member);
        assertThat(r2.written()).isTrue();
        assertThat(r2.existedBefore()).isTrue();
        assertThat(r2.joinedAt()).isGreaterThanOrEqualTo(firstJoinedAt);

        JsonNode root2 = json.readTree(helpers.readConfig(team));
        assertThat(root2.get("members")).as("已有成员不得重复追加").hasSize(2);
        assertThat(root2.get("members").get(1).path("pending").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("2 · 空白/不匹配/无 leadSessionId/team 缺失/无 members 数组均返回 failed 且 config 字节、hiddenPaneIds、注册表、loop、meta 零变更")
    void invalidOrMismatchedOwner_failsWithZeroWriteAndZeroSideEffects() throws Exception {
        String team = "team-invalid";
        writeTeamConfig(team, "sess-A", true, true);
        Path configPath = helpers.configPath(team);
        byte[] bytesBefore = Files.readAllBytes(configPath);
        TeamHelpers.TeamMemberRef member = memberRef("alice@" + team, "alice");

        // 2a) 空白 / null expectedLeadSessionId
        assertThat(helpers.appendTeamMemberPlaceholderForOwner(team, null, member).written()).isFalse();
        assertThat(helpers.appendTeamMemberPlaceholderForOwner(team, "   ", member).written()).isFalse();
        assertThat(Files.readAllBytes(configPath)).isEqualTo(bytesBefore);

        // 2b) 不匹配 expectedLeadSessionId
        assertThat(helpers.appendTeamMemberPlaceholderForOwner(team, "sess-B", member).written()).isFalse();
        assertThat(Files.readAllBytes(configPath)).isEqualTo(bytesBefore);
        JsonNode unchanged = json.readTree(Files.readString(configPath));
        assertThat(unchanged.get("members")).hasSize(1);
        assertThat(unchanged.get("hiddenPaneIds")).hasSize(1);
        assertThat(unchanged.get("hiddenPaneIds").get(0).asText()).isEqualTo("%9");

        // 2c) team 缺失
        assertThat(helpers.appendTeamMemberPlaceholderForOwner("nonexistent-team", "sess-A", member).written())
            .isFalse();
        assertThat(Files.exists(helpers.configPath("nonexistent-team"))).isFalse();

        // 2d) config 无 leadSessionId
        String noOwnerTeam = "team-no-owner";
        writeTeamConfig(noOwnerTeam, null, true, true);
        Path noOwnerPath = helpers.configPath(noOwnerTeam);
        byte[] noOwnerBefore = Files.readAllBytes(noOwnerPath);
        assertThat(helpers.appendTeamMemberPlaceholderForOwner(noOwnerTeam, "sess-A",
            memberRef("alice@" + noOwnerTeam, "alice")).written()).isFalse();
        assertThat(Files.readAllBytes(noOwnerPath)).isEqualTo(noOwnerBefore);

        // 2e) config 无 members 数组
        String noMembersTeam = "team-no-members";
        writeTeamConfig(noMembersTeam, "sess-A", false, true);
        Path noMembersPath = helpers.configPath(noMembersTeam);
        byte[] noMembersBefore = Files.readAllBytes(noMembersPath);
        assertThat(helpers.appendTeamMemberPlaceholderForOwner(noMembersTeam, "sess-A",
            memberRef("alice@" + noMembersTeam, "alice")).written()).isFalse();
        assertThat(Files.readAllBytes(noMembersPath)).isEqualTo(noMembersBefore);

        // 2f) 经 SpawnInProcess 验证失败时 AgentNameRegistry / loop / meta 全部零副作用
        Path sessionRoot = tempDir.resolve("sessions-no-side-effect");
        Files.createDirectories(sessionRoot.resolve("sess-B").resolve("subagents"));
        SessionCwdHolder.set("sess-B", tempDir.toAbsolutePath().normalize().toString());
        SessionCwdHolder.setOriginalCwd("sess-B", tempDir.toAbsolutePath().normalize().toString());

        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> sessionRoot);
        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setTeamHelpers(helpers);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionDirResolver(s -> sessionRoot);

        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", team, "work", null, false, null,
                "general-purpose", tempDir.toString(), null, null, null, false),
            new SpawnInProcess.SpawnContext("sess-B", "tu-fail"));
        assertThat(out.success()).isFalse();
        assertThat(Files.readAllBytes(configPath)).isEqualTo(bytesBefore);
        assertThat(names.resolveActiveEntry("sess-B", "alice")).isNull();
        assertThat(names.entryById("alice@" + team)).isNull();
        assertThat(spawner.registry().findByAgentId("alice@" + team)).isEmpty();
        assertThat(Files.exists(AgentTranscript.getMetadataPath(sessionRoot, "sess-B", "alice@" + team))).isFalse();
    }

    @Test
    @DisplayName("3a · 可控并发/TOCTOU（真实 TaskLock）：前置快照 leadSessionId==A 通过，锁内被改为 B 后原子占位与 SpawnInProcess 均硬拒且 config/注册表/loop/meta 零污染")
    void toctouConcurrentOwnerChange_underRealTaskLock_refusedInLockWithZeroSideEffects() throws Exception {
        String team = "team-toctou-change";
        writeTeamConfig(team, "sess-A", true, true);
        Path configPath = helpers.configPath(team);
        Path sessionRoot = tempDir.resolve("sessions-toctou-a");
        Files.createDirectories(sessionRoot.resolve("sess-A").resolve("subagents"));
        SessionCwdHolder.set("sess-A", tempDir.toAbsolutePath().normalize().toString());
        SessionCwdHolder.setOriginalCwd("sess-A", tempDir.toAbsolutePath().normalize().toString());

        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> sessionRoot);
        SpawnInProcess spawner = new SpawnInProcess(new TaskFrameworkService(new SdkEventQueue()));
        spawner.setTeamHelpers(helpers);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionDirResolver(s -> sessionRoot);
        cleanups.add(() -> spawner.registry().cleanupSession("sess-A"));

        CountDownLatch holderAcquiredLock = new CountDownLatch(1);
        CountDownLatch allowHolderToMutateAndRelease = new CountDownLatch(1);
        AtomicReference<byte[]> holderSnapshotAfterChange = new AtomicReference<>();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        cleanups.add(pool::shutdownNow);

        // 线程 H 持真实 config.json 兄弟文件锁
        Future<?> holderFuture = pool.submit(() -> TaskLock.withFileLockAndReturn(configPath, () -> {
            holderAcquiredLock.countDown();
            try {
                assertThat(allowHolderToMutateAndRelease.await(5, TimeUnit.SECONDS)).isTrue();
                // 在持锁期间把 leadSessionId 由 sess-A 改为 sess-B
                ObjectNode root = (ObjectNode) json.readTree(Files.readString(configPath));
                root.put("leadSessionId", "sess-B");
                helpers.writeConfig(team, root.toString());
                holderSnapshotAfterChange.set(Files.readAllBytes(configPath));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return Boolean.TRUE;
        }));

        assertThat(holderAcquiredLock.await(5, TimeUnit.SECONDS)).isTrue();

        // 主线程验证前置无锁快照此时仍为 sess-A（模拟早拒通过后的 TOCTOU 窗口）
        assertThat(helpers.leadSessionId(team)).isEqualTo("sess-A");

        // 线程 W 调用真实 SpawnInProcess.spawnInProcessTeammate（会通过早拒，随后阻塞在 withConfigLock 等锁）
        Future<SpawnInProcess.InProcessSpawnOutput> spawnFuture = pool.submit(() ->
            spawner.spawnInProcessTeammate(
                new SpawnInProcess.InProcessSpawnConfig("alice", team, "work", null, false, null,
                    "general-purpose", tempDir.toString(), null, null, null, false),
                new SpawnInProcess.SpawnContext("sess-A", "tu-toctou")));

        // 留出时间让线程 W 越过前置无锁快照并阻塞在真实 TaskLock 入口
        Thread.sleep(200);
        allowHolderToMutateAndRelease.countDown();

        holderFuture.get(10, TimeUnit.SECONDS);
        SpawnInProcess.InProcessSpawnOutput spawnOut = spawnFuture.get(10, TimeUnit.SECONDS);

        assertThat(spawnOut.success())
            .as("锁内 owner 已变更为 sess-B，SpawnInProcess 必须硬拒（不得沿用旧 warn 后继续 spawn）")
            .isFalse();
        assertThat(Files.readAllBytes(configPath))
            .as("config.json 字节必须严格等于线程 H 变更后的快照（不得写入 alice 或误回滚破坏）")
            .isEqualTo(holderSnapshotAfterChange.get());
        assertThat(names.resolveActiveEntry("sess-A", "alice")).isNull();
        assertThat(names.entryById("alice@" + team)).isNull();
        assertThat(spawner.registry().findByAgentId("alice@" + team)).isEmpty();
        assertThat(Files.exists(AgentTranscript.getMetadataPath(sessionRoot, "sess-A", "alice@" + team))).isFalse();
    }

    @Test
    @DisplayName("3b · 可控并发/TOCTOU（真实 TaskLock）：前置快照通过后持锁线程删除 team config，等待方获锁后拒绝且不重建空壳 config")
    void toctouConcurrentTeamDelete_underRealTaskLock_refusedWithoutRecreatingConfig() throws Exception {
        String team = "team-toctou-delete";
        writeTeamConfig(team, "sess-A", true, true);
        Path configPath = helpers.configPath(team);

        CountDownLatch holderAcquiredLock = new CountDownLatch(1);
        CountDownLatch allowDeleteAndRelease = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        cleanups.add(pool::shutdownNow);

        Future<?> holderFuture = pool.submit(() -> TaskLock.withFileLockAndReturn(configPath, () -> {
            holderAcquiredLock.countDown();
            try {
                assertThat(allowDeleteAndRelease.await(5, TimeUnit.SECONDS)).isTrue();
                Files.deleteIfExists(configPath);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return Boolean.TRUE;
        }));

        assertThat(holderAcquiredLock.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(helpers.leadSessionId(team)).isEqualTo("sess-A");

        Future<TeamHelpers.PlaceholderReservation> reserveFuture = pool.submit(() ->
            helpers.appendTeamMemberPlaceholderForOwner(team, "sess-A",
                memberRef("alice@" + team, "alice")));

        Thread.sleep(200);
        allowDeleteAndRelease.countDown();

        holderFuture.get(10, TimeUnit.SECONDS);
        TeamHelpers.PlaceholderReservation res = reserveFuture.get(10, TimeUnit.SECONDS);

        assertThat(res.written()).isFalse();
        assertThat(Files.exists(configPath))
            .as("team config 已被删除，获锁后拒绝写入且不得重新创建 config.json")
            .isFalse();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private TeamHelpers.TeamMemberRef memberRef(String agentId, String name) {
        return new TeamHelpers.TeamMemberRef(agentId, name, "general-purpose",
            "model-x", "do work", "blue", false, "in-process", tempDir.toString(), "in-process");
    }

    private void writeTeamConfig(String team, String leadSessionId, boolean withMembers, boolean withHiddenPane) {
        ObjectNode config = json.createObjectNode();
        config.put("name", team);
        config.put("createdAt", System.currentTimeMillis());
        config.put("leadAgentId", "team-lead@" + team);
        if (leadSessionId != null) {
            config.put("leadSessionId", leadSessionId);
        }
        if (withHiddenPane) {
            ArrayNode hidden = config.putArray("hiddenPaneIds");
            hidden.add("%9");
        }
        if (withMembers) {
            ArrayNode members = config.putArray("members");
            ObjectNode lead = members.addObject();
            lead.put("agentId", "team-lead@" + team);
            lead.put("name", "team-lead");
            lead.put("joinedAt", System.currentTimeMillis());
            lead.put("tmuxPaneId", "");
            lead.set("subscriptions", json.createArrayNode());
        }
        helpers.writeConfig(team, config.toString());
    }
}
