package com.nexusai.application.agent.subagent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * s15 Agent MessageBus · s17 P1-2 idle_poll 依赖 · 对齐 CC utils/swarm/inProcessRunner.ts
 *   (CC 无 services/team 目录下的消息总线文件, 原注释误述对齐对象, 见探查 mailbox-inprocess P3-3).
 *
 * <p>CC inProcessRunner 是进程内 teammate 轮询模型 (lead ↔ teammate). 教学版简化:
 * <ul>
 *   <li>单进程内 in-memory mailbox (无跨进程/网络)</li>
 *   <li>每个 agent 一条 inbox (Deque&lt;InboxMessage&gt;)</li>
 *   <li>send() 推入收件人 inbox, receive() 拉取</li>
 *   <li>poll() 带 timeout 非阻塞检查</li>
 * </ul>
 *
 * <p>本类解锁 s17 P1-2 (idle_poll 5s 轮询 inbox + task) + P1-5 (idle_notification 发送).
 *
 * <h2>CC inProcessRunner.ts 锚点</h2>
 * <pre>
 *   sendToAgent(targetId, message)        → inbox.push(message)   (inProcessRunner.ts:743 轮询模型)
 *   receiveFromAgent(agentId)             → inbox.shift() (FIFO)
 *   pollInbox(agentId, timeoutMs)         → await message 或 timeout
 *   broadcastToAll(message)                → 所有 inbox
 * </pre>
 */
@Component
public class AgentMessageBus {

    private static final Logger log = LoggerFactory.getLogger(AgentMessageBus.class);

    /** 收件人 → 消息队列 (线程安全, ConcurrentHashMap + 内部锁) */
    private final Map<String, Deque<InboxMessage>> inboxes = new ConcurrentHashMap<>();

    /**
     * s17-P1-2/5: 发送消息到指定 agent inbox.
     *
     * <p>对齐 CC inProcessRunner.ts:743 poll-based readMailbox 的 Java 侧 inbox 模型
     * (send 写队列 + 阻塞 receive 消费).
     * inbox 不存在时自动创建.
     */
    public void sendToAgent(String agentId, InboxMessage message) {
        if (agentId == null || message == null) return;
        Deque<InboxMessage> inbox = inboxes.computeIfAbsent(agentId, k -> new ArrayDeque<>());
        synchronized (inbox) {
            inbox.addLast(message);
        }
        log.info("[AgentMessageBus] sendToAgent agent={} type={} payload={}",
            agentId, message.type(), truncate(message.payload(), 50));
    }

    /**
     * s17-P1-2: 非阻塞拉取一条消息 (FIFO).
     *
     * @return Optional.empty() 表示无消息
     */
    public Optional<InboxMessage> receiveFromAgent(String agentId) {
        if (agentId == null) return Optional.empty();
        Deque<InboxMessage> inbox = inboxes.get(agentId);
        if (inbox == null) return Optional.empty();
        synchronized (inbox) {
            return Optional.ofNullable(inbox.pollFirst());
        }
    }

    /**
     * s17-P1-2: 阻塞轮询 (直到有消息或 timeout).
     *
     * <p>实现: 每 100ms 检查一次 inbox, 最多 timeoutMs 毫秒.
     * 返回 Optional.empty() 表示 timeout 内无消息.
     */
    public Optional<InboxMessage> pollInbox(String agentId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Optional<InboxMessage> msg = receiveFromAgent(agentId);
            if (msg.isPresent()) return msg;
            try {
                Thread.sleep(100);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * s17-P1-5: 广播消息到所有 inbox.
     */
    public void broadcastToAll(InboxMessage message) {
        if (message == null) return;
        for (String agentId : List.copyOf(inboxes.keySet())) {
            sendToAgent(agentId, message);
        }
    }

    /**
     * 当前 inbox 数量 (用于监控).
     */
    public int inboxCount() {
        return inboxes.size();
    }

    /**
     * 指定 agent 当前未读消息数.
     */
    public int size(String agentId) {
        if (agentId == null) return 0;
        Deque<InboxMessage> inbox = inboxes.get(agentId);
        if (inbox == null) return 0;
        synchronized (inbox) {
            return inbox.size();
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    /**
     * s15 inbox 消息 record · 对齐 CC teammateMailbox.ts 结构化消息 type + payload
     * (inProcessRunner.ts:743 轮询模型的 Java 侧简化).
     */
    public record InboxMessage(String type, String payload, long createdAtMs) {
        public InboxMessage(String type, String payload) {
            this(type, payload, System.currentTimeMillis());
        }

        /** 常用 type 常量 (CC inProcessRunner/teammateMailbox 结构化消息标准类型) */
        public static final String TYPE_IDLE_NOTIFICATION = "idle_notification";
        public static final String TYPE_TASK_ASSIGNED = "task_assigned";
        public static final String TYPE_USER_MESSAGE = "user_message";
        public static final String TYPE_SHUTDOWN = "shutdown";
    }

    /**
     * W8-01: waitForNextPromptOrShutdown 轮询间隔 · 对齐 CC inProcessRunner.ts:697
     * {@code const POLL_INTERVAL_MS = 500}.
     */
    public static final long POLL_INTERVAL_MS = 500;

}
