// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Schedule, WorkflowRunDto } from '@/api/types'
import type { BackgroundTaskDto } from '@/api/tasks'
import type { SubagentSummary } from '@/api/subagents'
import type { SubagentIdentity } from '@/stores/subagentStore'
import { RunTab } from '@/components/right/RunTab'
import { buildRunRows, type RunTaskRow } from '@/components/right/runTaskModel'

function live(over: Partial<SubagentIdentity> = {}): SubagentIdentity {
  return {
    name: 'alice',
    color: '#000',
    taskType: 'local_agent',
    taskId: 'r1',
    status: 'running',
    activities: [{ type: 'start', text: 'start', ts: 1_000 }],
    ...over,
  }
}

function history(over: Partial<SubagentSummary> = {}): SubagentSummary {
  return {
    agentId: 'h1',
    agentType: 'local_agent',
    description: 'done-sub',
    status: 'completed',
    createdAt: 2_000,
    ...over,
  }
}

function asyncTask(over: Partial<BackgroundTaskDto> = {}): BackgroundTaskDto {
  return {
    id: 'b1',
    type: 'local_bash',
    status: 'running',
    description: 'npm run build',
    startTime: 1_000,
    isBackgrounded: true,
    ...over,
  }
}

function workflowRun(over: Partial<WorkflowRunDto> = {}): WorkflowRunDto {
  return {
    runId: 'w1',
    workflowName: '巡检编排',
    status: 'running',
    phases: [],
    declaredPhases: ['采集', '分析'],
    currentPhase: '采集',
    agents: [],
    agentCount: 1,
    startedAt: 1_000,
    updatedAt: 3_000,
    ...over,
  }
}

function schedule(over: Partial<Schedule> = {}): Schedule {
  return {
    id: 's1',
    name: '每日巡检',
    kind: 'cron',
    cron: '0 9 * * *',
    intervalSeconds: null,
    runAt: null,
    command: '/check',
    description: '每日九点',
    lastRunAt: '2026-12-07 09:00',
    lastRunStatus: 'ok',
    ...over,
  }
}

function rowsFrom(input: Parameters<typeof buildRunRows>[0], now = 10_000): RunTaskRow[] {
  return buildRunRows(input, now)
}

function mixedRows(): RunTaskRow[] {
  return rowsFrom({
    liveSubagents: [live()],
    historySubagents: [history()],
    workflowRuns: [workflowRun({ runId: 'w2', workflowName: '归档编排', status: 'completed', currentPhase: undefined, startedAt: 3_000 })],
    asyncTasks: [asyncTask({ id: 'b2', description: '等待中的任务', status: 'pending', startTime: 5_000 })],
  })
}

function click(el: Element | null): void {
  expect(el, '待点击元素必须存在').not.toBeNull()
  el!.dispatchEvent(new MouseEvent('click', { bubbles: true }))
}

function filterButton(label: string): Element {
  const button = Array.from(container.querySelectorAll('.run-filter-btn')).find((b) => b.textContent?.includes(label))
  expect(button, `筛选按钮 ${label} 必须存在`).toBeTruthy()
  return button!
}

function normalizedText(el: Element | null | undefined): string {
  return (el?.textContent ?? '').replace(/\s+/g, ' ').trim()
}

let container: HTMLDivElement
let root: Root

