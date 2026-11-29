package com.nexusai.application.agent.subagent.external;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.ResumeService;
import com.nexusai.application.agent.tool.AgentUsage;
import com.nexusai.application.agent.tool.impl.SubagentExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 外部 CLI 子代理执行器 · 把一次委派变成「取到可执行文件 → spawn → 解析 stdout →
 * 写 transcript → 返回 {@link SubagentExecutor.SubagentResult}」。
 *
 * <p><b>与进程内子代理的边界</b>：本类<b>不</b>参与工具白名单 / hooks / MCP / 权限弹窗
 * —— 那些是外部 CLI 自己的事。本类只保证「同一套对外形态」：同一个 agentId 命名、
 * 同一份 transcript 落盘（右栏可看）、同一种 {@code SubagentResult} 三态。
 *
 * <p><b>进程控制</b>（照 OpenDesign {@code launch.ts} + pi-subagent 的做法）：
 * <ul>
 *   <li>argv 向量直传，<b>不经 shell</b> ⇒ 无命令注入面</li>
 *   <li>硬超时到点 → Windows {@code taskkill /T /F}，Unix {@code destroyForcibly}
 *       （杀整个进程树，防「CLI 起了子进程但父进程退了」留下孤儿）</li>
 *   <li>stderr 独立线程消费（不读会因管道缓冲写满把子进程卡死）</li>
 * </ul>
 *
 * <p><b>stdin 常驻（2026-11-28，仅 claude stream-json）</b>：一次性 spawn 的语义是
 * 「一轮委派一个进程」。claude 支持 {@code --input-format stream-json}，同一进程可连续
 * 接收多个 user 帧并在每个 turn 结束时发 {@code {"type":"result"}} ⇒ 本类把这类运行时
 * 放进 {@link #LIVE_SESSIONS} 常驻表：turn 结束<b>不关 stdin、不杀进程</b>，
 * SendMessage 到运行中的子代理直接往同一 stdin 追加帧（真 mid-turn）。
 * 空闲 5 分钟回收。⛔ 其余运行时（codex/opencode/agy/pi）走原一次性路径，行为零变化。
 */
public final class ExternalAgentRunner {

    private static final Logger log = LoggerFactory.getLogger(ExternalAgentRunner.class);

    /** stderr 保留上限（诊断用，不塞进模型上下文）。 */
    private static final int STDERR_LIMIT = 8192;
    /**
     * 结论文本上限（对齐 CC Agent 工具声明上限 {@code maxResultSizeChars:1e5}，头+尾截断）。
     * <p>原值 20_000 只有 CC 的五分之一，长报告被截得看不懂；改为 100_000 与 CC 声明值一致。
     */
    private static final int RESULT_LIMIT = 100_000;

    /**
     * 常驻会话空闲回收阈值（turn 结束后进程保留 5 分钟）。
     *
     * <p>保留期的意义：SendMessage 到「刚答完、还没被回收」的子代理时，直接复用同一进程
     * 继续多轮（不需要 {@code --resume} 重放历史）。超过阈值说明没人再找它，回收省资源。
     */
    static final long IDLE_REAP_MS = 5 * 60 * 1000L;

    /** 常驻 stdin 会话表 · key = agentId（与 transcript / 右栏面板同一身份）。 */
    private static final Map<String, PersistentSession> LIVE_SESSIONS = new ConcurrentHashMap<>();

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 空闲回收器（守护线程，单线程足够：只做「判断 + kill」）。 */
    private static final ScheduledExecutorService IDLE_REAPER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "external-cli-idle-reaper");
                t.setDaemon(true);
                return t;
            });

    static {
        IDLE_REAPER.scheduleWithFixedDelay(ExternalAgentRunner::reapIdleSessions,
                60, 60, TimeUnit.SECONDS);
    }

    private ExternalAgentRunner() {
    }

    /**
     * 执行一次外部委派。
     *
     * @param def         外部运行时 agent 定义
     * @param prompt      任务文本
     * @param model       模型覆盖（可 null）
     * @param cwd         工作目录（可 null）
     * @param sessionId   主会话 id（transcript 落盘用）
     * @param agentId     子代理 id（a+16hex；由调用方生成以便与面板一致）
     * @param description 任务描述（写 meta）
     * @return 与进程内子代理同形的结果
     */
    public static SubagentExecutor.SubagentResult run(
            com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def,
            String prompt, String model, Path cwd,
            String sessionId, String agentId, String description) {
        return run(def, prompt, model, cwd, sessionId, agentId, description, null);
    }

    /**
     * 带会话续接的执行（SendMessage 到已结束的外部子代理时走这里）。
     *
     * @param resumeConversationId 上一轮的 CLI 会话 id（agy conversation_id 等）；
     *                             null = 新会话。runtime 不支持 resume 时忽略该参数
     *                             （调用方应先判 {@code preset.supportsResume()} 再决定是否报错）。
     */
    public static SubagentExecutor.SubagentResult run(
            com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def,
            String prompt, String model, Path cwd,
            String sessionId, String agentId, String description,
            String resumeConversationId) {

        long startMs = System.currentTimeMillis();
        ExternalRuntimeSpec spec;
        try {
            ExternalRuntimeSpec.Resolution resolution =
                    ExternalRuntimeSpec.tryResolve(def, model, cwd);
            if (!resolution.isAvailable()) {
                // 不可用 = 可预期状态（没装 / 名字写错），给**人话原因**而不是栈
                return fail(resolution.unavailableReason(), agentId, startMs);
            }
            spec = resolution.spec();
        } catch (Exception e) {
            return fail("外部运行时解析失败: " + e.getMessage(), agentId, startMs);
        }

        ExternalRuntimeCatalog.RuntimePreset preset = ExternalRuntimeCatalog.find(spec.runtime());
        // ── stdin 常驻分支（仅 claude stream-json）──────────────────────────────
        // 判定条件里带 def.args().isEmpty()：用户若手写 argv（含 {prompt}）说明他要的是
        // 一次性形态，⛔ 不强行改走常驻（否则 prompt 无处可写、进程挂住）。
        if (usePersistentStdin(preset, def)) {
            return runPersistent(preset, def, spec, prompt, sessionId, agentId,
                    description, cwd, resumeConversationId, startMs);
        }

        List<String> argv = spec.buildArgv(prompt);
        // 续接：追加在 argv 末尾（--conversation 是独立 flag，不占 -p 的值位）。
        // ⛔ 必须放在 prompt 之后：agy 的 -p 吃下一个 token 当 prompt。
        if (resumeConversationId != null && !resumeConversationId.isBlank()) {
            if (preset != null && preset.supportsResume()) {
                argv = withResumeArgs(argv, preset, resumeConversationId);
                log.info("[ExternalAgentRunner] 续接会话 runtime={} conversation={}",
                        spec.runtime(), resumeConversationId);
            } else {
                log.warn("[ExternalAgentRunner] runtime={} 不支持 resume，忽略 conversation={}",
                        spec.runtime(), resumeConversationId);
            }
        }
        log.info("[ExternalAgentRunner] 启动外部子代理: runtime={} bin={} stream={} promptVia={} "
                        + "argvSize={} timeoutMs={} cwd={} agentId={}",
                spec.runtime(), spec.bin(), spec.streamFormat(), spec.promptVia(),
                argv.size(), spec.timeoutMs(), cwd, agentId);

        Process process = null;
        try {
            List<String> fullArgv = new ArrayList<>();
            fullArgv.add(spec.bin());
            fullArgv.addAll(argv);
            ProcessBuilder pb = baseProcessBuilder(spec, cwd, fullArgv);
            process = pb.start();

            // stdin 必须显式处理，否则会静默挂死（2026-11-04 真机踩到）：
            //   codex 在没有 `-` / 无 stdin 重定向时会打印 "Reading additional input from stdin..."
            //   然后**一直等**，直到外部超时被杀（exit 143）。
            //   - promptVia=stdin：把任务写进去再关闭；
            //   - promptVia=argv：立即关闭 stdin（等价 shell 的 `< /dev/null`）。
            if (ExternalRuntimeSpec.supportsStdin(spec.promptVia())) {
                try (OutputStream os = process.getOutputStream()) {
                    os.write(prompt == null ? new byte[0] : prompt.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (IOException e) {
                    log.warn("[ExternalAgentRunner] 写 stdin 失败（进程可能已退出）: {}", e.getMessage());
                }
            } else {
                try {
                    process.getOutputStream().close();
                } catch (IOException ignore) {
                    // 进程已退出
                }
            }

            // stdout：按行解析（流式协议必须逐行，不能等 EOF）
            ExternalStreamParser.Accumulator acc =
                    ExternalStreamParser.accumulator(spec.streamFormat());
            wireRealtime(acc, sessionId, agentId);
            List<String> stderrBuf = new ArrayList<>();
            Thread stderrThread = startStderrDrain(process, stderrBuf);

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    acc.acceptLine(line);
                }
            }

            boolean finished = process.waitFor(spec.timeoutMs(), TimeUnit.MILLISECONDS);
            if (!finished) {
                killTree(process);
                return fail("外部运行时 '" + spec.runtime() + "' 超时（" + spec.timeoutMs() + "ms），已终止进程树",
                        agentId, startMs);
            }
            stderrThread.join(1500);
            int exit = process.exitValue();

            ExternalStreamParser.Parsed parsed = acc.freeze();
            String stderr = String.join("\n", stderrBuf);
            // [cli-error-signal 2026-11-26] CLI 自己报的错误（claude 标签行 / codex error 事件 /
            //   agy result.status=ERROR）。正文为空 ⇒ 这是唯一能给用户看的原因；
            //   正文非空 ⇒ 仍算成功（codex 成功轮次会夹带 item error），只并入诊断。
            String cliError = parsed.error();
            if (cliError != null && !cliError.isBlank()) {
                stderr = (stderr.isBlank() ? "" : stderr + "\n") + "[CLI error] " + cliError;
                log.warn("[ExternalAgentRunner] {} CLI 报错（正文{}）: {}", spec.runtime(),
                        parsed.text().isBlank() ? "为空" : "非空", abbreviate(cliError, 300));
            }
            if (stderr.length() > STDERR_LIMIT) {
                stderr = stderr.substring(stderr.length() - STDERR_LIMIT);
            }

            // transcript 落盘：成功/失败都写（失败也有诊断价值）
            recordTranscript(sessionId, agentId, description, def, parsed, exit, stderr, cwd);

            if (exit != 0 && parsed.text().isBlank()) {
                return fail("外部运行时 '" + spec.runtime() + "' 退出码 " + exit
                                + (cliError == null || cliError.isBlank()
                                        ? "" : "；CLI 报错: " + abbreviate(cliError, 800))
                                + (stderr.isBlank() ? "" : "；stderr: " + abbreviate(stderr, 800)),
                        agentId, startMs);
            }
            // 退出码 0 但**没有任何正文** = 没答上来（2026-11-04 真机：pi 只吐 session 事件就退出）。
            // ⛔ 不能标 completed —— 上层会把空结论当成功，用户看到「已完成但没有回答」。
            if (parsed.text().isBlank()) {
                // 优先报 CLI 自己的错误（可读原因），而不是笼统的「未返回任何正文」
                if (cliError != null && !cliError.isBlank()) {
                    return fail("外部运行时 '" + spec.runtime() + "' 执行失败："
                                    + abbreviate(cliError, 800)
                                    + (stderr.isBlank() ? "" : "；stderr: " + abbreviate(stderr, 800)),
                            agentId, startMs);
                }
                return fail("外部运行时 '" + spec.runtime() + "' 未返回任何正文（exit=" + exit
                                + (stderr.isBlank() ? "" : "；stderr: " + abbreviate(stderr, 800))
                                + "）。可能是该 CLI 未登录/额度不足，或它只输出了元数据事件",
                        agentId, startMs);
            }

            long durationMs = System.currentTimeMillis() - startMs;
            String summary = truncate(parsed.text());
            log.info("[ExternalAgentRunner] 外部子代理结束: runtime={} exit={} toolCalls={} "
                            + "reasoningLen={} textLen={} durationMs={} agentId={}",
                    spec.runtime(), exit, parsed.toolCalls().size(),
                    parsed.reasoning().length(), summary.length(), durationMs, agentId);

            return new SubagentExecutor.SubagentResult(
                    summary, parsed.toolCalls().size(), durationMs, agentId,
                    "completed", 0L, AgentUsage.EMPTY);

        } catch (IOException e) {
            killTree(process);
            return fail("外部运行时启动失败: " + e.getMessage(), agentId, startMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            killTree(process);
            return new SubagentExecutor.SubagentResult(
                    "外部子代理被中断", 0, System.currentTimeMillis() - startMs, agentId,
                    "aborted", 0L, AgentUsage.EMPTY);
        } finally {
            killTree(process);
        }
    }

    // ═══════════════════ stdin 常驻（claude stream-json） ═══════════════════

    /**
     * 本次调用是否走 stdin 常驻。
     *
     * <p>包可见供单测锁口径：只有「预设声明了 stdinInputFormat」且「用户没手写 argv」才走，
     * 其余全部保持一次性 spawn（⛔ 零回归）。
     */
    static boolean usePersistentStdin(ExternalRuntimeCatalog.RuntimePreset preset,
                                      com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def) {
        return preset != null && preset.supportsPersistentStdin()
                && def != null && def.args().isEmpty();
    }

    /**
     * 常驻会话的第一轮（来自 Agent 工具派发）。
     *
     * <p>已有同 agentId 的活会话则复用之（幂等），否则 spawn 新进程并登记。
     */
    private static SubagentExecutor.SubagentResult runPersistent(
            ExternalRuntimeCatalog.RuntimePreset preset,
            com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def,
            ExternalRuntimeSpec spec, String prompt, String sessionId, String agentId,
            String description, Path cwd, String resumeConversationId, long startMs) {
        PersistentSession session = LIVE_SESSIONS.get(agentId);
        if (session == null || session.closed || !session.process.isAlive()) {
            try {
                session = spawnPersistent(preset, def, spec, sessionId, agentId, description,
                        cwd, resumeConversationId);
            } catch (IOException e) {
                return fail("外部运行时启动失败: " + e.getMessage(), agentId, startMs);
            }
        }
        return runPersistentTurn(session, prompt, startMs);
    }

    private static PersistentSession spawnPersistent(
            ExternalRuntimeCatalog.RuntimePreset preset,
            com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def,
            ExternalRuntimeSpec spec, String sessionId, String agentId, String description,
            Path cwd, String resumeConversationId) throws IOException {
        List<String> argv = new ArrayList<>(spec.argv());
        if (resumeConversationId != null && !resumeConversationId.isBlank()
                && preset.supportsResume()) {
            argv = withResumeArgs(argv, preset, resumeConversationId);
            log.info("[ExternalAgentRunner] 常驻会话续接: runtime={} conversation={}",
                    spec.runtime(), resumeConversationId);
        }
        List<String> fullArgv = new ArrayList<>();
        fullArgv.add(spec.bin());
        fullArgv.addAll(argv);
        ProcessBuilder pb = baseProcessBuilder(spec, cwd, fullArgv);
        Process process = pb.start();
        BufferedWriter stdin = new BufferedWriter(
                new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        List<String> stderrBuf = new ArrayList<>();
        startStderrDrain(process, stderrBuf);

        PersistentSession session = new PersistentSession(
                process, stdin, agentId, sessionId, description, def, spec, cwd, stderrBuf);
        // 预热空 accumulator：turn 结束后仍可能有「mid-turn 帧的后续答复」在流上，
        // 预热的累积器保证这些行不被丢弃（且能落 transcript）。
        session.acc = newAccumulator(session);
        session.lastActivityMs = System.currentTimeMillis();
        LIVE_SESSIONS.put(agentId, session);
        startReader(session);
        log.info("[ExternalAgentRunner] 启动常驻 stdin 会话: runtime={} bin={} argvSize={} "
                        + "timeoutMs={} cwd={} agentId={}",
                spec.runtime(), spec.bin(), fullArgv.size(), spec.timeoutMs(), cwd, agentId);
        return session;
    }

    /** 在常驻会话上开一轮并等待它的 {@code result}。 */
    private static SubagentExecutor.SubagentResult runPersistentTurn(
            PersistentSession session, String prompt, long startMs) {
        CompletableFuture<ExternalStreamParser.Parsed> future = new CompletableFuture<>();
        synchronized (session.turnLock) {
            if (session.acc == null) {
                session.acc = newAccumulator(session);
            }
            session.pending = future;
        }
        session.lastActivityMs = System.currentTimeMillis();
        try {
            writeFrame(session, prompt);
        } catch (IOException e) {
            synchronized (session.turnLock) {
                if (session.pending == future) {
                    session.pending = null;
                }
            }
            terminate(session);
            return fail("写入外部运行时 stdin 失败: " + e.getMessage(), session.agentId, startMs);
        }

        try {
            ExternalStreamParser.Parsed parsed = future.get(session.spec.timeoutMs(),
                    TimeUnit.MILLISECONDS);
            return completePersistentTurn(session, parsed, startMs);
        } catch (TimeoutException e) {
            terminate(session);
            return fail("外部运行时 '" + session.spec.runtime() + "' 超时（"
                            + session.spec.timeoutMs() + "ms），已终止常驻进程",
                    session.agentId, startMs);
        } catch (ExecutionException e) {
            terminate(session);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return fail("外部运行时读取失败: " + cause.getMessage(), session.agentId, startMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SubagentExecutor.SubagentResult(
                    "外部子代理被中断", 0, System.currentTimeMillis() - startMs,
                    session.agentId, "aborted", 0L, AgentUsage.EMPTY);
        }
    }

    private static SubagentExecutor.SubagentResult completePersistentTurn(
            PersistentSession session, ExternalStreamParser.Parsed parsed, long startMs) {
        String stderr = snapshotStderr(session);
        String cliError = parsed.error();
        if (parsed.text().isBlank()) {
            if (cliError != null && !cliError.isBlank()) {
                return fail("外部运行时 '" + session.spec.runtime() + "' 执行失败："
                                + abbreviate(cliError, 800)
                                + (stderr.isBlank() ? "" : "；stderr: " + abbreviate(stderr, 800)),
                        session.agentId, startMs);
            }
            return fail("外部运行时 '" + session.spec.runtime() + "' 未返回任何正文"
                            + (stderr.isBlank() ? "" : "；stderr: " + abbreviate(stderr, 800))
                            + "。可能是该 CLI 未登录/额度不足，或它只输出了元数据事件",
                    session.agentId, startMs);
        }
        long durationMs = System.currentTimeMillis() - startMs;
        String summary = truncate(parsed.text());
        log.info("[ExternalAgentRunner] 常驻会话本轮结束: runtime={} toolCalls={} "
                        + "reasoningLen={} textLen={} durationMs={} agentId={}",
                session.spec.runtime(), parsed.toolCalls().size(),
                parsed.reasoning().length(), summary.length(), durationMs, session.agentId);
        return new SubagentExecutor.SubagentResult(
                summary, parsed.toolCalls().size(), durationMs, session.agentId,
                "completed", 0L, AgentUsage.EMPTY);
    }

    /**
     * SendMessage 到「运行中的外部子代理」· 向同一进程 stdin 追加 user 帧。
     *
     * <p>语义（用户 2026-11-28）：能写进去 = 投递成功；写失败必须如实报错，⛔ 不许假成功。
     * 本方法<b>不等待</b>这一帧的答复 —— 答复会继续流进该子代理的实时通道与 transcript
     * （mid-turn 时的 answer 与正在进行的 turn 共用同一条流）。
     *
     * @return null = 该 agentId 没有活的常驻会话（调用方回落原流程）；非 null = 投递结果
     */
    public static SubagentExecutor.SubagentResult sendToLiveSession(String agentId, String content) {
        if (agentId == null || agentId.isBlank()) return null;
        PersistentSession session = LIVE_SESSIONS.get(agentId);
        if (session == null || session.closed || !session.process.isAlive()) return null;
        long startMs = System.currentTimeMillis();
        boolean inFlight;
        synchronized (session.turnLock) {
            inFlight = session.pending != null;
        }
        try {
            writeFrame(session, content);
        } catch (IOException e) {
            return fail("写入运行中的外部子代理 stdin 失败: " + e.getMessage(), agentId, startMs);
        }
        session.lastActivityMs = System.currentTimeMillis();
        String msg = inFlight
                ? "已写入运行中的外部子代理 stdin（mid-turn 插话）；该轮答复会继续出现在它的消息流里。"
                : "已写入外部子代理 stdin（常驻会话）；新一轮答复会出现在它的消息流里。";
        log.info("[ExternalAgentRunner] SendMessage → 常驻会话 stdin: agentId={} inFlight={} len={}",
                agentId, inFlight, content == null ? 0 : content.length());
        return new SubagentExecutor.SubagentResult(msg, 0, 0, agentId,
                "completed", 0L, AgentUsage.EMPTY);
    }

    /** 是否存在活的常驻会话（诊断/测试用）。 */
    public static boolean hasLiveSession(String agentId) {
        if (agentId == null) return false;
        PersistentSession session = LIVE_SESSIONS.get(agentId);
        return session != null && !session.closed && session.process.isAlive();
    }

    /**
     * 构造一帧 stream-json user 输入。
     *
     * <p>形状与 Claude Code CLI {@code --input-format stream-json} 一致（真机 2.1.332 已验）：
     * <pre>{"type":"user","message":{"role":"user","content":[{"type":"text","text":"…"}]}}</pre>
     * 用 Jackson 构造 ⇒ 引号/换行/反斜杠自动转义，不用手拼字符串。
     */
    static String buildUserFrame(String text) {
        ObjectNode root = JSON.createObjectNode();
        root.put("type", "user");
        ObjectNode message = root.putObject("message");
        message.put("role", "user");
        ArrayNode content = message.putArray("content");
        ObjectNode block = content.addObject();
        block.put("type", "text");
        block.put("text", text == null ? "" : text);
        try {
            return JSON.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("构造 stdin user 帧失败", e);
        }
    }

    private static void writeFrame(PersistentSession session, String text) throws IOException {
        String frame = buildUserFrame(text);
        synchronized (session.stdinLock) {
            session.stdin.write(frame);
            session.stdin.newLine();
            session.stdin.flush();
        }
    }

    private static ExternalStreamParser.Accumulator newAccumulator(PersistentSession session) {
        ExternalStreamParser.Accumulator acc =
                ExternalStreamParser.accumulator(session.spec.streamFormat());
        wireRealtime(acc, session.appSessionId, session.agentId);
        return acc;
    }

    private static void startReader(PersistentSession session) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(session.process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    ExternalStreamParser.Accumulator acc;
                    CompletableFuture<ExternalStreamParser.Parsed> waiter;
                    synchronized (session.turnLock) {
                        acc = session.acc;
                        waiter = session.pending;
                    }
                    if (acc == null) {
                        continue;
                    }
                    acc.acceptLine(line);
                    if (acc.isTurnComplete()) {
                        try {
                            onTurnComplete(session, acc, waiter, acc.freeze());
                        } catch (Throwable failure) {
                            // turn 收尾自身出错 ⇒ fail loud：结束等待者 + 回收进程，
                            // ⛔ 不让等待方白等到超时（否则用户看到 10 分钟无响应）
                            log.warn("[ExternalAgentRunner] turn 收尾失败 agentId={}: {}",
                                    session.agentId, failure.toString());
                            CompletableFuture<ExternalStreamParser.Parsed> pending;
                            synchronized (session.turnLock) {
                                pending = session.pending;
                                session.pending = null;
                            }
                            if (pending != null && !pending.isDone()) {
                                pending.completeExceptionally(failure);
                            }
                            terminate(session);
                            return;
                        }
                    }
                }
            } catch (IOException ignore) {
                // 进程已退出 / 流已关闭
            } finally {
                onProcessGone(session);
            }
        }, "external-agent-stdout-" + session.agentId);
        t.setDaemon(true);
        t.start();
    }

    /**
     * 一个 turn 结束（claude {@code result} 事件）：落 transcript、交回等待者、轮换累积器。
     *
     * <p>⛔ 不关 stdin、不杀进程 —— 常驻进程还要接下一轮 / mid-turn 帧。
     */
    private static void onTurnComplete(PersistentSession session,
                                       ExternalStreamParser.Accumulator acc,
                                       CompletableFuture<ExternalStreamParser.Parsed> waiter,
                                       ExternalStreamParser.Parsed parsed) {
        boolean current;
        synchronized (session.turnLock) {
            current = session.acc == acc;
            if (current) {
                // 轮换：下一轮（含 mid-turn 帧的后续答复）用全新累积器，避免上一轮正文串进来
                session.acc = newAccumulator(session);
                session.pending = null;
            }
        }
        session.lastActivityMs = System.currentTimeMillis();
        boolean errorOnly = parsed.text().isBlank()
                && parsed.error() != null && !parsed.error().isBlank();
        recordTranscript(session.appSessionId, session.agentId, session.description, session.def,
                parsed, errorOnly ? 1 : 0, snapshotStderr(session), session.cwd);
        if (waiter != null && !waiter.isDone()) {
            waiter.complete(parsed);
        } else if (current) {
            // 没有等待者的轮次（mid-turn 帧的后续答复）：transcript 已落，实时通道也已推过
            log.info("[ExternalAgentRunner] 常驻会话无等待轮次结束: agentId={} textLen={}",
                    session.agentId, parsed.text() == null ? 0 : parsed.text().length());
        }
    }

    /** 读线程 EOF：进程没了。清表 + 若有等待者则报错结束。 */
    private static void onProcessGone(PersistentSession session) {
        CompletableFuture<ExternalStreamParser.Parsed> waiter;
        synchronized (session.turnLock) {
            waiter = session.pending;
            session.pending = null;
            session.acc = null;
        }
        session.closed = true;
        LIVE_SESSIONS.remove(session.agentId, session);
        if (waiter != null && !waiter.isDone()) {
            waiter.completeExceptionally(new IOException("外部运行时进程已退出（stdin 常驻会话结束）"));
        }
        log.info("[ExternalAgentRunner] 常驻会话结束: agentId={} runtime={}",
                session.agentId, session.spec.runtime());
    }

    /** 主动回收：置关闭 → 关 stdin → 杀进程树 → 清表。幂等。 */
    private static void terminate(PersistentSession session) {
        if (session.closed) return;
        session.closed = true;
        LIVE_SESSIONS.remove(session.agentId, session);
        try {
            synchronized (session.stdinLock) {
                session.stdin.close();
            }
        } catch (IOException ignore) {
            // 进程可能已退出
        }
        killTree(session.process);
    }

    private static void reapIdleSessions() {
        long now = System.currentTimeMillis();
        for (PersistentSession session : LIVE_SESSIONS.values()) {
            boolean idle;
            synchronized (session.turnLock) {
                idle = session.pending == null;
            }
            if (idle && now - session.lastActivityMs > IDLE_REAP_MS) {
                log.info("[ExternalAgentRunner] 常驻会话空闲回收: agentId={} idleMs={}",
                        session.agentId, now - session.lastActivityMs);
                terminate(session);
            }
        }
    }

    /** 常驻会话（claude stream-json）。字段全部由 runner 单点维护。 */
    private static final class PersistentSession {
        final Process process;
        final BufferedWriter stdin;
        final String agentId;
        final String appSessionId;
        final String description;
        final com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def;
        final ExternalRuntimeSpec spec;
        final Path cwd;
        final List<String> stderrBuf;
        final Object turnLock = new Object();
        final Object stdinLock = new Object();
        /** 当前轮的累积器；null = 读线程已结束。 */
        volatile ExternalStreamParser.Accumulator acc;
        /** 当前轮的等待者；null = 空闲（turn 间）或没有等待者。 */
        volatile CompletableFuture<ExternalStreamParser.Parsed> pending;
        volatile long lastActivityMs;
        volatile boolean closed;

        PersistentSession(Process process, BufferedWriter stdin, String agentId,
                          String appSessionId, String description,
                          com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def,
                          ExternalRuntimeSpec spec, Path cwd, List<String> stderrBuf) {
            this.process = process;
            this.stdin = stdin;
            this.agentId = agentId;
            this.appSessionId = appSessionId;
            this.description = description;
            this.def = def;
            this.spec = spec;
            this.cwd = cwd;
            this.stderrBuf = stderrBuf;
        }
    }

    // ═══════════════════ 公共辅助 ═══════════════════

    /** 把续接参数插进 argv（anchor 之后，或末尾）。 */
    private static List<String> withResumeArgs(List<String> argv,
                                               ExternalRuntimeCatalog.RuntimePreset preset,
                                               String conversationId) {
        List<String> parts = new ArrayList<>();
        for (String tpl : preset.resumeArgs()) {
            if (tpl != null) {
                parts.add(tpl.replace("{conversation}", conversationId));
            }
        }
        int at = argv.size();
        String anchor = preset.resumeAnchor();
        if (anchor != null && !anchor.isBlank()) {
            int i = argv.indexOf(anchor);
            if (i >= 0) at = i + 1;
        }
        List<String> resumed = new ArrayList<>(argv);
        resumed.addAll(at, parts);
        return resumed;
    }

    /**
     * 子进程的统一装配：工作目录 / 递归深度环境变量 / profile env。
     *
     * <p>两条路径（一次性 spawn 与 stdin 常驻）必须用同一份，⛔ 不要各写一套。
     */
    private static ProcessBuilder baseProcessBuilder(ExternalRuntimeSpec spec, Path cwd,
                                                     List<String> fullArgv) {
        ProcessBuilder pb = new ProcessBuilder(fullArgv)
                .directory(cwd != null ? cwd.toFile() : null)
                .redirectErrorStream(false);
        // 递归深度必须**真的**传给外部 CLI，否则能力位里写的 depthLimit=0 只是注释。
        // 对外统一用 PI_SUBAGENT_DEPTH / PI_SUBAGENT_MAX_DEPTH 两个名字：pi 原生认它们，
        // 其它 CLI 会忽略（无害）；这样「禁递归」在至少一个真实后端上是可验证的。
        int depthLimit = spec.capabilities() == null ? 0 : spec.capabilities().depthLimit();
        pb.environment().put("NEXUSAI_SUBAGENT_DEPTH", "1");
        pb.environment().put("NEXUSAI_SUBAGENT_MAX_DEPTH", String.valueOf(depthLimit));
        pb.environment().put("PI_SUBAGENT_DEPTH", "1");
        pb.environment().put("PI_SUBAGENT_MAX_DEPTH", String.valueOf(depthLimit));
        // profile 级环境变量（照 OpenDesign env 语义）：只作用于这个子进程，不污染服务进程。
        // 典型用途：该 agent 单独走代理 / 单独指定 key 变量 / 给 CLI 传它自己认的开关。
        if (spec.env() != null && !spec.env().isEmpty()) {
            pb.environment().putAll(spec.env());
            log.info("[ExternalAgentRunner] 已注入 profile env: keys={}", spec.env().keySet());
        }
        // ── CLI 配置隔离（2026-11-28）──
        // 子进程默认继承 NexusAI 进程的环境；若产品进程里恰好有**别家 CLI** 的 key/baseUrl，
        // 会把别家配置串进这次调用（如 codex 的 OPENAI_API_KEY 被 claude 继承）。
        // 只删 PRESETS 明确声明的 apiKeyEnvs，且跳过当前 runtime 自己声明的；
        // ⛔ 不动 PATH / HOME / 代理等通用变量（别误删 CLI 自己需要的）。
        isolateForeignCliKeys(pb, spec.runtime());
        return pb;
    }

    /**
     * 清除继承自父进程、但属于**其它** CLI 的 key 变量。
     *
     * <p>白名单口径来自 {@link ExternalRuntimeCatalog} 各 preset 的 {@code apiKeyEnvs}：
     * 当前 runtime 声明的保留（用户可能故意用环境变量），其它 runtime 声明的删除。
     * 未在任何 preset 声明的变量（PATH / HOME / HTTPS_PROXY / DEEPSEEK_API_KEY 等）一律不动。
     */
    private static void isolateForeignCliKeys(ProcessBuilder pb, String runtime) {
        ExternalRuntimeCatalog.RuntimePreset own = ExternalRuntimeCatalog.find(runtime);
        java.util.Set<String> keep = own == null
                ? java.util.Set.of() : new java.util.HashSet<>(own.apiKeyEnvs());
        for (ExternalRuntimeCatalog.RuntimePreset other : ExternalRuntimeCatalog.presets()) {
            if (other.runtime().equalsIgnoreCase(runtime)) continue;
            for (String k : other.apiKeyEnvs()) {
                if (k == null || k.isBlank() || keep.contains(k)) continue;
                if (pb.environment().remove(k) != null) {
                    log.info("[ExternalAgentRunner] 隔离：移除别家 CLI 变量 {}（runtime={}）",
                            k, runtime);
                }
            }
        }
    }

    /**
     * 实时可见（2026-11-28 修订）· 子代理<b>专用</b>事件，走会话流 topic 靠 type 区分。
     *
     * <p>⛔ 旧实现把增量推给 {@code AcpStreamPublisher.chunk(...)}（挂主会话 assistantMessageId）：
     * 子代理是异步的，{@code resolveAssistantMessageId} 常为 null ⇒ 推送被静默跳过；即便非空也会
     * 把子代理内容混进主代理气泡。现在改推 {@link com.nexusai.eventbus.ws.SubagentStreamEvent}
     * （type={@code subagent_stream}，自带 agentId），<b>不再依赖 assistantMessageId</b>，取不到也照推。
     *
     * <p>transcript 仍由 recordTranscript 统一落盘（含 reasoning/toolCalls），两条路互不影响。
     */
    static void wireRealtime(ExternalStreamParser.Accumulator acc,
                             String sessionId, String agentId) {
        wireRealtime(acc, sessionId, agentId, SubagentStreamPublisher.current());
    }

    /** 可注入出口的重载（单测用记录型 sink，不启动 Spring/WebSocket）。 */
    static void wireRealtime(ExternalStreamParser.Accumulator acc, String sessionId,
                             String agentId, SubagentStreamSink sink) {
        if (acc == null || sink == null) return;
        if (sessionId == null || sessionId.isBlank() || agentId == null || agentId.isBlank()) {
            return;
        }
        acc.onTextDelta(d -> sink.stream(sessionId, agentId, "text", d, null))
                .onReasoningDelta(r -> sink.stream(sessionId, agentId, "reasoning", r, null))
                .onToolCall(tc -> sink.stream(sessionId, agentId, "tool",
                        tc.arguments(), tc.name()));
    }

    private static String snapshotStderr(PersistentSession session) {
        String joined;
        synchronized (session.stderrBuf) {
            joined = String.join("\n", session.stderrBuf);
        }
        return joined.length() > STDERR_LIMIT ? joined.substring(joined.length() - STDERR_LIMIT) : joined;
    }

    /**
     * 把解析结果写成与进程内子代理同格式的 sidechain transcript。
     *
     * <p>为什么必须走 {@link AgentTranscript#recordSidechainTranscript}：那是本仓
     * transcript 写入的**唯一漏斗**，增量推送（右栏实时）也挂在那条路径上。
     */
    private static void recordTranscript(String sessionId, String agentId, String description,
                                         com.nexusai.application.agent.subagent.AgentDefinition.ExternalAgentDefinition def,
                                         ExternalStreamParser.Parsed parsed, int exit, String stderr,
                                         Path cwd) {
        if (sessionId == null || agentId == null) {
            log.warn("[ExternalAgentRunner] sessionId/agentId 为空，跳过 transcript 落盘");
            return;
        }
        try {
            Path sessionDir = ResumeService.resolveSessionDir(sessionId);
            AgentTranscript.writeMetadata(sessionDir, sessionId, agentId,
                    new AgentTranscript.AgentMetadata(def.agentType(), null, description,
                            cwd != null ? cwd.toString() : null, parsed.sessionId()));

            String ts = OffsetDateTime.now().toString();
            List<Map<String, Object>> messages =
                    ExternalStreamParser.toTranscriptMessages(parsed, ts);
            if (exit != 0) {
                // 失败也留痕：末条带 isError，右栏 inferStatus 会判 failed
                Map<String, Object> err = new java.util.LinkedHashMap<>();
                err.put("role", "assistant");
                err.put("content", stderr.isBlank() ? ("退出码 " + exit) : stderr);
                err.put("isError", true);
                err.put("timestamp", ts);
                messages.add(err);
            }
            if (!messages.isEmpty()) {
                AgentTranscript.recordSidechainTranscript(sessionDir, sessionId, agentId, messages);
            }
        } catch (Exception e) {
            // transcript 失败绝不掩盖真实结果（只 warn）
            log.warn("[ExternalAgentRunner] transcript 落盘失败 agentId={}: {}", agentId, e.getMessage());
        }
    }

    /** stderr 必须被消费，否则管道缓冲写满会把子进程卡死。 */
    private static Thread startStderrDrain(Process process, List<String> sink) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (sink) {
                        if (sink.size() < 500) sink.add(line);
                    }
                }
            } catch (IOException ignore) {
                // 进程已退出 / 流已关闭
            }
        }, "external-agent-stderr");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** 杀整个进程树（Windows 必须 /T，否则 CLI 起的子进程会成孤儿）。 */
    private static void killTree(Process process) {
        if (process == null || !process.isAlive()) return;
        try {
            if (ExternalRuntimeSpec.isWindows()) {
                new ProcessBuilder("taskkill", "/T", "/F", "/PID", String.valueOf(process.pid()))
                        .redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS);
            }
        } catch (Exception ignore) {
            // 退化为下面的通用 destroy
        }
        try {
            process.destroy();
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (Exception ignore) {
            process.destroyForcibly();
        }
    }

    private static SubagentExecutor.SubagentResult fail(String message, String agentId, long startMs) {
        log.warn("[ExternalAgentRunner] 外部子代理失败: {}", message);
        return new SubagentExecutor.SubagentResult(message, 0,
                System.currentTimeMillis() - startMs, agentId, "failed", 0L, AgentUsage.EMPTY);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        if (s.length() <= RESULT_LIMIT) return s;
        int head = RESULT_LIMIT * 2 / 3;
        int tail = RESULT_LIMIT - head;
        return s.substring(0, head) + "\n…[已截断 " + (s.length() - RESULT_LIMIT) + " 字符]…\n"
                + s.substring(s.length() - tail);
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** agentId 生成（与进程内子代理同格式 a+16hex，面板/端点无需区分）。 */
    public static String newAgentId() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        return "a" + hex.substring(0, 16);
    }
}