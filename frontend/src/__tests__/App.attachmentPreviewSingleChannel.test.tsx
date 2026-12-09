// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/App'
import { useChatStore } from '@/stores/chatStore'
import type { ChatMessageDto } from '@/api/types'
import type { SessionArtifacts } from '@/api/artifacts'
import { isTauri } from '@tauri-apps/api/core'
import { exists, readFile } from '@tauri-apps/plugin-fs'

/**
 * [2026-12-08 单一右栏预览 · App 集成批]
 *
 * <b>WHY（规则九）</b>：附件卡 / 正文本地链接曾经各自 `openStandalone()` 另开独立窗，
 * 与右栏形成「小右栏 + 独立窗口」双通道。本文件从真实入口（消息里的附件卡、markdown 本地链接）
 * 钉住：统一进 `preview:<token>` 右栏标签、复用公共 `PreviewBody`、`openStandalone` 恒为 0，
 * 并覆盖重复点击单标签、草稿闸门取消/确认、跨会话隔离与晚到响应、关闭释放、导航改名。
 */

const SID = 'sess-preview-a'
const SID2 = 'sess-preview-b'

vi.mock('@tauri-apps/api/core', () => ({ isTauri: vi.fn(() => false), invoke: vi.fn(async () => undefined) }))
vi.mock('@tauri-apps/api/webview', () => ({ getCurrentWebview: () => ({ onDragDropEvent: () => Promise.resolve(() => {}) }) }))
vi.mock('@tauri-apps/plugin-fs', () => ({
  stat: vi.fn(),
  readFile: vi.fn(),
  writeTextFile: vi.fn(),
  exists: vi.fn(async () => false),
}))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn(async () => () => {}) }))
vi.mock('@tauri-apps/api/window', () => ({
  getCurrentWindow: () => ({
    isFullscreen: async () => false,
    isMaximized: async () => false,
    onResized: async () => () => {},
    toggleMaximize: async () => {},
    setFullscreen: async () => {},
    close: async () => {},
    minimize: async () => {},
    show: async () => {},
    setFocus: async () => {},
    unminimize: async () => {},
  }),
}))

/** 旧独立通道：本批之后必须 0 次。保留其它真实导出（token/kind/trim 都是被测链的一部分）。 */
const openStandaloneMock = vi.hoisted(() => vi.fn())
vi.mock('@/utils/standalonePreview', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/utils/standalonePreview')>()
  return { ...actual, openStandalone: openStandaloneMock }
})

