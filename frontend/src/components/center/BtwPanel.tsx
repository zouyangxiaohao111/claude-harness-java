import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError } from '@/api/rest'
import { sessionApi } from '@/api/sessions'
import type { SideQuestionResponse } from '@/api/types'

export type BtwPanelState = 'input' | 'thinking' | 'answered' | 'error'

export interface BtwPanelProps {
  open: boolean
  sessionId?: string | null
  /** 通过 `/btw <问题>` 打开时可预填问题（面板关闭即清空） */
  initialQuestion?: string
  onClose: () => void
  /** 可注入请求函数（默认 `sessionApi.askBtw`，供单测拦截） */
  askBtw?: (
    sessionId: string,
    question: string,
    opts?: { requestId?: string; signal?: AbortSignal },
  ) => Promise<SideQuestionResponse>
  /** 可注入取消函数（默认 `sessionApi.cancelBtw`，供单测断言） */
  cancelBtw?: (sessionId: string, requestId?: string) => void
}

function createBtwRequestId(): string {
  try {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
      return `btw-${crypto.randomUUID().slice(0, 12)}`
    }
  } catch {
    /* fallback below */
  }
  return `btw-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`
}

function formatBtwError(err: unknown): string {
  if (err instanceof ApiError) {
    return err.userMessage()
  }
  if (err instanceof Error && err.message.trim()) {
    return err.message.trim()
  }
  return '旁问请求失败，请稍后重试'
}

/**
 * 旁问悬浮面板（单次 · 与输入框同宽悬浮在 `.input-box` 正上方 · 关闭即中止并清空）。
 *
 * <p>严格对齐设计稿 `旁问输入框上方设计.html`：
 * <ul>
 *   <li>四态：输入（input）/ 回答中（thinking）/ 已回答（answered）/ 错误（error）；</li>
 *   <li>单次语义：一次一问，不累积多轮线程；「重新问」清空当前问答回输入态；</li>
 *   <li>关闭（× / Esc / 取消并关闭 / 切换会话 / 卸载）= abort fetch + 通知后端 `/btw/cancel` + 清空全部状态，内存不保留；</li>
 *   <li>不改变主输入框样式、发送/停止逻辑。</li>
 * </ul>
 */
