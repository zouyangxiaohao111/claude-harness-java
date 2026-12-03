package com.nexusai.application.agent.sidequestion;

import com.nexusai.apis.session.SideQuestionController;
import com.nexusai.application.agent.AgentState;
import com.nexusai.application.agent.QuerySource;
import com.nexusai.application.agent.SessionAgentStateRegistry;
import com.nexusai.application.agent.compact.fork.ForkedAgentResult;
import com.nexusai.application.agent.compact.fork.RunForkedAgent;
import com.nexusai.application.agent.permission.ToolPermissionGate;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.domain.session.MessageService;
import com.nexusai.infra.exception.BadGatewayException;
import com.nexusai.infra.exception.NotFoundException;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.Role;
import com.nexusai.model.session.dto.SideQuestionCancelRequest;
import com.nexusai.model.session.dto.SideQuestionRequest;
import com.nexusai.model.session.dto.SideQuestionResponse;
import com.nexusai.model.session.dto.ToolCallDto;
import com.nexusai.repository.session.entity.SessionRecord;
import com.nexusai.repository.session.mapper.SessionMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 旁问（/btw）核心语义单测（纯 JUnit 5，无 SpringBootTest）：
 * <ul>
 *   <li>QuerySource.SIDE_QUESTION 枚举与 isBackgroundForkSource 归属；</li>
 *   <li>隔离 fork 参数（maxTurns=1、skipCacheWrite=true、canUseTool 恒 DENY、模型透传）；</li>
 *   <li>有效历史切片（压缩边界之后、排除尾部在途用户消息、剥离进行中空 assistant）；</li>
 *   <li>多块回答聚合（含 thinking-only 前置块）、工具误调降级、API 错误如实抛出（不吞空）；</li>
 *   <li>客户端取消触发 AbortController 硬中止；零主会话 DB 写入。</li>
 * </ul>
 */
class SideQuestionServiceTest {

    private static ChatMessageDto userMsg(String id, String content) {
        return new ChatMessageDto(
            id, "sess-1", Role.user, "user", content, null, List.of(), null,
            null, null, "刚刚", OffsetDateTime.now(), null, null, null, List.of(), List.of(), null, false);
    }

    private static ChatMessageDto assistantMsg(String id, String content, FinishReason reason) {
        return new ChatMessageDto(
            id, "sess-1", Role.assistant, "assistant", content, null, List.of(), reason,
            null, null, "刚刚", OffsetDateTime.now(), null, null, null, List.of(), List.of(), null, false);
    }

    private static ChatMessageDto compactBoundary(String id) {
        return new ChatMessageDto(
            id, "sess-1", Role.system, "system", "Compact boundary", null, List.of(), null,
            null, null, "刚刚", OffsetDateTime.now(), null, null, null, List.of(), List.of(), null, true)
            .withSubtype("compact_boundary");
    }

    private static SessionRecord session(String id, String modelName) {
        SessionRecord rec = new SessionRecord();
        rec.setId(id);
        rec.setModelName(modelName);
        return rec;
    }

    @Test
    void querySourceSideQuestionIsBackgroundForkWithCanonicalName() {
        assertThat(QuerySource.SIDE_QUESTION.canonical()).isEqualTo("side_question");
        assertThat(QuerySource.fromString("side_question")).isEqualTo(QuerySource.SIDE_QUESTION);
        assertThat(QuerySource.isBackgroundForkSource(QuerySource.SIDE_QUESTION)).isTrue();
    }

    @Test
    void askReusesForkWithDenyAllToolsMaxTurns1AndPostCompactHistory() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageService messageService = mock(MessageService.class);
        when(sessionMapper.selectOneById("sess-1")).thenReturn(session("sess-1", "deepseek/deepseek-chat"));

        ChatMessageDto oldUser = userMsg("m-old-u", "压缩前的旧问题");
        ChatMessageDto oldAsst = assistantMsg("m-old-a", "压缩前的旧回答", FinishReason.stop);
        ChatMessageDto boundary = compactBoundary("m-boundary");
        ChatMessageDto summary = userMsg("m-summary", "会话摘要：正在重构日志模块");
        ChatMessageDto recentAsst = assistantMsg("m-asst", "好的，先看入口文件", FinishReason.stop);
        List<ChatMessageDto> raw = List.of(oldUser, oldAsst, boundary, summary, recentAsst);
        when(messageService.listRawForTranscript("sess-1")).thenReturn(raw);
        when(messageService.listForResumeExcluding(raw, null)).thenReturn(raw);

