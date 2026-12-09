/**
 * 滚动条「精确触发」全站验收 · 真实 Chromium（2026-12-09）
 *
 * 用户最新裁定：不仅是主对话，**任何一个页面都是如此** ——
 *   鼠标停在内容区不显示；只有指针精确进入滚动条轨道、连续快 wheel、键盘主动滚动才显示；
 *   慢滚/单次小幅/程序性滚动不显示；拖拽保持；停 900ms 隐藏；touch/高对比常显。
 *
 * 不走 vitest/jsdom（jsdom 不做滚动条布局），而是：
 *   1) esbuild 把 **正式** src/utils/scrollbarAutoHide.ts 打成浏览器 IIFE；
 *   2) 生成 file:// 夹具，直接 <link> **正式** scrollbar-autohide.css + globals.css + kb css；
 *   3) 在 headed Chromium（headless 下滚动条宽度恒为 0）里量真实像素/类/宽度，
 *      覆盖：聊天 / 右栏运行+文件树 / 设置 / 弹窗 / portal / 独立 preview / KB /
 *            document / horizontal / nested / 多容器×1000 行 performance。
 *
 * 运行：cd front && SB_EVIDENCE_DIR=<dir> node scripts/scrollbar-autohide.browser.mjs
 * 证据：截图 + results.json。退出码：0 全绿；1 有断言失败。
 */
import path from 'node:path'
import fs from 'node:fs'
import os from 'node:os'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { build } from 'esbuild'
import { chromium } from 'playwright'
import { PNG } from 'pngjs'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const FRONT = path.resolve(HERE, '..')
const UTIL_TS = path.join(FRONT, 'src/utils/scrollbarAutoHide.ts')
const AUTOHIDE_CSS = path.join(FRONT, 'src/styles/scrollbar-autohide.css')
const GLOBALS_CSS = path.join(FRONT, 'src/styles/globals.css')
const KB_SCOPE_CSS = path.join(FRONT, 'src/styles/kb/kb-scope.css')
const KB_ORPHAN_CSS = path.join(FRONT, 'src/styles/kb/kb-orphan.css')
const KB_CHROME_CSS = path.join(FRONT, 'src/styles/kb/kb-chrome.css')
const OUT = process.env.SB_EVIDENCE_DIR || path.join(os.tmpdir(), 'nexusai-scrollbar-evidence')

const results = []
const shotDir = path.join(OUT, 'shots')
const fixtureDir = path.join(OUT, 'fixtures')
fs.mkdirSync(shotDir, { recursive: true })
fs.mkdirSync(fixtureDir, { recursive: true })

function check(name, ok, detail) {
  results.push({ name, ok: !!ok, detail })
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail === undefined ? '' : ' :: ' + JSON.stringify(detail)}`)
}

const fileUrl = (p) => pathToFileURL(p).href
const rows = (n, label = '行') =>
  Array.from({ length: n }, (_, i) => `<div class="item" tabindex="0">${label} ${i + 1} · 内容内容内容内容</div>`).join('')
const wideRows = (n) =>
  Array.from({ length: n }, (_, i) => `<span class="wide">宽内容 ${i + 1}</span>`).join('')

const COMMON_HEAD = () => `<meta charset="utf-8">
<link rel="stylesheet" href="${fileUrl(GLOBALS_CSS)}">
<link rel="stylesheet" href="${fileUrl(KB_SCOPE_CSS)}">
<link rel="stylesheet" href="${fileUrl(KB_ORPHAN_CSS)}">
<link rel="stylesheet" href="${fileUrl(KB_CHROME_CSS)}">
<link rel="stylesheet" href="${fileUrl(AUTOHIDE_CSS)}">`

function genericFixtureHtml({ theme = 'light', fail = false, install = true } = {}) {
  const dark = theme === 'dark'
  const appTheme = dark ? ' data-theme="dark"' : ''
  const color = dark ? '#e6e6e8' : '#1d1d1f'
  const bg = dark ? '#17171c' : '#ffffff'
  const box = `style="width:300px;height:100px;overflow-y:auto;background:${bg};color:${color}"`
  const hbox = `style="width:300px;height:70px;overflow-x:auto;overflow-y:hidden;white-space:nowrap;background:${bg};color:${color}"`
  return `<!doctype html>
<html><head>${COMMON_HEAD()}
<style>
  html, body { margin: 0; }
  body { overflow: hidden; background: ${dark ? '#0d0d11' : '#f4f5f7'}; }
  .item { padding: 4px 6px; }
  .wide { display: inline-block; width: 120px; padding: 2px 4px; }
  .sbfixture { display: flex; flex-wrap: wrap; gap: 8px; align-items: flex-start; padding: 8px; width: 1040px; }
  .doc-line { padding: 6px 8px; border-bottom: 1px solid ${dark ? '#2a2a33' : '#e6e8ec'}; }
</style></head>
<body>
<div class="app" id="app"${appTheme} style="display:block;height:auto;overflow:visible;padding:0">
<div class="sbfixture">
  <div style="width:400px;height:120px;display:flex;flex-direction:column">
    <div class="stream" id="s-web" style="background:${bg};color:${color}">${rows(30)}</div>
  </div>
  <div class="kp-detail-body" id="s-kp" ${box}>${rows(30)}</div>
  <div class="ws-hp-list" id="s-hp" ${box}>${rows(30)}</div>
  <div class="app workspace-surface" style="display:block;height:auto;overflow:visible;padding:0">
    <div class="right-drawer-body" id="s-drawer" ${box}>${rows(30)}</div>
    <div class="right-tabs-scroll" id="s-tabs" ${hbox}>${wideRows(16)}</div>
    <div class="left" style="height:100px;overflow:hidden;padding:0"><div class="left-ws-scroll" id="s-leftws" ${box}>${rows(30)}</div></div>
  </div>
  <div class="kb-scope" style="color:${color}">
    <div class="igv-info__content" id="s-igv" ${box}>${rows(30)}</div>
    <div class="aside_box" style="height:100px;display:flex;flex-direction:column"><div class="menu_top" id="s-menu" ${box}>${rows(30)}</div></div>
    <div class="kb-folder-tree" id="s-tree" ${box}>${rows(30)}</div>
  </div>
  <div class="diff-pane" id="s-diff" ${hbox}>${wideRows(16)}</div>
  <div id="s-empty" style="width:300px;height:80px;overflow-y:auto;background:${bg};color:${color}">短内容</div>
  <div class="tabs" id="s-tabbar" style="width:300px;background:${bg};color:${color}">${wideRows(12)}</div>
  <div class="sm-cat-scroll" id="s-cat" style="width:300px;overflow-x:auto">${wideRows(12)}</div>
  <div class="permission-bubble" id="s-perm" style="height:80px;max-height:none;overflow-y:auto;width:300px;margin:0;background:${bg};color:${color}">${rows(30)}</div>
  <div id="s-drag" ${box}>${rows(30)}</div>
  <div id="s-same" style="width:300px;height:100px;overflow-y:auto;padding-right:24px;background:${bg};color:${color}">${rows(30)}</div>
  <div class="sb-modal" role="dialog" style="width:320px;height:130px;overflow:hidden;background:${bg};color:${color}">
    <div id="s-settings" style="width:100%;height:100%;overflow-y:auto">${rows(30)}</div>
  </div>
  <div class="sb-preview-root" style="width:320px;height:130px;overflow:hidden;background:${bg};color:${color}">
    <div id="s-preview" style="width:100%;height:100%;overflow-y:auto">${rows(30)}</div>
  </div>
  <div id="s-nest-outer" style="width:320px;height:220px;overflow-y:auto;background:${bg};color:${color}">
    <div id="s-nest-inner" style="width:240px;height:90px;overflow-y:auto;background:${bg};color:${color}">${rows(30)}</div>
    ${rows(40)}
  </div>
