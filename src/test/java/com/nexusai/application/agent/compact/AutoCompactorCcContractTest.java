package com.nexusai.application.agent.compact;

import com.nexusai.application.agent.memory.SessionMemoryService;
import com.nexusai.application.agent.permission.source.PermissionRuleValueParser;
import com.nexusai.application.agent.permission.hook.CommandHook;
import com.nexusai.application.agent.permission.hook.CommandHookExecutor;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookMatcherEngine;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.permission.hook.HooksConfigSnapshot;
import com.nexusai.application.agent.permission.hook.HooksSettings;
import com.nexusai.model.session.dto.ChatMessageDto;
import com.nexusai.model.session.dto.FinishReason;
import com.nexusai.model.session.dto.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IMP-07 · AutoCompactor CC 契约测试（守卫 querySource / 熔断 / DISABLE env / SM 优先 / PTL 重试）。
 *
 * <p><b>WHY (CLAUDE.md 规则 9 · 测试验证意图)</b>: IMP-07 的目标是把 AutoCompactor 对齐 CC
 * autoCompact.ts shouldAutoCompact() + autoCompactIfNeeded()（REQ-10/11/12/03）：
 * <ol>
 *   <li>递归守卫从 isSubagent 改为 CC querySource（session_memory/compact/marble_origami → false，INV-6）</li>
 *   <li>熔断器成功复位 0 / 失败+1 / ≥3 停止 / USER_ABORT 计入（INV-5，CC autoCompact.ts:341-342 无条件 +1）</li>
 *   <li>DISABLE_COMPACT / DISABLE_AUTO_COMPACT env 早退（autoCompact.ts:148-152/253）</li>
 *   <li>session-memory 优先判定 trySessionMemoryCompaction（REQ-12 / OD-15，成功链 INV-8）</li>
 *   <li>PTL 重试循环 MAX_PTL_RETRIES=3（INV-16）</li>
 * </ol>
 */
@DisplayName("[IMP-07] AutoCompactor CC 契约（守卫/熔断/DISABLE env/SM 优先/PTL 重试）")
class AutoCompactorCcContractTest {

    @AfterEach
    void tearDown() {
        PostCompactionState.reset();
        // [sm-cursor-sessionize] 清本文件用到的会话游标键（s1 + 无会话 unknown）
        SessionMemoryService.setLastSummarizedMessageId("s1", null);
        SessionMemoryService.setLastSummarizedMessageId(null, null);
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 1 · 递归守卫 querySource（INV-6，REQ-10）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("守卫: querySource=session_memory → shouldAutoCompact=false（INV-6）")
    void guardSessionMemory() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        assertThat(auto.shouldAutoCompact(big, null, "session_memory", 0)).isFalse();
    }

