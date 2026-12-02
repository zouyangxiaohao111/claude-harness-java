package com.nexusai.application.agent.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.agent.SessionCwdHolder;
import com.nexusai.application.agent.api.AnalyticsTracker;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.SubagentExecutor;
import com.nexusai.application.agent.workflow.persistence.WorkflowRunPersistence;
import com.nexusai.application.agent.workflow.progress.ProgressStore;
import com.nexusai.application.agent.workflow.progress.RunProgress;
import com.nexusai.application.agent.workflow.worktree.AgentWorktreeManager;
import com.nexusai.common.SessionProjectRoot;
import com.nexusai.infra.exception.NotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * workflow 域「槽收敛」守护 · 对齐 CC {@code src/workflow/ports.ts:54-60} + {@code persistence.ts:32-34}。
 *
 * <p><b>WHY（这道断言为什么重要 · CLAUDE.md 规则 9）</b>：CC 在 {@code bootstrap/state.ts:496-508}
 * 把 projectRoot 定义为「<b>不</b>随 mid-session EnterWorktreeTool 重锚的项目身份根」，
 * 并明令 workflow 的 host cwd 与 journal runsDir <b>必须同根</b>：
 * <blockquote>
 * 「Use projectRoot rather than getCwd(): shares the same root as journalStore's runsDir, otherwise
 * named workflow resolution and journal persistence <b>diverge</b> when the user enters a
 * worktree/sub-directory.」(ports.ts:54-60)
 * </blockquote>
 * 本仓对应 projectRoot 的槽是 {@link SessionProjectRoot}（唯一写入方 = 项目绑定 / run 入口冻结 /
 * DB 回源；⛔ <b>不经</b> {@code EnterWorktreeTool} 写）。另有两条「可变」槽会被 worktree / bash
 * {@code cd} 挪走：{@code SessionCwdHolder.get}（= CC getCwd）与
 * {@code SessionCwdHolder.getOriginalCwd}（= CC getOriginalCwd，EnterWorktreeTool 会重锚）。
 *
 * <p>若 workflow 的脚本解析/宿主 cwd/journal 落在那两条可变槽上，则「脚本去哪找」与
 * 「运行记录存哪」在<b>进入 worktree 或子目录后分叉</b> —— 用户看到的现象是「同一个 workflow
 * 在 worktree 里跑，journal 却写到了别处 / 命名 workflow 突然找不到」。本类把「三者同根」
 * 钉成可执行断言：造出<b>三槽分叉</b>的现场，只有全部锚 {@link SessionProjectRoot} 才通过。
 *
 * <p><b>造现场手法</b>：{@code SessionProjectRoot} = A（项目根，命名 workflow 只放这里），
 * 两条可变槽 = B（模拟 worktree/cd 之后的目录，⛔ 不含任何 workflow 文件）。
 * ⇒ 任何一处仍读可变槽，都会落到 B ⇒ 断言必红。
 */
class WorkflowProjectRootConvergenceTest {

    /** 命名 workflow 名（放在 A 的 workflows 目录下；B 下刻意不放）。 */
    private static final String PROBE_NAME = "p10aProbe";

    /** fake TaskRegistrar 的哨兵消息：跑到 register 即证明「脚本解析已成功」。 */
    private static final String REGISTER_SENTINEL = "P10A_PROBE_REGISTER_REACHED";

    private static final String SESSION_ID = "sess-p10a-convergence";

    private Path projectRoot;   // A：会话项目根（CC getProjectRoot 槽）
    private Path divergedCwd;   // B：worktree / bash cd 之后的目录（两条可变槽）

    @BeforeEach
    void setUp() throws IOException {
        projectRoot = Files.createTempDirectory("p10a-rootA-");
        divergedCwd = Files.createTempDirectory("p10a-divergedB-");

        // A 下放一个命名 workflow（B 下不放 —— 落 B 就找不到）
        Path workflows = projectRoot.resolve(WorkflowConstants.workflowDirName());
        Files.createDirectories(workflows);
        Files.writeString(workflows.resolve(PROBE_NAME + ".js"),
                "export const meta = { name: '" + PROBE_NAME + "', description: 'p10a probe' }\nreturn 1");

        // 三槽刻意分叉：项目根 = A；getCwd 槽 + getOriginalCwd 槽 = B
        SessionProjectRoot.setForSession(SESSION_ID, projectRoot.toString());
        SessionCwdHolder.set(SESSION_ID, divergedCwd.toString());
        SessionCwdHolder.setOriginalCwd(SESSION_ID, divergedCwd.toString());
    }

