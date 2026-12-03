package com.nexusai.application.agent.team;

import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.SessionPermissionOverlay;
import com.nexusai.application.agent.subagent.AgentMessage;
import com.nexusai.application.agent.subagent.AgentNameRegistry;
import com.nexusai.application.agent.subagent.AgentTranscript;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.subagent.ResumeQuota;
import com.nexusai.application.agent.subagent.ResumeService;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.application.agent.tasks.TaskService;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.SubagentExecutor;
import com.nexusai.common.SessionKeys;
import com.nexusai.infra.util.AbortControllerFactory;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.SessionMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Spawn In Process · 对齐 CC utils/swarm/spawnInProcess.ts（W8-01 生产化，DEL-29）。
 *
 * <p><b>生产基底（OPD-TP-06）</b>：{@code team/SpawnInProcess} 是 teammate 生产化三基底之一，
 * 承担 CC {@code spawnInProcessTeammate}（spawnInProcess.ts:104-216）等价职责：
 * <ol>
 *   <li><b>agentId = name@team</b>（formatAgentId，spawnInProcess.ts:112）</li>
 *   <li><b>taskId = generateTaskId('in_process_teammate')</b> → 't' 前缀 + 8 位随机
 *       （Task.ts:98-105 TASK_ID_PREFIXES + :98 generateTaskId）</li>
 *   <li><b>独立 abortController</b>（createAbortController，spawnInProcess.ts:122——不受 leader 中断）</li>
 *   <li><b>TeammateIdentity</b>（spawnInProcess.ts:128-135；[S1-T4] 原先并行的 ThreadLocal
 *       运行时载体已删除，身份只此一份纯数据）</li>
 *   <li><b>permissionMode = planModeRequired ? 'plan' : 'default'</b>（spawnInProcess.ts:173）</li>
 *   <li><b>registerTask 桥接</b>（spawnInProcess.ts:191 → framework.ts:77-117）
 *       ——经 {@link InProcessTeammateTaskRegistry} 落 BackgroundTask 状态层</li>
 *   <li><b>启动 runTeammateLoop</b>（fire-and-forget，对齐 CC InProcessBackend.spawn
 *       spawnInProcess.ts → startInProcessTeammate）——使状态机<b>生产可达</b>（非死代码）</li>
 * </ol>
 *
 * <p><b>R1 阻断项（生产调用方）</b>：本类创建并接线 {@link AutonomousAgentLoop} 实例，
 * {@code runTeammateLoop/kill/complete/fail} 因此有生产调用方
 * （grep {@code AutonomousAgentLoop} 非自身 ≥1）。
 *
 * <p>abort 用 {@link AbortControllerFactory}（infra 已有）替代 CompletableFuture.cancel（S-8 修正）。
 */
@Component
public class SpawnInProcess {

    private static final Logger log = LoggerFactory.getLogger(SpawnInProcess.class);

    /** taskId 字母表 · 对齐 CC Task.ts:93-97 TASK_ID_ALPHABET（36 位，抵御 symlink 暴力） */
    private static final String TASK_ID_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz";

    private static final SecureRandom RNG = new SecureRandom();

    /** 注册表（spawn 生产化核心：registerTask 桥接 + loop 持有）· 惰性创建，见 {@link #registry()} */
    private volatile InProcessTeammateTaskRegistry registry;

    @Autowired(required = false) private TaskFrameworkService taskFrameworkService;
    @Autowired(required = false) private SdkEventQueue sdkEventQueue;
    @Autowired(required = false) private TaskService taskService;
    @Autowired(required = false) private SubagentExecutor subagentExecutor;
    @Autowired(required = false) private TeamHelpers teamHelpers;
    /** W8-04 REWORK: 会话消息库 · 完成通知链（outboundSink → task_status attachment 落库）。 */
    @Autowired(required = false) private com.nexusai.domain.session.MessageService messageService;
    /**
     * [team-panel-backend-bugfix2] Team 状态推送单点 · spawn 成员落盘后发 member_joined
     * （/topic/sessions/{leadSessionId}/team-status，前端面板刷新）。可选注入：未注入（测试直构）→
     * 跳过推送（对齐 TeamCreateTool teamStatusPublisher 模式）。
     */
    @Autowired(required = false) private TeamStatusPublisher teamStatusPublisher;
    /**
     * [T1-A2] 会话 mapper · 供 teammate 的「最小父 TUC」挂 Leader <b>会话列活读桥</b>
     * （{@link SessionPermissionOverlay#leaderAppStateReader}）。
     *
     * <p>可选注入：未注入（单测直构 / 早期启动）⇒ 读桥恒空快照 + 本类 <b>WARN</b> 留痕
     * （⛔ 不静默 —— 静默的后果正是「批准了却还弹」这个用户可见缺陷）。
     */
    @Autowired(required = false) private SessionMapper sessionMapper;
    /**
     * [B1 身份] teammate 名字注册表 · spawn 成功后以 <b>Lead 会话</b>为 owner 注册
     * （teammate 的 TUC 继承 Lead session，SendMessage 的 owner 匹配也用 Lead）。
     * 可选注入：未注入（单测直构）→ 不注册（并 WARN，不静默）。
     */
    @Autowired(required = false) private AgentNameRegistry agentNameRegistry;

    /**
     * [B3 配额] 会话级并发槽 · 对齐 CC {@code roomForResume}/{@code $xt}/{@code Tr}。
     * spawn 与 resume 共用同一实例（CC 的 {@code taskRegistry.getConcurrentSubagents()}）。
     * 可选注入：未注入（单测直构）→ 不设并发上限（行为与 B1 之前一致）。
     */
    @Autowired(required = false) private ResumeQuota resumeQuota;

    /** [Fix-Lifecycle] 受信终态通知队列（复用现有 NotificationQueue，生产注入给每个 teammate loop）。 */
    @Autowired(required = false) private NotificationQueue notificationQueue;
    @Autowired(required = false) private com.nexusai.application.agent.compact.AutoCompactor autoCompactor;
    @Autowired(required = false) private com.nexusai.application.agent.compact.CompactThresholdSystem compactThresholdSystem;
    @Autowired(required = false) private com.nexusai.application.agent.permission.hook.HookRegistry hookRegistry;

    /** 允许从 sidecar 恢复的非 bypass 权限模式白名单 · 对齐 CC Bs 守卫。 */
    private static final Set<String> RESUMABLE_PERMISSION_MODES =
        Set.of("default", "acceptEdits", "plan", "dontAsk", "auto");

    /**
     * [B1 meta] 会话目录解析缝 · 生产 = {@link ResumeService#resolveSessionDir}，
     * 单测可注入临时目录（⛔ 不写用户真实 config home）。
     */
    private volatile Function<String, Path> sessionDirResolver = ResumeService::resolveSessionDir;

    /** 最近一次 sidecar 持久化失败详情（实例字段，非 static；对调用方/诊断可见）。 */
    private volatile String lastMetaPersistFailure;

    /** 可选 sidecar 持久化失败告警监听器（非 static，便于调用方/测试观测失败而非静默吞错）。 */
    private volatile BiConsumer<String, String> persistenceWarningListener;

    /**
     * 测试/接线用构造器：注入 TaskFrameworkService（BackgroundTask 状态层）。
     */
    public SpawnInProcess(TaskFrameworkService taskFrameworkService) {
        this.taskFrameworkService = taskFrameworkService;
        this.registry = new InProcessTeammateTaskRegistry(taskFrameworkService);
    }

    /** Spring 构造器（@Component；TaskFrameworkService 经字段注入）。 */
    public SpawnInProcess() {
        // registry 惰性创建：Spring 字段注入完成后 registry() 首次调用才建
    }

    /**
     * 注册表访问 · 惰性创建：若构造器未建（Spring 路径），用当前
     * {@link #taskFrameworkService} 字段（Spring 已注入）创建。
     */
    public InProcessTeammateTaskRegistry registry() {
        InProcessTeammateTaskRegistry r = registry;
        if (r == null) {
            synchronized (this) {
                r = registry;
                if (r == null) {
                    r = new InProcessTeammateTaskRegistry(taskFrameworkService);
                    registry = r;
                }
            }
        }
        return r;
    }

    /** 测试/接线用 setter（sdkEventQueue · 终端 SDK 链）. */
    public void setSdkEventQueue(SdkEventQueue sdkEventQueue) {
        this.sdkEventQueue = sdkEventQueue;
    }

    /** 测试/接线用 setter（taskService · tryClaimNextTask）. */
    public void setTaskService(TaskService taskService) {
        this.taskService = taskService;
    }

    /** 测试/接线用 setter（subagentExecutor · runAgent 等价委托）. */
    public void setSubagentExecutor(SubagentExecutor subagentExecutor) {
        this.subagentExecutor = subagentExecutor;
    }

    /** 测试/接线用 setter（teamHelpers · kill 时 removeMemberByAgentId）. */
    public void setTeamHelpers(TeamHelpers teamHelpers) {
        this.teamHelpers = teamHelpers;
    }

    /** 测试/接线用 setter（teamStatusPublisher · spawn 成员落盘后 member_joined 推送）. */
    public void setTeamStatusPublisher(TeamStatusPublisher teamStatusPublisher) {
        this.teamStatusPublisher = teamStatusPublisher;
    }

    /** 测试/接线用 setter（messageService · 完成通知链 outboundSink 落库）. */
    public void setMessageService(com.nexusai.domain.session.MessageService messageService) {
        this.messageService = messageService;
    }

    /** 测试/接线用 setter（sessionMapper · Leader 会话列活读桥）. */
    public void setSessionMapper(SessionMapper sessionMapper) {
        this.sessionMapper = sessionMapper;
    }

    /** 测试/接线用 setter（agentNameRegistry · teammate 注册/退役）. */
    public void setAgentNameRegistry(AgentNameRegistry agentNameRegistry) {
        this.agentNameRegistry = agentNameRegistry;
    }

    /** 测试/接线用 setter（resumeQuota · 会话级并发槽，spawn/resume 共用）。 */
    public void setResumeQuota(ResumeQuota resumeQuota) {
        this.resumeQuota = resumeQuota;
    }

    /** 测试/接线用 setter（notificationQueue · 受信 teammate_terminated 通道）。 */
    public void setNotificationQueue(NotificationQueue notificationQueue) {
        this.notificationQueue = notificationQueue;
    }

    /**
     * [Fix-Lifecycle] JVM 退出钩子：仅中止全部活跃 teammate 的内存生命周期控制器，
     * 绝不删除任何持久化会话的磁盘 team 目录（JVM 多会话铁律）。
     */
    @jakarta.annotation.PreDestroy
    public void shutdownActiveTeammatesOnJvmExit() {
        InProcessTeammateTaskRegistry r = this.registry;
        if (r == null) {
            return;
        }
        int aborted = 0;
        for (AutonomousAgentLoop loop : r.listLoops()) {
            if (loop == null) continue;
            try {
                InProcessTeammateTaskState st = loop.taskState();
                if (st != null && st.abortController() != null) {
                    st.abortController().abort();
                    aborted++;
                }
            } catch (Exception e) {
                log.warn("[SpawnInProcess] @PreDestroy abort teammate 异常: {}", e.toString());
            }
        }
        if (aborted > 0) {
            log.info("[SpawnInProcess] @PreDestroy 已中止 {} 个活跃 teammate 内存线程（未删任何磁盘目录）", aborted);
        }
    }

