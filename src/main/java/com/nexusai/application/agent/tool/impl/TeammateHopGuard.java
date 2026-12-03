package com.nexusai.application.agent.tool.impl;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 同会话 Teammate / Subagent 普通消息 Hop50 内存守卫（对齐 Claude Code 2.1.334 {@code hyn}, exe=381,759,013）。
 *
 * <p><b>多会话 JVM 隔离约束</b>：
 * <ul>
 *   <li>无 static 全局单例、无 sysprop 当前会话状态；状态按 {@code (ownerSessionId, MemberPair(canonicalA, canonicalB))} 严格分桶隔离。</li>
 *   <li>同一 {@code ownerSessionId} 的增计数、第三方重置、主会话重置与 {@link #clearSession} 全部经
 *       {@link ConcurrentHashMap#compute} / {@link ConcurrentHashMap#computeIfPresent} 线性化，
 *       绝不持有脱 map 的旧桶引用。</li>
 *   <li>配对归属判断使用规范键精确等值 {@code first.equals(r) || second.equals(r)}，杜绝 CC {@code p.includes(r)} 子串误删。</li>
 *   <li>纯内存，不落盘，不修改 {@code PeerLoopBrake}。</li>
 * </ul>
 */
public final class TeammateHopGuard {

    /** 默认连续来回阈值（对齐 CC {@code hyn} 默认 50：1..50 放行，第 51 次拒绝）。 */
    static final int DEFAULT_MAX_HOPS = 50;

    private static final String NO_SESSION_BUCKET = "__no_session__";

    /** 会话内无序规范成员二元对。 */
    record MemberPair(String first, String second) {
        static MemberPair of(String a, String b) {
            return a.compareTo(b) <= 0 ? new MemberPair(a, b) : new MemberPair(b, a);
        }

        boolean involves(String member) {
            return first.equals(member) || second.equals(member);
        }
    }

    private final ConcurrentHashMap<String, Map<MemberPair, Integer>> countsBySession =
        new ConcurrentHashMap<>();

    private volatile int maxHops;

    public TeammateHopGuard() {
        this(DEFAULT_MAX_HOPS);
    }

    public TeammateHopGuard(int configuredMaxHops) {
        this.maxHops = resolveLimit(configuredMaxHops);
    }

    static int resolveLimit(int configuredMaxHops) {
        return configuredMaxHops >= 1 ? configuredMaxHops : DEFAULT_MAX_HOPS;
    }

    public int maxHops() {
        return maxHops;
    }

    /** 仅测试配置阈值（{@code < 1} 时按 CC 规则回落 50）。 */
    void setMaxHopsForTest(int configuredMaxHops) {
        this.maxHops = resolveLimit(configuredMaxHops);
    }

    static String canonicalMemberKey(String id) {
        return id.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeSessionKey(String ownerSessionId) {
        return (ownerSessionId != null && !ownerSessionId.isBlank())
            ? ownerSessionId.trim() : NO_SESSION_BUCKET;
    }

    /**
     * 记录一次普通消息投递并判定是否放行（对齐 CC {@code hyn(session, sender, recipient)}）。
     *
     * <ul>
     *   <li>{@code canonicalSenderId == null/blank}（主会话 / 人类直发）：删除该会话桶内所有含 {@code r} 的旧 pair，恒返回 {@code true}。</li>
     *   <li>{@code n != r}（正常/第三方发送）：先删除桶内所有 {@code !pair.equals(current) && pair.involves(r)} 的旧 pair，再对 {@code (n, r)} 计数 +1，{@code next <= maxHops} 放行。</li>
     *   <li>{@code n == r}（自发边界）：不删除含 {@code r} 的其他 pair，对 {@code (r, r)} 计数 +1 并按 {@code next <= maxHops} 判定。</li>
     * </ul>
     */
    public boolean recordAndAdmit(String ownerSessionId,
                                  String canonicalSenderId,
                                  String canonicalRecipientId) {
        if (canonicalRecipientId == null || canonicalRecipientId.isBlank()) {
            return true;
        }
        String sessionKey = normalizeSessionKey(ownerSessionId);
        String recipient = canonicalMemberKey(canonicalRecipientId);
        String sender = (canonicalSenderId != null && !canonicalSenderId.isBlank())
            ? canonicalMemberKey(canonicalSenderId) : null;
        int limit = this.maxHops;
        boolean[] admitted = {true};

        countsBySession.compute(sessionKey, (k, existing) -> {
            if (sender == null) {
                if (existing != null) {
                    existing.keySet().removeIf(pair -> pair.involves(recipient));
                }
                admitted[0] = true;
                return (existing == null || existing.isEmpty()) ? null : existing;
            }
            Map<MemberPair, Integer> bucket = existing != null ? existing : new HashMap<>();
            MemberPair current = MemberPair.of(sender, recipient);
            if (!sender.equals(recipient)) {
                bucket.keySet().removeIf(pair -> !pair.equals(current) && pair.involves(recipient));
            }
            int next = bucket.merge(current, 1, Integer::sum);
            admitted[0] = next <= limit;
            return bucket;
        });
        return admitted[0];
    }

    /**
     * 显式清空某会话内指定收件人的所有旧 pair（与主会话/人类直发重置同语义）。
     */
    public void resetForRecipient(String ownerSessionId, String canonicalRecipientId) {
        if (canonicalRecipientId == null || canonicalRecipientId.isBlank()) {
            return;
        }
        String sessionKey = normalizeSessionKey(ownerSessionId);
        String recipient = canonicalMemberKey(canonicalRecipientId);
        countsBySession.computeIfPresent(sessionKey, (k, existing) -> {
            existing.keySet().removeIf(pair -> pair.involves(recipient));
            return existing.isEmpty() ? null : existing;
        });
    }

    /**
     * 清理指定会话的全部 hop 计数（供后续 {@code Fix-Lifecycle} 在 {@code SessionService.delete} 接线防内存泄漏）。
     * 与 {@link #recordAndAdmit} / {@link #resetForRecipient} 同经 {@code computeIfPresent} 原子串行化，
     * 绝不产生脱 map 旧桶引用。
     */
    public void clearSession(String ownerSessionId) {
        if (ownerSessionId == null || ownerSessionId.isBlank()) {
            return;
        }
        countsBySession.computeIfPresent(ownerSessionId.trim(), (k, existing) -> null);
    }

    /** 包级线性化观测（单测用）。 */
    int pairCount(String ownerSessionId, String canonicalA, String canonicalB) {
        if (canonicalA == null || canonicalA.isBlank() || canonicalB == null || canonicalB.isBlank()) {
            return 0;
        }
        String sessionKey = normalizeSessionKey(ownerSessionId);
        MemberPair pair = MemberPair.of(canonicalMemberKey(canonicalA), canonicalMemberKey(canonicalB));
        int[] value = {0};
        countsBySession.computeIfPresent(sessionKey, (k, existing) -> {
            value[0] = existing.getOrDefault(pair, 0);
            return existing;
        });
        return value[0];
    }

    /** 包级观测：该会话当前是否在表内持有任何 hop 状态。 */
    boolean hasSessionState(String ownerSessionId) {
        if (ownerSessionId == null || ownerSessionId.isBlank()) {
            return false;
        }
        return countsBySession.containsKey(Objects.requireNonNull(ownerSessionId).trim());
    }
}
