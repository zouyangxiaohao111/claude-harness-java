// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, createElement } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { MarkdownTextV2, LocalLinkProvider, type LocalLinkOptions } from '../renderer'

/**
 * 正文本地链接注入 `onOpenLocal` 后的分发口径。
 *
 * <p><b>WHY（规则九）</b>：统一右栏要让本地链接落到 `preview:` 标签。renderer 必须在
 * **注入**时把绝对/相对本地链接优先交给宿主回调（App），未注入时保持旧通道（系统默认程序 /
 * 独立预览窗）——知识库面板、子代理 transcript 等其它宿主不注入 ⇒ 零回归。
 * 右键「在浏览器中打开」是**显式外开**，永远走系统浏览器，不受该回调影响。
 */
const openLocalFileMock = vi.hoisted(() => vi.fn(async () => true))
const resolveRelativeMock = vi.hoisted(() => vi.fn(async (_rel: string, _dirs: readonly string[]): Promise<string | null> => null))
const openInternallyMock = vi.hoisted(() => vi.fn(async (_path: string): Promise<'opened' | 'too-large' | 'unsupported' | 'failed'> => 'opened'))
vi.mock('@/utils/localFileLink', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/localFileLink')>()
  return {
    ...actual,
    openLocalFile: openLocalFileMock,
    resolveRelativeFilePath: resolveRelativeMock,
    openLocalFileInternally: openInternallyMock,
  }
})
vi.mock('@tauri-apps/api/core', () => ({ isTauri: () => false }))

;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  openLocalFileMock.mockClear()
  resolveRelativeMock.mockClear()
  resolveRelativeMock.mockResolvedValue(null)
  openInternallyMock.mockClear()
  openInternallyMock.mockResolvedValue('opened')
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  vi.restoreAllMocks()
})

async function mount(text: string, value: LocalLinkOptions): Promise<void> {
  await act(async () => {
    root.render(createElement(LocalLinkProvider, { value }, createElement(MarkdownTextV2, { text })))
  })
}

async function clickAndFlush(anchor: Element): Promise<MouseEvent> {
  const click = new MouseEvent('click', { bubbles: true, cancelable: true })
  await act(async () => {
    anchor.dispatchEvent(click)
    await Promise.resolve()
    await Promise.resolve()
    await Promise.resolve()
  })
  return click
}

describe('注入 onOpenLocal ⇒ 本地链接优先走右栏回调', () => {
  it('绝对 file:// 链接点击 → onOpenLocal，不调 openLocalFile', async () => {
    const onOpenLocal = vi.fn()
    await mount('[打开](file:///D:/apps/x.html)', { baseDirs: [], onOpenLocal })
    const anchor = container.querySelector('a')!
    const click = await clickAndFlush(anchor)

    expect(click.defaultPrevented).toBe(true)
    expect(onOpenLocal).toHaveBeenCalledWith('D:/apps/x.html')
    expect(openLocalFileMock).not.toHaveBeenCalled()
  })

  it('相对链接 → 解析后 onOpenLocal，不调内部预览 / 系统程序', async () => {
    resolveRelativeMock.mockResolvedValue('D:/repo/ops-x.html')
    const onOpenLocal = vi.fn()
    await mount('[打开](ops-x.html)', { baseDirs: ['D:/repo'], onOpenLocal })
    const anchor = container.querySelector('a')!
    await clickAndFlush(anchor)

    expect(resolveRelativeMock).toHaveBeenCalledWith('ops-x.html', ['D:/repo'])
    expect(onOpenLocal).toHaveBeenCalledWith('D:/repo/ops-x.html')
    expect(openInternallyMock).not.toHaveBeenCalled()
    expect(openLocalFileMock).not.toHaveBeenCalled()
  })

  it('右键「在浏览器中打开」= 显式外开，仍走 openLocalFile（不受 onOpenLocal 影响）', async () => {
    const onOpenLocal = vi.fn()
    await mount('[打开](file:///D:/apps/x.html)', { baseDirs: [], onOpenLocal })
    const anchor = container.querySelector('a')!
    await act(async () => {
      anchor.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true }))
    })
    const item = Array.from(document.querySelectorAll<HTMLElement>('.external-link-menu .ctx-menu-item'))
      .find((el) => el.textContent?.includes('在浏览器中打开'))
    expect(item).toBeTruthy()
    await act(async () => {
      item!.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }))
      await Promise.resolve(); await Promise.resolve()
    })

    expect(openLocalFileMock).toHaveBeenCalledWith('D:/apps/x.html')
    expect(onOpenLocal).not.toHaveBeenCalled()
  })
})

describe('未注入 onOpenLocal ⇒ 旧通道保持不变（回归）', () => {
  it('绝对 file:// → openLocalFile（系统默认程序）', async () => {
    await mount('[打开](file:///D:/apps/x.html)', { baseDirs: [] })
    await clickAndFlush(container.querySelector('a')!)
    expect(openLocalFileMock).toHaveBeenCalledWith('D:/apps/x.html')
  })

  it('相对 → openLocalFileInternally（opened 即止，不回落系统程序）', async () => {
    resolveRelativeMock.mockResolvedValue('D:/repo/ops-x.html')
    await mount('[打开](ops-x.html)', { baseDirs: ['D:/repo'] })
    await clickAndFlush(container.querySelector('a')!)
    expect(openInternallyMock).toHaveBeenCalledWith('D:/repo/ops-x.html')
    expect(openLocalFileMock).not.toHaveBeenCalled()
  })
})