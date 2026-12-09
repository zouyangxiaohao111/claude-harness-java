// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, createElement } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { usePreviewContent } from '../usePreviewContent'
import { readFile } from '@tauri-apps/plugin-fs'
import type { StandalonePayload } from '@/utils/standalonePreview'

/**
 * [2026-12-08 右栏预览收口] `usePreviewContent` 的异步竞态与对象 URL 生命周期。
 *
 * <p><b>WHY（规则九）</b>：本地 path 源（图片/音视频/字节文件）读盘、fetch 都是异步的。
 * 用户切标签 / 关标签会先执行 cleanup，若晚到的结果仍 `createObjectURL`，cleanup 已经跑过
 * ⇒ 没有任何人 revoke（内存泄漏）；`setBytes` 晚到还会把 A 的字节贴到 B 上（串源）。
 * 这里钉住正确语义：**只看未取消才创建 URL / 写状态；创建出的 URL 最终恰好回收一次**。
 * 同时钉住项目图片/音视频：后端 raw 恒为 octet-stream，前端必须按 path 取明确 MIME 再建 Blob URL。
 */
vi.mock('@tauri-apps/plugin-fs', () => ({ readFile: vi.fn() }))

const readFileMock = vi.mocked(readFile)

function Harness({ payload }: { payload: StandalonePayload }) {
  const c = usePreviewContent(payload)
  const bytesText = c.bytes ? `${c.bytes.length}:${c.bytes[0]}` : 'none'
  return createElement('div', { 'data-testid': 'state' }, `${c.loading}|${c.url ?? ''}|${bytesText}|${c.error ?? ''}`)
}

let container: HTMLDivElement
let root: Root
let createSpy: ReturnType<typeof vi.fn>
let revokeSpy: ReturnType<typeof vi.fn>
const originalCreate = URL.createObjectURL
const originalRevoke = URL.revokeObjectURL

const flush = async () => {
  await act(async () => {
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
  })
}
const state = () => container.querySelector('[data-testid="state"]')?.textContent ?? ''

function mount(payload: StandalonePayload) {
  act(() => { root.render(createElement(Harness, { payload })) })
}

