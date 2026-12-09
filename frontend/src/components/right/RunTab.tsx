import { useMemo, useState, type ReactNode } from 'react'
import type { Schedule, WorkflowRunDto } from '@/api/types'
import { Icon } from '@/icons'
import {
  RUN_ENDED_CAP,
  isActiveRunStatus,
  summarizeRunRows,
  type RunTaskFilter,
  type RunTaskRow,
  type RunTaskSource,
  type RunTypeKind,
} from './runTaskModel'

export interface RunTabProps {
  rows: RunTaskRow[]
  /** 定时计划是独立小区：不是运行任务，不参与筛选/活跃计数 */
  schedules: Schedule[]
  schedulesLoading: boolean
  expandedWorkflowId?: string | null
  workflowDetail?: WorkflowRunDto | null
  onViewSubagent: (row: RunTaskRow) => void
  onToggleWorkflowDetail: (runId: string) => void
  onViewAsyncDetail: (taskId: string) => void
  onStopSubagent: (row: RunTaskRow) => void
  onStopWorkflow: (runId: string) => void
  onStopAsync: (taskId: string) => void
  onStopAllAsync: () => void
  onViewSchedule: (schedule: Schedule) => void
  onAddSchedule: () => void
  /**
   * 受控筛选态（可选）。省略 = 组件内部 state（独立使用 / 现有测试同一行为）。
   *
   * <p>WHY 需要受控：RightPanel 在「查看对话」时整段卸载 RunTab（三目替换），
   * 内部 state 会随卸载丢失；提升到 RightPanel 才能「返回后仍是全部 / 查看更多仍展开」。
   */
  filter?: RunTaskFilter
  onFilterChange?: (filter: RunTaskFilter) => void
  showAllEnded?: boolean
  onShowAllEndedChange?: (show: boolean) => void
}

/** 用户裁定顺序：进行中 / 全部 / 已结束，初始停在进行中。 */
const FILTERS: { key: RunTaskFilter; label: string }[] = [
  { key: 'running', label: '进行中' },
  { key: 'all', label: '全部' },
  { key: 'ended', label: '已结束' },
]

function subagentIcon() {
  return (
    <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth={1.45} aria-hidden="true">
      <circle cx="8" cy="5.3" r="2.2" />
      <path d="M3.8 13.2c.4-2.5 1.9-4 4.2-4s3.8 1.5 4.2 4" strokeLinecap="round" />
    </svg>
  )
}

function typeGlyph(kind: RunTypeKind): ReactNode {
  if (kind === 'agent') return subagentIcon()
  if (kind === 'workflow') return <Icon.ListLines size={14} />
  if (kind === 'bash') return <Icon.ModelList size={14} />
  if (kind === 'monitor') return <Icon.PlanMode size={12} />
  return <Icon.Box size={14} />
}

function sourceLabelClass(source: RunTaskSource): string {
  return source
}

/** 真实耗时的中文文案；缺失/非法不补 0。 */
function formatDurationLabel(ms: number | undefined): string | null {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return null
  if (ms < 1000) return `${Math.round(ms)} 毫秒`
  const totalSeconds = Math.floor(ms / 1000)
  if (totalSeconds < 60) return `${totalSeconds} 秒`
  const minutes = Math.floor(totalSeconds / 60)
  const seconds = totalSeconds % 60
  if (minutes < 60) return seconds ? `${minutes} 分 ${seconds} 秒` : `${minutes} 分`
  const hours = Math.floor(minutes / 60)
  const restMinutes = minutes % 60
  return restMinutes ? `${hours} 小时 ${restMinutes} 分` : `${hours} 小时`
}

