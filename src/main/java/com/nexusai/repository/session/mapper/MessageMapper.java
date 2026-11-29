package com.nexusai.repository.session.mapper;

import com.mybatisflex.core.BaseMapper;
import com.nexusai.repository.session.entity.MessageRecord;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface MessageMapper extends BaseMapper<MessageRecord> {

    /**
     * [订阅收窄 2026-11-29] 时间点之后有消息的会话 id（去重）—— 供前端只订阅「今天活跃」的会话。
     *
     * <p><b>为什么两个参数</b>：{@code messages.created_at} 有<u>两种实际形态</u>：
     * <ol>
     *   <li>本仓所有写路径（ChatService / MessageService）显式写入
     *       {@code OffsetDateTime.toString()}（本地偏移，如 {@code 2026-11-29T14:30:01.965+08:00}）；
     *       实测存量 270k 行<b>全部</b>是这种形态。</li>
     *   <li>表 schema 初始定义带 {@code DEFAULT (datetime('now'))}（UTC 短格式
     *       {@code yyyy-MM-dd HH:mm:ss}）—— 未显式 set created_at 的历史/第三方写入可能残留该形态。</li>
     * </ol>
     * 两种形态做纯字典序比较时不能共用一个阈值（ISO 的 'T' &gt; 空格的 ' '，混比会误纳入前一天），
     * 故拆两个阈值：ISO 分支用本地格式的本地 0 点；短格式分支用「本地 0 点换算到 UTC」的短格式，
     * 并以 {@code instr(created_at,'T')=0} 把两种形态严格分流。
     *
     * <p><b>性能口径（别被索引名骗）</b>：{@code WHERE} 里是 {@code OR} + {@code instr()}，
     * SQLite <b>用不上</b> {@code idx_messages_session(session_id, created_at)}（前导列 session_id
     * 无等值条件，{@code instr()} 又是函数）⇒ 实际是 <b>messages 全表扫描</b>。
     * 实测 270k 行量级为几十到一百毫秒，调用方按 30s 一次可接受。
     * 若将来行数继续涨到明显卡顿：先给 {@code created_at} 加单列索引（两个分支各自可走范围扫描），
     * 再考虑把 DISTINCT 结果缓存。
     *
     * @param sinceIso      本地自然日 0 点（ISO 形态阈值，如 {@code 2026-11-29T00:00}）
     * @param sinceUtcShort 本地自然日 0 点换算到 UTC 的短格式（如 {@code 2026-11-28 16:00:00}）
     * @return 命中的 session_id（去重、按 id 稳定排序）
     */
    @Select("SELECT DISTINCT session_id FROM messages "
        + "WHERE created_at >= #{sinceIso} "
        + "OR (instr(created_at, 'T') = 0 AND created_at >= #{sinceUtcShort}) "
        + "ORDER BY session_id")
    List<String> selectSessionIdsSince(@Param("sinceIso") String sinceIso,
                                       @Param("sinceUtcShort") String sinceUtcShort);

    /**
     * [held-state V326] 待确认来信状态迁移 · <b>单条条件 UPDATE</b>（应用层枚举，不落 CHECK）。
     *
     * <p>只改 {@code held_state='pending'} 的行 ⇒ 幂等 + 并发安全：
     * 第二次调用 / 已被拒绝 / 已投递的行 ⇒ 0（调用方不得把 0 当失败重试，最多记日志）。
     *
     * @param id          消息 id（= PeerEnvelope.messageId）
     * @param sessionId   目标会话（含在 WHERE 内，防跨会话误改）
     * @param heldState   目标状态（{@link com.nexusai.domain.session.MessageService#HELD_STATE_DELIVERED}
     *                    或 {@link com.nexusai.domain.session.MessageService#HELD_STATE_DECLINED}）
     * @return 受影响行数（1 = 本次迁移成功；0 = 行不存在 / 不是 pending）
     */
    @Update("UPDATE messages SET held_state = #{heldState} "
        + "WHERE id = #{id} AND session_id = #{sessionId} AND held_state = 'pending'")
    int transitionHeldState(@Param("id") String id, @Param("sessionId") String sessionId,
                            @Param("heldState") String heldState);

    /**
     * [held-state V326] 批准后消费落地：把 hold 时写入的 pending 行<b>原地</b>升级为 delivered，
     * 并用投递侧的权威投影覆盖来源字段（同 id 幂等，⛔ 不插入第二行）。
     *
     * <p>只命中 {@code held_state='pending'} 的行 ⇒ 已 delivered / declined / 普通消息（NULL）均 0。
     *
     * @param id               消息 id（= PeerEnvelope.messageId）
     * @param sessionId        目标会话
     * @param author           user 行作者（peer = 来源 sessionId）
     * @param subtype          行 subtype（peer = agent_message）
     * @param structuredOutput 结构化载荷 JSON（peer_source 投影；按调用方给定值原样覆盖）
     * @param queuedOrigin     排队来源标记（peer）
     * @return 受影响行数（1 = 本次升级成功；0 = 行不存在 / 不是 pending）
     */
    @Update("UPDATE messages SET held_state = 'delivered', author = COALESCE(#{author}, author), "
        + "subtype = COALESCE(#{subtype}, subtype), "
        + "structured_output = COALESCE(#{structuredOutput}, structured_output), "
        + "queued_origin = COALESCE(#{queuedOrigin}, queued_origin), is_meta = 1 "
        + "WHERE id = #{id} AND session_id = #{sessionId} AND held_state = 'pending'")
    int deliverHeldRow(@Param("id") String id, @Param("sessionId") String sessionId,
                       @Param("author") String author, @Param("subtype") String subtype,
                       @Param("structuredOutput") String structuredOutput,
                       @Param("queuedOrigin") String queuedOrigin);
}
