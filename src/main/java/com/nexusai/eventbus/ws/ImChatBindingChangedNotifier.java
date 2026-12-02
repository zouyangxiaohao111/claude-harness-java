package com.nexusai.eventbus.ws;

import com.nexusai.domain.im_channel.ImChatBindingChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把 {@link ImChatBindingChangedEvent} 推成 STOMP 事件（{@code /topic/im/chats}）。
 *
 * <p><b>为什么用全局 topic</b>：聊天目录不属于某一个会话 —— 改接时新旧两个会话、
 * 以及没打开任何会话的窗口都要看到变化。全局一条订阅最省：前端收到后重拉
 * {@code GET /im/chats}（列表为权威口径，事件只负责「踢一脚」）。
 *
 * <p><b>为什么不给模型注入提醒</b>：{@code SendUserMessage} 每次执行都实时读
 * {@code im_chat.bound_session_id} 再发，绑定一改下一次调用自动生效；模型不需要记住归属。
 * 额外注入 system-reminder 只会污染历史、白占上下文（CC 也无此通知）。
 *
 * <p>载荷形如：
 * <pre>{@code
 * { "type": "im.chat.binding.changed", "chatId": "imch-xxx", "chatName": "张三",
 *   "instanceId": "imc-xxx", "sessionId": "sess-B", "previousSessionId": "sess-A",
 *   "action": "bind", "ts": 1764... }
 * }</pre>
 *
 * <p><b>失败不伪装</b>：STOMP 模板缺失 / 发送异常 → warn 日志，不抛给调用方
 * （接线已经写库成功，推送只是通知；前端切页/下次操作会重拉）。
 */
@Component
public class ImChatBindingChangedNotifier {

    private static final Logger log = LoggerFactory.getLogger(ImChatBindingChangedNotifier.class);

    /** 前端订阅目的地（全局一条）。 */
    public static final String TOPIC = "/topic/im/chats";

    private final ObjectProvider<SimpMessagingTemplate> templates;

    public ImChatBindingChangedNotifier(ObjectProvider<SimpMessagingTemplate> templates) {
        this.templates = templates;
    }

    @EventListener
    public void onBindingChanged(ImChatBindingChangedEvent event) {
        if (event == null || event.chatId() == null || event.chatId().isBlank()) {
            return;
        }
        SimpMessagingTemplate template = templates == null ? null : templates.getIfAvailable();
        if (template == null) {
            log.warn("[ImChatBindingChangedNotifier] STOMP 模板不可用，跳过推送 chat={} action={}",
                    event.chatId(), event.action());
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "im.chat.binding.changed");
        payload.put("chatId", event.chatId());
        payload.put("chatName", event.chatName());
        payload.put("instanceId", event.instanceId());
        payload.put("sessionId", event.sessionId());
        payload.put("previousSessionId", event.previousSessionId());
        payload.put("action", event.action());
        payload.put("ts", Instant.now().toEpochMilli());
        try {
            template.convertAndSend(TOPIC, payload);
            if (log.isDebugEnabled()) {
                log.debug("[ImChatBindingChangedNotifier] 推送 chat={} action={} session={} prev={}",
                        event.chatId(), event.action(), event.sessionId(), event.previousSessionId());
            }
        } catch (RuntimeException e) {
            log.warn("[ImChatBindingChangedNotifier] 推送失败（不影响接线结果）chat={} err={}",
                    event.chatId(), e.toString());
        }
    }
}