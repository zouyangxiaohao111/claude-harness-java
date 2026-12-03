package com.nexusai.application.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.mybatisflex.core.query.QueryWrapper;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.AgentEvent;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.UserInputDispatcher;
import com.nexusai.application.agent.compact.BoundaryReader;
import com.nexusai.application.agent.compact.ContextUsageCalculator;
import com.nexusai.application.agent.compact.SqliteBusyRetry;
import com.nexusai.application.agent.cost.LlmSideCallClient;
import com.nexusai.application.agent.skill.SkillRegistry;
import com.nexusai.application.agent.tasks.NotificationQueue;
import com.nexusai.application.agent.tasks.QueueEventPublisher;
import com.nexusai.application.agent.RunRequest;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.TaskBudget;
import com.nexusai.application.agent.attachment.ImageAttachmentStore;
import com.nexusai.application.agent.attachment.MediaAttachmentStore;
import com.nexusai.application.agent.attachment.MediaLimitConstants;
import com.nexusai.application.agent.attachment.MediaLimitGuard;
import com.nexusai.application.agent.attachment.PdfAttachmentStore;
import com.nexusai.application.agent.tool.impl.AskUserQuestionTool;
import com.nexusai.application.agent.tool.impl.BriefTool;
import com.nexusai.application.agent.tool.impl.PdfSupport;
import com.nexusai.application.agent.agent.CwdResolution;
import com.nexusai.application.agent.memory.AutoMemPaths;
import com.nexusai.application.agent.messaging.PeerEndpointActivator;
import com.nexusai.application.agent.messaging.PeerEndpointActivator.Result;
import com.nexusai.application.agent.query.QueryConfig;
import com.nexusai.application.agent.query.TokenBudgetChecker;
import com.nexusai.application.agent.tool.AgentUsage;
import com.nexusai.application.agent.tool.SessionStorage;
import com.nexusai.application.agent.tool.ToolRegistry;
import com.nexusai.application.agent.worktree.WorktreeCwdTracker;
import com.nexusai.application.session.SessionArtifactService;
import com.nexusai.common.SessionKeys;
import com.nexusai.domain.provider.ProviderService;
import com.nexusai.domain.schedule.ScheduleService;
import com.nexusai.domain.session.AttachmentService;
import com.nexusai.domain.session.MessageService;
import com.nexusai.eventbus.ws.*;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.infra.llm.LlmProvider;
import com.nexusai.infra.llm.LlmProviderFactory;
import com.nexusai.infra.llm.ModelConfigResolver;
import com.nexusai.infra.llm.ModelNameResolver;
import com.nexusai.infra.llm.ProviderConfig;
import com.nexusai.infra.llm.ProviderConfigAssembler;
import com.nexusai.infra.llm.UsageCategory;
import com.nexusai.model.command.Command;
import com.nexusai.model.session.dto.AttachmentRequest;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.MessageCreatedResponse;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.SendMessageRequest;
import com.nexusai.model.session.dto.ToolCallDto;
import com.nexusai.repository.provider.entity.ModelRecord;
import com.nexusai.repository.provider.entity.ProviderRecord;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import com.nexusai.repository.session.entity.AttachmentRecord;
import com.nexusai.repository.session.entity.MessageRecord;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.entity.ToolCallRecord;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.repository.session.mapper.ToolCallMapper;
import com.nexusai.repository.settings.entity.SettingsRecord;
import com.nexusai.repository.settings.mapper.SettingsMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Chat 业务核心 · 调度 LLM 流、持久化消息、推送 STOMP 事件。
 *
 * <p><b>日志约定（人 + AI 可读）</b>：
 * <ul>
 *   <li>会话相关日志显式携带会话字段（如 {@code session=<id>}）——批 3c 起不再靠 logback MDC 自动前缀
 *       （会话标识全链显式传参）</li>
 *   <li>每条 STOMP 推送前必打 INFO：{@code STOMP → type=... summary}</li>
 *   <li>user message / assistant message / tool result 都有单独 INFO 行</li>
 *   <li>出错用 ERROR/WARN，便于 AI 按 level 过滤</li>
 * </ul>
 */
