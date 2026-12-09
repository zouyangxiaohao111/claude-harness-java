// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { MessageList, type HistoricalOutcome } from '../MessageList'
import { useChatStore } from '@/stores/chatStore'
import type { ChatMessageDto, ToolCallDto } from '@/api/types'

/**
 * [回放结果语义] 非实时宿主（子代理 transcript 回放）注入真实结局。
 *
 * <p>WHY：子代理详情没有会话流式态，轮末状态行原先恒为「已完成」，与列表的
 * 「未知 / 未收尾 / 失败 / 已停止」互相矛盾。传 `historicalOutcome` ⇒ 按真实结局渲染；
 * **主聊天不传 ⇒ 文案必须保持旧行为「已完成」**（回归护栏）。
 */

const SID = 'sess-historical-outcome'
const noop = () => {}

function baseMsg(id: string, role: ChatMessageDto['role'], opts: Partial<ChatMessageDto> = {}): ChatMessageDto {
  return {
    id, sessionId: SID, role, author: role === 'user' ? '你' : 'nexus', content: '',
    reasoning: null, toolCalls: null, finishReason: null, inputTokens: null, outputTokens: null,
    reasoningDurationMs: null, time: null, toolCallId: null, assistantMessageId: null,
    userMessageId: null, subtype: null, isMeta: false, isApiErrorMessage: false, apiError: null,
    error: null, errorDetails: null, matchedRule: null,
    ...opts,
  }
}

const tool = (id: string): ToolCallDto => ({ id, name: 'Bash', arguments: '{"cmd":"ls"}', result: 'ok', isError: false })

/** 一轮带中间工具的消息（状态行落点）。 */
function turnMessages(): ChatMessageDto[] {
  return [
    baseMsg('u1', 'user', { content: '开始', userMessageId: 'u1', createdAt: '2026-12-08T10:00:00Z' }),
    baseMsg('a1', 'assistant', {
      reasoning: '先看目录', toolCalls: [tool('t1')], finishReason: 'tool_calls',
      userMessageId: 'u1', createdAt: '2026-12-08T10:01:00Z',
    }),
    baseMsg('a2', 'assistant', {
      content: '完成', finishReason: 'stop', userMessageId: 'u1', createdAt: '2026-12-08T10:02:00Z',
    }),
  ]
}

/**
 * 两轮完整历史：第一轮已完成，第二轮是「末轮」（宿主结局只该标这里）。
 * `trailingToolResult` 让数组最后一项是 tool 结果行（不是 assistant）——锁定
 * 「末轮归属按既有轮次分组/assistant 行定位，不看数组最后一项」。
 */
function twoTurnMessages(opts: { trailingToolResult?: boolean } = {}): ChatMessageDto[] {
  const msgs: ChatMessageDto[] = [
    baseMsg('u1', 'user', { content: '第一轮', userMessageId: 'u1' }),
    baseMsg('a1', 'assistant', {
      reasoning: '先看目录', toolCalls: [tool('t1')], finishReason: 'tool_calls', userMessageId: 'u1',
    }),
    baseMsg('a2', 'assistant', { content: '第一轮完成', finishReason: 'stop', userMessageId: 'u1' }),
    baseMsg('u2', 'user', { content: '第二轮', userMessageId: 'u2' }),
    // 末轮多段 assistant：状态行落在首段，末轮归属不能只看最后一段。
    baseMsg('b1', 'assistant', {
      reasoning: '处理中', toolCalls: [tool('t2')], finishReason: 'tool_calls', userMessageId: 'u2',
    }),
    baseMsg('b2', 'assistant', { content: '第二轮完成', finishReason: 'stop', userMessageId: 'u2' }),
  ]
  if (opts.trailingToolResult) {
    msgs.push(baseMsg('tr2', 'tool', { content: 'ok', toolCallId: 't2', userMessageId: 'u2' }))
  }
  return msgs
}

let container: HTMLDivElement
let root: Root

