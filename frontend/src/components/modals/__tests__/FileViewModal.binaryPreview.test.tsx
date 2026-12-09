// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FileViewModal } from '../FileViewModal'
import { projectApi } from '@/api/projects'
import { openStandalone } from '@/utils/standalonePreview'

/**
 * [2026-12-08 右栏与预览双通道修复 · FileViewModal 二进制内嵌]
 *
 * <b>WHY（规则九）</b>：项目文件标签原先只读文本（`projectApi.file`），二进制被 App 分流到
 * 独立预览窗 ⇒ 右栏与独立窗双通道。修复后二进制在**同一右栏标签**内用项目 raw 端点 +
 * 既有渲染器（pdf.js / docx-preview / Univer / img）渲染，⛔ 绝不把二进制当文本调 file 接口。
 * 这里按格式逐个断言渲染器与「不调用文本接口」，并覆盖切换文件时旧响应不串到新文件。
 */

const previewState = vi.hoisted(() => ({
  current: { loading: false, url: null as string | null, bytes: null as Uint8Array | null, error: null as string | null },
}))

vi.mock('@/api/projects', () => ({ projectApi: { file: vi.fn(), write: vi.fn() } }))
vi.mock('@/utils/standalonePreview', () => ({
  openStandalone: vi.fn(),
  // 与真实实现同口径（只覆盖本文件用到的二进制扩展名）
  previewKindOfPath: (p: string) => {
    if (/\.docx$/i.test(p)) return 'docx'
    if (/\.xlsx$/i.test(p)) return 'xlsx'
    if (/\.pdf$/i.test(p)) return 'pdf'
    if (/\.(png|jpe?g|gif|webp)$/i.test(p)) return 'image'
    if (/\.(mp4|webm)$/i.test(p)) return 'video'
    if (/\.(mp3|wav)$/i.test(p)) return 'audio'
    return null
  },
}))
vi.mock('@/components/preview/usePreviewContent', () => ({
  usePreviewContent: () => previewState.current,
}))
vi.mock('@/components/preview/PdfPreview', () => ({
  PdfPreview: ({ url }: { url: string }) => <div data-testid="pdf-preview" data-url={url} />,
}))
vi.mock('@/components/preview/DocxPreview', () => ({
  DocxPreview: ({ bytes }: { bytes: Uint8Array | null }) => <div data-testid="docx-preview" data-bytes={bytes ? '1' : '0'} />,
}))
vi.mock('@/components/preview/ExcelPreview', () => ({
  ExcelPreview: ({ bytes }: { bytes: Uint8Array | null }) => <div data-testid="excel-preview" data-bytes={bytes ? '1' : '0'} />,
}))
vi.mock('@/utils/monaco', () => ({
  monaco: { editor: { create: vi.fn(() => ({ getValue: () => '', setValue: vi.fn(), updateOptions: vi.fn(), dispose: vi.fn() })) } },
  monacoLangOf: () => 'text',
  MONACO_COMMON_OPTS: {},
}))

let container: HTMLDivElement
let root: Root

function show(filePath: string) {
  act(() => { root.render(<FileViewModal embedded projectId="p1" path={filePath} close={() => {}} />) })
}
async function flush() {
  await act(async () => { await Promise.resolve(); await Promise.resolve() })
}
const txt = () => container.textContent ?? ''
const button = (text: string) =>
  Array.from(container.querySelectorAll('button')).find((b) => (b.textContent ?? '').includes(text)) as HTMLButtonElement | undefined

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  localStorage.clear()
  previewState.current = { loading: false, url: null, bytes: null, error: null }
  vi.mocked(projectApi.file).mockReset()
  vi.mocked(projectApi.file).mockResolvedValue({ content: '# 文本', size: 4 } as never)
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

