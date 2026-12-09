// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  installScrollbarAutoHide,
  isScrollbarAutoHideInstalled,
  uninstallScrollbarAutoHide,
  isFastWheelBurst,
  normalizeWheelDistance,
  SCROLLBAR_AUTOHIDE_ATTR,
  SCROLLBAR_HOVER_CLASS,
  SCROLLBAR_LINGER_MS,
  SCROLLBAR_SCROLLING_CLASS,
  FAST_WHEEL_WINDOW_MS,
} from '../scrollbarAutoHide'

/**
 * 滚动条精确触发（2026-12-09 用户最新裁定：**任何页面都是如此**）。
 *
 * WHY（规则九）：断言的是用户会看到/感觉到的行为，而不是“类名被加上”：
 *  ① 鼠标只停在内容区 → 滚动条必须不出现（否则就是“移进对话栏就冒条”的同一错误，只是换了页面）；
 *  ② 只有指针进入真正轨道/滑块命中区、或用户连续快滚、或用键盘滚动，才出现；
 *  ③ 慢滚/单次小幅/程序自动滚动不能冒充“用户在看条”；
 *  ④ 拖拽滑块时绝不能中途消失；JS 失败必须 fail-open（滚动条回常显），不能把全站条永久弄丢。
 */

type ScrollerOpts = {
  scrollHeight?: number
  clientHeight?: number
  scrollWidth?: number
  clientWidth?: number
  vSlot?: number
  hSlot?: number
  axis?: 'v' | 'h'
  rtl?: boolean
  right?: number
  bottom?: number
}

function makeScroller(id: string, opts: ScrollerOpts = {}): HTMLElement {
  const el = document.createElement('div')
  el.id = id
  const axis = opts.axis ?? 'v'
  const clientHeight = opts.clientHeight ?? 100
  const clientWidth = opts.clientWidth ?? 192
  const vSlot = opts.vSlot ?? (axis === 'v' ? 8 : 0)
  const hSlot = opts.hSlot ?? (axis === 'h' ? 6 : 0)
  const scrollHeight = opts.scrollHeight ?? (axis === 'v' ? 400 : clientHeight)
  const scrollWidth = opts.scrollWidth ?? (axis === 'h' ? 500 : clientWidth)
  const offsetWidth = clientWidth + vSlot
  const offsetHeight = clientHeight + hSlot
  Object.defineProperty(el, 'scrollHeight', { configurable: true, get: () => scrollHeight })
  Object.defineProperty(el, 'clientHeight', { configurable: true, get: () => clientHeight })
  Object.defineProperty(el, 'scrollWidth', { configurable: true, get: () => scrollWidth })
  Object.defineProperty(el, 'clientWidth', { configurable: true, get: () => clientWidth })
  Object.defineProperty(el, 'offsetWidth', { configurable: true, get: () => offsetWidth })
  Object.defineProperty(el, 'offsetHeight', { configurable: true, get: () => offsetHeight })
  // jsdom 的 getComputedStyle 会读取内联 overflow/direction；实现据此识别“可滚动且由本方案管理”。
  if (axis === 'v') {
    el.style.overflowY = 'auto'
    el.style.overflowX = 'hidden'
  } else {
    el.style.overflowX = 'auto'
    el.style.overflowY = 'hidden'
  }
  if (opts.rtl) el.style.direction = 'rtl'
  const right = opts.right ?? offsetWidth
  const bottom = opts.bottom ?? offsetHeight
  el.getBoundingClientRect = () =>
    ({
      left: 0,
      top: 0,
      right,
      bottom,
      width: right,
      height: bottom,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    }) as DOMRect
  document.body.appendChild(el)
  return el
}

function content(el: HTMLElement): HTMLElement {
  const child = document.createElement('div')
  child.className = 'content'
  el.appendChild(child)
  return child
}

