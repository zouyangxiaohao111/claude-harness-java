package com.nexusai.apis.team;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexusai.application.agent.agent.CwdResolution;
import com.nexusai.application.agent.subagent.AutonomousAgentLoop;
import com.nexusai.application.agent.team.SpawnInProcess;
import com.nexusai.application.agent.team.TeamHelpers;
import com.nexusai.application.agent.team.TeamStatusPublisher;
import com.nexusai.application.agent.team.TeammateMailbox;
import com.nexusai.application.agent.tool.AgentToolResult;
import com.nexusai.application.agent.tool.ToolUseBlock;
import com.nexusai.application.agent.tool.ToolUseContext;
import com.nexusai.application.agent.tool.impl.TeamCreateTool;
import com.nexusai.application.agent.tool.impl.TeamDeleteTool;
import com.nexusai.infra.exception.ConflictException;
import com.nexusai.infra.exception.NotFoundException;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.infra.util.SwarmConstants;
import com.nexusai.model.team.dto.SpawnMemberRequest;
import com.nexusai.model.team.dto.TeamCreateRequest;
import com.nexusai.model.team.dto.TeamDto;
import com.nexusai.model.team.dto.TeamMemberDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Team REST 族 · 对齐 nexusai/docs/team-panel-design.md §3.3（前端设计契约权威）。
 *
 * <p>端点：
 * <ul>
 *   <li>GET /api/v1/teams —— 枚举 {configHome}/teams 下含 config.json 的子目录 → List&lt;TeamDto&gt;；</li>
 *   <li>GET /api/v1/teams/{teamName} —— 详情（config.json 的 team + members + teammateStatuses）；</li>
 *   <li>POST /api/v1/teams —— 创建（复用 TeamCreateTool.execute，每 leader 一 team 守卫/自动换名/落库）；</li>
 *   <li>DELETE /api/v1/teams/{teamName} —— 解散（复用 TeamDeleteTool.deleteTeamByName，活跃成员 → 409）；</li>
 *   <li>POST/DELETE /api/v1/teams/{teamName}/members[/{agentId}] —— 成员 join/leave（可选，发布状态）；</li>
 *   <li>GET /api/v1/teams/{teamName}/inbox —— B1 轮询兜底（纯读；标读不在此层，见 C2 说明）。</li>
 * </ul>
 *
 * <p>状态变化 STOMP：创建/解散/成员加入退出 → TeamStatusPublisher 推
 * {@code /topic/teams/{teamName}/status}（design doc §3.3）。REST 风格对齐 McpServerController
 * （@RestController + @RequestMapping + @Autowired 字段注入）；sessionId 解析对齐 MemoryController
 * （批 3a：query {@code ?sessionId=} **必填**，缺 ⇒ 400；不再回落 MDC）。错误契约：ValidationException→400 / ConflictException→409 /
 * NotFoundException→404（GlobalExceptionHandler 转 RFC 7807）。
 */
@RestController
@RequestMapping("/api/v1/teams")
public class TeamController {

