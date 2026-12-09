package com.nexusai.kb.app.memory;

import java.util.function.Supplier;

/**
 * 记忆主体作用域（批次 W9）。
 *
 * <p>单机默认主体为 {@link #LOCAL_SUBJECT}（{@code local_user:default}）；
 * 多用户宿主可通过 {@link #installSubjectSource(Supplier)} 接入统一用户来源，
 * 所有调用点、表结构与 SQL 无需改动。
 *
 * @param subjectId 主体标识
 */
public record KbMemoryScope(String subjectId) {

    /** 单机主体的固定标识。 */
    public static final String LOCAL_SUBJECT = "local_user:default";

    private static volatile Supplier<String> subjectSource = () -> LOCAL_SUBJECT;

    /**
     * 安装主体标识源；传入 {@code null} 恢复默认 {@value #LOCAL_SUBJECT}。
     */
    public static void installSubjectSource(Supplier<String> source) {
        subjectSource = source == null ? () -> LOCAL_SUBJECT : source;
    }

    /**
     * 当前请求的主体。
     */
    public static KbMemoryScope current() {
        Supplier<String> src = subjectSource;
        String subject = src == null ? null : src.get();
        return new KbMemoryScope(subject == null || subject.isBlank() ? LOCAL_SUBJECT : subject.trim());
    }
}
