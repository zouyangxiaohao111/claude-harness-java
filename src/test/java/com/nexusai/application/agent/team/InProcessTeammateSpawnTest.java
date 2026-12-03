package com.nexusai.application.agent.team;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.tasks.BackgroundTask;
import com.nexusai.application.agent.tasks.BackgroundTaskStatus;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.application.agent.tasks.TaskType;
import com.nexusai.test.support.SessionProjectRootTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * W8-01 · InProcessTeammateTaskState/TeammateIdentity 载体 + SpawnInProcess 生产化。
 *
 * <p><b>WHY（规则九）</b>：
 * <ul>
 *   <li><b>taskId 't' 前缀</b>（CC spawnInProcess.ts:113 generateTaskId('in_process_teammate')
 *       → Task.ts:98-105 TASK_ID_PREFIXES in_process_teammate='t'）：taskId 前缀是 teammate 与
 *       bash('b')/agent('a') 等任务类型区分的唯一稳定标记（stopTask 分发 / 清理逻辑依赖），
 *       若前缀错则 kill 时无法按类型路由。</li>
 *   <li><b>permissionMode = planModeRequired ? 'plan' : 'default'</b>（CC spawnInProcess.ts:173）：
 *       计划模式必填的 teammate 若初始 permissionMode 不是 'plan'，首轮工具调用会绕过 plan
 *       门禁直接执行（S-3 安全语义）。</li>
 *   <li><b>registerTask 桥接</b>（CC framework.ts:77-117）：spawn 必须把 teammate 状态注册进
 *       BackgroundTask 状态层（task_started SDK 书签 + kill/complete/fail 状态机可见），否则
 *       kill(taskId) 找不到任务、SDK 无开始事件。</li>
 *   <li><b>生产调用方</b>（R1 阻断项）：runTeammateLoop/kill/complete/fail 必须有生产调用方
 *       （grep AutonomousAgentLoop 非自身 ≥1），否则状态机是死代码——本测试验证 spawn 真实
 *       创建并接线 AutonomousAgentLoop 实例。</li>
 * </ul>
 */
@DisplayName("W8-01 · spawn 生产化（状态载体 + SpawnInProcess.spawnInProcessTeammate）")
class InProcessTeammateSpawnTest {

    @TempDir
    Path tempDir;

    /** 记录 updateTaskState 最后一次写入的 terminal state（kill 后 eager evict 前捕获） */
    static final class RecordingFramework extends TaskFrameworkService {
        final List<BackgroundTask> writes = new ArrayList<>();
        RecordingFramework(SdkEventQueue sdkQueue) { super(sdkQueue); }
        @Override
        public void updateTaskState(String taskId, BackgroundTask newState) {
            writes.add(newState);
            super.updateTaskState(taskId, newState);
        }
    }

