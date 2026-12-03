package com.nexusai.application.agent.tasks;

import com.nexusai.application.agent.tool.AbortController;
import jakarta.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 异步 Agent 终态化封装 · 对齐 CC LocalAgentTask.tsx:197-262 lifecycle cleanup.
 *
 * <p>异步 sub-agent worker 完成后, 统一通过本类写入 BackgroundTaskRunner 终态:
 * <ul>
 *   <li>{@code result != null} → {@link BackgroundTaskRunner#completeOwnedAsyncAgent} / {@link BackgroundTaskRunner#completeAsyncAgent}</li>
 *   <li>{@code result == null} → {@link BackgroundTaskRunner#failOwnedAsyncAgent} / {@link BackgroundTaskRunner#failAsyncAgent}</li>
 *   <li>{@link #finalizeKilled} / {@link #finalizeKilledOwned} → {@link BackgroundTaskRunner#killOwnedAsyncAgent} / {@link BackgroundTaskRunner#killAsyncAgent}</li>
 * </ul>
 *
 * <p>[Fix-Recovery-Finalizer] 异步 worker 必须经 {@link #owned} 或 3 参构造器绑定本次注册的
 * {@code (expectedOwnerSessionId, expectedAbortController)}，所有终态方法全部路由到 runner owned API，
 * 绝不降级调用 unowned 方法。旧单参构造与旧 3 方法原样保留供非 worker 外部调用者使用。
 */
public final class AsyncAgentFinalizer {

    private final BackgroundTaskRunner runner;
    @Nullable
    private final String expectedOwnerSessionId;
    @Nullable
    private final AbortController expectedAbortController;
    private final boolean ownedMode;

    public AsyncAgentFinalizer(BackgroundTaskRunner runner) {
        if (runner == null) {
            throw new IllegalArgumentException("runner 不能为 null");
        }
        this.runner = runner;
        this.expectedOwnerSessionId = null;
        this.expectedAbortController = null;
        this.ownedMode = false;
    }

    /**
     * [Fix-Recovery-Finalizer] 绑定代际所有权的 finalizer 构造器；异步 worker 必须使用本构造器。
     */
    public AsyncAgentFinalizer(BackgroundTaskRunner runner,
                               @Nullable String expectedOwnerSessionId,
                               AbortController expectedAbortController) {
        if (runner == null) {
            throw new IllegalArgumentException("runner 不能为 null");
        }
        if (expectedAbortController == null) {
            throw new IllegalArgumentException("expectedAbortController 不能为 null");
        }
        this.runner = runner;
        this.expectedOwnerSessionId = expectedOwnerSessionId;
        this.expectedAbortController = expectedAbortController;
        this.ownedMode = true;
    }

    /** 工厂方法：创建绑定代际所有权的 finalizer。 */
    public static AsyncAgentFinalizer owned(BackgroundTaskRunner runner,
                                            @Nullable String expectedOwnerSessionId,
                                            AbortController expectedAbortController) {
        return new AsyncAgentFinalizer(runner, expectedOwnerSessionId, expectedAbortController);
    }

    /**
     * 终态化入口 (completed / failed).
     * 若本实例处于 owned 模式，自动走 {@link #finalizeOwned}，绝不降级到 unowned 方法。
     */
    public void finalize(String taskId, AsyncAgentResult result) {
        if (ownedMode) {
            finalizeOwned(taskId, result);
            return;
        }
        if (result == null) {
            log.info("AsyncAgentFinalizer: result=null, 走失败路径 task={}", taskId);
            runner.failAsyncAgent(taskId, "null result");
            return;
        }
        log.info("AsyncAgentFinalizer: 写入完成结果 task={} summaryLen={} toolCount={} durationMs={} totalTokens={}",
            taskId, result.summary() != null ? result.summary().length() : 0,
            result.totalToolUseCount(), result.totalDurationMs(), result.totalTokens());
        runner.completeAsyncAgent(taskId, result);
    }

    /**
     * [Fix-Recovery-Finalizer] owned 终态化入口 (completed / failed)；代际/owner 不符返回 {@code false} 且零副作用。
     */
    public boolean finalizeOwned(String taskId, AsyncAgentResult result) {
        requireOwned();
        if (result == null) {
            boolean failed = runner.failOwnedAsyncAgent(
                taskId, expectedOwnerSessionId, expectedAbortController, "null result");
            log.info("AsyncAgentFinalizer.finalizeOwned: result=null, 走失败路径 task={} transitioned={}",
                taskId, failed);
            return failed;
        }
        boolean completed = runner.completeOwnedAsyncAgent(
            taskId, expectedOwnerSessionId, expectedAbortController, result);
        log.info("AsyncAgentFinalizer.finalizeOwned: task={} transitioned={} summaryLen={} toolCount={} durationMs={} totalTokens={}",
            taskId, completed, result.summary() != null ? result.summary().length() : 0,
            result.totalToolUseCount(), result.totalDurationMs(), result.totalTokens());
        return completed;
    }

    /**
     * 失败终态路由 · 若本实例处于 owned 模式，自动走 {@link #finalizeFailedOwned}，绝不降级。
     */
    public void finalizeFailed(String taskId, String error) {
        if (ownedMode) {
            finalizeFailedOwned(taskId, error);
            return;
        }
        log.info("AsyncAgentFinalizer: 写入失败结果 task={} errLen={}",
            taskId, error != null ? error.length() : 0);
        runner.failAsyncAgent(taskId, error);
    }

    /**
     * [Fix-Recovery-Finalizer] owned 失败终态路由；代际/owner 不符返回 {@code false} 且零副作用。
     */
    public boolean finalizeFailedOwned(String taskId, String error) {
        requireOwned();
        boolean failed = runner.failOwnedAsyncAgent(
            taskId, expectedOwnerSessionId, expectedAbortController, error);
        log.info("AsyncAgentFinalizer.finalizeFailedOwned: task={} transitioned={} errLen={}",
            taskId, failed, error != null ? error.length() : 0);
        return failed;
    }

    /**
     * killed 三态路由 · 若本实例处于 owned 模式，自动走 {@link #finalizeKilledOwned}，绝不降级。
     */
    public void finalizeKilled(String taskId, AsyncAgentResult result) {
        if (ownedMode) {
            finalizeKilledOwned(taskId, result);
            return;
        }
        if (result == null) {
            log.info("AsyncAgentFinalizer.finalizeKilled: result=null, 走失败路径 task={}", taskId);
            runner.failAsyncAgent(taskId, "null result (killed path)");
            return;
        }
        boolean killed = runner.killAsyncAgent(taskId, result);
        log.info("AsyncAgentFinalizer.finalizeKilled: task={} killed={} partialLen={} totalTokens={}",
            taskId, killed, result.summary() != null ? result.summary().length() : 0,
            result.totalTokens());
    }

    /**
     * [Fix-Recovery-Finalizer] owned killed 三态路由；代际/owner 不符返回 {@code false} 且零副作用。
     */
    public boolean finalizeKilledOwned(String taskId, AsyncAgentResult result) {
        requireOwned();
        if (result == null) {
            boolean failed = runner.failOwnedAsyncAgent(
                taskId, expectedOwnerSessionId, expectedAbortController, "null result (killed path)");
            log.info("AsyncAgentFinalizer.finalizeKilledOwned: result=null, 走失败路径 task={} transitioned={}",
                taskId, failed);
            return failed;
        }
        boolean killed = runner.killOwnedAsyncAgent(
            taskId, expectedOwnerSessionId, expectedAbortController, result);
        log.info("AsyncAgentFinalizer.finalizeKilledOwned: task={} killed={} partialLen={} totalTokens={}",
            taskId, killed, result.summary() != null ? result.summary().length() : 0,
            result.totalTokens());
        return killed;
    }

    private void requireOwned() {
        if (!ownedMode || expectedAbortController == null) {
            throw new IllegalStateException(
                "AsyncAgentFinalizer is not bound to an owned generation (missing expectedAbortController)");
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AsyncAgentFinalizer.class);
}