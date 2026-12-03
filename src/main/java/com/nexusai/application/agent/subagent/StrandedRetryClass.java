package com.nexusai.application.agent.subagent;

/**
 * Stranded pending 普通消息重试分类（对齐 CC 2.1.334 {@code yse/qnt/EK}）：
 * <ul>
 *   <li>{@link #IN_PROGRESS}：并发重拉/活体竞态 — 可重试，递增 attempt，不消耗 5 次瞬态配额；</li>
 *   <li>{@link #STILL_STOPPING}：旧执行体已 abort 尚未逐出 — 可重试，递增 attempt，不消耗 5 次瞬态配额；</li>
 *   <li>{@link #TRANSIENT}：显式 typed 瞬态锁/执行器竞争 — 可重试，递增 attempt，消耗 5 次瞬态配额；</li>
 *   <li>{@link #TERMINAL}：确定终态失败（停止/权限拒/缺 team/owner 冲突/坏历史/满槽/未知异常）— 0 重试直达终态。</li>
 * </ul>
 */
public enum StrandedRetryClass {
    IN_PROGRESS,
    STILL_STOPPING,
    TRANSIENT,
    TERMINAL;

    public boolean isRetryable() {
        return this == IN_PROGRESS || this == STILL_STOPPING || this == TRANSIENT;
    }
}
