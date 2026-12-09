// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'

/**
 * 运行 Tab 状态一致性（真实 RightPanel 组件交互）。
 *
 * <p>WHY（用户 2026-12-08 报「选全部 → 查看对话 → 返回跳回进行中」）：
 * 点「查看对话」时内容区三目替换成 AgentTranscriptView，RunTab 被卸载；筛选状态若留在
 * RunTab 内部就会重置。本用例锁死：同会话返回后筛选/查看更多保留，切会话才复位且不串。
 */

vi.mock('@/api/subagents', () => ({
  subagentApi: { transcript: vi.fn(async () => []), list: vi.fn(async () => []) },
}))
vi.mock('@/api/socket', () => ({ onSocketConnect: () => () => {} }))
vi.mock('@/api/tasks', () => ({
  tasksApi: { killTask: vi.fn(), list: vi.fn(async () => []), listSnapshot: vi.fn(async () => null), stopAllTasks: vi.fn() },
}))
vi.mock('@/api/workflows', () => ({
  workflowApi: { listRuns: vi.fn(async () => []), killRun: vi.fn(), getRun: vi.fn() },
}))
vi.mock('@/api/projects', () => ({ projectApi: {} }))
vi.mock('@/hooks/useSchedules', () => ({ useSchedules: () => ({ list: [], loading: false }) }))
vi.mock('@/components/modals/SchedulesPanel', () => ({ cronToHuman: () => '' }))
vi.mock('@/components/right/TeamPanel', () => ({ TeamPanel: () => null }))
vi.mock('@/components/right/TodoPanel', () => ({ TodoPanel: () => null }))
vi.mock('@/components/right/AsyncTasksPanel', () => ({
  AsyncTasksPanel: () => null,
  killBackgroundTask: vi.fn(async () => true),
  stopAllBackgroundTasks: vi.fn(async () => true),
}))

import { subagentApi, type SubagentSummary } from '@/api/subagents'
import { RightPanel } from '@/components/right/RightPanel'
import { useSubagentStore } from '@/stores/subagentStore'

const SID = 'sess-run-state'
const OTHER_SID = 'sess-run-state-other'

function historyRows(n: number): SubagentSummary[] {
  return Array.from({ length: n }, (_, i) => ({
    agentId: `h${i}`,
    agentType: 'local_agent',
    description: `历史任务-${i}`,
    status: 'completed',
    createdAt: 2_000 + i,
  }))
}

function baseProps(activeSessionId: string) {
  return {
    activeSessionId,
    mainProject: { name: '项目A', path: '/p' } as Project,
    rightTab: 'run' as const,
    setRightTab: () => {},
    onOpenFileRow: () => {},
    onOpenFile: () => {},
    onQuoteFile: () => {},
    showToast: () => {},
    openSettingsAt: () => {},
    flashingProject: null,
    onRollbackFile: () => {},
    drawer: true,
    drawerOpen: true,
  }
}

let container: HTMLDivElement
let root: Root

async function flush(): Promise<void> {
  await act(async () => { await new Promise((r) => setTimeout(r, 0)) })
}

function renderPanel(activeSessionId = SID, activeTab: 'run' | 'overview' = 'run'): void {
  act(() => {
    root.render(
      <RightPanel
        {...baseProps(activeSessionId)}
        tabs={['run', 'overview']}
        activeTab={activeTab}
      />,
    )
  })
}

const pressedFilter = () =>
  (container.querySelector('.run-filter-btn[aria-pressed="true"]')?.textContent ?? '').replace(/\s+/g, ' ').trim()

const filterButton = (label: string) =>
  Array.from(container.querySelectorAll<HTMLButtonElement>('.run-filter-btn'))
    .find((b) => b.textContent?.includes(label))!

const endedCards = () => container.querySelectorAll('.run-ended-card')

describe('RightPanel · 运行 Tab 状态跨「查看对话」保留', () => {
  beforeEach(async () => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    localStorage.clear()
    useSubagentStore.setState({ bySession: {}, liveBySession: {} })
    vi.mocked(subagentApi.list).mockResolvedValue(historyRows(7))
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => root.unmount())
    container.remove()
  })

  it('同一会话：选「全部」→ 查看更多 → 查看对话 → 返回仍是「全部」且展开保留', async () => {
    renderPanel()
    await flush()

    // 默认进行中；空闲时仍露出最近结束（默认 5 条）
    expect(pressedFilter()).toContain('进行中')
    expect(endedCards()).toHaveLength(5)

    act(() => filterButton('全部').click())
    expect(pressedFilter()).toContain('全部')

    act(() => (container.querySelector('.run-ended-more') as HTMLButtonElement).click())
    expect(endedCards()).toHaveLength(7)

    // 查看对话 → RunTab 被三目替换卸载
    act(() => (container.querySelector('.run-ended-card .run-ended-action') as HTMLButtonElement).click())
    expect(container.querySelector('.agent-transcript'), '应切到子代理详情').not.toBeNull()
    expect(container.querySelector('.run-tab'), 'RunTab 被卸载').toBeNull()

    // 返回：选中筛选与查看更多展开都必须保留
    act(() => (container.querySelector('.atv-back') as HTMLButtonElement).click())
    expect(container.querySelector('.run-tab')).not.toBeNull()
    expect(pressedFilter(), '返回后仍是全部').toContain('全部')
    expect(endedCards(), '查看更多展开态保留').toHaveLength(7)
  })

  it('同一会话：切到其它 tab 再回运行，筛选与查看更多仍保留', async () => {
    renderPanel(SID, 'run')
    await flush()
    act(() => filterButton('全部').click())
    act(() => (container.querySelector('.run-ended-more') as HTMLButtonElement).click())
    expect(endedCards()).toHaveLength(7)

    renderPanel(SID, 'overview')
    expect(container.querySelector('.run-tab'), '切到概览时 RunTab 卸载').toBeNull()

    renderPanel(SID, 'run')
    await flush()
    expect(pressedFilter(), '切 tab 回来仍是全部').toContain('全部')
    expect(endedCards(), '查看更多展开态保留').toHaveLength(7)
  })

  it('切会话：筛选回进行中、查看更多收起，旧会话状态不串', async () => {
    renderPanel()
    await flush()
    act(() => filterButton('全部').click())
    act(() => (container.querySelector('.run-ended-more') as HTMLButtonElement).click())
    expect(endedCards()).toHaveLength(7)

    renderPanel(OTHER_SID)
    await flush()

    expect(pressedFilter(), '切会话复位为进行中').toContain('进行中')
    expect(endedCards(), '查看更多收起回默认 5 条').toHaveLength(5)
  })
})