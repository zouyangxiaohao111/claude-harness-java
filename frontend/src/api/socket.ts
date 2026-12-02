import { Client, type IMessage, type StompSubscription } from '@stomp/stompjs'
import SockJS from 'sockjs-client'
import { WS_BASE, SOCKJS_BASE } from './base'
import type { StreamEvent, StreamEventBase, MessageChunkEvent, PushedUserMessageEvent, MessageCompleteEvent, MessageUsageEvent, PermissionRequestEvent, ApiRetryEvent, MessageErrorEvent, MessageCancelledEvent, MessageToolCallEvent, MessageToolResultEvent, MessageBoundaryEvent, MessageInsertEvent, TokenWarningEvent, AskUserAnswers, AskUserAnnotations, PermissionUpdate } from './types'

export function parseStreamEvent(raw: unknown): StreamEvent {
  const obj = (raw ?? {}) as Record<string, unknown>
  return { ...obj, type: String(obj.type ?? '') } as StreamEvent
}

export const isChunk = (e: StreamEvent): e is MessageChunkEvent => e.type === 'message.chunk'
export const isPushedUser = (e: StreamEvent): e is PushedUserMessageEvent => e.type === 'message.user'
export const isComplete = (e: StreamEvent): e is MessageCompleteEvent => e.type === 'message.complete'
/** 知识库问答引用（后端在生成前推一次；与 complete 同 topic） */
export const isCitations = (e: StreamEvent): e is StreamEvent & {
  assistantMessageId?: string
  assistant_message_id?: string
  citations?: import('@/api/types').CitationItem[]
} => e.type === 'citations'
/** 消息级 usage 快照守卫（消息级完成、非 turn 终态 —— isComplete 对 message.usage 恒 false → 不退订） */
export const isMessageUsage = (e: StreamEvent): e is MessageUsageEvent => e.type === 'message.usage'
export const isToolCall = (e: StreamEvent): e is MessageToolCallEvent => e.type === 'message.tool_call'
export const isBoundary = (e: StreamEvent): e is MessageBoundaryEvent => e.type === 'message.boundary'
/** [sm-boundary-reload] 服务端插入行守卫（message.insert · 压缩 boundary 行落库即推）——
 *  ⚠️ 与 isBoundary（snip · 只标注既有行）语义相反：本事件携带【新行】行体，前端插列表尾 */
export const isMessageInsert = (e: StreamEvent): e is MessageInsertEvent => e.type === 'message.insert'
export const isToolResult = (e: StreamEvent): e is MessageToolResultEvent => e.type === 'message.tool_result'
export const isPermission = (e: StreamEvent): e is PermissionRequestEvent => e.type === 'permission.request'
export const isStatus = (e: StreamEvent): boolean => e.type === 'session.status'
export const isRetry = (e: StreamEvent): e is ApiRetryEvent => e.type === 'api_retry'
export const isTitle = (e: StreamEvent): boolean => e.type === 'session.title'
export const isError = (e: StreamEvent): e is MessageErrorEvent => e.type === 'message.error'
export const isTokenWarning = (e: StreamEvent): e is TokenWarningEvent => e.type === 'token_warning'
export const isCancelled = (e: StreamEvent): e is MessageCancelledEvent => e.type === 'message.cancelled'

/**
 * 外部 CLI 子代理实时增量（后端 {@code SubagentStreamEvent} · type=subagent_stream）。
 *
 * <p>与主会话 {@code message.chunk} 共用会话流 topic，但**没有 assistantMessageId** ——
 * 子代理是异步执行，归属键是 {@code agentId}。⛔ 不得按 chunk 处理（否则会混进主代理气泡）。
 */
export interface SubagentStreamEvent extends StreamEventBase {
  type: 'subagent_stream'
  agentId?: string | null
  /** tool_result 为工具完成（按 toolCallId 把结果挂回同一张卡） */
  kind?: 'text' | 'reasoning' | 'tool' | 'tool_result'
  /** 增量内容；kind=tool 时为工具参数 JSON，kind=tool_result 时为结果文本 */
  delta?: string | null
  toolName?: string | null
  /** 工具调用 id（kind=tool / tool_result）· 结果按它挂回卡片 */
  toolCallId?: string | null
  /** 工具结果是否失败（kind=tool_result） */
  isError?: boolean | null
}
export const isSubagentStream = (e: StreamEvent): e is SubagentStreamEvent => e.type === 'subagent_stream'

/**
 * 创建 STOMP Client（不激活，由 useChatSocket 管理生命周期）。
 * F1：优先原生 WebSocket（/ws），失败/不可用时回退 SockJS（/ws-sockjs，后端 WebSocketConfig 端点）。
 * useSockJS 为一次性 latch：原生 WS 出错/关闭 → 后续重连改走 SockJS（每次新建 client 重新从原生开始）。
 */
