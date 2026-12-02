import { create } from 'zustand'
import type { CitationItem } from '@/api/types'
import type { ChatMessageDto, SessionDto, TokenWarningEvent, ToolCallDto, MessageUsageDto, ModelUsageEntry, StopHookSummaryPayload, PermissionUpdate, ComputerUseApproval } from '../api/types'
import type { SessionFile } from '../types'
import { EMPTY_COMPACT, type CompactUiState } from '../utils/compactProgress'
import { EMPTY_GOAL, type GoalUiState } from '../utils/goalState'
import { FOLD_DEFAULT_TURNS, capTailTurns, isUserTurnRow } from './messageTurns'

/**
 * [snip-persist] 从消息列表解析 snip_boundary 的 {@code snipMetadata.removedUuids}（合并去重）。
 *
 * <p>WHY 抽成共享纯函数：该解析原先在 {@link ChatState.setMessages} 与
 * {@link ChatState.prependMessages} 各写一份（复制粘贴），而第三条通道 ——
 * {@code App.loadTraceFull} 拿到的<b>全量</b>消息（含全部 boundary）—— 却<b>没有</b>解析 →
 * 轨迹视图「已裁剪」pill 与聊天区角标在 F5 后恒为空（P2-19 的 F5 缺口）。
 * 三处收敛到本函数，新增消费点只需调用它。
 *
 * @param msgs 任意粒度的消息列表（尾页 / 前页 / 全量）
 * @returns 被 snip 移除的消息 id（去重；无 boundary 或无 removedUuids → 空数组）
 */
export function collectRemovedUuids(msgs: ChatMessageDto[] | null | undefined): string[] {
  const ids: string[] = []
  for (const m of msgs ?? []) {
    if (m.subtype === 'snip_boundary' && m.snipMetadata?.removedUuids?.length) {
      ids.push(...m.snipMetadata.removedUuids)
    }
  }
  return Array.from(new Set(ids))
}

// ── [折叠 = 真删] 内存只保留最近 FOLD_DEFAULT_TURNS 轮 ──
//
// <b>2026-11-02 用户裁定（推翻 2026-10-29 的「只增不裁」）</b>：原话「随着对话变多会卡顿，不应该默认
// 显示 2 轮次、收起来的会话默认不渲染吗；另外会话收起来代表内存删除，展开就是重新获取后端的会话，
// 不是取 store 的；F5 应该也是这样」。
//
// WHY 必须真删（不是渲染层折叠就够）：`MessageList` 的 `foldedSet` 虽然不渲染 DOM，但
// `groups` / `flatRows` / `turnKeyByRowId` / `turnUsage` / `footerByRowKey` 等十几处 useMemo
// **每轮都要对全部已加载消息扫一遍** ⇒ 消息越多越慢，这才是卡顿主因。只藏 DOM 治不了它。
//
// 现行语义（三处必须同源，见 {@link FOLD_DEFAULT_TURNS}）：
//   ① 内存里**只留最近 N 轮**（{@link ChatState.pruneFoldedTurns}，在所有追加入口后执行）；
//   ② 删掉的轮数记在 {@link ChatState.foldedTurnCounts}，渲染层据此画「⋯ 已折叠 N 轮对话」；
//   ③ 展开 = **向后端重拉**那一页（{@link ChatState.revealOlderTurns}），不是从 store 取；
//   ④ F5 / 打开会话同样只拉 N 轮 ⇒ 运行态与刷新态表现一致（旧实现「切回来有缓存、F5 重拉」
//      两套行为不一致，正是「切会话/F5 表现不同」的根源之一）。
//
// ⚠️ 仍然**整轮**保留，绝不切断（`capTailTurns` 的同一不变量）：一轮几百条 tool 消息是正常形态。


/**
 * [折叠 = 真删] 把消息裁剪到最近 `keepTurns` 整轮（纯函数 · 所有追加入口共用）。
 *
 * <p>复用 {@link capTailTurns}（已实现「整轮保留 / 非对话行沿用最近前置对话行的键」两条不变量），
 * 本函数只负责两件 capTailTurns 不做的事：
 * <ol>
 *   <li>报告**删掉了几轮**（只数含真实用户提问的行 —— 与后端 `listTurns` 的分页单位同口径，
 *       窗口头部被截断的半轮不计入，否则计数会随着每次裁剪越加越大）；</li>
 *   <li>未超限时返回**同一引用**，让调用方零成本跳过（避免每次都换数组引用触发重渲）。</li>
 * </ol>
 *
 * @param msgs      该会话当前消息（时间序）
 * @param keepTurns 保留轮数
 * @returns `kept` = 保留的消息（未超限时就是入参本身）；`droppedTurns` = 被移出内存的真实轮数
 */
function pruneToTurns(msgs: ChatMessageDto[], keepTurns: number): { kept: ChatMessageDto[]; droppedTurns: number } {
  if (keepTurns <= 0 || msgs.length === 0) return { kept: msgs, droppedTurns: 0 }
  const kept = capTailTurns(msgs, keepTurns)
  if (kept === msgs) return { kept: msgs, droppedTurns: 0 }
  const dropped = msgs.slice(0, msgs.length - kept.length)
  const questions = new Set<string>()
  for (const m of dropped) if (isUserTurnRow(m)) questions.add(m.id)
  return { kept, droppedTurns: questions.size }
}

/** structuredOutput 的「空」判据：仅 null/undefined/空串算缺；对象/数组/数字/布尔均算有值。 */
function isBlankSoValue(v: unknown): boolean {
  return v === undefined || v === null || v === ''
}

/** 普通对象判据（排除 null / 数组），用于 peer_source 的一层合并。 */
function isPlainSoObject(v: unknown): v is Record<string, unknown> {
  return v != null && typeof v === 'object' && !Array.isArray(v)
}

/**
 * [peer-message] 同 id 服务端行到达时的**元数据补全**（`message.insert` 的幂等收敛）。
 *
 * <p><b>WHY 不能继续「同 id 直接跳过」</b>：跨会话通知行的第一份数据可能是**占位行**
 * （排队投影/本地乐观构造：author='user'、subtype=null、没有 structuredOutput），
 * 真正的完整行随后同样以 `message.insert` 到达。旧逻辑看到 id 已存在就整条丢弃 ⇒
 * 通知行永远缺来源与摘要、渲染成用户气泡或主代理通知（用户看到错误归属）。
 *
 * <p><b>补全的铁律</b>（方案 §5 D 行）：
 * <ol>
 *   <li>只补**旧行缺失/为空**的字段；非空值一律保留 —— 绝不用旧数据/空数据覆盖完整行；</li>
 *   <li>不换位置、不换会话桶、不改变行数（= 幂等，重复推送不产生第二条）；</li>
 *   <li>structuredOutput 按 key 浅合并（旧值优先），只新增缺失键。</li>
 * </ol>
 *
 * @returns 有新信息时返回**新对象**（调用方才替换数组元素）；无变化返回原引用（零重渲）
 */
function mergeServerRowMetadata(prev: ChatMessageDto, incoming: ChatMessageDto): ChatMessageDto {
  const patch: Partial<ChatMessageDto> = {}
  // 身份类元数据：旧值为空才补（空串与 null 同义）。
  // ⚠️ 本地乐观/排队投影会把 author 写死成 'user'（appendMetaUser）—— 那是**占位身份**，
  //   不是真实来源；peers 完整行带真实 session id 时必须能把它换掉，否则通知永远是「用户/主代理」。
  //   反向永远不做：真实来源不能被随后的 'user'/空值覆盖。
  const prevAuthorMissing = prev.author == null || prev.author === '' || prev.author === 'user'
  if (prevAuthorMissing && incoming.author != null && incoming.author !== '' && incoming.author !== 'user') {
    patch.author = incoming.author
  }
  if (prev.subtype == null && incoming.subtype != null) patch.subtype = incoming.subtype
  if (prev.queuedOrigin == null && incoming.queuedOrigin != null) patch.queuedOrigin = incoming.queuedOrigin
  if ((prev.summary == null || prev.summary === '') && incoming.summary != null && incoming.summary !== '') {
    patch.summary = incoming.summary
  }
  // isMeta 只有「旧行不是 meta、新行是 meta」才可提升；反向（完整行被空行降级）永远不做
  if (prev.isMeta !== true && incoming.isMeta === true) patch.isMeta = true
  // 正文同理：占位行的空正文可由完整行补；已有正文绝不覆盖
  if ((prev.content == null || prev.content === '') && incoming.content != null && incoming.content !== '') {
    patch.content = incoming.content
  }
  // 结构化输出：旧无 → 整体取新；旧有 → 顶层旧值优先，但 peer_source / agent_summary 做
  //   「非空优先」补齐（null/空串可被真实值填充，已有非空值不被覆盖）；peer_source 只做一层对象合并。
  const prevSo = prev.structuredOutput
  const incomingSo = incoming.structuredOutput
  if (isPlainSoObject(incomingSo)) {
    if (!isPlainSoObject(prevSo) || Object.keys(prevSo).length === 0) {
      patch.structuredOutput = incomingSo
    } else {
      const incSo = incomingSo
      const mergedSo: Record<string, unknown> = { ...incSo, ...prevSo }
      let soChanged = false
      // ① 顶层两键：旧为空（null/undefined/''）才用新值填
      for (const key of ['peer_source', 'agent_summary'] as const) {
        if (isBlankSoValue(prevSo[key]) && !isBlankSoValue(incSo[key])) {
          mergedSo[key] = incSo[key]
          soChanged = true
        }
      }
      // ② peer_source 一层嵌套：旧对象缺的键（含 null/空串）用新对象填；旧非空值保留。
      //    ⛔ 只此一层，不扩成通用深合并。
      const prevPeer = prevSo.peer_source
      const incPeer = incSo.peer_source
      if (isPlainSoObject(prevPeer) && isPlainSoObject(incPeer)) {
        const nestedSo: Record<string, unknown> = { ...incPeer, ...prevPeer }
        for (const nk of Object.keys(incPeer)) {
          if (isBlankSoValue(prevPeer[nk]) && !isBlankSoValue(incPeer[nk])) {
            nestedSo[nk] = incPeer[nk]
            soChanged = true
          }
        }
        mergedSo.peer_source = nestedSo
      }
      if (soChanged || Object.keys(mergedSo).length !== Object.keys(prevSo).length) {
        patch.structuredOutput = mergedSo
      }
    }
  }
  return Object.keys(patch).length > 0 ? { ...prev, ...patch } : prev
}

// [图片缓存有界] 每会话图片缓存条数上限。base64 图（缩略图/粘贴图）单条可达数百 KB～数 MB，
//   原实现只合并 {...old, ...new} 从不删、无上限 → 删了会话图片仍驻留。按会话封顶，超出按
//   插入序淘汰最旧（近似 LRU：重拉 miss 会重新写入并排到末尾；不追踪读取时间以避免侵入渲染层）。
export const IMAGE_CACHE_MAX_PER_SESSION = 50

/**
 * [排队行序 2026-10-23 · 对齐 dsh 事件 seq] 「流式区」行序基准。
 *
 * <p>三条序域（数值严格分层，互不交叉）：
 * <ul>
 *   <li>历史行（已落库 / 重拉回来的）= 数组位次 1..N（复用 {@code historySeq}）；</li>
 *   <li>流式区（本轮实时块 <b>以及本轮中途追加的行</b>）= {@code LIVE_SEQ_BASE + 到达序号}；</li>
 *   <li>错误卡 = 所属组最大序号 + 0.5。</li>
 * </ul>
 *
 * <p><b>WHY「中途追加的行」必须与块共用一条到达序号</b>：排队消息在工具边界被消费时
 * （App.handleQueueDrained → {@link ChatState.appendMessages}），本轮助手内容还在实时块里。
 * 若把这条 user 行当普通历史行（位次序号），它会排到<b>所有</b>实时块之前 —— 用户实测
 * 「消费的排队消息跑到已输出的助手内容前面」。共用到达序号后：它落在「到达时已存在的块」之后、
 * 「之后建立的块」之前，与 dsh 事件流 seq 的顺序一致。
 */
