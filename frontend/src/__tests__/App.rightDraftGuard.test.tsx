// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/App'
import { useChatStore } from '@/stores/chatStore'
import type { SessionArtifacts } from '@/api/artifacts'

/**
 * App 统一右栏「离开编辑中的产物」闸门（2026-12-07 用户裁定）。
 *
 * <b>WHY（规则九）</b>：多标签后普通切换（产物列表、+ 新标签、运行、关闭）都会卸载 ArtifactDock。
 * 只拦标签 × 不够 —— 这里从真实入口点：
 * ① 产物列表切 B；② + → 新标签页；③ 关闭当前产物标签。
 * 断言取消时 active tab / 编辑实例仍是 A；确认后才切/关；保存成 clean 后不误弹。
 * ArtifactDock 用可控桩（真实调用 App 传入的 onDraftChange/onSelect），闸门本身走真实 App 代码。
 */

const SID = 'sess-draft-guard'

vi.mock('@tauri-apps/api/core', () => ({ isTauri: () => false, invoke: vi.fn(async () => undefined) }))
vi.mock('@tauri-apps/api/webview', () => ({ getCurrentWebview: () => ({ onDragDropEvent: () => Promise.resolve(() => {}) }) }))
vi.mock('@tauri-apps/plugin-fs', () => ({ stat: vi.fn(), readFile: vi.fn(), writeTextFile: vi.fn() }))
vi.mock('@tauri-apps/api/event', () => ({ listen: vi.fn(async () => () => {}) }))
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
vi.mock('@/api/projects', () => ({ projectApi: { list: vi.fn(async () => []), create: vi.fn(), bind: vi.fn() } }))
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

