package com.nexusai.application.agent.team;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.nexusai.application.agent.tasks.TaskLock;
import com.nexusai.application.agent.tasks.TaskService;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import com.nexusai.infra.util.AtomicFileWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 文件级 teammate mailbox · 对齐 CC {@code utils/teammateMailbox.ts}（S12 落地）。
 *
 * <p>本类承载 CC teammateMailbox.ts 的 <b>TeammateMessage 磁盘契约</b>：
 * 信封 {@code {from, text, timestamp, read, color?, summary?}}（teammateMailbox.ts:43-50），
 * inbox 文件为 {@code TeammateMessage[]}（jsonStringify 2 空格缩进），供 CC 生态消费侧
 * （attachments.ts:3532 getTeammateMailboxAttachments → readUnreadMessages :3590）跨进程读取。
 * 这是 TaskUpdate owner 变更通知（TaskUpdateTool.ts:277-298）的写入目标。
 * <p><b>唯一文件操作层（S6 统一）</b>：本类是 Java 侧 teammate mailbox 的唯一文件操作实现，
 * 对齐 CC teammateMailbox.ts 全部 8 个文件操作函数（getInboxPath/ensureInboxDir/readMailbox/
 * readUnreadMessages/writeToMailbox/markMessageAsReadByIndex/markMessagesAsRead/clearMailbox/
 * markMessagesAsReadByPredicate，+ 已读操作族）。原 infra/util/FileBackedTeammateMailbox
 * （磁盘 schema = TeamMessage 8 字段，偏离 CC 信封）已删除 —— S6 闭环 S12-progress.md §6-②
 * 登记的「未来统一」残留（S12 concern S6-5：FileBacked 不含 CC 信封字段 from/text/color，
 * 无法表达 CC 跨进程消息形状）。W8-03 已删 {@code TeamMessageBus}/{@code TeamMessage}
 * （DEL-31/32，CC 无内存总线）；工具链（SendMessageTool/TeamCreateTool/TeamDeleteTool）改投本类
 * 文件层 + {@code TeamHelpers} 文件层。
 *
 * <p>实现要点（全部 grep 自验 CC teammateMailbox.ts，不信注释）：
 * <ul>
 *   <li>路径：{@code {configHome}/teams/{safeTeam}/inboxes/{safeAgent}.json}
 *       —— getInboxPath :56-66 + envUtils.ts:16-18 getTeamsDir；
 *       Java configHome = {@link TaskSystemConfig#getClaudeConfigHomeDir()}
 *       （决策 D1：nexusai.task.config-dir sysprop → nexusai 自有根 {user.home}/.{appName}，
 *       弃 CLAUDE_CONFIG_DIR env 与 ~/.claude，对齐 envUtils.ts:7-14 镜像）；</li>
 *   <li>写入流程（writeToMailbox :134-192）：ensureInboxDir（mkdir recursive，失败传播）
 *       → 原子建文件 {@code '[]'} flag wx（EEXIST 忽略，其他错误 log 后 return）
 *       → 锁 {@code {inbox}.json.lock}（:163，Java 复用 {@link TaskLock} 文件级锁）
 *       → 锁内 re-read → push {@code {...message, read:false}} → jsonStringify(messages, null, 2) 写回
 *       → 锁相错误/IO 错误 logError 不抛（:184-187）；</li>
 *   <li>readMailbox :84-108：ENOENT → {@code []}，其他错误 logError → {@code []}；</li>
 *   <li>task_assignment 消息体（:953-960 TaskAssignmentMessage）与 isTaskAssignment 解析器（:965-977）。</li>
 * </ul>
 *
 * <p>静态工具类：CC teammateMailbox.ts 为模块级函数、无实例状态（路径每次由 env 解析），
 * Java 静态方法即忠实表达（对齐 TaskSystemConfig 静态代理风格）；不注册 Spring Bean。
 */
public final class TeammateMailbox {

    private static final Logger log = LoggerFactory.getLogger(TeammateMailbox.class);

    private static final ObjectMapper JSON = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** task_assignment 消息 type 常量 · 对齐 CC teammateMailbox.ts:954 */
    public static final String TYPE_TASK_ASSIGNMENT = "task_assignment";

    /** 默认 team 名 · 对齐 CC teammateMailbox.ts:58 getInboxPath teamName || getTeamName() || 'default' */
    private static final String DEFAULT_TEAM = "default";

    /** CC 2.1.334 class t (exe=353,893,200): 仅约束未调过 retain 邮箱的内存 ledger 指纹容量（绝不截断磁盘 inbox） */
    static final int UNRETAINED_LEDGER_MAX_ENTRIES = 2048;

    private static final int MAX_REPORTED_DROPPED_ENTRIES = 100;
    private static final int SUMMARY_MAX_CHARS = 200;
    private static final boolean IS_WINDOWS =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final Pattern CLOSING_TEAMMATE_TAG =
        Pattern.compile("</\\s*teammate-message\\s*>", Pattern.CASE_INSENSITIVE);
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    /** 有界坏条目告警去重集合（对齐 CC Lt=100 防刷屏） */
    private static final Set<String> REPORTED_DROPPED_ENTRIES = ConcurrentHashMap.newKeySet();

    /** 进程内多会话隔离 ledger（仅按真实 ownerSessionId 建桶，严禁 __unbound__ 共享兜底桶） */
    private static final InProcessMailboxLedger LEDGER = new InProcessMailboxLedger();

    /**
     * 瞬态来源判定（仅内存态，绝不持久化到磁盘 inbox JSON）。
     * 对齐 CC 2.1.334 aat (exe=354,482,600): verified / forged / unverifiable。
     */
    public enum Provenance {
        VERIFIED,
        FORGED,
        UNVERIFIABLE
    }

    private TeammateMailbox() {
    }

    /**
     * 队友消息信封 · 对齐 CC 2.1.334 TeammateMessage（_Oe/It/zt）：
     * 写盘补齐 {@code type="message"}、{@code msgV=1}、{@code msg_id=UUID}、{@code read=false}；
     * 可选字段 {@code color/summary/from_plugin/lead_sig} 为 null 时省略键；未知字段宽容忽略。
     * in-process 模式不生成任何签名密钥（{@code lead_sig} 仅反序列化容错保留）。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TeammateMessage(
        @JsonProperty("type") String type,
        @JsonProperty("from") String from,
        @JsonProperty("text") String text,
        @JsonProperty("timestamp") String timestamp,
        @JsonProperty("read") boolean read,
        @JsonProperty("msgV") Integer msgV,
        @JsonProperty("msg_id") String msgId,
        @JsonProperty("color") String color,
        @JsonProperty("summary") String summary,
        @JsonProperty("from_plugin") String fromPlugin,
        @JsonProperty("lead_sig") String leadSig
    ) {

        /** 保留现有 6 参构造器（兼容 SendMessageTool 等既有 new 调用，writeToMailbox 自动补齐 v1 字段） */
        public TeammateMessage(String from, String text, String timestamp,
                               boolean read, String color, String summary) {
            this("message", from, text, timestamp, read, null, null, color, summary, null, null);
        }

        /**
         * 便捷构造 · 未读 + 无摘要（⛔ 保持 4 参工厂签名与行为原样，供 Cron AgentJob 与权限/任务模块调用）。
         */
        public static TeammateMessage of(String from, String text, String timestamp, String color) {
            return new TeammateMessage(from, text, timestamp, false, color, null);
        }
    }

    /**
     * 任务分配消息 · 对齐 CC teammateMailbox.ts:953-960 TaskAssignmentMessage。
     *
     * <p>CC 定义：{@code type: 'task_assignment'} + taskId/subject/description/assignedBy/timestamp；
     * 作为 {@link TeammateMessage#text()} 的 JSON 文本承载（TaskUpdateTool.ts:280-287 构造）。
     */
    public record TaskAssignmentMessage(String type, String taskId, String subject,
                                        String description, String assignedBy, String timestamp) {
    }

    /**
     * teams 根目录 · 对齐 CC envUtils.ts:16-18 {@code getTeamsDir() = join(getClaudeConfigHomeDir(), 'teams')}。
     *
     * <p><b>决策 D1（nexusai 复刻版 .claude 改造，2026-08-30）</b>：configHome 经
     * {@link TaskSystemConfig#getClaudeConfigHomeDir()} 派生为 nexusai 自有根
     * {@code {user.home}/.{appName}}（弃 CLAUDE_CONFIG_DIR/~/.claude）。存量
     * {@code ~/.claude/teams} 迁移提示见 {@link TaskSystemConfig#getClaudeConfigHomeDir()}。
     */
    public static Path getTeamsDir() {
        return TaskSystemConfig.getClaudeConfigHomeDir().resolve("teams");
    }

    /**
     * 构造 inbox 文件路径 · 对齐 CC teammateMailbox.ts:56-66 getInboxPath：
     * {@code team = teamName || getTeamName() || 'default'}；team/agent 名经
     * sanitizePathComponent（tasks.ts:217-219）防路径穿越。
     *
     * <p>[team-cc-align fixPlan3 复盘 2026-08-25] CC 真源 teammateMailbox.ts:59-60 inbox 目录
     * team 名用 <b>sanitizePathComponent</b>（非 sanitizeName）——CC 自身 config 目录
     * （teamHelpers.ts:116 sanitizeName）与 inbox 目录（sanitizePathComponent）就是不一致的；
     * Java 原样（sanitizePathComponent）已对齐 CC，探查误读的 fixPlan3 不实施（保留原样）。
     */
    public static Path getInboxPath(String agentName, String teamName) {
        String team = resolveTeamName(teamName);
        String safeTeam = TaskService.sanitizePathComponent(team);
        String safeAgentName = TaskService.sanitizePathComponent(agentName);
        Path inboxDir = getTeamsDir().resolve(safeTeam).resolve("inboxes");
        Path fullPath = inboxDir.resolve(safeAgentName + ".json");
        if (log.isDebugEnabled()) {
            log.debug("[TeammateMailbox] getInboxPath: agent={}, team={}, fullPath={}", agentName, team, fullPath);
        }
        return fullPath;
    }

    /**
     * 解析 team 名 · 对齐 CC teammateMailbox.ts:58/:72 {@code teamName || getTeamName() || 'default'}。
     */
    private static String resolveTeamName(String teamName) {
        if (teamName != null && !teamName.isBlank()) {
            return teamName;
        }
        String contextTeam = TaskSystemConfig.getTeamName();
        if (contextTeam != null && !contextTeam.isBlank()) {
            return contextTeam;
        }
        return DEFAULT_TEAM;
    }

    /**
     * 确保 inbox 目录存在 · 对齐 CC teammateMailbox.ts:71-77 ensureInboxDir：
     * {@code mkdir(inboxDir, {recursive:true})}。mkdir 失败 <b>传播</b>（CC 无 catch，
     * writeToMailbox 随之 reject；Java 包装为未受检异常，不静默吞错）。
     */
    public static void ensureInboxDir(String teamName) {
        // [team-cc-align fixPlan3 复盘 2026-08-25] CC teammateMailbox.ts:71-77 同用
        // sanitizePathComponent；Java 原样对齐 CC，fixPlan3 不实施。
        String safeTeam = TaskService.sanitizePathComponent(resolveTeamName(teamName));
        Path inboxDir = getTeamsDir().resolve(safeTeam).resolve("inboxes");
        try {
            Files.createDirectories(inboxDir);
            if (log.isDebugEnabled()) {
                log.debug("[TeammateMailbox] 确保 inbox 目录存在: {}", inboxDir);
            }
        } catch (IOException e) {
            throw new IllegalStateException("创建 teammate inbox 目录失败: " + inboxDir, e);
        }
    }

    /**
     * 读取 inbox 全部消息 · 对齐 CC 2.1.334 zt/Be/lat：
     * ENOENT → {@code []}；顶层语法错/非数组 → {@code []}；逐条校验仅丢弃坏条目、未知字段宽容、缺 type 补 "message"。
     */
    public static List<TeammateMessage> readMailbox(String agentName, String teamName) {
        Path inboxPath = getInboxPath(agentName, teamName);
        try {
            return readMailboxInternal(inboxPath, agentName, false);
        } catch (IOException e) {
            log.error("[TeammateMailbox] readMailbox 失败, 返回空列表: agent={}, path={}", agentName, inboxPath, e);
            return List.of();
        }
    }

    /**
     * 内部读盘（支持锁内 re-read 时未知 I/O 错误向上抛出，防止拿空数组覆盖原盘）。
     * 与 transcript 坏历史硬拒（T7）属不同口径：inbox 遵循 CC lat/Be 宽松逐条容错语义。
     */
    private static List<TeammateMessage> readMailboxInternal(Path inboxPath, String agentName,
                                                             boolean throwOnUnknownReadError) throws IOException {
        String content;
        try {
            content = Files.readString(inboxPath, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            if (log.isDebugEnabled()) {
                log.debug("[TeammateMailbox] readMailbox: 文件不存在, 返回空列表, path={}", inboxPath);
            }
            return List.of();
        } catch (IOException e) {
            if (throwOnUnknownReadError) {
                throw e;
            }
            log.error("[TeammateMailbox] readMailbox 失败, 返回空列表: agent={}, path={}", agentName, inboxPath, e);
            return List.of();
        }

        JsonNode root;
        try {
            root = JSON.readTree(content);
        } catch (JsonProcessingException e) {
            log.warn("[TeammateMailbox] readMailbox: JSON 语法损坏, 视为安全空箱: agent={}, path={}, err={}",
                agentName, inboxPath, e.getOriginalMessage());
            return List.of();
        }

        if (root == null || !root.isArray()) {
            log.warn("[TeammateMailbox] readMailbox: 顶层非数组（type={}）, 视为安全空箱: agent={}, path={}",
                root == null ? "null" : root.getNodeType(), agentName, inboxPath);
            return List.of();
        }

        List<TeammateMessage> valid = new ArrayList<>(root.size());
        int dropped = 0;
        for (int idx = 0; idx < root.size(); idx++) {
            JsonNode entry = root.get(idx);
            TeammateMessage parsed = parseInboxEntry(entry);
            if (parsed != null) {
                valid.add(parsed);
            } else {
                dropped++;
                reportDroppedEntryOnce(inboxPath, entry);
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("[TeammateMailbox] readMailbox: 读到 {} 条合法消息{} path={}",
                valid.size(), dropped > 0 ? "（丢弃 " + dropped + " 条坏条目）" : "", inboxPath);
        }
        return valid;
    }

    private static TeammateMessage parseInboxEntry(JsonNode entry) {
        if (entry == null || !entry.isObject()) {
            return null;
        }
        JsonNode fromNode = entry.get("from");
        JsonNode textNode = entry.get("text");
        JsonNode tsNode = entry.get("timestamp");
        if (fromNode == null || !fromNode.isTextual()
                || textNode == null || !textNode.isTextual()
                || tsNode == null || !tsNode.isTextual()) {
            return null;
        }
        JsonNode readNode = entry.get("read");
        if (readNode != null && !readNode.isNull() && !readNode.isBoolean()) {
            return null;
        }
        boolean read = readNode != null && readNode.isBoolean() && readNode.asBoolean();
        String type = textOrNull(entry, "type");
        if (type == null || type.isBlank()) {
            type = "message";
        }
        JsonNode msgVNode = entry.get("msgV");
        Integer msgV = (msgVNode != null && msgVNode.isIntegralNumber()) ? msgVNode.asInt() : null;
        return new TeammateMessage(
            type,
            fromNode.asText(),
            textNode.asText(),
            tsNode.asText(),
            read,
            msgV,
            textOrNull(entry, "msg_id"),
            textOrNull(entry, "color"),
            textOrNull(entry, "summary"),
            textOrNull(entry, "from_plugin"),
            textOrNull(entry, "lead_sig"));
    }

    private static void reportDroppedEntryOnce(Path inboxPath, JsonNode entry) {
        String snippet;
        try {
            String raw = entry == null ? "null" : entry.toString();
            snippet = raw.length() <= 200 ? raw : raw.substring(0, 200);
        } catch (Exception e) {
            snippet = "(unserializable)";
        }
        String dedupKey = canonicalInboxKey(inboxPath) + "\u0000" + snippet;
        if (REPORTED_DROPPED_ENTRIES.size() < MAX_REPORTED_DROPPED_ENTRIES
                && REPORTED_DROPPED_ENTRIES.add(dedupKey)) {
            log.warn("[TeammateMailbox] 丢弃单条 schema 非法 inbox 条目: path={}, entry={}", inboxPath, snippet);
        }
    }

    /**
     * 只读未读消息 · 对齐 CC teammateMailbox.ts:115-125 readUnreadMessages：
     * {@code readMailbox().filter(m => !m.read)}（消费侧 attachments.ts:3590 经此读收件箱）。
     */
    public static List<TeammateMessage> readUnreadMessages(String agentName, String teamName) {
        return readMailbox(agentName, teamName).stream()
            .filter(m -> !m.read())
            .toList();
    }

    /**
     * 写一条消息到 inbox（⛔ 保持 3 参 boolean 契约，供 Cron AgentJob 与既有调用方原样使用）。
     * 自动按真实 team config.json {@code leadSessionId} 记入进程内 ledger；无 config 时正常写盘不入账。
     */
    public static boolean writeToMailbox(String recipientName, TeammateMessage message, String teamName) {
        return writeToMailboxReturningId(recipientName, message, teamName, null).isPresent();
    }

    /** 3 参便捷重载：返回本次写入分配的 {@code msg_id}（UUID）；失败返回 {@code Optional.empty()}。 */
    public static Optional<String> writeToMailboxReturningId(String recipientName, TeammateMessage message,
                                                             String teamName) {
        return writeToMailboxReturningId(recipientName, message, teamName, null);
    }

    /**
     * 写一条消息到 inbox 并返回分配的 {@code msg_id} · 对齐 CC 2.1.334 {@code lL} (exe=354,491,593) + JVM 多会话隔离：
     * <ol>
     *   <li>入参校验（from/text/timestamp 必填）；</li>
     *   <li>三态所有权核验：已知 owner 冲突显式失败返回 {@code Optional.empty()}（不改盘、不入账）；
     *       真实 owner 可解析则按 {@code configLead} 记账；无法解析（无 config / leadSessionId 空）正常写盘不入账；</li>
     *   <li>锁内 re-read（{@code throwOnUnknownReadError=true}）→ 构造 v1 信封（{@code type="message", msgV=1, msg_id=UUID, read=false}，in-process 不造签名密钥）
     *       → 写前 {@code LEDGER.record} → {@code AtomicFileWriter} 原子写盘 → 写失败必 {@code LEDGER.retire} 回滚。</li>
     * </ol>
     */
    public static Optional<String> writeToMailboxReturningId(String recipientName, TeammateMessage message,
                                                             String teamName, String ownerSessionId) {
        if (message == null || message.from() == null || message.text() == null || message.timestamp() == null) {
            log.warn("[TeammateMailbox] writeToMailbox 拒绝非法消息（缺少必填字段 from/text/timestamp）: recipient={}, team={}",
                recipientName, teamName);
            return Optional.empty();
        }

        OwnerResolution owner = resolveOwner(teamName, ownerSessionId);
        if (owner.conflict()) {
            log.warn("[TeammateMailbox] writeToMailbox 拒绝跨会话写冲突: recipient={}, team={}, explicitOwner={}, configLead={}",
                recipientName, teamName, owner.explicitOwner(), owner.configLead());
            return Optional.empty();
        }
        String effectiveOwner = owner.effectiveOwner();

        ensureInboxDir(teamName);
        Path inboxPath = getInboxPath(recipientName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (log.isDebugEnabled()) {
            log.debug("[TeammateMailbox] writeToMailbox: recipient={}, from={}, path={}",
                recipientName, message.from(), inboxPath);
        }

        // 对齐 CC writeFile(inboxPath, '[]', {flag:'wx'})：原子创建，已存在则 EEXIST
        try {
            Files.writeString(inboxPath, "[]", StandardOpenOption.CREATE_NEW);
            if (log.isDebugEnabled()) {
                log.debug("[TeammateMailbox] writeToMailbox: 创建新 inbox 文件, path={}", inboxPath);
            }
        } catch (FileAlreadyExistsException e) {
            // EEXIST：inbox 文件已存在，正常继续
        } catch (IOException e) {
            log.error("[TeammateMailbox] writeToMailbox: 创建 inbox 文件异常, recipient={}, path={}",
                recipientName, inboxPath, e);
            return Optional.empty();
        }

        try {
            Optional<String> result = TaskLock.withFileLockAndReturn(inboxPath, () -> {
                List<TeammateMessage> messages;
                try {
                    messages = new ArrayList<>(readMailboxInternal(inboxPath, recipientName, true));
                } catch (IOException readErr) {
                    log.error("[TeammateMailbox] writeToMailbox 锁内重读失败（中止写入防覆盖原盘）: recipient={}, path={}",
                        recipientName, inboxPath, readErr);
                    return Optional.<String>empty();
                }

                String msgId = UUID.randomUUID().toString();
                // in-process 零签名密钥：leadSig 固定为 null（不生成/派发 Ed25519 密钥）
                TeammateMessage persisted = new TeammateMessage(
                    "message",
                    message.from(),
                    message.text(),
                    message.timestamp(),
                    false,
                    1,
                    msgId,
                    message.color(),
                    message.summary(),
                    message.fromPlugin(),
                    null);
                messages.add(persisted);

                // Step 1: 写前入账（仅真实 owner 已解析时；保证并发读者在 ATOMIC_MOVE 可见瞬间账本已就绪）
                if (effectiveOwner != null) {
                    LEDGER.record(effectiveOwner, canonicalKey, persisted);
                }

                // Step 2: AtomicFileWriter 原子写盘；失败必 Step 3 回滚账本
                boolean ok = false;
                try {
                    ok = writeMessages(inboxPath, messages);
                } finally {
                    if (!ok && effectiveOwner != null) {
                        LEDGER.retire(effectiveOwner, canonicalKey, List.of(msgId));
                    }
                }
                if (!ok) {
                    log.error("[TeammateMailbox] writeToMailbox 原子写回失败（已回滚 ledger）: recipient={}, from={}, path={}",
                        recipientName, message.from(), inboxPath);
                    return Optional.<String>empty();
                }
                return Optional.of(msgId);
            });
            return result != null ? result : Optional.empty();
        } catch (Exception e) {
            log.error("[TeammateMailbox] writeToMailbox 失败: recipient={}, from={}, path={}",
                recipientName, message.from(), inboxPath, e);
            return Optional.empty();
        }
    }

    /**
     * 构造 task_assignment 消息文本 · 对齐 CC TaskUpdateTool.ts:280-287：
     * {@code JSON.stringify({type:'task_assignment', taskId, subject, description, assignedBy, timestamp})}
     * （紧凑 JSON；subject/description 为 null 时省略键，对齐 JSON.stringify 省略 undefined）。
     *
     * @param taskId      CC original: taskId (TaskUpdateTool.ts:281)
     * @param subject     CC original: existingTask.subject (TaskUpdateTool.ts:282) — 更新前任务标题
     * @param description CC original: existingTask.description (TaskUpdateTool.ts:283) — 更新前任务描述
     * @param assignedBy  CC original: assignedBy (TaskUpdateTool.ts:284) — getAgentName() || 'team-lead'
     * @param timestamp   CC original: timestamp (TaskUpdateTool.ts:285) — new Date().toISOString()
     * @return task_assignment JSON 文本（作为 TeammateMessage.text）
     */
    public static String taskAssignmentJson(String taskId, String subject, String description,
                                            String assignedBy, String timestamp) {
        Map<String, Object> assignment = new LinkedHashMap<>();
        assignment.put("type", TYPE_TASK_ASSIGNMENT);
        assignment.put("taskId", taskId);
        if (subject != null) {
            assignment.put("subject", subject);
        }
        if (description != null) {
            assignment.put("description", description);
        }
        assignment.put("assignedBy", assignedBy);
        assignment.put("timestamp", timestamp);
        try {
            return JSON.writeValueAsString(assignment);
        } catch (IOException e) {
            // 纯内存 Map 序列化，不可达（保留签名）
            throw new IllegalStateException("task_assignment JSON 序列化失败", e);
        }
    }

    /**
     * 解析消息文本是否为 task_assignment · 对齐 CC teammateMailbox.ts:965-977 isTaskAssignment：
     * {@code jsonParse(messageText) && parsed.type === 'task_assignment'} → 消息；非 JSON /
     * 非该 type → null（:971-976 catch）。
     *
     * @param messageText 消息文本（TeammateMessage.text）
     * @return 解析出的任务分配消息；非 task_assignment 返回 null
     */
    public static TaskAssignmentMessage isTaskAssignment(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode parsed = JSON.readTree(messageText);
            if (parsed != null && parsed.isObject()
                && TYPE_TASK_ASSIGNMENT.equals(parsed.path("type").asText())) {
                return new TaskAssignmentMessage(
                    parsed.path("type").asText(),
                    textOrNull(parsed, "taskId"),
                    textOrNull(parsed, "subject"),
                    textOrNull(parsed, "description"),
                    textOrNull(parsed, "assignedBy"),
                    textOrNull(parsed, "timestamp"));
            }
        } catch (Exception e) {
            // 非 JSON → null（CC :971-976 catch）
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    /**
     * 当前 ISO-8601 时间戳 · 对齐 CC {@code new Date().toISOString()}（UTC、毫秒精度 3 位小数）。
     */
    public static String isoNow() {
        return DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }

    /**
     * 精确删除单条已投递消息（投递即删）· 对齐 CC 2.1.334 {@code Dn}/{@code p3s} + 多重集保护：
     * 新帧按 {@code msg_id} 精确 1 对 1 删除；旧帧（无 {@code msg_id}）仅定位第一条未读且 6 元身份匹配的旧帧删 1 条，
     * 不误删同名同文新帧或并发重复旧帧；写盘成功后收缩 ledger。
     */
    public static boolean deleteDeliveredMessage(String agentName, String teamName, TeammateMessage target) {
        return deleteDeliveredMessage(agentName, teamName, target, null);
    }

    /** 精确删除单条已投递消息（带显式 ownerSessionId 跨会话冲突保护）。 */
    public static boolean deleteDeliveredMessage(String agentName, String teamName,
                                                 TeammateMessage target, String ownerSessionId) {
        if (target == null) {
            return true;
        }
        OwnerResolution owner = resolveOwner(teamName, ownerSessionId);
        if (owner.conflict()) {
            log.warn("[TeammateMailbox] deleteDeliveredMessage 拒绝跨会话删除冲突: agent={}, team={}, explicitOwner={}, configLead={}",
                agentName, teamName, owner.explicitOwner(), owner.configLead());
            return false;
        }
        String effectiveOwner = owner.effectiveOwner();
        Path inboxPath = getInboxPath(agentName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (!Files.exists(inboxPath)) {
            if (effectiveOwner != null) {
                LEDGER.forget(effectiveOwner, canonicalKey);
            }
            return true;
        }
        try {
            return Boolean.TRUE.equals(TaskLock.withFileLockAndReturn(inboxPath, () -> {
                if (!Files.exists(inboxPath)) {
                    if (effectiveOwner != null) {
                        LEDGER.forget(effectiveOwner, canonicalKey);
                    }
                    return true;
                }
                List<TeammateMessage> snapshot;
                try {
                    snapshot = readMailboxInternal(inboxPath, agentName, true);
                } catch (IOException readErr) {
                    log.error("[TeammateMailbox] deleteDeliveredMessage 锁内重读失败: agent={}, path={}",
                        agentName, inboxPath, readErr);
                    return false;
                }
                boolean targetHasId = hasMsgId(target);
                LegacyFrameKey targetLegacyKey = targetHasId ? null : LegacyFrameKey.of(target);
                List<TeammateMessage> remaining = new ArrayList<>(snapshot.size());
                boolean removed = false;
                for (TeammateMessage entry : snapshot) {
                    if (entry == null || entry.read()) {
                        continue; // 顺带清理历史 read=true 残留（CC T.filter(p => !p.read)）
                    }
                    if (!removed) {
                        if (targetHasId) {
                            if (hasMsgId(entry) && target.msgId().equals(entry.msgId())) {
                                removed = true;
                                continue;
                            }
                        } else if (!hasMsgId(entry) && LegacyFrameKey.of(entry).equals(targetLegacyKey)) {
                            removed = true;
                            continue;
                        }
                    }
                    remaining.add(entry);
                }
                if (!writeMessages(inboxPath, remaining)) {
                    log.error("[TeammateMailbox] deleteDeliveredMessage 原子写回失败: agent={}, path={}",
                        agentName, inboxPath);
                    return false;
                }
                if (effectiveOwner != null) {
                    LEDGER.retain(effectiveOwner, canonicalKey, snapshot, remaining);
                }
                return true;
            }));
        } catch (Exception e) {
            log.error("[TeammateMailbox] deleteDeliveredMessage 失败: agent={}, path={}", agentName, inboxPath, e);
            return false;
        }
    }

    /**
     * 批量精确删除已投递快照集合 · 对齐 CC 2.1.334 {@code skt} + 旧帧多重集计数保护：
     * 新帧按 {@code msg_id} 多重集计数精确删除；旧帧按 6 元身份多重集计数精确删除，
     * 并发新到的相同 {@code (from, timestamp, text)} 消息绝不误删。
     */
    public static boolean deleteDeliveredMessages(String agentName, String teamName,
                                                  List<TeammateMessage> delivered) {
        return deleteDeliveredMessages(agentName, teamName, delivered, null);
    }

    /** 批量精确删除已投递快照集合（带显式 ownerSessionId 跨会话冲突保护）。 */
    public static boolean deleteDeliveredMessages(String agentName, String teamName,
                                                  List<TeammateMessage> delivered, String ownerSessionId) {
        if (delivered == null || delivered.isEmpty()) {
            return true;
        }
        OwnerResolution owner = resolveOwner(teamName, ownerSessionId);
        if (owner.conflict()) {
            log.warn("[TeammateMailbox] deleteDeliveredMessages 拒绝跨会话删除冲突: agent={}, team={}, explicitOwner={}, configLead={}",
                agentName, teamName, owner.explicitOwner(), owner.configLead());
            return false;
        }
        String effectiveOwner = owner.effectiveOwner();
        Map<String, Integer> idCountsTemplate = new HashMap<>();
        Map<LegacyFrameKey, Integer> legacyCountsTemplate = new HashMap<>();
        for (TeammateMessage m : delivered) {
            if (m == null) {
                continue;
            }
            if (hasMsgId(m)) {
                idCountsTemplate.merge(m.msgId(), 1, Integer::sum);
            } else {
                legacyCountsTemplate.merge(LegacyFrameKey.of(m), 1, Integer::sum);
            }
        }
        if (idCountsTemplate.isEmpty() && legacyCountsTemplate.isEmpty()) {
            return true;
        }
        Path inboxPath = getInboxPath(agentName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (!Files.exists(inboxPath)) {
            if (effectiveOwner != null) {
                LEDGER.forget(effectiveOwner, canonicalKey);
            }
            return true;
        }
        try {
            return Boolean.TRUE.equals(TaskLock.withFileLockAndReturn(inboxPath, () -> {
                if (!Files.exists(inboxPath)) {
                    if (effectiveOwner != null) {
                        LEDGER.forget(effectiveOwner, canonicalKey);
                    }
                    return true;
                }
                List<TeammateMessage> snapshot;
                try {
                    snapshot = readMailboxInternal(inboxPath, agentName, true);
                } catch (IOException readErr) {
                    log.error("[TeammateMailbox] deleteDeliveredMessages 锁内重读失败: agent={}, path={}",
                        agentName, inboxPath, readErr);
                    return false;
                }
                Map<String, Integer> idCounts = new HashMap<>(idCountsTemplate);
                Map<LegacyFrameKey, Integer> legacyCounts = new HashMap<>(legacyCountsTemplate);
                List<TeammateMessage> remaining = new ArrayList<>(snapshot.size());
                for (TeammateMessage entry : snapshot) {
                    if (entry == null || entry.read()) {
                        continue; // 顺带清理历史 read=true 残留
                    }
                    if (hasMsgId(entry)) {
                        Integer c = idCounts.get(entry.msgId());
                        if (c != null && c > 0) {
                            idCounts.put(entry.msgId(), c - 1);
                            continue;
                        }
                    } else {
                        LegacyFrameKey key = LegacyFrameKey.of(entry);
                        Integer c = legacyCounts.get(key);
                        if (c != null && c > 0) {
                            legacyCounts.put(key, c - 1);
                            continue;
                        }
                    }
                    remaining.add(entry);
                }
                if (!writeMessages(inboxPath, remaining)) {
                    log.error("[TeammateMailbox] deleteDeliveredMessages 原子写回失败: agent={}, path={}",
                        agentName, inboxPath);
                    return false;
                }
                if (effectiveOwner != null) {
                    LEDGER.retain(effectiveOwner, canonicalKey, snapshot, remaining);
                }
                return true;
            }));
        } catch (Exception e) {
            log.error("[TeammateMailbox] deleteDeliveredMessages 失败: agent={}, path={}", agentName, inboxPath, e);
            return false;
        }
    }

    /**
     * 按索引消费单条消息（改为删除语义并返回 boolean）· 生产代码已全部迁移至 {@link #deleteDeliveredMessage}。
     *
     * @deprecated 下标在删除语义下易因左移/并发错位；请改用 {@link #deleteDeliveredMessage}。
     */
    @Deprecated
    public static boolean markMessageAsReadByIndex(String agentName, String teamName, int messageIndex) {
        OwnerResolution owner = resolveOwner(teamName, null);
        if (owner.conflict()) {
            return false;
        }
        String effectiveOwner = owner.effectiveOwner();
        Path inboxPath = getInboxPath(agentName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (!Files.exists(inboxPath)) {
            if (effectiveOwner != null) {
                LEDGER.forget(effectiveOwner, canonicalKey);
            }
            return true;
        }
        try {
            return Boolean.TRUE.equals(TaskLock.withFileLockAndReturn(inboxPath, () -> {
                if (!Files.exists(inboxPath)) {
                    if (effectiveOwner != null) {
                        LEDGER.forget(effectiveOwner, canonicalKey);
                    }
                    return true;
                }
                List<TeammateMessage> snapshot;
                try {
                    snapshot = readMailboxInternal(inboxPath, agentName, true);
                } catch (IOException readErr) {
                    log.error("[TeammateMailbox] markMessageAsReadByIndex 锁内重读失败: agent={}, index={}, path={}",
                        agentName, messageIndex, inboxPath, readErr);
                    return false;
                }
                if (messageIndex < 0 || messageIndex >= snapshot.size()) {
                    if (log.isDebugEnabled()) {
                        log.debug("[TeammateMailbox] markMessageAsReadByIndex: 索引越界, 静默返回, agent={}, index={}, size={}",
                            agentName, messageIndex, snapshot.size());
                    }
                    return true;
                }
                List<TeammateMessage> remaining = new ArrayList<>(snapshot.size());
                for (int i = 0; i < snapshot.size(); i++) {
                    if (i == messageIndex) {
                        continue;
                    }
                    TeammateMessage m = snapshot.get(i);
                    if (m != null && !m.read()) {
                        remaining.add(m);
                    }
                }
                if (!writeMessages(inboxPath, remaining)) {
                    log.error("[TeammateMailbox] markMessageAsReadByIndex 原子写回失败: agent={}, index={}, path={}",
                        agentName, messageIndex, inboxPath);
                    return false;
                }
                if (effectiveOwner != null) {
                    LEDGER.retain(effectiveOwner, canonicalKey, snapshot, remaining);
                }
                return true;
            }));
        } catch (Exception e) {
            log.error("[TeammateMailbox] markMessageAsReadByIndex 失败: agent={}, index={}, path={}",
                agentName, messageIndex, inboxPath, e);
            return false;
        }
    }

    /**
     * 消费并删除 inbox 全部消息 · 对齐 CC 2.1.334 {@code skt}（返回 boolean 可感知写失败）。
     */
    public static boolean markMessagesAsRead(String agentName, String teamName) {
        return markMessagesAsRead(agentName, teamName, null);
    }

    /** 消费并删除 inbox 全部消息（带显式 ownerSessionId 跨会话冲突保护）。 */
    public static boolean markMessagesAsRead(String agentName, String teamName, String ownerSessionId) {
        OwnerResolution owner = resolveOwner(teamName, ownerSessionId);
        if (owner.conflict()) {
            log.warn("[TeammateMailbox] markMessagesAsRead 拒绝跨会话删除冲突: agent={}, team={}, explicitOwner={}, configLead={}",
                agentName, teamName, owner.explicitOwner(), owner.configLead());
            return false;
        }
        String effectiveOwner = owner.effectiveOwner();
        Path inboxPath = getInboxPath(agentName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (!Files.exists(inboxPath)) {
            if (effectiveOwner != null) {
                LEDGER.forget(effectiveOwner, canonicalKey);
            }
            return true;
        }
        try {
            return Boolean.TRUE.equals(TaskLock.withFileLockAndReturn(inboxPath, () -> {
                if (!Files.exists(inboxPath)) {
                    if (effectiveOwner != null) {
                        LEDGER.forget(effectiveOwner, canonicalKey);
                    }
                    return true;
                }
                List<TeammateMessage> snapshot;
                try {
                    snapshot = readMailboxInternal(inboxPath, agentName, true);
                } catch (IOException readErr) {
                    log.error("[TeammateMailbox] markMessagesAsRead 锁内重读失败: agent={}, path={}",
                        agentName, inboxPath, readErr);
                    return false;
                }
                if (snapshot.isEmpty()) {
                    if (effectiveOwner != null) {
                        LEDGER.retain(effectiveOwner, canonicalKey, snapshot, List.of());
                    }
                    return true;
                }
                if (!writeMessages(inboxPath, List.of())) {
                    log.error("[TeammateMailbox] markMessagesAsRead 原子写回失败: agent={}, path={}",
                        agentName, inboxPath);
                    return false;
                }
                if (effectiveOwner != null) {
                    LEDGER.retain(effectiveOwner, canonicalKey, snapshot, List.of());
                }
                return true;
            }));
        } catch (Exception e) {
            log.error("[TeammateMailbox] markMessagesAsRead 失败: agent={}, path={}", agentName, inboxPath, e);
            return false;
        }
    }

    /**
     * 清空 inbox（加锁 + AtomicFileWriter 原子写精确 2 字节 "[]" + 成功后 forget ledger）·
     * 对齐 CC 2.1.334 {@code m3s} (exe=354,495,600)；ENOENT 不创建文件并返回 {@code true}。
     */
    public static boolean clearMailbox(String agentName, String teamName) {
        return clearMailbox(agentName, teamName, null);
    }

    /** 清空 inbox（带显式 ownerSessionId 跨会话冲突保护；写失败不清理 ledger 并返回 {@code false}）。 */
    public static boolean clearMailbox(String agentName, String teamName, String ownerSessionId) {
        OwnerResolution owner = resolveOwner(teamName, ownerSessionId);
        if (owner.conflict()) {
            log.warn("[TeammateMailbox] clearMailbox 拒绝跨会话清空冲突: agent={}, team={}, explicitOwner={}, configLead={}",
                agentName, teamName, owner.explicitOwner(), owner.configLead());
            return false;
        }
        String effectiveOwner = owner.effectiveOwner();
        Path inboxPath = getInboxPath(agentName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (!Files.exists(inboxPath)) {
            if (effectiveOwner != null) {
                LEDGER.forget(effectiveOwner, canonicalKey);
            }
            if (log.isDebugEnabled()) {
                log.debug("[TeammateMailbox] clearMailbox: inbox 文件不存在, 不误创建, path={}", inboxPath);
            }
            return true;
        }
        try {
            return Boolean.TRUE.equals(TaskLock.withFileLockAndReturn(inboxPath, () -> {
                if (!Files.exists(inboxPath)) {
                    if (effectiveOwner != null) {
                        LEDGER.forget(effectiveOwner, canonicalKey);
                    }
                    return true;
                }
                try {
                    AtomicFileWriter.writeUtf8(inboxPath, "[]");
                } catch (IOException e) {
                    log.error("[TeammateMailbox] clearMailbox 原子写入失败（保留原 ledger）: agent={}, path={}",
                        agentName, inboxPath, e);
                    return false;
                }
                if (effectiveOwner != null) {
                    LEDGER.forget(effectiveOwner, canonicalKey);
                }
                if (log.isDebugEnabled()) {
                    log.debug("[TeammateMailbox] clearMailbox: 已清空 inbox, agent={}, path={}", agentName, inboxPath);
                }
                return true;
            }));
        } catch (Exception e) {
            log.error("[TeammateMailbox] clearMailbox 失败: agent={}, path={}", agentName, inboxPath, e);
            return false;
        }
    }

    /**
     * 按谓词选择性删除消息（投递/清理即删）· 对齐 CC 2.1.334 {@code e2o} (exe=354,512,668)。
     * 顺带清理历史 {@code read==true} 残留，原子写回成功后收缩 ledger，返回 boolean 可感知失败。
     */
    public static boolean markMessagesAsReadByPredicate(String agentName,
                                                        Predicate<TeammateMessage> predicate, String teamName) {
        return markMessagesAsReadByPredicate(agentName, predicate, teamName, null);
    }

    /** 按谓词选择性删除消息（带显式 ownerSessionId 跨会话冲突保护）。 */
    public static boolean markMessagesAsReadByPredicate(String agentName,
                                                        Predicate<TeammateMessage> predicate,
                                                        String teamName, String ownerSessionId) {
        OwnerResolution owner = resolveOwner(teamName, ownerSessionId);
        if (owner.conflict()) {
            log.warn("[TeammateMailbox] markMessagesAsReadByPredicate 拒绝跨会话删除冲突: agent={}, team={}, explicitOwner={}, configLead={}",
                agentName, teamName, owner.explicitOwner(), owner.configLead());
            return false;
        }
        String effectiveOwner = owner.effectiveOwner();
        Path inboxPath = getInboxPath(agentName, teamName);
        String canonicalKey = canonicalInboxKey(inboxPath);
        if (!Files.exists(inboxPath)) {
            if (effectiveOwner != null) {
                LEDGER.forget(effectiveOwner, canonicalKey);
            }
            return true;
        }
        try {
            return Boolean.TRUE.equals(TaskLock.withFileLockAndReturn(inboxPath, () -> {
                if (!Files.exists(inboxPath)) {
                    if (effectiveOwner != null) {
                        LEDGER.forget(effectiveOwner, canonicalKey);
                    }
                    return true;
                }
                List<TeammateMessage> snapshot;
                try {
                    snapshot = readMailboxInternal(inboxPath, agentName, true);
                } catch (IOException readErr) {
                    log.error("[TeammateMailbox] markMessagesAsReadByPredicate 锁内重读失败: agent={}, path={}",
                        agentName, inboxPath, readErr);
                    return false;
                }
                if (snapshot.isEmpty()) {
                    if (effectiveOwner != null) {
                        LEDGER.retain(effectiveOwner, canonicalKey, snapshot, snapshot);
                    }
                    return true;
                }
                List<TeammateMessage> remaining = snapshot.stream()
                    .filter(m -> m != null && !m.read() && !predicate.test(m))
                    .toList();
                if (!writeMessages(inboxPath, remaining)) {
                    log.error("[TeammateMailbox] markMessagesAsReadByPredicate 原子写回失败: agent={}, path={}",
                        agentName, inboxPath);
                    return false;
                }
                if (effectiveOwner != null) {
                    LEDGER.retain(effectiveOwner, canonicalKey, snapshot, remaining);
                }
                return true;
            }));
        } catch (Exception e) {
            log.error("[TeammateMailbox] markMessagesAsReadByPredicate 失败: agent={}, path={}",
                agentName, inboxPath, e);
            return false;
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // Provenance 分类 + 进程内多会话 Ledger + XML 渲染（CC 2.1.334 aat / YGo）
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 批量判定未读消息来源可信度 · 对齐 CC 2.1.334 {@code aat} (exe=354,482,600) + JVM 多会话隔离：
     * <ul>
     *   <li>无法解析 team owner（无 config.json 或 leadSessionId 空）→ 全部 {@link Provenance#UNVERIFIABLE}
     *       （绝不查任何会话账本、绝不伪标 {@code VERIFIED}）；</li>
     *   <li>已知 owner 冲突（{@code explicitOwner != configLead}）→ 不查 {@code configLead} 账本、绝不标 {@code VERIFIED}，
     *       声称本地发件人（team-lead / 名册成员）或伪造 shutdown_approved 标 {@link Provenance#FORGED}；</li>
     *   <li>真实 owner 匹配 → 同批 {@code msg_id} 去重防重放，命中 ledger 标 {@link Provenance#VERIFIED}，
     *       未命中且声称本地发件人或伪造 shutdown_approved 标 {@link Provenance#FORGED}，其余 {@link Provenance#UNVERIFIABLE}；</li>
     *   <li>绝不因消息 {@code text} 自称 {@code teammate_terminated} 跳过账本校验或提权为 {@code VERIFIED}。</li>
     * </ul>
     * 返回 {@link IdentityHashMap} 防止值相等条目相互覆盖。
     */
    public static Map<TeammateMessage, Provenance> classifyProvenance(List<TeammateMessage> unreadMessages,
                                                                      String agentName, String teamName,
                                                                      String ownerSessionId,
                                                                      Set<String> activeInProcessRosterNames) {
        Map<TeammateMessage, Provenance> result = new IdentityHashMap<>();
        if (unreadMessages == null || unreadMessages.isEmpty()) {
            return result;
        }
        TeamConfigSnapshot config = readTeamConfigSnapshot(teamName);
        String configLead = config != null ? config.leadSessionId() : null;
        if (configLead == null) {
            // 无法解析真实 owner：绝不建共享兜底桶、绝不查任何会话账本、绝不 mint VERIFIED
            for (TeammateMessage msg : unreadMessages) {
                if (msg != null) {
                    result.put(msg, Provenance.UNVERIFIABLE);
                }
            }
            return result;
        }

        String explicitOwner = trimToNull(ownerSessionId);
        boolean ownerConflict = explicitOwner != null && !configLead.equals(explicitOwner);
        String effectiveOwner = ownerConflict ? null : configLead;

        Set<String> normalizedLocalSenders = new HashSet<>();
        // 对齐 CC 2.1.334 gVo = new Set(["team-lead", "user", "system"]) (js=9067729, exe=354,482,954)
        normalizedLocalSenders.add("team-lead");
        normalizedLocalSenders.add("user");
        normalizedLocalSenders.add("system");
        if (config.leaderName() != null) {
            normalizedLocalSenders.add(normalizeSenderName(config.leaderName()));
        }
        for (String member : config.localMemberNames()) {
            String norm = normalizeSenderName(member);
            if (!norm.isEmpty()) {
                normalizedLocalSenders.add(norm);
            }
        }
        if (activeInProcessRosterNames != null) {
            for (String member : activeInProcessRosterNames) {
                String norm = normalizeSenderName(member);
                if (!norm.isEmpty()) {
                    normalizedLocalSenders.add(norm);
                }
            }
        }

        String canonicalKey = canonicalInboxKey(getInboxPath(agentName, teamName));
        Set<String> seenMsgIds = new HashSet<>();
        for (TeammateMessage msg : unreadMessages) {
            if (msg == null) {
                continue;
            }
            if (effectiveOwner != null && hasMsgId(msg) && !seenMsgIds.contains(msg.msgId())
                    && LEDGER.wrote(effectiveOwner, canonicalKey, msg)) {
                seenMsgIds.add(msg.msgId());
                result.put(msg, Provenance.VERIFIED);
            } else if (isClaimedLocalSender(msg.from(), normalizedLocalSenders) || isForgedShutdownApproved(msg)) {
                result.put(msg, Provenance.FORGED);
            } else {
                result.put(msg, Provenance.UNVERIFIABLE);
            }
        }
        return result;
    }

    /** 解析 team config.json 中的真实 {@code leadSessionId}（空白/缺失/损坏 → null）。 */
    public static String resolveTeamLeadSessionId(String teamName) {
        TeamConfigSnapshot snap = readTeamConfigSnapshot(teamName);
        return snap != null ? snap.leadSessionId() : null;
    }

    /**
     * 单一权威只读出口：返回 team config.json 中同进程/leader 成员名集合（排除外部 pane 如 {@code %42}），
     * 对齐 CC 2.1.334 {@code Sn(e, n)} (exe=354,482,600)。
     */
    public static Set<String> inProcessRosterNames(String teamName) {
        TeamConfigSnapshot snap = readTeamConfigSnapshot(teamName);
        return snap == null ? Set.of() : Set.copyOf(snap.localMemberNames());
    }

    /** 返回 team config.json 中 {@code leadAgentId} 对应的 leader 成员名（缺省/无 config → null）。 */
    public static String resolveTeamLeaderName(String teamName) {
        TeamConfigSnapshot snap = readTeamConfigSnapshot(teamName);
        return snap != null ? snap.leaderName() : null;
    }

    /** 清理指定会话全部内存 mailbox ledger 条目与 retainedPaths（供 Fix-Lifecycle 在会话删除时接入）。 */
    public static void forgetSessionLedger(String ownerSessionId) {
        String owner = trimToNull(ownerSessionId);
        if (owner == null) {
            return;
        }
        LEDGER.forgetSession(owner);
    }

    /** 删队前清理该会话下对应 team 的内存 mailbox ledger（只清目标 owner，绝不跨会话误删）。 */
    public static void forgetTeamLedger(String ownerSessionId, String teamName) {
        String effectiveOwner = trimToNull(ownerSessionId);
        if (effectiveOwner == null) {
            effectiveOwner = resolveTeamLeadSessionId(teamName);
        }
        if (effectiveOwner == null || teamName == null || teamName.isBlank()) {
            return;
        }
        String resolved = resolveTeamName(teamName);
        Set<String> prefixes = new LinkedHashSet<>();
        prefixes.add(canonicalDirPrefix(getTeamsDir().resolve(TaskService.sanitizePathComponent(resolved)).resolve("inboxes")));
        prefixes.add(canonicalDirPrefix(getTeamsDir().resolve(TeamHelpers.sanitizeName(resolved)).resolve("inboxes")));
        LEDGER.forgetByPathPrefixes(effectiveOwner, prefixes);
    }

    /** 1 参便捷重载：先读 team config.json {@code leadSessionId} 再清理该 owner 下对应 team 账本。 */
    public static void forgetTeamLedger(String teamName) {
        forgetTeamLedger(resolveTeamLeadSessionId(teamName), teamName);
    }

    /** 仅测试用：清空进程内全部 ledger（用于模拟 JVM 重启）。 */
    public static void resetLedgerForTest() {
        LEDGER.clearAll();
        REPORTED_DROPPED_ENTRIES.clear();
    }

    /** 仅同包测试用：查询指定会话指定邮箱的内存 ledger 指纹数。 */
    static int ledgerEntryCountForTest(String ownerSessionId, Path inboxPath) {
        String owner = trimToNull(ownerSessionId);
        if (owner == null || inboxPath == null) {
            return 0;
        }
        return LEDGER.entryCount(owner, canonicalInboxKey(inboxPath));
    }

    /** 仅同包测试用：查询指定会话是否在 ledger 中持有状态（含 retainedPaths）。 */
    static boolean hasSessionLedgerForTest(String ownerSessionId) {
        String owner = trimToNull(ownerSessionId);
        return owner != null && LEDGER.hasSession(owner);
    }

    /** 仅同包确定性并发测试用：在 forget 判定桶为空、即将返回 null 移出 map 前回调（生产恒为 null）。 */
    static volatile Runnable beforeForgetEmptyReturnForTest;

    /** 仅同包确定性并发测试用：直接向指定会话账本写入一条消息指纹。 */
    static void recordLedgerForTest(String ownerSessionId, Path inboxPath, TeammateMessage msg) {
        String owner = trimToNull(ownerSessionId);
        if (owner == null || inboxPath == null) {
            return;
        }
        LEDGER.record(owner, canonicalInboxKey(inboxPath), msg);
    }

    /** 仅同包确定性并发测试用：直接从指定会话账本 forget 指定邮箱。 */
    static void forgetLedgerForTest(String ownerSessionId, Path inboxPath) {
        String owner = trimToNull(ownerSessionId);
        if (owner == null || inboxPath == null) {
            return;
        }
        LEDGER.forget(owner, canonicalInboxKey(inboxPath));
    }

    /** 仅同包确定性并发测试用：查询指定会话账本是否记录过该消息指纹。 */
    static boolean ledgerWroteForTest(String ownerSessionId, Path inboxPath, TeammateMessage msg) {
        String owner = trimToNull(ownerSessionId);
        if (owner == null || inboxPath == null) {
            return false;
        }
        return LEDGER.wrote(owner, canonicalInboxKey(inboxPath), msg);
    }

    /**
     * 渲染单条 teammate mailbox 消息为 XML · 对齐 CC 2.1.334 {@code YGo} (exe=354,496,074)：
     * <ul>
     *   <li>当且仅当 {@code provenance == Provenance.FORGED} 时输出 {@code  verified="false"}；
     *       {@code VERIFIED}/{@code UNVERIFIABLE}/null 绝不输出 {@code verified} 属性；</li>
     *   <li>对 {@code teammate_id}/{@code color}/{@code summary} 做 XML 属性转义，{@code summary} 清洗空白并截断 200 字符；</li>
     *   <li>净化 {@code text} 内伪造的 {@code </teammate-message>} 闭合标签防 XML 注入逃逸。</li>
     * </ul>
     */
    public static String formatTeammateMessage(TeammateMessage m, Provenance provenance) {
        if (m == null) {
            return "";
        }
        String from = (m.from() != null && !m.from().isBlank()) ? m.from() : "unknown";
        String colorAttr = (m.color() != null && !m.color().isBlank())
            ? " color=\"" + escapeXmlAttr(m.color()) + "\"" : "";
        String sanitizedSummary = sanitizeSummary(m.summary());
        String summaryAttr = sanitizedSummary != null
            ? " summary=\"" + escapeXmlAttr(sanitizedSummary) + "\"" : "";
        String verifiedAttr = provenance == Provenance.FORGED ? " verified=\"false\"" : "";
        String text = sanitizeClosingTeammateTags(m.text() != null ? m.text() : "");
        return "<teammate-message teammate_id=\"" + escapeXmlAttr(from) + "\""
            + colorAttr + summaryAttr + verifiedAttr + ">\n" + text + "\n</teammate-message>";
    }

    /**
     * 渲染 teammate mailbox 消息列表为 XML（无 provenance 时视作 UNVERIFIABLE，向后兼容旧单测）。
     */
    public static String formatTeammateMessages(List<TeammateMessage> messages) {
        return formatTeammateMessages(messages, null);
    }

    /**
     * 渲染 teammate mailbox 消息列表为 XML（携带 provenance 映射，仅 FORGED 输出 {@code verified="false"}）。
     */
    public static String formatTeammateMessages(List<TeammateMessage> messages,
                                                Map<TeammateMessage, Provenance> provenanceMap) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        List<String> rendered = new ArrayList<>(messages.size());
        for (TeammateMessage m : messages) {
            if (m == null) {
                continue;
            }
            Provenance provenance = provenanceMap != null ? provenanceMap.get(m) : null;
            rendered.add(formatTeammateMessage(m, provenance));
        }
        return String.join("\n\n", rendered);
    }

    /**
     * 原子写回 inbox JSON（直接委托生产 {@link AtomicFileWriter#writeUtf8}：同目录临时文件 + fsync +
     * 落盘字节数核验 + Windows 5 次指数退避 moveWithRetry）。
     */
    private static boolean writeMessages(Path inboxPath, List<TeammateMessage> messages) {
        String json;
        try {
            json = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(messages);
        } catch (IOException e) {
            log.error("[TeammateMailbox] writeMessages 序列化失败: path={}", inboxPath, e);
            return false;
        }
        try {
            AtomicFileWriter.writeUtf8(inboxPath, json);
            return true;
        } catch (IOException e) {
            log.error("[TeammateMailbox] writeMessages 原子写入失败: path={}", inboxPath, e);
            return false;
        }
    }

    private record LegacyFrameKey(String from, String timestamp, String text,
                                  String color, String summary, String fromPlugin) {
        static LegacyFrameKey of(TeammateMessage m) {
            return new LegacyFrameKey(m.from(), m.timestamp(), m.text(), m.color(), m.summary(), m.fromPlugin());
        }
    }

    private record TeamConfigSnapshot(String leadSessionId, String leaderName, Set<String> localMemberNames) {}

    private record OwnerResolution(String configLead, String explicitOwner, boolean conflict) {
        String effectiveOwner() {
            return conflict ? null : configLead;
        }
    }

    private static OwnerResolution resolveOwner(String teamName, String ownerSessionId) {
        String configLead = resolveTeamLeadSessionId(teamName);
        String explicitOwner = trimToNull(ownerSessionId);
        boolean conflict = explicitOwner != null && configLead != null && !configLead.equals(explicitOwner);
        return new OwnerResolution(configLead, explicitOwner, conflict);
    }

    private static TeamConfigSnapshot readTeamConfigSnapshot(String teamName) {
        String resolved = resolveTeamName(teamName);
        Path teamsDir = getTeamsDir();
        Path primary = teamsDir.resolve(TeamHelpers.sanitizeName(resolved)).resolve("config.json");
        Path configFile = Files.exists(primary) ? primary : null;
        if (configFile == null) {
            Path fallback = teamsDir.resolve(TaskService.sanitizePathComponent(resolved)).resolve("config.json");
            if (!fallback.equals(primary) && Files.exists(fallback)) {
                configFile = fallback;
            }
        }
        if (configFile == null) {
            return null;
        }
        try {
            String content = Files.readString(configFile, StandardCharsets.UTF_8);
            JsonNode root = JSON.readTree(content);
            if (root == null || !root.isObject()) {
                return null;
            }
            String leadSessionId = trimToNull(textOrNull(root, "leadSessionId"));
            String leadAgentId = trimToNull(textOrNull(root, "leadAgentId"));
            String leaderName = null;
            Set<String> localMembers = new LinkedHashSet<>();
            JsonNode members = root.get("members");
            if (members != null && members.isArray()) {
                for (JsonNode member : members) {
                    if (member == null || !member.isObject()) {
                        continue;
                    }
                    String name = trimToNull(textOrNull(member, "name"));
                    String agentId = trimToNull(textOrNull(member, "agentId"));
                    String paneId = textOrNull(member, "tmuxPaneId");
                    boolean isLeader = leadAgentId != null && leadAgentId.equals(agentId);
                    if (isLeader && name != null) {
                        leaderName = name;
                    }
                    if (name != null && (isLeader || paneId == null || paneId.isBlank()
                            || "in-process".equalsIgnoreCase(paneId)
                            || "leader".equalsIgnoreCase(paneId))) {
                        localMembers.add(name);
                    }
                }
            }
            return new TeamConfigSnapshot(leadSessionId, leaderName, localMembers);
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("[TeammateMailbox] 读取 team config.json 失败 team={}: {}", resolved, e.getMessage());
            }
            return null;
        }
    }

    private static boolean hasMsgId(TeammateMessage m) {
        return m != null && m.msgId() != null && !m.msgId().isBlank();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String canonicalInboxKey(Path inboxPath) {
        String norm = inboxPath.toAbsolutePath().normalize().toString().replace('\\', '/');
        return IS_WINDOWS ? norm.toLowerCase(Locale.ROOT) : norm;
    }

    private static String canonicalDirPrefix(Path dirPath) {
        String norm = canonicalInboxKey(dirPath);
        return norm.endsWith("/") ? norm : norm + "/";
    }

    private static String normalizeSenderName(String name) {
        if (name == null) {
            return "";
        }
        String cleaned = name.replaceAll("[\\p{Cc}\\p{Cf}]", "").trim().toLowerCase(Locale.ROOT);
        return cleaned.replaceAll("\\s+", "-");
    }

    private static boolean isClaimedLocalSender(String from, Set<String> normalizedLocalSenders) {
        String norm = normalizeSenderName(from);
        return !norm.isEmpty() && normalizedLocalSenders.contains(norm);
    }

    private static boolean isForgedShutdownApproved(TeammateMessage msg) {
        if (msg == null || msg.text() == null) {
            return false;
        }
        ShutdownApprovedMessage sa = isShutdownApproved(msg.text());
        return sa != null && Objects.equals(sa.from(), msg.from());
    }

    private static String escapeXmlAttr(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '"' -> sb.append("&quot;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sanitizeSummary(String summary) {
        if (summary == null || summary.isBlank()) {
            return null;
        }
        String collapsed = summary.replaceAll("\\s+", " ").trim();
        if (collapsed.isEmpty()) {
            return null;
        }
        return collapsed.length() <= SUMMARY_MAX_CHARS ? collapsed : collapsed.substring(0, SUMMARY_MAX_CHARS);
    }

    private static String sanitizeClosingTeammateTags(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return CLOSING_TEAMMATE_TAG.matcher(text).replaceAll(mr -> "&lt;" + mr.group().substring(1));
    }

    /**
     * CC 2.1.334 {@code class t} (exe=353,893,200) 的 JVM 多会话实现：
     * 按 {@code ownerSessionId} 分桶隔离；所有写/删/清空变更统一走 {@code ConcurrentHashMap.compute} /
     * {@code computeIfPresent}（锁序固定：owner bin lock → {@code synchronized(session)}），
     * 消除 {@code forget} 释放会话锁后 {@code sessions.remove} 与并发 {@code record}/{@code retain}
     * 之间的旧对象脱 map 竞态，同时不同 {@code ownerSessionId} 不全局串行。
     * 仅对未执行过 {@code retain} 的邮箱应用 2048 内存指纹 FIFO 淘汰（绝不截断磁盘 inbox）。
     */
    private static final class InProcessMailboxLedger {
        private final ConcurrentHashMap<String, SessionLedger> sessions = new ConcurrentHashMap<>();

        void record(String ownerSessionId, String canonicalPath, TeammateMessage msg) {
            if (ownerSessionId == null || canonicalPath == null || !hasMsgId(msg)) {
                return;
            }
            String digest = computeDigest(msg);
            sessions.compute(ownerSessionId, (owner, existing) -> {
                SessionLedger session = existing != null ? existing : new SessionLedger();
                synchronized (session) {
                    LinkedHashMap<String, String> byMsgId =
                        session.entriesByPath.computeIfAbsent(canonicalPath, k -> new LinkedHashMap<>());
                    byMsgId.put(msg.msgId(), digest);
                    if (!session.retainedPaths.contains(canonicalPath) && byMsgId.size() > UNRETAINED_LEDGER_MAX_ENTRIES) {
                        Iterator<String> it = byMsgId.keySet().iterator();
                        if (it.hasNext()) {
                            it.next();
                            it.remove();
                        }
                    }
                }
                return session;
            });
        }

        boolean wrote(String ownerSessionId, String canonicalPath, TeammateMessage msg) {
            if (ownerSessionId == null || canonicalPath == null || !hasMsgId(msg)) {
                return false;
            }
            SessionLedger session = sessions.get(ownerSessionId);
            if (session == null) {
                return false;
            }
            String actualDigest = computeDigest(msg);
            synchronized (session) {
                LinkedHashMap<String, String> byMsgId = session.entriesByPath.get(canonicalPath);
                if (byMsgId == null) {
                    return false;
                }
                String recorded = byMsgId.get(msg.msgId());
                return recorded != null && recorded.equals(actualDigest);
            }
        }

        void retire(String ownerSessionId, String canonicalPath, Collection<String> msgIds) {
            if (ownerSessionId == null || canonicalPath == null || msgIds == null || msgIds.isEmpty()) {
                return;
            }
            sessions.computeIfPresent(ownerSessionId, (owner, session) -> {
                synchronized (session) {
                    LinkedHashMap<String, String> byMsgId = session.entriesByPath.get(canonicalPath);
                    if (byMsgId != null) {
                        for (String id : msgIds) {
                            byMsgId.remove(id);
                        }
                        if (byMsgId.isEmpty()) {
                            session.entriesByPath.remove(canonicalPath);
                        }
                    }
                    return (session.entriesByPath.isEmpty() && session.retainedPaths.isEmpty()) ? null : session;
                }
            });
        }

        void retain(String ownerSessionId, String canonicalPath,
                    List<TeammateMessage> readSnapshot, List<TeammateMessage> remaining) {
            if (ownerSessionId == null || canonicalPath == null) {
                return;
            }
            Set<TeammateMessage> remainingRefs = Collections.newSetFromMap(new IdentityHashMap<>());
            if (remaining != null) {
                remainingRefs.addAll(remaining);
            }
            Set<String> removedIds = new HashSet<>();
            if (readSnapshot != null) {
                for (TeammateMessage m : readSnapshot) {
                    if (m != null && !remainingRefs.contains(m) && hasMsgId(m)) {
                        removedIds.add(m.msgId());
                    }
                }
            }
            List<Map.Entry<String, String>> candidateDigests = new ArrayList<>();
            if (remaining != null) {
                for (TeammateMessage m : remaining) {
                    if (hasMsgId(m) && !removedIds.contains(m.msgId())) {
                        candidateDigests.add(Map.entry(m.msgId(), computeDigest(m)));
                    }
                }
            }
            sessions.compute(ownerSessionId, (owner, existing) -> {
                SessionLedger session = existing != null ? existing : new SessionLedger();
                synchronized (session) {
                    session.retainedPaths.add(canonicalPath);
                    LinkedHashMap<String, String> byMsgId = session.entriesByPath.get(canonicalPath);
                    if (byMsgId != null) {
                        Set<String> keepIds = new HashSet<>();
                        for (Map.Entry<String, String> cand : candidateDigests) {
                            String recorded = byMsgId.get(cand.getKey());
                            if (recorded != null && recorded.equals(cand.getValue())) {
                                keepIds.add(cand.getKey());
                            }
                        }
                        byMsgId.keySet().removeIf(id -> !keepIds.contains(id));
                        if (byMsgId.isEmpty()) {
                            session.entriesByPath.remove(canonicalPath);
                        }
                    }
                }
                return session;
            });
        }

        void forget(String ownerSessionId, String canonicalPath) {
            if (ownerSessionId == null || canonicalPath == null) {
                return;
            }
            sessions.computeIfPresent(ownerSessionId, (owner, session) -> {
                boolean empty;
                synchronized (session) {
                    session.entriesByPath.remove(canonicalPath);
                    session.retainedPaths.remove(canonicalPath);
                    empty = session.entriesByPath.isEmpty() && session.retainedPaths.isEmpty();
                }
                if (empty) {
                    Runnable hook = beforeForgetEmptyReturnForTest;
                    if (hook != null) {
                        hook.run();
                    }
                    return null;
                }
                return session;
            });
        }

        void forgetByPathPrefixes(String ownerSessionId, Set<String> prefixes) {
            if (ownerSessionId == null || prefixes == null || prefixes.isEmpty()) {
                return;
            }
            sessions.computeIfPresent(ownerSessionId, (owner, session) -> {
                synchronized (session) {
                    session.entriesByPath.keySet().removeIf(path -> matchesAnyPrefix(path, prefixes));
                    session.retainedPaths.removeIf(path -> matchesAnyPrefix(path, prefixes));
                    return (session.entriesByPath.isEmpty() && session.retainedPaths.isEmpty()) ? null : session;
                }
            });
        }

        void forgetSession(String ownerSessionId) {
            if (ownerSessionId == null) {
                return;
            }
            sessions.computeIfPresent(ownerSessionId, (owner, session) -> {
                synchronized (session) {
                    session.entriesByPath.clear();
                    session.retainedPaths.clear();
                }
                return null;
            });
        }

        void clearAll() {
            sessions.clear();
        }

        int entryCount(String ownerSessionId, String canonicalPath) {
            SessionLedger session = sessions.get(ownerSessionId);
            if (session == null) {
                return 0;
            }
            synchronized (session) {
                LinkedHashMap<String, String> byMsgId = session.entriesByPath.get(canonicalPath);
                return byMsgId == null ? 0 : byMsgId.size();
            }
        }

        boolean hasSession(String ownerSessionId) {
            return sessions.containsKey(ownerSessionId);
        }

        private static boolean matchesAnyPrefix(String path, Set<String> prefixes) {
            for (String prefix : prefixes) {
                if (path.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 指纹公式逐字节对齐 CC 2.1.334 (exe=353,893,200):
         * {@code sha256(JSON.stringify([from, timestamp, text, summary??null, color??null, from_plugin??null]))}
         */
        private static String computeDigest(TeammateMessage m) {
            ArrayNode tuple = JSON.createArrayNode();
            addStringOrNull(tuple, m.from());
            addStringOrNull(tuple, m.timestamp());
            addStringOrNull(tuple, m.text());
            addStringOrNull(tuple, m.summary());
            addStringOrNull(tuple, m.color());
            addStringOrNull(tuple, m.fromPlugin());
            try {
                byte[] payload = JSON.writeValueAsBytes(tuple);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] hash = md.digest(payload);
                char[] hex = new char[hash.length * 2];
                for (int i = 0; i < hash.length; i++) {
                    int v = hash[i] & 0xFF;
                    hex[i * 2] = HEX_CHARS[v >>> 4];
                    hex[i * 2 + 1] = HEX_CHARS[v & 0x0F];
                }
                return new String(hex);
            } catch (IOException | NoSuchAlgorithmException e) {
                throw new IllegalStateException("计算 mailbox ledger 指纹失败", e);
            }
        }

        private static void addStringOrNull(ArrayNode arr, String value) {
            if (value == null) {
                arr.addNull();
            } else {
                arr.add(value);
            }
        }

        private static final class SessionLedger {
            final Map<String, LinkedHashMap<String, String>> entriesByPath = new HashMap<>();
            final Set<String> retainedPaths = new HashSet<>();
        }
    }

    // ════════════════════════════════════════════════════════════════════════
    // 协议字段层 P1-P9 · 对齐 CC teammateMailbox.ts:394-1095
    //
    // 结构化消息作为 TeammateMessage.text 的 JSON 文本承载，经 mailbox 在 leader 与
    // teammate 间跨进程传递。字段命名规则（grep 自验 CC 源码）：
    //   - permission_request / permission_response 用 snake_case（对齐 SDK can_use_tool）；
    //   - 其余消息用 camelCase（CC 类型定义直接 camelCase）。
    // 本层提供 typed record + create* 构造器 + is* 解析器 + isStructuredProtocolMessage
    // 路由判定（useInboxPoller 消费侧据此分流，attachments.ts 不得先行吞掉）。
    // ════════════════════════════════════════════════════════════════════════

    /**
     * 紧凑 JSON 序列化 · 对齐 CC {@code jsonStringify(v)}（无缩进）。
     * create* 构造出的 record 经此序列化为 TeammateMessage.text。
     */
    public static String toCompactJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            // 纯内存对象序列化，不可达（保留签名）
            throw new IllegalStateException("协议消息 JSON 序列化失败", e);
        }
    }

    // ── P-8 idle_notification ────────────────────────────────────────────────

    /**
     * Idle 通知消息 · 对齐 CC teammateMailbox.ts:394-405 IdleNotificationMessage。
     * worker 经 Stop hook 转 idle 时通知 leader（inProcessRunner.ts:569-589）。
     *
     * @param type           CC original: type (teammateMailbox.ts:395) — 恒 'idle_notification'
     * @param from           CC original: from (:396) — 发送方 agent 名
     * @param timestamp      CC original: timestamp (:397) — ISO-8601
     * @param idleReason     CC original: idleReason (:399) — 'available'|'interrupted'|'failed'
     * @param summary        CC original: summary (:401) — 本轮最后 DM 摘要
     * @param completedTaskId CC original: completedTaskId (:402) — 完成任务 ID
     * @param completedStatus CC original: completedStatus (:403) — 'resolved'|'blocked'|'failed'
     * @param failureReason  CC original: failureReason (:404) — 失败原因
     * @param result         [批单 D5] CC 2.1.334 Yto/qXn result — 本轮产出结果（旧 JSON 无该字段时为 null）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IdleNotificationMessage(String type, String from, String timestamp,
                                          String idleReason, String summary, String completedTaskId,
                                          String completedStatus, String failureReason,
                                          String result) {
    }

    /**
     * 构造 idle 通知消息 · 对齐 CC teammateMailbox.ts:410-430 createIdleNotification。
     * timestamp 取当前 ISO-8601；可选字段 null 省略键（JSON.stringify 省略 undefined）。
     */
    public static IdleNotificationMessage createIdleNotification(String agentId, String idleReason,
            String summary, String completedTaskId, String completedStatus, String failureReason) {
        return createIdleNotification(agentId, idleReason, summary, completedTaskId,
            completedStatus, failureReason, null);
    }

    /**
     * [批单 D5] 构造含 result 的 idle 通知消息 · 对齐 CC 2.1.334 Yto/qXn。
     */
    public static IdleNotificationMessage createIdleNotification(String agentId, String idleReason,
            String summary, String completedTaskId, String completedStatus, String failureReason,
            String result) {
        return new IdleNotificationMessage("idle_notification", agentId, isoNow(),
            idleReason, summary, completedTaskId, completedStatus, failureReason, result);
    }

    /** 解析消息文本是否为 idle 通知 · 对齐 CC teammateMailbox.ts:435-447 isIdleNotification。 */
    public static IdleNotificationMessage isIdleNotification(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "idle_notification".equals(p.path("type").asText())) {
                return new IdleNotificationMessage(
                    p.path("type").asText(),
                    textOrNull(p, "from"),
                    textOrNull(p, "timestamp"),
                    textOrNull(p, "idleReason"),
                    textOrNull(p, "summary"),
                    textOrNull(p, "completedTaskId"),
                    textOrNull(p, "completedStatus"),
                    textOrNull(p, "failureReason"),
                    textOrNull(p, "result"));
            }
        } catch (Exception e) {
            // 非 JSON / 非 idle_notification → null（CC :443-446 catch）
        }
        return null;
    }

    // ── P-7 permission_request / permission_response（snake_case）──────────────

    /**
     * 权限请求消息（worker → leader）· 对齐 CC teammateMailbox.ts:453-462 PermissionRequestMessage。
     * 字段名对齐 SDK can_use_tool（snake_case）。
     *
     * @param type                  CC original: type (:454) — 恒 'permission_request'
     * @param requestId             CC original: request_id (:455)
     * @param agentId               CC original: agent_id (:456) — worker agent 名
     * @param toolName              CC original: tool_name (:457)
     * @param toolUseId             CC original: tool_use_id (:458)
     * @param description           CC original: description (:459)
     * @param input                 CC original: input (:460) — 序列化 tool input
     * @param permissionSuggestions CC original: permission_suggestions (:461)
     */
    public record PermissionRequestMessage(
            @JsonProperty("type") String type,
            @JsonProperty("request_id") String requestId,
            @JsonProperty("agent_id") String agentId,
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("tool_use_id") String toolUseId,
            @JsonProperty("description") String description,
            @JsonProperty("input") Map<String, Object> input,
            @JsonProperty("permission_suggestions") List<Object> permissionSuggestions) {
    }

    /**
     * 权限响应成功负载 · 对齐 CC teammateMailbox.ts:470-477 response 字段。
     *
     * @param updatedInput     CC original: updated_input (:476)
     * @param permissionUpdates CC original: permission_updates (:477)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PermissionResponsePayload(
            @JsonProperty("updated_input") Map<String, Object> updatedInput,
            @JsonProperty("permission_updates") List<Object> permissionUpdates) {
    }

    /**
     * 权限响应消息（leader → worker）· 对齐 CC teammateMailbox.ts:468-483 PermissionResponseMessage
     * （ControlResponseSchema / ControlErrorResponseSchema 形状的并集）。
     *
     * @param type      CC original: type (:470/:479) — 恒 'permission_response'
     * @param requestId CC original: request_id (:471/:480)
     * @param subtype   CC original: subtype (:472/:481) — 'success' | 'error'
     * @param error     CC original: error (:482) — subtype=error 时的拒绝原因
     * @param response  CC original: response (:473-477) — subtype=success 时的负载
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PermissionResponseMessage(
            @JsonProperty("type") String type,
            @JsonProperty("request_id") String requestId,
            @JsonProperty("subtype") String subtype,
            @JsonProperty("error") String error,
            @JsonProperty("response") PermissionResponsePayload response) {
    }

    /** 构造权限请求消息 · 对齐 CC teammateMailbox.ts:488-507 createPermissionRequestMessage。 */
    public static PermissionRequestMessage createPermissionRequestMessage(String requestId, String agentId,
            String toolName, String toolUseId, String description, Map<String, Object> input,
            List<Object> permissionSuggestions) {
        return new PermissionRequestMessage("permission_request", requestId, agentId, toolName,
            toolUseId, description, input, permissionSuggestions == null ? List.of() : permissionSuggestions);
    }

    /** 构造权限响应消息 · 对齐 CC teammateMailbox.ts:512-536 createPermissionResponseMessage。 */
    public static PermissionResponseMessage createPermissionResponseMessage(String requestId, String subtype,
            String error, Map<String, Object> updatedInput, List<Object> permissionUpdates) {
        if ("error".equals(subtype)) {
            return new PermissionResponseMessage("permission_response", requestId, "error",
                error == null ? "Permission denied" : error, null);
        }
        return new PermissionResponseMessage("permission_response", requestId, "success", null,
            new PermissionResponsePayload(updatedInput, permissionUpdates));
    }

    /** 解析权限请求消息 · 对齐 CC teammateMailbox.ts:541-553 isPermissionRequest。 */
    public static PermissionRequestMessage isPermissionRequest(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "permission_request".equals(p.path("type").asText())) {
                return new PermissionRequestMessage(
                    p.path("type").asText(),
                    textOrNull(p, "request_id"),
                    textOrNull(p, "agent_id"),
                    textOrNull(p, "tool_name"),
                    textOrNull(p, "tool_use_id"),
                    textOrNull(p, "description"),
                    mapOrNull(p, "input"),
                    listOrNull(p, "permission_suggestions"));
            }
        } catch (Exception e) {
            // 非 JSON / 非 permission_request → null
        }
        return null;
    }

    /** 解析权限响应消息 · 对齐 CC teammateMailbox.ts:558-570 isPermissionResponse。 */
    public static PermissionResponseMessage isPermissionResponse(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "permission_response".equals(p.path("type").asText())) {
                JsonNode resp = p.path("response");
                PermissionResponsePayload payload = resp.isObject()
                    ? new PermissionResponsePayload(mapOrNull(resp, "updated_input"), listOrNull(resp, "permission_updates"))
                    : null;
                return new PermissionResponseMessage(
                    p.path("type").asText(),
                    textOrNull(p, "request_id"),
                    textOrNull(p, "subtype"),
                    textOrNull(p, "error"),
                    payload);
            }
        } catch (Exception e) {
            // 非 JSON / 非 permission_response → null
        }
        return null;
    }

    // ── P-1 / P-2 sandbox_permission_request / response ───────────────────────

    /** Sandbox 主机模式 · 对齐 CC teammateMailbox.ts:587-589 hostPattern。 */
    public record SandboxHostPattern(String host) {
    }

    /**
     * Sandbox 权限请求消息（worker → leader）· 对齐 CC teammateMailbox.ts:576-592。
     * sandbox 运行时检测到非允许 host 的网络访问时触发。
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SandboxPermissionRequestMessage(String type, String requestId, String workerId,
            String workerName, String workerColor, SandboxHostPattern hostPattern, long createdAt) {
    }

    /** Sandbox 权限响应消息（leader → worker）· 对齐 CC teammateMailbox.ts:597-607。 */
    public record SandboxPermissionResponseMessage(String type, String requestId, String host,
            boolean allow, String timestamp) {
    }

    /** 构造 sandbox 权限请求 · 对齐 CC teammateMailbox.ts:612-628（createdAt=Date.now()）。 */
    public static SandboxPermissionRequestMessage createSandboxPermissionRequestMessage(String requestId,
            String workerId, String workerName, String workerColor, String host) {
        return new SandboxPermissionRequestMessage("sandbox_permission_request", requestId, workerId,
            workerName, workerColor, new SandboxHostPattern(host), System.currentTimeMillis());
    }

    /** 构造 sandbox 权限响应 · 对齐 CC teammateMailbox.ts:633-645（timestamp=new Date().toISOString()）。 */
    public static SandboxPermissionResponseMessage createSandboxPermissionResponseMessage(String requestId,
            String host, boolean allow) {
        return new SandboxPermissionResponseMessage("sandbox_permission_response", requestId, host, allow, isoNow());
    }

    /** 解析 sandbox 权限请求 · 对齐 CC teammateMailbox.ts:650-662。 */
    public static SandboxPermissionRequestMessage isSandboxPermissionRequest(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "sandbox_permission_request".equals(p.path("type").asText())) {
                JsonNode hp = p.path("hostPattern");
                return new SandboxPermissionRequestMessage(
                    p.path("type").asText(),
                    textOrNull(p, "requestId"),
                    textOrNull(p, "workerId"),
                    textOrNull(p, "workerName"),
                    textOrNull(p, "workerColor"),
                    new SandboxHostPattern(hp.isObject() ? textOrNull(hp, "host") : null),
                    p.path("createdAt").asLong());
            }
        } catch (Exception e) {
            // 非 JSON / 非 sandbox_permission_request → null
        }
        return null;
    }

    /** 解析 sandbox 权限响应 · 对齐 CC teammateMailbox.ts:667-679。 */
    public static SandboxPermissionResponseMessage isSandboxPermissionResponse(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "sandbox_permission_response".equals(p.path("type").asText())) {
                return new SandboxPermissionResponseMessage(
                    p.path("type").asText(),
                    textOrNull(p, "requestId"),
                    textOrNull(p, "host"),
                    p.path("allow").asBoolean(),
                    textOrNull(p, "timestamp"));
            }
        } catch (Exception e) {
            // 非 JSON / 非 sandbox_permission_response → null
        }
        return null;
    }

    // ── P-3 / P-4 plan_approval_request / response ────────────────────────────

    /** 计划审批请求消息（teammate → leader）· 对齐 CC teammateMailbox.ts:684-697。 */
    public record PlanApprovalRequestMessage(String type, String from, String timestamp,
            String planFilePath, String planContent, String requestId) {
    }

    /** 计划审批响应消息（leader → teammate）· 对齐 CC teammateMailbox.ts:702-715（含单源 planDigest）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanApprovalResponseMessage(String type, String requestId, boolean approved,
            String feedback, String timestamp, String permissionMode, String planDigest) {
    }

    /** [Fix-Plan] 计算计划正文 UTF-8 SHA-256 小写 hex 摘要 · 对齐 CC {@code NHo}（exe=360432874）。 */
    public static String planDigestSha256(String planContent) {
        if (planContent == null) {
            return null;
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(planContent.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 解析计划审批请求 · 对齐 CC teammateMailbox.ts:885-897。 */
    public static PlanApprovalRequestMessage isPlanApprovalRequest(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "plan_approval_request".equals(p.path("type").asText())) {
                // 对齐 CC PlanApprovalRequestMessageSchema.safeParse（teammateMailbox.ts:684-693）：
                // from/timestamp/planFilePath/planContent/requestId 全为 z.string() 必填，
                // 缺任一字段 → safeParse 失败 → null（Java 端 textOrNull 返回 null 即拒绝）。
                String from = textOrNull(p, "from");
                String timestamp = textOrNull(p, "timestamp");
                String planFilePath = textOrNull(p, "planFilePath");
                String planContent = textOrNull(p, "planContent");
                String requestId = textOrNull(p, "requestId");
                if (from == null || timestamp == null || planFilePath == null
                        || planContent == null || requestId == null) {
                    return null;
                }
                return new PlanApprovalRequestMessage(
                    p.path("type").asText(), from, timestamp, planFilePath, planContent, requestId);
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    /** 解析计划审批响应 · 对齐 CC teammateMailbox.ts:936-948。 */
    public static PlanApprovalResponseMessage isPlanApprovalResponse(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "plan_approval_response".equals(p.path("type").asText())) {
                // 对齐 CC PlanApprovalResponseMessageSchema.safeParse（teammateMailbox.ts:702-711）：
                // requestId/timestamp 为 z.string() 必填，approved 为 z.boolean() 必填；
                // feedback 可选，permissionMode 为 PermissionModeSchema().optional()（可选枚举，非法 → null）。
                String requestId = textOrNull(p, "requestId");
                JsonNode approvedNode = p.get("approved");
                String timestamp = textOrNull(p, "timestamp");
                if (requestId == null || timestamp == null
                        || approvedNode == null || !approvedNode.isBoolean()) {
                    return null;
                }
                String permissionMode = textOrNull(p, "permissionMode");
                if (permissionMode != null && !isLegalPermissionMode(permissionMode)) {
                    return null;
                }
                return new PlanApprovalResponseMessage(
                    p.path("type").asText(), requestId, approvedNode.asBoolean(),
                    textOrNull(p, "feedback"), timestamp, permissionMode, textOrNull(p, "planDigest"));
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    // ── shutdown_request / shutdown_approved / shutdown_rejected（P-5）──────────

    /** shutdown 请求消息（leader → teammate）· 对齐 CC teammateMailbox.ts:720-732。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ShutdownRequestMessage(String type, String requestId, String from,
            String reason, String timestamp) {
    }

    /** shutdown 批准消息（teammate → leader）· 对齐 CC teammateMailbox.ts:737-750。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ShutdownApprovedMessage(String type, String requestId, String from,
            String timestamp, String paneId, String backendType) {
    }

    /** shutdown 拒绝消息（teammate → leader）· 对齐 CC teammateMailbox.ts:755-767。 */
    public record ShutdownRejectedMessage(String type, String requestId, String from,
            String reason, String timestamp) {
    }

    /** 构造 shutdown 请求 · 对齐 CC teammateMailbox.ts:772-784。 */
    public static ShutdownRequestMessage createShutdownRequestMessage(String requestId, String from, String reason) {
        return new ShutdownRequestMessage("shutdown_request", requestId, from, reason, isoNow());
    }

    /** 构造 shutdown 批准 · 对齐 CC teammateMailbox.ts:789-803。 */
    public static ShutdownApprovedMessage createShutdownApprovedMessage(String requestId, String from,
            String paneId, String backendType) {
        return new ShutdownApprovedMessage("shutdown_approved", requestId, from, isoNow(), paneId, backendType);
    }

    /** 构造 shutdown 拒绝 · 对齐 CC teammateMailbox.ts:808-820。 */
    public static ShutdownRejectedMessage createShutdownRejectedMessage(String requestId, String from, String reason) {
        return new ShutdownRejectedMessage("shutdown_rejected", requestId, from, reason, isoNow());
    }

    /** 解析 shutdown 请求 · 对齐 CC teammateMailbox.ts:868-880。 */
    public static ShutdownRequestMessage isShutdownRequest(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "shutdown_request".equals(p.path("type").asText())) {
                // 对齐 CC ShutdownRequestMessageSchema.safeParse（teammateMailbox.ts:720-728）：
                // requestId/from/timestamp 必填，reason 可选（z.string().optional()）。
                String requestId = textOrNull(p, "requestId");
                String from = textOrNull(p, "from");
                String timestamp = textOrNull(p, "timestamp");
                if (requestId == null || from == null || timestamp == null) {
                    return null;
                }
                return new ShutdownRequestMessage(
                    p.path("type").asText(), requestId, from, textOrNull(p, "reason"), timestamp);
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    /** 解析 shutdown 批准 · 对齐 CC teammateMailbox.ts:902-914。 */
    public static ShutdownApprovedMessage isShutdownApproved(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "shutdown_approved".equals(p.path("type").asText())) {
                // 对齐 CC ShutdownApprovedMessageSchema.safeParse（teammateMailbox.ts:737-746）：
                // requestId/from/timestamp 必填，paneId/backendType 可选。
                String requestId = textOrNull(p, "requestId");
                String from = textOrNull(p, "from");
                String timestamp = textOrNull(p, "timestamp");
                if (requestId == null || from == null || timestamp == null) {
                    return null;
                }
                return new ShutdownApprovedMessage(
                    p.path("type").asText(), requestId, from, timestamp,
                    textOrNull(p, "paneId"), textOrNull(p, "backendType"));
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    /** 解析 shutdown 拒绝 · 对齐 CC teammateMailbox.ts:919-931。 */
    public static ShutdownRejectedMessage isShutdownRejected(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "shutdown_rejected".equals(p.path("type").asText())) {
                // 对齐 CC ShutdownRejectedMessageSchema.safeParse（teammateMailbox.ts:755-763）：
                // requestId/from/reason/timestamp 全为 z.string() 必填。
                String requestId = textOrNull(p, "requestId");
                String from = textOrNull(p, "from");
                String reason = textOrNull(p, "reason");
                String timestamp = textOrNull(p, "timestamp");
                if (requestId == null || from == null || reason == null || timestamp == null) {
                    return null;
                }
                return new ShutdownRejectedMessage(
                    p.path("type").asText(), requestId, from, reason, timestamp);
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    // ── P-6 mode_set_request ─────────────────────────────────────────────────

    /** mode 设置请求消息（leader → teammate）· 对齐 CC teammateMailbox.ts:1019-1029。 */
    public record ModeSetRequestMessage(String type, String mode, String from) {
    }

    /** 构造 mode 设置请求 · 对齐 CC teammateMailbox.ts:1034-1043。 */
    public static ModeSetRequestMessage createModeSetRequestMessage(String mode, String from) {
        return new ModeSetRequestMessage("mode_set_request", mode, from);
    }

    /** 解析 mode 设置请求 · 对齐 CC teammateMailbox.ts:1048-1062。 */
    public static ModeSetRequestMessage isModeSetRequest(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "mode_set_request".equals(p.path("type").asText())) {
                // 对齐 CC ModeSetRequestMessageSchema.safeParse（teammateMailbox.ts:1019-1025）：
                // mode 为 PermissionModeSchema() 枚举（coreSchemas.ts:337-348 五值），
                // from 为 z.string() 必填；mode 非法/缺失、from 缺失 → safeParse 失败 → null。
                String mode = textOrNull(p, "mode");
                String from = textOrNull(p, "from");
                if (mode == null || from == null || !isLegalPermissionMode(mode)) {
                    return null;
                }
                return new ModeSetRequestMessage(p.path("type").asText(), mode, from);
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    // ── team_permission_update ────────────────────────────────────────────────

    /** team 权限规则 · 对齐 CC teammateMailbox.ts:985-990 rules 元素。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TeamPermissionRule(String toolName, String ruleContent) {
    }

    /** team 权限更新负载 · 对齐 CC teammateMailbox.ts:984-991 permissionUpdate。 */
    public record TeamPermissionUpdate(String type, List<TeamPermissionRule> rules,
            String behavior, String destination) {
    }

    /** team 权限更新消息（leader → teammates 广播）· 对齐 CC teammateMailbox.ts:983-996。 */
    public record TeamPermissionUpdateMessage(String type, TeamPermissionUpdate permissionUpdate,
            String directoryPath, String toolName) {
    }

    /** 解析 team 权限更新消息 · 对齐 CC teammateMailbox.ts:1001-1013。 */
    public static TeamPermissionUpdateMessage isTeamPermissionUpdate(String messageText) {
        if (messageText == null) {
            return null;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p != null && p.isObject() && "team_permission_update".equals(p.path("type").asText())) {
                JsonNode pu = p.path("permissionUpdate");
                TeamPermissionUpdate update = pu.isObject()
                    ? new TeamPermissionUpdate(
                        textOrNull(pu, "type"),
                        ruleList(pu),
                        textOrNull(pu, "behavior"),
                        textOrNull(pu, "destination"))
                    : null;
                return new TeamPermissionUpdateMessage(
                    p.path("type").asText(),
                    update,
                    textOrNull(p, "directoryPath"),
                    textOrNull(p, "toolName"));
            }
        } catch (Exception e) {
            // 非 JSON → null
        }
        return null;
    }

    // ── P-9 isStructuredProtocolMessage ──────────────────────────────────────

    /**
     * 判定消息文本是否为「结构化协议消息」· 对齐 CC teammateMailbox.ts:1073-1095。
     *
     * <p>这些 type 在 useInboxPoller 有专门 handler 路由到 workerPermissions /
     * workerSandboxPermissions 等队列；若 getTeammateMailboxAttachments 先行消费会把它们
     * 当作原始 LLM 上下文打包成 attachment，导致永远到不了对应 handler。
     * <p>CC 精确 10 种 type（grep 自验 :1080-1091）：permission_request / permission_response /
     * sandbox_permission_request / sandbox_permission_response / shutdown_request /
     * shutdown_approved / team_permission_update / mode_set_request / plan_approval_request /
     * plan_approval_response。注意 <b>不含</b> shutdown_rejected / idle_notification / task_assignment
     * （前两者由 leader 消费为原始内容，task_assignment 另有 isTaskAssignment 处理）。
     */
    public static boolean isStructuredProtocolMessage(String messageText) {
        if (messageText == null) {
            return false;
        }
        try {
            JsonNode p = JSON.readTree(messageText);
            if (p == null || !p.isObject() || !p.has("type")) {
                return false;
            }
            String type = p.path("type").asText();
            return "permission_request".equals(type)
                || "permission_response".equals(type)
                || "sandbox_permission_request".equals(type)
                || "sandbox_permission_response".equals(type)
                || "shutdown_request".equals(type)
                || "shutdown_response".equals(type)
                || "shutdown_approved".equals(type)
                || "team_permission_update".equals(type)
                || "mode_set_request".equals(type)
                || "plan_approval_request".equals(type)
                || "plan_approval_response".equals(type);
        } catch (Exception e) {
            return false;
        }
    }

    // ── 解析辅助 ──────────────────────────────────────────────────────────────

    /** 读取对象字段为 Map（缺省/null/非对象 → null）。 */
    private static Map<String, Object> mapOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isObject()) {
            return null;
        }
        return JSON.convertValue(value, new TypeReference<Map<String, Object>>() {});
    }

    /** 读取数组字段为 List（缺省/null/非数组 → null）。 */
    private static List<Object> listOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isArray()) {
            return null;
        }
        return JSON.convertValue(value, new TypeReference<List<Object>>() {});
    }

    /** CC PermissionModeSchema 合法枚举值（含 auto，具体是否允许交消费侧 le() 降级；保留非法值拒析）。 */
    private static final Set<String> LEGAL_PERMISSION_MODES = Set.of(
        "default", "acceptEdits", "bypassPermissions", "plan", "dontAsk", "auto");

    /** mode 是否为 CC PermissionModeSchema 合法枚举值。 */
    private static boolean isLegalPermissionMode(String mode) {
        return LEGAL_PERMISSION_MODES.contains(mode);
    }

    /** 解析 permissionUpdate.rules 数组（CC teammateMailbox.ts:986-990）。 */
    private static List<TeamPermissionRule> ruleList(JsonNode permissionUpdate) {
        JsonNode rules = permissionUpdate.get("rules");
        if (rules == null || !rules.isArray()) {
            return List.of();
        }
        List<TeamPermissionRule> result = new ArrayList<>();
        for (JsonNode r : rules) {
            result.add(new TeamPermissionRule(textOrNull(r, "toolName"), textOrNull(r, "ruleContent")));
        }
        return result;
    }

}