export const LIVE_SEQ_BASE = 1_000_000_000

/**
 * 流式区取号 + 给追加的历史行盖到达序号。
 *
 * <p>触发条件（二者之一）：
 * <ul>
 *   <li>本轮**正在流式**（有实时块）—— 排队消息消费的主场景；</li>
 *   <li>当前窗口**尾部已是流式区行**（例如本轮已 finalize，块转成了带 renderSeq 的消息行）
 *       —— 否则下一轮开始前到来的落库行/插入行会按小位次排到它们前面。</li>
 * </ul>
 * 两条都不满足（普通历史追加）→ 原样返回，仍按数组位次排序（DB 顺序即位置）。
 * 重拉（setMessages）整表换血后行不带 renderSeq ⇒ 自动回到位次序。
 */
function stampLiveRows(st: ChatState, sessionId: string, rows: ChatMessageDto[]):
  { rows: ChatMessageDto[]; liveSeq: Record<string, number> } {
  if (rows.length === 0) return { rows, liveSeq: st.liveSeq }
  const hasLive = (st.streamOrder[sessionId]?.length ?? 0) > 0
  const msgs = st.messages[sessionId] ?? []
  const tailIsLive = msgs.length > 0 && (msgs[msgs.length - 1]!.renderSeq ?? 0) >= LIVE_SEQ_BASE
  if (!hasLive && !tailIsLive) return { rows, liveSeq: st.liveSeq }
  let n = st.liveSeq[sessionId] ?? 0
  const stamped = rows.map((m) => (m.renderSeq != null ? m : { ...m, renderSeq: LIVE_SEQ_BASE + (++n) }))
  return { rows: stamped, liveSeq: { ...st.liveSeq, [sessionId]: n } }
}

/** 流式块：一个 assistant 轮次（key = 后端 chunk.assistantMessageId = turnAssistantId）。
 *  三内容字段皆可空——「纯思考轮」（仅 reasoning）、「思考+工具轮·无正文」（reasoning+toolCalls）、「正文轮」（仅 content）。
 *  契约 #1/#6：chunk 带真实轮 id；tool_call 按块 id 精确挂工具卡片（后端同源前匹配不到则不挂，
 *  complete 时 finalizeBlocks 将块转消息——id=turnAssistantId 与后端落库同源后即权威）。 */
export interface StreamBlock {
  assistantMessageId: string
  /** 所属 flow 的用户消息 id（chunk 事件透传 · 前端按此分组锚定消息链，工具轮挂主气泡下） */
  userMessageId?: string | null
  reasoning: string
  /** 首次收到 reasoning chunk 的墙钟时间（ms）· 流式思考耗时起点（仅用于完成态展示） */
  reasoningStartedAt?: number | null
  /** 最后一个 reasoning chunk 的时间（ms）· null = 尚未结束（仍在思考） */
  reasoningEndedAt?: number | null
  content: string
  /** 工具卡片（回放推 tool_call 挂入 · 契约 #6；arguments 已在前端 JSON.stringify 转字符串） */
  toolCalls: ToolCallDto[]
  /** message.usage 事件逐条挂载：该条 assistant 的 usage（含 decode_ms · 块内优先，complete 累计兜底） */
  usage?: MessageUsageDto | null
  /** message.usage 事件逐条挂载：上下文已用 tokens（块内优先） */
  contextTokensUsed?: number | null
  /** message.usage 事件逐条挂载：模型上下文窗口（tokens · 块内优先） */
  contextWindow?: number | null
  /** message.usage 事件逐条挂载：上下文剩余百分比（块内优先） */
  percentLeft?: number | null
  /** [V101] message.usage 事件顶层 `cache_hit_rate` 逐条挂载：该条 assistant **自身**缓存命中率
   *  （0-1 比率）· 缺省 = 后端无该值（NON_NULL 省略）→ 展示侧不渲染，⛔ 不臆造 0。 */
  cacheHitRate?: number | null
  /** [D1 usage-source] 该条 usage/快照的来源（message.usage 事件 source 逐条挂载）：
   *  'user' = 用户自己的请求 / 'background' = 后台任务 run（cron 调度 / 任务通知）。
   *  底部数字（缓存% / 当前上下文）只统计 user 来源（见 utils/contextUsage.isUserUsageSource）。 */
  usageSource?: string | null
  /** [排队行序 2026-10-23] 流式区到达序号（仅在「本轮有实时块时」由 store 盖，见 LIVE_SEQ_BASE）。
   *  渲染行序优先用它；缺省 = 历史位次（重拉/落库行不盖，DB 顺序即位置）。 */
  renderSeq?: number
  /** [段到达顺序 2026-11-13] 'reasoning' / 'content' / 'tools' 各自**首次**到达的次序。
   *  块内渲染按此排序 —— 模型可能先跑工具再思考（RAG 的 query_understand 就是先到），
   *  固定「思考→正文→工具」会把晚到的思考/正文倒挂到工具上方（用户实测）。
   *  缺省（历史块）走 reasoning → content → tools 的原顺序。 */
  segOrder?: string[]
}

/** 会话流式 API 错误（message.error 事件 → 对话流助手位置错误卡渲染 · 对齐 CC assistant API error 语义） */
export interface ApiFlowError {
  userMessageId?: string | null
  assistantMessageId?: string | null
  code?: string | null
  message: string
}

/** 会话运行状态（对齐后端 SessionStatusEvent.status：thinking/streaming/idle）。 */
export type AgentStatus = 'thinking' | 'streaming' | 'idle'

/**
 * [按会话键控] 重试提示态（后端 api_retry 事件驱动）。
 *
 * <p>at = 该状态写入时刻（ms）。后端两种 api_retry 载荷共用本结构：
 * <ul>
 *   <li>退避前：retryDelayMs = 本次等待时长 → 横幅倒计时；</li>
 *   <li>尝试发起前（retryDelayMs = 0）→ 横幅改为「已等待」正计时（长静默期也能看到第 N/10 次）。</li>
 * </ul>
 */
export interface RetryUiState {
  attempt?: number
  maxRetries?: number
  retryDelayMs?: number
  /** 客户端收到本状态的时刻（ms），用于「已等待」计时（不依赖服务端时钟） */
  at?: number
}

/**
 * [D 未送达上抛] 某个渠道的权限通知没送出去（后端 `ImSendResult` 非 SENT）。
 *
 * <p>典型：微信缺 {@code context_token} ⇒ 后端 SKIPPED（{@code IM_REPLY_TOKEN_MISSING}）。
 * <p>⛔ 语义上**不等于拒绝**：桌面这张卡照常等你点允许/拒绝，这里只是把
 * 「手机上收不到这条确认」告诉你。
 */
export interface PermissionDeliveryFailure {
  /** 平台（wechat / feishu / wecom / dingtalk） */
  channel?: string | null
  /** 对方展示名（哪个人/哪个群没收到） */
  peerName?: string | null
  /** 原因码（IM_REPLY_TOKEN_MISSING = 微信未激活） */
  reasonCode?: string | null
  /** 后端给的人类可读原因 */
  reason?: string | null
}

/** 权限请求（3 种 kind 归一化：message/bridge/channel）。 */
export interface PermissionRequestItem {  kind: 'message' | 'bridge' | 'channel'
  /** 来源会话 id（STOMP topic 归属 · 决策 sendPermissionResponse 路由目标） */
  sessionId: string
  requestId: string
  toolName: string
  description?: string | null
  /** 决策归因（WF-11 新契约 reason.reason 单字段串；兼容旧 reason.type/detail） */
  reason?: { type?: string; detail?: string; reason?: string } | null
  /** 危险命令警告（红/黄警示文案；空则正常弹窗） */
  warning?: string | null
  /** 原始 toolInput（AskUser questions 承载于 toolInput.questions）；透传，前端不解析结构 */
  toolInput?: unknown
  /** 是否 leader 收到的 worker 权限请求（reason.reason === 'leader_inbox'）· C1 队友请求标识 */
  isLeaderInbox?: boolean
  /** worker 名（后端补 workerName 字段后透传；未补前从 description 提取，可能为空）· C1 */
  workerName?: string | null
  /**
   * [2026-10-22 问答收敛] 事件携带的工具调用 id（requestId 通常相同）。
   * 回答后据此给对应工具卡打「已回答 · 等待结果」标记 —— tool_result 事件缺失时卡片不会停在「执行中」。
   */
  toolUseId?: string | null
  /** 服务端推送时间戳（毫秒 · 对齐 MessagePermissionRequestEvent.timestampMs · 等待时长基准） */
  timestampMs?: number
  /** worker 徽标颜色（leader inbox 请求 · 后端 #132 补 workerBadgeColor · 可 null 回落默认） */
  workerBadgeColor?: string | null
  /** 一键授权建议（后端 PermissionPromptDetails.suggestions）· 弹窗按 destination 渲染第三档，
   *  点选后**原样**回传 updatedPermissions（前端不做结构转换）。空/缺省 → 不渲染第三档。 */
  suggestions?: PermissionUpdate[] | null
  /** [Hook v2.1.325] PreToolUse permissionDisplay：自定义 ask 卡片文案（缺省走默认） */
  permissionDisplay?: { title?: string; description?: string; displayName?: string } | null
  /**
   * 桌面控制授权载荷（后端算好的应用清单 + 授权范围文案 + 被请求的额外能力）。
   * null/缺省 ⇒ 不是桌面控制请求（走普通 allow/deny 分支）。
   *
   * <p>⭐ 本字段在 `toPermissionItem`（useChatSocket.ts）里手抄 —— 那里是**手写字段清单**，
   * 漏抄**没有任何编译期约束**，且补拉路径与实时路径**共用**它 ⇒ 症状 = 切会话 / F5 后
   * 授权范围消失。改这份清单时务必同步抄本字段（已有单测锁死，见
   * front/src/api/__tests__/computerUseApproval.test.ts 与 useChatSocket.pendingReplay.test.tsx）。
   */
  computerUse?: ComputerUseApproval | null
  /** [V333 AFK] 启用倒计时时的总时长（毫秒）；缺省 = 不计时（默认）。 */
  afkTimeoutMs?: number | null
  /** [V333 AFK] 倒计时显示阈值（毫秒，剩余 ≤ 该值才显示剩余秒数）。 */
  afkCountdownMs?: number | null
  /**
   * [D 未送达上抛] 哪些渠道没把这条权限确认送出去（null/空 = 全部送达或没有渠道）。
   *
   * <p>只列**失败**的渠道（多渠道绑定时成功的不标）；未送达 ≠ 拒绝，卡片仍等你决策。
   */
  deliveryFailures?: PermissionDeliveryFailure[] | null
}

