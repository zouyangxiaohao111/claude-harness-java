/**
 * 全应用滚动条「默认隐藏 / 精确触发显示」的安装器。
 *
 * 2026-12-08 用户裁定：滚动条静止时视觉隐藏但**宽度不变**；滚动/悬停时显示，停 900ms 隐。
 * 2026-12-09 用户最新裁定（覆盖此前“仅主对话”）：**任何页面都是如此** ——
 *   - 指针停在内容区一律不显示（不再 `:has(*:hover)` / `:focus-within` 自动显示）；
 *   - 只有指针精确进入滚动条轨道/滑块命中区（`.sb-hover`）才显示；
 *   - 只有“连续快 wheel”（`.sb-scrolling`）或键盘主动滚动才显示；
 *   - 慢滚 / 单 notch / 程序性 scroll（scrollTop=、自动滚底）不显示；
 *   - 拖拽滑块期间保持显示；停滚约 900ms 后隐藏；
 *   - touch / forced-colors / contrast-more 由 CSS 媒体查询常显（JS 不参与）。
 *
 * 与 `styles/scrollbar-autohide.css` 配套：CSS 负责两条通道（WebKit `::-webkit-scrollbar`
 * 与标准 `scrollbar-color`）的可见性，本模块负责 CSS 做不到的事：
 *   1) wheel：找**真实滚动消费源**（不是把 delta 计给所有祖先；内层到底会链到父层），
 *      按该容器主轴尺寸归一、按容器独立采样，连续快滚才挂 `.sb-scrolling`；
 *   2) scroll：只让 rect 缓存失效，**不再**“任意滚动即显示”（程序性滚底不能冒充用户）；
 *   3) gutter：指针进入某容器自己的滚动条槽位时挂 `.sb-hover`；内容→槽位的同 target 路径
 *      用**该容器局部** `pointermove` 兜底（rect 缓存，内容区移动不读布局）；
 *   4) 键盘：Page/方向/Home/End 直接挂 `.sb-scrolling`（无障碍，不受速度门槛）；
 *   5) 拖拽滑块：按下槽位即锁定 hover，避免 900ms 中途消失。
 *
 * 成本与安全：
 *   - 不用 document 级每 mousemove 查全 DOM / getBoundingClientRect；
 *   - 局部监听用 WeakRef 登记，卸载时精确摘除，不持有已卸载容器造成泄漏；
 *   - 不 preventDefault、不碰键盘/触摸默认行为，绝不抢滚动；
 *   - 安装成功最后一步才给 `<html>` 打 `data-sb-autohide`；任何异常都回滚并保持「常显」（fail-open）。
 */

export const SCROLLBAR_AUTOHIDE_ATTR = 'data-sb-autohide'
export const SCROLLBAR_HOVER_CLASS = 'sb-hover'
export const SCROLLBAR_SCROLLING_CLASS = 'sb-scrolling'
/** 滚动停止后拇指保留时长：原生滚动条颜色不可动画，到点直接隐去（不做淡出）。 */
export const SCROLLBAR_LINGER_MS = 900
/** 槽宽/槽高读不到真实值时的保守命中容差（px）。 */
export const SCROLLBAR_GUTTER_HIT_PX = 14

/* --------------------------------------------------------------------------
 * 快滚阈值（2026-12-09 上一批实现默认，非用户裁定；本批不擅自改数）
 * ------------------------------------------------------------------------ */
/** 快滚判定的滚动窗口（ms）。 */
export const FAST_WHEEL_WINDOW_MS = 160
/** 快滚窗口内至少需要的 wheel 事件数：排除单次 notch / 单次小幅滚动。 */
export const FAST_WHEEL_MIN_EVENTS = 3
/** 快滚阈值：每秒滚动距离 ≥ N 个容器主轴尺寸（按主轴归一，避免矮/窄容器误判）。 */
export const FAST_WHEEL_RATIO_PER_SEC = 1.2
/** 最短耗时下限（ms）：同帧事件会导致 elapsed≈0 ⇒ 用下限避免除零/无穷大。 */
export const FAST_WHEEL_MIN_ELAPSED_MS = 24
/** `deltaMode === DOM_DELTA_LINE` 时一行折算的像素（Chromium 常见 16px）。 */
export const WHEEL_LINE_HEIGHT_PX = 16

