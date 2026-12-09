// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/App'
import { useChatStore } from '@/stores/chatStore'
import type { SessionArtifacts } from '@/api/artifacts'
import { openStandalone } from '@/utils/standalonePreview'

/**
 * [2026-12-08 右栏与预览双通道修复 · App 层守门]
 *
 * <b>WHY（规则九）</b>：产物自动推送已经在右栏打开了 `artifact:<id>` 标签；用户再点同一张
 * 产物卡时，旧实现会按类型走 `openStandalone()` 另开独立窗口 ⇒「小右栏 + 独立预览」两份。
 * 本文件从真实入口（自动推送回调 + 右栏产物卡）钉住：**所有产物只走右栏标签**，
 * `openStandalone` 调用恒为 0；切换/打开仍经过草稿闸门（取消不留下半个切换）。
 *
 * <p>产物组件用可控桩：把当前打开的 artifact id 写进 DOM，并真实调用 App 的
 * onDraftChange / onSelect，闸门走真实 App 代码。
 */

const SID = 'sess-right-single'

vi.mock('@tauri-apps/api/core', () => ({ isTauri: () => false, invoke: vi.fn(async () => undefined) }))
vi.mock('@tauri-apps/api/webview', () => ({ getCurrentWebview: () => ({ onDragDropEvent: () => Promise.resolve(() => {}) }) }))
vi.mock('@tauri-apps/plugin-fs', () => ({ stat: vi.fn(), readFile: vi.fn(), writeTextFile: vi.fn() }))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn(async () => () => {}) }))

