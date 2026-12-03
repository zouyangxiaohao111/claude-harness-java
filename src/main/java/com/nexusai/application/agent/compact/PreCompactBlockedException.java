package com.nexusai.application.agent.compact;

/**
 * PreCompact hook 阻断异常 · 对齐 CC {@code Qse} / {@code Jse}（CC 2.1.334 exe=357430483）。
 *
 * <p>当任一 PreCompact hook 返回阻断（非 JSON exit 2、exit 2 + JSON、JSON {@code decision:"block"} 或
 * 阻断型 function hook）时，由 {@link CompactConversation#throwIfPreCompactBlocked} 在
 * {@code CompactStart} 与摘要 Provider 之前抛出，保留原完整历史并允许会话继续。
 */
public final class PreCompactBlockedException extends RuntimeException {

    public static final String PREFIX = "Compaction blocked by PreCompact hook";

    private final String blockedBy;
    private final boolean blockedByOrganization;

    public PreCompactBlockedException(String blockedBy, boolean blockedByOrganization) {
        super(PREFIX + ": " + (blockedBy != null ? blockedBy : ""));
        this.blockedBy = blockedBy;
        this.blockedByOrganization = blockedByOrganization;
    }

    public String blockedBy() {
        return blockedBy;
    }

    public boolean blockedByOrganization() {
        return blockedByOrganization;
    }
}
