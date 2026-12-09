import type { BackgroundTaskDto } from '@/api/tasks'
import type { SubagentSummary } from '@/api/subagents'
import type { WorkflowRunDto } from '@/api/types'
import type { SubagentIdentity } from '@/stores/subagentStore'

/**
 * 「运行」tab 的统一行模型（纯函数 · 无 React/无 API）。
 *
 * <p>四路数据源字段不同名、状态值域不同：子代理 live 用 done、history 用 completed/incomplete、
 * workflow 用 killed、async 用 pending/killed。这里只做**真实字段归一**，不补 0、不造负责人、
 * 不按名字猜关联、不生成总步骤/百分比。
 */

export const RUN_ENDED_CAP = 5

export type RunTaskSource = 'subagent' | 'workflow' | 'async'
export type RunTaskStatus = 'running' | 'pending' | 'completed' | 'failed' | 'stopped' | 'incomplete' | 'unknown'
export type RunTaskFilter = 'all' | 'running' | 'ended'
export type RunStopKind = 'subagent' | 'workflow' | 'async'
/** 类型图标的语义种类；只由真实来源/真实 task.type 决定，不从描述文本猜。 */
export type RunTypeKind = 'agent' | 'workflow' | 'bash' | 'monitor' | 'generic'

export interface RunTaskRow {
  key: string
  source: RunTaskSource
  title: string
  typeLabel: string
  typeKind: RunTypeKind
  status: RunTaskStatus
  statusLabel: string
  /** 后端/事件给出的真实当前动作（缺失 = undefined，不补文案） */
  currentAction?: string
  /** 真实时间段推导出的耗时；无法确证（历史只有 createdAt 等）则不填 */
  durationMs?: number
  /** 真实 owner / agentId（缺失不补） */
  owner?: string
  /** workflow 当前阶段 */
  phase?: string
  /** workflow 已声明阶段数（只展示「N 步」，不是进度百分比） */
  steps?: number
  agentCount?: number
  toolCount?: number
  tokenCount?: number
  /** 排序锚（真实创建/开始时间；缺失为 0） */
  ts: number
  canViewConversation: boolean
  canViewDetail: boolean
  canStop: boolean
  stopKind?: RunStopKind
  liveSubagent?: SubagentIdentity
  historySubagent?: SubagentSummary
  workflow?: WorkflowRunDto
  asyncTask?: BackgroundTaskDto
}

export interface RunModelInput {
  liveSubagents: SubagentIdentity[]
  historySubagents: SubagentSummary[]
  workflowRuns: WorkflowRunDto[]
  asyncTasks: BackgroundTaskDto[]
}

export interface RunSummary {
  all: number
  /** 运行中 + 等待执行（pending 是真实等待态，归活跃但不做人工「待处理」） */
  active: number
  ended: number
}

export const RUN_STATUS_LABEL: Record<RunTaskStatus, string> = {
  running: '运行中',
  pending: '等待执行',
  completed: '已完成',
  failed: '失败',
  stopped: '已停止',
  incomplete: '未收尾',
  unknown: '未知',
}

const ASYNC_TYPE_LABEL: Record<string, string> = {
  local_bash: '异步命令',
  local_agent: '异步子代理',
  in_process_teammate: '异步队友',
  remote_agent: '异步远程代理',
  local_workflow: '异步 Workflow',
  monitor: '监控',
  monitor_mcp: 'MCP 监控',
}

/**
 * 后台任务类型 → 展示标签 + 图标种类。
 *
 * <p>只认后端 {@link BackgroundTaskDto.type} 真实值；未知/缺失一律「后台任务」，
 * ⛔ 不用 description 文本猜 Agent/Bash（描述可能是“npm run build”但 type 未必 local_bash）。
 */
const ASYNC_TYPE_META: Record<string, { label: string; kind: RunTypeKind }> = {
  local_bash: { label: '后台命令 · Bash', kind: 'bash' },
  local_agent: { label: '子代理 · Agent', kind: 'agent' },
  in_process_teammate: { label: '队友 · Agent', kind: 'agent' },
  remote_agent: { label: '远程代理 · Agent', kind: 'agent' },
  local_workflow: { label: '工作流 · Workflow', kind: 'workflow' },
  monitor: { label: '监控 · Monitor', kind: 'monitor' },
  monitor_mcp: { label: 'MCP 监控 · Monitor', kind: 'monitor' },
}

