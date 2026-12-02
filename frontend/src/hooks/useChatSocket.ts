import { useEffect, useRef } from 'react'
import { Client, type StompSubscription } from '@stomp/stompjs'
import { parseGoalPayload } from '@/utils/goalState'
import { useChatStore, type PermissionRequestItem } from '../stores/chatStore'
import { sessionApi, type PermissionEventPayload } from '../api/sessions'
import { createSocketClient, notifySocketConnect, isChunk, isSubagentStream, isPushedUser, isComplete, isCitations, isMessageUsage, isToolCall, isToolResult, isBoundary, isMessageInsert, isRetry, isError, isCancelled, isStatus, isTokenWarning } from '../api/socket'
import { peerFailureRowFromEvent } from '../stores/messageTurns'
import { useSubagentStore } from '../stores/subagentStore'
import { useSkillSurveyStore } from '../components/center/SkillSurvey'
import { TASKS_TOPIC } from '../api/types'
import type { StreamEvent, TaskEvent, TaskEventUsage, SessionStatusEvent, SessionTitleEvent, TeamStatusEvent, TeammateMessageEvent, TodoItem, ComputerUseApproval } from '../api/types'
import type { SubagentUsageStat } from '../utils/subagentStats'
import type { SessionFile } from '../types'
import { useTeamStore } from '../stores/teamStore'
import { useTodoStore } from '../stores/todoStore'
import { teamsApi } from '../api/teams'
import { EMPTY_COMPACT_TABLE, dropCompactSession, isCompactCanceled, reduceCompactTable, type CompactProgressWire, type CompactTable } from '../utils/compactProgress'
import { noteInboundFrame } from '../utils/inboundFrameStats'
import { parseDrainedQueueItems, type DrainedQueueItem } from '../utils/queuedUserBubble'
import { askQuestionSummary, markAskUserQuestionNotified } from '../utils/askUserNotice'
import { sendSystemNotification } from '../utils/systemNotify'
import { isQueuedCommandEditable } from './useCommandQueue'
import { refreshServerRunning } from './useServerRunning'
import { createTopicRegistry, type TopicRegistry } from '../api/topicSubscriptions'

/**
 * [多会话运行点] 按 sid 一次性重查服务端运行态（非轮询 · 并发上限 6 · 失败静默）。
 *
 * <p>WHY 需要：{@code useServerRunningRebuild} / 切会话重建都只查**当前会话** ⇒ F5 / 重启后
 * 后台仍在跑的 run 在侧栏无点（用户实测「后端还在跑，左侧没有反应」）。本函数补上「全部已知会话」这一面，
 * 只在连接建立（onConnect）与列表新增会话时各跑一次；实时翻转仍由 status topic 事件驱动。
 *
 * <p>失败静默由 {@link refreshServerRunning} 内置（查不到不写 store）—— 不猜「空闲」也不误标「运行中」。
 */
async function rebuildKnownRunning(sids: string[]): Promise<void> {
  const list = sids.filter(Boolean)
  for (let i = 0; i < list.length; i += 6) {
    await Promise.all(list.slice(i, i + 6).map((sid) => refreshServerRunning(sid)))
  }
}

/** [打字机节流 2026-09-09] 流式 append 合并调度 → requestAnimationFrame 单帧合并（对齐 deepseek-harness
 *  notifier.markFrameDirty：N 次 markDirty 折叠为一次动画帧 flush，通知推迟到下一帧）。
 *  根因: 后端流式逐块推送, 前端原来「每 chunk 一次 appendChunk → 一次 zustand setState + 整页重渲染」——
 *  长回复一轮几百上千 chunk → 主线程被 React 渲染占满 → 来不及读 socket → 积压 →
 *  「后端推完了前端还在慢慢显示/卡住」。旧实现用固定 setTimeout(40ms) 攒批；现改为 rAF：同一帧内到达的
 *  chunk 累积在缓冲, 每帧最多 flush 一次（渲染频率 ≈ 显示帧率, 不再绑定 40ms 定时器）。主线程得闲及时消费
 *  WS 帧, UI 滞后 ≤1 帧无感。无 rAF 环境（jsdom/node 测试）回落 microtask。 */
/** sid -> blockId -> 累积增量（delta=正文 / reasoning=思考）。模块级:跨 hook 重渲染不丢、多会话并行独立累积。 */
const pendingStreamAppends = new Map<string, Map<string, { delta: string; reasoning: string }>>()
/** 已排定的 flush（rAF id；microtask 回落时用 0 占位）：非 null = 已有一帧待 flush, 后续 chunk 只累积不再排。 */
let streamFlushRaf: number | null = null
/**
 * [flush-backstop 2026-11-05] rAF 兜底定时器。
 *
 * <p><b>WHY 必须有</b>：{@code requestAnimationFrame} 在<b>窗口不可见 / 标签页切到后台 /
 * 窗口被最小化</b>时会被浏览器<b>暂停调度</b>（WebView2 同款）。此时
 * {@link scheduleStreamFlush} 排的那一帧永不触发 ⇒ 增量永远留在
 * {@link pendingStreamAppends} 里 ⇒ UI 停在最后一帧不再长字；用户切回窗口/切会话时
 * rAF 恢复（或显式 flush）才一次性补上 —— 这正是「明明结束了却卡在渲染，切换会话才继续」。
 * 定时器不受可见性影响 ⇒ 补上这一路，保证最迟 250ms 内一定落库。
 */
let streamFlushTimer: number | null = null
/** 兜底间隔（ms）：rAF 正常时最先触发的是 rAF，本定时器只做「rAF 被暂停」时的保底。 */
const STREAM_FLUSH_BACKSTOP_MS = 250

/**
 * [gap-repair-deadlock 2026-11-05] 缺口修复（重拉尾页）的硬超时。
 *
 * <p>WHY：修复期间 {@code stitchingRef=true} 会让**每一帧都只进缓冲不派发**，
 * 而复位只发生在 await 之后。{@code api()} 不带超时 ⇒ 重拉一旦挂住就是**永久**停摆。
 * 8 秒 = 一个尾页请求的正常数量级上界；超时后按失败处理并照常派发缓冲帧。
 */
const STREAM_GAP_REPAIR_TIMEOUT_MS = 8_000

/** [gap-repair-deadlock] 超时留痕（走 console.warn：前端无后端那样的落盘日志通道，但 devtools 可查）。 */
function logGapRepairTimeout(sid: string): void {
  console.warn(
    '[stream-gap] 缺口修复超时（%dms）→ 放弃本次对账并按序派发缓冲帧，避免实时通道永久停摆。sid=%s',
    STREAM_GAP_REPAIR_TIMEOUT_MS, sid,
  )
}
const canUseRaf = typeof requestAnimationFrame === 'function'

/** 把缓冲里所有会话/块的累积增量一次 append 进 chatStore（合并 setState）。显式调用点（complete/cancel/
 *  error/unmount/断连）保持——先取消待定帧再合并, 避免残余帧触发二次空 flush。 */
function flushStreamAppends() {
  if (streamFlushRaf !== null) {
    if (canUseRaf) cancelAnimationFrame(streamFlushRaf)
    streamFlushRaf = null
  }
  // [flush-backstop] 显式 flush（complete/cancel/error/unmount/断连）同样要收掉兜底定时器 ——
  //   否则它到点会对着已清空的缓冲做一次空转（无害，但会把后续一轮的 flush 节奏搅乱）。
  if (streamFlushTimer !== null) {
    window.clearTimeout(streamFlushTimer)
    streamFlushTimer = null
  }
  if (pendingStreamAppends.size === 0) return
  const st = useChatStore.getState()
  for (const [sid, blocks] of pendingStreamAppends) {
    for (const [blockId, acc] of blocks) {
      if (acc.delta) st.appendChunk(sid, blockId, acc.delta)
      if (acc.reasoning) st.appendReasoning(sid, blockId, acc.reasoning)
    }
  }
  pendingStreamAppends.clear()
}

/** 调度一次 flush（已有待定帧则复用——帧触发时把窗口内全部增量合并 append）。 */
function scheduleStreamFlush() {
  if (streamFlushRaf !== null) return
  const publish = () => { streamFlushRaf = null; flushStreamAppends() }
  if (canUseRaf) {
    streamFlushRaf = requestAnimationFrame(publish)
  } else {
    // 无 rAF（jsdom/node 测试）：queueMicrotask 合成「同 tick 合并」边界
    streamFlushRaf = 0
    queueMicrotask(publish)
  }
  // [flush-backstop 2026-11-05] rAF 不可靠时的保底（原因见 STREAM_FLUSH_BACKSTOP_MS 的注释）。
  //   ⚠️ 只在「本帧尚未排定」时挂一次（上面的 early-return 已保证），否则每 chunk 一个定时器。
  //   到点后若无人在等（buffer 已空 / 已被显式 flush）→ flushStreamAppends 自身就是 no-op。
  if (streamFlushTimer === null) {
    streamFlushTimer = window.setTimeout(() => {
      streamFlushTimer = null
      flushStreamAppends()
    }, STREAM_FLUSH_BACKSTOP_MS)
  }
}

/** [Phase2 · session-file-panel-collapse-atfile] files.changed 载荷 → SessionFile[]（整表替换 · path basename → name）。 */
function toChangedSessionFiles(raw: { files?: Array<{ path?: string | null; status?: string | null; additions?: number | null; deletions?: number | null }> } | null): SessionFile[] {
  const arr = raw?.files ?? []
  return arr.map((f) => {
    const path = f.path ?? ''
    const i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    const name = i >= 0 ? path.slice(i + 1) : path
    return { name, path, adds: f.additions ?? 0, dels: f.deletions ?? 0, isNew: f.status === 'added' }
  })
}

/** STOMP skill_improvement.suggestion 事件（对齐 SkillImprovementSuggestionEvent · 轻量信号） */
/**
 * [产物实时推送 2026-11-04] artifact STOMP 载荷里**用于判定的三个字段**。
 *
 * <p><b>WHY 只取这三个</b>：其余字段（title / localPath / sizeBytes …）仍以
 * `GET /sessions/{id}/artifacts` 重拉结果为唯一权威口径（避免两处各自解析 DTO 而漂移）；
 * 而「是不是这一条」「是不是新建」这两个判据**只能**从推送里拿 —— 重拉的 list 没有
 * 「本次推送的是哪条」这个信息。
 *
 * <p><b>核心 bug 的修复点</b>：原实现不读载荷 ⇒ App 只能取 `list[0]` 打开 ⇒
 * 上一轮的旧产物被重新推送（轮末扫描 / 轮内监看会把目录里所有文件重新 upsert）
 * 时会被当成「刚生成的」弹出来。
 */
export interface ArtifactPushPayload {
  /** 被推送的产物 id（载荷缺失/解析失败 → null ⇒ 调用方应按「不知道是哪条」处理）。 */
  artifactId: string | null
  /** 产物类别（'deliverable' | 'source'）；无法判定 → null。 */
  kind: 'deliverable' | 'source' | null
  /** 是否为**新建**行（true）/ 更新已有行（false）。 */
  created: boolean
}

/**
 * 轮次终态类型（`onSessionDone` 的第三参）。
 *
 * <p>用途：宿主据此决定**系统通知**的文案 ——
 * `complete` 发「已完成」，`error` 发「出错了」，`cancel` 不发（用户自己按的停止，
 * 他本来就在等它停，再弹一条通知是噪音）。
 */
export type TurnEndKind = 'complete' | 'error' | 'cancel'

interface SkillImprovementSuggestionWire {
  type: string
  sessionId?: string | null
  skillName?: string | null
  updateCount?: number | null
}

/**
 * 从 leader inbox 权限请求的 description 中提取 worker 名。
 * 后端事件暂无独立 workerName 字段（LeaderPermissionConfirmBridge 仅透传 description），
 * 这里做启发式提取：匹配 "@worker" 或 "worker「名」" 或 "来自 worker" 前缀；提取不出返回 null。
 */
function extractWorkerName(description: string | null | undefined): string | null {
  if (!description) return null
  const at = /@([A-Za-z0-9_.-]+)/.exec(description)
  if (at) return at[1]
  const quoted = /[「"']([^「"']{1,24})[」"']/.exec(description)
  if (quoted) return quoted[1]
  const from = /来自\s*([A-Za-z0-9_.-]+)/.exec(description)
  if (from) return from[1]
  return null
}

/**
 * [D2/D3] task 事件 usage（wire snake_case）→ store 的 camelCase 统计（缺字段不臆造 0）。
 *
 * <p>来源 = {@code SdkEventQueue.TaskUsage}{@code {total_tokens, tool_uses, duration_ms}}
 * （task_progress 进度累计 / task_notification 终态）。全缺 → null（展示侧显示「统计不可用」）。
 */
function taskUsageOf(u: TaskEventUsage | null | undefined): SubagentUsageStat | null {
  if (!u) return null
  const totalTokens = u.total_tokens ?? null
  const toolUses = u.tool_uses ?? null
  const durationMs = u.duration_ms ?? null
  if (totalTokens == null && toolUses == null && durationMs == null) return null
  return { totalTokens, toolUses, durationMs }
}

/**
 * 订阅当前团队 topics（方案3：按 lead 会话推送 → /topic/sessions/{leadSessionId}/team-status + /team-messages）。
 * status：created → 刷新详情；deleted → 清空面板；messages → 追加气泡 + 未读计数。
 * 返回订阅句柄，供调用方按需解绑（leadSessionId 变化 / 会话切换 / 断线重连由 onConnect 兜底）。
 */
function subscribeTeamTopics(client: Client, leadSessionId: string, registry: TopicRegistry = createTopicRegistry()) {
  const status = registry.subscribe(client, `/topic/sessions/${leadSessionId}/team-status`, (msg) => {
    try {
      const evt = JSON.parse(msg.body) as TeamStatusEvent
      const st = useTeamStore.getState()
      if (evt.eventType === 'deleted') {
        // 团队解散 → 只删**该 lead** 的桶（其它会话的团队缓存不受影响）
        st.clear(leadSessionId)
      } else if (evt.eventType === 'created' || evt.eventType === 'member_joined' || evt.eventType === 'member_left') {
        // created（团队创建）/ member_joined / member_left（成员增删）→ 以响应为准刷新详情 + 保留订阅键
        st.setTeamName(evt.teamName, leadSessionId)
        // [批 3a] sessionId 必传：订阅键 leadSessionId 即该 team 的 lead 会话（后端按它做会话隔离校验）
        teamsApi.get(evt.teamName, leadSessionId).then((team) => st.setTeam(leadSessionId, team)).catch(() => {})
      }
    } catch { /* 非法载荷忽略 */ }
  })
  const messages = registry.subscribe(client, `/topic/sessions/${leadSessionId}/team-messages`, (msg) => {
    try {
      const evt = JSON.parse(msg.body) as TeammateMessageEvent
      // [2026-10-23] 按订阅键（lead 会话）入桶 —— 原实现追加进全局数组，多会话并行时串台
      useTeamStore.getState().addMessage(leadSessionId, evt)
    } catch { /* 非法载荷忽略 */ }
  })
  return { status, messages }
}