    @AfterEach
    void tearDown() {
        SessionProjectRoot.clearSession(SESSION_ID);
        SessionCwdHolder.clear(SESSION_ID);
        SessionCwdHolder.clearOriginalCwd(SESSION_ID);
        deleteRecursively(projectRoot);
        deleteRecursively(divergedCwd);
    }

    // ═══════════════ 三者同根（CC ports.ts:54-60 + persistence.ts:32-34） ═══════════════

    @Test
    @DisplayName("journal runsDir 锚会话项目根（CC getRunsDir() = join(getProjectRoot(), ...)）")
    void journalRunsDirAnchorsProjectRoot() {
        assertEquals(realProjectRoot() + "/" + WorkflowConstants.workflowRunsDir(),
                WorkflowPortsImpl.defaultRunsDir(SESSION_ID),
                "journal runsDir 必须 = <projectRoot>/<WORKFLOW_RUNS_DIR>；落到 worktree/cd 槽 ⇒ "
                        + "「脚本去哪找」与「记录存哪」分叉（ports.ts:54-60 明令避免的 desync）");
    }

    @Test
    @DisplayName("hostFactory 的 host.cwd 锚会话项目根（不是 worktree/bash cd 那条槽）")
    void hostFactoryCwdAnchorsProjectRoot() {
        WorkflowHostContext host = ports().hostFactory()
                .create(new HostFactory.HostFactoryArgs(toolUseContext(), null, null));

        assertEquals(realProjectRoot(), host.cwd(),
                "host.cwd 必须与 journal runsDir 同根 = projectRoot（ports.ts:55-59）；"
                        + "CC 明确「the engine's internal ctx.cwd is only used for resolution (scriptPath/name)」");
    }

    @Test
    @DisplayName("WorkflowServiceImpl launch 的脚本解析基准锚会话项目根（命名 workflow 只在 A 下）")
    void serviceLaunchResolvesScriptFromProjectRoot() {
        WorkflowService service = newService();

        // 解析成功才会走到 taskRegistrar.register（哨兵抛）；解析失败则是 "Named workflow ... not found"。
        // projectRoot 形参 = null ⇒ 调用方未解析 ⇒ 本方法按会话解析（这条腿也必须锚 projectRoot）。
        ExecutionException ex = assertThrows(ExecutionException.class, () -> service
                .launch(probeInput(), toolUseContext(), null, null).get());

        assertFalse(String.valueOf(ex.getCause().getMessage()).contains("not found"),
                "命名 workflow 只在 projectRoot(A) 下 ⇒ 解析基准必须是 A；实得失败："
                        + ex.getCause().getMessage());
        assertTrue(String.valueOf(ex.getCause().getMessage()).contains(REGISTER_SENTINEL),
                "解析通过后必须到达 register 哨兵；实得：" + ex.getCause().getMessage());
    }

    @Test
    @DisplayName("[P10a · D3] 同链只解析一次：形参 projectRoot 优先于会话解析（⛔ 不第二次解析）")
    void launchHonoursCallerResolvedProjectRoot() {
        // 造「两次解析会得到不同答案」的现场：会话根 = B（无 workflow），形参 = A（有 workflow）。
        // ⇒ 只有真正采用调用方下传值（而不是再按会话解析一次）才解析得到。
        SessionProjectRoot.clearSession(SESSION_ID);
        SessionProjectRoot.setForSession(SESSION_ID, divergedCwd.toString());

        ExecutionException ex = assertThrows(ExecutionException.class, () -> newService()
                .launch(probeInput(), toolUseContext(), null, realProjectRoot()).get());

        assertTrue(String.valueOf(ex.getCause().getMessage()).contains(REGISTER_SENTINEL),
                "形参（A，有 workflow）必须优先于会话解析（B，无 workflow）—— 实得："
                        + ex.getCause().getMessage());
    }

    // ═══════════════ W1-W5 会话归属隔离 + 读写目录统一 ═══════════════

