import { describe, expect, it } from 'vitest'
import type { BackgroundTaskDto } from '@/api/tasks'
import type { SubagentSummary } from '@/api/subagents'
import type { WorkflowRunDto } from '@/api/types'
import type { SubagentIdentity } from '@/stores/subagentStore'
import {
  buildRunRows,
  formatRunDuration,
  isActiveRunStatus,
  selectRunRows,
  summarizeRunRows,
} from '@/components/right/runTaskModel'

const TASK_ID = '01234567-89ab-cdef-0123-456789abcdef'
const AGENT_HEX = 'a0123456789abcdef'

function live(over: Partial<SubagentIdentity> = {}): SubagentIdentity {
  return {
    name: 'alice',
    color: '#000',
    taskType: 'local_agent',
    taskId: TASK_ID,
    status: 'running',
    activities: [{ type: 'start', text: 'start', ts: 1_000 }],
    ...over,
  }
}

function history(over: Partial<SubagentSummary> = {}): SubagentSummary {
  return {
    agentId: AGENT_HEX,
    agentType: 'local_agent',
    description: 'alice',
    status: 'completed',
    createdAt: 2_000,
    ...over,
  }
}

function workflow(over: Partial<WorkflowRunDto> = {}): WorkflowRunDto {
  return {
    runId: 'w1',
    workflowName: '巡检编排',
    status: 'running',
    phases: [],
    declaredPhases: ['采集', '分析'],
    currentPhase: '采集',
    agents: [{ id: 1, label: '采集员', phase: '采集', status: 'running', toolCount: 2, tokenCount: 1200 }],
    agentCount: 1,
    startedAt: 1_000,
    updatedAt: 4_000,
    ...over,
  }
}

function task(over: Partial<BackgroundTaskDto> = {}): BackgroundTaskDto {
  return {
    id: 't1',
    type: 'local_bash',
    status: 'running',
    description: 'npm run build',
    startTime: 1_000,
    isBackgrounded: true,
    ...over,
  }
}

describe('runTaskModel · 真实状态与字段归一', () => {
  it('四路状态值域归一并保留真实标签；pending = 等待执行', () => {
    const rows = buildRunRows({
      liveSubagents: [live({ status: 'done', activities: [
        { type: 'start', text: 'start', ts: 1_000 },
        { type: 'done', text: 'done', ts: 4_000 },
      ] })],
      historySubagents: [],
      workflowRuns: [workflow({ status: 'killed' })],
      asyncTasks: [task({ status: 'pending' })],
    }, 10_000)

    const byKey = new Map(rows.map((row) => [row.key, row]))
    expect(byKey.get(`subagent:l:${TASK_ID}`)?.status).toBe('completed')
    expect(byKey.get('workflow:w1')?.status).toBe('stopped')
    expect(byKey.get('async:t1')?.status).toBe('pending')
    expect(byKey.get('async:t1')?.statusLabel).toBe('等待执行')
    expect(byKey.get('async:t1')?.stopKind).toBe('async')
  })

  it('unknown/incomplete 保守归已结束，不误算活跃', () => {
    const rows = buildRunRows({
      liveSubagents: [],
      historySubagents: [
        history({ agentId: 'h1', status: 'mystery' }),
        history({ agentId: 'h2', status: 'incomplete' }),
      ],
      workflowRuns: [],
      asyncTasks: [],
    })
    expect(rows.map((row) => row.status)).toEqual(['unknown', 'incomplete'])
    expect(rows.every((row) => !isActiveRunStatus(row.status))).toBe(true)
    expect(summarizeRunRows(rows)).toEqual({ all: 2, active: 0, ended: 2 })
    expect(selectRunRows(rows, 'running', false).shown).toEqual([])
  })

  it('只显示可确证的耗时/步骤：运行中 restored 不造时长，workflow 只给 N 步不画百分比', () => {
    const rows = buildRunRows({
      liveSubagents: [live({ restored: true })],
      historySubagents: [],
      workflowRuns: [workflow()],
      asyncTasks: [task({ status: 'completed', startTime: 1_000, endTime: 4_000 })],
    }, 10_000)

    const liveRow = rows.find((row) => row.key === `subagent:l:${TASK_ID}`)!
    expect(liveRow.durationMs).toBeUndefined()
    const workflowRow = rows.find((row) => row.key === 'workflow:w1')!
    expect(workflowRow.steps).toBe(2)
    expect(workflowRow.durationMs).toBe(9_000)
    expect(workflowRow.statusLabel).toBe('运行中')
    const asyncRow = rows.find((row) => row.key === 'async:t1')!
    expect(asyncRow.durationMs).toBe(3_000)
    expect(formatRunDuration(asyncRow.durationMs)).toBe('3.0s')
  })
})