    /** 测试/接线用 setter（会话目录解析缝 · meta sidecar 落盘位置）. */
    public void setSessionDirResolver(Function<String, Path> sessionDirResolver) {
        this.sessionDirResolver = sessionDirResolver != null
            ? sessionDirResolver : ResumeService::resolveSessionDir;
    }

    /** 最近一次 sidecar 持久化失败说明（成功写入后清空为 null）。 */
    public String getLastMetaPersistFailure() {
        return lastMetaPersistFailure;
    }

    /** 注册 sidecar 持久化失败告警监听器（agentId, reason）。 */
    public void setPersistenceWarningListener(BiConsumer<String, String> listener) {
        this.persistenceWarningListener = listener;
    }

    // ════════════════════════════════════════════════════════════════════
    // 数据契约 · 对齐 CC spawnInProcess.ts InProcessSpawnConfig/InProcessSpawnOutput
    // ════════════════════════════════════════════════════════════════════

    /**
     * spawn 配置 · 对齐 CC spawnInProcess.ts:59-72 InProcessSpawnConfig。
     *
     * <p>[Batch2 S1] 扩展 {@code agentType}/{@code cwd}（CC appendTeamMember 需要，
     * spawnMultiAgent.ts:497/505）：teammate 落盘 config.json members 时携带 agent_type 与 cwd。
     */
    public record InProcessSpawnConfig(
        String name,
        String teamName,
        String prompt,
        String color,
        boolean planModeRequired,
        String model,
        String agentType,
        String cwd,
        /**
         * [B3 重拉] 从 transcript 读出的历史（teammate 重拉时非空）· 对齐 CC
         * {@code spawnInProcessTeammate({resumableAgentId, resumeMessages})}。
         * null = 首次 spawn；非 null（可为空列表）= resume 重拉。
         */
        java.util.List<AgentMessage> resumeMessages,
        /** 绝对 effort 档位（可空；忽略相对档 lower/higher）。 */
        String effort,
        /** 恢复/显式指定的非 bypass 权限模式（可空 → 按 leaderMode 经 d() 推导）。 */
        String permissionMode,
        /** 是否由用户显式选择的权限模式（仅当 permissionMode 有效恢复时保留）。 */
        boolean modePickedByPerson
    ) {
        /**
         * 8 参首次 spawn 便利构造器（以正确初启默认值派生）。
         */
        public InProcessSpawnConfig(String name, String teamName, String prompt, String color,
                                    boolean planModeRequired, String model, String agentType,
                                    String cwd) {
            this(name, teamName, prompt, color, planModeRequired, model, agentType, cwd,
                null, null, null, false);
        }

        /**
         * 6 参首次 spawn 便利构造器（缺省 agentType/cwd=null）。
         */
        public InProcessSpawnConfig(String name, String teamName, String prompt, String color,
                                    boolean planModeRequired, String model) {
            this(name, teamName, prompt, color, planModeRequired, model, null, null);
        }
    }

    /**
     * spawn 上下文 · 对齐 CC spawnInProcess.ts:51-54 SpawnContext（setAppState + toolUseId）。
     */
    public record SpawnContext(String parentSessionId, String toolUseId) {}

