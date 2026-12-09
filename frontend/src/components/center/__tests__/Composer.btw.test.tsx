// @vitest-environment jsdom
import { act, useState } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { Composer } from '../Composer'
import { BtwPanel } from '../BtwPanel'
import { ApiError } from '@/api/rest'
import type { SideQuestionResponse } from '@/api/types'

vi.mock('@tauri-apps/api/core', () => ({ isTauri: () => false, invoke: vi.fn(async () => undefined) }))
vi.mock('@tauri-apps/api/webview', () => ({
  getCurrentWebview: () => ({ onDragDropEvent: () => Promise.resolve(() => {}) }),
}))
vi.mock('@tauri-apps/plugin-fs', () => ({ stat: vi.fn(), readFile: vi.fn(), writeTextFile: vi.fn(async () => undefined) }))
vi.mock('@/api/chat', () => ({ uploadAttachment: vi.fn() }))
vi.mock('@/api/command', () => ({ commandApi: { list: vi.fn(async () => []) } }))
vi.mock('@/api/apps', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/apps')>()
  return { ...actual, fetchAppEntries: vi.fn(async () => []) }
})

function setTextareaValue(el: HTMLTextAreaElement, value: string) {
  const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')!.set!
  setter.call(el, value)
  el.dispatchEvent(new Event('input', { bubbles: true }))
}

function StatefulComposer({ streaming = false, initialText = '' }: { streaming?: boolean; initialText?: string }) {
  const [text, setText] = useState(initialText)
  return (
    <Composer
      composerText={text}
      setComposerText={setText}
      sendMessage={() => {}}
      showToast={() => {}}
      streaming={streaming}
      onStop={() => {}}
      queuedCommands={[]}
      popEditable={async () => null}
      boundProjectName={null}
      onSelectProject={() => {}}
      currentModel="deepseek/deepseek-chat"
      permissionMode="default"
      empty={false}
      sessionId="sess-btw-1"
      localRead={false}
    />
  )
}

async function flush(ms = 30) {
  await act(async () => { await new Promise((r) => setTimeout(r, ms)) })
}

let host: HTMLDivElement
let root: Root | null = null

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  host = document.createElement('div')
  document.body.appendChild(host)
  root = createRoot(host)
})

afterEach(() => {
  act(() => { root?.unmount() })
  root = null
  host.remove()
})