export interface ChatState {
  sessions: SessionDto[]
  messages: Record<string, ChatMessageDto[]>          // sessionId -> 历史消息（首屏尾页 + prepend 更早页 + 本地追加；created_at 序，只增不裁）
  /** [window-paging] 会话是否有更早历史（GET /messages/page hasMore · 列表顶部「加载更早」按钮显隐） */
  hasMore: Record<string, boolean>
  /** [trace-count] 会话消息总数（GET /messages/page total · DB sessions.messageCount 非 meta 口径）· 轨迹 tab 徽标全量 */
  msgTotals: Record<string, number>
  /** 本会话 agent 改动的文件（files.changed STOMP 事件 + GET /files 对账 → 右栏「文件」tab 真数据源 · 无改动 = []) */
  changedFiles: Record<string, SessionFile[]>
  /** 图片缓存：sessionId → id → {mediaType, base64}（重拉后按 imagePasteIds 批量拉图显示缩略图） */
  imageCache: Record<string, Record<string, { mediaType: string; base64: string }>>
  streams: Record<string, StreamBlock[]>              // sessionId -> 当前流式块列表（按 assistantMessageId 分轮）
  /** [流式性能 2026-09-09] 会话流式块「稳定顺序」镜像：sessionId -> blockId 顺序数组。
   *  与 streams[sid] 不同，本数组引用只在「块增/删/finalize/clear」时变化——content 追加不触碰它。
   *  渲染层（MessageList 顺序壳）订阅它获得稳定行序；每行内容订阅走 streamBlock()（块对象引用级）。 */
  streamOrder: Record<string, string[]>              // sessionId -> 流式块 id 顺序（稳定引用 · 块增删才换）
  /** [chat-switch-stream-align] 会话流式活动节拍：appendChunk/appendReasoning 每次成功更新 +1。
   *  供滚底订阅按会话隔离——只在本会话内容推进时才滚，避免「A 会话仍在打字、切到 B 查看时每帧把 B 的
   *  容器拉到底部」（对齐 deepseek：每个 Session 自带 notifier/follow，互不劫持）。 */
  streamTicks: Record<string, number>
  /** [流式渲染 2026-11-18] 会话「段形签名」：所有流式块的**段数之和**（思考 1 / 正文 1 / 工具 1）。
   *  只在「段首次出现」或块增删时变化，**纯文本增长不推进**。
   *
   *  <p>WHY：`streamTicks` 每帧 +1 ⇒ MessageList 整表每帧重渲（`visibleRows.map` + 每行
   *  `cleanReasoning` 全文正则）。对齐 dsh 的节点级订阅后，文本增长帧只让目标
   *  `StreamBlockRow` 重渲，整表 0 次。 */
  streamShape: Record<string, number>
  /** [snip-persist] 会话级被裁剪消息 id 集合（Snip 后前端标注「已裁剪」· 实时 STOMP + F5 boundary 解析合并） */
  snippedIds: Record<string, string[]>
  /** [排队行序 2026-10-23] 流式区到达序号（sessionId -> 已分配的最大号；0/缺省 = 本次页面内尚无实时行）。
   *  实时块建立 与 本轮中途追加的历史行 共用这一条序号（见 {@link LIVE_SEQ_BASE}），
   *  保证「消费的排队消息」落在已输出内容之后、后续输出之前。 */
  liveSeq: Record<string, number>

  conversationIds: Record<string, string>             // sessionId -> partial 压缩后新 conversationId（消息 row key 刷新）
  permissionQueue: PermissionRequestItem[]
  connection: 'idle' | 'connecting' | 'connected' | 'disconnected'
  agentStatus: AgentStatus
  /** [C6 · 停止键可见性] 服务端权威运行态（sessionId -> 该会话是否有服务端 run 存活）。
   *  与 agentStatus 的区别：agentStatus 是【全局单值】、只驱动状态点；本表【按会话键控】，
   *  是「要不要显示停止键」的第三路判据（见 utils/turnRunning.ts）。两个写入源：
   *  ① 载入 / 切会话 / 重连时 GET /sessions/{id}/running 重建 —— 这是 F5 后仍能看见停止键的唯一途径；
   *  ② session.status 事件实时翻转（thinking/streaming → true，idle → false）。 */
  serverRunning: Record<string, boolean>
  /** [按会话键控] 重试提示态（sessionId -> 该会话的 api_retry · 键不存在 = 该会话没在重试）。
   *  原先是「全局单值」：A 会话重试会显示在 B 会话上（用户实测「会话1 没回复、会话2 显示出来了」），
   *  且任一会话的 complete 会把别人的重试横幅清掉。后端 api_retry 走会话级 stream topic ⇒ 必须按键隔离
   *  （与 tokenWarning / compact / goal 同款）。读取侧一律取【当前会话】那一份。 */
  retry: Record<string, RetryUiState>
  /** [按会话键控] 压缩警告（sessionId -> token_warning 事件 · 键不存在 = 该会话无警告）。
   *  后端推的是会话级 topic（/topic/sessions/{sid}/token-warning）→ 原全局单字段会让 A 会话的
   *  上下文告警出现在 B（切会话无清理）。读取侧一律取【当前会话】那一份（selectTokenWarning）。 */
  tokenWarning: Record<string, TokenWarningEvent>
  /** [按会话键控] 压缩进度 UI 态（sessionId -> 进度 · 驱动该会话的 CompactProgressBar + Composer 发送键变停止）。
   *  同 tokenWarning：后端 compact-progress 是会话级 topic，本仓多会话并行 → 必须按键隔离，
   *  否则「A 压缩中切到 B」会显示 A 的进度、并把 B 的发送键变成停止（取消错会话）。 */
  compact: Record<string, CompactUiState>
  /** [goal V253 · 按会话键控] 目标（/goal）状态（sessionId -> 目标 · 键不存在 = 该会话无目标）。
   *  后端推的是会话级 topic（/topic/sessions/{sid}/goal）→ 与 compact / tokenWarning 同款必须按键隔离，
   *  否则「A 会话在追目标、切到 B」时 B 会显示 A 的目标。
   *  ⚠️ 展示层必须走 selectGoal(sessionId) 取值，**不要**直接读整张表（见 utils/turnRunning.ts 的同款约束）。 */
  goal: Record<string, GoalUiState>
  /** 会话 API 错误（message.error → 对话流错误卡 · key=sessionId） */
  apiErrors: Record<string, ApiFlowError[]>
  // actions
  setSessions: (s: SessionDto[]) => void
  /** files.changed 事件 / GET /files 对账 → 整表替换该会话改动文件（无改动传 []） */
  setChangedFiles: (sessionId: string, files: SessionFile[]) => void
  /** 会话 token/金额汇总实时更新（complete 事件 → 覆盖会话累计 · 底部 footer 展示） */
  updateSessionUsage: (sessionId: string, usage: { totalCostYuan?: number | null; totalTokens?: number | null }) => void
  setMessages: (sessionId: string, msgs: ChatMessageDto[]) => void
  /** [折叠显示 · 不再丢弃] 尾部【追加】消息（**不裁剪、不丢弃任何已加载轮**）。凡「在既有消息后接新消息」
   *  一律走本方法，不要自行 `setMessages([...prev, ...new])`（那条路会绕过 snippedIds 解析等口径）。
   *  与 setMessages 的区别：setMessages = 服务端整表替换（App 首屏 / 重拉）；
   *  appendMessages = 本地追加（只增，折叠由渲染层负责 —— 见 MessageList 的折叠行）。 */
  appendMessages: (sessionId: string, msgs: ChatMessageDto[]) => void
  /** [sm-boundary-reload] 服务端插入行（STOMP message.insert 事件 · 压缩 boundary / 跨会话通知行落库即推）：
   *  **id 幂等**（同 id 已存在 → 只补缺失元数据，不重复插）+ 新 id 插列表尾。与收尾重拉
   *  （setMessages 整表替换）天然收敛 —— 不产生重复行（对齐 addStopHookSummary 的幂等插入语义）。
   *  [peer-message] 同 id 补全只填空值/缺键，绝不覆盖完整行（见 mergeServerRowMetadata）。 */
  insertServerMessages: (sessionId: string, rows: ChatMessageDto[]) => void
  /** [snip-persist] 合并被裁剪消息 id（STOMP message.boundary 实时 → 会话 snippedIds） */
  markSnipped: (sessionId: string, ids: string[]) => void
  /** 合并图片缓存（重拉后 batch 拉图结果写入 · 覆盖同 id，保留其余）；超 IMAGE_CACHE_MAX_PER_SESSION
   *  按插入序淘汰最旧（近似 LRU）。 */
  setImageCache: (sessionId: string, images: Record<string, { mediaType: string; base64: string }>) => void
  removeMessage: (sessionId: string, messageId: string) => void
  /** 删除会话：清空该会话的消息 + 流式 + conversationId */
  clearSession: (sessionId: string) => void
  clearStream: (sessionId: string) => void
  setConversationId: (sessionId: string, conversationId: string) => void
  setConnection: (c: ChatState['connection']) => void
  setAgentStatus: (s: AgentStatus) => void
  /** [C6] 写该会话的服务端运行态（GET /running 重建 · session.status 事件翻转） */
  setServerRunning: (sessionId: string, running: boolean) => void
  /** 按轮次 id 惰性建流式块（chunk 到达时确保存在；同 id 复用最后块） */
  ensureStreamBlock: (sessionId: string, assistantMessageId: string, userMessageId?: string | null) => void
  appendChunk: (sessionId: string, assistantMessageId: string, delta: string) => void
  appendReasoning: (sessionId: string, assistantMessageId: string, reasoning: string) => void
  /** 契约 #6：回放推 tool_call → 按块 id 精确挂工具卡片；后端同源前 id 匹配不到则忽略（等后端统一 turnAssistantId 后精确归属） */
  addToolCall: (sessionId: string, assistantMessageId: string, tool: ToolCallDto) => void
  /** 契约 #6：tool_result 按 toolCallId 匹配卡片填 result/isError（跨块遍历） */
  fillToolResult: (sessionId: string, toolCallId: string, result: string | null, isError: boolean | null) => void
  /**
   * [2026-10-22 问答收敛 · 对齐 dsh question/resolved] 标记某工具调用「问答已回答、等待工具结果」。
   * 卡片据此显示「已回答 · 等待结果」而不是继续转圈；`tool_result` 到达时自动清除。
   */
  markToolAnswered: (sessionId: string, toolCallId: string) => void
  /** 清除「已回答」标记（tool_result 到达 / 手动收敛时调用；幂等） */
  clearToolAnswered: (toolCallId: string) => void
  /** toolCallId → { sessionId, ts } · 已回答但结果未到的工具调用 */
  answeredToolCalls: Record<string, { sessionId: string; ts: number }>
  /** message.usage（消息级完成、非 turn 终态）：按 assistantMessageId 定位块挂 usage/上下文快照
   *  （lastIndexOf 取最新轮）；找不到 no-op（纯工具轮无块 → 由下一条 assistant / complete 兜底） */
  applyMessageUsage: (sessionId: string, assistantMessageId: string | null | undefined, meta?: {
    usage?: MessageUsageDto | null
    contextTokensUsed?: number | null
    contextWindow?: number | null
    percentLeft?: number | null
    /** [D1 usage-source] 该条 usage 的来源标记（事件 source · 底部数字按来源过滤用） */
    usageSource?: string | null
    /** [V101] 该条 assistant 自身缓存命中率（0-1 比率 · 事件顶层 `cache_hit_rate`） */
    cacheHitRate?: number | null
  }) => void
  /** complete 收口：流式块转 assistant 消息（id=turnAssistantId · 与后端同源后即 DB 权威 id），清空流式块 */
  /** 块级流式收口 → 块转消息；meta 可选（complete 事件透传 reasoningDurationMs + token usage/cost/上下文快照，无则 null） */
  finalizeBlocks: (sessionId: string, meta?: {
    reasoningDurationMs?: number | null
    usage?: MessageUsageDto | null
    totalCostUsd?: number | null
    modelUsage?: Record<string, ModelUsageEntry> | null
    contextTokensUsed?: number | null
    percentLeft?: number | null
    /** F4 t/s 速度：解码耗时（ms · complete 事件 usage.decode_ms）→ 块消息 decodeMs */
    decodeMs?: number | null
    /** 模型上下文窗口（tokens · complete 事件 contextWindow）→ 块消息 contextWindow */
    contextWindow?: number | null
    /** [V101] **会话累计**缓存命中率（0-1 比率 · complete 事件顶层 `cache_hit_rate`）→ 块消息
     *  {@code sessionCacheHitRate}（底部「X%（累计）」取数源） */
    sessionCacheHitRate?: number | null
    /** complete 事件 userMessageId（DB 权威）：透传给块消息，覆盖可能缺失/错误的 streaming 块归属 */
    userMessageId?: string | null
  }) => void
  enqueuePermission: (req: PermissionRequestItem) => void
  dequeuePermission: (requestId: string) => void
  /**
   * [P0] 按**关联键**（{@code toolUseId ?? requestId}）清掉该会话的全部权限副本。
   *
   * <p>一次权限请求会下发 message / bridge / channel 三条事件，三者的 requestId 各不相同
   * （channel 短 ID、bridge UUID）⇒ 只按 requestId 结算会留下副本（卡片不消失、输入框锁死）。
   * 传 toolUseId 时清全部同 toolUseId 的副本；缺失时退回按 requestId 清（老事件）。
   */
  resolvePermission: (sessionId: string, toolUseId: string | null | undefined, requestId: string) => void
  /**
   * [D 未送达上抛] 给某个待审批卡片补上「哪些渠道没送出去」。
   *
   * <p>按 `toolUseId ?? requestId` 关联（后端 permission-delivery 事件携带）。
   * 找不到对应卡片 ⇒ 静默忽略（请求还没到 / 已结算）—— **绝不为它新建一条**
   * （那会凭空多出一张没有工具上下文的卡）。
   */
  setPermissionDeliveryFailures: (
    sessionId: string,
    toolUseId: string | null | undefined,
    requestId: string,
    failures: PermissionDeliveryFailure[],
  ) => void
  /** 按工具调用清掉该会话里同一 tool_useId 的全部权限项（message + bridge 双推的兜底清理） */
  clearPermissionByToolUse: (sessionId: string, toolUseId: string | null | undefined) => void
  expirePermission: (sessionId: string, requestId: string) => void
  /** 写/清某会话的重试提示；**只动该 sessionId 的键**（null = 清除该会话的重试提示）。 */
  setRetry: (sessionId: string, r: RetryUiState | null) => void
  /** 更新某会话的压缩警告（null = 清除该会话警告）；只影响该 sessionId 的键。 */
  setTokenWarning: (sessionId: string, w: TokenWarningEvent | null) => void
  /** 更新某会话的压缩进度 UI 态（compact-progress 事件经 reduceCompactTable 归一出完整状态后写入该会话的键；
   *  传 visible=false 隐藏横幅/恢复发送键）。 */
  setCompact: (sessionId: string, c: CompactUiState) => void
  /** 删除某会话的压缩进度键（完成态渐隐到期 / 删会话 · 不留残留键）。读取侧自动回落 EMPTY_COMPACT。 */
  clearCompact: (sessionId: string) => void
  /** [goal V253] 更新某会话的目标（/goal）状态（null = 该会话无目标 / 已清除）。
   *  只影响该 sessionId 的键（多会话并行各自独立）。 */
  setGoal: (sessionId: string, g: GoalUiState | null) => void
  /** message.error → 记录会话 API 错误（对话流错误卡） */
  addApiError: (sessionId: string, err: ApiFlowError) => void
  /** 清空会话 API 错误（新 user 消息发送时调用 · 错误卡属上一轮） */
  clearApiErrors: (sessionId: string) => void
  /** 后端推送的 user 消息（message.user）：isMeta=true/缺省 = cron/Ask 后台落库占位不显示（保 flow 顺序）；
   *  isMeta=false = 正式 user 气泡（含 busy-queued 排队插队注入）。按 id 幂等去重。 */
  /** 知识库问答引用：assistantMessageId → 引用项（RAG 在生成前推一次 'citations' 事件）。 */
  citations: Record<string, Record<string, CitationItem[]>>
  setCitations: (sessionId: string, assistantMessageId: string, items: CitationItem[]) => void
  appendMetaUser: (sessionId: string, id: string, content?: string | null, isMeta?: boolean) => void
  /** 实时插入 tool_use_summary 展示行（/topic/tasks 事件 · id 幂等 + userMessageId flow 锚定，防双通道重复） */
  addToolUseSummary: (sessionId: string, row: { id: string; content: string; userMessageId?: string | null }) => void
  /** [P2-15] 实时插入 Stop hook 摘要行（/topic/tasks 事件 · 元数据型展示行，不落库不进模型）。
   *  id 幂等；userMessageId flow 锚定同 addToolUseSummary。 */
  addStopHookSummary: (sessionId: string, row: { id: string; payload: StopHookSummaryPayload; userMessageId?: string | null }) => void
  /** [window-paging] 记录会话是否有更早历史（GET /messages/page hasMore · 顶部「加载更早」按钮显隐） */
  setHasMore: (sessionId: string, hasMore: boolean) => void
  /** [trace-count] 记录会话消息总数（GET /messages/page total · 轨迹 tab 徽标全量） */
  setMsgTotal: (sessionId: string, total: number) => void
  /** [window-paging] 向上翻页：更早一页 prepend 到该会话窗口头部（created_at 时序；幂等去重 overlap id；
   *  snip_boundary 并入 snippedIds 照常标注）+ 更新 hasMore */
  prependMessages: (sessionId: string, older: ChatMessageDto[], hasMore: boolean) => void
  /**
   * [折叠 = 真删 · 2026-11-02] 该会话**已被移出内存**的轮数（渲染层「⋯ 已折叠 N 轮对话」用）。
   *
   * <p>只统计**含真实用户提问**的整轮（{@link isUserTurnRow}）—— 与后端 `listTurns` 的分页单位同口径，
   * 展开时按这个数回退；窗口头部被截断的半轮不计入（否则每次裁剪/重拉都会把数字越加越大）。
   */
  foldedTurnCounts: Record<string, number>
  /**
   * [折叠 = 真删] 把内存裁剪到最近 `keepTurns` 轮（整轮，绝不切断），并把删掉的轮数累加进
   * {@link ChatState.foldedTurnCounts}，同时置 `hasMore=true`（本地就有更早历史可回拉）。
   *
   * <p>所有**追加入口**在写完 messages 后调用（{@link ChatState.appendMessages} /
   * {@link ChatState.insertServerMessages} / {@link ChatState.finalizeBlocks}）。
   *
   * @param sessionId  会话 id
   * @param keepTurns  保留轮数（缺省 {@link FOLD_DEFAULT_TURNS}）
   */
  pruneFoldedTurns: (sessionId: string, keepTurns?: number) => void
  /**
   * [折叠 = 真删] 展开：把后端重拉回来的更早一轮/几轮 prepend 进窗口，并**扣减**已折叠轮数。
   *
   * <p>⛔ 与 {@link ChatState.prependMessages} 的区别：后者是「加载更多」的通用 prepend（不改折叠计数），
   * 本方法专供「点折叠行」——调用方已向后端拉到数据，这里只负责把计数对齐。
   *
   * @param sessionId 会话 id
   * @param older     后端返回的更早消息（整轮）
   */
  revealOlderTurns: (sessionId: string, older: ChatMessageDto[]) => void
}

