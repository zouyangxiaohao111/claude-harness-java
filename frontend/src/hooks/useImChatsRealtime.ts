import { useEffect, useRef } from 'react'
import type { Client, StompSubscription } from '@stomp/stompjs'
import { onSocketConnect, subscribeStream } from '@/api/socket'

/**
 * IM 聊天接线变化 topic（全局一条）。
 *
 * <p>后端在 {@code im_chat.bound_session_id} 变化时推
 * {@code im.chat.binding.changed}（见 ImChatBindingChangedNotifier）。
 * 聊天目录不属于某一个会话 —— 改接时新旧会话、以及没打开会话的窗口都要看到，
 * 所以用全局 topic 而不是 {@code /topic/sessions/{sid}}。
 */
export const IM_CHATS_TOPIC = '/topic/im/chats'

type ClientRef = { current: Client | null }

/**
 * 订阅「聊天接线变化」并在事件到达时执行回调。
 *
 * <p>回调通常就是重拉 {@code GET /im/chats}：事件只负责「踢一脚」，列表是权威口径
 * （与产物推送同一范式，避免两处各自解析出不同状态）。
 *
 * <p>STOMP simple broker 不持久 ⇒ 重连后由调用方自己的切页/启动拉取兜底，本 hook 不补拉。
 */
export function useImChatsRealtime(clientRef: ClientRef, onChanged: () => void): void {
  const cbRef = useRef(onChanged)
  useEffect(() => {
    cbRef.current = onChanged
  }, [onChanged])

  useEffect(() => {
    let sub: StompSubscription | null = null
    let attached: Client | null = null

    const attach = () => {
      const client = clientRef.current
      if (!client?.connected) return
      if (sub && attached === client) return
      try {
        sub?.unsubscribe()
      } catch {
        /* 旧连接已失效 */
      }
      sub = null
      attached = null
      try {
        sub = subscribeStream(client, IM_CHATS_TOPIC, () => cbRef.current())
        attached = client
      } catch {
        sub = null
      }
    }

    const off = onSocketConnect(attach)
    attach()
    return () => {
      off()
      try {
        sub?.unsubscribe()
      } catch {
        /* 已断开 */
      }
      sub = null
    }
  }, [clientRef])
}