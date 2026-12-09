import { memo, useEffect, useMemo, useState } from 'react'
import { createPortal } from 'react-dom'
import type { MouseEvent as ReactMouseEvent, ReactNode } from 'react'
import { isTauri } from '@tauri-apps/api/core'
import type { SettingsTab, Project, SessionFile, RightTab, RightPanelTabKey } from '@/types'
import { projectApi, type FileNode } from '@/api/projects'
import { classifyFileType, FILE_KIND_COLORS } from '@/utils/fileType'
import { FileTypeIcon } from './FileTypeIcon'
import { AttachFileIcon } from '@/components/center/AttachFileIcon'
import { workflowApi } from '@/api/workflows'
import { tasksApi, type BackgroundTaskDto } from '@/api/tasks'
import { subagentApi, type SubagentSummary } from '@/api/subagents'
import { ApiError } from '@/api/rest'
import type { SessionArtifacts, SessionArtifactDto } from '@/api/artifacts'
import type { Schedule, ScheduleKind, WorkflowRunDto } from '@/api/types'
import { useSchedules } from '@/hooks/useSchedules'
import { CollapsibleGroup, RUN_ROW_CAP, RunMoreButton, capRunRows } from './CollapsibleGroup'
import { ArtifactCards, ArtifactKindIcon } from './ArtifactCards'
import { groupArtifactsByTurn } from '@/utils/artifactGrouping'
import { AgentTranscriptView } from './AgentTranscriptView'
import { cronToHuman } from '@/components/modals/SchedulesPanel'
import { useSubagentStore, type SubagentIdentity } from '@/stores/subagentStore'
import { TeamPanel } from '@/components/right/TeamPanel'
import { TodoPanel } from '@/components/right/TodoPanel'
import { AsyncTasksPanel, killBackgroundTask, stopAllBackgroundTasks } from '@/components/right/AsyncTasksPanel'
import { RunTab } from '@/components/right/RunTab'
import { buildRunRows, isActiveRunStatus, type RunTaskFilter } from '@/components/right/runTaskModel'
import { useChatStore } from '@/stores/chatStore'
import { TerminalPanel } from '@/components/right/TerminalPanel'
import { BrowserTab } from '@/components/right/BrowserTab'
import { artifactKindOf, type ArtifactKind } from '@/utils/artifactKind'
import { formatFileSize } from '@/utils/format'
import { Icon } from '@/icons'
import type { Client } from '@stomp/stompjs'

/**
 * 抽屉形态新增的 tab：产物 / 来源 / 团队 / 运行 / 终端。
 *
 * <p>`@/types` 的 {@link RightTab} 目前只覆盖图标轨的三个 tab；本组件在内部按更宽的联合渲染抽屉，
 * 新增值通过 {@link RightPanelProps.setRightTab} 的窄类型出口收敛。
 */
type PanelTab = RightTab | 'artifacts' | 'sources' | 'team' | 'run' | 'terminal'

/** turnContext 缺省值 · 稳定引用（避免每次渲染造新 Map 击穿 memo）。 */
const EMPTY_TURN_CONTEXT = new Map<string, { question: string; createdAt: string | null }>()