vi.mock('@/api/chat', () => ({
  uploadAttachment: vi.fn(),
  chatApi: {
    sessionRunning: vi.fn(() => new Promise(() => {})),
    messageCount: vi.fn(async () => ({ total: 0 })),
    listTurns: vi.fn(async () => ({ messages: [], hasMore: false, firstTurnId: null, lastTurnId: null })),
    listMessages: vi.fn(async () => []),
    fetchImagesBatch: vi.fn(async () => ({})),
    send: vi.fn(async () => ({ queued: false, userMessageId: 'msg-user-sent', streamTopic: `/topic/sessions/${SID}/stream` })),
    cancel: vi.fn(),
  },
}))
vi.mock('@/api/sessions', () => ({
  sessionApi: {
    list: vi.fn(async () => [
      { id: SID, title: '会话A', modelName: 'ds-openai/deepseek-v4-flash', mainProjectId: 'proj-app' },
      { id: SID2, title: '会话B', modelName: 'ds-openai/deepseek-v4-flash', mainProjectId: 'proj-app' },
    ]),
    create: vi.fn(), remove: vi.fn(), update: vi.fn(),
    activeToday: vi.fn(async () => ({ ids: [] })),
  },
}))
vi.mock('@/api/sessionFiles', () => ({ sessionFilesApi: { list: vi.fn(async () => []), diff: vi.fn(), revert: vi.fn() } }))
vi.mock('@/api/projects', () => ({
  projectApi: { list: vi.fn(async () => []), create: vi.fn(), bind: vi.fn(), files: vi.fn(async () => []), file: vi.fn(), write: vi.fn() },
}))
vi.mock('@/api/market', () => ({ marketApi: {} }))
vi.mock('@/api/command', () => ({ commandApi: { list: vi.fn(async () => []), executeBuiltin: vi.fn() } }))
vi.mock('@/api/tasks', () => ({
  tasksApi: { list: vi.fn(async () => []), listSnapshot: vi.fn(async () => null), stopAllTasks: vi.fn(), backgroundAll: vi.fn() },
}))
vi.mock('@/api/settings', () => ({ settingsApi: { get: vi.fn(async () => ({ theme: 'dark', fontSize: 14, animationsEnabled: true })), update: vi.fn() } }))
vi.mock('@/api/attachment', () => ({ attachmentApi: { config: vi.fn(async () => ({ localRead: false })) } }))
vi.mock('@/api/claudeMd', () => ({
  getIncludeStatus: vi.fn(async () => ({ needsApproval: false, files: [] })),
  describeIncludeStatusProbeFailure: () => null,
}))
vi.mock('@/api/socket', () => ({ sendPermissionResponse: vi.fn(), createSocketClient: () => null, onSocketConnect: () => () => {} }))
vi.mock('@/utils/projectFolder', () => ({ selectProjectFolder: vi.fn(async () => null) }))
vi.mock('@/utils/debugLog', () => ({ debugLog: vi.fn(async () => {}) }))
vi.mock('@/components/modals/DiffModal', () => ({ DiffModal: () => null }))
vi.mock('@/components/modals/FileViewModal', () => ({ FileViewModal: () => null }))
vi.mock('@/components/modals/ArtifactViewModal', () => ({ ArtifactViewModal: () => null }))
vi.mock('@/components/modals/ArtifactPreviewModal', () => ({ ArtifactPreviewModal: () => null }))

/** 可控 ArtifactDock 桩：真实调用 App 传入的 onDraftChange / onSelect（草稿闸门走真实 App 代码）。 */
vi.mock('@/components/right/ArtifactDock', () => ({
  ArtifactDock: (props: {
    artifact: { id: string; title: string } | null
    items: Array<{ id: string; title: string }>
    onSelect: (a: { id: string; title: string }) => void
    onDraftChange: (id: string, content: string, baseline: string) => void
  }) => props.artifact ? (
    <div data-testid="artifact-dock" data-artifact-id={props.artifact.id}>
      <button data-testid="edit-artifact" onClick={() => props.onDraftChange(props.artifact!.id, 'edited', 'base')}>改内容</button>
      <button
        data-testid="pick-B"
        onClick={() => {
          const b = props.items.find((a) => a.id === 'art-B')
          if (b) props.onSelect(b)
        }}
      >B</button>
    </div>
  ) : null,
}))

const artifactsList = vi.fn(async (): Promise<SessionArtifacts> => ({ deliverables: [], sources: [] }))
vi.mock('@/api/artifacts', () => ({
  artifactsApi: {
    list: (...args: unknown[]) => artifactsList(...(args as [])),
    content: vi.fn(),
    raw: vi.fn(),
    saveContent: vi.fn(),
  },
}))