/** 真实时间戳（epoch millis）→ 今天只显示时分，其它日期带日期；无效返回 null。 */
function formatClock(ts: number | undefined): string | null {
  if (ts == null || !Number.isFinite(ts) || ts <= 0) return null
  const date = new Date(ts)
  if (Number.isNaN(date.getTime())) return null
  const now = new Date()
  const hh = String(date.getHours()).padStart(2, '0')
  const mm = String(date.getMinutes()).padStart(2, '0')
  const sameDay =
    date.getFullYear() === now.getFullYear() &&
    date.getMonth() === now.getMonth() &&
    date.getDate() === now.getDate()
  return sameDay ? `${hh}:${mm}` : `${date.getMonth() + 1}/${date.getDate()} ${hh}:${mm}`
}

function scheduleCadence(sc: Schedule): string {
  if (sc.kind === 'cron') return sc.cron ? `Cron ${sc.cron}` : 'Cron'
  if (sc.kind === 'once') return sc.runAt ? `单次 ${sc.runAt}` : '单次（未设置时间）'
  return sc.intervalSeconds != null ? `每 ${sc.intervalSeconds} 秒` : '间隔未设置'
}

function scheduleStatus(sc: Schedule): { label: string; cls: 'completed' | 'failed' | 'unknown' } {
  if (sc.lastRunStatus === 'ok' || sc.lastRunStatus === 'success') return { label: '正常', cls: 'completed' }
  if (sc.lastRunStatus === 'error') return { label: '异常', cls: 'failed' }
  return { label: '未运行', cls: 'unknown' }
}

function fmtTokens(n: number): string {
  return n >= 1000 ? `${(n / 1000).toFixed(1)}k` : String(n)
}

function summarizeJson(value: unknown): string {
  if (value == null) return ''
  const s = typeof value === 'string' ? value : JSON.stringify(value)
  return s && s.length > 80 ? `${s.slice(0, 80)}…` : (s ?? '')
}

function WorkflowExpanded({ row, detail }: { row: RunTaskRow; detail?: WorkflowRunDto | null }) {
  const run = row.workflow
  if (!run) return null
  const effective = detail && detail.runId === run.runId ? detail : run
  const phases = effective.phases ?? []
  const agents = effective.agents ?? []
  return (
    <div className="run-workflow-detail">
      {phases.length > 0 && (
        <div className="run-workflow-phases">
          {phases.map((phase, i) => (
            <div key={`${phase.title}-${i}`} className={`run-workflow-phase ${phase.status === 'done' ? 'done' : 'running'}`}>
              <span className="run-workflow-phase-dot" aria-hidden="true">{phase.status === 'done' ? '✓' : '●'}</span>
              <span>{phase.title}</span>
            </div>
          ))}
        </div>
      )}
      {agents.length > 0 && (
        <div className="run-workflow-agents">
          {agents.map((agent) => (
            <div key={agent.id} className="run-workflow-agent">
              <span className={`run-workflow-agent-dot ${agent.status === 'done' ? 'done' : 'running'}`} />
              <span className="run-workflow-agent-label">{agent.label ?? 'agent'}</span>
              {agent.phase && <span className="run-workflow-agent-phase">{agent.phase}</span>}
              <span className="run-workflow-agent-count">
                {agent.toolCount ? `tools ${agent.toolCount}` : ''}
                {agent.tokenCount ? ` · ${fmtTokens(agent.tokenCount)}` : ''}
              </span>
            </div>
          ))}
        </div>
      )}
      {effective.returnValue !== undefined && (
        <div className="run-workflow-return">返回：{summarizeJson(effective.returnValue)}</div>
      )}
      {effective.status === 'failed' && effective.error && <div className="run-workflow-error">✗ {effective.error}</div>}
      {phases.length === 0 && agents.length === 0 && effective.returnValue === undefined && !effective.error && (
        <div className="run-workflow-empty">暂无更细的阶段/agent 数据</div>
      )}
    </div>
  )
}

interface RunCardProps {
  row: RunTaskRow
  /** 首张活跃卡只做视觉突出，不声明优先级/当前专注。 */
  focus: boolean
  expanded: boolean
  workflowDetail?: WorkflowRunDto | null
  onViewSubagent: (row: RunTaskRow) => void
  onToggleWorkflowDetail: (runId: string) => void
  onViewAsyncDetail: (taskId: string) => void
  onStopRow: (row: RunTaskRow) => void
}

