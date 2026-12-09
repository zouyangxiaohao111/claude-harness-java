// @vitest-environment jsdom
import { act, type ComponentProps } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'
import { RightPanel } from '@/components/right/RightPanel'

/**
 * 右栏内容壳 · 模态包含块回归（2026-12-08）。
 *
 * <h2>WHY</h2>
 * `.rp-tab-panel` 的 `backdrop-filter` 会为后代 `position:fixed` 建立包含块。team / todo
 * Tab 里内联着未 portal 的全屏遮罩：
 *   - TeamPanel → TeamMemberModal（成员详情）与 FormModal（添加成员）
 *   - TodoPanel → TaskDetailModal（任务详情）
 * 一旦外壳根元素带滤镜，这些遮罩就从「视口 0,0」被收窄成右栏 341×816，点面板外关不掉，
 * 详情卡被 368 栏宽限宽。修复必须把玻璃视觉搬到**非 DOM 祖先**的 ::before 上：
 * 伪元素不可能成为后代的祖先，所以滤镜多重都不会再建立包含块。
 *
 * 本测试刻意**不 stub TeamPanel / TodoPanel 及其模态**（它们正是暴露面），只 mock API 数据。
 * jsdom 不做布局（拿不到 rect），几何断言在真实 Chromium 探针里（证据目录
 * modal-containing-block-fix/probe-red.log / probe-green.log）；这里锁两件事：
 *   1) 真实挂载后遮罩确实渲染在 .rp-tab-panel 内部（即 CSS 必须对它们安全）；
 *   2) 源码里外壳根元素没有任何 fixed 包含块触发项，且视觉层在 ::before 上。
 */

vi.mock('@tauri-apps/api/core', () => ({ isTauri: () => false }))
vi.mock('@/api/projects', () => ({ projectApi: { files: vi.fn(async () => []) } }))
vi.mock('@/api/workflows', () => ({
  workflowApi: { listRuns: vi.fn(async () => []), killRun: vi.fn(), getRun: vi.fn() },
}))
vi.mock('@/api/subagents', () => ({
  subagentApi: { transcript: vi.fn(async () => []), list: vi.fn(async () => []) },
}))
vi.mock('@/hooks/useSchedules', () => ({ useSchedules: () => ({ list: [], loading: false }) }))
vi.mock('@/components/modals/SchedulesPanel', () => ({
  cronToHuman: () => '',
  ScheduleDetailModal: () => null,
}))
vi.mock('@/components/right/RunTab', () => ({ RunTab: () => <div className="run-tab" /> }))
vi.mock('@/components/right/TerminalPanel', () => ({
  TerminalPanel: () => <div className="term-panel"><div className="term-screen" /></div>,
}))
vi.mock('@/components/right/BrowserTab', () => ({ BrowserTab: () => <div className="browse-tab" /> }))
vi.mock('@/components/right/AgentTranscriptView', () => ({
  AgentTranscriptView: () => <div className="agent-transcript" />,
}))
// 异步任务面板与本次回归无关；保留真实 TodoPanel（TaskDetailModal 的来源）
vi.mock('@/components/right/AsyncTasksPanel', () => ({
  AsyncTasksPanel: () => null,
  killBackgroundTask: vi.fn(),
  stopAllBackgroundTasks: vi.fn(),
}))

// ---- 真实 TeamPanel 的数据源（只是数据桩，不是组件桩） ----
const teamMember = { agentId: 'a2', name: 'helper', agentType: 'coder', isActive: false, mode: 'plan' }
const teamPayload = {
  name: 'Alpha', leadAgentId: 'a1', leadSessionId: 's1',
  members: [
    { agentId: 'a1', name: 'lead', agentType: 'lead', isActive: true },
    teamMember,
  ],
}

vi.mock('@/api/sessions', () => ({
  sessionApi: {
    get: vi.fn(async () => ({
      teamContext: { teamName: 'Alpha', leadAgentId: 'a1', leadSessionId: 's1' },
    })),
  },
}))
vi.mock('@/api/teams', () => ({
  teamsApi: {
    get: vi.fn(async () => teamPayload),
    list: vi.fn(async () => [teamPayload]),
    inbox: vi.fn(async () => []),
    kill: vi.fn(async () => ({ success: true })),
    removeMember: vi.fn(async () => ({})),
    remove: vi.fn(async () => ({})),
    spawnMember: vi.fn(async () => teamPayload),
  },
}))
vi.mock('@/api/features', () => ({ featuresApi: { get: vi.fn(async () => ({ agentSwarms: true })) } }))
vi.mock('@/api/tasks', () => ({
  tasksApi: {
    killTask: vi.fn(),
    list: vi.fn(async () => []),
    listSnapshot: vi.fn(async () => ({
      taskListId: 's1',
      v2Tasks: [
        { id: '1', subject: '真实任务行', status: 'in_progress', activeForm: '整理中', description: null, blocks: [], blockedBy: [] },
      ],
      v1Todos: [],
    })),
    stopAllTasks: vi.fn(),
  },
}))

const FRONT = path.resolve(process.cwd())
const CSS_PATH = path.resolve(FRONT, 'src/styles/right-panel-glass.css')
const SCOPE = '.app.workspace-surface .right.right-drawer'

