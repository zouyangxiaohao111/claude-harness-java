import { describe, expect, it } from 'vitest'
import { previewKindOfAttachment } from '../standalonePreview'

/**
 * [PASTE-TXT] 大段粘贴转出的 .txt / .log 必须可预览。
 *
 * <p>WHY：卡片可点开是附件的基本行为；映射回落到 `'file'` 时独立窗与待发预览都会显示
 * 「暂不支持预览该文件类型」—— 用户刚粘贴的日志反而看不了。
 */
describe('previewKindOfAttachment · 纯文本附件', () => {
  it('.txt → text（生成名以 ....txt 结尾同样命中）', () => {
    expect(previewKindOfAttachment({
      filename: 'at org.springframework....txt', type: 'file', mediaType: 'text/plain',
    })).toBe('text')
  })

  it('.log → text', () => {
    expect(previewKindOfAttachment({ filename: 'info.log' })).toBe('text')
  })

  it('.md 仍走 markdown（不被 text 分支抢走）', () => {
    expect(previewKindOfAttachment({ filename: 'notes.md' })).toBe('markdown')
  })
})

/**
 * [2026-12-08 右栏预览收口] HTML 附件必须映射成 `html` 而不是 `file`。
 *
 * <p>WHY：`file` 会走进「暂不支持预览该文件类型」；已有附件的 HTML 是用户可直接看的页面，
 * 应走 `html` 分支（取文本 → srcDoc 沙箱）。这里只防御**已有附件前端数据**，
 * 不扩后端上传白名单。
 */
describe('previewKindOfAttachment · HTML 附件', () => {
  it('.html → html（大小写兼容）', () => {
    expect(previewKindOfAttachment({ filename: '页面.html' })).toBe('html')
    expect(previewKindOfAttachment({ filename: 'PAGE.HTML' })).toBe('html')
  })

  it('.htm → html', () => {
    expect(previewKindOfAttachment({ filename: 'legacy.htm' })).toBe('html')
    expect(previewKindOfAttachment({ filename: 'LEGACY.HTM' })).toBe('html')
  })

  it('type=html 但无扩展名也映射 html', () => {
    expect(previewKindOfAttachment({ filename: 'inline', type: 'html' })).toBe('html')
  })
})