/** 键盘滚动：方向键/翻页/首尾（不含空格，避免按钮/输入误触）。 */
const KEYBOARD_SCROLL_KEYS: Record<string, { axis: 'x' | 'y'; delta: number }> = {
  ArrowUp: { axis: 'y', delta: -1 },
  ArrowDown: { axis: 'y', delta: 1 },
  PageUp: { axis: 'y', delta: -1 },
  PageDown: { axis: 'y', delta: 1 },
  Home: { axis: 'y', delta: -1 },
  End: { axis: 'y', delta: 1 },
}

export type WheelSample = { t: number; distance: number }

/** 判断一个 wheel 事件序列在 `now` 时刻是否构成「连续快速滚动」。 */
export function isFastWheelBurst(
  samples: readonly WheelSample[],
  mainAxisSize: number,
  now: number,
): boolean {
  let count = 0
  let distance = 0
  let oldest = now
  for (const sample of samples) {
    if (now - sample.t > FAST_WHEEL_WINDOW_MS) continue
    count += 1
    distance += sample.distance
    if (sample.t < oldest) oldest = sample.t
  }
  if (count < FAST_WHEEL_MIN_EVENTS) return false
  const elapsed = Math.max(now - oldest, FAST_WHEEL_MIN_ELAPSED_MS)
  const speed = (distance / elapsed) * 1000
  return speed / Math.max(mainAxisSize, 1) >= FAST_WHEEL_RATIO_PER_SEC
}

/** 把 wheel 的 delta 归一成像素距离（像素/行/页三种 deltaMode；页按主轴尺寸）。 */
export function normalizeWheelDistance(event: WheelEvent, mainAxisSize: number): number {
  const raw = Math.max(Math.abs(event.deltaX), Math.abs(event.deltaY))
  if (event.deltaMode === 1) return raw * WHEEL_LINE_HEIGHT_PX
  if (event.deltaMode === 2) return raw * Math.max(mainAxisSize, 1)
  return raw
}

/** 元素在某轴上是否“由本方案管理的原生滚动容器”（overflow 可滚 + 确实有溢出）。 */
function isOverflowScrollAxis(el: HTMLElement, axis: 'x' | 'y'): boolean {
  if (typeof getComputedStyle !== 'function') return false
  let overflow = ''
  try {
    const cs = getComputedStyle(el)
    overflow = axis === 'x' ? cs.overflowX : cs.overflowY
  } catch {
    return false
  }
  if (!/^(auto|scroll|overlay)$/.test(overflow)) return false
  return axis === 'x'
    ? el.scrollWidth > el.clientWidth + 1
    : el.scrollHeight > el.clientHeight + 1
}

/** 某轴可滚动距离。 */
function scrollExtent(el: HTMLElement, axis: 'x' | 'y'): number {
  return axis === 'x' ? el.scrollWidth - el.clientWidth : el.scrollHeight - el.clientHeight
}

/**
 * 该轴是否还能朝 `delta` 方向继续滚。
 * 纵向用 scrollTop 精确判边界；横向（含 RTL 的 scrollLeft 符号差异）只给宽容判定，
 * 避免 RTL 下把“还能滚”误判成“到底”而错误地把 wheel 计给父层。
 */
function canScrollAxis(el: HTMLElement, axis: 'x' | 'y', delta: number): boolean {
  const max = scrollExtent(el, axis)
  if (max <= 0) return false
  if (axis === 'x') return true
  const pos = el.scrollTop
  return delta > 0 ? pos < max - 1 : pos > 1
}

/** 文档级滚动的规范根（viewport 滚动条挂在根元素上，而不是某个内部 div）。 */
function documentScrollRoot(): HTMLElement | null {
  if (typeof document === 'undefined') return null
  const root = (document.scrollingElement as HTMLElement | null) || document.documentElement
  return root ?? null
}

/**
 * 从事件目标向上找“真实滚动消费源”：该轴可滚、有溢出、且还能朝 delta 方向滚。
 * 内层到底后继续同方向会自然落到父层；都没有则回退 document 根（只判溢出，不判 overflow CSS）。
 */
