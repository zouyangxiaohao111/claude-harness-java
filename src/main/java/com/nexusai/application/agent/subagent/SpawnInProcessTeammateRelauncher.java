package com.nexusai.application.agent.subagent;

import com.nexusai.application.agent.team.SpawnInProcess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * {@link TeammateRelauncher} 生产实现 · 委托 {@link SpawnInProcess#resumeInProcessTeammate}。
 *
 * <p><b>历史重放（B3）</b>：CC 的 {@code resumeInProcessTeammate} 把读到的 {@code resumeMessages}
 * 作为 resumed 的初始消息（claude.exe 2.1.328 偏移 356099332），并在成功文案里回报
 * {@code resumedMessageCount}（偏移 356176932）。本实现把完整 {@link RelaunchRequest} 字段
 * 装入 12 参 {@link SpawnInProcess.InProcessSpawnConfig}（{@code cwd=null} 由 {@link SpawnInProcess}
 * 按 {@code parentSessionId} 现解当前 leader cwd），并对 {@code permissionMode} 做二次非 bypass 白名单防御。
 *
 * <p><b>失败分档</b>：spawn 的并发门拒绝（{@code Concurrent subagent limit reached...}）映射为
 * {@code session_full}；其余为 {@code resume_failed}。⛔ 不把失败伪装成成功。
 */
@Component
public class SpawnInProcessTeammateRelauncher implements TeammateRelauncher {

    private static final Logger log = LoggerFactory.getLogger(SpawnInProcessTeammateRelauncher.class);

    /** 允许从 sidecar 恢复的权限模式白名单（不含 bypassPermissions，对齐 CC Bs 守卫）。 */
    private static final Set<String> RESUMABLE_PERMISSION_MODES =
        Set.of("default", "acceptEdits", "plan", "dontAsk", "auto");

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private SpawnInProcess spawnInProcess;

    /** 测试/接线用 setter。 */
    public void setSpawnInProcess(SpawnInProcess spawnInProcess) {
        this.spawnInProcess = spawnInProcess;
    }

    @Override
    public TeammateRelaunchResult relaunch(RelaunchRequest request) {
        if (request == null) {
            return TeammateRelaunchResult.failed("resume_failed",
                "relaunch request must not be null.");
        }
        String agentName = request.agentName();
        String teamName = request.teamName();
        String parentSessionId = request.parentSessionId();
        List<AgentMessage> resumeMessages = request.resumeMessages();
        if (spawnInProcess == null) {
            log.warn("[TeammateRelauncher] SpawnInProcess 未注入，无法重拉 teammate {}", agentName);
            return TeammateRelaunchResult.failed("resume_failed",
                "in-process teammate relaunch is not available in this build.");
        }
        if (agentName == null || agentName.isBlank() || teamName == null || teamName.isBlank()) {
            log.warn("[TeammateRelauncher] 缺少 name/teamName，无法重拉（name={} team={}）", agentName, teamName);
            return TeammateRelaunchResult.failed("resume_failed",
                "the teammate has no name/team saved, so it cannot be started again.");
        }
        // 二次防御：sidecar bypassPermissions 或白名单外模式一律剥离为 null，并清 modePickedByPerson
        String safePermissionMode = null;
        boolean safeModePickedByPerson = false;
        if (request.permissionMode() != null) {
            String trimmed = request.permissionMode().trim();
            if (!"bypassPermissions".equalsIgnoreCase(trimmed)
                    && RESUMABLE_PERMISSION_MODES.contains(trimmed)) {
                safePermissionMode = trimmed;
                safeModePickedByPerson = request.modePickedByPerson();
            }
        }
        int replayCount = resumeMessages == null ? 0 : resumeMessages.size();
        try {
            SpawnInProcess.InProcessSpawnConfig config = new SpawnInProcess.InProcessSpawnConfig(
                agentName,
                teamName,
                request.prompt(),
                request.color(),
                request.planModeRequired(),
                request.model(),
                request.agentType(),
                null, // cwd: 显式置 null，由 SpawnInProcess 按 parentSessionId 现解当前 leader cwd
                resumeMessages,
                request.effort(),
                safePermissionMode,
                safeModePickedByPerson);
            SpawnInProcess.InProcessSpawnOutput out = spawnInProcess.resumeInProcessTeammate(
                config, new SpawnInProcess.SpawnContext(parentSessionId, null));
            if (out != null && out.success()) {
                log.info("[TeammateRelauncher] teammate 已重拉: {} task={} model={} color={} plan={} "
                    + "effort={} permMode={} modePicked={} 重放历史={} 条 (CC resumeInProcessTeammate)",
                    out.agentId(), out.taskId(), request.model(), request.color(),
                    request.planModeRequired(), request.effort(), safePermissionMode,
                    safeModePickedByPerson, replayCount);
                return TeammateRelaunchResult.resumed(out.agentId(), replayCount, out.taskId());
            }
            String error = out != null ? out.error() : "null output";
            String rawFailureCode = out != null ? out.failureCode() : null;
            StrandedRetryClass retryClass = (out != null && out.retryClass() != null)
                ? out.retryClass() : StrandedRetryClass.TERMINAL;
            String errorClass;
            if ("session_full".equals(rawFailureCode)) {
                errorClass = "session_full";
            } else if (retryClass.isRetryable() && rawFailureCode != null && !rawFailureCode.isBlank()) {
                errorClass = rawFailureCode;
            } else {
                errorClass = "resume_failed";
            }
            log.warn("[TeammateRelauncher] 重拉失败 {} class={} failureCode={} retryClass={}: {}",
                agentName, errorClass, rawFailureCode, retryClass, error);
            return TeammateRelaunchResult.failed(errorClass, error, retryClass);
        } catch (com.nexusai.application.agent.tasks.TaskLock.LockAcquisitionException
                | java.util.concurrent.RejectedExecutionException e) {
            log.warn("[TeammateRelauncher] 重拉瞬态竞争 {}: {}", agentName, e.toString());
            return TeammateRelaunchResult.failed("transient", e.toString(), StrandedRetryClass.TRANSIENT);
        } catch (Exception e) {
            log.warn("[TeammateRelauncher] 重拉异常 {}: {}", agentName, e.toString());
            return TeammateRelaunchResult.failed("resume_failed", e.toString(), StrandedRetryClass.TERMINAL);
        }
    }
}
