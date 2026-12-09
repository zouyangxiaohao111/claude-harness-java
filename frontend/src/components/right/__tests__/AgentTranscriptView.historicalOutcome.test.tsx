// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AgentTranscriptMessage } from '@/api/types'

/**
 * [回放结果语义] 子代理详情必须按**列表里的真实结局**渲染正文状态行。
 *
 * <p>WHY（用户 2026-12-08 报「列表未知，点进去已完成」）：详情复用的 MessageList 没有会话
 * 流式态，轮末状态行原先恒为「已完成」。本用例锁死：statusKind=unknown/incomplete/failed/
 * stopped/completed 时，正文状态行分别显示对应文案，且未知/未收尾绝不出现「已完成」。
 */

const transcriptMock = vi.hoisted(() => vi.fn())
vi.mock('@/api/subagents', () => ({
  subagentApi: { transcript: transcriptMock, list: vi.fn(async () => []) },
}))
vi.mock('@/api/socket', () => ({ onSocketConnect: () => () => { /* 测试不模拟重连 */ } }))

import { AgentTranscriptView } from '@/components/right/AgentTranscriptView'
import { useSubagentStore } from '@/stores/subagentStore'
import { useChatStore } from '@/stores/chatStore'

const SID = 'sess-outcome'
const AGENT_HEX = 'a0123456789abcdef'

function msg(partial: Partial<AgentTranscriptMessage> & { role: AgentTranscriptMessage['role']; content: string }): AgentTranscriptMessage {
  return {
    isApiError: false,
    agentId: AGENT_HEX,
    isSidechain: true,
    uuid: `u-${Math.random().toString(36).slice(2)}`,
    parentUuid: null,
    toolCallId: null,
    ...partial,
  }
}

/** 一轮带中间过程（reasoning + 最终答复）的 transcript。 */
const transcript = () => [
  msg({ role: 'user', content: '请巡检', uuid: 'u-user' }),
  msg({ role: 'assistant', content: '我先看一下', reasoning: '需要先了解现状', uuid: 'u-asst-1' }),
  msg({ role: 'assistant', content: '巡检结束', uuid: 'u-asst-2' }),
]

/** 两轮完整历史：早轮已完成，末轮是宿主结局的落点；末项故意是 tool 结果行（不进对话流）。 */
const twoTurnTranscript = () => [
  msg({ role: 'user', content: '第一轮', uuid: 'u-user-1' }),
  msg({ role: 'assistant', content: '先看现状', reasoning: '第一轮中间过程', uuid: 'u-asst-1' }),
  msg({ role: 'assistant', content: '第一轮结束', uuid: 'u-asst-2' }),
  msg({ role: 'user', content: '第二轮', uuid: 'u-user-2' }),
  msg({ role: 'assistant', content: '继续处理', reasoning: '第二轮中间过程', uuid: 'u-asst-3' }),
  msg({ role: 'assistant', content: '第二轮结束', uuid: 'u-asst-4' }),
  // 末项是工具结果：adapter 不把它单独成条，末轮判定不能只看数组最后一项。
  msg({ role: 'tool', content: 'ok', toolCallId: 'tool-x', uuid: 'u-tool-x' }),
]

/** 无 user 锚的 transcript 片段（sidechain 截段）：轮键只能由 assistant 自身兜底。 */
const noUserAnchorTranscript = () => [
  msg({ role: 'assistant', content: '继续处理', reasoning: '中间过程', uuid: 'u-asst-1' }),
  msg({ role: 'assistant', content: '结束', uuid: 'u-asst-2' }),
]

let host: HTMLDivElement
let root: Root | null = null

