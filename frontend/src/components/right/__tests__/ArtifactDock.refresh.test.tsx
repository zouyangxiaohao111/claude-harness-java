// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ArtifactDock } from '../ArtifactDock'
import { artifactsApi, artifactRawUrl, artifactRevisionOf, withVersionQuery } from '@/api/artifacts'
import type { ArtifactContent, SessionArtifactDto } from '@/api/artifacts'

/**
 * 产物动态刷新（2026-12-08 用户要求：产物文件被刷新/更新时动态刷新）。
 *
 * <b>WHY（规则九）</b>：后端同文件改写复用 artifact.id，只更新 updatedAt（证据 02）。
 * 只断言「列表变了」不够 —— 用户看的是已打开的预览：同一 id 版本变化必须重取内容，
 * 编辑中的缓冲不能被覆盖，旧响应晚到不能盖新内容，保存后元数据要用 API 真实返回值回写。
 */

vi.mock('@/api/artifacts', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/artifacts')>()
  return {
    ...actual,
    artifactsApi: {
      ...actual.artifactsApi,
      content: vi.fn(),
      saveContent: vi.fn(),
    },
  }
})
vi.mock('@/utils/monaco', () => ({
  monaco: { editor: { create: vi.fn() } },
  monacoLangOf: () => 'plaintext',
  MONACO_COMMON_OPTS: {},
}))
vi.mock('@/markdown/vendor/renderer', () => ({
  MarkdownTextV2: ({ text }: { text: string }) => <div data-testid="md">{text}</div>,
}))
vi.mock('@/components/right/ArtifactCards', () => ({
  ArtifactKindIcon: () => <span data-testid="kind-icon" />,
}))
vi.mock('@/components/preview/PdfPreview', () => ({ PdfPreview: ({ url }: { url: string }) => <div data-testid="pdf">{url}</div> }))
vi.mock('@/components/preview/DocxPreview', () => ({ DocxPreview: () => null }))
vi.mock('@/components/preview/ExcelPreview', () => ({ ExcelPreview: () => null }))
vi.mock('@/utils/artifactOpen', () => ({ openArtifactRawInBrowser: vi.fn(async () => true) }))

const { previewPayloads } = vi.hoisted(() => ({ previewPayloads: [] as unknown[] }))
vi.mock('@/components/preview/usePreviewContent', () => ({
  usePreviewContent: (payload: unknown) => {
    previewPayloads.push(payload)
    return { loading: false, url: 'blob:mock', bytes: null, error: null }
  },
}))

const SID = 'sess-refresh'
const V1 = '2026-12-08T10:00:00+08:00'
const V2 = '2026-12-08T11:00:00+08:00'

let container: HTMLDivElement
let root: Root

const content = (
  body: string,
  over: Partial<ArtifactContent> = {},
): ArtifactContent => ({
  content: body,
  mime: 'text/markdown',
  size: body.length,
  truncated: false,
  binary: false,
  ...over,
})

function artifact(over: Partial<SessionArtifactDto> = {}): SessionArtifactDto {
  return {
    id: 'art-A',
    kind: 'deliverable',
    title: '方案.md',
    localPath: '/abs/方案.md',
    url: null,
    sizeBytes: 4,
    summary: null,
    sourceMessageId: null,
    updatedAt: V1,
    directory: false,
    ...over,
  }
}

async function flush() {
  await act(async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() })
}

function findButton(text: string) {
  return Array.from(container.querySelectorAll('button')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}

async function renderDock(a: SessionArtifactDto, opts: {
  onSaved?: (artifactId: string, meta: { sizeBytes: number; updatedAt: string }) => void
  initialEdit?: boolean
} = {}) {
  act(() => {
    root.render(
      <ArtifactDock
        embedded
        sessionId={SID}
        artifact={a}
        items={[a]}
        onSelect={() => {}}
        onClose={() => {}}
        width={400}
        onWidthChange={() => {}}
        initialEdit={opts.initialEdit}
        onSaved={opts.onSaved}
      />,
    )
  })
  await flush()
}

async function typeDraft(value: string) {
  const ta = container.querySelector('textarea.ad-editor') as HTMLTextAreaElement
  expect(ta).not.toBeNull()
  const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value')!.set!
  act(() => {
    setter.call(ta, value)
    ta.dispatchEvent(new Event('input', { bubbles: true }))
  })
}

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  localStorage.clear()
  previewPayloads.length = 0
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  vi.mocked(artifactsApi.content).mockReset()
  vi.mocked(artifactsApi.saveContent).mockReset()
  vi.mocked(artifactsApi.content).mockResolvedValue(content('base'))
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
})