describe('RunTab · 友好版运行列表', () => {
  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => { root.unmount() })
    container.remove()
  })

  function render(props: Partial<Parameters<typeof RunTab>[0]> = {}): void {
    act(() => {
      root.render(
        <RunTab
          rows={rowsFrom({ liveSubagents: [live()], historySubagents: [], workflowRuns: [], asyncTasks: [] })}
          schedules={[]}
          schedulesLoading={false}
          onViewSubagent={() => {}}
          onToggleWorkflowDetail={() => {}}
          onViewAsyncDetail={() => {}}
          onStopSubagent={() => {}}
          onStopWorkflow={() => {}}
          onStopAsync={() => {}}
          onStopAllAsync={() => {}}
          onViewSchedule={() => {}}
          onAddSchedule={() => {}}
          {...props}
        />,
      )
    })
  }

  it('页头为“运行”+真实计数；筛选顺序 进行中/全部/已结束，初始进行中；首卡视觉突出但不声明当前专注', () => {
    render()
    expect(normalizedText(container.querySelector('.run-tab-heading'))).toBe('运行')
    expect(normalizedText(container.querySelector('.run-tab-counts'))).toBe('1 进行中0 已结束')

    const filters = Array.from(container.querySelectorAll('.run-filter-btn'))
    expect(filters.map((b) => normalizedText(b))).toEqual(['进行中 1', '全部 1', '已结束 0'])
    expect(filters.map((b) => b.getAttribute('aria-pressed'))).toEqual(['true', 'false', 'false'])

    const cards = Array.from(container.querySelectorAll('.run-card'))
    expect(cards).toHaveLength(1)
    expect(cards[0].className).toContain('focus')
    expect(normalizedText(cards[0])).toContain('alice')
    expect(normalizedText(cards[0])).toContain('已运行 9 秒')
    expect(container.textContent).not.toContain('当前专注')
    expect(container.textContent).not.toContain('%')
  })

  it('混合类型与 pending：进行中筛选同时展示 running 与等待执行，pending 不转圈、类型标签保留', () => {
    render({ rows: mixedRows() })

    expect(normalizedText(container.querySelector('.run-tab-counts'))).toBe('2 进行中2 已结束')
    const cards = Array.from(container.querySelectorAll('.run-card'))
    expect(cards).toHaveLength(2)
    expect(cards.map((c) => c.className.includes('focus'))).toEqual([true, false])
    expect(normalizedText(cards[1])).toContain('等待中的任务')
    expect(normalizedText(cards[1])).toContain('等待执行')
    expect(normalizedText(cards[1])).toContain('后台命令 · Bash')
    expect(cards[1].querySelector('.run-spinner'), 'pending 不是 running，不应有运行中转圈').toBeNull()
    expect(normalizedText(container.querySelector('.run-also-head'))).toBe('同时进行')
    expect(container.querySelector('.run-ended-block'), '进行中筛选且活跃非空时隐藏结束清单').toBeNull()
  })

  it('全部筛选展示活跃+结束；已结束筛选只留结束清单，且计数同步', () => {
    render({ rows: mixedRows() })

    act(() => click(filterButton('全部')))
    expect(container.querySelectorAll('.run-card')).toHaveLength(2)
    expect(container.querySelectorAll('.run-ended-card')).toHaveLength(2)
    expect(normalizedText(container.querySelector('.run-ended-block'))).toContain('归档编排')
    expect(normalizedText(container.querySelector('.run-ended-block'))).toContain('done-sub')

    act(() => click(filterButton('已结束')))
    expect(container.querySelector('.run-active-block')).toBeNull()
    expect(container.querySelectorAll('.run-card')).toHaveLength(0)
    expect(container.querySelectorAll('.run-ended-card')).toHaveLength(2)
    expect(normalizedText(container.querySelector('.run-tab-counts'))).toBe('2 进行中2 已结束')
  })

  it('空闲时（进行中筛选无活跃）仍展示最近结束，避免大空白', () => {
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: [history({ agentId: 'h9', description: '历史任务' })],
      workflowRuns: [],
      asyncTasks: [],
    })
    render({ rows })

    expect(container.querySelector('.run-filter-btn[aria-pressed="true"]')).toHaveProperty('textContent', '进行中 0')
    expect(normalizedText(container.querySelector('.run-empty-active'))).toContain('现在没有正在运行的任务')
    expect(normalizedText(container.querySelector('.run-empty-active'))).toContain('最近结束的 1 条已保留在下方')
    expect(container.querySelectorAll('.run-ended-card')).toHaveLength(1)
    expect(container.textContent).toContain('历史任务')
  })

  it('最近结束为单一全局清单：默认 5 条 + 单个查看更多/收起，不按来源分区', () => {
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: [
        history({ agentId: 'h1', description: '历史-1', createdAt: 2_000 }),
        history({ agentId: 'h2', description: '历史-2', createdAt: 3_000 }),
      ],
      workflowRuns: [
        workflowRun({ runId: 'w1', workflowName: '编排-1', status: 'completed', startedAt: 4_000 }),
        workflowRun({ runId: 'w2', workflowName: '编排-2', status: 'completed', startedAt: 5_000 }),
      ],
      asyncTasks: [
        asyncTask({ id: 'b1', description: '异步-1', status: 'completed', startTime: 6_000, endTime: 7_000 }),
        asyncTask({ id: 'b2', description: '异步-2', status: 'failed', startTime: 7_000, endTime: 8_000 }),
      ],
    })
    render({ rows })

    expect(container.querySelectorAll('.run-ended-card')).toHaveLength(5)
    const more = container.querySelector('.run-ended-more')
    expect(normalizedText(more)).toBe('查看更多（还有 1 条）')
    expect(container.querySelectorAll('.run-ended-block')).toHaveLength(1)

    act(() => click(more))
    expect(container.querySelectorAll('.run-ended-card')).toHaveLength(6)
    expect(normalizedText(container.querySelector('.run-ended-more'))).toBe('收起')

    act(() => click(container.querySelector('.run-ended-more')))
    expect(container.querySelectorAll('.run-ended-card')).toHaveLength(5)
  })

  it('保留真实回调 payload：子代理对话、Workflow 详情/停止、异步详情/停止', () => {
    const rows = rowsFrom({
      liveSubagents: [live()],
      historySubagents: [],
      workflowRuns: [workflowRun()],
      asyncTasks: [asyncTask()],
    })
    const onViewSubagent = vi.fn()
    const onStopSubagent = vi.fn()
    const onToggleWorkflowDetail = vi.fn()
    const onStopWorkflow = vi.fn()
    const onViewAsyncDetail = vi.fn()
    const onStopAsync = vi.fn()
    render({ rows, onViewSubagent, onStopSubagent, onToggleWorkflowDetail, onStopWorkflow, onViewAsyncDetail, onStopAsync })

    const cards = Array.from(container.querySelectorAll('.run-card'))
    const subagentCard = cards.find((c) => normalizedText(c).includes('alice'))!
    const workflowCard = cards.find((c) => normalizedText(c).includes('巡检编排'))!
    const asyncCard = cards.find((c) => normalizedText(c).includes('npm run build'))!

    act(() => click(subagentCard.querySelector('.run-action-conversation')))
    expect(onViewSubagent).toHaveBeenCalledTimes(1)
    expect(onViewSubagent.mock.calls[0][0].liveSubagent.taskId).toBe('r1')
    act(() => click(subagentCard.querySelector('.run-action-stop')))
    expect(onStopSubagent).toHaveBeenCalledTimes(1)
    expect(onStopSubagent.mock.calls[0][0].liveSubagent.taskId).toBe('r1')

    act(() => click(workflowCard.querySelector('.run-action-detail')))
    expect(onToggleWorkflowDetail).toHaveBeenCalledWith('w1')
    act(() => click(workflowCard.querySelector('.run-action-stop')))
    expect(onStopWorkflow).toHaveBeenCalledWith('w1')

    act(() => click(asyncCard.querySelector('.run-action-detail')))
    expect(onViewAsyncDetail).toHaveBeenCalledWith('b1')
    act(() => click(asyncCard.querySelector('.run-action-stop')))
    expect(onStopAsync).toHaveBeenCalledWith('b1')
  })

  it('结束清单里的 Workflow 可原位展开既有 WorkflowExpanded，不新造详情弹层', () => {
    const completed = workflowRun({
      runId: 'w9',
      workflowName: '已完成编排',
      status: 'completed',
      currentPhase: undefined,
      phases: [{ title: '采集阶段', status: 'done' }],
      agents: [{ id: 1, label: '数据 agent', phase: '采集', status: 'done', toolCount: 6, tokenCount: 1_200 }],
      returnValue: { written: 18 },
      startedAt: 1_000,
      updatedAt: 5_000,
    })
    const rows = rowsFrom({ liveSubagents: [], historySubagents: [], workflowRuns: [completed], asyncTasks: [] })
    const onToggleWorkflowDetail = vi.fn()
    render({ rows, onToggleWorkflowDetail })

    const detailButton = container.querySelector('.run-ended-card .run-ended-action')
    expect(normalizedText(detailButton)).toBe('详情')
    act(() => click(detailButton))
    expect(onToggleWorkflowDetail).toHaveBeenCalledWith('w9')

    render({
      rows,
      expandedWorkflowId: 'w9',
      workflowDetail: completed,
      onToggleWorkflowDetail,
    })
    const detail = container.querySelector('.run-ended-card .run-workflow-detail')
    expect(detail, '结束 Workflow 应原位展开').not.toBeNull()
    expect(normalizedText(detail)).toContain('采集阶段')
    expect(normalizedText(detail)).toContain('数据 agent')
    expect(normalizedText(detail)).toContain('返回')
    expect(container.querySelector('dialog'), '不得新造详情弹层').toBeNull()
  })

  it('结束清单保留子代理查看对话与异步详情回调', () => {
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: [history({ agentId: 'h9', description: '历史任务' })],
      workflowRuns: [],
      asyncTasks: [asyncTask({ id: 'b9', description: '结束异步', status: 'completed', startTime: 1_000, endTime: 2_000 })],
    })
    const onViewSubagent = vi.fn()
    const onViewAsyncDetail = vi.fn()
    render({ rows, onViewSubagent, onViewAsyncDetail })

    const rowsEl = Array.from(container.querySelectorAll('.run-ended-card'))
    const subRow = rowsEl.find((r) => normalizedText(r).includes('历史任务'))!
    const asyncRow = rowsEl.find((r) => normalizedText(r).includes('结束异步'))!
    act(() => click(subRow.querySelector('.run-ended-action')))
    expect(onViewSubagent).toHaveBeenCalledTimes(1)
    expect(onViewSubagent.mock.calls[0][0].historySubagent.agentId).toBe('h9')
    act(() => click(asyncRow.querySelector('.run-ended-action')))
    expect(onViewAsyncDetail).toHaveBeenCalledWith('b9')
  })

  it('定时计划原生 details 默认折叠；只展示真实 cadence/上次运行；添加与详情回调保留；不计活跃', () => {
    const onViewSchedule = vi.fn()
    const onAddSchedule = vi.fn()
    render({
      rows: [],
      schedules: [schedule()],
      onViewSchedule,
      onAddSchedule,
    })

    const details = container.querySelector('details.run-schedule')
    expect(details).not.toBeNull()
    expect(details!.hasAttribute('open'), '默认折叠').toBe(false)
    expect(normalizedText(details!.querySelector('.run-schedule-summary'))).toContain('定时计划')
    expect(normalizedText(details!.querySelector('.run-schedule-summary'))).toContain('不计入运行任务')
    expect(normalizedText(details!.querySelector('.run-schedule-count'))).toBe('1')
    expect(normalizedText(details!.querySelector('.run-schedule-body'))).toContain('Cron 0 9 * * *')
    expect(normalizedText(details!.querySelector('.run-schedule-body'))).toContain('上次 2026-12-07 09:00')
    expect(normalizedText(details!.querySelector('.run-schedule-row .run-type-chip'))).toBe('定时计划')
    expect(details!.querySelectorAll('.run-schedule-row .run-type-chip')).toHaveLength(1)
    expect(container.textContent).not.toContain('下次 09:00')

    expect(normalizedText(container.querySelector('.run-tab-counts'))).toBe('0 进行中0 已结束')
    const filters = Array.from(container.querySelectorAll('.run-filter-btn'))
    expect(filters.map((b) => normalizedText(b))).toEqual(['进行中 0', '全部 0', '已结束 0'])

    act(() => { (details as HTMLDetailsElement).open = true })
    expect(details!.hasAttribute('open'), '原生 details 可展开').toBe(true)

    act(() => click(container.querySelector('.run-schedule-add')))
    expect(onAddSchedule).toHaveBeenCalledTimes(1)
    act(() => click(container.querySelector('.run-schedule-row .run-ended-action')))
    expect(onViewSchedule).toHaveBeenCalledWith(expect.objectContaining({ id: 's1' }))
  })

  it('全部停止按钮只在有异步活跃时出现，并保持原确认文案', () => {
    const onStopAllAsync = vi.fn()
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)
    try {
      render({ rows: rowsFrom({ liveSubagents: [live()], historySubagents: [], workflowRuns: [], asyncTasks: [] }), onStopAllAsync })
      expect(container.querySelector('.run-stop-all')).toBeNull()

      render({
        rows: rowsFrom({ liveSubagents: [], historySubagents: [], workflowRuns: [], asyncTasks: [asyncTask()] }),
        onStopAllAsync,
      })
      act(() => click(container.querySelector('.run-stop-all')))
      expect(confirmSpy).toHaveBeenCalledWith('停止当前会话全部异步任务？')
      expect(onStopAllAsync).toHaveBeenCalledTimes(1)
    } finally {
      confirmSpy.mockRestore()
    }
  })

  it('活跃首卡与其他活跃卡都显示类型标签，状态标签独立', () => {
    const rows = rowsFrom({
      liveSubagents: [live({ taskId: 'r1', name: '巡检子代理' })],
      historySubagents: [],
      workflowRuns: [workflowRun({ runId: 'w1', workflowName: '巡检编排', status: 'running' })],
      asyncTasks: [
        asyncTask({ id: 'b1', type: 'local_bash', description: 'npm run build', status: 'running' }),
        asyncTask({ id: 'b2', type: 'local_agent', description: '独立异步子代理', status: 'pending', startTime: 5_000 }),
      ],
    })
    render({ rows })

    const cards = Array.from(container.querySelectorAll('.run-card'))
    expect(cards).toHaveLength(4)
    const cardOf = (title: string) => cards.find((c) => normalizedText(c).includes(title))!
    const typeOf = (title: string) => normalizedText(cardOf(title).querySelector('.run-type-chip'))

    expect(cards.filter((c) => c.className.includes('focus'))).toHaveLength(1)
    expect(typeOf('巡检子代理')).toBe('子代理 · Agent')
    expect(typeOf('巡检编排')).toBe('工作流 · Workflow')
    expect(typeOf('npm run build')).toBe('后台命令 · Bash')
    expect(typeOf('独立异步子代理')).toBe('子代理 · Agent')

    // 类型与状态是两枚独立胶囊：改类型标签不影响状态文案
    expect(normalizedText(cardOf('npm run build').querySelector('.run-status'))).toBe('运行中')
    expect(normalizedText(cardOf('独立异步子代理').querySelector('.run-status'))).toBe('等待执行')
    expect(normalizedText(cardOf('巡检子代理').querySelector('.run-status'))).toBe('运行中')
  })

  it('结束行同样显示类型；unknown type 回落后台任务，不按描述猜 Bash/Agent', () => {
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: [history({ agentId: 'h1', description: '历史子代理' })],
      workflowRuns: [workflowRun({ runId: 'w1', workflowName: '已完成编排', status: 'completed', startedAt: 2_000, updatedAt: 3_000 })],
      asyncTasks: [
        asyncTask({ id: 'b1', type: 'local_bash', description: '构建任务', status: 'completed', startTime: 1_000, endTime: 2_000 }),
        asyncTask({ id: 'b2', type: 'mystery_type', description: 'npm run build', status: 'failed', startTime: 1_000, endTime: 2_000 }),
        asyncTask({ id: 'b3', type: 'local_agent', description: '异步子代理任务', status: 'completed', startTime: 1_000, endTime: 2_000 }),
      ],
    })
    render({ rows })
    act(() => click(filterButton('已结束')))

    const ended = Array.from(container.querySelectorAll('.run-ended-card'))
    expect(ended).toHaveLength(5)
    const rowOf = (title: string) => ended.find((r) => normalizedText(r).includes(title))!
    const typeOf = (title: string) => normalizedText(rowOf(title).querySelector('.run-type-chip'))

    expect(typeOf('历史子代理')).toBe('子代理 · Agent')
    expect(typeOf('已完成编排')).toBe('工作流 · Workflow')
    expect(typeOf('构建任务')).toBe('后台命令 · Bash')
    expect(typeOf('异步子代理任务')).toBe('子代理 · Agent')
    expect(typeOf('npm run build')).toBe('后台任务')
    expect(typeOf('npm run build')).not.toContain('Bash')
    expect(typeOf('npm run build')).not.toContain('Agent')
    // 状态仍在独立胶囊
    expect(normalizedText(rowOf('npm run build').querySelector('.run-status'))).toBe('失败')
  })

  it('结束项为独立玻璃卡：每条 .run-ended-card 自成一卡，外层不再是分隔行；失败态仍是卡', () => {
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: [history({ agentId: 'h1', description: '历史卡-1' })],
      workflowRuns: [workflowRun({ runId: 'w1', workflowName: '完成编排卡', status: 'completed', startedAt: 2_000, updatedAt: 3_000 })],
      asyncTasks: [asyncTask({ id: 'b1', description: '失败命令卡', status: 'failed', startTime: 1_000, endTime: 2_000 })],
    })
    render({ rows })
    act(() => click(filterButton('已结束')))

    const list = container.querySelector('.run-ended-list')
    expect(list, '结束清单必须存在').not.toBeNull()
    const directChildren = Array.from(list!.children)
    expect(directChildren, '三条结束项各自成为一个直接子卡').toHaveLength(3)
    expect(
      directChildren.every((el) => el.classList.contains('run-ended-card')),
      '每个结束项都必须带 run-ended-card（独立卡）',
    ).toBe(true)
    expect(container.querySelector('.run-ended-row'), '旧的共享分隔行结构必须移除').toBeNull()

    const failedCard = directChildren.find((el) => normalizedText(el).includes('失败命令卡'))!
    expect(failedCard.classList.contains('run-ended-card')).toBe(true)
    expect(failedCard.classList.contains('failed')).toBe(true)
    expect(failedCard.querySelector('.run-ended-title')).not.toBeNull()
    // 真实耗时展示：failed 卡 start 1000 → end 2000
    expect(normalizedText(failedCard.querySelector('.run-ended-dur'))).toContain('耗时')
  })

  it('长标题保留全文：title 属性与文本都是完整 description，clamp 只做视觉截断', () => {
    const longTitle = `超长任务标题用于验证两行截断不会丢字：${'很长的描述内容，'.repeat(8)}结尾完整保留`
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: [history({ agentId: 'h1', description: longTitle })],
      workflowRuns: [],
      asyncTasks: [],
    })
    render({ rows })
    act(() => click(filterButton('已结束')))

    const titleEl = container.querySelector('.run-ended-card .run-ended-title')
    expect(titleEl, '结束卡标题必须存在').not.toBeNull()
    expect(titleEl!.textContent).toBe(longTitle)
    expect(titleEl!.getAttribute('title')).toBe(longTitle)
  })

  it('受控筛选：filter/showAllEnded 由父级决定，点击只回调；未传时保持内部默认', () => {
    const onFilterChange = vi.fn()
    const onShowAllEndedChange = vi.fn()
    const rows = rowsFrom({
      liveSubagents: [],
      historySubagents: Array.from({ length: 7 }, (_, i) =>
        history({ agentId: `h${i}`, description: `历史-${i}`, createdAt: 2_000 + i })),
      workflowRuns: [],
      asyncTasks: [],
    })
    render({ rows, filter: 'all', onFilterChange, showAllEnded: true, onShowAllEndedChange })

    expect(filterButton('全部').getAttribute('aria-pressed')).toBe('true')
    expect(container.querySelectorAll('.run-ended-card'), '受控 showAllEnded=true 展开全部').toHaveLength(7)

    act(() => click(filterButton('已结束')))
    expect(onFilterChange).toHaveBeenCalledWith('ended')
    expect(onShowAllEndedChange, '换筛选同时要求收起查看更多').toHaveBeenCalledWith(false)
    expect(filterButton('全部').getAttribute('aria-pressed'), '受控时选中态仍由父级 prop 决定').toBe('true')
  })

  it('不渲染演示内容、假进度或模拟停止态', () => {
    render({ rows: mixedRows(), schedules: [schedule()] })
    act(() => click(filterButton('全部')))
    expect(container.textContent).not.toContain('演示')
    expect(container.textContent).not.toContain('模拟')
    expect(container.textContent).not.toContain('%')
    expect(container.textContent).not.toContain('正在停止')
    expect(container.textContent).not.toContain('当前专注')
  })
})