/** bridge dismiss 订阅登记：sid -> sub（本地 message 竞速胜出 → 后端推 dismiss → dequeue 残留 bridge 请求）。
 *  模块级（非 hook ref）：subscribePermTopics 是模块级函数；生命周期随 perm 订阅（hook 内增删清理）。 */
const permissionResolvedSubs = new Map<string, StompSubscription>()
const bridgeDismissSubs = new Map<string, StompSubscription>()
/** [D] permission-delivery（未送达提示）订阅登记：sid -> sub */
const permissionDeliverySubs = new Map<string, StompSubscription>()

/**
 * 归一化产物的**收紧类型**：与 {@link PermissionRequestItem} 同形，但 `computerUse` **必填**。
 *
 * <p>WHY 需要它：{@link PermissionRequestItem.computerUse} 是**可选**字段 ⇒ 若归一化时漏抄，
 * TypeScript **不会报错**（手写字段清单的经典缺口）⇒ 症状 = 三条通道（message/bridge/channel
 * 共用本函数）一起退化成普通 allow/deny 弹窗，用户看不到「要控制哪些应用、能控制到什么程度」。
 * 把返回类型收紧成「`computerUse` 必填」⇒ **漏抄即编译失败**，三条通道再也无法漂移。
 *
 * <p>可赋给 {@link PermissionRequestItem}（交集类型是它的子类型）⇒ 调用方零改动。
 */
type NormalizedPermission = PermissionRequestItem & { computerUse: ComputerUseApproval | null }

/**
 * 权限事件 → 入队项（[2026-10-22] 从 subscribePermTopics 内联提取）。
 *
 * <p>STOMP `/permission-requests` 事件与会话状态 `pendingPermissions` **同形**，两处共用同一归一化，
 * 避免「补拉路径」与「实时路径」字段漂移（bridge 的 displayInput / suggestions 归一 / leader inbox
 * 都是易漏点）。未入队 → AskUserForm 拿不到 questions、或「始终允许」永远不出现。
 *
 * <p>⭐ **三条通道（message / bridge / channel）共用本函数** —— 实测核实，非假设：
 * {@link subscribePermTopics} 把三个 topic 归一到同一个 `toPermissionItem`（只按 kind 改
 * toolInput 的取字段名）。⇒ 本函数是**唯一**的入队归一化点，三条通道的字段行为天然一致，
 * 不存在「bridge 走一套、channel 走另一套」的分支漂移。
 */
function toPermissionItem(
  raw: PermissionEventPayload,
  sid: string,
  kind: PermissionRequestItem['kind'],
): NormalizedPermission {
  // C1 · leader inbox：reason.reason==='leader_inbox'；worker 名优先取后端补的 workerName
  const isLeaderInbox = raw.reason?.reason === 'leader_inbox'
  const workerName = isLeaderInbox ? (raw.workerName ?? extractWorkerName(raw.description)) : null
  // bridge 事件字段 = displayInput（后端 BridgePermissionRequestEvent），非 toolInput
  const toolInput = kind === 'bridge' ? (raw.displayInput ?? raw.toolInput) : raw.toolInput
  const suggestions = Array.isArray(raw.suggestions) && raw.suggestions.length > 0
    ? (raw.suggestions as PermissionRequestItem['suggestions']) : null
  return {
    kind, sessionId: sid, requestId: raw.requestId,
    // [问答收敛] 保留工具调用 id（回答后给对应卡片打「已回答 · 等待结果」）
    toolUseId: raw.toolUseId ?? null,
    toolName: raw.toolName ?? '',
    description: raw.description, reason: raw.reason, warning: raw.warning, toolInput,
    isLeaderInbox, workerName, workerBadgeColor: raw.workerBadgeColor ?? null,
    timestampMs: raw.timestampMs, suggestions,
    // [桌面控制审批面板] 后端算好的应用清单 + 授权范围文案。
    //   ⚠️ 本函数是**手写字段清单** ⇒ 漏抄本字段没有任何编译期约束；且补拉路径与实时路径
    //   **共用本函数** ⇒ 漏抄的症状 = 切会话 / F5 后授权范围消失（普通 allow/deny 弹窗）。
    //   ✅ 已用**收紧返回类型** {@link NormalizedPermission}（computerUse 必填）补上编译期约束：
    //   漏抄本行 ⇒ `tsc` 立即报错，不再靠人眼盯手抄清单。
    //   已有单测锁死（front/src/api/__tests__/computerUseApproval.test.ts 实时路径 +
    //   useChatSocket.pendingReplay.test.tsx 补拉路径 +
    //   useChatSocket.computerUseChannels.test.tsx **三通道** message/bridge/channel）。
    computerUse: raw.computerUse ?? null,
    // [V333 AFK] 计时参数随请求下发（缺省 = 不启用，行为与改造前一致）。
    //   ⚠️ 同 computerUse：本清单是手抄的，漏抄 ⇒ 只有「实时」路径能倒计时、补拉丢失。
    //   补拉丢失是**可接受**的：计时只发生在当前可见卡片上，刷新/切会话不回放计时。
    afkTimeoutMs: raw.afkTimeoutMs ?? null,
    afkCountdownMs: raw.afkCountdownMs ?? null,
  }
}

/**
 * 权限请求入队 · **唯一入队点**（四条到达路径全部经此函数）。
 *
 * <p><b>WHY 收口到这里</b>：同一次提问会被四条路径送达 ——
 * 实时 message / bridge / channel 三通道 + REST 补拉（{@link replayPendingPermissions}，
 * 切会话 / 重连 / 8 秒兜底轮询都会再捞一次）。此前每条路径各自调
 * {@code enqueuePermission}，若把「发通知」散在各路径里，必然出现「同一次提问弹 N 条通知」。
 * ⇒ 收口成一处：<b>入队 + 去重 + 通知</b> 三件事同一个函数，同一个判据。
 *
 * <p><b>去重判据</b>：requestId（工具调用 id）。三条通道 + 补拉用的是**同一个** owner
 * requestId（见 PendingPermissionSnapshot 的 javadoc）⇒ 按它去重即可全覆盖。
 * 队列里已有该项 ⇒ 直接跳过（不重复入队，也不重复通知）。
 *
 * <p><b>通知判据</b>：{@code toolInput.questions} 非空 ⇒ 是「提问型」请求（与后端
 * {@code WebSocketPermissionPrompter} 自己的诊断日志同口径，也与 PermissionBubble
 * 渲染选择题读的字段一致）⇒ 发一条系统通知。
 *
 * <p>⛔ 通知用**独立 tag**（{@code nexusai-ask-user}）：系统通知的默认 tag
 * （{@code nexusai-turn-done}）在 Web 通道里同 tag 会**互相替换** ⇒ 用默认 tag 发提问
 * 通知会把「本轮已完成」顶掉。
 *
 * <p>⛔ 通知失败一律静默：通知是锦上添花，不能因为它把权限入队流程打挂。
 */
function enqueuePermissionItem(item: NormalizedPermission): void {
  const st = useChatStore.getState()
  // 已在队列（同一 requestId 的重复到达）⇒ 不重复入队、不重复通知
  if (st.permissionQueue.some((r) => r.requestId === item.requestId)) return
  st.enqueuePermission(item)
  // 提问型请求 → 系统通知（去重表按 requestId；跨路径只发一次）
  if (!markAskUserQuestionNotified(item.requestId, item.toolInput)) return
  const summary = askQuestionSummary(item.toolInput)
  const sessionTitle = st.sessions.find((s) => s.id === item.sessionId)?.title?.trim()
  void sendSystemNotification({
    title: 'NexusAI · 需要你回答',
    body: summary || sessionTitle || '有工具在等你回答',
    tag: 'nexusai-ask-user',
    // 载荷：用户点通知时回读 ⇒ 拉回前台并切到该会话
    extra: { sessionId: item.sessionId },
  })
}

/**
 * 会话状态补拉 · 对齐 dsh「宿主在每次打开/切换会话时重放未回答的 pending」（stable rpcId replay）。
 *
 * <p>为什么必须有：权限请求本体是**一次性 STOMP 推送**。请求到达时若该会话不在前端订阅集合
 * （非当前会话且无活跃流），事件被静默丢弃 —— 用户看不到黄点、切回也不会弹
 * （实测 AskUserQuestion 在 sess-df8b40c2 等 12 分钟后被 Deny）。这里按 requestId 去重后补入队。
 *
 * <p>老后端无该端点 → 静默（catch 为空）；空列表 → 无变化（该会话本就没有待回答交互）。
 */
function replayPendingPermissions(sid: string): void {
  void sessionApi.state(sid)
    .then((st) => {
      const list = st?.pendingPermissions ?? []
      if (list.length === 0) return
      for (const raw of list) {
        if (!raw?.requestId) continue
        enqueuePermissionItem(toPermissionItem(raw, sid, 'message'))
      }
    })
    .catch(() => { /* 老后端无该端点 / 网络失败 → 静默（不影响实时通道） */ })
}

/** 订阅单会话 3 种权限 topics（message/bridge/channel）→ 入队。
 *  多会话各订阅各的；弹窗由 App 过滤当前会话（非本会话不默认弹，侧栏黄点提示）。
 *  导出仅供测试直接驱动（归一化字段清单是本模块唯一的入队点，改错无编译期约束）。 */
export function subscribePermTopics(client: Client, sid: string, registry: TopicRegistry = createTopicRegistry()): { message: StompSubscription; bridge: StompSubscription; channel: StompSubscription } {
  const topics = [
    { kind: 'message', topic: `/topic/sessions/${sid}/permission-requests` },
    { kind: 'bridge', topic: `/topic/sessions/${sid}/permission-bridge-requests` },
    { kind: 'channel', topic: `/topic/sessions/${sid}/permission-channel-requests` },
  ] as const
  const subs = {} as { message: StompSubscription; bridge: StompSubscription; channel: StompSubscription }
  topics.forEach(({ kind, topic }) => {
    subs[kind] = registry.subscribe(client, topic, (msg) => {
      // ⭐ 解析结果**标注线格式类型**（不是 any）⇒ 三条通道的字段名由 `PermissionEventPayload`
      //   统一约束：后端改字段名（如 computerUse）时**编译期**报错，而不是静默丢字段
      //   ⇒ 症状（授权范围消失 / 命中 fail-loud）不会以「编译全绿但线上坏」的形式出现。
      const raw = JSON.parse(msg.body) as PermissionEventPayload
      if (!raw?.requestId) return
      // TEMP 诊断（联调 §38）：确认权限事件到达 + 订阅键（sessionId 匹配检查）
      console.debug(`[perm] ${kind} event on ${topic}`, { requestId: raw.requestId, toolName: raw.toolName, sessionId: sid })
      // ⚠️ 按 requestId 去重：同一会话可能同时存在 watchSubs（名单订阅）与 permSubs（本订阅）
      //   两条 message topic 通道 ⇒ 同一条事件会到达两次。不去重会让队列里堆出重复项
      //   （显示无碍——find 只取第一个，但「已处理/未处理」计数与去重语义会失真）。
      //   （去重 + 通知已收口到 enqueuePermissionItem · 覆盖三条通道 + REST 补拉）
      enqueuePermissionItem(toPermissionItem(raw, sid, kind))
      // ⚠️ 队列长度取**入队后**的新状态（入队前的快照少 1）
      console.debug('[perm] queued, queueLen=', useChatStore.getState().permissionQueue.length, raw.requestId)
      // 后端无限等待用户响应（2026-08-24 移除 30s 自动超时；用户取消会话 → user_abort）
    })
  })
  // 本地 message 竞速胜出 → 后端 WebSocketPermissionPrompter.onResponse → bridgeCallbacks.sendResponse
  //   推 dismiss → 移除对应 bridge 请求（防同一 tool_use 的 bridge 事件残留 → 第二弹窗）
  // 竞速非本地分支胜出（hook / bridge / channel）⇒ 后端推 permission-resolved
  //   ⇒ 关掉本地那个已经失效的弹窗（否则用户点下去毫无反应：后端已 claim，直接丢弃）
  //
  // ⚠️ 与 permission-bridge-dismiss 的分工：
  //   · bridge-dismiss = 本地答了 → 关 bridge 的弹窗
  //   · resolved       = 别处答了 → 关本地的弹窗（本订阅）
  //   最终都走 dequeuePermission —— 队列按 requestId 唯一，重复删是幂等的。
  if (!permissionResolvedSubs.has(sid)) {
    const resolved = registry.subscribe(client, `/topic/sessions/${sid}/permission-resolved`, (msg) => {
      try {
        // [P0] 后端同时下发 toolUseId（三条通道共用的关联键）。只按 requestId 删会漏掉
        //   bridge/channel 副本 ⇒ 卡片不消失、输入框锁死；这里按 `toolUseId ?? requestId`
        //   清掉该会话的**全部**副本（topic 已按会话隔离，不会误伤其它会话）。
        const payload = JSON.parse(msg.body) as { requestId?: string; toolUseId?: string; source?: string }
        if (payload.requestId) {
          if (import.meta.env.DEV) {
            console.debug('[perm] resolved elsewhere → dismiss local', payload.requestId,
              payload.toolUseId, payload.source)
          }
          useChatStore.getState().resolvePermission(
            sid, payload.toolUseId ?? null, payload.requestId)
        }
      } catch { /* 非法载荷忽略 */ }
    })
    permissionResolvedSubs.set(sid, resolved)
  }
  if (!bridgeDismissSubs.has(sid)) {
    const dismiss = registry.subscribe(client, `/topic/sessions/${sid}/permission-bridge-dismiss`, (msg) => {
      try {
        const payload = JSON.parse(msg.body) as { requestId?: string }
        if (payload.requestId) useChatStore.getState().dequeuePermission(payload.requestId)
      } catch { /* 非法载荷忽略 */ }
    })
    bridgeDismissSubs.set(sid, dismiss)
  }
  // [D 未送达上抛] 后端把「哪些渠道没送出去」单独推来（⛔ 不是决策事件）。
  //   只补到已存在的卡片上；请求卡片由 message 通道先到（后端顺序保证），
  //   没找到就忽略 —— 绝不因此新建一张卡。
  if (!permissionDeliverySubs.has(sid)) {
    const delivery = registry.subscribe(client, `/topic/sessions/${sid}/permission-delivery`, (msg) => {
      try {
        const payload = JSON.parse(msg.body) as {
          requestId?: string
          toolUseId?: string
          failures?: Array<{ channel?: string; peerName?: string; reasonCode?: string; reason?: string }>
        }
        if (!payload?.requestId || !Array.isArray(payload.failures) || payload.failures.length === 0) return
        useChatStore.getState().setPermissionDeliveryFailures(
          sid, payload.toolUseId ?? null, payload.requestId, payload.failures)
      } catch { /* 非法载荷忽略 */ }
    })
    permissionDeliverySubs.set(sid, delivery)
  }
  return subs
}