    /**
     * spawn 输出 · 对齐 CC spawnInProcess.ts:77-90 InProcessSpawnOutput。
     *
     * <p>[S1-T4] 原 {@code teammateContext} 组件（ThreadLocal 运行时载体槽）已删：该槽全仓
     * <b>只写不读</b>（{@code .teammateContext()} 0 命中），身份数据由 {@code taskState.identity()}
     * 承载（纯数据、随 taskState 显式传递）。
     */
    public record InProcessSpawnOutput(
        boolean success,
        String agentId,
        String taskId,
        AbortControllerFactory.AbortControllerRef abortController,
        String error,
        String failureCode,
        com.nexusai.application.agent.subagent.StrandedRetryClass retryClass
    ) {
        /** 5 参兼容构造：仅服务既有外部/测试构造点；失败严格默认 TERMINAL（绝不降级为可重试）。 */
        public InProcessSpawnOutput(
            boolean success,
            String agentId,
            String taskId,
            AbortControllerFactory.AbortControllerRef abortController,
            String error
        ) {
            this(success, agentId, taskId, abortController, error,
                success ? null : "resume_failed",
                success ? null : com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // spawnInProcessTeammate
    // ════════════════════════════════════════════════════════════════════

    /**
     * 生成 agentId · 对齐 CC utils/agentId.ts:25-27 formatAgentId（name@team）。
     */
    public static String formatAgentId(String agentName, String teamName) {
        return agentName + "@" + teamName;
    }

    /**
     * 自动名基础形 · 对齐 CC {@code u(i)}（claude.exe @342172293）：
     * {@code i.replace(/[^A-Za-z0-9_-]+/g,"-").replace(/^-+/,"").slice(0,64)}，空 → {@code "agent"}。
     */
    static String autoNameBase(String name) {
        if (name == null) {
            return "agent";
        }
        String base = INVALID_NAME_CHARS.matcher(name).replaceAll("-").replaceAll("^-+", "");
        if (base.length() > 64) {
            base = base.substring(0, 64);
        }
        return base.isEmpty() ? "agent" : base;
    }

    /** CC {@code u(i)} 的清洗正则（连续非法段 → 单个 '-'）。 */
    private static final Pattern INVALID_NAME_CHARS = Pattern.compile("[^A-Za-z0-9_-]+");

    /** 撞名自动递增后缀上限（防极端异常死循环）。 */
    private static final int MAX_NAME_SUFFIX_ATTEMPTS = 10_000;

    /** 按 ownerSessionId 隔离的并发 spawn/resume 在途名字预留表（实例级，无全 JVM 全局锁）。 */
    private final ConcurrentHashMap<String, Set<String>> inflightNamesByOwner = new ConcurrentHashMap<>();

    /** 名字分配与在途预留结果（{@code rejectedReason} 非 null ⇒ 不可注册，spawn 失败）。 */
    record TeammateNameAllocation(
        String name,
        String reservedNormKey,
        String rejectedReason,
        String failureCode,
        com.nexusai.application.agent.subagent.StrandedRetryClass retryClass
    ) {
        static TeammateNameAllocation ok(String name, String reservedNormKey) {
            return new TeammateNameAllocation(name, reservedNormKey, null, null, null);
        }

        static TeammateNameAllocation rejected(
                String name, String reason, String failureCode,
                com.nexusai.application.agent.subagent.StrandedRetryClass retryClass) {
            return new TeammateNameAllocation(name, null, reason, failureCode,
                retryClass != null ? retryClass
                    : com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }
    }

    private static boolean containsControlChars(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7F || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static String formatSuffixedCandidate(String base, int suffix) {
        String suffixStr = "-" + suffix;
        int maxBaseLen = 64 - suffixStr.length();
        String truncated = base.length() > maxBaseLen ? base.substring(0, maxBaseLen) : base;
        return truncated + suffixStr;
    }

    private static String normalizeInflightKey(String name) {
        return com.nexusai.application.agent.messaging.PeerAddressing.normalizeName(name);
    }

    private boolean hasLiveLoopForOwner(String ownerSessionId, String candidateAgentId) {
        if (candidateAgentId == null || candidateAgentId.isBlank() || registry == null) {
            return false;
        }
        return registry.findByAgentId(candidateAgentId)
            .filter(loop -> loop.taskState() != null && loop.taskState().identity() != null
                && ownerSessionId.equals(loop.taskState().identity().parentSessionId()))
            .filter(loop -> !loop.isAborted()
                && (taskFrameworkService == null || loop.isRunningInProcessTeammate()))
            .isPresent();
    }

    private void releaseInflightName(String ownerSessionId, String reservedNormKey) {
        if (ownerSessionId == null || ownerSessionId.isBlank()
                || reservedNormKey == null || reservedNormKey.isBlank()) {
            return;
        }
        inflightNamesByOwner.computeIfPresent(ownerSessionId, (k, active) -> {
            active.remove(reservedNormKey);
            return active.isEmpty() ? null : active;
        });
    }

    private Set<String> collectTeamMemberNamesLower(String teamName) {
        Set<String> occupied = new HashSet<>();
        if (teamHelpers != null && teamName != null && !teamName.isBlank()) {
            for (String member : teamHelpers.listMemberNames(teamName)) {
                if (member != null && !member.isBlank()) {
                    occupied.add(member.toLowerCase(Locale.ROOT));
                }
            }
        }
        return occupied;
    }

    /**
     * 原子分配并预留 teammate 名字（对齐 CC {@code oe}/{@code SUi} 与 {@code Bs}）：
     * <ul>
     *   <li>空白 / 控制字符 / 保留名（main/team-lead/user/system 任意拼写）/ agent-id 形 / session-id UUID 形 / 非法格式 ⇒ 硬拒（绝不靠 -2 绕过）。</li>
     *   <li>{@code isResume == true}（真 resume，含历史缺失降级 resume）：绝不因 {@code team.members} 历史条目改名；若被同会话活体/在途占用则硬拒，保原名与原 agentId。</li>
     *   <li>{@code isResume == false}（新 spawn）：在同 {@code ownerSessionId} 原子临界区内综合校验磁盘 {@code team.members}（大小写不敏感）、{@code agentNameRegistry}、活体 loop 与在途预留表，撞名时自动分配 {@code base-2}/{@code base-3}… 并完成在途预留（释放前确保磁盘/注册表/loop 全部落位或回滚），并发双 spawn 恒唯一。</li>
     * </ul>
     */
    private TeammateNameAllocation allocateAndReserveTeammateName(
            String ownerSessionId, String teamName, String requestedName, boolean isResume) {
        if (requestedName == null || requestedName.isBlank()) {
            return TeammateNameAllocation.rejected(requestedName, "name is required",
                "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }
        if (containsControlChars(requestedName)) {
            return TeammateNameAllocation.rejected(requestedName,
                "control characters are not allowed in agent names",
                "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }
        String rejection = AgentNameRegistry.registrationRejectionReason(requestedName);
        if (rejection != null) {
            return TeammateNameAllocation.rejected(requestedName, rejection,
                "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }
        String base = autoNameBase(requestedName);
        String baseRejection = AgentNameRegistry.registrationRejectionReason(base);
        if (baseRejection != null) {
            return TeammateNameAllocation.rejected(requestedName, baseRejection,
                "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }
        if (!AgentNameRegistry.isValidAgentName(base)) {
            return TeammateNameAllocation.rejected(requestedName, AgentNameRegistry.NAME_FORMAT_HINT,
                "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
        }

        if (isResume) {
            String normBase = normalizeInflightKey(base);
            String expectedAgentId = formatAgentId(base, teamName);
            String[] rejectHolder = {null};
            String[] codeHolder = {null};
            com.nexusai.application.agent.subagent.StrandedRetryClass[] retryHolder = {null};
            inflightNamesByOwner.compute(ownerSessionId, (k, existing) -> {
                Set<String> active = existing != null ? existing : new HashSet<>();
                if (active.contains(normBase)) {
                    rejectHolder[0] = "name \"" + base + "\" is already being resumed; concurrent resume in progress";
                    codeHolder[0] = "in_progress";
                    retryHolder[0] = com.nexusai.application.agent.subagent.StrandedRetryClass.IN_PROGRESS;
                    return existing;
                }
                if (registry != null) {
                    AutonomousAgentLoop existingLoop = registry.findByAgentId(expectedAgentId)
                        .filter(loop -> loop.taskState() != null && loop.taskState().identity() != null
                            && ownerSessionId.equals(loop.taskState().identity().parentSessionId()))
                        .orElse(null);
                    if (existingLoop != null) {
                        if (existingLoop.isAborted()) {
                            rejectHolder[0] = "teammate \"" + expectedAgentId + "\" is still stopping";
                            codeHolder[0] = "still_stopping";
                            retryHolder[0] = com.nexusai.application.agent.subagent.StrandedRetryClass.STILL_STOPPING;
                            return existing;
                        }
                        if (taskFrameworkService == null || existingLoop.isRunningInProcessTeammate()) {
                            rejectHolder[0] = "name \"" + base + "\" is already occupied; refusing to spawn a renamed duplicate";
                            codeHolder[0] = "in_progress";
                            retryHolder[0] = com.nexusai.application.agent.subagent.StrandedRetryClass.IN_PROGRESS;
                            return existing;
                        }
                    }
                }
                if (agentNameRegistry != null) {
                    AgentNameRegistry.AgentNameEntry activeEntry =
                        agentNameRegistry.resolveActiveEntry(ownerSessionId, base);
                    if (activeEntry != null) {
                        if (expectedAgentId.equalsIgnoreCase(activeEntry.agentId())) {
                            rejectHolder[0] = "name \"" + base + "\" is already occupied; refusing to spawn a renamed duplicate";
                            codeHolder[0] = "in_progress";
                            retryHolder[0] = com.nexusai.application.agent.subagent.StrandedRetryClass.IN_PROGRESS;
                        } else {
                            rejectHolder[0] = "name \"" + base + "\" is already occupied by \""
                                + activeEntry.agentId() + "\"; refusing to spawn a renamed duplicate";
                            codeHolder[0] = "name_conflict";
                            retryHolder[0] = com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL;
                        }
                        return existing;
                    }
                }
                active.add(normBase);
                return active;
            });
            if (rejectHolder[0] != null) {
                return TeammateNameAllocation.rejected(base, rejectHolder[0], codeHolder[0], retryHolder[0]);
            }
            return TeammateNameAllocation.ok(base, normBase);
        }

        Set<String> occupiedTeamMembers = collectTeamMemberNamesLower(teamName);
        for (int attempt = 0; attempt < 32; attempt++) {
            String[] chosen = {null, null};
            inflightNamesByOwner.compute(ownerSessionId, (k, existing) -> {
                Set<String> active = existing != null ? existing : new HashSet<>();
                for (int suffix = 1; suffix <= MAX_NAME_SUFFIX_ATTEMPTS; suffix++) {
                    String candidate = (suffix == 1) ? base : formatSuffixedCandidate(base, suffix);
                    if (AgentNameRegistry.registrationRejectionReason(candidate) != null
                            || !AgentNameRegistry.isValidAgentName(candidate)) {
                        continue;
                    }
                    String lower = candidate.toLowerCase(Locale.ROOT);
                    String norm = normalizeInflightKey(candidate);
                    if (occupiedTeamMembers.contains(lower) || active.contains(norm)) {
                        continue;
                    }
                    if (agentNameRegistry != null
                            && agentNameRegistry.resolveActiveEntry(ownerSessionId, candidate) != null) {
                        continue;
                    }
                    if (hasLiveLoopForOwner(ownerSessionId, formatAgentId(candidate, teamName))) {
                        continue;
                    }
                    active.add(norm);
                    chosen[0] = candidate;
                    chosen[1] = norm;
                    return active;
                }
                return existing;
            });

            if (chosen[0] == null) {
                return TeammateNameAllocation.rejected(requestedName,
                    "no available suffixed teammate name for \"" + base + "\"",
                    "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }

            // 预留后复查磁盘名册（消除 pre-read 与 compute 之间的极窄落盘窗口）
            if (teamHelpers != null && teamName != null && !teamName.isBlank()) {
                Set<String> refreshed = collectTeamMemberNamesLower(teamName);
                if (refreshed.contains(chosen[0].toLowerCase(Locale.ROOT))) {
                    occupiedTeamMembers.addAll(refreshed);
                    releaseInflightName(ownerSessionId, chosen[1]);
                    continue;
                }
            }
            return TeammateNameAllocation.ok(chosen[0], chosen[1]);
        }
        return TeammateNameAllocation.rejected(requestedName,
            "failed to reserve unique teammate name after retries",
            "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
    }

    /** 换名副本（record 不可变）· 必须显式保真全部 12 字段，不得丢 effort/permissionMode/modePickedByPerson。 */
    static InProcessSpawnConfig copyWithName(InProcessSpawnConfig config, String name) {
        return new InProcessSpawnConfig(name, config.teamName(), config.prompt(), config.color(),
            config.planModeRequired(), config.model(), config.agentType(), config.cwd(),
            config.resumeMessages(), config.effort(), config.permissionMode(),
            config.modePickedByPerson());
    }

    /**
     * CC 2.1.334 {@code d(leaderMode, planModeRequired)} 权限继承推导（exe 392,330,900..392,330,980）：
     * {@code if (planModeRequired) return "plan"; if ("plan".equals(leaderMode) || "dontAsk".equals(leaderMode)) return "default"; return leaderMode ?? "default";}
     */
    public static String deriveInheritedPermissionMode(String leaderMode, boolean planModeRequired) {
        if (planModeRequired) {
            return "plan";
        }
        if ("plan".equals(leaderMode) || "dontAsk".equals(leaderMode)) {
            return "default";
        }
        return (leaderMode == null || leaderMode.isBlank()) ? "default" : leaderMode.trim();
    }

    /** 仅保留绝对 effort 档位（忽略 relative "lower"/"higher"）。 */
    public static String normalizeAbsoluteEffort(String effort) {
        if (effort == null || effort.isBlank()) {
            return null;
        }
        String trimmed = effort.trim();
        if ("lower".equalsIgnoreCase(trimmed) || "higher".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    /** 按显式 parentSessionId 解析当前 leader 会话生效权限模式（无全局状态；缺省 "default"）。 */
    String resolveLeaderPermissionMode(String parentSessionId) {
        if (sessionMapper == null || parentSessionId == null || parentSessionId.isBlank()
                || SessionKeys.isNoSession(parentSessionId)) {
            return "default";
        }
        try {
            SessionRecord record = sessionMapper.selectOneById(parentSessionId);
            if (record == null) {
                return "default";
            }
            String literal = SessionPermissionOverlay.effectiveModeCcLiteral(
                record.getSessionPermissionRules(), record.getPermissionMode());
            return (literal != null && !literal.isBlank()) ? literal.trim() : "default";
        } catch (Exception e) {
            log.warn("[spawnInProcessTeammate] 读取 leader 会话权限模式失败 session={}: {}",
                parentSessionId, e.getMessage());
            return "default";
        }
    }

    /**
     * 生成 taskId · 对齐 CC Task.ts:98-105 generateTaskId：前缀 + 8 位随机（36 字母表）。
     */
    public static String generateTaskId() {
        StringBuilder id = new StringBuilder("t"); // TASK_ID_PREFIXES in_process_teammate='t'
        for (int i = 0; i < 8; i++) {
            id.append(TASK_ID_ALPHABET.charAt(RNG.nextInt(TASK_ID_ALPHABET.length())));
        }
        return id.toString();
    }

    /**
     * Spawn 一个 in-process teammate · 对齐 CC spawnInProcess.ts:104-216 spawnInProcessTeammate。
     *
     * <p>流程：
     * <ol>
     *   <li>agentId = formatAgentId(name, teamName)（:112）</li>
     *   <li>taskId = generateTaskId（'t' 前缀，:113）</li>
     *   <li>独立 abortController（:122）</li>
     *   <li>parentSessionId = context.parentSessionId（:125 getSessionId）</li>
     *   <li>TeammateIdentity（:128-135；[S1-T4] 原 ThreadLocal 运行时载体已删）</li>
     *   <li>description = {@code `${name}: ${prompt.substring(0,50)}...`}（:155）</li>
     *   <li>taskState 全量初始化（permissionMode = planModeRequired?'plan':'default'，:157-180）</li>
     *   <li>registerTask 桥接（:191 → registry）</li>
     *   <li>创建 + 接线 AutonomousAgentLoop → 启动 runTeammateLoop（fire-and-forget，生产可达）</li>
     * </ol>
     *
     * @return SpawnOutput（success/agentId/taskId/abortController/teammateContext）
     */
    public InProcessSpawnOutput spawnInProcessTeammate(InProcessSpawnConfig config, SpawnContext context) {
        return spawnOrResume(config, context, false);
    }

    /**
     * Resume 一个已结束的 in-process teammate（对齐 CC {@code resumeInProcessTeammate}）：
     * 复用与 {@link #spawnInProcessTeammate} 完全一致的 Leader 会话校验、D3 + owner 前置硬门、
     * 锁内 owner 占位与 12 字段初始化路径，但显式标定 {@code isResume=true}，绝不因 {@code team.members}
     * 历史条目而自动追加 {@code -2} 后缀造副本（即使历史缺失降级 resume 亦保原名与原 agentId）。
     */
    public InProcessSpawnOutput resumeInProcessTeammate(InProcessSpawnConfig config, SpawnContext context) {
        return spawnOrResume(config, context, true);
    }

    private InProcessSpawnOutput spawnOrResume(InProcessSpawnConfig config, SpawnContext context, boolean isResume) {
        // parentSessionId = Leader's session（CC :125 getSessionId）
        // ── [fail-loud · 2026-09-22 用户裁定] 取不到 Leader 真实会话键 ⇒ 直接抛，⛔ 不回落 ──
        // WHY（改前缺陷 · 已读码复核）: 改前本行是
        //   `parentSessionId = context.parentSessionId() != null ? ... : TaskService.getTaskListId(null, null)`。
        //   TaskService.getTaskListId 的最终回退是**进程级共享 UUID**（PROCESS_SESSION_ID，TaskService:335，
        //   永不返回 null/blank），中间还可能命中 nexusai.team.name（**team 名**）/ nexusai.taskListId
        //   （任务列表键）—— 于是「真 Leader 会话取不到」（config.json 无 leadSessionId / 读取失败 /
        //   SubagentTool 侧 ctx.sessionId() 为 null）被静默替换成一个**看起来像会话的伪造键**喂下去：
        //   TeammateIdentity.parentSessionId / loop.setTaskListId / teammate 执行 TUC 的 sessionId
        //   全挂在该幻影键上 ⇒ CwdResolution / SessionStorage 按「未知会话」在**链路深处**抛
        //   （报错点离根因很远、无「Leader 会话缺失」上下文），权限/transcript/file-history 亦锚到
        //   不存在的会话。用户裁定：「取不到就报错」「⛔ 不许回落到进程 UUID / team 名 / 任何看起来像
        //   会话的伪造值」。
        // 位置：**在 try 之前**抛出（⛔ 不能被本方法末尾的 catch (Exception) 吞成
        //   InProcessSpawnOutput(false,...)）—— 调用方须真实看到异常：
        //   Agent 工具路径 = SubagentTool.spawnTeammate（异常穿出 tool.execute → StreamingToolExecutor
        //   catch(Throwable) 转 ToolResult.error 给模型）；REST 路径 = TeamController.spawnMember
        //   （catch → ConflictException → 409，沿用该端点既有「spawn 失败 = 409」契约）。
        // 边界：只拦 teammate 这一条链；「确无会话」的合法降级路径（入站 MCP / 无会话 plan provider /
        //   workflow worker / standalone fork 子代理）仍走 SessionKeys.NO_SESSION + CwdResolution 命名出口。
        String parentSessionId = requireLeaderSessionId(context, config);

        // ── [Fix-Recovery D1] 复用 NotificationQueue 精确 owner 关闭/可取消 dispatch lease，
        //   与 SessionService.delete -> closeSessionForTaskNotifications 严格线性化：
        //   - 关闭先赢：拒绝注册与起线程，仅回滚本次资源到原状态，0 loop / 0 task / 0 roster / 0 meta / 0 Provider；
        //   - 启动先赢：已注册实例可被 onSessionClose 精确按本次 taskId 中止并逐出，绝不误杀后来同 agentId 实例、绝不毁旧历史。
        final Object startupLock = new Object();
        final AtomicBoolean cancelledBySessionClose = new AtomicBoolean(false);
        final AtomicReference<AutonomousAgentLoop> startedLoopRef = new AtomicReference<>();
        final AtomicReference<String> startedTaskIdRef = new AtomicReference<>();
        final AtomicReference<AbortControllerFactory.AbortControllerRef> createdAcRef = new AtomicReference<>();
        AutoCloseable sessionCloseLease = null;
        if (notificationQueue != null) {
            sessionCloseLease = notificationQueue.registerActiveTaskNotificationDispatch(parentSessionId, () -> {
                AutonomousAgentLoop loopToTerminate;
                String tidToEvict;
                AbortControllerFactory.AbortControllerRef acToAbort = null;
                synchronized (startupLock) {
                    cancelledBySessionClose.set(true);
                    loopToTerminate = startedLoopRef.get();
                    tidToEvict = startedTaskIdRef.get();
                    if (loopToTerminate == null) {
                        acToAbort = createdAcRef.get();
                    }
                }
                if (loopToTerminate != null) {
                    try {
                        loopToTerminate.terminateForSessionCleanup();
                    } catch (Exception e) {
                        log.warn("[spawnInProcessTeammate] 会话关闭中止在途 teammate 异常 taskId={}: {}",
                            tidToEvict, e.toString());
                    }
                    if (tidToEvict != null) {
                        try {
                            registry().evictTerminalTask(tidToEvict);
                        } catch (Exception e) {
                            log.warn("[spawnInProcessTeammate] 会话关闭逐出在途 teammate 异常 taskId={}: {}",
                                tidToEvict, e.toString());
                        }
                    }
                } else if (acToAbort != null) {
                    try {
                        acToAbort.abort();
                    } catch (Exception ignore) {
                        // best-effort abort before runner start
                    }
                }
            });
            if (sessionCloseLease == null) {
                String failedAgentId = formatAgentId(config.name(), config.teamName());
                log.warn("[spawnInProcessTeammate] 拒绝 {} {} (owner 会话已关闭): session={}",
                    isResume ? "resume" : "spawn", failedAgentId, parentSessionId);
                return new InProcessSpawnOutput(false, failedAgentId, null, null,
                    "Cannot spawn teammate: owner session is closed.",
                    "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }
        }

        try {
            // ── [D3 + owner 前置硬门] team 不存在或 leadSessionId 不属于 parentSessionId → 早拒（零副作用）──
            if (teamHelpers != null) {
                if (config.teamName() == null || config.teamName().isBlank()
                        || !teamHelpers.teamExists(config.teamName())) {
                    String failedAgentId = formatAgentId(config.name(), config.teamName());
                    String errorMsg = "Cannot spawn teammate: team \"" + config.teamName() + "\" does not exist.";
                    log.warn("[spawnInProcessTeammate] 拒绝 spawn {} (D3 team 不存在): {}", failedAgentId, errorMsg);
                    return new InProcessSpawnOutput(false, failedAgentId, null, null, errorMsg,
                        "team_missing", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
                }
                String actualLeadSessionId = teamHelpers.leadSessionId(config.teamName());
                if (actualLeadSessionId == null || actualLeadSessionId.isBlank()
                        || !parentSessionId.equals(actualLeadSessionId)) {
                    String failedAgentId = formatAgentId(config.name(), config.teamName());
                    String errorMsg = "Cannot spawn teammate: team \"" + config.teamName()
                        + "\" is not owned by this session.";
                    log.warn("[spawnInProcessTeammate] 拒绝 spawn {} (team owner 不匹配): team={}",
                        failedAgentId, config.teamName());
                    return new InProcessSpawnOutput(false, failedAgentId, null, null, errorMsg,
                        "owner_mismatch", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
                }
            }

            if (cancelledBySessionClose.get() || isOwnerSessionClosed(parentSessionId)) {
                String failedAgentId = formatAgentId(config.name(), config.teamName());
                log.warn("[spawnInProcessTeammate] 拒绝 {} {} (owner 会话在校验期关闭): session={}",
                    isResume ? "resume" : "spawn", failedAgentId, parentSessionId);
                return new InProcessSpawnOutput(false, failedAgentId, null, null,
                    "Cannot spawn teammate: owner session is closed.",
                    "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }

            // ── [Fix-Hop-Name] 原子校验/分配并预留名字：新 spawn 撞名自动 -2/-3，真 resume 保原名不造副本 ──
            TeammateNameAllocation allocation = allocateAndReserveTeammateName(
                parentSessionId, config.teamName(), config.name(), isResume);
            if (allocation.rejectedReason() != null) {
                String failedAgentId = formatAgentId(config.name(), config.teamName());
                String errorMsg = "Teammate name \"" + config.name() + "\" cannot be registered: "
                    + allocation.rejectedReason();
                log.warn("[spawnInProcessTeammate] 拒绝 {} {}: {}",
                    isResume ? "resume" : "spawn", failedAgentId, errorMsg);
                return new InProcessSpawnOutput(false, failedAgentId, null, null, errorMsg,
                    allocation.failureCode() != null ? allocation.failureCode() : "name_conflict",
                    allocation.retryClass() != null ? allocation.retryClass()
                        : com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }
            final String reservedNormKey = allocation.reservedNormKey();
            if (!allocation.name().equals(config.name())) {
                config = copyWithName(config, allocation.name());
            }
            String agentId = formatAgentId(config.name(), config.teamName());
            String taskId = generateTaskId();
            log.info("[spawnInProcessTeammate] {} {} (taskId: {})",
                isResume ? "Resuming" : "Spawning", agentId, taskId);

            // ── [B3 配额门] 会话级并发槽 · 对齐 CC 启动门 {@code Ar}（偏移 334098803）——
            //   {@code if (getConcurrentSubagents() >= Tr()) return "Concurrent subagent limit reached..."}。
            //   满 → 直接拒（⛔ 不排队）；槽句柄在成功后交 registry，由终态逐出管线释放（只释放一次）。
            ResumeQuota.Release quotaSlot = null;
            boolean quotaHandedOff = false;
            boolean placeholderWritten = false;
            long placeholderJoinedAt = -1L;
            boolean identityRegistered = false;
            boolean taskRegistered = false;
            boolean spawnStarted = false;
            AbortControllerFactory.AbortControllerRef abortController = null;
            Path metaPath = resolveTeammateMetaPath(parentSessionId, agentId);
            boolean metaExistedBefore = metaPath != null && java.nio.file.Files.exists(metaPath);

            try {
                if (cancelledBySessionClose.get() || isOwnerSessionClosed(parentSessionId)) {
                    return new InProcessSpawnOutput(false, agentId, taskId, null,
                        "Cannot spawn teammate: owner session is closed.",
                        "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
                }
                if (resumeQuota != null) {
                    quotaSlot = resumeQuota.tryAcquire(parentSessionId);
                    if (quotaSlot == null) {
                        String limitText = ResumeQuota.concurrentLimitText(resumeQuota.max());
                        log.warn("[spawnInProcessTeammate] 并发槽已满，拒绝 spawn {} (taskId={}) session={} "
                            + "occupied={}/{}（CC subagent_concurrency_cap，不排队）", agentId, taskId,
                            parentSessionId, resumeQuota.inUse(parentSessionId), resumeQuota.max());
                        return new InProcessSpawnOutput(false, agentId, taskId, null, limitText,
                            "session_full", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
                    }
                }
                // 独立 AbortController（不受 leader 中断，CC :122）
                final AbortControllerFactory.AbortControllerRef ac = AbortControllerFactory.create();
                abortController = ac;
                createdAcRef.set(ac);
                if (cancelledBySessionClose.get() || isOwnerSessionClosed(parentSessionId)) {
                    ac.abort();
                    return new InProcessSpawnOutput(false, agentId, taskId, null,
                        "Cannot spawn teammate: owner session was closed during spawn.",
                        "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
                }

            // ── [T1 · 消除 no-session] Leader 归属（sessionId + cwd）物化为「最小父 TUC」 ──
            // WHY（改前断链）: 本条链上 Leader 归属**本来就算出来了**，但只喂给「元数据 / 任务键」——
            //   parentSessionId 只进 TeammateIdentity（:240）与 loop.setTaskListId（:285，语义是任务列表
            //   桶键、不是 TUC.sessionId），leaderCwd 只作 appendTeamMember 的第 8 实参（算完即丢）。
            //   而 AutonomousAgentLoop.runOneTurn 调 teammate 入口时不带父 TUC ⇒
            //   SubagentExecutor.effectiveParentTuc == null ⇒ createSubagentContext.create(null, ...) 走
            //   hasParent=false 的 standalone 分支 ⇒ sessionId 置 SessionKeys.NO_SESSION 哨兵 ⇒
            //   transcript 目录 / effectiveCwd / 权限会话规则 / file-history / hook 桶**全部挂在幻影会话键**上
            //   （teammate 读写用户项目文件判「在工作目录之外」、授权落不到任何真实会话）。
            // 改法（对齐 CC/CCB 形态）: CCB inProcessRunner.ts:892-902 / :1197-1200 的 teammate **直接复用
            //   Leader 的 toolUseContext**（CC 一进程=一会话，sessionId/cwd 天生继承）；本仓一 JVM 多会话，
            //   该「继承」必须显式落在 TUC 快照上（同 SubagentExecutor.java:2297-2302 注释自述的取舍）
            //   ⇒ 这里把已算好的 (LeaderSessionId, LeaderCwd) 装成一个**最小父 TUC**，仅承载归属。
            // ⛔ 不伪造 identity: agentId 传 null（本 TUC 不是某个 agent 的身份；子代理 agentId 由
            //   create() 的 overrides 覆盖，父 agentId 不被 ToolUseContext.with() 读取）。
            // ⛔ 不用 ThreadLocal / 全局单例（会话态一律显式传参）：载体 = AutonomousAgentLoop 的实例字段，
            //   而该 loop 恒由本方法 `new`（1 loop = 1 teammate，生产无 Spring 注入点）。
            // ⛔ 不硬删 NO_SESSION 哨兵: 它仍服务入站 MCP / 无会话 plan provider / workflow worker 等
            //   合法降级路径（grep SessionKeys.NO_SESSION 多处消费）——本改动只让 **teammate 这条路**
            //   不再走到它。
            // [fail-loud] 走到这里 parentSessionId 必为**真实会话键**（requireLeaderSessionId 已把关）
            //   ⇒ leaderParentTuc 无条件构造（原「无会话 → null → 下游 NO_SESSION 降级」分支已删：
            //   那条降级正是本任务要消除的幻影会话键来源）。
            String leaderCwd = resolveSpawnCwd(config, parentSessionId);
            // effectiveCwd 显式钉为上面已算好的 leaderCwd（⛔ 不在下游另起一套路径算法；
            //   ToolUseContext 规范构造器的兜底 CwdResolution.getCwd(sessionId) 与 resolveSpawnCwd
            //   是同一个函数，此处显式传入还额外覆盖「config.cwd() 显式指定 cwd」的场景）。
            // ── [T1-A2 · 2026-09-22] 再挂 Leader 会话列活读桥（getAppState）──
            // WHY: 会话列（sessions.session_permission_rules）的**唯一生产读点**挂在
            //   LlmAgentLoop.doRun（:3443-3457 → appStateRef），teammate 不走那条链 ⇒ 改前它的父 TUC
            //   getAppState 是紧凑构造器兜底的恒等函数（ToolUseContext.java:469-470）⇒
            //   AgentLoopContext.mergeAppStatePermissionRules（:1604-1607）恒早退 ⇒
            //   「用户弹窗批准 → 下一轮同一工具调用仍弹」（= 用户最初的抱怨形态）。
            //   修法 = 给父 TUC 挂上与主会话**同语义**的读桥（读桥本体 =
            //   SessionPermissionOverlay.leaderAppStateReader，与 doRun 读同一份列解码）。
            //   ⛔ 必须活读（批准发生在 spawn 之后是常态），⛔ 不新增第二套状态机制。
            if (sessionMapper == null) {
                log.warn("[spawnInProcessTeammate] sessionMapper 未注入 ⇒ teammate 的父 TUC 无 Leader 会话列"
                    + "读桥：本轮起 SESSION 档授权（本会话允许编辑/允许读某目录）对 teammate **不可见**"
                    + "（批准后仍会再弹）—— agent={} leaderSession={}", agentId, parentSessionId);
            }
            ToolUseContext leaderParentTuc = buildLeaderParentTuc(parentSessionId, leaderCwd);

            // identity（纯数据载体）
            TeammateIdentity identity = new TeammateIdentity(
                agentId, config.name(), config.teamName(), config.color(),
                config.planModeRequired(), parentSessionId);

            // [S1-T4] 原 ThreadLocal 运行时载体（create 分支）已删：身份唯一载体 =
            //   上方 identity（纯数据）；abortController 亦已由 taskState.abortController 承载
            //   （生命周期同一对象，无信息丢失）。

            // description = `${name}: ${prompt.substring(0,50)}...`（CC :155）
            String prompt = config.prompt() != null ? config.prompt() : "";
            String description = config.name() + ": "
                + (prompt.length() > 50 ? prompt.substring(0, 50) + "..." : prompt);

            // [fix-resume] 按显式 parentSessionId 现解当前 leader 模式，并应用 CC SUi/d() 权限推导与 modePickedByPerson 门
            String leaderMode = resolveLeaderPermissionMode(parentSessionId);
            String effectivePermissionMode;
            boolean effectiveModePickedByPerson;
            String rawConfigMode = config.permissionMode() != null ? config.permissionMode().trim() : null;
            if (rawConfigMode != null
                    && !"bypassPermissions".equalsIgnoreCase(rawConfigMode)
                    && RESUMABLE_PERMISSION_MODES.contains(rawConfigMode)) {
                effectivePermissionMode = rawConfigMode;
                effectiveModePickedByPerson = config.modePickedByPerson();
            } else {
                effectivePermissionMode = deriveInheritedPermissionMode(leaderMode, config.planModeRequired());
                effectiveModePickedByPerson = false;
            }
            String effectiveEffort = normalizeAbsoluteEffort(config.effort());

            // taskState 全量初始化（CC :157-180 + SUi permissionMode: e.permissionMode ?? d(J(E).mode, a)）
            InProcessTeammateTaskState taskState = new InProcessTeammateTaskState(
                taskId, identity, prompt, config.model(),
                false, // awaitingPlanApproval（CC :170）
                effectivePermissionMode,
                null, // error
                new ArrayList<>(), // messages（CC :179）
                new HashSet<>(),   // inProgressToolUseIDs
                new ArrayList<>(), // pendingUserMessages（CC :178）
                false, // isIdle（CC :174）
                false, // shutdownRequested（CC :175）
                0,     // lastReportedToolCount（CC :176）
                0,     // lastReportedTokenCount（CC :177）
                abortController,
                null, // currentWorkAbortController
                // [A2] unregisterCleanup · 对齐 CC spawnInProcess.ts:183-188 registerCleanup(() => abortController.abort())
                //   会话删除时经 registry().cleanupSession 调用 → abort 生命周期控制器，runner 线程
                //   （runTeammateLoop 轮循 isAborted）检测 abort 自然退出
                //   （CC "Task state will be updated by the execution loop when it detects abort"）。
                () -> {
                    if (log.isInfoEnabled()) {
                        log.info("[spawnInProcessTeammate] cleanup: abort teammate {} (taskId={})", agentId, taskId);
                    }
                    ac.abort();
                },
                new ArrayList<>(), // onIdleCallbacks
                List.of() // recentActivities（活动摘要初始为空，运行时逐条采集）
            );

            // 创建 + 接线 AutonomousAgentLoop（生产调用方，R1 阻断项）
            AutonomousAgentLoop loop = new AutonomousAgentLoop();
            loop.setAgentId(agentId);
            loop.setAgentName(config.name());
            loop.setTeamName(config.teamName());
            loop.setTaskId(taskId);
            loop.setTaskListId(parentSessionId);
            // [T1 · 消除 no-session] 把 Leader 归属交给运行循环 → runOneTurn 作为父 TUC 透传
            //   teammate 命名入口 executeTeammateTurn ⇒ createSubagentContext.create 走 hasParent
            //   分支继承 sessionId / effectiveCwd（详见本方法内 leaderParentTuc 构造处注释）。
            loop.setLeaderParentTuc(leaderParentTuc);
            // 数据流日志（CLAUDE.md 编码后必须添加数据流日志 · 中文）：一眼可见 teammate 的会话归属
            if (log.isInfoEnabled()) {
                log.info("[spawnInProcessTeammate] Leader 归属已注入 teammate 执行上下文（数据流）: "
                    + "agent={} leaderSession={} leaderCwd={}（teammate 执行 TUC 将继承 sessionId/effectiveCwd；"
                    + "[fail-loud] leaderSession 恒为真实会话键 —— 取不到时本方法已在入口抛 "
                    + "MissingLeaderSessionException，此处不存在 null/伪造值）",
                    agentId, parentSessionId, leaderCwd);
            }
            loop.setAbortController(abortController);
            loop.setModel(config.model());
            loop.setEffort(effectiveEffort);
            loop.setModePickedByPerson(effectiveModePickedByPerson);
            loop.setSessionDirResolver(sessionDirResolver);
            loop.setTaskState(taskState);
            if (taskFrameworkService != null) loop.setTaskFrameworkService(taskFrameworkService);
            if (sdkEventQueue != null) loop.setSdkEventQueue(sdkEventQueue);
            if (taskService != null) loop.setTaskService(taskService);
            if (subagentExecutor != null) loop.setSubagentExecutor(subagentExecutor);
            if (teamHelpers != null) loop.setTeamHelpers(teamHelpers);
            if (teamStatusPublisher != null) loop.setTeamStatusPublisher(teamStatusPublisher);
            if (notificationQueue != null) loop.setNotificationQueue(notificationQueue);
            wireAutoCompactDependencies(loop);

            // W8-04 REWORK（反射器 E4）: 生产接线 outboundSink —— teammate 终端转换（completed/
            // failed/killed）产出的 task_status attachment 经 sink 落父会话消息库，使 GET /messages
            // 折叠链有真实 in_process_teammate 输入（否则附件被丢弃，折叠链在生产为 no-op 透传）。
            if (messageService != null) {
                loop.setOutboundSink(dto -> {
                    try {
                        messageService.appendMessage(dto);
                    } catch (Exception e) {
                        // [Fix C] 诊断可观测性：MyBatis-Flex/SQLite 包装异常 getMessage() 常为 null/空
                        //   （主工作区 20:33 实证 e.getMessage() 空）——补异常类名便于定位根因
                        //   （messages.role NOT NULL 违反 / session_id FK）。
                        log.warn("[spawnInProcessTeammate] teammate 终端 task_status attachment 落库失败 "
                            + "agent={} ({})：{}", agentId, e.getClass().getSimpleName(), e.getMessage());
                    }
                });
                log.info("[spawnInProcessTeammate] 已接线 outboundSink → MessageService.appendMessage "
                    + "（teammate 终端 task_status 通知链落库） agent={}", agentId);
            }

            // registerTask 桥接 + loop 注册（CC :191 → framework.ts:77-117）；
            // toolUseId 透传（CC spawnInProcess.ts:162 context.toolUseId）
            String toolUseId = context != null ? context.toolUseId() : null;

            // ── [B2 + owner 原子占位] 必须在 config.json 同一文件锁内再次核验 leadSessionId == parentSessionId 并写占位；
            //   失败/不匹配即硬拒并回滚（不得吞错后继续 spawn，根治 TOCTOU 竞态）。──
            if (teamHelpers != null) {
                TeamHelpers.PlaceholderReservation reservation;
                try {
                    reservation = teamHelpers.appendTeamMemberPlaceholderForOwner(
                        config.teamName(),
                        parentSessionId,
                        new TeamHelpers.TeamMemberRef(agentId, config.name(), config.agentType(),
                            config.model(), config.prompt(), config.color(), config.planModeRequired(),
                            "in-process", leaderCwd, "in-process"));
                } catch (com.nexusai.application.agent.tasks.TaskLock.LockAcquisitionException e) {
                    log.warn("[spawnInProcessTeammate] appendTeamMemberPlaceholderForOwner 锁竞争 agent={}: {}",
                        agentId, e.getMessage());
                    reservation = TeamHelpers.PlaceholderReservation.failed(
                        TeamHelpers.PlaceholderReservation.FailureReason.LOCK_CONTENTION);
                } catch (Exception e) {
                    log.warn("[spawnInProcessTeammate] appendTeamMemberPlaceholderForOwner 异常 agent={}: {}",
                        agentId, e.getMessage());
                    reservation = TeamHelpers.PlaceholderReservation.failed(
                        TeamHelpers.PlaceholderReservation.FailureReason.IO_OR_INTERNAL);
                }
                if (reservation == null || !reservation.written()) {
                    TeamHelpers.PlaceholderReservation.FailureReason reason = reservation != null
                        && reservation.failureReason() != null
                        ? reservation.failureReason()
                        : TeamHelpers.PlaceholderReservation.FailureReason.IO_OR_INTERNAL;
                    String failureCode;
                    com.nexusai.application.agent.subagent.StrandedRetryClass retryClass;
                    switch (reason) {
                        case LOCK_CONTENTION:
                            failureCode = "config_lock_contention";
                            retryClass = com.nexusai.application.agent.subagent.StrandedRetryClass.TRANSIENT;
                            break;
                        case TEAM_MISSING:
                            failureCode = "team_missing";
                            retryClass = com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL;
                            break;
                        case OWNER_MISMATCH:
                            failureCode = "owner_mismatch";
                            retryClass = com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL;
                            break;
                        default:
                            failureCode = "resume_failed";
                            retryClass = com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL;
                            break;
                    }
                    String errorMsg = "Cannot spawn teammate: failed to reserve member slot in team \""
                        + config.teamName() + "\" under this session (" + reason + ").";
                    log.warn("[spawnInProcessTeammate] 锁内 owner/占位失败，硬拒 spawn {} (taskId={}): team={} reason={} retryClass={}",
                        agentId, taskId, config.teamName(), reason, retryClass);
                    rollbackFailedSpawn(config.teamName(), parentSessionId, config.name(), agentId, taskId,
                        abortController, false, -1L, false, false, false, metaPath, metaExistedBefore);
                    return new InProcessSpawnOutput(false, agentId, taskId, null, errorMsg,
                        failureCode, retryClass);
                }
                placeholderWritten = true;
                placeholderJoinedAt = reservation.joinedAt();
            }

            // ── [Fix-Recovery D1] 线性化关闭判定与真实注册/写 meta/起线程边界 ──
            if (cancelledBySessionClose.get() || isOwnerSessionClosed(parentSessionId)) {
                log.warn("[spawnInProcessTeammate] owner 会话在占位后关闭，回滚并取消启动 {} (taskId={})",
                    agentId, taskId);
                rollbackFailedSpawn(config.teamName(), parentSessionId, config.name(), agentId, taskId,
                    abortController, placeholderWritten, placeholderJoinedAt,
                    false, false, false, metaPath, metaExistedBefore);
                return new InProcessSpawnOutput(false, agentId, taskId, null,
                    "Cannot spawn teammate: owner session was closed during spawn.",
                    "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }

            String identityError = null;
            boolean closedBeforeStart = false;
            synchronized (startupLock) {
                // [Fix-Recovery-Close BLOCKER-1] startupLock 内严禁反向调用 NotificationQueue（如 isOwnerSessionClosed），
                // 仅检查原子 cancelledBySessionClose 标志：
                // - 预关闭会话已在入口 registerActiveTaskNotificationDispatch 返回 null 时拦截；
                // - 并发关闭经 NQ 锁外触发 onSessionClose -> synchronized(startupLock) 置位 cancelledBySessionClose；
                // - 由此彻底消除 startupLock <-> NotificationQueue.this AB-BA 锁环。
                if (cancelledBySessionClose.get()) {
                    closedBeforeStart = true;
                } else {
                    // ── [B1 身份] teammate 注册（owner = Lead 会话，对齐 CC roster/taskRegistry）──
                    //   必须在起线程之前完成：否则「已跑起来但没有名字」的 teammate 会既不可达、
                    //   又会在崩溃后无法退役。冲突/保留名 ⇒ 回滚占位成员并拒绝 spawn。
                    identityError = registerTeammateIdentity(parentSessionId, config, agentId);
                    if (identityError == null) {
                        identityRegistered = agentNameRegistry != null;
                        // 终态管线（CC evictAfter=now+30000）：task evict → registry remove → retire → release quota
                        if (agentNameRegistry != null) {
                            registry().setAgentNameRegistry(agentNameRegistry);
                        }
                        loop.setTerminalSink(registry()::onTerminal);

                        // Fix 0（NPE）: Spring 路径走无参构造，registry 字段为 null —— 改用 registry() 惰性创建。
                        registry().register(taskState, loop, toolUseId);
                        taskRegistered = true;
                        // ── [B3 配额] 槽句柄交给逐出管线（task evict → registry remove → retire → release quota）──
                        if (quotaSlot != null) {
                            registry().registerQuotaRelease(taskId, quotaSlot);
                            quotaHandedOff = true;
                            log.info("[spawnInProcessTeammate] [B3] 并发槽已登记释放句柄: taskId={} session={} "
                                + "occupied={}/{}", taskId, parentSessionId, resumeQuota.inUse(parentSessionId),
                                resumeQuota.max());
                        }
                        // ── [B3 重拉] 历史重放列表交给运行循环（仅第一轮消费一次；空 = 首次 spawn）──
                        loop.setResumeMessages(config.resumeMessages());
                        // ── [B1 + fix-resume meta] sidecar：全量 10 字段落盘 + 复活清 finished 写 revivedAt；失败对调用方可见 ──
                        boolean metaPersisted = writeTeammateMeta(parentSessionId, config, agentId,
                            effectivePermissionMode, effectiveModePickedByPerson,
                            metaExistedBefore || isResume || config.resumeMessages() != null);
                        if (!metaPersisted) {
                            log.warn("[spawnInProcessTeammate] meta sidecar 持久化未成功（不阻断 spawn，失败已标记可见）: "
                                + "agentId={} detail={}", agentId, lastMetaPersistFailure);
                        }
                        log.info("[spawnInProcessTeammate] Registered {} in task store (taskId={})", agentId, taskId);

                        // 启动运行循环（fire-and-forget，对齐 CC InProcessBackend.spawn startInProcessTeammate）。
                        Thread runner = new Thread(() -> {
                            if (cancelledBySessionClose.get() || loop.isAborted()
                                    || isOwnerSessionClosed(parentSessionId)) {
                                return;
                            }
                            loop.runTeammateLoop(prompt);
                        }, "teammate-" + agentId);
                        runner.setDaemon(true);
                        startedLoopRef.set(loop);
                        startedTaskIdRef.set(taskId);
                        runner.start();
                        spawnStarted = true;
                    }
                }
            }

            if (closedBeforeStart) {
                log.warn("[spawnInProcessTeammate] owner 会话在起线程前关闭，回滚本次分配 {} (taskId={})",
                    agentId, taskId);
                rollbackFailedSpawn(config.teamName(), parentSessionId, config.name(), agentId, taskId,
                    abortController, placeholderWritten, placeholderJoinedAt,
                    false, false, false, metaPath, metaExistedBefore);
                return new InProcessSpawnOutput(false, agentId, taskId, null,
                    "Cannot spawn teammate: owner session was closed before start.",
                    "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }
            if (identityError != null) {
                log.warn("[spawnInProcessTeammate] 身份注册失败，拒绝 spawn {} (taskId={}): {}",
                    agentId, taskId, identityError);
                rollbackFailedSpawn(config.teamName(), parentSessionId, config.name(), agentId, taskId,
                    abortController, placeholderWritten, placeholderJoinedAt,
                    false, false, false, metaPath, metaExistedBefore);
                return new InProcessSpawnOutput(false, agentId, taskId, null, identityError,
                    "name_conflict", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }
            if (cancelledBySessionClose.get() || isOwnerSessionClosed(parentSessionId)) {
                try {
                    loop.terminateForSessionCleanup();
                    registry().evictTerminalTask(taskId);
                } catch (Exception ignore) {
                    // already terminated/evicted by onSessionClose
                }
                return new InProcessSpawnOutput(false, agentId, taskId, null,
                    "Cannot spawn teammate: owner session was closed during start.",
                    "session_closed", com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL);
            }
            log.info("[spawnInProcessTeammate] Started agent execution for {}", agentId);

            // ── [B2 转正] 线程已启动，将占位成员转正（移除 pending）并发布成员加入 / 同步 teamContext ──
            if (teamHelpers != null && placeholderWritten) {
                try {
                    boolean committed = teamHelpers.commitTeamMember(config.teamName(), agentId);
                    if (committed) {
                        log.info("[spawnInProcessTeammate] 已写 config.json members: agentId={} team={}",
                            agentId, config.teamName());
                        if (teamStatusPublisher != null) {
                            teamStatusPublisher.publish(config.teamName(), "member_joined");
                        }
                        teamHelpers.syncTeamContextTeammates(config.teamName());
                    } else {
                        log.warn("[spawnInProcessTeammate] 未能转正 config.json members 占位成员: "
                            + "agentId={} team={}", agentId, config.teamName());
                    }
                } catch (Exception e) {
                    log.warn("[spawnInProcessTeammate] commitTeamMember 异常 agent={}: {}",
                        agentId, e.getMessage());
                }
            }

            return new InProcessSpawnOutput(true, agentId, taskId, abortController, null, null, null);
        } catch (Exception e) {
            String errorMessage = e.getMessage() != null ? e.getMessage() : "Unknown error during spawn";
            log.warn("[spawnInProcessTeammate] Failed to spawn {}: {}", agentId, errorMessage);
            // B2 失败回滚：未进入运行态时回滚全部已分配资源（占位成员/任务/名字/meta/配额），不能只还配额
            if (!spawnStarted) {
                rollbackFailedSpawn(config.teamName(), parentSessionId, config.name(), agentId, taskId,
                    abortController, placeholderWritten, placeholderJoinedAt,
                    identityRegistered, taskRegistered, quotaHandedOff, metaPath, metaExistedBefore);
            }
            boolean isLock = e instanceof com.nexusai.application.agent.tasks.TaskLock.LockAcquisitionException;
            boolean isRejected = e instanceof java.util.concurrent.RejectedExecutionException;
            String failureCode = isLock ? "config_lock_contention" : (isRejected ? "transient" : "resume_failed");
            com.nexusai.application.agent.subagent.StrandedRetryClass retryClass = (isLock || isRejected)
                ? com.nexusai.application.agent.subagent.StrandedRetryClass.TRANSIENT
                : com.nexusai.application.agent.subagent.StrandedRetryClass.TERMINAL;
            return new InProcessSpawnOutput(false, agentId, taskId, null, errorMessage,
                failureCode, retryClass);
        } finally {
            // 槽在「注册进逐出管线」之前就失败（身份冲突 / 写 meta 抛错 / 其他早退）⇒ 本方法自己归还；
            // 已交给 registry 的槽由逐出管线释放（Release 幂等，但 ⛔ 不重复持有）。
            if (!quotaHandedOff && quotaSlot != null) {
                quotaSlot.release();
                log.info("[spawnInProcessTeammate] [B3] spawn 失败/早退，已归还并发槽 session={} "
                    + "occupied={}/{}", parentSessionId, resumeQuota.inUse(parentSessionId),
                    resumeQuota.max());
            }
            // 在磁盘占位/转正/注册表落位（或失败回滚）全部完成后，释放该 owner 会话内的在途名字预留
            releaseInflightName(parentSessionId, reservedNormKey);
        }
        } finally {
            closeSessionLeaseQuietly(sessionCloseLease);
        }
    }

    private boolean isOwnerSessionClosed(String ownerSessionId) {
        return notificationQueue != null && notificationQueue.isSessionClosedForTaskNotifications(ownerSessionId);
    }

    /** [Fix-Compact] 测试/接线用 setter（autoCompactor · teammate 自动压缩管线）。 */
    public void setAutoCompactor(com.nexusai.application.agent.compact.AutoCompactor autoCompactor) {
        this.autoCompactor = autoCompactor;
    }

    /** [Fix-Compact] 测试/接线用 setter（compactThresholdSystem · 模型动态阈值体系）。 */
    public void setCompactThresholdSystem(
            com.nexusai.application.agent.compact.CompactThresholdSystem compactThresholdSystem) {
        this.compactThresholdSystem = compactThresholdSystem;
    }

    /** [Fix-Compact] 测试/接线用 setter（hookRegistry · PreCompact/PostCompact 钩子注册表）。 */
    public void setHookRegistry(com.nexusai.application.agent.permission.hook.HookRegistry hookRegistry) {
        this.hookRegistry = hookRegistry;
    }

    /** [Fix-Compact] 为每个 teammate loop 注入独立 ContentReplacementState 及共享无状态压缩依赖。 */
    private void wireAutoCompactDependencies(AutonomousAgentLoop loop) {
        loop.setContentReplacementState(com.nexusai.application.agent.tool.ContentReplacementState.create());
        com.nexusai.application.agent.compact.CompactThresholdSystem effectiveThresholdSystem =
            compactThresholdSystem != null
                ? compactThresholdSystem
                : (autoCompactor != null ? autoCompactor.getThresholdSystem() : null);
        if (effectiveThresholdSystem != null) {
            loop.setCompactThresholdSystem(effectiveThresholdSystem);
        }
        if (autoCompactor != null) {
            loop.setAutoCompactor(autoCompactor);
        }
        if (hookRegistry != null) {
            loop.setHookRegistry(hookRegistry);
        }
    }

    private static void closeSessionLeaseQuietly(AutoCloseable lease) {
        if (lease != null) {
            try {
                lease.close();
            } catch (Exception ignore) {
                // best-effort lease release
            }
        }
    }

    /**
     * <b>取 Leader 真实会话键 · 取不到即 fail-loud</b>（2026-09-22 用户裁定：teammate 这条路上
     * 取不到会话就报错，⛔ 不回落到任何「看起来像会话」的伪造值）。
     *
     * <p><b>四条拒绝判据（顺序即优先级；任一命中即抛 {@link MissingLeaderSessionException}）</b>：
     * <ol>
     *   <li><b>null/空白</b> —— 改前由 {@code TaskService.getTaskListId(null, null)} 顶替（最终回退
     *       进程级共享 UUID）。触发源：team config.json 无 {@code leadSessionId} / 反查失败 /
     *       SubagentTool 侧 {@code ctx.sessionId()} 为 null。</li>
     *   <li><b>{@link SessionKeys#NO_SESSION} 哨兵</b> —— 「确无会话」哨兵是**合法降级路径**的标记，
     *       不是会话键；把它当 Leader 会话喂下去 = 幻影会话桶（同一类伪造，只是形态显式）。</li>
     *   <li><b>{@code TaskService} 的进程级兜底 UUID</b> —— 即改前回落的那个值本身。它可能已经被
     *       <b>上游落盘</b>（如旧版 TeamCreateTool 在无会话时把 cleanupKey 当 leadSessionId 写进
     *       config.json）⇒ 仅在入口判 null 拦不住，必须按值识别（{@link TaskService#isFallbackProcessSessionId}）。</li>
     *   <li><b>等于本 team 的 team 名</b> —— {@code TaskService.getTaskListId} 优先级 3 会返回
     *       {@code nexusai.team.name}（**team 名**），改前同样可能被当成 sessionId 喂下去。</li>
     * </ol>
     *
     * <p>⛔ 本方法<b>不</b>校验「该会话在 DB 里真实存在」：那属 SessionStorage/CwdResolution 的
     * 职责（会按「未知会话」fail-loud 抛），且部分合法链路（合成会话/测试夹具）本就不落 DB。
     * 本条只保证「喂给 teammate 的不是伪造值」。
     *
     * @param context 调用方传入的 spawn 上下文（Leader 会话的来源）
     * @param config  spawn 配置（仅用于把 team 名纳入判据 + 错误信息上下文）
     * @return 真实会话键（非 null/非空白、非哨兵、非进程兜底 UUID、非 team 名）
     * @throws MissingLeaderSessionException 取不到真实会话键（含环节/期望/实际/如何修 四要素）
     */
    private static String requireLeaderSessionId(SpawnContext context, InProcessSpawnConfig config) {
        String candidate = context != null ? context.parentSessionId() : null;
        String link = "SpawnInProcess.spawnInProcessTeammate（teammate 启动的 Leader 会话解析）";
        String expected = "一个真实 Lead 会话键（显式载体：ToolUseContext.sessionId() / "
            + "team config.json leadSessionId）";
        String fix = "由调用方显式传入真实会话键：Agent 工具路径 = ToolUseContext.sessionId()"
            + "（须非空，⛔ 不得经 TaskService.getTaskListId 兜底）；REST 路径 = 建 team 时"
            + "TeamCreateTool 落盘的 config.json leadSessionId（由会话内 ctx.sessionId() 写入）。";

        if (candidate == null || candidate.isBlank()) {
            throw new MissingLeaderSessionException(link, expected,
                "null/空白（SpawnContext=" + context + "，teamName=" + config.teamName()
                    + "）—— 改前此处会回落 TaskService.getTaskListId(null, null) 的进程级共享 UUID",
                fix);
        }
        if (SessionKeys.isNoSession(candidate)) {
            throw new MissingLeaderSessionException(link, expected,
                "SessionKeys.NO_SESSION 哨兵（\"no-session\"）—— 哨兵是「确无会话」标记，不是会话键",
                fix);
        }
        if (TaskService.isFallbackProcessSessionId(candidate)) {
            throw new MissingLeaderSessionException(link, expected,
                "TaskService 进程级兜底 UUID " + candidate + "（= 改前本路径的回落值；"
                    + "多会话 JVM 下为全进程共享，可能已被上游落盘进 config.json）",
                fix);
        }
        if (config.teamName() != null && !config.teamName().isBlank()
                && config.teamName().equals(candidate)) {
            throw new MissingLeaderSessionException(link, expected,
                "team 名 \"" + candidate + "\"（TaskService.getTaskListId 优先级 3 的 nexusai.team.name "
                    + "返回值，不是会话键）",
                fix);
        }
        return candidate;
    }

    /**
     * 解析 teammate cwd · 对齐 CC spawnMultiAgent.ts:337 {@code workingDir = cwd || getCwd()}。
     *
     * <p>config.cwd() 非 null 优先（spawn 输入显式指定）；缺省取会话 cwd（对齐
     * TeamCreateTool.leadCwd 同款，{@code CwdResolution.getCwd(sessionId)}）；
     * 无 sessionId 回落 user.dir。
     *
     * <p>[批 3c] 会话来源显式化：sessionId 由调用方 {@code spawnInProcessTeammate} 从
     * {@link SpawnContext#parentSessionId()} 显式传入（= Leader 会话）；⛔ 不再读 MDC
     * （teammate 线程为 {@code new Thread}，ThreadLocal/MDC 不跨线程）。
     *
     * @param sessionId 当前会话 id（可 null/空白 → 回落 user.dir）
     */
    private static String resolveSpawnCwd(InProcessSpawnConfig config, String sessionId) {
        if (config.cwd() != null && !config.cwd().isBlank()) {
            return config.cwd();
        }
        String cwd = com.nexusai.application.agent.agent.CwdResolution.getCwd(sessionId);
        return cwd != null && !cwd.isBlank() ? cwd : System.getProperty("user.dir", ".");
    }

    // ════════════════════════════════════════════════════════════════════
    // [B1] 身份注册 + meta sidecar
    // ════════════════════════════════════════════════════════════════════

    /**
     * 把 teammate 注册进 {@link AgentNameRegistry}（owner = Lead 会话）。
     *
     * <p><b>为什么 owner 是 Lead 会话</b>：teammate 的 TUC 继承 Lead 的 sessionId（见
     * {@link #buildLeaderParentTuc}），SendMessage 的 owner 匹配也用 Lead 会话 ⇒ 注册表的
     * owner 维度必须与之一致，否则解析恒不命中。这与子代理的 register 规则同一张表
     * （{@code SubagentTool} 用 {@code parentSessionId}）——名字空间合并是 CC 的语义。
     *
     * <p><b>冲突规则</b>（对齐 CC：「名字已路由到活代理」⇒ 调用方已用
     * {@link #allocateTeammateName} 换成自动名，本方法只会遇到「保留名 / id 形」与
     * 并发写的极端赛跑）：
     * <ul>
     *   <li>保留名 {@code main}/{@code team-lead}/{@code user}/{@code system}、agent id 形、
     *       session id 形 ⇒ register 拒绝 ⇒ spawn 失败（CC 同样拒绝）。</li>
     *   <li>同名已被别的 agent 抢注（并发赛跑）⇒ 不覆盖，spawn 失败（先注册者保号）。</li>
     * </ul>
     *
     * @return null = 已注册；非 null = 失败原因（调用方按 spawn 失败返回）
     */
    private String registerTeammateIdentity(String ownerSessionId, InProcessSpawnConfig config,
                                            String agentId) {
        if (agentNameRegistry == null) {
            log.warn("[spawnInProcessTeammate] agentNameRegistry 未注入 ⇒ teammate {} 未注册（不可按名到达）",
                agentId);
            return null;
        }
        AgentNameRegistry.RegistrationOutcome outcome =
            agentNameRegistry.registerIfAbsent(ownerSessionId, config.name(), agentId);
        if (!outcome.registered()) {
            if (outcome.reservedReason() != null
                    && outcome.reservedReason().startsWith("name already registered")) {
                return "Teammate name \"" + config.name() + "\" is already in use, choose another name.";
            }
            return "Teammate name \"" + config.name() + "\" cannot be registered: "
                + outcome.reservedReason();
        }
        log.info("[spawnInProcessTeammate] [B1] teammate 已注册: owner(lead)={} name='{}' agentId={}",
            ownerSessionId, config.name(), agentId);
        return null;
    }

    /**
     * 写 teammate 的 meta sidecar（全量 10 字段）；复活时同步清 {@code finished} 并写 {@code revivedAt}。
     *
     * <p>失败策略：返回 {@code false}、记录结构化 WARN、写入 {@link #lastMetaPersistFailure}
     * 并回调 {@link #persistenceWarningListener}（绝不静默伪成功）。
     */
    boolean writeTeammateMeta(String ownerSessionId, InProcessSpawnConfig config, String agentId,
                              String effectivePermissionMode, boolean effectiveModePickedByPerson) {
        Path sessionDir = resolveSessionDirSafe(ownerSessionId);
        boolean existed = sessionDir != null
            && java.nio.file.Files.isDirectory(sessionDir.resolve(ownerSessionId))
            && java.nio.file.Files.exists(AgentTranscript.getMetadataPath(sessionDir, ownerSessionId, agentId));
        return writeTeammateMeta(ownerSessionId, config, agentId, effectivePermissionMode,
            effectiveModePickedByPerson, existed || (config != null && config.resumeMessages() != null));
    }

    private boolean writeTeammateMeta(String ownerSessionId, InProcessSpawnConfig config, String agentId,
                                      String effectivePermissionMode, boolean effectiveModePickedByPerson,
                                      boolean reviving) {
        Path sessionDir = resolveSessionDirSafe(ownerSessionId);
        if (sessionDir == null) {
            return recordMetaPersistFailure(agentId,
                "session directory could not be resolved for session=" + ownerSessionId);
        }
        // 真实会话目录（{slug}/{sessionId}）不存在 ⇒ 不是本机已知会话，别在用户目录外乱建文件
        // （对齐 AgentNameRegistry.persistNotice 的同款安全阀；单测直构/未知会话走这条）。
        if (!java.nio.file.Files.isDirectory(sessionDir.resolve(ownerSessionId))) {
            return recordMetaPersistFailure(agentId,
                "session directory does not exist for session=" + ownerSessionId);
        }
        try {
            boolean written = AgentTranscript.writeMetaExtras(sessionDir, ownerSessionId, agentId,
                new AgentTranscript.MetaExtras(
                    config.agentType(),
                    "in_process_teammate",
                    config.name(),
                    config.teamName(),
                    config.model(),
                    config.color(),
                    config.planModeRequired(),
                    normalizeAbsoluteEffort(config.effort()),
                    effectivePermissionMode,
                    effectiveModePickedByPerson));
            if (!written) {
                return recordMetaPersistFailure(agentId,
                    "writeMetaExtras returned false (corrupt existing sidecar or IO error)");
            }
            if (reviving) {
                boolean revived = AgentTranscript.markRevived(sessionDir, ownerSessionId, agentId);
                if (!revived) {
                    return recordMetaPersistFailure(agentId, "markRevived returned false");
                }
            }
            lastMetaPersistFailure = null;
            log.info("[spawnInProcessTeammate] [B1] 已写 meta sidecar: agentId={} taskKind=in_process_teammate "
                + "name={} team={} model={} color={} plan={} effort={} permMode={} modePicked={} reviving={}",
                agentId, config.name(), config.teamName(), config.model(), config.color(),
                config.planModeRequired(), normalizeAbsoluteEffort(config.effort()),
                effectivePermissionMode, effectiveModePickedByPerson, reviving);
            return true;
        } catch (Exception e) {
            return recordMetaPersistFailure(agentId, e.toString());
        }
    }

    private boolean recordMetaPersistFailure(String agentId, String reason) {
        String detail = "agent=" + agentId + ": " + reason;
        lastMetaPersistFailure = detail;
        log.warn("[spawnInProcessTeammate] [B1] 写 meta sidecar 失败 {}", detail);
        BiConsumer<String, String> listener = persistenceWarningListener;
        if (listener != null) {
            try {
                listener.accept(agentId, reason);
            } catch (Exception ignored) {
                // listener 异常不得中断主流程
            }
        }
        return false;
    }

    /**
     * B2 spawn 失败回滚（best-effort，任一步失败只记 warn 不抛出）：
     * 依次移除 config.json 占位成员（带 B3 onlyIfJoinedBefore 守卫）、释放 task/registry、
     * 释放名字注册、删除本次新建的 meta sidecar、归还并发配额槽。
     */
    private void rollbackFailedSpawn(String teamName, String parentSessionId, String agentName,
                                     String agentId, String taskId,
                                     AbortControllerFactory.AbortControllerRef abortController,
                                     boolean placeholderWritten, long placeholderJoinedAt,
                                     boolean identityRegistered, boolean taskRegistered,
                                     boolean quotaHandedOff, Path metaPath, boolean metaExistedBefore) {
        if (placeholderWritten && teamHelpers != null && teamHelpers.teamExists(teamName)) {
            try {
                long rollbackCutoff = placeholderJoinedAt > 0
                    ? Math.max(System.currentTimeMillis(), placeholderJoinedAt + 1)
                    : System.currentTimeMillis();
                boolean removed = teamHelpers.removeMemberByAgentId(teamName, agentId, rollbackCutoff);
                log.info("[spawnInProcessTeammate] [B2] 回滚占位成员 agent={} team={} removed={}",
                    agentId, teamName, removed);
                teamHelpers.syncTeamContextTeammates(teamName);
            } catch (Exception cleanupError) {
                log.warn("[spawnInProcessTeammate] [B2] 回滚占位成员失败 agent={}: {}",
                    agentId, cleanupError.toString());
            }
        }
        if (abortController != null) {
            try {
                abortController.abort();
            } catch (Exception cleanupError) {
                log.warn("[spawnInProcessTeammate] [B2] 回滚 abort 失败 agent={}: {}",
                    agentId, cleanupError.toString());
            }
        }
        if (taskRegistered) {
            if (taskFrameworkService != null) {
                try {
                    taskFrameworkService.removeTask(taskId);
                } catch (Exception cleanupError) {
                    log.warn("[spawnInProcessTeammate] [B2] 回滚移除 task 失败 task={}: {}",
                        taskId, cleanupError.toString());
                }
            }
            try {
                registry().evictTerminalTask(taskId);
            } catch (Exception cleanupError) {
                log.warn("[spawnInProcessTeammate] [B2] 回滚清理 registry 失败 task={}: {}",
                    taskId, cleanupError.toString());
            }
        }
        if (identityRegistered && agentNameRegistry != null) {
            try {
                agentNameRegistry.unregister(parentSessionId, agentName, agentId);
            } catch (Exception cleanupError) {
                log.warn("[spawnInProcessTeammate] [B2] 回滚释放名字失败 agent={}: {}",
                    agentId, cleanupError.toString());
            }
        }
        if (!metaExistedBefore && metaPath != null) {
            try {
                if (java.nio.file.Files.deleteIfExists(metaPath)) {
                    log.info("[spawnInProcessTeammate] [B2] 回滚删除 meta sidecar: {}", metaPath);
                }
            } catch (Exception cleanupError) {
                log.warn("[spawnInProcessTeammate] [B2] 回滚删除 meta sidecar 失败 path={}: {}",
                    metaPath, cleanupError.toString());
            }
        }
        if (quotaHandedOff) {
            try {
                registry().releaseQuotaForTask(taskId);
            } catch (Exception cleanupError) {
                log.warn("[spawnInProcessTeammate] 启动失败后归还并发槽失败 task={}: {}",
                    taskId, cleanupError.toString());
            }
        }
    }

    /** 解析 teammate meta sidecar 路径（会话目录不存在或解析失败 → null）。 */
    private Path resolveTeammateMetaPath(String ownerSessionId, String agentId) {
        Path sessionDir = resolveSessionDirSafe(ownerSessionId);
        if (sessionDir == null || !java.nio.file.Files.isDirectory(sessionDir.resolve(ownerSessionId))) {
            return null;
        }
        try {
            return AgentTranscript.getMetadataPath(sessionDir, ownerSessionId, agentId);
        } catch (Exception e) {
            log.debug("[spawnInProcessTeammate] 解析 meta sidecar 路径失败 agent={}: {}",
                agentId, e.toString());
            return null;
        }
    }

    /** 会话目录解析 · 入口严格拦截 null/空白/NO_SESSION（严禁流入 user.dir 兜底）；解析器抛错 → null。 */
    private Path resolveSessionDirSafe(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || SessionKeys.isNoSession(sessionId)) {
            return null;
        }
        try {
            Function<String, Path> resolver = sessionDirResolver;
            return resolver != null ? resolver.apply(sessionId) : null;
        } catch (Exception e) {
            log.debug("[spawnInProcessTeammate] 解析会话目录失败 session={}: {}", sessionId, e.toString());
            return null;
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // [T1] teammate 的「最小父 TUC」构造（sessionId + effectiveCwd + 会话列读桥）
    // ════════════════════════════════════════════════════════════════════

    /**
     * 构造 teammate 的 Leader 归属父 TUC（<b>生产唯一入口</b>）= 本实例的 {@code sessionMapper}
     * 经 {@link SessionPermissionOverlay#leaderAppStateReader} 变成会话列活读桥 → 交给
     * {@link #buildLeaderParentTuc(String, String, Function)} 装 TUC + 钉 effectiveCwd。
     *
     * <p>把「读桥构造」收进本方法（而不是散在 {@code spawnInProcessTeammate} 里）的理由：
     * 单测可用 {@code setSessionMapper} 注入假 mapper 后<b>逐字调用生产同一条链</b>
     * （无需启动 spawn 线程 / LLM）⇒ 若有人把读桥摘掉/换成恒等（= 用户抱怨的缺陷形态），
     * 用例立刻变红（已实测），而不是靠「读代码觉得对」。
     *
     * @param leaderSessionId Leader 会话键（真实键，由 {@link #requireLeaderSessionId} 把关）
     * @param leaderCwd       Leader 工作目录（已解析）
     */
    ToolUseContext buildLeaderParentTuc(String leaderSessionId, String leaderCwd) {
        return buildLeaderParentTuc(leaderSessionId, leaderCwd,
            SessionPermissionOverlay.leaderAppStateReader(
                sessionMapper, leaderSessionId, PermissionMode.DEFAULT));
    }

    /**
     * 构造 teammate 的 Leader 归属父 TUC = {@link #minimalLeaderParentTuc} + 显式钉 effectiveCwd。
     *
     * <p>抽取为 package-private static 的理由（本仓既有惯例，见 {@code SubagentExecutor.withEffectiveCwd}）：
     * 单测可<b>与生产逐字同源</b>地构造该 TUC（无需启动 spawn 线程 / LLM），从而确定性断言
     * 「会话列规则能被 teammate 的 per-turn permCtx 读到」；若日后有人把 getAppState 读桥摘掉
     * （或把 withEffectiveCwd 改回置 null），用例立刻变红。
     *
     * @param leaderSessionId      Leader 会话键（真实键，由 {@link #requireLeaderSessionId} 把关）
     * @param leaderCwd            Leader 工作目录（已解析）
     * @param leaderAppStateReader Leader 会话列活读桥（{@code getAppState}）
     */
    static ToolUseContext buildLeaderParentTuc(String leaderSessionId, String leaderCwd,
            Function<Map<String, Object>, Map<String, Object>> leaderAppStateReader) {
        // [T1-A1 承重] withEffectiveCwd 必须**保留** source.getAppState()（本批已改），
        //   否则这里挂好的读桥会在派生时被置 null ⇒ 恒等函数 ⇒ 合并恒早退。
        return SubagentExecutor.withEffectiveCwd(
            minimalLeaderParentTuc(leaderSessionId, leaderAppStateReader),
            Paths.get(leaderCwd));
    }

    /**
     * 「最小父 TUC」：仅承载 <b>Leader 归属</b>（sessionId + getAppState 读桥），
     * ⛔ 不承载 agent 身份 / 工具面（那些由 {@code createSubagentContext.create} 的 overrides 决定）。
     *
     * <p>为什么用 20 参便利工厂（{@code ToolUseContext.of(..., getAppState, ...)}，即
     * 「R32-b15 Stage 3.2 C2 4 桥接字段」重载）：父 TUC 需要一个**非恒等**的 {@code getAppState}
     * ——这是会话级授权（SESSION 档）进入 teammate per-turn permCtx 的唯一通道
     * （{@code AgentLoopContext.mergeAppStatePermissionRules} :1604）；该重载正是为此保留的
     * C2 桥接工厂（其余 43 个字段由紧凑构造器兜底）。
     *
     * <p>⛔ agentId 传 null：本 TUC 不是某个 agent 的身份（子代理 agentId 由 create() 的 overrides
     * 覆盖；父 agentId 不被 {@code ToolUseContext.with()} 读取）。
     */
    private static ToolUseContext minimalLeaderParentTuc(String leaderSessionId,
            Function<Map<String, Object>, Map<String, Object>> leaderAppStateReader) {
        return ToolUseContext.of(
            null,                          // agentId（本 TUC 只承载归属，不是身份）
            leaderSessionId,               // sessionId = Leader 会话
            PermissionMode.DEFAULT,        // mode（TUC.mode 非权限档；权限档走 permCtx）
            List.of(),                     // availableTools（不进工具执行面）
            "",                            // taskListId
            AbortController.NOOP,          // abortController（执行用 abort 由 teammate loop 持有）
            List.of(),                     // messages
            null,                          // permissionContext
            PermissionMode.DEFAULT,        // permissionMode
            Map.of(),                      // mcpClients
            false,                         // isNonInteractiveSession
            "",                            // renderedSystemPrompt
            null,                          // effectiveCwd（由 withEffectiveCwd 显式钉为 leaderCwd）
            null,                          // inProgressToolUseIDs
            null,                          // toolDecisions
            null,                          // onCompactProgress
            leaderAppStateReader,          // ★ getAppState = Leader 会话列活读桥
            null,                          // setAppState（写通道本批不改，见 SubagentExecutor.withEffectiveCwd 注释）
            null,                          // setStreamMode
            null);                         // setSDKStatus
    }
}
