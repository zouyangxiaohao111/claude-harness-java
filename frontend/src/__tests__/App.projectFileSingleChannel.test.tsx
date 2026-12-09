// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from '@/App'
import { useChatStore } from '@/stores/chatStore'
import { openStandalone } from '@/utils/standalonePreview'

/**
 * [2026-12-08 右栏与预览双通道修复 · 项目文件单一通道]
 *
 * <b>WHY（规则九）</b>：旧 `openProjectFile` 对 docx/xlsx/pdf/图片/音视频调用
 * `openStandalone()` 另开独立窗，而右栏保持 368px ⇒「小右栏 + 独立预览」。
 * 修复后**所有格式**都进入右栏 `file:<projectId>:<path>` 标签，文件内容由
 * FileViewModal 按类型内嵌（二进制用 raw 端点，HTML 用沙箱 iframe）。
 * 本文件用真实 RightPanel 文件树点击，逐个格式断言只出现 file 标签、`openStandalone` 0 次。
 */

const SID = 'sess-project-single'
const PID = 'proj-app'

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
    list: vi.fn(async () => [{ id: SID, title: '会话', modelName: 'ds-openai/deepseek-v4-flash', mainProjectId: PID }]),
    create: vi.fn(), remove: vi.fn(), update: vi.fn(),
    activeToday: vi.fn(async () => ({ ids: [] })),
  },
}))

const FILES = [
  '交付/报告.docx',
  '交付/数据.xlsx',
  '交付/方案.pdf',
  '交付/现场.png',
  '交付/演示.mp4',
  '交付/录音.mp3',
  '交付/说明.md',
  '交付/页面.html',
  'src/index.ts',
]
const fileNodes = FILES.map((path) => ({ name: path.split('/').pop()!, path, type: 'file' as const, children: null }))

vi.mock('@/api/projects', () => ({
  projectApi: {
    list: vi.fn(async () => [{
      id: PID, name: '项目A', path: '/p', branch: 'main', dirty: 0, agents: 0,
      lastIndexedAt: null, bound: true,
    }]),
    create: vi.fn(), bind: vi.fn(),
    files: vi.fn(async () => fileNodes),
    file: vi.fn(), write: vi.fn(),
  },
}))
vi.mock('@/api/sessionFiles', () => ({ sessionFilesApi: { list: vi.fn(async () => []), diff: vi.fn(), revert: vi.fn() } }))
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
vi.mock('@/components/right/ArtifactDock', () => ({
  ArtifactDock: () => <div data-testid="artifact-dock" />,
}))
vi.mock('@/api/artifacts', () => ({
  artifactsApi: { list: vi.fn(async () => ({ deliverables: [], sources: [] })), content: vi.fn(), raw: vi.fn(), saveContent: vi.fn() },
}))
vi.mock('@/hooks/useChatSocket', () => ({ useChatSocket: () => ({ clientRef: { current: null } }) }))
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

function tab(c: HTMLElement, text: string) {
  return Array.from(c.querySelectorAll('.rtab')).find((b) => b.textContent?.includes(text)) as HTMLButtonElement | undefined
}
function fileNode(c: HTMLElement, name: string) {
  return Array.from(c.querySelectorAll('.file-tree-node.file')).find((n) => n.textContent?.includes(name)) as HTMLElement | undefined
}

describe('[2026-12-08] 项目文件单一通道（全部格式进右栏 file 标签）', () => {
  beforeEach(() => {
    useChatStore.setState({
      sessions: [], serverRunning: {}, streamOrder: {}, streams: {}, messages: {},
      agentStatus: 'idle',
    })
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

  it('⭐ docx/xlsx/pdf/图片/音视频/markdown/html/ts 全部只开 file 标签，openStandalone 0 次', async () => {
    const c = await mountApp()
    // 统一右栏默认初始标签是「概览」（overview/run/guide，projects 不在默认集合）。
    // 从当前真实入口「概览 → 项目文件」进入 projects（不再依赖已删除的默认「项目」tab）。
    const projectsEntry = c.querySelector('.ro-quiet-link') as HTMLButtonElement | null
    expect(projectsEntry, '概览应提供「项目文件」入口').toBeTruthy()
    act(() => { projectsEntry!.click() })
    await flushPromises()
    expect(c.querySelectorAll('.file-tree-node.file').length, '文件树应渲染').toBe(FILES.length)

    for (const path of FILES) {
      // 回到项目标签再点下一个文件（file 标签已激活时项目标签仍在）
      const projectsTab = tab(c, '项目')
      expect(projectsTab, '项目标签应常驻').toBeTruthy()
      act(() => { projectsTab!.click() })
      await flushPromises()
      const node = fileNode(c, path.split('/').pop()!)
      expect(node, `${path} 文件节点应存在`).toBeTruthy()
      act(() => { node!.click() })
      await flushPromises()
      expect(c.querySelector('[data-testid="file-view"]')?.getAttribute('data-path'), `${path} 应进入 file 标签`).toBe(path)
    }
    expect(openStandalone, '项目文件不得再走独立预览窗').not.toHaveBeenCalled()
  })
})