export function createSocketClient(): Client {
  let useSockJS = false
  const client = new Client({
    brokerURL: WS_BASE,
    reconnectDelay: 2000,
    webSocketFactory: () => {
      if (useSockJS) return new SockJS(SOCKJS_BASE)
      return new WebSocket(WS_BASE)
    },
    // F1：原生 WebSocket 连不上（未开 /ws / 代理拦截）→ 置位，重连走 SockJS
    onWebSocketError: () => { useSockJS = true },
    onWebSocketClose: () => { useSockJS = true },
    onConnect: () => {},
    onStompError: (frame) => {
      console.error('STOMP error', frame.headers, frame.body)
    },
  })
  client.onConnect = () => {}
  return client
}

/**
 * 连接建立（含重连）监听表 —— 给「不归 useChatSocket 管、但需要连接可用后才订阅」的组件用
 * （如集成终端：STOMP 订阅在断线时随连接失效，重连后必须重订）。
 *
 * <p>⛔ 不要直接覆盖 {@code client.onConnect}：那一个回调已被 useChatSocket 占用，
 * 组件覆盖会让整条会话流/权限 topic 永久停摆。
 */
const connectListeners = new Set<() => void>()

/** 登记「连接可用」回调，返回反登记函数（组件卸载时调用）。 */
export function onSocketConnect(cb: () => void): () => void {
  connectListeners.add(cb)
  return () => { connectListeners.delete(cb) }
}

/** 由 useChatSocket 的 onConnect 调用（含重连）。单个监听抛错不影响其它监听。 */
export function notifySocketConnect(): void {
  for (const cb of connectListeners) {
    try { cb() } catch { /* 忽略单个监听异常 */ }
  }
}

/** 订阅 stream topic，把 body 解析后回调 onMessage；返回订阅句柄（多会话动态增删 unsubscribe 用） */
export function subscribeStream(client: Client, topic: string, onMessage: (evt: StreamEvent) => void): StompSubscription {
  return client.subscribe(topic, (msg: IMessage) => {
    let parsed: StreamEvent
    try { parsed = parseStreamEvent(JSON.parse(msg.body)) }
    catch { parsed = { type: 'unknown' } }
    onMessage(parsed)
  })
}

export type PermissionKind = 'message' | 'bridge' | 'channel'

/** 发送权限决策，按 kind 路由到对应 destination（message/bridge/channel）。
 *  AskUser 场景额外携带 answers/annotations（仅提供时带上，缺省不发）；
 *  后端 MessagePermissionResponseEvent 已支持解析并合并进 Allow.updatedInput。
 *
 *  `permissionUpdates` = 用户点「一键授权」时后端推来的 suggestions **原样**回传
 *  （wire 键 `updatedPermissions`，CC 判别联合形状）→ 后端 apply 到 ctx + 落盘。
 *  ⛔ 前端不做任何结构转换；仅点击第三档时携带（普通允许/拒绝不传 → 不产生规则）。 */
export function sendPermissionResponse(client: Client, sessionId: string, kind: PermissionKind, requestId: string, decision: 'allow' | 'deny', extra?: { answers?: AskUserAnswers; annotations?: AskUserAnnotations; permissionUpdates?: PermissionUpdate[]; acceptFeedback?: string; updatedInput?: unknown; afkTimeoutMs?: number; isByCountdown?: boolean }) {
  const dest = {
    message: `/app/sessions/${sessionId}/permission-response`,
    bridge: `/app/sessions/${sessionId}/permission-bridge-response`,
    channel: `/app/sessions/${sessionId}/permission-channel-response`,
  }[kind]
  const payload: Record<string, unknown> = { requestId, decision }
  if (extra?.answers !== undefined) payload.answers = extra.answers
  if (extra?.annotations !== undefined) payload.annotations = extra.annotations
  // 空数组不发（与后端 @JsonInclude(NON_NULL) 对齐：无更新 = 不传字段）
  if (extra?.permissionUpdates !== undefined && extra.permissionUpdates.length > 0) {
    payload.updatedPermissions = extra.permissionUpdates
  }
  // [plan-approval] 拒绝时的修改意见 / 批准时附带的说明（CC acceptFeedback）
  if (extra?.acceptFeedback !== undefined && extra.acceptFeedback !== '') {
    payload.acceptFeedback = extra.acceptFeedback
  }
  // [plan-approval] 用户编辑后的工具输入（如审批卡里改过的计划）· CC updatedInput full replace
  if (extra?.updatedInput !== undefined) {
    payload.updatedInput = extra.updatedInput
  }
  // [V333 AFK] 倒计时超时提交：时长由后端并入 Allow.updatedInput（工具侧据此出「No response after Ns」），
  //   isByCountdown 只做归因（不进 tool_result）。人类作答路径两字段都不发。
  if (extra?.afkTimeoutMs !== undefined) {
    payload.afkTimeoutMs = extra.afkTimeoutMs
  }
  if (extra?.isByCountdown !== undefined) {
    payload.isByCountdown = extra.isByCountdown
  }
  client.publish({ destination: dest, body: JSON.stringify(payload) })
}
