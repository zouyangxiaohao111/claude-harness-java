import { useEffect, useMemo, useRef, useState } from 'react'
import { artifactsApi, artifactRevisionOf, type ArtifactContent, type SessionArtifactDto } from '@/api/artifacts'
import { ApiError } from '@/api/rest'
import { MarkdownTextV2 } from '@/markdown/vendor/renderer'
import { monaco, monacoLangOf, MONACO_COMMON_OPTS } from '@/utils/monaco'
import { artifactKindOf, isTextArtifact } from '@/utils/artifactKind'
import { openArtifactRawInBrowser } from '@/utils/artifactOpen'
import { ArtifactKindIcon } from '@/components/right/ArtifactCards'
import { formatFileSize, compactNumber } from '@/utils/format'
import { usePreviewContent } from '@/components/preview/usePreviewContent'
import { PdfPreview } from '@/components/preview/PdfPreview'
import { DocxPreview } from '@/components/preview/DocxPreview'
import { ExcelPreview } from '@/components/preview/ExcelPreview'
import type { PreviewType, StandalonePayload } from '@/utils/standalonePreview'

/**
 * 产物独立侧栏（Artifact Dock）。
 *
 * <p><b>WHY 单独一个面板，不复用 RightPanel 抽屉</b>（用户 2026-11-02 裁定）：
 * 抽屉是「项目 / 产物 / 变更 / 来源 / 团队 / 运行 / 终端」七个 tab 的**导航器** —— 产物只是其中一格。
 * 而实时预览要的是「单个产物的沉浸查看」：点进来就该看到内容，不该先选 tab、再选 card。
 * 把两者混在一起，用户永远要确认「我现在看的是哪条栏」。故本面板只服务**产物自动打开**这一个场景，
 * 与抽屉并存：抽屉用于浏览全部会话资源，本面板用于跟进刚生成的产物。
 *
 * <p><b>与模态框的关系</b>：内容渲染与 {@code ArtifactViewModal}（html）/ {@code ArtifactPreviewModal}（文本）
 * 同一套口径（三态预览/源码/编辑、沙箱 iframe、Monaco 惰性挂载、保存写回归档副本），
 * 但容器是右侧列而非居中遮罩 —— 这样能边看产物边对话。右上角「全屏」按钮会回调 {@code onExpand}，
 * 由 App 打开原来的模态框（保留「看大表格」这个既有能力）。
 */
export interface ArtifactDockProps {
  sessionId: string
  /** 当前查看的产物（null = 面板收起） */
  artifact: SessionArtifactDto | null
  /** 同会话的其他产物（底部小列表供切换） */
  items: SessionArtifactDto[]
  /** 切换查看的产物 */
  onSelect: (a: SessionArtifactDto) => void
  /** 进来直接进编辑态（产物卡「编辑」按钮 · 仅文本类有意义） */
  initialEdit?: boolean
  /** 收起面板（回到完全隐藏态） */
  onClose: () => void
  /** 打开原来的居中模态框（「全屏」） */
  onExpand?: (a: SessionArtifactDto) => void
  /** 用户手动拖宽后回写（App 存 state，避免面板自己持有宽度） */
  width: number
  onWidthChange: (w: number) => void
  /**
   * 嵌入统一右栏（2026-12-07）时为 true：宽度交给外层面板，隐藏自带拖拽条。
   * 三态预览/保存/产物列表/全屏/浏览器/关闭等能力全部保留。
   */
  embedded?: boolean
  /**
   * 编辑缓冲变化上报（2026-12-07 草稿保护）：`content !== baseline` 即 dirty。
   * 单纯进入编辑态不上报 dirty；保存成功后 `data.content` 变新基线，自动回 clean。
   */
  onDraftChange?: (artifactId: string, content: string, baseline: string) => void
  /**
   * 重挂载时取 App 缓存的草稿（会话切走再回来）：仅当基线一致且确有修改时恢复。
   */
  getCachedDraft?: (artifactId: string) => { content: string; baseline: string } | null
  /**
   * 保存成功后回写列表元数据（2026-12-08）：后端 PUT 不推送，App 用真实返回值更新
   * `sessionArtifacts` 行的 sizeBytes/updatedAt，避免等 15 秒轮询才拿到新版本号。
   */
  onSaved?: (artifactId: string, meta: { sizeBytes: number; updatedAt: string }) => void
}