/**
 * 从会话级 topic 解析会话 id：`/topic/sessions/{sid}`、`/topic/sessions/{sid}/stream|status|…`。
 * 非会话 topic（如 `/topic/tasks`）→ null。
 */
function sessionIdOfTopic(topic?: string): string | null {
  if (!topic) return null
  const m = /^\/topic\/sessions\/([^/]+)(?:\/|$)/.exec(topic)
  return m ? decodeURIComponent(m[1]) : null
}

/**
 * 事件归属会话（**topic 优先**）· [2026-10-23 跨会话串台修复]。
 *
 * <p>WHY：「这一帧属于哪个会话」的唯一权威是**投递通道**（订阅的 topic 本身就编码了 sid），
 * 载荷里的 `sessionId` 只是冗余标注。原实现反着来 —— 先看载荷，载荷缺失才回落到
 * **当前活动会话** ⇒ 任一缺 `sessionId` 的帧（后台/旁路/旧后端）都会写进当前会话的 store，
 * 表现为「另一个会话的内容混进了当前会话」，且 F5（只重拉 messages、不清 streams）也去不掉。
 *
 * <p>两处不一致（topic 说 A、载荷说 B）时不静默：按 topic 归位并留痕，便于抓上游写错的一侧。
 */
function resolveEventSid(evt: StreamEvent, topic: string | undefined, fallback: string | null): string {
  const topicSid = sessionIdOfTopic(topic)
  const evtSid = evt.sessionId ?? null
  if (topicSid && evtSid && topicSid !== evtSid) {
    console.warn('[stream] 会话归属不一致（以 topic 为准）', { topicSid, evtSid, type: evt.type })
  }
  return topicSid ?? evtSid ?? fallback ?? ''
}

/**
 * 建立 STOMP 连接，订阅当前会话的 streamTopic + 权限 topic。
 * 收到事件后分发到 chatStore（chunk 累积 / complete 落库 / 权限入队 / 状态更新）。
 */
