// @vitest-environment jsdom
import { act, useEffect } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { useArtifactDraftGuard, type UseArtifactDraftGuard } from '@/hooks/useArtifactDraftGuard'

/**
 * 产物草稿闸门（2026-12-07 用户裁定）。
 *
 * <b>WHY（规则九）</b>：统一右栏多标签会因普通切换卸载编辑组件；若只拦「关闭」，
 * 切 tab / 点运行 / 切文件都会静默丢稿。这里钉住真实语义：
 * 进入编辑不改内容不算 dirty；取消必须保留缓存；确认才丢弃；保存后不得再弹确认。
 */

let container: HTMLDivElement
let root: Root
let api: UseArtifactDraftGuard | null = null

function Host() {
  const guard = useArtifactDraftGuard()
  useEffect(() => { api = guard }, [guard])
  if (!guard.ask) return null
  return (
    <div data-testid="ask" data-artifact={guard.ask.artifactId}>
      <span>{guard.ask.label}</span>
      <button id="cancel" onClick={() => guard.answer(false)}>取消</button>
      <button id="discard" onClick={() => guard.answer(true)}>放弃修改并继续</button>
    </div>
  )
}

async function flush() {
  await act(async () => { await Promise.resolve(); await Promise.resolve() })
}

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
  api = null
  act(() => root.render(<Host />))
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
  api = null
})

describe('useArtifactDraftGuard', () => {
  it('单纯进入编辑（内容=基线）不算 dirty，离开不弹确认', async () => {
    act(() => api!.reportDraft('art-A', 'base', 'base'))
    expect(api!.isDirty('art-A')).toBe(false)
    await expect(api!.requestLeave('art-A', 'A.md')).resolves.toBe(true)
    expect(container.querySelector('[data-testid="ask"]')).toBeNull()
    expect(api!.getCachedDraft('art-A')).toBeNull()
  })

  it('真实修改后取消：Promise=false，缓存与 dirty 都保留', async () => {
    act(() => api!.reportDraft('art-A', 'edited', 'base'))
    expect(api!.isDirty('art-A')).toBe(true)
    expect(api!.getCachedDraft('art-A')).toEqual({ content: 'edited', baseline: 'base' })

    let result: boolean | null = null
    act(() => { void api!.requestLeave('art-A', 'A.md').then((ok) => { result = ok }) })
    await flush()
    expect(container.querySelector('[data-testid="ask"]')!.getAttribute('data-artifact')).toBe('art-A')
    expect(result, '确认框未回答前不得放行').toBeNull()

    act(() => { (container.querySelector('#cancel') as HTMLButtonElement).click() })
    await flush()
    expect(result).toBe(false)
    expect(container.querySelector('[data-testid="ask"]')).toBeNull()
    expect(api!.isDirty('art-A'), '取消后草稿必须还在').toBe(true)
    expect(api!.getCachedDraft('art-A')?.content).toBe('edited')
  })

  it('确认放弃：Promise=true，缓存清理', async () => {
    act(() => api!.reportDraft('art-A', 'edited', 'base'))
    let result: boolean | null = null
    act(() => { void api!.requestLeave('art-A', 'A.md').then((ok) => { result = ok }) })
    await flush()
    act(() => { (container.querySelector('#discard') as HTMLButtonElement).click() })
    await flush()
    expect(result).toBe(true)
    expect(api!.isDirty('art-A')).toBe(false)
    expect(api!.getCachedDraft('art-A')).toBeNull()
  })

  it('保存成功（基线更新为缓冲内容）后不再误弹确认', async () => {
    act(() => api!.reportDraft('art-A', 'edited', 'base'))
    expect(api!.isDirty('art-A')).toBe(true)
    act(() => api!.reportDraft('art-A', 'edited', 'edited'))
    expect(api!.isDirty('art-A')).toBe(false)
    await expect(api!.requestLeave('art-A', 'A.md')).resolves.toBe(true)
    expect(container.querySelector('[data-testid="ask"]')).toBeNull()
  })
})
