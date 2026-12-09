// @vitest-environment jsdom
import { act, type ComponentProps } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'
import { RightPanel } from '@/components/right/RightPanel'

/**
 * 右栏内容级外壳（2026-12-08）· 真实 React 挂载。
 *
 * <h2>WHY</h2>
 * 运行 Tab 有 24px 玻璃外壳，其余内容 Tab 曾直角铺满（用户：「不应该是这样圆角吗 现在怎么直角了」）。
 * 这里挂载真实 RightPanel，锁定两条不变量：
 * 1) 概览 / guide / 项目 / 产物 / 来源 / 团队 / 旧任务 的内容外面恰好一层 `.rp-tab-panel`；
 * 2) 运行（自带 `.run-tab` 壳）、终端、产物/文件资源标签、浏览器常驻位不得被再包一层（双壳/高度链）。
 */

vi.mock('@tauri-apps/api/core', () => ({ isTauri: () => false }))
vi.mock('@/api/projects', () => ({ projectApi: { files: vi.fn(async () => []) } }))
vi.mock('@/api/workflows', () => ({
  workflowApi: { listRuns: vi.fn(async () => []), killRun: vi.fn(), getRun: vi.fn() },
}))
vi.mock('@/api/tasks', () => ({
  tasksApi: { killTask: vi.fn(), list: vi.fn(async () => []), listSnapshot: vi.fn(async () => null), stopAllTasks: vi.fn() },
}))
vi.mock('@/api/subagents', () => ({
  subagentApi: { transcript: vi.fn(async () => []), list: vi.fn(async () => []) },
}))
vi.mock('@/hooks/useSchedules', () => ({ useSchedules: () => ({ list: [], loading: false }) }))
vi.mock('@/components/modals/SchedulesPanel', () => ({
  cronToHuman: () => '',
  ScheduleDetailModal: () => null,
}))
vi.mock('@/components/right/TeamPanel', () => ({
  TeamPanel: () => <div className="team-card" />,
}))
vi.mock('@/components/right/TodoPanel', () => ({
  TodoPanel: () => <div className="todo-row" />,
}))
vi.mock('@/components/right/AsyncTasksPanel', () => ({
  AsyncTasksPanel: () => null,
  killBackgroundTask: vi.fn(),
  stopAllBackgroundTasks: vi.fn(),
}))
vi.mock('@/components/right/RunTab', () => ({
  RunTab: () => <div className="run-tab" />,
}))
vi.mock('@/components/right/TerminalPanel', () => ({
  TerminalPanel: () => <div className="term-panel"><div className="term-screen" /></div>,
}))
vi.mock('@/components/right/BrowserTab', () => ({
  BrowserTab: () => <div className="browse-tab" />,
}))
vi.mock('@/components/right/AgentTranscriptView', () => ({
  AgentTranscriptView: () => <div className="agent-transcript" />,
}))

const FRONT = path.resolve(process.cwd())

const deliverable = {
  id: 'art-A',
  kind: 'deliverable' as const,
  title: '方案.md',
  localPath: '/tmp/方案.md',
  url: null,
  sizeBytes: 8,
  summary: null,
  sourceMessageId: null,
  updatedAt: '2026-12-07T10:00:00+08:00',
  directory: false,
}
const source = {
  ...deliverable,
  id: 'src-1',
  title: '制度.pdf',
  localPath: null,
  url: 'https://example.com/a.pdf',
  kind: 'source' as const,
}

function props(tab: string, extra: Record<string, unknown> = {}) {
  return {
    activeSessionId: 's1',
    mainProject: { id: 'p1', name: '项目A', path: '/p', branch: 'main', dirty: 0, agents: 0 } as Project,
    rightTab: tab,
    setRightTab: () => {},
    onOpenFileRow: () => {},
    onOpenFile: () => {},
    onQuoteFile: () => {},
    showToast: () => {},
    openSettingsAt: () => {},
    flashingProject: null,
    onRollbackFile: () => {},
    onToggleCollapse: () => {},
    drawer: true,
    drawerOpen: true,
    onDrawerClose: () => {},
    socketClientRef: { current: null },
    tabs: [tab],
    activeTab: tab,
    onOpenTab: () => {},
    onCloseTab: () => {},
    activeArtifact: null,
    onExpandArtifact: () => {},
    artifacts: { deliverables: [deliverable], sources: [source] },
    turnContext: new Map(),
    currentTurnId: null,
    ...extra,
  }
}

let container: HTMLDivElement
let root: Root