    @Test
    @DisplayName("[W1-W5] 两会话/两临时 runsDir：列表隔离（含 RUNNING 与旧 run）+ 跨会话 get/kill 拒绝")
    void sessionIsolation_listGetKill_hidesCrossSessionAndLegacyRuns() throws Exception {
        Path projA = Files.createTempDirectory("wf-iso-a-");
        Path projB = Files.createTempDirectory("wf-iso-b-");
        try {
            Path runsDirA = projA.resolve(WorkflowConstants.workflowRunsDir());
            Path runsDirB = projB.resolve(WorkflowConstants.workflowRunsDir());
            String sessA = "sess-iso-A";
            String sessB = "sess-iso-B";

            ProgressBus bus = new ProgressBus();
            ProgressStore store = new ProgressStore(bus);
            List<String> killedIds = new ArrayList<>();
            RecordingPorts recordingPorts = new RecordingPorts(bus, "r-a-running", killedIds);
            Function<String, String> resolver = sid -> sessA.equals(sid) ? runsDirA.toString()
                    : (sessB.equals(sid) ? runsDirB.toString() : null);
            WorkflowServiceImpl service = new WorkflowServiceImpl(recordingPorts, store, null, resolver, bus, null);

            WorkflowRunPersistence disk = new WorkflowRunPersistence(() -> null);
            disk.writeRunState(runsDirA.toString(), sampleRun("r-a-done", RunProgress.Status.COMPLETED, 300L, sessA));
            disk.writeRunState(runsDirA.toString(), sampleRun("r-legacy-a", RunProgress.Status.COMPLETED, 250L, null));
            disk.writeRunState(runsDirB.toString(), sampleRun("r-b-done", RunProgress.Status.COMPLETED, 200L, sessB));
            disk.writeRunState(runsDirB.toString(), sampleRun("r-legacy-b", RunProgress.Status.COMPLETED, 150L, null));

            // A 的 RUNNING run（内存中，未落盘）
            store.hydrate(sampleRun("r-a-running", RunProgress.Status.RUNNING, 400L, sessA));

            // 1) A 的列表：只含 A 的 RUNNING 与 completed，不含 B 与旧 run（null owner）
            List<String> listA = service.listRunsForSession(sessA).stream().map(RunProgress::runId).toList();
            assertEquals(List.of("r-a-running", "r-a-done"), listA);

            // 2) B 的列表：不含 A 的 completed、不含 A 的 RUNNING、不含旧 run（删掉归属判断此处必红）
            List<String> listB = service.listRunsForSession(sessB).stream().map(RunProgress::runId).toList();
            assertEquals(List.of("r-b-done"), listB);

            // 3) sessionId 为空/空白 → 空列表，不回落全局
            assertTrue(service.listRunsForSession(null).isEmpty());
            assertTrue(service.listRunsForSession("   ").isEmpty());

            // 4) B 调 get/kill A 的 run（含 RUNNING 与 completed）一律被拒
            assertNull(service.getRunAsync("r-a-running", sessB).join());
            assertNull(service.getRunAsync("r-a-done", sessB).join());
            assertFalse(service.killForSession("r-a-running", sessB));
            assertFalse(service.killForSession("r-a-done", sessB));
            assertTrue(killedIds.isEmpty(), "跨会话 kill 不得下发 taskRegistrar.kill");

            // 5) 旧 run（ownerSessionId=null）对本会话同样被拒（方案 A）
            assertNull(service.getRunAsync("r-legacy-a", sessA).join());
            assertFalse(service.killForSession("r-legacy-a", sessA));
            assertTrue(killedIds.isEmpty());

            // 6) 归属会话本人可 get / kill
            assertNotNull(service.getRunAsync("r-a-done", sessA).join());
            assertTrue(service.killForSession("r-a-running", sessA));
            assertEquals(List.of("r-a-running"), killedIds);
        } finally {
            deleteRecursively(projA);
            deleteRecursively(projB);
        }
    }