function wheel(
  target: EventTarget,
  deltaY: number,
  opts: { deltaX?: number; deltaMode?: number } = {},
): WheelEvent {
  const event = new WheelEvent('wheel', {
    bubbles: true,
    cancelable: true,
    deltaX: opts.deltaX ?? 0,
    deltaY,
    deltaMode: opts.deltaMode ?? 0,
  })
  target.dispatchEvent(event)
  return event
}

function keydown(target: EventTarget, key: string): KeyboardEvent {
  const event = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true })
  target.dispatchEvent(event)
  return event
}

function fire(
  type: string,
  target: EventTarget,
  init: { x?: number; y?: number; relatedTarget?: EventTarget | null } = {},
): MouseEvent {
  const event = new MouseEvent(type, {
    bubbles: true,
    cancelable: true,
    clientX: init.x ?? 0,
    clientY: init.y ?? 0,
    relatedTarget: init.relatedTarget ?? null,
  })
  target.dispatchEvent(event)
  return event
}

function scroll(el: EventTarget): Event {
  // scroll 不冒泡，但 capture 监听能在 document 命中；按真实行为派发（bubbles=false）。
  const event = new Event('scroll', { bubbles: false })
  el.dispatchEvent(event)
  return event
}

/** 内容区 hover（target=子节点）绝不能挂 hover；只有容器自身 gutter 才挂。 */
function hoverContent(el: HTMLElement): void {
  fire('pointerover', content(el), { x: 40, y: 20 })
}

beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  uninstallScrollbarAutoHide()
  vi.useRealTimers()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
  document.documentElement.className = ''
  delete (document.documentElement as unknown as Record<string, unknown>).scrollHeight
  delete (document.documentElement as unknown as Record<string, unknown>).clientHeight
})

describe('install / gate', () => {
  it('安装成功才给 <html> 打门控属性（失败则 CSS 全不生效）', () => {
    expect(installScrollbarAutoHide()).toBe(true)
    expect(document.documentElement.getAttribute(SCROLLBAR_AUTOHIDE_ATTR)).toBe('')
    expect(isScrollbarAutoHideInstalled()).toBe(true)
  })

  it('重复 install 幂等：不会重复挂监听', () => {
    const addSpy = vi.spyOn(document, 'addEventListener')
    expect(installScrollbarAutoHide()).toBe(true)
    const scrollAdds = addSpy.mock.calls.filter(([type]) => type === 'scroll').length
    expect(installScrollbarAutoHide()).toBe(true)
    const scrollAddsAfter = addSpy.mock.calls.filter(([type]) => type === 'scroll').length
    expect(scrollAdds).toBe(1)
    expect(scrollAddsAfter).toBe(1)
  })

  it('初始化抛异常时 fail-open：返回 false、不打属性、不留监听', () => {
    vi.spyOn(document.documentElement, 'setAttribute').mockImplementation(() => {
      throw new Error('boom')
    })
    expect(installScrollbarAutoHide()).toBe(false)
    expect(document.documentElement.hasAttribute(SCROLLBAR_AUTOHIDE_ATTR)).toBe(false)
    expect(isScrollbarAutoHideInstalled()).toBe(false)
    const el = makeScroller('broken')
    scroll(el)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })
})