function RunCard({
  row,
  focus,
  expanded,
  workflowDetail,
  onViewSubagent,
  onToggleWorkflowDetail,
  onViewAsyncDetail,
  onStopRow,
}: RunCardProps) {
  const duration = formatDurationLabel(row.durationMs)
  const active = isActiveRunStatus(row.status)
  const meta: { key: string; text: string }[] = []
  if (row.steps != null && row.steps > 0) meta.push({ key: 'steps', text: `${row.steps} 步` })
  if (row.agentCount != null) meta.push({ key: 'agents', text: `${row.agentCount} agents` })
  if (row.toolCount != null && row.toolCount > 0) meta.push({ key: 'tools', text: `工具 ${row.toolCount}` })
  if (row.tokenCount != null && row.tokenCount > 0) meta.push({ key: 'tokens', text: `tokens ${fmtTokens(row.tokenCount)}` })
  if (row.owner) meta.push({ key: 'owner', text: `负责人 ${row.owner}` })

  return (
    <article
      className={`run-card ${row.status}${focus ? ' focus' : ''}${expanded ? ' expanded' : ''}`}
      aria-label={`${row.title} · ${row.statusLabel}`}
    >
      <div className="run-card-top">
        <span className={`run-type-icon ${sourceLabelClass(row.source)}`} aria-hidden="true">{typeGlyph(row.typeKind)}</span>
        <div className="run-card-main">
          <div className="run-card-title" title={row.title}>{row.title}</div>
          <div className="run-card-sub">
            <span className="run-type-chip">{row.typeLabel}</span>
            <span className={`run-status ${row.status}`}>{row.statusLabel}</span>
          </div>
        </div>
        {duration && (
          <span className="run-duration">
            {active ? '已运行' : '耗时'} {duration}
          </span>
        )}
      </div>

      {row.currentAction && (
        <div className="run-now-action">
          {row.status === 'running' && <span className="run-spinner" aria-hidden="true" />}
          <span>{row.currentAction}</span>
        </div>
      )}

      {meta.length > 0 && (
        <div className="run-card-meta">
          {meta.map((item) => (
            <span key={item.key} className="run-meta-item">{item.text}</span>
          ))}
        </div>
      )}

      <div className="run-card-actions">
        {row.canViewConversation && (
          <button type="button" className="run-action run-action-conversation" onClick={() => onViewSubagent(row)}>
            查看对话
          </button>
        )}
        {row.canViewDetail && row.source === 'workflow' && row.workflow && (
          <button type="button" className="run-action run-action-detail" onClick={() => onToggleWorkflowDetail(row.workflow!.runId)}>
            {expanded ? '收起详情' : '查看详情'}
          </button>
        )}
        {row.canViewDetail && row.source === 'async' && row.asyncTask && (
          <button type="button" className="run-action run-action-detail" onClick={() => onViewAsyncDetail(row.asyncTask!.id)}>
            查看详情
          </button>
        )}
        {row.canStop && (
          <button type="button" className="run-action run-action-stop" onClick={() => onStopRow(row)}>
            停止
          </button>
        )}
      </div>

      {expanded && <WorkflowExpanded row={row} detail={workflowDetail} />}
    </article>
  )
}

interface EndedCardProps {
  row: RunTaskRow
  expanded: boolean
  workflowDetail?: WorkflowRunDto | null
  onViewSubagent: (row: RunTaskRow) => void
  onToggleWorkflowDetail: (runId: string) => void
  onViewAsyncDetail: (taskId: string) => void
}