        AtomicReference<RunForkedAgent.ForkQueryParams> captured = new AtomicReference<>();
        RunForkedAgent.ForkedQuery fakeQuery = params -> {
            captured.set(params);
            // 模拟带 thinking-only 消息 + 真实文本消息的多块返回
            ChatMessageDto thinkingOnly = new ChatMessageDto(
                "m-t", "sess-1", Role.assistant, "assistant", "", "先想一下...", List.of(), null,
                null, null, "刚刚", OffsetDateTime.now(), null, null, null, List.of(), List.of(), null, false);
            ChatMessageDto textReply = assistantMsg("m-r", "因为当前日志量小，同步写入更可靠。", FinishReason.stop);
            return new ForkedAgentResult(
                List.of(thinkingOnly, textReply),
                new ForkedAgentResult.ForkUsage(120, 35, 80, 0),
                "openai_sdk",
                null,
                false);
        };

        SideQuestionService svc = new SideQuestionService(
            sessionMapper, messageService, fakeQuery, new SessionAgentStateRegistry(), null, null);

        SideQuestionResponse resp = svc.ask("sess-1", "为什么不用异步写入？", new AbortController());

        assertThat(resp.answer()).isEqualTo("因为当前日志量小，同步写入更可靠。");
        assertThat(resp.usage()).isNotNull();
        assertThat(resp.usage().inputTokens()).isEqualTo(120L);
        assertThat(resp.usage().outputTokens()).isEqualTo(35L);
        assertThat(resp.usage().cacheReadInputTokens()).isEqualTo(80L);

        RunForkedAgent.ForkQueryParams qp = captured.get();
        assertThat(qp).isNotNull();
        assertThat(qp.querySource()).isEqualTo(QuerySource.SIDE_QUESTION);
        assertThat(qp.maxTurns()).isEqualTo(1);
        assertThat(qp.skipCacheWrite()).isTrue();
        assertThat(qp.maxOutputTokensOverride()).isNull();
        assertThat(qp.toolUseContext().effectiveModelName()).isEqualTo("deepseek/deepseek-chat");

        // 压缩边界之前历史已被裁剪，只留 boundary 之后 + 本次包装的旁问
        assertThat(qp.messages()).noneMatch(m -> "m-old-u".equals(m.id()) || "m-old-a".equals(m.id()));
        assertThat(qp.messages()).anyMatch(m -> "m-summary".equals(m.id()));
        ChatMessageDto lastPrompt = qp.messages().get(qp.messages().size() - 1);
        assertThat(lastPrompt.role()).isEqualTo(Role.user);
        assertThat(lastPrompt.content()).contains("<system-reminder>");
        assertThat(lastPrompt.content()).contains("You have NO tools available");
        assertThat(lastPrompt.content()).contains("为什么不用异步写入？");

        // 权限门必须无条件 DENY 全部工具
        ToolPermissionGate.DecisionResult decision = qp.canUseTool().canUse(null, null, qp.toolUseContext(), "tu-1", null);
        assertThat(decision.decision()).isEqualTo(ToolPermissionGate.Decision.DENY);

