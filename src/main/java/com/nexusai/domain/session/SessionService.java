package com.nexusai.domain.session;

import com.alibaba.fastjson2.JSON;
import com.mybatisflex.core.query.QueryWrapper;
import com.nexusai.application.agent.LlmAgentLoop;
import com.nexusai.application.agent.compact.MicroCompactor;
import com.nexusai.application.agent.cost.CacheHitRate;
import com.nexusai.application.agent.cost.CostTracker;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.SessionPermissionOverlay;
import com.nexusai.application.agent.permission.hook.SkillImprovementSuggestionStore;
import com.nexusai.application.agent.subagent.AgentDefinitionRegistry;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.tool.SessionStorage;
import com.nexusai.application.agent.tool.impl.SubagentTool;
import com.nexusai.application.chat.ChatService;
import com.nexusai.common.SessionKeys;
import com.nexusai.model.provider.dto.ModelTags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.nexusai.model.session.dto.SessionCreateRequest;
import com.nexusai.model.session.dto.SessionDto;
import com.nexusai.model.session.dto.SessionGroup;
import com.nexusai.model.session.dto.SessionUpdateRequest;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.infra.exception.NotFoundException;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.repository.session.mapper.SessionMapper;
import com.nexusai.repository.provider.mapper.ModelMapper;
import com.nexusai.repository.provider.mapper.ProviderMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import com.nexusai.repository.session.mapper.MessageMapper;
import com.nexusai.repository.session.mapper.SessionFileMapper;

/**
 * Session 业务逻辑：
 * - list：返回全部会话
 * - getById：单查
 * - create：生成 ID + 默认 time/group/messageCount
 * - update：PATCH 语义（局部更新）
 * - delete：级联删 messages + session_files（FK 已配但显式删更安全）
 */
@Service
public class SessionService {
    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    @Autowired private SessionMapper sessionMapper;
    @Autowired private MessageMapper messageMapper;
    @Autowired private SessionFileMapper sessionFileMapper;
    // Phase 4: 注入 ChatService — session 删除前调 closeSession 触发 ScheduleService.cleanupBySession
    //   SESSION-scope 调度任务在 session 关闭时同步清理 (对齐 CC cronScheduler.ts:329 removeSessionCronTasks)
    @Autowired(required = false) private ChatService chatService;
    // DEL-SH-01: 注入 SkillImprovementSuggestionStore — session 删除时清理该 session 的 suggestion 条目
    //   (对齐 CC AppState.skillImprovement.suggestion 随会话消亡; best-effort, required=false 防循环依赖/缺失)
    @Autowired(required = false) private SkillImprovementSuggestionStore suggestionStore;
    // [S4] 注入 SimpMessagingTemplate —— delete 时先 cancel 在飞 turn（对齐 CC onCancel abort('user-cancel')
    //   REPL.tsx:2147；防止已删会话 in-flight 继续推 STOMP 到已删 topic）。best-effort，required=false。
    @Autowired(required = false) private SimpMessagingTemplate wsTemplate;
    // [A3] 注入 TeamHelpers — session 删除时清理该会话创建的孤儿 team 目录（会话桶 sessionCreatedTeams）
    //   (对齐 CC 进程退出 cleanupSessionTeams; best-effort, required=false 防循环依赖/缺失,
    //   domain.session → application.agent.team 单向无环)
    @Autowired(required = false) private TeamHelpers teamHelpers;
    // [A2] 注入 SpawnInProcess —— delete 时经 registry().cleanupSession  abort 本会话 in-process teammate
    //   （对齐 CC spawnInProcess.ts:184-188 registerCleanup abort；Java 无进程退出，会话删除即触发点）。
    //   best-effort，required=false。
    @Autowired(required = false) private SpawnInProcess spawnInProcess;
    // [cache-hit-fix B] 注入 SessionGitStatusRegistry — session 删除时释放该会话 git status 快照
    //   （对齐 CC 进程随会话结束退出无泄漏；Java 常驻 JVM，会话删除时由外层 evict 防注册表无界增长）。
    //   best-effort，required=false（null → 跳过，不阻塞删除主流程）。
    @Autowired(required = false) private com.nexusai.application.agent.prompt.SessionGitStatusRegistry sessionGitStatusRegistry;
    // [skill-listing-cc-align 2026-09-10] 注入 SessionAgentStateRegistry — 会话删除时移除该会话主 AgentState 映射。
    //   CC 一进程一会话，会话结束即进程退出、内存随进程释放，故 CC 无对应动作；Java 常驻 JVM 必须显式移除，
    //   否则每个「跑过又不再跑」的会话都会留一个陈旧 AgentState（握着该会话完整消息历史）——是本节各注册表里
    //   泄漏量最大的一个。best-effort，required=false（null → 跳过，不阻塞删除主流程）。
    //   domain.session → application.agent 单向依赖（与 sessionGitStatusRegistry 同向，无环）。
    @Autowired(required = false) private com.nexusai.application.agent.SessionAgentStateRegistry sessionAgentStateRegistry;
    // [Phase2 · session-file-panel-collapse-atfile] 会话删除 → 释放该会话改动文件记录（内存 + 快照落盘）
    @Autowired(required = false) private com.nexusai.application.session.SessionFilesRecorder sessionFilesRecorder;
    // [artifact-archive 2026-10-29] 会话删除 → 清理该会话的产物归档目录
    //   （{configHome}/artifacts/{sessionId}）。归档是本应用自己复制的交付物副本，会话没了就没有
    //   任何入口能再访问它们 ⇒ 不清理会随会话数无界占盘。
    //   best-effort，required=false：plain JUnit 直构 service 未注入 → null → 跳过，不阻塞删除主流程。
    //   domain.session → application.session 单向依赖（与 sessionFilesRecorder 同向）。
    @Autowired(required = false)
    private com.nexusai.application.session.SessionArtifactService sessionArtifactService;
    // [terminal 2026-10-29] 会话删除 → 关闭该会话全部集成终端（PTY 进程随后端 kill，否则常驻 JVM 会
    //   残留 shell / dev server 子进程）。best-effort，required=false（plain JUnit 直构 service 未注入
    //   → null → 跳过，不阻塞删除主流程）。domain.session → application.terminal 单向依赖。
    @Autowired(required = false)
    private com.nexusai.application.terminal.TerminalService terminalService;
    // [S1 轨 III] 会话删除 → 回收按 sessionId 键控的两处 agent 层表（DenialTracker 计数槽 /
    //   ClaudemdEngine eager-load one-shot 态）。best-effort，required=false（null → 跳过）。
    @Autowired(required = false)
    private com.nexusai.application.agent.permission.classifier.DenialTracker denialTracker;
    @Autowired(required = false)
    private com.nexusai.application.agent.context.ClaudemdEngine claudemdEngine;
    // [B3] 注入 SubagentTool — mainThreadAgent 写侧校验数据源（registryForSession → findAgent）。
    //   best-effort，required=false：plain JUnit 无容器 → null → 走原逻辑不校验（fail-open）；
    //   生产注入 → 未命中 agentType fail-loud 400（对齐 permissionMode isSettable 范式）。
    //   domain.session → application.agent.tool.impl 单向依赖（与 teamHelpers/spawnInProcess 同向）。
    //   [REWORK 2026-09-04 循环依赖修复] @Lazy 破环：SubagentTool.setAvailableTools(List<Tool>) 注入
    //   全量 Tool bean 含 SendMessageTool，而 SendMessageTool @Autowired SessionService → 若此处直接注入
    //   SubagentTool 即形成 SessionService→SubagentTool→SendMessageTool→SessionService 环，Spring Boot 3.5
    //   默认禁循环依赖 → APPLICATION FAILED TO START。@Lazy 注入懒代理，首次使用才解析真 bean，环已破。
    @Autowired(required = false)
    @Lazy
    private SubagentTool subagentTool;

    /**
     * [Fix-Lifecycle 附录 D] 注入 NotificationQueue —— delete 时先原子关闭本会话 task-notification
     * （建关闭栅栏 + 移除排队项 + 触发在飞消费取消回调），结尾再二次清扫，防已删会话误唤醒 headless。
     */
    @Autowired(required = false)
    private com.nexusai.application.agent.tasks.NotificationQueue notificationQueue;

    /**
     * [Fix-Lifecycle] 注入 SendMessageTool —— delete 结尾清理本会话 teammateHopGuard 状态。
     * @Lazy 破环：SendMessageTool @Autowired SessionService → 避免 Spring Boot 循环依赖失败。
     */
    @Autowired(required = false)
    @Lazy
    private com.nexusai.application.agent.tool.impl.SendMessageTool sendMessageTool;

    /** [Fix-Recovery] 会话删除时清理孤儿恢复幂等态（单向依赖无环）。 */
    @Autowired(required = false)
    private com.nexusai.application.agent.subagent.OrphanTeammateRecoveryService orphanTeammateRecoveryService;

    /** [Fix-Recovery] 会话删除时最早取消该会话的 stranded 重试与在途任务（单向依赖无环）。 */
    @Autowired(required = false)
    private com.nexusai.application.agent.subagent.StrandedAgentRetryManager strandedAgentRetryManager;

    public void setOrphanTeammateRecoveryService(
            com.nexusai.application.agent.subagent.OrphanTeammateRecoveryService orphanTeammateRecoveryService) {
        this.orphanTeammateRecoveryService = orphanTeammateRecoveryService;
    }

    public void setStrandedAgentRetryManager(
            com.nexusai.application.agent.subagent.StrandedAgentRetryManager strandedAgentRetryManager) {
        this.strandedAgentRetryManager = strandedAgentRetryManager;
    }

    /**
     * [cache-savings] 模型/provider mapper · 会话读取路径派生 {@code SessionDto.cacheHitRate} 的
     * 协议分派原料（anthropic 分母含 cache 两项；deepseek/openai 的 input 已含 cache hit）。
     * best-effort，required=false：非 Spring 单测（直构 service）未注入 → 非 anthropic 语义回落，不抛。
     * ⛔ 不另造取 mapper 的路径（口径单点 = {@link com.nexusai.application.agent.cost.CacheHitRate}）。
     */
    @Autowired(required = false)
    private ModelMapper modelMapper;
    @Autowired(required = false)
    private ProviderMapper providerMapper;

