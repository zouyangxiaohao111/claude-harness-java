package com.nexusai.infra.schedule;

import com.mybatisflex.core.MybatisFlexBootstrap;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.NotificationQueue.QueueItem;
import com.nexusai.application.agent.team.InProcessTeammateTaskRegistry;
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.schedule.QuartzScheduleService;
import com.nexusai.domain.schedule.ScheduleService;
import com.nexusai.infra.util.SwarmConstants;
import com.nexusai.model.schedule.dto.ScheduleCreateRequest;
import com.nexusai.model.schedule.dto.ScheduleDto;
import com.nexusai.model.schedule.dto.ScheduleKind;
import com.nexusai.model.schedule.dto.ScheduleScope;
import com.nexusai.repository.schedule.entity.ScheduleRecord;
import com.nexusai.repository.schedule.mapper.ScheduleMapper;
import com.nexusai.test.support.MybatisFlexDbTestSupport;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CRON-D4 / Fix-Cron 端到端：真实 SQLite → ScheduleService → 真实 runner/framework/registry
 * → AgentJob.fire → TeammateMailbox（真实临时目录）。
 *
 * <p><b>WHY</b>：验证生产链路而不是 mock 拼装：
 * <ul>
 *   <li>registry.register 写入权威 agentId，AgentJob 能命中活体 teammate（首次 cron 不再误删）；</li>
 *   <li>投递落到 {@code teams/<team>/inboxes/<agent>.json}，生产消费入口 readMailbox 可读出；</li>
 *   <li>真正孤儿仍按原语义清理；普通 lead 路径不回归；</li>
 *   <li>A/B 双会话隔离：相同裸名 alice/dave 在不同 team 下不误投；A 写失败不影响 B 的 one-shot。</li>
 * </ul>
 *
 * <p>MybatisFlexBootstrap 是单例：本测试独立运行（mvn -Dtest=AgentJobAgentIdE2ETest test）。
 */
class AgentJobAgentIdE2ETest {

    @TempDir
    static Path tempDir;

    private static final String RAW_PROMPT = "运行项目测试并汇报覆盖率";

    private static String previousConfigDir;
    private static ScheduleMapper mapper;
    private static ScheduleService service;

    private InProcessTeammateTaskRegistry registry;
    private BackgroundTaskRunner runner;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        previousConfigDir = System.getProperty("nexusai.task.config-dir");
        System.setProperty("nexusai.task.config-dir", tempDir.toString());