describe('程序性滚动不再自动显示（全站）', () => {
  it('scrollTop= / 自动滚底：任意容器都不挂 sb-scrolling', () => {
    installScrollbarAutoHide()
    const el = makeScroller('programmatic')
    scroll(el)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
    vi.advanceTimersByTime(SCROLLBAR_LINGER_MS * 2)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })

  it('文档级程序滚动：documentElement 不挂 sb-scrolling', () => {
    installScrollbarAutoHide()
    scroll(document)
    expect(document.documentElement.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })

  it('滚动手势本身不被拦截（不 preventDefault）', () => {
    installScrollbarAutoHide()
    const el = makeScroller('noprevent')
    const event = scroll(el)
    expect(event.defaultPrevented).toBe(false)
  })
})

describe('快 wheel 才显示（全站）', () => {
  it('慢 wheel / 单次 notich 不显示；连续快 wheel 显示并 900ms 隐', () => {
    installScrollbarAutoHide()
    const el = makeScroller('wheel-main')
    const inner = content(el)
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)

    // 慢：1px × 4，50ms 间隔
    for (const t of [0, 50, 100, 150]) {
      clock = t
      wheel(inner, 1)
    }
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)

    // 单次大 delta（单 notch）
    clock = 300
    wheel(inner, 120)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)

    // 快：120px × 3，20ms 间隔
    for (const t of [500, 520, 540]) {
      clock = t
      wheel(inner, 120)
    }
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
    vi.advanceTimersByTime(SCROLLBAR_LINGER_MS)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })

  it('横向容器按主轴（clientWidth）归一，快 wheel 显示', () => {
    installScrollbarAutoHide()
    const el = makeScroller('wheel-h', { axis: 'h', clientWidth: 200, scrollWidth: 900, clientHeight: 94 })
    const inner = content(el)
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)
    for (const t of [0, 16, 32]) {
      clock = t
      wheel(inner, 0, { deltaX: 200 })
    }
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
  })

  it('多个容器不共享快滚采样/计时：A 快滚不影响 B', () => {
    installScrollbarAutoHide()
    const a = makeScroller('indep-a')
    const b = makeScroller('indep-b')
    const ai = content(a)
    const bi = content(b)
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)

    for (const t of [0, 16, 32]) {
      clock = t
      wheel(ai, 120)
    }
    expect(a.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
    expect(b.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)

    // B 只有一次 wheel：不应吃 A 的历史样本
    clock = 60
    wheel(bi, 120)
    expect(b.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })
})