const UNKNOWN_ASYNC_TYPE = { label: '后台任务', kind: 'generic' as const }

/**
 * 实时 taskId（UUID）→ transcript 键 a+16hex。
 *
 * <p>与 RightPanel 既有规则同构：子代理 async 路径 taskId === agentId（UUID），
 * 磁盘 transcript 文件名使用 `'a' + UUID 前 16 hex`。只对标准 UUID 归一，非 UUID 返回 null（不猜）。
 */
export function transcriptKeyOf(taskId: string | null | undefined): string | null {
  if (!taskId) return null
  const m = /^([0-9a-fA-F]{8})-([0-9a-fA-F]{4})-([0-9a-fA-F]{4})-([0-9a-fA-F]{4})-[0-9a-fA-F]{12}$/
    .exec(taskId)
  return m ? `a${(m[1] + m[2] + m[3]).toLowerCase()}` : null
}

export function isActiveRunStatus(status: RunTaskStatus): boolean {
  return status === 'running' || status === 'pending'
}

function normalizeSubagentStatus(status: string | null | undefined): RunTaskStatus {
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

function normalizeWorkflowStatus(status: WorkflowRunDto['status']): RunTaskStatus {
  switch (status) {
    case 'running': return 'running'
    case 'completed': return 'completed'
    case 'failed': return 'failed'
    case 'killed': return 'stopped'
  }
}

function normalizeAsyncStatus(status: string): RunTaskStatus {
  switch (status) {
    case 'pending': return 'pending'
    case 'running': return 'running'
    case 'completed': return 'completed'
    case 'failed': return 'failed'
    case 'killed': return 'stopped'
    default: return 'unknown'
  }
}

function subagentDuration(id: SubagentIdentity, now: number): number | undefined {
  const start = id.activities[0]?.ts
  if (!start || start <= 0) return undefined
  // restored = 冷启动 localStorage 恢复、尚无实时事件佐证 ⇒ 不启用本地计时（既有规则）
  if (id.status === 'running' && id.restored) return undefined
  const end = id.status === 'running'
    ? now
    : id.activities[id.activities.length - 1]?.ts
  if (!end || end < start) return undefined
  return end - start
}

function workflowDuration(run: WorkflowRunDto, now: number): number | undefined {
  if (!run.startedAt || run.startedAt <= 0) return undefined
  const end = run.status === 'running' ? now : run.updatedAt
  if (!end || end < run.startedAt) return undefined
  return end - run.startedAt
}

function asyncDuration(task: BackgroundTaskDto, now: number): number | undefined {
  if (!task.startTime || task.startTime <= 0) return undefined
  const active = task.status === 'running' || task.status === 'pending'
  const end = active ? now : task.endTime
  if (end == null || end < task.startTime) return undefined
  return end - task.startTime
}

function liveRow(id: SubagentIdentity, now: number): RunTaskRow {
  const status = normalizeSubagentStatus(id.status)
  return {
    key: `subagent:l:${id.taskId ?? id.name}`,
    source: 'subagent',
    title: id.name || '子代理',
    typeLabel: '子代理 · Agent',
    typeKind: 'agent',
    status,
    statusLabel: RUN_STATUS_LABEL[status],
    currentAction: id.currentTool ?? undefined,
    durationMs: subagentDuration(id, now),
    ts: id.activities[0]?.ts ?? 0,
    canViewConversation: !!(id.taskId || id.name),
    canViewDetail: false,
    canStop: status === 'running' && !!id.taskId,
    stopKind: status === 'running' && id.taskId ? 'subagent' : undefined,
    liveSubagent: id,
  }
}

function historyRow(h: SubagentSummary): RunTaskRow {
  const status = normalizeSubagentStatus(h.status)
  return {
    key: `subagent:h:${h.agentId}`,
    source: 'subagent',
    title: h.description || h.agentType || h.agentId,
    typeLabel: '子代理 · Agent',
    typeKind: 'agent',
    status,
    statusLabel: RUN_STATUS_LABEL[status],
    ts: h.createdAt ?? 0,
    canViewConversation: true,
    canViewDetail: false,
    canStop: false,
    historySubagent: h,
  }
}

function workflowRow(run: WorkflowRunDto, now: number): RunTaskRow {
  const status = normalizeWorkflowStatus(run.status)
  const agents = run.agents ?? []
  const toolCount = agents.reduce((sum, a) => sum + (a.toolCount ?? 0), 0)
  const tokenCount = agents.reduce((sum, a) => sum + (a.tokenCount ?? 0), 0)
  return {
    key: `workflow:${run.runId}`,
    source: 'workflow',
    title: run.workflowName,
    typeLabel: '工作流 · Workflow',
    typeKind: 'workflow',
    status,
    statusLabel: RUN_STATUS_LABEL[status],
    currentAction: run.currentPhase ? `阶段 ${run.currentPhase}` : undefined,
    durationMs: workflowDuration(run, now),
    phase: run.currentPhase ?? undefined,
    steps: run.declaredPhases?.length || run.phases?.length || undefined,
    agentCount: run.agentCount,
    toolCount,
    tokenCount,
    ts: run.startedAt ?? 0,
    canViewConversation: false,
    canViewDetail: true,
    canStop: status === 'running',
    stopKind: status === 'running' ? 'workflow' : undefined,
    workflow: run,
  }
}

function asyncRow(task: BackgroundTaskDto, now: number): RunTaskRow {
  const status = normalizeAsyncStatus(task.status)
  const typeMeta = ASYNC_TYPE_META[task.type] ?? UNKNOWN_ASYNC_TYPE
  return {
    key: `async:${task.id}`,
    source: 'async',
    title: task.description || ASYNC_TYPE_LABEL[task.type] || '后台任务',
    typeLabel: typeMeta.label,
    typeKind: typeMeta.kind,
    status,
    statusLabel: RUN_STATUS_LABEL[status],
    currentAction: task.activity ?? undefined,
    durationMs: asyncDuration(task, now),
    owner: task.ownerName ?? task.agentId ?? undefined,
    ts: task.startTime ?? 0,
    canViewConversation: false,
    canViewDetail: true,
    canStop: isActiveRunStatus(status),
    stopKind: isActiveRunStatus(status) ? 'async' : undefined,
    asyncTask: task,
  }
}

function isSubagentAsyncType(type: string): boolean {
  return type === 'local_agent' || type === 'in_process_teammate' || type === 'remote_agent'
}

/**
 * 四路数据 → 去重后的统一行。
 *
 * <p>去重依据只有明确 ID：
 * <ul>
 *   <li>live 身份：taskId（缺失回落 name，复刻既有行为）；</li>
 *   <li>live ↔ history：taskId 本身或 transcriptKeyOf(taskId) === history.agentId；</li>
 *   <li>async 子代理 ↔ live：async.id === live.taskId；</li>
 *   <li>async 子代理 ↔ history：async.id === history.agentId，或 transcriptKeyOf(async.id) === history.agentId。</li>
 * </ul>
 * 不按 description/name 相似合并：无明确关联就保留两条，各自 typeLabel 说明来源。
 */
export function buildRunRows(input: RunModelInput, now = Date.now()): RunTaskRow[] {
  const rows: RunTaskRow[] = []
  const liveById = new Map<string, RunTaskRow>()
  const historyByAgent = new Map<string, RunTaskRow>()
  const liveKeys = new Set<string>()
  const liveTranscriptKeys = new Set<string>()

  for (const id of input.liveSubagents) {
    const dedupeKey = id.taskId ?? id.name
    if (liveKeys.has(dedupeKey)) continue
    liveKeys.add(dedupeKey)
    const row = liveRow(id, now)
    rows.push(row)
    if (id.taskId) {
      liveById.set(id.taskId, row)
      const transcript = transcriptKeyOf(id.taskId)
      if (transcript) liveTranscriptKeys.add(transcript)
    }
  }

  for (const h of input.historySubagents) {
    if (!h.agentId) continue
    // 明确 ID 去重：①taskId 本身（真实 local_agent 的 taskId 就是 a+16hex，transcriptKeyOf 对它返回 null）；
    // ②UUID taskId 的 transcript 别名（a+16hex）。⛔ 不按 name/description 相似合并。
    if (liveById.has(h.agentId) || liveTranscriptKeys.has(h.agentId) || historyByAgent.has(h.agentId)) continue
    const row = historyRow(h)
    rows.push(row)
    historyByAgent.set(h.agentId, row)
  }

  for (const run of input.workflowRuns) {
    rows.push(workflowRow(run, now))
  }

  for (const task of input.asyncTasks) {
    // 前台同步任务已在对话工具卡展示（与 AsyncTasksPanel 的既有过滤同源）
    if (task.isBackgrounded === false) continue
    if (!isSubagentAsyncType(task.type)) {
      rows.push(asyncRow(task, now))
      continue
    }

    const liveTarget = liveById.get(task.id)
    const transcript = transcriptKeyOf(task.id)
    // async.id 本身就是真实 taskId：可能直接等于 history.agentId（a+16hex，transcriptKeyOf 返回 null）。
    const historyTarget = (transcript ? historyByAgent.get(transcript) : undefined) ?? historyByAgent.get(task.id)
    const target = liveTarget ?? historyTarget
    if (!target) {
      rows.push(asyncRow(task, now))
      continue
    }

    // 明确同一任务：保留子代理入口，异步数据只补充当前动作/耗时；不另出一行。
    target.asyncTask = task
    if (!target.durationMs) target.durationMs = asyncDuration(task, now)
    if (!target.currentAction) target.currentAction = task.activity ?? undefined
    if (!target.owner) target.owner = task.ownerName ?? task.agentId ?? undefined
    if (!liveTarget) {
      // 历史状态是磁盘末行推断；有 REST 任务态时以 REST 为权威补正。
      target.status = normalizeAsyncStatus(task.status)
      target.statusLabel = RUN_STATUS_LABEL[target.status]
    }
    if (isActiveRunStatus(target.status)) {
      target.canStop = true
      target.stopKind = liveTarget ? 'subagent' : 'async'
    }
  }

  return sortRunRows(rows)
}

/** 活跃优先（running → pending → ended）；同档按真实时间倒序，key 兜底保证刷新不乱跳。 */
export function sortRunRows(rows: RunTaskRow[]): RunTaskRow[] {
  const rank = (row: RunTaskRow) => row.status === 'running' ? 0 : row.status === 'pending' ? 1 : 2
  return [...rows].sort((a, b) => {
    const byRank = rank(a) - rank(b)
    if (byRank !== 0) return byRank
    const byTime = b.ts - a.ts
    if (byTime !== 0) return byTime
    return a.key.localeCompare(b.key)
  })
}

export function summarizeRunRows(rows: RunTaskRow[]): RunSummary {
  let active = 0
  for (const row of rows) if (isActiveRunStatus(row.status)) active += 1
  return { all: rows.length, active, ended: rows.length - active }
}

/**
 * 筛选 + 已结束截断（活跃永远全显示）。
 * `over` 始终表示被折叠的已结束条数，便于「查看更多（还有 N）/收起」在展开态仍可收起。
 */
export function selectRunRows(
  rows: RunTaskRow[],
  filter: RunTaskFilter,
  showAllEnded: boolean,
  cap = RUN_ENDED_CAP,
): { shown: RunTaskRow[]; over: number } {
  const filtered = filter === 'all'
    ? rows
    : filter === 'running'
      ? rows.filter((row) => isActiveRunStatus(row.status))
      : rows.filter((row) => !isActiveRunStatus(row.status))
  const endedCount = filtered.filter((row) => !isActiveRunStatus(row.status)).length
  const over = cap > 0 ? Math.max(0, endedCount - cap) : 0
  if (over === 0 || showAllEnded) return { shown: filtered, over }

  let budget = cap
  const shown: RunTaskRow[] = []
  for (const row of filtered) {
    if (isActiveRunStatus(row.status) || budget > 0) {
      shown.push(row)
      if (!isActiveRunStatus(row.status)) budget -= 1
    }
  }
  return { shown, over }
}

/** 卡片耗时文案：真实 durationMs 才显示；不把缺失写成 0。 */
export function formatRunDuration(ms: number | undefined): string | null {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return null
  if (ms < 1000) return `${ms}ms`
  if (ms < 60_000) return `${(ms / 1000).toFixed(1)}s`
  const seconds = Math.floor(ms / 1000)
  return `${Math.floor(seconds / 60)}m ${seconds % 60}s`
}