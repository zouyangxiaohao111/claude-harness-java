// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FileViewModal } from '../FileViewModal'
import { projectApi } from '@/api/projects'
import { openStandalone } from '@/utils/standalonePreview'

/**
 * [2026-12-08 右栏与预览双通道修复 · HTML 默认沙箱预览]
 *
 * <b>WHY（规则九）</b>：项目 HTML 原先默认是 Monaco 源码，「运行」会关闭标签并开独立窗 ⇒
 * 右栏 + 独立窗双通道。修复后默认在右栏内用 sandbox iframe（srcDoc）预览，源码/编辑仍在
 * 同一标签内切换；不再有「运行」独立窗入口。沙箱沿用 ArtifactDock 口径（不加 allow-same-origin）。
 */

const monacoState = vi.hoisted(() => ({
  created: [] as Array<{ value: string; getValue: () => string; setValue: (v: string) => void;
    updateOptions: ReturnType<typeof vi.fn>; dispose: ReturnType<typeof vi.fn>; opts: Record<string, unknown> }>,
}))

vi.mock('@/api/projects', () => ({ projectApi: { file: vi.fn(), write: vi.fn(async () => undefined) } }))
vi.mock('@/utils/standalonePreview', () => ({
  openStandalone: vi.fn(),
  previewKindOfPath: () => null,
}))
vi.mock('@/utils/monaco', () => ({
  monaco: {
    editor: {
      create: vi.fn((_el: HTMLElement, opts: Record<string, unknown>) => {
        const ed = {
          value: String(opts.value ?? ''),
          getValue() { return ed.value },
          setValue(v: string) { ed.value = v },
          updateOptions: vi.fn(),
          dispose: vi.fn(),
          opts,
        }
        monacoState.created.push(ed)
        return ed
      }),
    },
  },
  monacoLangOf: () => 'html',
  MONACO_COMMON_OPTS: {},
}))

const HTML = '<!doctype html><html><body><h1>仪表盘</h1></body></html>'

let container: HTMLDivElement
let root: Root

function show(filePath = 'web/页面.html') {
  act(() => { root.render(<FileViewModal embedded projectId="p1" path={filePath} close={() => {}} />) })
}
async function flush() {
  await act(async () => { await Promise.resolve(); await Promise.resolve() })
}
const modeBtn = (text: string) =>
  Array.from(container.querySelectorAll<HTMLButtonElement>('.artifact-mode-btn')).find((b) => (b.textContent ?? '').includes(text))
const button = (text: string) =>
  Array.from(container.querySelectorAll('button')).find((b) => (b.textContent ?? '').includes(text)) as HTMLButtonElement | undefined

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  monacoState.created.length = 0
  vi.mocked(projectApi.file).mockReset()
  vi.mocked(projectApi.file).mockResolvedValue({ content: HTML, size: HTML.length } as never)
  vi.mocked(projectApi.write).mockClear()
  vi.mocked(openStandalone).mockClear()
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => { root.unmount() })
  container.remove()
  vi.clearAllMocks()
})

describe('[2026-12-08] 项目 HTML 默认沙箱预览（源码/编辑不换通道）', () => {
  it('⭐ 默认渲染 sandbox iframe（srcDoc=文件内容），不挂 Monaco，无「运行」独立窗', async () => {
    show()
    await flush()

    const frame = container.querySelector('iframe.file-view-frame') as HTMLIFrameElement
    expect(frame, '默认必须是 iframe 预览').not.toBeNull()
    expect(frame.getAttribute('sandbox'), '沙箱不加 allow-same-origin').toBe('allow-scripts allow-modals allow-forms allow-popups')
    expect(frame.getAttribute('srcdoc')).toContain('仪表盘')
    expect(container.querySelector('.monaco-box'), '预览态不挂 Monaco').toBeNull()
    expect(button('运行'), '不得再留「运行」独立窗入口').toBeUndefined()
    expect(openStandalone, 'HTML 预览不得开独立窗').not.toHaveBeenCalled()
    // 三态仍在：预览 / 源码 + 编辑
    expect(modeBtn('预览')).toBeTruthy()
    expect(modeBtn('源码')).toBeTruthy()
    expect(button('编辑')).toBeTruthy()
  })

  it('⭐ 切「源码」→ Monaco；切回「预览」→ iframe 重新出现', async () => {
    show()
    await flush()

    act(() => { modeBtn('源码')!.click() })
    await flush()
    expect(container.querySelector('iframe.file-view-frame'), '源码态不渲染 iframe').toBeNull()
    expect(container.querySelector('.monaco-box'), '源码态挂 Monaco').not.toBeNull()
    expect(monacoState.created.length).toBe(1)
    expect(monacoState.created[0].opts.readOnly, '源码只读').toBe(true)

    act(() => { modeBtn('预览')!.click() })
    await flush()
    expect(container.querySelector('iframe.file-view-frame')).not.toBeNull()
    expect(container.querySelector('.monaco-box')).toBeNull()
  })

  it('⭐ 编辑模式：Monaco 可写，保存写回项目并回预览', async () => {
    show()
    await flush()

    act(() => { button('编辑')!.click() })
    await flush()
    expect(monacoState.created.length).toBe(1)
    expect(monacoState.created[0].opts.readOnly, '编辑态必须可写').toBe(false)

    act(() => { monacoState.created[0].value = '<h1>改后</h1>' })
    act(() => { button('保存')!.click() })
    await flush()

    expect(vi.mocked(projectApi.write).mock.calls[0]).toEqual(['p1', 'web/页面.html', '<h1>改后</h1>'])
    expect(container.querySelector('iframe.file-view-frame')).not.toBeNull()
    expect(openStandalone).not.toHaveBeenCalled()
  })

  it('编辑取消：丢弃改动回到 iframe 预览，不写回', async () => {
    show()
    await flush()

    act(() => { button('编辑')!.click() })
    await flush()
    act(() => { monacoState.created[0].value = 'changed' })
    act(() => { button('取消')!.click() })
    await flush()

    expect(projectApi.write).not.toHaveBeenCalled()
    expect(container.querySelector('iframe.file-view-frame')).not.toBeNull()
  })
})