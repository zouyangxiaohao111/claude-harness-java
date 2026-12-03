package com.nexusai.application.agent.command;

import com.nexusai.application.agent.UserInputDispatcher;
import com.nexusai.application.agent.command.CompactCommand.CompactCommandContext;
import com.nexusai.application.agent.compact.CompactConstants;
import com.nexusai.application.agent.compact.CompactConversation;
import com.nexusai.application.agent.compact.CompactConversationContext;
import com.nexusai.application.agent.compact.CompactProgressEvent;
import com.nexusai.application.agent.compact.CompactWarningState;
import com.nexusai.application.agent.compact.MicroCompactor;
import com.nexusai.application.agent.compact.PostCompactionState;
import com.nexusai.application.agent.compact.PreCompactBlockedException;
import com.nexusai.application.agent.compact.ReactiveCompactor;
import com.nexusai.application.agent.compact.fork.CacheSafeParams;
import com.nexusai.application.agent.memory.SessionMemoryService;
import com.nexusai.application.agent.permission.PermissionMode;
import com.nexusai.application.agent.permission.hook.CommandHook;
import com.nexusai.application.agent.permission.hook.CommandHookExecutor;
import com.nexusai.application.agent.permission.hook.GenericHook;
import com.nexusai.application.agent.permission.hook.HookEventType;
import com.nexusai.application.agent.permission.hook.HookRegistry;
import com.nexusai.application.agent.prompt.GitStatusProvider;
import com.nexusai.application.agent.prompt.SystemPrompt;
import com.nexusai.application.agent.prompt.SystemPromptContextProvider;
import com.nexusai.application.agent.prompt.UserContextProvider;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.application.agent.tool.SDKStatus;
import com.nexusai.application.agent.tool.ToolUseContext;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * IMP-10 · /compact slash command 契约测试 · 对齐 CC commands/compact/compact.ts:40-137。
 *
 * <p><b>WHY (CLAUDE.md 规则 9 · 测试验证意图)</b>: IMP-10 的目标是恢复用户显式 /compact
 * （CC slash command 语义，非 Tool）——REQ-17/REQ-12/REQ-21。本测试逐条验证 IMP-10 §5 验收：
 * <ol>
 *   <li>命令路由集成测试：UserInputDispatcher 注册 /compact SLASH_COMMAND handler（INV-14）</li>
 *   <li>错误翻译四分支：aborted→'Compaction canceled.' / NOT_ENOUGH→原样 / INCOMPLETE→原样 /
 *       其他→'Error during compaction: …'（compact.ts:125-135）</li>
 *   <li>displayText 单测（buildDisplayText，compact.ts:230-248）</li>
 *   <li>SM 优先集成测试（无 customInstructions → trySessionMemoryCompaction 成功收尾链，
 *       compact.ts:58-82，REQ-12）</li>
 *   <li>reactive-only 测试（isReactiveOnlyMode 恒 false + compactViaReactive 死代码 · CC
 *       reactiveCompact.ts:12）</li>
 * </ol>
 */
class CompactCommandCcContractTest {

    private static final String SESSION = "s1";
    private static final String AGENT = "agent-1";

    @AfterEach
    void resetStaticState() {
        // [sm-cursor-sessionize] 清本会话游标（SESSION="s1"）
        SessionMemoryService.setLastSummarizedMessageId(SESSION, null);
        CompactWarningState.clearCompactWarningSuppression(null, null);
        // SESSION="s1" 非 UUID → 方案 1b 走回落进程级单布尔（clear 复位之）；会话级隔离由
        // PostCompactionStateTest 覆盖，本测试仅清回落布尔防跨用例污染。
        PostCompactionState.clear(SESSION);
    }

    private static ChatMessageDto msg(String id, Role role, String content) {
        return new ChatMessageDto(id, SESSION, role, role == Role.assistant ? "assistant" : "user",
            content, null, List.of(), FinishReason.stop, null, null, "刚刚",
            OffsetDateTime.now(), null, null, null, List.of(), List.of(), null, false, false);
    }

    /** 构造命令上下文 · 可注入 SM/reactive/producer/abort，其余用测试默认（cacheSafeParams 原料缺省 null）。 */
    private static CompactCommandContext ctx(List<ChatMessageDto> messages,
                                            SessionMemoryService sm,
                                            ReactiveCompactor reactive,
                                            CompactConversation.SummaryProducer producer,
                                            List<CompactProgressEvent> events,
                                            AbortController abort,
                                            Runnable notifyCompaction) {
        return ctx(messages, sm, reactive, producer, events, abort, notifyCompaction,
            null, null, null, null, false, () -> true);
    }

    /** 构造命令上下文（全参数）· [RES-R1] cacheSafeParams 原料可注入（toolUseContext/sysCtx/defaultAssemble/custom）。 */
    private static CompactCommandContext ctx(List<ChatMessageDto> messages,
                                            SessionMemoryService sm,
                                            ReactiveCompactor reactive,
                                            CompactConversation.SummaryProducer producer,
                                            List<CompactProgressEvent> events,
                                            AbortController abort,
                                            Runnable notifyCompaction,
                                            ToolUseContext tuc,
                                            SystemPromptContextProvider sysCtx,
                                            Supplier<SystemPrompt> defaultAssemble,
                                            String customSystemPrompt,
                                            boolean useGlobalCacheScope,
                                            java.util.function.BooleanSupplier promptCacheBreakDetectionGate) {
        CompactConversationContext cc = new CompactConversationContext();
        cc.setSessionId(SESSION);
        cc.setAgentId(AGENT);
        cc.setModel("claude-sonnet-4-5");
        cc.setQuerySource("compact");
        cc.setSummaryProducer(producer);
        cc.setOnCompactProgress(events::add);
        return new CompactCommandContext(messages, SESSION, AGENT, "compact", false, abort,
            sm, new MicroCompactor(), reactive, () -> cc, notifyCompaction, () -> { },
            tuc, sysCtx, defaultAssemble, customSystemPrompt, null, useGlobalCacheScope,
            promptCacheBreakDetectionGate, null,  // [批 5a-2] warningPushContext
            // [compact-signal-fix] progressSink = 既有事件收集器（全部调用点恒传非 null 列表）⇒
            //   SM 分支的 compact_end 与 compactConversation 路径事件进同一列表，可断言。
            events::add);
    }