    private static final Logger log = LoggerFactory.getLogger(TeamController.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private TeamHelpers teamHelpers;
    @Autowired private TeamStatusPublisher teamStatusPublisher;
    // 无 bean（测试直构）→ 端点 404/500 语义外容错（@Autowired(required=false)）
    @Autowired(required = false) private TeamCreateTool teamCreateTool;
    @Autowired(required = false) private TeamDeleteTool teamDeleteTool;
    // [perm-timeout #136] in-process teammate 注册表访问入口（registry() 惰性创建）· 无 bean（测试直构）→ kill 端点 404
    @Autowired(required = false) private SpawnInProcess spawnInProcess;
    /** [Fix-Lifecycle] 任务释放服务（removeMember 时一次性解绑未完成任务）。 */
    @Autowired(required = false) private com.nexusai.application.agent.tasks.TaskService taskService;
    /** [Fix-Lifecycle] 受信 teammate_terminated 通知队列（复用现有 NotificationQueue）。 */
    @Autowired(required = false) private com.nexusai.application.agent.tasks.NotificationQueue notificationQueue;

    /**
     * [批 3a] 会话标识解析 · REST 入口**必填**（(a) 类 fail loud）：缺 / 空白 ⇒ 400。
     *
     * <p>旧实现（query {@code ?sessionId=} → 裸 MDC 会话槽兜底 → 仍可 null）有两个缺陷：
     * <b>①</b> MDC 第三态会读到上一请求残留的**别的会话** id ⇒ 以别的会话身份建/查/删 team；
     * <b>②</b> 返回 null 被下游当「无会话上下文」静默降级（{@code list} 更因此跳过
     * 会话过滤返回**全部会话**的 team = 跨会话名册泄漏，见 {@link #list}）。
     *
     * <p>[批 3c] 会话标识由本方法<b>显式返回</b>给各端点（{@code ctx.sessionId()} / 工具形参 /
     * {@code SpawnContext.leadSessionId} 均为显式载体）；原「写 MDC 单向传播」已删 —— 下游不再有
     * 任何经 MDC 读会话的通道。
     */
    private String requireSessionId(String sessionIdParam, String endpoint) {
        if (sessionIdParam == null || sessionIdParam.isBlank()) {
            log.warn("[TeamController] {} 缺少会话标识 ?sessionId= → 400（会话态显式化，不再回落 MDC）",
                endpoint);
            throw new ValidationException("sessionId is required (" + endpoint + ")");
        }
        return sessionIdParam;
    }

    /**
     * 从 team config.json 读 leadSessionId（public {@link TeamHelpers#readConfig} 返回 JSON
     * 字符串，ENOENT → null；config 由创建时 {@code TeamCreateTool.buildConfigJson} 写入
     * leadSessionId）。用途 = <b>会话隔离判据</b>（list/get 比对调用方会话）+ spawnMember 的
     * parentSessionId（team 的 lead 会话）。
     * <p>[批 3a] 旧 javadoc 所载「REST 解散前端默认不带 sessionId → 反查该列兜底」的用途已删除：
     * delete 现为 sessionId 必填（缺 ⇒ 400），不再用 config 反查替换调用方身份。
     *
     * @param teamName 团队名
     * @return config.leadSessionId（字符串）；config 缺失 / 解析失败 → null
     */
    private String leadSessionIdFromConfig(String teamName) {
        try {
            String cfg = teamHelpers.readConfig(teamName);
            if (cfg == null) {
                return null;
            }
            com.fasterxml.jackson.databind.JsonNode root =
                com.fasterxml.jackson.databind.json.JsonMapper.builder().build().readTree(cfg);
            return root.path("leadSessionId").asText(null);
        } catch (Exception e) {
            log.warn("[TeamController] 反查 team={} leadSessionId 失败: {}", teamName, e.getMessage());
            return null;
        }
    }

    /**
     * GET /api/v1/teams → 枚举 {configHome}/teams 下含 config.json 的子目录 → List&lt;TeamDto&gt;。
     *
     * <p>[team-panel-backend-bugfix2] 会话隔离（用户拍板「不同会话看到不同 team」）：仅返回
     * {@code config.leadSessionId == sessionId} 的 team（对齐 multi-session-vs-cc-single-session
     * 铁律 + STOMP 事件按 leadSessionId 推会话级 topic）。
     *
     * <p><b>[批 3a 缺陷修复]</b> 旧实现：{@code sid} 为 null 时**跳过**整个会话过滤 → 返回
     * <b>全部会话</b>的 team（跨会话名册泄漏）；而同文件旧 javadoc 自称「sessionId 缺失 →
     * fail-loud 空列表（不回退全局，防跨会话名册泄漏）」——是<b>假注释</b>（代码从不产生空列表）。
     * 现 sessionId <b>必填</b>（缺 ⇒ 400），过滤无条件生效，泄漏路径从结构上不存在。
     */
    @GetMapping
    public List<TeamDto> list(@RequestParam(value = "sessionId", required = false) String sessionId) {
        String sid = requireSessionId(sessionId, "GET /api/v1/teams");
        Path teamsDir = TeammateMailbox.getTeamsDir();
        List<TeamDto> out = new ArrayList<>();
        if (Files.isDirectory(teamsDir)) {
            try (Stream<Path> s = Files.list(teamsDir)) {
                s.filter(Files::isDirectory)
                        .filter(dir -> Files.exists(dir.resolve("config.json")))
                        .forEach(dir -> {
                            String teamName = dir.getFileName().toString();
                            String lead = leadSessionIdFromConfig(teamName);
                            if (!sid.equals(lead)) {
                                return;     // 非本会话领导的 team → 不返回（跨会话名册隔离）
                            }
                            TeamDto dto = teamStatusPublisher.toDto(teamName);
                            if (dto != null) {
                                out.add(dto);
                            }
                        });
            } catch (IOException e) {
                log.warn("[TeamController] list 枚举失败: {}", e.toString());
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("[TeamController] GET /api/v1/teams → {} teams (session={})", out.size(), sid);
        }
        return out;
    }

    /**
     * GET /api/v1/teams/{teamName} → TeamDto（name/members/teammateStatuses）；config 缺失 → 404。
     *
     * <p>[team-panel-backend-bugfix2] 会话隔离：config.leadSessionId 不匹配当前会话 → 404
     * （防跨会话名册泄漏，对齐 list() 会话过滤）。
     * <p><b>[批 3a]</b> sessionId <b>必填</b>（缺 ⇒ 400）：旧实现「无 sessionId → 不拦截」等于给出
     * 跨会话读任意 team 详情（含成员名册）的免鉴权入口。
     */
    @GetMapping("/{teamName}")
    public TeamDto get(@PathVariable String teamName,
                       @RequestParam(value = "sessionId", required = false) String sessionId) {
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        requireSessionId(sessionId, "GET /api/v1/teams/{teamName}");
        String lead = leadSessionIdFromConfig(teamName);
        if (lead == null || !sessionId.equals(lead)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        TeamDto dto = teamStatusPublisher.toDto(teamName);
        if (dto == null) {
            throw new NotFoundException("Team " + teamName + " config not readable");
        }
        if (log.isDebugEnabled()) {
            log.debug("[TeamController] GET /api/v1/teams/{} → name={} members={}",
                teamName, dto.name(), dto.members() == null ? 0 : dto.members().size());
        }
        return dto;
    }

    /**
     * POST /api/v1/teams → 复用 TeamCreateTool.execute（每 leader 一 team 守卫 / 自动换名 / 落库 /
     * 会话列 teamContext）。"created" 状态由 TeamCreateTool 内部发布（REST 与 LLM 工具双路径同步）。
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TeamDto create(@RequestBody TeamCreateRequest req) {
        if (teamCreateTool == null) {
            throw new NotFoundException("TeamCreateTool bean unavailable");
        }
        if (req == null || req.teamName() == null || req.teamName().isBlank()) {
            throw new ValidationException("teamName is required");
        }
        // [批 3a] sessionId 必填（body.sessionId；缺 / 空白 ⇒ 400）——team 归属哪个会话是结构性数据
        //   （config.leadSessionId + sessions.team_context 双写），缺失则建出的 team 无会话锚。
        String sessionId = requireSessionId(req.sessionId(), "POST /api/v1/teams");
        ObjectNode input = JsonNodeFactory.instance.objectNode();
        input.put("team_name", req.teamName());
        if (req.description() != null) {
            input.put("description", req.description());
        }
        if (req.agentType() != null) {
            input.put("agent_type", req.agentType());
        }
        ToolUseBlock block = new ToolUseBlock(UUID.randomUUID().toString(), TeamCreateTool.NAME, input);
        // [session-id-short] sessionId 已 short，直传（不再 canonicalUuid 派生 UUID）
        ToolUseContext ctx = ToolUseContext.of(null, sessionId);
        AgentToolResult<?> result = teamCreateTool.execute(block, ctx);
        String raw = String.valueOf(result.data());
        JsonNode dataNode = parseToolResult(result.data());
        String teamName = dataNode != null ? dataNode.path("team_name").asText(null) : null;
        if (teamName == null || teamName.isBlank()) {
            // 工具错误（validation / 每 leader 一 team 守卫）→ 4xx 语义映射
            if (raw.contains("Already leading")) {
                throw new ConflictException(raw);
            }
            throw new ValidationException(raw);
        }
        if (log.isInfoEnabled()) {
            log.info("[TeamController] POST /api/v1/teams → created team={} sessionId={}", teamName, sessionId);
        }
        return teamStatusPublisher.toDto(teamName);
    }

    /**
     * DELETE /api/v1/teams/{teamName} → TeamDeleteTool.deleteTeamByName（活跃成员守卫拒删 → 409）。
     * 成功：cleanup 目录 + 清会话 teamContext 列 + 发布 "deleted" 状态。
     */
    @DeleteMapping("/{teamName}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String teamName,
                                                      @RequestParam(required = false) String sessionId) {
        if (teamDeleteTool == null) {
            throw new NotFoundException("TeamDeleteTool bean unavailable");
        }
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        // [批 3a] sessionId 必填（缺 ⇒ 400）。旧实现「缺值 → MDC 兜底 → 仍缺则从 team config 的
        //   leadSessionId 反查」（[team-panel-backend-bugfix] 的临时兜底：当时前端解散不带 sessionId）。
        //   该反查会把「调用方想用哪个会话」替换成「team 创建时的 lead 会话」——即**用别的会话的
        //   身份**去清 sessions.team_context，跨会话副作用。前端 TeamPanel.dissolveTeam 现已显式传
        //   当前会话（= lead），兜底分支删除。
        String sid = requireSessionId(sessionId, "DELETE /api/v1/teams/{teamName}");
        AgentToolResult<?> result = teamDeleteTool.deleteTeamByName(teamName, sid, 0, "rest-" + UUID.randomUUID());
        JsonNode dataNode = parseToolResult(result.data());
        boolean ok = dataNode != null && dataNode.path("success").asBoolean(false);
        if (ok) {
            if (log.isInfoEnabled()) {
                log.info("[TeamController] DELETE /api/v1/teams/{} → 已解散 sessionId={}", teamName, sid);
            }
            return ResponseEntity.ok(Map.of("success", true));
        }
        String message = dataNode != null ? dataNode.path("message").asText("")
                : String.valueOf(result.data());
        log.warn("[TeamController] DELETE /api/v1/teams/{} → 拒删: {}", teamName, message);
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new java.util.HashMap<>(Map.of("success", false, "message", message)));
    }

    /** (可选) POST /api/v1/teams/{teamName}/members → TeamHelpers.appendTeamMember + 发布 member_joined。 */
    @PostMapping("/{teamName}/members")
    public TeamDto addMember(@PathVariable String teamName, @RequestBody TeamMemberDto member) {
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        if (member == null || member.agentId() == null || member.agentId().isBlank()
                || member.name() == null || member.name().isBlank()) {
            throw new ValidationException("agentId and name are required");
        }
        boolean added = teamHelpers.appendTeamMember(teamName, new TeamHelpers.TeamMemberRef(
            member.agentId(), member.name(), member.agentType(), member.model(), null,
            member.color(), false, member.tmuxPaneId(), member.cwd(), member.backendType()));
        if (!added) {
            throw new ValidationException("Team " + teamName + " has no members array");
        }
        teamStatusPublisher.publish(teamName, "member_joined");
        if (log.isInfoEnabled()) {
            log.info("[TeamController] POST /api/v1/teams/{}/members → 成员加入 agentId={} name={}",
                teamName, member.agentId(), member.name());
        }
        return teamStatusPublisher.toDto(teamName);
    }

    /**
     * [team-panel-backend] POST /api/v1/teams/{teamName}/members/spawn → 前端「启动成员」→ spawn
     * 真实 in-process 子代理（CC 无此 REST，造端点包装 SpawnInProcess.spawnInProcessTeammate，
     * spawnInProcess.ts:104-216）。name 必填（agentId = formatAgentId(name, teamName) = name@team，
     * spawnInProcess.ts:112）；缺 name 后端只 fork 不入队，前端已校验。
     *
     * <p>流程：校验 bean/team/name → 构造 InProcessSpawnConfig（subagentType 空 → 回落
     * "general-purpose"；color=null / planModeRequired=false / model=null；cwd =
     * CwdResolution.getCwd(显式 sessionId)）→ SpawnContext(leadSessionId 反查, "rest-"+UUID) →
     * spawnInProcessTeammate → 失败 → 409；成功 → 显式 publish member_joined（对齐 addMember:286，
     * spawnInProcessTeammate 内部仅 appendTeamMember 成功时推，端点兜底）+ toDto 返回含新成员。
     * 失败契约：spawnInProcess 未接线 / team 不存在 → 404；name 缺失 → 400（ValidationException）；
     * spawn 失败 → 409（ConflictException）；<b>[fail-loud 2026-09-22] team config.json 反查不到真实
     * leadSessionId</b>（缺字段 / 空串 / 伪造值）→ 409 + Problem.detail 载四要素文案
     * （{@link com.nexusai.application.agent.team.MissingLeaderSessionException}；⛔ 不再回落到进程级
     * UUID 生成幻影会话）。
     */
    @PostMapping("/{teamName}/members/spawn")
    @ResponseStatus(HttpStatus.CREATED)
    public TeamDto spawnMember(@PathVariable String teamName,
                               @RequestParam(value = "sessionId", required = false) String sessionId,
                               @RequestBody SpawnMemberRequest req) {
        if (spawnInProcess == null) {
            throw new NotFoundException("SpawnInProcess bean unavailable");
        }
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw new ValidationException("name is required (agentId = name@team)");
        }
        // [批 3a] 会话标识必填（缺 ⇒ 400）：旧实现 cwd 走 CwdResolution.getCwd(null)（无会话 →
        //   L4 user.dir 兜底 = JVM 启动目录）→ 新成员的工作目录与本会话无关（错项目）。
        //   现按**显式收到的会话**解析 cwd（CwdResolution.getCwd 恒非 null：L1 override → L2 sessionCwd
        //   → L3 boundProject → L4 user.dir）。
        String sid = requireSessionId(sessionId, "POST /api/v1/teams/{teamName}/members/spawn");
        String cwd = CwdResolution.getCwd(sid);
        SpawnInProcess.InProcessSpawnConfig config = new SpawnInProcess.InProcessSpawnConfig(
            req.name(), teamName, req.prompt(), null /*color*/, false /*planModeRequired*/,
            null /*model*/, req.subagentType() != null ? req.subagentType() : "general-purpose", cwd);
        // [team-cc-align fixPlan5] parentSessionId = team config.leadSessionId（short 直键，
        //   对齐 session-id-short）；原 null → SpawnInProcess:227-228 兜底 TaskService.getTaskListId()
        //   （rest 线程 = 进程级 UUID）→ 成员 parentSessionId/attachment/outboundSink 错位。
        String leadSessionId = leadSessionIdFromConfig(teamName);
        SpawnInProcess.SpawnContext ctx = new SpawnInProcess.SpawnContext(leadSessionId, "rest-" + UUID.randomUUID());
        SpawnInProcess.InProcessSpawnOutput out;
        try {
            out = spawnInProcess.spawnInProcessTeammate(config, ctx);
        } catch (com.nexusai.application.agent.team.MissingLeaderSessionException e) {
            // [fail-loud · 2026-09-22 用户裁定] config.json 反查不到真实 leadSessionId
            //   （无该字段 / 空串 / 落的是进程兜底 UUID 等伪造值）⇒ SpawnInProcess 入口直接抛，
            //   ⛔ 不再回落进程级 UUID 生成幻影会话。此处 = **REST 边界单点翻译**（本仓既有范式）：
            //   保全栈（log.error，供排障）+ 转 409 沿用本端点既有「spawn 失败 → 409」契约
            //   （⛔ 不改成 400/500 —— 契约变更需用户裁定）。异常文案自带
            //   环节/期望/实际/如何修 四要素，直接进 Problem.detail 供前端展示。
            log.error("[TeamController] POST /api/v1/teams/{}/members/spawn → Leader 会话缺失，"
                + "拒绝启动成员（fail-loud，⛔ 不伪造会话键）: name={} leadSessionId={}",
                teamName, req.name(), leadSessionId, e);
            throw new ConflictException(e.getMessage());
        }
        if (!out.success()) {
            throw new ConflictException(out.error() != null ? out.error() : "spawn failed");
        }
        // [team-panel-backend-bugfix2] member_joined 已由 SpawnInProcess.spawnInProcessTeammate 内部
        //   appendTeamMember 成功时统一发布（SpawnInProcess.java:340-342，Agent 工具 + REST 双路径
        //   一致）；端点不再重复 publish，防双发（与 killMember 去重同理）。
        if (log.isInfoEnabled()) {
            log.info("[TeamController] POST /api/v1/teams/{}/members/spawn → 已启动成员 name={} "
                + "agentId={} subagentType={}（member_joined 由 SpawnInProcess 统一发布）", teamName,
                req.name(), SpawnInProcess.formatAgentId(req.name(), teamName),
                req.subagentType() != null ? req.subagentType() : "general-purpose");
        }
        return teamStatusPublisher.toDto(teamName);
    }

    /** (可选) DELETE /api/v1/teams/{teamName}/members/{agentId} → removeMemberByAgentId + 发布 member_left。 */
    @DeleteMapping("/{teamName}/members/{agentId}")
    public TeamDto removeMember(@PathVariable String teamName, @PathVariable String agentId) {
        // [批单 D1] 手动删除动作开始时的当前时间快照，作为 onlyIfJoinedBefore 守卫：
        // joinedAt >= deleteSnapshotMs 表示成员在删除动作开始后刚重新加入/resume，跳过删除。
        long deleteSnapshotMs = System.currentTimeMillis();
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        if (!teamHelpers.removeMemberByAgentId(teamName, agentId, deleteSnapshotMs)) {
            throw new NotFoundException("Member " + agentId + " not in team " + teamName);
        }
        teamStatusPublisher.publish(teamName, "member_left");
        teamHelpers.syncTeamContextTeammates(teamName);
        // [Fix-Lifecycle] 一次性清理闸：并发下若已被 shutdown/kill 抢占则不双解绑不双发 teammate_terminated
        AutonomousAgentLoop liveLoop = spawnInProcess != null
            ? spawnInProcess.registry().findByAgentId(agentId).orElse(null) : null;
        if (liveLoop == null || liveLoop.claimTerminalCleanup()) {
            String memberName = extractMemberName(agentId);
            String termMsg = memberName + " was terminated.";
            if (taskService != null) {
                try {
                    com.nexusai.application.agent.tasks.UnassignTasksResult unassignResult =
                        taskService.unassignTeammateTasks(teamName, agentId, memberName, "terminated");
                    if (unassignResult != null && unassignResult.notificationMessage() != null
                            && !unassignResult.notificationMessage().isBlank()) {
                        termMsg = unassignResult.notificationMessage();
                    }
                } catch (Exception e) {
                    log.warn("[TeamController] removeMember 解绑任务失败 team={} agent={}: {}",
                        teamName, agentId, e.getMessage());
                }
            }
            String ownerSessionId = leadSessionIdFromConfig(teamName);
            if (ownerSessionId == null || ownerSessionId.isBlank()
                    || com.nexusai.common.SessionKeys.isNoSession(ownerSessionId)) {
                log.warn("[TeamController] removeMember 拒绝入队 teammate_terminated：ownerSessionId 非法({}) team={} agent={}",
                    ownerSessionId, teamName, agentId);
            } else if (notificationQueue != null) {
                com.nexusai.application.agent.tasks.NotificationQueue.QueueItem item =
                    com.nexusai.application.agent.tasks.NotificationQueue.createTrustedTeammateTerminatedItem(
                        ownerSessionId, teamName, agentId, memberName, termMsg);
                if (item == null || !notificationQueue.tryEnqueuePendingNotification(item)) {
                    log.warn("[TeamController] removeMember 受信 teammate_terminated 入队被拒（会话已关闭/无效）team={} agent={} session={}",
                        teamName, agentId, ownerSessionId);
                }
            }
        }
        if (log.isInfoEnabled()) {
            log.info("[TeamController] DELETE /api/v1/teams/{}/members/{} → 成员退出", teamName, agentId);
        }
        return teamStatusPublisher.toDto(teamName);
    }

    private static String extractMemberName(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return "teammate";
        }
        int at = agentId.indexOf('@');
        return at > 0 ? agentId.substring(0, at) : agentId;
    }

