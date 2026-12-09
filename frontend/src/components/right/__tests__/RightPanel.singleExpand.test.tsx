// @vitest-environment jsdom
import { act, type ComponentProps } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'
import { RightPanel } from '@/components/right/RightPanel'

/**
 * [2026-12-08 右栏与预览双通道修复 · 唯一扩大]
 *
 * <b>WHY（规则九）</b>：右栏曾并排两个最大化图标 —— 产物专属「全屏查看产物」会打开
 * ArtifactViewModal/独立窗（第二通道），面板「全屏面板」才是覆盖整个客户端窗口的唯一扩大。
 * 本文件钉住：产物专属按钮不存在；唯一按钮切换 `right-fullscreen`；CSS 为 fixed/inset:0；
 * 关闭右栏复位全屏，重开不残留旧状态。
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
vi.mock('@/components/right/AsyncTasksPanel', () => ({ AsyncTasksPanel: () => null }))

const FRONT = path.resolve(process.cwd())
const ART = {
  id: 'art-A',
  kind: 'deliverable' as const,
  title: '报告.pdf',
  localPath: '/tmp/报告.pdf',
  url: null,
  sizeBytes: 12,
  summary: null,
  sourceMessageId: null,
  updatedAt: '2026-12-08T10:00:00+08:00',
  directory: false,
}

function baseProps(extra: Record<string, unknown> = {}) {
  return {
    activeSessionId: 's1',
    mainProject: { id: 'p1', name: '项目A', path: '/p', branch: 'main', dirty: 0, agents: 0 } as Project,
    rightTab: 'artifact:art-A',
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
    tabs: ['artifact:art-A'],
    activeTab: 'artifact:art-A',
    onOpenTab: () => {},
    onCloseTab: () => {},
    activeArtifact: ART,
    artifacts: { deliverables: [ART], sources: [] },
    artifactTab: <div className="artifact-dock embedded" />,
    ...extra,
  }
}

function panel(extra: Record<string, unknown> = {}): ComponentProps<typeof RightPanel> {
  return baseProps(extra) as unknown as ComponentProps<typeof RightPanel>
}

describe('[2026-12-08] 右栏唯一扩大按钮 + 全窗口覆盖', () => {
  let container: HTMLDivElement
  let root: Root

  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    localStorage.clear()
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => root.unmount())
    container.remove()
  })

  const drawer = () => container.querySelector('.right.right-drawer') as HTMLElement

  it('⭐ 产物专属「全屏查看产物」按钮不存在，只剩一个「全屏面板」', () => {
    act(() => { root.render(<RightPanel {...panel()} />) })
    expect(container.querySelector('button[aria-label="全屏查看产物"]'), '第二扩大入口必须删除').toBeNull()
    expect(container.querySelectorAll('button[aria-label="全屏面板"]').length, '唯一扩大按钮').toBe(1)
    expect(container.querySelector('button[aria-label="关闭右栏"]'), '关闭按钮仍在').not.toBeNull()
  })

  it('⭐ 点唯一扩大 → right-fullscreen；再点还原；无任何 modal/独立 Dock 并存', () => {
    act(() => { root.render(<RightPanel {...panel()} />) })
    const fullBtn = container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement
    act(() => { fullBtn.click() })
    expect(drawer().classList.contains('right-fullscreen')).toBe(true)
    expect(container.querySelector('button[aria-label="还原面板"]')).not.toBeNull()
    expect(container.querySelectorAll('.artifact-dock.embedded').length, '同内容仍占同一右栏抽屉').toBe(1)

    act(() => { (container.querySelector('button[aria-label="还原面板"]') as HTMLButtonElement).click() })
    expect(drawer().classList.contains('right-fullscreen')).toBe(false)
    expect(container.querySelector('button[aria-label="全屏面板"]')).not.toBeNull()
  })

  it('全窗口覆盖来自既有 CSS：position fixed + inset 0 + 宽高 100%', () => {
    const css = readFileSync(path.join(FRONT, 'src/styles/globals.css'), 'utf8')
    const rule = css.match(/\.app\.workspace-surface \.right\.right-drawer\.open\.right-fullscreen\s*\{[^}]*\}/)
    expect(rule, '缺 right-fullscreen 复位规则').not.toBeNull()
    expect(rule![0]).toContain('position: fixed')
    expect(rule![0]).toContain('inset: 0')
    expect(rule![0]).toContain('width: 100%')
    expect(rule![0]).toContain('height: 100%')
  })

  it('关闭右栏复位全屏：重开不残留旧的全屏态', () => {
    const onDrawerClose = vi.fn()
    act(() => { root.render(<RightPanel {...panel({ onDrawerClose })} />) })
    act(() => { (container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement).click() })
    expect(drawer().classList.contains('right-fullscreen')).toBe(true)

    act(() => { (container.querySelector('button[aria-label="关闭右栏"]') as HTMLButtonElement).click() })
    expect(onDrawerClose).toHaveBeenCalledTimes(1)
    expect(drawer().classList.contains('right-fullscreen'), '关闭时必须复位').toBe(false)

    // 父组件把 drawerOpen 置 false 再置 true（组件保持挂载）→ 不得回到全屏
    act(() => { root.render(<RightPanel {...panel({ onDrawerClose, drawerOpen: false })} />) })
    act(() => { root.render(<RightPanel {...panel({ onDrawerClose })} />) })
    expect(drawer().classList.contains('right-fullscreen'), '重开不得残留').toBe(false)
  })

  it('Esc 关闭同样复位全屏', () => {
    const onDrawerClose = vi.fn()
    act(() => { root.render(<RightPanel {...panel({ onDrawerClose })} />) })
    act(() => { (container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement).click() })
    act(() => { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' })) })
    expect(onDrawerClose).toHaveBeenCalled()
    expect(drawer().classList.contains('right-fullscreen')).toBe(false)
  })
})