</div>
</div>
<div id="s-portal" style="position:fixed;left:8px;bottom:8px;width:300px;height:100px;overflow-y:auto;background:${dark ? '#1b1b21' : '#ffffff'};color:${dark ? '#e9e9ee' : '#20242b'}">${rows(30)}</div>
<script>
  window.__sbLog = []
  const nm = (t) => (t && ((typeof t.className === 'string' && t.className) ? t.className + (t.id ? '#' + t.id : '') : (t.id || t.tagName))) || '?'
  for (const type of ['pointerover', 'pointermove', 'pointerout']) {
    document.addEventListener(type, (e) => {
      window.__sbLog.push({ type, target: nm(e.target), x: Math.round(e.clientX), y: Math.round(e.clientY), t: Math.round(performance.now()) })
    }, { capture: true, passive: true })
  }
  window.__wheelLog = []
  document.addEventListener('wheel', (e) => {
    window.__wheelLog.push({ t: Math.round(performance.now()), dx: e.deltaX, dy: e.deltaY, target: nm(e.target) })
  }, { capture: true, passive: true })
</script>
<script src="./bundle.js"></script>
<script>
  ${fail ? "document.documentElement.setAttribute = () => { throw new Error('boom') }" : ''}
  window.__installResult = ${install ? 'SB.installScrollbarAutoHide()' : 'null'}
</script>
</body></html>`
}

/** 主对话真实结构：`.app.workspace-surface > .center > .stream > .stream-inner`。 */
function mainChatFixtureHtml({ theme = 'light' } = {}) {
  const dark = theme === 'dark'
  const bg = dark ? '#17171c' : '#ffffff'
  const fg = dark ? '#e6e6e8' : '#1d1d1f'
  const appTheme = dark ? ' data-theme="dark"' : ''
  return `<!doctype html>
<html><head>${COMMON_HEAD()}
<style>
  html, body { margin: 0; }
  body { background: ${dark ? '#0d0d11' : '#f4f5f7'}; }
  .item { padding: 6px 8px; border-bottom: 1px solid ${dark ? '#2a2a33' : '#e6e8ec'}; }
</style></head>
<body>
<div class="app workspace-surface" id="app"${appTheme} style="width:900px;height:520px;--left-w:0px;color:${fg};background:${bg}">
  <div class="center" id="main-center" style="height:100%">
    <div class="stream" id="s-main"><div class="stream-inner" id="s-main-inner">${rows(42, '消息')}</div></div>
  </div>
</div>
<script>
  window.__sbLog = []
  const nm = (t) => (t && ((typeof t.className === 'string' && t.className) ? t.className + (t.id ? '#' + t.id : '') : (t.id || t.tagName))) || '?'
  for (const type of ['pointerover', 'pointermove', 'pointerout']) {
    document.addEventListener(type, (e) => {
      window.__sbLog.push({ type, target: nm(e.target), x: Math.round(e.clientX), y: Math.round(e.clientY), t: Math.round(performance.now()) })
    }, { capture: true, passive: true })
  }
  window.__wheelLog = []
  document.addEventListener('wheel', (e) => {
    window.__wheelLog.push({ t: Math.round(performance.now()), dx: e.deltaX, dy: e.deltaY, target: nm(e.target) })
  }, { capture: true, passive: true })
</script>
<script src="./bundle.js"></script>
<script>window.__installResult = SB.installScrollbarAutoHide()</script>
</body></html>`
}

/** 文档级滚动：body 高于视口，viewport 滚动条挂在根元素。 */
function docFixtureHtml() {
  const lines = Array.from({ length: 220 }, (_, i) => `<div class="doc-line">文档行 ${i + 1} · 内容内容内容内容内容内容</div>`).join('')
  return `<!doctype html>
