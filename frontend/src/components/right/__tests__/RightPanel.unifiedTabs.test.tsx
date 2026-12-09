// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Project } from '@/types'
import { RightPanel } from '@/components/right/RightPanel'

/**
 * 统一右栏（2026-12-07）：单一标签栏 + guide + 对角三角全屏 + 浏览器标签。
 *
 * <p>WHY：右栏合并后必须保留全部入口——概览按 V2 展示真实项目/产物，右上角 + 打开 guide，
 * 全屏用对角三角形（不是四角方框），文件/产物标签可关闭。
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

const SID = 'sess-unified'

function baseProps() {
  return {
    activeSessionId: SID,
    mainProject: { name: '项目A', path: '/p' } as Project,
    rightTab: 'overview' as const,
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

describe('RightPanel 统一右栏', () => {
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

  const findButton = (text: string) =>
    Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.includes(text))

  const artifact = (id: string, title: string, extra: Record<string, unknown> = {}) => ({
    id,
    kind: 'deliverable' as const,
    title,
    localPath: `/tmp/${title}`,
    url: null,
    sizeBytes: 12 * 1024,
    summary: null,
    sourceMessageId: null,
    updatedAt: '2026-12-07T10:00:00Z',
    directory: false,
    ...extra,
  })

  it('概览按 V2：只有真实产物列表与点击回调，不再有九个 guide 启动卡', () => {
    const onOpenArtifact = vi.fn()
    const onOpenTab = vi.fn()
    act(() => root.render(
      <RightPanel
        {...baseProps()}
        tabs={['overview']}
        activeTab="overview"
        onOpenTab={onOpenTab}
        onOpenArtifact={onOpenArtifact}
        artifacts={{
          deliverables: [artifact('a1', '巡检周报.html'), artifact('a2', '运行说明.md')],
          sources: [],
        }}
      />,
    ))

    const overview = container.querySelector('.right-overview')!
    expect(overview).not.toBeNull()
    expect(overview.textContent).toContain('当前项目')
    expect(overview.textContent).toContain('2 份产物')
    expect(overview.textContent).not.toContain('个项目文件')
    expect(container.querySelectorAll('.ro-quick-item').length, '概览不再放九个启动卡').toBe(0)

    const rows = container.querySelectorAll('.ro-recent-row')
    expect(rows.length).toBe(2)
    const icons = container.querySelectorAll('.ro-recent-ico')
    expect(icons[0].textContent, '⛔ 不再用 H/M 字母块').toBe('')
    expect(icons[0].querySelector('svg')!.outerHTML, 'HTML 复用 AttachFileIcon 的 code 字形').toContain('M17.9941 13.126')
    expect(icons[1].querySelector('svg')!.outerHTML, 'MD 复用 AttachFileIcon 的 markdown 字形').toContain('M8.7588 19.5')
    act(() => { (rows[0] as HTMLButtonElement).click() })
    expect(onOpenArtifact).toHaveBeenCalledTimes(1)
    expect(onOpenArtifact.mock.calls[0][0].id).toBe('a1')

    act(() => { (container.querySelector('.ro-quiet-link') as HTMLButtonElement).click() })
    expect(onOpenTab).toHaveBeenCalledWith('projects')
  })

  it('目录与无扩展名真实 markdown 仍复用原生图标，不自造字母块', () => {
    act(() => root.render(
      <RightPanel
        {...baseProps()}
        tabs={['overview']}
        activeTab="overview"
        artifacts={{
          deliverables: [
            artifact('d1', '交付目录', { directory: true, localPath: 'D:/out' }),
            // localPath 无后缀但标题是 .md：artifactKindOf 仍判 markdown，图标要按真实类型兜底
            artifact('m1', '思考块设计稿.md', { localPath: 'D:/tmp/归档副本' }),
          ],
          sources: [],
        }}
      />,
    ))
    const icons = container.querySelectorAll('.ro-recent-ico')
    expect(icons[0].textContent).toBe('')
    expect(icons[0].querySelector('svg path[d^="M3.4 7.4"]'), '目录复用 ArtifactKindIcon 文件夹字形').not.toBeNull()
    expect(icons[1].querySelector('svg')!.outerHTML).toContain('M8.7588 19.5')
  })

  it('概览空态按 V2 文案；未知时间/大小不补 0', () => {
    act(() => root.render(
      <RightPanel
        {...baseProps()}
        tabs={['overview']}
        activeTab="overview"
        artifacts={{
          deliverables: [artifact('a1', '无元数据产物.txt', { sizeBytes: null, updatedAt: null, localPath: null })],
          sources: [],
        }}
      />,
    ))
    const row = container.querySelector('.ro-recent-row')!
    expect(row.textContent).toContain('无元数据产物.txt')
    expect(row.textContent, '缺时间/大小不得写 0').not.toMatch(/\b0\b/)

    act(() => root.render(
      <RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" artifacts={{ deliverables: [], sources: [] }} />,
    ))
    expect(container.querySelector('.ro-empty')!.textContent).toContain('本会话暂无产物')
    expect(container.querySelector('.ro-empty')!.textContent).toContain('运行任务后，报告与文件会出现在这里。')
  })

  it('只有真实运行数据才显示进行中；无运行不造状态', () => {
    act(() => root.render(
      <RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" artifacts={{ deliverables: [], sources: [] }} />,
    ))
    expect(container.querySelector('.ro-status')).toBeNull()
  })

  it('+ 直接打开可关闭的“新标签页”，不弹旧菜单', () => {
    const onOpenTab = vi.fn()
    act(() => root.render(<RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" onOpenTab={onOpenTab} />))
    act(() => { (container.querySelector('.rtab-plus') as HTMLButtonElement).click() })
    expect(onOpenTab).toHaveBeenCalledWith('guide')
    expect(container.querySelector('.right-guide'), '不得再弹旧 guide 菜单').toBeNull()
  })

  it('概览/项目文件共用视图下拉：点项目文件激活 projects', () => {
    const onOpenTab = vi.fn()
    act(() => root.render(<RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" onOpenTab={onOpenTab} />))
    expect(container.querySelector('.rp-view-btn')!.textContent).toContain('概览')
    const menuItem = Array.from(container.querySelectorAll('.rp-view-menu button'))
      .find((b) => b.textContent?.includes('项目文件')) as HTMLButtonElement
    expect(menuItem.getAttribute('aria-checked')).toBe('false')
    act(() => { menuItem.click() })
    expect(onOpenTab).toHaveBeenCalledWith('projects')
  })

  it('导航：三分区十入口可点，浏览器入口激活 browser 标签', () => {
    const onOpenTab = vi.fn()
    act(() => root.render(
      <RightPanel {...baseProps()} tabs={['overview', 'guide']} activeTab="guide" onOpenTab={onOpenTab} />,
    ))
    const page = container.querySelector('.guide-page')
    expect(page).not.toBeNull()
    expect(page!.textContent).toContain('导航')
    expect(page!.textContent).toContain('内容与浏览')
    expect(page!.textContent).toContain('执行与协作')
    expect(page!.textContent).toContain('工具')
    expect(page!.textContent).toContain('终端')
    expect(page!.textContent).toContain('浏览器')
    expect(container.querySelectorAll('.guide-cards').length, '三分区各一个卡片网格').toBe(3)
    expect(container.querySelectorAll('.guide-row').length, 'guide 十入口（含概览）').toBe(10)

    const names = Array.from(container.querySelectorAll('.guide-row-name')).map((n) => n.textContent)
    expect(names, '概览入口在（左导航已删）').toContain('概览')
    expect(names, '独立待办入口').toContain('待办')
    expect(names, '旧“任务”混合页入口已下线').not.toContain('任务')

    const todoItem = Array.from(container.querySelectorAll('.guide-row'))
      .find((b) => b.textContent?.includes('待办')) as HTMLButtonElement
    act(() => todoItem.click())
    expect(onOpenTab).toHaveBeenCalledWith('todo')

    const item = Array.from(container.querySelectorAll('.guide-row'))
      .find((b) => b.textContent?.includes('浏览器')) as HTMLButtonElement
    expect(item.tagName).toBe('BUTTON')
    act(() => item.click())
    expect(onOpenTab).toHaveBeenCalledWith('browser')
  })

  it('新标签页：本地搜索筛选入口，无匹配显示空态，选择进入真实面板', () => {
    const onOpenTab = vi.fn()
    act(() => root.render(
      <RightPanel {...baseProps()} tabs={['overview', 'guide']} activeTab="guide" onOpenTab={onOpenTab} />,
    ))
    const input = container.querySelector('.guide-search-input') as HTMLInputElement
    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')!.set!
    act(() => {
      setter.call(input, '终端')
      input.dispatchEvent(new Event('input', { bubbles: true }))
    })
    const rows = Array.from(container.querySelectorAll('.guide-row'))
    expect(rows.length).toBe(1)
    expect(rows[0].textContent).toContain('终端')

    act(() => (rows[0] as HTMLButtonElement).click())
    expect(onOpenTab).toHaveBeenCalledWith('terminal')

    act(() => {
      setter.call(input, '不存在的面板')
      input.dispatchEvent(new Event('input', { bubbles: true }))
    })
    expect(container.querySelectorAll('.guide-row').length).toBe(0)
    expect(container.querySelector('.guide-empty')!.textContent).toContain('没有匹配的面板')
  })

  it('标签 × 关闭回调带正确 key；运行标签显示徽标入口', () => {
    const onCloseTab = vi.fn()
    act(() => root.render(
      <RightPanel
        {...baseProps()}
        tabs={['overview', 'run']}
        activeTab="run"
        onOpenTab={() => {}}
        onCloseTab={onCloseTab}
      />,
    ))
    const runTab = Array.from(container.querySelectorAll('.rtab')).find((b) => b.textContent?.includes('运行'))
    expect(runTab).toBeTruthy()
    const x = runTab!.querySelector('.rtab-x') as HTMLElement
    act(() => { x.click() })
    expect(onCloseTab).toHaveBeenCalledWith('run')
  })

  it('全屏按钮是细线对角双向箭头 SVG（A 稿），并带 aria-label', () => {
    act(() => root.render(<RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" />))
    const btn = container.querySelector('button[aria-label="全屏面板"]') as HTMLButtonElement
    expect(btn).not.toBeNull()
    // [2026-12-08 正式替换] 旧实心双三角（TitleBar 路径）已按用户确认的 A 稿换为细线对角箭头。
    const paths = Array.from(btn.querySelectorAll('path')).map((p) => p.getAttribute('d')).join(' ')
    expect(paths).toContain('M4.4 4.4 11.6 11.6')
    expect(paths).toContain('M4.4 7.6V4.4h3.2')
  })

  it('浏览器标签：地址栏存在，初始不加载 iframe（不自动访问外网）', () => {
    act(() => root.render(<RightPanel {...baseProps()} tabs={['overview', 'browser']} activeTab="browser" />))
    expect(container.querySelector('.browse-input')).not.toBeNull()
    expect(container.querySelector('.browse-frame')).toBeNull()
    expect(container.textContent).toContain('不会自动访问外网')
  })

  it('标签区独立滚动，+ 在标签右侧、操作按钮都不在滚动容器里（不被 overflow 裁掉）', () => {
    act(() => root.render(<RightPanel {...baseProps()} tabs={['overview', 'run']} activeTab="overview" />))
    const strip = container.querySelector('.right-drawer-tabs')!
    const children = Array.from(strip.children) as HTMLElement[]
    expect(children[0].classList.contains('right-tabs-scroll'), '顶栏从标签开始').toBe(true)
    expect(children[1].classList.contains('rtab-plus'), '+ 紧跟标签右侧').toBe(true)
    expect(children[2].classList.contains('right-tabs-actions'), '操作区在 + 之后').toBe(true)
    const scroller = children[0]
    expect(scroller.querySelectorAll('.rtab').length).toBe(2)
    expect(scroller.querySelector('.rtab-plus')).toBeNull()
    expect(strip.querySelector('.rp-tabs-lead'), '左侧导航/引导区已删除').toBeNull()
    expect(strip.querySelector('button[aria-label="导航菜单"]'), '不得再有导航按钮').toBeNull()
  })

  it('无已存宽度时默认 368px', async () => {
    const appEl = document.createElement('div')
    appEl.className = 'app right-drawer-open'
    document.body.appendChild(appEl)
    const desc = Object.getOwnPropertyDescriptor(window, 'innerWidth')
    Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 1600 })
    try {
      act(() => root.render(<RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" />))
      await act(async () => { await Promise.resolve() })
      expect(parseFloat(appEl.style.getPropertyValue('--right-drawer-w'))).toBe(368)
    } finally {
      if (desc) Object.defineProperty(window, 'innerWidth', desc)
      appEl.remove()
    }
  })

  it('窗口缩小触发既有 resize 夹取（只缩不放，不把中栏挤没）', async () => {
    // 既有实现：RightPanel 的 resize listener 调 fit()。本用例只验证行为，防止被删/退化成仅初始夹取。
    const appEl = document.createElement('div')
    appEl.className = 'app right-drawer-open'
    document.body.appendChild(appEl)
    const desc = Object.getOwnPropertyDescriptor(window, 'innerWidth')
    localStorage.setItem('nexusai-right-drawer-w', '1500')
    Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 1400 })
    try {
      act(() => root.render(<RightPanel {...baseProps()} tabs={['overview']} activeTab="overview" />))
      await act(async () => { await Promise.resolve() })
      const read = () => parseFloat(appEl.style.getPropertyValue('--right-drawer-w'))
      expect(read()).toBeLessThanOrEqual(736)

      Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 700 })
      act(() => { window.dispatchEvent(new Event('resize')) })
      await act(async () => { await Promise.resolve() })
      expect(read(), 'resize 后必须再次夹到中栏下限').toBe(320)
    } finally {
      if (desc) Object.defineProperty(window, 'innerWidth', desc)
      appEl.remove()
    }
  })

  it('⭐ 浏览器切到功能 tab 再回来：iframe 实例保留（hidden 不卸载）', () => {
    act(() => root.render(<RightPanel {...baseProps()} tabs={['browser', 'run']} activeTab="browser" onOpenTab={() => {}} />))
    const input = container.querySelector('.browse-input') as HTMLInputElement
    const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')!.set!
    act(() => {
      setter.call(input, 'example.com')
      input.dispatchEvent(new Event('input', { bubbles: true }))
    })
    act(() => { findButton('加载')!.click() })

    const frame = container.querySelector('.browse-frame') as HTMLIFrameElement
    expect(frame).not.toBeNull()
    expect(frame.getAttribute('src')).toBe('https://example.com/')
    expect(frame.closest('.right-browser-holder')!.hasAttribute('hidden')).toBe(false)

    act(() => root.render(<RightPanel {...baseProps()} tabs={['browser', 'run']} activeTab="run" onOpenTab={() => {}} />))
    const held = container.querySelector('.browse-frame') as HTMLIFrameElement
    expect(held, '切走功能 tab 不得卸载 iframe').toBe(frame)
    expect(held.closest('.right-browser-holder')!.hasAttribute('hidden')).toBe(true)

    act(() => root.render(<RightPanel {...baseProps()} tabs={['browser', 'run']} activeTab="browser" onOpenTab={() => {}} />))
    expect(container.querySelector('.browse-frame')).toBe(frame)
    expect(frame.closest('.right-browser-holder')!.hasAttribute('hidden')).toBe(false)
  })
})
