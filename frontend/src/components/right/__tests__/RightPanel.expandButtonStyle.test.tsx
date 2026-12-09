// @vitest-environment jsdom
import { act, type ComponentProps } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'
import { RightPanel } from '@/components/right/RightPanel'

/**
 * [2026-12-08 唯一扩大按钮 · A 稿细线对角箭头正式实施]
 *
 * <h2>WHY（规则九）</h2>
 * 用户对旧「实心双三角 + 常驻圆底」判定「这个扩大缩小 这个样式太low了」，并确认 A 稿：
 * 16px / 1.5 圆端细线对角双向箭头、扩大向外还原向内；28×28 点击区 7px 圆角；
 * 常态透明无圆底、hover 才浅蓝灰、focus-visible 清晰环；始终一个按钮。
 * 本文件用真实 React + 正式 CSS 源码钉住这些可见契约，并证明行为未变：
 * 点击仍走 `panelFullscreen`，全窗口覆盖仍是既有 `position:fixed; inset:0`，
 * 不是另开窗、不是加宽、也不是设计稿里的 absolute 替代实现。
 *
 * <p>⛔ 只断言视觉/语义/行为契约，不截图肉眼假绿；368/760 与浅/深只验真实组件类与正式 CSS 规则。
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
vi.mock('@/components/right/RunTab', () => ({ RunTab: () => null }))

const FRONT = path.resolve(process.cwd())
const CSS_PATH = path.join(FRONT, 'src/styles/right-panel-glass.css')
const GLOBALS_CSS_PATH = path.join(FRONT, 'src/styles/globals.css')

function props(extra: Record<string, unknown> = {}): ComponentProps<typeof RightPanel> {
  const base = {
    activeSessionId: 's1',
    mainProject: { id: 'p1', name: '项目A', path: '/p', branch: 'main', dirty: 0, agents: 0 } as Project,
    rightTab: 'run',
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
    tabs: ['run', 'projects'],
    activeTab: 'run',
    onOpenTab: () => {},
    onCloseTab: () => {},
    ...extra,
  }
  return base as unknown as ComponentProps<typeof RightPanel>
}

describe('[2026-12-08] 唯一扩大按钮 A 稿：细线对角箭头 / 透明圆角 / 两态 / 行为不变', () => {
  let app: HTMLDivElement
  let container: HTMLDivElement
  let root: Root
  let style: HTMLStyleElement

  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    // 真实窗口宽度：组件挂载时会把 localStorage 宽度夹回「窗口 - 左栏 - 内容下限」内；
    // jsdom 默认 1024 会把 760 夹到 320（假窄），这里给足空间以验证 368/760 两种真实档。
    Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 1920 })
    Object.defineProperty(window, 'innerHeight', { configurable: true, writable: true, value: 1080 })
    localStorage.clear()
    // 真实 CSS 注入 jsdom（仅作为规则来源；计算样式在 jsdom 不可靠，按源码 + DOM 断言）
    style = document.createElement('style')
    style.textContent = readFileSync(CSS_PATH, 'utf8')
    document.head.appendChild(style)
    // RightPanel 的深/浅主题依赖祖先 .app[data-theme]
    app = document.createElement('div')
    app.className = 'app workspace-surface'
    app.setAttribute('data-theme', 'light')
    document.body.appendChild(app)
    container = document.createElement('div')
    app.appendChild(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => root.unmount())
    app.remove()
    style.remove()
  })

  const render = (extra: Record<string, unknown> = {}) => {
    act(() => { root.render(<RightPanel {...props(extra)} />) })
  }
  const toggle = () => container.querySelector('button[data-expand-toggle]') as HTMLButtonElement
  const icon = () => toggle().querySelector('svg') as SVGElement
  const pathDs = () => Array.from(icon().querySelectorAll('path')).map((p) => p.getAttribute('d'))
  const drawer = () => container.querySelector('.right.right-drawer') as HTMLElement

  it('⭐ 唯一扩大按钮：16×16、fill none、1.5 圆端细线，不再是实心双三角', () => {
    render()
    expect(container.querySelectorAll('[data-expand-toggle]').length, '顶栏只有一个扩大按钮').toBe(1)
    expect(container.querySelectorAll('button[aria-label="全屏面板"]').length, '唯一扩大入口').toBe(1)

    const svg = icon()
    expect(svg.getAttribute('viewBox')).toBe('0 0 16 16')
    expect(svg.getAttribute('fill')).toBe('none')
    expect(svg.getAttribute('stroke')).toBe('currentColor')
    expect(svg.getAttribute('stroke-width')).toBe('1.5')
    expect(svg.getAttribute('stroke-linecap')).toBe('round')
    expect(svg.getAttribute('stroke-linejoin')).toBe('round')
    expect(svg.getAttribute('aria-hidden'), '装饰图标对读屏隐藏，名称由按钮 aria-label 提供').toBe('true')
    expect(toggle().querySelector('svg[viewBox="0 0 10 10"]'), '不得再渲染旧实心三角 viewBox').toBeNull()
    expect(pathDs()).toContain('M4.4 4.4 11.6 11.6')
  })

  it('⭐ 两态互斥：点一下变还原（向内），aria-pressed/label/title 同步；再点恢复', () => {
    render()
    const expandPaths = pathDs()
    expect(toggle().getAttribute('data-state')).toBe('expand')
    expect(toggle().getAttribute('aria-pressed')).toBe('false')

    act(() => toggle().click())
    expect(toggle().getAttribute('data-state')).toBe('restore')
    expect(toggle().getAttribute('aria-pressed')).toBe('true')
    expect(toggle().getAttribute('aria-label')).toBe('还原面板')
    expect(toggle().getAttribute('title')).toBe('还原面板')
    const restorePaths = pathDs()
    expect(restorePaths, '两态路径必须变化').not.toEqual(expandPaths)
    expect(restorePaths).toContain('M4.4 4.4 7.2 7.2')

    act(() => toggle().click())
    expect(toggle().getAttribute('data-state')).toBe('expand')
    expect(toggle().getAttribute('aria-pressed')).toBe('false')
    expect(toggle().getAttribute('aria-label')).toBe('全屏面板')
    expect(toggle().getAttribute('title')).toBe('全屏面板')
    expect(pathDs()).toEqual(expandPaths)
  })

  it('⭐ 正式 CSS：28×28 / 7px 圆角 / 常态透明无圆底 / hover 浅底 / focus 环 / 16px 图标 / 深色一致', () => {
    const css = readFileSync(CSS_PATH, 'utf8')
    const base = css.match(/\.app\.workspace-surface \.right\.right-drawer \.right-expand-toggle\s*\{([^}]*)\}/)
    expect(base, '缺 .right-expand-toggle 基础样式').not.toBeNull()
    const b = base![1]
    expect(b).toContain('width: 28px')
    expect(b).toContain('height: 28px')
    expect(b).toContain('border-radius: 7px')
    expect(b).toContain('background: transparent')
    expect(b, '常态不得再有圆底').not.toContain('border-radius: 50%')

    const hover = css.match(/\.right-expand-toggle:hover\s*\{([^}]*)\}/)
    expect(hover, '缺 hover 规则').not.toBeNull()
    expect(hover![1]).toContain('background:')

    const focus = css.match(/\.right-expand-toggle:focus-visible\s*\{([^}]*)\}/)
    expect(focus, '缺 focus-visible 规则').not.toBeNull()
    expect(focus![1]).toContain('outline:')

    const svgRule = css.match(/\.right-expand-toggle svg\s*\{([^}]*)\}/)
    expect(svgRule, '缺图标尺寸规则').not.toBeNull()
    expect(svgRule![1]).toContain('width: 16px')
    expect(svgRule![1]).toContain('height: 16px')

    expect(css, '深色主题必须有等价 hover 规则').toMatch(/\.app\[data-theme="dark"\][\s\S]*?\.right-expand-toggle:hover/)
    // 旧共享 .right-close（侧栏开关）语义不被本批改坏：仍保留其既有圆底基础规则
    expect(css + readFileSync(GLOBALS_CSS_PATH, 'utf8')).toMatch(/\.right-drawer-tabs \.right-close\s*\{[^}]*border-radius: 50%/)
  })

  it('⭐ 368/760 × 浅/深 真实组件 fixture：窄/宽类正确，按钮始终在唯一位置且可点', () => {
    const globalsCss = readFileSync(GLOBALS_CSS_PATH, 'utf8')
    const data = globalsCss.match(/\.app\.workspace-surface \.right\.right-drawer\.open\.right-fullscreen\s*\{([^}]*)\}/)
    expect(data, '缺全窗口覆盖规则').not.toBeNull()
    expect(data![1]).toContain('position: fixed')
    expect(data![1]).toContain('inset: 0')
    expect(data![1]).toContain('width: 100%')
    expect(data![1]).toContain('height: 100%')

    for (const width of [368, 760]) {
      for (const theme of ['light', 'dark'] as const) {
        localStorage.setItem('nexusai-right-drawer-w', String(width))
        app.setAttribute('data-theme', theme)
        // key 强制重挂：drawerW 只在挂载时的 useState 初始化里读 localStorage
        act(() => { root.render(<RightPanel key={`${width}-${theme}`} {...props()} />) })
        const classes = drawer().className
        expect(classes, `${width}px 应渲染为${width === 368 ? '窄' : '宽'}栏`).toContain(
          width === 368 ? 'right-drawer--narrow' : 'right-drawer--wide',
        )
        const actions = container.querySelector('.right-tabs-actions')!
        expect(actions.contains(toggle()), '扩大按钮位于右侧固定操作区').toBe(true)
        expect(container.querySelectorAll('[data-expand-toggle]').length, `${width}/${theme} 仍唯一`).toBe(1)
        act(() => toggle().click())
        expect(drawer().classList.contains('right-fullscreen'), `${width}/${theme} 点击仍全屏覆盖`).toBe(true)
        act(() => toggle().click())
        expect(drawer().classList.contains('right-fullscreen'), `${width}/${theme} 再点还原`).toBe(false)
      }
    }
  })
})