describe('轨道 hover：内容隐、精确轨道显', () => {
  it('内容区 hover 不挂 sb-hover', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-content')
    hoverContent(el)
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('精确轨道 pointerover 挂；进入内容区回隐', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-gutter') // clientWidth=192, offsetWidth=200
    fire('pointerover', el, { x: 197, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    fire('pointerover', content(el), { x: 40, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('同一 target 内容→轨道由 pointermove 兜底；移离回隐', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-same-target')
    // 先进入容器自身留白（非轨道）
    fire('pointerover', el, { x: 150, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
    // 同一 target 继续移动到轨道
    fire('pointermove', el, { x: 197, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    // 同一 target 移回内容留白
    fire('pointermove', el, { x: 150, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('无溢出的容器不会生成“假滚动条”槽位', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-empty', {
      scrollHeight: 100,
      clientHeight: 100,
      scrollWidth: 200,
      clientWidth: 200,
      vSlot: 0,
    })
    fire('pointerover', el, { x: 199, y: 50 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('横向容器槽位在底部', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-h', { axis: 'h', clientWidth: 200, scrollWidth: 900, clientHeight: 94 })
    fire('pointerover', el, { x: 40, y: 98 }) // bottom slot 94..100
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    fire('pointermove', el, { x: 40, y: 40 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('RTL 纵向槽位在左侧', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-rtl', { rtl: true })
    fire('pointerover', el, { x: 3, y: 10 }) // 左侧 0..8
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    fire('pointermove', el, { x: 197, y: 10 }) // 右侧不是槽位
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('指针离开窗口（relatedTarget 为空）时清除', () => {
    installScrollbarAutoHide()
    const el = makeScroller('hover-out')
    fire('pointerover', el, { x: 199, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    fire('pointerout', el, { x: 199, y: 10 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })
})

describe('拖拽滑块', () => {
  it('拖拽中拇指不消失；松手仍在槽位则保持', () => {
    installScrollbarAutoHide()
    const el = makeScroller('drag-a')
    fire('pointerdown', el, { x: 197, y: 20 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    vi.advanceTimersByTime(SCROLLBAR_LINGER_MS + 600)
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
    fire('pointerup', window, { x: 197, y: 60 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)
  })

  it('松手已离开槽位则清除；pointercancel 同样释放', () => {
    installScrollbarAutoHide()
    const el = makeScroller('drag-b')
    fire('pointerdown', el, { x: 197, y: 20 })
    fire('pointerup', window, { x: 40, y: 20 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)

    fire('pointerdown', el, { x: 197, y: 20 })
    fire('pointercancel', window, { x: 40, y: 20 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })

  it('普通内容区按下不进入拖拽态（不影响正常点击）', () => {
    installScrollbarAutoHide()
    const el = makeScroller('drag-c')
    fire('pointerdown', el, { x: 40, y: 20 })
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
  })
})

describe('键盘滚动（可访问，不受速度门槛）', () => {
  it('PageDown 显示，900ms 后隐', () => {
    installScrollbarAutoHide()
    const el = makeScroller('kb-main')
    const inner = content(el)
    keydown(inner, 'PageDown')
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
    vi.advanceTimersByTime(SCROLLBAR_LINGER_MS)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })

  it('可编辑元素里的方向键不误触发', () => {
    installScrollbarAutoHide()
    const el = makeScroller('kb-editable')
    const textarea = document.createElement('textarea')
    el.appendChild(textarea)
    keydown(textarea, 'ArrowDown')
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })
})

describe('嵌套滚动：找真实消费源，边界链滚到父', () => {
  function nested(): { outer: HTMLElement; inner: HTMLElement; item: HTMLElement } {
    const outer = makeScroller('nest-outer', { clientHeight: 200, scrollHeight: 900, clientWidth: 192 })
    const inner = makeScroller('nest-inner', { clientHeight: 80, scrollHeight: 300, clientWidth: 172 })
    outer.appendChild(inner)
    const item = document.createElement('div')
    inner.appendChild(item)
    return { outer, inner, item }
  }

  it('内侧还能滚 → 只标记内层', () => {
    installScrollbarAutoHide()
    const { outer, inner, item } = nested()
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)
    for (const t of [0, 16, 32]) {
      clock = t
      wheel(item, 120)
    }
    expect(inner.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
    expect(outer.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })

  it('内侧到底继续同方向 → 链到父层', () => {
    installScrollbarAutoHide()
    const { outer, inner, item } = nested()
    inner.scrollTop = inner.scrollHeight - inner.clientHeight // 已到底
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)
    for (const t of [0, 16, 32]) {
      clock = t
      wheel(item, 120)
    }
    expect(outer.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
    expect(inner.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })
})

describe('内容区移动不读布局（防全站 pointermove 重排风暴）', () => {
  it('pointermove 落在子内容上时 getBoundingClientRect 调用为 0', () => {
    installScrollbarAutoHide()
    const el = makeScroller('perf-move')
    const inner = content(el)
    fire('pointerover', el, { x: 150, y: 10 }) // 进入容器自身留白，挂局部 pointermove
    const rectSpy = vi.spyOn(el, 'getBoundingClientRect')
    for (let i = 0; i < 500; i += 1) {
      fire('pointermove', inner, { x: 10 + (i % 150), y: 10 + (i % 60) })
    }
    expect(rectSpy).not.toHaveBeenCalled()
  })
})

describe('rect 缓存失效（resize / 嵌套滚动位置变化）', () => {
  it('滚动事件使缓存失效：下次轨道判定重新读取 rect', () => {
    installScrollbarAutoHide()
    const el = makeScroller('cache-scroll')
    fire('pointerover', el, { x: 150, y: 10 }) // 进入并挂局部 pointermove（此时读一次）
    const rectSpy = vi.spyOn(el, 'getBoundingClientRect')
    fire('pointermove', el, { x: 150, y: 10 })
    expect(rectSpy).not.toHaveBeenCalled() // 命中缓存
    scroll(el) // 任意滚动（含嵌套滚动导致的位置变化）⇒ epoch 失效
    fire('pointermove', el, { x: 150, y: 10 })
    expect(rectSpy).toHaveBeenCalledTimes(1)
  })

  it('窗口 resize 使缓存失效', () => {
    installScrollbarAutoHide()
    const el = makeScroller('cache-resize')
    fire('pointerover', el, { x: 150, y: 10 })
    const rectSpy = vi.spyOn(el, 'getBoundingClientRect')
    fire('pointermove', el, { x: 150, y: 10 })
    expect(rectSpy).not.toHaveBeenCalled()
    window.dispatchEvent(new Event('resize'))
    fire('pointermove', el, { x: 150, y: 10 })
    expect(rectSpy).toHaveBeenCalledTimes(1)
  })
})

describe('卸载与重装', () => {
  it('卸载后恢复常显：属性、class、监听、计时器全部清掉', () => {
    installScrollbarAutoHide()
    const el = makeScroller('uninstall-a')
    const inner = content(el)
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)
    for (const t of [0, 16, 32]) {
      clock = t
      wheel(inner, 120)
    }
    fire('pointerover', el, { x: 197, y: 10 })
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(true)

    uninstallScrollbarAutoHide()
    expect(document.documentElement.hasAttribute(SCROLLBAR_AUTOHIDE_ATTR)).toBe(false)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
    expect(isScrollbarAutoHideInstalled()).toBe(false)

    scroll(el)
    fire('pointerover', el, { x: 197, y: 10 })
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
    expect(el.classList.contains(SCROLLBAR_HOVER_CLASS)).toBe(false)
    vi.advanceTimersByTime(SCROLLBAR_LINGER_MS * 2)
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(false)
  })

  it('卸载后可以重新安装并正常工作', () => {
    installScrollbarAutoHide()
    uninstallScrollbarAutoHide()
    expect(installScrollbarAutoHide()).toBe(true)
    const el = makeScroller('reinstall-a')
    installScrollbarAutoHide()
    const inner = content(el)
    let clock = 0
    vi.spyOn(performance, 'now').mockImplementation(() => clock)
    for (const t of [0, 16, 32]) {
      clock = t
      wheel(inner, 120)
    }
    expect(el.classList.contains(SCROLLBAR_SCROLLING_CLASS)).toBe(true)
  })
})

describe('快滚阈值（实现默认，非用户裁定）', () => {
  it('事件数门槛：单次大 delta 不算快', () => {
    expect(isFastWheelBurst([{ t: 0, distance: 120 }], 100, 0)).toBe(false)
  })

  it('触控板 1px 连续（9 次/160ms）不算快', () => {
    const samples = Array.from({ length: 9 }, (_, i) => ({ t: i * 20, distance: 1 }))
    expect(isFastWheelBurst(samples, 100, 160)).toBe(false)
    expect(160).toBeLessThanOrEqual(FAST_WHEEL_WINDOW_MS * 2)
  })

  it('连续快 wheel（3×120 / 40ms）算快', () => {
    const samples = [
      { t: 0, distance: 120 },
      { t: 20, distance: 120 },
      { t: 40, distance: 120 },
    ]
    expect(isFastWheelBurst(samples, 100, 40)).toBe(true)
  })

  it('按主轴归一：同一速度在更大的容器里不算快', () => {
    const samples = [
      { t: 0, distance: 120 },
      { t: 20, distance: 120 },
      { t: 40, distance: 120 },
    ]
    expect(isFastWheelBurst(samples, 100, 40)).toBe(true)
    expect(isFastWheelBurst(samples, 20000, 40)).toBe(false)
  })

  it('窗口外样本被忽略', () => {
    const samples = [
      { t: 0, distance: 120 },
      { t: 20, distance: 120 },
      { t: 1000, distance: 120 },
    ]
    expect(isFastWheelBurst(samples, 100, 1000)).toBe(false)
  })

  it('deltaMode 归一：行模式 ×16px，页模式 ×主轴尺寸', () => {
    const line = new WheelEvent('wheel', { deltaY: 3, deltaMode: 1 })
    const page = new WheelEvent('wheel', { deltaY: 1, deltaMode: 2 })
    const pixel = new WheelEvent('wheel', { deltaY: 3, deltaMode: 0 })
    expect(normalizeWheelDistance(line, 500)).toBe(48)
    expect(normalizeWheelDistance(page, 500)).toBe(500)
    expect(normalizeWheelDistance(pixel, 500)).toBe(3)
  })
})