describe('ArtifactDock 同 id 版本刷新', () => {
  it('文本：updatedAt v1→v2 重取内容并显示新文本（同一产物、同一面板）', async () => {
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(content('base'))
      .mockResolvedValueOnce(content('fresh'))

    await renderDock(artifact())
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('base')
    expect(artifactsApi.content).toHaveBeenCalledTimes(1)

    await renderDock(artifact({ updatedAt: V2, sizeBytes: 5 }))

    expect(artifactsApi.content).toHaveBeenCalledTimes(2)
    expect(artifactsApi.content).toHaveBeenLastCalledWith(SID, 'art-A', artifactRevisionOf(artifact({ updatedAt: V2, sizeBytes: 5 })))
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('fresh')
    // 同一 id / 同一 dock：没有出现第二个预览容器
    expect(container.querySelectorAll('.artifact-dock').length).toBe(1)
  })

  it('HTML：版本变化后 iframe srcDoc 更新', async () => {
    const html = (body: string): ArtifactContent => ({ content: body, mime: 'text/html', size: body.length, truncated: false, binary: false })
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(html('<h1>old</h1>'))
      .mockResolvedValueOnce(html('<h1>new</h1>'))

    await renderDock(artifact({ title: '页面.html', localPath: '/abs/页面.html' }))
    expect((container.querySelector('iframe.ad-frame') as HTMLIFrameElement).getAttribute('srcdoc')).toContain('old')

    await renderDock(artifact({ title: '页面.html', localPath: '/abs/页面.html', updatedAt: V2, sizeBytes: 5 }))
    expect((container.querySelector('iframe.ad-frame') as HTMLIFrameElement).getAttribute('srcdoc')).toContain('new')
  })

  it('dirty：新版本到达不覆盖编辑缓冲、不清基线；取消后才取最新', async () => {
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(content('base'))
      .mockResolvedValueOnce(content('fresh'))

    await renderDock(artifact())
    act(() => { findButton('编辑')!.click() })
    await flush()
    await typeDraft('edited')

    await renderDock(artifact({ updatedAt: V2, sizeBytes: 5 }))
    expect(artifactsApi.content, 'dirty 时不得重取/覆盖缓冲').toHaveBeenCalledTimes(1)
    expect((container.querySelector('textarea.ad-editor') as HTMLTextAreaElement).value).toBe('edited')

    act(() => { findButton('取消')!.click() })
    await flush()

    expect(artifactsApi.content).toHaveBeenCalledTimes(2)
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('fresh')
  })

  it('旧请求晚到不覆盖新版本内容', async () => {
    let resolveV1!: (v: ArtifactContent) => void
    let resolveV2!: (v: ArtifactContent) => void
    vi.mocked(artifactsApi.content)
      .mockReturnValueOnce(new Promise<ArtifactContent>((r) => { resolveV1 = r }))
      .mockReturnValueOnce(new Promise<ArtifactContent>((r) => { resolveV2 = r }))

    await renderDock(artifact())
    await renderDock(artifact({ updatedAt: V2, sizeBytes: 5 }))

    await act(async () => { resolveV2(content('new-version')); await Promise.resolve() })
    await flush()
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('new-version')

    await act(async () => { resolveV1(content('old-version')); await Promise.resolve() })
    await flush()
    expect(container.querySelector('[data-testid="md"]')?.textContent, '旧响应不得覆盖新内容').toBe('new-version')
  })

  it('富媒体：richPayload 携带版本，版本变化触发重取', async () => {
    vi.mocked(artifactsApi.content).mockResolvedValue({
      content: null, mime: 'application/pdf', size: 10, truncated: false, binary: true,
    })

    await renderDock(artifact({ title: '报告.pdf', localPath: '/abs/报告.pdf' }))
    const first = previewPayloads.filter(Boolean)[0] as { artifact?: { artifactId: string; version?: string } }
    expect(first.artifact?.artifactId).toBe('art-A')
    expect(first.artifact?.version).toBe(artifactRevisionOf(artifact({ title: '报告.pdf', localPath: '/abs/报告.pdf' })))

    await renderDock(artifact({ title: '报告.pdf', localPath: '/abs/报告.pdf', updatedAt: V2, sizeBytes: 10 }))
    const nonNull = previewPayloads.filter(Boolean)
    const last = nonNull[nonNull.length - 1] as { artifact?: { artifactId: string; version?: string } }
    expect(last.artifact?.version).toBe(artifactRevisionOf(artifact({ title: '报告.pdf', localPath: '/abs/报告.pdf', updatedAt: V2, sizeBytes: 10 })))
    expect(container.querySelector('[data-testid="pdf"]')).not.toBeNull()
  })

  it('保存：用 API 返回的 sizeBytes/updatedAt 回写元数据，且同值回写不重复重取', async () => {
    const onSaved = vi.fn()
    const savedMeta = { sizeBytes: 99, updatedAt: '2026-12-08T12:00:00+08:00' }
    vi.mocked(artifactsApi.saveContent).mockResolvedValue({ id: 'art-A', ...savedMeta })

    await renderDock(artifact(), { onSaved })
    act(() => { findButton('编辑')!.click() })
    await flush()
    await typeDraft('edited')
    act(() => { findButton('保存')!.click() })
    await flush()

    expect(artifactsApi.saveContent).toHaveBeenCalledWith(SID, 'art-A', 'edited')
    expect(onSaved).toHaveBeenCalledWith('art-A', savedMeta)
    expect(artifactsApi.content, '保存后不应立即重复取内容').toHaveBeenCalledTimes(1)

    // App 用返回值更新列表行后，同值版本不应触发再次重取
    await renderDock(artifact({ ...savedMeta }), { onSaved })
    expect(artifactsApi.content).toHaveBeenCalledTimes(1)
  })

  it('保存后远端再次更新：savedMeta 不得遮蔽 V3（仍能重取并同 tab 刷新）', async () => {
    const V3 = '2026-12-08T13:00:00+08:00'
    const savedMeta = { sizeBytes: 99, updatedAt: '2026-12-08T12:00:00+08:00' }
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(content('base'))
      .mockResolvedValueOnce(content('remote-v3'))
    vi.mocked(artifactsApi.saveContent).mockResolvedValue({ id: 'art-A', ...savedMeta })

    const onSaved = vi.fn()
    await renderDock(artifact(), { onSaved })
    act(() => { findButton('编辑')!.click() })
    await flush()
    await typeDraft('edited')
    act(() => { findButton('保存')!.click() })
    await flush()

    expect(artifactsApi.saveContent).toHaveBeenCalledWith(SID, 'art-A', 'edited')
    expect(artifactsApi.content, '保存后不应立即重复取内容').toHaveBeenCalledTimes(1)

    // 保存 V2 之后远端又改了一次（V3）：列表行 updatedAt/sizeBytes 都是新值
    await renderDock(artifact({ updatedAt: V3, sizeBytes: 120 }), { onSaved })

    expect(artifactsApi.content, '保存过的产物必须还能随远端 V3 重取').toHaveBeenCalledTimes(2)
    expect(artifactsApi.content).toHaveBeenLastCalledWith(
      SID, 'art-A', artifactRevisionOf(artifact({ updatedAt: V3, sizeBytes: 120 })),
    )
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('remote-v3')
    // 同 tab / 同一 dock：远端更新不重开
    expect(container.querySelectorAll('.artifact-dock').length).toBe(1)
  })

  it('savedMeta 与列表时间戳相同但 size 变了：不得遮蔽列表真实变化', async () => {
    const savedMeta = { sizeBytes: 99, updatedAt: '2026-12-08T12:00:00+08:00' }
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(content('base'))
      .mockResolvedValueOnce(content('resized'))
    vi.mocked(artifactsApi.saveContent).mockResolvedValue({ id: 'art-A', ...savedMeta })

    await renderDock(artifact())
    act(() => { findButton('编辑')!.click() })
    await flush()
    await typeDraft('edited')
    act(() => { findButton('保存')!.click() })
    await flush()
    expect(artifactsApi.content).toHaveBeenCalledTimes(1)

    // 时间戳与 savedMeta 相同，但列表行 sizeBytes 不同 ⇒ 这是真实 metadata 的变化，不能被旧 override 遮蔽
    await renderDock(artifact({ updatedAt: savedMeta.updatedAt, sizeBytes: 120 }))
    expect(artifactsApi.content).toHaveBeenCalledTimes(2)
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('resized')
  })

  it('连续保存后远端 V3：每次认自己的保存版本，最终仍随远端刷新', async () => {
    const M2 = { sizeBytes: 50, updatedAt: '2026-12-08T12:00:00+08:00' }
    const M3 = { sizeBytes: 60, updatedAt: '2026-12-08T12:30:00+08:00' }
    const V4 = '2026-12-08T13:00:00+08:00'
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(content('base'))
      .mockResolvedValueOnce(content('remote-v4'))
    vi.mocked(artifactsApi.saveContent)
      .mockResolvedValueOnce({ id: 'art-A', ...M2 })
      .mockResolvedValueOnce({ id: 'art-A', ...M3 })

    await renderDock(artifact())
    act(() => { findButton('编辑')!.click() })
    await flush()
    await typeDraft('edit-1')
    act(() => { findButton('保存')!.click() })
    await flush()

    act(() => { findButton('编辑')!.click() })
    await flush()
    await typeDraft('edit-2')
    act(() => { findButton('保存')!.click() })
    await flush()
    expect(artifactsApi.saveContent).toHaveBeenCalledTimes(2)
    expect(artifactsApi.content, '连续保存不应触发内容重取').toHaveBeenCalledTimes(1)

    await renderDock(artifact({ updatedAt: V4, sizeBytes: 70 }))
    expect(artifactsApi.content, '连续保存后仍必须随远端 V4 重取').toHaveBeenCalledTimes(2)
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('remote-v4')
  })

  it('initialEdit=true 打开：保存后回预览；同 id 更新不再强制编辑', async () => {
    const V3 = '2026-12-08T13:00:00+08:00'
    const savedMeta = { sizeBytes: 30, updatedAt: '2026-12-08T12:00:00+08:00' }
    vi.mocked(artifactsApi.content)
      .mockResolvedValueOnce(content('base'))
      .mockResolvedValueOnce(content('remote-v3'))
    vi.mocked(artifactsApi.saveContent).mockResolvedValue({ id: 'art-A', ...savedMeta })

    await renderDock(artifact(), { initialEdit: true })
    expect(container.querySelector('textarea.ad-editor'), '入口应进编辑态').not.toBeNull()

    act(() => { findButton('保存')!.click() })
    await flush()
    expect(container.querySelector('[data-testid="md"]'), '保存后必须回预览').not.toBeNull()
    expect(container.querySelector('textarea.ad-editor'), '保存后不得仍停在编辑态').toBeNull()

    // 同 id 远端更新：initialEdit 仍为 true（App 打开时置的），但保存已消费过 ⇒ 不得再强制编辑
    await renderDock(artifact({ updatedAt: V3, sizeBytes: 40 }), { initialEdit: true })
    expect(artifactsApi.content).toHaveBeenCalledTimes(2)
    expect(container.querySelector('[data-testid="md"]')?.textContent).toBe('remote-v3')
    expect(container.querySelector('textarea.ad-editor'), '同 id 更新不得强制回到编辑态').toBeNull()
  })

  it('initialEdit=true 保存后切换另一产物：新产物仍直接进编辑态', async () => {
    vi.mocked(artifactsApi.saveContent).mockResolvedValue({
      id: 'art-A', sizeBytes: 30, updatedAt: '2026-12-08T12:00:00+08:00',
    })
    await renderDock(artifact(), { initialEdit: true })
    act(() => { findButton('保存')!.click() })
    await flush()
    expect(container.querySelector('[data-testid="md"]')).not.toBeNull()

    await renderDock(artifact({ id: 'art-B', title: '另一份.md', localPath: '/abs/另一份.md' }), { initialEdit: true })
    expect(container.querySelector('textarea.ad-editor'), '切另一产物时 initialEdit 仍应生效').not.toBeNull()
  })
})

