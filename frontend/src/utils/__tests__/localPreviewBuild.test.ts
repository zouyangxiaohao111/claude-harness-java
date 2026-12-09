import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * `buildLocalPreviewPayload`：本地文件 → 预览载荷的**唯一构造规则**。
 *
 * <p><b>WHY（规则九）</b>：右栏与独立窗都要预览本地文件，构造规则只能有一份。html 走
 * 内联 `code`（沙箱 srcDoc 需要文本），其余走 `item.path` 三态。html 的体积上限（≈3.5M，
 * 由独立窗 localStorage 描述符 5MB quota 反推）必须在这里兜住，否则点击「没反应」。
 */
const readFileMock = vi.hoisted(() => vi.fn())
vi.mock('@tauri-apps/plugin-fs', () => ({ readFile: readFileMock, exists: vi.fn() }))

/** 延迟到 mock 生效后再导入（模块顶部会解析 plugin-fs 的动态 import 通道）。 */
import { buildLocalPreviewPayload } from '../localFileLink'

const enc = (s: string) => new TextEncoder().encode(s)

beforeEach(() => readFileMock.mockReset())

describe('buildLocalPreviewPayload', () => {
  it('html → 读文本进 code，且保留 item.path（供稳定 token）', async () => {
    readFileMock.mockResolvedValue(enc('<h1>hi</h1>'))
    const r = await buildLocalPreviewPayload('D:/repo/entry.html')
    expect(r.ok).toBe(true)
    if (!r.ok) return
    expect(r.payload.type).toBe('html')
    expect(r.payload.code).toBe('<h1>hi</h1>')
    expect(r.payload.item?.path, 'html 也带 path，token 才能按路径去重').toBe('D:/repo/entry.html')
  })

  it('HTML 体积边界：等于 3.5M 通过，超过 1 字节 → too-large', async () => {
    readFileMock.mockResolvedValue(enc('x'.repeat(3_500_000)))
    const ok = await buildLocalPreviewPayload('D:/a/limit.html')
    expect(ok.ok).toBe(true)

    readFileMock.mockResolvedValue(enc('x'.repeat(3_500_001)))
    const tooLarge = await buildLocalPreviewPayload('D:/a/big.html')
    expect(tooLarge).toEqual({ ok: false, reason: 'too-large' })
  })

  it('md / txt / 图片 / pdf → 对应类型 + item.path 源', async () => {
    const md = await buildLocalPreviewPayload('D:/a/notes.md')
    expect(md.ok && md.payload.type).toBe('markdown')
    const txt = await buildLocalPreviewPayload('D:/a/info.log')
    expect(txt.ok && txt.payload.type).toBe('text')
    const png = await buildLocalPreviewPayload('D:/a/p.png')
    expect(png.ok && png.payload.type).toBe('image')
    if (png.ok) {
      expect(png.payload.item).toMatchObject({ path: 'D:/a/p.png', mediaType: 'image/png' })
    }
    const pdf = await buildLocalPreviewPayload('D:/a/p.pdf')
    expect(pdf.ok && pdf.payload.type).toBe('pdf')
  })

  it('未知类型 → unsupported', async () => {
    expect(await buildLocalPreviewPayload('D:/a/app.exe')).toEqual({ ok: false, reason: 'unsupported' })
  })

  it('html 读盘失败 → failed', async () => {
    // ⚠️ 用 Promise.reject 形式而非 async throw：Vitest 在 hook 环境下对「async mock 抛错」的
    // 未处理拒绝归属有误报，会让本用例假红（readFile 实际只被调用一次，已断言）。
    readFileMock.mockImplementationOnce(() => Promise.reject(new Error('io')))
    const r = await buildLocalPreviewPayload('D:/a/broken.html')
    expect(r).toEqual({ ok: false, reason: 'failed' })
    expect(readFileMock).toHaveBeenCalledTimes(1)
  })
})