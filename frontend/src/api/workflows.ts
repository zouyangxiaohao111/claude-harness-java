/**
 * Workflow 运行 REST 端点封装
 * 对应 nexusai-backend WorkflowController
 */
import { api } from './rest'
import type { WorkflowRunDto } from './types'

/**
 * 最近一次 listRuns 记录的活动会话 ID：
 * 供未显式传 sessionId 的 getRun/killRun 调用（如 RightPanel）自动带上当前 activeSessionId。
 */
let currentSessionId: string | null = null

function withSessionQuery(path: string, sessionId?: string | null): string {
  const sid = sessionId !== undefined ? sessionId : currentSessionId
  return sid ? `${path}?sessionId=${encodeURIComponent(sid)}` : path
}

export const workflowApi = {
  /**
   * run 列表（按 updatedAt 降序）。
   *
   * <p>必须带 sessionId：后端按该会话归属严格过滤；sessionId 为空返回空列表。
   */
  listRuns: (sessionId?: string | null) => {
    currentSessionId = sessionId ?? null
    return api<WorkflowRunDto[]>(withSessionQuery('/workflows/runs', sessionId))
  },
  /** 单个 run 详情（带上当前 activeSessionId 校验归属 · 未命中/跨会话/旧 run → 404） */
  getRun: (runId: string, sessionId?: string | null) =>
    api<WorkflowRunDto>(withSessionQuery(`/workflows/runs/${encodeURIComponent(runId)}`, sessionId)),
  /** 停止 workflow run（带上当前 activeSessionId 校验归属 · 未命中/跨会话/旧 run → 404） */
  killRun: (runId: string, sessionId?: string | null) =>
    api<{ success: boolean }>(withSessionQuery(`/workflows/runs/${encodeURIComponent(runId)}/kill`, sessionId), { method: 'POST' }),
}