        // 绝不写入主会话 messages 表
        verify(messageService, never()).createUserMessage(eq("sess-1"), any());
    }

    @Test
    void resolveTrailingInFlightUserMessageExcludesOnlyWhenPendingAtTail() {
        ChatMessageDto u1 = userMsg("u-1", "上一轮");
        ChatMessageDto a1 = assistantMsg("a-1", "上一轮回答", FinishReason.stop);
        ChatMessageDto uInFlight = userMsg("u-2", "主任务刚发出，尚未落库回复");

        AgentState active = new AgentState(null, "sess-1", null);
        active.appendMessage(uInFlight);

        // 主任务运行中且 u-2 在末尾 → 排除 u-2
        assertThat(SideQuestionService.resolveTrailingInFlightUserMessageId(
            List.of(u1, a1, uInFlight), active, true)).isEqualTo("u-2");

        // 主任务空闲 → 不排除
        assertThat(SideQuestionService.resolveTrailingInFlightUserMessageId(
            List.of(u1, a1, uInFlight), active, false)).isNull();

        // 主任务运行中但 u-2 之后已有已落库回复 → 不排除 u-2
        ChatMessageDto midAsst = assistantMsg("a-2", "第一步完成", FinishReason.tool_calls);
        assertThat(SideQuestionService.resolveTrailingInFlightUserMessageId(
            List.of(u1, a1, uInFlight, midAsst), active, true)).isNull();
    }

    @Test
    void stripInProgressAssistantRemovesOnlyTrailingBlankUnfinishedAssistant() {
        ChatMessageDto u1 = userMsg("u-1", "hi");
        ChatMessageDto inProgress = assistantMsg("a-empty", "   ", null);
        assertThat(SideQuestionService.stripInProgressAssistantMessage(List.of(u1, inProgress)))
            .extracting(ChatMessageDto::id)
            .containsExactly("u-1");

        ChatMessageDto finished = assistantMsg("a-done", "hello", FinishReason.stop);
        assertThat(SideQuestionService.stripInProgressAssistantMessage(List.of(u1, finished)))
            .extracting(ChatMessageDto::id)
            .containsExactly("u-1", "a-done");
    }

    @Test
    void askSurfacesApiErrorWithoutSwallowingAsEmptyAnswer() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageService messageService = mock(MessageService.class);
        when(sessionMapper.selectOneById("sess-1")).thenReturn(session("sess-1", "deepseek/deepseek-chat"));
        when(messageService.listRawForTranscript("sess-1")).thenReturn(List.of());

        RunForkedAgent.ForkedQuery failingQuery = params ->
            new ForkedAgentResult(List.of(), ForkedAgentResult.ForkUsage.empty(), "openai_sdk", "HTTP 429 rate_limit_exceeded", false);

        SideQuestionService svc = new SideQuestionService(
            sessionMapper, messageService, failingQuery, null, null, null);

        assertThatThrownBy(() -> svc.ask("sess-1", "问题", new AbortController()))
            .isInstanceOf(BadGatewayException.class)
            .hasMessageContaining("429");
    }

    @Test
    void askHandlesModelToolAttemptGracefullyWithoutExecutingTools() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageService messageService = mock(MessageService.class);
        when(sessionMapper.selectOneById("sess-1")).thenReturn(session("sess-1", "deepseek/deepseek-chat"));
        when(messageService.listRawForTranscript("sess-1")).thenReturn(List.of());

        ChatMessageDto toolAttempt = new ChatMessageDto(
            "m-tool", "sess-1", Role.assistant, "assistant", "", null,
            List.of(new ToolCallDto("tc-1", "Read", "{\"file_path\":\"a.txt\"}", null, null)),
            FinishReason.tool_calls, null, null, "刚刚", OffsetDateTime.now(),
            null, null, null, List.of(), List.of(), null, false);
        RunForkedAgent.ForkedQuery toolAttemptQuery = params ->
            new ForkedAgentResult(List.of(toolAttempt), ForkedAgentResult.ForkUsage.empty(), "openai_sdk", null, false);

        SideQuestionService svc = new SideQuestionService(
            sessionMapper, messageService, toolAttemptQuery, null, null, null);

        SideQuestionResponse resp = svc.ask("sess-1", "a.txt 第一行是什么？", new AbortController());
        assertThat(resp.answer()).contains("Read");
    }

    @Test
    void askValidatesBlankQuestionAndMissingSession() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageService messageService = mock(MessageService.class);
        SideQuestionService svc = new SideQuestionService(
            sessionMapper, messageService, params -> new ForkedAgentResult(List.of(), ForkedAgentResult.ForkUsage.empty()),
            null, null, null);

        assertThatThrownBy(() -> svc.ask("sess-1", "   ", new AbortController()))
            .isInstanceOf(ValidationException.class);

        when(sessionMapper.selectOneById("sess-missing")).thenReturn(null);
        assertThatThrownBy(() -> svc.ask("sess-missing", "hello", new AbortController()))
            .isInstanceOf(NotFoundException.class);
    }

    @Test
    void controllerCancelAbortsInFlightSideQuestion() throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageService messageService = mock(MessageService.class);
        when(sessionMapper.selectOneById("sess-1")).thenReturn(session("sess-1", "deepseek/deepseek-chat"));
        when(messageService.listRawForTranscript("sess-1")).thenReturn(List.of());
        when(messageService.listForResumeExcluding(anyList(), any())).thenReturn(List.of());

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch abortedLatch = new CountDownLatch(1);
        RunForkedAgent.ForkedQuery blockingQuery = params -> {
            AbortController ac = params.toolUseContext().abortController();
            ac.onCancel(ignored -> abortedLatch.countDown());
            entered.countDown();
            try {
                abortedLatch.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new ForkedAgentResult(List.of(), ForkedAgentResult.ForkUsage.empty(), "openai_sdk", null, true);
        };

        SideQuestionService svc = new SideQuestionService(
            sessionMapper, messageService, blockingQuery, null, null, null);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            SideQuestionController controller = new SideQuestionController(svc, exec);
            DeferredResult<ResponseEntity<SideQuestionResponse>> deferred =
                controller.ask("sess-1", new SideQuestionRequest("长耗时旁问", "req-cancel-1"));

            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            controller.cancel("sess-1", new SideQuestionCancelRequest("req-cancel-1"));
            assertThat(abortedLatch.await(2, TimeUnit.SECONDS)).isTrue();
            // 等待 worker 完成写回 DeferredResult
            long deadline = System.currentTimeMillis() + 2000;
            while (!deferred.hasResult() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThat(deferred.hasResult()).isTrue();
            @SuppressWarnings("unchecked")
            ResponseEntity<SideQuestionResponse> res = (ResponseEntity<SideQuestionResponse>) deferred.getResult();
            assertThat(res.getStatusCode().value()).isEqualTo(499);
        } finally {
            exec.shutdownNow();
        }
    }
}
