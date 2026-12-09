// @vitest-environment jsdom
import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { BackgroundTaskDto } from '@/api/tasks'

/**
 * AsyncTasksPanel headless：统一 RunTab 必须拿到同一份 2s 轮询结果，
 * 且“查看详情”仍打开原详情弹窗；不得另起一套列表数据。
 */

const listMock = vi.hoisted(() => vi.fn())

vi.mock('@/api/tasks', () => ({
  tasksApi: { list: listMock, killTask: vi.fn(), stopAllTasks: vi.fn(), background: vi.fn(), backgroundAll: vi.fn() },
}))

import { AsyncTasksPanel } from '@/components/right/AsyncTasksPanel'

const SID = 'sess-headless'
const SID_B = 'sess-headless-b'

function dto(id = 't1', description = 'npm run build', status: BackgroundTaskDto['status'] = 'running'): BackgroundTaskDto {
  return {
    id, type: 'local_bash', status, description,
    startTime: Date.now(), isBackgrounded: true,
  }
}

function deferred<T>(): { promise: Promise<T>; resolve: (v: T) => void; reject: (e: unknown) => void } {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

async function flush(ms = 0): Promise<void> {
  await act(async () => { await new Promise((r) => setTimeout(r, ms)) })
}

describe('AsyncTasksPanel · headless 供统一 RunTab 复用', () => {
  let container: HTMLDivElement
  let root: Root

  beforeEach(() => {
    ;(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true
    localStorage.clear()
    listMock.mockReset()
    listMock.mockResolvedValue([dto()])
    container = document.createElement('div')
    document.body.appendChild(container)
    root = createRoot(container)
  })

  afterEach(() => {
    act(() => { root.unmount() })
    container.remove()
  })

  it('上报真实任务清单但不渲染自身列表；受控详情打开原弹窗并可关闭', async () => {
    const onTasksChange = vi.fn()
    const onDetailClose = vi.fn()
    await act(async () => {
      root.render(
        <AsyncTasksPanel
          activeSessionId={SID}
          showToast={() => {}}
          headless
          onTasksChange={onTasksChange}
          taskDetailId="t1"
          onDetailClose={onDetailClose}
        />,
      )
    })
    await flush()

    expect(container.querySelector('.todo-rows'), 'headless 不得再渲染旧列表').toBeNull()
    expect(onTasksChange).toHaveBeenCalled()
    const calls = onTasksChange.mock.calls
    const last = calls[calls.length - 1]?.[0] as BackgroundTaskDto[]
    expect(last.map((t) => t.id)).toEqual(['t1'])
    expect(container.querySelector('.task-detail')!.textContent).toContain('npm run build')

    act(() => {
      container.querySelector('.sam-close')!.dispatchEvent(new MouseEvent('click', { bubbles: true }))
    })
    expect(onDetailClose).toHaveBeenCalledTimes(1)
    expect(container.querySelector('.task-detail')).toBeNull()
  })

  it('A 请求挂起 → 切 B → B 返回后 A 晚到不得回灌旧任务', async () => {
    const a = deferred<BackgroundTaskDto[]>()
    const b = deferred<BackgroundTaskDto[]>()
    listMock.mockImplementation((sid: string) => {
      if (sid === SID) return a.promise
      if (sid === SID_B) return b.promise
      return Promise.resolve([])
    })
    const onTasksChange = vi.fn()
    const render = (sid: string) => root.render(
      <AsyncTasksPanel activeSessionId={sid} showToast={() => {}} headless onTasksChange={onTasksChange} />,
    )

    await act(async () => { render(SID) })
    await flush()
    await act(async () => { render(SID_B) })
    await flush()

    await act(async () => { b.resolve([dto('b1', 'B task')]) })
    await flush()
    const afterB = onTasksChange.mock.calls.length
    expect((onTasksChange.mock.calls[afterB - 1]?.[0] as BackgroundTaskDto[]).map((t) => t.id)).toEqual(['b1'])

    await act(async () => { a.resolve([dto('a1', 'A task')]) })
    await flush()
    expect(onTasksChange.mock.calls.length, 'A 旧响应不得再触发通知').toBe(afterB)
    const last = onTasksChange.mock.calls[afterB - 1]?.[0] as BackgroundTaskDto[]
    expect(last.map((t) => t.id), 'B 的任务不得被 A 旧响应覆盖').toEqual(['b1'])
  })

  it('切 B 后 B 请求失败，A 晚到也不能露出 A', async () => {
    const a = deferred<BackgroundTaskDto[]>()
    listMock.mockImplementation((sid: string) => sid === SID ? a.promise : Promise.reject(new Error('B failed')))
    const onTasksChange = vi.fn()
    const render = (sid: string) => root.render(
      <AsyncTasksPanel activeSessionId={sid} showToast={() => {}} headless onTasksChange={onTasksChange} />,
    )

    await act(async () => { render(SID) })
    await flush()
    await act(async () => { render(SID_B) })
    await flush()

    await act(async () => { a.resolve([dto('a1', 'A task')]) })
    await flush()
    const calls = onTasksChange.mock.calls
    const last = calls[calls.length - 1]?.[0] as BackgroundTaskDto[]
    expect(last.map((t) => t.id), 'B 失败时不得展示 A 的旧任务').toEqual([])
  })

  it('同一会话轮询失败保留现列表，不清空也不通知空清单', async () => {
    listMock.mockResolvedValueOnce([dto('t1', 'keep me')]).mockRejectedValue(new Error('refresh failed'))
    const onTasksChange = vi.fn()
    const render = (reloadToken: number) => root.render(
      <AsyncTasksPanel
        activeSessionId={SID} showToast={() => {}} headless
        onTasksChange={onTasksChange} reloadToken={reloadToken}
      />,
    )

    await act(async () => { render(0) })
    await flush()
    const afterFirst = onTasksChange.mock.calls.length
    expect((onTasksChange.mock.calls[afterFirst - 1]?.[0] as BackgroundTaskDto[]).map((t) => t.id)).toEqual(['t1'])

    await act(async () => { render(1) })
    await flush()
    expect(onTasksChange.mock.calls.length, '失败不应通知空清单').toBe(afterFirst)
    const last = onTasksChange.mock.calls[afterFirst - 1]?.[0] as BackgroundTaskDto[]
    expect(last.map((t) => t.id), '同会话刷新失败必须保留现列表').toEqual(['t1'])
  })
})