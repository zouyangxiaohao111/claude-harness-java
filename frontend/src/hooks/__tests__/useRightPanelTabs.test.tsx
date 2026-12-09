// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { useRightPanelTabs } from '@/hooks/useRightPanelTabs'

/**
 * 统一右栏标签状态（2026-12-08 默认改为「概览 + 运行 + 导航」，激活概览）。
 *
 * <h2>WHY</h2>
 * 用户明确「应该是 概览 运行 导航」：新会话第一眼应是概览（全局上下文 / 最近产物），
 * 而不是运行面板。这里锁定四条不变量：
 * 1) 无记录的新会话默认 `[overview, run, guide]` 且激活 overview；
 * 2) 项目能力不丢：projects 不在默认集合里，但随时可从概览下拉 / 项目文件弱入口 /
 *    导航打开；打开后与其它资源标签一样受会话隔离；
 * 3) 关闭活动标签回退到**左邻非 guide** 标签（guide 是启动页，不接位），兜底 overview；
 *    overview 本身不可关闭；
 * 4) 状态只对「尚无记录的会话」初始化：已有会话的标签集合与当前选择不因重渲染/切回被
 *    反复重置（用户关掉的 guide 不会被偷偷插回）。
 */

function Probe({ sessionId }: { sessionId: string }) {
  const r = useRightPanelTabs(sessionId)
  return (
    <div>
      <span data-testid="active">{r.active}</span>
      <span data-testid="tabs">{r.tabs.join('|')}</span>
      <button id="op-run" onClick={() => r.openTab('run')}>run</button>
      <button id="op-projects" onClick={() => r.openTab('projects')}>projects</button>
      <button id="op-overview" onClick={() => r.openTab('overview')}>overview</button>
      <button id="op-guide" onClick={() => r.openTab('guide')}>guide</button>
      <button id="op-file" onClick={() => r.openTab('file:p1:a/b.ts')}>file</button>
      <button id="set-run" onClick={() => r.setActive('run')}>set-run</button>
      <button id="set-guide" onClick={() => r.setActive('guide')}>set-guide</button>
      <button id="close-file" onClick={() => r.closeTab('file:p1:a/b.ts')}>close-file</button>
      <button id="close-run" onClick={() => r.closeTab('run')}>close-run</button>
      <button id="close-projects" onClick={() => r.closeTab('projects')}>close-projects</button>
      <button id="close-guide" onClick={() => r.closeTab('guide')}>close-guide</button>
      <button id="close-overview" onClick={() => r.closeTab('overview')}>close-overview</button>
    </div>
  )
}