/** 取一个选择器对应的规则体（带花括号配对，忽略注释）。 */
function ruleBody(css: string, selector: string): string {
  const text = css.replace(/\/\*[\s\S]*?\*\//g, '')
  const at = text.indexOf(`${selector} {`)
  expect(at, `找不到规则 ${selector}`).toBeGreaterThanOrEqual(0)
  let i = text.indexOf('{', at) + 1
  let depth = 1
  let body = ''
  while (i < text.length && depth > 0) {
    const ch = text[i]
    if (ch === '{') depth += 1
    if (ch === '}') {
      depth -= 1
      if (depth === 0) break
    }
    body += ch
    i += 1
  }
  return body
}

const mainProject = { id: 'p1', name: '项目A', path: '/p', branch: 'main', dirty: 0, agents: 0 } as Project

function props(tab: string) {
  return {
    activeSessionId: 's1',
    mainProject,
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
    artifacts: { deliverables: [], sources: [] },
    turnContext: new Map(),
    currentTurnId: null,
  }
}

let container: HTMLDivElement
let root: Root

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

async function render(tab: string) {
  const panelProps = props(tab) as unknown as ComponentProps<typeof RightPanel>
  await act(async () => {
    root.render(
      <div className="app workspace-surface">
        <div className="right right-drawer open">
          <div className="right-drawer-body">
            <RightPanel {...panelProps} />
          </div>
        </div>
      </div>,
    )
    await Promise.resolve()
    await Promise.resolve()
  })
}

async function click(el: Element | null) {
  expect(el, '待点击元素不存在').toBeTruthy()
  await act(async () => {
    ;(el as HTMLElement).click()
    await Promise.resolve()
  })
}

/** 遮罩到 body 之间不得有任何带内联 filter/transform/... 的祖先（组件层面兜底）。 */
function inlineBlockers(from: Element | null): string[] {
  const hits: string[] = []
  let el = from?.parentElement ?? null
  while (el && el !== document.body) {
    const s = (el as HTMLElement).style
    for (const p of ['filter', 'backdropFilter', 'transform', 'perspective', 'contain', 'willChange']) {
      const v = (s as unknown as Record<string, string>)[p]
      if (v && v !== 'none') hits.push(`${el.className}:${p}=${v}`)
    }
    el = el.parentElement
  }
  return hits
}

describe('右栏内容壳 · 模态包含块（真实组件挂载）', () => {
  it('⭐ 成员详情 TeamMemberModal 渲染在 .rp-tab-panel 内，且祖先无内联包含块触发项', async () => {
    await render('team')
    const row = container.querySelector('.team-member.clickable')
    expect(row, '真实 TeamPanel 未渲染成员行（数据桩/门控失效则本测试无意义）').not.toBeNull()
    await click(row)

    const overlay = container.querySelector('.overlay-backdrop')
    expect(overlay, 'TeamMemberModal 未打开').not.toBeNull()
    const shell = container.querySelector('.rp-tab-panel')
    expect(shell, '缺少内容外壳').not.toBeNull()
    expect(shell!.contains(overlay), '遮罩未 portal：CSS 必须对 fixed 后代安全').toBe(true)
    expect(overlay!.closest('.rp-tab-panel')).toBe(shell)
    expect(inlineBlockers(overlay)).toEqual([])
  })

  it('⭐ 添加成员 FormModal 同样内联在 .rp-tab-panel 内（真实 FormModal）', async () => {
    await render('team')
    await click(container.querySelector('.team-add-member'))

    const backdrop = container.querySelector('.fm-backdrop')
    expect(backdrop, '添加成员 FormModal 未打开').not.toBeNull()
    const shell = container.querySelector('.rp-tab-panel')
    expect(shell!.contains(backdrop)).toBe(true)
    expect(backdrop!.closest('.rp-tab-panel')).toBe(shell)
  })

  it('⭐ 任务详情 TaskDetailModal（真实 TodoPanel）渲染在 .rp-tab-panel 内', async () => {
    // 修订2：待办是独立 todo 标签（原「任务」混合页已从抽屉移除）。
    await render('todo')
    // 等 tasksApi.listSnapshot 的 Promise 落地
    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
    })
    const row = container.querySelector('.todo-row')
    expect(row, '真实 TodoPanel 未渲染任务行').not.toBeNull()
    await click(row)

    const overlay = container.querySelector('.overlay-backdrop')
    expect(overlay, 'TaskDetailModal 未打开').not.toBeNull()
    const shell = container.querySelector('.rp-tab-panel')
    expect(shell!.contains(overlay)).toBe(true)
    expect(overlay!.closest('.rp-tab-panel')).toBe(shell)
    expect(inlineBlockers(overlay)).toEqual([])
  })

  it('⭐ [修复契约] 外壳根元素无 backdrop-filter/filter/transform/perspective/contain，视觉层在 ::before', () => {
    const css = readFileSync(CSS_PATH, 'utf8').replace(/\r\n?/g, '\n')
    const rootBody = ruleBody(css, `${SCOPE} .rp-tab-panel`)

    for (const trigger of ['backdrop-filter', 'filter', 'transform', 'perspective', 'contain', 'will-change']) {
      expect(rootBody, `.rp-tab-panel 根声明了 ${trigger}：会为 fixed 模态建立包含块`).not.toMatch(
        new RegExp(`(?:^|[^-])${trigger}\\s*:`, 'i'),
      )
    }
    expect(rootBody).toMatch(/position\s*:\s*relative/)

    const layerBody = ruleBody(css, `${SCOPE} .rp-tab-panel::before`)
    expect(layerBody).toMatch(/content\s*:\s*""/)
    expect(layerBody).toMatch(/position\s*:\s*absolute/)
    expect(layerBody).toMatch(/inset\s*:\s*0/)
    expect(layerBody).toMatch(/border-radius\s*:\s*inherit/)
    expect(layerBody).toMatch(/pointer-events\s*:\s*none/)
    expect(layerBody).toMatch(/z-index\s*:\s*-1/)
    expect(layerBody).toMatch(/backdrop-filter\s*:\s*blur\(26px\)/)
  })
})