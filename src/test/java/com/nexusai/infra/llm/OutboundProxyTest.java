package com.nexusai.infra.llm;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OutboundProxy#isForeignProviderHost(String)} 单测：境外提供商走代理、国内厂商直连。
 *
 * <p>这张表是「设置页配的出站代理会不会误伤国内模型」的唯一判据：
 * 国际组内置品牌必须命中（否则 Gemini / OpenRouter 等既导入不了模型也发不出对话），
 * 国内组必须全部不命中（否则用户给境外服务配的代理会把 DeepSeek / 百炼也送进代理）。
 */
class OutboundProxyTest {

    @Test
    @DisplayName("国际组内置品牌的 host 全部命中代理")
    void internationalProviderHostsAreProxied() {
        assertTrue(OutboundProxy.isForeignProviderHost("chatgpt.com"));
        assertTrue(OutboundProxy.isForeignProviderHost("api.openai.com"));
        assertTrue(OutboundProxy.isForeignProviderHost("api.anthropic.com"));
        // Gemini API Key 与 Google 订阅（Cloud Code）都在 googleapis.com 下
        assertTrue(OutboundProxy.isForeignProviderHost("generativelanguage.googleapis.com"));
        assertTrue(OutboundProxy.isForeignProviderHost("cloudcode-pa.googleapis.com"));
        assertTrue(OutboundProxy.isForeignProviderHost("openrouter.ai"));
        assertTrue(OutboundProxy.isForeignProviderHost("api.groq.com"));
        assertTrue(OutboundProxy.isForeignProviderHost("api.x.ai"));
        assertTrue(OutboundProxy.isForeignProviderHost("api.mistral.ai"));
        assertTrue(OutboundProxy.isForeignProviderHost("opencode.ai"));
    }

    @Test
    @DisplayName("国内厂商 host 一律直连（不被境外代理误伤）")
    void domesticProviderHostsStayDirect() {
        assertFalse(OutboundProxy.isForeignProviderHost("api.deepseek.com"));
        assertFalse(OutboundProxy.isForeignProviderHost("dashscope.aliyuncs.com"));
        assertFalse(OutboundProxy.isForeignProviderHost("api.moonshot.cn"));
        assertFalse(OutboundProxy.isForeignProviderHost("open.bigmodel.cn"));
        assertFalse(OutboundProxy.isForeignProviderHost("ark.cn-beijing.volces.com"));
        assertFalse(OutboundProxy.isForeignProviderHost("qianfan.baidubce.com"));
        assertFalse(OutboundProxy.isForeignProviderHost("api.hunyuan.cloud.tencent.com"));
    }

    @Test
    @DisplayName("null / 空 host 不代理；后缀匹配不放过相似域名")
    void edgeCases() {
        assertFalse(OutboundProxy.isForeignProviderHost(null));
        assertFalse(OutboundProxy.isForeignProviderHost(""));
        // 必须是完整标签后缀：not-googleapis.com 不能被当成 googleapis
        assertFalse(OutboundProxy.isForeignProviderHost("not-googleapis.com"));
        assertFalse(OutboundProxy.isForeignProviderHost("googleapis.com.evil.cn"));
    }
}