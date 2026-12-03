package com.nexusai.infra.schedule;

import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskRunner;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.agent.telemetry.Telemetry;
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
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CRON-F4 / Fix-Cron · AgentJob fire 路径生命周期（fire-then-delete）。
 *
 * <p><b>Fix-Cron 增补</b>：投递失败/异常必须返回 false 且不进入 applyFireLifecycle——
 * 活体 cron 不删、one-shot 不被消耗；真正孤儿与 lead 路径生命周期不变。
 */
class AgentJobFireLifecycleTest {

    private static final String SCHEDULE_ID = "sch-f4-001";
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
        return dto(ScheduleKind.cron, agentId, null);
    }

    private ScheduleDto dto(ScheduleKind kind, String agentId) {
        return dto(kind, agentId, null);
    }

    private ScheduleDto dto(ScheduleKind kind, String agentId, String sessionId) {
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

    private AgentJob newJob(ScheduleService svc, NotificationQueue queue) {
        AgentJob job = new AgentJob();
        ReflectionTestUtils.setField(job, "scheduleService", svc);
        ReflectionTestUtils.setField(job, "notificationQueue", queue);
        return job;
    }

    @Test
    @DisplayName("one-shot lead fire（deleteAfterFire=true）→ deleteAfterFire 1 次 + markFired 0 次")
    void oneShotFireDeletesAndSkipsMarkFired() throws Exception {
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(null));
        when(svc.deleteAfterFire(SCHEDULE_ID)).thenReturn(true);

        newJob(svc, new NotificationQueue()).execute(ctx());

        verify(svc).deleteAfterFire(SCHEDULE_ID);
        verify(svc, never()).markFired(any(), any());
    }

    @Test
    @DisplayName("recurring lead 未 aged → markFired 1 次写 lastRunAt（CC :358-360）")
    void recurringKeptMarksFired() throws Exception {
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(null));
        when(svc.deleteAfterFire(SCHEDULE_ID)).thenReturn(false);
        when(svc.markFired(any(), any())).thenReturn(1);

        newJob(svc, new NotificationQueue()).execute(ctx());

        verify(svc).deleteAfterFire(SCHEDULE_ID);
        verify(svc).markFired(eq(List.of(SCHEDULE_ID)), argThat(firedAt -> firedAt != null));
    }

    @Test
    @DisplayName("teammate 投递成功 → 真实 mailbox 有消息 + deleteAfterFire 1 次")
    void teammateDeliverySuccessAppliesLifecycle() throws Exception {
        String agentId = "carol@teamC";
        String sessionId = "sess-C";
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(ScheduleKind.cron, agentId, sessionId));
        when(svc.deleteAfterFire(SCHEDULE_ID)).thenReturn(false);
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = new BackgroundTask(
            "task-f4-001", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "teammate", null, System.currentTimeMillis(), null, null,
            "/tmp/task-f4-001.out", 0L, false, agentId, true).withSessionId(sessionId);
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-f4-001")).thenReturn(Optional.of(
            new TeammateIdentity(agentId, "carol", "teamC", null, false, sessionId)));
        AgentJob job = newJob(svc, new NotificationQueue());
        ReflectionTestUtils.setField(job, "backgroundTaskRunner", runner);

        job.execute(ctx());

        assertThat(TeammateMailbox.readMailbox("carol", "teamC"))
            .as("成功路径必须真实落盘到目标 teammate inbox").hasSize(1);
        verify(svc).deleteAfterFire(SCHEDULE_ID);
        verify(svc).markFired(eq(List.of(SCHEDULE_ID)), any());
    }

    @Test
    @DisplayName("teammate 投递失败 → deleteAfterFire/markFired 0，one-shot 不被消耗")
    void teammateWriteFailureDoesNotConsumeOneShot() throws Exception {
        String agentId = "frank@teamF";
        Path inboxPath = TeammateMailbox.getInboxPath("frank", "teamF");
        Files.createDirectories(inboxPath); // 写文件必然失败

        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(ScheduleKind.once, agentId, "sess-F"));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        BackgroundTask task = new BackgroundTask(
            "task-f4-fail", TaskType.IN_PROCESS_TEAMMATE, BackgroundTaskStatus.RUNNING,
            "teammate", null, System.currentTimeMillis(), null, null,
            "/tmp/task-f4-fail.out", 0L, false, agentId, true).withSessionId("sess-F");
        when(runner.findTeammateByAgentId(agentId)).thenReturn(task);
        when(runner.resolveTeammateIdentity("task-f4-fail")).thenReturn(Optional.of(
            new TeammateIdentity(agentId, "frank", "teamF", null, false, "sess-F")));
        AgentJob job = newJob(svc, new NotificationQueue());
        ReflectionTestUtils.setField(job, "backgroundTaskRunner", runner);

        job.execute(ctx());

        verify(svc, never()).deleteAfterFire(any());
        verify(svc, never()).markFired(any(), any());
        verify(svc, never()).delete(any());
    }

    @Test
    @DisplayName("真正孤儿 → delete + deleteAfterFire 照旧")
    void orphanCleanupStillAppliesLifecycle() throws Exception {
        String agentId = AgentContext.createAgentId();
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(agentId));
        BackgroundTaskRunner runner = mock(BackgroundTaskRunner.class);
        when(runner.findTeammateByAgentId(agentId)).thenReturn(null);
        AgentJob job = newJob(svc, new NotificationQueue());
        ReflectionTestUtils.setField(job, "backgroundTaskRunner", runner);

        job.execute(ctx());

        verify(svc).delete(SCHEDULE_ID);
        verify(svc).deleteAfterFire(SCHEDULE_ID);
    }

    // ============ IMPL-10 (NEW-12): fire 事件遥测 ============

    @Test
    @DisplayName("IMPL-10: cron kind fire → tengu_scheduled_task_fire {recurring:true, taskId}")
    void fireEventEmittedForCronKind() throws Exception {
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(null));
        when(svc.deleteAfterFire(SCHEDULE_ID)).thenReturn(false);
        when(svc.markFired(any(), any())).thenReturn(1);
        Telemetry telemetry = mock(Telemetry.class);
        AgentJob job = newJob(svc, new NotificationQueue());
        ReflectionTestUtils.setField(job, "telemetry", telemetry);

        job.execute(ctx());

        verify(telemetry).recordEvent(eq("tengu_scheduled_task_fire"),
            eq(Map.<String, Object>of("recurring", true, "taskId", SCHEDULE_ID)));
    }

    @Test
    @DisplayName("IMPL-10: once kind fire → {recurring:false}")
    void fireEventRecurringFalseForOnceKind() throws Exception {
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(ScheduleKind.once, null));
        when(svc.deleteAfterFire(SCHEDULE_ID)).thenReturn(true);
        Telemetry telemetry = mock(Telemetry.class);
        AgentJob job = newJob(svc, new NotificationQueue());
        ReflectionTestUtils.setField(job, "telemetry", telemetry);

        job.execute(ctx());

        verify(telemetry).recordEvent(eq("tengu_scheduled_task_fire"),
            eq(Map.<String, Object>of("recurring", false, "taskId", SCHEDULE_ID)));
    }

    @Test
    @DisplayName("IMPL-10: telemetry 未注入 → fire 正常执行、不抛异常")
    void fireWithNullTelemetrySkipsSilently() throws Exception {
        ScheduleService svc = mock(ScheduleService.class);
        when(svc.getById(SCHEDULE_ID)).thenReturn(dto(null));
        when(svc.deleteAfterFire(SCHEDULE_ID)).thenReturn(false);
        when(svc.markFired(any(), any())).thenReturn(1);

        newJob(svc, new NotificationQueue()).execute(ctx());

        verify(svc).deleteAfterFire(SCHEDULE_ID);
        verify(svc).markFired(any(), any());
    }
}
