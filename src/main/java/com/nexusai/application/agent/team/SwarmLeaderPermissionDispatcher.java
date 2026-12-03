package com.nexusai.application.agent.team;

import com.nexusai.application.agent.permission.PermissionUpdate;
import com.nexusai.application.agent.tasks.TaskSystemConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Swarm Leader 权限分发器 · 对齐 CC {@code Open-ClaudeCode/src/hooks/useInboxPoller.ts:250-364}
 * （leader 侧 inbox 分发）+ {@code utils/swarm/leaderPermissionBridge.ts} registry。
 *
 * <p><b>REV-FIX-6（WF-3 缝隙4）</b>：补 leader 侧 inbox 分发，使 swarm 权限请求-响应端到端闭环。
 * 此前的唯一消费端（worker mailbox 发送）无任何 leader 侧对端 —— {@code sendPermissionResponseViaMailbox}
 * / {@code resolvePermission} 均 0 调用方，worker 请求发出后悬挂。本类作为 leader 对端：
 * <ol>
 *   <li>守卫 {@code isTeamLeader}（对齐 CC useInboxPoller :253 isTeamLead 才处理 permission_request）</li>
 *   <li>读 leader 自身邮箱（{@link SwarmPermissionSync#getLeaderName}，对齐 CC getAgentNameToPoll
 *       :81-105 的 leader 分支 leadName || 'team-lead'）</li>
 *   <li>permission_request → {@link LeaderPermissionBridge#getLeaderToolUseConfirmQueue(String)} 取
 *       <b>本会话桶</b>的队列 setter（对齐 CC :259 getLeaderToolUseConfirmQueue；[T2] 起按 team config
 *       {@code leadSessionId} 分桶，⛔ 不跨会话借用其它会话的表面）：
 *       <ul>
 *         <li>无 setter → log + 自动 deny（<b>R1 降级</b>：mailbox 请求无 STOMP 会话；不悬挂 worker，
 *             对齐 CC :346-350 的 ToolUseConfirmQueue unavailable 丢弃语义 + 免悬挂增强）</li>
 *         <li>有 setter → 构建 {@link LeaderPermissionBridge.ToolUseConfirmEntry}（onAllow/onReject/onAbort
 *             三回调 wire {@code resolvePermission} + {@code sendPermissionResponseViaMailbox}，
 *             对齐 CC :297-331）→ setter 队列推送（dedup by toolUseId，对齐 CC :340-345）</li>
 *       </ul></li>
 *   <li>sandbox_permission_request → 同款 → {@code sendSandboxPermissionResponseViaMailbox}
 *       （对齐 CC :399-463）</li>
 *   <li>处理完 {@link TeammateMailbox#markMessageAsReadByIndex}（对齐 CC inProcessRunner.ts:403）</li>
 * </ol>
 *
 * <p>轮询间隔 1000ms（对齐 CC INBOX_POLL_INTERVAL_MS = 1000，useInboxPoller.ts:107）。
 * 单例 {@code @Component}（{@code @Scheduled} 挂载定时任务）；核心逻辑在 {@link #dispatchOnce()}
 * 供测试直接驱动（规则九：回环闭环测试不依赖 Spring 调度）。
 */
@Component
public class SwarmLeaderPermissionDispatcher {

    private static final Logger log = LoggerFactory.getLogger(SwarmLeaderPermissionDispatcher.class);

    /** leader inbox 轮询间隔 · 对齐 CC INBOX_POLL_INTERVAL_MS = 1000（useInboxPoller.ts:107）。 */
    public static final long POLL_INTERVAL_MS = 1000;

    /** 分发进行中标志 · 对齐 CC isProcessingRef 防并发轮询（useSwarmPermissionPoller.ts:269）。 */
    private final AtomicBoolean processing = new AtomicBoolean(false);

    /**
     * [T2 · 会话分桶] team config {@code leadSessionId} 解析（leader ToolUseConfirm setter 的桶键）·
     * required=false 容错（测试直构无 Spring 上下文 → null → 无法定位本会话表面 → 走 R1 自动 deny，
     * 与「该会话无确认表面」同语义，不误借其它会话的表面）。
     */
    @Autowired(required = false)
    private TeamHelpers teamHelpers;

    /** 测试/接线用 setter（teamHelpers · leadSessionId 分桶键解析）。 */
    public void setTeamHelpers(TeamHelpers teamHelpers) {
        this.teamHelpers = teamHelpers;
    }

    /** 可选 STOMP 模板 · 无确认表面（auto-deny）且写盘失败时向 leader 会话推送可见错误。 */
    @Autowired(required = false)
    private SimpMessagingTemplate ws;

    /** 测试/接线用 setter（ws · STOMP 推送模板）。 */
    public void setWs(SimpMessagingTemplate ws) {
        this.ws = ws;
    }

    /** 权限响应双通道写盘结果。 */
    private record ResponseDelivery(boolean resolved, boolean sent) {
        boolean allSucceeded() {
            return resolved && sent;
        }

        boolean bothFailed() {
            return !resolved && !sent;
        }
    }

    /**
     * 单次 leader inbox 分发 · 可测入口（Spring {@code @Scheduled} 的 {@link #poll()} 委托于此）。
     *
     * @return 本次处理的消息条数（permission_request + sandbox_permission_request）
     */
    public int dispatchOnce() {
        String teamName = TaskSystemConfig.getTeamName();
        if (teamName == null || teamName.isBlank()) {
            return 0;
        }
        // 守卫：仅 leader 处理 permission_request（对齐 CC useInboxPoller:253 isTeamLead）
        if (!SwarmPermissionSync.isTeamLeader(teamName)) {
            return 0;
        }
        if (!processing.compareAndSet(false, true)) {
            return 0;
        }
        try {
            String leaderName = SwarmPermissionSync.getLeaderName(teamName);
            if (leaderName == null || leaderName.isBlank()) {
                return 0;
            }
            // [T2 · 会话分桶] 本 team 的 leader 会话 = leader ToolUseConfirm setter 的桶键
            //   （TeamCreateTool.buildConfigJson 落盘 leadSessionId，与本 dispatch 同源 team）。
            //   ⛔ 不设「全局兜底桶」：解析不出 ⇒ 该会话无确认表面 ⇒ 下面走 R1 自动 deny。
            String leadSessionId = teamHelpers != null ? teamHelpers.leadSessionId(teamName) : null;
            if (leadSessionId == null || leadSessionId.isBlank()) {
                log.warn("[SwarmLeader] team={} 解析不出 leadSessionId（会话桶键）⇒ 本 team 的权限请求"
                    + "无确认表面（teamHelpers 注入={}），将走自动 deny 降级",
                    teamName, teamHelpers != null);
            } else if (log.isDebugEnabled()) {
                // 数据流日志：本 team 的权限请求将被路由到哪个会话的表面（分桶键可见）
                log.debug("[SwarmLeader] team={} 权限请求表面桶键 leadSessionId={}", teamName, leadSessionId);
            }
            List<TeammateMailbox.TeammateMessage> unread = TeammateMailbox.readUnreadMessages(leaderName, teamName);
            if (unread.isEmpty()) {
                return 0;
            }
            // D2: 统一从 TeammateMailbox.inProcessRosterNames 取同进程/leader 名册，绝不把外部 pane 成员(%42)并入本地集合
            Set<String> roster = TeammateMailbox.inProcessRosterNames(teamName);
            Map<TeammateMailbox.TeammateMessage, TeammateMailbox.Provenance> provenanceMap =
                    TeammateMailbox.classifyProvenance(unread, leaderName, teamName, leadSessionId, roster);
            int handled = 0;
            for (TeammateMailbox.TeammateMessage msg : unread) {
                if (msg == null) {
                    continue;
                }
                TeammateMailbox.Provenance provenance =
                        provenanceMap.getOrDefault(msg, TeammateMailbox.Provenance.UNVERIFIABLE);
                TeammateMailbox.PermissionRequestMessage permReq =
                        TeammateMailbox.isPermissionRequest(msg.text());
                if (permReq != null) {
                    // 对齐 CC 2.1.334 dVe.#k (exe=384,506,500..384,510,500):
                    // 1. FORGED 帧绝不进入权限分发（留给 leader 注入 verified="false" 展示）；
                    //    未知/外部 UNVERIFIABLE 不增设发明拒绝门，按已证 agent_id === from 校验闭环。
                    if (provenance == TeammateMailbox.Provenance.FORGED) {
                        log.warn("[SwarmLeader] 拒绝伪造(FORGED)的 permission_request: requestId={} from={}",
                                permReq.requestId(), msg.from());
                        continue;
                    }
                    // 2. 校验请求体 agent_id 与信封发件人一致（CC dVe.#k: Xn.agent_id !== Qn.from）
                    if (permReq.agentId() == null || !Objects.equals(permReq.agentId(), msg.from())) {
                        log.warn("[SwarmLeader] 丢弃 agent_id 与发件人不符的 permission_request: "
                                + "requestId={} agentId={} from={}",
                                permReq.requestId(), permReq.agentId(), msg.from());
                        TeammateMailbox.deleteDeliveredMessage(leaderName, teamName, msg, leadSessionId);
                        continue;
                    }
                    // 3. 核验通过 → 按稳定 msg_id/旧帧精确删除，写盘成功后才推确认队列
                    if (!TeammateMailbox.deleteDeliveredMessage(leaderName, teamName, msg, leadSessionId)) {
                        log.warn("[SwarmLeader] 删除 permission_request 失败，留待下轮重试: requestId={}",
                                permReq.requestId());
                        continue;
                    }
                    handlePermissionRequest(permReq, teamName, leadSessionId);
                    handled++;
                    continue;
                }
                TeammateMailbox.SandboxPermissionRequestMessage sandboxReq =
                        TeammateMailbox.isSandboxPermissionRequest(msg.text());
                if (sandboxReq != null) {
                    if (provenance == TeammateMailbox.Provenance.FORGED) {
                        log.warn("[SwarmLeader] 拒绝伪造(FORGED)的 sandbox_permission_request: requestId={} from={}",
                                sandboxReq.requestId(), msg.from());
                        continue;
                    }
                    String host = sandboxReq.hostPattern() != null ? sandboxReq.hostPattern().host() : null;
                    if (host == null || host.isBlank()
                            || sandboxReq.workerName() == null
                            || !Objects.equals(sandboxReq.workerName(), msg.from())) {
                        log.warn("[SwarmLeader] 丢弃非法或 workerName 与发件人不符的 sandbox_permission_request: "
                                + "requestId={} workerName={} from={} host={}",
                                sandboxReq.requestId(), sandboxReq.workerName(), msg.from(), host);
                        TeammateMailbox.deleteDeliveredMessage(leaderName, teamName, msg, leadSessionId);
                        continue;
                    }
                    if (!TeammateMailbox.deleteDeliveredMessage(leaderName, teamName, msg, leadSessionId)) {
                        log.warn("[SwarmLeader] 删除 sandbox_permission_request 失败，留待下轮重试: requestId={}",
                                sandboxReq.requestId());
                        continue;
                    }
                    handleSandboxRequest(sandboxReq, teamName, leadSessionId);
                    handled++;
                }
            }
            if (handled > 0 && log.isDebugEnabled()) {
                log.debug("[SwarmLeader] 本次分发 {} 条权限/sandbox 请求", handled);
            }
            return handled;
        } finally {
            processing.set(false);
        }
    }

    /** 500ms/1000ms 定时轮询 · 对齐 CC useInterval(INBOX_POLL_INTERVAL_MS)（useInboxPoller.ts:954）。 */
    @Scheduled(fixedDelay = POLL_INTERVAL_MS)
    public void poll() {
        if (log.isDebugEnabled()) {
            log.debug("[SwarmLeader] 定时轮询 leader 邮箱权限请求开始");
        }
        dispatchOnce();
    }

    /**
     * 处理一条 mailbox 权限请求 · 对齐 CC useInboxPoller.ts:262-351（ToolUseConfirmQueue 路由 +
     * onAllow/onReject/onAbort → sendPermissionResponseViaMailbox + setter 队列推送 dedup by toolUseId）。
     *
     * @param leadSessionId [T2] 本 team 的 leader 会话（setter 桶键；null/未注册 → R1 自动 deny）
     */
    private void handlePermissionRequest(TeammateMailbox.PermissionRequestMessage request, String teamName,
                                         String leadSessionId) {
        LeaderPermissionBridge.SetToolUseConfirmQueueFn setter =
                LeaderPermissionBridge.getLeaderToolUseConfirmQueue(leadSessionId);
        if (setter == null) {
            // R1 降级：mailbox 请求无 STOMP 会话 → 无确认表面时 log + 自动 deny，不悬挂 worker
            // （对齐 CC :346-350 ToolUseConfirmQueue unavailable 丢弃语义 + 免悬挂增强）
            log.warn("[SwarmLeader] 无 leader ToolUseConfirm 队列（会话桶 session={}），自动 deny 请求"
                    + " id={} tool={} worker={}", leadSessionId, request.requestId(), request.toolName(),
                    request.agentId());
            ResponseDelivery outcome = resolveAndRespondDetailed(request.requestId(), request.agentId(), teamName,
                    "rejected", null, null, "No leader confirm surface available");
            if (!outcome.sent()) {
                String detail = outcome.bothFailed()
                        ? "自动 deny 权限响应双通道（resolved/ 与 mailbox）均写入失败"
                        : "自动 deny 权限响应 mailbox 写入失败";
                notifyDeliveryFailure(leadSessionId, request.requestId(), request.toolUseId(),
                        request.agentId(), detail);
            }
            return;
        }
        // 构建 ToolUseConfirm 队列条目（对齐 CC useInboxPoller.ts:278-336），onAllow/onReject/onAbort
        // 三回调 wire resolvePermission + sendPermissionResponseViaMailbox（CC :297-331）
        LeaderPermissionBridge.ToolUseConfirmEntry entry = new LeaderPermissionBridge.ToolUseConfirmEntry(
                request.toolName(), request.toolUseId(), request.description(), request.input(),
                request.agentId(), "cyan", System.currentTimeMillis(),
                // onAllow（CC :305-320）：leader 批准 → approved + updatedInput + permissionUpdates
                (updatedInput, permissionUpdates) -> respondOrThrow(request.requestId(), request.agentId(),
                        teamName, "approved", updatedInput, toObjectList(permissionUpdates), null),
                // onReject（CC :321-332）：leader 拒绝 → rejected + feedback
                feedback -> respondOrThrow(request.requestId(), request.agentId(),
                        teamName, "rejected", null, null, feedback),
                // onAbort（CC :297-304）：leader 中止 → rejected
                () -> respondOrThrow(request.requestId(), request.agentId(),
                        teamName, "rejected", null, null, null));
        // setter 队列推送：dedup by toolUseId（CC :340-345）
        setter.apply(queue -> {
            if (queue.stream().anyMatch(q -> Objects.equals(q.toolUseId(), request.toolUseId()))) {
                return queue;
            }
            List<LeaderPermissionBridge.ToolUseConfirmEntry> next = new ArrayList<>(queue);
            next.add(entry);
            return next;
        });
        if (log.isDebugEnabled()) {
            log.debug("[SwarmLeader] 已推送权限请求 id={} tool={} 到 leader ToolUseConfirm 队列",
                    request.requestId(), request.toolName());
        }
    }

    /**
     * 处理一条 mailbox sandbox 权限请求 · 对齐 CC useInboxPoller.ts:399-463（workerSandboxPermissions
     * 队列 → 决策 → sendSandboxPermissionResponseViaMailbox）。Java 无 workerSandboxPermissions UI
     * 队列，经同一 {@link LeaderPermissionBridge} ToolUseConfirm 队列裁决（R3：sandbox 分发依赖 sandbox
     * 运行时存在，低风险不阻塞主回环；ML-3 统一队列推送形态，toolName="network"）。
     *
     * @param leadSessionId [T2] 本 team 的 leader 会话（setter 桶键；null/未注册 → R1 自动 deny）
     */
    private void handleSandboxRequest(TeammateMailbox.SandboxPermissionRequestMessage request, String teamName,
                                      String leadSessionId) {
        String host = request.hostPattern().host();
        LeaderPermissionBridge.SetToolUseConfirmQueueFn setter =
                LeaderPermissionBridge.getLeaderToolUseConfirmQueue(leadSessionId);
        if (setter == null) {
            // R1 降级：无确认表面 → 自动 deny（不悬挂 sandbox 等待方）
            log.warn("[SwarmLeader] 无 leader ToolUseConfirm 队列（会话桶 session={}），自动 deny sandbox"
                    + " 请求 id={} host={} worker={}", leadSessionId, request.requestId(), host,
                    request.workerName());
            boolean sent = SwarmPermissionSync.sendSandboxPermissionResponseViaMailbox(
                    request.workerName(), request.requestId(), host, false, teamName);
            if (!sent) {
                String detail = "自动 deny sandbox 权限响应写盘失败";
                log.error("[SwarmLeader] {} id={} host={} worker={} team={}",
                        detail, request.requestId(), host, request.workerName(), teamName);
                notifyDeliveryFailure(leadSessionId, request.requestId(), request.requestId(),
                        request.workerName(), detail);
            }
            return;
        }
        // sandbox 请求转通用 ToolUseConfirm 队列条目（host 承载于 input，供确认表面展示「网络访问」）
        LeaderPermissionBridge.ToolUseConfirmEntry entry = new LeaderPermissionBridge.ToolUseConfirmEntry(
                "network", request.requestId(), "network access to " + host,
                Map.of("host", host), request.workerName(), "cyan", System.currentTimeMillis(),
                // onAllow → 放行 sandbox（CC sandbox allow）
                (updatedInput, permissionUpdates) -> sendSandboxResponseOrThrow(
                        request.workerName(), request.requestId(), host, true, teamName),
                // onReject → 拒绝 sandbox
                feedback -> sendSandboxResponseOrThrow(
                        request.workerName(), request.requestId(), host, false, teamName),
                // onAbort → 拒绝 sandbox
                () -> sendSandboxResponseOrThrow(
                        request.workerName(), request.requestId(), host, false, teamName));
        setter.apply(queue -> {
            if (queue.stream().anyMatch(q -> Objects.equals(q.toolUseId(), request.requestId()))) {
                return queue;
            }
            List<LeaderPermissionBridge.ToolUseConfirmEntry> next = new ArrayList<>(queue);
            next.add(entry);
            return next;
        });
        if (log.isDebugEnabled()) {
            log.debug("[SwarmLeader] 已推送 sandbox 请求 id={} host={} 到 leader ToolUseConfirm 队列",
                    request.requestId(), host);
        }
    }

    /**
     * 写 resolved/ + 发 mailbox 响应 · 双通道闭环（对齐 CC onAllow/onReject/onAbort 全为
     * sendPermissionResponseViaMailbox，:298/309/322；Java 额外喂磁盘 poller，R2 见类 JavaDoc）。
     *
     * <p>检查 {@code resolvePermission} 与 {@code sendPermissionResponseViaMailbox} 两个返回值，
     * 任一失败即返回 {@code false}；双失败记 {@code log.error}。
     *
     * @param decision           CC original: decision（'approved' | 'rejected'，permissionSync.ts:97）
     * @param updatedInput       CC original: updatedInput（useInboxPoller.ts:310）— allow 时修改后 input
     * @param permissionUpdates  CC original: permissionUpdates（useInboxPoller.ts:311）— allow 时权限更新
     * @param feedback           CC original: feedback（useInboxPoller.ts:323）— reject 附言
     * @return true = 双通道均写入成功；false = 任一通道失败
     */
    boolean resolveAndRespond(String requestId, String workerAgentId, String teamName,
                              String decision, Map<String, Object> updatedInput,
                              List<Object> permissionUpdates, String feedback) {
        return resolveAndRespondDetailed(
                requestId, workerAgentId, teamName, decision, updatedInput, permissionUpdates, feedback)
                .allSucceeded();
    }

    private ResponseDelivery resolveAndRespondDetailed(String requestId, String workerAgentId, String teamName,
                                                       String decision, Map<String, Object> updatedInput,
                                                       List<Object> permissionUpdates, String feedback) {
        SwarmPermissionSync.PermissionResolution resolution =
                new SwarmPermissionSync.PermissionResolution(decision, "leader",
                        feedback, updatedInput, permissionUpdates);
        // 1. resolved/ 目录（喂 Java 既有磁盘 poller；CC permissionSync.ts:356 'Called by the team leader'）
        boolean resolved = SwarmPermissionSync.resolvePermission(requestId, resolution, teamName);
        // 2. mailbox 响应回传 worker（CC 主通道）
        boolean sent = SwarmPermissionSync.sendPermissionResponseViaMailbox(workerAgentId, resolution, requestId, teamName);
        if (!resolved && !sent) {
            log.error("[SwarmLeader] 权限响应双通道写失败（resolved/ 与 mailbox 均失败）id={} decision={} worker={} team={}",
                    requestId, decision, workerAgentId, teamName);
        } else if (!sent) {
            log.error("[SwarmLeader] 权限响应 mailbox 写失败（resolved/ 已写）id={} decision={} worker={} team={}",
                    requestId, decision, workerAgentId, teamName);
        } else if (!resolved) {
            log.warn("[SwarmLeader] 权限响应 resolved/ 写失败或无 pending（mailbox 已写）id={} decision={} worker={} team={}",
                    requestId, decision, workerAgentId, teamName);
        } else if (log.isDebugEnabled()) {
            log.debug("[SwarmLeader] 已响应请求 id={} decision={} → worker {}", requestId, decision, workerAgentId);
        }
        return new ResponseDelivery(resolved, sent);
    }

    /**
     * ToolUseConfirm 回调写盘包装：mailbox 主通道（或双通道）写失败时抛 {@link IllegalStateException}，
     * 由 {@code LeaderPermissionConfirmBridge.onResponse} 保留 entry 并向前端推送可见错误以允许重试。
     */
    private void respondOrThrow(String requestId, String workerAgentId, String teamName,
                                String decision, Map<String, Object> updatedInput,
                                List<Object> permissionUpdates, String feedback) {
        ResponseDelivery outcome = resolveAndRespondDetailed(
                requestId, workerAgentId, teamName, decision, updatedInput, permissionUpdates, feedback);
        if (!outcome.sent()) {
            String detail = outcome.bothFailed()
                    ? "权限响应双通道（resolved/ 与 mailbox）均写入失败"
                    : "权限响应 mailbox 写入失败";
            throw new IllegalStateException(detail + ": requestId=" + requestId
                    + ", decision=" + decision + ", worker=" + workerAgentId + ", team=" + teamName);
        }
    }

    /**
     * Sandbox ToolUseConfirm 回调写盘包装：写失败记 {@code log.error} 并抛 {@link IllegalStateException}，
     * 由 {@code LeaderPermissionConfirmBridge.onResponse} 保留 entry 并向前端推送可见错误以允许重试。
     */
    private void sendSandboxResponseOrThrow(String workerName, String requestId,
                                            String host, boolean allow, String teamName) {
        boolean sent = SwarmPermissionSync.sendSandboxPermissionResponseViaMailbox(
                workerName, requestId, host, allow, teamName);
        if (!sent) {
            log.error("[SwarmLeader] sandbox 权限响应写盘失败 id={} host={} allow={} worker={} team={}",
                    requestId, host, allow, workerName, teamName);
            throw new IllegalStateException("sandbox 权限响应写入失败: requestId=" + requestId
                    + ", host=" + host + ", allow=" + allow + ", worker=" + workerName + ", team=" + teamName);
        }
    }

    /** 复用既有 STOMP {@code /permission-delivery} 通道上报无确认表面（auto-deny）场景下的写失败。 */
    private void notifyDeliveryFailure(String leadSessionId, String requestId, String toolUseId,
                                       String workerName, String reason) {
        if (ws == null || leadSessionId == null || leadSessionId.isBlank()) {
            return;
        }
        try {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("channel", "swarm_mailbox");
            item.put("peerName", workerName);
            item.put("reasonCode", "permission_response_write_failed");
            item.put("reason", reason);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("requestId", requestId);
            if (toolUseId != null && !toolUseId.isBlank()) {
                payload.put("toolUseId", toolUseId);
            }
            payload.put("failures", List.of(item));
            ws.convertAndSend("/topic/sessions/" + leadSessionId + "/permission-delivery", payload);
        } catch (Exception e) {
            log.warn("[SwarmLeader] 推送 permission-delivery 失败 session={} requestId={} err={}",
                    leadSessionId, requestId, e.toString());
        }
    }

    /**
     * 强类型 {@code List<PermissionUpdate>} → 弱类型 {@code List<Object>} 桥接（CC onAllow 第二参为
     * {@code PermissionUpdate[]}，经 mailbox JSON 序列化后以弱类型 List 承载）。
     */
    private static List<Object> toObjectList(List<PermissionUpdate> updates) {
        if (updates == null) {
            return null;
        }
        return new ArrayList<>(updates);
    }
}