/** 唯一会被断言的旧通道：修复后必须 0 次。 */
vi.mock('@/utils/standalonePreview', () => ({
  openStandalone: vi.fn(),
  previewKindOfPath: () => null,
  // App 现导入的预览通道函数（本文件不断言它们，补齐仅为模块导出完整）。
  previewKindOfAttachment: () => 'file',
  previewTokenOf: () => 'x',
  trimItemForTransfer: (item: unknown) => item,
}))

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
    list: vi.fn(async () => [{ id: SID, title: '会话', modelName: 'ds-openai/deepseek-v4-flash', mainProjectId: 'proj-app' }]),
    create: vi.fn(), remove: vi.fn(), update: vi.fn(),
    activeToday: vi.fn(async () => ({ ids: [] })),
  },
}))
vi.mock('@/api/sessionFiles', () => ({ sessionFilesApi: { list: vi.fn(async () => []), diff: vi.fn(), revert: vi.fn() } }))
vi.mock('@/api/projects', () => ({
  projectApi: {
    list: vi.fn(async () => []),
    create: vi.fn(), bind: vi.fn(),
    files: vi.fn(async () => []),
    file: vi.fn(), write: vi.fn(),
  },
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
vi.mock('@/components/modals/FileViewModal', () => ({
  FileViewModal: ({ path }: { path: string }) => <div data-testid="file-view" data-path={path} />,
}))

/** 可控产物桩：打开哪一条写进 DOM，并把真实 onDraftChange / onSelect 暴露成按钮。 */
vi.mock('@/components/right/ArtifactDock', () => ({
  ArtifactDock: (props: {
    artifact: { id: string; title: string } | null
    items: Array<{ id: string; title: string }>
    onSelect: (a: { id: string; title: string }) => void
    onDraftChange: (id: string, content: string, baseline: string) => void
  }) => props.artifact ? (
    <div data-testid="artifact-dock" data-artifact-id={props.artifact.id}>{props.artifact.title}
      <button data-testid="edit-artifact" onClick={() => props.onDraftChange(props.artifact!.id, 'edited', 'base')}>改内容</button>
      <button data-testid="save-artifact" onClick={() => props.onDraftChange(props.artifact!.id, 'base', 'base')}>已保存</button>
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

let capturedOnArtifactPush: ((sid: string, payload: {
  artifactId: string | null
  kind: 'deliverable' | 'source' | null
  created: boolean
}) => void) | null = null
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
vi.mock('@/hooks/useFirstRunGuide', () => ({
  useFirstRunGuide: () => ({ active: false, done: true, stepIndex: 0, steps: [], onNext: () => {}, onSkip: () => {} }),
}))
vi.mock('@/hooks/useTierInheritGuide', () => ({
  useTierInheritGuide: () => ({ active: false, mainModelName: null, extrasAllUnset: false, apply: async () => {}, dismiss: () => {} }),
}))
vi.mock('@/hooks/useCommandQueue', () => ({
  useCommandQueue: () => ({ queuedCommands: [], setQueued: () => {}, refresh: async () => {}, popEditable: async () => null }),
}))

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

function deliverable(id: string, title: string, updatedAt = '2026-12-08T10:00:00+08:00') {
  return {
    id, kind: 'deliverable' as const, title,
    localPath: `/abs/${title}`, url: null, sizeBytes: 10,
    summary: null, sourceMessageId: null, updatedAt, directory: false,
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

const dockId = (c: HTMLElement) => c.querySelector('[data-testid="artifact-dock"]')?.getAttribute('data-artifact-id')
const confirmBox = (c: HTMLElement) => c.querySelector('[aria-label="未保存修改确认"]') as HTMLElement | null
function btn(c: HTMLElement, text: string) {
  return Array.from(c.querySelectorAll('button')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}
function tab(c: HTMLElement, text: string) {
  return Array.from(c.querySelectorAll('.rtab')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}
/** + → guide → 「产物」行：进入产物卡片面板。 */
async function openArtifactsTab(c: HTMLElement) {
  act(() => { (c.querySelector('.rtab-plus') as HTMLButtonElement).click() })
  await flushPromises()
  const row = Array.from(c.querySelectorAll('.guide-row')).find((b) => b.textContent?.includes('产物')) as HTMLElement | undefined
  expect(row, 'guide 中必须有「产物」入口').toBeTruthy()
  act(() => { row!.click() })
  await flushPromises()
}

describe('[2026-12-08] 产物预览单一通道（右栏标签，不再另开独立窗）', () => {
  beforeEach(() => {
    useChatStore.setState({
      sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {},
      agentStatus: 'idle',
    })
    artifactsList.mockReset()
    artifactsList.mockResolvedValue({ deliverables: [], sources: [] })
    capturedOnArtifactPush = null
    vi.mocked(openStandalone).mockClear()
    localStorage.clear()
  })

  afterEach(() => {
    if (root) act(() => root!.unmount())
    container?.remove()
    container = undefined
    root = undefined
    useChatStore.setState({ sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {} })
  })

  it('⭐ 自动推送后手点同一产物：仍然只有这一个标签，openStandalone 0 次', async () => {
    artifactsList.mockResolvedValue({
      deliverables: [deliverable('art-pdf', '报告.pdf')],
      sources: [],
    })
    const c = await mountApp()
    act(() => { useChatStore.getState().setServerRunning(SID, true) })
    await pushArtifact('art-pdf')
    expect(dockId(c)).toBe('art-pdf')

    await openArtifactsTab(c)
    const card = Array.from(c.querySelectorAll('.artifact-card')).find((x) => x.textContent?.includes('报告.pdf')) as HTMLElement
    expect(card).toBeTruthy()
    act(() => { card.click() })
    await flushPromises()

    expect(dockId(c), '同一产物点击应复用已有标签').toBe('art-pdf')
    expect(openStandalone).not.toHaveBeenCalled()
    expect(
      c.querySelector('.right.right-drawer [data-testid="artifact-dock"]'),
      '产物内容必须落在同一右栏抽屉内（不是独立 Dock / 弹窗）',
    ).not.toBeNull()
    const pdfTabs = Array.from(c.querySelectorAll('.rtab')).filter((t) => t.textContent?.includes('报告.pdf'))
    expect(pdfTabs.length, '同一 artifact 不得出现两个标签').toBe(1)
  })

  it('⭐ docx / pdf / xlsx / 图片：全部进右栏标签，openStandalone 0 次', async () => {
    artifactsList.mockResolvedValue({
      deliverables: [
        deliverable('art-pdf', '报告.pdf', '2026-12-08T10:00:00+08:00'),
        deliverable('art-docx', '方案.docx', '2026-12-08T09:00:00+08:00'),
        deliverable('art-xlsx', '数据.xlsx', '2026-12-08T08:00:00+08:00'),
        deliverable('art-img', '现场照片.png', '2026-12-08T07:00:00+08:00'),
      ],
      sources: [],
    })
    const c = await mountApp()
    act(() => { useChatStore.getState().setServerRunning(SID, true) })
    await pushArtifact('art-pdf')
    await openArtifactsTab(c)

    for (const [id, title] of [
      ['art-docx', '方案.docx'],
      ['art-xlsx', '数据.xlsx'],
      ['art-img', '现场照片.png'],
    ] as const) {
      const productsTab = tab(c, '产物')
      expect(productsTab, '产物标签应常驻').toBeTruthy()
      act(() => { productsTab!.click() })
      await flushPromises()
      const card = Array.from(c.querySelectorAll('.artifact-card')).find((x) => x.textContent?.includes(title)) as HTMLElement
      expect(card, `${title} 卡片应存在`).toBeTruthy()
      act(() => { card.click() })
      await flushPromises()
      expect(dockId(c), `${title} 必须打开在右栏` ).toBe(id)
    }
    expect(openStandalone).not.toHaveBeenCalled()
  })

  it('⭐ dirty 草稿切产物先确认：取消保持原产物；确认后才切，且不另开窗', async () => {
    artifactsList.mockResolvedValue({
      deliverables: [deliverable('art-A', 'A.pdf'), deliverable('art-B', 'B.docx')],
      sources: [],
    })
    const c = await mountApp()
    act(() => { useChatStore.getState().setServerRunning(SID, true) })
    await pushArtifact('art-A')

    act(() => { (c.querySelector('[data-testid="edit-artifact"]') as HTMLButtonElement).click() })
    await flushPromises()
    act(() => { (c.querySelector('.rtab-plus') as HTMLButtonElement).click() })
    await flushPromises()
    expect(confirmBox(c), 'dirty 离开当前产物必须先确认').not.toBeNull()
    expect(dockId(c), '取消前不得切走').toBe('art-A')

    act(() => { btn(c, '取消')!.click() })
    await flushPromises()
    expect(confirmBox(c)).toBeNull()
    expect(dockId(c), '取消必须保持 A').toBe('art-A')

    act(() => { (c.querySelector('.rtab-plus') as HTMLButtonElement).click() })
    await flushPromises()
    act(() => { btn(c, '放弃修改并继续')!.click() })
    await flushPromises()
    expect(c.querySelector('.guide-page'), '确认后才进入 guide').not.toBeNull()

    await openArtifactsTab(c)
    const b = Array.from(c.querySelectorAll('.artifact-card')).find((x) => x.textContent?.includes('B.docx')) as HTMLElement
    expect(b).toBeTruthy()
    act(() => { b.click() })
    await flushPromises()
    expect(dockId(c), '确认后才切到 B').toBe('art-B')
    expect(openStandalone).not.toHaveBeenCalled()
  })
})