/**
 * 面板宽度上下限（下限保证 html 预览还有可用宽度）。
 *
 * <p>[2026-11-19 用户裁定] 原上限 860px 太窄：html 产物（仪表盘/长表格）在 860 下渲染不全，
 * 用户「只能扩大右边侧栏」却发现拖不动 ⇒ 上限放开到 1600px。面板是 grid 列（压缩中栏、
 * 不遮挡中栏），所以放宽只是让中栏更窄，不会盖住它。
 */
const MIN_W = 320
const MAX_W = 1600

/**
 * 保存返回的版本是否应临时压过列表行。
 *
 * <p>保存先于列表刷新落地：PUT 返回值是本地的真实新版本，而 props 里的列表行可能还没追上，
 * 此时用 savedMeta 抵消旧 revision，避免保存后立刻重取到旧内容。但列表一旦追上/更新，
 * 必须交回列表真实 metadata —— 否则一次保存会让该产物此后永远停在 savedMeta 版本，
 * 远端 V3 更新再也刷不出来（B1 blocker）。
 *
 * <p>相等时间戳也交给列表行：那里可能带着 size/localPath 的新变化，不能被旧 override 遮蔽。
 * 时间戳无效时：saved 无效 ⇒ 不用；列表无时间戳/无效而 saved 有效 ⇒ 临时信任 saved。
 */
function savedMetaSupersedes(
  artifact: Pick<SessionArtifactDto, 'id' | 'updatedAt'>,
  savedMeta: { id: string; updatedAt: string } | null,
): boolean {
  if (!savedMeta || savedMeta.id !== artifact.id) return false
  if (!artifact.updatedAt) return true
  const savedAt = Date.parse(savedMeta.updatedAt)
  if (!Number.isFinite(savedAt)) return false
  const realAt = Date.parse(artifact.updatedAt)
  if (!Number.isFinite(realAt)) return true
  return savedAt > realAt
}

