import { readFileSync } from 'node:fs'
import path from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * 右栏其余 Tab 视觉统一（2026-12-07）的**结构防线**。
 *
 * <h2>WHY 需要这组断言</h2>
 * 本轮是纯 CSS 叠加（不改 TSX/后端），最大风险不是「没加到样式」，而是
 * 选择器漏作用域后溢出到主产品/运行段/终端/编辑器。这里把四条底线钉死：
 * 1) 每条规则都必须以右栏抽屉作用域开头（含深色前缀）；
 * 2) 不允许出现 `.run-*`、xterm、Monaco、iframe、transcript 等禁区选择器；
 * 3) 卡片级 `backdrop-filter` 只允许 main-card / gcard / team-card 三处，抽屉/body 显式 none；
 * 4) 深色、无 backdrop-filter 实底、无虚线空态必须同时存在。
 */

const ROOT = process.cwd()
const CSS_PATH = path.resolve(ROOT, 'src/styles/right-panel-glass.css')
const APP_PATH = path.resolve(ROOT, 'src/App.tsx')
const RIGHT_PANEL_PATH = path.resolve(ROOT, 'src/components/right/RightPanel.tsx')
const SCOPE = '.app.workspace-surface .right.right-drawer'
const DARK_SCOPE = '.app[data-theme="dark"].workspace-surface .right.right-drawer'

interface Rule {
  selectors: string[]
  body: string
  conditions: string[]
}

function readCss(): string {
  return readFileSync(CSS_PATH, 'utf8').replace(/\r\n?/g, '\n')
}

