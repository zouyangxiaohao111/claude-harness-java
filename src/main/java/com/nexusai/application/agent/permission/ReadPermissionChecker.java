package com.nexusai.application.agent.permission;

import com.fasterxml.jackson.databind.JsonNode;
import com.nexusai.application.agent.tool.Tool;
import com.nexusai.application.agent.permission.PermissionRule;
import com.nexusai.application.agent.tool.PathGuard;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.permission.check.RuleQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 读权限检查器 · 对齐 CC {@code utils/permissions/filesystem.ts:1030-1193 checkReadPermissionForTool}。
 *
 * <h2>L1 语义：CC 九步决策链（filesystem.ts:1030-1193）· 逐步骤实现状态标注</h2>
 * <ol>
 *   <li>取路径（CC {@code tool.getPath(input)}，filesystem.ts:1035-1041）——✓ 已实现
 *       （[G3] 各工具 {@code getPath} 接口扩展点；无路径概念工具 default null → ask）；
 *       [S08] 取路径后先做 {@link PermissionPaths#getPathsForPermissionCheck} 展开
 *       （original+symlink 全路径），以下步骤 1-4/6 全部遍历展开路径</li>
 *   <li>UNC 路径 → ask（防 NTLM 凭据泄露，CC :1050-1064）——✓ 已实现（遍历 pathsToCheck，CC :1053-1064）</li>
 *   <li>可疑 Windows 路径模式 → ask（CC :1066-1079）——✓ 已实现
 *       （{@link PathValidation#hasSuspiciousWindowsPathPattern} 7 类全查，OPD-WF5-02-01；遍历 pathsToCheck）</li>
 *   <li>read-specific deny rule → deny（CC :1081-1101）——✓ 已实现（content rule 近似，遍历 pathsToCheck）</li>
 *   <li>read-specific ask rule → ask（CC :1103-1122）——✓ 已实现（content rule 近似，遍历 pathsToCheck）</li>
 *   <li><b>edit allow 蕴含 read allow（CC :1124-1134 调 checkWritePermissionForTool）——✓ 已实现</b>
 *       （P-AL-02）：步骤 5 委托 {@link WritePermissionChecker}（checkWritePermissionForTool
 *       等价物），仅消费 allow 结果——read-specific deny/ask 规则优先（CC :1124-1125 注释），
 *       edit deny/ask 不阻断 read（CC :1132 仅 behavior==='allow' 返回）。DEL-33 关闭。</li>
 *   <li>路径在工作目录内 → allow（CC :1136-1151）——✓ 已实现（{@link #isInWorkingDir}，
 *       全部 pathsToCheck 必须落在工作目录展开形式内，CC pathInAllowedWorkingPath :683-707）；
 *       [批 E1 · O-2b] reason = {@code Mode(PermissionMode.DEFAULT)}（CC :1146-1149
 *       {@code {type:'mode', mode:'default'}}）</li>
 *   <li><b>内部路径白名单 checkReadableInternalPath（CC :1153-1158）——△ 部分实现</b>：
 *       agent-memory（CC :1704-1712 isAgentMemoryPath）/ auto-memory（CC :1716-1723 memdir）/
 *       bundled-skills（CC :1759-1774 getBundledSkillsRoot）三个读 carve-out 已补（本类
 *       步骤 4.4/4.5/4.6）；session-memory / plans / tool-results 白名单仍缺（Java 端无对应
 *       概念，部分等价物散落在 ExecAgentHook / SessionFileAccessHooks，本类不做）。</li>
 *   <li><b>read allow rule → allow（CC :1160-1176）——△ 上游近似覆盖</b>：
 *       本类不查 allow rule；由权限管线上游 CheckLayer2b_ToolAlwaysAllowed（CheckLayer2b/BypassAndAllowHook）
 *       近似覆盖（deletion-manifest DEL-24 KEEP_WITH_REASON 关联）。</li>
 *   <li>兜底 → ask（CC :1178-1193）——✓ 已实现；[批 E1 · O-2] reason =
 *       {@code WorkingDir("Path is outside allowed working directories")}（CC :1189-1192）</li>
 * </ol>
 *
 * <h2>Java 端实现差异（L.md 标注 · concerns · 反 2026-08-05 reflector-L R1 修正披露）</h2>
 * <ul>
 *   <li><b>step5 edit-implies-read 已实现（P-AL-02）</b>：CC 在 read-specific 规则之后、
 *       working-dir 之前调 {@code checkWritePermissionForTool}，edit allow 时直接放行 read。
 *       Java 等价物 = {@link WritePermissionChecker}（新建，2026-08-06，DEL-33/O-L-1 关闭）。
 *       旧缺口（grep 0 命中 → 已授 Edit 的文件 Read 仍 ask）已消除，不再登记。</li>
 *   <li><b>step7 internal-path 部分实现</b>：CC 的 {@code checkReadableInternalPath} 三读 carve-out
 *       （agent-memory :1704-1712 / auto-memory :1716-1723 / bundled-skills :1759-1774）已补，
 *       bundled-skills 由 V-BD-5 新增（注入 {@link com.nexusai.application.agent.skill.BundledSkillFileExtractor}，
 *       与解压落盘路径同源 nonce 一致）；session-memory / plans / tool-results 仍缺，等价物在
 *       ExecAgentHook / SessionFileAccessHooks（非本类职责）。</li>
 *   <li><b>step8 allow rule 上游近似 + step5 联动</b>：whole-tool allow 仍由上游
 *       CheckLayer2b_ToolAlwaysAllowed 显式检查（CC permissions.ts:1284-1297，DEL-24
 *       KEEP_WITH_REASON）；content-specific edit allow 现由 step5 委托的
 *       {@link WritePermissionChecker} 步骤 4 直接命中（CC filesystem.ts:1377-1393，
 *       matchingRuleForInput 仅匹配 ruleContent 非空规则）——两端各司其职，无重复。</li>
 *   <li><b>[S08] symlink 路径展开已实现</b>：{@link PermissionPaths#getPathsForPermissionCheck}
 *       （CC fsOperations.ts:288-382 等价物）在步骤 1-4/6 前展开 original+symlink 全路径，
 *       全部展开路径参与 UNC / 可疑 Windows / deny / ask / 工作目录检查（CC filesystem.ts:1043-1048
 *       pathsToCheck 单次计算透传语义）；悬空/越界 symlink 目标同样入检（fail-closed，
 *       消除旧"仅检查原始字符串、PathGuard execute 阶段兜底"的 TOCTOU 绕过面）。</li>
 * </ul>
 *
 * @see Tool#checkPermissions(JsonNode, ToolUseContext)
 */
@Component
public class ReadPermissionChecker {

    private static final Logger log = LoggerFactory.getLogger(ReadPermissionChecker.class);

    /**
     * Windows 路径可疑模式判定 · OPD-WF5-02-01 已委派 {@link PathValidation#hasSuspiciousWindowsPathPattern}
     * （CC filesystem.ts:537-602 7 类全查）。旧正则仅 4/7 且 {@code .{3,}} 无分隔符边界过度命中 → 已删。
     */


    /**
     * step5 edit-implies-read 委托目标（CC filesystem.ts:1124-1134 调
     * checkWritePermissionForTool）。null = 未装配（测试便捷构造器）→ step5 调用期
     * fail-loud ISE（对齐 ReadFileTool:314-317 依赖缺失模式，Pattern #11 关闭）。
     */
    private final WritePermissionChecker writePermissionChecker;

    // IMP-M-P2-4: auto-memory 路径解析（读 carve-out · 对齐 CC filesystem.ts:1716-1723
    //   checkReadableInternalPath memdir carve-out）。@Autowired(required=false)：无 bean 跳过。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.memory.AutoMemPaths autoMemPaths;
    public void setAutoMemPaths(com.nexusai.application.agent.memory.AutoMemPaths autoMemPaths) {
        this.autoMemPaths = autoMemPaths;
    }

    // IMP-M-P2-2: agent-memory 路径解析（读 carve-out 第一分支 · 对齐 CC filesystem.ts:1704-1712
    //   isAgentMemoryPath）。@Autowired(required=false)：无 bean 跳过。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.agent.AgentMemoryDirectory agentMemoryDirectory;
    public void setAgentMemoryDirectory(com.nexusai.application.agent.agent.AgentMemoryDirectory agentMemoryDirectory) {
        this.agentMemoryDirectory = agentMemoryDirectory;
    }

    // V-BD-5: bundled-skills 根目录解析（读 carve-out · 对齐 CC filesystem.ts:1759-1774
    //   checkReadableInternalPath bundled-skills 分支）。@Autowired(required=false)：无 bean 时
    //   注入缺失 → fail-closed 走兜底 ask（不静默 allow，防绕过）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.nexusai.application.agent.skill.BundledSkillFileExtractor bundledSkillFileExtractor;
    public void setBundledSkillFileExtractor(com.nexusai.application.agent.skill.BundledSkillFileExtractor bundledSkillFileExtractor) {
        this.bundledSkillFileExtractor = bundledSkillFileExtractor;
    }

    // OPD-WF5-02-02/03/05: 通用路径校验核心（CC utils/permissions/pathValidation.ts + filesystem.ts
    //   核心）为静态工具类，本 checker 直接静态调用 PathValidation.checkReadableInternalPath /
    //   pathInWorkingPath / hasSuspiciousWindowsPathPattern（无 Spring 注入）。

    /**
     * 测试便捷构造器：writePermissionChecker 未注入 → step5 调用期 fail-loud ISE。
     */
    public ReadPermissionChecker() {
        this(null);
    }

    /**
     * 生产构造器（Spring 注入）。
     *
     * @param writePermissionChecker step5 edit-implies-read 委托目标（可为 null，
     *                                null 时 step5 调用期 fail-loud ISE）
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ReadPermissionChecker(WritePermissionChecker writePermissionChecker) {
        this.writePermissionChecker = writePermissionChecker;
    }

    /**
     * 对齐 CC {@code checkReadPermissionForTool(tool, input, permCtx)}。
     *
     * <p>[Session M.4.4 收尾] ctx / permCtx 为 null → fail-loud
     * {@link IllegalArgumentException}（对齐 {@code PermissionContextBuilder.java:177} 范例）。
     * 生产链路（CheckLayer1b/1c/1d/1e → {@code ReadFileTool.checkPermissions}）恒传
     * 非 null ctx/permCtx（权限管线构造）；null = 调用方 bug，不再静默 Allow。
     * CC {@code filesystem.ts:1030-1193} 无 null 守卫（null 解构即 TypeError = fail）。
     *
     * @param tool  工具实例（当前仅读 path 字段，未来可读 getPath）
     * @param input LLM 给的参数（JSON）
     * @param ctx   工具调用上下文（含 permissionContext）
     * @return      {@link PermissionResult}
     */
    public PermissionResult check(Tool tool, JsonNode input, ToolUseContext ctx) {
        if (ctx == null) {
            throw new IllegalArgumentException("ReadPermissionChecker ctx is null");
        }
        if (ctx.permissionContext() == null) {
            throw new IllegalArgumentException("ReadPermissionChecker permissionContext is null");
        }
        ToolPermissionContext permCtx = ctx.permissionContext();
        // [G3] 路径提取迁出 extractPath → tool.getPath(input)（CC filesystem.ts:1035-1041
        //   typeof tool.getPath !== 'function' → ask; 否则 tool.getPath(input)）。各工具按 CC
        //   语义实现 getPath；无路径概念工具 default null → ask（CC 等价）。
        String path = tool.getPath(input);
        if (path == null || path.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("[ReadPermissionChecker] 缺少 path（tool.getPath=null/空）→ ask: tool={}",
                    tool == null ? "null" : tool.name());
            }
            return new PermissionResult.Ask(
                "read 工具调用缺少 path",
                new PermissionDecisionReason.Other("missing path"),
                List.of(), null, input, null, false,null, List.of());
        }

        // expandPath（[FIX-A-R2] ~ 与相对路径 → 绝对；供 agent-memory/auto-mem carve-out
        // 判定用，对齐 CC filesystem.ts:1154 `absolutePath = expandPath(path)`）。
        // baseDir = ctx.effectiveCwd()（工具会话工作目录，与文件工具 backfill 的
        // guard.workdir() 语义一致）。
        String expanded = expandPath(path, ctx.effectiveCwd());

        // 权限检查路径展开（original+symlink 全路径，CC fsOperations.ts:288-382
        // getPathsForPermissionCheck 等价物）。单次计算供本链全部步骤复用，对齐 CC
        // filesystem.ts:1043-1048 pathsToCheck 透传语义（避免每步重复 existsSync/lstat/realpath）。
        // 注（[FIX-A-R2]）：CC 对 pathsToCheck 用原始 path（filesystem.ts:1048
        // `getPathsForPermissionCheck(path)`），相对→绝对由 backfill 在 gate 之前完成
        // （toolExecution.ts:781-793）；Java 对称保留原始 path，相对路径防绕过由
        // StreamingToolExecutor 把 backfilledInput 透传给 permission 门兜底。
        List<String> pathsToCheck = PermissionPaths.getPathsForPermissionCheck(path);

        // ── 步骤 1: UNC 路径 ask（防 NTLM 凭据泄露；遍历全部展开路径，CC :1053-1064） ──
        for (String pathToCheck : pathsToCheck) {
            if (pathToCheck.startsWith("\\\\") || pathToCheck.startsWith("//")) {
                if (log.isInfoEnabled()) {
                    log.info("[ReadPermissionChecker] UNC 路径 → ask: path={} pathToCheck={}",
                        path, pathToCheck);
                }
                return new PermissionResult.Ask(
                    "NexusAI 请求读取 UNC 网络路径 " + path + "，需用户确认",
                    new PermissionDecisionReason.Other("UNC path detected"),
                    List.of(), path, input, null, false, null, List.of());
            }
        }

        // ── 步骤 2: 可疑 Windows 路径 ask（遍历全部展开路径，CC :1066-1079） ──
        // OPD-WF5-02-01：委派 PathValidation.hasSuspiciousWindowsPathPattern（CC filesystem.ts:537-602
        // 7 类全查：ADS 冒号 / 8.3 短名 / 长路径前缀 / 尾点空格 / DOS 设备名 / 3+点路径段 / UNC）。
        for (String pathToCheck : pathsToCheck) {
            if (PathValidation.hasSuspiciousWindowsPathPattern(pathToCheck)) {
                if (log.isInfoEnabled()) {
                    log.info("[ReadPermissionChecker] 可疑 Windows 路径 → ask: path={} pathToCheck={}",
                        path, pathToCheck);
                }
                return new PermissionResult.Ask(
                    "Claude 请求读取含可疑 Windows 路径模式的文件 " + path + "，需用户确认",
                    new PermissionDecisionReason.Other("suspicious Windows path"),
                    List.of(), path, input, null, false, null, List.of());
            }
        }

        // ── 步骤 3: read-specific deny rule → deny（遍历全部展开路径，CC :1081-1101） ──
        // Java 端没有 read 桶的专门标记；RuleQuery 仅按 toolName + content 匹配。
        // 这里按 content-specific deny 查（CC 行为等价的近似）；symlink 目标路径同样
        // 参与匹配——deny 规则可经解析后落点命中（CC :1084-1100 SECURITY 注释语义：
        // deny 必须先于一切 allow 检查，防 symlink 间接路径绕过）。
        for (String pathToCheck : pathsToCheck) {
            PermissionRule denyRule = lookupRule(permCtx, tool, pathToCheck, true, cwdString(ctx));
            if (denyRule != null) {
                if (log.isInfoEnabled()) {
                    log.info("[ReadPermissionChecker] deny rule 命中 → deny: rule={} path={} pathToCheck={}",
                        RuleQuery.ruleToString(denyRule), path, pathToCheck);
                }
                return new PermissionResult.Deny(
                    "读取 " + path + " 被权限规则拒绝",
                    new PermissionDecisionReason.Rule(denyRule),
                    null);
            }
        }

        // ── 步骤 4: read-specific ask rule → ask（遍历全部展开路径，CC :1103-1122） ──
        for (String pathToCheck : pathsToCheck) {
            PermissionRule askRule = lookupRule(permCtx, tool, pathToCheck, false, cwdString(ctx));
            if (askRule != null) {
                if (log.isInfoEnabled()) {
                    log.info("[ReadPermissionChecker] ask rule 命中 → ask: rule={} path={} pathToCheck={}",
                        RuleQuery.ruleToString(askRule), path, pathToCheck);
                }
                return new PermissionResult.Ask(
                    "NexusAI 请求读取 " + path + "，权限规则要求确认",
                    new PermissionDecisionReason.Rule(askRule),
                    List.of(), path, input, null, false, null, List.of());
            }
        }

        // ── 步骤 5: edit allow 蕴含 read allow（CC filesystem.ts:1124-1134） ──
        // read-specific 规则之后、working-dir 之前：委托 WritePermissionChecker
        // （checkWritePermissionForTool 等价物），仅消费 behavior==='allow'——
        // deny/ask 结果忽略继续（显式 read 限制不被 edit 覆盖；edit deny 不拒 read）。
        // [S08] pathsToCheck 单次计算透传（CC :1130 checkWritePermissionForTool 第 4 参）。
        if (writePermissionChecker == null) {
            // 依赖缺失静默跳过 step5 = Pattern #11 门禁绕过 → fail-loud
            throw new IllegalStateException(
                "ReadPermissionChecker 未注入 WritePermissionChecker（step5 edit-implies-read 不可跳过）");
        }
        PermissionResult editResult = writePermissionChecker.check(tool, input, ctx, pathsToCheck);
        if (editResult instanceof PermissionResult.Allow) {
            if (log.isDebugEnabled()) {
                log.debug("[ReadPermissionChecker] edit 授权蕴含 read → allow: path={}", path);
            }
            return editResult;
        }

        // ── 步骤 4.4-4.6: 内部可读路径白名单（OPD-WF5-02-02）──
        // 对齐 CC filesystem.ts:1611-1777 checkReadableInternalPath 11 分支。委派核心
        // PathValidation.checkReadableInternalPath（新增 session-memory/project-dir/plan/
        // tool-results/scratchpad/project-temp/tasks/teams + auto-mem + bundled-skills，
        // 经 env 携带 bean 派生基址）；agent-memory 分支仍由本类 bean 判定（scope-aware，
        // 核心不重复）。
        PathValidationEnv env = PathValidationEnv.fromToolUseContext(ctx)
            .withAutoMem(autoMemPaths)
            .withBundledSkillsRoot(bundledSkillFileExtractor != null
                ? bundledSkillFileExtractor.getBundledSkillsRoot().toString() : null);
        PathValidation.InternalPathResult internal = PathValidation.checkReadableInternalPath(expanded, env);
        if (internal.allowed()) {
            if (log.isDebugEnabled()) {
                log.debug("[ReadPermissionChecker] 内部可读路径白名单命中 → allow: path={} reason={}",
                    path, internal.decisionReason());
            }
            return new PermissionResult.Allow(
                input, internal.decisionReason(), null, false, null, List.of());
        }

        // ── 步骤 4.5 (IMP-M-P2-2): agent-memory 读 carve-out（静默 allow）──
        // 对齐 CC filesystem.ts:1704-1712 checkReadableInternalPath 的 isAgentMemoryPath 分支：
        //   if (isAgentMemoryPath(normalizedPath)) return { behavior:'allow', reason:'Agent memory files are allowed for reading' }
        // CC 置于 memdir carve-out 之前（filesystem.ts:1704 isAgentMemoryPath → 1716 memdir）。
        // 无 isAutoMemoryEnabled 门控（isAgentMemoryPath 是纯路径判定，agentMemory.ts:67-104）。
        // [批 4b-1] 显式传会话 cwd（原经 AutoMemPaths ThreadLocal 隐式读取，载体已删）
        if (agentMemoryDirectory != null && agentMemoryDirectory.isAgentMemoryPath(expanded,
                ctx.effectiveCwd() != null ? ctx.effectiveCwd().toString() : null)) {
            if (log.isDebugEnabled()) {
                log.debug("[ReadPermissionChecker] agent-memory 读 carve-out 静默 allow (IMP-M-P2-2): path={}",
                    path);
            }
            // [批 E1 · O-2b] ⛔ 不得改用 defaultAllow：CC 该分支 reason type = 'other'
            //   （filesystem.ts:1709-1718），而 step6 是 'mode'。两条腿拆开各走各的构造器。
            return agentMemoryReadAllow(input);
        }

        // ── 步骤 6: 路径在工作目录内 → allow（全部展开路径必须在内，CC :1136-1151 + pathInAllowedWorkingPath :683-707） ──
        if (isInWorkingDir(pathsToCheck, ctx)) {
            if (log.isDebugEnabled()) {
                log.debug("[ReadPermissionChecker] 全部展开路径在 working dir → allow: path={} pathsToCheck={}",
                    path, pathsToCheck);
            }
            // [批 E1 · O-2b] reason = Mode(PermissionMode.DEFAULT)（CC filesystem.ts:1146-1149）。
            return defaultAllow(input);
        }

        // ── 步骤 6: content-specific allow rule → allow ──
        // [IMPL-09] 对齐 CC checkReadPermissionForTool step 8 (filesystem.ts:1160-1176):
        //   CC 的 content allow（如 hook agent 的 Read(/transcriptPath) session rule，
        //   execAgentHook.ts:141-153）在工具 checkPermissions 内匹配 — 旧 R26 hook 层
        //   的 2b' 在 hook 内做同样匹配，随 6 hook 删除收窄回本路径（OD-SS-02）。
        PermissionRule allowRule =
            RuleQuery.getAllowRuleByContentsForTool(permCtx, tool, input, cwdString(ctx));
        if (allowRule != null) {
            if (log.isInfoEnabled()) {
                log.info("[ReadPermissionChecker] allow rule 命中 → allow: rule={} path={}",
                    RuleQuery.ruleToString(allowRule), path);
            }
            return new PermissionResult.Allow(
                input,
                new PermissionDecisionReason.Rule(allowRule),
                null, false, null, List.of());
        }
        // ── 步骤 7: 兜底 → ask（read + outside working dir → 产出 Read rule 建议） ──
        // [IMP-4 G2 + GAP-3] 对齐 CC checkReadPermissionForTool 兜底（filesystem.ts:1178-1193）：
        //   suggestions = generateSuggestions(path,'read',permCtx,pathsToCheck)。
        //   兜底只在本链已判"不在工作目录"之后到达（step 6 isInWorkingDir 为 false 才继续），
        //   故 isOutsideWorkingDir 恒 true（CC :1183 注释同义）。
        // [批 E1 · O-2] reason 类型 = WorkingDir（CC filesystem.ts:1189-1192 恒用
        //   `{type:'workingDir', reason:'Path is outside allowed working directories'}`；
        //   旧值 Other("default ask for read outside working dir") 在 CC 全仓 grep 零命中，
        //   且与 write 侧同位置（WritePermissionChecker.java:274）自家不一致）。
        //   语义自证：该 return 的唯一可达条件 = 上方 step 6 isInWorkingDir == false，
        //   即"确定不在工作目录"⇒ 归因恒为 workingDir。read 分支
        //   （filesystem.ts:1426-1437）对目录 getDirectoryForPath → getPathsForPermissionCheck
        //   展开 → 逐条 createReadRuleSuggestion(dir,'session')，由 PermissionUpdates 统一承接。
        // [批 C / P5] 对齐 CC 2.1.334（abs=343583951 Hir="Path is outside allowed working directories"；
        //   abs=343934377/343937975 /add-dir & permissions.additionalDirectories）：
        //   只补全工作目录外说明、具体路径与授权指引，保持 Ask 判定与 WorkingDir 归因不变。
        List<PermissionUpdate> readSuggestions = PermissionUpdates.generateSuggestions(
            expanded, PermissionUpdates.OperationType.READ, permCtx.mode(), true);
        if (log.isDebugEnabled()) {
            log.debug("[ReadPermissionChecker] 工作目录外兜底 → ask: blockedPath={} expanded={} suggestions={}",
                path, expanded, readSuggestions);
        }
        return new PermissionResult.Ask(
            "NexusAI 请求读取 " + path + "，该路径在允许的工作目录外（Path is outside allowed working directories），"
                + "需要用户授权；可使用 /add-dir 或 permissions.additionalDirectories 添加允许目录",
            new PermissionDecisionReason.WorkingDir("Path is outside allowed working directories"),
            readSuggestions, path, input, null, false, null, List.of());
    }

    /**
     * expandPath：[FIX-A-R2] {@code ~} 与相对路径 → 绝对路径（委托
     * {@link PathGuard#expandPath(String, String)}，镜像 CC {@code utils/path.ts:32-85}）。
     *
     * <p>CC {@code expandPath} 同时展开 {@code ~}（→ homedir）、{@code ~/x}（→ home/x）、
     * 相对路径（→ resolve(baseDir, path).normalize()）与绝对路径（→ normalize()），
     * 防 {@code ~}/相对路径绕过 hook allowlist 与权限内容规则（CC FileReadTool.ts:389-390
     * 注释 "expand so hook allowlists can't be bypassed via ~ or relative paths"）。
     *
     * <p>[FIX-A-R2 升级] 旧实现只做 {@code ~} 展开（相对路径原样返回），导致相对
     * {@code file_path} 不命中绝对 deny/ask glob；本方法现委托 {@link PathGuard#expandPath}
     * 补齐相对→绝对展开（baseDir = 工具会话工作目录）。null 字节等非法输入 → try/catch
     * 回退原 path（fail-closed，落到后续可疑/UNC 检查兜底，不抛异常）。
     *
     * <p>包内共享：{@link WritePermissionChecker}（checkWritePermissionForTool 等价物，
     * 内部同样 expandPath 后做安全检查）复用本实现，保持单点。
     *
     * @param path    原始路径（可 null；null → 返回 null）
     * @param baseDir 相对路径解析基座（工具会话工作目录；null → PathGuard 回退 user.dir）
     * @return 展开后的绝对路径（平台原生格式、归一化）；非法输入回退原 path
     */
    static String expandPath(String path, java.nio.file.Path baseDir) {
        if (path == null) return null;
        try {
            return PathGuard.expandPath(path, baseDir != null ? baseDir.toString() : null);
        } catch (IllegalArgumentException e) {
            // null 字节等非法输入 → 回退原 path（backfill 阶段不阻断工具；fail-closed）
            if (log.isDebugEnabled()) {
                log.debug("[ReadPermissionChecker] expandPath 失败回退原 path: path={} cause={}",
                    path, e.getMessage());
            }
            return path;
        }
    }

    /**
     * 查 deny / ask rule（仅查 ruleContent 不为 null 的 content rule；whole-tool rule
     * 在更上层 ToolPermissionGate 已处理）。CC 行为近似。
     *
     * <p>[S08] 按展开路径逐条匹配（对齐 CC {@code matchingRuleForInput(pathToCheck, ...)}，
     * filesystem.ts:1084-1101/:1105-1122）：以 pathToCheck 构造合成 input（file_path），
     * 复用 RuleQuery 既有 matchesContent 匹配链（toolName 等价组 + glob/前缀/精确）。
     *
     * @param permCtx     权限上下文
     * @param tool        工具实例
     * @param pathToCheck 展开路径（original 或 symlink 目标）
     * @param deny        true=deny 桶；false=ask 桶
     * @param cwd         [P19] read 桶路径规则的 root-relative 匹配基准（会话 cwd，来自
     *                    {@code ctx.effectiveCwd()}）。CC {@code matchingRuleForInput} 的
     *                    cwd 来自 {@code ctx}；Java 的 {@code ToolPermissionContext} 不带 cwd
     *                    ⇒ 必须显式传。null → 按「无会话」回落（见 {@code RuleQuery}}）
     * @return 第一个 content 匹配的规则；无匹配返回 null
     */
    private static PermissionRule lookupRule(
            ToolPermissionContext permCtx, Tool tool, String pathToCheck, boolean deny, String cwd
    ) {
        JsonNode syntheticInput = JsonNodeFactory.instance.objectNode().put("file_path", pathToCheck);
        if (deny) {
            return RuleQuery.getDenyRuleByContentsForTool(permCtx, tool, syntheticInput, cwd);
        }
        // ask 桶走 getAskRuleByContentsForTool（仅查 ask 桶，对齐 CC ask 专用桶语义）。
        // deny 桶已在上方 deny=true 分支查过（无命中才走到这里），无需再查。
        return RuleQuery.getAskRuleByContentsForTool(permCtx, tool, syntheticInput, cwd);
    }

    /**
     * [P19] 会话 cwd 字符串形式 · 供 read 桶路径规则的 root-relative 匹配基准。
     *
     * <p>对齐 CC {@code matchingRuleForInput} 的 {@code getCwd()}（cwd 来自 ctx）：
     * 本仓 cwd 的唯一可信来源是 {@link ToolUseContext#effectiveCwd()}（⛔ 不经
     * ThreadLocal/MDC 读）。null → 交 {@code RuleQuery} 按「无会话」回落并 WARN 留痕。
     *
     * @param ctx 工具调用上下文（可 null）
     * @return 会话 cwd 字符串；无值返回 null
     */
    private static String cwdString(ToolUseContext ctx) {
        return ctx != null && ctx.effectiveCwd() != null ? ctx.effectiveCwd().toString() : null;
    }

    /**
     * 路径在工作目录内？对齐 CC {@code pathInAllowedWorkingPath}（filesystem.ts:683-707）：
     * <b>全部</b> pathsToCheck（original+symlink 展开全路径）必须落在某工作目录的展开形式内
     * ——任一解析路径越界即拒绝（CC :702-706 every/some 语义，fail-closed，防 symlink 目标
     * 逃逸工作目录的自动放行）。
     *
     * <p>工作目录侧同样做 original+symlink 展开（CC :696-698
     * {@code allWorkingDirectories flatMap getResolvedWorkingDirPaths}，双侧解析对称——
     * 防 resolved 输入路径 vs 未解析 cwd 的误拒）。
     *
     * <p><b>[OD-FINAL-3b] 白名单锚收敛</b>：工作目录白名单根取
     * {@code CwdResolution.getOriginalCwdLayer(ctx.sessionId())}（对齐 CC
     * {@code allWorkingDirectories} 锚 {@code getOriginalCwd()}，filesystem.ts:667-674）。
     * WHY：白名单根=会话启动/worktree 目录，cd 进子目录不变（CC originalCwd 会话稳定）。
     * {@code ctx.effectiveCwd()} 仅保留作 {@link #expandPath} 相对路径解析 baseDir（:180-182，
     * 相对路径基准应 getCwd 随 cd 变，与白名单锚区分语义，不混改）。
     *
     * <p>包内共享：{@link WritePermissionChecker} step3（acceptEdits 模式 + 工作目录内
     * → allow，CC filesystem.ts:1360-1375）与兜底 reason 判定复用。
     *
     * @param pathsToCheck 展开路径集合（getPathsForPermissionCheck 结果）
     * @param ctx          工具调用上下文（sessionId 取 originalCwdLayer 白名单锚 + additionalWorkingDirectories）
     * @return true = 全部展开路径都在某工作目录内
     */
    static boolean isInWorkingDir(List<String> pathsToCheck, ToolUseContext ctx) {
        if (ctx == null || pathsToCheck == null || pathsToCheck.isEmpty()) {
            return false;
        }
        // 工作目录双侧解析（CC :696-698）
        // [OD-FINAL-3b] 白名单锚 ctx.effectiveCwd() → CwdResolution.getOriginalCwdLayer
        // （对齐 CC allWorkingDirectories 锚 getOriginalCwd，filesystem.ts:667-674）。
        // getOriginalCwdLayer 恒非 null（worktree originalCwd 槽 ?? boundProject ?? user.dir），
        // 故删 effectiveCwd != null 守卫；additionalWorkingDirectories 保留（CC 集合语义）。
        List<Path> workingPaths = new ArrayList<>();
        String originalCwd = com.nexusai.application.agent.agent.CwdResolution
            .getOriginalCwdLayer(ctx.sessionId());
        for (String wp : PermissionPaths.getPathsForPermissionCheck(originalCwd)) {
            workingPaths.add(toNormalizedPath(wp));
        }
        var awd = ctx.additionalWorkingDirectories();
        if (awd != null) {
            for (var entry : awd.values()) {
                if (entry.path() == null) continue;
                for (String wp : PermissionPaths.getPathsForPermissionCheck(
                        Paths.get(entry.path()).toAbsolutePath().toString())) {
                    workingPaths.add(toNormalizedPath(wp));
                }
            }
        }
        if (workingPaths.isEmpty()) {
            return false;
        }
        // 全部路径必须落在某工作目录内（CC :702-706 pathsToCheck.every(...)）
        // OPD-WF5-02-03：内层比较委派 PathValidation.pathInWorkingPath（CC filesystem.ts:709-744）——
        // macOS /private/var→/var、/private/tmp→/tmp 归一 + 大小写归一（防 .cLauDe/CoMmAnDs case
        // 变体绕过），旧 Path.startsWith 大小写敏感已替换。
        for (String pathToCheck : pathsToCheck) {
            Path resolved = toNormalizedPath(pathToCheck);
            if (resolved == null) {
                return false;
            }
            boolean inside = false;
            for (Path wp : workingPaths) {
                if (PathValidation.pathInWorkingPath(resolved.toString(), wp.toString())) {
                    inside = true;
                    break;
                }
            }
            if (!inside) {
                if (log.isDebugEnabled()) {
                    log.debug("[ReadPermissionChecker] 路径不在任何工作目录（fail-closed）: pathToCheck={} workingPaths={}",
                        pathToCheck, workingPaths);
                }
                return false;
            }
        }
        return true;
    }

    /** 绝对化 + 归一化；解析失败（非法路径）返回 null（fail-closed）。 */
    private static Path toNormalizedPath(String p) {
        try {
            return Paths.get(p).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * step6「工作目录内 → allow」的默认 Allow result（updatedInput 回传原 input）。
     *
     * <p><b>reason = {@code Mode(PermissionMode.DEFAULT)}</b> · 对齐 CC
     * {@code utils/permissions/filesystem.ts:1146-1149}
     * {@code decisionReason: {type:'mode', mode:'default'}}。旧值
     * {@code Other("read permission default allow")} 与 CC 类型不符（[批 E1 · O-2b]）；
     * ⚠️ 该历史串已于 [批 E3] 退役 —— agent-memory 腿改用 CC 文案，本类不再产出它。
     *
     * <p>⚠️ 本方法<b>只</b>服务 step6 这一条腿。agent-memory 读 carve-out（step 4.5）在 CC
     * 该分支归因是 {@code other}（{@code filesystem.ts:1709-1718}）
     * ⇒ 走 {@link #agentMemoryReadAllow}，⛔ 两条腿不得再合并回一个方法
     * （合并必然把其中一条的 reason 类型写错 —— 这正是本批拆开的原因）。
     *
     * <p>bundled-skills 分支判定已迁至 {@link PathValidation#checkReadableInternalPath}
     * （OPD-WF5-02-02，isWithin 尾分隔符防 nonce 前缀攻击语义等价），本类不再重复。
     *
     * @param input 工具入参（原样回传 updatedInput）
     * @return Allow（reason = {@code Mode(PermissionMode.DEFAULT)}）
     */
    public static PermissionResult defaultAllow(JsonNode input) {
        return new PermissionResult.Allow(
            input,
            new PermissionDecisionReason.Mode(PermissionMode.DEFAULT),
            null, false, null, List.of());
    }

    /**
     * agent-memory 读 carve-out（step 4.5）的 Allow result · reason <b>保持 {@code Other}</b>。
     *
     * <p>对齐 CC {@code utils/permissions/filesystem.ts:1709-1718}
     * {@code decisionReason: {type:'other', reason:'Agent memory files are allowed for reading'}}
     * —— CC 该分支确实是 {@code other}，⛔ 不得改成 {@code Mode}。
     *
     * <p>[批 E3] reason 串已对齐 CC 文案 —— 原 Java 历史值
     * {@code "read permission default allow"} 退役。⭐ 换串<b>不掉判别力</b>：该串在本类中
     * 仍<b>只</b>由本方法产出（{@code defaultAllow} 现产 {@code Mode(DEFAULT)}），且与 step6 腿的
     * {@code Mode(DEFAULT)} 类型不同 ⇒
     * {@code ReadPermissionCheckerInternalPathTest#agentMemoryReadCarveOut_staysOtherNotModeDefault}
     * 的「命中 carve-out」与「未被 step6 兜住」两条判别均不受影响。
     *
     * @param input 工具入参（原样回传 updatedInput）
     * @return Allow（reason = {@code Other}）
     */
    static PermissionResult agentMemoryReadAllow(JsonNode input) {
        return new PermissionResult.Allow(
            input,
            new PermissionDecisionReason.Other("Agent memory files are allowed for reading"),
            null, false, null, List.of());
    }

    // ════════════════════════════════════════════════════════════════════════
    // [批 gate-allow-skip] CC `Wu` 等价物 —— 文件工具 read-before-write 门禁的「免门」判据
    // ════════════════════════════════════════════════════════════════════════

    /**
     * CC {@code bm}（**探针用 Read 工具占位对象**）等价物 —— 仅供 {@link #readLayerIsAllow}
     * 构造合成 Read 调用。
     *
     * <p><b>来源分级：我 dd 读发行产物看到</b>（{@code .../@anthropic-ai/claude-code/bin/claude.exe}
     * byte offset <b>200161381</b>，原文逐字）：
     * <pre>
     * var bm=new Proxy({name:nt,mcpInfo:void 0,familyParentToolName:void 0,aliasSkillToolNames:void 0,
     *                   getPath:(e)=&gt;String(e.file_path)},
     *   {get(e,n){if(typeof n==="symbol")return;if(n in e)return e[n];
     *      throw new P(`readPermissionDecisionForPath probe consulted unsupported tool property: ${n}`, …)}});
     * function wS(e,n){return $w(bm,{file_path:e},n)}      // off 200161740
     * </pre>
     * 即：CC 的逐路径 read 决策 {@code wS} = 拿<b>一个只为权限探针而造的占位工具</b>
     * （{@code name: nt} + {@code getPath: file_path}）+ 合成 input {@code {file_path}} 跑
     * {@code $w}（= {@code checkReadPermissionForTool}，off 200163639）。本 Java 占位工具
     * 就是同一形态的镜像。
     *
     * <p>✅ <b>来源分级：我实测</b>（Python 读 exe bytes · 命令 {@code data.find(b'var nt=')}）
     * —— {@code bm} 的结构、{@code wS} 的接线、<b>以及 {@code nt} 的值，三者同为实测档</b>，
     * 且 export/import 绑定链闭合（同 chunk 内 export，权限模块按名 import）：
     * <pre>
     * exe off 197960630: nt="Read",Vlr=new Set(["png","jpg","jpeg…   （{@code var nt=} 起于 197960626）
     * exe off 197960775: export{nt,Vlr,dYt}
     * exe off 199949877: import{nt}from"B:/~BUN/root/chunk-zs2aa29f.js"
     * </pre>
     * ⇒ 与下文「{@code nt="Read"}（exe off 197960630）」（同为实测档）<b>不再自相矛盾</b>。
     * ⛔ 本处曾写「{@code nt} 的值 = {@code "Read"}」= <b>我推断</b>、且「未直接观测到
     * {@code nt="Read"} 的赋值（{@code nt} 定义在本 exe 的其它 chunk 边界外，grep 未命中）」
     * —— 该「grep 未命中 / 未直接观测」是<b>假陈述</b>（一条 {@code data.find(b'var nt=')}
     * 即命中 197960626），已按实测改正；同时抹掉原先三条「推断依据」（已无必要）。
     *
     * <p>⛔ <b>不得</b>拿调用方自己的工具实例（Edit/Write）顶替：本仓规则匹配按工具名
     * <b>精确相等</b>分桶（{@code RuleQuery.toolNameMatches} = {@code equals}，
     * {@code RuleQuery.java:738}），用错实例会把 read 桶的 deny/ask 规则查空 ⇒ 判据偏松。
     * 权限链其余消费点只读 {@code getPath}/{@code name}，不读本占位工具的描述与 schema。
     */
    private static final Tool READ_TOOL_FOR_LAYER = new Tool() {
        @Override public String name() { return "Read"; }
        @Override public String description() {
            return "[internal] Wu 免门判据的 Read 工具占位（不注册、不可执行）";
        }
        /**
         * ⛔ 必须 override：{@link Tool#getPath} 的 default 返回 null，而本仓
         * {@link #check} 第一道就是 `tool.getPath(input)`——不 override 会走「缺少 path → ask」，
         * 免门判据<b>恒 false</b>（本批实测踩过：dc 用例里判据恒 false，日志
         * {@code [ReadPermissionChecker] 缺少 path（tool.getPath=null/空）→ ask: tool=Read}）。
         * 语义与 CC {@code bm} 的 {@code getPath:(e)=>String(e.file_path)} 逐字同源。
         */
        @Override public String getPath(JsonNode input) {
            return input == null ? null : input.path("file_path").asText(null);
        }
        @Override public JsonNode inputSchema() { return JsonNodeFactory.instance.objectNode(); }
        @Override public com.nexusai.application.agent.tool.AgentToolResult<?> execute(
                com.nexusai.application.agent.tool.ToolUseBlock call) {
            // 结构性不可达：本实例从不进 ToolRegistry、从不被 executor 调度。
            return com.nexusai.application.agent.tool.ToolResult.error(
                call.id(), "[internal] READ_TOOL_FOR_LAYER 仅用于权限层判定，不可执行");
        }
    };

    /**
     * 该路径的 <b>read 权限层是否 allow</b> —— CC {@code Wu(path, permissions)} 等价物。
     *
     * <h2>CC 真源（来源分级：我 dd 读发行产物看到 · exe byte offset 200161787）</h2>
     * <pre>
     * function Wu(e,n){if(Es(n,bm)!==null||wd(n,bm)!==null)return!1;switch(Bu([e],n).layer){
     *   case"allow":return!0;
     *   case"path-mode-ask":return n.mode==="bypassPermissions";
     *   case"bare-deny":case"path-deny":case"path-rule-ask":case"bare-ask":return!1}}
     * </pre>
     * {@code Bu([path],n).layer} 的档位由 CC 逐路径 read 决策
     * {@code wS(path,n)=$w(Read,{file_path:path},n)}（exe off 200161740 / 200163639）决定：
     * {@code bare-deny}=Read 桶 whole-tool deny 规则命中；
     * {@code path-deny}=该路径 read 决策 deny；{@code path-rule-ask}=该路径 read 决策 ask
     * 且归因为 rule；{@code bare-ask}=Read 桶 whole-tool ask 规则命中；
     * {@code path-mode-ask}=该路径 read 决策 ask 且归因<b>非</b> rule；{@code allow}=其余。
     *
     * <h2>本仓映射（等价物 + 与 CC 的差别）</h2>
     * <ul>
     *   <li>{@code bare-deny}/{@code bare-ask} → {@link RuleQuery#getDenyRuleForTool} /
     *       {@link RuleQuery#getAskRuleForTool}（Read 桶 whole-tool 规则；本仓 read 决策链
     *       {@link #check} <b>不</b>查 whole-tool 桶，故必须在这里补，否则 cc 语义丢失）。</li>
     *   <li>{@code path-deny}/{@code path-rule-ask}/{@code allow} → 直接取
     *       {@link #check}（= {@code $w} 等价物；本仓 step5 edit-implies-read 也含在内）。</li>
     *   <li>{@code path-mode-ask} → 本仓 {@link PermissionResult.Ask} 且
     *       {@code reason} <b>不是</b> {@link PermissionDecisionReason.Rule}；
     *       CC 该档只在 {@code bypassPermissions} 模式放行，本方法同款。</li>
     * </ul>
     *
     * <h2>⚠️ 与 CC 的<b>分档</b>（第三方模型同宽；仅一方模型本仓更松）</h2>
     * CC 的真实门禁条件是 {@code Ue = !Jbt(model,remoteCall) && !Uu(tool,tools) && Wu(path,permissions)}
     * —— 即 {@code !Jbt(model,remoteCall) && G9(...)}，而
     * {@code G9(e,n,r,s){return !Uu(e,r) && Wu(n,s)}}（<b>我 dd 读发行产物看到</b> · exe off 200163140），
     * {@code Uu(e,n){return n.some(r=>Ut(r,e)) && !n.some(r=>Ut(r,nt)) && !n.some(r=>Ut(r,Cl))}}
     * （exe off 200163047）。
     * <p>⭐ 两个<b>否定项</b>常量（我 dd 读发行产物看到）：{@code nt="Read"}（exe off 197960630）、
     * {@code Cl="REPL"}（exe off 199683797）—— ⛔ <b>不是 Edit</b>。故
     * {@code Uu("Edit",tools)} =「工具表含 Edit」<b>且「工具表不含 Read」且「不含 REPL」</b>。
     * <p>⚠️ 由此<b>推翻</b>本批之前的错误断言（曾称「可用工具表必含 Edit ⇒ {@code Uu} 恒真 ⇒
     * {@code G9} 恒假 ⇒ 那条例外永不触发」）：正常会话的工具表<b>含 Read</b> ⇒
     * {@code !n.some(Read) = false} ⇒ {@code Uu=false} ⇒ {@code !Uu=true} ⇒
     * <b>那条例外在 CC 里是活的（会触发）</b>。语义亦自洽：「模型手上没有 Read（读不了）
     * 就不该要求它先读」。旁证：内联版 {@code oo()}（{@code function oo(e,r)} 起始于 exe off
     * <b>213980847</b>）显式写
     * {@code if(s.length>0 && !s.some(g=>Ut(g,nt)) && !s.some(g=>Ut(g,Cl))) return !1}。
     * ⚠️ 本处曾误写 {@code 213980960}（该字节已落在 {@code oo} 函数体<b>之后</b>、下一函数
     * {@code lMt} 的文本中间）—— 已按 dd 实测更正（同处其余 offset 一并对齐复核，见本类
     * {@link #readLayerIsAllow} javadoc）。
     * <p>⭐⭐ 分档结论：对<b>第三方模型</b>（{@code Jbt}=false，用户环境 deepseek 即此类）
     * ⇒ {@code Ue ≡ Wu} ⇒ <b>本仓丢弃 {@code Jbt}/{@code Uu} 后与 CC 同宽</b>；
     * <b>只有一方模型</b>（{@code Jbt}=true ⇒ CC 侧免门恒关）时，本仓不实现 {@code Jbt} ⇒
     * <b>本仓才比 CC 松</b>。用户 2026-09-22 裁定「不看模型、不看格式」⇒ 本仓<b>只抄 {@code Wu}</b>，
     * 这是裁定下的取舍，不是「对齐 CC」。
     * <p>另：CC 的 Write 侧还有收窄 {@code !jPt(path)}（{@code jPt}=归一尾部 {@code .}/空格后扩展名是
     * {@code .ipynb}，exe off 203517756 + {@code sz} off 197061992）—— 即 CC 的 Write 免门不覆盖
     * Notebook 文件；本仓已在 {@code WriteFileTool} 门禁 1 同款补上（{@code isNotebookPath}）。
     *
     * <p><b>失败姿态 = fail-closed</b>：{@code path}/{@code ctx}/{@code permissionContext} 缺失、
     * 或 read 决策链抛异常（含未注入 {@link WritePermissionChecker} 的 fail-loud ISE）⇒ 返回
     * {@code false}（= 不免门 = 维持拒绝），⛔ 绝不 fail-open。
     *
     * @param path 已解析的绝对路径（调用方用 {@code guard.resolve(...)} 的规范化绝对路径）
     * @param ctx  工具调用上下文（须带 permissionContext，否则 fail-closed）
     * @return true = 该路径 read 层判 allow（可免 read-before-write 门禁）
     */
    public boolean readLayerIsAllow(String path, ToolUseContext ctx) {
        if (path == null || path.isBlank() || ctx == null) {
            if (log.isInfoEnabled()) {
                log.info("[Wu 免门判据] 输入不完整 → false（fail-closed）: path={} ctx是否存在={}",
                    path, ctx != null);
            }
            return false;
        }
        ToolPermissionContext permCtx = ctx.permissionContext();
        if (permCtx == null) {
            if (log.isInfoEnabled()) {
                log.info("[Wu 免门判据] permissionContext 缺失 → false（fail-closed）: path={}", path);
            }
            return false;
        }
        try {
            // CC Wu 首行: if(Es(n,bm)!==null||wd(n,bm)!==null)return!1;
            PermissionRule bareDeny = RuleQuery.getDenyRuleForTool(permCtx, READ_TOOL_FOR_LAYER);
            if (bareDeny != null) {
                if (log.isInfoEnabled()) {
                    log.info("[Wu 免门判据] Read 桶 whole-tool deny 规则命中 → false（bare-deny）: "
                        + "path={} rule={}", path, RuleQuery.ruleToString(bareDeny));
                }
                return false;
            }
            PermissionRule bareAsk = RuleQuery.getAskRuleForTool(permCtx, READ_TOOL_FOR_LAYER);
            if (bareAsk != null) {
                if (log.isInfoEnabled()) {
                    log.info("[Wu 免门判据] Read 桶 whole-tool ask 规则命中 → false（bare-ask）: "
                        + "path={} rule={}", path, RuleQuery.ruleToString(bareAsk));
                }
                return false;
            }
            JsonNode syntheticReadInput =
                JsonNodeFactory.instance.objectNode().put("file_path", path);
            PermissionResult readDecision = check(READ_TOOL_FOR_LAYER, syntheticReadInput, ctx);
            if (readDecision instanceof PermissionResult.Allow) {
                if (log.isInfoEnabled()) {
                    log.info("[Wu 免门判据] read 层判 allow → true: path={} reason={}",
                        path, ((PermissionResult.Allow) readDecision).reason());
                }
                return true;
            }
            if (readDecision instanceof PermissionResult.Ask ask
                    && !(ask.reason() instanceof PermissionDecisionReason.Rule)) {
                // CC layer==="path-mode-ask" → return n.mode==="bypassPermissions"
                boolean bypass = permCtx.mode() == PermissionMode.BYPASS_PERMISSIONS;
                if (log.isInfoEnabled()) {
                    log.info("[Wu 免门判据] read 层判「非规则归因 ask」（path-mode-ask）→ mode={} "
                        + "→ {}: path={} reason={}", permCtx.mode(), bypass, path, ask.reason());
                }
                return bypass;
            }
            if (log.isInfoEnabled()) {
                log.info("[Wu 免门判据] read 层未判 allow → false: path={} decision={}",
                    path, readDecision.getClass().getSimpleName());
            }
            return false;
        } catch (RuntimeException e) {
            // fail-closed：read 决策链异常（含 WritePermissionChecker 未注入的 fail-loud ISE）
            // ⇒ 不免门 = 维持 read-before-write 拒绝。⛔ 绝不 fail-open。
            if (log.isWarnEnabled()) {
                log.warn("[Wu 免门判据] read 决策链抛异常 → false（fail-closed）: path={} cause={}",
                    path, e.toString());
            }
            return false;
        }
    }
}