async function flush(ms = 0): Promise<void> {
  await act(async () => { await new Promise((r) => setTimeout(r, ms)) })
}

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  localStorage.clear()
  useSubagentStore.setState({ bySession: {}, liveBySession: {} })
  useChatStore.setState({
    messages: {}, streams: {}, streamOrder: {}, streamTicks: {}, snippedIds: {}, apiErrors: {},
    changedFiles: {}, hasMore: {}, liveSeq: {},
  })
  host = document.createElement('div')
  document.body.appendChild(host)
  transcriptMock.mockReset()
  transcriptMock.mockResolvedValue(transcript())
})

afterEach(() => {
  act(() => { root?.unmount() })
  root = null
  host.remove()
})

async function renderView(
  kind: 'running' | 'completed' | 'failed' | 'stopped' | 'incomplete' | 'unknown',
  opts: { active?: boolean; messages?: AgentTranscriptMessage[] } = {},
) {
  if (opts.messages) transcriptMock.mockResolvedValue(opts.messages)
  await act(async () => {
    root = createRoot(host)
    root.render(
      <AgentTranscriptView
        sessionId={SID}
        agentId={AGENT_HEX}
        name="巡检子代理"
        subtitle="子代理"
        active={opts.active}
        statusKind={kind}
        onBack={() => {}}
        showToast={() => {}}
      />,
    )
  })
  await flush(10)
}

const bodyStatus = () => host.querySelector('.turn-process-status')?.textContent ?? ''
const bodyStatuses = () =>
  Array.from(host.querySelectorAll('.turn-process-status')).map((el) => el.textContent ?? '')
/** 详情头部结局徽标（运行中的唯一权威展示）。 */
const headBadge = () => host.querySelector('.td-badge')?.textContent ?? ''

describe('AgentTranscriptView · 正文状态行按真实结局渲染', () => {
  it.each([
    ['unknown', '未知'],
    ['incomplete', '未收尾'],
    ['failed', '失败'],
    ['stopped', '已停止'],
    ['completed', '已完成'],
  ] as const)('statusKind=%s → 正文状态行「%s」', async (kind, label) => {
    await renderView(kind)
    expect(host.querySelector('.turn-process-toggle'), '带中间工具的一轮应出现状态行').not.toBeNull()
    expect(bodyStatus()).toBe(label)
    if (kind === 'unknown' || kind === 'incomplete') {
      expect(host.textContent).not.toContain('已完成')
    }
  })

  it('statusKind=running：头部「运行中」且正文状态行「正在执行」（不再已完成）', async () => {
    await renderView('running', { active: true })
    expect(headBadge()).toBe('运行中')
    expect(bodyStatus()).toBe('正在执行')
    expect(host.textContent).not.toContain('已完成')
  })

  it('running + 无 user 锚且末行为错误卡：正文运行态只能由宿主注入驱动', async () => {
    // WHY 这个边角：回放宿主没有 streams，`activeTurnKeys` 的兜底取「最新 user 提问」或
    //   「最后一条可见行所属轮」。无 user 锚、且末行是错误卡（kind='err'）时两者都落空 ⇒
    //   isRunningTurn 恒假；不显式注入 running，正文就会把最后一个 assistant 轮标成「已完成」，
    //   与头部「运行中」自相矛盾。这是注入的唯一不可替代场景。
    useChatStore.setState({
      apiErrors: { [AGENT_HEX]: [{ assistantMessageId: 'u-asst-1', message: '模拟流错误' }] },
    })
    await renderView('running', { active: true, messages: noUserAnchorTranscript() })
    expect(headBadge()).toBe('运行中')
    expect(bodyStatus()).toBe('正在执行')
    expect(host.textContent).not.toContain('已完成')
  })

  it.each([
    ['failed', '失败'],
    ['incomplete', '未收尾'],
    ['unknown', '未知'],
  ] as const)('多轮 statusKind=%s：只标末轮，早轮保持「已完成」', async (kind, label) => {
    await renderView(kind, { messages: twoTurnTranscript() })
    expect(bodyStatuses()).toEqual(['已完成', label])
    expect(bodyStatuses().filter((t) => t === '已完成')).toHaveLength(1)
  })
})