import { useEffect, useState } from 'react'
import { BASE_URL } from '@/api/rest'
import { artifactRawUrl } from '@/api/artifacts'
import { mediaTypeOf } from '@/utils/localFileLink'
import type { StandalonePayload } from '@/utils/standalonePreview'

export interface PreviewContent {
  /** html 内联内容（type=html） */
  code?: string
  /** 可直接播放/展示的源 url（后端 / blob objectURL / dataURL / 项目 raw 端点） */
  url?: string
  /** 字节（docx/xlsx 解析阶段，fetch/读盘/decode 产物） */
  bytes?: Uint8Array | null
  loading: boolean
  error?: string | null
}

const backendUrl = (u: string) => (u.startsWith('http') ? u : `${BASE_URL}${u}`)

/** 知识库文档原始文件端点（`KnowledgeExtController:130` 的 GET /knowledge/{id}/download）。 */
export function kbDownloadUrl(knowledgeId: string): string {
  return `${BASE_URL}/knowledge/${knowledgeId}/download`
}

/** 项目文件 raw 端点（项目内 docx/xlsx/pdf/image/视频等二进制走此端点取字节/源）。 */
export function projectRawUrl(id: string, path: string): string {
  return `${BASE_URL}/projects/${id}/raw?path=${encodeURIComponent(path)}`
}

/** base64 字符串 → Uint8Array（docx/xlsx 附件解码用）。 */
function base64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64)
  const bytes = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
  return bytes
}

/**
 * 媒体 Blob 的 MIME：优先显式 mediaType，其次按文件名/路径扩展名推导。
 *
 * <p>项目 raw 端点恒返回 `application/octet-stream`（后端 FileController 行为），
 * `<img>/<video>/<audio>` 直接指向该端点时 MIME 不可靠；这里按 path 明确类型后再建 Blob URL。
 */
function mediaBlobType(explicit: string | null | undefined, name: string): string {
  return explicit || mediaTypeOf(name) || 'application/octet-stream'
}

/**
 * 独立预览内容 resolver · 统一「附件三态 + 项目端点」→ 独立窗可渲染的 code/url/bytes。
 *
 * <ul>
 *   <li>type=html → code 直传</li>
 *   <li>docx/xlsx → 解析字节（附件 path 读盘 / base64 decode / url fetch；项目走 raw 端点）</li>
 *   <li>pdf/image/video/audio → 可播放 url：附件按 path→Blob objectURL（带 revoke）/
 *       base64→dataURL / url→后端；项目 → 项目 raw 端点 url（pdf 组件内部 fetch）</li>
 *   <li>file / 无源 → error 文案</li>
 * </ul>
 * 全程 cancelled 守卫 + objectURL revoke（React.StrictMode dev 双执行安全）。
 */