<html><head>${COMMON_HEAD()}
<style>
  html, body { margin: 0; }
  body { background: #f4f5f7; }
  .doc-line { padding: 8px 10px; border-bottom: 1px solid #e6e8ec; }
</style></head>
<body>${lines}
<script src="./bundle.js"></script>
<script>window.__installResult = SB.installScrollbarAutoHide()</script>
</body></html>`
}

/** 多容器 × 1000 行：验证推广全站后不会出现 pointermove 样式/布局风暴。 */
function perfFixtureHtml() {
  const boxes = Array.from({ length: 8 }, (_, i) =>
    `<div class="perf-box" id="p${i}" style="width:320px;height:140px;overflow-y:auto;min-width:0">${Array.from({ length: 1000 }, (_, j) => `<div class="perf-item">p${i} 行 ${j + 1}</div>`).join('')}</div>`,
  ).join('')
  return `<!doctype html>
<html><head>${COMMON_HEAD()}
<style>
  html, body { margin: 0; }
  body { overflow: hidden; background: #f4f5f7; }
  .perf-wrap { display: flex; flex-wrap: wrap; gap: 6px; padding: 6px; width: 1000px; }
  .perf-item { padding: 2px 4px; font-size: 12px; }
</style></head>
<body><div class="perf-wrap">${boxes}</div>
<script src="./bundle.js"></script>
<script>window.__installResult = SB.installScrollbarAutoHide()</script>
</body></html>`
}

async function buildBundle() {
  const outfile = path.join(fixtureDir, 'bundle.js')
  // IIFE + 经典 script：file:// 下 ES module 会被 CORS 拦掉。
  await build({
    entryPoints: [UTIL_TS],
    bundle: true,
    format: 'iife',
    globalName: 'SB',
    platform: 'browser',
    outfile,
    logLevel: 'silent',
  })
  return outfile
}

function writeFixtures() {
  fs.writeFileSync(path.join(fixtureDir, 'baseline.html'), genericFixtureHtml({ install: false }), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'light.html'), genericFixtureHtml({ install: true }), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'dark.html'), genericFixtureHtml({ theme: 'dark', install: true }), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'fail.html'), genericFixtureHtml({ install: true, fail: true }), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'main-chat-light.html'), mainChatFixtureHtml({}), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'main-chat-dark.html'), mainChatFixtureHtml({ theme: 'dark' }), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'doc.html'), docFixtureHtml(), 'utf8')
  fs.writeFileSync(path.join(fixtureDir, 'perf.html'), perfFixtureHtml(), 'utf8')
  return {
    baseline: fileUrl(path.join(fixtureDir, 'baseline.html')),
    light: fileUrl(path.join(fixtureDir, 'light.html')),
    dark: fileUrl(path.join(fixtureDir, 'dark.html')),
    fail: fileUrl(path.join(fixtureDir, 'fail.html')),
    mainChat: fileUrl(path.join(fixtureDir, 'main-chat-light.html')),
    mainChatDark: fileUrl(path.join(fixtureDir, 'main-chat-dark.html')),
    doc: fileUrl(path.join(fixtureDir, 'doc.html')),
    perf: fileUrl(path.join(fixtureDir, 'perf.html')),
  }
}

async function measure(page, id) {
  return page.evaluate((sel) => {
    const el = document.getElementById(sel)
    if (!el) return null
    const cs = getComputedStyle(el)
    const px = (v) => parseFloat(v) || 0
    const barV = el.offsetWidth - el.clientWidth - px(cs.borderLeftWidth) - px(cs.borderRightWidth)
    const barH = el.offsetHeight - el.clientHeight - px(cs.borderTopWidth) - px(cs.borderBottomWidth)
    return {
      barV,
      barH,
      scrollbarWidth: cs.scrollbarWidth,
      scrollbarColor: cs.scrollbarColor,
      thumbBg: getComputedStyle(el, '::-webkit-scrollbar-thumb').backgroundColor,
      clientW: el.clientWidth,
      clientH: el.clientHeight,
      scrollW: el.scrollWidth,
      scrollH: el.scrollHeight,
      color: cs.color,
      cls: el.className,
    }
  }, id)
}

async function measureRoot(page) {
  return page.evaluate(() => {
    const el = document.documentElement
    return {
      barV: window.innerWidth - el.clientWidth,
      barH: window.innerHeight - el.clientHeight,
      thumbBg: getComputedStyle(el, '::-webkit-scrollbar-thumb').backgroundColor,
      cls: el.className,
      clientW: el.clientWidth,
      clientH: el.clientHeight,
      scrollH: el.scrollHeight,
    }
  })
}

const isTransparent = (v) => !v || /rgba\(0,\s*0,\s*0,\s*0\)|transparent/i.test(v)
const thumbVisible = (m) => {
  if (!m) return false
  const webkit = !isTransparent(m.thumbBg)
  const thinColor = m.scrollbarColor && m.scrollbarColor !== 'auto' && !/rgba\(0,\s*0,\s*0,\s*0\)/i.test(m.scrollbarColor)
  return webkit || thinColor
}
const hasHover = (m) => !!m && /(^|\s)sb-hover(\s|$)/.test(m.cls)
const hasScrolling = (m) => !!m && /(^|\s)sb-scrolling(\s|$)/.test(m.cls)

function samplePng(buf, x, y) {
  const png = PNG.sync.read(buf)
  const i = (png.width * y + x) * 4
  return [png.data[i], png.data[i + 1], png.data[i + 2], png.data[i + 3]]
}
const dist = (a, b) => Math.abs(a[0] - b[0]) + Math.abs(a[1] - b[1]) + Math.abs(a[2] - b[2])
const lum = (p) => 0.2126 * p[0] + 0.7152 * p[1] + 0.0722 * p[2]

function wheelMetrics(log, clientSize) {
  if (!log.length) return { count: 0 }
  const first = log[0].t
  const last = log[log.length - 1].t
  const sum = log.reduce((a, w) => a + Math.max(Math.abs(w.dx || 0), Math.abs(w.dy || 0)), 0)
  const durMs = Math.max(last - first, 1)
  const speedPxPerSec = Math.round((sum / durMs) * 1000)
  return {
    count: log.length,
    durMs,
    sumPx: sum,
    speedPxPerSec,
    ratioPerSec: clientSize > 0 ? Number((speedPxPerSec / clientSize).toFixed(2)) : null,
  }
}

const WIDTH_EXPECT = {
  's-web': { axis: 'v', px: 8 },
  's-kp': { axis: 'v', px: 10 },
  's-hp': { axis: 'v', px: 10 },
  's-drawer': { axis: 'v', px: 10 },
  's-tabs': { axis: 'h', px: 10 },
  's-leftws': { axis: 'v', px: 0 },
  's-igv': { axis: 'v', px: 10 },
  's-menu': { axis: 'v', px: 10 },
  's-tree': { axis: 'v', px: 4 },
  's-diff': { axis: 'h', px: 6 },
  's-empty': { axis: 'v', px: 0 },
  's-tabbar': { axis: 'h', px: 0 },
  's-cat': { axis: 'h', px: 0 },
  's-perm': { axis: 'v', px: 0 },
  's-drag': { axis: 'v', px: 8 },
  's-same': { axis: 'v', px: 8 },
  's-settings': { axis: 'v', px: 8 },
  's-preview': { axis: 'v', px: 8 },
  's-nest-outer': { axis: 'v', px: 8 },
  's-nest-inner': { axis: 'v', px: 8 },
  's-portal': { axis: 'v', px: 8 },
}

async function rectOf(page, id) {
  return page.evaluate((sel) => {
    const r = document.getElementById(sel).getBoundingClientRect()
    return { x: r.left, y: r.top, width: r.width, height: r.height, right: r.right, bottom: r.bottom }
  }, id)
}

async function shotEl(page, name, id) {
  const buf = await page.locator('#' + id).screenshot()
  fs.writeFileSync(path.join(shotDir, name + '.png'), buf)
  return buf
}

/** 通用“内容 hover 不显示”断言集。 */
async function assertContentHoverHidden(page, ids, label) {
  for (const id of ids) {
    const r = await rectOf(page, id)
    await page.mouse.move(r.x + Math.min(60, r.width / 3), r.y + 20)
    await page.waitForTimeout(90)
    const m = await measure(page, id)
    check(`${label}: ${id} 内容区 hover 不显示`, !hasHover(m) && !hasScrolling(m) && !thumbVisible(m), { cls: m.cls, thumbBg: m.thumbBg, scrollbarColor: m.scrollbarColor })
  }
}

/** 通用“精确轨道 hover 显示；移回内容隐藏”断言集。 */
async function assertGutterHover(page, ids, label) {
  for (const id of ids) {
    const r = await rectOf(page, id)
    const horizontal = WIDTH_EXPECT[id]?.axis === 'h'
    if (horizontal) await page.mouse.move(r.x + 40, r.bottom - 3)
    else await page.mouse.move(r.right - 3, r.y + 16)
    await page.waitForTimeout(120)
    const on = await measure(page, id)
    check(`${label}: ${id} 轨道 hover 显示`, (hasHover(on) || thumbVisible(on)) && !hasScrolling(on), { cls: on.cls, thumbBg: on.thumbBg, scrollbarColor: on.scrollbarColor })
    const exp = WIDTH_EXPECT[id]
    if (exp) {
      const got = exp.axis === 'v' ? on.barV : on.barH
      check(`${label}: ${id} 轨道 hover 宽度仍 ${exp.px}px`, got === exp.px, { got })
    }
    // 移回内容区：回隐
    await page.mouse.move(r.x + 40, r.y + 24)
    await page.waitForTimeout(120)
    const off = await measure(page, id)
    check(`${label}: ${id} 移回内容回隐`, !hasHover(off) && !thumbVisible(off), { cls: off.cls, thumbBg: off.thumbBg })
  }
}

async function run() {
  await buildBundle()
  const urls = writeFixtures()

  const launchOpts = { headless: false, args: ['--force-device-scale-factor=1'] }
  const bundledChrome =
    process.env.SB_CHROME_PATH || 'C:/Users/WIN/AppData/Local/ms-playwright/chromium-1234/chrome-win64/chrome.exe'
  if (fs.existsSync(bundledChrome)) launchOpts.executablePath = bundledChrome
  else launchOpts.channel = 'chrome'
  const browser = await chromium.launch(launchOpts)
  const ctx = await browser.newContext({ viewport: { width: 1200, height: 1600 }, deviceScaleFactor: 1 })
  try {
    // ---------- 0) 基线（无 JS 门控）真实宽度 ----------
    const base = await ctx.newPage()
    await base.goto(urls.baseline)
    await base.waitForTimeout(300)
    const baseline = {}
    for (const id of Object.keys(WIDTH_EXPECT)) baseline[id] = await measure(base, id)
    check('基线页无 JS => 无门控属性', (await base.evaluate(() => document.documentElement.getAttribute('data-sb-autohide'))) === null)
    for (const [id, exp] of Object.entries(WIDTH_EXPECT)) {
      const m = baseline[id]
      const got = exp.axis === 'v' ? m.barV : m.barH
      check(`基线宽度 ${id} = ${exp.px}px`, got === exp.px, { got })
    }
    await base.close()

    // ---------- 1) 通用页面（全站推广） ----------
    const page = await ctx.newPage()
    await page.goto(urls.light)
    await page.waitForTimeout(300)
    check('安装成功 => true', (await page.evaluate(() => window.__installResult)) === true)
    check('门控属性存在', (await page.evaluate(() => document.documentElement.hasAttribute('data-sb-autohide'))) === true)
    check('重复安装幂等 => true', (await page.evaluate(() => SB.installScrollbarAutoHide())) === true)

    const idle = {}
    for (const id of Object.keys(WIDTH_EXPECT)) idle[id] = await measure(page, id)
    for (const [id, exp] of Object.entries(WIDTH_EXPECT)) {
      const got = exp.axis === 'v' ? idle[id].barV : idle[id].barH
      const baseGot = exp.axis === 'v' ? baseline[id].barV : baseline[id].barH
      check(`宽度保持且零变化 ${id} = ${exp.px}px`, got === exp.px && got === baseGot, { got, baseGot })
    }

    check('idle: webkit 容器拇指透明', isTransparent(idle['s-web'].thumbBg), idle['s-web'].thumbBg)
    check('idle: thin 容器颜色透明', /rgba\(0,\s*0,\s*0,\s*0\)/.test(idle['s-kp'].scrollbarColor), idle['s-kp'].scrollbarColor)
    check('idle: 4px 容器拇指透明', isTransparent(idle['s-tree'].thumbBg), idle['s-tree'].thumbBg)
    check('idle: 无溢出容器无假条', idle['s-empty'].barV === 0 && isTransparent(idle['s-empty'].thumbBg), idle['s-empty'])

    await page.mouse.move(1, 1)
    await shotEl(page, 'all-idle', 's-web')

    // 内容 hover：全部不显示（核心纠正）
    await assertContentHoverHidden(page,
      ['s-web', 's-kp', 's-drawer', 's-tree', 's-igv', 's-settings', 's-preview', 's-portal', 's-same'], '全站')
    await page.mouse.move(1, 1)
    await page.waitForTimeout(120)

    // 精确轨道 hover：显示；移回内容回隐
    await assertGutterHover(page, ['s-web', 's-kp', 's-tree', 's-settings', 's-preview', 's-portal'], '全站')
    await assertGutterHover(page, ['s-diff'], '横向')
    await page.mouse.move(1, 1)
    await page.waitForTimeout(120)

    // 同一 target 内容→轨道（pointerover 不再变化）由局部 pointermove 兜底
    await page.evaluate(() => { window.__sbLog = [] })
    const sameRect = await rectOf(page, 's-same')
    await page.mouse.move(sameRect.x + 60, sameRect.y + 20) // 内容
    await page.waitForTimeout(60)
    await page.mouse.move(sameRect.right - 20, sameRect.y + 20) // 容器自身右侧 padding
    await page.waitForTimeout(60)
    await page.mouse.move(sameRect.right - 3, sameRect.y + 20, { steps: 12 }) // 同一 target → 轨道
    await page.waitForTimeout(140)
    const sameOn = await measure(page, 's-same')
    const sameLog = await page.evaluate(() => window.__sbLog)
    check('同 target: 内容→轨道显示（局部 pointermove 兜底）', hasHover(sameOn) && thumbVisible(sameOn), { cls: sameOn.cls, thumbBg: sameOn.thumbBg })
    check('同 target: 真实 pointer 路径含 item→padding/container', sameLog.some((e) => /item/.test(e.target)) && sameLog.some((e) => /s-same/.test(e.target)), sameLog.slice(-8))
    await page.mouse.move(sameRect.x + 60, sameRect.y + 20, { steps: 8 })
    await page.waitForTimeout(120)
    const sameOff = await measure(page, 's-same')
    check('同 target: 轨道→内容回隐', !hasHover(sameOff) && !thumbVisible(sameOff), { cls: sameOff.cls, thumbBg: sameOff.thumbBg })
    await page.mouse.move(1, 1)

    // 慢 wheel / 单 notch：不显示
    const dragRect = await rectOf(page, 's-drag')
    await page.mouse.move(dragRect.x + 60, dragRect.y + 30)
    await page.waitForTimeout(1000)
    await page.evaluate(() => { window.__wheelLog = [] })
    for (let i = 0; i < 6; i += 1) { await page.mouse.wheel(0, 1); await page.waitForTimeout(30) }
    await page.waitForTimeout(120)
    const slow = await measure(page, 's-drag')
    const slowLog = await page.evaluate(() => window.__wheelLog)
    const slowMetrics = wheelMetrics(slowLog, slow.clientH)
    check('慢 wheel 连续不显示', isTransparent(slow.thumbBg) && !hasScrolling(slow) && !hasHover(slow), { cls: slow.cls, thumbBg: slow.thumbBg, slowMetrics })

    // 程序性滚动：不显示
    await page.evaluate(() => {
      const el = document.getElementById('s-drag')
      el.scrollTop = el.scrollHeight
      el.dispatchEvent(new Event('scroll'))
    })
    await page.waitForTimeout(150)
    const prog = await measure(page, 's-drag')
    check('程序性滚底不显示', isTransparent(prog.thumbBg) && !hasScrolling(prog), { cls: prog.cls, thumbBg: prog.thumbBg })

    // 快 wheel：显示；停 900ms 隐
    await page.evaluate(() => { const el = document.getElementById('s-drag'); el.scrollTop = 0 })
    await page.waitForTimeout(1000)
    await page.mouse.move(dragRect.x + 60, dragRect.y + 30)
    await page.evaluate(() => { window.__wheelLog = [] })
    for (let i = 0; i < 8; i += 1) { await page.mouse.wheel(0, 120); await page.waitForTimeout(8) }
    await page.waitForTimeout(100)
    const fast = await measure(page, 's-drag')
    const fastLog = await page.evaluate(() => window.__wheelLog)
    const fastMetrics = wheelMetrics(fastLog, fast.clientH)
    check('连续快 wheel 显示', thumbVisible(fast) && hasScrolling(fast), { cls: fast.cls, thumbBg: fast.thumbBg, fastMetrics })
    check('实测快滚 ratio 高于慢滚', (fastMetrics.ratioPerSec ?? 0) > (slowMetrics.ratioPerSec ?? 0), { slow: slowMetrics, fast: fastMetrics })
    await page.waitForTimeout(1000)
    const afterFast = await measure(page, 's-drag')
    check('停滚约 900ms 隐藏', isTransparent(afterFast.thumbBg) && !hasScrolling(afterFast), { cls: afterFast.cls, thumbBg: afterFast.thumbBg })

    // 键盘 PageDown：不受速度门槛
    await page.evaluate(() => { const el = document.getElementById('s-drag'); el.scrollTop = 0 })
    await page.focus('#s-drag .item:nth-child(1)')
    await page.keyboard.press('PageDown')
    await page.waitForTimeout(120)
    const kb = await measure(page, 's-drag')
    check('键盘 PageDown 显示', thumbVisible(kb) && hasScrolling(kb), { cls: kb.cls, thumbBg: kb.thumbBg })
    check('键盘后真实 scrollTop 已变化', (await page.evaluate(() => document.getElementById('s-drag').scrollTop)) > 0)
    await page.waitForTimeout(1000)

    // 拖拽 1.2s 不消失
    await page.mouse.move(dragRect.right - 3, dragRect.y + 30)
    await page.waitForTimeout(150)
    await page.mouse.down()
    await page.waitForTimeout(1200)
    const dragging = await measure(page, 's-drag')
    check('拖拽 1.2s 不消失', thumbVisible(dragging) && hasHover(dragging), { cls: dragging.cls, thumbBg: dragging.thumbBg })
    await page.mouse.move(dragRect.x + 50, dragRect.y + 30, { steps: 4 })
    await page.mouse.up()
    await page.waitForTimeout(120)
    const afterDrag = await measure(page, 's-drag')
    check('拖拽松手离开槽位回隐', !hasHover(afterDrag) && isTransparent(afterDrag.thumbBg), { cls: afterDrag.cls, thumbBg: afterDrag.thumbBg })
    await page.mouse.move(1, 1)

    // 宽度/内容宽多态不变
    const widthStates = { idle: idle['s-web'], hover: await measure(page, 's-web') }
    check('s-web 宽度恒 8px', widthStates.idle.barV === 8 && widthStates.hover.barV === 8, { idle: widthStates.idle.barV, hover: widthStates.hover.barV })
    check('s-web clientWidth 恒定', widthStates.idle.clientW === widthStates.hover.clientW, { idle: widthStates.idle.clientW, hover: widthStates.hover.clientW })

    // thin 容器快 wheel
    await page.evaluate(() => { document.getElementById('s-kp').scrollTop = 0 })
    await page.waitForTimeout(1000)
    const kpRect = await rectOf(page, 's-kp')
    await page.mouse.move(kpRect.x + 60, kpRect.y + 30)
    for (let i = 0; i < 8; i += 1) { await page.mouse.wheel(0, 120); await page.waitForTimeout(8) }
    await page.waitForTimeout(100)
    const kpFast = await measure(page, 's-kp')
    check('thin 容器快 wheel 显示且宽度 10px', thumbVisible(kpFast) && hasScrolling(kpFast) && kpFast.barV === 10, { cls: kpFast.cls, scrollbarColor: kpFast.scrollbarColor, barV: kpFast.barV })
    await page.waitForTimeout(1000)

    // 横向容器快 wheel
    await page.evaluate(() => { document.getElementById('s-diff').scrollLeft = 0 })
    await page.waitForTimeout(1000)
    const diffRect = await rectOf(page, 's-diff')
    await page.mouse.move(diffRect.x + 60, diffRect.y + 30)
    for (let i = 0; i < 8; i += 1) { await page.mouse.wheel(120, 0); await page.waitForTimeout(8) }
    await page.waitForTimeout(100)
    const diffFast = await measure(page, 's-diff')
    check('横向容器快 wheel 显示且宽度 6px', thumbVisible(diffFast) && hasScrolling(diffFast) && diffFast.barH === 6, { cls: diffFast.cls, thumbBg: diffFast.thumbBg, barH: diffFast.barH })
    await page.waitForTimeout(1000)

    // 嵌套：内层还能滚 → 内层；内层到底 → 链到父层
    const innerRect = await rectOf(page, 's-nest-inner')
    await page.mouse.move(innerRect.x + 40, innerRect.y + 20)
    await page.evaluate(() => { document.getElementById('s-nest-inner').scrollTop = 0 })
    await page.waitForTimeout(1000)
    for (let i = 0; i < 8; i += 1) { await page.mouse.wheel(0, 120); await page.waitForTimeout(8) }
    await page.waitForTimeout(100)
    const nestedInner = await measure(page, 's-nest-inner')
    const nestedOuter1 = await measure(page, 's-nest-outer')
    check('嵌套: 内层还能滚 → 只标记内层', hasScrolling(nestedInner) && !hasScrolling(nestedOuter1), { inner: nestedInner.cls, outer: nestedOuter1.cls })
    await page.waitForTimeout(1000)
    await page.evaluate(() => { const el = document.getElementById('s-nest-inner'); el.scrollTop = el.scrollHeight })
    await page.waitForTimeout(200)
    for (let i = 0; i < 8; i += 1) { await page.mouse.wheel(0, 120); await page.waitForTimeout(8) }
    await page.waitForTimeout(100)
    const nestedInner2 = await measure(page, 's-nest-inner')
    const nestedOuter2 = await measure(page, 's-nest-outer')
    check('嵌套: 内层到底 → 链到父层', hasScrolling(nestedOuter2) && !hasScrolling(nestedInner2), { inner: nestedInner2.cls, outer: nestedOuter2.cls })

    // 截图：轨道显示
    await page.mouse.move((await rectOf(page, 's-web')).right - 3, (await rectOf(page, 's-web')).y + 16)
    await page.waitForTimeout(140)
    await shotEl(page, 'all-gutter-hover', 's-web')
    await page.mouse.move(1, 1)

    // 无障碍：forced-colors / contrast-more
    await page.emulateMedia({ forcedColors: 'active' })
    await page.waitForTimeout(120)
    check('forced-colors: webkit 常显', thumbVisible(await measure(page, 's-web')))
    check('forced-colors: thin 常显', thumbVisible(await measure(page, 's-kp')))
    await shotEl(page, 'all-forced-colors', 's-web')
    await page.emulateMedia({ forcedColors: 'none', contrast: 'more' })
    await page.waitForTimeout(120)
    check('contrast-more: webkit 常显', thumbVisible(await measure(page, 's-web')))
    check('contrast-more: thin 常显', thumbVisible(await measure(page, 's-kp')))
    await page.emulateMedia({ contrast: 'no-preference' })
    await page.waitForTimeout(100)

    // reduced-motion：无 transition（原生不可动画）
    const reduced = await page.evaluate(() => ({
      thumbTransition: getComputedStyle(document.getElementById('s-web'), '::-webkit-scrollbar-thumb').transitionDuration,
      transition: getComputedStyle(document.getElementById('s-web')).transitionProperty,
    }))
    check('reduced-motion: 无 transition', /^0s|^$/.test(reduced.thumbTransition) && reduced.transition === 'all', reduced)

    // 卸载：恢复常显
    await page.evaluate(() => SB.uninstallScrollbarAutoHide())
    await page.waitForTimeout(80)
    check('卸载: 门控属性移除', (await page.evaluate(() => document.documentElement.getAttribute('data-sb-autohide'))) === null)
    check('卸载: 滚动条恢复常显', thumbVisible(await measure(page, 's-web')))
    await page.close()

    // ---------- 2) 深色页面 ----------
    const dark = await ctx.newPage()
    await dark.goto(urls.dark)
    await dark.waitForTimeout(300)
    const darkIdle = await measure(dark, 's-web')
    check('dark: idle 透明', isTransparent(darkIdle.thumbBg), darkIdle.thumbBg)
    // 内容 hover 仍隐藏（不是旧 :has）
    const dr = await rectOf(dark, 's-web')
    await dark.mouse.move(dr.x + 60, dr.y + 20)
    await dark.waitForTimeout(120)
    const darkHover = await measure(dark, 's-web')
    check('dark: 内容 hover 不显示', isTransparent(darkHover.thumbBg) && !hasHover(darkHover), { cls: darkHover.cls, thumbBg: darkHover.thumbBg })
    // 快 wheel 显示且拇指在深底提亮
    await dark.evaluate(() => { document.getElementById('s-web').scrollTop = 0 })
    await dark.waitForTimeout(1000)
    await dark.mouse.move(dr.x + 60, dr.y + 20)
    for (let i = 0; i < 8; i += 1) { await dark.mouse.wheel(0, 120); await dark.waitForTimeout(8) }
    await dark.waitForTimeout(100)
    const darkFast = await measure(dark, 's-web')
    check('dark: 快 wheel 显示且宽度 8px', thumbVisible(darkFast) && darkFast.barV === 8, { thumbBg: darkFast.thumbBg, barV: darkFast.barV })
    await dark.evaluate(() => { document.getElementById('s-web').scrollTop = 0 })
    await dark.waitForTimeout(60)
    const darkShot = await dark.locator('#s-web').screenshot()
    fs.writeFileSync(path.join(shotDir, 'dark-fast.png'), darkShot)
    const dThumb = samplePng(darkShot, Math.round(darkFast.clientW + 4), 10)
    check('dark: 拇指为浅色（深底提亮）', lum(dThumb) > 40, dThumb)
    // portal 内容 hover 隐藏
    const pr = await rectOf(dark, 's-portal')
    await dark.mouse.move(pr.x + 60, pr.y + 20)
    await dark.waitForTimeout(120)
    const darkPortal = await measure(dark, 's-portal')
    check('dark: portal 内容 hover 不显示', isTransparent(darkPortal.thumbBg) && !hasHover(darkPortal), { cls: darkPortal.cls, thumbBg: darkPortal.thumbBg })
    await dark.close()

    // ---------- 2.5) 触屏：常显 ----------
    const touchCtx = await browser.newContext({ viewport: { width: 1000, height: 1000 }, hasTouch: true, isMobile: true, deviceScaleFactor: 1 })
    const touch = await touchCtx.newPage()
    await touch.goto(urls.light)
    await touch.waitForTimeout(300)
    const media = await touch.evaluate(() => ({ coarse: matchMedia('(pointer: coarse)').matches, noHover: matchMedia('(hover: none)').matches }))
    check('touch: 媒体查询命中 coarse/no-hover', media.coarse || media.noHover, media)
    check('touch: webkit 常显', thumbVisible(await measure(touch, 's-web')))
    check('touch: thin 常显', thumbVisible(await measure(touch, 's-kp')))
    await touch.locator('#s-web').screenshot({ path: path.join(shotDir, 'touch-always-visible.png') })
    const touchChat = await touchCtx.newPage()
    await touchChat.goto(urls.mainChat)
    await touchChat.waitForTimeout(300)
    check('touch: 主对话 also 常显', thumbVisible(await measure(touchChat, 's-main')))
    await touchChat.close()
    await touchCtx.close()

    // ---------- 2.7) 主对话（真实结构） ----------
    const main = await ctx.newPage()
    await main.goto(urls.mainChat)
    await main.waitForTimeout(300)
    check('主对话: 安装成功', (await main.evaluate(() => window.__installResult)) === true)
    const mRect = await rectOf(main, 's-main')
    const mIdle = await measure(main, 's-main')
    check('主对话 idle: 透明且 8px', isTransparent(mIdle.thumbBg) && mIdle.barV === 8, { thumbBg: mIdle.thumbBg, barV: mIdle.barV })

    await main.evaluate(() => { window.__sbLog = [] })
    await main.hover('#s-main .item:nth-child(3)')
    await main.waitForTimeout(160)
    const mHover = await measure(main, 's-main')
    check('主对话: 内容 hover 不显示（核心）', isTransparent(mHover.thumbBg) && !hasHover(mHover) && !hasScrolling(mHover), { cls: mHover.cls, thumbBg: mHover.thumbBg })

    await main.evaluate(() => { window.__sbLog = [] })
    await main.mouse.move(mRect.x + 120, mRect.y + 40)
    await main.waitForTimeout(60)
    await main.mouse.move(mRect.right - 3, mRect.y + 60, { steps: 18 })
    await main.waitForTimeout(160)
    const mGutter = await measure(main, 's-main')
    const gutterPath = await main.evaluate(() => window.__sbLog)
    check('主对话: 内容→轨道显示', thumbVisible(mGutter) && hasHover(mGutter), { cls: mGutter.cls, thumbBg: mGutter.thumbBg })
    check('主对话: 真实 pointer 路径含 item→stream', gutterPath.some((e) => /item/.test(e.target)) && gutterPath.some((e) => /stream/.test(e.target)), gutterPath.slice(-10))
    await main.mouse.move(mRect.x + 120, mRect.y + 80)
    await main.waitForTimeout(160)
    const mLeave = await measure(main, 's-main')
    check('主对话: 离开轨道回隐', !hasHover(mLeave) && isTransparent(mLeave.thumbBg), { cls: mLeave.cls, thumbBg: mLeave.thumbBg })

    // 慢 wheel
    await main.mouse.move(mRect.x + 120, mRect.y + 60)
    await main.waitForTimeout(1000)
    await main.evaluate(() => { window.__wheelLog = [] })
    for (let i = 0; i < 6; i += 1) { await main.mouse.wheel(0, 1); await main.waitForTimeout(30) }
    await main.waitForTimeout(100)
    const mSlow = await measure(main, 's-main')
    const mSlowMetrics = wheelMetrics(await main.evaluate(() => window.__wheelLog), mSlow.clientH)
    check('主对话: 慢 wheel 不显示', isTransparent(mSlow.thumbBg) && !hasScrolling(mSlow), { cls: mSlow.cls, thumbBg: mSlow.thumbBg, mSlowMetrics })

    // 程序性滚底
    await main.evaluate(() => { const el = document.getElementById('s-main'); el.scrollTop = el.scrollHeight; el.dispatchEvent(new Event('scroll')) })
    await main.waitForTimeout(150)
    const mProg = await measure(main, 's-main')
    check('主对话: 程序性滚底不显示', isTransparent(mProg.thumbBg) && !hasScrolling(mProg), { cls: mProg.cls, thumbBg: mProg.thumbBg })

    // 快 wheel
    await main.evaluate(() => { document.getElementById('s-main').scrollTop = 0 })
    await main.waitForTimeout(1000)
    await main.mouse.move(mRect.x + 120, mRect.y + 60)
    await main.evaluate(() => { window.__wheelLog = [] })
    for (let i = 0; i < 8; i += 1) { await main.mouse.wheel(0, 120); await main.waitForTimeout(8) }
    await main.waitForTimeout(100)
    const mFast = await measure(main, 's-main')
    const mFastMetrics = wheelMetrics(await main.evaluate(() => window.__wheelLog), mFast.clientH)
    check('主对话: 快 wheel 显示', thumbVisible(mFast) && hasScrolling(mFast), { cls: mFast.cls, thumbBg: mFast.thumbBg, mFastMetrics })
    check('主对话: 快滚 ratio 高于慢滚', (mFastMetrics.ratioPerSec ?? 0) > (mSlowMetrics.ratioPerSec ?? 0), { slow: mSlowMetrics, fast: mFastMetrics })
    await main.waitForTimeout(1000)
    const mAfter = await measure(main, 's-main')
    check('主对话: 停滚 900ms 隐藏', isTransparent(mAfter.thumbBg) && !hasScrolling(mAfter), { cls: mAfter.cls, thumbBg: mAfter.thumbBg })

    // 键盘
    await main.focus('#s-main .item:nth-child(1)')
    await main.keyboard.press('PageDown')
    await main.waitForTimeout(120)
    const mKb = await measure(main, 's-main')
    check('主对话: 键盘 PageDown 显示', thumbVisible(mKb) && hasScrolling(mKb), { cls: mKb.cls, thumbBg: mKb.thumbBg })
    await main.waitForTimeout(1000)

    // 拖拽
    await main.mouse.move(mRect.right - 3, mRect.y + 40)
    await main.waitForTimeout(160)
    await main.mouse.down()
    await main.waitForTimeout(1200)
    const mDrag = await measure(main, 's-main')
    check('主对话: 拖拽 1.2s 不消失', thumbVisible(mDrag) && hasHover(mDrag), { cls: mDrag.cls, thumbBg: mDrag.thumbBg })
    await main.mouse.move(mRect.x + 100, mRect.y + 40, { steps: 4 })
    await main.mouse.up()
    await main.waitForTimeout(120)

    // 宽度多态
    const mStates = { idle: mIdle, hover: mHover, gutter: mGutter, slow: mSlow, programmatic: mProg, fast: mFast, after: mAfter }
    check('主对话: 宽度恒 8px（七态）', Object.values(mStates).every((m) => m.barV === 8), Object.fromEntries(Object.entries(mStates).map(([k, m]) => [k, m.barV])))
    check('主对话: clientWidth 不随状态变化', new Set(Object.values(mStates).map((m) => m.clientW)).size === 1, Object.fromEntries(Object.entries(mStates).map(([k, m]) => [k, m.clientW])))

    await main.emulateMedia({ forcedColors: 'active' })
    await main.waitForTimeout(140)
    check('主对话 forced-colors 常显', thumbVisible(await measure(main, 's-main')))
    await main.emulateMedia({ forcedColors: 'none', contrast: 'more' })
    await main.waitForTimeout(140)
    check('主对话 contrast:more 常显', thumbVisible(await measure(main, 's-main')))
    await main.emulateMedia({ contrast: 'no-preference' })
    await main.waitForTimeout(80)
    await main.evaluate(() => SB.uninstallScrollbarAutoHide())
    await main.waitForTimeout(100)
    check('主对话 卸载恢复常显', (await main.evaluate(() => document.documentElement.getAttribute('data-sb-autohide'))) === null && thumbVisible(await measure(main, 's-main')))
    await main.close()

    // 暗色主对话
    const mainDark = await ctx.newPage()
    await mainDark.goto(urls.mainChatDark)
    await mainDark.waitForTimeout(300)
    check('主对话暗色 idle 透明', isTransparent((await measure(mainDark, 's-main')).thumbBg))
    await mainDark.hover('#s-main .item:nth-child(3)')
    await mainDark.waitForTimeout(160)
    check('主对话暗色 内容 hover 不显示', isTransparent((await measure(mainDark, 's-main')).thumbBg))
    const dmRect = await rectOf(mainDark, 's-main')
    await mainDark.mouse.move(dmRect.x + 120, dmRect.y + 60)
    await mainDark.waitForTimeout(1000)
    for (let i = 0; i < 8; i += 1) { await mainDark.mouse.wheel(0, 120); await mainDark.waitForTimeout(8) }
    await mainDark.waitForTimeout(100)
    const dmFast = await measure(mainDark, 's-main')
    check('主对话暗色 快 wheel 可见且 8px', thumbVisible(dmFast) && dmFast.barV === 8, { thumbBg: dmFast.thumbBg, barV: dmFast.barV })
    await mainDark.close()

    // ---------- 2.9) document 根滚动 ----------
    const doc = await ctx.newPage()
    await doc.goto(urls.doc)
    await doc.waitForTimeout(300)
    check('document: 安装成功', (await doc.evaluate(() => window.__installResult)) === true)
    const rootIdle = await measureRoot(doc)
    check('document idle: 根滚动条透明', isTransparent(rootIdle.thumbBg), rootIdle.thumbBg)
    await doc.mouse.move(500, 200)
    await doc.waitForTimeout(120)
    check('document: 内容 hover 不显示', isTransparent((await measureRoot(doc)).thumbBg) && !hasHover(await measureRoot(doc)))
    // 程序性滚动不显示
    await doc.evaluate(() => window.scrollTo(0, 600))
    await doc.waitForTimeout(150)
    const docProg = await measureRoot(doc)
    check('document: 程序性滚动不显示', isTransparent(docProg.thumbBg) && !hasScrolling(docProg), { cls: docProg.cls, thumbBg: docProg.thumbBg })
    // 慢 wheel 不显示
    await doc.evaluate(() => window.scrollTo(0, 0))
    await doc.waitForTimeout(1000)
    await doc.mouse.move(500, 200)
    for (let i = 0; i < 6; i += 1) { await doc.mouse.wheel(0, 1); await doc.waitForTimeout(30) }
    await doc.waitForTimeout(100)
    const docSlow = await measureRoot(doc)
    check('document: 慢 wheel 不显示', isTransparent(docSlow.thumbBg) && !hasScrolling(docSlow), { cls: docSlow.cls, thumbBg: docSlow.thumbBg })
    // 快 wheel 显示（根元素挂 sb-scrolling）
    await doc.evaluate(() => window.scrollTo(0, 0))
    await doc.waitForTimeout(1000)
    await doc.mouse.move(500, 200)
    for (let i = 0; i < 8; i += 1) { await doc.mouse.wheel(0, 120); await doc.waitForTimeout(8) }
    await doc.waitForTimeout(100)
    const docFast = await measureRoot(doc)
    check('document: 快 wheel 显示（根 sb-scrolling）', hasScrolling(docFast) && thumbVisible(docFast), { cls: docFast.cls, thumbBg: docFast.thumbBg })
    check('document: 根滚动条宽度未变', docFast.barV === rootIdle.barV, { idle: rootIdle.barV, fast: docFast.barV })
    await doc.screenshot({ path: path.join(shotDir, 'document-fast.png') })
    await doc.close()

    // ---------- 2.10) 多容器 × 1000 行 performance ----------
    const perf = await ctx.newPage()
    await perf.goto(urls.perf)
    await perf.waitForTimeout(400)
    await perf.evaluate(() => {
      window.__rect = 0
      window.__gcs = 0
      const origRect = Element.prototype.getBoundingClientRect
      Element.prototype.getBoundingClientRect = function () {
        window.__rect += 1
        return origRect.apply(this, arguments)
      }
      const origGcs = window.getComputedStyle.bind(window)
      window.getComputedStyle = function (...args) {
        window.__gcs += 1
        return origGcs(...args)
      }
    })
    const pRect = await rectOf(perf, 'p0')
    await perf.mouse.move(pRect.x + 40, pRect.y + 40)
    for (let i = 0; i < 20; i += 1) await perf.mouse.move(pRect.x + 30 + (i % 50), pRect.y + 30 + (i % 60))
    const before = await perf.evaluate(() => ({ rect: window.__rect, gcs: window.__gcs }))
    const t0 = Date.now()
    for (let i = 0; i < 200; i += 1) await perf.mouse.move(pRect.x + 20 + (i % 80), pRect.y + 20 + (i % 70))
    const elapsedMs = Date.now() - t0
    const after = await perf.evaluate(() => ({ rect: window.__rect, gcs: window.__gcs }))
    check('performance: 内容区 pointermove 不触发 getBoundingClientRect 风暴', after.rect - before.rect <= 8, { rectDelta: after.rect - before.rect, before, after })
    check('performance: 内容区 pointermove 不触发 getComputedStyle 风暴', after.gcs - before.gcs <= 8, { gcsDelta: after.gcs - before.gcs, before, after })
    check('performance: 200 次 pointermove 耗时可控', elapsedMs < 6000, { elapsedMs })
    await perf.screenshot({ path: path.join(shotDir, 'perf-1000rows.png') })
    await perf.close()

    // ---------- 3) JS 失败 fail-open ----------
    const fail = await ctx.newPage()
    await fail.goto(urls.fail)
    await fail.waitForTimeout(300)
    check('fail-open: 安装返回 false', (await fail.evaluate(() => window.__installResult)) === false)
    check('fail-open: 无门控属性', (await fail.evaluate(() => document.documentElement.getAttribute('data-sb-autohide'))) === null)
    check('fail-open: 滚动条保持常显', thumbVisible(await measure(fail, 's-web')))
    await fail.locator('#s-web').screenshot({ path: path.join(shotDir, 'fail-open.png') })
    await fail.close()

    // 汇总
    const failed = results.filter((r) => !r.ok)
    fs.writeFileSync(
      path.join(OUT, 'results.json'),
      JSON.stringify({ ua: await browser.version(), passed: results.length - failed.length, failed: failed.length, results }, null, 2),
    )
    console.log(`\nRESULT: ${results.length - failed.length}/${results.length} passed, ${failed.length} failed`)
    console.log('evidence:', OUT)
    return failed.length === 0
  } finally {
    await browser.close()
  }
}

run()
  .then((ok) => process.exit(ok ? 0 : 1))
  .catch((error) => {
    console.error(error)
    process.exit(1)
  })