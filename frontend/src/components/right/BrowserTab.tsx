import { useState } from 'react'
import { openExternalUrl } from '@/utils/openExternal'

/**
 * 右栏内置浏览器标签页（2026-12-07）。
 *
 * <p><b>安全边界</b>（不可放宽）：
 * <ul>
 *   <li>仅允许 http / https；其它 scheme（javascript/data/file/blob/about…）一律拒绝；</li>
 *   <li>地址长度 ≤ 16384；</li>
 *   <li>拒绝携带用户名/密码的 URL；</li>
 *   <li>拒绝嵌入应用自身 origin（避免自我嵌套/钓鱼回路）；</li>
 *   <li>iframe 使用 sandbox（不加 allow-same-origin 与 allow-scripts 的组合逃逸）。</li>
 * </ul>
 *
 * <p><b>不谎报成功</b>：跨域 iframe 无法得知对方是否允许嵌入（X-Frame-Options / CSP），
 * 因此页面只提示「可能拒绝嵌入，可在系统浏览器打开」，不显示「已成功加载」结论。
 * 地址栏必须由用户主动提交才加载，组件挂载不自动访问外网。
 */

const MAX_URL_LENGTH = 16384

export interface BrowserUrlResult {
  ok: boolean
  url?: string
  error?: string
}

/**
 * 规范化并校验用户输入的网址（纯函数 · 可单测）。
 *
 * @param raw 用户输入（可省略 https://）
 * @param selfOrigin 应用自身 origin，默认取当前窗口
 */
export function normalizeBrowserUrl(raw: string, selfOrigin?: string): BrowserUrlResult {
  const input = (raw ?? '').trim()
  if (!input) return { ok: false, error: '请输入网址' }
  if (input.length > MAX_URL_LENGTH) return { ok: false, error: '网址过长（上限 16384 字符）' }

  // 明确带 scheme:// 或危险 scheme 前缀 → 原样解析；否则按域名补 https://
  const explicitScheme = /^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(input)
    || /^(javascript|data|file|blob|about|vbscript|chrome|chrome-extension):/i.test(input)
  const candidate = explicitScheme ? input : `https://${input}`

  let parsed: URL
  try {
    parsed = new URL(candidate)
  } catch {
    return { ok: false, error: '网址格式不正确' }
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    return { ok: false, error: '仅支持 http / https 地址' }
  }
  if (parsed.username || parsed.password) {
    return { ok: false, error: '网址不能包含用户名或密码' }
  }
  const self = selfOrigin ?? (typeof window !== 'undefined' ? window.location.origin : '')
  if (self && self !== 'null' && parsed.origin === self) {
    return { ok: false, error: '不能内嵌应用自身地址' }
  }
  if (parsed.toString().length > MAX_URL_LENGTH) {
    return { ok: false, error: '网址过长（上限 16384 字符）' }
  }
  return { ok: true, url: parsed.toString() }
}

export function BrowserTab() {
  const [address, setAddress] = useState('')
  const [src, setSrc] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const submit = () => {
    const r = normalizeBrowserUrl(address)
    if (!r.ok || !r.url) {
      setError(r.error ?? '网址无效')
      return
    }
    setError(null)
    setSrc(r.url)
  }

  return (
    <div className="browse-tab">
      <form
        className="browse-bar"
        onSubmit={(e) => { e.preventDefault(); submit() }}
      >
        <input
          className="browse-input"
          type="text"
          value={address}
          onChange={(e) => setAddress(e.target.value)}
          placeholder="输入网址（自动补 https://）"
          aria-label="网址"
          spellCheck={false}
        />
        <button className="browse-btn" type="submit">加载</button>
        <button
          className="browse-btn ghost"
          type="button"
          disabled={!src}
          onClick={() => { if (src) void openExternalUrl(src) }}
          title="在系统浏览器打开"
        >外开</button>
      </form>
      {error && <div className="browse-error">{error}</div>}
      {src ? (
        <>
          <iframe
            key={src}
            className="browse-frame"
            src={src}
            title="内置浏览器"
            sandbox="allow-scripts allow-forms allow-popups allow-modals"
            referrerPolicy="no-referrer"
          />
          <div className="browse-note">
            站点可能通过 X-Frame-Options / CSP 拒绝嵌入；若页面空白，请点「外开」在系统浏览器查看。
            内置页无法确认对方是否允许嵌入，故不显示“加载成功”。
          </div>
        </>
      ) : (
        <div className="browse-empty">
          <div className="browse-empty-title">内置浏览器</div>
          <div className="browse-empty-desc">在上方输入 http / https 地址并点「加载」；不会自动访问外网。</div>
        </div>
      )}
    </div>
  )
}