export function useChatSocket(
  sessionId: string | null,
  /** 所有活跃流式会话 → streamTopic（sendMessage 登记 / complete·cancel 明确移除 · 多会话并行订阅：
   *   切走会话不取消订阅，原会话 chunk/complete 持续接收直到结束，状态准确） */
  activeStreams: Record<string, string>,
  showToast?: (msg: string, type?: 'success' | 'info') => void,
  /** 会话生命周期明确信号：complete / cancelled 到达 → 回调 App 移除 activeStreams。
   *   对齐 Harness 事件驱动确定性——不用「streams 从有到无」推断移除（推断与登记竞争 = 卡住根因）。
   *   topic 参数：事件来源的 streamTopic，App 侧校验当前登记匹配才删（防旧 turn 终止误删新 turn 登记）
   *   kind 参数：终态类型 —— complete（正常跑完）/ error（模型调用失败）/ cancel（用户主动停止）。
   *   App 用它决定系统通知的文案（取消不发通知：用户自己按的停止，他本来就知道）。 */
  onSessionDone?: (sessionId: string, topic?: string, kind?: TurnEndKind) => void,
  /** 排队命令被后端消费（queue.drained）→ 回调 App：append 正式气泡 + 登记新 streamTopic。
   *   drained[].uuid = 后端 user 消息 id（DB 权威），前端气泡 id 用它 → GET 刷新不重复。
   *   [busy 气泡附件胶囊] drained[].userAttachments = 后端权威附件快照（与 GET /messages 同投影）——
   *   原样透传（形状搬运），App 侧直接挂到气泡上；前端不重算 contentId/url。 */
  onQueueDrained?: (sessionId: string, drained: DrainedQueueItem[]) => void,
  /** 排队命令快照变化（queue.changed）→ 回调 App：刷新排队框（useCommandQueue.setQueued） */
  onQueueChanged?: (sessionId: string, commands: { content: string; mode: string; isEditable: boolean; isMeta?: boolean }[]) => void,
  /** [断连恢复] WS 被服务端强杀（send time limit 超时 → close）后,重连收到的第一个 message.complete
   *   触发回调 → App 按 sid 权威重拉 GET /messages 补偿缺口。根治「complete 推给零订阅者丢失 → 打字机永久卡死」。 */
  onReconnectReload?: (sid: string) => void,
  /** [sm-boundary-reload] 本轮有压缩落库成功（message.complete.compacted=true）→ finalize 之后回调 App
   *   重拉尾页补对账层（即时层 = 同点推送的 message.insert boundary 行；同 id 幂等收敛不重复）。
   *   App 侧注册既有 handleReconnectReload（复用同一重拉实现，不新写一套）。 */
  onCompactedReload?: (sid: string) => void,
  /**
   * [会话状态同步 · 2026-10-22] 需要**实时**监听权限/提问的会话 id 集合（通常 = 会话列表）。
   *
   * <p>WHY：权限请求只推 `/topic/sessions/{sid}/permission-requests`。原实现只订阅「当前会话 +
   * 有活跃流的会话」⇒ 其它会话的请求到达时无订阅者、事件被丢弃 → 侧栏没有黄点、切回也不弹
   * （实测 AskUserQuestion 在 sess-df8b40c2 等 12 分钟后被 Deny）。
   * 这里对名单内每个会话补订阅**一个** message topic（bridge/channel 仍按需），开销 = 会话数 × 1。
   *
   * <p>缺省 `[]` → 只监听当前会话（旧行为，测试/嵌入方零改动）。
   */
  knownSessionIds?: string[],
  /**
   * [产物实时推送 2026-11-04] 后端产物抽取完成推了 `/topic/sessions/{sid}/artifact`
   * → 回调 App 立即重拉产物列表（不再等 15 秒轮询）。
   *
   * <p><b>载荷带「是哪一条 + 是不是新建」</b>（2026-11-04 修）：
   * 原实现只做「踢一脚」（不读 body）⇒ 回调只知道「有东西变了」，不知道是哪条、
   * 也不知道是新建还是更新 ⇒ App 只能取 `list[0]` 打开 ⇒
   * **上一轮的旧产物被重新推送时会被当成新的弹出来**（用户实测「新轮次会默认打开之前的产物」）。
   * ⇒ 现在把 {@code created} 与 {@code artifactId} 一并透出，让调用方能精确判断。
   *
   * <p>⚠️ 必须放在参数表**末尾**：调用方全用位置参数，插在中间会让后续实参整体错位。
   */
  onArtifactPush?: (sid: string, payload: ArtifactPushPayload) => void,
  /**
   * [active-today 重启主动补齐 2026-11-29] 拉一次「今天活跃」会话名单（成功 → ids；失败/超时 → null）。
   *
   * <p>onConnect（首开 / 后端重启重连 / 切会话重建）会**立即**调用它，完成后才建 known 订阅；
   * 失败沿用当前名单继续订阅。30s 定时器是兜底，二者并存。
   */
  fetchActiveToday?: () => Promise<string[] | null>,
) {
  const clientRef = useRef<Client | null>(null)
  /** [统一订阅注册器] 本 hook 所有 STOMP 订阅的唯一登记点：切会话 / 断连 / 卸载一把清空。 */
  const registryRef = useRef<TopicRegistry | null>(null)
  if (registryRef.current === null) registryRef.current = createTopicRegistry()
  const registry = registryRef.current
  /** 最近一次已处理的 sessionId（区分首挂载与真实切换） */
  const lastSessionSidRef = useRef<string | null>(null)
  /** 切会话重建连接的串行链（快速连切时不并发 deactivate/activate） */
  const reconnectChainRef = useRef<Promise<void>>(Promise.resolve())
  /** [订阅兜底 A] 断连/切会话前仍「应持续接收」的会话 stream topic（重连后补订）——
   *  仅保留当前会话 / activeStreams / 已知会话，避免把历史访问过的 sid 无限累积回来。 */
  const resubscribeStreamSidsRef = useRef<Set<string>>(new Set())
  const setConnection = useChatStore((s) => s.setConnection)
  /** 当前会话团队 leadSessionId（STOMP 订阅键 · TeamPanel 从 teamContext 写入） */
  const leadSessionId = useTeamStore((s) => s.leadSessionId)
  // [会话状态同步] 已知会话的 message 权限 topic 订阅（每个会话仅 1 个 topic · 供侧栏黄点）
  const watchSubsRef = useRef<Map<string, StompSubscription>>(new Map())
  /** 名单经 ref 读最新值（onConnect 闭包用） */
  const knownSessionIdsRef = useRef<string[]>(knownSessionIds ?? [])
  knownSessionIdsRef.current = knownSessionIds ?? []
  /** [active-today] onConnect 主动拉名单的函数（经 ref：onConnect 闭包建立于 [] 依赖，不能捕获过期 prop） */
  const fetchActiveTodayRef = useRef(fetchActiveToday)
  fetchActiveTodayRef.current = fetchActiveToday
  /** [active-today] 连续 onConnect 的代次：旧响应不得覆盖新名单 */
  const knownSessionsSyncSeqRef = useRef(0)
  /** [多会话运行点] 上次已处理的已知会话集合（差集守卫）。null = 尚未初始化（首次 effect 只记账不重查，
   *  载入那一次由 onConnect 的全量重建覆盖）—— storeSessions 每 5s 刷新 ⇒ knownSessionIds 引用每次都变，
   *  全量重建会退化成「每 5s × N 个 GET」。 */
  const knownIdsSnapRef = useRef<Set<string> | null>(null)
  // 多会话订阅：sessionId -> stream sub / permission subs（activeStreams 增删时动态增删）
  const activeStreamsRef = useRef(activeStreams)
  activeStreamsRef.current = activeStreams
  // onSessionDone 经 ref 转发（effect/闭包不捕获过期回调）
  const onSessionDoneRef = useRef(onSessionDone)
  /** [产物实时推送] 同款 ref 转发（订阅闭包建立于连接时，不能捕获过期回调） */
  const onArtifactPushRef = useRef(onArtifactPush)
  onArtifactPushRef.current = onArtifactPush
  onSessionDoneRef.current = onSessionDone
  // onQueueDrained 经 ref 转发
  const onQueueDrainedRef = useRef(onQueueDrained)
  onQueueDrainedRef.current = onQueueDrained
  // onQueueChanged 经 ref 转发
  const onQueueChangedRef = useRef(onQueueChanged)
  onQueueChangedRef.current = onQueueChanged
  // [断连恢复] onReconnectReload 经 ref 转发
  const onReconnectReloadRef = useRef(onReconnectReload)
  onReconnectReloadRef.current = onReconnectReload
  // [sm-boundary-reload] onCompactedReload 经 ref 转发（同 onReconnectReload 模式：effect/闭包不捕获过期回调）
  const onCompactedReloadRef = useRef(onCompactedReload)
  onCompactedReloadRef.current = onCompactedReload
  /** [断连恢复] WS 被服务端强杀（Send time exceeded → close 1011）后置 true;重连后第一个 message.complete
   *   触发权威重拉并复位（补偿断连窗口内被零订阅者丢弃的 chunk/complete —— 打字机永久卡死的直接原因）。
   *   不放 onConnect 复位:断连丢事件的 turn 其 complete 在重连之后才到,onConnect 过早复位会漏掉这次补偿。 */
  const wasDisconnectedRef = useRef(false)
  /** 流式订阅登记：sid -> sub（会话级单 topic /topic/sessions/{sid}/stream 常驻 · 不随消息退订） */
  const streamSubsRef = useRef<Map<string, StompSubscription>>(new Map())
  const permSubsRef = useRef<Map<string, { message: StompSubscription; bridge: StompSubscription; channel: StompSubscription }>>(new Map())
  /** 当前会话常驻 team topics 订阅（创建团队后立即收 created） */
  const teamSubsRef = useRef<{ status: StompSubscription; messages: StompSubscription } | null>(null)
  /** 团队实际会话（leadSessionId ≠ 当前会话时）的 team topics 订阅（动态重订） */
  const teamLeadSubsRef = useRef<{ status: StompSubscription; messages: StompSubscription } | null>(null)
  /** 常驻订阅会话 status topic（/topic/sessions/{sid}/status）· 收 session.title（title 生成在 complete 后、
   *   stream topic 已退订会丢 → 治「新建会话 title 不显示」）+ session.status。不随 activeStreams 取消。 */
  const statusSubsRef = useRef<Map<string, StompSubscription>>(new Map())
  /** 会话级常驻订阅登记：sid -> { token, queue }（token-warning / queue 按 sid 常驻 ——
   *   切走后原会话排队消费（queue.drained）/ 压缩警告仍需收；不随 sessionId 重订，同 stream/perm 模式）。 */
  const sessionLevelSubsRef = useRef<Map<string, { token: StompSubscription; queue: StompSubscription; compact: StompSubscription; files: StompSubscription; artifact: StompSubscription; goal: StompSubscription }>>(new Map())
  /** 当前会话 scoped 订阅句柄（team/todo/skill —— 随 sessionId 切换重订；
   *   stream/perm/status/token-warning/queue 按 sid 常驻不在此列）。sessionId 变化时先退订再订阅，client 单例不重建。 */
  const sessionScopedSubsRef = useRef<StompSubscription[]>([])
  /** 最新 sessionId（client 单例 onConnect 需读最新值订阅 scoped topics） */
  const sessionIdRef = useRef(sessionId)
  sessionIdRef.current = sessionId

  // ── 压缩进度事件归一（compact-progress STOMP → chatStore.compact[sid] UI 态）──
  // [多会话隔离 2026-09-11] 累加器（firstChars/pct）与「完成态渐隐」定时器**按会话各一份**：
  //   原实现是应用级单值/单定时器（App 只调一次本 hook）→ 两会话并发压缩时 B 的首帧 chars 覆盖
  //   A 的差分基准（A 的百分比跳变）、且任一事件的「先 clear 定时器」会把另一会话的渐隐定时器掐掉。
  //   键 = sessionId：表（ui+accs）由纯函数 reduceCompactTable 按 sid 变换，store 只镜像 ui 部分。
  const compactTableRef = useRef<CompactTable>(EMPTY_COMPACT_TABLE)
  const compactDoneTimersRef = useRef<Map<string, ReturnType<typeof setTimeout>>>(new Map())
  function handleCompactEvent(sid: string, raw: CompactProgressWire) {
    if (!sid) return
    const st = useChatStore.getState()
    // 只清【本会话】的待定渐隐定时器（别的会话的压缩不受影响）
    const pending = compactDoneTimersRef.current.get(sid)
    if (pending != null) { clearTimeout(pending); compactDoneTimersRef.current.delete(sid) }
    // [停止键收口] 用户已显式取消该会话的压缩（App.stopStreaming → 该会话进度态置 status='canceled'）：
    //   后端 finally 仍会推 compact_end —— 不能再让横幅弹回「压缩完成」（取消后 0.9s 的完成态自相矛盾）。
    if (raw.type === 'compact_end' && isCompactCanceled(st.compact[sid])) {
      compactTableRef.current = dropCompactSession(compactTableRef.current, sid)
      st.clearCompact(sid)   // 删键收尾（取消时已置 visible=false）→ 读取侧回落 EMPTY_COMPACT
      return
    }
    const { table, changed, hideAfterMs } = reduceCompactTable(compactTableRef.current, sid, raw)
    compactTableRef.current = table
    // 未知子类型（changed=false）→ 不写 store（避免空事件把进度态刷成缺省）
    if (!changed) return
    st.setCompact(sid, table.ui[sid])
    if (hideAfterMs != null) {
      compactDoneTimersRef.current.set(sid, setTimeout(() => {
        compactDoneTimersRef.current.delete(sid)
        // 删除该会话的键（ui + 累加器）→ 读取侧回落 EMPTY_COMPACT（横幅消失、发送键复原），不留残留
        compactTableRef.current = dropCompactSession(compactTableRef.current, sid)
        useChatStore.getState().clearCompact(sid)
      }, hideAfterMs))
    }
  }

  // 订阅当前会话 scoped topics（team/todo/skill · 当前会话 UI 状态）· 返回句柄数组供退订
  function subscribeCurrentSessionScoped(client: Client, sid: string): StompSubscription[] {
    const subs: StompSubscription[] = []
    // Team 协作 topics（方案3：按 lead 会话订阅）。当前 sid 常驻订阅——创建团队的会话 = 当前会话，
    //   团队创建瞬间 leadSessionId 尚未写入 store，若只靠 leadSessionId 订阅会漏 created 事件。
    //   lead 会话的 team 订阅由独立 leadSessionId effect 负责（不在此，避免双订）。
    const activeTeamSub = subscribeTeamTopics(client, sid, registry)
    subs.push(activeTeamSub.status, activeTeamSub.messages)
    teamSubsRef.current = { status: activeTeamSub.status, messages: activeTeamSub.messages }
    // Todo 清单（整体替换语义）
    subs.push(registry.subscribe(client, `/topic/sessions/${sid}/todos`, (msg) => {
      let raw: Record<string, unknown>
      try { raw = JSON.parse(msg.body) } catch { return }
      if (raw.type !== 'todo.update') return
      const todoKey = typeof raw.todoKey === 'string' ? raw.todoKey : sid
      const list = Array.isArray(raw.todos) ? (raw.todos as TodoItem[]) : []
      useTodoStore.getState().setTodos(todoKey, list)
    }))
    // 会话级事件 / skill_improvement.suggestion
    subs.push(registry.subscribe(client, `/topic/sessions/${sid}`, (msg) => {
      const raw = JSON.parse(msg.body) as SkillImprovementSuggestionWire
      if (raw.type === 'skill_improvement.suggestion') {
        useSkillSurveyStore.getState().show({
          skillName: raw.skillName ?? '', updateCount: raw.updateCount ?? 0,
          sessionId: raw.sessionId ?? sid,
        })
      }
    }))
    return subs
  }

  // 退订当前会话 scoped topics（sessionId 切换时 · lead 会话 team 由 leadSessionId effect 管理）
  function unsubscribeCurrentSessionScoped() {
    for (const sub of sessionScopedSubsRef.current) sub.unsubscribe()
    sessionScopedSubsRef.current = []
    teamSubsRef.current = null
  }

  /** 订阅会话级常驻 topics（token-warning / queue · 按 sid 常驻，切走不退订）：
   *   queue.drained（排队消息消费）与 token-warning（压缩警告）都是会话级事件，
   *   原会话切走后仍需收到 → 按 sid 登记，不随 sessionId 重订（对齐 stream/perm/status 模式）。 */
  function subscribeSessionLevel(client: Client, sid: string) {
    if (sessionLevelSubsRef.current.has(sid)) return
    const token = registry.subscribe(client, `/topic/sessions/${sid}/token-warning`, (msg) => {
      let raw: Record<string, unknown>
      try { raw = JSON.parse(msg.body) } catch { return }
      const st = useChatStore.getState()
      // [按会话键控] 告警写入本订阅所属会话（topic 即 /topic/sessions/{sid}/...）——
      //   原实现写全局单字段 → A 会话告警出现在 B，且切会话无清理。
      if (raw.suppressed) {
        st.setTokenWarning(sid, null)
      } else {
        st.setTokenWarning(sid, {
          type: 'token_warning', sessionId: sid, suppressed: false,
          tokenUsage: raw.tokenUsage as number | undefined,
          contextWindow: raw.contextWindow as number | undefined,
          percentLeft: raw.percentLeft as number | undefined,
        })
      }
    })
    // [产物实时推送 2026-11-04] 后端抽取完成即推 → 立即重拉产物列表（不再等 15 秒轮询）。
    //   载荷只取「是哪一条 + 是不是新建」两个判据字段（其余字段仍以重拉 list 为权威口径，
    //   与既有轮末 3 秒补拉同一条路径，避免两处各自解析 DTO 而漂移）。
    //   WHY 要这两个字段：只「踢一脚」的话，App 不知道推的是哪一条 ⇒ 只能取 list[0]
    //   ⇒ 旧产物被重新推送时会被当成新的弹出来（用户实测「新轮次会默认打开之前的产物」）。
    const artifact = registry.subscribe(client, `/topic/sessions/${sid}/artifact`, (msg) => {
      let raw: Record<string, unknown> | null = null
      try { raw = JSON.parse(msg.body) } catch { return }
      const artifactNode = raw?.artifact as { id?: unknown; kind?: unknown } | undefined
      const payload: ArtifactPushPayload = {
        artifactId: typeof artifactNode?.id === 'string' ? artifactNode.id : null,
        kind: artifactNode?.kind === 'deliverable' || artifactNode?.kind === 'source'
          ? artifactNode.kind
          : null,
        created: raw?.created === true,
      }
      onArtifactPushRef.current?.(sid, payload)
    })
    // 压缩进度（compact-progress · 按 sid 常驻）：manual/auto /compact 进行中 → 驱动输入框上方进度横幅 + 发送键变停止
    const compact = registry.subscribe(client, `/topic/sessions/${sid}/compact-progress`, (msg) => {
      let raw: Record<string, unknown>
      try { raw = JSON.parse(msg.body) } catch { return }
      // [透传 sid] 订阅闭包里的 sid 即事件归属会话 —— 原实现把 raw 交给无 sid 的 handler，
      //   任何会话的事件都写进同一个全局对象（切会话后 B 显示 A 的进度）。
      handleCompactEvent(sid, raw as CompactProgressWire)
    })
    const queue = registry.subscribe(client, `/topic/sessions/${sid}/queue`, (msg) => {
      let raw: Record<string, unknown>
      try { raw = JSON.parse(msg.body) } catch { return }
      // isEditable 判据单点 = isQueuedCommandEditable（CC :359-361 非 task-notification && !isMeta）——
      //   ⛔ 不要在这里内联 `mode === 'prompt' && !isMeta`：与 useCommandQueue 的本地过滤判据会漂移
      //   （两处若一处改一处忘 ⇒ 排队框显示与「Esc 拉回」结果对不上，且单测全绿）。
      const toQueued = (c: Record<string, unknown>) => ({
        content: String(c.content ?? ''), mode: String(c.mode ?? 'prompt'),
        isEditable: isQueuedCommandEditable({ mode: c.mode as string | undefined, isMeta: !!c.isMeta }),
        isMeta: !!c.isMeta,
      })
      if (raw.type === 'queue.changed') {
        const list = Array.isArray(raw.commands) ? (raw.commands as Record<string, unknown>[]) : []
        onQueueChangedRef.current?.(sid, list.map(toQueued))
      } else if (raw.type === 'queue.drained') {
        const drained = Array.isArray(raw.drained) ? (raw.drained as Record<string, unknown>[]) : []
        const remaining = Array.isArray(raw.commands) ? (raw.commands as Record<string, unknown>[]) : []
        // 排队条刷新（remaining 移除已消费）+ 气泡 append 回调（App 立即 append 用户2 气泡，
        //   渲染按 userMessageId 分组自动排到当前 assistant 工具轮之后 —— 工具边界插入，不延后到 complete）
        onQueueChangedRef.current?.(sid, remaining.map(toQueued))
        // [busy 气泡附件胶囊] 载荷归一（含后端权威快照 userAttachments）抽到 utils/queuedUserBubble：
        //   闭包内联的映射无法单测 ⇒ 写错时单测全绿而线上胶囊消失。⛔ 不要在此处按请求体重算附件
        //   —— path 附件请求体无 contentId，重算必得不可点胶囊（详见该模块头注）。
        onQueueDrainedRef.current?.(sid, parseDrainedQueueItems(drained))
      }
    })
    // [Phase2 · session-file-panel-collapse-atfile] 会话改动文件（files.changed · 全量快照整表替换 → chatStore.changedFiles）
    const files = registry.subscribe(client, `/topic/sessions/${sid}/files`, (msg) => {
      let parsed: unknown
      try { parsed = JSON.parse(msg.body) } catch { return }
      const raw = parsed as { files?: Array<{ path?: string | null; status?: string | null; additions?: number | null; deletions?: number | null }> } | null
      if (raw && Array.isArray(raw.files)) {
        useChatStore.getState().setChangedFiles(sid, toChangedSessionFiles(raw))
      }
    })
    // [goal V253] 目标状态推送（goal.changed · 会话级 topic）→ 直接写 chatStore.goal[sessionId]
    //   ⚠️ 归一判据单点 = utils/goalState.parseGoalPayload（字段缺失/类型不对 → null ⇒ 不渲染坏 UI）。
    //   前端**不自己推断** phase（那会重演 DSH「activation 失真」的坑：进程内状态重启后 disarm，
    //   UI 直读会误判「在跑」）。
    const goal = registry.subscribe(client, `/topic/sessions/${sid}/goal`, (msg) => {
      let raw: Record<string, unknown>
      try { raw = JSON.parse(msg.body) } catch { return }
      if (raw.type !== 'goal.changed') return
      const payload = parseGoalPayload(raw.goal)
      useChatStore.getState().setGoal(sid, payload)
    })
    sessionLevelSubsRef.current.set(sid, { token, queue, compact, files, artifact, goal })
  }

  /**
   * 为会话订阅 stream topic（幂等 · 已订阅则跳过）。
   *
   * <p>cron/Ask 实时流修复：stream topic 改为「当前会话常驻订阅」。根因 —— 后端 cron 定时任务
   * 触发 / AskUserQuestion 应答后由 CronIdleExecutor 主动启动 agent_loop 推流到
   * /topic/sessions/{sid}/stream，但原 {@link syncAllStreams} 只在 activeStreams 有该会话登记时
   * 才订阅、无活跃流即退订 → 前端未订阅 → 收不到 chunk → 打字机不显示，F5 重拉才有。
   * 当前会话常驻订阅后：后端主动推流（cron/Ask 续跑）前端实时收到。complete 到达时
   * onSessionDone 幂等移除 activeStreams（不在则 no-op），常驻订阅保留供下次主动推流。
   */
  /**
   * [会话状态同步] 为「已知会话」补订 `/permission-requests`（只 message 一种 topic，幂等）。
   *
   * <p>当前会话已由 {@link subscribePermTopics} 订阅 3 种 topic（permSubsRef 有记录）→ 跳过；
   * 其余会话只订 1 个，用于**实时黄点**。断线由 onConnect 重建（map 在 clearSubscriptions 清空）。
   */
  function syncKnownPermSubscriptions(client: Client): void {
    if (!client?.connected) return
    for (const sid of knownSessionIdsRef.current) {
      if (!sid || permSubsRef.current.has(sid) || watchSubsRef.current.has(sid)) continue
      watchSubsRef.current.set(sid, registry.subscribe(client, `/topic/sessions/${sid}/permission-requests`, (msg) => {
        try {
          const raw = JSON.parse(msg.body) as PermissionEventPayload
          if (!raw?.requestId) return
          // 去重 + 通知收口到 enqueuePermissionItem（与三通道实时路径共用）
          enqueuePermissionItem(toPermissionItem(raw, sid, 'message'))
        } catch { /* 非法载荷忽略 */ }
      }))
    }
  }

  /**
   * [多会话运行点 · 2026-11-12] 为「已知会话」补订 status topic（幂等，{@link subscribeStatusTopic} 内判重）。
   *
   * <p>WHY：{@code session.status} 只在 `/topic/sessions/{sid}/status` 上推，而原实现只订**当前会话**
   * ⇒ F5 / 重启后其它会话的 run 起轮/收口事件无人接收，侧栏运行点永远不亮（用户实测）。
   * handler 本身已按 sid 写 store（{@code setServerRunning}），故只要订阅面扩大即生效。
   */
  function syncKnownStatusSubscriptions(client: Client): void {
    if (!client?.connected) return
    for (const sid of knownSessionIdsRef.current) {
      if (!sid) continue
      subscribeStatusTopic(client, sid)
    }
  }

  function ensureSessionStream(client: Client, sid: string) {
    if (!sid || streamSubsRef.current.has(sid)) return
    const topic = `/topic/sessions/${sid}/stream`
    console.debug('[sub] stream subscribe（当前会话常驻）', { sid, topic })
    streamSubsRef.current.set(sid, registry.subscribeStream(client, topic, (evt) => acceptStreamEvent(evt, topic)))
  }

  // ---- STOMP client 单例（mount 一次创建；⚠️ sessionId **真实切换**时由下方 effect deactivate→activate
//   重建连接以清掉 broker 侧旧 topic 订阅 —— client 对象复用，不重新 createSocketClient）----
  useEffect(() => {
    // STOMP 断线/关闭时清空订阅登记（断线后所有 STOMP subscription 随连接失效；map 残留会让
    //   onConnect 重连时的 ensureSessionStream/subscribeStatusTopic/subscribeSessionLevel 等幂等
    //   判断误判「已订阅」→ 永不重订 → 该会话 chunk/complete 事件永久丢失（打字机卡死 / resume
    //   会话无打字机 / 无法停止）。@stomp/stompjs 断线只重连连接、不自动重订阅，必须由 onConnect 重建。）
    const clearSubscriptions = () => {
      // [订阅兜底 A] 快照「仍应持续接收」的 stream 会话（重连后补订；后台/子代理/cron 代跑的轮次
      //   不在 activeStreams、又可能不是当前会话，仅靠 onConnect 的现有路径会漏订 → 该轮帧永久丢）。
      const stillRelevant = (sid: string) =>
        sid === sessionIdRef.current
        || !!activeStreamsRef.current[sid]
        || knownSessionIdsRef.current.includes(sid)
      resubscribeStreamSidsRef.current = new Set(
        [...streamSubsRef.current.keys()].filter(stillRelevant),
      )
      // [统一订阅注册器] 连接已失效 → 先清空登记表（逐条 unsubscribe 会因断连抛错，内部已 try/catch）
      registry.disposeAll()
      sessionScopedSubsRef.current = []
      sessionLevelSubsRef.current.clear()
      streamSubsRef.current.clear()
      watchSubsRef.current.clear() // [会话状态同步] 断线后订阅随连接失效，map 须清空以便重订
      permSubsRef.current.clear()
      permissionResolvedSubs.clear()
      bridgeDismissSubs.clear()
      permissionDeliverySubs.clear()
      teamSubsRef.current = null
      teamLeadSubsRef.current = null
      statusSubsRef.current.clear()
    }
    const client = createSocketClient()
    // 首挂载：本 hook 的第一个 sessionId 记为基线（只有后续真实切换才触发连接重建）
    lastSessionSidRef.current = sessionIdRef.current
    client.onDisconnect = () => { setConnection('disconnected'); clearSubscriptions() }
    client.onWebSocketClose = () => {
      // [打字机节流] 断连前 flush 缓冲（把已收到但仍在窗口内的增量渲染, 减少断连视觉缺口）
      flushStreamAppends()
      // [断连恢复] 置断连标志（不在此复位,等重连后第一个 complete 触发重拉才复位 —— 见 isComplete 分支）。
      wasDisconnectedRef.current = true
      setConnection('disconnected')
      clearSubscriptions()
    }
    client.onConnect = () => {
      setConnection('connected')
      // 连接可用（含重连）→ 通知组件级订阅者（如终端面板：断线后订阅随连接失效，需重订）
      notifySocketConnect()
      // 当前会话 scoped 订阅（用 ref 读最新 sessionId）
      const sid = sessionIdRef.current
      if (sid) {
        // [会话状态同步] 重连后同样补拉当前会话的 pending（断线期间到达的请求不会重放）
        replayPendingPermissions(sid)
        sessionScopedSubsRef.current = subscribeCurrentSessionScoped(client, sid)
        // [订阅兜底 A] 重连/切会话重建后补回「非当前会话」的 lead 团队订阅（原实现只在
        //   leadSessionId 变化时建立，连接重建后 map 已清空 → 不补则团队面板停更）。
        const leadSid = useTeamStore.getState().leadSessionId
        if (leadSid && leadSid !== sid) {
          const teamSubs = subscribeTeamTopics(client, leadSid, registry)
          teamLeadSubsRef.current = { status: teamSubs.status, messages: teamSubs.messages }
        }
        // 会话级常驻订阅（token-warning / queue）
        subscribeSessionLevel(client, sid)
        // C1 · 当前会话常驻订阅权限 topics（leader 会话 idle 时 worker 发权限请求也能收到）
        if (!permSubsRef.current.has(sid)) permSubsRef.current.set(sid, subscribePermTopics(client, sid, registry))
        // 常驻订阅会话 status topic（session.title/session.status）
        subscribeStatusTopic(client, sid)
        // cron/Ask 实时流：当前会话 stream topic 常驻订阅（后端主动推流也能收到）
        ensureSessionStream(client, sid)
      }
      // 多会话订阅：对每个活跃会话订阅 stream + 权限 topics（动态增删 · 见 syncAllStreams）
      syncAllStreams(client)
      // 用「已知会话名单」建 status/permission 订阅 + 重建运行态（名单可能刚被 active-today 刷新）。
      const applyKnownSubscriptions = () => {
        // [会话状态同步] 为已知会话补订 permission-requests（实时黄点）
        syncKnownPermSubscriptions(client)
        // [多会话运行点] 已知会话的 status topic 全部补订（非当前会话的起轮/收口事件才有人收）
        syncKnownStatusSubscriptions(client)
        // [多会话运行点] 一次性重建**全部**已知会话的服务端运行态（F5/重启后侧栏点的唯一补齐途径）。
        //   ⛔ 不做成轮询（实时翻转走 status 事件）。
        const known = knownSessionIdsRef.current.filter(Boolean)
        knownIdsSnapRef.current = new Set(known)
        void rebuildKnownRunning(known)
      }
      // [active-today · 重启主动补齐 2026-11-29] 用户要求「每次重启主动做一次」：
      //   连接建立/重连成功（后端重启 → WS 必断 → 重连；切会话重建；首开）**立即**拉一次名单，
      //   拉取完成后再建 known 订阅 —— 不等 30s 定时器。失败/超时 → 沿用当前名单继续订阅
      //   （⛔ 不因一次请求失败一个都不订）。连续 onConnect 用代次丢弃过期响应。
      const fetchFn = fetchActiveTodayRef.current
      if (!fetchFn) {
        applyKnownSubscriptions()
      } else {
        const seq = ++knownSessionsSyncSeqRef.current
        void (async () => {
          let fresh: string[] | null = null
          try { fresh = await fetchFn() } catch { fresh = null }
          if (seq !== knownSessionsSyncSeqRef.current) return   // 过期响应丢弃
          if (fresh) {
            // 当前会话无条件并入（哪怕今天没消息）—— 它自己的 status/permission 订阅不能丢
            const cur = sessionIdRef.current
            knownSessionIdsRef.current = Array.from(new Set([...(cur ? [cur] : []), ...fresh]))
          }
          applyKnownSubscriptions()
        })()
      }
      // [订阅兜底 A] 重建断连/切会话前仍在接收的会话 stream + 会话级常驻订阅（幂等）
      for (const sid of resubscribeStreamSidsRef.current) {
        ensureSessionStream(client, sid)
        subscribeSessionLevel(client, sid)
      }
      resubscribeStreamSidsRef.current.clear()
      // 后台任务 SDK 事件通道（/topic/tasks）：drain 出站为 JSON 数组；tool_use_summary 为单对象
      registry.subscribe(client, TASKS_TOPIC, (msg) => {
        const raw = JSON.parse(msg.body)
        const events: TaskEvent[] = Array.isArray(raw) ? raw : [raw]
        events.forEach(handleTaskEvent)
      })
      // [OBS2 · 断线即补，不必等 complete] 连接建立（含重连成功）→ 按当前会话主动重拉一次尾页。
      //   WHY：此前唯一的补偿只挂在「收到 message.complete」上（见下方 isComplete 分支的
      //   wasDisconnectedRef 判断），而 complete 本身也走这条刚断过的通道 —— 通道死了（半开连接 /
      //   帧推给零订阅者静默丢弃）就永不补偿：2026-09-17 事故里前端整屏不更新、状态栏却仍显示绿色
      //   「已连接」，直到本轮结束按 F5 才看到完整内容。挂到 onConnect 后，重连成功即补齐断档，
      //   不再依赖「complete 恰好到达」这个前提。
      //   ⛔ 位置：放在所有订阅之后 —— 先订阅再回填补齐，避免「重拉完成 → 订阅就绪」之间的窗口丢帧。
      //   ⛔ 复用既有重载入口 onReconnectReload（→ App.handleReconnectReload → loadTailWindow →
      //   GET /messages/page 尾页），不新写一套。该入口直连 HTTP，**不经过** App.tsx 里
      //   「messages 缓存非空即不重拉」那一处（那处只在切换 activeSessionId 的 effect 内判缓存），
      //   故重连触发的这次天然穿透缓存，无需改动 App.tsx。
      if (sid) onReconnectReloadRef.current?.(sid)
    }
    client.activate()
    clientRef.current = client
    setConnection('connecting')
    return () => {
      // [打字机节流] 卸载前 flush 缓冲（把窗口内已收增量渲染; 残余帧句柄由 flush 内 cancel 清理）
      flushStreamAppends()
      // client 单例 unmount 时清理（会话级 scoped 订阅 + 按 sid 常驻订阅）
      for (const sub of sessionScopedSubsRef.current) sub.unsubscribe()
      sessionScopedSubsRef.current = []
      for (const sub of sessionLevelSubsRef.current.values()) { sub.token.unsubscribe(); sub.queue.unsubscribe(); sub.compact.unsubscribe(); sub.files.unsubscribe(); sub.artifact.unsubscribe() }
      sessionLevelSubsRef.current.clear()
      streamSubsRef.current.clear()
      permSubsRef.current.clear()
      for (const sub of permissionResolvedSubs.values()) sub.unsubscribe()
      permissionResolvedSubs.clear()
      for (const sub of bridgeDismissSubs.values()) sub.unsubscribe()
      bridgeDismissSubs.clear()
      for (const sub of permissionDeliverySubs.values()) sub.unsubscribe()
      permissionDeliverySubs.clear()
      teamSubsRef.current = null
      teamLeadSubsRef.current = null
      for (const sub of statusSubsRef.current.values()) sub.unsubscribe()
      statusSubsRef.current.clear()
      // [统一订阅注册器] 兜住上面未逐一退订的订阅（/topic/tasks、goal、watch 名单）
      registry.disposeAll()
      // [多会话隔离] 压缩进度表（ui+累加器）/ 渐隐定时器随 hook 卸载整体释放（每会话一份 → 逐个清）
      for (const t of compactDoneTimersRef.current.values()) clearTimeout(t)
      compactDoneTimersRef.current.clear()
      compactTableRef.current = EMPTY_COMPACT_TABLE
      void client.deactivate()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  // 子代理历史按会话分区（localStorage 持久化 · 切会话恢复对应历史）+ 当前会话 scoped 订阅切换。
  //
  // [订阅兜底 A · 2026-11-29] **真实会话切换**时重建 STOMP 连接（deactivate → activate）：
  //   broker 侧随连接丢弃旧 sid 的全部 topic 订阅 —— 这是「订阅只增不减」（实测单连接 578 个
  //   topic）的根治手段。重连后 onConnect 按最新 sessionId 全量重订（scoped / stream / perm /
  //   status / known）+ 尾页重拉 + pending 补拉，行为与断线重连同一条路径，不新增一套逻辑。
  //   首次赋值（null → sid）与首挂载不走重建：此时本就只有当前会话的订阅，直接沿用原订阅路径。
  useEffect(() => {
    useSubagentStore.getState().setSession(sessionId)
    if (!sessionId) return
    const client = clientRef.current
    const prev = lastSessionSidRef.current
    lastSessionSidRef.current = sessionId
    if (!client) return
    if (prev !== null && prev !== sessionId) {
      // 串行链：快速连切时上一轮 deactivate/activate 未完成也不再并发启动
      reconnectChainRef.current = reconnectChainRef.current.then(async () => {
        try {
          // 快照仍应持续接收的 stream 会话（deactivate 触发的 onDisconnect 也会再算一次，二者合并）
          for (const sid of streamSubsRef.current.keys()) {
            if (sid === sessionId || !!activeStreamsRef.current[sid] || knownSessionIdsRef.current.includes(sid)) {
              resubscribeStreamSidsRef.current.add(sid)
            }
          }
          registry.disposeAll()
          if (typeof client.deactivate === 'function' && typeof client.activate === 'function') {
            await client.deactivate()
            await client.activate()
          }
        } catch (e) {
          console.warn('[sub] 切会话重建连接失败，沿用现有连接', e)
        }
      })
      return
    }
    if (!client.connected) return
    // 切换 scoped 订阅：先退订旧会话的 team/todo/token/queue/skill，再订阅新会话
    unsubscribeCurrentSessionScoped()
    sessionScopedSubsRef.current = subscribeCurrentSessionScoped(client, sessionId)
    // 会话级常驻订阅（queue/token/compact/files）· 幂等（已订则跳过）
    subscribeSessionLevel(client, sessionId)
    // C1 · 新会话常驻订阅权限 topics
    if (!permSubsRef.current.has(sessionId)) {
      permSubsRef.current.set(sessionId, subscribePermTopics(client, sessionId, registry))
    }
    // 常驻订阅会话 status topic
    subscribeStatusTopic(client, sessionId)
    // cron/Ask 实时流：新会话 stream topic 常驻订阅
    ensureSessionStream(client, sessionId)
    // [2026-10-22 切回补拉] 该会话**仍在运行**（切走期间事件可能因订阅/断线缺口丢失）→
    //   立即按 REST 重拉尾页，切回即可见最新内容（等价 F5，但不重载页面）。
    //   ⛔ 只重拉 messages（onReconnectReload → loadTailWindow）；不触碰权限队列/弹窗状态。
    if (activeStreamsRef.current[sessionId]) {
      onReconnectReloadRef.current?.(sessionId)
    }
    // [会话状态同步 · dsh host replay 等价物] 切回会话时补拉未回答的 pending 权限/提问：
    //   请求若在该会话「不在订阅集合」期间到达，事件已丢、后端仍在等 → 只有状态接口能找回。
    //   该会话没有 pending → 列表为空、无任何变化（对齐「没有 ask 时也自动变化」的语义）。
    replayPendingPermissions(sessionId)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sessionId])

  // [会话状态同步] 会话列表变化 → 为新增会话补订 permission-requests（幂等；已订阅会话跳过）
  useEffect(() => {
    const client = clientRef.current
    if (client?.connected) {
      syncKnownPermSubscriptions(client)
      // [多会话运行点] 新进列表的会话也要订 status topic（幂等）
      syncKnownStatusSubscriptions(client)
    }
    // [多会话运行点] 只对**本次新增**的 sid 重查运行态（差集守卫；全量重查 = 每 5s × N 个 GET）
    const cur = (knownSessionIds ?? []).filter(Boolean)
    const prevSnap = knownIdsSnapRef.current
    knownIdsSnapRef.current = new Set(cur)
    if (prevSnap) {
      const added = cur.filter((sid) => !prevSnap.has(sid))
      if (added.length > 0) void rebuildKnownRunning(added)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [knownSessionIds])

  // activeStreams 变化（新会话发送登记 / 会话 complete 移除）→ 动态增删 stream + 权限订阅
  useEffect(() => {
    const client = clientRef.current
    if (!client?.connected) return
    syncAllStreams(client)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeStreams])

  /**
   * [perm-backstop 2026-11-05] 当前会话的权限/提问补拉兜底（对齐 goal 目标轮询的 F1 双通道）。
   *
   * <p><b>病情（用户实测）</b>：两个会话同时触发 AskUserQuestion —— 另一个会话（后台）能看到
   * 侧栏黄点，而<b>当前会话自己的提问卡片一直不出现</b>，卡住二十多分钟；等另一个会话答完、
   * 切走再切回来，卡片才冒出来。切回来才出现 = 它是由切会话的 REST 补拉
   * （{@link replayPendingPermissions}）捞回来的 ⇒ <b>实时 STOMP 事件在到达前就丢了</b>。
   *
   * <p><b>为什么不能只靠实时推送</b>：权限请求是<b>一次性推送</b>，订阅未建立 / 被误摘 /
   * 半开连接都会静默丢弃，而后端仍在无限等待（{@code future.get()} 无超时是设计）。
   * 后端已经保留了「仍在等待用户」的快照（{@code WebSocketPermissionPrompter.pendingBySession}
   * + {@code GET /sessions/{sid}/state}），只是此前只在「切会话 / 重连」两个时点消费。
   *
   * <p><b>为什么只在「本会话在跑 且 本地没有它的待处理项」时轮询</b>：
   * <ul>
   *   <li>AskUserQuestion 会阻塞当前 turn ⇒ 该场景必然 {@code running}；</li>
   *   <li>本地已有该项 ⇒ 卡片已在显示，再拉只会重复（{@link replayPendingPermissions} 自身按
   *       requestId 去重，是幂等的）；</li>
   *   <li>不在跑 / 无需回答的绝大多数时间是<b>零额外请求</b>（与会话数无关，只打当前会话）。</li>
   * </ul>
   *
   * <p>间隔 8 秒：比 goal 的 10 秒略快 —— 卡片不出现时用户面对的是「整个对话卡死」，
   * 体感权重高于目标条的状态刷新。
   */
  const currentPermCount = useChatStore(
    (s) => s.permissionQueue.filter((r) => r.sessionId === sessionId).length,
  )
  const currentRunning = !!sessionId && !!activeStreams[sessionId]
  useEffect(() => {
    if (!sessionId || !currentRunning || currentPermCount > 0) return
    let cancelled = false
    const pull = () => { if (!cancelled) replayPendingPermissions(sessionId) }
    pull()   // 进入该状态的瞬间先拉一次（不必等满一个周期）
    const timer = window.setInterval(pull, 8_000)
    return () => { cancelled = true; window.clearInterval(timer) }
  }, [sessionId, currentRunning, currentPermCount])

  /** 动态增删活跃会话的 stream + 权限订阅（onConnect 首次 + activeStreams 变化时）：
   *  切走会话不取消订阅，原会话事件持续接收直到 complete → 多会话并行状态准确。
   *  会话级单 topic：stream topic = /topic/sessions/{sid}/stream 恒定，无 per-message 轮换；
   *  按 activeStreams 集合增删会话级订阅（有活跃消息流才订阅，complete 后由 App 移除登记→退订）。 */
  function syncAllStreams(client: Client) {
    if (!client.connected) return
    const active = activeStreamsRef.current
    // 新增：活跃会话尚未订阅 → 订阅会话级 stream + 权限 + 会话级常驻（queue/token）topics
    for (const sid of Object.keys(active)) {
      if (!streamSubsRef.current.has(sid)) {
        const topic = `/topic/sessions/${sid}/stream`
        // TEMP 诊断：确认会话级单 topic 订阅建立（sid 对应 B 会话应出现）
        console.debug('[sub] stream subscribe', { sid, topic })
        streamSubsRef.current.set(sid, registry.subscribeStream(client, topic, (evt) => acceptStreamEvent(evt, topic)))
      }
      if (!permSubsRef.current.has(sid)) {
        console.debug('[sub] perm subscribe', { sid })
        permSubsRef.current.set(sid, subscribePermTopics(client, sid, registry))
      }
      // 会话级常驻订阅（queue.drained 排队消费 / token-warning 压缩警告）· 按 sid 常驻，切走不退订
      subscribeSessionLevel(client, sid)
    }
    // 移除：这里刻意「什么都不做」—— stream 订阅一旦建立就常驻，只在断连（clearSubscriptions）
    //   与 unmount 时统一清空。
    //   WHY：activeStreams 只登记本页 sendMessage / queue.drained 发起的轮次，后台 / 子代理 / cron
    //   代跑的轮次从不登记 ⇒ 一旦按「不在活跃流里」退订，就必然把这类会话误判成非活跃 ⇒
    //   simple broker 不持久、不重放，订阅一摘，该轮所有 chunk / complete 帧永久丢失 ⇒
    //   之后没有任何路径重订（ensureSessionStream 只在切到它 / 重连时跑）⇒ 只能 F5 才看到内容。
    //   订阅本身极廉价（每会话一条 SUBSCRIBE），不值得用一个会误判的判据去省。
    for (const [sid, subs] of permSubsRef.current) {
      // ⚠️ 判据必须用 ref（与上面 stream 循环同款）：本函数被 onConnect（[] 依赖，闭包永久冻结在
      //   首次渲染）和 activeStreams effect 两处调用，闭包里的 `sessionId` 可能是过期值 ⇒
      //   会误判「当前会话不是当前会话」→ 把当前会话的权限订阅摘掉 ⇒
      //   此后该会话的 AskUserQuestion 实时事件全部丢失（只有切走再切回的 REST 补拉才能找回）。
      if (!active[sid] && sid !== sessionIdRef.current) {
        subs.message.unsubscribe(); subs.bridge.unsubscribe(); subs.channel.unsubscribe()
        permSubsRef.current.delete(sid)
        bridgeDismissSubs.get(sid)?.unsubscribe()
        bridgeDismissSubs.delete(sid)
      }
    }
  }

  // leadSessionId 变化（创建/解散/会话切换）→ 动态重订「团队实际会话」teams topics；
  //   当前会话常驻订阅（teamSubsRef）不受影响（创建团队后当前会话立即收 created）。
  //   断线重连由 onConnect 兜底（重建当前会话订阅 + lead 订阅）。
  useEffect(() => {
    const client = clientRef.current
    teamLeadSubsRef.current?.status.unsubscribe()
    teamLeadSubsRef.current?.messages.unsubscribe()
    teamLeadSubsRef.current = null
    if (!client?.connected || !leadSessionId) return
    // leadSessionId 已由当前会话常驻订阅覆盖 → 仅当指向其他会话才额外订阅
    const subs = subscribeTeamTopics(client, leadSessionId, registry)
    teamLeadSubsRef.current = { status: subs.status, messages: subs.messages }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [leadSessionId])

  /** 常驻订阅会话 status topic（/topic/sessions/{sid}/status）· 复用 dispatchEvent 分发（session.title/status）。
   *   对齐 SessionTitleEvent.java 注释约定「前端两条 topic 都应监听」——stream topic 随 activeStreams 取消，
   *   complete 后 maybeGenerateTitle 才推 title，必须由常驻 status 订阅接住。 */
  function subscribeStatusTopic(client: Client, sid: string) {
    if (statusSubsRef.current.has(sid)) return
    const topic = `/topic/sessions/${sid}/status`
    console.debug('[status-topic] subscribe', { sid, topic })
    statusSubsRef.current.set(sid, registry.subscribe(client, topic, (msg) => {
      try {
        const evt = JSON.parse(msg.body) as StreamEvent
        dispatchEvent(evt, topic)
      } catch { /* 非法载荷忽略 */ }
    }))
  }

  /** /topic/tasks 事件：task_started/task_progress/task_notification → 本地通知；其余暂不映射 */
  function handleTaskEvent(evt: TaskEvent) {
    // 后端 d973edad 新增顶层 type='task.notification'（结构化终态直推 · 含空闲路径）：
    //   更新任务状态活动历史；按会话过滤（契约 §二）
    if (evt.type === 'task.notification') {
      // wire 键 = task_id（后端 TaskNotificationEvent @JsonProperty("task_id")，非 camelCase taskId）——
      //   旧实现读 evt.taskId 恒 undefined → taskId=null → addActivity 永不执行 → 子代理后台任务终态
      //   丢失、卡片「运行中」虚高（2026-09-05 修复，配合 types.ts TaskNotificationWireEvent.task_id）。
      const taskId = evt.task_id ?? evt.userMessageId ?? null
      if (taskId) {
        useSubagentStore.getState().addActivity(taskId, {
          type: evt.status === 'failed' ? 'failed' : evt.status === 'stopped' ? 'stopped' : 'done',
          text: evt.summary ?? '…',
          ts: Date.now(),
        }, evt.sessionId ?? sessionIdRef.current ?? undefined)
      }
      // [2026-11-04 用户裁定] 不再弹「任务完成/失败/已停止」toast（终态太频繁、打断操作）；
      //   终态仍写活动历史，去右栏「运行」tab 查看。
      return
    }
    // [toolsum-display] tool_use_summary 实时事件 → 会话消息流内插一行摘要（DB 落库后 F5/complete 重拉亦可见；
    //   id 幂等防与重拉双通道重复）。flow 归属：优先当前活跃 stream 的 userMessageId，兜底末条消息。
    if (evt.type === 'tool_use_summary') {
      const sid = evt.session_id ?? sessionIdRef.current ?? undefined
      const st = useChatStore.getState()
      let flowId: string | undefined
      const blocks = sid ? st.streams[sid] : undefined
      const lastBlk = blocks && blocks.length ? blocks[blocks.length - 1] : undefined
      if (lastBlk?.userMessageId) flowId = lastBlk.userMessageId
      if (!flowId && sid) {
        const msgs = st.messages[sid] ?? []
        flowId = msgs.length ? (msgs[msgs.length - 1].userMessageId ?? undefined) : undefined
      }
      if (sid && evt.summary && evt.uuid) {
        useChatStore.getState().addToolUseSummary(sid, { id: evt.uuid, content: evt.summary, userMessageId: flowId })
      }
      return
    }
    if (evt.type !== 'system') return
    // [P2-15] Stop hook 摘要（元数据型）→ 会话消息流内插独立摘要行 · 与 tool_use_summary 同款
    //   （后端 LlmAgentLoop.emitStopHookSummarySdkMessage 出站；不落库 → F5 后不再有该行）。
    //   flow 归属同 tool_use_summary：优先当前活跃 stream 的 userMessageId，兜底末条消息。
    if (evt.subtype === 'stop_hook_summary') {
      const sid = evt.session_id ?? sessionIdRef.current ?? undefined
      const st = useChatStore.getState()
      let flowId: string | undefined
      const blocks = sid ? st.streams[sid] : undefined
      const lastBlk = blocks && blocks.length ? blocks[blocks.length - 1] : undefined
      if (lastBlk?.userMessageId) flowId = lastBlk.userMessageId
      if (!flowId && sid) {
        const msgs = st.messages[sid] ?? []
        flowId = msgs.length ? (msgs[msgs.length - 1].userMessageId ?? undefined) : undefined
      }
      if (sid && evt.uuid) {
        useChatStore.getState().addStopHookSummary(sid, {
          id: evt.uuid,
          payload: {
            hookCount: evt.hook_count ?? 0,
            hookLabel: evt.hook_label ?? null,
            hookErrors: evt.hook_errors ?? [],
            preventedContinuation: evt.prevented_continuation === true,
            stopReason: evt.stop_reason ?? null,
          },
          userMessageId: flowId,
        })
      }
      return
    }
    switch (evt.subtype) {
      // asyncRewake exit 2 的用户侧摘要（对齐 CC rewakeSummary）→ 非阻塞 toast；
      //   模型侧 system-reminder 仍由后端 NotificationQueue 独立投递。
      case 'async_wake_summary': {
        const summary = typeof evt.summary === 'string' && evt.summary
          ? evt.summary
          : 'Stop hook feedback'
        if (showToast) showToast(`Hook：${summary}`, 'info')
        break
      }
      case 'task_started': {
        const taskId = evt.task_id ?? evt.uuid ?? null
        const detail = evt.description ?? evt.task_type
        // [1a 类型过滤] 只登记真子代理身份（local_agent/in_process_teammate/remote_agent）——
        //   local_bash 等非子代理后台任务不进「子代理运行状况」面板（联调确认 bash 不该出现在该 tab；
        //   与决策 A 后端补发终态事件配套，bash 完成/滞留不再污染子代理面板）。
        const isSubagentType = evt.task_type === 'local_agent'
          || evt.task_type === 'in_process_teammate'
          || evt.task_type === 'remote_agent'
        // SUB-10：登记子代理身份（tool_use_id 为主 join key，消息侧用 toolCallId 查）；
        //   仅在有真实 taskId/toolUseId 时入表，避免 'unknown' 撞键污染
        if (isSubagentType && (evt.description || evt.task_type) && (taskId || evt.tool_use_id)) {
          useSubagentStore.getState().register(evt.tool_use_id ?? null, taskId ?? 'no-id', evt.description ?? evt.task_type ?? '子代理', evt.task_type, evt.session_id ?? sessionIdRef.current ?? undefined)
        }
        // 子代理启动 → 居中 toast（对齐「打开会话」提示 · 非贴左横幅）；状态仍进任务 tab 卡片
        if (showToast && detail && isSubagentType) showToast(`子代理启动：${detail}`, 'info')
        break
      }
      case 'task_progress': {
        // 写入子代理活动历史（任务 tab 点开时间线可见）；不弹 toast（避免刷屏）
        const taskId = evt.task_id ?? evt.uuid ?? null
        if (taskId) {
          const sid = evt.session_id ?? sessionIdRef.current ?? undefined
          useSubagentStore.getState().addActivity(taskId, { type: 'progress', text: evt.summary ?? '…', toolName: evt.last_tool_name, ts: Date.now() }, sid)
          // [D2/D3] 进度 usage（tokens/调用次数/耗时 · 后端 AgentProgressTracker 逐消息累计）→ 卡片统计行实时
          //   [R3-4] onlyIfRunning：终态后到达的进度（乱序/补投）不得覆盖终态权威值
          const usage = taskUsageOf(evt.usage)
          if (usage) useSubagentStore.getState().setUsage(taskId, usage, sid, { onlyIfRunning: true })
        }
        break
      }
      case 'task_notification': {
        const taskId = evt.task_id ?? evt.uuid ?? null
        // 终态写入活动历史（保留卡片供查看，不 forget）
        if (taskId) {
          const sid = evt.session_id ?? sessionIdRef.current ?? undefined
          useSubagentStore.getState().addActivity(taskId, {
            type: evt.status === 'failed' ? 'failed' : evt.status === 'stopped' ? 'stopped' : 'done',
            text: evt.summary ?? evt.output_file ?? '…',
            ts: Date.now(),
          }, sid)
          // [D2/D3] 终态 usage → 卡片/弹窗展示「已消耗」（失败/中止同样显示）
          const usage = taskUsageOf(evt.usage)
          if (usage) useSubagentStore.getState().setUsage(taskId, usage, sid)
        }
        // [2026-11-04 用户裁定] 不再弹「任务完成/失败/已停止」toast —— 异步任务终态太频繁，
        //   每次都打断当前操作。终态仍写活动历史（上方 addActivity + setUsage），
        //   要查看去右栏「运行」tab 的卡片，不再主动打扰。
        break
      }
      // session_state_changed 暂不映射通知
    }
  }

  // ─────────────────────── [2026-10-22 流事件 seq 缺口修复 · 对齐 dsh] ───────────────────────
  /** sessionId → 已处理的最大事件 seq（0 = 尚未见到） */
  const lastSeqRef = useRef<Map<string, number>>(new Map())
  /** 缺口修复期间到达的事件（按到达顺序缓冲，修复完成后按 seq 拼接） */
  const liveBufferRef = useRef<Array<{ evt: StreamEvent; topic?: string }>>([])
  /** 修复进行中：新事件一律进缓冲，避免与重拉的历史交错（dsh stitching 同义） */
  const stitchingRef = useRef(false)
  /** sessionId → 本轮是否已收到 message.complete（idle 到达时据此决定是否需要兜底对账） */
  const turnSawCompleteRef = useRef<Map<string, boolean>>(new Map())

  /**
   * 流事件入口（stream topic 回调）· 对齐 dsh `acceptLiveEvent`（session.ts:679-733）：
   * - 无 seq（旧后端/非会话事件）→ 直接处理，不参与缺口检测
   * - 修复进行中 → 缓冲
   * - 同一 seq（seq === 已见）→ 真重复帧，丢弃
   * - seq 回退（seq < 已见）→ 计数器归零（后端进程重启 / JVM 静态表清零）⇒ 重置游标并照常派发
   * - seq 缺口（> 已见 + 1）→ 缓冲 + 触发 repair（重拉尾页），⛔ 绝不带洞追加
   * - 连续 → 正常分派并推进已见最大
   */
  function acceptStreamEvent(evt: StreamEvent, topic?: string): void {
    const sid = resolveEventSid(evt, topic, sessionIdRef.current)
    const seq = typeof evt.seq === 'number' ? evt.seq : 0
    if (!sid || !seq) {
      dispatchEvent(evt, topic)
      return
    }
    if (stitchingRef.current) {
      liveBufferRef.current.push({ evt, topic })
      return
    }
    const last = lastSeqRef.current.get(sid) ?? 0
    if (seq === last) {
      return  // 同一 seq 已派发过 → 真重复帧
    }
    if (seq < last) {
      // seq 回退 = 计数器归零（后端进程重启 / JVM 静态计数器表清零）。lastSeqRef 是 hook 内存 Map，
      //   切会话 / 重连都不重置；若重启后前端漏看 seq=1，首个可见帧 seq=k（k ∈ [1,last]）就会被当成
      //   「重复帧」静默丢弃 ⇒ 整轮 chunk / tool / complete 全吞，只能 F5。
      //   原判据 `(seq === 1 && last > 1) || last - seq > 100` 只覆盖了 seq=1 与大跨度：
      //   中间那一段（last-seq ∈ [1,100] 且 seq ≠ 1）会被静默丢弃，这是 bug。
      //   STOMP 不重传 ⇒ 这帧几乎必然是新内容，丢弃反而让本轮彻底失明 → 重置游标并照常派发本帧。
      console.warn('[stream] seq 回退，重置游标', sid, seq, last)
      lastSeqRef.current.set(sid, seq - 1)
    }
    if (seq > (lastSeqRef.current.get(sid) ?? 0) + 1) {
      liveBufferRef.current.push({ evt, topic })
      void repairStreamGap(sid)
      return
    }
    lastSeqRef.current.set(sid, seq)
    dispatchEvent(evt, topic)
  }

  /**
   * 缺口修复（resync-lite）· 对齐 dsh `repairGap`：重拉尾页（onReconnectReload）→
   * 把缓冲事件按 seq 拼回去。UI 不闪 loading；期间新事件继续进缓冲。
   *
   * <p>⚠️ <b>[gap-repair-deadlock 2026-11-05] 必须带硬超时</b>：修复期间的每一帧都会在
   * {@link acceptStreamEvent} 顶部被放进 {@code liveBufferRef} 并 <b>return</b>（不派发）；
   * 而 {@code stitchingRef} 只在下面 {@code finally} 里复位。<b>若那一次重拉永不返回</b>
   * （{@code api()} 用裸 fetch，<b>不带 AbortSignal / 超时</b>；连接半开、后端卡住都会挂住），
   * {@code finally} 永不执行 ⇒ {@code stitchingRef} 恒为 true ⇒ <b>之后所有帧（含 complete）
   * 全部只进缓冲、永不派发</b> ⇒ 界面彻底静止，只能靠切会话（走 {@code loadTailWindow}
   * 整表替换、不经过本通道）才「突然全出现」——
   * 这正是「明明跑完了却卡在渲染，切换会话才继续」的一个精确成因。
   *
   * <p>⇒ 用 {@link #STREAM_GAP_REPAIR_TIMEOUT_MS} 兜住 await：超时即按修复失败处理，
   * 照常把缓冲里的事件派发出去（宁可少一次对账，也不能让实时通道永久停摆）。
   */
  async function repairStreamGap(sid: string): Promise<void> {
    if (stitchingRef.current) return
    stitchingRef.current = true
    let timer: number | null = null
    try {
      await Promise.race([
        Promise.resolve(onReconnectReloadRef.current?.(sid)),
        new Promise<void>((resolve) => {
          timer = window.setTimeout(() => {
            logGapRepairTimeout(sid)
            resolve()
          }, STREAM_GAP_REPAIR_TIMEOUT_MS)
        }),
      ])
    } catch {
      // 静默：下次事件/重连会再次触发修复（不 toast 打扰）
    } finally {
      if (timer !== null) window.clearTimeout(timer)
      stitchingRef.current = false
      const buf = liveBufferRef.current
      liveBufferRef.current = []
      buf.sort((a, b) => (a.evt.seq ?? 0) - (b.evt.seq ?? 0))
      for (const it of buf) {
        // ⚠️ 缓冲是全局的：修复某个会话时，其它会话到达的帧也会在缓冲里 —— 序号必须按
        //    **帧自身归属** 的会话推进，不能一律记到本次修复的 sid（否则污染别会话的窗口）。
        const itemSid = resolveEventSid(it.evt, it.topic, sid)
        const s = it.evt.seq ?? 0
        if (s > 0) {
          if (s <= (lastSeqRef.current.get(itemSid) ?? 0)) continue
          lastSeqRef.current.set(itemSid, s)
        }
        dispatchEvent(it.evt, it.topic)
      }
    }
  }

  function dispatchEvent(evt: StreamEvent, topic?: string) {
    const st = useChatStore.getState()
    // [OBS2 · 入站帧留痕] 在分派入口统一计数（所有 type 都过这里）→ frontLog 心跳 note 里带上，
    //   把「心跳在跳但 framesIn 不涨」与「帧在涨却没渲染」两种病因在日志里分开。
    noteInboundFrame(evt.type)
    // TEMP 诊断（多会话联调）：事件流全量 + tool_call 块 id 匹配检查
    console.debug('[stream]', evt.type, { sessionId: evt.sessionId ?? sessionId, assistantMessageId: (evt as { assistantMessageId?: string }).assistantMessageId })
    // 多会话分发：归属会话 = **投递 topic**（其 sid 是权威）→ 载荷 sessionId → 当前会话兜底。
    //   [2026-10-23] 原顺序（载荷优先、缺失回落当前会话）会把缺 sessionId 的帧写进当前会话。
    const sid = resolveEventSid(evt, topic, sessionId)
    // [peer-failure] 跨会话投递失败/被拒的**即时提示**（旁路事件，不带 seq ⇒ 上面的闸门已直接派发到这里）。
    //   权威来源是后端落库的 meta 行（同 id = peer-failure-<messageId>）⇒ 这里合成同形行插列表尾，
    //   刷新后 GET /messages 用同 id 收敛，不会出现第二行。⛔ 不生成用户轮 / 不切会话 / 不拉历史。
    if (evt.type === 'peer.message.failed' || evt.type === 'peer.message.rejected') {
      const row = peerFailureRowFromEvent(evt as unknown as Record<string, unknown>, sid)
      if (row) st.insertServerMessages(sid, [row])
      return
    }
    if (isPushedUser(evt)) {
      // P0 排队消息气泡：message.user 按事件携带的 isMeta 分流（不再一刀切硬编码占位）——
      //   isMeta=false（普通用户消息，含 busy-queued 排队插队注入）→ 渲染正式 user 气泡（进消息列表，id 判重）；
      //   isMeta=true/缺省（cron/Ask 后台落库）→ 隐藏占位保 flow 顺序（group 渲染跳过不显示）。
      //   正常发送乐观插入 id=resp.userMessageId=后端 uuid → 与推送同 id 被 appendMetaUser 幂等拦截，无双泡。
      if (evt.id) st.appendMetaUser(sid, evt.id, evt.content ?? null, evt.isMeta !== false)
    } else if (isChunk(evt)) {
      // [retry-ok-clear] 收到本轮 chunk = 这次尝试已经拿到上游内容 ⇒ 重试成功，横幅立即消失
      //   （对齐 CC：重试成功即消失）。原实现只在 message.complete 清 → 重试成功后整轮（可达数分钟）
      //   仍挂着「正在重试 第 N/10 次」，用户看到的是「已经好了却还在重试」。
      if (useChatStore.getState().retry[sid]) st.setRetry(sid, null)
      // 契约 #1：chunk.assistantMessageId = turnAssistantId（每轮真实稳定 id）→ 按轮惰性建块累积。
      //   'msg-stream' 兜底兼容旧后端（未改前所有 chunk 共享该 id → 归入同一条流式块）。
      const blockId = evt.assistantMessageId ?? 'msg-stream'
      // userMessageId 透传 → StreamBlock 记录所属 flow（前端按此分组锚定消息链）
      // [打字机性能] 移除每 chunk 磁盘日志（debugLog=writeTextFile 串行写盘 · 后端高频推 chunk 时
      //   阻塞 STOMP 处理 → 打字机滞后「后端完成前端还没打完」）；console.debug 保留（devtools 未开零成本）
      console.debug('[chunk] uid', { blockId, uid: evt.userMessageId, sid })
      // ensureStreamBlock 保持即时（幂等:块已存在时 return 不触发重渲染,只首 chunk 建块一次）——
      //   块归属必须立即可见,后续 tool_call/usage 按块定位不丢
      st.ensureStreamBlock(sid, blockId, evt.userMessageId)
      // [打字机节流] delta/reasoning 攒入模块级缓冲, 下一 rAF 帧批量 append（治 reasoning/正文
      //   「每 chunk 一次整页重渲染」→ 主线程得闲及时读 socket）。UI 滞后 ≤1 帧, 打字机滚动粒度不变。
      if (evt.delta || evt.reasoning) {
        let blocks = pendingStreamAppends.get(sid)
        if (!blocks) { blocks = new Map(); pendingStreamAppends.set(sid, blocks) }
        let acc = blocks.get(blockId)
        if (!acc) { acc = { delta: '', reasoning: '' }; blocks.set(blockId, acc) }
        if (evt.delta) acc.delta += evt.delta
        if (evt.reasoning) {
          // 过滤流式累积残留的 null 串（cleanReasoning 同源，展示层不再出现 nullnull…）
          const cleaned = evt.reasoning.replace(/(?:null)+/g, '')
          if (cleaned.trim()) acc.reasoning += cleaned
        }
        scheduleStreamFlush()
      }
    } else if (isSubagentStream(evt)) {
      // [外部 CLI 子代理实时可见] 与主会话 chunk 分流：归属键是 agentId，写进子代理视图的
      //   实时缓冲（subagentStore.liveBySession），⛔ 不进本会话的流式块 / 消息列表。
      //   高频（逐 delta）事件只做字符串累积，不触发主对话重渲染路径。
      if (evt.agentId && evt.kind) {
        useSubagentStore.getState().appendLive(
          sid, evt.agentId, evt.kind, evt.delta ?? '', evt.toolName ?? null,
          evt.toolCallId ?? null, evt.isError ?? null)
      }
    } else if (isToolCall(evt)) {
      // TEMP 诊断：tool_call 目标 id vs 现有流式块 ids（确认是否同源匹配）
      console.debug('[tool_call] match?', { toolName: evt.toolName, callId: evt.toolCallId, target: evt.assistantMessageId, blockIds: (st.streams[sid] ?? []).map((b) => b.assistantMessageId) })
      // [2026-10-22 修复：工具卡片静默丢失] 块只由 chunk 分支建立（ensureStreamBlock），而 tool_call
      //   可能**先于本轮首个 chunk** 到达（模型直接调工具 / 纯工具轮 / chunk 仍在 rAF 缓冲未 flush）。
      //   此时 addToolCall 因找不到目标块直接 return st ⇒ 卡片被丢弃且无重放，界面缺这张卡，
      //   直到 F5 从 REST 拉历史才出现（用户实测「Bash 在跑但前端没有卡片」）。
      //   两步修：① 先把缓冲里的增量 flush（若本轮已有 chunk，块立刻建出来）；② 确保目标块存在
      //   （幂等：已存在 → no-op；不存在 → 用事件自身的 assistantMessageId 建块 = 正确轮次，
      //   不改「id 不匹配就忽略」的防挂错轮语义——这里建用的就是事件 id）。
      flushStreamAppends()
      const callBlockId = evt.assistantMessageId ?? 'msg-stream'
      // ⚠️ 必须带事件自身的 userMessageId：RAG（KbQaPipeline）的进度 tool_call **先于首个 chunk** 到达，
      //   块在这里以 userMessageId=null 建出来；后续 chunk 走 ensureStreamBlock 幂等 no-op（不改归属）
      //   ⇒ 整块挂不上本轮（渲染成第二个 nexus 头）且 finalize 出来的消息轮键为 null（完成后像空白）。
      //   这里传的就是「事件自己声明的轮」，不改变「id 不匹配就忽略」的防挂错轮语义。
      st.ensureStreamBlock(sid, callBlockId, evt.userMessageId ?? null)
      // 契约 #6：回放推 tool_call → 按块 id 精确挂工具卡片（arguments Map → JSON 字符串对齐 ToolCallDto.arguments）。
      st.addToolCall(sid, callBlockId, {
        id: evt.toolCallId ?? null,
        name: evt.toolName ?? null,
        arguments: evt.arguments ? JSON.stringify(evt.arguments) : null,
        result: null,
        isError: null,
      })
    } else if (isToolResult(evt)) {
      // 契约 #6：按 toolCallId 匹配卡片填 result/isError（跨块遍历）
      st.fillToolResult(sid, evt.toolCallId ?? '', evt.result ?? null, evt.isError ?? null)
    } else if (isBoundary(evt)) {
      // [snip-persist] Snip 裁剪边界（实时）：removedUuids → 会话 snippedIds → 消息右上角「已裁剪」
      //   （F5 由 setMessages 从 GET /messages 的 boundary 消息解析，同一集合）
      if (evt.removedUuids?.length) {
        st.markSnipped(sid, evt.removedUuids)
      }
    } else if (isMessageInsert(evt)) {
      // [sm-boundary-reload] 压缩落库即推的【整行】插入（boundary 行）→ id 幂等插列表尾：分割线即时
      //   显示。对账层 = complete.compacted 后重拉（同 id 收敛，不产生重复行）。
      if (evt.messages?.length) st.insertServerMessages(sid, evt.messages)
    } else if (isMessageUsage(evt)) {
      // message.usage（消息级完成、非 turn 终态）：每条 assistant 流式结束推自身 usage + 上下文快照
      //   → 按 assistantMessageId 实时挂到流式块 → Composer 缓存%/上下文条即时更新（不等 turn complete）。
      //   高危：本分支绝不调 onSessionDone / 不退订 —— 退订只在 message.complete（isComplete 对 message.usage 恒 false，
      //   天然走不到 onSessionDoneRef；后端不复用 complete 名的原因即在此）。纯工具轮无块 → applyMessageUsage no-op，
      //   由下一条 assistant 的 message.usage 或 turn 末 complete meta 兜底。
      if (evt.assistantMessageId) {
        st.applyMessageUsage(sid, evt.assistantMessageId, {
          usage: evt.usage ?? null,
          contextTokensUsed: evt.contextTokensUsed ?? null,
          contextWindow: evt.contextWindow ?? null,
          percentLeft: evt.percentLeft ?? null,
          // [D1 usage-source] 来源标记透传到块（底部数字只统计「用户自己的请求」；缺省按 user 计）
          usageSource: evt.source ?? null,
          // [V101] 该条自身缓存命中率（事件顶层 cache_hit_rate · 0-1 比率）→ 底部「本回合」
          cacheHitRate: evt.cache_hit_rate ?? null,
        })
      }
    } else if (isCitations(evt)) {
      // 知识库问答引用：后端在「生成开始前」就推一次（检索结果已定）⇒ 回答逐字出现时右侧来源已可显示。
      // 与 GET /messages/{id}/citations 同源；这里只做实时增量（历史回放走 REST，暂未接）。
      const aid = (evt as { assistantMessageId?: string; assistant_message_id?: string }).assistantMessageId
        ?? (evt as { assistant_message_id?: string }).assistant_message_id
        ?? ''
      st.setCitations(sid, aid, (evt as { citations?: import('@/api/types').CitationItem[] }).citations ?? [])
    } else if (isComplete(evt)) {
      // 标记本轮已收到 complete，idle 据此决定是否需要兜底对账
      turnSawCompleteRef.current.set(sid, true)
      // [打字机节流] 收口前先 flush 缓冲里的尾增量——finalizeBlocks 把流式块转消息, 若缓冲未 flush
      //   会缺最后一段（同帧内已收但尚未 append 的 delta/reasoning）→ 消息尾字丢失
      flushStreamAppends()
      // 契约 #2/#5：complete 收口 → 流式块直接转消息（id=turnAssistantId，后端落库同源后即 DB 权威 id，免重拉）。
      //   透传 complete 的思考耗时（无重拉时块消息才不缺 reasoningDurationMs）
      st.finalizeBlocks(sid, {
        reasoningDurationMs: evt.reasoningDurationMs ?? null,
        // 契约（token usage/cost 上报）：complete 事件常驻携带真实 usage + 会话累计花费 + 上下文快照 → 透传到消息展示
        usage: evt.usage ?? null,
        totalCostUsd: evt.total_cost_usd ?? null,
        modelUsage: evt.modelUsage ?? null,
        contextTokensUsed: evt.contextTokensUsed ?? null,
        percentLeft: evt.percentLeft ?? null,
        // F4 t/s 速度：decode_ms（usage.decode_ms · 首 token→完成）与 contextWindow 透传到块消息
        decodeMs: evt.usage?.decode_ms ?? null,
        contextWindow: evt.contextWindow ?? null,
        // [V101] 会话累计缓存命中率（事件顶层 cache_hit_rate · 0-1 比率）→ 块消息 sessionCacheHitRate
        sessionCacheHitRate: evt.cache_hit_rate ?? null,
      })
      // [sm-boundary-reload] 本轮有压缩落库成功（compacted=true）→ finalize 之后触发收尾重拉（对账层）：
      //   即时层 message.insert 只推 boundary 行；重拉补齐 summary 等其余新行。⛔ 位置必须在 finalizeBlocks
      //   之后（块先转消息，重拉整表替换才是权威完整态）；失败/未压缩轮后端不置位 → 无假重拉。
      if (evt.compacted) onCompactedReloadRef.current?.(sid)
      // 重试横幅清除：complete = 本轮 LLM 调用成功（api_retry 重试后成功）→ 隐藏「正在重试」
      //   横幅（对齐 CC：重试成功即消失；此前仅 onClose 手动关闭，残留导致「已完成仍显示重试」）
      //   ⚠️ 必须传 sid：横幅按会话键控，清错键 = 别人的重试提示被抹掉而自己的残留。
      st.setRetry(sid, null)
      // 会话 token/金额汇总（底部 footer · F5 恢复源）：complete 事件携带会话累计（total_cost_usd=累计金额、
      //   total_tokens=累计 tokens）→ 覆盖更新当前会话 SessionDto（非累加 —— 后端已是跨 turn 累计值）。
      //   [V101] total_tokens 取代原「自行对 modelUsage 逐模型 input+output 求和」：那个和是前端拼装，
      //   与后端记账（llm_usage_calls 明细）口径可能不一致；total_tokens 语义 = input+output（不含 cache），
      //   与原求和的语义一致。无该键（NON_NULL 省略 / 老后端）→ 不覆盖，沿用本地已有值（不臆造 0）。
      if (evt.total_cost_usd != null || evt.total_tokens != null) {
        st.updateSessionUsage(sid, {
          // 0/无 usage 的失败轮不得覆盖：cost 只在 >0 时更新（避免把已持久化累计清成 0）
          totalCostYuan: evt.total_cost_usd != null && evt.total_cost_usd > 0 ? evt.total_cost_usd : undefined,
          totalTokens: evt.total_tokens != null && evt.total_tokens > 0 ? evt.total_tokens : undefined,
        })
      }
      // [断连恢复] 若本 turn 期间 WS 被服务端强杀过 → 断连窗口内 chunk/complete 推给零订阅者已丢
      //   （STOMP simple broker topic 非持久,无重放）→ 触发 App 按 sid 权威重拉 GET /messages 补偿缺口:
      //   DB 已逐条落库（realtime-persist）,重拉把「中途断」的残缺块替换为权威完整消息;
      //   finalizeBlocks 按 id 幂等去重（chatStore.ts:320）保证不重复。只在此(complete=turn 已结束)分支触发,
      //   不在 turn 中途（避免把进行中流式块替换成 DB 半成品）。触发一次后复位标志。
      if (wasDisconnectedRef.current) {
        wasDisconnectedRef.current = false
        onReconnectReloadRef.current?.(sid)
      }
      // 生命周期明确信号：通知 App 移除 activeStreams → 取消该会话订阅（无推断竞争）。
      //   带 topic：App 侧校验当前登记的 topic 匹配才删（防旧 turn 终止事件误删刚登记的新 turn）
      onSessionDoneRef.current?.(sid, topic, 'complete')
    } else if (isRetry(evt)) {
      // at = 本地收到时刻 → 横幅「已等待」正计时（长静默期也能看到第 N/10 次，不依赖服务端时钟）
      st.setRetry(sid, {
        attempt: evt.attempt,
        maxRetries: evt.maxRetries,
        retryDelayMs: evt.retryDelayMs,
        at: Date.now(),
      })
    } else if (isError(evt)) {
      // message.error → 对话流助手位置错误卡（对齐 CC assistant API error 展示 · 不再走顶部通知栏）
      st.addApiError(sid, {
        userMessageId: evt.userMessageId ?? null,
        assistantMessageId: evt.assistantMessageId ?? null,
        code: evt.code ?? null,
        message: evt.message ?? '模型调用失败',
      })
      // [永久卡修复 2026-09-09 · 对齐 CC] message.error 是后端 run 的「真终态」——ChatService 错误分支
      //   只发 MessageErrorEvent + status=idle，不发 complete/cancelled（ChatService.java:911-919）。前端若
      //   不自行收口，activeStreams[sid] 永不清理 → 发送键永为「停止」、RetryBanner 残留、消息停在运行态
      //   （用户 F5 才复活）。对齐 CC：API 错误即该请求收尾 —— flush 尾增量 + 清 retry + 丢无 complete 的
      //   流式残留块 + 通知 App 移除登记。
      flushStreamAppends()
      st.setRetry(sid, null)     // complete 分支才置 null；error 分支此前漏 → 重试横幅残留
      st.clearStream(sid)        // error 轮无 complete，流式块不会 finalize → 清掉避免「思考中/打字机」卡住
      onSessionDoneRef.current?.(sid, topic, 'error')
    } else if (isCancelled(evt)) {
      // [打字机节流] 取消清流前 flush 缓冲（把窗口内已收的 delta/reasoning 渲染, 避免取消即丢尾段）
      flushStreamAppends()
      // 已取消 → 清流 + 居中 toast（对齐「已刷新对话」等通知 · 不再走左侧通知栏）
      st.clearStream(sid)
      onSessionDoneRef.current?.(sid, topic, 'cancel')
      if (showToast) showToast('已取消', 'info')
    } else if (isStatus(evt)) {
      // session.status → 驱动 StreamHeader 状态点；非法值回落 idle（防御后端脏数据）
      const raw = (evt as SessionStatusEvent).status
      const status = raw === 'thinking' || raw === 'streaming' ? raw : 'idle'
      // [多会话运行点] agentStatus 是**当前会话** StreamHeader 状态点的全局单值：status topic 现已覆盖
      //   全部已知会话 ⇒ 无守卫时后台会话的 thinking/idle 会让当前会话头部闪。（sid 为空 = 归属不明，按旧行为写）
      if (sid === sessionIdRef.current || !sid) st.setAgentStatus(status)
      // [C6 · 停止键可见性] 同一事件兼作「服务端运行态」的实时信号（按会话键控）：
      //   thinking/streaming → 该会话有 run 在跑（后台 drain 起的 run 也走这条通道，此前该路径
      //   不推任何 status ⇒ UI 无从显示停止键）；idle → run 收口，停止键消失。
      //   漏收本事件时的重建途径 = GET /sessions/{id}/running（载入 / 切会话 / 重连各查一次）。
      //   ⛔ 与 agentStatus 不同：那个是全局单值、只驱动状态点，不能当停止键判据。
      // [C6 · 遗留2 · T1] 收口（idle）落地前**必须**先 flush 打字机缓冲：下一行的 store 写会**同步**
      //   触发 useServerRunning 的收口对账（zustand subscribe 在 set 内同步回调），那里 finalizeBlocks
      //   把流式块转消息并清空块表；缓冲若还攒着增量，随后那次 rAF flush 的 appendChunk 就找不到块
      //   （chatStore.appendChunk idx<0 **静默** return）⇒ 尾段（≤1 帧 · ~120 chunk/秒 ≈ 1-2 个 chunk）
      //   无声消失。与 complete 分支同型（:781 先 flush 再 finalizeBlocks）。
      //   ⚠️ 位置承重：必须在本行之前 —— 放到 setServerRunning 之后 = flush 落在 finalizeBlocks 之后 ⇒ 尾段照丢。
      if (sid && status === 'idle') flushStreamAppends()
      if (sid) st.setServerRunning(sid, status !== 'idle')
      // [idle 兜底对账] complete 可能被 seq 闸门丢弃，或派发中途抛错（本文件 complete 分支里
      //   finalizeBlocks / usage 任一抛错都会让 onSessionDone 永不执行）⇒ 实时通道再无渲染机会。
      //   而 idle 是后端的**收口必达点**（ChatService.java:1223-1228 finally 内推；CronIdleExecutor
      //   :1751-1754 finally 内推），且 cron 路径用裸 convertAndSend **不带 seq**（旁路必达）⇒
      //   把 idle 当作「本轮该收口了」的最终锚点：整轮没见过 complete 就按 sid 拉一次尾窗对账。
      //   ⚠️ ChatService 路径的 idle 走 sendAndLog → StreamEventSeq.send 会盖 seq（与 chunk 共用
      //   计数器），仍要过上面的闸门；但闸门现已不再静默丢弃回退帧，最坏也只是被缺口修复推迟。
      //   不收口就永远看不到内容，只能 F5（reconcileTail 尾部一致时完全不写 store，不扰动折叠态）。
      if (sid && status !== 'idle') {
        turnSawCompleteRef.current.set(sid, false)   // 新一轮开始，清标记
      } else if (sid) {
        const sawComplete = turnSawCompleteRef.current.get(sid) === true
        turnSawCompleteRef.current.set(sid, false)
        // [多会话运行点] 尾窗重拉只服务**当前会话**的显示（status topic 现覆盖全部已知会话 ⇒ 无守卫时
        //   每个后台会话每次收口都会多拉一次尾页）。保持「原来只订当前会话」的既有语义。
        if (!sawComplete && sid === sessionIdRef.current) onReconnectReloadRef.current?.(sid)
      }
    } else if (isTokenWarning(evt)) {
      // 压缩警告抑制态（契约）：suppressed=true（压缩成功）→ 清除该会话告警（写 null）。
      //   suppressed=false → 本行**总是**写入事件，显示与否由渲染门 tokenWarningBannerText 决定：
      //   载荷带真实用量数字（tokenUsage>0）→ 显示；无数字（后端抑制开关翻转时推的占位载荷
      //   tokenUsage=0/contextWindow=0/percentLeft=null）→ 仍不显示。
      // [按会话键控] 归属会话优先取事件自带 sessionId，兜底当前会话 ref（不用闭包 sessionId ——
      //   mount 期建立的订阅闭包拿的是首渲染值）；都取不到 → 丢弃（不写空键污染 map）。
      //   常态通道是会话级 topic（subscribeSessionLevel 的 /token-warning），本分支是 stream/status
      //   topic 兜底，二者写同一会话的键 → 幂等。
      const twSid = evt.sessionId ?? sessionIdRef.current
      if (twSid) st.setTokenWarning(twSid, evt.suppressed ? null : evt)
    } else if (evt.type === 'session.title') {
      // 会话标题生成完成（后端 maybeGenerateTitle 推送）→ 同步会话列表 title
      const title = (evt as SessionTitleEvent).title
      console.debug('[status-topic] title event', { sid, title, topic, hasSession: st.sessions.some((s) => s.id === sid) })
      if (title) {
        st.setSessions(st.sessions.map((s) => (s.id === sid ? { ...s, title } : s)))
      }
    }
  }

  return { clientRef }
}