beforeAll(() => {
  // jsdom 有基础级联：注入真实样式才能断言外壳的计算值。
  for (const file of ['globals.css', 'right-panel-glass.css']) {
    const style = document.createElement('style')
    style.setAttribute('data-shell-test', file)
    style.textContent = readFileSync(path.join(FRONT, 'src/styles', file), 'utf8')
    document.head.appendChild(style)
  }
})

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
})

async function render(tab: string, extra: Record<string, unknown> = {}) {
  const panelProps = props(tab, extra) as unknown as ComponentProps<typeof RightPanel>
  await act(async () => {
    // 与 App 的真实外壳一致：面板样式以 .app.workspace-surface 作用域化。
    root.render(
      <div className="app workspace-surface">
        <RightPanel {...panelProps} />
      </div>,
    )
    await Promise.resolve()
  })
}

const shellCount = () => container.querySelectorAll('.rp-tab-panel').length
const drawerBody = () => container.querySelector('.right-drawer-body')!

describe('RightPanel 内容级外壳（真实挂载）', () => {
  const cases: Array<[string, string]> = [
    ['overview', '.right-overview'],
    ['guide', '.guide-page'],
    ['projects', '.right-projects-surface'],
    ['artifacts', '.gcard'],
    ['sources', '.file-row'],
    ['team', '.team-section'],
    ['todo', '.todo-row'],
  ]

  it.each(cases)('%s：内容恰好一层 .rp-tab-panel', async (tab, child) => {
    await render(tab)
    expect(shellCount(), `${tab} 应恰好一个内容外壳`).toBe(1)
    const shell = container.querySelector('.rp-tab-panel')!
    expect(shell.querySelector(child), `${child} 应位于外壳内`).not.toBeNull()
  })

  it('项目分支带 rp-tab-panel--projects，文件树空白右键区仍可命中', async () => {
    await render('projects')
    const shell = container.querySelector('.rp-tab-panel')!
    expect(shell.classList.contains('rp-tab-panel--projects')).toBe(true)
    expect(shell.querySelector('.right-projects-surface')).not.toBeNull()
  })

  it('外壳计算样式：24px 圆角 + 22/20/18 留白 + border-box；body 12px 外留白不变', async () => {
    await render('overview')
    const shell = container.querySelector('.rp-tab-panel') as HTMLElement
    const style = getComputedStyle(shell)
    expect(style.borderRadius).toBe('24px')
    expect(style.paddingTop).toBe('22px')
    expect(style.paddingRight).toBe('20px')
    expect(style.paddingBottom).toBe('18px')
    expect(style.paddingLeft).toBe('20px')
    expect(style.boxSizing).toBe('border-box')
    const body = getComputedStyle(drawerBody())
    expect(body.paddingTop).toBe('12px')
    expect(body.paddingLeft).toBe('12px')
  })

  it('运行 Tab 只保留自带 .run-tab 一层壳，不再包 rp-tab-panel', async () => {
    await render('run')
    expect(container.querySelectorAll('.run-tab').length).toBe(1)
    expect(shellCount()).toBe(0)
    expect(container.querySelector('.run-tab')!.parentElement).toBe(drawerBody())
  })

  it('终端不包外壳，term-body 高度链与 term-panel 保持原结构', async () => {
    await render('terminal')
    expect(container.querySelector('.term-panel')).not.toBeNull()
    expect(shellCount()).toBe(0)
    expect(drawerBody().classList.contains('term-body')).toBe(true)
    expect(container.querySelector('.term-panel')!.parentElement).toBe(drawerBody())
  })

  it('浏览器常驻 holder 不包外壳，切到浏览器时不丢 hidden 语义', async () => {
    await render('browser')
    expect(shellCount()).toBe(0)
    expect(container.querySelector('.right-browser-holder')!.hasAttribute('hidden')).toBe(false)
    expect(container.querySelector('.browse-tab')).not.toBeNull()
  })

  it('产物资源标签与文件资源标签走 fill-body，不包外壳', async () => {
    await render('artifact:art-A', { artifactTab: <div className="artifact-dock embedded" /> })
    expect(container.querySelector('.artifact-dock.embedded')).not.toBeNull()
    expect(shellCount()).toBe(0)
    expect(drawerBody().classList.contains('fill-body')).toBe(true)
  })

  it('文件资源标签走 fill-body，不包外壳', async () => {
    await render('file:p1:src/index.ts', { fileTab: <div className="file-view-modal embedded" /> })
    expect(container.querySelector('.file-view-modal.embedded')).not.toBeNull()
    expect(shellCount()).toBe(0)
    expect(drawerBody().classList.contains('fill-body')).toBe(true)
  })
})