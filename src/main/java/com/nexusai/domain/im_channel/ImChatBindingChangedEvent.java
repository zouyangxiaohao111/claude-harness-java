package com.nexusai.domain.im_channel;

/**
 * 聊天 ↔ 任务 接线发生变化（新增绑定 / 改接 / 解绑）。
 *
 * <p>为什么要事件：{@code im_chat.bound_session_id} 是<b>跨窗口共享</b>的产品事实，
 * 界面（左栏「IM 会话」、输入框渠道选择器的「已被 xx 占用」）必须立刻看到新归属。
 * 只靠发起动作的组件自己重拉，会让另一个窗口/另一个页面一直显示旧绑定。
 *
 * <p>由 {@code ImChatService} 在写库成功后发布；{@code eventbus.ws} 的 notifier
 * 负责转成 STOMP 事件推给前端（不在这里直接依赖 WebSocket，保持 domain 层干净）。
 *
 * @param chatId            im_chat.id
 * @param chatName          给人看的名字（peerName / peerId）
 * @param instanceId        渠道实例 id（前端据此刷新渠道入口状态）
 * @param sessionId         新的归属会话；解绑时为 null
 * @param previousSessionId 变化前的归属会话；新增绑定时可能为 null
 * @param action            bind | unbind
 */
public record ImChatBindingChangedEvent(
        String chatId,
        String chatName,
        String instanceId,
        String sessionId,
        String previousSessionId,
        String action) {
}