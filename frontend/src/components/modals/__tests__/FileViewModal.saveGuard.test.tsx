// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FileViewModal } from '../FileViewModal'
import { projectApi } from '@/api/projects'

/**
 * [2026-12-07 独立核验] 文件标签复用时的错写回归。
 *
 * <b>WHY（规则九）</b>：统一右栏把「项目文件」做成可复用的标签实例。A 文件进入编辑后切到 B，
 * 若 B 仍在加载，`editorRef` 里还是 A 的内容而 props 已是 B ⇒ 旧实现会把 A 的内容写进 B。
 * 这里钉住两层防护：App 侧 key 重挂 + 组件内「加载中/已加载键不匹配拒写」。
 * 断言必须是 **write 的实际 path/content**，只断言按钮存在或 key 存在都不够。
 */

const monacoState = vi.hoisted(() => ({
  created: [] as Array<{ value: string; getValue: () => string; setValue: (v: string) => void;
    updateOptions: ReturnType<typeof vi.fn>; dispose: ReturnType<typeof vi.fn>; opts: Record<string, unknown> }>,
}))

vi.mock('@/api/projects', () => ({ projectApi: { file: vi.fn(), write: vi.fn(async () => undefined) } }))
vi.mock('@/utils/monaco', () => ({
  monaco: {
    editor: {
      create: vi.fn((_el: HTMLElement, opts: Record<string, unknown>) => {
        const ed = {
          value: String(opts.value ?? ''),
          getValue() { return ed.value },
          setValue(v: string) { ed.value = v },
          updateOptions: vi.fn(),
          dispose: vi.fn(),
          opts,
        }
        monacoState.created.push(ed)
        return ed
      }),
    },
  },
  monacoLangOf: () => 'typescript',
  MONACO_COMMON_OPTS: {},
}))
vi.mock('@/utils/standalonePreview', () => ({ openStandalone: vi.fn(), previewKindOfPath: () => null }))

let container: HTMLDivElement
let root: Root

function deferred<T>() {
  let resolve!: (v: T) => void
  const promise = new Promise<T>((r) => { resolve = r })
  return { promise, resolve }
}

function show(path: string) {
  act(() => {
    root.render(<FileViewModal projectId="p1" path={path} close={() => {}} />)
  })
}

async function flush() {
  await act(async () => { await Promise.resolve(); await Promise.resolve() })
}

const lastEditor = () => monacoState.created[monacoState.created.length - 1]

function button(text: string): HTMLButtonElement {
  const b = Array.from(container.querySelectorAll('button')).find((x) => (x.textContent ?? '').includes(text))
  if (!b) throw new Error(`button not found: ${text}`)
  return b as HTMLButtonElement
}

describe('[2026-12-07] FileViewModal 切文件错写防护', () => {
  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    monacoState.created.length = 0
    vi.mocked(projectApi.file).mockReset()
    vi.mocked(projectApi.write).mockClear()
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => { root?.unmount() })
    container.remove()
    vi.clearAllMocks()
  })

  it('⭐ A 编辑中切 B（B 延迟）⇒ 加载期保存被拒；B 就绪后只写 B 的路径与内容', async () => {
    const bPending = deferred<{ content: string; size: number }>()
    vi.mocked(projectApi.file).mockImplementation(((_pid: string, p: string) => (
      p === 'a.ts'
        ? Promise.resolve({ content: 'A content', size: 9 })
        : bPending.promise
    )) as never)

    show('a.ts')
    await flush()
    act(() => { button('编辑').click() })
    await flush()
    lastEditor().value = 'A edited'

    show('b.ts')
    await flush()
    // B 仍在加载：此时点「编辑」再点「保存」，⛔ 不得把 A 的内容写到 b.ts
    act(() => { button('编辑').click() })
    await flush()
    act(() => { button('保存').click() })
    await flush()
    expect(projectApi.write).not.toHaveBeenCalled()

    await act(async () => {
      bPending.resolve({ content: 'B content', size: 9 })
      await Promise.resolve()
      await Promise.resolve()
    })
    expect(lastEditor().value, 'B 就绪后编辑器必须是 B 的内容').toBe('B content')
    lastEditor().value = 'B edited'

    act(() => { button('保存').click() })
    await flush()

    expect(projectApi.write).toHaveBeenCalledTimes(1)
    expect(vi.mocked(projectApi.write).mock.calls[0]).toEqual(['p1', 'b.ts', 'B edited'])
    expect(vi.mocked(projectApi.write).mock.calls.some((c) => String(c[2]).includes('A edited'))).toBe(false)
  })

  it('旧文件的读取晚到 ⇒ 不覆盖新文件内容', async () => {
    const aPending = deferred<{ content: string; size: number }>()
    vi.mocked(projectApi.file).mockImplementation(((_pid: string, p: string) => (
      p === 'a.ts'
        ? aPending.promise
        : Promise.resolve({ content: 'B content', size: 9 })
    )) as never)

    show('a.ts')
    await flush()
    show('b.ts')
    await flush()
    expect(lastEditor().value).toBe('B content')

    await act(async () => {
      aPending.resolve({ content: 'A late content', size: 14 })
      await Promise.resolve()
      await Promise.resolve()
    })

    expect(lastEditor().value, 'A 的晚到读取不得替换 B').toBe('B content')
    expect(monacoState.created.some((e) => e.value.includes('A late content'))).toBe(false)
  })

  it('Markdown 点「编辑」⇒ 新建的 Monaco 必须可写（readOnly=false），不能按钮编辑中但编辑器只读', async () => {
    const md = '# 标题\n\n正文'
    vi.mocked(projectApi.file).mockResolvedValue({ content: md, size: md.length } as never)

    show('说明.md')
    await flush()
    expect(monacoState.created.length, '预览态不创建 Monaco').toBe(0)

    act(() => { button('编辑').click() })
    await flush()

    expect(monacoState.created.length).toBe(1)
    expect(lastEditor().opts.readOnly).toBe(false)
  })
})
