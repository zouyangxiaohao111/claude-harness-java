import type { Client, IMessage, StompSubscription } from '@stomp/stompjs'
import { subscribeStream } from './socket'
import type { StreamEvent } from './types'

/**
 * 统一订阅注册器 —— 一个所有者（hook / 组件）持有一个 registry，所有 STOMP 订阅都经它登记。
 *
 * <p><b>WHY</b>：`/topic/sessions/{sid}/...` 订阅此前散落在 17 处、各自零散退订，
 * 会话切换时旧 sid 的 topic 只增不减（实测单连接累积 578 个 topic）⇒ broker 投递要遍历整张
 * 订阅表。把「建立 → 登记 → 退订」收口到一处，`disposeAll()` 一把清干净。
 *
 * <p>返回的句柄仍是 {@link StompSubscription}（`id` / `unsubscribe()`）—— 既有调用点
 * 存进 Map、随后 `sub.unsubscribe()` 的写法零改动；该句柄的 `unsubscribe()` 会同时从
 * 注册表里摘除，避免 `disposeAll()` 二次退订。
 */
export interface TopicRegistry {
  subscribe(client: Client, topic: string, handler: (msg: IMessage) => void): StompSubscription
  /** 同 {@link subscribeStream}，解析成 StreamEvent 后回调（仍纳入统一退订）。 */
  subscribeStream(client: Client, topic: string, handler: (evt: StreamEvent) => void): StompSubscription
  /** 逐个 try/catch 退订并清空（断连 / 切会话 / 卸载）。 */
  disposeAll(): void
  /** 当前登记数（诊断 / 测试用）。 */
  size(): number
}

export function createTopicRegistry(): TopicRegistry {
  const tracked = new Map<StompSubscription, StompSubscription>()
  const track = (raw: StompSubscription): StompSubscription => {
    const entry: StompSubscription = {
      id: raw.id,
      unsubscribe: () => {
        if (!tracked.delete(entry)) return
        try { raw.unsubscribe() } catch { /* 连接已失效 */ }
      },
    }
    tracked.set(entry, raw)
    return entry
  }
  return {
    subscribe(client, topic, handler) {
      return track(client.subscribe(topic, handler))
    },
    subscribeStream(client, topic, handler) {
      return track(subscribeStream(client, topic, handler))
    },
    disposeAll() {
      // ⚠️ 先取原始句柄再清表：走 entry.unsubscribe() 会因已摘除而提前 return，退不掉底层订阅。
      const raw = [...tracked.values()]
      tracked.clear()
      for (const sub of raw) {
        try { sub.unsubscribe() } catch { /* 连接已失效 */ }
      }
    },
    size() {
      return tracked.size
    },
  }
}