describe('产物内容 URL 版本参数', () => {
  it('raw URL 带 v，且已有 query 用 & 追加', () => {
    const rev = artifactRevisionOf(artifact({ updatedAt: V2, sizeBytes: 5 }))
    expect(artifactRawUrl(SID, 'art-A', rev)).toContain(`v=${encodeURIComponent(rev)}`)
    expect(withVersionQuery('http://x/a?foo=1', 'v 1')).toBe('http://x/a?foo=1&v=v%201')
    expect(withVersionQuery('http://x/a', 'v1')).toBe('http://x/a?v=v1')
  })

  it('fragment：先拆 fragment，版本参数落在 query 里', () => {
    expect(withVersionQuery('http://x/a#frag', 'v1'), '无 query + fragment').toBe('http://x/a?v=v1#frag')
    expect(withVersionQuery('http://x/a?foo=1#frag', 'v1'), 'query + fragment').toBe('http://x/a?foo=1&v=v1#frag')
    expect(withVersionQuery('/sessions/s/artifacts/a/content#sec', 'v 1'), '相对 URL + fragment').toBe(
      '/sessions/s/artifacts/a/content?v=v%201#sec',
    )
  })

  it('相对 / 绝对 URL 均保留原路径与已有 query', () => {
    expect(withVersionQuery('/a/b', 'v1')).toBe('/a/b?v=v1')
    expect(withVersionQuery('/a/b?x=1', 'v1')).toBe('/a/b?x=1&v=v1')
    expect(withVersionQuery('https://host/a/b', 'v1')).toBe('https://host/a/b?v=v1')
  })

  it('null / 空版本原样返回（含 fragment），不引网络调用', () => {
    expect(withVersionQuery('http://x/a?foo=1#frag', null)).toBe('http://x/a?foo=1#frag')
    expect(withVersionQuery('http://x/a#frag', '')).toBe('http://x/a#frag')
    expect(withVersionQuery('/a/b', undefined)).toBe('/a/b')
  })
})