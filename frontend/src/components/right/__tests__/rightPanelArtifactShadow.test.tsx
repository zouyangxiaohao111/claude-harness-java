// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { ArtifactCards } from '@/components/right/ArtifactCards'
import type { SessionArtifactDto } from '@/api/artifacts'

/**
 * 产物卡外阴影（2026-12-08）· `.gcard` 分组卡 + `.artifact-card` 圆角小卡。
 *
 * <h2>WHY</h2>
 * 用户原话「产物 tab 每个圆角矩形和底色融合，外部能否有点阴影」：旧值里
 * `.gcard` 是 `0 12px 30px -20px rgba(15,23,42,.24)` 的极扩散影（几乎贴着卡消失），
 * `.artifact-card` 只有 `0 1px 2px rgba(15,23,42,.03)`（等于没有），所以白玻璃底上
 * 只剩一圈同色圆角，读不出「卡」的边界。这里按视觉层次给两层影（近距接触影 + 远距柔和影），
 * 并锁死三条边界：
 * 1) 只动 `.gcard` / `.artifact-card` 的 box-shadow（含 hover），⛔ 不改共享的
 *    `--rp-glass-card-shadow`（.main-card/.team-card 共用）与 `--rp-quiet-shadow`（大量行卡共用）；
 * 2) 背景 / 边框 / 圆角 / 玻璃 blur 原样保留，⛔ 不新增 filter/transform/contain/祖先 blur
 *    （会为 fixed 后代建立包含块，破坏模态全屏）；
 * 3) 阴影不得被 `.gcard` 的 `overflow:hidden` 硬切：卡外影的竖直外扩必须 ≤ `.gc-body`
 *    下内边距 + `.gcard` 下边框（否则底部会出现一条硬截线）。
 *
 * <p>jsdom 不解析 CSS 变量（`getComputedStyle().boxShadow` 会原样返回 `var(...)`），
 * 所以「变量 → 实际两层影」的解析由本文件的结构断言行锁定；真实像素级 computed /
 * 未裁影 / 无横溢出由 `D:/tmp/nexusai-overview-artifact-shadow-evidence/` 的 Playwright
 * fixture（正式 globals.css + right-panel-glass.css，368/760，浅/暗）旁证。
 */

const ROOT = process.cwd()
const CSS_PATH = path.resolve(ROOT, 'src/styles/right-panel-glass.css')
const GLOBALS_PATH = path.resolve(ROOT, 'src/styles/globals.css')
const SCOPE = '.app.workspace-surface .right.right-drawer'
const DARK_SCOPE = '.app[data-theme="dark"].workspace-surface .right.right-drawer'

interface Rule {
  selectors: string[]
  body: string
  conditions: string[]
}

function readCss(file: string): string {
  return readFileSync(file, 'utf8').replace(/\r\n?/g, '\n')
}