    @Test
    @DisplayName("[W1/W4] launch 持久化 ownerSessionId 且 script.js 与 state.json 统一落盘到发起会话项目 runsDir")
    void launch_unifiesScriptAndStateDirWithOwnerSessionId() throws Exception {
        Path projA = Files.createTempDirectory("wf-unify-a-");
        Path fallbackDir = Files.createTempDirectory("wf-unify-default-");
        try {
            String sessA = "sess-unify-A";
            Path expectedRunsDir = projA.resolve(WorkflowConstants.workflowRunsDir());
            ProgressBus bus = new ProgressBus();
            ProgressStore store = new ProgressStore(bus);
            RecordingPorts recordingPorts = new RecordingPorts(bus, "r-unify-1", new ArrayList<>());
            Function<String, String> resolver = sid -> sessA.equals(sid)
                    ? expectedRunsDir.toString()
                    : fallbackDir.toString();
            WorkflowServiceImpl service = new WorkflowServiceImpl(recordingPorts, store, null, resolver, bus, null);

            ToolUseContext ctxA = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    sessA, PermissionMode.DEFAULT, Map.of());
            LaunchInput inline = new LaunchInput(
                    "export const meta = { name: 'unify', description: 'unify script and state dir' }\nreturn 42",
                    null, null, null, null, null, null, null);
            LaunchResult launched = service.launch(inline, ctxA, null, projA.toString()).get();
            assertEquals("r-unify-1", launched.runId());

            // 触发终态写盘（若引擎已异步写完同样幂等）
            bus.emit(new ProgressEvent.RunStarted("r-unify-1", "unify", null));
            bus.emit(new ProgressEvent.RunDone("r-unify-1", ProgressEvent.RunStatus.COMPLETED, 42, null));

            Path runDir = expectedRunsDir.resolve("r-unify-1");
            assertTrue(Files.isRegularFile(runDir.resolve("script.js")), "script.js 应落在发起会话项目 runsDir");
            assertTrue(Files.isRegularFile(runDir.resolve("state.json")), "state.json 应与 script.js 同目录，不分裂");
            assertFalse(Files.exists(fallbackDir.resolve("r-unify-1/state.json")), "state.json 不得落到进程默认目录");

            RunProgress persisted = new WorkflowRunPersistence(() -> null)
                    .readRunState(expectedRunsDir.toString(), "r-unify-1");
            assertNotNull(persisted);
            assertEquals(sessA, persisted.ownerSessionId());
        } finally {
            deleteRecursively(projA);
            deleteRecursively(fallbackDir);
        }
    }

    // ═══════════════ J1-J6 journal 按会话 runsDir 落盘 + resume 归属校验 + 无全局回退 ═══════════════

    @Test
    @DisplayName("[J1/J2/J6] 两会话共享同一 WorkflowPortsImpl：journal 各自落盘到发起会话的 runsDir，不落全局根")
    void journalScope_twoSessionsWriteAndReadInOwnRunsDir() throws Exception {
        Path projA = Files.createTempDirectory("wf-journal-a-");
        Path projB = Files.createTempDirectory("wf-journal-b-");
        Path globalDir = Files.createTempDirectory("wf-journal-global-");
        try {
            String sessA = "sess-journal-A";
            String sessB = "sess-journal-B";
            Path runsDirA = projA.resolve(WorkflowConstants.workflowRunsDir());
            Path runsDirB = projB.resolve(WorkflowConstants.workflowRunsDir());
            Function<String, String> resolver = sid -> sessA.equals(sid) ? runsDirA.toString()
                    : (sessB.equals(sid) ? runsDirB.toString() : globalDir.toString());

            ProgressBus bus = new ProgressBus();
            ProgressStore store = new ProgressStore(bus);
            WorkflowPortsImpl realPorts = new WorkflowPortsImpl(
                    bus, new AnalyticsTracker(), new ObjectMapper(), resolver,
                    new SubagentExecutor(null, null, null, null, null, "probe-model", "probe-system-prompt"),
                    new AgentWorktreeManager(), null);
            WorkflowServiceImpl service = new WorkflowServiceImpl(realPorts, store, null, resolver, bus, null);

            LaunchInput scriptInput = new LaunchInput(
                    "export const meta = { name: 'j-iso', description: 'journal isolation' }\nreturn 1",
                    null, null, null, null, null, null, null);
            ToolUseContext ctxA = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    sessA, PermissionMode.DEFAULT, Map.of());
            ToolUseContext ctxB = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    sessB, PermissionMode.DEFAULT, Map.of());

            String runA = service.launch(scriptInput, ctxA, null, projA.toString()).get().runId();
            String runB = service.launch(scriptInput, ctxB, null, projB.toString()).get().runId();

            JournalEntry entryA = new JournalEntry("k-a", 1, new AgentRunResultOk("out-A", 10, "m", 1, 10));
            JournalEntry entryB = new JournalEntry("k-b", 1, new AgentRunResultOk("out-B", 20, "m", 1, 20));
            realPorts.journalStore().append(runA, entryA);
            realPorts.journalStore().append(runB, entryB);

            assertTrue(Files.isRegularFile(runsDirA.resolve(runA).resolve("journal.jsonl")),
                    "会话 A 的 journal 必须落在 runsDirA/<runA>/journal.jsonl");
            assertTrue(Files.isRegularFile(runsDirB.resolve(runB).resolve("journal.jsonl")),
                    "会话 B 的 journal 必须落在 runsDirB/<runB>/journal.jsonl");
            assertFalse(Files.exists(runsDirB.resolve(runA).resolve("journal.jsonl")),
                    "会话 A 的 journal 不得落入会话 B 目录");
            assertFalse(Files.exists(runsDirA.resolve(runB).resolve("journal.jsonl")),
                    "会话 B 的 journal 不得落入会话 A 目录");
            assertFalse(Files.exists(globalDir.resolve(runA)), "不得回落全局目录");
            assertFalse(Files.exists(globalDir.resolve(runB)), "不得回落全局目录");

            List<JournalEntry> readA = realPorts.journalStore().read(runA);
            List<JournalEntry> readB = realPorts.journalStore().read(runB);
            assertEquals(1, readA.size());
            assertEquals("k-a", readA.get(0).key());
            assertEquals(1, readB.size());
            assertEquals("k-b", readB.get(0).key());
        } finally {
            deleteRecursively(projA);
            deleteRecursively(projB);
            deleteRecursively(globalDir);
        }
    }

    @Test
    @DisplayName("[J3/J6] resume 归属校验：B resume A 被拒（内存/跨项目/同项目）、旧 run(owner=null) 被拒、归属本人可读本会话 journal")
    void journalScope_resumeOwnership_allowsOwnerAndRejectsCrossSessionAndLegacy() throws Exception {
        Path projA = Files.createTempDirectory("wf-resume-a-");
        Path projB = Files.createTempDirectory("wf-resume-b-");
        try {
            String sessA = "sess-resume-A";
            String sessB = "sess-resume-B";
            Path runsDirA = projA.resolve(WorkflowConstants.workflowRunsDir());
            Path runsDirB = projB.resolve(WorkflowConstants.workflowRunsDir());
            Function<String, String> resolver = sid -> sessA.equals(sid) ? runsDirA.toString()
                    : (sessB.equals(sid) ? runsDirB.toString() : null);

            ObjectMapper mapper = new ObjectMapper();
            WorkflowRunPersistence disk = new WorkflowRunPersistence(() -> null);
            FileJournalStore diskJournalA = new FileJournalStore(runsDirA.toString(), mapper);

            // 准备磁盘历史 run：A 归属 run、旧 run(owner=null)
            disk.writeRunState(runsDirA.toString(), sampleRun("r-disk-a", RunProgress.Status.COMPLETED, 300L, sessA));
            diskJournalA.append("r-disk-a", new JournalEntry("k-disk-a", 1,
                    new AgentRunResultOk("cached-A", 5, "m", 1, 5)));
            disk.writeRunState(runsDirA.toString(), sampleRun("r-legacy-disk", RunProgress.Status.COMPLETED, 250L, null));
            diskJournalA.append("r-legacy-disk", new JournalEntry("k-legacy", 1,
                    new AgentRunResultOk("cached-legacy", 5, "m", 1, 5)));

            ProgressBus bus = new ProgressBus();
            ProgressStore store = new ProgressStore(bus);
            // 内存中的 A 归属 run 与旧 run(owner=null)
            store.hydrate(sampleRun("r-mem-a", RunProgress.Status.RUNNING, 400L, sessA));
            store.hydrate(sampleRun("r-legacy-mem", RunProgress.Status.COMPLETED, 200L, null));

            WorkflowPortsImpl realPorts = new WorkflowPortsImpl(
                    bus, new AnalyticsTracker(), mapper, resolver,
                    new SubagentExecutor(null, null, null, null, null, "probe-model", "probe-system-prompt"),
                    new AgentWorktreeManager(), null);
            WorkflowServiceImpl service = new WorkflowServiceImpl(realPorts, store, null, resolver, bus, null);

            ToolUseContext ctxA = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    sessA, PermissionMode.DEFAULT, Map.of());
            ToolUseContext ctxB = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    sessB, PermissionMode.DEFAULT, Map.of());

            // 1) B resume A 的 run（内存态）→ 404 拒绝（删除归属校验此处必红）
            ExecutionException exMem = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-mem-a"), ctxB, null, projB.toString()).get());
            assertTrue(exMem.getCause() instanceof NotFoundException,
                    "跨会话 resume（内存）必须抛 NotFoundException，实得: " + exMem.getCause());

            // 2) B resume A 的 run（磁盘态，不同项目）→ 404 拒绝
            ExecutionException exDiskDiff = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-disk-a"), ctxB, null, projB.toString()).get());
            assertTrue(exDiskDiff.getCause() instanceof NotFoundException,
                    "跨会话 resume（不同项目磁盘）必须抛 NotFoundException，实得: " + exDiskDiff.getCause());

            // 3) B resume A 的 run（磁盘态，同项目目录 projA）→ 404 拒绝（删除 owner 校验此处必红）
            ExecutionException exDiskSame = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-disk-a"), ctxB, null, projA.toString()).get());
            assertTrue(exDiskSame.getCause() instanceof NotFoundException,
                    "跨会话 resume（同项目磁盘）必须抛 NotFoundException，实得: " + exDiskSame.getCause());

            // 4) 旧 run（owner=null，磁盘与内存）一律拒绝，即使由 A 发起
            ExecutionException exLegacyDisk = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-legacy-disk"), ctxA, null, projA.toString()).get());
            assertTrue(exLegacyDisk.getCause() instanceof NotFoundException,
                    "旧 run（磁盘 owner=null）必须拒绝，实得: " + exLegacyDisk.getCause());
            ExecutionException exLegacyMem = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-legacy-mem"), ctxA, null, projA.toString()).get());
            assertTrue(exLegacyMem.getCause() instanceof NotFoundException,
                    "旧 run（内存 owner=null）必须拒绝，实得: " + exLegacyMem.getCause());

            // 5) 归属会话 A 本人 resume 磁盘 run → 放行且 journal 从 runsDirA 读取
            LaunchResult resumed = service.launch(resumeInput("r-disk-a"), ctxA, null, projA.toString()).get();
            assertEquals("r-disk-a", resumed.runId());
            List<JournalEntry> journal = realPorts.journalStore().read("r-disk-a");
            assertEquals(1, journal.size());
            assertEquals("k-disk-a", journal.get(0).key());
        } finally {
            deleteRecursively(projA);
            deleteRecursively(projB);
        }
    }

    @Test
    @DisplayName("[J4/J6] sessionId 为空/缺失时不得读全局 journal（读返回空、写抛错、resume 被拒）")
    void journalScope_emptyOrMissingSessionId_neverReadsGlobalJournal() throws Exception {
        Path globalProj = Files.createTempDirectory("wf-global-fallback-");
        try {
            Path globalRunsDir = globalProj.resolve(WorkflowConstants.workflowRunsDir());
            ObjectMapper mapper = new ObjectMapper();
            // 在「全局目录」预先埋入 journal.jsonl 与 state.json —— 任何回退 runsDirResolver.apply(null) 都会读到它
            new FileJournalStore(globalRunsDir.toString(), mapper).append(
                    "r-global-1", new JournalEntry("k-global", 1, new AgentRunResultOk("global-leak", 1, "m", 1, 1)));
            new WorkflowRunPersistence(() -> null).writeRunState(
                    globalRunsDir.toString(), sampleRun("r-global-1", RunProgress.Status.COMPLETED, 100L, null));

            Function<String, String> globalFallbackResolver = sid ->
                    (sid == null || sid.isBlank()) ? globalRunsDir.toString() : null;
            ProgressBus bus = new ProgressBus();
            ProgressStore store = new ProgressStore(bus);
            WorkflowPortsImpl realPorts = new WorkflowPortsImpl(
                    bus, new AnalyticsTracker(), mapper, globalFallbackResolver,
                    new SubagentExecutor(null, null, null, null, null, "probe-model", "probe-system-prompt"),
                    new AgentWorktreeManager(), null);
            WorkflowServiceImpl service = new WorkflowServiceImpl(realPorts, store, null, globalFallbackResolver, bus, null);

            // 1) 未登记会话的 runId：不得读全局 journal
            assertTrue(realPorts.journalStore().read("r-global-1").isEmpty(),
                    "未登记 runId 不得回退读取全局 journal");
            assertThrows(IOException.class, () -> realPorts.journalStore().append(
                    "r-global-1", new JournalEntry("k-w", 2, new AgentRunResultOk("x", 1, "m", 1, 1))));

            // 2) taskRegistrar.register 传入空/空白 sessionId：同样不得回退读取全局 journal
            ToolUseContext blankCtx = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    "   ", PermissionMode.DEFAULT, Map.of());
            HostHandle blankHandle = HostHandle.create(WorkflowHostBundle.build(blankCtx, null, null));
            realPorts.taskRegistrar().register(
                    new TaskRegistrar.RegisterOpts("wf", null, null, null, "r-global-1"), blankHandle);
            assertTrue(realPorts.journalStore().read("r-global-1").isEmpty(),
                    "空白 sessionId 登记后仍不得回退读取全局 journal");

            // 3) launch(resumeFromRunId) 在 ctx=null（API 层缺失）/ sessionId="" / sessionId=blank 时一律拒绝
            //    sessionId 缺失：ToolUseContext 构造器要求 sessionId 非 null（ToolUseContext.java:464），
            //    无法构造 null-session 上下文；「缺失」只能以 ctx=null 进入 API 层（ownerSessionId=null）。
            ExecutionException exNullCtx = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-global-1"), null, null, globalProj.toString()).get());
            assertTrue(exNullCtx.getCause() instanceof NotFoundException);

            ToolUseContext emptySessionCtx = new ToolUseContext(
                    com.nexusai.application.agent.subagent.AgentContext.createAgentId(),
                    "", PermissionMode.DEFAULT, Map.of());
            ExecutionException exEmptySid = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-global-1"), emptySessionCtx, null, globalProj.toString()).get());
            assertTrue(exEmptySid.getCause() instanceof NotFoundException,
                    "空 sessionId 必须拒绝 resume，实得: " + exEmptySid.getCause());

            ExecutionException exBlankSid = assertThrows(ExecutionException.class, () -> service
                    .launch(resumeInput("r-global-1"), blankCtx, null, globalProj.toString()).get());
            assertTrue(exBlankSid.getCause() instanceof NotFoundException);
        } finally {
            deleteRecursively(globalProj);
        }
    }

    private static LaunchInput resumeInput(String resumeFromRunId) {
        return new LaunchInput(
                "export const meta = { name: 'resume-test', description: 'resume ownership test' }\nreturn 1",
                null, null, null, null, resumeFromRunId, null, null);
    }

    private static RunProgress sampleRun(String runId, RunProgress.Status status, long updatedAt, String ownerSessionId) {
        return RunProgress.builder()
                .runId(runId)
                .workflowName("wf-" + runId)
                .status(status)
                .phases(List.of())
                .declaredPhases(List.of())
                .currentPhase(null)
                .agents(List.of())
                .agentCount(0)
                .startedAt(updatedAt - 10)
                .updatedAt(updatedAt)
                .ownerSessionId(ownerSessionId)
                .build();
    }

    // ═══════════════ 夹具 ═══════════════

    /** A 经 realpath（{@code CwdResolution.normalizeCwd} 同款语义）—— 断言端也要归一化才能逐字比。 */
    private String realProjectRoot() {

        try {
            return projectRoot.toRealPath().toString();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private ToolUseContext toolUseContext() {
        return new ToolUseContext(com.nexusai.application.agent.subagent.AgentContext.createAgentId(), SESSION_ID, PermissionMode.DEFAULT, Map.of());
    }

    private LaunchInput probeInput() {
        return new LaunchInput(null, PROBE_NAME, null, null, null, null, null, null);
    }

    /** 真 WorkflowServiceImpl + 哨兵 ports（cwdOverride = null ⇒ 走真实项目根解析链）。 */
    private WorkflowService newService() {
        return WorkflowServiceImpl.makeService(new ProbePorts(), new ProgressStore(new ProgressBus()), null);
    }

    private WorkflowPortsImpl ports() {
        // 生产默认 runsDir 解析器 = WorkflowPortsImpl::defaultRunsDir（会话感知）；worktreeManager/runner 允许 null。
        return new WorkflowPortsImpl(new ProgressBus(), new AnalyticsTracker(), new ObjectMapper(),
                WorkflowPortsImpl::defaultRunsDir,
                new SubagentExecutor(null, null, null, null, null, "probe-model", "probe-system-prompt"),
                new AgentWorktreeManager(), null);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响断言
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    /**
     * 只把 {@code taskRegistrar().register} 做成哨兵抛的 ports 假体 —— 用途是<b>把断言点钉在
     * 「脚本解析已成功」</b>（register 在 resolveSource 之后、引擎启动之前），既不真的跑引擎，
     * 又能用异常消息区分「解析失败」与「解析成功」。
     */
    private static final class ProbePorts implements WorkflowPorts {

        @Override
        public AgentRunner agentRunner() {
            return null;
        }

        @Override
        public AgentAdapterRegistry agentAdapterRegistry() {
            return null; // 断言点钉在 register 哨兵之前，引擎不启动 ⇒ registry 不被触碰
        }

        @Override
        public ProgressEmitter progressEmitter() {
            return event -> {
            };
        }

        @Override
        public TaskRegistrar taskRegistrar() {
            return new TaskRegistrar() {
                @Override
                public RegisterResult register(RegisterOpts opts, HostHandle host) {
                    throw new IllegalStateException(REGISTER_SENTINEL);
                }

                @Override
                public void complete(String runId, String summary) {
                }

                @Override
                public void fail(String runId, String error) {
                }

                @Override
                public void kill(String runId) {
                }

                @Override
                public void registerAgentAbort(String runId, int agentId,
                                               com.nexusai.application.agent.tool.AbortController abortController) {
                }

                @Override
                public void unregisterAgentAbort(String runId, int agentId) {
                }

                @Override
                public boolean killAgent(String runId, int agentId) {
                    return false;
                }

                @Override
                public PendingAction pendingAction(String runId) {
                    return null;
                }
            };
        }

        @Override
        public JournalStore journalStore() {
            return null;
        }

        @Override
        public PermissionGate permissionGate() {
            return host -> false;
        }

        @Override
        public WorkflowLogger logger() {
            return new WorkflowLogger() {
                @Override
                public void debug(String message) {
                }

                @Override
                public void warn(String message, Object... args) {
                }

                @Override
                public void event(String name, Map<String, Object> metadata) {
                }
            };
        }
    }

    /** 记录 kill 调用并把 progressEmitter 接到 bus 的最小 ports 假体（W1-W5 会话隔离单测用）。 */
    private static final class RecordingPorts implements WorkflowPorts {
        private final ProgressBus bus;
        private final String fixedRunId;
        private final List<String> killedIds;

        RecordingPorts(ProgressBus bus, String fixedRunId, List<String> killedIds) {
            this.bus = bus;
            this.fixedRunId = fixedRunId;
            this.killedIds = killedIds;
        }

        @Override
        public AgentRunner agentRunner() {
            return null;
        }

        @Override
        public AgentAdapterRegistry agentAdapterRegistry() {
            return null;
        }

        @Override
        public ProgressEmitter progressEmitter() {
            return bus::emit;
        }

        @Override
        public TaskRegistrar taskRegistrar() {
            return new TaskRegistrar() {
                @Override
                public RegisterResult register(RegisterOpts opts, HostHandle host) {
                    return new RegisterResult(fixedRunId, new AbortController());
                }

                @Override
                public void complete(String runId, String summary) {
                }

                @Override
                public void fail(String runId, String error) {
                }

                @Override
                public void kill(String runId) {
                    killedIds.add(runId);
                }

                @Override
                public void registerAgentAbort(String runId, int agentId, AbortController abortController) {
                }

                @Override
                public void unregisterAgentAbort(String runId, int agentId) {
                }

                @Override
                public boolean killAgent(String runId, int agentId) {
                    return false;
                }

                @Override
                public PendingAction pendingAction(String runId) {
                    return null;
                }
            };
        }

        @Override
        public JournalStore journalStore() {
            return null;
        }

        @Override
        public PermissionGate permissionGate() {
            return host -> false;
        }

        @Override
        public WorkflowLogger logger() {
            return new WorkflowLogger() {
                @Override
                public void debug(String message) {
                }

                @Override
                public void warn(String message, Object... args) {
                }

                @Override
                public void event(String name, Map<String, Object> metadata) {
                }
            };
        }
    }
}
