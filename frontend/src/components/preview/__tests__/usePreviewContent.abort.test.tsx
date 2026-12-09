// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, createElement } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { usePreviewContent } from '../usePreviewContent'
import type { StandalonePayload } from '@/utils/standalonePreview'

/**
 * `usePreviewContent` 的在途请求治理。
 *
 * <p><b>WHY（规则九）</b>：切标签/关标签会让 effect 重跑或卸载，旧 fetch 若晚到并写入
 * 状态，就会把 A 资源的内容贴到 B 资源上（跨源串台）。这里钉住两点：
 * 1) 卸载时 abort 在途 fetch（signal.aborted）；
 * 2) 切源后旧请求晚到，不得覆盖新结果（stale guard）。
 */
function Harness({ payload }: { payload: StandalonePayload }) {
  const c = usePreviewContent(payload)
  return createElement('div', { 'data-testid': 'state' }, `${c.loading}|${c.code ?? ''}|${c.error ?? ''}`)
}

let container: HTMLDivElement
let root: Root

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
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('usePreviewContent · 在途请求', () => {
  it('卸载时 abort 在途 fetch', async () => {
    let capturedSignal: AbortSignal | undefined
    vi.stubGlobal('fetch', vi.fn((_url: string, init?: { signal?: AbortSignal }) => {
      capturedSignal = init?.signal
      return new Promise(() => {}) // 永不结算：模拟在途请求
    }))
    act(() => root.render(createElement(Harness, { payload: { type: 'text', title: 't', item: { url: '/x' } } })))
    await flush()

    expect(capturedSignal).toBeTruthy()
    expect(capturedSignal!.aborted).toBe(false)
    act(() => root.unmount())
    expect(capturedSignal!.aborted).toBe(true)
    root = createRoot(container) // afterEach 还要再卸载一次
  })

  it('切换源后旧请求晚到，不覆盖新结果（stale guard）', async () => {
    let resolveOld: ((v: unknown) => void) | undefined
    const oldPending = new Promise((r) => { resolveOld = r })
    vi.stubGlobal('fetch', vi.fn((url: string) => {
      if (String(url).includes('/old')) return oldPending
      return Promise.resolve({ ok: true, arrayBuffer: async () => new TextEncoder().encode('NEW').buffer })
    }))

    act(() => root.render(createElement(Harness, { payload: { type: 'text', title: 'A', item: { url: '/old' } } })))
    await flush()
    act(() => root.render(createElement(Harness, { payload: { type: 'text', title: 'B', item: { url: '/new' } } })))
    await flush()
    expect(container.textContent, '新结果先到').toContain('NEW')

    // 旧请求此刻才结算：cancelled 已置位 ⇒ 不得覆盖 NEW
    await act(async () => {
      resolveOld!({ ok: true, arrayBuffer: async () => new TextEncoder().encode('OLD').buffer })
      await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
    })
    expect(container.textContent).toContain('NEW')
    expect(container.textContent).not.toContain('OLD')
  })
})