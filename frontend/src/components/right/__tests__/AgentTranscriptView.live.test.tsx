// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AgentTranscriptMessage } from '@/api/types'
import { ApiError } from '@/api/rest'
import { useSubagentStore } from '@/stores/subagentStore'

/**
 * 右栏子代理视图 · 运行中的**实时内容**（正文 / 思考 / 工具）。
 *
 * <h2>WHY（规则九 · 意图而非行为）</h2>
 * <p>外部 CLI 子代理的 transcript 只在<b>本轮结束时</b>整批落盘 ⇒ 运行中 REST 一直 404，
 * 旧视图在子代理跑完之前永远是「加载中…」。后端新增 {@code subagent_stream}（写
 * {@code subagentStore.liveBySession}）后，视图必须把实时内容渲染出来；一旦结束就以 transcript
 * 为准（实时缓冲不得再渲染，否则同一段内容出现两遍）。
 *
 * <h2>RED（改坏哪条红）</h2>
 * <ul>
 *   <li>视图不读 liveBySession ⇒ 用例 1 红（运行中只有「加载中…」，看不到正文/工具）；</li>
 *   <li>渲染条件仍以 {@code msgs === null} 为门槛 ⇒ 用例 1 红（transcript 404 时 live 被「加载中」挡住）；</li>
 *   <li>结束后仍渲染 live ⇒ 用例 2 红（与 transcript 重复）。</li>
 * </ul>
 */

const transcriptMock = vi.hoisted(() => vi.fn())
vi.mock('@/api/subagents', () => ({
  subagentApi: { transcript: transcriptMock, list: vi.fn(async () => []) },
}))
vi.mock('@/api/socket', () => ({
  onSocketConnect: () => () => { /* 测试里不模拟重连 */ },
}))

import { AgentTranscriptView } from '@/components/right/AgentTranscriptView'

const SID = 'sess-live'
const AGENT = 'a0123456789abcdef'

function msg(partial: Partial<AgentTranscriptMessage> & { role: AgentTranscriptMessage['role']; content: string }): AgentTranscriptMessage {
  return {
    isApiError: false,
    agentId: AGENT,
    isSidechain: true,
    uuid: `u-${Math.random().toString(36).slice(2)}`,
    parentUuid: null,
    toolCallId: null,
    ...partial,
  }
}

/** 最小 STOMP client（本用例不依赖实时 topic，只满足组件签名） */
function fakeClient() {
  return { connected: true, subscribe: () => ({ unsubscribe: () => {} }) }
}

async function flush(ms = 0): Promise<void> {
  await act(async () => { await new Promise((r) => setTimeout(r, ms)) })
}

let host: HTMLDivElement
let root: Root | null = null

beforeEach(() => {
  host = document.createElement('div')
  document.body.appendChild(host)
  transcriptMock.mockReset()
  localStorage.clear()
  useSubagentStore.setState({ sessionId: null, bySession: {}, liveBySession: {} })
})

afterEach(() => {
  act(() => { root?.unmount() })
  root = null
  host.remove()
})

function render(active: boolean, statusKind?: 'running' | 'completed') {
  const client = fakeClient()
  return act(async () => {
    root = createRoot(host)
    root.render(
      <AgentTranscriptView
        sessionId={SID}
        agentId={AGENT}
        name="外部 CLI 子代理"
        active={active}
        statusKind={statusKind}
        onBack={() => {}}
        showToast={() => {}}
        clientRef={{ current: client as never }}
      />,
    )
  })
}

describe('AgentTranscriptView · 运行中实时内容', () => {
  it('transcript 还没落盘（404）也能看到实时正文与工具卡 —— 不被「加载中」挡住', async () => {
    transcriptMock.mockRejectedValue(new ApiError('没有执行记录', { status: 404 }))
    const st = useSubagentStore.getState()
    st.appendLive(SID, AGENT, 'text', '正在分析仓库结构')
    st.appendLive(SID, AGENT, 'reasoning', '先看目录')
    st.appendLive(SID, AGENT, 'tool', '{"command":"ls"}', 'Bash')

    await render(true, 'running')
    await flush(20)

    expect(host.textContent).toContain('正在分析仓库结构')
    expect(host.textContent).toContain('Bash')
    expect(host.textContent).not.toContain('加载中')
  })

  it('运行中工具结果实时显示（复用主对话 ToolCard 的 OUT 区，按 toolCallId 挂回）', async () => {
    transcriptMock.mockRejectedValue(new ApiError('没有执行记录', { status: 404 }))
    const st = useSubagentStore.getState()
    st.appendLive(SID, AGENT, 'tool', '{"command":"ls"}', 'Bash', 't-1')
    st.appendLive(SID, AGENT, 'tool_result', 'a.txt\nb.txt', null, 't-1', false)

    await render(true, 'running')
    await flush(20)
    // 工具卡默认收起（与主对话一致）；点开 head 后 OUT 区应显示实时结果
    const head = host.querySelector('button.head') as HTMLButtonElement | null
    expect(head).not.toBeNull()
    act(() => { head!.click() })
    await flush(10)

    expect(host.textContent).toContain('a.txt')
  })

  it('结束后以 transcript 为准：实时缓冲不再渲染（同一段内容不重复）', async () => {
    transcriptMock.mockResolvedValue([
      msg({ role: 'user', content: '请统计仓库里的 TODO', uuid: 'u-user' }),
      msg({ role: 'assistant', content: '最终结论：3 处 TODO', uuid: 'u-final' }),
    ])
    useSubagentStore.getState().appendLive(SID, AGENT, 'text', '实时中间过程')

    await render(false, 'completed')
    await flush(10)

    expect(host.textContent).toContain('最终结论：3 处 TODO')
    expect(host.textContent).not.toContain('实时中间过程')
  })
})