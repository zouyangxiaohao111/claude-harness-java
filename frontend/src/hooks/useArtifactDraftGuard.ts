import { useCallback, useRef, useState } from 'react'

/**
 * 产物编辑草稿保护（2026-12-07 用户裁定）。
 *
 * <p><b>WHY</b>：统一右栏改为多标签后，切换标签会卸载 `ArtifactDock`（此前只有关闭才卸载），
 * 编辑缓冲随之丢失。这里集中记录「产物 id → 编辑缓冲 + 已加载基线」：
 * <ul>
 *   <li>dirty 判据 = 缓冲 ≠ 基线（单纯进入编辑态不算）；</li>
 *   <li>右栏内切换/关闭先走 {@link UseArtifactDraftGuard.requestLeave}，取消则保持原标签与内容；</li>
 *   <li>会话切换不改导航：缓存保留，回到同一产物且服务端基线未变时恢复草稿。</li>
 * </ul>
 *
 * <p>确认 UI 由调用方渲染（App 使用应用内弹窗；Tauri WebView 中 `window.confirm` 不会真的弹）。
 */

export interface CachedDraft {
  /** 编辑缓冲内容（不是已保存内容）。 */
  content: string
  /** 加载时服务端内容；用于判断缓存是否仍可安全恢复。 */
  baseline: string
}

export interface DraftLeaveAsk {
  artifactId: string
  /** 产物标题（可为空；弹窗文案兜底为「当前产物」）。 */
  label: string
  resolve: (ok: boolean) => void
}

export interface UseArtifactDraftGuard {
  /** 当前待回答的离开确认（null = 无）。 */
  ask: DraftLeaveAsk | null
  /** 回答确认弹窗：true = 放弃修改并继续，false = 取消。 */
  answer: (ok: boolean) => void
  /** 组件上报编辑缓冲（每次内容/基线变化都调用；相等即清缓存）。 */
  reportDraft: (artifactId: string, content: string, baseline: string) => void
  /** 重挂载时取缓存；无修改返回 null。 */
  getCachedDraft: (artifactId: string) => CachedDraft | null
  /** 该产物是否有未保存修改。 */
  isDirty: (artifactId: string) => boolean
  /** 丢弃指定产物的缓存（确认离开时调用）。 */
  clearDraft: (artifactId: string) => void
  /**
   * 请求离开产物：无修改直接 resolve(true)；有修改则挂起，等待 {@link answer}。
   * 确认后清缓存并 resolve(true)，取消 resolve(false) 且缓存保留。
   */
  requestLeave: (artifactId: string | null | undefined, label?: string) => Promise<boolean>
}

export function useArtifactDraftGuard(): UseArtifactDraftGuard {
  const drafts = useRef(new Map<string, CachedDraft>())
  const [ask, setAsk] = useState<DraftLeaveAsk | null>(null)

  const reportDraft = useCallback((artifactId: string, content: string, baseline: string) => {
    if (content === baseline) drafts.current.delete(artifactId)
    else drafts.current.set(artifactId, { content, baseline })
  }, [])

  const getCachedDraft = useCallback((artifactId: string): CachedDraft | null => {
    const hit = drafts.current.get(artifactId)
    if (!hit || hit.content === hit.baseline) return null
    return hit
  }, [])

  const isDirty = useCallback((artifactId: string) => {
    const hit = drafts.current.get(artifactId)
    return !!hit && hit.content !== hit.baseline
  }, [])

  const clearDraft = useCallback((artifactId: string) => {
    drafts.current.delete(artifactId)
  }, [])

  const requestLeave = useCallback(
    (artifactId: string | null | undefined, label = ''): Promise<boolean> => {
      if (!artifactId || !isDirty(artifactId)) return Promise.resolve(true)
      return new Promise<boolean>((resolve) => {
        setAsk({
          artifactId,
          label,
          resolve: (ok) => {
            if (ok) drafts.current.delete(artifactId)
            resolve(ok)
          },
        })
      })
    },
    [isDirty],
  )

  const answer = useCallback((ok: boolean) => {
    setAsk((cur) => {
      cur?.resolve(ok)
      return null
    })
  }, [])

  return { ask, answer, reportDraft, getCachedDraft, isDirty, clearDraft, requestLeave }
}
