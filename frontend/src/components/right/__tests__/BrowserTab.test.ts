// @vitest-environment jsdom
import { describe, expect, it } from 'vitest'
import { normalizeBrowserUrl } from '@/components/right/BrowserTab'

/**
 * 内置浏览器地址校验（2026-12-07 · 安全边界）。
 *
 * <p>WHY：右栏 iframe 是正式功能，不是示例页；只允许 http/https、禁凭据、
 * 禁自身 origin、限长。任何放宽都可能把 javascript:/data: 或应用自身页面嵌进来。
 */

const SELF = 'http://localhost:3458'

describe('normalizeBrowserUrl', () => {
  it('省略协议自动补 https://', () => {
    const r = normalizeBrowserUrl('example.com/a?b=1', SELF)
    expect(r.ok).toBe(true)
    expect(r.url).toBe('https://example.com/a?b=1')
  })

  it('保留 http / https', () => {
    expect(normalizeBrowserUrl('http://example.com', SELF).url).toBe('http://example.com/')
    expect(normalizeBrowserUrl('https://example.com', SELF).url).toBe('https://example.com/')
  })

  it('拒绝非 http(s) scheme', () => {
    for (const raw of ['javascript:alert(1)', 'data:text/html,x', 'file:///etc/passwd', 'blob:http://x/y', 'about:blank']) {
      const r = normalizeBrowserUrl(raw, SELF)
      expect(r.ok, raw).toBe(false)
    }
  })

  it('拒绝带用户名/密码的 URL', () => {
    expect(normalizeBrowserUrl('https://user:pass@example.com', SELF).ok).toBe(false)
    expect(normalizeBrowserUrl('https://user@example.com', SELF).ok).toBe(false)
  })

  it('拒绝应用自身 origin', () => {
    const r = normalizeBrowserUrl('http://localhost:3458/settings', SELF)
    expect(r.ok).toBe(false)
    expect(r.error).toContain('自身')
  })

  it('拒绝超长地址', () => {
    const r = normalizeBrowserUrl(`https://example.com/${'a'.repeat(16400)}`, SELF)
    expect(r.ok).toBe(false)
  })

  it('空输入报错', () => {
    expect(normalizeBrowserUrl('   ', SELF).ok).toBe(false)
  })
})