describe('runTaskModel · 去重与稳定排序', () => {
  it('真实 a+16hex taskId：live 与 history 同一 ID 只出一行（incomplete/unknown/completed 都不落最近结束）', () => {
    // 实测 taskId 就是 a+16hex（registerTask: id=aaf779438f0ffb28a），transcriptKeyOf 返回 null；
    // 旧实现只按 transcript 别名去重 ⇒ history 行漏排 ⇒ 同一子代理「运行中」+「最近结束」两行。
    for (const status of ['incomplete', 'unknown', 'completed'] as const) {
      const rows = buildRunRows({
        liveSubagents: [live({ taskId: AGENT_HEX })],
        historySubagents: [history({ agentId: AGENT_HEX, status })],
        workflowRuns: [],
        asyncTasks: [],
      })
      expect(rows, `history.status=${status} 时仍只能一行`).toHaveLength(1)
      expect(rows[0].key).toBe(`subagent:l:${AGENT_HEX}`)
      expect(rows[0].status, '真实运行态优先，不被磁盘历史覆盖').toBe('running')
      expect(isActiveRunStatus(rows[0].status)).toBe(true)
      expect(rows[0].historySubagent).toBeUndefined()
      expect(selectRunRows(rows, 'ended', false).shown).toEqual([])
    }
  })

  it('async.id 直接等于 history.agentId（a+16hex）时合并为一行，以 REST 真实状态为准', () => {
    const rows = buildRunRows({
      liveSubagents: [],
      historySubagents: [history({ agentId: AGENT_HEX, status: 'unknown' })],
      workflowRuns: [],
      asyncTasks: [task({ id: AGENT_HEX, type: 'local_agent', status: 'running', description: 'alice' })],
    })
    expect(rows).toHaveLength(1)
    expect(rows[0].source).toBe('subagent')
    expect(rows[0].status).toBe('running')
    expect(rows[0].asyncTask?.id).toBe(AGENT_HEX)
    expect(rows[0].historySubagent?.agentId).toBe(AGENT_HEX)
  })

  it('live UUID 与 history a+16hex 归一，只出一行且用实时状态', () => {
    const rows = buildRunRows({
      liveSubagents: [live()],
      historySubagents: [history({ status: 'unknown' })],
      workflowRuns: [],
      asyncTasks: [],
    })
    expect(rows).toHaveLength(1)
    expect(rows[0].key).toBe(`subagent:l:${TASK_ID}`)
    expect(rows[0].status).toBe('running')
    expect(rows[0].historySubagent).toBeUndefined()
  })

  it('local_agent 异步只按明确 taskId 合并；同描述不同 id 保留两条并各自说明类型', () => {
    const merged = buildRunRows({
      liveSubagents: [live({ taskId: 'task-1' })],
      historySubagents: [],
      workflowRuns: [],
      asyncTasks: [task({ id: 'task-1', type: 'local_agent', description: 'alice' })],
    })
    expect(merged).toHaveLength(1)
    expect(merged[0].source).toBe('subagent')
    expect(merged[0].canViewConversation).toBe(true)
    expect(merged[0].asyncTask?.id).toBe('task-1')

    const separate = buildRunRows({
      liveSubagents: [live({ taskId: 'task-1' })],
      historySubagents: [],
      workflowRuns: [],
      asyncTasks: [task({ id: 'task-2', type: 'local_agent', description: 'alice' })],
    })
    expect(separate).toHaveLength(2)
    expect(separate.find((row) => row.key === 'async:task-2')?.typeLabel).toBe('子代理 · Agent')
  })

  it('活跃优先，同档按真实时间倒序，key 兜底稳定', () => {
    const rows = buildRunRows({
      liveSubagents: [
        live({ taskId: 'r1', name: 'old', activities: [{ type: 'start', text: 'start', ts: 100 }] }),
        live({ taskId: 'r2', name: 'new', activities: [{ type: 'start', text: 'start', ts: 200 }] }),
      ],
      historySubagents: [],
      workflowRuns: [],
      asyncTasks: [task({ id: 'p1', status: 'pending', startTime: 50 })],
    })
    expect(rows.map((row) => row.key)).toEqual([
      `subagent:l:r2`,
      `subagent:l:r1`,
      'async:p1',
    ])
  })
})

