package com.nexusai.infra.schedule;

import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.NotificationQueue.QueueItem;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.domain.schedule.ScheduleService;
import com.nexusai.model.schedule.dto.ScheduleDto;
import com.nexusai.model.schedule.dto.ScheduleKind;
import com.nexusai.model.schedule.dto.ScheduleScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CRON-D4 / Fix-Cron · AgentJob fire teammate 路由（真实临时 Mailbox，无 AgentMessageBus）。
 *
 * <p>验证意图：
 * <ul>
 *   <li>活体 teammate → 真实写入 {@code teams/<team>/inboxes/<agentName>.json}（from=team-lead、
 *       普通 command），且生产消费入口 {@link TeammateMailbox#readMailbox} 可读到；lead 队列空。</li>
 *   <li>不再依赖 AgentMessageBus：AgentJob 已无该字段，投递仍成功。</li>
 *   <li>写盘失败/身份不足/非法 agentId/会话归属不匹配 → 返回 false，不删 cron、不执行生命周期。</li>
 *   <li>真正孤儿（teammate 不存在/终态）→ scheduleService.delete 1 次，生命周期照旧。</li>
 *   <li>身份回落：registry identity 不可得但 agentId 为合法 name@team → parse 后投递。</li>
 * </ul>
 */
class AgentJobTeammateRoutingTest {

    private static final String SCHEDULE_ID = "sch-d4-001";
    private static final String RAW_PROMPT = "运行项目测试并汇报覆盖率";

    @TempDir
    Path tempDir;

    private String previousConfigDir;

    @BeforeEach
    void isolateMailbox() {
        previousConfigDir = System.getProperty("nexusai.task.config-dir");
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
    }

    @AfterEach
    void restoreMailbox() {
        if (previousConfigDir == null) {
            System.clearProperty("nexusai.task.config-dir");
        } else {
            System.setProperty("nexusai.task.config-dir", previousConfigDir);
        }
    }

    private ScheduleDto dto(String agentId) {
        return dto(agentId, null, ScheduleKind.cron);
    }

    private ScheduleDto dto(String agentId, String sessionId, ScheduleKind kind) {
        return new ScheduleDto(
            SCHEDULE_ID, "测试任务", kind, "0 9 * * *", null, null,
            RAW_PROMPT, "desc", OffsetDateTime.now(), "ok",
            ScheduleScope.SESSION, sessionId, agentId, null);
    }

    private JobExecutionContext ctx() {
        JobDataMap data = new JobDataMap();
        data.put("scheduleId", SCHEDULE_ID);
        data.put("scheduleName", "测试任务");
        data.put("scheduleKind", "cron");
        JobDetail jobDetail = mock(JobDetail.class);
        when(jobDetail.getJobDataMap()).thenReturn(data);
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(jobDetail);
        when(context.getFireTime()).thenReturn(java.util.Date.from(java.time.Instant.now()));
        return context;
    }

    private AgentJob newJob(ScheduleService svc, BackgroundTaskRunner runner, NotificationQueue queue) {
        AgentJob job = new AgentJob();
        ReflectionTestUtils.setField(job, "scheduleService", svc);
        ReflectionTestUtils.setField(job, "backgroundTaskRunner", runner);
        ReflectionTestUtils.setField(job, "notificationQueue", queue);
        return job;
    }

    private BackgroundTask runningTeammate(String taskId, String agentId, String sessionId) {
        return new BackgroundTask(
            taskId, TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "teammate", null, System.currentTimeMillis(), null, null,
            "/tmp/" + taskId + ".out", 0L, false, agentId, true)
            .withSessionId(sessionId);
    }

    private TeammateIdentity identity(String agentName, String teamName, String parentSession) {
        return new TeammateIdentity(agentName + "@" + teamName, agentName, teamName,
            null, false, parentSession);
    }

    @Test
    @DisplayName("活体 teammate 无 bus → TeammateMailbox 投递成功 + lead 队列空 + delete 0")
    void liveTeammateWritesMailboxWithoutBus() {
        String agentId = "alice@teamA";
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId, "sess-A", ScheduleKind.cron));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = runningTeammate("task-live", agentId, "sess-A");
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-live"))
            .thenReturn(Optional.of(identity("alice", "teamA", "sess-A")));
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).as("活体 cron 投递成功必须返回 true").isTrue();
        List<TeammateMailbox.TeammateMessage> inbox =
            TeammateMailbox.readMailbox("alice", "teamA");
        assertThat(inbox).as("必须写入目标 teammate 的真实 inbox").hasSize(1);
        assertThat(inbox.get(0).from()).isEqualTo(com.nexusai.infra.util.SwarmConstants.TEAM_LEAD_NAME);
        assertThat(inbox.get(0).text()).isEqualTo(RAW_PROMPT);
        assertThat(inbox.get(0).read()).isFalse();
        assertThat(TeammateMailbox.readMailbox("team-lead", "teamA"))
            .as("teammate cron 不得投到 lead inbox").isEmpty();
        assertThat(queue.dequeueAll()).as("teammate cron 绝不入 lead 队列（C5）").isEmpty();
        verify(svc, never()).delete(any());
    }

    @Test
    @DisplayName("身份不可得但 agentId 合法 name@team → parse 回落仍投递")
    void fallsBackToParsedAgentId() {
        String agentId = "bob@teamB";
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = runningTeammate("task-bob", agentId, null);
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-bob")).thenReturn(Optional.empty());
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).isTrue();
        assertThat(TeammateMailbox.readMailbox("bob", "teamB")).hasSize(1);
        assertThat(TeammateMailbox.readMailbox("bob", "teamB").get(0).text()).isEqualTo(RAW_PROMPT);
        verify(svc, never()).delete(any());
    }

    @Test
    @DisplayName("非法 agentId（缺 @）→ false，不投、不删、不执行生命周期")
    void invalidAgentIdKeepsCron() {
        String agentId = "nobob";
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = runningTeammate("task-invalid", agentId, null);
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-invalid")).thenReturn(Optional.empty());
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).as("身份不足必须返回 false（保留活体 cron）").isFalse();
        verify(svc, never()).delete(any());
        verify(svc, never()).deleteAfterFire(any());
        verify(svc, never()).markFired(any(), any());
        assertThat(queue.dequeueAll()).isEmpty();
    }

    @Test
    @DisplayName("会话归属不匹配（schedule sess-A vs teammate sess-B）→ false，不投、不删")
    void sessionOwnerMismatchKeepsCron() {
        String agentId = "alice@teamA";
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId, "sess-A", ScheduleKind.cron));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = runningTeammate("task-owner", agentId, "sess-B");
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-owner"))
            .thenReturn(Optional.of(identity("alice", "teamA", "sess-B")));
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).as("跨会话同名成员不得误投/误删").isFalse();
        assertThat(TeammateMailbox.readMailbox("alice", "teamA")).isEmpty();
        verify(svc, never()).delete(any());
        verify(svc, never()).deleteAfterFire(any());
    }

    @Test
    @DisplayName("写盘失败（inbox 路径被目录占用）→ false，不删、不 markFired、one-shot 不消耗")
    void mailboxWriteFailureKeepsCron() throws Exception {
        String agentId = "dave@teamFail";
        Path inboxPath = TeammateMailbox.getInboxPath("dave", "teamFail");
        Files.createDirectories(inboxPath); // 让 writeToMailbox 无法写文件 → 返回 false

        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId, "sess-F", ScheduleKind.once));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = runningTeammate("task-fail", agentId, "sess-F");
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-fail"))
            .thenReturn(Optional.of(identity("dave", "teamFail", "sess-F")));
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).as("写失败必须返回 false").isFalse();
        verify(svc, never()).delete(any());
        verify(svc, never()).deleteAfterFire(any());
        verify(svc, never()).markFired(any(), any());
        assertThat(queue.dequeueAll()).isEmpty();
    }

    @Test
    @DisplayName("真正孤儿（teammate 不存在）→ delete 1 次 + 生命周期照旧 + enqueue 0")
    void missingTeammateDeletesOrphan() {
        String agentId = AgentContext.createAgentId();
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.findTeammateByAgentId(agentId)).thenReturn(null);
        NotificationQueue queue = new NotificationQueue();

        AgentJob job = newJob(svc, runner, queue);
        boolean fired = job.fireSynchronously(SCHEDULE_ID);

        assertThat(fired).isTrue();
        verify(svc).delete(SCHEDULE_ID);
        verify(svc).deleteAfterFire(SCHEDULE_ID);
        assertThat(queue.dequeueAll()).isEmpty();
    }

    @Test
    @DisplayName("终态 teammate 也按孤儿清理（CC :97 !isTerminal 不成立）")
    void terminalTeammateDeletesOrphan() {
        String agentId = "eve@teamE";
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.findTeammateByAgentId(agentId)).thenReturn(new BackgroundTask(
            "task-killed", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.KILLED,
            "teammate", null, System.currentTimeMillis(), null, null,
            "/tmp/task-killed.out", 0L, false, agentId, true));
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).isTrue();
        verify(svc).delete(SCHEDULE_ID);
        assertThat(TeammateMailbox.readMailbox("eve", "teamE")).isEmpty();
    }

    @Test
    @DisplayName("agentId 空 → 保持 lead 入队 1 次（CRON-D1，CC :110-114 lead 路径）")
    void emptyAgentIdEnqueuesLead() {
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(null, "sess-lead", ScheduleKind.cron));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        NotificationQueue queue = new NotificationQueue();

        boolean fired = newJob(svc, runner, queue).fireSynchronously(SCHEDULE_ID);

        assertThat(fired).isTrue();
        List<QueueItem> items = queue.dequeueAll();
        assertThat(items).as("agentId 空必须走 CRON-D1 lead 入队").hasSize(1);
        QueueItem item = items.get(0);
        assertThat(item.value()).as("value 必须是原始 prompt").isEqualTo(RAW_PROMPT);
        assertThat(item.mode()).isEqualTo("prompt");
        assertThat(item.isMeta()).isTrue();
        assertThat(item.workload()).isEqualTo("cron");
        verify(svc, never()).delete(any());
    }
}
