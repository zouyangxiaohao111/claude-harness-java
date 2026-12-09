// @vitest-environment jsdom
import { act, type ComponentProps } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'
import { RightPanel } from '@/components/right/RightPanel'
import { tasksApi } from '@/api/tasks'

/**
 * 顶栏位置修复 / guide 入口 / 独立待办（2026-12-08 最新裁定）。
 *
 * <h2>WHY（规则九）</h2>
 * 用户看截图后裁定：右栏左上角的导航/侧栏图标不应存在，`+` 必须在标签右边。
 * 顶栏顺序因此是「标签滚动区 → + → 唯一扩大/侧栏开关」；移除左导航后概览入口
 * 放进新标签页的「内容与浏览」，能力不能丢。这些入口是用户离功能最近的路径，
 * 必须用真实 React 挂载钉住 DOM 顺序、回调、Esc 关闭与只挂载一个面板的语义。
 */

vi.mock('@/api/subagents', () => ({
  subagentApi: { transcript: vi.fn(async () => []), list: vi.fn(async () => []) },
}))
vi.mock('@/api/socket', () => ({ onSocketConnect: () => () => {} }))
vi.mock('@/api/tasks', () => ({
  tasksApi: {
    killTask: vi.fn(),
    list: vi.fn(async () => []),
    listSnapshot: vi.fn(async () => ({
      v1Todos: [{ content: '核对 11 月站点运行台账', status: 'pending' }],
      v2Tasks: [],
    })),
    stopAllTasks: vi.fn(),
  },
}))
vi.mock('@/api/workflows', () => ({
  workflowApi: { listRuns: vi.fn(async () => []), killRun: vi.fn(), getRun: vi.fn() },
}))
vi.mock('@/api/projects', () => ({ projectApi: {} }))
vi.mock('@/hooks/useSchedules', () => ({ useSchedules: () => ({ list: [], loading: false }) }))
vi.mock('@/components/modals/SchedulesPanel', () => ({ cronToHuman: () => '' }))
vi.mock('@/components/right/TeamPanel', () => ({ TeamPanel: () => <div className="team-section" /> }))
vi.mock('@/components/right/AsyncTasksPanel', () => ({
  AsyncTasksPanel: () => <div className="async-panel" />,
  killBackgroundTask: vi.fn(),
  stopAllBackgroundTasks: vi.fn(),
}))
vi.mock('@/components/right/RunTab', () => ({ RunTab: () => <div className="run-tab" /> }))

const SID = 'sess-navigation'

function baseProps(extra: Record<string, unknown> = {}) {
  return {
    activeSessionId: SID,
    mainProject: { id: 'p1', name: '项目A', path: '/p', branch: 'main', dirty: 0, agents: 0 } as Project,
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
    onDrawerClose: () => {},
    ...extra,
  }
}

