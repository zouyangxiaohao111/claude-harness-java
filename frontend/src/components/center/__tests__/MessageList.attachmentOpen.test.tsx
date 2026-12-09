// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { MessageList } from '../MessageList'
import type { ChatMessageDto } from '@/api/types'

/**
 * 文件附件卡点击的分发：**知识库优先 → 宿主 onOpenAttachment → 旧独立窗**。
 *
 * <p><b>WHY（规则九）</b>：统一右栏要求附件卡在**注入回调时**交给宿主（主聊天 App 下一批
 * 走 `preview:<token>` 标签）；但知识库面板 / 子代理 transcript 等宿主不注入 ⇒ 必须保持
 * 旧的独立预览窗行为，零回归。卡片上带 contentId 的知识库分支仍优先于附件回调。
 */
const openStandaloneMock = vi.hoisted(() => vi.fn())
vi.mock('@/utils/standalonePreview', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/standalonePreview')>()
  return { ...actual, openStandalone: openStandaloneMock }
})

const SID = 'sess-attach-open'
const noop = () => {}

function baseMsg(): ChatMessageDto {
  return {
    id: 'u1', sessionId: SID, role: 'user', author: '你', content: '看这个报告',
    reasoning: null, toolCalls: null, finishReason: null, inputTokens: null, outputTokens: null,
    reasoningDurationMs: null, time: null, createdAt: undefined, toolCallId: null,
    assistantMessageId: null, userMessageId: 'u1', subtype: null, isMeta: false, isApiErrorMessage: false,
    apiError: null, error: null, errorDetails: null, matchedRule: null,
    userAttachments: [
      { type: 'file', filename: 'report.pdf', mediaType: 'application/pdf', contentId: '77', url: '/attachments/content/SID/77', base64: null, path: null },
    ],
  }
}

let container: HTMLDivElement
let root: Root

beforeEach(() => {
  ;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  openStandaloneMock.mockClear()
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  vi.restoreAllMocks()
})

function renderList(extra: { onOpenAttachment?: (a: unknown) => void; onOpenKbDoc?: (id: string, name?: string | null) => void }) {
  act(() => {
    root.render(
      <MessageList
        sessionId={SID}
        messages={[baseMsg()]}
        onDelete={noop}
        conversationId={null}
        onNearBottomChange={noop}
        onLoadOlder={noop}
        onOpenRightTab={noop}
        onOpenAttachment={extra.onOpenAttachment}
        onOpenKbDoc={extra.onOpenKbDoc}
      />,
    )
  })
}

function clickCard() {
  const card = container.querySelector('.attach-file-card') as HTMLElement
  expect(card, '文件附件卡应存在').toBeTruthy()
  act(() => { card.click() })
}

describe('文件附件卡点击分发', () => {
  it('注入 onOpenAttachment ⇒ 交给宿主，不调 openStandalone', () => {
    const onOpenAttachment = vi.fn()
    renderList({ onOpenAttachment })
    clickCard()
    expect(onOpenAttachment).toHaveBeenCalledTimes(1)
    expect(onOpenAttachment).toHaveBeenCalledWith(expect.objectContaining({ filename: 'report.pdf', contentId: '77' }))
    expect(openStandaloneMock).not.toHaveBeenCalled()
  })

  it('知识库分支优先：有 onOpenKbDoc 且带 contentId ⇒ 走 onOpenKbDoc，不走附件回调', () => {
    const onOpenAttachment = vi.fn()
    const onOpenKbDoc = vi.fn()
    renderList({ onOpenAttachment, onOpenKbDoc })
    clickCard()
    expect(onOpenKbDoc).toHaveBeenCalledWith('77', 'report.pdf')
    expect(onOpenAttachment).not.toHaveBeenCalled()
    expect(openStandaloneMock).not.toHaveBeenCalled()
  })

  it('两者都未注入 ⇒ 回落旧独立预览窗（其它宿主零回归）', () => {
    renderList({})
    clickCard()
    expect(openStandaloneMock).toHaveBeenCalledTimes(1)
    expect(openStandaloneMock).toHaveBeenCalledWith(expect.objectContaining({ type: 'pdf', title: 'report.pdf' }))
  })
})