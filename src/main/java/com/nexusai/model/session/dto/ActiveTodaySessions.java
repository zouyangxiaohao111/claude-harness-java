package com.nexusai.model.session.dto;

import java.util.List;

/**
 * [订阅收窄 2026-11-29] {@code GET /api/v1/sessions/active-today} 响应。
 *
 * <p>前端只对「本地自然日有消息」的会话常驻订阅 status / permission topic（其余历史会话
 * 切到它时由当前会话订阅补齐）——根治重启后一条连接订 500+ 个 topic。
 *
 * @param ids 本地自然日（系统时区）内 messages.created_at 命中的会话 id（去重、稳定排序）
 */
public record ActiveTodaySessions(List<String> ids) {
}