describe('RightPanel 修订2 导航与入口', () => {
  let container: HTMLDivElement
  let root: Root

  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    localStorage.clear()
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
    vi.mocked(tasksApi.listSnapshot).mockClear()
  })

  afterEach(() => {
    act(() => root.unmount())
    container.remove()
  })

  const q = (sel: string) => container.querySelector(sel) as HTMLElement | null
  const qa = (sel: string) => Array.from(container.querySelectorAll(sel)) as HTMLElement[]
  const renderPanel = (extra: Record<string, unknown> = {}) => {
    act(() => { root.render(<RightPanel {...(baseProps(extra) as unknown as ComponentProps<typeof RightPanel>)} />) })
  }

  it('⭐ 顶栏：从左就是标签；+ 紧跟标签滚动区右侧；右侧唯一扩大 + 最右侧栏开关', () => {
    const onOpenTab = vi.fn()
    renderPanel({ tabs: ['run', 'projects'], activeTab: 'run', onOpenTab })

    const strip = q('.right-drawer-tabs')!
    // 2026-12-08 最新裁定：左上角导航/侧栏图标已删除，顶栏从标签开始。
    expect(strip.querySelector('button[aria-label="导航菜单"]'), '不得再有左上导航按钮').toBeNull()
    expect(strip.querySelector('.rp-tabs-nav'), '不得再有导航按钮样式钩子').toBeNull()
    expect(strip.querySelector('.rp-tabs-lead'), '不得再有左侧固定引导区').toBeNull()

    const children = Array.from(strip.children) as HTMLElement[]
    const scrollerIdx = children.findIndex((el) => el.classList.contains('right-tabs-scroll'))
    const plusIdx = children.findIndex((el) => el.classList.contains('rtab-plus'))
    const actionsIdx = children.findIndex((el) => el.classList.contains('right-tabs-actions'))
    expect(scrollerIdx, '顶栏第一个元素必须是标签滚动区').toBe(0)
    expect(plusIdx, '+ 必须紧跟标签滚动区').toBe(scrollerIdx + 1)
    expect(actionsIdx, '右操作区必须在 + 之后').toBe(plusIdx + 1)

    const scroller = children[scrollerIdx]
    expect(scroller.querySelectorAll('.rtab').length).toBe(2)
    expect(scroller.querySelector('.rtab-plus'), '+ 不在滚动容器内').toBeNull()

    const actions = children[actionsIdx]
    const actionLabels = Array.from(actions.querySelectorAll(':scope > button'))
      .map((b) => b.getAttribute('aria-label'))
    expect(actionLabels, '唯一扩大 + 最右侧栏开关').toEqual(['全屏面板', '关闭右栏'])
    const closeBtn = actions.querySelector('button[aria-label="关闭右栏"]')!
    expect(closeBtn.querySelector('path[d^="M9.8 3v10"]'), '侧栏开关用 panel-right 图标').not.toBeNull()
    expect(closeBtn.querySelector('path[d="M6 6l12 12M18 6L6 18"]'), '不再用多余 × 图标').toBeNull()
  })

  it('⭐ + 打开/复用 guide（同一调用面，不弹旧菜单）', () => {
    const onOpenTab = vi.fn()
    renderPanel({ tabs: ['run', 'projects'], activeTab: 'run', onOpenTab })
    const plus = container.querySelector('.right-drawer-tabs > .rtab-plus') as HTMLButtonElement
    act(() => plus.click())
    act(() => plus.click())
    expect(onOpenTab).toHaveBeenCalledTimes(2)
    expect(onOpenTab).toHaveBeenNthCalledWith(1, 'guide')
    expect(onOpenTab).toHaveBeenNthCalledWith(2, 'guide')
    expect(container.querySelector('.right-guide'), '不得再弹旧 guide 菜单').toBeNull()
  })

  it('⭐ 概览仍可达：新标签页「内容与浏览」提供概览入口（左导航移除后能力不丢）', () => {
    const onOpenTab = vi.fn()
    renderPanel({ tabs: ['run', 'projects', 'guide'], activeTab: 'guide', onOpenTab })

    const names = qa('.guide-row-name').map((n) => n.textContent)
    expect(names, '概览入口仍存在').toContain('概览')
    const overviewRow = qa('.guide-row')
      .find((r) => r.querySelector('.guide-row-name')?.textContent === '概览') as HTMLButtonElement
    expect(overviewRow, '概览卡片可点击').toBeTruthy()
    act(() => overviewRow.click())
    expect(onOpenTab).toHaveBeenCalledWith('overview')
  })

  it('⭐ 唯一扩大覆盖客户端窗口；侧栏开关仍是关闭；Esc 复位全屏', () => {
    const onDrawerClose = vi.fn()
    renderPanel({ tabs: ['run', 'projects'], activeTab: 'run', onDrawerClose })
    const drawer = () => q('.right.right-drawer')!

    expect(container.querySelectorAll('button[aria-label="全屏面板"]').length, '唯一扩大按钮').toBe(1)
    act(() => (container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement).click())
    expect(drawer().classList.contains('right-fullscreen')).toBe(true)
    expect(container.querySelector('button[aria-label="还原面板"]')).not.toBeNull()
    act(() => (container.querySelector('button[aria-label="还原面板"]') as HTMLButtonElement).click())
    expect(drawer().classList.contains('right-fullscreen')).toBe(false)

    act(() => (container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement).click())
    act(() => (container.querySelector('button[aria-label="关闭右栏"]') as HTMLButtonElement).click())
    expect(onDrawerClose).toHaveBeenCalledTimes(1)
    expect(drawer().classList.contains('right-fullscreen'), '关闭时复位全屏').toBe(false)

    act(() => (container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement).click())
    act(() => { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' })) })
    expect(onDrawerClose).toHaveBeenCalledTimes(2)
    expect(drawer().classList.contains('right-fullscreen'), 'Esc 同样复位').toBe(false)
  })

  it('⭐ guide 三分区十项：内容与浏览/执行与协作/工具；概览与待办在、任务无；搜索/空结果保留', () => {
    const onOpenTab = vi.fn()
    renderPanel({ tabs: ['run', 'projects', 'guide'], activeTab: 'guide', onOpenTab })
    const page = q('.guide-page')!
    expect(page).not.toBeNull()
    const groups = qa('.guide-group')
    expect(groups.length).toBe(3)
    expect(groups.map((g) => g.querySelector('.guide-group-title')?.textContent))
      .toEqual(['内容与浏览', '执行与协作', '工具'])
    const expectedCounts = [4, 3, 3]
    groups.forEach((group, i) => {
      expect(group.querySelectorAll('.guide-cards').length).toBe(1)
      expect(group.querySelectorAll('.guide-row').length, `${group.querySelector('.guide-group-title')?.textContent} 入口数`).toBe(expectedCounts[i])
    })
    expect(qa('.guide-row').length).toBe(10)
    expect(qa('.guide-row').every((r) => r.tagName === 'BUTTON'), '原生 button 键盘可达').toBe(true)

    const names = qa('.guide-row-name').map((n) => n.textContent)
    expect(names, '左导航移除后概览仍可达').toContain('概览')
    expect(names).toContain('待办')
    expect(names).not.toContain('任务')

    const input = q('.guide-search-input') as HTMLInputElement
    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')!.set!
    act(() => {
      setter.call(input, '待办')
      input.dispatchEvent(new Event('input', { bubbles: true }))
    })
    const hit = qa('.guide-row')
    expect(hit.length).toBe(1)
    expect(hit[0].textContent).toContain('待办')
    act(() => (hit[0] as HTMLButtonElement).click())
    expect(onOpenTab).toHaveBeenCalledWith('todo')

    act(() => {
      setter.call(input, '不存在的入口')
      input.dispatchEvent(new Event('input', { bubbles: true }))
    })
    expect(qa('.guide-row').length).toBe(0)
    expect(q('.guide-empty')!.textContent).toContain('没有匹配的面板')
  })

  it('⭐ todo 只挂载原 TodoPanel（真实 /tasks/list 轮询），团队/运行/异步不挂载', async () => {
    renderPanel({ tabs: ['run', 'projects', 'todo'], activeTab: 'todo' })
    await act(async () => { await Promise.resolve(); await Promise.resolve() })

    expect(qa('.rp-tab-panel').length, '恰好一层内容外壳').toBe(1)
    expect(container.querySelector('.rp-tab-panel .todo-row'), '原 TodoPanel 行').not.toBeNull()
    expect(container.querySelector('.team-section'), '团队有独立入口，不再混排').toBeNull()
    expect(container.querySelector('.run-tab'), '运行有独立入口').toBeNull()
    expect(container.querySelector('.async-panel'), '异步不重复挂载').toBeNull()
    expect(
      vi.mocked(tasksApi.listSnapshot).mock.calls.some(([sid]) => sid === SID),
      '待办走真实 listSnapshot(sessionId) 轮询',
    ).toBe(true)
  })
})