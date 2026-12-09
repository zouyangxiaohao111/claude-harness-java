import { useCallback, useMemo, useState } from 'react'
import type { RightPanelTabKey } from '@/types'

/**
 * 统一右栏的标签页状态（2026-12-07）。
 *
 * <p>WHY 按会话隔离：右栏文件/产物/浏览器标签属于具体会话；切换会话后不得把
 * A 会话打开的文件带进 B。终端仍按 `key=sessionId` 重挂（TerminalPanel 自身处理），
 * 这里只保存标签集合与当前标签。
 *
 * <p>收起/展开仍由 App 的 `rightDrawerOpen` 控制（保留原 CSS 与 compact 逻辑）；
 * 本 hook 只管理「哪些标签开着、当前是哪一个」。
 */

interface PanelTabsState {
  tabs: RightPanelTabKey[]
  active: RightPanelTabKey
}

const OVERVIEW: RightPanelTabKey = 'overview'
const GUIDE: RightPanelTabKey = 'guide'
const RUN: RightPanelTabKey = 'run'

/**
 * 稳定初值：每个会话第一次打开时是「概览 + 运行 + 导航」，激活概览。
 *
 * <p>guide 即右上角 + 的新标签页入口（页面显示名「导航」）。它只是**默认入口**，
 * 不锁死：关闭后按现有关闭策略可关，再打开时复用同一个 key；已有会话状态不重置、
 * 也不在每次 render 强制插回（用户关掉就是关掉）。
 *
 * <p>项目能力不丢：projects 不在默认集合里，仍可从概览的「项目文件」下拉、项目文件
 * 弱入口或导航打开；打开后与其它资源标签一样按会话隔离。
 */
const INITIAL_STATE: PanelTabsState = { tabs: [OVERVIEW, RUN, GUIDE], active: OVERVIEW }

export interface UseRightPanelTabs {
  tabs: RightPanelTabKey[]
  active: RightPanelTabKey
  /** 打开（或激活已存在的）标签。 */
  openTab: (key: RightPanelTabKey) => void
  /**
   * 关闭标签。关闭当前标签时回退到左侧最近的非 guide 邻居（没有则右邻，
   * 再没有则概览）；guide 是启动页，不接位。概览本身不可关闭。
   */
  closeTab: (key: RightPanelTabKey) => void
  setActive: (key: RightPanelTabKey) => void
}

export function useRightPanelTabs(sessionId: string): UseRightPanelTabs {
  const [bySession, setBySession] = useState<Record<string, PanelTabsState>>({})

  const state = useMemo(
    () => bySession[sessionId] ?? INITIAL_STATE,
    // bySession 变化即派生；sessionId 切走时自然拿到 INITIAL_STATE
    [bySession, sessionId],
  )

  const openTab = useCallback((key: RightPanelTabKey) => {
    setBySession((prev) => {
      const cur = prev[sessionId] ?? INITIAL_STATE
      const tabs = cur.tabs.includes(key) ? cur.tabs : [...cur.tabs, key]
      return { ...prev, [sessionId]: { tabs, active: key } }
    })
  }, [sessionId])

  const closeTab = useCallback((key: RightPanelTabKey) => {
    if (key === OVERVIEW) return
    setBySession((prev) => {
      const cur = prev[sessionId] ?? INITIAL_STATE
      const idx = cur.tabs.indexOf(key)
      if (idx < 0) return prev
      const tabs = cur.tabs.filter((t) => t !== key)
      if (tabs.length === 0) tabs.push(OVERVIEW)
      // 关闭的是当前标签 → 优先左邻、再右邻，且跳过 guide（启动页不接位）；
      // 兜底 overview，并确保 active 一定存在于 tabs（不指向不存在的标签）。
      let active = cur.active
      if (cur.active === key) {
        const left = [...tabs.slice(0, idx)].reverse().find((t) => t !== GUIDE)
        const right = tabs.slice(idx).find((t) => t !== GUIDE)
        active = left ?? right ?? OVERVIEW
        if (!tabs.includes(active)) tabs.push(active)
      }
      return { ...prev, [sessionId]: { tabs, active } }
    })
  }, [sessionId])

  const setActive = useCallback((key: RightPanelTabKey) => {
    setBySession((prev) => {
      const cur = prev[sessionId] ?? INITIAL_STATE
      if (cur.active === key) return prev
      return { ...prev, [sessionId]: { ...cur, active: key } }
    })
  }, [sessionId])

  return { tabs: state.tabs, active: state.active, openTab, closeTab, setActive }
}