export function ArtifactDock({
  sessionId, artifact, items, initialEdit = false, onSelect, onClose, onExpand, width, onWidthChange, embedded = false,
  onDraftChange, getCachedDraft, onSaved,
}: ArtifactDockProps) {
  const [data, setData] = useState<ArtifactContent | null>(null)
  /** 当前 data 属于哪个产物：切换产物时旧 data 不得参与 dirty/恢复判断。 */
  const [loadedId, setLoadedId] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const [mode, setMode] = useState<'preview' | 'source' | 'edit'>('preview')
  const [draft, setDraft] = useState('')
  const [saving, setSaving] = useState(false)
  /** 保存接口返回的真实版本，抵消 App 列表更新前的旧 revision（同值回写不重复重取）。 */
  const [savedMeta, setSavedMeta] = useState<{ id: string; sizeBytes: number; updatedAt: string } | null>(null)
  /** dirty 期间挂起刷新，取消/保存（dirty=false）后借此触发一次补取。 */
  const [reloadTick, setReloadTick] = useState(0)
  const editorRef = useRef<monaco.editor.IStandaloneCodeEditor | null>(null)
  const boxRef = useRef<HTMLDivElement>(null)
  const loadedIdRef = useRef<string | null>(null)
  const loadedSessionRef = useRef<string | null>(null)
  const loadedRevisionRef = useRef<string | null>(null)
  const pendingRevisionRef = useRef<string | null>(null)
  const prevInitialEditRef = useRef(false)
  const dirtyRef = useRef(false)

  const kind = artifact ? artifactKindOf(artifact) : 'file'
  const editable = !!artifact && isTextArtifact(artifact)
  const isHtml = kind === 'html'

  /** 同 id 更新时后端只变 updatedAt/sizeBytes（localPath 兜底）⇒ 作为内容版本。 */
  const revision = useMemo(() => {
    if (!artifact) return null
    const meta = savedMetaSupersedes(artifact, savedMeta) ? savedMeta : null
    return artifactRevisionOf(meta
      ? { ...artifact, updatedAt: meta.updatedAt, sizeBytes: meta.sizeBytes }
      : artifact)
  }, [artifact, savedMeta])

  // 列表行追上保存版本 ⇒ 清掉临时 override：
  // 之后版本判断只认列表真实 metadata，远端新版本不会再被旧 savedMeta 挡住。
  useEffect(() => {
    if (!artifact || !savedMeta) return
    if (savedMeta.id !== artifact.id) return
    const savedAt = Date.parse(savedMeta.updatedAt)
    const realAt = artifact.updatedAt ? Date.parse(artifact.updatedAt) : NaN
    if (Number.isFinite(savedAt) && Number.isFinite(realAt) && realAt >= savedAt) setSavedMeta(null)
  }, [artifact?.id, artifact?.updatedAt, savedMeta])
  /** 已加载基线（仅属于当前产物、非二进制）。 */
  const baseline = artifact && loadedId === artifact.id && data && !data.binary && data.content != null
    ? data.content
    : null
  /** 编辑缓冲与基线不同 = dirty：此时绝不覆盖用户正在改的内容。 */
  const isDirty = !!artifact && editable && baseline != null && draft !== baseline
  dirtyRef.current = isDirty

  // 换产物 or 同 id 版本变化 → 重取内容。
  // 同 id 版本刷新保留用户当前 mode（预览/源码/编辑），只有换产物才重置三态。
  useEffect(() => {
    if (!artifact || revision == null) return
    const sameArtifact = loadedIdRef.current === artifact.id && loadedSessionRef.current === sessionId
    const sameRevision = sameArtifact && loadedRevisionRef.current === revision
    if (sameRevision) {
      // 用户在已打开的同一产物上点「编辑」：只切 mode，不必重取内容。
      if (prevInitialEditRef.current !== initialEdit) {
        prevInitialEditRef.current = initialEdit
        setMode(initialEdit ? 'edit' : 'preview')
      }
      return
    }
    // dirty：不替换编辑缓冲/不清基线，只记录待刷新版本；取消/保存后再取最新。
    if (sameArtifact && dirtyRef.current) {
      pendingRevisionRef.current = revision
      return
    }

    let alive = true
    setLoading(true)
    setError(null)
    setData(null)
    setLoadedId(null)
    pendingRevisionRef.current = null
    prevInitialEditRef.current = initialEdit
    if (!sameArtifact) setMode(initialEdit ? 'edit' : 'preview')
    artifactsApi.content(sessionId, artifact.id, revision)
      .then((d) => {
        if (!alive) return
        const base = d.content ?? ''
        // 会话切走再回来：服务端基线没变才恢复缓存草稿，避免覆盖别处的新内容。
        const cached = getCachedDraft?.(artifact.id)
        if (cached && cached.baseline === base && cached.content !== base) {
          setDraft(cached.content)
          setMode('edit')
        } else {
          setDraft(base)
        }
        setData(d)
        setLoadedId(artifact.id)
        loadedIdRef.current = artifact.id
        loadedSessionRef.current = sessionId
        loadedRevisionRef.current = revision
        setLoading(false)
      })
      .catch((e) => {
        if (!alive) return
        setError(e instanceof ApiError ? e.userMessage() : String(e))
        setLoading(false)
      })
    return () => { alive = false }
    // initialEdit 也在依赖里：右栏已开着同一产物时点「编辑」，也要切进编辑态
  }, [sessionId, artifact?.id, revision, initialEdit, reloadTick, getCachedDraft])

  // dirty 期间挂起了新版本：用户取消/保存使 dirty=false 后补取一次最新内容。
  useEffect(() => {
    if (!artifact || isDirty) return
    const pending = pendingRevisionRef.current
    if (pending && pending !== loadedRevisionRef.current) setReloadTick((t) => t + 1)
  }, [artifact?.id, isDirty, revision])

  // 上报真实 dirty：缓冲 ≠ 已加载基线。只进入编辑态不改内容 ⇒ 不算 dirty；
  // 保存成功后 setData 把基线更新为缓冲内容 ⇒ 自动回 clean（缓存随之清空）。
  useEffect(() => {
    if (!artifact || !editable || !data || data.binary || data.content == null) return
    if (loadedId !== artifact.id) return
    const baseline = data.content
    onDraftChange?.(artifact.id, draft, baseline)
  }, [artifact?.id, editable, data, draft, loadedId, onDraftChange])

  // Monaco 只在源码/编辑态挂载（预览态用 iframe / Markdown，不需要编辑器实例）
  useEffect(() => {
    if (mode === 'preview') return
    if (!boxRef.current || !data || data.binary || data.content == null) return
    if (!artifact) return
    const ed = monaco.editor.create(boxRef.current, {
      value: data.content,
      language: monacoLangOf(artifact.title),
      readOnly: mode === 'source',
      ...MONACO_COMMON_OPTS,
    })
    editorRef.current = ed
    return () => { ed.dispose(); editorRef.current = null }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [data, mode === 'preview', artifact?.id])

  /**
   * 二进制/富媒体类型（pdf / docx / xlsx / 图片）→ 走既有渲染器。
   *
   * <p><b>WHY 必须接这一步</b>：{@link ArtifactContent} 的 content 对二进制恒为 null
   * （后端不下发 base64 避免打爆响应体）⇒ 面板只靠它只能显示「暂不支持」。
   * 既有渲染器（pdf.js / docx-preview / Univer）要的是**字节或 url**，统一由
   * {@code usePreviewContent} 从 artifacts/{id}/raw 端点取 —— 与独立预览窗同一条链路。
   */
  const richType: PreviewType | null = (() => {
    if (!artifact) return null
    switch (kind) {
      case 'pdf': return 'pdf'
      case 'docx': return 'docx'
      case 'xlsx': return 'xlsx'
      case 'img': return 'image'
      default: return null
    }
  })()
  const richPayload: StandalonePayload | null = useMemo(
    () => (artifact && richType
      ? {
          v: 1,
          type: richType,
          title: artifact.title,
          artifact: { sessionId, artifactId: artifact.id, version: revision ?? undefined },
        }
      : null),
    [artifact?.id, richType, sessionId, artifact?.title, revision],
  )
  const rich = usePreviewContent(richPayload)

  const save = async () => {
    if (!artifact) return
    const content = editorRef.current?.getValue() ?? draft
    setSaving(true)
    setError(null)
    try {
      const res = await artifactsApi.saveContent(sessionId, artifact.id, content)
      setData((prev) => (prev ? { ...prev, content } : prev))
      setMode('preview')
      // 保存成功即本地已是最新内容：清掉 dirty 期间的挂起版本，避免再重取一次。
      pendingRevisionRef.current = null
      if (res) {
        const meta = { sizeBytes: res.sizeBytes, updatedAt: res.updatedAt }
        setSavedMeta({ id: artifact.id, ...meta })
        // 先认保存返回的版本：App 列表行更新到同值前，effect 也不会把它当“新版本”。
        loadedRevisionRef.current = artifactRevisionOf({ ...artifact, ...meta })
        // 已消费的 initialEdit 与当前 prop 对齐：保存本身已回到预览，
        // effect 不能再把仍为 true 的 initialEdit 当成一次新的「进编辑」请求（B2）。
        prevInitialEditRef.current = initialEdit
        onSaved?.(artifact.id, meta)
      }
    } catch (e) {
      setError(e instanceof ApiError ? e.userMessage() : String(e))
    } finally {
      setSaving(false)
    }
  }

  const openInBrowser = async () => {
    if (!artifact) return
    const ok = await openArtifactRawInBrowser(sessionId, artifact.id)
    if (ok) return
    const path = artifact.localPath
    if (path) { try { await navigator.clipboard.writeText(path) } catch { /* 剪贴板被拒不影响提示 */ } }
    setError('产物原始地址暂不可用（服务端尚未上线该接口），路径已复制')
  }

  // ── 拖宽（左缘）──
  const startResize = (e: React.MouseEvent) => {
    e.preventDefault()
    const startX = e.clientX
    const startW = width
    const onMove = (ev: MouseEvent) => {
      // 面板在右侧 ⇒ 鼠标往左拖 = 变宽
      const next = Math.max(MIN_W, Math.min(MAX_W, startW - (ev.clientX - startX)))
      onWidthChange(next)
    }
    const onUp = () => {
      window.removeEventListener('mousemove', onMove)
      window.removeEventListener('mouseup', onUp)
      document.body.style.userSelect = ''
    }
    document.body.style.userSelect = 'none'
    window.addEventListener('mousemove', onMove)
    window.addEventListener('mouseup', onUp)
  }

  if (!artifact) return null

  const isText = editable && data != null && !data.binary && data.content != null
  const isMarkdown = data?.mime === 'text/markdown'

  return (
    <div className={`artifact-dock${embedded ? ' embedded' : ''}`} style={{ width: embedded ? '100%' : width }}>
      {!embedded && <div className="ad-resizer" onMouseDown={startResize} title="拖拽调整宽度" />}

      {/* 顶部：类型图标 + 文件名 + 全屏 / 浏览器 / 关闭(×)
          嵌入统一右栏时由外层标签栏承担标题/关闭/全屏动作，避免两套头。 */}
      {!embedded && (
      <div className="ad-head">
        <span className={`ad-ico k-${kind}`}><ArtifactKindIcon kind={kind} size={13} /></span>
        <span className="ad-name" title={artifact.localPath ?? artifact.title}>{artifact.title}</span>
        <div className="ad-acts">
          {onExpand && (
            <button type="button" className="ad-btn" onClick={() => onExpand(artifact)} title="全屏查看" aria-label="全屏查看">
              <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.6} strokeLinecap="round" strokeLinejoin="round">
                <path d="M6 2.5H2.5V6M10 2.5h3.5V6M6 13.5H2.5V10M10 13.5h3.5V10" />
              </svg>
            </button>
          )}
          {isHtml && (
            <button type="button" className="ad-btn" onClick={() => void openInBrowser()} title="在浏览器中打开" aria-label="在浏览器中打开">
              <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.6} strokeLinecap="round" strokeLinejoin="round">
                <path d="M6.5 9.5a2.2 2.2 0 0 0 3.1 0l2-2a2.2 2.2 0 0 0-3.1-3.1L7.6 5.3" />
                <path d="M9.5 6.5a2.2 2.2 0 0 0-3.1 0l-2 2a2.2 2.2 0 0 0 3.1 3.1l.9-.9" />
              </svg>
            </button>
          )}
          <button type="button" className="ad-btn" onClick={onClose} title="关闭产物面板" aria-label="关闭产物面板">
            {/* × 而不是 ‹：用户 2026-11-19「产物打开还得有个 x」—— 收起箭头不像关闭 */}
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.6} strokeLinecap="round" strokeLinejoin="round">
              <path d="M4 4l8 8M12 4l-8 8" />
            </svg>
          </button>
        </div>
      </div>
      )}
      {isText && (
        <div className="ad-modes" role="group" aria-label="查看模式">
          <button type="button" className={`ad-mode${mode === 'preview' ? ' on' : ''}`} onClick={() => setMode('preview')}>预览</button>
          <button type="button" className={`ad-mode${mode === 'source' ? ' on' : ''}`} onClick={() => setMode('source')}>源码</button>
          {editable && (
            <button type="button" className={`ad-mode${mode === 'edit' ? ' on' : ''}`} onClick={() => setMode('edit')}>编辑</button>
          )}
          {mode === 'edit' && (
            <span className="ad-save-group">
              <button type="button" className="ad-save" onClick={() => void save()} disabled={saving}>{saving ? '保存中…' : '保存'}</button>
              <button type="button" className="ad-cancel" onClick={() => { setDraft(data?.content ?? ''); setMode('preview') }} disabled={saving}>取消</button>
            </span>
          )}
        </div>
      )}

      {/* 内容区 */}
      <div className={`ad-stage${mode === 'preview' && isHtml ? ' is-html' : ''}`}>
        {loading && <div className="ad-state">正在读取产物内容…</div>}
        {!loading && error && <div className="ad-state ad-error">{error}</div>}
        {/* [2026-11-02] 二进制/富媒体：有渲染器就走渲染器（pdf.js / docx-preview / Univer / img） */}
        {!loading && !error && data?.binary && richType && (
          rich.loading && !rich.url && !rich.bytes ? <div className="ad-state">加载中…</div>
            : rich.error && !rich.url && !rich.bytes ? <div className="ad-state ad-error">{rich.error}</div>
            : richType === 'pdf' && rich.url ? <div className="ad-rich"><PdfPreview url={rich.url} /></div>
            : richType === 'image' && rich.url ? <div className="ad-rich"><img className="ad-img" src={rich.url} alt={artifact.title} draggable={false} /></div>
            : richType === 'docx' ? <div className="ad-rich"><DocxPreview bytes={rich.bytes ?? null} error={rich.error ?? null} /></div>
            : richType === 'xlsx' ? <div className="ad-rich"><ExcelPreview bytes={rich.bytes ?? null} error={rich.error ?? null} /></div>
            : <div className="ad-state">暂不支持预览</div>
        )}
        {!loading && !error && data?.binary && !richType && (
          <div className="ad-state">
            {kind === 'pptx' ? 'PPT 暂不支持内嵌预览' : '二进制产物无法在此预览'}
            {onExpand && <button type="button" className="ad-state-btn" onClick={() => onExpand(artifact)}>用系统应用打开</button>}
          </div>
        )}
        {!loading && !error && !data?.binary && data != null && (
          mode === 'edit' && isText ? (
            <textarea
              className="ad-editor"
              value={draft}
              onChange={(e) => setDraft(e.target.value)}
              spellCheck={false}
            />
          ) : mode === 'source' && isText ? (
            <div ref={boxRef} className="ad-monaco" />
          ) : mode === 'preview' && isHtml ? (
            <iframe
              className="ad-frame"
              sandbox="allow-scripts allow-modals allow-forms allow-popups"
              srcDoc={data.content ?? ''}
              title={`${artifact.title} · 预览`}
            />
          ) : isMarkdown ? (
            <MarkdownTextV2 text={data.content ?? ''} className="content md ad-md markdown-prose" />
          ) : isText ? (
            <pre className="ad-pre">{data.content}</pre>
          ) : (
            <div className="ad-state">
              {kind === 'pptx' ? 'PPT 暂不支持内嵌预览' : '该类型暂不支持内嵌预览'}
              {onExpand && <button type="button" className="ad-state-btn" onClick={() => onExpand(artifact)}>用系统应用打开</button>}
            </div>
          )
        )}
      </div>

      {/* 底部小列表：同会话全部产物（**有一个就显示一个**）。
          [2026-11-02 用户实测「底下的产物列表没了」] 原条件是 `items.length > 1` ——
          只产出一个文件时整个列表块不渲染，看起来像「这个面板没有产物列表」。
          列表的价值不只是切换，更是「本会话一共有几份产物」的总览 ⇒ 单个也要显示。 */}
      {items.length > 0 && (
        <div className="ad-list">
          {items.map((it) => {
            const k = artifactKindOf(it)
            return (
              <button
                key={it.id}
                type="button"
                className={`ad-item${it.id === artifact.id ? ' on' : ''}`}
                onClick={() => onSelect(it)}
                title={it.localPath ?? it.title}
              >
                <span className={`ad-ico sm k-${k}`}><ArtifactKindIcon kind={k} size={10} /></span>
                <span className="ad-item-name">{it.title}</span>
                {it.sizeBytes != null && <span className="ad-item-size">{compactNumber(it.sizeBytes)}</span>}
              </button>
            )
          })}
        </div>
      )}
      {/* 元信息行（大小 / 类型） */}
      {data && (
        <div className="ad-meta">
          {data.mime} · {formatFileSize(data.size)}
          {data.truncated ? ' · 已截断（仅前 512KB）' : ''}
        </div>
      )}
    </div>
  )
}
