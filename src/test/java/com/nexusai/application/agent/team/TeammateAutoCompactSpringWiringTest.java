package com.nexusai.application.agent.team;

import com.nexusai.application.agent.compact.AutoCompactor;
import com.nexusai.application.agent.compact.CompactEnvProperties;
import com.nexusai.application.agent.compact.CompactSettingsResolver;
import com.nexusai.application.agent.compact.CompactThresholdSystem;
import com.nexusai.application.agent.compact.StreamCompactSummary;
import com.nexusai.application.agent.compact.TokenCounter;
import com.nexusai.application.agent.compact.TokenEstimator;
import com.nexusai.application.agent.loop.AgentLoopContext;
import com.nexusai.application.agent.loop.AgentLoopContextFactory;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.tasks.SdkEventQueue;
import com.nexusai.application.agent.tasks.TaskFrameworkService;
import com.nexusai.infra.llm.ProviderConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fix-Compact · 轻容器装配机制测试（<b>不是</b> Spring Boot 全应用容器证明）。
 *
 * <p>用最小 {@link AnnotationConfigApplicationContext} + 本地 {@code @Bean} 配置真实压缩对象，
 * 证明 {@code SpawnInProcess} / {@link AgentLoopContextFactory} 的 optional 字段注入确实可发生、
 * 且与容器 bean 同引用；负例证明无 bean 时保持 null。未 import {@code ToolRegistrationConfig}
 * （会牵引 DB/大装配），生产 bean 存在性仍以静态扫描证据为准。
 */
@DisplayName("Fix-Compact · 轻容器真实 @Bean 注入机制（非 Spring Boot 容器）")
class TeammateAutoCompactSpringWiringTest {

    @TempDir
    Path tempDir;

    @Configuration(proxyBeanMethods = false)
    static class RealCompactionBeans {
        @Bean static PropertySourcesPlaceholderConfigurer propertySourcesPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
        }

        @Bean SdkEventQueue sdkEventQueue() {
            return new SdkEventQueue();
        }

        @Bean TaskFrameworkService taskFrameworkService(SdkEventQueue sdkEventQueue) {
            return new TaskFrameworkService(sdkEventQueue);
        }

        @Bean TokenEstimator tokenEstimator() {
            return new TokenEstimator();
        }

        @Bean TokenCounter tokenCounter(TokenEstimator estimator) {
            return estimator::tokenCountWithEstimation;
        }

        @Bean CompactEnvProperties compactEnvProperties() {
            return new CompactEnvProperties();
        }

        @Bean CompactThresholdSystem compactThresholdSystem(CompactEnvProperties env) {
            CompactThresholdSystem thresholds = new CompactThresholdSystem(env);
            thresholds.setModelContextWindowResolver(m -> 60_000);
            return thresholds;
        }

        @Bean CompactSettingsResolver compactSettingsResolver() {
            return new CompactSettingsResolver();
        }

        @Bean StreamCompactSummary streamCompactSummary() {
            return new StreamCompactSummary(
                () -> null,
                () -> "wiring-model",
                () -> new ProviderConfig("http://localhost", "wiring-key"));
        }

        @Bean AutoCompactor autoCompactor(TokenCounter tokenCounter,
                                          StreamCompactSummary streamCompactSummary,
                                          CompactThresholdSystem compactThresholdSystem,
                                          CompactSettingsResolver compactSettingsResolver) {
            AutoCompactor compactor = new AutoCompactor(tokenCounter, streamCompactSummary);
            compactor.setThresholdSystem(compactThresholdSystem);
            compactor.setSettingsResolver(compactSettingsResolver);
            return compactor;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class NoCompactionBeans {
        @Bean static PropertySourcesPlaceholderConfigurer propertySourcesPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
        }
    }

    @Test
    @DisplayName("正例：真实最小容器 ⇒ optional 压缩依赖字段注入且与容器 bean 同引用，shared ctx 携带同实例")
    void lightContainer_injectsRealBeansByField() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(RealCompactionBeans.class, SpawnInProcess.class,
                AgentLoopContextFactory.class, HookRegistry.class);
            ctx.refresh();

            SpawnInProcess spawner = ctx.getBean(SpawnInProcess.class);
            AgentLoopContextFactory factory = ctx.getBean(AgentLoopContextFactory.class);
            AutoCompactor beanCompactor = ctx.getBean(AutoCompactor.class);
            CompactThresholdSystem beanThresholds = ctx.getBean(CompactThresholdSystem.class);
            HookRegistry beanHooks = ctx.getBean(HookRegistry.class);

            assertThat(beanCompactor.getClass())
                .as("容器 bean 必须是真实 AutoCompactor，不是 mock")
                .isEqualTo(AutoCompactor.class);

            assertThat(ReflectionTestUtils.getField(spawner, "autoCompactor"))
                .isSameAs(beanCompactor);
            assertThat(ReflectionTestUtils.getField(spawner, "compactThresholdSystem"))
                .isSameAs(beanThresholds);
            assertThat(ReflectionTestUtils.getField(spawner, "hookRegistry"))
                .isSameAs(beanHooks);
            assertThat(ReflectionTestUtils.getField(factory, "autoCompactor"))
                .isSameAs(beanCompactor);
            assertThat(ReflectionTestUtils.getField(factory, "compactThresholdSystem"))
                .isSameAs(beanThresholds);

            AgentLoopContext shared = factory.shared(tempDir.toString());
            assertThat(shared.autoCompactor())
                .as("生产 shared() 构造的 ctx 必须携带同一容器压缩器实例")
                .isSameAs(beanCompactor);
        }
    }

    @Test
    @DisplayName("负控制：无压缩相关 bean ⇒ 各 optional 字段保持 null（证明上例非恒真）")
    void noCompactionBeans_fieldsStayNull() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(NoCompactionBeans.class, SpawnInProcess.class, AgentLoopContextFactory.class);
            ctx.refresh();

            SpawnInProcess spawner = ctx.getBean(SpawnInProcess.class);
            AgentLoopContextFactory factory = ctx.getBean(AgentLoopContextFactory.class);

            assertThat(ReflectionTestUtils.getField(spawner, "autoCompactor")).isNull();
            assertThat(ReflectionTestUtils.getField(spawner, "compactThresholdSystem")).isNull();
            assertThat(ReflectionTestUtils.getField(spawner, "hookRegistry")).isNull();
            assertThat(ReflectionTestUtils.getField(factory, "autoCompactor")).isNull();
            assertThat(ReflectionTestUtils.getField(factory, "compactThresholdSystem")).isNull();
        }
    }
}