/** 组头时间：今天 → 「今天 HH:mm」，今年 → 「M月D日」，更早 → 「YYYY-MM-DD」。 */
function formatGroupTime(iso: string | null): string {
  if (!iso) return ''
  const t = Date.parse(iso)
  if (Number.isNaN(t)) return ''
  const d = new Date(t)
  const now = new Date()
  const hm = `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
  if (d.toDateString() === now.toDateString()) return `今天 ${hm}`
  if (d.getFullYear() === now.getFullYear()) return `${d.getMonth() + 1}月${d.getDate()}日`
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

/** 产物面板空态（照设计稿「空态」Tab：说清产物从哪来 + 收什么不收什么）。 */
function ArtifactsEmpty() {
  return (
    <div className="art-empty">
      <div className="ae-ico">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={1.6}
          strokeLinecap="round" strokeLinejoin="round" width={24} height={24} aria-hidden="true">
          <path d="M6 2.8h7.4L19 8.4v12.8H6z" />
          <path d="M9 12.4h6M9 15.4h6M9 18.4h4" />
        </svg>
      </div>
      <div className="ae-title">还没有产物</div>
      <div className="ae-desc">
        对话里产出的报告、文档、设计稿、导出文件<br />
        会按<b>每一条提问</b>归类显示在这里。
      </div>
      <div className="ae-foot">
        产物只会收「交付物目录」与本轮改动的文档；<br />源码文件一律不进来。
      </div>
    </div>
  )
}

/**
 * 省略 `visibleTabs` 时渲染的 tab 集合（图标轨 / 编程助手 / Work 通用等常规场景）。
 */
const DEFAULT_TABS: PanelTab[] = ['files', 'tasks', 'projects']
/**
 * 统一右栏固定标签文案（2026-12-07）
 */
const KEY_TAB_LABEL: Partial<Record<RightPanelTabKey, string>> = {
  overview: '概览',
  projects: '项目',
  artifacts: '产物',
  files: '变更',
  sources: '来源',
  team: '团队',
  run: '运行',
  terminal: '终端',
  todo: '待办',
  browser: '浏览器',
  guide: '导航',
}

/** 概览最近产物的类型短标签（复用 artifactKindOf 的同一判定，不按标题猜）。 */
const ARTIFACT_KIND_LABEL: Record<ArtifactKind, string> = {
  html: 'HTML',
  docx: 'DOCX',
  pptx: 'PPTX',
  xlsx: 'XLSX',
  pdf: 'PDF',
  md: 'MD',
  img: 'IMG',
  file: '文件',
  dir: '目录',
}

/** 无可用扩展名时，按真实产物类型给原生字形一个稳定文件名（⛔ 不按标题猜类型）。 */
const ARTIFACT_ICON_FALLBACK_NAME: Partial<Record<ArtifactKind, string>> = {
  html: 'artifact.html',
  docx: 'artifact.docx',
  pptx: 'artifact.pptx',
  xlsx: 'artifact.xlsx',
  pdf: 'artifact.pdf',
  md: 'artifact.md',
  img: 'artifact.png',
}

/** 最近产物图标复用 `AttachFileIcon` 同一套分类：真实路径/标题有可识别后缀就用它。 */
function artifactIconName(a: SessionArtifactDto, kind: ArtifactKind): string {
  const real = (a.localPath || a.title || '').trim()
  if (real && classifyFileType(real) !== 'other') return real
  return ARTIFACT_ICON_FALLBACK_NAME[kind] ?? real
}

/** guide（右上角 +）新标签页里的面板入口 —— 三分区十入口，能力一个不少。 */
const GUIDE_TABS: { key: RightPanelTabKey; label: string; desc: string; group: 'browse' | 'work' | 'tools' }[] = [
  { key: 'overview', label: '概览', desc: '项目上下文与最近交付', group: 'browse' },
  { key: 'projects', label: '项目文件', desc: '浏览工作区目录与文件', group: 'browse' },
  { key: 'artifacts', label: '产物', desc: '本会话交付物与来源', group: 'browse' },
  { key: 'browser', label: '浏览器', desc: '在右栏内嵌网页', group: 'browse' },
  { key: 'run', label: '运行', desc: '子代理 / Workflow / 后台任务与定时', group: 'work' },
  { key: 'team', label: '团队', desc: '成员与协作关系', group: 'work' },
  { key: 'todo', label: '待办', desc: '本会话 Todo 清单与完成情况', group: 'work' },
  { key: 'terminal', label: '终端', desc: '会话终端，直接输入命令', group: 'tools' },
  { key: 'files', label: '变更', desc: '本会话改动文件与回滚', group: 'tools' },
  { key: 'sources', label: '来源', desc: '检索到的引用来源', group: 'tools' },
]

/** guide 分组行图标：统一 1.5 描边线稿，沿用右栏既有图标风格。 */
const GUIDE_ICONS: Partial<Record<RightPanelTabKey, ReactNode>> = {
  overview: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <rect x="1.8" y="1.8" width="4.2" height="4.2" rx="1" />
      <rect x="8" y="1.8" width="4.2" height="4.2" rx="1" />
      <rect x="1.8" y="8" width="4.2" height="4.2" rx="1" />
      <rect x="8" y="8" width="4.2" height="4.2" rx="1" />
    </svg>
  ),
  projects: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <rect x="2.4" y="3.2" width="11.2" height="9.6" rx="1.8" />
      <path d="M2.4 6.2h11.2" strokeLinecap="round" />
    </svg>
  ),
  artifacts: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <path d="M3 2.6h6.2L13 6.4V13a.8.8 0 0 1-.8.8H3.8a.8.8 0 0 1-.8-.8V3.4A.8.8 0 0 1 3.8 2.6Z" strokeLinejoin="round" />
      <path d="M9 2.8v3.8h3.8" strokeLinejoin="round" />
    </svg>
  ),
  browser: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <circle cx="8" cy="8" r="5.6" />
      <path d="M2.6 8h10.8M8 2.6c1.6 1.5 2.4 3.3 2.4 5.4S9.6 12 8 13.4C6.4 11.9 5.6 10.1 5.6 8S6.4 4.1 8 2.6Z" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  ),
  terminal: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <rect x="2.4" y="3" width="11.2" height="10" rx="1.8" />
      <path d="M5 6.6l2 1.7-2 1.7M8.6 10.2h2.6" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  ),
  files: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <path d="M3 4.2h10M3 8h10M3 11.8h7" strokeLinecap="round" />
      <circle cx="12.6" cy="11.8" r="1.5" />
    </svg>
  ),
  sources: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <path d="M6.4 9.6a2.4 2.4 0 0 0 3.4 0l2-2a2.4 2.4 0 0 0-3.4-3.4l-.9.9" strokeLinecap="round" />
      <path d="M9.6 6.4a2.4 2.4 0 0 0-3.4 0l-2 2a2.4 2.4 0 0 0 3.4 3.4l.9-.9" strokeLinecap="round" />
    </svg>
  ),
  team: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <circle cx="6" cy="6.2" r="2.1" />
      <path d="M2.8 12.6c.4-2 1.7-3.2 3.2-3.2s2.8 1.2 3.2 3.2M10.6 4.2a1.8 1.8 0 0 1 0 3.5M11.4 9.6c1 .4 1.7 1.5 1.9 3" strokeLinecap="round" />
    </svg>
  ),
  run: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <circle cx="8" cy="8" r="5.6" />
      <path d="M6.6 5.6l4 2.4-4 2.4z" strokeLinejoin="round" />
    </svg>
  ),
  todo: (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} aria-hidden="true">
      <rect x="2.6" y="2.6" width="10.8" height="10.8" rx="2.2" />
      <path d="M5.4 8.2l1.7 1.7 3.5-3.6" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  ),
}

/** 解析 `file:<projectId>:<path>` 标签键（项目 id 不含冒号；路径可含冒号）。 */
function parseFileTabKey(key: string): { projectId: string; path: string } | null {
  if (!key.startsWith('file:')) return null
  const rest = key.slice('file:'.length)
  const idx = rest.indexOf(':')
  if (idx <= 0) return null
  return { projectId: rest.slice(0, idx), path: rest.slice(idx + 1) }
}

const artifactIdOf = (key: string): string | null =>
  key.startsWith('artifact:') ? key.slice('artifact:'.length) : null

/** 稳定空身份 map（selector 兜底用 · 避免 `?? {}` 每次新对象触发 zustand 无限重渲染） */
const EMPTY_IDENTITY_MAP: Record<string, SubagentIdentity> = {}
/** 稳定空文件列表（文件 tab 零态 selector 兜底 · 避免新数组引用触发无限重渲染） */
const EMPTY_FILES: SessionFile[] = []

/** 子代理列表一页条数（用户 2026-10-21 二次裁定：默认 10 条，可「查看更多」） */
const SA_PAGE_SIZE = 10
/**
 * 历史子代理**拉取**上限（不是渲染上限）。
 * 排序（进行中优先 / 创建时间倒序）与筛选胶囊都需要足够样本；渲染仍按 {@link SA_PAGE_SIZE} 分页。
 */
const HISTORY_FETCH_LIMIT = 50

/** 列表筛选胶囊键（'incomplete' = 失败/已停止/未收尾/未知 的合集） */
type SaFilter = 'all' | 'running' | 'completed' | 'incomplete'
/** 单行结局（归一化：实时 done 与历史 completed 视为同一态） */
type SaKind = 'running' | 'completed' | 'failed' | 'stopped' | 'incomplete' | 'unknown'
/** 「运行」tab 分组键（每组独立控制「查看更多 / 收起」） */
type RunGroupKey = 'subagent' | 'workflow' | 'async' | 'schedule'

const SA_KIND_LABEL: Record<SaKind, string> = {
  running: '进行中',
  completed: '已完成',
  failed: '失败',
  stopped: '已停止',
  incomplete: '未收尾',
  unknown: '未知',
}

/** 统一行模型 · 实时（subagentStore）与历史（transcript 磁盘）混排的唯一形态 */
interface SaRow {
  key: string
  /** 主标题（历史用 description，实时用 name） */
  title: string
  /** 副标题（类型 / 当前工具） */
  meta: string
  kind: SaKind
  /** 创建时间（epoch millis · 缺失为 0，排到最后） */
  ts: number
  live?: SubagentIdentity
  hist?: SubagentSummary
}

/**
 * 实时 taskId（UUID）→ transcript 键 a+16hex。
 *
 * <p><b>WHY（承重）</b>：子代理 async 路径 taskId === agentId（UUID，
 * SubagentTool.executeAsync:3312-3313），而 transcript 文件名用 {@code unpackAgentId} 还原的
 * a+16hex（'a' + UUID mostSignificantBits 的 16 位 hex，AgentContext.unpackAgentId）。
 * 两个源键**不同源** ⇒ 不做归一，同一个子代理在「实时身份」与「历史 transcript」里各出一行，
 * 历史那行的状态又是磁盘末行推断（运行中/无收尾文本 ⇒「未收尾/未知」），与点进去看到的
 * 执行记录对不上（用户 2026-11-19：「点进去已经完成，上面还是未知/未完成」）。
 *
 * @param taskId 任务事件/后台任务的 id（UUID 串；非 UUID → null，不猜）
 * @return a+16hex（与后端同名算法同构）；非 UUID → null
 */
function transcriptKeyOf(taskId: string | null | undefined): string | null {
  if (!taskId) return null
  // mostSignificantBits = UUID 字符串去掉连字符后的**前 16 个** hex（8+4+4），不含第 4 段
  const m = /^([0-9a-fA-F]{8})-([0-9a-fA-F]{4})-([0-9a-fA-F]{4})-([0-9a-fA-F]{4})-[0-9a-fA-F]{12}$/
    .exec(taskId)
  return m ? `a${(m[1] + m[2] + m[3]).toLowerCase()}` : null
}

/** 结局归一：实时 status 与历史 status 不同源，统一成 SaKind */
function toSaKind(status: string | null | undefined): SaKind {
  switch (status) {
    case 'running': return 'running'
    case 'done':
    case 'completed': return 'completed'
    case 'failed': return 'failed'
    case 'stopped': return 'stopped'
    case 'incomplete': return 'incomplete'
    default: return 'unknown'
  }
}

/** 定时任务详情弹窗（点开列表项 → 完整配置/上次运行 · 复用 subagent-modal 弹窗样式） */
function ScheduleDetailModal({ schedule, onClose }: {
  schedule: Schedule
  onClose: () => void
}) {
  const kindLabel: Record<ScheduleKind, string> = { cron: 'Cron', once: '单次', interval: '间隔' }
  const schedText = schedule.kind === 'cron'
    ? (schedule.cron ? cronToHuman(schedule.cron) : '—')
    : schedule.kind === 'once'
      ? (schedule.runAt ?? '—')
      : schedule.intervalSeconds != null ? `每 ${schedule.intervalSeconds} 秒` : '—'
  const statusOk = schedule.lastRunStatus === 'ok' || schedule.lastRunStatus === 'success'
  return (
    <div className="overlay-backdrop" onClick={onClose}>
      <div className="subagent-modal" onClick={(e) => e.stopPropagation()}>
        <div className="sam-head">
          <span className="sam-title">
            {schedule.name}
            <span className="schedule-kind">{kindLabel[schedule.kind]}</span>
            {schedule.lastRunStatus && (
              <span className={`sd-status${statusOk ? ' ok' : schedule.lastRunStatus === 'error' ? ' err' : ''}`}>
                {statusOk ? '正常' : schedule.lastRunStatus === 'error' ? '异常' : schedule.lastRunStatus}
              </span>
            )}
          </span>
          <button type="button" className="sam-close" onClick={onClose} aria-label="关闭">
            <svg viewBox="0 0 12 12" fill="none" stroke="currentColor" strokeWidth="1.5"><path d="M3 3L9 9M9 3L3 9" /></svg>
          </button>
        </div>
        <div className="sam-list sd-list">
          <dl className="sd-rows">
            <div className="sd-row">
              <dt>调度方式</dt>
              <dd>{schedText}</dd>
            </div>
            {schedule.kind === 'cron' && schedule.cron && (
              <div className="sd-row">
                <dt>cron 表达式</dt>
                <dd className="mono">{schedule.cron}</dd>
              </div>
            )}
            <div className="sd-row">
              <dt>上次运行</dt>
              <dd>{schedule.lastRunAt ?? '从未运行'}</dd>
            </div>
            {schedule.description && (
              <div className="sd-row">
                <dt>描述</dt>
                <dd>{schedule.description}</dd>
              </div>
            )}
            {schedule.command && (
              <div className="sd-row">
                <dt>命令（prompt）</dt>
                <dd><pre className="tr-content">{schedule.command}</pre></dd>
              </div>
            )}
          </dl>
        </div>
      </div>
    </div>
  )
}

interface RightPanelProps {
  /** 当前激活会话 id（文件 tab 从 chatStore.changedFiles 取 · TeamPanel 拉 teamContext 用） */
  activeSessionId: string | null
  /** 会话绑定项目（「项目」tab · App 从 sessionProject 取 · 未绑定=空项目 → 未绑定零态） */
  mainProject: Project
  rightTab: PanelTab | RightPanelTabKey
  setRightTab: (t: RightTab) => void
  /** 改动文件行点击 → 打开真实 diff（App 拉 REST /files/diff 喂 DiffModal） */
  onOpenFileRow: (path: string) => void
  /** 项目文件树点击文件 → 打开真实内容查看（App 处理） */
  onOpenFile: (projectId: string, path: string) => void
  /** 「产物 / 来源」= 后端轮末异步抽取结果（省略 = 空态，抽到之前也是空） */
  artifacts?: SessionArtifacts
  /** 产物行点击 → 打开该产物（App 处理 · 按类型分发的统一打开函数） */
  onOpenArtifact?: (a: SessionArtifactDto) => void
  /** 产物卡「编辑」→ 打开可编辑预览（仅文本类产物有该入口 · App 处理） */
  onEditArtifact?: (a: SessionArtifactDto) => void
  /** 产物卡「在浏览器中打开」→ 系统浏览器打开 raw 端点（仅 html 产物有该入口 · App 处理） */
  onOpenArtifactInBrowser?: (a: SessionArtifactDto) => void
  /**
   * [产物按对话分组 2026-11-10] 轮次键 → 用户提问原文 / 时间（App 从消息列表算出）。
   *
   * <p>WHY 由 App 传：本组件只有 {@code artifacts}，拿不到消息表；而「这一轮问了什么」
   * 是分组卡头的唯一可读标识。省略 ⇒ 全部产物归到「历史产物」一组（不崩、不猜归属）。
   */
  turnContext?: Map<string, { question: string; createdAt: string | null }>
  /** 当前正在执行的轮次键（用于给该组打「当前」高亮 · 省略 = 无高亮） */
  currentTurnId?: string | null
  /** [Phase3] 文件树右键「引用到对话」→ 插入 @path 到输入框（App 处理 · 与 @ 补全同效） */
  onQuoteFile: (path: string) => void
  showToast: (msg: string, type?: 'success' | 'info') => void
  /** 打开设置指定 tab（定时任务「+」→ schedules tab） */
  openSettingsAt: (tab: SettingsTab) => void
  flashingProject: string | null
  /** 回滚本会话改动（App 二次确认 + 调 revert REST + 刷新列表） */
  onRollbackFile: (path: string) => void
  /** 收起右栏：图标轨最顶部（文件上方）的面板按钮 */
  onToggleCollapse?: () => void
  /** 折叠态（与左栏同一套做法：不卸载组件，只渲染窄条 + 展开按钮） */
  collapsed?: boolean
  /**
   * 只渲染这些 tab（省略 = DEFAULT_TABS）。
   *
   * <p>抽屉形态的 tab 集合由 App 显式指定（产物/来源/团队/运行/终端等）。
   */
  visibleTabs?: PanelTab[]
  /**
   * 抽屉形态（WORK / CODING 改版 · 2026-10-28）：横向 tabs + 右上角 ×，absolute 定位
   * `translateX` 开合，**不占三栏列宽**（语义见设计稿 `.right` / `.right-tabs`）。
   *
   * <p>与图标轨（`drawer=false`）互斥；关闭态组件仍挂载（只是滑出屏幕外），
   * 这样子代理/Workflow 轮询与抽屉内其它状态在开合之间保持一致。
   */
  drawer?: boolean
  /** 抽屉是否展开（`drawer=true` 时由 App 控制） */
  drawerOpen?: boolean
  /** 抽屉右上角 × / Esc 关闭（App 把 drawerOpen 置 false） */
  onDrawerClose?: () => void
  /**
   * 「终端」tab 复用的 STOMP 连接（App 的 useChatSocket clientRef）。
   * 省略 = 终端只显示历史与输入、不订阅实时输出（嵌入方/测试）。
   */
  socketClientRef?: { current: Client | null }

  /* ---- 统一右栏（drawer 形态 · 2026-12-07）---- */
  /** 当前打开的标签集合（省略 = 只显示当前标签） */
  tabs?: RightPanelTabKey[]
  /** 当前标签（优先于 rightTab；用于统一右栏） */
  activeTab?: RightPanelTabKey
  /** 打开/激活标签（guide、概览快捷入口、产物切换） */
  onOpenTab?: (t: RightPanelTabKey) => void
  /** 关闭标签（关闭最后一个非概览标签回概览） */
  onCloseTab?: (t: RightPanelTabKey) => void
  /** 当前产物（App 推送/点开时给出，避免产物列表刷新时序造成空窗） */
  activeArtifact?: SessionArtifactDto | null
  /** 产物标签是否直接进编辑态 */
  activeArtifactInitialEdit?: boolean
  /** 产物标签内部切换（底部产物列表） */
  onSelectArtifact?: (a: SessionArtifactDto) => void
  /**
   * 资源标签内容槽：由 App 渲染（App 侧已完成按类型分发与权限/回调接线）。
   * 这样 RightPanel 不需要静态引入 monaco 相关组件（保留测试环境可加载）。
   */
  artifactTab?: ReactNode
  fileTab?: ReactNode
  /** 预览资源标签内容槽（`preview:<token>`）：由 App 用公共 `PreviewBody` 渲染。 */
  previewTab?: ReactNode
  /** 资源标签标题覆盖（如 `preview:<token>` → 附件文件名）；缺省回退内置文案。 */
  tabTitles?: Partial<Record<RightPanelTabKey, string>>
}

const PlusIcon = ({ size = 12 }: { size?: number }) => (
  <svg viewBox="0 0 12 12" fill="none" stroke="currentColor" strokeWidth="1.5" style={{ width: size, height: size }}>
    <path d="M6 2.5V9.5M2.5 6H9.5" />
  </svg>
)

/**
 * 右栏顶栏唯一「扩大 / 还原」按钮图标（2026-12-08 用户确认 A 稿）。
 *
 * <p>16px、1.5 描边、圆端细线的对角双向箭头：扩大向外、还原向内。
 * <b>WHY 局部定义</b>：`icons.tsx` 的 {@code MaximizeDiagonal/RestoreDiagonal} 是实心三角，
 * 与 OS 窗口绿钮同一视觉语义；这里只替换右栏按钮，⛔ 不改公共图标以免波及 TitleBar/OS。
 */
function ExpandDiagonalIcon({ restore }: { restore: boolean }) {
  return (
    <svg
      viewBox="0 0 16 16"
      width={16}
      height={16}
      fill="none"
      stroke="currentColor"
      strokeWidth={1.5}
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {restore ? (
        <>
          <path d="M4.4 4.4 7.2 7.2" />
          <path d="M4.9 7.2h2.3V4.9" />
          <path d="M11.6 11.6 8.8 8.8" />
          <path d="M11.1 8.8H8.8v2.3" />
        </>
      ) : (
        <>
          <path d="M4.4 4.4 11.6 11.6" />
          <path d="M4.4 7.6V4.4h3.2" />
          <path d="M11.6 8.4v3.2H8.4" />
        </>
      )}
    </svg>
  )
}

// ---- Workflow 运行辅助 ----
/** status 小写值域 → 展示元数据（运行中 ● / 完成 ✅ / 失败 ✗ / 已停止 ⏹） */
const WORKFLOW_STATUS_META: Record<WorkflowRunDto['status'], { dot: string; label: string }> = {
  // 状态色统一 CSS 变量（--accent/--success/--error/--ink-faint）· 与全站主题一致，不硬编码 hex
  running: { dot: 'var(--accent)', label: '运行中' },
  completed: { dot: 'var(--success)', label: '完成' },
  failed: { dot: 'var(--error)', label: '失败' },
  killed: { dot: 'var(--ink-faint)', label: '已停止' },
}
const fmtTokens = (n: number) => (n >= 1000 ? `${(n / 1000).toFixed(1)}k` : String(n))
/** returnValue JSON 摘要（超长截断） */
const summarizeJson = (v: unknown) => {
  if (v == null) return ''
  const s = typeof v === 'string' ? v : JSON.stringify(v)
  return s && s.length > 60 ? `${s.slice(0, 60)}…` : (s ?? '')
}
/** 运行时长：运行中用 now，终态用 updatedAt（均为后端既有字段） */
const fmtRunDuration = (r: WorkflowRunDto) => {
  const ms = Math.max(0, (r.status === 'running' ? Date.now() : r.updatedAt) - r.startedAt)
  if (ms < 1000) return `${ms}ms`
  if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`
  const s = Math.floor(ms / 1000)
  return `${Math.floor(s / 60)}m ${s % 60}s`
}
/** 结果归一：returnValue 自带布尔 ok 就用它，否则回落状态文案（不编造字段） */
const runResultLabel = (r: WorkflowRunDto) => {
  const v = r.returnValue
  if (v && typeof v === 'object' && 'ok' in v && typeof (v as { ok?: unknown }).ok === 'boolean') {
    return `ok:${(v as { ok: boolean }).ok}`
  }
  return WORKFLOW_STATUS_META[r.status].label
}

/** 文件树右键菜单状态（fixed 定位，左键文件打开、右键菜单）
 *
 * <p>`node` 为 null = 在**空白区域**右键（不是某个文件/目录行）⇒ 菜单只保留
 * 「新建文件…／新建文件夹…／刷新」三项（其余项都要求一个具体目标，空白处语义不成立）；
 * 新建落在**项目根**。 */
type FileMenuState = { x: number; y: number; node: FileNode | null }
type FileOpDialogState =
  // node=null = 空白区域右键「新建…」⇒ 建在**项目根**
  | { kind: 'newFile' | 'newDir'; node: FileNode | null; title: string }
  | { kind: 'rename'; node: FileNode; title: string }