    /**
     * [批 5a-2] 同上，但注入真实 token-warning push 上下文 —— 守「manual /compact 的成功收尾链
     * 真的把 ctx.warningPushContext() 传到 CompactWarningState」这段接线。
     */
    private static CompactCommandContext ctxWithWarningPush(List<ChatMessageDto> messages,
                                            SessionMemoryService sm,
                                            CompactConversation.SummaryProducer producer,
                                            com.nexusai.application.agent.compact.CompactWarningState.SessionPushContext pushCtx) {
        CompactConversationContext cc = new CompactConversationContext();
        cc.setSessionId(SESSION);
        cc.setAgentId(AGENT);
        cc.setModel("claude-sonnet-4-5");
        cc.setQuerySource("compact");
        cc.setSummaryProducer(producer);
        return new CompactCommandContext(messages, SESSION, AGENT, "compact", false, new AbortController(),
            sm, new MicroCompactor(), null, () -> cc, () -> { }, () -> { },
            null, null, null, null, null, false, () -> false, pushCtx,
            // [compact-signal-fix] 本 helper 不收集事件 ⇒ 传 null（构造器归一为 no-op）。
            null);
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 1 · 命令路由集成测试（INV-14）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("UserInputDispatcher 注册 /compact SLASH_COMMAND handler，路由 args (INV-14)")
    void userInputDispatcherRoutesCompactSlashCommand() {
        UserInputDispatcher dispatcher = new UserInputDispatcher();
        AtomicReference<String> invokedArgs = new AtomicReference<>("__unset__");
        // [批 3c] handler 3 形参 (args, sessionId, inFlightUserMessageId)：本用例只验证 args 路由，
        //   不涉会话 → 后两形参弃用（dispatch 端显式传 null）。
        dispatcher.registerSlashCommand("compact", (args, sessionId, inFlightUserMessageId) -> invokedArgs.set(args));

        // 本用例不涉会话 → 显式 null（旧实现里等价于 MDC 为空）
        UserInputDispatcher.RoutingResult r = dispatcher.dispatch("/compact summarize the whole conversation", null, null);

        assertThat(r.kind()).isEqualTo(UserInputDispatcher.InputKind.SLASH_COMMAND);
        assertThat(r.routedTo()).isEqualTo("compact");
        assertThat(r.payload()).isEqualTo("summarize the whole conversation");
        assertThat(invokedArgs.get()).isEqualTo("summarize the whole conversation");
    }

    @Test
    @DisplayName("/compact 无参数 → handler 收到空 args")
    void userInputDispatcherRoutesCompactWithoutArgs() {
        UserInputDispatcher dispatcher = new UserInputDispatcher();
        AtomicReference<String> invokedArgs = new AtomicReference<>("__unset__");
        // [批 3c] 3 形参 handler；本用例不涉会话 → dispatch 端显式 null（旧实现里等价于 MDC 为空）
        dispatcher.registerSlashCommand("compact", (args, sessionId, inFlightUserMessageId) -> invokedArgs.set(args));

        dispatcher.dispatch("/compact", null, null);

        assertThat(invokedArgs.get()).isEqualTo("");
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 2 · 错误翻译四分支（compact.ts:125-135）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("aborted → 'Compaction canceled.' (compact.ts:127)")
    void abortedTranslatesToCompactionCanceled() {
        AbortController abort = new AbortController();
        abort.abort("interrupt");
        CompactCommandContext c = ctx(List.of(msg("m1", Role.user, "hi")), null, null,
            (m, p, t) -> { throw new IllegalArgumentException("any error"); },
            new ArrayList<>(), abort, () -> { });

        assertThatThrownBy(() -> CompactCommand.call("", c))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Compaction canceled.");
    }

    @Test
    @DisplayName("NOT_ENOUGH → 原样重抛 (compact.ts:128-129)")
    void notEnoughRethrownAsIs() {
        CompactCommandContext c = ctx(List.of(msg("m1", Role.user, "hi")), null, null,
            (m, p, t) -> { throw new IllegalArgumentException(CompactConstants.ERROR_MESSAGE_NOT_ENOUGH_MESSAGES); },
            new ArrayList<>(), new AbortController(), () -> { });

        assertThatThrownBy(() -> CompactCommand.call("", c))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(CompactConstants.ERROR_MESSAGE_NOT_ENOUGH_MESSAGES);
    }

    @Test
    @DisplayName("INCOMPLETE → 原样重抛 (compact.ts:130-131)")
    void incompleteRethrownAsIs() {
        CompactCommandContext c = ctx(List.of(msg("m1", Role.user, "hi")), null, null,
            (m, p, t) -> { throw new IllegalArgumentException(CompactConstants.ERROR_MESSAGE_INCOMPLETE_RESPONSE); },
            new ArrayList<>(), new AbortController(), () -> { });

        assertThatThrownBy(() -> CompactCommand.call("", c))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(CompactConstants.ERROR_MESSAGE_INCOMPLETE_RESPONSE);
    }

    @Test
    @DisplayName("其他错误 → 'Error during compaction: …' (compact.ts:132-134)")
    void otherErrorWrappedWithPrefix() {
        CompactCommandContext c = ctx(List.of(msg("m1", Role.user, "hi")), null, null,
            (m, p, t) -> { throw new IllegalArgumentException("boom"); },
            new ArrayList<>(), new AbortController(), () -> { });

        assertThatThrownBy(() -> CompactCommand.call("", c))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Error during compaction: boom");
    }

    @Test
    @DisplayName("空消息（boundary 剥离后）→ 'No messages to compact' (compact.ts:48-50)")
    void emptyMessagesThrowNoMessagesToCompact() {
        CompactCommandContext c = ctx(List.of(), null, null,
            (m, p, t) -> { throw new IllegalStateException("should not be called"); },
            new ArrayList<>(), new AbortController(), () -> { });

        assertThatThrownBy(() -> CompactCommand.call("", c))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("No messages to compact");
    }

    /**
     * [N2 2026-09-11] 消费点 2/5 · {@code CompactCommand.java:217} 的回放门断言。
     *
     * <p><b>WHY（规则 9 · 验证意图）</b>：{@code /compact} 的压缩输入面 = 模型面，必须回放历史 snip
     * （用户拍板 (B)：关掉开关只禁「产生新 snip」，不使已执行过的 snip 失效）。本用例在**门关**
     * （默认 FeatureFlags.ALL_DISABLED + 静态槽恒 ALL_DISABLED）下断言：压缩输入面（summaryProducer
     * 收到的 messages）仍剔除 removedUuids 里的消息。RED teeth：给
     * {@code BoundaryReader.getMessagesAfterCompactBoundary} 的投影改回带开关门控 → 本用例必须 fail。
     */
    @Test
    @DisplayName("[N2] /compact 门关仍回放历史 snip：压缩输入面不含被裁消息（CC compact.ts:46）")
    void compactGateOff_stillReplaysHistoricalSnip() {
        List<ChatMessageDto> messages = new ArrayList<>();
        messages.add(msg("u0", Role.user, "被 snip 掉的旧提问"));
        messages.add(msg("u1", Role.user, "保留的提问"));
        messages.add(snipBoundary("snip-boundary-1", List.of("u0")));

        AtomicReference<List<ChatMessageDto>> summaryInput = new AtomicReference<>();
        CompactCommandContext c = ctx(messages, null, null,
            (m, p, t) -> {
                summaryInput.set(m);
                return new CompactConversation.SummaryResult("summary ok", null);
            },
            new ArrayList<>(), new AbortController(), () -> { });

        CompactCommand.call("", c);

        assertThat(summaryInput.get())
            .as("[N2] 压缩输入面（= 模型面）必须回放历史 snip：u0 被剔除、boundary 保留"
                + "（门关不影响回放；CC compact.ts:46 是同一 API 的 model-facing 用法）")
            .isNotNull()
            .extracting(ChatMessageDto::id)
            .doesNotContain("u0")
            .contains("u1", "snip-boundary-1");
    }

    /** [N2] snip 边界消息（subtype + snipMetadata.removedUuids，CC snipCompact.ts:99-106）。 */
    private static ChatMessageDto snipBoundary(String id, List<String> removedUuids) {
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("removedUuids", removedUuids);
        return new ChatMessageDto(
            id, SESSION, Role.system, "system", "snip boundary", null, List.of(),
            FinishReason.stop, null, null, "刚刚", OffsetDateTime.now(),
            null, null, null, List.of(), List.of(),
            null, false, false, null, "snip_boundary",
            false, null, null, null,
            null, null,
            null, null, null, false, false,
            null, null, null, meta);
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 3 · displayText 单测（compact.ts:230-248 buildDisplayText）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("buildDisplayText: 非 verbose 无 userDisplayMessage → 基础文本（默认绑定 ctrl+o，CC chordToString 归一化小写）")
    void displayTextBaseNonVerbose() {
        // [批 3c] `buildDisplayText(boolean, String)` 已删：模型源改为按**显式会话**读
        //   `MicroCompactor.getMainLoopModel(sessionId)`（原读环境态会话槽）⇒ 补第 3 参本用例会话。
        //   本用例未注入会话模型（该会话桶 mainLoopModel=null）⇒ 不产生 upgradeMessage 段，断言不变。
        assertThat(CompactCommand.buildDisplayText(false, null, SESSION))
            .isEqualTo("Compacted (ctrl+o to see full summary)");
    }

    @Test
    @DisplayName("buildDisplayText: 键位映射——自定义绑定 → 动态解析显示（getShortcutDisplay 命中）")
    void displayTextCustomBindingMapped() {
        List<CompactCommand.ShortcutBinding> bindings = List.of(
            new CompactCommand.ShortcutBinding("Global", "app:toggleTranscript", "ctrl+shift+o"));
        assertThat(CompactCommand.buildDisplayText(false, null, bindings))
            .isEqualTo("Compacted (ctrl+shift+o to see full summary)");
    }

    @Test
    @DisplayName("buildDisplayText: fallback——action 未绑定 → ctrl+o（shortcutFormat.ts:45-61）")
    void displayTextFallbackWhenActionUnbound() {
        List<CompactCommand.ShortcutBinding> bindings = List.of(
            new CompactCommand.ShortcutBinding("Global", "app:otherAction", "ctrl+k"));
        assertThat(CompactCommand.buildDisplayText(false, null, bindings))
            .isEqualTo("Compacted (ctrl+o to see full summary)");
    }

    @Test
    @DisplayName("buildDisplayText: 用户覆盖优先——findLast 命中（resolver.ts:73-76）")
    void displayTextUserOverrideWins() {
        List<CompactCommand.ShortcutBinding> bindings = List.of(
            new CompactCommand.ShortcutBinding("Global", "app:toggleTranscript", "ctrl+o"),
            new CompactCommand.ShortcutBinding("Global", "app:toggleTranscript", "ctrl+shift+o"));
        assertThat(CompactCommand.buildDisplayText(false, null, bindings))
            .isEqualTo("Compacted (ctrl+shift+o to see full summary)");
    }

    @Test
    @DisplayName("getShortcutDisplay: 命中返回 chord / 未命中返回 fallback（shortcutFormat.ts:38-63）")
    void shortcutDisplayResolveAndFallback() {
        List<CompactCommand.ShortcutBinding> bindings = List.of(
            new CompactCommand.ShortcutBinding("Global", "app:toggleTranscript", "ctrl+o"));
        assertThat(CompactCommand.getShortcutDisplay("app:toggleTranscript", "Global", "ctrl+o", bindings))
            .as("命中 → chord 展示串")
            .isEqualTo("ctrl+o");
        assertThat(CompactCommand.getShortcutDisplay("app:unknown", "Global", "ctrl+o", bindings))
            .as("未命中 → fallback")
            .isEqualTo("ctrl+o");
    }

    @Test
    @DisplayName("buildDisplayText: 非 verbose + userDisplayMessage → 追加换行")
    void displayTextWithUserMessage() {
        // [批 3c] 同上：补显式会话第 3 参（未注入会话模型 ⇒ 无 upgradeMessage 段，断言不变）。
        assertThat(CompactCommand.buildDisplayText(false, "summary detail", SESSION))
            .isEqualTo("Compacted (ctrl+o to see full summary)\nsummary detail");
    }

    @Test
    @DisplayName("buildDisplayText: verbose → 省略 shortcut 提示")
    void displayTextVerbose() {
        assertThat(CompactCommand.buildDisplayText(true, "detail", SESSION))
            .isEqualTo("Compacted detail");
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 3.5 · upgradeMessage（[IMP-A3-4 · OPD-CM5-A-17]，对齐 CC
    //   contextWindowUpgradeCheck.ts:9-47 getAvailableUpgrade/getUpgradeMessage +
    //   check1mAccess.ts:46-72 check1mAccess + compact.ts:234-245 buildDisplayText 第 3 段）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("getUpgradeMessage('tip'): 当前模型设置=opus 且 1M 访问可用 → Opus 1M 提示（contextWindowUpgradeCheck.ts:42-43）")
    void upgradeTipOpusWith1mAccess() {
        assertThat(CompactCommand.getUpgradeMessageTip("opus", false))
            .isEqualTo("Tip: You have access to Opus 1M with 5x more context");
    }

    @Test
    @DisplayName("getUpgradeMessage('tip'): 当前模型设置=sonnet 且 1M 访问可用 → Sonnet 1M 提示")
    void upgradeTipSonnetWith1mAccess() {
        assertThat(CompactCommand.getUpgradeMessageTip("sonnet", false))
            .isEqualTo("Tip: You have access to Sonnet 1M with 5x more context");
    }

    @Test
    @DisplayName("getUpgradeMessage('tip'): CLAUDE_CODE_DISABLE_1M_CONTEXT 门 → 1M 禁用时恒 null（check1mAccess.ts:47-49）")
    void upgradeTipNullWhen1mDisabled() {
        assertThat(CompactCommand.getUpgradeMessageTip("opus", true)).isNull();
        assertThat(CompactCommand.getUpgradeMessageTip("sonnet", true)).isNull();
    }

    @Test
    @DisplayName("getUpgradeMessage('tip'): 非 opus/sonnet 别名（haiku/best/null）→ null（getAvailableUpgrade 仅匹配别名，contextWindowUpgradeCheck.ts:15-29）")
    void upgradeTipNullForOtherModels() {
        assertThat(CompactCommand.getUpgradeMessageTip("haiku", false)).isNull();
        assertThat(CompactCommand.getUpgradeMessageTip("best", false)).isNull();
        assertThat(CompactCommand.getUpgradeMessageTip("claude-opus-4-6", false)).isNull();
        assertThat(CompactCommand.getUpgradeMessageTip(null, false)).isNull();
    }

    @Test
    @DisplayName("getUpgradeMessage('warning'): opus/sonnet + 1M 访问 → '/model <alias>'（contextWindowUpgradeCheck.ts:40-41，TokenWarning.tsx:121 上下文满场景）")
    void upgradeWarningCommand() {
        assertThat(CompactCommand.getUpgradeMessageWarning("opus", false))
            .isEqualTo("/model opus[1m]");
        assertThat(CompactCommand.getUpgradeMessageWarning("sonnet", false))
            .isEqualTo("/model sonnet[1m]");
        assertThat(CompactCommand.getUpgradeMessageWarning("opus", true)).isNull();
        assertThat(CompactCommand.getUpgradeMessageWarning(null, false)).isNull();
    }

    @Test
    @DisplayName("getAvailableUpgrade: opus 1M 访问 → {alias=opus[1m], name=Opus 1M, multiplier=5}（contextWindowUpgradeCheck.ts:9-30）")
    void availableUpgradeRecord() {
        CompactCommand.ModelUpgrade upgrade = CompactCommand.getAvailableUpgrade("opus", false);
        assertThat(upgrade).isNotNull();
        assertThat(upgrade.alias()).isEqualTo("opus[1m]");
        assertThat(upgrade.name()).isEqualTo("Opus 1M");
        assertThat(upgrade.multiplier()).isEqualTo(5);
        assertThat(CompactCommand.getAvailableUpgrade("haiku", false)).isNull();
    }

    @Test
    @DisplayName("buildDisplayText: opus + 1M 访问 → dimmed 第 3 段追加 upgradeMessage（compact.ts:240-247）")
    void displayTextWithUpgradeTip() {
        assertThat(CompactCommand.buildDisplayText(false, null, CompactCommand.DEFAULT_BINDINGS, "opus", false))
            .isEqualTo("Compacted (ctrl+o to see full summary)\n"
                + "Tip: You have access to Opus 1M with 5x more context");
    }

    @Test
    @DisplayName("buildDisplayText: verbose + opus + 1M 访问 → 仅升级提示段（省略 shortcut）")
    void displayTextVerboseWithUpgradeTip() {
        assertThat(CompactCommand.buildDisplayText(true, null, CompactCommand.DEFAULT_BINDINGS, "opus", false))
            .isEqualTo("Compacted Tip: You have access to Opus 1M with 5x more context");
    }

    @Test
    @DisplayName("buildDisplayText: userDisplayMessage + opus → shortcut + userMsg + upgradeMessage 三段（CC dimmed 顺序）")
    void displayTextUserMessageAndUpgrade() {
        assertThat(CompactCommand.buildDisplayText(false, "summary", CompactCommand.DEFAULT_BINDINGS, "sonnet", false))
            .isEqualTo("Compacted (ctrl+o to see full summary)\nsummary\n"
                + "Tip: You have access to Sonnet 1M with 5x more context");
    }

    @Test
    @DisplayName("buildDisplayText: 1M 禁用 → 无 upgradeMessage 段（默认场景等价 CC 无 1M 访问）")
    void displayTextNoUpgradeWhen1mDisabled() {
        assertThat(CompactCommand.buildDisplayText(false, null, CompactCommand.DEFAULT_BINDINGS, "opus", true))
            .isEqualTo("Compacted (ctrl+o to see full summary)");
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 4 · SM 优先集成测试（compact.ts:58-82，REQ-12）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("无 customInstructions → trySessionMemoryCompaction 成功收尾链 (REQ-12)")
    void smPrioritySuccessChain(@TempDir Path baseDir) throws Exception {
        java.nio.file.Files.createDirectories(baseDir.resolve("s1").resolve("session-memory"));
        java.nio.file.Files.writeString(
            baseDir.resolve("s1").resolve("session-memory").resolve("summary.md"),
            "# Learnings\nsome real learning content\n");
        SessionMemoryService smService = new SessionMemoryService(baseDir);
        smService.setSmSessionMemoryEnabled(true);
        smService.setSmCompactEnabled(true);
        SessionMemoryService.setLastSummarizedMessageId(SESSION, null);
        CompactWarningState.clearCompactWarningSuppression(null, null);

        List<String> notifyCalls = new ArrayList<>();
        // [compact-signal-fix] 显式持有事件列表：helper 已把它接为 progressSink，用于断言 SM 分支
        //   补发的 compact_end（前端压缩进度横幅的置 done 事件）。
        List<CompactProgressEvent> events = new ArrayList<>();
        CompactCommandContext c = ctx(List.of(msg("m1", Role.user, "hi"), msg("m2", Role.assistant, "yo")),
            smService, null, (m, p, t) -> { throw new IllegalStateException("SM 优先不应走摘要"); },
            events, new AbortController(), () -> notifyCalls.add("compact:agent-1"));

        CompactCommand.CompactCommandResult result = CompactCommand.call("", c);

        // SM 压缩成功
        assertThat(result.compactionResult()).isNotNull();
        assertThat(result.compactionResult().summaryMessages()).isNotEmpty();
        // 成功链：cache.clear + runPostCompactCleanup + notifyCompaction + markPostCompaction + suppressCompactWarning
        assertThat(notifyCalls).containsExactly("compact:agent-1");
        // SESSION="s1" 非 UUID → 方案 1b 走回落进程级单布尔；本断言验证 INV-8 markPostCompaction
        // 确被调用（mark 成功链），会话级隔离语义由 PostCompactionStateTest 覆盖（规则 9：意图在专属测试钉死）。
        // [G3 改锚] 本用例 ctx 为**子代理形**（cc.setAgentId(AGENT) 非 null ⇒ 非主线程）⇒ 按 G3
        //   新契约 markPostCompaction 对子代理 no-op（⛔ 不得写父会话 AgentState）⇒ isTrue→isFalse。
        //   主线程（agentId=null）置位由 PostCompactionStateTest.markSetsPendingOnAgentState +
        //   CompactSubagentSessionStateIsolationG3Test 控制组覆盖。
        assertThat(PostCompactionState.isPostCompactionPending(SESSION))
            .as("[G3] 子代理形 agentId ⇒ 不写父会话标记（主线程置位见 PostCompactionStateTest）")
            .isFalse();
        assertThat(SessionMemoryService.getLastSummarizedMessageId(SESSION)).isNull();
        assertThat(CompactWarningState.isCompactWarningSuppressed(SESSION)).isTrue();
        // displayText（SM 路径 buildDisplayText(context)，无 userDisplayMessage）
        assertThat(result.displayText()).isEqualTo("Compacted (ctrl+o to see full summary)");
        // [compact-signal-fix] SM 分支进度信号：**恰一对** start+end，且**顺序**为 start→end。
        //   WHY：start 置前端 running 态（输入框发送键变「停止」，压缩可取消）；end 置 done
        //   （compactProgress.ts:115-121）。running 态无超时兜底 ⇒ 必须成对，缺 end 会把发送键
        //   永久卡成停止键（要 F5 才恢复）。containsExactly 同时钉死数量与顺序（多一个/少一个/顺序反
        //   都红）。
        assertThat(events).containsExactly(
            new CompactProgressEvent.CompactStart(),
            new CompactProgressEvent.CompactEnd());
    }

    @Test
    @DisplayName("[compact-signal-fix] SM 返回 null 回落传统分支 → SM 的 start 仍被 end 闭合（前两事件恰为 start,end）")
    void smNullFallback_closesSmStartWithEnd(@TempDir Path baseDir) {
        // WHY（规则 9 · 验证意图）：前端 running 态**无超时兜底** —— compactProgress.ts 里只有
        //   compact_end 分支带 hideAfterMs（其余恒 null）。若 end 只在「SM 成功」分支里发，则
        //   「SM 返回 null 回落传统分支」这条路会留下悬空 start ⇒ App.tsx:439 的 compactActive
        //   恒真 ⇒ 输入框发送键永久卡成停止键。故断言：SM 的 start 之后**紧跟同一次尝试的 end**。
        // RED teeth：把 end 从 finally 挪回成功分支 ⇒ 本用例 events.get(1) 不再是 CompactEnd，必红。
        SessionMemoryService smReturnsNull = new SessionMemoryService(baseDir) {
            @Override
            public com.nexusai.application.agent.compact.CompactionResult trySessionMemoryCompaction(
                    List<ChatMessageDto> messages, String sessionId, String agentId,
                    Integer autoCompactThreshold) {
                return null;   // 模拟「无 session memory / 无模板内容 / 超阈回落」
            }
        };
        List<CompactProgressEvent> events = new ArrayList<>();
        CompactCommandContext c = ctx(
            List.of(msg("m1", Role.user, "hi"), msg("m2", Role.assistant, "yo"),
                msg("m3", Role.user, "again"), msg("m4", Role.assistant, "ok")),
            smReturnsNull, null,
            (m, p, t) -> new CompactConversation.SummaryResult("traditional summary", null),
            events, new AbortController(), () -> { });

        CompactCommand.CompactCommandResult result = CompactCommand.call("", c);

        assertThat(result.compactionResult())
            .as("SM 返回 null 后传统分支确实跑完（不是靠异常提前结束）").isNotNull();
        assertThat(events).hasSizeGreaterThanOrEqualTo(2);
        assertThat(events.get(0)).as("SM 尝试**之前**必须发 compact_start")
            .isEqualTo(new CompactProgressEvent.CompactStart());
        assertThat(events.get(1)).as("SM 的 start 必须紧跟同一次尝试的 compact_end（finally 成对收口）")
            .isEqualTo(new CompactProgressEvent.CompactEnd());
    }

    @Test
    @DisplayName("[compact-signal-fix] SM 链抛异常 → 异常照常上抛（不吞）且 start/end 成对（end 在 start 之后）")
    void smThrows_stillPairedStartEnd_andExceptionPropagates(@TempDir Path baseDir) {
        // WHY（规则 9 · 验证意图）：压缩**异常**路径同样不能让 running 态悬空 —— 一次失败的压缩
        //   若把发送键永久卡成停止键，比压缩失败本身更糟。同时异常**不得被 finally 吞掉**：
        //   外层 catch 还要做 CC 四分支错误翻译（compact.ts:125-135）。
        // RED teeth：把 end 挪出 finally（只留成功分支）⇒ 本用例事件列表里没有 CompactEnd，必红。
        SessionMemoryService smThrows = new SessionMemoryService(baseDir) {
            @Override
            public com.nexusai.application.agent.compact.CompactionResult trySessionMemoryCompaction(
                    List<ChatMessageDto> messages, String sessionId, String agentId,
                    Integer autoCompactThreshold) {
                throw new IllegalStateException("sm boom");
            }
        };
        List<CompactProgressEvent> events = new ArrayList<>();
        CompactCommandContext c = ctx(
            List.of(msg("m1", Role.user, "hi"), msg("m2", Role.assistant, "yo")),
            smThrows, null,
            (m, p, t) -> { throw new IllegalStateException("SM 抛异常时不应触达传统分支"); },
            events, new AbortController(), () -> { });

        assertThatThrownBy(() -> CompactCommand.call("", c))
            .as("异常必须照常向上传播（finally 只发事件、不 catch）：被外层翻译为 "
                + "'Error during compaction: …'（compact.ts:132-134）")
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Error during compaction: sm boom");

        assertThat(events)
            .as("异常路径也要成对闭合：start 与 end 都在")
            .contains(new CompactProgressEvent.CompactStart(), new CompactProgressEvent.CompactEnd());
        assertThat(events.indexOf(new CompactProgressEvent.CompactStart()))
            .as("end 必须在 start 之后（不存在「只有 end 没有 start」的错序）")
            .isLessThan(events.indexOf(new CompactProgressEvent.CompactEnd()));
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 5 · reactive-only（isReactiveOnlyMode + compactViaReactive，内部算法 ?，OD-01）
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("reactive-only: isReactiveOnlyMode 恒 false（CC reactiveCompact.ts:12 硬编码），即使 REACTIVE_COMPACT flag 开启")
    void reactiveOnlyModeGate() {
        ReactiveCompactor reactive = new ReactiveCompactor(msgs -> 200_000);
        assertThat(CompactCommand.isReactiveOnlyMode(
            ctx(List.of(msg("m1", Role.user, "hi")), null, reactive,
                (m, p, t) -> null, new ArrayList<>(), new AbortController(), () -> { }))).isFalse();

        // CC reactiveCompact.ts:12 export const isReactiveOnlyMode: () => boolean = () => false
        // → 硬编码恒 false。即使 enabled（模块存在性）开启，reactive-only 路由（compact.ts:87）
        // 也不触发（旧实现返回 isEnabled() 代理 flag —— 对齐 CC 恒 false）。
        reactive.setEnabled(true);
        assertThat(CompactCommand.isReactiveOnlyMode(
            ctx(List.of(msg("m1", Role.user, "hi")), null, reactive,
                (m, p, t) -> null, new ArrayList<>(), new AbortController(), () -> { })))
            .as("CC isReactiveOnlyMode 恒 false → enabled=true 仍 false（路由死代码）")
            .isFalse();
    }

    @Test
    @DisplayName("reactive-only: compactViaReactive 为 CC 死代码——isReactiveOnlyMode 恒 false → /compact 走传统链，reactiveCompactOnPromptTooLong 不被调用")
    void compactViaReactiveSuccess() {
        // 注入 stub CompactCallback + enabled=true → 即使如此，CC 恒 false 使路由不触发（死代码）
        AtomicInteger reactiveCalls = new AtomicInteger();
        ReactiveCompactor reactive = new ReactiveCompactor(
            msgs -> 200_000,
            (prompt, msgs, ctx) -> new CompactConversation.SummaryResult("reactive summary stub", null)) {
            @Override
            public ReactiveCompactor.ReactiveCompactOutcome reactiveCompactOnPromptTooLong(
                    List<ChatMessageDto> messages, CompactConversationContext ccCtx, String customInstructions) {
                reactiveCalls.incrementAndGet();
                return super.reactiveCompactOnPromptTooLong(messages, ccCtx, customInstructions);
            }
        };
        reactive.setEnabled(true);
        List<ChatMessageDto> many = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            many.add(msg("m" + i, i % 2 == 0 ? Role.user : Role.assistant, "content " + i));
        }
        CompactCommandContext c = ctx(many, null, reactive,
            (m, p, t) -> new CompactConversation.SummaryResult("traditional summary", null),
            new ArrayList<>(), new AbortController(), () -> { });

        CompactCommand.CompactCommandResult result = CompactCommand.call("", c);

        // CC 死代码语义（compact.ts:87 路由不触发）：reactiveCompactOnPromptTooLong 不得被调用，
        // /compact 落到传统链（compactConversation + 收尾链）并成功返回。
        assertThat(CompactCommand.isReactiveOnlyMode(c))
            .as("CC reactiveCompact.ts:12 恒 false → reactive-only 路由死代码")
            .isFalse();
        assertThat(reactiveCalls.get())
            .as("compactViaReactive 死代码 → reactiveCompactOnPromptTooLong 不得被调用（传统链执行）")
            .isZero();
        assertThat(result.compactionResult()).isNotNull();
        assertThat(result.displayText()).startsWith("Compacted ");
    }

    // ════════════════════════════════════════════════════════════════════
    // 验收 6 · [RES-R1] manual 传统路径 fork 缓存共享通道（OPD-SP-24）
    //   CC compact.ts:101-108（getCacheSharingParams 传入 compactConversation）+ :250-287
    // ════════════════════════════════════════════════════════════════════

    /**
     * manual 传统路径在压缩摘要前 save CacheSafeParams → fork 路径可达（Holder 非 null）；
     * 5 字段完整（toolUseContext 原样透传、forkContextMessages=压缩前消息快照）；压缩后
     * finally clear（槽位空，防串台/泄漏）。WHY（规则 9）: manual /compact 缺口实锤
     * （OPD-SP-24）= 无 ToolUseContext 通道 → Holder 槽位恒空 → fork 缓存共享跳过 → 落
     * streamingFallback（tools=null），偏离 CC compact.ts:101-108。本测试钉死 R1 修复后的
     * 契约：摘要生产（summaryProducer，即 StreamCompactSummary fork 读侧）能读到非 null
     * CacheSafeParams，且槽位在使用后清空。
     */
    @Test
    @DisplayName("[RES-R1] manual 传统路径: 压缩前 save CacheSafeParams（5 字段完整）→ fork 路径可达 → finally clear")
    void manualTraditionalPathSavesAndClearsCacheSafeParams() {
        ToolUseContext tuc = baseContext();
        // I-13 custom 短路：customSystemPrompt 非空 → defaultAssemble 不被调用（无须构造真实组装链）
        Supplier<SystemPrompt> defaultAssemble = () -> {
            throw new IllegalStateException("custom 短路: defaultAssemble 不应被调用");
        };
        SystemPromptContextProvider sysCtx = new SystemPromptContextProvider(
            "2026-08-06",
            new UserContextProvider() {
                @Override
                public String claudeMd() {
                    return "项目指令";
                }

                @Override
                public String currentDate(String sessionStartDate) {
                    return "Today's date is " + sessionStartDate + ".";
                }
            },
            new GitStatusProvider() {
                @Override
                public String getGitStatus() {
                    return "GIT-BLOCK";
                }
            });

        List<ChatMessageDto> preCompact = List.of(
            msg("m1", Role.user, "hi"),
            msg("m2", Role.assistant, "yo"),
            msg("m3", Role.user, "how are you"));
        AtomicReference<CacheSafeParams> seenDuringSummarize = new AtomicReference<>();
        // [批 5a] 显式载体：fork 参数现挂在 CompactConversationContext 上（原 CacheSafeParamsHolder
        //   的 ThreadLocal 槽位已删）。ctx 工厂 `() -> cc` 返回稳定实例 ⇒ 可持引用在摘要期间读取。
        AtomicReference<CompactConversationContext> ccRef = new AtomicReference<>();
        CompactCommandContext c = ctx(preCompact, null, null,
            (m, p, t) -> {
                seenDuringSummarize.set(ccRef.get().getCacheSafeParams());
                return new CompactConversation.SummaryResult("summary ok", null);
            },
            new ArrayList<>(), new AbortController(), () -> { },
            tuc, sysCtx, defaultAssemble, "CUSTOM-PROMPT", false, () -> false);  // 3P 默认 gate=false
        ccRef.set(c.compactConversationContextSupplier().get());

        CompactCommand.CompactCommandResult result = CompactCommand.call("  ", c);

        assertThat(result.compactionResult()).isNotNull();
        // 摘要生产期间 Holder 非 null → fork 路径可达（修复前恒 null → RED）
        CacheSafeParams cs = seenDuringSummarize.get();
        assertThat(cs).isNotNull();
        // 5 字段完整（forkedAgent.ts:57-68）
        assertThat(cs.systemPrompt()).containsExactly("CUSTOM-PROMPT");
        assertThat(cs.userContext()).isNotEmpty();
        assertThat(cs.systemContext()).isEmpty();      // I-13 custom 短路
        assertThat(cs.toolUseContext()).isSameAs(tuc); // 主线程一致 TUC 透传
        assertThat(cs.forkContextMessages()).isEqualTo(preCompact); // 压缩前消息快照
        // [RES-R4-1] gate 随 ctx 注入透传到 CacheSafeParams（3P 默认场景 gate=false，与主线程同一判定）
        assertThat(cs.useGlobalCacheScope()).isFalse();
        // [批 5a] 重表达：原「压缩后槽位清空（finally clear）」断言的是已删除的 ThreadLocal 槽位；
        //   现语义 = 无进程级残留 —— 新建 ctx 恒为 null（值只活在本次压缩的 ctx 上，不可能串台）。
        assertThat(new CompactConversationContext().getCacheSafeParams())
            .as("无进程级槽位：新 ctx 恒 null（值按上下文作用域，跨压缩不可能泄漏）").isNull();
    }

    /**
     * [RES-R4-1] firstParty gate 接线：ctx.useGlobalCacheScope()=true 时 manual 传统路径产物
     * CacheSafeParams.useGlobalCacheScope()==true（当前 6 参重载恒 false → RED）。WHY（规则 9）:
     * 09 §十 R4-1 决策要求 manual /compact 在 firstParty 部署（baseUrl 含 api.anthropic.com 且未
     * 禁用 experimental betas）下 fork 缓存共享命中 —— gate 是 fork 发送边界 split 模式
     * （boundary→global）的决定因子，gate 恒 false 则 cacheScope 与主线程不一致 → 缓存永不命中。
     */
    @Test
    @DisplayName("[RES-R4-1] manual 传统路径: firstParty gate=true 注入 ctx → CacheSafeParams.useGlobalCacheScope()==true")
    void manualTraditionalPathFirstPartyGateCarriedToCacheSafeParams() {
        ToolUseContext tuc = baseContext();
        SystemPromptContextProvider sysCtx = new SystemPromptContextProvider(
            "2026-08-06",
            new UserContextProvider() {
                @Override
                public String claudeMd() {
                    return "项目指令";
                }

                @Override
                public String currentDate(String sessionStartDate) {
                    return "Today's date is " + sessionStartDate + ".";
                }
            },
            new GitStatusProvider() {
                @Override
                public String getGitStatus() {
                    return "GIT-BLOCK";
                }
            });

        List<ChatMessageDto> preCompact = List.of(
            msg("m1", Role.user, "hi"),
            msg("m2", Role.assistant, "yo"),
            msg("m3", Role.user, "how are you"));
        AtomicReference<CacheSafeParams> seenDuringSummarize = new AtomicReference<>();
        // [批 5a] 同 site 1：显式载体 = CompactConversationContext
        AtomicReference<CompactConversationContext> ccRef = new AtomicReference<>();
        CompactCommandContext c = ctx(preCompact, null, null,
            (m, p, t) -> {
                seenDuringSummarize.set(ccRef.get().getCacheSafeParams());
                return new CompactConversation.SummaryResult("summary ok", null);
            },
            new ArrayList<>(), new AbortController(), () -> { },
            tuc, sysCtx, null, "CUSTOM-PROMPT", true, () -> false);  // firstParty gate（REQ-R4-3）
        ccRef.set(c.compactConversationContextSupplier().get());

        CompactCommand.CompactCommandResult result = CompactCommand.call("  ", c);

        assertThat(result.compactionResult()).isNotNull();
        CacheSafeParams cs = seenDuringSummarize.get();
        assertThat(cs).isNotNull();
        // gate 值随 CacheSafeParams 携带（fork 发送边界 split 模式决定因子，REQ-R4-1/3）
        assertThat(cs.useGlobalCacheScope()).isTrue();
        assertThat(new CompactConversationContext().getCacheSafeParams())
            .as("无进程级槽位：新 ctx 恒 null（原 Holder 槽位断言的重表达）").isNull();
    }

    @Test
    @DisplayName("[IMP-A2-1] manual 传统路径: compactConversation 内部 notifyCompaction 接线（CC compact.ts:698-699）——feature 开触发复位基线，feature 关 no-op")
    void manualTraditionalPathWiresNotifyCompaction() {
        List<ChatMessageDto> preCompact = List.of(
            msg("m1", Role.user, "hi"),
            msg("m2", Role.assistant, "yo"),
            msg("m3", Role.user, "how are you"));

        // gate=true → 传统压缩成功后 notifyCompaction 触发一次（cache-read 基线复位，
        // 对齐 CC compact.ts:698-699 feature('PROMPT_CACHE_BREAK_DETECTION') 门控内调用）
        List<String> notifyCallsOn = new ArrayList<>();
        CompactCommandContext cOn = ctx(preCompact, null, null,
            (m, p, t) -> new CompactConversation.SummaryResult("summary ok", null),
            new ArrayList<>(), new AbortController(),
            () -> notifyCallsOn.add("notified"),
            null, null, null, null, false, () -> true);
        CompactCommand.CompactCommandResult resultOn = CompactCommand.call("  ", cOn);
        assertThat(resultOn.compactionResult()).isNotNull();
        assertThat(notifyCallsOn).containsExactly("notified");

        // gate=false → 不触发（对齐 CC feature 门控短路；与 SM 成功链 :242-244 同门）
        List<String> notifyCallsOff = new ArrayList<>();
        CompactCommandContext cOff = ctx(preCompact, null, null,
            (m, p, t) -> new CompactConversation.SummaryResult("summary ok", null),
            new ArrayList<>(), new AbortController(),
            () -> notifyCallsOff.add("notified"),
            null, null, null, null, false, () -> false);
        CompactCommand.CompactCommandResult resultOff = CompactCommand.call("  ", cOff);
        assertThat(resultOff.compactionResult()).isNotNull();
        assertThat(notifyCallsOff).isEmpty();
    }

    /** 最小 ToolUseContext（8 参兼容构造器 · 对齐 CacheSharingParamsBuilderTest.baseContext）。 */
    private static ToolUseContext baseContext() {
        return new ToolUseContext(
            com.nexusai.application.agent.subagent.AgentContext.createAgentId(), "sess-" + java.util.UUID.randomUUID().toString().substring(0, 8), PermissionMode.DEFAULT,
            Map.of(), List.of(), "", new AbortController(), List.of());
    }
    @Test
    @DisplayName("[批 5a-2] manual /compact 成功收尾链把 ctx.warningPushContext() 传给 CompactWarningState → 真实推达 STOMP")
    void manualPath_passesWarningPushContextToState() {
        // WHY（规则九）：manual /compact 的成功链有 3 个 suppressCompactWarning 调用点；它们必须拿到
        //   CompactCommandContext.warningPushContext()（而非 null），否则前端「Context low」横幅在手动
        //   压缩后不会复位/更新 —— 且旧实现没有任何断言守这条接线。
        //   ⛔ 判别力：把任一调用点的实参改成 null ⇒ 本用例转红（已反向实验验证）。
        java.util.List<com.nexusai.application.agent.AgentEvent.TokenWarning> pushes = new ArrayList<>();
        var pushCtx = new com.nexusai.application.agent.compact.CompactWarningState.SessionPushContext(
            SESSION, pushes::add);
        List<ChatMessageDto> preCompact = List.of(
            msg("m1", Role.user, "hi"), msg("m2", Role.assistant, "hello"));

        CompactCommandContext c = ctxWithWarningPush(preCompact, null,
            (m, p, t2) -> new CompactConversation.SummaryResult("summary ok", null), pushCtx);

        CompactCommand.CompactCommandResult result = CompactCommand.call("  ", c);

        assertThat(result.compactionResult()).as("前置：压缩真的跑过（否则下面的空断言无意义）").isNotNull();
        assertThat(pushes).as("manual 成功链必须推送 token_warning（前端横幅依赖）").isNotEmpty();
        assertThat(pushes.get(0).sessionId()).as("载荷会话归属正确").isEqualTo(SESSION);
    }

    // ════════════════════════════════════════════════════════════════════
    // [Fix-PreCompact-Guard] /compact 标准路径 + reactive-only 路径阻断闭环
    // ════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[Fix-PreCompact-Guard] manual /compact 标准路径被 PreCompact 阻断：原文无 Error prefix、单条 warning、跳过收尾清理、CompactEnd+NULL 闭合")
    void manualCompact_preCompactHookBlocked_preservesRawMessageWithoutErrorPrefixAndSkipsCleanup() {
        CommandHook hook = new CommandHook("manual-gate.sh", null, null, null, null, null, null, null);
        GenericHook.HookResult exit2 = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult("", "manual deny", "manual deny", 2, false, false),
            hook, "PreCompact");
        HookRegistry registry = new HookRegistry();
        registry.register("manual-precompact-block", ev -> exit2, HookEventType.PRE_COMPACT);

        AtomicInteger summaryCalls = new AtomicInteger();
        AtomicInteger clearCacheCalls = new AtomicInteger();
        List<CompactProgressEvent> events = new ArrayList<>();
        List<CompactConversation.CompactionNotification> notifications = new ArrayList<>();
        List<SDKStatus> sdkStatuses = new ArrayList<>();
        SessionMemoryService.setLastSummarizedMessageId(SESSION, "keep-cursor-m1");

        CompactConversationContext cc = new CompactConversationContext()
            .setSessionId(SESSION)
            .setAgentId(AGENT)
            .setModel("claude-sonnet-4-5")
            .setQuerySource("compact")
            .setHookRegistry(registry)
            .setOnCompactProgress(events::add)
            .setNotification(notifications::add)
            .setSdkStatusSetter(sdkStatuses::add)
            .setSummaryProducer((m, p, t) -> {
                summaryCalls.incrementAndGet();
                return new CompactConversation.SummaryResult("never", null);
            });

        List<ChatMessageDto> history = List.of(
            msg("m1", Role.user, "hi"),
            msg("m2", Role.assistant, "hello"));
        CompactCommandContext cmdCtx = new CompactCommandContext(
            history, SESSION, AGENT, "compact", false, new AbortController(),
            null, new MicroCompactor(), null, () -> cc, () -> { }, clearCacheCalls::incrementAndGet,
            null, null, null, null, null, false, () -> false, null, events::add);

        assertThatThrownBy(() -> CompactCommand.call("", cmdCtx))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Compaction blocked by PreCompact hook: [manual-gate.sh]: manual deny")
            .satisfies(ex -> assertThat(ex.getMessage()).doesNotStartWith(CompactCommand.ERROR_PREFIX))
            .hasCauseInstanceOf(PreCompactBlockedException.class);

        assertThat(summaryCalls.get()).isZero();
        assertThat(clearCacheCalls.get()).as("阻断不得执行成功收尾链").isZero();
        assertThat(SessionMemoryService.getLastSummarizedMessageId(SESSION)).isEqualTo("keep-cursor-m1");
        assertThat(events).noneMatch(e -> e instanceof CompactProgressEvent.CompactStart);
        assertThat(events).anyMatch(e -> e instanceof CompactProgressEvent.CompactEnd);
        assertThat(sdkStatuses.get(sdkStatuses.size() - 1)).isEqualTo(SDKStatus.NULL);
        assertThat(notifications).hasSize(1);
        assertThat(notifications.get(0).key()).isEqualTo("compaction-blocked-by-hook");
        assertThat(notifications.get(0).color()).isEqualTo("warning");
    }

    @Test
    @DisplayName("[Fix-PreCompact-Guard] reactive-only /compact 被 PreCompact 阻断：reactiveCompactOnPromptTooLong=0、CompactStart=0、原文无 Error prefix、CompactEnd+NULL 闭合")
    void reactiveOnlyCompact_preCompactHookBlocked_skipsReactiveCompactorAndPreservesRawMessage() {
        CommandHook hook = new CommandHook("reactive-gate.sh", null, null, null, null, null, null, null);
        GenericHook.HookResult decisionBlock = CommandHookExecutor.toHookResult(
            new CommandHookExecutor.CommandHookResult(
                "{\"decision\":\"block\",\"reason\":\"reactive deny\"}", "", "", 0, false, false),
            hook, "PreCompact");
        HookRegistry registry = new HookRegistry();
        registry.register("reactive-precompact-block", ev -> decisionBlock, HookEventType.PRE_COMPACT);

        AtomicInteger reactiveCalls = new AtomicInteger();
        AtomicInteger clearCacheCalls = new AtomicInteger();
        List<CompactProgressEvent> events = new ArrayList<>();
        List<CompactConversation.CompactionNotification> notifications = new ArrayList<>();
        List<SDKStatus> sdkStatuses = new ArrayList<>();

        ReactiveCompactor reactiveOnly = new ReactiveCompactor(
            msgs -> 200_000,
            (prompt, msgs, ctx) -> new CompactConversation.SummaryResult("never", null)) {
            @Override
            public boolean isReactiveOnlyMode() {
                return true;
            }

            @Override
            public ReactiveCompactor.ReactiveCompactOutcome reactiveCompactOnPromptTooLong(
                    List<ChatMessageDto> messages, CompactConversationContext ccCtx, String customInstructions) {
                reactiveCalls.incrementAndGet();
                return super.reactiveCompactOnPromptTooLong(messages, ccCtx, customInstructions);
            }
        };

        CompactConversationContext cc = new CompactConversationContext()
            .setSessionId(SESSION)
            .setAgentId(AGENT)
            .setModel("claude-sonnet-4-5")
            .setQuerySource("compact")
            .setHookRegistry(registry)
            .setOnCompactProgress(events::add)
            .setNotification(notifications::add)
            .setSdkStatusSetter(sdkStatuses::add);

        List<ChatMessageDto> history = List.of(
            msg("m1", Role.user, "hi"),
            msg("m2", Role.assistant, "hello"));
        CompactCommandContext cmdCtx = new CompactCommandContext(
            history, SESSION, AGENT, "compact", false, new AbortController(),
            null, new MicroCompactor(), reactiveOnly, () -> cc, () -> { }, clearCacheCalls::incrementAndGet,
            null, null, null, null, null, false, () -> false, null, events::add);

        assertThatThrownBy(() -> CompactCommand.call("focus", cmdCtx))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Compaction blocked by PreCompact hook: [reactive-gate.sh]: reactive deny")
            .satisfies(ex -> assertThat(ex.getMessage()).doesNotStartWith(CompactCommand.ERROR_PREFIX))
            .hasCauseInstanceOf(PreCompactBlockedException.class);

        assertThat(reactiveCalls.get()).as("reactive-only 阻断后不得调用 reactiveCompactOnPromptTooLong").isZero();
        assertThat(clearCacheCalls.get()).isZero();
        assertThat(events).anyMatch(e -> e instanceof CompactProgressEvent.HooksStart hs
            && hs.hookType() == CompactProgressEvent.HooksStart.HookType.PRE_COMPACT);
        assertThat(events).noneMatch(e -> e instanceof CompactProgressEvent.CompactStart);
        assertThat(events).anyMatch(e -> e instanceof CompactProgressEvent.CompactEnd);
        assertThat(sdkStatuses.get(sdkStatuses.size() - 1)).isEqualTo(SDKStatus.NULL);
        assertThat(notifications).hasSize(1);
        assertThat(notifications.get(0).key()).isEqualTo("compaction-blocked-by-hook");
        assertThat(notifications.get(0).color()).isEqualTo("warning");
    }

}
