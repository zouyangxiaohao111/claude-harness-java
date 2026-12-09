// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ArtifactDock } from '../ArtifactDock'
import { artifactsApi } from '@/api/artifacts'
import type { SessionArtifactDto } from '@/api/artifacts'

/**
 * 产物编辑草稿上报 / 恢复（2026-12-07 用户裁定）。
 *
 * <b>WHY（规则九）</b>：App 的统一离开闸门依赖「真实 dirty」与「真实缓冲」。
 * 只断言按钮存在不够：这里直接改 textarea 内容，核对上报的 content/baseline，
 * 再核对保存调用参数与保存后的 clean，最后验证会话切走再回来能按 artifact.id 恢复草稿。
 */

vi.mock('@/api/artifacts', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/artifacts')>()
  return {
    ...actual,
    artifactsApi: { ...actual.artifactsApi, content: vi.fn(), saveContent: vi.fn(async () => undefined) },
  }
})
vi.mock('@/utils/monaco', () => ({
  monaco: { editor: { create: vi.fn() } },
  monacoLangOf: () => 'markdown',
  MONACO_COMMON_OPTS: {},
}))
vi.mock('@/markdown/vendor/renderer', () => ({
  MarkdownTextV2: ({ text }: { text: string }) => <div data-testid="md">{text}</div>,
}))
vi.mock('@/components/right/ArtifactCards', () => ({
  ArtifactKindIcon: () => <span data-testid="kind-icon" />,
}))
vi.mock('@/components/preview/usePreviewContent', () => ({
  usePreviewContent: () => ({ loading: false, url: null, bytes: null, error: null }),
}))
vi.mock('@/components/preview/PdfPreview', () => ({ PdfPreview: () => null }))
vi.mock('@/components/preview/DocxPreview', () => ({ DocxPreview: () => null }))
vi.mock('@/components/preview/ExcelPreview', () => ({ ExcelPreview: () => null }))
vi.mock('@/utils/artifactOpen', () => ({ openArtifactRawInBrowser: vi.fn(async () => true) }))

const SID = 'sess-draft'
const ART: SessionArtifactDto = {
  id: 'art-A',
  kind: 'deliverable',
  title: '方案.md',
  localPath: '/abs/方案.md',
  url: null,
  sizeBytes: 4,
  summary: null,
  sourceMessageId: null,
  updatedAt: '2026-12-07T10:00:00+08:00',
  directory: false,
}

let container: HTMLDivElement
let root: Root

const content = (body: string) => ({ content: body, mime: 'text/markdown', size: body.length, truncated: false, binary: false })

async function flush() {
  await act(async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() })
}

function findButton(text: string) {
  return Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}

async function renderDock(opts: {
  onDraftChange?: (id: string, content: string, baseline: string) => void
  getCachedDraft?: (id: string) => { content: string; baseline: string } | null
} = {}) {
  act(() => {
    root.render(
      <ArtifactDock
        embedded
        sessionId={SID}
        artifact={ART}
        items={[ART]}
        onSelect={() => {}}
        onClose={() => {}}
        width={400}
        onWidthChange={() => {}}
        onDraftChange={opts.onDraftChange}
        getCachedDraft={opts.getCachedDraft}
      />,
    )
  })
  await flush()
}

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  localStorage.clear()
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  vi.mocked(artifactsApi.content).mockReset()
  vi.mocked(artifactsApi.content).mockResolvedValue(content('base'))
  vi.mocked(artifactsApi.saveContent).mockClear()
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
})

describe('ArtifactDock 草稿上报与恢复', () => {
  it('进入编辑不改内容上报 content===baseline；改内容后上报真实缓冲', async () => {
    const report = vi.fn()
    await renderDock({ onDraftChange: report })

    act(() => { findButton('编辑')!.click() })
    await flush()
    expect(report).toHaveBeenLastCalledWith(ART.id, 'base', 'base')

    const ta = container.querySelector('textarea.ad-editor') as HTMLTextAreaElement
    expect(ta).not.toBeNull()
    const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')!.set!
    act(() => {
      setter.call(ta, 'edited')
      ta.dispatchEvent(new Event('input', { bubbles: true }))
    })
    expect(report).toHaveBeenLastCalledWith(ART.id, 'edited', 'base')
  })

  it('保存写回 artifact.id 的真实缓冲；成功后基线更新为 clean', async () => {
    const report = vi.fn()
    await renderDock({ onDraftChange: report })
    act(() => { findButton('编辑')!.click() })
    await flush()
    const ta = container.querySelector('textarea.ad-editor') as HTMLTextAreaElement
    const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')!.set!
    act(() => {
      setter.call(ta, 'edited')
      ta.dispatchEvent(new Event('input', { bubbles: true }))
    })

    act(() => { findButton('保存')!.click() })
    await flush()
    expect(artifactsApi.saveContent).toHaveBeenCalledWith(SID, ART.id, 'edited')
    expect(report).toHaveBeenLastCalledWith(ART.id, 'edited', 'edited')
  })

  it('重挂载时按 artifact.id + 基线一致恢复草稿并回到编辑态', async () => {
    const getCachedDraft = vi.fn(() => ({ content: 'edited', baseline: 'base' }))
    await renderDock({ getCachedDraft })

    expect(getCachedDraft).toHaveBeenCalledWith(ART.id)
    const ta = container.querySelector('textarea.ad-editor') as HTMLTextAreaElement
    expect(ta, '有草稿必须恢复到编辑态').not.toBeNull()
    expect(ta.value).toBe('edited')
  })

  it('缓存基线已过期（服务端内容变过）⇒ 不恢复旧草稿', async () => {
    vi.mocked(artifactsApi.content).mockResolvedValue(content('server-new'))
    await renderDock({ getCachedDraft: () => ({ content: 'stale-draft', baseline: 'base' }) })

    expect(container.querySelector('textarea.ad-editor')).toBeNull()
    const report = container.querySelector('[data-testid="md"]')
    expect(report?.textContent).toBe('server-new')
  })
})
