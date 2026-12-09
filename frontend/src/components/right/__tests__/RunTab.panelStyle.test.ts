import { readFileSync } from 'node:fs'
import path from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * 运行 Tab 外层玻璃面板（2026-12-07）的**结构防线**。
 *
 * <h2>WHY 需要这组断言</h2>
 * 批准设计里「整块运行面板」是一层 24px 圆角浅玻璃壳（.panel：内边距 + 白描边 +
 * 浅渐变 + 柔影 + backdrop blur），但正式移植只给内部卡片做了圆角玻璃，外层
 * `.run-tab` 仍是直角透明容器，用户看到的就是「怎么直角了」。
 * 这组测试把修复钉死在 `.run-tab` 这一层，防止再次漏掉或被内部卡片规则稀释：
 * 1) 必须存在外层规则，且它落在右栏抽屉作用域内（含深色前缀），不外溢到其它 Tab；
 * 2) 必须真的声明 24px 圆角、玻璃背景/blur、描边/阴影/内边距（解析规则体，不搜注释）；
 * 3) 无 backdrop-filter 时浅/暗两套实底回退都必须覆盖 `.run-tab`；
 * 4) 不允许 `overflow: hidden` 裁内容（圆角靠内边距留白实现）。
 */

const ROOT = process.cwd()
const CSS_PATH = path.resolve(ROOT, 'src/styles/globals.css')
const SCOPE = '.app.workspace-surface .right.right-drawer'
const DARK_SCOPE = '.app[data-theme="dark"].workspace-surface .right.right-drawer'
const PANEL = `${SCOPE} .run-tab`
const DARK_PANEL = `${DARK_SCOPE} .run-tab`

interface Rule {
  selectors: string[]
  body: string
  conditions: string[]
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

const cssText = readFileSync(CSS_PATH, 'utf8').replace(/\r\n?/g, '\n')
const rules = parseRules(cssText)
const normalize = (body: string) => body.replace(/\s+/g, ' ')

function ruleFor(selector: string, conditions: 'base' | 'fallback' = 'base'): Rule | undefined {
  return rules.find((rule) => {
    if (!rule.selectors.includes(selector)) return false
    const isFallback = rule.conditions.some((c) => c.startsWith('@supports not'))
    return conditions === 'fallback' ? isFallback : !isFallback
  })
}

describe('运行 Tab 外层玻璃面板 · 作用域', () => {
  it('⭐ `.run-tab` 外层规则存在且落在右栏抽屉作用域（浅色 + 深色前缀）', () => {
    expect(rules.length, 'CSS 解析失败：没有解析出任何规则').toBeGreaterThan(100)
    expect(ruleFor(PANEL), `缺少作用域规则：${PANEL}`).toBeTruthy()
    expect(ruleFor(DARK_PANEL), `缺少深色作用域规则：${DARK_PANEL}`).toBeTruthy()
  })

  it('⭐ 不存在未加作用域的外层 `.run-tab` 规则（不会外溢到其它 Tab）', () => {
    const offenders = rules
      .flatMap((rule) => rule.selectors)
      .filter((selector) => selector === '.run-tab' || selector === '.run-tab)')
    expect(offenders, `未作用域选择器：\n${offenders.join('\n')}`).toEqual([])
  })
})

describe('运行 Tab 外层玻璃面板 · 认可设计值', () => {
  it('⭐ 外层是 24px 圆角玻璃壳：radius / 渐变 / blur / 白描边 / 柔影 / 内边距', () => {
    const rule = ruleFor(PANEL)
    expect(rule, `缺少作用域规则：${PANEL}`).toBeTruthy()
    const body = normalize(rule!.body)

    expect(body, '缺少 24px 圆角').toMatch(/border-radius\s*:\s*24px/)
    expect(body, '缺少设计同源浅渐变玻璃').toMatch(
      /background\s*:\s*linear-gradient\(180deg, rgba\(252, 253, 255, 0?\.82\), rgba\(248, 250, 253, 0?\.66\)\)/,
    )
    expect(body, '缺少 backdrop blur 26px saturate 1.25').toMatch(
      /backdrop-filter\s*:\s*blur\(26px\)\s+saturate\(1\.25\)/,
    )
    expect(body, '缺少 -webkit-backdrop-filter 回退').toMatch(
      /-webkit-backdrop-filter\s*:\s*blur\(26px\)\s+saturate\(1\.25\)/,
    )
    expect(body, '缺少 1px 白描边').toMatch(/border\s*:\s*1px solid rgba\(255, 255, 255, 0?\.85\)/)
    expect(body, '缺少 inset 高光/柔影').toMatch(/box-shadow\s*:[^;]*inset/)
    expect(body, '缺少面板内边距').toMatch(/padding\s*:\s*22px 20px 18px/)
  })

  it('⭐ 外层设置了 box-sizing / min-width，且不加 padding 后溢出、不 overflow:hidden 裁内容', () => {
    const body = normalize(ruleFor(PANEL)!.body)
    expect(body, '缺少 box-sizing').toMatch(/box-sizing\s*:\s*border-box/)
    expect(body, '缺少 min-width: 0').toMatch(/min-width\s*:\s*0/)
    expect(body, '⛔ 不允许 overflow:hidden 裁内容').not.toMatch(/overflow(?:-[xy])?\s*:\s*hidden/)
    expect(body, '不应改动容器查询（单列靠它）').toMatch(/container\s*:\s*run-tab\s*\/\s*inline-size/)
  })

  it('⭐ 深色段有对应外层深玻璃（渐变 + blur + 深描边；圆角继承基础规则）', () => {
    const body = normalize(ruleFor(DARK_PANEL)!.body)
    expect(body, '深色缺少渐变玻璃').toMatch(/background\s*:\s*linear-gradient\(/)
    expect(body, '深色缺少 backdrop blur').toMatch(/backdrop-filter\s*:\s*blur\(26px\)/)
    expect(body, '深色缺少 -webkit backdrop blur').toMatch(/-webkit-backdrop-filter\s*:\s*blur\(26px\)/)
    expect(body, '深色缺少深色描边').toMatch(/border-color\s*:\s*rgba\(255, 255, 255, 0?\.1\d?\)/)
  })
})

describe('运行 Tab 外层玻璃面板 · 无 backdrop-filter 实底回退', () => {
  it('⭐ 浅色 @supports not(backdrop-filter) 实底覆盖 `.run-tab`', () => {
    const fallback = ruleFor(PANEL, 'fallback')
    expect(fallback, '缺少 .run-tab 的 @supports not 浅色回退').toBeTruthy()
    expect(normalize(fallback!.body), '回退必须是实底纯色').toMatch(/background\s*:\s*var\(--surface-1,\s*#fff\)/)
  })

  it('⭐ 深色 @supports not(backdrop-filter) 实底覆盖 `.run-tab`', () => {
    const fallback = ruleFor(DARK_PANEL, 'fallback')
    expect(fallback, '缺少 .run-tab 的 @supports not 深色回退').toBeTruthy()
    expect(normalize(fallback!.body), '深色回退必须是实底纯色').toMatch(
      /background\s*:\s*var\(--surface-1,\s*#1e242e\)/,
    )
  })
})