const createChatStoreCreator = () => create<ChatState>()((set) => ({
  sessions: [],
  messages: {},
  citations: {},
  hasMore: {},              // [window-paging] 会话是否有更早历史（GET /messages/page）
  msgTotals: {},            // [trace-count] 会话消息总数（GET /messages/page total · 轨迹徽标全量）
  changedFiles: {},
  imageCache: {},
  streams: {},
  streamOrder: {},         // [流式性能] 会话流式块稳定顺序（块增删才换引用 · content 追加不触碰）
  streamTicks: {},          // [chat-switch-stream-align] 会话流式活动节拍（appendChunk/Reasoning 递增 · 滚底按会话隔离）
  streamShape: {},          // [流式渲染] 段形签名（只在段首现/块增删变化 ⇒ 整表不因纯文本增长重渲）
  snippedIds: {},          // [snip-persist] 会话级被裁剪消息 id（Snip 后「已裁剪」角标）
  liveSeq: {},             // [排队行序] 流式区到达序号（实时块 + 本轮中途追加的行共用）
  foldedTurnCounts: {},    // [折叠 = 真删] 会话 -> 已移出内存的轮数（渲染层「已折叠 N 轮」）

  conversationIds: {},
  permissionQueue: [],
  // [2026-10-22 问答收敛] 已回答、等待 tool_result 的工具调用（toolCallId → 会话/时间）
  answeredToolCalls: {},
  connection: 'idle',
  agentStatus: 'idle',
  serverRunning: {},   // [C6] sessionId -> 服务端 run 存活（键缺失 = 未查过/未在跑 ⇒ 一律 false）
  retry: {},          // [按会话键控] sessionId -> 重试提示（键不存在 = 该会话没在重试）
  tokenWarning: {},   // [按会话键控] sessionId -> token_warning（键不存在 = 无警告）
  compact: {},        // [按会话键控] sessionId -> 压缩进度（键不存在 = 该会话无在飞压缩）
  goal: {},           // [goal V253 · 按会话键控] sessionId -> 目标（键不存在 = 该会话无目标）
  apiErrors: {},
  setSessions: (sessions) => set({ sessions }),
  setChangedFiles: (sessionId, files) => set((st) => ({
    changedFiles: { ...st.changedFiles, [sessionId]: files },
  })),
  updateSessionUsage: (sessionId, usage) => set((st) => ({
    sessions: st.sessions.map((s) => {
      if (s.id !== sessionId) return s
      const next = { ...s }
      // 只合并非 null：失败轮 complete（0 cost / 空 modelUsage）不得用 0/undefined 覆盖已持久化的会话累计
      if (usage.totalCostYuan != null) next.totalCostYuan = usage.totalCostYuan
      if (usage.totalTokens != null) next.totalTokens = usage.totalTokens
      return next
    }),
  })),
  setMessages: (sessionId, msgs) => set((st) => {
    // [snip-persist] F5 兜底：从 GET /messages 返回的 boundary 消息（ChatMessageDto.snipMetadata.removedUuids）
    //   解析被裁剪消息 id → 合并进 snippedIds（与 STOMP message.boundary 实时同集合，Message 组件统一按 id 标注「已裁剪」）
    const boundaryIds = collectRemovedUuids(msgs)
    let snippedIds = st.snippedIds
    if (boundaryIds.length) {
      const merged = Array.from(new Set([...(st.snippedIds[sessionId] ?? []), ...boundaryIds]))
      snippedIds = { ...st.snippedIds, [sessionId]: merged }
    }
    // setMessages 是【整表替换】而非追加路径：数据源是 App 首屏 / 重拉（最近 3 轮）或 partial-compact /
    //   trim 的归一化结果，头部可能是 compact 摘要/boundary 标记 → 整表照收、不做任何裁剪。
    //   凡本地「往尾部接消息」一律改用 appendMessages（见下），二者分工明确。
    //
    // [2026-11-01 修复「截图发送后不显示、F5 才出现」的第二条腿] 整表替换会把本地乐观气泡上的
    //   `imageData`（base64，DB 不存该字段）一起冲掉。而重拉可能发生在后端回写 `image_paste_ids`
    //   **之前**（实测建行→回写约 0.9s 间隔）—— 此时新行既无 imageData 也无 imagePasteIds ⇒ 图彻底消失，
    //   只能等下一次重拉（用户感知即「F5 才出现」）。故按 id 把本地已有的 imageData 续接到新行上：
    //   后端行已带 imagePasteIds 时不覆盖（读侧渠道优先，imageData 只是补位）。
    const prevMsgs = st.messages[sessionId] ?? []
    let merged = msgs
    if (prevMsgs.length > 0) {
      const imageDataById = new Map<string, NonNullable<ChatMessageDto['imageData']>>()
      for (const m of prevMsgs) {
        if (m.imageData?.length) imageDataById.set(m.id, m.imageData)
      }
      if (imageDataById.size > 0) {
        let patched = false
        merged = msgs.map((m) => {
          if (m.imageData?.length || (m.imagePasteIds?.length ?? 0) > 0) return m
          const keep = imageDataById.get(m.id)
          if (!keep) return m
          patched = true
          return { ...m, imageData: keep }
        })
        if (!patched) merged = msgs
      }
    }
    // [折叠 = 真删] 服务端整表替换 = 全新窗口（首屏 / 切会话 / 重拉）⇒ 折叠计数归零。
    //   ⛔ 不在这里再 prune：调用方已按 FOLD_DEFAULT_TURNS 取数（App.loadTailWindow），
    //   在此二次裁剪会把「用户刚展开的那几轮」重新删掉。
    return { messages: { ...st.messages, [sessionId]: merged }, snippedIds,
      foldedTurnCounts: { ...st.foldedTurnCounts, [sessionId]: 0 } }
  }),
  // [折叠显示 · 不再丢弃] 本地尾部追加：**只增不裁**。这是 App 三条追加路径
  //   （queue.drained 排队气泡 / away-summary 回插 / 发送成功乐观 user 气泡）的唯一入口。
  //   ⛔ 不在这里删最老轮 —— 用户 2026-10-29 裁定「不应该挤掉而是折叠显示」，折叠由渲染层实现。
  appendMessages: (sessionId, msgs) => set((st) => {
    if (!msgs?.length) return st
    // [排队行序] 本轮正在流式（queue.drained 消费排队消息就会走到这里）→ 盖流式区到达号，
    //   否则该 user 行会排到本轮已输出的实时内容之前。
    const { rows, liveSeq } = stampLiveRows(st, sessionId, msgs)
    const prev = st.messages[sessionId] ?? []
    // [id 幂等 · 2026-11-02 用户实测「同一轮内容整块重复十几次」]
    //   WHY：本入口此前**无 id 去重**（下方 insertServerMessages 的注释早已点出这条风险：
    //   「⛔ 不走 appendMessages —— 那条路无 id 去重（重拉/重放双通道会出重复行）」）。
    //   执行中若同一批行被追加两次（queue.drained 重复投递 / 乐观气泡与回放同一 id 各来一次），
    //   `messages` 里就有同 id 的两行 ⇒ 渲染层按 id 生成 row key，同 key 多行 ⇒
    //   **整块内容重复显示**，且轮次口径失效（同一提问被当成两轮）。
    //   语义与 finalizeBlocks 的 dupIdx 一致：已存在则**原地替换**（保位置、不重插）。
    const next = [...prev]
    for (const row of rows) {
      const dupIdx = row.id ? next.findIndex((m) => m.id === row.id) : -1
      if (dupIdx >= 0) next[dupIdx] = row
      else next.push(row)
    }
    // [折叠 = 真删] 追加后裁到最近 N 轮（内存真的释放，不只是不渲染）
    const { kept, droppedTurns } = pruneToTurns(next, FOLD_DEFAULT_TURNS)
    return {
      messages: { ...st.messages, [sessionId]: kept },
      liveSeq,
      foldedTurnCounts: droppedTurns > 0
        ? { ...st.foldedTurnCounts, [sessionId]: (st.foldedTurnCounts[sessionId] ?? 0) + droppedTurns }
        : st.foldedTurnCounts,
      hasMore: droppedTurns > 0 ? { ...st.hasMore, [sessionId]: true } : st.hasMore,
    }
  }),
  // [sm-boundary-reload] 服务端插入行（message.insert 事件 = 压缩 boundary / 跨会话通知行落库即推）：
  //   id 幂等 + 插列表尾。⛔ 不走 appendMessages —— 那条路无 id 去重（重拉/重放双通道会出重复行）。
  //   与重拉（setMessages 整表替换）天然收敛：同 id 只补元数据、不产生重复行。
  //   [peer-message] 通知行可能先到占位行再到完整行 ⇒ 同 id 不再是「直接跳过」（见 mergeServerRowMetadata）。
  insertServerMessages: (sessionId, rows) => set((st) => {
    if (!rows?.length) return st
    let msgs = st.messages[sessionId] ?? []
    let copy: ChatMessageDto[] | null = null
    const fresh: ChatMessageDto[] = []
    const freshIndexById = new Map<string, number>()
    for (const r of rows) {
      if (!r.id) continue
      const idx = msgs.findIndex((m) => m.id === r.id)
      if (idx >= 0) {
        // [peer-message] 同 id 已在列表（重拉已含 / 重复推送 / 占位行）：不再一律跳过，
        //   只做元数据补全（见 mergeServerRowMetadata）—— 重复推送时它返回原引用 = 真正幂等。
        const merged = mergeServerRowMetadata(msgs[idx]!, r)
        if (merged !== msgs[idx]) {
          if (copy == null) copy = [...msgs]
          copy[idx] = merged
          msgs = copy
        }
        continue
      }
      // 同一批 rows 内重复同 id：合并到**首个位置**（取更完整者），避免尾部插入两行。
      //   旧实现「先到先得」⇒ 先到的空占位会让后到的完整行被丢弃（UI 永远空通知）。
      const freshIdx = freshIndexById.get(r.id)
      if (freshIdx != null) {
        fresh[freshIdx] = mergeServerRowMetadata(fresh[freshIdx]!, r)
        continue
      }
      freshIndexById.set(r.id, fresh.length)
      fresh.push(r)
    }
    // 只有元数据补全、没有新行：不插尾、不裁剪（补元数据不该导致任何轮被移出内存）
    if (!fresh.length) {
      return copy == null ? st : { messages: { ...st.messages, [sessionId]: copy } }
    }
    // 插列表尾（当前点）：boundary/peer 行落库即最新时序，非 flow 锚定（无 userMessageId 归属）
    // [排队行序] 落库即推的行同样按「到达时刻」定位（本轮流式中到达 → 排在已输出内容之后）
    const stamped = stampLiveRows(st, sessionId, fresh)
    // [折叠 = 真删] 与 appendMessages 同一收口（2026-11-02 推翻「只增不裁」）
    const { kept, droppedTurns } = pruneToTurns([...msgs, ...stamped.rows], FOLD_DEFAULT_TURNS)
    return {
      messages: { ...st.messages, [sessionId]: kept },
      liveSeq: stamped.liveSeq,
      foldedTurnCounts: droppedTurns > 0
        ? { ...st.foldedTurnCounts, [sessionId]: (st.foldedTurnCounts[sessionId] ?? 0) + droppedTurns }
        : st.foldedTurnCounts,
      hasMore: droppedTurns > 0 ? { ...st.hasMore, [sessionId]: true } : st.hasMore,
    }
  }),
  /** [snip-persist] STOMP message.boundary 实时合并被裁剪消息 id（会话级 snippedIds） */
  markSnipped: (sessionId, ids) => set((st) => {
    if (!ids?.length) return st
    const merged = Array.from(new Set([...(st.snippedIds[sessionId] ?? []), ...ids]))
    return { snippedIds: { ...st.snippedIds, [sessionId]: merged } }
  }),
  // [图片缓存有界] 合并同 id（保留其余）后按会话封顶：超出 IMAGE_CACHE_MAX_PER_SESSION 按插入序
  //   淘汰最旧（近似 LRU）。WHY：原实现只合并从不删、无上限，base64 永不释放 → 删会话后仍驻留。
  setImageCache: (sessionId, images) => set((st) => {
    const merged = { ...(st.imageCache[sessionId] ?? {}), ...images }
    const ids = Object.keys(merged)
    if (ids.length <= IMAGE_CACHE_MAX_PER_SESSION) {
      return { imageCache: { ...st.imageCache, [sessionId]: merged } }
    }
    const kept = ids.slice(ids.length - IMAGE_CACHE_MAX_PER_SESSION)
    const next: Record<string, { mediaType: string; base64: string }> = {}
    for (const id of kept) next[id] = merged[id]
    return { imageCache: { ...st.imageCache, [sessionId]: next } }
  }),
  removeMessage: (sessionId, messageId) => set((st) => ({
    messages: {
      ...st.messages,
      [sessionId]: (st.messages[sessionId] ?? []).filter((m) => m.id !== messageId),
    },
  })),
  // 删除会话：清空该会话的【全部】会话级状态。原实现漏了 imageCache（base64 图片删会话后仍驻留
  //   → 内存泄漏）以及 hasMore/msgTotals/snippedIds/streamTicks（会话已删，这些键
  //   永远不会再被读，纯占内存）。此处按会话键逐个删除，保证删会话 = 该会话内存整体释放。
  clearSession: (sessionId) => set((st) => {
    const messages = { ...st.messages }
    const streams = { ...st.streams }
    const streamOrder = { ...st.streamOrder }
    const conversationIds = { ...st.conversationIds }
    const apiErrors = { ...st.apiErrors }
    const changedFiles = { ...st.changedFiles }
    const imageCache = { ...st.imageCache }
    const hasMore = { ...st.hasMore }
    const msgTotals = { ...st.msgTotals }
    const snippedIds = { ...st.snippedIds }
    const streamTicks = { ...st.streamTicks }
    const streamShape = { ...st.streamShape }
    // [按会话键控] 压缩进度 / 压缩警告也是会话级键：删会话一并释放（否则该键永不再被读，纯残留）
    const compact = { ...st.compact }
    const tokenWarning = { ...st.tokenWarning }
    // [goal V253] 目标态同属会话级键：删会话一并释放（会话 id 不复用，残留无意义）
    const goal = { ...st.goal }
    // [C6] 服务端运行态同属会话级键：删会话一并释放
    const serverRunning = { ...st.serverRunning }
    // [retry-per-session] 重试提示同属会话级键：删会话一并释放（否则删掉的会话重试横幅永不消失）
    const retryMap = { ...st.retry }
    // [排队行序] 流式区到达号也是会话级键：删会话一并释放（会话 id 不复用，残留无意义）
    const liveSeq = { ...st.liveSeq }
    delete messages[sessionId]
    delete streams[sessionId]
    delete streamOrder[sessionId]
    delete conversationIds[sessionId]
    delete apiErrors[sessionId]
    delete changedFiles[sessionId]
    delete imageCache[sessionId]
    delete hasMore[sessionId]
    delete msgTotals[sessionId]
    delete snippedIds[sessionId]
    delete streamTicks[sessionId]
    delete streamShape[sessionId]
    delete compact[sessionId]
    delete tokenWarning[sessionId]
    delete serverRunning[sessionId]
    delete retryMap[sessionId]
    delete liveSeq[sessionId]
    delete goal[sessionId]
    return { messages, streams, streamOrder, conversationIds, apiErrors, changedFiles, imageCache, hasMore, msgTotals, snippedIds, streamTicks, streamShape, compact, tokenWarning, serverRunning, retry: retryMap, liveSeq, goal }
  }),
  setConnection: (connection) => set({ connection }),
  setAgentStatus: (agentStatus) => set({ agentStatus }),
  // [C6] 服务端运行态按会话键控（多会话并行：A 在跑不得让 B 显示停止键）
  setServerRunning: (sessionId, running) => set((st) => ({
    serverRunning: { ...st.serverRunning, [sessionId]: running },
  })),
  ensureStreamBlock: (sessionId, assistantMessageId, userMessageId) => set((st) => {
    const blocks = st.streams[sessionId]
    const orderIds = st.streamOrder[sessionId] ?? []
    // [2026-10-29 重复渲染根因] 幂等判据必须是「**任意位置**已存在」，不能只看最后一块：
    //   最新轮递增时，同一 assistantMessageId 的 chunk 可能在「中间又建了新块」之后再次到达
    //   （last 已不是它）⇒ 旧实现会再 push 一个同 id ⇒ streamOrder 出现重复 id
    //   ⇒ 渲染两行同 key：多个 `N nexus`、思考块点击状态丢失（点开立刻被重建回去）。
    if (orderIds.includes(assistantMessageId)) {
      const bi = (blocks ?? []).findIndex((b) => b.assistantMessageId === assistantMessageId)
      if (bi >= 0 && !blocks![bi].userMessageId && userMessageId) {
        const next = [...(blocks ?? [])]
        next[bi] = { ...next[bi], userMessageId }
        return { streams: { ...st.streams, [sessionId]: next } }
      }
      return st
    }
    const last = blocks && blocks.length > 0 ? blocks[blocks.length - 1] : undefined
    console.debug('[esb]', { blockId: assistantMessageId?.slice(0, 12), uid: userMessageId, existing: last?.assistantMessageId?.slice(0, 12), existingUid: last?.userMessageId })
    if (last && last.assistantMessageId === assistantMessageId) {
      // 【冻结归属】块归属在【建立时确定】——首 chunk 到达时的 userMessageId（对应后端 DB 落库
      //   逐条推进的「位置」语义）。后续 chunk 不覆盖：排队消息 append 后 chunk 可能带新 id，
      //   若覆盖会让用户1 任务中途的工具块被错标排队 id（实时 ≠ DB 顺序的根因）。
      //   仅当建立时 userMessageId 缺失（首 chunk 未带）且后续首次带非空才回填（一次性），之后冻结。
      //   [流式性能] 回填只替换块对象（streams 数组引用可换），不触碰 streamOrder —— 行序稳定。
      if (!last.userMessageId && userMessageId) {
        const next = [...(blocks ?? [])]
        next[next.length - 1] = { ...last, userMessageId }
        return { streams: { ...st.streams, [sessionId]: next } }
      }
      return st
    }
    // [流式性能] 结构变更（新增块）：streams 追加 + streamOrder 追加同 id —— 渲染层订阅 streamOrder 感知新行。
    // [排队行序] 新建块 = 流式区取一次到达号（与中途追加的历史行共用同一条序号）。
    const n = (st.liveSeq[sessionId] ?? 0) + 1
    const nb: StreamBlock = {
      assistantMessageId, userMessageId: userMessageId ?? null, reasoning: '', content: '', toolCalls: [],
      // [思考耗时] 未开始思考 → 起止皆 null（首片 reasoning 记起点，正文/工具到达补终点）
      reasoningStartedAt: null, reasoningEndedAt: null,
      renderSeq: LIVE_SEQ_BASE + n,
    }
    return {
      streams: { ...st.streams, [sessionId]: [...(blocks ?? []), nb] },
      streamOrder: { ...st.streamOrder, [sessionId]: [...orderIds, assistantMessageId] },
      liveSeq: { ...st.liveSeq, [sessionId]: n },
    }
  }),
  appendChunk: (sessionId, assistantMessageId, delta) => set((st) => {
    const blocks = st.streams[sessionId]
    if (!blocks) return st
    const idx = blocks.map((b) => b.assistantMessageId).lastIndexOf(assistantMessageId)
    if (idx < 0) return st
    const next = [...blocks]
    const cur = next[idx]
    const firstContent = cur.content === ''
    next[idx] = {
      ...cur, content: cur.content + delta,
      // [段到达顺序] 正文首次到达才记一次（逐帧 append 不重复建数组）
      segOrder: cur.segOrder?.includes('content') ? cur.segOrder : [...(cur.segOrder ?? []), 'content'],
      // [思考耗时] 正文开始 = 思考阶段结束：仅在「已有思考且尚未收口」时补终点（不覆盖首片已记的值）
      reasoningEndedAt: cur.reasoning !== '' && cur.reasoningEndedAt == null ? Date.now() : cur.reasoningEndedAt,
    }
    return {
      streams: { ...st.streams, [sessionId]: next },
      streamTicks: { ...st.streamTicks, [sessionId]: (st.streamTicks[sessionId] ?? 0) + 1 },
      // 段形签名只在「正文段首次出现」推进（纯文本增长不推进 ⇒ 整表不重渲）
      ...(firstContent
        ? { streamShape: { ...st.streamShape, [sessionId]: (st.streamShape[sessionId] ?? 0) + 1 } }
        : {}),
    }
  }),
  appendReasoning: (sessionId, assistantMessageId, reasoning) => set((st) => {
    const blocks = st.streams[sessionId]
    if (!blocks) return st
    const idx = blocks.map((b) => b.assistantMessageId).lastIndexOf(assistantMessageId)
    if (idx < 0) return st
    const next = [...blocks]
    // [思考耗时] 首片记起点、每片刷「最近一次思考活动」；终点由正文/工具到达时补齐（见 appendChunk/addToolCall）
    const now = Date.now()
    const cur = next[idx]
    const firstReasoning = cur.reasoning === ''
    next[idx] = {
      ...cur, reasoning: cur.reasoning + reasoning,
      segOrder: cur.segOrder?.includes('reasoning') ? cur.segOrder : [...(cur.segOrder ?? []), 'reasoning'],
      reasoningStartedAt: cur.reasoningStartedAt ?? now, reasoningEndedAt: now,
    }
    return {
      streams: { ...st.streams, [sessionId]: next },
      streamTicks: { ...st.streamTicks, [sessionId]: (st.streamTicks[sessionId] ?? 0) + 1 },
      ...(firstReasoning
        ? { streamShape: { ...st.streamShape, [sessionId]: (st.streamShape[sessionId] ?? 0) + 1 } }
        : {}),
    }
  }),
  addToolCall: (sessionId, assistantMessageId, tool) => set((st) => {
    const blocks = st.streams[sessionId]
    if (!blocks) return st
    // 精确匹配块 id（后端同源前 tool_call.assistantMessageId=落库 id ≠ 流式 turnAssistantId → 忽略，
    //   避免工具卡片挂错轮；同源改造后自动精确归属）
    const idx = blocks.map((b) => b.assistantMessageId).lastIndexOf(assistantMessageId)
    if (idx < 0) return st
    const next = [...blocks]
    const cur = next[idx]
    // [2026-12-01 同 id 幂等] ACP 等运行时会就同一个 toolCallId 重发 tool_call（状态推进 /
    //   参数补全）。同 id 必须原地更新（只补缺字段），⛔ 不能 append —— 否则同一命令在
    //   气泡里出现多张卡（主代理显示错乱的表现之一）。
    const dupIdx = tool.id ? cur.toolCalls.findIndex((t) => t.id === tool.id) : -1
    if (dupIdx >= 0) {
      const dup = cur.toolCalls[dupIdx]
      const tcs = [...cur.toolCalls]
      tcs[dupIdx] = {
        ...dup,
        name: tool.name ?? dup.name,
        arguments: tool.arguments ?? dup.arguments,
        result: tool.result ?? dup.result,
        isError: tool.isError ?? dup.isError,
      }
      next[idx] = { ...cur, toolCalls: tcs }
      return { streams: { ...st.streams, [sessionId]: next } }
    }
    const firstTool = cur.toolCalls.length === 0
    next[idx] = {
      ...cur, toolCalls: [...cur.toolCalls, tool],
      segOrder: cur.segOrder?.includes('tools') ? cur.segOrder : [...(cur.segOrder ?? []), 'tools'],
      // [思考耗时] 工具调用到达 = 思考阶段结束（同上：仅补一次，不覆盖已有值）
      reasoningEndedAt: cur.reasoning !== '' && cur.reasoningEndedAt == null ? Date.now() : cur.reasoningEndedAt,
    }
    return {
      streams: { ...st.streams, [sessionId]: next },
      // 工具段首次出现才推进段形签名（后续工具增加不改变段数 ⇒ 不触发整表）
      ...(firstTool
        ? { streamShape: { ...st.streamShape, [sessionId]: (st.streamShape[sessionId] ?? 0) + 1 } }
        : {}),
    }
  }),
  fillToolResult: (sessionId, toolCallId, result, isError) => set((st) => {
    // [2026-10-22 问答收敛] 工具结果到达 ⇒ 清除「已回答」标记（无论块是否还在：块已收口时也要清）
    let answeredCleared = st.answeredToolCalls
    if (st.answeredToolCalls[toolCallId] != null) {
      answeredCleared = { ...st.answeredToolCalls }
      delete answeredCleared[toolCallId]
    }
    const blocks = st.streams[sessionId]
    if (!blocks) return answeredCleared === st.answeredToolCalls ? st : { answeredToolCalls: answeredCleared }
    let changed = false
    const next = blocks.map((b) => {
      const ti = b.toolCalls.findIndex((t) => t.id === toolCallId)
      if (ti < 0) return b
      changed = true
      const tc = [...b.toolCalls]
      tc[ti] = { ...tc[ti], result: result ?? tc[ti].result, isError: isError ?? tc[ti].isError }
      return { ...b, toolCalls: tc }
    })
    if (!changed) return answeredCleared === st.answeredToolCalls ? st : { answeredToolCalls: answeredCleared }
    return { streams: { ...st.streams, [sessionId]: next }, answeredToolCalls: answeredCleared }
  }),
  markToolAnswered: (sessionId, toolCallId) => set((st) => {
    if (!toolCallId) return st
    return { answeredToolCalls: { ...st.answeredToolCalls, [toolCallId]: { sessionId, ts: Date.now() } } }
  }),
  clearToolAnswered: (toolCallId) => set((st) => {
    if (toolCallId == null || st.answeredToolCalls[toolCallId] == null) return st
    const next = { ...st.answeredToolCalls }
    delete next[toolCallId]
    return { answeredToolCalls: next }
  }),
  applyMessageUsage: (sessionId, assistantMessageId, meta = {}) => set((st) => {
    // message.usage（消息级完成）：按块 id 定位挂 usage/上下文快照。lastIndexOf 取最新轮；
    //   null id / 匹配不到（纯工具轮该条 assistant 无文本块，或 complete 已清流）→ no-op 不崩溃，
    //   由下一条 assistant message.usage / turn 末 complete meta 兜底。
    if (!assistantMessageId) return st
    const blocks = st.streams[sessionId]
    if (!blocks || blocks.length === 0) return st
    const idx = blocks.map((b) => b.assistantMessageId).lastIndexOf(assistantMessageId)
    if (idx < 0) return st
    const next = [...blocks]
    next[idx] = {
      ...next[idx],
      usage: meta.usage ?? next[idx].usage,
      contextTokensUsed: meta.contextTokensUsed ?? next[idx].contextTokensUsed,
      contextWindow: meta.contextWindow ?? next[idx].contextWindow,
      percentLeft: meta.percentLeft ?? next[idx].percentLeft,
      // [D1 usage-source] 来源随 usage 挂载（缺省 undefined = 按用户来源计，见 isUserUsageSource）
      usageSource: meta.usageSource ?? next[idx].usageSource,
      // [V101] 该条自身命中率（事件顶层 cache_hit_rate · 仅实时事件有 → 缺省保持 undefined = 不显示）
      cacheHitRate: meta.cacheHitRate ?? next[idx].cacheHitRate,
    }
    return { streams: { ...st.streams, [sessionId]: next } }
  }),
  finalizeBlocks: (sessionId, meta = {}) => set((st) => {
    const blocks = st.streams[sessionId]
    if (!blocks || blocks.length === 0) return st
    const msgs = st.messages[sessionId] ?? []
    // 块 → assistant 消息：id = turnAssistantId（后端落库同源后即 DB 权威 id，前端免重拉）。
    //   时间戳/思考耗时补丁：块消息补 createdAt（回落 formatMsgTime → HH:MM）· reasoningDurationMs
    //   由 complete 事件透传（无重拉时消息才不缺这两项时间展示）。
    //   token usage/cost/上下文快照同样由 complete 事件透传（契约：真实 usage + 会话累计花费）。
    const now = new Date().toISOString()
    const blockMsgs: ChatMessageDto[] = blocks.map((b) => ({
      id: b.assistantMessageId, sessionId, role: 'assistant', author: 'nexus',
      content: b.content || null, reasoning: b.reasoning || null,
      toolCalls: b.toolCalls.length > 0 ? b.toolCalls : null,
      finishReason: null, inputTokens: null, outputTokens: null, reasoningDurationMs: meta.reasoningDurationMs ?? null,
      time: null, createdAt: now, toolCallId: null, assistantMessageId: b.assistantMessageId,
      userMessageId: b.userMessageId ?? null, subtype: null, isMeta: false, isApiErrorMessage: false,
      apiError: null, error: null, errorDetails: null, matchedRule: null,
      // 逐块优先：块内 usage/上下文快照（message.usage 实时挂载）→ 回落 complete meta
      //   （turn 累计 usage 只兜底纯工具轮/旧后端无 message.usage 的块）
      usage: b.usage ?? meta.usage ?? null,
      // [D1 usage-source] 来源随块转消息（底部数字按来源过滤；complete meta 无来源字段 → 缺省 undefined = user）
      usageSource: b.usageSource ?? null, totalCostUsd: meta.totalCostUsd ?? null,
      modelUsage: meta.modelUsage ?? null,
      contextTokensUsed: b.contextTokensUsed ?? meta.contextTokensUsed ?? null,
      percentLeft: b.percentLeft ?? meta.percentLeft ?? null,
      decodeMs: b.usage?.decode_ms ?? meta.decodeMs ?? null,
      contextWindow: b.contextWindow ?? meta.contextWindow ?? null,
      // [V101] 命中率两口径分开带：本回合 = 该块自身（message.usage 事件）；累计 = complete 事件（会话级）
      cacheHitRate: b.cacheHitRate ?? null,
      sessionCacheHitRate: meta.sessionCacheHitRate ?? null,
      // [排队行序] 块转消息必须**继承块的到达号**：否则 finalize 后排在本轮中途追加的
      //   排队 user 行之后（或按位次掉回前面），实时序 ≠ 落库序。
      renderSeq: b.renderSeq,
    }))
    // 按 flow 插回（根治「排队消息实时顺序错乱」）：不尾部 append —— 对每个块按其归属的
    //   userMessageId，插入 messages 中最后一条同 flow 消息之后。否则 streaming 里早于排队消息
    //   的 assistant 块（跨轮未落库）会在 complete 时被排到排队消息之后 → 实时 ≠ DB 顺序。
    const ordered = [...msgs]
    for (const bm of blockMsgs) {
      // [cron 去重] 幂等：同 assistantMessageId 已存在（resume 重拉 / 历史已含本块）→ 替换不重插，
      //   根治 cron idle resume + 流式块 + 重拉双通道导致的同一条 assistant 消息重复显示
      const dupIdx = ordered.findIndex((m) => m.id != null && bm.id != null && m.id === bm.id)
      if (dupIdx >= 0) {
        ordered[dupIdx] = bm
        continue
      }
      const flowKey = bm.userMessageId ?? bm.id
      // 找 messages 中最后一条同 flow 的消息（含刚插入的 blockMsgs —— 用累进 ordered 定位）
      let insertAt = ordered.length
      for (let i = ordered.length - 1; i >= 0; i--) {
        if ((ordered[i].userMessageId ?? ordered[i].id) === flowKey) { insertAt = i + 1; break }
      }
      ordered.splice(insertAt, 0, bm)
    }
    const { [sessionId]: _drop, ...rest } = st.streams
    const { [sessionId]: _dropOrder, ...restOrder } = st.streamOrder
    const { [sessionId]: _dropShape, ...restShape } = st.streamShape
    // [折叠 = 真删] 块转消息也是追加路径 → 同一收口
    const { kept, droppedTurns } = pruneToTurns(ordered, FOLD_DEFAULT_TURNS)
    return {
      streams: rest,
      streamOrder: restOrder,
      streamShape: restShape,
      messages: { ...st.messages, [sessionId]: kept },
      foldedTurnCounts: droppedTurns > 0
        ? { ...st.foldedTurnCounts, [sessionId]: (st.foldedTurnCounts[sessionId] ?? 0) + droppedTurns }
        : st.foldedTurnCounts,
      hasMore: droppedTurns > 0 ? { ...st.hasMore, [sessionId]: true } : st.hasMore,
    }
  }),
  clearStream: (sessionId) => set((st) => {
    const { [sessionId]: _drop, ...rest } = st.streams
    const { [sessionId]: _dropOrder, ...restOrder } = st.streamOrder
    const { [sessionId]: _dropShape, ...restShape } = st.streamShape
    return { streams: rest, streamOrder: restOrder, streamShape: restShape }
  }),
  setConversationId: (sessionId, conversationId) => set((st) => ({
    conversationIds: { ...st.conversationIds, [sessionId]: conversationId },
  })),
  // [同一 tool_use 只保留一条 · 2026-11-15] 后端对同一个工具调用会推 **多条** 权限事件
  //   （message = AskUser/权限面板，bridge = racer，channel = 渠道中继）；三条 requestId 各不相同，
  //   回答时按 requestId 只能删掉被回答的那条 ⇒ 其余副本永久留在队列 ⇒ `pendingSessionIds` 常亮，
  //   卡片不消失、输入框锁死（真机症状：连点两次「允许」才消失）。
  //   规则：关联键 = `toolUseId ?? requestId`（toolUseId 是三条通道共用的同一个工具调用 id，
  //   老事件缺该字段 ⇒ 退回 requestId）—— 同 sessionId + 同关联键在队列里**恒为 1 条**：
  //     · 已有 message 时，后到的 bridge/channel 副本直接丢弃（message 最完整）；
  //     · 无 message 时，后到的副本替换前一条（最后一个可用）。
  enqueuePermission: (req) => set((st) => {
    const corr = (r: PermissionRequestItem) => r.toolUseId ?? r.requestId
    const reqKey = corr(req)
    const sameCall = (r: PermissionRequestItem) =>
      r.sessionId === req.sessionId && corr(r) === reqKey
    const existing = st.permissionQueue.filter(sameCall)
    // 已有 message（最完整）且新来的是 bridge/channel ⇒ 丢弃新副本，队列里恒为 1 条。
    if (req.kind !== 'message' && existing.some(r => r.kind === 'message')) return st
    // 其余：用本条替换同名全部副本（message 来则顶掉全部；无 message 时非 message 单条替换）。
    return { permissionQueue: [...st.permissionQueue.filter(r => !sameCall(r)), req] }
  }),
  dequeuePermission: (requestId) => set((st) => ({ permissionQueue: st.permissionQueue.filter(r => r.requestId !== requestId) })),
  // [P0] 结算：按关联键清掉该会话的**全部副本**（桌面/渠道/Stop 三路径共用）。
  //   切会话不误伤：只动 sessionId 命中的项（topic 已按会话隔离，这里再兜一层）。
  resolvePermission: (sessionId, toolUseId, requestId) => set((st) => {
    const key = toolUseId ?? requestId
    if (!sessionId || !key) return st
    return {
      permissionQueue: st.permissionQueue.filter(r =>
        !(r.sessionId === sessionId && (r.toolUseId ?? r.requestId) === key)),
    }
  }),
  // [D 未送达上抛] 只更新已存在的卡片（找不到就忽略，⛔ 不新建）。
  setPermissionDeliveryFailures: (sessionId, toolUseId, requestId, failures) => set((st) => {
    const key = toolUseId ?? requestId
    if (!sessionId || !key || !failures || failures.length === 0) return st
    const idx = st.permissionQueue.findIndex(r =>
      r.sessionId === sessionId && (r.toolUseId ?? r.requestId) === key)
    if (idx < 0) return st
    const next = st.permissionQueue.slice()
    next[idx] = { ...next[idx], deliveryFailures: failures }
    return { permissionQueue: next }
  }),
  // 兜底：回答某条请求后，把**同一工具调用**的其余权限项一并清掉（message 与 bridge 的
  //   requestId 不同，只按 requestId 删会留下另一条 ⇒ 左栏黄点常亮）。
  //   toolUseId 缺失 ⇒ 不动队列（⛔ 不能按 sessionId 清，会把别的等待中请求一起抹掉）。
  clearPermissionByToolUse: (sessionId, toolUseId) => set((st) => ({
    permissionQueue: toolUseId
      ? st.permissionQueue.filter(r => !(r.sessionId === sessionId && r.toolUseId === toolUseId))
      : st.permissionQueue,
  })),
  expirePermission: (sessionId, requestId) => set((st) => {
    const req = st.permissionQueue.find(r => r.requestId === requestId)
    if (!req) return st
    const msgs = st.messages[sessionId] ?? []
    return {
      permissionQueue: st.permissionQueue.filter(r => r.requestId !== requestId),
      // [折叠显示 · 不再丢弃] 超时留痕也是追加路径 → 只增不裁
      messages: { ...st.messages, [sessionId]: [...msgs, {
        id: `perm-${requestId}`, sessionId, role: 'system', author: 'system',
        content: `工具 ${req.toolName} 请求权限，已超时（自动拒绝）`,
        reasoning: null, toolCalls: null, finishReason: null, inputTokens: null, outputTokens: null,
        reasoningDurationMs: null, time: null, toolCallId: null, assistantMessageId: null, subtype: 'permission_timeout',
        isMeta: false, isApiErrorMessage: false, apiError: null, error: null, errorDetails: null, matchedRule: null,
      }] },
    }
  }),
  // [按会话键控] 只写该 sessionId 的键；null = 删键（绝不触碰其它会话的那一份）
  setRetry: (sessionId, retry) => set((st) => {
    const next = { ...st.retry }
    if (retry == null) delete next[sessionId]
    else next[sessionId] = retry
    return { retry: next }
  }),
  // [按会话键控] 只写该 sessionId 的键，绝不触碰其它会话的那一份（多会话并行各自独立）
  setTokenWarning: (sessionId, w) => set((st) => {
    const tokenWarning = { ...st.tokenWarning }
    if (w == null) delete tokenWarning[sessionId]
    else tokenWarning[sessionId] = w
    return { tokenWarning }
  }),
  // [按会话键控] 整表写入该会话的进度态（由 reduceCompactEvent 产出完整状态 → 不做字段级 ?? 合并，
  //   避免「compact_start 想清掉上一阶段 hookType 却被 ?? 保留」的歧义）
  setCompact: (sessionId, c) => set((st) => ({
    compact: { ...st.compact, [sessionId]: c },
  })),
  clearCompact: (sessionId) => set((st) => {
    if (!st.compact[sessionId]) return st
    const { [sessionId]: _drop, ...rest } = st.compact
    return { compact: rest }
  }),
  // [goal V253 · 按会话键控] 目标（/goal）状态。
  //   null → 删该会话的键（目标已清除 / 达成后淡出完毕）；非 null → 覆盖该会话那一份。
  //   ⚠️ 绝不触碰其它会话的键（多会话并行各自独立 —— 同 compact / tokenWarning 的铁律）。
  setGoal: (sessionId, g) => set((st) => {
    const goal = { ...st.goal }
    if (g == null) delete goal[sessionId]
    else goal[sessionId] = g
    return { goal }
  }),
  addApiError: (sessionId, err) => set((st) => ({
    apiErrors: { ...st.apiErrors, [sessionId]: [...(st.apiErrors[sessionId] ?? []), err] },
  })),
  clearApiErrors: (sessionId) => set((st) => {
    if (!st.apiErrors[sessionId]) return st
    const { [sessionId]: _drop, ...rest } = st.apiErrors
    return { apiErrors: rest }
  }),
  setCitations: (sessionId, assistantMessageId, items) => set((st) => ({
    citations: {
      ...st.citations,
      [sessionId]: { ...(st.citations[sessionId] ?? {}), [assistantMessageId]: items },
    },
  })),
  appendMetaUser: (sessionId, id, content, isMeta = true) => set((st) => {
    const msgs = st.messages[sessionId] ?? []
    // 幂等：同 id 已存在（重拉/重复推送）不重复插入
    if (msgs.some((m) => m.id === id)) return st
    const now = new Date().toISOString()
    const metaMsg: ChatMessageDto = {
      id, sessionId, role: 'user', author: 'user', content: content ?? null,
      reasoning: null, toolCalls: null, finishReason: null, inputTokens: null,
      outputTokens: null, reasoningDurationMs: null, time: null, createdAt: now,
      toolCallId: null, assistantMessageId: null, userMessageId: id, subtype: null,
      isMeta, isApiErrorMessage: false, apiError: null, error: null,
      errorDetails: null, matchedRule: null,
    }
    // [排队行序] 本轮有实时块 → 同 appendMessages 盖流式区到达号（busy 排队 message.user 走这里）
    const stamped = stampLiveRows(st, sessionId, [metaMsg])
    // [折叠显示 · 不再丢弃] 追加路径只增不裁
    return {
      messages: { ...st.messages, [sessionId]: [...msgs, ...stamped.rows] },
      liveSeq: stamped.liveSeq,
    }
  }),
  addToolUseSummary: (sessionId, { id, content, userMessageId }) => set((st) => {
    const msgs = st.messages[sessionId] ?? []
    // 幂等：同 id 已存在（/topic/tasks 与 GET 重拉双通道）不重复插
    if (msgs.some((m) => m.id === id)) return st
    const flowKey = userMessageId ?? id
    const summaryRow: ChatMessageDto = {
      id, sessionId, role: 'user', author: 'attachment', content,
      reasoning: null, toolCalls: null, finishReason: null, inputTokens: null,
      outputTokens: null, reasoningDurationMs: null, time: null, createdAt: new Date().toISOString(),
      toolCallId: null, assistantMessageId: null, userMessageId: flowKey, subtype: 'tool_use_summary',
      isMeta: true, isApiErrorMessage: false, apiError: null, error: null,
      errorDetails: null, matchedRule: null,
    }
    // flow 锚定：插到 messages 中该 flow 最后一条之后；找不到同 flow 则队尾追加
    let insertAt = msgs.length
    for (let i = msgs.length - 1; i >= 0; i--) {
      const key = msgs[i].userMessageId ?? msgs[i].id
      if (key === flowKey) { insertAt = i + 1; break }
    }
    const next = [...msgs]
    next.splice(insertAt, 0, summaryRow)
    // [折叠显示 · 不再丢弃] 追加路径只增不裁
    return { messages: { ...st.messages, [sessionId]: next } }
  }),
  // [P2-15] Stop hook 摘要实时行（/topic/tasks 事件）：元数据型内容（hook 计数/错误/阻止原因）→
  //   行内挂 payload（不是正文），MessageList 走独立摘要行渲染分支（不得当普通气泡）。
  //   isMeta=true（非对话消息：不进计数徽标 / 不进 pivot 候选）；放行靠 MessageList groups 的
  //   展示行豁免（与 tool_use_summary 同款）。不落库 → F5 后该行消失（对齐后端 @JsonIgnore 本地通道）。
  addStopHookSummary: (sessionId, { id, payload, userMessageId }) => set((st) => {
    const msgs = st.messages[sessionId] ?? []
    // 幂等：同 id 已存在不重复插（drain 批量出站/重放场景）
    if (msgs.some((m) => m.id === id)) return st
    const flowKey = userMessageId ?? id
    const row: ChatMessageDto = {
      id, sessionId, role: 'system', author: 'system', content: '',
      reasoning: null, toolCalls: null, finishReason: null, inputTokens: null,
      outputTokens: null, reasoningDurationMs: null, time: null, createdAt: new Date().toISOString(),
      toolCallId: null, assistantMessageId: null, userMessageId: flowKey, subtype: 'stop_hook_summary',
      isMeta: true, isApiErrorMessage: false, apiError: null, error: null,
      errorDetails: null, matchedRule: null, stopHookSummary: payload,
    }
    // flow 锚定：插到 messages 中该 flow 最后一条之后；找不到同 flow 则队尾追加
    let insertAt = msgs.length
    for (let i = msgs.length - 1; i >= 0; i--) {
      const key = msgs[i].userMessageId ?? msgs[i].id
      if (key === flowKey) { insertAt = i + 1; break }
    }
    const next = [...msgs]
    next.splice(insertAt, 0, row)
    // [折叠显示 · 不再丢弃] 追加路径只增不裁
    return { messages: { ...st.messages, [sessionId]: next } }
  }),
  setHasMore: (sessionId, hasMore) => set((st) => ({
    hasMore: { ...st.hasMore, [sessionId]: hasMore },
  })),
  setMsgTotal: (sessionId, total) => set((st) => ({
    msgTotals: { ...st.msgTotals, [sessionId]: total },
  })),
  prependMessages: (sessionId, older, hasMore) => set((st) => {
    const existing = st.messages[sessionId] ?? []
    const existingIds = new Set(existing.map((m) => m.id))
    const fresh = (older ?? []).filter((m) => m && m.id && !existingIds.has(m.id))
    // [snip-persist] 前页若含 snip_boundary → 并入 snippedIds（照常标注「已裁剪」）
    const boundaryIds = collectRemovedUuids(fresh)
    const snippedIds = boundaryIds.length
      ? { ...st.snippedIds, [sessionId]: Array.from(new Set([...(st.snippedIds[sessionId] ?? []), ...boundaryIds])) }
      : st.snippedIds
    // 头部 unshift：older 更早 → 拼在 existing 前保持 created_at 时序（overlap id 以 existing 为准）
    const merged = fresh.length === 0 ? existing : [...fresh, ...existing]
    // prepend 是【用户显式行为】，此处**不施加任何轮窗口裁剪** —— 更早页原样进窗口头部。
    //   [折叠显示 · 不再丢弃] 追加路径同样不裁（见本文件头注释）：已加载的轮只增不减，
    //   「默认只显示最近 3 轮」由渲染层的折叠行表达（MessageList）。
    return {
      messages: { ...st.messages, [sessionId]: merged },
      snippedIds,
      hasMore: { ...st.hasMore, [sessionId]: hasMore },
    }
  }),
  // [折叠 = 真删 · 2026-11-02] 显式裁剪（供需要主动收口的调用方 / 测试直接用）
  pruneFoldedTurns: (sessionId, keepTurns = FOLD_DEFAULT_TURNS) => set((st) => {
    const msgs = st.messages[sessionId] ?? []
    const { kept, droppedTurns } = pruneToTurns(msgs, keepTurns)
    if (droppedTurns === 0) return st
    return {
      messages: { ...st.messages, [sessionId]: kept },
      foldedTurnCounts: { ...st.foldedTurnCounts, [sessionId]: (st.foldedTurnCounts[sessionId] ?? 0) + droppedTurns },
      hasMore: { ...st.hasMore, [sessionId]: true },
    }
  }),
  // [折叠 = 真删] 展开折叠行：后端拉回更早的轮 → prepend + 扣减折叠计数
  revealOlderTurns: (sessionId, older) => set((st) => {
    const existing = st.messages[sessionId] ?? []
    const existingIds = new Set(existing.map((m) => m.id))
    const fresh = (older ?? []).filter((m) => m && m.id && !existingIds.has(m.id))
    if (fresh.length === 0) return st
    const gained = new Set(fresh.filter(isUserTurnRow).map((m) => m.id)).size
    const prevCount = st.foldedTurnCounts[sessionId] ?? 0
    return {
      messages: { ...st.messages, [sessionId]: [...fresh, ...existing] },
      snippedIds: (() => {
        const boundaryIds = collectRemovedUuids(fresh)
        if (boundaryIds.length === 0) return st.snippedIds
        return { ...st.snippedIds, [sessionId]: Array.from(new Set([...(st.snippedIds[sessionId] ?? []), ...boundaryIds])) }
      })(),
      foldedTurnCounts: { ...st.foldedTurnCounts, [sessionId]: Math.max(0, prevCount - gained) },
    }
  }),
}))