/** 结束任务：与活跃卡同样是一张独立轻玻璃卡，而不是共享容器里的分隔行。 */
function EndedCard({
  row,
  expanded,
  workflowDetail,
  onViewSubagent,
  onToggleWorkflowDetail,
  onViewAsyncDetail,
}: EndedCardProps) {
  const duration = formatDurationLabel(row.durationMs)
  const time = formatClock(row.ts)
  return (
    <li className={`run-ended-card ${row.status}`} data-status={row.status}>
      <div className="run-ended-card-top">
        <span className={`run-type-icon ${sourceLabelClass(row.source)}`} aria-hidden="true">{typeGlyph(row.typeKind)}</span>
        <div className="run-ended-main">
          <div className="run-ended-title" title={row.title}>{row.title}</div>
          <div className="run-ended-meta">
            <span className="run-type-chip">{row.typeLabel}</span>
            <span className={`run-status ${row.status}`}>{row.statusLabel}</span>
            {time && <span className="run-ended-time">{time}</span>}
          </div>
        </div>
        {duration && <span className="run-ended-dur">耗时 {duration}</span>}
      </div>
      <div className="run-ended-actions">
        {row.canViewConversation && (
          <button type="button" className="run-ended-action" onClick={() => onViewSubagent(row)}>
            查看对话
          </button>
        )}
        {row.canViewDetail && row.source === 'workflow' && row.workflow && (
          <button type="button" className="run-ended-action" onClick={() => onToggleWorkflowDetail(row.workflow!.runId)}>
            {expanded ? '收起' : '详情'}
          </button>
        )}
        {row.canViewDetail && row.source === 'async' && row.asyncTask && (
          <button type="button" className="run-ended-action" onClick={() => onViewAsyncDetail(row.asyncTask!.id)}>
            详情
          </button>
        )}
      </div>
      {expanded && <WorkflowExpanded row={row} detail={workflowDetail} />}
    </li>
  )
}

/**
 * 「运行」tab：以“正在做什么”为中心的静态列表（纯展示）。
 *
 * <p>不持有任何轮询、不调用 API；四路数据由 RightPanel 原位置采集后传入。
 * 活跃任务按真实时间排序后单卡突出 + 同时进行；结束任务同样各自独立成卡，
 * 全局默认 5 条并可展开。定时计划用原生 details 折叠，不计入筛选/活跃。
 */