    /**
     * 会话列表 · 全量查询 + <b>显式定序</b>：{@code updated_at DESC, id ASC}。
     *
     * <p><b>WHY 必须有 ORDER BY</b>：原实现走 {@code selectAll()} 裸查，SQL 无 ORDER BY ——
     * SQLite 对无 ORDER BY 的查询<b>不保证行序</b>（走 {@code idx_sessions_updated} 时通常恰好是
     * updated_at 序，一旦改走全表扫描/其它索引即变）。前端 F5 重拉后序与「新建会话前插」不一致，
     * 即用户报的「左栏会话列表排序不固定」。
     *
     * <p><b>口径（与前端同一条，改这里必须同步改）</b>：前端唯一口径在
     * {@code front/src/utils/sessionOrder.ts} 的 {@code compareSessions}。两处必须同向：
     * updated_at 降序（最近活动在前），同值按 id 升序。
     *
     * <p><b>为什么 tie-breaker 必需</b>：{@code updated_at} 列声明为 {@code TEXT}（V1__init_schema.sql:55
     * {@code TEXT NOT NULL DEFAULT (datetime('now'))}），SQLite 按<b>文本</b>比较；同值时 SQLite
     * 不保证相对顺序 → 排序是「偏序」而非「全序」，行序仍可能漂。补 id 升序后成为确定的全序。
     * id 是 {@code sess-xxxxxxxx} 的 ASCII，普通字符串比较（SQLite TEXT 比较，非
     * locale-aware）与前端 {@code a < b ? -1 : a > b ? 1 : 0} 完全一致（前端刻意不用
     * localeCompare —— 它受 locale 影响、跨环境可能不同）。
     *
     * <p><b>实测精度</b>：DDL 默认值是秒级 {@code datetime('now')}，但本仓全部会话写入口
     * （{@link #create} / {@link #update} / ChatService:2402 / MessageService:1234,1289,1354 /
     * ProjectSessionBindingService:66,94）一律写
     * {@code OffsetDateTime.now().toString()} 的 ISO-8601（纳秒级 + {@code +08:00} 偏移，实测 13 行
     * 全部形如 {@code 2026-09-12T21:18:39.645961+08:00}）→ 文本序 == 时间序，秒级同秒碰撞在该
     * 写入口下不会发生；但 id 兜底仍必需（非「锦上添花」）：既让排序成为全序，也覆盖任何走
     * DDL 默认值写入的行（秒级，批量创建会同秒）。
     *
     * <p><b>[已登记 · 当前不可达的错序陷阱]</b>本定序是「文本序 == 时间序」，前提是列内文本形态统一。
     * 以下两种情形会使该前提破裂（**当前均不可达** —— 已核全仓写入点，但一旦引入即静默错序，
     * 故登记在此）：
     * <ol>
     *   <li><b>混时区偏移</b>：文本序只在所有行同一 UTC 偏移下等于时间序。若有行写 {@code Z}/{@code +00:00}
     *       而另一些写 {@code +08:00}，同一时刻的相对次序会按偏移字面量而非真实时刻排。实测真库
     *       13/13 全部 {@code +08:00}（单机单 JVM 单时区）。根治方向：写侧统一存 UTC
     *       （{@code Instant}）—— 属另一改动，本次未做。</li>
     *   <li><b>DDL 默认值的空格格式</b>：若某行绕过应用写入、走 V1:55 的
     *       {@code DEFAULT (datetime('now'))}，其形态是 {@code 2026-09-12 10:23:45}（空格分隔、无小数）。
     *       空格 {@code 0x20} &lt; {@code 'T'} {@code 0x54} → 该行会整段排到所有 ISO 行之前；
     *       且 JS {@code Date.parse} 对空格格式按**本地时区**解析 → 后端文本序与前端语义分歧。
     *       防回归守卫：{@code SessionListOrderIntegrationTest} 的「出线串形态」用例断言出线
     *       {@code updatedAt} 必为带 {@code T} 的 ISO 串。</li>
     * </ol>
     */
    public List<SessionDto> list() {
        List<SessionRecord> all = sessionMapper.selectListByQuery(
            QueryWrapper.create().orderBy("updated_at", false).orderBy("id", true));
        List<SessionDto> result = new ArrayList<>(all.size());
        for (SessionRecord s : all) {
            result.add(toDto(s));
        }
        return result;
    }