export const useChatStore = createChatStoreCreator()

/** 测试用：返回独立 store 实例（避免测试间状态泄漏）。生产用 useChatStore 单例。 */
export function createChatStore() { return createChatStoreCreator() }

// ── [流式性能 2026-09-09] 渲染层稳定订阅访问器（对齐 deepseek-harness：order 与 content 解耦）──
// 模块级稳定空数组：streamOrder[sid] 缺省时回落同引用，避免 selector `?? []` 每次新引用触发 uSES 无限重渲。
const EMPTY_STREAM_IDS: string[] = []

/**
 * 订阅「某会话流式块 id 顺序」——引用只在块增/删/finalize/clear 时变化。
 * content 追加（appendChunk/appendReasoning/toolCalls/usage）不触碰 → 订阅方（MessageList 顺序壳）不被内容推进重渲。
 * 用法：`useChatStore(selectStreamIds(sessionId))`。
 */
export function selectStreamIds(sessionId: string | null): (s: ChatState) => string[] {
  return (s) => (sessionId ? (s.streamOrder[sessionId] ?? EMPTY_STREAM_IDS) : EMPTY_STREAM_IDS)
}

/**
 * 订阅「某流式块当前对象」——append 后该块是新对象 → 只有订阅自己的行重渲；其余行 selector 返回同引用被 bail。
 * 用法：`useChatStore(selectStreamBlock(sessionId, blockId))`。
 */