beforeEach(() => {
  ;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  createSpy = vi.fn(() => 'blob:mock')
  revokeSpy = vi.fn()
  Object.defineProperty(URL, 'createObjectURL', { value: createSpy, configurable: true })
  Object.defineProperty(URL, 'revokeObjectURL', { value: revokeSpy, configurable: true })
  readFileMock.mockReset()
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  Object.defineProperty(URL, 'createObjectURL', { value: originalCreate, configurable: true })
  Object.defineProperty(URL, 'revokeObjectURL', { value: originalRevoke, configurable: true })
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('usePreviewContent · 本地 path 晚到读盘', () => {
  it('卸载后晚到的读盘结果不得 createObjectURL（否则无人 revoke）', async () => {
    let resolveRead: (v: Uint8Array) => void = () => {}
    readFileMock.mockReturnValueOnce(new Promise<Uint8Array>((r) => { resolveRead = r }) as never)

    mount({ type: 'image', title: 'x', item: { filename: 'x.png', path: '/tmp/x.png', mediaType: 'image/png' } })
    await flush()
    act(() => root.unmount()) // cleanup：cancelled=true，objUrl 仍为 null
    root = createRoot(container)

    await act(async () => {
      resolveRead(new Uint8Array([1, 2, 3]))
      await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    })

    expect(createSpy.mock.calls.length, '卸载后不得 createObjectURL').toBe(0)
  })

  it('换源后晚到的读盘结果不得 createObjectURL（旧源不再产生无人回收的 URL）', async () => {
    let resolveOld: (v: Uint8Array) => void = () => {}
    readFileMock
      .mockReturnValueOnce(new Promise<Uint8Array>((r) => { resolveOld = r }) as never)
      .mockResolvedValueOnce(new Uint8Array([9, 9]) as never)

    mount({ type: 'image', title: 'A', item: { filename: 'a.png', path: '/tmp/a.png', mediaType: 'image/png' } })
    await flush()
    // 旧源仍在读盘时切到 B
    mount({ type: 'image', title: 'B', item: { filename: 'b.png', path: '/tmp/b.png', mediaType: 'image/png' } })
    await flush()
    expect(createSpy).toHaveBeenCalledTimes(1) // 只有 B 建了 URL
    expect(state()).toContain('blob:mock')

    // A 此刻才读盘完成：cancelled 已置位 ⇒ 不得再建 URL
    await act(async () => {
      resolveOld(new Uint8Array([1, 2, 3]))
      await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    })
    expect(createSpy.mock.calls.length, '旧源晚到不得再创建 URL').toBe(1)
  })

  it('换源后晚到的字节不得覆盖新源（setBytes stale guard）', async () => {
    let resolveOld: (v: Uint8Array) => void = () => {}
    readFileMock.mockReturnValueOnce(new Promise<Uint8Array>((r) => { resolveOld = r }) as never)

    mount({ type: 'docx', title: 'A', item: { filename: 'a.docx', path: '/tmp/a.docx' } })
    await flush()
    // B 用 base64（同步源），先落定
    mount({ type: 'docx', title: 'B', item: { filename: 'b.docx', base64: btoa('C') } })
    await flush()
    expect(state(), 'B 字节已落定').toContain('1:67')

    await act(async () => {
      resolveOld(new Uint8Array([1, 2, 3]))
      await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    })
    expect(state(), '旧源晚到不得覆盖 B 的字节').toContain('1:67')
    expect(state()).not.toContain('3:1')
  })

  it('对象 URL 在换源与卸载时各回收一次', async () => {
    readFileMock.mockResolvedValue(new Uint8Array([7]) as never)

    mount({ type: 'image', title: 'A', item: { filename: 'a.png', path: '/tmp/a.png', mediaType: 'image/png' } })
    await flush()
    // 换源：cleanup 回收 A 的 URL，B 再建自己的 URL
    mount({ type: 'image', title: 'B', item: { filename: 'b.png', path: '/tmp/b.png', mediaType: 'image/png' } })
    await flush()

    act(() => root.unmount())
    root = createRoot(container)
    // 每个创建出的 blob 都必须 revoke；至少 A 与 B 各一次
    expect(revokeSpy.mock.calls.length).toBeGreaterThanOrEqual(2)
  })
})

describe('usePreviewContent · 项目二进制 MIME', () => {
  const bytesResponse = () => ({
    ok: true,
    arrayBuffer: async () => new Uint8Array([1, 2, 3]).buffer,
  })

  it('项目图片按 path 取明确 MIME 建 Blob URL（不再直接给 octet-stream 端点）', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => bytesResponse()))
    mount({ v: 1, type: 'image', title: 'p', project: { id: 'p1', path: '现场/照片.PNG' } })
    await flush()

    expect(createSpy).toHaveBeenCalledTimes(1)
    const blob = createSpy.mock.calls[0][0] as Blob
    expect(blob.type, 'PNG 必须声明 image/png').toBe('image/png')
    expect(state()).toContain('blob:mock')
  })

  it('项目视频/音频按 path 取明确 MIME', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => bytesResponse()))
    mount({ v: 1, type: 'video', title: 'v', project: { id: 'p1', path: '演示.MP4' } })
    await flush()
    expect((createSpy.mock.calls[0][0] as Blob).type).toBe('video/mp4')

    createSpy.mockClear()
    mount({ v: 1, type: 'audio', title: 'a', project: { id: 'p1', path: '录音.mp3' } })
    await flush()
    expect((createSpy.mock.calls[0][0] as Blob).type).toBe('audio/mpeg')
  })

  it('项目 PDF 仍走 raw 端点 URL（pdf.js 自解析，不建 Blob URL）', async () => {
    mount({ v: 1, type: 'pdf', title: 'p', project: { id: 'p1', path: '报告.pdf' } })
    await flush()
    expect(createSpy).not.toHaveBeenCalled()
    expect(state()).toContain('/projects/p1/raw')
  })
})