// ⛔ 不要在此类上实现任何接口：ChatService 是 @Async bean，Spring 的 AOP 代理选择规则是
//   「有用户提供的接口 ⇒ JDK 动态代理」，一旦实现接口，bean 类型就退化成接口类型，
//   所有按具体类型注入 ChatService 的地方（SessionService/ChatController/CronIdleExecutor/
//   SessionCreateTool/KbChatGatewayController/QaAliasController/MainSessionBackgroundService/
//   KbQaTurnService）会在启动期报「expected ChatService but was jdk.proxy」。2026-11-20 实测启动失败。
//   需要对外暴露的能力（如 PeerEndpointActivator）改由独立适配器 {@link ChatPeerEndpointActivator} 提供。
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** [align-cc] 标题 JSON 解析（json_schema 输出）· 项目惯例各服务静态 ObjectMapper。 */
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static final int HISTORY_LIMIT = 20;
    private static final String DEFAULT_MODEL = "mock-fast";
    private static final int SETTINGS_SINGLETON_ID = 1;

    // [附件双模式 · path 附件校验] 用户裁定 2026-09-18「所有文件都允许走 path 通道」——
    //   原 PATH_ATTACHMENT_ALLOWED_EXTENSIONS 15 项扩展名白名单（pdf/doc/docx/xls/xlsx/mp4/mov/mp3/wav/webm/
    //   jpg/jpeg/png/gif/webp）已整条移除：zip/txt/csv/md/ogg/m4a/bmp 等一律被它 warn 跳过进不了模型。
    //   path 通道的安全性由「存在性 + ≤200MB + 防穿越」三道门承担，扩展名不是安全边界（见 resolveAttachmentPath）。
    // [附件双模式] path 附件单文件大小上限 200MB（Files.size 校验；对齐前端 >5MB 阈值 + 留大余量防读盘拖垮）
    private static final long PATH_ATTACHMENT_MAX_BYTES = 200L * 1024 * 1024;
    // [附件双模式] path 附件扩展名 → mediaType（register 推断用；对齐 AttachmentController.EXTENSION_TO_MIME 子集）
    private static final Map<String, String> PATH_EXT_TO_MEDIA_TYPE = createPathExtToMediaType();

    private static Map<String, String> createPathExtToMediaType() {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("pdf", "application/pdf");
        m.put("doc", "application/msword");
        m.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        m.put("xls", "application/vnd.ms-excel");
        m.put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        m.put("mp4", "video/mp4");
        m.put("mov", "video/quicktime");
        m.put("webm", "video/webm");
        m.put("mp3", "audio/mpeg");
        m.put("wav", "audio/wav");
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("png", "image/png");
        m.put("gif", "image/gif");
        m.put("webp", "image/webp");
        return m;
    }

    // Phase 6·s02.6: REPLAY_CHUNK_SIZE / REPLAY_CHUNK_DELAY_MS 弃用 (真流式由 LlmAgentLoop 推 STOMP)

    @Autowired private SessionMapper sessionMapper;
    @Autowired private MessageMapper messageMapper;
    @Autowired private ModelMapper modelMapper;
    @Autowired private ProviderMapper providerMapper;
    @Autowired private SettingsMapper settingsMapper;
    @Autowired private LlmProviderFactory llmProviderFactory;
    // [usage-gateway] 旁路 LLM 单发客户端 · 标题生成(auto_title)等旁路调用统一走它完成「调用+记账」。
    //   required=false 容错直接 new ChatService() 的单测（null 时由调用处 NPE 显式暴露，不静默）。
    @Autowired(required = false) private LlmSideCallClient sideCallClient;
    @Autowired private ModelConfigResolver modelConfigResolver;
    @Autowired private ProviderService providerService;
    @Autowired private ToolRegistry toolRegistry;
    // [A1 · attachment-multimodal] 图片附件缓存存储（contentId → base64/mediaType 读回）·
    //   对齐 CC imageStore.ts；图片直发 / 多模态工具路由都从这里读缓存。
    @Autowired private ImageAttachmentStore imageAttachmentStore;
    // [U1 · attachment-multimodal] PDF 附件路径存储（contentId → 磁盘路径）· >5MB 大 PDF
    //   multipart 上传落盘（POST /api/v1/attachments/upload）后经本存储按路径通道解析（CC 路径通道）。
    @Autowired private PdfAttachmentStore pdfAttachmentStore;
    // [queue-first B1] turn 运行中再发消息 → 排队（对齐 CC handlePromptSubmit.ts:313，替代 cancel-first）。
    //   busy 时 enqueue prompt（workload="busy-queued"）+ emitChanged，不 cancel 旧 turn。
    @Autowired private NotificationQueue notificationQueue;
    @Autowired private QueueEventPublisher queueEventPublisher;
    // [mid-turn-align] 用户消息落库 · mid-turn 注入的排队 user 消息轮结束补落库
    //   （createQueuedUserMessage，指定 id = 队列 uuid，DB 顺序 = user → assistant... → queued-user）。
    @Autowired(required = false) private com.nexusai.domain.session.MessageService messageService;
    /** [Fix-Recovery] 会话首轮恢复/执行孤儿 teammate 聚合通报协调器（组合进 postHistoryPersistEnabler，不覆盖旧回调）。 */
    @Autowired(required = false) private com.nexusai.application.agent.subagent.OrphanTeammateRecoveryService orphanTeammateRecoveryService;

    public void setOrphanTeammateRecoveryService(
            com.nexusai.application.agent.subagent.OrphanTeammateRecoveryService orphanTeammateRecoveryService) {
        this.orphanTeammateRecoveryService = orphanTeammateRecoveryService;
    }
    // [attachments-v2 Step2] 媒体（image/video/audio/file）附件路径存储 · 多类型上传落盘
    //   （POST /api/v1/attachments/upload 放宽后非 PDF 走 media-cache）后按路径通道解析。
    @Autowired private MediaAttachmentStore mediaAttachmentStore;
    // [附件双模式 · 统一附件表 contentId] attachments 表（V64）业务 · path/upload 大文件附件统一注册 →
    //   contentId = attachments 自增 id（全局唯一 + 持久化 DB）。resolveAttachments path 分支注册 + 消费侧
    //   （pdf/media/image contentId）附件表校验/解析用。
    @Autowired private AttachmentService attachmentService;
    // [附件双模式] local-read 开关（nexusai.attachments.local-read）· true = 前后端同机（Tauri 本地桌面）
    //   大文件传本地绝对路径 path（附件 path 分支），false = 远程走 upload。AttachmentRequest.path 在
    //   localRead=true 时才读；false 时 path 分支不激活。
    @Value("${nexusai.attachments.local-read:false}")
    private boolean localRead;
    // [R32-b7b-2 P1-1 修复] Spring prototype scope 注入 — 替代旧 new LlmAgentLoop(),
    //   让 setFileConfigStorage / setRuntimeModelOverride / setStartupModelFlag 在生产路径生效.
    @Autowired private org.springframework.beans.factory.ObjectProvider<LlmAgentLoop> loopProvider;
    @Autowired private ToolCallMapper toolCallMapper;
    // STREAM-P1-FIX: 真实注入 token budget / query config / query deps,
    //   否则 ChatService 构造的 LlmAgentLoop 是无门控的 (CC query.ts 生产路径)
    @Autowired(required = false) private TokenBudgetChecker tokenBudgetChecker;
    // [V-TOK 实施] 会话持久化桥（对齐 tokenBudgetChecker 双点注入模式 · required=false）。
    // 计费纯函数 ModelCostCalculator 无需在此注入 —— cost 折算在 LlmAgentLoop（经
    // AgentLoopContext）累计进 state，本类装配 complete 事件直接读 state 会话累计。
    @Autowired(required = false) private com.nexusai.application.agent.cost.CostTracker costTracker;
    @Autowired(required = false) private QueryConfig queryConfig;
    // FIX-R2-1 + FIX-R12-1: 真实注入 memory / recovery 依赖 (s09/s11)
    //   LlmAgentLoop 对应 setter (setMemoryStorage/
    //   setMemoryPrefetcher/
    //   setMaxTokensHandler/setTransientErrorHandler)
    //   真接通, MAX_OUTPUT_TOKENS/429-529 recovery
    //   + memory 索引加载 + side-query 主链激活.
    //   [IMP-02 D-25] prompt-too-long 恢复已内联主循环（CC query.ts:1086-1183），不再注入独立 handler。
    //   [GR-3] auto 自动压缩器经 LlmAgentLoop @Autowired autoCompactor 注入，此处无需手动接线。
    @Autowired(required = false) private com.nexusai.application.agent.memory.MemoryStorage memoryStorage;
    @Autowired(required = false) private com.nexusai.application.agent.memory.MemoryPrefetcher memoryPrefetcher;
    /**
     * 自动循环刹车（CC {@code aVn/lVn}）：真实用户输入 = 复位点。
     *
     * <p>CC 原文（偏移 336253847）：{@code dMs(t){let e=t.get(l);e.localSends=0,e.bridgeSends=0}}
     * —— 收到真实用户输入（{@code isMeta!==true && foreignWord===undefined && E_e(message)}）时
     * 清零 localSends/bridgeSends。本仓用户输入入口 = 本类 {@link #processUserMessage}。
     * null = 未接线（非 Spring 单测）⇒ 不复位、不刹车。
     */
    @Autowired(required = false)
    private com.nexusai.application.agent.messaging.PeerLoopBrake peerLoopBrake;
    @Autowired(required = false) private com.nexusai.application.agent.context.ClaudemdEngine claudemdEngine;
    @Autowired(required = false) private com.nexusai.application.agent.recovery.MaxTokensHandler maxTokensHandler;
    @Autowired(required = false) private com.nexusai.application.agent.recovery.TransientErrorHandler transientErrorHandler;
    // Phase 4: 注入 ScheduleService — closeSession 路径接通 ScheduleService.cleanupBySession
    //   SESSION-scope 调度任务在 session 关闭时同步清理 (对齐 CC cronScheduler.ts:329 removeSessionCronTasks)
    @Autowired(required = false) private ScheduleService scheduleService;
    // [IMP2-10 · MISS-2 · OD-13] taskBudget 配置源：nexusai.agent.task-budget.total（tokens），
    //   0 = 未配置 → 回落 RunRequest.DEFAULT_TASK_BUDGET_TOTAL（OD-13 来源链: 请求参数→配置→默认值；
    //   ChatService 请求体 SendMessageRequest 无 taskBudget 字段，仅配置/默认值两级）。
    @Value("${nexusai.agent.task-budget.total:0}")
    private int taskBudgetTotalConfigured = 0;

    // [WF-4] resume 恢复 worktree cwd：复用 ToolRegistrationConfig 的 sessionProjectRootResolver
    //   （sessionId → session.mainProjectId → project.path）解析会话 projectRoot，与
    //   EnterWorktreeTool.persistWorktreeState 写 transcript 用同一 workspaceDir。
    @Autowired(required = false) private java.util.function.Function<String, String> sessionProjectRootResolver;
    // [S4-FIX] 会话 AgentState 注册表 —— cancelSession 接通 loop abort 通道：
    //   cancelSession 先经本注册表取在飞主 AgentState 调 state.cancel()，使 LlmAgentLoop.run() 内
    //   state.cancelled() 轮询（LlmAgentLoop:4660/4682）500ms 内退出；否则仅 task.cancel 在
    //   loop.run() 返回后 :299 检查，已删会话 in-flight turn 仍继续跑并推 STOMP 至已删 topic
    //   （探查 S4 目标击穿）。best-effort，required=false。
    @Autowired(required = false) private SessionAgentStateRegistry sessionAgentStateRegistry;
    /**
     * [goal V253] 目标（/goal）服务 · 供 {@link #restoreGoalForResume} 恢复目标 + 重挂 Stop hook。
     * 可空：未接线 → 目标机制不生效（老路径行为不变）。
     */
    /**
     * [goal V253] 目标（/goal）服务 · 供 {@link #restoreGoalForResume} 恢复目标 + 重挂 Stop hook。
     *
     * <p><b>WHY 用 ObjectProvider 而不是直接注入</b>：直接注入会形成 Spring 循环依赖
     * {@code ChatService → GoalService → SessionService → ChatService}
     * （SessionService 在删会话时要回调 ChatService.cancelSession）⇒ 启动期直接失败：
     * {@code Relying upon circular references is discouraged and they are prohibited by default}。
     *
     * <p>⇒ {@link ObjectProvider} 延迟解析：启动期不建立依赖边，运行时才取 bean。
     * 可空：未接线 → 目标机制不生效（老路径行为不变）。
     */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.nexusai.application.agent.goal.GoalService> goalServiceProvider;
    // [P5-①/②] SkillRegistry · userInvocable=false 拒绝 + immediate local-jsx busy 优先判定用
    //   （对齐 CC getCommand / findCommand，SkillRegistry.java:1204-1215 三维匹配）。
    @Autowired(required = false) private SkillRegistry skillRegistry;
    // [P5-②] UserInputDispatcher · immediate local-jsx 命令立即执行（busy 优先/空闲直派）·
    //   生产接线点：dispatch() 此前无生产调用方，P5 起由 ChatService/ChatController 调用。
    @Autowired(required = false) private UserInputDispatcher userInputDispatcher;
    // [P1 · slash-align] SlashCommandInterceptor · '/' 开头输入唯一 slash 编排入口
    //   （镜像 CC processSlashCommand 全流程；内部注入 SkillRegistry + UserInputDispatcher）。
    //   required=false 容错直构测试（null → slash 拦截跳过，普通 prompt 不变）。
    @Autowired(required = false) private SlashCommandInterceptor slashInterceptor;
    // [artifact-extract] 产物/来源异步抽取（轮末触发，fire-and-forget）· required=false 容错直构单测
    //   （null → 跳过抽取，对话不受影响）。
    @Autowired(required = false) private SessionArtifactService sessionArtifactService;

    // ──────── [sendmessage-cross-session · B] 跨会话 endpoint 生命周期 ────────
    /** live endpoint 注册表（register / beginClosing / unregister）· required=false 容错直构单测。 */
    @Autowired(required = false)
    private com.nexusai.application.agent.messaging.PeerSessionRegistry peerSessionRegistry;
    /** 一次性 idle 订阅（close 时取消本会话相关订阅）· required=false。 */
    @Autowired(required = false)
    private com.nexusai.application.agent.messaging.PeerIdleSubscriptions peerIdleSubscriptions;
    /**
     * [peer-hold-expiry] 待收件结算出口（close/delete 时把该会话全部 pending 转 expired）。
     *
     * <p><b>WHY ObjectProvider</b>：直接注入会形成
     * {@code ChatService → PeerMessageRouter → SessionService → ChatService} 循环
     * （与 goalServiceProvider 同因，见上方注释）。本字段只用于会话关闭路径，延迟解析即可。
     */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
        com.nexusai.application.agent.messaging.PeerMessageRouter> peerMessageRouterProvider;
    /**
     * sessionId → 本会话当前 endpoint 句柄（epoch 是 unregister 的唯一凭据）。
     *
     * <p>只在「主会话首次成功初始化/恢复」登记一次；close/delete 后移除 ⇒ 下次消息重新登记
     * （新 epoch，旧 epoch 的 in-flight 投递自然失效）。⛔ 不从 DB 历史预热（create ≠ live）。
     */
    private final ConcurrentHashMap<String, com.nexusai.application.agent.messaging.PeerSessionRegistry.EndpointHandle>
        peerEndpoints = new ConcurrentHashMap<>();
    /** sessionId → 已登记的权限模式版本（updateMode 只在版本前进时生效）。 */
    private final ConcurrentHashMap<String, Long> peerModeVersions = new ConcurrentHashMap<>();

    /**
     * 「最终有效权限模式」统一解析链（2026-11-20 真实 E2E 缺陷 1）· required=false 容错直构单测。
     *
     * <p>登记 endpoint 时用它取模式（per-call ?? 会话列 ?? settings ?? default），
     * 与发送方 {@code LlmAgentLoop} 的初始模式解析同源 ⇒ 入站 auto 的模式类判定两侧一致。
     * null（非 Spring 单测）⇒ 回落旧的 per-call ?? 会话列。
     */
    @Autowired(required = false)
    private EffectivePermissionModeResolver effectivePermissionModeResolver;

    /** sessionId → 当前 in-progress 任务。 */
    private final ConcurrentHashMap<String, ChatTask> inProgress = new ConcurrentHashMap<>();

    // ───────────── [title-two-phase] 标题两次总结 ─────────────
    // 1) 用户提问落库后 → 立即用该条消息异步生成（fire-and-forget，不阻塞发送主流程）；
    // 2) 本轮结束 → 用完整会话内容再总结一次并置 titleExplicit=2（第二次覆盖第一次，之后停闸）。
    // 竞态：第 1 次可能比第 2 次慢。两次「应用」都进同一把条带锁并在锁内**重读会话**再判资格，
    //   故慢的第 1 次回来时看到 titleExplicit=2 → 跳过，不会把完整标题回退成首条摘要。

    /** [title-two-phase] 即时标题摘要执行器 · 复用 chatExecutor 虚拟线程（与 processUserMessage 同池）。 */
    @Autowired(required = false)
    @Qualifier("chatExecutor")
    private Executor titleExecutor;

    /** [title-two-phase] 标题落库条带锁（sessionId 哈希 → 32 段）· 只护「重读 + 更新」临界区。 */
    private static final Object[] TITLE_WRITE_LOCKS = createTitleWriteLocks();

    private static Object[] createTitleWriteLocks() {
        Object[] locks = new Object[32];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    /** [title-two-phase] 会话的条带锁（同 session 的第 1/第 2 次标题写入互斥）。 */
    private static Object titleWriteLock(String sessionId) {
        int h = sessionId == null ? 0 : sessionId.hashCode();
        return TITLE_WRITE_LOCKS[Math.floorMod(h, TITLE_WRITE_LOCKS.length)];
    }

    /**
     * [IMP2-10 · MISS-2 · OD-13] 主会话入口 taskBudget 解析。
     *
     * <p>来源链按 OD-13 裁决：请求参数 → 配置 → 默认值。本入口无请求参数通道
     * （SendMessageRequest 无 taskBudget 字段），故为「配置 {@code nexusai.agent.task-budget.total}
     * → 默认值 {@link RunRequest#DEFAULT_TASK_BUDGET_TOTAL}」两级；恒非 null
     * （CC query.ts:197 输入契约仅 {@code {total}}，remaining 由 loop 局部维护）。
     */
    private TaskBudget taskBudgetOf() {
        TaskBudget budget = RunRequest.resolveTaskBudget(null, taskBudgetTotalConfigured);
        if (log.isDebugEnabled()) {
            log.debug("[IMP2-10 taskBudget] 主会话入口注入: source=配置/默认值 total={}", budget.total());
        }
        return budget;
    }

    // ─────────────────────────── 入口: 处理用户消息 ───────────────────────────

    /**
     * 处理一条用户消息（异步）：HTTP 立刻返 202，LLM 流在后台跑。
     * 会话标识（sessionId / userMessageId）由入参显式传入，全程显式传参（批 3c：原 MDC 写入点已删除）。
     */
    /**
     * [queue-first B1] turn 运行中再发消息 → 排队（对齐 CC handlePromptSubmit.ts:313，替代 cancel-first）。
     *
     * <p>enqueue {@code mode=prompt, workload="busy-queued", priority=NEXT, uuid=userMessageId}，
     * 不 cancel 旧 turn——对齐 CC busy prompt 默认 {@code priority='next'}：优先在下一个工具边界被
     * 当前轮 mid-turn drain 注入<b>紧接的那一轮请求</b>（= 同轮可见；drain 位于 messagesForQuery
     * 快照之前 —— [C3 2026-09-19] 改前 drain 在快照之后，产物要再等一轮才进请求，「同轮回答」
     * 在当时不成立）；仅当前轮不再调工具时才留到 turn 结束由 CronIdleExecutor 起新轮消费（B3）。
     * 注入即登记落库（[C2 2026-09-19] RAW content + queued_origin + is_meta）。
     *
     * @param sessionId     目标会话（short）
     * @param userMessageId DB user 消息 id（前端正式气泡 id 与 DB 一致）
     * @param req           原请求体（取 content；null → 空串）
     */
    public void enqueueBusyPrompt(String sessionId, String userMessageId, SendMessageRequest req) {
        // [prompt-align UP-02] busy-queued 入队 value 对齐 CC：handlePromptSubmit.ts:337
        //   busy 分支 enqueue {value: finalInput.trim(), ...} —— 首尾 trim 再入队。
        //   粘贴展开（expandPastedTextRefs，history.ts:81-108，[Pasted text #N] 占位替换）为 CC 终端特性，
        //   web 前端无该占位输入，不落地（文档化差异）：图片粘贴已走 attachments/RunRequest.attachments
        //   等价通道（对齐 CC pastedContents→buildImageContentBlocks，attachments.ts:1062-1071）。
        //   空 content（全空白→""）仍入队落库（:264 既有注释语义不变；CC input.trim()==='' 早返在
        //   handlePromptSubmit:188，Java 该守卫在 controller 层不重复加）。
        String content = req != null && req.content() != null ? req.content().trim() : "";
        if (log.isInfoEnabled()) {
            log.info("QUEUE busy: session={} turn 运行中 → enqueue prompt（priority=next，不 cancel 旧 turn，"
                    + "优先在下一工具边界被当前轮 mid-turn drain 注入同轮回答；仅当前轮不再调工具时"
                    + "留到 turn 结束由 CronIdleExecutor 起新轮兜底）",
                sessionId);
        }
        // [mid-turn-align] priority=NEXT（对齐 CC 用户输入默认 'next'，messageQueueManager.ts:128-135 +
        //   query.ts:1560 getCommandsByMaxPriority(sleepRan ? 'later' : 'next')）：NEXT 使 busy-queued
        //   能进 drainForQuery 快照（sleepRan=false 绝大多数工具边界 threshold=NEXT），在下一工具边界
        //   被当前轮 mid-turn 注入同轮回答；仅当前轮不再调工具时才留到 turn 结束由 CronIdleExecutor
        //   起新轮兜底消费（mainThreadConsumable 不看 priority，兜底不受影响）。
        // [attach-busy-resolve 2026-09-18] busy-queued 携<b>全部已解析附件</b>（对齐 CC「入队不裁剪」）。
        //   原实现只携 {type=image + base64 非空 + ≤5MB} 三项（busyQueuedImageAttachments）⇒
        //   PDF / Word / Excel / 大图 / 大文件在 busy（agent 正在流式输出）时被<b>静默丢弃</b>
        //   （无任何日志），用户发的文件永远到不了模型。现改为跑与空闲路径同源的校验 + 解析链
        //   （见 busyQueuedResolvedAttachments）。
        //   ⛔ 仍不预写 pendingPromptImages/pendingPdfs（防共享桶错配 + 端后 doRun 双注册；
        //      reflector MAJOR-2/5）——登记仍由 drain 消费点逐项 registerRunPromptImages /
        //      registerRunPromptPdfs 即时消费即清；本处只做「校验 + 附件表注册得 contentId」。
        java.util.List<AttachmentRequest> busyAttachments = busyQueuedResolvedAttachments(sessionId, req);
        // [busy 气泡图片] 入队前定稿图片 image-cache id（与 drain 的 pastedImagesFromAttachments 同一规则），
        //   并把这份 id 随队列携带 → queue.drained 出站 → 前端 live 气泡按 id 去 image-cache 拉图。
        //   WHY 必须在入队时定稿：直传 base64 图请求体里没有 contentId，id 原本在 drain 时才分配（雪花）；
        //   若入队不分配、drain 再分配，两次雪花不同 ⇒ 前端拿到 image-cache 里不存在的 id（图仍不显示）。
        //   本步骤把 id 写回附件 contentId ⇒ drain 解析同一数字 id，落库 image_paste_ids 与队列项逐字相同。
        LlmAgentLoop.BusyImageAttachments busyImages =
            LlmAgentLoop.prepareBusyQueuedImageAttachments(busyAttachments);
        busyAttachments = busyImages.attachments();
        java.util.List<String> busyImagePasteIds = busyImages.imagePasteIds();
        // [busy 附件快照] 非图片附件快照（V63 user_attachments）随队列携带 —— busy 消息的 user 行不在
        //   controller 落库（busy 分支只入队），而在 drain 时点由 ChatService.persistAppendedMessage
        //   user 分支 createQueuedUserMessage(...， m.userAttachments()) 落库 ⇒ 快照必须经队列带到落库点，
        //   否则 user_attachments 恒 NULL（F5 重拉后气泡附件胶囊消失、预览 url 拼不出）。
        //   ⭐ 快照取自 <b>busyAttachments（已解析列表）</b>而非 req.attachments()（原始请求）：
        //      path 附件（local-read）在原始请求里只有 path、<b>没有 contentId</b>，只有 resolveAttachments
        //      跑过（注册附件表）之后才有 ⇒ 用原始列表构造会让 path 附件 F5 后<b>没有预览 url</b>
        //      （前端靠 contentId 拼 /attachments/content/{sid}/{cid}）。
        //   图片【不】入快照：图片走 image_paste_ids（V46）+ image-cache 通道（双写前端画两遍）；
        //   复用既有 userAttachmentSnapshotOf（与空闲路径回写同一构造器，不新增平行实现）。
        java.util.List<ChatMessageDto.UserAttachmentInfo> busyUserAttachments = null;
        if (!busyAttachments.isEmpty()) {
            java.util.List<AttachmentRequest> nonImage = new java.util.ArrayList<>();
            for (AttachmentRequest att : busyAttachments) {
                if (att != null && !isImageAttachment(att)) {
                    nonImage.add(att);
                }
            }
            java.util.List<ChatMessageDto.UserAttachmentInfo> snap = userAttachmentSnapshotOf(nonImage);
            busyUserAttachments = snap.isEmpty() ? null : snap;
        }
        notificationQueue.enqueue(new NotificationQueue.QueueItem(
            content, NotificationQueue.MODE_PROMPT, NotificationQueue.Priority.NEXT,
            null, userMessageId, false, "busy-queued", false, null, sessionId,
            null /* boundProject */, null /* scheduleId */, busyAttachments, busyUserAttachments,
            busyImagePasteIds.isEmpty() ? null : busyImagePasteIds,
            null /* [V306] notifyChats：busy-queued 非定时任务 ⇒ 无通知目标 */));
        if (log.isInfoEnabled()) {
            log.info("QUEUE busy 携附件: session={} uuid={} attachments={} userAttachments={} imagePasteIds={}"
                    + "（入队不裁剪：已通过校验/解析的附件随队列携带，drain 消费点逐项注册；未过校验项已在入队处 "
                    + "warn 拦下。busy 附件快照：非图片项（含 path 附件解析后 contentId）随队列携带 → drain 落库 "
                    + "V63 列，F5 重拉气泡附件胶囊 + 预览 url。busy 气泡图片：imagePasteIds 随队列携带 → "
                    + "queue.drained 出站 → 前端 live 气泡按 id 拉图）",
                sessionId, userMessageId, busyAttachments == null ? 0 : busyAttachments.size(),
                busyUserAttachments == null ? 0 : busyUserAttachments.size(),
                busyImagePasteIds == null ? 0 : busyImagePasteIds.size());
        }
        queueEventPublisher.emitChanged(sessionId);
    }

    /**
     * [attach-busy-resolve 2026-09-18] busy 入队附件 = 「已校验 + 已解析」形态（对齐 CC「入队不裁剪」）。
     *
     * <p><b>WHY（CLAUDE.md 规则 9）</b>：busy（agent 正在流式输出）时再发消息走
     * {@link #enqueueBusyPrompt}（不落库、不 processUserMessage）——该路径<b>完全绕过</b>
     * {@code processUserMessage} 里的三道门（数量门 {@code :865}、{@link #resolveAttachments} {@code :871}、
     * {@link MediaLimitGuard} {@code :876}）。原实现只按类型挑 image，导致：
     * <ol>
     *   <li>非图片附件<b>静默丢弃</b>（连 debug 日志都没有）→ 用户发的 Word/PDF/Excel 永远到不了模型；</li>
     *   <li>若只放开类型闸门而不补门 ⇒ {@code path} 是 HTTP 请求体字段，可被构造（越权读盘 / 任意大文件）
     *       → <b>安全回归</b>。</li>
     * </ol>
     * 故本方法<b>同源复用</b>空闲路径的三道门（不新写一套判据，避免两侧漂移）：
     * <ol>
     *   <li><b>数量门</b>：{@code req.attachments().size() > MAX_ATTACHMENTS_PER_REQUEST(50)} → 抛
     *       {@link ValidationException}（同 {@code :865-867}；busy 路径原本无任何数量门 ⇒ 单条队列项
     *       可携带任意多附件）。controller 同步调用 → 400；{@code processUserMessage} 兜底调用 → 同空闲路径语义。</li>
     *   <li><b>校验/解析门</b>：{@link #resolveAttachments}（扩展名白名单 / {@code Files.exists} /
     *       ≤200MB / 防穿越 / 附件表注册得 contentId / base64 PDF 落盘注册）。未过项由内部 warn 拦下
     *       （fail loud，不静默）。</li>
     *   <li><b>媒体限额门</b>：{@link MediaLimitGuard#guard}（100 项裁剪保最新 + &gt;5MB base64 图压缩，
     *       压缩失败拒绝）。</li>
     * </ol>
     *
     * <p>空附件 / 无 req → 空列表（纯文本 busy 行为零变化）。
     *
     * @param sessionId 会话 id（{@link #resolveAttachments} 附件表注册归属）
     * @param req       原请求体（可 null）
     * @return 已校验/已解析附件列表（恒非 null；无 → emptyList）
     * @throws ValidationException 附件数 &gt; {@value #MAX_ATTACHMENTS_PER_REQUEST}
     */
    private java.util.List<AttachmentRequest> busyQueuedResolvedAttachments(String sessionId, SendMessageRequest req) {
        if (req == null || req.attachments() == null || req.attachments().isEmpty()) {
            return java.util.List.of();
        }
        // 门 ①：数量门（与空闲路径 :865-867 同源同判据同文案）
        if (req.attachments().size() > MAX_ATTACHMENTS_PER_REQUEST) {
            log.warn("QUEUE busy 附件超量被拒: session={} attachments={}（单请求上限 {}，同空闲路径 :865 数量门）",
                sessionId, req.attachments().size(), MAX_ATTACHMENTS_PER_REQUEST);
            throw new ValidationException("一次最多发送 " + MAX_ATTACHMENTS_PER_REQUEST + " 个附件");
        }
        // 门 ②：校验 + 解析（同源 resolveAttachments：白名单/存在性/≤200MB/防穿越/附件表注册）
        List<AttachmentRequest> resolved = resolveAttachments(sessionId, req.attachments());
        // 门 ③：媒体限额（100 项裁剪 + 5MB 图压缩；同源 :876）
        resolved = MediaLimitGuard.guard(resolved);
        if (log.isInfoEnabled()) {
            log.info("QUEUE busy 附件解析: session={} 原始={} 已解析={}（三道门与空闲路径同源：数量≤{} / resolveAttachments "
                    + "白名单+存在性+≤200MB+防穿越 / MediaLimitGuard 100项+5MB）",
                sessionId, req.attachments().size(), resolved.size(), MAX_ATTACHMENTS_PER_REQUEST);
        }
        return resolved;
    }

    /**
     * [busy 附件快照] 是否图片附件（{@code type=image} 或 {@code mediaType=image/*}）·
     * 同 {@code LlmAgentLoop.isImageAttachment} 判据。
     *
     * <p>单点判据：{@link #enqueueBusyPrompt} 的 busy 附件快照<b>非图片过滤</b>用它把图片挡在
     * user_attachments 之外（图片走 {@code image_paste_ids} V46 + image-cache 通道；两处判据若各写
     * 一份会漂移 —— 一处改一处忘：图片要么漏进 user_attachments 双写、要么漏出 imagePasteIds 丢失）。
     * 模型注入侧的类型判别在 {@code busyQueuedResolvedAttachments} → {@code LlmAgentLoop} 的
     * {@code injectAttachments/hasImage} 谓词，本方法不参与该链路。
     *
     * @param att 附件项（调用方保证非 null）
     * @return true = 图片附件
     */
    private static boolean isImageAttachment(AttachmentRequest att) {
        return (att.type() != null && "image".equalsIgnoreCase(att.type()))
            || (att.mediaType() != null && att.mediaType().startsWith("image/"));
    }

    // ─────────────────────────── P5 · 变量 + 扩展对齐 ───────────────────────────

    /**
     * [P5-①/②] 从用户输入解析 slash 命令名（首个空白分隔）· 等价
     * handlePromptSubmit.ts:230-238 / UserInputDispatcher.dispatch:63-65。
     *
     * @param content 用户原始输入（可为 null）
     * @return 命令名（无前导 '/'）；输入非 "/" 开头 / 命令名空白 → null
     */
    private String parseCommandName(String content) {
        if (content == null || !content.trim().startsWith("/")) {
            return null;
        }
        String rest = content.trim().substring(1);
        int space = rest.indexOf(' ');
        String name = space == -1 ? rest : rest.substring(0, space);
        return name.isBlank() ? null : name;
    }

    /**
     * [P5-①] userInvocable=false 拒绝消息 · 对齐 CC processSlashCommand.tsx:526-548。
     *
     * <p>判定链：输入 trim 后以 "/" 开头 → parseCommandName → {@code skillRegistry.findCommand}
     * （三维匹配 name/userFacingName/aliases；[批 3c] 会话标识取本方法形参 {@code sessionId} 显式传入，
     * 不再经裸 MDC 会话槽）→ {@code userInvocable === false} 命中 → 拒绝路径：
     * <ul>
     *   <li>原 user 消息由调用方已落库（空闲：controller createUserMessage；排队：CronIdleExecutor
     *       createQueuedUserMessage）——本方法只处理<b>第二条</b> user 可见消息</li>
     *   <li>持久化 + 推送第二条 user 可见消息，内容精确复刻 CC processSlashCommand.tsx:543：
     *       {@code This skill can only be invoked by Claude, not directly by users. Ask Claude to use the
     *       "{commandName}" skill for you.}</li>
     *   <li>推 status=idle（不启动 LlmAgentLoop，CC shouldQuery:false 等价）</li>
     * </ul>
     * 未命中 / userInvocable!=false / skillRegistry 未注入 → 返回 false（调用方回落正常 LLM 路径）。
     *
     * <p><b>位置约束（风险 §1）</b>：只能放在用户输入入口（processUserMessage / CronIdleExecutor 消费），
     * 绝不放 SkillToolImpl —— SkillTool 是模型经工具主动调用，CC SkillTool 不查 userInvocable。
     *
     * @param sessionId    目标会话（short）
     * @param content      用户原始输入（可为 null）
     * @param userMessageId 该轮 flow userMessageId（第二条拒绝消息归属同一 flow）
     * @param wsTemplate   STOMP 模板（null → 仅落库不推送，复用 sendAndLog 语义）
     * @return true = 已拒绝（调用方应 return 终结，不起 LlmAgentLoop）；false = 正常路径
     */
    public boolean rejectNonUserInvocable(String sessionId, String content, String userMessageId,
                                          SimpMessagingTemplate wsTemplate) {
        if (skillRegistry == null || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String commandName = parseCommandName(content);
        if (commandName == null) {
            return false;
        }
        Command cmd;
        try {
            // [批 3c] 会话标识显式取自本方法形参 sessionId（方法入口已守卫非 null/非空白）——命令解析
            //   基座随会话绑定项目变化（决定 userInvocable=false 的项目级技能是否被拦下）。原经裸 MDC 读取，已删。
            cmd = skillRegistry.findCommand(commandName, sessionId);
        } catch (Exception e) {
            log.warn("rejectNonUserInvocable: findCommand 抛异常，回落正常路径: session={} command=/{} err={}",
                sessionId, commandName, e.getMessage());
            return false;
        }
        if (cmd == null || !Boolean.FALSE.equals(cmd.getUserInvocable())) {
            return false;
        }
        // ── 拒绝路径（对齐 CC processSlashCommand.tsx:526-548 userInvocable===false 分支）──
        String rejectionText = "This skill can only be invoked by Claude, not directly by users. "
            + "Ask Claude to use the \"" + commandName + "\" skill for you.";
        if (log.isInfoEnabled()) {
            log.info("SKILL REJECT: userInvocable=false 拒绝用户直接调用 command=/{} session={} "
                    + "（CC processSlashCommand.tsx:526-548，shouldQuery=false 不启动 LlmAgentLoop）",
                commandName, sessionId);
        }
        // 持久化第二条 user 可见消息（CC createUserMessage 同样落 transcript；刷新不丢）
        String rejectionId = generateId("msg");
        try {
            if (messageService != null) {
                MessageCreatedResponse resp = messageService.createQueuedUserMessage(sessionId, rejectionId, rejectionText);
                rejectionId = resp != null && resp.userMessageId() != null ? resp.userMessageId() : rejectionId;
            }
        } catch (Exception e) {
            log.warn("rejectNonUserInvocable: 拒绝消息落库失败（仅推送）: session={} err={}",
                sessionId, e.getMessage());
        }
        sendAndLog(wsTemplate, streamTopic(sessionId),
            new MessageUserEvent(sessionId, userMessageId, rejectionId, rejectionText, false),
            "message.user id=" + abbreviate(rejectionId, 16) + " (userInvocable=false 拒绝)");
        sendAndLog(wsTemplate, streamTopic(sessionId),
            SessionStatusEvent.of(sessionId, userMessageId, "idle"),
            "status=idle (userInvocable=false 拒绝)");
        return true;
    }

    /**
     * [P5-②] immediate local-jsx 命令判定 · 对齐 CC handlePromptSubmit.ts:239-252
     * （{@code cmd.immediate && isCommandEnabled(cmd) && (name|aliases|userFacingName) 命中}）。
     *
     * <p>仅 {@code type=='local-jsx' && immediate==true && isCommandEnabled()} → true；其余
     * （含未命中 / prompt 型 / 非 immediate）→ false（保持现状进 LLM/排队）。
     *
     * <p><b>[批 3c 未决项] 本重载无会话来源</b>：签名没有 sessionId，唯一调用方
     * {@code ChatController.send}（apis/session/ChatController.java 的 busy 分支）虽已有
     * {@code @PathVariable String sessionId} 但其文件不在本次改造清单内 ⇒ 只能显式传 {@code null}
     * （无会话）→ 技能清单按进程默认 projectRoot 解析（{@code SkillsLoader} 回落 {@code user.dir}），
     * 绑定会话的 per-session 技能（项目级 immediate local-jsx 命令）可能不同 → log.warn 留痕。
     * <b>待决策</b>：给该调用点改调 {@link #isImmediateLocalJsxCommand(String, String)}（形参穿透）
     * 后删除本重载。原实现经裸 MDC 会话槽读取（第三态：可读到上一请求残留的别会话 id），批 3c 已删。
     *
     * @param content 用户原始输入（可为 null）
     * @return true = immediate local-jsx 命令（应 dispatch 不走模型/队列）
     */
    public boolean isImmediateLocalJsxCommand(String content) {
        log.warn("isImmediateLocalJsxCommand: 无会话入参（本重载签名无 sessionId，调用方 ChatController "
            + "未迁移）→ 技能清单按进程默认解析（SkillsLoader 回落 user.dir），绑定会话的 per-session "
            + "技能可能不同");
        return isImmediateLocalJsxCommand(null, content);
    }

    /**
     * [P5-②] immediate local-jsx 命令判定（**会话显式重载**）· 对齐 CC handlePromptSubmit.ts:239-252
     * （{@code cmd.immediate && isCommandEnabled(cmd) && (name|aliases|userFacingName) 命中}）。
     *
     * <p>本类内部调用点（{@code processUserMessage} 两处分支）已有显式 {@code sessionId} → 直传，
     * 命令解析基座随会话绑定项目变化（对齐 CC cwd 显式入参语义）。原经裸 MDC 读取，批 3c 已删。
     *
     * @param sessionId 目标会话（short）；null/空白 = 无会话（技能清单按进程默认解析）
     * @param content   用户原始输入（可为 null）
     * @return true = immediate local-jsx 命令（应 dispatch 不走模型/队列）
     */
    public boolean isImmediateLocalJsxCommand(String sessionId, String content) {
        if (skillRegistry == null) {
            return false;
        }
        String commandName = parseCommandName(content);
        if (commandName == null) {
            return false;
        }
        Command cmd;
        try {
            cmd = skillRegistry.findCommand(commandName, sessionId);
        } catch (Exception e) {
            log.warn("isImmediateLocalJsxCommand: findCommand 抛异常，按非 immediate 处理: session={} command=/{} err={}",
                sessionId, commandName, e.getMessage());
            return false;
        }
        return cmd != null
            && Boolean.TRUE.equals(cmd.getImmediate())
            && cmd.isCommandEnabled()
            && "local-jsx".equals(cmd.getType());
    }

    /**
     * [P5-②] immediate local-jsx 命令立即执行 · 对齐 CC handlePromptSubmit.ts:239-252
     * （queryGuard.isActive 优先语义 → 直接 load+call，不 enqueue）。
     *
     * <p>用户输入入口（ChatController.send busy 分支 / ChatService.processUserMessage busy 兜底 +
     * 空闲路径）接线 UserInputDispatcher.dispatch —— 补上 dispatch() 生产零调用方缺口。
     * <b>未注册命名 handler 的 immediate 命令 → log.warn + 返回 false</b>（调用方回落原 busy
     * 排队 / 正常 LLM，fail loud 不静默吞）。
     *
     * @param sessionId      目标会话（short）
     * @param userMessageId  该轮 flow userMessageId（busy 路径推送 message.user 用；null → 生成）
     * @param content        用户原始输入（可为 null）
     * @param persistAndPush true = busy 路径（controller 未落库未推送 → 本方法落库 + 推 message.user，
     *                       前端可见命令执行；CC busy immediate 仅通知不落 transcript，web 端显式推送补齐）;
     *                       false = 空闲路径（controller 已 createUserMessage 落库 → 仅 dispatch，不重复推送）
     * @param wsTemplate     STOMP 模板（persistAndPush=true 且非 null 时推送）
     * @return true = 已 dispatch；false = 无命名 handler / dispatcher 未注入（调用方回落）
     */
    public boolean dispatchImmediateLocalJsx(String sessionId, String userMessageId, String content,
                                             boolean persistAndPush, SimpMessagingTemplate wsTemplate) {
        if (userInputDispatcher == null) {
            log.warn("IMMEDIATE local-jsx 回落: UserInputDispatcher 未注入 session={} content={}",
                sessionId, abbreviate(content, 80));
            return false;
        }
        String commandName = parseCommandName(content);
        if (commandName == null) {
            return false;
        }
        if (!userInputDispatcher.hasSlashCommandHandler(commandName)) {
            log.warn("IMMEDIATE local-jsx 命令 '/{}' 未注册命名 handler，回落原路径（fail loud 不静默吞）: session={}",
                commandName, sessionId);
            return false;
        }
        try {
            // [批 3c] 会话标识 + 在途用户消息 id 显式随分派传入（原经 MDC 的 sessionId/reqId）
            userInputDispatcher.dispatch(content, sessionId, userMessageId);
            if (log.isInfoEnabled()) {
                log.info("IMMEDIATE local-jsx 命令立即执行: session={} command=/{} "
                        + "（CC handlePromptSubmit.ts:239-252 busy/空闲优先，不经模型/队列）",
                    sessionId, commandName);
            }
        } catch (Exception e) {
            log.warn("IMMEDIATE local-jsx 命令执行抛异常: session={} command=/{} err={}",
                sessionId, commandName, e.toString());
            // 执行异常已 fail loud 记日志；仍视为已 dispatch（避免双路径双执行）
            return true;
        }
        if (persistAndPush) {
            String msgId = userMessageId != null ? userMessageId : generateId("msg");
            try {
                if (messageService != null) {
                    MessageCreatedResponse resp = messageService.createQueuedUserMessage(sessionId, msgId, content);
                    msgId = resp != null && resp.userMessageId() != null ? resp.userMessageId() : msgId;
                }
            } catch (Exception e) {
                log.warn("IMMEDIATE local-jsx busy 命令落库失败（仅推送）: session={} err={}",
                    sessionId, e.getMessage());
            }
            sendAndLog(wsTemplate, streamTopic(sessionId),
                new MessageUserEvent(sessionId, msgId, msgId, content, false),
                "message.user id=" + abbreviate(msgId, 16) + " (immediate local-jsx busy 优先)");
        }
        return true;
    }

    /**
     * [mid-turn-align · 实时落库 2026-09-03] 幂等兜底落库 mid-turn 注入的排队 user 消息。
     *
     * <p><b>实时化后定位变化</b>：queued-user 正常由实时落库 appendListener（persistAppendedMessage
     * user 分支）在 append 时点原位落库（4 参单调 ts）；本方法仅服务 appendListener 未执行/漏落的两条
     * 兜底路径（对齐原 replayAndPersist 时代失败路径语义，消息不永久丢失）：
     * <ul>
     *   <li><b>run 正常返回收口</b>（processUserMessage / 无 listener 场景）：已实时落库的
     *       existsById 判重跳过；漏落/未武装的此处补落</li>
     *   <li><b>cancel 分支</b>（run 已成功返回但 task.cancel 置位）：本轮已 mid-turn 注入的
     *       queued-user 不得丢失（否则 DB 无记录、前端气泡悬空）</li>
     * </ul>
     *
     * <p>逐个 try/catch + warn：单条落库失败不打断 message.complete 收口（非致命）。
     *
     * @param state     本轮 AgentState（成功/cancel 分支 state 非 null）
     * @param sessionId 目标会话（short）
     */
    private void persistInjectedQueuedMessages(AgentState state, String sessionId) {
        if (state == null || messageService == null) {
            return;
        }
        List<AgentState.InjectedQueuedMessage> injected = state.injectedQueuedMessages();
        if (injected == null || injected.isEmpty()) {
            return;
        }
        // [SSOT created_at] 逐条经 MessageService.nextCreatedAt 单调分配器取号（与实时落库/compact 同源）
        //   → 同批连续 insert 不并列且恒晚于该会话所有已有行；分配器不可用（messageService 已在上方判空
        //   —— 本方法 messageService != null 才继续）→ 回落 baseTs 单调（原 replayAndPersist 范式）。
        OffsetDateTime baseTs = OffsetDateTime.now();
        long tsSeq = 0;
        for (AgentState.InjectedQueuedMessage inj : injected) {
            try {
                // [mid-turn 加固 2026-08-25] 跳过已原位落库的（实时 appendListener 已落 4 参单调 ts）——
                //   否则重复落库会 insert 冲突（无害）或覆盖 created_at 顺序。仅实时漏落时本处补落。
                if (messageService.existsById(inj.uuid())) {
                    if (log.isDebugEnabled()) {
                        log.debug("ChatService: 排队 user 消息已原位落库，补落库跳过 id={}", inj.uuid());
                    }
                    continue;
                }
                // 空 content 也落库（busy 入队 content 可为空串；空 user 消息仍应在 DB 有记录）。
                // [SSOT created_at] 时间戳经单调分配器取号（异常/取号为空 → 回落 baseTs 单调，原逻辑）。
                // [P0-1 OD-1/OD-3] 6 参重载透传 queuedOrigin（registry 仅 busy-queued → 'busy-queued' 落 V67 列）
                OffsetDateTime ts;
                try {
                    ts = messageService.nextCreatedAt(sessionId);
                } catch (Exception e) {
                    log.warn("ChatService: 排队 user 消息 created_at 分配器取号异常，回落 baseTs 单调: session={} err={}",
                        sessionId, e.toString());
                    ts = null;
                }
                if (ts == null) {
                    ts = baseTs.plusNanos(tsSeq++);
                }
                // [busy 附件快照] 携快照（非图片附件）才走 8 参重载：与实时落库分支
                //   （persistAppendedMessage user 分支 m.userAttachments()）同源（同一
                //   QueueItem.userAttachments）→ 补落路径落出同一 user_attachments，
                //   F5 重拉气泡附件胶囊 + 预览 url 不因走哪条落库路径而异。
                //   无快照仍走 6 参（invoked overload 不变 = 既有落库形状/调用方契约零变化）。
                // [C2 2026-09-19] isMeta 由硬编码 false 改为 inj.isMeta() —— mid-turn 通知
                //   （task-notification 等）须落 is_meta=true（resume 后 UI 隐藏，与 live 语义一致、
                //   对齐 CC queued_command）；busy-queued 恒 false ⇒ 既有行为零变化。
                // [sendmessage-cross-session · B] peer 行：author/subtype/structuredOutput 必须一起落
                //   （否则实时落库漏落的 peer 行会被补成普通 user 行：来源/子类型丢失）。
                boolean peerInjectedRow = inj.subtype() != null || inj.author() != null
                    || inj.structuredOutput() != null;
                if (peerInjectedRow) {
                    messageService.createQueuedUserMessage(sessionId, inj.uuid(), inj.content(),
                        ts, inj.isMeta(), inj.queuedOrigin(), null,
                        inj.userAttachments(), inj.author(), inj.subtype(), inj.structuredOutput());
                } else if (inj.userAttachments() != null && !inj.userAttachments().isEmpty()) {
                    messageService.createQueuedUserMessage(sessionId, inj.uuid(), inj.content(),
                        ts, inj.isMeta(), inj.queuedOrigin(),
                        null /* imagePasteIds：图片走 AM 回写（updateUserImagePasteIds）通道，本处不重复 */,
                        inj.userAttachments());
                } else {
                    messageService.createQueuedUserMessage(sessionId, inj.uuid(), inj.content(),
                        ts, inj.isMeta(), inj.queuedOrigin());
                }
                if (log.isInfoEnabled()) {
                    log.info("ChatService: mid-turn 注入排队 user 消息补落库 session={} id={} chars={}"
                            + " userAttachments={}（携快照走 8 参重载落 V63 列，F5 气泡附件胶囊）",
                        sessionId, inj.uuid(), inj.content() == null ? 0 : inj.content().length(),
                        inj.userAttachments() == null ? 0 : inj.userAttachments().size());
                }
            } catch (Exception e) {
                log.warn("ChatService: mid-turn 注入排队 user 消息落库失败（不打断收口）: session={} id={}: {}",
                    sessionId, inj.uuid(), e.getMessage());
            }
        }
    }

    /**
     * [实时落库 2026-09-03] 已注入命令绝不 requeue（对齐 CC messageQueueManager.ts：无 requeue API，
     * 消费即移除；query 崩溃已消费命令不自动回队——transcript/DB 实时留痕不重试）。
     *
     * <p>原 reenqueueInjectedQueuedMessages（error 分支逃生门）已按用户拍板删除：error 分支 run() 抛异常
     * 时，已注入命令若已 append 已由实时落库落 DB（+ 前端气泡留痕）；未注入仍在队列由 CronIdleExecutor
     * 自然消费。遗留引用已清（规则十二：显式失败不静默跳过）。
     */
    @Async("chatExecutor")
    public void processUserMessage(String sessionId,
                                   String userMessageId,
                                   SendMessageRequest req,
                                   SimpMessagingTemplate wsTemplate) {
        processUserMessage(sessionId, userMessageId, req, wsTemplate, null);
    }

    /**
     * [sendmessage-cross-session · B] 共享起轮权重载（唯一真正执行体）。
     *
     * <p><b>claim 语义</b>：
     * <ul>
     *   <li>{@code providedClaim != null}：调用方（{@link com.nexusai.apis.session.ChatController#send}）
     *       已<b>原子</b>取得起轮权 ⇒ 本方法<b>不重复 claim</b>（否则必然自拒），只负责在所有出口
     *       释放同代次 claim；</li>
     *   <li>{@code providedClaim == null}：本方法自行 {@code tryClaim}；失败 = 会话已活跃 ⇒ 按既有
     *       语义入队（busy），不并行起轮。</li>
     * </ul>
     *
     * <p>⛔ 回合结束 / run finally <b>不</b> unregister endpoint（回合空闲仍可被投递）。
     *
     * @param providedClaim 外部已取得的 claim（controller 传入）；null = 未取得
     */
    @Async("chatExecutor")
    public void processUserMessage(String sessionId,
                                   String userMessageId,
                                   SendMessageRequest req,
                                   SimpMessagingTemplate wsTemplate,
                                   LlmAgentLoop.SessionClaim providedClaim) {
        // [peer auto-loop brake 复位] CC dMs（偏移 336253847）：真实用户输入清零
        //   localSends/bridgeSends —— 刹车只在「用户不说话、会话间自己刷」时生效。
        //   放在最前：busy 排队也是用户输入，同样必须复位。
        com.nexusai.application.agent.messaging.PeerLoopBrake brake = this.peerLoopBrake;
        if (brake != null && sessionId != null) {
            brake.onUserPrompt(sessionId);
        }
        LlmAgentLoop.SessionClaim claim = providedClaim;
        if (claim == null) {
            claim = LlmAgentLoop.tryClaim(sessionId);
            if (claim == null) {
                // 会话已活跃（running / dispatching / 他人 claim）→ 既有 busy 语义：排队，不并行起轮。
                if (isImmediateLocalJsxCommand(sessionId, req != null ? req.content() : null)) {
                    dispatchImmediateLocalJsx(sessionId, userMessageId,
                        req != null ? req.content() : null, true, wsTemplate);
                    return;
                }
                enqueueBusyPrompt(sessionId, userMessageId, req);
                return;
            }
        }
        try {
            doProcessUserMessage(sessionId, userMessageId, req, wsTemplate);
        } finally {
            LlmAgentLoop.releaseClaim(claim);
        }
    }

    /** 主会话一轮的真正执行体（原 {@code processUserMessage} 方法体）。 */
    private void doProcessUserMessage(String sessionId,
                                      String userMessageId,
                                      SendMessageRequest req,
                                      SimpMessagingTemplate wsTemplate) {
        // [V-TOK 实施] 本轮耗时锚点（duration_ms 装配用 · Java 无 API 累计计时，用 turn 墙钟近似）
        long turnStartMs = System.currentTimeMillis();
        log.info("USER → content={}", abbreviate(req == null ? "" : req.content(), 120));

        // [queue-first B1 防御] turn 运行中再发 → 排队（controller 已前置判定，此处兜底其他入口）
        if (LlmAgentLoop.isSessionRunning(sessionId)) {
            // [P5-②] immediate local-jsx 命令 busy 优先：不排队、立即 dispatch（CC
            //   handlePromptSubmit.ts:239-252 queryGuard.isActive 优先语义）。未注册命名 handler
            //   的 immediate 命令 → dispatchImmediateLocalJsx 返回 false（内部 log.warn fail loud）
            //   → 回落原 busy 排队（CC dequeue 后重走 handlePromptSubmit 语义）。
            //   [批 3c] 会话显式直传本方法形参 sessionId（原经裸 MDC 读取，已删）
            if (isImmediateLocalJsxCommand(sessionId, req != null ? req.content() : null)) {
                dispatchImmediateLocalJsx(sessionId, userMessageId, req != null ? req.content() : null,
                    true, wsTemplate);
                return;
            }
            enqueueBusyPrompt(sessionId, userMessageId, req);
            return;
        }

        // [P5-①] userInvocable=false 拒绝消息 · 对齐 CC processSlashCommand.tsx:526-548：
        //   输入以 "/" 开头 → findCommand → userInvocable===false → 推第二条 user 可见消息
        //   （"只能由 NexusAI 调用"）+ status idle，不启动 LlmAgentLoop（CC shouldQuery:false）。
        //   命中即 return（拒绝路径终结）；未命中/userInvocable!=false → 回落正常 LLM 路径。
        if (rejectNonUserInvocable(sessionId, req != null ? req.content() : null, userMessageId, wsTemplate)) {
            return;
        }

        // [P5-②] 空闲 immediate local-jsx 命令 → 直接 dispatch（对齐 CC local-jsx 不走模型）；
        //   controller 已落库 user 消息（persistAndPush=false 不重复推送），仅执行 handler + idle。
        //   非 immediate slash 命令保持现状（进 LLM）。
        //   [批 3c] 会话显式直传本方法形参 sessionId（原经裸 MDC 读取，已删）
        if (isImmediateLocalJsxCommand(sessionId, req != null ? req.content() : null)) {
            dispatchImmediateLocalJsx(sessionId, userMessageId, req != null ? req.content() : null,
                false, wsTemplate);
            sendAndLog(wsTemplate, streamTopic(sessionId),
                SessionStatusEvent.of(sessionId, userMessageId, "idle"),
                "status=idle (immediate local-jsx 已执行，不走模型)");
            return;
        }

        SessionRecord session = sessionMapper.selectOneById(sessionId);
        if (session == null) {
            log.error("Session not found");
            return;
        }

        // [P1 · slash-align] '/' 开头输入 → CC processSlashCommand 边界拦截
        //   （对齐 CC processSlashCommand.tsx:309-921 主流程）。插入点：busy 检查 + session 校验之后、
        //   provider 解析 / loop.run 之前。分派结果：
        //   - shouldQuery=true（prompt 型）→ isMeta 技能内容落库 + 技能级 model 覆盖，回落正常
        //     loop.run 流式（用户气泡已由 controller createUserMessage 落库 + 前端乐观插入）。
        //   - shouldQuery=false（unknown / local / local-jsx / userInvocable=false）→ 非查询型终态收口
        //     （不跑 loop.run）：推结果消息 + status=idle + inProgress.remove，STOMP 链路不漏。
        //   userInvocable=false / immediate local-jsx 已由上方 P5 分支先行拦截（rejectNonUserInvocable /
        //   dispatchImmediateLocalJsx），本拦截器对这两类再命中为防御性兜底（不双处理）。
        String rawContent = req != null ? req.content() : null;
        SlashCommandInterceptor.SlashResolution slash = null;
        if (slashInterceptor != null && rawContent != null && rawContent.startsWith("/")) {
            slash = slashInterceptor.intercept(sessionId, userMessageId, rawContent,
                streamTopic(sessionId), wsTemplate);
        }
        // [P1 · slash-align] 技能级 model 覆盖 · 对齐 CC processSlashCommand.tsx:917（model: command.model）
        //   在 resolveModelNameForSession 之后应用（modelName 此时已解析）；fallbackModel 在覆盖
        //   之后 resolveEffectiveFallbackModel 执行 → 按覆盖后 model 重算（[Fix-P1] 修正旧注释
        //   「不重算」——代码实为重算，后期待实现.md §68.6 同步修正）。
        String slashModelOverride = (slash != null && slash.handled() && slash.shouldQuery()
            && slash.command() != null && slash.command().getModel() != null
            && !slash.command().getModel().isBlank())
            ? slash.command().getModel() : null;
        if (slash != null && slash.handled() && slash.shouldQuery()
                && slash.metaMessageContent() != null && !slash.metaMessageContent().isEmpty()) {
            // [P1 · slash-align] prompt 型技能内容 isMeta 落库（UI 隐藏、模型可见、DB 持久化 · 对齐 CC
            //   processSlashCommand.tsx:915-918 createUserMessage({content: skillContent, isMeta:true})）。
            //   resume 按 id 排除当前 user，metaId 为独立 id 会被载入历史 → 模型上下文 =
            //   [历史..., user(isMeta 技能内容), user(/command args)]。CC 对应 [metadata, user(isMeta
            //   技能内容)]（无原始 /command args、无 metadata XML 标签，web 以原始 /command args 气泡
            //   等价，见 后期待实现.md §68.7）。[Fix-P1] SessionResumeDeserializer.spliceNoResponseRequested
            //   已增「末条 user isMeta → 不注入」→ 不产生幽灵 'No response requested.' sentinel（修复
            //   反思报告上下文序列不实）。best-effort：落库失败不阻断主链（对齐 cron isMeta 先例）。
            String slashMetaId = "msg-slash-meta-" + UUID.randomUUID().toString().substring(0, 8);
            try {
                if (messageService != null) {
                    messageService.createQueuedUserMessage(sessionId, slashMetaId,
                        slash.metaMessageContent(), OffsetDateTime.now(), true);
                    log.info("[slash] prompt 型技能内容 isMeta 落库: session={} id={} chars={}"
                        + "（对齐 CC :915-918）", sessionId, slashMetaId, slash.metaMessageContent().length());
                }
            } catch (Exception e) {
                log.warn("[slash] isMeta 技能内容落库失败（best-effort 不阻断主链）: session={} id={}: {}",
                    sessionId, slashMetaId, e.getMessage());
            }
        }
        if (slash != null && slash.handled() && !slash.shouldQuery()) {
            // [P1 · slash-align] 非查询型终态收口（不跑 loop.run）· 对齐 CC shouldQuery=false 语义
            //   （Unknown skill / local-command-stdout / userInvocable-false / fork 占位）。
            //   显式推 结果 MessageUserEvent（新 id msg-slash-xxx）+ status=idle + inProgress.remove，
            //   确保 status 终态不漏、inProgress 不残留（防 cancelSession 幽灵任务）。
            String slashResultId = slash.resultMessageId() != null ? slash.resultMessageId()
                : "msg-slash-" + UUID.randomUUID().toString().substring(0, 8);
            if (slash.resultText() != null) {
                try {
                    if (messageService != null) {
                        messageService.createQueuedUserMessage(sessionId, slashResultId,
                            slash.resultText(), OffsetDateTime.now(), false);
                    }
                } catch (Exception e) {
                    log.warn("[slash] 非查询型结果落库失败（best-effort 仅推送）: session={} id={}: {}",
                        sessionId, slashResultId, e.getMessage());
                }
                publishUserMessageEvent(sessionId, slashResultId, slash.resultText(), false,
                    streamTopic(sessionId), wsTemplate);
            }
            sendAndLog(wsTemplate, streamTopic(sessionId),
                SessionStatusEvent.of(sessionId, userMessageId, "idle"),
                "status=idle (slash non-querying)");
            inProgress.remove(sessionId);
            log.info("[slash] 非查询型命令终态收口: cmd={} shouldQuery=false",
                slash.command() != null ? slash.command().getName() : "?");
            return;
        }

        // [title-two-phase] 第一次总结：controller 已把该条 user 消息落库（ChatController.send:170）⇒
        //   立即异步用这条提问生成/更新标题，让左栏不必等整轮跑完。fire-and-forget：任何失败只留日志，
        //   不影响对话主流程；轮末的第二次总结会用完整内容覆盖它。
        startImmediateTitleGeneration(sessionId, userMessageId,
            req != null ? req.content() : null, wsTemplate);

        // [IMP-G] G26③ AskUserQuestion previewFormat 会话建立接线：读 CLAUDE_CODE_QUESTION_PREVIEW_FORMAT
        // env，仅当配置值合法（'markdown'|'html'）才 set（CC main.tsx:835-843 合法值分支；Java Web
        // 后端非 CC CLI 客户端，不套用 CLI 默认 markdown 分支）。幂等：静态值与会话无关，多会话
        // 建立时重复覆盖同值。
        AskUserQuestionTool.applyQuestionPreviewFormatFromConfig();

        // [WF-4] resume 恢复：从 transcript 读回 worktree-state → WorktreeCwdTracker
        //   （对齐 CC sessionRestore.ts:332-366 restoreWorktreeForResume）
        restoreWorktreeForResume(sessionId);

        // [goal V253] resume 恢复：目标（/goal）从 sessions.goal 列读回并重挂 prompt Stop hook
        //   （对齐 CC claude.exe v2.1.212 的 restoreGoalFromTranscript —— 但真源读**列**而非反推
        //   transcript：压缩会剪掉旧的 goal attachment，反推会丢目标）。
        //   已达成 / 已放弃的目标不复活；恢复只重挂 hook，进度字段原样保留（⛔ 不重置轮数）。
        restoreGoalForResume(sessionId);

        // [monitor-cc] 插件 monitors 的 when=always 分支：会话启动时按会话幂等挂载
        //   （对齐 CC kae() 的 session start arm）。
        armPluginMonitorsForSession(sessionId);

        String modelName = resolveModelNameForSession(session, req != null ? req.modelName() : null);
        // [P1 · slash-align] 技能级 model 覆盖（prompt 型命令 command.model，CC :917）
        if (slashModelOverride != null) {
            log.info("[slash] 技能级 model 覆盖: {} → {}（CC processSlashCommand.tsx:917）",
                modelName, slashModelOverride);
            modelName = slashModelOverride;
        }
        log.info("MODEL → 已解析 model 来源: request/session/settings/default, present={}",
            modelName != null && !modelName.isBlank());
        // [F4] 降级模型：请求体 fallbackModel 优先，空则回落 settings.fallbackModelName（前端设置页可配）
        String fallbackModel = resolveEffectiveFallbackModel(modelName, req != null ? req.fallbackModel() : null);

        // [streamTopic-session-level] 会话级单 topic：消息归属走事件字段，topic 不再编码消息 id
        String streamTopic = streamTopic(sessionId);

        // 1) session.status=thinking
        sendAndLog(wsTemplate, streamTopic,
            SessionStatusEvent.of(sessionId, userMessageId, "thinking"),
            "status=thinking");

        // 2) cancel task 注册（[queue-first B1] 删 previous.cancel —— 对齐 CC 不再打断旧 turn；
        //   inProgress.put 保留，供 cancelSession 定位在飞 turn；用户主动 /cancel 仍走 task.cancel）
        ChatTask task = new ChatTask(sessionId, userMessageId,
            "msg-pending-" + UUID.randomUUID().toString().substring(0, 8));
        inProgress.put(sessionId, task);

        // [产物轮内监看 · 2026-11-03] 本轮开始 → 每 2s 扫一次交付物目录。
        //   WHY：提示词允许「技能要求固定位置时生成后复制」，而 cp/脚本复制**不经任何写盘钩子**
        //   ⇒ 否则只能等轮末抽取，而前端自动展开的门控是「本轮仍在跑」⇒ 永不重叠（用户实测）。
        //   ⛔ 只覆盖「本轮执行中」：自动展开只在这段时间有意义，轮末的产物卡由用户自己点。
        if (sessionArtifactService != null) {
            // ⭐ 带上本轮 userMessageId：轮内扫描发现的产物一律归属到这条用户消息
            //   （B 方案「一轮一行」—— 同一文件在多轮被改 = 多行，历史轮次不会凭空少东西）。
            //   ⚠️ 用 userMessageId 而不是 assistantMessageId：前者是 processUserMessage 的入参，
            //   轮内监看 / 轮末 / 工具 hook 三处都拿得到；后者要等 loop 内部生成。
            sessionArtifactService.startTurnWatch(sessionId, userMessageId);
        }

        // 3) 解析 provider
        ProviderConfig config;
        String providerType;
        try {
            config = buildConfigForModel(modelName);
            providerType = providerTypeForModel(modelName);
        } catch (Exception e) {
            log.warn("Provider resolve failed → fallback mock: {}", e.toString());
            config = ProviderConfig.empty();
            providerType = "openai_compatible";
        }
        LlmProvider provider = llmProviderFactory.getProvider(config, providerType);
        log.info("PROVIDER → type={} baseUrl={}", provider.type(),
            config == null ? "(mock)" : abbreviate(config.baseUrl(), 60));

        // 4) 调 LlmAgentLoop
        AgentState state = null;
        // [mid-turn-align] loop 实例在 try 前声明：error 分支（run() 抛异常时 state 赋值未完成、恒 null）
        //   经 loop.injectedQueuedMessages() 逃生门重新 enqueue 回队列（见 error 分支）。
        LlmAgentLoop loop = null;
        try {
            // Phase 6·s02.6: 注入 wsTemplate + session + userMessageId,
            //   让 LlmAgentLoop 在 OpenAiSdkProvider 解析 chunk 时**立即推 STOMP** (真流式).
            loop = loopProvider.getObject();
            loop.setStreamContext(wsTemplate, sessionId, userMessageId);
            // [C1 收口] 本 run 是**交互式前台用户回合** ⇒ 唯一有资格消费队长 inbox 的 run：
            //   置位后 doRun 回灌的 teamContext 才会被 maybeInjectTeammateMailbox 消费并标已读。
            //   非交互 run（CronIdleExecutor 空闲代跑 / MainSessionBackgroundService 后台任务）不置位
            //   ⇒ 不会抢先 markRead 吃掉队员消息（判据 = per-run 显式值，非 sysprop/ThreadLocal）。
            loop.setTeammateInboxConsumer(true);
            // [non-interactive 2026-11-20] 本入口 = 普通交互（Web 会话 + WS 流），显式置 false：
            //   结构化输出注入门（jsonSchema 且 非交互/后台）据此不注入 —— 交互式带 json-schema
            //   属 CC 的「静默忽略」，模型看不到工具，也就不存在「可见不可调用」。
            loop.setNonInteractiveSession(false);
            // STREAM-P1-FIX: 真实注入 token budget / query config
            //   不再是 setXxx 死代码 - 实际进 LlmAgentLoop.run() 的 loop() 内每轮 check
            if (tokenBudgetChecker != null) loop.setTokenBudgetChecker(tokenBudgetChecker);
            if (queryConfig != null) loop.setQueryConfig(queryConfig);
            // FIX-R2-1 + FIX-R12-1: 真实注入 memory / recovery 依赖
            if (memoryStorage != null) loop.setMemoryStorage(memoryStorage);
            if (memoryPrefetcher != null) loop.setMemoryPrefetcher(memoryPrefetcher);
            if (claudemdEngine != null) loop.setClaudemdEngine(claudemdEngine);
            if (maxTokensHandler != null) loop.setMaxTokensHandler(maxTokensHandler);
            if (transientErrorHandler != null) loop.setTransientErrorHandler(transientErrorHandler);
            log.info("AGENT stream wired: budget={} config={} mem={} memPref={} maxTok={} transient={}",
                tokenBudgetChecker != null, queryConfig != null,
                memoryStorage != null, memoryPrefetcher != null,
                maxTokensHandler != null, transientErrorHandler != null);
            String userPrompt = req != null ? req.content() : null;
            if (userPrompt == null || userPrompt.isBlank()) {
                // [纯附件消息] 有附件时**不得**回落到上一轮用户文本：RunRequest 紧凑构造器拒绝空白
                //   userPrompt，而回落历史会让模型把上一轮的话当成这一轮的 prompt（重复回答）。
                //   给一个最小占位满足构造器；附件内容由 image/pdf block 与 file 类合成 Read 消息注入。
                boolean hasAttachments = req != null && req.attachments() != null && !req.attachments().isEmpty();
                userPrompt = hasAttachments
                    ? "[附件]"
                    : lastUserContent(loadRecentHistory(sessionId, HISTORY_LIMIT));
            }
            // [Phase3 @引用文件] 从 content 里的 @token（@path / @"path with space" · 用户 @ 提及字面）解析
            //   绑定项目内相对路径 → 读全文拼进本轮 user 文本（对齐 CC @file 上下文注入；
            //   越界/缺失/超限 skip + warn fail loud，不阻断发送；@token 原文已含在 content 里，气泡展示/落库不变）
            userPrompt = appendReferencedFiles(userPrompt, sessionId);
            log.info("AGENT start: prompt={}chars tools={}",
                userPrompt == null ? 0 : userPrompt.length(),
                toolRegistry == null ? 0 : toolRegistry.all().size());
            // [attachments-v2 Step2] 单次请求附件上限 50（对齐前端契约；防超大请求体）
            if (req != null && req.attachments() != null
                    && req.attachments().size() > MAX_ATTACHMENTS_PER_REQUEST) {
                throw new ValidationException("一次最多发送 " + MAX_ATTACHMENTS_PER_REQUEST + " 个附件");
            }
            // [A1 · attachment-multimodal] 消费请求附件：contentId → ImageAttachmentStore
            //   读缓存补全 base64/mediaType（直传 base64 原样保留），组装可消费附件列表透传 LlmAgentLoop。
            List<AttachmentRequest> attachments = resolveAttachments(sessionId,
                req != null ? req.attachments() : null);
            // [A5 · 限额闸门] 媒体限额校验：5MB base64 硬校验（超限压缩，失败拒绝）+ 100 项/请求裁剪（保最新）
            //   对齐 CC apiLimits.ts:19/94 + imageValidation.ts:90-102 + claude.ts:956 stripExcessMediaItems。
            //   校验入口：ChatService 消费附件处（A1 resolveAttachments 补全 base64 后、透传 LlmAgentLoop 前）。
            attachments = MediaLimitGuard.guard(attachments);
            // [附件双模式 · 统一附件表 contentId] 回写 user_attachments：resolveAttachments 已把 path/upload
            //   大文件附件注册附件表并分配 contentId（createUserMessage 落库时 path 附件 contentId 未知 →
            //   当时快照 contentId=null）→ 此处把<b>已解析附件快照（含新 contentId）</b>全量覆盖回写
            //   user_attachments（对齐 updateUserImagePasteIds 回写范式：消息本体已由 controller createUserMessage
            //   落库，本回写仅 UPDATE user_attachments 列）。≤5MB base64 图无 contentId 保持 null（imagePasteIds
            //   链路不变）；url 为出站投影不落库。messageService 为 @Autowired(required=false) 必须判 null。
            if (messageService != null && !attachments.isEmpty()) {
                try {
                    messageService.updateUserAttachments(userMessageId, userAttachmentSnapshotOf(attachments));
                } catch (Exception e) {
                    log.warn("[attachments] 回写 user 消息 user_attachments 失败: userMessageId={} err={}",
                        userMessageId, e.toString());
                }
            }
            // [ER-IMP-02 · R-TOK] 主线程 agentId 传 null 对齐 CC 主线程语义：
            // CC query.ts:1311 checkTokenBudget(budgetTracker!, toolUseContext.agentId, ...)
            // 主线程 toolUseContext.agentId=undefined（query.ts:342 if (!toolUseContext.agentId)
            // 主线程专属 gate）→ 走续跑逻辑；恒传 sessionUuid 会使 checkTokenBudget 首行
            // if (agentId || ...) 命中 → 主线程首迭代 StopDecision → MAX_OUTPUT_TOKENS break。
            // 主会话（agentId==null）注册 gate（LlmAgentLoop:1556 sessionAgentStateRegistry）、
            // tool_use_summary（:3655-3661 gate agentId==null）、skill dedup agentKey
            // （:2482 主线程 agentKey=""）随之激活 —— 均为 CC 对齐休眠路径。
            // [session-id-short] sessionId 已 short 直传 RunRequest.session（不再 parseSessionUuid）
            // [V44] 有效初始权限模式 = per-call ?? 会话 override（session.permission_mode 列）：
            //   per-call（HTTP 请求体 SendMessageRequest.permissionMode）恒胜会话 override；两者共享
            //   CLI 槽（resolver 链第 2 优先级，恒胜 settings 槽）——实现「会话初始化传 permissionModeCli」。
            String perCallPermissionMode = req != null ? req.permissionMode() : null;
            String effectivePermissionMode =
                resolveEffectivePermissionMode(session, perCallPermissionMode);
            if (log.isInfoEnabled()) {
                log.info("PERMISSION MODE → 有效初始权限模式: per-call={} session.override={} → effective={}"
                        + "（per-call 恒胜会话 override；null 回落全局 settings/permissions.defaultMode）",
                    perCallPermissionMode, session.getPermissionMode(), effectivePermissionMode);
            }
            // [sendmessage-cross-session · B] 主会话首次成功初始化/恢复 → 登记 live endpoint。
            //   create ≠ live：只在真正起轮（会话行已取到、权限模式已解析）时 register，不从 DB 历史预热；
            //   重复调用只在「尚未登记」时生效（每会话一个 epoch），回合结束不注销（空闲仍可被投递）。
            // [peer-mode-parity] 注册表里的模式必须是「最终有效模式」（含 settings 回退），
            //   否则入站 auto 的模式类判定会与发送方 attest 不一致（E2E 缺陷 1）。
            ensurePeerEndpointRegistered(sessionId, session,
                resolvePeerPermissionMode(session, perCallPermissionMode));
            // [peer-heartbeat] 本轮开始 → 刷新 endpoint 最近活动时间（ListAgents 排序/展示依据）。
            //   带当前代次；未登记/代次不符 → no-op（不复活已注销端点），失败只记日志不阻断起轮。
            heartbeatPeerEndpoint(sessionId);
            // [实时落库 2026-09-03] run 前武装实时落库 SPI：装配了落库能力（messageService != null）才
            //   武装（非 Spring 单测不武装 → loop mock 不消费 enabler，零行为变化）。doRun 历史注入完成、
            //   prePersistedMessageIds 已登记后回调 → armRealTimePersist setAppendListener，其后每条
            //   新 append（=消息完整产出）即实时落 DB（对齐 CC recordTranscript）。传该轮 userMessageId
            //   作 DB user_message_id 归属根（对齐原 replayAndPersist lastUserMessageId 初值语义）。
            final java.util.function.Consumer<AgentState> persistEnabler = (messageService != null)
                ? (state2 -> armRealTimePersist(state2, sessionId, streamTopic, wsTemplate, userMessageId))
                : null;
            final boolean canReconcileOrphan = orphanTeammateRecoveryService != null
                && NotificationQueue.canonicalOwnerSessionKey(sessionId) != null;
            final boolean hasSessionCloseGuard = notificationQueue != null
                && NotificationQueue.canonicalOwnerSessionKey(sessionId) != null;
            if (persistEnabler != null || canReconcileOrphan || hasSessionCloseGuard) {
                loop.setPostHistoryPersistEnabler(state2 -> {
                    if (state2.cancelled()) {
                        return;
                    }
                    if (notificationQueue != null
                            && notificationQueue.isSessionClosedForTaskNotifications(sessionId)) {
                        log.warn("[ChatService] 会话在首轮历史装载后已关闭，立即中止主循环并阻断 Provider 调用: session={}",
                            sessionId);
                        state2.abortStream("session-deleted");
                        return;
                    }
                    if (persistEnabler != null) {
                        persistEnabler.accept(state2);
                    }
                    if (!state2.cancelled() && canReconcileOrphan) {
                        orphanTeammateRecoveryService.reconcileSessionOnce(sessionId);
                    }
                });
            }
            try {
                state = loop.run(RunRequest.session(
                    userPrompt, sessionId, null, config, modelName, null,
                    req != null ? req.appendSystemPrompt() : null,   // [RES-SP31] 接线：HTTP 请求体追加指令
                    fallbackModel,                                     // [DEC-RV-02 · FIX-16] per-call 降级模型（请求体 → settings.fallbackModelName → RunRequest.fallbackModel → QueryParams → RetryOptions）
                    effectivePermissionMode,                           // [V44] 有效初始权限模式（per-call ?? 会话 override → RunRequest.permissionModeCli → InitialPermissionModeResolver.Input CLI 槽）
                    req != null && Boolean.TRUE.equals(req.dangerouslySkipPermissions()), // [RV-11 · REV-FIX-2] dangerouslySkip（HTTP 请求体 → RunRequest.dangerouslySkipPermissions）
                    taskBudgetOf(),                                  // [IMP2-10 · MISS-2] taskBudget 生产注入（OD-13: 配置→默认值）
                    req != null ? req.jsonSchema() : null,           // [IMP-HR-08 · OPD-WF6-01-06-?-3] 主循环 structured output jsonSchema 透传（HTTP 请求体 → RunRequest.jsonSchema → LlmAgentLoop 注册 enforcement）
                    attachments)                                     // [A1 · attachment-multimodal] 附件列表透传（image content block / 多模态工具路由）
                    // [request-extras 批 1] 请求级通用透传（HTTP 请求体 → RunRequest.requestExtras → base TUC → per-turn TUC → 工具）。
                    //   [app-selection] 本轮 selectedApps 并入同一 map（工具层 allowlist + 尾部通知同源读取）。
                    .withRequestExtras(withSelectedApps(
                        req != null ? req.requestExtras() : null,
                        req != null ? req.selectedApps() : null)));
            } finally {
                // 会话若已关闭并经 postHistoryPersistEnabler 中止主循环，顺带清扫 doRun 在 top-of-loop 中止前入队的残留 turn-0 prompt
                if (notificationQueue != null
                        && notificationQueue.isSessionClosedForTaskNotifications(sessionId)) {
                    notificationQueue.dequeueAllMatching(cmd ->
                        NotificationQueue.matchesOwnerSession(cmd.sessionId(), sessionId));
                }
            }
        } catch (Throwable e) {
            // [catch-throwable] 原 catch (Exception)：任务体抛 Error（OOM/StackOverflow/NoClassDefFound…）
            //   会整条漏出去 —— 既不推 message.error 也不推 status=idle ⇒ 前端停止键永驻、
            //   该会话之后再也发不出消息（用户实测「结束后后端没有访问了，前端还是停止」）。
            //   InterruptedException 的取消语义保持不变（下方 errorCode 判定）。
            log.error("AGENT failed: model={}", modelName, e);
            // [实时落库 2026-09-03] error 分支删除 reenqueueInjectedQueuedMessages（对齐 CC
            //   messageQueueManager.ts：无 requeue API，消费即移除；query 崩溃已消费命令不自动回队）。
            //   已注入命令若已 append 已实时落库留痕（DB + 前端气泡）；未注入仍在队列由 CronIdleExecutor
            //   自然消费——规则十二显式失败：不再静默重放。
            String errorCode = (e instanceof InterruptedException) ? "cancelled" : "llm_error";
            // [err-readable] 用户可见文案走 ApiErrors 翻译（额度不足/限流/过载/鉴权/连接…），
            //   原始串作括号补充；未识别类型才原样透出（不编造原因）。
            String errorMsg = com.nexusai.application.agent.api.ApiErrors.userFacingErrorMessage(e);
            // [reflect-blocker] 终态事件同源（error 分支）：run() 抛异常 → state 恒 null（赋值未完成），
            //   无法经 state 取末条 assistant id；sessionAgentStateRegistry 持当前轮在飞 state
            //   （LlmAgentLoop:2013-2017 run() 流式开始前注册），currentAssistantMessageId() =
            //   prepareAssistantMessageId() 结果（LlmAgentLoop:4209），正是流式 chunk 事件同源 id →
            //   优先取在飞 id，回落 task 占位（罕见：run() 在注册前即抛的 setup 失败仍幽灵气泡，可接受）。
            String realErrorAssistantId = task.assistantMessageId;
            if (sessionAgentStateRegistry != null) {
                AgentState inFlight = sessionAgentStateRegistry.get(sessionId);
                String inFlightId = inFlight != null ? inFlight.currentAssistantMessageId() : null;
                if (inFlightId != null) {
                    realErrorAssistantId = inFlightId;
                }
            }
            if (log.isDebugEnabled()) {
                log.debug("ChatService: error 分支终态事件 assistantId 同源解析 real={} placeholder={} source={}",
                    realErrorAssistantId, task.assistantMessageId,
                    realErrorAssistantId.equals(task.assistantMessageId) ? "task-placeholder" : "registry-inflight");
            }
            // [C6 · 停止键可见性] 同族缺口（本批审计发现的第三处）：error 事件推送本身也可能抛
            //   （convertAndSend 走 broker）→ 若把 idle 写在它之后，error 推送一炸就跳过 idle ⇒
            //   前端 serverRunning 永久 true（停止键永不消失）。与成功路径同款：idle + inProgress.remove
            //   进 finally，保证「run 收口必推 idle」在三条终态分支（成功 / cancel / error）上一致。
            try {
                sendAndLog(wsTemplate, streamTopic,
                    MessageErrorEvent.of(sessionId, effectiveEventUserMessageId(state, userMessageId), realErrorAssistantId,
                        errorCode, errorMsg),
                    "error code=" + errorCode + " msg=" + abbreviate(errorMsg, 200));
            } finally {
                sendAndLog(wsTemplate, streamTopic,
                    SessionStatusEvent.of(sessionId, effectiveEventUserMessageId(state, userMessageId), "idle"),
                    "status=idle (after error)");
                inProgress.remove(sessionId, task);
                // [peer-heartbeat] 失败轮同样算「本轮结束」→ 刷新活动时间（带当前代次，no-op 安全）。
                heartbeatPeerEndpoint(sessionId);
            }
            return;
        }

        // [reflect-blocker] 终态事件同源改造：流式 chunk/tool_call 携带真实 turnAssistantId 建气泡
        //   （LlmAgentLoop:4741 chunk / :4841 tool_call），message.complete/cancelled/replay_error
        //   必须同源——否则前端 assistantGroups.get(占位)=undefined 静默 no-op（气泡永不 locked、
        //   streaming 光标不停）、message.error 走 assistantGroupFor(占位) 建幽灵气泡。
        //   ChatTask.assistantMessageId 是 final 占位（构造 'msg-pending-xxx' 后不可改，ChatTask:1568
        //   final 字段）→ 不能用 task 变异，改用局部变量：末条 assistant 真实 id（=turnAssistantId，
        //   lastAssistantMessage 末向前扫描，:869）优先，无 assistant（取消过早未产出）回落占位。
        //   与 replayAndPersist final 落库同源契约（LlmAgentLoop:6055-6058 三处同源）。
        ChatMessageDto lastAsst = lastAssistantMessage(state);
        String realAssistantId = (lastAsst != null && lastAsst.id() != null)
            ? lastAsst.id() : task.assistantMessageId;
        if (log.isDebugEnabled()) {
            log.debug("ChatService: 终态事件 assistantId 同源解析 real={} placeholder={} source={}",
                realAssistantId, task.assistantMessageId,
                (lastAsst != null && lastAsst.id() != null) ? "lastAssistantMessage" : "task-placeholder");
        }

        // ── [C6 · 停止键可见性] run 已返回 ⇒ 收口段整体包 try/finally（idle 必达）─────────────────
        // WHY：run 返回后的每一步都可能抛 —— 孤儿工具补写（repairOrphanToolResults → appendListener 落库）、
        //   publishCompleteEvent 的上下文快照装配 + STOMP 推送、costTracker.saveCurrentSessionCosts 的
        //   DB 读-改-写（sessionMapper.selectOneById + update，两处均无 try）。而这段末尾的 status=idle 是
        //   前端「停止键」**唯一的解除信号**（前端 serverRunning[sid] 只能靠它翻回 false）。
        //   任一步抛出把 idle 吞掉，前端就永久停在「运行中」：停止键永不消失 + Esc 永走停止分支 +
        //   对话操作弹窗永久打不开，直到 F5 / 切会话 / 重连（只有那三条路会走 GET /running 重建）。
        //   故 idle + inProgress.remove 进 finally：**真源在服务端 ⇒ 由服务端保证这条必达**，不把
        //   「STOMP 事件必达」当前提假定。
        //   ⛔ 不要把 idle 挪回 try 内 —— 挪回去正是本批修的缺口（costTracker 一抛即跳过它）。
        //   ⛔ cancel 分支的 return 也在 try 内：idle 同样由 finally 出，日志后缀经 idleWhy 保留原貌。
        String finalContent = state.lastAssistant() == null ? "" : state.lastAssistant();
        String idleWhy = "status=idle";
        try {
            // [实时落库 2026-09-03] run() 返回后收口：解除 appendListener（防泄漏/下轮误触发）+ queued-user
            //   幂等兜底（listener 单条漏落或 mock loop 未武装时，existsById 判重补落）。原 replayAndPersist
            //   批量已删——消息已实时落库，此处不再遍历 state.rawMessages()。
            if (state != null) {
                // [Fix2 2026-09-09 · 对齐 CC yieldMissingToolResultBlocks / getRemainingResults 收尾]
                //   非 NORMAL 终态(用户停止 ABORTED / STREAM_ERROR / MAX_TURNS 等)时，为"有 tool_use 但
                //   无对应 tool_result"的孤儿工具补 synthetic is_error（content 以 "Error" 开头 → 落库 isError=true）
                //   ——此刻 appendListener 仍武装，append 即持久化补写 DB tool_call.result + STOMP 推 tool_result，
                //   根治"被取消/中断的工具卡永久执行中"(历史 F5 复现)。正常 NORMAL 收尾工具必已由执行器补结果，跳过。
                if (state.exitReason() != AgentState.ExitReason.NORMAL) {
                    repairOrphanToolResults(state, sessionId);
                }
                state.clearAppendListener();
                // [SM/compact 对齐 CC] 同步解除压缩落库监听（防陈旧 PersistCtx/sessionId 泄漏到下轮）
                state.clearCompactPersistListener();
                persistInjectedQueuedMessages(state, sessionId);
            }

            // 5) cancel 检查
            if (task.cancel.get()) {
                log.info("AGENT cancelled by user");
                // [mid-turn-align] cancel 分支 queued-user 已由上方收口 persistInjectedQueuedMessages
                //   幂等补落（run 返回后即执行，先于本 cancel 检查），此处不再重复调用。
                sendAndLog(wsTemplate, streamTopic,
                    MessageCancelledEvent.of(sessionId, effectiveEventUserMessageId(state, userMessageId), realAssistantId),
                    "cancelled");
                // idle 由下方 finally 统一推（事件内容不变，仅日志后缀保留「cancelled」原貌）
                idleWhy = "status=idle (cancelled)";
                return;
            }

            log.info("AGENT done: turns={} exit={} totalChars={}",
                state.turnCount(), state.exitReason(),
                state.rawMessages().stream().mapToInt(m -> m.content() == null ? 0 : m.content().length()).sum());

            // 6) 消息已实时落库（appendListener → persistAppendedMessage，run 全程逐条落），无 run 末批量。
            //   原 replayAndPersist 已删：本处仅收口（clearAppendListener + persistInjectedQueuedMessages
            //   幂等兜底）已在上方执行。queued-user 原位顺序 = append 即落（对齐 CC messages.ts:3782 消费时落库）。

            // 7) message.complete · [V-TOK 实施] 照抄 CC result 事件结构（真实 usage/cost/上下文，
            //    替代 mock 42）——usage = 末条 assistant 的 provider usage；total_cost_usd/modelUsage =
            //    state 会话累计（LlmAgentLoop 每轮累加）；上下文三字段常驻每轮推（对齐 CC StatusLine）。
            //   [cron-complete] 装配提取到 publishCompleteEvent（cron 触发链路复用，单点防漂移）
            publishCompleteEvent(sessionId, userMessageId, state, streamTopic, wsTemplate,
                turnStartMs, realAssistantId);

            // 7.1) [V-TOK 实施] 会话累计持久化 save（写 sessions 表 total_cost_yuan + model_usage_json，
            //     跨 turn 权威；restore 在 LlmAgentLoop 会话启动时做 —— save/restore 分属两处各一）。
            if (costTracker != null) {
                costTracker.saveCurrentSessionCosts(sessionId, state);
            }
        } finally {
            // 8) status=idle —— 收口必达点（WHY 见上方）。异常仍向上抛（fail loud，不吞），只是先推完 idle：
            //    前端据此把该会话 serverRunning 翻回 false → 停止键消失。
            sendAndLog(wsTemplate, streamTopic,
                SessionStatusEvent.of(sessionId, effectiveEventUserMessageId(state, userMessageId), "idle"),
                idleWhy);
            inProgress.remove(sessionId, task);
            // [peer-heartbeat] 本轮结束 → 刷新 endpoint 最近活动时间（本轮开始时已刷一次；
            //   结束再刷一次让「最近活动」覆盖整轮耗时）。代次不符/已注销 → no-op，失败只记日志。
            heartbeatPeerEndpoint(sessionId);
            // [产物轮内监看] 与 startTurnWatch 成对收口 —— 否则定时任务跨轮常驻，
            //   已结束的轮仍会继续自动展开产物面板。
            if (sessionArtifactService != null) {
                sessionArtifactService.stopTurnWatch(sessionId);
            }
        }

        // 9) 标题第二次总结：用本轮完整会话内容刷新（覆盖第一次的「首条提问摘要」）并置
        //   titleExplicit=2 停闸（不每轮刷）；/rename 的 explicit=1 仍不覆盖。失败不影响对话。
        refreshTitleAfterTurn(sessionId, userMessageId, finalContent, wsTemplate);

        // 9.1) [artifact-extract] 产物/来源抽取：fire-and-forget，与本轮收尾彻底解耦
        //   （已在 finally / status=idle 之后，⛔ 不阻塞任何出站事件）。服务内部自带防抖 +
        //   全流程 try/catch，失败只 WARN —— 对话永远不会因它失败或变慢。
        if (sessionArtifactService != null) {
            // 归属用「本轮最终生效的 userMessageId」（排队消费后 state 可能换过 id）
            sessionArtifactService.scheduleExtract(sessionId,
                effectiveEventUserMessageId(state, userMessageId));
        }

        log.info("DONE: turns={} exit={}", state.turnCount(), state.exitReason());
    }

    /**
     * 本轮 complete 事件推送（会话级单 topic）· [cron-complete 修复] public 化供 cron 触发链路
     * （CronIdleExecutor.runOneAgentLoop）复用 —— 对齐正常 turn 收口（前端 finalize cron 块，
     * 根治 cron 块无 complete 残留 streams 被后续用户 turn 混收口倒挂）。
     *
     * <p>装配逻辑原为 {@code processUserMessage} 内联（照抄 CC result 事件结构，V-TOK 实施），
     * 提取单点防两处漂移。字段契约见 {@link MessageCompleteEvent}。
     *
     * @param realAssistantId 末条 assistant 真实 id（=turnAssistantId，前端块 id 同源）；null 回落
     *                        {@code lastAssistantMessage(state).id()}（cron 场景无 task 占位）
     */
    public void publishCompleteEvent(String sessionId, String userMessageId,
                                     com.nexusai.application.agent.AgentState state,
                                     String streamTopic,
                                     org.springframework.messaging.simp.SimpMessagingTemplate wsTemplate,
                                     long turnStartMs, String realAssistantId) {
        // [CC 对齐 2026-11-16] 失败轮不得回退到历史 assistant 文本。
        //   CC 的 error_during_execution result 是 zeroed 的（内容清零、错误只走 errors[]）；
        //   本方法原来取「messages 里最后一条 assistant」—— 本轮成功时它就是本轮答案，
        //   但本轮失败时列表里没有新的，于是取到**上一轮**的回答并当本轮结果发出（真机复现：
        //   12:15 失败轮的 complete 内容是 12:08 那轮的答案）。故按 CC 口径：本轮有错误 ⇒ 内容为空。
        boolean turnFailed = state.lastError() != null && !state.lastError().isBlank();
        String finalContent = turnFailed || state.lastAssistant() == null ? "" : state.lastAssistant();
        // [bugfix] 前端收口消息思考丢失：reasoning 由 null 改为末条 assistant 的真实 reasoning
        //   （对齐 replayAndPersist finalReasoning 捕获语义，:432 finalReasoning = m.reasoning()）
        //   ⚠️ 与 finalContent 同一口径：失败轮同样不得回退到上一轮的 reasoning。
        String finalReasoning = turnFailed ? null : lastAssistantReasoning(state);
        // [usage-push] complete.usage 口径从末条单条改为本轮累计 totalUsage（对齐 CC result.usage =
        //   query 级累计 totalUsage，QueryEngine.ts:790-816/:861）——run 级累计由 LlmAgentLoop 3 处
        //   withUsage append 后 publishMessageUsage → state.accumulateRunUsage 累加。无任何 assistant
        //   消息带 usage 时 runUsage() = 全零哨兵（AgentState 每 run 新建自动清零），仍发 usage 对象
        //   （与 MessageUsageDto.from 恒非 null + @JsonInclude(NON_NULL) 形状一致）。
        AgentUsage completeUsage = state.runUsage();
        // 块 3 投影：真实 input/output tokens（本轮累计；runUsage() 恒非 null → 恒发）
        Integer completeInputTokens = (int) completeUsage.inputTokens();
        Integer completeOutputTokens = (int) completeUsage.outputTokens();
        // [P3-c] 上下文快照 usage 源 = 末条带 usage 的 assistant 消息（= 最后一轮 API 调用的 prompt
        //   大小 = 当前上下文）· 对齐 CC getCurrentUsage（tokens.ts:150-177 倒序取最后一条带 usage
        //   的消息）。⚠️ 不再传 runUsage()：它是本 run <b>每条</b> assistant usage 的累加（N 次 API
        //   调用 prompt 之和），多轮工具 turn 会 ≈N 倍虚高；而重拉补算
        //   （MessageService.applyContextSnapshotToLastAssistant）本就是单条口径 → 前端 F5 前后跳变。
        //   runUsage() 保留给 complete.usage（CC result.usage = query 级累计，QueryEngine.ts:790-816）。
        AgentUsage contextUsage = lastAssistantUsage(state);
        // 上下文快照（对齐 CC context.ts:118-144）：单点化收口到 ContextUsageCalculator.snapshot
        //   —— window = 模型 max_context_tokens（回落 1M）+ used 协议分派 + percentLeft clamp 0。
        //   [usage-push] 与 message.usage 事件（LlmAgentLoop.publishMessageUsage）共用同一快照单点，
        //   防 ChatService/MessageService 式公式漂移重演（见 ContextUsageCalculator 类 javadoc）。
        String completeModel = state.currentModel();
        ContextUsageCalculator.Snapshot completeSnapshot =
            ContextUsageCalculator.snapshot(modelMapper, providerMapper, completeModel, contextUsage);
        long completeContextWindow = completeSnapshot.contextWindow();
        long completeContextUsed = completeSnapshot.contextTokensUsed();
        Integer completePercentLeft = completeSnapshot.percentLeft();
        long completeDurationMs = System.currentTimeMillis() - turnStartMs;
        // [B7-R9] decode_ms 装配：从末条 assistant 消息读 LlmAgentLoop firstTokenMs 打点结果
        Long completeDecodeMs = lastAssistantDecodeMs(state);
        // [cron-complete] realAssistantId null 回落末条 assistant 真实 id（cron 场景无 task 占位）
        String resolvedAssistantId = realAssistantId;
        if (resolvedAssistantId == null) {
            ChatMessageDto lastAsst = lastAssistantMessage(state);
            if (lastAsst != null && lastAsst.id() != null) resolvedAssistantId = lastAsst.id();
        }
        // [sm-boundary-reload] turn 级压缩标记：读+清一次（consume 恰好一次，语义见 AgentState.turnCompacted）
        //   —— true = 本 turn 有压缩结果落库成功 → 前端收尾后重拉尾页补「已压缩」分割线（对账层；
        //   即时层 = compactPersistListener 同点推的 message.insert boundary 行）。
        boolean turnCompacted = state.consumeTurnCompacted();
        // [cache-savings] 会话累计缓存命中率 · 口径单点 = CacheHitRate.ofModels（逐模型桶按该桶
        //   自己的模型名判定 anthropic，分子分母分别加总后一次相除）——⛔ 不用单条消息 usage 冒充
        //   累计值；分母合计 0 / 无桶 → null（NON_NULL 省略，前端按「不显示」处理）。
        Double completeCacheHitRate = com.nexusai.application.agent.cost.CacheHitRate.ofModels(
            state.sessionModelUsage(), modelMapper, providerMapper);
        // [cache-savings] 会话累计总 token = input + output（不含 cache，与前端 useChatSocket 既有语义一致）。
        long completeTotalTokens = state.sessionInputTokens() + state.sessionOutputTokens();
        sendAndLog(wsTemplate, streamTopic,
            // [merge] 保留 effectiveEventUserMessageId（排队 flow userMessageId 双通道一致）+ V-TOK 真实 usage 装配
            new MessageCompleteEvent(sessionId, effectiveEventUserMessageId(state, userMessageId), resolvedAssistantId,
                finalContent, finalReasoning, state.finishReason(),
                completeInputTokens, completeOutputTokens,
                lastAssistantReasoningDurationMs(state),
                MessageUsageDto.from(completeUsage, completeDecodeMs),
                state.sessionCostYuan(),
                state.sessionModelUsage(),
                completeDurationMs,
                state.turnCount(),
                completeContextWindow, completeContextUsed, completePercentLeft,
                turnCompacted, completeCacheHitRate, completeTotalTokens),
            "complete finishReason=" + state.finishReason()
                + " content=" + abbreviate(finalContent, 80)
                + " reasoningLen=" + (finalReasoning == null ? 0 : finalReasoning.length()));
    }

    /**
     * 后台落库 user 消息推送 · [cron-complete 修复] cron 触发链路（CronIdleExecutor.executeQueuedInput）
     * 落库 user 消息后调用。
     *
     * <p>对齐前端 {@code PushedUserMessageEvent} 契约（nexusai types.ts:822-827）：isMeta=true 前端
     * appendMetaUser 占位不显示，但建立 flow 锚点。WHY（cron 消息顺序倒挂修复）：cron user prompt 只
     * 落库不推前端 → 前端 messages 缺锚点 → 该轮 assistant 流式块按 flowKey=userMessageId 找不到
     * 锚点插入末尾 → 顺序倒挂；推 message.user 建立锚点后，complete 收口时 cron 块插入正确位置。
     *
     * @param userMessageId cron user 消息 id（=落库后真实 id，uuid=null 时 createQueuedUserMessage 兜底生成）
     */
    public void publishUserMessageEvent(String sessionId, String userMessageId, String content,
                                        boolean isMeta, String streamTopic,
                                        org.springframework.messaging.simp.SimpMessagingTemplate wsTemplate) {
        sendAndLog(wsTemplate, streamTopic,
            new MessageUserEvent(sessionId, userMessageId, userMessageId, content, isMeta),
            "message.user id=" + abbreviate(userMessageId, 16)
                + " isMeta=" + isMeta
                + " content=" + abbreviate(content, 80));
    }

    /**
     * [usermessageid 双通道 2026-08-25] 终态事件（complete/cancel/error）userMessageId 用消息链推导：
     * {@code state.lastUserMessageId() ?? turn userMessageId}，与 chunk 每轮推导同源（对齐 CC
     * parentUuid 链）——排队注入后 = 排队 uuid，否则 = 本轮 user。state 为 null（run 抛异常的 error
     * 分支）回落 turn userMessageId。调用点跨 try/catch 及 try 外分支，故用方法而非 try 内局部变量。
     */
    private String effectiveEventUserMessageId(com.nexusai.application.agent.AgentState state, String userMessageId) {
        if (state != null) {
            String last = state.lastUserMessageId();
            if (last != null) {
                return last;
            }
        }
        return userMessageId;
    }

    // ─────────────────────────── STOMP 推送统一入口 ───────────────────────────

    /**
     * 统一 STOMP 推送 + 日志。summary 是给人 + AI 看的简短描述。
     *
     * <p><b>wsTemplate null 守卫</b>（2026-08-25）：非 Spring 单测或 headless 未注入 wsTemplate 时跳过
     * 推送（实时落库仅写 DB），不 NPE。生产主链路 wsTemplate 恒非 null，行为不变。
     */
    private void sendAndLog(SimpMessagingTemplate ws, String topic,
                            StreamEvent evt, String summary) {
        if (ws == null) {
            if (log.isDebugEnabled()) {
                log.debug("wsTemplate 未注入，跳过 STOMP 推送（仅落库）: type={} {}", evt.getType(), summary);
            }
            return;
        }
        com.nexusai.eventbus.ws.StreamEventSeq.send(ws, topic, evt);
        log.info("STOMP → type={} {}", evt.getType(), summary);
    }

    // ─────────────────────────── runStream 入口（CC query.ts AsyncGenerator 语义） ───────────────────────────
    /**
     * 流式入口（演示用）· 对齐 CC query.ts:219 {@code async function* query(params)}.
     *
     * <p>与 {@link #processUserMessage} 主流程平行：{@code processUserMessage} 用
     * {@link LlmAgentLoop#run(RunRequest)} 拿终态 AgentState（实时落库由 appendListener 完成）；
     * 本方法用 {@link LlmAgentLoop#runStream(RunRequest)} 拿事件流
     * ({@link AgentEvent.TurnStarted} / {@link AgentEvent.TurnCompleted} /
     * {@link AgentEvent.Terminal}), 模拟 CC AsyncGenerator 消费.
     *
     * <p>调用方（未来）/ 测试可走 {@link LlmAgentLoop#runStream(RunRequest)} 路径观察
     * 4 个生命周期事件, 现有生产路径仍走 {@code loop.run()}.
     *
     * @param loop 已注入的 LlmAgentLoop 实例
     * @param params RunRequest
     * @return 事件列表（按时间顺序, 最后一条必为 AgentEvent.Terminal）
     */
    List<AgentEvent> runStream(LlmAgentLoop loop, RunRequest params) {
        if (loop == null || params == null) {
            log.warn("runStream 入参为空: loop={} params={}", loop, params);
            return Collections.emptyList();
        }
        log.info("runStream 调用: sessionId={}", params.sessionId());
        try {
            // 核心：把 loop.run() 改用 loop.runStream() —— 对齐 CC AsyncGenerator
            return loop.runStream(params).collect(java.util.stream.Collectors.toList());
        } catch (Exception e) {
            log.error("runStream 失败: {}", e.toString(), e);
            return Collections.emptyList();
        }
    }

    // ─────────────────────────── 实时落库（append 即落 · 对齐 CC recordTranscript）───────────────────────────

    /**
     * [实时落库 2026-09-03] 单轮实时落库上下文（per-run）。
     *
     * <p>持会话级串行锁 + 单调时间戳 + 消息链归属（lastUserMessageId）。listener 每 append 一条消息即同步
     * 落库（工具并行 append → synchronized 串行落库）。
     *
     * <p><b>[SSOT created_at 变更]</b>: {@code created_at} 已改由 {@link MessageService#nextCreatedAt}
     * 的 per-session 单调分配器取号（{@link #persistAppendedMessage}），<b>不再是</b>
     * {@code baseTs.plusNanos(seq)}。原因：{@code baseTs} = run 开始时 arm 捕获，而 compact 发生在 run
     * <b>中段</b>（{@code MessageService.appendPostCompactMessages} 用「调用时」时间基）→ 同 run 内
     * compact 之后 append 的消息时间戳早于 boundary → 下轮 {@code listRawForTranscript}（created_at ASC）顺序
     * 倒挂 → boundary 切片整段丢消息 + 拆散 tool_use/tool_result 配对。分配器保证「任何新写入恒晚于该
     * 会话所有已有行」，与 writer 无关。
     *
     * <p>{@code baseTs}/{@code tsSeq} <b>保留</b>：仅供分配器不可用（非 Spring 直构单测 messageService
     * 为 null → nextCreatedAt 返回 null）时回落原逻辑（见 persistAppendedMessage），生产路径不再使用。
     */
    private static final class PersistCtx {
        final String sessionId;
        final Object lock = new Object();
        /** [SSOT created_at 后仅回落用] run 起始时间基（非 Spring 单测分配器不可用时兜底）。 */
        final java.time.OffsetDateTime baseTs;
        /** [SSOT created_at 后仅回落用] 同 run 内单调序号（兜底时间基的 +nanos 保序）。 */
        final java.util.concurrent.atomic.AtomicLong tsSeq;
        final java.util.concurrent.atomic.AtomicReference<String> lastUserMessageId;

        PersistCtx(String sessionId, String initialUserMessageId) {
            this.sessionId = sessionId;
            this.baseTs = java.time.OffsetDateTime.now();
            this.tsSeq = new java.util.concurrent.atomic.AtomicLong(0);
            this.lastUserMessageId = new java.util.concurrent.atomic.AtomicReference<>(initialUserMessageId);
        }
    }

    /**
     * [实时落库 2026-09-03] 武装 AgentState 逐条 append 监听器（对齐 CC recordTranscript 每条产出即写）。
     *
     * <p>生产调用方（ChatService.processUserMessage / CronIdleExecutor）在 {@code loop.run()} 前经
     * {@code LlmAgentLoop.setPostHistoryPersistEnabler(...)} 注入本方法；doRun 历史注入完成、
     * prePersistedMessageIds 已登记后回调 → 此处 setAppendListener，其后每条新 append（=消息完整产出，
     * DTO 全字段齐：usage/finishReason 已在 append 点定）即实时落 DB。
     *
     * <p><b>listener 体内异常处理</b>：单条落库失败仅 log.warn 不抛出（不打断主循环 / 不丢前端流）；
     * queued-user 若因注册时序漏落，由 processUserMessage 收口 persistInjectedQueuedMessages
     * （existsById 判重）幂等补漏。
     *
     * @param state                本轮 AgentState（doRun 内历史注入后、后续消息 append 前）
     * @param sessionId            目标会话（short）
     * @param streamTopic          会话级 STOMP topic
     * @param wsTemplate           STOMP 模板（null → sendAndLog 跳过推送仅落库，非 Spring 单测）
     * @param initialUserMessageId 本轮发起 user 消息 id（= turn userMessageId，DB user_message_id 归属根，
     *                             对齐原 replayAndPersist 初值）。null → 回落 state.lastUserMessageId()/sessionId
     */
    public void armRealTimePersist(AgentState state, String sessionId, String streamTopic,
                                   SimpMessagingTemplate wsTemplate, String initialUserMessageId) {
        if (state == null) {
            return;
        }
        String init = initialUserMessageId != null
            ? initialUserMessageId
            : (state.lastUserMessageId() != null ? state.lastUserMessageId() : sessionId);
        PersistCtx ctx = new PersistCtx(sessionId, init);
        state.setAppendListener(m -> {
            try {
                persistAppendedMessage(ctx, state, m, streamTopic, wsTemplate);
            } catch (Exception e) {
                log.warn("实时落库失败: session={} id={} role={}: {}", sessionId,
                    m != null ? m.id() : "?", m != null ? m.role() : "?", e.getMessage());
            }
        });
        if (log.isInfoEnabled()) {
            log.info("[实时落库] appendListener 已武装: session={}（对齐 CC recordTranscript 逐条实时写）", sessionId);
        }
        // [SM/compact 对齐 CC] 压缩落库监听：LlmAgentLoop.loop()（static，无 MessageService 引用）在
        //   auto/reactive compact 成功后经 state.persistCompactedMessages 回调此处 →
        //   MessageService.appendPostCompactMessages <b>append-only</b> 落库（只追加 boundary/summary 新行；
        //   [D4 解法1-精简 · 2026-09-12] kept 段 dedup 跳过、写侧零改写，重挂改由读侧
        //   BoundaryReader.applyPreservedSegmentRelink 承担；不删任何旧行 —— 对齐 CC transcript append-only：
        //   sessionStorage.ts recordTranscript/insertMessageChain 只追加，加载侧按最后 boundary 剪枝）。
        //   DB 与 compact 后内存一致 → 消除「每 run 从 DB 恢复全量 → 反复自动压缩」。
        //   ⚠️ 不再走 replaceSessionMessages（删全表 + 换时间基）：同 run 内 compact 之后追加的消息
        //   created_at 会早于重插 boundary → 下轮 listRawForTranscript 顺序倒挂 → boundary 切片丢消息（HIGH）。
        //   messageService 未装配（非 Spring 单测）→ 不武装，loop 侧原样返回仅替换内存。
        if (messageService != null) {
            state.setCompactPersistListener(msgs -> {
                // [P2-9 · 2026-09-12] BUSY_SNAPSHOT 重试：与 partial(⑤) 共用同一包装 SqliteBusyRetry。
                //   WHY（同源故障 = 同策略）：本通道承载 ① auto / ② reactive / ④ SM 三条落库路，
                //   与 partial 走同一个出口 MessageService.appendPostCompactMessages（@Transactional，
                //   先读 knownIds 拿读快照再写）→ WAL 下并发提交顶掉快照即抛 SQLITE_BUSY_SNAPSHOT。
                //   此前只有 partial 重试 → ①②④ 命中即失败（内存已换压缩视图 / DB 未落 → 下轮从 DB
                //   恢复压缩前全量 → 每轮重复压缩）。
                //   换新事务正确性：本方法（armRealTimePersist）无 @Transactional，messageService 是
                //   Spring 代理 bean → 每次 executeWithBusyRetry 重新调用 = 一次新事务、一次新读快照。
                List<ChatMessageDto> normalized = SqliteBusyRetry.executeWithBusyRetry(
                    "[compact-persist] append-only 落库",
                    () -> messageService.appendPostCompactMessages(sessionId, msgs));
                // [sm-boundary-reload] 即时层：落库返回的归一化行集里筛出 compact boundary 行，经 stream
                //   通道推 message.insert（前端按 id 幂等插行 → 聊天区即时出现「已压缩」分割线）。
                //   ⚠️ 只推 boundary（本批范围 · 判据 BoundaryReader 单源）：kept 行已在列表（多推 = 重复行）；
                //   summary 是本次压缩新建行，属对账层（complete.compacted 后重拉）的覆盖范围。
                //   wsTemplate==null（非 Spring 单测 / armPersistenceListeners 后台通道）→ sendAndLog 既有
                //   守卫跳过推送仅落库（唯一传 null streamTopic 的武装点 armPersistenceListeners 同时传
                //   null wsTemplate ⇒ 二者成对，不会走到 convertAndSend(null, …)）。
                List<ChatMessageDto> boundaryRows = filterCompactBoundaryRows(normalized);
                // 落库记账先打（⛔ 不受推送影响）：推送失败绝不能伪装成「落库失败」（DB 已提交）。
                if (log.isInfoEnabled()) {
                    log.info("[compact-persist] compact 结果已 append-only 落库: session={} 条数={}（不删旧行 · 对齐 CC recordTranscript）",
                        sessionId, normalized.size());
                }
                if (!boundaryRows.isEmpty()) {
                    // best-effort（同仓惯例，如 persistAppendedMessage 的 snip_boundary 分支）：
                    //   try 只包推送 —— 推送抛异常若冒泡进 LlmAgentLoop.persistCompactedMessages 的 catch，
                    //   会 ① 假报「落库失败」（DB 其实已提交）② 跳过 state.markTurnCompacted()
                    //   ⇒ 即时层失败时把对账层一起关掉（本方法此处只管推送；mark 在 LlmAgentLoop 侧保持原位）。
                    try {
                        sendAndLog(wsTemplate, streamTopic,
                            new MessageInsertEvent(sessionId, boundaryRows),
                            "message.insert boundary=" + boundaryRows.size());
                    } catch (Exception e) {
                        log.warn("message.insert 推送失败（best-effort，不影响落库；对账层 complete.compacted 兜底）: session={} err={}",
                            sessionId, e.toString());
                    }
                }
                return normalized;
            });
            if (log.isInfoEnabled()) {
                log.info("[实时落库] compactPersistListener 已武装: session={}（compact append-only 落库 · 对齐 CC transcript append-only）",
                    sessionId);
            }
        }
    }

    /**
     * [实时落库 2026-09-03] 4 参便捷版：init 由 {@code state.lastUserMessageId()}（历史末条 user）推导，
     * 无则回落 sessionId。供无显式 userMessageId 的场景兜底；生产调用方走 5 参重载（传该轮 userMessageId）。
     */
    public void armRealTimePersist(AgentState state, String sessionId, String streamTopic,
                                   SimpMessagingTemplate wsTemplate) {
        armRealTimePersist(state, sessionId, streamTopic, wsTemplate, null);
    }

    /**
     * [sm-boundary-reload] 从落库结果中筛出 compact boundary 行（即时层 message.insert 的载荷）。
     *
     * <p><b>WHY 单点静态</b>：判据必须与读侧同一来源 —— {@link BoundaryReader#isCompactBoundaryMessage}
     * （CC {@code isCompactBoundaryMessage}，messages.ts:4608：role=system && subtype=compact_boundary）。
     * 任何手写 {@code "compact_boundary".equals(subtype)} 都会在 CC 侧的判别演化时静默漂移
     * （如误纳 microcompact_boundary → 前端把微压缩也画成「已压缩」分割线）。
     *
     * <p>容忍 null：{@code normalized} 理论不为 null，但「未武装/异常兜底」路径可能给 null 或含 null 元素，
     * 本方法只做过滤、绝不 NPE（推送是 best-effort，不得因筛选打断落库返回链）。
     *
     * @param rows 落库返回的归一化行集（appendPostCompactMessages 的返回）
     * @return 其中的 compact boundary 行（保持原相对顺序）；无 → 空列表
     */
    static List<ChatMessageDto> filterCompactBoundaryRows(List<ChatMessageDto> rows) {
        List<ChatMessageDto> out = new ArrayList<>();
        if (rows != null) {
            for (ChatMessageDto m : rows) {
                if (m != null && BoundaryReader.isCompactBoundaryMessage(m)) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /**
     * [SM/compact 对齐 CC] 只武装「落库」通道（append 实时落库 + compact append-only 落库），不推 STOMP。
     *
     * <p><b>WHY</b>：后台主会话入口（{@code MainSessionBackgroundService.runBackgroundQuery} 派生的
     * LlmAgentLoop.run）此前完全未武装任何持久化监听 → 该通道下 append 不落库、compact 结果不落库
     * （每 run 从 DB 恢复全量 → 反复自动压缩）。本方法给这条「无请求上下文」的入口一个不依赖
     * streamTopic/wsTemplate 的最小武装点（传 null → {@code persistAppendedMessage} 内的 sendAndLog
     * 跳过推送仅落库，与既有非 Spring 单测路径同款语义）。
     *
     * <p>主路径（ChatService.processUserMessage / CronIdleExecutor）仍走 5 参
     * {@link #armRealTimePersist}（带 topic/ws 推送），本方法不改变其行为。
     *
     * @param state     本轮 AgentState
     * @param sessionId 目标会话（DB 键）
     */
    public void armPersistenceListeners(AgentState state, String sessionId) {
        // streamTopic/wsTemplate 传 null：仅落库不推送（后台派生查询的流走任务级 topic，由 loop 侧推送）
        armRealTimePersist(state, sessionId, null, null, null);
    }

    /**
     * [实时落库 2026-09-03] appendListener 单条实时落库（核心）· 由原 replayAndPersist 循环逐条提取。
     *
     * <p>每 append 一条消息即同步落 DB（对齐 CC recordTranscript append-only 实时写，替代原 run 末
     * replayAndPersist 批量遍历 {@code state.rawMessages()}）。分支语义与 replayAndPersist 现状逐字一致：
     * <ul>
     *   <li><b>snip_boundary</b>：判重 selectOneById → insert system 行（subtype/snipMetadata）+ removedUuids
     *       非空推 MessageBoundaryEvent（压缩机制零改动，仅触发时机提前到 append 即落）</li>
     *   <li><b>user</b>：imagePasteIds 回写 lastUserMessageId 行；mid-turn 注入 queued-user 原位落库
     *       （4 参单调 ts + 推进 lastUserMessageId）；{@code author=hook & subtype=hook_additional_context}
     *       与 {@code subtype=skill_listing} 两条注入消息落库（命中即 return）；
     *       <b>[C1 ③ · 2026-09-21]</b> {@code author=attachment && isMeta} 的尾部投递 attachment 落库
     *       （date_change / edited_text_file / mcp_instructions_delta —— 对齐 2.1.278「不排除任何附件类型」）；
     *       普通 user 不重复 insert（controller 已落）</li>
     *   <li><b>assistant</b>：toolCalls 非空 → insert finishReason=tool_calls + 逐条 ToolCallRecord
     *       （不落 usage 列，对齐原循环）；纯文本 → insert finishReason = subtype==max_tokens ? max_tokens
     *       : state.finishReason()（usage/cache 投影），每条 append 即落（取代仅末条）</li>
     *   <li><b>tool</b>：insert tool 行 + toolCallMapper.update result/isError + STOMP 去重回放</li>
     * </ul>
     * synchronized(ctx.lock)：StreamingToolExecutor 真流式工具并行 append → 串行落库 + 单调 ts。
     */
    private void persistAppendedMessage(PersistCtx ctx, AgentState state, ChatMessageDto m,
            String streamTopic, SimpMessagingTemplate wsTemplate) {
        synchronized (ctx.lock) {
            String sessionId = ctx.sessionId;
            // [SSOT created_at] created_at 统一经 MessageService.nextCreatedAt 单调分配器取号
            //   （per-session：max(now, 该会话已知最大 ts + 1ns)）→ 恒晚于该会话所有已有行，与 writer 无关。
            //   WHY：旧 baseTs.plusNanos(seq) 的时间基在 run 开始时冻结，而 compact 在 run 中段写入
            //   boundary（MessageService.appendPostCompactMessages 用调用时 now()）→ compact 之后 append
            //   的 assistant/tool/user 行时间戳早于 boundary → 下轮 boundary 切片整段丢失（HIGH）。
            //   分配器不可用（messageService 未装配/取号返回 null，非 Spring 直构单测）→ 回落 baseTs 单调
            //   （原逻辑，行为零变化）并 log.warn fail loud。
            java.time.OffsetDateTime ts = null;
            if (messageService != null) {
                try {
                    ts = messageService.nextCreatedAt(sessionId);
                } catch (Exception e) {
                    log.warn("ChatService: created_at 单调分配器取号异常，回落 baseTs 单调: session={} err={}",
                        sessionId, e.toString());
                }
            }
            if (ts == null) {
                log.warn("ChatService: created_at 单调分配器不可用（MessageService 未装配/取号为空），"
                    + "回落 baseTs.plusNanos 单调: session={}", sessionId);
                ts = ctx.baseTs.plusNanos(ctx.tsSeq.incrementAndGet());
            }

            // [fix-loop-resume-history] 注入历史消息跳过（防重复落库 · 双通道铁律：DB 权威读取不破坏）。
            //   prePersistedMessageIds 在 doRun 历史注入时先登记后 append（LlmAgentLoop:2294），listener
            //   据此在 append 时点即识别历史 id 跳过（合成 sentinel/Continue 同登记，绝不可落库）。
            java.util.Set<String> prePersisted = state.prePersistedMessageIds();
            if (prePersisted != null && m.id() != null && prePersisted.contains(m.id())) {
                return;
            }

            // ── snip_boundary：role=system + subtype=snip_boundary · 逐字搬原 replayAndPersist snip 分支 ──
            if (m.role() == Role.system
                    && com.nexusai.application.agent.compact.SnipCompactor.SUBTYPE_SNIP_BOUNDARY.equals(m.subtype())) {
                String boundaryId = m.id() != null ? m.id() : "msg-" + UUID.randomUUID().toString().substring(0, 8);
                try {
                    if (messageMapper.selectOneById(boundaryId) != null) {
                        if (log.isDebugEnabled()) {
                            log.debug("ChatService: snip_boundary 已落库，跳过重复 insert（防主键冲突）: id={}", boundaryId);
                        }
                        return;
                    }
                    MessageRecord rec = new MessageRecord();
                    rec.setId(boundaryId);
                    rec.setSessionId(sessionId);
                    rec.setRole(Role.system.name());
                    rec.setAuthor(m.author() != null ? m.author() : "system");
                    rec.setContent(m.content());
                    rec.setSubtype(m.subtype());
                    if (m.snipMetadata() != null) {
                        rec.setSnipMetadata(JSON.writeValueAsString(m.snipMetadata()));
                    }
                    rec.setCreatedAt(ts.toString());
                    // [D8=C 2026-09-12] V70 两标记列真实接线：snip_boundary 是系统边界行，非压缩摘要
                    //   → 两标志显式 false（不是 NULL）· CC original: isCompactSummary/
                    //   isVisibleInTranscriptOnly（messages.ts:464-465/479-480）。语义等价（读侧
                    //   Boolean.TRUE.equals 本就把 NULL 当 false）；本路径绕过 MessageService 直写
                    //   messageMapper.insert，须在此独立接线。
                    rec.setIsCompactSummary(false);
                    rec.setIsVisibleInTranscriptOnly(false);
                    // [is_meta 接线 2026-09-12] V51 is_meta 列真实接线：snip_boundary 行显式落 false
                    //   （不是 NULL）—— 本路径直写 messageMapper.insert 绕过 MessageService，须独立接线。
                    //   ⚠️ 与 CC 原始值的**有意偏离**（同 SnipTool.buildSnipBoundaryMessage javadoc 的
                    //   §5.1 约束 1）：CC `force-snip.ts:34` 该边界消息写 `isMeta: true`，而 CC 的 isMeta
                    //   过滤**只作用于 user 行**（components/Messages.tsx:176 `if (msg.type === 'user') ...
                    //   return !msg.isMeta`；:156 对 `type === 'system'` 另有放行分支）→ 边界在 CC 的
                    //   转录渲染路径（Messages.tsx → Message.tsx:191 分支）照常可见。nexusai 前端两处
                    //   过滤**无 role 豁免**（MessageList.tsx:871 `if (m.isMeta && !isLiveDisplayRow) continue`、
                    //   TraceView.tsx:180 `messages.filter(m => !m.isMeta)`）→ 落 true 会让「已裁剪」标记条
                    //   **从对话区与轨迹同时消失**（P2-19/D9 刚接线的 snipBoundaryMarker 分支将成死代码）。
                    //   故以 false 补偿该前端差异，取得与 CC **同一可见结果**。同一消息的 DTO 侧亦为 false
                    //   （SnipTool.buildSnipBoundaryMessage 第 19 位实参），落 false 保证 DTO↔DB 一致。
                    rec.setIsMeta(false);
                    rec.setSeq(nextSeq(sessionId));   // [seq 排序键] 位置键取号
                    messageMapper.insert(rec);
                    java.util.List<String> removedUuids = m.snipMetadata() != null
                            && m.snipMetadata().get("removedUuids") instanceof java.util.List<?> ru
                            ? ru.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                            : java.util.List.of();
                    if (!removedUuids.isEmpty()) {
                        sendAndLog(wsTemplate, streamTopic,
                            new com.nexusai.eventbus.ws.MessageBoundaryEvent(
                                sessionId, ctx.lastUserMessageId.get(), removedUuids, m.content()),
                            "message.boundary removedUuids=" + removedUuids.size());
                    }
                    if (log.isInfoEnabled()) {
                        log.info("ChatService: snip_boundary 实时落库+推送: session={} boundary={} removedUuids={} 条",
                            sessionId, rec.getId(), removedUuids.size());
                    }
                } catch (Exception e) {
                    log.warn("ChatService: snip_boundary 实时落库失败（best-effort）: session={} id={}: {}",
                        sessionId, m.id(), e.getMessage());
                }
                return;
            }

            // [toolsum-cc 2026-09-09] 原 tool_use_summary 展示行落库分支已删（对齐 CC：summary 只 yield SDK，
            //   不进 transcript/messages，见 LlmAgentLoop tool_use_summary 消费点注释）；历史遗留该 subtype
            //   行不再被 append → 本分支不再可达。后续 role=user 分支照常。

            if (m.role() == Role.user) {
                // [AM-CC-20260825] A4 图片 user 消息：imagePasteIds 回写 lastUserMessageId 对应 user 行
                //   （createUserMessage 已落库，本体不重复 insert）。
                // [OD-D13 AM 回写守卫（reflector MAJOR-3）] 仅 m.id()==ctx.lastUserMessageId.get() 或
                //   injectedQueuedById(m.id())==null 才 updateUserImagePasteIds —— 防 busy 带图消息 append 时
                //   lastUserMessageId 仍指向原 turn user 行 → busy 图 imagePasteIds 脏写上一 user 行
                //   （图归属错乱）。busy 带图行 imagePasteIds 由下方 createQueuedUserMessage 8 参 overload
                //   直接落自身行（非 AM 回写）。
                if (messageService != null && m.imagePasteIds() != null && !m.imagePasteIds().isEmpty()
                        && m.id() != null) {
                    boolean isLastUserRow = m.id().equals(ctx.lastUserMessageId.get());
                    boolean notInjected = injectedQueuedById(state, m.id()) == null;
                    if (isLastUserRow || notInjected) {
                        try {
                            messageService.updateUserImagePasteIds(ctx.lastUserMessageId.get(), m.imagePasteIds());
                        } catch (Exception e) {
                            log.warn("[ChatService] 实时落库回写 user 消息 image_paste_ids 失败: id={} err={}",
                                m.id(), e.getMessage());
                        }
                    }
                }
                // [mid-turn-align] 仅 mid-turn 注入的 queued-user 原位落库（4 参单调 ts）+ 推进归属。
                if (messageService != null && m.id() != null) {
                    AgentState.InjectedQueuedMessage inj = injectedQueuedById(state, m.id());
                    if (inj != null) {
                        try {
                            // [P0-1 OD-1/OD-3] 6 参重载透传 queuedOrigin（registry 仅 busy-queued →
                            //   'busy-queued' 落 V67 queued_origin 列；resume toDto 读回 → 发送层重包壳）
                            // [OD-D13] 8 参 overload 接 imagePasteIds + userAttachments：busy 带图消息
                            //   m.imagePasteIds()（buildUserMessageWithImages 恒收集）→ 落 V46 自身行
                            //   （busy 图行由 overload 写入，非 AM 回写 —— 守卫上方已拦截脏写上一行）。
                            //   content 仍 inj.content()（QueueItem.value 原文，壳不落库）；userAttachments
                            //   本期 busy 图 null（base64 直传无附件表 contentId）。
                            // [C2 2026-09-19] isMeta 由硬编码 false 改为 m.isMeta() —— mid-turn 通知
                            //   （task-notification / coordinator / channel / cron）落 is_meta=true
                            //   （resume 后 UI 隐藏，与 live 一致、对齐 CC queued_command）；busy-queued
                            //   恒 false ⇒ 既有行为零变化（ChatServiceBusyImagePersistenceTest 断言 eq(false) 仍绿）。
                            // [sendmessage-cross-session · B] peer 行（inj 携带 author/subtype/structuredOutput）
                            //   → 同一唯一落库出口的 11 参重载：真实写 author(来源 sessionId)/subtype(agent_message)/
                            //   structured_output(peer_source)；⛔ 不新增第二个 agent_message 落库出口。
                            boolean peerRow = inj.subtype() != null || inj.author() != null
                                || inj.structuredOutput() != null;
                            boolean alreadyPersisted = messageService.existsById(m.id());
                            if (peerRow) {
                                messageService.createQueuedUserMessage(sessionId, m.id(), inj.content(), ts,
                                    m.isMeta(), inj.queuedOrigin(), m.imagePasteIds(), m.userAttachments(),
                                    inj.author(), inj.subtype(), inj.structuredOutput());
                            } else {
                                messageService.createQueuedUserMessage(sessionId, m.id(), inj.content(), ts,
                                    m.isMeta(), inj.queuedOrigin(), m.imagePasteIds(), m.userAttachments());
                            }
                            ctx.lastUserMessageId.set(m.id());
                            // [sendmessage-cross-session · B] peer 行：落库成功（事务返回 = 已提交）后
                            //   推 message.insert 完整行 DTO（与 GET 同 id / 同来源 / 同 subtype / 同时间）。
                            //   ⛔ 落库失败不会到达本行（异常走下方 catch，绝不推成功行）；已存在（空闲路径
                            //   先落库 / 重试）不重复推（前端同 id 幂等，且避免重复事件）。
                            if (peerRow && !alreadyPersisted && wsTemplate != null && streamTopic != null) {
                                try {
                                    ChatMessageDto peerRowDto = messageService.getById(m.id());
                                    sendAndLog(wsTemplate, streamTopic,
                                        new MessageInsertEvent(sessionId, List.of(peerRowDto)),
                                        "message.insert peer=" + m.id());
                                } catch (Exception pe) {
                                    log.warn("ChatService: peer message.insert 推送失败（已落库，GET 兜底）: "
                                        + "session={} id={} err={}", sessionId, m.id(), pe.toString());
                                }
                            }
                            if (log.isInfoEnabled()) {
                                log.info("ChatService: mid-turn 注入排队 user 消息实时原位落库 session={} id={}"
                                        + " images={} userAttachments={} peerRow={} author={} subtype={}",
                                    sessionId, m.id(),
                                    m.imagePasteIds() == null ? 0 : m.imagePasteIds().size(),
                                    m.userAttachments() == null ? 0 : m.userAttachments().size(),
                                    peerRow, inj.author(), inj.subtype());
                            }
                        } catch (Exception e) {
                            log.warn("ChatService: mid-turn 注入排队 user 消息实时原位落库失败: session={} id={}: {}",
                                sessionId, m.id(), e.getMessage());
                        }
                    }
                }
                // [session-start-cc-align P0-1] SessionStart hook_additional_context 注入消息落库（核心修复）。
                //   WHY：§14（LlmAgentLoop:2689-2695）每次用户消息都执行 SessionStart hook，注入一条
                //   Role.user + author=hook + subtype=hook_additional_context + isMeta=true 消息（随机 UUID）。
                //   旧逻辑 user 分支到此无条件 return 跳过 → 注入消息不落库 → 09-01 的 anyMatch(subtype) 守卫
                //   （LlmAgentLoop:2671-2672）跨 run 失效（恢复历史里无它）→ 每轮在尾部重塞一份。
                //   对齐 CC：注入消息成为 transcript 一条 isMeta=true user 消息并落库（sessionStart.ts:163-172 /
                //   messages.ts:4117-4127 createAttachmentMessage {type:'hook_additional_context', isMeta:true}），
                //   后续 run 经 listForResumeExcluding 恢复（不过滤 is_meta/subtype）→ 守卫命中 → 单份固定靠前。
                //   ⚠️ nexusai 每轮 run ≠ CC resume：CC 跨进程 resume 会 push 新副本；nexusai 依赖 DB 单份 + 守卫跳过
                //   （「存在即跳过」），故必须落库保留注入消息自身 id/content/isMeta/subtype。
                //   ⚠️ 不向 wsTemplate 广播（user 分支现状不推送；hook isMeta=true 前端已隐藏，靠 GET /messages 出现即可）。
                //   落库选型：MessageService.appendMessage(ChatMessageDto, OffsetDateTime) 2 参重载 —— 单行
                //   DTO→Record 完整映射（id 沿用 dto.id、author/subtype/content/isMeta/cwd 全保留、不 bump messageCount），
                //   createdAt 接本方法 :1251 单调 ts。兄弟分支（图片回写 / mid-turn 排队）零改动。
                if (m.isMeta() && "hook".equals(m.author())
                        && "hook_additional_context".equals(m.subtype())) {
                    if (messageService != null) {
                        try {
                            messageService.appendMessage(withSessionIfAbsent(m, sessionId), ts);
                            if (log.isInfoEnabled()) {
                                log.info("ChatService: SessionStart hook_additional_context 注入消息落库: session={} id={} len={}",
                                    sessionId, abbreviate(m.id(), 16),
                                    m.content() == null ? 0 : m.content().length());
                            }
                        } catch (Exception e) {
                            log.warn("ChatService: hook_additional_context 落库失败（best-effort 不阻断）: session={} id={}: {}",
                                sessionId, m.id(), e.getMessage());
                        }
                    }
                    // [C1 ③ 单调出口 · 2026-09-21] 命中即 return：出口语义为「本条已被本出口处置」，
                    //   不再落到下方新增的 attachment 通用出口（否则同一条会被 appendMessage 两次
                    //   = DB 两行）。该 return 与下方 user 分支末尾的 return 同义（此处之后原本无语句），
                    //   行为零变化，只把「单调」写实。
                    return;
                }
                // [skill-listing-cc-align 2026-09-10] skill_listing 注入消息落库（真实消息通道）。
                //   WHY：CC 的 skill_listing 是 attachment，随 userMessage 一并进入 transcript（位于首条
                //   用户消息之后，processTextPrompt.ts:97；渲染 messages.ts:4160-4170），resume/重放可见。
                //   Java 端 doRun 每 run 决策后 state.appendMessage(meta user, subtype='skill_listing')
                //   → 此处把该真实消息落库（对齐 hook_additional_context 先例：保留 isMeta/subtype/author、
                //   不 bump messageCount）。
                //   [seq 位置键 · 2026-09-10 rebase 适配] 位置不再靠 created_at/单调 ts：2 参
                //   appendMessage(dto, ts) 内部委托 3 参重载并传 seq=null → MessageService.nextSeq 雪花自动
                //   取号（V70）。清单行由 loop 在当前用户消息 append 之后注入（write-order）→ 其 seq 自然
                //   大于该用户行 → listRawForTranscript ORDER BY seq ASC 重放还原同一「紧随用户消息之后」位置；
                //   created_at（ts）仅作展示时间，不承载位置语义。绝不可改为直写 messageMapper.insert ——
                //   那样须自行 setSeq(nextSeq)，漏了即 seq=NULL，而 SQLite 中 NULL 排最前 → 清单飞到上下文最前。
                if (m.isMeta() && "skill_listing".equals(m.subtype())) {
                    if (messageService != null) {
                        try {
                            messageService.appendMessage(withSessionIfAbsent(m, sessionId), ts);
                            if (log.isInfoEnabled()) {
                                log.info("ChatService: skill_listing 注入消息落库: session={} id={} len={}",
                                    sessionId, abbreviate(m.id(), 16),
                                    m.content() == null ? 0 : m.content().length());
                            }
                            // [2026-09-10 /clear 收敛 · 先插后删] /clear 后 CC 清空 messages → 旧清单消失、
                            //   仅剩重发的整份；nexusai 的 /clear 不删 DB 消息行 → 旧整份被 resume 重放与新
                            //   整份共存 = 两份。故在 CLEARED 触发的整份重发落库时（state 标记由
                            //   LlmAgentLoop.injectSkillListingForRun 置位）收敛：新份已落库（上方 appendMessage
                            //   返回即成功）→ 删除该会话其它 skill_listing 行（excludeId=新份 id），DB 恒 1 条。
                            //   对齐 §14 hook_additional_context 先插后删先例（LlmAgentLoop:2840-2885）。
                            //   仅 /clear 触发：增量清单 / skill 变更重发须保留旧行（CC 累积，删旧即丢未变技能）。
                            //   删除失败仅 log.warn（新份已落，DB 可能多 1 份，绝不丢份）。
                            if (state.isSkillListingSupersedesPriorRows()) {
                                try {
                                    int removed = messageService.deleteBySessionAndSubtype(
                                        sessionId, "skill_listing", m.id());
                                    if (log.isInfoEnabled()) {
                                        log.info("ChatService: skill_listing /clear 覆盖式落库: 删除旧份 {} 条"
                                                + "（先插后删，DB 恒 1 条，session={}）",
                                            removed, sessionId);
                                    }
                                } catch (Exception de) {
                                    log.warn("ChatService: skill_listing 旧份删除失败（新份已落库，"
                                            + "DB 可能多 1 份但绝不丢份）: session={} err={}",
                                        sessionId, de.toString());
                                }
                            }
                        } catch (Exception e) {
                            log.warn("ChatService: skill_listing 落库失败（best-effort 不阻断）: session={} id={}: {}",
                                sessionId, m.id(), e.getMessage());
                        }
                    }
                    // [C1 ③ 单调出口 · 2026-09-21] 同 ③：命中即 return，不再落到下方 attachment 通用出口
                    //   （skill_listing 是 author=attachment + isMeta=true，正是通用出口的形状 ⇒ 不 return
                    //   会被 appendMessage 两次 = DB 两行）。
                    return;
                }
                // ── [C1 ③ · 2026-09-21] 尾部投递 attachment 通用出口（role=user && author=attachment && isMeta）──
                //   WHY：CC 的转录可记录性判据在 2.1.278 发行产物里翻转为**黑名单（默认放）**：
                //   sessionStorage 等价函数（bin/claude.exe 偏移 207088589 起，ESM 导出映射表逐字证实为
                //   isLoggableMessage）四条判据 = ①type==='progress' 拒；②空 hook_success 拒；
                //   ③非 ant && C3o.has(attachment.type) 拒（C3o = new Set([])，全 exe 仅 1 处声明、
                //   C3o.add 零命中 ⇒ 空集，拒不掉任何附件类型）；④cowork_memory_context/laptop 拒。
                //   ⇒ 2.1.278 的规则 = **不排除任何附件类型**（2.1.88 的白名单 + 「隐私/训练数据」注释
                //   已随该结构翻转作废）。
                //   本仓此前 role=user 分支只有 4 个出口，三支尾投 attachment（date_change /
                //   edited_text_file / mcp_instructions_delta）一条都不落库 ⇒ 每个 run 从 DB 重建历史后
                //   这些消息消失（跨 run 去重语义退化 + resume 重放丢失）。
                //   ⛔ 本出口不是「给这三支开后门」：判据按 CC 语义取【形状】（author=attachment +
                //   isMeta=true），未来任何新 attachment 尾投自动落库，无需再改此处。
                //   落库列值：messageService.appendMessage(m, ts) 2 参重载（与 ④ skill_listing 同一选型）
                //   —— DTO→Record 完整映射（author/subtype/isMeta/cwd 全保留），createdAt 接本方法单调
                //   ts，seq=null → MessageService.nextSeq 雪花自动取号（写序 = 尾部位置，读侧
                //   ORDER BY seq 还原），不 bump sessions.messageCount。
                //   ⚠️ 不推 STOMP（user 分支现状不推送；isMeta=true 前端已隐藏，GET /messages 可见即可）。
                if (m.isMeta() && "attachment".equals(m.author())) {
                    if (messageService != null) {
                        try {
                            messageService.appendMessage(withSessionIfAbsent(m, sessionId), ts);
                            if (log.isInfoEnabled()) {
                                log.info("ChatService: 尾部 attachment 消息落库: session={} id={} subtype={}"
                                        + " len={}（对齐 2.1.278「不排除任何附件类型」）",
                                    sessionId, abbreviate(m.id(), 16), m.subtype(),
                                    m.content() == null ? 0 : m.content().length());
                            }
                        } catch (Exception e) {
                            log.warn("ChatService: 尾部 attachment 消息落库失败（best-effort 不阻断）:"
                                    + " session={} id={} subtype={}: {}",
                                sessionId, m.id(), m.subtype(), e.getMessage());
                        }
                    }
                }
                return;
            }

            if (m.role() == Role.assistant) {
                String id = m.id();
                if (log.isInfoEnabled()) {
                    log.info("ASSISTANT msg: id={} contentLen={} reasoningLen={} toolCalls={} subtype={}",
                        abbreviate(id, 16),
                        m.content() == null ? 0 : m.content().length(),
                        m.reasoning() == null ? 0 : m.reasoning().length(),
                        m.toolCalls() == null ? 0 : m.toolCalls().size(),
                        m.subtype());
                }
                if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                    // 工具轮 assistant：insert finishReason=tool_calls（不落 usage 列，对齐原循环）+ 逐条 ToolCallRecord。
                    MessageRecord rec = newAssistantMessage(sessionId, id, ctx.lastUserMessageId.get());
                    rec.setContent(m.content() == null ? "" : m.content());
                    rec.setReasoning(m.reasoning());
                    // [content-blocks] 内容块顺序落库（V331 content_blocks）· 对齐 CC 「一块一行 + apiBlockIndex」
                    rec.setContentBlocks(contentBlocksJson(m));
                    // [thinking-passthrough] thinking 块签名落库（V282 列）—— 送侧下一轮据此
                    //   重建 thinking 块；缺失则不回传 → DeepSeek 端按 tool_use id 恢复失败即 400。
                    rec.setThinkingSignature(m.thinkingSignature());
                    rec.setReasoningDurationMs(m.reasoningDurationMs());
                    rec.setFinishReason("tool_calls");
                    rec.setCreatedAt(ts.toString());
                    rec.setSeq(nextSeq(sessionId));   // [seq 排序键] 位置键取号
                    messageMapper.insert(rec);
                    appendReasoningDurationToTranscript(sessionId, id, m.reasoningDurationMs());
                    for (ToolCallDto tc : m.toolCalls()) {
                        Map<String, Object> argsMap = parseArgs(tc.arguments());
                        // [工具调用实时推] 去重：本 turn 已实时推送过同 toolCallId 的 tool_call → 跳过；
                        //   ToolCallRecord insert 无条件（对齐原 replayAndPersist 双守卫语义）。
                        //   ⚠️ 实时化时序：assistant append（本 listener）先于 executor.add（runTools），
                        //   若本处推送必须同步登记 realtimeToolCallsPushed——否则 executor 稍后 add 时
                        //   set.add 返回 true 再推一次 → 前端重复工具卡片（原批量 replay 在 run 末无此
                        //   时序，Executor 已完成不会双推；实时化后顺序反转必须登记防双）。
                        if (state.realtimeToolCallsPushed() == null
                                || !state.realtimeToolCallsPushed().contains(tc.id())) {
                            if (state.realtimeToolCallsPushed() != null) {
                                state.realtimeToolCallsPushed().add(tc.id());
                            }
                            sendAndLog(wsTemplate, streamTopic,
                                new MessageToolCallEvent(sessionId, ctx.lastUserMessageId.get(), id,
                                    tc.id(), tc.name(), argsMap),
                                "tool_call name=" + tc.name()
                                    + " id=" + abbreviate(tc.id(), 24)
                                    + " args=" + abbreviate(tc.arguments(), 120));
                        }
                        ToolCallRecord tcRec = new ToolCallRecord();
                        tcRec.setId(tc.id());
                        tcRec.setMessageId(id);
                        tcRec.setToolName(tc.name());
                        tcRec.setArguments(tc.arguments());
                        tcRec.setResult(null);
                        tcRec.setIsError(false);
                        tcRec.setCreatedAt(OffsetDateTime.now().toString());
                        toolCallMapper.insert(tcRec);
                    }
                } else {
                    // 纯文本 assistant（含截断 subtype=max_tokens / error 文案行）：每条 append 即落
                    //   （取代原 replayAndPersist final 仅落末条 · 对齐 CC transcript append-only）。
                    //   usage/cache 投影对照原 final 块（tool_calls 分支不落 usage，纯文本等价 final）。
                    String fr = "max_tokens".equals(m.subtype())
                        ? "max_tokens" : (state.finishReason() == null ? "stop" : state.finishReason());
                    MessageRecord rec = newAssistantMessage(sessionId, id, ctx.lastUserMessageId.get());
                    rec.setContent(m.content() == null ? "" : m.content());
                    rec.setReasoning(m.reasoning());
                    // [content-blocks] 内容块顺序落库（V331 content_blocks）· 纯文本轮通常只有 1 块。
                    rec.setContentBlocks(contentBlocksJson(m));
                    // [thinking-passthrough] 纯文本 assistant 同样留签名（V282 列）
                    rec.setThinkingSignature(m.thinkingSignature());
                    rec.setReasoningDurationMs(m.reasoningDurationMs());
                    rec.setFinishReason(fr);
                    AgentUsage usage = m.usage();
                    rec.setInputTokens(usage != null ? (int) usage.inputTokens() : null);
                    rec.setOutputTokens(usage != null ? (int) usage.outputTokens() : null);
                    rec.setCacheReadInputTokens(usage != null && usage.cacheReadInputTokens() != null
                        ? Math.toIntExact(usage.cacheReadInputTokens()) : null);
                    rec.setCacheCreationInputTokens(usage != null && usage.cacheCreationInputTokens() != null
                        ? Math.toIntExact(usage.cacheCreationInputTokens()) : null);
                    rec.setCreatedAt(ts.toString());
                    rec.setSeq(nextSeq(sessionId));   // [seq 排序键] 位置键取号
                    messageMapper.insert(rec);
                    appendReasoningDurationToTranscript(sessionId, id, m.reasoningDurationMs());
                    if (log.isInfoEnabled()) {
                        log.info("ChatService: 纯文本 assistant 实时落库: session={} id={} finishReason={} len={}",
                            sessionId, id, fr, m.content() == null ? 0 : m.content().length());
                    }
                }
                return;
            }

            if (m.role() == Role.tool) {
                String content = m.content() == null ? "" : m.content();
                // [错误通道 · CCJ-ERR-011] is_error 是执行层已算出的**真值**，落库直接采用，
                //   ⛔ 不再按内容重猜。旧启发式（startsWith("Error") / contains "dangerous" /
                //   "not found" / "no such tool"）双向都错：未登记文案（Edit 的 "path is empty"）
                //   被判成功；而成功输出里出现 "not found"（grep 无匹配）被误判失败。
                //   对齐 CC：is_error 是 tool_result 块属性（messages.ts:4754），由执行路径决定，
                //   持久化时原样写入（sessionStorage.ts:1039-1065），读侧不得二次推断。
                boolean isError = m.isError();
                // [brief-payload] UI 面载荷：SendUserMessage 走结构化 payload JSON（见 toolResultUiPayload），
                //   其余工具仍为该文本的 truncate 副本。模型面文本不受影响（rec.content = content 原样落库）。
                ToolCallRecord tcUpdate = toolCallMapper.selectOneById(m.toolCallId());
                String uiPayload = toolResultUiPayload(
                    tcUpdate != null ? tcUpdate.getToolName() : null, m, content);
                // [工具调用实时推] 去重 + STOMP 推送。父 id = m.assistantMessageId()（= turnAssistantId）；
                //   null 时跳过推送（实时上下文无原 replayAndPersist finalAssistantId 随机占位——DB insert
                //   无条件保留，前端刷新经 GET /messages 重建卡片；fail loud 已 debug 记日志）。
                //   ⚠️ 登记 realtimeToolResultsPushed（同 tool_call 分支防双推理据）：tool_result 消息
                //   append 通常晚于 executor pushToolResultRealtime（已登记 → 此处跳过），headless/未推
                //   场景本处推送须登记，防同 turn 内后续重复。
                if (m.assistantMessageId() != null
                        && (state.realtimeToolResultsPushed() == null
                            || !state.realtimeToolResultsPushed().contains(m.toolCallId()))) {
                    if (state.realtimeToolResultsPushed() != null) {
                        state.realtimeToolResultsPushed().add(m.toolCallId());
                    }
                    sendAndLog(wsTemplate, streamTopic,
                        new MessageToolResultEvent(sessionId, ctx.lastUserMessageId.get(),
                            m.assistantMessageId(),
                            m.toolCallId(), uiPayload, isError),
                        "tool_result id=" + abbreviate(m.toolCallId(), 24)
                            + " len=" + content.length()
                            + " uiPayload=" + abbreviate(uiPayload, 80) + " isError=" + isError);
                }
                MessageRecord rec = newToolMessage(sessionId, m.toolCallId(), content, ctx.lastUserMessageId.get());
                rec.setCreatedAt(ts.toString());
                rec.setSeq(nextSeq(sessionId));   // [seq 排序键] 位置键取号
                messageMapper.insert(rec);
                if (tcUpdate != null) {
                    tcUpdate.setResult(uiPayload);
                    tcUpdate.setIsError(isError);
                    toolCallMapper.update(tcUpdate);
                }
                return;
            }
            if (log.isDebugEnabled()) {
                log.debug("[实时落库] 未处理消息角色: role={} id={}", m.role(), m.id());
            }
        }
    }

    /**
     * [Fix2 2026-09-09 · 对齐 CC yieldMissingToolResultBlocks] 非正常终态收尾：为 {@code state.rawMessages()}
     * 中「含 toolCalls 但缺对应 tool_result」的孤儿 tool_use 补 synthetic is_error tool 消息。此刻 run 已返回
     * 但 appendListener 仍武装 → {@code state.appendMessage} 即触发 {@link #persistAppendedMessage}
     * （Role.tool 分支 → toolCallMapper.update 补写 DB tool_call.result + STOMP 推 MessageToolResultEvent），
     * 根治"被取消/中断/异常收尾的工具卡永久执行中"（历史 F5 复现：DB tool_call.result 恒 null）。
     * 判定与 SessionResumeDeserializer.appendMissingToolResults 同源（全局 toolCallId 集合）。
     *
     * @param state     终态 AgentState
     * @param sessionId 会话 id（数据流日志）
     */
    private void repairOrphanToolResults(AgentState state, String sessionId) {
        var messages = state.rawMessages();
        java.util.Set<String> toolResultIds = new java.util.HashSet<>();
        for (var m : messages) {
            if (m != null && m.toolCallId() != null) {
                toolResultIds.add(m.toolCallId());
            }
        }
        int added = 0;
        for (var m : messages) {
            if (m == null || m.role() != Role.assistant || m.toolCalls() == null) {
                continue;
            }
            for (var tc : m.toolCalls()) {
                if (tc.id() != null && !toolResultIds.contains(tc.id())) {
                    // content 以 "Error" 开头 → persistAppendedMessage Role.tool 分支判 isError=true（对齐既有判定）
                    state.appendMessage(new ChatMessageDto(
                        java.util.UUID.randomUUID().toString(), m.sessionId(), Role.tool, null,
                        "Error: Tool interrupted — no result recorded (user stopped or turn aborted).",
                        null, null, null, null, null, "刚刚", null,
                        tc.id(), m.assistantMessageId(), null,
                        java.util.List.of(), java.util.List.of(), null, false, true));
                    added++;
                }
            }
        }
        if (added > 0) {
            log.info("ChatService 终态孤儿 tool_use 补 synthetic is_error: session={} exit={} 补 {} 条（对齐 CC yieldMissingToolResultBlocks）",
                sessionId, state.exitReason(), added);
        }
    }

    /**
     * 按 id 在 {@code state.injectedQueuedMessages()} 中查找注入的排队 user 消息（原始 value 载体）。
     *
     * <p>实时落库（persistAppendedMessage user 分支）在 append 时点按 m.id() 反查 injected 原始 content
     * —— 落库用原始 value（非 wrapCommandText 包裹文本），与 m.content() 不同。
     */
    private static AgentState.InjectedQueuedMessage injectedQueuedById(AgentState state, String id) {
        if (state == null || id == null) {
            return null;
        }
        List<AgentState.InjectedQueuedMessage> injected = state.injectedQueuedMessages();
        if (injected == null) {
            return null;
        }
        for (AgentState.InjectedQueuedMessage inj : injected) {
            if (inj != null && id.equals(inj.uuid())) {
                return inj;
            }
        }
        return null;
    }

    /**
     * assistant 内容块 JSON（V331 content_blocks 列）· 对齐 CC「一块一行 + apiBlockIndex」。
     *
     * <p>优先用消息自带的 blocks（provider 按 content_block_start 下标采集的真实到达顺序）；
     * 为空则按规范顺序（thinking → text → tool_use）回退。null = 不落块（列 NULL，前端走旧渲染）。
     * ⛔ 本列不进入任何 provider 的请求体。
     */
    private static String contentBlocksJson(com.nexusai.model.session.dto.ChatMessageDto m) {
        return com.nexusai.model.session.dto.MessageContentBlocks.toJson(
            com.nexusai.model.session.dto.MessageContentBlocks.resolve(m));
    }

    /**
     * 末条 assistant 消息的 reasoning（message.complete 事件收口用）。
     *
     * <p>与 {@link AgentState#lastAssistant()} 同向（末向前扫描首个 assistant）取 reasoning，
     * 语义对齐 {@code replayAndPersist} 的 finalReasoning 捕获（:432 {@code finalReasoning = m.reasoning()}）。
     * 此前 MessageCompleteEvent 构造 reasoning 恒传 null → 前端收口消息思考丢失；本方法补上真实值。
     */
    private String lastAssistantReasoning(AgentState state) {
        List<ChatMessageDto> messages = state.rawMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m != null && m.role() == Role.assistant) {
                return m.reasoning();
            }
        }
        return null;
    }

    /**
     * 末条 assistant 消息的推理耗时（message.complete 事件收口用）。
     *
     * <p>与 {@link #lastAssistantReasoning} 同向（末向前扫描首个 assistant）取推理耗时，语义对齐
     * {@code replayAndPersist} 的 finalReasoningDurationMs 捕获（finalReasoningDurationMs = m.reasoningDurationMs()）。
     */
    private Long lastAssistantReasoningDurationMs(AgentState state) {
        List<ChatMessageDto> messages = state.rawMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m != null && m.role() == Role.assistant) {
                return m.reasoningDurationMs();
            }
        }
        return null;
    }

    /**
     * [P3-c] 末条带 usage 的 assistant 消息 usage（message.complete 上下文快照 usage 源）。
     *
     * <p><b>WHY（口径对齐 CC）</b>：上下文「当前用量」= 最后一次 API 调用的 prompt 大小
     * （全量历史 + 工具结果），即<b>最后一条带 usage 的 assistant 消息</b>的 usage —— CC
     * {@code getCurrentUsage()}（tokens.ts:150-177）正是倒序取该条。本方法为该口径的
     * Java 单点：末向前扫描首个 {@code role==assistant && usage != null} 的消息。
     *
     * <p><b>不得用 {@link AgentState#runUsage()}</b>：run 级累计 = 本 run 每条 assistant usage
     * 的<b>累加</b>（N 次 API 调用 prompt 之和），多轮工具 turn 下 ≈N 倍虚高，且与重拉补算
     * （MessageService 单条口径）不一致 → 前端 F5 前后跳变。run 累计只服务 complete.usage
     * （CC result.usage = query 级累计）。
     *
     * <p><b>无匹配 → null</b>（未跑过任何带 usage 的 LLM 调用，如 abort 空跑）：交
     * {@link ContextUsageCalculator#snapshot} 表达为「无 usage 数据」（used=0 + percentLeft 省略），
     * 与「上下文真的空」不混同。
     *
     * @param state 当前 run 的 AgentState
     * @return 末条带 usage 的 assistant 消息 usage；无 → null
     */
    private AgentUsage lastAssistantUsage(AgentState state) {
        if (state == null || state.rawMessages() == null) {
            return null;
        }
        List<ChatMessageDto> messages = state.rawMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m != null && m.role() == Role.assistant && m.usage() != null) {
                return m.usage();
            }
        }
        return null;
    }

    /**
     * 末条 assistant 消息的输出解码耗时（message.complete 事件 usage.decode_ms 收口用）。
     *
     * <p>与 {@link #lastAssistantReasoningDurationMs} 同向（末向前扫描首个 assistant）取
     * {@code decodeMs}，值源 = LlmAgentLoop firstTokenMs 打点（首 SSE content chunk → 流结束
     * 跨度，经 withDecodeMs 挂载）。null = 无计时（NON_NULL 省略，前端 null=无数据）。
     */
    private Long lastAssistantDecodeMs(AgentState state) {
        List<ChatMessageDto> messages = state.rawMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m != null && m.role() == Role.assistant) {
                return m.decodeMs();
            }
        }
        return null;
    }

    /**
     * 末条 assistant 消息（与 {@link AgentState#lastAssistant()} / {@link #lastAssistantReasoning} 同向：
     * 末向前扫描首个非 null assistant）。
     *
     * <p><b>WHY（同源改造）</b>：replayAndPersist final 落库块需取末条 assistant 的真实
     * {@code ChatMessageDto.id}（=turnAssistantId，配合 LlmAgentLoop 纯文本分支 4-参 toMessage 补传），
     * 使 DB 落库 id 与流式 {@code chunk.assistantMessageId} 同源（前端「块 id 匹配 DB」目标域），
     * 而非随机 {@code finalAssistantId = "msg-"+UUID8}。
     *
     * @param state 回放持久化的 AgentState
     * @return 末条非 null assistant ChatMessageDto；无 assistant → null
     */
    private ChatMessageDto lastAssistantMessage(AgentState state) {
        List<ChatMessageDto> messages = state.rawMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessageDto m = messages.get(i);
            if (m != null && m.role() == Role.assistant) {
                return m;
            }
        }
        return null;
    }

    /**
     * [reasoningDurationMs] transcript 双轨写点 · 把 assistant 推理耗时追加到扁平 transcript 文件
     * （SessionStorage.appendReasoningDuration → {@code {type:'reasoning-duration'}} entry）。
     *
     * <p>best-effort：durationMs==null（无 reasoning）/ sessionId==null / messageId==null → 直接
     * return（不记录）；写失败仅 log.warn 中文日志，不阻断 DB 落库（以 DB 为权威，transcript 仅
     * 审计/未来用途）。workspaceDir 传稳定会话绑定项目根
     * （{@code SessionStorage.sessionProjectRoot(sessionId)}），防 getTranscriptPath 双重包裹
     * （SessionStorage.appendReasoningDuration JavaDoc 已标注；⛔ 不得传
     * {@code CwdResolution.getOriginalCwdLayer} —— 随 worktree 重锚 = F1 同型）。
     *
     * @param sessionId           会话 ID（DB 键 "sess-xxx"）
     * @param messageId           产生该推理的 assistant 消息 id
     * @param reasoningDurationMs 推理耗时 ms；null → no-op
     */
    private void appendReasoningDurationToTranscript(String sessionId, String messageId, Long reasoningDurationMs) {
        if (reasoningDurationMs == null || sessionId == null || messageId == null) {
            return;
        }
        try {
            // [F1 2026-09-16] 锚由 CwdResolution.getOriginalCwdLayer（随 worktree 重锚）改为
            //   SessionStorage.sessionProjectRoot（稳定会话绑定项目根）—— flat 主 transcript 的
            //   读侧（CompactConversation.transcriptPathFor / AgentColorCommand.resolveTranscriptPath）
            //   锚 boundProject，写侧若锚 originalCwd 则同一次会话的逐条 entry 会分裂到两个 slug
            //   （实测：sess-afbae75d 的 257 条 reasoning-duration 全落在 worktree slug）。
            //   ⛔ 传 raw 根，不是 sessionProjectDir（后者已派生 ⇒ getTranscriptPath 内再派生一次会双重包裹）。
            Path workspaceDir = Path.of(com.nexusai.application.agent.tool.SessionStorage
                .sessionProjectRoot(sessionId));
            SessionStorage.appendReasoningDuration(workspaceDir, sessionId, messageId, reasoningDurationMs);
        } catch (Exception e) {
            // [S2 · F-10 2026-09-14 · 用户裁定 #6] 日志提为 ERROR（原 WARN）：本 catch 覆盖了
            //   上一行 SessionStorage.sessionProjectRoot(sessionId) 的 fail-loud ⇒ 「项目根解析
            //   失败」会被降级成一条 WARN 且继续走「本 turn 不写 transcript」。分类 = (b) 跳过，
            //   故保留 best-effort 语义（不阻断主流程），但必须 ≥WARN 且如实反映严重度（ERROR）。
            log.error("[ChatService] appendReasoningDurationToTranscript 失败（best-effort 跳过，不阻断主流程）: "
                + "sessionId={} messageId={}", sessionId, messageId, e);
        }
    }

    // Phase 6·s02.6: streamTextChunks / streamReasoningChunks 弃用 (真流式由 LlmAgentLoop 推 STOMP).
    // 保留 stub 避免 LlmAgentLoopTest 引用未定义方法, 后续清理.

    // ─────────────────────────── cancel ───────────────────────────

    public boolean cancelSession(String sessionId, SimpMessagingTemplate wsTemplate) {
        // [S4-FIX] 先接通 loop abort 通道：经 SessionAgentStateRegistry 取在飞主 AgentState
        //   调 state.abortStream()（R28 attach 的 runAbortController.abort('user-cancel')），
        //   使 provider 流消费循环 chunk 边界检查 aborted → CancellationException → done.countDown()
        //   → loop 立即退出（对齐 CC abort('user-cancel') 硬中断，替代原 500ms 协式轮询）。
        //   best-effort：registry 未注入 / 无在飞 state（no-op）不阻塞下方 task.cancel 主路径。
        if (sessionAgentStateRegistry != null && sessionId != null && !sessionId.isBlank()) {
            // [session-id-short] sessionId 已 short 直键 registry（不再 parseSessionUuid）
            AgentState inFlight = sessionAgentStateRegistry.get(sessionId);
            if (inFlight != null) {
                inFlight.abortStream("user-cancel");
                if (log.isInfoEnabled()) {
                    log.info("[S4-FIX] cancelSession: 已 abortStream 在飞 AgentState session={}（abort('user-cancel') → provider 硬断流 → loop 立即退出）",
                        sessionId);
                }
            } else if (log.isDebugEnabled()) {
                log.debug("[S4-FIX] cancelSession: 无在飞 AgentState（registry miss）session={}", sessionId);
            }
        }
        // [可中断 2026-09-04 · CC Esc] abort 会话在飞压缩（manual HTTP /compact）：前端停止键/Esc →
        //   cancelSession 一并打断压缩（摘要 provider 硬断流 → 'Compaction canceled.'，对齐 CC
        //   compact.ts:126）。无在飞压缩 → false no-op（不阻塞 task.cancel 主路径）。
        boolean compactAborted =
            com.nexusai.application.agent.compact.CompactProgressState.abortForSession(sessionId);
        if (compactAborted && log.isInfoEnabled()) {
            log.info("[cancelSession] 已 abort 在飞压缩 session={}（user-cancel → 摘要断流）", sessionId);
        }
        ChatTask task = inProgress.get(sessionId);
        if (task != null) {
            task.cancel.set(true);
        } else if (log.isDebugEnabled()) {
            log.debug("cancelSession: 无在飞 ChatTask（@Async 启动竞态 / run 已结束）——仍推 cancelled 让前端清理 activeStreams");
        }
        // [reflect-blocker + cancel-必达] 终态事件同源（cancelSession 无 state 引用）：会话级 topic 下
        //   取消归属在飞 assistant 消息——取 registry 在飞 state 当前 turn 真实 id（currentAssistantMessageId() =
        //   prepareAssistantMessageId() 结果，与流式 chunk 事件同源），回落 task 占位（无在飞 state 时）。
        //   <b>task==null（@Async 启动竞态 / run 已结束）也发 cancelled + idle</b>：cancel 是用户命令，
        //   必须回确认——否则前端 activeStreams 等 cancelled 事件永久残留（停止键卡死）。幂等：前端
        //   handleSessionDone 按 topic 校验 + 已删则 no-op，重复 cancelled 无害。
        String realCancelAssistantId = task != null ? task.assistantMessageId : null;
        String cancelUserMessageId = task != null ? task.userMessageId : null;
        if (sessionAgentStateRegistry != null && sessionId != null && !sessionId.isBlank()) {
            AgentState inFlight = sessionAgentStateRegistry.get(sessionId);
            String inFlightId = inFlight != null ? inFlight.currentAssistantMessageId() : null;
            if (inFlightId != null) {
                realCancelAssistantId = inFlightId;
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("ChatService: cancelSession 终态事件 assistantId 同源解析 real={} placeholder={} source={}",
                realCancelAssistantId, task != null ? task.assistantMessageId : null,
                (realCancelAssistantId != null && task != null && realCancelAssistantId.equals(task.assistantMessageId))
                    ? "task-placeholder" : "registry-inflight");
        }
        // [streamTopic-session-level] 会话级单 topic（事件仍携带 userMessageId 供前端归组）
        String streamTopic = streamTopic(sessionId);
        sendAndLog(wsTemplate, streamTopic,
            MessageCancelledEvent.of(sessionId, cancelUserMessageId, realCancelAssistantId),
            "cancelled (manual)");
        sendAndLog(wsTemplate, streamTopic,
            SessionStatusEvent.of(sessionId, cancelUserMessageId, "idle"),
            "status=idle (after cancel)");
        log.info("CANCELLED: assistantId={}", realCancelAssistantId);
        // 语义：有实际 ChatTask 被取消 → true；无（@Async 启动竞态 / run 已结束）→ false（事件仍已发，前端可清理）
        return task != null;
    }

    // ─────────────────────────── session 关闭 ───────────────────────────

    /**
     * Phase 4: 关闭 session · 对齐 CC cronScheduler.ts:329 removeSessionCronTasks.
     *
     * <p>调用时机: session 删除/关闭时 (由 {@link com.nexusai.domain.session.SessionService#delete}
     * 在删 DB 前主动调). 同步清理该 session 注册的所有 SESSION-scope schedule 任务 —
     * 内存 sessionJobs 索引 + Quartz job + DB 行. 不影响 DURABLE-scope 任务.
     *
     * <p><b>WHY best-effort</b>: schedule 清理失败 (Quartz 暂时不可用 / 文件锁争用)
     * 不应阻塞 session 删除本身 — 主流程继续, 残留任务下次 fire 时由
     * {@link ScheduleService#deleteAfterFire} 兜底.
     *
     * @param sessionId 要关闭的 session id (null/blank → no-op)
     */
    public void closeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            log.warn("closeSession: sessionId 为空, 跳过关闭清理");
            return;
        }
        // [peer-hold-expiry] 接收方会话关闭/删除 ⇒ 全部待确认来信结转 expired 并逐条通知发送方
        //   （CC 2.1.328 实测硬行为：关闭即结算，不保留待投递）。必须在 teardown 之前做：
        //   beginClosing 只拒新件，不会处理已经 hold 住的 pending。
        settleHeldPeerInboxOnClose(sessionId);
        // [sendmessage-cross-session · B] 先拆跨会话 endpoint（顺序 = 契约 3.7）：
        //   beginClosing 拒新件 → 清未消费 peer 项 → 取消 idle 订阅 → unregister(expectedEpoch)。
        //   放在 Schedule 清理之前：本方法在 SessionService.delete 里于删 DB 前被调用，
        //   而「先拒新件」必须早于任何耗时清理（否则清理窗口内仍可被投递）。
        try {
            teardownPeerEndpoint(sessionId);
        } catch (Exception e) {
            log.error("closeSession: 跨会话 endpoint 注销失败 session={}: {}", sessionId, e.toString(), e);
        }
        if (scheduleService == null) {
            log.warn("closeSession: ScheduleService 未注入, 跳过 Schedule 清理 session={}", sessionId);
            return;
        }
        try {
            int deleted = scheduleService.cleanupBySession(sessionId);
            log.info("CLOSE session={} ScheduleService.cleanupBySession 删除任务数={}", sessionId, deleted);
        } catch (Exception e) {
            // best-effort: 清理失败不阻塞 session 删除主流程
            log.error("closeSession: ScheduleService.cleanupBySession 失败 session={}: {}",
                sessionId, e.toString());
        }
    }

    /**
     * [peer-hold-expiry] 会话关闭/删除 ⇒ 把该会话全部未到终态的待收件结算为 expired。
     *
     * <p>走 {@link com.nexusai.application.agent.messaging.PeerMessageRouter#expireAllHeld}：
     * store 侧逐行条件 UPDATE（与并发 approve/reject 只有一个能改到）并逐条通知发送方。
     * best-effort：结算失败不阻塞会话删除主流程（残留行会在下次读列表时按到期规则再结算）。
     */
    private void settleHeldPeerInboxOnClose(String sessionId) {
        com.nexusai.application.agent.messaging.PeerMessageRouter router =
            peerMessageRouterProvider == null ? null : peerMessageRouterProvider.getIfAvailable();
        if (router == null) {
            log.debug("closeSession: PeerMessageRouter 未注入，跳过待收件结算 session={}", sessionId);
            return;
        }
        try {
            int expired = router.expireAllHeld(sessionId,
                com.nexusai.application.agent.messaging.PeerFailureNotifier.REASON_RECEIVER_CLOSED);
            log.info("CLOSE session={} 待收件结转 expired 条数={}", sessionId, expired);
        } catch (RuntimeException e) {
            log.warn("closeSession: 待收件结转 expired 失败 session={}: {}", sessionId, e.toString());
        }
    }

    /**
     * [session-create] 会话创建后立即登记 live endpoint（空会话也要可被 SendMessage 找到）。
     *
     * <p>普通会话的登记发生在首次起轮（{@link #processUserMessage}）；{@code SessionCreate}
     * 允许「只建会话、不给首条任务」，此时没有起轮 ⇒ 不登记就永远不在
     * {@link com.nexusai.application.agent.messaging.PeerSessionRegistry} 里，
     * SendMessage/ListAgents 都找不到它。本方法给创建路径一个显式登记入口。
     *
     * <p>幂等：已登记时只按 modeVersion 前进更新权限模式（复用 private 实现）。
     * 会话行不存在 → WARN 且不登记（⛔ 不造幽灵会话）。
     *
     * @param sessionId 新建会话 id
     */
    public void ensurePeerEndpointLive(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || peerSessionRegistry == null) {
            return;
        }
        SessionRecord session = sessionMapper.selectOneById(sessionId);
        if (session == null) {
            log.warn("ChatService: ensurePeerEndpointLive 拒绝登记（会话行不存在）session={}", sessionId);
            return;
        }
        String effectivePermissionMode = resolveEffectivePermissionMode(session, null);
        ensurePeerEndpointRegistered(sessionId, session,
            resolvePeerPermissionMode(session, null));
    }

    /**
     * [peer-mode-parity] 登记 endpoint 用的「最终有效权限模式」。
     *
     * <p>统一链（{@link EffectivePermissionModeResolver}）：per-call ?? 会话列 ?? settings
     * （DB 全局 ?? 磁盘）?? default，与发送方 {@code LlmAgentLoop} 的初始模式解析同源。
     * 解析器未注入（非 Spring 单测）⇒ 回落旧的 per-call ?? 会话列（保持既有测试语义）。
     *
     * @param session 会话记录（可 null）
     * @param perCall 本次请求的 per-call 模式（可 null）
     * @return 登记用权限模式（恒非 null）
     */
    private com.nexusai.application.agent.permission.PermissionMode resolvePeerPermissionMode(
            SessionRecord session, String perCall) {
        EffectivePermissionModeResolver resolver = effectivePermissionModeResolver;
        if (resolver != null) {
            return resolver.resolve(session, perCall);
        }
        return com.nexusai.application.agent.permission.PermissionMode.fromString(
            resolveEffectivePermissionMode(session, perCall));
    }

    /**
     * [session-create] 会话标题变化 → 同步 live endpoint 的标题快照。
     *
     * <p>注册表只在登记时存标题快照；自动标题生成 / 用户 /rename 之后若不同步，
     * {@code ListAgents} 与 {@code SendMessage} 的「按标题寻址」会一直显示旧标题
     * （父会话也就无法通过 ListAgents 感知新名字）。地址名由标题派生，同步后自动跟着变。
     *
     * <p>未登记（会话从未起轮 / 已关闭）→ 静默返回：标题仍由 DB 与前端 status topic 承载。
     *
     * @param sessionId 会话 id
     * @param title     新标题
     */
    public void refreshPeerEndpointTitle(String sessionId, String title) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        com.nexusai.application.agent.messaging.PeerSessionRegistry.EndpointHandle handle =
            peerEndpoints.get(sessionId);
        com.nexusai.application.agent.messaging.PeerSessionRegistry registry = peerSessionRegistry;
        if (handle == null || registry == null) {
            return;
        }
        try {
            boolean updated = registry.updateTitle(sessionId, handle.endpointEpoch(), title);
            if (log.isInfoEnabled()) {
                log.info("ChatService: 跨会话 endpoint 标题同步 session={} epoch={} title={} updated={}",
                    sessionId, handle.endpointEpoch(), title, updated);
            }
        } catch (RuntimeException e) {
            log.warn("ChatService: endpoint 标题同步失败 session={}: {}", sessionId, e.toString());
        }
    }

    /**
     * [sendmessage-cross-session · B] 主会话首次成功初始化/恢复 → 登记 live endpoint（幂等）。
     *
     * <p>只在「尚未登记」时 register（每会话一个 epoch，回合之间沿用）；已登记时只按
     * modeVersion 前进更新权限模式（{@link com.nexusai.application.agent.messaging.PeerSessionRegistry#updateMode}），
     * 供入站策略读接收方<b>当前</b>有效模式。⛔ 不从 DB 历史预热；{@code create} 不等于 live。
     *
     * @param sessionId               会话 short id
     * @param session                 会话行（标题快照）
     * @param effectivePermissionMode 本轮<b>最终有效</b>权限模式（已含 settings 回退；非 null）
     */
    private void ensurePeerEndpointRegistered(String sessionId, SessionRecord session,
                                              com.nexusai.application.agent.permission.PermissionMode effectivePermissionMode) {
        com.nexusai.application.agent.messaging.PeerSessionRegistry registry = peerSessionRegistry;
        if (registry == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        com.nexusai.application.agent.permission.PermissionMode mode = effectivePermissionMode != null
            ? effectivePermissionMode : com.nexusai.application.agent.permission.PermissionMode.DEFAULT;
        com.nexusai.application.agent.messaging.PeerSessionRegistry.EndpointHandle handle =
            peerEndpoints.get(sessionId);
        if (handle == null) {
            String projectRoot = null;
            try {
                projectRoot = CwdResolution.getCwd(sessionId);
            } catch (RuntimeException e) {
                log.debug("ChatService: peer endpoint 项目根解析失败（写 null）session={}: {}",
                    sessionId, e.toString());
            }
            try {
                handle = registry.register(new com.nexusai.application.agent.messaging.PeerSessionRegistry
                    .Registration(sessionId, session != null ? session.getTitle() : null,
                        projectRoot, mode, 0L));
                peerEndpoints.put(sessionId, handle);
                peerModeVersions.put(sessionId, 0L);
                log.info("ChatService: 跨会话 endpoint 已登记 session={} epoch={} mode={} title={}"
                        + "（create≠live；启动不预热，按需登记）",
                    sessionId, handle.endpointEpoch(), mode, session != null ? session.getTitle() : null);
            } catch (RuntimeException e) {
                log.warn("ChatService: 跨会话 endpoint 登记失败 session={}: {}", sessionId, e.toString());
            }
            return;
        }
        try {
            long version = peerModeVersions.merge(sessionId, 1L, Long::sum);
            if (!registry.updateMode(sessionId, handle.endpointEpoch(), mode, version)) {
                log.debug("ChatService: peer endpoint 模式更新未生效（代次不符/版本落后）session={} epoch={} "
                        + "mode={} version={}", sessionId, handle.endpointEpoch(), mode, version);
            }
        } catch (RuntimeException e) {
            log.debug("ChatService: peer endpoint 模式更新异常 session={}: {}", sessionId, e.toString());
        }
    }

    /**
     * [peer-heartbeat] 刷新本会话 endpoint 的最近活动时间（{@code lastActivityAt}）。
     *
     * <p><b>WHY</b>：{@code PeerSessionRegistry.heartbeat} 此前无任何调用点 ⇒ 注册后该字段永不前进，
     * ListAgents 无法按「最近活动」排序/展示。每轮开始/结束各刷一次，让列表反映真实活跃度。
     *
     * <p><b>安全</b>：只更新<b>已登记且代次匹配</b>的 endpoint（{@code heartbeat} 内部
     * {@code computeIfPresent} + 代次比较）⇒ 已注销/旧代次 = no-op，不复活端点。异常只记日志，
     * 不影响对话主流程（与标题同步等旁路一致）。
     *
     * @param sessionId 会话 short id
     */
    private void heartbeatPeerEndpoint(String sessionId) {
        com.nexusai.application.agent.messaging.PeerSessionRegistry registry = peerSessionRegistry;
        if (registry == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        com.nexusai.application.agent.messaging.PeerSessionRegistry.EndpointHandle handle =
            peerEndpoints.get(sessionId);
        if (handle == null) {
            return;
        }
        try {
            if (!registry.heartbeat(sessionId, handle.endpointEpoch())) {
                log.debug("ChatService: peer heartbeat 未生效（未登记/代次不符/已注销）session={} epoch={}",
                    sessionId, handle.endpointEpoch());
            }
        } catch (RuntimeException e) {
            log.warn("ChatService: peer heartbeat 失败 session={}: {}", sessionId, e.toString());
        }
    }

    // ═════════════ [2026-11-20 E2E 缺陷 2] 会话记录在 → 按需登记 endpoint ═════════════

    /**
     * 按 sessionId 补登记 endpoint（{@link com.nexusai.application.agent.messaging.PeerEndpointActivator}）。
     *
     * <p><b>产品口径</b>（用户裁定）：会话记录在即可投递并唤醒；只有不存在/已删除才拒。
     * 重启后注册表为空时，收件人解析 miss 会调到这里 → 走<b>同一条</b>登记链
     * （{@link #ensurePeerEndpointLive}：标题快照 + 统一权限模式 + 句柄记账），
     * 因此后续 close/delete 仍能按代次注销，不会留幽灵 endpoint。
     *
     * <p><b>对外经 {@link ChatPeerEndpointActivator} 暴露</b>（本类不实现接口，见类注释）。
     *
     * @param sessionId 目标会话 id
     * @return ACTIVATED / NOT_FOUND（无会话行）/ UNAVAILABLE（不可登记或登记后不可投递）
     */
    public Result activateSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || peerSessionRegistry == null) {
            return Result.UNAVAILABLE;
        }
        SessionRecord session;
        try {
            session = sessionMapper.selectOneById(sessionId);
        } catch (RuntimeException e) {
            log.warn("ChatService.activateSession: 会话行读取失败 session={} err={}", sessionId, e.toString());
            return Result.UNAVAILABLE;
        }
        if (session == null) {
            // 会话表没有软删除列：行不存在 = 从未创建 或 已删除。
            log.info("ChatService.activateSession: 会话记录不存在（已删除/从未创建）session={}", sessionId);
            return Result.NOT_FOUND;
        }
        ensurePeerEndpointLive(sessionId);
        com.nexusai.application.agent.messaging.PeerSessionRegistry.LiveSession live =
            peerSessionRegistry.resolve(sessionId).orElse(null);
        if (live != null && live.accepting() && !live.closing()) {
            log.info("ChatService.activateSession: 已按 DB 记录补登记 endpoint session={} epoch={} mode={}",
                sessionId, live.endpointEpoch(), live.permissionMode());
            return Result.ACTIVATED;
        }
        log.warn("ChatService.activateSession: 会话记录在但无法登记为可投递 endpoint session={}", sessionId);
        return Result.UNAVAILABLE;
    }

    /**
     * 按展示名（会话标题）补登记 endpoint（重启后模型只知道标题时用）。
     *
     * <p>匹配口径与 ListAgents 地址名一致：{@link com.nexusai.application.agent.messaging.PeerAddressing#normalizeName}
     * 后相等。命中多条时全部登记，由解析侧判 AMBIGUOUS（⛔ 不随机挑）。
     *
     * @param name 收件名（原始串）
     * @return ACTIVATED = 至少一个同名会话已可投递；NOT_FOUND = 没有同名会话记录
     */
    public Result activateSessionsByName(String name) {
        String normalized = com.nexusai.application.agent.messaging.PeerAddressing.normalizeName(name);
        if (normalized.isEmpty() || peerSessionRegistry == null) {
            return Result.UNAVAILABLE;
        }
        List<SessionRecord> rows;
        try {
            // 只取两列：标题匹配不需要整行（会话表可能很大）。
            rows = sessionMapper.selectListByQuery(
                QueryWrapper.create().select("id", "title"));
        } catch (RuntimeException e) {
            log.warn("ChatService.activateSessionsByName: 会话表读取失败 name={} err={}", name, e.toString());
            return Result.UNAVAILABLE;
        }
        if (rows == null || rows.isEmpty()) {
            return Result.NOT_FOUND;
        }
        int matched = 0;
        int activated = 0;
        for (SessionRecord row : rows) {
            if (row == null || row.getId() == null
                || !normalized.equals(com.nexusai.application.agent.messaging.PeerAddressing
                    .normalizeName(row.getTitle()))) {
                continue;
            }
            matched++;
            if (activateSession(row.getId()) == Result.ACTIVATED) {
                activated++;
            }
        }
        if (matched == 0) {
            return Result.NOT_FOUND;
        }
        if (activated == 0) {
            return Result.UNAVAILABLE;
        }
        log.info("ChatService.activateSessionsByName: 同名会话已补登记 name={} matched={} activated={}",
            name, matched, activated);
        return Result.ACTIVATED;
    }

    /**
     * [sendmessage-cross-session · B] 注销本会话 endpoint（close / delete 共用同一顺序）。
     *
     * <ol>
     *   <li>{@code beginClosing}：拒新件（发送方看到不可投递），仍可只读展示；</li>
     *   <li>清未消费 peer 队列项（本会话为目标的 peer 项；hold 从不入队，不在此处理）；</li>
     *   <li>取消 idle 订阅：目标退出 → {@code EXITED} 回送仍 live 的源；本会话作为源 → 静默清理；</li>
     *   <li>{@code unregister(sessionId, expectedEpoch)}：代次不符 = no-op（旧轮不会误删新 endpoint）。</li>
     * </ol>
     *
     * @param sessionId 会话 short id
     */
    private void teardownPeerEndpoint(String sessionId) {
        com.nexusai.application.agent.messaging.PeerSessionRegistry.EndpointHandle handle =
            peerEndpoints.remove(sessionId);
        peerModeVersions.remove(sessionId);
        com.nexusai.application.agent.messaging.PeerSessionRegistry registry = peerSessionRegistry;
        if (registry == null) {
            return;
        }
        long epoch;
        if (handle != null) {
            epoch = handle.endpointEpoch();
        } else {
            // [peer-restart] 句柄表 miss 但注册表里仍有本会话（按需登记/旧版本残留）⇒ 按当前代次注销，
            //   否则删除会话后留下幽灵 endpoint（仍被判可投递）。
            com.nexusai.application.agent.messaging.PeerSessionRegistry.LiveSession live =
                registry.resolve(sessionId).orElse(null);
            if (live == null) {
                return;
            }
            epoch = live.endpointEpoch();
            log.info("ChatService: endpoint 句柄缺失，按注册表当前代次注销 session={} epoch={}", sessionId, epoch);
        }
        registry.beginClosing(sessionId, epoch);
        if (notificationQueue != null) {
            try {
                List<NotificationQueue.QueueItem> removed = notificationQueue.removeByFilter(c ->
                    c != null && sessionId.equals(c.sessionId()) && c.peerEnvelope() != null);
                if (removed != null && !removed.isEmpty()) {
                    log.info("ChatService: close/delete 清除未消费 peer 项 session={} 条数={}（beginClosing 之后）",
                        sessionId, removed.size());
                }
            } catch (RuntimeException e) {
                log.warn("ChatService: 清除未消费 peer 项失败 session={}: {}", sessionId, e.toString());
            }
        }
        com.nexusai.application.agent.messaging.PeerIdleSubscriptions subscriptions = peerIdleSubscriptions;
        if (subscriptions != null) {
            try {
                subscriptions.onTargetExit(sessionId, epoch);
                subscriptions.onSourceExit(sessionId, epoch);
            } catch (RuntimeException e) {
                log.warn("ChatService: 取消 idle 订阅失败 session={}: {}", sessionId, e.toString());
            }
        }
        boolean removed = registry.unregister(sessionId, epoch);
        log.info("ChatService: 跨会话 endpoint 已注销 session={} epoch={} removed={}"
                + "（beginClosing → 清 peer 项 → 取消订阅 → unregister）",
            sessionId, epoch, removed);
    }

    // ─────────────────────────── Provider 路由 (Phase A5) ───────────────────────────

    ProviderConfig buildConfigForModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("modelName is blank");
        }
        ModelRecord model = findEnabledModelByName(modelName);
        if (model == null) throw new IllegalStateException("No enabled model for: " + modelName);
        // [embedding-provider 2026-10-26] 对话链路只接受对话类模型：embedding/rerank 模型
        //   被选成会话主模型时，此前会发到 /chat/completions 由服务端报 404/400（用户难懂）。
        //   这里前置成明确 400；向量/重排走各自的服务（EmbeddingService / 未来的 RerankService）。
        if ("embedding".equals(model.getType()) || "rerank".equals(model.getType())) {
            throw new ValidationException("模型 " + model.getName() + " 的类型为 "
                + model.getType() + "，不能用于对话");
        }
        ProviderRecord provider = providerMapper.selectOneById(model.getProviderId());
        if (provider == null) throw new IllegalStateException(
            "Provider " + model.getProviderId() + " not found");
        if (!Boolean.TRUE.equals(provider.getEnabled())) {
            throw new IllegalStateException("Provider " + provider.getId() + " disabled");
        }
        String rawKey = providerService.getDecryptedApiKey(provider.getId());
        if (rawKey == null || rawKey.isBlank()) {
            log.warn("Provider {} no apiKey → mock fallback", provider.getId());
            return ProviderConfig.empty();
        }
        return assembleProviderConfig(provider, rawKey);
    }

    // ───────────────────── codex_oauth 请求装配 (C2c) ─────────────────────

    /** codex_oauth 强制端点：SDK 在其后拼 {@code /responses}（实测实发 {@code POST /backend-api/codex/responses}）。 */
    static final String CODEX_OAUTH_BASE_URL = "https://chatgpt.com/backend-api/codex";

    /** codex CLI 的 originator 标识；ChatGPT 后端按此识别客户端。 */
    static final String CODEX_OAUTH_ORIGINATOR = "codex_cli_rs";

    /**
     * 组装 {@link ProviderConfig} —— 请求装配的单点判据源（C2c）。
     *
     * <p>两种凭据形态：
     * <ul>
     *   <li>{@code api_key}（含 {@code auth_mode} 为 null 的历史行）→ baseUrl 与 extraHeaders
     *       <b>原样</b>，与改造前逐字等价；</li>
     *   <li>{@code codex_oauth} → baseUrl <b>强制</b> {@link #CODEX_OAUTH_BASE_URL}（用户填的
     *       baseUrl 被忽略），并注入 {@code chatgpt-account-id}（accountId 非空时才加）与
     *       {@code originator}。</li>
     *   <li>{@code google_oauth} → 走 {@link ProviderConfigAssembler#forGoogleOAuth}：baseUrl
     *       <b>强制</b> {@code https://cloudcode-pa.googleapis.com}，透传 {@code oauth_project}
     *       （发请求必需），extraHeaders/extraBody 原义保留。</li>
     * </ul>
     *
     * <p><b>为什么复制成 {@code LinkedHashMap}</b>：{@code deserializeHeaders} 解析失败会返回
     * {@code Map.of()}、Jackson 也可能给出不可变视图 ⇒ 直接 {@code put} 会在运行期抛
     * {@link UnsupportedOperationException}。null（未配置）同样需要新建。
     *
     * @param provider 已查出的 provider 行（非 null）
     * @param rawKey   已解析的明文凭据（apiKey 或 OAuth access token）
     */
    static ProviderConfig assembleProviderConfig(ProviderRecord provider, String rawKey) {
        boolean codexOauth = ProviderService.AUTH_MODE_CODEX_OAUTH.equals(provider.getAuthMode());
        Map<String, String> baseHeaders = ProviderService.deserializeHeaders(provider.getExtraHeaders());
        if (ProviderConfigAssembler.isGoogleOAuth(provider.getAuthMode())) {
            // Google 订阅：baseUrl 强制 cloudcode-pa（用户填的不参与）+ project 同行透传；
            // extraHeaders 原义保留。provider 级无 extraBody（那是 models.extra_body）。
            return ProviderConfigAssembler.forGoogleOAuth(rawKey, provider.getOauthProject(),
                baseHeaders, Map.of());
        }
        if (!codexOauth) {
            return new ProviderConfig(provider.getBaseUrl(), rawKey, baseHeaders);
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (baseHeaders != null) {
            headers.putAll(baseHeaders);
        }
        String accountId = provider.getOauthAccountId();
        if (accountId != null && !accountId.isBlank()) {
            headers.put("chatgpt-account-id", accountId);
        }
        headers.put("originator", CODEX_OAUTH_ORIGINATOR);
        return new ProviderConfig(CODEX_OAUTH_BASE_URL, rawKey, headers);
    }

    String providerTypeForModel(String modelName) {
        ModelRecord model = findEnabledModelByName(modelName);
        if (model == null) return "openai_compatible";
        ProviderRecord provider = providerMapper.selectOneById(model.getProviderId());
        if (provider == null || provider.getType() == null) return "openai_compatible";
        return provider.getType();
    }

    private ModelRecord findEnabledModelByName(String modelName) {
        // W1-2: 统一走全名解析器（providerName/modelName 联合查, 无 / 回退按 name 查第一条）
        return ModelNameResolver.resolve(modelMapper, providerMapper, modelName);
    }

    // ─────────────────────────── Model 解析（读时唯一主链） ───────────────────────────

    /**
     * [V44] 有效初始权限模式 = per-call ?? 会话 override。
     *
     * <p><b>WHY（规则九 · 测试验证意图）</b>：Web 多会话无 appState 单例，权限模式需要三态链
     * 「会话 override ?? 全局 default」——会话级覆盖落在 {@code sessions.permission_mode} 列
     * （V44），per-call（HTTP 请求体 {@code SendMessageRequest.permissionMode}）恒胜会话 override。
     * 两者共享 CLI 槽（{@code RunRequest.permissionModeCli} → {@code InitialPermissionModeResolver}
     * 链第 2 优先级，恒胜 settings 槽），故此处把「per-call 胜出」后的值直接喂给
     * {@code RunRequest.permissionModeCli}，即实现「会话初始化传 permissionModeCli」。
     *
     * <p><b>回落</b>：两者均 null → 返回 null → resolver 回落 settings 槽（DB 全局
     * {@code settings.permission_mode} → 磁盘 settings.json defaultMode → default）。
     *
     * <p><b>[批 A4b] 可见性 public</b>：队列 drain 侧 {@code CronIdleExecutor.runAgentLoop} 必须以
     * <b>同一判据</b>解析会话选定模式（「同一能力两套判据」是本仓已登记的残留 R7 型缺陷）。故本方法
     * 从 package-private 提升为 {@code public static}，由 drain 侧直调（无 per-call ⇒ 传 null）。
     *
     * @param session 会话记录（可能为 null，null 时跳过会话层 override）
     * @param perCallPermissionMode HTTP 请求体携带的 permissionMode（可能为 null）
     * @return 生效的 CC 权限模式串；无 per-call 且无会话 override → null（回落全局）
     */
    public static String resolveEffectivePermissionMode(SessionRecord session, String perCallPermissionMode) {
        if (perCallPermissionMode != null) {
            return perCallPermissionMode;
        }
        return session != null ? session.getPermissionMode() : null;
    }

    /**
     * 跨文档唯一读时解析符号：四层链解析本次会话实际使用的 model 名（恒不 null）。
     *
     * <p>优先级：1) 请求体 modelName → 2) 会话 override → 3) settings mainModelName → 4) DEFAULT_MODEL。
     * 对齐 CC 读时 model 解析（doc-b §2.3 / doc-c §3.2 权威版），禁另起 resolveRuntimeModel。
     *
     * @param session 会话记录（可能为 null，null 时跳过会话层）
     * @param reqModelName 请求体携带的 model 名（可能为 null/blank）
     * @return 解析出的 model 名（恒非 null 非 blank）
     */
    String resolveModelNameForSession(SessionRecord session, String reqModelName) {
        // 1) 请求体 modelName 优先
        if (reqModelName != null && !reqModelName.isBlank()) {
            return reqModelName;
        }
        // 2) 会话 override
        if (session != null && session.getModelName() != null && !session.getModelName().isBlank()) {
            return session.getModelName();
        }
        // 3) settings mainModelName → model 名
        String fromSettings = resolveSettingsModelName();
        if (fromSettings != null) return fromSettings;
        // 4) 默认
        return DEFAULT_MODEL;
    }

    /**
     * [P-26] fallback 模型 ≠ 主模型 同步校验 · 对齐 CC main.tsx:1336-1340
     * （read 自验：{@code if (fallbackModel && options.model && fallbackModel === options.model)}
     * → stderr {@code 'Error: Fallback model cannot be the same as the main model. Please specify
     * a different model for --fallback-model.'} + exit(1)）。
     *
     * <p>CC 在 CLI 启动期校验；Java 按调用传入（SendMessageRequest.fallbackModel），等效校验点
     * 落 HTTP 请求体层（决策 P-26：两入口同步 400）。主模型取 {@link #resolveModelNameForSession}
     * 四层链解析的生效值（req.modelName → session override → settings → DEFAULT_MODEL），
     * 与 CC {@code options.model}（解析后的主模型）语义一致。
     *
     * <p>仅在双值均非空且相等时拒绝（CC {@code fallbackModel && options.model &&} 短路语义）；
     * 单侧 null / 空白放行。异常类型 {@link ValidationException}（GlobalExceptionHandler:50-54
     * → 400；plan 原拟 IllegalArgumentException，但项目 400 映射惯例为 ValidationException，
     * 偏差见 concerns）。
     *
     * @param sessionId 会话 ID（解析 session override 用；session 不存在 → 跳过会话层）
     * @param req       请求体（取 modelName + fallbackModel；null → 无校验）
     * @throws ValidationException 当 fallbackModel 与生效主模型非空且相等
     */
    public void validateFallbackModelDistinct(String sessionId, SendMessageRequest req) {
        String fallbackModel = req != null ? req.fallbackModel() : null;
        if (fallbackModel == null || fallbackModel.isBlank()) {
            return;
        }
        SessionRecord session = sessionMapper.selectOneById(sessionId);
        String mainModel = resolveModelNameForSession(session, req != null ? req.modelName() : null);
        if (mainModel != null && !mainModel.isBlank() && mainModel.equals(fallbackModel)) {
            if (log.isDebugEnabled()) {
                log.debug("ChatService: fallback 模型与主模型相同被拒 (session={}, model={}) · CC main.tsx:1336-1340",
                    sessionId, mainModel);
            }
            throw new ValidationException(
                "Fallback model cannot be the same as the main model. Please specify a different model for --fallback-model.");
        }
    }

    /**
     * [app-selection] 把本轮 {@code selectedApps} 并入 requestExtras（base TUC → per-turn TUC → 工具层）。
     *
     * <p>语义：null ⇒ 未指定（原样返回，零行为变化）；非 null（含空列表）⇒ 写入
     * {@link com.nexusai.application.agent.tool.SessionToolVisibility#SELECTED_APPS_KEY}。
     * 空列表是有效值（显式什么都不选），不能被当成 null 丢掉。
     *
     * @param extras       原 requestExtras（可 null）
     * @param selectedApps 本轮选中应用（MCP server 名 / 内置 key；可 null）
     * @return 合并后的不可变 map（无变化时返回原引用）
     */
    static java.util.Map<String, Object> withSelectedApps(java.util.Map<String, Object> extras,
                                                         java.util.List<String> selectedApps) {
        if (selectedApps == null) {
            return extras;
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (extras != null) {
            out.putAll(extras);
        }
        java.util.List<String> normalized = selectedApps.stream()
            .filter(java.util.Objects::nonNull)
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .toList();
        out.put(com.nexusai.application.agent.tool.SessionToolVisibility.SELECTED_APPS_KEY,
            java.util.List.copyOf(normalized));
        return java.util.Map.copyOf(out);
    }

    /**
     * 读取 settings 单例的 mainModelName 并解析成 model 名（异常吞并 → 回落 null）。
     *
     * <p>继承原 SessionService.resolveDefaultModelName（已删除，语义迁移至此）的 try/catch + log.warn 吞并防御：
     * settingsMapper.selectOneById 异常不向上传播出 processUserMessage 的 async 线程（否则无 catch 静默失败），
     * 而是 catch 后返回 null → 主链回落 DEFAULT_MODEL。
     * [R-1 P0 修复] settings 存全名/裸名（V28 RENAME main_model_id→main_model_name），走
     * {@link ModelNameResolver#resolve} 全名反查（providerName/modelName 联合查，无 / 回退按 name 查，
     * 对齐 CronIdleExecutor:546-548）；不再按 models.id selectOneById 直查——settings 存的是名字而非 id，
     * id 直查恒 miss → 主循环恒回落 DEFAULT_MODEL(mock-fast)。
     *
     * @return settings mainModelName 对应的 model 名；settings 不存在 / mainModelName 空 / 解析失败时返回 null
     */
    private String resolveSettingsModelName() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SETTINGS_SINGLETON_ID);
            if (s == null || s.getMainModelName() == null || s.getMainModelName().isBlank()) {
                return null;
            }
            // [R-1 P0 修复] settings 存全名/裸名 → 全名反查而非 id 直查（对齐 CronIdleExecutor.resolveMainModelName:546-548）
            ModelRecord m = ModelNameResolver.resolve(modelMapper, providerMapper, s.getMainModelName());
            // [2026-10-22 绑定不漂移] 返回**全名**（provider/model）而不是裸名：下游 buildConfigForModel /
            //   providerTypeForModel 会再解析一次，裸名走「按 name 取第一条」兼容路径，可能换到另一个
            //   provider 的同名模型（实测夜间落到 ds-zcw-openai 的失效 key，整轮 401）。
            String name = (m != null && Boolean.TRUE.equals(m.getEnabled()))
                ? ModelNameResolver.toFullName(providerMapper, m) : null;
            // [W2-2] 中档（主模型）解析命中数据流日志 · CC getMainLoopModel settings 层（model.ts:92-98）
            if (log.isDebugEnabled()) {
                log.debug("[ChatService] 中档主模型 settings.mainModelName 全名反查: raw={} → name={}",
                    s.getMainModelName(), name);
            }
            return name;
        } catch (Exception e) {
            log.warn("resolveSettingsModelName failed: {}", e.toString());
            return null;
        }
    }

    /**
     * 降级模型解析：请求体 fallbackModel 优先，空则回落 settings.fallbackModelName（前端设置页可配）。
     * 解析结果与主模型相同则忽略（返回 null，不降级——避免 RetryOptions fallback==main 的退化语义）。
     *
     * @param mainModel  生效主模型名（恒非 null）
     * @param reqFallback 请求体 fallbackModel（可 null/blank）
     * @return 生效 fallback 模型名；无 / 与主模型相同 → null
     */
    private String resolveEffectiveFallbackModel(String mainModel, String reqFallback) {
        String fb = (reqFallback != null && !reqFallback.isBlank())
            ? reqFallback
            : resolveFallbackModelName();
        if (fb == null || fb.isBlank() || fb.equals(mainModel)) {
            return null;
        }
        if (log.isDebugEnabled()) {
            log.debug("[F4] 降级模型生效: fallback={} main={}", fb, mainModel);
        }
        return fb;
    }

    /**
     * 读取 settings 单例的 fallbackModelName（前端设置页配置的全局降级模型）。
     * 异常吞并 → 回落 null（不降级）；null/blank → null。
     */
    private String resolveFallbackModelName() {
        try {
            SettingsRecord s = settingsMapper.selectOneById(SETTINGS_SINGLETON_ID);
            if (s == null || s.getFallbackModelName() == null || s.getFallbackModelName().isBlank()) {
                return null;
            }
            return s.getFallbackModelName();
        } catch (Exception e) {
            log.warn("resolveFallbackModelName failed: {}", e.toString());
            return null;
        }
    }

    // ─────────────────────────── 标题生成 ───────────────────────────

    /**
     * [title-two-phase] 第一次总结 · 用户提问落库后立即用**该条用户消息**生成/更新标题。
     *
     * <p>触发点：{@link #processUserMessage} 在 slash 非查询型分支之后（此时 controller 已
     * {@code createUserMessage} 落库）。**fire-and-forget**：提交到 chatExecutor 虚拟线程，失败只
     * 记 WARN，不阻塞发送主流程、不影响对话。
     *
     * <p>资格：{@code titleExplicit ∈ {null, 0}} 且标题仍是默认占位 —— 已有自动标题时不重刷（避免
     * 每条提问都把标题改一遍）；用户 /rename（=1）与轮末刷新后（=2）永不覆盖。
     *
     * <p>与第二次的竞态由 {@link #titleWriteLock} + 锁内重读保证：若轮末刷新先完成（=2），本次迟到的
     * 首条摘要会被丢弃，不会把完整标题回退成一句话摘要。
     */
    private void startImmediateTitleGeneration(String sessionId, String userMessageId,
                                               String userContent, SimpMessagingTemplate wsTemplate) {
        if (sessionId == null || userContent == null || userContent.isBlank()) {
            return;
        }
        Runnable job = () -> generateTitleFromUserMessage(sessionId, userMessageId, userContent, wsTemplate);
        Executor executor = titleExecutor;
        if (executor != null) {
            try {
                executor.execute(job);
                return;
            } catch (Exception e) {
                // 执行器拒绝（如关闭中）→ 回落 commonPool，仍保持异步不阻塞发送
                log.warn("[title-two-phase] 即时标题任务提交失败，回落 CompletableFuture session={}: {}",
                    sessionId, e.toString());
            }
        }
        CompletableFuture.runAsync(job);
    }

    /** [title-two-phase] 第一次总结的任务体（在异步线程执行；异常自吞并留痕，不向对话主链传播）。 */
    private void generateTitleFromUserMessage(String sessionId, String userMessageId,
                                              String userContent, SimpMessagingTemplate wsTemplate) {
        try {
            SessionRecord snapshot = sessionMapper.selectOneById(sessionId);
            if (snapshot == null) {
                log.warn("[title-two-phase] 第一次总结跳过：会话不存在 session={}", sessionId);
                return;
            }
            if (!isAutoTitleEligible(snapshot)
                    || !isDefaultTitle(snapshot.getTitle(), snapshot.getModelName())) {
                if (log.isDebugEnabled()) {
                    log.debug("[title-two-phase] 第一次总结跳过：标题非默认或已停闸 session={} explicit={} title={}",
                        sessionId, snapshot.getTitleExplicit(), snapshot.getTitle());
                }
                return;
            }
            String fastModelName = modelConfigResolver.resolveFastModelName("claude-haiku-4-5-20251001");
            if (fastModelName == null) {
                if (log.isDebugEnabled()) {
                    log.debug("[title-two-phase] 第一次总结跳过：fastModelName 未配置 session={}", sessionId);
                }
                return;
            }
            String newTitle = generateTitleText(userContent, fastModelName, sessionId);
            synchronized (titleWriteLock(sessionId)) {
                // 锁内重读：与轮末第二次刷新 / 用户 /rename 的写入串行，按最新状态重新判资格
                SessionRecord latest = sessionMapper.selectOneById(sessionId);
                if (latest == null || !isAutoTitleEligible(latest)
                        || !isDefaultTitle(latest.getTitle(), latest.getModelName())) {
                    if (log.isDebugEnabled()) {
                        log.debug("[title-two-phase] 第一次总结丢弃（已被第二次刷新或 /rename 抢先）session={} explicit={}",
                            sessionId, latest != null ? latest.getTitleExplicit() : null);
                    }
                    return;
                }
                boolean ok = applyGeneratedTitle(latest, newTitle, 0, userMessageId, wsTemplate);
                log.info("[ChatService] 标题第一次总结（提问即时）{} session={} title={}",
                    ok ? "成功" : "失败（保持原标题与 titleExplicit 不变，可重试）",
                    sessionId, latest.getTitle());
            }
        } catch (Exception e) {
            // 显式留痕但不影响对话（fire-and-forget 的唯一职责是标题）
            log.warn("[title-two-phase] 第一次总结失败（不影响对话） session={}: {}", sessionId, e.toString());
        }
    }

    /**
     * [title-two-phase] 第二次总结 · 本轮结束后用**完整会话内容**刷新标题并置 {@code titleExplicit=2}。
     *
     * <p>与旧 count3 的差别：不再要求 {@code userCount>=3} —— 本轮结束即刷新（第一次已由
     * {@link #startImmediateTitleGeneration} 用首条提问生成，这里覆盖它）。**停闸语义不变**：
     * 成功置 2 后后续轮次（及第一次总结）都不再自动刷新，避免每轮刷。
     *
     * <p>失败（回落"新会话"占位）不落库不置位，保持可重试；{@code titleExplicit=1}（/rename）永不覆盖。
     */
    private void refreshTitleAfterTurn(String sessionId, String userMessageId,
                                       String assistantFinalContent, SimpMessagingTemplate wsTemplate) {
        try {
            SessionRecord snapshot = sessionMapper.selectOneById(sessionId);
            if (snapshot == null) {
                log.warn("[title-two-phase] 第二次总结跳过：会话不存在 session={}", sessionId);
                return;
            }
            if (!isAutoTitleEligible(snapshot)) {
                if (log.isDebugEnabled()) {
                    log.debug("[title-two-phase] 第二次总结跳过：显式命名或已刷新 session={} explicit={}",
                        sessionId, snapshot.getTitleExplicit());
                }
                return;
            }
            String fastModelName = modelConfigResolver.resolveFastModelName("claude-haiku-4-5-20251001");
            if (fastModelName == null) {
                if (log.isDebugEnabled()) {
                    log.debug("[title-two-phase] 第二次总结跳过：fastModelName 未配置 session={}", sessionId);
                }
                return;
            }
            String convText = extractConversationTextTail(sessionId);
            String input = (convText != null && !convText.isBlank())
                ? convText
                : (assistantFinalContent != null && !assistantFinalContent.isBlank() ? assistantFinalContent : "(无内容)");
            String newTitle = generateTitleText(input, fastModelName, sessionId);
            synchronized (titleWriteLock(sessionId)) {
                // 锁内重读：本轮期间用户可能 /rename（=1），或被并发的第一次总结写入（=0 仍可刷新）
                SessionRecord latest = sessionMapper.selectOneById(sessionId);
                if (latest == null || !isAutoTitleEligible(latest)) {
                    if (log.isDebugEnabled()) {
                        log.debug("[title-two-phase] 第二次总结跳过：锁内最新状态已停闸 session={} explicit={}",
                            sessionId, latest != null ? latest.getTitleExplicit() : null);
                    }
                    return;
                }
                boolean ok = applyGeneratedTitle(latest, newTitle, 2, userMessageId, wsTemplate);
                log.info("[ChatService] 标题第二次总结（轮末完整内容）{} session={} title={}",
                    ok ? "成功（titleExplicit=2，不再自动刷新）" : "失败（保持原标题与 titleExplicit 不变，可重试）",
                    sessionId, latest.getTitle());
            }
        } catch (Exception e) {
            log.warn("[title-two-phase] 第二次总结失败（不影响对话） session={}: {}", sessionId, e.toString());
        }
    }

    /** [title-two-phase] 自动标题资格 = 未显式命名（非 1）且未自动刷新（非 2）。 */
    private static boolean isAutoTitleEligible(SessionRecord session) {
        Integer titleExplicit = session.getTitleExplicit();
        return titleExplicit == null || titleExplicit == 0;
    }

    /**
     * [title-cc-align] 标题生成（对齐 CC initReplBridge.ts:349-378 onUserMessage 的 count1+count3
     *   触发语义 + REPL.tsx:2661-2699 haikuTitleAttemptedRef 一次性）。
     *
     * <p>触发条件（userCount = title-worthy 用户消息计数，role=user 且 is_meta 非 1 且 content 非空；
     *   count1 输入 = 首条 title-worthy 用户消息原文，count3 输入 = 完整会话文本尾部 1000 字符）：
     * <ul>
     *   <li><b>count1</b>：userCount>=1 && titleExplicit==0 && isDefaultTitle（title 仍默认 = count1
     *       未成功 / 未显式命名）——对齐 CC {@code count===1 && !hasTitle}（initReplBridge.ts:355-358）</li>
     *   <li><b>count3</b>：userCount>=3 && titleExplicit==0（未显式命名（非 1）且未刷新（非 2）才刷新）
     *       ——对齐 CC {@code userMessageCount === 3} → extractConversationText 全会话尾部
     *       （sessionTitle.ts:33-54 MAX_CONVERSATION_TEXT=1000，tail-slice 最近上下文优先）</li>
     * </ul>
     * 两者<b>并列判断</b>（非 else）：userCount==1 只走 count1；==2 走 count1；>=3 若 title 仍默认
     * 先补 count1 再 count3（聚合兜底，防批量跳变越过 3 不触发，反射器 MAJOR-3 定死）。显式 /rename
     * （titleExplicit==1，SessionService.update 置位）永不自动覆盖。
     *
     * <p>覆盖规则：count1 成功置 titleExplicit=0（仍可被 count3 进化，对齐 CC count1 生成 → count3
     *   覆盖自动 title）；count3 成功置 titleExplicit=2（已自动刷新，不再重复刷新，对齐 CC count>=3
     *   后回调停 done）。生成失败落"新会话"占位（titleExplicit 不变）→ 后续收口按条件重试。
     *
     * <p>public 化：CronIdleExecutor 收口补 title 生成（busy-queued / cron / task-notification 轮末
     *   同样触发，对齐 CC 所有路径汇聚 onQuery 都会检查 title）。
     *
     * @param session               会话记录（调用方已从 DB 载入）
     * @param userMessageId         该轮 user 消息 id（SessionTitleEvent 归属；cron 场景 cmd.uuid() 可 null）
     * @param assistantFinalContent 该轮 assistant 最终内容（保留参数，暂未用于输入）
     * @param wsTemplate            STOMP 出站模板（status topic 推送）
     */
    public void maybeGenerateTitle(SessionRecord session, String userMessageId,
                                   String assistantFinalContent, SimpMessagingTemplate wsTemplate) {
        try {
            String currentTitle = session.getTitle();
            // [联调修复] 对齐 CC initReplBridge.ts:299-336「非显式命名可被自动生成覆盖」：前端创建会话
            //   传占位标题（'新会话' 等）不等同于用户显式 /rename → 一律视为默认，允许摘要生成替换。
            //   CC 侧显式命名（/rename）有内存标记；Java 端以 title_explicit 列（V66）三态承载。
            boolean looksLikeDefault = isDefaultTitle(currentTitle, session.getModelName());
            Integer titleExplicit = session.getTitleExplicit();
            // [FIX-1 对抗核验 MAJOR] 自动生成资格 = 未显式命名（非 1）且未自动刷新（非 2）——
            //   旧 explicitBlocked 只拦 1 不拦 2：count3 成功置 2 后下一收口又满足条件 → 每轮重复刷新。
            //   对齐 plan §3.4.2 + CC initReplBridge.ts:377「return userMessageCount >= 3 后停 done」。
            boolean autoEligible = titleExplicit == null || titleExplicit == 0;
            // [title-cc-align] title-worthy 用户消息计数替代 messageCount（后者混入 system 计数，长任务
            //   首轮工具/system 消息多 → 快速超 2 永不生成；对齐 CC onUserMessage userMessageCount
            //   initReplBridge.ts:349-352）
            int userCount = countTitleWorthyUserMessages(session.getId());
            boolean doCount1 = userCount >= 1 && autoEligible && looksLikeDefault;
            boolean doCount3 = userCount >= 3 && autoEligible;
            if (!doCount1 && !doCount3) return;

            String fastModelName = modelConfigResolver.resolveFastModelName("claude-haiku-4-5-20251001");
            if (fastModelName == null) {
                // [G-9] 弱档(小快)模型统一委托 ModelConfigResolver.resolveFastModelName（②weak→③haiku45，
                //   不回退主模型）；未配置 → 跳过生成，log.debug 披露（不静默，对齐 CC getSmallFastModel
                //   model.ts:36-38 缺失语义）
                if (log.isDebugEnabled()) {
                    log.debug("[ChatService] 标题生成跳过：fastModelName 未配置（弱档小快模型缺失，"
                            + "对齐 CC getSmallFastModel model.ts:36-38）session={} userCount={}",
                        session.getId(), userCount);
                }
                return;
            }
            // count1（title 仍默认）→ 首条 title-worthy 用户消息输入；成功置 titleExplicit=0（仍可被 count3 进化）
            if (doCount1) {
                String userContent = extractFirstUserContent(session.getId());
                String input = userContent != null ? userContent : "(无内容)";
                boolean ok = applyGeneratedTitle(session, generateTitleText(input, fastModelName, session.getId()),
                    0, userMessageId, wsTemplate);
                if (log.isInfoEnabled()) {
                    log.info("[ChatService] 标题 count1 生成{} session={} userCount={} title={}",
                        ok ? "成功" : "失败（保持原标题与 titleExplicit 不变，可重试）",
                        session.getId(), userCount, session.getTitle());
                }
            }
            // count3 → 完整会话文本尾部 1000 字符输入；成功置 titleExplicit=2（已自动刷新，不再重复刷新）
            if (doCount3) {
                String convText = extractConversationTextTail(session.getId());
                String input = (convText != null && !convText.isBlank()) ? convText : "(无内容)";
                boolean ok = applyGeneratedTitle(session, generateTitleText(input, fastModelName, session.getId()),
                    2, userMessageId, wsTemplate);
                if (log.isInfoEnabled()) {
                    log.info("[ChatService] 标题 count3 刷新{} session={} userCount={} title={}",
                        ok ? "成功" : "失败（保持原标题与 titleExplicit 不变，可重试）",
                        session.getId(), userCount, session.getTitle());
                }
            }
        } catch (Exception e) {
            log.error("maybeGenerateTitle failed", e);
        }
    }

    /**
     * [title-cc-align] 生成标题文本 · 对齐 CC sessionTitle.ts:79-129 generateSessionTitle
     *   （SESSION_TITLE_PROMPT 3-7 words sentence case + JSON {title} 结构化输出；异常 → "新会话" 占位，
     *   never rejects 语义）。提取自原 maybeGenerateTitle 生成段，count1/count3 共用。
     *
     * @return 非 null 非 blank 的标题（生成失败回落"新会话"占位）
     */
    private String generateTitleText(String input, String fastModelName, String sessionId) {
        ProviderConfig config;
        try {
            config = buildConfigForModel(fastModelName);
        } catch (Exception e) {
            config = ProviderConfig.empty();
        }
        String prompt = "用 5-10 个字总结: " + input;
        String newTitle;
        try {
            // [align-cc 2026-08-25] 对齐 CC sessionTitle.ts SESSION_TITLE_PROMPT（3-7 words + sentence case
            //   + 好/坏例子 + JSON {title} 结构化输出）——旧 prompt「用 5-10 个字总结」无约束，LLM 自由发挥
            //   输出对话文本（实测 title="一切是否已然终结？"/"请提供项目描述..."）。
            String titlePrompt = "Generate a concise, sentence-case title (3-7 words) that captures the main topic "
                + "or goal of this coding session. The title should be clear enough that the user recognizes the "
                + "session in a list. Use sentence case: capitalize only the first word and proper nouns.\n\n"
                + "Return JSON with a single \"title\" field.\n\n"
                + "Good examples:\n{\"title\": \"Fix login button on mobile\"}\n{\"title\": \"Add OAuth authentication\"}\n"
                + "{\"title\": \"Debug failing CI tests\"}\n{\"title\": \"Refactor API client error handling\"}\n\n"
                + "Bad (too vague): {\"title\": \"Code changes\"}\n"
                + "Bad (too long): {\"title\": \"Investigate and fix the issue where the login button does not respond on mobile devices\"}\n"
                + "Bad (wrong case): {\"title\": \"Fix Login Button On Mobile\"}";
            // [language 2026-09-04] 标题语言跟随 settings.language(auto → LanguageResolver 按时区解析成
            //   语言显示名)。已配置 → 追加"用 {语言} 输出标题"(解决中文会话出英文标题)。null(未配置)→ 原样。
            String titleLanguage = resolveTitleLanguage();
            if (titleLanguage != null) {
                titlePrompt = titlePrompt + "\nOutput the title in " + titleLanguage + ".";
            }
            var titleSchema = JSON.createObjectNode();
            titleSchema.put("type", "object");
            titleSchema.putObject("properties").putObject("title").put("type", "string");
            titleSchema.putArray("required").add("title");
            // [S1-T7] agent 归因上下文 = **显式 null（(b) 类「本就不需要」）**，原读
            //   已删的 ambient 归因读 ambient 已删（会话态不得经 ThreadLocal 读）。
            //   判据（读 CC 真源 + 本仓调用链）：auto_title 是**会话标题生成**的辅助侧信道调用，
            //   在 ChatService 的 HTTP/命令线程上发起，不处于任何 agent 执行链内 ⇒ 归因上下文
            //   在本路径**结构上不存在**（CC 侧同处亦无 subagent ALS 作用域）；显式 null 保留
            //   CC agentContext.ts:170「无 invokingRequestId」语义。
            //   ⚠️ 每次调用都发 WARN（非一次性闸）——一次性闸会让多会话下第 2 个会话的缺值不可观测。
            //   （[usage-gateway] generateTitleText 现接收显式 sessionId 形参：**只用于旁路调用记账归属**，
            //    不改变 agentContext 语义 —— auto_title 结构上仍无 agent 执行链，agentContext 恒 null）
            log.warn("ChatService auto_title agent 归因上下文显式为空 (null)"
                + "（会话标题生成无 agent 执行链 · (b) 类本就不需要）");
            LlmProvider.ChatRequestOptions options = new LlmProvider.ChatRequestOptions(
                List.of(), null, LlmProvider.ChatRequestOptions.OutputFormat.jsonSchema(titleSchema),
                null, null, "auto_title", null, null, null, null, null, null, null, null, null, null);
            // [usage-gateway] 旁路标题生成改走统一旁路客户端（调用+记账）：归属 sessionId 取自唯一调用方
            //   maybeGenerateTitle 透传的 session.getId()（本方法自身无会话上下文，故显式形参传入；
            //   真实 sessionId，非伪造）。类别 SIDE_CALL · 标签 title-generation。返回值语义（文本）不变。
            String titleJson = sideCallClient.chat(config, fastModelName, titlePrompt, prompt, options,
                LlmSideCallClient.SideCallUsage.inSession(sessionId, null,
                    UsageCategory.SIDE_CALL, "title-generation"));
            newTitle = (titleJson != null && !titleJson.isBlank())
                ? JSON.readTree(titleJson).path("title").asText(null) : null;
        } catch (Exception ex) {
            log.warn("Title failed: {}", ex.getMessage());
            newTitle = "新会话";
        }
        if (newTitle != null) {
            newTitle = newTitle.trim().replaceAll("^[\"']|[\"']$", "");
            if (newTitle.length() > 30) newTitle = newTitle.substring(0, 30) + "...";
            if (newTitle.isBlank()) newTitle = "新会话";
        } else newTitle = "新会话";
        return newTitle;
    }

    /**
     * [language 2026-09-04] 读 settings.language(auto → LanguageResolver 按时区解析)得标题语言显示名。
     *   读失败 / 未配置 → null(标题 prompt 不加语言要求,沿用英文 prompt)。
     */
    private String resolveTitleLanguage() {
        try {
            com.nexusai.repository.settings.entity.SettingsRecord s =
                settingsMapper.selectOneById(SETTINGS_SINGLETON_ID);
            if (s == null) {
                return null;
            }
            return com.nexusai.application.agent.prompt.LanguageResolver.resolve(s.getLanguage());
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[ChatService] resolveTitleLanguage 读 settings.language 失败(标题仍按原 prompt 生成): {}",
                    e.getMessage());
            }
            return null;
        }
    }

    /**
     * [title-cc-align] 应用生成的标题并推 status topic · titleExplicit 按生成轮次置位
     * （count1→0 可进化 / count3→2 已刷新停止）。
     *
     * <p>[FIX-2 对抗核验 MINOR] 成功判定：generateTitleText 失败回落"新会话"占位
     * （isDefaultTitle 判 true）→ 不落库不置位，保持原 title 与 titleExplicit 不变 ——
     *   否则 count3 失败置 titleExplicit=2 会锁死重试（plan §3.4.6「失败 titleExplicit 不变」），
     *   且可能用占位标题覆写已有自动标题。
     *
     * @return true=生成成功已落库；false=生成失败（回落占位，保持原状态可重试）
     */
    private boolean applyGeneratedTitle(SessionRecord session, String newTitle, int titleExplicit,
                                        String userMessageId, SimpMessagingTemplate wsTemplate) {
        // 成功判定：newTitle 非空且非默认占位（count1/count3 生成失败统一回落"新会话"→ false）
        boolean generated = newTitle != null && !isDefaultTitle(newTitle, session.getModelName());
        if (!generated) {
            if (log.isDebugEnabled()) {
                log.debug("[ChatService] 标题生成失败（回落默认占位），保持原 title 与 titleExplicit 不变 session={}",
                    session.getId());
            }
            return false;
        }
        session.setTitle(newTitle);
        session.setTitleExplicit(titleExplicit);
        session.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(session);
        // [AM-CC-20260825] title 推会话级 status topic（前端常驻订阅），而非 stream topic——
        //   stream topic 在 message.complete 后前端可能退订 → title 事件丢失（新建会话列表标题不更新，
        //   2026-08-25 联调实测）。status topic 前端持续订阅，实时收到标题。
        sendAndLog(wsTemplate, "/topic/sessions/" + session.getId() + "/status",
            com.nexusai.eventbus.ws.SessionTitleEvent.of(session.getId(), userMessageId, newTitle),
            "title=" + newTitle);
        // [session-create] 同步 live endpoint 标题快照：否则 ListAgents / 按标题寻址仍停留在旧名
        //   （父会话看不到新标题、按新标题发消息会 not-found）。
        refreshPeerEndpointTitle(session.getId(), newTitle);
        return true;
    }

    /**
     * [title-cc-align] title-worthy 用户消息计数 · 对齐 CC onUserMessage userMessageCount
     *   （initReplBridge.ts:349-352）：role=user 且 (is_meta IS NULL OR is_meta != 1) 且 content 非空。
     *   is_meta NULL 显式包含（V51 存量旧行）；替代 messageCount（混入 system 计数导致长任务永不生成）。
     *   原始 SQL where（与 MessageService:718 同款模式，MyBatis-Flex where(String, Object...) 生产已证）。
     */
    private int countTitleWorthyUserMessages(String sessionId) {
        long count = messageMapper.selectCountByQuery(
            QueryWrapper.create().where(
                "session_id = ? AND role = ? AND (is_meta IS NULL OR is_meta != 1) "
                    + "AND content IS NOT NULL AND content != ''",
                sessionId, Role.user.name()));
        return (int) count;
    }

    /**
     * [title-cc-align] 完整会话文本尾部 1000 字符 · 对齐 CC sessionTitle.ts:33-54 extractConversationText
     *   （MAX_CONVERSATION_TEXT=1000；遍历 user/assistant 跳过 isMeta / 空 content，tail-slice
     *   最近上下文优先；无 origin 列 → isMeta + 空 content 近似 human origin 判定）。
     */
    private String extractConversationTextTail(String sessionId) {
        // [seq NULL 兜底] 位置序 = seq（created_at 受 compact 重挂不扰动）；ASC 侧**必须** NULLS LAST：
        //   裸 seq ASC 下 SQLite 视 NULL 最小 → 存量 seq 为 NULL 的行（V71 触发器之前写入 / 未升级的库）
        //   会冒充「会话最旧」挤进正文拼接的最前，把尾部 1000 字符窗口的配比带偏（脏行的位置未知，
        //   不该占真实位置）。语义口径：ASC 侧 NULL 排**末尾**（位置未知，一律不冒充任何真实位置）。
        //   片段自带方向，不得再叠加 .orderBy("seq", ...)；排序键仍是索引列 seq（WHY 见 SEQ_ASC_NULLS_LAST_ORDER）。
        List<MessageRecord> rows = messageMapper.selectListByQuery(
            QueryWrapper.create().where(
                "session_id = ? AND role IN ('user', 'assistant')", sessionId)
                .orderByUnSafely(MessageService.SEQ_ASC_NULLS_LAST_ORDER));
        if (rows == null || rows.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (MessageRecord m : rows) {
            if (Boolean.TRUE.equals(m.getIsMeta())) continue;
            String c = m.getContent();
            if (c == null || c.isBlank()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(c);
        }
        String text = sb.toString();
        return text.length() > 1000 ? text.substring(text.length() - 1000) : text;
    }

    /**
     * 标题是否为「默认/未显式命名」（允许自动生成覆盖）。对齐 CC initReplBridge.ts:299-336：
     * 仅用户显式 /rename 命名的标题才阻止自动生成。判定 = null/blank ∨ 等于 modelName ∨ 占位标题
     * （A 方案：后端兜底识别前端占位；B 方案：前端创建不再传占位 title，双保险）。
     * [title-cc-align MAJOR-4] package-private → <b>public static</b>：SessionService
     * （com.nexusai.domain.session，跨包）create 时经本方法判定 titleExplicit 初值。
     */
    public static boolean isDefaultTitle(String title, String modelName) {
        return title == null || title.isBlank()
            || title.equals(modelName)
            || isDefaultPlaceholderTitle(title);
    }

    /**
     * 判断 title 是否为「创建时占位默认标题」（前端未显式命名）。对齐 CC initReplBridge.ts:299-336：
     * 仅用户显式 /rename / /remote-control 命名的标题才阻止自动生成；普通占位标题应被摘要生成覆盖。
     * Java 端无 /rename 内存标记（currentSessionTitle），故用占位集合近似。
     */
    private static boolean isDefaultPlaceholderTitle(String title) {
        if (title == null) return false;
        String t = title.trim();
        boolean hit = switch (t) {
            case "新会话", "新对话", "新聊天", "新工作区",
                 "Untitled", "New Chat", "New Conversation", "New conversation" -> true;
            default -> false;
        };
        if (hit) {
            return true;
        }
        // [session-title-fix 2026-09-08 B] provider/model 形态默认占位：创建时 title=req.modelName()
        //   （SessionService:122），若随后会话切换模型，旧模型字符串标题对新模型不再「默认」→ 自动标题
        //   判定 looksLikeDefault=false 永不生成（sess-17514758 现象：切 k3 后标题停在 fz/deepseek-v4-flash）。
        //   真实自动标题是词/句不含 '/'；用户显式命名由 titleExplicit=1 单独拦截（autoEligible=false），
        //   此处放宽对 provider/model 形态视为默认占位，不误伤显式命名。
        int slash = t.indexOf('/');
        return slash > 0 && slash == t.lastIndexOf('/') && slash < t.length() - 1;
    }

    /**
     * 首条 title-worthy 用户消息原文（count1 输入）· 对齐 CC initReplBridge.ts onUserMessage
     *   count===1 时 deriveTitle(text) 取触发那一条消息原文（:365-368）。
     *
     * <p>[FIX-3 对抗核验 MINOR] orderBy 由 created_at DESC（最近）改 ASC（最早）：count1 语义是
     *   「首条」title-worthy 用户消息——CC 逐条必经 count==1，取的是触发 count 的那条（即最早）。
     *   收口聚合（userCount 跳变：immediate local-jsx / 被拒 userInvocable / busy-queued 一次落多行）
     *   时旧逻辑取「最近」一条，与新会话首条主题偏差大。
     *
     * <p>[title-cc-align 反射器 MAJOR-2 定死] 保留 (is_meta IS NULL OR is_meta != 1) + content 非空 过滤：
     *   否则收口时首条 role=user 可能是 cron/task 元消息（isMeta=true 非空 content，
     *   CronIdleExecutor.java:466-473），count1 输入取错。改后恒为首条 title-worthy 用户消息。
     */
    private String extractFirstUserContent(String sessionId) {
        // [seq NULL 兜底] 位置序 = seq；ASC 侧**必须** NULLS LAST，不能裸 seq ASC：
        //   裸 seq ASC 下 SQLite 视 NULL 最小 → 存量 seq 为 NULL 的用户消息（V71 触发器之前写入 /
        //   未升级的库）会被当成「首条」，而它可能根本不是第一句（位置未知）→ **标题用错消息**。
        //   语义口径：ASC 侧 NULL 排**末尾**（位置未知，绝不冒充首条）。
        //   片段自带方向，不得再叠加 .orderBy("seq", ...)；排序键仍是索引列 seq（WHY 见 SEQ_ASC_NULLS_LAST_ORDER）。
        List<MessageRecord> rows = messageMapper.selectListByQuery(
            QueryWrapper.create().where(
                "session_id = ? AND role = ? AND (is_meta IS NULL OR is_meta != 1) "
                    + "AND content IS NOT NULL AND content != ''",
                sessionId, Role.user.name())
                .orderByUnSafely(MessageService.SEQ_ASC_NULLS_LAST_ORDER).limit(1));
        return (rows != null && !rows.isEmpty()) ? rows.get(0).getContent() : null;
    }

    // ─────────────────────────── helpers ───────────────────────────

    /**
     * [streamTopic-session-level] 会话级单一流式 topic · 对齐 CC 会话单一事件流（ccrClient.ts:100-118
     * byMessage/scopeToMessage 仅用 msg_ 串 + scope(session_id,parent_tool_use_id) 归属，无 topic 维度）。
     *
     * <p>原 per-message topic {@code /topic/sessions/{sid}/messages/{uuid}/stream}（Web 自建翻译层）
     * 删除：消息归属已由事件 {@code userMessageId}/{@code assistantMessageId} 字段承载
     * （MessageChunkEvent.java:16,24-26 等全部消息级事件），topic 不再编码消息 id——前端订阅一次
     * 即收全部消息流事件（chunk/tool_call/tool_result/complete/error/cancelled），按事件携带的消息 id 路由。
     *
     * @param sessionId 目标会话（short）
     * @return 会话级流式 topic {@code /topic/sessions/{sid}/stream}
     */
    private static String streamTopic(String sessionId) {
        return "/topic/sessions/" + sessionId + "/stream";
    }

    private static String generateId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * [seq 排序键] 位置键取号 · 本类直写 {@code messageMapper.insert}（绕过 MessageService）的
     * assistant/tool/snip 行落库时统一调用。
     *
     * <p>WHY：{@code messages.seq}（V70）是会话内排序位置键（读侧 listRawForTranscript/listPageBySession
     * ORDER BY seq；[D4 解法1-精简 · 2026-09-12] compact 落库对 kept 段已零改写 —— 其位置键保持原值，
     * 模型面顺序由读侧重挂还原）。本类实时落库是会话消息的主要 writer，若这些行
     * 不取号 → seq 退化（NULL / -1）→ 在 ORDER BY seq 下排到最前（SQLite NULL 最小）→ 会话顺序错乱。
     *
     * <p><b>永不返回 null</b>：seq 取号已换雪花（{@code MessageService.nextSeq} 全局单调 long，自带
     * 时钟回拨/异常兜底），此处不再需要 null 出口。唯一退化出口 = messageService 未注入
     * （非 Spring 上下文 / plain JUnit 单测，{@code @Autowired(required=false)}）→ 返回 {@code -1L}
     * 并 {@code log.error} make 可见。<b>{@code -1L} 会让该行在 ORDER BY seq 下排最前</b>——仅在
     * messageService 缺失的<b>非生产</b>路径出现（生产中 Spring 恒注入，不触发）。
     *
     * @param sessionId 会话 ID（DB 键）
     * @return 下一个 seq（雪花，全局单调 long）；仅 messageService 未注入（非 Spring/单测）→ {@code -1L}
     */
    private long nextSeq(String sessionId) {
        if (messageService == null) {
            log.error("ChatService: messageService 未注入（非 Spring/单测路径），本次落库 seq=-1（会排最前）: session={}",
                sessionId);
            return -1L;
        }
        return messageService.nextSeq(sessionId);
    }

    /**
     * 落库前补齐 {@code session_id} · 尾部 meta 消息（hook / skill_listing / attachment）专用。
     *
     * <p><b>WHY</b>（2026-11-14 线上）：{@code PostCompactAttachmentRestorer.buildAttachmentMessage}
     * 造 DTO 时第 2 参 sessionId 传的是 {@code null}（producer 不持有会话上下文），而
     * {@code MessageService.appendMessage} 直接 {@code rec.setSessionId(dto.sessionId())}；
     * {@code messages.session_id} 是 <b>TEXT NOT NULL</b> + 外键 ⇒ 插入必败。
     * 症状：{@code deferred_tools_delta} 等附件「best-effort 落库失败」被 warn 吞掉，
     * 当前轮不受影响，但跨 run 从 DB 重建历史时这条 meta 消息消失（工具延迟增量上下文丢失）。
     *
     * <p>在<b>落库出口</b>补齐而不是改 producer：这些 producer 是共享的（压缩恢复 / hook /
     * skill 清单都走同一构造），出口补一次即可覆盖所有未来附件，不必逐个传 sessionId。
     *
     * <p>⚠️ 与 {@code MessageService.withSession(dto, sessionId)}（compact 路径专用）语义不同：
     * 那个是<b>无条件覆盖</b>（来源 DTO 的 sessionId 恒为 null，覆盖无风险）；本方法<b>只填空白、
     * 不覆盖已有值</b> —— 尾部流里可能出现显式带其他会话的消息（teammate/remote 回写），
     * 覆盖会把它们写到当前会话去。
     *
     * @param m         待落库消息（可 null）
     * @param sessionId 当前会话 ID
     * @return sessionId 为空时补上；已有值则原样返回（不覆盖）
     */
    static ChatMessageDto withSessionIfAbsent(ChatMessageDto m, String sessionId) {
        if (m == null || sessionId == null) {
            return m;
        }
        String current = m.sessionId();
        if (current != null && !current.isBlank()) {
            return m;
        }
        return m.withSessionId(sessionId);
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "(null)";
        return s.length() > max ? s.substring(0, max) + "…(" + s.length() + ")" : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "\n... (truncated)" : s;
    }

    /**
     * [brief-payload] {@code tool_calls.result} 承载的 UI 面载荷 · 对齐 CC「数据 / 给模型看的文本」分离
     * （BriefTool.ts:42-63 {@code outputSchema} = 数据 vs :175-183 {@code mapToolResultToToolResultBlockParam}
     * = 模型面文案）。
     *
     * <p><b>WHY 用 tool_calls.result 承载</b>：CC 的 UI 渲染的是工具 output
     * {@code {message, attachments:[{path,size,isImage}], sentAt}}，而人类文案只给模型看。
     * nexusai 的 {@code tool_calls.result} 列<b>只被 {@code MessageService.toDto} 一处读取</b>
     * （→ {@code ToolCallDto.result}，纯 UI 面；模型面 tool_result 文本走
     * {@code messages(role=tool).content}，resume/重放不经本列）——故对 SendUserMessage
     * 本列承载结构化 payload：前端能拿到 message/attachments/sentAt，模型面文本逐字不变。
     * 其余工具本列仍是人类文案的截断副本 ⇒ 不破坏既有工具卡展示。
     *
     * <p><b>回落链</b>：非 SendUserMessage / 结构化载荷缺失（{@code structuredOutput} 未接线、
     * 协议不符无 {@code message} 键）/ 序列化失败 → 人类文案截断（原行为，前端按 legacy 解析
     * {@code arguments} 兜底）。
     *
     * @param toolName        该 tool_call 的工具名（DB 记录；null = 查不到记录）
     * @param m               tool_result 消息（{@code structuredOutput} 即工具 output data，
     *                        由 {@code ToolResultApplier} → {@code AgentState.recordStructuredOutput}
     *                        → {@code LlmAgentLoop.toolResultMessage} 挂载）
     * @param modelFacingText 模型面 tool_result 文本（{@code messages.content}，本方法不改它）
     * @return 落库/推送的 UI 面载荷
     */
    static String toolResultUiPayload(String toolName, ChatMessageDto m, String modelFacingText) {
        if (toolName == null) {
            return truncate(modelFacingText, 5000);
        }
        Map<String, Object> structured = m == null ? null : m.structuredOutput();
        // [AST tools 2026-11-18] AST 工具的 UI 载荷只由 AstUiPayload.serialize 产生；与实时通道
        //   （StreamingToolExecutor.pushToolResultRealtime）同源同形，F5 前后卡片一致。
        String astJson = com.nexusai.application.agent.ast.AstUiPayload.serialize(toolName, structured);
        if (astJson != null) {
            return astJson;
        }
        if (!(BriefTool.NAME.equals(toolName) || BriefTool.LEGACY_NAME.equals(toolName))) {
            return truncate(modelFacingText, 5000);
        }
        // [F1 2026-09-20] 判定 + 序列化**单一源** = BriefTool.structuredUiPayload —— 实时通道
        //   （StreamingToolExecutor.pushToolResultRealtime）读同一方法。两条投放通道（executor 先手
        //   实时推 / 本处落库重拉）必须逐字同形：交互路径上先手通常是 executor（本方法所在分支被
        //   realtimeToolResultsPushed 去重跳过，见上文 :1797 注释），若两处各写各的序列化，
        //   前端 F5 前后拿到的载荷形态就可能不同。
        String json = BriefTool.structuredUiPayload(toolName, structured);
        if (json == null) {
            if (log.isWarnEnabled()) {
                log.warn("ChatService: SendUserMessage 结构化载荷缺失，回落到人类文案（前端按 arguments 兜底）: "
                    + "toolName={} structuredOutput={}",
                    toolName, structured == null ? "null" : structured.keySet());
            }
            return truncate(modelFacingText, 5000);
        }
        if (log.isDebugEnabled()) {
            log.debug("ChatService: SendUserMessage UI 载荷改结构化 JSON（模型面文本不变）: "
                + "toolName={} 字段={} payloadLen={} modelFacingLen={}",
                toolName, structured.keySet(), json.length(),
                modelFacingText == null ? 0 : modelFacingText.length());
        }
        return json;
    }

    private MessageRecord newAssistantMessage(String sessionId, String id, String userMessageId) {
        MessageRecord m = new MessageRecord();
        m.setId(id);
        m.setSessionId(sessionId);
        m.setRole(Role.assistant.name());
        m.setAuthor(null);
        m.setContent("");
        m.setReasoning(null);
        m.setFinishReason(null);
        m.setInputTokens(null);
        m.setOutputTokens(null);
        m.setCreatedAt(OffsetDateTime.now().toString());
        // [userMessageId] assistant 消息 = 发起该轮的用户消息 id（CC parentUuid 链根，
        //   sessionStorage.ts:1066-1068；replayAndPersist 传 turn 的 userMessageId）· V47 列落库
        m.setUserMessageId(userMessageId);
        // [G13] 消息 cwd 戳 · 对齐 CC sessionStorage.ts:1059 transcriptMessage.cwd = getCwd()。
        //   消息落库时戳入当前工作目录，供 /resume 恢复目录上下文（:2522 projectPath=firstMessage.cwd）。
        //   本路径直写 messageMapper.insert 绕过 MessageService，须在此独立戳入。
        m.setCwd(CwdResolution.getCwd(sessionId));
        // [D8=C 2026-09-12] V70 两标记列真实接线：assistant 消息（tool_calls / 纯文本两条路径共用本工厂）
        //   是普通消息 → 两标志显式 false（不是 NULL）· CC original: isCompactSummary/
        //   isVisibleInTranscriptOnly（messages.ts:464-465/479-480）。语义等价（读侧 Boolean.TRUE.equals
        //   本就把 NULL 当 false）；只为消除新行 NULL 与 V70 前老行 NULL 不可区分。
        //   本路径直写 messageMapper.insert 绕过 MessageService，须在此独立接线（同 cwd 戳先例）。
        m.setIsCompactSummary(false);
        m.setIsVisibleInTranscriptOnly(false);
        // [is_meta 接线 2026-09-12] V51 is_meta 列真实接线：assistant 是真实对话消息 → 显式 false
        //   （不是 NULL）。CC assistant 消息**无 isMeta 概念**（isMeta 只存在于 createUserMessage，
        //   messages.ts:463-483）⇒ 语义等价 false。本路径直写 messageMapper.insert 绕过
        //   MessageService，须在此独立接线。读侧影响：is_meta=false → 计入
        //   countNonMetaMessages（轨迹条数徽标）且不被任何过滤剔除。
        m.setIsMeta(false);
        return m;
    }

    private MessageRecord newToolMessage(String sessionId, String toolCallId, String content,
                                         String userMessageId) {
        MessageRecord m = new MessageRecord();
        m.setId(generateId("msg"));
        m.setSessionId(sessionId);
        m.setRole(Role.tool.name());
        m.setAuthor("tool");
        m.setContent(content);
        m.setReasoning(null);
        m.setFinishReason(null);
        m.setInputTokens(null);
        m.setOutputTokens(null);
        m.setCreatedAt(OffsetDateTime.now().toString());
        m.setToolCallId(toolCallId);
        // [userMessageId] tool/tool_result 跟随所属 assistant 的 user_message_id（turn 内同源 =
        //   replayAndPersist 的 userMessageId；CC effectiveParentUuid = sourceToolAssistantUUID，
        //   sessionStorage.ts:1028-1037）· V47 列落库
        m.setUserMessageId(userMessageId);
        // [G13] 消息 cwd 戳 · 对齐 CC sessionStorage.ts:1059（同 newAssistantMessage）。
        m.setCwd(CwdResolution.getCwd(sessionId));
        // [D8=C 2026-09-12] V70 两标记列真实接线：tool_result 消息是普通消息 → 两标志显式 false（不是 NULL）·
        //   CC original: isCompactSummary/isVisibleInTranscriptOnly（messages.ts:464-465/479-480）。
        //   语义等价（读侧 Boolean.TRUE.equals 本就把 NULL 当 false）；本路径绕过 MessageService 直写
        //   messageMapper.insert，须在此独立接线（同 cwd 戳先例）。
        m.setIsCompactSummary(false);
        m.setIsVisibleInTranscriptOnly(false);
        // [is_meta 接线 2026-09-12] V51 is_meta 列真实接线：tool_result 是真实对话消息 → 显式 false
        //   （不是 NULL）。CC tool_result 承载于 user 消息（isMeta 缺省 false，messages.ts:463-483
        //   createUserMessage 未传 isMeta ⇒ undefined ⇒ 非元消息）⇒ 语义等价 false。
        //   本路径直写 messageMapper.insert 绕过 MessageService，须在此独立接线。
        m.setIsMeta(false);
        return m;
    }

    private List<ChatMessageDto> loadRecentHistory(String sessionId, int limit) {
        // [seq NULL 兜底] 位置序 = seq（created_at 受 compact 重挂不扰动）；DESC 侧用
        //   MessageService.SEQ_DESC_NULLS_LAST_ORDER（**不是** NULLS FIRST）。
        //   口径：NULL 排 DESC 结果**末尾**（= 最旧那头），绝不冒充「最近」——否则脏行会顶掉真实最新那条，
        //   本方法（末轮用户消息抽取）就会拿到一条位置未知的旧消息。
        //   ⚠️ **本条是「语义显式化」，不是行为修复**：SQLite 视 NULL 为最小 → 裸 seq DESC 下 NULL 本来就
        //   排在最后，二者对 SQLite 逐行等价（实测见 SeqNullsLastReadPathsRealSqliteTest）。写出来是为了
        //   把方向钉死，防后来者「顺手统一」成 NULLS FIRST，同时与 ASC 通道共用同一套 NULLS LAST 机制。
        //   片段自带方向（SQLite 文法要求方向在 NULLS LAST 之前），故不得再叠加 .orderBy("seq", ...)；
        //   排序键仍是索引列 seq → 查询计划与裸 seq 完全相同（WHY 见 SEQ_DESC_NULLS_LAST_ORDER 的 javadoc）。
        List<MessageRecord> desc = messageMapper.selectListByQuery(
            QueryWrapper.create().eq("session_id", sessionId)
                .orderByUnSafely(MessageService.SEQ_DESC_NULLS_LAST_ORDER).limit(limit));
        List<MessageRecord> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        List<ChatMessageDto> result = new ArrayList<>(asc.size());
        for (MessageRecord m : asc) {
            if (m.getRole() == null) continue;
            try {
                Role r = Role.valueOf(m.getRole());
                if (r == Role.tool) continue;
                result.add(new ChatMessageDto(
                    m.getId(), m.getSessionId(), r, m.getAuthor(),
                    m.getContent() != null ? m.getContent() : "",
                    m.getReasoning(), null, null,
                    m.getInputTokens(), m.getOutputTokens(),
                    null, null, null, null,
                    null,                          // R32-b9 acceptFeedback
                    java.util.List.of(),           // R32-b9 contentBlocks
                    java.util.List.of()));         // R32-b9 imagePasteIds
            } catch (IllegalArgumentException ignored) {
                // skip unknown roles
            }
        }
        return result;
    }

    private String lastUserContent(List<ChatMessageDto> history) {
        if (history == null) return "";
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessageDto m = history.get(i);
            if (m != null && m.role() == Role.user && m.content() != null) return m.content();
        }
        return "";
    }

    // ─────────────────────────── 附件消费（A1 · attachment-multimodal） ───────────────────────────

    /** [attachments-v2 Step2] 单次请求附件数量上限 · 对齐前端契约（防超大请求体）。 */
    private static final int MAX_ATTACHMENTS_PER_REQUEST = 50;

    /**
     * 解析请求附件 → 可消费附件列表（透传 {@link RunRequest#attachments()}）。
     *
     * <p>对齐 CC {@code pastedContents}（utils/config.ts:54-62 {@code PastedContent}）消费语义 +
     * [附件双模式 · 统一附件表 contentId]（用户拍板 2026-09-02：附件表 {@code attachments} 成为
     * PDF/媒体/大图统一 contentId 注册中心，contentId = attachments 自增 id）。分支顺序：
     * <ul>
     *   <li><b>1. {@code base64}</b> 非空白 → 原样保留（CC {@code PastedContent.content} 直发，
     *       ≤5MB 图片 base64 通道，imageStore/附件表不经手）</li>
     *   <li><b>1.5. {@code path}</b> 非空白（local-read=true）→ 校验存在/≤200MB/防穿越（<b>无扩展名白名单</b>，
     *       用户裁定 2026-09-18 全扩展名放行）→ 注册附件表
     *       （source='path'）→ 得新 contentId → 输出 {type, contentId, filename, mediaType, base64=null, path}</li>
     *   <li><b>2. {@code type=pdf} + contentId</b>（无 base64）→ contentId 首选附件表（{@link AttachmentService#getContent}
     *       校验 pdf 记录存在，附件表 path 读盘）；附件表无记录且旧 {@link PdfAttachmentStore} 有 → store 兜底
     *       （历史存量不迁移）。base64 保持 null（大文件不内存直发）</li>
     *   <li><b>2.5. {@code type=video/audio/file} + contentId</b>（无 base64）→ contentId 首选附件表校验，
     *       附件表无记录且 {@link MediaAttachmentStore} 有 → store 兜底（同上）</li>
     *   <li><b>3. {@code contentId}</b>（无 base64，非 pdf/media）→ 首选附件表校验（image/* 记录 → 大图路径通道，
     *       base64=null）；附件表未命中 → 回退 {@link ImageAttachmentStore#getBase64}（≤5MB image-cache 兼容）</li>
     *   <li><b>4.</b> 既无 base64 又无 contentId/path → 无法消费；附件表+store 均未命中 / contentId 非数字 /
     *       path 校验失败 → 无法消费，均 warn 并跳过（fail loud，不静默丢弃）</li>
     * </ul>
     *
     * <p>视频/音频：按方案定稿本期走惰性外挂工具（P1 登记），此处仅解析保序透传
     * （type=video/audio 的条目若带 base64/contentId 同样补全，LlmAgentLoop 侧按 type 分流）。
     *
     * @param sessionId 会话 id（附件表按会话注册；ImageAttachmentStore 按会话分桶）
     * @param raw       请求体 {@code attachments}（null/空 → 空列表）
     * @return 已补全附件列表（未解析项已剔除）；无附件返回空列表
     */
    private List<AttachmentRequest> resolveAttachments(String sessionId, List<AttachmentRequest> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<AttachmentRequest> resolved = new ArrayList<>(raw.size());
        for (AttachmentRequest att : raw) {
            if (att == null) {
                // [附件静默丢弃 · fail-loud] 请求体 attachments 里出现 null 元素 ⇒ 该项无内容可消费
                //   （不是「用户看得见的东西被丢」，而是请求体本身异常）—— 但静默跳过会让排障无从下手，
                //   按本仓 fail-loud 红线补痕（同分支其它 continue 恒 warn）。
                log.warn("[A1 attachments] 请求体 attachments 含 null 元素，跳过该项: session={} 元素下标={} 请求总数={}",
                    sessionId, resolved.size(), raw.size());
                continue;
            }
            // [mediaType 通配符归一化] 见 normalizeWildcardMediaType javadoc：前端 pathAttachment.ts 对
            //   图片/视频/音频发的是字面量 'image/*' / 'video/*' / 'audio/*'（不是真实 MIME），若原样带下去
            //   会让 ImageAttachmentStore 按 {id}.{ext}（ext=mediaType.split('/')[1]='*'）落盘 ⇒ 文件名非法
            //   ⇒ 图彻底丢（实测 backend.log:70449）。归一化在<b>分支选择之前</b>：覆盖 base64 直传 / path /
            //   contentId 全部通道（三条通道的 mediaType 都从这里透传下去），且不改任何控制流。
            att = normalizeWildcardMediaType(att);
            // 1) 直传 base64（剥离 dataUrl 前缀后保留）· [AM-CC-20260825] 前端粘贴/选择图片传
            //    dataUrl（data:image/png;base64,xxx）——若含前缀，F1 storeWithId base64 decode 失败
            //    → image-cache 空 → multimodal_attachment cache miss（2026-08-25 联调实测）。
            //    对齐 CC pastedContents.content（纯 base64，config.ts:57）。统一在此剥离，下游 F1/A4/A3
            //    全部拿到纯 base64。
            if (att.base64() != null && !att.base64().isBlank()) {
                // [skill-attach-register] base64 直传 PDF（≤5MB，前端契约 base64 无 contentId）→ 落盘 +
                //   注册附件表（统一 contentId → user_attachments 落 contentId → F5 出站 url 可拼预览）。
                //   注册成功 → 转 contentId 路径通道（PdfAttachmentProcessor resolvePathChannel 附件表读盘，
                //   不再 writeBase64Channel 临时落盘）；store/register 失败 → warn 降级保留 base64 直传
                //   （附件不丢，模型仍可读，仅 F5 url 缺失）。
                if (isPdfAttachment(att) && (att.contentId() == null || att.contentId().isBlank())) {
                    AttachmentRequest pdfRegistered = registerBase64Pdf(sessionId, att);
                    if (pdfRegistered != null) {
                        resolved.add(pdfRegistered);
                        if (log.isDebugEnabled()) {
                            log.debug("[A1 attachments] base64 直传 PDF 注册附件表 → contentId 路径通道: "
                                    + "contentId={} filename={}（≤5MB base64 → 附件表统一 contentId，F5 url 可预览）",
                                pdfRegistered.contentId(), pdfRegistered.filename());
                        }
                        continue;
                    }
                    // 注册失败 → 降级走下方原 base64 直传（保留 contentId=null 语义）
                }
                resolved.add(new AttachmentRequest(
                    att.type(), att.contentId(), att.filename(), att.mediaType(),
                    stripDataUrlPrefix(att.base64()), att.path()));
                if (log.isDebugEnabled()) {
                    log.debug("[A1 attachments] 附件直传 base64（dataUrl 前缀已剥离）: type={} filename={} mediaType={}",
                        att.type(), att.filename(), att.mediaType());
                }
                continue;
            }
            // 1.5) [附件双模式 · 统一附件表 contentId · 用户拍板 2026-09-02] path 附件（本地直读，省 upload）：
            //   local-read=true（前后端同机 Tauri 桌面）时前端把 >5MB 大文件以本地绝对路径 path 随消息直传。
            //   校验 Files.exists + size≤200MB + 防穿越（normalize 禁 ../ 符号链接）通过 →
            //   （扩展名白名单已移除 · 用户裁定 2026-09-18「所有文件都允许走 path 通道」）
            //   attachmentService.register(source='path') 注册附件表（contentId=attachments 自增 id，零拷贝不复制
            //   进 store）→ resolved 输出 AttachmentRequest(type, contentId, filename, mediaType, base64=null, path)。
            //   校验失败 → warn 跳过（fail loud，不静默丢弃）。
            //   [path] 三通道互斥：path 附件不带 base64/contentId（前端契约）；path 分支在 base64 之后优先于
            //   contentId 分支——path 附件的本地绝对路径是唯一真源，contentId 由本分支注册附件表产生。
            if (att.path() != null && !att.path().isBlank()) {
                if (!localRead) {
                    log.warn("[attachments path] local-read=false 收到 path 附件，跳过（远程应走 upload）: path={} type={} filename={}",
                        att.path(), att.type(), att.filename());
                    continue;
                }
                AttachmentRequest pathResolved = resolveAttachmentPath(sessionId, att);
                if (pathResolved != null) {
                    resolved.add(pathResolved);
                }
                continue;
            }
            // 2) type=pdf + contentId（无 base64）→ 统一附件表 contentId 解析（附件双模式 · 用户拍板 2026-09-02）：
            //    >5MB 大 PDF 经 POST /api/v1/attachments/upload multipart 落盘（store pdf-cache）+ 注册 attachments
            //    表 → contentId=附件表自增 id。resolveAttachments 经 attachmentService.getContent 校验附件表记录存在
            //    （附件表 path 读盘，base64=null 路径通道）。历史存量（旧 store contentId，附件表无记录）→ 回退
            //    PdfAttachmentStore.get 校验（store 兜底保留原行为，存量不迁移）；store 也无 → skip fail loud。
            if (isPdfAttachment(att) && (att.base64() == null || att.base64().isBlank())
                    && att.contentId() != null && !att.contentId().isBlank()) {
                long pdfId;
                try {
                    pdfId = Long.parseLong(att.contentId().trim());
                } catch (NumberFormatException e) {
                    log.warn("[U1 attachments] PDF contentId 非数字，跳过附件: contentId={} type={} filename={}",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                // [附件双模式] 附件表命中且 mediaType 为 pdf → 附件表记录；附件表无记录 / mediaType 冲突（id 空间撞号，
                //   如图片-cache 旧 id 撞附件表某视频行）→ store 兜底（历史存量兼容，不迁移）
                AttachmentRecord pdfRec = resolveContentIdInTable(sessionId, pdfId, "application/pdf");
                if (pdfRec == null && pdfAttachmentStore != null) {
                    PdfAttachmentStore.StoredPdf legacyPdf = pdfAttachmentStore.get(sessionId, pdfId);
                    if (legacyPdf != null) {
                        // store 兜底命中：保留 contentId 引用（下游 U2 按 PdfAttachmentStore.getPath 读磁盘）
                        String pdfMediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                            ? att.mediaType() : PdfSupport.PDF_MEDIA_TYPE;
                        resolved.add(new AttachmentRequest(att.type(), att.contentId(), att.filename(),
                            pdfMediaType, null, null));
                        if (log.isDebugEnabled()) {
                            log.debug("[U1 attachments] PDF 附件 store 兜底路径通道解析: contentId={} type={} mediaType={} path={}",
                                att.contentId(), att.type(), pdfMediaType, legacyPdf.path());
                        }
                        continue;
                    }
                }
                if (pdfRec == null) {
                    log.warn("[U1 attachments] PDF 附件附件表+store 均未命中，跳过附件: contentId={} type={} filename={}（type=pdf 路径通道）",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                String pdfMediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                    ? att.mediaType()
                    : (pdfRec.getMediaType() != null ? pdfRec.getMediaType() : PdfSupport.PDF_MEDIA_TYPE);
                // base64=null：路径通道，仅保留 contentId 引用（下游 U3 按附件表 getPath 读磁盘）
                resolved.add(new AttachmentRequest(att.type(), att.contentId(), att.filename(),
                    pdfMediaType, null, null));
                if (log.isDebugEnabled()) {
                    log.debug("[U1 attachments] PDF 附件路径通道解析(附件表): contentId={} type={} mediaType={} path={}",
                        att.contentId(), att.type(), pdfMediaType, pdfRec.getPath());
                }
                continue;
            }
            // 2.5) [附件双模式] type=video/audio/file + contentId（无 base64）→ 统一附件表 contentId 解析：
            //   >5MB 媒体 upload 落盘（media-cache）+ 注册 attachments 表 → contentId=附件表自增 id。
            //   attachmentService.getContent 校验附件表记录存在（附件表 path 读盘，base64=null 路径通道）。
            //   历史存量（旧 store contentId，附件表无记录）→ 回退 MediaAttachmentStore.get 校验（store 兜底，
            //   不迁移保原行为）；store 也无 → skip fail loud。
            if (isMediaAttachment(att) && (att.base64() == null || att.base64().isBlank())
                    && att.contentId() != null && !att.contentId().isBlank()) {
                long mediaId;
                try {
                    mediaId = Long.parseLong(att.contentId().trim());
                } catch (NumberFormatException e) {
                    log.warn("[attachments-v2] 媒体 contentId 非数字，跳过附件: contentId={} type={} filename={}",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                AttachmentRecord mediaRec = resolveContentIdInTable(sessionId, mediaId, null);
                // 撞号防御：附件表记录 mediaType 明显非媒体（image/* 或 application/pdf → 旧 media-cache id 撞附件表
                //   其它类型行）→ 按未命中处理，回退 store 校验（store 是旧 id 的真源）。
                if (mediaRec != null && !isMediaRecordType(mediaRec)) {
                    if (log.isDebugEnabled()) {
                        log.debug("[attachments-v2] 附件表记录 mediaType 非媒体，撞号按未命中处理: contentId={} mediaType={}",
                            mediaId, mediaRec.getMediaType());
                    }
                    mediaRec = null;
                }
                if (mediaRec == null && mediaAttachmentStore != null) {
                    MediaAttachmentStore.StoredMedia legacyMedia = mediaAttachmentStore.get(sessionId, mediaId);
                    if (legacyMedia != null) {
                        String mediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                            ? att.mediaType() : legacyMedia.mediaType();
                        // base64=null：路径通道，仅保留 contentId 引用（下游按 MediaAttachmentStore.getPath 读磁盘）
                        resolved.add(new AttachmentRequest(att.type(), att.contentId(), att.filename(),
                            mediaType, null, null));
                        if (log.isDebugEnabled()) {
                            log.debug("[attachments-v2] 媒体附件 store 兜底路径通道确认: contentId={} type={} mediaType={} path={}",
                                att.contentId(), att.type(), mediaType, legacyMedia.path());
                        }
                        continue;
                    }
                }
                if (mediaRec == null) {
                    log.warn("[attachments-v2] 媒体附件附件表+store 均未命中，跳过附件: contentId={} type={} filename={}（media-cache 路径通道）",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                String mediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                    ? att.mediaType()
                    : (mediaRec.getMediaType() != null ? mediaRec.getMediaType() : "application/octet-stream");
                // base64=null：路径通道，仅保留 contentId 引用（下游按附件表 getPath 读磁盘）
                resolved.add(new AttachmentRequest(att.type(), att.contentId(), att.filename(),
                    mediaType, null, null));
                if (log.isDebugEnabled()) {
                    log.debug("[attachments-v2] 媒体附件路径通道确认(附件表): contentId={} type={} mediaType={} path={}",
                        att.contentId(), att.type(), mediaType, mediaRec.getPath());
                }
                continue;
            }
            // 3) contentId → 统一附件表 contentId 解析 + image-cache 兼容回退（附件双模式 · 用户拍板 2026-09-02）
            //   [图片分流] upload/path 大图（>5MB）已注册 attachments 表 → contentId=附件表自增 id → 附件表命中 →
            //   base64=null 透传 contentId（>5MB 大图不内存直发，下游经附件表 path 做路径说明/读盘）。≤5MB 直传图
            //   F1 分配 image-cache（非附件表）→ 附件表未命中 → 回退 imageAttachmentStore.getBase64 读 base64。
            //   （附件表与 image-cache 为独立 id 空间，先查附件表不命中即视为 image-cache id，无歧义。）
            if (att.contentId() != null && !att.contentId().isBlank()) {
                long id;
                try {
                    id = Long.parseLong(att.contentId().trim());
                } catch (NumberFormatException e) {
                    log.warn("[A1 attachments] contentId 非数字，跳过附件: contentId={} type={} filename={}",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                AttachmentRecord imgRec = resolveContentIdInTable(sessionId, id, "image/");
                if (imgRec != null) {
                    // 附件表命中（upload/path 大图）→ base64=null 透传 contentId（>5MB 不直发，下游附件表 path 读盘）
                    String mediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                        ? att.mediaType()
                        : (imgRec.getMediaType() != null ? imgRec.getMediaType() : "image/png");
                    resolved.add(new AttachmentRequest(att.type(), att.contentId(), att.filename(),
                        mediaType, null, null));
                    if (log.isDebugEnabled()) {
                        log.debug("[A1 attachments] 图片附件表解析(大图路径通道): contentId={} type={} mediaType={} path={}",
                            att.contentId(), att.type(), mediaType, imgRec.getPath());
                    }
                    continue;
                }
                if (imageAttachmentStore == null) {
                    log.warn("[A1 attachments] ImageAttachmentStore 未注入且附件表未命中，跳过附件: contentId={} type={} filename={}",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                ImageAttachmentStore.Base64Content content = imageAttachmentStore.getBase64(sessionId, id);
                if (content == null) {
                    log.warn("[A1 attachments] 图片缓存未命中（附件表+image-cache 均无）: contentId={} type={} filename={}",
                        att.contentId(), att.type(), att.filename());
                    continue;
                }
                String mediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                    ? att.mediaType() : content.mediaType();
                resolved.add(new AttachmentRequest(att.type(), att.contentId(), att.filename(),
                    mediaType, content.base64(), null));
                if (log.isDebugEnabled()) {
                    log.debug("[A1 attachments] 图片 image-cache 缓存读回: contentId={} type={} mediaType={}",
                        att.contentId(), att.type(), mediaType);
                }
                continue;
            }
            // 4) 无 base64 且无 contentId → 无法消费
            log.warn("[A1 attachments] 附件无 base64 且无 contentId，跳过: type={} filename={}",
                att.type(), att.filename());
        }
        log.info("[A1 attachments] 附件解析完成: session={} 请求={} 可消费={}",
            sessionId, raw.size(), resolved.size());
        return resolved;
    }

    /** [AM-CC-20260825] 剥离 dataUrl 前缀（data:image/png;base64, → 纯 base64）· 前端粘贴/选择
     *  图片传 dataUrl；CC pastedContents.content 为纯 base64（config.ts:57）。无前缀 → 原样。 */
    private static String stripDataUrlPrefix(String base64) {
        if (base64 == null || !base64.startsWith("data:")) {
            return base64;
        }
        int comma = base64.indexOf(',');
        return comma >= 0 ? base64.substring(comma + 1) : base64;
    }

    /** 是否为 PDF 附件（type=pdf 或 mediaType=application/pdf）。 */
    private static boolean isPdfAttachment(AttachmentRequest att) {
        String type = att.type();
        if (type != null && "pdf".equalsIgnoreCase(type)) {
            return true;
        }
        String mediaType = att.mediaType();
        return mediaType != null && PdfSupport.PDF_MEDIA_TYPE.equalsIgnoreCase(mediaType);
    }

    /**
     * [skill-attach-register] base64 直传 PDF（≤5MB，前端契约 ≤5MB 附件一律 base64 无 contentId）落盘 +
     * 注册附件表（统一 contentId 注册中心）· 复刻 AttachmentController.upload pdf 分支范式
     * （pdfAttachmentStore.store → attachmentService.register → contentId=附件表自增 id）。
     *
     * <p><b>WHY（CLAUDE.md 规则 9）</b>：base64 直传 PDF 此前 resolveAttachments 仅透传 base64（无附件表
     * 注册）→ user_attachments.contentId=null → 出站 {@code resolveAttachmentUrls} 拼不出
     * {@code /attachments/content/{sessionId}/{contentId}} → F5 重拉前端无法按内容端点预览（乐观 base64
     * 仅前端内存，重拉丢失）。注册后 resolveAttachments 输出走 contentId 路径通道 → PdfAttachmentProcessor
     * resolvePathChannel 经附件表读盘分页（不再 writeBase64Channel 临时落盘 attach-uuid.pdf），语义与
     * &gt;5MB upload/path 附件统一。≤5MB 图保持 base64 直传（image-cache/imagePasteIds 独立通道，不改）。
     *
     * @param sessionId 会话 id（附件表 session_id + store 落盘目录归属）
     * @param att       原附件（type=pdf + base64 非空 + contentId 空）
     * @return 已注册附件（type=pdf + contentId + base64=null + path=store 落盘路径）；store/register 失败 →
     *         null（调用方降级保留 base64 直传）
     */
    private AttachmentRequest registerBase64Pdf(String sessionId, AttachmentRequest att) {
        if (pdfAttachmentStore == null || attachmentService == null) {
            log.warn("[attachments] base64 PDF 注册附件表依赖未注入（pdfAttachmentStore/attachmentService）→ 降级 base64 直传: filename={}",
                att.filename());
            return null;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(stripDataUrlPrefix(att.base64()));
            if (bytes.length == 0) {
                log.warn("[attachments] base64 PDF 解码为空 → 降级 base64 直传: filename={}", att.filename());
                return null;
            }
            String filename = (att.filename() != null && !att.filename().isBlank())
                ? att.filename() : "attachment.pdf";
            try (InputStream in = new ByteArrayInputStream(bytes)) {
                PdfAttachmentStore.StoredPdf stored = pdfAttachmentStore.store(sessionId, in, bytes.length, filename);
                if (stored == null) {
                    log.warn("[attachments] base64 PDF 落盘失败（store null）→ 降级 base64 直传: filename={} size={}B",
                        filename, bytes.length);
                    return null;
                }
                String mediaType = (att.mediaType() != null && !att.mediaType().isBlank())
                    ? att.mediaType() : PdfSupport.PDF_MEDIA_TYPE;
                long contentId = attachmentService.register(sessionId, stored.path(), mediaType,
                    stored.filename(), stored.size(), "upload");
                if (log.isInfoEnabled()) {
                    log.info("[attachments] base64 直传 PDF 注册附件表成功: contentId={} filename={} size={}B "
                            + "path={}（≤5MB base64 → 附件表统一 contentId，F5 预览 url 可恢复）",
                        contentId, stored.filename(), stored.size(), stored.path());
                }
                return new AttachmentRequest("pdf", String.valueOf(contentId), stored.filename(),
                    mediaType, null, stored.path());
            }
        } catch (Exception e) {
            log.warn("[attachments] base64 PDF 注册附件表异常 → 降级 base64 直传: filename={} 原因={}",
                att.filename(), e.toString());
            return null;
        }
    }

    /** [attachments-v2 Step2] 是否为媒体附件（type=video/audio/file）。 */
    private static boolean isMediaAttachment(AttachmentRequest att) {
        String type = att.type();
        if (type == null) {
            return false;
        }
        String lower = type.toLowerCase();
        return lower.equals("video") || lower.equals("audio") || lower.equals("file");
    }

    /**
     * [附件双模式] 附件表记录 mediaType 是否为「媒体 contentId 分支」可消费的记录（撞号门）。
     *
     * <p><b>判据是反向排除（只拒「明显非媒体」），不是正向白名单</b>：media 分支拿到的 contentId 是
     * <b>附件表 id</b>，而 {@code MediaAttachmentStore} 的 id 是 {@code nextId(sessionId)} <b>每会话从 1
     * 重算的独立 id 空间</b> —— 两者毫无关联，同号纯属巧合。附件表里<b>唯一能确定「这条记录不可能是本次
     * 要的媒体」</b>的情形，是它属于一条<b>互斥的类型通道</b>：{@code image/*}（图片通道 image-cache /
     * 图片 upload）与 {@code application/pdf}（PDF 通道 pdf-cache）。<b>其余一切都可能是 {@code type=file}
     * 的正当目标，必须放行</b>：{@code video/*} · {@code audio/*} · {@code application/octet-stream}
     * （前端未精确标注 File.type 时的回落）· 文档类 MIME（{@code docx/xlsx/doc/xls} 等）· null（未标注）。
     *
     * <p><b>WHY（2026-09-18 · 批 ATT-UPLOAD-DOC 的必要补门）</b>：upload 白名单放开到
     * {@code doc/docx/xls/xlsx} 后，前端 {@code planAttachmentChannel} 对 {@code type='file'} 只留
     * upload 一条腿、传的是真实 {@code File.type}（OOXML MIME / {@code application/msword} /
     * {@code application/vnd.ms-excel}），拿回附件表 contentId 后随消息发
     * {@code type=file + contentId}（无 base64、无 path）⇒ 落进 media 分支。若此处仍是正向白名单
     * （只认 video/audio/octet-stream），文档 MIME 会被判「非媒体」⇒ 当撞号按未命中 ⇒ 回退
     * {@code MediaAttachmentStore.get(sessionId, 附件表 id)} ⇒ <b>id 空间不同 ⇒ 结构性未命中</b> ⇒
     * warn + continue ⇒ <b>静默丢弃</b>（前端 chip 在、模型收不到，正面违反红线）；偶然同号时更坏 ——
     * 会把一条<b>无关的旧媒体</b>送进模型。本方法的 javadoc 与调用点注释（「明显非媒体（image/* 或
     * application/pdf）」）本就写明了该意图，是<b>实现与文档意图相矛盾</b>，此处按文档意图改正。
     *
     * <p>⚠️ <b>本门是启发式，不是完整性保证</b>：它只能挡住「类型互斥」的撞号，挡不住「同号且同为文档类」
     * 的巧合 —— 那种情形与「正常 upload 的文档」在请求里是<b>同一个比特形态</b>（type=file + contentId
     * + 无 base64/path），不存在能区分它们的实现。
     */
    private static boolean isMediaRecordType(AttachmentRecord rec) {
        String mt = rec.getMediaType();
        if (mt == null) {
            return true; // 未标注 → 容忍存在性（未知即按媒体消费，下游按实际 mediaType 分流）
        }
        String lower = mt.toLowerCase();
        // 只拒属于互斥类型通道的记录：image/*（图片通道）与 application/pdf（PDF 通道）
        return !lower.startsWith("image/") && !lower.startsWith("application/pdf");
    }

    /**
     * [附件双模式] 已解析附件 → user_attachments 快照（type/filename/mediaType/contentId + url=null 出站投影）。
     *
     * <p>与 {@code MessageService.userAttachmentsFromAttachments} 同构，但入参为 resolveAttachments
     * <b>解析后</b>列表（path/upload 附件 contentId 已注册附件表 → 含新 contentId）；≤5MB base64 图
     * contentId=null 保持（imagePasteIds 链路不变，不并入附件表快照 url）。url 恒 null（MessageService.toDto
     * 按 contentId + sessionId 动态拼）。null/空 → 空列表（updateUserAttachments 判空跳过，不清空已落库快照）。
     *
     * @param resolved resolveAttachments 输出（已补全/已注册 contentId 的附件）
     * @return user_attachments 快照列表（可空）
     */
    private static List<ChatMessageDto.UserAttachmentInfo> userAttachmentSnapshotOf(
            List<AttachmentRequest> resolved) {
        if (resolved == null || resolved.isEmpty()) {
            return List.of();
        }
        List<ChatMessageDto.UserAttachmentInfo> list = new ArrayList<>(resolved.size());
        for (AttachmentRequest att : resolved) {
            if (att == null) {
                continue;
            }
            String contentId = (att.contentId() != null && !att.contentId().isBlank())
                ? att.contentId() : null;
            list.add(new ChatMessageDto.UserAttachmentInfo(
                att.type(), att.filename(), att.mediaType(), contentId, null));
        }
        return list;
    }

    /**
     * [Phase3 @引用文件] 从 content 的 @token（{@code @path} / {@code @"path with space"} · 用户 @ 提及字面）
     * 解析绑定项目内相对路径并读全文拼进本轮 user 文本。
     *
     * <p>对齐 CC {@code @file} 语义：引用文件内容作为<b>本轮</b>模型上下文（文本块附加，非附件/非 systemPrompt）。
     * 约束（fail loud）：路径必须落在绑定项目根内（{@code sessionProjectRootResolver} 解析根 · 穿越守卫）；
     * 文件不存在 / 读失败 / 超上限 → skip + warn；单文件上限 1MB / 100k 字符。
     * 仅影响本轮在内存 user 文本，不改 DB 内容列（@token 原文已落库 → 气泡/历史原样）。</p>
     *
     * @param userPrompt 本轮 user 文本（含用户输入的 @token 字面）
     * @param sessionId  会话短 id
     * @return 注入后的 user 文本（无引用则原样返回）
     */
    private String appendReferencedFiles(String userPrompt, String sessionId) {
        if (userPrompt == null || userPrompt.indexOf('@') < 0) {
            return userPrompt;
        }
        // 解析 @token：@"引号路径" 或 @非空白路径（遇空白/中文标点/右括号结束）；去重保留序
        List<String> refs = new ArrayList<>();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        int i = 0;
        while (true) {
            int at = userPrompt.indexOf('@', i);
            if (at < 0) {
                break;
            }
            boolean startOk = at == 0
                || Character.isWhitespace(userPrompt.charAt(at - 1))
                || "，。、；：（(【“\"'".indexOf(userPrompt.charAt(at - 1)) >= 0;
            if (startOk) {
                String token = null;
                int end;
                int from = at + 1;
                if (from < userPrompt.length() && userPrompt.charAt(from) == '"') {
                    int close = userPrompt.indexOf('"', from + 1);
                    if (close > from) {
                        token = userPrompt.substring(from + 1, close);
                        end = close;
                    } else {
                        end = userPrompt.length();
                    }
                } else {
                    int j = from;
                    while (j < userPrompt.length()) {
                        char c = userPrompt.charAt(j);
                        if (Character.isWhitespace(c) || "，。、；：（()）“”\"".indexOf(c) >= 0) {
                            break;
                        }
                        j++;
                    }
                    token = userPrompt.substring(from, j);
                    end = j;
                }
                if (token != null) {
                    String clean = token.trim();
                    // 去掉可选行区间 #L10-20（仅定位用，读全文不需要）
                    int hashL = clean.indexOf("#L");
                    if (hashL >= 0) {
                        clean = clean.substring(0, hashL);
                    }
                    if (!clean.isEmpty() && !clean.equals(".") && !clean.equals("..")) {
                        seen.add(clean);
                        refs.add(clean);
                    }
                }
                i = end;
            } else {
                i = at + 1;
            }
        }
        if (refs.isEmpty()) {
            return userPrompt;
        }
        final long maxBytes = 1_000_000L;
        final int maxChars = 100_000;
        String projectRoot = (sessionProjectRootResolver != null)
            ? sessionProjectRootResolver.apply(sessionId)
            : null;
        if (projectRoot == null || projectRoot.isBlank()) {
            log.warn("[@file] 会话未绑定项目/无项目根, 引用文件不注入: session={} refs={}", sessionId, refs.size());
            return userPrompt;
        }
        java.nio.file.Path root;
        try {
            root = java.nio.file.Path.of(projectRoot).toAbsolutePath().normalize();
        } catch (Exception e) {
            log.warn("[@file] 项目根解析失败, 引用文件不注入: session={} err={}", sessionId, e.toString());
            return userPrompt;
        }
        StringBuilder sb = new StringBuilder(userPrompt);
        int injected = 0;
        for (String clean : refs) {
            try {
                java.nio.file.Path p = root.resolve(clean).normalize();
                if (!p.startsWith(root)) {
                    log.warn("[@file] 引用路径越出项目根, 跳过注入: session={} ref={}", sessionId, clean);
                    continue;
                }
                if (!java.nio.file.Files.isRegularFile(p)) {
                    log.warn("[@file] 引用文件不存在, 跳过注入: session={} ref={}", sessionId, clean);
                    continue;
                }
                long size = java.nio.file.Files.size(p);
                if (size > maxBytes) {
                    log.warn("[@file] 引用文件超上限({}B), 跳过注入: session={} ref={} size={}",
                        maxBytes, sessionId, clean, size);
                    continue;
                }
                String content = java.nio.file.Files.readString(p, java.nio.charset.StandardCharsets.UTF_8);
                if (content.length() > maxChars) {
                    content = content.substring(0, maxChars) + "\n…[内容过长已截断]";
                }
                sb.append("\n\n【引用文件 @").append(clean).append("】\n").append(content);
                injected++;
            } catch (Exception e) {
                log.warn("[@file] 引用文件读取失败, 跳过注入: session={} ref={} err={}", sessionId, clean, e.toString());
            }
        }
        if (injected > 0 && log.isInfoEnabled()) {
            log.info("[@file] 本轮注入引用文件 {} 个: session={} 增量字符={}",
                injected, sessionId, sb.length() - userPrompt.length());
        }
        return sb.toString();
    }

    // ════════════════════════════════════════════════════════════════════════
    // [附件双模式 · 统一附件表 contentId · 用户拍板 2026-09-02] 辅助解析
    // ════════════════════════════════════════════════════════════════════════

    /**
     * [附件双模式] path 附件校验 + 附件表注册 → 可消费 AttachmentRequest（base64=null 路径通道）。
     *
     * <p><b>校验链</b>（local-read 本地直读外部磁盘路径 = 把宿主机文件路径暴露给后端，必须严格校验）：
     * <ol>
     *   <li>{@code Files.exists}（文件真实存在，非空目录）</li>
     *   <li>{@code Files.size ≤ 200MB}（{@link #PATH_ATTACHMENT_MAX_BYTES}）</li>
     *   <li>防穿越：{@code normalize} 后禁 {@code ..} 路径段 / 符号链接（防指向任意系统文件）</li>
     * </ol>
     * 任一失败 → warn 并返回 null（fail loud，调用方跳过该附件）。
     *
     * <p><b>扩展名不再设白名单</b>（用户裁定 2026-09-18「所有文件都允许走 path 通道」）：原
     * {@code PATH_ATTACHMENT_ALLOWED_EXTENSIONS} 15 项白名单已移除，任意扩展名（含无扩展名）均可登记。
     * 理由：path 通道是「前后端同机 · 用户自己选的文件」通道，扩展名不是安全边界——真正的边界是上列
     * 三道门；白名单只起到「静默丢弃用户附件」的副作用（zip/txt/csv/md/ogg/m4a/bmp 全部到不了模型）。
     * 未知扩展名的 mediaType 由 {@link #PATH_EXT_TO_MEDIA_TYPE} 回落 {@code application/octet-stream}。
     *
     * <p><b>注册</b>：{@code attachmentService.register(sessionId, path, mediaType, filename, size, "path")}
     * → contentId = attachments 自增 id（零拷贝：不复制进 store，附件表 path 记外部绝对路径）。
     *
     * @param sessionId 会话 id
     * @param att       path 附件（path 非空已由调用方保证）
     * @return 已注册附件的 AttachmentRequest（type, contentId, filename, mediaType, base64=null, path）；校验/注册失败 → null
     */
    private AttachmentRequest resolveAttachmentPath(String sessionId, AttachmentRequest att) {
        if (attachmentService == null) {
            log.warn("[attachments path] AttachmentService 未注入，跳过 path 附件: path={} type={} filename={}",
                att.path(), att.type(), att.filename());
            return null;
        }
        String rawPath = att.path();
        Path p = normalizeAndValidatePath(rawPath);
        if (p == null) {
            return null; // 校验失败已 warn（fail loud）
        }
        String filename = (att.filename() != null && !att.filename().isBlank())
            ? att.filename() : p.getFileName().toString();
        // [全扩展名放行 · 用户裁定 2026-09-18] 此处原有 PATH_ATTACHMENT_ALLOWED_EXTENSIONS 白名单校验
        //   （ext 不在 15 项内 → warn + return null）已整条移除：任意扩展名/无扩展名均可登记走 path 通道。
        //   ext 仍用于下方 mediaType 推断（PATH_EXT_TO_MEDIA_TYPE，未知 → application/octet-stream）。
        String ext = extensionOf(filename);
        long size;
        try {
            if (!Files.exists(p) || Files.isDirectory(p)) {
                log.warn("[attachments path] path 附件不存在或为目录，跳过: path={}", rawPath);
                return null;
            }
            size = Files.size(p);
        } catch (IOException e) {
            log.warn("[attachments path] path 附件读元数据失败，跳过: path={} 原因={}", rawPath, e.toString());
            return null;
        }
        if (size > PATH_ATTACHMENT_MAX_BYTES) {
            log.warn("[attachments path] path 附件超 200MB 上限，跳过: path={} size={}B", rawPath, size);
            return null;
        }
        // mediaType 推断：优先请求体 mediaType，否则扩展名映射，最后 octet-stream
        String mediaType = (att.mediaType() != null && !att.mediaType().isBlank())
            ? att.mediaType() : PATH_EXT_TO_MEDIA_TYPE.getOrDefault(ext, "application/octet-stream");
        try {
            long contentId = attachmentService.register(sessionId, p.toString(), mediaType, filename, size, "path");
            AttachmentRequest resolved = new AttachmentRequest(att.type(), String.valueOf(contentId),
                filename, mediaType, null, p.toString());
            if (log.isDebugEnabled()) {
                log.debug("[attachments path] path 附件注册附件表: contentId={} type={} filename={} mediaType={} size={}B path={}",
                    contentId, att.type(), filename, mediaType, size, p);
            }
            return resolved;
        } catch (Exception e) {
            log.warn("[attachments path] path 附件注册附件表失败，跳过: path={} 原因={}", rawPath, e.toString());
            return null;
        }
    }

    /**
     * [附件双模式] path 绝对路径安全校验 + normalize。
     *
     * <p><b>防穿越</b>：外部绝对路径可能含 {@code ..}（越权指向白名单外文件）或为符号链接（指向任意系统
     * 文件）——normalize 后逐段检查含 {@code ..} 即拒绝；{@code Files.isSymbolicLink} 拒绝符号链接本身。
     * Windows 绝对路径 normalize 后不残留 {@code ..}（无法上卷），再显式逐段校验兜底（Unix 相对场景）。
     *
     * @param raw 原始 path（调用方保证非空）
     * @return normalize 后绝对 Path；非法 → null（内部 warn，fail loud）
     */
    private Path normalizeAndValidatePath(String raw) {
        Path p;
        try {
            p = Path.of(raw).toAbsolutePath().normalize();
        } catch (Exception e) {
            log.warn("[attachments path] path 附件解析失败，跳过: path={} 原因={}", raw, e.toString());
            return null;
        }
        for (Path segment : p) {
            if ("..".equals(segment.toString())) {
                log.warn("[attachments path] path 附件含 .. 穿越段，跳过: path={} normalized={}", raw, p);
                return null;
            }
        }
        try {
            if (Files.isSymbolicLink(p)) {
                log.warn("[attachments path] path 附件为符号链接，跳过: path={}", raw);
                return null;
            }
        } catch (Exception e) {
            log.warn("[attachments path] path 附件符号链接探测失败，跳过: path={} 原因={}", raw, e.toString());
            return null;
        }
        return p;
    }

    /** 取文件名扩展名（小写，无点）· filename="a.PDF" → "pdf"；无扩展名 → "". */
    private static String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase();
    }

    // ════════════════════════════════════════════════════════════════════════
    // [mediaType 通配符归一化] 防御性兜底 · 唯一入口 = resolveAttachments 循环首行
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 把通配符 MIME（subtype 为字面量 {@code *}）按扩展名归一为真实 MIME。
     *
     * <p><b>缺陷（实测铁证）</b>：前端 {@code front/src/utils/pathAttachment.ts:57}
     * （{@code classifyAttachmentPath}）对图片/视频/音频发的是<b>字面量</b> {@code 'image/*'} /
     * {@code 'video/*'} / {@code 'audio/*'}，<b>不是真实 MIME</b>。该值在 A1 各分支被原样透传，
     * 最终落到 {@code LlmAgentLoop.registerRunPromptImages} →
     * {@code ImageAttachmentStore.storeWithId}，而 store 按 {@code {id}.{ext}} 落盘、ext 由
     * {@code mediaType.split('/')[1]} 推得（{@code ImageAttachmentStore:114-123}，对齐 CC
     * imageStore.ts:34）⇒ 通配符下 ext = {@code "*"} ⇒ <b>文件名非法</b>。
     *
     * <p>{@code ~/.nexusai/logs/backend.log:70449-70450}（2026-09-17 22:13:43）实测：
     * <pre>
     * 图片落盘失败：session=sess-569ef8ea id=2100589017534963712 mediaType=image/* 原因=Illegal char &lt;*&gt; at index 20
     * </pre>
     * id 为雪花 id ⇒ 该图走「≤5MB base64 直传」通道。后果：①该图<b>彻底丢</b>（image-cache 无文件，
     * 模型侧既无 image block 也无路径说明）；②前端 F5 按 {@code image_paste_ids} 批量拉图 <b>cache miss</b>。
     * 大图走 upload 通道（带真实 {@code Content-Type}），故该缺陷长期被掩盖 —— 只有小图会带着通配符上线。
     *
     * <p><b>为什么必须后端兜底（不能只改前端）</b>：{@code mediaType} 是<b>请求体可构造的输入</b>
     * （{@code POST /chat} 的 {@code attachments[].mediaType}）——任何客户端（旧版前端 / 脚本 /
     * 第三方集成）都能发 {@code image/*}。只改前端 1 个源只覆盖「本版前端」，后端仍会因非法文件名
     * 丢掉<b>用户的图</b>。本方法落在发送侧 A1（{@link #resolveAttachments}）= 全部消费链的唯一共同上游。
     *
     * <p><b>归一化规则</b>（扩展名来源：filename 优先，path 兜底）：
     * <ol>
     *   <li>扩展名命中 {@link #PATH_EXT_TO_MEDIA_TYPE} → 用映射值（png/jpg/mp4/mp3/…）</li>
     *   <li>否则扩展名形如 {@code [a-z0-9]{1,10}}（合法文件名字符段）→ {@code 主类型/扩展名}
     *       （bmp/ogg/m4a 等<b>不在 15 项映射里但前端确实会发</b>的扩展名走此支，保住「文件名与字节一致」）</li>
     *   <li>否则（无扩展名 / 扩展名含 {@code *} 等非法字符）→ 按主类型的安全默认：
     *       image→{@code image/png}、video→{@code video/mp4}、audio→{@code audio/mpeg}、其余
     *       → {@code application/octet-stream}</li>
     * </ol>
     *
     * <p><b>边界</b>：非通配符（subtype ≠ {@code *}，含 null / 无斜杠）<b>原样返回</b>，零行为变更；
     * 只改 mediaType 的<b>值</b>，<b>不改任何控制流</b>（该丢的附件照丢，三道门 / 限额门 / 魔数门一律不放宽）。
     *
     * @param att 请求体附件（可为 null 字段）
     * @return mediaType 已归一化的新附件记录（非通配符 → 同一实例）
     */
    private static AttachmentRequest normalizeWildcardMediaType(AttachmentRequest att) {
        String mediaType = att.mediaType();
        if (!isWildcardMediaType(mediaType)) {
            return att;
        }
        String ext = extensionOf(att.filename());
        if (ext.isEmpty() && att.path() != null && !att.path().isBlank()) {
            String base = att.path();
            try {
                Path p = Path.of(base);
                if (p.getFileName() != null) {
                    base = p.getFileName().toString();
                }
            } catch (Exception ignored) {
                // 路径形态非法 → 原样交给 extensionOf 再取一次（它自带「无点/点结尾 → ""」兜底）
            }
            ext = extensionOf(base);
        }
        String normalized = PATH_EXT_TO_MEDIA_TYPE.get(ext);
        if (normalized == null) {
            normalized = ext.matches("[a-z0-9]{1,10}")
                ? majorTypeOf(mediaType) + "/" + ext
                : defaultMediaTypeOfMajorType(mediaType);
        }
        if (log.isWarnEnabled()) {
            log.warn("[A1 attachments] mediaType 为通配符（前端字面量 'image/*' 等），已按扩展名归一化为真实 MIME: "
                    + "type={} filename={} contentId={} path={} 原={} 归一={} 扩展名={}"
                    + "（不归一化会让 image-cache 落盘文件名 {id}.* 非法 ⇒ 图彻底丢，实测 backend.log:70449）",
                att.type(), att.filename(), att.contentId(), att.path(), mediaType, normalized,
                ext.isEmpty() ? "(无)" : ext);
        }
        return new AttachmentRequest(att.type(), att.contentId(), att.filename(), normalized,
            att.base64(), att.path());
    }

    /**
     * 是否通配符 MIME · subtype 段恰为单个 {@code *} 字符（前端 pathAttachment.ts 的字面量形态，
     * 图片 / 视频 / 音频三条分别发出）。
     * 无斜杠 / 斜杠结尾 / null / 空白 → false（不属通配符形态，不得误判成需归一化）。
     */
    private static boolean isWildcardMediaType(String mediaType) {
        if (mediaType == null) {
            return false;
        }
        String mt = mediaType.trim();
        int slash = mt.indexOf('/');
        if (slash < 0 || slash == mt.length() - 1) {
            return false;
        }
        return "*".equals(mt.substring(slash + 1).trim());
    }

    /** 取 MIME 主类型（小写）· {@code image/*} → {@code image}；无斜杠 → 空串。 */
    private static String majorTypeOf(String mediaType) {
        int slash = mediaType.indexOf('/');
        return slash > 0 ? mediaType.substring(0, slash).trim().toLowerCase() : "";
    }

    /** 通配符 MIME 的安全默认（扩展名推不出时按主类型给）· 未知主类型 → {@code application/octet-stream}。 */
    private static String defaultMediaTypeOfMajorType(String mediaType) {
        return switch (majorTypeOf(mediaType)) {
            case "image" -> "image/png";
            case "video" -> "video/mp4";
            case "audio" -> "audio/mpeg";
            default -> "application/octet-stream";
        };
    }

    /**
     * [附件双模式] contentId → 附件表记录校验（统一解析入口 · 附件表 contentId 全局唯一）。
     *
     * <p>附件表命中且（mediaTypePrefix 为空 或 记录 mediaType 以该前缀开头）→ 返回记录；
     * 附件表未注入 / 无记录 / mediaType 前缀不符（旧 id 撞号异物，不应按目标类型消费）→ null。
     * <p><b>mediaTypePrefix 语义</b>：pdf 分支传 {@code "application/pdf"} 防撞 image-cache 旧 id；
     * media 分支传 null（video/audio 多前缀，仅存在性校验）；image 分支传 {@code "image/"}。
     *
     * @param sessionId     会话 id（预留，附件表按会话查询可后续收紧；当前 getContent 全库唯一 id）
     * @param contentId     附件表自增 id
     * @param mediaTypePrefix mediaType 前缀约束（可 null = 仅存在性校验）
     * @return 附件表记录；未命中/类型不符 → null
     */
    private AttachmentRecord resolveContentIdInTable(String sessionId, long contentId, String mediaTypePrefix) {
        if (attachmentService == null) {
            if (log.isDebugEnabled()) {
                log.debug("[attachments] AttachmentService 未注入，跳过附件表解析: contentId={}", contentId);
            }
            return null;
        }
        AttachmentRecord rec = attachmentService.getContent(contentId);
        if (rec == null) {
            return null;
        }
        if (mediaTypePrefix != null && !mediaTypePrefix.isBlank()) {
            String mt = rec.getMediaType();
            if (mt == null || !mt.toLowerCase().startsWith(mediaTypePrefix.toLowerCase())) {
                if (log.isDebugEnabled()) {
                    log.debug("[attachments] 附件表记录 mediaType 与消费类型不符，按未命中处理: contentId={} mediaType={} expectPrefix={}",
                        contentId, mt, mediaTypePrefix);
                }
                return null;
            }
        }
        return rec;
    }

    private static Map<String, Object> parseArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return Collections.emptyMap();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(argsJson, new com.fasterxml.jackson.core.type.TypeReference<
                    Map<String, Object>>() {});
        } catch (Exception e) {
            return Collections.singletonMap("_raw", argsJson);
        }
    }

    /** In-progress 流任务。 */
    private static final class ChatTask {
        final String sessionId;
        final String userMessageId;
        final String assistantMessageId;
        final AtomicBoolean cancel = new AtomicBoolean(false);

        ChatTask(String sessionId, String userMessageId, String assistantMessageId) {
            this.sessionId = sessionId;
            this.userMessageId = userMessageId;
            this.assistantMessageId = assistantMessageId;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // PR 4 helpers
    // ════════════════════════════════════════════════════════════════════════

    // ─────────────────────────── worktree resume 恢复 ───────────────────────────

    /**
     * resume（会话续聊）时从 transcript 读回 worktree-state → WorktreeCwdTracker，
     * 对齐 CC sessionRestore.ts:332-366 {@code restoreWorktreeForResume}。
     *
     * <p>CC 行为（逐行）：
     * <ol>
     *   <li>{@code getCurrentWorktreeSession()} 有 fresh 会话 → {@code saveWorktreeState(fresh)}
     *       优先，跳过 transcript 恢复（:336-339，残留 3）</li>
     *   <li>无 worktreeSession（transcript 无 worktree-state / 已退出）→ 不恢复（:340）</li>
     *   <li>{@code process.chdir(worktreePath)} 作为 TOCTOU 安全存在性校验，目录消失 →
     *       {@code saveWorktreeState(null)} 清态（:343-350）</li>
     *   <li>目录存在 → {@code setCwd(worktreePath)} + {@code setOriginalCwd(getCwd())}（:352-353），
     *       此时 {@code getCwd()=worktreePath}（chdir 后），故 <b>originalCwd = worktreePath</b>
     *       （残留 1）；随后 {@code restoreWorktreeSession(worktreeSession)} 恢复完整会话对象
     *       （:359，残留 2）</li>
     * </ol>
     *
     * <p>Java 化差异：CC {@code process.chdir} 改进程 cwd；Java 后端改
     * {@link WorktreeCwdTracker}（sessionKey=稳定 UUID 串）的 cwd/originalCwd/sessionWorktree 三态，
     * 工具执行时经 {@code getCwd/getOriginalCwd/getWorktreeSession} 读取。"进入前目录"仍保留在
     * transcript worktreeSession.originalCwd（Enter 时前端传入，Exit 回退读回），resume 不再读它
     * 覆盖 originalCwd（对齐 CC :352-353 精确语义）。
     */
    private void restoreWorktreeForResume(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        // [session-id-short] transcript/WorktreeCwdTracker 键 = sessionId short 直键
        //   （EnterWorktreeTool 用 ctx.sessionId()，二者同源同值）
        String sessionKey = sessionId;
        // [RESIDUAL-FIX 残留 3] fresh 守卫：已有完整 worktree 会话对象 → 跳过 transcript 恢复
        //   （对齐 CC sessionRestore.ts:336-339 getCurrentWorktreeSession() 有值 → saveWorktreeState
        //   (fresh) 优先，不读 transcript 覆盖当前状态）。
        WorktreeCwdTracker.WorktreeSession fresh = WorktreeCwdTracker.getWorktreeSession(sessionKey);
        if (fresh != null) {
            log.info("[ChatService] resume 跳过 transcript 恢复：已有 fresh worktree 会话 "
                    + "session={} worktreePath={}", sessionId, fresh.worktreePath());
            return;
        }
        // workspaceDir 与会话 projectRoot 一致：写侧 EnterWorktreeTool.persistWorktreeState /
        //   ExitWorktreeTool.clearWorktreeState 用**会话绑定项目根**（[TL-W2 P10] 同批改为
        //   SessionProjectRoot.getForSession(ctx.sessionId())，与读侧同一来源）。
        // [TL-W2 P10] 兜底腿已移除 —— 旧实现 resolver 未命中即回落
        //   AutoMemPaths.currentSessionProjectRoot()：本调用点（ChatService:756 @Async chatExecutor）
        //   **早于** LlmAgentLoop.run()，请求线程 ThreadLocal 必空 → 回落 config home ⇒ 读侧 slug
        //   与写侧锚分裂 ⇒ 静默不恢复（且违反「解析不到项目 → 绝不回落 config home」）。
        //   现改为按 sessionId 从全局冻结表现算（SessionProjectRoot.getForSession：未绑定 → null）；
        //   仍无 → 不恢复 worktree（对齐「无绑定项目即无项目缓存」，不读 ThreadLocal）。
        String projectRoot = (sessionProjectRootResolver != null)
                ? sessionProjectRootResolver.apply(sessionId)
                : null;
        if (projectRoot == null || projectRoot.isBlank()) {
            projectRoot = com.nexusai.common.SessionProjectRoot.getForSession(sessionId);
        }
        if (projectRoot == null || projectRoot.isBlank()) {
            log.info("[ChatService] resume 跳过 transcript 恢复：会话 {} 无绑定项目（不回落 config home）", sessionId);
            return;
        }
        Path workspaceDir = Path.of(projectRoot);
        JsonNode worktreeSession = SessionStorage.readWorktreeState(workspaceDir, sessionKey);
        if (worktreeSession == null) {
            // 无 worktree 状态（从未进入 / 已退出）→ 不恢复（CC :340）
            return;
        }
        JsonNode worktreePathNode = worktreeSession.get("worktreePath");
        if (worktreePathNode == null || !worktreePathNode.isTextual()) {
            return;
        }
        String worktreePathStr = worktreePathNode.asText();
        if (worktreePathStr.isBlank()) {
            return;
        }
        Path worktreePath = Path.of(worktreePathStr);
        if (!Files.isDirectory(worktreePath)) {
            // 目录已消失 → 清 tracker（CC :343-350 process.chdir 抛 ENOENT → saveWorktreeState(null)）
            WorktreeCwdTracker.clearCwd(sessionKey);
            WorktreeCwdTracker.clearOriginalCwd(sessionKey);
            WorktreeCwdTracker.clearWorktreeSession(sessionKey);
            log.warn("[ChatService] resume 恢复 worktree 目录已消失，清 tracker: session={} worktreePath={}",
                    sessionId, worktreePathStr);
            return;
        }
        // [RESIDUAL-FIX 残留 1] 对齐 CC :352-353 setCwd(worktreePath) + setOriginalCwd(getCwd())，
        //   此时 getCwd() = worktreePath（chdir 后），故 originalCwd = worktreePath（而非 transcript
        //   里的"进入前目录"——后者仍保留在 transcript 供 Exit 回退读回）。
        WorktreeCwdTracker.setCwd(sessionKey, worktreePath);
        WorktreeCwdTracker.setOriginalCwd(sessionKey, worktreePathStr);
        // [RESIDUAL-FIX 残留 2] 对齐 CC :359 restoreWorktreeSession(worktreeSession) 恢复完整会话
        //   对象（worktreePath/worktreeBranch/worktreeName/hookBased/sessionId）。
        WorktreeCwdTracker.setWorktreeSession(sessionKey, buildWorktreeSession(worktreeSession,
                sessionKey, worktreePathStr));
        log.info("[ChatService] resume 恢复 worktree cwd: session={} worktreePath={} originalCwd={}",
                sessionId, worktreePathStr, worktreePathStr);
    }

    /**
     * [goal V253] resume 恢复目标（/goal）· 对齐 CC claude.exe v2.1.212 的
     * {@code restoreGoalFromTranscript}。
     *
     * <p><b>与 CC 的差异（有意为之）</b>：CC 从 transcript 反推（扫消息找最后一条
     * {@code goal_status} 附件），本仓从 {@code sessions.goal} 列读 —— 因为<b>压缩会剪掉旧的
     * goal attachment</b>，一旦「目标设定」那条落在压缩边界之前，CC 式反推就再也恢复不出来。
     * 列独立于消息生命周期 ⇒ 恢复永远可靠。
     *
     * <p>CC 的其余语义逐条对齐：
     * <ul>
     *   <li>内存已 armed 且注册表里真有该 hook ⇒ 跳过（fresh 守卫，防重复挂 hook）</li>
     *   <li>目标已 met / failed（phase ≠ active）⇒ <b>不</b>复活</li>
     *   <li>恢复<b>只重挂 hook</b>：{@code iterations} / {@code setAt} / {@code tokensAtStart} /
     *       {@code lastReason} <b>原样保留</b> —— CC 的 {@code turnsExecuted} 只在
     *       {@code setGoal()} 与 {@code /goal continue} 归零（goalState.ts:115/131），
     *       {@code resumeGoal()} 保留它</li>
     * </ul>
     *
     * <p>⛔ <b>本方法挂在 {@link #processUserMessage} 上（每条用户消息都跑）</b>，
     * 所以绝不能在这里重置任何计数 —— 否则评估器刚记下的轮数会被下一条用户消息清零
     * （真机缺陷：目标头恒显示「第 1 轮」）。
     */
    /** [monitor-cc] 插件 monitors 自动挂载（required=false：未装配时整层 no-op）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.plugin.PluginMonitorArmService pluginMonitorArmService;

    private void armPluginMonitorsForSession(String sessionId) {
        if (pluginMonitorArmService == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            pluginMonitorArmService.armForSession(sessionId);
        } catch (Exception e) {
            log.warn("[ChatService] 插件 monitors 挂载失败（不影响本轮对话）session={}: {}",
                sessionId, e.toString());
        }
    }

    private void restoreGoalForResume(String sessionId) {
        com.nexusai.application.agent.goal.GoalService goalService =
            goalServiceProvider != null ? goalServiceProvider.getIfAvailable() : null;
        if (goalService == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            long outputTokens = 0L;
            if (sessionAgentStateRegistry != null) {
                com.nexusai.application.agent.AgentState st = sessionAgentStateRegistry.get(sessionId);
                if (st != null) {
                    outputTokens = st.sessionOutputTokens();
                }
            }
            goalService.restoreForResume(sessionId, outputTokens);
        } catch (Exception e) {
            log.warn("[ChatService] resume 恢复目标失败（不影响本轮对话）session={}: {}",
                sessionId, e.toString());
        }
    }

    /**
     * [RESIDUAL-FIX 残留 2] 从 transcript worktreeSession JSON 解析完整 worktree 会话对象 ·
     * 对齐 CC worktree.ts:140-154 {@code WorktreeSession}（worktreeBranch/worktreeName 等
     * optional 字段缺失时为 null / 默认值）。
     */
    private WorktreeCwdTracker.WorktreeSession buildWorktreeSession(JsonNode worktreeSession,
                                                                    String sessionKey,
                                                                    String worktreePathStr) {
        String worktreeBranch = (worktreeSession.get("worktreeBranch") != null
                && worktreeSession.get("worktreeBranch").isTextual())
                ? worktreeSession.get("worktreeBranch").asText() : null;
        String worktreeName = (worktreeSession.get("worktreeName") != null
                && worktreeSession.get("worktreeName").isTextual())
                ? worktreeSession.get("worktreeName").asText() : null;
        boolean hookBased = worktreeSession.path("hookBased").asBoolean(false);
        return new WorktreeCwdTracker.WorktreeSession(worktreePathStr, worktreeBranch, worktreeName,
                hookBased, sessionKey);
    }
}
