// @vitest-environment jsdom
import { beforeEach, describe, expect, it } from 'vitest'
import { useSubagentStore } from '../subagentStore'

/**
 * subagentStore · 子代理实时内容缓冲（{@code subagent_stream} 的落点）。
 *
 * <h2>WHY（规则九 · 意图而非行为）</h2>
 * <p>外部 CLI 的 transcript 只在<b>本轮结束时</b>整批落盘 ⇒ 运行中右栏是空的。后端新增
 * {@code subagent_stream}（kind=text/reasoning/tool，按 agentId 归属）后，前端必须有一处
 * 「按会话 + 子代理分区」的易失缓冲，让视图能实时长字；子代理一结束就要把缓冲丢掉，
 * 否则 transcript 落盘后同一段内容会被渲染两遍。
 *
 * <h2>RED（改坏哪条红）</h2>
 * <ul>
 *   <li>appendLive 不按 sessionId/agentId 分区 → 「两会话/两子代理互不串」红；</li>
 *   <li>终态 addActivity 不清实时缓冲 → 「终态清空」红（结束瞬间内容翻倍）；</li>
 *   <li>把 progress 也当终态清 → 「progress 不清」红（运行中内容被清空）。</li>
 * </ul>
 */
describe('subagentStore · 子代理实时内容（liveBySession）', () => {
  beforeEach(() => {
    localStorage.clear()
    useSubagentStore.setState({ sessionId: null, bySession: {}, liveBySession: {} })
  })

  it('text / reasoning 累加，tool 追加一张工具卡（含参数）；按 agentId 分区互不串', () => {
    const st = useSubagentStore.getState()
    st.appendLive('s1', 'a1', 'text', '你好')
    st.appendLive('s1', 'a1', 'text', '，世界')
    st.appendLive('s1', 'a1', 'reasoning', '先看目录')
    st.appendLive('s1', 'a1', 'tool', '{"command":"ls"}', 'Bash')
    st.appendLive('s1', 'a2', 'text', '另一个子代理')

    const live = useSubagentStore.getState().liveBySession
    expect(live['s1']['a1'].text).toBe('你好，世界')
    expect(live['s1']['a1'].reasoning).toBe('先看目录')
    expect(live['s1']['a1'].tools).toEqual([{ name: 'Bash', args: '{"command":"ls"}' }])
    expect(live['s1']['a2'].text).toBe('另一个子代理')
  })

  it('clearLive 按 agentId / 按会话两级清理；清不存在的键不炸、不改引用', () => {
    const st = useSubagentStore.getState()
    st.appendLive('s1', 'a1', 'text', 'x')
    st.appendLive('s1', 'a2', 'text', 'y')
    st.appendLive('s2', 'a1', 'text', 'z')

    useSubagentStore.getState().clearLive('s1', 'a1')
    let live = useSubagentStore.getState().liveBySession
    expect(live['s1']['a1']).toBeUndefined()
    expect(live['s1']['a2'].text).toBe('y')
    expect(live['s2']['a1'].text).toBe('z')

    const before = useSubagentStore.getState().liveBySession
    useSubagentStore.getState().clearLive('s1', '不存在')
    expect(useSubagentStore.getState().liveBySession).toBe(before)

    useSubagentStore.getState().clearLive('s1')
    live = useSubagentStore.getState().liveBySession
    expect(live['s1']).toBeUndefined()
    expect(live['s2']['a1'].text).toBe('z')
  })

  it('终态活动（done/failed/stopped）→ 清实时缓冲（transcript 为权威，避免渲染两遍）', () => {
    for (const type of ['done', 'failed', 'stopped'] as const) {
      useSubagentStore.setState({ sessionId: null, bySession: {}, liveBySession: {} })
      const st = useSubagentStore.getState()
      st.register('tu-1', 't-1', 'alice', 'local_agent', 's1')
      st.appendLive('s1', 't-1', 'text', '运行中的字')
      useSubagentStore.getState().addActivity('t-1', { type, text: '结束', ts: Date.now() }, 's1')
      expect(useSubagentStore.getState().liveBySession['s1']?.['t-1']).toBeUndefined()
    }
  })

  it('progress 活动不清实时缓冲（运行中内容必须留住）', () => {
    const st = useSubagentStore.getState()
    st.register('tu-1', 't-1', 'alice', 'local_agent', 's1')
    st.appendLive('s1', 't-1', 'text', '还在写')
    useSubagentStore.getState().addActivity('t-1', { type: 'progress', text: '工具中', ts: Date.now() }, 's1')
    expect(useSubagentStore.getState().liveBySession['s1']['t-1'].text).toBe('还在写')
  })

  it('实时缓冲不进 localStorage（刷新后由 transcript 恢复，不留陈旧半截内容）', () => {
    useSubagentStore.getState().register('tu-1', 't-1', 'alice', 'local_agent', 's1')
    useSubagentStore.getState().appendLive('s1', 't-1', 'text', '易失内容')
    expect(localStorage.getItem('nexusai-subagents') ?? '').not.toContain('易失内容')
  })
})