describe('useRightPanelTabs（默认概览 + 运行 + 导航）', () => {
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

  const click = (id: string) => act(() => { (container.querySelector(`#${id}`) as HTMLButtonElement).click() })
  const active = () => container.querySelector('[data-testid="active"]')!.textContent
  const tabs = () => container.querySelector('[data-testid="tabs"]')!.textContent
  const tabList = () => (container.querySelector('[data-testid="tabs"]')!.textContent ?? '').split('|')

  it('新会话默认「概览 + 运行 + 导航」且激活概览', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    expect(active(), '默认落在概览').toBe('overview')
    expect(tabs()).toBe('overview|run|guide')
    expect(tabList().filter((t) => t === 'guide'), '导航只出现一次').toHaveLength(1)
  })

  it('打开资源标签后关闭：回退到左邻运行（跳过导航），不是清空', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-file')
    expect(active()).toBe('file:p1:a/b.ts')
    expect(tabs()).toBe('overview|run|guide|file:p1:a/b.ts')
    click('close-file')
    expect(active(), '关闭文件后回退左邻运行，导航被跳过').toBe('run')
    expect(tabs()).toBe('overview|run|guide')
  })

  it('导航单例：重复打开只复用并激活，不重复生成新标签', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-guide')
    click('op-guide')
    expect(active()).toBe('guide')
    expect(tabList().filter((t) => t === 'guide')).toHaveLength(1)
    expect(tabs()).toBe('overview|run|guide')
  })

  it('导航不能抢走运行：关闭资源时跳过导航回退到 run', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-guide')
    click('op-file')
    expect(tabs()).toBe('overview|run|guide|file:p1:a/b.ts')
    expect(active()).toBe('file:p1:a/b.ts')
    click('close-file')
    expect(active(), '左邻 guide 应被跳过，回退到 run').toBe('run')
    expect(tabs()).toBe('overview|run|guide')
  })

  it('关闭活动导航回退到左邻运行，且可重新打开（不重复生成）', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-guide')
    expect(active()).toBe('guide')
    click('close-guide')
    expect(active(), '关闭导航后回退到左邻运行').toBe('run')
    expect(tabs()).toBe('overview|run')
    click('op-guide')
    expect(active()).toBe('guide')
    expect(tabs()).toBe('overview|run|guide')
    expect(tabList().filter((t) => t === 'guide'), '重开仍只有一个导航').toHaveLength(1)
  })

  it('关闭活动运行回退到左邻概览', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('set-run')
    expect(active()).toBe('run')
    click('close-run')
    expect(active(), '运行的左邻是概览').toBe('overview')
    expect(tabs()).toBe('overview|guide')
  })

  it('只剩概览：关闭导航后 active 必须真实存在于 tabs', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('close-run')       // [overview, guide]，active 仍 overview
    expect(tabs()).toBe('overview|guide')
    click('set-guide')
    expect(active()).toBe('guide')
    click('close-guide')     // 只剩 overview，guide 不得接位
    expect(active()).toBe('overview')
    expect(tabs()).toBe('overview')
    expect(tabList(), 'active 必须真实存在于 tabs').toContain(active())
  })

  it('导航可按现有关闭策略关闭，不被锁死', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('close-guide') // 非活动关闭
    expect(tabs()).toBe('overview|run')
    click('op-guide')
    expect(active()).toBe('guide')
    expect(tabs()).toBe('overview|run|guide')
  })

  it('概览不可关闭，但仍可按原入口打开', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('close-overview')
    expect(active()).toBe('overview')
    expect(tabs()).toBe('overview|run|guide')
    click('set-run')
    click('op-overview')
    expect(active()).toBe('overview')
  })

  it('项目能力保留：从导航/概览入口可打开项目，关闭项目回退运行', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-projects')
    expect(active()).toBe('projects')
    expect(tabs()).toBe('overview|run|guide|projects')
    click('close-projects')
    expect(active(), '关闭项目后回退左邻运行').toBe('run')
    expect(tabs()).toBe('overview|run|guide')
  })

  it('会话隔离：新会话拿默认三标签；切回原会话保留其选择且不重注入导航', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-guide')
    click('close-guide')  // s1 关掉导航，active run
    click('op-projects')  // s1 打开项目
    click('op-file')      // s1 打开资源
    expect(active()).toBe('file:p1:a/b.ts')
    expect(tabs()).toBe('overview|run|projects|file:p1:a/b.ts')

    act(() => root.render(<Probe sessionId="s2" />))
    expect(active(), 's2 不得继承 s1 的活动标签').toBe('overview')
    expect(tabs(), 's2 拿默认三标签').toBe('overview|run|guide')

    act(() => root.render(<Probe sessionId="s1" />))
    expect(active(), '切回 s1 恢复其活动标签').toBe('file:p1:a/b.ts')
    expect(tabs(), '不重注入用户已关闭的导航').toBe('overview|run|projects|file:p1:a/b.ts')
  })

  it('已有会话不反复重置：同一会话重渲染不插回被关闭的导航', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('close-guide')
    expect(tabs()).toBe('overview|run')
    act(() => root.render(<Probe sessionId="s1" />))
    expect(tabs(), '重渲染不得把 guide 插回').toBe('overview|run')
    expect(active()).toBe('overview')
  })

  it('不覆盖已打开的资源标签：再打开内置运行只切 active，不丢 file', () => {
    act(() => root.render(<Probe sessionId="s1" />))
    click('op-file')
    click('op-run')
    expect(active()).toBe('run')
    expect(tabs()).toContain('file:p1:a/b.ts')
    expect(tabs()).toBe('overview|run|guide|file:p1:a/b.ts')
  })
})