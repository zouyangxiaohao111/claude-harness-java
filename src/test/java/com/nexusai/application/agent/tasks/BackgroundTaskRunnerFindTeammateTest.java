package com.nexusai.application.agent.tasks;

import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.team.InProcessTeammateTaskRegistry;
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeammateIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.concurrent.ConcurrentMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CRON-D4 / Fix-Cron · findTeammateByAgentId 对齐 CC findTeammateTaskByAgentId。
 *
 * <p><b>Fix-Cron 回归重点</b>：
 * <ul>
 *   <li>权威真源是 {@link TaskFrameworkService#listAll()}（生产 registry.register 落点），
 *       ⛔ 不是 runner 私有 tasks；私有 map 仅作 legacy 兜底。</li>
 *   <li>registry.register 写入真实 {@code BackgroundTask.agentId = name@team}，
 *       RUNNING 与终态转换都保留（本测试用真实 registry + 真实 framework）。</li>
 *   <li>task.agentId 为空时经 registry 真实 loop identity 回落命中。</li>
 *   <li>running 优先；terminal 兜底；非 IN_PROCESS_TEAMMATE 过滤；无匹配/入参 null → null。</li>
 * </ul>
 */
class BackgroundTaskRunnerFindTeammateTest {

    private TaskFrameworkService framework;
    private InProcessTeammateTaskRegistry registry;
    private BackgroundTaskRunner runner;

    @BeforeEach
    void setUp() {
        framework = new TaskFrameworkService();
        registry = new InProcessTeammateTaskRegistry(framework);
        runner = new BackgroundTaskRunner(mock(NotificationQueue.class), framework);
        SpawnInProcess spawn = mock(SpawnInProcess.class);
        when(spawn.registry()).thenReturn(registry);
        runner.setSpawnInProcess(spawn);
    }

    /** 走真实 registry.register → TaskFrameworkService.store，loop 持有真实 taskState。 */
    private InProcessTeammateTaskState register(String taskId, String agentName, String teamName,
                                               String parentSessionId) {
        TeammateIdentity identity = new TeammateIdentity(
            agentName + "@" + teamName, agentName, teamName, null, false, parentSessionId);
        InProcessTeammateTaskState state = new InProcessTeammateTaskState(
            taskId, identity, "prompt-" + taskId, null, false, null, null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(), true, false, 0, 0,
            null, null, () -> { }, new ArrayList<>());
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        loop.setTaskState(state);
        registry.register(state, loop, "tool-" + taskId);
        return state;
    }

    private BackgroundTask registered(String taskId) {
        return framework.getTask(taskId).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private void putLegacyTask(BackgroundTask task) {
        ConcurrentMap<String, BackgroundTask> tasks =
            (ConcurrentMap<String, BackgroundTask>) ReflectionTestUtils.getField(runner, "tasks");
        tasks.put(task.id(), task);
    }

    private BackgroundTask legacyTeammate(String id, String agentId, BackgroundTaskStatus status) {
        return new BackgroundTask(
            id, TaskType.IN_PROCESS_TEAMMATE, status, "teammate-" + id,
            null, System.currentTimeMillis(), null, null,
            "/tmp/teammate-" + id + ".out", 0L, false, agentId, true);
    }

    @Test
    @DisplayName("registry.register 写入权威 agentId=name@team 与 parentSessionId")
    void registerWritesAuthoritativeAgentIdAndSession() {
        register("t-auth", "alice", "teamA", "sess-1");

        BackgroundTask stored = registered("t-auth");
        assertThat(stored.agentId())
            .as("toBackgroundTask 第 12 参必须写真实 name@team，否则权威查找命不中")
            .isEqualTo("alice@teamA");
        assertThat(stored.sessionId()).isEqualTo("sess-1");
    }

    @Test
    @DisplayName("权威 framework store 命中 running；同名 terminal + running 时 running 优先")
    void runningTaskPreferredOverTerminalFromFramework() {
        register("t-old", "alice", "teamA", "sess-1");
        framework.updateTaskState("t-old", registered("t-old").withStatus(BackgroundTaskStatus.COMPLETED));
        register("t-new", "alice", "teamA", "sess-1");

        BackgroundTask found = runner.findTeammateByAgentId("alice@teamA");

        assertThat(found).as("必须返回 authority store 中的 running 任务")
            .isNotNull()
            .extracting(BackgroundTask::id)
            .isEqualTo("t-new");
        assertThat(registered("t-old").status()).isEqualTo(BackgroundTaskStatus.COMPLETED);
    }

    @Test
    @DisplayName("仅终态匹配时返回终态兜底（terminal 过滤由调用方承担）")
    void terminalTaskReturnedAsFallback() {
        register("t-killed", "alice", "teamA", "sess-1");
        framework.updateTaskState("t-killed", registered("t-killed").withStatus(BackgroundTaskStatus.KILLED));

        BackgroundTask found = runner.findTeammateByAgentId("alice@teamA");

        assertThat(found).isNotNull();
        assertThat(found.status()).isEqualTo(BackgroundTaskStatus.KILLED);
    }

    @Test
    @DisplayName("task.agentId 为空但 registry 可取真实身份 → 经 resolveTeammateAgentId 命中")
    void nullTaskAgentIdResolvedFromRegistryIdentity() {
        register("t-null-agent", "bob", "teamB", "sess-2");
        framework.updateTaskState("t-null-agent",
            registered("t-null-agent").withAgentId(null));

        BackgroundTask found = runner.findTeammateByAgentId("bob@teamB");

        assertThat(found).as("agentId 槽为空必须回落 registry identity，仍按权威任务命中")
            .isNotNull()
            .extracting(BackgroundTask::id)
            .isEqualTo("t-null-agent");
    }

    @Test
    @DisplayName("legacy 私有 tasks 兜底仍可命中（但不再作为唯一来源）")
    void legacyPrivateTasksStillSupported() {
        putLegacyTask(legacyTeammate("t-legacy", "legacy@teamL", BackgroundTaskStatus.RUNNING));

        BackgroundTask found = runner.findTeammateByAgentId("legacy@teamL");

        assertThat(found).isNotNull();
        assertThat(found.id()).isEqualTo("t-legacy");
    }

    @Test
    @DisplayName("非 IN_PROCESS_TEAMMATE 过滤；无匹配 null；入参 null null")
    void filtersAndNulls() {
        framework.registerTask(new BackgroundTask(
            "t-bash", TaskType.LOCAL_BASH, BackgroundTaskStatus.RUNNING, "bash",
            null, System.currentTimeMillis(), null, null,
            "/tmp/bash.out", 0L, false, "alice@teamA", true));
        register("t-alice", "alice", "teamA", "sess-1");

        assertThat(runner.findTeammateByAgentId("alice@teamA").id()).isEqualTo("t-alice");
        assertThat(runner.findTeammateByAgentId("nobody@teamZ")).isNull();
        assertThat(runner.findTeammateByAgentId(null)).isNull();
    }

    @Test
    @DisplayName("resolveTeammateIdentity 返回真实 agentName/teamName；未知 taskId → empty")
    void resolveTeammateIdentityReadsRealLoop() {
        register("t-id", "carol", "teamC", "sess-3");

        Optional<TeammateIdentity> identity = runner.resolveTeammateIdentity("t-id");

        assertThat(identity).isPresent();
        assertThat(identity.get().agentName()).isEqualTo("carol");
        assertThat(identity.get().teamName()).isEqualTo("teamC");
        assertThat(identity.get().agentId()).isEqualTo("carol@teamC");
        assertThat(runner.resolveTeammateIdentity("t-unknown")).isEmpty();
    }
}
