import { Fragment, createContext, memo, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { FOLD_DEFAULT_TURNS, headAnchorKeyOf, isAgentNotificationRow, isDialogueRow, isNotificationInjectedUserRow, isPeerAgentNotification, isPeerLaunchRow, isSystemInjectedRow, isUserTurnRow, orderedTurnKeys, peerFailureSentence, readPeerFailure, readPeerSource, turnKeyByRowId, turnKeyOf } from '../../stores/messageTurns'
import { peerAdmissionBadge, peerModeText } from '@/stores/peerInboxStore'
import { PeerHoldCards } from './PeerHoldCards'
import { MarkdownTextV2 } from '@/markdown/vendor/renderer'
import { LocalLinkProvider } from '@/markdown/vendor/localLinkContext'
import { projectPreview } from '@/markdown/plainPreview'
import type { AttachmentRequest, ChatMessageDto, ContentBlockDto, PeerHeldItemDto, ToolCallDto } from '@/api/types'
import type { SessionArtifacts, SessionArtifactDto } from '@/api/artifacts'
import type { TurnUsageDto } from '@/api/usageTurns'
import type { SessionFile } from '@/types'
import { subagentColor } from '@/api/types'
import { compactNumber, formatFileSize } from '@/utils/format'
import { AttachFileIcon } from './AttachFileIcon'
import { deliverAttachmentFiles, type AcceptedAttachment } from '@/utils/attachmentDelivery'
import { u8ToBase64 } from '@/utils/base64'
import { uploadAttachment } from '@/api/chat'
import { briefErrorMessage, briefPayload, dropTextInBriefTurns, isBriefBlock, isSendUserMessage } from '@/utils/sendUserMessage'
import { extractAtRefs } from '@/utils/atRefs'
import { loadSkillCatalog, matchLeadingSkill } from '@/utils/skillBubble'
import { SkillPreviewPopover } from './SkillPreviewPopover'
import type { CommandDto } from '@/api/command'
import { headTailCap } from '@/utils/headTailCap'
// [错误通道 · CCJ-ERR-013] 工具卡状态判定的唯一入口（取消/拒绝/中断前缀先于 is_error，对齐 CC）
import { classifyToolStatus, toolStatusIcon, toolStatusLabel } from '@/utils/toolStatus'
// [OBS2] 渲染错误边界（防御性兜底）：见下方「消息区整层」与「逐行」两处包裹
import { ErrorBoundary } from '@/components/common/ErrorBoundary'
import { ArtifactCards } from '@/components/right/ArtifactCards'
import { AstToolBody, parseAstPayload } from './AstToolBody'
import { PlanApprovalCard } from './PermissionBubble'
import type { PermissionRequestItem } from '@/stores/chatStore'

/**
 * [plan-approval inline] 待审批的 ExitPlanMode 请求 → 按 toolUseId 锚定到对应工具卡之后。
 * 由 App 在 MessageList 外层提供；ToolCard 读到本会话的待审批请求时插入审批卡。
 */
interface PlanApprovalSlotValue {
  request: PermissionRequestItem
  // 参数形状由 App 的实现决定，这里只做透传（组件内部以 as never 交给 PlanApprovalCard）
  onDecision: (...args: any[]) => void
  onPlanClearContext?: (plan: string, mode?: 'acceptEdits' | 'bypassPermissions') => void
}
export const PlanApprovalSlot = createContext<PlanApprovalSlotValue | null>(null)

/** 稳定空文件列表（changedFiles 零态 selector 兜底 · 避免每次新数组引用触发无限重渲染） */
const NO_CHANGED_FILES: SessionFile[] = []
/** 稳定空产物列表（artifacts 未接时兜底 · 同上避免新数组引用） */
const NO_ARTIFACTS: SessionArtifactDto[] = []

/** 单轮产物指纹（id/大小/路径/标题）：内容变了才重建卡片节点，否则历史轮 footer 引用保持稳定 */
function artifactSigOf(items: SessionArtifactDto[]): string {
  return items
    .map((d) => `${d.id}\u0001${d.sizeBytes ?? ''}\u0001${d.localPath ?? ''}\u0001${d.title}`)
    .join('\u0000')
}

// @引用 token（@"引号路径" 或 @路径 · 遇空白/中文标点/右括号/引号结束）
const AT_MENTION_RE = /@"[^"]+"|@[^\s，。、；：（()）“”"'#]+/g

/** [Phase3] 用户正文 → @token 渲染为「内联可点 chip」（阴影），其余文本原样；换行由 .user-ref-text(pre-wrap) 保真。 */
function renderUserRefText(text: string, onOpen?: (path: string) => void): ReactNode[] {
  const out: ReactNode[] = []
  let last = 0
  let k = 0
  for (const m of text.matchAll(AT_MENTION_RE)) {
    const idx = m.index ?? 0
    if (idx > last) out.push(text.slice(last, idx))
    const raw = m[0]
    // 点击预览用「相对路径」：去前导 @ 与 @"引号"，并去掉可选 #L 行区间
    const clean = (raw.startsWith('@"') ? raw.slice(2, -1) : raw.slice(1)).split('#L')[0]
    out.push(
      <button key={`r${k++}`} type="button" className="inline-ref-chip" title="点击预览引用文件" onClick={() => onOpen?.(clean)}>
        {m[0]}
      </button>,
    )
    last = idx + raw.length
  }
  if (last < text.length) out.push(text.slice(last))
  return out
}
import { parseAnsiLines, type AnsiLine } from '@/utils/ansi'
import { useSubagentStore } from '@/stores/subagentStore'
import { useChatStore, selectStreamIds, selectStreamBlock, LIVE_SEQ_BASE } from '@/stores/chatStore'
import type { ApiFlowError } from '@/stores/chatStore'
import { tasksApi } from '@/api/tasks'
import { openStandalone, previewKindOfAttachment, type StandaloneAttachment } from '@/utils/standalonePreview'

/**
 * 知识库 ReAct 轮的用户消息 content 开头带 `<runtime_context scope="this_turn">…</runtime_context>`
 * 块（后端**原样入库**，为了历史重放时前缀与当轮实际发送一致，缓存不断）。
 * 气泡只该显示用户原话，渲染前把这块剥掉。
 *
 * <p>⚠️ 只在**开头**匹配完整信封，且要求 `scope="this_turn"` ——
 * 用户自己在消息里粘贴这几个字时不会被误删。
 */
function stripRuntimeContextForDisplay(text: string): string {
  const m = text.match(/^<runtime_context scope="this_turn">[\s\S]*?<\/runtime_context>\s*/)
  const withoutRuntime = m ? text.slice(m[0].length) : text
  // 会话临时附件的正文（`<kb_attachments>…</kb_attachments>`）同样只给模型看：
  // 后端内联后原样入库 ⇒ 展示前剥掉，否则气泡里会铺满整份文档正文。
  // 复用主会话同一套标签 `<attachments>`（后端 KB 网关拼进 content 的是它，落库后需剥掉）。
  // ⚠️ 锚定开头：主会话的 `<attachments>` 只在模型侧投影里，不进 content，故不会误伤。
  return withoutRuntime.replace(/^<attachments>[\s\S]*?<\/attachments>\s*/, '')
}

/** 知识库 @引用 chip（数值照源站 chat-resource-chips.less：mentioned_items flex-end / tag 26px 高、3px 8px 内边距） */
const USER_REF_ITEMS: React.CSSProperties = {
  display: 'flex', flexWrap: 'wrap', gap: 6, justifyContent: 'flex-end', maxWidth: '100%', marginBottom: 2,
}
const USER_REF_CHIP: React.CSSProperties = {
  display: 'inline-flex', alignItems: 'center', gap: 5,
  minHeight: 26, maxWidth: 200, padding: '3px 8px', borderRadius: 6, boxSizing: 'border-box',
  background: '#f2f3f5', border: '1px solid #e3e6ea', color: '#1f2329',
  boxShadow: 'inset 0 1px 0 rgba(255,255,255,0.72)',
  fontSize: 12, fontWeight: 500, lineHeight: '18px', cursor: 'default',
}
const USER_REF_NAME: React.CSSProperties = {
  overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap',
}

/** 附件胶囊类型图标：PDF 红 / Word 蓝 / Excel 绿 文字徽标；视频/音频/文件 SVG 图标 */

/** 消息时间：优先后端人读相对时间（GET /messages time：刚刚/N分钟前/N小时前/N天前/≥30天 yyyy-MM-dd）；
 *  无则回落 createdAt HH:MM（live 消息兜底）；都缺省 → '' */
function formatMsgTime(msg: ChatMessageDto): string {
  if (msg.time) return msg.time
  return formatMsgTimeAbsolute(msg)
}

/** 消息绝对时间（HH:MM）：从 createdAt 解析（live 消息 / 相对时间缺省时兜底）；解析失败 → '' */
function formatMsgTimeAbsolute(msg: ChatMessageDto): string {
  if (msg.createdAt) {
    const d = new Date(msg.createdAt)
    if (!Number.isNaN(d.getTime())) {
      return `${d.getHours()}:${String(d.getMinutes()).padStart(2, '0')}`
    }
  }
  return ''
}

/**
 * [peer-message] 来信正文是否需要「展开全文 / 收起」。
 *
 * <p><b>WHY 两档判据</b>：内联卡片正文按 `pre-wrap` 全宽渲染，折叠态是 `max-height: 12 行`。
 * 只数 `\n` 会漏掉「几千字但没有换行」的来信 —— 那种正文会被 max-height 裁掉却没有展开入口
 * （用户看到半截、也点不开）。故同时按字数估算换行后的行数（12 行 × 约 60 字/行）。
 */
const PEER_BODY_CLAMP_LINES = 12
const PEER_BODY_CLAMP_CHARS = PEER_BODY_CLAMP_LINES * 60
function peerBodyIsLong(text: string): boolean {
  if (text === '') return false
  let lines = 1
  for (let i = 0; i < text.length; i++) if (text.charCodeAt(i) === 10) lines++
  return lines > PEER_BODY_CLAMP_LINES || text.length > PEER_BODY_CLAMP_CHARS
}

/**
 * [流式性能 2026-11-18 · 对齐 dsh `useThrottledVisualUpdate`]
 * 把非必要视觉对齐合并为「每 N 帧最多一次」。
 *
 * <p><b>WHY</b>：思考块滚底要在每次 reasoningText 变化时读 `scrollHeight`
 * （强制同步布局，成本随全文长度增长）。每帧都读等于把布局抖动打进流式帧；
 * 降为 3 帧一次在视觉上无感（dsh 同款默认值）。
 */
function useThrottledVisualUpdate(update: () => void, intervalFrames = 3): () => void {
  const updateRef = useRef(update)
  updateRef.current = update
  const pendingRef = useRef<number | null>(null)
  useEffect(() => () => {
    if (pendingRef.current !== null) cancelAnimationFrame(pendingRef.current)
    pendingRef.current = null
  }, [])
  return useCallback(() => {
    if (pendingRef.current !== null) return
    let remaining = intervalFrames
    const advance = () => {
      remaining -= 1
      if (remaining > 0) {
        pendingRef.current = requestAnimationFrame(advance)
        return
      }
      pendingRef.current = null
      updateRef.current()
    }
    pendingRef.current = requestAnimationFrame(advance)
  }, [intervalFrames])
}

/**
 * [流式性能 2026-11-18 · C1] 纯文本「前缀冻结 + 尾段替换」（思考块专用）。
 *
 * <p><b>WHY</b>：`{text}` 直接放 DOM 时每帧替换**整段**文本节点，成本 O(全文)——
 * 几千字思考到后期每帧都要重新布局整段（虽然 CSS 只露 64px，DOM 仍是全文）。
 *
 * <p><b>做法：多段冻结 + 单个尾节点</b>。文本按「满 1KB 且遇换行」切成若干**已冻结段**
 * （每段一个 `<span>`，key 稳定、内容永不变化），最后剩一段 ≤1KB 的尾文本节点每帧替换。
 * ⛔ 不能用「单个前缀节点」——那样每次继续冻结都会重写整段前缀（成本仍 O(前缀)）；
 * 多段才保证每帧只动 ≤1KB。
 *
 * <p>视觉/复制/选中一致：span 默认 inline、`thinking-body` 是 pre-wrap ⇒ 排版与整段文本相同。
 * 非追加（文本被整体替换，极罕见）→ 段列表清空、整体重建（兜底）。
 */
// 阈值取 512 字（实测思考常见 0.8–4K 字，1KB 阈值会让相当一部分轮次永不冻结）。
// 每段一个 span：5K 字思考 ≈ 10 个节点，可接受；每帧只替换 ≤512 字的尾节点。
const FREEZE_STREAM_TEXT_MIN = 512
const FrozenStreamText = memo(function FrozenStreamText({ text }: { text: string }) {
  const stateRef = useRef({ segs: [] as string[], tail: '', frozenLen: 0, total: '' })
  const view = useMemo(() => {
    const st = stateRef.current
    if (!text.startsWith(st.total)) {
      // 非追加：整体重建（前缀假设失效时的唯一安全落点）
      st.segs = []
      st.frozenLen = 0
    }
    let rest = text.slice(st.frozenLen)
    while (rest.length > FREEZE_STREAM_TEXT_MIN) {
      // 在「阈值附近及之前」找行边界：段长 ≈1KB（⛔ 不是 `rest.length - 阈值`——
      // 那会在文本刚过阈值时只切出几十字，每帧多一个碎片 span）。
      const cut = rest.lastIndexOf('\n', FREEZE_STREAM_TEXT_MIN)
      if (cut <= 0) break
      const seg = rest.slice(0, cut + 1)
      st.segs.push(seg)
      st.frozenLen += seg.length
      rest = rest.slice(seg.length)
    }
    st.tail = rest
    st.total = text
    return { segs: st.segs, tail: st.tail }
  }, [text])
  return (
    <>
      {view.segs.map((seg, index) => <span key={index}>{seg}</span>)}
      {view.tail}
    </>
  )
})

/** 思考文本清理：过滤 null 重复串（流式累积残留）+ trim；空 → ''（不展示） */
function cleanReasoning(s?: string | null): string {
  if (!s) return ''
  return s.replace(/(?:null)+/g, '').trim()
}

/**
 * 流式 token 估算（仅用于「思考中」的实时数字）· 对齐 CC 2.1.296 spinner 口径：
 *   CC `XQr(e)=Math.ceil(e.length/4)` 用 thinking_delta 字符数估 thinking tokens；
 *   正文 delta 走 `onUpdateLength: po += len/4`；两者累加即输出 tokens 估算。
 * provider 的 usage 只在流末尾（OpenAI final chunk / Anthropic message_delta）才出现，
 * 思考过程中的 reasoning delta 不带 usage ⇒ 只能按字数估；message.usage.output_tokens
 * 到达后改用权威值（数字前的 "~" 随之消失）。
 */
function estimateStreamTokens(reasoning: string, content: string): number {
  const len = (reasoning?.length ?? 0) + (content?.length ?? 0)
  return len > 0 ? Math.ceil(len / 4) : 0
}

/** 整轮时长文案（`16m34s` / `34s` / `1h05m`）。无数据 → ''（头部只显示「已完成」）。 */
function formatTurnDuration(ms?: number | null): string {
  if (ms == null || !Number.isFinite(ms) || ms <= 0) return ''
  const totalSec = Math.round(ms / 1000)
  if (totalSec < 60) return `${totalSec}s`
  const totalMin = Math.floor(totalSec / 60)
  const sec = totalSec % 60
  if (totalMin < 60) return `${totalMin}m${String(sec).padStart(2, '0')}s`
  const hour = Math.floor(totalMin / 60)
  return `${hour}h${String(totalMin % 60).padStart(2, '0')}m`
}

/** 对话正文 markdown 走增量 mdast 渲染器（@/markdown/MarkdownText，双态 streaming/settled）。 */

/** 流式 API 错误卡（message.error → 对话流助手回复位置渲染 · 对齐 CC assistant API error / isApiErrorMessage 展示） */
function ApiErrorCard({ err }: { err: ApiFlowError }) {
  return (
    <div className="msg assistant">
      <div className="avatar">N</div>
      <div className="body">
        <div className="author">nexus</div>
        <div className="api-error-card" role="alert">
          <svg width={14} height={14} viewBox="0 0 14 14" fill="none" stroke="var(--error)" strokeWidth={1.5} style={{ flexShrink: 0, marginTop: 1 }}>
            <circle cx="7" cy="7" r="5.5" />
            <path d="M7 4.5V7.5" />
            <path d="M7 9.8h.01" />
          </svg>
          <div>
            <div className="api-error-title">模型调用失败</div>
            <div className="api-error-msg">{err.message}</div>
          </div>
        </div>
      </div>
    </div>
  )
}

/** 复制按钮（工具输出行 · 常显半透明，hover 全显；点击复制 + 「已复制」短暂反馈） */
function CopyButton({ text }: { text: string }) {
  const [copied, setCopied] = useState(false)
  return (
    <button
      type="button"
      className="tc-copy"
      onClick={() => {
        void navigator.clipboard?.writeText(text).then(() => {
          setCopied(true)
          window.setTimeout(() => setCopied(false), 1200)
        }).catch(() => {})
      }}
    >
      {copied ? '已复制' : '复制'}
    </button>
  )
}

/**
 * 轮末操作条（分叉 / 复制正文）· 只有该轮**最终 assistant 行**、且不在运行中时由父级渲染。
 *
 * <p>默认 opacity:0 不占视觉，hover 父级 `.msg` 时浮现（见 globals.css `.msg-turn-actions`）。
 * 复制 = 该条回答的 Markdown 原文（`content`），不含工具卡/思考/时间戳。
 */
function TurnActions({ sessionId, messageId, content, onFork }: {
  sessionId: string
  messageId: string
  content: string
  onFork?: (sessionId: string, throughMessageId: string) => Promise<void>
}) {
  const [forking, setForking] = useState(false)
  const [copied, setCopied] = useState(false)
  const hasContent = content.trim() !== ''
  return (
    <div className="msg-turn-actions">
      {onFork && (
        <button
          type="button"
          className="msg-act"
          title="从这条回答继续分叉"
          aria-label="从这条回答继续分叉"
          disabled={forking}
          onClick={() => {
            if (forking) return
            setForking(true)
            void onFork(sessionId, messageId).catch(() => {}).finally(() => setForking(false))
          }}
        >
          <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
            <circle cx="12.4" cy="3.4" r="1.7" />
            <circle cx="3.6" cy="8" r="1.7" />
            <circle cx="12.4" cy="12.6" r="1.7" />
            <path d="M5.1 7.2l5.6-2.9M5.1 8.8l5.6 2.9" />
          </svg>
        </button>
      )}
      {hasContent && (
        <button
          type="button"
          className="msg-act"
          title={copied ? '已复制' : '复制回答'}
          aria-label="复制回答"
          onClick={() => {
            void navigator.clipboard?.writeText(content).then(() => {
              setCopied(true)
              window.setTimeout(() => setCopied(false), 1200)
            }).catch(() => {})
          }}
        >
          {copied ? (
            <span className="msg-act-copied">已复制</span>
          ) : (
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
              <rect x="5.6" y="5.6" width="8" height="8" rx="1.4" />
              <path d="M10.4 5.6V4.2A1.4 1.4 0 009 2.8H4.2A1.4 1.4 0 002.8 4.2V9A1.4 1.4 0 004.2 10.4h1.4" />
            </svg>
          )}
        </button>
      )}
    </div>
  )
}

/** ANSI 终端输出渲染（借鉴 TerminalBlock：彩色 spans + 超长 head-tail 截断，
 *  切分口径走 {@link headTailCap}）。 */
function AnsiOutput({ text, error }: { text: string; error?: boolean }) {
  const [expanded, setExpanded] = useState(false)
  // 折叠上限 16 行：对齐 DeepSeek DEFAULT_TERMINAL_MAX_LINES。切分交给 headTailCap ——
  // 它按 ceil(16/2)=8 给出「前 8 + 后 8」的行数（展开态 capped=false，本组件据此渲染全量），故这里必须传 16
  // 而不是 8（传 8 会退化成 4/4）。按钮显隐门控用 hidden > 0 而非 capped：capped 含
  // !expanded，用它会让【展开后按钮消失、无法收起】。
  const MAX_LINES = 16
  // 本仓三个「窗口」常量各司其职，勿互相套用（三处口径独立，改一处不影响其余）：
  //   · MAX_LINES = 16（本处）—— 行数窗口 · 终端输出折叠，按「行」切头/尾
  //   · HEAVY_PREVIEW_CHARS = 5000（同文件 ContentGuard）—— 字符窗口 · 超长 markdown
  //     正文的折叠预览，按「字符」截源文再投影成纯文本
  //   · PREVIEW_SOURCE_CHARACTERS = 2048（@/markdown/plainPreview，单点）—— 字符窗口 ·
  //     轨迹列表 / 弹窗列表的纯文本预览，按「字符」截源文再投影成纯文本
  const lines = useMemo(() => parseAnsiLines(text), [text])
  // 去除末尾纯空行（命令输出的换行终止符不是额外空行）
  const trimmed = useMemo(() => {
    const arr = [...lines]
    while (arr.length > 1 && arr[arr.length - 1]!.every((s) => s.text.trim() === '')) arr.pop()
    return arr
  }, [lines])
  // 纯算术（只吃行数、不 parse），随渲染直接算即可，无需 useMemo。
  const { hidden, capped, headLines, tailLines } = headTailCap(trimmed.length, MAX_LINES, expanded)

  const renderLine = (line: AnsiLine, i: number) => (
    <div key={i} className="tc-ansi-line">
      {line.map((span, j) => span.style === undefined
        ? span.text
        : <span key={j} style={span.style}>{span.text}</span>)}
    </div>
  )

  return (
    <div className={`tc-ansi${error ? ' error' : ''}`}>
      {(capped ? trimmed.slice(0, headLines) : trimmed).map(renderLine)}
      {hidden > 0 && (
        <button type="button" className="tc-ansi-toggle" onClick={() => setExpanded((v) => !v)}>
          {expanded ? '收起' : `… 展开其余 ${hidden} 行`}
        </button>
      )}
      {capped && trimmed.slice(trimmed.length - tailLines).map(renderLine)}
    </div>
  )
}

/** FM-14 · MCP 工具显示名清理：剥 mcp__<server>__ 前缀，去尾部 (MCP) 后缀与前导 ' - ' 连接符；无前缀原样返回 */
function cleanToolName(name: string | null): string {
  let n = (name ?? 'tool').trim()
  n = n.replace(/^\s*-\s*/, '').trim() // 前导 ' - ' 连接符（若存在）
  if (n.startsWith('mcp__')) {
    const rest = n.slice('mcp__'.length)
    const sep = rest.indexOf('__')
    n = (sep === -1 ? rest : rest.slice(sep + 2)).trim()
  }
  if (n.endsWith('(MCP)')) n = n.slice(0, -'(MCP)'.length).trim()
  return n
}

/** [轮键·流式块] 块 → 所属轮键：
 *
 *  ① 块**冻结**的 `userMessageId` 命中真实 user 消息 ⇒ 用它 —— 保留「块冻结的落库位置」语义：
 *     用户排队发新消息时，实时块仍属于原轮（若强行改挂「最新 user 消息」，块会排在提问行之前，
 *     头会跑到问题上面）；
 *  ② 否则（null / 窗口外的旧 id / 与落库段不同源）⇒ **最近一条 user 消息 id** —— 与落库 assistant 段
 *     同轮，同一轮只留一个 `N nexus` 头。
 *
 *  ⚠️ [2026-11-03 用户实测「F5 后上一轮的过程消息被并进当前用户消息」] `②` 的回落对
 *  「块的 userMessageId 为 null」是**错**的：F5 / 切会话重建的块全部 uid=null（实测 46/46），
 *  回落把**上一轮**的整段过程吸附到最新提问下面 ⇒ 顺序错、且折叠窗口按轮算因而锁不住。
 *  故调用方应先用 `messages` 里同 id 的落库行补出归属（见 `groups` 内的 `blockOwner`）。
 */
function blockTurnKey(
  blockUserId: string | null | undefined,
  latestUserTurnId: string | null,
  fallback: string,
): string {
  // [2026-11-03 用户实测「F5 后上一轮的过程被并进当前用户消息」] 块自带 uid 时**永远用它**——
  //   即便它不在当前 `messages` 窗口内。那种 uid 指向的是**窗口外的旧轮**（F5 重连回放的老块），
  //   回落「最新轮」会把整段历史过程挂到当前提问下面（实测 15 块被并入）。
  //   窗口外的键由 foldedTurnKeys 单独折叠（见该处），不会以「多一个 nexus 头」的形式露出来。
  if (blockUserId) return blockUserId
  return latestUserTurnId ?? fallback
}

/** 当前窗口内的 user 消息 id 集 + 最近一条 user 消息 id（`groups` 与 `activeTurnKeys` 共用同一口径）。
 *  ⚠️ 判据单点 = stores/messageTurns.isUserTurnRow（与窗口裁剪 capTailTurns 同源）。 */
function collectUserTurnIds(messages: ChatMessageDto[]): { ids: Set<string>; latest: string | null } {
  const ids = new Set<string>()
  let latest: string | null = null
  for (const m of messages) {
    if (!isDialogueRow(m)) continue
    if (isUserTurnRow(m)) { ids.add(m.id); latest = m.id }
  }
  return { ids, latest }
}

/** [工具行图标] 工具名 → 类型（大小写/前缀/后缀都不敏感 · 子串 + 词元）：Bash 终端 / Web 地球 /
 *  Grep 放大镜 / Glob 文件夹+搜索 / Read 眼睛 / Edit 铅笔 / Write 文档 / 其他 扳手。
 *
 *  <p>WHY 组合匹配：工具名有大量变体（`Bash` / `BashTool` / `mcp__x__run_command` / `execute_command` /
 *  `ReadFile` / `WebFetch` …），只按几个固定子串会把「跑命令」的行走成通用扳手。
 *  判定顺序 = 终端 → 网页 → 搜索 → 目录 → 读 → 编辑 → 写，前者优先（`web_search` 不能被 `search` 抢走）。 */
function toolIconKind(name: string): 'bash' | 'web' | 'grep' | 'ast' | 'glob' | 'read' | 'edit' | 'write' | 'other' {
  const n = (name ?? '').toLowerCase()
  const tokens = n.split(/[^a-z0-9]+/).filter(Boolean)
  const has = (keys: string[]): boolean => keys.some((k) => n.includes(k) || tokens.includes(k))
  // 终端 / 命令类：Bash / BashTool / shell / powershell / pwsh / exec / execute_command / run_command / cmd
  if (tokens.includes('sh') || tokens.includes('run')
    || has(['bash', 'shell', 'powershell', 'pwsh', 'terminal', 'exec', 'execute', 'command', 'cmd', 'cmdline'])) return 'bash'
  // 网页类：WebSearch / web_search / WebFetch / web_fetch / browser / fetch
  if (has(['websearch', 'web_search', 'webfetch', 'web_fetch', 'browse', 'browser', 'fetch'])) return 'web'
  // AST 结构化：AstGrep / ast_grep / AstEdit / ast-edit（必须先于 grep —— 名字里含 "grep"）
  if (has(['ast_grep', 'astgrep', 'ast_edit', 'astedit'])) return 'ast'
  // 搜索类：Grep / ripgrep / search_files / file_search / search
  if (has(['grep', 'ripgrep', 'search'])) return 'grep'
  // 目录/文件列举：Glob / list_dir / list_files / find_files
  if (has(['glob', 'list_dir', 'listdir', 'list_files', 'find_files', 'ls_dir'])) return 'glob'
  // 读：Read / ReadFile / read_file / open_file / view_file
  if (has(['read', 'open_file', 'view_file'])) return 'read'
  // 编辑：Edit / str_replace / replace_in_file / apply_patch / NotebookEdit
  //   ⚠️ 'patch' 只认词元/结尾（否则 dispatch 这类词会被误判成编辑）
  if (has(['edit', 'str_replace', 'replace_in_file', 'modify']) || tokens.includes('patch') || n.endsWith('patch')) return 'edit'
  // 写：Write / WriteFile / create_file / save_file
  if (has(['write', 'create_file', 'save_file'])) return 'write'
  return 'other'
}

/** 工具行行首类型图标（内联线性 SVG · 16px 槽位 · 无外部依赖 · 无 emoji） */
function ToolTypeIcon({ name }: { name: string }) {
  const kind = toolIconKind(name)
  const svgProps = {
    viewBox: '0 0 16 16',
    fill: 'none',
    stroke: 'currentColor',
    strokeWidth: 1.3,
    strokeLinecap: 'round',
    strokeLinejoin: 'round',
  } as const
  return (
    <span className="tc-icon" aria-hidden="true">
      {kind === 'bash' && (
        <svg {...svgProps}><rect x="1.6" y="3" width="12.8" height="10" rx="1.6" /><path d="M4.4 6.4l2.1 2.1-2.1 2.1" /><path d="M8.4 10.6h3.2" /></svg>
      )}
      {kind === 'web' && (
        <svg {...svgProps}><circle cx="8" cy="8" r="6.1" /><path d="M1.9 8h12.2" /><path d="M8 1.9c1.7 1.6 2.6 3.7 2.6 6.1s-.9 4.5-2.6 6.1C6.3 12.5 5.4 10.4 5.4 8s.9-4.5 2.6-6.1z" /></svg>
      )}
      {kind === 'grep' && (
        <svg {...svgProps}><circle cx="7" cy="7" r="4.4" /><path d="M10.3 10.3L14 14" /></svg>
      )}
      {kind === 'ast' && (
        <svg {...svgProps}><path d="M8 1.8v4.2" /><circle cx="8" cy="7.4" r="1.4" /><path d="M8 8.8v2.1M8 10.9L4 13.2M8 10.9l4 2.3" /><circle cx="4" cy="13.9" r="1.2" /><circle cx="12" cy="13.9" r="1.2" /></svg>
      )}
      {kind === 'glob' && (
        <svg {...svgProps}><path d="M1.7 4.6a1.4 1.4 0 011.4-1.4h2.6l1.3 1.5h4.9a1.4 1.4 0 011.4 1.4v5.5a1.4 1.4 0 01-1.4 1.4H3.1a1.4 1.4 0 01-1.4-1.4z" /><circle cx="9.4" cy="8.7" r="2" /><path d="M10.9 10.2l1.4 1.4" /></svg>
      )}
      {kind === 'read' && (
        <svg {...svgProps}><path d="M1.5 8s2.4-4.4 6.5-4.4S14.5 8 14.5 8s-2.4 4.4-6.5 4.4S1.5 8 1.5 8z" /><circle cx="8" cy="8" r="2" /></svg>
      )}
      {kind === 'edit' && (
        <svg {...svgProps}><path d="M10.9 2.4l2.7 2.7L6.1 12.6l-3.4 1 .9-3.4z" /><path d="M9.4 3.9l2.7 2.7" /></svg>
      )}
      {kind === 'write' && (
        <svg {...svgProps}><path d="M9.4 1.8H4.4a1.4 1.4 0 00-1.4 1.4v9.6a1.4 1.4 0 001.4 1.4h7.2a1.4 1.4 0 001.4-1.4V5.8z" /><path d="M9.4 1.8v4h3.6" /><path d="M5.2 9.4h5.6" /><path d="M5.2 11.8h3.8" /></svg>
      )}
      {kind === 'other' && (
        <svg {...svgProps}><path d="M10.6 2.4a3.4 3.4 0 00-4.4 4.2l-3.7 3.7a1.7 1.7 0 002.4 2.4l3.7-3.7a3.4 3.4 0 004.2-4.4l-2.3 2.3-2.1-2.1z" /></svg>
      )}
    </span>
  )
}

/** F30/F33 · finishReason → 退出角标中文文案（stop 不显示；未知值静默） */
const FINISH_REASON_LABEL: Record<string, string | undefined> = {
  stop: undefined,
  length: '已截断',
  error: '出错',
  max_turns: '达到轮次上限',
  max_tokens: '达到长度上限',
  content_filter: '内容被过滤',
}

/** F30/F33 · 退出角标配色（未映射的 reason 回落默认） */
const FINISH_REASON_COLOR: Record<string, string> = {
  length: 'var(--warning)',
  error: 'var(--error)',
  max_turns: 'var(--warning)',
  max_tokens: 'var(--warning)',
  content_filter: 'var(--warning)',
}

/**
 * [回放结果语义] 非实时宿主（子代理 transcript 回放）的真实结局。
 *
 * <p>子代理详情没有会话流式态（`activeTurnKeys` 恒空），正文轮末状态行原先恒显示「已完成」，
 * 与列表里的「未知/未收尾/失败/已停止/运行中」互相矛盾。宿主通过
 * {@link MessageListProps.historicalOutcome} 显式注入真实结局；主聊天（实时会话）不传 ⇒ 文案保持原行为。
 *
 * <p>⚠️ 单值结局只作用于**最后一个有效 assistant 轮**（见渲染处的 `historicalOutcomeTurnKey`），
 * 早前完整历史轮不染成末轮结局。
 */
export type HistoricalOutcome = 'running' | 'completed' | 'failed' | 'stopped' | 'incomplete' | 'unknown'

/** 回放结局 → 状态行文案（与右栏 OUTCOME_META 同一套词；running 复用正文既有「正在执行」）。 */
const HISTORICAL_OUTCOME_LABEL: Record<HistoricalOutcome, string> = {
  running: '正在执行',
  completed: '已完成',
  failed: '失败',
  stopped: '已停止',
  incomplete: '未收尾',
  unknown: '未知',
}

interface MessageListProps {
  /** [plan-approval inline] 待审批的 ExitPlanMode 请求：按 toolUseId 锚定到对应工具卡之后 */
  pendingPlanApproval?: PermissionRequestItem | null
  onPlanDecision?: PlanApprovalSlotValue['onDecision']
  onPlanClearContext?: (plan: string, mode?: 'acceptEdits' | 'bypassPermissions') => void
  /** 当前会话 id：父级订阅流式【稳定行序】（selectStreamIds → streamOrder）；流式块内容订阅下沉到每行
   *  StreamBlockRow（selectStreamBlock → streams[sid] 块对象），不再由 App 顶层订阅整条 streams 引用 */
  sessionId: string
  messages: ChatMessageDto[]
  onDelete: (messageId: string) => void
  /** 会话当前 conversationId（partial 压缩/裁剪后旋转）：并入消息 row key，触发整列表 remount */
  conversationId?: string | null
  /** 外部滚底信号（权限卡片出现等 App 层事件）：值变化时强制滚到底部 */
  scrollSignal?: number
  /** turn 运行中且无流式块（thinking/重试等待期）→ 消息流末尾显示「nexus 思考中…」占位，消除发送后空白间隙 */
  thinking?: boolean
  /**
   * [流式渲染 2026-11-18] **本轮是否仍在跑**（宿主权威值）。
   *
   * <p>WHY 不能复用 `thinking`：`thinking = turnRunning && !hasStream`，有流式块时恒 false
   * ⇒ 正文整个流式期被当成「已收口」（`streaming=false`，每帧跑 rescue + 全量管线），
   * `streamingGuards` 从未在流式期生效。这里显式由 App 传真正的运行态。
   *
   * <p>缺省（知识库等其它宿主未传）→ 回落 `!turnEnded`（有块且未 idle ⇒ 仍在跑）。
   */
  turnRunning?: boolean
  /**
   * [回放结果语义] 该轮真实结局（只在**非实时宿主**传，如子代理 transcript 回放）。
   *
   * <p>不传（主聊天）⇒ 轮末状态行维持「正在执行 / 已完成」旧行为。
   * 传了 ⇒ **仅最后一个有效 assistant 轮**按真实结局渲染；「未知 / 未收尾」绝不显示「已完成」，
   * `running` 与实时运行态同视觉（正在执行 + 波浪点 + 扫光条）。
   * ⚠️ 不从正文文本推断状态，也不替代 `isRunningTurn` 的运行门控。
   */
  historicalOutcome?: HistoricalOutcome
  /**
   * 知识库引用点击（正文里的 `[N]` chip）。
   *
   * <p>传了才把 `[N]` 渲染成可点 chip（主会话不传 ⇒ 行为零变化）。
   * App/知识库面板据此打开右侧「文档来源」并定位到该条引用。
   */
  onCitationClick?: (msgId: string, refIndex: number) => void
  /** assistant 消息 id → (引用编号 → 文档名)；同一条会话不同消息的 [1] 指向不同文档 */
  citationTitlesByMessage?: Record<string, Record<number, string>>
  /**
   * 挂在**最后一条 assistant 消息**的 footer 顶部（正文之后、复制/操作条之前的左下角）。
   * 知识库用它放「引用 · N」入口 —— 源站引用入口就贴在回答末尾，⛔ 不要浮在输入框上方。
   */
  tailFooter?: ReactNode
  /** [Phase3] 点击 @引用文件卡片 → 打开文件预览（App 用绑定项目 + path 打开 FileViewModal） */
  onOpenRefFile?: (path: string) => void
  /**
   * 点击用户气泡里的**知识库文档 chip**（`userAttachments[].type === 'kb'`）。
   *
   * <p>知识库面板传它 ⇒ 在页面右侧抽屉里打开原文（与引用同一套视图）；
   * 不传（主会话）⇒ 退回独立预览窗口，行为不变。
   *
   * @param knowledgeId 文档 id（chip 的 `contentId`）
   * @param title       显示名（chip 上的 filename）
   */
  onOpenKbDoc?: (knowledgeId: string, title?: string | null) => void
  /**
   * 点击用户气泡里的**文件附件卡**（非图片 / 知识库 / 技能）→ 宿主决定打开方式。
   *
   * <p>主聊天 App 下一批注入：走统一右栏预览标签（`preview:<token>`）；**未注入时**
   * 退回独立预览窗（`openStandalone`），知识库面板 / 子代理 transcript 等其它宿主零改动。
   * 知识库 chip 与卡片上带 contentId 的知识库分支优先于本回调（见点击处实现）。
   */
  onOpenAttachment?: (item: StandaloneAttachment) => void
  /** 滚动贴底状态回调（「回到底部」按钮由 Composer 工具栏渲染 · 离底时 App 传 showToBottom=true） */
  onNearBottomChange?: (atBottom: boolean) => void
  /** [window-paging] 顶部「加载更早」（hasMore 时显示）：App 取窗口首条 beforeMessageId 拉前页 prependMessages */
  onLoadOlder?: (sessionId: string) => Promise<void> | void
  /** [历史提问跳转] 目标消息 + nonce（同一行重复点击也重新定位）：定位后短暂高亮；
   *  不在当前窗口时先复用 onLoadOlder 补拉更早页，仍找不到则提示「该提问不在当前窗口」。 */
  jumpToMessage?: { id: string; nonce: number } | null
  /** [任务结束入口] 点击「查看所有产物 / 查看所有变更 / 来源」→ App 打开右栏抽屉并切到对应 tab。
   *  省略 ⇒ 不渲染入口。 */
  onOpenRightTab?: (tab: 'artifacts' | 'files' | 'sources') => void
  /** [产物/来源] 本会话产物（后端轮末异步抽取）：正文产物卡片 + 「查看所有产物 (N)」计数 */
  artifacts?: SessionArtifacts
  /** [产物卡片] 点产物卡 → 按类型分发的统一打开函数（App.openArtifact · 与右栏**同一个**） */
  onOpenArtifact?: (a: SessionArtifactDto) => void
  /** [产物卡片] 点「编辑」→ 打开可编辑预览（仅文本类产物有该入口） */
  onEditArtifact?: (a: SessionArtifactDto) => void
  /** [产物卡片] 点「在浏览器中打开」→ 系统浏览器打开 raw 端点（仅 html 产物有该入口） */
  onOpenArtifactInBrowser?: (a: SessionArtifactDto) => void
  /**
   * 正文**相对路径**链接的解析基准（用户 2026-11-27 裁定：会话交付物目录 → 绑定项目根）。
   *
   * <p>绝对路径（file:/// 或盘符）不受影响（仍交系统默认程序）；相对路径按此顺序探测，
   * 命中就在客户端内预览。省略 ⇒ 相对路径只拦截导航、不打开。
   */
  linkBaseDirs?: string[]
  /** 正文链接打不开时的提示（App 注入 toast；省略则只 console.warn）。 */
  onLinkUnresolved?: (href: string, reason: 'not-found' | 'too-large' | 'unsupported' | 'failed') => void
  /**
   * 主聊天 App 注入：正文里的本地链接（绝对/相对，左键与右键「在客户端内打开」）
   * 优先交给统一右栏预览（`preview:<token>`）。未注入（知识库 / 子代理 transcript 等）
   * ⇒ 沿旧通道：绝对路径交系统默认程序、相对路径走客户端内独立预览窗。
   */
  onOpenLocal?: (absPath: string) => void
  /** [历史轮用量] 后端按轮聚合的真实用量（键 = 发起该轮的 userMessageId · 只补消息级无 token 的轮） */
  turnUsageFallback?: Map<string, TurnUsageDto>
  /** [用户消息编辑重发] 用户气泡 hover 铅笔 → 裁剪该消息起全部对话并用新文本重发（App 注入）。
   *  缺省（子代理 transcript 等非会话宿主）⇒ 不渲染铅笔入口。
   *  ⚠️ 第三个参数 {@code onTrimmed}：**裁剪完成**回调（App 在裁剪 + 重拉窗口后调用）——
   *  编辑态只覆盖「裁剪」这一小段，裁剪一完成就退出编辑态，发送随后走普通路径
   *  （乐观气泡 + 登记 activeStreams ⇒ 消息区出现「思考中…」），不让用户盯着「发送中…」。 */
  onEditResend?: (messageId: string, newText: string, onTrimmed?: () => void, attachments?: AttachmentRequest[]) => Promise<void>
  /** [分叉] 轮末操作条：从该轮最后一条消息截断复制出新会话（App 注入；缺省 ⇒ 不渲染操作条）。
   *  `throughMessageId` 传该轮最终 assistant 行的 id，后端按 messages.seq 截断。 */
  onForkTurn?: (sessionId: string, throughMessageId: string) => Promise<void>
  /** [折叠 = 真删 · 2026-11-02] store 里**已被移出内存**的轮数（不止是没渲染 —— 内存真的释放了）。 */
  foldedTurnCount?: number
  /** [折叠 = 真删] 点折叠行 → 向后端重拉更早一轮并 prepend（App 实现；缺省 = 只能展开内存里已有的轮） */
  onExpandOlder?: () => void
  /** [正文排版] 助手正文追加 `markdown-prose`（预览那套 · 14px 字号）。
   *  子代理 transcript 传 true；主会话不传 ⇒ 行为零变化。 */
  prose?: boolean
  /**
   * [peer-hold] 待确认 / 已拒绝来信（**数据来自待收件列表接口** `peer_held_message`）。
   *
   * <p>⛔ 不从消息行读 `heldState`：hold 消息不进 messages 表，读它会在刷新后丢卡片。
   * 不传/空数组 ⇒ 不渲染（旧宿主零改动）。
   */
  peerHeldItems?: PeerHeldItemDto[]
  /** 正在处理（接受/拒绝）的 messageId：期间两按钮都禁用。 */
  peerHeldActing?: string | null
  /** 行内失败原因（业务未达成/请求失败；行保留）。 */
  peerHeldRowErrors?: Record<string, string>
  onPeerAccept?: (messageId: string) => void
  onPeerReject?: (messageId: string) => void
  /** [peer] 来源会话标题**显式点击** → App 校验后跳转；⛔ 渲染/自动行为一律不跳。 */
  onOpenPeerSession?: (sessionId: string) => void
  /**
   * [peer-jump] 待处理点击后的聚焦请求：切到该会话后滚到首条 pending 卡 + 高亮 1.5s。
   *
   * <p>只处理 `sessionId === 当前会话` 的请求；items 异步加载，effect 内做 bounded 重试。
   */
  focusPeer?: { sessionId: string; messageId: string | null; nonce: number } | null
}

/** [session-create] 从 SessionCreate 工具结果的固定协议里取新会话 id
 *  （`created session: sess-xxxxxxxx`）；格式不匹配 → null（不渲染跳转入口）。 */
function sessionCreateTarget(result: string | null | undefined): string | null {
  if (!result) return null
  const m = /created session:\s*([A-Za-z0-9_-]+)/.exec(result)
  return m ? m[1]! : null
}

/** [紧凑过程行] 工具行标题参数摘要：从 arguments JSON 取「动作对象」字段（command/cmd/path/pattern/query…），
 *  取不到回落原始参数；空白归一为单行、超长截断（完整值放 title，视觉省略由 .tc-summary 负责）。 */
function toolArgSummary(raw: string | null | undefined): string {
  const text = raw?.trim() ?? ''
  if (!text) return ''
  const fromObject = (o: Record<string, unknown>): string => {
    for (const key of ['command', 'cmd', 'file_path', 'filePath', 'pat', 'path', 'pattern', 'query', 'url', 'prompt', 'description']) {
      const v = o[key]
      if (typeof v === 'string' && v.trim() !== '') return v.trim()
    }
    // AstEdit：ops 数组压成 "pat → out, pat → out"（没有单串可摘要时的首选展示）
    if (Array.isArray(o.ops)) {
      const parts: string[] = []
      for (const item of o.ops) {
        if (item == null || typeof item !== 'object') continue
        const pat = 'pat' in item && typeof item.pat === 'string' ? item.pat : ''
        const out = 'out' in item && typeof item.out === 'string' ? item.out : ''
        if (pat) parts.push(`${pat} → ${out}`)
      }
      if (parts.length > 0) return parts.join(', ')
    }
    for (const v of Object.values(o)) {
      if (typeof v === 'string' && v.trim() !== '') return v.trim()
    }
    return ''
  }
  let picked = ''
  if (text.startsWith('{')) {
    try {
      const parsed: unknown = JSON.parse(text)
      if (parsed != null && typeof parsed === 'object' && !Array.isArray(parsed)) {
        picked = fromObject(parsed as Record<string, unknown>)
      }
    } catch { /* 非合法 JSON（纯命令串等）→ 用原始参数 */ }
  }
  const out = (picked || text).replace(/\s+/g, ' ').trim()
  return out.length > 160 ? `${out.slice(0, 159)}…` : out
}

/** [并行工具组·父行摘要] 在上面的基础上再压短（每行都要短、单行不换行）：
 *  · 复合命令（`cd X && 真正动作`）只取最后一段动作；
 *  · 路径类（无空白的 `D:/a/b/c.py`）只留末段文件名；
 *  · 兜底 60 字符截断（视觉省略另由 .tg-title 的 ellipsis 负责，完整值在 title）。 */
function shortToolArgSummary(raw: string | null | undefined): string {
  let s = toolArgSummary(raw)
  if (!s) return ''
  const parts = s.split(/\s*(?:&&|;|\|\|)\s*/).filter((p) => p.trim() !== '')
  if (parts.length > 1) s = parts[parts.length - 1]!.trim()
  if (!/\s/.test(s) && /[\\/]/.test(s)) s = s.split(/[\\/]/).filter(Boolean).pop() ?? s
  return s.length > 60 ? `${s.slice(0, 59)}…` : s
}

/** 工具调用卡片 · FNT-TC-01：消息级 matchedRule（后端 ChatMessageDto 顶层出站）→ 显示「已自动批准（规则X）」徽标；无数据静默
 *
 *  <p>[紧凑过程行] 默认收起为<b>单行灰字</b>：类型图标 + 状态图标（✓/⊙/✗/⊘）+ 工具名 + 关键参数摘要 + 右侧 chevron，
 *  无卡片边框/背景/阴影；点击整行展开原有 IN/OUT（终端输出保留深底块）。展开/收起能力与状态判据不变。 */
export function ToolCard({ tool, matchedRule, live = false, sessionId, onOpenSession }: { tool: NonNullable<ChatMessageDto['toolCalls']>[number]; matchedRule: string | null; live?: boolean; sessionId: string; /** [session-create] 新会话跳转（仅显式点击）· 缺省不渲染入口 */ onOpenSession?: (sessionId: string) => void }) {
  // 工具卡片默认折叠（用户手动点击展开 IN/OUT）· 对齐 Harness ToolRow；组件本地展开态
  const [expanded, setExpanded] = useState(false)
  // [plan-approval inline] 本卡就是待审批的 ExitPlanMode → 卡后插入内联审批卡
  const planSlot = useContext(PlanApprovalSlot)
  const pendingPlan = planSlot && planSlot.request.toolUseId && planSlot.request.toolUseId === tool.id
    ? planSlot : null
  const rule = matchedRule
  const name = cleanToolName(tool.name) // FM-14 · 剥离 mcp__<server>__ 前缀等
  // F21 · isDestructive 工具名标红（后端 DTO 未出站该字段，无数据时静默）
  const destructive = (tool as NonNullable<ChatMessageDto['toolCalls']>[number] & { isDestructive?: boolean }).isDestructive ?? false
  // #30 · WebSearch 工具结果展示（v0.4.4 契约）：tool.result JSON 抽取 outputShape——
  //   query=搜索词；results 中对象块（content:[{title,url}]）= hits 列表；string 项 = 弱模型总结。
  //   勿读已删除的 summary 键；result 缺失/解析失败 → 「搜索中…/总结中…」（按 tool.isError 显示失败）。
  const isWs = /web[\s_-]?search/i.test(name)
  // AST 工具（AstGrep/AstEdit）：result 是 AstUiPayload 产出的结构化 JSON；解析失败 → null（回落 IN/OUT）
  const astPayload = parseAstPayload(name, tool.result)
  const wsData = isWs ? (() => {
    try {
      const r: { query?: unknown; results?: unknown } = tool.result ? JSON.parse(tool.result) : null
      if (!r || typeof r !== 'object') return null
      const results = Array.isArray(r.results) ? r.results : []
      const hits: { title: string; url: string }[] = []
      const summaries: string[] = []
      for (const item of results) {
        if (typeof item === 'string') {
          if (item.trim()) summaries.push(item.trim())
        } else if (item && typeof item === 'object') {
          const content = (item as { content?: unknown }).content
          if (Array.isArray(content)) {
            for (const h of content) {
              if (h && typeof h === 'object' && typeof (h as { title?: unknown }).title === 'string' && typeof (h as { url?: unknown }).url === 'string') {
                hits.push({ title: (h as { title: string }).title, url: (h as { url: string }).url })
              }
            }
          }
        }
      }
      return {
        query: typeof r.query === 'string' && r.query ? r.query : null,
        hits,
        weakSummary: summaries.join('\n'),
      }
    } catch { return null }
  })() : null
  // [紧凑过程行] 标题参数摘要：WebSearch 优先用解析出的 query，其余取 arguments 关键字段。
  //   [短行] 显示用 shortToolArgSummary（复合命令取末段 / 路径只留文件名，单行不换行）；
  //   完整值仍放 head 与 .tc-summary 的 title tooltip（点开 IN/OUT 也能看全文）。
  const wsQuery = wsData?.query ?? ''
  const summaryTip = wsQuery || toolArgSummary(tool.arguments)
  const summary = wsQuery || shortToolArgSummary(tool.arguments)
  // 工具状态：收到 tool_result（result 由 null → 有值，含空串 = 无输出成功命令）即已完成；
  //   result 仍为 null 且非 error = 执行中（OUT 未回前不应标「已完成」）。
  //   WHY：空输出成功 Bash（cmd start 开浏览器等零 stdout）后端实时推 result=""，旧实现拿
  //   result.trim()!=='' 判完成 → 空结果被当未完成 → 永久「执行中」假卡
  //   （BashTool 空输出假卡事故 2026-09-05 · 修复 B）。OUT 区显隐用内联 result.trim()!==''（下方 body）。
  // [Fix3 2026-09-09 · 对齐 CC resolvedToolUseIDs] "执行中"只在 live(活跃流式块=turn 仍在飞)成立；
  //   settled 历史里 result==null 且非 error = 孤儿(工具被取消/中断/结果缺失) → 显示"已中断"，不永久转圈。
  //   runningFront(转后台按钮) 仅 live 卡有效 —— settled 孤儿不再触发 tasksApi.list 轮询/不再有陈旧"转后台"
  //   （同时消除"任务已结束仍可点转后台→后端 400 静默"的陈旧卡）。
  // [2026-10-22 问答收敛] 已回答、等待结果：AskUserQuestion 类工具回答后、tool_result 到达前，
  //   卡片显示「已回答 · 等待结果」而不是「执行中」（事件缺失时也不再判为「已中断」）。
  const answered = useChatStore((s) => (tool.id ? s.answeredToolCalls[tool.id] != null : false))
  // [错误通道 · CCJ-ERR-013] 状态判定收敛到 classifyToolStatus（唯一入口，实时/重拉共用）：
  //   取消 → 拒绝 → 中断（内容前缀，对齐 CC UserToolResultMessage.tsx:40-104）→ is_error → 成功/进行中。
  const statusKind = classifyToolStatus({ result: tool.result, isError: tool.isError, live, answered })
  const runningFront = live && statusKind === 'running'
  const statusLabel = toolStatusLabel(statusKind, { answered })
  const statusIcon = toolStatusIcon(statusKind)
  const [bgTaskId, setBgTaskId] = useState<string | null>(null)
  useEffect(() => {
    if (!runningFront) { setBgTaskId(null); return }
    let alive = true
    // [批 3a] 显式带当前会话：不带会列出**全部会话**的后台任务（可能命中别的会话同 toolUseId 的任务
    //   → 点「转后台」作用到别的会话的对象上）。本组件 sessionId 为必填 prop。
    tasksApi.list(sessionId).then((list) => {
      if (!alive) return
      const t = (list ?? []).find((x) => x.toolUseId === tool.id && x.isBackgrounded !== true && x.status === 'running')
      if (t) setBgTaskId(t.id)
    }).catch(() => {})
    return () => { alive = false }
  }, [runningFront, tool.id, sessionId])
  const doBackground = async () => {
    if (!bgTaskId) return
    try {
      await tasksApi.background(bgTaskId)
      setBgTaskId(null)
    } catch { /* fail loud：保留按钮可重试 */ }
  }
  return (
    <>
    <div className={`tool-card${expanded ? ' open' : ''}`}>
      <button
        type="button"
        className="head"
        onClick={() => setExpanded((v) => !v)}
        aria-expanded={expanded}
        title={summaryTip ? `${name}: ${summaryTip}` : name}
      >
        <ToolTypeIcon name={name} />
        <span className={`tc-status ${statusKind}`} role="img" aria-label={statusLabel} title={statusLabel}>{statusIcon}</span>
        <span className={`name${destructive ? ' danger' : ''}`}>{name}</span>
        {summary && <span className="tc-summary" title={summaryTip}>{summary}</span>}
        {rule && (
          <span className="auto-approved" title="该工具调用已被规则自动批准">
            <svg width={9} height={9} viewBox="0 0 12 12" fill="none" stroke="currentColor" strokeWidth={1.6} aria-hidden="true">
              <path d="M2.5 6.5l2.2 2.2 4.8-5" />
            </svg>
            已自动批准（{rule}）
          </span>
        )}
        {bgTaskId && (
          <span role="button" className="tc-bg" onClick={(e) => { e.stopPropagation(); e.preventDefault(); void doBackground() }} title="转到后台继续运行（Ctrl+B）">
            转后台
          </span>
        )}
        {/* [session-create] SessionCreate 工具卡 → 显式点击打开它创建的会话（⛔ 不自动跳） */}
        {(() => {
          const target = name === 'SessionCreate' ? sessionCreateTarget(tool.result) : null
          if (!target || !onOpenSession) return null
          return (
            <span
              role="button"
              className="tc-open-session"
              onClick={(e) => { e.stopPropagation(); e.preventDefault(); onOpenSession(target) }}
              onKeyDown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.stopPropagation(); e.preventDefault(); onOpenSession(target) } }}
              tabIndex={0}
              title="打开新建的会话"
            >
              打开会话
            </span>
          )
        })()}
        <svg className="tc-chevron" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
          <path d="M6 4l4 4-4 4" />
        </svg>
      </button>
      {expanded && (astPayload ? (
        <AstToolBody payload={astPayload} />
      ) : isWs ? (
        wsData ? (
          <div className="ws-body">
            {wsData.query && <div className="ws-query">{wsData.query}</div>}
            {wsData.hits.length > 0 && (
              <ul className="ws-hits">
                {wsData.hits.map((h, i) => (
                  <li key={i} className="ws-hit">
                    <a href={h.url} target="_blank" rel="noreferrer">{h.title}</a>
                    <span className="ws-url">{h.url}</span>
                  </li>
                ))}
              </ul>
            )}
            {wsData.weakSummary ? (
              <div className="ws-summary">{wsData.weakSummary}</div>
            ) : wsData.hits.length > 0 ? (
              <div className="ws-summary ws-pending">总结中…</div>
            ) : (
              <div className="ws-pending">{tool.isError ? '搜索失败' : '搜索中…'}</div>
            )}
          </div>
        ) : (
          <div className="body">{tool.isError ? '搜索失败' : '搜索中…'}</div>
        )
      ) : (
        <div className="tc-io">
          {tool.arguments != null && tool.arguments.trim() !== '' && (
            <div className="tc-io-row">
              <span className="tc-io-label">IN</span>
              <span className="tc-io-text">{tool.arguments}</span>
            </div>
          )}
          {tool.arguments != null && tool.arguments.trim() !== '' && tool.result != null && tool.result.trim() !== '' && (
            <span className="tc-io-divider" aria-hidden />
          )}
          {tool.result != null && tool.result.trim() !== '' && (
            <div className="tc-io-row out">
              <span className="tc-io-label">OUT</span>
              <AnsiOutput text={tool.result} error={tool.isError ?? false} />
              <CopyButton text={tool.result} />
            </div>
          )}
        </div>
      ))}
    </div>
    {pendingPlan && (
      <PlanApprovalCard
        request={pendingPlan.request}
        onDecision={pendingPlan.onDecision as never}
        onPlanClearContext={pendingPlan.onPlanClearContext}
      />
    )}
    </>
  )
}

/** [并行工具组] 同一条 assistant 消息里的多个工具调用 → 收在一个父行下面（缩进子项），不再平铺成多行同级。
 *
 *  <p>父行：类型图标（取首个工具）+ 聚合状态图标 + 摘要 + 右侧 chevron；点击整行展开/收起（默认展开）。
 *  摘要优先用同轮 `tool_use_summary` 文本（由 MessageList 关联后经 `title` 传入），否则「首个工具名: 参数摘要」，
 *  再否则「并行 N 个工具」；单行不换行，完整值在 title tooltip + 子项 IN/OUT 里看。
 *  子项复用紧凑 {@link ToolCard} —— 每项的状态图标、类型图标、IN/OUT、自动批准徽标、错误/中断全部保留。 */
export function ToolGroup({ tools, matchedRule, sessionId, title, live = false, onOpenSession }: {
  tools: ToolCallDto[]
  matchedRule: string | null
  sessionId: string
  /** 同轮 tool_use_summary 文本（父行标题优先来源；缺省回落首个工具名+参数） */
  title?: string
  live?: boolean
  /** [session-create] 子项 ToolCard 的新会话跳转（透传） */
  onOpenSession?: (sessionId: string) => void
}) {
  const [open, setOpen] = useState(true)
  const first = tools[0]!
  const firstName = cleanToolName(first.name)
  const argFull = toolArgSummary(first.arguments)
  /**
   * [2026-11-03 用户实测「切换会话后同一个工具显示两遍」]
   *
   * <p><b>根因</b>：组头的兜底标题原先取「首个工具名 + 参数摘要」，而 body 里又渲染了
   * **全部**工具（含第一个）⇒ 第一个工具在视觉上出现两遍（截图：外层组头
   * `✓ Bash: find . -name "*.java"` + 内层首项 `✓ Bash find . -name "*.java"`）。
   *
   * <p><b>修法</b>：组头兜底标题改为「首个工具名 + 并行 N 个」这种**概括**表述 ——
   * 不再复述首个工具的参数（参数在 body 的子项里能看到）。
   * 有 `tool_use_summary` 文本时（`title`）不受影响 —— 那是后端给的独立摘要。
   */
  const fallback = `并行 ${tools.length} 个工具`
  const label = title?.trim() || `${firstName} · ${fallback}`
  const tip = title?.trim() || (argFull ? `${firstName}: ${argFull}` : firstName) || fallback
  // 聚合状态：任一失败 → ✗；有未完成（live=执行中 / 已结束=中断）→ ⊙/⊘；否则 ✓
  // 聚合状态：优先失败 → 拒绝/取消（内容前缀，同 ToolCard 判定入口）→ 进行中 → 中断 → 完成
  const kinds = tools.map((t) => classifyToolStatus({ result: t.result, isError: t.isError, live }))
  const statusKind: 'error' | 'rejected' | 'cancelled' | 'running' | 'interrupted' | 'done' =
    kinds.includes('error') ? 'error'
      : kinds.includes('rejected') ? 'rejected'
        : kinds.includes('cancelled') ? 'cancelled'
          : kinds.includes('running') ? 'running'
            : kinds.includes('interrupted') ? 'interrupted'
              : 'done'
  const statusIcon = toolStatusIcon(statusKind)
  const statusLabel = statusKind === 'error' ? '有工具失败'
    : statusKind === 'rejected' ? '有工具被拒绝'
      : statusKind === 'cancelled' ? '有工具被取消'
        : statusKind === 'done' ? '已完成'
          : statusKind === 'interrupted' ? '已中断' : '执行中'
  return (
    <div className={`tool-group${open ? ' open' : ''}`}>
      <button
        type="button"
        className="tg-head"
        onClick={() => setOpen((v) => !v)}
        aria-expanded={open}
        title={tip}
      >
        <ToolTypeIcon name={firstName} />
        <span className={`tc-status ${statusKind}`} role="img" aria-label={statusLabel} title={statusLabel}>{statusIcon}</span>
        <span className="tg-title">{label}</span>
        <svg className="tg-chevron" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
          <path d="M6 4l4 4-4 4" />
        </svg>
      </button>
      {open && (
        <div className="tg-body">
          {tools.map((t, i) => (
            <ToolCard key={t.id ?? i} tool={t} matchedRule={matchedRule} live={live} sessionId={sessionId} onOpenSession={onOpenSession} />
          ))}
        </div>
      )}
    </div>
  )
}

/**
 * SendUserMessage 正文渲染 · 对齐 CC {@code tools/BriefTool/UI.tsx:55-68 renderToolResultMessage 默认分支}：
 * <b>无工具边框、无 gutter 标记、无折叠</b>（源码注释逐字：{@code userFacingName() returns '' so …
 * AssistantToolUseMessage renders null (no tool chrome)}），正文 Markdown，下方附件列表。
 *
 * <p><b>WHY 不能走 ToolCard</b>：ToolCard 是「工具调用」的展示（标题 + 折叠 IN/OUT）。SendUserMessage
 * 的定位是「Claude 对用户说的话」——CC 里它读起来就是普通回复正文；而本仓原先因
 * {@code userFacingName()=''} + {@code (name ?? 'tool').trim()} 接不住空串 → 渲染成<b>无名折叠卡</b>，
 * 模型的答案被埋进折叠区。
 *
 * <p>附件行对齐 CC {@code AttachmentList}（UI.tsx:98-100）：{@code [image]}/{@code [file]} + 路径 + 大小。
 */
function SendUserMessageBody({ tool, prose = false }: { tool: NonNullable<ChatMessageDto['toolCalls']>[number]; prose?: boolean }) {
  const payload = useMemo(() => briefPayload(tool), [tool])
  // 失败态：不渲染正文/附件，只给失败文案（对齐 CC UserToolResultMessage.tsx:71-86
  //   is_error → UserToolErrorMessage，BriefTool 无 renderToolUseErrorMessage ⇒ 红字兜底）。
  //   ⛔ 顺序在 payload 判定之前 —— 失败时 briefPayload 已返回 null，落到「return null」会静默消失。
  const errText = briefErrorMessage(tool)
  if (errText !== null) return <div className="sum-error">{errText}</div>
  if (!payload) return null
  return (
    <div className="sum-body">
      {payload.message !== '' && <MarkdownTextV2 text={payload.message} className={`content md${prose ? ' markdown-prose' : ''}`} />}
      {/* 投递回执：复用定时任务运行记录那套 .run-notify（同一个视觉语义：
          ✓ 已投递到 X / ✗ 投递失败：原因）。
          ⚠️ 没有配通知目标时 delivery 为空 ⇒ 整块不渲染 ——
             不要在对话里写「未发送到任何渠道」，那会让用户以为出错了。 */}
      {payload.delivery.length > 0 && (
        <div className="sum-delivery">
          {payload.delivery.map((d, i) => (
            <span
              key={d.chatId ?? `d-${i}`}
              className={d.status === 'SENT' ? 'run-notify ok' : d.status === 'SKIPPED' ? 'run-notify' : 'run-notify err'}
            >
              {d.status === 'SENT'
                ? `✓ 已发送到 ${d.chatName ?? d.chatId ?? '目标'}${d.identity === 'USER' ? '（以你本人名义）' : ''}`
                : d.status === 'SKIPPED'
                  ? `— 跳过 ${d.chatName ?? d.chatId ?? '目标'}${d.reason ? `：${d.reason}` : ''}`
                  : `✗ 发送失败 ${d.chatName ?? d.chatId ?? '目标'}${d.reason ? `：${d.reason}` : ''}`}
            </span>
          ))}
        </div>
      )}
      {payload.attachments.length > 0 && (
        <div className="sum-attachments">
          {payload.attachments.map((a) => (
            <div className="sum-att" key={a.path}>
              <span className="sum-att-kind">{a.isImage === true ? '[image]' : '[file]'}</span>
              <span className="sum-att-path" title={a.path}>{a.path}</span>
              {a.size != null && <span className="sum-att-size"> ({formatFileSize(a.size)})</span>}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

/** [并行工具组] toolCalls → 渲染段：SendUserMessage 就地渲染（正文语义）；连续的非 brief 工具调用成组
 *  —— 多于 1 个收进一个 {@link ToolGroup} 父行，单个保持原有单行 {@link ToolCard}。
 *  `groupTitle`（同轮 tool_use_summary 文本）只交给本条消息里的第一个组，避免标题重复。 */
/**
 * RAG 链的**内部阶段**被包装成工具事件推过来（`KbQaProgress.TOOL_QUERY_UNDERSTAND` /
 * `TOOL_KNOWLEDGE_SEARCH`，源站同款进度协议）。
 *
 * <p>它们不是模型调用过的工具，画成工具卡会让用户以为智能体在调工具；
 * 而且 `query_understand` 的 ok 取决于「意图改写是否降级」，模型没配时永远是 ✗
 * （2026-11-26 用户报「快速问答正文下方出现工具调用」）。
 *
 * <p>⚠️ ReAct 的真实检索工具叫 `search_knowledge`，与这里的 `knowledge_search` 不同名，
 * 所以按名字剔除不会误伤智能体真的调用。
 */
const RAG_INTERNAL_TOOL_NAMES = new Set(['query_understand', 'knowledge_search'])

function renderToolCalls(
  calls: ToolCallDto[],
  opts: { matchedRule: string | null; sessionId: string; live?: boolean; groupTitle?: string; prose?: boolean; onOpenSession?: (sessionId: string) => void },
): ReactNode[] {
  // 正文下方只保留模型真调过的工具
  calls = calls.filter((c) => !RAG_INTERNAL_TOOL_NAMES.has((c.name ?? '').trim()))
  const out: ReactNode[] = []
  let run: ToolCallDto[] = []
  let titleAssigned = false
  const flush = () => {
    if (run.length === 0) return
    if (run.length === 1) {
      const t = run[0]!
      out.push(<ToolCard key={t.id ?? `tc-${out.length}`} tool={t} matchedRule={opts.matchedRule} live={opts.live} sessionId={opts.sessionId} onOpenSession={opts.onOpenSession} />)
    } else {
      out.push(
        <ToolGroup
          key={`tg-${run[0]!.id ?? out.length}`}
          tools={run}
          matchedRule={opts.matchedRule}
          sessionId={opts.sessionId}
          live={opts.live}
          title={titleAssigned ? undefined : opts.groupTitle}
          onOpenSession={opts.onOpenSession}
        />,
      )
      titleAssigned = true
    }
    run = []
  }
  for (const t of calls) {
    if (isSendUserMessage(t)) {
      flush()
      out.push(<SendUserMessageBody key={t.id ?? `sum-${out.length}`} tool={t} prose={opts.prose} />)
    } else {
      run.push(t)
    }
  }
  flush()
  return out
}

/**
 * [流式性能 2026-11-18 · 对齐 dsh 工具独立节点] 流式块的工具栏（**独立 memo 组件**）。
 *
 * <p><b>WHY</b>：`appendChunk` 只换块对象，`b.toolCalls` 数组沿用原引用
 * （`chatStore.appendChunk`：`{...cur, content}`）⇒ 纯文本帧本组件 props 不变、直接 bail。
 * 改造前工具栏内联在 `StreamBlockRow` 里，每帧 `renderToolCalls` 重建全部 `ToolCard`
 * （ToolCard 无 memo，函数体含 JSON 解析/参数摘要）—— 工具越多，整条流越慢。
 *
 * <p>⚠️ props 必须全稳定：`toolCalls` 数组引用 / `sessionId` / `prose`。
 */
const StreamToolList = memo(function StreamToolList({
  toolCalls, sessionId, prose = false, onOpenSession,
}: {
  toolCalls: NonNullable<ChatMessageDto['toolCalls']>
  sessionId: string
  prose?: boolean
  onOpenSession?: (sessionId: string) => void
}) {
  return <>{renderToolCalls(toolCalls, { matchedRule: null, sessionId, live: true, prose, onOpenSession })}</>
})

/** [P2-13] compact 摘要专用渲染 · 对齐 CC {@code components/CompactSummary.tsx:74-104}（auto-compact 默认分支）
 *  + {@code components/Message.tsx:140-142}（{@code case 'user': if (message.isCompactSummary) return <CompactSummary/>}）。
 *
 *  <p><b>WHY 不能当普通 user 气泡</b>：compact 摘要（role=user / author=system / isCompactSummary=true）
 *  是<b>系统产物</b>不是用户输入 —— 走 user 气泡会以用户口吻展示整段摘要正文，且被误读为「用户说过」。
 *
 *  <p><b>CC 语义映射</b>：CC 在 prompt 模式（= 本仓对话区）只显示 {@code ⏺ Conversation summarized to
 *  free up context} 标题行、正文靠 ctrl+o 进 transcript 模式才展开；本仓无 transcript 全局开关
 *  （轨迹 tab 承担 transcript 角色），故把「展开」下放为标题行内的折叠开关：默认收起 = CC prompt 语义，
 *  展开 = CC transcript 语义（正文可读）。
 *  注：CC 另一分支（{@code summarizeMetadata} 的「Summarized conversation」）本仓不可达 ——
 *  summarizeMetadata 由后端放在 {@code structuredOutput} 内（PartialCompactConversation.buildSummaryMessage），
 *  前端 DTO 不出站该字段；故只实现默认分支（保持数据可得性诚实，不臆造计数/方向）。 */
function CompactSummaryCard({ msg, highlighted }: { msg: ChatMessageDto; highlighted?: boolean }) {
  const [expanded, setExpanded] = useState(false)
  const text = msg.content ?? ''
  return (
    <div className={`msg compact-summary${highlighted ? ' jump-highlight' : ''}`} data-msg-id={msg.id}>
      <div className="cs-head">
        <span className="cs-dot" aria-hidden>⏺</span>
        <span className="cs-badge">已压缩</span>
        <span className="cs-title">对话历史已总结</span>
        {text.trim() !== '' && (
          <button type="button" className="cs-toggle" onClick={() => setExpanded((v) => !v)} aria-expanded={expanded}>
            {expanded ? '收起摘要' : '查看摘要'}
          </button>
        )}
      </div>
      {expanded && text.trim() !== '' && (
        <div className="cs-body">
          <MarkdownTextV2 text={text} className="cs-text md" />
        </div>
      )}
    </div>
  )
}

/** [P2-15] Stop hook 摘要行 · 对齐 CC {@code SystemTextMessage.tsx:151-254 StopHookSummaryMessage}
 *  （默认分支：{@code ⏺ Ran N stop hooks} + 逐条错误 + 阻止继续原因）。
 *
 *  <p><b>元数据型内容</b>（hook 计数 / 错误列表 / 阻止原因），不是对话正文 —— 独立摘要行渲染，
 *  绝不当普通 user/assistant 气泡。
 *
 *  <p>可见性门与 CC 一致（{@code SystemTextMessage.tsx:173-179}：{@code if (hookErrors.length === 0
 *  && !preventedContinuation && !message.hookLabel) ... return null}）：无错误、未阻止继续、
 *  且非 label 摘要 → 不渲染（Stop/SubagentStop 生产形态 hookLabel 恒 null →
 *  即「只有出错或被阻止时才可见」）。 */
/**
 * 系统注入行（2026-11-02 用户裁定；2026-11-20 改位置）：技能清单 / 外部改文件 / hook 回执 等 meta 消息。
 *
 * <p><b>形态</b>：一行弱化的「⏺ 摘要」，点开看原始内容 —— 复用后台通知行（`.msg.task-notice`）的视觉，
 * 因为它们同属「系统说的话，不是用户说的，也不是助手说的」。
 *
 * <p><b>位置</b>（2026-11-20 用户裁定「消息末尾」）：按自身在消息序列中的位置**独立渲染**。
 * 后端把这类行 append 在当轮尾部（seq 单调）⇒ 它们天然落在消息末尾，不再被收进该轮折叠区。
 * ⛔ 不进用户气泡、不新开轮次。
 */
/** [cron-visible] 定时任务区间头：开始条（❋ + 任务名 / 开始时间）。 */
function CronRangeHead({ msg, state }: { msg: ChatMessageDto; state: string }) {
  return (
    <div className={`cron-range-head cron-${state}`} data-msg-id={msg.id}>
      <span className="cr-icon" aria-hidden="true">❋</span>
      <span className="cr-title">{msg.content || '定时任务 · 开始'}</span>
      <span className="cr-pulse" aria-hidden="true" />
    </div>
  )
}

/** [cron-visible] 定时任务区间尾：结束条（完成 / 失败 / 取消 / 运行中）。 */
function CronRangeFoot({ msg, state }: { msg?: ChatMessageDto; state: string }) {
  const icon = state === 'failed' ? '✕' : state === 'cancelled' ? '⏹' : state === 'running' ? '◌' : '✓'
  return (
    <div className={`cron-range-foot cron-${state}`} data-msg-id={msg?.id}>
      <span className="cr-icon" aria-hidden="true">{icon}</span>
      <span className="cr-text">{msg?.content ?? '定时任务 · 运行中…'}</span>
    </div>
  )
}

function SystemInjectedRow({ msg }: { msg: ChatMessageDto }) {
  const [open, setOpen] = useState(false)
  const raw = (msg.content ?? '').trim()
  return (
    <div className="msg task-notice sys-injected" data-msg-id={msg.id}>
      <button
        type="button"
        className="tn-head"
        onClick={() => setOpen((v) => !v)}
        aria-expanded={open}
        title={open ? '收起系统提示内容' : '展开系统提示内容'}
      >
        <span className="tn-icon" aria-hidden="true">⏺</span>
        <span className="tn-text">{systemRowLabel(msg)}</span>
        <svg className={`tn-caret${open ? ' open' : ''}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5}>
          <path d="M5 6.5L8 9.5L11 6.5" />
        </svg>
      </button>
      {open && <pre className="tn-body">{raw}</pre>}
    </div>
  )
}

/**
 * 系统注入行的摘要文案。
 *
 * <p>按 subtype 给人话；未知 subtype 回落到 `<system-reminder>` 内第一行有效文本。
 * 技能清单条数按正文里的 `- ` 列表项数估算（后端 SkillCatalog.formatListing 每条一行）——
 * 只用于摘要显示，⛔ 不参与任何逻辑判断。
 */
function systemRowLabel(m: ChatMessageDto): string {
  const sub = m.subtype ?? ''
  const text = (m.content ?? '').trim()
  if (sub === 'skill_listing') {
    const n = (text.match(/^- /gm) ?? []).length
    return n > 0 ? `技能清单已注入 · ${n} 项` : '技能清单已注入'
  }
  if (sub === 'edited_text_file') return '文件被外部修改'
  // 首轮日期告知（CC 2.1.322 type:"date" 附件的非 changed 形态，后端
  // AgentLoopContext.dateAttachmentMessage 产出 subtype='date'）。
  // 与下方 date_change（跨日）同一族，标签分开——否则会落到默认分支显示英文正文。
  if (sub === 'date') return '日期已告知'
  if (sub === 'date_change') return '日期变更提醒'
  if (sub === 'changed_files') return '已改动文件清单'
  if (sub === 'mcp_instructions_delta') return 'MCP 指令更新'
  // [应用选择] 尾部 meta 通知三态（后端 AgentLoopContext.maybeEmitAppSelectionNotice 产出：
  //  app_selection 首次 / app_selection_change 选择变化 / app_selection_end 清空）。
  //  不加这三行也不会丢内容，但会落到默认分支显示英文长句，不符合既有中文化口径。
  if (sub === 'app_selection') return '已选择应用'
  if (sub === 'app_selection_change') return '可用应用已更新'
  if (sub === 'app_selection_end') return '已清空应用选择'
  // [goal V253] 目标（/goal）终态溯源行 · 后端 GoalService.buildTerminalTraceMessage 产出
  //   （role=user + isMeta + author='attachment' + subtype='goal_status'）
  //   ⇒ isSystemInjectedRow 的 isMeta 分支天然覆盖 ⇒ 在对话流中按自身位置独立渲染，不开新轮、不当用户气泡。
  //   正文由后端写死「◎ 目标已达成 · N 轮」/「◎ 目标无法达成 · N 轮」⇒ 直接当摘要用。
  if (sub === 'goal_status') return text || '目标已结束'
  const inner = text.replace(/^<system-reminder>/, '').replace(/<\/system-reminder>$/, '').trim()
  const firstLine = (inner.split('\n').find((l) => l.trim() !== '') ?? '系统提示').trim()
  return firstLine.length > 60 ? `${firstLine.slice(0, 59)}…` : firstLine
}

function StopHookSummaryRow({ payload }: { payload: NonNullable<ChatMessageDto['stopHookSummary']> }) {
  const errors = payload.hookErrors ?? []
  const hasLabel = payload.hookLabel != null && payload.hookLabel !== ''
  if (errors.length === 0 && !payload.preventedContinuation && !hasLabel) return null
  const label = hasLabel ? payload.hookLabel : 'stop'
  return (
    <div className="msg stop-hook-summary">
      <div className="shs-head">
        <span className="shs-dot" aria-hidden>⏺</span>
        <span className="shs-title">
          Ran <b>{payload.hookCount}</b> {label} {payload.hookCount === 1 ? 'hook' : 'hooks'}
        </span>
      </div>
      {payload.preventedContinuation && payload.stopReason && (
        <div className="shs-line"><span className="shs-branch" aria-hidden>⎿</span>{payload.stopReason}</div>
      )}
      {errors.map((err, i) => (
        <div key={i} className="shs-line shs-error">
          <span className="shs-branch" aria-hidden>⎿</span>{label} hook error: {err}
        </div>
      ))}
    </div>
  )
}

/** 单条超长正文防护：正文 > HEAVY_CONTENT_CHARS 时只渲染截断纯文本预览 + 「查看完整内容」，
 *  展开后才走整段 mdast（MarkdownText）。否则打开含 350KB 级单条消息的会话会被一条 DOM 卡死
 *  ——窗口化只限「条数」不限「单条体积」。初始加载不被病理大消息阻塞，展开由用户主动触发。
 *  预览层已做 markdown→纯文本投影（projectPreview）：原先直接把 markdown 源文塞进
 *  <pre>，`#` 标题 / `**` 粗体 / 围栏等标记字面泄漏。投影语法与展开态**不同源** —— 用流式臂
 *  parseGfm（无 math 扩展、不跑 rescue），故行内 $$…$$ 与粘连标记（`##标题` 这类 rescue 会
 *  补空格的）在预览里保持字面，与展开态可能不同（预览少剥、不藏内容）；且投影逐行 trim，
 *  代码块缩进会被抹平 —— 均为已拍板接受的取舍。 */
const HEAVY_CONTENT_CHARS = 20_000
const HEAVY_PREVIEW_CHARS = 5_000
/**
 * 知识库引用标记 → 可点 chip。
 *
 * <p>把正文里的 `[N]`（模型输出、后端已把 `<ref id="chunk://N"/>` 展开成这个）转成 markdown 链接
 * `[N](#kb-cite-N)`：渲染成 `<a>`，点击由 MessageList 的委托转成 `onCitationClick(N)`
 * （知识库新对话据此打开右侧「文档来源」并定位到该条）。
 *
 * <p>⚠️ 只在宿主传了 `onCitationClick` 时启用（主会话零影响）；
 * 负向断言 `(?!\()` 保证不碰已有的 markdown 链接 `[1](url)`。
 */
/**
 * 正文 `[N]` 是否渲染成可点 chip 的**渲染期开关**。
 *
 * <p>为什么用模块级而不是逐层 props：`Message` / `StreamBlockRow` 都在 memo 深处，
 * props 链要穿过十几个参数；这里只在「知识库新对话」宿主传了 `onCitationClick` 时置 true，
 * 主会话（不传）保持 false ⇒ 行为与之前一致。点击处理本身仍走宿主的 `onCitationClick`。
 */
let citationChipEnabled = false
/** assistant 消息 id → (引用编号 → 文档名)：chip 上显示「▤ 文档名」，与源站一致 */
let citationTitlesByMessage: Record<string, Record<number, string>> = {}
const EMPTY_CITATION_TITLES: Record<number, string> = {}

function citeLinkify(text: string, msgId?: string): string {
  const titles = (msgId ? citationTitlesByMessage[msgId] : undefined) ?? EMPTY_CITATION_TITLES
  return text.replace(/\[(\d{1,3})\](?!\()/g, (_m, n: string) => {
    const title = titles[Number(n)]
    // 源站 chip = 图标 + 文档名；没有标题（旧数据/未命中）就退回编号
    const raw = title || n
    // 文档名里可能带 []（如 2021-12-13[千岛湖高铁].pdf）——方括号会把 markdown 链接标签提前闭合，
    // 渲染成「[▤ 2021-12-13」纯文本 + 只剩中段可点。chip 文案去掉方括号，title 仍保留全名。
    const safe = raw.replace(/[\[\]]/g, '')
    const label = safe.length > 14 ? safe.slice(0, 14) + '…' : safe
    // markdown 链接的 title 语法 → 渲染成 <a title="…">，hover 显示完整文档名
    const tip = raw.replace(/"/g, '')
    return `[▤ ${label}](#kb-cite-${n} "${tip}")`
  })
}

function ContentGuard({ text, className, onRunHtml, streaming, citeLink, citeMsgId}: { text: string; className: string; onRunHtml?: (code: string) => void; streaming?: boolean; citeLink?: boolean; citeMsgId?: string}) {
  const heavy = text.length > HEAVY_CONTENT_CHARS
  const [expanded, setExpanded] = useState(false)
  // 预览：先按字符截断源文、再投影（顺序不可换 —— 反过来会对 >20KB 全文 parse，
  // 正好抵消本组件「不 parse 超长正文」的存在理由）。
  // 投影用流式臂语法（parseGfm：无 math 扩展、不跑 rescue），故行内 $$…$$ 与粘连标记
  // （##标题 这类 rescue 会补空格的）在此保持字面，与展开态可能不同 —— 已拍板接受。
  // 另：投影逐行 trim，代码块缩进会抹平（<pre> 预览的已知取舍）。
  // useMemo 必须位于提前 return 之前（守 hooks 顺序），但 heavy 短路不可省：text 来自
  // msg.content，流式期间每帧变化，不短路则每条正常消息（≤20000 字符）在流式期间每帧都会
  // 白跑一次非增量 micromark 解析，而 MarkdownText 本身已是增量解析 —— 这笔是净增开销。
  // 该值仅在「heavy 且未展开」分支被读（heavy=false 必然走上面的提前 return），
  // 故短路产生的 '' 不会被读到。注意投影本身也可能返回空串（例如切片全是
  // thematicBreak/definition），那种空预览是已知边界，非本短路所致。
  const shown = useMemo(
    () => (heavy ? projectPreview(text, HEAVY_PREVIEW_CHARS) : ''),
    [text, heavy],
  )
  const body = (citeLink ?? citationChipEnabled) ? citeLinkify(text, citeMsgId) : text
  if (!heavy || expanded) return <MarkdownTextV2 text={body} className={className} streaming={streaming} onRunHtml={onRunHtml} />
  return (
    <div className={className}>
      <pre className="heavy-preview">{shown}{text.length > HEAVY_PREVIEW_CHARS ? '…' : ''}</pre>
      <button type="button" className="heavy-expand" onClick={() => setExpanded(true)} title="展开后需渲染完整内容，可能短暂卡顿">
        查看完整内容（本条 {Math.round(text.length / 1024)}KB · 展开较耗资源）
      </button>
    </div>
  )
}

/**
 * [content-blocks] 单个 thinking 块 · **复用现有思考块折叠样式**
 * （`.thinking-wrap` / `.thinking-toggle` / `.thinking-icon` / `.thinking-caret` / `.thinking-body`，
 * 与 `msg.reasoning` 的思考块同一套视觉）。
 *
 * <p>展开态按块各自持有：历史默认收起、点击展开（与现有思考块一致）；多个 thinking 块互不影响。
 * `aria-expanded` 是新增的无障碍标注（不影响任何既有选择器/样式）。
 */
function BlockThinking({ text }: { text: string }) {
  const [open, setOpen] = useState(false)
  const bodyRef = useRef<HTMLDivElement>(null)
  // 思考窗口：展开时滚到底（只露最新内容），与 Message 里的 reasoningBlock 同行为
  useEffect(() => {
    const el = bodyRef.current
    if (el && open) el.scrollTop = el.scrollHeight
  }, [open, text])
  const tokens = Math.ceil(text.length / 4)
  return (
    <div className={`thinking-wrap${open ? ' open' : ''}`}>
      <button type="button" className="thinking-toggle" onClick={() => setOpen((v) => !v)} aria-expanded={open}>
        <svg className="thinking-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.2">
          <path d="M8 2.2v2.6M8 11.2v2.6M2.2 8h2.6M11.2 8h2.6M4.1 4.1l1.8 1.8M10.1 10.1l1.8 1.8M11.9 4.1l-1.8 1.8M5.9 10.1l-1.8 1.8" strokeLinecap="round" />
        </svg>
        <span>思考过程{tokens > 0 ? ` · ${compactNumber(tokens)} tokens` : ''}</span>
        <svg className="thinking-caret" viewBox="0 0 24 24"><path d="M9 18l6-6-6-6" /></svg>
      </button>
      {open && <div className="thinking-body" ref={bodyRef}>{text}</div>}
    </div>
  )
}

/** [content-blocks] 一个渲染段（segment）：thinking / 合并后的 text / 相邻 tool_use 组。 */
interface ContentBlockSegment {
  key: string
  kind: 'text' | 'thinking' | 'tools'
  /** 仅 kind='text' 携带合并后的正文（判定「最终答复」时要用） */
  text?: string
  node: ReactNode
}

/**
 * [content-blocks] 有序 content blocks → 按数组顺序的渲染段。
 *
 * <p><b>规则（对齐 CC 逐块 switch）</b>：
 * ① thinking 一块一段（沿用现有折叠样式）；
 * ② **连续 text 合并**成一段（`\n\n` 连接，一次 Markdown 渲染）；
 * ③ **相邻 tool_use 合成一段**：复用 {@link renderToolCalls}（1 个 → 单卡、>1 → 并行组；
 *    SendUserMessage 仍按正文语义就地渲染）；
 * ④ 中间夹了 thinking/text 即断组；文本**不搬家、不重排** —— DOM 顺序恒等于数组顺序。
 *
 * <p>tool_use 块按 `id` 关联本消息真实的 `toolCalls`（拿 result/isError 显示状态与结果）；
 * 关联不上就用块自身字段构造（`result=null` = 尚无结果，⛔ 不伪造成功）。
 */
function buildContentBlockSegments(
  blocks: ContentBlockDto[],
  opts: {
    toolCalls: ToolCallDto[]
    matchedRule: string | null
    sessionId: string
    groupTitle?: string
    prose?: boolean
    live?: boolean
    onRunHtml?: (code: string) => void
    onOpenSession?: (sessionId: string) => void
    citeMsgId?: string
  },
): ContentBlockSegment[] {
  const byId = new Map<string, ToolCallDto>()
  for (const t of opts.toolCalls) if (t.id) byId.set(t.id, t)
  const out: ContentBlockSegment[] = []
  let textRun: string[] = []
  let toolRun: ToolCallDto[] = []
  /** 同轮 `tool_use_summary` 标题只交给**第一个**并行组（与旧路径 titleAssigned 同语义） */
  let titleUsed = false
  let seq = 0
  const flushText = () => {
    if (textRun.length === 0) return
    const merged = textRun.join('\n\n')
    textRun = []
    if (merged.trim() === '') return
    out.push({
      key: `blk-text-${seq++}`,
      kind: 'text',
      text: merged,
      node: (
        <ContentGuard
          text={merged}
          className={`content md${opts.prose ? ' markdown-prose' : ''}`}
          onRunHtml={opts.onRunHtml}
          citeMsgId={opts.citeMsgId}
        />
      ),
    })
  }
  const flushTools = () => {
    if (toolRun.length === 0) return
    const run = toolRun
    toolRun = []
    const useTitle = !titleUsed && run.filter((t) => !isSendUserMessage(t)).length > 1
    if (useTitle) titleUsed = true
    out.push({
      key: `blk-tools-${run[0]!.id ?? seq++}`,
      kind: 'tools',
      node: (
        <>
          {renderToolCalls(run, {
            matchedRule: opts.matchedRule,
            sessionId: opts.sessionId,
            groupTitle: useTitle ? opts.groupTitle : undefined,
            prose: opts.prose,
            live: opts.live,
            onOpenSession: opts.onOpenSession,
          })}
        </>
      ),
    })
  }
  for (const b of blocks) {
    if (b.type === 'text') {
      flushTools()
      textRun.push(b.text ?? '')
    } else if (b.type === 'tool_use') {
      flushText()
      const id = b.id ?? null
      const hit = id ? byId.get(id) : undefined
      toolRun.push(hit ?? {
        id: id ?? `blk-tool-${seq++}`,
        name: b.name ?? null,
        arguments: b.input == null ? null : (typeof b.input === 'string' ? b.input : JSON.stringify(b.input)),
        result: null,
        isError: null,
      })
    } else if (b.type === 'thinking') {
      flushText()
      flushTools()
      const text = cleanReasoning(b.thinking)
      if (text === '') continue
      out.push({ key: `blk-think-${seq++}`, kind: 'thinking', node: <BlockThinking text={text} /> })
    }
  }
  flushText()
  flushTools()
  return out
}

/** [本轮消耗] TurnFooter 一行展示的数据（见 formatTurnUsageLabel）。 */
interface TurnUsageSummary {
  /** 本轮金额（元）· 会话累计花费差分；无可靠差分 → null（回落 tokens） */
  costYuan: number | null
  /** 本轮 input/output tokens 合计（真实 usage 优先，回落 legacy inputTokens/outputTokens） */
  inputTokens: number | null
  outputTokens: number | null
  /** 本轮模型短名（去 provider 前缀；多模型用 / 连接） */
  model: string | null
  /** 该轮最后一条消息时间（「9月3日 13:01」；相对时间兜底） */
  time: string | null
}

/** 模型全名 → 末段短名（ds-openai/deepseek-v4-flash → deepseek-v4-flash · 与 Composer 同口径）。 */
function shortModelName(name: string | null | undefined): string | null {
  if (!name) return null
  const short = (name.split('/').pop() ?? name).trim()
  return short || null
}

/** 该轮最后一条消息时间 → 「9月3日 13:01」（createdAt 解析失败回落后端人读相对时间）。 */
function formatTurnStamp(m: ChatMessageDto | null): string | null {
  if (!m) return null
  if (m.createdAt) {
    const d = new Date(m.createdAt)
    if (!Number.isNaN(d.getTime())) {
      return `${d.getMonth() + 1}月${d.getDate()}日 ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
    }
  }
  return m.time ?? null
}

/** 一行文案：`共消耗 ◇ 15.03 · GLM-5.3-Flash · 9月3日 13:01`；
 *  无金额数据 → `共消耗 ↑253.8k ↓762`（本轮 input/output 汇总）。无可展示字段 → null。 */
function formatTurnUsageLabel(u: TurnUsageSummary): string | null {
  const parts: string[] = []
  if (u.costYuan != null && u.costYuan > 0) {
    parts.push(`共消耗 ◇ ${u.costYuan.toFixed(2)}`)
  } else if (u.inputTokens != null || u.outputTokens != null) {
    const tokens = [
      u.inputTokens != null ? `↑${compactNumber(u.inputTokens)}` : '',
      u.outputTokens != null ? `↓${compactNumber(u.outputTokens)}` : '',
    ].filter(Boolean).join(' ')
    if (tokens) parts.push(`共消耗 ${tokens}`)
  }
  if (u.model) parts.push(u.model)
  if (u.time) parts.push(u.time)
  return parts.length > 0 ? parts.join(' · ') : null
}

/** [产物卡片] 本轮交付物（**最多 5 张** · 超出部分走 TurnFooter 的「查看所有产物」）。
 *
 *  <p>[2026-10-31 产物卡片改版] 与右栏「产物」tab **同一套**卡片组件 / 同一套按类型图标 /
 *  **同一个点击处理函数**（App.openArtifact）⇒ 用户在正文与右栏看到的是完全一致的产物入口。
 *
 *  <p>[2026-11-01 用户裁定] 取**最新的 5 个**（后端已按 {@code updated_at} 倒序 ⇒ 取前 5）；
 *  不够 5 个就按实际有几个显示几个。 */
function TurnArtifacts({ items, onOpen, onEdit, onOpenInBrowser }: {
  items: SessionArtifactDto[]
  onOpen?: (a: SessionArtifactDto) => void
  onEdit?: (a: SessionArtifactDto) => void
  onOpenInBrowser?: (a: SessionArtifactDto) => void
}) {
  return (
    <div className="msg-artifacts">
      <ArtifactCards
        items={items.slice(0, 5)}
        onOpen={onOpen}
        onEdit={onEdit}
        onOpenInBrowser={onOpenInBrowser}
      />
    </div>
  )
}

function TurnFooter({ artifactCount, changeCount, onOpen, usageLabel }: {
  artifactCount: number
  changeCount: number
  /** 右栏入口回调：只有「会话最后一条 assistant」那一轮的 footer 传（历史轮只显示用量行） */
  onOpen?: (tab: 'artifacts' | 'files' | 'sources') => void
  /** [本轮消耗] 本轮汇总一行（金额/模型/时间）；无数据 → 不渲染 */
  usageLabel?: string | null
}) {
  return (
    <div className="msg-links">
      {/* [2026-10-29 用户裁定] 产物 / 变更 / 来源是**一组**：三个入口永远同时出现，
          没有数据也显示 (0) —— 不要按数量决定是否渲染入口（否则用户会以为功能缺失）。 */}
      {onOpen && (
        <button type="button" className="msg-link" onClick={() => onOpen('artifacts')}>
          查看所有产物 <span className="n">({artifactCount})</span> <span className="arr">›</span>
        </button>
      )}
      {onOpen && (
        <button type="button" className="msg-link" onClick={() => onOpen('files')}>
          查看所有变更 <span className="n">({changeCount})</span> <span className="arr">›</span>
        </button>
      )}
      {onOpen && <button type="button" className="msg-link" onClick={() => onOpen('sources')}>来源</button>}
      {usageLabel && <span className="turn-usage">{usageLabel}</span>}
    </div>
  )
}

/** 编辑态附件 chip：投递通道给的字段 + 上传回填的 contentId（`AcceptedAttachment` 本身不含它）。 */
type EditAttachmentChip = AcceptedAttachment & { contentId?: string }

export function Message({ msg, onDelete, onRunHtml, onOpenRefFile, onOpenKbDoc, onOpenAttachment, onEditResend, onForkTurn, onEditingChange, footer, highlighted, processExpanded, collapsedTailKeep, hiddenSegCount, turnHasIntermediate, isFinalOfTurn, isRunningTurn, historicalOutcome, liveTurnMs, showProcessHeader, turnDurationMs, turnKey, onToggleProcess, showHeader, groupTitle, summaryToolName, prose = false, onOpenPeerSession, systemInjected }: {
  msg: ChatMessageDto
  onDelete: (id: string) => void
  /** [peer-message] 来源会话标题显式点击 → 打开该会话（仅点击；⛔ 渲染/事件不跳转） */
  onOpenPeerSession?: (sessionId: string) => void
  onRunHtml?: (code: string) => void
  onOpenRefFile?: (path: string) => void
  /** 知识库文档 chip 点击：传了就在页面内右侧抽屉打开（见 {@link MessageListProps.onOpenKbDoc}） */
  onOpenKbDoc?: (knowledgeId: string, title?: string | null) => void
  /** 文件附件卡点击（见 MessageListProps.onOpenAttachment）；知识库分支优先。 */
  onOpenAttachment?: (item: StandaloneAttachment) => void
  /** [用户消息编辑重发] 见 MessageListProps */
  onEditResend?: (messageId: string, newText: string, onTrimmed?: () => void, attachments?: AttachmentRequest[]) => Promise<void>
  /**
   * [编辑保护] 编辑态开关上报（id = 正在编辑的消息；null = 退出）。
   * <p><b>WHY 必须上报给列表层</b>：编辑态是本行局部 state，而渲染层的「按轮折叠」会把整轮
   * （连同本行）卸载 —— 一轮被折掉 = 编辑框与草稿一起丢。列表层据此保证「编辑中的轮不折叠」。
   */
  onEditingChange?: (messageId: string | null) => void
  /** [分叉] 从该行所在轮分叉；缺省（子代理 transcript 等非会话宿主）⇒ 不渲染操作条 */
  onForkTurn?: (sessionId: string, throughMessageId: string) => Promise<void>
  footer?: ReactNode
  /** [历史提问跳转] 本次跳转目标正是这行 → 加 .jump-highlight（1.5s 后由宿主清除） */
  highlighted?: boolean
  /** [轮次中间过程] 该轮展开态；undefined = 非轮次折叠宿主（子代理 transcript 等）→ 保持旧渲染 */
  processExpanded?: boolean
  /** [2026-11-12 用户裁定] **收起态**下本行折叠区仍要露出的「尾部段数」（含本行最后的那几段）。
   *  <p>WHY 是「段数」而不是布尔：一轮的中间过程跨多条 assistant 行，而「最新 3 段」常常
   *  跨行（0 表示本行收干净；2 表示本行只露最后 2 段）。缺省/undefined = 收起态不露任何段（旧行为）。
   *  <p>段的口径与展开态完全一致：思考块 / 灰色中间旁白 / 工具（整行合成 1 段：单卡或并行组）/ 每行系统注入。
   *  只作用于**执行中的轮**（父级只给 running turn 计算该值）。 */
  collapsedTailKeep?: number
  /** [2026-11-12 用户裁定] 收起态还剩多少段没露（状态行旁提示「隐藏了 N 项」）。 */
  hiddenSegCount?: number
  /** [2026-11-12] 该轮是否有任何可折叠中间过程（纯正文开场的轮也要显示「已完成/正在执行」开关）。 */
  turnHasIntermediate?: boolean
  /** [轮次最终段] 本行是否该轮**最后一条** assistant（决定 content 是「最终答复」还是「过程旁白」）。
   *  undefined（非轮次宿主）→ 一律按最终答复渲染，保持旧行为。 */
  isFinalOfTurn?: boolean
  /** [方案 3] 该轮是否**还在跑**（决定状态行显示「正在执行 + 动态时长 + 扫光条」而不是「已完成」）。 */
  isRunningTurn?: boolean
  /** [回放结果语义] 该轮真实结局（非实时宿主注入；主聊天不传 ⇒ 旧文案不变）。 */
  historicalOutcome?: HistoricalOutcome
  /** [方案 3] 本轮已耗时（ms · 进行中由父级每秒推进；结束态用 turnDurationMs）。 */
  liveTurnMs?: number | null
  /** 是否在该消息顶部渲染「已完成」行（每轮仅第一条含中间过程的消息渲染一次） */
  showProcessHeader?: boolean
  /** 整轮时长（ms · 无数据 → 只显示「已完成」） */
  turnDurationMs?: number | null
  /** [轮次中间过程] 所属轮次键（切换展开态用） */
  turnKey?: string
  /** 稳定的轮次展开切换回调（turnKey + 当前态） */
  onToggleProcess?: (turnKey: string, open: boolean) => void
  /** [轮次消息头合并] 是否渲染消息头（头像 + 作者 + 时间 + 徽标）。同一轮只有第一条 assistant 段为 true，
   *  后续工具/正文段传 false —— 不再重复「N nexus」；缺省 true（子代理 transcript 等非轮次宿主保持旧渲染）。 */
  showHeader?: boolean
  /** [并行工具组] 同轮 tool_use_summary 文本（该轮首个工具组的父行标题；缺省回落首个工具名+参数） */
  groupTitle?: string
  /** [摘要行图标] 同轮首个工具名（tool_use_summary 行按它选类型图标；缺省留 ⚒） */
  summaryToolName?: string
  /** [正文排版] 见 {@link MessageListProps.prose} */
  prose?: boolean
  /** [2026-11-20 用户裁定] 本轮的「系统注入行」（技能清单 / 日期告知 / deferred_tools_delta…）。
   *  渲染在该轮「已完成 / 正在执行」**状态行下方**（不再按自身 seq 跑到轮头），
   *  且跟随轮展开态 —— 收起时与折叠区一起隐藏。由父级把该轮注入行挂到状态行落点行。 */
  systemInjected?: ChatMessageDto[]
}) {
  const isUser = msg.role === 'user'
  // [轮次消息头合并] 同轮后续段不渲染头像/作者/时间/徽标；仍留同宽头像占位，保证正文/工具行与首段左对齐。
  const renderHeader = showHeader !== false
  // F25 · model_fallback_warning：role=system + subtype='informational' 的消息按「模型降级」提示渲染
  const isFallback = msg.role === 'system' && msg.subtype === 'informational'
  // [P2-15] Stop hook 摘要行（/topic/tasks 实时插入 · 元数据型展示行）：独立摘要行渲染，
  //   不进 user/assistant 气泡分支（CC SystemTextMessage.tsx:121-127 专用分派）
  const isStopHookSummary = msg.subtype === 'stop_hook_summary'
  // [P2-13] compact 摘要 user 消息（isCompactSummary=true）→ CC CompactSummary 专用渲染，
  //   不是普通用户气泡（CC Message.tsx:140-142）。kept 段为空时后端另打
  //   isVisibleInTranscriptOnly=true（对话区不展示，由 groups 过滤在上游 continue 掉）。
  const isCompactSummary = msg.role === 'user' && msg.isCompactSummary === true
  // CRON · scheduled_task_fire：定时任务触发系统通知（对齐 CC SystemTextMessage.tsx:137 「❋ 任务执行中」）
  const isScheduledFire = msg.role === 'system' && msg.subtype === 'scheduled_task_fire'
  // [cron-visible] 定时任务结束条（窗口截断 / 无开始锚时的兜底渲染；正常由 CronRangeFoot 渲染）
  const isScheduledEnd = msg.role === 'system'
    && (msg.subtype === 'scheduled_task_done' || msg.subtype === 'scheduled_task_failed'
        || msg.subtype === 'scheduled_task_cancelled')
  // 裁剪/压缩边界消息（role=system + subtype 分界线标记）：compact_boundary 自动/手动压缩分界、
  //   microcompact_boundary 微压缩、snip_boundary snip 裁剪分界；snip_marker 为 snip 内部标记（不渲染）。
  //   渲染为居中「裁剪标记条」（对齐 CC SystemTextMessage / AttachmentMessage 边界视觉：居中 muted + 分隔线）
  const isSnipMarker = msg.role === 'system' && msg.subtype === 'snip_marker'
  const isCompactBoundary = msg.role === 'system' && msg.subtype === 'compact_boundary'
  const isMicrocompactBoundary = msg.role === 'system' && msg.subtype === 'microcompact_boundary'
  const isSnipBoundary = msg.role === 'system' && msg.subtype === 'snip_boundary'
  const isBoundary = isCompactBoundary || isMicrocompactBoundary || isSnipBoundary
  // [toolsum-display] tool_use_summary 展示行（作者 attachment + subtype=tool_use_summary · 后端落库 /
  //   /topic/tasks 实时 · 不进模型上下文）→ 渲染独立置灰窄行，非用户气泡/不进输入历史
  const isToolUseSummary = msg.author === 'attachment' && msg.subtype === 'tool_use_summary'
  // [2026-11-02 用户实测「nexus 回复被切成多段」] 后台任务通知注入行（见 isNotificationInjectedUserRow）。
  //   渲染为一行可展开的弱化通知，⛔ 不是用户气泡、也不开新轮。
  const isNotificationInjected = isNotificationInjectedUserRow(msg)
  // [agent-notice] SendMessage 协作通知行（后端在子代理实际消费时落的一条 isMeta user 消息）。
  //   与上一条同视觉、不同语义：来源是 agent 名 / 「主代理」，摘要优先用 SendMessage.summary。
  const isAgentNotice = isAgentNotificationRow(msg)
  // [peer-message] 跨会话通知 = agent_message + `structuredOutput.peer_source`。
  //   ⛔ 不能沿用下面的空 author/team-lead →「主代理」回落：peer 行的 author 是来源 session id，
  //   回落会把**别的会话**冒充成本会话主代理。来源标题是他人数据，只按纯文本渲染。
  const peerSource = isAgentNotice ? readPeerSource(msg) : null
  const isPeerNotice = peerSource != null
  // [peer-failure] 投递失败通知 = agent_message + `structuredOutput.peer_failure`。
  //   语义与来信相反（我方发出未送达的回执），⛔ 不走来信卡片（没有 peer_source），
  //   也⛔ 不走下面「收到 X 通知」的普通代理通知文案 —— 独立通知条 + reason 中文映射。
  const peerFailure = isAgentNotice && peerSource == null ? readPeerFailure(msg) : null
  const isPeerFailure = peerFailure != null
  const agentNoticeLabel = (() => {
    if (!isAgentNotice || isPeerNotice || isPeerFailure) return ''
    const from = (msg.author ?? '').trim()
    const who = from === '' || from === 'team-lead' ? '主代理' : from
    const head = `收到${who}通知`
    const detail = (msg.summary ?? '').trim()
      || (msg.content ?? '').trim().replace(/\s+/g, ' ').slice(0, 80)
    return [head, formatMsgTimeAbsolute(msg), detail].filter(Boolean).join(' · ')
  })()
  /** 通知行标题：从 XML 的 <summary> 里取一句人话；取不到回落固定文案。 */
  const notificationSummary = (() => {
    if (!isNotificationInjected) return ''
    const raw = msg.content ?? ''
    const summary = /<summary>([\s\S]*?)<\/summary>/.exec(raw)?.[1]?.trim()
    const status = /<status>([\s\S]*?)<\/status>/.exec(raw)?.[1]?.trim()
    const isTask = raw.includes('<task-notification>') || raw.includes('A background agent completed a task:')
    const label = isTask ? '收到子代理通知' : '收到后台通知'
    const statusText = status === 'failed' ? '失败' : status === 'killed' ? '已中止' : status === 'completed' ? '完成' : ''
    const head = statusText ? `${label} · ${statusText}` : label
    return summary ? `${head}：${summary.replace(/\s+/g, ' ').slice(0, 80)}` : head
  })()
  // 边界标签文案（中文）：snip 有 removedUuids 时说明移除条数
  //   [死展示点清理] 原先 compact 分支还拼过「· 122k→42k」后缀 + 悬停显示 compactMetadata.summary，
  //   但后端 `CompactBoundaryMessage.toCompactMetadataMap` **从不 put** postTokens/summary 这两个 key
  //   （CC 的 compactMetadata 本身也没有它们）→ 该后缀与 tooltip 结构上永不出现。已删。
  //   压缩摘要正文改由轨迹视图经「边界↔摘要配对」读取（`utils/compactPairing.ts`）。
  const boundaryLabel = (() => {
    if (isCompactBoundary) return '已压缩 · 对话历史已总结'
    if (isMicrocompactBoundary) return '已清理 · 旧工具输出已清除'
    if (isSnipBoundary) {
      const n = msg.snipMetadata?.removedUuids?.length ?? 0
      return `已裁剪 · 历史消息已由 Snip 移除${n > 0 ? `（${n} 条）` : ''}`
    }
    return ''
  })()
  // [2026-10-29 用户裁定] 主对话鼠标移上去不再显示「删除」（消息删除能力保留在 onDelete 通道，
  //   仅隐藏入口；将来若要恢复，把下面常量改回 `isUser || msg.role === 'assistant'` 即可）。
  const deletable = false
  // FNT-SUB-01/07：author 带真实身份（非 nexus）→ 判定为子代理消息，作者区显示子代理名 + 颜色点徽标
  const isSubagent = msg.role === 'assistant' && msg.author != null && msg.author !== '' && msg.author !== 'nexus'
  // SUB-10 · 子代理身份：join key = msg.toolCallId ↔ task 事件 tool_use_id（后端实测同源）。
  //   selector 直接精确键访问 s.identities[toolCallId]（避免 resolve 内 get() 全量扫描）；
  //   未命中再按 author 精确键 + byName 兜底。无身份数据则非子代理（显示 nexus）。
  //   对齐 CC AttachmentMessage.tsx:466-479。
  const subagentId = useSubagentStore((s) => {
    const session = s.bySession[msg.sessionId] ?? {}
    return session[msg.toolCallId ?? ''] ?? session[msg.author ?? ''] ?? (msg.author ? Object.values(session).find((id) => id.name === msg.author) ?? null : null)
  })
  const subagentName = isSubagent ? (msg.author ?? subagentId?.name) : subagentId?.name
  const showSubagent = !isUser && !isFallback && (isSubagent || subagentId != null)
  // F30/F33 · finishReason 退出角标文案（stop/未知值 → null 不渲染）
  const exitLabel = FINISH_REASON_LABEL[msg.finishReason ?? ''] ?? null
  // 37 · thinking 耗时（ms → 秒，保留 1 位小数 · 对齐 dsh「思考过程 7.3s」）；无耗时 → 不追加
  const reasoningLabel = msg.reasoningDurationMs != null && msg.reasoningDurationMs > 0
    ? ` ${(msg.reasoningDurationMs / 1000).toFixed(1)}s`
    : ''
  const [hovered, setHovered] = useState(false)
  // [用户消息编辑重发] hover 元信息行（时间 / 编辑 / 复制）+ 内联编辑态：状态留在组件内，不进全局 store
  const [editing, setEditing] = useState(false)
  const [editDraft, setEditDraft] = useState('')
  const [editSending, setEditSending] = useState(false)
  // [慢裁剪提示] 裁剪超过 1s 才为 true ⇒ 按钮文案切到「正在裁剪并重新发送…」（防用户以为卡死）
  const [editSlow, setEditSlow] = useState(false)
  const [editError, setEditError] = useState<string | null>(null)
  /**
   * [2026-11-06 用户报「编辑用户消息无法粘贴图片」] 编辑态**新增**的图片。
   *
   * <p>此前编辑态只有一个 textarea：既没有粘贴处理、也没有添加入口 ⇒ 用户在编辑时
   * 完全无法补图（而主输入框 Composer 三通道俱全）。原消息自带的图走 `userImages`
   * （原样保留、随重发带上），这里只装**本次新加**的。
   *
   * <p>形状照搬 Composer 的 chip：`base64` 是 dataURL（供预览），提交时剥前缀转纯 base64
   * （后端 `Base64.decode` 与图像 block 都要求纯 base64）；`contentId` = 走 upload 腿的大图。
   */
  const [editAdded, setEditAdded] = useState<EditAttachmentChip[]>([])
  /**
   * 编辑态里**被移除的原消息附件**（图片/文件都要能删）。
   * 键：`img:<userImages 索引>` / `file:<userAttachments 索引>` —— 用原数组索引，
   * 删除只记标记、不重排数组 ⇒ 其余项的键保持不变。
   */
  const [editRemoved, setEditRemoved] = useState<Set<string>>(new Set())
  /** 正在上传的附件数（上传未回填 contentId 时禁止发送，避免发出「有 chip 收不到」） */
  const [editUploading, setEditUploading] = useState(0)
  /** 编辑态附件去重键（与 Composer.addedKeysRef 同源语义：一个 chip 一个键，移除时按键释放） */
  const editAddedKeysRef = useRef<Set<string>>(new Set())
  const [copied, setCopied] = useState(false)
  const editInputRef = useRef<HTMLTextAreaElement>(null)
  /** 编辑块本体（自动上拉的滚动目标，见下方 effect） */
  const editBoxRef = useRef<HTMLDivElement>(null)
  const copiedTimerRef = useRef<number | null>(null)
  // 编辑框自动高度：1 行起，最多 8 行（超出滚动）；14px * 1.6 ≈ 22px/行
  useEffect(() => {
    const el = editInputRef.current
    if (!editing || !el) return
    el.style.height = 'auto'
    const line = 23
    el.style.height = `${Math.min(Math.max(el.scrollHeight, line), line * 8)}px`
  }, [editing, editDraft])
  /**
   * [编辑态自动上拉] 编辑块展开后（多行文本 / 粘贴的图片行 / 底部的取消·发送）会把块的下沿
   * 顶出 `.stream` 可视区 —— 消息本来就在视口下沿时尤其明显，用户得手动滚一下才点得到发送。
   * 进入编辑态 / 文本增长 / 图片数量变化后各对齐一次：`block:'nearest'` 只在**不可见时**滚动，
   * 完全可见是空操作 ⇒ 逐键触发也不会把正在查看历史的人拽走。
   * 放在 rAF 里：上面那个 effect 刚改完 textarea 高度，要等这一帧布局落定再量位置。
   */
  useEffect(() => {
    if (!editing) return
    const id = requestAnimationFrame(() => {
      const el = editBoxRef.current
      // jsdom（单测环境）没有 scrollIntoView（与上方历史跳转同一处兜底）
      if (el && typeof el.scrollIntoView === 'function') el.scrollIntoView({ block: 'nearest' })
    })
    return () => cancelAnimationFrame(id)
  }, [editing, editDraft, editAdded.length])
  // 进入编辑态即聚焦输入框（光标落在末尾，与气泡文本连续）
  useEffect(() => {
    const el = editInputRef.current
    if (!editing || !el) return
    el.focus()
    el.setSelectionRange(el.value.length, el.value.length)
  }, [editing])
  useEffect(() => () => {
    if (copiedTimerRef.current != null) window.clearTimeout(copiedTimerRef.current)
  }, [])
  const startEdit = () => {
    setEditDraft(msg.content ?? '')
    setEditError(null)
    setEditSlow(false)
    // 每次进入编辑态都是全新草稿：新加的图片不跨次残留（去重键也一并清）；原附件的删除标记也归零
    setEditAdded([])
    setEditUploading(0)
    setEditRemoved(new Set())
    editAddedKeysRef.current.clear()
    setEditing(true)
    onEditingChange?.(msg.id)
  }
  const cancelEdit = () => {
    setEditing(false)
    onEditingChange?.(null)
    setEditError(null)
    setEditSlow(false)
  }
  /**
   * 编辑态添加附件 —— 复用主输入框同一条投递通道（`deliverAttachmentFiles`），
   * 不另写一套 FileReader：图片 ≤5MB 走 base64 直传、>5MB 走 upload 拿 contentId，
   * 拒绝/失败都**响亮**反馈（红线：不留「有 chip 但模型收不到」）。
   */
  const addEditFiles = (fileList: FileList | File[]) => {
    const files = Array.from(fileList)
    if (files.length === 0) return
    const sid = msg.sessionId
    void deliverAttachmentFiles(files, {
      sessionId: sid,
      isDuplicate: (k) => editAddedKeysRef.current.has(k),
      reserve: (k) => { editAddedKeysRef.current.add(k) },
      release: (k) => { editAddedKeysRef.current.delete(k) },
      onAccepted: (a) => {
        setEditAdded((prev) => [...prev, a])
        if (a.uploading) setEditUploading((n) => n + 1)
      },
      // ⭐ 按键回填（不是按文件名）：两张都叫 image.png 的截图必须各自定位
      onUploaded: (key, _filename, contentId) => {
        setEditAdded((prev) => prev.map((a) => (a.uploading && a.dedupKey === key ? { ...a, uploading: false, contentId } : a)))
        setEditUploading((n) => Math.max(0, n - 1))
      },
      onFailed: (key, filename, reason) => {
        setEditAdded((prev) => prev.filter((a) => a.dedupKey !== key))
        setEditUploading((n) => Math.max(0, n - 1))
        setEditError(`附件未能送达：${filename}（${reason}）`)
      },
      onRejected: (filename, reason) => {
        setEditError(reason === 'no-session'
          ? `需先打开一个会话再添加附件：${filename}`
          : `不支持的文件类型：${filename}`)
      },
      encodeDataUrl: async (file, mediaType) => {
        const bytes = new Uint8Array(await file.arrayBuffer())
        return { dataUrl: `data:${mediaType};base64,${u8ToBase64(bytes)}`, bytes }
      },
      upload: (file, s) => uploadAttachment(file, s),
    })
  }
  /**
   * 编辑框粘贴 → 附件（Ctrl+V）。通道与判定**逐字照搬 Composer.onPaste**：
   * ① `clipboardData.items`（浏览器复制位图）② `files`（资源管理器复制的图片文件，
   * WebView2 的 items 常不含 file 项）③ `navigator.clipboard.read()` 异步兜底。
   * 有图片即 `preventDefault`，避免二进制乱码落进正文。
   */
  const onEditPaste = async (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    const images: File[] = []
    for (const item of e.clipboardData?.items ?? []) {
      if (item.kind === 'file' && item.type.startsWith('image/')) {
        const f = item.getAsFile()
        if (f) images.push(f)
      }
    }
    if (images.length === 0 && e.clipboardData?.files?.length) {
      for (const f of e.clipboardData.files) {
        if (f.type.startsWith('image/')) images.push(f)
      }
    }
    if (images.length > 0) {
      e.preventDefault()
      addEditFiles(images)
      return
    }
    try {
      if (!navigator.clipboard?.read) return
      const entries = await navigator.clipboard.read()
      const files: File[] = []
      for (const entry of entries) {
        for (const type of entry.types) {
          if (type.startsWith('image/')) {
            const blob = await entry.getType(type)
            files.push(new File([blob], `clipboard-${Date.now()}.png`, { type }))
          }
        }
      }
      if (files.length) {
        e.preventDefault()
        addEditFiles(files)
      }
    } catch {
      // 无权限 / 剪贴板无图片 → 静默（正常文本粘贴不打扰）
    }
  }
  const submitEdit = async () => {
    const text = editDraft.trim()
    if (!text || editSending || !onEditResend) return
    // 上传未完成 ⇒ 不发送（否则 base64/contentId 都还没就绪，模型收不到这张图）
    if (editUploading > 0) {
      setEditError('附件上传中，请稍候')
      return
    }
    setEditSending(true)
    setEditError(null)
    // [2026-11-01] 原消息的图片附件随重发一起带上（否则「编辑后重发」会把图静默丢掉 ——
    //   用户看到编辑框里还显示着图，自然会以为图还在）。base64 直传通道：后端 resolveAttachments
    //   的 `base64 非空白` 分支直接消费，不依赖 upload 缓存（裁剪后原 contentId 可能已失效）。
    const attachments: AttachmentRequest[] = []
    userImages.forEach((img, i) => {
      if (editRemoved.has(`img:${i}`)) return
      attachments.push({ type: 'image', base64: img.base64, mediaType: img.mediaType })
    })
    // [2026-11-06] 编辑态**新加**的图片/附件（本次修复：此前编辑态无法补图）
    for (const a of editAdded) {
      let b64 = a.base64
      if (b64) {
        // dataURL → 纯 base64（后端 Base64.decode / 图像 block 都要求纯 base64）
        const m = /^data:[^;]+;base64,(.+)$/.exec(b64)
        if (m) b64 = m[1]
      }
      attachments.push({
        type: a.type,
        filename: a.filename,
        mediaType: a.mediaType,
        ...(b64 ? { base64: b64 } : {}),
        ...(a.contentId ? { contentId: a.contentId } : {}),
      })
    }
    ;(msg.userAttachments ?? []).forEach((a, i) => {
      if (a.type === 'image' || !a.filename) return
      if (editRemoved.has(`file:${i}`)) return
      attachments.push({
        type: a.type as AttachmentRequest['type'],
        filename: a.filename,
        mediaType: a.mediaType ?? undefined,
        ...(a.contentId ? { contentId: a.contentId } : {}),
        ...(a.path ? { path: a.path } : {}),
      })
    })
    // [慢裁剪提示] 裁剪若超过 1s（大会话 / 磁盘慢）才提示「正在裁剪并重新发送…」——
    //   正常路径（后端区间删除，毫秒级）不显示，避免每次都闪一下长文案。
    const slowTimer = window.setTimeout(() => setEditSlow(true), 1000)
    try {
      // onTrimmed：裁剪完成 ⇒ 立刻退出编辑态（编辑态只覆盖裁剪这一小段）；
      //   随后的发送走普通路径（乐观气泡 + 登记 activeStreams ⇒「思考中…」出现）。
      await onEditResend(msg.id, text, () => {
        window.clearTimeout(slowTimer)
        setEditSlow(false)
        setEditSending(false)
        setEditing(false)
        onEditingChange?.(null)
      }, attachments.length > 0 ? attachments : undefined)
      setEditing(false)
      onEditingChange?.(null)
    } catch {
      // 失败保持编辑态（草稿不丢），由调用方另行 toast 具体原因
      setEditError('发送失败，请重试')
    } finally {
      window.clearTimeout(slowTimer)
      setEditSlow(false)
      setEditSending(false)
    }
  }
  const copyContent = async () => {
    try {
      await navigator.clipboard?.writeText(msg.content ?? '')
      setCopied(true)
      if (copiedTimerRef.current != null) window.clearTimeout(copiedTimerRef.current)
      copiedTimerRef.current = window.setTimeout(() => setCopied(false), 1200)
    } catch { /* 剪贴板不可用（非安全上下文）→ 静默，不打断阅读 */ }
  }
  // 思考块折叠：历史消息默认收起（可手动展开）；流式消息（streaming.reasoning）保持展开
  // [2026-10-28] 历史消息的思考块默认收起：轮次展开只展开工具/过程行，
  //   思考内容必须由用户再点「思考过程」才展开（不再跟随 processExpanded 自动铺开）。
  const [showReasoning, setShowReasoning] = useState(false)
  // [轮次中间过程折叠] 折叠粒度 = 轮次（同一 userMessageId 的所有 assistant 段共享展开态）：
  //   轮次进行中 → 中间过程正常展示（不收起）；轮次结束后 → 整轮默认收起，只留最终正文 + 产物入口。
  //   SendUserMessage 是模型交付正文而非中间过程 → 始终留在正文区。
  //   processExpanded === undefined（子代理 transcript 等非轮次宿主）→ 保持旧渲染。
  const collapsible = processExpanded !== undefined
  const intermediateReasoning = cleanReasoning(msg.reasoning)
  const briefToolCalls = (msg.toolCalls ?? []).filter(isSendUserMessage)
  const intermediateToolCalls = (msg.toolCalls ?? []).filter((t) => !isSendUserMessage(t))
  /**
   * [content-blocks] 后端有序内容块（新契约）。**非空 ⇒ 按数组顺序渲染**，下面所有
   * 「思考→旁白→工具→正文」的固定模板都不参与；老消息缺省/null ⇒ 原 JSX 分支逐字不变
   * （⛔ 不为历史数据伪造块顺序）。
   */
  const contentBlocks = msg.blocks && msg.blocks.length > 0 ? msg.blocks : null
  const blockSegments = contentBlocks
    ? buildContentBlockSegments(contentBlocks, {
        toolCalls: msg.toolCalls ?? [],
        matchedRule: msg.matchedRule,
        sessionId: msg.sessionId,
        groupTitle,
        prose,
        onRunHtml,
        onOpenSession: onOpenPeerSession,
        citeMsgId: msg.id,
      })
    : null
  /**
   * 最终答复 = **末尾那段 text**（仅按最终段渲染时）。它在块序里本来就是最后一个，
   * 因此移到正文区（折叠区之后）不改变顺序；其余块一律留在折叠区。
   * 末尾不是 text（纯工具轮等）⇒ null，正文区无内容（与旧行为一致）。
   */
  const trailingBlockText = blockSegments && isFinalOfTurn !== false
    && blockSegments.length > 0 && blockSegments[blockSegments.length - 1]!.kind === 'text'
    ? blockSegments[blockSegments.length - 1]!.text ?? ''
    : null
  /** 折叠区里的块段（去掉上面那段最终答复文本）。 */
  const foldBlockSegments = blockSegments
    ? (trailingBlockText !== null ? blockSegments.slice(0, -1) : blockSegments)
    : null
  const hasIntermediate = !isUser && !isFallback && !isScheduledFire && !msg.isApiErrorMessage
    && (intermediateReasoning !== '' || intermediateToolCalls.length > 0
      // [content-blocks] 折叠区里还有思考/工具段 ⇒ 同样要有「已完成/正在执行」开关
      || (foldBlockSegments ?? []).some((s) => s.kind !== 'text'))
  /**
   * [回放结果语义] 注入的 `running` 与实时运行态（`isRunningTurn`）同视觉：状态行「正在执行」+
   * 波浪点 + 扫光条。只影响本行的**展示**，不参与 `activeTurnKeys` 的运行门控/计时。
   */
  const historicalRunning = historicalOutcome === 'running'
  const runningLike = isRunningTurn === true || historicalRunning
  const turnDuration = formatTurnDuration(turnDurationMs)
  // [2026-11-01 方案 3] 进行中的实时时长：由父级每秒推进 `liveTurnMs`（见 MessageListInner 的 tick），
  //   这里只做格式化。缺省回落 turnDurationMs（旧数据 / 非轮次宿主）。
  const liveDuration = formatTurnDuration(liveTurnMs ?? turnDurationMs)
  // 轮次展开/收起：内层思考正文跟随轮次态（展开即可读；内层 toggle 仍可单独收起本轮思考）
  useEffect(() => {
    // 轮次折叠/展开切换时，思考块始终回到收起态（用户手动展开仅在当前视图内有效）
    if (collapsible) setShowReasoning(false)
  }, [collapsible, processExpanded])
  // [思考窗口] 固定高度（约 3 行）滚动窗口：展开/内容增长时自动滚到底 —— 只露最新内容，不整段铺开
  const thinkingBodyRef = useRef<HTMLDivElement>(null)
  useEffect(() => {
    const el = thinkingBodyRef.current
    if (el && showReasoning) el.scrollTop = el.scrollHeight
  }, [showReasoning, intermediateReasoning])
  const toggleProcess = () => onToggleProcess?.(turnKey ?? '', processExpanded === true)
  /** [2026-11-02] 通知行展开态（「收到子代理通知」点开看原始 XML）。 */
  const [noticeOpen, setNoticeOpen] = useState(false)
  /** [peer-message] 内联来信卡片：正文长文「展开全文/收起」（默认收起尾部、正文默认可见）。 */
  const [peerBodyOpen, setPeerBodyOpen] = useState(false)
  /** [peer-message] 内联来信卡片：底部「来源信息」（转发链 / 回信地址）折叠态。 */
  const [peerSrcOpen, setPeerSrcOpen] = useState(false)
  /** [peer-failure] 投递失败通知：展开看原始原因 + messageId。 */
  const [failureOpen, setFailureOpen] = useState(false)
  // 图片附件放大预览（user-attach-img 点击 → lightbox）
  const [zoomImg, setZoomImg] = useState<string | null>(null)
  /**
   * [图片灯箱] Esc 关闭（此前只有「点遮罩」一条出口，用户报「关不掉」）。
   * 捕获阶段 + 阻断冒泡：灯箱开着时 Esc 只关灯箱，不连带触发编辑框的 Esc 取消编辑。
   */
  useEffect(() => {
    if (!zoomImg) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return
      e.preventDefault()
      e.stopPropagation()
      setZoomImg(null)
    }
    window.addEventListener('keydown', onKey, true)
    return () => window.removeEventListener('keydown', onKey, true)
  }, [zoomImg])
  // 图片渲染源：乐观追加 imageData（本地 base64）优先；否则按 imagePasteIds 从 imageCache 取（重拉后 batch 拉图）
  const imageCache = useChatStore((s) => s.imageCache)
  // [snip-persist] 该消息是否已被 Snip 裁剪（实时 STOMP message.boundary + F5 GET /messages 解析合并进 snippedIds）
  const snippedIds = useChatStore((s) => s.snippedIds)
  const isSnipped = (snippedIds[msg.sessionId] ?? []).includes(msg.id)
  const userImages = useMemo(() => {
    if (msg.imageData?.length) return msg.imageData
    return (msg.imagePasteIds ?? [])
      .map((id) => imageCache[msg.sessionId]?.[id])
      .filter((v): v is { mediaType: string; base64: string } => !!v)
  }, [msg.imageData, msg.imagePasteIds, msg.sessionId, imageCache])
  /** 文件附件（非图片、非知识库引用、非技能标识）· 与图片同一条 attachment 行（chat-demo 结构） */
  const userFileAtts = (msg.userAttachments ?? []).filter((a) => a.type !== 'image' && a.type !== 'kb' && a.type !== 'skill' && a.filename)
  /**
   * [技能气泡] 命令目录（按会话拉一次；同会话多条消息共享 `loadSkillCatalog` 的模块级缓存）。
   * 渲染时按 content 首个 `/name` 反查：有 displayName → 顶部 chip；没有 → 正文内联 chip。
   */
  const [skillCatalog, setSkillCatalog] = useState<CommandDto[] | null>(null)
  useEffect(() => {
    let alive = true
    void loadSkillCatalog(msg.sessionId).then((list) => { if (alive) setSkillCatalog(list) })
    return () => { alive = false }
  }, [msg.sessionId])
  /** [技能预览 2026-11-26] 点气泡里的技能 chip / 内联 `/name` → 浮层看 SKILL.md（设计稿「技能说明」）。 */
  const [skillPreview, setSkillPreview] = useState<{ name: string; entry: CommandDto; rect: DOMRect } | null>(null)
  const openSkillPreview = (el: HTMLElement, name: string, entry: CommandDto) => {
    setSkillPreview({ name, entry, rect: el.getBoundingClientRect() })
  }
  // 对齐 Harness ChatView：展开思考/工具块是内容变化而非流尖推进，不触发滚动跟随。
  //   用户上滚查历史时点开思考下拉，滚动位置保持不动（治「点开思考回到底部」）。
  // snip_marker：snip 内部标记消息，前端不渲染（仅占位记录，避免气泡噪音）
  if (isSnipMarker) return null
  // 边界消息（裁剪/压缩分界线）：渲染为居中的「裁剪标记条」，非普通消息气泡
  if (isBoundary) {
    return (
      <div className="msg boundary" data-msg-id={msg.id}>
        <div className="boundary-note">
          <span className="boundary-label">{boundaryLabel}</span>
        </div>
      </div>
    )
  }
  // tool_use_summary 摘要行：居中弱化窄行（类型图标 + 单行文本 · title 全文）——无删除、不进输入历史。
  //   能关联到本轮工具时用真实类型图标（Bash/命令类 → 终端图标，⛔ 不用通用扳手）；关联不上才留 ⚒。
  if (isToolUseSummary) {
    return (
      <div className="msg tool-use-summary" data-msg-id={msg.id}>
        <span className="tus-icon" aria-hidden="true">
          {summaryToolName ? <ToolTypeIcon name={summaryToolName} /> : '⚒'}
        </span>
        <span className="tus-text" title={msg.content ?? ''}>{msg.content}</span>
      </div>
    )
  }
  // [peer-failure] 跨会话投递失败 → 专门的通知条（**不是用户气泡、不是来信卡片、不是普通代理通知**）。
  //   数据：后端在发送方会话落库的 meta 行（structured_output.peer_failure）+ 同形实时事件。
  //   约束：纯文本渲染；标题不可点击（失败通知不需要跳转）；不提供「重发」；不生成用户轮、不切会话、不拉历史。
  if (isAgentNotice && peerFailure) {
    const rawReason = (peerFailure.reason ?? '').trim()
    return (
      <div className="msg task-notice peer-failure-notice" data-msg-id={msg.id}>
        <button
          type="button"
          className="tn-head"
          onClick={() => setFailureOpen((v) => !v)}
          aria-expanded={failureOpen}
          title={failureOpen ? '收起投递详情' : '展开投递详情'}
        >
          <span className="tn-icon" aria-hidden="true">
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} strokeLinecap="round" strokeLinejoin="round">
              <path d="M8 2.6 14.2 13.4H1.8L8 2.6Z" />
              <path d="M8 6.4v3.1" />
              <path d="M8 11.7h.01" />
            </svg>
          </span>
          <span className="tn-text">{peerFailureSentence(peerFailure)}</span>
          <svg className={`tn-caret${failureOpen ? ' open' : ''}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5}>
            <path d="M5 6.5L8 9.5L11 6.5" />
          </svg>
        </button>
        {failureOpen && (
          <div className="tn-body pfn-body">
            <div>原始原因：{rawReason === '' ? '未知' : rawReason}</div>
            <div>消息 ID：{peerFailure.messageId ?? '未知'}</div>
          </div>
        )}
      </div>
    )
  }
  // [peer-message] 跨会话来信 → **对话流内联来信卡片**（对齐 CC：来信直接出现在对话流里、正文可见）。
  //   ⛔ 普通来信不是用户气泡、不开新轮（isUserTurnRow 已排除）、不自动切到来源会话、不自动授权、不拉历史。
  //   ✅ 例外（用户 2026-11-22 裁定）：SessionCreate **派单行**（isPeerLaunchRow）既是轮起点，
  //      卡片也放进用户气泡位置（外包 .msg.user，只借用右对齐容器；无编辑/重发/附件等用户动作）。
  //   发送方/正文/属性全部按纯文本渲染（React 转义 ⇒ 不执行 HTML）；同名标题必须用来源会话 id 区分。
  //   卡片结构：头部（发送方名 + 来源 id + 来源模式 + 时间）→ 正文（默认可见，>12 行可展开）→
  //   底部（复制正文 + 折叠的转发链/回信地址）。
  //   旧的「通知条」视觉（task-notice/agent-notice）仍用于同会话子代理通知与空闲通知等非来信场景。
  if (isAgentNotice && peerSource) {
    const hopChain = peerSource.hopChain ?? []
    const content = msg.content ?? ''
    const bodyLong = peerBodyIsLong(content)
    // 来源会话标题：头部固定显示「收到消息 · 来自会话 《标题》」（用户 2026-11-21 终稿）。
    //   ⚠️ 标题是他人数据，只按文本节点渲染；缺失显示「未命名会话」并保留 id（⛔ 不用 id 冒充标题）。
    //   不再把 fromName 当标题展示：两处 peer_source 投影都没写该字段，@ 后面恒等于会话标题。
    const sourceTitle = (peerSource.sourceTitle ?? '').trim()
    const srcId = (peerSource.sourceSessionId ?? '').trim()
    // 模式只显示**声明值**：未声明就写「未声明」——⛔ 不回落成 default 冒充对方声明。
    const modeText = peerModeText(peerSource.fromMode)
    const modeDeclared = (peerSource.fromMode ?? '').trim() !== ''
    // 准入徽标（自动通过 / 手动批准；缺失 = 中性「准入未知」，不瞎猜）。
    const admission = peerAdmissionBadge(peerSource.admission, peerSource.admissionReason)
    const timeText = formatMsgTimeAbsolute(msg)
    const hasSourceDetail = hopChain.length > 0 || !!peerSource.from || !!srcId
      || !!peerSource.sourceKind || !!peerSource.messageId
    const card = (
        <div className="pm-card">
          <div className="pm-head">
            {/* 方向 + 来源固定文案：收到消息 · 来自会话《标题》。
                标题有来源 id 时**显式点击**才跳转（键盘可达）；
                ⛔ 渲染、自动展开、事件到达一律不跳；App 侧还会校验会话是否已删除。 */}
            <span className="pm-dir">收到消息</span>
            <span className="pm-from-label">来自会话</span>
            {onOpenPeerSession && srcId ? (
              <button
                type="button"
                className="pm-title pm-jump"
                title={`打开来源会话 ${srcId}`}
                onClick={() => onOpenPeerSession(srcId)}
              >
                《{sourceTitle || '未命名会话'}》
              </button>
            ) : (
              <span className={`pm-title${sourceTitle ? '' : ' is-missing'}`}>
                《{sourceTitle || '未命名会话'}》
              </span>
            )}
            {srcId ? <span className="pm-src" title={`来源会话 ${srcId}`}>{srcId}</span> : null}
            <span
              className={`pm-mode${modeDeclared ? '' : ' undeclared'}`}
              title="来源会话的权限模式（只显示发送方声明值，不继承为本会话模式）"
            >
              {modeText}
            </span>
            <span className={`pm-admission ${admission.kind}`} title="入站准入方式（服务端判定）">
              {admission.label}
            </span>
            {timeText ? <span className="pm-time">{timeText}</span> : null}
          </div>
          <div className={`pm-body${bodyLong && !peerBodyOpen ? ' clamped' : ''}`}>{content}</div>
          {bodyLong ? (
            <button
              type="button"
              className="pm-more"
              onClick={() => setPeerBodyOpen((v) => !v)}
              aria-expanded={peerBodyOpen}
            >
              {peerBodyOpen ? '收起' : '展开全文'}
            </button>
          ) : null}
          <div className="pm-foot">
            <button type="button" className="pm-copy" onClick={copyContent}>{copied ? '已复制' : '复制正文'}</button>
            {hasSourceDetail ? (
              <button
                type="button"
                className="pm-src-toggle"
                onClick={() => setPeerSrcOpen((v) => !v)}
                aria-expanded={peerSrcOpen}
              >
                {peerSrcOpen ? '收起来源信息' : '来源信息'}
              </button>
            ) : null}
          </div>
          {peerSrcOpen && hasSourceDetail ? (
            <div className="pm-meta">
              {srcId ? <div>来源会话：{srcId}</div> : null}
              {peerSource.from ? <div>回信地址：{peerSource.from}</div> : null}
              {hopChain.length > 0 ? <div>转发链：{hopChain.join(' → ')}</div> : null}
              {peerSource.sourceKind ? <div>来源类型：{peerSource.sourceKind}</div> : null}
              {peerSource.messageId ? <div>来源消息：{peerSource.messageId}</div> : null}
            </div>
          ) : null}
        </div>
    )
    // [peer-launch] 派单 = 来信卡片放在用户气泡位置（用户 2026-11-22 裁定 · 视觉 A）：
    //   气泡只作右对齐容器（透明 / 无边框 / 无阴影，样式见 .peer-launch-bubble），
    //   卡片自身保留底色与来源头。⛔ 不进普通 user 分支：没有编辑 / 重发 / 附件等用户动作。
    if (isPeerLaunchRow(msg)) {
      return (
        <div className="msg user peer-launch" data-msg-id={msg.id}>
          <div className="user-bubble peer-launch-bubble">{card}</div>
        </div>
      )
    }
    return (
      <div className="msg peer-message" data-msg-id={msg.id}>
        {card}
      </div>
    )
  }
  // [agent-notice] SendMessage 协作通知行 → 与后台通知同视觉的通知条。
  //   不是工具卡（不伪装成工具调用）、不是用户气泡（isMeta）、不开新轮（isUserTurnRow 已排除）。
  //   摘要优先 SendMessage.summary，缺失时回落正文首行；点开看全文。
  if (isAgentNotice) {
    return (
      <div className="msg task-notice agent-notice" data-msg-id={msg.id}>
        <button
          type="button"
          className="tn-head"
          onClick={() => setNoticeOpen((v) => !v)}
          aria-expanded={noticeOpen}
          title={noticeOpen ? '收起通知内容' : '展开通知内容'}
        >
          <span className="tn-icon" aria-hidden="true">
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.4} strokeLinecap="round" strokeLinejoin="round">
              <path d="M8 2.5a3.5 3.5 0 0 1 3.5 3.5v3l1 1.5H3.5l1-1.5V6A3.5 3.5 0 0 1 8 2.5Z" />
              <path d="M6.6 12.4a1.6 1.6 0 0 0 2.8 0" />
            </svg>
          </span>
          <span className="tn-text">{agentNoticeLabel}</span>
          <svg className={`tn-caret${noticeOpen ? ' open' : ''}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5}>
            <path d="M5 6.5L8 9.5L11 6.5" />
          </svg>
        </button>
        {noticeOpen && (
          <pre className="tn-body">{msg.content ?? ''}</pre>
        )}
      </div>
    )
  }
  // [2026-11-02 用户实测「nexus 回复被切成多段」] 后台任务通知行 → 一行弱化通知（可点开看原始内容）。
  //   <b>WHY 必须专用渲染</b>：这些行是 `role=user` 且（旧后端/空闲路径）`isMeta=false`，若走普通 user
  //   分支就变成一个用户气泡；而 `isUserTurnRow` 现在已按正文特征拦住它「开新轮」，所以气泡也没了 ——
  //   若此处不渲染，用户会**完全看不到**「收到了子代理通知」这件事。
  //   形态对齐用户诉求：「在正在执行下面显示『收到子代理通知』，点开能看到具体内容」。
  if (isNotificationInjected) {
    return (
      <div className="msg task-notice" data-msg-id={msg.id}>
        <button
          type="button"
          className="tn-head"
          onClick={() => setNoticeOpen((v) => !v)}
          aria-expanded={noticeOpen}
          title={noticeOpen ? '收起通知内容' : '展开通知内容'}
        >
          <span className="tn-icon" aria-hidden="true">
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.4} strokeLinecap="round" strokeLinejoin="round">
              <path d="M8 2.5a3.5 3.5 0 0 1 3.5 3.5v3l1 1.5H3.5l1-1.5V6A3.5 3.5 0 0 1 8 2.5Z" />
              <path d="M6.6 12.4a1.6 1.6 0 0 0 2.8 0" />
            </svg>
          </span>
          <span className="tn-text">{notificationSummary}</span>
          <svg className={`tn-caret${noticeOpen ? ' open' : ''}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5}>
            <path d="M5 6.5L8 9.5L11 6.5" />
          </svg>
        </button>
        {noticeOpen && (
          <pre className="tn-body">{msg.content ?? ''}</pre>
        )}
      </div>
    )
  }
  // [P2-15] Stop hook 摘要行（元数据型）→ 独立摘要行（可见性门在组件内，同 CC）
  if (isStopHookSummary && msg.stopHookSummary) {
    return <StopHookSummaryRow payload={msg.stopHookSummary} />
  }
  // [P2-13] compact 摘要 → CC CompactSummary 专用渲染（不是普通用户气泡）
  if (isCompactSummary) {
    return <CompactSummaryCard msg={msg} highlighted={highlighted} />
  }
  // [同轮段间距] 同轮非首段（消息头已合并到本轮首段）→ .turn-cont：与上一段贴近（6px），
  //   只收窄「后面紧跟同轮段」的那条；不同轮次 / 用户↔助手之间仍是 24px（见 globals.css）。
  const turnContinuation = !isUser && !isFallback && !isScheduledFire && !renderHeader
  /** 思考块（轮次折叠宿主内由外层「已完成」控制；非轮次宿主保持旧的自折叠行为）。 */
  // [2026-10-28 用户要求] 历史思考过程也要显示 token：后端无 reasoning_tokens 字段 ⇒ 按字符/4 估算（CC 口径）
  const reasoningTokens = intermediateReasoning ? Math.ceil(intermediateReasoning.length / 4) : 0
  const reasoningBlock = intermediateReasoning ? (
    <div className={`thinking-wrap${showReasoning ? ' open' : ''}`}>
      <button className="thinking-toggle" onClick={() => setShowReasoning((v) => !v)}>
        {/* [样式对齐 dsh] 思考图标 + 文案 + 折叠箭头 */}
        <svg className="thinking-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.2">
          <path d="M8 2.2v2.6M8 11.2v2.6M2.2 8h2.6M11.2 8h2.6M4.1 4.1l1.8 1.8M10.1 10.1l1.8 1.8M11.9 4.1l-1.8 1.8M5.9 10.1l-1.8 1.8" strokeLinecap="round" />
        </svg>
        <span>
          思考过程{reasoningLabel}
          {reasoningTokens > 0 ? ` · ${compactNumber(reasoningTokens)} tokens` : ''}
        </span>
        <svg className="thinking-caret" viewBox="0 0 24 24"><path d="M9 18l6-6-6-6" /></svg>
      </button>
      {showReasoning && <div className="thinking-body" ref={thinkingBodyRef}>{intermediateReasoning}</div>}
    </div>
  ) : null
  /**
   * [2026-11-12 用户裁定] 折叠区的**段序列**（展开态全量）。
   *
   * <p>段口径：思考块 / 灰色中间旁白 / 工具（整行合成 **1 段**：单卡或并行组）/ 每行系统注入 1 段。
   * <p>⚠️ 必须与 {@link MessageListInner} 侧的 `intermediateSegCount` 逐条对齐 ——
   * 那边算「尾部 N 段跨了哪些行」，这边按同一个 N 切片；口径一旦分叉，收起态露出的段就会错位。
   * <p>收起态只渲染尾部 `collapsedTailKeep` 段（该值由父级跨行累加后分给本行）。
   */
  const foldSegments: { key: string; node: ReactNode }[] = []
  if (!isUser && !isFallback && !isScheduledFire && !msg.isApiErrorMessage) {
    if (blockSegments) {
      // [content-blocks] 数组顺序即渲染顺序：思考/文本/工具按真实发生次序排，
      // ⛔ 不搬文本、不重排旁白（交替的「工具→文本→工具」在这里保持原样）。
      // 末尾那段 text 已上提到正文区（trailingBlockText）⇒ 顺序仍等价于数组顺序。
      for (const seg of foldBlockSegments!) foldSegments.push({ key: seg.key, node: seg.node })
    } else {
      if (intermediateReasoning !== '') foldSegments.push({ key: 'reasoning', node: reasoningBlock })
      // [中间旁白正文] 非最终段的 content 是过程性碎句（「设计确认…」「现在实现后端…」）
      // → 与思考/工具卡同处折叠区；展开时按原顺序显示在思考之后、工具之前。
      // ⛔ 判据用 isFinalOfTurn（undefined = 非轮次宿主 → 一律算最终，保持旧行为）。
      const narration = isFinalOfTurn === false ? (msg.content ?? '').trim() : ''
      if (narration !== '') {
        foldSegments.push({
          key: 'narration',
          node: <ContentGuard text={msg.content ?? ''} className={`content md turn-process-text${prose ? ' markdown-prose' : ''}`} onRunHtml={onRunHtml} citeMsgId={msg.id} />,
        })
      }
      // [并行工具组] 多工具 → 一个父行 + 缩进子项；单个保持单行 ToolCard
      if (intermediateToolCalls.length > 0) {
        foldSegments.push({
          key: 'tools',
          node: renderToolCalls(intermediateToolCalls, { matchedRule: msg.matchedRule, sessionId: msg.sessionId, groupTitle, prose }),
        })
      }
    }
  }
  /** 收起态要保留的尾部段数（展开态 = 0，不参与切片）。 */
  const collapsedKeep = processExpanded === true ? 0 : (collapsedTailKeep ?? 0)
  // [用户消息 hover] 时间恒带日期（同一天也显示「10月29日 15:42」，用户要求「时间和日期」）；
  //   createdAt 解析失败才回落原有的相对时间文案。
  const userStamp = (() => {
    if (msg.createdAt) {
      const d = new Date(msg.createdAt)
      if (!Number.isNaN(d.getTime())) {
        return `${d.getMonth() + 1}月${d.getDate()}日 ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
      }
    }
    return formatMsgTime(msg)
  })()
  return (
    <div
      className={`msg ${isUser ? 'user' : isFallback ? 'fallback' : isScheduledFire ? 'system-notice' : 'assistant'}${highlighted ? ' jump-highlight' : ''}${turnContinuation ? ' turn-cont' : ''}`}
      data-msg-id={msg.id}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
    >
      {hovered && (
        <div className="msg-hover-actions">
          {deletable && (
            <button
              className="delete-btn"
              onClick={() => onDelete(msg.id)}
              title="删除消息"
            >
              删除
            </button>
          )}
        </div>
      )}
      {isUser ? (
        <div className="user-msg">
          {isSnipped && (
            <div className="user-snipped"><span className="snipped-badge" title="该消息已被 Snip 裁剪，不再发送给模型">已裁剪</span></div>
          )}
          {/* 附件行（chat-demo `UserMessage.files`）：图片与文件同一个 wrap 容器、右对齐、gap 10；
              有文件时图片缩到 64（--message-file-image-size 同款机制）。
              [编辑态去重 2026-11-26] 编辑框内已有 `.user-edit-attach`（带删除按钮，且尊重 editRemoved）
              ⇒ 这里不再重复渲染，否则删掉的图仍在上方原样显示，同一张图出现两次。 */}
          {!editing && (userImages.length > 0 || userFileAtts.length > 0) && (
            <div className={`user-files${userFileAtts.length > 0 ? ' with-docs' : ''}`}>
              {userImages.map((img, i) => (
                <button
                  key={`img-${i}`}
                  type="button"
                  className="user-file-image"
                  title="点击放大"
                  onClick={() => setZoomImg(`data:${img.mediaType};base64,${img.base64}`)}
                >
                  <img src={`data:${img.mediaType};base64,${img.base64}`} alt="图片附件" />
                </button>
              ))}
              {userFileAtts.map((a, i) => {
                const ext = /\.([^./\\]+)$/.exec(a.filename ?? '')?.[1]?.toUpperCase().slice(0, 8) ?? ''
                // KB chip / 卡片上的知识库分支优先；其次宿主注入的文件附件回调（统一右栏）；
                // 都未提供时退回独立预览窗（旧行为，其它宿主零改动）。
                const open = () => {
                  if (onOpenKbDoc && a.contentId) { onOpenKbDoc(a.contentId, a.filename); return }
                  if (onOpenAttachment) { onOpenAttachment(a); return }
                  openStandalone({ type: previewKindOfAttachment(a), title: a.filename ?? '预览', item: a })
                }
                return (
                  <div
                    key={`file-${i}`}
                    className="attach-file-card user-file-card"
                    title={`点击预览：${a.filename}`}
                    role="button"
                    tabIndex={0}
                    onClick={open}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open() }
                    }}
                  >
                    <span className="attach-file-icon"><AttachFileIcon name={a.filename ?? ''} size={28} /></span>
                    <span className="attach-file-body">
                      <span className="attach-file-name">{a.filename}</span>
                      {ext && <span className="attach-file-meta">{ext}</span>}
                    </span>
                  </div>
                )
              })}
            </div>
          )}
          {/* 文件附件（PDF/Word/视频/音频）内联在 user 气泡里（文字下方 · 点击预览）——
              图片附件走上方缩略图 imageData/imagePasteIds 通道 */}
          {editing ? (
            /* [用户消息编辑重发] 编辑态：气泡位置换成输入块（底部提示 + 取消/发送）。
               [2026-11-01] 原消息的图片/附件在编辑态里**保留显示**：此前编辑块只有一个
               textarea ⇒ 用户看不到自己发过的图，也以为重发会把图带上（实际不会）。 */
            <div className="user-edit" ref={editBoxRef}>
              {userImages.length > 0 && (
                <div className="user-edit-attach">
                  {userImages.map((img, i) => {
                    if (editRemoved.has(`img:${i}`)) return null
                    const src = `data:${img.mediaType};base64,${img.base64}`
                    return (
                      <span key={i} className="user-edit-added">
                        <img
                          src={src}
                          alt="图片附件"
                          className="user-edit-thumb"
                          style={{ cursor: 'zoom-in' }}
                          title="该图片会随重新发送一并带上 · 点击放大"
                          onClick={() => setZoomImg(src)}
                        />
                        <button
                          type="button"
                          className="user-edit-added-x"
                          title="移除这张图"
                          onClick={() => setEditRemoved((prev) => new Set(prev).add(`img:${i}`))}
                        >×</button>
                      </span>
                    )
                  })}
                </div>
              )}
              {msg.userAttachments?.some((a) => a.type !== 'image' && a.filename) ? (
                <div className="user-edit-attach">
                  {(msg.userAttachments ?? []).map((a, i) => {
                    if (a.type === 'image' || !a.filename) return null
                    if (editRemoved.has(`file:${i}`)) return null
                    return (
                      <span key={i} className="user-edit-added user-edit-file" title="该附件会随重新发送一并带上">
                        <span className="attach-file-icon"><AttachFileIcon name={a.filename ?? ''} size={20} /></span>
                        <span className="uaf-name">{a.filename}</span>
                        <button
                          type="button"
                          className="user-edit-added-x"
                          title="移除该附件"
                          onClick={() => setEditRemoved((prev) => new Set(prev).add(`file:${i}`))}
                        >×</button>
                      </span>
                    )
                  })}
                </div>
              ) : null}
              <textarea
                ref={editInputRef}
                className="user-edit-input"
                value={editDraft}
                rows={1}
                disabled={editSending}
                onChange={(e) => setEditDraft(e.target.value)}
                onPaste={onEditPaste}
                onKeyDown={(e) => {
                  // Enter 发送 / Shift+Enter 换行 / Esc 取消（输入法组合中的 Enter 不算发送）
                  if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                    e.preventDefault()
                    void submitEdit()
                  } else if (e.key === 'Escape') {
                    e.preventDefault()
                    cancelEdit()
                  }
                }}
              />
              <div className="user-edit-hint">
                <svg className="ue-info" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.2} aria-hidden="true">
                  <circle cx="8" cy="8" r="6.3" />
                  <path d="M8 7.4v3.1" strokeLinecap="round" />
                  <path d="M8 5.2v.01" strokeLinecap="round" />
                </svg>
                <span>编辑后将从此处重新开始对话，已有产物不会被删除</span>
                {/* [2026-11-06 用户裁定] 补图只保留粘贴（Ctrl+V），不加「+ 图片」选择器入口。
                    粘贴本身见 textarea 的 onPaste（三通道：items / files / clipboard.read 兜底）。 */}
              </div>
              {/* [2026-11-06] 本次新加、将随重发上传的图片（可单张移除）；原消息自带的图在上方只读区 */}
              {editAdded.length > 0 && (
                <div className="user-edit-attach">
                  {editAdded.map((a) => (
                    <span key={a.dedupKey} className="user-edit-added">
                      {a.base64
                        ? (
                          <img
                            src={a.base64}
                            alt={a.filename}
                            className="user-edit-thumb"
                            style={{ cursor: 'zoom-in' }}
                            title={`${a.filename} · 点击放大`}
                            onClick={() => setZoomImg(a.base64!)}
                          />
                        )
                        : <span className="user-edit-thumb pending" title={`${a.filename}（上传中…）`} />}
                      <button
                        type="button"
                        className="user-edit-added-x"
                        title="移除这张图"
                        onClick={() => {
                          editAddedKeysRef.current.delete(a.dedupKey)
                          setEditAdded((prev) => prev.filter((x) => x.dedupKey !== a.dedupKey))
                          if (a.uploading) setEditUploading((n) => Math.max(0, n - 1))
                        }}
                      >×</button>
                    </span>
                  ))}
                </div>
              )}
              {editError && <div className="user-edit-error" role="alert">{editError}</div>}
              <div className="user-edit-actions">
                <button type="button" className="ue-cancel" onClick={cancelEdit} disabled={editSending}>取消</button>
                <button
                  type="button"
                  className="ue-send"
                  onClick={() => void submitEdit()}
                  disabled={editSending || editDraft.trim() === ''}
                >
                  {editSending ? (editSlow ? '正在裁剪并重新发送…' : '发送中…') : '发送'}
                </button>
              </div>
            </div>
          ) : (
            <>
              {/* [知识库 @引用 2026-11-13] 对齐源站 usermsg.vue：@ 的库/文件是**正文上方**独立一行
                  （.mentioned_items / .mentioned_tag），不是气泡内正文之后的附件行。
                  只渲染 type==='kb'（知识库面板写入）；上传附件仍走下面原有附件行 ⇒ 主会话零影响。 */}
              {msg.userAttachments?.some((a) => a.type === 'kb') ? (
                <div style={USER_REF_ITEMS}>
                  {msg.userAttachments.filter((a) => a.type === 'kb').map((a, i) => (
                    <span
                      key={i}
                      style={{ ...USER_REF_CHIP, cursor: a.contentId ? 'pointer' : 'default' }}
                      // 知识库文档引用（带 contentId = 文档 id）⇒ 点开独立预览，走知识库原文接口。
                      // ⚠️ 旧实现把它当普通附件（item 三态）打开 ⇒ 「缺少 url/path/base64 源」。
                      title={a.contentId ? `点击预览：${a.filename}` : (a.filename ?? undefined)}
                      role={a.contentId ? 'button' : undefined}
                      onClick={a.contentId
                        ? () => (onOpenKbDoc
                            ? onOpenKbDoc(a.contentId as string, a.filename)
                            : openStandalone({
                                type: previewKindOfAttachment({ filename: a.filename }),
                                title: a.filename ?? '预览',
                                kb: { knowledgeId: a.contentId as string },
                              }))
                        : undefined}
                    >
                      <span style={{ color: '#1664ff', display: 'inline-flex', flexShrink: 0 }}>
                        <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.4">
                          <path d="M2 4.6C2 3.8 2.6 3.1 3.5 3.1h2.2l1.2 1.6h4.6c.9 0 1.5.7 1.5 1.5v5.3c0 .8-.6 1.5-1.5 1.5h-8c-.9 0-1.5-.7-1.5-1.5z" strokeLinejoin="round" />
                        </svg>
                      </span>
                      <span style={USER_REF_NAME}>{a.filename}</span>
                    </span>
                  ))}
                </div>
              ) : null}
              {(() => {
                // 知识库轮次的 content 前缀是给模型的 runtime_context 块 ⇒ 展示前剥掉
                const shown = stripRuntimeContextForDisplay(msg.content ?? '')
                // [纯附件消息] 无正文（只发了图片/文件）⇒ 不渲染气泡壳：
                //   否则空 div 会按 .user-bubble 的背景+padding 画出一个空气泡（对齐 DSH：只有附件卡片）。
                if (!shown.trim()) return null
                // [技能气泡 2026-11-24 用户定] 按命令目录反查消息开头的 /name：
                //   有 displayName → 气泡内顶部 chip 行（Octop 式，正文不变）；
                //   没有 → 正文首个 /name 渲染成内联 chip（DSH 式）；目录未命中 → 原样。
                const skill = matchLeadingSkill(shown, skillCatalog ?? [])
                return (
                  <div className="user-bubble">
                    {skill?.named && (
                      <div className="bubble-tags">
                        <span
                          className="skill-chip"
                          role="button"
                          tabIndex={0}
                          title={`/${skill.name}${skill.entry.description ? ` · ${skill.entry.description}` : ''} · 点击查看技能说明`}
                          onClick={(e) => openSkillPreview(e.currentTarget, skill.name, skill.entry)}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter' || e.key === ' ') {
                              e.preventDefault()
                              openSkillPreview(e.currentTarget, skill.name, skill.entry)
                            }
                          }}
                        >
                          {skill.entry.icon
                            ? <img className="skill-chip-img" src={skill.entry.icon} alt="" loading="lazy" />
                            : <span className="skill-chip-fallback" aria-hidden="true">✦</span>}
                          <span className="skill-chip-label">{(skill.entry.displayName ?? '').trim()}</span>
                        </span>
                      </div>
                    )}
                    {skill ? (
                      // [DSH 同款 2026-11-24] 命中的技能命令在正文里也着色（等宽 token）；
                      //   named 时上方另有中文 chip 行，正文仍保留 /name 原文（可复制、可复现）。
                      <span className="user-text user-skill-inline">
                        <span
                          className="inline-skill"
                          role="button"
                          tabIndex={0}
                          title={`${skill.entry.description ?? `/${skill.name}`} · 点击查看技能说明`}
                          onClick={(e) => openSkillPreview(e.currentTarget, skill.name, skill.entry)}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter' || e.key === ' ') {
                              e.preventDefault()
                              openSkillPreview(e.currentTarget, skill.name, skill.entry)
                            }
                          }}
                        >{skill.token}</span>
                        {skill.rest ? <> {skill.rest}</> : null}
                      </span>
                    ) : extractAtRefs(shown).length > 0 ? (
                      <div className="user-text user-ref-text">
                        {renderUserRefText(shown, onOpenRefFile)}
                      </div>
                    ) : (
                      <ContentGuard text={shown} className="user-text md markdown-prose" onRunHtml={onRunHtml} />
                    )}
                  </div>
                )
              })()}
              {skillPreview && (
                <SkillPreviewPopover
                  name={skillPreview.name}
                  displayName={skillPreview.entry.displayName}
                  icon={skillPreview.entry.icon}
                  description={skillPreview.entry.description}
                  rect={skillPreview.rect}
                  sessionId={msg.sessionId}
                  onClose={() => setSkillPreview(null)}
                />
              )}
              {/* [用户消息编辑重发] 气泡下方 meta 行：默认隐藏 · hover 淡入（时间 + 编辑 + 复制） */}
              <div className={`user-msg-meta${hovered ? ' show' : ''}`}>
                <span className="um-time">{userStamp}</span>
                {onEditResend && (
                  <button type="button" className="um-act" title="编辑并从此处重新开始" aria-label="编辑并从此处重新开始" onClick={startEdit}>
                    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.2} aria-hidden="true">
                      <path d="M11.1 2.4l2.5 2.5-8.2 8.2-3.3.8.8-3.3z" strokeLinejoin="round" />
                      <path d="M9.7 3.8l2.5 2.5" strokeLinecap="round" />
                    </svg>
                  </button>
                )}
                <button
                  type="button"
                  className={`um-act${copied ? ' is-copied' : ''}`}
                  title={copied ? '已复制' : '复制'}
                  aria-label="复制"
                  onClick={() => void copyContent()}
                >
                  {copied ? (
                    <span className="um-copied">已复制</span>
                  ) : (
                    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.2} aria-hidden="true">
                      <rect x="5.6" y="5.6" width="7.8" height="7.8" rx="1.6" />
                      <path d="M10.4 3.6H4.2c-.8 0-1.4.6-1.4 1.4v6.2" strokeLinecap="round" />
                    </svg>
                  )}
                </button>
              </div>
            </>
          )}
        </div>
      ) : isFallback ? (
        <div className="fallback-banner">
          <div className="head"><svg className="icon" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5"><path d="M7 2L12 11H2L7 2Z" /><path d="M7 6V8.5" /><path d="M7 10V10.01" /></svg>模型降级</div>
          <div className="body">{msg.content ?? ''}</div>
        </div>
      ) : isScheduledFire ? (
        <div className="system-notice">
          <span className="sn-icon">❋</span>
          <span className="sn-text">{msg.content || '定时任务已触发，正在执行'}</span>
        </div>
      ) : isScheduledEnd ? (
        <CronRangeFoot msg={msg}
          state={msg.subtype === 'scheduled_task_failed' ? 'failed'
            : msg.subtype === 'scheduled_task_cancelled' ? 'cancelled' : 'done'} />
      ) : (
        <>
          <div className="body">
            {renderHeader ? (
              (showSubagent || isSnipped || exitLabel) && <div className="author">
                {showSubagent && (
                  <span className="author-chip">
                    <span className="author-name">
                      <span
                        className="subagent-dot"
                        style={{ background: subagentId?.color ?? subagentColor(subagentName ?? msg.author) }}
                      />
                      @{subagentName ?? '子代理'}
                    </span>
                  </span>
                )}
                {/* [2026-11-18 用户裁定] 消息头不再渲染时间（末尾已有），随品牌标一并移除。 */}
                {/* [snip-persist] 已被 Snip 裁剪的消息右上角标注「已裁剪」 */}
                {isSnipped && (
                  <span className="snipped-badge" title="该消息已被 Snip 裁剪，不再发送给模型">已裁剪</span>
                )}
                {exitLabel && (
                  <span className="exit-badge" style={{ color: FINISH_REASON_COLOR[msg.finishReason ?? ''] }}>{exitLabel}</span>
                )}
              </div>
            ) : isSnipped ? (
              // 消息头已合并到该轮首段：裁剪标注不能随消息头一起消失
              <div className="author"><span className="snipped-badge" title="该消息已被 Snip 裁剪，不再发送给模型">已裁剪</span></div>
            ) : null}
            {collapsible ? (
              <>
                {/* [2026-11-01 方案 3] 状态行：进行中 =「正在执行 · 动态时长」+ 波浪点（与「思考中」同款）；
                    已结束 =「已完成 · 时长」。两者都可点击收起/展开 —— 用户裁定「未完成也能收」。
                    进行中收起后仍保留这一行 + 扫光条 ⇒ 一眼看出还在跑，但不再占屏幕。 */}
                {showProcessHeader && (hasIntermediate || runningLike || turnHasIntermediate) && (
                  <button
                    type="button"
                    className={`turn-process-toggle${runningLike ? ' running' : ''}`}
                    onClick={toggleProcess}
                    aria-expanded={processExpanded === true}
                    title={processExpanded ? '收起本轮中间过程' : '展开本轮中间过程'}
                  >
                    <span className="turn-process-status">{runningLike
                      ? '正在执行'
                      : historicalOutcome
                        ? HISTORICAL_OUTCOME_LABEL[historicalOutcome]
                        : '已完成'}</span>
                    {runningLike && (
                      <span className="wave-dots" aria-hidden="true"><i /><i /><i /></span>
                    )}
                    {(isRunningTurn ? liveDuration : turnDuration) && (
                      <span className="turn-process-dur">· {isRunningTurn ? liveDuration : turnDuration}</span>
                    )}
                    {/* [2026-11-12 用户裁定] 收起态提示「隐藏了 N 项」，否则用户不知道箭头后还藏着内容。
                        [2026-11-13] 文案由「还有 N 项」改为「隐藏了 N 项」（用户要求）。 */}
                    {processExpanded !== true && (hiddenSegCount ?? 0) > 0 && (
                      <span className="turn-process-more">· 隐藏了 {hiddenSegCount} 项</span>
                    )}
                    <svg className={`turn-process-caret${processExpanded ? ' open' : ''}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5}>
                      <path d="M5 6.5L8 9.5L11 6.5" />
                    </svg>
                  </button>
                )}
                {/* [方案 3] 扫光条：进行中才显示，位置在状态行下方、内容上方。
                    收起态**保留**它 —— 那是「还在跑」的唯一动效线索。
                    ⛔ 必须与状态行**同条件**（showProcessHeader）：`isRunningTurn` 对该轮**每一行**
                    assistant 都成立，用它画就会每段各出一条（用户实测「扫光条有好几个」）。
                    一轮只能有一条 —— 它属于「本轮状态」，不属于任何单个 assistant 段。 */}
                {showProcessHeader && runningLike && <div className="exec-scan-line" aria-hidden="true" />}
                {/* [2026-11-20 用户裁定] 系统注入行（技能清单 / 日期 / 工具清单变化）→ 放在
                    「已完成 / 正在执行」**下方**、折叠内容之上；跟随轮展开态（收起时与折叠区一起隐藏）。
                    父级已把这些行从按 seq 的位置摘掉，只挂在本轮的承载行（状态行落点）。 */}
                {showProcessHeader && processExpanded === true && (systemInjected?.length ?? 0) > 0 && (
                  <>
                    {systemInjected!.map((im) => <SystemInjectedRow key={im.id} msg={im} />)}
                  </>
                )}
                {foldSegments.length > 0 && (processExpanded === true || collapsedKeep > 0) && (
                  <div className="turn-process-body">
                    {(processExpanded === true
                      ? foldSegments
                      : foldSegments.slice(Math.max(0, foldSegments.length - collapsedKeep))
                    ).map((seg) => <Fragment key={seg.key}>{seg.node}</Fragment>)}
                  </div>
                )}
              </>
            ) : (blockSegments ? null : reasoningBlock)}
            {msg.isApiErrorMessage ? (
              <div className="content error">
                <p>{msg.apiError ?? msg.error ?? 'API 错误'}</p>
                {msg.errorDetails && <p className="error-details">{msg.errorDetails}</p>}
              </div>
            ) : blockSegments ? (
              /* [content-blocks] 无轮折叠宿主（子代理 transcript 等）：没有折叠区可放，
                 整串块按数组顺序铺在正文位（思考块仍可各自折叠）。 */
              !collapsible && (
                <>
                  {blockSegments.map((seg) => <Fragment key={seg.key}>{seg.node}</Fragment>)}
                </>
              )
            ) : (
              /* [中间旁白正文] 非最终段的正文已在折叠区渲染过 → 正文区不再重复。
                 非轮次宿主（isFinalOfTurn === undefined）与最终段照常渲染。 */
              isFinalOfTurn !== false && (
                <ContentGuard text={msg.content ?? ''} className={`content md${prose ? ' markdown-prose' : ''}`} onRunHtml={onRunHtml} citeMsgId={msg.id} />
              )
            )}
            {/* [content-blocks] 有块时的正文 = 末尾那段 text（已在数组末尾，顺序不变）。
                空文本不渲染空 Markdown 容器。 */}
            {blockSegments && collapsible && trailingBlockText !== null && trailingBlockText.trim() !== '' && (
              <ContentGuard text={trailingBlockText} className={`content md${prose ? ' markdown-prose' : ''}`} onRunHtml={onRunHtml} citeMsgId={msg.id} />
            )}
            {/* [分叉/复制] 只有该轮最终段、非运行中：操作条紧贴**正文下方**（工具卡/产物之前）。
                `isFinalOfTurn === undefined`（子代理 transcript）不渲染，保持旧行为。
                ⛔ 不要放到 `footer` 前——footer 含产物卡片，放那里会跑到「所有产物」下面。 */}
            {isFinalOfTurn === true && msg.role === 'assistant' && !isRunningTurn && !msg.isApiErrorMessage && (
              <TurnActions
                sessionId={msg.sessionId}
                messageId={msg.id}
                content={msg.content ?? ''}
                onFork={onForkTurn}
              />
            )}
            {/* [每轮消耗上收] 原先每条 assistant 消息底部各渲染一次 ↑输入/↓输出（同轮多段反复显示）；
                现改为每轮只在 TurnFooter 汇总一行（见 TurnFooter / usageLabelByTurn）。 */}
            {/* SendUserMessage（CC BriefTool）是模型交付正文（无工具边框）→ 始终显示在正文区；
                普通工具卡（技能加载 / 运行校验等）已收进轮次「已完成」折叠区。
                非轮次折叠宿主（子代理 transcript）保持旧的按序渲染。
                [content-blocks] 有块时工具已在块序里渲染过 ⇒ 这里不再重复。 */}
            {blockSegments ? null : collapsible
              ? briefToolCalls.map((t, i) => <SendUserMessageBody key={t.id ?? i} tool={t} />)
              : renderToolCalls(msg.toolCalls ?? [], { matchedRule: msg.matchedRule, sessionId: msg.sessionId, groupTitle, prose, onOpenSession: onOpenPeerSession })}
            {/* [任务结束入口] 仅最后一条 assistant 消息、且本轮不在运行/流式中时传入（见 MessageListInner） */}
            {footer}
          </div>
        </>
      )}
      {zoomImg && (
        <div className="msg-img-zoom" onClick={() => setZoomImg(null)}>
          <img src={zoomImg} alt="图片预览" onClick={(e) => e.stopPropagation()} />
          {/* 显式关闭出口：遮罩点击在图片占满视口时几乎点不到，Esc 也不是所有用户都会试 */}
          <button
            type="button"
            className="msg-img-zoom-close"
            title="关闭预览（Esc）"
            aria-label="关闭预览"
            onClick={(e) => { e.stopPropagation(); setZoomImg(null) }}
          >×</button>
        </div>
      )}
    </div>
  )
}

// [打字机性能] 历史消息 memo 化：streaming 每 chunk 推进 → MessageList 整体 re-render，
//   但历史 msg 引用不变（store 只在 complete 追加）→ memo 短路跳过其函数体/markdown DOM diff，
//   只重渲「正在流式的最后一块」。props 引用稳定前提：onDelete=App useCallback、onRunHtml=openHtmlPreview useCallback。
const MemoMessage = memo(Message)

// [流式性能 2026-09-09] 流式块行独立订阅（对齐 deepseek-harness ChatNodeSeat：只订自己 key 的节点）。
//   父级 MessageList 只订 streamOrder（稳定 id 序）构建「顺序壳」；本行通过 selectStreamBlock(sid, blockId)
//   订阅自己的块对象 —— append 只换该块对象引用 → 仅本行重渲，历史行/其余流式块行/父级全部被 bail。
//   渲染行为与旧内联块一致：reasoning 默认展开可收起（本地态，随行卸载丢弃）、MarkdownText streaming、
//   toolCalls 卡片。class 未动。
const StreamBlockRow = memo(function StreamBlockRow({ sessionId, blockId, isStreamingTail, turnRunning, onRunHtml, showHeader = true, showProcessHeader = false, liveTurnMs = null, turnKey, processExpanded, onToggleProcess, collapsedTailKeep = 0, hiddenSegCount = 0, prose = false, onOpenSession }: {
  sessionId: string
  blockId: string
  /** [session-create] 流式期间 SessionCreate 卡的新会话跳转（透传；缺省不渲染入口） */
  onOpenSession?: (sessionId: string) => void
  isStreamingTail: boolean
  /**
   * **该轮是否仍在跑**（父级传服务端运行态 `thinking`）。
   *
   * <p><b>WHY 不能用 `activeTurnKeys`</b>：那个集合是「哪些轮**当前有流式块**」，它遍历的正是
   * `streamIds` ⇒ 只要块还在，它对每一轮恒为 `true`，无法区分「还在长」与「已写完但块未被收走」。
   * 服务端运行态（thinking/streaming vs idle）才是「这一轮还在跑吗」的权威信号。
   *
   * <p><b>它能修掉的现象</b>：块存在 ≠ 内容还在增长。两种「已写完但块未消失」的窗口：
   * ①一轮中途的工具调用之间 —— 前一段正文早写完，只是整轮没结束；
   * ②服务端已 idle、complete 尚未到达（或要等兜底对账）—— 块还没被 finalizeBlocks 转成消息。
   * 这两种情况下若仍按流式渲染（不跑 rescue），粘连的 `##标题`、表格会保持裸露，
   * 要等用户手动展开触发一次重渲才「变好」。用本标志把它们切到非流式渲染。
   */
  turnRunning: boolean
  onRunHtml: (code: string) => void
  /** [轮次消息头合并] 同轮非首段流式块不渲染消息头（见 Message.showHeader） */
  showHeader?: boolean
  /**
   * [2026-11-02 修「发送后『正在执行』不显示，刷新才有」] **本流式块承载该轮的状态行**。
   *
   * <p><b>WHY 需要这个 prop</b>：状态行原先只挂在**已落库的 assistant 消息**上
   * （`processHeaderIdByTurn` 只遍历 `kind === 'msg'`）。而用户刚发消息时，
   * 这一轮**只有流式块、还没有任何落库 assistant** ⇒ 整轮没有状态行落点
   * ⇒ 界面上看不到「正在执行」，直到 F5 从 DB 重拉出 assistant 消息才出现。
   * 现在由父级判定「本轮还没有落库 assistant」时，把状态行交给**首条流式块**渲染。
   */
  showProcessHeader?: boolean
  /** 进行中已耗时（父级每秒推进） */
  liveTurnMs?: number | null
  /** [2026-11-12 用户裁定] 所属轮次键（状态行的折叠开关用 · 与落库段共享同一份轮级展开态）。 */
  turnKey?: string
  /**
   * [2026-11-12 用户裁定] 该轮折叠态（轮级，与落库段共用 `processOpenByTurn`）。
   *
   * <p>用户原话：「正在执行 。。。 < 应该有收起来和展开的可点击的 现在不可以」。
   * 原先这里写死 `static`（不可点、无箭头），理由是「流式块没有折叠区」——
   * 但流式块本身就有 reasoning / 正文 / 工具，收起时应当只剩状态行 + 扫光条。
   * <p>缺省 undefined = 保持旧行为（总是展示内容），供非轮次宿主使用。
   */
  processExpanded?: boolean
  /** 折叠态切换（轮级；缺省则不渲染折叠开关，退回 static 状态行）。 */
  onToggleProcess?: (turnKey: string, open: boolean) => void
  /**
   * [2026-11-12 用户裁定] 收起时本流式块仍要露出的**尾部段数**（由父级跨行累加后分配）。
   * <p>与落库段的 `collapsedTailKeep` 同一口径：思考块 / 正文 / 工具整行 1 段。
   * <p>WHY：用户实测「收起后下面全空」—— 流式块是**正在写的那段**，它才是最新内容；
   * 若整块藏掉，收起态就没东西可看了。缺省/0 = 全藏（旧行为兜底）。
   */
  collapsedTailKeep?: number
  /** [2026-11-12 用户裁定] 收起态还剩多少段没露（状态行旁提示「隐藏了 N 项」）。 */
  hiddenSegCount?: number
  /** [正文排版] 见 {@link MessageListProps.prose} */
  prose?: boolean
}) {
  // 只订自身块对象：append 后该块是新对象 → 重渲；其它块 append（数组换新但本块对象引用不变）→ bail
  const b = useChatStore(selectStreamBlock(sessionId, blockId))
  // [bug-101] 流式思考块收起：行内本地态（此前父级 Record 存收起态，整表重渲；行内自持语义不变）
  // [2026-10-22 完成后自动收起] 进行中展开（看得到正在想什么），**本轮结束即收起**为一行
  //   「思考过程」；用户仍可点击重新展开（图 58 → 图 59 的诉求）。
  const [collapsed, setCollapsed] = useState(!isStreamingTail)
  useEffect(() => {
    if (!isStreamingTail) setCollapsed(true)
  }, [isStreamingTail])
  // [思考窗口] 固定高度（约 3 行）滚动窗口：展开且流式增量时自动滚到底 —— 只露最新内容，不整段铺开
  const reasoningText = cleanReasoning(b?.reasoning)
  const thinkingBodyRef = useRef<HTMLDivElement>(null)
  // [流式性能 2026-11-18] 滚底降为每 3 帧一次（原本每帧读 scrollHeight = 强制同步布局）。
  const scheduleThinkingScroll = useThrottledVisualUpdate(() => {
    const el = thinkingBodyRef.current
    if (el && !collapsed) el.scrollTop = el.scrollHeight
  })
  useEffect(() => {
    scheduleThinkingScroll()
  }, [collapsed, reasoningText, scheduleThinkingScroll])
  if (!b) return null
  // [思考耗时] 完成态展示与 DB 消息路径同口径：秒数 = 块内起止墙钟差；token = 字符/4 估算
  const reasoningTokens = b.reasoning ? Math.ceil(b.reasoning.length / 4) : 0
  const reasoningMs = b.reasoningStartedAt != null && b.reasoningEndedAt != null
    ? Math.max(0, b.reasoningEndedAt - b.reasoningStartedAt)
    : null
  // 文案与 DB 消息路径（本文件 Message 的 reasoningLabel）完全一致：秒数前置一个空格、无分隔点
  const reasoningLabel = reasoningMs != null ? ` ${(reasoningMs / 1000).toFixed(1)}s` : ''
  // [样式对齐 dsh] 进行中显示「思考中·· {tokens}」；完成显示「思考过程」
  // [2026-10-27 用户要求 · 修订] usage 只在一条 assistant 消息**结束时**上报（reasoning delta 不带
  //   usage），所以思考过程中先按已收到的 reasoning/正文**字数/4**估算输出 tokens（CC 同口径），
  //   数字才会随 delta 递增；message.usage.output_tokens 到达后改用权威值。估算值前加 "~" 明示非精确值。
  //   （旧规则「前端不做估算」因用户要求「思考过程中也要有数字」而放宽，仅限这个显示位。）
  const authoritativeTokens = b.usage?.output_tokens ?? null
  const estimatedTokens = estimateStreamTokens(reasoningText, b.content ?? '')
  const streamTokens = authoritativeTokens ?? (estimatedTokens > 0 ? estimatedTokens : null)
  const isEstimate = authoritativeTokens == null
  const tokenText = streamTokens == null
    ? null
    : streamTokens >= 1000 ? `${(streamTokens / 1000).toFixed(1)}k tokens` : `${streamTokens} tokens`
  const tokenLabel = tokenText == null ? null : `${isEstimate ? '~' : ''}${tokenText}`
  /** 进行中：思考中 + 三点波浪（+ tokens）；完成：思考过程。 */
  const thinkingRunning = isStreamingTail
  /**
   * [2026-11-12 用户裁定] 本块的**段序列**（段口径与 {@link Message} 的 foldSegments /
   * MessageListInner 的 intermediateSegCount 严格一致）：思考块 / 正文 / 工具（整行 1 段）。
   * 收起态只渲染尾部 `collapsedTailKeep` 段 —— 用户实测「收起后下面全空」的修法。
   */
  const segNodes: { key: string; node: ReactNode }[] = []
  if (reasoningText !== '') {
    segNodes.push({
      key: 'reasoning',
      node: (
        <div className={`thinking-wrap${collapsed ? '' : ' open'}`}>
          <button className="thinking-toggle" onClick={() => setCollapsed((v) => !v)}>
            {/* [样式对齐 dsh] 思考图标 + 文案 + 折叠箭头（箭头单独 class ⇒ open 时只转箭头） */}
            <svg className="thinking-icon" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.2">
              <path d="M8 2.2v2.6M8 11.2v2.6M2.2 8h2.6M11.2 8h2.6M4.1 4.1l1.8 1.8M10.1 10.1l1.8 1.8M11.9 4.1l-1.8 1.8M5.9 10.1l-1.8 1.8" strokeLinecap="round" />
            </svg>
            {/* [思考耗时] 思考中保持原样；已结束（不再尾块）= 思路同 DB 消息路径：思考过程 + 耗时 + tokens */}
            <span>
              {thinkingRunning
                ? '思考中'
                : `思考过程${reasoningLabel}${reasoningTokens > 0 ? ` · ${compactNumber(reasoningTokens)} tokens` : ''}`}
            </span>
            {thinkingRunning && (
              <span className="wave-dots" aria-hidden="true"><i /><i /><i /></span>
            )}
            {thinkingRunning && tokenLabel != null && streamTokens != null && streamTokens > 0 && (
              <span className="thinking-tokens">{tokenLabel}</span>
            )}
            <svg className="thinking-caret" viewBox="0 0 24 24"><path d="M9 18l6-6-6-6" /></svg>
          </button>
          {/* [流式性能 C1] 前缀冻结 + 尾段替换（视觉/复制与整段文本一致） */}
          {!collapsed && <div className="thinking-body" ref={thinkingBodyRef}><FrozenStreamText text={reasoningText} /></div>}
        </div>
      ),
    })
  }
  // 实时侧 dropText 等价（对齐 CC dropTextInBriefTurns 作用于流式文本）：本块含
  // SendUserMessage → 该轮助手正文是工作笔记，不展示（答案在工具正文里）。
  // [收口重渲] streaming 只在「这一块还在长」时才是 true：`isStreamingTail` = 是最后一块，
  //   `turnRunning` = 该轮仍在跑。两者都满足才走流式臂（不跑 rescue）。
  if (b.content && !isBriefBlock(b.toolCalls)) {
    segNodes.push({
      key: 'content',
      node: <MarkdownTextV2 text={citationChipEnabled ? citeLinkify(b.content, b.assistantMessageId ?? '') : b.content} streaming={isStreamingTail && turnRunning} className={prose ? 'content md markdown-prose' : 'content md'} onRunHtml={onRunHtml} />,
    })
  }
  // [并行工具组] 流式块同样成组（live=true ⇒ 未返回结果的子项显示「执行中」）
  // [流式性能 2026-11-18] 抽成 memo 组件：纯文本帧 `toolCalls` 引用不变 ⇒ 不重建任何工具卡。
  if (b.toolCalls.length > 0) {
    segNodes.push({ key: 'tools', node: <StreamToolList toolCalls={b.toolCalls} sessionId={sessionId} prose={prose} onOpenSession={onOpenSession} /> })
  }
  // [段到达顺序 2026-11-13] 上面按「思考→正文→工具」建段；但模型可能先跑工具再思考/出正文
  //   （RAG 的 query_understand 排在首个 chunk 之前），固定顺序会把晚到的思考/正文倒挂到工具上方。
  //   块上有 store 记的首次到达次序就按它重排；缺省（历史块）保持原顺序。
  if (b.segOrder?.length) {
    const rank = (key: string) => {
      const i = b.segOrder!.indexOf(key)
      return i < 0 ? Number.MAX_SAFE_INTEGER : i
    }
    segNodes.sort((x, y) => rank(x.key) - rank(y.key))
  }
  /** 展开 = 全量；收起 = 尾部 N 段（N 由父级跨行分配）。 */
  const visibleSegs = processExpanded === false
    ? segNodes.slice(Math.max(0, segNodes.length - Math.max(0, collapsedTailKeep)))
    : segNodes
  // [2026-11-12 实测] 收起态把本块**所有段都裁掉**时，外层消息壳仍会渲染 ⇒ 只剩 6px 外边距；一轮几十个块就累积成一大片空白（用户「最新没拉上去」）。
  //   既没有头、也不承载状态行 ⇒ 整块不渲染。⚠️ 头/状态行必须保留（它们是本轮唯一入口）。
  if (visibleSegs.length === 0 && !showHeader && !showProcessHeader) return null
  return (
    <div className={`msg assistant${isStreamingTail ? ' streaming' : ''}${showHeader ? '' : ' turn-cont'}`}>
      <div className="body">
        {/* [2026-11-18 用户裁定] 移除「nexus 品牌标」消息头（蓝猫 + 名字），主会话/知识库会话均不渲染。 */}
        {/* [2026-11-02] 该轮还没有落库 assistant ⇒ 由本块承载「正在执行」状态行。
            [2026-11-12 用户裁定] 这一行**也要能点**（此前写死 static + 无箭头，用户原话
            「正在执行 。。。 < 应该有收起来和展开的可点击的 现在不可以」）：
            有 onToggleProcess 时渲成与落库段同款的开关（带 caret），收起后只剩状态行 + 扫光条。 */}
        {showProcessHeader && (
          <>
            {onToggleProcess ? (
              <button
                type="button"
                className="turn-process-toggle running"
                onClick={() => onToggleProcess(turnKey ?? '', processExpanded === true)}
                aria-expanded={processExpanded === true}
                title={processExpanded ? '收起本轮中间过程' : '展开本轮中间过程'}
              >
                <span className="turn-process-status">正在执行</span>
                <span className="wave-dots" aria-hidden="true"><i /><i /><i /></span>
                {formatTurnDuration(liveTurnMs) && (
                  <span className="turn-process-dur">· {formatTurnDuration(liveTurnMs)}</span>
                )}
                {processExpanded !== true && hiddenSegCount > 0 && (
                  <span className="turn-process-more">· 隐藏了 {hiddenSegCount} 项</span>
                )}
                <svg className={`turn-process-caret${processExpanded ? ' open' : ''}`} viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5}>
                  <path d="M5 6.5L8 9.5L11 6.5" />
                </svg>
              </button>
            ) : (
              <div className="turn-process-toggle running static" role="status">
                <span className="turn-process-status">正在执行</span>
                <span className="wave-dots" aria-hidden="true"><i /><i /><i /></span>
                {formatTurnDuration(liveTurnMs) && (
                  <span className="turn-process-dur">· {formatTurnDuration(liveTurnMs)}</span>
                )}
                {processExpanded !== true && hiddenSegCount > 0 && (
                  <span className="turn-process-more">· 隐藏了 {hiddenSegCount} 项</span>
                )}
              </div>
            )}
            <div className="exec-scan-line" aria-hidden="true" />
          </>
        )}
        {/* [2026-11-12] 展开 = 全量；收起 = 尾部 N 段（见上方 visibleSegs）。
            包一层 **.turn-process-body** 与落库段同构 —— 灰旁白/工具卡间距等样式都挂在这个类下。 */}
        {visibleSegs.length > 0 && (
          <div className="turn-process-body">
            {visibleSegs.map((seg) => <Fragment key={seg.key}>{seg.node}</Fragment>)}
          </div>
        )}
      </div>
    </div>
  )
})

// ---- [轮分页 + 折叠] 分页单位 = 轮，由**后端**决定（App 首屏拉最近 3 轮、「加载更多」再拉 2 轮）----
//   [折叠显示 · 用户 2026-10-29 裁定] store 里的已加载轮**永不丢弃**（chatStore 追加路径只增不裁）；
//   比「默认展开窗口」（最近 FOLD_DEFAULT_TURNS 轮）更早的轮在**渲染层折叠成一行**
//   「已折叠 N 轮对话（点击展开）」：折叠态**不渲染 DOM**（既留数据又不占渲染），点击后本地展开（不发请求）。
//   · 折叠的轮恒为**头部连续一段**（前缀）—— 这样折叠行固定放在「加载更多」按钮下方就是正确位置；
//     中间出现「展开的早轮」时不再折后面的轮（避免折叠行与展开内容交错）。
//   · 进行中的轮（有流式块 / turn 未结束）**绝不折叠**。
//   · 「加载更多」新拉到的轮**直接展开**（用户主动要的）⇒ 记入 revealed 集合，不再折回去。
//   · F5 / 打开会话 = App 首屏只拉最近 3 轮 + revealed 为空 ⇒ 刷新后自然回到默认 3 轮（不持久化任何折叠态）。
//   ⛔ 不做触顶自动加载，只能用户点按钮（手动加载）。
/** 每次「加载更多」从后端拉取的轮数（与 App.handleLoadOlder 的 turns=2 一致，仅用于按钮文案） */
const LOAD_OLDER_TURNS = 2
/**
 * [2026-11-02 用户裁定] **执行中的可见轮数 = 1**：只留当前轮，历史全部隐藏。
 *
 * <p>用户原话：「用户发送消息后 应该只显示该用户消息和当前轮次 其他的轮次隐藏了
 * 直到完成后重新可以看到」+「当前气泡就是顶」（连上一轮都不保留）。
 *
 * <p>⚠️ 必须与 `turnEnded` 配对使用：轮次一结束，窗口立即恢复 {@link FOLD_DEFAULT_TURNS}
 * ⇒ 历史重新可见。这条「自动恢复」是本设计的关键，缺了它用户就会「往上拉拉不到」。
 */
const RUNNING_FOLD_TURNS = 1
/** 稳定空集合（折叠态零态；模块级同引用 ⇒ 不触发无谓重渲）*/
const EMPTY_FOLD_KEYS: ReadonlySet<string> = new Set<string>()
/**
 * [2026-11-12 用户裁定] 执行中的轮**收起**时，默认露出「最新 N 段」中间过程。
 *
 * <p>用户原话：「正在执行不是可以点击收缩吗 收缩下面能否做到默认展示最新内部 3 个的？」
 * 段口径与展开态完全一致（思考块 / 灰旁白 / 工具整行 1 段 / 每行系统注入 1 段），
 * 只保留**尾部** N 段。⛔ 只对执行中的轮生效：已结束的轮收起后仍只留「已完成 · 时长」一行。
 */
const COLLAPSED_TAIL_SEGMENTS = 3

function MessageListInner({ messages, sessionId, onDelete, conversationId, scrollSignal, thinking, turnRunning: turnRunningProp, historicalOutcome, onNearBottomChange, onOpenRefFile, onOpenKbDoc, onOpenAttachment, onLoadOlder, jumpToMessage, onOpenRightTab, artifacts, onOpenArtifact, onEditArtifact, onOpenArtifactInBrowser, linkBaseDirs, onLinkUnresolved, onOpenLocal, turnUsageFallback, onEditResend, onForkTurn, foldedTurnCount = 0, onExpandOlder, onCitationClick, citationTitlesByMessage: citationTitleMapByMsg, tailFooter, prose = false, pendingPlanApproval, onPlanDecision, onPlanClearContext, peerHeldItems, peerHeldActing, peerHeldRowErrors, onPeerAccept, onPeerReject, onOpenPeerSession, focusPeer }: MessageListProps) {
  // 知识库引用 chip 开关（渲染期赋值：Message 深处按它决定是否把 [N] 转成链接）
  citationChipEnabled = !!onCitationClick
  citationTitlesByMessage = citationTitleMapByMsg ?? {}
  // 点击正文里的引用 chip → 交给宿主（知识库面板据此打开右侧来源并定位）
  useEffect(() => {
    if (!onCitationClick) return
    const onDocClick = (e: MouseEvent) => {
      const a = (e.target as HTMLElement | null)?.closest?.('a[href^="#kb-cite-"]') as HTMLAnchorElement | null
      if (!a) return
      e.preventDefault()
      const n = Number(a.getAttribute('href')!.replace('#kb-cite-', ''))
      const msgId = (e.target as HTMLElement | null)?.closest?.('[data-msg-id]')?.getAttribute('data-msg-id') ?? ''
      if (Number.isFinite(n)) onCitationClick(msgId, n)
    }
    document.addEventListener('click', onDocClick)
    return () => document.removeEventListener('click', onDocClick)
  }, [onCitationClick])
  // F10 · 消息 row key 并入 conversationId（partial 压缩/裁剪后旋转）→ 触发整列表 remount
  //   useCallback 稳定引用（flatRows useMemo 依赖它 —— 每 render 新函数会让 flatRows 每 chunk 全量重建）
  const rowKey = useCallback((id: string) => (conversationId ? `${conversationId}:${id}` : id), [conversationId])
  /**
   * [编辑保护] 正在编辑的消息 id —— 折叠计算据此保证「编辑中的轮永不折叠」。
   *
   * <p><b>WHY</b>：编辑态（editing / 草稿）是 {@link Message} 的行内局部 state，而渲染层的
   * 「按轮折叠 / 执行中只留最后 1 轮」是**整轮过滤**（`visibleRows` 过滤掉 foldedSet）——
   * 一旦正在编辑的那一轮被折掉，该行直接卸载 ⇒ 编辑框与用户已经打的内容一起消失（实测必现）。
   * 触发点不止一种：运行态抖动（turnEnded false ⇒ 窗口 1 轮）、会话里插入新的轮起点
   * （IM 入站 / 派单行 / 队列消息）后「最新轮」换人、块轮兜底折叠。
   *
   * <p><b>取舍</b>：编辑是用户的显式操作，优先级高于「执行中只显示当前轮」这条显示约定 ——
   * 用户在编辑，就不能把他正在编辑的那轮藏起来。退出编辑后折叠语义立即恢复。
   */
  const [editingMsgId, setEditingMsgId] = useState<string | null>(null)
  const handleEditingChange = useCallback((messageId: string | null) => setEditingMsgId(messageId), [])
  // 切会话 → 丢弃上一个会话的编辑标记（否则残留 id 会在无关会话里给折叠窗口「开天窗」）。
  // 行内编辑态本身随会话切换一并卸载，这里只是清列表层的保护键。
  useEffect(() => { setEditingMsgId(null) }, [sessionId])
  // [流式性能] 稳定行序订阅：引用只在块增/删/finalize/clear 变化；content 追加不触碰 → 父级不被打字机逐帧重渲
  const streamIds = useChatStore(selectStreamIds(sessionId))
  // [2026-11-12 尾部 3 段] 流式块的「段数」只在内容**首现**时变化（思考首片 / 正文首片 / 首个工具）。
  // [2026-11-18 对齐 dsh 节点级订阅] 原用 streamTicks（每次 append +1）⇒ **纯文本增长帧也重渲整表**；
  //   改用 streamShape（段数之和，只在段首现/块增删变化）⇒ 文本增长帧整表 0 次重渲，
  //   只有目标 StreamBlockRow 自己重渲（滚动仍用 streamTicks 的 store.subscribe，不触发渲染）。
  //   ⛔ 不直接订阅整个 streams —— 内容逐帧推进会把整张消息表重渲。
  const streamShape = useChatStore((s) => (sessionId ? (s.streamShape[sessionId] ?? 0) : 0))
  const streamToolCount = useChatStore((s) => (sessionId
    ? (s.streams[sessionId] ?? []).reduce((n, b) => n + (b.toolCalls?.length ?? 0), 0)
    : 0))
  // [产物口径] 产物 ≠ 修改的文件：数量来自后端轮末异步抽取结果。
  const artifactCount = artifacts?.deliverables.length ?? 0
  const changeCount = useChatStore((s) => (sessionId ? (s.changedFiles[sessionId] ?? NO_CHANGED_FILES).length : 0))
  // [chat-switch-stream-align] 当前渲染会话 ref（store.subscribe 回调需读最新，闭包不捕获过期值）
  const sessionIdRef = useRef(sessionId)
  sessionIdRef.current = sessionId
  /** 本会话流式活动节拍缓存（-1 = 尚未见过首帧；见 streamTicks 说明）。 */
  const lastStreamTickRef = useRef(-1)
  const streamWrapRef = useRef<HTMLDivElement>(null)
  // [本轮消耗] 会话模型名（TurnFooter 行「本轮/会话模型名」的回退源；实时轮优先取 modelUsage 增量键）
  const sessionModelName = useChatStore((s) => (sessionId ? (s.sessions.find((x) => x.id === sessionId)?.modelName ?? null) : null))
  // [window-paging] hasMore（会话有更早历史）→ 顶部「加载更多」按钮；App onLoadOlder 拉前页 prependMessages。
  //   同时用于本轮金额判定：窗口外还有更早轮次时，首轮的「会话累计花费」不能当本轮金额。
  const hasMore = useChatStore((s) => (sessionId ? s.hasMore[sessionId] : undefined))
  const lastMsgId = messages[messages.length - 1]?.id
  // [任务结束入口] 最后一条「会渲染」的 assistant 消息：过滤判据与渲染同源（isDialogueRow），
  //   避免把入口挂到 isMeta/不可见行上（那样结构上永远看不到）。
  const lastAssistantId = useMemo(() => {
    for (let i = messages.length - 1; i >= 0; i--) {
      const m = messages[i]!
      if (m.role === 'assistant' && isDialogueRow(m)) return m.id
    }
    return null
  }, [messages])
  // 本轮结束判据：不在「思考中」占位、且无流式块。两者合计覆盖 turnRunning 的本地/服务端信号
  //   （服务端运行态无 chunk 时 thinking=true；有 chunk 时 streamIds 非空）。
  const turnEnded = !thinking && streamIds.length === 0
  /** [本轮消耗] 按轮聚合：本轮 input/output tokens 合计 + 会话累计花费/按模型花费快照 + 该轮最后一条 assistant。
   *  轮键与 groups/turnDurationByKey 同口径（最近一条 user 消息 id）。
   *  ⚠ 花费快照（totalCostUsd / modelUsage）是**会话累计**（complete 事件口径），故本轮金额 = 与上一轮差分；
   *  差分不可靠（无上轮快照 / 窗口外还有更早历史 / 有压缩裁剪边界）时回落 tokens。 */
  const turnUsage = useMemo(() => {
    type Acc = {
      input: number
      output: number
      hasInput: boolean
      hasOutput: boolean
      lastAssistant: ChatMessageDto | null
      costYuan: number | null
      /** 按模型**会话累计**花费快照（同一轮各段携带同一 complete 快照 → 覆盖而非相加） */
      modelCum: Record<string, number>
      /** [历史轮] 后端按轮聚合的**本轮**金额（不是会话累计 ⇒ 不走差分，直接展示） */
      directCostYuan: number | null
      /** [历史轮] 后端按轮聚合的模型短名 */
      directModel: string | null
    }
    const byKey = new Map<string, Acc>()
    let turnId: string | null = null
    let prevKey: string | null = null
    let lastAssistantKey: string | null = null
    for (const m of messages) {
      if (!isDialogueRow(m)) continue
      const isUserRow = isUserTurnRow(m)
      if (isUserRow) turnId = m.id
      // [usage 行口径] 与 groups / capTailTurns 同一轮键（messageTurns.turnKeyOf）
      const key: string = turnKeyOf(m, turnId ?? prevKey)
      prevKey = key
      let acc = byKey.get(key)
      if (!acc) {
        acc = { input: 0, output: 0, hasInput: false, hasOutput: false, lastAssistant: null, costYuan: null, modelCum: {}, directCostYuan: null, directModel: null }
        byKey.set(key, acc)
      }
      if (m.role !== 'assistant') continue
      acc.lastAssistant = m
      lastAssistantKey = key
      // 本轮 tokens：真实 usage 优先，回落 legacy inputTokens/outputTokens（DB 重拉态）
      const inTok = m.usage?.input_tokens ?? m.inputTokens ?? null
      const outTok = m.usage?.output_tokens ?? m.outputTokens ?? null
      if (inTok != null) { acc.input += inTok; acc.hasInput = true }
      if (outTok != null) { acc.output += outTok; acc.hasOutput = true }
      if (m.totalCostUsd != null) acc.costYuan = m.totalCostUsd
      if (m.modelUsage) {
        const snapshot: Record<string, number> = {}
        for (const [name, u] of Object.entries(m.modelUsage)) snapshot[name] = u?.costUSD ?? 0
        acc.modelCum = snapshot
      }
    }
    // [历史轮补用量] 旧轮消息在 DB 里没有 token（真实用量在 llm_usage_calls）→
    //   只给「消息级完全没 token」的轮补后端按轮聚合值；有真值的轮不覆盖（避免与 complete 事件实时值打架）。
    if (turnUsageFallback && turnUsageFallback.size > 0) {
      for (const [key, acc] of byKey) {
        if (acc.hasInput || acc.hasOutput) continue
        const fb = turnUsageFallback.get(key)
        if (!fb) continue
        if (fb.inputTokens != null) { acc.input += fb.inputTokens; acc.hasInput = true }
        if (fb.outputTokens != null) { acc.output += fb.outputTokens; acc.hasOutput = true }
        if (acc.costYuan == null && fb.costYuan != null) acc.directCostYuan = fb.costYuan
        if (fb.model) acc.directModel = shortModelName(fb.model)
      }
    }
    return { byKey, lastAssistantKey }
  }, [messages, turnUsageFallback])
  /** [本轮消耗] 每轮 → TurnFooter 一行文案（见 formatTurnUsageLabel）。 */
  const usageLabelByTurn = useMemo(() => {
    const labels = new Map<string, string>()
    const entries = [...turnUsage.byKey.entries()]
    const firstKey = entries[0]?.[0] ?? null
    // 窗口里有压缩/裁剪边界 ⇒ 首轮的「会话累计」含窗口外花费，不能当本轮金额
    const hasBoundary = messages.some((m) => m.subtype === 'compact_boundary'
      || m.subtype === 'microcompact_boundary' || m.subtype === 'snip_boundary')
    let prevCost: number | null = null
    let prevModels: Record<string, number> = {}
    for (const [key, acc] of entries) {
      const cost = acc.costYuan != null && acc.costYuan > 0 ? acc.costYuan : null
      let costYuan: number | null = null
      if (acc.directCostYuan != null) {
        // [历史轮] 后端按轮聚合的金额本身就是本轮值（不是会话累计）→ 直接展示，不做差分
        costYuan = acc.directCostYuan > 0 ? acc.directCostYuan : null
      } else if (cost != null) {
        if (prevCost != null && cost >= prevCost) costYuan = cost - prevCost
        // 窗口内第一轮且无更早历史/边界：会话从 0 起算 → 累计即本轮
        else if (prevCost == null && key === firstKey && !hasMore && !hasBoundary) costYuan = cost
      }
      // 模型：历史轮用后端按轮聚合的模型；否则优先本轮花费有增量的模型（= 本轮实际调用的模型）；最后回落会话模型名
      let model: string | null = acc.directModel
      if (model == null) {
        if (cost != null) {
          const changed = Object.entries(acc.modelCum)
            .filter(([name, c]) => c > (prevModels[name] ?? 0) + 1e-9)
            .map(([name]) => shortModelName(name))
            .filter((v): v is string => v != null)
          model = changed.length > 0 ? changed.join(' / ') : shortModelName(sessionModelName)
        } else {
          model = shortModelName(sessionModelName)
        }
      }
      const label = formatTurnUsageLabel({
        costYuan,
        inputTokens: acc.hasInput ? acc.input : null,
        outputTokens: acc.hasOutput ? acc.output : null,
        model,
        time: formatTurnStamp(acc.lastAssistant),
      })
      if (label) labels.set(key, label)
      prevCost = cost
      if (Object.keys(acc.modelCum).length > 0) prevModels = acc.modelCum
    }
    return labels
  }, [turnUsage, messages, hasMore, sessionModelName])
  // HTML 代码块「运行」→ 独立窗口预览（sandbox iframe 运行结果 · 不占右栏、不打断对话）
  //   useCallback 稳定引用：Message 组件已 React.memo —— onRunHtml 引用必须稳定，否则每 chunk 全量击穿
  const openHtmlPreview = useCallback((code: string) => {
    openStandalone({ type: 'html', title: 'HTML 运行预览', code })
  }, [])
  // message.error → 对话流错误卡：展平跨会话错误按 flow 键锚定（当前视图单会话；无 flow 兜底 global）
  const allApiErrors = useChatStore((s) => s.apiErrors)
  const apiErrorMap = useMemo(() => {
    const map = new Map<string, ApiFlowError>()
    for (const list of Object.values(allApiErrors)) {
      for (const e of list) {
        const key = e.userMessageId ?? e.assistantMessageId ?? 'global'
        if (!map.has(key)) map.set(key, e)
      }
    }
    return map
  }, [allApiErrors])

  // 滚动跟随策略：
  //  - 新增消息（lastMsgId 变化，含发送 user 消息 / 助手回复落库）→ 无条件滚到底（覆盖「看历史时输入」场景）
  //  - 流式增量（同一条助手消息 streaming.content 变化）→ 仅当用户已贴近底部才跟随（看历史时不被拽走）
  //  - 用户向上滚查历史（距离底部超过阈值）→ 流式停止跟随，直到再次拉到底部
  const STICKY_BOTTOM_THRESHOLD = 60 // 距底部 < 60px 视为「贴近底部」
  const scrollElRef = useRef<HTMLElement | null>(null)
  const nearBottomRef = useRef(true) // 初始贴近底部（新会话从底部开始）
  /** 上一次「我们自己贴底」写入后的 scrollTop（浏览器 clamp 后的真实值）。
   *  onScroll 靠它区分「程序滚的」与「用户滚的」：流式内容在写入与 scroll 事件派发之间还会长高，
   *  此时 scrollHeight 变大而 scrollTop 停在我们写的值上 —— 若按距离判会误判成「用户上滚」，
   *  从此永久停止跟随（用户报的「在底部却不自动滚动」）。 */
  const stickScrollTopRef = useRef(-1)
  // 贴底状态回调走 ref（effect 依赖 [messages.length] 重绑时避免闭包过期）
  const onNearBottomChangeRef = useRef(onNearBottomChange)
  onNearBottomChangeRef.current = onNearBottomChange
  const stickBottom = () => {
    const el = scrollElRef.current
    if (!el) return
    el.scrollTop = el.scrollHeight
    stickScrollTopRef.current = el.scrollTop // 读回 clamp 后的值
  }
  /** 贴底收敛：首帧写完 scrollTop 后，异步内容（图片 / 公式 / 字体 / markdown 增量）还会把高度撑大，
   *  一次性贴底会停在「差一截」的位置（用户报的「切会话后不是停在最底部」）。
   *  接下来几帧 + 一次短延时内重复贴底；全程只在用户仍贴底（nearBottom 未被滚动翻假）时继续，
   *  ⛔ 绝不把正在上翻查历史的用户拽回底部。 */
  const stickBottomSettled = () => {
    stickBottom()
    let frames = 0
    const tick = () => {
      if (!nearBottomRef.current) return
      stickBottom()
      if (++frames < 4) requestAnimationFrame(tick)
    }
    requestAnimationFrame(tick)
    window.setTimeout(() => { if (nearBottomRef.current) stickBottom() }, 120)
  }
  // 记录滚动位置：用户上滚查历史 → nearBottom=false；拉到底部 → true（含外部滚动，如浏览器）
  // [window-paging] 移除「触顶自动翻页」（原渲染层窗口扩展）——更早历史改为顶部「加载更早」显式按钮
  const onScroll = () => {
    const el = scrollElRef.current
    if (!el) return
    const distance = el.scrollHeight - el.scrollTop - el.clientHeight
    // 「仍是我们写入的位置」也算贴底：内容刚长高 ⇒ 距离变大，但 scrollTop 没被用户动过。
    // ⛔ 不能只看距离，否则高频流式下会被自己的贴底写入误判成用户上滚。
    const untouched = stickScrollTopRef.current >= 0 && Math.abs(el.scrollTop - stickScrollTopRef.current) <= 1
    nearBottomRef.current = distance <= STICKY_BOTTOM_THRESHOLD || untouched
    onNearBottomChangeRef.current?.(nearBottomRef.current)
  }
  // 绑定滚动容器：空态（messages 空 且 无流式）时组件 return null → streamWrapRef 无 DOM，
  //   故容器引用与监听在「消息数或流式出现」后重绑（首条消息/首个流式块出现时 streamWrapRef 才有效）
  useEffect(() => {
    const el = streamWrapRef.current?.parentElement as HTMLElement | null
    scrollElRef.current = el
    el?.addEventListener('scroll', onScroll, { passive: true })
    return () => el?.removeEventListener('scroll', onScroll)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [messages.length, streamIds.length])
  // [高度增长跟随] 工具卡新增 / 思考块出现 / 图片与公式加载 / markdown 增量撑高，
  //   这类高度变化**不推进 streamTicks**（addToolCall、ensureStreamBlock 都不推进）
  //   ⇒ 上面按 tick 与 lastMsgId 的两条滚底路径都不触发 ⇒ 内容长在视口外而页面不动。
  //   直接观测内容高度：仍贴底就跟随；用户上翻时 nearBottomRef 为 false，不打扰。
  useEffect(() => {
    const inner = streamWrapRef.current
    if (!inner || typeof ResizeObserver === 'undefined') return
    const ro = new ResizeObserver(() => {
      if (nearBottomRef.current) stickBottom()
    })
    ro.observe(inner)
    return () => ro.disconnect()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [messages.length, streamIds.length])
  // 新增消息：用户发送（user 角色）→ 无条件跳底部（用户要开始新回复）；助手落库（assistant）→ 仅贴近底部时跟随（看历史不拽）
  useEffect(() => {
    const last = messages[messages.length - 1]
    if (last?.role === 'user') {
      nearBottomRef.current = true
      stickBottomSettled()
    } else if (nearBottomRef.current) {
      stickBottomSettled()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [lastMsgId])
  // [流式性能 2026-09-09] 流式滚底改为 store.subscribe（不触发 React 重渲）：打字机 content 逐帧 append 时
  //   父级不再被重渲（只订 streamOrder 稳定引用），但滚动需跟随流尖 —— 订阅 store 原语，贴底时直接写 scrollTop。
  // [chat-switch-stream-align] 按会话隔离 + rAF 后写：
  //   · 只当「当前渲染会话」的流式活动节拍（streamTicks[sid]）推进才滚 —— 修复「A 会话仍在打字、切到 B 查看
  //     时，A 每帧 append 触发 subscribe → 把 B 的滚动容器拉到旧底」的抖动/错乱（对齐 deepseek 每 Session 独立
  //     follow，互不劫持；切换前会话也照常收到其 chunk，但滚动只跟当前显示会话的流尖）。
  //   · rAF 后写：subscribe 回调在 store 通知期同步执行，此时 scrollHeight 是旧值 → 包 rAF 待 React commit 后
  //     读新高度再写，避免反复写回旧底。
  //   语义保留：仅 nearBottom 时跟随；上滚看历史不被拽回。
  useEffect(() => {
    lastStreamTickRef.current = -1
    let raf = 0
    const unsub = useChatStore.subscribe(() => {
      const sid = sessionIdRef.current
      if (!sid || !nearBottomRef.current) return
      const tick = useChatStore.getState().streamTicks[sid] ?? 0
      if (tick === lastStreamTickRef.current) return
      lastStreamTickRef.current = tick
      if (raf) cancelAnimationFrame(raf)
      raf = requestAnimationFrame(() => { raf = 0; stickBottom() })
    })
    return () => { unsub(); if (raf) cancelAnimationFrame(raf) }
  }, [])
  // 外部滚底信号（权限卡片出现等 App 层事件）→ 强制滚底
  useEffect(() => {
    if (scrollSignal !== undefined) {
      nearBottomRef.current = true
      stickBottomSettled()
    }
  }, [scrollSignal])
  /**
   * [2026-11-03 用户实测「轮次完成后跳到用户消息位置，应该拉到最底」]
   *
   * <p><b>机制</b>：轮次收口时 `turnEnded` false→true ⇒ 折叠窗口从 `RUNNING_FOLD_TURNS`(1)
   * 恢复到 `FOLD_DEFAULT_TURNS`(2) ⇒ **上方插入整轮历史**。但此刻 `messages` / `lastMsgId`
   * 并没有变化（变的只是渲染窗口）⇒ 上面两个滚底 effect 一个都不触发
   * ⇒ 内容被往下推而 `scrollTop` 不动 ⇒ 视觉上「跳回了用户消息那里」。
   *
   * <p><b>修法</b>：`turnEnded` 翻成 true 时，若用户原本就贴底（`nearBottomRef`）则重新贴底。
   * ⛔ 不无条件滚底 —— 正在往上翻历史的用户不该被拽回来。
   */
  const prevTurnEndedRef = useRef(turnEnded)
  useEffect(() => {
    if (prevTurnEndedRef.current === turnEnded) return
    prevTurnEndedRef.current = turnEnded
    if (turnEnded && nearBottomRef.current) stickBottomSettled()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [turnEnded])
  // 按 userMessageId 分组渲染（消息链锚定）：每组 = 一个 flow（user 消息 + 其 assistant/工具流）。
  //   排队场景 user2/AI回复2 独立 group → 顺序正确（对齐 GET /messages 后端出站链）。
  //   userMessageId 缺失（旧数据/流式前）fallback：user 用自身 id，stream 块用 assistantMessageId。
  //   ⚠ 必须置于所有 hooks 之后、条件 return 之前（React 19 hooks 规则：hooks 前不得条件 return，
  //   否则 messages 空↔非空时 hooks 数量变化 → "Rendered more hooks than during the previous render" 白屏）
  const groups = useMemo(() => {
    // [流式性能] 只从快照读块归属(userMessageId)/数量做行序 —— 不把块对象存进父级(内容订阅下沉到行)。
    //   streamOrder 变(块增删)才重算;content 逐帧 append 时 useChatStore.getState() 读到最新 userMessageId,
    //   但本 memo 不会因 content 重跑(依赖只有 messages/streamIds/sessionId)。
    const live = sessionId ? (useChatStore.getState().streams[sessionId] ?? []) : []
    /**
     * [2026-10-22 结构对齐 dsh · anchorSeq 排序] 每个渲染项带单调 anchorSeq，渲染时**统一按序号排序**，
     * 不再让「组首次出现的位置」决定行序（dsh chat-snapshot-builder.ts:135 orderedVisible 同款）。
     *
     * <p>WHY：原实现按 userMessageId 建组、组序 = key 首次出现位置。流式块冻结的 userMessageId 一旦
     * 指向上一轮（本轮 user 尚未落历史 / 后台通知唤醒），整块就被插进那段历史中间 —— 用户实测
     * 「实时打字插在历史工具消息之前，后面又冒出更晚的历史」。
     * 序号规则：历史 = 过滤后序列的递增序号；**流式区**（实时块 + 本轮中途追加的行，如排队消息被
     * 消费时的正式 user 行）= LIVE_SEQ_BASE + 到达号（由 chatStore 在追加/建块时盖章）——
     * 于是「已输出的实时内容 < 中途追加的 user 行 < 之后的实时块」，与 dsh 事件 seq 同序；
     * err 卡片 = 所属组最大序号 + 0.5（紧跟该组）。prepend 更早历史后序号重算，相对顺序天然正确。
     */
    type RowItem = { kind: 'msg'; m: ChatMessageDto } | { kind: 'blk'; sid: string; blockId: string }
    const arr: { key: string; items: { item: RowItem; seq: number }[]; maxSeq: number }[] = []
    const order = new Map<string, number>()
    const push = (key: string, item: RowItem, seq: number) => {
      let idx = order.get(key)
      if (idx === undefined) { idx = arr.length; order.set(key, idx); arr.push({ key, items: [], maxSeq: seq }) }
      arr[idx].items.push({ item, seq })
      if (seq > arr[idx].maxSeq) arr[idx].maxSeq = seq
    }
    /** 流式区序号基准（见 chatStore.LIVE_SEQ_BASE）：远大于历史位次 ⇒ 流式区恒在已落库内容之后。 */
    // [brief-align] 含 SendUserMessage 的轮次里丢掉冗余助手正文 · 对齐 CC components/Messages.tsx:169-206
    //   dropTextInBriefTurns（transcript 模式绕过：本仓轨迹 tab 直读 store，不经本函数 —— 同 CC）。
    // [sm-boundary-reload] 轮键在序列上前向解析（与 capTailTurns 前向趟同源）：无锚行（compact boundary
    //   等）归组到【最近前置有锚行】的键 —— 否则 boundary 自成一键、被排到本轮流式块之后（分割线错位）。
    // [轮键 = 最近一条 user 消息的 id] 从一条 user 消息起，到下一个 user 消息之前的所有
    //   assistant / 工具 / 思考 / tool_use_summary 段都属于同一轮；段自身的 userMessageId 缺失或
    //   指向别处都不改变归属（同一轮两个 N nexus 头 / 完成后像新开回复的根因）。
    //   过滤判据仍取 stores/messageTurns（唯一真源），只有「键怎么算」在此按用户裁定收紧。
    let turnId: string | null = null
    /** 最后一条可见消息行的轮键：窗口里**没有 user 提问行**（已滑出加载窗口）时，
     *  它就是「当前轮」的唯一线索 —— 流式块要落在这里，否则会自成一键再出一个头。 */
    // [2026-11-02 用户实测「切会话/F5 后分割多个 nexus 头」] 初始值不能是 null：
    //   窗口头部可能是注入行（isMeta、无 userMessageId）或上一轮被截断的 assistant 段 ——
    //   首行既无 turnId 也无 lastMsgTurnKey ⇒ 落到 turnKeyOf 的「自身 id」档 ⇒ 头部自成一「轮」
    //   ⇒ 多一个 nexus 头，且 orderedTurnKeys 多一键 ⇒ 执行中窗口算错（历史锁不住）。
    //   与 stores/messageTurns.turnKeyByRowId 同一兜底（单点真源的同一个 helper）。
    let lastMsgTurnKey: string | null = headAnchorKeyOf(dropTextInBriefTurns(messages).filter(isDialogueRow))
    let historySeq = 0
    /**
     * [2026-11-03 用户实测「F5 / 切走再切回后同一段渲染两份、多个 nexus 头」]
     *
     * <p><b>根因（真机实测）</b>：REST `GET /messages/turns` 返回的 assistant 行 id，与 STOMP
     * 流式块的 `assistantMessageId` **是同一批**（后端落库 id 与推流 id 同源）。切会话重拉把已落库
     * 行灌进 `messages`，同时 STOMP 仍在吐 chunk 建块 ⇒ 同一 id 在 `messages` 与 `streams` 两侧
     * 各存在一条 ⇒ 下面两个 push 循环各画一份（实测重合 15 个 id，DOM 上 15 个消息行 + 15 个块）。
     *
     * <p><b>为什么修在这里而不是 store</b>：前三次修法都改 `ensureStreamBlock` 的建块路径（按
     * 「已落库」不建块 / 合并灌初值），而该函数是**所有路径共用**的 —— 一拦就连正常发送的实时
     * 输出也一起挡死（用户实测「消息不自动添加」「现在不实时更新了」）。渲染层是唯一一处
     * 「只影响已落库那条副本、不影响建块与推流」的位置。
     *
     * <p><b>为什么守卫写「不比落库行少」而不是「块有内容」</b>：块可能刚建立尚无内容（首 chunk
     * 未到），此时落库行才是唯一有内容的来源 —— 跳过它会白屏一截。
     *
     * <p>⛔ <b>不要在这里做「谁更全就选谁」</b>：那样在「块暂时短于落库行」时会**两份都渲**
     * （行没被跳过、块也照渲）—— 2026-11-03 用户实测「F5 后无限重复」正是此形态。这里必须是
     * **严格二选一**：只要同 id 有块，行一律让位。
     *
     * <p><b>为什么让位的是行而不是块</b>：块是**活**的（chunk 持续增长），行是**静止**的快照。
     * 反向让位（块空时渲行）会让区块之后永不重画 —— `groups` 的依赖是
     * `[messages, streamIds, sessionId]`，不含块内容，块从空变满不会触发重算 ⇒ 用户看到文字冻结
     * （正是 14:30 那次修法的失败形态）。让位给块则最坏只是「行有内容、块刚建还没吐字」的极短
     * 真空窗，下一个 chunk 即填上。
     *
     * <p>⚠️ `lastMsgTurnKey = key` 必须在跳过**之前**执行 —— 轮键推进不受抑制影响，保证后续
     * 行（tool 行 / 下一个 assistant 段）的归属与未跳过时完全一致。
     */
    const streamIdSet = new Set(streamIds)
    /**
     * [2026-11-03 用户实测「消费排队消息后顺序变成 user/user/…/nexus，F5 才对」]
     *
     * <p><b>根因</b>：重拉（F5 / 切会话 / 消费后无感重拉）回来的行没有 `renderSeq`
     * ⇒ 序号退化成 `++historySeq`(1,2,3…)；而流式块的序号是 `LIVE_SEQ_BASE + n`（10 亿+）
     * ⇒ **所有块都被排到全部消息之后**，于是「两个用户气泡在上、nexus 在下」。
     * F5 之所以正常：它连 `streams` 一起清空，全部按 DB 序渲染。
     *
     * <p><b>修法</b>：块若已有同 id 的落库行，就用**那一行在库里的位置**作序号 —— 渲染的仍是
     * 块（活内容），但位置跟后端权威顺序走。DB 序即后端出站链序，与 F5 完全一致。
     */
    const msgSeqById = new Map<string, number>()
    for (const m of dropTextInBriefTurns(messages)) {
      if (!isDialogueRow(m)) continue
      // 只有真正的用户提问行才开新轮（tool_use_summary / 压缩摘要这类 role=user 的系统产物不开）
      if (isUserTurnRow(m)) turnId = m.id
      // 序号 = 过滤后序列的递增位次（prepend 更早历史后重算，相对顺序不变）；
      //   流式区到达号优先（本轮中途追加的排队 user 行 / 已 finalize 的块行）
      // 轮键单点 = messageTurns.turnKeyOf（当前轮优先；段自身 userMessageId 指向后台/系统消息时不采信）
      const key: string = turnKeyOf(m, turnId ?? lastMsgTurnKey)
      lastMsgTurnKey = key
      // ⚠️ 序号必须在「跳过」**之前**算：被跳过的 assistant 行仍然占一个库内位次，
      //   对应的块要靠它定位（否则块又会被排到末尾）。
      const seq = m.renderSeq ?? ++historySeq
      if (m.id) msgSeqById.set(m.id, seq)
      // [同 id 双份] 该 assistant 行已有对应流式块 ⇒ 一律由块那一路渲染（严格二选一）
      if (m.role === 'assistant' && m.id && streamIdSet.has(m.id)) continue
      push(key, { kind: 'msg', m }, seq)
    }
    // streaming 块归属：用【冻结】的块 userMessageId（首 chunk 建立时确定，对应后端 DB 落库逐条推进
    //   的「位置」语义 —— 用户1 任务轮归用户1、排队 append 后的轮归排队）。冻结保证不被排队 append
    //   后到达的 chunk 覆盖。缺失（旧块/未带）回落 assistantMessageId 独立流。
    //   行条目只带 (sid, blockId) —— 具体内容由每行 StreamBlockRow 自订 selectStreamBlock。
    const { ids: userTurnIds, latest: latestUserTurnId } = collectUserTurnIds(messages)
    // 兜底顺序：最近一条 user 提问行 → 最后一条可见消息行所属轮（窗口内已无提问行时）
    const liveTurnFallback = latestUserTurnId ?? lastMsgTurnKey
    /**
     * [2026-11-03 用户实测「F5 后上一轮的过程消息被并进当前用户消息、顺序错」]
     *
     * <p><b>实测</b>：F5 / 切会话重建的流式块 **全部 uid=null**（46/46），因为它们由
     * `tool_call` 事件建块（该事件不带 userMessageId）。而 `messages` 里同一
     * `assistantMessageId` 的落库行**带着权威归属**（`userMessageId = msg-queued-fc6/ f8a…`）。
     * 旧逻辑把 uid 为空的块一律吸附到「最新 user 消息」，于是上一轮整段过程被挂到当前提问下面。
     *
     * <p><b>修法</b>：落库行 id → 其 `userMessageId` 建索引；块自身 uid 缺失时用它补出归属。
     * 补出来的归属**不再吸附到最新轮** —— 落库行说的才是真的，历史轮的残留块必须留在历史轮，
     * 才能被折叠窗口（执行中只留 1 轮）真正剪掉。
     */
    const ownerByAssistantId = new Map<string, string>()
    for (const m of messages) {
      if (m.role === 'assistant' && m.id && m.userMessageId) ownerByAssistantId.set(m.id, m.userMessageId)
    }
    // [2026-10-29] 块 id 去重（双保险）：store 已修「任意位置幂等」，但历史内存态/异常路径可能仍带重复 id。
    //   React key = blockId，重复 ⇒ 两行同 key ⇒ 折叠状态被反复重建（思考/所有工具都点不开）。
    const seenBlockIds = new Set<string>()
    for (let i = 0; i < streamIds.length; i++) {
      const blockId = streamIds[i]
      if (seenBlockIds.has(blockId)) continue
      seenBlockIds.add(blockId)
      const b = live.find((x) => x.assistantMessageId === blockId)
      if (!b) continue
      // [落库行权威归属] 块自身 uid 缺失 / 窗口外的旧 id → 用同 id 落库行补
      const rowOwner = b.assistantMessageId ? ownerByAssistantId.get(b.assistantMessageId) : undefined
      const owner = b.userMessageId ?? rowOwner
      // [轮键] 与落库 assistant 段同口径（见 blockTurnKey）：冻结 id 认不出 ⇒ 归当前轮
      const baseKey = blockTurnKey(owner, liveTurnFallback, b.assistantMessageId ?? 'stream')
      // [2026-11-02 用户裁定「执行中又发一条 ⇒ 只留新用户气泡」] 流式块若归属**旧轮**，
      //   而其后已经出现了更新的用户提问（执行中被排队），则块应吸附到**最新那轮**。
      //
      // <b>WHY 在渲染层吸附，而不是改 store 的冻结归属</b>：store 的「块归属建立时冻结」是
      //   另一个不变量（保证实时渲染与 DB 落库行序一致，见 chatStore.ensureStreamBlock 注释），
      //   动它会破坏那个契约。这里只调整**显示归属**：块的内容仍属旧轮，但它此刻代表
      //   「当前正在产生的新内容」，必须跟着最新提问显示，否则折叠旧轮时会把实时输出一起藏掉
      //   （实测：执行中排队后，用户完全看不到输出）。
      //
      // ⚠️ [2026-11-03] **有落库行归属时禁止吸附**：那种块不是「正在产生的新内容」，
      //   而是历史轮已定稿的过程段（F5 后被 REST 拉回来的）。吸附会把它们混进当前轮，
      //   折叠按轮生效 ⇒ 永远剪不掉（用户实测「上一轮过程被并进当前提问」）。
      const key = rowOwner == null && userTurnIds.has(baseKey)
        ? (liveTurnFallback && baseKey !== liveTurnFallback ? liveTurnFallback : baseKey)
        : baseKey
      // [anchorSeq] 块 = 建立时盖的流式区到达号（缺省旧块 → 基准 + 块序），恒大于所有历史
      // [2026-11-03] 但若该块已有同 id 的落库行，则**采用落库行的库内位次** —— 否则重拉后
      //   行是 1,2,3 而块是 10 亿+ ⇒ 块整体跳到末尾（用户实测「user/user/…/nexus」顺序错）。
      const persistedSeq = b.assistantMessageId ? msgSeqById.get(b.assistantMessageId) : undefined
      push(key, { kind: 'blk', sid: sessionId, blockId }, persistedSeq ?? b.renderSeq ?? LIVE_SEQ_BASE + i)
    }
    return arr
  }, [messages, streamIds, sessionId])
  // ---- [轮分页] 内存里是已加载窗口（最近 3 轮 + 「加载更多」prepend 的更早轮），**全部渲染**。----
  // 线性渲染行（保时间序：组内顺序即全局消息序；组尾 err 卡片跟随其组）
  const flatRows = useMemo(() => {
    // [anchorSeq 排序] 收集全部行（含 anchorSeq）→ 统一排序（相等序号按 key 兜底，排序稳定）。
    //   组结构仅保留 err 卡片归属语义，**不再决定行序**（对齐 dsh orderedVisible）。
    const rows: (
      | { key: string; kind: 'msg'; m: ChatMessageDto; seq: number; turnKey: string }
      | { key: string; kind: 'blk'; sid: string; blockId: string; seq: number; turnKey: string }
      | { key: string; kind: 'err'; err: ApiFlowError; seq: number; turnKey: string }
    )[] = []
    for (const g of groups) {
      for (const it of g.items) {
        rows.push(it.item.kind === 'msg'
          ? { key: rowKey(it.item.m.id), kind: 'msg', m: it.item.m, seq: it.seq, turnKey: g.key }
          : { key: it.item.blockId, kind: 'blk', sid: it.item.sid, blockId: it.item.blockId, seq: it.seq, turnKey: g.key })
      }
      const gErr = apiErrorMap.get(g.key)
      // err 卡片紧跟所属组（组内最大序号 + 0.5，不会越过下一组）
      if (gErr) rows.push({ key: `err:${g.key}`, kind: 'err', err: gErr, seq: g.maxSeq + 0.5, turnKey: g.key })
    }
    rows.sort((a, b) => (a.seq - b.seq) || a.key.localeCompare(b.key))
    // [同轮顺序兜底] 用户提问必须在助手输出之前。
    //   WHY：正式 user 行常常在流式块之后才插入（拿到后端 userMessageId 后再落一条带附件的行），
    //   它的 renderSeq 比块大 ⇒ 单靠 seq 会渲染成「assistant 在上、user 在下」（2026-11-13 用户截图）。
    //   只在本轮组内前移提问行，跨轮顺序仍由 seq 决定；无提问行的轮原样返回。
    const isAsk = (r: (typeof rows)[number]) => r.kind === 'msg' && isUserTurnRow(r.m)
    if (rows.some(isAsk)) {
      const byTurn = new Map<string, (typeof rows)>()
      for (const r of rows) {
        const arr = byTurn.get(r.turnKey)
        if (arr) arr.push(r)
        else byTurn.set(r.turnKey, [r])
      }
      const out: typeof rows = []
      for (const arr of byTurn.values()) {
        out.push(...arr.filter(isAsk), ...arr.filter((r) => !isAsk(r)))
      }
      return out
    }
    return rows
  }, [groups, apiErrorMap, rowKey])
  /**
   * [回放结果语义] 宿主结局只作用于**最后一个有效 assistant 轮**。
   *
   * <p><b>WHY 用 flatRows 而不是 `messages[messages.length-1]`</b>：
   * <ul>
   *   <li>`flatRows` 是既有轮次模型（groups → turnKey → anchorSeq 排序）的最终行序，
   *       与「状态行落点」（firstAssistantRowKeys）同源，自造门控会漂移；</li>
   *   <li>数组末项可能是 **tool 结果行**（`role=tool`，不进对话流）或被过滤的 system/meta 行
   *       —— 取末项会漏掉真正所属的末轮；这里只推进 assistant 行，工具/系统行既不推进也不清空；</li>
   *   <li>末轮含多段 assistant（思考/工具/收尾）时同属一个 turnKey，取最后一段仍是同一轮。</li>
   * </ul>
   * ⚠️ 末轮必须有 assistant 行（= 有过程头可标）；若最新一轮只有用户提问（尚无输出），
   * 不把结局回落到更早的已完成轮。无 assistant 行 → null（没有状态行可标，不猜）。
   */
  const historicalOutcomeTurnKey = useMemo(() => {
    if (flatRows.length === 0) return null
    /** 末轮（最后一条可见行所属轮）。新一轮刚发出、尚无 assistant 行时它就是新轮本身。 */
    const lastTurnKey = flatRows[flatRows.length - 1]!.turnKey
    let assistantKey: string | null = null
    for (const row of flatRows) {
      if (row.kind === 'blk') { assistantKey = row.turnKey; continue }
      if (row.kind === 'msg' && row.m.role === 'assistant') assistantKey = row.turnKey
    }
    // 末轮没有 assistant 行 ⇒ 宿主结局属于「还没有过程头的新轮」，
    // ⛔ 不能回落到更早的已完成轮（那会把早前完整历史染成末轮失败/未知）。
    return assistantKey === lastTurnKey ? assistantKey : null
  }, [flatRows])
  // 【贴底·切会话】reset 的判据是【会话身份】（sessionId + conversationId）——
  //   只有真正切换会话 / partial 压缩·裁剪旋转 conversationId 才重置回最新（截图 / 打开会话停在最底部）。
  //   prepend 不改变身份，故「加载更多」不会触发贴底（⛔ 别再改回 [messages[0]?.id]：prepend 必然
  //   改变首条 id，会把「向上翻历史」误判成「切会话」→ 直接跳到底）。
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => {
    nearBottomRef.current = true
    onNearBottomChangeRef.current?.(true)
    // [轮分页] 换会话 / 压缩裁剪旋转 conversationId → 回到最新（App 重新拉最近 3 轮）
    //   收敛贴底：消息是异步到的，且图片/公式/字体落地后高度还会再长一截。
    const t = window.setTimeout(() => stickBottomSettled(), 0)
    return () => window.clearTimeout(t)
  }, [sessionId, conversationId])
  // ---- [轮分页·累积式] 渲染行 = flatRows 全量（已加载的轮一律渲染，⚠️ 不做任何轮数裁剪/卸载）----
  //   分页边界（最近 3 轮 → 更早轮 prepend）由 App/后端负责；本组件只负责把它们全部画出来。
  /** [上翻加载 · 锚点行] prepend 是累积式：更早 2 轮插到最前面，上方新增高度会把视口内容整体顶下去。
   *  加载前记录「视口内第一条可见消息」的 id + 屏幕位置，DOM 提交后按**同一行**的位移差补 scrollTop
   *  —— ⛔ 不用 scrollHeight 差值（图片/字体/折叠态高度会让差值失真）。
   *  identity 记会话：切走会话后作废旧锚点（切会话自己的贴底路径不受影响）。 */
  const prependAnchorRef = useRef<{ identity: string; id: string; top: number } | null>(null)
  /** 收敛补偿的 rAF 句柄：首帧补完后新行高度可能再变（图片 / 字体 / 折叠态），
   *  在 4 个 rAF 内逐帧按**同一锚点行**继续纠偏。 */
  const prependRafRef = useRef<number | null>(null)
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useLayoutEffect(() => {
    const anchor = prependAnchorRef.current
    if (!anchor) return
    prependAnchorRef.current = null
    // 切了会话/轮次旋转 → 旧锚点无意义（该路径由下面的 [sessionId, conversationId] 贴底）
    if (anchor.identity !== `${sessionId}\u0000${conversationId ?? ''}`) return
    const box = scrollElRef.current
    if (!box) return
    /** 读锚点行**实时**位置并按差值写 scrollTop（⛔ 不用 scrollHeight 差值：离屏行高度未定会多补）。
     *  返回 false = 锚点行已不在 DOM（会话已切走/行被卸载）→ 停止收敛。 */
    const apply = (): boolean => {
      const el = box.querySelector<HTMLElement>(`[data-msg-id="${anchor.id}"]`)
      if (!el) return false
      const delta = el.getBoundingClientRect().top - anchor.top
      // 只在有真实位移时补：delta=0（jsdom/无布局）时保持用户当前位置
      if (delta !== 0) box.scrollTop += delta
      return true
    }
    apply()
    // 4 个 rAF 内逐帧收敛（首帧补偿后高度再变时继续纠偏）；同一时刻只保留一条收敛链
    if (prependRafRef.current != null) cancelAnimationFrame(prependRafRef.current)
    let frames = 1
    const tick = () => {
      prependRafRef.current = null
      // 又有新的「加载更多」→ 旧链作废，交给新锚点
      if (prependAnchorRef.current != null) return
      if (!apply()) return
      if (++frames < 4) prependRafRef.current = requestAnimationFrame(tick)
    }
    prependRafRef.current = requestAnimationFrame(tick)
    return () => {
      if (prependRafRef.current != null) {
        cancelAnimationFrame(prependRafRef.current)
        prependRafRef.current = null
      }
    }
  }, [flatRows])
  // [轮分页] 顶部「加载更多」按钮（唯一加载体：⛔ 滚动/触顶都不触发加载）：
  //   点击 = 网络再拉更早 2 轮（App.onLoadOlder → GET /messages/turns?turns=2&beforeTurnId=最早轮），
  //   拿到后 prepend 进 store ⇒ flatRows 自动变多（累积，不丢已加载轮）。
  const [loadingOlder, setLoadingOlder] = useState(false)
  // ---- [折叠显示] 已展开的轮键（本地 UI 态，**不持久化**）----
  //   · 点击折叠行 → 把被折叠的那些轮键记进来 ⇒ 它们渲染出来、折叠行消失；
  //   · 「加载更多」新拉到的轮键也记进来 ⇒ 用户主动要的更早轮**直接展开**、不折回去；
  //   · 切会话 / conversationId 旋转（partial 压缩）→ 清空（F5 后本来也是空 ⇒ 回到默认窗口）。
  const [revealedFoldKeys, setRevealedFoldKeys] = useState<ReadonlySet<string>>(EMPTY_FOLD_KEYS)
  useEffect(() => { setRevealedFoldKeys(EMPTY_FOLD_KEYS) }, [sessionId, conversationId])
  /** [轮分页] 已加载的最早一条消息日期（「X月X日」）：到底时显示「已加载到会话开始 · 日期」，
   *  给累积列表一个绝对位置锚（与「加载更多」按钮互斥）。 */
  const topBoundaryDate = useMemo(() => {
    const first = flatRows.find((r) => r.kind === 'msg')
    if (!first || first.kind !== 'msg') return null
    const createdAt = first.m.createdAt
    if (!createdAt) return null
    const d = new Date(createdAt)
    if (Number.isNaN(d.getTime())) return null
    return `${d.getMonth() + 1}月${d.getDate()}日`
  }, [flatRows])
  const loadOlderClick = async () => {
    if (!sessionId || loadingOlder) return
    if (!hasMore || !onLoadOlder) return
    const sid = sessionId
    const identity = `${sessionId}\u0000${conversationId ?? ''}`
    // [锚点行] 加载前记录视口内第一条可见消息（id + 屏幕位置）：prepend 后由 useLayoutEffect 按位移差补 scrollTop。
    const box = scrollElRef.current
    if (box) {
      const boxTop = box.getBoundingClientRect().top
      for (const el of Array.from(box.querySelectorAll<HTMLElement>('[data-msg-id]'))) {
        const r = el.getBoundingClientRect()
        const id = el.dataset.msgId
        if (id && r.bottom > boxTop) { prependAnchorRef.current = { identity, id, top: r.top }; break }
      }
    }
    setLoadingOlder(true)
    const beforeMsgs = useChatStore.getState().messages[sid] ?? []
    const beforeCount = beforeMsgs.length
    const beforeKeys = new Set(orderedTurnKeys(beforeMsgs))
    try {
      await onLoadOlder(sid)
    } finally {
      setLoadingOlder(false)
    }
    // 会话已切走 → 本次结果属于旧会话，锚点补偿作废（切会话路径自己贴底）
    if (sessionIdRef.current !== sid) { prependAnchorRef.current = null; return }
    // [折叠显示] 本次新拉到的轮**直接展开**（用户主动要的）：记进 revealed，不折回去。
    const addedKeys = orderedTurnKeys(useChatStore.getState().messages[sid] ?? []).filter((k) => !beforeKeys.has(k))
    if (addedKeys.length > 0) {
      setRevealedFoldKeys((prev) => {
        const next = new Set(prev)
        for (const k of addedKeys) next.add(k)
        return next
      })
    }
    // 拉取失败/无增量（长度没变）→ 锚点不会再有位移，作废（免得下次别的原因改 flatRows 时误补）
    const afterCount = useChatStore.getState().messages[sid]?.length ?? 0
    if (afterCount === beforeCount) { prependAnchorRef.current = null; return }
    // ⛔ 上翻加载后不得贴底（用户正在往上翻）
    nearBottomRef.current = false
    onNearBottomChangeRef.current?.(false)
  }
  // ---- [历史提问跳转] 定位 + 短暂高亮 ----
  // 目标在当前窗口 → 直接滚动并高亮 1.5s；不在窗口 → 复用 onLoadOlder 逐页补拉后重试；
  // 补拉无增量 / 已到底仍找不到 → 显示「该提问不在当前窗口」（⛔ 不静默失败）。
  const [highlightedMsgId, setHighlightedMsgId] = useState<string | null>(null)
  const [jumpMiss, setJumpMiss] = useState(false)
  useEffect(() => {
    if (!jumpToMessage) return
    const targetId = jumpToMessage.id
    // 新一次跳转：先清掉上一次的高亮/提示（定时器随 cleanup 失效，不清态会残留）
    setHighlightedMsgId(null)
    setJumpMiss(false)
    let cancelled = false
    let highlightTimer = 0
    let missTimer = 0
    const clearTimers = () => {
      if (highlightTimer) window.clearTimeout(highlightTimer)
      if (missTimer) window.clearTimeout(missTimer)
    }
    const reveal = (): boolean => {
      const box = scrollElRef.current
      const el = box?.querySelector<HTMLElement>(`[data-msg-id="${targetId}"]`)
      if (!el) return false
      setJumpMiss(false)
      setHighlightedMsgId(targetId)
      if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ block: 'center' })
      else if (box) box.scrollTop = Math.max(0, el.offsetTop - Math.max(0, (box.clientHeight - el.offsetHeight) / 2))
      // 跳转到历史位置后不再贴底跟随（否则流式 chunk 会把人拽回底部）
      nearBottomRef.current = false
      onNearBottomChangeRef.current?.(false)
      highlightTimer = window.setTimeout(() => {
        if (!cancelled) setHighlightedMsgId((cur) => (cur === targetId ? null : cur))
      }, 1500)
      return true
    }
    /** [折叠显示] 目标所在轮若被折叠 → 先展开「该轮及其之前的轮」（折叠恒为头部前缀）：
     *  否则目标行根本没有 DOM（`[data-msg-id]` 查不到）⇒ reveal 恒失败 ⇒ 误报「不在当前窗口」。 */
    const unfoldUpToTarget = () => {
      const msgs = useChatStore.getState().messages[sessionId] ?? []
      const keys = orderedTurnKeys(msgs)
      const key = turnKeyByRowId(msgs).get(targetId)
      const idx = key ? keys.indexOf(key) : -1
      if (idx < 0) return
      const windowStart = Math.max(0, keys.length - FOLD_DEFAULT_TURNS)
      const last = Math.min(idx, windowStart - 1)
      if (last < 0) return // 目标在默认展开窗口内 ⇒ 必然已渲染
      const prefix = keys.slice(0, last + 1)
      setRevealedFoldKeys((prev) => (prefix.every((k) => prev.has(k)) ? prev : new Set([...prev, ...prefix])))
    }
    const nextFrame = () => new Promise<void>((resolve) => window.requestAnimationFrame(() => resolve()))
    void (async () => {
      // [轮分页] 已加载的行全部渲染（折叠态除外 ⇒ 先展开目标之前被折叠的轮）⇒ 目标在 store 里就能查到节点。
      unfoldUpToTarget()
      await nextFrame()
      if (cancelled || reveal()) return
      // 分页外：逐页补拉（与顶部「加载更早」同一 onLoadOlder 实现，最多 20 页防空转）
      for (let page = 0; page < 20; page++) {
        if (cancelled) return
        const st = useChatStore.getState()
        if (!st.hasMore[sessionId] || !onLoadOlder) break
        const before = st.messages[sessionId]?.length ?? 0
        await onLoadOlder(sessionId)
        unfoldUpToTarget()
        await nextFrame()
        await nextFrame()
        if (cancelled) return
        if (reveal()) return
        const after = useChatStore.getState().messages[sessionId]?.length ?? 0
        if (after === before) break // 拉取无增量（失败/已到底）→ 不再空转
      }
      if (cancelled) return
      setJumpMiss(true)
      missTimer = window.setTimeout(() => { if (!cancelled) setJumpMiss(false) }, 4000)
    })()
    return () => {
      cancelled = true
      clearTimers()
    }
  }, [jumpToMessage, sessionId, onLoadOlder])

  // [peer-jump] 待处理点击 → 滚到首条 pending 卡并高亮 1.5s。
  //   items 是异步 load 的 ⇒ 用 rAF bounded 重试（最多约 3s/180 帧）；nonce 只在真正命中后记为已消费，
  //   这样 items 后到时同一请求仍能继续（不会因 effect 重跑而丢失）。
  const [focusedPeerId, setFocusedPeerId] = useState<string | null>(null)
  const focusedPeerNonceRef = useRef(0)
  useEffect(() => {
    if (!focusPeer || focusPeer.sessionId !== sessionId) return
    if (focusPeer.nonce === focusedPeerNonceRef.current) return
    let cancelled = false
    let raf = 0
    let tries = 0
    let clearTimer = 0
    const pickTarget = (): PeerHeldItemDto | null => {
      const pending = (peerHeldItems ?? []).filter((item) => {
        const status = (item.status ?? '').trim().toLowerCase()
        return status === '' || status === 'pending'
      })
      if (pending.length === 0) return null
      if (focusPeer.messageId) {
        const exact = pending.find((item) => item.messageId === focusPeer.messageId)
        if (exact) return exact
      }
      return pending[0] ?? null
    }
    const tick = () => {
      if (cancelled) return
      const target = pickTarget()
      const box = scrollElRef.current
      const el = target && box
        ? Array.from(box.querySelectorAll<HTMLElement>('[data-peer-message-id]'))
            .find((node) => node.getAttribute('data-peer-message-id') === target.messageId) ?? null
        : null
      if (target && el) {
        focusedPeerNonceRef.current = focusPeer.nonce
        nearBottomRef.current = true
        onNearBottomChangeRef.current?.(true)
        if (typeof el.scrollIntoView === 'function') el.scrollIntoView({ block: 'center' })
        else if (box) box.scrollTop = Math.max(0, el.offsetTop - Math.max(0, (box.clientHeight - el.offsetHeight) / 2))
        setFocusedPeerId(target.messageId)
        clearTimer = window.setTimeout(() => {
          if (!cancelled) setFocusedPeerId((cur) => (cur === target.messageId ? null : cur))
        }, 1500)
        return
      }
      // 约 3s（180 帧）：等待收件列表接口返回后卡片才进 DOM；仍不命中则放弃高亮。
      if (++tries < 180) raf = window.requestAnimationFrame(tick)
    }
    raf = window.requestAnimationFrame(tick)
    return () => {
      cancelled = true
      if (raf) cancelAnimationFrame(raf)
      if (clearTimer) window.clearTimeout(clearTimer)
    }
  }, [focusPeer, peerHeldItems, sessionId])
  /** [轮次消息头合并] 每轮**第一条 assistant 行**（落库消息或流式块）→ 唯一渲染消息头。
   *  按 flatRows 最终行序（anchorSeq）判定，与用户看到的「第一条」同源；同轮其余工具/正文段不再重复
   *  头像 / 名字 / 时间 / 徽标。不同轮次各有一条 ⇒ 轮次之间仍各有消息头。 */
  const firstAssistantRowKeys = useMemo(() => {
    const keys = new Set<string>()
    // [2026-11-02 用户实测「执行中一轮出现 2–3 个 nexus 头」] 双重判据。
    //
    // <b>WHY 单一判据都会漏</b>：
    //   · 纯**行序**判据（旧实现）假设「两条 assistant 之间不可能夹用户提问行」。但运行态下
    //     消息是流式块 + 落库段 + 各类推送交织的，一旦中间真的插入一条 isUserTurnRow 的行
    //     （某些注入行在 DB 里 is_meta=1、运行态却是 isMeta=false），判据就被重置 ⇒
    //     同一轮冒出第二个、第三个 `N nexus` 头。这**只发生在运行态**，F5 重拉后消息归位即消失
    //     —— 与用户观察一致（「结束后 F5 就消失」）。
    //   · 纯 **turnKey** 判据假设「同一轮的所有行 turnKey 一致」，但流式块的轮键经
    //     {@link blockTurnKey} 兜底计算，极端时序下可能与落库段不同（'stream' vs uid）⇒ 也会多头。
    //
    // 故两者取**并集**：同一 turnKey 只允许一个头；自上次用户提问以来也只允许一个头。
    //   两种失效模式各自被挡住，且互不干扰。
    let headAddedSinceUser = false
    /** 已经出过头的轮键（防同一轮因 turnKey 重复出现而多点） */
    const seenTurns = new Set<string>()
    for (const row of flatRows) {
      if (row.kind === 'err') continue
      if (row.kind === 'msg' && isUserTurnRow(row.m)) {
        headAddedSinceUser = false
        continue
      }
      // blk（流式块）行没有 role，按 assistant 对待
      if (row.kind === 'msg' && row.m.role !== 'assistant') continue
      if (seenTurns.has(row.turnKey)) continue
      if (headAddedSinceUser) {
        // 本轮已有头 → 把该 turnKey 记下来，后续同轮行一律不再加头
        seenTurns.add(row.turnKey)
        continue
      }
      headAddedSinceUser = true
      seenTurns.add(row.turnKey)
      keys.add(row.key)
    }
    return keys
  }, [flatRows])
  // ---- [轮次中间过程折叠] 折叠粒度 = 轮次（turnKey = 发起该轮的 userMessageId）----
  //   轮次进行中 → 展开（中间过程正常展示）；轮次结束 → 默认收起（历史轮次同理）。
  //   判据只用「该轮是否结束」（上方 turnEnded / 流式块归属），⛔ 不按「消息是否非流式」或 role 单独判断。
  /** 正在进行的轮次键：流式块归属优先；无块但 turn 仍在跑（等待/重试）→ 最后一条 user 消息。 */
  const activeTurnKeys = useMemo(() => {
    const keys = new Set<string>()
    const live = sessionId ? (useChatStore.getState().streams[sessionId] ?? []) : []
    // 与 groups 同一轮键口径：块冻结 id 认不出 ⇒ 归当前轮（同轮只留一个 N nexus 头）
    const { latest: latestUserTurnId } = collectUserTurnIds(messages)
    const lastRow = flatRows.length > 0 ? flatRows[flatRows.length - 1]! : null
    const liveTurnFallback = latestUserTurnId ?? (lastRow && lastRow.kind !== 'err' ? lastRow.turnKey : null)
    for (const blockId of streamIds) {
      const b = live.find((x) => x.assistantMessageId === blockId)
      if (!b) continue
      keys.add(blockTurnKey(b.userMessageId, liveTurnFallback, b.assistantMessageId ?? 'stream'))
    }
    // 无块但 turn 仍在跑（等待/重试）：当前轮 = 最新提问行 / 最后一条可见行所属轮
    if (keys.size === 0 && !turnEnded && liveTurnFallback) keys.add(liveTurnFallback)
    return keys
  }, [streamIds, sessionId, messages, turnEnded, flatRows])
  /**
   * [2026-11-03 用户实测「当前轮次发送用户消息被消费后『正在执行』不立即展示（全新发送没问题）」]
   *
   * <p><b>根因：`thinking` 是会话级判据，不是轮次级。</b>
   * `thinking = turnRunning && !hasStream` 里的 `hasStream` 看的是**整个会话**有没有块。
   * <ul>
   *   <li>全新发送：还没有任何块 ⇒ `hasStream=false` ⇒ `thinking=true` ⇒ 占位出现（正常）；</li>
   *   <li>中途消息被消费：**旧轮还在跑、它的块还在 `streams`** ⇒ `hasStream=true`
   *       ⇒ `thinking=false` ⇒ 占位不渲染；而新轮此刻只有 user 行、没有任何 assistant 行
   *       ⇒ 落库行与流式块两个落点都不成立 ⇒ **新轮下面一条「正在执行」都没有**。</li>
   * </ul>
   *
   * <p><b>修法：判据下沉到「最新那一轮」</b>。只要会话仍在跑（`!turnEnded`）且
   * **最新一条 user 提问所在轮还没有任何 assistant 行**，就由占位承载状态行 ——
   * 与「会话里有没有别轮的块」无关。
   */
  const latestTurnKey = useMemo(() => {
    for (let i = messages.length - 1; i >= 0; i--) {
      const m = messages[i]!
      if (isUserTurnRow(m)) return m.id
    }
    return null
  }, [messages])
  /**
   * 最新一轮是否已有**属于它自己**的 assistant 行（决定占位要不要承载状态行）。
   *
   * <p><b>⛔ 两个都试过、都不行的判据</b>：
   * <ul>
   *   <li>按 `row.turnKey === latestTurnKey`：`groups` 会把旧轮的块**吸附到最新轮**
   *       （执行中排队时为让用户看到输出），turnKey 被改写 ⇒ 误判；</li>
   *   <li>按 `flatRows` 行序（提问行之后有没有 assistant/blk）：**块的 anchorSeq 恒为
   *       `LIVE_SEQ_BASE + n`（10 亿+）**，永远排在历史行之后 ⇒ 旧块必然落在「提问行之后」
   *       ⇒ 同样误判（实测：DOM 里旧轮行已被折叠，只剩最新提问 + 旧块）。</li>
   * </ul>
   *
   * <p><b>可用的判据只剩 uid</b>（块冻结的归属，不随吸附改变）：
   * <ul>
   *   <li>落库段 `m.userMessageId === latestTurnKey` ⇒ 是；</li>
   *   <li>块 uid `=== latestTurnKey` ⇒ 是（本轮建的）；</li>
   *   <li>块 uid 非 null 且 `!== latestTurnKey` ⇒ **不是**（旧轮残留，吸附只是显示层）；</li>
   *   <li>块 uid 为 null ⇒ 算「不是」：`tool_call` 建的块不带 uid（`ensureStreamBlock(…,null)`），
   *       它更可能是**旧轮的**残留；判成「是」会让新轮彻底没有状态行（用户实测的缺陷），
   *       判成「不是」最坏只是与旧块各画一条 —— 而那一条由下面的显式互斥挡住。</li>
   * </ul>
   */
  const latestTurnHasAssistantRow = useMemo(() => {
    if (latestTurnKey == null) return false
    const live = sessionId ? (useChatStore.getState().streams[sessionId] ?? []) : []
    return flatRows.some((row) => {
      if (row.kind === 'err') return false
      if (row.kind === 'msg') {
        // 落库行：用 turnKey。`turnKeyOf` 是 messages 的前向趟，**不受** groups 的
        //   「块吸附」影响 ⇒ 稳定；且 transcript 这类没有 uid 的数据也能正确归属
        //   （无 uid 时 turnKeyOf 会用最近一条 user 提问兜底）。
        return row.m.role === 'assistant' && row.turnKey === latestTurnKey
      }
      // 流式块：**必须用块冻结的 uid 严格判定**（吸附会改写 turnKey）。
      //   uid 为 null（tool_call 建的块）⇒ **不算**本轮已有内容 —— 那种块更可能是旧轮
      //   残留；判成「有」会让新轮彻底没有状态行（用户实测的缺陷）。
      const b = live.find((x) => x.assistantMessageId === row.blockId)
      return b != null && b.userMessageId != null && b.userMessageId === latestTurnKey
    })
  }, [flatRows, latestTurnKey, sessionId])
  /**
   * 「末尾占位」是否渲染：会话仍在跑、且**最新一轮还没有任何 assistant 行**。
   *
   * <p>两条来路都覆盖：
   * <ul>
   *   <li>全新发送 → `thinking=true`；</li>
   *   <li>中途消息被消费 → `thinking=false`（旧轮的块让 hasStream 为真），但 `!turnEnded`
   *       + 新轮无 assistant 行 ⇒ 依然要出现。</li>
   * </ul>
   * 同一轮一旦有了 assistant 行（首个 chunk 建块 / 落库段到达）⇒ 让位给那一行的状态行，
   * 保证**一轮恒一条**。
   */
  const showPendingPlaceholder = latestTurnKey != null && !latestTurnHasAssistantRow && (thinking || !turnEnded)
  // ---- [折叠显示 · 2026-10-29 用户裁定] 比默认窗口更早的已加载轮 → 折叠成一行 ----
  //   判据三段（与轮分组同一前向趟 orderedTurnKeys，切点绝不落在一轮中间）：
  //   ① 只取**头部连续前缀**：遇到「已展开 / 进行中」的轮即停 —— 保证折叠行（画在最上面）与折叠内容
  //      是同一段，不会与已展开的早轮交错；
  //   ② 前缀范围 = 前 N 轮之外（N = FOLD_DEFAULT_TURNS，与首屏 3 轮一致）；
  //   ③ 进行中的轮（activeTurnKeys）**绝不折叠** —— 正在流式输出的轮必须有 DOM。
  //   revealedFoldKeys = 点过「展开」的轮 + 「加载更多」新拉到的轮（直接展开，不折回去）。
  const foldedTurnKeys = useMemo(() => {
    const keys = orderedTurnKeys(messages)
    /**
     * [编辑保护] 正在编辑的消息所属轮键（WHY 见 {@link editingMsgId}）。
     * 两条折叠路径都必须跳过它：①窗口起点不越过；②「窗口外块轮」兜底折叠也不折它。
     * 消息已不在窗口 / 已提交（找不到）→ null，行为与改动前一致。
     */
    const editingTurnKey = editingMsgId ? (turnKeyByRowId(messages).get(editingMsgId) ?? null) : null
    // [2026-11-02 用户最终裁定] **执行中只显示当前轮，历史全部隐藏；完成后自动恢复。**
    //   原话：「用户发送消息后 应该只显示该用户消息和当前轮次 其他的轮次隐藏了 直到完成后重新可以看到」。
    //
    // <b>为什么这次和上次不同</b>：上一版也是收成 1 轮，但**结束后没有恢复**（或折叠行入口缺失）
    //   ⇒ 用户「往上拉拉不到」。这次的关键是「**直到完成后重新可以看到**」：
    //     · 执行中（turnEnded=false）：窗口 = 1 轮，历史进 foldedSet ⇒ 不渲染 DOM，且不画折叠行
    //       （用户要求「直接不显示」）；
    //     · 结束后（turnEnded=true）：窗口立刻恢复 FOLD_DEFAULT_TURNS，折叠行同时回来
    //       ⇒ 历史重新可见、可展开。
    //   ⚠️ 恢复是**自动**的（turnEnded 变化即触发），不需要用户操作。
    const windowTurns = turnEnded ? FOLD_DEFAULT_TURNS : RUNNING_FOLD_TURNS
    let windowStart = Math.max(0, keys.length - windowTurns)
    // [2026-11-02 用户实测「执行中又发一条，上面的旧轮还显示正在执行 / 还能往上滚」]
    //
    // <b>WHY 需要这一段</b>：执行中发消息会被后端**排队**（旧轮继续跑），此时
    //   `activeTurnKeys` 里是**旧轮**（流式块的 userMessageId 还指向它），而最新一条
    //   用户气泡是新轮 —— 「按最近 N 轮取窗口」会把两者都留在可见区
    //   ⇒ 旧轮带着「正在执行」占在上面，用户还能滚上去看到它。
    //
    // <b>修法</b>：执行中把窗口起点**钉在最后一个用户提问行上** —— 最新提问及之后才可见，
    //   更早的轮（含仍在跑的旧轮）全部折起。旧轮并没有停，只是不再占据视线；
    //   轮次结束后 `turnEnded=true` 走上面的常规窗口，历史自动恢复。
    if (!turnEnded && keys.length > 0) {
      // [2026-11-02] 执行中**一律只留最后 1 轮**（不看锚点）。
      //   早先版本按「最后一个用户提问」锚定，但新提问行的乐观插入与流式块状态更新是
      //   两条独立异步路径，某一帧可能还没收到新 user 行 ⇒ 锚点指向旧轮 ⇒ 多露一轮。
      windowStart = Math.max(windowStart, keys.length - RUNNING_FOLD_TURNS)
    }
    // [编辑保护] 窗口起点不得越过「正在编辑的那一轮」：编辑态是行内 state，
    //   轮被折 = 行卸载 = 编辑框与草稿丢失。与上面的窗口收窄取更早的那个起点。
    if (editingTurnKey) {
      const editingIdx = keys.indexOf(editingTurnKey)
      if (editingIdx >= 0) windowStart = Math.min(windowStart, editingIdx)
    }
    const folded: string[] = []
    for (let i = 0; i < windowStart; i++) {
      const k = keys[i]!
      // [2026-11-02 用户二次实测「发送了用户消息 又没有锁定了 往上又能拉到历史」]
      //
      // <b>根因</b>：这一行原本无条件 `if (revealedFoldKeys.has(k)) break` ——
      //   `revealedFoldKeys` 记录的是**用户之前点过「⋯ 已折叠 N 轮（点击展开）」**的轮。
      //   一旦用户历史上展开过更早的轮，那个键就永久留在集合里（只在切会话时清空）
      //   ⇒ 新发消息时折叠循环走到该键就 `break`，后面的轮**全部不折** ⇒ 历史又出现了。
      //   这正是「有时候锁得住、有时候锁不住」的原因（取决于之前有没有点过展开）。
      //
      // <b>修法</b>：**执行中（!turnEnded）一律无视 revealedFoldKeys** ——
      //   用户要的是「发送后只看当前轮」，之前展开过什么都不算数；
      //   轮次结束后（turnEnded=true）恢复尊重用户的展开选择。
      //   ⚠️ 移除 `activeTurnKeys` 短路（上一轮已做的）：正在跑的旧轮也必须能折。
      if (turnEnded && revealedFoldKeys.has(k)) break
      folded.push(k)
    }
    /**
     * [2026-11-03 用户实测「中途消费补发消息后历史没减除，F5 才对」]
     *
     * <p><b>缺口</b>：上面的 `keys` 只来自 `orderedTurnKeys(messages)` —— 而**窗口外的
     * 流式块**（F5 重连回放 / 消费排队消息后残留的旧轮块）其 uid 根本不在 `messages` 里
     * （实测：块 uid = `msg-c29ebc4c`，窗口内 user 行是 `msg-queued-*`）。这些键既不进
     * `keys`，也就永远进不了 `folded` ⇒ 它们的 DOM 一直留着 = 「历史没被减除」。
     *
     * <p><b>修法</b>：执行中（`!turnEnded`）把「不在窗口内的块轮键」一并折起。判据只认
     * **块的 uid**（`groups` 用同一口径算出的 turnKey），不看内容 —— 完成态（`turnEnded`）
     * 不折，保证轮末历史照常恢复可见。
     */
    if (!turnEnded) {
      const inWindow = new Set(keys)
      const { latest: latestUserTurnId } = collectUserTurnIds(messages)
      const liveBlocks = sessionId ? (useChatStore.getState().streams[sessionId] ?? []) : []
      /**
       * ⛔ [2026-11-03 用户实测「中间发消息时正在执行 / 扫光条偶发不显示」]
       *
       * <p><b>成因</b>：排队消费起新轮时，新一轮的块先到、而它的 user 行还没进 `messages`
       * （queue.drained 的 append 与 chunk 到达是两条独立路径）。此时 `latestUserTurnId` 还是
       * **上一轮**的 id ⇒ 新一轮的块被判成「窗口外的旧轮」⇒ 整轮被折叠 ⇒ 正在执行 / 扫光条全没了。
       *
       * <p><b>判据</b>：**最后一个流式块所属的轮永远不折** —— 它就是当前正在产出的那一轮，
       * 与它有没有 user 行无关。
       */
      const lastBlock = streamIds.length > 0 ? liveBlocks.find((x) => x.assistantMessageId === streamIds[streamIds.length - 1]) : undefined
      const runningTurnKey = lastBlock?.userMessageId ?? null
      // ⛔ 窗口里没有任何 user 行（首屏未拉回 / 本轮 user 尚未到达）⇒ 无从判断谁「更早」，
      //   一律不折 —— 否则会把正在输出的整轮藏掉（实测：thinkingTokens 两例白屏）。
      if (latestUserTurnId != null) {
        for (const blockId of streamIds) {
          const b = liveBlocks.find((x) => x.assistantMessageId === blockId)
          if (!b?.userMessageId) continue
          if (b.userMessageId === latestUserTurnId) continue
          if (b.userMessageId === runningTurnKey) continue
          // [编辑保护] 编辑中的轮不折（折 = 行卸载 = 编辑框与草稿丢失）
          if (b.userMessageId === editingTurnKey) continue
          if (inWindow.has(b.userMessageId)) continue
          if (!folded.includes(b.userMessageId)) folded.push(b.userMessageId)
        }
      }
    }
    return folded
  }, [messages, revealedFoldKeys, activeTurnKeys, turnEnded, streamIds, sessionId, editingMsgId])
  const foldedSet = useMemo(() => new Set(foldedTurnKeys), [foldedTurnKeys])
  /** 折叠区内的轮**不渲染 DOM**（既留数据又不占渲染）；点击折叠行后它们才出现。 */
  const visibleRows = useMemo(
    () => (foldedSet.size === 0 ? flatRows : flatRows.filter((r) => !foldedSet.has(r.turnKey))),
    [flatRows, foldedSet],
  )
  /**
   * [cron-visible] 定时任务区间：把 scheduled_task_fire → done/failed/cancelled 之间的行
   * 视觉上收进一个带框容器（首尾圆角 + 中段连续边线）。
   *
   * <p><b>WHY 只标注、不改渲染分组</b>：MessageList 的行渲染与折叠 / 轮键 / 流式序号强耦合，
   * 把 map 回调抽成独立函数再分组会动到核心渲染路径；这里只预计算每行的区间角色
   * （head/body/foot），渲染结构不变，风险最小。
   *
   * <p>窗口截断兜底：只有 foot 没有 head（开始行已滑出加载窗口）→ 不标 foot，走原行渲染；
   * 只有 head 没有 foot（进行中 / 结束行尚未到达）→ open=true，渲染末尾「运行中」尾条。
   */
  // [cron-fold] 定时任务区间跟随所属轮的「已完成」折叠态，不单独做折叠行。
  const cronRange = useMemo(() => {
    const info = new Map<string, { role: 'head' | 'body' | 'foot'; state: string; headKey: string }>()
    const ranges: { headKey: string; turnKey: string; bodyIds: string[]; lastBodyKey: string | null }[] = []
    let active: { headKey: string; turnKey: string; bodyIds: string[]; lastBodyKey: string | null } | null = null
    const lastBodyKeyByHead = new Map<string, string>()
    for (const row of visibleRows) {
      const sub = row.kind === 'msg' ? row.m.subtype : null
      if (sub === 'scheduled_task_fire') {
        active = { headKey: row.key, turnKey: row.turnKey, bodyIds: [], lastBodyKey: null }
        ranges.push(active)
        info.set(row.key, { role: 'head', state: 'running', headKey: row.key })
        continue
      }
      if (sub === 'scheduled_task_done' || sub === 'scheduled_task_failed'
          || sub === 'scheduled_task_cancelled') {
        if (active != null) {
          const state = sub === 'scheduled_task_done' ? 'done'
            : sub === 'scheduled_task_failed' ? 'failed' : 'cancelled'
          info.set(row.key, { role: 'foot', state, headKey: active.headKey })
          if (active.lastBodyKey != null) lastBodyKeyByHead.set(active.headKey, active.lastBodyKey)
          active = null
        }
        continue
      }
      if (active != null) {
        info.set(row.key, { role: 'body', state: 'running', headKey: active.headKey })
        active.lastBodyKey = row.key
        if (row.kind === 'msg' && row.m.id) active.bodyIds.push(row.m.id)
      }
    }
    // [cron-fold] 同一轮内只展示**最后一个**定时任务框；更早的区间收进该轮「已完成」。
    //   非最后区间的 assistant 正文按中间过程处理（进折叠区），最后区间正文留在框里。
    const lastHeadByTurn = new Map<string, string>()
    for (const r of ranges) lastHeadByTurn.set(r.turnKey, r.headKey)
    const nonLatestBodyIds = new Set<string>()
    for (const r of ranges) {
      if (lastHeadByTurn.get(r.turnKey) !== r.headKey) {
        for (const id of r.bodyIds) nonLatestBodyIds.add(id)
      }
    }
    // [cron-footer] 定时任务框的整轮 footer（产物/变更/来源/消耗）不放进框内：
    //   区间闭合且有最后一条 body 时，把该 body 的 footer 移到区间尾条之后渲染。
    const footerMovedBodyKeys = new Set<string>()
    for (const r of ranges) {
      const k = lastBodyKeyByHead.get(r.headKey)
      if (k != null) footerMovedBodyKeys.add(k)
    }
    return { info, lastHeadByTurn, nonLatestBodyIds, lastBodyKeyByHead, footerMovedBodyKeys,
      open: active != null }
  }, [visibleRows])
  const expandFoldedTurns = useCallback(() => {
    setRevealedFoldKeys((prev) => new Set([...prev, ...foldedTurnKeys]))
  }, [foldedTurnKeys])
  /** [TurnFooter 逐轮] 每轮**最后一条 assistant 行** → footer 节点：
   *  · 已结束轮次：一行「共消耗 ◇ 金额 · 模型 · 时间」（左栏入口只在会话最后一条 assistant 上显示）；
   *  · 进行中轮次：不挂（内容未定稿，用量行等该轮结束再出现）。
   *  节点按 (文案/链接/计数) 缓存 → 消息增长时历史轮 footer 引用不变，不击穿行级 memo。 */
  const footerCacheRef = useRef(new Map<string, { key: string; node: ReactNode }>())
  const deliverables = artifacts?.deliverables ?? NO_ARTIFACTS
  /**
   * [产物按轮归属] 按 {@code sourceMessageId}（= 产出它的那一轮的用户消息 id）分桶。
   *
   * <p><b>WHY</b>（2026-11-05 用户裁定「轮次级别产物不是会话」）：产物是**某一轮**的交付物。
   * 此前把整会话的产物都挂在「最后一条 assistant」下 ⇒ 上一轮做的报告看起来像这一轮刚产出的
   * （用户实测截图：更早一轮的 记忆架构说明.html 出现在最新一轮末尾）。
   * 现在每轮只显示**自己那一轮**的产物；右侧栏「查看所有产物 (N)」仍看会话总量。
   *
   * <p>归属未知（{@code sourceMessageId} 为 null 的历史行）⛔ 不猜：不挂到任何一轮，
   * 只在右侧栏可见 —— 挂到「最后一条」正是本次要修掉的错误。
   */
  const deliverablesByTurn = useMemo(() => {
    const byTurn = new Map<string, SessionArtifactDto[]>()
    for (const d of deliverables) {
      const owner = d.sourceMessageId
      if (!owner) continue
      const list = byTurn.get(owner)
      if (list) list.push(d)
      else byTurn.set(owner, [d])
    }
    return byTurn
  }, [deliverables])
  const footerByRowKey = useMemo(() => {
    const lastAssistantRowByTurn = new Map<string, { key: string; msgId: string }>()
    for (const row of flatRows) {
      if (row.kind !== 'msg' || row.m.role !== 'assistant') continue
      lastAssistantRowByTurn.set(row.turnKey, { key: row.key, msgId: row.m.id })
    }
    // [引用入口] 全会话最后一条 assistant 行的 key（tailFooter 只挂这一条）
    let tailRowKey = ''
    for (const row of flatRows) {
      if (row.kind === 'msg' && row.m.role === 'assistant') tailRowKey = row.key
    }
    const prevCache = footerCacheRef.current
    const nextCache = new Map<string, { key: string; node: ReactNode }>()
    const result = new Map<string, ReactNode>()
    for (const [turnKey, row] of lastAssistantRowByTurn) {
      if (activeTurnKeys.has(turnKey)) continue
      const usageLabel = usageLabelByTurn.get(turnKey) ?? null
      const withLinks = row.msgId === lastAssistantId && turnEnded && onOpenRightTab != null
      // [产物卡片] 只挂**本轮的**产物（按 sourceMessageId 归属），位于 TurnFooter 之前。
      //   已结束的历史轮同样显示自己那轮 —— 不再把整会话产物堆到最后一条 assistant 下。
      const turnDeliverables = deliverablesByTurn.get(turnKey) ?? NO_ARTIFACTS
      const withArtifacts = turnDeliverables.length > 0
      const withTailFooter = row.key === tailRowKey && tailFooter != null
      if (!usageLabel && !withLinks && !withArtifacts && !withTailFooter) continue
      const cacheKey = `${usageLabel ?? ''}\u0000${withLinks ? 1 : 0}\u0000${artifactCount}\u0000${changeCount}\u0000${withTailFooter ? 1 : 0}`
        + `\u0000${withArtifacts ? artifactSigOf(turnDeliverables) : ''}`
      const cached = prevCache.get(row.key)
      const node = cached && cached.key === cacheKey
        ? cached.node
        : (
          <>
            {withTailFooter && tailFooter}
            {withArtifacts && (
              <TurnArtifacts
                items={turnDeliverables}
                onOpen={onOpenArtifact}
                onEdit={onEditArtifact}
                onOpenInBrowser={onOpenArtifactInBrowser}
              />
            )}
            {(usageLabel || withLinks) && (
              <TurnFooter artifactCount={artifactCount} changeCount={changeCount}
                onOpen={withLinks ? onOpenRightTab : undefined} usageLabel={usageLabel} />
            )}
          </>
        )
      nextCache.set(row.key, { key: cacheKey, node })
      result.set(row.key, node)
    }
    footerCacheRef.current = nextCache
    return result
  }, [flatRows, activeTurnKeys, usageLabelByTurn, lastAssistantId, turnEnded, artifactCount, changeCount,
      onOpenRightTab, deliverablesByTurn, onOpenArtifact, onEditArtifact, onOpenArtifactInBrowser, tailFooter])
  /** 用户手动展开/收起的历史轮次（缺省 = 已结束轮次收起、进行中轮次展开）。 */
  const [processOpenByTurn, setProcessOpenByTurn] = useState<Record<string, boolean>>({})
  const toggleTurnProcess = useCallback((key: string, open: boolean) => {
    setProcessOpenByTurn((prev) => ({ ...prev, [key]: !open }))
  }, [])
  useEffect(() => { setProcessOpenByTurn({}) }, [sessionId])
  /**
   * [2026-11-20] 该轮是否含系统注入行（技能清单 / 外部改文件 / hook 回执…）。
   *
   * <p>只用于两处：① 折叠入口存在性 —— 否则「只有注入行、没有思考/工具」的轮没有开关，
   * 而注入行收起态不渲染 ⇒ 永远看不到（死锁）；② 不参与段计数（不算「最新 3 段」）。
   */
  const hasSystemRowsByTurn = useMemo(() => {
    const set = new Set<string>()
    for (const row of flatRows) {
      if (row.kind !== 'msg' || !isSystemInjectedRow(row.m)) continue
      set.add(row.turnKey)
    }
    return set
  }, [flatRows])
  /**
   * [cron-fold] 该轮是否含定时任务区间（scheduled_task_fire/done/failed/cancelled）。
   *
   * <p>只用于「折叠入口存在性」：定时任务区间收起态跟随轮折叠（不渲染），若该轮只有
   * cron 区间、没有思考/工具，必须由它自己算作「有中间过程」提供「已完成」开关，
   * 否则区间隐藏后没有入口 = 永久不可见。
   */
  const hasCronRowsByTurn = useMemo(() => {
    const set = new Set<string>()
    for (const row of flatRows) {
      if (row.kind !== 'msg') continue
      const s = row.m.subtype
      if (s === 'scheduled_task_fire' || s === 'scheduled_task_done'
          || s === 'scheduled_task_failed' || s === 'scheduled_task_cancelled') {
        set.add(row.turnKey)
      }
    }
    return set
  }, [flatRows])
  /**
   * [peer-message 2026-11-22 用户裁定] 该轮是否含跨会话来信卡（`.msg.peer-message`）。
   *
   * <p>来信卡收起态不渲染（跟随轮折叠态，见渲染循环），与系统注入行同理：该轮若只有来信卡、
   * 没有思考/工具，它自己必须算作「有中间过程」，否则整轮没有折叠入口 ⇒ 来信永久不可见（死锁）。
   */
  const hasPeerMessageRowsByTurn = useMemo(() => {
    const set = new Set<string>()
    for (const row of flatRows) {
      // 派单行是轮起点（用户气泡位置），不算「中间过程」—— 它自己不该给该轮制造折叠入口。
      if (row.kind !== 'msg' || !isPeerAgentNotification(row.m) || isPeerLaunchRow(row.m)) continue
      set.add(row.turnKey)
    }
    return set
  }, [flatRows])
  /** [2026-11-20 用户裁定] 系统注入行改挂到该轮「状态行落点行」内部（已完成/正在执行下方）。
   *  carrier = 每轮第一条 assistant 落库行（与 {@link firstAssistantRowKeys} 同源）；只有它有状态行。
   *  有 carrier 的轮：注入行不再按自身 seq 渲染（见渲染循环的 return null），改由 carrier 传给
   *  {@link Message} 的 `systemInjected`。没有 assistant 行的轮保持原位（不能凭空消失）。 */
  const injectedCarrierByTurn = useMemo(() => {
    const map = new Map<string, string>()
    for (const row of visibleRows) {
      if (row.kind !== 'msg' || row.m.role !== 'assistant') continue
      if (!firstAssistantRowKeys.has(row.key)) continue
      map.set(row.turnKey, row.key)
    }
    return map
  }, [visibleRows, firstAssistantRowKeys])
  /** 每轮要移进折叠区的系统注入行（保持时间序）。只收有 carrier 的轮。 */
  const systemInjectedByTurn = useMemo(() => {
    const map = new Map<string, ChatMessageDto[]>()
    for (const row of visibleRows) {
      if (row.kind !== 'msg' || !isSystemInjectedRow(row.m)) continue
      if (!injectedCarrierByTurn.has(row.turnKey)) continue
      const arr = map.get(row.turnKey)
      if (arr) arr.push(row.m)
      else map.set(row.turnKey, [row.m])
    }
    return map
  }, [visibleRows, injectedCarrierByTurn])
  /**
   * [2026-11-12 用户裁定「另外我希望默认收起中间轮」] 轮级展开态 —— 落库段与流式块**共用同一份**。
   *
   * <p>默认 **false（收起）**：收起态会露「最新 3 段」，所以默认收起不会变成空白。
   * 用户点过 ⇒ 按用户的（true 展开 / false 收起）。
   */
  const turnOpenFor = useCallback(
    (turnKey: string) => processOpenByTurn[turnKey] ?? false,
    [processOpenByTurn],
  )
  /** 每轮第一条「含中间过程」的 assistant 消息 → 该轮唯一的「已完成」开关落点。
   *  ⚠️ 注入行也必须算「有中间过程」：它们收起态不渲染（见渲染循环），
   *  若该轮只有注入行而无思考/工具，没有折叠入口 ⇒ 永远展开不了 ⇒ 注入行死锁不可见。 */
  const firstIntermediateByTurn = useMemo(() => {
    const map = new Map<string, string>()
    for (const row of flatRows) {
      if (row.kind !== 'msg' || row.m.role !== 'assistant') continue
      if (map.has(row.turnKey)) continue
      const hasInter = cleanReasoning(row.m.reasoning) !== ''
        || (row.m.toolCalls ?? []).some((t) => !isSendUserMessage(t))
        || hasSystemRowsByTurn.has(row.turnKey)
        || hasPeerMessageRowsByTurn.has(row.turnKey)
        || hasCronRowsByTurn.has(row.turnKey)
      if (hasInter) map.set(row.turnKey, row.m.id)
    }
    return map
  }, [flatRows, hasSystemRowsByTurn, hasPeerMessageRowsByTurn, hasCronRowsByTurn])
  /**
   * 每轮**最后一条 assistant 行**的 id —— 「最终答复」判据。
   *
   * <p><b>WHY（2026-11-01 用户实测）</b>：一轮里模型会输出多段 assistant（思考→工具→再思考→…→收尾），
   * 每段都带 `content`。此前正文用 `ContentGuard text={msg.content}` **无条件渲染** ⇒ 过程旁白
   * （「设计确认。开始实施…」「现在实现后端…」）全都平铺在聊天区，用户看到一堆过程性碎句，
   * 而真正该展示的只有该轮<b>最后一段正文</b>。
   *
   * <p>故：非最终段的 `content` 视为**中间过程**，收进「已完成」折叠区；最终段正文留在正文区。
   * ⚠️ 与 `firstIntermediateByTurn` 同口径（同一 flatRows / 同一 turnKey），确保切点不落在一轮中间。
   */
  const lastAssistantIdByTurn = useMemo(() => {
    const map = new Map<string, string>()
    // ⚠️ 只看**已落库的 assistant 段**，不把流式块算进来：流式块是「下一段正在生成的输出」，
    //   它存在并不代表前面的落库段是过程旁白 —— 算进来的话该轮最后一条落库段正文会被误藏
    //   （实测导致 anchorSeqOrder / queuedUserOrder 共 7 个用例正文消失）。
    //   最终答复 = 该轮**最后一条已落库 assistant**；流式块内容由 StreamBlockRow 独立渲染。
    //
    // ⚠️ 只对「**有 user 锚**的轮」生效：无锚 assistant（窗口首段 / 后台注入行 / 纯 assistant 历史）
    //   会被 turnKeyOf 经 lastMsgTurnKey 串成同一个 key —— 那是分组的既有行为（为了让流式块有归属），
    //   但把它们里的非末条正文藏起来会误伤真实内容（实测 3 条无锚 assistant 只剩 1 条可见）。
    //   判据用 turnKey === 该行自身 id ⇒ 该轮有独立 user 锚（否则 key 来自前一行，不等于自身）。
    // ⭐ [2026-11-02 用户二次裁定 · 推翻「方案 C：进行中不折叠」]
    //
    // <b>WHY 推翻</b>：方案 C 保留全部中间旁白 ⇒ 一轮里每段 assistant 正文都平铺显示，
    // 而每段又各自带 `N nexus` 头 + 「正在执行 · 时长」状态行 ⇒ 用户实测
    // 「一个轮次内又有多个 nexus 回复」（截图实证：三段字字相同的内容 + 三个头）。
    //
    // 现改为：**执行中与结束后同一口径** —— 该轮只有最后一段算「最终答复」留在正文区，
    // 其余段正文收进「正在执行」折叠区（用户随时可点开看过程）。
    // 这样一轮恒定只有一个 nexus 头，而过程信息并没有丢（折叠区里仍在）。
    //
    // ⚠️ 仍然只看**已落库的 assistant 段**（不把流式块算进来）—— 理由见上方原注释：
    //   流式块是「下一段正在生成」，算进来会把前面的落库末段正文误藏（实测 7 个用例正文消失）。
    // ⚠️ 仍然只对「有 user 锚的轮」生效（row.turnKey === row.m.userMessageId）——
    //   无锚 assistant 会被 turnKeyOf 串成同一个 key，折叠会误伤真实内容。
    // [2026-11-02 用户实测「同样内容渲染两次」] **锚点判断改成按轮、不按段。**
    //
    // <b>原实现的洞</b>：判据是 `row.turnKey !== row.m.userMessageId` ⇒ 逐段比对。
    //   只要某轮的 assistant 段 `userMessageId` 与 turnKey 不一致（实测常见：null、
    //   或指向注入行），该段就被跳过 ⇒ 若**整轮**都被跳过，map 里没有该轮条目
    //   ⇒ `isFinalOfTurnFor` 回落 true ⇒ **每一段都当最终段平铺** ⇒ 同样内容出现两遍。
    //   （复现：u1 + 两个 userMessageId=null 的 assistant 段 → bodies 出现两次相同正文。）
    //
    // <b>新判据</b>：先算出「哪些轮有**真正的用户提问**锚」，只有这些轮才参与折叠；
    //   有锚的轮里，最后一条 assistant 段 = 最终段，其余段正文收进折叠区。
    //   无锚的轮（窗口头部截断 / 纯 assistant 历史）保持旧行为（全部展示），不误伤。
    const anchoredTurns = new Set<string>()
    for (const row of flatRows) {
      if (row.kind === 'msg' && isUserTurnRow(row.m)) anchoredTurns.add(row.turnKey)
    }
    for (const row of flatRows) {
      if (row.kind !== 'msg' || row.m.role !== 'assistant') continue
      if (!anchoredTurns.has(row.turnKey)) continue
      map.set(row.turnKey, row.m.id)
    }
    return map
  }, [flatRows])

  /** 该行是否本轮「最终段」（正文留在正文区）。查不到记录一律按最终段 —— ⛔ 不能返回 false，
   *  否则 undefined === id 恒 false 会把无锚行的正文全藏掉（实测 3 条无锚 assistant 全部丢正文）。 */
  const isFinalOfTurnFor = useCallback((row: { turnKey: string; m: ChatMessageDto }) => {
    if (row.m.role !== 'assistant') return true
    // [cron-fold] 非最后一个定时任务区间的正文一律按「中间过程」处理：收起态收进该轮的
    //   「已完成」折叠区；最后一个区间的正文留在框里（用户要求只展示最后一个定时任务框）。
    if (row.m.id && cronRange.nonLatestBodyIds.has(row.m.id)) return false
    const finalId = lastAssistantIdByTurn.get(row.turnKey)
    return finalId == null || finalId === row.m.id
  }, [lastAssistantIdByTurn, cronRange])
  /**
   * [2026-11-12] 一行在展开态折叠区里占几个「段」。
   *
   * <p>⚠️ 必须与 {@code Message} 的 `foldSegments` / {@code StreamBlockRow} 的段组装逐条对齐
   * （两边都按同一个段数切片）。
   * <p>落库段：思考块 / 灰色中间旁白（仅非最终段）/ 工具（整行合成 **1 段**）/ 每行系统注入 1 段。
   * <p>流式块：思考块 / 正文 / 工具（整块 1 段）—— 用户裁定「收起中间轮后也要展示最新三条输出，
   * 包括思考组件和工具」，而执行中的最新内容几乎都在流式块里，不纳入就会「收起来后一片空白」。
   */
  const intermediateSegCount = useCallback((row: { kind: 'msg'; key: string; turnKey: string; m: ChatMessageDto } | { kind: 'blk'; key: string; sid: string; blockId: string }) => {
    if (row.kind === 'blk') {
      const b = (useChatStore.getState().streams[row.sid] ?? []).find((x) => x.assistantMessageId === row.blockId)
      if (!b) return 0
      let n = 0
      if (cleanReasoning(b.reasoning) !== '') n += 1
      if (b.content && !isBriefBlock(b.toolCalls)) n += 1
      if ((b.toolCalls ?? []).some((t) => !isSendUserMessage(t))) n += 1
      return n
    }
    if (row.kind !== 'msg') return 0
    const m = row.m
    // [peer-message 2026-11-22 用户裁定] 跨会话来信卡是**独立行**（不参与 assistant 的折叠区），
    //   但它同样算「中间过程」1 段：否则收起态它永远露在外面，用户会误以为两条来信是连续发送的
    //   （中间的思考/工具已被折叠）。与工具整行同口径 —— 占「最新 3 段」的一个名额。
    //   ⚠️ 只算「收到消息」卡（isPeerAgentNotification）；hold 卡不在消息流、审批阻塞常显，另算。
    if (isPeerAgentNotification(m)) return 1
    if (m.role !== 'assistant' || m.isApiErrorMessage) return 0
    let n = 0
    if (cleanReasoning(m.reasoning) !== '') n += 1
    if (!isFinalOfTurnFor({ turnKey: row.turnKey, m }) && (m.content ?? '').trim() !== '') n += 1
    if ((m.toolCalls ?? []).some((t) => !isSendUserMessage(t))) n += 1
    return n
  }, [isFinalOfTurnFor])
  /**
   * [2026-11-12 用户裁定] 执行中的轮**收起**时要露出的尾部段 → 按行分配。
   *
   * <p><b>WHY 按「段」而不是按「行」</b>：一轮的中间过程分散在多条 assistant 行里，
   * 而「最新 3 段」经常跨行（末行 2 段 + 上一行 1 段）。按行裁会把整行都露出来，条数失控。
   *
   * <p>算法：对每个运行中的轮，从**最后一行往前**累加段数，直到凑满 {@link COLLAPSED_TAIL_SEGMENTS}；
   * 每个命中行记「它自己要被保留的尾部段数」。⛔ 只对执行中的轮计算 —— 已结束的轮收起后仍是干净一行。
   */
  const { tailKeepByRowKey, hiddenSegCountByTurn } = useMemo(() => {
    const keep = new Map<string, number>()
    /** [2026-11-12 用户裁定] 每轮被收起的段数：收起态要在状态行旁提示「隐藏了 N 项」，
     *  否则用户不知道下面还藏着内容、也就不点箭头展开（用户原话「不然用户不知道展开的」）。 */
    const hidden = new Map<string, number>()
    const empty = { tailKeepByRowKey: keep, hiddenSegCountByTurn: hidden }
    // [2026-11-12] 「在跑」的轮键：⛔ 不能只用 `activeTurnKeys` 去 filter —— 块 uid 为 null 时
    //   它会把所有块归到同一个 fallback key，而 flatRows 保留各自的块 key
    //   ⇒ 口径不一致会漏行（实测：两个流式块只给到后一个，前一个整块消失）。
    //   判据：流式块 = blockId 命中 streamIds；落库段 = activeTurnKeys。
    const streamIdSet = new Set(streamIds)
    const runningTurnKeys = new Set<string>()
    for (const row of visibleRows) {
      if (row.kind === 'blk') {
        if (streamIdSet.has(row.blockId)) runningTurnKeys.add(row.turnKey)
      } else if (row.kind === 'msg' && activeTurnKeys.has(row.turnKey)) {
        runningTurnKeys.add(row.turnKey)
      }
    }
    if (runningTurnKeys.size === 0) return empty
    // [2026-11-12] 流式块也参与分配：执行中「最新的内容」几乎都在流式块里，
    //   只数落库行会让收起态一片空白（用户实测截图）。
    const rows = visibleRows.filter((r): r is
      | { kind: 'msg'; key: string; turnKey: string; m: ChatMessageDto; seq: number }
      | { kind: 'blk'; key: string; sid: string; blockId: string; turnKey: string; seq: number } =>
      // [peer-message 2026-11-22] 来信卡也参与尾部窗口：它是独立行，但同样占「最新 3 段」的名额
      (r.kind === 'msg' && (r.m.role === 'assistant' || isPeerAgentNotification(r.m))) || r.kind === 'blk')
    for (const turnKey of runningTurnKeys) {
      const turnRows = rows.filter((r) => r.turnKey === turnKey)
      let need = COLLAPSED_TAIL_SEGMENTS
      let total = 0
      for (let i = turnRows.length - 1; i >= 0 && need > 0; i--) {
        const row = turnRows[i]!
        const n = intermediateSegCount(row)
        if (n === 0) continue
        total += n
        const take = Math.min(n, need)
        keep.set(row.key, take)
        need -= take
      }
      // need 耗尽时 total 只统计到「够 3 段」为止 ⇒ 还需要把更早的行也算进来，才能给出真实提示数。
      for (let i = 0; i < turnRows.length; i++) {
        const row = turnRows[i]!
        if (keep.has(row.key)) continue
        total += intermediateSegCount(row)
      }
      if (total > COLLAPSED_TAIL_SEGMENTS) hidden.set(turnKey, total - COLLAPSED_TAIL_SEGMENTS)
    }
    return { tailKeepByRowKey: keep, hiddenSegCountByTurn: hidden }
  }, [visibleRows, activeTurnKeys, streamIds, intermediateSegCount, streamShape, streamToolCount])
  /** [并行工具组] 同轮 `tool_use_summary` → 该轮**首个**多工具消息的工具组父行标题。
   *  同时记下被「消费」的那条摘要行 id：该轮展开时不再单独渲染它（摘要不显示两遍）；
   *  轮次收起时摘要行照常显示（组在折叠区里不可见，摘要是唯一线索）。 */
  const toolGroupMeta = useMemo(() => {
    const titleByMsgId = new Map<string, string>()
    const summaryIdByTurn = new Map<string, string>()
    const summaryByTurn = new Map<string, { id: string; text: string }>()
    const ownerByTurn = new Map<string, string>()
    /** 每轮首个工具名 → tool_use_summary 行的类型图标（Bash/命令类要显示终端图标，⛔ 通用扳手） */
    const toolNameByTurn = new Map<string, string>()
    let turnId: string | null = null
    let prevKey: string | null = null
    for (const m of messages) {
      if (!isDialogueRow(m)) continue
      // 与 groups 同一轮键口径（messageTurns.turnKeyOf）
      if (isUserTurnRow(m)) turnId = m.id
      const key: string = turnKeyOf(m, turnId ?? prevKey)
      prevKey = key
      if (m.author === 'attachment' && m.subtype === 'tool_use_summary') {
        const text = m.content?.trim() ?? ''
        if (text && !summaryByTurn.has(key)) summaryByTurn.set(key, { id: m.id, text })
        continue
      }
      if (m.role !== 'assistant') continue
      const tools = (m.toolCalls ?? []).filter((t) => !isSendUserMessage(t))
      if (tools.length > 0 && !toolNameByTurn.has(key)) toolNameByTurn.set(key, tools[0]!.name ?? '')
      if (tools.length > 1 && !ownerByTurn.has(key)) ownerByTurn.set(key, m.id)
    }
    for (const [key, ownerId] of ownerByTurn) {
      const sum = summaryByTurn.get(key)
      if (!sum) continue
      titleByMsgId.set(ownerId, sum.text)
      summaryIdByTurn.set(key, sum.id)
    }
    return { titleByMsgId, summaryIdByTurn, toolNameByTurn }
  }, [messages])
  /** 整轮墙钟时长（优先后端 F34 `turnDurationMs`；否则用「发起用户消息 → 本轮最后一条 assistant」
   *  的 createdAt 差值近似）。后端当前不产出 F34 ⇒ 常态走时间戳；解析失败/倒序 → 无时长（只显示「已完成」）。 */
  const turnDurationByKey = useMemo(() => {
    const out = new Map<string, number>()
    const start = new Map<string, number>()
    const end = new Map<string, number>()
    // 轮键与 groups 同口径（最近一条 user 消息的 id）：F34 时长按同一键归位，时间戳近似也按同一趟扫描。
    let turnId: string | null = null
    let prevKey: string | null = null
    for (const m of messages) {
      if (!isDialogueRow(m)) continue
      const isUserRow = isUserTurnRow(m)
      if (isUserRow) turnId = m.id
      const key: string = turnKeyOf(m, turnId ?? prevKey)
      prevKey = key
      // `turnDurationMs` 由后端 F34 出站（DTO 字段与渲染批次分离落地，故按可选字段读取）
      const dur = (m as ChatMessageDto & { turnDurationMs?: number | null }).turnDurationMs
      if (dur != null && dur > 0) out.set(key, dur)
      if (!m.createdAt) continue
      const t = Date.parse(m.createdAt)
      if (Number.isNaN(t)) continue
      if (isUserRow) {
        const prev = start.get(key)
        start.set(key, prev == null ? t : Math.min(prev, t))
      } else if (m.role === 'assistant') {
        const prev = end.get(key)
        end.set(key, prev == null ? t : Math.max(prev, t))
      }
    }
    for (const [key, s] of start) {
      if (out.has(key)) continue
      const e = end.get(key)
      if (e != null && e >= s) out.set(key, e - s)
    }
    return out
  }, [messages])
  /**
   * [2026-11-01 方案 3] 进行中轮次的**实时时长**（每秒推进一次）。
   *
   * <p><b>WHY 需要 tick</b>：结束轮的时长是静态的（`turnDurationByKey`，消息时间差）。
   * 但「正在执行 · 7m19s」要能看到秒数在走，否则用户分不清「还在跑」和「卡住了」。
   *
   * <p>⛔ 只在**有进行中轮次**时才起定时器：空闲会话零开销（否则 1s 一次全表重渲）。
   * 起点 = 该轮 user 消息的 createdAt（与结束态同一口径），故「进行中 7m19s」结束时
   * 不会跳变成另一个数字。
   */
  const [nowTick, setNowTick] = useState(() => Date.now())
  const hasRunningTurn = activeTurnKeys.size > 0
  useEffect(() => {
    if (!hasRunningTurn) return
    setNowTick(Date.now())
    const t = window.setInterval(() => setNowTick(Date.now()), 1000)
    return () => window.clearInterval(t)
  }, [hasRunningTurn])
  /** 轮次键 → 该轮起点（user 消息 createdAt）。只在进行中轮次用得上。 */
  const turnStartByKey = useMemo(() => {
    const out = new Map<string, number>()
    let turnId: string | null = null
    let prevKey: string | null = null
    for (const m of messages) {
      if (!isDialogueRow(m)) continue
      const isUserRow = isUserTurnRow(m)
      if (isUserRow) turnId = m.id
      const key = turnKeyOf(m, turnId ?? prevKey)
      prevKey = key
      if (!isUserRow || !m.createdAt) continue
      const t = Date.parse(m.createdAt)
      if (Number.isNaN(t)) continue
      const prev = out.get(key)
      out.set(key, prev == null ? t : Math.min(prev, t))
    }
    return out
  }, [messages])
  // [正文链接 2026-11-27] 相对路径解析基准（交付物目录 → 绑定项目根）传给正文渲染器；
  //   引用稳定，避免 memo 失效。⛔ 必须在下面「空态 return」之前（hooks 不得条件执行）。
  const localLinkOptions = useMemo(
    () => ({ baseDirs: linkBaseDirs ?? [], onUnresolved: onLinkUnresolved, onOpenLocal }),
    [linkBaseDirs, onLinkUnresolved, onOpenLocal],
  )
  // 空态（置于所有 hooks 之后 · React 19 hooks 规则：hooks 前不得条件 return）
  //   ⚠️ 有待确认来信时必须渲染：新会话可能一条历史都没有，但 hold 卡要在流里可见
  //   （否则「有件但看不到」= 用户认为消息丢了）。
  if (messages.length === 0 && streamIds.length === 0 && (peerHeldItems?.length ?? 0) === 0) {
    return null
  }
  // 流式尾块 id（给行打「streaming」尾态 class · 只在块增删时变化）
  const lastStreamId = streamIds.length > 0 ? streamIds[streamIds.length - 1] : undefined
  /**
   * [2026-11-03] 「思考中」占位上「正在执行 · 时长」的时长来源。
   *
   * <p>取**当前轮**（activeTurnKeys 里那一轮）的起点（该轮 user 消息 createdAt），
   * 与 Message 里的 `liveTurnMs` 同口径。取不到就显示空（不显示时长，不显示 0）。
   */
  /**
   * ⚠️ 时长取**最新那一轮**的起点，不是 `activeTurnKeys` 里的任意一轮：
   *   中途消费时 `activeTurnKeys` 里还挂着**旧轮**（旧轮的块还在 streams）⇒ 取它会显示旧轮的
   *   累计时长（用户会看到新消息下面是「正在执行 · 57m20s」，明显不对）。
   */
  const placeholderDuration = (() => {
    if (!showPendingPlaceholder || latestTurnKey == null) return null
    const s = turnStartByKey.get(latestTurnKey)
    return s == null ? null : formatTurnDuration(Math.max(0, nowTick - s))
  })()
  const planSlotValue = pendingPlanApproval && onPlanDecision
    ? { request: pendingPlanApproval, onDecision: onPlanDecision, onPlanClearContext }
    : null
  return (
    <PlanApprovalSlot.Provider value={planSlotValue}>
    <LocalLinkProvider value={localLinkOptions}>
    <>
    <div className="stream-inner" ref={streamWrapRef}>
      {/* [OBS2] 消息区整层边界：兜住「按 flow 组装本区域的 JSX 本身出错」这类容器级异常
          （行级边界在下面 flatRows.map 里，管「某一条消息毒」）。两层都渲染不出额外 DOM（无错时
          边界直接返回 children），所以既不改变布局也不影响 streamWrapRef 的滚动绑定。
          ⛔ 防御性兜底，不是本批根因修复（根因是 STOMP 通道无心跳、半开连接不可察）。 */}
      <ErrorBoundary
        tag="MessageList.area"
        title="消息区显示出错了"
        hint="输入框仍可使用。点「重试」重新渲染消息区。"
      >
      {/* 对话裁剪 hover 按钮样式（组件内联 · 对齐 CommandPalette 先例）；确认弹窗已并入 DialogOpsModal 裁剪 tab */}
      <style>{`
/* [2026-11-14] 引用 chip：数值照抄源站 components/css/chat-citations.less（.citation / .citation-kb）
   —— 浅底不描边、secondary 灰字、0.72em、pill 圆角、图标 1em 占 68% 不透明度。
   ⛔ 不要再自造蓝色 pill / 固定 11px / 竖线分隔。 */
.content.md a[href^="#kb-cite-"] {
  display: inline-flex; align-items: center; gap: 2px;
  box-sizing: border-box; max-width: 180px; padding: 0 5px; margin: 0 0.06em;
  vertical-align: baseline; transform: translateY(-0.04em);
  border: 0; border-radius: 999px;
  background: rgba(0, 0, 0, 0.06); color: rgba(0, 0, 0, 0.6);
  font-size: 0.72em; font-weight: 400; line-height: 1.45;
  white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
  text-decoration: none; cursor: pointer;
  transition: background .15s ease, color .15s ease;
}
.content.md a[href^="#kb-cite-"]::before {
  content: ''; width: 1em; height: 1em; flex-shrink: 0; opacity: .68;
  background-color: currentColor;
  -webkit-mask: url("data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%20viewBox%3D%220%200%2016%2016%22%3E%3Cpath%20fill-rule%3D%22evenodd%22%20clip-rule%3D%22evenodd%22%20d%3D%22M2%203C2%202.17157%202.67157%201.5%203.5%201.5H12C12.2761%201.5%2012.5%201.72386%2012.5%202V11C12.5%2011.2761%2012.2761%2011.5%2012%2011.5H4C3.44772%2011.5%203%2011.9477%203%2012.5C3%2013.0523%203.44772%2013.5%204%2013.5H13V2.5H14V14C14%2014.2761%2013.7761%2014.5%2013.5%2014.5H4C2.89543%2014.5%202%2013.6046%202%2012.5V3ZM3%2010.7676C3.29417%2010.5974%203.63571%2010.5%204%2010.5H11.5V2.5H3.5C3.22386%202.5%203%202.72386%203%203V10.7676ZM12.5%2013H3.5V12H12.5V13Z%22%20fill%3D%22%23000%22%2F%3E%3C%2Fsvg%3E") center / contain no-repeat;
  mask: url("data:image/svg+xml,%3Csvg%20xmlns%3D%22http%3A%2F%2Fwww.w3.org%2F2000%2Fsvg%22%20viewBox%3D%220%200%2016%2016%22%3E%3Cpath%20fill-rule%3D%22evenodd%22%20clip-rule%3D%22evenodd%22%20d%3D%22M2%203C2%202.17157%202.67157%201.5%203.5%201.5H12C12.2761%201.5%2012.5%201.72386%2012.5%202V11C12.5%2011.2761%2012.2761%2011.5%2012%2011.5H4C3.44772%2011.5%203%2011.9477%203%2012.5C3%2013.0523%203.44772%2013.5%204%2013.5H13V2.5H14V14C14%2014.2761%2013.7761%2014.5%2013.5%2014.5H4C2.89543%2014.5%202%2013.6046%202%2012.5V3ZM3%2010.7676C3.29417%2010.5974%203.63571%2010.5%204%2010.5H11.5V2.5H3.5C3.22386%202.5%203%202.72386%203%203V10.7676ZM12.5%2013H3.5V12H12.5V13Z%22%20fill%3D%22%23000%22%2F%3E%3C%2Fsvg%3E") center / contain no-repeat;
}
.content.md a[href^="#kb-cite-"]:hover { background: rgba(0, 0, 0, 0.10); color: rgba(0, 0, 0, 0.9); }
.content.md a[href^="#kb-cite-"]:focus-visible { outline: 2px solid rgba(0, 0, 0, 0.15); outline-offset: 2px; }

/* 引用入口（知识库「本次引用了 N 个文档」）：浅绿 pill —— 与来源/文件语义同色，轻、不抢正文 */
.kb-cite-open {
  display: inline-flex; align-items: center; gap: 4px;
  padding: 2px 10px; border-radius: 999px;
  border: 1px solid #c9ead8;
  background: #eefaf3;
  color: #0e8a4a;
  font-size: 12px; font-weight: 400; line-height: 20px;
  cursor: pointer;
  transition: background .15s ease, color .15s ease, border-color .15s ease;
}
.kb-cite-open:hover {
  background: #e2f6ea;
  border-color: #a9e3c2;
  color: #0b7a41;
}
.kb-cite-open:focus-visible { outline: 2px solid #c9ead8; outline-offset: 2px; }

        .msg-hover-actions {
          position: absolute;
          top: 4px;
          right: 8px;
          display: flex;
          gap: 6px;
          z-index: 1;
        }
        /* 用户消息：顶部恒定留白（28px）供删除按钮 absolute 右上——按钮不占文档流，
           不因 hover 改变布局（不抖动），且气泡在留白下方不被覆盖 */
        .msg.user { padding-top: 28px; }
        /* 用户消息附件行（chat-demo UserMessage.files）：图片与文件同一个 wrap 容器 · 右对齐 ·
           底对齐 · gap 10；消息里有文件时图片缩到 64（同 message-file-image-size 机制） */
        .user-files {
          display: flex;
          flex-wrap: wrap;
          align-items: flex-end;
          justify-content: flex-end;
          gap: 10px;
          max-width: 100%;
          margin-bottom: 8px;
          --user-file-image-size: 120px;
        }
        .user-files.with-docs { --user-file-image-size: 64px; }
        .user-file-image {
          flex: none;
          width: var(--user-file-image-size);
          height: var(--user-file-image-size);
          padding: 0;
          border: 1px solid var(--hairline);
          border-radius: 16px;
          background: var(--surface-2);
          overflow: hidden;
          cursor: zoom-in;
        }
        .user-file-image img {
          display: block;
          width: 100%;
          height: 100%;
          object-fit: cover;
        }
        .user-edit-file .uaf-name,
        .uaf-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        /* CRON 定时任务触发系统通知（scheduled_task_fire · 对齐 CC SystemTextMessage「❋ 任务执行中」） */
        .msg.system-notice { justify-content: flex-start; padding: 4px 0; }
        .system-notice {
          display: inline-flex;
          align-items: center;
          gap: 6px;
          font-size: 12.5px;
          color: var(--ink-muted);
          background: rgba(0,0,0,.045);
          border: 1px solid rgba(0,0,0,.06);
          border-radius: 6px;
          padding: 5px 10px;
        }
        .system-notice .sn-icon { color: var(--accent); font-size: 13px; line-height: 1; }
        /* [cron-visible] 定时任务带框容器（开始 → 执行 → 结束）· 首尾圆角 + 中段连续边线 */
        .cron-range-head {
          display: flex; align-items: center; gap: 8px;
          margin: 12px 0 0; padding: 8px 12px;
          background: var(--accent-soft);
          border: 1px solid var(--accent-soft-strong);
          border-left: 3px solid var(--accent);
          border-bottom: 0;
          border-radius: 10px 10px 0 0;
          font-size: 12.5px; color: var(--accent);
        }
        .cron-range-head .cr-title {
          min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 600;
        }
        .cron-range-head .cr-icon { flex-shrink: 0; font-size: 13px; }
        .cron-range-head .cr-pulse {
          flex-shrink: 0; width: 7px; height: 7px; border-radius: 50%;
          background: var(--running); margin-left: auto;
          animation: cron-pulse 1.2s ease-in-out infinite;
        }
        @keyframes cron-pulse {
          0%, 100% { opacity: .35; transform: scale(.9); }
          50% { opacity: 1; transform: scale(1.15); }
        }
        .cron-range-body {
          margin: 0; padding: 2px 12px 4px;
          background: #fbfcff;
          border-left: 3px solid var(--accent);
          border-right: 1px solid var(--accent-soft-strong);
        }
        .cron-range-body.cron-done { border-left-color: var(--success); }
        .cron-range-body.cron-failed { border-left-color: var(--error); }
        .cron-range-body.cron-cancelled { border-left-color: var(--ink-tertiary); }
        .cron-range-body .msg { margin: 0; }
        .cron-range-foot {
          display: flex; align-items: center; gap: 8px;
          margin: 0 0 12px; padding: 8px 12px;
          background: var(--accent-soft);
          border: 1px solid var(--accent-soft-strong);
          border-left: 3px solid var(--accent);
          border-top: 0;
          border-radius: 0 0 10px 10px;
          font-size: 12px; color: var(--accent);
        }
        .cron-range-foot .cr-icon { flex-shrink: 0; font-size: 12px; }
        .cron-range-foot .cr-text {
          min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
        }
        .cron-range-foot.cron-done {
          border-color: rgba(93,184,114,.22); border-left-color: var(--success);
          background: var(--success-soft); color: var(--success-dark);
        }
        .cron-range-foot.cron-failed {
          border-color: rgba(198,69,69,.22); border-left-color: var(--error);
          background: var(--error-soft); color: var(--error-dark);
        }
        .cron-range-foot.cron-cancelled {
          border-color: var(--hairline-strong); border-left-color: var(--ink-tertiary);
          background: var(--surface-3); color: var(--ink-subtle);
        }
        /* [cron-footer] 整轮统计行放在定时任务框外面（不是卡片的一部分） */
        .cron-range-footer {
          margin: -4px 0 12px; padding: 0 4px;
        }
        /* 覆盖 globals.css 的 .msg .delete-btn 绝对定位，改由 flex 容器排布 */
        .msg .msg-hover-actions .delete-btn { position: static; }
        /* 删除按钮醒目：橙边框/文字 + 淡橙底（危险删除语义 · 对齐项目 accent #0f5fd4） */
        .msg .msg-hover-actions .delete-btn {
          border-color: #0f5fd4;
          color: #0f5fd4;
          background: #eaf2fe;
        }
        .msg .msg-hover-actions .delete-btn:hover { background: #0f5fd4; color: #fff; }
        /* tool_use_summary 摘要行：居中弱化窄行（工具批 · 不进模型上下文） */
        .msg.tool-use-summary {
          display: flex;
          align-items: center;
          justify-content: center;
          gap: 6px;
          max-width: 640px;
          margin: 2px auto 4px;
          padding: 2px 10px;
          font-size: 11.5px;
          line-height: 1.5;
          color: var(--ink-muted, #888);
          background: var(--surface-2, #f2f2f3);
          border: 1px solid var(--hairline, #e5e5e5);
          border-radius: 999px;
          text-align: center;
          user-select: none;
        }
        .msg.tool-use-summary .tus-icon { flex-shrink: 0; font-size: 11px; opacity: 0.85; }
        .msg.tool-use-summary .tus-text {
          overflow: hidden;
          text-overflow: ellipsis;
          white-space: nowrap;
        }
        /* [2026-11-02 用户实测「nexus 回复被切成多段」] 后台任务通知行。
           形态：一行弱化可展开通知（铃铛 + 「收到子代理通知 · 完成：…」+ 折叠箭头），
           点开露出原始 XML。⛔ 不是用户气泡、也不开新轮 —— 它紧贴在「正在执行」下面。 */
        .msg.task-notice {
          flex-direction: column;
          align-items: stretch;
          margin: 6px 0;
        }
        .msg.task-notice .tn-head {
          display: flex;
          align-items: center;
          gap: 6px;
          width: 100%;
          padding: 5px 10px;
          background: var(--surface-2, #eff2f8);
          border: 0;
          border-radius: 8px;
          font-family: inherit;
          font-size: 12px;
          color: var(--ink-subtle, #5f6875);
          text-align: left;
          cursor: pointer;
          transition: background 120ms var(--ease, ease);
        }
        .msg.task-notice .tn-head:hover { background: var(--surface-3, #e9edf4); }
        /* [2026-11-20 用户裁定] 系统注入行与工具行一致：**顶格左对齐** + 宽度跟文字走（fit-content），
           ⛔ 不居中、⛔ 不固定最大宽度、⛔ 不吃满 .stream-inner（= 输入框同宽）。
           max-width:100% 只作展开态长正文的溢出兜底。agent-notice 等复用 task-notice 的行不受影响。 */
        .msg.task-notice.sys-injected {
          width: fit-content;
          max-width: 100%;
          margin: 2px 0 4px;
        }
        .msg.task-notice .tn-icon { flex-shrink: 0; display: inline-flex; color: var(--accent, #0f5fd4); }
        .msg.task-notice .tn-icon svg { width: 13px; height: 13px; }
        .msg.task-notice .tn-text {
          flex: 1;
          overflow: hidden;
          text-overflow: ellipsis;
          white-space: nowrap;
        }
        .msg.task-notice .tn-caret {
          flex-shrink: 0;
          width: 12px; height: 12px;
          transition: transform 0.2s var(--ease, ease);
        }
        .msg.task-notice .tn-caret.open { transform: rotate(180deg); }
        .msg.task-notice .tn-body {
          margin: 6px 0 0;
          padding: 8px 10px;
          background: var(--surface-2, #eff2f8);
          border-radius: 8px;
          font-family: var(--font-mono, ui-monospace, monospace);
          font-size: 11.5px;
          line-height: 1.6;
          color: var(--ink-subtle, #5f6875);
          white-space: pre-wrap;
          word-break: break-word;
          max-height: 240px;
          overflow-y: auto;
        }
        /* [peer-failure] 跨会话投递失败通知条：复用 task-notice 结构，左侧 error 强调边 + 图标着色。
           颜色全走主题变量（surface/ink/error），深浅色自动适配；文案必须整行可读 ⇒ 不省略号截断。 */
        .msg.task-notice.peer-failure-notice .tn-head {
          border-left: 3px solid var(--error, #C64545);
          color: var(--ink, #14181f);
        }
        .msg.task-notice.peer-failure-notice .tn-icon { color: var(--error, #C64545); }
        /* 深色主题：--error 未在 data-theme=dark 覆盖，原色在深底上对比不足 ⇒ 用同色系提亮值 */
        .app[data-theme="dark"] .msg.task-notice.peer-failure-notice .tn-head { border-left-color: #e07a7a; }
        .app[data-theme="dark"] .msg.task-notice.peer-failure-notice .tn-icon { color: #e07a7a; }
        .msg.task-notice.peer-failure-notice .tn-text {
          white-space: normal;
          overflow: visible;
          text-overflow: clip;
        }
        .msg.task-notice.peer-failure-notice .tn-body { font-family: inherit; }
        /* [peer-message] 跨会话通知展开后的来源元信息（from / from-session / hop-chain）。
           与正文同底色、独立一块；标题/属性都是他人数据，纯文本显示。 */
        .msg.task-notice .tn-meta {
          margin: 6px 0 0;
          padding: 6px 10px;
          background: var(--surface-2, #eff2f8);
          border-radius: 8px;
          font-size: 11.5px;
          line-height: 1.6;
          color: var(--ink-subtle, #5f6875);
          word-break: break-word;
        }
        /* [peer-message] 跨会话来信 · 对话流内联卡片（对齐 CC：来信直接进流、正文默认可见）。
           视觉复用既有变量与圆角：surface-2 底 + hairline 描边 + 左侧 accent 强调边（深浅色随变量切换）。
           ⛔ 不使用独立配色系统；旧的 task-notice 通知条样式保留给同会话子代理通知 / 空闲通知等场景。 */
        .msg.peer-message {
          flex-direction: column;
          align-items: stretch;
          gap: 0;
          margin: 4px 0 18px;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-card {
          box-sizing: border-box;
          width: 100%;
          padding: 10px 14px;
          background: var(--surface-2, #eff2f8);
          border: 1px solid var(--hairline);
          border-left: 3px solid var(--accent);
          border-radius: 10px;
        }
        /* [peer-launch] 派单 = 来信卡片放进「用户气泡位置」：气泡只当右对齐容器
           （透明 / 无边框 / 无阴影），卡片保留自己的底色、左强调边与来源头
           （用户 2026-11-22 裁定 · 视觉 A）。 */
        .msg.user.peer-launch { justify-content: flex-end; }
        .msg.user .peer-launch-bubble {
          background: transparent;
          border: none;
          box-shadow: none;
          padding: 0;
          max-width: 78%;
        }
        .msg.user .peer-launch-bubble .pm-card { width: auto; }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-head {
          display: flex;
          align-items: baseline;
          flex-wrap: wrap;
          gap: 8px;
          margin-bottom: 6px;
        }
        /* [peer-head] 方向 + 来源固定文案：收到消息 · 来自会话《标题》
           （用户 2026-11-21 终稿；⛔ 不再用 @发送方名，@ 后面恒等于会话标题，容易被读成人名） */
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-dir {
          flex-shrink: 0;
          padding: 0 7px;
          border-radius: 999px;
          font-size: 10.5px;
          line-height: 17px;
          font-weight: 600;
          background: var(--accent-soft);
          color: var(--accent);
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-from-label {
          flex-shrink: 0;
          font-size: 12.5px;
          color: var(--ink-subtle);
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-src {
          font-family: var(--font-mono, ui-monospace, monospace);
          font-size: 11px;
          color: var(--ink-tertiary);
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-mode {
          padding: 0 7px;
          border-radius: 999px;
          background: var(--accent-soft);
          color: var(--accent);
          font-size: 11px;
          line-height: 17px;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-time {
          margin-left: auto;
          font-size: 11.5px;
          color: var(--ink-subtle);
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-body {
          font-size: 13.5px;
          line-height: 1.6;
          color: var(--ink-muted);
          white-space: pre-wrap;
          word-break: break-word;
        }
        /* 长文折叠 = 12 行（1.6 行高 × 12）；展开/收起按钮由 peerBodyIsLong 决定是否存在 */
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-body.clamped {
          max-height: 19.2em;
          overflow: hidden;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-more,
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-copy,
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-src-toggle {
          margin-top: 6px;
          padding: 1px 8px;
          font-family: inherit;
          font-size: 11.5px;
          line-height: 1.6;
          color: var(--ink-subtle);
          background: transparent;
          border: 1px solid var(--hairline-strong);
          border-radius: 999px;
          cursor: pointer;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-more:hover,
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-copy:hover,
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-src-toggle:hover { color: var(--ink); background: var(--surface-3); }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-foot {
          display: flex;
          align-items: center;
          gap: 8px;
          margin-top: 6px;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-foot .pm-copy,
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-foot .pm-src-toggle { margin-top: 0; }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-meta {
          margin-top: 8px;
          padding-top: 8px;
          border-top: 1px dashed var(--hairline-strong);
          font-size: 11.5px;
          line-height: 1.6;
          color: var(--ink-subtle);
          word-break: break-word;
        }
        /* [peer] 标题跳转 = 显式点击（button 重置成文本观感；键盘 focus 可见）。
           ⛔ 只是展示入口：不自动跳、不因渲染/事件切会话。 */
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-title.pm-jump,
        .msg.peer-hold .ph-title.ph-jump {
          padding: 0;
          border: 0;
          background: transparent;
          font-family: inherit;
          text-align: left;
          cursor: pointer;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-title.pm-jump:hover,
        .msg.peer-hold .ph-title.ph-jump:hover { color: var(--accent); text-decoration: underline; }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-title.pm-jump:focus-visible,
        .msg.peer-hold .ph-title.ph-jump:focus-visible {
          outline: 2px solid var(--accent);
          outline-offset: 2px;
          border-radius: 4px;
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-title {
          font-size: 13px;
          font-weight: 600;
          color: var(--ink);
          word-break: break-word;
        }
        /* 标题缺失只说「未命名会话」，不冒充具体名字 */
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-title.is-missing { color: var(--ink-subtle); }
        /* 未声明 ≠ default：虚线灰底，不冒充任何具体模式 */
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-mode.undeclared {
          background: transparent;
          border: 1px dashed var(--hairline-strong);
          color: var(--ink-subtle);
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-admission {
          padding: 0 7px;
          border-radius: 999px;
          font-size: 11px;
          line-height: 17px;
          background: var(--surface-3);
          color: var(--ink-subtle);
        }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-admission.auto { background: #eefaf3; color: #0e8a4a; }
        :is(.msg.peer-message, .msg.user .peer-launch-bubble) .pm-admission.approved { background: var(--accent-soft); color: var(--accent); }
        /* [peer-hold] 待确认来信：警示虚线边（与已投递卡片的实线 + accent 左边区分）。
           正文/标题同样是他人数据 → 纯文本。 */
        .msg.peer-hold {
          flex-direction: column;
          align-items: stretch;
          gap: 0;
          margin: 4px 0 18px;
        }
        .msg.peer-hold .ph-card {
          box-sizing: border-box;
          width: 100%;
          padding: 10px 14px;
          background: #fff7e6;
          border: 1px dashed #e3b06f;
          border-left: 3px dashed #d97706;
          border-radius: 10px;
        }
        .msg.peer-hold.declined .ph-card {
          background: var(--surface-2);
          border: 1px solid var(--hairline);
          border-left: 3px solid var(--hairline-strong);
        }
        .msg.peer-hold .ph-head {
          display: flex;
          align-items: baseline;
          flex-wrap: wrap;
          gap: 6px;
        }
        .msg.peer-hold .ph-lead { font-size: 12.5px; color: var(--ink-subtle); }
        .msg.peer-hold .ph-title {
          font-size: 13px;
          font-weight: 600;
          color: var(--ink);
          word-break: break-word;
        }
        .msg.peer-hold .ph-src {
          font-family: var(--font-mono, ui-monospace, monospace);
          font-size: 11px;
          color: var(--ink-tertiary);
        }
        .msg.peer-hold .ph-flag { font-size: 12px; font-weight: 600; color: #8a4b00; }
        .msg.peer-hold.declined .ph-flag { font-weight: 500; color: var(--ink-subtle); }
        .msg.peer-hold .ph-reason { font-size: 11.5px; color: #8a4b00; }
        .msg.peer-hold .ph-badges {
          display: flex;
          align-items: center;
          flex-wrap: wrap;
          gap: 6px;
          margin: 4px 0 6px;
          font-size: 11px;
          color: var(--ink-subtle);
        }
        .msg.peer-hold .ph-mode,
        .msg.peer-hold .ph-admission {
          padding: 0 7px;
          border-radius: 999px;
          line-height: 17px;
          background: var(--surface-3);
        }
        .msg.peer-hold .ph-admission.auto { background: #eefaf3; color: #0e8a4a; }
        .msg.peer-hold .ph-admission.approved { background: var(--accent-soft); color: var(--accent); }
        .msg.peer-hold .ph-time { margin-left: auto; font-size: 11.5px; }
        .msg.peer-hold .ph-body {
          font-size: 13.5px;
          line-height: 1.6;
          color: var(--ink-muted);
          white-space: pre-wrap;
          word-break: break-word;
        }
        .msg.peer-hold .ph-body.clamped { max-height: 19.2em; overflow: hidden; }
        .msg.peer-hold .ph-body.ph-empty { color: var(--ink-subtle); font-style: italic; }
        .msg.peer-hold .ph-more {
          margin-top: 6px;
          padding: 1px 8px;
          font-family: inherit;
          font-size: 11.5px;
          line-height: 1.6;
          color: var(--ink-subtle);
          background: transparent;
          border: 1px solid var(--hairline-strong);
          border-radius: 999px;
          cursor: pointer;
        }
        .msg.peer-hold .ph-more:hover { color: var(--ink); background: var(--surface-3); }
        .msg.peer-hold .ph-actions { display: flex; gap: 8px; margin-top: 8px; }
        .msg.peer-hold .ph-reject,
        .msg.peer-hold .ph-accept {
          padding: 2px 10px;
          font-family: inherit;
          font-size: 12px;
          line-height: 1.6;
          border-radius: 7px;
          cursor: pointer;
        }
        .msg.peer-hold .ph-reject { background: #fff; border: 1px solid #e3b06f; color: #8a4b00; }
        .msg.peer-hold .ph-reject:hover { border-color: #d97706; }
        .msg.peer-hold .ph-accept { background: #d97706; border: 1px solid #d97706; color: #fff; }
        .msg.peer-hold .ph-accept:hover { background: #b45309; border-color: #b45309; }
        .msg.peer-hold .ph-reject:disabled,
        .msg.peer-hold .ph-accept:disabled { opacity: .6; cursor: default; }
        .msg.peer-hold .ph-error {
          margin-top: 6px;
          padding: 5px 9px;
          border-radius: 8px;
          background: rgba(0, 0, 0, 0.04);
          color: var(--ink-muted);
          font-size: 11.5px;
        }
        /* [P2-13] compact 摘要卡片：CC CompactSummary 专用渲染（⏺ 标题行 + 折叠正文），
           不是用户气泡 —— 摘要正文默认收起（= CC prompt 模式），展开 = CC transcript 模式 */
        .msg.compact-summary {
          flex-direction: column;
          align-items: flex-start;
          max-width: 720px;
          margin: 6px auto 8px;
          padding: 10px 14px;
          font-size: 12.5px;
          color: var(--ink-muted, #888);
          background: var(--surface-2, #f2f2f3);
          border: 1px solid var(--hairline, #e5e5e5);
          border-radius: 10px;
        }
        .msg.compact-summary .cs-head { display: flex; align-items: center; gap: 8px; width: 100%; }
        .msg.compact-summary .cs-dot { flex-shrink: 0; font-size: 12px; line-height: 1; opacity: 0.9; }
        .msg.compact-summary .cs-title { font-weight: 600; color: var(--ink, #333); }
        .msg.compact-summary .cs-toggle {
          margin-left: auto;
          padding: 1px 8px;
          font-size: 11px;
          font-family: inherit;
          color: var(--ink-subtle, #666);
          background: transparent;
          border: 1px solid var(--hairline, #e5e5e5);
          border-radius: 999px;
          cursor: pointer;
        }
        .msg.compact-summary .cs-toggle:hover { color: var(--ink, #333); background: var(--surface-3, #eaeaea); }
        .msg.compact-summary .cs-body {
          width: 100%;
          margin-top: 8px;
          padding-top: 8px;
          border-top: 1px dashed var(--hairline, #e5e5e5);
          color: var(--ink, #333);
        }
        /* [P2-15] Stop hook 摘要行：元数据型内容（⏺ Ran N stop hooks + 错误行），
           左对齐弱化摘要，与 user/assistant 气泡区分（CC SystemTextMessage 同款语义） */
        .msg.stop-hook-summary {
          flex-direction: column;
          align-items: flex-start;
          margin: 4px 0 6px;
          padding-left: 2px;
          font-size: 12.5px;
          color: var(--ink-muted, #888);
          line-height: 1.6;
        }
        .msg.stop-hook-summary .shs-head { display: flex; align-items: baseline; gap: 6px; }
        .msg.stop-hook-summary .shs-dot { flex-shrink: 0; font-size: 11px; opacity: 0.85; }
        .msg.stop-hook-summary .shs-title b { color: var(--ink, #333); }
        .msg.stop-hook-summary .shs-line { padding-left: 14px; }
        .msg.stop-hook-summary .shs-branch { margin-right: 6px; opacity: 0.6; }
        .msg.stop-hook-summary .shs-error { color: var(--warning, #c9820e); }
        /* SendUserMessage（CC BriefTool）正文块：无工具边框/无折叠，读起来就是 Claude 说的话
           （对齐 CC tools/BriefTool/UI.tsx:55-68 默认分支：no tool chrome / no gutter mark） */
        .sum-body { display: block; }
        .sum-attachments { margin-top: 4px; }
        .sum-att {
          display: flex;
          align-items: baseline;
          gap: 4px;
          font-size: 12.5px;
          line-height: 1.7;
          color: var(--ink-muted, #888);
        }
        .sum-att-kind { flex-shrink: 0; opacity: 0.85; }
        /* 路径可能很长：截断显示，完整值在 title（对齐 CC getDisplayPath 单行展示语义） */
        .sum-att-path {
          overflow: hidden;
          text-overflow: ellipsis;
          white-space: nowrap;
          max-width: 520px;
        }
        .sum-att-size { flex-shrink: 0; opacity: 0.75; }
        /* SendUserMessage 失败态：红字一行（对齐 CC FallbackToolUseErrorMessage.tsx:54 「color='error'」
           + :75-78 的 <Text color="error">）——绝不渲染投递正文/附件，避免失败被当成投递成功 */
        .sum-error {
          color: var(--error);
          font-size: 13px;
          line-height: 1.6;
          white-space: pre-wrap;
          word-break: break-word;
        }
        /* ===== 通用消息 UI（本批从场景分支搬入；样式原在 globals.css，按「本批只改本文件」内联于此） ===== */
        /* [轮次消息头合并] 同轮非首段的头像占位：宽度与头像一致，正文/工具行仍与首段左对齐 */
        .msg .avatar-gutter { width: 30px; flex-shrink: 0; }
        /* [同轮段间距] 同一轮内连续 assistant 段（后段带 .turn-cont）：24px → 6px。
           只收窄「后面紧跟同轮段」的那一条 ⇒ 轮次之间、用户↔助手之间仍是 24px。 */
        .stream-inner > .msg.assistant:has(+ .msg.assistant.turn-cont) { margin-bottom: 6px; }
        /* [轮次中间过程折叠] 已结束轮次顶部的收起开关行（状态文案 + 时长 + 箭头）
           [2026-11-18 用户裁定] 字号与正文一致（16px，含时长里的数字） */
        .turn-process-toggle {
          display: inline-flex;
          align-items: center;
          gap: 6px;
          margin: 2px 0 8px;
          padding: 0;
          border: 0;
          background: none;
          font-family: inherit;
          font-size: 16px;
          line-height: 1.5;
          color: var(--ink-faint);
          cursor: pointer;
          user-select: none;
          transition: color 0.15s;
        }
        .turn-process-toggle:hover { color: var(--ink-muted, #777); }
        /* [2026-11-01 方案 3] 进行中的状态行：蓝色（「还在跑」），与结束态的灰色区分。
           波浪点复用 .wave-dots（与「思考中…」同一动画，用户不用学第二套视觉语言）。 */
        .turn-process-toggle.running { color: var(--accent, #0f5fd4); }
        .turn-process-toggle.running .turn-process-status { font-weight: 600; }
        .turn-process-toggle.running .turn-process-dur { color: var(--ink-subtle, #5f6875); }
        .turn-process-toggle.running .wave-dots { color: var(--accent, #0f5fd4); }
        /* 扫光条：进行中才有；**收起态保留** —— 那是「还在跑」的唯一动效线索。 */
        .exec-scan-line {
          position: relative; height: 2px; border-radius: 1px;
          background: var(--surface-3, #e9edf4);
          overflow: hidden; margin: 0 0 10px; width: 180px;
        }
        .exec-scan-line::after {
          content: ''; position: absolute; top: 0; bottom: 0; width: 42%;
          background: linear-gradient(90deg, transparent, var(--accent, #0f5fd4), transparent);
          animation: exec-scan 1.5s ease-in-out infinite;
        }
        @keyframes exec-scan { 0% { left: -42%; } 100% { left: 100%; } }
        /* [2026-11-10] 扫光条**不再跟随系统「减少动态效果」偏好**。
           WHY：Windows 关掉「动画效果」⇒ WebView2 客户端 prefers-reduced-motion=reduce
           （Chrome 不跟随 ⇒ 浏览器正常、客户端静止）⇒ 扫光条在客户端永远不动，
           而它是「还在跑」的唯一动效线索 ⇒ 状态信息丢失。
           裁定：动效由产品「设置 → 动画」开关控制（.app.no-animations 用
           animation-duration:0s !important 全局压制，已覆盖「产品关 ⇒ 静止」）。 */
        .app.no-animations .exec-scan-line::after { animation: none; left: 29%; }
        /* 波浪点仍尊重系统偏好（纯装饰，不承载状态信息，静止不丢信息）。 */
        @media (prefers-reduced-motion: reduce) {
          .turn-process-toggle.running .wave-dots i { animation: none; opacity: .7; }
        }
        .turn-process-status { font-weight: 500; }
        .turn-process-dur { font-variant-numeric: tabular-nums; }
        /* [2026-11-12] 收起态「隐藏了 N 项」提示：比时长更弱，不抢视线。
           [2026-11-18 用户裁定] 字号随状态行统一 16px（含数字），只靠颜色弱化。 */
        .turn-process-more { color: var(--ink-faint); }
        .turn-process-caret { width: 12px; height: 12px; transition: transform 0.2s ease; }
        .turn-process-caret.open { transform: rotate(180deg); }
        .turn-process-body { margin: 2px 0 8px; }
        .turn-process-body .thinking-wrap { margin-top: 0; }
        .turn-process-body .tool-card:last-child { margin-bottom: 4px; }
        /* [中间旁白正文] 过程碎句在折叠区里按「弱化的过程文案」呈现：比最终答复小一号、次级色、
           且左侧一条细竖线把它与思考/工具卡归为同一档过程内容。展开后仍可读，收起时不可见。 */
        .turn-process-body .turn-process-text {
          margin: 6px 0 6px 2px; padding-left: 10px;
          border-left: 2px solid var(--hairline, #eceef2);
          font-size: 12.5px; color: var(--ink-subtle, #5f6875);
        }
        .turn-process-body .turn-process-text > :first-child { margin-top: 0; }
        .turn-process-body .turn-process-text > :last-child { margin-bottom: 0; }
        /* [过程行间距] 思考块与上一行间距 12px → 4px（段间距另由 .turn-cont 收窄） */
        .thinking-wrap { margin-top: 4px; }
        /* 思考正文：隐藏滚动条（仍可滚动）；流式中：固定 3 行窗口，只露最新内容 */
        .thinking-body::-webkit-scrollbar { display: none; width: 0; height: 0; }
        .msg.streaming .thinking-body { max-height: 64px; overflow-y: auto; }
        /* Tool Row（紧凑过程行）：默认单行灰字，无卡片边框/背景/阴影；点击行展开 IN/OUT */
        .tool-card { background: none; border: 0; border-radius: 0; margin: 0 0 1px; overflow: visible; }
        .tool-card .head {
          display: inline-flex;
          align-items: center;
          gap: 6px;
          width: fit-content;
          max-width: calc(100% + 12px);
          margin: 0 -6px;
          padding: 2px 6px;
          background: none;
          border: 0;
          border-radius: 6px;
          font-family: var(--font-sans);
          font-size: 12px;
          line-height: 1.7;
          color: var(--ink-tertiary);
          text-align: left;
          cursor: pointer;
          transition: background-color .15s ease, box-shadow .15s ease, color .15s ease;
        }
        .tool-card .head .icon {
          width: 16px; height: 16px; color: var(--accent);
          display: flex; align-items: center; justify-content: center;
        }
        .tool-card .head .tc-icon {
          flex-shrink: 0; width: 16px; height: 16px;
          display: inline-flex; align-items: center; justify-content: center;
          color: var(--ink-faint); transition: color .15s ease;
        }
        .tool-card .head .tc-icon svg { width: 14px; height: 14px; }
        .tool-card .head:hover .tc-icon { color: var(--ink-tertiary); }
        .tool-card .head .name {
          flex-shrink: 0; max-width: 42%; overflow: hidden; text-overflow: ellipsis;
          white-space: nowrap; font-family: var(--font-sans);
          color: var(--ink-tertiary); font-weight: 500; font-size: 12px;
        }
        .tool-card .head .name.danger { color: var(--error); }
        .tool-card .tc-summary {
          flex: 0 1 auto; min-width: 0; max-width: 480px; overflow: hidden;
          text-overflow: ellipsis; white-space: nowrap; font-size: 12px; color: var(--ink-faint);
        }
        .tool-card .tc-status { flex-shrink: 0; width: 12px; font-size: 12px; line-height: 1; text-align: center; }
        .tool-card .tc-status.done { color: var(--success-dark); }
        .tool-card .tc-status.error { color: var(--error); }
        .tool-card .tc-status.interrupted { color: var(--ink-faint); }
        .tool-card .tc-status.running { color: var(--running); animation: tc-status-pulse 1.3s ease-in-out infinite; }
        @keyframes tc-status-pulse { 0%, 100% { opacity: 0.45; } 50% { opacity: 1; } }
        @media (prefers-reduced-motion: reduce) { .tool-card .tc-status.running { animation: none; } }
        .tool-card .head .tc-bg {
          font-size: 10px; padding: 2px 7px; border: 1px solid var(--hairline);
          border-radius: var(--r-xs); background: var(--surface-2); color: var(--running);
          cursor: pointer; flex-shrink: 0;
        }
        .tool-card .head .tc-bg:hover { border-color: var(--running); background: var(--surface-3); }
        .tool-card .body {
          margin: 2px 0 4px 18px; padding: 0 0 0 10px; border-left: 2px solid #E2E2E2;
          font-family: var(--font-sans); font-size: 11.5px; color: var(--ink-muted); line-height: 1.5;
        }
        .tool-card .body .k { color: var(--ink-faint); }
        .tool-card .body .s { color: var(--success-dark); }
        /* hover 整行略深 + 阴影（提示可点击展开查看）· 文字颜色提到与正文同级 */
        .tool-card .head:hover {
          color: var(--ink, #1d1d1f);
          background: var(--surface-2);
          box-shadow: 0 2px 8px rgba(18, 28, 45, 0.12);
        }
        .tool-card .head:hover .name { color: var(--ink, #1d1d1f); }
        .tool-card .head:hover .tc-summary { color: var(--ink-subtle, #5f6875); }
        .tool-card .head:hover .tc-status { color: var(--ink-subtle, #5f6875); }
        .tool-card .head:hover .tc-chevron { color: var(--ink-subtle, #5f6875); }
        .tool-card .tc-chevron {
          width: 12px; height: 12px; margin-left: 2px; color: var(--ink-faint);
          flex-shrink: 0; transition: transform 0.15s ease;
        }
        .tool-card.open .tc-chevron { transform: rotate(90deg); }
        .tool-card .tc-io {
          margin: 2px 0 4px 18px; padding: 2px 0 2px 10px; border-left: 2px solid #E2E2E2;
          font-family: var(--font-sans); font-size: 11.5px; color: var(--ink-muted);
          max-height: 260px; overflow: auto;
        }
        .tool-card .tc-io-row { display: flex; gap: 8px; padding: 4px 0; align-items: baseline; }
        .tool-card .tc-io-label {
          flex-shrink: 0; min-width: 28px; font-size: 10px; font-weight: 600;
          letter-spacing: 0.06em; color: var(--ink-faint);
        }
        .tool-card .tc-io-text { flex: 1; white-space: pre-wrap; word-break: break-word; line-height: 1.5; }
        .tool-card .tc-io-text[data-error='true'] { color: var(--error); }
        .tool-card .tc-ansi {
          flex: 1; min-width: 0; font-family: var(--font-mono, ui-monospace, Consolas, monospace);
          font-size: 12px; line-height: 1.5; white-space: pre-wrap; word-break: break-word;
          background: #1e1e1e; color: #d4d4d4; border: 1px solid rgba(255, 255, 255, 0.08);
          border-radius: var(--r-md); padding: 8px 10px;
        }
        .tool-card .tc-ansi.error { color: #ff6b6b; }
        .tool-card .tc-ansi-line { min-height: 1.5em; }
        .tool-card .tc-ansi-toggle {
          margin-top: 6px; background: none; border: none; padding: 0; font-size: 11px;
          color: #9a9a9a; cursor: pointer; text-decoration: underline; text-underline-offset: 2px;
        }
        .tool-card .tc-ansi-toggle:hover { color: #2672d8; }
        .app[data-theme="dark"] .tool-card .tc-ansi { background: #161616; border-color: rgba(255, 255, 255, 0.12); }
        .tool-card .tc-io-divider { display: block; height: 1px; margin: 4px 0; background: var(--hairline); }
        .tool-card .tc-io-row.out { align-items: flex-start; }
        .tool-card .tc-copy {
          margin-left: auto; flex-shrink: 0; margin-top: 1px; padding: 2px 8px;
          font-size: 10.5px; line-height: 1.5; border: 1px solid var(--hairline);
          border-radius: var(--r-xs); background: var(--surface-2); color: var(--ink-muted);
          cursor: pointer; opacity: 0.55;
          transition: opacity 120ms var(--ease), color 120ms var(--ease), border-color 120ms var(--ease);
        }
        .tool-card .tc-copy:hover { opacity: 1; color: var(--ink); border-color: var(--ink-faint); background: var(--surface-3); }
        .tool-card .auto-approved {
          display: inline-flex; align-items: center; flex-shrink: 0; gap: 4px;
          font-size: 10.5px; color: var(--success-dark); background: var(--success-soft);
          border: 1px solid rgba(93, 184, 114, 0.28); border-radius: var(--r-xs); padding: 1px 7px;
        }
        .tool-card .ws-body {
          margin: 2px 0 4px 18px; padding: 4px 0 4px 10px; border-left: 2px solid #E2E2E2;
        }
        /* [并行工具组] 父行 + 缩进子项（默认展开） */
        .tool-group { margin: 0 0 1px; }
        .tool-group .tg-head {
          display: inline-flex;
          align-items: center;
          gap: 6px;
          width: fit-content;
          max-width: calc(100% + 12px);
          margin: 0 -6px;
          padding: 2px 6px;
          background: none;
          border: 0;
          border-radius: 6px;
          font-family: var(--font-sans);
          font-size: 12px;
          line-height: 1.7;
          color: var(--ink-tertiary);
          text-align: left;
          cursor: pointer;
          transition: background-color .15s ease, box-shadow .15s ease, color .15s ease;
        }
        .tool-group .tg-head:hover {
          color: var(--ink-subtle);
          background: var(--surface-2);
          box-shadow: 0 1px 4px rgba(18, 28, 45, 0.08);
        }
        .tool-group .tg-head .tc-icon {
          flex-shrink: 0; width: 16px; height: 16px;
          display: inline-flex; align-items: center; justify-content: center;
          color: var(--ink-faint); transition: color .15s ease;
        }
        .tool-group .tg-head .tc-icon svg { width: 14px; height: 14px; }
        .tool-group .tg-head:hover .tc-icon { color: var(--ink-tertiary); }
        .tool-group .tg-head .tc-status { flex-shrink: 0; width: 12px; font-size: 12px; line-height: 1; text-align: center; }
        .tool-group .tg-head .tc-status.done { color: var(--success-dark); }
        .tool-group .tg-head .tc-status.error { color: var(--error); }
        .tool-group .tg-head .tc-status.interrupted { color: var(--ink-faint); }
        .tool-group .tg-head .tc-status.running { color: var(--running); animation: tc-status-pulse 1.3s ease-in-out infinite; }
        @media (prefers-reduced-motion: reduce) {
          .tool-group .tg-head .tc-status.running { animation: none; }
        }
        .tool-group .tg-title {
          flex: 0 1 auto; min-width: 0; max-width: 480px; overflow: hidden;
          text-overflow: ellipsis; white-space: nowrap; font-weight: 500; color: var(--ink-tertiary);
        }
        .tool-group .tg-head:hover .tg-title { color: var(--ink-subtle); }
        .tool-group .tg-chevron {
          width: 12px; height: 12px; margin-left: 2px; color: var(--ink-faint);
          flex-shrink: 0; transition: transform .15s ease;
        }
        .tool-group.open .tg-chevron { transform: rotate(90deg); }
        .tool-group .tg-body { margin: 1px 0 2px 19px; }
        /* [产物卡片] 最后一条 assistant 下方（TurnFooter 之前） */
        .msg-artifacts { margin-top: 12px; display: flex; flex-direction: column; gap: 7px; }
        .msg-artifact {
          display: flex; align-items: center; gap: 10px; min-height: 52px; padding: 10px 12px;
          border-radius: 10px; background: rgba(120, 120, 128, 0.07);
          transition: background 0.14s var(--ease), box-shadow 0.14s var(--ease);
        }
        .msg-artifact.clickable { cursor: pointer; }
        .msg-artifact.clickable:hover { background: rgba(120, 120, 128, 0.1); box-shadow: 0 3px 10px rgba(0, 0, 0, 0.08); }
        .msg-artifact .ma-icon {
          width: 32px; height: 32px; border-radius: 8px; display: grid; place-items: center;
          flex: 0 0 auto; background: rgba(0, 113, 227, 0.1); color: var(--accent, #0071e3);
        }
        .msg-artifact .ma-icon svg { width: 16px; height: 16px; }
        .msg-artifact .ma-main { min-width: 0; flex: 1; display: flex; flex-direction: column; gap: 1px; }
        .msg-artifact .ma-name {
          font-size: 13px; font-weight: 500; color: var(--ink, #1d1d1f);
          white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
        }
        .msg-artifact .ma-sub {
          font-size: 11.5px; color: var(--ink-faint, #86868b);
          white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
        }
        /* [用户消息编辑重发] 气泡下方 meta 行（时间 + 编辑 + 复制）：默认透明，hover 淡入 */
        .user-msg-meta {
          display: flex; gap: 10px; align-items: center; justify-content: flex-end;
          margin-top: 6px; font-size: 11.5px; line-height: 1; color: var(--ink-tertiary);
          opacity: 0; pointer-events: none; transition: opacity .16s ease;
        }
        .user-msg-meta.show { opacity: 1; pointer-events: auto; }
        .um-act {
          width: 20px; height: 20px; display: inline-flex; align-items: center; justify-content: center;
          padding: 0; border: none; border-radius: 5px; background: transparent; color: inherit;
          font-family: inherit; font-size: 11.5px; line-height: 1; cursor: pointer;
          transition: background .15s ease, color .15s ease;
        }
        .um-act:hover { background: rgba(20, 24, 31, .07); color: var(--ink-muted); }
        .um-act svg { width: 13px; height: 13px; display: block; }
        .um-act.is-copied { width: auto; padding: 0 5px; color: var(--ink-muted); }
        /* [用户消息编辑重发] 编辑态输入块：与气泡同宽 */
        .user-edit {
          width: 100%; min-width: 320px; max-width: 72%; box-sizing: border-box;
          padding: 12px 14px; background: var(--surface-1, #fff);
          border: 1px solid var(--hairline); border-radius: 14px;
          box-shadow: 0 2px 12px rgba(0, 0, 0, .06);
        }
        .user-edit-input {
          display: block; width: 100%; box-sizing: border-box; margin: 0; padding: 0;
          border: none; outline: none; background: transparent; color: var(--ink);
          font-family: inherit; font-size: 14px; line-height: 1.6; resize: none; overflow: auto;
        }
        .user-edit-hint {
          display: flex; align-items: center; gap: 5px; margin-top: 8px;
          font-size: 11.5px; color: var(--ink-tertiary); text-align: left;
        }
        /* [2026-11-01] 编辑态里保留显示原消息的图片/附件 —— 否则用户看不出重发会不会带上它们 */
        .user-edit-attach { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
        .user-edit-thumb {
          width: 56px; height: 56px; object-fit: cover;
          border-radius: 8px; border: 1px solid var(--hairline); display: block;
        }
        .user-edit-file {
          display: inline-flex; align-items: center; gap: 5px; max-width: 100%;
          padding: 3px 8px; border-radius: 6px; background: var(--surface-2, #f4f6fa);
          border: 1px solid var(--hairline); font-size: 11.5px; color: var(--ink-muted);
        }
        .user-edit-file svg { width: 12px; height: 12px; flex-shrink: 0; }
        .user-edit-file .uaf-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
        .user-edit-hint .ue-info { width: 12px; height: 12px; flex-shrink: 0; }
        .user-edit-error { margin-top: 6px; font-size: 11.5px; color: var(--error, #d93025); text-align: left; }
        .user-edit-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 10px; }
        .user-edit-actions button {
          height: 28px; padding: 0 14px; border: 1px solid transparent; border-radius: 8px;
          font-family: inherit; font-size: 12.5px; cursor: pointer;
          transition: background .15s ease, opacity .15s ease;
        }
        .user-edit-actions .ue-cancel { background: rgba(20, 24, 31, .06); color: var(--ink-muted); }
        .user-edit-actions .ue-cancel:hover:not(:disabled) { background: rgba(20, 24, 31, .1); }
        .user-edit-actions .ue-send { background: #14181f; color: #fff; }
        .user-edit-actions .ue-send:hover:not(:disabled) { background: #000; }
        .user-edit-actions button:disabled { opacity: .45; cursor: not-allowed; }
        /* [P2-13] compact 摘要「已压缩」胶囊 */
        .msg.compact-summary .cs-badge {
          flex-shrink: 0; padding: 1px 8px; border-radius: 999px;
          background: var(--accent-soft, #eaf2fe); color: var(--accent, #0f5fd4);
          font-size: 11px; font-weight: 700; letter-spacing: 0.2px;
        }
        /* [任务结束入口] 助手消息底部入口行（产物 / 变更 / 来源）· 深色文字 + 灰色数量 + ›，
           分隔线在上；数量不挤在一起（gap 22px），本轮消耗靠右 */
        .msg-links {
          display: flex;
          align-items: center;
          flex-wrap: wrap;
          gap: 22px;
          margin-top: 20px;
          padding-top: 16px;
          border-top: 1px solid var(--hairline);
        }
        .msg-link {
          display: inline-flex;
          align-items: center;
          gap: 5px;
          padding: 2px 0;
          font-family: inherit;
          font-size: 13px;
          line-height: 1.5;
          color: var(--ink);
          background: transparent;
          border: 0;
          cursor: pointer;
        }
        .msg-link:hover { text-decoration: underline; text-underline-offset: 3px; }
        .msg-link .n { color: var(--ink-subtle); font-weight: 400; }
        .msg-link .arr { color: var(--ink-faint); font-size: 12px; }
        /* [本轮消耗] 行右侧汇总：共消耗 · 模型 · 时间（等宽、弱化、不换行） */
        .turn-usage {
          margin-left: auto;
          font-family: var(--font-mono);
          font-size: 12px;
          line-height: 1.5;
          color: var(--ink-faint);
          white-space: nowrap;
        }
      `}</style>
      {/* ══════════ 顶部三块：执行中**整块不渲染** ══════════
          [2026-11-02 用户裁定] 执行中这三块不显示（「用户对话就是顶，等结束之后再看到」）。
          ⚠️ 注意：**只隐藏这三行 chrome，不折叠历史消息本身**。
          早先版本把窗口同时收成 1 轮 ⇒ 历史轮从 DOM 里消失、折叠行又不渲染
          ⇒ 用户「往上拉拉不到」（实测）。现折叠窗口始终按 FOLD_DEFAULT_TURNS，
          执行中只是不画这三行，往上仍可正常滚到历史。
          ⛔ 不要改成 disabled / 半透明 —— 用户明确说「直接不显示」。 */}
      {turnEnded && (
        <>
          {/* [paging] 顶部「加载更多」：滚动容器里的**第一个可见元素**（按钮以上不得有任何 padding/占位
              —— .stream 的 padding-top 已在 globals.css 里按 :has(> .stream-inner) 清零，留白由按钮自身 padding 承担）。
              后端还有更早历史（hasMore，按轮口径）时显示；已经到底 → 隐藏。 */}
          {(hasMore && onLoadOlder != null) && (
            <button type="button" className="ml-load-older" disabled={loadingOlder} onClick={loadOlderClick}>
              {loadingOlder ? '加载中…' : `加载更多（再显示 ${LOAD_OLDER_TURNS} 轮）`}
            </button>
          )}
          {/* [轮窗口] 已经到会话开头（没有更早历史）→ 用日期给出「这是第几条」的绝对位置锚。
              与「加载更多」按钮同一位置、互斥：有更早历史时显示按钮，到底时显示本行。 */}
          {hasMore === false && onLoadOlder != null && flatRows.length > 0 && (
            <div className="ml-top-boundary">{topBoundaryDate ? `已加载到会话开始 · ${topBoundaryDate}` : '已加载到会话开始'}</div>
          )}
          {/* [折叠显示] 比默认窗口更早的已加载轮 → 一行折叠（点击本地展开，不发请求）。
              位置固定为「加载更多」按钮（/ 已到底标记）之下的第一块 ⇒ 按钮仍是滚动容器的第一个可见元素。
              [2026-11-02] 执行中整块不渲染（见上方说明），故这里的展开按钮恒可点。 */}
          {/* [折叠 = 真删 · 2026-11-02] 计数 = 内存里被临时折起的轮 + store 已移出内存的轮。
              点击 = 先展开内存里的（零延迟），再向后端重拉更早一轮（真删的只能这样回来）。 */}
          {(foldedTurnKeys.length > 0 || foldedTurnCount > 0) && (
            <button
              type="button"
              className="ml-fold-row"
              aria-expanded={false}
              onClick={() => { expandFoldedTurns(); onExpandOlder?.() }}
            >
              ⋯ 已折叠 {foldedTurnKeys.length + foldedTurnCount} 轮对话（点击展开）
            </button>
          )}
        </>
      )}
      {/* [历史提问跳转] 目标不在已加载窗口且补拉不到 → 明确提示（⛔ 不静默失败）。
          ⚠️ 这条**不受** turnEnded 门控：它是「跳转失败」的显式反馈，执行中也必须能看到。 */}
      {jumpMiss && <div className="ml-jump-miss" role="status">该提问不在当前窗口</div>}
      {/* F29 · 元消息（续写提示 / budget nudge）isMeta=true 不展示；role=tool 工具结果消息已含于
          assistant.toolCalls[].result（DB 重拉后），独立渲染会重复噪音 → 一并过滤 */}
      {/* 按 userMessageId 分组渲染（消息链锚定 · 对齐 GET /messages 后端出站链）：
          每组 = 一个 flow（user 消息 + 其 assistant/工具流），工具轮挂主气泡下；排队场景顺序正确 */}
      {visibleRows.map((row) => {
        // [cron-visible] 定时任务开始 / 结束条由区间容器渲染（不渲染原消息行）。
        const cronRole = row.kind === 'msg' ? cronRange.info.get(row.key) : undefined
        // [cron-fold] 同一轮内只展示最后一个定时任务框：更早的区间整体收进该轮「已完成」。
        //   收起态隐藏（展开该轮后全部显示）；保留承载「已完成」状态行的那一条作为入口。
        const cronIsOlderInTurn = cronRole != null
          && !turnOpenFor(row.turnKey)
          && cronRange.lastHeadByTurn.get(row.turnKey) !== cronRole.headKey
          && firstIntermediateByTurn.has(row.turnKey)
          && !firstAssistantRowKeys.has(row.key)
        if (cronIsOlderInTurn) return null
        if (row.kind === 'msg' && cronRole?.role === 'head') {
          return <CronRangeHead key={row.key} msg={row.m} state={cronRole.state} />
        }
        if (row.kind === 'msg' && cronRole?.role === 'foot') {
          // [cron-footer] 整轮 footer（产物/变更/来源/消耗）渲染在框外面，不塞进定时任务卡片。
          const bodyKey = cronRange.lastBodyKeyByHead.get(cronRole.headKey)
          const footerNode = bodyKey != null ? footerByRowKey.get(bodyKey) : undefined
          return (
            <Fragment key={row.key}>
              <CronRangeFoot msg={row.m} state={cronRole.state} />
              {footerNode != null && (
                <div className="cron-range-footer">{footerNode}</div>
              )}
            </Fragment>
          )
        }
        // [OBS2] 每一行单独包一层错误边界：React 18+ 未捕获的渲染错误会卸载**整棵**子树，
        //   即「一条消息毒」会带走整个消息列表。逐行隔开后，坏的那条只挂自己那一行。
        //   ⛔ 只加这一层壳，不动行内渲染逻辑。
        if (row.kind === 'msg') {
          // [2026-11-20 用户裁定「消息末尾 + 收起时不露」] 系统注入行按自身位置渲染（在对话流里），
          //   但**跟随所属轮的收起态**：收起时不显示、展开后按真实位置显示。
          //   它们由后端在当轮尾部 append（seq 单调）⇒ 展开时就在「消息末尾」，
          //   不再是「挂在某轮折叠区里、看起来像被插到前面」。⛔ 仍不进用户气泡。
          if (isSystemInjectedRow(row.m)) {
            // [2026-11-20 用户裁定] 该轮有状态行承载行 → 由它渲染在「已完成 / 正在执行」下方；
            //   此处不再按自身 seq 渲染（否则轮头会出现一份、折叠区再出现一份）。
            if (injectedCarrierByTurn.has(row.turnKey)) return null
            if (!turnOpenFor(row.turnKey)) return null
            return (
              <ErrorBoundary key={row.key} tag="MessageList.row.sys" compact
                title="这条系统提示显示失败" hint="其余内容不受影响。">
                <SystemInjectedRow msg={row.m} />
              </ErrorBoundary>
            )
          }
          // [2026-11-12 用户裁定「默认不展开 就是收起状态」] 进行中的轮**默认收起**：
          //   收起态会露出「最新 3 段」（见 tailKeepByRowKey），所以不再需要靠展开撑场面。
          //   ⛔ 收起后状态行 + 扫光条仍在（见 Message 的 isRunningTurn 分支），不会变成「看不出还活着」。
          const isRunningTurn = activeTurnKeys.has(row.turnKey)
          const turnOpen = turnOpenFor(row.turnKey)
          // [peer-message 2026-11-22 用户裁定] 跨会话来信卡跟随轮收起态：
          //   · 收起 = 不显示（与折叠区同进退 —— 否则中间思考/工具被折叠，两条来信看起来像连续发送）；
          //   · 展开 = 按真实位置正常显示；
          //   · 执行中的轮：若它落在「最新 3 段」窗口内（keep > 0）照常露出。
          //   ⚠️ hold（审批）卡不在此列：它不在消息流里（PeerHoldCards 常显），且会阻塞整个运转。
          //   ⚠️ 兜底：该轮没有任何折叠入口（如整轮只有一条来信、没有 assistant 行）时必须常显 ——
          //      否则来信被隐藏且无从展开 = 消息静默消失。
          if (isPeerAgentNotification(row.m)
            // [peer-launch] 派单行是轮起点（用户气泡位置），必须常显：
            //   它跟轮收起态隐藏的话，派生会话的首轮在收起时整条消失（用户 2026-11-22 裁定）。
            && !isPeerLaunchRow(row.m)
            && firstIntermediateByTurn.has(row.turnKey)
            && !turnOpen
            && !(isRunningTurn && (tailKeepByRowKey.get(row.key) ?? 0) > 0)) return null
          // [并行工具组] 该轮展开时其 tool_use_summary 已并入工具组父行标题 → 独立摘要行不再重复显示
          // [2026-11-12] 收起态**不**吸附：收起后折叠区仍会露尾部段（含工具组父行），
          //   若同时隐藏摘要行又给组头 title ⇒ 摘要行成了唯一线索却看不见；若都显示 ⇒ 同一段摘要出现两次。
          //   判据与上面的 turnOpen 同源 ⇒ 一条摘要恒只出现一次：展开在组头、收起在独立摘要行。
          if (turnOpen && toolGroupMeta.summaryIdByTurn.get(row.turnKey) === row.m.id) return null
          // 空壳 assistant 段不渲染：否则每段 margin 累加成大段空白。
          //   收起态下该段的工具卡/思考正文/中间旁白整段不可见，只剩外壳；判据全部满足才丢弃，
          //   且只在收起态生效 —— 展开后同一段的工具卡/思考必须照常显示（同一份数据不能删）。
          //   承载消息头 / 「已完成」开关 / 轮次 footer / 已裁剪徽章 / SendUserMessage 正文的行一律保留。
          //
          //   [2026-11-01 用户实测「已完成·20m02s 后一大片空白」] 原判据只认 `content 为空`。
          //   但中间段的正文现在被收进折叠区（正文区不再渲染它）⇒ 该行**视觉上是空的**，
          //   却因 content 非空而不被丢弃 ⇒ 每段留一个 24px 空行，堆成一大片空白。
          //   故判据改为「收起态下该行没有任何可见内容」：正文为空 **或** 该行不是本轮的最终段
          //   （非最终段正文已进折叠区）。其余保留条件不变。
          const hasVisibleBody = (row.m.content ?? '').trim() !== '' && isFinalOfTurnFor(row)
          // [2026-11-12] 收起态要露尾部段的行**不能**被当空壳丢掉 —— 它的内容在折叠区里。
          const keepsTail = (tailKeepByRowKey.get(row.key) ?? 0) > 0
          // [2026-11-12 用户实测「收起后中间一大片空白、最新的没拉上去」]
          //   原判据只在**收起态**（!turnOpen）过滤空壳行；一旦该轮被用户点开过，
          //   逐段的空 `.msg` 全部保留 —— 每段 6px margin 累积成一整屏空白，把最新的
          //   内容推到下面（用户原话「中间只是把工具情况不展示 但是最新的没拉上去」）。
          //   ⇒ 改为**与折叠态无关**的硬判据：该行渲染后必然没有可见内容就直接不渲染。
          //   豁免项 = 承载头 / 状态行落点 / footer / 白正文 / 正文语义工具 / 裁剪徽章。
          const hasIntermediateForRow = cleanReasoning(row.m.reasoning) !== ''
            || (row.m.toolCalls ?? []).some((t) => !isSendUserMessage(t))
          const rendersNothing = row.m.role === 'assistant'
            && !hasVisibleBody
            && !keepsTail
            && !(row.m.toolCalls ?? []).some(isSendUserMessage)
            // 展开态下该行自己的折叠区会有内容 ⇒ 不能删（同一份数据不能因折叠态而丢）
            && !(turnOpen && (hasIntermediateForRow || (row.m.content ?? '').trim() !== ''))
            && !row.m.isApiErrorMessage
            && !row.m.isCompactSummary
            && row.m.subtype == null
            && !firstAssistantRowKeys.has(row.key)
            && !footerByRowKey.has(row.key)
            // [2026-11-12 实测] ⛔ 删掉「firstIntermediate 豁免」：它的用途是保住状态行落点，
            //   而落点已改为 firstAssistantRowKeys（上一行已豁免）。保留它会在**轮键退化成各自 id**
            //   的会话里（压缩后 uid=null）让**每一条空壳都自称 firstIntermediate** ⇒ 全被豁免
            //   ⇒ 29 条 × 6px 空白（用户截图「最新没拉上去」）。
            //   状态行落点行已由 !firstAssistantRowKeys.has 保住，这里无需再豁免。
            // [2026-11-12 实测] ⛔ 不能再要求 content 为空：中间旁白段（非最终段正文）在
            //   收起态**既不在正文区、也不在尾部 3 段里** ⇒ 渲染结果就是空壳，
            //   而它的 content 非空 ⇒ 旧判据放过它 ⇒ 实测一轮 26 条空壳、每条 6px margin
            //   累计 156px，把最新内容推下去（用户原话「最新的没拉上去」）。
            && !(useChatStore.getState().snippedIds[row.m.sessionId] ?? []).includes(row.m.id)
          if (rendersNothing) return null
          const rowNode = (
            <ErrorBoundary key={row.key} tag="MessageList.row.msg" compact
              title="这条消息显示失败" hint="其余内容不受影响。">
              <MemoMessage msg={row.m} onDelete={onDelete} onRunHtml={openHtmlPreview} onOpenRefFile={onOpenRefFile} onOpenKbDoc={onOpenKbDoc} onOpenAttachment={onOpenAttachment}
                onEditResend={onEditResend}
                onEditingChange={handleEditingChange}
                onForkTurn={onForkTurn}
                footer={cronRole?.role === 'body' && cronRange.footerMovedBodyKeys.has(row.key)
                  ? undefined
                  : footerByRowKey.get(row.key)}
                highlighted={row.m.id === highlightedMsgId}
                processExpanded={turnOpen}
                collapsedTailKeep={isRunningTurn ? (tailKeepByRowKey.get(row.key) ?? 0) : 0}
                hiddenSegCount={isRunningTurn ? (hiddenSegCountByTurn.get(row.turnKey) ?? 0) : 0}
                turnHasIntermediate={firstIntermediateByTurn.has(row.turnKey)}
                isFinalOfTurn={isFinalOfTurnFor(row)}
                isRunningTurn={activeTurnKeys.has(row.turnKey)}
                historicalOutcome={row.turnKey === historicalOutcomeTurnKey ? historicalOutcome : undefined}
                liveTurnMs={(() => {
                  // 进行中：now - 该轮起点（每秒随 nowTick 推进）；非进行中返回 null（用静态 turnDurationMs）
                  if (!activeTurnKeys.has(row.turnKey)) return null
                  const s = turnStartByKey.get(row.turnKey)
                  return s == null ? null : Math.max(0, nowTick - s)
                })()}
                // [2026-11-01 方案 3] 进行中的轮也要显示状态行（「正在执行 · 动态时长」）——
                //   原来 `!activeTurnKeys.has(...)` 把运行中排除了，导致进行中看不到任何状态。
                // [2026-11-02 用户实测「扫描蓝条被顶掉」] 状态行落点改为两级优先：
                //   该轮第一条**有中间过程**的 assistant 行 → 没有则回落该轮**第一条** assistant 行。
                //   只认前者会让「首段纯正文」的轮次整轮没有状态行与扫光条。
                showProcessHeader={firstAssistantRowKeys.has(row.key)}
                // [2026-11-20] 本轮的「系统注入行」只挂到状态行落点行（carrier），由它在
                //   「已完成/正在执行」下方渲染；其余行不传，避免同一轮重复渲染。
                systemInjected={injectedCarrierByTurn.get(row.turnKey) === row.key
                  ? systemInjectedByTurn.get(row.turnKey)
                  : undefined}
                turnDurationMs={turnDurationByKey.get(row.turnKey) ?? null}
                turnKey={row.turnKey}
                showHeader={firstAssistantRowKeys.has(row.key)}
                groupTitle={turnOpen ? toolGroupMeta.titleByMsgId.get(row.m.id) : undefined}
                summaryToolName={toolGroupMeta.toolNameByTurn.get(row.turnKey)}
                prose={prose}
                onOpenPeerSession={onOpenPeerSession}
                onToggleProcess={toggleTurnProcess} />
            </ErrorBoundary>
          )
          // [cron-visible] 定时任务区间内的行包进带框容器中段
          return cronRole?.role === 'body'
            ? <div key={row.key} className={`cron-range-body cron-${cronRole.state}`}>{rowNode}</div>
            : rowNode
        }
        if (row.kind === 'err') {
          return (
            <ErrorBoundary key={row.key} tag="MessageList.row.err" compact
              title="这条错误提示显示失败" hint="其余内容不受影响。">
              <ApiErrorCard err={row.err} />
            </ErrorBoundary>
          )
        }
        // [流式性能] 流式块行 → 独立 memo 组件（只订自己块对象）。父级只给稳定 key(sid, blockId)，
        //   content 推进只让目标行重渲；末块行带 'streaming' 尾态 class（同旧逻辑）。
        return (
          <ErrorBoundary key={row.key} tag="MessageList.row.stream" compact
            title="这段回复显示失败" hint="其余内容不受影响，可点「重试」重新渲染。">
            <StreamBlockRow
              sessionId={row.sid}
              blockId={row.blockId}
              isStreamingTail={row.blockId === lastStreamId}
              // [2026-11-18 修] 原为 `!!thinking`，而 `thinking = turnRunning && !hasStream`
              //   ⇒ 有流式块时 hasStream=true ⇒ 恒 false ⇒ 正文整个流式期 `streaming=false`，
              //   每帧跑的是**收口分支**（repair 763 行 + 全量管线），streamingGuards 从没生效过。
              //   语义应为「该轮仍在跑」：优先用宿主权威值（App 传 turnRunning），
              //   其它宿主未传时回落 `!turnEnded`（有块且未 idle ⇒ 仍在跑）。
              turnRunning={turnRunningProp ?? !turnEnded}
              onRunHtml={openHtmlPreview}
              showHeader={firstAssistantRowKeys.has(row.key)}
              // [2026-11-02 修「发送后『正在执行』不显示，刷新才有」]
              //   本轮还没有落库 assistant（刚发消息 / 纯流式阶段）⇒ 由**首条流式块**承载状态行。
              //   一旦 assistant 落库，落点自动切回落库段（见 processHeaderIdByTurn），一轮恒一处。
              showProcessHeader={firstAssistantRowKeys.has(row.key)
                && activeTurnKeys.has(row.turnKey)
                // [2026-11-03] 与末尾占位**互斥**：占位正在承载状态行时（最新一轮还没有
                //   「属于它自己」的 assistant 行），这个块多半是**旧轮的残留**（uid=null 的
                //   tool_call 块，或已被吸附的旧块）⇒ 它不该再画一条，否则一轮两条。
                //   判据直接复用 showPendingPlaceholder，与占位侧同一个真源。
                && !showPendingPlaceholder}
              liveTurnMs={(() => {
                if (!activeTurnKeys.has(row.turnKey)) return null
                const st = turnStartByKey.get(row.turnKey)
                return st == null ? null : Math.max(0, nowTick - st)
              })()}
              // [2026-11-12 用户裁定「默认收起中间轮」] 流式块与落库段**共用同一份**轮级展开态：
              //   一个 Map（processOpenByTurn），点哪一处都是整轮收起/展开 —— 不会出现
              //   「流式块收起、落库段展开」这种半开状态。默认收起，收起态露尾部 3 段
              //   （含流式块自己的思考/正文/工具），所以不会「收起后一片空白」。
              turnKey={row.turnKey}
              processExpanded={turnOpenFor(row.turnKey)}
              collapsedTailKeep={tailKeepByRowKey.get(row.key) ?? 0}
                hiddenSegCount={hiddenSegCountByTurn.get(row.turnKey) ?? 0}
              prose={prose}
              onToggleProcess={toggleTurnProcess}
              onOpenSession={onOpenPeerSession}
            />
          </ErrorBoundary>
        )
      })}
      {/* [cron-visible] 进行中：只有开始条、结束条尚未到达 → 补一条「运行中」尾条，
          让区间在黑盒执行期间也是闭合的（否则容器看起来只有上边框）。 */}
      {cronRange.open && <CronRangeFoot key="cron-range-running" state="running" />}
      {/* [peer-hold] 待确认 / 已拒绝来信 → 对话流内联卡片（数据来自待收件列表接口，非消息表 heldState）。
          「卡住直到选择」：pending 行会一直留在这里，接受后由 store 移除、拒绝后消失；
          行内失败原因随行保留（⛔ 不弹假成功）。*/}
      {peerHeldItems && peerHeldItems.length > 0 && onPeerAccept && onPeerReject ? (
        <PeerHoldCards
          items={peerHeldItems}
          acting={peerHeldActing}
          rowErrors={peerHeldRowErrors}
          onAccept={onPeerAccept}
          onReject={onPeerReject}
          onJump={onOpenPeerSession}
          focusedId={focusedPeerId}
        />
      ) : null}
      {/* 无 flow 锚定的错误（userMessageId/assistantMessageId 均缺失）→ 兜底渲染在末尾 */}
      {(() => { const err = apiErrorMap.get('global'); return err ? <ApiErrorCard key="err-global" err={err} /> : null })()}
      {/* 回到最底部（离底时显示 · 对齐 deepseek-harness ChatView toBottom） */}
      {/* [2026-11-03 用户实测「发送后『正在执行』没渲染，等模型回复后才出现」]
          本占位原先只有一句「思考中…」⇒ 用户看到的是**空白**（没有状态行、没有扫光条），
          直到首个 chunk 到达建了流式块，状态行才有承载位置。
          ⇒ 这里补上「正在执行 · 时长」状态行 + 扫光条（与 Message 里的那套同款、同 class），
          让「发送后立刻」就能看见还在跑。

          ⚠️ [2026-11-03 用户实测「一个下面一个上面，两个正在执行」] **状态行/扫光条必须与本轮
          已有的 assistant 行互斥**：`thinking`（= turnRunning && !hasStream）在「本轮已有落库
          assistant、模型正在憋下一段」时同样成立 —— 此时那道落库行自己会渲染状态行
          （`processHeaderIdByTurn` 命中 ⇒ `isRunningTurn` ⇒ 「正在执行」）。
          占位再画一条 = 同一轮两条（实测 running=2/scan=2、两条时长完全相同）。

          ⇒ 判据用 `latestTurnHasAssistantRow`：**最新那一轮**已有任何 assistant 行
          （落库行或流式块）时，状态行让给那一行 —— 一轮恒一条。
          最新那一轮什么都还没有时（false）才由占位承载。

          ⚠️ [2026-11-03 用户实测「中途发送消息被消费后『正在执行』不立即展示」]
          这里**原来用会话级的 `thinking && streamIds.length === 0`** —— 中途消费时旧轮的块
          还挂在 streams 里 ⇒ `streamIds.length > 0` 且 `thinking=false` ⇒ 整个占位不渲染
          ⇒ 新轮下面一条「正在执行」都没有。现改用 {@link showPendingPlaceholder}（按轮判定）。 */}
      {showPendingPlaceholder && (
        <div className="msg assistant streaming">
          <div className="body">
            {/* 品牌标已移除（2026-11-18 用户裁定） */}
            {/* 状态行：与 Message 里的 `.turn-process-toggle.running` 同款（同 class ⇒ 同观感） */}
            <button
              type="button"
              className="turn-process-toggle running static"
              role="status"
              aria-live="polite"
            >
              <span className="turn-process-status">正在执行</span>
              <span className="wave-dots" aria-hidden="true"><i /><i /><i /></span>
              {placeholderDuration && (
                <span className="turn-process-dur">· {placeholderDuration}</span>
              )}
            </button>
            <div className="exec-scan-line" aria-hidden="true" />
            {/* [2026-11-12 用户裁定] 原 thinking-only 分支的静态「思考中…」整块删除。
                WHY：能走到该分支时本轮必有落库 assistant 行或流式块，而它在 turn 活跃时
                自己会画「正在执行 · 时长」⇒ 这句恒重复且不可点、无内容，用户原话
                「我又没展开 都缩起来了」「不应该有的」。
                ⚠️ 只删这个占位上的静态文字；**可展开的思考块**（Message 的 reasoningBlock /
                StreamBlockRow 的 thinking-wrap，带 toggle + caret + thinking-body）一律保留。 */}
          </div>
        </div>
      )}
      </ErrorBoundary>
    </div>
    </>
    </LocalLinkProvider>
    </PlanApprovalSlot.Provider>
  )
}

// [打字性能] MessageList 包 memo：打字状态（composerText）在 App 里 ⇒ 每敲一键 App 重渲 ⇒
//   此前会连带把本组件整表重跑（groups/flatRows 两个 useMemo + N 行 reconciliation），N 随窗口增长而变大。
//   本组件 props 均为稳定引用（messages 来自 store 选择器；onDelete / onOpenRefFile / onLoadOlder 是
//   useCallback；onNearBottomChange 是 useState setter；其余为标量）⇒ 父级重渲时这里可整体 bail。
//   ⚠️ store 变化仍会重渲本组件（apiErrors / streamIds 是组件内订阅）—— memo 只拦「父级驱动」的重渲。
export const MessageList = memo(MessageListInner)
