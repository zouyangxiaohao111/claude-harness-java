package com.nexusai.application.agent.permission;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusai.application.agent.team.LeaderPermissionBridge;
import com.nexusai.eventbus.ws.MessagePermissionRequestEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * [Batch2 C1] leader ToolUseConfirm setter 生产注册 · 对齐 CC useInboxPoller.ts:259-350
 * （REPL/React 注册 setter）+ leaderPermissionBridge.ts:16-54 registry。
 *
 * <p><b>WHY 存在</b>：{@link LeaderPermissionBridge#registerLeaderToolUseConfirmQueue} 此前仅测试
 * 注册（生产 0 调用方，grep 复验）→ {@link SwarmLeaderPermissionDispatcher} setter==null →
 * leader inbox 权限请求恒自动 deny（探查 C1 P1 断链）。Web STOMP 权限面是 Java 的
 * 「ToolUseConfirm 表面」等价物（对齐 CC REPL/React 注册 setter 语义 —— 确认表面即前端弹窗）。
 *
 * <p><b>桥接</b>：本类 {@link #registerSetter(String)}（[T2] 起按会话注册）注册 setter；dispatcher
 * 推入的 {@link LeaderPermissionBridge.ToolUseConfirmEntry}（key = toolUseId，dedup 语义经 map 承载）
 * 经 {@link #onConfirmQueueUpdate(String, UnaryOperator)} 入 map + 推 STOMP 到 leader 会话
 * {@code /topic/sessions/{leadSessionId}/permission-requests}（leaderSessionId = 注册时闭合的会话，
 * 与 team config.json {@code leadSessionId} 同源 —— TeamCreateTool 建 team 时落盘并据此注册）。
 * 前端响应经既有
 * {@link com.nexusai.apis.permission.PermissionController#handlePermissionResponse} 回灌
 * {@link #onResponse} → entry 回调（onAllow/onReject/onAbort → sendPermissionResponseViaMailbox +
 * resolvePermission，对齐 CC useInboxPoller.ts:297-331）。
 *
 * <p><b>requestId 空间</b>：主 loop 权限用 ToolUseBlock.id，leader inbox 权限用 worker toolUseId ——
 * 两流无碰撞；本桥 {@link #onResponse} 未命中（非本桥请求）返回 false 交
 * {@link WebSocketPermissionPrompter}。
 *
 * <p><b>setter null 语义保留</b>：{@code SimpMessagingTemplate} 未注入（无 WebSocket 场景）→
 * 不注册 setter（对齐 CC 无 STOMP 表面则丢弃，useInboxPoller.ts:346-350）；
 * {@link SwarmLeaderPermissionDispatcher} 仍走自动 deny（R1 免悬挂降级，Java 增强防 worker 悬挂，
 * 差异注释于 dispatcher）。
 *
 * <p><b>[T2 · 会话分桶]</b> 改前本类的 {@code @PostConstruct registerSetter()} 在<b>进程启动时</b>
 * 往 {@link LeaderPermissionBridge} 的<b>全局单槽</b>注册<b>一个</b>不区分会话的 setter ⇒ 多会话
 * 常驻 JVM 下「A 会话表面 / B 会话表面」共享同一槽（跨会话串台），且 STOMP 目标会话只能靠
 * 进程级 team 名反查（同源问题）。改后：注册/注销<b>按会话</b>
 * （{@link #registerSetter(String)} / {@link #unregisterSetter(String)}），并把这个会话 ID
 * <b>闭合进 setter 回调</b>（{@link #onConfirmQueueUpdate(String, UnaryOperator)}）—— 与 CC 2.1.278
 * 「每个 SessionController 注册自己的 setter」形态同构：setter 知道自己服务哪个会话，
 * 推送目标即注册时的会话，⛔ 不再依赖进程级 team 名反查路由。
 *
 * <p><b>注册方 = leader 会话取得 leader 角色时</b>（{@code TeamCreateTool} 建 team 成功后按
 * {@code leadSessionId} 注册；{@code TeamDeleteTool} 解绑时注销；会话删除兜底
 * {@code SessionService.delete → LeaderPermissionBridge.clearSession}）。
 */
@Component
public class LeaderPermissionConfirmBridge {

    private static final Logger log = LoggerFactory.getLogger(LeaderPermissionConfirmBridge.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 响应分流结论（[C批 · 会话归属]）。
     */
    public enum ResponseResult {
        /** 命中本桥且归属匹配 → 写盘/回调成功，entry 已消费移除。 */
        CONSUMED,
        /** 命中本桥但响应会话与发起时的 leader 会话不一致（或归属未知）→ 拒绝，entry 保留。 */
        REJECTED_WRONG_SESSION,
        /** 命中本桥且归属匹配，但写盘/回调失败 → 保留 entry 并已向前端推送可见错误，允许重试。 */
        DELIVERY_FAILED,
        /** 非本桥请求（不在 map 中）→ 交 prompter 既有容错路径。 */
        NOT_FOUND
    }

    /** toolUseId → entry 回调 · 对齐 CC setToolUseConfirmQueue 队列的 dedup 语义（按 toolUseId）。 */
    private final ConcurrentHashMap<String, LeaderPermissionBridge.ToolUseConfirmEntry> confirmEntries =
        new ConcurrentHashMap<>();

    /**
     * [C批 · 会话归属] toolUseId → 发起时的 leader 会话（写入时机 = entry 入 map 时）。
     *
     * <p>为什么必须有：{@code confirmEntries} 只有 toolUseId 维度，任何会话都可以发一个
     * 携带该 toolUseId 的 STOMP 响应来消费别人的待审批项（跨会话串台）。本 map 在
     * {@link #onResponse} 的 remove 之前比对 sessionId；不匹配则不 remove、拒绝。
     */
    private final ConcurrentHashMap<String, String> leaderSessionOf = new ConcurrentHashMap<>();

    /** STOMP 推送模板 · required=false 容错（无 WebSocket 场景 → 不注册 setter，保留 null 语义）。 */
    @Autowired(required = false)
    private SimpMessagingTemplate ws;

    /**
     * 生产注册 setter（按会话）· 对齐 CC REPL/React 注册点（useInboxPoller.ts:259
     * getLeaderToolUseConfirmQueue 消费已注册 setter）。
     *
     * <p>[T2] 由 leader 会话（{@code TeamCreateTool} 建 team 成功）调用；{@code SimpMessagingTemplate}
     * 未注入 → 不注册（无确认表面，CC 丢弃语义）；sessionId 空 → 由
     * {@link LeaderPermissionBridge#registerLeaderToolUseConfirmQueue(String,
     * LeaderPermissionBridge.SetToolUseConfirmQueueFn)} fail-loud 拒绝。
     *
     * @param sessionId leader 会话 ID（桶键 = team config {@code leadSessionId}）
     */
    public void registerSetter(String sessionId) {
        if (ws == null) {
            log.warn("[LeaderPermissionConfirmBridge] SimpMessagingTemplate 未注入，跳过 setter 注册"
                + "（无 WebSocket 表面 → leader inbox 权限请求仍自动 deny）session={}", sessionId);
            return;
        }
        // 会话 ID 闭合进回调：本 setter 只服务注册它的那个会话（对齐 CC 2.1.278 每 SessionController
        // 注册自己的 setter；推送目标 = 注册会话，⛔ 不靠进程级 team 名反查）。
        LeaderPermissionBridge.registerLeaderToolUseConfirmQueue(sessionId,
            updater -> onConfirmQueueUpdate(sessionId, updater));
        log.info("[LeaderPermissionConfirmBridge] 已注册 leader ToolUseConfirm 队列 setter"
            + "（生产确认表面 = Web STOMP 权限面 · 会话分桶）session={}", sessionId);
    }

    /**
     * 注销 setter（按会话）· 与 {@link #registerSetter(String)} 成对（team 解绑 / 会话结束）。
     *
     * @param sessionId leader 会话 ID（桶键）
     * @return true = 本会话桶确有注册被摘除
     */
    public boolean unregisterSetter(String sessionId) {
        boolean removed = LeaderPermissionBridge.unregisterLeaderToolUseConfirmQueue(sessionId);
        log.info("[LeaderPermissionConfirmBridge] 已注销 leader ToolUseConfirm 队列 setter session={} removed={}",
            sessionId, removed);
        return removed;
    }

    /**
     * setter 回调 · 对齐 CC useInboxPoller.ts:340-345
     * {@code setToolUseConfirmQueue(queue => dedup ? queue : [...queue, entry])}。
     *
     * <p>updater 的 dedup lambda 已按 toolUseId 判重（dispatcher 侧构造）；本方法经
     * {@code confirmEntries.values()} 重建 prev 队列喂 updater，返回列表中的新 entry（toolUseId
     * 不在 map）→ 入 map + 推 STOMP。推送失败 → log.warn + 从 map 移除（不阻塞 dispatcher，
     * CC delivery 失败丢弃语义）。
     *
     * @param leaderSessionId [T2] 注册此 setter 的 leader 会话（STOMP 推送目标会话，见
     *                        {@link #registerSetter(String)}）
     * @param updater         队列更新函数（dedup by toolUseId）
     */
    void onConfirmQueueUpdate(String leaderSessionId,
                              UnaryOperator<List<LeaderPermissionBridge.ToolUseConfirmEntry>> updater) {
        if (updater == null) {
            return;
        }
        try {
            List<LeaderPermissionBridge.ToolUseConfirmEntry> prev =
                new ArrayList<>(confirmEntries.values());
            List<LeaderPermissionBridge.ToolUseConfirmEntry> next = updater.apply(prev);
            for (LeaderPermissionBridge.ToolUseConfirmEntry entry : next) {
                if (entry != null && !confirmEntries.containsKey(entry.toolUseId())) {
                    confirmEntries.put(entry.toolUseId(), entry);
                    // [C批 · 会话归属] 发起时登记归属；onResponse 在 remove 前比对。
                    if (leaderSessionId != null && !leaderSessionId.isBlank()) {
                        leaderSessionOf.put(entry.toolUseId(), leaderSessionId);
                    }
                    pushToStomp(leaderSessionId, entry);
                }
            }
        } catch (Exception e) {
            log.warn("[LeaderPermissionConfirmBridge] onConfirmQueueUpdate 处理失败: {}", e.toString());
        }
    }

    /**
     * 推送权限请求到 leader 会话 STOMP topic · 对齐 WebSocketPermissionPrompter.prompt 的
     * push 形状（{@code /topic/sessions/{sessionId}/permission-requests}）。
     *
     * <p>entry 字段映射（对齐 CC useInboxPoller.ts:278-336 ToolUseConfirm entry → 弹窗）：
     * workerBadgeColor → 事件 {@code workerBadgeColor} 字段（前端渲染彩色徽标）；workerBadgeName
     * 仍经 description 透传（既有 workaround 保留，本次范围只加 color，前端 #134 用 description
     * 取名字 + workerBadgeColor 渲染徽标）；requestId = entry.toolUseId()（前端响应据此回灌本桥）。
     * reason = Other("leader_inbox")。
     *
     * @param leaderSessionId [T2] 本 setter 注册时的 leader 会话（推送目标；改前经进程级 team 名反查
     *                        config {@code leadSessionId} —— 多会话下反查源是全局的，会推错会话）
     * @param entry           待推送的确认条目
     */
    private void pushToStomp(String leaderSessionId, LeaderPermissionBridge.ToolUseConfirmEntry entry) {
        if (leaderSessionId == null || leaderSessionId.isBlank()) {
            confirmEntries.remove(entry.toolUseId());
            leaderSessionOf.remove(entry.toolUseId());
            log.warn("[LeaderPermissionConfirmBridge] leader 会话为空，丢弃权限请求 tool={} toolUseId={}",
                entry.toolName(), entry.toolUseId());
            return;
        }
        try {
            MessagePermissionRequestEvent event = buildPermissionRequestEvent(leaderSessionId, entry, null);
            ws.convertAndSend("/topic/sessions/" + leaderSessionId + "/permission-requests", event);
            log.info("[LeaderPermissionConfirmBridge] 已推送权限请求到 leader 会话 {}: tool={} worker={} color={}",
                leaderSessionId, entry.toolName(), entry.workerBadgeName(), entry.workerBadgeColor());
        } catch (Exception e) {
            confirmEntries.remove(entry.toolUseId());
            leaderSessionOf.remove(entry.toolUseId());
            log.warn("[LeaderPermissionConfirmBridge] STOMP 推送失败，移除 entry tool={}: {}",
                entry.toolName(), e.toString());
        }
    }

    private MessagePermissionRequestEvent buildPermissionRequestEvent(
            String leaderSessionId, LeaderPermissionBridge.ToolUseConfirmEntry entry, String warning) {
        JsonNode toolInput = entry.input() != null
            ? JSON.valueToTree(entry.input()) : JSON.createObjectNode();
        return MessagePermissionRequestEvent.of(
            leaderSessionId,
            entry.toolUseId(),        // requestId（前端响应关联 = worker toolUseId）
            entry.toolUseId(),        // toolUseId
            entry.toolName(),
            toolInput,
            new PermissionDecisionReason.Other("leader_inbox"),
            entry.description(),
            List.of(),                // suggestions（leader inbox 无授权建议）
            null,                     // blockedPath
            warning,                  // warning（写失败重试提示；首次推送为 null）
            entry.workerBadgeColor(), // workerBadgeColor（前端渲染彩色徽标，WorkerBadge.tsx:8）
            // [Phase 1b · D] computer-use 审批面板数据（非 CU 请求 ⇒ null ⇒ 前端走普通分支）
            com.nexusai.application.agent.computeruse.ComputerUseApprovalPayload.fromToolInput(
                entry.toolName(), toolInput),
            false);                   // classifierFeatureEnabled
    }

    /**
     * 写盘/回调失败时向 leader 前端推送可见错误并恢复权限卡以允许重试（复用既有 STOMP
     * {@code /permission-requests} 与 {@code /permission-delivery} 通道，不触碰流终态事件）。
     */
    private void pushDeliveryFailureToStomp(String ownerSession,
                                            LeaderPermissionBridge.ToolUseConfirmEntry entry,
                                            String requestId,
                                            String errorMessage) {
        if (ws == null || ownerSession == null || ownerSession.isBlank()) {
            return;
        }
        try {
            // 1. 先重推带 warning 的权限请求卡，确保前端即使在点击后先关闭了卡片也能重新展示并允许重试
            String warning = "权限响应发送失败，请重试: " + errorMessage;
            MessagePermissionRequestEvent retryEvent = buildPermissionRequestEvent(ownerSession, entry, warning);
            ws.convertAndSend("/topic/sessions/" + ownerSession + "/permission-requests", retryEvent);
        } catch (Exception e) {
            log.warn("[LeaderPermissionConfirmBridge] 重推失败权限卡异常 session={} toolUseId={}: {}",
                ownerSession, requestId, e.toString());
        }
        try {
            // 2. 再推 permission-delivery 失败明细，挂载到已存在的权限卡片上供前端明确标红展示
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("channel", "swarm_mailbox");
            item.put("peerName", entry.workerBadgeName());
            item.put("reasonCode", "permission_response_write_failed");
            item.put("reason", errorMessage);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("requestId", requestId);
            payload.put("toolUseId", entry.toolUseId());
            payload.put("failures", List.of(item));
            ws.convertAndSend("/topic/sessions/" + ownerSession + "/permission-delivery", payload);
        } catch (Exception e) {
            log.warn("[LeaderPermissionConfirmBridge] 推送 permission-delivery 失败 session={} toolUseId={}: {}",
                ownerSession, requestId, e.toString());
        }
    }

    /**
     * 前端权限响应分流 · 命中本桥 entry 且会话归属匹配 → 消费并触发回调；未命中 →
     * {@link ResponseResult#NOT_FOUND}（交 {@link WebSocketPermissionPrompter} 既有容错路径）。
     * 命中但归属不符 → {@link ResponseResult#REJECTED_WRONG_SESSION}（entry 保留、不触发回调）。由
     * {@link com.nexusai.apis.permission.PermissionController#handlePermissionResponse}
     * 在 prompter.onResponse 之前调用。
     *
     * <p>决策映射（对齐 CC useInboxPoller.ts:297-331）：allow → onAllow(updatedInput,
     * permissionUpdates)；deny → onReject(feedback)；abort/cancel → onAbort()。
     * updatedInput = entry.input()（leader inbox 流程前端无 input 编辑，透传原始 input）。
     *
     * @param responseSessionId 响应来源会话（STOMP 路径变量，服务端解析，非 body 自报）
     * @return CONSUMED / REJECTED_WRONG_SESSION / NOT_FOUND（见 {@link ResponseResult}）
     */
    public ResponseResult onResponse(String responseSessionId, String requestId, String decision,
                                     List<JsonNode> updatedPermissions,
                                     String acceptFeedback, List<JsonNode> contentBlocks,
                                     JsonNode answers, JsonNode annotations) {
        if (requestId == null) {
            return ResponseResult.NOT_FOUND;
        }
        LeaderPermissionBridge.ToolUseConfirmEntry entry = confirmEntries.get(requestId);
        if (entry == null) {
            return ResponseResult.NOT_FOUND;
        }
        // [C批 · 会话归属] 必须在抢占/remove 之前比对；不匹配 / 归属未知 → 不 remove、拒绝。
        //   ⚠️ 用「先查后删」而非 remove 后判断，否则错会话的响应会把合法 entry 消费掉。
        String ownerSession = leaderSessionOf.get(requestId);
        if (ownerSession == null || responseSessionId == null
                || !ownerSession.equals(responseSessionId)) {
            log.warn("[LeaderPermissionConfirmBridge] 响应会话归属不匹配 → 拒绝且保留 entry "
                    + "toolUseId={} ownerSession={} responseSession={}",
                requestId, ownerSession, responseSessionId);
            return ResponseResult.REJECTED_WRONG_SESSION;
        }
        // [G3 并发抢占] 原子条件删除：仅首个抢占成功的线程执行回调，其余并发响应直接返回
        if (!confirmEntries.remove(requestId, entry)) {
            if (log.isDebugEnabled()) {
                log.debug("[LeaderPermissionConfirmBridge] 权限响应已被其他线程抢占处理，跳过回调 toolUseId={}",
                    requestId);
            }
            return ResponseResult.NOT_FOUND;
        }
        boolean isAllow = "allow".equalsIgnoreCase(decision);
        boolean isAbort = "abort".equalsIgnoreCase(decision)
            || "cancel".equalsIgnoreCase(decision) || "interrupt".equalsIgnoreCase(decision);
        String decisionLabel = isAllow ? "allow" : (isAbort ? "abort" : "deny");
        try {
            if (isAllow) {
                List<PermissionUpdate> updates =
                    WebSocketPermissionPrompter.parseUpdatedPermissions(updatedPermissions);
                entry.onAllow().accept(entry.input(), updates);
            } else if (isAbort) {
                entry.onAbort().run();
            } else {
                String feedback = (acceptFeedback != null && !acceptFeedback.isBlank())
                    ? acceptFeedback : null;
                entry.onReject().accept(feedback);
            }
        } catch (Exception e) {
            // 写盘/回调失败：先放回 entry 并保留 leaderSessionOf，再向前端推送可见错误以允许重试
            confirmEntries.putIfAbsent(requestId, entry);
            String errMsg = e.getMessage() != null && !e.getMessage().isBlank()
                ? e.getMessage() : e.toString();
            log.error("[LeaderPermissionConfirmBridge] 权限响应回调执行失败，保留 entry 等待重试 "
                    + "toolUseId={} decision={} worker={} err={}",
                requestId, decisionLabel, entry.workerBadgeName(), errMsg);
            pushDeliveryFailureToStomp(ownerSession, entry, requestId, errMsg);
            return ResponseResult.DELIVERY_FAILED;
        }
        // 仅在写盘/回调成功后清理归属映射
        leaderSessionOf.remove(requestId, ownerSession);
        log.info("[LeaderPermissionConfirmBridge] 已响应权限请求 toolUseId={} decision={} worker={}",
            requestId, decisionLabel, entry.workerBadgeName());
        return ResponseResult.CONSUMED;
    }

    /**
     * [T2 删除] 原 {@code resolveLeaderSessionId()} 已移除：改前它经<b>进程级</b>
     * {@link TaskSystemConfig#getTeamName()} 反查 team config {@code leadSessionId} 决定 STOMP 目标会话
     * —— 多会话常驻 JVM 下该反查源本身就是全局单值（同一根因的另一形态）。改后目标会话由
     * {@link #registerSetter(String)} <b>在注册时闭合进 setter</b>，无需反查。
     */

    /** 测试/接线用 setter（ws · STOMP 推送模板；测试直构无 Spring 上下文时注入 mock）。 */
    public void setWs(SimpMessagingTemplate ws) {
        this.ws = ws;
    }

    /** 测试可观测：当前 pending 的 entry 数。 */
    int pendingCount() {
        return confirmEntries.size();
    }
}