function stripComments(source: string): string {
  return source.replace(/\/\*[\s\S]*?\*\//g, '')
}

function splitSelectors(header: string): string[] {
  return header.split(',').map((s) => s.trim().replace(/\s+/g, ' ')).filter(Boolean)
}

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

const norm = (s: string) => s.replace(/\s+/g, ' ').trim()

const cssText = readCss(CSS_PATH)
const globalCssText = readCss(GLOBALS_PATH)
const rules = parseRules(cssText)

const ruleFor = (selector: string) => rules.filter((r) => r.selectors.includes(selector))

/** 从「某个作用域块的声明文本」里取自定义属性的值（块内 token 定义）。 */
function tokenValue(scopeSelector: string, token: string): string {
  const blocks = rules.filter((r) => r.selectors.includes(scopeSelector))
  const hit = blocks.map((r) => r.body).join('\n').match(new RegExp(`${token}\\s*:\\s*([^;]+);`))
  expect(hit, `${scopeSelector} 缺少 ${token}`).toBeTruthy()
  return norm(hit![1])
}

const EXPECT = {
  light: {
    card: '0 1px 2px rgba(15, 23, 42, 0.06), 0 5px 14px -8px rgba(15, 23, 42, 0.22)',
    cardHover: '0 1px 2px rgba(15, 23, 42, 0.08), 0 5px 14px -8px rgba(15, 23, 42, 0.28)',
    group: '0 1px 0 rgba(255, 255, 255, 0.75) inset, 0 1px 2px rgba(15, 23, 42, 0.05), 0 10px 24px -18px rgba(15, 23, 42, 0.30)',
  },
  dark: {
    card: '0 1px 2px rgba(0, 0, 0, 0.28), 0 6px 16px -10px rgba(0, 0, 0, 0.50)',
    cardHover: '0 1px 2px rgba(0, 0, 0, 0.32), 0 6px 16px -10px rgba(0, 0, 0, 0.58)',
    group: '0 1px 0 rgba(255, 255, 255, 0.05) inset, 0 2px 6px rgba(0, 0, 0, 0.25), 0 12px 26px -18px rgba(0, 0, 0, 0.55)',
  },
} as const

describe('产物卡外阴影 · token 与选择器（浅 / 暗）', () => {
  it('浅色：产物专属 token 是两层影，且不等于旧的 quiet / glass 共享值', () => {
    expect(tokenValue(SCOPE, '--rp-artifact-card-shadow')).toBe(EXPECT.light.card)
    expect(tokenValue(SCOPE, '--rp-artifact-group-shadow')).toBe(EXPECT.light.group)
    const card = tokenValue(SCOPE, '--rp-artifact-card-shadow')
    expect(card, '旧 quiet 值 0 1px 2px .03 等于没影，必须换掉').not.toBe('0 1px 2px rgba(15, 23, 42, 0.03)')
    expect(card, '近距接触影 + 远距柔和影两层').toMatch(/0 1px 2px .*0 5px 14px -8px/)
  })

  it('浅色：.gcard 用分组影、.artifact-card 用小卡影，不再引用共享 token', () => {
    const gcard = ruleFor(`${SCOPE} .gcard`).map((r) => r.body).join('\n')
    expect(gcard).toMatch(/box-shadow\s*:\s*var\(--rp-artifact-group-shadow\)/)

    const cur = ruleFor(`${SCOPE} .gcard.cur`).map((r) => r.body).join('\n')
    expect(cur).toMatch(/box-shadow\s*:\s*var\(--rp-focus-ring\),\s*var\(--rp-artifact-group-shadow\)/)

    const card = ruleFor(`${SCOPE} .artifact-card`).map((r) => r.body).join('\n')
    expect(card).toMatch(/box-shadow\s*:\s*var\(--rp-artifact-card-shadow\)/)
    expect(card, '不得继续引用共享 quiet 影').not.toMatch(/box-shadow\s*:\s*var\(--rp-quiet-shadow\)/)
  })

  it('浅色：hover 保留基础外影（同几何加深），不是换成一条无关阴影', () => {
    expect(tokenValue(SCOPE, '--rp-artifact-card-shadow-hover')).toBe(EXPECT.light.cardHover)
    const hover = ruleFor(`${SCOPE} .artifact-card:hover`).map((r) => r.body).join('\n')
    expect(hover).toMatch(/box-shadow\s*:\s*var\(--rp-artifact-card-shadow-hover\)/)
    // 基础外影的两层几何必须仍在 hover 里（否则 hover 一过影就消失）
    expect(EXPECT.light.cardHover).toContain('0 1px 2px')
    expect(EXPECT.light.cardHover).toContain('0 5px 14px -8px')
  })

  it('深色：分组卡 / 小卡都有可见外影，且 hover 保留基础层', () => {
    expect(tokenValue(DARK_SCOPE, '--rp-artifact-card-shadow')).toBe(EXPECT.dark.card)
    expect(tokenValue(DARK_SCOPE, '--rp-artifact-card-shadow-hover')).toBe(EXPECT.dark.cardHover)
    expect(tokenValue(DARK_SCOPE, '--rp-artifact-group-shadow')).toBe(EXPECT.dark.group)
    expect(EXPECT.dark.cardHover).toContain('0 1px 2px')
    expect(EXPECT.dark.cardHover).toContain('0 6px 16px -10px')
  })

  it('只新增阴影：不带 filter/transform/perspective/contain/will-change（不建 fixed 包含块）', () => {
    const targets = [`${SCOPE} .gcard`, `${SCOPE} .artifact-card`, `${SCOPE} .artifact-card:hover`]
    for (const selector of targets) {
      const body = ruleFor(selector).map((r) => r.body).join('\n')
      for (const trigger of ['filter', 'transform', 'perspective', 'contain', 'will-change']) {
        expect(body, `${selector} 不得声明 ${trigger}`).not.toMatch(new RegExp(`(?:^|[^-])${trigger}\\s*:`, 'i'))
      }
    }
    // 外壳根仍必须是干净的几何层（回归：模态全屏包含块）
    const shell = ruleFor(`${SCOPE} .rp-tab-panel`).map((r) => r.body).join('\n')
    expect(shell).not.toMatch(/overflow\s*:/)
  })
})

/* ------------------------------------------------------------------ *
 * 真实 ArtifactCards + 正式 CSS：结构级 computed（jsdom）              *
 * ------------------------------------------------------------------ */

const deliverable = (id: string, title: string): SessionArtifactDto => ({
  id,
  kind: 'deliverable',
  title,
  localPath: `/tmp/${title}`,
  url: null,
  sizeBytes: 2048,
  summary: null,
  origin: 'deliverables',
  sourceMessageId: null,
  updatedAt: '2026-12-08T10:00:00+08:00',
  directory: false,
})

let container: HTMLDivElement
let root: Root

beforeAll(() => {
  // jsdom 会按真实选择器做基础级联；注入正式两份样式（globals 先、glass 后，与 App 一致）。
  for (const file of [GLOBALS_PATH, CSS_PATH]) {
    const style = document.createElement('style')
    style.setAttribute('data-artifact-shadow-test', path.basename(file))
    style.textContent = readCss(file)
    document.head.appendChild(style)
  }
})

beforeEach(() => {
  ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  container = document.createElement('div')
  document.body.appendChild(container)
  root = createRoot(container)
})

afterEach(() => {
  act(() => root.unmount())
  container.remove()
})

/** 与 RightPanel 真实产物分支一致：rp-tab-panel > gcard > gc-head + gc-body > ArtifactCards。 */
async function renderCards(theme: 'light' | 'dark', compact: boolean) {
  await act(async () => {
    root.render(
      <div className="app workspace-surface" data-theme={theme}>
        <div className="right right-drawer">
          <div className="rp-tab-panel">
            <div className="gcard">
              <div className="gc-head">
                <div className="gc-top"><span className="gc-time">10:00</span><span className="gc-n">3 个产物</span></div>
                <div className="gc-q">把这版方案整理一下</div>
              </div>
              <div className="gc-body">
                <ArtifactCards
                  items={[deliverable('a1', '方案.md'), deliverable('a2', '汇报.html'), deliverable('a3', '数据.xlsx')]}
                  compact={compact}
                  showOrigin
                  onOpen={() => {}}
                />
              </div>
            </div>
          </div>
        </div>
      </div>,
    )
    await Promise.resolve()
  })
  return {
    gcard: container.querySelector('.gcard') as HTMLElement,
    card: container.querySelector('.artifact-card') as HTMLElement,
    cards: container.querySelector('.artifact-cards') as HTMLElement,
    gcBody: container.querySelector('.gc-body') as HTMLElement,
  }
}

describe('真实产物卡 · computed 与裁切几何', () => {
  it('浅色：卡/分组卡的生效声明分别指向产物专属 token（不是旧的共享影）', async () => {
    const { gcard, card } = await renderCards('light', true)
    expect(getComputedStyle(card).boxShadow).toBe('var(--rp-artifact-card-shadow)')
    expect(getComputedStyle(gcard).boxShadow).toBe('var(--rp-artifact-group-shadow)')
  })

  it('深色：卡/分组卡同样生效产物专属 token', async () => {
    const { gcard, card } = await renderCards('dark', true)
    expect(getComputedStyle(card).boxShadow).toBe('var(--rp-artifact-card-shadow)')
    expect(getComputedStyle(gcard).boxShadow).toBe('var(--rp-artifact-group-shadow)')
  })

  it('小卡外影不会被 .gcard 的 overflow:hidden 硬切（外扩 ≤ gc-body 下内边距 + 边框）', async () => {
    const { gcard, gcBody } = await renderCards('light', true)
    expect(getComputedStyle(gcard).overflow).toBe('hidden')
    const paddingBottom = parseFloat(getComputedStyle(gcBody).paddingBottom)
    expect(paddingBottom).toBeGreaterThan(0)
    // 边框从 .gcard 规则文本取（jsdom 的 border 简写未必算进 computed）。
    const gcardBody = ruleFor(`${SCOPE} .gcard`).map((r) => r.body).join('\n')
    const border = parseFloat((gcardBody.match(/border\s*:\s*([\d.]+)px\s+solid/) ?? [])[1] ?? '0')
    expect(border).toBeGreaterThan(0)
    const budget = paddingBottom + border

    /** 取「第 2 层」阴影的 offsetY / blur / spread（括号内的逗号不算分隔）。 */
    const verticalExtent = (value: string) => {
      const layers: string[] = []
      let depth = 0
      let cur = ''
      for (const ch of value) {
        if (ch === '(') depth += 1
        if (ch === ')') depth -= 1
        if (ch === ',' && depth === 0) { layers.push(cur.trim()); cur = '' } else cur += ch
      }
      if (cur.trim()) layers.push(cur.trim())
      const second = layers[1]
      expect(second, '应有第二层远距影').toBeTruthy()
      const nums = second.replace(/rgba?\([^)]*\)/g, ' ').trim().split(/\s+/)
      // 形如：offsetX offsetY blur spread
      const offsetY = parseFloat(nums[1]) || 0
      const blur = parseFloat(nums[2]) || 0
      const spread = parseFloat(nums[3]) || 0
      return offsetY + blur + spread // spread 为负，向下外扩 = offsetY + blur - |spread|
    }
    const light = verticalExtent(EXPECT.light.card)
    const dark = verticalExtent(EXPECT.dark.card)
    expect(light, `浅色外扩 ${light}px 不得超出 ${budget}px`).toBeLessThanOrEqual(budget)
    expect(dark, `深色外扩 ${dark}px 不得超出 ${budget}px`).toBeLessThanOrEqual(budget)
  })

  it('窄栏 compact：容器允许换行、compact 规则放开最小宽度（368 下不横向溢出）', async () => {
    const { cards } = await renderCards('light', true)
    expect(getComputedStyle(cards).flexWrap).toBe('wrap')
    // jsdom 不完整实现 flex-basis/min-width 级联，这里钉源码合同；真实 368/760 无横溢出由 Playwright 旁证。
    const compact = ruleFor(`${SCOPE} .artifact-cards.compact .artifact-card`).map((r) => r.body).join('\n')
    expect(compact).toMatch(/padding\s*:\s*8px 9px/)
    expect(globalCssText).toMatch(/\.artifact-cards\.compact \.artifact-card \{[^}]*min-width:\s*0/)
  })
})