package com.nexusai.application.agent.loop;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AgentLoopContextFactory} per-run wsTemplate 覆盖单测。
 *
 * <p><b>WHY</b>：`LlmAgentLoop` 的 per-request 流上下文经 {@code setStreamContext(...)} 写入实例
 * 字段 {@code wsTemplate}（生产可为 {@code ReactProgressRelay} 等 {@link SimpMessagingTemplate}
 * 子类）。若 {@code forSession} 不把它透传进 {@link AgentLoopContextFactory#build}，build 会用工厂
 * 全局 STOMP 单例 → 事件发往内部 topic，per-run relay 收到 0 帧（江山问数 REACT 运行期不实时）。
 *
 * <p>本测试守护两条契约：
 * <ol>
 *   <li>6 参 {@code forSession} 传入的自定义 wsTemplate 必须原样进入 {@code ctx.wsTemplate()}；</li>
 *   <li>传 {@code null}（以及既有 5 参重载）必须回落工厂全局单例 {@code this.wsTemplate}，
 *       不改变旧行为。</li>
 * </ol>
 */
class AgentLoopContextFactoryWsOverrideTest {

    @Test
    @DisplayName("6 参 forSession：自定义 wsTemplate 透传到 ctx（per-run relay 不被全局单例遮蔽）")
    void forSession_sixArg_routesToOverrideWsTemplate() {
        AgentLoopContextFactory factory = new AgentLoopContextFactory();
        SimpMessagingTemplate global = Mockito.mock(SimpMessagingTemplate.class);
        SimpMessagingTemplate perRun = Mockito.mock(SimpMessagingTemplate.class);
        ReflectionTestUtils.setField(factory, "wsTemplate", global);
        AgentLoopContext.LoopSessionState session = new AgentLoopContext.LoopSessionState();

        AgentLoopContext ctx = factory.forSession("/t", "s", "m", session, null, perRun);

        assertThat(ctx.wsTemplate())
            .as("传入的 per-run wsTemplate 必须胜出，⛔ 不能被工厂全局单例覆盖")
            .isSameAs(perRun);
        assertThat(ctx.sessionState()).as("session 透传保持不变").isSameAs(session);
    }

    @Test
    @DisplayName("6 参 forSession：override=null 回落工厂全局单例（旧行为不变）")
    void forSession_sixArg_nullFallsBackToFactorySingleton() {
        AgentLoopContextFactory factory = new AgentLoopContextFactory();
        SimpMessagingTemplate global = Mockito.mock(SimpMessagingTemplate.class);
        ReflectionTestUtils.setField(factory, "wsTemplate", global);
        AgentLoopContext.LoopSessionState session = new AgentLoopContext.LoopSessionState();

        AgentLoopContext ctx = factory.forSession("/t", "s", "m", session, null, null);

        assertThat(ctx.wsTemplate())
            .as("override 为 null 时必须回落工厂全局单例")
            .isSameAs(global);
    }

    @Test
    @DisplayName("5 参 forSession：保持委托且回落工厂全局单例（既有调用方零行为变化）")
    void forSession_fiveArg_stillFallsBackToFactorySingleton() {
        AgentLoopContextFactory factory = new AgentLoopContextFactory();
        SimpMessagingTemplate global = Mockito.mock(SimpMessagingTemplate.class);
        ReflectionTestUtils.setField(factory, "wsTemplate", global);
        AgentLoopContext.LoopSessionState session = new AgentLoopContext.LoopSessionState();

        AgentLoopContext ctx = factory.forSession("/t", "s", "m", session, null);

        assertThat(ctx.wsTemplate())
            .as("5 参重载应等价于 6 参传 null → 工厂全局单例")
            .isSameAs(global);
    }
}
