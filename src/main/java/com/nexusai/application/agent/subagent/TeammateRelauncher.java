package com.nexusai.application.agent.subagent;

import java.util.List;

/**
 * 逐出 teammate 的 in-process 重拉缝 · 对齐 CC {@code resumeInProcessTeammate}
 * （claude.exe 2.1.328 偏移 356099332：{@code rwe} 读 transcript → 同一变形链 →
 * {@code spawnInProcessTeammate({resumableAgentId, resumeMessages})} 重新拉起并回写 team 文件）。
 *
 * <p>CC 的 agent-evicted 分支先经 {@code Qt()}（偏移 356127769）分流：
 * <ul>
 *   <li>sidecar 读不到 → {@code "unreadable"}（拒，{@code cSa} 文案）；</li>
 *   <li>无 {@code agentType} → {@code "unknown"}（拒，{@code dSa} 文案）；</li>
 *   <li>{@code taskKind === undefined} → {@code "subagent"}（走 agent-stopped 同一条 resume）；</li>
 *   <li>有 {@code taskKind} → {@code "teammate"}（走本接口重拉）。</li>
 * </ul>
 *
 * <p><b>历史重放</b>：CC 的 {@code Ms(...)} 返回 {@code resumedMessageCount}，文案
 * {@code resumed it as an in-process teammate with N prior messages}（偏移 356176932）。
 * 本接口因此把 transcript 重放列表作为显式入参，并把实际条数随结果返回 —— 文案里的 N
 * 必须是<b>真正传下去的那一份</b>的长度，⛔ 不由调用方另行估算。
 */
public interface TeammateRelauncher {

    /**
     * 重拉结果。
     *
     * @param success             是否成功拉起
     * @param agentId             成功时的 agentId（{@code name@team}）
     * @param resumedMessageCount 实际重放的 transcript 消息条数（失败 → 0）
     * @param errorClass          失败分档：{@code session_full} / {@code resume_failed}（成功 → null）
     * @param errorMessage        失败原因（成功 → null）
     * @param retryClass          失败重试分类（成功 → null）
     * @param taskId              本次拉起生成的唯一 taskId（成功时透传，用于精确按代际清理，失败 → null）
     */
    record TeammateRelaunchResult(boolean success, String agentId, int resumedMessageCount,
                                  String errorClass, String errorMessage,
                                  StrandedRetryClass retryClass,
                                  String taskId) {
        /** 5 参兼容构造：失败严格默认 TERMINAL（绝不降级为可重试），成功默认 null。 */
        public TeammateRelaunchResult(boolean success, String agentId, int resumedMessageCount,
                                      String errorClass, String errorMessage) {
            this(success, agentId, resumedMessageCount, errorClass, errorMessage,
                success ? null : StrandedRetryClass.TERMINAL, null);
        }

        /** 6 参兼容构造：保留原调用点，taskId 默认 null。 */
        public TeammateRelaunchResult(boolean success, String agentId, int resumedMessageCount,
                                      String errorClass, String errorMessage,
                                      StrandedRetryClass retryClass) {
            this(success, agentId, resumedMessageCount, errorClass, errorMessage, retryClass, null);
        }

        public static TeammateRelaunchResult resumed(String agentId, int resumedMessageCount) {
            return resumed(agentId, resumedMessageCount, null);
        }

        public static TeammateRelaunchResult resumed(String agentId, int resumedMessageCount, String taskId) {
            return new TeammateRelaunchResult(true, agentId,
                Math.max(0, resumedMessageCount), null, null, null, taskId);
        }

        public static TeammateRelaunchResult failed(String errorClass, String errorMessage) {
            return failed(errorClass, errorMessage, StrandedRetryClass.TERMINAL);
        }

        public static TeammateRelaunchResult failed(String errorClass, String errorMessage,
                                                   StrandedRetryClass retryClass) {
            return new TeammateRelaunchResult(false, null, 0, errorClass, errorMessage,
                retryClass != null ? retryClass : StrandedRetryClass.TERMINAL, null);
        }
    }

    /**
     * 权威单契约重拉请求（完整透传恢复元数据；不保留会静默丢字段的旧 6 参签名）。
     */
    record RelaunchRequest(
        String agentName,
        String teamName,
        String parentSessionId,
        String agentType,
        String prompt,
        List<AgentMessage> resumeMessages,
        String color,
        boolean planModeRequired,
        String model,
        String effort,
        String permissionMode,
        boolean modePickedByPerson
    ) {}

    /**
     * 重新拉起一个 in-process teammate（唯一权威入口）。
     *
     * @param request 完整恢复请求（含元数据、过滤后权限模式、历史消息与本次 prompt）
     * @return 重拉结果（含实际重放条数 / 失败分档）
     */
    TeammateRelaunchResult relaunch(RelaunchRequest request);
}
