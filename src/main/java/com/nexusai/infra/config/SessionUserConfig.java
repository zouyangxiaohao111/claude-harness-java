package com.nexusai.infra.config;

import com.nexusai.application.agent.messaging.PeerUiApprovalAuthority;
import com.nexusai.common.SessionUserProvider;
import com.nexusai.kb.app.memory.KbMemoryScope;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 会话用户提供器默认装配与统一接入点。
 *
 * <ul>
 *   <li>单机无宿主覆盖时注册默认 {@link SessionUserProvider}（恒返回 {@value SessionUserProvider#DEFAULT_USER}）；</li>
 *   <li>启动阶段将生效的 {@link SessionUserProvider} 统一接入 {@link PeerUiApprovalAuthority}
 *       与 {@link KbMemoryScope}，确保审批主体与记忆主体同源。</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class SessionUserConfig {

    @Bean
    @ConditionalOnMissingBean(SessionUserProvider.class)
    public SessionUserProvider defaultSessionUserProvider() {
        return () -> SessionUserProvider.DEFAULT_USER;
    }

    @Bean
    public SmartInitializingSingleton sessionUserSourceWiring(SessionUserProvider provider) {
        return () -> {
            PeerUiApprovalAuthority.installUserIdSource(provider::getUser);
            KbMemoryScope.installSubjectSource(() -> "local_user:" + provider.getUser());
        };
    }
}