/** 文件树单节点 · IDE 风格：目录可展开/折叠，文件点击查看 */
function FileTreeNode({
  node,
  depth,
  expandedDirs,
  onToggle,
  onOpen,
  onQuote,
  onMenu,
}: {
  node: FileNode
  depth: number
  expandedDirs: Set<string>
  onToggle: (path: string) => void
  onOpen: (path: string) => void
  onQuote: (path: string) => void
  onMenu: (e: ReactMouseEvent, node: FileNode) => void
}) {
  const isDir = node.type === 'dir'
  const kind = isDir ? 'folder' : classifyFileType(node.name)
  const iconColor = FILE_KIND_COLORS[kind]
  const expanded = isDir ? expandedDirs.has(node.path) : false
  const paddingLeft = 8 + depth * 14
  return (
    <>
      <div
        className={`file-tree-node ${isDir ? 'dir' : 'file'}`}
        style={{ paddingLeft }}
        onClick={() => (isDir ? onToggle(node.path) : onOpen(node.path))}
        onContextMenu={(e) => {
          e.preventDefault()
          e.stopPropagation()
          onMenu(e, node)
        }}
        title={isDir ? `${node.path} · 右键菜单` : `${node.path} · 左键查看 · 右键菜单`}
      >
        {isDir ? (
          <span className={`chev ${expanded ? 'open' : ''}`}>
            <svg viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.5" style={{ width: 8, height: 8 }}>
              <path d="M3 4L5 6.5L7 4" />
            </svg>
          </span>
        ) : (
          <span className="dot"></span>
        )}
        <span className={`icon ${isDir ? 'dir' : 'file'}`} style={{ color: iconColor }}>
          <FileTypeIcon kind={kind} size={12} open={isDir && expanded} />
        </span>
        <span className="name">{node.name}</span>
      </div>
      {isDir && expanded && node.children && (
        <div className="file-tree-children">
          {node.children.map((c) => (
            <FileTreeNode
              key={c.path}
              node={c}
              depth={depth + 1}
              expandedDirs={expandedDirs}
              onToggle={onToggle}
              onOpen={onOpen}
              onQuote={onQuote}
              onMenu={onMenu}
            />
          ))}
        </div>
      )}
    </>
  )
}

/** 项目文件树 · IDE 项目结构（目录在前文件在后 · 点击文件查看 diff） */
function ProjectFileTree({
  nodes,
  expandedDirs,
  onToggle,
  onOpen,
  onQuote,
  onMenu,
}: {
  nodes: FileNode[]
  expandedDirs: Set<string>
  onToggle: (path: string) => void
  onOpen: (path: string) => void
  onQuote: (path: string) => void
  onMenu: (e: ReactMouseEvent, node: FileNode) => void
}) {
  if (nodes.length === 0) {
    return <div className="right-empty">该项目暂无文件（非 git 仓库？）</div>
  }
  return (
    <div className="file-tree">
      {nodes.map((n) => (
        <FileTreeNode key={n.path} node={n} depth={0} expandedDirs={expandedDirs} onToggle={onToggle} onOpen={onOpen} onQuote={onQuote} onMenu={onMenu} />
      ))}
    </div>
  )
}

/** 文件树右键菜单（复用 project-context-menu 样式）
 *
 * <p>用 {@code createPortal} 挂到 body：抽屉祖先 `.right.right-drawer` 带 `backdrop-filter`，
 * 它会成为后代 `position: fixed` 的**包含块** ⇒ 菜单按 clientX/clientY 定位会再多叠加一次
 * 抽屉左边界（实测 left:1569 被渲染到 x=3106，跑出视口看不见）。挂到 body 后 fixed 才真正
 * 以视口为基准。 */
function FileTreeContextMenu({ menu, onAction }: {
  menu: FileMenuState
  onAction: (action: 'newFile' | 'newDir' | 'reveal' | 'quote' | 'copy' | 'refresh' | 'rename' | 'delete') => void
}) {
  // 空白区域右键（node === null）：只留「新建文件…／新建文件夹…／刷新」——
  // 其余项（资源管理器/添加到对话/复制路径/重命名/删除）都要求一个具体目标，空白处无目标可言。
  const onBlank = menu.node === null
  return createPortal(
    <div
      className="project-context-menu file-tree-menu"
      style={{ left: menu.x, top: menu.y }}
      onMouseDown={(e) => e.stopPropagation()}
      onContextMenu={(e) => e.preventDefault()}
    >
      <div className="ctx-menu-item" onClick={() => onAction('newFile')}>新建文件…</div>
      <div className="ctx-menu-item" onClick={() => onAction('newDir')}>新建文件夹…</div>
      {onBlank ? (
        <>
          <div className="ctx-menu-divider"></div>
          <div className="ctx-menu-item" onClick={() => onAction('refresh')}>刷新</div>
        </>
      ) : (
        <>
          <div className="ctx-menu-item" onClick={() => onAction('reveal')}>在文件资源管理器中显示</div>
          <div className="ctx-menu-divider"></div>
          <div className="ctx-menu-item" onClick={() => onAction('quote')}>添加到对话</div>
          <div className="ctx-menu-divider"></div>
          <div className="ctx-menu-item" onClick={() => onAction('copy')}>复制路径</div>
          <div className="ctx-menu-item" onClick={() => onAction('refresh')}>刷新</div>
          <div className="ctx-menu-item" onClick={() => onAction('rename')}>重命名</div>
          <div className="ctx-menu-item danger" onClick={() => onAction('delete')}>删除</div>
        </>
      )}
    </div>,
    document.body,
  )
}

/** 新建/重命名单行输入弹窗（不用 window.prompt：Tauri WebView 支持不稳定） */
function FileOpDialog({ state, onCancel, onConfirm }: {
  state: FileOpDialogState
  onCancel: () => void
  onConfirm: (value: string) => void
}) {
  const [value, setValue] = useState(state.kind === 'rename' ? state.node.name : '')
  useEffect(() => {
    setValue(state.kind === 'rename' ? state.node.name : '')
  }, [state])
  // 新建基准目录：目录节点 → 该目录；文件节点 → 其父目录；null（空白区域）→ 项目根
  const baseDirOf = (n: FileNode | null) =>
    !n ? '项目根' : (n.type === 'dir' ? n.path : (n.path.split('/').slice(0, -1).join('/') || '项目根'))
  return (
    <div className="overlay-backdrop" onClick={onCancel}>
      <div className="file-op-dialog" onClick={(e) => e.stopPropagation()}>
        <div className="file-op-title">{state.title}</div>
        <div className="file-op-hint">
          {state.kind === 'rename' ? `重命名 ${state.node.path}` : `位置：${baseDirOf(state.node)}/`}
        </div>
        <input
          className="settings-input"
          autoFocus
          value={value}
          onChange={(e) => setValue(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') onConfirm(value)
            if (e.key === 'Escape') onCancel()
          }}
          placeholder={state.kind === 'rename' ? '新名称' : (state.kind === 'newDir' ? '文件夹名' : '文件名')}
        />
        <div className="file-op-actions">
          <button className="file-op-btn" onClick={onCancel}>取消</button>
          <button className="file-op-btn primary" onClick={() => onConfirm(value)}>确定</button>
        </div>
      </div>
    </div>
  )
}
const FolderSvg = () => (
  <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5">
    <path d="M2 4.5C2 3.5 2.5 3 3.5 3H5L6 4.5H10.5C11.5 4.5 12 5 12 6V10C12 11 11.5 11.5 10.5 11.5H3.5C2.5 11.5 2 11 2 10V4.5Z" />
  </svg>
)
const FileSvg = () => (
  <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5">
    <path d="M2 2H8L12 6V12H2Z" />
    <path d="M8 2V6H12" />
  </svg>
)
const NewFileSvg = () => (
  <svg viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5">
    <circle cx="7" cy="7" r="5" />
    <path d="M7 4V10M4 7H10" />
  </svg>
)

/** 运行 tab 子代理图标（线性人形 · 底色/描色由 .sub-icon.<kind> 决定） */
const SUBAGENT_ICON_SVG = (
  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
    <circle cx="12" cy="8" r="3.2" />
    <path d="M5 20c.9-3.2 3.6-5 7-5s6.1 1.8 7 5" />
  </svg>
)

/** 抽屉空态图标（线性 SVG · 与项目图标同一 stroke 风格） */
const EMPTY_ICON_SVG: Record<'file' | 'link' | 'team', ReactNode> = {
  file: (
    <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round">
      <path d="M5.2 2.8h6.1L15 6.5v10.7H5.2z" />
      <path d="M11.1 2.9v3.7h3.8" />
    </svg>
  ),
  link: (
    <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round">
      <path d="M8.4 11.6l3.2-3.2" />
      <path d="M9.3 6.6l1.3-1.3a3 3 0 0 1 4.2 4.2l-1.3 1.3" />
      <path d="M10.7 13.4l-1.3 1.3a3 3 0 0 1-4.2-4.2l1.3-1.3" />
    </svg>
  ),
  team: (
    <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round">
      <circle cx="7.4" cy="7" r="2.5" />
      <path d="M2.9 15.4c.5-2.6 2.1-4 4.5-4s4 1.4 4.5 4" />
      <path d="M12.6 5.2a2.4 2.4 0 0 1 0 4.6" />
      <path d="M14 11.6c1.7.3 2.8 1.6 3.2 3.8" />
    </svg>
  ),
}

/** 来源行副标题：从 url 取域名（解析失败回落原串） */
function hostOf(url: string | null): string {
  if (!url) return ''
  try { return new URL(url).hostname } catch { return url }
}

/** 抽屉空态：图标 + 标题 + 说明（可选动作）· 用户 2026-10-28 裁定不要虚线框 */
function DrawerEmpty({ icon, title, desc, action }: {
  icon: 'file' | 'link' | 'team'
  title: string
  desc: string
  action?: ReactNode
}) {
  return (
    <div className="right-empty-rich">
      <span className="re-icon" aria-hidden="true">{EMPTY_ICON_SVG[icon]}</span>
      <div className="re-title">{title}</div>
      <div className="re-desc">{desc}</div>
      {action}
    </div>
  )
}