    private RecordingFramework taskFrameworkService;
    private SpawnInProcess spawner;
    private final List<String> spawnedTaskIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        System.setProperty("nexusai.task.config-dir", tempDir.toString());
        // [B1] 本用例直构（无 Spring）⇒ 显式声明「本环境确无会话」，否则 spawn 的
        //   taskOutputPath / cwd 解析会撞 CwdResolution 的 fail-loud。
        SessionProjectRootTestSupport.declareNoDatabase();
        TaskSystemConfig.clearForTest();
        taskFrameworkService = new RecordingFramework(new SdkEventQueue());
        spawner = new SpawnInProcess(taskFrameworkService);
    }

    @AfterEach
    void tearDown() {
        // 终止后台 runTeammateLoop 线程，避免跨测试泄漏
        for (String taskId : spawnedTaskIds) {
            spawner.registry().kill(taskId);
        }
        SessionProjectRootTestSupport.clearNoDatabase();
        System.clearProperty("nexusai.task.config-dir");
        TaskSystemConfig.clearForTest();
    }

    private SpawnInProcess.InProcessSpawnOutput spawn(
            String name, String teamName, String prompt, boolean planModeRequired) {
        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig(name, teamName, prompt,
                null, planModeRequired, null),
            new SpawnInProcess.SpawnContext("session-1", "tool-use-1"));
        spawnedTaskIds.add(out.taskId());
        return out;
    }

    /**
     * [批 3c · 待裁定] 本用例的守护对象（决策 #65 的「每请求 MDC 会话槽」判据）已被批 3c
     * <b>整体删除</b>：写入方（裸 MDC 会话槽的 set）与消费方（SpawnInProcess 的 MDC 捕获/回放、
     * TaskSystemConfig 按 MDC 判 isInteractive、logback 的 %X{sessionId}/%X{reqId} 前缀）全部不存在。
     * 断言文本原样保留（不静默删），暂只禁用；裁决建议：<b>删除</b>本用例 + 探针 appender + Recorded
     * （机制已无对应物，属死代码决策规则范围），或改建为「进程级 isInteractive」的意图测试。
     */
    private static final String MDC_INHERITANCE_GONE_REASON =
        "[批 3c 2026-09-13] 裸 MDC 会话槽已整体删除 ⇒ 决策 #65 的「父 sessionId/reqId 经 MDC 回放给 "
        + "teammate runner 线程」机制在写入方/消费方两侧都不存在（本用例必然恒红）。断言文本保留不删，"
        + "待用户裁定：删除或改建为进程级 isInteractive 意图测试。";

    /** 在日志线程（= teammate runner 线程）内直接读裸 MDC 的探针 appender。 */
    private static final class MdcRecordingAppender extends AppenderBase<ILoggingEvent> {
        final CopyOnWriteArrayList<Recorded> records = new CopyOnWriteArrayList<>();
        @Override protected void append(ILoggingEvent event) {
            // append() 在产生日志的线程同步执行（logback 默认同步）—— teammate runner 线程日志 =
            //   runner 线程当前 MDC。键名取原 logback 前缀所用 %X{reqId}/%X{sessionId}
            //   （logback-spring.xml:14 注释；该前缀已随批 3c 一并移除 ⇒ 此处恒 null）。
            java.util.Map<String, String> mdc = org.slf4j.MDC.getCopyOfContextMap();
            records.add(new Recorded(
                Thread.currentThread().getName(),
                mdc == null ? null : mdc.get("reqId"),
                mdc == null ? null : mdc.get("sessionId")));
        }
    }

    private record Recorded(String threadName, String reqId, String sessionId) {}

    @Test
    @Disabled(MDC_INHERITANCE_GONE_REASON)
    @DisplayName("[reqId MDC 传播] teammate runner 线程继承父 sessionId+reqId（决策 #65 在 team 路径重演）")
    void spawn_teammateRunnerThread_inheritsParentRequestId() throws Exception {
        // [批 3c] 语义消失（已登记）：决策 #65 的判据「Web 请求路径经裸 MDC 会话槽设 sessionId+reqId、
        //   逐请求判 isInteractive」已被批 3c 整体删除 —— 该判据读槽有第三态（可能读到其它会话残留
        //   reqId），且消费点 Tool.isEnabled() 无会话参数，故批 3c 把交互判定提升为**进程级**
        //   （TaskSystemConfig.DEFAULT_INTERACTIVE=true，对齐 CC STATE.isInteractive 语义）并删除
        //   SpawnInProcess 侧的 MDC 捕获/回放装置。⇒ 本用例的对照装置（父线程往裸 MDC 会话槽写
        //   "sess-parent"/"req-parent"）已不可制造，断言文本原样保留、暂 @Disabled 待裁定。
        //
        // WHY（原文保留 · 决策 #65 父 V2/子 V1 工具集分叉 · team 路径）: runTeammateLoop 在
        //   new Thread("teammate-*") 上执行（spawnInProcessTeammate），logback MDC 不随 new Thread
        //   继承（实测）→ 修复前 runner 线程 requestId=null → teammate 子代理
        //   （SubagentExecutor.executeStreaming）回落 V1 TodoWrite、父 V2/子 V1 工具集分叉。
        //
        // <p><b>可观测 seam（规则九）</b>: runner 线程内 log.info("state ... → WORK")（transitionTo）
        //   与 log.debug("teammate 处理 prompt")(runTeammateLoop 首轮) 触发时，logback appender 在
        //   runner 线程同步执行 → 自定义 appender 在 append() 内直接读 runner 线程 MDC，
        //   据此断言 runner 线程 requestId/sessionId 已回放父值。
        Logger loopLogger = (Logger) LoggerFactory.getLogger(AutonomousAgentLoop.class);
        Level prevLevel = loopLogger.getLevel();
        loopLogger.setLevel(Level.DEBUG);
        MdcRecordingAppender appender = new MdcRecordingAppender();
        appender.start();
        loopLogger.addAppender(appender);
        try {
            // [批 3c] 原装置：往裸 MDC 会话槽 set("sess-parent", "req-parent")（给父线程造会话上下文）
            //   —— 该槽已整体删除，装置不可制造；断言文本保留（见方法头 [批 3c] 语义消失说明）。
            SpawnInProcess.InProcessSpawnOutput out = spawn("researcher", "research-team", "do research", false);
            assertThat(out.success()).as("spawn 必须成功").isTrue();

            Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
            boolean sawTeammateWithParentMdc = false;
            while (Instant.now().isBefore(deadline) && !sawTeammateWithParentMdc) {
                sawTeammateWithParentMdc = appender.records.stream().anyMatch(r ->
                    r.threadName().startsWith("teammate-")
                        && "req-parent".equals(r.reqId())
                        && "sess-parent".equals(r.sessionId()));
                if (!sawTeammateWithParentMdc) {
                    try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                }
            }

            assertThat(sawTeammateWithParentMdc)
                .as("teammate runner 线程必须继承父线程 requestId/sessionId（MDC 回放）——"
                    + "否则 isTodoV2Enabled()=false → teammate 子代理回落 V1、父 V2/子 V1 工具集分叉（决策 #65 team 路径）")
                .isTrue();
        } finally {
            loopLogger.detachAppender(appender);
            loopLogger.setLevel(prevLevel);
        }
    }

    @Test
    @DisplayName("spawnInProcessTeammate: taskId 't' 前缀 + agentId name@team + 注册 RUNNING（spawnInProcess.ts:112-113, framework.ts:77-117）")
    void spawn_registersTaskWithTPrefix() {
        SpawnInProcess.InProcessSpawnOutput out = spawn("researcher", "research-team", "do research", false);

        assertThat(out.success()).as("spawn 必须成功").isTrue();
        assertThat(out.agentId()).as("agentId = name@team（spawnInProcess.ts:112 formatAgentId）")
            .isEqualTo("researcher@research-team");
        assertThat(out.taskId()).as("taskId 必须以 't' 前缀（Task.ts:98-105 TASK_ID_PREFIXES）")
            .startsWith("t");

        // registerTask 桥接：任务必须已注册进 BackgroundTask 状态层
        Optional<BackgroundTask> registered = taskFrameworkService.getTask(out.taskId());
        assertThat(registered).as("spawn 必须 registerTask（framework.ts:77-117）").isPresent();
        assertThat(registered.get().type()).isEqualTo(TaskType.IN_PROCESS_TEAMMATE);
        assertThat(registered.get().status()).isEqualTo(BackgroundTaskStatus.RUNNING);
        assertThat(registered.get().toolUseId()).as("toolUseId 透传（spawnInProcess.ts:162 context.toolUseId）")
            .isEqualTo("tool-use-1");
    }

    @Test
    @DisplayName("permissionMode = planModeRequired ? 'plan' : 'default'（spawnInProcess.ts:173）")
    void spawn_setsPermissionModeByPlanModeRequired() {
        SpawnInProcess.InProcessSpawnOutput planOut = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("planner", "t", "plan", null, true, null),
            new SpawnInProcess.SpawnContext("s", null));
        spawnedTaskIds.add(planOut.taskId());
        assertThat(planOut.success()).isTrue();
        Optional<AutonomousAgentLoop> planLoop = spawner.registry().get(planOut.taskId());
        assertThat(planLoop).as("spawn 必须创建并注册 AutonomousAgentLoop").isPresent();
        assertThat(planLoop.get().taskState()).isNotNull();
        assertThat(planLoop.get().taskState().permissionMode()).as("planModeRequired=true → 'plan'")
            .isEqualTo("plan");

        SpawnInProcess.InProcessSpawnOutput defaultOut = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("worker", "t", "work", null, false, null),
            new SpawnInProcess.SpawnContext("s", null));
        spawnedTaskIds.add(defaultOut.taskId());
        Optional<AutonomousAgentLoop> defLoop = spawner.registry().get(defaultOut.taskId());
        assertThat(defLoop).isPresent();
        assertThat(defLoop.get().taskState().permissionMode()).as("planModeRequired=false → 'default'")
            .isEqualTo("default");
    }

    @Test
    @DisplayName("kill 生产可达：registry.kill(taskId) → 状态机 kill（spawnInProcess.ts:227-328）")
    void spawn_killReachesLoopStateMachine() {
        SpawnInProcess.InProcessSpawnOutput out = spawn("worker", "t", "work", false);

        // spawn 必须创建 AutonomousAgentLoop 并注册（生产调用方 ≥1）
        Optional<AutonomousAgentLoop> loopOpt = spawner.registry().get(out.taskId());
        assertThat(loopOpt).as("spawn 必须创建并注册 AutonomousAgentLoop").isPresent();
        AutonomousAgentLoop loop = loopOpt.get();

        boolean killed = spawner.registry().kill(out.taskId());
        assertThat(killed).as("kill 必须真实转换状态机").isTrue();
        assertThat(loop.isAborted()).as("kill 必须 abort 生命周期控制器（spawnInProcess.ts:256）").isTrue();

        // 终态 + notified + endTime（spawnInProcess.ts:280-296）· eager evict 前捕获。
        // kill 返回 true ⇒ transitionToTerminal(KILLED) 已写入一条 KILLED+notified+endTime
        // terminal 状态（kill 路径保证，不受后台 runTeammateLoop 线程后续 complete() 竞争影响）。
        assertThat(taskFrameworkService.writes).as("kill 必须写入 terminal 状态").isNotEmpty();
        assertThat(taskFrameworkService.writes)
            .as("kill 路径必须写入 KILLED + notified:true + endTime（spawnInProcess.ts:280-296）")
            .anyMatch(t -> t.status() == BackgroundTaskStatus.KILLED
                && t.notified()
                && t.endTime() != null);
    }

    @Test
    @DisplayName("W8-04 REWORK E4: spawn 生产接线 outboundSink → MessageService.appendMessage（通知链闭环）")
    void spawn_wiresOutboundSinkToMessageService() throws Exception {
        // WHY: 反射器 E4 —— 之前 outboundSink 无生产接线，终端 task_status attachment 被丢弃，
        //      不进入会话消息库，折叠链 GET /messages 无 in_process_teammate 输入。本测试验证
        //      spawn 生产路径真实接线 sink → MessageService（complete 后落库）。
        com.nexusai.domain.session.MessageService ms =
            org.mockito.Mockito.mock(com.nexusai.domain.session.MessageService.class);
        spawner.setMessageService(ms);
        SpawnInProcess.InProcessSpawnOutput out = spawn("notify", "t", "work", false);

        // 验证 loop 的 outboundSink 已被 spawn 接线（反射器 E4 缺口：接线必须真实存在）
        Optional<AutonomousAgentLoop> loopOpt = spawner.registry().get(out.taskId());
        assertThat(loopOpt).as("spawn 必须创建并注册 AutonomousAgentLoop").isPresent();
        AutonomousAgentLoop loop = loopOpt.get();
        var sinkField = AutonomousAgentLoop.class.getDeclaredField("outboundSink");
        sinkField.setAccessible(true);
        assertThat(sinkField.get(loop)).as("spawn 生产路径必须接线 outboundSink（E4 反证）").isNotNull();

        // complete() → outboundSink → messageService.appendMessage（task_status attachment 落库）
        boolean advanced = spawner.registry().complete(out.taskId());
        assertThat(advanced).as("running 任务应转换成功").isTrue();
        org.mockito.Mockito.verify(ms, org.mockito.Mockito.atLeastOnce())
            .appendMessage(org.mockito.ArgumentMatchers.argThat(dto ->
                dto != null && "attachment".equals(dto.author())
                    && "task_status".equals(dto.subtype())
                    && dto.content() != null
                    && dto.content().contains("\"taskType\":\"in_process_teammate\"")
                    && dto.content().contains("\"status\":\"completed\"")));
    }

    @Test
    @DisplayName("[A2-FIX·05ebab75] cleanupSession 会话键匹配短形态 'sess-xxx'（删会话 abort teammate）")
    void cleanupSession_shortSessionKey_matchesShortParentSessionId() {
        // WHY: 05ebab75 会话 id 双形态统一为 short（'sess-xxx'）—— SessionService.delete 传 raw
        //   'sess-xxx'，identity.parentSessionId() 经 SubagentTool 直传 ctx.sessionId() 同为 short
        //   → cleanupSession 裸 String equals 必中（InProcessTeammateTaskRegistry:125-127 注释，
        //   原 A2-FIX canonicalUuid 归一化比较已删除）。若 parentSessionId 是短形态而 cleanupSession
        //   仍做 canonicalUuid 归一化（或反着来），删会话将漏 abort teammate（会话删除泄漏）。
        //   ⚠️ 本测试原版本断言「raw 'sess-xxx' 命中派生 UUID」——与 05ebab75 删除归一化的设计冲突，
        //   已修正为短形态相等匹配。
        String rawSession = "sess-abc12345";
        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("researcher", "research-team", "do research", null, false, null),
            new SpawnInProcess.SpawnContext(rawSession, "tool-use-1"));
        spawnedTaskIds.add(out.taskId());

        // 另一会话的 teammate（不应被误 abort）
        SpawnInProcess.InProcessSpawnOutput other = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("other", "other-team", "other work", null, false, null),
            new SpawnInProcess.SpawnContext("sess-other", "tool-use-2"));
        spawnedTaskIds.add(other.taskId());

        // [Fix-Lifecycle B4] cleanupSession 在 abort 后同步推进 KILLED 并立即逐出 loop / 框架记录
        //   ⇒ 必须在清理前捕获 loop 引用，清理后按引用断言 abort（registry 此时已无该 taskId）。
        AutonomousAgentLoop matched = spawner.registry().get(out.taskId()).orElseThrow();
        int aborted = spawner.registry().cleanupSession(rawSession);

        assertThat(aborted).as("raw 'sess-xxx' 必须命中同短形态 parentSessionId 的 teammate（05ebab75 裸 equals）")
            .isEqualTo(1);
        assertThat(matched.isAborted()).as("cleanup 必须 abort 生命周期控制器（spawnInProcess.ts:183-188）").isTrue();
        assertThat(spawner.registry().get(out.taskId()))
            .as("[B4] cleanupSession 必须同步推进 KILLED 并立即逐出 loop").isEmpty();
        assertThat(taskFrameworkService.getTask(out.taskId()))
            .as("[B4] 框架记录 KILLED 后同步逐出（不得残留 RUNNING）").isEmpty();
        assertThat(taskFrameworkService.writes)
            .as("[B4] cleanupSession 必须把框架任务写入 KILLED 终态").anyMatch(w ->
                out.taskId().equals(w.id()) && w.status() == BackgroundTaskStatus.KILLED);
        AutonomousAgentLoop unmatched = spawner.registry().get(other.taskId()).orElseThrow();
        assertThat(unmatched.isAborted()).as("其他会话 teammate 不得被误 abort").isFalse();
    }

    @Test
    @DisplayName("Fix 0: Spring 无参构造路径 registry() 惰性创建，spawn 不 NPE（直接 registry.register 字段访问修复）")
    void springNoArgPath_registryLazyInit_noNpe() {
        // WHY: Spring @Component 走无参构造（SpawnInProcess:74-76），registry 字段为 null —— 修复前
        //   spawnInProcessTeammate 直接 registry.register 必 NPE（主工作区 20:33 前实证）；既有测试
        //   全用 new SpawnInProcess(framework)（:68-71 预建 registry），覆盖不到 Spring 路径。
        //   修复 = registry().register（:82-94 惰性创建：首次调用才 new InProcessTeammateTaskRegistry）。
        //   变体（规则九）：无参构造 + reflection 注入 framework → spawn 不抛 NPE 且 registry 已惰性建好。
        SpawnInProcess springSpawner = new SpawnInProcess();  // 无参 = Spring 路径
        org.springframework.test.util.ReflectionTestUtils.setField(
            springSpawner, "taskFrameworkService", taskFrameworkService);

        SpawnInProcess.InProcessSpawnOutput out = springSpawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("researcher", "research-team", "do research", null, false, null),
            new SpawnInProcess.SpawnContext("session-1", "tool-use-1"));

        assertThat(out.success()).as("Spring 路径 spawn 不得因 registry NPE 失败（20:33 实证根因）").isTrue();
        assertThat(springSpawner.registry().get(out.taskId()))
            .as("registry 必须已惰性建好并注册 AutonomousAgentLoop")
            .isPresent();
        // 终止后台 runner 线程（springSpawner 独立 registry，须用其自身 registry kill）
        springSpawner.registry().kill(out.taskId());
    }

    @Test
    @DisplayName("owner 原子占位失败 → 硬拒 spawn、不启动、无残留")
    void ownerReservationFailure_rollsBackAndRejectsSpawn() throws Exception {
        // WHY: 旧用例断言「appendTeamMember 返回 false 仍 success」是已废止的旧契约。现契约
        //   （SpawnInProcess:691-718）在锁内 owner 原子占位失败时必须硬拒、回滚、零残留，不得
        //   吞错后继续 spawn。本用例显式提供合法 teamExists + leadSessionId 前置，确保真正打到
        //   appendTeamMemberPlaceholderForOwner 失败分支，而不是停在 owner 早拒门（那会假测回滚）。
        Files.createDirectories(tempDir.resolve("session-1"));
        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> tempDir);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionDirResolver(s -> tempDir);

        TeamHelpers th = org.mockito.Mockito.mock(TeamHelpers.class);
        org.mockito.Mockito.when(th.teamExists("research-team")).thenReturn(true);
        org.mockito.Mockito.when(th.leadSessionId("research-team")).thenReturn("session-1");
        org.mockito.Mockito.when(th.appendTeamMemberPlaceholderForOwner(
                org.mockito.ArgumentMatchers.eq("research-team"),
                org.mockito.ArgumentMatchers.eq("session-1"),
                org.mockito.ArgumentMatchers.any()))
            .thenReturn(TeamHelpers.PlaceholderReservation.failed());
        spawner.setTeamHelpers(th);

        // 日志捕获（占位块在主线程同步执行，spawn 返回即可断言）
        Logger spawnLogger = (Logger) LoggerFactory.getLogger(SpawnInProcess.class);
        Level prevLevel = spawnLogger.getLevel();
        spawnLogger.setLevel(Level.INFO);
        List<ILoggingEvent> events = new CopyOnWriteArrayList<>();
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override protected void append(ILoggingEvent event) { events.add(event); }
        };
        appender.start();
        spawnLogger.addAppender(appender);
        try {
            // 直调（不经 spawn() 助手）：失败 taskId 不进入 tearDown 的 kill 列表
            SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
                new SpawnInProcess.InProcessSpawnConfig("researcher", "research-team", "do research",
                    null, false, null),
                new SpawnInProcess.SpawnContext("session-1", "tool-use-1"));

            assertThat(out.success()).as("占位失败必须硬拒 spawn（不得吞错继续）").isFalse();
            assertThat(out.taskId()).as("失败仍返回已生成的 taskId（调用方可见）").isNotNull();
            assertThat(out.error()).as("失败原因必须可见")
                .contains("failed to reserve member slot");

            // runner 未启动、注册表零残留
            assertThat(spawner.registry().get(out.taskId()))
                .as("硬拒后不得注册 AutonomousAgentLoop（runner 不启动）").isEmpty();
            assertThat(spawner.registry().findByAgentId("researcher@research-team"))
                .as("硬拒后 registry 不得残留 agentId 映射").isEmpty();

            // 名册零残留
            assertThat(names.resolveEntry("session-1", "researcher"))
                .as("硬拒后 AgentNameRegistry 不得残留名字").isNull();

            // meta 零残留（session 目录已就绪 ⇒ 若继续 spawn 会真的落盘）
            assertThat(AgentTranscript.readMetaExtras(tempDir, "session-1", "researcher@research-team")
                    .taskKind())
                .as("硬拒后不得写 meta sidecar").isNull();

            // 日志：WARN 明示锁内占位失败；INFO 不得出现启动/写出成功
            assertThat(events.stream().filter(e -> e.getLevel() == Level.WARN))
                .as("锁内占位失败必须 WARN 留痕")
                .anyMatch(e -> e.getFormattedMessage().contains("锁内 owner/占位失败"));
            assertThat(events.stream().filter(e -> e.getLevel() == Level.INFO))
                .as("硬拒后不得启动 runner").noneMatch(e ->
                    e.getFormattedMessage().contains("Started agent execution"));
            assertThat(events.stream().filter(e -> e.getLevel() == Level.INFO))
                .as("硬拒后不得宣称已写 config.json members").noneMatch(e ->
                    e.getFormattedMessage().contains("已写 config.json members"));

            // 目标分支确被触达：owner 入口调用一次；零写入失败 ⇒ 不转正、不按成员删除回滚
            org.mockito.ArgumentCaptor<TeamHelpers.TeamMemberRef> captor =
                org.mockito.ArgumentCaptor.forClass(TeamHelpers.TeamMemberRef.class);
            org.mockito.Mockito.verify(th, org.mockito.Mockito.times(1))
                .appendTeamMemberPlaceholderForOwner(
                    org.mockito.ArgumentMatchers.eq("research-team"),
                    org.mockito.ArgumentMatchers.eq("session-1"), captor.capture());
            TeamHelpers.TeamMemberRef ref = captor.getValue();
            assertThat(ref.agentId()).isEqualTo("researcher@research-team");
            assertThat(ref.name()).isEqualTo("researcher");

            org.mockito.Mockito.verify(th, org.mockito.Mockito.never())
                .removeMemberByAgentId(
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyLong());
            org.mockito.Mockito.verify(th, org.mockito.Mockito.never())
                .commitTeamMember(org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyString());
            org.mockito.Mockito.verify(th, org.mockito.Mockito.never())
                .syncTeamContextTeammates(org.mockito.ArgumentMatchers.anyString());
        } finally {
            spawnLogger.detachAppender(appender);
            spawnLogger.setLevel(prevLevel);
        }
    }

    @Test
    @DisplayName("[B1] spawn 后注册进 AgentNameRegistry（owner=Lead 会话）并写 meta sidecar（taskKind）")
    void spawn_registersIdentityAndWritesMeta() throws Exception {
        // WHY: 改前 SpawnInProcess 从不 register、writeMetaExtras 全仓 0 调用 ⇒ teammate 名不可寻址、
        //   taskKind 永不落盘 ⇒ 终态后退伍/重拉分支对 teammate 恒不可达。本用例是这两个写入点
        //   的端到端断言（不是 mock 断言）。
        Files.createDirectories(tempDir.resolve("session-1"));
        AgentNameRegistry names = new AgentNameRegistry();
        names.setSessionDirResolver(s -> tempDir);
        spawner.setAgentNameRegistry(names);
        spawner.setSessionDirResolver(s -> tempDir);

        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("researcher", "research-team", "do research",
                null, false, null, "general-purpose", tempDir.toString()),
            new SpawnInProcess.SpawnContext("session-1", "tool-use-1"));
        spawnedTaskIds.add(out.taskId());

        assertThat(out.success()).as("spawn 必须成功").isTrue();
        assertThat(names.resolveEntry("session-1", "researcher"))
            .as("spawn 必须按 Lead 会话注册名字").isNotNull();
        assertThat(names.resolveEntry("session-1", "researcher").agentId())
            .isEqualTo("researcher@research-team");
        AgentTranscript.MetaExtras extras = AgentTranscript.readMetaExtras(
            tempDir, "session-1", "researcher@research-team");
        assertThat(extras.taskKind()).as("meta 必须写 taskKind=in_process_teammate")
            .isEqualTo("in_process_teammate");
        assertThat(extras.name()).isEqualTo("researcher");
        assertThat(extras.teamName()).isEqualTo("research-team");
    }

    @Test
    @DisplayName("[D3] team 不存在时 spawnInProcessTeammate 硬拒绝且不注册 loop")
    void spawn_missingTeam_refusedHard() {
        TeamHelpers th = org.mockito.Mockito.mock(TeamHelpers.class);
        org.mockito.Mockito.when(th.teamExists("ghost-team")).thenReturn(false);
        spawner.setTeamHelpers(th);

        SpawnInProcess.InProcessSpawnOutput out = spawner.spawnInProcessTeammate(
            new SpawnInProcess.InProcessSpawnConfig("alice", "ghost-team", "work", null, false, null),
            new SpawnInProcess.SpawnContext("session-1", "tool-use-1"));

        assertThat(out.success()).isFalse();
        assertThat(out.error()).contains("ghost-team");
        assertThat(out.taskId()).isNull();
        assertThat(spawner.registry().findByAgentId("alice@ghost-team")).isEmpty();
    }

    @Test
    @DisplayName("[fix-resume] copyWithName 保真全部 12 字段且 deriveInheritedPermissionMode 对齐 CC d()")
    void copyWithName_preservesAll12Fields_andDeriveMatchesCcD() {
        SpawnInProcess.InProcessSpawnConfig orig = new SpawnInProcess.InProcessSpawnConfig(
            "alice", "team-x", "do work", "blue", true, "opus-test",
            "researcher", "/tmp/work", List.of(), "high", "acceptEdits", true);
        SpawnInProcess.InProcessSpawnConfig renamed = SpawnInProcess.copyWithName(orig, "alice-renamed");

        assertThat(renamed.name()).isEqualTo("alice-renamed");
        assertThat(renamed.teamName()).isEqualTo("team-x");
        assertThat(renamed.color()).isEqualTo("blue");
        assertThat(renamed.planModeRequired()).isTrue();
        assertThat(renamed.model()).isEqualTo("opus-test");
        assertThat(renamed.agentType()).isEqualTo("researcher");
        assertThat(renamed.cwd()).isEqualTo("/tmp/work");
        assertThat(renamed.resumeMessages()).isEmpty();
        assertThat(renamed.effort()).isEqualTo("high");
        assertThat(renamed.permissionMode()).isEqualTo("acceptEdits");
        assertThat(renamed.modePickedByPerson()).isTrue();

        assertThat(SpawnInProcess.deriveInheritedPermissionMode("default", false)).isEqualTo("default");
        assertThat(SpawnInProcess.deriveInheritedPermissionMode("default", true)).isEqualTo("plan");
        assertThat(SpawnInProcess.deriveInheritedPermissionMode("plan", false)).isEqualTo("default");
        assertThat(SpawnInProcess.deriveInheritedPermissionMode("dontAsk", false)).isEqualTo("default");
        assertThat(SpawnInProcess.deriveInheritedPermissionMode("auto", false)).isEqualTo("auto");
        assertThat(SpawnInProcess.deriveInheritedPermissionMode("bypassPermissions", false))
            .isEqualTo("bypassPermissions");
        assertThat(SpawnInProcess.deriveInheritedPermissionMode("bypassPermissions", true)).isEqualTo("plan");
    }
}
