import { useEffect, useMemo, useRef, useState } from 'react'
import { projectApi, type FileContent } from '@/api/projects'
import { ApiError } from '@/api/rest'
import { monaco, monacoLangOf, MONACO_COMMON_OPTS } from '@/utils/monaco'
import { previewKindOfPath, type StandalonePayload } from '@/utils/standalonePreview'
import { MarkdownTextV2 } from '@/markdown/vendor/renderer'
import { usePreviewContent } from '@/components/preview/usePreviewContent'
import { PdfPreview } from '@/components/preview/PdfPreview'
import { DocxPreview } from '@/components/preview/DocxPreview'
import { ExcelPreview } from '@/components/preview/ExcelPreview'

interface FileViewModalProps {
  /** 项目 id（读文件） */
  projectId: string
  /** 文件相对路径（与文件树 path 一致） */
  path: string
  close: () => void
  /**
   * 嵌入统一右栏（2026-12-07）时为 true：不渲染遮罩层，内容铺满右栏标签页。
   * 读取/编辑/保存/Markdown 三态/HTML 运行等能力保持不变。
   */
  embedded?: boolean
}

/**
 * 项目文件查看/编辑（Monaco · 默认只读 · 「编辑」切换写回 PUT /projects/{id}/file）。
 *
 * 2026-12-08 起**所有格式都进本组件**（统一右栏 `file:` 标签，不再按类型另开独立预览窗）：
 * - 文本/代码：Monaco 查看/编辑/保存；
 * - Markdown：预览/源码/编辑三态（默认渲染）；
 * - HTML：默认沙箱 iframe 预览（同 ArtifactDock 口径），另有源码/编辑；
 * - docx/xlsx/pdf/图片/音视频：走项目 raw 端点 + 既有渲染器内嵌，⛔ 不调用文本 file 接口。
 */