describe('runTaskModel · 类型标签只认真实字段', () => {
  const rows = buildRunRows({
    liveSubagents: [live()],
    historySubagents: [history({ agentId: 'h1' })],
    workflowRuns: [workflow()],
    asyncTasks: [
      task({ id: 'a', type: 'local_bash' }),
      task({ id: 'b', type: 'local_agent' }),
      task({ id: 'c', type: 'in_process_teammate' }),
      task({ id: 'd', type: 'remote_agent' }),
      task({ id: 'e', type: 'local_workflow' }),
      task({ id: 'f', type: 'monitor' }),
      task({ id: 'g', type: 'monitor_mcp' }),
      task({ id: 'h', type: 'mystery', description: 'npm run build' }),
      task({ id: 'i', type: 'local_bash', status: 'mystery' }),
    ],
  })
  const row = (key: string) => rows.find((r) => r.key === key)!

  it('subagent / workflow 用人类可辨标签，状态标签仍独立', () => {
    expect(row(`subagent:l:${TASK_ID}`).typeLabel).toBe('子代理 · Agent')
    expect(row(`subagent:l:${TASK_ID}`).typeKind).toBe('agent')
    expect(row('subagent:h:h1').typeLabel).toBe('子代理 · Agent')
    expect(row('workflow:w1').typeLabel).toBe('工作流 · Workflow')
    expect(row('workflow:w1').typeKind).toBe('workflow')
    expect(row('workflow:w1').statusLabel).toBe('运行中')
  })

  it('async 按真实 type 映射；local_bash 才标 Bash', () => {
    expect(row('async:a').typeLabel).toBe('后台命令 · Bash')
    expect(row('async:a').typeKind).toBe('bash')
    expect(row('async:b').typeLabel).toBe('子代理 · Agent')
    expect(row('async:c').typeLabel).toBe('队友 · Agent')
    expect(row('async:d').typeLabel).toBe('远程代理 · Agent')
    expect(row('async:e').typeLabel).toBe('工作流 · Workflow')
    expect(row('async:f').typeLabel).toBe('监控 · Monitor')
    expect(row('async:g').typeLabel).toBe('MCP 监控 · Monitor')
    expect(row('async:b').typeLabel).not.toContain('Bash')
  })

  it('unknown type 回落「后台任务」，不拿 description 猜 Agent/Bash；状态未知不影响真实类型', () => {
    expect(row('async:h').typeLabel).toBe('后台任务')
    expect(row('async:h').typeKind).toBe('generic')
    expect(row('async:h').typeLabel).not.toContain('Bash')
    expect(row('async:h').typeLabel).not.toContain('Agent')
    expect(row('async:i').status).toBe('unknown')
    expect(row('async:i').typeLabel).toBe('后台命令 · Bash')
  })
})

describe('runTaskModel · 统计 / 已结束 5 条 / 收起', () => {
  const rows = buildRunRows({
    liveSubagents: [live()],
    historySubagents: Array.from({ length: 7 }, (_, i) =>
      history({ agentId: `h${i}`, description: `done-${i}`, createdAt: 1000 + i })),
    workflowRuns: [],
    asyncTasks: [],
  })

  it('统计按去重后真实条目', () => {
    expect(summarizeRunRows(rows)).toEqual({ all: 8, active: 1, ended: 7 })
  })

  it('默认只出 5 条已结束，活跃不截断；展开后全出且仍可收起', () => {
    const collapsed = selectRunRows(rows, 'all', false)
    expect(collapsed.shown).toHaveLength(6)
    expect(collapsed.shown.filter((row) => isActiveRunStatus(row.status))).toHaveLength(1)
    expect(collapsed.over).toBe(2)

    const expanded = selectRunRows(rows, 'all', true)
    expect(expanded.shown).toHaveLength(8)
    expect(expanded.over, '展开态仍需 over>0 才能显示「收起」').toBe(2)

    const ended = selectRunRows(rows, 'ended', false)
    expect(ended.shown).toHaveLength(5)
    expect(ended.over).toBe(2)

    const running = selectRunRows(rows, 'running', false)
    expect(running.shown).toHaveLength(1)
    expect(running.over).toBe(0)
  })
})