    /**
     * [perm-timeout #136] POST /api/v1/teams/{teamName}/members/{agentId}/kill → 停止运行中
     * in-process teammate。对齐 CC InProcessTeammateTask.tsx:27-30 kill →
     * killInProcessTeammate（spawnInProcess.ts:227-328）。
     *
     * <p>agentId = name@team（registry.findByAgentId 匹配 {@code identity.agentId} 全形；
     * AutonomousAgentLoop.kill() 内部守卫 running + abort + removeMemberByAgentId + 3s evict）；
     * 成功后发布 {@code member_left} 状态（对齐 removeMember 端点）。失败契约：
     * spawnInProcess 未接线 / team 不存在 / agentId 未找到 → 404；kill 非 running → 409（fail loud）。
     */
    @PostMapping("/{teamName}/members/{agentId}/kill")
    public ResponseEntity<Map<String, Object>> killMember(@PathVariable String teamName,
                                                          @PathVariable String agentId) {
        if (spawnInProcess == null) {
            throw new NotFoundException("SpawnInProcess bean unavailable");
        }
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        Optional<AutonomousAgentLoop> loop = spawnInProcess.registry().findByAgentId(agentId);
        if (loop.isEmpty()) {
            throw new NotFoundException("Teammate " + agentId + " not running in team " + teamName);
        }
        boolean killed = loop.get().kill();
        if (!killed) {
            if (log.isWarnEnabled()) {
                log.warn("[TeamController] killMember: teammate {} 非 running（已终态/任务缺失）, 拒绝 kill",
                    agentId);
            }
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new java.util.HashMap<>(Map.of("success", false, "message", "teammate is not running")));
        }
        // [team-panel-backend-bugfix2] member_left 已由 AutonomousAgentLoop.kill() 内部统一发布
        //   （所有 kill 路径一致：REST + BackgroundTaskRunner 旁路）；此处不再重复 publish，防双发。
        if (log.isInfoEnabled()) {
            log.info("[TeamController] POST /api/v1/teams/{}/members/{}/kill → 已停止 teammate "
                + "（member_left 由 AutonomousAgentLoop.kill 统一发布）", teamName, agentId);
        }
        return ResponseEntity.ok(Map.of("success", true));
    }

    /** GET /api/v1/teams/{teamName}/inbox?recipient=team-lead → List&lt;TeammateMessage&gt;（B1 轮询兜底/初始未读态）。 */
    @GetMapping("/{teamName}/inbox")
    public List<TeammateMailbox.TeammateMessage> inbox(
            @PathVariable String teamName,
            @RequestParam(defaultValue = SwarmConstants.TEAM_LEAD_NAME) String recipient) {
        if (!teamHelpers.teamExists(teamName)) {
            throw new NotFoundException("Team " + teamName + " not found");
        }
        List<TeammateMailbox.TeammateMessage> messages = TeammateMailbox.readMailbox(recipient, teamName);
        if (log.isDebugEnabled()) {
            log.debug("[TeamController] GET /api/v1/teams/{}/inbox recipient={} → {} messages",
                teamName, recipient, messages.size());
        }
        return messages;
    }

    // ── [C2 删除 · 2026-09-18] 原 POST /api/v1/teams/{teamName}/inbox/read 已删除 ──
    //   WHY：该端点让「展开收件箱」这个纯 UI 动作把全部消息标 read=true，抢在模型之前把消息吞掉
    //   （消息只置 read 位不删元素，但对模型静默不可见 = 队友的话永远进不了队长上下文）。
    //   CC 全仓无任何 UI 触发的标读入口 —— `markMessagesAsRead` 只有两个**轮询器**调用点，且都在
    //   「已投递或已可靠入队」**之后**：`src/hooks/useInboxPoller.ts:200-202`（helper，调用点 :806/:864）
    //   + `src/cli/print.ts:2538`（print 模式轮询器，取到 unread 后立即标读再处理）；
    //   团队 UI `src/components/teams/TeamsDialog.tsx` 对 markMessagesAsRead/markRead **零命中**。
    //   删除后本端点零调用方（前端 teamsApi.markRead 同批删除）⇒ 按 dead-code-decision-rule 可删。
    //   标读的正确时机在消费侧：`AgentLoopContext.maybeInjectTeammateMailbox`
    //   （构建 <teammate-message> 后才 markMessagesAsReadByPredicate，对齐 CC attachments.ts:3769-3796）。

    /** 解析 AgentToolResult.data 为 JSON（工具输出 JSON 串）· 解析失败 → null。 */
    private static JsonNode parseToolResult(Object data) {
        if (data == null) {
            return null;
        }
        try {
            return JSON.readTree(String.valueOf(data));
        } catch (Exception e) {
            return null;
        }
    }
}
