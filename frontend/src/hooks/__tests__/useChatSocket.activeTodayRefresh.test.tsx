// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Client } from '@stomp/stompjs'
import { useChatStore } from '@/stores/chatStore'
import { useChatSocket } from '@/hooks/useChatSocket'

/**
 * ⭐ [active-today 重启主动补齐 2026-11-29] 用户要求「每次重启，主动做一次」。
 *
 * <p>三个入口（首开 / 后端重启 → WS 重连 / 切会话 rebuild）都汇到同一个 {@code onConnect}：
 * 连接建立即**立即**拉一次 active-today（⛔ 不等 30s 定时器），拉取完成后再建 known
 * status/permission 订阅；失败沿用当前名单继续订阅；连续 onConnect 丢弃过期响应。
 *
 * <p>手法：只 mock 传输层（{@code createSocketClient}），驱动真 hook 的 onConnect。
 */

const fakeClient = vi.hoisted(() => {
  const subscriptions: Array<{ destination: string; cb: (msg: { body: string }) => void; unsubscribed: boolean }> = []
  return {
    subscriptions,
    connected: true,
    onConnect: null as null | (() => void),
    onDisconnect: null as null | (() => void),
    onWebSocketClose: null as null | (() => void),
    activate: () => {},
    deactivate: async () => {},
    publish: () => {},
    subscribe: (destination: string, cb: (msg: { body: string }) => void) => {
      const rec = { destination, cb, unsubscribed: false }
      subscriptions.push(rec)
      return { id: String(subscriptions.length), unsubscribe: () => { rec.unsubscribed = true } }
    },
  }
})

vi.mock('@/api/socket', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/socket')>()
  return { ...actual, createSocketClient: () => fakeClient as unknown as Client }
})
vi.mock('@/api/chat', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/chat')>()
  return { ...actual, chatApi: { ...actual.chatApi, sessionRunning: vi.fn(async () => ({ running: false })) } }
})
vi.mock('@/api/sessions', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/sessions')>()
  return { ...actual, sessionApi: { ...actual.sessionApi, state: vi.fn(async () => ({ pendingPermissions: [] })) } }
})

const SID = 'sess-current'

function Host({ fetchActiveToday }: { fetchActiveToday: () => Promise<string[] | null> }) {
  useChatSocket(SID, {}, undefined, undefined, undefined, undefined, undefined, undefined,
    [SID], undefined, fetchActiveToday)
  return null
}

function topics(): string[] {
  return fakeClient.subscriptions.map((s) => s.destination)
}

async function flush() {
  await act(async () => {
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
  })
}

let container: HTMLDivElement | undefined
let root: Root | undefined

beforeEach(() => {
  fakeClient.subscriptions.length = 0
  fakeClient.onConnect = null
  fakeClient.onDisconnect = null
  fakeClient.onWebSocketClose = null
  useChatStore.setState({ sessions: [], serverRunning: {}, streams: {}, messages: {}, streamOrder: {} } as never)
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
})

afterEach(() => {
  if (root) act(() => root!.unmount())
  container?.remove()
  container = undefined
  root = undefined
})

describe('[active-today] onConnect 立即拉取并重建 known 订阅', () => {
  it('连接建立即拉一次；返回的「今日活跃」会话被订阅 status + permission，当前会话保留', async () => {
    const fetchActiveToday = vi.fn(async () => ['sess-today-active'])
    act(() => { root!.render(<Host fetchActiveToday={fetchActiveToday} />) })
    act(() => { fakeClient.onConnect?.() })
    await flush()

    expect(fetchActiveToday).toHaveBeenCalledTimes(1)
    expect(topics()).toContain(`/topic/sessions/${SID}/status`)
    expect(topics()).toContain(`/topic/sessions/sess-today-active/status`)
    expect(topics()).toContain(`/topic/sessions/sess-today-active/permission-requests`)
  })

  it('拉取失败 ⇒ 沿用当前名单继续订阅（不因一次失败一个都不订）', async () => {
    const fetchActiveToday = vi.fn(async () => null)
    act(() => { root!.render(<Host fetchActiveToday={fetchActiveToday} />) })
    act(() => { fakeClient.onConnect?.() })
    await flush()

    expect(fetchActiveToday).toHaveBeenCalledTimes(1)
    expect(topics()).toContain(`/topic/sessions/${SID}/status`)
  })

  it('连续 onConnect：先发的响应后到 ⇒ 丢弃，不用旧名单覆盖新名单', async () => {
    let resolveFirst!: (v: string[]) => void
    let resolveSecond!: (v: string[]) => void
    const fetchActiveToday = vi.fn()
      .mockImplementationOnce(() => new Promise<string[]>((r) => { resolveFirst = r }))
      .mockImplementationOnce(() => new Promise<string[]>((r) => { resolveSecond = r }))

    act(() => { root!.render(<Host fetchActiveToday={fetchActiveToday} />) })
    act(() => { fakeClient.onConnect?.() })
    act(() => { fakeClient.onConnect?.() })

    await act(async () => { resolveSecond(['sess-new']); await Promise.resolve(); await Promise.resolve() })
    await act(async () => { resolveFirst(['sess-old']); await Promise.resolve(); await Promise.resolve() })

    expect(topics()).toContain('/topic/sessions/sess-new/status')
    expect(topics()).not.toContain('/topic/sessions/sess-old/status')
  })
})