function findScrollConsumer(target: Element, dx: number, dy: number): HTMLElement | null {
  const axis: 'x' | 'y' = Math.abs(dx) > Math.abs(dy) ? 'x' : 'y'
  const delta = axis === 'x' ? dx : dy
  if (!delta) return null
  let el: Element | null = target
  while (el) {
    if (el instanceof HTMLElement) {
      if (isOverflowScrollAxis(el, axis) && canScrollAxis(el, axis, delta)) return el
      // html/body 的 viewport 滚动不依赖自身 overflow 声明：单独按根处理。
      if (el === document.body || el === document.documentElement) {
        const root = documentScrollRoot()
        if (root && scrollExtent(root, axis) > 0 && canScrollAxis(root, axis, delta)) return root
      }
    }
    el = el.parentElement
  }
  const root = documentScrollRoot()
  if (root && scrollExtent(root, axis) > 0 && canScrollAxis(root, axis, delta)) return root
  return null
}

let installed = false
let dispose: (() => void) | null = null

const nowMs = (): number =>
  typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now()

/** WeakRef 在 ES2020 lib 下无类型，用最小结构类型 + 运行时探测，避免升级 lib。 */
type WeakRefLike = { deref: () => HTMLElement | undefined }
type WeakRefCtorLike = new (target: HTMLElement) => WeakRefLike
const WeakRefCtor: WeakRefCtorLike | undefined =
  typeof globalThis !== 'undefined'
    ? ((globalThis as unknown as { WeakRef?: WeakRefCtorLike }).WeakRef ?? undefined)
    : undefined

/** 文档根 viewport 滚动条的槽位命中（根滚动条不在某个内部 div 的 rect 里）。 */
function rootScrollGutterHit(root: HTMLElement, x: number, y: number): boolean {
  if (typeof window === 'undefined') return false
  const vSlot = Math.max(window.innerWidth - root.clientWidth, 0)
  const hSlot = Math.max(window.innerHeight - root.clientHeight, 0)
  const nearVertical =
    root.scrollHeight > root.clientHeight + 1 &&
    vSlot > 0 &&
    x >= window.innerWidth - vSlot - 1 &&
    x <= window.innerWidth
  const nearHorizontal =
    root.scrollWidth > root.clientWidth + 1 &&
    hSlot > 0 &&
    y >= window.innerHeight - hSlot - 1 &&
    y <= window.innerHeight
  return nearVertical || nearHorizontal
}

/**
 * 安装全局滚动条自动隐藏。返回是否安装成功（供测试与调用方判断 fail-open 状态）。
 * 重复调用幂等：已安装时直接返回 true，不会重复挂监听。
 */