        Path dbPath = MybatisFlexDbTestSupport.sharedDbPath();
        Files.createDirectories(dbPath.getParent());
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());

        Flyway.configure()
            .dataSource(ds)
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            .load()
            .migrate();

        MybatisFlexDbTestSupport.resetAndStart(ds, ScheduleMapper.class);
        mapper = MybatisFlexBootstrap.getInstance().getMapper(ScheduleMapper.class);

        service = new ScheduleService();
        ReflectionTestUtils.setField(service, "scheduleMapper", mapper);
        ReflectionTestUtils.setField(service, "quartzScheduleService",
            Mockito.mock(QuartzScheduleService.class));
    }

    @AfterAll
    static void restoreConfigDir() {
        if (previousConfigDir == null) {
            System.clearProperty("nexusai.task.config-dir");
        } else {
            System.setProperty("nexusai.task.config-dir", previousConfigDir);
        }
    }

    @BeforeEach
    void setUpFixture() throws IOException {
        List<ScheduleRecord> rows = mapper.selectAll();
        if (!rows.isEmpty()) {
            mapper.deleteBatchByIds(rows.stream().map(ScheduleRecord::getId).toList());
        }
        // 静态 @TempDir 跨测试共享：清掉上一用例的 teams 目录，避免 inbox 串用。
        deleteRecursively(tempDir.resolve("teams"));
        com.nexusai.application.agent.tasks.TaskFrameworkService framework =
            new com.nexusai.application.agent.tasks.TaskFrameworkService();
        registry = new InProcessTeammateTaskRegistry(framework);
        runner = new BackgroundTaskRunner(mock(NotificationQueue.class), framework);
        SpawnInProcess spawn = mock(SpawnInProcess.class);
        when(spawn.registry()).thenReturn(registry);
        runner.setSpawnInProcess(spawn);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    private ScheduleDto createSessionJob(String sessionId, String agentId, ScheduleKind kind) {
        boolean cron = kind == ScheduleKind.cron;
        return service.create(new ScheduleCreateRequest(
            "d4-e2e-" + kind, kind,
            cron ? "0 9 * * *" : null, null,
            cron ? null : "2099-01-01T00:00:00Z",
            RAW_PROMPT, "d4 e2e desc", ScheduleScope.SESSION, sessionId, agentId, null, null));
    }

    private void register(String taskId, String agentName, String teamName, String parentSessionId) {
        TeammateIdentity identity = new TeammateIdentity(
            agentName + "@" + teamName, agentName, teamName, null, false, parentSessionId);
        InProcessTeammateTaskState state = new InProcessTeammateTaskState(
            taskId, identity, "prompt-" + taskId, null, false, null, null,
            new ArrayList<>(), new HashSet<>(), new ArrayList<>(), true, false, 0, 0,
            null, null, () -> { }, new ArrayList<>());
        AutonomousAgentLoop loop = new AutonomousAgentLoop();
        loop.setTaskState(state);
        registry.register(state, loop, "tool-" + taskId);
    }

    private boolean fire(String scheduleId, NotificationQueue queue) {
        AgentJob job = new AgentJob();
        ReflectionTestUtils.setField(job, "scheduleService", service);
        ReflectionTestUtils.setField(job, "backgroundTaskRunner", runner);
        ReflectionTestUtils.setField(job, "notificationQueue", queue);
        return job.fireSynchronously(scheduleId);
    }

    private List<TeammateMailbox.TeammateMessage> leadCommands(String agentName, String teamName) {
        return TeammateMailbox.readMailbox(agentName, teamName).stream()
            .filter(m -> SwarmConstants.TEAM_LEAD_NAME.equals(m.from()))
            .toList();
    }

    @Test
    @DisplayName("E2E-A: create→真实 registry 注册→fire→目标 inbox 有 command，B team 不新增")
    void createToRegistryToFireDeliversToMailbox() {
        ScheduleDto created = createSessionJob("sess-A", "alice@teamA", ScheduleKind.cron);
        assertThat(created.agentId()).isEqualTo("alice@teamA");
        assertThat(service.getById(created.id()).agentId()).isEqualTo("alice@teamA");

        register("t-alice-a", "alice", "teamA", "sess-A");
        // 首次 fire 不再被误判为孤儿：权威 store 有 agentId=alice@teamA。
        NotificationQueue queue = new NotificationQueue();
        boolean fired = fire(created.id(), queue);

        assertThat(fired).isTrue();
        List<TeammateMailbox.TeammateMessage> inboxA = leadCommands("alice", "teamA");
        assertThat(inboxA).as("目标 teammate 的持久 inbox 必须收到 command").hasSize(1);
        assertThat(inboxA.get(0).text()).isEqualTo(RAW_PROMPT);
        assertThat(TeammateMailbox.readMailbox("alice", "teamB")).as("同名不同 team 不新增").isEmpty();
        assertThat(queue.dequeueAll()).as("teammate cron 不入 lead 队列").isEmpty();
        assertThat(mapper.selectOneById(created.id())).as("活体 cron 不得被删").isNotNull();
    }

    @Test
    @DisplayName("E2E-B: agentId=null → lead 入队 1 次（普通定时不回归）")
    void leadPathStillEnqueues() {
        ScheduleDto created = createSessionJob("sess-lead", null, ScheduleKind.cron);
        assertThat(created.agentId()).isNull();

        NotificationQueue queue = new NotificationQueue();
        boolean fired = fire(created.id(), queue);

        assertThat(fired).isTrue();
        List<QueueItem> items = queue.dequeueAll();
        assertThat(items).hasSize(1);
        assertThat(items.get(0).value()).isEqualTo(RAW_PROMPT);
        assertThat(items.get(0).mode()).isEqualTo("prompt");
        assertThat(items.get(0).workload()).isEqualTo("cron");
    }

    @Test
    @DisplayName("E2E-C: A/B 双会话隔离：相同裸名 alice，不同 team 只写各自 inbox")
    void sameBareNameDifferentTeamsIsolated() {
        ScheduleDto a = createSessionJob("sess-A", "alice@teamA", ScheduleKind.cron);
        ScheduleDto b = createSessionJob("sess-B", "alice@teamB", ScheduleKind.cron);
        register("t-alice-a", "alice", "teamA", "sess-A");
        register("t-alice-b", "alice", "teamB", "sess-B");

        assertThat(fire(a.id(), new NotificationQueue())).isTrue();
        assertThat(leadCommands("alice", "teamA")).hasSize(1);
        assertThat(TeammateMailbox.readMailbox("alice", "teamB"))
            .as("A 会话 fire 不得写 B team 的 inbox").isEmpty();

        assertThat(fire(b.id(), new NotificationQueue())).isTrue();
        assertThat(leadCommands("alice", "teamB")).hasSize(1);
        assertThat(leadCommands("alice", "teamA")).as("A team 保持 1 条，不被 B 覆盖/重复").hasSize(1);
    }

    @Test
    @DisplayName("E2E-D: A 写失败保留 one-shot；B（同裸名 dave 不同 team）仍可 fire 并消费 one-shot")
    void writeFailureInSessionADoesNotConsumeSessionB() throws Exception {
        Path failInbox = TeammateMailbox.getInboxPath("dave", "teamFail");
        Files.createDirectories(failInbox); // 目标路径被目录占用 ⇒ 写失败

        ScheduleDto a = createSessionJob("sess-F", "dave@teamFail", ScheduleKind.once);
        ScheduleDto b = createSessionJob("sess-B", "dave@teamB", ScheduleKind.once);
        register("t-dave-fail", "dave", "teamFail", "sess-F");
        register("t-dave-b", "dave", "teamB", "sess-B");

        boolean firedA = fire(a.id(), new NotificationQueue());
        assertThat(firedA).as("A 写失败必须返回 false").isFalse();
        assertThat(mapper.selectOneById(a.id())).as("A 的 one-shot 不得被消耗").isNotNull();
        assertThat(leadCommands("dave", "teamFail")).isEmpty();

        boolean firedB = fire(b.id(), new NotificationQueue());
        assertThat(firedB).as("B 不受 A 写失败影响").isTrue();
        assertThat(leadCommands("dave", "teamB")).as("B 的 command 正常投递").hasSize(1);
        assertThat(mapper.selectOneById(b.id())).as("B 的 one-shot fire 后正常删除").isNull();
    }

    @Test
    @DisplayName("E2E-E: 真正孤儿（registry 无该任务）→ 原有清理语义：schedule 删除")
    void trueOrphanStillDeleted() {
        ScheduleDto created = createSessionJob("sess-orphan", "ghost@teamX", ScheduleKind.cron);

        boolean fired = fire(created.id(), new NotificationQueue());

        assertThat(fired).isTrue();
        assertThat(mapper.selectOneById(created.id())).as("真正孤儿沿用 delete 清理").isNull();
    }
}