export function selectStreamBlock(sessionId: string | null, blockId: string | null): (s: ChatState) => StreamBlock | undefined {
  return (s) => (sessionId && blockId ? s.streams[sessionId]?.find((b) => b.assistantMessageId === blockId) : undefined)
}

// ── [多会话隔离 2026-09-11] 会话级 UI 态（压缩进度 / 压缩警告）按 sid 读取 ──
// 渲染侧唯一入口：只读【当前活动会话】的那一份，键不存在回落稳定空态（EMPTY_COMPACT / null）。
// WHY 强制走访问器：直接读 s.compact / s.tokenWarning 会拿到整张表，任何「忘了按会话过滤」的写法
//   都会复现原全局单例 bug（A 的进度/告警出现在 B）。

/**
 * 订阅「某会话的压缩进度 UI 态」。键不存在 → EMPTY_COMPACT（模块级同引用，避免无谓重渲）。
 * 用法：`useChatStore(selectCompact(activeSessionId))`；`compact.visible` 才渲染横幅。
 */
export function selectCompact(sessionId: string | null | undefined): (s: ChatState) => CompactUiState {
  return (s) => (sessionId ? (s.compact[sessionId] ?? EMPTY_COMPACT) : EMPTY_COMPACT)
}

/**
 * 订阅「某会话的压缩警告」。键不存在 → null（该会话无警告）。
 * 用法：`useChatStore(selectTokenWarning(activeSessionId))`。
 */
export function selectTokenWarning(sessionId: string | null | undefined): (s: ChatState) => TokenWarningEvent | null {
  return (s) => (sessionId ? (s.tokenWarning[sessionId] ?? null) : null)
}

/**
 * [goal V253] 订阅「某会话的目标（/goal）状态」。键不存在 → null（该会话无目标）。
 * 用法：`useChatStore(selectGoal(activeSessionId))`。
 *
 * <p>⚠️ 同 compact / tokenWarning 的铁律：**必须**按 sessionId 取值。
 * 直接读整张表会让 A 会话的目标出现在 B（多会话并行）。
 */
export function selectGoal(sessionId: string | null | undefined): (s: ChatState) => GoalUiState | null {
  return (s) => (sessionId ? (s.goal[sessionId] ?? EMPTY_GOAL) : EMPTY_GOAL)
}