describe('[2026-12-08] FileViewModal 二进制预览：内嵌渲染，不调用文本接口', () => {
  it('⭐ docx / pdf / xlsx / 图片：正确渲染器出现，projectApi.file 0 次，且无编辑入口', async () => {
    const cases: Array<[string, string, () => HTMLElement | null]> = [
      ['交付/方案.docx', 'docx-preview', () => container.querySelector('[data-testid="docx-preview"]')],
      ['交付/报告.pdf', 'pdf-preview', () => container.querySelector('[data-testid="pdf-preview"]')],
      ['交付/数据.xlsx', 'excel-preview', () => container.querySelector('[data-testid="excel-preview"]')],
      ['交付/现场.png', 'img', () => container.querySelector('img.file-view-img')],
    ]
    for (const [filePath, testId, find] of cases) {
      const kind = testId.split('-')[0]
      previewState.current = testId === 'img'
        ? { loading: false, url: 'blob:image', bytes: null, error: null }
        : kind === 'pdf'
          ? { loading: false, url: 'http://localhost/api/v1/projects/p1/raw?path=x', bytes: null, error: null }
          : { loading: false, url: null, bytes: new Uint8Array([1, 2, 3]), error: null }
      show(filePath)
      await flush()
      const el = find()
      expect(el, `${filePath} 应渲染 ${testId}`).not.toBeNull()
      if (testId === 'img') expect((el as HTMLImageElement).getAttribute('src')).toBe('blob:image')
      if (testId === 'docx-preview' || testId === 'excel-preview') expect(el!.getAttribute('data-bytes')).toBe('1')
      expect(projectApi.file, `${filePath} 不得调用文本 file 接口`).not.toHaveBeenCalled()
      expect(button('编辑'), '二进制不给编辑入口').toBeUndefined()
      expect(button('保存')).toBeUndefined()
    }
    expect(openStandalone).not.toHaveBeenCalled()
  })

  it('视频/音频走内嵌 <video>/<audio>，同样不调用文本接口', async () => {
    previewState.current = { loading: false, url: 'blob:video', bytes: null, error: null }
    show('交付/演示.mp4')
    await flush()
    expect(container.querySelector('video.file-view-video')?.getAttribute('src')).toBe('blob:video')

    previewState.current = { loading: false, url: 'blob:audio', bytes: null, error: null }
    show('交付/录音.mp3')
    await flush()
    expect(container.querySelector('audio.file-view-audio')?.getAttribute('src')).toBe('blob:audio')
    expect(projectApi.file).not.toHaveBeenCalled()
  })

  it('加载中/失败按 usePreviewContent 口径提示，不误渲染旧格式', async () => {
    previewState.current = { loading: true, url: null, bytes: null, error: null }
    show('交付/报告.pdf')
    await flush()
    expect(txt()).toContain('加载中…')
    expect(container.querySelector('[data-testid="pdf-preview"]')).toBeNull()

    previewState.current = { loading: false, url: null, bytes: null, error: 'HTTP 500' }
    show('交付/报告.pdf')
    await flush()
    expect(txt()).toContain('HTTP 500')
    expect(container.querySelector('[data-testid="pdf-preview"]')).toBeNull()
  })

  it('⭐ 文本 → 二进制切换：二进制不调用 file；旧文本读取晚到也不串进二进制标签', async () => {
    let resolveText!: (v: { content: string; size: number }) => void
    vi.mocked(projectApi.file).mockImplementation(() => new Promise((r) => { resolveText = r }) as never)

    show('src/a.md')
    await flush()
    expect(projectApi.file).toHaveBeenCalledTimes(1)

    previewState.current = { loading: false, url: null, bytes: new Uint8Array([9]), error: null }
    show('交付/方案.docx')
    await flush()
    expect(projectApi.file, '切到二进制后不得再请求文本接口').toHaveBeenCalledTimes(1)
    expect(vi.mocked(projectApi.file).mock.calls[0][1]).toBe('src/a.md')
    expect(container.querySelector('[data-testid="docx-preview"]')).not.toBeNull()

    // 旧文本读取此刻才返回：不得覆盖当前二进制标签
    await act(async () => { resolveText({ content: '晚到的 A 文本', size: 8 }); await Promise.resolve(); await Promise.resolve() })
    expect(container.querySelector('[data-testid="docx-preview"]'), '晚到文本不得替换二进制内容').not.toBeNull()
    expect(txt()).not.toContain('晚到的 A 文本')
  })
})