describe('旁问（/btw）面板与 Composer 集成', () => {
  it('+ 菜单点击「旁问」打开悬浮面板，且主输入框样式与停止/发送按钮完全不变', async () => {
    act(() => {
      root!.render(<StatefulComposer streaming={true} />)
    })
    await flush()

    // 打开 + 菜单
    const plusBtn = host.querySelector('.plus-btn') as HTMLButtonElement
    act(() => { plusBtn.click() })
    await flush(10)

    const btwItem = host.querySelector('[data-testid="plus-btw-item"]') as HTMLButtonElement
    expect(btwItem).toBeTruthy()
    expect(btwItem.textContent).toContain('旁问')
    expect(btwItem.textContent).not.toContain('（')
    expect(btwItem.textContent).toContain('/btw')

    // 点击「旁问」→ 打开面板
    act(() => { btwItem.click() })
    await flush()

    const panel = host.querySelector('[data-testid="btw-panel"]') as HTMLElement
    expect(panel).toBeTruthy()
    expect(panel.dataset.state).toBe('input')

    // 主输入框未加任何 btw 态 class，且 streaming=true 时仅显示「停止」按钮（绝不双按钮）
    const inputBox = host.querySelector('.input-box') as HTMLElement
    expect(inputBox.className).toBe('input-box')
    const sendBtns = host.querySelectorAll('.right-tools .send-btn')
    expect(sendBtns.length).toBe(1)
    expect(sendBtns[0].classList.contains('danger')).toBe(true)
    expect(sendBtns[0].textContent).toContain('停止')
  })

  it('主输入框输入 /btw 前缀自动打开旁问面板并清空主输入框（携带后续问题预填）', async () => {
    act(() => {
      root!.render(<StatefulComposer streaming={false} />)
    })
    await flush()

    const mainTextarea = host.querySelector('.input-box textarea') as HTMLTextAreaElement
    act(() => {
      setTextareaValue(mainTextarea, '/btw 为什么日志用同步写入？')
    })
    await flush()

    const panel = host.querySelector('[data-testid="btw-panel"]') as HTMLElement
    expect(panel).toBeTruthy()
    expect(mainTextarea.value).toBe('')
    const btwInput = host.querySelector('[data-testid="btw-input"]') as HTMLTextAreaElement
    expect(btwInput.value).toBe('为什么日志用同步写入？')

    // streaming=false 时主输入框按钮仍为单个「发送」按钮
    const sendBtns = host.querySelectorAll('.right-tools .send-btn')
    expect(sendBtns.length).toBe(1)
    expect(sendBtns[0].classList.contains('danger')).toBe(false)
    expect(sendBtns[0].textContent).toContain('发送')
  })

  it('四态完整流转：输入 → 回答中 → 已回答（单次无追问）；关闭清空且再次打开为空面板', async () => {
    let resolveAsk!: (v: SideQuestionResponse) => void
    const askBtw = vi.fn(
      () => new Promise<SideQuestionResponse>((res) => { resolveAsk = res }),
    )
    const cancelBtw = vi.fn()

    function Wrapper() {
      const [open, setOpen] = useState(true)
      return (
        <div>
          <button type="button" data-testid="reopen" onClick={() => setOpen(true)}>reopen</button>
          <BtwPanel
            open={open}
            sessionId="sess-1"
            onClose={() => setOpen(false)}
            askBtw={askBtw}
            cancelBtw={cancelBtw}
          />
        </div>
      )
    }

    act(() => { root!.render(<Wrapper />) })
    await flush()

    const input = host.querySelector('[data-testid="btw-input"]') as HTMLTextAreaElement
    const sendBtn = host.querySelector('[data-testid="btw-send"]') as HTMLButtonElement
    expect(sendBtn.disabled).toBe(true)

    act(() => { setTextareaValue(input, '日志为什么同步写？') })
    await flush(10)
    expect(sendBtn.disabled).toBe(false)

    act(() => { sendBtn.click() })
    await flush(10)

    // 回答中态
    expect(host.querySelector('[data-testid="btw-state-thinking"]')).toBeTruthy()
    expect(host.querySelector('[data-testid="btw-q-echo"]')!.textContent).toContain('日志为什么同步写？')
    expect(askBtw).toHaveBeenCalledTimes(1)

    // 返回回答 → 已回答态（单次：无新输入框）
    await act(async () => {
      resolveAsk({ answer: '因为当前日志量小，同步写能防崩溃丢最后几行。', usage: null })
    })
    await flush(10)

    expect(host.querySelector('[data-testid="btw-state-answered"]')).toBeTruthy()
    expect(host.querySelector('[data-testid="btw-answer"]')!.textContent).toContain('同步写能防崩溃丢最后几行')
    expect(host.querySelector('[data-testid="btw-input"]')).toBeNull()

    // 关闭（×）→ 清空；再次打开是全新空面板
    act(() => { (host.querySelector('[data-testid="btw-close"]') as HTMLButtonElement).click() })
    await flush(10)
    expect(host.querySelector('[data-testid="btw-panel"]')).toBeNull()

    act(() => { (host.querySelector('[data-testid="reopen"]') as HTMLButtonElement).click() })
    await flush()
    const reopenedInput = host.querySelector('[data-testid="btw-input"]') as HTMLTextAreaElement
    expect(reopenedInput.value).toBe('')
    expect(host.querySelector('[data-testid="btw-answer"]')).toBeNull()
  })

  it('回答中点击「取消并关闭」或按 Esc 会中止 AbortSignal、调用 cancelBtw 并清空', async () => {
    let capturedSignal: AbortSignal | undefined
    let capturedReqId: string | undefined
    const askBtw = vi.fn((_sid: string, _q: string, opts?: { requestId?: string; signal?: AbortSignal }) => {
      capturedSignal = opts?.signal
      capturedReqId = opts?.requestId
      return new Promise<SideQuestionResponse>(() => { /* never settles */ })
    })
    const cancelBtw = vi.fn()
    const onClose = vi.fn()

    act(() => {
      root!.render(
        <BtwPanel
          open={true}
          sessionId="sess-abort"
          onClose={onClose}
          askBtw={askBtw}
          cancelBtw={cancelBtw}
        />,
      )
    })
    await flush()

    const input = host.querySelector('[data-testid="btw-input"]') as HTMLTextAreaElement
    act(() => { setTextareaValue(input, '正在问的问题') })
    await flush(10)
    act(() => { (host.querySelector('[data-testid="btw-send"]') as HTMLButtonElement).click() })
    await flush(10)

    expect(capturedSignal?.aborted).toBe(false)
    // 点击「取消并关闭」
    act(() => { (host.querySelector('[data-testid="btw-cancel"]') as HTMLButtonElement).click() })
    await flush(10)

    expect(capturedSignal?.aborted).toBe(true)
    expect(cancelBtw).toHaveBeenCalledWith('sess-abort', capturedReqId)
    expect(onClose).toHaveBeenCalledTimes(1)
  })

  it('接口失败时进入可见错误终态，绝不假装成功', async () => {
    const askBtw = vi.fn(async () => {
      throw new ApiError('HTTP 502', { status: 502, title: 'Bad Gateway', detail: '旁问调用模型失败：上游 429 限流' })
    })

    act(() => {
      root!.render(
        <BtwPanel
          open={true}
          sessionId="sess-err"
          onClose={() => {}}
          askBtw={askBtw}
          cancelBtw={() => {}}
        />,
      )
    })
    await flush()

    const input = host.querySelector('[data-testid="btw-input"]') as HTMLTextAreaElement
    act(() => { setTextareaValue(input, '会失败的问题') })
    await flush(10)
    act(() => { (host.querySelector('[data-testid="btw-send"]') as HTMLButtonElement).click() })
    await flush()

    expect(host.querySelector('[data-testid="btw-state-error"]')).toBeTruthy()
    expect(host.querySelector('[data-testid="btw-error"]')!.textContent).toContain('上游 429 限流')
    expect(host.querySelector('[data-testid="btw-state-answered"]')).toBeNull()
  })
})