    @Test
    @DisplayName("守卫: querySource=compact → shouldAutoCompact=false（INV-6）")
    void guardCompact() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        assertThat(auto.shouldAutoCompact(big, null, "compact", 0)).isFalse();
    }

    @Test
    @DisplayName("守卫: CONTEXT_COLLAPSE 启用 && querySource=marble_origami → false（INV-6）")
    void guardMarbleOrigami() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        // 未启用 CONTEXT_COLLAPSE 时 marble_origami 不守卫（autoCompact.ts:179 feature 门控）
        assertThat(auto.shouldAutoCompact(big, null, "marble_origami", 0)).isTrue();
        // 启用后守卫
        auto.setContextCollapseEnabled(true);
        assertThat(auto.shouldAutoCompact(big, null, "marble_origami", 0)).isFalse();
    }

    @Test
    @DisplayName("[E-1a] 守卫: 后台 fork 来源 extract_memories/auto_dream（含生产大写归一）→ 超阈不压缩")
    void guard_backgroundForkSources_expandedDomain() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        // E-1a fork 屏蔽档：豁免值域扩到 4 个后台 fork 来源（compact/session_memory 由上方用例覆盖）
        assertThat(auto.shouldAutoCompact(big, null, "extract_memories", 0))
            .as("extract-memories 后台 fork 不得触发嵌套压缩（fork 继承完整对话）").isFalse();
        assertThat(auto.shouldAutoCompact(big, null, "EXTRACT_MEMORIES", 0))
            .as("生产大写枚举名归一后亦须命中").isFalse();
        assertThat(auto.shouldAutoCompact(big, null, "auto_dream", 0))
            .as("auto-dream 后台 fork 不得触发嵌套压缩").isFalse();
        assertThat(auto.shouldAutoCompact(big, null, "AUTO_DREAM", 0))
            .as("生产大写枚举名归一后亦须命中").isFalse();
        // 对照：主线程来源超阈照常压缩（阈值真实生效 —— 避免"全部返回 false"式假绿）
        assertThat(auto.shouldAutoCompact(big, null, "repl_main_thread", 0))
            .as("主线程来源不在屏蔽档，超阈必须压缩").isTrue();
    }

    @Test
    @DisplayName("非守卫源 user 超阈 → shouldAutoCompact=true（阈值真实生效）")
    void guardUserAboveThreshold() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        assertThat(auto.shouldAutoCompact(big, null, "user", 0)).isTrue();
    }

    @Test
    @DisplayName("守卫（生产值域）: 大写 SESSION_MEMORY/COMPACT/MARBLE_ORIGAMI 归一后命中（S-3，INV-18）")
    void guard_productionUppercaseEnumNames_hit() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        // 生产 LlmAgentLoop 传 querySource().name() 大写枚举名 → canonical 归一后守卫命中
        assertThat(auto.shouldAutoCompact(big, null, "SESSION_MEMORY", 0))
            .as("生产大写 SESSION_MEMORY 必须命中递归守卫（fork 死锁防护）").isFalse();
        assertThat(auto.shouldAutoCompact(big, null, "COMPACT", 0))
            .as("生产大写 COMPACT 必须命中递归守卫").isFalse();
        auto.setContextCollapseEnabled(true);
        assertThat(auto.shouldAutoCompact(big, null, "MARBLE_ORIGAMI", 0))
            .as("生产大写 MARBLE_ORIGAMI + CONTEXT_COLLAPSE 必须命中 ctx-agent 守卫（autoCompact.ts:179-183）").isFalse();
        // 对照：USER 大写（主线程）超阈不受守卫 → true
        assertThat(auto.shouldAutoCompact(big, null, "USER", 0))
            .as("生产大写 USER（主线程）不受守卫，阈值真实生效").isTrue();
    }

    @Test
    @DisplayName("子代理源（agent:subagent/agent:builtin:fork canonical）非守卫 → 超阈照常压缩（DRIFT-8/S-8，IMP2-08）")
    void guard_subagentSources_notBlocked() {
        // CC shouldAutoCompact（autoCompact.ts:160-239）无 agent:* 守卫：递归守卫仅
        // session_memory/compact/marble_origami；子代理源（runAgent.ts:748 同一 query()）
        // 达阈值照常 proactive 压缩。本用例固化 gate 移除后单元层语义（集成层由
        // SubagentAutoCompactGateCcTest 覆盖）。
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        List<ChatMessageDto> big = largeMessages(50);

        assertThat(auto.shouldAutoCompact(big, null, "agent:subagent", 0))
            .as("SUBAGENT canonical（agent:subagent）超阈不受守卫").isTrue();
        assertThat(auto.shouldAutoCompact(big, null, "agent:builtin:fork", 0))
            .as("FORK canonical（agent:builtin:fork）超阈不受守卫").isTrue();
        assertThat(auto.shouldAutoCompact(big, null, "SUBAGENT", 0))
            .as("生产大写 SUBAGENT 归一后仍非守卫源，超阈照常").isTrue();
        assertThat(auto.shouldAutoCompact(big, null, "FORK", 0))
            .as("生产大写 FORK 归一后仍非守卫源，超阈照常").isTrue();
        // [IMP2-05 精确化后] 运行时 querySource 从聚合占位升级为 agentType 级精确值
        //   （agent:builtin:<type>/agent:custom/agent:default，promptCategory.ts:16-28）。
        //   递归守卫值域不变（仅 session_memory/compact/marble_origami），精确值必须保持非守卫。
        assertThat(auto.shouldAutoCompact(big, null, "agent:builtin:Explore", 0))
            .as("[IMP2-05] 内置 Explore 精确值超阈不受守卫").isTrue();
        assertThat(auto.shouldAutoCompact(big, null, "agent:custom", 0))
            .as("[IMP2-05] 自定义 agent 精确值超阈不受守卫").isTrue();
        assertThat(auto.shouldAutoCompact(big, null, "agent:default", 0))
            .as("[IMP2-05] 默认 agent 精确值超阈不受守卫").isTrue();
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 2 · 熔断语义（INV-5，REQ-11）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("熔断: 失败 2 次未熔断，第 3 次触发 ≥3 停止（INV-5）")
    void circuitBreakerTripsAt3() {
        // 恒定高 token → 每次都会尝试；callback 恒抛错 → 失败 +1
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> { throw new RuntimeException("boom"); });

        auto.tryAutoCompact(largeMessages(50));
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(1);

        auto.tryAutoCompact(largeMessages(50));
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(2);

        // 第 3 次失败 → 熔断（consecutiveFailures >= 3）
        auto.tryAutoCompact(largeMessages(50));
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(3);
        assertThat(auto.getTracking().isCircuitBreakerOpen()).isTrue();

        // ≥3 停止：后续尝试不再执行（短路返回）
        AutoCompactor.AutoCompactResult r = auto.tryAutoCompact(largeMessages(50));
        assertThat(r.wasCompacted()).isFalse();
        // 熔断后仍保持 3（不继续 +1）
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(3);
    }

    @Test
    @DisplayName("熔断: 成功复位 0（INV-5）")
    void successResetsFailureCount() {
        // 首次失败
        AutoCompactor fail = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> { throw new RuntimeException("boom"); });
        fail.tryAutoCompact(largeMessages(50));
        assertThat(fail.getTracking().getConsecutiveFailures()).isEqualTo(1);

        // 用成功 callback 的实例：成功 → consecutiveFailures 复位 0
        AutoCompactor ok = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>good</summary>", null));
        // 预先模拟一次失败
        ok.getTracking().recordFailure();
        assertThat(ok.getTracking().getConsecutiveFailures()).isEqualTo(1);

        AutoCompactor.AutoCompactResult r = ok.tryAutoCompact(largeMessages(50));
        assertThat(r.wasCompacted()).isTrue();
        assertThat(ok.getTracking().getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("熔断: USER_ABORT 计入失败数（CC autoCompact.ts:341-342 无条件 +1）")
    void userAbortCountsTowardBreaker() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> { throw new IllegalArgumentException(CompactConstants.ERROR_MESSAGE_USER_ABORT); });

        auto.tryAutoCompact(largeMessages(50));
        // USER_ABORT 也计入（hasExactErrorMessage 仅门控 logError，不门控计数）
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(1);
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 3 · DISABLE env 早退（OD-16 / REQ-10/11）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("env: DISABLE_COMPACT → isAutoCompactEnabled=false（autoCompact.ts:148）")
    void disableCompactEnv() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setEnvProvider(key -> "DISABLE_COMPACT".equals(key) ? "true" : null);

        assertThat(auto.isAutoCompactEnabled()).isFalse();
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isFalse();
        assertThat(auto.tryAutoCompact(largeMessages(50)).wasCompacted()).isFalse();
    }

    @Test
    @DisplayName("env: DISABLE_AUTO_COMPACT → isAutoCompactEnabled=false（autoCompact.ts:152）")
    void disableAutoCompactEnv() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setEnvProvider(key -> "DISABLE_AUTO_COMPACT".equals(key) ? "1" : null);

        assertThat(auto.isAutoCompactEnabled()).isFalse();
    }

    @Test
    @DisplayName("env: 无 disable env + autoCompactEnabled=true → 启用")
    void enabledByDefault() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        assertThat(auto.isAutoCompactEnabled()).isTrue();
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 4 · SM 优先（REQ-12 / OD-15）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("SM 优先: trySessionMemoryCompaction 成功 → SESSION_MEMORY 源 + 成功链（INV-8）")
    void smPrioritySuccessChain(@TempDir Path baseDir) throws Exception {
        // 准备 session memory 文件（非空、非模板）
        java.nio.file.Files.createDirectories(baseDir.resolve("s1").resolve("session-memory"));
        java.nio.file.Files.writeString(
            baseDir.resolve("s1").resolve("session-memory").resolve("summary.md"),
            "# Learnings\nsome real learning content\n");
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        smService.setSmSessionMemoryEnabled(true);
        smService.setSmCompactEnabled(true);

        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("should not be called", null));
        auto.setSessionMemoryService(smService);
        // 未设置 lastSummarizedMessageId → resumed session 分支（保留全部非 boundary 消息）
        SessionMemoryService.setLastSummarizedMessageId("s1", null);

        AtomicInteger cleanupCalls = new AtomicInteger();
        List<String> notifyCalls = new ArrayList<>();
        // [P1a F-08] seam 改显式两参（querySource, sessionId）—— 原 Runnable 形态已删。
        //   捕获两参：证明成功链确实把 effQuerySource/effSessionId 显式传给清理器
        //   （旧实现是读 this.* 的闭包 ⇒ 本断言在旧实现下 sid 恒 null）。
        java.util.concurrent.atomic.AtomicReference<String> cleanupQs = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> cleanupSid = new java.util.concurrent.atomic.AtomicReference<>("__unset__");
        auto.setPostCompactCleanup((qs, sid) -> {
            cleanupCalls.incrementAndGet();
            cleanupQs.set(qs);
            cleanupSid.set(sid);
        });
        auto.setNotifyCompaction((qs, aid) -> notifyCalls.add(qs + ":" + aid));
        // [SM-07] PROMPT_CACHE_BREAK_DETECTION 门控开启 → notifyCompaction 可达（CC feature on 语义）
        auto.setPromptCacheBreakDetectionGate(() -> true);

        // [compact-signal-fix] 显式持有进度事件列表：断言 auto SM 成功分支补发的 compact_end。
        List<CompactProgressEvent> events = new ArrayList<>();
        AutoCompactor.AutoCompactResult result = auto.autoCompactIfNeeded(largeMessages(20), 0, "user", smCcCtx(events));

        // SM 压缩成功
        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("SESSION_MEMORY");
        // [compact-signal-fix] SM 成功分支进度信号：**恰一对** start+end，且**顺序**为 start→end。
        //   WHY：start 置前端 running 态（输入框发送键变「停止」，压缩可取消）；end 置 done
        //   （compactProgress.ts:115-121）。running 态无超时兜底 ⇒ 必须成对，缺 end 会让发送键
        //   永久卡死（需 F5 恢复）。containsExactly 同时钉死数量与顺序。
        assertThat(events).containsExactly(
            new CompactProgressEvent.CompactStart(),
            new CompactProgressEvent.CompactEnd());
        // 成功链: runPostCompactCleanup + notifyCompaction + markPostCompaction（INV-8）
        assertThat(cleanupCalls.get()).isEqualTo(1);
        assertThat(cleanupQs.get())
            .as("清理器必须收到本调用的 querySource（便捷路径 = 字段归一值 'user'）").isEqualTo("user");
        // ── [S1 轨 III · T9 2026-09-14 改锚] 断言值不变，**身份来源变了**： ──
        //   原实现靠 auto.setSessionId("s1")/setAgentId("agent-1")（单例字段，生产 0 写入方，
        //   已删除）；现由 ccContext 携带（生产 = LlmAgentLoop buildAutoContext 注入）。
        //   即：本用例从「测单例字段 seam」升级为「测生产契约」——身份只能来自上下文。
        assertThat(cleanupSid.get())
            .as("清理器收到的会话标识来自 ccContext.getSessionId()")
            .isEqualTo("s1");
        assertThat(notifyCalls)
            .as("notifyCompaction 的 (querySource, agentId) 同源 ccContext")
            .contains("user:agent-1");
        // 会话级隔离语义由 PostCompactionStateCrossSessionTest 覆盖（本用例只验值传递）
        // [G3 改锚] 本用例的 ccContext 是**子代理形**（agentId="agent-1" 非 null ⇒ 非主线程，
        //   主线程约定为 null，见 ToolUseContext javadoc :402-412）⇒ 按 G3 新契约 markPostCompaction
        //   对子代理 **no-op**（⛔ 不得把子代理压缩写进父会话 AgentState）
        //   ⇒ 此处断言从 isTrue() 反转为 isFalse()。
        //   ⚠️ 原断言「INV-8 markPostCompaction 确被调用」的**主线程**侧覆盖由
        //   PostCompactionStateTest.markSetsPendingOnAgentState（agentId=null 路径）+
        //   CompactSubagentSessionStateIsolationG3Test.mainThreadMark_stillSetsParentAgentStateFlag 承担。
        assertThat(PostCompactionState.isPostCompactionPending("s1"))
            .as("[G3] 子代理形 agentId ⇒ 不写父会话标记（主线程置位见 PostCompactionStateTest）")
            .isFalse();
        // setLastSummarizedMessageId 复位（autoCompact.ts:296）
        assertThat(SessionMemoryService.getLastSummarizedMessageId("s1")).isNull();
    }

    @Test
    @DisplayName("[compact-signal-fix] SM 返回 null 回落 legacy → SM 的 start 仍被 end 闭合（前两事件恰为 start,end）")
    void smNullFallback_closesSmStartWithEnd(@TempDir Path baseDir) {
        // WHY（规则 9 · 验证意图）：前端 running 态**无超时兜底**（compactProgress.ts 里只有
        //   compact_end 分支带 hideAfterMs）。若 end 只在「SM 成功」分支里发，则「SM 返回 null
        //   回落 legacy 分支」会留下悬空 start ⇒ App.tsx:439 的 compactActive 恒真 ⇒ 输入框发送键
        //   永久卡成停止键。RED teeth：把 end 从 finally 挪回成功分支 ⇒ events.get(1) 不再是
        //   CompactEnd（legacy 路径自己的首个事件顶上来），本用例必红。
        SessionMemoryService smReturnsNull = new SessionMemoryService(baseDir) {
            @Override
            public CompactionResult trySessionMemoryCompaction(
                    List<ChatMessageDto> messages, String sessionId, String agentId,
                    Integer autoCompactThreshold) {
                return null;   // 模拟「无 session memory / 超阈回落」
            }
        };
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>legacy</summary>", null));
        auto.setSessionMemoryService(smReturnsNull);

        List<CompactProgressEvent> events = new ArrayList<>();
        AutoCompactor.AutoCompactResult result =
            auto.autoCompactIfNeeded(largeMessages(20), 0, "user", smCcCtx(events));

        assertThat(result.wasCompacted())
            .as("SM 返回 null 后 legacy 分支确实跑完（不是靠异常提前结束）").isTrue();
        assertThat(result.source()).isEqualTo("AUTO");
        assertThat(events).hasSizeGreaterThanOrEqualTo(2);
        assertThat(events.get(0)).as("SM 尝试**之前**必须发 compact_start")
            .isEqualTo(new CompactProgressEvent.CompactStart());
        assertThat(events.get(1)).as("SM 的 start 必须紧跟同一次尝试的 compact_end（finally 成对收口）")
            .isEqualTo(new CompactProgressEvent.CompactEnd());
    }

    @Test
    @DisplayName("[compact-signal-fix] SM 链抛异常 → 异常照常上抛（不吞）且 start/end 成对（end 在 start 之后）")
    void smThrows_stillPairedStartEnd_andExceptionPropagates(@TempDir Path baseDir) {
        // WHY（规则 9 · 验证意图）：SM 调用位于下方 legacy try 之外 ⇒ 异常必须原样上抛（不吞），
        //   同时 running 态不得悬空 —— 缺 end 会把发送键永久卡成停止键。
        // RED teeth：把 end 挪出 finally ⇒ 本用例事件列表里没有 CompactEnd，必红。
        SessionMemoryService smThrows = new SessionMemoryService(baseDir) {
            @Override
            public CompactionResult trySessionMemoryCompaction(
                    List<ChatMessageDto> messages, String sessionId, String agentId,
                    Integer autoCompactThreshold) {
                throw new IllegalStateException("sm boom");
            }
        };
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("should not be called", null));
        auto.setSessionMemoryService(smThrows);

        List<CompactProgressEvent> events = new ArrayList<>();
        assertThatThrownBy(() -> auto.autoCompactIfNeeded(largeMessages(20), 0, "user", smCcCtx(events)))
            .as("SM 调用在 legacy try 之外 ⇒ 异常必须照常上抛（finally 只发事件、不 catch）")
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("sm boom");

        assertThat(events)
            .as("异常路径也要成对闭合：start 与 end 都在")
            .contains(new CompactProgressEvent.CompactStart(), new CompactProgressEvent.CompactEnd());
        assertThat(events.indexOf(new CompactProgressEvent.CompactStart()))
            .as("end 必须在 start 之后")
            .isLessThan(events.indexOf(new CompactProgressEvent.CompactEnd()));
    }

    @Test
    @DisplayName("SM 优先: PROMPT_CACHE_BREAK_DETECTION gate=false → notifyCompaction 不被调用（autoCompact.ts:302-304）")
    void smPriorityNotifyCompaction_gatedOff(@TempDir Path baseDir) throws Exception {
        // 与 smPrioritySuccessChain 同场景，仅门控默认 false（CC feature 默认关）
        java.nio.file.Files.createDirectories(baseDir.resolve("s1").resolve("session-memory"));
        java.nio.file.Files.writeString(
            baseDir.resolve("s1").resolve("session-memory").resolve("summary.md"),
            "# Learnings\nsome real learning content\n");
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        smService.setSmSessionMemoryEnabled(true);
        smService.setSmCompactEnabled(true);

        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("should not be called", null));
        auto.setSessionMemoryService(smService);
        SessionMemoryService.setLastSummarizedMessageId("s1", null);
        // 门控不设置 → 默认 false（feature('PROMPT_CACHE_BREAK_DETECTION') 默认关）

        List<String> notifyCalls = new ArrayList<>();
        auto.setNotifyCompaction((qs, aid) -> notifyCalls.add(qs + ":" + aid));

        AutoCompactor.AutoCompactResult result = auto.autoCompactIfNeeded(largeMessages(20), 0, "user", smCcCtx());

        // SM 压缩仍成功（门控只影响 notifyCompaction，不影响压缩本身）
        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("SESSION_MEMORY");
        assertThat(notifyCalls)
            .as("gate=false → SM 成功链不调用 notifyCompaction（CC autoCompact.ts:302-304）")
            .isEmpty();
    }

    @Test
    @DisplayName("全量路径(回落 L4): PROMPT_CACHE_BREAK_DETECTION gate=true → notifyCompaction 触发（compact.ts:698-699）")
    void fullPathNotifyCompaction_gatedOn(@TempDir Path baseDir) {
        // SM 未启用 → 回落全量 compactConversation（AUTO 源），全量路径 step 15
        // ctx.getNotifyCompaction().run()（compact.ts:698-699 等价）→ wireAutoNotifyCompaction 接线后
        // 按门控调用 notifyCompaction.accept(querySource, agentId)。
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>llm fallback</summary>", null));
        auto.setSessionMemoryService(smService);
        List<String> notifyCalls = new ArrayList<>();
        auto.setNotifyCompaction((qs, aid) -> notifyCalls.add(qs + ":" + aid));
        // [IMP-CM-12] f4 全量路径门控开启 → notifyCompaction 可达（CC compact.ts:698-699 feature on 语义）
        auto.setPromptCacheBreakDetectionGate(() -> true);

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(largeMessages(20));

        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("AUTO");
        assertThat(notifyCalls)
            .as("[T9 改锚] agentId 唯一来源 = ccContext；便捷重载无 ccContext ⇒ null")
            .contains("user:null");
    }

    @Test
    @DisplayName("[T9 改锚] 压缩身份权威来源 = ccContext：agentId/sessionId 只能由上下文携带（字段已删）")
    void identityComesFromCcContext_notFromSingletonFields(@TempDir Path baseDir) {
        // WHY（规则九）：AutoCompactor 的 sessionId/agentId/toolUseContext 三个单例字段已删除
        //   （生产 0 写入方）。本用例把「身份来自哪里」这件事钉死在**唯一合法来源**上：
        //   ccContext（生产 = LlmAgentLoop buildAutoContext 注入的 per-session 上下文）。
        //   反向：若有人把身份改回从单例字段读，本用例的 agentId 断言会红（字段不存在 ⇒ 编译红；
        //   若以别的方式塞回单例状态，则载荷不再是 ctx 的值 ⇒ 断言红）。
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>llm fallback</summary>", null));
        // 精确断言 T9 删除终态（4 字段 + 4 setter）：⛔ 不用「名字含 session/agent」的宽判据
        //   —— 那会误伤装配依赖 sessionMemoryService / sessionAgentStateRegistry（非 final 但不承载会话态）。
        //   通用判据由 T10 闸门（BeanSingletonSessionStateAuditTest 的装配字段排除）承担。
        java.util.Set<String> fieldNames = java.util.Arrays.stream(auto.getClass().getDeclaredFields())
            .map(java.lang.reflect.Field::getName).collect(java.util.stream.Collectors.toSet());
        assertThat(fieldNames)
            .as("T9：sessionId/agentId/toolUseContext/querySource 四字段必须已删（生产 0 写入方的 landmine）")
            .doesNotContain("sessionId", "agentId", "toolUseContext", "querySource");
        java.util.Set<String> methodNames = java.util.Arrays.stream(auto.getClass().getDeclaredMethods())
            .map(java.lang.reflect.Method::getName).collect(java.util.stream.Collectors.toSet());
        assertThat(methodNames)
            .as("T9：四个 setter 必须已删（唯二调用点 / 只服务已死字段）")
            .doesNotContain("setSessionId", "setAgentId", "setToolUseContext", "setQuerySource");

        List<String> notifyCalls = new ArrayList<>();
        auto.setNotifyCompaction((qs, aid) -> notifyCalls.add(qs + ":" + aid));
        auto.setPromptCacheBreakDetectionGate(() -> true);
        CompactConversationContext ccCtx = new CompactConversationContext()
            .setModel("m")
            .setQuerySource("user")
            .setSessionId("sess-from-ctx")
            .setAgentId("agent-from-ctx")
            .setReadFileState(new java.util.LinkedHashMap<>())
            .setNotifyCompaction(() -> { });
        // querySource 传 "user"：'compact' 会命中 shouldAutoCompact 的递归守卫（fork 死锁防护）⇒ 不压缩
        auto.autoCompactIfNeeded(largeMessages(20), 0, "user", ccCtx);

        assertThat(notifyCalls)
            .as("身份取自 ccCtx（生产契约）：qs/agentId 逐字来自上下文，与任何单例状态无关")
            .contains("user:agent-from-ctx");
    }

    @Test
    @DisplayName("全量路径(回落 L4): PROMPT_CACHE_BREAK_DETECTION gate=false → notifyCompaction 不触发（compact.ts:698-699）")
    void fullPathNotifyCompaction_gatedOff(@TempDir Path baseDir) {
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>llm fallback</summary>", null));
        auto.setSessionMemoryService(smService);
        List<String> notifyCalls = new ArrayList<>();
        auto.setNotifyCompaction((qs, aid) -> notifyCalls.add(qs + ":" + aid));
        // 门控不设置 → 默认 false（feature('PROMPT_CACHE_BREAK_DETECTION') 默认关）

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(largeMessages(20));

        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("AUTO");
        assertThat(notifyCalls)
            .as("gate=false → 全量路径不调用 notifyCompaction（CC compact.ts:698-699）")
            .isEmpty();
    }

    @Test
    @DisplayName("SM 不可用（gate=false）→ 回落 L4 LLM 摘要（AUTO 源）")
    void smUnavailableFallsBackToL4(@TempDir Path baseDir) {
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        // SM feature 未启用 → shouldUseSessionMemoryCompaction=false
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>llm fallback</summary>", null));
        auto.setSessionMemoryService(smService);

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(largeMessages(20));

        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("AUTO");
    }

    @Test
    @DisplayName("IMP-CM-13 SM 成功复位: 熔断计数清零 + turnId 轮换 + turnCounter 归零 + compacted（query.ts:519-526）")
    void smSuccessResetsCircuitBreaker(@TempDir Path baseDir) throws Exception {
        // 准备 session memory 文件（非空、非模板）
        java.nio.file.Files.createDirectories(baseDir.resolve("s1").resolve("session-memory"));
        java.nio.file.Files.writeString(
            baseDir.resolve("s1").resolve("session-memory").resolve("summary.md"),
            "# Learnings\nsome real learning content\n");
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        smService.setSmSessionMemoryEnabled(true);
        smService.setSmCompactEnabled(true);

        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("should not be called", null));
        auto.setSessionMemoryService(smService);
        SessionMemoryService.setLastSummarizedMessageId("s1", null);

        // 前置：模拟此前 2 次压缩失败（熔断计数=2，未达阈值 3）——D-1 缺陷下 SM 成功不清零，
        // 再 1 次失败即达 3 → 熔断器提前 1 轮打开（"提前触发下一轮"）；对齐 CC query.ts:521-526
        // 公共复位后 SM 成功应把 consecutiveFailures 归零，熔断器不提前打开。
        auto.getTracking().recordFailure();
        auto.getTracking().recordFailure();
        // 再模拟 2 个 turn 计数（startNewTurn gate = compacted；先 markCompacted 使其生效）
        auto.getTracking().markCompacted();
        auto.getTracking().startNewTurn();
        auto.getTracking().startNewTurn();
        String preTurnId = auto.getTracking().getTurnId();
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(2);

        AutoCompactor.AutoCompactResult result = auto.autoCompactIfNeeded(largeMessages(20), 0, "user", smCcCtx());

        // SM 压缩仍成功（熔断复位不影响压缩本身）
        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("SESSION_MEMORY");
        // 熔断计数清零（query.ts:525 consecutiveFailures: 0）→ 不提前打开熔断器
        assertThat(auto.getTracking().getConsecutiveFailures())
            .as("SM 成功后连续失败计数必须归零（CC query.ts:525 公共复位）").isZero();
        assertThat(auto.getTracking().isCircuitBreakerOpen()).isFalse();
        // turnId 轮换 + turnCounter 归零（query.ts:523-524）
        assertThat(auto.getTracking().getTurnId()).isNotEqualTo(preTurnId);
        assertThat(auto.getTracking().getTurnCounter())
            .as("SM 成功后 turnCounter 归零（query.ts:524），turnsSincePreviousCompact 从 0 重计").isZero();
        // compacted=true（query.ts:522）→ tengu_post_autocompact_turn 门开启（LlmAgentLoop:4700-4712）
        assertThat(auto.getTracking().isCompacted()).isTrue();
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 5 · PTL 重试循环（INV-16，REQ-03）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("PTL: 前缀摘要触发重试，第二次成功（INV-16）")
    void ptlRetryThenSucceeds() {
        List<String> calls = new ArrayList<>();
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> {
            calls.add("call-" + m.size());
            if (calls.size() == 1) {
                return new CompactConversation.SummaryResult(
                    "Prompt is too long. Try reducing the length of the messages.", null);
            }
            return new CompactConversation.SummaryResult("<summary>valid summary</summary>", null);
        });

        // 交替 user/assistant 以便 groupMessagesByApiRound 产出 ≥2 组（PTL 截断才有可丢组）
        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(ptlMessages(10));

        assertThat(calls).hasSize(2);
        assertThat(result.wasCompacted()).isTrue();
    }

    @Test
    @DisplayName("PTL: 重试耗尽（3 次后仍 PTL）→ 失败 +1（MAX_PTL_RETRIES=3，INV-16）")
    void ptlRetryExhausted() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult(
                "Prompt is too long. Try reducing the length of the messages.", null));

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(ptlMessages(10));

        assertThat(result.wasCompacted()).isFalse();
        assertThat(auto.getTracking().getConsecutiveFailures()).isEqualTo(1);
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 6 · shouldAutoCompact 两条抑制门（GR-2 · autoCompact.ts:195-223，REQ-10）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("REACTIVE_COMPACT 抑制门: feature + tengu_cobalt_raccoon 双 true → false（autoCompact.ts:195-199）")
    void reactiveOnlyModeSuppresses() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setReactiveCompactEnabled(true);
        auto.setReactiveOnlyMode(true);

        // 超阈但 reactive-only 模式开启 → 抑制主动 autocompact（reactive compact 承接 413）
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isFalse();
    }

    @Test
    @DisplayName("REACTIVE_COMPACT 抑制门: feature=true 但 tengu=false → 不抑制（autoCompact.ts:196 缺省）")
    void reactiveFeatureWithoutGrowthbookDoesNotSuppress() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setReactiveCompactEnabled(true);
        // tengu_cobalt_raccoon 缺省 false → growthbook 未配置时自动压缩仍活跃
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isTrue();
    }

    @Test
    @DisplayName("REACTIVE_COMPACT 抑制门: tengu=true 但 feature=false → 不抑制（feature 门控）")
    void growthbookWithoutFeatureDoesNotSuppress() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setReactiveOnlyMode(true);
        // REACTIVE_COMPACT feature 关闭 → 抑制不生效
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isTrue();
    }

    @Test
    @DisplayName("CONTEXT_COLLAPSE 抑制门: feature + isContextCollapseEnabled 双 true → false（autoCompact.ts:215-223）")
    void contextCollapseModeSuppresses() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setContextCollapseEnabled(true);
        auto.setContextCollapseModeEnabled(true);

        // 超阈但 context-collapse 模式开启 → 抑制主动 autocompact（collapse 拥有 headroom）
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isFalse();
    }

    @Test
    @DisplayName("CONTEXT_COLLAPSE 抑制门: feature=true 但 isContextCollapseEnabled=false → 不抑制")
    void contextCollapseFeatureWithoutRuntimeDoesNotSuppress() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setContextCollapseEnabled(true);
        // isContextCollapseEnabled()=false → collapse 未运行时自动压缩仍活跃
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isTrue();
    }

    @Test
    @DisplayName("CONTEXT_COLLAPSE 抑制门: isContextCollapseEnabled=true 但 feature=false → 不抑制")
    void contextCollapseRuntimeWithoutFeatureDoesNotSuppress() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("summary", null));
        auto.setContextCollapseModeEnabled(true);
        // CONTEXT_COLLAPSE feature 关闭 → 抑制不生效
        assertThat(auto.shouldAutoCompact(largeMessages(50), null, "user", 0)).isTrue();
    }

    @Test
    @DisplayName("抑制门不破坏熔断器入口: autoCompactIfNeeded 内部经 shouldAutoCompact 一并受抑制门约束")
    void suppressionGatesReachAutoCompactIfNeeded() {
        // 双门开启 → autoCompactIfNeeded 返回 wasCompacted=false（不触发 L4 摘要回调）
        AtomicInteger summarizeCalls = new AtomicInteger();
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000,
            (p, m, ctx) -> { summarizeCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("<summary>no-op</summary>", null); });
        auto.setReactiveCompactEnabled(true);
        auto.setReactiveOnlyMode(true);

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(largeMessages(50));

        assertThat(result.wasCompacted()).isFalse();
        assertThat(summarizeCalls.get()).isZero();
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 7 · L4 legacy 成功链 + recompactionInfo（GR-2 · autoCompact.ts:279-285/325-326，REQ-11）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("L4 legacy 成功链: setLastSummarizedMessageId(null) + runPostCompactCleanup + 复位 0（autoCompact.ts:325-326）")
    void l4LegacySuccessChain() {
        AtomicInteger cleanupCalls = new AtomicInteger();
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>llm fallback</summary>", null));
        // [P1a F-08] seam 改显式两参（querySource, sessionId）—— 原 Runnable 形态已删
        auto.setPostCompactCleanup((qs, sid) -> cleanupCalls.incrementAndGet());
        // 预置旧 lastSummarizedMessageId → L4 成功后应复位（autoCompact.ts:325 注释：legacy compaction
        // 替换全部消息，旧 message UUID 在新 messages 数组中已不存在）
        SessionMemoryService.setLastSummarizedMessageId(null, "old-msg-id");

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(largeMessages(20));

        assertThat(result.wasCompacted()).isTrue();
        assertThat(result.source()).isEqualTo("AUTO");
        // 成功链: setLastSummarizedMessageId(undefined)（:325）+ runPostCompactCleanup（:326）
        assertThat(SessionMemoryService.getLastSummarizedMessageId(null)).isNull();
        assertThat(cleanupCalls.get()).isEqualTo(1);
        // 成功复位熔断计数 0（autoCompact.ts:332）
        assertThat(auto.getTracking().getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("recompactionInfo 输入源: 成功复位后 tracking 轮换 turnId + 归零 turnCounter（query.ts:521-526，IMP2-07）")
    void recompactionInfoInputsAfterSuccess() {
        AutoCompactor auto = new AutoCompactor(msgs -> 200_000, (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>llm fallback</summary>", null));
        // 预置 previousCompact 状态（isRecompactionInChain ← tracking.compacted，autoCompact.ts:280）
        auto.getTracking().markCompacted();
        auto.getTracking().startNewTurn();
        String preCompactTurnId = auto.getTracking().getTurnId();
        assertThat(auto.getTracking().getTurnCounter()).isEqualTo(1);

        AutoCompactor.AutoCompactResult result = auto.tryAutoCompact(largeMessages(20));

        assertThat(result.wasCompacted()).isTrue();
        // recompactionInfo 字段输入源（compact.ts:317-323 + autoCompact.ts:280-284）：
        // isRecompactionInChain ← tracking.compacted（保持 true）
        assertThat(auto.getTracking().isCompacted()).isTrue();
        // turnsSincePreviousCompact ← tracking.turnCounter（autoCompact.ts:281）——成功归零重计
        assertThat(auto.getTracking().getTurnCounter())
            .as("压缩成功必须归零 turnCounter（query.ts:524）").isZero();
        // previousCompactTurnId ← tracking.turnId（autoCompact.ts:282）——成功轮换（query.ts:523）
        assertThat(auto.getTracking().getTurnId())
            .as("压缩成功必须轮换 turnId（DRIFT-4/S-6）").isNotEqualTo(preCompactTurnId);
        // autoCompactThreshold ← getAutoCompactThreshold(model)（autoCompact.ts:283）
        // [P2-7] model 现为显式入参（调用内局部变量）；本路径 ccContext=null → model=null → 默认窗
        assertThat(auto.getAutoCompactThreshold(null)).isPositive();
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 8 · SM token 口径（OPD-R2-SM-01 · DRIFT-6/7 · G-32/G-38）
    // ════════════════════════════════════════════════════════════════════

    /** 建 SM 文件（非空、非模板）+ 启用 SM 双门控的 Service。 */
    private static SessionMemoryService smServiceWithContent(Path baseDir) throws Exception {
        java.nio.file.Files.createDirectories(baseDir.resolve("s1").resolve("session-memory"));
        java.nio.file.Files.writeString(
            baseDir.resolve("s1").resolve("session-memory").resolve("summary.md"),
            "# Learnings\nsome real learning content\n");
        SessionMemoryService sm = new SessionMemoryService(baseDir);
        sm.setSmSessionMemoryEnabled(true);
        sm.setSmCompactEnabled(true);
        return sm;
    }

    @Test
    @DisplayName("SM 压缩: preCompactTokenCount = tokenCountFromLastAPIResponse（无 usage → 0，CC sessionMemoryCompact.ts:445）")
    void smPreTokens_noUsage_zero(@TempDir Path baseDir) throws Exception {
        SessionMemoryService sm = smServiceWithContent(baseDir);
        SessionMemoryService.setLastSummarizedMessageId("s1", null);
        // 全部 user 消息无 usage → CC tokenCountFromLastAPIResponse = 0。
        // 旧实现用简化 tokenCountWithEstimation（input+output+rough 尾段）→ 20×rough("hi")=20（DRIFT-6）。
        CompactionResult r = sm.trySessionMemoryCompaction(
            largeMessages(5), "s1", "agent-1", Integer.MAX_VALUE);

        assertThat(r).isNotNull();
        assertThat(r.preCompactTokenCount()).isZero();
    }

    @Test
    @DisplayName("SM 压缩: preTokens 含 cache 四通道（末条 usage input+cache_read+cache_creation+output = 6200，CC :445 getTokenCountFromUsage）")
    void smPreTokens_includesCacheChannels(@TempDir Path baseDir) throws Exception {
        SessionMemoryService sm = smServiceWithContent(baseDir);
        SessionMemoryService.setLastSummarizedMessageId("s1", null);
        List<ChatMessageDto> msgs = new ArrayList<>(largeMessages(3));
        msgs.add(new ChatMessageDto("a1", null, Role.assistant, "assistant", "ok", null, List.of(),
            FinishReason.stop, 1000, 100, "刚刚", OffsetDateTime.now(),
            null, null, null, List.of(), List.of(), null, false, false)
            .withUsageCache(5000, 100));

        CompactionResult r = sm.trySessionMemoryCompaction(msgs, "s1", "agent-1", Integer.MAX_VALUE);

        assertThat(r).isNotNull();
        // 6200 = input 1000 + output 100 + cache_read 5000 + cache_creation 100（tokens.ts:46-53）
        // 旧实现仅 input+output = 1100（cache 恒 0）→ boundary preTokens 漂移（DRIFT-6）
        assertThat(r.preCompactTokenCount()).isEqualTo(6200);
    }

    @Test
    @DisplayName("SM 压缩: postCompactTokenCount = estimateMessageTokens(postCompactMessages)（block 统计 + ×4/3、全消息，CC :616-620）")
    void smPostCompactTokenCount_estimateOfFullPostCompactMessages(@TempDir Path baseDir) throws Exception {
        SessionMemoryService sm = smServiceWithContent(baseDir);
        SessionMemoryService.setLastSummarizedMessageId("s1", null);

        CompactionResult r = sm.trySessionMemoryCompaction(
            largeMessages(5), "s1", "agent-1", Integer.MAX_VALUE);

        assertThat(r).isNotNull();
        TokenEstimator te = new TokenEstimator();
        int expected = te.estimateMessageTokens(CompactionResult.buildPostCompactMessages(r));
        // 结果字段 = 全 postCompact 消息（boundary+summary+keep）的 estimate（CC :616-620）
        assertThat(r.postCompactTokenCount()).isEqualTo(expected);
        assertThat(r.truePostCompactTokenCount()).isEqualTo(expected);
        // 区分性断言（DRIFT-7）：结果字段必须大于「仅摘要消息」估算（旧实现 = rough(summaryMessages)
        // len/4 无 padding 且不含 keep 消息 → 系统性低估）
        assertThat(r.postCompactTokenCount())
            .isGreaterThan(te.estimateMessageTokens(r.summaryMessages()));
    }

    @Test
    @DisplayName("SM 压缩: 超阈回落（postCompactTokenCount ≥ autoCompactThreshold → null，CC :605-614）")
    void smThresholdExceeded_fallsBackToNull(@TempDir Path baseDir) throws Exception {
        SessionMemoryService sm = smServiceWithContent(baseDir);
        SessionMemoryService.setLastSummarizedMessageId("s1", null);
        List<ChatMessageDto> msgs = largeMessages(5);

        CompactionResult r = sm.trySessionMemoryCompaction(msgs, "s1", "agent-1", Integer.MAX_VALUE);
        assertThat(r).isNotNull();
        // 阈值恰好 = estimate(postCompactMessages) → post ≥ threshold → null（tengu_sm_compact_threshold_exceeded）
        // 旧实现阈值比较用 rough(summaryMessages)（远小于 estimate）→ 错误返回结果（超阈不回落）
        int estimate = new TokenEstimator().estimateMessageTokens(
            CompactionResult.buildPostCompactMessages(r));

        assertThat(sm.trySessionMemoryCompaction(msgs, "s1", "agent-1", estimate)).isNull();
        // 阈值 +1 → 不超阈 → 正常结果
        assertThat(sm.trySessionMemoryCompaction(msgs, "s1", "agent-1", estimate + 1)).isNotNull();
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 9 · G-2 model 源统一 effectiveModel（OPD-CM3-33，IMP-CM-06）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("G-2: 阈值吃 ccContext 有效模型（effectiveModel 驱动），模型不同阈值不同（CC autoCompact.ts:267 mainLoopModel）")
    void g2_thresholdUsesContextEffectiveModel() {
        // WHY (CLAUDE.md 规则 9 · 测试验证意图): G-2 对齐 CC autoCompact.ts:267
        // `const model = toolUseContext.options.mainLoopModel`（可被 fallbackModel 改写，
        // query.ts:922）——阈值体系必须吃"本 turn 有效模型"，而非固定原始模型。本用例证明
        // ccContext.getModel()（= LlmAgentLoop 传入的 effectiveModel）驱动阈值：
        // 同一消息量、同一 AutoCompactor，仅 ccContext 模型不同 → 压缩判定相反。
        // 模型上下文窗口解析器：small-model 50k 窗 / big-model 200k 窗（其他回落 200k）。
        CompactThresholdSystem ts = new CompactThresholdSystem(null);
        ts.setModelContextWindowResolver(model -> {
            if ("small-model".equals(model)) return 50_000;
            return 200_000;
        });
        // 消息 token 数 = 100_000：在 small-model 阈值（≤37k）之上、big-model 阈值（≥167k）之下，
        // 两判定必然相反（reserved 减法 ≤20k 不影响区间分离）。
        AutoCompactor auto = new AutoCompactor(msgs -> 100_000, (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>no-op</summary>", null));
        auto.setThresholdSystem(ts);
        List<ChatMessageDto> msgs = largeMessages(50);

        // ── 有效模型 = big-model（200k 窗）→ 阈值高 → 100k 未达阈 → 不压缩 ──
        AutoCompactor.AutoCompactResult rBig = auto.autoCompactIfNeeded(
            msgs, 0, "user", new CompactConversationContext().setModel("big-model"));
        assertThat(rBig.wasCompacted())
            .as("G-2: ccContext 有效模型 big-model（200k 窗）→ 阈值高 → 100k 未达阈不应压缩")
            .isFalse();
        // [P2-7] model 现为调用内局部变量（不落实例字段）→ 阈值按调用方显式传入的模型求值。
        //   「ccContext 有效模型确实被本调用消费」由上方 wasCompacted 断言承载（big-model 高阈值 → 不压）。
        assertThat(auto.getAutoCompactThreshold("big-model"))
            .as("G-2: getAutoCompactThreshold 必须吃 ccContext 有效模型 big-model（非原始 modelName 默认窗）")
            .isGreaterThan(150_000);

        // ── 有效模型 = small-model（显式配置 50k 窗）→ 按配置值 → 阈值低 → 100k 超阈 → 压缩 ──
        // 【2026-09-11 契约变更】原「<100k 能力门」（CC context.ts:75 cap.max_input_tokens >= 100_000）
        // 已从 CompactThresholdSystem 删除：CC 该门作用于 getModelCapability 的**静态能力表**（模型内置
        // 硬上限）；NexusAI 无能力表，resolver 返回的是**用户显式配置**（DB models.max_context_tokens），
        // 对应 CC 的用户覆盖分支（context.ts:52-60，无任何能力门）。套用能力门会造成「用户配 50k/90k 被
        // 静默抬成 200k」——与本次修复的「未配置被静默算成 20 万」属同一类「静默吞掉配置」缺陷。
        // 现语义：resolver 返回值 > 0 一律原样采用（与 ContextUsageCalculator 窗口口径同源）。
        // ctx 镜像 buildDefaultCompactConversationContext 必需字段，避免 compactConversation NPE
        //（model/querySource/readFileState/notifyCompaction；sessionId/agentId null 与默认路径等价）。
        CompactConversationContext smallCtx = new CompactConversationContext()
            .setModel("small-model")
            .setQuerySource("user")
            .setReadFileState(new java.util.LinkedHashMap<>())
            .setNotifyCompaction(() -> { });
        AutoCompactor.AutoCompactResult rSmall = auto.autoCompactIfNeeded(
            msgs, 0, "user", smallCtx);
        assertThat(rSmall.wasCompacted())
            .as("G-2: small-model 显式 50k 窗按配置值生效（不再被 100k 能力门抬成 200k）→ 阈值低 → 100k 必须压缩")
            .isTrue();
        assertThat(auto.getAutoCompactThreshold("small-model"))
            .as("G-2: small-model 阈值随 50k 配置窗派生（≈50000−20000−13000），远低于 200k 窗的高阈值")
            .isLessThan(50_000);
    }

    @Test
    @DisplayName("G-2: 原始模型 vs 有效模型——ccContext 未带模型时回落默认窗（null → 默认 200k 窗，不 NPE）")
    void g2_nullContextModelFallsBackToDefaultWindow() {
        // WHY: G-2 统一后，模型源 = ccContext.getModel()（有效模型）。ccContext 未显式带模型
        //（null）时 must 不 NPE、回落默认窗（CC context.ts:9 MODEL_CONTEXT_WINDOW_DEFAULT 200k，
        // AutoCompactor 默认 thresholdSystem 未注入 resolver → null 模型走 200k 默认），
        // 与既有 tryAutoCompact（ccContext=null）路径语义一致。
        AutoCompactor auto = new AutoCompactor(msgs -> 10_000, (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>no-op</summary>", null));

        AutoCompactor.AutoCompactResult r = auto.autoCompactIfNeeded(
            largeMessages(20), 0, "user", new CompactConversationContext());
        // ccContext.model=null → 本调用 model=null → 默认窗 200k → 10k 未达阈 → 不压缩
        assertThat(r.wasCompacted()).isFalse();
        assertThat(auto.getAutoCompactThreshold(null))
            .as("G-2: ccContext.model=null 必须回落默认窗（200k → 阈值≥167k，不 NPE）")
            .isGreaterThan(150_000);
    }

    // ════════════════════════════════════════════════════════════════════
    // P2-7 · model 跨会话串台（单例 bean 实例字段 → 调用内局部变量）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("P2-7: 上一调用的 model 不得泄漏到 model=null 的下一调用（跨会话串台）")
    void p27_staleModelDoesNotLeakIntoNextCall() {
        // WHY（规则九 · 验证意图）：AutoCompactor 是 Spring 单例 bean，多会话并发共享同一实例。
        //   model 决定阈值所用的窗口（200k 默认 vs 用户显式配置的 50k 差 ≈10 倍），若它是实例字段，
        //   ccContext.getModel()==null 的调用会继承上一会话的 model：
        //     · 上一会话 = small-model（50k 窗，阈值 ≈17k）→ 下一会话 model=null（默认 200k 窗，
        //       阈值 ≈167k）会误用 17k → 10 万 token 的会话被过早压缩（本测试断言的方向）；
        //     · 反向（大→小）则「该压的不压」→ 撞 413。
        //   CC autoCompact.ts:267 `const model = toolUseContext.options.mainLoopModel` 是调用内
        //   局部变量，从不跨调用保留 → 本测试即该语义的回归锁。
        CompactThresholdSystem ts = new CompactThresholdSystem(null);
        ts.setModelContextWindowResolver(model -> "small-model".equals(model) ? 50_000 : 200_000);
        AutoCompactor auto = new AutoCompactor(msgs -> 100_000,
            (p, m, ctx) -> new CompactConversation.SummaryResult("<summary>no-op</summary>", null));
        auto.setThresholdSystem(ts);
        List<ChatMessageDto> msgs = largeMessages(50);

        // ① 有效模型 = small-model（50k 窗 → 阈值 ≈17k）→ 100k 超阈 → 压缩
        CompactConversationContext smallCtx = new CompactConversationContext()
            .setModel("small-model").setQuerySource("user")
            .setReadFileState(new java.util.LinkedHashMap<>())
            .setNotifyCompaction(() -> { });
        assertThat(auto.autoCompactIfNeeded(msgs, 0, "user", smallCtx).wasCompacted())
            .as("P2-7 前置：small-model 阈值低 → 100k 必须压缩")
            .isTrue();

        // ② 紧随其后、ccContext 不带模型（= 另一会话/未接线场景）→ 必须按默认 200k 窗判定
        //    （阈值 ≈167k）→ 100k 未达阈 → 不压缩。
        //    实例字段实现下此处会继承 ① 的 small-model → 阈值 ≈17k → 误压（本断言即抓该回归）。
        assertThat(auto.autoCompactIfNeeded(msgs, 0, "user", new CompactConversationContext()).wasCompacted())
            .as("P2-7: model=null 的调用必须按默认窗判定，不得继承上一调用的 small-model（否则过早压缩）")
            .isFalse();
    }

    // ════════════════════════════════════════════════════════════════════
    // [Fix-PreCompact-Guard] AutoCompactor 真实执行链阻断不熔断 + 真失败对照 + 硬窗边界
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[Fix-PreCompact-Guard] 真实 CommandHookExecutor(exit 2)→HookRegistry→AutoCompactor 连续 4 轮阻断不熔断、不丢消息、Provider=0；随后真失败正常计入熔断")
    void preCompactBlocked_realCommandHookExit2_4RoundsNoCircuitBreakerThenRealFailureCounts() {
        // 真实 HookRegistry + 真实 HookMatcherEngine + 真实 CommandHookExecutor（实际拉起子进程返回 exit 2）
        HookRegistry registry = new HookRegistry();
        registry.setHookMatcherEngine(new HookMatcherEngine(
            new HooksConfigSnapshot(new HooksSettings()), new PermissionRuleValueParser()));
        registry.setCommandHookExecutor(new CommandHookExecutor());
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        CommandHook exit2Hook = windows
            ? new CommandHook("[Console]::Error.WriteLine('hold context'); exit 2",
                null, "powershell", 15, null, null, null, null)
            : new CommandHook("echo 'hold context' >&2; exit 2",
                null, "bash", 15, null, null, null, null);
        registry.registerRegisteredHookMatcher(
            HookEventType.PRE_COMPACT, "", null, null, null, null, List.of(exit2Hook));

        AtomicInteger summaryCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean failSummary = new java.util.concurrent.atomic.AtomicBoolean(false);
        AutoCompactor auto = new AutoCompactor(
            msgs -> 200_000,
            (prompt, msgs, ctx) -> {
                summaryCalls.incrementAndGet();
                if (failSummary.get()) {
                    throw new RuntimeException("upstream summary failure");
                }
                return new CompactConversation.SummaryResult("<summary>real ok</summary>", null);
            });

        List<ChatMessageDto> originalMessages = largeMessages(20);
        AutoCompactTrackingState tracking = new AutoCompactTrackingState();
        List<CompactConversation.CompactionNotification> notifications = new ArrayList<>();

        // 连续 4 轮（超过熔断阈值 3）全部被真实 PreCompact command hook exit 2 阻断
        for (int round = 1; round <= 4; round++) {
            CompactConversationContext ccCtx = new CompactConversationContext()
                .setSessionId("s1")
                .setQuerySource("user")
                .setHookRegistry(registry)
                .setNotification(notifications::add);
            AutoCompactor.AutoCompactResult res = auto.autoCompactIfNeeded(
                originalMessages, 0, "user", ccCtx, tracking);
            // 模拟 LlmAgentLoop:7316 真实消费写回
            if (res.consecutiveFailures() != null) {
                tracking.setConsecutiveFailures(res.consecutiveFailures());
            }

            assertThat(res.wasCompacted())
                .as("第 %d 轮阻断严禁返回假成功 wasCompacted=true", round)
                .isFalse();
            assertThat(res.hookBlocked())
                .as("第 %d 轮必须标记 hookBlocked=true", round)
                .isTrue();
            assertThat(res.consecutiveFailures())
                .as("第 %d 轮阻断 consecutiveFailures 必须为 null（不递增熔断计数）", round)
                .isNull();
            assertThat(tracking.getConsecutiveFailures())
                .as("第 %d 轮写回后 tracking 熔断计数保持 0", round)
                .isZero();
            assertThat(res.messages())
                .as("第 %d 轮必须原样保留全部历史消息（0 条丢失）", round)
                .containsExactlyElementsOf(originalMessages);
            assertThat(summaryCalls.get())
                .as("第 %d 轮阻断不得调用压缩 Provider", round)
                .isZero();
        }
        assertThat(notifications).as("auto 路径阻断抑制通知").isEmpty();

        // 第 5 轮对照：解除阻断但摘要 Provider 抛真实异常 → hookBlocked=false 且 consecutiveFailures=1
        failSummary.set(true);
        CompactConversationContext unblockedCtx = new CompactConversationContext()
            .setSessionId("s1")
            .setQuerySource("user")
            .setHookRegistry(new HookRegistry());
        AutoCompactor.AutoCompactResult failRes = auto.autoCompactIfNeeded(
            originalMessages, 0, "user", unblockedCtx, tracking);
        if (failRes.consecutiveFailures() != null) {
            tracking.setConsecutiveFailures(failRes.consecutiveFailures());
        }
        assertThat(failRes.wasCompacted()).isFalse();
        assertThat(failRes.hookBlocked()).isFalse();
        assertThat(failRes.consecutiveFailures()).isEqualTo(1);
        assertThat(tracking.getConsecutiveFailures()).isEqualTo(1);
        assertThat(summaryCalls.get()).isEqualTo(1);

        // 第 6 轮对照：恢复正常摘要 → 成功压缩且复位熔断计数为 0
        failSummary.set(false);
        AutoCompactor.AutoCompactResult okRes = auto.autoCompactIfNeeded(
            originalMessages, 0, "user", unblockedCtx, tracking);
        if (okRes.consecutiveFailures() != null) {
            tracking.setConsecutiveFailures(okRes.consecutiveFailures());
        }
        assertThat(okRes.wasCompacted()).isTrue();
        assertThat(okRes.hookBlocked()).isFalse();
        assertThat(okRes.consecutiveFailures()).isEqualTo(0);
        assertThat(tracking.getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("[Fix-PreCompact-Guard] 不同 owner hook 隔离不拦截目标会话；阻断后剩余硬窗 blocking-limit 仍独立生效")
    void preCompactBlocked_differentOwnerIsolationAndHardBlockingWindowRemainsIndependent() {
        CommandHook hook = new CommandHook("other-auto.sh", null, null, null, null, null, null, null);
        GenericHook.HookResult exit2 = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult("", "only s-other", "only s-other", 2, false, false),
            hook, "PreCompact");
        HookRegistry registry = new HookRegistry();
        registry.register("owner-isolated", ev ->
            "s-other".equals(ev.sessionId()) ? exit2 : GenericHook.HookResult.proceed(),
            HookEventType.PRE_COMPACT);

        AutoCompactor auto = new AutoCompactor(
            msgs -> 200_000,
            (prompt, msgs, ctx) -> new CompactConversation.SummaryResult("<summary>ok</summary>", null));
        List<ChatMessageDto> msgs = largeMessages(20);

        // s-other 被阻断
        AutoCompactTrackingState trackingOther = new AutoCompactTrackingState();
        AutoCompactor.AutoCompactResult resOther = auto.autoCompactIfNeeded(
            msgs, 0, "user",
            new CompactConversationContext().setSessionId("s-other").setQuerySource("user").setHookRegistry(registry),
            trackingOther);
        assertThat(resOther.wasCompacted()).isFalse();
        assertThat(resOther.hookBlocked()).isTrue();
        assertThat(resOther.consecutiveFailures()).isNull();

        // s1 不受 s-other 阻断影响，正常自动压缩成功
        AutoCompactTrackingState trackingS1 = new AutoCompactTrackingState();
        AutoCompactor.AutoCompactResult resS1 = auto.autoCompactIfNeeded(
            msgs, 0, "user",
            new CompactConversationContext().setSessionId("s1").setQuerySource("user").setHookRegistry(registry),
            trackingS1);
        assertThat(resS1.wasCompacted()).isTrue();
        assertThat(resS1.hookBlocked()).isFalse();

        // 硬窗保底边界：被 hook 阻断时 wasCompacted=false（LlmAgentLoop justCompacted=false），
        // 独立 blocking-limit 阈值在超硬窗 token 时仍判定 isAtBlockingLimit=true，不因 hook 阻断被绕过。
        int blockingLimit = auto.getThresholdSystem().getBlockingLimit(null);
        CompactThresholdSystem.TokenWarningState warningState = auto.getThresholdSystem()
            .calculateTokenWarningState(blockingLimit + 1, null, auto.isAutoCompactEnabled());
        assertThat(warningState.isAtBlockingLimit())
            .as("hook 阻断不放开独立硬窗 blocking-limit（LlmAgentLoop:7826）")
            .isTrue();
    }

    // ════════════════════════════════════════════════════════════════════
    // helpers
    // ════════════════════════════════════════════════════════════════════


    private static List<ChatMessageDto> largeMessages(int count) {
        List<ChatMessageDto> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new ChatMessageDto("u" + i, null, Role.user, "user", "hi", null, List.of(),
                FinishReason.stop, null, null, "刚刚", OffsetDateTime.now(),
                null, null, null, List.of(), List.of(), null, false, false));
        }
        return list;
    }

    /** 交替 user/assistant 以便 groupMessagesByApiRound 产出 ≥2 组。 */
    private static List<ChatMessageDto> ptlMessages(int count) {
        List<ChatMessageDto> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Role role = i % 2 == 0 ? Role.user : Role.assistant;
            list.add(new ChatMessageDto("m" + i, null, role,
                role == Role.assistant ? "assistant" : "user",
                "message " + i, null, List.of(), FinishReason.stop,
                null, null, "刚刚", OffsetDateTime.now(),
                null, "asst-" + i, null, List.of(), List.of(), null, false, false));
        }
        return list;
    }

    /**
     * [T9 改锚] SM 路径的会话身份唯一来源 = ccContext（生产 = LlmAgentLoop buildAutoContext）。
     *
     * <p>原用例用 {@code auto.setSessionId("s1")} 作 seam（该字段已删除）→ 现把身份放进上下文，
     * 同时这一改动把用例从「测单例字段」升级为「测生产契约」：{@code effSessionId} 取自
     * {@code ccContext.getSessionId()} 才能让 SM 定位到 {@code <baseDir>/s1/session-memory/summary.md}。
     */
    private CompactConversationContext smCcCtx() {
        return smCcCtx(new ArrayList<>());
    }

    /**
     * [compact-signal-fix] 同 {@link #smCcCtx()}，但显式接进度事件收集器 —— 用于断言 auto SM
     * 成功分支补发的 {@code compact_end}（前端压缩进度横幅的置 done 事件）。
     *
     * @param events 进度事件收集列表（恒非 null；接为 onCompactProgress sink）
     */
    private CompactConversationContext smCcCtx(List<CompactProgressEvent> events) {
        return new CompactConversationContext()
            .setSessionId("s1")
            .setAgentId("agent-1")
            .setQuerySource("user")
            .setOnCompactProgress(events::add)
            .setReadFileState(new java.util.LinkedHashMap<>());
    }
}