function renderList(outcome?: HistoricalOutcome, messages: ChatMessageDto[] = turnMessages()) {
  act(() => {
    root.render(
      <MessageList
        sessionId={SID}
        messages={messages}
        onDelete={noop}
        conversationId={null}
        historicalOutcome={outcome}
        onNearBottomChange={noop}
        onLoadOlder={noop}
      />,
    )
  })
}

const statusText = () => container.querySelector('.turn-process-status')?.textContent ?? ''
/** 所有轮的状态行文案（DOM 顺序 = 轮次时间顺序）。 */
const statusTexts = () =>
  Array.from(container.querySelectorAll('.turn-process-status')).map((el) => el.textContent ?? '')

describe('[回放结果语义] historicalOutcome', () => {
  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
    useChatStore.setState({
      messages: {}, streams: {}, streamOrder: {}, streamTicks: {}, snippedIds: {}, apiErrors: {},
      changedFiles: {}, hasMore: {}, liveSeq: {},
    })
  })

  afterEach(() => {
    act(() => { root.unmount() })
    container.remove()
  })

  it('主聊天不传：轮末状态行仍是「已完成」（旧行为零变化）', () => {
    renderList()
    expect(statusText()).toBe('已完成')
  })

  it('unknown / incomplete 绝不显示「已完成」，分别对应真实结局', () => {
    renderList('unknown')
    expect(statusText()).toBe('未知')
    expect(container.textContent).not.toContain('已完成')

    renderList('incomplete')
    expect(statusText()).toBe('未收尾')
    expect(container.textContent).not.toContain('已完成')
  })

  it('failed / stopped / completed 分别对应真实文案', () => {
    renderList('failed')
    expect(statusText()).toBe('失败')

    renderList('stopped')
    expect(statusText()).toBe('已停止')

    renderList('completed')
    expect(statusText()).toBe('已完成')
  })

  it('running：回放宿主显式注入运行态时，正文状态行显示「正在执行」而非「已完成」', () => {
    // 回放宿主没有实时流（thinking 未传）——这正是「列表/头部 运行中，正文却已完成」的场景。
    renderList('running')
    expect(statusText()).toBe('正在执行')
    expect(container.textContent).not.toContain('已完成')
    expect(container.querySelector('.turn-process-toggle.running')).not.toBeNull()
  })

  it('多轮：宿主结局只标最后一个有效 assistant 轮，早前完整轮保持「已完成」', () => {
    renderList('failed', twoTurnMessages())
    expect(statusTexts()).toEqual(['已完成', '失败'])

    renderList('incomplete', twoTurnMessages())
    expect(statusTexts()).toEqual(['已完成', '未收尾'])

    renderList('unknown', twoTurnMessages())
    expect(statusTexts()).toEqual(['已完成', '未知'])
    // 早轮仍应显示已完成（只允许出现一次），末轮必须显示真实结局。
    expect(statusTexts().filter((t) => t === '已完成')).toHaveLength(1)
  })

  it('末轮多段 assistant + 数组末项是 tool 结果：仍按末轮真实结局渲染', () => {
    renderList('failed', twoTurnMessages({ trailingToolResult: true }))
    expect(statusTexts()).toEqual(['已完成', '失败'])
  })

  it('末轮只有用户提问、尚无 assistant：结局不回落到更早的已完成轮', () => {
    // 新一轮刚发出 / 外部 CLI 本轮回放尚未落盘：末轮没有过程头可标，
    // ⛔ 不能把更早那个完整轮染成 failed/unknown（早前完整轮必须保持「已完成」）。
    const msgs = [...turnMessages(), baseMsg('u2', 'user', { content: '新问题', userMessageId: 'u2' })]
    renderList('failed', msgs)
    expect(statusTexts()).toEqual(['已完成'])
    expect(statusTexts()).not.toContain('失败')
  })

  it('多轮 running：只末轮运行中，早前完整轮不染成运行中', () => {
    renderList('running', twoTurnMessages())
    expect(statusTexts()).toEqual(['已完成', '正在执行'])
  })
})