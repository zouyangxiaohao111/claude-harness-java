// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, createElement } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { PreviewBody } from '../PreviewBody'
import type { StandalonePayload } from '@/utils/standalonePreview'

/**
 * `PreviewBody`：独立窗与右栏共用的唯一渲染体。
 *
 * <p><b>WHY（规则九）</b>：把 body 分支抽成一份后，必须钉住两类曾经出错的点：
 * 1) HTML 一律 `srcDoc` + 沙箱（**不含** allow-same-origin），绝不把 iframe.src 指向后端；
 * 2) 带 `item.url` 的 html 必须先取真实文本再进 srcDoc（旧实现渲染成**空 iframe**）。
 * 另外图片走 path→objectURL，必须在卸载时 revoke（内存泄漏）。
 */
const readFileMock = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/plugin-fs', () => ({ readFile: readFileMock }))
// 重预览组件只验证「被分派到」，避免拉入 pdfjs / univer 真依赖拖慢单测。
vi.mock('@/components/preview/PdfPreview', () => ({ PdfPreview: ({ url }: { url: string }) => createElement('div', { 'data-testid': 'pdf', 'data-url': url }) }))
vi.mock('@/components/preview/DocxPreview', () => ({ DocxPreview: () => createElement('div', { 'data-testid': 'docx' }) }))
vi.mock('@/components/preview/ExcelPreview', () => ({ ExcelPreview: () => createElement('div', { 'data-testid': 'xlsx' }) }))
vi.mock('@/markdown/vendor/renderer', () => ({ MarkdownTextV2: ({ text }: { text: string }) => createElement('div', { 'data-testid': 'md' }, text) }))

let container: HTMLDivElement
let root: Root
let createSpy: ReturnType<typeof vi.fn>
let revokeSpy: ReturnType<typeof vi.fn>

const flush = async () => {
  await act(async () => {
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
  })
}

beforeEach(() => {
  ;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  createSpy = vi.fn(() => 'blob:mock')
  revokeSpy = vi.fn()
  ;(URL as unknown as { createObjectURL: unknown }).createObjectURL = createSpy
  ;(URL as unknown as { revokeObjectURL: unknown }).revokeObjectURL = revokeSpy
  readFileMock.mockReset()
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

function mount(payload: StandalonePayload | null) {
  act(() => { root.render(createElement(PreviewBody, { payload })) })
}

describe('PreviewBody · html', () => {
  it('内联 code → srcDoc 沙箱，且不含 allow-same-origin', () => {
    mount({ type: 'html', title: 't', code: '<h1>hi</h1>' })
    const frame = container.querySelector('iframe') as HTMLIFrameElement
    expect(frame).toBeTruthy()
    expect(frame.getAttribute('srcdoc')).toBe('<h1>hi</h1>')
    expect(frame.getAttribute('sandbox')).not.toContain('allow-same-origin')
    expect(container.querySelector('[data-testid="preview-body"]')).toBeTruthy()
  })

  it('带 item.url → fetch 真实文本进 srcDoc（不再是空 iframe）', async () => {
    const body = '<p>from-url</p>'
    const fetchSpy = vi.fn(async () => ({ ok: true, arrayBuffer: async () => new TextEncoder().encode(body).buffer }))
    vi.stubGlobal('fetch', fetchSpy)
    mount({ type: 'html', title: 't', item: { url: '/attachments/content/SID/9', filename: 'a.html' } })
    await flush()

    const frame = container.querySelector('iframe') as HTMLIFrameElement
    expect(frame.getAttribute('srcdoc')).toBe(body)
    expect(fetchSpy).toHaveBeenCalled()
  })
})

describe('PreviewBody · 各格式分派', () => {
  it('text → pre.stand-text', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => ({ ok: true, arrayBuffer: async () => new TextEncoder().encode('hello').buffer })))
    mount({ type: 'text', title: 't', item: { url: '/x' } })
    await flush()
    expect(container.querySelector('pre.stand-text')?.textContent).toBe('hello')
  })

  it('markdown → MarkdownTextV2', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => ({ ok: true, arrayBuffer: async () => new TextEncoder().encode('# 标题').buffer })))
    mount({ type: 'markdown', title: 't', item: { url: '/x' } })
    await flush()
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('# 标题')
  })

  it('pdf → PdfPreview(url)', async () => {
    mount({ type: 'pdf', title: 't', item: { url: '/attachments/content/SID/9' } })
    await flush()
    const pdf = container.querySelector('[data-testid="pdf"]')
    expect(pdf).toBeTruthy()
    expect(pdf!.getAttribute('data-url')).toContain('/attachments/content/SID/9')
  })

  it('docx（base64）→ DocxPreview', async () => {
    mount({ type: 'docx', title: 't', item: { base64: btoa('abc'), mediaType: 'application/octet-stream' } })
    await flush()
    expect(container.querySelector('[data-testid="docx"]')).toBeTruthy()
  })

  it('无源 file → 错误提示', () => {
    mount({ type: 'file', title: 't', item: { filename: 'a' } })
    expect(container.querySelector('.rp-err')).toBeTruthy()
  })
})

describe('PreviewBody · objectURL 释放', () => {
  it('图片 path → 卸载时 revokeObjectURL', async () => {
    readFileMock.mockResolvedValue(new Uint8Array([1, 2, 3]))
    mount({ type: 'image', title: 'p', item: { path: 'D:/a/p.png', mediaType: 'image/png' } })
    await flush()
    const img = container.querySelector('img') as HTMLImageElement
    expect(img?.getAttribute('src')).toBe('blob:mock')

    act(() => root.unmount())
    root = createRoot(container) // afterEach 还要卸载一次空树
    expect(revokeSpy).toHaveBeenCalledWith('blob:mock')
  })
})