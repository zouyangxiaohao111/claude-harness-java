package com.nexusai.apis.workflow;

import com.nexusai.application.agent.workflow.WorkflowService;
import com.nexusai.application.agent.workflow.WorkflowServiceImpl;
import com.nexusai.application.agent.workflow.progress.RunProgress;
import com.nexusai.infra.exception.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Workflow 面板 REST 端点 · CC original: workflow 面板直读 {@code getWorkflowService()} store
 * （TUI 进程内）；Java Web 后端跨进程，前端须经 HTTP 拉取（W-4c 前端面板承接）。
 *
 * <h2>路由</h2>
 * <table>
 *   <tr><th>方法</th><th>路径</th><th>说明</th></tr>
 *   <tr><td>GET</td><td>/api/v1/workflows/runs</td><td>全部 run 进度（先水合历史 state.json，
 *       再返回 listRuns() 降序）</td></tr>
 *   <tr><td>GET</td><td>/api/v1/workflows/runs/{runId}</td><td>单个 run 进度（内存 miss →
 *       读磁盘 state.json，getRunAsync）</td></tr>
 * </table>
 *
 * <p><b>进度与 journal 口径（对齐 CC 2.1.334）</b>：journal（{@code journal.jsonl}）仅是 resume 记录/缓存，
 * 不是进度出口；CC 2.1.334 运行中进度走 {@code task_progress.workflow_progress}（主区 abs=360,885,029）。
 * 本仓 Web 前端经本 controller 的既有 REST 端点拉取 {@code ProgressStore}，不新增 HTTP 端点、不新增
 * WorkflowStatus 工具、不改现有行为。
 *
 * <p><b>DTO 映射</b>：{@link WorkflowRunDto} 把后端 {@link RunProgress.Status} 大写枚举归一为
 * CC 小写值域（running/completed/failed/killed），前端按 CC 契约消费。
 */
@RestController
@RequestMapping("/api/v1/workflows")
public class WorkflowController {

    private static final Logger log = LoggerFactory.getLogger(WorkflowController.class);

    private final WorkflowService workflowService;

    /** Spring 注入 WorkflowService（进程单例，与 WorkflowTool 共享 ports/registry/store）。 */
    @Autowired
    public WorkflowController(WorkflowService workflowService) {
        this.workflowService = workflowService;
    }

    /**
     * 全部 run 进度 · CC original: {@code loadPersistedRuns() + listRuns()}（面板打开时水合历史 +
     * 实时快照）。返回按 updatedAt 降序。
     *
     * @return WorkflowRunDto 列表（运行中 + 历史）
     */
    @GetMapping("/runs")
    public List<WorkflowRunDto> listRuns(
            @RequestParam(name = "sessionId", required = false) String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        List<RunProgress> runs = workflowService.listRunsForSession(sessionId);
        if (log.isDebugEnabled()) {
            log.debug("WorkflowController.listRuns: sessionId={} 返回 {} 个 run（按会话归属过滤）",
                    sessionId, runs.size());
        }
        return runs.stream().map(WorkflowRunDto::from).toList();
    }

    /**
     * 单个 run 进度（按会话归属校验；跨会话、缺少 sessionId 或旧 run 一律 404）。
     *
     * @param runId     目标 run id
     * @param sessionId 请求会话 id
     * @return 该 run 的进度 DTO
     * @throws NotFoundException 未命中、跨会话或旧 run（404）
     */
    @GetMapping("/runs/{runId}")
    public WorkflowRunDto getRun(
            @PathVariable String runId,
            @RequestParam(name = "sessionId", required = false) String sessionId) {
        RunProgress run = resolveOwnedRun(runId, sessionId, "getRun");
        if (log.isDebugEnabled()) {
            log.debug("WorkflowController.getRun: runId={} sessionId={} status={}（getRunAsync：mem miss → 磁盘，service.ts:285-289）",
                    runId, sessionId, run.status());
        }
        return WorkflowRunDto.from(run);
    }

    /**
     * 杀单个 run · POST /api/v1/workflows/runs/{runId}/kill（按会话归属校验；跨会话、缺少 sessionId 或旧 run 一律 404）。
     *
     * @param runId     目标 run id
     * @param sessionId 请求会话 id
     * @return {@code {success: true}}
     * @throws NotFoundException 未命中、跨会话或旧 run（404）
     */
    @PostMapping("/runs/{runId}/kill")
    public Map<String, Object> killRun(
            @PathVariable String runId,
            @RequestParam(name = "sessionId", required = false) String sessionId) {
        resolveOwnedRun(runId, sessionId, "killRun");
        workflowService.kill(runId);
        log.info("WorkflowController.killRun: runId={} sessionId={} kill 已下发（CC service.ts:68 → taskRegistrar.kill）",
                runId, sessionId);
        return Map.of("success", true);
    }

    private RunProgress resolveOwnedRun(String runId, String sessionId, String action) {
        if (sessionId == null || sessionId.isBlank()) {
            log.warn("WorkflowController.{}: runId={} 缺少 sessionId，拒绝访问（404）", action, runId);
            throw new NotFoundException("Workflow run not found: " + runId);
        }
        CompletableFuture<RunProgress> future = (workflowService instanceof WorkflowServiceImpl impl)
                ? impl.getRunAsync(runId, sessionId)
                : workflowService.getRunAsync(runId);
        RunProgress run = future != null ? future.join() : null;
        if (run == null || !sessionId.equals(run.ownerSessionId())) {
            log.warn("WorkflowController.{}: runId={} sessionId={} 未命中或无权访问（404）",
                    action, runId, sessionId);
            throw new NotFoundException("Workflow run not found: " + runId);
        }
        return run;
    }
}
