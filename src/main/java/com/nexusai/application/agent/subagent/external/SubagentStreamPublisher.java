package com.nexusai.application.agent.subagent.external;

import com.nexusai.eventbus.ws.StreamEventSeq;
import com.nexusai.eventbus.ws.SubagentStreamEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 子代理实时推送器 · 外部 CLI 的 正文/思考/工具 增量 → 会话级流 topic。
 *
 * <p><b>WHY 独立于 {@link com.nexusai.application.agent.acp.AcpStreamPublisher}</b>：ACP 的
 * chunk/toolCall 必须挂 {@code assistantMessageId}（主会话当前轮在飞 id）才能归位到主气泡；
 * 子代理是<b>异步</b>执行，取不到该 id（{@code resolveAssistantMessageId} 返回 null）⇒ 推送被
 * 静默跳过，或退化成「子代理内容混进主代理气泡」。本推送器用独立事件
 * {@link SubagentStreamEvent}（type={@code subagent_stream}），载荷自带 {@code agentId}，
 * 前端据此写进子代理视图，⛔ 绝不进主会话消息列表。
 *
 * <p><b>形状</b>照 {@code AcpStreamPublisher} / {@code BashProgressPublisher}：
 * {@code @Autowired(required=false)} + 静态槽（执行链是静态类，拿不到 Spring 注入）+
 * {@link StreamEventSeq#send} 盖 seq（与会话流共用序号，前端缺口检测不被打破）+
 * 失败 best-effort（⛔ 不阻断外部进程）。
 */
@Component
public class SubagentStreamPublisher implements SubagentStreamSink {

    private static final Logger log = LoggerFactory.getLogger(SubagentStreamPublisher.class);

    private static volatile SubagentStreamPublisher INSTANCE;

    /** 已推过增量的 agent（"sessionId/agentId"）· 只用于「首次推送打 INFO」（同 transcript streamer 口径）。 */
    private final Map<String, Boolean> announced = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private SimpMessagingTemplate wsTemplate;

    @PostConstruct
    void register() {
        INSTANCE = this;
        log.info("[SubagentStreamPublisher] 子代理实时推送已接线 wsTemplate={}", wsTemplate != null);
    }

    @PreDestroy
    void unregister() {
        if (INSTANCE == this) {
            INSTANCE = null;
        }
    }

    /** 执行链取用入口：无 Spring 环境（单测/直构）返回 {@link SubagentStreamSink#NOOP}。 */
    public static SubagentStreamSink current() {
        SubagentStreamPublisher instance = INSTANCE;
        return instance == null ? SubagentStreamSink.NOOP : instance;
    }

    /** 测试注入点。 */
    public void setWsTemplate(SimpMessagingTemplate wsTemplate) {
        this.wsTemplate = wsTemplate;
    }

    /** {@link SubagentStreamSink} 的生产实现。推送失败只 warn，绝不抛出（外部进程不受影响）。 */
    @Override
    public void stream(String sessionId, String agentId, String kind,
                       String delta, String toolName) {
        send(sessionId, agentId, kind, new SubagentStreamEvent(sessionId, agentId, kind,
                delta == null ? "" : delta, toolName));
    }

    /** 带 toolCallId 的工具事件（call / result）—— 前端按 id 把结果挂回对应卡片。 */
    @Override
    public void toolEvent(String sessionId, String agentId, String kind, String toolCallId,
                          String toolName, String delta, Boolean isError) {
        send(sessionId, agentId, kind, new SubagentStreamEvent(sessionId, agentId, kind,
                delta == null ? "" : delta, toolName, toolCallId, isError));
    }

    private void send(String sessionId, String agentId, String kind, SubagentStreamEvent event) {
        if (wsTemplate == null) {
            if (log.isDebugEnabled()) {
                log.debug("[SubagentStreamPublisher] wsTemplate 未注入，跳过推送 agentId={}", agentId);
            }
            return;
        }
        if (sessionId == null || sessionId.isBlank() || agentId == null || agentId.isBlank()
                || kind == null || kind.isBlank()) {
            return;
        }
        String topic = "/topic/sessions/" + sessionId + "/stream";
        try {
            StreamEventSeq.send(wsTemplate, topic, event);
        } catch (Throwable t) {
            // 推送失败不阻断外部进程（best-effort）
            log.warn("[SubagentStreamPublisher] 推送失败 session={} agentId={} kind={} err={}",
                    sessionId, agentId, kind, t.toString());
            return;
        }
        // ---- 数据流日志（规则：编码后必须留痕；首帧 INFO / 逐帧 DEBUG）----
        String key = sessionId + "/" + agentId;
        if (announced.putIfAbsent(key, Boolean.TRUE) == null) {
            if (announced.size() > 1024) announced.clear();
            log.info("[SubagentStreamPublisher] 开始实时推送 topic={} 首个 kind={}", topic, kind);
        } else if (log.isDebugEnabled()) {
            log.debug("[SubagentStreamPublisher] push topic={} kind={} len={} tool={}",
                    topic, kind, event.getDelta() == null ? 0 : event.getDelta().length(),
                    event.getToolName());
        }
    }
}