export function BtwPanel({
  open,
  sessionId,
  initialQuestion = '',
  onClose,
  askBtw = sessionApi.askBtw,
  cancelBtw = sessionApi.cancelBtw,
}: BtwPanelProps) {
  const [state, setState] = useState<BtwPanelState>('input')
  const [draft, setDraft] = useState('')
  const [pendingQ, setPendingQ] = useState('')
  const [answer, setAnswer] = useState('')
  const [errorMsg, setErrorMsg] = useState('')
  const [copied, setCopied] = useState(false)

  const inputRef = useRef<HTMLTextAreaElement>(null)
  const abortRef = useRef<AbortController | null>(null)
  const activeReqIdRef = useRef<string | null>(null)
  const activeSessionRef = useRef<string | null>(null)
  const copyTimerRef = useRef<number | null>(null)
  const composingRef = useRef(false)
  const prevOpenRef = useRef(false)
  const prevSessionIdRef = useRef<string | null | undefined>(sessionId)

  const abortInFlight = useCallback(() => {
    const reqId = activeReqIdRef.current
    const sid = activeSessionRef.current
    activeReqIdRef.current = null
    activeSessionRef.current = null
    if (abortRef.current) {
      abortRef.current.abort()
      abortRef.current = null
    }
    if (reqId && sid) {
      cancelBtw(sid, reqId)
    }
  }, [cancelBtw])

  const clearAll = useCallback(() => {
    abortInFlight()
    if (copyTimerRef.current != null) {
      window.clearTimeout(copyTimerRef.current)
      copyTimerRef.current = null
    }
    setDraft('')
    setPendingQ('')
    setAnswer('')
    setErrorMsg('')
    setCopied(false)
    setState('input')
  }, [abortInFlight])

  const handleClose = useCallback(() => {
    clearAll()
    onClose()
  }, [clearAll, onClose])

  // 打开瞬间初始化为空面板（或预填 `/btw <问题>`），并自动聚焦输入框；关闭时清空
  useEffect(() => {
    const wasOpen = prevOpenRef.current
    prevOpenRef.current = open
    if (open && !wasOpen) {
      abortInFlight()
      setPendingQ('')
      setAnswer('')
      setErrorMsg('')
      setCopied(false)
      setState('input')
      setDraft(initialQuestion.trim())
      const t = window.setTimeout(() => {
        const el = inputRef.current
        if (el) {
          el.focus()
          el.setSelectionRange(el.value.length, el.value.length)
        }
      }, 20)
      return () => window.clearTimeout(t)
    }
    if (!open && wasOpen) {
      clearAll()
    }
    return undefined
  }, [open, initialQuestion, abortInFlight, clearAll])

  // 切换会话时中止在途请求并关闭清空，防止跨会话串回答
  useEffect(() => {
    const prev = prevSessionIdRef.current
    prevSessionIdRef.current = sessionId
    if (open && prev !== sessionId) {
      handleClose()
    }
  }, [sessionId, open, handleClose])

  // 组件卸载时确保中止在途请求、清理定时器
  useEffect(() => {
    return () => {
      abortInFlight()
      if (copyTimerRef.current != null) {
        window.clearTimeout(copyTimerRef.current)
        copyTimerRef.current = null
      }
    }
  }, [abortInFlight])

  // 面板打开时全局 Esc 优先关闭旁问面板（不穿透到主对话停止/拉回排队）
  useEffect(() => {
    if (!open) return
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault()
        e.stopPropagation()
        handleClose()
      }
    }
    window.addEventListener('keydown', onKeyDown, true)
    return () => window.removeEventListener('keydown', onKeyDown, true)
  }, [open, handleClose])

  const submitQuestion = useCallback(async (rawQuestion: string) => {
    const q = rawQuestion.trim()
    if (!q) return
    if (!sessionId) {
      setPendingQ(q)
      setErrorMsg('请先打开或创建一个会话再使用旁问')
      setState('error')
      return
    }

    abortInFlight()
    const controller = new AbortController()
    const reqId = createBtwRequestId()
    abortRef.current = controller
    activeReqIdRef.current = reqId
    activeSessionRef.current = sessionId

    setPendingQ(q)
    setAnswer('')
    setErrorMsg('')
    setCopied(false)
    setState('thinking')

    try {
      const resp = await askBtw(sessionId, q, { requestId: reqId, signal: controller.signal })
      if (controller.signal.aborted || activeReqIdRef.current !== reqId) return
      activeReqIdRef.current = null
      activeSessionRef.current = null
      abortRef.current = null
      const text = typeof resp?.answer === 'string' ? resp.answer.trim() : ''
      if (!text) {
        setErrorMsg('旁问未收到模型有效回复')
        setState('error')
        return
      }
      setAnswer(text)
      setState('answered')
    } catch (err) {
      if (controller.signal.aborted || activeReqIdRef.current !== reqId) return
      activeReqIdRef.current = null
      activeSessionRef.current = null
      abortRef.current = null
      setErrorMsg(formatBtwError(err))
      setState('error')
    }
  }, [sessionId, abortInFlight, askBtw])

  const handleSend = useCallback(() => {
    void submitQuestion(draft)
  }, [draft, submitQuestion])

  const handleReset = useCallback(() => {
    clearAll()
    window.setTimeout(() => inputRef.current?.focus(), 20)
  }, [clearAll])

  const handleCopy = useCallback(() => {
    if (!answer) return
    navigator.clipboard?.writeText(answer).catch(() => { /* 无剪贴板权限时静默 */ })
    setCopied(true)
    if (copyTimerRef.current != null) window.clearTimeout(copyTimerRef.current)
    copyTimerRef.current = window.setTimeout(() => {
      copyTimerRef.current = null
      setCopied(false)
    }, 1200)
  }, [answer])

  if (!open) return null

  const subText = state === 'input'
    ? '单次 · 关闭即清空 · 不进入主对话历史'
    : state === 'thinking'
      ? '回答中… · 关闭会中止本次旁问'
      : state === 'answered'
        ? (copied ? '已复制 · 关闭即清空' : '已回答 · 关闭即清空')
        : '旁问失败 · 关闭即清空'

  return (
    <div
      className="btw-panel open"
      role="dialog"
      aria-label="旁问"
      data-testid="btw-panel"
      data-state={state}
    >
      <div className="btw-panel-head">
        <span className="ic" aria-hidden="true">
          <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.6" style={{ width: 10, height: 10 }}>
            <path d="M2 3.2h7.2a1 1 0 0 1 1 1v4.2a1 1 0 0 1-1 1H6.2L4 11.6V9.4H2a1 1 0 0 1-1-1V4.2a1 1 0 0 1 1-1Z" />
            <path d="M11.2 1.2h.8a1 1 0 0 1 1 1v3.2" strokeLinecap="round" />
          </svg>
        </span>
        <span className="t">旁问</span>
        <span className="s" data-testid="btw-panel-sub">{subText}</span>
        <button
          type="button"
          className="x"
          title="关闭 (Esc)"
          aria-label="关闭旁问"
          data-testid="btw-close"
          onClick={handleClose}
        >×</button>
      </div>

      {state === 'input' && (
        <div data-testid="btw-state-input">
          <div className="btw-input-wrap">
            <textarea
              ref={inputRef}
              className="btw-input"
              data-testid="btw-input"
              value={draft}
              onChange={(e) => setDraft(e.target.value)}
              onCompositionStart={() => { composingRef.current = true }}
              onCompositionEnd={() => { composingRef.current = false }}
              onKeyDown={(e) => {
                if (e.nativeEvent.isComposing || e.keyCode === 229 || composingRef.current) return
                if (e.key === 'Enter' && !e.shiftKey && !e.altKey && !e.metaKey && !e.ctrlKey) {
                  e.preventDefault()
                  handleSend()
                }
              }}
              placeholder="输入你的旁问…（基于当前对话历史）"
            />
          </div>
          <div className="btw-compose">
            <button
              type="button"
              className="btw-send"
              data-testid="btw-send"
              disabled={!draft.trim()}
              onClick={handleSend}
            >
              <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
                <path d="M2 7h6.2M6.6 3.4L10.2 7l-3.6 3.6" strokeLinecap="round" strokeLinejoin="round" />
                <path d="M11.6 2.2v9.6" strokeLinecap="round" opacity=".55" />
              </svg>
              发送
            </button>
            <span className="hint2">Enter 发送 · Esc 关闭 · 不保留对话</span>
          </div>
        </div>
      )}

      {state === 'thinking' && (
        <div data-testid="btw-state-thinking">
          <div className="btw-q-echo" data-testid="btw-q-echo">
            <span className="ql">你的旁问</span>
            {pendingQ}
          </div>
          <div className="btw-thinking">
            <span className="btw-spinner" aria-hidden="true" />
            <span>回答中…</span>
            <span className="btw-wave-dots" aria-hidden="true"><i /><i /><i /></span>
            <span className="btw-thinking-note">可继续用主对话</span>
          </div>
          <div className="btw-compose">
            <button
              type="button"
              className="btw-mini-btn"
              data-testid="btw-cancel"
              onClick={handleClose}
            >取消并关闭</button>
            <span className="hint2">关闭会中止本次旁问</span>
          </div>
        </div>
      )}

      {state === 'answered' && (
        <div data-testid="btw-state-answered">
          <div className="btw-q-echo" data-testid="btw-q-echo">
            <span className="ql">你的旁问</span>
            {pendingQ}
          </div>
          <div className="btw-answer" data-testid="btw-answer">{answer}</div>
          <div className="btw-answer-foot">
            <button type="button" className="btw-mini-btn" data-testid="btw-copy" onClick={handleCopy}>复制</button>
            <button type="button" className="btw-mini-btn" data-testid="btw-reset" onClick={handleReset}>重新问</button>
            <span className="hint2">关闭即清空，内存不保留</span>
          </div>
        </div>
      )}

      {state === 'error' && (
        <div data-testid="btw-state-error">
          {pendingQ && (
            <div className="btw-q-echo" data-testid="btw-q-echo">
              <span className="ql">你的旁问</span>
              {pendingQ}
            </div>
          )}
          <div className="btw-error" role="alert" data-testid="btw-error">
            <span className="btw-error-title">旁问失败</span>
            <span className="btw-error-msg">{errorMsg}</span>
          </div>
          <div className="btw-answer-foot">
            {pendingQ && (
              <button
                type="button"
                className="btw-mini-btn"
                data-testid="btw-retry"
                onClick={() => { void submitQuestion(pendingQ) }}
              >重试</button>
            )}
            <button type="button" className="btw-mini-btn" data-testid="btw-reset" onClick={handleReset}>重新问</button>
            <button type="button" className="btw-mini-btn" data-testid="btw-error-close" onClick={handleClose}>关闭</button>
            <span className="hint2">关闭即清空，内存不保留</span>
          </div>
        </div>
      )}
    </div>
  )
}