    /**
     * [订阅收窄 2026-11-29] 本地自然日（系统时区）内有消息的会话 id。
     *
     * <p><b>WHY</b>：前端重启后把「全部会话」当 knownSessionIds 常驻订阅 status/permission topic，
     * 本机 500+ 会话 ⇒ 单连接一次 500+ topic。用户裁定「只订阅今天还在活跃的（消息表中今天的自然日），
     * 等用户跟历史的对话了自然就会被订阅」。⛔ 不能用 SessionDto.updatedAt 过滤（它只在生成标题时更新，
     * 发消息不更新 ⇒ 漏掉今天发过消息的老会话）。
     *
     * <p><b>返回 = 两路并集</b>（用户 2026-11-29 裁定）：
     * <ol>
     *   <li>内存 RUNNING 会话（{@link LlmAgentLoop#activeSessionIds}，不新造注册表）——
     *       「今天还没消息但正在跑」的会话也算；后端重启后内存为空是已知可接受项，由第 2 路兜底；</li>
     *   <li>本地自然日有消息的会话（{@code messages.created_at >= 本地 0 点}）。</li>
     * </ol>
     * 当前会话由前端无条件并入名单（不依赖本接口）。
     *
     * <p><b>边界在 Java 算</b>：⛔ 不用 SQLite {@code localtime}（存值已带偏移，再做时区换算会二次偏移）。
     * 阈值形态见 {@link MessageMapper#selectSessionIdsSince}（存量 = ISO 本地偏移；schema 默认 = UTC 短格式）。
     * ⛔ 不用 {@code SessionDto.updatedAt}（只在生成标题时更新，发消息不更新）。
     *
     * @return 会话 id 并集（去重；RUNNING 在前，其余按 id 排序）
     */
    public List<String> activeTodaySessionIds() {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        // 形态① 本仓实际写入口径：OffsetDateTime.toString()（本地偏移，如 2026-11-29T14:30:01.965+08:00）
        String sinceIso = today.atStartOfDay().toString();   // 2026-11-29T00:00
        // 形态② schema DEFAULT datetime('now') 的 UTC 短格式：本地 0 点换算到 UTC
        String sinceUtcShort = today.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC)
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        Set<String> union = new LinkedHashSet<>();
        // 路①：内存运行态（哨兵 no-session 不是真实会话，剔除）
        for (String id : LlmAgentLoop.activeSessionIds()) {
            if (id != null && !SessionKeys.isNoSession(id)) union.add(id);
        }
        // 路②：本地自然日有消息
        List<String> ids = messageMapper.selectSessionIdsSince(sinceIso, sinceUtcShort);
        if (ids != null) union.addAll(ids);
        if (log.isDebugEnabled()) {
            log.debug("[SessionService] activeToday: sinceIso={} sinceUtcShort={} running={} → 并集 {} 个会话",
                sinceIso, sinceUtcShort, LlmAgentLoop.activeSessionIds().size(), union.size());
        }
        return new ArrayList<>(union);
    }

    /** {@link #search} 的每页条数上限（防止前端传超大 size 把整表拉回）。 */
    public static final int SEARCH_MAX_PAGE_SIZE = 50;

    /**
     * 会话模糊搜索（标题 / id 子串匹配 · 分页）· {@code GET /api/v1/sessions/search}。
     *
     * <p><b>WHY 放到 DB 而不是前端过滤</b>：左栏 / 搜索面板此前只过滤「已加载的那一份会话数组」，
     * 会话多了之后旧会话根本搜不到（用户实测：搜索是假的）。这里按 {@code LIKE %kw%} 直接查库，
     * 定序与 {@link #list} 同口径（{@code updated_at DESC, id ASC}）⇒ 翻页不会重复/漏行。
     *
     * <p>口径：空白关键词 = 全部会话（按最近活跃分页，供面板空查询时显示「最近会话」）；
     * {@code %}/{@code _}/{@code \} 按字面量匹配（用户输入的通配符不放大结果集）。
     *
     * @param query    关键词（可为 null/空白）
     * @param page     页号（1 起，越界自动收敛）
     * @param pageSize 每页条数（1..{@value #SEARCH_MAX_PAGE_SIZE}）
     */
    public com.nexusai.model.session.dto.SessionSearchPage search(String query, int page, int pageSize) {
        int p = Math.max(1, page);
        int ps = Math.min(SEARCH_MAX_PAGE_SIZE, Math.max(1, pageSize));
        String kw = query == null ? "" : query.trim();
        QueryWrapper countQw = QueryWrapper.create();
        QueryWrapper listQw = QueryWrapper.create();
        if (!kw.isEmpty()) {
            String pattern = likePattern(kw);
            // ESCAPE '\'：让用户输入里的 % / _ 按字面量匹配
            String cond = "(title LIKE ? ESCAPE '\\' OR id LIKE ? ESCAPE '\\')";
            countQw.where(cond, pattern, pattern);
            listQw.where(cond, pattern, pattern);
        }
        long total = sessionMapper.selectCountByQuery(countQw);
        List<SessionRecord> rows = total == 0 ? List.of()
            : sessionMapper.selectListByQuery(listQw
                .orderBy("updated_at", false)
                .orderBy("id", true)
                .limit((p - 1) * ps, ps));
        List<SessionDto> items = new ArrayList<>(rows.size());
        for (SessionRecord s : rows) {
            items.add(toDto(s));
        }
        return new com.nexusai.model.session.dto.SessionSearchPage(items, total, p, ps);
    }

    /** LIKE 模式串：转义 {@code \ % _} 后包成 {@code %kw%}（与上面 {@code ESCAPE '\'} 配套）。 */
    private static String likePattern(String kw) {
        return "%" + kw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    public SessionDto getById(String id) {
        SessionRecord s = sessionMapper.selectOneById(id);
        if (s == null) throw new NotFoundException("Session " + id + " not found");
        return toDto(s);
    }

    /**
     * 读会话实体（{@code SessionCreateTool} 护栏判定用）· 不存在 → null，不抛。
     *
     * <p>与 {@link #getById} 的差别：护栏路径只想知道「父会话还在不在 / 深度多少」，
     * 不该因 404 语义差异在工具里产生异常分支。
     */
    public SessionRecord getRecord(String id) {
        return (id == null || id.isBlank()) ? null : sessionMapper.selectOneById(id);
    }

    /**
     * ListAgents 的 Peer sessions 目录一次最多读取的 DB 会话行数。
     *
     * <p>按 {@code updated_at} 倒序取<b>最近</b>的这一批（见 {@link #listPeerSessionSummaries()}）。
     * 调用方用「返回行数 == 本上限」判定可能还有更旧的行未被读到。
     */
    public static final int PEER_SESSION_SUMMARY_LIMIT = 200;

    /**
     * ListAgents 的 Peer sessions 目录来源：<b>DB 里最近的至多
     * {@value #PEER_SESSION_SUMMARY_LIMIT} 个会话</b>（只取 id / title / updated_at，不加载消息）。
     *
     * <p><b>WHY 用 DB 而不是运行期注册表</b>：本仓的产品口径是「会话记录在即可投递并唤醒」
     * （重启后收件人解析会按 DB 记录补登记 endpoint，见 {@code PeerEndpointActivator}）。
     * 若列表只读内存注册表，重启后注册表为空 ⇒ 明明能发的会话在列表里看不到。
     * 运行态（running / idle）仍由 {@code PeerSessionRegistry} 判定，本方法只回答「存在」。
     *
     * <p><b>为什么只取三列</b>：会话表可能很大，且 messages 在另一张表；列表只需要 id（身份键）、
     * title（展示名）与 updated_at（定序）。返回的 {@link SessionRecord} 其余字段为 null ——
     * 调用方不得当作完整会话使用。
     *
     * <p><b>定序与上限</b>：{@code updated_at DESC, id ASC}（与 {@link #list} 同一口径，保证输出稳定），
     * 同一查询附加 {@code LIMIT} {@value #PEER_SESSION_SUMMARY_LIMIT} —— 只取最近的一批，
     * 避免会话表变大后把整表拉进内存。
     *
     * <p><b>已删除</b>：本仓删除 = 删行（{@link #delete} → {@code deleteById}），没有软删列
     * ⇒ 不出现在本查询结果里即为「已删除」。
     *
     * @return 会话摘要行（永不为 null，行数 ≤ {@value #PEER_SESSION_SUMMARY_LIMIT}；
     *         表读失败向上抛，由调用方降级）
     */
    public List<SessionRecord> listPeerSessionSummaries() {
        return sessionMapper.selectListByQuery(
            QueryWrapper.create()
                .select("id", "title", "updated_at")
                .orderBy("updated_at", false)
                .orderBy("id", true)
                .limit(PEER_SESSION_SUMMARY_LIMIT));
    }

    /**
     * 统计某会话派生的同级会话数（V328 列 {@code derived_from_session_id}）。
     *
     * <p>用于 SessionCreate 的单父派生上限（防「会话爆炸」）。按行计数，不判状态 ——
     * 派生后又被删除的会话不减计数（同一父会话的累计派生次数即配额消耗）。
     */
    public long countDerivedFrom(String parentSessionId) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return 0L;
        }
        return sessionMapper.selectCountByQuery(
            QueryWrapper.create().eq("derived_from_session_id", parentSessionId));
    }

    /**
     * 现存派生会话总数（V328 非空行）—— SessionCreate 的全局活跃派生上限用。
     *
     * <p>删除会话即释放配额（本仓删除 = 删行）。
     */
    public long countAllDerived() {
        return sessionMapper.selectCountByQuery(
            QueryWrapper.create().where("derived_from_session_id IS NOT NULL"));
    }

    /**
     * 写入派生来源与深度（{@code SessionCreateTool} 创建成功后唯一写入口）。
     *
     * <p>走「整行读 → 改两列 → 整行写」：不依赖 MyBatis-Flex 的 null 字段更新策略
     * （策略若是 ignored，只设两列的 patch 会把其它列写成 null）。调用点紧跟
     * {@link #create}，与 {@link #update} 同款 read-modify-write 语义。
     *
     * @param sessionId       新建会话 id
     * @param parentSessionId 创建者会话 id
     * @param depth           派生深度（父=0 派生的 = 1，再派生 = 2）
     */
    public void markDerived(String sessionId, String parentSessionId, int depth) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) throw new NotFoundException("Session " + sessionId + " not found");
        s.setDerivedFromSessionId(parentSessionId);
        s.setDerivedDepth(depth);
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
    }

    /**
     * 是否分叉会话（V297 列 {@code forked_from} 非空）· SessionStart hook
     * {@code source='fork'} 的判据。读不到会话 → false（不抛，hook 侧按 startup 兜底）。
     */
    public boolean isForkedSession(String id) {
        if (id == null || id.isBlank()) return false;
        SessionRecord s = sessionMapper.selectOneById(id);
        return s != null && s.getForkedFrom() != null && !s.getForkedFrom().isBlank();
    }

    public SessionDto create(SessionCreateRequest req) {
        // 业务校验：title 与 modelName 至少传一个
        boolean hasTitle = req.title() != null && !req.title().isBlank();
        boolean hasModelName = req.modelName() != null && !req.modelName().isBlank();
        if (!hasTitle && !hasModelName) {
            throw new ValidationException("Session requires at least one of: title, modelName");
        }
        // [S3 · F-03a · 档二服务深守卫 2026-09-14 用户裁定] mainProjectId 必填。
        //   WHY 与 SessionController 的 @Valid 并存：@Valid 只覆盖 HTTP 入口（curl 也走那条），
        //   挡不住<b>域内直构</b>——SessionServiceTest 里 create_persistsBareModeTrue /
        //   create_nullBareModeStaysNull 就是直接 new SessionCreateRequest(...) 调本方法，
        //   @Valid 完全不参与。守卫放这里才能保证「未绑定会话」在服务层不可构造。
        //   判据是 isBlank 而非 ==null：前端 EMPTY_PROJECT.id === '' 会送空串，@NotNull 挡不住 ⇒ 空转。
        //   fail loud（规则十二）：抛 ValidationException ⇒ GlobalExceptionHandler → 400，不静默跳过。
        //   本守卫的鉴别装置：SessionServiceTest.create_blankMainProjectId_throws
        //   （判据退回 ==null ⇒ 该用例红；create_missingMainProjectId_throws 仍绿）。
        if (req.mainProjectId() == null || req.mainProjectId().isBlank()) {
            log.warn("[SessionService] create 拒绝：mainProjectId 缺失或空白（title={}）",
                req.title());
            throw new ValidationException("Session requires mainProjectId");
        }

        // T2.2 对齐 CC: model_name 仅在显式传入时落库（会话 override），否则 null。
        //   null 合法 —— 读时由 ChatService.resolveModelNameForSession 运行时解析:
        //   req.modelName → session.model_name → settings.main_model_id → DEFAULT_MODEL

        SessionRecord s = new SessionRecord();
        s.setId(generateId("sess"));
        // [D5] tag 自由文本：缺省默认 DS（保持默认路径行为不漂移），非法值经 ModelTags.normalize
        //   fail-loud 400（1-8 位大写字母/数字，如 MM / OR / GRO）。
        s.setModelTag(req.model() != null ? ModelTags.normalize(req.model()) : ModelTags.DEFAULT);
        s.setModelName(hasModelName ? req.modelName() : null);
        s.setTitle(hasTitle ? req.title() : req.modelName());
        // [title-cc-align V66] 显式命名标志 · 对齐 CC initialName → hasExplicitTitle=true
        //   （initReplBridge.ts:299-311）：创建传真实标题（非占位）→ titleExplicit=1（count3 不覆盖，
        //   视为显式命名）；占位/默认（"新会话"/=modelName/null）→ 0（count1/count3 可自动生成）。
        //   判定复用 ChatService.isDefaultTitle（MAJOR-4：package-private → public static 供跨包调用）。
        s.setTitleExplicit(ChatService.isDefaultTitle(req.title(), req.modelName()) ? 0 : 1);
        s.setTime("现在");
        s.setSessionGroup(SessionGroup.current.name());
        s.setTabId(null);
        s.setMainProjectId(req.mainProjectId());
        s.setMessageCount(0);
        // [V33] bare（精简）模式会话级开关：仅显式传入时落库（会话 override），null 不设（回落 env/默认 false）
        if (req.bareMode() != null) {
            s.setBareMode(req.bareMode() ? 1 : 0);
        }
        String now = OffsetDateTime.now().toString();
        s.setCreatedAt(now);
        s.setUpdatedAt(now);

        sessionMapper.insert(s);
        return toDto(s);
    }

    public SessionDto update(String id, SessionUpdateRequest req) {
        SessionRecord s = sessionMapper.selectOneById(id);
        if (s == null) throw new NotFoundException("Session " + id + " not found");

        if (req.title() != null) {
            // [title-cc-align V66] 显式 /rename → titleExplicit=1（永不自动覆盖）· 对齐 CC
            //   getCurrentSessionTitle（initReplBridge.ts:349-351 hasExplicitTitle → return true）
            s.setTitle(req.title());
            s.setTitleExplicit(1);
        }
        // [D5] 写路径与 create 同一套校验（非法值 fail-loud 400，不静默落脏值）
        if (req.model() != null) s.setModelTag(ModelTags.normalize(req.model()));
        if (req.modelName() != null) s.setModelName(req.modelName());
        if (req.mainProjectId() != null) s.setMainProjectId(req.mainProjectId());
        // [V33] bare（精简）模式会话级开关：PATCH 语义，仅显式传入时更新（null 不改动）
        if (req.bareMode() != null) s.setBareMode(req.bareMode() ? 1 : 0);
        // [V44] 会话级权限模式覆盖：PATCH 语义，仅显式传入时更新（null 不改动）。写侧 isSettable
        //   校验——值必须在 6 值集合（default/plan/acceptEdits/bypassPermissions/dontAsk/auto），
        //   否则 fail-loud（ValidationException 400）而非静默折叠最严格 DEFAULT（列必须存 CC 串
        //   acceptEdits 而非枚举 name ACCEPT_EDITS，双防）。存 CC 串原样（round-trip 保真），非枚举 name。
        if (req.permissionMode() != null) {
            if (!PermissionMode.isSettable(req.permissionMode())) {
                throw new ValidationException(
                    "permissionMode 非法（允许 default/plan/acceptEdits/bypassPermissions/dontAsk/auto）");
            }
            String ccLiteral = req.permissionMode().trim();
            s.setPermissionMode(ccLiteral);
            // [权限胶囊同步] 只写列不够：V75 SESSION setMode 在 per-turn 合并中优先于本列
            //   （appState 侧 mode 胜出）⇒ 列里的旧 setMode 会把胶囊/运行时盖回去
            //   （实测：permission_mode=bypassPermissions 但列 mode=acceptEdits，点「绕过权限」弹回）。
            //   用户显式切换 = 显式 setMode(session)：同步覆盖层 mode，allow/deny/ask 规则原样保留；
            //   列里本来没有 mode 时 syncMode 返回原引用（permission_mode 列就是唯一真源）。
            String syncedRules = SessionPermissionOverlay.syncMode(
                s.getSessionPermissionRules(), PermissionMode.fromString(ccLiteral));
            if (syncedRules != s.getSessionPermissionRules()) {
                s.setSessionPermissionRules(syncedRules);
                if (log.isInfoEnabled()) {
                    log.info("[SessionService] update: session={} permissionMode={} → 同步会话权限覆盖层"
                            + " mode（V75 SESSION setMode 优先级高于 permission_mode 列）", id, ccLiteral);
                }
            }
        }
        // [SP-03] 会话指定主线程 agent（V58 列 main_thread_agent）：PATCH 语义，仅显式传入时更新
        //   （null 不改动）。存 CC agentType 串原样（AgentDefinitionRegistry.findAgent 等价 lookup）；
        //   空串清除 = 回落默认组装链（对齐 permissionMode trim 范式）。
        // [B3] 写侧校验：trim 后非空 → 必须命中 registry.findAgent（按会话解析 registry，
        //   registryForSession），否则 fail-loud 400（对齐 permissionMode isSettable 范式）；
        //   SubagentTool 未接线（plain JUnit）→ log.warn 后走原逻辑不校验（fail-open）。
        if (req.mainThreadAgent() != null) {
            String agentType = req.mainThreadAgent().trim();
            if (agentType.isEmpty()) {
                // 空串清除 = 回落默认组装链（对齐 permissionMode trim 范式）
                s.setMainThreadAgent("");
                if (log.isDebugEnabled()) {
                    log.debug("[SessionService] update: session={} mainThreadAgent 清空（回落默认 agent 组装链）", id);
                }
            } else if (subagentTool != null) {
                AgentDefinitionRegistry registry = subagentTool.registryForSession(id);
                if (registry.findAgent(agentType) == null) {
                    String available = String.join(", ",
                        registry.listAgents().stream().map(a -> a.agentType()).toList());
                    throw new ValidationException(
                        "agent 类型不存在: " + agentType + "，可用: " + available);
                }
                s.setMainThreadAgent(agentType);
                log.info("[SessionService] update: session={} 设置 mainThreadAgent={}（registry 命中，按会话解析）",
                    id, agentType);
            } else {
                log.warn("[SessionService] update: SubagentTool 未接线，mainThreadAgent={} 跳过校验走原逻辑（fail-open）",
                    agentType);
                s.setMainThreadAgent(agentType);
            }
        }
        // [coordinator-session V75] 会话级 coordinator 模式（coordinator_mode 列）：PATCH 语义，
        //   仅显式传入时更新（null 不改动）。三层判定链 会话列 > settings.coordinator_mode_enabled >
        //   feature && env（PromptAlignSettingsResolver.coordinatorModeActive）——本列即「A 会话是
        //   协调者、B 会话不是」的唯一载体（CC 单进程单会话可翻进程 env，Web 多会话不可）。
        //   ⚠️ 清除会话级覆盖（回到「未设置」）本批次未开 API 面：PATCH null 语义是「不改动」，
        //   与 bare_mode/permission_mode 同款（V33/V44 先例），不引入第二种 null 语义。
        if (req.coordinatorMode() != null) {
            s.setCoordinatorMode(req.coordinatorMode() ? 1 : 0);
            if (log.isInfoEnabled()) {
                log.info("[SessionService] update: session={} 会话级 coordinator 模式={}（V75 列，"
                        + "压过 settings/feature/env 三层回落下层）",
                    id, req.coordinatorMode());
            }
        }
        s.setUpdatedAt(OffsetDateTime.now().toString());

        // [V278] 会话级「引入知识库」开关：PATCH 语义（null 不改动）。写 0/1 而非 null ——
        //   列是 NOT NULL DEFAULT 0，且 Flex 更新链不写 null（「清空」会静默变「无操作」）。
        if (req.kbToolsEnabled() != null) {
            s.setKbToolsEnabled(req.kbToolsEnabled() ? 1 : 0);
            if (log.isInfoEnabled()) {
                log.info("[SessionService] update: session={} kbToolsEnabled={}（4 个知识库工具"
                        + "{}主线程工具池）", id, req.kbToolsEnabled(),
                    req.kbToolsEnabled() ? "进入" : "退出");
            }
        }

        // [V283] 左栏置顶：PATCH 语义（null 不改动），写 0/1。
        //   置顶只影响前端展示层排序（置顶区置前），后端 list() 的 ORDER BY 不变。
        if (req.pinned() != null) {
            s.setPinned(req.pinned() ? 1 : 0);
            if (log.isInfoEnabled()) {
                log.info("[SessionService] update: session={} pinned={}", id, req.pinned());
            }
        }

        // [app-layer V337] 会话级「已启动应用」（enabled_apps 列 = schema 门，启动即持久化）。
        //   四态见 SessionUpdateRequest#enabledApps：缺省=不改动；显式 null=清除（回 defaultOpen 种子）；
        //   [] / 数组 = 写 JSON。清除必须 update(s,false) 写 NULL（Flex 默认 ignoreNulls，同 goal 先例）。
        boolean clearEnabledApps = false;
        if (req.enabledApps() != null) {
            if (req.enabledApps().isNull()) {
                s.setEnabledApps(null);
                clearEnabledApps = true;
            } else if (req.enabledApps().isArray()) {
                java.util.List<String> apps = new java.util.ArrayList<>();
                for (com.fasterxml.jackson.databind.JsonNode n : req.enabledApps()) {
                    if (n == null || !n.isTextual()) {
                        throw new ValidationException("enabledApps must be an array of strings");
                    }
                    String v = n.asText().trim();
                    if (!v.isEmpty()) {
                        apps.add(v);
                    }
                }
                s.setEnabledApps(JSON.toJSONString(apps));
            } else {
                throw new ValidationException("enabledApps must be an array of strings or null");
            }
            if (log.isInfoEnabled()) {
                log.info("[SessionService] update: session={} enabledApps={}（V337 列 enabled_apps；"
                    + "null=defaultOpen 种子 / [] =全不启动 / 数组=显式启动集）", id, s.getEnabledApps());
            }
        }

        if (clearEnabledApps) {
            sessionMapper.update(s, false);
        } else {
            sessionMapper.update(s);
        }
        // [session-create V328] 显式 /rename → 同步跨会话 endpoint 的标题快照
        //   （否则 ListAgents / 按标题寻址一直显示旧名；地址名由标题派生，同步后自动跟着变）。
        if (req.title() != null && chatService != null) {
            try {
                chatService.refreshPeerEndpointTitle(id, s.getTitle());
            } catch (RuntimeException e) {
                log.warn("[SessionService] update: endpoint 标题同步失败 session={}: {}", id, e.toString());
            }
        }
        // [批 4a · 用户裁定 #12] PATCH 改绑项目（mainProjectId）后必须让旧冻结值失效：
        //   SessionProjectRoot.setForSession 是 putIfAbsent 首写胜 ⇒ 不清缓存则改绑后
        //   CwdResolution/memory/transcript 仍解析到<b>旧项目根</b>（本条曾漏 clearSession，
        //   对照 ProjectSessionBindingService.bind/unbind 两条路径）。
        //   失效后由 getForSession「miss ⇒ 回源 DB ⇒ 回填」自动取回新绑定。
        if (req.mainProjectId() != null) {
            com.nexusai.common.SessionProjectRoot.clearSession(id);
            if (log.isInfoEnabled()) {
                log.info("[SessionService] update: session={} mainProjectId 改绑 → 已失效 SessionProjectRoot 冻结值"
                    + "（下次读取回源 DB 回填）", id);
            }
        }
        return toDto(s);
    }

    public void delete(String id) {
        SessionRecord s = sessionMapper.selectOneById(id);
        if (s == null) throw new NotFoundException("Session " + id + " not found");
        // [Fix-Lifecycle 附录 D] 以真实 DB SessionRecord.id 为运行期 ownerSessionId（short 形态与
        //   TeammateIdentity.parentSessionId / QueueItem.sessionId / TeammateHopGuard 同源）。
        String ownerSessionId = (s.getId() != null && !s.getId().isBlank()) ? s.getId() : id;
        // [Fix-Lifecycle 附录 D] 最早建关闭栅栏：在 cancel/终态清理/删库之前原子关闭本会话的
        //   task-notification 通道（封堵晚到入队 + 清理现存排队项 + 触发在飞 CronIdleExecutor 取消钩子）。
        if (notificationQueue != null) {
            try {
                notificationQueue.closeSessionForTaskNotifications(ownerSessionId);
            } catch (Exception e) {
                log.warn("[SessionService] delete: closeSessionForTaskNotifications 失败 session={}: {}",
                    ownerSessionId, e.toString());
            }
        }
        // [Fix-Recovery] 紧随关闭栅栏之后、先于 cleanupSession / 删库删文件阻断该会话在途重试与竞态新排程
        if (strandedAgentRetryManager != null) {
            try {
                strandedAgentRetryManager.cancelSession(ownerSessionId);
            } catch (Exception e) {
                log.warn("[SessionService] delete: strandedAgentRetryManager.cancelSession 失败 session={}: {}",
                    ownerSessionId, e.toString());
            }
        }
        // [sendmessage-cross-session · B] 跨会话 endpoint 注销必须**最早**发生，且顺序与
        //   {@link ChatService#closeSession} 同一实现（beginClosing 拒新件 → 清未消费 peer 项 →
        //   取消 idle 订阅 → unregister(expectedEpoch)）。先关闭再 cancel：beginClosing 是
        //   「不再接受新的跨会话投递」的唯一闸门，晚于任何耗时清理都会留下可投递窗口。
        //   ⛔ 不在 run 结束/回合空闲时注销（由 ChatService 保证）；本类只负责会话真正的结束。
        if (chatService != null) {
            chatService.closeSession(id);
        }
        // [S4] 再 cancel 在飞 turn（对齐 CC onCancel REPL.tsx:2147；cancel-first 幂等）
        //   否则已删会话 in-flight turn 继续跑并向已删 topic 推 STOMP（探查 S4）。
        //   best-effort：wsTemplate/chatService 缺失或推送异常不阻塞会话删除主流程。
        if (chatService != null && wsTemplate != null) {
            try {
                chatService.cancelSession(id, wsTemplate);
                if (log.isInfoEnabled()) {
                    log.info("[SessionService] delete: cancelSession session={}", id);
                }
            } catch (Exception e) {
                log.warn("[SessionService] delete: cancelSession 失败 session={}: {}", id, e.toString());
            }
        }
        // [A2] abort 本会话 in-process teammate（对齐 CC spawnInProcess.ts:184-188 registerCleanup abort；
        //   先 abort 后删 team 目录 = CC cleanupSessionTeams kill-panes→rm-dirs 顺序）。
        //   runner 线程（runTeammateLoop）轮循 isAborted 检测 abort 后自然退出。
        if (spawnInProcess != null) {
            try {
                spawnInProcess.registry().cleanupSession(id);
            } catch (Exception e) {
                log.warn("[SessionService] delete: cleanupSession 失败 session={}: {}", id, e.toString());
            }
        }
        // [MG-6 · A2-4 补充登记 6] removeSessionState 接线 · 会话删除 → 释放 SESSION_STATES 桶
        //   （决策登记 6 A2-4：CC 进程随会话结束退出无泄漏；Java 常驻 JVM，会话删除时由外层移除
        //   该会话 cached-MC 桶，防 SESSION_STATES 内存累积。null/未知会话 no-op，不阻塞删除主流程。）
        MicroCompactor.removeSessionState(id);
        // [cache-hit-fix B] 会话删除 → 释放该会话 git status 快照（防 SessionGitStatusRegistry 无界增长）。
        //   best-effort：null（未接线）→ 跳过；未知会话 evict no-op，不阻塞删除主流程。
        if (sessionGitStatusRegistry != null) {
            sessionGitStatusRegistry.evict(id);
        }
        // [步骤 2 · 会话级 prompt 缓存 store] 会话删除 → 移除并<b>终结</b>该会话的 prompt 缓存 store
        //   （终结 = 注销会话级 SystemPromptContextProvider 注册在 SystemPromptInjection 静态表上的
        //   缓存清理回调 + 清分段缓存，见 SessionPromptCacheStore#close）。
        //   对齐说明：CC 一进程一会话，会话结束即进程退出、内存随进程释放（STATE 里的分段缓存与
        //   getSystemContext/getUserContext 的 memoize 一并消失）⇒ CC 无对应动作；本仓常驻 JVM
        //   必须显式回收，与上面 SessionGitStatusRegistry.evict / SkillListingSentRegistry 同一口径。
        //   ⛔ 不在 /clear、/compact、worktree 进/出接：那些事件只清缓存的<b>内容</b>、不销毁 store
        //   （CC clearSystemPromptSections 清的是 Map，STATE 本身继续存活）。
        //   best-effort：本注册表是 final + 私有构造的静态工具表（非 Spring bean，无实例可注入）
        //   ⇒ 直呼静态方法，套 try/catch 保证异常不外溢、不阻塞删除主流程。
        try {
            com.nexusai.application.agent.prompt.SessionPromptCacheRegistry.evict(id);
        } catch (Exception e) {
            log.warn("[SessionService] delete: SessionPromptCacheRegistry.evict 失败 session={}: {}",
                id, e.toString());
        }
        // [步骤 7 修正 · 投递层跨 run] 会话删除 → 释放该会话的「记忆文件变更基线」表
        //   （SessionChangedFilesBaselineRegistry：按 sessionId 分区的静态表，承载首次会话登记的
        //    readFileState 基线，使「用户两条消息之间改 CLAUDE.md」可被投递、且同一变更只投一次）。
        //   与上面 SessionPromptCacheRegistry.evict 同一口径：CC 一进程一会话、会话结束即进程退出，
        //   本仓常驻 JVM 必须显式回收，否则随「会话数」无界累积。
        //   best-effort：静态工具表（非 Spring bean）⇒ 直呼静态方法，套 try/catch 不外溢。
        try {
            com.nexusai.application.agent.attachment.SessionChangedFilesBaselineRegistry.evict(id);
        } catch (Exception e) {
            log.warn("[SessionService] delete: SessionChangedFilesBaselineRegistry.evict 失败 session={}: {}",
                id, e.toString());
        }
        // [批 edit-gate-session-scope · D] 会话删除 → 释放该会话的<b>会话级 readFileState</b>
        //   （SessionReadFileStateRegistry：按 sessionId 分区的静态表，承载本会话 Read 过的
        //    文件 dedup 缓存 + Edit/Write/Notebook read-before-write 门禁的判据来源）。
        //   与上面 SessionChangedFilesBaselineRegistry.evict 同一口径：CC 一进程一会话、会话结束
        //   即进程退出，本仓常驻 JVM 必须显式回收，否则随「会话数」无界累积
        //   （每会话上限 = ToolUseContext.READ_FILE_STATE_CACHE_SIZE 条 = 5000（对齐 CC 2.1.278）/ 25MB）。
        //   best-effort：静态工具表（非 Spring bean）⇒ 直呼静态方法，套 try/catch 不外溢、不阻塞删除主流程。
        try {
            com.nexusai.application.agent.tool.SessionReadFileStateRegistry.evict(id);
        } catch (Exception e) {
            log.warn("[SessionService] delete: SessionReadFileStateRegistry.evict 失败 session={}: {}",
                id, e.toString());
        }
        // [S1 轨 III · 会话键控残留] 会话删除 → 回收三处「按 sessionId 键控」的进程内表
        //   （均与上面 MicroCompactor.removeSessionState / SessionGitStatusRegistry.evict 同一口径：
        //    CC 一进程一会话，随进程退出释放；Java 常驻 JVM 必须显式回收，否则随「会话数」无界累积）。
        //   best-effort：未接线（null）→ 跳过；未知会话 no-op，不阻塞删除主流程。
        try {
            if (denialTracker != null) {
                denialTracker.removeSession(id);
            }
            if (claudemdEngine != null) {
                claudemdEngine.removeSession(id);
            }
            com.nexusai.application.agent.compact.PostCompactionState.clear(id);
        } catch (Exception e) {
            log.warn("[SessionService] delete: 会话键控表回收失败 session={}: {}", id, e.toString());
        }
        // [skill-listing-cc-align 2026-09-10] 会话删除 → 释放该会话「已发技能集合」注册表条目（防无界增长）。
        //   best-effort：本类是 final + 私有构造的<b>静态工具表</b>（非 Spring bean，无实例可注入），故直呼静态
        //   方法，不套 null 守卫；未知会话 key 前缀不命中 → removeIf no-op，不阻塞删除主流程。
        //   [2026-09-10 收尾轮修复] 用 removeSessionEntries（纯清理）而非 removeSession：removeSession 会置
        //   CLEARED 标记（供 /clear 重发整份语义），但被删会话不会再跑 decide → 该 String 永不被消费、随
        //   「删除会话次数」无界增长（与本表防无界增长目标相反）。removeSessionEntries 只回收槽位、不置标记。
        try {
            com.nexusai.application.agent.skill.SkillListingSentRegistry.removeSessionEntries(id);
        } catch (Exception e) {
            log.warn("[SessionService] delete: SkillListingSentRegistry.removeSessionEntries 失败 session={}: {}",
                id, e.toString());
        }
        // [P2-11 · 2026-09-11] 会话删除 → 释放该会话 SessionStart「冷启动」判据键（防进程内无界增长）。
        //   本表全仓唯一移除点此前只有 /clear（CommandController:448）→ 会话被删除时键永驻，
        //   长跑 JVM 下随「删过的会话数」累积（本表是 ConcurrentHashMap<String,Boolean> 进程级静态表）。
        //   对齐说明：CC 一进程一会话，会话结束即进程退出、内存随进程释放，故 CC 无对应动作
        //   （sessionStart.ts 无 delete 清理）；Java 常驻 JVM 必须显式回收，与上面 4 个注册表同一口径。
        //   用 remove 而非新增「纯清理」变体：本表无 CLEARED 类「待消费标记」，remove 自身即纯删除，
        //   不会留下永不被消费的残留（与 SessionStartSeenRegistry 语义一致，见其 javadoc）。
        //   best-effort：本类是 final + 私有构造的静态工具表（非 Spring bean，无实例可注入），故直呼
        //   静态方法不套 null 守卫；null/未知 key → remove no-op，不阻塞删除主流程。
        try {
            com.nexusai.application.agent.SessionStartSeenRegistry.remove(id);
            if (log.isDebugEnabled()) {
                log.debug("[SessionService] delete: SessionStartSeenRegistry.remove session={}（防进程内键泄漏，P2-11）",
                    id);
            }
        } catch (Exception e) {
            log.warn("[SessionService] delete: SessionStartSeenRegistry.remove 失败 session={}: {}",
                id, e.toString());
        }
        // [会话账本柜 · session-ledger 2026-10-10] 会话删除 → 释放该会话历史账本（防进程内无界增长）。
        //   与本节既有各注册表同一口径：CC 一进程一会话、会话结束即进程退出，无对应动作；Java 常驻
        //   JVM 必须显式回收。账本可含万级消息 DTO（本会话家族中单体体积最大者，与 SessionAgentStateRegistry
        //   同量级）。best-effort：静态工具表直呼不套 null 守卫；null/未知 key → remove no-op。
        try {
            com.nexusai.application.agent.SessionLedgerRegistry.remove(id);
            if (log.isDebugEnabled()) {
                log.debug("[SessionService] delete: SessionLedgerRegistry.remove session={}（防进程内账本泄漏）",
                    id);
            }
        } catch (Exception e) {
            log.warn("[SessionService] delete: SessionLedgerRegistry.remove 失败 session={}: {}",
                id, e.toString());
        }
        // [skill-listing-cc-align 2026-09-10] 会话删除 → 移除该会话主 AgentState 映射（sessions + agents 双桶）。
        //   对齐说明：CC 一进程一会话，会话结束即进程退出、内存随进程释放，故 CC 无对应动作；
        //   Java 常驻 JVM 必须显式移除，否则每个「跑过又不再跑」的会话都会留一个陈旧 AgentState
        //   （握着该会话完整消息历史）——是本节各注册表里泄漏量最大的一个。
        //   [2026-09-10 收尾轮修复] 用 removeBySessionId 而非 remove(id)：本注册表是双 map，后台化主会话
        //   注册在 agents 桶（键 agentUuid），上一版只清 sessions 桶 → 被后台化过的会话其完整历史仍泄漏。
        //   注意：**不在 /clear 接**——CC 的 /clear 不销毁 STATE（clearConversation 只清 caches，
        //   进程与 STATE 继续）；且 /clear 路径自身在 clearInvokedSkillsPreservingBackgrounded
        //   里仍要 sessionAgentStateRegistry.get(sessionId) 再写，提前移除会让后续 get 拿到 null。
        //   best-effort：null（未接线）→ 跳过；未知会话 no-op，不阻塞删除主流程。
        if (sessionAgentStateRegistry != null) {
            sessionAgentStateRegistry.removeBySessionId(id);
        }
        // [Phase2] 会话删除 → 释放该会话改动文件记录（内存注册表 + session-files 快照目录）
        //   best-effort：null（未接线）→ 跳过；evict no-op 不阻塞删除主流程。
        if (sessionFilesRecorder != null) {
            sessionFilesRecorder.evict(id);
        }
        // DEL-SH-01: 会话删除时清理该 session 的 skill improvement suggestion store 条目
        //   (对齐 CC AppState.skillImprovement.suggestion 随会话消亡; removeBySession 静默忽略 null/未知)
        // [session-id-short] id 已 short 直键 store（不再 parseSessionUuid）
        if (suggestionStore != null) {
            suggestionStore.removeBySession(id);
        }
        // [R3] 双通道同步——文件侧清理（config-home transcript + sidecar）best-effort：
        //   解绑 projectRoot 冻结 → 项目根（boundProject/originalCwd 层，deleteSessionFiles 内部
        //   经 getProjectDir 派生 slug）→ 删除该会话全部文件侧产物
        //   （{slug}/{sessionId}.jsonl + {slug}/{sessionId}/ 递归）。文件不存在/删失败 → log.warn
        //   不抛（fail-loud 但不断 DB 删行）。对齐 CC cleanupTaskOutput/cleanupOldSessionFiles。
        try {
            // [删除清理 2026-09-03 顺序修复] 必须先取 originalCwd 再 clearSession：clearSession 会清掉
            //   SessionProjectRoot 冻结（boundProject 层），随后 getOriginalCwdLayer 拿不到冻结 → 回落
            //   user.dir（后端启动目录）→ deleteSessionFiles 打错 slug（实测 sess-4b06118b boundProject=
            //   桌面报告目录，却删到 D--code-ai-project-nexusai-backend slug），真正 transcript/session-memory
            //   残留未清。先取值 → 再 clear → 再删（顺序关键）。
            // [批 4a] getOriginalCwdLayer 已 fail-loud（有 sessionId 却解析不出 ⇒ 抛）。原写法把取值与
            //   clearSession 同放一个 try ⇒ 取值抛异常时 clearSession 被跳过 → 冻结值永久残留（泄漏）。
            //   故取值与失效拆开：取值失败仍必须失效缓存（finally），再删文件（取值失败 → 跳过文件清理）。
            java.nio.file.Path projectRoot = null;
            try {
                projectRoot = java.nio.file.Path.of(
                    com.nexusai.application.agent.agent.CwdResolution.getOriginalCwdLayer(id));
            } catch (RuntimeException e) {
                // [批 4a] 会话层解析不出（未绑定项目 / DB 无此会话）⇒ fail-loud 抛出。该会话的文件侧
                //   产物只可能落在「无会话」根下 ⇒ 用命名无会话出口锚定（⛔ 不得回落会话层 user.dir
                //   冒充：历史误删根因正是「已绑定会话的冻结值丢失后回落 user.dir → 打错 slug → 删错目录」。
                //   本分支只处理「会话层确实解析不出」的情况，方向与误删相反：它删的是该会话真正写入的根）。
                log.warn("[SessionService] delete: 会话 {} 项目根解析不出（{}）→ 文件侧清理按「无会话」根锚定",
                    id, e.getMessage());
                projectRoot = java.nio.file.Path.of(
                    com.nexusai.application.agent.agent.CwdResolution.getOriginalCwdLayerForNonSession());
            } finally {
                com.nexusai.common.SessionProjectRoot.clearSession(id);
            }
            SessionStorage.deleteSessionFiles(projectRoot, id);
        } catch (Exception e) {
            log.warn("[SessionService] delete 文件侧清理失败（best-effort）: session={} err={}", id, e.getMessage());
        }
        // [A3] 会话删除 → 清理该会话创建的孤儿 team 目录（对齐 CC 进程退出 cleanupSessionTeams）·
        //   会话桶 sessionCreatedTeams 按 SessionKeys.canonicalUuid 归一，只清本会话 teams，杜绝跨会话误删。
        //   best-effort 吞异常不阻塞删 DB（工具路径派生 UUID 与 HTTP 路径 sess-xxx 同键）。
        if (teamHelpers != null) {
            try {
                teamHelpers.cleanupSessionTeams(id);
            } catch (Exception e) {
                log.warn("[SessionService] delete: cleanupSessionTeams 失败 session={}: {}", id, e.toString());
            }
        }
        // [T2 · 会话分桶] 会话结束 → 摘除本会话的 leader 权限表面桶（LeaderPermissionBridge 按会话分桶的
        //   注册/注销成对收尾：注册 = TeamCreateTool 建 team，注销 = TeamDeleteTool 解绑 / 此处会话删除兜底）。
        //   只清本会话桶，⛔ 不清全局（跨会话误清会摘掉别的会话的确认表面）。静态工具类无 bean 依赖，
        //   无需 teamHelpers 判空；幂等（无本会话桶 → no-op）。
        com.nexusai.application.agent.team.LeaderPermissionBridge.clearSession(id);
        // 级联删 messages + session_files（FK ON DELETE CASCADE 已配，但显式更安全）
        messageMapper.deleteByQuery(QueryWrapper.create().eq("session_id", id));
        sessionFileMapper.deleteByQuery(QueryWrapper.create().eq("session_id", id));
        sessionMapper.deleteById(id);
        // [artifact-archive 2026-10-29] 会话行已删成功（上面 deleteById）→ 再清产物：先删行、再删盘。
        //   · 先删行：V205 的 session_artifact 没有 FK 级联，不在应用层删就永久留孤儿行；
        //   · 后删盘：行删失败仍继续删盘（副本已无任何入口可访问，留着纯占盘）；
        //   · 相对「会话行」都是后置动作：会话行删失败会向上抛，此时不动产物（避免行还在但副本没了）。
        //   本类是唯一会话删除入口（SessionController DELETE /{id} → 这里），
        //   ⛔ 若将来新增批量删除端点，必须复用本方法才能保证清理。
        //   best-effort：两个方法自身全 try/catch，这里再兜一层防未接线/意外实现。
        if (sessionArtifactService != null) {
            try {
                sessionArtifactService.deleteRows(id);
            } catch (Exception e) {
                log.warn("[SessionService] delete: deleteRows 失败 session={}: {}", id, e.toString());
            }
            try {
                sessionArtifactService.purgeSessionFiles(id);
            } catch (Exception e) {
                log.warn("[SessionService] delete: purgeSessionFiles 失败 session={}: {}", id, e.toString());
            }
        }
        // [terminal 2026-10-29] 会话删除 → 关闭该会话的全部集成终端（PTY 进程 + 读线程）。
        //   CC 一进程一会话，会话结束即进程退出、PTY 随进程消亡；Java 常驻 JVM 必须显式 kill，
        //   否则每个「开过终端又删掉会话」都会残留 shell / dev server 子进程（端口占用 + 内存）。
        //   独立 try/catch + required=false：未接线/未启动过终端 ⇒ no-op，不阻塞删 DB 主流程。
        if (terminalService != null) {
            try {
                terminalService.closeSession(id);
            } catch (Exception e) {
                log.warn("[SessionService] delete: closeSession(terminal) 失败 session={}: {}", id, e.toString());
            }
        }
        // [Fix-Lifecycle 附录 C/D] 会话删除收尾：在 teammate 全部停止、目录清理与删库之后，
        // 按 ownerSessionId 清理本会话 Mailbox ledger / hop50 状态并做最终 NotificationQueue 清扫
        // （关闭栅栏保留在 NotificationQueue 进程生命周期内，防止晚到回调唤醒 headless）。
        try {
            com.nexusai.application.agent.team.TeammateMailbox.forgetSessionLedger(ownerSessionId);
        } catch (Exception e) {
            log.warn("[SessionService] delete: TeammateMailbox.forgetSessionLedger 失败 session={}: {}",
                ownerSessionId, e.toString());
        }
        if (sendMessageTool != null) {
            try {
                sendMessageTool.clearHopStateForSession(ownerSessionId);
            } catch (Exception e) {
                log.warn("[SessionService] delete: sendMessageTool.clearHopStateForSession 失败 session={}: {}",
                    ownerSessionId, e.toString());
            }
        }
        if (notificationQueue != null) {
            try {
                notificationQueue.removeByFilter(c -> c != null
                    && com.nexusai.application.agent.tasks.NotificationQueue.MODE_TASK_NOTIFICATION.equals(c.mode())
                    && com.nexusai.application.agent.tasks.NotificationQueue.matchesOwnerSession(
                        c.sessionId(), ownerSessionId));
            } catch (Exception e) {
                log.warn("[SessionService] delete: notificationQueue.removeByFilter 失败 session={}: {}",
                    ownerSessionId, e.toString());
            }
        }
        // [Fix-Recovery] 会话删除尾部清理孤儿恢复幂等态并二次幂等取消 stranded 重试
        if (orphanTeammateRecoveryService != null) {
            try {
                orphanTeammateRecoveryService.clearSession(ownerSessionId);
            } catch (Exception e) {
                log.warn("[SessionService] delete: orphanTeammateRecoveryService.clearSession 失败 session={}: {}",
                    ownerSessionId, e.toString());
            }
        }
        if (strandedAgentRetryManager != null) {
            try {
                strandedAgentRetryManager.cancelSession(ownerSessionId);
            } catch (Exception e) {
                log.warn("[SessionService] delete: strandedAgentRetryManager.cancelSession(tail) 失败 session={}: {}",
                    ownerSessionId, e.toString());
            }
        }
    }

    /**
     * 更新会话 conversationId · 对齐 CC REPL.tsx:4971 {@code setConversationId(randomUUID())}
     * （partial 压缩后新 conversationId，使前端 Messages row key 变化触发重渲染）。
     *
     * @param sessionId        会话 ID
     * @param newConversationId 新 conversationId（调用方生成 randomUUID()）
     */
    public void updateConversationId(String sessionId, String newConversationId) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) throw new NotFoundException("Session " + sessionId + " not found");
        s.setConversationId(newConversationId);
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        log.info("[SessionService] updateConversationId: session={} 更新 conversationId={}（REPL.tsx:4971）",
            sessionId, newConversationId);
    }

    /**
     * 读取会话级禁用工具集合（V34 列 disabled_tools，JSON 数组）· 待前端对接 §29。
     *
     * <p><b>WHY</b>: 前端「点 × 临时禁用工具」需会话级持久化 + 跨 turn / 重开会话生效；
     * llmToolsArray 在 schema 阶段按本集合剔除（复刻 CC blanket deny 效果，tools.ts:262-269）。
     * null/空/解析失败 → 空集合（不 NPE，对齐 V33 bare_mode 可空语义）。
     *
     * @param sessionId 会话 ID（DB 键，如 "sess-xxx"）
     * @return 禁用工具名集合（不可变快照；未禁用 → 空集合）
     * @throws NotFoundException session 不存在（对齐 getById :60）
     */
    public Set<String> getDisabledTools(String sessionId) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) throw new NotFoundException("Session " + sessionId + " not found");
        String json = s.getDisabledTools();
        if (json == null || json.isBlank()) {
            return Set.of();
        }
        try {
            List<String> list = JSON.parseArray(json, String.class);
            if (list == null || list.isEmpty()) {
                return Set.of();
            }
            return new LinkedHashSet<>(list);
        } catch (Exception e) {
            log.warn("[SessionService] getDisabledTools 解析失败（降级空集合）session={}: {}", sessionId, e.toString());
            return Set.of();
        }
    }

    /**
     * 写入会话级禁用工具集合（V34 列 disabled_tools，JSON 数组）。
     *
     * <p><b>三态语义（[tool-categories] 2026-11-12）</b>：
     * <ul>
     *   <li>{@code null}（列未写入）= 该会话<b>从未设置</b> → 读侧按默认禁用推断
     *       （电脑操作 + 知识库，{@code SessionToolDisableConfig.getDisabledTools}）；</li>
     *   <li>{@code "[]"} = 用户<b>显式全部启用</b>（把默认禁用的工具都打开了）→ 读侧返回空集；</li>
     *   <li>{@code ["A","B"]} = 该集合中的工具被禁用。</li>
     * </ul>
     *
     * <p>⚠️ 空集合必须存 {@code "[]"} 而不是 {@code null}：若存 null，用户把默认禁用的 50 项
     * 全部手动打开后，读侧又会按默认规则判成「全部禁用」，打开操作被静默吞掉。
     *
     * @param sessionId 会话 ID（DB 键）
     * @param disabled  禁用工具名集合（null 视为空集 → 存 {@code "[]"}）
     * @throws NotFoundException session 不存在
     */
    public void setDisabledTools(String sessionId, Set<String> disabled) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) throw new NotFoundException("Session " + sessionId + " not found");
        Set<String> norm = disabled == null ? new LinkedHashSet<>() : new LinkedHashSet<>(disabled);
        norm.remove(null);
        String json = norm.isEmpty() ? "[]" : JSON.toJSONString(new ArrayList<>(norm));
        s.setDisabledTools(json);
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SessionService] setDisabledTools: session={} disabled={}（V34 列 disabled_tools，"
                    + "[] = 显式全开 / null = 从未设置走默认禁用）", sessionId, norm);
        }
    }

    /**
     * 写入会话级「已启动应用」（V337 列 enabled_apps，JSON 数组；= schema 门）。
     *
     * <p>供应用 start/stop 端点使用：传空列表 ⇒ 存 {@code "[]"}（显式全不启动），⛔ 不写 null。
     *
     * @param sessionId 会话 ID（DB 键）
     * @param apps      应用 key 列表（null 视为空集 → {@code "[]"}）
     * @throws NotFoundException session 不存在
     */
    public void setEnabledApps(String sessionId, List<String> apps) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) throw new NotFoundException("Session " + sessionId + " not found");
        java.util.TreeSet<String> norm = new java.util.TreeSet<>();
        if (apps != null) {
            for (String a : apps) {
                if (a != null && !a.isBlank()) {
                    norm.add(a.trim());
                }
            }
        }
        s.setEnabledApps(JSON.toJSONString(new ArrayList<>(norm)));
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SessionService] setEnabledApps: session={} enabled={}（V337 列 enabled_apps）",
                sessionId, norm);
        }
    }

    /**
     * 增量写入 IM 工具覆盖（V330 列 im_tool_overrides）。
     *
     * <p>只走 Mapper 的原子 json_patch（该列不映射到 {@link SessionRecord}），
     * 因此并发的模式写/禁用写不会覆盖它；不同键并发合并不丢项。
     * 存量 JSON 损坏时 SQL 的 WHERE 不命中（返回 0）⇒ 显式失败，不静默当作成功。
     *
     * @param sessionId 会话 id
     * @param patch     IM 工具名 → 是否启用（调用方已校验白名单）
     * @throws NotFoundException     会话不存在
     * @throws IllegalStateException 存量 JSON 非法、无法安全合并
     */
    public void patchImToolOverrides(String sessionId, Map<String, Boolean> patch) {
        if (patch == null || patch.isEmpty()) {
            return;
        }
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) {
            throw new NotFoundException("Session " + sessionId + " not found");
        }
        int updated = sessionMapper.patchImToolOverrides(sessionId, patch);
        if (updated <= 0) {
            throw new IllegalStateException(
                "Session " + sessionId + " 的 IM 工具覆盖已损坏（非 JSON 对象），拒绝覆盖写入");
        }
        if (log.isInfoEnabled()) {
            log.info("[SessionService] patchImToolOverrides: session={} patch={}（V330 列，原子合并）",
                    sessionId, patch);
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // [unattended/brief V329] 会话级显式无人值守 + Brief 状态（V329 列）
    // ════════════════════════════════════════════════════════════════════

    /**
     * 写入会话级显式无人值守（V329 列 unattended_mode，1/0）。
     *
     * <p>只写本列；级联（Brief、IM 工具、Ask 工具池）由
     * {@code SessionModeService} 统一编排，⛔ 不要在其他调用点各写一遍。
     *
     * @param sessionId 会话 id
     * @param enabled   true = 无人值守；false = 退出
     * @throws NotFoundException session 不存在
     */
    public void setUnattendedMode(String sessionId, boolean enabled) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) {
            throw new NotFoundException("Session " + sessionId + " not found");
        }
        s.setUnattendedMode(enabled ? 1 : 0);
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SessionService] setUnattendedMode: session={} enabled={}（V329 列 unattended_mode）",
                    sessionId, enabled);
        }
    }

    /**
     * 写入会话级 Brief 状态（V329 列 brief_mode，1/0）。
     *
     * <p>只写本列；SendUserMessage 的 disabled_tools 同步由
     * {@code SessionModeService} 统一编排。
     *
     * @param sessionId 会话 id
     * @param enabled   true = Brief 开；false = 关
     * @throws NotFoundException session 不存在
     */
    public void setBriefMode(String sessionId, boolean enabled) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) {
            throw new NotFoundException("Session " + sessionId + " not found");
        }
        s.setBriefMode(enabled ? 1 : 0);
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SessionService] setBriefMode: session={} enabled={}（V329 列 brief_mode）",
                    sessionId, enabled);
        }
    }

    /**
     * [Q8] 一次写入 Brief + 无人值守两列（原子级联）。
     *
     * <p>WHY 必须单次 update：无人值守开启时关 Brief，用户确认的是「两件事一起关」。
     * 拆成两次写时第二次失败会留下「Brief 已关、无人值守还开着」的半状态。这里用同一条
     * {@code sessionMapper.update} 落两列，要么都变、要么都不变。
     */
    public void setBriefAndUnattendedMode(String sessionId, boolean brief, boolean unattended) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) {
            throw new NotFoundException("Session " + sessionId + " not found");
        }
        s.setBriefMode(brief ? 1 : 0);
        s.setUnattendedMode(unattended ? 1 : 0);
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        if (log.isInfoEnabled()) {
            log.info("[SessionService] setBriefAndUnattendedMode: session={} brief={} unattended={}"
                    + "（V329 两列 · 单次 update 保证原子）",
                    sessionId, brief, unattended);
        }
    }

    // ════════════════════════════════════════════════════════════════════
    // [goal V253] 会话级目标状态（V253 列 goal）· 对齐 CC appState.activeGoal
    // ════════════════════════════════════════════════════════════════════

    /**
     * 读取会话级目标状态（V253 列 goal，TEXT JSON 对象）· CC original: appState.activeGoal。
     *
     * <p><b>WHY 必须落列</b>：CC 的 activeGoal 活在进程内存（单进程 CLI）；本仓 Web 端每 send
     * 新建 LlmAgentLoop（prototype 作用域）⇒ 内存态活不过下一条用户消息 ⇒ 必须由会话列承载
     * （multi-session-vs-cc-single-session 铁律：todos V43 / disabled_tools V35 /
     * team_context V40 / computer_use_grants V250 同款范式）。
     *
     * <p>fail-soft：列 null / 解析失败 → <b>null（= 无目标）</b>，不抛
     * （对齐 {@link #getDisabledTools} 的降级读法）。
     *
     * @param sessionId 会话 ID（DB 键）
     * @return 目标状态；无目标 → null
     */
    public SessionGoal getGoal(String sessionId) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) {
            throw new NotFoundException("Session " + sessionId + " not found");
        }
        SessionGoal goal = SessionGoal.fromJson(s.getGoal());
        if (goal == null && s.getGoal() != null && !s.getGoal().isBlank()) {
            log.warn("[SessionService] getGoal 解析失败（降级为无目标）session={}", sessionId);
        }
        return goal;
    }

    /**
     * 写入会话级目标状态（V253 列 goal）。
     *
     * <p>null → 存 null（列 = 无目标）；非 null → JSON 串。session 不存在 → NotFoundException。
     *
     * @param sessionId 会话 ID（DB 键）
     * @param goal      目标状态（null = 清除目标）
     * @throws NotFoundException session 不存在
     */
    public void setGoal(String sessionId, SessionGoal goal) {
        SessionRecord s = sessionMapper.selectOneById(sessionId);
        if (s == null) throw new NotFoundException("Session " + sessionId + " not found");
        s.setGoal(SessionGoal.toJson(goal));
        s.setUpdatedAt(OffsetDateTime.now().toString());
        // [goal-clear-20261104] 清空必须 update(entity, false) 显式写 NULL。
        //   WHY：mybatis-flex update(entity) 默认 ignoreNulls=true（NOT_NULL 策略）⇒ 被置 null 的
        //   goal 列会被 SET 跳过 ⇒ **DB 里旧目标原样残留**，只有 updated_at 变了。表现为
        //   「点 × / /goal clear 后目标头消失，下一次 GET /goal 或调度器重读又回来」
        //   （真机取证：日志 phase=none 且 updated_at 已更新，但 sessions.goal 仍是旧 JSON，
        //   GET /api/v1/sessions/{id}/goal 照旧返回目标）。
        //   ⚠️ 不能用稀疏 patch + updateByQuery(patch, false, qw)：false 会把 patch 里所有 null
        //   字段都写 NULL，model_tag（NOT NULL）等列违反约束 → 500（前端联调实测）。
        //   用 selectOneById 拿到的完整实体 s 置 null，非目标列保留 DB 原值，仅 goal 列写 NULL。
        //   同款先例：本文件 setTeamContext 的清空分支（team_context 列，同一坑）。
        if (goal == null) {
            sessionMapper.update(s, false);
        } else {
            sessionMapper.update(s);
        }
        if (log.isInfoEnabled()) {
            log.info("[SessionService] setGoal: session={} phase={} iterations={}",
                    sessionId, goal == null ? "none" : goal.phase(), goal == null ? 0 : goal.iterations());
        }
    }

    /**
     * 列出所有「仍有目标」的会话（goal 列非空）· 供 {@code GoalCheckinScheduler} 定时扫描。
     *
     * <p><b>WHY 需要这个查询</b>：check-in / 评估器重试是<b>跨请求</b>的定时职责，必须能从
     * DB 反查出「哪几个会话还有活着的目标」（进程内存态活不过一个请求）。
     *
     * <p><b>只筛列非空</b>：「是不是 live（active/paused）」由调用方用 {@code SessionGoal.isLive()}
     * 判 —— 这一层不做 JSON 解析，避免 SQL 里塞业务语义（终态行也返回，调用方跳过即可）。
     *
     * @return 有目标行的会话记录（可能为空，永不 null）
     */
    public List<SessionRecord> listSessionsWithGoal() {
        return sessionMapper.selectListByQuery(
            QueryWrapper.create()
                .where("goal IS NOT NULL")
                .and("goal <> ''")
                .orderBy("updated_at", false));
    }

    // ════════════════════════════════════════════════════════════════════
    // [A4] 会话级 teamContext（V39 列 team_context）· 对齐 CC appState.teamContext
    // ════════════════════════════════════════════════════════════════════

    /**
     * 读取会话级 swarm teamContext（V39 列 team_context，TEXT JSON 对象）· CC original:
     * appState.teamContext（TeamCreateTool.ts:201-216 setAppState，session-global 稳定态）。
     *
     * <p><b>WHY (A4 漂移修复)</b>：ToolUseContext.getAppState 生产为 per-request no-op，teamContext
     * 内存态跨工具即失；会话列承载让 TeamCreateTool 写 / TeamDeleteTool 清 / SendMessageTool 读
     * 跨工具/跨回合/重开会话存活（multi-session-vs-cc-single-session 铁律，effort_level/bare_mode/
     * disabled_tools 同款会话列范式）。
     *
     * <p>fail-soft：session 不存在 / 列 null / 解析失败 → null（不抛，对齐 {@link TeamHelpers#readConfig}
     * ENOENT→null 容错，供工具回退 appState）。
     *
     * @param sessionId 会话标识（派生 UUID 或 "sess-xxx"，经 {@link #resolveRowKey} 归一 DB 键）
     * @return teamContext Map；无则 null
     */
    public Map<String, Object> getTeamContext(String sessionId) {
        SessionRecord s = sessionMapper.selectOneById(resolveRowKey(sessionId));
        if (s == null) {
            return null;
        }
        return parseTeamContext(s.getTeamContext());
    }

    /**
     * team_context 列 JSON → Map · null/空白/非对象/解析失败 → null（fail-soft，对齐 getTeamContext
     * :311-314 容错，不抛）。
     *
     * <p>供 {@link #toDto} / {@link com.nexusai.application.project.ProjectSessionBindingService#bind}
     * 复用 —— DTO 透出会话级 teamContext（P2：GET /sessions/{id} + /sessions 返回该字段）。
     */
    public static Map<String, Object> parseTeamContext(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Object parsed = JSON.parse(json);
            if (!(parsed instanceof Map<?, ?> map)) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) map;
            return result.isEmpty() ? null : result;
        } catch (Exception e) {
            // 降级 null（不抛，对齐 TeamHelpers.readConfig ENOENT→null 容错）
            return null;
        }
    }

    /**
     * sessions.todos 列 JSON → 解析态 Map · null/空白/非对象/解析失败 → null（fail-soft，对齐
     * {@link #parseTeamContext} 容错，不抛）。
     *
     * <p>[R3 持久升级] 会话 todo 面板刷新/重开拉取读本字段（SessionDto.todos 透出，REST
     * SessionController.get → getById 自动携带）。返回规范形 {todoKey:[{content,status,activeForm}]}，
     * status 保持小写（pending|in_progress|completed，CC types.ts:4-6 值域）——不转 TodoItem，
     * 避免 model → application.agent.tool.impl 依赖。
     *
     * <p>供 {@link #toDto} 复用（对齐 parseTeamContext :310-326 模式）。
     */
    /**
     * 解析 V337 列 {@code enabled_apps}（JSON 字符串数组 → 列表）。
     *
     * <p>三态：null/空白/解析失败 → null（= 未设置，前端按 defaultOpen 种子）；
     * {@code "[]"} → 空列表（显式全不启动）；数组 → 列表。
     *
     * @param json 列原始值
     * @return 解析态；供 {@link #toDto} / ProjectSessionBindingService 复用
     */
    public static List<String> parseEnabledApps(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            List<String> list = JSON.parseArray(json, String.class);
            if (list == null) {
                return null;
            }
            List<String> out = new java.util.ArrayList<>(list.size());
            for (String v : list) {
                if (v != null && !v.isBlank()) {
                    out.add(v.trim());
                }
            }
            return List.copyOf(out);
        } catch (Exception e) {
            log.warn("[SessionService] enabled_apps 解析失败（按未设置处理）: {}", e.toString());
            return null;
        }
    }

    public static Map<String, Object> parseTodos(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Object parsed = JSON.parse(json);
            if (!(parsed instanceof Map<?, ?> map)) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) map;
            return result.isEmpty() ? null : result;
        } catch (Exception e) {
            // 降级 null（不抛，对齐 parseTeamContext 容错）
            return null;
        }
    }

    /**
     * 写入会话级 swarm teamContext（V39 列 team_context）· CC original: appState.teamContext。
     *
     * <p>null map → 存 null（清）；非 null → {@code JSON.toJSONString(map)}。session 不存在 → warn +
     * no-op（fail-soft，工具路径 sessionId 可能为派生 UUID 而 DB 行缺失，不阻塞工具执行）。
     *
     * @param sessionId   会话标识（派生 UUID 或 "sess-xxx"，经 {@link #resolveRowKey} 归一 DB 键）
     * @param teamContext teamContext Map（null = 清）
     */
    public void setTeamContext(String sessionId, Map<String, Object> teamContext) {
        SessionRecord s = sessionMapper.selectOneById(resolveRowKey(sessionId));
        if (s == null) {
            log.warn("[SessionService] setTeamContext: session 不存在, no-op session={}", sessionId);
            return;
        }
        if (teamContext == null) {
            // [team-panel-backend-bugfix2 修正] 清空：mybatis-flex update(entity) 默认忽略 null 字段
            //   （ignoreNulls=true NOT_NULL 策略）→ team_context 列被 SET 跳过 → DB 残留原值。
            //   必须 update(entity, false) 显式写 NULL（对齐 EffortCommand:354 / ProjectSessionBindingService:80）。
            //   ⚠️ 不能用稀疏 patch + updateByQuery(patch, false, qw)：false 会把 patch 所有 null 字段
            //   写 NULL，model_tag（NOT NULL）等列违反约束 → 500（前端联调实测）。
            //   用 s（selectOneById 完整实体）置 null，非目标列保留 DB 原值，仅 team_context 写 NULL。
            s.setTeamContext(null);
            s.setUpdatedAt(OffsetDateTime.now().toString());
            sessionMapper.update(s, false);
            if (log.isDebugEnabled()) {
                log.debug("[SessionService] setTeamContext: session={} 清空 teamContext（update(entity,false) 显式写 NULL，仅 team_context 列；V40 列 team_context）",
                        sessionId);
            }
            return;
        }
        s.setTeamContext(JSON.toJSONString(teamContext));
        s.setUpdatedAt(OffsetDateTime.now().toString());
        sessionMapper.update(s);
        if (log.isDebugEnabled()) {
            log.debug("[SessionService] setTeamContext: session={} teamContext={}（V40 列 team_context，A4 会话级化）",
                    sessionId, teamContext.get("teamName"));
        }
    }

    /** 清空会话级 teamContext · 对齐 CC TeamDeleteTool.ts:118-124 setAppState 移除 teamContext。 */
    public void clearTeamContext(String sessionId) {
        setTeamContext(sessionId, null);
    }

    /**
     * 会话标识 → DB 主键归一 · [session-id-short] sessionId 已统一 short 直返
     * （不再需要 originalKey 反解；存量旧行（派生 UUID 串）经 {@link SessionKeys#originalKey(String)}
     * 兼容兜底保留，阶段2 删）。
     */
    private static String resolveRowKey(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return sessionId;
        }
        String original = SessionKeys.originalKey(sessionId);
        return original != null ? original : sessionId;
    }


    // ============== helpers ==============

    private static String generateId(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private SessionDto toDto(SessionRecord s) {
        return new SessionDto(
            s.getId(),
            // [D5] 读路径安全解析：历史脏 tag（非法格式）warn 后返回 null，绝不抛 —— 一行脏数据
            //   不得让会话列表/详情 500（原 ModelTag.valueOf 对 MM 等新 tag 直接 IllegalArgumentException）。
            ModelTags.parse(s.getModelTag()),
            s.getModelName(),
            s.getTitle(),
            s.getTime(),
            s.getSessionGroup() != null ? SessionGroup.valueOf(s.getSessionGroup()) : null,
            s.getTabId(),
            s.getMainProjectId(),
            s.getMessageCount(),
            parseDateTime(s.getCreatedAt()),
            parseDateTime(s.getUpdatedAt()),
            s.getEffortLevel(),
            // [V32] ultracode 会话级开关透出（0/1 → Boolean，null 保持 null）
            s.getUltracodeEnabled() != null ? s.getUltracodeEnabled() != 0 : null,
            // [V33] bare 会话级开关透出（0/1 → Boolean，null 保持 null）
            s.getBareMode() != null ? s.getBareMode() != 0 : null,
            // [P2] team_context 列解析态透出（未建 team / 解析失败 → null）
            parseTeamContext(s.getTeamContext()),
            // [R3] todos 列解析态透出（从未 TodoWrite / 解析失败 → null，前端会话 todo 面板刷新/重开拉取）
            parseTodos(s.getTodos()),
            // [V44] 会话级权限模式覆盖透出（V44 列 permission_mode；null = 未覆盖 → 回落全局
            //   settings.permission_mode → 磁盘 settings.json defaultMode → default）。存 CC 串原样。
            // [plan-approval] 胶囊与运行时同源：V75 session_permission_rules 里的 SESSION setMode
            //   在 per-turn 合并中会覆盖 permission_mode 列（appState 侧 mode 胜出）⇒ 这里按同一
            //   优先级给出有效值，避免「显示 plan、实际 acceptEdits」。
            com.nexusai.application.agent.permission.SessionPermissionOverlay.effectiveModeCcLiteral(
                s.getSessionPermissionRules(), s.getPermissionMode()),
            // [V48] 会话累计花费（元）· 前端会话底部 token/金额汇总（F5 恢复 · sessions 表持久化）
            s.getTotalCostYuan(),
            sumTokensFromModelUsage(s.getModelUsageJson()),
            // [SP-03] 会话指定主线程 agent 透出（V58 列 main_thread_agent；null = 未指定，agent 分支休眠）
            s.getMainThreadAgent(),
            // [coordinator-session V75] 会话级 coordinator 模式透出（0/1 → Boolean，null 保持 null =
            //   未设置回落下一层；与 PATCH 写侧构成对称契约）
            s.getCoordinatorMode() != null ? s.getCoordinatorMode() != 0 : null,
            // [cache-savings] 会话累计缓存命中率（F5 重拉后前端底部「缓存%」的取数口）·
            //   由 model_usage_json（派生视图，只读不改写）逐模型桶派生，口径单点 = CacheHitRate.ofModels
            //   （每桶按自己的模型名判 anthropic）；无数据 / 解析失败 / 分母 0 → null（⛔ 不臆造 0）。
            cacheHitRateOf(s.getModelUsageJson()),
            // [V278] 会话级「引入知识库」开关透出（0/1 → Boolean，null 保持 null =
            //   未设置；主对话工具策略只认 Integer.valueOf(1) ⇒ null 与 0 同义，但透传原始三态）
            s.getKbToolsEnabled() != null ? s.getKbToolsEnabled() != 0 : null,
            // [V283] 左栏置顶标记透出（0/1 → Boolean，null 保持 null = 未设置）
            s.getPinned() != null ? s.getPinned() != 0 : null,
            // [session-create V328] 派生来源会话 id 透出（null = 用户自建；前端左栏「派生」标记）
            s.getDerivedFromSessionId(),
            // [app-layer V337] 已启动应用（三态：null=未设置(按 defaultOpen 种子)/[]=全不启动/数组）
            parseEnabledApps(s.getEnabledApps())
        );
    }

    /**
     * [cache-savings] {@code model_usage_json} → 会话累计缓存命中率（可空）。
     *
     * <p>解析复用 {@link CostTracker#parseModelUsageJson}（fail-soft：null/空白/解析失败 → 空 Map），
     * 计算复用 {@link CacheHitRate#ofModels}（⛔ 本方法不得自带公式，否则与 STOMP 实时帧 /
     * 统计页出现第二套口径）。空 Map → null。
     */
    private Double cacheHitRateOf(String modelUsageJson) {
        return CacheHitRate.ofModels(CostTracker.parseModelUsageJson(modelUsageJson),
            modelMapper, providerMapper);
    }

    /**
     * 会话累计 token 汇总 · 解析 model_usage_json（各模型桶 {inputTokens, outputTokens}）求和。
     * null/空白/解析失败 → 0（fail-soft，对齐 parseTeamContext 容错）。
     * public static 供 ProjectSessionBindingService.toSessionDto 复用（同 parseTeamContext 模式）。
     */
    public static long sumTokensFromModelUsage(String modelUsageJson) {
        if (modelUsageJson == null || modelUsageJson.isBlank()) {
            return 0L;
        }
        try {
            com.alibaba.fastjson2.JSONObject root = JSON.parseObject(modelUsageJson);
            long total = 0;
            for (var entry : root.entrySet()) {
                if (!(entry.getValue() instanceof com.alibaba.fastjson2.JSONObject bucket)) continue;
                total += bucket.getLongValue("inputTokens");
                total += bucket.getLongValue("outputTokens");
            }
            return total;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static OffsetDateTime parseDateTime(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return OffsetDateTime.parse(s);
        } catch (Exception e) {
            return null;
        }
    }
}