let capturedOnArtifactPush: ((sid: string, payload: { artifactId: string | null; kind: 'deliverable' | 'source' | null; created: boolean }) => void) | null = null
vi.mock('@/hooks/useChatSocket', () => ({
  useChatSocket: (...args: unknown[]) => {
    capturedOnArtifactPush = args[9] as typeof capturedOnArtifactPush
    return { clientRef: { current: null } }
  },
}))
vi.mock('@/hooks/useAwaySummary', () => ({ useAwaySummary: () => {} }))
vi.mock('@/hooks/useProviders', () => ({ useProviders: () => ({ list: [], loading: false, error: null, refresh: async () => {} }) }))
vi.mock('@/hooks/useMcp', () => ({ useMcp: () => ({ list: [], loading: false, error: null, refresh: async () => {} }) }))
vi.mock('@/hooks/useDatabases', () => ({ useDatabases: () => ({ list: [], loading: false, error: null, refresh: async () => {} }) }))
vi.mock('@/hooks/useSchedules', () => ({ useSchedules: () => ({ list: [], loading: false, error: null, refresh: async () => {}, canCreate: false }) }))
vi.mock('@/hooks/useFirstRunGuide', () => ({ useFirstRunGuide: () => ({ active: false, done: true, stepIndex: 0, steps: [], onNext: () => {}, onSkip: () => {} }) }))
vi.mock('@/hooks/useTierInheritGuide', () => ({ useTierInheritGuide: () => ({ active: false, mainModelName: null, extrasAllUnset: false, apply: async () => {}, dismiss: () => {} }) }))
vi.mock('@/hooks/useCommandQueue', () => ({ useCommandQueue: () => ({ queuedCommands: [], setQueued: () => {}, refresh: async () => {}, popEditable: async () => null }) }))

async function flushPromises() {
  await act(async () => { await Promise.resolve(); await Promise.resolve(); await Promise.resolve() })
}

let container: HTMLDivElement | undefined
let root: Root | undefined

async function mountApp(): Promise<HTMLDivElement> {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  act(() => { root!.render(<App />) })
  await flushPromises()
  return container
}

function userMsg(content: string, attachments: ChatMessageDto['userAttachments']): ChatMessageDto {
  return {
    id: 'u1', sessionId: SID, role: 'user', author: '你', content,
    reasoning: null, toolCalls: null, finishReason: null, inputTokens: null, outputTokens: null,
    reasoningDurationMs: null, time: null, createdAt: undefined, toolCallId: null,
    assistantMessageId: null, userMessageId: 'u1', subtype: null, isMeta: false, isApiErrorMessage: false,
    apiError: null, error: null, errorDetails: null, matchedRule: null,
    userAttachments: attachments,
  }
}

const FILE_ATT = { type: 'file', filename: '报告.pdf', mediaType: 'application/pdf', contentId: '77', url: `/attachments/content/${SID}/77`, base64: null, path: null }

function seedMessage(msg: ChatMessageDto) {
  act(() => {
    useChatStore.setState((s) => ({ messages: { ...s.messages, [SID]: [msg] } }))
  })
}