export function usePreviewContent(payload: StandalonePayload | null): PreviewContent {
  const [code, setCode] = useState<string | undefined>(undefined)
  const [url, setUrl] = useState<string | undefined>(undefined)
  const [bytes, setBytes] = useState<Uint8Array | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let cancelled = false
    let objUrl: string | null = null
    setError(null)
    setLoading(false)
    setBytes(null)
    setUrl(undefined)
    if (!payload) { setCode(undefined); return }

    const item = payload.item
    const project = payload.project
    const artifact = payload.artifact
    const kb = payload.kb

    // 取消在途 fetch，并让旧请求晚到的结果不写入已卸载 / 已换源的状态。
    const ctrl = new AbortController()

    // 字节源：附件 path/base64/url、项目 raw 端点、或产物 raw 端点。
    // html / markdown / text 也复用这里取原始字节，再统一按 UTF-8 解码成文本。
    const readBytes = async (): Promise<Uint8Array> => {
      if (item) {
        if (item.path) {
          const { readFile } = await import('@tauri-apps/plugin-fs')
          return readFile(item.path)
        }
        if (item.base64) return base64ToBytes(item.base64)
        if (item.url) {
          const res = await fetch(backendUrl(item.url), { signal: ctrl.signal })
          if (!res.ok) throw new Error(`HTTP ${res.status}`)
          return new Uint8Array(await res.arrayBuffer())
        }
        throw new Error('附件内容不可用（缺少 url/path/base64 源）')
      }
      if (project) {
        const res = await fetch(projectRawUrl(project.id, project.path), { signal: ctrl.signal })
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        return new Uint8Array(await res.arrayBuffer())
      }
      if (artifact) {
        const res = await fetch(artifactRawUrl(artifact.sessionId, artifact.artifactId, artifact.version), { signal: ctrl.signal })
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        return new Uint8Array(await res.arrayBuffer())
      }
      if (kb) {
        // 知识库原始文件：后端 /knowledge/{id}/download
        const res = await fetch(kbDownloadUrl(kb.knowledgeId), { signal: ctrl.signal })
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        return new Uint8Array(await res.arrayBuffer())
      }
      throw new Error('缺少内容源')
    }

    const isByteKind = payload.type === 'docx' || payload.type === 'xlsx'
    /** markdown：取文本（与字节同源，仅解码不同） */
    const readText = async (): Promise<string> => new TextDecoder('utf-8').decode(await readBytes())
    setLoading(true)
    ;(async () => {
      try {
        if (payload.type === 'html' || payload.type === 'markdown' || payload.type === 'text') {
          // html 有内联 code 直接渲染；否则（附件/项目/产物 url 等）取真实文本再交给 srcDoc，
          // ⛔ 不能再让「带 url 的 html」渲染成空 iframe。
          if (payload.type === 'html' && payload.code != null) { setCode(payload.code); return }
          const text = await readText()
          if (!cancelled) setCode(text)
          return
        }
        if (item) {
          if (isByteKind) {
            const b = await readBytes()
            if (!cancelled) setBytes(b)
          } else {
            let u: string
            if (item.path) {
              const b = await readBytes()
              // 读盘可能在卸载/换源后才结算：cancelled 后**不得**再创建无人回收的 object URL。
              if (cancelled) return
              objUrl = URL.createObjectURL(new Blob([b.slice()], {
                type: mediaBlobType(item.mediaType, item.filename ?? item.path),
              }))
              u = objUrl
            } else if (item.base64) {
              u = `data:${mediaBlobType(item.mediaType, item.filename ?? '')};base64,${item.base64}`
            } else if (item.url) {
              u = backendUrl(item.url)
            } else {
              throw new Error('附件内容不可用（缺少 url/path/base64 源）')
            }
            if (!cancelled) setUrl(u)
          }
        } else if (project) {
          if (isByteKind) {
            const b = await readBytes()
            if (!cancelled) setBytes(b)
          } else if (payload.type === 'image' || payload.type === 'video' || payload.type === 'audio') {
            // 项目 raw 端点恒 octet-stream ⇒ 按 path 明确 MIME 建 Blob URL，再交给 <img>/<video>/<audio>。
            const b = await readBytes()
            if (cancelled) return
            objUrl = URL.createObjectURL(new Blob([b.slice()], {
              type: mediaTypeOf(project.path) ?? 'application/octet-stream',
            }))
            setUrl(objUrl)
          } else {
            // pdf 由 PdfPreview 自行 fetch raw 端点（pdf.js 按字节解析，不依赖 Content-Type）。
            if (!cancelled) setUrl(projectRawUrl(project.id, project.path))
          }
        } else if (kb) {
          // 知识库文档：pdf/image/video/audio 直接给下载端点 url；docx/xlsx 走 readBytes
          if (isByteKind) {
            const b = await readBytes()
            if (!cancelled) setBytes(b)
          } else {
            if (!cancelled) setUrl(kbDownloadUrl(kb.knowledgeId))
          }
        } else if (artifact) {
          // html 已在上面并入文本分支；这里只剩字节类型与可直接播放的 url。
          if (isByteKind) {
            const b = await readBytes()
            if (!cancelled) setBytes(b)
          } else {
            if (!cancelled) setUrl(artifactRawUrl(artifact.sessionId, artifact.artifactId, artifact.version))
          }
        } else {
          throw new Error('暂不支持预览该内容')
        }
      } catch (e) {
        if (!cancelled) setError(e instanceof Error ? e.message : String(e))
      } finally {
        if (!cancelled) setLoading(false)
      }
    })()
    return () => { cancelled = true; ctrl.abort(); if (objUrl) URL.revokeObjectURL(objUrl) }
  }, [payload])

  return { code, url, bytes, loading, error }
}