export function FileViewModal({ projectId, path, close, embedded = false }: FileViewModalProps) {
  const [data, setData] = useState<FileContent | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const [editing, setEditing] = useState(false)
  const [saving, setSaving] = useState(false)
  const editorRef = useRef<monaco.editor.IStandaloneCodeEditor | null>(null)
  const boxRef = useRef<HTMLDivElement>(null)
  const isHtml = /\.html?$/i.test(path)
  /** 二进制/富媒体类型（docx/xlsx/pdf/图片/音视频）；null = 文本/HTML 走原有 Monaco 通道。 */
  const binaryKind = previewKindOfPath(path)
  /**
   * [2026-11-02 用户实测「项目下面的 md 系列文档没有预览」] Markdown 三态。
   *
   * <p><b>WHY</b>：本组件原先把**所有**文本文件都丢进 Monaco（连只读态也是代码视图），
   * 而 md 在项目里是最常看的文档格式 —— 打开满屏 `#` / `**` 源码等于没有预览能力。
   * 产物侧（ArtifactPreviewModal）早已有「预览/源码/编辑」三态，这里对齐同一套交互：
   * 默认**预览**（渲染后的 Markdown），要改再切「编辑」，想看原文切「源码」。
   *
   * <p>[2026-12-08] HTML 复用同一三态（默认沙箱 iframe 预览）；非 md/html 文本不显示切换。
   */
  const isMarkdown = /\.(md|markdown|mdx)$/i.test(path)
  const hasPreview = isMarkdown || isHtml
  const [viewMode, setViewMode] = useState<'preview' | 'source' | 'edit'>('preview')
  /** 二进制文件的渲染内容（项目 raw 端点 / 字节），与独立预览同一条链路。 */
  const binaryPayload = useMemo<StandalonePayload | null>(
    () => (binaryKind
      ? { v: 1, type: binaryKind, title: path.split('/').pop() ?? path, project: { id: projectId, path } }
      : null),
    [binaryKind, projectId, path],
  )
  const binaryPreview = usePreviewContent(binaryPayload)
  /**
   * 当前目标键 + 已加载完成的键（2026-12-07 独立核验错写防护）。
   *
   * <p><b>WHY</b>：统一右栏里本组件会被文件标签复用。A 文件进入编辑后切到 B，
   * 若 B 仍在加载，`editorRef` 里还是 A 的内容，而 props 已是 B ⇒ 保存会把 A 写进 B。
   * 这里用「已加载键」证明 `data` 属于当前目标；`currentKeyRef` 在事件回调里读最新 props，
   * 异步写回/旧读取晚到时也用它对账，避免把 A 的结果贴到 B。
   */
  const currentKeyRef = useRef(`${projectId}\u0000${path}`)
  currentKeyRef.current = `${projectId}\u0000${path}`
  const loadedKeyRef = useRef<string | null>(null)

  // 读取文件：二进制走 raw 端点（usePreviewContent），⛔ 不能把二进制当文本调 file 接口
  useEffect(() => {
    let alive = true
    const key = `${projectId}\u0000${path}`
    // 换文件：先清空上一个文件的正文/编辑态，⛔ 不让旧 content 在加载期被当成新文件
    loadedKeyRef.current = null
    setData(null)
    setError(null)
    setLoading(!binaryKind)
    setEditing(false)
    setSaving(false)
    setViewMode('preview')
    if (binaryKind) return () => { alive = false }
    projectApi
      .file(projectId, path)
      .then((d) => { if (alive) { setData(d); loadedKeyRef.current = key; setLoading(false) } })
      .catch((e) => {
        if (alive) { setError(e instanceof ApiError ? e.userMessage() : String(e)); setLoading(false) }
      })
    return () => { alive = false }
  }, [projectId, path, binaryKind])

  // Monaco 生命周期：data 就绪后创建编辑器（默认只读查看）
  useEffect(() => {
    // [2026-11-02] Markdown **预览态不创建编辑器**（那正是「打开就是源码」的根因）。
    //   [2026-12-08] HTML 预览态同理（默认沙箱 iframe）；二进制文件不挂 Monaco。
    if (binaryKind) return
    if (hasPreview && viewMode === 'preview') return
    if (!boxRef.current || !data) return
    const ed = monaco.editor.create(boxRef.current, {
      value: data.content,
      language: monacoLangOf(path),
      // 初始只读态必须与真实编辑态一致：hasPreview 的 edit 态 / 非预览文本的 editing 态都可写。
      //（否则按钮显示「编辑中」但编辑器只读，用户改了却存不进去。）
      readOnly: hasPreview ? viewMode !== 'edit' : !editing,
      ...MONACO_COMMON_OPTS,
    })
    editorRef.current = ed
    return () => { ed.dispose(); editorRef.current = null }
    // viewMode 不能收窄成 `viewMode === 'preview'`：source→edit 该布尔值不变，会复用只读实例。
  }, [data, path, hasPreview, viewMode, editing, binaryKind])

  const toggleEdit = () => {
    const next = !editing
    setEditing(next)
    setError(null)
    editorRef.current?.updateOptions({ readOnly: !next })
  }

  const save = async () => {
    const key = currentKeyRef.current
    // 双层防护（2026-12-07）：加载中 / 无正文 / 已加载键与当前目标不一致 ⇒ 一律拒写。
    // 典型错写：A 编辑态切到 B（B 还在读），此时 editorRef 仍是 A 的内容 ⇒ 不能写 B。
    if (loading || saving || !data || loadedKeyRef.current !== key) return
    const ed = editorRef.current
    if (!ed) return
    const content = ed.getValue()
    setSaving(true)
    setError(null)
    try {
      await projectApi.write(projectId, path, content)
      // 写回期间用户可能已切走：只把结果应用到原目标，⛔ 不覆盖新文件状态。
      if (currentKeyRef.current !== key) return
      setData((prev) => (prev ? { ...prev, content } : prev))
      setEditing(false)
      editorRef.current?.updateOptions({ readOnly: true })
      // [2026-11-02] Markdown/HTML 保存后回预览（改完最想看到的是渲染结果，与产物侧同口径）
      if (hasPreview) setViewMode('preview')
    } catch (e) {
      if (currentKeyRef.current === key) {
        setError(e instanceof ApiError ? e.userMessage() : String(e))
      }
    } finally {
      if (currentKeyRef.current === key) setSaving(false)
    }
  }

  /**
   * Markdown/HTML 编辑态取消：丢弃 Monaco 里的改动，回到预览。
   *
   * <p>⚠️ 必须把编辑器内容**重置回 data.content**：`viewMode` 从 edit 切回 preview 时
   * Monaco 会被卸载（effect 提前 return），下次再进编辑会按 `data.content` 重建 ——
   * 若不重置，用户会看到自己「取消」掉的草稿又回来了。
   */
  const cancelEdit = () => {
    editorRef.current?.setValue(data?.content ?? '')
    setViewMode('preview')
    setError(null)
  }

  const fileName = path.split('/').pop() ?? path
  /** 二进制：usePreviewContent 的加载/错误口径；文本：本组件自己的读取状态。 */
  const busy = binaryKind
    ? (binaryPreview.loading || (!binaryPreview.url && !binaryPreview.bytes && !binaryPreview.error))
    : loading
  const failure = binaryKind ? binaryPreview.error : error
  const inEditMode = hasPreview ? viewMode === 'edit' : editing
  const binaryBody = binaryKind === 'pdf' && binaryPreview.url
    ? <PdfPreview url={binaryPreview.url} />
    : binaryKind === 'image' && binaryPreview.url
      ? <img className="file-view-img" src={binaryPreview.url} alt={fileName} draggable={false} />
      : binaryKind === 'video' && binaryPreview.url
        ? <video className="file-view-video" src={binaryPreview.url} controls />
        : binaryKind === 'audio' && binaryPreview.url
          ? <audio className="file-view-audio" src={binaryPreview.url} controls />
          : binaryKind === 'docx'
            ? <DocxPreview bytes={binaryPreview.bytes ?? null} error={binaryPreview.error ?? null} />
            : binaryKind === 'xlsx'
              ? <ExcelPreview bytes={binaryPreview.bytes ?? null} error={binaryPreview.error ?? null} />
              : <div className="file-view-empty">该类型暂不支持预览</div>

  const modal = (
      <div className={`file-view-modal${embedded ? ' embedded' : ''}`} onClick={(e) => e.stopPropagation()}>
        <div className="file-view-header">
          <div className="file-view-info">
            <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5" style={{ width: 14, height: 14 }}>
              <path d="M4 2H7L10 5V12H4V2Z" />
            </svg>
            <span className="file-view-name">{fileName}</span>
            <span className="file-view-path">{path}</span>
            {data && <span className="file-view-size">{data.size} B</span>}
            {inEditMode && <span className="file-view-edit-badge">编辑中</span>}
          </div>
          <div className="file-view-actions">
            {/* [2026-11-02] Markdown/HTML 三态：默认预览（渲染后 / 沙箱 iframe），可切源码 / 编辑 */}
            {hasPreview && data && viewMode !== 'edit' && (
              <div className="artifact-mode-switch" role="group" aria-label="查看模式">
                <button
                  className={`artifact-mode-btn${viewMode === 'preview' ? ' on' : ''}`}
                  onClick={() => setViewMode('preview')}
                  title="渲染预览"
                >预览</button>
                <button
                  className={`artifact-mode-btn${viewMode === 'source' ? ' on' : ''}`}
                  onClick={() => setViewMode('source')}
                  title={isMarkdown ? '查看 Markdown 原文' : '查看 HTML 源码'}
                >源码</button>
              </div>
            )}
            {/* 二进制没有编辑/保存能力（后端 PUT 只接受文本），只留关闭。 */}
            {!binaryKind && (hasPreview ? (
              viewMode === 'edit' ? (
                <>
                  <button className="diff-tbtn save" onClick={() => void save()} disabled={saving}>{saving ? '保存中…' : '保存'}</button>
                  <button
                    className="diff-tbtn"
                    onClick={cancelEdit}
                    disabled={saving}
                    title="放弃修改并回到预览"
                  >取消</button>
                </>
              ) : (
                <button className="diff-tbtn" onClick={() => setViewMode('edit')} title="编辑（保存写回项目）">编辑</button>
              )
            ) : (
              !editing ? (
                <button className="diff-tbtn" onClick={toggleEdit} title="切换编辑模式（保存写回项目）">编辑</button>
              ) : (
                <>
                  <button className="diff-tbtn save" onClick={() => void save()} disabled={saving}>{saving ? '保存中…' : '保存'}</button>
                  <button className="diff-tbtn" onClick={toggleEdit} disabled={saving}>取消</button>
                </>
              )
            ))}
          </div>
          <button className="diff-close" onClick={close}>
            <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5" style={{ width: 14, height: 14 }}>
              <path d="M3 3L11 11M11 3L3 11" />
            </svg>
          </button>
        </div>
        <div className={`file-view-body ${
          hasPreview && viewMode === 'preview'
            ? (isMarkdown ? 'md-preview-body' : 'html-preview-body')
            : binaryKind ? 'binary-preview-body' : 'monaco-body'
        }`}>
          {busy ? (
            <div className="file-view-empty">加载中…</div>
          ) : failure ? (
            <div className="file-view-empty" style={{ color: 'var(--error-dark)' }}>{failure}</div>
          ) : binaryKind ? (
            binaryBody
          ) : hasPreview && viewMode === 'preview' && isMarkdown ? (
            /* 默认态：渲染后的 Markdown（用户要「有预览」，不是满屏 # 和 **） */
            <MarkdownTextV2 text={data?.content ?? ''} className="content md file-view-md markdown-prose" />
          ) : hasPreview && viewMode === 'preview' ? (
            /* HTML 默认预览：沙箱 iframe（与 ArtifactDock 同口径；⛔ 不加 allow-same-origin） */
            <iframe
              className="file-view-frame"
              sandbox="allow-scripts allow-modals allow-forms allow-popups"
              srcDoc={data?.content ?? ''}
              title={`${fileName} · 预览`}
            />
          ) : (
            <div ref={boxRef} className="monaco-box" />
          )}
        </div>
      </div>
  )
  if (embedded) return modal
  return (
    <div className="diff-backdrop" onClick={close}>
      {modal}
    </div>
  )
}