function stripComments(source: string): string {
  return source.replace(/\/\*[\s\S]*?\*\//g, '')
}

function splitSelectors(header: string): string[] {
  return header.split(',').map((s) => s.trim().replace(/\s+/g, ' ')).filter(Boolean)
}

/** 递归解析 CSS 块：at-rule 只作为条件上下文，规则体保留声明文本。 */
function parseRules(source: string, conditions: string[] = []): Rule[] {
  const text = stripComments(source)
  const rules: Rule[] = []
  let i = 0
  let header = ''
  while (i < text.length) {
    const ch = text[i]
    if (ch === '{') {
      const head = header.trim().replace(/\s+/g, ' ')
      header = ''
      let depth = 1
      let j = i + 1
      let body = ''
      while (j < text.length && depth > 0) {
        const c = text[j]
        if (c === '{') depth += 1
        else if (c === '}') {
          depth -= 1
          if (depth === 0) break
        }
        body += c
        j += 1
      }
      if (head.startsWith('@')) {
        rules.push(...parseRules(body, [...conditions, head]))
      } else if (head) {
        rules.push({ selectors: splitSelectors(head), body, conditions })
      }
      i = j + 1
      continue
    }
    if (ch === ';') {
      header = ''
      i += 1
      continue
    }
    header += ch
    i += 1
  }
  return rules
}

const cssText = readCss()
const rules = parseRules(cssText)

describe('右栏玻璃样式 · 作用域与禁区', () => {
  it('⭐ 所有选择器都以右栏抽屉作用域开头（含深色前缀），不出现通配/跨页选择器', () => {
    expect(rules.length, 'CSS 解析失败：没有解析出任何规则').toBeGreaterThan(10)
    const offenders: string[] = []
    for (const rule of rules) {
      for (const selector of rule.selectors) {
        if (!selector.startsWith(SCOPE) && !selector.startsWith(DARK_SCOPE)) {
          offenders.push(selector)
        }
        expect(selector, `禁止通配选择器：${selector}`).not.toBe('*')
      }
    }
    expect(offenders, `未作用域的选择器：\n${offenders.join('\n')}`).toEqual([])
  })

  it('⭐ 不覆盖运行段 / 终端屏 / 编辑器 / iframe / transcript / markdown 正文', () => {
    const forbidden = [
      '.run-',
      '.term-panel',
      '.term-screen',
      '.xterm',
      '.monaco',
      '.ad-stage',
      '.ad-editor',
      '.ad-frame',
      '.ad-monaco',
      '.ad-md',
      '.browse-frame',
      '.file-view-body',
      '.agent-transcript',
      '.markdown-prose',
      '.md-content',
      '.diff-body',
    ]
    const hits: string[] = []
    for (const rule of rules) {
      for (const selector of rule.selectors) {
        for (const token of forbidden) {
          if (selector.toLowerCase().includes(token)) hits.push(`${selector} <= ${token}`)
        }
      }
    }
    expect(hits, `命中禁区选择器：\n${hits.join('\n')}`).toEqual([])
  })

  it('⭐ 不做会改变布局/包含块的声明（fixed、vh/vw、通配 will-change、横滚隐藏、虚线）', () => {
    const bad: string[] = []
    for (const rule of rules) {
      const body = rule.body
      if (/position\s*:\s*fixed/i.test(body)) bad.push(`${rule.selectors.join(', ')} => position: fixed`)
      if (/will-change/i.test(body)) bad.push(`${rule.selectors.join(', ')} => will-change`)
      if (/(?:height|min-height|max-height)\s*:\s*[^;]*\d(?:vh|dvh)/i.test(body)) bad.push(`${rule.selectors.join(', ')} => viewport height`)
      if (/(?:width|min-width|max-width)\s*:\s*[^;]*\d(?:vw|dvw)/i.test(body)) bad.push(`${rule.selectors.join(', ')} => viewport width`)
      if (/overflow-x\s*:\s*hidden/i.test(body)) bad.push(`${rule.selectors.join(', ')} => overflow-x hidden`)
      if (/\bdashed\b/i.test(body)) bad.push(`${rule.selectors.join(', ')} => dashed border`)
    }
    expect(bad, `命中危险声明：\n${bad.join('\n')}`).toEqual([])
  })
})

describe('右栏玻璃样式 · 玻璃层级与回退', () => {
  it('⭐ 卡片级 blur 只允许 main-card / gcard / team-card / rp-tab-panel::before 视觉层；抽屉/body 显式去 blur', () => {
    const blurRules = rules.filter((r) => /(?:^|[^-])backdrop-filter\s*:\s*(?!\s*none\b)/i.test(r.body))
    const blurred = Array.from(new Set(blurRules.flatMap((r) => r.selectors))).sort()
    expect(blurred).toEqual([
      `${SCOPE} .gcard`,
      `${SCOPE} .main-card`,
      `${SCOPE} .rp-tab-panel::before`,
      `${SCOPE} .team-card`,
      `${DARK_SCOPE} .rp-tab-panel::before`,
    ].sort())

    const drawerRule = rules.find((r) => r.selectors.some((s) => s === SCOPE))
    expect(drawerRule, '找不到抽屉根规则').toBeTruthy()
    expect(drawerRule!.body).toMatch(/backdrop-filter\s*:\s*none/i)
    expect(drawerRule!.body).toMatch(/-webkit-backdrop-filter\s*:\s*none/i)

    const bodyRule = rules.find((r) => r.selectors.some((s) => s.includes('.right-drawer-body')))
    expect(bodyRule, '本轮不应给 .right-drawer-body 写规则（会撞终端/内容铺满高度链）').toBeUndefined()
  })

  it('⭐ 存在无 backdrop-filter 的实底回退（浅色 + 深色）', () => {
    const fallback = rules.filter((r) => r.conditions.some((c) => c.startsWith('@supports not')) && /background\s*:/i.test(r.body))
    const light = fallback.filter((r) => r.selectors.every((s) => !s.startsWith(DARK_SCOPE)))
    const dark = fallback.filter((r) => r.selectors.every((s) => s.startsWith(DARK_SCOPE)))
    for (const kind of [light, dark]) {
      const selectors = kind.flatMap((r) => r.selectors).join('\n')
      const prefix = kind === dark ? DARK_SCOPE : SCOPE
      expect(selectors).toContain(`${prefix} .main-card`)
      expect(selectors).toContain(`${prefix} .gcard`)
      expect(selectors).toContain(`${prefix} .team-card`)
    }
    expect(cssText).toContain('@supports not ((backdrop-filter: blur(1px))')
  })

  it('⭐ 深色变体齐全（玻璃卡 + 行卡 + guide / 终端 / 浏览器 / 资源 chrome）', () => {
    expect(cssText).toContain(`${DARK_SCOPE} {`)
    expect(cssText).toMatch(/--rp-glass-card-bg:\s*linear-gradient/)
    const darkSelectors = rules.filter((r) => r.selectors.some((s) => s.startsWith(DARK_SCOPE)))
      .flatMap((r) => r.selectors).join('\n')
    for (const key of ['.team-msg', '.todo-chip.on', '.term-tab.on', '.artifact-dock.embedded .ad-mode.on']) {
      expect(darkSelectors, `深色缺少 ${key}`).toContain(key)
    }
  })

  it('⭐ 空态无虚线（沿用 2026-10-28 裁定），且保留关键 Tab 钩子', () => {
    expect(cssText).not.toMatch(/\bdashed\b/i)
    const hooks = [
      '.right-overview',
      '.ro-recent-row',
      '.guide-row',
      '.main-card',
      '.file-tree-node',
      '.file-row',
      '.gcard',
      '.artifact-card',
      '.art-empty',
      '.team-card',
      '.team-member',
      '.term-tab',
      '.browse-input',
      '.fold-head',
      '.todo-row',
      '.workflow-card',
      '.artifact-dock.embedded',
      '.file-view-modal.embedded',
    ]
    for (const hook of hooks) {
      expect(cssText, `缺少 Tab 钩子：${hook}`).toContain(hook)
    }
  })
})

describe('右栏 guide · 三分区轻卡网格', () => {
  const ruleFor = (selector: string) => rules.filter((r) => r.selectors.includes(selector))

  it('⭐ 宽 760 两等分、窄 368 单列、全屏三列；卡为轻卡（细边 + 圆角 + quiet 底 + 柔影）', () => {
    const grid = ruleFor(`${SCOPE} .guide-cards`)
    expect(grid.length, '缺 .guide-cards 网格规则').toBeGreaterThan(0)
    const gridBody = grid.map((r) => r.body).join('\n')
    expect(gridBody).toMatch(/display\s*:\s*grid/)
    expect(gridBody).toMatch(/grid-template-columns\s*:\s*repeat\(2,\s*minmax\(0,\s*1fr\)\)/)

    const narrow = ruleFor(`${SCOPE}.right-drawer--narrow .guide-cards`)
    expect(narrow.map((r) => r.body).join('\n'), '窄栏必须单列').toMatch(/grid-template-columns\s*:\s*1fr/)

    const full = ruleFor(`${SCOPE}.open.right-fullscreen .guide-cards`)
    expect(full.map((r) => r.body).join('\n'), '全屏三列').toMatch(/grid-template-columns\s*:\s*repeat\(3,\s*minmax\(0,\s*1fr\)\)/)

    const card = ruleFor(`${SCOPE} .guide-row`)
    expect(card.length, '缺 .guide-row 轻卡规则').toBeGreaterThan(0)
    const cardBody = card.map((r) => r.body).join('\n')
    expect(cardBody).toMatch(/border\s*:\s*1px solid/)
    expect(cardBody).toMatch(/border-radius\s*:\s*13px/)
    expect(cardBody).toMatch(/background\s*:\s*var\(--rp-quiet-bg\)/)
    expect(cardBody).toMatch(/box-shadow\s*:\s*var\(--rp-quiet-shadow\)/)
    expect(cardBody, 'guide 轻卡不得加 blur').not.toMatch(/backdrop-filter/i)

    const narrowCard = ruleFor(`${SCOPE}.right-drawer--narrow .guide-row`)
    expect(narrowCard.map((r) => r.body).join('\n'), '窄栏卡约 50 高').toMatch(/min-height\s*:\s*50px/)
  })

  it('⭐ guide 三分区与待办/无任务入口（源码合同）', () => {
    const src = readFileSync(RIGHT_PANEL_PATH, 'utf8').replace(/\r\n?/g, '\n')
    for (const title of ['内容与浏览', '执行与协作', '工具']) {
      expect(src, `guide 缺少分区「${title}」`).toContain(title)
    }
    expect(src).toMatch(/key:\s*'todo'/)
    expect(src, '旧“任务”入口必须从 guide 移除').not.toMatch(/key:\s*'tasks'/)
    expect(src, '左导航移除后概览入口必须在 guide 内').toMatch(/key:\s*'overview'/)
    expect(src, '左导航菜单常量/状态已删除').not.toContain('NAV_TABS')
    expect(src).not.toContain('navMenuOpen')
  })

  it('⭐ 顶栏：+ 在标签滚动区右侧且不收缩，左导航/菜单样式已删除', () => {
    const scroll = ruleFor(`${SCOPE} .right-tabs-scroll`)
    expect(scroll.length, '缺 .right-tabs-scroll 顶栏规则').toBeGreaterThan(0)
    expect(scroll.map((r) => r.body).join('\n'), '有空间时滚动区按内容宽度，+ 紧跟最后 tab；溢出时允许收缩').toMatch(/flex\s*:\s*0 1 auto/)

    const scrollTab = ruleFor(`${SCOPE} .right-tabs-scroll .rtab`)
    expect(scrollTab.map((r) => r.body).join('\n'), '标签不得被 flex 挤压，交由横滚').toMatch(/flex\s*:\s*0 0 auto/)

    const plus = ruleFor(`${SCOPE} .right-drawer-tabs > .rtab-plus`)
    expect(plus.length, '缺顶栏 + 固定规则').toBeGreaterThan(0)
    expect(plus.map((r) => r.body).join('\n'), '+ 不得被压缩').toMatch(/flex\s*:\s*0 0 auto/)

    expect(ruleFor(`${SCOPE} .rp-tabs-lead`).length, '左导航/引导区样式应删除').toBe(0)
    expect(ruleFor(`${SCOPE} .rp-tabs-nav`).length, '导航按钮样式应删除').toBe(0)
    expect(ruleFor(`${SCOPE} .rp-nav-menu`).length, '导航菜单浮层样式应删除').toBe(0)
  })
})

describe('右栏内容外壳 · 与运行 Tab 同一玻璃面板', () => {
  const shellRules = () => rules.filter((r) => r.selectors.includes(`${SCOPE} .rp-tab-panel`))
  const shellLayerRules = () => rules.filter((r) => r.selectors.includes(`${SCOPE} .rp-tab-panel::before`))

  it('⭐ .rp-tab-panel 保留 24px 圆角 + 22/20/18 留白，且不新建滚动层', () => {
    const shell = shellRules()
    expect(shell.length, '缺少 .rp-tab-panel 外壳规则').toBeGreaterThan(0)
    const body = shell.map((r) => r.body).join('\n')
    expect(body).toMatch(/border-radius\s*:\s*24px/)
    expect(body).toMatch(/padding\s*:\s*22px 20px 18px/)
    expect(body).toMatch(/box-sizing\s*:\s*border-box/)
    expect(body, '外壳不得新增 overflow（会创建新滚动层/裁切）').not.toMatch(/overflow\s*:/)
  })

  it('⭐ [2026-12-08] 外壳根元素不得含 fixed 包含块触发项（模态全屏回归）', () => {
    // backdrop-filter / filter / transform / perspective / contain 会为后代 position:fixed
    // 建立包含块，把 team/tasks 内联遮罩缩进右栏（341×816）。玻璃视觉必须落在 ::before。
    const body = shellRules().map((r) => r.body).join('\n')
    expect(body).toMatch(/position\s*:\s*relative/)
    for (const trigger of ['backdrop-filter', 'filter', 'transform', 'perspective', 'contain', 'will-change']) {
      expect(body, `.rp-tab-panel 根不得声明 ${trigger}`).not.toMatch(new RegExp(`(?:^|[^-])${trigger}\\s*:`, 'i'))
    }
    // 根元素只负责几何：背景/边框/阴影全部交给视觉层
    expect(body).toMatch(/background\s*:\s*transparent/)
    expect(body).toMatch(/box-shadow\s*:\s*none/)
  })

  it('⭐ 玻璃视觉层 ::before：24px 继承圆角 + inset 铺满 + 26px blur + 不接交互 + 垫在内容后', () => {
    const layers = shellLayerRules()
    expect(layers.length, '缺少 .rp-tab-panel::before 视觉层规则').toBeGreaterThan(0)
    const body = layers.map((r) => r.body).join('\n')
    expect(body).toMatch(/content\s*:\s*""/)
    expect(body).toMatch(/position\s*:\s*absolute/)
    expect(body).toMatch(/inset\s*:\s*0/)
    expect(body).toMatch(/border-radius\s*:\s*inherit/)
    expect(body).toMatch(/pointer-events\s*:\s*none/)
    expect(body).toMatch(/z-index\s*:\s*-1/)
    expect(body).toMatch(/backdrop-filter\s*:\s*blur\(26px\)\s*saturate\(1\.25\)/)
    expect(body).toMatch(/-webkit-backdrop-filter\s*:\s*blur\(26px\)/)
    expect(body).toMatch(/background\s*:\s*linear-gradient/)
    expect(body).toMatch(/border\s*:\s*1px solid/)
    expect(body).toMatch(/box-shadow\s*:/)
  })

  it('⭐ 深色与无 backdrop-filter 回退都覆盖玻璃视觉层', () => {
    expect(
      rules.some((r) => r.selectors.includes(`${DARK_SCOPE} .rp-tab-panel::before`)
        && /blur\(26px\)/.test(r.body)),
      '深色视觉层未继承玻璃配方',
    ).toBe(true)
    const fallback = rules.filter((r) => r.conditions.some((c) => c.startsWith('@supports not')))
    expect(fallback.some((r) => r.selectors.includes(`${SCOPE} .rp-tab-panel::before`) && /background\s*:/i.test(r.body))).toBe(true)
    expect(fallback.some((r) => r.selectors.includes(`${DARK_SCOPE} .rp-tab-panel::before`) && /background\s*:/i.test(r.body))).toBe(true)
  })

  it('⭐ 项目分支专用修饰类保留空白右键区的 100% 高度撑满', () => {
    const project = rules.filter((r) => r.selectors.includes(`${SCOPE} .rp-tab-panel--projects`))
    expect(project.length, '缺少项目分支修饰类').toBeGreaterThan(0)
    const body = project.map((r) => r.body).join('\n')
    expect(body).toMatch(/display\s*:\s*flex/)
    expect(body).toMatch(/flex-direction\s*:\s*column/)
    const surface = rules.filter((r) => r.selectors.some((s) => s.includes('.right-projects-surface')))
    expect(surface.map((r) => r.body).join('\n')).toMatch(/flex\s*:\s*1/)
  })

  it('⭐ RightPanel 对非运行内容分支统一使用 rp-tab-panel，run 直接渲染不双包', () => {
    const src = readFileSync(RIGHT_PANEL_PATH, 'utf8').replace(/\r\n?/g, '\n')
    expect(src, 'RightPanel 没有内容级外壳').toContain("className={`rp-tab-panel${activeKey === 'projects' ? ' rp-tab-panel--projects' : ''}`}")
    // run 分支必须在外壳之前直接返回 runSection；否则会出现 run-tab 双壳
    const runBranch = src.indexOf(": activeKey === 'run' ? runSection")
    const shellBranch = src.indexOf('rp-tab-panel')
    expect(runBranch, '找不到 run 分支').toBeGreaterThanOrEqual(0)
    expect(shellBranch, '找不到外壳接线').toBeGreaterThanOrEqual(0)
    expect(runBranch, 'run 分支必须位于内容外壳之前').toBeLessThan(shellBranch)
  })
})

describe('右栏玻璃样式 · 真实入口加载', () => {
  it('⭐ App.tsx 在 globals.css 之后仅 import 一次新样式（保留共享改动）', () => {
    const app = readFileSync(APP_PATH, 'utf8').replace(/\r\n?/g, '\n')
    const globals = app.indexOf("import './styles/globals.css'")
    const glass = app.indexOf("import './styles/right-panel-glass.css'")
    expect(globals, 'App.tsx 找不到 globals.css 入口').toBeGreaterThanOrEqual(0)
    expect(glass, 'App.tsx 未加载 right-panel-glass.css').toBeGreaterThanOrEqual(0)
    expect(glass, '新样式必须在 globals.css 之后加载').toBeGreaterThan(globals)
    expect(app.split('right-panel-glass.css').length - 1, '新样式 import 只允许出现一次').toBe(1)
  })
})