package com.nexusai.application.agent.tasks;

import com.nexusai.application.agent.agent.CwdResolution;
import com.nexusai.application.agent.memory.AutoMemPaths;
import com.nexusai.application.agent.skill.NexusaiPaths;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.team.InProcessTeammateTaskRegistry;
import com.nexusai.application.agent.team.InProcessTeammateTaskState;
import com.nexusai.application.agent.team.TeammateIdentity;
import com.nexusai.application.agent.tool.AbortController;
import jakarta.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 后台任务运行器 — 对齐 CC LocalShellTask.tsx:180-249 spawnShellTask
 *
 * <p>管理 daemon 线程池中的后台任务执行。CC 模式:
 * <pre>
 * createTaskStateBase → registerTask → shellCommand.background(taskId)
 * → startStallWatchdog → promise.then(enqueueShellNotification)
 * </pre>
 */
public class BackgroundTaskRunner {

    private static final Logger log = LoggerFactory.getLogger(BackgroundTaskRunner.class);

    /** daemon 线程池 — L3 Java idiom: ExecutorService 替代 CC 自管线程 */
    private final ExecutorService executor;

    private final ConcurrentMap<String, Future<?>> runningTasks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    /** s13-p2: 保存 LocalBashTaskRunner 引用 — 供 cancel() 时 destroyForcibly */
    private final ConcurrentMap<String, LocalBashTaskRunner> runnerMap = new ConcurrentHashMap<>();
    /**
     * 外部执行器的停止钩子 · taskId → stop action。
     *
     * <p><b>WHY</b>：Monitor 的命令模式与 WebSocket 模式由
     * {@link MonitorTaskRunner} 自己持有进程/连接（不是 {@link LocalBashTaskRunner}），
     * 但任务仍要能被 TaskStop 停掉。stopTask 命中 LOCAL_BASH 时优先调用这里的钩子，
     * 再回落到 spawn 路径的 cancel()。
     */
    private final ConcurrentMap<String, Runnable> externalStoppers = new ConcurrentHashMap<>();
    /**
     * G1-2: 前台 → 后台任务的 StallWatchdog 注册表 · 对齐 CC backgroundExistingForegroundTask 的
     * {@code cancelStallWatchdog}（LocalShellTask.tsx:442/:446）。前台任务转后台时启动 watchdog，
     * 完成 watcher 在进程结束后 {@code stop()} 并移除 — 防 leak（CC cleanup）。
     */
    private final ConcurrentMap<String, StallWatchdog> foregroundWatchdogs = new ConcurrentHashMap<>();
    /**
     * OPD-TP-21: 按 taskId 的 worker AbortController 注册表 · 对齐 CC taskState.abortController
     * (LocalAgentTask.tsx:123/486-495 registerAsyncAgent 创建并存 taskState)。
     * killAsyncAgent 经 {@code abort()} 直接中断 worker 查询循环（对齐 CC LocalAgentTask.tsx:288）。
     */
    private final ConcurrentMap<String, AbortController> taskAbortControllers = new ConcurrentHashMap<>();
    /**
     * 仅用于无 AbortController 注册项的遗留 unowned {@link #killAsyncAgent} 路径的占位代际标记。
     */
    private static final Object LEGACY_STOP_PENDING_TOKEN = new Object();
    /**
     * CC {@code stopPendingAgentIds} 等价物（claude.exe agentProcessRegistry: {@code I6e}/{@code Hmo}/{@code Gq}）：
     * stop 请求已登记、但 worker 尚未退出。
     *
     * <p><b>WHY</b>：{@link #killAsyncAgent} 立即把任务置 KILLED 并 abort，但 worker 线程真正退出
     * 有一个窗口。该窗口内 resume 会起第二个 worker（同一 transcript 双写、结果交错）。CC 在
     * resume 前用 {@code Gq(agentId)} 检查本集合，命中即拒绝并提示「still stopping」。
     *
     * <p><b>[Fix-Recovery-Finalizer] 代际隔离</b>：条目按 {@code localAgentLockFor(taskId)} 保护，
     * 以 {@link java.util.IdentityHashMap} 记录 {@code expectedAbortController(==) -> ownerSessionId}。
     * 旧 worker 退出时通过 {@link #clearStopPendingOwned} 即使已被解绑/逐出仍可清理自身旧标记（不留残留），
     * 同时绝不误清后来同 id 新代际的 stop-pending 标记。
     */
    private final ConcurrentMap<String, java.util.IdentityHashMap<Object, String>> stopPendingGenerations =
        new ConcurrentHashMap<>();
    /**
     * [stop-double-write] 内存停止标记 · 对齐 CC {@code Fat()}（claude.exe 2.1.328 偏移 334311557：
     * {@code {stoppedByUser:true, userStopCount:(t.userStopCount??0)+1}}）。磁盘侧见
     * {@link #markAsyncAgentStoppedByUser}。未注入（测试直构）→ 只写磁盘，行为与改造前一致。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.subagent.StopMarkers stopMarkers;

    /**
     * [B3] 会话目录解析缝 · 写 teammate 的 {@code <agentId>.stopped-by-user} 用。
     * 生产 = {@link com.nexusai.application.agent.tool.SessionStorage#sessionProjectDir}；
     * 单测注入临时目录（⛔ 不写用户真实 config home）。
     */
    private volatile java.util.function.Function<String, Path> sessionDirResolver =
        com.nexusai.application.agent.tool.SessionStorage::sessionProjectDir;

    /** 测试/接线用 setter（会话目录解析缝）。 */
    public void setSessionDirResolver(java.util.function.Function<String, Path> resolver) {
        this.sessionDirResolver = resolver != null
            ? resolver : com.nexusai.application.agent.tool.SessionStorage::sessionProjectDir;
    }

    /** 测试/接线用 setter。 */
    public void setStopMarkers(com.nexusai.application.agent.subagent.StopMarkers stopMarkers) {
        this.stopMarkers = stopMarkers;
    }
    /**
     * [Fix-Recovery-Close BLOCKER-2] 按 taskId 哈希分片锁，仅用于普通 LOCAL_AGENT 的
     * 注册与 owned-binding 取消原子性（不串行化不同 owner/taskId，绝不与 NotificationQueue 嵌套）。
     */
    private final Object[] localAgentLocks = createLocalAgentLocks();

    private static Object[] createLocalAgentLocks() {
        Object[] locks = new Object[32];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object localAgentLockFor(String taskId) {
        int idx = (taskId.hashCode() & Integer.MAX_VALUE) % localAgentLocks.length;
        return localAgentLocks[idx];
    }

    /** 只读暴露底层 NotificationQueue，供 ResumeService / SubagentTool 绑定同一会话关闭栅栏。 */
    @Nullable
    public NotificationQueue notificationQueue() {
        return notificationQueue;
    }

    /** 查询指定 ownerSessionId 是否已在 NotificationQueue 关闭 task-notification 通道。 */
    public boolean isOwnerSessionClosed(@Nullable String ownerSessionId) {
        return notificationQueue != null
            && ownerSessionId != null && !ownerSessionId.isBlank()
            && notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId);
    }

    private final NotificationQueue notificationQueue;
    private final TaskFrameworkService frameworkService;
    /** SDK 事件队列（可为 null —— 测试直构无 bean 时不发 SDK 事件）· OPD-TS-22 task_notification 通道 */
    private final SdkEventQueue sdkEventQueue;
    /**
     * dream 任务注册表 · OPD-TP-09：dream 任务不经 {@link #spawn}（注册在 TaskFrameworkService
     * store + DreamTaskRegistry store），stopTask 需经此委托 DreamTask.kill（getTaskByType('dream')）。
     * 可为 null（未装配时 dream 任务 stopTask 返回 NOT_FOUND）。
     */
    private volatile DreamTaskRegistry dreamTaskRegistry;
    /**
     * remote_agent 状态机 · stopTask REMOTE_AGENT 分发委托（M-9）。
     * volatile + setter 注入（对齐 W7 DreamTaskRegistry 模式）；可为 null —— 未接线时
     * remote 任务查不到 → 走 NOT_FOUND（fail-closed）。
     */
    private volatile com.nexusai.application.agent.remote.RemoteAgentTaskService remoteAgentTaskService;
    /**
     * monitor_mcp 任务运行器 · OPD-TS-25：monitor 任务不经 {@link #spawn}（registerTask 落
     * TaskFrameworkService 统一 store，MonitorMcpTaskRunner.java:99-102），stopTask 需经此委托
     * MonitorMcpTask.kill（getTaskByType('monitor_mcp') → MonitorMcpTaskRunner.stop() 等价，
     * CC stopTask.ts:57-65 + tasks.ts:37-39）。可为 null（未装配时 monitor 任务 stopTask 返回
     * NOT_FOUND / UNSUPPORTED_TYPE）。
     */
    private volatile MonitorMcpTaskRunner monitorMcpTaskRunner;

    /**
     * in_process_teammate 任务注册表（stopTask IN_PROCESS_TEAMMATE 分发委托）· 对齐 CC
     * stopTask.ts:57-65 {@code getTaskByType('in_process_teammate').kill} →
     * spawnInProcess.ts:227-328 {@code killInProcessTeammate}。TaskConfiguration 装配时
     * {@link #setSpawnInProcess} 注入；可为 null（未装配时 teammate 任务 stopTask 返回 NOT_FOUND）。
     */
    private volatile com.nexusai.application.agent.team.SpawnInProcess spawnInProcess;
    /**
     * 主会话后台化服务（stopTask 第 5 环回退委托）· 对齐 CC stopTask.ts:38-65
     * {@code getTaskByType('local_agent').kill} —— CC 里主会话任务（LocalMainSessionTask.ts:150）
     * 与 spawn 的子代理任务注册进**同一个** {@code appState.tasks}（同为 type='local_agent'）
     * ⇒ 走同一 kill 命中。
     *
     * <p><b>WHY 需要这一环</b>：Java 端主会话后台化任务（{@code MainSessionBackgroundService.registerMainSessionTask}
     * :210 → {@code TaskFrameworkService.registerMainSessionTask}）**不经 {@link #spawn}** ——
     * 只写 framework 统一 store 的 {@code store} + {@code mainSessionStore}，**不写**本 runner 的
     * 本地 {@code tasks} 地图 ⇒ {@link #stopTask} 首行 {@code tasks.get(taskId)} miss，
     * 而 4 条回退（dream/remote/monitor/teammate）按 type 判别全不认领 ⇒ 落 NOT_FOUND（前端 404）。
     * 本环按「在不在 mainSessionStore 里」认领（⛔ 判别器见 {@link #stopMainSessionTask} 注释）。
     *
     * <p><b>可为 null</b>（未装配 ⇒ 该分支返回 null，fail-closed 落回既有 NOT_FOUND，
     * 与其余 4 环同构 —— 非 Spring 单测直构时即此态）。
     */
    private volatile MainSessionBackgroundService mainSessionBackgroundService;

    public BackgroundTaskRunner(NotificationQueue notificationQueue,
                                 TaskFrameworkService frameworkService) {
        this(notificationQueue, frameworkService, null);
    }

