package com.nexusai.application.agent.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.tasks.TaskLock;
import com.nexusai.common.SessionKeys;
import com.nexusai.infra.util.AtomicFileWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Team Helpers · 对齐 CC utils/swarm/teamHelpers.ts (683 行) 的 team 文件持久化载体.
 *
 * <p>W8-03 重构（DEL-31/32）：TeamCreateTool/TeamDeleteTool 从内存 TeamMessageBus 改投本类
 * （文件型 team 配置），team 目录路径对齐 CC：
 * <pre>{@code getTeamDir(teamName) = join(getTeamsDir(), sanitizeName(teamName))}（teamHelpers.ts:58-60）</pre>
 * {@code config.json} 位于 {@code {configHome}/teams/{sanitizedTeam}/config.json}（:66-68 getTeamFilePath），
 * 与 {@link TeammateMailbox} 的 inbox 目录（同 base 的 {@code {team}/inboxes/}）同根 ——
 * CC 中 team 配置文件与 mailbox 收件箱天然同目录（swarm 跨进程互认），旧版
 * {@code .nexusai/teams} 相对路径为教学版偏离，已删。
 *
 * <p>实现要点（grep 自验 CC teamHelpers.ts，不信注释）：
 * <ul>
 *   <li>{@link #readConfig} 文件缺失返回 {@code null}（对齐 CC readTeamFile :73-80 ENOENT → null）；</li>
 *   <li>{@link #deleteTeam} 递归删除 team 目录（对齐 CC cleanupTeamDirectories，含 config.json + inboxes/）；</li>
 *   <li>成员枚举经 {@code config.json members} 数组（{@link #listMemberNames}）· 供 SendMessage 名册校验 /
 *       ListAgents 使用；CC 广播（handleBroadcast）已于 2026-11-20 删除（to:"*" 硬拒）。</li>
 * </ul>
 *
 * <p>静态工具类风格同 {@link TeammateMailbox}（CC teamHelpers.ts 为模块级函数、无实例状态）；
 * 保留 {@link Component} 注册供工具注入。
 */
@Component
public class TeamHelpers {

    private static final Logger log = LoggerFactory.getLogger(TeamHelpers.class);

    private static final String CONFIG_FILE = "config.json";

    /** CC 2.1.334 dKr (exe=354,624,154): 目录清理最大尝试次数 Z=3。 */
    public static final int DELETE_MAX_ATTEMPTS = 3;

    /** 单项删除函数接口（供单测注入首删失败/次删成功，生产恒为 Files::deleteIfExists）。 */
    @FunctionalInterface
    public interface PathDeleter {
        boolean delete(Path path) throws IOException;
    }

    /** 重试退避毫秒（测试可设为 0ms 避免等待；生产默认 25ms 短暂退避）。 */
    private volatile long deleteRetryBackoffMs = 25L;

    /** 可替换单项删除器（实例字段，非 static；生产默认 Files::deleteIfExists）。 */
    private volatile PathDeleter entryDeleter = Files::deleteIfExists;

    /** 测试缝：配置重试退避毫秒。 */
    public void setDeleteRetryBackoffMs(long backoffMs) {
        this.deleteRetryBackoffMs = Math.max(0L, backoffMs);
    }

    /** 测试缝：替换单项删除器（null 恢复默认 Files::deleteIfExists）。 */
    public void setEntryDeleterForTest(PathDeleter deleter) {
        this.entryDeleter = deleter != null ? deleter : Files::deleteIfExists;
    }

    /**
     * [A3] 会话内创建的 team 集合（会话级桶）· 对齐 CC teamHelpers.ts:560-562
     * registerTeamForSessionCleanup 背后的 bootstrap/state.ts:149 {@code STATE.sessionCreatedTeams} Set。
     *
     * <p><b>[A3] 会话级化（Batch1 finding R2-2 警示）</b>：CC 为单会话（每会话独立进程、进程退出清自身
     * teams），Java 常驻 JVM 多会话必须按 sessionId 分桶——进程级 Set 会让会话 A 创建的 team 被会话 B
     * 误删/误防删（multi-session-vs-cc-single-session 铁律）。[session-id-short] 键 = short 直键
     * （写入侧 TeamCreateTool 与清理侧 SessionService.delete 同键）。<b>勿按旧进程级 Set 返工</b>：
     * cleanupSessionTeams(sessionId) 只 remove 本会话桶，不得清全局。
     */
    private static final Map<String, Set<String>> sessionCreatedTeams = new ConcurrentHashMap<>();

    /**
     * [team-panel-backend-bugfix2] 会话级 team_context 同步 · config.members（单权限源）→
     * sessions.team_context.teammates（对齐 CC spawnMultiAgent.ts:974-982 spawn 时并入 teammates）。
     * 可选注入（required=false）：未注入（测试/手动直构）→ {@link #syncTeamContextTeammates} 静默跳过。
     */
    // [fix-circular-team-deps] @Lazy 打破 TeamHelpers↔SessionService 循环依赖
    //   （SessionService.teamHelpers:65 删会话清理 team ↔ 本字段 teamContext 同步）——对齐
    //   ToolRegistrationConfig:592 @Lazy 先例；bean 装配期不解析，首次 syncTeamContextTeammates
    //   才经代理取真实 bean，无语义改变（Spring Boot 默认禁用循环依赖 → 不加则启动失败）。
    @Lazy
    @Autowired(required = false)
    private com.nexusai.domain.session.SessionService sessionService;

    /** 测试/接线用 setter（sessionService · team_context.teammates 同步）· 对齐 setTeamHelpers 模式。 */
    public void setSessionService(com.nexusai.domain.session.SessionService sessionService) {
        this.sessionService = sessionService;
    }

    /** team 目录 · 对齐 CC teamHelpers.ts:58-60 getTeamDir（[IMP-G] G26① XT-01：改用 sanitizeName
     * 对齐 CC teamHelpers.ts:115-117 {@code join(getTeamsDir(), sanitizeName(teamName))}）。
     * 旧 TaskService.sanitizePathComponent 保留 `_`/`-` 且不转小写 → 跨进程互认断链。 */
    public Path teamDir(String teamName) {
        String safeTeam = sanitizeName(teamName);
        return TeammateMailbox.getTeamsDir().resolve(safeTeam);
    }

    /** team 配置文件路径 · 对齐 CC teamHelpers.ts:66-68 getTeamFilePath。 */
    public Path configPath(String teamName) {
        return teamDir(teamName).resolve(CONFIG_FILE);
    }

    /** team 是否存在（config.json 存在）。 */
    public boolean teamExists(String teamName) {
        return Files.exists(configPath(teamName));
    }

    /**
     * 读取 team 配置文件 · 对齐 CC teamHelpers.ts:73-80 readTeamFile：
     * ENOENT → null（不抛）。
     */
    public String readConfig(String teamName) {
        Path config = configPath(teamName);
        try {
            return Files.readString(config);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException("读取 team 配置文件失败: " + config, e);
        }
    }

    /**
     * 读取 team 配置中的 lead agent ID · 对齐 CC {@code TeamFile.leadAgentId}（teamHelpers.ts:68，
     * camelCase）。CC TeamCreateTool.ts:161 以 {@code leadAgentId} 写入 config.json；工具输出
     * {@code lead_agent_id}（snake_case，TeamCreateTool.ts:55 Output 类型）是 LLM 返回契约，非
     * config.json 落盘字段。
     *
     * <p><b>WHY (GAP-R2)</b>：SendMessageTool 的 isTeamLead 守卫（CC teammate.ts:171-198）依赖
     * {@code teamContext.leadAgentId}。config 缺失 / 无该键 / 解析失败 → {@code null}（不抛，
     * 对齐 {@link #readConfig} ENOENT → null 容错）。
     *
     * @param teamName 目标 team
     * @return lead agent ID（e.g. {@code "lead@my-team"}），无则 null
     */
    public String leadAgentId(String teamName) {
        String config = readConfig(teamName);
        if (config == null) {
            return null;
        }
        try {
            JsonNode root = new ObjectMapper().readTree(config);
            if (root == null || !root.isObject()) {
                return null;
            }
            String lead = root.path("leadAgentId").asText(null);
            return lead == null || lead.isBlank() ? null : lead;
        } catch (Exception e) {
            log.warn("[TeamHelpers] leadAgentId 解析 config.json 失败 team={}: {}", teamName, e.getMessage());
            return null;
        }
    }

    /**
     * 读取 team 配置中的 lead session ID · 对齐 CC {@code TeamFile.leadSessionId}（teamHelpers.ts:68，
     * camelCase）。CC TeamCreateTool.ts:162 以 {@code getSessionId()}（leadSessionId）写入 config.json；
     * STOMP 按 lead 会话推送（方案 3）经本方法反查 topic 锚点。
     *
     * <p><b>WHY (stomp-lead-session)</b>：SendMessageTool / TeamStatusPublisher 推送目标由全局
     * {@code /topic/teams/{name}/} 改为会话级 {@code /topic/sessions/{leadSessionId}/team-...}，
     * 前端只订阅创建者会话。config 缺失 / 无该键 / 解析失败 → {@code null}（不抛，对齐
     * {@link #readConfig} ENOENT → null 容错）。
     *
     * @param teamName 目标 team
     * @return config.leadSessionId（字符串），无则 null
     */
    public String leadSessionId(String teamName) {
        String config = readConfig(teamName);
        if (config == null) {
            return null;
        }
        try {
            JsonNode root = new ObjectMapper().readTree(config);
            if (root == null || !root.isObject()) {
                return null;
            }
            String lead = root.path("leadSessionId").asText(null);
            return lead == null || lead.isBlank() ? null : lead;
        } catch (Exception e) {
            log.warn("[TeamHelpers] leadSessionId 解析 config.json 失败 team={}: {}", teamName, e.getMessage());
            return null;
        }
    }

    /**
     * 写入 team 配置文件 · 对齐 CC writeTeamFileAsync（mkdirs + 写 config.json）。
     *
     * <p><b>原子发布</b>：落盘经 {@link AtomicFileWriter#writeUtf8}（同目录 temp + fsync +
     * 替换前字节数校验 + {@code ATOMIC_MOVE + REPLACE_EXISTING}），读者只会看到旧完整版或新
     * 完整版，不会看到 truncate 直写产生的空/半截 JSON。失败（IO/移动重试耗尽）→ 原目标字节
     * 不变、temp 已清理，并抛 {@link UncheckedIOException}（可感知，不静默）。
     *
     * <p>⛔ 本方法仍**不取** {@code withConfigLock}（同 JVM 重复锁定会 OverlappingFileLockException）；
     * 锁只加在调用方读-改-写临界区的外层。锁目标是与本文件同名的 {@code .lock} 兄弟文件，
     * 与原子 rename 不冲突。
     */
    public void writeConfig(String teamName, String json) {
        Path config = configPath(teamName);
        try {
            Files.createDirectories(config.getParent());
            AtomicFileWriter.writeUtf8(config, Objects.requireNonNull(json, "json"));
        } catch (IOException e) {
            throw new UncheckedIOException("写入 team 配置文件失败: " + config, e);
        }
    }

    /**
     * 加锁执行 config.json 的**读-改-写**临界区 · 照抄本仓 teammate inbox 已有的锁做法
     * （{@code TeammateMailbox.writeToMailbox} → {@code TaskLock.withFileLockAndReturn}，
     * 锁文件 = 目标文件同名 {@code .lock} 兄弟文件）。
     *
     * <p><b>[team-disband-race] 为什么必须有锁（file:line 判据）</b>：{@link #setMemberActive} /
     * {@link #setMemberMode} / {@link #appendTeamMember} 等都是
     * {@code readConfigNode → 改内存 JsonNode → writeConfig(root.toString())} 的读-改-写。
     * 写回的是**整份 root 快照**，而写者是多条**并发线程**（每个 teammate 一个 {@code
     * AutonomousAgentLoop} 线程：turn 开始置 true、轮末 idle 置 false；spawn 线程 append 成员）。
     * 无锁时两个成员各自的 false 都基于同一份旧快照回写 ⇒ 后写者把先写者的字段**整个覆盖回 true**
     * （lost update），该成员永远无法变 idle。
     *
     * <p><b>粒度选择：文件级（锁整个 config.json）而非成员级</b> —— 因为写回单位是**整份
     * root**（{@code root.toString()}），成员级锁无法阻止「另一个成员基于旧快照回写整份文档」
     * 覆盖掉本次更新；而 {@code members} 数组的增删（appendTeamMember / removeMember*）本身
     * 就是文档级操作。故粒度必须覆盖「读-改-写整份文档」这一临界区，与 inbox 锁同为文件级
     * （{@code {config.json}.lock}）。
     *
     * <p><b>两个必须遵守的约束</b>：
     * <ul>
     *   <li>⛔ {@link #writeConfig} 自身**不得**再取本锁（同 JVM 重复锁定同一文件会抛
     *       {@link java.nio.channels.OverlappingFileLockException} → 重试耗尽）——故锁一律加在
     *       调用方的临界区外层，writeConfig 保持无锁。</li>
     *   <li>⛔ config.json **不存在时不得取锁**：{@code TaskLock.ensureFileLockFile} 会
     *       {@code createDirectories} 锁文件父目录，会给「不存在的 team」凭空创建出空壳目录
     *       （与 {@code TeammateMailbox.ensureInboxDir} 残留同因）。故先判存在，不存在直接放行
     *       （调用方各自走原本的「team 不存在」早退路径）。</li>
     * </ul>
     *
     * <p>锁获取失败（重试耗尽）→ log.warn 并**放弃本次更新**（不抛，与本类「读失败返回 null
     * 不抛」的容错风格、以及 inbox 锁失败 logError 不抛的先例一致）；⛔ 不静默宣称已更新 ——
     * 调用方拿到的 {@code onLockFailure} 即「本次未落盘」的语义值（boolean 方法传 false）。
     *
     * @param onLockFailure 取锁失败时返回给调用方的值（boolean 方法传 {@code false}，void 用传 null）
     *
     * <p><b>已知残留（未修，无实测证据）</b>：不持锁的**读者**（{@code TeamDeleteTool
     * .activeNonLeadMembers} / {@code TeamStatusPublisher} / {@code TeamDiscovery}）与本方法的
     * {@link #writeConfig}（truncate 直写）之间仍有「读到半截 JSON」的窗口 —— 读侧不取锁时
     * {@code readConfigNode} 会返回 null 被当作「team 不存在」。本批实测日志中
     * 「解析 config.json 失败」命中 **0 次**，故未引入原子替换（同目录 temp + ATOMIC_MOVE）；
     * 该改动在 Windows 上会让「目标被读者短暂打开」时 move 失败，属**新增**失败模式，需先有
     * 证据再上。
     */
    private <T> T withConfigLock(String teamName, T onLockFailure, Supplier<T> action) {
        return withConfigLock(teamName, onLockFailure, onLockFailure, action);
    }

    private <T> T withConfigLock(String teamName, T onLockFailure, T onActionFailure, Supplier<T> action) {
        Path config = configPath(teamName);
        if (!Files.exists(config)) {
            // 不取锁（避免 createDirectories 造出无 config 的空壳 team 目录）
            try {
                return action.get();
            } catch (Exception e) {
                log.warn("[TeamHelpers] config.json 无锁分支执行失败 team={}: {}", teamName, e.toString());
                return onActionFailure;
            }
        }
        try {
            return TaskLock.withFileLockAndReturn(config, action);
        } catch (TaskLock.LockAcquisitionException e) {
            log.warn("[TeamHelpers] config.json 加锁竞争失败（LOCK_CONTENTION）team={}: {}",
                    teamName, e.toString());
            return onLockFailure;
        } catch (Exception e) {
            log.warn("[TeamHelpers] config.json 临界区执行失败（非锁竞争）team={}: {}",
                    teamName, e.toString());
            return onActionFailure;
        }
    }

    /**
     * 删除 team 目录（递归）· 对齐 CC cleanupTeamDirectories：含 config.json + inboxes/。
     *
     * <p>[P0-7 · D6] 删除经 {@link #deleteRecursivelyQuietly} —— 原实现内层 lambda 抛
     * {@link UncheckedIOException} 而外层只 catch {@code IOException}（穿网），REST 侧变 500、
     * 模型工具报错。CC teamHelpers.ts:661-669 从不外抛。
     */
    public void deleteTeam(String teamName) {
        Path dir = teamDir(teamName);
        deleteRecursivelyQuietly(dir, "team 目录");
        // 残留兜底：若遍历目录阶段失败导致 config.json 未被尝试删除，单独 best-effort 清理团队文件
        Path config = configPath(teamName);
        if (Files.exists(config)) {
            try {
                Files.deleteIfExists(config);
            } catch (IOException e) {
                log.warn("[TeamHelpers] 兜底删除 team 配置文件失败 {}: {}", config, e.toString());
            }
        }
    }

    /**
     * 递归静默清理目录 · 对齐 CC cleanupTeamDirectories（teamHelpers.ts:661-669 / 673-681）：
     * 单项失败跳过并记日志、<b>绝不外抛</b>（对齐 CC 的 try/catch 全捕获 + logForDebugging）。
     *
     * <p>实现要点（P0-7 原方案的 5 处缺陷，全部规避）：
     * <ul>
     *   <li>{@code Files.walk} 先物化再在流外 for 删除 —— 流内的失败被包成 {@code UncheckedIOException}
     *       会穿过外层 {@code catch (IOException)}；本仓既有惯用法见 {@code AttachmentStoreBase:239-245}。</li>
     *   <li>{@code deleteIfExists} 对应 CC {@code rm force:true}（枚举后、删除前条目被并发删掉时不误计失败）。</li>
     *   <li>成功日志门控 {@code failed == 0}（规则十二：跳过了却宣称「已清理」= 比 CC 还差）。</li>
     * </ul>
     *
     * @param dir  目标目录；null / 非目录 ⇒ no-op
     * @param what 仅用于日志的目录类别名（"team 目录" / "任务目录"）
     */
    /** M1c 内部删除回执：显式区分「逻辑移除（active 路径已不可见）」与「物理回收（隔离目录也已 ENOENT）」。 */
    private record DeleteDirectoryOutcome(
        boolean existed,
        boolean activeRemoved,
        boolean physicallyDeleted,
        Path residualPath
    ) {}

    private DeleteDirectoryOutcome deleteRecursivelyQuietly(Path dir, String what) {
        return deleteRecursivelyQuietly(dir, what, true);
    }

    private DeleteDirectoryOutcome deleteRecursivelyQuietly(Path dir, String what, boolean quarantineRename) {
        if (dir == null || !Files.isDirectory(dir)) {
            return new DeleteDirectoryOutcome(false, false, true, null);
        }
        // CC 2.1.334 dKr (exe=354,624,154): 先 best-effort 改名隔离 <dir>.deleted-<uuid>，
        // 避免删除窗口内被并发读/写复用；rename 失败（如 Windows 文件句柄占用）则回退原路径原地清理。
        Path target = dir;
        if (quarantineRename) {
            Path parent = dir.getParent();
            Path fileName = dir.getFileName();
            if (parent != null && fileName != null) {
                Path renamed = parent.resolve(fileName.toString() + ".deleted-" + java.util.UUID.randomUUID());
                try {
                    Files.move(dir, renamed);
                    target = renamed;
                } catch (IOException e) {
                    log.debug("[TeamHelpers] 改名隔离{} {} → {} 失败，回退原路径清理: {}",
                        what, dir, renamed, e.toString());
                }
            }
        }
        int lastFailed = 0;
        for (int attempt = 1; attempt <= DELETE_MAX_ATTEMPTS; attempt++) {
            if (!Files.exists(target)) {
                log.info("[TeamHelpers] 已清理{}: {} (activeRemoved=true, physicallyDeleted=true)", what, dir);
                return new DeleteDirectoryOutcome(true, true, true, null);
            }
            List<Path> sorted;
            try (Stream<Path> walk = Files.walk(target)) {
                sorted = walk.sorted(Comparator.reverseOrder()).toList();
            } catch (IOException | UncheckedIOException e) {
                lastFailed++;
                log.warn("[TeamHelpers] 遍历{} {} 失败 (第 {}/{} 次): {}",
                    what, target, attempt, DELETE_MAX_ATTEMPTS, e.toString());
                if (attempt < DELETE_MAX_ATTEMPTS) {
                    sleepDeleteBackoff();
                }
                continue;
            }
            int failed = 0;
            for (Path p : sorted) {
                try {
                    entryDeleter.delete(p);
                } catch (IOException e) {
                    failed++;
                    log.warn("[TeamHelpers] 删除{}项失败(跳过，第 {}/{} 次) {}: {}",
                        what, attempt, DELETE_MAX_ATTEMPTS, p, e.toString());
                }
            }
            lastFailed = failed;
            // CC dKr: 校验 ENOENT (!Files.exists(target)) 才算物理删净
            if (!Files.exists(target)) {
                log.info("[TeamHelpers] 已清理{}: {} (activeRemoved=true, physicallyDeleted=true)", what, dir);
                return new DeleteDirectoryOutcome(true, true, true, null);
            }
            if (attempt < DELETE_MAX_ATTEMPTS) {
                sleepDeleteBackoff();
            }
        }
        boolean activeGone = !Files.exists(dir);
        log.warn("[TeamHelpers] 清理{} {} 结束：{} 项未删除（尝试 {} 次后仍残留; activeRemoved={}, physicallyDeleted=false, residual={}）",
            what, target, Math.max(1, lastFailed), DELETE_MAX_ATTEMPTS, activeGone, target);
        return new DeleteDirectoryOutcome(true, activeGone, false, target);
    }

    private void sleepDeleteBackoff() {
        long ms = deleteRetryBackoffMs;
        if (ms <= 0L) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 列出 team 成员名 · 对齐 CC {@code teamFile.members} 枚举（原 SendMessageTool.ts:220-226
     * handleBroadcast 用法，广播已删除）：读 config.json {@code members} 数组 → 返回 {@code member.name}
     * 列表；team 不存在 / 无 members / 解析失败 → 空（对齐 CC readTeamFile ENOENT → null 容错）。
     *
     * <p><b>用途</b>：SendMessage 的团队名册校验（单播收件人必须名册命中）与 ListAgents 的成员枚举。
     * CC 广播（handleBroadcast）已删除（2026-11-20，{@code to:"*"} 硬拒），本方法不再是广播收件人来源。
     *
     * @param teamName 目标 team
     * @return 成员 name 列表（含 team-lead），team 不存在返回空
     */
    public List<String> listMemberNames(String teamName) {
        ObjectNode root = readConfigNode(teamName);
        if (root == null || !root.has("members") || !root.get("members").isArray()) {
            if (log.isDebugEnabled()) {
                log.debug("[TeamHelpers] listMemberNames: team={} 不存在或无 members 数组, 返回空", teamName);
            }
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (JsonNode member : root.get("members")) {
            if (member != null && member.isObject()) {
                String name = member.path("name").asText();
                if (name != null && !name.isBlank()) {
                    names.add(name);
                }
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("[TeamHelpers] listMemberNames: team={} 枚举 {} 个成员: {}", teamName, names.size(), names);
        }
        return names;
    }

    /**
     * 移除 team 成员 · 对齐 CC teamHelpers.ts:326-345 removeMemberByAgentId：
     * 读 teamFile，按 {@code agentId}（name@team 全量）从 members 数组移除，写回。
     *
     * <p>Java 侧成员移除只作用 {@code config.json members} 数组（CC 对齐，{@link TeamDiscovery}
     * 读取）——按 {@code member.agentId === agentId} 过滤（CC :333-338）。
     * 旧 {@code member_}* 文件（全仓无写入方）已随 IMP-G2 TR-G3-⊕-12 删除。
     *
     * @return true 找到并移除；false 无该成员
     */
    public boolean removeMemberByAgentId(String teamName, String agentId) {
        return removeMemberByAgentId(teamName, agentId, null);
    }

    /**
     * 带 {@code onlyIfJoinedBefore} 守卫的成员移除（对齐 CC {@code tBo(..., {onlyIfJoinedBefore})}）：
     * 当 {@code onlyIfJoinedBefore != null} 且目标成员的 {@code joinedAt >= onlyIfJoinedBefore} 时
     * 跳过删除，避免误删删除发起后刚刚 resume 重新加入的成员。
     *
     * @param teamName           目标 team
     * @param agentId            目标 agentId（name@team）
     * @param onlyIfJoinedBefore 时间快照（epoch millis）；null 表示无时间守卫
     * @return true 至少移除 1 条；false 无该成员或因守卫跳过
     */
    public boolean removeMemberByAgentId(String teamName, String agentId, Long onlyIfJoinedBefore) {
        if (teamName == null || agentId == null) {
            return false;
        }
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            boolean removed = false;
            // 1) config.json members 数组移除（对齐 CC teamHelpers.ts:326-345）
            String config = readConfig(teamName);
            if (config != null) {
                try {
                    ObjectMapper mapper = new ObjectMapper();
                    JsonNode root = mapper.readTree(config);
                    if (root != null && root.isObject() && root.has("members") && root.get("members").isArray()) {
                        ObjectNode obj = (ObjectNode) root;
                        ArrayNode members = (ArrayNode) obj.get("members");
                        for (int i = members.size() - 1; i >= 0; i--) {
                            JsonNode m = members.get(i);
                            if (m != null && m.isObject() && agentId.equals(m.path("agentId").asText())) {
                                if (shouldSkipByJoinedAtGuard(m, onlyIfJoinedBefore)) {
                                    log.info("[TeamHelpers] removeMemberByAgentId 跳过删除（joinedAt={} >= onlyIfJoinedBefore={}）team={} agentId={}",
                                        m.path("joinedAt").asLong(), onlyIfJoinedBefore, teamName, agentId);
                                    continue;
                                }
                                members.remove(i);
                                removed = true;
                            }
                        }
                        if (removed) {
                            writeConfig(teamName, mapper.writeValueAsString(obj));
                            if (log.isInfoEnabled()) {
                                log.info("[TeamHelpers] 已从 team={} 移除成员 agentId={}", teamName, agentId);
                            }
                        }
                    }
                } catch (Exception e) {
                    // 非 JSON 配置/解析失败不处理（不抛，对齐 CC readTeamFile ENOENT→null 容错）
                    log.warn("[TeamHelpers] removeMemberByAgentId 解析 config.json 失败 team={}: {}",
                        teamName, e.getMessage());
                }
            }
            return removed;
        });
    }

    /** B3 onlyIfJoinedBefore 守卫：joinedAt >= onlyIfJoinedBefore 时跳过删除。 */
    private static boolean shouldSkipByJoinedAtGuard(JsonNode member, Long onlyIfJoinedBefore) {
        if (onlyIfJoinedBefore == null || member == null || !member.isObject()) {
            return false;
        }
        JsonNode joinedAtNode = member.get("joinedAt");
        return joinedAtNode != null && joinedAtNode.isNumber()
            && joinedAtNode.asLong() >= onlyIfJoinedBefore;
    }

    /** 验证 team name (合法字符: a-zA-Z0-9_-). */
    public static boolean isValidTeamName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        for (char c : name.toCharArray()) {
            if (!Character.isLetterOrDigit(c) && c != '_' && c != '-') {
                return false;
            }
        }
        return true;
    }

    // ════════════════════════════════════════════════════════════════════
    // CC teamHelpers.ts 补齐（2026-08-14 T-C）· 以下为原 TeamHelpers 缺失的 CC 导出函数
    // ════════════════════════════════════════════════════════════════════

    /**
     * 清洗 team 名（tmux window / worktree / 文件路径用）· 对齐 CC teamHelpers.ts:100-102 sanitizeName：
     * {@code name.replace(/[^a-zA-Z0-9]/g, '-').toLowerCase()}。
     */
    public static String sanitizeName(String name) {
        return name == null ? "" : name.replaceAll("[^a-zA-Z0-9]", "-").toLowerCase();
    }

    /**
     * 清洗 agent 名（确定性 agent ID 用）· 对齐 CC teamHelpers.ts:108-110 sanitizeAgentName：
     * {@code name.replace(/@/g, '-')} —— 防止 {@code agentName@teamName} 格式歧义。
     */
    public static String sanitizeAgentName(String name) {
        return name == null ? "" : name.replace("@", "-");
    }

    /**
     * 按 agentId 或 name 从 team 文件移除成员 · 对齐 CC teamHelpers.ts:188-227 removeTeammateFromTeamFile。
     *
     * <p>两字段至少其一非空；读取 teamFile 失败 → false；按 {@code agentId}（且匹配）或
     * {@code name}（且匹配）过滤 members 数组；长度未变 → false（成员未找到）；否则写回 + true。
     *
     * @param agentId 目标 agentId（可空，按 agentId 过滤）
     * @param name    目标 name（可空，按 name 过滤）
     * @return true 实际移除；false 无 identifier / 读失败 / 成员未找到
     */
    public boolean removeTeammateFromTeamFile(String teamName, String agentId, String name) {
        return removeTeammateFromTeamFile(teamName, agentId, name, null);
    }

    /**
     * 按 agentId 或 name 从 team 文件移除成员（支持 B3 {@code onlyIfJoinedBefore} 守卫）：
     * 当 {@code onlyIfJoinedBefore != null} 且成员 {@code joinedAt >= onlyIfJoinedBefore} 时跳过删除。
     */
    public boolean removeTeammateFromTeamFile(String teamName, String agentId, String name,
                                              Long onlyIfJoinedBefore) {
        String identifier = (agentId != null && !agentId.isBlank()) ? agentId : name;
        if (identifier == null || identifier.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("[TeamHelpers] removeTeammateFromTeamFile 无 identifier, 返回 false");
            }
            return false;
        }
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                if (log.isDebugEnabled()) {
                    log.debug("[TeamHelpers] removeTeammateFromTeamFile 读 team 文件失败或无 members: {}", teamName);
                }
                return false;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            int originalLength = members.size();
            ArrayNode kept = new ObjectMapper().createArrayNode();
            for (JsonNode m : members) {
                if (m == null || !m.isObject()) {
                    kept.add(m);
                    continue;
                }
                boolean drop = (agentId != null && !agentId.isBlank()
                        && agentId.equals(m.path("agentId").asText()))
                    || (name != null && !name.isBlank() && name.equals(m.path("name").asText()));
                if (drop && shouldSkipByJoinedAtGuard(m, onlyIfJoinedBefore)) {
                    log.info("[TeamHelpers] removeTeammateFromTeamFile 跳过删除（joinedAt={} >= onlyIfJoinedBefore={}）team={} identifier={}",
                        m.path("joinedAt").asLong(), onlyIfJoinedBefore, teamName, identifier);
                    drop = false;
                }
                if (!drop) {
                    kept.add(m);
                }
            }
            if (kept.size() == originalLength) {
                if (log.isDebugEnabled()) {
                    log.debug("[TeamHelpers] 成员 {} 不在 team {} 中, 返回 false", identifier, teamName);
                }
                return false;
            }
            root.set("members", kept);
            writeConfig(teamName, root.toString());
            log.info("[TeamHelpers] 已从 team={} 移除成员 identifier={}", teamName, identifier);
            return true;
        });
    }

    /**
     * 按 tmuxPaneId 从 team 文件移除成员（含 hiddenPaneIds 同步移除）· 对齐 CC
     * teamHelpers.ts:285-317 removeMemberFromTeam。
     *
     * <p>Java in-process teammate 共用同一 pane（CC :322 注释），本函数按 {@code tmuxPaneId}
     * 匹配（CC :295 findIndex m.tmuxPaneId === tmuxPaneId），命中则从 members 移除 + 从
     * hiddenPaneIds 移除同 paneId（CC :305-310），写回。
     *
     * @return true 实际移除；false team/member 不存在
     */
    public boolean removeMemberFromTeam(String teamName, String tmuxPaneId) {
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                return false;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            int memberIndex = -1;
            for (int i = 0; i < members.size(); i++) {
                JsonNode m = members.get(i);
                if (m != null && m.isObject() && tmuxPaneId != null
                        && tmuxPaneId.equals(m.path("tmuxPaneId").asText())) {
                    memberIndex = i;
                    break;
                }
            }
            if (memberIndex == -1) {
                return false;
            }
            members.remove(memberIndex);
            if (root.has("hiddenPaneIds") && root.get("hiddenPaneIds").isArray()) {
                ArrayNode hidden = (ArrayNode) root.get("hiddenPaneIds");
                for (int i = hidden.size() - 1; i >= 0; i--) {
                    if (tmuxPaneId.equals(hidden.get(i).asText())) {
                        hidden.remove(i);
                    }
                }
            }
            writeConfig(teamName, root.toString());
            log.info("[TeamHelpers] 已按 pane={} 从 team={} 移除成员", tmuxPaneId, teamName);
            return true;
        });
    }

    /**
     * 设置成员 permission mode · 对齐 CC teamHelpers.ts:357-389 setMemberMode。
     *
     * <p>读 teamFile → 找 member.name === memberName → 缺失 false；mode 未变 → true（不写）；
     * 否则 immutably map 更新 members 数组写回。
     *
     * @return true 已设置（含无需变更）；false team/member 不存在
     */
    public boolean setMemberMode(String teamName, String memberName, String mode) {
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                return false;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            JsonNode member = null;
            for (JsonNode m : members) {
                if (m != null && m.isObject() && memberName != null && memberName.equals(m.path("name").asText())) {
                    member = m;
                    break;
                }
            }
            if (member == null) {
                log.warn("[TeamHelpers] 设置成员 mode 失败: 成员 {} 不在 team {}", memberName, teamName);
                return false;
            }
            if (mode != null && mode.equals(member.path("mode").asText(null))) {
                return true;
            }
            for (JsonNode m : members) {
                if (m.isObject() && memberName.equals(m.path("name").asText())) {
                    if (mode == null) {
                        ((ObjectNode) m).remove("mode");
                    } else {
                        ((ObjectNode) m).put("mode", mode);
                    }
                }
            }
            writeConfig(teamName, root.toString());
            log.info("[TeamHelpers] 已设置成员 {} 的 mode 为 {} (team={})", memberName, mode, teamName);
            return true;
        });
    }

    /** 批量 mode 更新条目 · 对齐 CC teamHelpers.ts:415 {@code {memberName, mode}}。 */
    public record MemberModeUpdate(String memberName, String mode) {}

    /**
     * 原子批量设置成员 permission mode · 对齐 CC teamHelpers.ts:415-445 setMultipleMemberModes。
     *
     * <p>updateMap 查找 + anyChanged 才写回（避免无谓写）；返回 true（CC 恒 true，team 缺失 false）。
     */
    public boolean setMultipleMemberModes(String teamName, List<MemberModeUpdate> modeUpdates) {
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                return false;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            java.util.Map<String, String> updateMap = new java.util.HashMap<>();
            if (modeUpdates != null) {
                for (MemberModeUpdate u : modeUpdates) {
                    if (u != null && u.memberName() != null) {
                        updateMap.put(u.memberName(), u.mode());
                    }
                }
            }
            boolean anyChanged = false;
            for (JsonNode m : members) {
                if (!m.isObject()) {
                    continue;
                }
                String name = m.path("name").asText();
                if (updateMap.containsKey(name)) {
                    String newMode = updateMap.get(name);
                    String current = m.path("mode").asText(null);
                    if (!java.util.Objects.equals(current, newMode)) {
                        if (newMode == null) {
                            ((ObjectNode) m).remove("mode");
                        } else {
                            ((ObjectNode) m).put("mode", newMode);
                        }
                        anyChanged = true;
                    }
                }
            }
            if (anyChanged) {
                writeConfig(teamName, root.toString());
                log.info("[TeamHelpers] 已批量设置 {} 个成员 mode (team={})", modeUpdates == null ? 0 : modeUpdates.size(), teamName);
            }
            return true;
        });
    }

    /**
     * B2 spawn 占位写入结果。
     *
     * @param written       true = 已在 config.json 写入占位（或刷新已有成员并标记 pending）
     * @param existedBefore true = 该 agentId 原本已在 members 中（resume 场景）
     * @param joinedAt      本次写入的 joinedAt 时间戳（供失败回滚构造 onlyIfJoinedBefore）
     */
    public record PlaceholderReservation(boolean written, boolean existedBefore, long joinedAt,
                                         FailureReason failureReason) {
        public enum FailureReason {
            NONE, INVALID_ARGS, TEAM_MISSING, OWNER_MISMATCH, LOCK_CONTENTION, IO_OR_INTERNAL
        }

        /** 3 参兼容构造：仅服务既有调用/测试；written=false 严格默认 INVALID_ARGS（映射 TERMINAL，绝不误判 LOCK_CONTENTION）。 */
        public PlaceholderReservation(boolean written, boolean existedBefore, long joinedAt) {
            this(written, existedBefore, joinedAt,
                written ? FailureReason.NONE : FailureReason.INVALID_ARGS);
        }

        public static PlaceholderReservation failed() {
            return failed(FailureReason.INVALID_ARGS);
        }

        public static PlaceholderReservation failed(FailureReason reason) {
            return new PlaceholderReservation(false, false, -1L,
                reason != null ? reason : FailureReason.IO_OR_INTERNAL);
        }
    }

    /**
     * 追加 team 成员 · 对齐 CC spawnMultiAgent.ts:495-509 appendTeamMember + resume 去重（B1）：
     * 按 {@code agentId} 查 {@code members}；已存在只刷新 {@code joinedAt}，不重复 push；
     * 不存在才追加，保持现有字段不硬造新字段。
     *
     * @param teamName 目标 team
     * @param member   追加成员引用（agentType/model/prompt/color/cwd/backendType 可空，省略键）
     * @return true 追加或刷新成功；team 不存在 / 无 members 数组 → false（不抛）
     */
    public boolean appendTeamMember(String teamName, TeamMemberRef member) {
        if (member == null || member.agentId() == null || member.agentId().isBlank()) {
            return false;
        }
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                log.warn("[TeamHelpers] appendTeamMember 失败: team={} 不存在或无 members 数组", teamName);
                return false;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            long now = System.currentTimeMillis();
            ObjectNode existing = findMemberNodeByAgentId(members, member.agentId());
            if (existing != null) {
                existing.put("joinedAt", now);
                writeConfig(teamName, root.toString());
                log.info("[TeamHelpers] 成员已存在，仅刷新 joinedAt（不重复追加）agentId={} team={} joinedAt={}",
                    member.agentId(), teamName, now);
                return true;
            }
            writeMemberFields(members.addObject(), member, now);
            writeConfig(teamName, root.toString());
            log.info("[TeamHelpers] 已追加成员 agentId={} name={} 到 team={} members（CC spawnMultiAgent.ts:495-509）",
                member.agentId(), member.name(), teamName);
            return true;
        });
    }

    /**
     * B2 + owner 原子 spawn 前占位写入（文件锁内同快照校验 leadSessionId + 读-改-写）：
     * 在 {@link #withConfigLock} 同一临界区内读取 config.json，严格校验 team 存在、{@code members} 数组存在、
     * {@code leadSessionId} 非空且精确等于 {@code expectedLeadSessionId}；任一不满足直接返回
     * {@link PlaceholderReservation#failed()} 且<b>零写入</b>（不触碰 config.json / members / hiddenPaneIds）。
     * 校验通过后按 {@code agentId} 查重（已存在刷新 {@code joinedAt} 并标 {@code pending=true}，否则追加并标
     * {@code pending=true}）。spawn 成功后由 {@link #commitTeamMember} 转正移除 {@code pending}；
     * 失败由调用方回滚。
     */
    public PlaceholderReservation appendTeamMemberPlaceholderForOwner(
            String teamName, String expectedLeadSessionId, TeamMemberRef member) {
        if (teamName == null || teamName.isBlank()
                || expectedLeadSessionId == null || expectedLeadSessionId.isBlank()
                || member == null || member.agentId() == null || member.agentId().isBlank()) {
            return PlaceholderReservation.failed(PlaceholderReservation.FailureReason.INVALID_ARGS);
        }
        return withConfigLock(teamName,
                PlaceholderReservation.failed(PlaceholderReservation.FailureReason.LOCK_CONTENTION),
                PlaceholderReservation.failed(PlaceholderReservation.FailureReason.IO_OR_INTERNAL),
                () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                log.warn("[TeamHelpers] appendTeamMemberPlaceholderForOwner 失败: team={} 不存在或无 members 数组",
                    teamName);
                return PlaceholderReservation.failed(PlaceholderReservation.FailureReason.TEAM_MISSING);
            }
            String actualLeadSessionId = root.path("leadSessionId").asText(null);
            if (actualLeadSessionId == null || actualLeadSessionId.isBlank()
                    || !expectedLeadSessionId.equals(actualLeadSessionId)) {
                log.warn("[TeamHelpers] appendTeamMemberPlaceholderForOwner 拒绝: team={} leadSessionId 不匹配（零写入）",
                    teamName);
                return PlaceholderReservation.failed(PlaceholderReservation.FailureReason.OWNER_MISMATCH);
            }
            ArrayNode members = (ArrayNode) root.get("members");
            long now = System.currentTimeMillis();
            ObjectNode existing = findMemberNodeByAgentId(members, member.agentId());
            boolean existedBefore = existing != null;
            if (existedBefore) {
                existing.put("joinedAt", now);
                existing.put("pending", true);
            } else {
                ObjectNode m = members.addObject();
                writeMemberFields(m, member, now);
                m.put("pending", true);
            }
            writeConfig(teamName, root.toString());
            log.info("[TeamHelpers] 已写入占位成员（owner 校验通过，pending=true）agentId={} name={} team={} existedBefore={}",
                member.agentId(), member.name(), teamName, existedBefore);
            return new PlaceholderReservation(true, existedBefore, now,
                PlaceholderReservation.FailureReason.NONE);
        });
    }

    /**
     * B2 spawn 成功转正（文件锁内读-改-写）：移除占位标记 {@code pending}，恢复标准成员字段集。
     *
     * @return true 找到该成员并已转正（或本已非 pending）；false team/成员不存在或加锁失败
     */
    public boolean commitTeamMember(String teamName, String agentId) {
        if (teamName == null || agentId == null || agentId.isBlank()) {
            return false;
        }
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                return false;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            ObjectNode existing = findMemberNodeByAgentId(members, agentId);
            if (existing == null) {
                return false;
            }
            if (existing.has("pending")) {
                existing.remove("pending");
                writeConfig(teamName, root.toString());
            }
            log.info("[TeamHelpers] 已转正占位成员 agentId={} team={}", agentId, teamName);
            return true;
        });
    }

    private static ObjectNode findMemberNodeByAgentId(ArrayNode members, String agentId) {
        for (JsonNode node : members) {
            if (node != null && node.isObject() && agentId.equals(node.path("agentId").asText(null))) {
                return (ObjectNode) node;
            }
        }
        return null;
    }

    private static void writeMemberFields(ObjectNode m, TeamMemberRef member, long joinedAt) {
        m.put("agentId", member.agentId());
        m.put("name", member.name());
        if (member.agentType() != null) {
            m.put("agentType", member.agentType());
        }
        if (member.model() != null) {
            m.put("model", member.model());
        }
        if (member.prompt() != null) {
            m.put("prompt", member.prompt());
        }
        if (member.color() != null) {
            m.put("color", member.color());
        }
        m.put("planModeRequired", member.planModeRequired());
        m.put("joinedAt", joinedAt);
        m.put("tmuxPaneId", member.tmuxPaneId() != null ? member.tmuxPaneId() : "");
        if (member.cwd() != null) {
            m.put("cwd", member.cwd());
        }
        m.putArray("subscriptions");
        if (member.backendType() != null) {
            m.put("backendType", member.backendType());
        }
    }

    /**
     * [team-panel-backend-bugfix2] config.members → sessions.team_context.teammates 同步 · 单权限源
     * 为 config.json members（对齐 CC teamDiscovery.ts:39-55 前端面板数据源），重建会话级
     * {@code team_context.teammates}（键 = agentId，值含 name/agentType/color/tmuxPaneId/cwd/spawnedAt，
     * 对齐 CC spawnMultiAgent.ts:974-982 teammates 形状）后写回。
     *
     * <p><b>WHY</b>：Java 双轨（config.json 全局实体 vs sessions.team_context 会话绑定）此前互不回写——
     * appendTeamMember 只写 config.members，team_context.teammates 恒为 TeamCreateTool 建队时的
     * 仅 lead（TeamCreateTool.java:420-428）；前端读 SessionDto.teamContext.teammates 与 GET /teams
     * 看到两套不同成员。CC 在 spawn（spawnMultiAgent.ts:974-982）/ kill（spawnInProcess.ts:267-275）
     * 均同步 teamContext.teammates。本方法供 spawn/kill/remove/shutdown 各离开/加入点统一调用。
     *
     * <p>fail-soft：sessionService 未注入 / team 无 config / 无 leadSessionId / teamContext 不存在
     * → 静默跳过（不抛，对齐 readConfig ENOENT→null 容错）。
     *
     * @param teamName 目标 team（config.json 路径名）
     */
    public void syncTeamContextTeammates(String teamName) {
        if (sessionService == null || teamName == null || teamName.isBlank()) {
            return;
        }
        try {
            String config = readConfig(teamName);
            if (config == null) {
                return;
            }
            JsonNode root = new ObjectMapper().readTree(config);
            if (root == null || !root.isObject()) {
                return;
            }
            String leadSessionId = root.path("leadSessionId").asText(null);
            if (leadSessionId == null || leadSessionId.isBlank()) {
                return;
            }
            Map<String, Object> teamContext = sessionService.getTeamContext(leadSessionId);
            if (teamContext == null) {
                return;
            }
            Map<String, Object> teammates = new LinkedHashMap<>();
            JsonNode arr = root.path("members");
            if (arr.isArray()) {
                for (JsonNode m : arr) {
                    if (m == null || !m.isObject() || m.path("pending").asBoolean(false)) {
                        continue;
                    }
                    String name = m.path("name").asText(null);
                    if (name == null || "team-lead".equals(name)) {
                        continue;
                    }
                    String agentId = m.path("agentId").asText(null);
                    if (agentId == null || agentId.isBlank()) {
                        continue;
                    }
                    Map<String, Object> tm = new LinkedHashMap<>();
                    tm.put("name", name);
                    String agentType = m.path("agentType").asText(null);
                    if (agentType != null) {
                        tm.put("agentType", agentType);
                    }
                    String color = m.path("color").asText(null);
                    if (color != null) {
                        tm.put("color", color);
                    }
                    String tmuxPaneId = m.path("tmuxPaneId").asText(null);
                    if (tmuxPaneId != null) {
                        tm.put("tmuxPaneId", tmuxPaneId);
                    }
                    String cwd = m.path("cwd").asText(null);
                    if (cwd != null) {
                        tm.put("cwd", cwd);
                    }
                    long joinedAt = m.path("joinedAt").asLong(0);
                    if (joinedAt > 0) {
                        tm.put("spawnedAt", joinedAt);
                    }
                    teammates.put(agentId, tm);
                }
            }
            teamContext.put("teammates", teammates);
            sessionService.setTeamContext(leadSessionId, teamContext);
            if (log.isDebugEnabled()) {
                log.debug("[TeamHelpers] syncTeamContextTeammates: team={} teammates={}（config.members 为单权限源，对齐 CC spawnMultiAgent.ts:974-982）",
                        teamName, teammates.size());
            }
        } catch (Exception e) {
            log.warn("[TeamHelpers] syncTeamContextTeammates 失败 team={}: {}", teamName, e.getMessage());
        }
    }

    /**
     * 追加成员引用 · 对齐 CC spawnMultiAgent.ts:495-509 {@code members.push} 元素
     * （agentType/model/prompt/color/planModeRequired/tmuxPaneId/cwd/backendType）。
     *
     * @param agentId         CC original: agentId（formatAgentId(name, team)）
     * @param name            CC original: name（sanitizedName）
     * @param agentType       CC original: agentType（input.agent_type，可空）
     * @param model           CC original: model（可空）
     * @param prompt          CC original: prompt（input.prompt，可空）
     * @param color           CC original: color（teammateColor，可空）
     * @param planModeRequired CC original: planModeRequired
     * @param tmuxPaneId      CC original: tmuxPaneId（in-process → 'in-process'）
     * @param cwd             CC original: cwd（spawn.workingDir，可空）
     * @param backendType     CC original: backendType（in-process → 'in-process'）
     */
    public record TeamMemberRef(String agentId, String name, String agentType, String model,
                                String prompt, String color, boolean planModeRequired,
                                String tmuxPaneId, String cwd, String backendType) {
    }

    /**
     * 设置成员 active 状态 · 对齐 CC teamHelpers.ts:454-485 setMemberActive。
     *
     * <p>member 缺失 / team 缺失 → 返回（不写）；isActive 未变 → 返回；否则写回。
     *
     * <p><b>[team-disband-race] 整个读-改-写进 config.json 文件锁</b>：本方法是**并发热点**——
     * 每个 teammate 的 {@code AutonomousAgentLoop} 线程在 turn 开始置 {@code true}、轮末 idle 置
     * {@code false}（AutonomousAgentLoop.java:559 / :1010），多成员下多个线程同时读同一份快照回写
     * 整份 root。无锁时后写者覆盖先写者 ⇒ 某成员的 {@code isActive=false} 永久丢失 ⇒
     * TeamDelete 的活跃守卫/轮询永远拿不到「全部 inactive」。CC 同函数（teamHelpers.ts:454-485）
     * 亦无锁（readTeamFileAsync → writeTeamFileAsync），但 CC 每个 teammate 是独立进程、写窗口
     * 天然错开；Java 为**同 JVM 多线程共写**，竞态窗口被压到同毫秒级，故此处按本仓 inbox 锁先例
     * 加锁（写侧对齐、机制超出 CC —— 属修真实竞态，非自创协议）。
     */
    public void setMemberActive(String teamName, String memberName, boolean isActive) {
        withConfigLock(teamName, (Boolean) null, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                log.warn("[TeamHelpers] 设置成员 active 失败: team {} 不存在或无 members", teamName);
                return null;
            }
            ArrayNode members = (ArrayNode) root.get("members");
            JsonNode member = null;
            for (JsonNode m : members) {
                if (m != null && m.isObject() && memberName != null && memberName.equals(m.path("name").asText())) {
                    member = m;
                    break;
                }
            }
            if (member == null) {
                log.warn("[TeamHelpers] 设置成员 active 失败: 成员 {} 不在 team {}", memberName, teamName);
                return null;
            }
            Boolean current = member.path("isActive").isMissingNode()
                || member.path("isActive").isNull() ? null : member.path("isActive").asBoolean();
            if (current != null && current == isActive) {
                return null;
            }
            ((ObjectNode) member).put("isActive", isActive);
            writeConfig(teamName, root.toString());
            log.info("[TeamHelpers] 已设置成员 {} active={} (team={})", memberName, isActive, teamName);
            return null;
        });
    }


    /**
     * 同步当前 teammate 的 mode 到 config.json · 对齐 CC teamHelpers.ts:397-407 syncTeammateMode。
     *
     * <p>非 teammate 直接返回（CC :401 isTeammate()）；否则 setMemberMode(teamName, agentName, mode)。
     *
     * @param identity 本 agent 的 teammate 身份（[S1-T6] 显式载体，替代原 ThreadLocal 读）
     */
    public void syncTeammateMode(TeammateIdentity identity, String mode, String teamNameOverride) {
        if (!Teammate.isTeammate(identity)) {
            return;
        }
        String teamName = teamNameOverride != null && !teamNameOverride.isBlank()
            ? teamNameOverride : Teammate.getTeamName(identity);
        String agentName = Teammate.getAgentName(identity);
        if (teamName != null && !teamName.isBlank() && agentName != null && !agentName.isBlank()) {
            setMemberMode(teamName, agentName, mode);
        }
    }

    /**
     * 添加 pane ID 到 hiddenPaneIds · 对齐 CC teamHelpers.ts:235-251 addHiddenPaneId。
     *
     * @return true pane 已入隐藏列表（已存在则不重复写，仍 true）；team 不存在 false
     */
    public boolean addHiddenPaneId(String teamName, String paneId) {
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null) {
                return false;
            }
            ArrayNode hidden = root.has("hiddenPaneIds") && root.get("hiddenPaneIds").isArray()
                ? (ArrayNode) root.get("hiddenPaneIds") : root.putArray("hiddenPaneIds");
            boolean present = false;
            for (JsonNode n : hidden) {
                if (paneId != null && paneId.equals(n.asText())) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                hidden.add(paneId);
                writeConfig(teamName, root.toString());
                log.info("[TeamHelpers] 已添加 {} 到 team {} hiddenPaneIds", paneId, teamName);
            }
            return true;
        });
    }

    /**
     * 从 hiddenPaneIds 移除 pane ID · 对齐 CC teamHelpers.ts:259-276 removeHiddenPaneId。
     *
     * @return true pane 已从隐藏列表移除；team 不存在 false
     */
    public boolean removeHiddenPaneId(String teamName, String paneId) {
        return withConfigLock(teamName, Boolean.FALSE, () -> {
            ObjectNode root = readConfigNode(teamName);
            if (root == null) {
                return false;
            }
            if (!root.has("hiddenPaneIds") || !root.get("hiddenPaneIds").isArray()) {
                return true;
            }
            ArrayNode hidden = (ArrayNode) root.get("hiddenPaneIds");
            for (int i = hidden.size() - 1; i >= 0; i--) {
                if (paneId != null && paneId.equals(hidden.get(i).asText())) {
                    hidden.remove(i);
                    writeConfig(teamName, root.toString());
                    log.info("[TeamHelpers] 已从 team {} hiddenPaneIds 移除 {}", teamName, paneId);
                    break;
                }
            }
            return true;
        });
    }

    /**
     * 标记 team 为本次 session 创建（退出时清理）· 对齐 CC teamHelpers.ts:560-562
     * registerTeamForSessionCleanup（getSessionCreatedTeams().add）。
     *
     * <p>[A3] 会话级化：sessionId/teamName 任一空 → no-op；[session-id-short] 桶键 = short 直键
     * （写入侧 TeamCreateTool 传 short、清理侧 SessionService.delete 传 short，同键）。
     */
    public void registerTeamForSessionCleanup(String sessionId, String teamName) {
        if (sessionId == null || sessionId.isBlank() || teamName == null || teamName.isBlank()) {
            return;
        }
        String key = sessionId;
        sessionCreatedTeams.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(teamName);
        if (log.isDebugEnabled()) {
            log.debug("[TeamHelpers] registerTeamForSessionCleanup: session={} team={}（桶键 {}）",
                sessionId, teamName, key);
        }
    }

    /**
     * 移除 session 清理追踪 · 对齐 CC teamHelpers.ts:568-570 unregisterTeamForSessionCleanup
     * （getSessionCreatedTeams().delete）。
     *
     * <p>保持单参：team 名唯一（每 leader 一 team），遍历所有会话桶 remove + 空桶淘汰——
     * TeamDeleteTool ctx 可能为 null 拿不到 sessionId，故不依赖调用方持有 sessionId。
     */
    public void unregisterTeamForSessionCleanup(String teamName) {
        if (teamName == null || teamName.isBlank()) {
            return;
        }
        for (Set<String> set : sessionCreatedTeams.values()) {
            set.remove(teamName);
        }
        sessionCreatedTeams.entrySet().removeIf(e -> e.getValue().isEmpty());
        if (log.isDebugEnabled()) {
            log.debug("[TeamHelpers] unregisterTeamForSessionCleanup: team={}（跨全部会话桶移除）", teamName);
        }
    }

    /**
     * 清理指定 session 创建且未显式删除的 team · 对齐 CC teamHelpers.ts:576-590 cleanupSessionTeams。
     *
     * <p>[A3] 会话级化：remove(sessionId 归一桶键) 只清本会话 teams，杜绝跨会话误删（会话 A 创建的
     * team 不被会话 B 的清理钩子删除）。空/未知会话 → no-op。逐 team cleanupTeamDirectories；末只移除
     * 本会话桶，不清全局。
     * Java in-process 无 tmux pane，killOrphanedTeammatePanes（CC :587）N/A（见 concerns）。
     */
    public void cleanupSessionTeams(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        // 汇总本会话待清理的 team：内存登记 + 会话 teamContext + 磁盘 config.json(leadSessionId 匹配，覆盖重启残留)
        Set<String> teams = new LinkedHashSet<>();
        Set<String> registered = sessionCreatedTeams.remove(sessionId);
        if (registered != null) {
            teams.addAll(registered);
        }
        boolean hasTeamContext = false;
        if (sessionService != null) {
            try {
                Map<String, Object> teamContext = sessionService.getTeamContext(sessionId);
                if (teamContext != null) {
                    hasTeamContext = true;
                    Object ctxTeam = teamContext.get("teamName");
                    if (ctxTeam instanceof String s && !s.isBlank()) {
                        teams.add(s);
                    }
                }
            } catch (Exception e) {
                log.warn("[TeamHelpers] cleanupSessionTeams 读取 teamContext 失败 session={}: {}",
                    sessionId, e.toString());
            }
        }
        List<Path> residualQuarantinedDirs = new ArrayList<>();
        collectDiskTeamsForSession(sessionId, teams, residualQuarantinedDirs);

        if (teams.isEmpty() && residualQuarantinedDirs.isEmpty() && !hasTeamContext) {
            return;
        }

        if (!teams.isEmpty()) {
            log.info("[TeamHelpers] cleanupSessionTeams: 清理会话 {} 的 {} 个 team: {}",
                sessionId, teams.size(), String.join(", ", teams));
        }
        for (String name : teams) {
            // 1) 删除成员（带 B3 时间快照守卫，任一步失败只记 warn 不抛出）
            removeAllMembersBestEffort(name);
            // 2) 删除团队目录/团队文件 + 任务目录
            try {
                cleanupTeamDirectories(name);
            } catch (Exception e) {
                log.warn("[TeamHelpers] cleanupSessionTeams 清理 team {} 失败: {}", name, e.toString());
            }
        }
        // [Fix-Lifecycle M1c] 对本会话此前改名隔离但物理删除失败的 .deleted-* 残留目录直接重试物理回收，
        // 不再错误按原 team name 查找或重复改名。
        for (Path residualDir : residualQuarantinedDirs) {
            try {
                deleteRecursivelyQuietly(residualDir, "残留隔离 team 目录", false);
            } catch (Exception e) {
                log.warn("[TeamHelpers] cleanupSessionTeams 清理残留隔离目录 {} 失败: {}",
                    residualDir, e.toString());
            }
        }
        // 3) 清理会话 teamContext
        if (sessionService != null && (hasTeamContext || !teams.isEmpty())) {
            try {
                sessionService.clearTeamContext(sessionId);
            } catch (Exception e) {
                log.warn("[TeamHelpers] cleanupSessionTeams 清理 teamContext 失败 session={}: {}",
                    sessionId, e.toString());
            }
        }
        // 4) 解除本会话的 leader→team 绑定（best-effort 不抛出）
        try {
            com.nexusai.application.agent.tasks.TaskService.clearLeaderTeamName(sessionId);
        } catch (Exception e) {
            log.warn("[TeamHelpers] cleanupSessionTeams 清理 leaderTeamName 失败 session={}: {}",
                sessionId, e.toString());
        }
    }

    /**
     * B4 + M1c 磁盘兜底扫描：找出 config.json 中 leadSessionId 属于本会话的活跃 team（写入 {@code out}）
     * 与残留隔离目录 {@code *.deleted-*}（写入 {@code residualQuarantinedOut}，避免把残留隔离目录误当活跃名）。
     */
    private void collectDiskTeamsForSession(String sessionId, Set<String> out,
                                            List<Path> residualQuarantinedOut) {
        try {
            Path teamsRoot = TeammateMailbox.getTeamsDir();
            if (teamsRoot == null || !Files.isDirectory(teamsRoot)) {
                return;
            }
            List<Path> dirs;
            try (Stream<Path> list = Files.list(teamsRoot)) {
                dirs = list.filter(Files::isDirectory).toList();
            }
            ObjectMapper mapper = new ObjectMapper();
            for (Path dir : dirs) {
                Path cfg = dir.resolve(CONFIG_FILE);
                if (!Files.isRegularFile(cfg)) {
                    continue;
                }
                try {
                    JsonNode root = mapper.readTree(Files.readString(cfg));
                    if (root != null && root.isObject()
                            && sessionId.equals(root.path("leadSessionId").asText(null))) {
                        String dirName = dir.getFileName().toString();
                        if (dirName.contains(".deleted-")) {
                            if (residualQuarantinedOut != null) {
                                residualQuarantinedOut.add(dir);
                            }
                        } else {
                            String teamName = root.path("name").asText(null);
                            out.add(teamName != null && !teamName.isBlank() ? teamName : dirName);
                        }
                    }
                } catch (Exception e) {
                    log.warn("[TeamHelpers] cleanupSessionTeams 扫描残留 config 失败 {}: {}",
                        cfg, e.toString());
                }
            }
        } catch (Exception e) {
            log.warn("[TeamHelpers] cleanupSessionTeams 扫描 teams 目录失败 session={}: {}",
                sessionId, e.toString());
        }
    }

    /** B4 退出清理：best-effort 按 B3 时间快照守卫移除成员，任一步失败只记 warn 不抛出。 */
    private void removeAllMembersBestEffort(String teamName) {
        try {
            ObjectNode root = readConfigNode(teamName);
            if (root == null || !root.has("members") || !root.get("members").isArray()) {
                return;
            }
            List<String> agentIds = new ArrayList<>();
            for (JsonNode m : root.get("members")) {
                if (m != null && m.isObject()) {
                    String id = m.path("agentId").asText(null);
                    if (id != null && !id.isBlank()) {
                        agentIds.add(id);
                    }
                }
            }
            long snapshot = System.currentTimeMillis();
            for (String memberAgentId : agentIds) {
                try {
                    removeMemberByAgentId(teamName, memberAgentId, snapshot);
                } catch (Exception e) {
                    log.warn("[TeamHelpers] cleanupSessionTeams 移除成员失败 team={} agentId={}: {}",
                        teamName, memberAgentId, e.toString());
                }
            }
        } catch (Exception e) {
            log.warn("[TeamHelpers] cleanupSessionTeams 读取成员列表失败 team={}: {}",
                teamName, e.toString());
        }
    }

    /**
     * 清理 team + 任务目录 · 对齐 CC teamHelpers.ts:641-683 cleanupTeamDirectories。
     *
     * <p>CC 顺序：destroyWorktree（:657-658，Java in-process 无 worktree，N/A）→ rm teamDir
     * （:661-664）→ rm tasksDir（:673-676）。Java 侧删除 teamDir + tasksDir。
     */
    public void cleanupTeamDirectories(String teamName) {
        // team 目录（含 config.json + inboxes/）
        try {
            deleteTeam(teamName);
        } catch (Exception e) {
            log.warn("[TeamHelpers] cleanupTeamDirectories 删除 team 目录失败 team={}: {}",
                teamName, e.toString());
        }
        // 任务目录（{configHome}/tasks/{sanitizedName}）· [IMP-G] G26① XT-01：对齐 CC
        //   cleanupTeamDirectories（teamHelpers.ts:641-683）{@code sanitizedName = sanitizeName(teamName)}
        //   + getTasksDir(sanitizedName)（:673）；旧 sanitizePathComponent 不转小写断链。
        try {
            Path tasksDir = com.nexusai.application.agent.tasks.TaskSystemConfig.getClaudeConfigHomeDir()
                .resolve("tasks").resolve(sanitizeName(teamName));
            // [P0-7 · D6 + M1c] 与 deleteTeam 走**同一个** helper，并严格区分「逻辑移除（activeRemoved）」与「物理删净（physicallyDeleted）」：
            // active 路径已改名隔离不可见时，UI 仍应刷新（notifyTasksUpdated），但若隔离目录物理删除残留，
            // 绝不宣称物理删净，显式记录 WARN 暴露残留隔离路径。
            DeleteDirectoryOutcome tasksOutcome = deleteRecursivelyQuietly(tasksDir, "任务目录", true);
            if (tasksOutcome.existed() && tasksOutcome.activeRemoved()) {
                com.nexusai.application.agent.tasks.TaskService.notifyTasksUpdated();
                if (!tasksOutcome.physicallyDeleted()) {
                    log.warn("[TeamHelpers] cleanupTeamDirectories: active 任务目录已逻辑隔离并刷新 UI，"
                            + "但物理隔离目录仍残留 team={} residual={}",
                        teamName, tasksOutcome.residualPath());
                }
            }
        } catch (Exception e) {
            log.warn("[TeamHelpers] cleanupTeamDirectories 清理任务目录失败 team={}: {}",
                teamName, e.toString());
        }
    }

    /** 读取 config.json 为 ObjectNode（缺失/非对象/解析失败 → null）· 供成员函数复用。 */
    private ObjectNode readConfigNode(String teamName) {
        String config = readConfig(teamName);
        if (config == null) {
            return null;
        }
        try {
            JsonNode root = new ObjectMapper().readTree(config);
            if (root == null || !root.isObject()) {
                return null;
            }
            return (ObjectNode) root;
        } catch (Exception e) {
            log.warn("[TeamHelpers] 解析 config.json 失败 team={}: {}", teamName, e.getMessage());
            return null;
        }
    }
}