export const RightPanel = memo(function RightPanel({
  activeSessionId,
  mainProject,
  rightTab,
  setRightTab,
  onOpenFileRow,
  onOpenFile,
  artifacts,
  onOpenArtifact,
  onEditArtifact,
  onOpenArtifactInBrowser,
  turnContext,
  currentTurnId,
  onQuoteFile,
  showToast,
  openSettingsAt,
  flashingProject,
  onRollbackFile,
  onToggleCollapse,
  collapsed = false,
  visibleTabs,
  drawer = false,
  drawerOpen = false,
  onDrawerClose,
  socketClientRef,
  tabs: openTabs,
  activeTab,
  onOpenTab,
  onCloseTab,
  activeArtifact,
  artifactTab,
  fileTab,
  previewTab,
  tabTitles,
}: RightPanelProps) {
  // [2026-10-21] 折叠态：参照左栏（SessionList 的 collapsed 分支）——只渲染窄条 + 展开按钮
  if (collapsed) {
    return (
      <div
        className="right right-rail-collapsed"
        /* 内联兜底：折叠窄条的宽度/方向/背景不依赖样式表（历史上 `.right` 被改成 row-reverse、
           且 `.app.right-collapsed .right` 有 display:none / flex 两条互相覆盖的规则） */
        /* 用户裁定：折叠后**不展示右侧面板**，只在原位置留一个裸按钮（无背景条、无边框） */
        style={{
          display: 'flex',
          flexDirection: 'column',
          alignItems: 'center',
          justifyContent: 'flex-start',
          paddingTop: 12,
          background: 'transparent',
          border: 'none',
          boxShadow: 'none',
          overflow: 'visible',
        }}
      >
        <button
          className="rail-collapse-btn"
          onClick={onToggleCollapse}
          title="展开上下文面板"
          aria-label="展开上下文面板"
        >
          <svg viewBox="0 0 16 14" fill="none" width="15" height="14">
            <rect x="1.1" y="1.1" width="13.8" height="11.8" rx="2.6" stroke="currentColor" strokeWidth="1.35" />
            <line x1="10" y1="1.4" x2="10" y2="12.6" stroke="currentColor" strokeWidth="1.35" strokeLinecap="round" />
          </svg>
        </button>
      </div>
    )
  }

  // 「文件」tab 数据 = 本会话 agent 改动文件（chatStore.changedFiles · files.changed 事件/GET /files 写入 · 无=[]零态）
  const files = useChatStore((s) => s.changedFiles[activeSessionId ?? ''] ?? EMPTY_FILES)
  // 任务 tab 数据：定时任务（真实后端）+ 子代理身份（/topic/tasks 事件登记）
  // [cwd3] 传本面板的 activeSessionId：定时任务创建必须带会话锚（见 useSchedules javadoc）。
  const schedules = useSchedules(activeSessionId)
  /** 右栏对话视图（F2）：点子代理/成员 → 内容区切换成该 agent 的执行记录。
   *  [cross-session] 必须带 sessionId：切换会话后旧 viewing 不得继续用新会话 ID 请求
   *  transcript（否则 404 并按运行态重试 20 次）。 */
  const [viewing, setViewing] = useState<{ sessionId: string; agentId: string; name: string; subtitle?: string; active: boolean;
    /** 点击行的真实结局 · 详情 badge 不再把「未知/未收尾」二值化成「已完成」 */
    kind?: SaKind } | null>(null)
  /** 历史子代理（磁盘 transcript 目录 · 切会话重拉）：补上「重启后 /tasks 里没有」的那部分 */
  const [historySubs, setHistorySubs] = useState<SubagentSummary[]>([])
  /**
   * 「运行」tab 的筛选/查看更多（提升到面板持有）。
   *
   * <p>WHY 不在 RunTab 内部：点「查看对话」时内容区三目替换成 AgentTranscriptView，
   * RunTab 被卸载，内部 `useState('running')` 会把用户选的「全部」重置；提升后返回仍保留。
   * 切会话由下方既有复位 effect 一并重置，不跨会话污染。
   */
  const [runFilter, setRunFilter] = useState<RunTaskFilter>('running')
  const [runShowAllEnded, setRunShowAllEnded] = useState(false)
  /** 统一 RunTab 的异步数据（由 headless AsyncTasksPanel 2s 轮询后上报，仅此一份） */
  const [runAsyncTasks, setRunAsyncTasks] = useState<BackgroundTaskDto[]>([])
  /** RunTab「查看详情」→ headless AsyncTasksPanel 打开原详情弹窗 */
  const [runAsyncDetailId, setRunAsyncDetailId] = useState<string | null>(null)
  /** 停止后让 headless 面板立即重拉（保持原异步面板语义） */
  const [runAsyncReload, setRunAsyncReload] = useState(0)
  /**
   * 子代理列表渲染分页（默认 5 条 · 用户 2026-10-21 两次强调「默认 5 条可下一页」）。
   *
   * <p>拉取与渲染分离：一次拉 {@link HISTORY_FETCH_LIMIT} 条（排序/过滤要有足够样本），
   * 渲染只出前 {@code visibleLimit} 条 —— 否则列表会把整段历史一次性铺开。
   */
  const [visibleLimit, setVisibleLimit] = useState(SA_PAGE_SIZE)
  /** 子代理列表筛选胶囊：全部 / 进行中 / 已完成 / 未完成（失败+停止+未收尾+未知） */
  const [saListFilter, setSaListFilter] = useState<SaFilter>('all')
  /** 「运行」tab 各分组是否展开全部（按组独立 · 每组默认只出 5 条 · 进行中不限 · 用户 2026-10-28 裁定） */
  const [runShowAllByGroup, setRunShowAllByGroup] = useState<Record<string, boolean>>({})
  const runShowAll = (key: RunGroupKey) => !!runShowAllByGroup[key]
  const toggleRunShowAll = (key: RunGroupKey) =>
    setRunShowAllByGroup((v) => ({ ...v, [key]: !v[key] }))
  /** ⤢ 扩大：右栏向左覆盖中间对话区（用户 2026-10-21：不要弹窗） */
  const [expandedView, setExpandedView] = useState(false)
  /** 统一右栏全屏（2026-12-07）：对角三角形切换，不是四角方框 */
  const [panelFullscreen, setPanelFullscreen] = useState(false)
  /** 新标签页（右上角 +）里的本地搜索词（只筛选入口，不请求任何数据）。 */
  const [guideQuery, setGuideQuery] = useState('')
  /** 关闭右栏：同时复位 panelFullscreen，避免下次打开仍停留在全屏（旧状态残留）。 */
  const closeDrawer = () => { setPanelFullscreen(false); onDrawerClose?.() }
  // [cross-session] 切换会话 → 退出子代理详情（连同全屏态），避免用新会话 ID 请求旧 agent 的
  //   transcript（后端按 sessionDir 定位，必 404 且按运行态重试 20 次）。
  useEffect(() => {
    setViewing(null)
    setExpandedView(false)
    setPanelFullscreen(false)
    setGuideQuery('')
    setRunAsyncTasks([])
    setRunAsyncDetailId(null)
    // 「运行」筛选/查看更多也是会话内状态：切会话回默认，且不把旧会话的收起/展开带过来。
    setRunFilter('running')
    setRunShowAllEnded(false)
  }, [activeSessionId])  /** 抽屉宽度（可拖拽左缘调整；持久化 localStorage） */
  const [drawerW, setDrawerW] = useState<number>(() => {
    const saved = typeof localStorage !== 'undefined' ? Number(localStorage.getItem('nexusai-right-drawer-w')) : 0
    return Number.isFinite(saved) && saved >= 320 ? saved : 368
  })
  useEffect(() => {
    const appEl = document.querySelector('.app') as HTMLElement | null
    appEl?.style.setProperty('--right-drawer-w', `${drawerW}px`)
    try { localStorage.setItem('nexusai-right-drawer-w', String(drawerW)) } catch { /* ignore */ }
  }, [drawerW])
  // 窗口缩小 / 重新打开右栏时把已存宽度夹回「中栏下限」以内（只缩不放）。
  // 否则 localStorage 里的旧宽值会让右栏把中栏挤没（用户 2026-11-20 实测同类问题）。
  useEffect(() => {
    const fit = () => {
      const appEl = document.querySelector('.app') as HTMLElement | null
      const cs = appEl ? getComputedStyle(appEl) : null
      const contentMin = Number.parseFloat(cs?.getPropertyValue('--content-min') ?? '')
        || (appEl?.classList.contains('right-drawer-open') ? 320 : 575)
      const leftW = appEl?.classList.contains('left-collapsed')
        ? 0
        : (Number.parseFloat(cs?.getPropertyValue('--left-w') ?? '') || 280)
      const maxByCenter = Math.max(320, Math.round(window.innerWidth - leftW - contentMin - 64))
      const maxW = Math.min(Math.max(420, Math.round(window.innerWidth * 0.7)), maxByCenter)
      setDrawerW((w) => Math.max(320, Math.min(w, maxW)))
    }
    fit()
    window.addEventListener('resize', fit)
    return () => window.removeEventListener('resize', fit)
  }, [drawerOpen])
  const startDrawerResize = (e: ReactMouseEvent) => {
    e.preventDefault()
    const startX = e.clientX
    const startW = drawerW
    const appEl = document.querySelector('.app') as HTMLElement | null
    // [2026-11-13 用户裁定] 中间内容列被压到下限后，右栏就**不能再继续拖宽**：
    //   主区可用宽 = 窗口 - 左栏 - 右栏；内容列最小 = `--content-min`（非全屏 550 / 全屏 787），
    //   宽度公式还留了左右各 32px 边距（calc(100% - 64px)），所以右栏上限 = 窗口 - 左栏 - 下限 - 64。
    const cs = appEl ? getComputedStyle(appEl) : null
    const contentMin = Number.parseFloat(cs?.getPropertyValue('--content-min') ?? '') || 575
    const leftW = appEl?.classList.contains('left-collapsed')
      ? 0
      : (Number.parseFloat(cs?.getPropertyValue('--left-w') ?? '') || 280)
    const maxByCenter = Math.max(320, Math.round(window.innerWidth - leftW - contentMin - 64))
    const maxW = Math.min(Math.max(420, Math.round(window.innerWidth * 0.7)), maxByCenter)
    const move = (ev: MouseEvent) => {
      const w = Math.max(320, Math.min(maxW, startW - (ev.clientX - startX)))
      // [2026-11-13 用户实测「拖动时中间栏压缩有延迟、不同步」]
      //   抽屉宽度和中间栏（grid 第三列）都由 `--right-drawer-w` 驱动。原来只 setDrawerW，
      //   变量要等 React 渲染 → useEffect 才写上去 ⇒ 慢一帧，拖起来中间栏跟不上鼠标。
      //   这里先同步写变量（浏览器立刻重排），setState 只负责让 React 状态跟上（持久化仍走 effect）。
      appEl?.style.setProperty('--right-drawer-w', `${w}px`)
      setDrawerW(w)
    }
    const up = () => {
      document.removeEventListener('mousemove', move)
      document.removeEventListener('mouseup', up)
    }
    document.addEventListener('mousemove', move)
    document.addEventListener('mouseup', up)
  }
  const subagentIdentities = useSubagentStore((s) => s.bySession[activeSessionId ?? ''] ?? EMPTY_IDENTITY_MAP)
  const tasksCount = schedules.list.length + Object.keys(subagentIdentities).length
  // [cross-session] 只渲染属于当前会话的子代理详情；effect 已清空，这里再兜一帧（避免用新会话 ID
  //   请求旧 agent 的 transcript）。
  const viewingHere = viewing && viewing.sessionId === (activeSessionId ?? '') ? viewing : null
  // [F2] 进入 agent 对话视图 → 右栏临时加宽到 420（退出恢复用户原宽度）
  useEffect(() => {
    if (!viewingHere) return
    const root = document.documentElement
    const prev = root.style.getPropertyValue('--right-w')
    // 进入对话视图 420；用户仍可用 resizer 拖拽（resizer 改的就是这个变量）。
    // ⤢ 全屏走 CSS fixed 覆盖，不再动 grid。
    if (!expandedView) root.style.setProperty('--right-w', '420px')
    return () => {
      if (prev) root.style.setProperty('--right-w', prev)
      else root.style.removeProperty('--right-w')
    }
  }, [viewingHere, expandedView])

  // 切会话 → 拉该会话的历史子代理（磁盘真源）· 5s 轮询兜底刷新。
  //   WHY 轮询：历史行的状态由后端按 transcript **末行**推断（inferStatus），
  //   「运行中」的末行常是 tool/user ⇒ 先判为未收尾/未知；任务收尾后末行才变成 assistant。
  //   原先只在切会话时拉一次 ⇒ 列表永久停在那一刻的推断，点进去（transcript 每次都重拉）
  //   已是完整记录 ⇒ 两处对不上（用户 2026-11-19 报的症状）。失败不清空既有列表。
  useEffect(() => {
    // 切会话先清空：否则新会话会短暂展示上一会话的历史行（对齐 workflow:1043）。
    // 只在会话变化/首次挂载执行；同一会话的 5s 轮询失败仍保留既有列表。
    setHistorySubs([])
    if (!activeSessionId) return
    let cancelled = false
    const load = () => {
      subagentApi.list(activeSessionId, HISTORY_FETCH_LIMIT)
        .then((list) => {
          if (cancelled) return
          const next = list ?? []
          // 内容守卫：轮询数据未变不 setState（避免每 5s 触发整面板重渲染）
          setHistorySubs((prev) => (JSON.stringify(prev) === JSON.stringify(next) ? prev : next))
        })
        .catch(() => { /* 静默：保留上一次列表，不影响实时数据 */ })
    }
    load()
    const timer = window.setInterval(load, 5000)
    return () => { cancelled = true; window.clearInterval(timer) }
  }, [activeSessionId])

  // 切会话 → 筛选与分页回到默认（否则上一会话翻到第 40 条会带过来）
  useEffect(() => {
    setSaListFilter('all')
    setVisibleLimit(SA_PAGE_SIZE)
  }, [activeSessionId])

  // Workflow 运行：任务 tab 激活时拉一次 + 4s 轮询（后端 WorkflowController）
  const [workflowRuns, setWorkflowRuns] = useState<WorkflowRunDto[]>([])
  const [workflowLoading, setWorkflowLoading] = useState(false)
  const [expandedRunId, setExpandedRunId] = useState<string | null>(null)
  const [runDetail, setRunDetail] = useState<WorkflowRunDto | null>(null)
  // [D2] 折叠分组计数（子组件上报）：为 0 只占一行，有数据自动展开
  const [, setTeamCount] = useState<number>(0)
  const [todoCount, setTodoCount] = useState<number>(0)
  const [asyncCount, setAsyncCount] = useState<number>(0)
  /** 定时任务三态弹窗过滤（正常/异常/未运行 · null=关闭） */
  /** 定时任务详情（点行打开 · 复用已有 ScheduleDetailModal） */
  const [detailSchedule, setDetailSchedule] = useState<Schedule | null>(null)
  /** 停止子代理任务（卡片 ⏹ · /tasks/{id}/kill） */
  const handleKillSubagent = async (id: SubagentIdentity) => {
    if (!id.taskId) return
    try {
      const res = await tasksApi.killTask(id.taskId)
      if (!res?.success) { showToast('停止失败', 'info'); return }
      // [stop-终态乐观] 立刻置 stopped：即使 killed 终态事件丢失，卡片也不再停"运行中"（事件到达时幂等覆盖）
      //   ⚠️ 显式传第三个实参 activeSessionId（`?? ''` 与本面板读取子代理桶的键 bySession[activeSessionId ?? ''] 同源）：
      //   addActivity 的 `sessionId ?? get().sessionId ?? ''` 是给存量调用方的全局单槽回落，本批纪律要求
      //   新调用点一律显式传 sid —— 否则并发会话下单槽可能指向"上一个请求残留的别会话"（比 null 更坏的第三态），
      //   乐观终态会写进别会话桶：卡片所在桶仍停"运行中"，而别会话被误标。
      useSubagentStore.getState().addActivity(id.taskId, { type: 'stopped', text: '已停止', ts: Date.now() }, activeSessionId ?? '')
      showToast(`已停止 @${id.name}`, 'success')
    } catch (e) {
      // [stop-404 幂等] 任务已不存在（已结束/已移除）→ 本地清身份，避免卡片永久"运行中"
      if (e instanceof ApiError && (e.status === 404 || e.status === 409)) {
        // [刀 2b-i] 显式传 sessionId（不再落到 forget 的全局单槽 `sessionId ?? get().sessionId`）：
        //   单槽在并发会话下会把清理打到"上一个请求残留的别会话"桶。`?? ''` 与本面板读取子代理桶的
        //   键（bySession[activeSessionId ?? '']）同源，保证清的就是卡片所在的那个桶。
        // [刀 2b-ii · 409 收敛] 409 = 后端 stopTask 说该任务已非运行态（NOT_RUNNING，
        //   TaskController.java:229-231），本地卡片不该再停在"运行中"。此处选「与 404 同款的本地清理」，
        //   理由：①与 404 出口（任务已不存在 ⇒ 清本地身份）语义同构，都是"后端已无该运行任务 ⇒
        //   本地无 running 可维护"；②不伪造终态类型 —— 后端未告知是 completed 还是 killed，凭空写
        //   'stopped' 会把"已完成"误标成"已停止"（且 addActivity 的终态幂等守卫会挡住轮询随后的精确回写）；
        //   ③该任务的服务端终态记录仍在后端任务清单里可查（异步任务面板照常展示），本地清掉的只是陈旧身份。
        useSubagentStore.getState().forget(id.taskId, activeSessionId ?? '')
        showToast('该任务已结束（已清理状态）', 'info')
        return
      }
      // [本批修正 · 判据收窄] 收敛判据从 `e instanceof ApiError` 收窄为**仅 404/409**（见上分支）。
      //   WHY：api/rest.ts 把**网络层错误**也包成 ApiError(status = 0)（:97-103 的 fetch catch），
      //   把一切 `!res.ok` 包成 ApiError（:105-107，含 400/401/403/500…）。这些情况下后端**可能仍在
      //   正常跑该任务**（网络抖动、鉴权/服务端临时故障），清本地身份 + 弹「该任务已结束（已清理状态）」
      //   是**误导**：卡片闪一下消失、活动时间线被重置，而任务其实还在跑（2s 后轮询又把它登记回来）。
      //   ⛔ 非 404/409 的 ApiError 不静默吞 —— 落到下方原样 toast（保留既有行为）。
      showToast(e instanceof ApiError ? e.userMessage() : String(e), 'info')
    }
  }
  /** 停止 workflow run（卡 ⏹ · /workflows/runs/{id}/kill） */
  const killRun = async (runId: string) => {
    try {
      const res = await workflowApi.killRun(runId)
      if (!res?.success) { showToast('停止失败', 'info'); return }
      showToast('已停止 workflow', 'success')
      setWorkflowRuns((prev) => prev.map((r) => r.runId === runId ? { ...r, status: 'killed' } : r))
    } catch (e) {
      showToast(e instanceof ApiError ? e.userMessage() : String(e), 'info')
    }
  }
  useEffect(() => {
    // 「运行」抽屉 tab 与旧「任务」tab 同源（子代理 / Workflow / 异步 / 定时四组共用同一份数据）
    if (rightTab !== 'tasks' && rightTab !== 'run') return
    // 切会话先清空：否则会拿上一项目（甚至另一项目）的 run 列表闪 2 秒
    setWorkflowRuns([])
    setExpandedRunId(null)
    setRunDetail(null)
    let cancelled = false
    const load = () => {
      // 必须带本会话：后端按该会话项目的 workflow 目录过滤（否则跨项目串台 · 2026-10-21 用户实测）
      workflowApi.listRuns(activeSessionId)
        .then((list) => {
          if (cancelled) return
          // 内容守卫：轮询数据未变则不 setState（避免新数组引用触发 RightPanel 全量 re-render → 任务 tab 抖动）
          setWorkflowRuns((prev) => (JSON.stringify(prev) === JSON.stringify(list) ? prev : list))
          setWorkflowLoading(false)
        })
        .catch(() => { if (!cancelled) setWorkflowLoading(false) })
    }
    setWorkflowLoading(true)
    load()
    const timer = setInterval(load, 2000)
    return () => { cancelled = true; clearInterval(timer) }
  }, [rightTab, activeSessionId])

  /** 点开卡片 → 拉 run 详情（展开 phase 树 + agent 列表）；再点收起 */
  const toggleRunDetail = async (runId: string) => {
    if (expandedRunId === runId) { setExpandedRunId(null); setRunDetail(null); return }
    setExpandedRunId(runId)
    try {
      const detail = await workflowApi.getRun(runId)
      setRunDetail(detail)
    } catch { /* 后端未就绪 / 404：保留列表数据 */ }
  }

  // 单项目模式：直接用 App 传入的 mainProject（会话绑定项目），不叠加真实列表
  const main = mainProject

  // 项目 tab 文件树：拉取当前主项目的 git 文件结构（IDE 风格 · 设计稿 v3）
  const [fileTree, setFileTree] = useState<FileNode[] | null>(null)
  const [fileTreeLoading, setFileTreeLoading] = useState(false)
  const [fileTreeError, setFileTreeError] = useState(false)
  // 展开的目录 path 集合
  const [expandedDirs, setExpandedDirs] = useState<Set<string>>(new Set())
  // 文件树写操作后自增 → 重新拉取（保留展开集合）
  const [fileTreeReload, setFileTreeReload] = useState(0)
  const [fileMenu, setFileMenu] = useState<FileMenuState | null>(null)
  const [opDialog, setOpDialog] = useState<FileOpDialogState | null>(null)
  const refreshFileTree = () => setFileTreeReload((v) => v + 1)
  useEffect(() => {
    let alive = true
    const id = main.id
    if (!id) { setFileTree(null); return }
    // 只在「项目」tab 拉树；切走再切回、或抽屉重新打开时都会重拉，避免拿到旧列表。
    if (rightTab !== 'projects') return
    setFileTreeLoading(true)
    setFileTreeError(false)
    setFileTree(null)
    projectApi
      .files(id)
      .then((nodes) => { if (alive) { setFileTree(nodes); setFileTreeLoading(false) } })
      .catch(() => { if (alive) { setFileTreeError(true); setFileTreeLoading(false) } })
    return () => { alive = false }
  }, [main.id, fileTreeReload, rightTab, drawerOpen])

  // 右键菜单：点击空白 / Esc 关闭（菜单自身 onMouseDown stopPropagation）
  useEffect(() => {
    if (!fileMenu) return
    const close = () => setFileMenu(null)
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') close() }
    document.addEventListener('mousedown', close)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', close)
      document.removeEventListener('keydown', onKey)
    }
  }, [fileMenu])

  const toggleDir = (path: string) => {
    setExpandedDirs((prev) => {
      const next = new Set(prev)
      if (next.has(path)) next.delete(path); else next.add(path)
      return next
    })
  }

  const absolutePathOf = (node: FileNode) => {
    const root = (main.path || '').replace(/[\\/]+$/, '')
    return root ? `${root}/${node.path}` : node.path
  }

  const copyEntryPath = async (node: FileNode) => {
    try {
      await navigator.clipboard.writeText(absolutePathOf(node))
      showToast('已复制路径', 'info')
    } catch {
      showToast(absolutePathOf(node), 'info')
    }
  }

  const revealEntry = async (node: FileNode) => {
    const abs = absolutePathOf(node)
    if (isTauri()) {
      try {
        const { revealItemInDir } = await import('@tauri-apps/plugin-opener')
        await revealItemInDir(abs)
      } catch (e) {
        showToast(`打开文件资源管理器失败：${e instanceof Error ? e.message : String(e)}`, 'info')
      }
      return
    }
    // 浏览器/e2e：无桌面壳，复制路径兜底
    try { await navigator.clipboard.writeText(abs) } catch { /* ignore */ }
    showToast('浏览器环境无法打开资源管理器，已复制路径', 'info')
  }

  const deleteEntry = async (node: FileNode) => {
    if (!main.id) return
    if (!window.confirm(`删除 ${node.path}${node.type === 'dir' ? '（目录会递归删除）' : ''}？`)) return
    try {
      await projectApi.deleteEntry(main.id, node.path)
      showToast('已删除', 'success')
      refreshFileTree()
    } catch (e) {
      showToast(e instanceof ApiError ? e.userMessage() : String(e), 'info')
    }
  }

  /** 右键文件/目录行（node 非空）或在**空白区域**右键（node = null，菜单只剩新建/刷新） */
  const openFileMenu = (e: ReactMouseEvent, node: FileNode | null) => {
    // 菜单宽度按内容浮动（空白态只有 3 项）⇒ 高度取各行上限，防止贴底时溢出视口
    const MENU_W = 214
    const MENU_H = node ? 236 : 120
    setFileMenu({
      x: Math.max(0, Math.min(e.clientX, window.innerWidth - MENU_W)),
      y: Math.max(0, Math.min(e.clientY, window.innerHeight - MENU_H)),
      node,
    })
  }

  const onFileMenuAction = (action: 'newFile' | 'newDir' | 'reveal' | 'quote' | 'copy' | 'refresh' | 'rename' | 'delete') => {
    const node = fileMenu?.node ?? null
    setFileMenu(null)
    // 空白区域右键只有这三项可达（菜单本身不渲染其余项）；新建落在项目根
    switch (action) {
      case 'newFile': setOpDialog({ kind: 'newFile', node, title: '新建文件' }); break
      case 'newDir': setOpDialog({ kind: 'newDir', node, title: '新建文件夹' }); break
      case 'refresh': refreshFileTree(); break
      case 'reveal': if (node) void revealEntry(node); break
      case 'quote': if (node) { onQuoteFile(node.path); showToast('已添加到对话', 'success') } break
      case 'copy': if (node) void copyEntryPath(node); break
      case 'rename': if (node) setOpDialog({ kind: 'rename', node, title: '重命名' }); break
      case 'delete': if (node) void deleteEntry(node); break
    }
  }

  const confirmFileOp = async (value: string) => {
    const dlg = opDialog
    if (!dlg) return
    if (!main.id) {
      showToast('未绑定项目，无法操作文件', 'info')
      return
    }
    const name = value.trim()
    if (!name || name.includes('/') || name.includes('\\')) {
      showToast('名称不能为空，且不能包含路径分隔符', 'info')
      return
    }
    try {
      if (dlg.kind === 'rename') {
        await projectApi.renameEntry(main.id, dlg.node.path, name)
        showToast('已重命名', 'success')
      } else {
        // node=null（空白区域右键「新建…」）⇒ 建在**项目根**（base=''）
        const n = dlg.node
        const base = !n ? '' : (n.type === 'dir' ? n.path : n.path.split('/').slice(0, -1).join('/'))
        await projectApi.createEntry(main.id, base ? `${base}/${name}` : name, dlg.kind === 'newDir' ? 'dir' : 'file')
        showToast(dlg.kind === 'newDir' ? '已新建文件夹' : '已新建文件', 'success')
      }
      setOpDialog(null)
      refreshFileTree()
    } catch (e) {
      showToast(e instanceof ApiError ? e.userMessage() : String(e), 'info')
    }
  }

  // 当前 tab 的面板标题与计数（图标轨只有图标，标题放内容区顶部）
  // 本场景实际渲染的 tab 集合：显式给了 visibleTabs 就用它，否则 DEFAULT_TABS。
  const tabs = visibleTabs ?? DEFAULT_TABS
  // 实际高亮的 tab：rightTab 不在本场景集合里时（切场景后的首帧）兜底到集合首个。
  const shownTab: PanelTab = tabs.includes(rightTab as PanelTab) ? (rightTab as PanelTab) : (tabs[0] ?? (rightTab as PanelTab))
  const tabTitle = shownTab === 'files' ? '文件'
    : shownTab === 'tasks' ? '任务'
    : '项目'
  const tabCount = shownTab === 'files' ? files.length
    : shownTab === 'tasks' ? tasksCount
    : (mainProject.name ? 1 : 0)

  // ==================================================================
  //  内容区块（2026-10-28 WORK / CODING 抽屉改版）
  //  图标轨（其余场景）与右侧抽屉（WORK / CODING）共用同一份 JSX / 数据 /
  //  停止入口 —— 抽屉只是换了外层容器与 tab 呈现，不复制任何任务逻辑。
  // ==================================================================

  /** 「变更」= 本会话改动文件（点行看真实 diff，行内可回滚） */
  const filesSection = (
    <>
      {files.length === 0 ? (
        <div className="right-empty">该会话暂无文件变更</div>
      ) : (
        files.map((f) => (
          <div key={f.path} className="file-row">
            <span className="file-main" title="查看真实 diff" onClick={() => onOpenFileRow(f.path)}>
              <span className="icon">{f.isNew ? <NewFileSvg /> : <FileSvg />}</span>
              <span className="name">{f.name}</span>
              <span className="stats-line">
                {f.adds > 0 && <span className="add">+{f.adds}</span>}
                {f.dels > 0 && <span className="del">−{f.dels}</span>}
              </span>
            </span>
            <span className="file-actions">
              <button
                className="file-action-btn rollback"
                title="回滚到本会话改动前"
                onClick={(e) => { e.stopPropagation(); onRollbackFile(f.path) }}
              >
                <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.8" style={{ width: 14, height: 14 }}>
                  <path d="M3.5 8C3.5 5 5.5 3 8 3C9.5 3 10.8 3.7 11.6 4.8" strokeLinecap="round" strokeLinejoin="round" />
                  <path d="M12 2.5V5H9.5" strokeLinecap="round" strokeLinejoin="round" />
                </svg>
              </button>
            </span>
          </div>
        ))
      )}
      {files.length > 0 && <div className="right-hint">↑ 点击文件查看本会话真实 diff · Esc 关闭</div>}
    </>
  )

  /** [产物口径 2026-10-28 用户纠正] 产物 ≠ 修改的文件：只放后端抽取出的最终交付物。 */  const deliverables = artifacts?.deliverables ?? []
  /**
   * [产物按对话分组 2026-11-10 用户裁定] 「不然没法看是哪个对话产出的」。
   *
   * <p>每个对话一张容器卡，卡头 = 该轮用户提问原文 + 时间 + 本轮产物数；组间时间倒序。
   * 归属未知（历史行 / 孤儿键 / 系统注入轮次）统一进「历史产物」组，⛔ 不猜。
   *
   * <p>⛔ 产物卡本身**不改**：仍复用 {@link ArtifactCards}（图标/悬停/点击/编辑/浏览器打开
   * 完全一致），这里只加分组容器与来源角标。
   */
  const artifactGroups = useMemo(
    () => groupArtifactsByTurn(deliverables, turnContext ?? EMPTY_TURN_CONTEXT),
    [deliverables, turnContext],
  )
  const artifactsSection = (
    <>
      {deliverables.length === 0 ? (
        <ArtifactsEmpty />
      ) : (
        <>
          {artifactGroups.map((g) => (
            <div key={g.key} className={`gcard${g.key === currentTurnId ? ' cur' : ''}`}>
              <div className="gc-head">
                <div className="gc-top">
                  <span className="gc-time">{formatGroupTime(g.createdAt)}</span>
                  <span className="gc-n">{g.items.length} 个产物</span>
                </div>
                <div className="gc-q">
                  {g.key === currentTurnId && <span className="cur-tag">当前</span>}
                  {g.question ?? '历史产物'}
                </div>
              </div>
              <div className="gc-body">
                <ArtifactCards
                  items={g.items}
                  onOpen={onOpenArtifact}
                  onEdit={onEditArtifact}
                  onOpenInBrowser={onOpenArtifactInBrowser}
                  compact
                  showOrigin
                />
              </div>
            </div>
          ))}
        </>
      )}
    </>
  )

  /** 「来源」= 本轮引用的外部资料（后端抽取 · 点击用系统浏览器打开） */
  const sources = artifacts?.sources ?? []
  const openSource = async (a: SessionArtifactDto) => {
    // 无 url 的来源（本地文件型）→ 回落到产物打开通路
    if (!a.url) { onOpenArtifact?.(a); return }
    if (isTauri()) {
      try {
        const { openUrl } = await import('@tauri-apps/plugin-opener')
        await openUrl(a.url)
      } catch (e) {
        showToast(`打开链接失败：${e instanceof Error ? e.message : String(e)}`, 'info')
      }
      return
    }
    window.open(a.url, '_blank', 'noopener')
  }
  const sourcesSection = sources.length === 0 ? (
    <DrawerEmpty
      icon="link"
      title="本轮没有引用外部资料"
      desc="引用 @文件、知识库、网页搜索或用户提供的 URL 后，会在这里列出。"
    />
  ) : (
    <>
      {sources.map((a) => (
        <div key={a.id} className="file-row" title={a.url ?? a.title} onClick={() => void openSource(a)}>
          <span className="file-main">
            <span className="icon">{EMPTY_ICON_SVG.link}</span>
            <span className="file-stack">
              <span className="name">{a.title}</span>
              <span className="file-sub">
                {[hostOf(a.url), a.summary ?? ''].filter(Boolean).join(' · ')}
              </span>
            </span>
          </span>
          <span className="todo-row-arrow">›</span>
        </div>
      ))}
    </>
  )

  /** 「项目」= 现有项目卡 + 项目文件树（右键菜单 / 新建重命名弹窗复用同一份状态） */
  const projectsSection = (
    // 整个项目 tab 都可右键：空白区域（非文件/目录行）右键 = openFileMenu(e, null)
    //   ⇒ 菜单只出「新建文件…／新建文件夹…／刷新」，新建落在项目根。
    //   文件树行自己 onContextMenu stopPropagation ⇒ 行上右键仍是完整菜单。
    //   style minHeight:'100%' 让下方空白也算「项目 tab 区域」（否则只有内容高度可点）。
    <div
      className="right-projects-surface"
      style={{ minHeight: '100%' }}
      onContextMenu={(e) => {
        e.preventDefault()
        openFileMenu(e, null)
      }}
    >
      {main.id ? (
        <>
          {/* 单项目模式（设计稿 v3）：项目卡 + 文件树，无主次/无切换/无绑定新项目 */}
          <div className="ctx-label" style={{ paddingLeft: 0 }}>当前项目</div>
          <div className={`main-card single ${flashingProject === main.name ? 'flash' : ''}`}>
            <div className="icon"><FolderSvg /></div>
            <div className="info">
              <div className="name-row">
                <span className="name">{main.name}</span>
              </div>
              <div className="meta">
                <span>{main.branch}</span>
                <span style={{ color: 'var(--ink-faint)' }}>·</span>
                {main.dirty > 0 && (
                  <>
                    <span className="dirty">{main.dirty} 未提交</span>
                    <span style={{ color: 'var(--ink-faint)' }}>·</span>
                  </>
                )}
                <span>{main.agents} agents</span>
              </div>
            </div>
            {main.agents > 0 && <div className="status-dot" title="agents 运行中"></div>}
          </div>

          {/* 项目文件树（IDE 项目结构 · 设计稿 v3） */}
          <div className="sub-header">
            <span>项目文件</span>
          </div>
          {fileTreeLoading ? (
            <div className="right-empty">加载文件树…</div>
          ) : fileTreeError ? (
            <div className="right-hint" style={{ color: 'var(--warning)' }}>文件树加载失败</div>
          ) : (
            <ProjectFileTree
              nodes={fileTree ?? []}
              expandedDirs={expandedDirs}
              onToggle={toggleDir}
              onOpen={(path) => main.id ? onOpenFile(main.id, path) : undefined}
              onQuote={(path) => onQuoteFile(path)}
              onMenu={openFileMenu}
            />
          )}
          <div className="right-hint">↑ 点击查看 · 目录展开 · 右键新建/重命名/删除</div>
          {fileMenu && (
            <FileTreeContextMenu
              menu={fileMenu}
              onAction={onFileMenuAction}
            />
          )}
          {opDialog && createPortal(
            <FileOpDialog
              state={opDialog}
              onCancel={() => setOpDialog(null)}
              onConfirm={confirmFileOp}
            />,
            document.body,
          )}
        </>
      ) : (
        <div className="right-empty">未绑定项目 · 在输入框上方选择项目开始对话</div>
      )}
    </div>
  )

  /** 「团队」= 现有 TeamPanel（抽屉里是独立 tab，图标轨里是折叠分组） */
  const teamSection = (
    <div className="team-section">
      {activeSessionId && (
        <TeamPanel
          sessionId={activeSessionId}
          showToast={showToast}
          hideHeader
          onCount={setTeamCount}
          onViewMember={(agentId, name, active) => setViewing({ sessionId: activeSessionId ?? '', agentId, name, subtitle: active ? '运行中' : '离线', active })}
          renderEmpty={(onCreate) => (
            <DrawerEmpty
              icon="team"
              title="暂无团队"
              desc="创建一个团队后，可以并行分派子代理，成员状态与收件箱会显示在这里。"
              action={<button className="re-action" type="button" onClick={onCreate}>+ 创建团队</button>}
            />
          )}
        />
      )}
    </div>
  )

  /** 待办清单（独立 todo 标签 · 仅渲染原 TodoPanel，数据仍走 /tasks/list 轮询） */
  const todoSection = (
    // keepMounted：切换会话要立刻重拉任务（折叠即卸载 ⇒ TodoPanel 不轮询 ⇒ 计数恒 0）
    <CollapsibleGroup title="待办" count={todoCount} keepMounted>
      {activeSessionId && <TodoPanel sessionId={activeSessionId} showToast={showToast} hideHeader onCount={setTodoCount} />}
    </CollapsibleGroup>
  )

  /** 子代理运行状况（实时 + 历史混排 · 行内停止 · 点行看执行记录） */
  const subagentSection = (() => {
    // 子代理身份去重：同一 toolUseId/taskId 双键指向同一对象，按 taskId 去重
    //   （按 name 会误并同名成员——并行探索成员 description 相同 → 3 个只显 2 个）
    const seen = new Set<string>()
    const subs = Object.values(subagentIdentities).filter((id) => {
      const key = id.taskId ?? id.name
      if (seen.has(key)) return false
      seen.add(key)
      return true
    })
    // 历史项（磁盘 transcript）：实时里已有的排除。
    //   实时键 = taskId（UUID）/ 少数路径写 a+16hex；历史键 = agentId（a+16hex）⇒ 两种形态都收，
    //   否则同一子代理出现两行（一行实时、一行历史推断态）。
    const liveIds = new Set<string>()
    for (const x of subs) {
      if (!x.taskId) continue
      liveIds.add(x.taskId)
      const hex = transcriptKeyOf(x.taskId)
      if (hex) liveIds.add(hex)
    }
    const hist = historySubs.filter((h) => !liveIds.has(h.agentId))
    const totalCount = subs.length + hist.length

    // ---- 统一行模型：实时 + 历史混排 ----
    const rows: SaRow[] = []
    for (const id of subs) {
      rows.push({
        key: `l-${id.taskId ?? id.name}`,
        title: id.name || '子代理',
        meta: [id.taskType, id.currentTool].filter(Boolean).join(' · '),
        kind: toSaKind(id.status),
        // activities[0] = 启动事件（store 里唯一可靠的创建时间锚）
        ts: id.activities[0]?.ts ?? 0,
        live: id,
      })
    }
    for (const h of hist) {
      const title = h.description || h.agentType || h.agentId
      rows.push({
        key: `h-${h.agentId}`,
        title,
        meta: h.agentType || 'agent',
        kind: toSaKind(h.status),
        ts: h.createdAt ?? 0,
        hist: h,
      })
    }
    rows.sort((a, b) => {
      const ra = a.kind === 'running' ? 0 : 1
      const rb = b.kind === 'running' ? 0 : 1
      if (ra !== rb) return ra - rb
      return b.ts - a.ts
    })
    const isIncomplete = (k: SaKind) => k !== 'running' && k !== 'completed'
    const filtered = rows.filter((r) =>
      saListFilter === 'all' ? true
        : saListFilter === 'running' ? r.kind === 'running'
        : saListFilter === 'completed' ? r.kind === 'completed'
        : isIncomplete(r.kind))
    // 抽屉「运行」tab 每组最多 5 条（进行中永远全显示）；图标轨沿用原分页
    const capped = drawer
      ? capRunRows(filtered, (r) => r.kind === 'running', runShowAll('subagent'), RUN_ROW_CAP)
      : null
    const shown = capped ? capped.shown : filtered.slice(0, visibleLimit)
    const chip = (key: SaFilter, label: string, n: number) => (
      <button
        key={key}
        className={`todo-chip${saListFilter === key ? ' on' : ''}`}
        onClick={() => { setSaListFilter(key); setVisibleLimit(SA_PAGE_SIZE) }}
      >
        {label} {n}
      </button>
    )
    return (
      <CollapsibleGroup title="子代理运行状况" count={totalCount}>
        {totalCount === 0 ? (
          <div className="todo-empty">暂无子代理</div>
        ) : (
          <>
            <div className="todo-chips">
              {chip('all', '全部', rows.length)}
              {chip('running', '进行中', rows.filter((r) => r.kind === 'running').length)}
              {chip('completed', '已完成', rows.filter((r) => r.kind === 'completed').length)}
              {chip('incomplete', '未完成', rows.filter((r) => isIncomplete(r.kind)).length)}
            </div>
            {filtered.length === 0 ? (
              <div className="todo-empty">没有符合条件的子代理</div>
            ) : (
              <div className="todo-rows">
                {shown.map((r) => {
                  const agentId = r.live?.taskId ?? r.hist?.agentId
                  return (
                    <div
                      key={r.key}
                      className={`todo-row${r.kind === 'running' ? ' in-progress' : ''}`}
                      onClick={() => {
                        if (!agentId) return
                        setViewing({
                          sessionId: activeSessionId ?? '',
                          agentId,
                          name: r.live ? r.live.name : (r.hist?.agentType || '子代理'),
                          subtitle: SA_KIND_LABEL[r.kind],
                          active: r.kind === 'running',
                          kind: r.kind,
                        })
                      }}
                      title="查看该子代理的对话"
                    >
                      {/* 状态图标（原型 .ric）：颜色承担状态，右侧只留状态文字 */}
                      <span className={`subagent-icon ${r.kind}`} title={SA_KIND_LABEL[r.kind]} aria-hidden="true">
                        {SUBAGENT_ICON_SVG}
                      </span>
                      <span className="todo-row-main">
                        <span className="todo-row-title one-line">{r.title}</span>
                        <span className="todo-row-sub">{r.meta || '子代理'}</span>
                      </span>
                      <span className={`sub-status ${r.kind}`}>{SA_KIND_LABEL[r.kind]}</span>
                      {/* 停止入口随三态弹窗删除后迁到行内（仅运行中且有 taskId） */}
                      {r.kind === 'running' && r.live?.taskId && (
                        <button
                          className="subagent-kill"
                          title="停止任务"
                          onClick={(e) => { e.stopPropagation(); void handleKillSubagent(r.live!) }}
                        >⏹</button>
                      )}
                      <span className="todo-row-arrow">›</span>
                    </div>
                  )
                })}
                {drawer ? (
                  <RunMoreButton over={capped?.over ?? 0} showAll={runShowAll('subagent')} onToggle={() => toggleRunShowAll('subagent')} />
                ) : filtered.length > visibleLimit && (
                  <button
                    className="sub-more"
                    onClick={() => setVisibleLimit((n) => n + SA_PAGE_SIZE)}
                  >查看更多（还有 {filtered.length - visibleLimit} 条）</button>
                )}
              </div>
            )}
          </>
        )}
      </CollapsibleGroup>
    )
  })()

  /** 异步任务（后台命令 / 子代理 / 队友 / workflow 监视） */
  const asyncSection = (
    // keepMounted：异步面板负责把 REST 里的 local_agent/teammate 补录进 subagentStore，
    // 折叠即卸载会让「子代理运行状况」永远为空（2026-10-21 实测）
    <CollapsibleGroup title="异步任务" count={asyncCount} keepMounted>
      <AsyncTasksPanel
        activeSessionId={activeSessionId}
        showToast={showToast}
        hideHeader
        onCount={setAsyncCount}
        maxRows={drawer ? RUN_ROW_CAP : 0}
        showAll={runShowAll('async')}
        onToggleShowAll={() => toggleRunShowAll('async')}
      />
    </CollapsibleGroup>
  )

  /** 定时任务（详情弹窗随组渲染）· 定时任务无「进行中」态，全部按历史截断 */
  const { shown: shownSchedules, over: schedulesOver } = capRunRows(
    schedules.list, () => false, runShowAll('schedule'), drawer ? RUN_ROW_CAP : 0,
  )
  const scheduleSection = (
    <>
      <CollapsibleGroup
        title="定时任务"
        count={schedules.list.length}
        action={(
          <span className="add-schedule" title="添加定时任务" onClick={() => openSettingsAt('schedules')}>
            <PlusIcon size={11} />
          </span>
        )}
      >
        {schedules.loading ? (
          <div className="todo-empty">加载中…</div>
        ) : schedules.list.length === 0 ? (
          <div className="todo-empty">暂无定时任务</div>
        ) : (
          <div className="todo-rows">
            {shownSchedules.map((sc) => {
              const status = sc.lastRunStatus === 'ok' ? '正常' : sc.lastRunStatus === 'error' ? '异常' : '未运行'
              const dot = sc.lastRunStatus === 'ok' ? 'completed' : sc.lastRunStatus === 'error' ? 'pending' : 'pending'
              return (
                <div key={sc.id} className="todo-row" onClick={() => setDetailSchedule(sc)} title="查看定时任务详情">
                  <span className={`todo-row-dot ${dot}`} />
                  <span className="todo-row-main">
                    <span className="todo-row-title">{sc.name}</span>
                    <span className="todo-row-sub">{status}{sc.lastRunAt ? ` · 上次 ${sc.lastRunAt}` : ''}</span>
                  </span>
                  <span className="todo-row-arrow">›</span>
                </div>
              )
            })}
            <RunMoreButton over={schedulesOver} showAll={runShowAll('schedule')} onToggle={() => toggleRunShowAll('schedule')} />
          </div>
        )}
      </CollapsibleGroup>
      {detailSchedule && (
        <ScheduleDetailModal schedule={detailSchedule} onClose={() => setDetailSchedule(null)} />
      )}
    </>
  )

  /** Workflow 运行（REST + 轮询；运行中可停止，点卡展开阶段树）· 运行中不参与截断 */
  const { shown: shownRuns, over: runsOver } = capRunRows(
    workflowRuns, (r) => r.status === 'running', runShowAll('workflow'), drawer ? RUN_ROW_CAP : 0,
  )
  const workflowSection = (
    <CollapsibleGroup title="Workflow 运行" count={workflowRuns.length}>
      {workflowLoading ? (
        <div className="right-empty">加载中…</div>
      ) : workflowRuns.length === 0 ? (
        <div className="todo-empty">暂无 workflow 运行</div>
      ) : (
        <>
        {shownRuns.map((r) => {
          const meta = WORKFLOW_STATUS_META[r.status]
          const phaseIdx = r.currentPhase && r.declaredPhases?.length
            ? r.declaredPhases.indexOf(r.currentPhase) + 1
            : null
          const toolCount = (r.agents ?? []).reduce((s, a) => s + (a.toolCount ?? 0), 0)
          const tokenCount = (r.agents ?? []).reduce((s, a) => s + (a.tokenCount ?? 0), 0)
          const expanded = expandedRunId === r.runId
          // 收起态一行摘要（后端字段拼装 · 拿不到的段落不显示）
          const stepCount = r.declaredPhases?.length || r.phases?.length || 0
          const summaryParts = [
            ...(r.status === 'running' ? [] : [runResultLabel(r)]),
            ...(stepCount > 0 ? [`${stepCount} 步`] : []),
            fmtRunDuration(r),
          ]
          const summary = `${r.status === 'running' ? '进行中' : '结果'}：${summaryParts.join(' · ')}`
          const hasRaw = r.returnValue !== undefined
          return (
            <div
              key={r.runId}
              className={`workflow-card ${expanded ? ' expanded' : ''}`}
              onClick={() => void toggleRunDetail(r.runId)}
            >
              <div className="workflow-head">
                <span className="workflow-dot" style={{ background: meta.dot }} />
                <span className="workflow-name">{r.workflowName}</span>
                <span className="workflow-status">{meta.label}</span>
                {r.status === 'running' && (
                  <button className="workflow-kill" title="停止运行" onClick={(e) => { e.stopPropagation(); void killRun(r.runId) }}>⏹ 停止</button>
                )}
              </div>
              <div className="workflow-meta">
                {[
                  phaseIdx ? `阶段 ${r.currentPhase} (${phaseIdx}/${r.declaredPhases.length})` : null,
                  `${r.agentCount} agents`,
                  `工具 ${toolCount}`,
                  `tokens ${fmtTokens(tokenCount)}`,
                ].filter(Boolean).join(' · ')}
              </div>
              <div className="workflow-summary">
                {summary}
                {hasRaw && (expanded ? '（点击收起原始输出）' : '（点击查看原始输出）')}
              </div>
              {r.status === 'failed' && r.error && <div className="workflow-error">✗ {r.error}</div>}
              {/* 原始返回只在展开态显示（收起态用上面的摘要行） */}
              {expanded && hasRaw && (
                <div className="workflow-return">返回: {summarizeJson(r.returnValue)}</div>
              )}
              {expanded && runDetail && runDetail.runId === r.runId && (
                <div className="workflow-detail">
                  {runDetail.phases?.length > 0 && (
                    <div className="workflow-phases">
                      {runDetail.phases.map((p, i) => (
                        <div key={i} className={`workflow-phase ${p.status === 'done' ? 'done' : 'running'}`}>
                          {p.status === 'done' ? '✓' : '●'} {p.title}
                        </div>
                      ))}
                    </div>
                  )}
                  {runDetail.agents?.length > 0 && (
                    <div className="workflow-agents">
                      {runDetail.agents.map((a) => (
                        <div key={a.id} className="workflow-agent">
                          <span className="wa-dot" style={{ background: a.status === 'done' ? 'var(--success)' : 'var(--accent)' }} />
                          <span className="wa-label">{a.label ?? 'agent'}</span>
                          <span className="wa-phase">{a.phase ?? ''}</span>
                          <span className="wa-count">
                            {a.toolCount ? `tools ${a.toolCount}` : ''}
                            {a.tokenCount ? ` · ${fmtTokens(a.tokenCount)}` : ''}
                          </span>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}
            </div>
          )
        })}
        <RunMoreButton over={runsOver} showAll={runShowAll('workflow')} onToggle={() => toggleRunShowAll('workflow')} />
        </>
      )}
    </CollapsibleGroup>
  )

  /**
   * 「运行」= 统一静态任务列表（2026-12-07 用户裁定：先改运行 tab，不做卡片生长）。
   *
   * <p>四路数据仍在原位置/原周期轮询（子代理 5s、Workflow 2s、异步面板 2s、定时 2s），
   * 这里只把结果归一成一份 rows；异步用 headless 面板上报同一份清单，不另起 fetch。
   * 定时计划独立在列表下方，不参与运行任务筛选/活跃计数。
   */
  const runRows = buildRunRows({
    liveSubagents: Object.values(subagentIdentities),
    historySubagents: historySubs,
    workflowRuns,
    asyncTasks: runAsyncTasks,
  })
  const runSection = (
    <>
      <AsyncTasksPanel
        activeSessionId={activeSessionId}
        showToast={showToast}
        headless
        onTasksChange={setRunAsyncTasks}
        taskDetailId={runAsyncDetailId}
        onDetailClose={() => setRunAsyncDetailId(null)}
        reloadToken={runAsyncReload}
      />
      <RunTab
        key={activeSessionId ?? ''}
        rows={runRows}
        filter={runFilter}
        onFilterChange={setRunFilter}
        showAllEnded={runShowAllEnded}
        onShowAllEndedChange={setRunShowAllEnded}
        schedules={schedules.list}
        schedulesLoading={schedules.loading}
        expandedWorkflowId={expandedRunId}
        workflowDetail={runDetail}
        onViewSubagent={(row) => {
          const agentId = row.liveSubagent?.taskId ?? row.historySubagent?.agentId
          if (!agentId) return
          setViewing({
            sessionId: activeSessionId ?? '',
            agentId,
            name: row.liveSubagent ? row.liveSubagent.name : (row.historySubagent?.agentType || '子代理'),
            subtitle: row.statusLabel,
            active: isActiveRunStatus(row.status),
            kind: row.status === 'pending' ? 'running' : row.status,
          })
        }}
        onToggleWorkflowDetail={(runId) => { void toggleRunDetail(runId) }}
        onViewAsyncDetail={setRunAsyncDetailId}
        onStopSubagent={(row) => { if (row.liveSubagent) void handleKillSubagent(row.liveSubagent) }}
        onStopWorkflow={(runId) => { void killRun(runId) }}
        onStopAsync={async (taskId) => {
          if (await killBackgroundTask(taskId, activeSessionId, showToast)) {
            setRunAsyncReload((v) => v + 1)
          }
        }}
        onStopAllAsync={async () => {
          if (await stopAllBackgroundTasks(activeSessionId, showToast)) {
            setRunAsyncReload((v) => v + 1)
          }
        }}
        onViewSchedule={setDetailSchedule}
        onAddSchedule={() => openSettingsAt('schedules')}
      />
      {detailSchedule && (
        <ScheduleDetailModal schedule={detailSchedule} onClose={() => setDetailSchedule(null)} />
      )}
    </>
  )

  /** 「运行」徽标 = 进行中的子代理 + 进行中的 Workflow（子代理按 taskId/name 去重，双键同对象只算一个） */
  const runningSubagentKeys = new Set(
    Object.values(subagentIdentities)
      .filter((id) => id.status === 'running')
      .map((id) => id.taskId ?? id.name),
  )
  const runActiveCount =
    runningSubagentKeys.size +
    workflowRuns.filter((r) => r.status === 'running').length

  // Esc 关闭抽屉（与原型一致）。抽屉关闭时只是滑出屏外、组件仍挂载，故仅在展开态监听。
  useEffect(() => {
    if (!drawer || !drawerOpen) return
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') { setPanelFullscreen(false); onDrawerClose?.() }
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [drawer, drawerOpen, onDrawerClose])

  // ---- 抽屉形态（WORK / CODING）：统一右栏（2026-12-07）----
  // 单一 grid 列 + 一套标签；文件/产物是标签页，功能面板由标签右侧 + 的 guide 打开。
  if (drawer) {
    const activeKey: RightPanelTabKey = activeTab ?? (rightTab as RightPanelTabKey)
    const openKeys: RightPanelTabKey[] = openTabs && openTabs.length > 0 ? openTabs : [activeKey]
    const activeArtId = artifactIdOf(activeKey)
    const fileInfo = parseFileTabKey(activeKey)
    const resolvedArtifact: SessionArtifactDto | null = activeArtId
      ? (activeArtifact?.id === activeArtId
          ? activeArtifact
          : (deliverables.find((a) => a.id === activeArtId)
            ?? (artifacts?.sources ?? []).find((a) => a.id === activeArtId)
            ?? null))
      : null

    const labelOf = (t: RightPanelTabKey): string => {
      const fk = parseFileTabKey(t)
      if (fk) return fk.path.split('/').pop() || fk.path
      const aid = artifactIdOf(t)
      if (aid) {
        const a = deliverables.find((x) => x.id === aid)
          ?? (artifacts?.sources ?? []).find((x) => x.id === aid)
          ?? (activeArtifact?.id === aid ? activeArtifact : null)
        return a?.title ?? '产物'
      }
      return tabTitles?.[t] ?? KEY_TAB_LABEL[t] ?? (t.startsWith('preview:') ? '预览' : t)
    }

    const openKey = (k: RightPanelTabKey) => { onOpenTab?.(k) }
    const terminalActive = activeKey === 'terminal' && !viewingHere
    const artifactActive = !!activeArtId && !!resolvedArtifact && !viewingHere
    const fileActive = !!fileInfo && !viewingHere
    const previewActive = !viewingHere && !!previewTab && activeKey.startsWith('preview:')

    // 概览按已认可的 V2（index.html:1499-1516 / CSS:394-415）：项目上下文 + 真实产物，不做启动器。
    // 字段缺失一律省略，⛔ 不造状态、不写 0、不遍历目录凑「项目文件总数」。
    const projectDescription = (mainProject as Project & { description?: string | null }).description?.trim()
    const recentArtifacts = [...deliverables]
      .sort((a, b) => (Date.parse(b.updatedAt ?? '') || 0) - (Date.parse(a.updatedAt ?? '') || 0))
      .slice(0, 5)

    const overviewNode = (
      <div className="right-overview">
        <div className="ro-project">
          <div className="ro-eyebrow">当前项目</div>
          <div className="ro-title">
            {mainProject.name || '未绑定项目'}
            {runActiveCount > 0 && <span className="ro-status">进行中</span>}
          </div>
          {projectDescription && <div className="ro-sub">{projectDescription}</div>}
        </div>
        <div className="ro-stat"><b>{deliverables.length}</b> 份产物</div>
        {deliverables.length === 0 ? (
          <div className="ro-empty">
            <span className="ro-empty-ico" aria-hidden="true">
              <svg width="14" height="14" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                <path d="M3 2h5l3 3v7H3z" />
                <path d="M8 2v3h3" />
              </svg>
            </span>
            <div>
              <b>本会话暂无产物</b>
              <span>运行任务后，报告与文件会出现在这里。</span>
            </div>
          </div>
        ) : (
          <div className="ro-recent" aria-label="最近产物">
            {recentArtifacts.map((a) => {
              const kind = artifactKindOf(a)
              const time = formatGroupTime(a.updatedAt)
              const size = a.directory ? '目录' : (a.sizeBytes != null ? formatFileSize(a.sizeBytes) : '')
              const meta = [time, size].filter(Boolean).join(' · ')
              return (
                <button
                  key={a.id}
                  type="button"
                  className="ro-recent-row"
                  onClick={() => onOpenArtifact?.(a)}
                  title={a.title}
                >
                  <span className="ro-recent-ico" aria-hidden="true">
                    {kind === 'dir'
                      ? <ArtifactKindIcon kind="dir" size={20} />
                      : <AttachFileIcon name={artifactIconName(a, kind)} size={20} />}
                  </span>
                  <span className="ro-recent-main">
                    <b>{a.title}</b>
                    {meta && <span>{meta}</span>}
                  </span>
                  <span className="ro-recent-kind">{ARTIFACT_KIND_LABEL[kind]}</span>
                </button>
              )
            })}
          </div>
        )}
        <button type="button" className="ro-quiet-link" onClick={() => openKey('projects')}>
          项目文件
          <svg width="12" height="12" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M3 7h8M8 4l3 3-3 3" />
          </svg>
        </button>
      </div>
    )

    // 概览 / 项目文件共用的小视图下拉（不挤顶部标签条；切换仍走统一标签状态）。
    const showViewSwitch = !viewingHere && (activeKey === 'overview' || activeKey === 'projects')
    const closeViewMenu = (el: HTMLElement) => el.closest('details')?.removeAttribute('open')
    const viewSwitchNode = showViewSwitch ? (
      <details
        className="rp-view-switch"
        onBlur={(e) => {
          if (!e.currentTarget.contains(e.relatedTarget as Node | null)) {
            e.currentTarget.removeAttribute('open')
          }
        }}
      >
        <summary className="rp-view-btn" aria-label="切换视图">
          <svg width="14" height="14" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <rect x="1.8" y="1.8" width="4.2" height="4.2" rx="1" />
            <rect x="8" y="1.8" width="4.2" height="4.2" rx="1" />
            <rect x="1.8" y="8" width="4.2" height="4.2" rx="1" />
            <rect x="8" y="8" width="4.2" height="4.2" rx="1" />
          </svg>
          <span>{activeKey === 'projects' ? '项目文件' : '概览'}</span>
          <svg width="11" height="11" viewBox="0 0 12 12" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M2.5 4.5L6 8l3.5-3.5" />
          </svg>
        </summary>
        <div className="rp-view-menu" role="menu" aria-label="切换视图">
          <button
            type="button"
            role="menuitemradio"
            aria-checked={activeKey === 'overview'}
            onClick={(e) => { closeViewMenu(e.currentTarget); openKey('overview') }}
          >
            <span className="rp-view-ico" aria-hidden="true">
              <svg width="14" height="14" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                <rect x="1.8" y="1.8" width="4.2" height="4.2" rx="1" />
                <rect x="8" y="1.8" width="4.2" height="4.2" rx="1" />
                <rect x="1.8" y="8" width="4.2" height="4.2" rx="1" />
                <rect x="8" y="8" width="4.2" height="4.2" rx="1" />
              </svg>
            </span>
            <span className="rp-view-main"><b>概览</b><small>项目上下文与最近产物</small></span>
            {activeKey === 'overview' && <span className="rp-view-check">✓</span>}
          </button>
          <button
            type="button"
            role="menuitemradio"
            aria-checked={activeKey === 'projects'}
            onClick={(e) => { closeViewMenu(e.currentTarget); openKey('projects') }}
          >
            <span className="rp-view-ico" aria-hidden="true">
              <svg width="14" height="14" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                <path d="M1.8 4.2c0-.7.5-1.2 1.2-1.2h2.3l1.2 1.5h4.1c.7 0 1.2.5 1.2 1.2v4.5c0 .7-.5 1.2-1.2 1.2H3c-.7 0-1.2-.5-1.2-1.2z" />
              </svg>
            </span>
            <span className="rp-view-main"><b>项目文件</b><small>浏览工作区目录与文件</small></span>
            {activeKey === 'projects' && <span className="rp-view-check">✓</span>}
          </button>
        </div>
      </details>
    ) : null

    // 新标签页（+）：现代浏览器设置页样式 —— 标题/说明/本地筛选/分组行；选择后直接激活真实面板。
    const gq = guideQuery.trim().toLowerCase()
    const guideHit = (g: typeof GUIDE_TABS[number]) =>
      !gq || g.label.toLowerCase().includes(gq) || g.desc.toLowerCase().includes(gq)
    const guideGroups = [
      { title: '内容与浏览', items: GUIDE_TABS.filter((g) => g.group === 'browse' && guideHit(g)) },
      { title: '执行与协作', items: GUIDE_TABS.filter((g) => g.group === 'work' && guideHit(g)) },
      { title: '工具', items: GUIDE_TABS.filter((g) => g.group === 'tools' && guideHit(g)) },
    ].filter((grp) => grp.items.length > 0)

    const guidePage = (
      <div className="guide-page">
        <div className="guide-head">
          <div className="guide-title">导航</div>
          <div className="guide-sub">选择一个面板开始；文件与产物会以标签页打开。</div>
        </div>
        <div className="guide-search">
          <Icon.Search size={12} />
          <input
            className="guide-search-input"
            type="text"
            value={guideQuery}
            onChange={(e) => setGuideQuery(e.target.value)}
            placeholder="搜索面板"
            aria-label="搜索面板"
          />
          {guideQuery && (
            <button
              type="button"
              className="guide-search-clear"
              onClick={() => setGuideQuery('')}
              aria-label="清除搜索"
            >×</button>
          )}
        </div>
        {guideGroups.length === 0 ? (
          <div className="guide-empty">没有匹配的面板</div>
        ) : guideGroups.map((grp) => (
          <div className="guide-group" key={grp.title}>
            <div className="guide-group-head">
              <div className="guide-group-title">{grp.title}</div>
              <span className="guide-group-count">{grp.items.length} 项</span>
            </div>
            <div className="guide-cards">
              {grp.items.map((g) => (
                <button
                  key={g.key}
                  type="button"
                  className="guide-row"
                  onClick={() => openKey(g.key)}
                  title={g.desc}
                >
                  <span className="guide-row-ico" aria-hidden="true">{GUIDE_ICONS[g.key]}</span>
                  <span className="guide-row-text">
                    <span className="guide-row-name">{g.label}</span>
                    <span className="guide-row-desc">{g.desc}</span>
                  </span>
                </button>
              ))}
            </div>
          </div>
        ))}
      </div>
    )

    return (
      <div className={`right right-drawer${drawerOpen ? ' open' : ''}${panelFullscreen ? ' right-fullscreen' : ''}${panelFullscreen || drawerW >= 560 ? ' right-drawer--wide' : ' right-drawer--narrow'}`}>
        <div className="right-drawer-resizer" onMouseDown={startDrawerResize} title="拖拽调整宽度" />
        <div className="right-drawer-tabs">
          {/* 顶栏：标签横滚从最左开始；+ 紧跟标签滚动区右侧；右固定「唯一扩大 / 侧栏开关」。
              左上导航图标已按用户 2026-12-08 裁定删除。⛔ 固定操作区绝不放进滚动容器。 */}
          <div className="right-tabs-scroll">
            {openKeys.map((t) => (
              <button
                key={t}
                type="button"
                className={`rtab${activeKey === t ? ' on' : ''}`}
                onClick={() => onOpenTab?.(t)}
                title={labelOf(t)}
              >
                <span className="rtab-label">{labelOf(t)}</span>
                {t === 'run' && runActiveCount > 0 && <span className="rt-badge">{runActiveCount}</span>}
                {t !== 'overview' && (
                  <span
                    className="rtab-x"
                    role="button"
                    aria-label={`关闭 ${labelOf(t)}`}
                    onClick={(e) => { e.stopPropagation(); onCloseTab?.(t) }}
                  >×</span>
                )}
              </button>
            ))}
          </div>
          <button
            type="button"
            className={`rtab rtab-plus${activeKey === 'guide' ? ' on' : ''}`}
            title="导航"
            aria-label="导航"
            onClick={() => { setGuideQuery(''); onOpenTab?.('guide') }}
          >+</button>
          <div className="right-tabs-actions">
            {/* [2026-12-08 唯一扩大] 产物专属「全屏查看」已删除：右上角只保留一个
                「全屏面板/还原面板」按钮（下方 panelFullscreen → .right-fullscreen）。
                html 的「在浏览器中打开」仍是显式外链动作，不属于预览通道。 */}
            {artifactActive && resolvedArtifact && artifactKindOf(resolvedArtifact) === 'html' && (
              <button
                type="button"
                className="right-tab-act"
                onClick={() => onOpenArtifactInBrowser?.(resolvedArtifact)}
                title="在浏览器中打开产物"
                aria-label="在浏览器中打开产物"
              >
                <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.6} strokeLinecap="round" strokeLinejoin="round">
                  <path d="M6.5 9.5a2.2 2.2 0 0 0 3.1 0l2-2a2.2 2.2 0 0 0-3.1-3.1L7.6 5.3" />
                  <path d="M9.5 6.5a2.2 2.2 0 0 0-3.1 0l-2 2a2.2 2.2 0 0 0 3.1 3.1l.9-.9" />
                </svg>
              </button>
            )}
            <button
              type="button"
              className="right-expand-toggle"
              data-expand-toggle="true"
              data-state={panelFullscreen ? 'restore' : 'expand'}
              aria-pressed={panelFullscreen}
              onClick={() => setPanelFullscreen((v) => !v)}
              title={panelFullscreen ? '还原面板' : '全屏面板'}
              aria-label={panelFullscreen ? '还原面板' : '全屏面板'}
            >
              <ExpandDiagonalIcon restore={panelFullscreen} />
            </button>
            {/* 最右「侧栏开关」= 原关闭能力（panel-right 图标替换多余 × 图标）；Esc 仍可关闭。 */}
            <button className="right-close" type="button" onClick={closeDrawer} title="关闭右栏" aria-label="关闭右栏">
              <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.5} strokeLinecap="round" strokeLinejoin="round">
                <rect x="2.2" y="3" width="11.6" height="10" rx="2" />
                <path d="M9.8 3v10M11.9 6h.01M11.9 8h.01M11.9 10h.01" />
              </svg>
            </button>
          </div>
        </div>
        {/* 终端要占满整个抽屉高度（xterm 自适应依赖容器真高度）→ 该 tab 去掉 body 的滚动与内边距 */}
        <div className={`right-drawer-body${terminalActive ? ' term-body' : ''}${artifactActive || fileActive || previewActive ? ' fill-body' : ''}`}>
          {/* 浏览器常驻挂载、非激活 hidden（2026-12-07）：切到功能 tab 再回来时地址/iframe 不丢。
              按会话 key 重挂，避免跨会话复用同一个 iframe。⛔ 不卸载，也不加 allow-same-origin。 */}
          <div className="right-browser-holder" hidden={activeKey !== 'browser' || !!viewingHere}>
            <BrowserTab key={activeSessionId ?? ''} />
          </div>
          {viewingHere ? (
            <AgentTranscriptView
              sessionId={activeSessionId}
              agentId={viewingHere.agentId}
              name={viewingHere.name}
              subtitle={viewingHere.subtitle}
              active={viewingHere.active}
              statusKind={viewingHere.kind}
              onBack={() => setViewing(null)}
              showToast={showToast}
              clientRef={socketClientRef}
            />
          ) : artifactActive && artifactTab ? artifactTab
            : previewActive && previewTab ? previewTab
            : fileActive && fileTab ? fileTab
            : activeKey === 'run' ? runSection
            : activeKey === 'browser' ? null
            : activeKey === 'terminal' ? (
              activeSessionId
                // key=sessionId：切会话必须重新挂载（清掉旧会话的 xterm 实例并重拉列表）
                ? <TerminalPanel key={activeSessionId} sessionId={activeSessionId} clientRef={socketClientRef} showToast={showToast} />
                : <div className="right-empty">请先打开一个会话</div>
            )
            : (
              // 内容级玻璃外壳：与运行 Tab 自带的 .run-tab 同一配方（24px + 22/20/18 + blur）。
              // ⛔ 运行 / 终端 / 资源标签 / 子代理详情各有壳或高度链，绝不双包。
              <div className={`rp-tab-panel${activeKey === 'projects' ? ' rp-tab-panel--projects' : ''}`}>
                {viewSwitchNode}
                {activeKey === 'guide' ? guidePage
                  : activeKey === 'overview' ? overviewNode
                  : activeKey === 'projects' ? projectsSection
                  : activeKey === 'files' ? filesSection
                  : activeKey === 'artifacts' ? artifactsSection
                  : activeKey === 'sources' ? sourcesSection
                  : activeKey === 'team' ? teamSection
                  : activeKey === 'todo' ? todoSection
                  : <div className="right-empty">暂无内容</div>}
              </div>
            )}
        </div>
      </div>
    )
  }

  return (
    <div className={`right${expandedView ? ' right-fullscreen' : ''}`}>
      {/* [2026-10-21] 图标轨贴**右边缘**（用户裁定）：导航在右、内容在左，VS Code 活动栏语义 */}
      <div className="right-rail">
        {/* 收起按钮放在**文件上方**（与其它图标同一列、同一个 rail 容器）；无边框无阴影 */}
        {onToggleCollapse && (
          <button
            className="right-rail-btn right-rail-collapse"
            onClick={onToggleCollapse}
            title="收起上下文面板"
            aria-label="收起上下文面板"
          >
            <svg viewBox="0 0 16 14" fill="none" width="15" height="14">
              <rect x="1.1" y="1.1" width="13.8" height="11.8" rx="2.6" stroke="currentColor" strokeWidth="1.35" />
              <line x1="10" y1="1.4" x2="10" y2="12.6" stroke="currentColor" strokeWidth="1.35" strokeLinecap="round" />
            </svg>
          </button>
        )}
        {tabs.includes('files') && (
          <button
            className={`right-rail-btn${shownTab === 'files' ? ' on' : ''}`}
            onClick={() => setRightTab('files')}
            title="文件"
            aria-label="文件"
          >
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5">
              <path d="M3 2.6h6.2L13 6.4V13a.8.8 0 0 1-.8.8H3.8a.8.8 0 0 1-.8-.8V3.4A.8.8 0 0 1 3.8 2.6Z" strokeLinejoin="round" />
              <path d="M9 2.8v3.8h3.8" strokeLinejoin="round" />
            </svg>
          </button>
        )}
        {tabs.includes('tasks') && (
          <button
            className={`right-rail-btn${shownTab === 'tasks' ? ' on' : ''}`}
            onClick={() => setRightTab('tasks')}
            title="任务"
            aria-label="任务"
          >
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5">
              <rect x="2.6" y="2.6" width="10.8" height="10.8" rx="2.2" />
              <path d="M5.4 8.2l1.7 1.7 3.5-3.6" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
          </button>
        )}
        {tabs.includes('projects') && (
          <button
            className={`right-rail-btn${shownTab === 'projects' ? ' on' : ''}`}
            onClick={() => setRightTab('projects')}
            title="项目"
            aria-label="项目"
          >
            <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5">
              <rect x="2.4" y="3.2" width="11.2" height="9.6" rx="1.8" />
              <path d="M2.4 6.2h11.2" strokeLinecap="round" />
            </svg>
          </button>
        )}
      </div>
      <div className="right-main">
        {viewingHere ? (
          <AgentTranscriptView
            sessionId={activeSessionId}
            agentId={viewingHere.agentId}
            name={viewingHere.name}
            subtitle={viewingHere.subtitle}
            active={viewingHere.active}
            statusKind={viewingHere.kind}
            onBack={() => { setViewing(null); setExpandedView(false) }}
            expanded={expandedView}
            onExpand={() => setExpandedView((v) => !v)}
            showToast={showToast}
            clientRef={socketClientRef}
          />
        ) : (
        <>
        <div className="right-title">
          <span>{tabTitle}</span>
          {tabCount > 0 && <span className="right-title-count">· {tabCount}</span>}
        </div>
        <div className="right-body">
        {shownTab === 'files' && filesSection}

        {shownTab === 'tasks' && (
          <>
            {teamSection}
            {todoSection}
            {subagentSection}
            {asyncSection}
            {scheduleSection}
            {workflowSection}
          </>
        )}

        {shownTab === 'projects' && projectsSection}
        </div>
        </>
        )}
      </div>
    </div>
  )
})