    public BackgroundTaskRunner(NotificationQueue notificationQueue,
                                 TaskFrameworkService frameworkService,
                                 SdkEventQueue sdkEventQueue) {
        this.notificationQueue = notificationQueue;
        this.frameworkService = frameworkService;
        this.sdkEventQueue = sdkEventQueue;
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "bg-task-worker");
            t.setDaemon(true); // CC daemon thread
            return t;
        });
    }

    /** 注入 dream 任务注册表（TaskConfiguration 装配 · OPD-TP-09 TaskStop 分发用）。 */
    public void setDreamTaskRegistry(DreamTaskRegistry dreamTaskRegistry) {
        this.dreamTaskRegistry = dreamTaskRegistry;
    }

    /** 注入 remote_agent 状态机（stopTask REMOTE_AGENT 分发委托）· TaskConfiguration 装配时调用。 */
    public void setRemoteAgentTaskService(com.nexusai.application.agent.remote.RemoteAgentTaskService remoteAgentTaskService) {
        this.remoteAgentTaskService = remoteAgentTaskService;
    }

    /** 注入 monitor_mcp 任务运行器（TaskConfiguration 装配 · OPD-TS-25 TaskStop/killMonitorMcpTasksForAgent 分发用）。 */
    public void setMonitorMcpTaskRunner(MonitorMcpTaskRunner monitorMcpTaskRunner) {
        this.monitorMcpTaskRunner = monitorMcpTaskRunner;
    }

    /** 注入 in-process teammate 注册表（TaskConfiguration 装配 · IMP-G3 TaskStop IN_PROCESS_TEAMMATE 分发用）。 */
    public void setSpawnInProcess(com.nexusai.application.agent.team.SpawnInProcess spawnInProcess) {
        this.spawnInProcess = spawnInProcess;
    }

    /**
     * 注入主会话后台化服务（TaskConfiguration 装配 · 第 5 环 TaskStop 分发用）。
     *
     * <p>无直接循环依赖 —— {@code MainSessionBackgroundService} 本身不依赖本 runner
     * （其字段 = TaskFrameworkService / ObjectProvider&lt;LlmAgentLoop&gt; / SdkEventQueue /
     * NotificationQueue / chatExecutor / ChatService(required=false) / SessionMapper /
     * SessionAgentStateRegistry，无本类型）。装配侧另用 {@code @Lazy} 形参（见 TaskConfiguration）
     * 以规避**间接**路径（本服务 → ChatService → ToolRegistry → BashTool 的
     * {@code @Autowired(required=false) backgroundTaskRunner}）在 @Bean 形参解析期成环 ——
     * 该间接环路在本仓已有同型先例（ToolRegistrationConfig:718-725 的 @Lazy 注释）。
     */
    public void setMainSessionBackgroundService(MainSessionBackgroundService mainSessionBackgroundService) {
        this.mainSessionBackgroundService = mainSessionBackgroundService;
    }

    /**
     * 提交后台任务 — 对齐 CC spawnShellTask
     *
     * @param task 后台任务 (status=RUNNING)
     * @param bashCommand 要执行的 bash 命令
     * @param createSessionId 创建此后台任务的会话 sessionId（Phase 4 cron-notify：由工具体从
     *                        {@code ToolUseContext.sessionId()} 透传，drain 3a 注入创建会话回合）。
     *                        <b>不得读 MDC</b> —— 工具体在 tool-exec 池线程执行，无 MDC
     *                        （StreamingToolExecutor 注释权威确认），ctx.sessionId() 是唯一可靠源
     *                        （MonitorTool 同模式）。task 自身已带 sessionId 时优先保留（caller 显式）。
     *                        <p><b>[批 3b-D7 · 签名收紧] 必填</b>：该值现同时是<b>输出根所属会话</b>
     *                        （{@code taskOutputPath(createSessionId, …)}）与完成通知的归属会话。
     *                        生产调用方（BashTool / PowerShellTool / 子代理 / workflow）恒传
     *                        {@code ctx.sessionId()}（ToolUseContext 契约保证非空）——
     *                        签名不再留「可能没有」（用户裁定「不传递不能有守卫」）。
     */
    public void spawn(BackgroundTask task, String bashCommand, String createSessionId) {
        // Phase 4 (cron-notify): 透传创建会话 sessionId 存在 task 上，供 executor/watchdog 通知
        // 线程入队 {@code QueueItem.sessionId}（那些线程 MDC 已丢）。
        // CC 对齐：LocalShellTask.tsx:105-171 enqueueShellNotification 注入当前会话（CC 单进程
        // ambient）；Java 多会话 → 显式携带，drain 3a 注入创建会话回合。
        // [批 3b-D7 签名收紧] createSessionId 现为**必填**（用户裁定「不传递不能有守卫」：
        //   生产调用方恒从 ToolUseContext.sessionId() 取值）。缺值不再静默回落，改 fail-loud ——
        //   否则空白串会被写进 task.sessionId()（下游通知/输出根归属静默错），比报错更难查。
        if (createSessionId == null || createSessionId.isBlank()) {
            throw new IllegalArgumentException(
                "spawn 需要显式 createSessionId（批 3b-D7：签名必填，缺值 fail-loud，不回落 MDC/全局）");
        }
        BackgroundTask sessionTask = task.sessionId() == null ? task.withSessionId(createSessionId) : task;
        tasks.put(sessionTask.id(), sessionTask);
        frameworkService.registerTask(sessionTask);

        // s13-p2: 创建 runner 并保存引用 (供 cancel() 时 destroyForcibly)
        LocalBashTaskRunner runner = new LocalBashTaskRunner();
        runnerMap.put(sessionTask.id(), runner);

        // s13 P1-5 修复: CC startStallWatchdog 检测到 prompt → enqueue advisory notification
        // 对齐 CC LocalShellTask.tsx:80-94 (非 kill — kill 是模型决策)
        StallWatchdog watchdog = new StallWatchdog(
            sessionTask.id(), sessionTask.outputFile(),
            StallWatchdog.CC_STALL_THRESHOLD_MS, StallWatchdog.CC_STALL_CHECK_INTERVAL_MS,
            () -> {
                log.warn("BackgroundTaskRunner: stall detected for task {}, enqueuing advisory", sessionTask.id());
                // 读取输出尾部 (CC LocalShellTask.tsx:64-72)
                String tail = StallWatchdog.readTailForTest(sessionTask.outputFile());
                String xml = TaskNotificationBuilder.buildStallNotification(
                    sessionTask.id(), sessionTask.description(), tail);
                notificationQueue.enqueuePendingNotification(
                    new NotificationQueue.QueueItem(xml, "task-notification",
                        NotificationQueue.Priority.NEXT,
                        // [coordinator-align] agentId 归属：子代理 spawn 的后台任务通知必须带归属 agentId，
                        //   否则 drainForQuery 主线程规则（只捞 agentId==null）必然截走 → 子代理收不到。
                        //   主会话 spawn（agentId==null）→ 表达式仍为 null，不编造归属。
                        sessionTask.agentId() != null ? sessionTask.agentId().toString() : null,
                        null, false, null, false, null,
                        sessionTask.sessionId()));
            });
        watchdog.start();

        Future<?> future = executor.submit(() -> {
            try {
                // [批 3b] cwd 的会话源 = 任务的创建会话（显式传入；⛔ 不再由 LocalBashTaskRunner 读 MDC ——
                //   本 executor 线程无 MDC，旧实现恒回落 user.dir，后台命令跑错目录）
                LocalBashTaskRunner.BashResult result = runner.execute(bashCommand, sessionTask.outputFile(),
                    sessionTask.sessionId());

                // s13-p2: cancel() 可能在 execute() 期间标记 KILLED → 不再覆盖
                BackgroundTask current = tasks.get(sessionTask.id());
                if (current != null && current.status() == BackgroundTaskStatus.KILLED) {
                    if (log.isDebugEnabled()) {
                        log.debug("BackgroundTaskRunner: task {} already KILLED, skip result processing", sessionTask.id());
                    }
                    return;
                }

                BackgroundTask completed = sessionTask
                    .withStatus(result.exitCode() == 0 ? BackgroundTaskStatus.COMPLETED : BackgroundTaskStatus.FAILED)
                    .withEndTime(System.currentTimeMillis())
                    // [IMP-G] G25① CC TaskOutput.exitCode 跟踪（local_bash result.code）
                    .withExitCode(result.exitCode())
                    .withNotified();
                tasks.put(sessionTask.id(), completed);
                frameworkService.updateTaskState(sessionTask.id(), completed);

                // [IMPL-10] DEL-L03-02: TaskCompleted/TeammateIdle hook 发射已删除
                //   （CC stopHooks.ts 为 turn-end 内联，无 background-task 完成触发路径）

                // CC LocalShellTask.tsx:105-171 — enqueueShellNotification
                // T1: size-watchdog 杀进程消息并入 summary（BashResult.stderr 前缀命中 → detail 追加），
                //   对齐 CC prependStderr 的模型可见语义（ShellCommand.ts:318-322）。非 size-kill → null 不改变文本。
                // [OD-D8] 普通 bash 完成通知 priority null→NEXT · CC LocalShellTask.tsx:166-171
                //   priority: feature('MONITOR_TOOL')?'next':'later'，用户拍板开态（产品 Monitor 已 NEXT，
                //   统一）→ bash 完成忙时在工具边界 mid-turn 注入（对齐 OD-D3 isMeta 形态）。
                String xml = TaskNotificationBuilder.buildEnqueueShellNotification(completed, result.exitCode(),
                    sizeWatchdogKillNote(result));
                notificationQueue.enqueuePendingNotification(
                    new NotificationQueue.QueueItem(xml, "task-notification",
                        NotificationQueue.Priority.NEXT,
                        // [coordinator-align] agentId 归属：完成通知必须回到任务归属 subagent（spawn 由
                        //   BashTool/PowerShellTool 的 run_in_background 路径发起）。主会话任务 → null。
                        completed.agentId() != null ? completed.agentId().toString() : null,
                        null, false, null, false, null, completed.sessionId()));

                // OPD-TS-22/TP-18: 终态 task_notification SDK 事件（Java 无 print.ts XML→SDK 解析，
                // 必须直接发射供前端消费；XML 通知仍走队列供模型，非双发——CC 双发风险是两条 SDK 路径）
                emitTerminatedSdk(completed);

                log.info("BackgroundTaskRunner: task {} completed, exitCode={}", sessionTask.id(), result.exitCode());
            } catch (Exception e) {
                // CC: cancel() 已标记 KILLED 时, 不再覆盖为 FAILED (防止竞态覆盖)
                BackgroundTask current = tasks.get(sessionTask.id());
                if (current != null && current.status() == BackgroundTaskStatus.KILLED) {
                    if (log.isDebugEnabled()) {
                        log.debug("BackgroundTaskRunner: task {} already KILLED, skip FAILED override", sessionTask.id());
                    }
                    return;
                }
                BackgroundTask failed = sessionTask
                    .withStatus(BackgroundTaskStatus.FAILED)
                    .withEndTime(System.currentTimeMillis())
                    .withNotified();
                tasks.put(sessionTask.id(), failed);
                frameworkService.updateTaskState(sessionTask.id(), failed);

                String xml = TaskNotificationBuilder.buildEnqueueShellNotification(failed, -1);
                // [OD-D8] spawn 失败同 NEXT（对齐成功路径：CC LocalShellTask.tsx:166-171 完成/失败同 priority）
                notificationQueue.enqueuePendingNotification(
                    new NotificationQueue.QueueItem(xml, "task-notification",
                        NotificationQueue.Priority.NEXT,
                        // [coordinator-align] agentId 归属：失败通知与完成通知同归属（CC 同函数同参）
                        failed.agentId() != null ? failed.agentId().toString() : null,
                        null, false, null, false, null, failed.sessionId()));

                emitTerminatedSdk(failed);

                log.error("BackgroundTaskRunner: task {} failed: {}", sessionTask.id(), e.getMessage());
            } finally {
                watchdog.stop(); // s13-p1: CC cleanup
                runnerMap.remove(sessionTask.id()); // s13-p2
                runningTasks.remove(sessionTask.id());
            }
        });

        runningTasks.put(sessionTask.id(), future);
        log.info("BackgroundTaskRunner: task {} spawned, description='{}'", sessionTask.id(), sessionTask.description());
    }

    /**
     * T1: size-watchdog 杀进程的通知补充说明 · BashResult 为 size-kill（exitCode=137 + stderr 前缀命中
     * {@link LocalBashTaskRunner#KILLED_FOR_SIZE_MESSAGE}）→ 返回该消息并入通知 summary（对齐 CC
     * prependStderr 语义的摘要侧等价，ShellCommand.ts:318-322）；非 size-kill → null（不改变既有通知文本）。
     * package-private 供聚焦单测直调（规则九）。
     */
    static String sizeWatchdogKillNote(LocalBashTaskRunner.BashResult result) {
        if (result.exitCode() == LocalBashTaskRunner.KILLED_FOR_SIZE_EXIT_CODE
                && result.stderr() != null
                && result.stderr().startsWith(LocalBashTaskRunner.KILLED_FOR_SIZE_MESSAGE)) {
            return LocalBashTaskRunner.KILLED_FOR_SIZE_MESSAGE;
        }
        return null;
    }

    /**
     * Stub 任务 spawn — 对齐 CC 其余 6 种 TaskType (非 LOCAL_BASH)
     *
     * <p>写入 stub 输出文件 → 立即标记 COMPLETED → enqueue 通知
     * <br>s14+ 将替换为各自的实际执行器 (AgentTask / WorkflowTask / etc.)
     */
    public void spawnStub(BackgroundTask task, String createSessionId) {
        // Phase 4 (cron-notify): 透传创建会话 sessionId（同 spawn，供通知透传）。
        // [批 3b-D7 签名收紧] 与 spawn 同口径：必填 + 缺值 fail-loud（同类模式不留「可空」守卫）。
        if (createSessionId == null || createSessionId.isBlank()) {
            throw new IllegalArgumentException(
                "spawnStub 需要显式 createSessionId（批 3b-D7：签名必填，缺值 fail-loud）");
        }
        BackgroundTask sessionTask = task.sessionId() == null ? task.withSessionId(createSessionId) : task;
        tasks.put(sessionTask.id(), sessionTask);
        frameworkService.registerTask(sessionTask);

        // 写入 stub 输出文件
        try {
            Path outputPath = Path.of(sessionTask.outputFile());
            Files.createDirectories(outputPath.getParent());
            Files.writeString(outputPath,
                "[s13 stub] Task type '" + sessionTask.type().getTypeString()
                + "' not yet fully implemented — will be available in s14+");
        } catch (IOException e) {
            log.warn("BackgroundTaskRunner: failed to write stub output for task {}: {}", sessionTask.id(), e.getMessage());
        }

        BackgroundTask completed = sessionTask
            .withStatus(BackgroundTaskStatus.COMPLETED)
            .withEndTime(System.currentTimeMillis())
            .withNotified();
        tasks.put(sessionTask.id(), completed);
        frameworkService.updateTaskState(sessionTask.id(), completed);

        String xml = TaskNotificationBuilder.buildEnqueueShellNotification(completed, 0);
        // [OD-D8 收窄定案] spawnStub 覆盖非 LOCAL_BASH 占位类型（doc: 其余 6 种 TaskType），非 bash
        //   完成 → 保持默认 LATER（对齐 CC 非 bash 默认 later）；仅真 bash 五路径（spawn 完成/失败、
        //   markKilled、completeForegroundBackgroundedTask 完成/失败）改 NEXT。当前 spawnStub 无调用方
        //   （s14+ 各 TaskType 实际执行器落地前为死代码），收窄不扩大行为面。
        notificationQueue.enqueuePendingNotification(
            new NotificationQueue.QueueItem(xml, "task-notification",
                null,
                // [coordinator-align] agentId 归属：stub 任务同样可能由子代理发起（task 由调用方构造，
                //   agentId 透传保留）。当前无调用方（死代码），但归属算式必须与其它终态路径同形，
                //   否则 s14+ 落地执行器时这里就是下一个「通知错投主代理」的破口。
                completed.agentId() != null ? completed.agentId().toString() : null,
                null, false, null, false, null, completed.sessionId()));

        emitTerminatedSdk(completed);

        log.info("BackgroundTaskRunner: stub task {} ({}) completed", sessionTask.id(), sessionTask.type().getTypeString());
    }

    /**
     * 读取任务输出文件内容 — 对齐 CC 读取 outputFile
     *
     * @return 输出文件内容, 若文件不存在则返回提示消息
     */
    /**
     * 输出读取的任务解析 · 本地 {@code tasks} map 优先，未命中回退统一 store
     * （{@link TaskFrameworkService}）。
     *
     * <p><b>WHY（monitor-rework DEC-4）</b>: MonitorMcpTaskRunner.registerTask 把 MONITOR_MCP
     * 任务注册到 TaskFrameworkService.store（framework.ts:77-117 registerTask 语义），不在本 runner
     * 本地 map。CC 的 {@code state.tasks} 是单一异质 map（bash + monitor_mcp + agent 同 map），
     * TaskOutputTool 经 getOutput 天然可读 monitor 任务；Java 拆分两处存储 → getOutput/readTaskOutput
     * 只查本地 map 会让 TaskOutput 对 monitor 任务返回 found=false（DEC-4「模型经 TaskOutput 读
     * outputFile」断裂）。此回退对齐 CC 单一 map 语义。
     *
     * <p><b>公开入口（Bug B）</b>：跨模块按 taskId 查任务的公共方法 ——
     * SubagentController.getTranscript 以前端 taskId 查本 map 取 {@code task.agentId()}
     * （子代理 UUID）→ {@link com.nexusai.application.agent.subagent.AgentContext#unpackAgentId}
     * 还原 a+16hex 找 transcript。registerAsyncAgent / registerAgentForeground 均本地 + store
     * 双写（BackgroundTaskRunner.java:639/704 + frameworkService.registerTask），本方法两处均覆盖。
     *
     * @param taskId 任务 id
     * @return 任务（本地 map 或统一 store）；均无 → null
     */
    public BackgroundTask resolveOutputTask(String taskId) {
        BackgroundTask local = tasks.get(taskId);
        if (local != null) {
            return local;
        }
        if (frameworkService != null) {
            return frameworkService.getTask(taskId).orElse(null);
        }
        return null;
    }

    public String readTaskOutput(String taskId) {
        BackgroundTask task = resolveOutputTask(taskId);
        if (task == null) {
            return "Task not found: " + taskId;
        }
        try {
            Path path = Path.of(task.outputFile());
            if (Files.exists(path)) {
                return Files.readString(path);
            }
            return "Output file not yet available for task: " + taskId;
        } catch (IOException e) {
            log.warn("BackgroundTaskRunner: failed to read output for task {}: {}", taskId, e.getMessage());
            return "Failed to read output for task: " + taskId;
        }
    }

    /**
     * 登记一个「外部执行器持有资源」的任务（Monitor 命令 / WebSocket 模式）。
     *
     * <p>任务同时进入本地 {@code tasks}（TaskStop 的 validateInput 依赖它查得到）与
     * framework 统一 store（前端任务面板可见）。停止动作由调用方提供的 {@code stopper}
     * 负责（杀进程 / 关连接），{@link #stopTask} 优先调用它。
     *
     * @param task    任务快照（type=LOCAL_BASH，status=RUNNING）
     * @param stopper 停止动作（可 null = 不可停）
     */
    public void registerExternalTask(BackgroundTask task, Runnable stopper) {
        if (task == null || task.id() == null || task.id().isBlank()) {
            throw new IllegalArgumentException("registerExternalTask 需要非空 task.id");
        }
        tasks.put(task.id(), task);
        if (stopper != null) {
            externalStoppers.put(task.id(), stopper);
        }
        frameworkService.registerTask(task);
        log.info("BackgroundTaskRunner: external task {} registered (type={}, stopper={})",
            task.id(), task.type().getTypeString(), stopper != null);
    }

    /** 外部任务结束/被停止后摘除停止钩子（任务快照保留，供 TaskOutput 读取）。 */
    public void unregisterExternalTask(String taskId) {
        if (taskId != null) {
            externalStoppers.remove(taskId);
        }
    }

    /** 外部任务资源就绪后补登停止钩子（不重复 registerTask / SDK task_started）。 */
    public void setExternalStopper(String taskId, Runnable stopper) {
        if (taskId != null && stopper != null) {
            externalStoppers.put(taskId, stopper);
        }
    }

    /**
     * 取消后台任务 — 对齐 CC killShellTasks
     *
     * <p>s13-p2: 先标记 KILLED → 杀子进程 (destroyForcibly + waitFor) → future.cancel
     * <br>优雅降级: waitFor 超时不抛异常, 已退出进程跳过 destroyForcibly
     */
    public boolean cancel(String taskId) {
        Future<?> future = runningTasks.remove(taskId);
        if (future != null) {
            // s13-p2: 先标记 KILLED (防止竞态 — killProcess 后 executor 线程可能立即返回)
            markKilled(taskId);

            // s13-p2: CC killTask → shellCommand.kill() → destroyForcibly + waitFor
            LocalBashTaskRunner runner = runnerMap.remove(taskId);
            if (runner != null) {
                if (runner.isProcessAlive()) {
                    runner.killProcess();
                    if (log.isDebugEnabled()) {
                        log.debug("BackgroundTaskRunner: subprocess killed for task {}", taskId);
                    }
                } else if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner: subprocess already exited for task {}", taskId);
                }
            }

            boolean cancelled = future.cancel(true);
            log.info("BackgroundTaskRunner: task {} cancelled={}", taskId, cancelled);
            return cancelled;
        }
        // 任务不在 runningTasks 中 — 可能已完成或不存在
        // Phase 3: 若 task 在 tasks 中且 RUNNING (async agent 场景), 也尝试 markKilled
        BackgroundTask task = tasks.get(taskId);
        if (task != null && task.status() == BackgroundTaskStatus.RUNNING) {
            markKilled(taskId);
            // G1-2: 前台 bash 任务（registerForeground）不经 executor.submit → 不在 runningTasks，
            //   但仍持有 runner（runnerMap）→ 杀子进程（对齐 CC killTask → shellCommand.kill()，
            //   killShellTasks.ts:16-46）。原实现漏杀 → 前台转后台后 cancel 只标 KILLED 不杀进程，
            //   子进程成孤儿。runner 不在 runnerMap（async agent / 其他类型）→ 跳过。
            LocalBashTaskRunner runner = runnerMap.get(taskId);
            if (runner != null && runner.isProcessAlive()) {
                runner.killProcess();
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner: foreground subprocess killed for task {}", taskId);
                }
            }
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner: task {} (async, no Future) marked KILLED", taskId);
            }
            return true;
        }
        if (log.isDebugEnabled()) {
            log.debug("BackgroundTaskRunner: cancel task {} not found in runningTasks", taskId);
        }
        return false;
    }

    /**
     * Phase 3: 标记 task 为 KILLED + 入队通知 (供 cancel/killShellTasksForAgent 复用).
     * 提取自原 cancel 方法以支持 async agent task (无 Future 场景).
     */
    private void markKilled(String taskId) {
        BackgroundTask task = tasks.get(taskId);
        if (task == null) return;
        BackgroundTask killed = task
            .withStatus(BackgroundTaskStatus.KILLED)
            .withEndTime(System.currentTimeMillis())
            .withNotified();
        tasks.put(taskId, killed);
        frameworkService.updateTaskState(taskId, killed);

        String xml = TaskNotificationBuilder.buildEnqueueShellNotification(killed, -1);
        // [OD-D8] kill 终态同 NEXT（CC LocalShellTask.tsx:166-171 completed/failed/killed 同 priority）
        notificationQueue.enqueuePendingNotification(
            new NotificationQueue.QueueItem(xml, "task-notification",
                NotificationQueue.Priority.NEXT,
                // [coordinator-align] agentId 归属：markKilled 由 cancel/killShellTasksForAgent 复用，
                //   被杀任务可能是子代理的（agentId 非 null）→ 终止通知须回归属代理；主会话任务 → null。
                killed.agentId() != null ? killed.agentId().toString() : null,
                null, false, null, false, null, killed.sessionId()));

        emitTerminatedSdk(killed);
    }

    /** 获取任务当前状态 */
    public Optional<BackgroundTask> getTask(String taskId) {
        return Optional.ofNullable(tasks.get(taskId));
    }

    /**
     * [B3] 查任务：本地 tasks ∪ 统一 store（framework）。
     *
     * <p><b>WHY</b>：{@code TaskStopTool.validateInput} 旧实现只查本地 {@link #getTask}，而
     * teammate / monitor / 主会话后台化等任务只注册在 {@link TaskFrameworkService} ⇒ 对它们
     * 「No task found with ID」误报（CC 的 appState.tasks 是同一张表，不存在这个分叉）。
     * 本方法是 validateInput 的统一读口；{@link #stopTask} 的分发顺序保持不动。
     */
    public Optional<BackgroundTask> findTask(String taskId) {
        if (taskId == null) {
            return Optional.empty();
        }
        BackgroundTask local = tasks.get(taskId);
        if (local != null) {
            return Optional.of(local);
        }
        return frameworkService != null ? frameworkService.getTask(taskId) : Optional.empty();
    }

    /** 获取所有已注册任务 */
    public List<BackgroundTask> listTasks() {
        return new ArrayList<>(tasks.values());
    }

    /**
     * [bg-wait-hint] 该会话是否有仍在运行(RUNNING)的后台任务（本地 runner 管辖：spawn / 前台转后台）。
     * 供主循环 Layer-1「后台任务运行中→提示勿轮询、等完成通知」注入判定。
     *
     * @param sessionId 会话 short id
     * @return true = 存在本会话 RUNNING 后台任务
     */
    public boolean hasRunningTaskForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        for (BackgroundTask t : tasks.values()) {
            if (t != null && t.status() == BackgroundTaskStatus.RUNNING
                    && sessionId.equals(t.sessionId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 全部类型任务全量（本地 tasks ∪ TaskFrameworkService.store，按 id 去重）。
     *
     * <p>用户拍板「全部类型」（#138 前端异步任务清单）——monitor_mcp / in_process_teammate /
     * dream 任务不经 {@link #spawn}，仅存统一 store（MonitorMcpTaskRunner /
     * InProcessTeammateTaskRegistry / DreamTaskRegistry registerTask → store），本地 map 查不到；
     * REMOTE_AGENT 独立 remoteTasks map 权威（RemoteAgentTaskService.findTask），不入本合并。
     * runner 先 put、framework 后 put：双写类型两处同值，去重后任一皆可（LinkedHashMap 保序）。
     *
     * @return 合并去重后的全部后台任务（本地 + store），供统一清单 / stop-all 消费
     */
    public List<BackgroundTask> listAllTasks() {
        List<BackgroundTask> storeTasks = frameworkService != null ? frameworkService.listAll() : List.of();
        Map<String, BackgroundTask> merged = new LinkedHashMap<>();
        for (BackgroundTask t : tasks.values()) {
            merged.put(t.id(), t);
        }
        for (BackgroundTask t : storeTasks) {
            merged.put(t.id(), t);
        }
        if (log.isDebugEnabled()) {
            log.debug("BackgroundTaskRunner.listAllTasks: 本地 {} + store {} → 合并 {} 个任务（全部类型）",
                tasks.size(), storeTasks.size(), merged.size());
        }
        return new ArrayList<>(merged.values());
    }

    /** 停止后台任务运行器 */
    public void shutdown() {
        executor.shutdownNow();
        log.info("BackgroundTaskRunner: shutdown");
    }

    // ════════════════════════════════════════════════════════════════════
    // Phase 3: owner-scoped 批 kill + async agent 归属
    // 对齐 CC AgentTool.tsx:686-764 + killShellTasks.ts:53-76 +
    //            LocalAgentTask.tsx:197-262
    // ════════════════════════════════════════════════════════════════════


    /**
     * 任务输出目录 · 对齐 CC getTaskOutputDir（diskOutput.ts:50-55
     * {@code join(getProjectTempDir(), getSessionId(), 'tasks')}）。
     *
     * <p><b>方案B 五层对齐 CC 真源形态</b>（推翻 A-7 简化根 {@code nexusai-sessions}，单轨无兼容层）：
     * <pre>
     * getTaskOutputDir()  = join(getProjectTempDir(), getSessionId(), 'tasks')                 // diskOutput.ts:50-55
     * getProjectTempDir() = join(getClaudeTempDir(), sanitizePath(getOriginalCwd())) + sep     // filesystem.ts:376-378
     * getClaudeTempDir()  = join(tmpdir, getClaudeTempDirName()) + sep                          // filesystem.ts:331-347
     * </pre>
     * Java 五层映射（per-user 层品牌名 = {appName} 自有，经 {@link NexusaiPaths#getAppTempDir()} 单出口）：
     * <pre>
     * {tmpRoot}/{appName}[-{uid}]/{sanitizePath(originalCwd)}/{sessionId}/tasks
     *   ①tmp根        ②per-user                ③per-project         ④per-session   ⑤tasks
     * </pre>
     * <ol>
     *   <li><b>① tmpRoot</b> = {@link NexusaiPaths#getAppTempDir()} 内 base（env CLAUDE_CODE_TMPDIR
     *       → Windows java.io.tmpdir / Unix /tmp，realpath 后缓存）</li>
     *   <li><b>② per-user</b> = {@link NexusaiPaths#getAppTempDirName()}（CC getClaudeTempDirName
     *       filesystem.ts:307-315 结构：Windows→{appName}，Unix→{appName}-{uid数字}）</li>
     *   <li><b>③ per-project</b> = {@link CwdResolution#getOriginalCwdLayer(String)} 的 CC
     *       sanitizePath（sessionStoragePortable.ts:311-319，非字母数字→'-'；filesystem.ts:376
     *       {@code sanitizePath(getOriginalCwd())}）—— 不同项目 originalCwd → 不同输出目录</li>
     *   <li><b>④ per-session</b> = 显式入参 {@code sessionId}（防并发会话 clobber）</li>
     *   <li><b>⑤ tasks</b> 子目录 + taskOutputPath 追加 {@code .output} 扩展名（现有）</li>
     * </ol>
     *
     * <p>WHY（规则九）：CC 唯一 diskOutput 机制（C 探查 grep 全仓实证 13 类写方/读方全走
     * getTaskOutputPath，无第二个根）；per-user 层防多用户共享 /tmp 权限冲突（filesystem.ts:311-314），
     * per-project 层按 originalCwd 分项目（filesystem.ts:376-378），per-session 层防并发会话 clobber
     * （diskOutput.ts:38-41）。读方（TaskOutputTool / taskOutputFile 存储字段）存的是完整路径，自动跟随。
     * 旧 A-7 简化根 {@code {tmpdir}/nexusai-sessions} 已删除（无兼容层/双轨）。
     *
     * <p><b>[批 3b-D7] 会话态显式入参（用户裁定）</b>：本方法此前经 {@code resolveSessionId()}
     * 读 裸 MDC 的 {@code sessionId()}（MDC）→ sysprop → {@code "unknown"}。三源全部删除：
     * <ul>
     *   <li>MDC 是 ThreadLocal —— 本方法的调用点分布在 tool-exec 池线程 / {@code bg-task-worker}
     *       后台线程 / 轮询定时器线程，派生线程上恒 null（或残留别会话 id），CC
     *       {@code diskOutput.ts:50-55} 的 {@code getSessionId()}(=STATE 进程单例) 在 Java 多会话
     *       下<b>没有对应物</b>；</li>
     *   <li>sysprop 是全局单值 —— 多会话下不同会话会撞同一目录；</li>
     *   <li>{@code "unknown"} 是伪造会话 id —— 输出落进无人认领的桶。</li>
     * </ul>
     * 正确来源 = <b>发起方</b>（AI 工具调用 / 子代理 / teammate / workflow bundle）在派发那一刻
     * 手上就有的 {@code ToolUseContext.sessionId()}，经各注册入口（register… / spawn）显式透传。
     *
     * @param sessionId 创建该任务的会话 id（<b>显式</b>；null/blank → 抛，缺值 fail-loud：
     *                  任务产物必须归属某个会话目录，不编造兜底值）
     * @return 任务输出目录绝对路径（不含 taskId 文件名）
     * @throws IllegalArgumentException sessionId 缺失
     */
    public static String taskOutputDir(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException(
                "taskOutputDir 需要显式 sessionId（批 3b-D7：MDC/sysprop/\"unknown\" 三源兜底已删）");
        }
        String sanitizedCwd = AutoMemPaths.sanitizePath(CwdResolution.getOriginalCwdLayer(sessionId));
        return Paths.get(NexusaiPaths.getAppTempDir(), sanitizedCwd, sessionId, "tasks").toString();
    }

    /**
     * 任务输出文件路径 · 对齐 CC getTaskOutputPath（diskOutput.ts:72-74
     * {@code join(getTaskOutputDir(), \`${taskId}.output\`)}）。
     *
     * <p>产出 {@code {tmpRoot}/{appName}[-{uid}]/{sanitizePath(originalCwd)}/{sessionId}/tasks/{taskId}.output}
     * （方案B 五层，见 {@link #taskOutputDir(String)}）。
     *
     * @param sessionId 创建该任务的会话 id（<b>显式</b>；见 {@link #taskOutputDir(String)}）
     * @param taskId    任务 id（local_agent = agentId.toString()，CC 合一）
     * @return 输出文件绝对路径
     */
    public static String taskOutputPath(String sessionId, String taskId) {
        return Paths.get(taskOutputDir(sessionId), taskId + ".output").toString();
    }

    /**
     * Phase 3: 注册 async agent task · 对齐 CC registerAsyncAgent (AgentTool.tsx:686-764)
     *
     * <p>CC 语义: taskId === agentId (合一), task.type=LOCAL_AGENT,
     * task.isBackgrounded=true (async spawn 一律后台).
     *
     * <p>这里只做 task 注册 + 入 store, 实际执行交给 caller 提供的 Future
     * (Phase 3.5+ 接入 SubagentExecutor 真实执行流).
     *
     * <p><b>OPD-TP-21</b>: 创建并保存 task-scoped AbortController · 对齐 CC registerAsyncAgent
     * (LocalAgentTask.tsx:486-495):
     * <ul>
     *   <li>{@code parentAbortController} 非 null → {@code parent.createChild()}（CC :488
     *       createChildAbortController — 父 abort 级联到子，如 in-process teammate 场景）</li>
     *   <li>{@code null} → 独立 unlinked controller（CC :489 createAbortController()；async
     *       子 agent 独立运行，CC runAgent.ts:526 isAsync ? new AbortController()）</li>
     * </ul>
     * 保存于 {@link #taskAbortControllers}，kill 时 {@link #killAsyncAgent} 经 {@code abort()}
     * 直接中断 worker（对齐 CC LocalAgentTask.tsx:288 task.abortController?.abort()）。
     *
     * <p><b>A-7 outputFile</b>：对齐 CC 分层格式 {@code taskOutputPath(sessionId, agentId)}（CC
     * LocalAgentTask.tsx:488 createTaskStateBase → Task.ts:121 outputFile: getTaskOutputPath(id)；
     * 旧平铺 {@code /tmp/agent-{taskId}.out} 已删除）。
     *
     * @param agentId              sub-agent UUID (CC 合一 taskId)
     * @param description          人类可读描述 (CC AgentTask.description)
     * @param prompt               agent prompt
     * @param selectedAgentType    Agent 类型名 (general-purpose, statusline-setup, etc.)
     * @param parentAbortController 父 agent 的 AbortController (可为 null → 独立 unlinked)
     * @param createSessionId      创建此子代理任务的会话 sessionId（Phase 4 cron-notify：由
     *                             SubagentTool 从 {@code mainLoop.getCurrentToolUseContext().sessionId()}
     *                             透传——父循环 TUC 承载用户会话，<b>不可读 MDC</b>，tool-exec 池线程
     *                             无 MDC）；null = 回落全局。
     * @return 已注册的 BackgroundTask
     */
    /**
     * [Fix-Recovery-Finalizer] 原子返回本次 async agent 注册的 {@code (BackgroundTask, AbortController)} 句柄，
     * 消除注册后再按裸 taskId 二次查表取 controller 的 TOCTOU 窗口。
     */
    public record AsyncAgentRegistration(BackgroundTask task, AbortController abortController) {}

    public BackgroundTask registerAsyncAgent(
            String agentId, String description, String prompt,
            String selectedAgentType, @Nullable AbortController parentAbortController,
            String createSessionId) {
        return registerAsyncAgentOwned(
            agentId, description, prompt, selectedAgentType, parentAbortController, createSessionId
        ).task();
    }

    /**
     * [Fix-Recovery-Finalizer] 注册 async agent 并原子返回本次代际的 {@link AsyncAgentRegistration} 句柄。
     */
    public AsyncAgentRegistration registerAsyncAgentOwned(
            String agentId, String description, String prompt,
            String selectedAgentType, @Nullable AbortController parentAbortController,
            String createSessionId) {
        if (agentId == null) {
            throw new IllegalArgumentException("agentId 不能为 null");
        }
        // CC 语义: taskId === agentId (LocalAgentTask.tsx:197-262)
        String taskId = agentId;
        // 方案B: outputFile 对齐 CC 五层 {tmpRoot}/{appName}[-{uid}]/{sanitizePath(originalCwd)}/{sessionId}/tasks/{taskId}.output
        //   （CC LocalAgentTask.tsx:488 createTaskStateBase → Task.ts:121 getTaskOutputPath）
        String outputFile = taskOutputPath(createSessionId, taskId);
        // [2026-10-21 对齐 CC LocalAgentTask.tsx:540/:608] output **软链到该 agent 的 transcript**：
        //   CC/CCB 双方核实——注册时 initTaskOutputAsSymlink，之后全程不往 output 写内容，
        //   主代理 Read output 等于读完整执行记录。失败自动回退空文件，不阻断注册。
        try {
            Path sessionDir = com.nexusai.application.agent.tool.SessionStorage.sessionProjectDir(createSessionId);
            Path transcriptTarget = com.nexusai.application.agent.subagent.AgentTranscript
                .getTranscriptPath(sessionDir, createSessionId, taskId);
            outputFile = TaskOutputSymlink.initTaskOutputAsSymlink(
                taskId, Paths.get(taskOutputDir(createSessionId)), transcriptTarget);
        } catch (Exception e) {
            log.warn("子代理 output symlink 初始化失败（保留普通路径）: taskId={} err={}", taskId, e.getMessage());
        }
        // Phase 4 (cron-notify): 透传创建会话 sessionId（SubagentTool 从父循环 TUC 提取，
        // 与 spawn 同源）——终态通知（transitionToTerminal/enqueueAgentNotification/killAsyncAgent）
        // 在 worker 线程执行，MDC 已丢，须注册时透传存在 task 上。
        BackgroundTask task = new BackgroundTask(
            taskId, TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
            description != null ? description : selectedAgentType,
            null,
            System.currentTimeMillis(),
            null, null,
            outputFile, 0L, false,
            agentId,        // agentId
            true,           // isBackgrounded (async 一律后台)
            createSessionId,// Phase 4: 创建会话 sessionId（通知注入创建会话回合）
            null, null,
            prompt,         // [IMP-G] G25① CC TaskOutput.prompt 跟踪（local_agent spawn prompt）
            null,           // result（G25①）
            null,           // worktreePath（FORK-02，注册时未知，由 SubagentExecutor Step 21.0 登记）
            null            // worktreeBranch（FORK-02）
        );
        // OPD-TP-21: task-scoped AbortController（父非 null → child 级联；null → 独立 unlinked）。
        // 对齐 CC LocalAgentTask.tsx:486-489 决策 + CC runAgent.ts:526 async 独立控制器。
        AbortController taskAbort = parentAbortController != null
            ? parentAbortController.createChild()
            : new AbortController();
        synchronized (localAgentLockFor(taskId)) {
            tasks.put(taskId, task);
            taskAbortControllers.put(taskId, taskAbort);
            if (frameworkService != null) {
                frameworkService.registerTask(task);
            }
        }
        log.info("BackgroundTaskRunner: async agent registered taskId={} type={} abortController={}",
            taskId, selectedAgentType, taskAbort);
        return new AsyncAgentRegistration(task, taskAbort);
    }

    /**
     * [Fix-Recovery-Finalizer] 在 {@link #localAgentLockFor(String)} 内原子读取当前属于
     * {@code expectedOwnerSessionId} 的 {@code LOCAL_AGENT} 注册句柄；类型/owner 不匹配或无 controller → null。
     */
    @Nullable
    public AsyncAgentRegistration getOwnedAsyncAgentRegistration(
            String taskId, @Nullable String expectedOwnerSessionId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        synchronized (localAgentLockFor(taskId)) {
            BackgroundTask current = tasks.get(taskId);
            AbortController currentAbort = taskAbortControllers.get(taskId);
            if (current == null
                    || current.type() != TaskType.LOCAL_AGENT
                    || currentAbort == null
                    || !matchesOwnedSession(current.sessionId(), expectedOwnerSessionId)) {
                return null;
            }
            return new AsyncAgentRegistration(current, currentAbort);
        }
    }

    /**
     * [Fix-Recovery-Finalizer] 原子判定 {@code taskId} 当前是否仍由
     * {@code (expectedOwnerSessionId, expectedAbortController)} 持有且处于 {@code RUNNING}。
     */
    public boolean isAsyncAgentOwnedBy(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            BackgroundTask current = tasks.get(taskId);
            AbortController currentAbort = taskAbortControllers.get(taskId);
            return current != null
                && current.type() == TaskType.LOCAL_AGENT
                && current.status() == BackgroundTaskStatus.RUNNING
                && currentAbort == expectedAbortController
                && matchesOwnedSession(current.sessionId(), expectedOwnerSessionId);
        }
    }

    /**
     * [Fix-Recovery-Finalizer] 原子判定 {@code taskId} 当前是否存在任意活跃（RUNNING）{@code LOCAL_AGENT} 注册。
     */
    public boolean hasActiveAsyncAgent(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            BackgroundTask current = tasks.get(taskId);
            return current != null
                && current.type() == TaskType.LOCAL_AGENT
                && current.status() == BackgroundTaskStatus.RUNNING;
        }
    }

    private static boolean matchesOwnedSession(@Nullable String currentSessionId,
                                               @Nullable String expectedOwnerSessionId) {
        boolean currentBlank = currentSessionId == null || currentSessionId.isBlank();
        boolean expectedBlank = expectedOwnerSessionId == null || expectedOwnerSessionId.isBlank();
        if (currentBlank && expectedBlank) {
            return true;
        }
        if (currentBlank || expectedBlank) {
            return false;
        }
        return NotificationQueue.matchesOwnerSession(currentSessionId, expectedOwnerSessionId);
    }

    private void markStopPendingLocked(String taskId,
                                       @Nullable String ownerSessionId,
                                       @Nullable AbortController generationAbort) {
        Object token = generationAbort != null ? generationAbort : LEGACY_STOP_PENDING_TOKEN;
        java.util.IdentityHashMap<Object, String> gens = stopPendingGenerations.computeIfAbsent(
            taskId, k -> new java.util.IdentityHashMap<>());
        gens.put(token, ownerSessionId != null ? ownerSessionId : "");
    }

    private boolean clearStopPendingLocked(String taskId,
                                           @Nullable String expectedOwnerSessionId,
                                           @Nullable AbortController expectedAbortController,
                                           boolean checkOwner) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null) {
            return false;
        }
        java.util.IdentityHashMap<Object, String> gens = stopPendingGenerations.get(taskId);
        if (gens == null || !gens.containsKey(expectedAbortController)) {
            return false;
        }
        if (checkOwner) {
            String storedOwner = gens.get(expectedAbortController);
            if (!matchesOwnedSession(storedOwner, expectedOwnerSessionId)) {
                return false;
            }
        }
        gens.remove(expectedAbortController);
        if (gens.isEmpty()) {
            stopPendingGenerations.remove(taskId, gens);
        }
        return true;
    }

    /**
     * [FORK-02] 登记 task 的保留隔离 worktree · 对齐 CC enqueueAgentNotification worktreePath/
     * worktreeBranch（LocalAgentTask.tsx:198-209 + getWorktreeResult AgentTool.tsx:644-685
     * 保留才返回 {@code {worktreePath, worktreeBranch}}）。
     *
     * <p><b>WHY</b>: fork / isolation=worktree 子代理存活（keepWorktree）或 resume 复用时，
     * 父 Agent 必须从终态通知收到产物路径 —— 否则模型拿到「任务完成」却找不到隔离副本改了什么
     * （FORK-02 模型可见高优先）。CC 在 spawn 层以 cleanupWorktreeIfNeeded 闭包捕获；Java 多会话
     * 服务由 {@link SubagentExecutor} Step 21.0 判定保留后登记到 task，终态通知
     * （{@link #killAsyncAgent} / {@link #transitionToTerminal}）读
     * {@code task.worktreePath()/task.worktreeBranch()} 透传 {@code buildEnqueueAgentNotification}
     * → XML 输出 worktree 段。
     *
     * <p>同步更新 {@code frameworkService}（与 registerAsyncAgent/transitionToTerminal 双写一致），
     * task 查询/resume 亦可见。worktreePath 空 → no-op（无隔离 worktree 场景零行为变化）。
     *
     * @param taskId         task id (= agentId.toString())
     * @param worktreePath   保留 worktree 绝对路径（null/空白 → no-op）
     * @param worktreeBranch worktree 分支（可空）
     * @return 更新后的 task（task 不存在 → null）
     */
    public BackgroundTask registerTaskWorktree(String taskId, @Nullable String worktreePath,
                                               @Nullable String worktreeBranch) {
        if (taskId == null || worktreePath == null || worktreePath.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.registerTaskWorktree: task={} worktree 信息为空, 跳过",
                    taskId);
            }
            return null;
        }
        AtomicReference<BackgroundTask> ref = new AtomicReference<>();
        tasks.computeIfPresent(taskId, (k, current) -> {
            BackgroundTask updated = current.withWorktree(worktreePath, worktreeBranch);
            ref.set(updated);
            return updated;
        });
        BackgroundTask updated = ref.get();
        if (updated == null) {
            log.warn("BackgroundTaskRunner.registerTaskWorktree: task {} 不存在, worktree 未登记 "
                + "(worktreePath={})", taskId, worktreePath);
            return null;
        }
        frameworkService.updateTaskState(taskId, updated);
        log.info("BackgroundTaskRunner: task {} 登记保留 worktree={} branch={}",
            taskId, worktreePath, worktreeBranch);
        return updated;
    }

    /**
     * [RF-2 ②] 注册前台子代理任务 · 对齐 CC registerAgentForeground
     * （LocalAgentTask.tsx:526-614）。
     *
     * <p>CC 语义：sync 子代理在 query loop 启动前注册为「前台任务」（{@code isBackgrounded: false}），
     * 以便随时被 backgroundAll 后台化（LocalAgentTask.tsx:565 注释「Not yet backgrounded - running
     * in foreground」）。注册返回 {@code taskId = agentId}（合一），CC AgentTool.tsx:828-843 用其
     * 作为 {@code summaryTaskId = foregroundTaskId} 守卫 sync 摘要门（AgentTool.tsx:852
     * {@code summaryTaskId && sdk}）。对比 {@link #registerAsyncAgent}（isBackgrounded=true 恒后台），
     * 本方法 isBackgrounded=false。
     *
     * <p>Java 端子代理 agentId 在 {@code executeStreaming} Step 5（createSubagentContext）内生成，
     * 故本方法由 executor 内部在 agentId 已知后调用（非 SubagentTool 层），taskId=agentId 合一不变。
     *
     * @param agentId           子代理 UUID（CC 合一 taskId）
     * @param description       任务描述（CC AgentTask.description / prompt）
     * @param prompt            agent prompt（CC LocalAgentTask.tsx:119）
     * @param selectedAgentType Agent 类型名（general-purpose 等）
     * @param createSessionId   创建此子代理任务的会话 sessionId（Phase 4 cron-notify：由
     *                          SubagentExecutor 从 {@code executeStreaming} 的
     *                          {@code agentTuc.sessionId()}（父继承会话）透传；<b>不可读 MDC</b>，
     *                          tool-exec 池线程无 MDC）；null = 回落全局。
     * @return 已注册的前台 BackgroundTask（isBackgrounded=false）
     */
    public BackgroundTask registerAgentForeground(
            String agentId, String description, String prompt, String selectedAgentType,
            String createSessionId) {
        if (agentId == null) {
            throw new IllegalArgumentException("agentId 不能为 null");
        }
        // CC 语义: taskId === agentId（LocalAgentTask.tsx:132/406）
        String taskId = agentId;
        // A-7: outputFile 对齐 CC 分层格式（CC LocalAgentTask.tsx:553 createTaskStateBase
        //   → Task.ts:121 outputFile: getTaskOutputPath(id)）
        String outputFile = taskOutputPath(createSessionId, taskId);
        // Phase 4 (cron-notify): 透传创建会话 sessionId（SubagentExecutor 从 executeStreaming
        // 的 agentTuc.sessionId() 提取）——若随后被 backgroundAgentTask 后台化，完成通知须注入
        // 创建会话回合。
        BackgroundTask task = new BackgroundTask(
            taskId, TaskType.LOCAL_AGENT, BackgroundTaskStatus.RUNNING,
            description != null ? description : selectedAgentType,
            null,
            System.currentTimeMillis(),
            null, null,
            outputFile, 0L, false,
            agentId,        // agentId
            false,          // isBackgrounded=false（前台，CC LocalAgentTask.tsx:565）
            createSessionId,// Phase 4: 创建会话 sessionId（通知注入创建会话回合）
            null, null,
            prompt,         // [IMP-G] G25① CC TaskOutput.prompt 跟踪（local_agent spawn prompt）
            null,           // result（G25①）
            null,           // worktreePath（FORK-02，注册时未知，由 SubagentExecutor Step 21.0 登记）
            null            // worktreeBranch（FORK-02）
        );
        tasks.put(taskId, task);
        frameworkService.registerTask(task);
        log.info("BackgroundTaskRunner: 前台子代理任务已注册 taskId={} type={} isBackgrounded=false (RF-2 registerAgentForeground)",
            taskId, selectedAgentType);
        return task;
    }

    /**
     * [RF-2 ③] 后台化指定前台子代理任务 · 对齐 CC backgroundAgentTask
     * （LocalAgentTask.tsx:620-652）。
     *
     * <p>CC 语义：{@code isLocalAgentTask(task) && !task.isBackgrounded} 守卫 → 置
     * {@code isBackgrounded: true}（:628-643）。仅前台任务可后台化，幂等（已后台化/不存在 → false）。
     *
     * @param taskId 任务 id（= agentId.toString()）
     * @return true 成功后台化；false 任务不存在 / 非前台 / 已后台化
     */
    public boolean backgroundAgentTask(String taskId) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null || current.type() != TaskType.LOCAL_AGENT) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.backgroundAgentTask: task {} 不存在或非 local_agent", taskId);
            }
            return false;
        }
        if (current.isBackgrounded()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.backgroundAgentTask: task {} 已后台化, 跳过", taskId);
            }
            return false;
        }
        BackgroundTask backgrounded = current.withIsBackgrounded(true);
        tasks.put(taskId, backgrounded);
        frameworkService.updateTaskState(taskId, backgrounded);
        log.info("BackgroundTaskRunner.backgroundAgentTask: task {} 已后台化 (RF-2 backgroundAgentTask)", taskId);
        return true;
    }

    /**
     * [RF-2 ③] 后台化所有前台子代理任务 · 对齐 CC backgroundAll
     * （LocalShellTask.tsx:390-410）。
     *
     * <p>CC 语义（LocalShellTask.tsx:402-409）：遍历 {@code state.tasks}，对
     * {@code isLocalAgentTask(task) && !task.isBackgrounded} 的前台 agent 任务逐个调
     * {@code backgroundAgentTask}。Java 端仅代理 local_agent 前台任务（bash 前台任务走
     * LocalShellTask.backgroundTask 等价，不属本方法职责，对齐 CC :394-400 与 :402-409 分流）。
     *
     * @return 实际后台化的任务数
     */
    public int backgroundAll() {
        int count = 0;
        List<String> foreground = new ArrayList<>();
        for (BackgroundTask task : tasks.values()) {
            if (task.type() == TaskType.LOCAL_AGENT && !task.isBackgrounded()) {
                foreground.add(task.id());
            }
        }
        for (String taskId : foreground) {
            if (backgroundAgentTask(taskId)) {
                count++;
            }
        }
        log.info("BackgroundTaskRunner.backgroundAll: 后台化 {} 个前台子代理任务 (RF-2)", count);
        return count;
    }

    /**
     * [RF-2 ②] 注销前台子代理任务（未后台化直接完成）· 对齐 CC unregisterAgentForeground
     * （LocalAgentTask.tsx:657-682）。
     *
     * <p>CC 语义：删 {@code backgroundSignalResolvers} 项 → 仅当 {@code isLocalAgentTask(task) &&
     * !task.isBackgrounded}（前台未后台化）才从 {@code state.tasks} 移除（:664-678）。后台化任务
     * 不在此注销（由 async 生命周期 completeAsyncAgent 收尾）。
     *
     * @param taskId 任务 id
     * @return true 实际注销（前台任务）；false 不存在 / 已后台化
     */
    public boolean unregisterAgentForeground(String taskId) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null) {
            return false;
        }
        if (current.isBackgrounded()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.unregisterAgentForeground: task {} 已后台化, 不注销", taskId);
            }
            return false;
        }
        tasks.remove(taskId);
        // CC unregisterAgentForeground 从 state.tasks 裸移除（LocalAgentTask.tsx:664-678）；
        //   Java 双 store（runner.tasks + frameworkService.store）须同步移除，避免 store 滞留 RUNNING。
        frameworkService.removeTask(taskId);
        log.info("BackgroundTaskRunner.unregisterAgentForeground: task {} 前台任务已注销 (RF-2)", taskId);
        return true;
    }

    // ════════════════════════════════════════════════════════════════════
    // G1-2: 前台 bash 任务就地转后台（对齐 CC LocalShellTask.tsx:259-287 registerForeground /
    //   :420-474 backgroundExistingForegroundTask / :491-514 unregisterForeground）
    // ════════════════════════════════════════════════════════════════════

    /**
     * G1-2: 注册前台 bash 任务 · 对齐 CC registerForeground（LocalShellTask.tsx:259-287）。
     *
     * <p>CC 语义：bash 命令运行到 BackgroundHint 阈值后先经本方法登记为前台任务
     * （{@code isBackgrounded: false}，:281），供后续 auto-background / Ctrl+B
     * {@link #backgroundExistingForegroundTask} 就地转后台。仅登记不 spawn（进程由 BashTool
     * G5 侧线程经 {@code LocalBashTaskRunner.execute()} 运行），task 入本地 {@link #tasks} +
     * {@link TaskFrameworkService} store（对齐 CC registerTask → state.tasks，framework.ts:77-117），
     * runner 引用存 {@link #runnerMap}（cancel 复用同一 runner 杀进程）。
     *
     * @param task   前台 bash 任务（isBackgrounded 必须为 false；调用方构造时置）
     * @param runner 承载该前台命令的 LocalBashTaskRunner
     * @return taskId
     */
    public String registerForeground(BackgroundTask task, LocalBashTaskRunner runner) {
        if (task == null) {
            throw new IllegalArgumentException("task 不能为 null");
        }
        if (runner == null) {
            throw new IllegalArgumentException("runner 不能为 null");
        }
        tasks.put(task.id(), task);
        frameworkService.registerTask(task);
        runnerMap.put(task.id(), runner);
        log.info("BackgroundTaskRunner.registerForeground: 前台 bash 任务已登记 taskId={} (G1-2, LocalShellTask.tsx:259-287)",
            task.id());
        return task.id();
    }

    /**
     * G1-2: 前台任务就地转后台 · 对齐 CC backgroundExistingForegroundTask
     * （LocalShellTask.tsx:420-474）。
     *
     * <p>CC 语义：auto-background 定时器触发时，已 registerForeground 的任务<b>就地转后台</b>——
     * <b>不重新 spawn / 不重新 registerTask</b>（防重复 {@code task_started} SDK 事件 + cleanup
     * 回调泄漏，:414-418 注释），仅 {@code shellCommand.background(taskId)} + 翻转
     * {@code isBackgrounded: true}（:421-441），随后启动 StallWatchdog（:442）+ 挂完成 handler
     * （:445-472，进程结束后推进终态 + 通知 + evict）。
     *
     * <p>Java 等价：guard（local_bash 且前台且进程仍存活，对齐 CC :421 的
     * {@code shellCommand.background} status==='running' 守卫）→ 翻转 isBackgrounded=true
     * （本地 + store 双写）→ 启动 {@link StallWatchdog} → executor 提交完成 watcher
     * （{@link LocalBashTaskRunner#awaitCompletion()} 等待前台进程结束 → 终态 + 通知）。不重复
     * {@code frameworkService.registerTask}（无 task_started；该方法声明在 TaskFrameworkService，非本类）。
     *
     * @param taskId 前台 bash 任务 id（registerForeground 返回值）
     * @return true 成功转后台；false 任务不存在 / 非 local_bash / 已后台化 / 进程已结束
     */
    public boolean backgroundExistingForegroundTask(String taskId) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null || !LocalShellTaskGuards.isLocalShellTask(current) || current.isBackgrounded()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.backgroundExistingForegroundTask: task {} 不存在/非前台/已后台化, 跳过",
                    taskId);
            }
            return false;
        }
        LocalBashTaskRunner runner = runnerMap.get(taskId);
        // 对齐 CC :421 shellCommand.background(taskId) —— 进程已结束（status != 'running'）→ 不可后台化
        if (runner == null || !runner.isProcessAlive()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.backgroundExistingForegroundTask: task {} 进程已结束/无 runner, 不可后台化",
                    taskId);
            }
            return false;
        }
        BackgroundTask backgrounded = current.withIsBackgrounded(true);
        tasks.put(taskId, backgrounded);
        frameworkService.updateTaskState(taskId, backgrounded);

        // 启动 StallWatchdog（前台任务此前无 watchdog）· 对齐 CC :442 startStallWatchdog
        StallWatchdog watchdog = newStallWatchdog(backgrounded);
        watchdog.start();
        foregroundWatchdogs.put(taskId, watchdog);

        // 挂完成 handler · 对齐 CC :445-472 shellCommand.result.then —— 等前台进程自然结束
        //   → 推进终态 + 通知 + 停 watchdog。进程在 G5 BashTool 线程运行，此处仅阻塞等待
        //   runner.awaitCompletion()（CountDownLatch，无竞态读 BashResult）。
        executor.submit(() -> completeForegroundBackgroundedTask(taskId, watchdog));

        log.info("BackgroundTaskRunner.backgroundExistingForegroundTask: task {} 已就地转后台 (G1-2, LocalShellTask.tsx:420-474)",
            taskId);
        return true;
    }

    /**
     * G1-2: 注销前台任务（未转后台直接完成）· 对齐 CC unregisterForeground
     * （LocalShellTask.tsx:491-514）。
     *
     * <p>CC 语义：仅当任务仍为前台（{@code isLocalShellTask && !isBackgrounded}）才从
     * {@code state.tasks} 移除（:496-509），并调 cleanup（:513）。已后台化任务不在此注销
     * （由 async 生命周期完成 watcher 收尾）。
     *
     * @param taskId 前台 bash 任务 id
     * @return true 实际注销（前台任务）；false 不存在 / 已后台化 / 非 local_bash
     */
    public boolean unregisterForeground(String taskId) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null || !LocalShellTaskGuards.isLocalShellTask(current) || current.isBackgrounded()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.unregisterForeground: task {} 不存在/已后台化/非 local_bash, 不注销",
                    taskId);
            }
            return false;
        }
        tasks.remove(taskId);
        // CC unregisterForeground 从 state.tasks 裸移除（LocalShellTask.tsx:496-509）；
        //   Java 双 store 须同步移除，避免 store 滞留 RUNNING。
        frameworkService.removeTask(taskId);
        runnerMap.remove(taskId);
        log.info("BackgroundTaskRunner.unregisterForeground: task {} 前台任务已注销 (G1-2, LocalShellTask.tsx:491-514)",
            taskId);
        return true;
    }

    /**
     * [BUG2-EVENT 同款] 前台 bash 任务完成注销前补发终态事件 · 对齐 spawn 完成 emitTerminatedSdk。
     *
     * <p><b>WHY</b>：前端「子代理运行状况」靠 STOMP 事件流收尾——registerForeground →
     * frameworkService.registerTask 发 task_started（task_type=local_bash）→ 前端 register 身份
     * status='running'（显示"进行中"）；但 unregisterForeground 只 removeTask + removeStore、
     * <b>零终态事件</b> → 前端永远收不到 done/failed/stopped → status 滞留 running，已完成命令
     * 一直显示"进行中"。本方法在注销前把任务推进终态快照 + emitTerminatedSdk（结构化
     * task.notification → 前端 addActivity 收尾移出"进行中"），随后 unregisterForeground 移除
     * store（GET /tasks 不再返回，双通道一致）。
     *
     * <p>调用方（BashTool）在 unregisterForeground 前调用：自然完成 exitCode==0 → COMPLETED 否则
     * FAILED；中断 → KILLED；超时 kill → FAILED。KILLED 守卫由 emitTerminatedSdk 状态映射兜底。
     *
     * @param taskId 前台 bash 任务 id（registerForeground 返回值）
     * @param status 终态（COMPLETED / FAILED / KILLED）
     */
    public void emitForegroundTerminal(String taskId, BackgroundTaskStatus status) {
        if (taskId == null || status == null || !status.isTerminal()) {
            return;
        }
        BackgroundTask current = tasks.get(taskId);
        if (current == null) {
            return;
        }
        BackgroundTask terminal = current
            .withStatus(status)
            .withEndTime(System.currentTimeMillis())
            .withNotified();
        tasks.put(taskId, terminal);
        emitTerminatedSdk(terminal);
        log.info("BackgroundTaskRunner.emitForegroundTerminal: task {} 补发终态事件 status={}（G1-2 前台完成）",
            taskId, status.getStatusString());
    }

    /**
     * 新建已启动的 StallWatchdog · 前台 → 后台任务用（对齐 CC startStallWatchdog，
     * LocalShellTask.tsx:46-104）。stall 时读取输出尾部入队 advisory 通知（对齐 spawn 同款路径）。
     *
     * @param task 后台化后的任务
     * @return 未启动的 StallWatchdog（调用方 start()）
     */
    private StallWatchdog newStallWatchdog(BackgroundTask task) {
        return new StallWatchdog(
            task.id(), task.outputFile(),
            StallWatchdog.CC_STALL_THRESHOLD_MS, StallWatchdog.CC_STALL_CHECK_INTERVAL_MS,
            () -> {
                log.warn("BackgroundTaskRunner: stall detected for backgrounded foreground task {}, enqueuing advisory",
                    task.id());
                String tail = StallWatchdog.readTailForTest(task.outputFile());
                String xml = TaskNotificationBuilder.buildStallNotification(
                    task.id(), task.description(), tail);
                notificationQueue.enqueuePendingNotification(
                    new NotificationQueue.QueueItem(xml, "task-notification",
                        NotificationQueue.Priority.NEXT,
                        // [coordinator-align] agentId 归属：前台→后台化的任务沿用其归属 agentId
                        //   （stall advisory 必须让归属代理看到，否则子代理以为命令还活着）。
                        task.agentId() != null ? task.agentId().toString() : null,
                        null, false, null, false, null,
                        task.sessionId()));
            });
    }

    /**
     * G1-2: 后台化前台任务的完成 watcher · 对齐 CC backgroundExistingForegroundTask 的
     * {@code shellCommand.result.then}（LocalShellTask.tsx:445-472）。
     *
     * <p>阻塞等待 {@link LocalBashTaskRunner#awaitCompletion()}（前台进程结束）→ 读取
     * {@code getLastResult()} → KILLED 守卫短路（对齐 CC :451 wasKilled 守卫）→ 推进终态
     * （completed/failed + exitCode + endTime + notified）→ enqueue shell 通知 + 终态 SDK →
     * finally 停 StallWatchdog（对齐 CC :446 cancelStallWatchdog）。
     */
    private void completeForegroundBackgroundedTask(String taskId, StallWatchdog watchdog) {
        try {
            LocalBashTaskRunner runner = runnerMap.get(taskId);
            if (runner == null) {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.completeForegroundBackgroundedTask: task {} runner 已移除, 跳过",
                        taskId);
                }
                return;
            }
            runner.awaitCompletion();
            LocalBashTaskRunner.BashResult result = runner.getLastResult();

            // 对齐 CC :451-454 —— cancel/kill 已标 KILLED 时不覆盖终态
            BackgroundTask current = tasks.get(taskId);
            if (current == null) {
                return;
            }
            if (current.status() == BackgroundTaskStatus.KILLED) {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.completeForegroundBackgroundedTask: task {} 已 KILLED, 跳过结果处理",
                        taskId);
                }
                return;
            }

            int exitCode = result != null ? result.exitCode() : -1;
            BackgroundTask completed = (result != null
                ? current.withStatus(result.exitCode() == 0 ? BackgroundTaskStatus.COMPLETED : BackgroundTaskStatus.FAILED)
                    .withExitCode(result.exitCode())
                : current.withStatus(BackgroundTaskStatus.FAILED))
                .withEndTime(System.currentTimeMillis())
                .withNotified();
            tasks.put(taskId, completed);
            frameworkService.updateTaskState(taskId, completed);

            // 对齐 CC :470 enqueueShellNotification（size-watchdog kill 消息并入 detail）
            String xml = TaskNotificationBuilder.buildEnqueueShellNotification(completed, exitCode,
                result != null ? BackgroundTaskRunner.sizeWatchdogKillNote(result) : null);
            // [OD-D8] 前台→后台 bash 完成同 NEXT（CC LocalShellTask.tsx:166-171 completed/failed/killed 同 priority）
            notificationQueue.enqueuePendingNotification(
                new NotificationQueue.QueueItem(xml, "task-notification",
                    NotificationQueue.Priority.NEXT,
                    // [coordinator-align] agentId 归属：前台→后台 bash 完成通知回归属 subagent
                    completed.agentId() != null ? completed.agentId().toString() : null,
                    null, false, null, false, null, completed.sessionId()));
            emitTerminatedSdk(completed);

            log.info("BackgroundTaskRunner.completeForegroundBackgroundedTask: task {} 完成 exitCode={} (G1-2)",
                taskId, exitCode);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // 中断路径：不覆盖终态（保持现状，进程状态由 cancel 处理）
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.completeForegroundBackgroundedTask: task {} 等待中断", taskId);
            }
        } catch (Exception e) {
            // 对齐 CC result.then 的异常兜底 —— 非 KILLED 时标记 FAILED（防任务滞留 RUNNING）
            BackgroundTask current = tasks.get(taskId);
            if (current != null && current.status() != BackgroundTaskStatus.KILLED) {
                BackgroundTask failed = current
                    .withStatus(BackgroundTaskStatus.FAILED)
                    .withEndTime(System.currentTimeMillis())
                    .withNotified();
                tasks.put(taskId, failed);
                frameworkService.updateTaskState(taskId, failed);
                String xml = TaskNotificationBuilder.buildEnqueueShellNotification(failed, -1);
                // [OD-D8] 前台→后台 bash 失败同 NEXT（对齐成功路径）
                notificationQueue.enqueuePendingNotification(
                    new NotificationQueue.QueueItem(xml, "task-notification",
                        NotificationQueue.Priority.NEXT,
                        // [coordinator-align] agentId 归属：前台→后台 bash 失败通知同完成路径归属
                        failed.agentId() != null ? failed.agentId().toString() : null,
                        null, false, null, false, null, failed.sessionId()));
                emitTerminatedSdk(failed);
                log.error("BackgroundTaskRunner.completeForegroundBackgroundedTask: task {} 失败: {}",
                    taskId, e.getMessage());
            }
        } finally {
            watchdog.stop(); // 对齐 CC :446 cancelStallWatchdog —— 防 leak
            foregroundWatchdogs.remove(taskId);
        }
    }

    /**
     * OPD-TP-21: 取 task-scoped AbortController · 对齐 CC taskState.abortController
     * (LocalAgentTask.tsx:123)。由 {@link #registerAsyncAgent} 创建并保存，kill 时
     * {@link #killAsyncAgent} 经 {@code abort()} 直接中断 worker。
     *
     * @param taskId task id (= agentId.toString())
     * @return 该任务的 AbortController；非 agent 任务/未注册/已终态清理后为 null
     */
    @Nullable
    public AbortController taskAbortController(String taskId) {
        return taskAbortControllers.get(taskId);
    }

    /**
     * Phase 3: 杀死 async agent task · 原子 update + only-if-running 守卫 · 对齐 CC stopTask.
     *
     * <p>幂等: 重复调用 (running→KILLED 后再次调用) 应返回 false, 不重复 enqueue 通知.
     *
     * <p>[S4-1 残差 ②] 通知承载 killed 部分结果 (CC runAsyncAgentLifecycle :659-667 killed 通知
     * finalMessage=partialResult, extractPartialResult :658) — 委托 2 参重载, result=null
     * (TaskStopTool 裸 kill 无结果上下文).
     *
     * @param taskId task id (= agentId.toString())
     * @return true 实际执行了 kill; false task 不存在 / 已非 running / 已 KILLED
     */
    public boolean killAsyncAgent(String taskId) {
        return killAsyncAgent(taskId, null);
    }

    /**
     * [Fix-Recovery-Close BLOCKER-2] 按 {@code (taskId, expectedOwnerSessionId, expectedAbortController)}
     * 三重所有权精确取消并可选清理普通 {@code LOCAL_AGENT} 注册实例。
     *
     * <p>WHY：当前 {@link #registerAsyncAgent} 中 {@code taskId === agentId}，字符串本身不具备代际唯一性。
     * 通过核验本次注册新建的 {@link AbortController} 引用相等（{@code ==}）以及 {@code ownerSessionId}，
     * 确保旧注册的取消绝不误杀后来同 {@code agentId} 的新注册，且跨 owner 严格隔离。
     *
     * @param taskId                  真实注册的后台任务 id
     * @param expectedOwnerSessionId  期望 owner 会话键（非空时必须匹配 {@code task.sessionId()}）
     * @param expectedAbortController 本次注册捕获的 {@link AbortController} 引用（非空时必须严格引用相等）
     * @param evictFromStores         true = 会话关闭/在途取消清理：推进 KILLED+notified 后从本地 tasks 与
     *                                {@link TaskFrameworkService} 精确逐出（不留 RUNNING / Framework 残留）
     * @return true 命中并终止/清理了本次归属注册实例；false 未命中/owner 不匹配/已被后续同 id 新注册替代
     */
    public boolean cancelOwnedAsyncAgent(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController,
            boolean evictFromStores) {
        if (taskId == null || taskId.isBlank()) {
            if (expectedAbortController != null) {
                expectedAbortController.abort();
            }
            return false;
        }
        // [Fix-Recovery-Finalizer] 缺少 expectedAbortController 无法证明代际归属，拒绝回落按 id 误杀当前任务
        if (expectedAbortController == null) {
            return false;
        }
        AbortController toAbort = expectedAbortController;
        BackgroundTask killed = null;
        boolean transitionedRunning = false;
        synchronized (localAgentLockFor(taskId)) {
            BackgroundTask current = tasks.get(taskId);
            AbortController currentAbort = taskAbortControllers.get(taskId);
            if (currentAbort != expectedAbortController) {
                // 当前注册已被新代际替换或已清理：绝不触碰当前 tasks / taskAbortControllers / frameworkService
                current = null;
            }
            if (current != null && current.type() == TaskType.LOCAL_AGENT
                    && matchesOwnedSession(current.sessionId(), expectedOwnerSessionId)) {
                if (current.status() == BackgroundTaskStatus.RUNNING) {
                    if (!evictFromStores) {
                        markStopPendingLocked(taskId, current.sessionId(), currentAbort);
                    }
                    killed = current
                        .withStatus(BackgroundTaskStatus.KILLED)
                        .withEndTime(System.currentTimeMillis())
                        .withNotified();
                    tasks.put(taskId, killed);
                    if (frameworkService != null) {
                        frameworkService.updateTaskState(taskId, killed);
                    }
                    taskAbortControllers.remove(taskId, currentAbort);
                    toAbort = currentAbort;
                    transitionedRunning = true;
                } else if (evictFromStores && current.status().isTerminal()) {
                    killed = current.notified() ? current : current.withNotified();
                    if (frameworkService != null) {
                        frameworkService.updateTaskState(taskId, killed);
                    }
                }
                if (evictFromStores && killed != null) {
                    tasks.remove(taskId, killed);
                    taskAbortControllers.remove(taskId, currentAbort);
                    if (frameworkService != null) {
                        frameworkService.evictTerminalTask(taskId);
                    }
                }
            }
        }
        // 锁外执行真实 abort 与外部通知，严禁持锁调用外部回调/NQ
        if (toAbort != null) {
            toAbort.abort();
        }
        if (transitionedRunning && killed != null) {
            if (notificationQueue != null && !isOwnerSessionClosed(killed.sessionId())) {
                String xml = TaskNotificationBuilder.buildEnqueueAgentNotification(
                    killed, null, killed.worktreePath(), killed.worktreeBranch());
                notificationQueue.enqueuePendingNotification(
                    new NotificationQueue.QueueItem(xml, "task-notification",
                        null, null, null, false, null, false, null, killed.sessionId()));
            }
            emitTerminatedSdk(killed);
            log.info("BackgroundTaskRunner: owned async agent task {} cancelled (owner={}, evicted={})",
                taskId, expectedOwnerSessionId, evictFromStores);
            return true;
        }
        return killed != null;
    }

    /**
     * [Fix-Recovery-Finalizer] 按 {@code (taskId, expectedOwnerSessionId, expectedAbortController)}
     * 原子推进异步子代理至 {@code COMPLETED}。代际/owner 不符或已终态 → 返回 {@code false}，零副作用。
     */
    public boolean completeOwnedAsyncAgent(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController,
            AsyncAgentResult result) {
        return transitionOwnedToTerminal(
            taskId, expectedOwnerSessionId, expectedAbortController,
            BackgroundTaskStatus.COMPLETED, result);
    }

    /**
     * [Fix-Recovery-Finalizer] 按 {@code (taskId, expectedOwnerSessionId, expectedAbortController)}
     * 原子推进异步子代理至 {@code FAILED}。代际/owner 不符或已终态 → 返回 {@code false}，零副作用。
     */
    public boolean failOwnedAsyncAgent(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController,
            String error) {
        return transitionOwnedToTerminal(
            taskId, expectedOwnerSessionId, expectedAbortController,
            BackgroundTaskStatus.FAILED, AsyncAgentResult.failure(error, taskId));
    }

    /**
     * [Fix-Recovery-Finalizer] 按 {@code (taskId, expectedOwnerSessionId, expectedAbortController)}
     * 原子推进异步子代理至 {@code KILLED}（携带部分结果）。代际/owner 不符或已终态 → 返回 {@code false}，零副作用。
     */
    public boolean killOwnedAsyncAgent(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController,
            @Nullable AsyncAgentResult result) {
        return transitionOwnedToTerminal(
            taskId, expectedOwnerSessionId, expectedAbortController,
            BackgroundTaskStatus.KILLED, result);
    }

    /**
     * [Fix-Recovery-Finalizer] 单一锁内原子校验 {@code (taskId, expectedOwnerSessionId, expectedAbortController)}、
     * 推进终态、同步 {@link TaskFrameworkService} 与代际 {@code stopPending} 清理；
     * 锁外仅使用锁内捕获的旧任务快照执行 abort / 通知 / SDK 事件，绝不锁外按 id 重查。
     */
    private boolean transitionOwnedToTerminal(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController,
            BackgroundTaskStatus next,
            @Nullable AsyncAgentResult result) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null || next == null) {
            return false;
        }
        BackgroundTask terminalSnapshot = null;
        AbortController abortToFire = null;
        boolean transitioned = false;
        synchronized (localAgentLockFor(taskId)) {
            // 无论本代际是否已被提前 kill/evict，都在同一分片锁内按 (owner, expectedAbortController)
            // 清理属于本代际的 stopPending（绝不碰他代际，也不因解绑后失去授权留下旧 flag）
            clearStopPendingLocked(taskId, expectedOwnerSessionId, expectedAbortController, true);

            BackgroundTask current = tasks.get(taskId);
            AbortController currentAbort = taskAbortControllers.get(taskId);
            if (current == null
                    || current.type() != TaskType.LOCAL_AGENT
                    || currentAbort != expectedAbortController
                    || !matchesOwnedSession(current.sessionId(), expectedOwnerSessionId)) {
                return false;
            }
            if (current.status() != BackgroundTaskStatus.RUNNING) {
                return false;
            }
            long now = System.currentTimeMillis();
            if (next == BackgroundTaskStatus.KILLED) {
                terminalSnapshot = current
                    .withStatus(BackgroundTaskStatus.KILLED)
                    .withEndTime(now)
                    .withNotified();
                tasks.put(taskId, terminalSnapshot);
                if (frameworkService != null) {
                    frameworkService.updateTaskState(taskId, terminalSnapshot);
                }
                taskAbortControllers.remove(taskId, expectedAbortController);
                abortToFire = expectedAbortController;
            } else {
                terminalSnapshot = current
                    .withStatus(next)
                    .withEndTime(now)
                    .withResult(result != null && result.summary() != null && !result.summary().isBlank()
                        ? result.summary() : null)
                    .withError(next == BackgroundTaskStatus.FAILED && result != null && result.summary() != null
                        ? result.summary() : null)
                    .withNotified();
                tasks.put(taskId, terminalSnapshot);
                if (frameworkService != null) {
                    frameworkService.updateTaskState(taskId, terminalSnapshot);
                    frameworkService.evictTerminalTask(taskId);
                }
                taskAbortControllers.remove(taskId, expectedAbortController);
            }
            transitioned = true;
        }

        if (!transitioned || terminalSnapshot == null) {
            return false;
        }
        // 锁外执行 abort 与外部通知，仅消费锁内捕获的旧任务快照，严禁锁外按 id 重查
        if (abortToFire != null) {
            abortToFire.abort();
        }
        if (notificationQueue != null && !isOwnerSessionClosed(terminalSnapshot.sessionId())) {
            String xml = TaskNotificationBuilder.buildEnqueueAgentNotification(
                terminalSnapshot, result, terminalSnapshot.worktreePath(), terminalSnapshot.worktreeBranch());
            log.debug("[notify-trace] owned enqueue 前 task={} next={} session={} queueSize={}",
                taskId, next, terminalSnapshot.sessionId(), notificationQueue.size());
            notificationQueue.enqueuePendingNotification(
                new NotificationQueue.QueueItem(xml, "task-notification",
                    null, null, null, false, null, false, null, terminalSnapshot.sessionId()));
            log.debug("[notify-trace] owned enqueue 后 task={} queueSize={}", taskId, notificationQueue.size());
        }
        emitTerminatedSdk(terminalSnapshot);
        log.info("BackgroundTaskRunner.transitionOwnedToTerminal: task {} 推进到 {} (owner={}, endTime={})",
            taskId, next.getStatusString(), terminalSnapshot.sessionId(), terminalSnapshot.endTime());
        return true;
    }

    /**
     * 该 task（taskId === agentId）是否「已请求停止、但 worker 尚未退出」。
     *
     * <p>对齐 CC {@code Gq()}（claude.exe agentProcessRegistry: {@code stopPendingAgentIds.has(id)}）：
     * resume 入口据此拒绝并提示等待，避免与正在退出的旧 worker 并发。
     */
    public boolean isStopPending(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            java.util.IdentityHashMap<Object, String> gens = stopPendingGenerations.get(taskId);
            return gens != null && !gens.isEmpty();
        }
    }

    /**
     * [Fix-Recovery-Finalizer] 按代际查询 {@code (taskId, expectedAbortController)} 是否处于 stop-pending。
     */
    public boolean isStopPendingOwned(String taskId, @Nullable AbortController expectedAbortController) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            java.util.IdentityHashMap<Object, String> gens = stopPendingGenerations.get(taskId);
            return gens != null && gens.containsKey(expectedAbortController);
        }
    }

    /**
     * [Fix-Recovery-Finalizer] 按 {@code (taskId, expectedOwnerSessionId, expectedAbortController)} 查询 stop-pending。
     */
    public boolean isStopPendingOwned(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            java.util.IdentityHashMap<Object, String> gens = stopPendingGenerations.get(taskId);
            if (gens == null || !gens.containsKey(expectedAbortController)) {
                return false;
            }
            return matchesOwnedSession(gens.get(expectedAbortController), expectedOwnerSessionId);
        }
    }

    /**
     * [Fix-Recovery-Finalizer] 仅清理属于 {@code (taskId, expectedAbortController)} 的 stop-pending 标记；
     * 即使该代际已被解绑/逐出仍可清理自身旧标记，同时绝不误清其他代际的 stop-pending。
     */
    public boolean clearStopPendingOwned(String taskId, @Nullable AbortController expectedAbortController) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            return clearStopPendingLocked(taskId, null, expectedAbortController, false);
        }
    }

    /**
     * [Fix-Recovery-Finalizer] 仅清理属于 {@code (taskId, expectedOwnerSessionId, expectedAbortController)}
     * 的 stop-pending 标记。
     */
    public boolean clearStopPendingOwned(
            String taskId,
            @Nullable String expectedOwnerSessionId,
            @Nullable AbortController expectedAbortController) {
        if (taskId == null || taskId.isBlank() || expectedAbortController == null) {
            return false;
        }
        synchronized (localAgentLockFor(taskId)) {
            return clearStopPendingLocked(taskId, expectedOwnerSessionId, expectedAbortController, true);
        }
    }

    /**
     * worker 线程退出后清理 stop-pending 标记（幂等；保留旧公开契约供外部真实调用者使用，
     * 异步 worker 路径一律改走 {@link #clearStopPendingOwned}）。
     */
    public void clearStopPending(String taskId) {
        if (taskId != null && !taskId.isBlank()) {
            synchronized (localAgentLockFor(taskId)) {
                stopPendingGenerations.remove(taskId);
            }
        }
    }

    /** 按 taskId 查任务（taskId === agentId）；不存在 → null。 */
    public BackgroundTask getTaskById(String taskId) {
        return taskId != null ? tasks.get(taskId) : null;
    }

    /**
     * Phase 3: 杀死 async agent task（携带部分结果）· 对齐 CC runAsyncAgentLifecycle AbortError
     * 路径 (agentToolUtils.ts:640-668 killAsyncAgent + extractPartialResult).
     *
     * <p>保留给人工 TaskStop / stopTask 等对当前活跃任务的真实调用者；异步 worker 终态路径须走
     * {@link #killOwnedAsyncAgent}。状态推进与 stopPending 登记在 {@link #localAgentLockFor(String)} 内原子完成，
     * abort 与外部通知在锁外基于锁内捕获快照执行。
     */
    public boolean killAsyncAgent(String taskId, AsyncAgentResult result) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        BackgroundTask killed = null;
        AbortController taskAbort = null;
        synchronized (localAgentLockFor(taskId)) {
            BackgroundTask current = tasks.get(taskId);
            if (current == null) {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.killAsyncAgent: task {} 不存在", taskId);
                }
                return false;
            }
            // only-if-running 守卫 (CC stopTask 等价)
            if (current.status() != BackgroundTaskStatus.RUNNING) {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.killAsyncAgent: task {} status={} 非 running, 跳过",
                        taskId, current.status().getStatusString());
                }
                return false;
            }
            taskAbort = taskAbortControllers.remove(taskId);
            // 对齐 CC bqe(): kill 发起即登记带代际标识的 stop-pending → resume 在此之前按「still stopping」拒绝
            markStopPendingLocked(taskId, current.sessionId(), taskAbort);
            killed = current
                .withStatus(BackgroundTaskStatus.KILLED)
                .withEndTime(System.currentTimeMillis())
                .withNotified();
            tasks.put(taskId, killed);
            if (frameworkService != null) {
                frameworkService.updateTaskState(taskId, killed);
            }
        }

        // OPD-TP-21: 锁外 abort task-scoped controller 直接中断 worker（严禁持分片锁调用外部 onCancel 回调）
        if (taskAbort != null) {
            taskAbort.abort();
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.killAsyncAgent: task {} abortController 已 abort", taskId);
            }
        } else {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.killAsyncAgent: task {} 无 abortController 注册表项（可能已清理）", taskId);
            }
        }

        // [S4-1 残差 ②] killed 通知 agent 格式 + <result> 部分结果 (CC agentToolUtils.ts:659-667)
        //   [FORK-02] 透传保留 worktree (SubagentExecutor Step 21.0 登记, CC getWorktreeResult)
        if (notificationQueue != null) {
            String xml = TaskNotificationBuilder.buildEnqueueAgentNotification(
                killed, result, killed.worktreePath(), killed.worktreeBranch());
            notificationQueue.enqueuePendingNotification(
                new NotificationQueue.QueueItem(xml, "task-notification",
                    null,
                    null,
                    null, false, null, false, null, killed.sessionId()));
        }

        emitTerminatedSdk(killed);

        log.info("BackgroundTaskRunner: async agent task {} killed (partialLen={})",
            taskId, result != null && result.summary() != null ? result.summary().length() : 0);
        return true;
    }

    // ════════════════════════════════════════════════════════════════════
    // W-4b: local_workflow 任务生命周期（对齐 CC LocalWorkflowTask.tsx:53-216
    //   registerLocalWorkflowTask / completeWorkflowTask / failWorkflowTask /
    //   killWorkflowTask + LocalWorkflowTask.kill 委托）
    // ════════════════════════════════════════════════════════════════════

    /**
     * 注册 local_workflow 任务 · CC original: {@code registerLocalWorkflowTask}
     * (LocalWorkflowTask.tsx:53-83) + {@code taskRegistrar.register}（ports.ts:98-105）。
     *
     * <p>构造 {@code BackgroundTask(taskId, LOCAL_WORKFLOW, RUNNING, description, ...)}
     * → 入本地 {@link #tasks} map（stopTask 分发用）→ 存 task-scoped AbortController
     * （kill 时 abort 中断引擎 signal，对齐 CC :79 abortController）→
     * {@link TaskFrameworkService#registerTask}（对齐 CC registerTask task 入 state.tasks）。
     *
     * <p>字段对齐（LocalWorkflowTask.tsx:66-80）：
     * <ul>
     *   <li>id = taskId（'w-' 前缀，generateTaskId 生成）</li>
     *   <li>type = LOCAL_WORKFLOW / status = RUNNING / startTime = now</li>
     *   <li>description = CC opts.description（= summary ?? workflowName，ports.ts:99）</li>
     *   <li>toolUseId 透传（CC createTaskStateBase 第三参）</li>
     *   <li>outputFile = {@link #taskOutputPath(String, String)}（CC Task.ts:121 getTaskOutputPath）</li>
     *   <li>isBackgrounded=true（后台任务，非前台）</li>
     * </ul>
     *
     * @param taskId           task id（WorkflowPortsImpl generateTaskId 产出 'w-...'）
     * @param description      任务描述（CC description = summary ?? workflowName）
     * @param workflowName     CC original: workflowName（meta.name，workflow 脚本名）
     * @param abortController  task-scoped AbortController（CC :79，kill 时 abort）
     * @param toolUseId        CC original: toolUseId（可空）
     * @param createSessionId  创建会话 sessionId（cron-notify 透传；[批 3b-D7] 必填）
     * @return 已注册的 BackgroundTask
     */
    public BackgroundTask registerWorkflowTask(
            String taskId, String description, String workflowName,
            @Nullable AbortController abortController, @Nullable String toolUseId,
            String createSessionId) {
        // CC Task.ts:121 outputFile: getTaskOutputPath(id)
        String outputFile = taskOutputPath(createSessionId, taskId);
        // [IMP-G] G25① BackgroundTask 新增 exitCode/error/prompt/result 4 字段（TaskOutput 跟踪）——
        //   local_workflow 无进程 exit code / prompt（脚本已入内存），失败原因走 error（CC LocalWorkflowTaskState.error）。
        BackgroundTask task = new BackgroundTask(
            taskId, TaskType.LOCAL_WORKFLOW, BackgroundTaskStatus.RUNNING,
            description, toolUseId, System.currentTimeMillis(), null, null,
            outputFile, 0L, false, null, true, createSessionId,
            null, null, null, null, null, null);
        tasks.put(taskId, task);
        if (abortController != null) {
            taskAbortControllers.put(taskId, abortController);
        }
        frameworkService.registerTask(task);
        log.info("BackgroundTaskRunner: local_workflow task 已注册 taskId={} workflowName={} (W-4b registerLocalWorkflowTask)",
            taskId, workflowName);
        return task;
    }

    /** 完成 local_workflow 任务 · CC original: {@code completeWorkflowTask} (LocalWorkflowTask.tsx:85-96)。 */
    public void completeWorkflowTask(String taskId) {
        transitionWorkflowTask(taskId, BackgroundTaskStatus.COMPLETED);
    }

    /** 失败 local_workflow 任务 · CC original: {@code failWorkflowTask} (LocalWorkflowTask.tsx:98-111)。 */
    public void failWorkflowTask(String taskId) {
        transitionWorkflowTask(taskId, BackgroundTaskStatus.FAILED);
    }

    /**
     * complete/fail 共用终态推进 · CC original: {@code completeWorkflowTask} /
     * {@code failWorkflowTask}（LocalWorkflowTask.tsx:89-95/:103-109）。
     *
     * <p>对齐 CC updater：{@code status=completed|failed, endTime=Date.now(), notified=true,
     * abortController: undefined}（:94-95/:107-108，清 taskAbortControllers 注册表）。
     * CC complete/fail <b>不做 only-if-running 守卫</b>（与 killWorkflowTask :122 不同），
     * 但调用方（ports.ts taskRegistrar）先按 runId 查 binding —— kill 后 binding 已删除，
     * 后续 complete/fail 在 WorkflowPortsImpl 层 no-op（对齐 CC ports.ts:147 bindings.delete）。
     *
     * @param taskId         task id
     * @param terminalStatus 终态（COMPLETED / FAILED）
     */
    private void transitionWorkflowTask(String taskId, BackgroundTaskStatus terminalStatus) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.transitionWorkflowTask: task {} 不存在, no-op", taskId);
            }
            return;
        }
        BackgroundTask terminal = current
            .withStatus(terminalStatus)
            .withEndTime(System.currentTimeMillis())
            .withNotified();
        tasks.put(taskId, terminal);
        frameworkService.updateTaskState(taskId, terminal);
        // CC LocalWorkflowTask.tsx:95/:108 abortController: undefined → 清注册表
        taskAbortControllers.remove(taskId);
        emitTerminatedSdk(terminal);
        log.info("BackgroundTaskRunner.transitionWorkflowTask: local_workflow task {} 推进到 {} (W-4b)",
            taskId, terminalStatus.getStatusString());
    }

    /**
     * kill local_workflow 任务 · CC original: {@code killWorkflowTask} (LocalWorkflowTask.tsx:117-132)。
     *
     * <p>only-if-running 守卫（:122 {@code if (task.status !== 'running') return task}）：
     * 非 running 不推进、不 abort、不发 SDK。running → abort task-scoped controller
     * （:123 {@code task.abortController?.abort()}，中断引擎 signal）→ status=killed +
     * endTime + notified + abortController undefined（:124-130）→ 终态 SDK 事件。
     *
     * @param taskId task id
     * @return true 实际执行 kill；false 任务不存在 / 已非 running
     */
    public boolean killWorkflowTask(String taskId) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.killWorkflowTask: task {} 不存在", taskId);
            }
            return false;
        }
        if (current.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.killWorkflowTask: task {} status={} 非 running, 跳过 (LocalWorkflowTask.tsx:122)",
                    taskId, current.status().getStatusString());
            }
            return false;
        }
        BackgroundTask killed = current
            .withStatus(BackgroundTaskStatus.KILLED)
            .withEndTime(System.currentTimeMillis())
            .withNotified();
        tasks.put(taskId, killed);
        frameworkService.updateTaskState(taskId, killed);
        // LocalWorkflowTask.tsx:123 abortController?.abort() —— 中断引擎 signal
        AbortController taskAbort = taskAbortControllers.remove(taskId);
        if (taskAbort != null) {
            taskAbort.abort();
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.killWorkflowTask: task {} abortController 已 abort", taskId);
            }
        }
        emitTerminatedSdk(killed);
        log.info("BackgroundTaskRunner.killWorkflowTask: local_workflow task {} killed (W-4b, LocalWorkflowTask.tsx:117-132)",
            taskId);
        return true;
    }

    /**
     * 停止任务错误码 · 对齐 CC StopTaskError code (stopTask.ts:10-18).
     */
    public enum StopTaskErrorCode {
        /** CC 'not_found' — 任务不存在 (stopTask.ts:46-48) */
        NOT_FOUND,
        /** CC 'not_running' — 任务非 running (stopTask.ts:50-55) */
        NOT_RUNNING,
        /** CC 'unsupported_type' — 类型无 kill 实现 (stopTask.ts:57-63) */
        UNSUPPORTED_TYPE
    }

    /**
     * 停止结果 · 对齐 CC StopTaskResult (stopTask.ts:25-29).
     *
     * @param taskId    任务 id
     * @param taskType  实际任务类型串 (CC task.type → TaskType.getTypeString)
     * @param command   bash 承载 command / agent 承载 description (CC stopTask.ts:97)
     * @param errorCode 失败原因; null 表示成功
     */
    public record StopTaskResult(
            String taskId,
            String taskType,
            String command,
            @Nullable StopTaskErrorCode errorCode) {
        public boolean ok() {
            return errorCode == null;
        }
    }

    /**
     * 停止后台任务 · 按 task.type() 分发 · 对齐 CC stopTask.ts:38-100
     * （stopTask → getTaskByType → taskImpl.kill）。
     *
     * <p>分发映射（CC getTaskByType :37-47 + 各 Task.kill）：
     * <ul>
     *   <li>{@code LOCAL_BASH} → {@code cancel()}（CC LocalShellTask.kill → killTask
     *       killShellTasks.ts:16-46：only-if-running + isLocalShellTask 守卫 → shellCommand.kill()
     *       杀子进程 → status=killed + notified=true + endTime）。cancel() 内置 killProcess +
     *       KILLED + withNotified（抑制后续通知）+ emitTerminatedSdk('stopped')（CC stopTask.ts:70-95）。</li>
     *   <li>{@code LOCAL_AGENT} → {@code killAsyncAgent}（CC LocalAgentTask.kill → killAsyncAgent
     *       LocalAgentTask.tsx:273-303：only-if-running 原子守卫 + status=killed）。</li>
     *   <li>{@code DREAM} → {@link DreamTaskRegistry#kill}（CC DreamTask.kill → abort + priorMtime
     *       回滚锁；OPD-TP-09）。dream 任务不经 spawn → 本地 tasks 查不到，经
     *       {@link #stopDreamTask} 回退注册表分发。</li>
     *   <li>其余 type → {@code UNSUPPORTED_TYPE}（CC getTaskByType 返回 undefined → StopTaskError
     *       'unsupported_type'）。Java 仅 LOCAL_BASH/LOCAL_AGENT/DREAM 有真实 kill 实现。</li>
     *   <li>{@code REMOTE_AGENT} → {@link RemoteAgentTaskService#kill}（CC RemoteAgentTask.kill
     *       RemoteAgentTask.tsx:811-847：only-if-running → killed+notified+endTime →
     *       emitTaskTerminatedSdk('stopped') → archiveRemoteSession → evict → 删 sidecar）。remote
     *       任务不经 spawn → 本地 tasks 查不到，经 {@link #stopRemoteAgentTask} 回退注册表分发。</li>
     *   <li>其余 type → {@code UNSUPPORTED_TYPE}（CC getTaskByType 返回 undefined → StopTaskError
     *       'unsupported_type'）。Java 仅 LOCAL_BASH/LOCAL_AGENT/REMOTE_AGENT 有真实 kill 实现。</li>
     * </ul>
     *
     * <p>WHY（R1 孤儿进程）：旧 TaskStopTool 无条件先 killAsyncAgent（TaskStopTool.java:158），
     * bash 任务被标 KILLED 但 killAsyncAgent 不碰子进程（无 runnerMap 操作）→ bash 子进程孤儿。
     * 本方法先查 type 再分发，bash 必然走 cancel() → killProcess 杀子进程。
     *
     * @param taskId 任务 id（bash=TaskIdGenerator 生成；agent=agentId.toString()）
     * @return 停止结果（ok()=true 成功；false 时 errorCode 指示失败原因）
     */
    public StopTaskResult stopTask(String taskId) {
        BackgroundTask task = tasks.get(taskId);
        if (task == null) {
            // dream 任务不经 spawn（注册在 TaskFrameworkService store + DreamTaskRegistry store）→
            // 本地 tasks 查不到，回退 DreamTaskRegistry（OPD-TP-09 getTaskByType('dream') 分发）
            StopTaskResult dreamResult = stopDreamTask(taskId);
            if (dreamResult != null) {
                return dreamResult;
            }
            // remote 任务不经 spawn（注册在 RemoteAgentTaskService.remoteTasks 权威 map + framework
            // store）→ 本地 tasks 查不到，回退 RemoteAgentTaskService（getTaskByType('remote_agent')）
            StopTaskResult remoteResult = stopRemoteAgentTask(taskId);
            if (remoteResult != null) {
                return remoteResult;
            }
            // OPD-TS-25: monitor 任务注册在统一 store（MonitorMcpTaskRunner.registerTask）而非本地
            // tasks 地图 → 回退 store 查 + MonitorMcpTaskRunner.stop() 分发（getTaskByType('monitor_mcp')）
            StopTaskResult monitorResult = stopMonitorMcpTask(taskId);
            if (monitorResult != null) {
                return monitorResult;
            }
            // [IMP-G3] in_process_teammate 任务注册在统一 store（InProcessTeammateTaskRegistry.registerTask
            // → TaskFrameworkService）而非本地 tasks 地图 → 回退 store 查 + registry.kill() 分发
            // （对齐 CC stopTask.ts:57-65 getTaskByType('in_process_teammate').kill →
            // spawnInProcess.ts:227-328 killInProcessTeammate）。TaskStopTool 不再保留独立 registry
            // 分支（CC TaskStopTool.ts 无该概念，纯委托 stopTask）。
            StopTaskResult teammateResult = stopInProcessTeammateTask(taskId);
            if (teammateResult != null) {
                return teammateResult;
            }
            // [第 5 环 · 主会话后台化任务] 对齐 CC stopTask.ts:38-65：CC 里主会话任务
            //   （LocalMainSessionTask.ts:150 registerTask）与 spawn 的子代理任务同 type='local_agent'、
            //   同进 appState.tasks ⇒ 经同一 kill 命中。Java 端主会话任务只写 framework 统一 store
            //   （registerMainSessionTask → TaskFrameworkService），不经 spawn ⇒ 本地 tasks 查不到。
            //
            // ⭐ 为什么必须排在**这里**（而不是更后面）：主会话任务与 spawn 的子代理任务
            //   **type 相同**（都是 TaskType.LOCAL_AGENT，TaskType.java:24）⇒ 「按 type 判别」的回退
            //   （此处下方 stopLocalAgentTask 的 store 回退正是按 type=LOCAL_AGENT 判别的）会把它一起
            //   截胡，且由于 killAsyncAgent 以 runner 本地地图为权威，截胡后只会得到 NOT_RUNNING
            //   （任务仍在跑却报「非运行态」）。故「更具体」的按 store 归属判别的主会话环必须排在
            //   「更泛」的按 type 判别的 store 回退**之前**；而排在 dream/remote/monitor/teammate
            //   四条按 type 的回退**之后**是安全的 —— 那四者认领的是各自不同的 type，结构上与
            //   local_agent 天然互斥，不会与主会话任务抢。
            StopTaskResult mainSessionResult = stopMainSessionTask(taskId);
            if (mainSessionResult != null) {
                return mainSessionResult;
            }
            // [刀 3] local_agent 任务也可只注册在统一 store（主会话后台化 MainSessionBackgroundService
            //   → TaskFrameworkService.registerMainSessionTask，不经 spawn）→ 本地 tasks 查不到。
            //   listAllTasks 是「本地 ∪ store」合并视图 ⇒ 这类任务「列得出来、点停止必 404」。
            //   回退 store 查 + killAsyncAgent 分发（mirror stopInProcessTeammateTask）。
            StopTaskResult localAgentResult = stopLocalAgentTask(taskId);
            if (localAgentResult != null) {
                return localAgentResult;
            }
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: task {} 不存在 (not_found)", taskId);
            }
            return new StopTaskResult(taskId, null, null, StopTaskErrorCode.NOT_FOUND);
        }
        String taskType = task.type().getTypeString();
        String command = task.description();
        if (task.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: task {} status={} 非 running (not_running)",
                    taskId, task.status().getStatusString());
            }
            return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.NOT_RUNNING);
        }
        if (LocalShellTaskGuards.isLocalShellTask(task)) {
            // 外部执行器（Monitor 命令/ws）自己持有进程或连接 → 先走它登记的 stopping 钩子。
            // markKilled 已闭环 KILLED + notified + SDK 'stopped'，与 cancel() 的终态语义一致。
            Runnable externalStopper = externalStoppers.remove(taskId);
            if (externalStopper != null) {
                try {
                    externalStopper.run();
                } catch (Exception e) {
                    log.warn("BackgroundTaskRunner.stopTask: external stopper for {} threw: {}", taskId, e.toString());
                }
                markKilled(taskId);
                log.info("BackgroundTaskRunner.stopTask: external bash task {} stopped (monitor stopper)", taskId);
            } else {
                // CC stopTask.ts:65 LocalShellTask.kill → killTask（killShellTasks.ts:16-46）
                // cancel() 内置：killProcess 杀子进程 + KILLED + notified=true + emitTerminatedSdk('stopped')
                boolean cancelled = cancel(taskId);
                log.info("BackgroundTaskRunner.stopTask: bash task {} cancelled={} (killProcess)", taskId, cancelled);
            }
        } else if (task.type() == TaskType.MONITOR) {
            // Monitor 工具的命令/ws 任务：进程/连接由 MonitorTaskRunner 持有 → 走外部 stopper。
            Runnable monitorStopper = externalStoppers.remove(taskId);
            if (monitorStopper != null) {
                try {
                    monitorStopper.run();
                } catch (Exception e) {
                    log.warn("BackgroundTaskRunner.stopTask: monitor stopper for {} threw: {}", taskId, e.toString());
                }
            }
            markKilled(taskId);
            log.info("BackgroundTaskRunner.stopTask: monitor task {} stopped", taskId);
        } else if (task.type() == TaskType.LOCAL_AGENT) {
            // CC stopTask.ts:65 LocalAgentTask.kill → killAsyncAgent（LocalAgentTask.tsx:281-303）
            boolean killed = killAsyncAgent(taskId, null);
            if (killed) {
                markAsyncAgentStoppedByUser(task);
            }
            log.info("BackgroundTaskRunner.stopTask: local_agent task {} killed={} (killAsyncAgent)", taskId, killed);
        } else if (task.type() == TaskType.DREAM) {
            // OPD-TP-09: DreamTask.kill（DreamTask.ts:132-156）—— 防御分支（dream 任务通常不在
            // 本地 tasks，走上方 stopDreamTask 回退；此处兜底 tasks 内含 dream 的情形）
            boolean killed = dreamTaskRegistry != null && dreamTaskRegistry.kill(taskId);
            if (!killed) {
                return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.NOT_RUNNING);
            }
            log.info("BackgroundTaskRunner.stopTask: dream task {} killed (DreamTask.kill)", taskId);
        } else if (task.type() == TaskType.REMOTE_AGENT) {
            // CC getTaskByType('remote_agent') → RemoteAgentTask.kill（RemoteAgentTask.tsx:811-847）
            // 防御分支（remote 任务通常不在本地 tasks，走上方 stopRemoteAgentTask 回退）
            boolean killed = remoteAgentTaskService != null && remoteAgentTaskService.kill(taskId);
            if (!killed) {
                return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.NOT_RUNNING);
            }
            log.info("BackgroundTaskRunner.stopTask: remote_agent task {} killed (RemoteAgentTask.kill)", taskId);
        } else if (task.type() == TaskType.MONITOR_MCP) {
            // OPD-TS-25: MonitorMcpTask.kill 等价（CC stopTask.ts:65 → MonitorMcpTaskRunner.stop()，
            // 流式循环退出 → killed + notified + SDK 'stopped'）。防御分支——monitor 任务通常不在本地
            // tasks 地图（registerTask 落统一 store），走上方 stopMonitorMcpTask 回退。
            if (monitorMcpTaskRunner == null) {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.stopTask: monitor task {} runner 未装配 (unsupported_type)",
                        taskId);
                }
                return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.UNSUPPORTED_TYPE);
            }
            monitorMcpTaskRunner.stop();
            log.info("BackgroundTaskRunner.stopTask: monitor_mcp task {} stop requested (MonitorMcpTaskRunner.stop → 流退出 killed + SDK stopped)",
                taskId);
        } else if (task.type() == TaskType.LOCAL_WORKFLOW) {
            // W-4b: getTaskByType('local_workflow') → LocalWorkflowTask.kill → killWorkflowTask
            //（LocalWorkflowTask.tsx:210-216 kill 委托，对齐 CC stopTask.ts:57-63 分发）。
            // local_workflow 任务经 registerWorkflowTask 入本地 tasks map（不经 spawn），
            // 故在上方 NOT_FOUND 回退之前命中此处（与 LOCAL_AGENT 同型分发）。
            boolean killed = killWorkflowTask(taskId);
            log.info("BackgroundTaskRunner.stopTask: local_workflow task {} killed={} (killWorkflowTask → LocalWorkflowTask.kill)",
                taskId, killed);
        } else {
            // CC stopTask.ts:57-63 getTaskByType → undefined → StopTaskError('unsupported_type')
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: task {} type {} unsupported (unsupported_type)",
                    taskId, taskType);
            }
            return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.UNSUPPORTED_TYPE);
        }
        return new StopTaskResult(taskId, taskType, command, null);
    }

    /**
     * dream 任务停止 · 对齐 CC stopTask.ts:38-65（getTaskByType('dream') → DreamTask.kill）。
     *
     * <p>CC stopTask 先查 appState.tasks（Java 双存储 dream 不在本地 tasks）→ status 非 running
     * → not_running；running → taskImpl.kill（DreamTask.kill 内置 only-if-running 守卫）。
     *
     * @param taskId dream 任务 id
     * @return 非 dream 任务 → null（交由正常 not_found 路径）；dream 任务 → 停止结果
     */
    private StopTaskResult stopDreamTask(String taskId) {
        if (dreamTaskRegistry == null) {
            return null;
        }
        DreamTaskState dream = dreamTaskRegistry.getDreamTask(taskId).orElse(null);
        if (dream == null) {
            return null;
        }
        String command = dream.description();
        if (dream.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: dream task {} status={} 非 running (not_running)",
                    taskId, dream.status().getStatusString());
            }
            return new StopTaskResult(taskId, TaskType.DREAM.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        boolean killed = dreamTaskRegistry.kill(taskId);
        if (!killed) {
            return new StopTaskResult(taskId, TaskType.DREAM.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        log.info("BackgroundTaskRunner.stopTask: dream task {} killed (DreamTask.kill taskId={})", taskId, taskId);
        return new StopTaskResult(taskId, TaskType.DREAM.getTypeString(), command, null);
    }

    /**
     * remote_agent 任务停止 · 对齐 CC stopTask.ts:38-65（getTaskByType('remote_agent') →
     * RemoteAgentTask.kill RemoteAgentTask.tsx:811-847）。
     *
     * <p>CC stopTask 先查 appState.tasks（Java 双存储 remote 不在本地 tasks）→ status 非 running
     * → not_running；running → taskImpl.kill（RemoteAgentTask.kill 内置 only-if-running 守卫：
     * killed+notified+endTime + emitTaskTerminatedSdk('stopped') + archiveRemoteSession +
     * evictTaskOutput + removeRemoteAgentMetadata）。
     *
     * @param taskId remote_agent 任务 id（TaskIdGenerator r 前缀）
     * @return 非 remote_agent 任务 → null（交由正常 not_found 路径）；remote_agent 任务 → 停止结果
     */
    private StopTaskResult stopRemoteAgentTask(String taskId) {
        if (remoteAgentTaskService == null) {
            return null;
        }
        com.nexusai.application.agent.remote.RemoteAgentTaskState remote = remoteAgentTaskService.findTask(taskId);
        if (remote == null) {
            return null;
        }
        String taskType = TaskType.REMOTE_AGENT.getTypeString();
        String command = remote.description();
        if (remote.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: remote task {} status={} 非 running (not_running)",
                    taskId, remote.status().getStatusString());
            }
            return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.NOT_RUNNING);
        }
        boolean killed = remoteAgentTaskService.kill(taskId);
        if (!killed) {
            return new StopTaskResult(taskId, taskType, command, StopTaskErrorCode.NOT_RUNNING);
        }
        log.info("BackgroundTaskRunner.stopTask: remote_agent task {} killed (RemoteAgentTask.kill taskId={})",
            taskId, taskId);
        return new StopTaskResult(taskId, taskType, command, null);
    }

    /**
     * monitor_mcp 任务停止 · 对齐 CC stopTask.ts:38-65（getTaskByType('monitor_mcp') →
     * MonitorMcpTask.kill，tasks.ts:37-39）。
     *
     * <p>monitor 任务不经 {@link #spawn}（registerTask 落统一 store，MonitorMcpTaskRunner.java:99-102）
     * → 本地 tasks 地图查不到，回退统一 store 查 + {@link MonitorMcpTaskRunner#stop()} 分发
     * （mirror {@link #stopDreamTask}）。kill 语义：stop() 置 stopped + 中断轮询线程 → monitor()
     * 流式循环退出按 CC LocalShellTask.tsx:142 流转 killed + notified + SDK 'stopped'
     * （MonitorMcpTaskRunner.transitionTerminal）。
     *
     * @param taskId monitor 任务 id
     * @return 非 monitor_mcp 任务 / runner 未装配 → null（交由正常 not_found / 其他分发路径）；
     *         monitor 任务 → 停止结果
     */
    private StopTaskResult stopMonitorMcpTask(String taskId) {
        if (monitorMcpTaskRunner == null || frameworkService == null) {
            return null;
        }
        BackgroundTask task = frameworkService.getTask(taskId).orElse(null);
        if (task == null || task.type() != TaskType.MONITOR_MCP) {
            return null;
        }
        String command = task.description();
        if (task.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: monitor task {} status={} 非 running (not_running)",
                    taskId, task.status().getStatusString());
            }
            return new StopTaskResult(taskId, TaskType.MONITOR_MCP.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        monitorMcpTaskRunner.stop();
        log.info("BackgroundTaskRunner.stopTask: monitor_mcp task {} stop requested (MonitorMcpTaskRunner.stop)",
            taskId);
        return new StopTaskResult(taskId, TaskType.MONITOR_MCP.getTypeString(), command, null);
    }

    /**
     * in_process_teammate 任务停止 · 对齐 CC stopTask.ts:38-65（getTaskByType('in_process_teammate') →
     * InProcessTeammateTask.kill → spawnInProcess.ts:227-328 killInProcessTeammate）。
     *
     * <p>teammate 任务不经 {@link #spawn}（registerTask 落统一 store，InProcessTeammateTaskRegistry.register
     * → TaskFrameworkService）→ 本地 tasks 地图查不到，回退统一 store 查 + registry.kill() 分发
     * （mirror {@link #stopMonitorMcpTask}）。kill 语义：AutonomousAgentLoop.kill() →
     * abort 生命周期控制器 + killed 状态转换 + evict/SDK 链（对齐 killInProcessTeammate）。
     *
     * @param taskId teammate 任务 id
     * @return 非 in_process_teammate 任务 / 注册表未装配 → null（交由正常 not_found / 其他分发路径）；
     *         teammate 任务 → 停止结果
     */
    private StopTaskResult stopInProcessTeammateTask(String taskId) {
        if (spawnInProcess == null || frameworkService == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: teammate 注册表未装配, 跳过 in_process_teammate 分发 task={}",
                    taskId);
            }
            return null;
        }
        BackgroundTask task = frameworkService.getTask(taskId).orElse(null);
        if (task == null || task.type() != TaskType.IN_PROCESS_TEAMMATE) {
            return null;
        }
        String command = task.description();
        if (task.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: teammate task {} status={} 非 running (not_running)",
                    taskId, task.status().getStatusString());
            }
            return new StopTaskResult(taskId, TaskType.IN_PROCESS_TEAMMATE.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        // kill 前先取 agentId：kill 会推进终态并（按 evictAfter）从 registry 移除 loop，
        //   事后取可能拿不到（30s 窗口在测试里可被缩短为 0）。停止标记的归属必须准确。
        String teammateAgentId = resolveTeammateAgentId(task);
        boolean killed = spawnInProcess.registry().kill(taskId);
        if (!killed) {
            return new StopTaskResult(taskId, TaskType.IN_PROCESS_TEAMMATE.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        // [B3 停止标记] TaskStop 命中 teammate ⇒ 双写（内存 stoppedByUser/userStopCount + 磁盘
        //   <agentId>.stopped-by-user）。teammate 的 taskId ≠ agentId（taskId='t'+8，agentId=name@team），
        //   且 BackgroundTask.agentId 为 null ⇒ agentId 从 registry 的 taskState.identity() 取。
        markInProcessTeammateStoppedByUser(task, teammateAgentId);
        log.info("BackgroundTaskRunner.stopTask: in_process_teammate task {} killed (killInProcessTeammate taskId={})",
            taskId, taskId);
        return new StopTaskResult(taskId, TaskType.IN_PROCESS_TEAMMATE.getTypeString(), command, null);
    }

    /** teammate 的 agentId（{@code name@team}）· taskId ≠ agentId，只能从 taskState.identity 取。 */
    private String resolveTeammateAgentId(BackgroundTask task) {
        if (task == null || spawnInProcess == null) {
            return null;
        }
        return spawnInProcess.registry().get(task.id())
            .map(loop -> loop.taskState())
            .map(state -> state.identity())
            .map(identity -> identity.agentId())
            .orElse(null);
    }

    /**
     * teammate 的「被用户停止」双写 · 对齐 CC {@code Fat()}（内存，偏移 334311557）+
     * {@code <agentId>.stopped-by-user}（磁盘，偏移 325012255）。
     *
     * <p>只在 TaskStop 路径调用（系统侧 kill / 会话清理不写），否则模型之后的自动 resume 会被误拦。
     * 内存写幂等（已停不自增）；磁盘写幂等（CREATE_NEW / AlreadyExists 视为成功）。
     */
    private void markInProcessTeammateStoppedByUser(BackgroundTask task, String agentId) {
        if (task == null) {
            return;
        }
        if (agentId == null || agentId.isBlank()) {
            log.warn("BackgroundTaskRunner: teammate 停止标记无法定位 agentId（task={}），跳过双写", task.id());
            return;
        }
        try {
            if (stopMarkers != null) {
                int count = stopMarkers.markStopped(agentId);
                log.info("BackgroundTaskRunner: teammate 停止标记已写内存 agent={} userStopCount={}",
                    agentId, count);
            }
        } catch (Exception e) {
            log.warn("BackgroundTaskRunner: 写 teammate 内存停止标记失败 task={}: {}", task.id(), e.toString());
        }
        if (task.sessionId() == null) {
            return;
        }
        try {
            java.nio.file.Path sessionDir = sessionDirResolver.apply(task.sessionId());
            com.nexusai.application.agent.subagent.AgentTranscript
                .markStoppedByUser(sessionDir, task.sessionId(), agentId);
            log.info("BackgroundTaskRunner: teammate 停止标记已写磁盘 agent={} session={}",
                agentId, task.sessionId());
        } catch (Exception e) {
            log.warn("BackgroundTaskRunner: 写 teammate stopped-by-user 伴生文件失败 task={}: {}",
                task.id(), e.toString());
        }
    }

    /**
     * 主会话后台化任务停止（第 5 环）· 对齐 CC stopTask.ts:38-65（主会话任务与子代理任务同
     * type='local_agent'、同 registry ⇒ 同一 kill 命中；见 LocalMainSessionTask.ts:150 registerTask）。
     *
     * <p>四段式**逐段镜像** {@link #stopInProcessTeammateTask}（依赖守卫 → 归属判别 → 状态守卫 →
     * 委托 kill）：
     * <ol>
     *   <li>依赖 null 守卫 → {@code null}（未装配 ⇒ fail-closed 落回既有 NOT_FOUND，与 4 环同构）</li>
     *   <li>归属判别 → 非主会话任务 → {@code null}（交回后续分发路径）</li>
     *   <li>status 非 RUNNING → {@code NOT_RUNNING}</li>
     *   <li>委托 {@link MainSessionBackgroundService#killMainSessionTask(String)}：
     *       false → NOT_RUNNING；true → ok 结果</li>
     * </ol>
     *
     * <p><b>⭐ 判别器纪律（不可替换）</b>：主会话任务与 spawn 出来的子代理任务
     * <b>type 相同</b>（都是 {@link TaskType#LOCAL_AGENT}，TaskType.java:24）——
     * 判别它们<b>只能靠「在不在 mainSessionStore 里」</b>
     * （{@link TaskFrameworkService#getMainSessionTask(String)} :145-147，主会话注册时
     * {@code registerMainSessionTask} 双写的独立 store）。⛔ <b>不许</b>用 taskId 的 's' 前缀做
     * 字符串匹配 —— 那个前缀是 {@link MainSessionTaskState#generateMainSessionId()} 的**私有**实现
     * 常量（{@code MAIN_SESSION_ID_PREFIX}，private static final），按前缀判别等于把私有实现细节
     * 复制成第二个事实源（改常量即静默失配）。
     *
     * @param taskId 任务 id（主会话后台化为 's' 前缀 9 字符，但不依赖该形态判别）
     * @return 非主会话任务 / 服务未装配 → null（交由正常 not_found / 其他分发路径）；
     *         主会话任务 → 停止结果
     */
    private StopTaskResult stopMainSessionTask(String taskId) {
        if (mainSessionBackgroundService == null || frameworkService == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: 主会话后台化服务未装配, 跳过第 5 环分发 task={}", taskId);
            }
            return null;
        }
        // ② 归属判别 —— 唯一判据：在不在 mainSessionStore（⛔ 不是 type、⛔ 不是 's' 前缀）
        MainSessionTaskState state = frameworkService.getMainSessionTask(taskId).orElse(null);
        if (state == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: task {} 不在 mainSessionStore（非主会话后台化任务），第 5 环不认领",
                    taskId);
            }
            return null;
        }
        String command = state.description();
        if (state.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: 主会话任务 {} status={} 非 running (not_running)",
                    taskId, state.status().getStatusString());
            }
            return new StopTaskResult(taskId, TaskType.LOCAL_AGENT.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        boolean killed = mainSessionBackgroundService.killMainSessionTask(taskId);
        if (!killed) {
            // 真中断 / 终态置位未能完成（任务在守卫复检时已终态，或 kill 内部只改状态失败）——
            //   与本文件其余回退的 `!killed → NOT_RUNNING` 同构。
            log.warn("BackgroundTaskRunner.stopTask: 主会话任务 {} 停止未生效（killMainSessionTask 返回 false）"
                + " → 返回 not_running（任务可能已终态，或未真正中断）", taskId);
            return new StopTaskResult(taskId, TaskType.LOCAL_AGENT.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        log.info("BackgroundTaskRunner.stopTask: 主会话后台化任务 {} 已停止"
            + "（第 5 环：abortStream 真中断 + KILLED 终态 + emitTaskTerminatedSdk('stopped')）", taskId);
        return new StopTaskResult(taskId, TaskType.LOCAL_AGENT.getTypeString(), command, null);
    }

    /**
     * local_agent 任务停止「统一 store 回退」· 与 {@link #stopDreamTask} / {@link #stopRemoteAgentTask} /
     * {@link #stopMonitorMcpTask} / {@link #stopInProcessTeammateTask} 同构（类型判断 → store 查 →
     * 状态守卫 → 转发 kill）。
     *
     * <p>WHY（刀 3）：{@link #listAllTasks()} 的查表范围 = 本地 tasks ∪ framework store，而
     * {@link #stopTask} 入口只在本地 tasks 里查 ⇒ 只注册进统一 store 的 local_agent 会
     * 「列得出来、点停止必 404」（主会话后台化：MainSessionBackgroundService.registerMainSessionTask
     * → TaskFrameworkService.registerMainSessionTask，不经 {@link #spawn}）。前端 2s 轮询据此反复
     * 登记 ⇒ 永久幽灵卡片。本回退把这类任务收敛到确定的停止结果。
     *
     * <p>kill 转发 = {@link #killAsyncAgent(String, AsyncAgentResult)}，与 stopTask 内本地 tasks 分支的
     * LOCAL_AGENT 分发同源（CC stopTask.ts:65 LocalAgentTask.kill → killAsyncAgent，
     * LocalAgentTask.tsx:281-303），不另起范式。
     *
     * @param taskId local_agent 任务 id（= agentId.toString()，或主会话后台化 's' 前缀 id）
     * @return 非 local_agent 任务 / 未装配 → null（交回 not_found 路径）；local_agent 任务 → 停止结果
     */
    private StopTaskResult stopLocalAgentTask(String taskId) {
        if (frameworkService == null) {
            return null;
        }
        BackgroundTask task = frameworkService.getTask(taskId).orElse(null);
        if (task == null || task.type() != TaskType.LOCAL_AGENT) {
            return null;
        }
        String command = task.description();
        if (task.status() != BackgroundTaskStatus.RUNNING) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.stopTask: local_agent task {} status={} 非 running (not_running)",
                    taskId, task.status().getStatusString());
            }
            return new StopTaskResult(taskId, TaskType.LOCAL_AGENT.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        boolean killed = killAsyncAgent(taskId, null);
        if (!killed) {
            // fail-loud（不是静默降级）：killAsyncAgent 以 runner 本地 tasks 地图为权威
            //   （{@link #killAsyncAgent(String, AsyncAgentResult)} 首行 `tasks.get(taskId)`），而能走到本
            //   回退的 local_agent 按定义**不在**该地图里（在本地地图的早已被 stopTask 上方分支拦下）⇒
            //   store 报 running 时也会返回 false。此处与其余四个回退的 `!killed → NOT_RUNNING` 同构，
            //   但打 WARN 暴露之：主会话后台化任务当前**没有可用的中断通道**（R-1 待办：
            //   MainSessionBackgroundService.taskAbortSignals 无消费点，且 ChatController 调
            //   startBackgroundSession 时 abortFlag=null）⇒ 本回退只收敛「可停止性」判定，不代表已真正中断。
            log.warn("BackgroundTaskRunner.stopTask: local_agent task {} store 报 running 但 killAsyncAgent 未命中"
                + "（该任务仅在统一 store、无本地 tasks 条目 / 无 abortController）→ 返回 not_running；"
                + "真实中断通道（R-1）未接线，任务可能仍在后台运行", taskId);
            return new StopTaskResult(taskId, TaskType.LOCAL_AGENT.getTypeString(), command,
                StopTaskErrorCode.NOT_RUNNING);
        }
        markAsyncAgentStoppedByUser(task);
        log.info("BackgroundTaskRunner.stopTask: local_agent task {} killed (killAsyncAgent, 统一 store 回退)",
            taskId);
        return new StopTaskResult(taskId, TaskType.LOCAL_AGENT.getTypeString(), command, null);
    }

    /**
     * 用户显式停止 local_agent 时落「stopped-by-user」伴生标记 · 对齐 CC agent-stop sidecar
     * （{@code c4o.stoppedByUser = ".stopped-by-user"}）。
     *
     * <p><b>只在 TaskStop 路径调用</b>：系统侧 kill（会话结束、父 abort、团队解散）不写，
     * 否则模型之后的自动 resume 会被误拦。resume 侧读该标记的语义见
     * {@code ResumeService} 的 stoppedByUser 门。
     */
    private void markAsyncAgentStoppedByUser(BackgroundTask task) {
        if (task == null || task.agentId() == null) {
            return;
        }
        String agentId = task.agentId().toString();
        // [stop-double-write] 内存侧 · 对齐 CC Fat()：stoppedByUser=true + userStopCount+1（已停不重复加）。
        //   磁盘侧仍是 <agentId>.stopped-by-user；两侧都写才算「用户停止」被完整记录。
        try {
            if (stopMarkers != null) {
                stopMarkers.markStopped(agentId);
            }
        } catch (Exception e) {
            log.warn("BackgroundTaskRunner: 写内存 stoppedByUser 标记失败 task={}: {}", task.id(), e.toString());
        }
        if (task.sessionId() == null) {
            return;
        }
        try {
            java.nio.file.Path sessionDir = com.nexusai.application.agent.tool.SessionStorage
                .sessionProjectDir(task.sessionId());
            String agentIdHex = task.agentId();
            com.nexusai.application.agent.subagent.AgentTranscript
                .markStoppedByUser(sessionDir, task.sessionId(), agentIdHex);
        } catch (Exception e) {
            log.warn("BackgroundTaskRunner: 写 stopped-by-user 标记失败 task={}: {}", task.id(), e.toString());
        }
    }

    /**
     * Phase 3: owner-scoped 批 kill · 对齐 CC killShellTasksForAgent (killShellTasks.ts:53-76).
     *
     * <p>遍历所有 running task, 仅终止 agentId 匹配 + LOCAL_BASH 类型.
     * agentId=null 的 task (main-thread spawn) 不属于任何 agent, 不应被杀.
     *
     * <p>WHY: 之前 LocalShellTaskKiller.killShellTasksForAgent 无 agentId 守卫 (注释 74-75
     * 行明确), 会"全杀"所有 LOCAL_BASH. Phase 3 通过 BackgroundTask.agentId 字段做
     * owner-scoped 过滤, 对齐 CC fail-closed 语义.
     *
     * <p>[coordinator-align] 与 CC 同构的<b>两件事</b>（killShellTasks.ts:53-76 一个函数体）：
     * <ol>
     *   <li>杀：owner-scoped 终止 RUNNING 的 LOCAL_BASH 任务（上方循环）；</li>
     *   <li>收尸：{@code dequeueAllMatching(item -> agentId.equals(item.agentId()))} 清掉队列中
     *       归属该 agent 的滞留通知（CC :71-75）。第 2 步在循环<b>之外无条件</b>执行。</li>
     * </ol>
     * 只做第 1 步会留下孤儿通知（该 agent 的 query loop 已退出，主线程规则又捞不到 agentId!=null 的项）。
     *
     * @param agentId 拥有待终止 task 的 sub-agent UUID
     * @return 实际终止的 task 数（不含被收回的通知条数）
     */
    public int killShellTasksForAgent(String agentId) {
        if (agentId == null) {
            log.debug("BackgroundTaskRunner.killShellTasksForAgent: agentId=null, 跳过");
            return 0;
        }
        int killed = 0;
        List<String> toKill = new ArrayList<>();
        // 第一遍: 收集应杀的 taskId (避免 ConcurrentModification)
        for (BackgroundTask task : tasks.values()) {
            if (task.type() != TaskType.LOCAL_BASH) continue;
            if (task.status() != BackgroundTaskStatus.RUNNING) continue;
            if (task.agentId() == null) continue;
            if (!agentId.equals(task.agentId())) continue;
            toKill.add(task.id());
        }
        // 第二遍: 实际调 cancel (复用 cancel 的 KILLED + notification + destroyForcibly)
        for (String taskId : toKill) {
            if (cancel(taskId)) {
                killed++;
                log.info("BackgroundTaskRunner: orphaned bash task {} killed for agent {}",
                    taskId, agentId);
            }
        }
        log.info("BackgroundTaskRunner.killShellTasksForAgent: agent={} 终止 {} 个 task",
            agentId, killed);
        // [coordinator-align] 收尸：清掉队列里<b>归属该 agent</b> 的通知 · 对齐 CC
        //   killShellTasks.ts:71-75 {@code dequeueAllMatching(cmd => cmd.agentId === agentId)}。
        //   CC 原文注释：「Purge any queued notifications addressed to this agent — its query loop
        //   has exited and won't drain them. killTask fires 'killed' notifications asynchronously;
        //   drop the ones already queued and any that land later sit harmlessly (no consumer matches
        //   a dead agentId).」
        //   WHY 必须与上面的杀任务循环同批：①② 之前 shell task 的 agentId 恒 null ⇒ 本函数
        //   结构性 no-op（杀 0 个）；①② 之后它会真杀，而被杀任务经 markKilled 会入队一条归属该 agent
        //   的终止通知 —— 此时该 agent 的 query loop 已退出，主线程按 drainForQuery 规则
        //   （只捞 agentId==null）也捞不到 ⇒ 通知滞留成<b>没人消费的孤儿</b>（静默：不报错、白占队列）。
        //   ⚠ 谓词只按 agentId 精确匹配，<b>不得</b>退化成 dequeueAll（会误删别人/主线程的通知）。
        //   ⚠ 与 CC 一致：本句在杀任务循环<b>之外无条件</b>执行（killed==0 也执行）。
        List<NotificationQueue.QueueItem> orphaned =
            notificationQueue.dequeueAllMatching(item -> agentId.toString().equals(item.agentId()));
        if (!orphaned.isEmpty()) {
            log.info("BackgroundTaskRunner.killShellTasksForAgent: agent={} 同时收回 {} 条归属该 agent 的"
                + "滞留通知（其实例 query loop 已退出，再无消费者 · 对齐 CC killShellTasks.ts:75）",
                agentId, orphaned.size());
        }
        return killed;
    }

    /**
     * Phase 3: owner-scoped 批 kill monitor 任务 · 对齐 CC runAgent.ts:852-861
     * killMonitorMcpTasksForAgent（feature('MONITOR_TOOL') → MonitorMcpTask module）。
     *
     * <p>遍历统一 store 中所有 running monitor_mcp task, 仅终止 agentId 匹配者（monitor 任务注册于
     * TaskFrameworkService store，MonitorMcpTaskRunner.registerTask；agentId=null 的任务不属于任何
     * agent，不应被杀）。kill 语义：{@link MonitorMcpTaskRunner#stop()} → 流式循环退出 → killed +
     * notified + SDK 'stopped'。
     *
     * @param agentId 拥有待终止 monitor 任务的 sub-agent UUID
     * @return 实际终止的 monitor task 数
     */
    public int killMonitorMcpTasksForAgent(String agentId) {
        if (agentId == null || monitorMcpTaskRunner == null || frameworkService == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.killMonitorMcpTasksForAgent: agentId={} 或 runner={} 缺失, 跳过",
                    agentId, monitorMcpTaskRunner != null);
            }
            return 0;
        }
        int killed = 0;
        for (BackgroundTask task : frameworkService.listAll()) {
            if (task.type() != TaskType.MONITOR_MCP) continue;
            if (task.status() != BackgroundTaskStatus.RUNNING) continue;
            if (task.agentId() == null) continue;
            if (!agentId.equals(task.agentId())) continue;
            monitorMcpTaskRunner.stop();
            killed++;
            log.info("BackgroundTaskRunner: monitor task {} stopped for agent {}", task.id(), agentId);
        }
        log.info("BackgroundTaskRunner.killMonitorMcpTasksForAgent: agent={} 终止 {} 个 monitor 任务",
            agentId, killed);
        return killed;
    }

    /**
     * Phase 3: 原子 enqueueAgentNotification · 对齐 CC enqueueShellNotification
     *          (LocalShellTask.tsx:105-171).
     *
     * <p>防 TaskOutput + lifecycle 双路径重复通知: 首次调用返回 true + enqueue + notified=true;
     * 重复调用返回 false (notified 守卫短路), 不重复 enqueue.
     *
     * @param taskId task id
     * @return true 首次调用 (实际 enqueue); false 重复调用 (已 notified) 或 task 不存在
     */
    public boolean enqueueAgentNotification(String taskId) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null) {
            log.debug("BackgroundTaskRunner.enqueueAgentNotification: task {} 不存在", taskId);
            return false;
        }
        // 原子 CAS 守卫: notified=true 短路 (CC LocalShellTask.tsx:156-159)
        if (current.notified()) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.enqueueAgentNotification: task {} 已 notified, 跳过",
                    taskId);
            }
            return false;
        }
        BackgroundTask notified = current.withNotified();
        tasks.put(taskId, notified);

        String xml = TaskNotificationBuilder.buildEnqueueShellNotification(notified, 0);
        notificationQueue.enqueuePendingNotification(
            new NotificationQueue.QueueItem(xml, "task-notification",
                null,
                // [coordinator-align] agentId 归属：本入口按 taskId 通用取任务（bash/agent 皆可），
                //   归属一律以 task 自身 agentId 为准；主会话任务 → null 不编造。
                notified.agentId() != null ? notified.agentId().toString() : null,
                null, false, null, false, null, notified.sessionId()));
        if (log.isDebugEnabled()) {
            log.debug("BackgroundTaskRunner.enqueueAgentNotification: task {} notified",
                taskId);
        }
        return true;
    }

    // ════════════════════════════════════════════════════════════════════
    // CRON-D4: teammate 按 agentId 查找 · 对齐 CC findTeammateTaskByAgentId
    // (InProcessTeammateTask.tsx:92-108)
    // ════════════════════════════════════════════════════════════════════

    /**
     * CRON-D4: 按 teammate agentId 查找 IN_PROCESS_TEAMMATE 任务 ·
     * 对齐 CC findTeammateTaskByAgentId (Open-ClaudeCode/src/tasks/
     * InProcessTeammateTask/InProcessTeammateTask.tsx:92-108).
     *
     * <p>CC 语义（:95-107）：
     * <pre>
     * for (const task of Object.values(tasks)) {
     *   if (isInProcessTeammateTask(task) && task.identity.agentId === agentId) {
     *     if (task.status === 'running') return task   // :98-99 running 优先
     *     if (!fallback) fallback = task                // :102-104 首匹配兜底
     *   }
     * }
     * return fallback                                   // :107 无则 undefined
     * </pre>
     *
     * <p>等价不变量：
     * <ul>
     *   <li>类型过滤：Java {@code type == IN_PROCESS_TEAMMATE} 等价 CC
     *       {@code isInProcessTeammateTask}（TaskType.java:25 已存在）</li>
     *   <li>agentId 匹配：CC {@code task.identity.agentId === agentId}（string 相等）。
     *       Java {@code BackgroundTask.agentId} 为 {@code @Nullable UUID}（BackgroundTask.java:79）
     *       → 用 {@code toString()} 与入参 String 比较（入参为 null 直接返回 null，fail-closed）</li>
     *   <li>running 优先 return；否则首匹配 fallback（<b>可能为 terminal</b>——
     *       terminal 过滤由调用方 onFireTask 等价逻辑承担，CC useScheduledTasks.ts:97
     *       {@code !isTerminalTaskStatus(teammate.status)}）</li>
     *   <li>无匹配返回 null（CC :107 undefined 等价）</li>
     * </ul>
     *
     * <p>WHY（意图）：AgentJob fire 按 {@code dto.agentId()} 路由到 teammate 时，
     * 若存在多个同 agentId 的任务（旧 killed 任务未 evict + 新 running 任务并存），
     * running 优先避免把 prompt 注入死任务（CC :96-99 注释 "Prefer running tasks in case
     * old killed tasks still exist"）。
     *
     * @param agentId teammate agentId（ScheduleDto.agentId 透传，String）
     * @return 匹配的 teammate 任务（running 优先，否则首匹配兜底）；无匹配/入参 null → null
     */
    public BackgroundTask findTeammateByAgentId(String agentId) {
        if (agentId == null) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.findTeammateByAgentId: agentId=null, 直接返回 null");
            }
            return null;
        }
        // [Fix-Cron] 权威真源 = TaskFrameworkService.store（生产 registry.register 的落点）∪
        //   本 runner 私有 tasks（兼容未走 registry 的旧路径/旧测试）。按 task.id() 去重，
        //   ⛔ 私有 map 不得作为唯一来源：生产 IN_PROCESS_TEAMMATE 注册在 framework store 里，
        //   只查 tasks 会把活体 teammate 误判为不存在 → cron 被当孤儿删除。
        Map<String, BackgroundTask> candidates = new LinkedHashMap<>();
        if (frameworkService != null) {
            for (BackgroundTask task : frameworkService.listAll()) {
                if (task != null && task.id() != null) {
                    candidates.putIfAbsent(task.id(), task);
                }
            }
        }
        for (BackgroundTask task : tasks.values()) {
            if (task != null && task.id() != null) {
                candidates.putIfAbsent(task.id(), task);
            }
        }
        BackgroundTask fallback = null;
        for (BackgroundTask task : candidates.values()) {
            // CC :95 isInProcessTeammateTask(task) && task.identity.agentId === agentId
            if (task.type() != TaskType.IN_PROCESS_TEAMMATE) continue;
            // [Fix-Cron] agentId 槽可能为空（旧注册/未携带），回落到 registry 中真实 loop 的 identity；
            //   仍取不到则无法证明归属，跳过（不裸名全局匹配）。
            String taskAgentId = task.agentId() != null
                ? task.agentId() : resolveTeammateAgentId(task);
            if (taskAgentId == null) continue;
            // 与 registry.findByAgentId:221 同口径（大小写不敏感）。
            if (!agentId.equalsIgnoreCase(taskAgentId)) continue;
            // CC :98-99 running 优先
            if (task.status() == BackgroundTaskStatus.RUNNING) {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.findTeammateByAgentId: 命中 running teammate "
                            + "task={} agentId={}", task.id(), agentId);
                }
                return task;
            }
            // CC :102-104 首匹配兜底
            if (fallback == null) {
                fallback = task;
            }
        }
        if (fallback != null && log.isDebugEnabled()) {
            log.debug("BackgroundTaskRunner.findTeammateByAgentId: 命中首匹配兜底 task={} agentId={}",
                fallback.id(), agentId);
        }
        return fallback;
    }

    /**
     * [Fix-Cron] 按 taskId 只读解析真实 teammate 身份（name@team/parentSessionId）。
     *
     * <p>数据源 = 已有 {@link #spawnInProcess} 注入的 {@link InProcessTeammateTaskRegistry}：
     * {@code taskId -> registry.get(taskId) -> loop.taskState().identity()}。不注册/不清理、
     * 不新增 Bean 依赖，避免 AgentJob 与 team 组件形成循环依赖。
     *
     * @param taskId 任务 id（BackgroundTask.id）
     * @return 真实身份；未装配/未知 taskId → empty
     */
    public Optional<TeammateIdentity> resolveTeammateIdentity(String taskId) {
        if (spawnInProcess == null || taskId == null) {
            return Optional.empty();
        }
        InProcessTeammateTaskRegistry registry = spawnInProcess.registry();
        if (registry == null) {
            return Optional.empty();
        }
        return registry.get(taskId)
            .map(AutonomousAgentLoop::taskState)
            .map(InProcessTeammateTaskState::identity);
    }

    // ════════════════════════════════════════════════════════════════════
    // Phase A 任务 1: async agent 终态 API (completeAsyncAgent / failAsyncAgent)
    // 对齐 CC LocalAgentTask.tsx:197-262 lifecycle → terminal state
    // ════════════════════════════════════════════════════════════════════

    /**
     * Phase A 任务 1: 完成 async agent task · 原子 CAS 推进到 COMPLETED.
     *
     * <p>语义:
     * <ul>
     *   <li>status==RUNNING → 写入 outputFile + 推进 COMPLETED + enqueue 通知 + evict</li>
     *   <li>status!=RUNNING (已被 kill/fail/duplicate complete) → CAS 守卫短路, 返回当前 task, 不重复 enqueue</li>
     *   <li>task 不存在 → 抛 IllegalStateException</li>
     * </ul>
     *
     * <p>WHY CAS: worker 完成回调与 cancel()/killAsyncAgent() 并发时, 简单 get+put 会导致
     * "kill 写 KILLED 后 worker 覆盖 COMPLETED" 的 race. 这里用
     * {@link ConcurrentMap#computeIfPresent(Object, java.util.function.BiFunction)} 保证
     * 读-改-写原子, killAsyncAgent 先写 KILLED 后 worker compute 会读出 KILLED 并短路.
     *
     * @param taskId task id (= agentId.toString())
     * @param result  agent 结果 (summary 写入 outputFile)
     * @return 终态后的 task (CAS 守卫时返回当前未变 task)
     */
    public BackgroundTask completeAsyncAgent(String taskId, AsyncAgentResult result) {
        return transitionToTerminal(taskId, BackgroundTaskStatus.COMPLETED, result);
    }

    /**
     * Phase A 任务 1: 失败 async agent task · 原子 CAS 推进到 FAILED.
     *
     * <p>封装为 {@link AsyncAgentResult#failure(String, String)} 后走同一
     * {@link #transitionToTerminal} 通道. summary 字段写入 outputFile 作为错误描述.
     */
    public BackgroundTask failAsyncAgent(String taskId, String error) {
        return transitionToTerminal(taskId, BackgroundTaskStatus.FAILED,
            AsyncAgentResult.failure(error, taskId));
    }

    /**
     * Phase A 任务 1: 原子 CAS 终态化 · 被 completeAsyncAgent / failAsyncAgent 复用.
     *
     * <p>执行顺序:
     * <ol>
     *   <li>CAS 外: 取 task 快照, 写 summary 到 outputFile (无锁, 失败仅 log.warn)</li>
     *   <li>CAS 内 (computeIfPresent): 仅做 withStatus + withEndTime + withNotified</li>
     *   <li>CAS 外, 仅 CAS 推进成功时: frameworkService.updateTaskState + 通知 + evict</li>
     * </ol>
     *
     * <p>WHY 文件 I/O 移出 CAS lambda: 持锁时间 = 文件 I/O 时间会阻塞同一 bucket 的
     * map 操作, 加剧 killAsyncAgent 与 completeAsyncAgent 的 race. 移出后, 即使 file
     * 写完后 CAS 被 kill 抢先短路, reader 看到 KILLED 时 outputFile 已含 summary
     * (记录"worker 已完成但被 kill 抢先"的事实).
     *
     * <p>CAS 守卫短路时: 跳过全部外发副作用, 仅返回当前 task (避免重复通知).
     */
    private BackgroundTask transitionToTerminal(String taskId,
            BackgroundTaskStatus next, AsyncAgentResult result) {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalStateException("task not found: " + taskId);
        }
        BackgroundTask prevSnapshot;
        BackgroundTask finalTask;
        boolean advanced;
        synchronized (localAgentLockFor(taskId)) {
            BackgroundTask current = tasks.get(taskId);
            if (current == null) {
                throw new IllegalStateException("task not found: " + taskId);
            }
            prevSnapshot = current;
            if (current.status() != BackgroundTaskStatus.RUNNING) {
                finalTask = current;
                advanced = false;
            } else {
                long now = System.currentTimeMillis();
                finalTask = current
                    .withStatus(next)
                    .withEndTime(now)
                    .withResult(result != null && result.summary() != null && !result.summary().isBlank()
                        ? result.summary() : null)
                    .withError(next == BackgroundTaskStatus.FAILED && result != null && result.summary() != null
                        ? result.summary() : null)
                    .withNotified();
                tasks.put(taskId, finalTask);
                if (frameworkService != null) {
                    frameworkService.updateTaskState(taskId, finalTask);
                    frameworkService.evictTerminalTask(taskId);
                }
                taskAbortControllers.remove(taskId);
                advanced = true;
            }
        }
        if (!advanced) {
            if (log.isDebugEnabled()) {
                log.debug("BackgroundTaskRunner.transitionToTerminal: task {} 已非 RUNNING (status={}), CAS 短路",
                    taskId, finalTask.status().getStatusString());
            }
            return finalTask;
        }
        // 锁外推进外发副作用，仅使用锁内捕获的 finalTask 快照
        if (notificationQueue != null) {
            String xml = TaskNotificationBuilder.buildEnqueueAgentNotification(
                finalTask, result, finalTask.worktreePath(), finalTask.worktreeBranch());
            log.debug("[notify-trace] enqueue 前 task={} next={} session={} queueSize={} prevStatus={}",
                    taskId, next, finalTask.sessionId(), notificationQueue.size(), prevSnapshot.status());
            notificationQueue.enqueuePendingNotification(
                new NotificationQueue.QueueItem(xml, "task-notification",
                    null,
                    null,
                    null, false, null, false, null, finalTask.sessionId()));
            log.debug("[notify-trace] enqueue 后 task={} queueSize={}", taskId, notificationQueue.size());
        }

        emitTerminatedSdk(finalTask);

        log.info("BackgroundTaskRunner.{}: task {} 推进到 {} (endTime={})",
            next == BackgroundTaskStatus.COMPLETED ? "completeAsyncAgent" : "failAsyncAgent",
            taskId, next.getStatusString(), finalTask.endTime());
        return finalTask;
    }


    /**
     * Phase 3: TaskOutput 阻塞查询 · 对齐 CC TaskOutputTool.tsx:118-143.
     *
     * @param taskId    task id
     * @param blocking  true 阻塞直到 terminal 或 timeout; false 立即返回当前状态
     * @param timeoutMs 最大阻塞时间 (ms), blocking=true 时有效
     * @return TaskOutput 包装 (含 status, content, timedOut, found)
     */
    public TaskOutput getOutput(String taskId, boolean blocking, long timeoutMs) {
        BackgroundTask task = resolveOutputTask(taskId);
        if (task == null) {
            // 未找到: 返回 PENDING + found=false
            return new TaskOutput(taskId, null, null, null,
                BackgroundTaskStatus.PENDING, "", true, false,
                null, null, null, null);
        }
        if (!blocking) {
            // 立即返回当前状态
            String content = readTaskOutput(taskId);
            return new TaskOutput(taskId, task.type().getTypeString(), task.description(),
                task.outputFile(), task.status(), content, false, true,
                task.exitCode(), task.error(), task.prompt(), task.result());
        }
        // blocking=true: 轮询直到 terminal 或 timeout
        long deadline = System.currentTimeMillis() + timeoutMs;
        String content = "";
        while (System.currentTimeMillis() < deadline) {
            BackgroundTask current = resolveOutputTask(taskId);
            if (current == null) {
                return new TaskOutput(taskId, null, null, null,
                    BackgroundTaskStatus.PENDING, "", true, false,
                    null, null, null, null);
            }
            if (current.status().isTerminal()) {
                content = readTaskOutput(taskId);
                return new TaskOutput(taskId, current.type().getTypeString(), current.description(),
                    current.outputFile(), current.status(), content, false, true,
                    current.exitCode(), current.error(), current.prompt(), current.result());
            }
            content = readTaskOutput(taskId);
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new TaskOutput(taskId, current.type().getTypeString(), current.description(),
                    current.outputFile(), current.status(), content, true, true,
                    current.exitCode(), current.error(), current.prompt(), current.result());
            }
        }
        // timeout
        BackgroundTask finalState = resolveOutputTask(taskId);
        return new TaskOutput(taskId,
            finalState != null ? finalState.type().getTypeString() : null,
            finalState != null ? finalState.description() : null,
            finalState != null ? finalState.outputFile() : null,
            finalState != null ? finalState.status() : BackgroundTaskStatus.PENDING,
            content, true, true,
            finalState != null ? finalState.exitCode() : null,
            finalState != null ? finalState.error() : null,
            finalState != null ? finalState.prompt() : null,
            finalState != null ? finalState.result() : null);
    }

    /**
     * Phase 3: 测试辅助 — 将 task 标记为终态 (无实际子进程) · 仅供测试使用.
     *
     * <p>生产代码应通过 cancel() 或 task 完成自然进入终态.
     */
    public void markTerminalState(String taskId, BackgroundTaskStatus terminalStatus) {
        BackgroundTask current = tasks.get(taskId);
        if (current == null) return;
        BackgroundTask updated = current
            .withStatus(terminalStatus)
            .withEndTime(System.currentTimeMillis());
        tasks.put(taskId, updated);
        // 测试辅助不设 notified → CC 语义：终态 && not-notified 不 evict（保留在 store）
        frameworkService.updateTaskState(taskId, updated);
    }

    /**
     * Phase 3: TaskOutput 阻塞查询结果 · 对齐 CC TaskOutputTool.tsx 输出 schema.
     *
     * @param taskId      task id
     * @param taskType    任务类型串（CC TaskOutput.task_type，如 'local_bash'/'in_process_teammate'；
     *                    found=false 时为 null）
     * @param description 任务描述（CC TaskOutput.description；found=false 时为 null）
     * @param outputFile  任务输出文件绝对路径（CC formatTaskOutput 截断头；found=false 时为 null）
     * @param status      任务状态 (查询时刻)
     * @param content     当前输出内容
     * @param timedOut    true 阻塞查询超时; false 未超时
     * @param found       true task 找到; false 未找到
     * @param exitCode    [IMP-G] G25① CC TaskOutput.exitCode（local_bash result.code；无 → null）
     * @param error       [IMP-G] G25① CC TaskOutput.error（local_agent error；无 → null）
     * @param prompt      [IMP-G] G25① CC TaskOutput.prompt（local_agent/remote prompt；无 → null）
     * @param result      [IMP-G] G25① CC TaskOutput.result（local_agent clean result；无 → null）
     */
    public record TaskOutput(
        String taskId,
        String taskType,
        String description,
        String outputFile,
        BackgroundTaskStatus status,
        String content,
        boolean timedOut,
        boolean found,
        @Nullable Integer exitCode,
        @Nullable String error,
        @Nullable String prompt,
        @Nullable String result
    ) {
        /** 8 参兼容构造器（G25① 前调用方/测试桩）· 4 跟踪字段缺省 null。 */
        public TaskOutput(String taskId, String taskType, String description, String outputFile,
                          BackgroundTaskStatus status, String content, boolean timedOut, boolean found) {
            this(taskId, taskType, description, outputFile, status, content, timedOut, found,
                 null, null, null, null);
        }
    }

    /**
     * 终态 task_notification SDK 事件 — 对齐 CC emitTaskTerminatedSdk（sdkEventQueue.ts:114-134）。
     *
     * <p>CC status 串：'completed' | 'failed' | 'stopped'。summary 用 task.description
     * （对齐 CC stopTask.ts:90 summary: task.description）；outputFile 透传 Java 输出文件路径
     * （CC 直接发射路径缺省 ''，因正常 XML 解析路径会填 output_file；Java 无该解析，透传更有用）。
     * sdkEventQueue 为 null（测试直构）时静默跳过。
     *
     * <p><b>[单通道出站] 本方法只有一条出站路径 = {@link SdkEventQueue#emitTaskTerminatedSdk}
     * （入队即投递）</b>：队列桶是唯一出口，投递由装配侧投递器在<b>入队点</b>完成。原先并行的
     * 「STOMP 直推」已删除（它是双投来源）—— 详见本方法方法体内注释。
     * <b>空会话键不再由本方法自带守卫</b>：三分判据（null / blank / NO_SESSION 哨兵 ⇒ fail-loud 丢弃）
     * 单点在 {@link SdkEventQueue#enqueueSdkEvent}，出站 session_id 恒非空。
     */
    private void emitTerminatedSdk(BackgroundTask task) {
        if (sdkEventQueue == null) {
            return;
        }
        String status = switch (task.status()) {
            case COMPLETED -> "completed";
            case FAILED -> "failed";
            case KILLED -> "stopped";
            default -> {
                if (log.isDebugEnabled()) {
                    log.debug("BackgroundTaskRunner.emitTerminatedSdk: task {} status={} 非终态, 跳过",
                        task.id(), task.status().getStatusString());
                }
                yield null;
            }
        };
        if (status == null) {
            return;
        }
        // C2 · 会话归属：task 自带的创建会话（task.sessionId()，注册时显式装入）
        sdkEventQueue.emitTaskTerminatedSdk(task.sessionId(), task.id(), status,
            new SdkEventQueue.TaskTerminatedOpts(task.toolUseId(), task.description(),
                task.outputFile(), null));
        // [单通道出站] 此处原有的「STOMP 直推 /topic/tasks」整段已删除 —— 投递已**前移到入队点**
        //   （SdkEventQueue.enqueueSdkEvent 取走整桶 → TaskConfiguration 装配的投递器出站）。
        //   保留直推 = 双投来源：会话正在跑 turn 时，入队那条会在下一个 turn 顶部 drain 再推一次
        //   ⇒ 同一终态推两次（前端 toast 不幂等 ⇒ 弹两次）。删除后**一条通道同时覆盖活跃与空闲会话**，
        //   且正常路径下同一批事件只被取走一次。
        //   ⚠️ 「不可能重复」是**过头断言**，此处显式收回：SdkEventQueue.deliverNow 自己登记的
        //   **requeue-after-send 残余窗口**（出站已写出后投递器才抛 ⇒ 回灌 ⇒ 该批被再取一次）
        //   是结构上真实存在的重复路径，它以「罕见重复」换「投递器一挂不静默丢」。
        //   ⛔ 后人不要拿这句当保证去做删除或简化。
        //   对齐 CC 2.1.281「取一次、同一批喂一处」（exe 偏移约 220592956 的 drain 实现
        //   + 220593897 的 `drain:Bo` 安装点 + 220377666 的 Cf/Tke 入队监听器注册）。
        //   ⚠️ 空会话键的守卫**没有丢**：它现在唯一落在 SdkEventQueue.enqueueSdkEvent 的三分判据
        //   （null / blank / NO_SESSION 哨兵 ⇒ fail-loud 丢弃 ⇒ 连投递机会都没有），与出站契约
        //   「session_id 恒非空」同口径。
    }

    // [IMPL-10] DEL-L03-02: hookRegistry 注入 + TaskCompleted/TeammateIdle 发射已删除
    //   （CC 无 background-task 完成触发路径，stopHooks.ts turn-end 内联）
}
