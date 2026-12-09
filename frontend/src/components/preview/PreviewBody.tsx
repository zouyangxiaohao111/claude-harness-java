/**
 * 预览内容体 · **唯一渲染实现**（独立预览窗与统一右栏共用）。
 *
 * <p>从 {@link StandalonePreviewView} 的 body 分支原样抽出：按 {@link StandalonePayload.type}
 * 分派到 html 沙箱 iframe / MarkdownTextV2 / 纯文本 / pdf.js / docx-preview / Univer / 图片 /
 * 音视频，并统一用 `.stand-body` 壳承接高度（iframe/PDF 需要父级有真高度）。
 *
 * <p>⛔ 不要再写第二套渲染分支：独立窗只保留窗口壳/标题栏/生命周期，正文一律挂这里；
 * 右侧栏预览标签也直接 `<PreviewBody payload={payload} />`，从而「同一资源同一渲染」。
 */
import { usePreviewContent } from '@/components/preview/usePreviewContent'
import { PdfPreview } from '@/components/preview/PdfPreview'
import { DocxPreview } from '@/components/preview/DocxPreview'
import { ExcelPreview } from '@/components/preview/ExcelPreview'
import { MarkdownTextV2 } from '@/markdown/vendor/renderer'
import type { StandalonePayload } from '@/utils/standalonePreview'

export function PreviewBody({ payload }: { payload: StandalonePayload | null }) {
  const content = usePreviewContent(payload)
  const type = payload?.type
  const { code, url, bytes, loading, error } = content
  const showErr = !!error && !url && !bytes && !code

  const body = type === 'html' ? (
    <iframe
      className="shtml-frame"
      sandbox="allow-scripts allow-modals allow-forms allow-popups"
      srcDoc={code ?? ''}
      title="HTML 运行预览"
    />
  ) : showErr ? (
    <div className="rp-err">{error}</div>
  ) : type === 'markdown' ? (
    // Markdown 与主对话同一渲染器 + 同一套正文排版（content md markdown-prose）
    <div className="stand-md">
      {code != null
        ? <MarkdownTextV2 text={code} className="content md markdown-prose" />
        : <div className="rp-hint">加载中…</div>}
    </div>
  ) : type === 'text' ? (
    <pre className="stand-text">{code ?? ''}</pre>
  ) : loading && !url && !bytes ? (
    <div className="rp-hint">加载中…</div>
  ) : type === 'pdf' && url ? (
    <PdfPreview url={url} />
  ) : type === 'docx' ? (
    <DocxPreview bytes={bytes ?? null} error={error ?? null} />
  ) : type === 'xlsx' ? (
    <ExcelPreview bytes={bytes ?? null} error={error ?? null} />
  ) : type === 'image' && url ? (
    <img className="stand-img" src={url} alt={payload?.title || ''} draggable={false} />
  ) : type === 'video' && url ? (
    <video className="stand-media" controls src={url} />
  ) : type === 'audio' && url ? (
    <audio className="stand-audio" controls src={url} />
  ) : (
    <div className="rp-err">{error ?? '暂不支持预览该文件类型'}</div>
  )

  return <div className="stand-body" data-testid="preview-body">{body}</div>
}