export function installScrollbarAutoHide(): boolean {
  if (typeof document === 'undefined' || typeof window === 'undefined') return false
  if (installed) return true

  const timers = new WeakMap<HTMLElement, ReturnType<typeof setTimeout>>()
  const activeTimers = new Set<ReturnType<typeof setTimeout>>()
  /** 当前挂着 `.sb-scrolling` 的元素集合：只用于卸载时清 class，计时器到点即从中删除，size 有界。 */
  const scrollingEls = new Set<HTMLElement>()
  /** 每个滚动消费源的 wheel 采样（WeakMap：随节点回收，容器之间互不共享/累计）。 */
  const wheelSamples = new WeakMap<HTMLElement, WheelSample[]>()
  /** rect 缓存：进入 / resize / 任意滚动（含嵌套位置变化）后失效；内容区移动不读布局。 */
  type RectEntry = { rect: DOMRect; epoch: number; rtl: boolean }
  const rectCache = new WeakMap<HTMLElement, RectEntry>()
  const rectDirty = new WeakSet<HTMLElement>()
  let rectEpoch = 0

  let hovered: HTMLElement | null = null
  /** 按住滚动条拖拽中的容器：此时禁止任何「指针离开」逻辑摘掉 hover，避免拖到一半拇指消失。 */
  let dragging: HTMLElement | null = null

  /** 局部监听（只挂在真正可滚的目标上）；用 WeakRef 登记以便卸载时精确摘除且不阻止回收。 */
  type LocalHandler = { move: EventListener; leave: EventListener; opts: AddEventListenerOptions }
  const localHandlers = new WeakMap<HTMLElement, LocalHandler>()
  const localRefs = new Set<WeakRefLike>()
  /** 无 WeakRef 的旧环境回退（极少；仅避免运行时报错，可能持有少量强引用）。 */
  const localStrong = new Set<HTMLElement>()

  /** 统一记录文档/窗口级监听器，安装失败/卸载时按同一份清单精确摘除（含后挂的局部监听）。 */
  type ListenerEntry = {
    target: EventTarget
    type: string
    fn: EventListener
    opts?: AddEventListenerOptions | boolean
  }
  const listeners: ListenerEntry[] = []
  const listen = (
    target: EventTarget,
    type: string,
    fn: EventListener,
    opts?: AddEventListenerOptions | boolean,
  ) => {
    target.addEventListener(type, fn, opts)
    listeners.push({ target, type, fn, opts })
  }

  const setHover = (el: HTMLElement | null) => {
    if (hovered === el) return
    if (hovered) hovered.classList.remove(SCROLLBAR_HOVER_CLASS)
    hovered = el
    if (el) el.classList.add(SCROLLBAR_HOVER_CLASS)
  }

  const markScrolling = (el: HTMLElement) => {
    el.classList.add(SCROLLBAR_SCROLLING_CLASS)
    scrollingEls.add(el)
    const prev = timers.get(el)
    if (prev !== undefined) {
      clearTimeout(prev)
      activeTimers.delete(prev)
    }
    const timer = setTimeout(() => {
      activeTimers.delete(timer)
      timers.delete(el)
      el.classList.remove(SCROLLBAR_SCROLLING_CLASS)
      scrollingEls.delete(el)
    }, SCROLLBAR_LINGER_MS)
    timers.set(el, timer)
    activeTimers.add(timer)
  }

  /** 读取（或按脏标记/epoch 重读）元素 rect 与文字方向；内容区 pointermove 不走这里。 */
  const readRect = (el: HTMLElement): RectEntry => {
    const cached = rectCache.get(el)
    if (cached && cached.epoch === rectEpoch && !rectDirty.has(el)) return cached
    const rect = el.getBoundingClientRect()
    let rtl = false
    try {
      rtl = typeof getComputedStyle === 'function' && getComputedStyle(el).direction === 'rtl'
    } catch {
      rtl = false
    }
    const entry: RectEntry = { rect, epoch: rectEpoch, rtl }
    rectCache.set(el, entry)
    rectDirty.delete(el)
    return entry
  }

  /** 指针是否落在该元素自身的滚动条槽位（仅当该轴真的有溢出时才成立；RTL 纵条在左）。 */
  const isGutterHit = (el: HTMLElement, x: number, y: number): boolean => {
    const entry = readRect(el)
    const { rect } = entry
    if (rect.width === 0 && rect.height === 0) return false
    // 槽宽/槽高 = border-box 与内容盒之差；<=0 时退回保守容差（少数 overlay 场景）。
    const vSlotRaw = el.offsetWidth - el.clientWidth
    const hSlotRaw = el.offsetHeight - el.clientHeight
    const vSlot = vSlotRaw > 0 ? vSlotRaw : SCROLLBAR_GUTTER_HIT_PX
    const hSlot = hSlotRaw > 0 ? hSlotRaw : SCROLLBAR_GUTTER_HIT_PX
    let nearVertical = false
    if (el.scrollHeight > el.clientHeight + 1) {
      nearVertical = entry.rtl
        ? x >= rect.left - 1 && x <= rect.left + vSlot
        : x >= rect.right - vSlot && x <= rect.right + 1
    }
    let nearHorizontal = false
    if (el.scrollWidth > el.clientWidth + 1) {
      nearHorizontal = y >= rect.bottom - hSlot && y <= rect.bottom + 1
    }
    return nearVertical || nearHorizontal
  }

  const isScrollableAny = (el: HTMLElement): boolean => {
    // 先做便宜的溢出判断：绝大多数内容节点（行/段落）没有溢出 ⇒ 直接 false，
    // 不在每次 pointerover 都对内容节点跑 getComputedStyle（防全站 hover 样式风暴）。
    const hasV = el.scrollHeight > el.clientHeight + 1
    const hasH = el.scrollWidth > el.clientWidth + 1
    if (!hasV && !hasH) return false
    let cs: CSSStyleDeclaration
    try {
      cs = getComputedStyle(el)
    } catch {
      return false
    }
    if (hasV && /^(auto|scroll|overlay)$/.test(cs.overflowY)) return true
    if (hasH && /^(auto|scroll|overlay)$/.test(cs.overflowX)) return true
    return false
  }

  /**
   * 给一个“本身可滚”的元素挂局部 pointermove / pointerleave（passive）。
   * 为什么需要：从内容移到槽位时，指针常先经过容器自身留白 ⇒ pointerover target 已变为该容器，
   * 随后进入槽位不再触发 pointerover，只有 pointermove 的 target 仍是它。
   * 内容区移动（target 是子节点）直接 return，不读布局。
   */
  const ensureListening = (el: HTMLElement) => {
    if (localHandlers.has(el)) return
    const opts: AddEventListenerOptions = { capture: false, passive: true }
    const onMove: EventListener = (event) => {
      if (dragging === el) return
      const pointer = event as MouseEvent
      if (pointer.target !== el) {
        if (hovered === el) setHover(null)
        return
      }
      if (isGutterHit(el, pointer.clientX, pointer.clientY)) setHover(el)
      else if (hovered === el) setHover(null)
    }
    const onLeave: EventListener = () => {
      if (dragging === el) return
      if (hovered === el) setHover(null)
    }
    el.addEventListener('pointermove', onMove, opts)
    el.addEventListener('pointerleave', onLeave, opts)
    localHandlers.set(el, { move: onMove, leave: onLeave, opts })
    if (WeakRefCtor) localRefs.add(new WeakRefCtor(el))
    else localStrong.add(el)
  }

  const onScroll = (_event: Event) => {
    // 程序性/慢滚都不显示；只让所有 rect 缓存失效（覆盖嵌套滚动造成的位置变化）。
    rectEpoch += 1
  }

  const onWheel = (event: Event) => {
    const wheel = event as WheelEvent
    const target = wheel.target
    if (!(target instanceof Element)) return
    const consumer = findScrollConsumer(target, wheel.deltaX, wheel.deltaY)
    if (!consumer) return
    ensureListening(consumer)

    const axis: 'x' | 'y' = Math.abs(wheel.deltaX) > Math.abs(wheel.deltaY) ? 'x' : 'y'
    const mainAxisSize = axis === 'x' ? consumer.clientWidth : consumer.clientHeight
    const now = nowMs()
    const kept = (wheelSamples.get(consumer) ?? []).filter(
      (sample) => now - sample.t <= FAST_WHEEL_WINDOW_MS,
    )
    kept.push({ t: now, distance: normalizeWheelDistance(wheel, mainAxisSize) })
    wheelSamples.set(consumer, kept)

    if (isFastWheelBurst(kept, mainAxisSize, now)) markScrolling(consumer)
  }

  const onKeyDown = (event: Event) => {
    const key = (event as KeyboardEvent).key
    const dir = KEYBOARD_SCROLL_KEYS[key]
    if (!dir) return
    const target = event.target
    if (!(target instanceof HTMLElement)) return
    // 输入/可编辑元素里的方向键是光标移动，不是滚动：不误触发。
    if (target.closest('input, textarea, select, [contenteditable=""], [contenteditable="true"]')) return
    const consumer = findScrollConsumer(
      target,
      dir.axis === 'x' ? dir.delta : 0,
      dir.axis === 'y' ? dir.delta : 0,
    )
    if (!consumer) return
    ensureListening(consumer)
    // 键盘滚动不受速度门槛限制（无障碍：不能因为“不够快”而看不到条）。
    markScrolling(consumer)
  }

  const onPointerOver = (event: Event) => {
    const target = event.target
    if (!(target instanceof HTMLElement)) {
      setHover(null)
      return
    }
    const { clientX, clientY } = event as MouseEvent

    // 目标本身是原生滚动容器：只有精确轨道才显示；内容 hover 一律不显示。
    if (isScrollableAny(target)) {
      ensureListening(target)
      rectDirty.add(target)
      setHover(isGutterHit(target, clientX, clientY) ? target : null)
      return
    }

    // document/body：viewport 滚动条按根处理。
    if (target === document.documentElement || target === document.body) {
      const root = documentScrollRoot()
      if (root && rootScrollGutterHit(root, clientX, clientY)) {
        ensureListening(root)
        setHover(root)
        return
      }
    }
    setHover(null)
  }

  const onPointerOut = (event: Event) => {
    // 拖拽中不清理：原生滚动条拖拽会把指针"扣"在滑块上，relatedTarget 可能为 null。
    if (dragging) return
    if (!(event as MouseEvent).relatedTarget) setHover(null)
  }

  const onPointerDown = (event: Event) => {
    const target = event.target
    if (!(target instanceof HTMLElement)) return
    const { clientX, clientY } = event as MouseEvent

    if (isScrollableAny(target) && isGutterHit(target, clientX, clientY)) {
      ensureListening(target)
      dragging = target
      setHover(target)
      return
    }
    if (target === document.documentElement || target === document.body) {
      const root = documentScrollRoot()
      if (root && rootScrollGutterHit(root, clientX, clientY)) {
        ensureListening(root)
        dragging = root
        setHover(root)
      }
    }
  }

  const endDrag = (event: Event) => {
    if (!dragging) return
    const el = dragging
    dragging = null
    const { clientX, clientY } = event as MouseEvent
    const stillInGutter =
      el === documentScrollRoot()
        ? rootScrollGutterHit(el, clientX, clientY)
        : isGutterHit(el, clientX, clientY)
    if (stillInGutter) return
    if (hovered === el) setHover(null)
  }

  const onWindowBlur = () => {
    dragging = null
    setHover(null)
  }

  const onResize = () => {
    rectEpoch += 1
  }

  const captureOpts = { capture: true, passive: true } as const
  try {
    listen(document, 'scroll', onScroll, captureOpts)
    listen(document, 'wheel', onWheel, captureOpts)
    listen(document, 'keydown', onKeyDown, captureOpts)
    listen(document, 'pointerover', onPointerOver, captureOpts)
    listen(document, 'pointerout', onPointerOut, captureOpts)
    listen(document, 'pointerdown', onPointerDown, captureOpts)
    listen(window, 'pointerup', endDrag, captureOpts)
    listen(window, 'pointercancel', endDrag, captureOpts)
    listen(window, 'blur', onWindowBlur)
    listen(window, 'resize', onResize, { passive: true })
  } catch (error) {
    // 安装失败：把已挂的部分拆掉，保持「常显」，绝不留下半套状态。
    for (const entry of listeners) {
      entry.target.removeEventListener(entry.type, entry.fn, entry.opts)
    }
    listeners.length = 0
    return false
  }

  const releaseLocal = () => {
    const detach = (el: HTMLElement) => {
      const handler = localHandlers.get(el)
      if (!handler) return
      el.removeEventListener('pointermove', handler.move, handler.opts)
      el.removeEventListener('pointerleave', handler.leave, handler.opts)
      localHandlers.delete(el)
    }
    for (const ref of localRefs) {
      const el = ref.deref()
      if (el) detach(el)
    }
    localRefs.clear()
    for (const el of localStrong) detach(el)
    localStrong.clear()
  }

  dispose = () => {
    for (const entry of listeners) {
      entry.target.removeEventListener(entry.type, entry.fn, entry.opts)
    }
    listeners.length = 0
    for (const timer of activeTimers) clearTimeout(timer)
    activeTimers.clear()
    for (const el of scrollingEls) el.classList.remove(SCROLLBAR_SCROLLING_CLASS)
    scrollingEls.clear()
    releaseLocal()
    if (hovered) hovered.classList.remove(SCROLLBAR_HOVER_CLASS)
    hovered = null
    dragging = null
    dispose = null
    installed = false
  }

  try {
    // 最后一步才开闸：此前的任何异常都不会让滚动条被永久隐藏。
    document.documentElement.setAttribute(SCROLLBAR_AUTOHIDE_ATTR, '')
    installed = true
    return true
  } catch {
    dispose()
    return false
  }
}

/** 卸载（测试与热更新用）：移除监听、计时器、class 与 html 门控属性，恢复「常显」。 */
export function uninstallScrollbarAutoHide(): void {
  dispose?.()
  dispose = null
  installed = false
  if (typeof document !== 'undefined') document.documentElement.removeAttribute(SCROLLBAR_AUTOHIDE_ATTR)
}

/** 是否已安装（门控属性存在且内部状态已就绪）。 */
export function isScrollbarAutoHideInstalled(): boolean {
  return installed
}