function previewCards(c: HTMLElement): HTMLElement[] {
  return Array.from(c.querySelectorAll('.attach-file-card')) as HTMLElement[]
}
function clickPreviewCard(c: HTMLElement, index = 0) {
  const card = previewCards(c)[index]
  expect(card, `第 ${index} 张附件卡应存在`).toBeTruthy()
  act(() => { card.click() })
}
function previewTabs(c: HTMLElement) {
  return Array.from(c.querySelectorAll('.rtab')).filter((t) => (t.textContent ?? '').includes('报告.pdf')) as HTMLElement[]
}
function allTabLabels(c: HTMLElement): (string | null)[] {
  return Array.from(c.querySelectorAll('.rtab-label')).map((x) => x.textContent)
}
function previewBody(c: HTMLElement) {
  return c.querySelector('[data-testid="preview-body"]') as HTMLElement | null
}
function confirmBox(c: HTMLElement) {
  return c.querySelector('[aria-label="未保存修改确认"]') as HTMLElement | null
}
function btn(c: HTMLElement, text: string) {
  return Array.from(c.querySelectorAll('button')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}
function sessionItem(c: HTMLElement, title: string) {
  return Array.from(c.querySelectorAll('.session-item')).find((n) => n.textContent?.includes(title)) as HTMLElement | undefined
}

function deliverable(id: string, title: string, localPath = `/abs/${title}`) {
  return {
    id, kind: 'deliverable' as const, title,
    localPath, url: null, sizeBytes: 10,
    summary: null, sourceMessageId: null, updatedAt: '2026-12-08T10:00:00+08:00', directory: false,
  }
}
async function pushArtifact(artifactId: string) {
  expect(capturedOnArtifactPush).toBeTruthy()
  await act(async () => {
    capturedOnArtifactPush!(SID, { artifactId, kind: 'deliverable', created: true })
    await Promise.resolve(); await Promise.resolve(); await Promise.resolve()
  })
  await flushPromises()
}

describe('[2026-12-08] 附件/本地链接 → 统一右栏预览（单通道）', () => {
  beforeEach(() => {
    useChatStore.setState({
      sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {},
      agentStatus: 'idle',
    })
    artifactsList.mockReset()
    artifactsList.mockResolvedValue({ deliverables: [], sources: [] })
    capturedOnArtifactPush = null
    openStandaloneMock.mockClear()
    vi.mocked(isTauri).mockReset()
    vi.mocked(isTauri).mockReturnValue(false)
    vi.mocked(readFile).mockReset()
    vi.mocked(exists).mockReset()
    vi.mocked(exists).mockResolvedValue(false)
    localStorage.clear()
  })

  afterEach(() => {
    if (root) act(() => root!.unmount())
    container?.remove()
    container = undefined
    root = undefined
    useChatStore.setState({ sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {} })
    vi.restoreAllMocks()
  })

  it('附件卡点击：右栏 preview 标签 + 公共 PreviewBody；重复点击单标签；不调 openStandalone', async () => {
    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('看这个报告', [FILE_ATT]))
    const c = await mountApp()

    clickPreviewCard(c)
    await flushPromises()

    expect(previewTabs(c), '应出现「报告.pdf」预览标签').toHaveLength(1)
    expect(previewBody(c), '右栏应渲染公共 PreviewBody').not.toBeNull()
    expect(c.querySelectorAll('.right.right-drawer'), '全局只存在一个右栏抽屉').toHaveLength(1)
    expect(c.querySelector('.standalone-preview'), '不得出现独立预览窗 DOM').toBeNull()
    expect(openStandaloneMock, '统一右栏后不得再开独立窗').not.toHaveBeenCalled()

    // 资源标签样式沿 artifact/file：进 fill-body，且不再被 .rp-tab-panel 包裹。
    const bodyHost = previewBody(c)!.closest('.right-drawer-body')
    expect(bodyHost?.className, '预览标签应进 fill-body').toContain('fill-body')
    expect(previewBody(c)!.closest('.rp-tab-panel'), '预览不套通用 rp-tab-panel 壳').toBeNull()

    // 同一附件重复点击 → 同一 token → 单标签（useRightPanelTabs 激活已存在标签）。
    clickPreviewCard(c)
    await flushPromises()
    expect(previewTabs(c)).toHaveLength(1)
    expect(openStandaloneMock).not.toHaveBeenCalled()

    // 仅 1 个「扩大」按钮（全屏面板），全窗口/还原可用。
    const fullscreenBtn = c.querySelector('button[title="全屏面板"]') as HTMLButtonElement
    expect(c.querySelectorAll('button[title="全屏面板"]'), '只允许一个面板扩大入口').toHaveLength(1)
    act(() => { fullscreenBtn.click() })
    expect(c.querySelector('.right.right-drawer')?.className).toContain('right-fullscreen')
    act(() => { (c.querySelector('button[title="还原面板"]') as HTMLButtonElement).click() })
    expect(c.querySelector('.right.right-drawer')?.className).not.toContain('right-fullscreen')

    // 导航：guide 标签名/页标题改为「导航」（+ 复用 guide，不另造第二个导航）。
    act(() => { (c.querySelector('.rtab-plus') as HTMLButtonElement).click() })
    await flushPromises()
    expect((c.querySelector('.rtab-plus') as HTMLElement).getAttribute('title')).toBe('导航')
    expect(c.querySelector('.guide-title')?.textContent).toBe('导航')
  })

  it('关闭 preview 标签释放注册表；再点同一附件可重新打开（内容仍在）', async () => {
    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('看这个报告', [FILE_ATT]))
    const c = await mountApp()

    clickPreviewCard(c)
    await flushPromises()
    const tab = previewTabs(c)[0]
    expect(tab).toBeTruthy()

    act(() => { (tab.querySelector('.rtab-x') as HTMLElement).click() })
    await flushPromises()
    expect(previewTabs(c), '关闭后标签应消失').toHaveLength(0)
    expect(previewBody(c), '关闭后内容应卸载').toBeNull()

    clickPreviewCard(c)
    await flushPromises()
    expect(previewTabs(c), '再次点击应重新建立标签').toHaveLength(1)
    expect(previewBody(c)).not.toBeNull()
    expect(openStandaloneMock).not.toHaveBeenCalled()
  })

  it('dirty 产物编辑中点附件：取消不开预览标签；确认后才开', async () => {
    artifactsList.mockResolvedValue({
      deliverables: [deliverable('art-A', 'A.md'), deliverable('art-B', 'B.html')],
      sources: [],
    })
    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('看这个报告', [FILE_ATT]))
    const c = await mountApp()
    await pushArtifact('art-A')
    expect(c.querySelector('[data-testid="artifact-dock"]')).not.toBeNull()

    act(() => { (c.querySelector('[data-testid="edit-artifact"]') as HTMLButtonElement).click() })
    clickPreviewCard(c)
    await flushPromises()
    expect(confirmBox(c), 'dirty 时点附件必须先确认').not.toBeNull()
    expect(previewTabs(c), '取消前不得注册/打开预览标签').toHaveLength(0)

    act(() => { btn(c, '取消')!.click() })
    await flushPromises()
    expect(confirmBox(c)).toBeNull()
    expect(previewTabs(c), '取消后仍不得开预览').toHaveLength(0)

    // 再次点击 → 确认放弃修改 → 才真正打开预览。
    clickPreviewCard(c)
    await flushPromises()
    act(() => { btn(c, '放弃修改并继续')!.click() })
    await flushPromises()
    expect(previewTabs(c), '确认后才开预览标签').toHaveLength(1)
    expect(openStandaloneMock).not.toHaveBeenCalled()
  })

  it('跨会话：A 的预览标签/内容不进 B；切回 A 仍在', async () => {
    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('看这个报告', [FILE_ATT]))
    const c = await mountApp()
    clickPreviewCard(c)
    await flushPromises()
    expect(previewTabs(c)).toHaveLength(1)
    expect(previewBody(c)).not.toBeNull()

    const b = sessionItem(c, '会话B')
    expect(b).toBeTruthy()
    act(() => { b!.click() })
    await flushPromises()
    expect(previewTabs(c), 'B 会话不得出现 A 的预览标签').toHaveLength(0)
    expect(previewBody(c), 'B 会话不得渲染 A 的 payload').toBeNull()

    const a = sessionItem(c, '会话A')
    act(() => { a!.click() })
    await flushPromises()
    expect(previewTabs(c), '切回 A 标签仍在').toHaveLength(1)
    expect(previewBody(c), '切回 A 内容仍在').not.toBeNull()
  })

  it('正文本地绝对链接 → 右栏 preview:local 标签（不调 openStandalone）', async () => {
    vi.mocked(readFile).mockResolvedValue(new TextEncoder().encode('<html><body>ok</body></html>'))
    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('[打开](file:///D:/apps/x.html)', null))
    const c = await mountApp()

    const a = c.querySelector('a[data-local-file]') as HTMLAnchorElement
    expect(a, '应渲染本地文件链接').toBeTruthy()
    act(() => { a.click() })
    await flushPromises()

    expect(allTabLabels(c), '应出现本地预览标签').toContain('x.html')
    expect(previewBody(c)).not.toBeNull()
    // html 内联 code → srcDoc 沙箱 iframe（不带 allow-same-origin）。
    const frame = c.querySelector('iframe.shtml-frame') as HTMLIFrameElement
    expect(frame).toBeTruthy()
    expect(frame.getAttribute('sandbox')).not.toContain('allow-same-origin')
    expect(openStandaloneMock).not.toHaveBeenCalled()
  })

  it('正文相对链接：按交付物目录解析后进右栏（onOpenLocal 注入生效）', async () => {
    artifactsList.mockResolvedValue({
      deliverables: [deliverable('art-rel', '报告.docx', 'D:/repo/deliverables/报告.docx')],
      sources: [],
    })
    vi.mocked(isTauri).mockReturnValue(true)
    vi.mocked(exists).mockImplementation(async (p: string | URL) => String(p) === 'D:/repo/deliverables/ops-x.html')
    vi.mocked(readFile).mockResolvedValue(new TextEncoder().encode('<html><body>rel</body></html>'))

    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('[打开](ops-x.html)', null))
    const c = await mountApp()
    await flushPromises()

    const a = Array.from(c.querySelectorAll('a')).find((x) => x.getAttribute('href') === 'ops-x.html') as HTMLAnchorElement
    expect(a, '应渲染相对路径链接').toBeTruthy()
    act(() => { a.click() })
    await flushPromises()

    expect(allTabLabels(c), '相对链接应进右栏预览').toContain('ops-x.html')
    expect(previewBody(c)).not.toBeNull()
    expect(openStandaloneMock, '相对链接不得回退独立窗').not.toHaveBeenCalled()
  })

  it('本地读盘晚到 + 已切会话：丢弃结果，不在任何会话开错预览', async () => {
    let resolveRead: (v: Uint8Array) => void = () => {}
    vi.mocked(readFile).mockReturnValue(new Promise<Uint8Array>((resolve) => { resolveRead = resolve }) as never)

    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('[打开](file:///D:/apps/slow.html)', null))
    const c = await mountApp()

    const a = c.querySelector('a[data-local-file]') as HTMLAnchorElement
    act(() => { a.click() }) // 读盘挂起
    const b = sessionItem(c, '会话B')
    act(() => { b!.click() })
    await flushPromises()

    await act(async () => {
      resolveRead(new TextEncoder().encode('<html>late</html>'))
      await Promise.resolve(); await Promise.resolve()
    })
    await flushPromises()

    expect(previewTabs(c), '晚到结果不得在 B 会话开预览').toHaveLength(0)
    const aItem = sessionItem(c, '会话A')
    act(() => { aItem!.click() })
    await flushPromises()
    expect(previewTabs(c), '晚到结果也不得回填 A 会话').toHaveLength(0)
  })

  it('全格式附件都只进右栏 PreviewBody（pdf/docx/xlsx/图片），openStandalone 0 次', async () => {
    act(() => { useChatStore.setState({ serverRunning: { [SID]: true } }) })
    seedMessage(userMsg('看这些', [
      FILE_ATT,
      { type: 'file', filename: '说明.docx', mediaType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document', contentId: '78', url: `/attachments/content/${SID}/78`, base64: null, path: null },
      { type: 'file', filename: '数据.xlsx', mediaType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', contentId: '79', url: `/attachments/content/${SID}/79`, base64: null, path: null },
      { type: 'file', filename: '现场.png', mediaType: 'image/png', contentId: '80', url: `/attachments/content/${SID}/80`, base64: null, path: null },
    ]))
    const c = await mountApp()

    for (let i = 0; i < 4; i++) {
      clickPreviewCard(c, i)
      await flushPromises()
      expect(previewBody(c), `第 ${i} 个附件应渲染 PreviewBody`).not.toBeNull()
    }
    const labels = Array.from(c.querySelectorAll('.rtab-label')).map((x) => x.textContent)
    expect(labels).toEqual(expect.arrayContaining(['报告.pdf', '说明.docx', '数据.xlsx', '现场.png']))
    expect(openStandaloneMock, '全格式都不得回退独立窗').not.toHaveBeenCalled()
  })
})