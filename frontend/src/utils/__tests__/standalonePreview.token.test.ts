import { describe, expect, it } from 'vitest'
import { previewTokenOf, type StandalonePayload } from '../standalonePreview'

/**
 * 右栏预览标签的去重键（`previewTokenOf`）。
 *
 * <p><b>WHY（规则九）</b>：同一份资源在任意会话 / 重复点击下必须是**同一个 token**，
 * 否则每次点击都新开一个 `preview:<token>` 标签（「重复预览」缺陷正是多标签/多窗口）。
 * 同时不同来源（附件 / 本地文件 / 项目 / 产物 / 知识库 / 内联 html）必须**命名空间隔离**，
 * 否则裸 id 撞在一起会让 A 资源读到 B 资源的预览内容。
 */
const p = (over: Partial<StandalonePayload>): StandalonePayload => ({ type: 'file', title: 't', ...over })

describe('previewTokenOf · 稳定去重键', () => {
  it('附件优先 contentId（持久化、跨刷新稳定）', () => {
    const py = p({ item: { contentId: '77', url: '/attachments/content/SID/77', filename: 'a.pdf' } })
    expect(previewTokenOf(py)).toBe('att:77')
    // 结构相同的新对象 → 同 token（重复点击复用同一标签）
    expect(previewTokenOf({ ...py })).toBe(previewTokenOf(py))
  })

  it('本地文件按 path 稳定；html 带 code 也仍走 local', () => {
    expect(previewTokenOf(p({ item: { path: 'D:/a/b.pdf' } }))).toBe('local:D:/a/b.pdf')
    // buildLocalPreviewPayload 产出的 html 同时带 code 与 item.path ⇒ token 仍以路径为准
    expect(previewTokenOf(p({ type: 'html', code: '<b>x</b>', item: { path: 'D:/a/b.html' } })))
      .toBe('local:D:/a/b.html')
  })

  it('不同来源命名空间不碰撞（att/local/proj/art/kb/code）', () => {
    const att = previewTokenOf(p({ item: { contentId: '1' } }))
    const local = previewTokenOf(p({ item: { path: '1' } }))
    const proj = previewTokenOf(p({ project: { id: '1', path: '1' } }))
    const art = previewTokenOf(p({ artifact: { sessionId: '1', artifactId: '1' } }))
    const kb = previewTokenOf(p({ kb: { knowledgeId: '1' } }))
    const code = previewTokenOf(p({ type: 'html', code: '1' }))
    const all = [att, local, proj, art, kb, code]
    expect(new Set(all).size, '六种来源必须得到六个不同 token').toBe(all.length)
    expect(att.startsWith('att:')).toBe(true)
    expect(local.startsWith('local:')).toBe(true)
    expect(proj.startsWith('proj:')).toBe(true)
    expect(art.startsWith('art:')).toBe(true)
    expect(kb.startsWith('kb:')).toBe(true)
    expect(code.startsWith('code:')).toBe(true)
  })

  it('内联 html：同内容同 token，不同内容不同 token', () => {
    const a = previewTokenOf(p({ type: 'html', code: 'abc' }))
    const b = previewTokenOf(p({ type: 'html', code: 'abc' }))
    const c = previewTokenOf(p({ type: 'html', code: 'abd' }))
    expect(a).toBe(b)
    expect(a.startsWith('code:3:')).toBe(true)
    expect(a).not.toBe(c)
  })

  it('无任何内容源 → unknown（不与任何命名空间相撞）', () => {
    expect(previewTokenOf(p({}))).toBe('unknown')
  })
})