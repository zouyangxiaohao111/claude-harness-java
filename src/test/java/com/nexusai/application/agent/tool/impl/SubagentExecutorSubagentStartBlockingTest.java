package com.nexusai.application.agent.tool.impl;

import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.hook.CommandHookExecutor;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookBlockingError;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.subagent.AgentContext;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.ToolUseContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * [fix-hooks] SubagentStart shell hook blockingError 注入、不拒启（对齐 CC 2.1.334 exe=363550409）。
 *
 * <p>验证契约：
 * <ul>
 *   <li>SubagentStart hook 返回 blockingError → 包装成 {@code role=user, isMeta=true} 初始消息注入，
 *       文本含 {@code SubagentStart hook blocking error:} 与错误原文；</li>
 *   <li>blockingMessages 先于 additionalContexts 推入 initialMessages（CC 顺序）；</li>
 *   <li>不抛异常、不返回拒绝（不凭空拒启 spawn/resume，也不消费 preventContinuation 为拒启门）；</li>
 *   <li>经 2 参 {@code executeEventAll(startEvent, parentTuc)} 透传父 abort。</li>
 * </ul>
 */
@DisplayName("[fix-hooks] SubagentStart blockingError 注入 isMeta 初始消息且不拒启")
class SubagentExecutorSubagentStartBlockingTest {

    @Test
    @DisplayName("SubagentStart hook 返回 blockingError + additionalContext → 先注入 isMeta blockingError，再注入 context，不拒启")
    @SuppressWarnings("unchecked")
    void subagentStartBlockingError_injectedAsIsMetaBeforeContext_withoutRejectingSpawn() {
        HookRegistry registry = new HookRegistry();
        GenericHook.HookResult blockingResult = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult("", "policy note: check scope", "policy note: check scope", 2, false, false),
            "sub-start.sh", "sub-start", "SubagentStart", null, "SubagentStart", 6L);
        GenericHook.HookResult contextAndContinueFalse = new GenericHook.HookResult(
            true,
            null,
            null,
            List.of("extra context from hook"),
            null, null, null, null, null,
            GenericHook.HookOutcome.SUCCESS,
            "ignored-on-subagent-start",
            null, null, null, null, null, null, null);

        registry.register("sub-start-blocking",
            ev -> ev.type() == HookEventType.SUBAGENT_START ? blockingResult : null);
        registry.register("sub-start-context",
            ev -> ev.type() == HookEventType.SUBAGENT_START ? contextAndContinueFalse : null);

        ToolUseContext parentTuc = ToolUseContext.of(
            AgentContext.createAgentId(), "sess-parent-1", PermissionMode.DEFAULT,
            List.of(), "", AbortController.NOOP, List.of(), null, PermissionMode.DEFAULT);

        List<Map<String, Object>> initialMessages = new ArrayList<>();
        assertThatCode(() -> {
            SubagentExecutor.SubagentStartHookOutput out = SubagentExecutor.executeSubagentStartHooks(
                registry, "a0123456789abcdef", "sess-parent-1", "Explore", parentTuc);
            SubagentExecutor.applySubagentStartHookOutput(initialMessages, out);
        }).as("SubagentStart blockingError / preventContinuation 不得抛异常拒启").doesNotThrowAnyException();

        assertThat(initialMessages).hasSize(2);

        // 第一条：blockingError isMeta user 消息（先于 additionalContext）
        Map<String, Object> blockingMsg = initialMessages.get(0);
        assertThat(blockingMsg.get("role")).isEqualTo("user");
        assertThat(blockingMsg.get("isMeta")).isEqualTo(true);
        List<Map<String, Object>> blockingBlocks = (List<Map<String, Object>>) blockingMsg.get("content");
        assertThat(blockingBlocks).hasSize(1);
        assertThat((String) blockingBlocks.get(0).get("text"))
            .contains("<system-reminder>")
            .contains("SubagentStart hook blocking error:")
            .contains("policy note: check scope");

        // 第二条：additionalContext isMeta user 消息
        Map<String, Object> contextMsg = initialMessages.get(1);
        assertThat(contextMsg.get("role")).isEqualTo("user");
        assertThat(contextMsg.get("isMeta")).isEqualTo(true);
        List<Map<String, Object>> contextBlocks = (List<Map<String, Object>>) contextMsg.get("content");
        assertThat((String) contextBlocks.get(0).get("text"))
            .contains("SubagentStart hook additional context: extra context from hook");
    }

    @Test
    @DisplayName("父 abort 已取消 → executeSubagentStartHooks 透传 parentTuc 短路跳过，不产出消息")
    void subagentStart_respectsCancelledParentAbort() {
        HookRegistry registry = new HookRegistry();
        registry.register("sub-start-blocking", ev -> ev.type() == HookEventType.SUBAGENT_START
            ? new GenericHook.HookResult(false, new HookBlockingError("should not run", "cmd"),
                null, List.of("ctx"), null, null, null, null, null,
                GenericHook.HookOutcome.BLOCKING, null, null, null, null, null, null, null, null)
            : null);

        AbortController cancelled = new AbortController();
        cancelled.abort();
        ToolUseContext parentTuc = ToolUseContext.of(
            AgentContext.createAgentId(), "sess-parent-aborted", PermissionMode.DEFAULT,
            List.of(), "", cancelled, List.of(), null, PermissionMode.DEFAULT);

        SubagentExecutor.SubagentStartHookOutput out = SubagentExecutor.executeSubagentStartHooks(
            registry, "a0123456789abcdef", "sess-parent-aborted", "Explore", parentTuc);

        assertThat(out.blockingMessages()).isEmpty();
        assertThat(out.additionalContexts()).isEmpty();
    }
}