export function RunTab({
  rows,
  schedules,
  schedulesLoading,
  expandedWorkflowId,
  workflowDetail,
  onViewSubagent,
  onToggleWorkflowDetail,
  onViewAsyncDetail,
  onStopSubagent,
  onStopWorkflow,
  onStopAsync,
  onStopAllAsync,
  onViewSchedule,
  onAddSchedule,
  filter: filterProp,
  onFilterChange,
  showAllEnded: showAllEndedProp,
  onShowAllEndedChange,
}: RunTabProps) {
  // 未受控时保留原行为；受控时真实状态在 RightPanel（跨「查看对话」卸载仍保留）。
  const [innerFilter, setInnerFilter] = useState<RunTaskFilter>('running')
  const [innerShowAllEnded, setInnerShowAllEnded] = useState(false)
  const filter = filterProp ?? innerFilter
  const showAllEnded = showAllEndedProp ?? innerShowAllEnded

  const summary = useMemo(() => summarizeRunRows(rows), [rows])
  const activeRows = useMemo(() => rows.filter((row) => isActiveRunStatus(row.status)), [rows])
  const endedRows = useMemo(() => rows.filter((row) => !isActiveRunStatus(row.status)), [rows])
  const asyncActiveCount = useMemo(
    () => rows.filter((row) => isActiveRunStatus(row.status) && (row.source === 'async' || row.asyncTask)).length,
    [rows],
  )

  const showActive = filter !== 'ended'
  // 空闲时仍展示最近结束，避免“进行中”页只剩一大片空白（用户裁定）。
  const showEnded = filter !== 'running' || activeRows.length === 0
  const shownEnded = showAllEnded ? endedRows : endedRows.slice(0, RUN_ENDED_CAP)
  const endedOver = Math.max(0, endedRows.length - RUN_ENDED_CAP)

  const changeFilter = (next: RunTaskFilter) => {
    if (onFilterChange) onFilterChange(next)
    else setInnerFilter(next)
    // 换筛选同时收起到默认 5 条（受控/非受控都走同一语义）
    if (onShowAllEndedChange) onShowAllEndedChange(false)
    else setInnerShowAllEnded(false)
  }

  const stopRow = (row: RunTaskRow) => {
    if (!row.canStop || !row.stopKind) return
    if (row.stopKind === 'subagent') onStopSubagent(row)
    else if (row.stopKind === 'workflow' && row.workflow) onStopWorkflow(row.workflow.runId)
    else if (row.stopKind === 'async' && row.asyncTask) onStopAsync(row.asyncTask.id)
  }

  const isWorkflowExpanded = (row: RunTaskRow) =>
    row.source === 'workflow' && !!row.workflow && expandedWorkflowId === row.workflow.runId

  return (
    <div className="run-tab">
      <header className="run-tab-head">
        <div className="run-tab-head-main">
          <h2 className="run-tab-heading">运行</h2>
          <p className="run-tab-hint">按正在做的事排序，子代理、Workflow 与后台任务放在一起。</p>
        </div>
        <div className="run-tab-head-side">
          <div className="run-tab-counts">
            <span className="run-count running">
              <span className="run-count-dot" aria-hidden="true" />
              {summary.active} 进行中
            </span>
            <span className="run-count ended">{summary.ended} 已结束</span>
          </div>
          {asyncActiveCount > 0 && (
            <button
              type="button"
              className="run-stop-all"
              onClick={() => {
                if (confirm('停止当前会话全部异步任务？')) onStopAllAsync()
              }}
            >
              停止全部
            </button>
          )}
        </div>
      </header>

      <div className="run-filter" role="group" aria-label="运行任务筛选">
        {FILTERS.map((item) => {
          const count = item.key === 'all' ? summary.all : item.key === 'running' ? summary.active : summary.ended
          return (
            <button
              key={item.key}
              type="button"
              className="run-filter-btn"
              aria-pressed={filter === item.key}
              onClick={() => changeFilter(item.key)}
            >
              {item.label} <span>{count}</span>
            </button>
          )
        })}
      </div>

      {showActive && (
        <section className="run-active-block" aria-labelledby="run-active-heading">
          <div className="run-sec-head">
            <h3 className="run-sec-title" id="run-active-heading">正在做什么</h3>
            <span className="run-sec-meta">
              {activeRows.length > 0 ? (
                <>
                  <span className="run-live-dot" aria-hidden="true" />
                  {activeRows.length} 项进行中
                </>
              ) : (
                '空闲'
              )}
            </span>
          </div>

          {activeRows.length === 0 ? (
            <div className="run-empty-active">
              <span className="run-empty-ico" aria-hidden="true"><Icon.CheckBadge size={16} /></span>
              <div>
                <div className="run-empty-title">现在没有正在运行的任务</div>
                <div className="run-empty-sub">
                  {endedRows.length > 0
                    ? `最近结束的 ${endedRows.length} 条已保留在下方，可随时查看。`
                    : '有任务时会显示在这里。'}
                </div>
              </div>
            </div>
          ) : (
            <>
              <RunCard
                row={activeRows[0]}
                focus
                expanded={isWorkflowExpanded(activeRows[0])}
                workflowDetail={workflowDetail}
                onViewSubagent={onViewSubagent}
                onToggleWorkflowDetail={onToggleWorkflowDetail}
                onViewAsyncDetail={onViewAsyncDetail}
                onStopRow={stopRow}
              />
              {activeRows.length > 1 && (
                <>
                  <div className="run-also-head">同时进行</div>
                  <div className="run-active-list">
                    {activeRows.slice(1).map((row) => (
                      <RunCard
                        key={row.key}
                        row={row}
                        focus={false}
                        expanded={isWorkflowExpanded(row)}
                        workflowDetail={workflowDetail}
                        onViewSubagent={onViewSubagent}
                        onToggleWorkflowDetail={onToggleWorkflowDetail}
                        onViewAsyncDetail={onViewAsyncDetail}
                        onStopRow={stopRow}
                      />
                    ))}
                  </div>
                </>
              )}
            </>
          )}
        </section>
      )}

      {showEnded && (
        <section className="run-ended-block" aria-labelledby="run-ended-heading">
          <div className="run-sec-head">
            <h3 className="run-sec-title" id="run-ended-heading">最近结束</h3>
            <span className="run-sec-meta">{endedRows.length > 0 ? `共 ${endedRows.length} 条` : '暂无'}</span>
          </div>
          <div className="run-ended-wrap">
            {endedRows.length === 0 ? (
              <div className="run-ended-empty">还没有结束的任务</div>
            ) : (
              <ul className="run-ended-list">
                {shownEnded.map((row) => (
                  <EndedCard
                    key={row.key}
                    row={row}
                    expanded={isWorkflowExpanded(row)}
                    workflowDetail={workflowDetail}
                    onViewSubagent={onViewSubagent}
                    onToggleWorkflowDetail={onToggleWorkflowDetail}
                    onViewAsyncDetail={onViewAsyncDetail}
                  />
                ))}
              </ul>
            )}
          </div>
          {endedOver > 0 && (
            <button type="button" className="run-ended-more" onClick={() => {
              const next = !showAllEnded
              if (onShowAllEndedChange) onShowAllEndedChange(next)
              else setInnerShowAllEnded(next)
            }}>
              {showAllEnded ? '收起' : `查看更多（还有 ${endedOver} 条）`}
            </button>
          )}
        </section>
      )}

      <details className="run-schedule" aria-label="定时计划">
        <summary className="run-schedule-summary">
          <span className="run-schedule-ico" aria-hidden="true"><Icon.Clock size={14} /></span>
          <span className="run-schedule-main">
            <span className="run-schedule-title">定时计划</span>
            <span className="run-schedule-hint">不计入运行任务，展开查看</span>
          </span>
          <span className="run-schedule-count" aria-label={`定时计划 ${schedules.length} 条`}>{schedules.length}</span>
          <span className="run-schedule-chev" aria-hidden="true"><Icon.ChevronDown size={14} /></span>
        </summary>
        <div className="run-schedule-body">
          <div className="run-schedule-tools">
            <button type="button" className="run-schedule-add" onClick={onAddSchedule}>
              <Icon.Plus size={12} /> 添加定时计划
            </button>
          </div>
          {schedulesLoading ? (
            <div className="run-schedule-empty">加载中…</div>
          ) : schedules.length === 0 ? (
            <div className="run-schedule-empty">暂无定时计划</div>
          ) : (
            schedules.map((sc) => {
              const state = scheduleStatus(sc)
              return (
                <div key={sc.id} className="run-schedule-row">
                  <span className={`run-schedule-dot ${state.cls}`} aria-hidden="true" />
                  <div className="run-schedule-row-main">
                    <div className="run-schedule-name" title={sc.name}>{sc.name}</div>
                    <div className="run-schedule-sub">
                      <span className="run-type-chip" style={{ flex: 'none' }}>定时计划</span>
                      <span>·</span>
                      <span>{scheduleCadence(sc)}</span>
                      <span>·</span>
                      <span>{sc.lastRunAt ? `上次 ${sc.lastRunAt}` : '从未运行'}</span>
                    </div>
                  </div>
                  <span className={`run-status ${state.cls}`}>{state.label}</span>
                  <button type="button" className="run-ended-action" onClick={() => onViewSchedule(sc)}>
                    详情
                  </button>
                </div>
              )
            })
          )}
        </div>
      </details>
    </div>
  )
}