/** 可控 ArtifactDock 桩：真实调用 App 传入的 onDraftChange / onSelect。 */
vi.mock('@/components/right/ArtifactDock', () => ({
  ArtifactDock: (props: {
    artifact: { id: string; title: string } | null
    items: Array<{ id: string; title: string }>
    onSelect: (a: { id: string; title: string }) => void
    onDraftChange: (id: string, content: string, baseline: string) => void
  }) => props.artifact ? (
    <div data-testid="artifact-dock" data-artifact-id={props.artifact.id}>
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
vi.mock('@/components/modals/ArtifactPreviewModal', () => ({ ArtifactPreviewModal: () => null }))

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

function deliverable(id: string, title: string) {
  return {
    id, kind: 'deliverable' as const, title,
    localPath: `/abs/${title}`, url: null, sizeBytes: 10,
    summary: null, sourceMessageId: null, updatedAt: '2026-12-07T10:00:00+08:00', directory: false,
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

const dock = (c: HTMLElement) => c.querySelector('[data-testid="artifact-dock"]')
const confirmBox = (c: HTMLElement) => c.querySelector('[aria-label="未保存修改确认"]') as HTMLElement | null
function btn(c: HTMLElement, text: string) {
  return Array.from(c.querySelectorAll('button')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}

describe('[2026-12-07] 统一右栏离开闸门：编辑 A 后切 B / 新标签 / 关闭', () => {
  beforeEach(() => {
    useChatStore.setState({
      sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {},
      agentStatus: 'idle',
    })
    artifactsList.mockReset()
    artifactsList.mockResolvedValue({
      deliverables: [deliverable('art-A', 'A.md'), deliverable('art-B', 'B.html')],
      sources: [],
    })
    capturedOnArtifactPush = null
    localStorage.clear()
  })

  afterEach(() => {
    if (root) act(() => root!.unmount())
    container?.remove()
    container = undefined
    root = undefined
    useChatStore.setState({ sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {} })
  })

  it('产物列表切 B：取消保持 A；确认后才切到 B', async () => {
    const c = await mountApp()
    act(() => { useChatStore.getState().setServerRunning(SID, true) })
    await pushArtifact('art-A')
    expect(dock(c)!.getAttribute('data-artifact-id')).toBe('art-A')

    act(() => { (c.querySelector('[data-testid="edit-artifact"]') as HTMLButtonElement).click() })
    act(() => { (c.querySelector('[data-testid="pick-B"]') as HTMLButtonElement).click() })
    await flushPromises()
    expect(confirmBox(c), 'dirty 切 B 必须先确认').not.toBeNull()
    expect(dock(c)!.getAttribute('data-artifact-id'), '未确认前不得切走').toBe('art-A')

    act(() => { btn(c, '取消')!.click() })
    await flushPromises()
    expect(confirmBox(c)).toBeNull()
    expect(dock(c)!.getAttribute('data-artifact-id'), '取消必须保持 A').toBe('art-A')

    act(() => { (c.querySelector('[data-testid="edit-artifact"]') as HTMLButtonElement).click() })
    act(() => { (c.querySelector('[data-testid="pick-B"]') as HTMLButtonElement).click() })
    await flushPromises()
    act(() => { btn(c, '放弃修改并继续')!.click() })
    await flushPromises()
    expect(dock(c)!.getAttribute('data-artifact-id'), '确认后才切 B').toBe('art-B')
  })

  it('+ 新标签页：dirty 时先确认；clean（保存成功）后不误弹', async () => {
    const c = await mountApp()
    act(() => { useChatStore.getState().setServerRunning(SID, true) })
    await pushArtifact('art-A')

    act(() => { (c.querySelector('[data-testid="edit-artifact"]') as HTMLButtonElement).click() })
    act(() => { (c.querySelector('.rtab-plus') as HTMLButtonElement).click() })
    await flushPromises()
    expect(confirmBox(c), 'dirty 点 + 必须先确认').not.toBeNull()
    expect(c.querySelector('.guide-page'), '未确认前不得打开 guide').toBeNull()

    act(() => { btn(c, '取消')!.click() })
    await flushPromises()
    expect(dock(c)!.getAttribute('data-artifact-id')).toBe('art-A')

    // 保存成功 = 基线更新（真实上报 content===baseline）⇒ 不应再弹
    act(() => { (c.querySelector('[data-testid="save-artifact"]') as HTMLButtonElement).click() })
    act(() => { (c.querySelector('.rtab-plus') as HTMLButtonElement).click() })
    await flushPromises()
    expect(confirmBox(c), 'clean 后不得误弹').toBeNull()
    expect(c.querySelector('.guide-page')).not.toBeNull()
  })

  it('关闭当前产物标签：取消保留标签与编辑内容；确认才关闭并合理回退默认 run', async () => {
    const c = await mountApp()
    act(() => { useChatStore.getState().setServerRunning(SID, true) })
    await pushArtifact('art-A')

    act(() => { (c.querySelector('[data-testid="edit-artifact"]') as HTMLButtonElement).click() })
    const tab = Array.from(c.querySelectorAll('.rtab')).find((t) => t.textContent?.includes('A.md')) as HTMLElement
    expect(tab).toBeTruthy()
    // 点当前标签本身是 no-op ⇒ 不得弹假确认
    act(() => { tab.click() })
    await flushPromises()
    expect(confirmBox(c)).toBeNull()
    act(() => { (tab.querySelector('.rtab-x') as HTMLElement).click() })
    await flushPromises()
    expect(confirmBox(c)).not.toBeNull()
    expect(dock(c), '取消前标签不得关闭').not.toBeNull()

    act(() => { btn(c, '取消')!.click() })
    await flushPromises()
    expect(dock(c)!.getAttribute('data-artifact-id')).toBe('art-A')

    act(() => { (tab.querySelector('.rtab-x') as HTMLElement).click() })
    await flushPromises()
    act(() => { btn(c, '放弃修改并继续')!.click() })
    await flushPromises()
    expect(dock(c), '确认后关闭产物标签').toBeNull()
    // 默认标签集合是 overview/run/guide（projects 不在默认集合）⇒ 关闭产物后按左邻回退 run。
    expect(c.querySelector('.run-tab'), '关闭产物后应回退到默认 run 面板').not.toBeNull()
    expect(c.querySelector('.right-projects-surface'), '不得回退到未默认打开的 projects').toBeNull()
  })
})
